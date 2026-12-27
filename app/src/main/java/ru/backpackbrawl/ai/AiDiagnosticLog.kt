package ru.backpackbrawl.ai

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Session-only in-memory diagnostic log. A fresh process starts with an empty journal. */
object AiDiagnosticLog {
    private const val MAX_ENTRIES = 1200
    private val lock = Any()
    private val entries = ArrayDeque<String>()
    private val formatter = ThreadLocal.withInitial { SimpleDateFormat("HH:mm:ss.SSS", Locale.US) }

    fun add(message: String) {
        synchronized(lock) {
            entries.addLast("[\${formatter.get().format(Date())}] $message")
            while (entries.size > MAX_ENTRIES) entries.removeFirst()
        }
    }

    fun snapshot(): String = synchronized(lock) { entries.joinToString("\n") }

    fun clear() {
        synchronized(lock) { entries.clear() }
    }
}
