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
                    .onFailure { Log.w(TAG, "Health check failed", it) }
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
            }.onFailure { Log.w(TAG, "Media tracking failed", it) }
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
            .onSuccess { Log.i(TAG, "Keeping media paused during Voice: ${match.packageName}") }
            .onFailure { Log.w(TAG, "Media pause failed", it) }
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
        Log.i(TAG, "Notification listener connected")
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
            muteFeedback.playSession(opening = false)
        }
        headsetSession = false
        hfpMonitor.stop()
        lastPlaying = null
        launchGraceUntil = SystemClock.elapsedRealtime() + 10000L
        Log.i(TAG, "Voice ended; HFP monitor released")
        if (!resumeHeld) scheduleResume()
        scheduleScreenRestore()
    }

    override fun onListenerDisconnected() {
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
    }

    override fun onDestroy() {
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
        val fresh = voice == null
        voice = n
        confirmMuteIfChanged(n)
        val signature = n.notification.actions.orEmpty().joinToString(" | ") {
            "${it.title} (${semantic(it)})"
        }
        if (signature != lastActionSignature || fresh) {
            Log.i(TAG, "Voice actions: $signature")
            lastActionSignature = signature
        }
        if (fresh) {
            restoreGeneration++
            val now = SystemClock.elapsedRealtime()
            if (pendingAt > 0L && now - pendingAt in 0L..30000L) {
                Log.i("VoiceFixLaunch", "Voice notification after ${now - pendingAt} ms from headset launch preparation")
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
            Log.i(TAG, "Voice active; restore target=${restoreMedia?.packageName ?: "none"}")
            val voiceKey = n.key
            // Capture the route after it has settled.
            for (delayMs in listOf(1500L, 4000L)) handler.postDelayed({
                if (connected === this && voice?.key == voiceKey) runCatching { VoiceAudioInfo.capture(this) }
            }, delayMs)
            lastMuteAt = -10000L
            // Mute is optional; a failure must never prevent the HFP hang-up monitor.
            runCatching {
                volumeMonitor.start(
                    allowed = { voice?.key == voiceKey && SystemClock.elapsedRealtime() - endRequestedAt >= 1800L },
                    toggle = { toggleMute() }
                )
            }.onFailure {
                Log.w(TAG, "Mute monitor start failed; keeping hang-up available", it)
                volumeMonitor.stop()
            }
            hfpMonitor.start(onSpeakerVolume = {
                runCatching { volumeMonitor.speakerEvent() }
                    .onFailure { Log.w(TAG, "Mute gesture failed", it) }
            }) {
                if (voice?.key != voiceKey) return@start
                // Do not interfere with ordinary cellular calls.
                if (getSystemService(AudioManager::class.java)?.mode == AudioManager.MODE_IN_CALL) {
                    Log.i(TAG, "HFP hang-up ignored: telephone call active")
                    return@start
                }
                Log.i(TAG, "HFP hang-up received; requesting ChatGPT Hang Up")
                endVoice()
            }
            startSessionFeedback(voiceKey, announceStart)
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
                        routeSince = now
                    }
                } else routeSince = 0L
                if (now < deadline) handler.postDelayed(this, 150L)
                else Log.i(TAG, "Opening chime skipped: Bluetooth route not ready")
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
        Log.w(TAG, "Cannot inspect media sessions", it)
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
        Log.i(TAG, "Screen initially off=$screenWasOff")
        launchGraceUntil = pendingAt + 30000L
        pendingMedia = players().firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
        Log.i(TAG, "Before Voice: playing=${pendingMedia?.packageName ?: "none"}")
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
                Log.i(TAG, "Screen restoration: $result")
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
                Log.i(TAG, "Media resume: $reason")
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
            Log.i(TAG, "Action requires device authentication; skipped")
            return false
        }
        val pending = action.actionIntent ?: return false
        pending.send()
        Log.i(TAG, "Sent Voice action: ${action.title}")
        true
    }.getOrElse { Log.w(TAG, "Voice action failed", it); false }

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
        Log.i(TAG, "ChatGPT confirmed microphone ${if (request.muted) "muted" else "unmuted"}")
        volumeMonitor.suppressFeedbackEcho()
        muteFeedback.play(request.muted)
    }

    private fun toggleMute(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (!hasVoice() || now - lastMuteAt < 850L || now - endRequestedAt < 1800L) return false
        if (muteRequest != null) return false
        val notification = voice ?: return false
        val mute = muteAction(notification) ?: run {
            Log.w(TAG, "No unambiguous native mute action"); return false
        }
        val request = MuteRequest(notification.key, !actionText(mute).startsWith("unmute"), now)
        muteRequest = request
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
                Log.w(TAG, "Mute action not confirmed by ChatGPT; no confirmation sound")
            }
        }, 2500L)
        return true
    }

    fun endVoice(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - endRequestedAt < 1200L) return false
        val actions = voice?.notification?.actions.orEmpty()
        val end = actions.singleOrNull {
            val t = actionText(it)
            t == "end" || t == "end call" || t == "hang up" || t == "hangup" ||
                t == "disconnect" || t == "stop" || t == "close" || t == "end session" ||
                t == "end voice chat" || t == "end voice mode" ||
                semantic(it) == Notification.Action.SEMANTIC_ACTION_STOP ||
                t.startsWith("end conversation") || t.startsWith("end voice") ||
                t.startsWith("stop voice") || t.startsWith("leave voice")
        } ?: run { Log.w(TAG, "No unambiguous end action; not guessing"); return false }
        endRequestedAt = now
        clearMuteFeedback()
        return sendAction(end)
    }

}
