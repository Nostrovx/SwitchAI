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
    private val absence = VoiceAbsence()
    private var lastPlaying: MediaController? = null
    private var lastPlayingAt = 0L
    private var lastPauseAt = -10000L
    private var lastMuteAt = -10000L
    private data class MuteRequest(val key: String, val muted: Boolean, val startedAt: Long)
    private var muteRequest: MuteRequest? = null
    private val muteFeedback = VoiceMuteFeedback(this)
    private var sessionGeneration = 0L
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

    private fun deferHealthCheck() {
        // Let Android settle after a launch, listener rebind or loss of the Voice notification.
        launchGraceUntil = SystemClock.elapsedRealtime() + 60000L
    }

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
        if (!hasVoice() || absence.pending) return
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
        deferHealthCheck()
        handler.removeCallbacks(rebindListener)
        rebindAttempts = 0
        handler.removeCallbacks(reliabilityTick)
        handler.postDelayed(reliabilityTick, 5000L)
        VoiceDiagnostics.i(this@VoiceControlService, TAG, "Notification listener connected")
        runCatching { activeNotifications.firstOrNull(::isVoice) }
            .getOrNull()?.let { acceptVoice(it, announceStart = false) }
        stopHealthAndMedia()
        healthScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        if (!hasVoice()) runCatching { health.ensureBound() }
        handler.postDelayed(healthTick, 60000L)
        handler.post(mediaTick)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (connected === this && isVoice(sbn)) acceptVoice(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (connected !== this || !isVoice(sbn) || voice?.key != sbn.key || absence.pending) return
        // The app can remove and repost a notification while moving into the background.
        // Invalidate queued actions immediately, but keep the media and screen snapshots.
        ++sessionGeneration
        clearMuteFeedback()
        absence.begin(SystemClock.elapsedRealtime())
        missingVoiceChecks = 0
        handler.postDelayed(checkRemoval, 100L)
        VoiceDiagnostics.i(this, TAG, "Voice notification removed; checking for replacement")
    }

    private fun cancelRemoval() {
        handler.removeCallbacks(checkRemoval)
        absence.cancel()
    }

    private val checkRemoval = object : Runnable {
        override fun run() {
            if (connected !== this@VoiceControlService || !absence.pending || !hasVoice()) return
            val active = runCatching { activeNotifications.filter(::isVoice) }.getOrNull()
            if (active?.size == 1) {
                acceptVoice(active.single(), announceStart = false)
                return
            }
            // An unavailable or ambiguous snapshot cannot establish that Voice ended.
            val now = SystemClock.elapsedRealtime()
            val communicating = getSystemService(AudioManager::class.java)?.mode == AudioManager.MODE_IN_COMMUNICATION
            if (active != null && active.isEmpty() && absence.confirmed(now, communicating, now - endRequestedAt in 0L..4000L)) {
                finishVoice()
            } else {
                handler.postDelayed(this, if (active?.isEmpty() == true) 100L else 1500L)
            }
        }
    }

    private fun finishVoice() {
        cancelRemoval()
        missingVoiceChecks = 0
        voice = null
        endRequestedAt = -10000L
        lastActionSignature = ""
        ++sessionGeneration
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
        deferHealthCheck()
        runCatching { health.ensureBound() }
        VoiceDiagnostics.i(this@VoiceControlService, TAG, "Voice ended; HFP monitor released")
        if (!resumeHeld) scheduleResume()
        scheduleScreenRestore()
    }

    override fun onListenerDisconnected() {
        VoiceDiagnostics.w(this@VoiceControlService, TAG, "Notification listener disconnected")
        handler.removeCallbacks(reliabilityTick)
        cancelRemoval()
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
        ++sessionGeneration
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
        cancelRemoval()
        if (connected === this) connected = null
        handler.removeCallbacksAndMessages(null)
        ++screenGeneration
        restoreScreenOff = false
        pendingScreenOff = false
        stopHealthAndMedia()
        ++sessionGeneration
        headsetSession = false
        clearMuteFeedback()
        volumeMonitor.stop()
        hfpMonitor.stop()
        super.onDestroy()
    }

    private fun acceptVoice(n: StatusBarNotification, announceStart: Boolean = true) {
        if (absence.pending) {
            hfpMonitor.discardEarlierEvents()
            cancelRemoval()
            VoiceDiagnostics.i(this, TAG, "Voice notification recovered; keeping session")
        }
        val previousKey = voice?.key
        val fresh = previousKey == null
        voice = n
        missingVoiceChecks = 0
        if (!fresh && previousKey != n.key) {
            VoiceDiagnostics.w(this@VoiceControlService, TAG, "Voice notification replaced; refreshing controls")
            ++sessionGeneration
            endRequestedAt = -10000L
            clearMuteFeedback()
            lastMuteAt = -10000L
            startVolume(n.key)
            hfpMonitor.discardEarlierEvents()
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
            // Cancel a health check already in flight when Voice takes the foreground.
            runCatching { health.stop() }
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
            startHfp()
            startSessionFeedback(voiceKey, announceStart)
        }
    }

    private fun startVolume(voiceKey: String) {
        // Mute is optional. Hang-up must still work if no volume route is available.
        runCatching {
            volumeMonitor.start(
                allowed = {
                    connected === this && voice?.key == voiceKey && !absence.pending &&
                        SystemClock.elapsedRealtime() - endRequestedAt >= 1800L
                },
                toggle = ::toggleMute
            )
        }.onFailure {
            VoiceDiagnostics.w(this, TAG, "Mute monitor start failed; keeping hang-up available", it)
            volumeMonitor.stop()
        }
    }

    private var lastHfpAttempt = -10000L
    private fun startHfp() {
        lastHfpAttempt = SystemClock.elapsedRealtime()
        hfpMonitor.start(onSpeakerVolume = {
            runCatching { volumeMonitor.speakerEvent() }
                .onFailure { VoiceDiagnostics.w(this, TAG, "Mute gesture failed", it) }
        }) {
            if (connected !== this || !hasVoice()) return@start
            VoiceDiagnostics.i(this, TAG, "HFP hang-up received; requesting ChatGPT Hang Up")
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
                if (exact != null && absence.pending) {
                    acceptVoice(exact, announceStart = false)
                } else if (exact != null) {
                    missingVoiceChecks = 0
                    voice = exact
                    confirmMuteIfChanged(exact)
                } else if (active.size == 1) {
                    missingVoiceChecks = 0
                    VoiceDiagnostics.i(this@VoiceControlService, TAG, "Watchdog reconciled Voice notification")
                    acceptVoice(active.single(), announceStart = false)
                } else if (tracked != null && !absence.pending && active.isEmpty() && ++missingVoiceChecks >= 2) {
                    missingVoiceChecks = 0
                    VoiceDiagnostics.w(this@VoiceControlService, TAG, "Watchdog confirmed Voice notification absent")
                    onNotificationRemoved(tracked)
                }
            }
            if (hasVoice() && !absence.pending && !hfpMonitor.healthy() && SystemClock.elapsedRealtime() - lastHfpAttempt >= 10000L) {
                VoiceDiagnostics.w(this@VoiceControlService, TAG, "HFP watchdog: ${hfpMonitor.status()}; restarting monitor")
                startHfp()
            }
            handler.postDelayed(this, if (hasVoice()) 2000L else 5000L)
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
        val token = ++sessionGeneration
        headsetSession = false
        muteFeedback.stop()
        handler.post(object : Runnable {
            private val deadline = SystemClock.elapsedRealtime() + 6500L
            private var routeSince = 0L
            override fun run() {
                if (connected !== this@VoiceControlService || sessionGeneration != token ||
                    voice?.key != voiceKey || endRequestedAt >= 0L) return
                val now = SystemClock.elapsedRealtime()
                if (muteFeedback.isHeadsetActive()) {
                    headsetSession = true
                    if (!announce || lastMuteAt >= 0L || muteRequest != null) return
                    if (routeSince == 0L) routeSince = now
                    if (now - routeSince >= 150L) {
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
        deferHealthCheck()
        runCatching { health.stop() }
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
        n.notification.actions.orEmpty().singleOrNull { muteTarget(it.title, semantic(it)) != null }

    // The action says what the NEXT tap will do. Unmute means currently muted.
    private fun reportedMuted(n: StatusBarNotification): Boolean? =
        muteAction(n)?.let { muteTarget(it.title, semantic(it))?.not() }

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
        VoiceDiagnostics.i(this@VoiceControlService, TAG, "ChatGPT confirmed microphone ${if (request.muted) "muted" else "unmuted"} after ${SystemClock.elapsedRealtime() - request.startedAt} ms")
        volumeMonitor.suppressFeedbackEcho()
        muteFeedback.play(request.muted)
    }

    private fun toggleMute(explicit: Boolean): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (absence.pending || now - endRequestedAt < 1800L) return false
        val key = voice?.key ?: return false
        val notification = freshVoice(key) ?: return false
        voice = notification
        // The notification may already have changed before its posted callback arrives.
        confirmMuteIfChanged(notification)
        if (!canRequestMute(explicit, now - lastMuteAt, muteRequest != null)) {
            VoiceDiagnostics.d(this, TAG, "Mute rejected: debounce or awaiting confirmation")
            return false
        }
        val mute = muteAction(notification) ?: run {
            VoiceDiagnostics.w(this, TAG, "No unambiguous native mute action")
            return false
        }
        val target = muteTarget(mute.title, semantic(mute)) ?: return false
        val request = MuteRequest(notification.key, target, now)
        muteRequest = request
        VoiceDiagnostics.i(this@VoiceControlService, TAG, "Requesting microphone muted=${request.muted}")
        if (!sendAction(mute)) {
            muteRequest = null
            return false
        }
        lastMuteAt = now
        // Most versions repost the notification when the mic changes state.
        // Also look for an updated active notification in case the callback is delayed.
        for (delayMs in listOf(80L, 200L, 500L, 1000L, 1800L)) handler.postDelayed({
            if (muteRequest === request && voice?.key == request.key) {
                freshVoice(request.key)?.let(::confirmMuteIfChanged)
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
        activeNotifications.singleOrNull(::isVoice)?.takeIf { it.key == key }
    }.onFailure {
        VoiceDiagnostics.w(this@VoiceControlService, TAG, "Active Voice notification lookup failed", it)
    }.getOrNull()

    private fun endAction(n: StatusBarNotification): Notification.Action? = n.notification.actions.orEmpty().singleOrNull {
        val t = actionText(it)
        t == "end" || t == "end call" || t == "hang up" || t == "hangup" ||
            t == "disconnect" || t == "stop" || t == "close" || t == "end session" ||
            t == "end voice chat" || t == "end voice mode" ||
            (Build.VERSION.SDK_INT >= 37 && semantic(it) == Notification.Action.SEMANTIC_ACTION_STOP) ||
            t.startsWith("end conversation") || t.startsWith("end voice") ||
            t.startsWith("stop voice") || t.startsWith("leave voice")
    }

    private var lastHangUp: HangUpAttempt? = null

    private fun eligible(request: HangUpAttempt): Boolean =
        connected === this && !absence.pending && lastHangUp === request &&
            request.current(voice?.key, sessionGeneration, SystemClock.elapsedRealtime()) &&
            getSystemService(AudioManager::class.java)?.mode != AudioManager.MODE_IN_CALL

    fun endVoice(): Boolean {
        val now = SystemClock.elapsedRealtime()
        val key = voice?.key ?: return false
        if (connected !== this || absence.pending || now - endRequestedAt < 2000L) return false
        if (getSystemService(AudioManager::class.java)?.mode == AudioManager.MODE_IN_CALL) return false
        val request = HangUpAttempt(key, sessionGeneration, now)
        lastHangUp = request
        if (sendEnd(request)) return true

        // A notification update may temporarily omit actions or cancel the old PendingIntent.
        // Re-read once, never replay the old intent or carry a tap into another session.
        handler.postDelayed({
            if (eligible(request) && SystemClock.elapsedRealtime() - now <= 1000L) sendEnd(request)
        }, 350L)
        return false
    }

    private fun sendEnd(request: HangUpAttempt): Boolean {
        val notification = freshVoice(request.key)
        val end = notification?.let(::endAction)
        if (end == null || !sendAction(end)) {
            VoiceDiagnostics.w(this, TAG, "Hang-up unavailable or send failed")
            return false
        }
        voice = notification
        endRequestedAt = SystemClock.elapsedRealtime()
        clearMuteFeedback()
        VoiceDiagnostics.i(this, TAG, "Hang-up sent")
        handler.postDelayed({
            if (!eligible(request)) return@postDelayed
            val current = freshVoice(request.key) ?: return@postDelayed
            val action = endAction(current) ?: return@postDelayed
            voice = current
            VoiceDiagnostics.i(this, TAG, "Hang-up retry send=${sendAction(action)}")
            handler.postDelayed({
                if (connected === this && lastHangUp === request && sessionGeneration == request.generation &&
                    voice?.key == request.key && freshVoice(request.key) != null) {
                    VoiceDiagnostics.w(this, TAG, "Hang-up still unconfirmed after retry")
                }
            }, 2000L)
        }, 1800L)
        return true
    }
}
