package com.wstxda.switchai.service

import android.content.Context
import android.media.AudioManager

/** Only incoming headset commands can toggle mute. Never write system volume. */
internal class VoiceVolumeMonitor(private val context: Context) {
    private var allowed: (() -> Boolean)? = null
    private var toggle: ((Boolean) -> Boolean)? = null
    fun start(allowed: () -> Boolean, toggle: (Boolean) -> Boolean) {
        this.allowed = allowed
        this.toggle = toggle
    }
    fun stop() { allowed = null; toggle = null }
    fun suppressFeedbackEcho() = Unit
    fun speakerEvent() {
        val audio = context.getSystemService(AudioManager::class.java)
        if (allowed?.invoke() != true || audio?.mode == AudioManager.MODE_IN_CALL) {
            VoiceDiagnostics.i(context, "VoiceFixControls", "HFP speaker rejected: inactive session or cellular call")
            return
        }
        val sent = toggle?.invoke(true) == true
        VoiceDiagnostics.i(context, "VoiceFixControls", "HFP speaker mute action sent=$sent")
    }
}
