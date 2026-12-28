package ru.backpackbrawl.ai

import android.content.Context
import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Durable append-only diagnostic journal. */
object AiDiagnosticLog {
    private const val FILE_NAME = "diagnostic.log"
    private const val MAX_FILE_BYTES = 64L * 1024L * 1024L
    private val lock = Any()
    @Volatile private var logFile: File? = null
    private val formatter = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US) }
    private val processStartedAt = SystemClock.elapsedRealtime()
    private var limitWarningWritten = false

    fun initialize(context: Context) {
        synchronized(lock) {
            val file = File(context.applicationContext.filesDir, FILE_NAME)
            logFile = file
            appendLocked("=== LOGGER_READY file=" + file.name + " existingBytes=" + (if (file.exists()) file.length() else 0) + " ===")
        }
    }

    fun add(message: String) {
        synchronized(lock) { appendLocked(message) }
    }

    private fun appendLocked(message: String) {
        val file = logFile ?: return
        val line = "[" + formatter.get().format(Date()) + " +" + SystemClock.elapsedRealtime() + "ms] " + message + "\n"
        try {
            if ((if (file.exists()) file.length() else 0L) + line.toByteArray(Charsets.UTF_8).size > MAX_FILE_BYTES) {
                if (!limitWarningWritten) {
                    limitWarningWritten = true
                    file.appendText("[LOG_LIMIT_REACHED] Файл достиг 64 MiB; старые записи не удалены, новые события не записываются.\n", Charsets.UTF_8)
                }
                return
            }
            file.appendText(line, Charsets.UTF_8)
        } catch (_: Exception) {
            // Diagnostics must never crash normal bot operation.
        }
    }

    fun fileSize(): Long = synchronized(lock) { logFile?.takeIf { it.exists() }?.length() ?: 0L }

    /** Copies a stable-size snapshot to the supplied stream without loading the journal into memory. */
    fun copyTo(output: java.io.OutputStream): Long {
        val snapshot = synchronized(lock) {
            val file = logFile?.takeIf { it.exists() } ?: return 0L
            file to file.length()
        }
        val file = snapshot.first
        var remaining = snapshot.second
        var copied = 0L
        java.io.BufferedInputStream(file.inputStream()).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (remaining > 0L) {
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (count < 0) break
                output.write(buffer, 0, count)
                copied += count
                remaining -= count
            }
        }
        output.flush()
        return copied
    }
    fun readChunk(offset: Long, maxBytes: Int = 96 * 1024): String = synchronized(lock) {
        try {
            val file = logFile?.takeIf { it.exists() } ?: return@synchronized ""
            if (offset >= file.length()) return@synchronized ""
            java.io.RandomAccessFile(file, "r").use { raf ->
                raf.seek(offset.coerceAtLeast(0L))
                val bytes = ByteArray(minOf(maxBytes.toLong(), file.length() - raf.filePointer).toInt())
                raf.readFully(bytes)
                String(bytes, Charsets.UTF_8)
            }
        } catch (_: Exception) { "" }
    }

    fun readTail(maxBytes: Int = 96 * 1024): String = synchronized(lock) {
        try {
            val file = logFile?.takeIf { it.exists() } ?: return@synchronized ""
            val start = (file.length() - maxBytes).coerceAtLeast(0L)
            java.io.RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val bytes = ByteArray((file.length() - start).toInt())
                raf.readFully(bytes)
                String(bytes, Charsets.UTF_8)
            }
        } catch (_: Exception) { "" }
    }

    fun clear() {
        synchronized(lock) {
            try {
                logFile?.writeText("", Charsets.UTF_8)
                limitWarningWritten = false
                appendLocked("=== LOG_CLEARED_BY_USER ===")
            } catch (_: Exception) { }
        }
    }

    fun elapsedSinceProcessStartMs(): Long = (SystemClock.elapsedRealtime() - processStartedAt).coerceAtLeast(0L)
}
