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
    companion object {
        @Volatile var instance: ScreenCaptureService? = null
        @Volatile var readerCallbackCount: Long = 0L
            private set
        @Volatile var lastServiceError: String = "Ошибок службы нет"
            private set
    }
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
                readerCallbackCount = 0L
                lastServiceError = "Ошибок службы нет"
                activeProjection.registerCallback(projectionCallback, captureHandler)
                projectionCallbackRegistered = true
                val metrics = resources.displayMetrics
                val width = metrics.widthPixels.coerceAtLeast(1)
                val height = metrics.heightPixels.coerceAtLeast(1)
                val density = metrics.densityDpi.coerceAtLeast(1)
                val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
                reader = imageReader
                imageReader.setOnImageAvailableListener({ r ->
                    readerCallbackCount++
                    var image: android.media.Image? = null
                    try {
                        image = r.acquireLatestImage()
                        if (image != null) BoardRecognizer.observe(image)
                    } catch (error: Exception) {
                        lastServiceError = "Ошибка обработки кадра: ${error.message ?: error.javaClass.simpleName}"
                        BoardRecognizer.recordCaptureFailure(lastServiceError)
                    } finally {
                        try { image?.close() } catch (_: Exception) { }
                    }
                }, captureHandler)
                display = activeProjection.createVirtualDisplay(
                    "BrawlCapture", width, height, density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    imageReader.surface, null, captureHandler
                )
                if (display == null) throw IllegalStateException("VirtualDisplay не создан")
            } catch (error: Exception) {
                lastServiceError = "Ошибка запуска захвата: ${error.message ?: error.javaClass.simpleName}"
                BoardRecognizer.recordCaptureFailure(lastServiceError)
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

    fun resumeAfterTraining() {
        autoPlayController?.resumeAfterTraining()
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
