package com.kerneldroid.karchiver.data.log

import com.kerneldroid.karchiver.data.bestEffort
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.Process
import com.kerneldroid.karchiver.data.RustBridge
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object LogReport {

    private const val RUST_LOG_NAME = "karchiver-rust.log"
    internal const val MAX_RUST_LOG_BYTES: Int = 256 * 1024
    internal const val MAX_LOGCAT_BYTES: Int = 256 * 1024
    private const val LOGCAT_TIMEOUT_SECONDS: Long = 5L

    fun rustLogFile(context: Context): File = File(context.cacheDir, RUST_LOG_NAME)

    suspend fun collect(context: Context): String = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        buildString {
            appendLine("KArchiver log report")
            appendLine("time: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
            appendLine("package: ${appContext.packageName}")
            appendLine("version: ${versionName(appContext)}")
            appendLine("device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("rust: ${if (RustBridge.isLoaded()) "loaded" else "unavailable"}")
            appendLine()
            appendLine("===== system log (warnings and above, this app) =====")
            appendLine(logcat())
            appendLine()
            appendLine("===== app log =====")
            appendLine(KLog.dump().ifBlank { "(empty)" })
            appendLine()
            appendLine("===== rust log =====")
            appendLine(readTail(rustLogFile(appContext)).ifBlank { "(empty)" })
        }
    }

    suspend fun save(context: Context, content: String): File? = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "KArchiver"
            )
            if (!dir.exists() && !dir.mkdirs()) return@runCatching null
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val file = File(dir, "karchiver-logs-$stamp.txt")
            file.writeText(content)
            file
        }.getOrNull()
    }

    private fun versionName(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
    }.getOrDefault("?")

    private fun logcat(): String = runCatching {
        val proc = ProcessBuilder(
            "logcat", "-d", "-v", "threadtime", "--pid=${Process.myPid()}", "*:W"
        ).redirectErrorStream(true).start()
        var captured = ""
        val readerThread = Thread({
            captured = runCatching {
                readCapped(proc.inputStream, MAX_LOGCAT_BYTES)
            }.getOrDefault("")
        }, "karchiver-logcat-reader").apply {
            isDaemon = true
            start()
        }
        try {
            val finished = proc.waitFor(LOGCAT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
            }
            readerThread.join(1_000L)
            captured.trim()
        } finally {
            bestEffort { if (proc.isAlive) proc.destroyForcibly() }
        }
    }.getOrDefault("(logcat unavailable)")

    internal fun readCapped(input: InputStream, maxBytes: Int = MAX_LOGCAT_BYTES): String {
        if (maxBytes <= 0) return ""
        val out = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
        val buf = ByteArray(8192)
        var truncated = false
        input.use { stream ->
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                val remaining = maxBytes - out.size()
                if (remaining > 0) {
                    val toWrite = minOf(n, remaining)
                    out.write(buf, 0, toWrite)
                    if (toWrite < n) truncated = true
                } else {
                    truncated = true
                }
            }
        }
        val text = out.toString(Charsets.UTF_8.name())
        return if (truncated) {
            "$text\n... (truncated at $maxBytes bytes) ..."
        } else {
            text
        }
    }

    internal fun readTail(file: File, maxBytes: Int = MAX_RUST_LOG_BYTES): String = runCatching {
        if (!file.isFile || maxBytes <= 0) return@runCatching ""
        val length = file.length()
        if (length <= 0L) return@runCatching ""
        RandomAccessFile(file, "r").use { raf ->
            val truncated = length > maxBytes.toLong()
            val toRead = minOf(length, maxBytes.toLong()).toInt()
            if (truncated) {
                raf.seek(length - toRead)
            }
            val buf = ByteArray(toRead)
            raf.readFully(buf)
            val raw = String(buf, Charsets.UTF_8)
            val body = if (truncated) {
                val nl = raw.indexOf('\n')
                val clean = if (nl >= 0 && nl + 1 < raw.length) raw.substring(nl + 1) else raw
                "... (truncated, showing last $maxBytes bytes of $length) ...\n$clean"
            } else {
                raw
            }
            body.trim()
        }
    }.getOrDefault("")
}
