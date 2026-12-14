package com.wstxda.switchai.activity

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.math.sqrt

internal object WhisperFiles {
    private const val BASE = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-base.en/resolve/59eea950fc76df2453efb57e6c0fd334548e8ffe/"
    private val files = linkedMapOf(
        "base.en-encoder.int8.onnx" to "ef6b936f4c9b1d90a3b68634b60c4ed8576b26172b33c2535ec0e933c9edb823",
        "base.en-decoder.int8.onnx" to "f7162ad6db2dbef16cfaeaa7f945b9d7dd9c1b8d472f6aca82f2273d185e4d41",
        "base.en-tokens.txt" to ""
    )
    fun dir(root: File) = File(root, "local-voice/whisper-base-en-int8")
    fun installed(root: File): Boolean = File(dir(root), ".ready").isFile && files.keys.all { File(dir(root), it).length() > 0 }
    @Synchronized fun prepare(root: File, cancelled: () -> Boolean, report: (String) -> Unit): File {
        val d = dir(root)
        if (installed(root)) return d
        check(d.mkdirs() || d.isDirectory)
        check(d.usableSpace >= 200L * 1024 * 1024) { "Need 200 MB free storage" }
        for ((name, hash) in files) {
            check(!cancelled()) { "Cancelled" }
            val part = File(d, "$name.part")
            val dest = File(d, name)
            val conn = URL(BASE + name).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 20000; conn.readTimeout = 20000
                check(conn.responseCode in 200..299 && conn.url.protocol == "https") { "Download HTTP ${conn.responseCode}" }
                val digest = MessageDigest.getInstance("SHA-256")
                var count = 0L; var previous = -1L
                val total = conn.contentLengthLong
                conn.inputStream.use { input -> part.outputStream().buffered().use { out ->
                    val b = ByteArray(65536)
                    while (true) {
                        check(!cancelled()) { "Cancelled" }
                        val n = input.read(b); if (n < 0) break
                        count += n; check(count <= 180L * 1024 * 1024)
                        digest.update(b, 0, n); out.write(b, 0, n)
                        val progress = if (total > 0) count * 100 / total else count / 1048576
                        if (progress != previous) { previous = progress; report("Whisper $name: $progress${if (total > 0) "%" else " MB"}") }
                    }
                } }
                check(count > 0 && (total < 0 || count == total)) { "Incomplete file" }
                val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                check(hash.isEmpty() || actual == hash) { "Checksum mismatch: $name" }
                if (hash.isEmpty()) check(part.length() in 100000L..2000000L) { "Invalid token table" }
                if (dest.exists()) check(dest.delete())
                check(part.renameTo(dest))
            } finally { conn.disconnect(); part.delete() }
        }
        File(d, ".ready").writeText(BASE)
        return d
    }
}

/** Single worker owns all native inference objects. Audio is stopped on leaving the lab. */
internal class WhisperLocal {
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var epoch = 0L
    @Volatile private var closed = false
    private val lock = Any()
    private var recording: AudioRecord? = null
    private var engine: OfflineRecognizer? = null
    private var engineThreads = 0
    data class Timing(val speechMs: Long, val endpointMs: Long, val decodeMs: Long,
                      val responseMs: Long, val threads: Int, val forced: Boolean)
    data class Level(val inputDb: Int, val noiseDb: Int, val thresholdDb: Int, val phase: String)
    fun cancel() { synchronized(lock) { ++epoch; runCatching { recording?.stop() } } }
    fun close() { closed = true; cancel(); worker.execute { engine?.release(); engine = null }; worker.shutdown() }
    @SuppressLint("MissingPermission") // caller checks RECORD_AUDIO
    fun listen(directory: File, silenceMs: Int, requestedThreads: Int,
               status: (String) -> Unit, level: (Level) -> Unit,
               result: (String, Timing) -> Unit, error: (String) -> Unit) {
        if (closed) return
        val token = synchronized(lock) { ++epoch; epoch }
        worker.execute {
            fun current() = !closed && epoch == token
            var recorder: AudioRecord? = null
            try {
                if (!current()) return@execute
                val threads = if (requestedThreads == 0) minOf(4, Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
                    else requestedThreads.coerceIn(1, 8)
                if (engine != null && engineThreads != threads) {
                    engine?.release(); engine = null
                }
                if (engine == null) status("Loading Whisper · $threads CPU threads…")
                val asr = engine ?: OfflineRecognizer(config = OfflineRecognizerConfig(modelConfig = OfflineModelConfig(
                    whisper = OfflineWhisperModelConfig(encoder = File(directory,"base.en-encoder.int8.onnx").absolutePath,
                        decoder = File(directory,"base.en-decoder.int8.onnx").absolutePath, language = "en"),
                    tokens = File(directory,"base.en-tokens.txt").absolutePath, numThreads = threads, provider = "cpu", modelType = "whisper"
                ))).also { engine = it; engineThreads = threads }
                if (!current()) return@execute
                val rate = 16000
                val size = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                check(size > 0) { "Unsupported microphone format" }
                val audio = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(size, 3200))
                recorder = audio
                check(audio.state == AudioRecord.STATE_INITIALIZED) { "Microphone unavailable" }
                synchronized(lock) { if (!current()) return@execute; recording = audio; audio.startRecording() }
                status("Calibrating ambient noise · 300 ms…")
                val frame = ShortArray(320) // 20 ms at 16 kHz
                val samples = FloatArray(rate * 12)
                val pre = FloatArray(rate / 3)
                val gate = AdaptiveVoiceGate(silenceMs)
                var prePos = 0; var preCount = 0
                var count = 0; var heard = false
                var onsetAt = 0L; var lastVoiceAt = 0L; var endpointAt = 0L
                var lastMeterAt = 0L; var forced = false; var voicedFrames = 0
                var previousPhase = ""
                while (current()) {
                    // Fill a complete frame even if the device returns a short read.
                    var filled = 0
                    while (filled < frame.size && current()) {
                        val n = audio.read(frame, filled, frame.size - filled)
                        if (!current()) break
                        check(n > 0) { "Microphone read $n" }
                        filled += n
                    }
                    if (!current()) break
                    val now = SystemClock.elapsedRealtime()
                    var sum = 0.0
                    for (v in frame) { val x = v.toDouble(); sum += x*x }
                    val rms = sqrt(sum / frame.size)
                    val state = gate.update(rms)
                    val phase = when (state) {
                        AdaptiveVoiceGate.State.CALIBRATING -> "Calibrating"
                        AdaptiveVoiceGate.State.IDLE, AdaptiveVoiceGate.State.REJECT -> "Listening"
                        AdaptiveVoiceGate.State.START, AdaptiveVoiceGate.State.VOICE -> "Speech"
                        AdaptiveVoiceGate.State.QUIET, AdaptiveVoiceGate.State.END -> "Silence"
                    }
                    if (phase != previousPhase || now - lastMeterAt >= 100L) {
                        lastMeterAt = now; previousPhase = phase
                        level(Level(gate.dbfs(rms).toInt(), gate.dbfs(gate.noise).toInt(), gate.dbfs(gate.threshold).toInt(), phase))
                    }
                    if (!heard) {
                        for (v in frame) { pre[prePos] = v/32768f; prePos = (prePos+1)%pre.size; preCount=minOf(preCount+1,pre.size) }
                        if (state != AdaptiveVoiceGate.State.START) continue
                        heard = true; voicedFrames = 3; onsetAt = now - 40L; lastVoiceAt = now
                        status("Speech detected · Whisper")
                        for (i in 0 until preCount) samples[count++] = pre[(prePos-preCount+i+pre.size)%pre.size]
                        continue
                    }
                    for (v in frame) { if (count < samples.size) samples[count++] = v/32768f }
                    if (state == AdaptiveVoiceGate.State.VOICE) { lastVoiceAt = now; voicedFrames++ }
                    if (state == AdaptiveVoiceGate.State.REJECT) {
                        heard = false; count = 0; preCount = 0; prePos = 0; voicedFrames = 0
                        status("Listening locally · Whisper")
                        continue
                    }
                    if (state == AdaptiveVoiceGate.State.END || count >= samples.size) {
                        endpointAt = now; forced = state != AdaptiveVoiceGate.State.END
                        break
                    }
                }
                synchronized(lock) { if(recording===audio) recording=null; runCatching { audio.stop() } }
                audio.release(); recorder=null
                if(!current()) return@execute
                if (voicedFrames < 7 || endpointAt == 0L) {
                    result("", Timing(0, 0, 0, 0, threads, forced)); return@execute
                }
                status("Decoding locally · Whisper ($threads threads)")
                // Retain a small tail, not the entire endpoint silence, for inference.
                val endpointMs = (endpointAt - lastVoiceAt).coerceAtLeast(0L)
                val trimSamples = ((endpointMs - 180L).coerceAtLeast(0L) * rate / 1000L).toInt()
                val decodeCount = (count - trimSamples).coerceIn(minOf(count, rate / 4), count)
                val start=SystemClock.elapsedRealtime()
                val stream=asr.createStream()
                val text=try { stream.acceptWaveform(samples.copyOf(decodeCount),rate); asr.decode(stream); asr.getResult(stream).text.trim() } finally { stream.release() }
                val finished = SystemClock.elapsedRealtime()
                if(current()) result(text, Timing((lastVoiceAt-onsetAt).coerceAtLeast(0L), endpointMs,
                    finished-start, (finished-lastVoiceAt).coerceAtLeast(0L), threads, forced))
            } catch(e: Throwable) { if(current()) error(e.message ?: e.javaClass.simpleName) }
            finally { recorder?.let { r -> synchronized(lock) { if(recording===r) recording=null; runCatching { r.stop() } }; runCatching { r.release() } } }
        }
    }
}
