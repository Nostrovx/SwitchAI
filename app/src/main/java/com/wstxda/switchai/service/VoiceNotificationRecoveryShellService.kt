package com.wstxda.switchai.service

import androidx.annotation.Keep
import kotlin.system.exitProcess

/** Only the explicitly authorized VoiceFix debug listener, owner user. No generic shell API. */
@Keep
class VoiceNotificationRecoveryShellService : IVoiceNotificationRecovery.Stub() {
    override fun restore(): Boolean = runCatching {
        val p = ProcessBuilder("/system/bin/timeout", "3", "/system/bin/cmd", "notification",
            "allow_listener", "com.wstxda.switchai.voicefix2/com.wstxda.switchai.service.VoiceControlService", "0")
            .redirectErrorStream(true).start()
        try {
            p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor() == 0
        } finally { p.destroy() }
    }.getOrDefault(false)
    override fun destroy() { exitProcess(0) }
}
