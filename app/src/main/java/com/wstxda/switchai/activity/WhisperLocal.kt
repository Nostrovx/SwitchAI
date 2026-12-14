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
    fun cancel() { synchronized(lock) { ++epoch; runCatching { recording?.stop() } } }
    fun close() { closed = true; cancel(); worker.execute { engine?.release(); engine = null }; worker.shutdown() }
    @SuppressLint("MissingPermission") // caller checks RECORD_AUDIO
    fun listen(directory: File, status: (String) -> Unit, result: (String, Long) -> Unit, error: (String) -> Unit) {
        if (closed) return
        val token = synchronized(lock) { ++epoch; epoch }
        worker.execute {
            fun current() = !closed && epoch == token
            var recorder: AudioRecord? = null
            try {
                if (!current()) return@execute
                val asr = engine ?: OfflineRecognizer(config = OfflineRecognizerConfig(modelConfig = OfflineModelConfig(
                    whisper = OfflineWhisperModelConfig(encoder = File(directory,"base.en-encoder.int8.onnx").absolutePath,
                        decoder = File(directory,"base.en-decoder.int8.onnx").absolutePath, language = "en"),
                    tokens = File(directory,"base.en-tokens.txt").absolutePath, numThreads = 4, provider = "cpu", modelType = "whisper"
                ))).also { engine = it }
                if (!current()) return@execute
                val rate = 16000
                val size = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                check(size > 0) { "Unsupported microphone format" }
                val audio = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(size, 3200))
                recorder = audio
                check(audio.state == AudioRecord.STATE_INITIALIZED) { "Microphone unavailable" }
                synchronized(lock) { if (!current()) return@execute; recording = audio; audio.startRecording() }
                status("Listening locally · Whisper Base English")
                val frame = ShortArray(320)
                val samples = FloatArray(rate * 12)
                val pre = FloatArray(rate / 4)
                var prePos = 0; var preCount = 0
                var count = 0; var voiced = 0; var quiet = 0; var onset = 0; var heard = false
                var noise = 70.0
                while (current()) {
                    val n = audio.read(frame, 0, frame.size)
                    if (!current()) break
                    check(n > 0) { "Microphone read $n" }
                    var sum = 0.0; for (i in 0 until n) { val v = frame[i].toDouble(); sum += v*v }
                    val rms = sqrt(sum/n)
                    val loud = rms > maxOf(180.0, noise*3.0)
                    if (!heard) {
                        if (!loud) noise = noise*0.98 + rms*0.02
                        for(i in 0 until n) { pre[prePos] = frame[i]/32768f; prePos=(prePos+1)%pre.size; preCount=minOf(preCount+1,pre.size) }
                        onset = if(loud) onset+1 else 0
                        if(onset < 3) continue
                        heard = true; voiced=onset; status("Speech detected · Whisper")
                        for(i in 0 until preCount) samples[count++]=pre[(prePos-preCount+i+pre.size)%pre.size]
                        continue
                    }
                    for(i in 0 until n) { if(count < samples.size) samples[count++]=frame[i]/32768f }
                    if(loud) { voiced++; quiet=0 } else quiet++
                    if(quiet>=32 || count>=samples.size) {
                        if(voiced>=7) break
                        heard=false; count=0; voiced=0; quiet=0; onset=0; preCount=0; prePos=0
                    }
                }
                synchronized(lock) { if(recording===audio) recording=null; runCatching { audio.stop() } }
                audio.release(); recorder=null
                if(!current()) return@execute
                status("Decoding locally · Whisper")
                val start=SystemClock.elapsedRealtime()
                val stream=asr.createStream()
                val text=try { stream.acceptWaveform(samples.copyOf(count),rate); asr.decode(stream); asr.getResult(stream).text.trim() } finally { stream.release() }
                if(current()) result(text,SystemClock.elapsedRealtime()-start)
            } catch(e: Throwable) { if(current()) error(e.message ?: e.javaClass.simpleName) }
            finally { recorder?.let { r -> synchronized(lock) { if(recording===r) recording=null; runCatching { r.stop() } }; runCatching { r.release() } } }
        }
    }
}
