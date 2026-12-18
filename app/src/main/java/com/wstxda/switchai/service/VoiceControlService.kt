package com.wstxda.switchai.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.KeyguardManager
import android.content.ComponentName
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Only consumes ChatGPT's active Voice notification; no notification contents are stored. */
class VoiceControlService : NotificationListenerService() {
    companion object {
        @Volatile var connected: VoiceControlService? = null
            private set
        private const val TAG = "VoiceFixControls"
        private const val CHATGPT = "com.openai.chatgpt"
        private const val CHANNEL = "voice_mode_ongoing_v2"
    }
    private val handler = Handler(Looper.getMainLooper())
    private var voice: StatusBarNotification? = null
    private val hfpMonitor = VoiceHfpMonitor(this)
    private val volumeMonitor = VoiceVolumeMonitor(this)
    private val health = ChatGptHealthMonitor(this)
    private var healthScope: CoroutineScope? = null
    private var launchGraceUntil = 0L
    private var lastPlaying: MediaController? = null
    private var lastPlayingAt = 0L
    private var lastPauseAt = -10000L
    private var lastMuteAt = -10000L
    private data class MuteRequest(val key: String, val muted: Boolean, val startedAt: Long)
    private var muteRequest: MuteRequest? = null
    private val muteFeedback = VoiceMuteFeedback(this)
    private var sessionSoundGeneration = 0L
    private var headsetSession = false
    private var pendingScreenOff = false
    private var restoreScreenOff = false
    private var screenGeneration = 0L
    private var restoreMediaId: String? = null
    private var pendingMedia: MediaController? = null
    private var pendingAt = 0L
    private var restoreMedia: MediaController? = null
    private var resumeHeld = false
    private var restoreGeneration = 0
    private var lastActionSignature = ""
    private var endRequestedAt = -10000L

    private fun isVoice(n: StatusBarNotification): Boolean =
        n.packageName == CHATGPT && n.notification.channelId == CHANNEL

    private fun noVoiceForHealth(): Boolean = connected === this && !hasVoice() && runCatching {
        activeNotifications.none(::isVoice) && getSystemService(AudioManager::class.java)?.mode == AudioManager.MODE_NORMAL
    }.getOrDefault(false)

    private val healthTick = object : Runnable {
        override fun run() {
            if (connected !== this@VoiceControlService) return
            healthScope?.launch {
                runCatching { health.check { noVoiceForHealth() && SystemClock.elapsedRealtime() >= launchGraceUntil } }
                    .onFailure { VoiceDiagnostics.w(this@VoiceControlService, TAG, "Health check failed", it) }
            }
            handler.postDelayed(this, 300000L)
        }
    }

    private val mediaTick = object : Runnable {
        override fun run() {
            if (connected !== this@VoiceControlService) return
            runCatching {
                if (hasVoice()) pauseVoiceMedia()
                else {
                    val playing = players().firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
                    if (playing != null) { lastPlaying = playing; lastPlayingAt = SystemClock.elapsedRealtime() }
                }
            }.onFailure { VoiceDiagnostics.w(this@VoiceControlService, TAG, "Media tracking failed", it) }
            handler.postDelayed(this, if (hasVoice()) 500L else 1000L)
        }
    }

    private fun pauseVoiceMedia() {
        if (!hasVoice()) return
        val target = restoreMedia ?: return
        val match = players().firstOrNull { it.sessionToken == target.sessionToken } ?: return
        val state = match.playbackState ?: return
        if (state.state != PlaybackState.STATE_PLAYING || state.actions and (PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE) == 0L) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastPauseAt < 700L) return
        lastPauseAt = now
        runCatching { match.transportControls.pause() }
            .onSuccess { VoiceDiagnostics.i(this@VoiceControlService, TAG, "Keeping media paused during Voice: ${match.packageName}") }
            .onFailure { VoiceDiagnostics.w(this@VoiceControlService, TAG, "Media pause failed", it) }
    }

    private fun stopHealthAndMedia() {
        handler.removeCallbacks(healthTick)
        handler.removeCallbacks(mediaTick)
        healthScope?.cancel(); healthScope = null
        runCatching { health.stop() }
        lastPlaying = null
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = this
        handler.removeCallbacks(rebindListener)
        rebindAttempts = 0
        handler.removeCallbacks(reliabilityTick)
        handler.postDelayed(reliabilityTick, 5000L)
        VoiceDiagnostics.i(this@VoiceControlService, TAG, "Notification listener connected")
        runCatching { activeNotifications.firstOrNull(::isVoice) }
            .getOrNull()?.let { acceptVoice(it, announceStart = false) }
        stopHealthAndMedia()
        healthScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        runCatching { health.ensureBound() }
        handler.postDelayed(healthTick, 5000L)
        handler.post(mediaTick)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (isVoice(sbn)) acceptVoice(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (voice?.key != sbn.key) return
        val replacement = runCatching { activeNotifications.filter { it.key != sbn.key && isVoice(it) }.singleOrNull() }.getOrNull()
        if (replacement != null) {
            acceptVoice(replacement, announceStart = false)
            return
        }
        missingVoiceChecks = 0
        voice = null
        endRequestedAt = -10000L
        lastActionSignature = ""
        ++sessionSoundGeneration
        clearMuteFeedback()
        volumeMonitor.stop()
        // Attempt the close chime before the existing 900 ms media-resume delay.
        // ChatGPT may already have released SCO, so use the same headset's media
        // route when it is unambiguous. Never request a new communication route.
        if (headsetSession || muteFeedback.isHeadsetActive()) {
            VoiceDiagnostics.i(this@VoiceControlService, TAG, "Closing chime requested")
            if (!muteFeedback.playSession(opening = false)) VoiceDiagnostics.w(this@VoiceControlService, TAG, "Closing chime skipped: no usable route")
        } else VoiceDiagnostics.i(this@VoiceControlService, TAG, "Closing chime skipped: no headset session")
        headsetSession = false
        hfpMonitor.stop()
        lastPlaying = null
        launchGraceUntil = SystemClock.elapsedRealtime() + 10000L
        VoiceDiagnostics.i(this@VoiceControlService, TAG, "Voice ended; HFP monitor released")
        if (!resumeHeld) scheduleResume()
        scheduleScreenRestore()
    }

    override fun onListenerDisconnected() {
        VoiceDiagnostics.w(this@VoiceControlService, TAG, "Notification listener disconnected")
        handler.removeCallbacks(reliabilityTick)
        if (connected === this) connected = null
        voice = null
        pendingMedia = null
        pendingAt = 0L
        pendingScreenOff = false
        restoreScreenOff = false
        ++screenGeneration
        restoreMedia = null
        resumeHeld = false
        restoreGeneration++
        stopHealthAndMedia()
        ++sessionSoundGeneration
        headsetSession = false
        clearMuteFeedback()
        volumeMonitor.stop()
        hfpMonitor.stop()
        super.onListenerDisconnected()
        handler.removeCallbacks(rebindListener)
        handler.postDelayed(rebindListener, 1500L)
    }

    override fun onDestroy() {
        VoiceDiagnostics.i(this@VoiceControlService, TAG, "Notification listener destroyed")
        if (connected === this) connected = null
        handler.removeCallbacksAndMessages(null)
        ++screenGeneration
        restoreScreenOff = false
        pendingScreenOff = false
        stopHealthAndMedia()
        ++sessionSoundGeneration
        headsetSession = false
        clearMuteFeedback()
        volumeMonitor.stop()
        hfpMonitor.stop()
        super.onDestroy()
    }

    private fun acceptVoice(n: StatusBarNotification, announceStart: Boolean = true) {
        val previousKey = voice?.key
        val fresh = previousKey == null
        voice = n
        missingVoiceChecks = 0
        if (!fresh && previousKey != n.key) {
            VoiceDiagnostics.w(this@VoiceControlService, TAG, "Voice notification replaced; rebinding gestures")
            ++sessionSoundGeneration
            endRequestedAt = -10000L
            clearMuteFeedback()
            lastMuteAt = -10000L
            startVolume(n.key)
            startHfp(n.key)
        }
        confirmMuteIfChanged(n)
        val signature = n.notification.actions.orEmpty().joinToString(" | ") {
            "${it.title} (${semantic(it)})"
        }
        if (signature != lastActionSignature || fresh) {
            Log.i(TAG, "Voice actions: $signature")
            VoiceDiagnostics.i(this@VoiceControlService, TAG, "Voice actions changed: count=${n.notification.actions.orEmpty().size}; mute available=${muteAction(n) != null}; end available=${endAction(n) != null}")
            lastActionSignature = signature
        }
        if (fresh) {
            endRequestedAt = -10000L
            restoreGeneration++
            val now = SystemClock.elapsedRealtime()
            if (pendingAt > 0L && now - pendingAt in 0L..30000L) {
                VoiceDiagnostics.i(this@VoiceControlService, "VoiceFixLaunch", "Voice notification after ${now - pendingAt} ms from headset launch preparation")
            }
            val current = players()
            val previouslyPlaying = lastPlaying?.takeIf { now - lastPlayingAt <= 2500L }
            val communication = getSystemService(AudioManager::class.java)?.mode == AudioManager.MODE_IN_COMMUNICATION
            // Manual launch: use an actively playing session or a just-paused
            // session observed while entering communication mode, never a stale player.
            restoreMedia = pendingMedia?.takeIf { now - pendingAt <= 30000L }
                ?: current.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
                ?: previouslyPlaying?.takeIf { old -> communication && current.any {
                    it.sessionToken == old.sessionToken && it.playbackState?.state == PlaybackState.STATE_PAUSED
                } }
            restoreMediaId = runCatching { restoreMedia?.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_MEDIA_ID) }.getOrNull()
            restoreScreenOff = announceStart && pendingScreenOff && now - pendingAt in 0L..30000L && pendingAt > 0L
            pendingScreenOff = false
            ++screenGeneration
            pendingMedia = null
            pendingAt = 0L
            lastPlaying = null
            lastPauseAt = -10000L
            runCatching { pauseVoiceMedia() }
            VoiceDiagnostics.i(this@VoiceControlService, TAG, "Voice active; restore target=${restoreMedia?.packageName ?: "none"}")
            val voiceKey = n.key
            // Capture the route after it has settled.
            for (delayMs in listOf(1500L, 4000L)) handler.postDelayed({
                if (connected === this && voice?.key == voiceKey) runCatching { VoiceAudioInfo.capture(this) }
            }, delayMs)
            lastMuteAt = -10000L
            startVolume(voiceKey)
            startHfp(voiceKey)
            startSessionFeedback(voiceKey, announceStart)
        }
    }

    private fun startVolume(voiceKey: String) {
    // Mute is optional; a failure must never prevent the HFP hang-up monitor.
    runCatching {
        volumeMonitor.start(
            allowed = { voice?.key == voiceKey && SystemClock.elapsedRealtime() - endRequestedAt >= 1800L },
            toggle = { toggleMute() }
        )
    }.onFailure {
        VoiceDiagnostics.w(this@VoiceControlService, TAG, "Mute monitor start failed; keeping hang-up available", it)
        volumeMonitor.stop()
    }
    }
    private var lastHfpAttempt = -10000L
    private fun startHfp(voiceKey: String) {
        lastHfpAttempt = SystemClock.elapsedRealtime()
    hfpMonitor.start(onSpeakerVolume = {
        runCatching { volumeMonitor.speakerEvent() }
            .onFailure { VoiceDiagnostics.w(this@VoiceControlService, TAG, "Mute gesture failed", it) }
    }) {
        if (voice?.key != voiceKey) return@start
        // Do not interfere with ordinary cellular calls.
        if (getSystemService(AudioManager::class.java)?.mode == AudioManager.MODE_IN_CALL) {
            VoiceDiagnostics.i(this@VoiceControlService, TAG, "HFP hang-up ignored: telephone call active")
            return@start
        }
        VoiceDiagnostics.i(this@VoiceControlService, TAG, "HFP hang-up received; requesting ChatGPT Hang Up")
        endVoice()
    }
    }
    internal fun hfpStatus(): String = hfpMonitor.status()
    private var missingVoiceChecks = 0
    private val reliabilityTick = object : Runnable {
        override fun run() {
            if (connected !== this@VoiceControlService) return
            // Reconcile missed callbacks without granting permissions or reading other notifications.
            val active = runCatching { activeNotifications.filter(::isVoice) }.getOrNull()
            if (active != null) {
                val tracked = voice
                val exact = active.firstOrNull { it.key == tracked?.key }
                if (exact != null) {
                    missingVoiceChecks = 0
                    voice = exact
                    confirmMuteIfChanged(exact)
                } else if (active.size == 1) {
                    missingVoiceChecks = 0
                    VoiceDiagnostics.i(this@VoiceControlService, TAG, "Watchdog reconciled Voice notification")
                    acceptVoice(active.single(), announceStart = false)
                } else if (tracked != null && active.isEmpty() && ++missingVoiceChecks >= 2) {
                    missingVoiceChecks = 0
                    VoiceDiagnostics.w(this@VoiceControlService, TAG, "Watchdog confirmed Voice notification absent")
                    onNotificationRemoved(tracked)
                }
            }
            val key = voice?.key
            if (key != null && !hfpMonitor.healthy() && SystemClock.elapsedRealtime() - lastHfpAttempt >= 10000L) {
                VoiceDiagnostics.w(this@VoiceControlService, TAG, "HFP watchdog: ${hfpMonitor.status()}; restarting monitor")
                startHfp(key)
            }
            handler.postDelayed(this, 5000L)
        }
    }
    private var rebindAttempts = 0
    private val rebindListener = object : Runnable {
        override fun run() {
            if (connected != null || !VoiceNotificationRecovery.granted(this@VoiceControlService)) { rebindAttempts = 0; return }
            if (++rebindAttempts > 3) { rebindAttempts = 0; return }
            VoiceDiagnostics.i(this@VoiceControlService, TAG, "Requesting listener rebind (attempt $rebindAttempts)")
            runCatching { NotificationListenerService.requestRebind(ComponentName(this@VoiceControlService, VoiceControlService::class.java)) }
                .onFailure { VoiceDiagnostics.w(this@VoiceControlService, TAG, "Listener rebind failed", it) }
            handler.postDelayed(this, 5000L)
        }
    }

    private fun startSessionFeedback(voiceKey: String, announce: Boolean) {
        val token = ++sessionSoundGeneration
        headsetSession = false
        muteFeedback.stop()
        handler.post(object : Runnable {
            private val deadline = SystemClock.elapsedRealtime() + 6500L
            private var routeSince = 0L
            override fun run() {
                if (connected !== this@VoiceControlService || sessionSoundGeneration != token ||
                    voice?.key != voiceKey || endRequestedAt >= 0L) return
                val now = SystemClock.elapsedRealtime()
                if (muteFeedback.isHeadsetActive()) {
                    headsetSession = true
                    if (!announce || lastMuteAt >= 0L || muteRequest != null) return
                    if (routeSince == 0L) routeSince = now
                    if (now - routeSince >= 850L) {
                        volumeMonitor.suppressFeedbackEcho()
                        if (muteFeedback.playSession(opening = true)) return
                        VoiceDiagnostics.d(this@VoiceControlService, TAG, "Opening chime attempt failed")
                        routeSince = now
                    }
                } else routeSince = 0L
                if (now < deadline) handler.postDelayed(this, 150L)
                else VoiceDiagnostics.i(this@VoiceControlService, TAG, "Opening chime skipped: Bluetooth route not ready")
            }
        })
    }

    fun hasVoice(): Boolean = voice != null

    @SuppressLint("MissingPermission") // Available only to the explicitly enabled notification listener.
    private fun players(): List<MediaController> = runCatching {
        getSystemService(MediaSessionManager::class.java)
            ?.getActiveSessions(ComponentName(this, VoiceControlService::class.java))
            .orEmpty().filter { it.packageName != packageName && it.packageName != CHATGPT }
    }.getOrElse {
        VoiceDiagnostics.w(this@VoiceControlService, TAG, "Cannot inspect media sessions", it)
        emptyList()
    }

    fun rememberPlayingMedia(screenWasOff: Boolean = false) {
        if (hasVoice()) return
        restoreGeneration++
        restoreMedia = null
        pendingAt = SystemClock.elapsedRealtime()
        ++screenGeneration
        pendingScreenOff = screenWasOff
        restoreScreenOff = false
        VoiceDiagnostics.i(this@VoiceControlService, TAG, "Screen initially off=$screenWasOff")
        launchGraceUntil = pendingAt + 30000L
        pendingMedia = players().firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
        VoiceDiagnostics.i(this@VoiceControlService, TAG, "Before Voice: playing=${pendingMedia?.packageName ?: "none"}")
    }

    fun cancelPendingMedia() { pendingMedia = null; pendingAt = 0L; pendingScreenOff = false }

    private fun scheduleScreenRestore() {
        if (!restoreScreenOff) return
        restoreScreenOff = false
        val token = ++screenGeneration
        // Wait for notification replacement and closing sound; don't toggle power.
        handler.postDelayed({
            if (token != screenGeneration || hasVoice() || connected !== this) return@postDelayed
            if (!runCatching { activeNotifications.none(::isVoice) }.getOrDefault(false)) return@postDelayed
            healthScope?.launch {
                val result = VoiceScreenRestore.sleepIfSafe(this@VoiceControlService) {
                    token == screenGeneration && connected === this@VoiceControlService && !hasVoice() &&
                        runCatching { activeNotifications.none(::isVoice) }.getOrDefault(false)
                }
                VoiceDiagnostics.i(this@VoiceControlService, TAG, "Screen restoration: $result")
            }
        }, 800L)
    }
    fun holdMediaResume() { resumeHeld = true }
    fun releaseMediaResume() {
        resumeHeld = false
        if (!hasVoice()) scheduleResume()
    }

    private fun scheduleResume() {
        val target = restoreMedia ?: return
        val generation = ++restoreGeneration
        val deadline = SystemClock.elapsedRealtime() + 15000L
        handler.postDelayed(object : Runnable {
            private fun finish(reason: String) {
                restoreMedia = null
                VoiceDiagnostics.i(this@VoiceControlService, TAG, "Media resume: $reason")
            }
            private fun retry(reason: String) {
                if (SystemClock.elapsedRealtime() < deadline) handler.postDelayed(this, 350L)
                else finish("timed out: $reason (${target.packageName})")
            }
            override fun run() {
                if (generation != restoreGeneration || hasVoice() || resumeHeld) return
                val mode = getSystemService(AudioManager::class.java)?.mode
                if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION) {
                    retry("communication audio remains active"); return
                }
                val current = players()
                if (current.any { it.playbackState?.state == PlaybackState.STATE_PLAYING }) {
                    finish("already playing"); return
                }
                val exact = current.firstOrNull { it.sessionToken == target.sessionToken }
                val sameApp = current.filter { it.packageName == target.packageName }
                // A replacement must be unique, paused and expose the same media ID.
                // Never launch a stopped player or resume a different video blindly.
                val oldId = restoreMediaId
                val replacement = sameApp.singleOrNull()?.takeIf {
                    !oldId.isNullOrBlank() && it.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_MEDIA_ID) == oldId
                }
                val match = exact ?: replacement
                if (match == null) { retry("original session unavailable; no verified replacement"); return }
                val state = match.playbackState
                if (state == null || state.state == PlaybackState.STATE_BUFFERING || state.state == PlaybackState.STATE_CONNECTING) {
                    retry("player not ready"); return
                }
                if (state.state != PlaybackState.STATE_PAUSED) { finish("session no longer paused (state=${state.state})"); return }
                if (state.actions and (PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE) == 0L) {
                    retry("play action unavailable"); return
                }
                runCatching { match.transportControls.play() }
                    .onSuccess { finish("play sent to ${match.packageName}, replacement=${exact == null}") }
                    .onFailure { retry("play failed: ${it.javaClass.simpleName}") }
            }
        }, 900L)
    }

    private fun actionText(a: Notification.Action): String = a.title?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()

    private fun semantic(a: Notification.Action): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) a.semanticAction else 0

    private fun sendAction(action: Notification.Action): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && action.isAuthenticationRequired &&
            getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true) {
            VoiceDiagnostics.i(this@VoiceControlService, TAG, "Action requires device authentication; skipped")
            return false
        }
        val pending = action.actionIntent ?: return false
        pending.send()
        Log.i(TAG, "Sent Voice action: ${action.title}")
        VoiceDiagnostics.i(this@VoiceControlService, TAG, "Voice action sent")
        true
    }.getOrElse { VoiceDiagnostics.w(this@VoiceControlService, TAG, "Voice action failed", it); false }

    private fun muteAction(n: StatusBarNotification): Notification.Action? =
        n.notification.actions.orEmpty().singleOrNull {
            actionText(it) in setOf("mute", "unmute", "mute microphone", "unmute microphone", "mute mic", "unmute mic")
        }

    // The action says what the NEXT tap will do: "Unmute" means currently muted.
    private fun reportedMuted(n: StatusBarNotification): Boolean? =
        muteAction(n)?.let { actionText(it).startsWith("unmute") }

    private fun clearMuteFeedback() {
        muteRequest = null
        muteFeedback.stop()
    }

    private fun confirmMuteIfChanged(n: StatusBarNotification) {
        val request = muteRequest ?: return
        if (request.key != n.key || SystemClock.elapsedRealtime() - request.startedAt > 2500L) {
            muteRequest = null
            return
        }
        if (reportedMuted(n) != request.muted) return
        if (muteFeedback.isHeadsetActive()) headsetSession = true
        muteRequest = null
        voice = n // Also refresh the current action when confirmation came from polling.
        VoiceDiagnostics.i(this@VoiceControlService, TAG, "ChatGPT confirmed microphone ${if (request.muted) "muted" else "unmuted"}")
        volumeMonitor.suppressFeedbackEcho()
        muteFeedback.play(request.muted)
    }

    private fun toggleMute(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (!hasVoice() || now - lastMuteAt < 850L || now - endRequestedAt < 1800L) {
            VoiceDiagnostics.d(this@VoiceControlService, TAG, "Mute rejected: no Voice or debounce")
            return false
        }
        if (muteRequest != null) {
            VoiceDiagnostics.d(this@VoiceControlService, TAG, "Mute rejected: previous request pending")
            return false
        }
        val key = voice?.key ?: return false
        val notification = freshVoice(key) ?: return false
        voice = notification
        val mute = muteAction(notification) ?: run {
            VoiceDiagnostics.w(this@VoiceControlService, TAG, "No unambiguous native mute action"); return false
        }
        val request = MuteRequest(notification.key, !actionText(mute).startsWith("unmute"), now)
        muteRequest = request
        VoiceDiagnostics.i(this@VoiceControlService, TAG, "Requesting microphone muted=${request.muted}")
        if (!sendAction(mute)) {
            muteRequest = null
            return false
        }
        lastMuteAt = now
        // Most versions repost the notification when the mic changes state.
        // Also look for an updated active notification in case the callback is delayed.
        for (delayMs in listOf(200L, 500L, 1000L, 1800L)) handler.postDelayed({
            if (muteRequest === request && voice?.key == request.key) {
                runCatching { activeNotifications.firstOrNull { it.key == request.key } }
                    .getOrNull()?.let(::confirmMuteIfChanged)
            }
        }, delayMs)
        handler.postDelayed({
            if (muteRequest === request) {
                muteRequest = null
                VoiceDiagnostics.w(this@VoiceControlService, TAG, "Mute action not confirmed by ChatGPT; no confirmation sound")
            }
        }, 2500L)
        return true
    }

    private fun freshVoice(key: String): StatusBarNotification? = runCatching {
        activeNotifications.firstOrNull { it.key == key && isVoice(it) }
    }.onFailure {
        VoiceDiagnostics.w(this@VoiceControlService, TAG, "Active Voice notification lookup failed", it)
    }.getOrNull()

    private fun endAction(n: StatusBarNotification): Notification.Action? = n.notification.actions.orEmpty().singleOrNull {
        val t = actionText(it)
        t == "end" || t == "end call" || t == "hang up" || t == "hangup" ||
            t == "disconnect" || t == "stop" || t == "close" || t == "end session" ||
            t == "end voice chat" || t == "end voice mode" ||
            semantic(it) == Notification.Action.SEMANTIC_ACTION_STOP ||
            t.startsWith("end conversation") || t.startsWith("end voice") ||
            t.startsWith("stop voice") || t.startsWith("leave voice")
    }

    fun endVoice(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - endRequestedAt < 4000L) return false
        if (getSystemService(AudioManager::class.java)?.mode == AudioManager.MODE_IN_CALL) return false
        val key = voice?.key ?: return false
        val notification = freshVoice(key) ?: run {
            VoiceDiagnostics.w(this@VoiceControlService, TAG, "Hang-up: active notification unavailable; not guessing")
            return false
        }
        voice = notification
        val end = endAction(notification) ?: run {
            VoiceDiagnostics.w(this@VoiceControlService, TAG, "No unambiguous end action; not guessing")
            return false
        }
        endRequestedAt = now
        val session = sessionSoundGeneration
        clearMuteFeedback()
        val sent = sendAction(end)
        VoiceDiagnostics.i(this@VoiceControlService, TAG, "Hang-up initial send=$sent")
        handler.postDelayed({
            if (connected !== this || voice?.key != key || sessionSoundGeneration != session || endRequestedAt != now) return@postDelayed
            if (getSystemService(AudioManager::class.java)?.mode == AudioManager.MODE_IN_CALL) return@postDelayed
            val current = freshVoice(key) ?: return@postDelayed
            val action = endAction(current) ?: return@postDelayed
            voice = current
            val retried = sendAction(action)
            VoiceDiagnostics.i(this@VoiceControlService, TAG, "Hang-up retry send=$retried")
            handler.postDelayed({
                if (connected === this && voice?.key == key && sessionSoundGeneration == session && freshVoice(key) != null) {
                    VoiceDiagnostics.w(this@VoiceControlService, TAG, "Hang-up still unconfirmed after retry")
                }
            }, 2000L)
        }, 1800L)
        return sent
    }
}
