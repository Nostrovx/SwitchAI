package com.wstxda.switchai.service

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal object VoiceDiagnostics {
    private const val LIMIT = 128 * 1024
    private val lock = Any()
    private fun file(context: Context) = File(context.filesDir, "voicefix-events.log")
    private fun append(context: Context, level: String, tag: String, message: String, error: Throwable? = null) {
        // Do not save exception messages, stack traces or raw notification content.
        val safe = message.replace('\n', ' ').replace('\r', ' ').take(350)
        val line = "${SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())} $level $tag: $safe" +
            (error?.let { " (${it.javaClass.simpleName})" } ?: "") + "\n"
        synchronized(lock) { runCatching {
            val f = file(context)
            if (f.length() + line.toByteArray().size > LIMIT) {
                val old = f.readBytes()
                val offset = (old.size - LIMIT / 2).coerceAtLeast(0)
                var first = offset
                while (first < old.size && old[first] != 10.toByte()) first++
                val keep = (first + 1).coerceAtMost(old.size)
                f.writeBytes(old.copyOfRange(keep, old.size))
            }
            f.appendText(line)
        } }
    }
    fun i(c: Context, tag: String, msg: String) { Log.i(tag, msg); append(c, "I", tag, msg) }
    fun d(c: Context, tag: String, msg: String) { Log.d(tag, msg); append(c, "D", tag, msg) }
    fun w(c: Context, tag: String, msg: String, error: Throwable? = null) {
        Log.w(tag, msg, error); append(c, "W", tag, msg, error)
    }
    fun read(c: Context): String = synchronized(lock) { runCatching { file(c).readText() }.getOrDefault("") }
    fun clear(c: Context) { synchronized(lock) { runCatching { file(c).delete() } } }
    fun status(c: Context): String {
        val service = VoiceControlService.connected
        return "Notification permission: ${if (VoiceNotificationRecovery.granted(c)) "granted" else "missing"}\n" +
            "Listener: ${if (service != null) "connected" else "disconnected"}\n" +
            "Shizuku: ${if (VoiceNotificationRecovery.available(c)) "available" else "unavailable / unauthorized"}\n" +
            "Voice: ${if (service?.hasVoice() == true) "active" else "not detected"}\n" +
            "HFP: ${service?.hfpStatus() ?: "listener disconnected"}"
    }
    fun snapshot(c: Context) = status(c) + "\n\n" + read(c).ifBlank { "No recorded events yet." }
}
