package com.wstxda.switchai.activity

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Button
import android.widget.Spinner
import android.widget.ProgressBar
import android.widget.ArrayAdapter
import android.widget.AdapterView
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import com.wstxda.switchai.service.VoiceControlService
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.util.Locale

/** Vosk runs locally; this foreground lab never records after leaving its activity. */
class LocalVoiceActivity : BaseActivity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var live: TextView
    private lateinit var history: TextView
    private lateinit var latency: TextView
    private lateinit var runButton: Button
    private lateinit var execute: CheckBox
    private lateinit var echo: CheckBox
    private lateinit var commands: CheckBox
    private lateinit var ttsStatus: TextView
    private var model: Model? = null
    private val whisper = WhisperLocal()
    private var useWhisper = false
    private var whisperBusy = false
    private lateinit var selector: Spinner
    private lateinit var silenceSelector: Spinner
    private lateinit var threadsSelector: Spinner
    private lateinit var meter: ProgressBar
    private lateinit var meterText: TextView
    private lateinit var whisperSettings: LinearLayout
    private val silenceOptions = listOf(300, 400, 500, 650, 800, 1000, 1200, 1500)
    private val threadOptions = listOf(0, 2, 4, 6, 8)
    private var silenceMs = 500
    private var cpuThreads = 0
    private lateinit var strictTts: CheckBox
    private lateinit var testTts: Button
    private var ttsTest = false
    private var wasDesired = true
    private fun selectedInstalled() = if (useWhisper) WhisperFiles.installed(filesDir) else LocalVoiceModel.installed(filesDir)

    private var recognizer: Recognizer? = null
    private var speech: SpeechService? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsGeneration = 0L
    private var active = false
    private var desired = true
    private var loading = false
    private var speaking = false
    private var launching = false
    @Volatile private var destroyed = false
    private var generation = 0L
    private var utterance = 0L
    private var pendingSpeech: String? = null
    private var pendingCommand = false
    private var firstPartialAt = 0L
    private var consecutiveErrors = 0
    private var permissionPending = false
    private val lines = ArrayDeque<String>()
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionPending = false
        if (granted) { if (active && desired) begin() }
        else { desired = false; updateButton(); status.text = "Microphone permission required. Tap Start to retry." }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        fun px(n: Int) = (n * dp).toInt()
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(20), px(32), px(20), px(24)) }
        column.addView(Button(this).apply { text = "Back to SwitchAI"; setOnClickListener { finish() } })
        column.addView(TextView(this).apply { text = "Local Voice Lab"; textSize = 26f })
        column.addView(TextView(this).apply {
            text = "Offline recognition · Vosk or Whisper Base English\nGPT / G P T / Chat GPT opens Voice if execution is enabled. Recognition never uses the cloud."
            textSize = 15f; setPadding(0, px(12), 0, px(16))
        })
        status = TextView(this).apply { text = "Initializing…"; textSize = 17f }
        live = TextView(this).apply { text = "Say something…"; textSize = 25f; setPadding(0, px(16), 0, px(8)) }
        latency = TextView(this).apply { text = "Partial → final: —"; textSize = 13f }
        echo = CheckBox(this).apply { text = "Repeat recognized speech aloud"; isChecked = true; isEnabled = false }
        ttsStatus = TextView(this).apply { text = "Checking offline TTS…"; textSize = 13f }
        execute = CheckBox(this).apply { text = "Execute GPT command"; isChecked = true }
        commands = CheckBox(this).apply {
            text = "Command-only vocabulary (GPT test)"
            setOnCheckedChangeListener { _, _ -> if (active && desired && !loading && !launching) { stopSession(); begin() } }
        }
        selector = Spinner(this).apply {
            adapter = ArrayAdapter(this@LocalVoiceActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Vosk Small English · 41 MB", "Whisper Base English INT8 · 161 MB"))
            setSelection(if (getPreferences(MODE_PRIVATE).getBoolean("whisper", false)) 1 else 0)
        }
        useWhisper = selector.selectedItemPosition == 1
        val prefs = getPreferences(MODE_PRIVATE)
        silenceMs = prefs.getInt("whisper_silence", 500).takeIf { it in silenceOptions } ?: 500
        cpuThreads = prefs.getInt("whisper_threads", 0).takeIf { it in threadOptions } ?: 0
        whisperSettings = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        whisperSettings.addView(TextView(this).apply { text = "Whisper · end-of-speech silence"; textSize = 14f })
        silenceSelector = Spinner(this).apply {
            adapter = ArrayAdapter(this@LocalVoiceActivity, android.R.layout.simple_spinner_dropdown_item, silenceOptions.map { "$it ms" })
            setSelection(silenceOptions.indexOf(silenceMs))
        }
        whisperSettings.addView(silenceSelector)
        whisperSettings.addView(TextView(this).apply { text = "Whisper · CPU threads"; textSize = 14f })
        threadsSelector = Spinner(this).apply {
            adapter = ArrayAdapter(this@LocalVoiceActivity, android.R.layout.simple_spinner_dropdown_item,
                threadOptions.map { if (it == 0) "Auto (up to 4)" else "$it threads" })
            setSelection(threadOptions.indexOf(cpuThreads))
        }
        whisperSettings.addView(threadsSelector)
        meterText = TextView(this).apply { text = "Microphone · — dBFS"; textSize = 13f }
        meter = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 60; progress = 0 }
        whisperSettings.addView(meterText); whisperSettings.addView(meter)
        whisperSettings.visibility = if (useWhisper) View.VISIBLE else View.GONE
        strictTts = CheckBox(this).apply {
            text = "Strict offline TTS only"; isChecked = getPreferences(MODE_PRIVATE).getBoolean("strict_tts", false)
            setOnCheckedChangeListener { _, checked ->
                getPreferences(MODE_PRIVATE).edit().putBoolean("strict_tts", checked).apply()
                stopSession(); initTts(); if (desired) begin()
            }
        }
        testTts = Button(this).apply { text = "Test system voice"; isEnabled = false; setOnClickListener { testVoice() } }
        runButton = Button(this).apply { setOnClickListener {
            if (!selectedInstalled()) {
                desired = true; consecutiveErrors = 0
                if (useWhisper) prepareWhisper() else prepareModel(allowDownload = true)
            } else {
                desired = !desired; consecutiveErrors = 0; updateButton()
                if (desired) begin() else { stopSession(); status.text = "Stopped" }
            }
        } }
        history = TextView(this).apply { textSize = 16f; setTextIsSelectable(true) }
        column.addView(selector); column.addView(whisperSettings); column.addView(status); column.addView(live); column.addView(latency)
        column.addView(echo); column.addView(ttsStatus); column.addView(strictTts); column.addView(testTts)
        column.addView(Button(this).apply {
            text = "Android text-to-speech settings"
            setOnClickListener { runCatching { startActivity(Intent("com.android.settings.TTS_SETTINGS")) }.onFailure { ttsStatus.text = "Open Android settings and search for text-to-speech." } }
        })
        column.addView(execute); column.addView(commands); column.addView(runButton)
        column.addView(TextView(this).apply { text = "Recognized speech (this session)"; textSize = 18f; setPadding(0, px(20), 0, px(8)) })
        column.addView(history)
        setContentView(ScrollView(this).apply { addView(column) })
        commands.isEnabled = !useWhisper
        if (useWhisper) execute.isChecked = false
        silenceSelector.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) {}
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val next = silenceOptions[position]
                if (next == silenceMs) return
                silenceMs = next; prefs.edit().putInt("whisper_silence", next).apply()
                restartWhisperSettings()
            }
        }
        threadsSelector.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) {}
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val next = threadOptions[position]
                if (next == cpuThreads) return
                cpuThreads = next; prefs.edit().putInt("whisper_threads", next).apply()
                restartWhisperSettings()
            }
        }
        selector.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) {}
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val next = position == 1
                if (next == useWhisper || loading) return
                stopSession(); useWhisper = next; desired = true; consecutiveErrors = 0
                getPreferences(MODE_PRIVATE).edit().putBoolean("whisper", next).apply()
                commands.isEnabled = !next
                whisperSettings.visibility = if (next) View.VISIBLE else View.GONE
                if (next) execute.isChecked = false
                latency.text = "Recognition timing: —"; updateButton(); if (active) begin()
            }
        }
        updateButton()
    }
    override fun onResume() {
        super.onResume(); active = true; launching = false; consecutiveErrors = 0
        initTts()
        if (desired) begin()
    }
    override fun onPause() { active = false; stopSession(); super.onPause() }
    override fun onDestroy() {
        destroyed = true; stopSession(); whisper.close(); ++ttsGeneration
        tts?.shutdown(); tts = null; runCatching { model?.close() }; model = null
        super.onDestroy()
    }
    private fun restartWhisperSettings() {
        if (useWhisper && active && desired && !loading && !launching) {
            stopSession(); begin()
        }
    }
    private fun updateButton() {
        runButton.isEnabled = !loading
        selector.isEnabled = !loading
        silenceSelector.isEnabled = !loading; threadsSelector.isEnabled = !loading
        runButton.text = when { loading -> "Preparing model…"; !selectedInstalled() -> if (useWhisper) "Download Whisper (~161 MB)" else "Download Vosk (~41 MB)"; desired -> "Stop listening"; else -> "Start listening" }
    }
    private fun stopRecognition() {
        whisper.cancel(); whisperBusy = false
        if (::meter.isInitialized) { meter.progress = 0; meterText.text = "Microphone · — dBFS" }
        val old = speech; speech = null
        runCatching { old?.cancel() }; runCatching { old?.shutdown() }
        val r = recognizer; recognizer = null; runCatching { r?.close() }
        firstPartialAt = 0L
    }
    private fun stopSession() {
        ++generation; ++utterance // queued callbacks are generation/identity guarded
        stopRecognition(); speaking = false; pendingSpeech = null; pendingCommand = false; ttsTest = false
        runCatching { tts?.stop() }
    }
    private fun begin() {
        if (!active || !desired || launching || loading) return
        if (useWhisper && !WhisperFiles.installed(filesDir)) {
            status.text = "Whisper model not installed. Download once; then fully offline."; updateButton(); return
        }
        if (!useWhisper && model == null) {
            if (!LocalVoiceModel.installed(filesDir)) {
                status.text = "English model not installed. Download once; recognition works offline afterwards."
                updateButton(); return
            }
            prepareModel(allowDownload = false); return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (!permissionPending) { permissionPending = true; permission.launch(Manifest.permission.RECORD_AUDIO) }
            return
        }
        scheduleListen(100L)
    }
    private fun prepareModel(allowDownload: Boolean) {
        if (loading || destroyed || model != null) return
        loading = true; updateButton(); status.text = "Preparing local model…"
        val directory = filesDir
        Thread({
            try {
                val path = if (allowDownload) LocalVoiceModel.prepare(directory, { destroyed }) { message ->
                    handler.post { if (!destroyed && loading) status.text = message }
                } else LocalVoiceModel.directory(directory)
                if (destroyed) return@Thread
                handler.post { if (!destroyed) status.text = "Loading Vosk model…" }
                val loaded = Model(path.absolutePath)
                handler.post {
                    if (destroyed) { runCatching { loaded.close() }; return@post }
                    model = loaded; loading = false; updateButton(); status.text = "Vosk model ready"
                    if (active && desired) begin()
                }
            } catch (e: Throwable) {
                handler.post {
                    if (destroyed) return@post
                    loading = false; desired = false; updateButton()
                    status.text = "Vosk setup failed: ${e.message ?: e.javaClass.simpleName}. Tap button to retry."
                }
            }
        }, "local-voice-model").start()
    }
    private fun prepareWhisper() {
        if (loading || destroyed) return
        loading = true; updateButton(); status.text = "Preparing Whisper model…"
        Thread({
            try {
                WhisperFiles.prepare(filesDir, { destroyed }) { message -> handler.post { if (!destroyed && loading) status.text = message } }
                handler.post { if (!destroyed) { loading = false; updateButton(); if (active && desired) begin() } }
            } catch (e: Throwable) { handler.post { if (!destroyed) {
                loading = false; desired = false; updateButton(); status.text = "Whisper download failed: ${e.message ?: e.javaClass.simpleName}"
            } } }
        }, "whisper-download").start()
    }
    private fun scheduleListen(delay: Long) {
        val token = generation
        handler.postDelayed({ if (token == generation) listen() }, delay)
    }
    private fun listen() {
        if (!active || !desired || launching || speaking || speech != null || whisperBusy || loading) return
        if (VoiceControlService.connected?.hasVoice() == true) {
            status.text = "ChatGPT Voice active; waiting for microphone"; scheduleListen(1000L); return
        }
        if (useWhisper) { listenWhisper(); return }
        val m = model ?: return
        val token = generation
        try {
            val r = if (commands.isChecked) Recognizer(m, 16000f, "[\"g p t\",\"gee pee tee\",\"gpt\",\"[unk]\"]") else Recognizer(m, 16000f)
            recognizer = r
            val service = SpeechService(r, 16000f); speech = service
            fun current() = token == generation && speech === service && active && desired
            fun result(json: String?) {
                if (!current()) return
                val value = runCatching { JSONObject(json.orEmpty()).optString("text").trim() }.getOrDefault("")
                if (value.isBlank() || value.contains("[unk]")) { firstPartialAt = 0L; live.text = "Say something…"; return }
                val ms = if (firstPartialAt == 0L) null else SystemClock.elapsedRealtime() - firstPartialAt
                latency.text = "Partial → final: ${ms?.let { "$it ms" } ?: "—"} (includes speech / endpoint) · process PSS: ${android.os.Debug.getPss() / 1024} MiB"
                stopRecognition(); consecutiveErrors = 0; accept(value)
            }
            val started = service.startListening(object : RecognitionListener {
                override fun onPartialResult(hypothesis: String?) {
                    if (!current()) return
                    val partial = runCatching { JSONObject(hypothesis.orEmpty()).optString("partial") }.getOrDefault("")
                    if (partial.isNotBlank()) { if (firstPartialAt == 0L) firstPartialAt = SystemClock.elapsedRealtime(); live.text = partial }
                }
                override fun onResult(hypothesis: String?) { result(hypothesis) }
                override fun onFinalResult(hypothesis: String?) { if (current()) { result(hypothesis); if (current()) { stopRecognition(); scheduleListen(250L) } } }
                override fun onError(exception: Exception?) { if (current()) failRecognition(exception?.message ?: "Unknown error") }
                override fun onTimeout() { if (current()) { stopRecognition(); scheduleListen(250L) } }
            })
            check(started) { "Microphone start rejected" }
            status.text = if (commands.isChecked) "Listening locally · GPT vocabulary" else "Listening locally · free speech"
        } catch (e: Throwable) { failRecognition(e.message ?: e.javaClass.simpleName) }
    }
    private fun listenWhisper() {
        val token = generation
        whisperBusy = true
        status.text = "Preparing Whisper · local CPU inference…"
        fun current() = token == generation && active && desired && useWhisper
        whisper.listen(WhisperFiles.dir(filesDir), silenceMs, cpuThreads,
            { msg -> handler.post { if (current()) status.text = msg } },
            { level -> handler.post { if (current() && whisperBusy) {
                meter.progress = (level.inputDb + 60).coerceIn(0, 60)
                meterText.text = "${level.phase} · input ${level.inputDb} dBFS · noise ${level.noiseDb} · gate ${level.thresholdDb}"
            } } },
            { value, timing -> handler.post { if (current()) {
                whisperBusy = false; consecutiveErrors = 0; meter.progress = 0
                meterText.text = if (timing.forced) "Recording limit reached" else "Microphone idle"
                latency.text = "Speech: ${timing.speechMs} ms · endpoint: ${timing.endpointMs} ms\n" +
                    "Inference: ${timing.decodeMs} ms · response: ${timing.responseMs} ms\n" +
                    "${timing.threads} threads · process PSS: ${android.os.Debug.getPss() / 1024} MiB" +
                    if (timing.forced) " · 12 s capture limit" else ""
                if (value.isBlank()) scheduleListen(250L) else accept(value)
            } } }, { message -> handler.post { if (current()) { whisperBusy = false; failRecognition(message) } } })
    }

    private fun failRecognition(message: String) {
        stopRecognition(); consecutiveErrors++
        status.text = "${if (useWhisper) "Whisper" else "Vosk"} recognition error: $message (attempt $consecutiveErrors)"
        if (consecutiveErrors >= 3) { desired = false; updateButton() } else scheduleListen(700L * consecutiveErrors)
    }
    private fun initTts() {
        val token = ++ttsGeneration
        tts?.shutdown(); tts = null; ttsReady = false; echo.isEnabled = false; testTts.isEnabled = false
        ttsStatus.text = "Initializing system TTS…"
        tts = TextToSpeech(this) { result -> handler.post {
            if (destroyed || token != ttsGeneration) return@post
            val engine = tts ?: return@post
            if (result == TextToSpeech.SUCCESS) {
                if (strictTts.isChecked) {
                    val localVoice = runCatching { engine.voices?.filter { !it.isNetworkConnectionRequired && it.locale.language == "en" && !it.features.orEmpty().contains("notInstalled") }
                        ?.sortedByDescending { it.quality }?.firstOrNull() }.getOrNull()
                    ttsReady = localVoice != null && engine.setVoice(localVoice) == TextToSpeech.SUCCESS
                } else {
                    // Let the system engine handle its own selected voice; not all engines expose Voice metadata.
                    ttsReady = true
                }
                val selected = runCatching { engine.voice }.getOrNull()
                ttsStatus.text = "${engine.defaultEngine} · ${selected?.locale ?: "system language"} · ${if (ttsReady) "ready" else "language unavailable"} · ${when(selected?.isNetworkConnectionRequired) { true -> "network voice"; false -> "local voice reported"; null -> "network status unknown" }}"
            } else ttsStatus.text = "System TTS initialization failed ($result). Check Android TTS settings."
            echo.isEnabled = ttsReady; testTts.isEnabled = ttsReady
        } }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { handler.post { if (token == ttsGeneration) completeSpeech(utteranceId) } }
            @Deprecated("Deprecated in Java") override fun onError(utteranceId: String?) { handler.post { if (token == ttsGeneration) { ttsStatus.text = "System TTS playback failed"; completeSpeech(utteranceId) } } }
        })
    }
    private fun testVoice() {
        if (!ttsReady || speaking) return
        wasDesired = desired; stopSession(); ttsTest = true; speaking = true
        val id = "test-${++utterance}"; pendingSpeech = id
        val sent = runCatching { tts?.speak("Local voice lab. Text to speech test.", TextToSpeech.QUEUE_FLUSH, null, id) }.getOrNull()
        if (sent != TextToSpeech.SUCCESS) { ttsStatus.text = "System TTS rejected test ($sent)"; completeSpeech(id) }
        else handler.postDelayed({ if (pendingSpeech == id) { tts?.stop(); completeSpeech(id) } }, 10000L)
    }
    private fun accept(text: String) {
        live.text = text
        val normalized = text.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")
        val command = normalized in setOf("gpt", "geepeetee", "chatgpt", "chatgeepeetee") && execute.isChecked
        lines.addFirst(if (command) "$text → Open GPT Voice" else text)
        while (lines.size > 20) lines.removeLast()
        history.text = lines.joinToString("\n\n")
        pendingCommand = command
        if (echo.isChecked && ttsReady) {
            speaking = true; val id = "echo-${++utterance}"; pendingSpeech = id; status.text = if (strictTts.isChecked) "Repeating locally…" else "Repeating with system TTS…"
            val spoken = if (command) "G P T" else text
            val result = runCatching { tts?.speak(spoken, TextToSpeech.QUEUE_FLUSH, null, id) }.getOrNull()
            if (result == TextToSpeech.SUCCESS) {
                handler.postDelayed({ if (pendingSpeech == id) { tts?.stop(); completeSpeech(id) } }, 15000L); return
            }
            completeSpeech(id)
        } else finishUtterance()
    }
    private fun completeSpeech(id: String?) {
        if (id == null || id != pendingSpeech) return
        pendingSpeech = null; speaking = false
        if (ttsTest) { ttsTest = false; desired = wasDesired; updateButton(); if (active && desired) begin(); return }
        finishUtterance()
    }
    private fun finishUtterance() {
        if (!active || !desired) return
        val command = pendingCommand; pendingCommand = false
        if (command) {
            launching = true; status.text = "Opening ChatGPT Voice…"
            VoiceControlService.connected?.rememberPlayingMedia(false)
            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://chatgpt.com/voice")).setPackage("com.openai.chatgpt")) }
            catch (e: Exception) { VoiceControlService.connected?.cancelPendingMedia(); launching = false; status.text = "ChatGPT Voice launch failed: ${e.javaClass.simpleName}"; scheduleListen(800L) }
        } else scheduleListen(400L)
    }
}
