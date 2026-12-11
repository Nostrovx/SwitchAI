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

    private var healthDialog: AlertDialog? = null
    private var recoveryJob: Job? = null
    private var automaticAttempted = false

    fun configureNotificationRecovery() {
        val enabled = VoiceNotificationRecovery.enabled(this)
        AlertDialog.Builder(this).setTitle("Notification access recovery")
            .setMessage("Restore VoiceFix's notification access using your authorized Shizuku service. Access allows VoiceFix to observe notifications and operate the native Voice controls. Automatic recovery applies only after an app update; disabling it leaves notification access unchanged.")
            .setPositiveButton(if (enabled) "Disable auto recovery" else "Enable auto recovery") { _, _ ->
                VoiceNotificationRecovery.setEnabled(this, !enabled)
                if (!enabled) recoverNotificationAccess()
            }.setNeutralButton("Restore once") { _, _ -> recoverNotificationAccess() }
            .setNegativeButton("Close", null).show()
    }

    private fun recoverNotificationAccess() {
        if (recoveryJob?.isActive == true) return
        val component = ComponentName(this, VoiceControlService::class.java)
        binding.root.removeCallbacks(healthCheck)
        recoveryJob = lifecycleScope.launch {
            val commandOk = listenerGranted(component) || VoiceNotificationRecovery.restore(this@MainActivity)
            if (commandOk) {
                // The shell exit status is not proof of access or a connected binder.
                repeat(15) {
                    if (listenerGranted(component)) {
                        VoiceNotificationRecovery.noteGranted(this@MainActivity)
                        if (VoiceControlService.connected != null) {
                            Toast.makeText(this@MainActivity, "VoiceFix controls connected", Toast.LENGTH_SHORT).show()
                            return@launch
                        }
                        if (it == 0 || it == 5) runCatching { NotificationListenerService.requestRebind(component) }
                    }
                    delay(400L)
                }
            }
            if (!isFinishing && !isDestroyed && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                Toast.makeText(this@MainActivity, "VoiceFix notification recovery incomplete", Toast.LENGTH_LONG).show()
                binding.root.postDelayed(healthCheck, 300L)
            }
        }
    }
    private val healthCheck = Runnable { showVoiceHealth() }

    override fun onResume() {
        super.onResume()
        val component = ComponentName(this, VoiceControlService::class.java)
        val granted = listenerGranted(component)
        if (granted) {
            VoiceNotificationRecovery.noteGranted(this)
            if (VoiceControlService.connected == null) runCatching { NotificationListenerService.requestRebind(component) }
        }
        if (!granted && !automaticAttempted && VoiceNotificationRecovery.shouldRecover(this) &&
            VoiceNotificationRecovery.available(this)) {
            automaticAttempted = true
            recoverNotificationAccess()
            return
        }
        binding.root.removeCallbacks(healthCheck)
        if (recoveryJob?.isActive != true) binding.root.postDelayed(healthCheck, 2500L)
    }

    override fun onPause() {
        binding.root.removeCallbacks(healthCheck)
        super.onPause()
    }

    private fun listenerGranted(component: ComponentName): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            getSystemService(NotificationManager::class.java)?.isNotificationListenerAccessGranted(component) == true
        } else packageName in NotificationManagerCompat.getEnabledListenerPackages(this)
    }.getOrDefault(false)

    private fun showVoiceHealth() {
        if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
            healthDialog?.isShowing == true || recoveryJob?.isActive == true) return
        val component = ComponentName(this, VoiceControlService::class.java)
        val granted = listenerGranted(component)
        val bound = VoiceControlService.connected != null
        val shizuku = ShizukuChecker.getState(this)
        Log.i("VoiceFixControls", "Health: listenerGranted=$granted listenerBound=$bound Shizuku=$shizuku")
        if (granted && bound && shizuku == ShizukuState.READY) return
        val msg = when {
            !granted -> "Enable VoiceFix notification access to control ChatGPT Voice and resume media."
            !bound -> "Notification access is enabled, but Android has not connected VoiceFix. Retry the connection without disabling access."
            else -> "Shizuku must be running and authorized for earbud hang-up and HFP controls."
        }
        val settings = !granted || !bound
        val dialog = AlertDialog.Builder(this).setTitle("VoiceFix controls").setMessage(msg)
            .setNegativeButton("Later", null)
        if (settings) {
            dialog.setNeutralButton("Android settings") { _, _ ->
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }.setPositiveButton("Recovery options") { _, _ -> configureNotificationRecovery() }
        } else {
            dialog.setPositiveButton("Shizuku setup") { _, _ ->
                startActivity(Intent(this, ShizukuSetupActivity::class.java)
                    .putExtra(Constants.EXTRA_SHIZUKU_SETUP_ONLY, true))
            }
        }
        healthDialog = dialog.show()
    }
}
