package com.wstxda.switchai.service

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

/** Explicit opt-in; automatic grant recovery only after a version change. */
internal object VoiceNotificationRecovery {
    private const val TAG = "VoiceFixControls"
    private fun prefs(c: Context) = c.getSharedPreferences("voicefix_notification_recovery", Context.MODE_PRIVATE)
    @Suppress("DEPRECATION")
    private fun version(c: Context): Long {
        val p = c.packageManager.getPackageInfo(c.packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()
    }
    fun enabled(c: Context) = prefs(c).getBoolean("enabled", false)
    fun setEnabled(c: Context, enabled: Boolean) { prefs(c).edit().putBoolean("enabled", enabled).apply() }
    fun noteGranted(c: Context) { prefs(c).edit().putLong("grantedVersion", version(c)).apply() }
    fun shouldRecover(c: Context): Boolean = enabled(c) &&
        prefs(c).getLong("grantedVersion", -1L).let { it >= 0 && it < version(c) }
    fun available(c: Context): Boolean = c.packageName == "com.wstxda.switchai.voicefix2" &&
        Process.myUid() / 100000 == 0 && runCatching {
            Shizuku.pingBinder() && !Shizuku.isPreV11() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

    /** Called on main thread. A fresh, short-lived binder is used independently of the listener. */
    suspend fun restore(c: Context): Boolean {
        if (!available(c)) return false
        val context = c.applicationContext
        val ready = CompletableDeferred<IVoiceNotificationRecovery?>()
        val config = Shizuku.UserServiceArgs(ComponentName(context, VoiceNotificationRecoveryShellService::class.java))
            .daemon(false).processNameSuffix("notification_recovery").tag("voicefix_notification_recovery").version(1)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                ready.complete(IVoiceNotificationRecovery.Stub.asInterface(binder))
            }
            override fun onServiceDisconnected(name: ComponentName) { ready.complete(null) }
            override fun onBindingDied(name: ComponentName) { ready.complete(null) }
            override fun onNullBinding(name: ComponentName) { ready.complete(null) }
        }
        return try {
            Shizuku.bindUserService(config, connection)
            val service = withTimeoutOrNull(4000L) { ready.await() } ?: return false
            withContext(Dispatchers.IO) { runCatching { service.restore() }.getOrDefault(false) }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { Log.w(TAG, "Notification recovery unavailable", e); false }
        finally { runCatching { Shizuku.unbindUserService(config, connection, true) } }
    }
}
