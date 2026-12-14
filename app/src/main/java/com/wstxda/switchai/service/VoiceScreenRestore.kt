package com.wstxda.switchai.service

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

internal object VoiceScreenRestore {
    suspend fun sleepIfSafe(c: Context, valid: () -> Boolean): String {
        if (!valid() || c.getSystemService(PowerManager::class.java)?.isInteractive != true) return "not needed"
        if (!runCatching { Shizuku.pingBinder() && !Shizuku.isPreV11() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)) return "Shizuku unavailable"
        val args = Shizuku.UserServiceArgs(ComponentName(c, VoiceScreenRestoreShellService::class.java))
            .daemon(false).processNameSuffix("screen_restore").tag("voicefix_screen_restore").version(1)
        val ready = CompletableDeferred<IVoiceScreenRestore?>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) { ready.complete(IVoiceScreenRestore.Stub.asInterface(binder)) }
            override fun onServiceDisconnected(name: ComponentName) { ready.complete(null) }
            override fun onBindingDied(name: ComponentName) { ready.complete(null) }
            override fun onNullBinding(name: ComponentName) { ready.complete(null) }
        }
        return try {
            Shizuku.bindUserService(args, connection)
            val service = withTimeoutOrNull(2500L) { ready.await() } ?: return "shell connection unavailable"
            if (!valid() || c.getSystemService(PowerManager::class.java)?.isInteractive != true) return "cancelled"
            withContext(Dispatchers.IO) { service.sleepIfSafe() }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { "failed: ${e.javaClass.simpleName}" }
        finally { runCatching { Shizuku.unbindUserService(args, connection, true) } }
    }
}
