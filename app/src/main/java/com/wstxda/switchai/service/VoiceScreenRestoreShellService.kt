package com.wstxda.switchai.service

import androidx.annotation.Keep
import kotlin.system.exitProcess

/** Fixed sleep command only, guarded by foreground activity. Never sends a power toggle. */
@Keep
class VoiceScreenRestoreShellService : IVoiceScreenRestore.Stub() {
    private fun run(vararg args: String): Pair<Int, String>? = runCatching {
        val p = ProcessBuilder(listOf("/system/bin/timeout", "3") + args).redirectErrorStream(true).start()
        try { val output = p.inputStream.bufferedReader().use { it.readText() }; p.waitFor() to output }
        finally { p.destroy() }
    }.getOrNull()
    override fun sleepIfSafe(): String {
        val dump = run("/system/bin/dumpsys", "activity", "activities") ?: return "foreground unavailable"
        if (dump.first != 0) return "foreground unavailable"
        val resumed = dump.second.lineSequence().filter { it.contains("topResumedActivity=") || it.contains("mResumedActivity:") }
            .mapNotNull { Regex("""\bu0\s+([\w.]+/[\w.$]+)""").find(it)?.groupValues?.get(1) }.distinct().toList()
        if (resumed.size != 1) return "foreground ambiguous; skipped"
        val component = resumed.single()
        if (!component.startsWith("com.openai.chatgpt/") &&
            component != "com.wstxda.switchai.voicefix2/com.wstxda.switchai.service.AssistantService" &&
            component != "com.wstxda.switchai.voicefix2/.service.AssistantService") return "another app foreground; skipped"
        val result = run("/system/bin/input", "keyevent", "KEYCODE_SLEEP") ?: return "sleep unavailable"
        return if (result.first == 0) "sleep requested" else "sleep failed (${result.first})"
    }
    override fun destroy() { exitProcess(0) }
}
