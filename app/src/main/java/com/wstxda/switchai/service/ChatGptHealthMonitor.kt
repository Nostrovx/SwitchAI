package com.wstxda.switchai.service

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.text.DateFormat
import java.util.Date

internal object ChatGptHealthPrefs {
    private fun prefs(c: Context) = c.getSharedPreferences("voicefix_chatgpt_health", Context.MODE_PRIVATE)
    fun enabled(c: Context) = prefs(c).getBoolean("enabled", false)
    fun setEnabled(c: Context, value: Boolean) { prefs(c).edit().putBoolean("enabled", value).apply() }
    fun cooling(c: Context): Boolean {
        val age = System.currentTimeMillis() - prefs(c).getLong("lastAttempt", 0L)
        return age in 0L until 1800000L
    }
    fun record(c: Context, result: String) {
        val p = prefs(c)
        val e = p.edit().putString("status", result.substringAfter('|', result))
        if (result.startsWith("RECYCLED|") || result.startsWith("ATTEMPT|")) {
            e.putLong("lastAttempt", System.currentTimeMillis())
        }
        if (result.startsWith("RECYCLED|")) {
            e.putInt("count", p.getInt("count", 0) + 1)
                .putLong("lastRestart", System.currentTimeMillis())
                .putString("reason", result.substringAfter('|'))
        }
        e.apply()
    }
    fun summary(c: Context): String {
        val p = prefs(c)
        val last = p.getLong("lastRestart", 0L)
        val date = if (last == 0L) "Never" else DateFormat.getDateTimeInstance().format(Date(last))
        return "${if (enabled(c)) "Enabled" else "Disabled"} · ${p.getInt("count", 0)} recycled\n" +
            "Last restart: $date\n${p.getString("reason", "")?.takeIf { it.isNotEmpty() } ?: "No restart yet"}\n" +
            "Last check: ${p.getString("status", "Not checked yet")}"
    }
}

/** All context access happens after the notification listener is attached. */
internal class ChatGptHealthMonitor(private val context: Context) {
    private val lock = Mutex()
    private var connection: ServiceConnection? = null
    private var args: Shizuku.UserServiceArgs? = null
    private var remote: IChatGptHealth? = null
    private var lastCheck = -300000L
    private val tag = "VoiceFixHealth"

    fun ensureBound() {
        if (connection != null || !ChatGptHealthPrefs.enabled(context)) return
        if (!runCatching { Shizuku.pingBinder() && !Shizuku.isPreV11() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)) return
        val config = Shizuku.UserServiceArgs(ComponentName(context, ChatGptHealthShellService::class.java))
            .daemon(false).processNameSuffix("chatgpt_health").tag("voicefix_health_v242").version(1)
        val c = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (connection === this) remote = IChatGptHealth.Stub.asInterface(binder)
            }
            override fun onServiceDisconnected(name: ComponentName) { if (connection === this) stop() }
            override fun onBindingDied(name: ComponentName) { if (connection === this) stop() }
            override fun onNullBinding(name: ComponentName) { if (connection === this) stop() }
        }
        connection = c
        args = config
        runCatching { Shizuku.bindUserService(config, c) }.onFailure { stop() }
    }

    fun stop() {
        val c = connection; val config = args
        remote = null; connection = null; args = null
        if (c != null && config != null) runCatching { Shizuku.unbindUserService(config, c, true) }
    }

    @Suppress("DEPRECATION")
    suspend fun check(safe: () -> Boolean) = lock.withLock {
        if (!ChatGptHealthPrefs.enabled(context)) { stop(); return@withLock }
        if (!safe() || ChatGptHealthPrefs.cooling(context)) return@withLock
        ensureBound()
        val service = remote ?: return@withLock
        val now = SystemClock.elapsedRealtime()
        if (now - lastCheck < 30000L) return@withLock
        val app = runCatching { context.packageManager.getApplicationInfo("com.openai.chatgpt", 0) }.getOrNull()
            ?: return@withLock
        val am = context.getSystemService(ActivityManager::class.java) ?: return@withLock
        val limit = if (app.flags and ApplicationInfo.FLAG_LARGE_HEAP != 0) am.largeMemoryClass else am.memoryClass
        if (!safe() || !ChatGptHealthPrefs.enabled(context)) return@withLock
        lastCheck = now
        val result = withContext(Dispatchers.IO) {
            runCatching { service.check(app.uid, limit * 1024) }.getOrElse { "SKIP|Shizuku check unavailable" }
        }
        ChatGptHealthPrefs.record(context, result)
        Log.i(tag, result)
    }
}
