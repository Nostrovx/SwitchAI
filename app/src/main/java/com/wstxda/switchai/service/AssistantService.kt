package com.wstxda.switchai.service

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.util.Log
import com.wstxda.switchai.activity.AssistantActivity
import com.wstxda.switchai.utils.Assistant
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Experimental HFP handshake. On a headset ACTION_VOICE_COMMAND, acknowledge
 * the Bluetooth voice-recognition session and close it BEFORE launching ChatGPT.
 * ChatGPT can then manage the audio path itself without us stopping its mic later.
 *
 * Bluetooth permission is opt-in: if it has not been granted, behave like v1.
 * Logcat: logcat -d -s SwitchAIHFP:I
 */
class AssistantService : AssistantActivity() {
    private companion object {
        const val TAG = "SwitchAIHFP"
    }

    override fun onCreateInternal() {
        if (intent?.action != Intent.ACTION_VOICE_COMMAND) {
            Assistant.open(this)
            return
        }

        openAndFinish {
            resetHeadsetVoiceBeforeLaunch()
            Assistant.open(this@AssistantService)
        }
    }

    @SuppressLint("MissingPermission") // Explicit runtime check below, before all Bluetooth calls.
    @Suppress("DEPRECATION")
    private suspend fun resetHeadsetVoiceBeforeLaunch() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.i(TAG, "Bluetooth CONNECT not granted; v1 fallback")
            return
        }

        val manager = getSystemService(BluetoothManager::class.java) ?: return
        val adapter = manager.adapter ?: return
        try {
            if (!adapter.isEnabled) return
            val mode = getSystemService(AudioManager::class.java)?.mode
            if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION) {
                Log.i(TAG, "Communication audio active; skip HFP reset")
                return
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Bluetooth access denied; v1 fallback", e)
            return
        }

        // Service binding is asynchronous; bounded timeout prevents blocking voice launch.
        val headset = withTimeoutOrNull(1500L) {
            suspendCancellableCoroutine<BluetoothHeadset?> { continuation ->
                val listener = object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                        if (profile != BluetoothProfile.HEADSET) return
                        if (continuation.isActive) {
                            continuation.resume(proxy as? BluetoothHeadset)
                        } else {
                            runCatching { adapter.closeProfileProxy(BluetoothProfile.HEADSET, proxy) }
                        }
                    }

                    override fun onServiceDisconnected(profile: Int) {
                        if (profile == BluetoothProfile.HEADSET && continuation.isActive) {
                            continuation.resume(null)
                        }
                    }
                }
                val requested = runCatching {
                    adapter.getProfileProxy(applicationContext, listener, BluetoothProfile.HEADSET)
                }.getOrDefault(false)
                if (!requested && continuation.isActive) continuation.resume(null)
            }
        }

        if (headset == null) {
            Log.i(TAG, "No HFP proxy; v1 fallback")
            return
        }

        try {
            val device = headset.connectedDevices.firstOrNull()
            if (device == null) {
                Log.i(TAG, "No connected HFP device; v1 fallback")
                return
            }

            // The headset already sent AT+BVRA=1. Acknowledge it in Android's
            // Bluetooth stack, then return to the idle voice-recognition state.
            val started = headset.startVoiceRecognition(device)
            Log.i(TAG, "HFP startVoiceRecognition=$started")
            if (started) delay(300L)
            val stopped = headset.stopVoiceRecognition(device)
            Log.i(TAG, "HFP stopVoiceRecognition=$stopped")
        } catch (e: Exception) {
            Log.w(TAG, "HFP reset failed; continue with ChatGPT", e)
        } finally {
            runCatching { adapter.closeProfileProxy(BluetoothProfile.HEADSET, headset) }
        }
    }
}
