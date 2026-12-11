package com.wstxda.switchai.activity

import android.os.Bundle
import android.widget.Toast
import com.wstxda.switchai.service.VoiceNotificationRecovery
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import android.content.ComponentName
import android.content.Intent
import android.app.NotificationManager
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.util.Log
import androidx.appcompat.app.AlertDialog
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import com.wstxda.switchai.service.VoiceControlService
import com.wstxda.switchai.logic.ShizukuChecker
import com.wstxda.switchai.data.ShizukuState
import com.wstxda.switchai.utils.Constants
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import com.wstxda.switchai.databinding.ActivityMainBinding
import com.wstxda.switchai.service.UpdaterService
import com.wstxda.switchai.ui.component.FreeAndroidWarnDialog

class MainActivity : BaseActivity() {

    private val binding by lazy { ActivityMainBinding.inflate(layoutInflater) }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        setContentView(binding.root)

        FreeAndroidWarnDialog.show(supportFragmentManager, this)
        UpdaterService.checkForUpdatesAuto(lifecycleScope, this, supportFragmentManager)
    }

    private var recoveryJob: Job? = null
    private var lastAutomatic = -60000L
    private val component by lazy { ComponentName(this, VoiceControlService::class.java) }

    fun configureNotificationRecovery() {
        val enabled = VoiceNotificationRecovery.enabled(this)
        AlertDialog.Builder(this).setTitle("Notification access recovery")
            .setMessage(VoiceNotificationRecovery.summary(this) + "\n\nOpt-in recovery repairs a disconnected listener. Missing permission is restored automatically only after an app update, not after you revoke it during normal use. Restore once explicitly authorizes a manual repair.")
            .setPositiveButton(if (enabled) "Disable auto recovery" else "Enable auto recovery") { _, _ ->
                VoiceNotificationRecovery.setEnabled(this, !enabled)
                if (!enabled) recoverNotificationAccess(true)
            }.setNeutralButton("Restore once") { _, _ -> recoverNotificationAccess(true) }
            .setNegativeButton("Close", null).show()
    }

    private fun recoverNotificationAccess(manual: Boolean) {
        if (recoveryJob?.isActive == true) return
        recoveryJob = lifecycleScope.launch {
            val c = this@MainActivity
            if (!manual) delay(1200L)
            val granted = VoiceNotificationRecovery.granted(c)
            if (granted && VoiceControlService.connected != null) {
                VoiceNotificationRecovery.noteGranted(c)
                VoiceNotificationRecovery.record(c, "Connected (listener callback)")
                return@launch
            }
            if (!manual && (!VoiceNotificationRecovery.enabled(c) ||
                    (!granted && !VoiceNotificationRecovery.shouldRecover(c)))) return@launch
            VoiceNotificationRecovery.record(c, "Checking / reconnecting…")
            for (attempt in 0..2) {
                if (VoiceControlService.connected != null && VoiceNotificationRecovery.granted(c)) {
                    VoiceNotificationRecovery.noteGranted(c)
                    VoiceNotificationRecovery.record(c, "Connected (listener callback)")
                    return@launch
                }
                if (!manual && (!VoiceNotificationRecovery.enabled(c) ||
                        (!VoiceNotificationRecovery.granted(c) && !VoiceNotificationRecovery.shouldRecover(c)))) return@launch
                // Always run the known working shell command when authorized, even if already granted.
                val result = VoiceNotificationRecovery.repair(c)
                VoiceNotificationRecovery.record(c, result)
                if (VoiceNotificationRecovery.granted(c)) {
                    VoiceNotificationRecovery.noteGranted(c)
                    runCatching { NotificationListenerService.requestRebind(component) }
                }
                repeat(10) {
                    delay(500L)
                    if (VoiceControlService.connected != null && VoiceNotificationRecovery.granted(c)) {
                        VoiceNotificationRecovery.record(c, "Connected (listener callback)")
                        return@launch
                    }
                }
                if (attempt < 2) delay((attempt + 1) * 1000L)
            }
            // No automatic modal dialog or error toast. Keep the last shell status in settings.
            if (manual && !isFinishing && !isDestroyed) Toast.makeText(c,
                VoiceNotificationRecovery.summary(c), Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        val granted = VoiceNotificationRecovery.granted(this)
        if (granted) {
            VoiceNotificationRecovery.noteGranted(this)
            if (VoiceControlService.connected == null) runCatching { NotificationListenerService.requestRebind(component) }
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (VoiceNotificationRecovery.enabled(this) &&
            ((granted && VoiceControlService.connected == null) || VoiceNotificationRecovery.shouldRecover(this)) &&
            now - lastAutomatic >= 60000L) {
            lastAutomatic = now
            recoverNotificationAccess(false)
        }
    }
}
