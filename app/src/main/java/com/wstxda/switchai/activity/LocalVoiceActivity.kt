package com.wstxda.switchai.activity

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import com.wstxda.switchai.service.VoiceControlService
import java.util.Locale

/** Foreground-only experimental local recognizer. No cloud recognizer fallback. */
class LocalVoiceActivity : BaseActivity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var live: TextView
    private lateinit var history: TextView
    private lateinit var runButton: Button
    private lateinit var execute: CheckBox
    private lateinit var echo: CheckBox
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var active = false
    private var desired = true
    private var listening = false
    private var speaking = false
    private var launching = false
    private var generation = 0L
    private var utterance = 0L
    private var pendingSpeech: String? = null
    private var pendingCommand = false
    private var consecutiveErrors = 0
    private val lines = ArrayDeque<String>()
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && active && desired) scheduleListen(100L)
        else { desired = false; updateButton(); status.text = "Microphone permission required. Tap Start to retry." }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        fun px(n: Int) = (n * dp).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(32), px(20), px(24))
        }
        val back = Button(this).apply { text = "Back to SwitchAI"; setOnClickListener { finish() } }
        column.addView(back)
        column.addView(TextView(this).apply { text = "Local Voice Lab"; textSize = 26f })
        column.addView(TextView(this).apply {
            text = "Experimental · English · on-device only\nSay GPT to open ChatGPT Voice. Other speech is echoed, not executed. Listening stops when this screen is left."
            textSize = 15f; setPadding(0, px(12), 0, px(16))
        })
        status = TextView(this).apply { text = "Initializing…"; textSize = 17f }
        live = TextView(this).apply { text = "Say something…"; textSize = 25f; setPadding(0, px(16), 0, px(16)) }
        echo = CheckBox(this).apply { text = "Repeat recognized speech aloud (offline voice)"; isChecked = true }
        execute = CheckBox(this).apply { text = "Execute GPT command"; isChecked = true }
        runButton = Button(this).apply { text = "Stop listening"; setOnClickListener {
            desired = !desired
            updateButton()
            if (desired) { consecutiveErrors = 0; begin() } else { stopSession(); status.text = "Stopped" }
        } }
        history = TextView(this).apply { textSize = 16f; setTextIsSelectable(true) }
        column.addView(status); column.addView(live); column.addView(echo); column.addView(execute); column.addView(runButton)
        column.addView(TextView(this).apply { text = "Recognized speech (this session)"; textSize = 18f; setPadding(0, px(20), 0, px(8)) })
        column.addView(history)
        setContentView(ScrollView(this).apply { addView(column) })
        initTts()
    }

    override fun onResume() {
        super.onResume()
        active = true; launching = false; consecutiveErrors = 0
        if (desired) begin()
    }
    override fun onPause() {
        active = false
        stopSession()
        super.onPause()
    }
    override fun onDestroy() {
        stopSession()
        tts?.shutdown(); tts = null
        super.onDestroy()
    }
    private fun updateButton() { runButton.text = if (desired) "Stop listening" else "Start listening" }
    private fun stopSession() {
        ++generation; ++utterance
        handler.removeCallbacksAndMessages(null)
        listening = false; speaking = false; pendingSpeech = null; pendingCommand = false
        runCatching { recognizer?.cancel() }; runCatching { recognizer?.destroy() }; recognizer = null
        runCatching { tts?.stop() }
    }
    private fun begin() {
        if (!active || !desired || launching) return
        if (Build.VERSION.SDK_INT < 31 || !runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(this) }.getOrDefault(false)) {
            status.text = "No on-device recognition engine available. Install or enable a device speech service; no online fallback."
            desired = false; updateButton(); return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.RECORD_AUDIO); return
        }
        scheduleListen(100L)
    }
    private fun scheduleListen(delay: Long) {
        val token = generation
        handler.postDelayed({ if (token == generation) listen() }, delay)
    }
    private fun listen() {
        if (!active || !desired || launching || listening || speaking) return
        if (VoiceControlService.connected?.hasVoice() == true) {
            status.text = "ChatGPT Voice active; waiting for microphone"
            scheduleListen(1000L); return
        }
        if (Build.VERSION.SDK_INT < 31) return
        val token = generation
        // New recognizer per utterance avoids stale callbacks and busy-state races.
        runCatching { recognizer?.destroy() }
        val r = try { SpeechRecognizer.createOnDeviceSpeechRecognizer(this) }
        catch (e: Exception) { status.text = "On-device recognizer unavailable: ${e.javaClass.simpleName}"; desired = false; updateButton(); return }
        recognizer = r
        fun current() = token == generation && recognizer === r && active && desired
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { if (current()) status.text = "Listening locally…" }
            override fun onBeginningOfSpeech() { if (current()) status.text = "Hearing speech…" }
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { if (current()) status.text = "Recognizing…" }
            override fun onPartialResults(partialResults: Bundle?) {
                if (current()) partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { live.text = it }
            }
            override fun onResults(results: Bundle?) {
                if (!current()) return
                listening = false; consecutiveErrors = 0
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                if (text.isEmpty()) { scheduleListen(300L); return }
                accept(text)
            }
            override fun onError(error: Int) {
                if (!current()) return
                listening = false
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> { consecutiveErrors = 0; scheduleListen(300L) }
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                        status.text = "English offline model unavailable. Download English in device speech settings, then tap Start."
                        desired = false; updateButton()
                    }
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> { status.text = "Microphone permission missing"; desired = false; updateButton() }
                    else -> {
                        consecutiveErrors++
                        status.text = "Local recognition error $error (attempt $consecutiveErrors)"
                        if (consecutiveErrors >= 4) { desired = false; updateButton() }
                        else scheduleListen(700L * consecutiveErrors)
                    }
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        }
        try { listening = true; status.text = "Starting local recognizer…"; r.startListening(intent) }
        catch (e: Exception) { listening = false; status.text = "Recognition failed: ${e.javaClass.simpleName}"; desired = false; updateButton() }
    }
    private fun initTts() {
        tts = TextToSpeech(this) { result ->
            handler.post {
                if (isDestroyed) return@post
                val engine = tts ?: return@post
                if (result == TextToSpeech.SUCCESS) {
                    val localVoice = runCatching {
                        engine.voices?.filter { !it.isNetworkConnectionRequired && it.locale.language == "en" && !it.features.orEmpty().contains("notInstalled") }
                            ?.sortedWith(compareByDescending<android.speech.tts.Voice> { it.locale.country == "US" }.thenByDescending { it.quality })?.firstOrNull()
                    }.getOrNull()
                    ttsReady = localVoice != null && engine.setVoice(localVoice) == TextToSpeech.SUCCESS
                }
                echo.text = if (ttsReady) "Repeat recognized speech aloud (offline voice)" else "Offline TTS unavailable · text only"
                echo.isEnabled = ttsReady
            }
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { handler.post { completeSpeech(utteranceId) } }
            @Deprecated("Deprecated in Java") override fun onError(utteranceId: String?) { handler.post { completeSpeech(utteranceId) } }
        })
    }
    private fun accept(text: String) {
        live.text = text
        val normalized = text.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")
        val command = normalized == "gpt" && execute.isChecked
        lines.addFirst(if (command) "$text  →  Open GPT Voice" else text)
        while (lines.size > 20) lines.removeLast()
        history.text = lines.joinToString("\n\n")
        pendingCommand = command
        // The recognizer is idle before speaking; destroy it to release the mic.
        runCatching { recognizer?.destroy() }; recognizer = null
        if (echo.isChecked && ttsReady) {
            speaking = true
            val id = "echo-${++utterance}"
            pendingSpeech = id
            status.text = "Repeating locally…"
            val result = runCatching { tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) }.getOrNull()
            if (result == TextToSpeech.SUCCESS) {
                handler.postDelayed({ if (pendingSpeech == id) { tts?.stop(); completeSpeech(id) } }, 12000L)
                return
            }
            completeSpeech(id)
        } else finishUtterance()
    }
    private fun completeSpeech(id: String?) {
        if (id == null || id != pendingSpeech) return
        pendingSpeech = null; speaking = false
        finishUtterance()
    }
    private fun finishUtterance() {
        if (!active || !desired) return
        val command = pendingCommand; pendingCommand = false
        if (command) {
            launching = true
            status.text = "Opening ChatGPT Voice…"
            VoiceControlService.connected?.rememberPlayingMedia(false)
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://chatgpt.com/voice")).setPackage("com.openai.chatgpt"))
            } catch (e: Exception) {
                VoiceControlService.connected?.cancelPendingMedia()
                launching = false; status.text = "ChatGPT Voice launch failed: ${e.javaClass.simpleName}"; scheduleListen(800L)
            }
        } else scheduleListen(350L)
    }
}
