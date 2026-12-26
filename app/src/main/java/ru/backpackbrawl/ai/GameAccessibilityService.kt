package ru.backpackbrawl.ai

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Canvas
import android.graphics.Paint
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.content.Context
import android.os.Build

class GameAccessibilityService : AccessibilityService() {
    companion object { @Volatile var instance: GameAccessibilityService? = null }
    private var overlay: CalibrationView? = null
    private var wm: WindowManager? = null
    private val points = mutableListOf<Pair<Float,Float>>()

    override fun onServiceConnected() { instance = this; wm = getSystemService(WINDOW_SERVICE) as WindowManager }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    fun beginCalibration() {
        if (overlay != null) return
        points.clear()
        overlay = CalibrationView(this) { x, y ->
            points.add(x to y)
            tap(x, y)
            getSharedPreferences("brawl_ai", Context.MODE_PRIVATE).edit()
                .putString("grid_points", points.joinToString(";") { "${it.first},${it.second}" })
                .putInt("calibration_count", points.size).apply()
            if (points.size >= 16) {
                overlay?.showComplete()
                overlay?.postDelayed({ removeOverlay() }, 1200)
            } else overlay?.invalidate()
        }
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE
        val params = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START }
        wm?.addView(overlay, params)
    }

    private fun removeOverlay() { try { overlay?.let { wm?.removeView(it) } } catch (_: Exception) {}; overlay = null }
    private fun tap(x: Float, y: Float) {
        val p = Path().apply { moveTo(x, y) }
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 70)).build()
        dispatchGesture(g, null, null)
    }

    fun swipe(direction: String, duration: Long = 220L): Boolean {
        val raw = getSharedPreferences("brawl_ai", Context.MODE_PRIVATE).getString("grid_points", null) ?: return false
        val pts = raw.split(";").mapNotNull { s -> s.split(",").takeIf { it.size == 2 }?.let { it[0].toFloatOrNull()?.let { x -> it[1].toFloatOrNull()?.let { y -> x to y } } } }
        if (pts.size != 16 || direction !in setOf("LEFT", "RIGHT", "UP", "DOWN")) return false
        val left = pts.minOf { it.first }; val right = pts.maxOf { it.first }
        val top = pts.minOf { it.second }; val bottom = pts.maxOf { it.second }
        val cx = (left + right) / 2f; val cy = (top + bottom) / 2f
        val insetX = (right-left)*0.43f; val insetY = (bottom-top)*0.43f
        val (sx,sy,ex,ey) = when(direction) {
            "LEFT" -> floatArrayOf(cx+insetX,cy,cx-insetX,cy)
            "RIGHT" -> floatArrayOf(cx-insetX,cy,cx+insetX,cy)
            "UP" -> floatArrayOf(cx,cy+insetY,cx,cy-insetY)
            else -> floatArrayOf(cx,cy-insetY,cx,cy+insetY)
        }
        val path = Path().apply { moveTo(sx,sy); lineTo(ex,ey) }
        val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path,0,duration)).build()
        return dispatchGesture(gesture, null, null)
    }

    override fun onDestroy() { removeOverlay(); instance = null; super.onDestroy() }

    private class CalibrationView(context: Context, val onPoint: (Float,Float)->Unit) : View(context) {
        private val paint = Paint(3)
        private var count = 0
        private var complete = false
        override fun onDraw(c: Canvas) {
            super.onDraw(c)
            paint.color = 0x66000000; c.drawColor(0x22000000)
            paint.color = 0xFFFFFFFF.toInt(); paint.textSize = 42f
            c.drawText(if (complete) "Калибровка завершена" else "Клетка ${count+1} из 16", 30f, 70f, paint)
            paint.textSize = 28f; c.drawText("Нажимай центры: слева направо, сверху вниз",30f,112f,paint)
            paint.color = 0xFFFFD54F.toInt(); paint.strokeWidth = 3f
            // Visual feedback is a numbered marker at each received touch.
        }
        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.action == MotionEvent.ACTION_UP && !complete && count < 16) { count++; onPoint(e.rawX,e.rawY); invalidate() }
            return true
        }
        fun showComplete() { complete = true; invalidate() }
    }
}
