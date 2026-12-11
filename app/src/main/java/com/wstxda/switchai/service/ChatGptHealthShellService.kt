package com.wstxda.switchai.service

import androidx.annotation.Keep
import kotlin.system.exitProcess

/** Restricted Shizuku endpoint: only ChatGPT, owner user, only cached processes. */
@Keep
class ChatGptHealthShellService : IChatGptHealth.Stub() {
    private val pkg = "com.openai.chatgpt"
    private var lastAttempt = -1800000L
    private fun command(vararg args: String): String? = runCatching {
        val p = ProcessBuilder(listOf("/system/bin/timeout", "3") + args)
            .redirectErrorStream(true).start()
        try {
            val result = p.inputStream.bufferedReader().use { it.readText() }
            if (p.waitFor() == 0) result.trim() else null
        } finally { p.destroy() }
    }.getOrNull()

    private fun pid(): Int? = command("/system/bin/pidof", pkg)?.toIntOrNull()?.takeIf { it > 0 }
    private fun cached(uid: Int): Boolean {
        val result = command("/system/bin/cmd", "activity", "get-uid-state", uid.toString()) ?: return false
        val state = Regex("^([0-9]+) \\(CACHED_[A-Z_]+\\)$").matchEntire(result)
            ?.groupValues?.get(1)?.toIntOrNull() ?: return false
        return state in 16..19
    }

    @Synchronized
    override fun check(uid: Int, heapLimitKb: Int): String {
        // Never accept arbitrary packages or other Android users from IPC.
        if (uid !in 10000..99999 || heapLimitKb !in 65536..4194304) return "SKIP|Unsupported UID/heap limit"
        val packages = command("/system/bin/cmd", "package", "list", "packages", "-U", "--user", "0", pkg)
            ?: return "SKIP|Cannot verify package UID"
        if (packages.lineSequence().none { it.trim() == "package:$pkg uid:$uid" }) return "SKIP|UID mismatch"
        val original = pid() ?: return "SKIP|ChatGPT not running"
        if (!cached(uid)) return "SKIP|ChatGPT visible, active or not safely cached"
        val dump = command("/system/bin/dumpsys", "meminfo", original.toString()) ?: return "SKIP|Heap unavailable"
        if (!dump.contains("[$pkg]")) return "SKIP|Process changed"
        // meminfo's last three columns are Heap Size / Alloc / Free (kB).
        val row = dump.lineSequence().firstOrNull { it.trimStart().startsWith("Dalvik Heap ") }
            ?: return "SKIP|Dalvik heap row unavailable"
        val numbers = row.trim().removePrefix("Dalvik Heap").trim().split(Regex("\\s+"))
        if (numbers.size < 7 || numbers.any { it.toLongOrNull() == null }) return "SKIP|Unrecognized heap format"
        val size = numbers[numbers.size - 3].toLong()
        val alloc = numbers[numbers.size - 2].toLong()
        val free = numbers.last().toLong()
        if (size <= 0 || alloc < 0 || free < 0 || alloc > size || size > heapLimitKb * 1.2 ||
            kotlin.math.abs(size - alloc - free) > 2048) return "SKIP|Inconsistent heap reading"
        val percent = (alloc * 100 / heapLimitKb).toInt()
        val detail = "${alloc / 1024}/${heapLimitKb / 1024} MB ($percent%)"
        if (percent < 80) return "OK|Heap $detail"
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastAttempt < 1800000L) return "SKIP|Cooldown; heap $detail"
        if (pid() != original || !cached(uid)) return "SKIP|Process became active or changed"
        lastAttempt = now
        // am kill is deliberately background-only, unlike force-stop. Android
        // rechecks process eligibility internally; no data/settings are cleared.
        command("/system/bin/am", "kill", "--user", "0", pkg) ?: return "ATTEMPT|Background recycle command failed; heap $detail"
        repeat(5) {
            val processes = command("/system/bin/ps", "-A", "-o", "PID,NAME")
            if (processes != null && processes.lineSequence().firstOrNull()?.contains("PID") == true &&
                processes.lineSequence().none { it.trim().split(Regex("\\s+"), limit = 2).firstOrNull()?.toIntOrNull() == original }) {
                return "RECYCLED|Heap $detail"
            }
            Thread.sleep(100L)
        }
        return "ATTEMPT|Android retained process; heap $detail"
    }
    override fun destroy() { exitProcess(0) }
}
