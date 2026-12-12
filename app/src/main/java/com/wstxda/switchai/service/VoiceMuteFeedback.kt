package com.wstxda.switchai.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/** Short local PCM tones, with no focus request, global volume change or route override. */
internal class VoiceMuteFeedback(private val context: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private var track: AudioTrack? = null

    @Suppress("DEPRECATION")
    private fun headsetActive(): Boolean {
        val audio = context.getSystemService(AudioManager::class.java) ?: return false
        if (audio.mode != AudioManager.MODE_IN_COMMUNICATION) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val type = audio.communicationDevice?.type
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET
        } else audio.isBluetoothScoOn
    }

    fun play(muted: Boolean) {
        stop()
        runCatching {
            if (!headsetActive()) return
            val rate = 16000
            val duration = if (muted) 250 else 115
            val frequency = if (muted) 440.0 else 880.0
            val pcm = ShortArray(rate * duration / 1000) { i ->
                val ms = i * 1000.0 / rate
                val local = if (muted && ms >= 150.0) ms - 150.0 else ms
                val length = if (muted) 100.0 else 115.0
                val envelope = if (local >= length) 0.0 else min(1.0, min(local / 8.0, (length - local) / 8.0))
                (sin(2.0 * PI * frequency * i / rate) * envelope * 10500.0).toInt().toShort()
            }
            val output = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build()
            track = output
            check(output.state == AudioTrack.STATE_INITIALIZED ||
                output.state == AudioTrack.STATE_NO_STATIC_DATA)
            check(output.write(pcm, 0, pcm.size) == pcm.size)
            output.setVolume(0.7f) // Private track gain, not the call stream volume.
            output.play()
            handler.postDelayed({ if (track === output) stop() }, duration.toLong() + 150L)
            Log.i("VoiceFixControls", "Playing ${if (muted) "mute double" else "unmute single"} confirmation tone")
        }.onFailure {
            stop()
            Log.w("VoiceFixControls", "Mute feedback unavailable", it)
        }
    }

    fun stop() {
        handler.removeCallbacksAndMessages(null)
        val output = track
        track = null
        if (output != null) {
            runCatching { output.stop() }
            runCatching { output.release() }
        }
    }
}
