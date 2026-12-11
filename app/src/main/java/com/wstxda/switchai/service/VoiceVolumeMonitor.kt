package com.wstxda.switchai.service

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/** Session-scoped volume-to-mute adapter; never changes the global microphone state. */
internal class VoiceVolumeMonitor(private val context: Context) {
    // Service constructors run before Android attaches the base Context.
    // Acquire AudioManager only when a real Voice notification starts this monitor.
    private var audio: AudioManager? = null
    private val handler = Handler(Looper.getMainLooper())
    private var allowed: (() -> Boolean)? = null
    private var toggle: (() -> Boolean)? = null
    private var route: Int? = null
    private var baseline: Levels? = null
    private var armAt = 0L
    private var pendingAt = 0L
    private var suppressUntil = 0L
    private var restoreAttempts = 0
    private data class Levels(val call: Int, val sco: Int?)

    private val poll = object : Runnable {
        override fun run() {
            if (allowed == null) return
            runCatching { sample() }.onFailure { Log.w(TAG, "Volume sample failed", it); resetRoute() }
            if (allowed != null) handler.postDelayed(this, 150L)
        }
    }

    fun start(allowed: () -> Boolean, toggle: () -> Boolean) {
        stop()
        audio = runCatching { context.getSystemService(AudioManager::class.java) }
            .onFailure { Log.w(TAG, "Mute monitor unavailable: AudioManager lookup failed", it) }
            .getOrNull()
        if (audio == null) {
            Log.w(TAG, "Mute monitor unavailable; hang-up and media resume remain enabled")
            return
        }
        this.allowed = allowed
        this.toggle = toggle
        handler.post(poll)
    }

    fun stop() {
        handler.removeCallbacks(poll)
        allowed = null
        toggle = null
        audio = null
        resetRoute()
    }

    private fun resetRoute() {
        route = null
        baseline = null
        armAt = 0L
        pendingAt = 0L
        suppressUntil = 0L
        restoreAttempts = 0
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun headsetRoute(): Int? {
        val a = audio ?: return null
        if (a.mode != AudioManager.MODE_IN_COMMUNICATION) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val device = a.communicationDevice ?: return null
            return if (device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                device.type == AudioDeviceInfo.TYPE_BLE_HEADSET) device.id else null
        }
        return if (a.isBluetoothScoOn) -1 else null
    }

    private fun levels(): Levels? {
        val a = audio ?: return null
        return Levels(a.getStreamVolume(AudioManager.STREAM_VOICE_CALL),
            runCatching { a.getStreamVolume(SCO_STREAM) }.getOrNull())
    }

    fun speakerEvent() {
        val now = SystemClock.elapsedRealtime()
        val active = runCatching { headsetRoute() }.getOrNull()
        if (allowed?.invoke() != true || route == null || active != route ||
            now < armAt || now < suppressUntil) return
        if (pendingAt == 0L) pendingAt = now
        Log.d(TAG, "HFP speaker-volume event")
    }

    private fun sample() {
        if (allowed?.invoke() != true) { resetRoute(); return }
        val now = SystemClock.elapsedRealtime()
        val active = headsetRoute()
        if (active == null) { resetRoute(); return }
        val current = levels() ?: return
        if (route != active || baseline == null) {
            resetRoute()
            route = active
            baseline = current
            armAt = now + 1800L
            return
        }
        if (now < armAt) { baseline = current; return }
        val saved = baseline ?: return
        if (now < suppressUntil) {
            // Restore any delayed duplicate delta once more, never trigger a second mute.
            if (current != saved && restoreAttempts < 2) restore(saved, current)
            return
        }
        if (restoreAttempts != 0) {
            // A rejected restoration must not become an endless stream of mute events.
            baseline = current
            restoreAttempts = 0
            return
        }
        if (current != saved && pendingAt == 0L) pendingAt = now
        if (pendingAt == 0L || now - pendingAt < 220L) return
        pendingAt = 0L
        suppressUntil = now + 850L
        restoreAttempts = 0
        Log.i(TAG, "Voice volume gesture: $saved -> $current")
        if (current != saved) restore(saved, current)
        else restoreAttempts = 1 // rebase at the end of the debounce window
        if (allowed?.invoke() == true && headsetRoute() == active) toggle?.invoke()
    }

    private fun restore(saved: Levels, current: Levels) {
        val a = audio ?: return
        restoreAttempts++
        if (allowed?.invoke() != true || route == null || headsetRoute() != route) return
        runCatching {
            if (saved.call != current.call) a.setStreamVolume(AudioManager.STREAM_VOICE_CALL, saved.call, 0)
            // Some OEM builds expose SCO as a separate index; restore only if it still differs.
            val sco = saved.sco
            if (sco != null && runCatching { a.getStreamVolume(SCO_STREAM) }.getOrNull() != sco) {
                a.setStreamVolume(SCO_STREAM, sco, 0)
            }
            Log.d(TAG, "Restored call volume to $saved")
        }.onFailure { Log.w(TAG, "Call-volume restore failed", it) }
    }

    private companion object {
        const val TAG = "VoiceFixControls"
        // Framework's legacy Bluetooth SCO stream; not exposed as a public SDK constant.
        const val SCO_STREAM = 6
    }
}
