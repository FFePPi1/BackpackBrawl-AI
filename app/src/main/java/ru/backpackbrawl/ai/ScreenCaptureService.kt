package ru.backpackbrawl.ai

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.HandlerThread

class ScreenCaptureService : Service() {
    companion object { @Volatile var instance: ScreenCaptureService? = null }
    private var autoPlayController: AutoPlayController? = null
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var projectionCallbackRegistered = false
    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopAutoplay("Android остановил захват экрана. Автоигра прекращена.")
            reader?.setOnImageAvailableListener(null, null)
            display?.release()
            display = null
            reader?.close()
            reader = null
            stopSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        captureThread = HandlerThread("BrawlFrameAnalysis").also { it.start() }
        captureHandler = Handler(captureThread!!.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotification()
        val code = intent?.getIntExtra("result_code", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data = intent?.getParcelableExtra<Intent>("projection_data")
        if (code == Activity.RESULT_OK && data != null) {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            try {
                val activeProjection = manager.getMediaProjection(code, data)
                    ?: throw IllegalStateException("MediaProjection не создан")
                projection = activeProjection
                activeProjection.registerCallback(projectionCallback, captureHandler)
                projectionCallbackRegistered = true
                val metrics = resources.displayMetrics
                reader = ImageReader.newInstance(metrics.widthPixels, metrics.heightPixels, PixelFormat.RGBA_8888, 2)
                display = activeProjection.createVirtualDisplay(
                    "BrawlCapture", metrics.widthPixels, metrics.heightPixels,
                    metrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader?.surface, null, captureHandler
                )
                if (display == null) throw IllegalStateException("VirtualDisplay не создан")
                reader?.setOnImageAvailableListener({ r ->
                    val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try { BoardRecognizer.observe(image) } finally { image.close() }
                }, captureHandler)
            } catch (error: Exception) {
                stopAutoplay("Не удалось запустить захват экрана: ${error.message ?: "ошибка Android"}.")
                stopSelf()
            }
        } else {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    fun startAutoplay() {
        if (autoPlayController == null) {
            autoPlayController = AutoPlayController(this) { }
        }
        autoPlayController?.start()
    }

    fun stopAutoplay(message: String = "Автоигра остановлена.") {
        autoPlayController?.stop(message)
    }

    private fun createNotification() {
        val channelId = "brawl_capture"
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(channelId, "Захват экрана", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val n = Notification.Builder(this, channelId)
            .setContentTitle("Backpack Brawl AI")
            .setContentText("Захват экрана активен")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()
        startForeground(41, n)
    }

    override fun onDestroy() {
        autoPlayController?.stop("Захват экрана остановлен. Автоигра прекращена.")
        autoPlayController = null
        instance = null
        reader?.setOnImageAvailableListener(null, null)
        if (projectionCallbackRegistered) {
            try { projection?.unregisterCallback(projectionCallback) } catch (_: Exception) { }
            projectionCallbackRegistered = false
        }
        display?.release()
        display = null
        reader?.close()
        reader = null
        try { projection?.stop() } catch (_: Exception) { }
        projection = null
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null
}
