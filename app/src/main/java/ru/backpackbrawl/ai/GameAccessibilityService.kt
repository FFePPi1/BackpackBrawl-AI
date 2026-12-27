package ru.backpackbrawl.ai

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.graphics.Canvas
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
        overlay = CalibrationView(this, { x, y ->
            points.add(x to y)
            tap(x, y)
            getSharedPreferences("brawl_ai", Context.MODE_PRIVATE).edit()
                .putString("grid_points", points.joinToString(";") { "${it.first},${it.second}" })
                .putInt("calibration_count", points.size).apply()
            if (points.size >= 16) {
                if (isValidGridCalibration(points)) {
                    overlay?.showComplete()
                    Handler(Looper.getMainLooper()).postDelayed({
                        removeOverlay()
                        showControlPanel()
                    }, 1100L)
                } else {
                    points.clear()
                    getSharedPreferences("brawl_ai", Context.MODE_PRIVATE).edit()
                        .remove("grid_points").putInt("calibration_count", 0).apply()
                    overlay?.showError()
                }
            } else overlay?.invalidate()
        }, { forwardingCalibrationTap })
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE
        val params = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START }
        wm?.addView(overlay, params)
    }

    private fun isValidGridCalibration(values: List<Pair<Float, Float>>): Boolean {
        if (values.size != 16) return false
        val rows = (0..3).map { row -> values.subList(row * 4, row * 4 + 4) }
        if (rows.any { row -> (0..2).any { row[it].first >= row[it + 1].first } }) return false
        val rowY = rows.map { row -> row.map { it.second }.average().toFloat() }
        if ((0..2).any { rowY[it] >= rowY[it + 1] }) return false
        val colX = (0..3).map { col -> rows.map { it[col].first }.average().toFloat() }
        if ((0..2).any { colX[it] >= colX[it + 1] }) return false
        val stepX = ((colX[1] - colX[0]) + (colX[2] - colX[1]) + (colX[3] - colX[2])) / 3f
        val stepY = ((rowY[1] - rowY[0]) + (rowY[2] - rowY[1]) + (rowY[3] - rowY[2])) / 3f
        if (stepX <= 0f || stepY <= 0f) return false
        for (row in 0..3) for (col in 0..3) {
            if (kotlin.math.abs(rows[row][col].first - colX[col]) > stepX * 0.45f) return false
            if (kotlin.math.abs(rows[row][col].second - rowY[row]) > stepY * 0.45f) return false
        }
        return true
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
        val learn = button("Память") { showTrainingMemory() }
        val uploadLog = button("Лог↑") { GitHubLogUploader.uploadOrConfigure(this, AiDiagnosticLog.snapshot()) }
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
            val ok = BoardRecognizer.saveUserVisualTemplate(this, targetFeatures, label, target.index)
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
        val levelsStrip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val horizontal = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = true
            isFillViewport = false
            addView(levelsStrip, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val ratNames = listOf(
            "коричневая", "чёрная", "серая", "фиолетовая",
            "зелёная", "панцирная", "оранжевая", "красная",
            "золотая", "силуэт 9", "силуэт 10", "силуэт 11",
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
            if (guide != null) {
                val (fx, fy) = spriteCenters[level]
                val cx = (guide.width * fx).toInt()
                val cy = (guide.height * fy).toInt()
                // The original guide has 17 ordered sprites: 4 + 4 + 4 + 4 + 1.
                // Levels 9–16 are already black silhouettes in that exact source image.
                val cropW = (guide.width * 0.098f).toInt().coerceAtLeast(1)
                val cropHeightFraction = if (level in 14..16) 0.05f else 0.035f
                val cropH = (guide.height * cropHeightFraction).toInt().coerceAtLeast(1)
                val left = (cx - cropW / 2).coerceIn(0, guide.width - cropW)
                val top = (cy - cropH / 2).coerceIn(0, guide.height - cropH)
                try {
                    image.setImageBitmap(Bitmap.createBitmap(guide, left, top, cropW, cropH))
                } catch (_: Exception) {
                    image.setImageDrawable(null)
                }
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
        val emptyConfirmation = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setBackgroundColor(0xFF343E49.toInt())
            addView(TextView(this@GameAccessibilityService).apply {
                text = "Подтвердить: клетка ${target.index + 1} действительно пустая? Образец будет сохранён как пустота. Если там крыса — нажми «Отмена»."
                textSize = 11f
                setTextColor(0xFFFFFFFF.toInt())
            })
            val confirmActions = LinearLayout(this@GameAccessibilityService).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            confirmActions.addView(Button(this@GameAccessibilityService).apply {
                text = "Да, пусто"
                isAllCaps = false
                setOnClickListener { save(0, explicitlyConfirmedEmpty = true) }
            }, LinearLayout.LayoutParams(0, dp(40), 1f))
            confirmActions.addView(Button(this@GameAccessibilityService).apply {
                text = "Отмена"
                isAllCaps = false
                setOnClickListener { emptyConfirmation.visibility = View.GONE }
            }, LinearLayout.LayoutParams(0, dp(40), 1f))
            addView(confirmActions)
        }
        actions.addView(Button(this).apply {
            text = "Это пустая клетка"; isAllCaps = false
            minHeight = dp(30); minimumHeight = dp(30); minWidth = dp(0)
            setPadding(dp(6), 0, dp(6), 0)
            setOnClickListener {
                emptyConfirmation.visibility = View.VISIBLE
                AiDiagnosticLog.add("ОБУЧЕНИЕ: пользователь запросил подтверждение пустоты для cell=${target.index + 1}")
            }
        })
        box.addView(actions)
        box.addView(emptyConfirmation)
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
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(0xF0222932.toInt())
        }
        val title = TextView(this).apply {
            text = "Память обучения ИИ"
            textSize = 16f; setTextColor(0xFFFFFFFF.toInt())
        }
        val note = TextView(this).apply {
            text = "Ряд — горизонталь (сверху вниз 1–4). Столбец — вертикаль (слева направо 1–4). Здесь можно удалить ошибочно сохранённые образцы."
            textSize = 12f; setTextColor(0xFFE0E0E0.toInt())
        }
        box.addView(title); box.addView(note)
        box.addView(Button(this).apply {
            text = "Сбросить всё обучение"; isAllCaps = false
            setOnClickListener {
                android.app.AlertDialog.Builder(this@GameAccessibilityService)
                    .setTitle("Сбросить обучение крыс?")
                    .setMessage("Удалятся старые образцы внешнего вида и сохранённые уровни. Калибровка 4×4 останется.")
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Сбросить") { _, _ ->
                        BoardRecognizer.resetRatLearning(this@GameAccessibilityService)
                        removeTrainingPrompt()
                        Toast.makeText(this@GameAccessibilityService, "Старая память обучения очищена", Toast.LENGTH_LONG).show()
                    }
                    .show()
            }
        })
        val counts = BoardRecognizer.userTemplateCounts(this)
        fun className(label: Int) = if (label == 0) "Пустая клетка" else "Крыса — уровень ${label - 1}"
        if (counts.isEmpty()) {
            box.addView(TextView(this).apply {
                text = "Сохранённых пользовательских образцов пока нет."
                setTextColor(0xFFFFFFFF.toInt())
            })
        } else {
            for ((label, count) in counts.toSortedMap()) {
                box.addView(TextView(this).apply {
                    text = "${className(label)} — образцов: $count"
                    textSize = 13f; setTextColor(0xFFFFFFFF.toInt())
                })
                for (sampleIndex in 0 until count) {
                    box.addView(Button(this).apply {
                        text = "Удалить образец №${sampleIndex + 1}"
                        isAllCaps = false
                        setOnClickListener {
                            BoardRecognizer.deleteUserTemplate(this@GameAccessibilityService, label, sampleIndex)
                            removeTrainingPrompt()
                            showTrainingMemory()
                        }
                    })
                }
                box.addView(Button(this).apply {
                    text = "Удалить все образцы этого типа"; isAllCaps = false
                    setOnClickListener {
                        BoardRecognizer.deleteUserTemplates(this@GameAccessibilityService, label)
                        removeTrainingPrompt()
                        showTrainingMemory()
                    }
                })
            }
        }
        box.addView(Button(this).apply {
            text = "Закрыть"; isAllCaps = false
            setOnClickListener { removeTrainingPrompt() }
        })
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            type, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = dp(90) }
        try { wm?.addView(box, lp); trainingPanel = box } catch (_: Exception) {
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

    override fun onDestroy() {
        removeOverlay()
        removeControlPanel()
        removeTrainingPrompt()
        instance = null
        foregroundPackageName = null
        super.onDestroy()
    }

    private class CalibrationView(context: Context, val onPoint: (Float,Float)->Unit, val isForwardingSyntheticTap: () -> Boolean) : View(context) {
        private val paint = Paint(3)
        private var count = 0
        private var complete = false
        private var error = false
        private val markers = mutableListOf<Pair<Float, Float>>()
        override fun onDraw(c: Canvas) {
            super.onDraw(c)
            c.drawColor(0x22000000)
            paint.color = 0xFFFFFFFF.toInt()
            paint.textSize = 42f
            val heading = when {
                complete -> "Калибровка завершена"
                error -> "Ошибка сетки — повтори калибровку"
                else -> "Клетка ${count+1} из 16"
            }
            c.drawText(heading, 30f, 70f, paint)
            paint.textSize = 28f
            c.drawText("Нажимай центры поля: слева направо, сверху вниз",30f,112f,paint)
            if (!complete && !error) {
                paint.textSize = 23f
                c.drawText("Касания передаются в игру", 30f, 148f, paint)
            }
            paint.color = 0xFFFFD54F.toInt()
            paint.strokeWidth = 3f
            markers.forEachIndexed { index, point ->
                c.drawCircle(point.first, point.second, 18f, paint)
                paint.textSize = 24f
                c.drawText((index + 1).toString(), point.first + 22f, point.second + 8f, paint)
            }
        }
        override fun onTouchEvent(e: MotionEvent): Boolean {
            // dispatchGesture re-injects the forwarded tap; ignore it so one physical tap is counted once.
            if (isForwardingSyntheticTap()) return true
            if (e.action == MotionEvent.ACTION_UP && !complete && !error && count < 16) {
                count++
                markers.add(e.x to e.y)
                onPoint(e.rawX,e.rawY)
                invalidate()
            }
            return true
        }
        fun showComplete() { complete = true; invalidate() }
        fun showError() { error = true; invalidate() }
    }
}
