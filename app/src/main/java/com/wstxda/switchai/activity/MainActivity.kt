package com.wstxda.switchai.activity

import android.os.Bundle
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
    private val healthCheck = Runnable { showVoiceHealth() }

    override fun onResume() {
        super.onResume()
        val component = ComponentName(this, VoiceControlService::class.java)
        if (listenerGranted(component) && VoiceControlService.connected == null) {
            runCatching { NotificationListenerService.requestRebind(component) }
        }
        binding.root.removeCallbacks(healthCheck)
        binding.root.postDelayed(healthCheck, 1500L)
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
            healthDialog?.isShowing == true) return
        val component = ComponentName(this, VoiceControlService::class.java)
        val granted = listenerGranted(component)
        val bound = VoiceControlService.connected != null
        val shizuku = ShizukuChecker.getState(this)
        Log.i("VoiceFixControls", "Health: listenerGranted=$granted listenerBound=$bound Shizuku=$shizuku")
        if (granted && bound && shizuku == ShizukuState.READY) return
        val msg = when {
            !granted -> "Enable VoiceFix notification access to control ChatGPT Voice and resume media."
            !bound -> "Notification access is enabled, but Android has not connected VoiceFix. Toggle its notification access off and on."
            else -> "Shizuku must be running and authorized for earbud hang-up and HFP controls."
        }
        val settings = !granted || !bound
        healthDialog = AlertDialog.Builder(this)
            .setTitle("VoiceFix controls")
            .setMessage(msg)
            .setNegativeButton("Later", null)
            .setPositiveButton(if (settings) "Notification access" else "Shizuku setup") { _, _ ->
                if (settings) startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                else startActivity(Intent(this, ShizukuSetupActivity::class.java)
                    .putExtra(Constants.EXTRA_SHIZUKU_SETUP_ONLY, true))
            }.show()
    }
}
