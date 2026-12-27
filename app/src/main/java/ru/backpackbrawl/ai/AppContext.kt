package ru.backpackbrawl.ai

import android.app.Application
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

class AppContext : Application() {
    companion object {
        lateinit var instance: AppContext
            private set
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
                val report = "THREAD: ${thread.name}\nTIME: ${System.currentTimeMillis()}\n\n$trace"
                File(filesDir, "last_crash.txt").writeText(report.takeLast(120_000), Charsets.UTF_8)
            } catch (_: Throwable) {
                // Never interfere with Android's normal crash handling.
            }
            previous?.uncaughtException(thread, error)
        }
    }
}
