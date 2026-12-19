package com.wstxda.switchai.service

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/** Session-scoped volume-to-mute adapter; never changes the global microphone state. */
internal class VoiceVolumeMonitor(private val context: Context) {
    // Service constructors run before Android attaches the base Context.
    // Acquire AudioManager only when a real Voice notification starts this monitor.
    private var audio: AudioManager? = null
    private val handler = Handler(Looper.getMainLooper())
    private var allowed: (() -> Boolean)? = null
    private var toggle: ((Boolean) -> Boolean)? = null
    private var route: Int? = null
    private var baseline: Levels? = null
    private val gestures = MuteGestures()
    private var restoreAttempts = 0
    private var lastRestoreAt = -10000L
    private data class Levels(val call: Int, val sco: Int?)

    private val poll = object : Runnable {
        override fun run() {
            if (allowed == null) return
            runCatching { sample() }.onFailure { VoiceDiagnostics.w(context, TAG, "Volume sample failed", it); resetRoute() }
            if (allowed != null) handler.postDelayed(this, if (route != null) 50L else 150L)
        }
    }

    fun start(allowed: () -> Boolean, toggle: (Boolean) -> Boolean) {
        stop()
        audio = runCatching { context.getSystemService(AudioManager::class.java) }
            .onFailure { VoiceDiagnostics.w(context, TAG, "Mute monitor unavailable: AudioManager lookup failed", it) }
            .getOrNull()
        if (audio == null) {
            VoiceDiagnostics.w(context, TAG, "Mute monitor unavailable; hang-up and media resume remain enabled")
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
        gestures.reset(SystemClock.elapsedRealtime())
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
        if (allowed?.invoke() != true || route == null || active != route || !gestures.speaker(now)) {
            VoiceDiagnostics.d(context, TAG, "HFP speaker ignored: route=$route active=$active or gesture guard")
            return
        }
        restoreAttempts = 0
        VoiceDiagnostics.i(context, TAG, "HFP speaker command accepted; volume delta not required")
        // Do not wait for the next poll or the gesture coalescing timer to restore gain.
        runCatching { sample() }.onFailure { VoiceDiagnostics.w(context, TAG, "Immediate volume sample failed", it) }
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
            VoiceDiagnostics.i(context, TAG, "Mute route changed: route=$active levels=$current")
            return
        }
        if (gestures.settling(now)) { baseline = current; return }
        val saved = baseline ?: return
        if (gestures.suppressDelta(now)) {
            if (current != saved && restoreAttempts < MAX_RESTORES) restore(saved, current)
            return
        }
        if (!gestures.pending && restoreAttempts >= MAX_RESTORES && current != saved) {
            VoiceDiagnostics.w(context, TAG, "Volume restoration incomplete: wanted $saved, actual $current")
            baseline = current
            restoreAttempts = 0
            return
        }
        if (!gestures.pending) restoreAttempts = 0
        if (current != saved) {
            gestures.delta(now)
            if (restoreAttempts < MAX_RESTORES) restore(saved, current)
        }
        gestures.dispatch(now) { explicit ->
            VoiceDiagnostics.i(context, TAG, "Voice mute gesture (${if (explicit) "HFP command" else "volume delta"}): $saved -> $current")
            allowed?.invoke() == true && headsetRoute() == active && toggle?.invoke(explicit) == true
        }?.let { VoiceDiagnostics.i(context, TAG, "Voice mute action sent=$it") }
    }

    fun suppressFeedbackEcho() {
        if (allowed?.invoke() == true && route != null) gestures.feedback(SystemClock.elapsedRealtime())
    }

    private fun restore(saved: Levels, current: Levels) {
        val a = audio ?: return
        if (allowed?.invoke() != true || route == null || headsetRoute() != route) return
        val now = SystemClock.elapsedRealtime()
        if (restoreAttempts > 0 && now - lastRestoreAt < 100L) return
        lastRestoreAt = now
        restoreAttempts++
        runCatching {
            if (saved.call != current.call) a.setStreamVolume(AudioManager.STREAM_VOICE_CALL, saved.call, 0)
            // Some OEM builds expose SCO as a separate index; restore only if it still differs.
            val sco = saved.sco
            if (sco != null && runCatching { a.getStreamVolume(SCO_STREAM) }.getOrNull() != sco) {
                a.setStreamVolume(SCO_STREAM, sco, 0)
            }
            VoiceDiagnostics.d(context, TAG, "Restored call volume to $saved")
        }.onFailure { VoiceDiagnostics.w(context, TAG, "Call-volume restore failed", it) }
    }

    private companion object {
        const val TAG = "VoiceFixControls"
        const val MAX_RESTORES = 6
        // Framework's legacy Bluetooth SCO stream; not exposed as a public SDK constant.
        const val SCO_STREAM = 6
    }
}
