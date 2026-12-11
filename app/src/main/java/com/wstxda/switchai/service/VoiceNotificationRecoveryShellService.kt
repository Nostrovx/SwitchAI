package com.wstxda.switchai.service

import androidx.annotation.Keep
import kotlin.system.exitProcess

/** Fixed owner-user component; no arbitrary shell commands. */
@Keep
class VoiceNotificationRecoveryShellService : IVoiceNotificationRecovery.Stub() {
    private val component = "com.wstxda.switchai.voicefix2/com.wstxda.switchai.service.VoiceControlService"
    private fun run(vararg args: String): Pair<Int, String>? = runCatching {
        val p = ProcessBuilder(listOf("/system/bin/timeout", "4") + args).redirectErrorStream(true).start()
        try {
            val output = p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor() to output
        } finally { p.destroy() }
    }.getOrNull()
    override fun repair(): String {
        val result = run("/system/bin/cmd", "notification", "allow_listener", component, "0")
            ?: return "Shell command unavailable"
        if (result.first != 0 || result.second.contains("permission denied", ignoreCase = true)) return "Shell grant failed (${result.first})"
        // Don't return the notification dump: expose only the binding of our own listener.
        val dump = run("/system/bin/dumpsys", "notification") ?: return "Grant sent; binding check unavailable"
        if (dump.first != 0) return "Grant sent; binding check failed"
        val bound = dump.second.lineSequence().any { it.contains(component) && it.contains("INotificationListener") && it.contains("Proxy") }
        return if (bound) "Android reports listener binder present" else "Grant sent; Android binding not yet visible"
    }
    override fun destroy() { exitProcess(0) }
}
