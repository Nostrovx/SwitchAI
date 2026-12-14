package com.wstxda.switchai.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.net.Uri
import com.wstxda.switchai.R
import com.wstxda.switchai.logic.openAssistant
import android.util.Log
import android.view.WindowManager
import androidx.lifecycle.Lifecycle
import com.wstxda.switchai.activity.AssistantActivity
import com.wstxda.switchai.logic.PreferenceHelper
import com.wstxda.switchai.utils.Constants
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
        const val LOCK_TAG = "SwitchAIKeyguard"
    }

    override fun onCreateInternal() {
        if (intent?.action != Intent.ACTION_VOICE_COMMAND) {
            Assistant.open(this)
            return
        }

        val commandStarted = SystemClock.elapsedRealtime()
        val prefs = PreferenceHelper(this)
        val chatgptVoice = prefs.getString(Constants.DIGITAL_ASSISTANT_SELECT_PREF_KEY, null) ==
            "chatgpt_assistant" && prefs.getBoolean(Constants.VOICE_INPUT_PREF_KEY, true)
        val controls = if (chatgptVoice) VoiceControlService.connected else null
        val endingVoice = controls?.hasVoice() == true


        // A trusted device can still have a visible keyguard and a sleeping display.
        val keyguard = getSystemService(KeyguardManager::class.java)
        val power = getSystemService(PowerManager::class.java)
        val screenWasOff = power?.isInteractive == false
        if (!endingVoice) controls?.rememberPlayingMedia(screenWasOff)
        val needsWake = keyguard?.isKeyguardLocked == true || screenWasOff
        Log.i(LOCK_TAG, "Voice command: keyguard=${keyguard?.isKeyguardLocked}, " +
            "deviceLocked=${keyguard?.isDeviceLocked}, interactive=${power?.isInteractive}")
        if (needsWake) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                setShowWhenLocked(true)
                setTurnScreenOn(true)
            } else {
                @Suppress("DEPRECATION")
                window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
            }
        }

        openAndFinish {
            if (endingVoice && controls != null) {
                // Never reset HFP during the live call: it may disrupt the microphone.
                controls.holdMediaResume()
                try {
                    if (controls.endVoice()) {
                        val ended = withTimeoutOrNull(6000L) {
                            while (controls.hasVoice()) delay(100L)
                            true
                        } == true
                        if (ended) {
                            // Wait until ChatGPT releases communication audio.
                            val audio = getSystemService(AudioManager::class.java)
                            withTimeoutOrNull(2500L) {
                                while (audio?.mode == AudioManager.MODE_IN_COMMUNICATION ||
                                    audio?.mode == AudioManager.MODE_IN_CALL) delay(100L)
                            }
                            resetHeadsetVoiceBeforeLaunch()
                        } else Log.w("VoiceFixControls", "End requested; Voice notification still active")
                    }
                } finally {
                    controls.releaseMediaResume()
                }
                return@openAndFinish
            }
            // Keep the Bluetooth acknowledgement before handing the route to ChatGPT.
            val handshakeStarted = SystemClock.elapsedRealtime()
            resetHeadsetVoiceBeforeLaunch(acknowledgementMs = 220L)
            Log.i("VoiceFixLaunch", "HFP reset: ${SystemClock.elapsedRealtime() - handshakeStarted} ms")
            if (!needsWake || awaitUsableDisplay(keyguard, power)) {
                Log.i("VoiceFixLaunch", "Dispatch after ${SystemClock.elapsedRealtime() - commandStarted} ms; wake=$needsWake")
                if (chatgptVoice) {
                    // Same exported deep link as ChatGPTAssistant, without another activity.
                    openAssistant(
                        intents = listOf(Intent(Intent.ACTION_VIEW, Uri.parse("https://chatgpt.com/voice")).apply {
                            setPackage("com.openai.chatgpt")
                        }),
                        errorMessage = R.string.assistant_application_not_found
                    )
                } else {
                    Assistant.open(this@AssistantService)
                }
                Log.i("VoiceFixLaunch", "Dispatch returned after ${SystemClock.elapsedRealtime() - commandStarted} ms")
            } else {
                controls?.cancelPendingMedia()
                Log.i(LOCK_TAG, "Launch cancelled: display/keyguard not ready")
            }
        }
    }

    private suspend fun awaitUsableDisplay(keyguard: KeyguardManager?, power: PowerManager?): Boolean {
        if (keyguard == null || power == null) {
            Log.w(LOCK_TAG, "Required Android system service unavailable")
            return false
        }
        // onCreate precedes onResume; the dismissal API requires a visible activity.
        val visible = withTimeoutOrNull(4000L) {
            while (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                !power.isInteractive) delay(50L)
            true
        } == true
        if (!visible) {
            Log.w(LOCK_TAG, "Timed out waiting for resumed activity/display")
            return false
        }
        // Never bypass authentication or automatically submit credentials.
        if (keyguard.isDeviceLocked) {
            Log.i(LOCK_TAG, "Device genuinely locked; authentication required")
            return false
        }
        if (!keyguard.isKeyguardLocked) return true

        val dismissed = withTimeoutOrNull(5000L) {
            suspendCancellableCoroutine<Boolean> { continuation ->
                val callback = object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() {
                        Log.i(LOCK_TAG, "Keyguard dismissal succeeded")
                        if (continuation.isActive) continuation.resume(true)
                    }
                    override fun onDismissCancelled() {
                        Log.i(LOCK_TAG, "Keyguard dismissal cancelled")
                        if (continuation.isActive) continuation.resume(false)
                    }
                    override fun onDismissError() {
                        Log.w(LOCK_TAG, "Keyguard dismissal refused")
                        if (continuation.isActive) continuation.resume(false)
                    }
                }
                try {
                    keyguard.requestDismissKeyguard(this@AssistantService, callback)
                } catch (e: Exception) {
                    Log.w(LOCK_TAG, "Keyguard dismissal failed", e)
                    if (continuation.isActive) continuation.resume(false)
                }
            }
        } == true
        if (!dismissed) return false

        // Ensure the keyguard transition has completed before launching another app.
        return withTimeoutOrNull(2000L) {
            while (keyguard.isKeyguardLocked || keyguard.isDeviceLocked ||
                !power.isInteractive) delay(50L)
            true
        } == true
    }

    @SuppressLint("MissingPermission") // Explicit runtime check below, before all Bluetooth calls.
    @Suppress("DEPRECATION")
    private suspend fun resetHeadsetVoiceBeforeLaunch(acknowledgementMs: Long = 300L) {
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
            if (started) delay(acknowledgementMs)
            val stopped = headset.stopVoiceRecognition(device)
            Log.i(TAG, "HFP stopVoiceRecognition=$stopped")
        } catch (e: Exception) {
            Log.w(TAG, "HFP reset failed; continue with ChatGPT", e)
        } finally {
            runCatching { adapter.closeProfileProxy(BluetoothProfile.HEADSET, headset) }
        }
    }
}
