package ru.backpackbrawl.ai

import android.app.Application
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

class AppContext : Application() {
    companion object {
        lateinit var instance: AppContext
            private set
    }

    private val heartbeat = Handler(Looper.getMainLooper())
    private val heartbeatTask = object : Runnable {
        override fun run() {
            AiDiagnosticLog.add("LOGGER_HEARTBEAT processUptimeMs=" + AiDiagnosticLog.elapsedSinceProcessStartMs())
            heartbeat.postDelayed(this, 30_000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        AiDiagnosticLog.initialize(this)
        AiDiagnosticLog.add("SESSION_START process=app")
        heartbeat.postDelayed(heartbeatTask, 30_000L)

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
                val report = "THREAD: " + thread.name + "\nTIME: " + System.currentTimeMillis() + "\n\n" + trace
                File(filesDir, "last_crash.txt").writeText(report.takeLast(120_000), Charsets.UTF_8)
                AiDiagnosticLog.add("UNCAUGHT_EXCEPTION thread=" + thread.name + " type=" + error.javaClass.name + " message=" + error.message)
            } catch (_: Throwable) {
                // Never interfere with Android's normal crash handling.
            }
            previous?.uncaughtException(thread, error)
        }
    }
}
