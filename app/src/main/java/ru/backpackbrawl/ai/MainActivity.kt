package ru.backpackbrawl.ai

import android.app.Activity
import android.Manifest
import android.content.pm.PackageManager
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.ScrollView
import android.widget.Toast

class MainActivity : Activity() {
    private val projectionRequest = 4102
    private val logExportRequest = 4104
    private lateinit var status: TextView
    private val prefs by lazy { getSharedPreferences("brawl_ai", Context.MODE_PRIVATE) }
    private data class LaunchableApp(val label: String, val packageName: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(28, 36, 28, 24)
        }
        status = TextView(this).apply { textSize = 16f; text = "Backpack Brawl AI • прототип 0.2.0"; setPadding(0,0,0,24) }
        root.addView(status)
        val gameApps = packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
            .filter { it.packageName != packageName && packageManager.getLaunchIntentForPackage(it.packageName) != null }
            .map { LaunchableApp(packageManager.getApplicationLabel(it).toString(), it.packageName) }
            .sortedBy { it.label.lowercase() }
        val gamePickerTitle = TextView(this).apply {
            text = "Игровое приложение — выбери Backpack Brawl"
            textSize = 15f
            setPadding(0, 8, 0, 4)
        }
        root.addView(gamePickerTitle)
        val gamePicker = Spinner(this)
        val pickerAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item,
            listOf("— выбери приложение —") + gameApps.map { "${it.label} (${it.packageName})" }).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        gamePicker.adapter = pickerAdapter
        val savedGamePackage = prefs.getString("game_package", null)
        val selectedIndex = gameApps.indexOfFirst { it.packageName == savedGamePackage }
            .takeIf { it >= 0 }
            ?.plus(1)
            ?: gameApps.indexOfFirst { it.label.contains("Backpack Brawl", ignoreCase = true) }
                .takeIf { it >= 0 }
                ?.plus(1)
            ?: 0
        gamePicker.setSelection(selectedIndex)
        // Do not erase the saved game when Android emits the spinner's initial
        // placeholder callback while the screen is being created.
        gamePicker.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                if (position > 0) {
                    gameApps.getOrNull(position - 1)?.let { prefs.edit().putString("game_package", it.packageName).apply() }
                }
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        if (savedGamePackage == null && selectedIndex > 0) {
            gameApps.getOrNull(selectedIndex - 1)?.let { prefs.edit().putString("game_package", it.packageName).apply() }
        }
        root.addView(gamePicker)
        addButton(root, "1. Разрешение специальных возможностей") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        addButton(root, "2. Захват экрана — выбери «Весь экран»") {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            startActivityForResult(manager.createScreenCaptureIntent(), projectionRequest)
        }
        addButton(root, "3. Открыть игру и разметить 16 клеток") {
            val gamePackage = prefs.getString("game_package", null)
            val service = GameAccessibilityService.instance
            if (gamePackage.isNullOrBlank()) {
                toast("Сначала выбери Backpack Brawl в списке игровых приложений")
            } else if (service == null) {
                toast("Сначала включи службу специальных возможностей")
            } else {
                status.text = "Открываю игру. Через секунду появится прозрачная разметка поверх поля."
                if (!service.launchGameAndBeginCalibration(gamePackage)) {
                    status.text = "Не удалось открыть выбранную игру. Проверь выбор приложения."
                }
            }
        }
        addButton(root, "4. Перейти в игру с панелью бота") {
            val gamePackage = prefs.getString("game_package", null)
            val service = GameAccessibilityService.instance
            if (gamePackage.isNullOrBlank()) toast("Сначала выбери Backpack Brawl")
            else if (service == null) toast("Сначала включи службу специальных возможностей")
            else if (!service.launchGameWithControlPanel(gamePackage)) toast("Не удалось открыть игру")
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
        addButton(root, "ПРОВЕРИТЬ ЗАХВАТ И СЕТКУ (тестовый снимок)") { startCaptureDiagnostic() }
        addButton(root, "Диагностика распознанных клеток 4×4") { showBoardDiagnostics() }
        addButton(root, "Рассчитать лучший ход") { calculateBestMove() }
        addButton(root, "ЗАПУСТИТЬ АВТОИГРУ (откроет игру автоматически)") {
            val capture = ScreenCaptureService.instance
            if (capture == null) status.text = "Сначала запусти захват экрана."
            else { capture.startAutoplay(); status.text = prefs.getString("autoplay_status", "Запуск автоигры…") }
        }
        addButton(root, "ОСТАНОВИТЬ АВТОИГРУ") {
            ScreenCaptureService.instance?.stopAutoplay()
            status.text = prefs.getString("autoplay_status", "Автоигра остановлена.")
        }

        val automaticLearning = TextView(this).apply {
            text = "Распознавание крыс и уровней выполняется автоматически по игровым кадрам и подтверждённым слияниям. Ручное обучение не требуется."
            textSize = 14f
            setPadding(0, 22, 0, 8)
        }
        root.addView(automaticLearning)
        addButton(root, "СБРОСИТЬ ОБУЧЕНИЕ РАСПОЗНАВАНИЯ КРЫС") {
            android.app.AlertDialog.Builder(this)
                .setTitle("Сбросить обучение?")
                .setMessage("Будут удалены все сохранённые примеры внешнего вида крыс и уровней. После сброса бот начнёт распознавание заново и сохранит новые подтверждённые образцы. Разметка 16 клеток и настройки игры останутся.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Сбросить") { _, _ ->
                    val removed = BoardRecognizer.resetRatLearning(this)
                    status.text = "Обучение распознавания крыс сброшено. Новые образцы будут сохраняться автоматически."
                    toast("Сброшено. Разметка поля сохранена.")
                }
                .show()
        }
        addButton(root, "СОХРАНИТЬ ЛОГ В ФАЙЛ НА ТЕЛЕФОН") { saveLogToPhone() }
        addButton(root, "ОЧИСТИТЬ ДИАГНОСТИЧЕСКИЙ ЛОГ") { confirmClearDiagnosticLog() }
        addButton(root, "ОТПРАВИТЬ ВЕСЬ ЛОГ В GITHUB") { GitHubLogUploader.uploadOrConfigure(this) }
        addButton(root, "ЖУРНАЛ ИИ — посмотреть / скопировать") { showAiJournal() }
        addButton(root, "Статус ИИ") {
            val captureRunning = ScreenCaptureService.instance != null
            val lastFrameAge = if (BoardRecognizer.latestCaptureAtMs > 0L)
                "${(System.currentTimeMillis() - BoardRecognizer.latestCaptureAtMs).coerceAtLeast(0L) / 1000} сек. назад"
                else "кадров ещё нет"
            val appVersion = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "?" } catch (_: Exception) { "?" }
            status.text = "Сборка: $appVersion • Захват экрана: ${if (captureRunning) "РАБОТАЕТ" else "не активен"} • Обработчик вызван: ${ScreenCaptureService.readerCallbackCount} раз\nПоследний кадр: $lastFrameAge • Всего кадров: ${BoardRecognizer.latestCaptureCount}\nТочки: ${prefs.getInt("calibration_count",0)}/16 • Образцов уровней после слияний: ${(prefs.getString("rat_template_levels","") ?: "").split(",").count { it.isNotBlank() }}\nПоле: пусто ${prefs.getInt("empty_cells",0)} • крысы ${prefs.getInt("occupied_cells",0)} • неясно ${prefs.getInt("unknown_cells",0)} • уровни ${prefs.getInt("recognized_levels",0)}\nПолоска эволюции: ${prefs.getInt("guide_templates_seen",0)}/10 • уровни: ${prefs.getString("guide_levels_seen","").orEmpty().ifBlank { "нет" }} • крысы без уровня: ${prefs.getString("unmatched_rat_cells","").orEmpty().ifBlank { "нет" }}\nХоды: ${prefs.getInt("autoplay_moves",0)} • Подтверждено: ${prefs.getInt("autoplay_verified_moves",0)} • Слияния: ${prefs.getInt("autoplay_verified_merges",0)} • Новые образцы: ${prefs.getInt("autoplay_learned_samples",0)}\nСкорость: ИИ ${prefs.getLong("last_planner_duration_ms",0)} мс • распознавание ${prefs.getLong("last_frame_analysis_ms",0)} мс • расчётов ${prefs.getInt("planner_runs",0)}\nМатрица 4×4 (пусто ., неизвестно ?, крыса = уровень): ${prefs.getString("recognized_board_matrix","ещё нет")}\nСостояние автоигры: ${prefs.getString("autoplay_status","ещё не запускалась")}";
        }
        val scroll = ScrollView(this).apply { isFillViewport = true; addView(root) }
        setContentView(scroll)
        if (intent?.getBooleanExtra("upload_diagnostic_log", false) == true) {
            intent.removeExtra("upload_diagnostic_log")
            window.decorView.post { GitHubLogUploader.uploadOrConfigure(this) }
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 4103)
        }
        if (intent?.getBooleanExtra("stop_autoplay", false) == true) ScreenCaptureService.instance?.stopAutoplay("Автоигра остановлена из уведомления.")
        if (intent?.getBooleanExtra("show_capture_diagnostics", false) == true) {
            window.decorView.post { showCaptureDiagnostics() }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            if (intent.getBooleanExtra("stop_autoplay", false)) {
                ScreenCaptureService.instance?.stopAutoplay("Автоигра остановлена из уведомления.")
                intent.removeExtra("stop_autoplay")
            }
            if (intent.getBooleanExtra("show_capture_diagnostics", false)) {
                intent.removeExtra("show_capture_diagnostics")
                window.decorView.post { showCaptureDiagnostics() }
            }
            if (intent.getBooleanExtra("upload_diagnostic_log", false)) {
                intent.removeExtra("upload_diagnostic_log")
                GitHubLogUploader.uploadOrConfigure(this)
            }
        }
    }

    private fun saveLogToPhone() {
        if (AiDiagnosticLog.fileSize() <= 0L) {
            toast("Журнал пуст")
            return
        }
        val timestamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/plain"
            putExtra(Intent.EXTRA_TITLE, "BackpackBrawl_AI_log_$timestamp.txt")
        }
        try {
            startActivityForResult(intent, logExportRequest)
        } catch (e: Exception) {
            toast("Не удалось открыть сохранение файла: ${e.message ?: "ошибка"}")
        }
    }
    private fun showAiJournal() {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 8, 20, 8)
        }
        val logView = TextView(this).apply {
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            text = AiDiagnosticLog.readTail().ifBlank {
                "Журнал пока пуст. Запусти автоигру — здесь появятся распознанное поле, варианты, выбранный ход и причины остановки."
            }
        }
        content.addView(logView)
        content.addView(Button(this).apply {
            text = "ОТПРАВИТЬ ВЕСЬ ЛОГ В GITHUB"
            isAllCaps = false
            setOnClickListener { GitHubLogUploader.uploadOrConfigure(this@MainActivity) }
        })
        val scroll = ScrollView(this).apply {
            addView(content)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.62f).toInt()
            )
        }
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("Журнал ИИ")
            .setView(scroll)
            .setNeutralButton("Сохранить файл на телефон", null)
            .setNegativeButton("Очистить лог", null)
            .setPositiveButton("Закрыть", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                dialog.dismiss()
                saveLogToPhone()
            }
            dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                dialog.dismiss()
                confirmClearDiagnosticLog {
                    logView.text = "Журнал очищен. Новые события появятся здесь."
                }
            }
        }
        dialog.show()
    }

    private fun confirmClearDiagnosticLog(onCleared: (() -> Unit)? = null) {
        android.app.AlertDialog.Builder(this)
            .setTitle("Очистить диагностический лог?")
            .setMessage("Будет удалён только файл diagnostic.log. Обучение крыс, сохранённые образцы, калибровка, настройки и токен GitHub останутся без изменений. Если старый лог нужен для разбора, сначала сохрани его на телефон или отправь в GitHub.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Очистить лог") { _, _ ->
                AiDiagnosticLog.clear()
                onCleared?.invoke()
                toast("Диагностический лог очищен")
            }
            .show()
    }

    private fun startCaptureDiagnostic() {
        val capture = ScreenCaptureService.instance
        if (capture == null) {
            status.text = "Тест невозможен: сначала запусти разрешение захвата экрана."
            showCaptureDiagnostics()
            return
        }
        val gamePackage = prefs.getString("game_package", null)
        if (gamePackage.isNullOrBlank()) {
            status.text = "Тест невозможен: сначала выбери игру."
            showCaptureDiagnostics()
            return
        }
        val accessibility = GameAccessibilityService.instance
        if (accessibility == null) {
            status.text = "Тест невозможен: включи службу специальных возможностей."
            showCaptureDiagnostics()
            return
        }
        status.text = "Открываю игру на 2 секунды, сохраняю именно игровой кадр и вернусь с диагностикой…"
        if (!accessibility.launchGameForAutoplay(gamePackage)) {
            status.text = "Не удалось открыть выбранную игру для теста."
            showCaptureDiagnostics()
            return
        }
        Handler(Looper.getMainLooper()).postDelayed({
            val backToBot = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra("show_capture_diagnostics", true)
            }
            startActivity(backToBot)
        }, 2400L)
    }

    private fun showCaptureDiagnostics() {
        val prefs = getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)
        val raw = prefs.getString("grid_points", null)
        val points = raw.orEmpty().split(";").mapNotNull { item ->
            val pair = item.split(",")
            if (pair.size != 2) null else {
                val x = pair[0].toFloatOrNull()
                val y = pair[1].toFloatOrNull()
                if (x == null || y == null) null else x to y
            }
        }
        val bitmap = BoardRecognizer.latestFrameBitmap
        val board = BoardRecognizer.latestBoard
        val captureAge = if (BoardRecognizer.latestPreviewAtMs > 0L)
            "${(System.currentTimeMillis() - BoardRecognizer.latestPreviewAtMs).coerceAtLeast(0L)} мс назад"
        else "игровой кадр ещё не сохранён"
        val statusText = buildString {
            append("Захват: ${if (ScreenCaptureService.instance != null) "служба работает" else "служба НЕ запущена"}\n")
            append("Вызовов обработчика кадров: ${ScreenCaptureService.readerCallbackCount}\n")
            append("Ошибка службы захвата: ${ScreenCaptureService.lastServiceError}\n")
            append("Кадров получено: ${BoardRecognizer.latestCaptureCount}\n")
            append("Последний снимок ИГРЫ: $captureAge\n")
            append("Размер экрана захвата: ${BoardRecognizer.latestCaptureWidth}×${BoardRecognizer.latestCaptureHeight}\n")
            append("Подготовка снимка: ${BoardRecognizer.latestCaptureError}\n")
            append("Точки калибровки: ${points.size}/16 (сохранено: ${prefs.getInt("calibration_count", 0)}/16)\n")
            append("Служба управления: ${if (GameAccessibilityService.instance != null) "включена" else "НЕ включена"}\n")
            append("Игра на переднем плане: ${GameAccessibilityService.foregroundPackageName ?: "не определена"}\n")
            append("Кадров распознавания поля: ${BoardRecognizer.latestFrameId}\n")
            append("Клеток в последнем анализе: ${board.size}/16\n")
            append("Состояние автоигры: ${prefs.getString("autoplay_status", "ещё не запускалась")}")
        }
        val preview = bitmap?.copy(Bitmap.Config.ARGB_8888, true)
        if (preview != null && points.isNotEmpty()) {
            val canvas = Canvas(preview)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.YELLOW
                style = Paint.Style.STROKE
                strokeWidth = (preview.width / 180f).coerceAtLeast(2f)
            }
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.RED
                textSize = (preview.width / 28f).coerceAtLeast(16f)
                style = Paint.Style.FILL
                setShadowLayer(4f, 1f, 1f, android.graphics.Color.BLACK)
            }
            val scaleX = preview.width.toFloat() / BoardRecognizer.latestCaptureWidth.coerceAtLeast(1)
            val scaleY = preview.height.toFloat() / BoardRecognizer.latestCaptureHeight.coerceAtLeast(1)
            points.forEachIndexed { index, point ->
                val x = point.first * scaleX
                val y = point.second * scaleY
                canvas.drawCircle(x, y, (preview.width / 75f).coerceAtLeast(8f), paint)
                canvas.drawText((index + 1).toString(), x + 8f, y - 8f, textPaint)
            }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 12, 20, 8)
        }
        content.addView(TextView(this).apply {
            text = statusText
            textSize = 14f
        })
        if (preview != null) {
            content.addView(ImageView(this).apply {
                setImageBitmap(preview)
                scaleType = ImageView.ScaleType.FIT_CENTER
                adjustViewBounds = true
                maxHeight = (resources.displayMetrics.density * 520).toInt()
                contentDescription = "Последний снимок экрана с отмеченными точками калибровки"
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        } else {
            content.addView(TextView(this).apply {
                text = "\nСнимка пока нет. Если кадров 0 — проверь разрешение захвата экрана и перезапусти захват."
                textSize = 14f
            })
        }
        val scroll = ScrollView(this).apply { addView(content) }
        android.app.AlertDialog.Builder(this)
            .setTitle("Тест: как бот видит экран")
            .setView(scroll)
            .setPositiveButton("Обновить") { _, _ -> showCaptureDiagnostics() }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun calculateBestMove() {
        val observed = BoardRecognizer.latestBoard
        if (observed.size != 16) { status.text = "Сначала дождись распознавания поля 4×4."; return }
        if (observed.any { it.kind == CellKind.UNKNOWN || (it.kind == CellKind.OCCUPIED && it.level == null) }) {
            status.text = "Ход не рассчитан: есть неизвестные клетки или нераспознанные уровни. Дождись автоматического распознавания и повтори."
            return
        }
        val model = BoardState(observed.map { cell -> when (cell.kind) {
            CellKind.EMPTY -> null
            CellKind.OCCUPIED -> cell.level
            CellKind.UNKNOWN -> null
        } })
        val plan = AiEngine(this).chooseMove(model)
        if (plan == null) { status.text = "Допустимых ходов нет: проверены все четыре направления."; return }
        val direction = when (plan.direction) {
            MoveDirection.LEFT -> "ВЛЕВО"
            MoveDirection.RIGHT -> "ВПРАВО"
            MoveDirection.UP -> "ВВЕРХ"
            MoveDirection.DOWN -> "ВНИЗ"
        }
        status.text = "Рекомендация ИИ: $direction\nСлияний: ${plan.result.merges} • Пустых клеток после хода: ${plan.result.board.emptyCount()}\nОценка хода: ${plan.score}\nПосле свайпа нужно заново считать поле — появление новых крыс случайно."
    }
    private fun showBoardDiagnostics() {
        val board = BoardRecognizer.latestBoard
        if (board.size != 16) {
            status.text = "Поле пока не распознано. Проверь захват экрана и калибровку."
            return
        }
        val symbols = board.map { cell -> when (cell.kind) {
            CellKind.EMPTY -> "·"
            CellKind.OCCUPIED -> cell.level?.takeIf { cell.confidence >= 0.25f }?.let { "К$it" } ?: "К?"
            CellKind.UNKNOWN -> "?"
        } }
        val rows = (0..3).joinToString("\n") { r ->
            symbols.subList(r * 4, r * 4 + 4).joinToString(" ")
        }
        status.text = rows + "\nПусто: ${board.count { it.kind == CellKind.EMPTY }} • Крысы: ${board.count { it.kind == CellKind.OCCUPIED }} • Уровни: ${board.count { it.level != null }} • Неясно: ${board.count { it.kind == CellKind.UNKNOWN }}"
    }

    private fun addButton(root: LinearLayout, title: String, action: () -> Unit) {
        val b = Button(this).apply { text = title; isAllCaps = false; setOnClickListener { action() } }
        root.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    @Deprecated("Deprecated in Android API, retained for broad device compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == logExportRequest) {
            if (resultCode == RESULT_OK && data?.data != null) {
                val uri = data.data!!
                toast("Сохраняю журнал в файл…")
                Thread {
                    try {
                        val output = contentResolver.openOutputStream(uri, "w")
                            ?: throw java.io.IOException("Не удалось открыть файл для записи")
                        val copied = output.use { AiDiagnosticLog.copyTo(it) }
                        runOnUiThread { toast("Журнал сохранён: $copied байт") }
                    } catch (e: Exception) {
                        runOnUiThread { toast("Ошибка сохранения журнала: ${e.message ?: "ошибка"}") }
                    }
                }.start()
            }
            return
        }
        if (requestCode == projectionRequest && resultCode == RESULT_OK && data != null) {
            val i = Intent(this, ScreenCaptureService::class.java).apply {
                putExtra("result_code", resultCode); putExtra("projection_data", data)
            }
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
            status.text = "Захват экрана запущен"
        }
    }
}
