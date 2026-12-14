package com.wstxda.switchai.activity

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/** Private, verified model installation. No speech is ever sent to either download host. */
internal object LocalVoiceModel {
    private const val NAME = "vosk-model-small-en-us-0.15"
    private const val HASH = "30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498"
    private val sources = listOf(
        "https://alphacephei.com/vosk/models/$NAME.zip",
        "https://huggingface.co/rhasspy/vosk-models/resolve/main/en/$NAME.zip"
    )
    private val lock = Any()
    fun directory(files: File) = File(File(files, "local-voice"), NAME)
    fun installed(files: File): Boolean {
        val dir = directory(files)
        return File(dir, ".verified").let { it.isFile && runCatching { it.readText() == HASH }.getOrDefault(false) } &&
            File(dir, "am/final.mdl").isFile && File(dir, "conf/model.conf").isFile
    }
    fun prepare(files: File, cancelled: () -> Boolean, report: (String) -> Unit): File = synchronized(lock) {
        fun checkActive() { if (cancelled()) throw IOException("Installation cancelled") }
        checkActive()
        val target = directory(files)
        if (installed(files)) return@synchronized target
        val root = target.parentFile!!
        check(root.mkdirs() || root.isDirectory)
        if (root.usableSpace < 160L * 1024 * 1024) throw IOException("Need at least 160 MB free storage")
        val zip = File(root, "model.zip.part")
        val staging = File(root, "extract.part")
        try {
            var downloaded = false
            var failure: Exception? = null
            for ((index, source) in sources.withIndex()) {
                checkActive()
                try {
                    report("Downloading English model (41 MB) · source ${index + 1}/${sources.size}")
                    val connection = URL(source).openConnection() as HttpURLConnection
                    connection.connectTimeout = 20000; connection.readTimeout = 20000
                    connection.instanceFollowRedirects = true
                    try {
                        check(connection.responseCode in 200..299) { "HTTP ${connection.responseCode}" }
                        check(connection.url.protocol == "https") { "Insecure redirect" }
                        val total = connection.contentLengthLong
                        val digest = MessageDigest.getInstance("SHA-256")
                        var count = 0L; var previous = -1L
                        connection.inputStream.use { input -> zip.outputStream().buffered().use { output ->
                            val buffer = ByteArray(65536)
                            while (true) {
                                checkActive()
                                val n = input.read(buffer); if (n < 0) break
                                count += n
                                check(count <= 64L * 1024 * 1024) { "Unexpected download size" }
                                digest.update(buffer, 0, n); output.write(buffer, 0, n)
                                val progress = if (total > 0) count * 100 / total else count / 1048576
                                if (progress != previous) {
                                    previous = progress
                                    report(if (total > 0) "Downloading model… $progress%" else "Downloading model… $progress MB")
                                }
                            }
                        } }
                        val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                        check(actual == HASH) { "Model checksum mismatch" }
                        downloaded = true
                    } finally { connection.disconnect() }
                    break
                } catch (e: Exception) { failure = e; zip.delete(); checkActive() }
            }
            if (!downloaded) throw IOException("Download failed: ${failure?.message ?: "unknown error"}")
            report("Verified download · extracting model…")
            staging.deleteRecursively(); check(staging.mkdirs())
            val canonical = staging.canonicalPath + File.separator
            var expanded = 0L; var entries = 0
            ZipInputStream(zip.inputStream().buffered()).use { stream ->
                while (true) {
                    checkActive()
                    val entry = stream.nextEntry ?: break
                    check(++entries <= 2000) { "Too many model files" }
                    val out = File(staging, entry.name).canonicalFile
                    check(out.path.startsWith(canonical)) { "Invalid archive path" }
                    if (entry.isDirectory) check(out.mkdirs() || out.isDirectory)
                    else {
                        check(out.parentFile!!.mkdirs() || out.parentFile!!.isDirectory)
                        out.outputStream().buffered().use { output ->
                            val buffer = ByteArray(65536)
                            while (true) {
                                checkActive()
                                val n = stream.read(buffer); if (n < 0) break
                                expanded += n
                                check(expanded <= 160L * 1024 * 1024) { "Expanded model too large" }
                                output.write(buffer, 0, n)
                            }
                        }
                    }
                    stream.closeEntry()
                }
            }
            val extracted = File(staging, NAME)
            check(File(extracted, "am/final.mdl").isFile && File(extracted, "conf/model.conf").isFile) { "Incomplete model" }
            File(extracted, ".verified").writeText(HASH)
            checkActive()
            if (target.exists()) check(target.deleteRecursively())
            check(extracted.renameTo(target)) { "Model installation failed" }
            target
        } finally { zip.delete(); staging.deleteRecursively() }
    }
}
