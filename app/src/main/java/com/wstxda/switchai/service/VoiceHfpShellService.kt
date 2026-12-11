package com.wstxda.switchai.service

import android.os.IBinder
import androidx.annotation.Keep
import kotlin.system.exitProcess

/** Shizuku user service: read one Bluetooth log tag; never persist or return raw logs. */
@Keep
class VoiceHfpShellService : IVoiceHfpMonitor.Stub() {
    private var generation = 0L
    private var process: Process? = null
    private var callbackBinder: IBinder? = null
    private var death: IBinder.DeathRecipient? = null

    @Synchronized
    override fun start(callback: IVoiceHfpCallback) {
        stopMonitor()
        val token = ++generation
        val startedAt = System.currentTimeMillis()
        val binder = callback.asBinder()
        val recipient = IBinder.DeathRecipient { synchronized(this) {
            if (generation == token) stopMonitor()
        } }
        try {
            binder.linkToDeath(recipient, 0)
        } catch (_: Exception) { return }
        callbackBinder = binder
        death = recipient
        Thread({
            var child: Process? = null
            try {
                // -T 1 follows live events; reject any buffered event from before start.
                val running = ProcessBuilder("/system/bin/logcat", "-b", "main", "-v", "epoch",
                    "-T", "1", "-s", "bt_btif_hf:D", "*:S").redirectErrorStream(true).start()
                child = running
                synchronized(this) {
                    if (generation != token) { running.destroy(); return@Thread }
                    process = running
                }
                callback.onReady(true)
                var lastEvent = 0L
                var lastSpeaker = 0L
                running.inputStream.bufferedReader().use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        // Canonical bt_btif_hf only, not the duplicate oplus_btif_hf entry.
                        val hangUp = line.contains("HF Upstream event:BTA_AG_AT_CHUP_EVT(")
                        val speaker = line.contains("HF Upstream event:BTA_AG_SPK_EVT(") ||
                            line.contains("HF Upstream event:BTA_AG_AT_VGS_EVT(")
                        if (!hangUp && !speaker) continue
                        val stamp = line.trimStart().substringBefore(' ').toDoubleOrNull() ?: continue
                        val eventMs = (stamp * 1000).toLong()
                        val age = System.currentTimeMillis() - eventMs
                        if (eventMs < startedAt || age !in 0L..3000L) continue
                        if (hangUp) {
                            if (eventMs - lastEvent < 1000L) continue
                            lastEvent = eventMs
                            callback.onHangUp(eventMs)
                        } else {
                            if (eventMs - lastSpeaker < 250L) continue
                            lastSpeaker = eventMs
                            callback.onSpeakerVolume(eventMs)
                        }
                    }
                }
            } catch (_: Exception) {
                if (child == null) runCatching { callback.onReady(false) }
            } finally {
                child?.destroy()
                synchronized(this) {
                    if (generation == token) {
                        stopMonitor()
                        runCatching { callback.onStopped() }
                    }
                }
            }
        }, "voicefix-hfp-logcat").apply { isDaemon = true; start() }
    }

    @Synchronized
    private fun stopMonitor() {
        ++generation
        process?.destroy()
        process = null
        val binder = callbackBinder
        val recipient = death
        if (binder != null && recipient != null) runCatching { binder.unlinkToDeath(recipient, 0) }
        callbackBinder = null
        death = null
    }

    override fun destroy() {
        stopMonitor()
        exitProcess(0)
    }
}
