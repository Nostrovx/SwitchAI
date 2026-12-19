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

    fun isHeadsetActive(): Boolean = runCatching { headsetActive() }.getOrDefault(false)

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
            if (!headsetActive()) {
                VoiceDiagnostics.w(context, "VoiceFixControls", "Mute confirmation chime skipped: no communication headset")
                return
            }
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
            output.setVolume(gain("mute", 70))
            output.play()
            handler.postDelayed({ if (track === output) stop() }, duration.toLong() + 150L)
            VoiceDiagnostics.i(context, "VoiceFixControls", "Playing ${if (muted) "mute double" else "unmute single"} confirmation tone")
        }.onFailure {
            stop()
            VoiceDiagnostics.w(context, "VoiceFixControls", "Mute feedback unavailable", it)
        }
    }

    /** Original three-note cues; private gain, no audio focus or global route changes. */
    fun playSession(opening: Boolean): Boolean {
        stop()
        return runCatching {
            val audio = context.getSystemService(AudioManager::class.java) ?: return false
            val communication = headsetActive()
            if (audio.mode == AudioManager.MODE_IN_CALL) return false
            // If SCO has already ended, a closing tone can use a connected media headset.
            // Use only an unambiguous Bluetooth output, never intentionally use the speaker.
            val mediaDevice = if (!communication && !opening && audio.mode == AudioManager.MODE_NORMAL) {
                audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { device ->
                    device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                            device.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                }.singleOrNull()
            } else null
            if (!communication && mediaDevice == null) return false
            val rate = 16000
            val frequencies = if (opening) doubleArrayOf(600.0, 900.0, 1200.0)
                else doubleArrayOf(1200.0, 900.0, 600.0)
            val noteMs = 85
            val gapMs = 25
            val stepMs = noteMs + gapMs
            val duration = stepMs * 2 + noteMs
            val pcm = ShortArray(rate * duration / 1000) { i ->
                val ms = i * 1000.0 / rate
                val note = (ms / stepMs).toInt()
                val local = ms - note * stepMs
                if (note !in frequencies.indices || local >= noteMs) 0.toShort()
                else {
                    val envelope = min(1.0, min(local / 8.0, (noteMs - local) / 8.0))
                    (sin(2.0 * PI * frequencies[note] * local / 1000.0) * envelope * (if (opening) 9000.0 else 27000.0)).toInt().toShort()
                }
            }
            val output = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(if (communication) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2).build()
            track = output
            check(output.state == AudioTrack.STATE_INITIALIZED || output.state == AudioTrack.STATE_NO_STATIC_DATA)
            if (mediaDevice != null) check(output.setPreferredDevice(mediaDevice))
            check(output.write(pcm, 0, pcm.size) == pcm.size)
            output.setVolume(if (opening) gain("open", 70) else gain("close", 100))
            output.play()
            handler.postDelayed({ if (track === output) stop() }, duration.toLong() + 150L)
            val stream = if (communication) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC
            VoiceDiagnostics.i(context, "VoiceFixControls", "Chime stream=$stream volume=${audio.getStreamVolume(stream)}/${audio.getStreamMaxVolume(stream)} preferred=${mediaDevice?.type}")
            handler.postDelayed({
                if (track === output) VoiceDiagnostics.i(context, "VoiceFixControls", "Chime routed device type=${output.routedDevice?.type}")
            }, 100L)
            VoiceDiagnostics.i(context, "VoiceFixControls", "Playing Voice ${if (opening) "open" else "close"} chime via ${if (communication) "communication" else "Bluetooth media preference"}")
            true
        }.getOrElse {
            stop()
            VoiceDiagnostics.w(context, "VoiceFixControls", "Session feedback unavailable", it)
            false
        }
    }

    private fun gain(key: String, fallback: Int): Float = context
        .getSharedPreferences("voicefix_chime_gain", Context.MODE_PRIVATE)
        .getInt(key, fallback).coerceIn(0, 100) / 100f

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
