package com.wstxda.switchai.service

import android.os.IBinder
import android.os.SystemClock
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
                    "-T", "1", "-s", "bt_btif_hf:V", "oplus_btif_hf:V", "HeadsetStateMachine:V", "VoiceFixProbe:I", "*:S").redirectErrorStream(true).start()
                child = running
                synchronized(this) {
                    if (generation != token) { running.destroy(); return@Thread }
                    process = running
                }
                val probe = HfpProbe(SystemClock.elapsedRealtimeNanos())
                val events = HfpEvents(startedAt)
                heartbeat = Thread({
                    try {
                        while (!Thread.currentThread().isInterrupted) {
                            val alive = synchronized(this) { generation == token && process === running && running.isAlive }
                            if (!alive) break
                            Log.i("VoiceFixProbe", probe.message(SystemClock.elapsedRealtime()))
                            Thread.sleep(2000L)
                        }
                    } catch (_: Exception) { /* Worker exit or dead callback. */ }
                }, "voicefix-hfp-heartbeat").apply { isDaemon = true; start() }
                running.inputStream.bufferedReader().use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (probe.received(line, SystemClock.elapsedRealtime())) {
                            callback.onReady(true)
                            continue
                        }
                        val (event, time) = events.read(line, System.currentTimeMillis()) ?: continue
                        when (event) {
                            HfpEvent.HANG_UP -> callback.onHangUp(time)
                            HfpEvent.SPEAKER -> callback.onSpeakerVolume(time)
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

    override fun destroy() {
        stopMonitor()
        exitProcess(0)
    }
}
