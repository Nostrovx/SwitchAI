package com.wstxda.switchai.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import android.view.KeyEvent
import java.util.Locale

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
    private var session: MediaSession? = null
    private var pendingMedia: MediaController? = null
    private var pendingAt = 0L
    private var restoreMedia: MediaController? = null
    private var resumeHeld = false
    private var restoreGeneration = 0
    private var lastMuteAt = -1000L
    private var lastActionSignature = ""
    private var endRequestedAt = -10000L

    private fun isVoice(n: StatusBarNotification): Boolean =
        n.packageName == CHATGPT && n.notification.channelId == CHANNEL

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = this
        Log.i(TAG, "Notification listener connected")
        runCatching { activeNotifications.firstOrNull(::isVoice) }
            .getOrNull()?.let(::acceptVoice)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (isVoice(sbn)) acceptVoice(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (voice?.key != sbn.key) return
        voice = null
        endRequestedAt = -10000L
        lastActionSignature = ""
        releaseSession()
        Log.i(TAG, "Voice ended; media-key capture released")
        if (!resumeHeld) scheduleResume()
    }

    override fun onListenerDisconnected() {
        if (connected === this) connected = null
        voice = null
        pendingMedia = null
        restoreMedia = null
        resumeHeld = false
        restoreGeneration++
        releaseSession()
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (connected === this) connected = null
        handler.removeCallbacksAndMessages(null)
        releaseSession()
        super.onDestroy()
    }

    private fun acceptVoice(n: StatusBarNotification) {
        val fresh = voice == null
        voice = n
        val signature = n.notification.actions.orEmpty().joinToString(" | ") {
            "${it.title} (${semantic(it)})"
        }
        if (signature != lastActionSignature || fresh) {
            Log.i(TAG, "Voice actions: $signature")
            lastActionSignature = signature
        }
        if (fresh) {
            restoreGeneration++
            restoreMedia = pendingMedia?.takeIf { SystemClock.elapsedRealtime() - pendingAt <= 30000L }
            pendingMedia = null
            Log.i(TAG, "Voice active; restore target=${restoreMedia?.packageName ?: "none"}")
            startSession()
        }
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

    fun rememberPlayingMedia() {
        if (hasVoice()) return
        restoreGeneration++
        restoreMedia = null
        pendingAt = SystemClock.elapsedRealtime()
        pendingMedia = players().firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
        Log.i(TAG, "Before Voice: playing=${pendingMedia?.packageName ?: "none"}")
    }

    fun cancelPendingMedia() { pendingMedia = null }
    fun holdMediaResume() { resumeHeld = true }
    fun releaseMediaResume() {
        resumeHeld = false
        if (!hasVoice()) scheduleResume()
    }

    private fun scheduleResume() {
        val target = restoreMedia ?: return
        val generation = ++restoreGeneration
        handler.postDelayed(object : Runnable {
            private var retries = 0
            override fun run() {
                if (generation != restoreGeneration || hasVoice() || resumeHeld) return
                val mode = getSystemService(AudioManager::class.java)?.mode
                if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION) {
                    if (++retries <= 10) handler.postDelayed(this, 350L)
                    else { restoreMedia = null; Log.i(TAG, "Media resume skipped: communication audio remains active") }
                    return
                }
                restoreMedia = null
                val current = players()
                if (current.any { it.playbackState?.state == PlaybackState.STATE_PLAYING }) {
                    Log.i(TAG, "Media already playing; no resume needed")
                    return
                }
                // Exact same session only, never launch an unrelated player or restart stopped media.
                val match = current.firstOrNull { it.sessionToken == target.sessionToken } ?: return
                val state = match.playbackState ?: return
                if (state.state != PlaybackState.STATE_PAUSED) return
                if (state.actions and (PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE) == 0L) return
                runCatching { match.transportControls.play() }
                    .onSuccess { Log.i(TAG, "Resume sent to ${match.packageName}") }
                    .onFailure { Log.w(TAG, "Media resume failed", it) }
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
        return sendAction(end)
    }

    private fun toggleMute() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastMuteAt < 400L || !hasVoice()) return
        val actions = voice?.notification?.actions.orEmpty()
        val mute = actions.singleOrNull {
            val t = actionText(it)
            t.contains("mute") || semantic(it) == Notification.Action.SEMANTIC_ACTION_MUTE ||
                semantic(it) == Notification.Action.SEMANTIC_ACTION_UNMUTE
        } ?: run { Log.w(TAG, "No unambiguous mute action; not guessing"); return }
        lastMuteAt = now
        if (sendAction(mute)) {
            val unmute = actionText(mute).contains("unmute") ||
                semantic(mute) == Notification.Action.SEMANTIC_ACTION_UNMUTE
            // A short cue confirms dispatch, not a guaranteed remote microphone state.
            runCatching {
                val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 35)
                tone.startTone(if (unmute) ToneGenerator.TONE_PROP_ACK else ToneGenerator.TONE_PROP_BEEP2, 100)
                handler.postDelayed({ tone.release() }, 200L)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun startSession() {
        if (session != null) return
        runCatching {
            val capture = MediaSession(this, "VoiceFixMute")
            capture.setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val key = if (Build.VERSION.SDK_INT >= 33)
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    else mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    if (key == null) return false
                    if (key.keyCode !in setOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
                            KeyEvent.KEYCODE_HEADSETHOOK)) return false
                    if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) {
                        Log.i(TAG, "Voice media key ${key.keyCode}")
                        toggleMute()
                    }
                    return true
                }
                override fun onPlay() { toggleMute() }
                override fun onPause() { toggleMute() }
            }, handler)
            // Best-effort media-button routing: no audio focus or fake playback audio.
            capture.setPlaybackState(PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE)
                .setState(PlaybackState.STATE_PLAYING, 0L, 1f).build())
            session = capture
            capture.isActive = true
            Log.i(TAG, "Temporary media session active")
        }.onFailure { Log.w(TAG, "Could not activate media-key capture", it); releaseSession() }
    }

    private fun releaseSession() {
        session?.let { runCatching { it.isActive = false; it.release() } }
        session = null
    }
}
