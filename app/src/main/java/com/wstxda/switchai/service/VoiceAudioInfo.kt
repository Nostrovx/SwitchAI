package com.wstxda.switchai.service

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log
import java.text.DateFormat
import java.util.Date

/** Observe only; advertised device rates are not the negotiated Bluetooth codec. */
internal object VoiceAudioInfo {
    private fun prefs(c: Context) = c.getSharedPreferences("voicefix_audio_info", Context.MODE_PRIVATE)
    fun capture(c: Context) {
        val result = runCatching {
            val a = c.getSystemService(AudioManager::class.java) ?: return
            if (a.mode != AudioManager.MODE_IN_COMMUNICATION) "No active communication route"
            else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val d = a.communicationDevice
                if (d == null) "Communication output unavailable"
                else {
                    val type = when (d.type) {
                        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth HFP/SCO (call audio)"
                        AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth LE headset"
                        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP (media audio)"
                        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone speaker"
                        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Phone earpiece"
                        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headset"
                        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired headphones"
                        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB headset"
                        else -> "Audio device type ${d.type}"
                    }
                    val rates = d.sampleRates.takeIf { it.isNotEmpty() }?.joinToString { "${it / 1000.0} kHz" }
                    "$type${rates?.let { " · advertised rates: $it" } ?: ""}"
                }
            } else {
                @Suppress("DEPRECATION")
                if (a.isBluetoothScoOn) "Bluetooth HFP/SCO (call audio)" else "No Bluetooth SCO reported"
            }
        }.getOrElse { "Audio route unavailable" }
        prefs(c).edit().putString("route", result).putLong("time", System.currentTimeMillis()).apply()
        Log.i("VoiceFixAudio", "$result; negotiated codec not exposed by AudioManager")
    }
    fun summary(c: Context): String {
        val p = prefs(c)
        val time = p.getLong("time", 0L)
        return if (time == 0L) "No Voice route recorded yet" else
            "${p.getString("route", "Unknown")}\n${DateFormat.getDateTimeInstance().format(Date(time))}"
    }
}
