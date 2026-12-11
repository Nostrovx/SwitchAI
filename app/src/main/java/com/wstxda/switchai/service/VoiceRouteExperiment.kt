package com.wstxda.switchai.service

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log

internal object VoiceRouteExperiment {
    private fun prefs(c: Context) = c.getSharedPreferences("voicefix_route_experiment", Context.MODE_PRIVATE)
    fun enabled(c: Context) = prefs(c).getBoolean("enabled", false)
    fun setEnabled(c: Context, enabled: Boolean) { prefs(c).edit().putBoolean("enabled", enabled).apply() }
    fun result(c: Context) = prefs(c).getString("result", "Not tested") ?: "Not tested"
    private fun record(c: Context, value: String) {
        prefs(c).edit().putString("result", value).apply()
        Log.i("VoiceFixAudio", value)
    }
    private var requested = false
    private var targetId = -1
    private var requestAudio: AudioManager? = null
    fun attempt(c: Context) {
        if (!enabled(c) || Build.VERSION.SDK_INT < 31 || requested) return
        runCatching {
            val audio = c.getSystemService(AudioManager::class.java) ?: return
            if (audio.mode != AudioManager.MODE_IN_COMMUNICATION || audio.communicationDevice?.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                record(c, "Skipped: no active Bluetooth call route"); return
            }
            val media = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
            val eligible = audio.availableCommunicationDevices
            val target = eligible.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && media.any { m -> m.id == it.id } }
            if (target == null) {
                record(c, "A2DP media outputs: ${media.size}; Android exposes no A2DP communication route. HFP unchanged.")
                return
            }
            requested = audio.setCommunicationDevice(target)
            targetId = if (requested) target.id else -1
            requestAudio = if (requested) audio else null
            record(c, if (requested) "A2DP request accepted; verifying actual route" else "Android rejected A2DP request; HFP unchanged")
        }.onFailure { record(c, "Route request unavailable: ${it.javaClass.simpleName}") }
    }
    fun verify(c: Context) {
        if (Build.VERSION.SDK_INT < 31 || !requested) return
        val audio = c.getSystemService(AudioManager::class.java)
        if (!enabled(c) || audio == null || audio.mode != AudioManager.MODE_IN_COMMUNICATION || audio.communicationDevice?.id != targetId) {
            stop(c)
            record(c, "A2DP not selected or test disabled; released request to restore normal routing")
        } else record(c, "A2DP selected as communication output; codec and microphone not verified. Test sound and gestures.")
    }
    fun stop(c: Context) {
        if (!requested) return
        requested = false; targetId = -1
        val owner = requestAudio; requestAudio = null
        if (Build.VERSION.SDK_INT >= 31) runCatching { owner?.clearCommunicationDevice() }
    }
}
