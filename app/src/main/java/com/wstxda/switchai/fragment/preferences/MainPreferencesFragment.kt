package com.wstxda.switchai.fragment.preferences

import android.os.Build
import android.os.Bundle
import android.content.Intent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.wstxda.switchai.service.VoiceDiagnostics
import android.provider.Settings
import com.wstxda.switchai.activity.MainActivity
import com.wstxda.switchai.service.VoiceAudioInfo
import kotlinx.coroutines.delay
import com.wstxda.switchai.service.VoiceNotificationRecovery
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.appcompat.app.AlertDialog
import com.wstxda.switchai.service.ChatGptHealthPrefs
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.transition.MaterialSharedAxis
import com.wstxda.switchai.R
import com.wstxda.switchai.fragment.BasePreferenceFragment
import com.wstxda.switchai.preference.DigitalAssistantPreference
import com.wstxda.switchai.ui.component.AssistantTutorialBottomSheet
import com.wstxda.switchai.ui.component.DigitalAssistantSetupDialog
import com.wstxda.switchai.ui.utils.AssistantResourcesManager
import com.wstxda.switchai.utils.Constants
import com.wstxda.switchai.viewmodel.SettingsViewModel
import com.wstxda.switchai.widget.utils.AssistantWidgetUpdater
import kotlinx.coroutines.launch

class MainPreferencesFragment : BasePreferenceFragment() {

    private val settingsViewModel: SettingsViewModel by activityViewModels()
    private lateinit var assistantResourcesManager: AssistantResourcesManager
    private val digitalAssistantPreference by lazy { DigitalAssistantPreference(this) }

    private val digitalAssistantLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        viewLifecycleOwner.lifecycleScope.launch {
            val isDone = digitalAssistantPreference.checkDigitalAssistSetupStatus()
            settingsViewModel.setAssistSetupDone(isDone)
            digitalAssistantPreference.updateDigitalAssistantPreferences(isDone)
            if (isDone) {
                AssistantTutorialBottomSheet.show(childFragmentManager)
            } else {
                setupDigitalAssistantClickListener()
            }
        }
    }

    override val preferencesResId: Int get() = R.xml.preferences_main

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enterTransition = null
        returnTransition = null
        exitTransition = MaterialSharedAxis(MaterialSharedAxis.X, true)
        reenterTransition = MaterialSharedAxis(MaterialSharedAxis.X, false)
    }

    private var voiceFixRefresh: kotlinx.coroutines.Job? = null
    override fun onPause() {
        voiceFixRefresh?.cancel(); voiceFixRefresh = null
        super.onPause()
    }
    override fun onResume() {
        super.onResume()
        voiceFixRefresh?.cancel()
        voiceFixRefresh = viewLifecycleOwner.lifecycleScope.launch {
            while (true) {
                findPreference<Preference>("voicefix_recovery")?.summary = VoiceNotificationRecovery.summary(requireContext())
                findPreference<Preference>("voicefix_audio_test")?.summary = VoiceAudioInfo.summary(requireContext())
                delay(1500L)
            }
        }
        findPreference<Preference>("voicefix_health")?.summary = ChatGptHealthPrefs.summary(requireContext())
        findPreference<Preference>("voicefix_recovery")?.summary = VoiceNotificationRecovery.summary(requireContext())
        findPreference<Preference>("voicefix_audio_test")?.summary = VoiceAudioInfo.summary(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            val isDone = digitalAssistantPreference.checkDigitalAssistSetupStatus()
            settingsViewModel.setAssistSetupDone(isDone)
            digitalAssistantPreference.updateDigitalAssistantPreferences(isDone)
        }
    }

    private val exportVoiceDiagnostics = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null && isAdded) {
            val c = requireContext()
            val result = runCatching {
                val stream = c.contentResolver.openOutputStream(uri) ?: error("Cannot open export")
                stream.bufferedWriter().use { it.write(VoiceDiagnostics.snapshot(c)) }
            }
            Toast.makeText(c, if (result.isSuccess) "Voice diagnostics exported" else "Export failed", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showVoiceDiagnostics() {
        val c = requireContext()
        val dp = c.resources.displayMetrics.density
        val panel = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * dp).toInt(), (8 * dp).toInt(), (16 * dp).toInt(), 0)
        }
        val output = TextView(c).apply {
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        fun refresh() { output.text = VoiceDiagnostics.snapshot(c) }
        fun action(title: String, click: () -> Unit) = Button(c).apply { text = title; setOnClickListener { click() } }
        val row1 = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
        val row2 = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
        fun add(row: LinearLayout, button: Button) { row.addView(button, LinearLayout.LayoutParams(0, -2, 1f)) }
        add(row1, action("Refresh") { refresh() })
        add(row1, action("Copy") {
            val clipboard = c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Voice diagnostics", VoiceDiagnostics.snapshot(c)))
            Toast.makeText(c, "Copied", Toast.LENGTH_SHORT).show()
        })
        add(row2, action("Export TXT") { exportVoiceDiagnostics.launch("voicefix-diagnostics.txt") })
        add(row2, action("Clear") {
            AlertDialog.Builder(c).setTitle("Clear Voice diagnostic history?")
                .setNegativeButton("Cancel", null).setPositiveButton("Clear") { _, _ -> VoiceDiagnostics.clear(c); refresh() }.show()
        })
        panel.addView(row1); panel.addView(row2)
        panel.addView(ScrollView(c).apply { addView(output) }, LinearLayout.LayoutParams(-1, (330 * dp).toInt()))
        refresh()
        AlertDialog.Builder(c).setTitle("Voice reliability diagnostics").setView(panel).setPositiveButton("Close", null).show()
    }

    override fun setupViews() {
        assistantResourcesManager = AssistantResourcesManager(requireContext())
        setupInitialVisibility()
        val screen = preferenceScreen
        if (screen != null && findPreference<Preference>("voicefix_diagnostics") == null) {
            screen.addPreference(Preference(requireContext()).apply {
                key = "voicefix_diagnostics"
                title = "Voice reliability diagnostics"
                summary = "Listener, HFP watchdog, mute, hang-up, chimes · copy or export local history"
                isPersistent = false
                setOnPreferenceClickListener { showVoiceDiagnostics(); true }
            })
        }
        if (screen != null && findPreference<Preference>("voicefix_chime_gain") == null) {
            screen.addPreference(Preference(requireContext()).apply {
                key = "voicefix_chime_gain"
                title = "Voice sound volumes"
                summary = "Independent private gain for opening, closing and mute tones"
                isPersistent = false
                setOnPreferenceClickListener {
                    val c = requireContext()
                    val prefs = c.getSharedPreferences("voicefix_chime_gain", Context.MODE_PRIVATE)
                    val panel = android.widget.LinearLayout(c).apply {
                        orientation = android.widget.LinearLayout.VERTICAL
                        setPadding(32, 16, 32, 16)
                    }
                    val bars = listOf(Triple("open", "Opening", 70), Triple("close", "Closing", 100), Triple("mute", "Mute / unmute", 70)).map { (id, name, fallback) ->
                        val label = android.widget.TextView(c).apply { text = name }
                        panel.addView(label)
                        val bar = android.widget.SeekBar(c).apply { max = 100; progress = prefs.getInt(id, fallback).coerceIn(0, 100) }
                        panel.addView(bar)
                        id to bar
                    }
                    AlertDialog.Builder(c).setTitle("Voice sound volumes").setView(panel)
                        .setNegativeButton("Cancel", null).setPositiveButton("Save") { _, _ ->
                            val editor = prefs.edit()
                            bars.forEach { (id, bar) -> editor.putInt(id, bar.progress) }
                            editor.apply()
                        }.show()
                    true
                }
            })
        }
        if (screen != null && findPreference<Preference>("voicefix_local_voice") == null) {
            screen.addPreference(Preference(requireContext()).apply {
                key = "voicefix_local_voice"
                title = "Local Voice Lab (experimental)"
                summary = "On-device speech recognition, spoken echo and GPT command test"
                isPersistent = false
                setOnPreferenceClickListener {
                    startActivity(Intent(requireContext(), com.wstxda.switchai.activity.LocalVoiceActivity::class.java))
                    true
                }
            })
        }
        if (screen != null && findPreference<Preference>("voicefix_health") == null) {
            val entry = Preference(requireContext()).apply {
                key = "voicefix_health"
                title = "ChatGPT automatic restart"
                isPersistent = false
                summary = ChatGptHealthPrefs.summary(requireContext())
                setOnPreferenceClickListener {
                    val c = requireContext()
                    val enabled = ChatGptHealthPrefs.enabled(c)
                    AlertDialog.Builder(c).setTitle("ChatGPT automatic restart")
                        .setMessage(ChatGptHealthPrefs.summary(c) + "\n\nOptional. Checks every 5 minutes while Voice is inactive and audio is idle. Leave disabled if background conversations are interrupted. Never blocks earbud launch. Recycles only cached ChatGPT processes at 80% of the estimated Java heap limit; 30-minute cooldown.")
                        .setPositiveButton(if (enabled) "Disable" else "Enable") { _, _ ->
                            ChatGptHealthPrefs.setEnabled(c, !enabled)
                            summary = ChatGptHealthPrefs.summary(c)
                        }.setNegativeButton("Close", null).show()
                    true
                }
            }
            screen.addPreference(entry)
        }
        if (screen != null && findPreference<Preference>("voicefix_recovery") == null) {
            screen.addPreference(Preference(requireContext()).apply {
                key = "voicefix_recovery"
                title = "Notification access recovery"
                isPersistent = false
                summary = VoiceNotificationRecovery.summary(requireContext())
                setOnPreferenceClickListener {
                    (activity as? MainActivity)?.configureNotificationRecovery()
                    true
                }
            })
        }
        if (screen != null && findPreference<Preference>("voicefix_audio_test") == null) {
            screen.addPreference(Preference(requireContext()).apply {
                key = "voicefix_audio_test"
                title = "Voice audio route / diagnostics"
                isPersistent = false
                summary = VoiceAudioInfo.summary(requireContext())
                setOnPreferenceClickListener {
                    val c = requireContext()
                    AlertDialog.Builder(c).setTitle("Voice audio diagnostics")
                        .setMessage(VoiceAudioInfo.summary(c) + "\n\nKeep Phone calls and Media audio enabled. Android and ChatGPT manage the HFP route. Advertised sample rates are not the negotiated Bluetooth codec. The A2DP experiment has been removed.")
                        .setPositiveButton("Close", null).show()
                    true
                }
            })
        }
    }

    override fun setupListeners() {
        setupDigitalAssistantClickListener()
        setupDigitalAssistantIconPreferenceListener()
        setupNavigationPreferences()
    }

    override fun setupObservers() {
        settingsViewModel.isAssistSetupDone.observe(viewLifecycleOwner) { isDone ->
            findPreference<Preference>(Constants.DIGITAL_ASSISTANT_SETUP_PREF_KEY)?.isVisible =
                !isDone
        }
    }

    override fun getToolbarTitle(): String = getString(R.string.app_settings)

    override fun showNavigationIcon(): Boolean = false

    override fun onToolbarCreated(toolbar: MaterialToolbar) {
        toolbar.inflateMenu(R.menu.main_menu)
        toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_show_tutorial -> {
                    AssistantTutorialBottomSheet.show(childFragmentManager)
                    true
                }

                else -> false
            }
        }
    }

    private fun setupNavigationPreferences() {
        val navActions = mapOf(
            Constants.NAV_SELECTOR_PREF_KEY to R.id.settingsFragmentSelector,
            Constants.NAV_VOICE_INPUT_PREF_KEY to R.id.settingsFragmentVoiceInput,
            Constants.NAV_ACCESSIBILITY_PREF_KEY to R.id.settingsFragmentAccessibility,
            Constants.NAV_SHORTCUTS_PREF_KEY to R.id.settingsFragmentShortcuts,
            Constants.NAV_APPEARANCE_PREF_KEY to R.id.settingsFragmentAppearance,
            Constants.NAV_ABOUT_PREF_KEY to R.id.settingsFragmentAbout,
        )

        navActions.forEach { (key, actionId) ->
            findPreference<Preference>(key)?.setOnPreferenceClickListener {
                val navController = findNavController()
                if (navController.currentDestination?.id == R.id.settingsFragment) {
                    navController.navigate(actionId)
                }
                true
            }
        }
    }

    private fun setupInitialVisibility() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            findPreference<Preference>(Constants.NAV_SHORTCUTS_PREF_KEY)?.isVisible = false
        }
    }

    private fun setupDigitalAssistantClickListener() {
        findPreference<Preference>(Constants.DIGITAL_ASSISTANT_SETUP_PREF_KEY)?.setOnPreferenceClickListener {
            DigitalAssistantSetupDialog.show(childFragmentManager, digitalAssistantLauncher)
            true
        }
    }

    private fun setupDigitalAssistantIconPreferenceListener() {
        val listPreference =
            findPreference<ListPreference>(Constants.DIGITAL_ASSISTANT_SELECT_PREF_KEY)
        listPreference?.setOnPreferenceChangeListener { preference, newValue ->
            if (preference is ListPreference) {
                assistantResourcesManager.updatePreferenceIcon(preference, newValue.toString())
            }
            AssistantWidgetUpdater.updateAllWidgets(requireContext())
            true
        }
        listPreference?.let { assistantResourcesManager.updatePreferenceIcon(it, it.value) }
    }
}