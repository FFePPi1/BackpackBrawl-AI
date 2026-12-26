package ru.backpackbrawl.ai

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private val projectionRequest = 4102
    private lateinit var status: TextView
    private val prefs by lazy { getSharedPreferences("brawl_ai", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(28, 36, 28, 24)
        }
        status = TextView(this).apply { textSize = 16f; text = "Backpack Brawl AI • прототип 0.1.0"; setPadding(0,0,0,24) }
        root.addView(status)
        addButton(root, "1. Разрешение специальных возможностей") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        addButton(root, "2. Разрешение захвата экрана") {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            startActivityForResult(manager.createScreenCaptureIntent(), projectionRequest)
        }
        addButton(root, "3. Калибровка 16 клеток") {
            val service = GameAccessibilityService.instance
            if (service == null) toast("Сначала включи службу специальных возможностей")
            else service.beginCalibration()
        }
        addButton(root, "Проверить калибровку") {
            val count = prefs.getInt("calibration_count", 0)
            status.text = "Сохранено точек: $count / 16"
        }
        addButton(root, "Очистить калибровку") {
            prefs.edit().remove("grid_points").putInt("calibration_count", 0).apply()
            status.text = "Калибровка очищена"
        }
        addButton(root, "Остановить захват") {
            stopService(Intent(this, ScreenCaptureService::class.java))
            status.text = "Захват остановлен"
        }
        addButton(root, "Открыть настройки наложения") {
            if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } else toast("Разрешение наложения уже выдано")
        }
        addButton(root, "Диагностика поля 4×4") {
            val board = BoardRecognizer.latestBoard
            if (board.size != 16) {
                status.text = "Поле пока не распознано. Проверь захват экрана и калибровку."
            } else {
                val symbols = board.map { cell -> when (cell.kind) {
                    CellKind.EMPTY -> "·"
                    CellKind.OCCUPIED -> "К"
                    CellKind.UNKNOWN -> "?"
                } }
                val rows = (0..3).joinToString("\\n") { r ->
                    symbols.subList(r * 4, r * 4 + 4).joinToString(" ")
                }
                status.text = rows + "\\nПусто: ${board.count { it.kind == CellKind.EMPTY }} • Крысы: ${board.count { it.kind == CellKind.OCCUPIED }} • Неясно: ${board.count { it.kind == CellKind.UNKNOWN }}"
            }
        }
        addButton(root, "Статус ИИ") {
            status.text = "Точки: ${prefs.getInt("calibration_count",0)}/16 • Опыт: ${prefs.getInt("games_seen",0)} партий"
        }
        setContentView(root)
    }

    private fun addButton(root: LinearLayout, title: String, action: () -> Unit) {
        val b = Button(this).apply { text = title; isAllCaps = false; setOnClickListener { action() } }
        root.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    @Deprecated("Deprecated in Android API, retained for broad device compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == projectionRequest && resultCode == RESULT_OK && data != null) {
            val i = Intent(this, ScreenCaptureService::class.java).apply {
                putExtra("result_code", resultCode); putExtra("projection_data", data)
            }
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
            status.text = "Захват экрана запущен"
        }
    }
}
