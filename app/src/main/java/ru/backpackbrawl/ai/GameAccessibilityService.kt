package ru.backpackbrawl.ai

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.text.InputType
import android.widget.LinearLayout
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import android.view.accessibility.AccessibilityEvent
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.content.Intent

class GameAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile var instance: GameAccessibilityService? = null
        @Volatile var foregroundPackageName: String? = null
    }
    private var overlay: CalibrationView? = null
    private var controlPanel: View? = null
    private var trainingPanel: View? = null
    private var wm: WindowManager? = null
    private val points = mutableListOf<Pair<Float,Float>>()
    @Volatile private var forwardingCalibrationTap = false

    override fun onServiceConnected() { instance = this; wm = getSystemService(WINDOW_SERVICE) as WindowManager }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val packageName = event?.packageName?.toString()
        if (!packageName.isNullOrBlank()) foregroundPackageName = packageName
    }

    /** Resolve the active app from the live accessibility window, not only cached events. */
    fun currentForegroundPackage(): String? {
        val activePackage = try {
            rootInActiveWindow?.packageName?.toString()
        } catch (_: Exception) {
            null
        }
        if (!activePackage.isNullOrBlank()) {
            foregroundPackageName = activePackage
            return activePackage
        }
        return foregroundPackageName
    }
    override fun onInterrupt() {}

    /** Opens the selected game first, then displays calibration over the game. */
    fun launchGameAndBeginCalibration(gamePackage: String): Boolean {
        val launchIntent = packageManager.getLaunchIntentForPackage(gamePackage) ?: return false
        removeOverlay()
        points.clear()
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return try {
            startActivity(launchIntent)
            Handler(Looper.getMainLooper()).postDelayed({
                if (instance === this) beginCalibration()
            }, 1400L)
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Open the game and show the compact controls without repeating calibration. */
    fun launchGameWithControlPanel(gamePackage: String): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(gamePackage) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return try {
            startActivity(intent)
            Handler(Looper.getMainLooper()).postDelayed({
                if (instance === this && currentForegroundPackage() == gamePackage) showControlPanel()
            }, 1600L)
            true
        } catch (_: Exception) { false }
    }

    /** Bring the selected game to the foreground without showing calibration again. */
    fun launchGameForAutoplay(gamePackage: String): Boolean {
        if (currentForegroundPackage() == gamePackage) return true
        val launchIntent = packageManager.getLaunchIntentForPackage(gamePackage) ?: return false
        launchIntent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        )
        return try {
            // Leave the bot task before launching the game. This avoids Android
            // keeping the caller activity in front of the newly launched game.
            performGlobalAction(GLOBAL_ACTION_HOME)
            Handler(Looper.getMainLooper()).postDelayed({
                try {
                    startActivity(launchIntent)
                } catch (_: Exception) {
                    getSharedPreferences("brawl_ai", Context.MODE_PRIVATE).edit()
                        .putString("autoplay_status", "Не удалось вывести игру на экран. Открой Backpack Brawl вручную и повтори запуск автоигры.")
                        .apply()
                }
            }, 350L)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun beginCalibration() {
        if (overlay != null) return
        points.clear()
        overlay = CalibrationView(this, { corners ->
            val centers = buildGridCenters(corners)
            if (centers == null) {
                overlay?.showError()
                Handler(Looper.getMainLooper()).postDelayed({
                    removeOverlay()
                    beginCalibration()
                }, 900L)
            } else {
                points.clear()
                points.addAll(centers)
                getSharedPreferences("brawl_ai", Context.MODE_PRIVATE).edit()
                    .putString("grid_points", centers.joinToString(";") { p -> p.first.toString() + "," + p.second.toString() })
                    .putInt("calibration_count", 16).apply()
                overlay?.showComplete()
                Handler(Looper.getMainLooper()).postDelayed({
                    removeOverlay()
                    showControlPanel()
                }, 900L)
            }
        })
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE
        val params = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START }
        wm?.addView(overlay, params)
    }

    /**
     * Corners order: top-left, top-right, bottom-right, bottom-left.
     * Bilinear interpolation creates the 16 tile centers in row-major order.
     */
    private fun buildGridCenters(corners: List<Pair<Float, Float>>): List<Pair<Float, Float>>? {
        if (corners.size != 4) return null
        fun point(u: Float, v: Float): Pair<Float, Float> {
            val tl = corners[0]; val tr = corners[1]
            val br = corners[2]; val bl = corners[3]
            val topX = tl.first * (1f - u) + tr.first * u
            val topY = tl.second * (1f - u) + tr.second * u
            val bottomX = bl.first * (1f - u) + br.first * u
            val bottomY = bl.second * (1f - u) + br.second * u
            return (topX * (1f - v) + bottomX * v) to
                (topY * (1f - v) + bottomY * v)
        }
        val widths = listOf(
            kotlin.math.hypot((corners[1].first - corners[0].first).toDouble(), (corners[1].second - corners[0].second).toDouble()),
            kotlin.math.hypot((corners[2].first - corners[3].first).toDouble(), (corners[2].second - corners[3].second).toDouble())
        )
        val heights = listOf(
            kotlin.math.hypot((corners[3].first - corners[0].first).toDouble(), (corners[3].second - corners[0].second).toDouble()),
            kotlin.math.hypot((corners[2].first - corners[1].first).toDouble(), (corners[2].second - corners[1].second).toDouble())
        )
        if (minOf(widths.minOrNull() ?: 0.0, heights.minOrNull() ?: 0.0) < 120.0) return null
        return (0 until 16).map { index ->
            point((index % 4 + 0.5f) / 4f, (index / 4 + 0.5f) / 4f)
        }
    }

    private fun removeOverlay() { try { overlay?.let { wm?.removeView(it) } } catch (_: Exception) {}; overlay = null }

    fun showControlPanel() {
        if (controlPanel != null || wm == null) return
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), dp(3), dp(5), dp(3))
            setBackgroundColor(0xDD20252B.toInt())
        }
        val handle = TextView(this).apply {
            text = "≡ AI"; textSize = 13f; setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(7), dp(8), dp(9), dp(8))
        }
        fun button(label: String, action: () -> Unit) = Button(this).apply {
            text = label; textSize = 11f; isAllCaps = false
            minWidth = dp(42); minimumWidth = dp(42)
            setPadding(dp(3), 0, dp(3), 0)
            setOnClickListener { action() }
        }
        val start = button("▶") {
            val capture = ScreenCaptureService.instance
            if (capture == null) {
                Toast.makeText(this, "Сначала запусти захват экрана", Toast.LENGTH_SHORT).show()
            } else {
                capture.startAutoplay()
                Handler(Looper.getMainLooper()).postDelayed({
                    val status = getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)
                        .getString("autoplay_status", "Статус автоигры пока не получен")
                    Toast.makeText(this, status, Toast.LENGTH_LONG).show()
                }, 900L)
            }
        }
        start.contentDescription = "Запустить автоигру"
        val stop = button("■") { ScreenCaptureService.instance?.stopAutoplay() }
        stop.contentDescription = "Остановить автоигру"
        val learn = button("Память") { if (trainingPanel != null) { AiDiagnosticLog.add("ПАМЯТЬ: закрыта кнопкой"); removeTrainingPrompt() } else { showTrainingMemory() } }
        val uploadLog = button("Лог↑") {
            try {
                val intent = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra("upload_diagnostic_log", true)
                }
                startActivity(intent)
            } catch (e: Exception) {
                AiDiagnosticLog.add("ОШИБКА открытия загрузчика лога: ${e.javaClass.simpleName}: ${e.message}")
                Toast.makeText(this, "Не удалось открыть окно отправки лога", Toast.LENGTH_LONG).show()
            }
        }
        uploadLog.contentDescription = "Отправить диагностический журнал в GitHub"
        learn.contentDescription = "Просмотр и удаление памяти обучения"
        val info = button("4×4") {
            val cells = BoardRecognizer.latestBoard
            val summary = if (cells.size != 16) "Поле ещё не распознано" else
                "Пусто: ${cells.count { it.kind == CellKind.EMPTY }} • Крысы: ${cells.count { it.kind == CellKind.OCCUPIED }} • Неясно: ${cells.count { it.kind == CellKind.UNKNOWN }} • Уровни: ${cells.count { it.level != null }}"
            Toast.makeText(this, summary, Toast.LENGTH_LONG).show()
        }
        info.contentDescription = "Диагностика поля"
        val hide = button("—") {
            removeControlPanel()
            val mini = LinearLayout(this).apply {
                setPadding(dp(5), dp(3), dp(5), dp(3))
                setBackgroundColor(0xDD20252B.toInt())
            }
            val expand = button("AI ▸") { removeControlPanel(); showControlPanel() }
            mini.addView(expand)
            addControlPanelView(mini, dp(6), dp(42))
        }
        hide.contentDescription = "Свернуть панель"
        panel.addView(handle); panel.addView(start); panel.addView(stop); panel.addView(info); panel.addView(learn); panel.addView(uploadLog); panel.addView(hide)
        handle.setOnTouchListener(object : View.OnTouchListener {
            var sx = 0; var sy = 0; var tx = 0f; var ty = 0f
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                val lp = panel.layoutParams as? WindowManager.LayoutParams ?: return false
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> { sx = lp.x; sy = lp.y; tx = e.rawX; ty = e.rawY; return true }
                    MotionEvent.ACTION_MOVE -> {
                        lp.x = sx + (e.rawX - tx).toInt()
                        lp.y = sy + (e.rawY - ty).toInt()
                        try { wm?.updateViewLayout(panel, lp) } catch (_: Exception) { }
                        return true
                    }
                    MotionEvent.ACTION_UP -> return true
                }
                return false
            }
        })
        addControlPanelView(panel, dp(6), dp(42))
    }

    /** Ask for one uncertain cell using a compact horizontal rat-level picker. */
    fun showTrainingPrompt(): Boolean {
        val manager = wm ?: return false
        trainingPanel?.let { existing ->
            if (existing.isAttachedToWindow) return true
            trainingPanel = null
        }
        val cells = BoardRecognizer.latestBoard
        if (cells.size != 16) return false
        // Ask about a detected rat before an ambiguous/possibly empty tile.
        // Previously UNKNOWN cells (often empty slots during animation) always won
        // because their confidence is zero, so the user kept labelling the wrong cell.
        val target = cells
            .filter { it.kind == CellKind.OCCUPIED && (it.level == null || it.confidence < 0.25f) }
            .minByOrNull { it.confidence }
            ?: cells.filter { it.kind == CellKind.UNKNOWN }
                .minByOrNull { it.confidence }
            ?: cells.filter { it.kind == CellKind.OCCUPIED }
                .minByOrNull { it.confidence }
        if (target == null || target.features.size != 40) return false
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val targetFeatures = target.features.toList()
        AiDiagnosticLog.add("ОБУЧЕНИЕ запрос: cell=${target.index + 1}; kind=${target.kind}; level=${target.level}; confidence=${target.confidence}; frame=${BoardRecognizer.latestFrameId}")
        fun save(label: Int, explicitlyConfirmedEmpty: Boolean = false) {
            // Empty labels require a separate confirmation so a mis-tap cannot
            // poison rat templates. This is available because the detector can
            // incorrectly call a genuinely empty slot OCCUPIED.
            if (target.kind == CellKind.OCCUPIED && label == 0 && !explicitlyConfirmedEmpty) {
                AiDiagnosticLog.add("ОБУЧЕНИЕ отклонено: cell=${target.index + 1}; пустая метка без отдельного подтверждения")
                Toast.makeText(this, "Для пустой клетки нажми отдельную кнопку и подтверди выбор", Toast.LENGTH_LONG).show()
                return
            }
            val ok = BoardRecognizer.saveUserVisualTemplate(this, targetFeatures, label, target.index, target.silhouetteMask.toList())
            if (!ok) {
                Toast.makeText(this, "Образец не сохранён: в клетке недостаточно данных. Панель оставлена открытой.", Toast.LENGTH_LONG).show()
                return
            }
            AiDiagnosticLog.add("ОБУЧЕНИЕ подтверждено: cell=${target.index + 1}; kind=${target.kind}; label=$label; explicitEmpty=$explicitlyConfirmedEmpty")
            removeTrainingPrompt()
            Toast.makeText(this, if (label == 0) "Пустая клетка сохранена. Продолжаю автоигру." else "Уровень сохранён. Применяю образец ко всем похожим крысам и продолжаю автоигру.", Toast.LENGTH_LONG).show()
            Handler(Looper.getMainLooper()).postDelayed({ ScreenCaptureService.instance?.resumeAfterTraining() }, 250L)
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(5), dp(8), dp(5))
            setBackgroundColor(0xF0222932.toInt())
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val title = TextView(this).apply {
            text = "Уточни крысу • клетка ${target.index + 1}  (ряд ${target.index / 4 + 1}, столбец ${target.index % 4 + 1})"
            textSize = 12f; setTextColor(0xFFFFFFFF.toInt())
        }
        header.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(Button(this).apply {
            text = "×"; isAllCaps = false; minWidth = dp(34)
            minHeight = dp(30); minimumHeight = dp(30)
            setOnClickListener { dismissTrainingPrompt() }
        })
        box.addView(header)
        box.addView(TextView(this).apply {
            text = "Выбери точную стадию 0–16. Листай по горизонтали; игровое поле остаётся открытым.\\nРяд — горизонталь сверху вниз; столбец — вертикаль слева направо."
            textSize = 10f; setTextColor(0xFFE0E0E0.toInt())
        })

        // Exact full progression screenshot supplied by the user and stored in app assets.
        // Each of the 17 sprites is cropped from its own position in the guide panel: 4+4+4+4+1.
        val guide = try {
            assets.open("rat_guide_full.jpg").use { stream ->
                BitmapFactory.decodeStream(stream, null, BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inScaled = false
                })
            }
        } catch (_: Exception) { null }
        val additions = try {
            assets.open("rat_guide_additions.jpg").use { stream ->
                BitmapFactory.decodeStream(stream, null, BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inScaled = false
                })
            }
        } catch (_: Exception) { null }
        val levelsStrip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val horizontal = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = true
            isFillViewport = false
            addView(levelsStrip, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val ratNames = listOf(
            "коричневая", "чёрная", "серая", "фиолетовая",
            "зелёная", "панцирная", "оранжевая", "красная",
            "золотая", "бронированная", "электрическая", "силуэт 11",
            "силуэт 12", "силуэт 13", "силуэт 14", "силуэт 15", "силуэт 16"
        )
        // Normalized crop centers for the exact 1080×2436 source screenshot.
        // The tall silhouettes in levels 14–15 sit higher than the small rats on row 4.
        val spriteCenters = arrayOf(
            0.237f to 0.238f, 0.373f to 0.238f, 0.516f to 0.238f, 0.663f to 0.238f,
            0.237f to 0.288f, 0.373f to 0.288f, 0.516f to 0.288f, 0.663f to 0.288f,
            0.237f to 0.339f, 0.373f to 0.339f, 0.516f to 0.339f, 0.663f to 0.339f,
            0.237f to 0.390f, 0.373f to 0.390f, 0.516f to 0.374f, 0.663f to 0.376f,
            0.237f to 0.435f
        )
        for (level in 0..16) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(3), dp(2), dp(3), dp(2))
                setBackgroundColor(if (level == 0) 0xFF394653.toInt() else 0xFF303943.toInt())
            }
            val image = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = "Крыса уровня $level"
            }
            if (level in 9..10 && additions != null) {
                val cellWidth = additions.width / 2
                val left = if (level == 9) 0 else cellWidth
                try {
                    image.setImageBitmap(Bitmap.createBitmap(additions, left, 0, cellWidth, additions.height))
                } catch (_: Exception) { image.setImageDrawable(null) }
            } else if (guide != null) {
                val (fx, fy) = spriteCenters[level]
                val cx = (guide.width * fx).toInt()
                val cy = (guide.height * fy).toInt()
                val cropW = (guide.width * 0.098f).toInt().coerceAtLeast(1)
                val cropHeightFraction = if (level in 14..16) 0.05f else 0.035f
                val cropH = (guide.height * cropHeightFraction).toInt().coerceAtLeast(1)
                val left = (cx - cropW / 2).coerceIn(0, guide.width - cropW)
                val top = (cy - cropH / 2).coerceIn(0, guide.height - cropH)
                try { image.setImageBitmap(Bitmap.createBitmap(guide, left, top, cropW, cropH)) }
                catch (_: Exception) { image.setImageDrawable(null) }
            } else {
                image.contentDescription = "Изображение крысы уровня $level не загрузилось"
                image.setBackgroundColor(0xFF5A6068.toInt())
            }
            card.addView(image, LinearLayout.LayoutParams(dp(52), dp(30)))
            card.addView(TextView(this).apply {
                text = "$level • ${ratNames[level]}"
                textSize = 8f; setTextColor(0xFFFFFFFF.toInt()); gravity = Gravity.CENTER
            })
            card.setOnClickListener { save(level + 1) }
            levelsStrip.addView(card, LinearLayout.LayoutParams(dp(60), dp(54)).apply { marginEnd = dp(3) })
        }
        guide?.recycle()
        additions?.recycle()
        box.addView(horizontal, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(58)))
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        // This picker only handles occupied cells; an empty-cell action
        // does not belong in the rat-training prompt.
        val customButton = Button(this).apply {
            text = "Другой уровень 0–999"; isAllCaps = false
            minHeight = dp(30); minimumHeight = dp(30); minWidth = dp(0)
            setPadding(dp(8), 0, dp(8), 0)
        }
        actions.addView(customButton)
        actions.addView(Button(this).apply {
            text = "Это пустая клетка"; isAllCaps = false
            minHeight = dp(30); minimumHeight = dp(30); minWidth = dp(0)
            setPadding(dp(6), 0, dp(6), 0)
            setOnClickListener {
                AiDiagnosticLog.add("ОБУЧЕНИЕ: пользователь подтвердил пустую клетку одним нажатием; cell=${target.index + 1}")
                save(0, explicitlyConfirmedEmpty = true)
            }
        })
        box.addView(actions)
        val customRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; visibility = View.GONE }
        val levelInput = EditText(this).apply {
            hint = "0–999"; inputType = InputType.TYPE_CLASS_NUMBER; setSingleLine(true); textSize = 14f
        }
        customRow.addView(levelInput, LinearLayout.LayoutParams(0, dp(48), 1f))
        customRow.addView(Button(this).apply {
            text = "Сохранить"; isAllCaps = false
            setOnClickListener {
                val level = levelInput.text.toString().toIntOrNull()
                if (level == null || level !in 0..999) levelInput.error = "Введи число 0–999"
                else save(level + 1)
            }
        })
        box.addView(customRow)
        customButton.setOnClickListener {
            customRow.visibility = if (customRow.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        box.addView(Button(this).apply {
            text = "Остановить автоигру"; isAllCaps = false
            minHeight = dp(30); minimumHeight = dp(30)
            setOnClickListener { dismissTrainingPrompt() }
        })

        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE
        val lp = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
            type, WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(2)
        }
        return try {
            manager.addView(box, lp)
            trainingPanel = box
            true
        } catch (_: Exception) {
            trainingPanel = null
            false
        }
    }

    /** Browse saved examples and remove an individual incorrect sample. */
    fun showTrainingMemory() {
        if (trainingPanel != null || wm == null) return
        AiDiagnosticLog.add("ПАМЯТЬ ОБУЧЕНИЯ: открыта")
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(0xF0222932.toInt())
        }
        fun closeMemory() {
            AiDiagnosticLog.add("ПАМЯТЬ ОБУЧЕНИЯ: закрыта")
            removeTrainingPrompt()
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "Память обучения ИИ"
            textSize = 16f
            setTextColor(0xFFFFFFFF.toInt())
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
        }
        val close = Button(this).apply {
            text = "✕"
            contentDescription = "Закрыть память обучения"
            isAllCaps = false
            minWidth = dp(52)
            minHeight = dp(44)
            setOnClickListener { closeMemory() }
        }
        header.addView(title)
        header.addView(close)
        box.addView(header)
        box.addView(TextView(this).apply {
            text = "Список прокручивается. Удаление каждого образца и каждого типа требует отдельного подтверждения."
            textSize = 12f
            setTextColor(0xFFE0E0E0.toInt())
        })
        box.addView(Button(this).apply {
            text = "Сбросить всё обучение"
            isAllCaps = false
            setOnClickListener {
                android.app.AlertDialog.Builder(this@GameAccessibilityService)
                    .setTitle("Сбросить обучение крыс?")
                    .setMessage("Удалятся сохранённые образцы внешнего вида и уровни. Калибровка 4×4 и настройки останутся.")
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Сбросить") { _, _ ->
                        BoardRecognizer.resetRatLearning(this@GameAccessibilityService)
                        AiDiagnosticLog.add("ПАМЯТЬ ОБУЧЕНИЯ: подтверждён полный сброс")
                        closeMemory()
                        Toast.makeText(this@GameAccessibilityService, "Старая память обучения очищена", Toast.LENGTH_LONG).show()
                    }
                    .show()
            }
        })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp((resources.displayMetrics.heightPixels / d * 0.48f).toInt().coerceAtLeast(180))
            )
            addView(list)
        }
        val counts = BoardRecognizer.userTemplateCounts(this)
        fun className(label: Int) = if (label == 0) "Пустая клетка" else "Крыса — уровень " + (label - 1)
        if (counts.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "Сохранённых пользовательских образцов пока нет."
                setTextColor(0xFFFFFFFF.toInt())
                setPadding(0, dp(12), 0, dp(12))
            })
        } else {
            for ((label, count) in counts.toSortedMap()) {
                list.addView(TextView(this).apply {
                    text = className(label) + " — образцов: " + count
                    textSize = 13f
                    setTextColor(0xFFFFFFFF.toInt())
                    setPadding(0, dp(8), 0, dp(4))
                })
                for (sampleIndex in 0 until count) {
                    list.addView(Button(this).apply {
                        text = "Удалить образец №" + (sampleIndex + 1)
                        isAllCaps = false
                        setOnClickListener {
                            android.app.AlertDialog.Builder(this@GameAccessibilityService)
                                .setTitle("Удалить образец?")
                                .setMessage(className(label) + ", образец №" + (sampleIndex + 1) + ". Остальные образцы останутся.")
                                .setNegativeButton("Отмена", null)
                                .setPositiveButton("Удалить") { dialog, _ ->
                                    // Do not tear down and recreate an accessibility overlay
                                    // while its confirmation dialog is still being dismissed.
                                    try {
                                        val deleted = BoardRecognizer.deleteUserTemplate(
                                            this@GameAccessibilityService, label, sampleIndex
                                        )
                                        AiDiagnosticLog.add(
                                            "ПАМЯТЬ ОБУЧЕНИЯ: удаление образца label=" + label +
                                                " index=" + (sampleIndex + 1) + " result=" + deleted
                                        )
                                        dialog.dismiss()
                                        Handler(Looper.getMainLooper()).postDelayed({
                                            try {
                                                removeTrainingPrompt()
                                                showTrainingMemory()
                                            } catch (error: Exception) {
                                                AiDiagnosticLog.add(
                                                    "ОШИБКА обновления памяти после удаления: " +
                                                        error.javaClass.simpleName + ": " + error.message
                                                )
                                            }
                                        }, 250L)
                                    } catch (error: Exception) {
                                        AiDiagnosticLog.add(
                                            "ОШИБКА удаления образца label=" + label + " index=" +
                                                (sampleIndex + 1) + ": " + error.javaClass.simpleName +
                                                ": " + error.message
                                        )
                                        Toast.makeText(
                                            this@GameAccessibilityService,
                                            "Не удалось удалить образец. Подробности записаны в лог.",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                }
                                .show()
                        }
                    })
                }
                list.addView(Button(this).apply {
                    text = "Удалить все образцы этого типа"
                    isAllCaps = false
                    setOnClickListener {
                        android.app.AlertDialog.Builder(this@GameAccessibilityService)
                            .setTitle("Удалить все образцы?")
                            .setMessage("Будут удалены все образцы: " + className(label) + ".")
                            .setNegativeButton("Отмена", null)
                            .setPositiveButton("Удалить") { dialog, _ ->
                                try {
                                    val deleted = BoardRecognizer.deleteUserTemplates(
                                        this@GameAccessibilityService, label
                                    )
                                    AiDiagnosticLog.add(
                                        "ПАМЯТЬ ОБУЧЕНИЯ: удаление класса label=" + label +
                                            " result=" + deleted
                                    )
                                    dialog.dismiss()
                                    Handler(Looper.getMainLooper()).postDelayed({
                                        try {
                                            removeTrainingPrompt()
                                            showTrainingMemory()
                                        } catch (error: Exception) {
                                            AiDiagnosticLog.add(
                                                "ОШИБКА обновления памяти после удаления класса: " +
                                                    error.javaClass.simpleName + ": " + error.message
                                            )
                                        }
                                    }, 250L)
                                } catch (error: Exception) {
                                    AiDiagnosticLog.add(
                                        "ОШИБКА удаления класса label=" + label + ": " +
                                            error.javaClass.simpleName + ": " + error.message
                                    )
                                    Toast.makeText(
                                        this@GameAccessibilityService,
                                        "Не удалось удалить образцы. Подробности записаны в лог.",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                            .show()
                    }
                })
            }
        }
        box.addView(scroll)
        box.addView(Button(this).apply {
            text = "Закрыть"
            isAllCaps = false
            minHeight = dp(44)
            setOnClickListener { closeMemory() }
        })
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE
        val lp = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(70)
        }
        try {
            wm?.addView(box, lp)
            trainingPanel = box
        } catch (error: Exception) {
            trainingPanel = null
            AiDiagnosticLog.add("ОШИБКА открытия памяти обучения: " + error.javaClass.simpleName + ": " + error.message)
            Toast.makeText(this, "Не удалось открыть память обучения", Toast.LENGTH_LONG).show()
        }
    }

    private fun dismissTrainingPrompt() {
        removeTrainingPrompt()
        ScreenCaptureService.instance?.stopAutoplay("Обучение закрыто пользователем. Автоигра остановлена.")
    }

    private fun removeTrainingPrompt() {
        try { trainingPanel?.let { wm?.removeView(it) } } catch (_: Exception) { }
        trainingPanel = null
    }

    private fun addControlPanelView(view: View, x: Int, y: Int) {
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; this.x = x; this.y = y }
        try { wm?.addView(view, lp); controlPanel = view } catch (_: Exception) { controlPanel = null }
    }

    fun removeControlPanel() {
        try { controlPanel?.let { wm?.removeView(it) } } catch (_: Exception) { }
        controlPanel = null
    }

    private fun tap(x: Float, y: Float) {
        val p = Path().apply { moveTo(x, y) }
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 70)).build()
        forwardingCalibrationTap = true
        val accepted = dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                forwardingCalibrationTap = false
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                forwardingCalibrationTap = false
            }
        }, Handler(Looper.getMainLooper()))
        if (!accepted) forwardingCalibrationTap = false
    }

    fun swipe(
        direction: String,
        duration: Long = 320L,
        onResult: ((Boolean) -> Unit)? = null
    ): Boolean {
        val raw = getSharedPreferences("brawl_ai", Context.MODE_PRIVATE).getString("grid_points", null) ?: return false
        val pts = raw.split(";").mapNotNull { s -> s.split(",").takeIf { it.size == 2 }?.let { it[0].toFloatOrNull()?.let { x -> it[1].toFloatOrNull()?.let { y -> x to y } } } }
        if (pts.size != 16 || direction !in setOf("LEFT", "RIGHT", "UP", "DOWN")) return false

        // Follow the calibrated grid axes instead of assuming the board is perfectly
        // horizontal/vertical. Average the two middle rows/columns to stay on the board.
        fun midpoint(a: Pair<Float, Float>, b: Pair<Float, Float>) =
            (a.first + b.first) / 2f to (a.second + b.second) / 2f
        val (sx, sy, ex, ey) = when (direction) {
            "LEFT" -> {
                val start = midpoint(pts[7], pts[11])
                val end = midpoint(pts[4], pts[8])
                floatArrayOf(start.first, start.second, end.first, end.second)
            }
            "RIGHT" -> {
                val start = midpoint(pts[4], pts[8])
                val end = midpoint(pts[7], pts[11])
                floatArrayOf(start.first, start.second, end.first, end.second)
            }
            "UP" -> {
                val start = midpoint(pts[13], pts[14])
                val end = midpoint(pts[1], pts[2])
                floatArrayOf(start.first, start.second, end.first, end.second)
            }
            else -> {
                val start = midpoint(pts[1], pts[2])
                val end = midpoint(pts[13], pts[14])
                floatArrayOf(start.first, start.second, end.first, end.second)
            }
        }
        val path = Path().apply { moveTo(sx, sy); lineTo(ex, ey) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
            .build()
        AiDiagnosticLog.add(
            "СВАЙП: $direction start=(${sx.toInt()},${sy.toInt()}) end=(${ex.toInt()},${ey.toInt()}) duration=${duration}ms"
        )
        return dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                AiDiagnosticLog.add("СВАЙП Android: $direction завершён")
                onResult?.invoke(true)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                AiDiagnosticLog.add("СВАЙП Android: $direction отменён")
                onResult?.invoke(false)
            }
        }, Handler(Looper.getMainLooper()))
    }

    override fun onDestroy() {
        removeOverlay()
        removeControlPanel()
        removeTrainingPrompt()
        instance = null
        foregroundPackageName = null
        super.onDestroy()
    }

    private class CalibrationView(
        context: Context,
        val onCornersSelected: (List<Pair<Float, Float>>) -> Unit
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val localCorners = mutableListOf<Pair<Float, Float>>()
        private val rawCorners = mutableListOf<Pair<Float, Float>>()
        private var complete = false
        private var error = false

        private fun gridPoint(u: Float, v: Float): Pair<Float, Float> {
            val tl = localCorners[0]; val tr = localCorners[1]
            val br = localCorners[2]; val bl = localCorners[3]
            val tx = tl.first * (1f - u) + tr.first * u
            val ty = tl.second * (1f - u) + tr.second * u
            val bx = bl.first * (1f - u) + br.first * u
            val by = bl.second * (1f - u) + br.second * u
            return (tx * (1f - v) + bx * v) to (ty * (1f - v) + by * v)
        }

        override fun onDraw(c: Canvas) {
            super.onDraw(c)
            c.drawColor(0x22000000)
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            paint.textSize = 38f
            val heading = when {
                complete -> "Сетка 4×4 готова"
                error -> "Не удалось определить квадрат"
                else -> "Отметь 4 угла игрового поля"
            }
            c.drawText(heading, 28f, 62f, paint)
            paint.textSize = 25f
            c.drawText("1 верхний левый → 2 верхний правый", 28f, 100f, paint)
            c.drawText("3 нижний правый → 4 нижний левый", 28f, 134f, paint)
            if (localCorners.isNotEmpty()) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 4f
                paint.color = 0xFFFFD54F.toInt()
                if (localCorners.size >= 2) {
                    for (i in 0 until localCorners.size - 1) {
                        c.drawLine(localCorners[i].first, localCorners[i].second,
                            localCorners[i + 1].first, localCorners[i + 1].second, paint)
                    }
                }
                if (localCorners.size == 4) {
                    c.drawLine(localCorners[3].first, localCorners[3].second, localCorners[0].first, localCorners[0].second, paint)
                    for (step in 0..4) {
                        val t = step / 4f
                        val a = gridPoint(t, 0f); val b = gridPoint(t, 1f)
                        c.drawLine(a.first, a.second, b.first, b.second, paint)
                        val d = gridPoint(0f, t); val e = gridPoint(1f, t)
                        c.drawLine(d.first, d.second, e.first, e.second, paint)
                    }
                    paint.style = Paint.Style.FILL
                    paint.color = 0xAA00E676.toInt()
                    for (row in 0..3) for (col in 0..3) {
                        val p = gridPoint((col + 0.5f) / 4f, (row + 0.5f) / 4f)
                        c.drawCircle(p.first, p.second, 5f, paint)
                    }
                }
                paint.style = Paint.Style.FILL
                paint.color = 0xFFFFD54F.toInt()
                localCorners.forEachIndexed { index, p ->
                    c.drawCircle(p.first, p.second, 13f, paint)
                    paint.color = Color.BLACK
                    paint.textSize = 24f
                    c.drawText((index + 1).toString(), p.first + 17f, p.second - 12f, paint)
                    paint.color = 0xFFFFD54F.toInt()
                }
            }
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.action == MotionEvent.ACTION_UP && !complete && !error && rawCorners.size < 4) {
                localCorners.add(e.x to e.y)
                rawCorners.add(e.rawX to e.rawY)
                invalidate()
                if (rawCorners.size == 4) onCornersSelected(rawCorners.toList())
            }
            return true
        }

        fun showComplete() { complete = true; invalidate() }
        fun showError() { error = true; invalidate() }
    }
}
