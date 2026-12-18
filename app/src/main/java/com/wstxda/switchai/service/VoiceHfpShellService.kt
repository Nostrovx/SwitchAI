package com.wstxda.switchai.service

import android.os.IBinder
import android.util.Log
import androidx.annotation.Keep
import kotlin.system.exitProcess

/** Shizuku user service: read narrowly filtered Bluetooth log tags; never persist or return raw logs. */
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
            var heartbeat: Thread? = null
            try {
                // -T 1 follows live events; reject any buffered event from before start.
                val running = ProcessBuilder("/system/bin/logcat", "-b", "main", "-b", "system", "-v", "epoch",
                    "-T", "1", "-s", "bt_btif_hf:V", "oplus_btif_hf:V", "HeadsetStateMachine:V", "*:S").redirectErrorStream(true).start()
                child = running
                synchronized(this) {
                    if (generation != token) { running.destroy(); return@Thread }
                    process = running
                }
                callback.onReady(true)
                heartbeat = Thread({
                    try {
                        while (!Thread.currentThread().isInterrupted) {
                            Thread.sleep(2000L)
                            val alive = synchronized(this) { generation == token && process === running && running.isAlive }
                            if (!alive) break
                            callback.onReady(true)
                        }
                    } catch (_: Exception) { /* Worker exit or dead callback. */ }
                }, "voicefix-hfp-heartbeat").apply { isDaemon = true; start() }
                var lastEvent = 0L
                var lastSpeaker = 0L
                running.inputStream.bufferedReader().use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        // Preserve the original canonical hang-up path. For speaker gain,
                        // accept the OEM duplicate or Android's incoming stack event too.
                        val canonical = line.contains(" bt_btif_hf:")
                        val oplus = line.contains(" oplus_btif_hf:")
                        val hangUp = (canonical && line.contains("HF Upstream event:BTA_AG_AT_CHUP_EVT(")) ||
                            (oplus && line.contains("event = BTA_AG_AT_CHUP_EVT("))
                        val nativeSpeaker = (canonical || oplus) && line.contains("HF Upstream event:") && (
                            line.contains("BTA_AG_SPK_EVT(") || line.contains("BTA_AG_AT_VGS_EVT("))
                        val stackSpeaker = line.contains(" HeadsetStateMachine:") &&
                            line.contains("STACK_EVENT:") && SPEAKER_STACK_EVENT.containsMatchIn(line)
                        val speaker = nativeSpeaker || stackSpeaker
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
                            // Native, Oplus and Java logs can describe the same command.
                            // The app-side suppression window also covers delayed volume echoes.
                            if (eventMs - lastSpeaker < 500L) continue
                            lastSpeaker = eventMs
                            Log.i("VoiceFixHfp", "Incoming speaker command: ${if (stackSpeaker) "stack" else if (oplus) "oplus" else "native"}")
                            callback.onSpeakerVolume(eventMs)
                        }
                    }
                }
            } catch (_: Exception) {
                if (child == null) runCatching { callback.onReady(false) }
            } finally {
                heartbeat?.interrupt()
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

    private companion object {
        // AOSP speaker volume type is 0; microphone gain (1) is NOT a mute gesture.
        private val SPEAKER_STACK_EVENT = Regex("""EVENT_TYPE_VOLUME_CHANGED(?:\[\d+\])?,\s*valInt=0(?:,|\s|$)""")
    }

    override fun destroy() {
        stopMonitor()
        exitProcess(0)
    }
}
