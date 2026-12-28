package ru.backpackbrawl.ai

import android.content.Context
import android.content.Intent
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Conservative closed-loop controller. It only acts on a stable, fully decoded board,
 * waits for the board to change and settle, then learns the level created by each merge.
 */
class AutoPlayController(
    context: Context,
    private val onStatus: (String) -> Unit
) {
    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    // Search runs away from the UI/capture loop so a deeper decision cannot freeze Android.
    private val plannerExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "backpack-ai-planner").apply { isDaemon = true }
    }
    @Volatile private var planning = false
    @Volatile private var planningStartedAtMs = 0L
    @Volatile private var planningFuture: Future<*>? = null
    private var planningGeneration = 0L
    @Volatile private var running = false
    @Volatile private var waitingForTraining = false
    private var stableFingerprint: List<Long> = emptyList()
    private var stableFrames = 0
    private var waitingForMove = false
    private var waitingForGesture = false
    private var gestureDeadlineMs = 0L
    private var gestureCompletedAtMs = 0L
    private var gestureSettleUntilMs = 0L
    private var postGestureFrameBarrierId = -1L
    private var gestureCancelCount = 0
    private var beforeFingerprint: List<Long> = emptyList()
    private var beforeBoardState: BoardState? = null
    private var pendingMerges: List<Pair<Int, Int>> = emptyList()
    private var expectedBoardAfterMove: BoardState? = null
    private var moveDeadline = 0L
    private var movesMade = 0
    private var moveRetryCount = 0
    private var lastMoveDirection: MoveDirection? = null
    private var rejectedBoardFingerprint: List<Long> = emptyList()
    private val rejectedDirections = linkedSetOf<MoveDirection>()
    private var lastProcessedFrameId = -1L
    private var foregroundDeadline = 0L
    private var targetGamePackage: String? = null
    private var gameForegroundSinceMs = 0L
    private var staleSinceMs = 0L
    private var lastStaleStatusAtMs = 0L
    private val tickTask = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                tick()
            } catch (error: Exception) {
                AiDiagnosticLog.add("ОШИБКА ЦИКЛА: ${error.javaClass.simpleName}: ${error.message ?: "без сообщения"}; stack=${error.stackTrace.take(4).joinToString(" <- ")}")
                // A transient frame/gesture exception must not kill the Handler loop.
                publishStatus("Временная ошибка автоигры: ${error.message ?: error.javaClass.simpleName}. Повторяю проверку автоматически…")
            } finally {
                if (running) handler.postDelayed(this, POLL_MS)
            }
        }
    }

    val isRunning: Boolean get() = running

    fun start() {
        if (running) {
            publishStatus("Автоигра уже запущена. Текущий этап: анализ игрового поля.")
            return
        }
        AiDiagnosticLog.add("=== НОВЫЙ ЗАПУСК АВТОИГРЫ ===")
        AiDiagnosticLog.add("AUTOPLAY_DIAGNOSTICS=2; transition=structural+visual-self-correction; spawn-learning=enabled")
        val prefs = appContext.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)
        prefs.edit()
            .putInt("guide_templates_seen", 0)
            .putString("guide_levels_seen", "")
            .putString("unmatched_rat_cells", "")
            .putString("autoplay_status", "Запуск новой проверки распознавания…")
            .apply()
        if (prefs.getInt("calibration_count", 0) != 16) {
            publishStatus("Автоигра не запущена: сначала откалибруй все 16 клеток.")
            return
        }
        val accessibility = GameAccessibilityService.instance
        if (accessibility == null) {
            publishStatus("Автоигра не запущена: включи службу специальных возможностей.")
            return
        }
        val selectedGamePackage = prefs.getString("game_package", null)
        if (selectedGamePackage.isNullOrBlank()) {
            publishStatus("Автоигра не запущена: сначала выбери Backpack Brawl в списке игровых приложений.")
            return
        }
        // Freeze the selected package for this session. The picker cannot redirect active swipes.
        targetGamePackage = selectedGamePackage
        running = true
        planningGeneration++
        planningFuture?.cancel(true)
        planningFuture = null
        planning = false
        planningStartedAtMs = 0L
        stableFingerprint = emptyList()
        stableFrames = 0
        waitingForMove = false
        waitingForGesture = false
        gestureDeadlineMs = 0L
        gestureCompletedAtMs = 0L
        gestureSettleUntilMs = 0L
        postGestureFrameBarrierId = -1L
        gestureCancelCount = 0
        beforeBoardState = null
        waitingForTraining = false
        movesMade = 0
        moveRetryCount = 0
        lastMoveDirection = null
        rejectedBoardFingerprint = emptyList()
        rejectedDirections.clear()
        expectedBoardAfterMove = null
        lastProcessedFrameId = BoardRecognizer.latestSnapshot?.frameId ?: -1L
        gameForegroundSinceMs = 0L
        staleSinceMs = 0L
        lastStaleStatusAtMs = 0L
        foregroundDeadline = System.currentTimeMillis() + FOREGROUND_SWITCH_TIMEOUT_MS
        showRunningNotification()
        if (accessibility?.launchGameForAutoplay(selectedGamePackage) != true) {
            stop("Не удалось открыть выбранную игру. Проверь, что она установлена и выбрана в списке.")
            return
        }
        publishStatus("Открываю Backpack Brawl. После появления поля начну проверять клетки и выбирать ходы.")
        handler.postDelayed(tickTask, GAME_LAUNCH_SETTLE_MS)
    }

    fun stop(message: String = "Автоигра остановлена.") {
        val caller = Throwable().stackTrace.drop(1).firstOrNull { !it.className.contains("AutoPlayController") }
        AiDiagnosticLog.add("AUTOPLAY_STOP_EVENT: $message")
        AiDiagnosticLog.add("СТОП ПРИЧИНА: $message; вызов=${caller?.className}#${caller?.methodName}:${caller?.lineNumber}")
        running = false
        planningGeneration++ // Ignore any result still being calculated in the background.
        planningFuture?.cancel(true)
        planningFuture = null
        planning = false
        planningStartedAtMs = 0L
        waitingForTraining = false
        handler.removeCallbacks(tickTask)
        waitingForMove = false
        waitingForGesture = false
        gestureDeadlineMs = 0L
        gestureCompletedAtMs = 0L
        gestureSettleUntilMs = 0L
        postGestureFrameBarrierId = -1L
        beforeBoardState = null
        expectedBoardAfterMove = null
        targetGamePackage = null
        gameForegroundSinceMs = 0L
        staleSinceMs = 0L
        lastStaleStatusAtMs = 0L
        hideRunningNotification()
        publishStatus(message)
    }

    /** Continue the same autoplay session after the user labels an uncertain rat. */
    fun resumeAfterTraining() {
        if (!running || !waitingForTraining) return
        waitingForTraining = false
        stableFingerprint = emptyList()
        stableFrames = 0
        lastProcessedFrameId = BoardRecognizer.latestSnapshot?.frameId ?: lastProcessedFrameId
        publishStatus("Обучение сохранено. Продолжаю автоигру без повторного запуска…")
    }

    private fun publishStatus(message: String) {
        AiDiagnosticLog.add("СТАТУС: $message")
        appContext.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE).edit()
            .putString("autoplay_status", message)
            .apply()
        if (running) updateRunningNotification(message)
        onStatus(message)
    }

    private fun showRunningNotification() {
        updateRunningNotification("Запускаю выбранную игру…")
    }

    private fun updateRunningNotification(message: String) {
        val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(AUTO_CHANNEL, "Автоигра", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val stopIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("stop_autoplay", true)
        }
        val stopPending = PendingIntent.getActivity(
            appContext, STOP_REQUEST, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(appContext, AUTO_CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(appContext)
        }.setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Backpack Brawl AI — автоигра")
            .setContentText(message.take(180))
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Остановить", stopPending)
            .build()
        try {
            manager.notify(AUTO_NOTIFICATION, notification)
        } catch (_: SecurityException) {
            // Status remains available in the app diagnostics screen.
        }
    }

    private fun hideRunningNotification() {
        val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(AUTO_NOTIFICATION)
    }

    private fun tick() {
        if (waitingForTraining) return
        if (waitingForGesture) {
            if (System.currentTimeMillis() > gestureDeadlineMs) {
                val direction = lastMoveDirection
                if (direction != null) handleGestureResult(direction, false, "таймаут callback Android")
            }
            if (waitingForGesture) return
        }
        if (planning) {
            val elapsed = System.currentTimeMillis() - planningStartedAtMs
            if (planningStartedAtMs > 0L && elapsed > PLANNER_WATCHDOG_MS) {
                planningFuture?.cancel(true)
                planningFuture = null
                planning = false
                planningStartedAtMs = 0L
                planningGeneration++
                stableFingerprint = emptyList()
                stableFrames = 0
                publishStatus("Поиск неожиданно затянулся (" + elapsed + " мс). Сбросил задачу и повторно анализирую то же поле.")
            } else {
                return
            }
        }
        if (GameAccessibilityService.instance == null) {
            stop("Автоигра остановлена: служба специальных возможностей отключена.")
            return
        }
        val foreground = GameAccessibilityService.instance?.currentForegroundPackage()
            ?: GameAccessibilityService.foregroundPackageName
        // Freeze the selected package for the whole run; changing the picker cannot redirect active swipes.
        if (targetGamePackage.isNullOrBlank() || foreground != targetGamePackage) {
            if (System.currentTimeMillis() > foregroundDeadline) {
                stop("Не удалось вывести выбранную игру на экран. Автоигра остановлена без свайпов.")
            } else {
                publishStatus("Жду выбранную игру. На переднем плане: " + (foreground ?: "приложение не определено") + ".")
            }
            return
        }
        if (gameForegroundSinceMs == 0L) gameForegroundSinceMs = System.currentTimeMillis()
        val snapshot = BoardRecognizer.latestSnapshot
        if (snapshot == null) {
            publishStatus("Автоигра: ожидаю кадр с полем 4×4.")
            return
        }
        if (snapshot.capturedAtMs < gameForegroundSinceMs) {
            publishStatus("Игра открыта. Жду первый кадр именно игрового поля…")
            return
        }
        val board = snapshot.board
        val fingerprint = snapshot.fingerprint
        val frameId = snapshot.frameId
        if (rejectedBoardFingerprint.isNotEmpty() && rejectedBoardFingerprint != fingerprint) {
            rejectedBoardFingerprint = emptyList()
            rejectedDirections.clear()
            moveRetryCount = 0
        }
        val nowMs = System.currentTimeMillis()
        val frameAge = nowMs - snapshot.capturedAtMs
        if (board.size != 16 || fingerprint.size != 16 || frameId <= 0L) {
            publishStatus("Автоигра: ожидаю кадр с полем 4×4.")
            return
        }
        if (frameAge > FRAME_STALE_MS) {
            val now = System.currentTimeMillis()
            if (staleSinceMs == 0L) {
                staleSinceMs = now
                AiDiagnosticLog.add("ЗАХВАТ ЗАДЕРЖАЛСЯ: snapshotAge=${frameAge}мс; callbacks=${ScreenCaptureService.readerCallbackCount}; captureError=${BoardRecognizer.latestCaptureError}")
            }
            stableFingerprint = emptyList()
            stableFrames = 0
            if (now - staleSinceMs >= CAPTURE_RECOVERY_TIMEOUT_MS) {
                AiDiagnosticLog.add("ЗАХВАТ НЕ ВОССТАНОВИЛСЯ: длительность=${now - staleSinceMs}мс; callbacks=${ScreenCaptureService.readerCallbackCount}; latestCaptureAge=${now - BoardRecognizer.latestCaptureAtMs}мс; error=${BoardRecognizer.latestCaptureError}")
                stop("Захват экрана не обновлялся более 10 секунд. Автоигра остановлена безопасно; проверь разрешение захвата и верни игру на передний план.")
                return
            }
            // Avoid filling the 1200-line journal with the same 120 ms status.
            if (now - lastStaleStatusAtMs >= STALE_STATUS_INTERVAL_MS) {
                lastStaleStatusAtMs = now
                publishStatus("Кадр временно задержался. Автоигра ждёт восстановления захвата…")
            }
            return
        }
        staleSinceMs = 0L
        lastStaleStatusAtMs = 0L
        // Never count the same captured image several times just because the timer ticked.
        if (frameId <= lastProcessedFrameId) {
            if (waitingForMove && System.currentTimeMillis() > moveDeadline) retryOrWaitForMove()
            return
        }
        if (waitingForMove && gestureCompletedAtMs > 0L) {
            if (nowMs < gestureSettleUntilMs) {
                lastProcessedFrameId = frameId
                stableFingerprint = emptyList()
                stableFrames = 0
                return
            }
            if (frameId <= postGestureFrameBarrierId) return
        }
        lastProcessedFrameId = frameId

        if (fingerprint == stableFingerprint) stableFrames++ else {
            stableFingerprint = fingerprint
            stableFrames = 1
        }
        if (stableFrames < REQUIRED_STABLE_FRAMES) {
            publishStatus("Автоигра: проверяю стабильность поля ($stableFrames/$REQUIRED_STABLE_FRAMES).")
            return
        }
        if (stableFrames == REQUIRED_STABLE_FRAMES) {
            val boardText = board.joinToString(" | ") { cell ->
                when (cell.kind) {
                    CellKind.EMPTY -> "пусто"
                    CellKind.UNKNOWN -> "НЕИЗВЕСТНО"
                    CellKind.OCCUPIED -> "крыса=${cell.level?.toString() ?: "?"}, уверенность=${"%.2f".format(java.util.Locale.US, cell.confidence)}"
                }
            }
            AiDiagnosticLog.add("ПОЛЕ кадр#$frameId: $boardText")
            AiDiagnosticLog.add("КЛЕТКИ: " + board.joinToString { cell ->
                val value = when (cell.kind) {
                    CellKind.EMPTY -> "·"
                    CellKind.UNKNOWN -> "?"
                    CellKind.OCCUPIED -> "К${cell.level ?: "?"}"
                }
                "${cell.index + 1}:$value"
            })
        }

        if (waitingForMove) {
            var spawnOnlyTransition = false
            if (fingerprint == beforeFingerprint) {
                if (System.currentTimeMillis() > moveDeadline) retryOrWaitForMove()
                else publishStatus("Ход отправлен. Жду завершения анимации и свежий снимок поля…")
                return
            }
            // Do not swipe past an occupied rat whose level is unknown.
            // Ask once, save its exact visual sample, then let the recognizer reuse it.
            if (requiresRatClarification(board)) {
                val shown = GameAccessibilityService.instance?.showTrainingPrompt() == true
                waitingForTraining = shown
                publishStatus(if (shown)
                    "Нашёл крысу без уверенно определённого уровня. Выбери её уровень один раз — сохраню образец и продолжу."
                else
                    "Нужен уровень неизвестной крысы, но окно уточнения пока не открылось. Повторяю попытку; свайвов до уточнения не будет.")
                return
            }
            val expected = expectedBoardAfterMove
            val transitionVerified = expected != null &&
                matchesExpectedTransition(expected, board, pendingMerges.map { it.first }.toSet())
            if (transitionVerified) {
                val expectedBoard = expected!!
                val correctedLevels = expectedBoard.cells.indices.mapNotNull { index ->
                    val expectedLevel = expectedBoard.cells[index] ?: return@mapNotNull null
                    val observedLevel = board[index].level
                    if (observedLevel != expectedLevel) "${index + 1}:${observedLevel ?: "?"}->$expectedLevel" else null
                }
                val spawnedLevels = expectedBoard.cells.indices.mapNotNull { index ->
                    if (expectedBoard.cells[index] == null && board[index].kind == CellKind.OCCUPIED)
                        board[index].level else null
                }
                if (spawnedLevels.size == 1) recordObservedSpawnLevel(spawnedLevels.single())
                val learned = BoardRecognizer.learnPredictedBoard(appContext, expectedBoard, board)
                val stats = appContext.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)
                stats.edit()
                    .putInt("autoplay_verified_moves", stats.getInt("autoplay_verified_moves", 0) + 1)
                    .putInt("autoplay_verified_merges", stats.getInt("autoplay_verified_merges", 0) + pendingMerges.size)
                    .putInt("autoplay_learned_samples", stats.getInt("autoplay_learned_samples", 0) + learned)
                    .putInt("autoplay_corrected_levels", stats.getInt("autoplay_corrected_levels", 0) + correctedLevels.size)
                    .apply()
                AiDiagnosticLog.add(
                    "ПЕРЕХОД СТРУКТУРНО ПОДТВЕРЖДЁН: ход=${lastMoveDirection?.name ?: "?"}; " +
                        "исправления уровней=${correctedLevels.ifEmpty { listOf("нет") }.joinToString(",")}; " +
                        "новые крысы=${spawnedLevels.joinToString(",").ifBlank { "нет" }}; обучено=$learned"
                )
                publishStatus(
                    "Ход подтверждён. Исправлено уровней: ${correctedLevels.size}; " +
                        "автообучение: $learned; новых крыс: ${spawnedLevels.size}. Продолжаю."
                )
            } else {
                val attemptedDirection = lastMoveDirection
                val previousBoard = beforeBoardState
                spawnOnlyTransition = previousBoard != null &&
                    MoveTransitionVerifier.isSpawnOnlyTransition(previousBoard, board)
                if (spawnOnlyTransition && attemptedDirection != null) {
                    if (rejectedBoardFingerprint != fingerprint) {
                        rejectedBoardFingerprint = fingerprint
                        rejectedDirections.clear()
                    }
                    rejectedDirections.add(attemptedDirection)
                    moveRetryCount = rejectedDirections.size
                    AiDiagnosticLog.add(
                        "СВАЙП БЕЗ СДВИГА: направление=$attemptedDirection; старые крысы остались на местах, " +
                            "появилась только новая крыса; направление исключено для фактического поля; поле=" +
                            board.joinToString(",") { cell -> cell.level?.toString() ?: if (cell.kind == CellKind.EMPTY) "." else "?" }
                    )
                }
                // Keep the observed board as source of truth, but record the exact
                // transition diff so movement, merge, spawn and recognition errors
                // can be distinguished from one another in the next diagnostic log.
                val actual = board.map { cell ->
                    when (cell.kind) {
                        CellKind.EMPTY -> "."
                        CellKind.UNKNOWN -> "?"
                        CellKind.OCCUPIED -> cell.level?.toString() ?: "?"
                    }
                }
                val expectedCells = expected?.cells?.map { it?.toString() ?: "." } ?: emptyList()
                val differences = if (expectedCells.size == 16) (0 until 16).mapNotNull { index ->
                    if (expectedCells[index] != actual[index]) "${index + 1}:${expectedCells[index]}->${actual[index]}" else null
                } else listOf("нет прогноза")
                val expectedOccupied = expected?.cells?.indices?.filter { expected.cells[it] != null }?.toSet().orEmpty()
                val actualOccupied = board.filter { it.kind == CellKind.OCCUPIED }.map { it.index }.toSet()
                val missingCells = (expectedOccupied - actualOccupied).map { it + 1 }
                val extraCells = (actualOccupied - expectedOccupied).map { it + 1 }
                AiDiagnosticLog.add(
                    "ПЕРЕХОД НЕ СОВПАЛ: ход=${lastMoveDirection?.name ?: "?"}; " +
                        "слияния=${pendingMerges.joinToString { "${it.first + 1}:${it.second}" }}; " +
                        "ожидалось=${expectedCells.joinToString(",")}; факт=${actual.joinToString(",")}; " +
                        "различия=${differences.joinToString(";")}; " +
                        "пропали клетки=${missingCells.ifEmpty { listOf("нет") }.joinToString(",")}; " +
                        "лишние клетки=${extraCells.ifEmpty { listOf("нет") }.joinToString(",")}"
                )
                val stats = appContext.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)
                stats.edit()
                    .putInt("autoplay_resynced_moves", stats.getInt("autoplay_resynced_moves", 0) + 1)
                    .apply()
                if (!spawnOnlyTransition) {
                    publishStatus("Поле изменилось. Модель не совпала с прогнозом — перестраиваю план по фактическому полю, без остановки.")
                }
            }
            waitingForMove = false
            waitingForGesture = false
            gestureDeadlineMs = 0L
            gestureCompletedAtMs = 0L
            gestureSettleUntilMs = 0L
            postGestureFrameBarrierId = -1L
            expectedBoardAfterMove = null
            beforeBoardState = null
            moveRetryCount = 0
            val completedDirection = lastMoveDirection
            lastMoveDirection = null
            publishStatus(if (spawnOnlyTransition && completedDirection != null)
                "Свайп $completedDirection не сдвинул старые крысы — исключил его и проверяю другие направления."
            else
                "Фактическое поле принято. Проверяю следующий ход…")
            // Give the recognizer at least one more fresh frame using the new templates.
            stableFingerprint = emptyList()
            stableFrames = 0
            return
        }

        // A live game board cannot legitimately contain zero rats. Treat an all-empty
        // recognition result as a vision failure, never as a genuine no-moves/game-over state.
        if (board.none { it.kind == CellKind.OCCUPIED }) {
            stop("Автоигра остановлена: на поле не распознано ни одной крысы. Это ошибка распознавания, а не подтверждение поражения.")
            return
        }

        val decoded = decode(board)
        if (decoded == null) {
            val unknownCells = board.filter { it.kind == CellKind.UNKNOWN }.map { it.index + 1 }
            val unknownRats = board.filter { it.kind == CellKind.OCCUPIED && it.level == null }.map { it.index + 1 }
            val prefs = appContext.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)
            val guideCount = prefs.getInt("guide_templates_seen", 0)
            val guideLevels = prefs.getString("guide_levels_seen", "").orEmpty().ifBlank { "нет" }
            val unmatched = prefs.getString("unmatched_rat_cells", "").orEmpty().ifBlank { "нет" }
            val shown = GameAccessibilityService.instance?.showTrainingPrompt() == true
            waitingForTraining = shown
            publishStatus(if (shown)
                "Нужно уточнить уровень новой крысы. Выбери её в панели сверху — автоигра продолжит сама."
            else
                "Распознаватель пока не определил одну из клеток. Не удалось открыть уточнение; продолжаю анализ и повторю запрос автоматически.")
            return
        }

        startBackgroundPlanning(decoded, fingerprint)
    }

    /**
     * Run the search on a dedicated worker. The result is accepted only if the
     * exact logical board is still on screen when the worker finishes.
     */
    private fun startBackgroundPlanning(board: BoardState, sourceFingerprint: List<Long>) {
        if (planning) return
        planning = true
        planningStartedAtMs = System.currentTimeMillis()
        val generation = ++planningGeneration
        // Exclude directions that Android accepted but that produced no visible
        // change on this exact board. Re-enable them only after the board changes.
        val excluded = if (rejectedBoardFingerprint == sourceFingerprint) rejectedDirections.toSet()
            else emptySet()
        val options = MoveDirection.values().joinToString(" ; ") { direction ->
            val transition = board.move(direction)
            "${direction.name}: ${if (transition.changed) "допустим" else "без изменения"}, слияний=${transition.merges}, пустых=${transition.board.emptyCount()}"
        }
        AiDiagnosticLog.add("ВАРИАНТЫ: $options")
        AiDiagnosticLog.add("ПОИСК: поле=${board.cells.joinToString(",") { it?.toString() ?: "." }}; занято=${16 - board.emptyCount()}; пусто=${board.emptyCount()}")
        publishStatus("Анализирую варианты хода в фоне…")
        planningFuture = plannerExecutor.submit {
            val result = runCatching { AiEngine(appContext).chooseMove(board, excluded) }
            handler.post {
                if (!running || generation != planningGeneration) return@post
                planning = false
                planningStartedAtMs = 0L
                planningFuture = null
                val latest = BoardRecognizer.latestSnapshot
                if (latest == null || latest.fingerprint != sourceFingerprint) {
                    stableFingerprint = emptyList()
                    stableFrames = 0
                    publishStatus("Поле изменилось во время расчёта. Отбросил старый план и пересчитываю по свежему кадру.")
                    return@post
                }
                val plan = result.getOrElse { error ->
                    publishStatus("Ошибка расчёта хода: ${error.message ?: error.javaClass.simpleName}. Повторяю анализ.")
                    stableFingerprint = emptyList()
                    stableFrames = 0
                    return@post
                }
                if (plan == null) {
                    stop(if (board.legalMoves().isEmpty()) "Ходов нет: проверены все четыре направления. Поле может быть заполнено — это само по себе не считается поражением." else "Все оставшиеся варианты исключены после проверки. Не отправляю свайп вслепую.")
                    return@post
                }
                executeValidatedPlan(board, sourceFingerprint, plan)
            }
        }
    }

    /** Last safety gate: never send a swipe unless our own simulator proves it changes this board. */
    private fun executeValidatedPlan(
        board: BoardState,
        sourceFingerprint: List<Long>,
        plan: PlannedMove
    ) {
        val simulated = board.move(plan.direction)
        val latest = BoardRecognizer.latestSnapshot
        if (latest == null || latest.fingerprint != sourceFingerprint ||
            !simulated.changed || simulated != plan.result ||
            plan.direction !in board.legalMoves() ||
            plan.direction in rejectedDirections
        ) {
            stableFingerprint = emptyList()
            stableFrames = 0
            publishStatus("Защитная проверка отклонила ход: направление не подтверждено текущим полем. Свайв не отправлен; пересчитываю.")
            return
        }
        val service = GameAccessibilityService.instance
        if (service == null) {
            stop("Автоигра остановлена: служба специальных возможностей отключена.")
            return
        }
        val mergeTargets = simulated.mergedIndices.mapNotNull { index ->
            simulated.board.cells[index]?.let { index to it }
        }
        beforeFingerprint = sourceFingerprint
        beforeBoardState = board
        lastMoveDirection = plan.direction
        pendingMerges = mergeTargets
        expectedBoardAfterMove = simulated.board
        moveDeadline = System.currentTimeMillis() + MOVE_TIMEOUT_MS
        waitingForMove = true
        waitingForGesture = true
        gestureDeadlineMs = System.currentTimeMillis() + GESTURE_CALLBACK_TIMEOUT_MS
        gestureCompletedAtMs = 0L
        gestureSettleUntilMs = 0L
        postGestureFrameBarrierId = latest?.frameId ?: lastProcessedFrameId
        if (!service.swipe(plan.direction.name, onResult = { completed ->
                handleGestureResult(plan.direction, completed, if (completed) "callback завершён" else "Android отменил жест")
            })) {
            waitingForMove = false
            waitingForGesture = false
            gestureDeadlineMs = 0L
            gestureCompletedAtMs = 0L
            gestureSettleUntilMs = 0L
            beforeBoardState = null
            expectedBoardAfterMove = null
            pendingMerges = emptyList()
            lastMoveDirection = null
            stableFingerprint = emptyList()
            stableFrames = 0
            if (rejectedBoardFingerprint != sourceFingerprint) {
                rejectedBoardFingerprint = sourceFingerprint
                moveRetryCount = 0
            }
            moveRetryCount++
            if (moveRetryCount >= MAX_MOVE_ATTEMPTS) {
                stop("Android трижды отклонил отправку свайпа. Поле не менял; проверь, не перекрывает ли игру другое окно.")
            } else {
                lastProcessedFrameId = BoardRecognizer.latestSnapshot?.frameId ?: lastProcessedFrameId
                publishStatus("Android не принял свайп (${moveRetryCount}/$MAX_MOVE_ATTEMPTS). Жду следующий настоящий кадр и повторю расчёт.")
            }
            return
        }
        movesMade++
        AiDiagnosticLog.add("РЕШЕНИЕ: ход #$movesMade ${plan.direction.name}; оценка=${plan.score}; слияний=${simulated.merges}; прогноз=${simulated.board.cells.joinToString(",") { it?.toString() ?: "." }}")
        appContext.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE).edit()
            .putInt("autoplay_moves", movesMade)
            .putString("autoplay_last_direction", plan.direction.name)
            .putString("autoplay_predicted_board", simulated.board.cells.joinToString(",") { it?.toString() ?: "." })
            .apply()
        val prefs = appContext.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)
        val plannerMs = prefs.getLong("last_planner_duration_ms", 0L)
        val visionMs = prefs.getLong("last_frame_analysis_ms", 0L)
        publishStatus("Ход #$movesMade: ${plan.direction.name}. Слияний: ${simulated.merges}. ИИ: ${plannerMs} мс • распознавание: ${visionMs} мс. Жду фактическое поле…")
    }

    /**
     * Timeout is not proof that a direction is illegal. Do not fabricate a new
     * frame by moving lastProcessedFrameId backwards or exhaust all legal moves.
     */
    private fun handleGestureResult(direction: MoveDirection, completed: Boolean, reason: String) {
        if (!running || !waitingForMove || lastMoveDirection != direction) return
        waitingForGesture = false
        gestureDeadlineMs = 0L
        if (completed) {
            gestureCancelCount = 0
            gestureCompletedAtMs = System.currentTimeMillis()
            gestureSettleUntilMs = gestureCompletedAtMs + POST_GESTURE_SETTLE_MS
            postGestureFrameBarrierId = BoardRecognizer.latestSnapshot?.frameId ?: lastProcessedFrameId
            lastProcessedFrameId = maxOf(lastProcessedFrameId, postGestureFrameBarrierId)
            moveDeadline = gestureSettleUntilMs + MOVE_TIMEOUT_MS
            stableFingerprint = emptyList()
            stableFrames = 0
            AiDiagnosticLog.add("ЖЕСТ ПОДТВЕРЖДЁН: $direction; $reason; barrierFrame=$postGestureFrameBarrierId")
            publishStatus("Свайп $direction завершён. Жду окончания анимации и новые кадры поля…")
        } else {
            AiDiagnosticLog.add("ЖЕСТ НЕ ВЫПОЛНЕН: $direction; причина=$reason")
            waitingForMove = false
            gestureCompletedAtMs = 0L
            gestureSettleUntilMs = 0L
            postGestureFrameBarrierId = -1L
            beforeBoardState = null
            expectedBoardAfterMove = null
            pendingMerges = emptyList()
            lastMoveDirection = null
            stableFingerprint = emptyList()
            stableFrames = 0
            gestureCancelCount++
            if (gestureCancelCount >= MAX_GESTURE_CANCELS) {
                stop("Android несколько раз отменил свайп. Автоигра остановлена, чтобы не выполнять ходы вслепую.")
            } else {
                lastProcessedFrameId = BoardRecognizer.latestSnapshot?.frameId ?: lastProcessedFrameId
                publishStatus("Android не завершил свайп ($gestureCancelCount/$MAX_GESTURE_CANCELS). Пересчитываю поле и повторю безопасно.")
            }
        }
    }

    private fun recordObservedSpawnLevel(level: Int) {
        if (level < 0) return
        val prefs = appContext.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)
        val counts = (prefs.getString("observed_spawn_level_counts", "") ?: "")
            .split(",").mapNotNull { token ->
                val pair = token.split(":")
                if (pair.size != 2) null else {
                    val key = pair[0].toIntOrNull()
                    val value = pair[1].toIntOrNull()
                    if (key != null && key >= 0 && value != null && value > 0) key to value else null
                }
            }.toMap().toMutableMap()
        counts[level] = (counts[level] ?: 0) + 1
        prefs.edit().putString("observed_spawn_level_counts",
            counts.toSortedMap().entries.joinToString(",") { "${it.key}:${it.value}" }).apply()
        AiDiagnosticLog.add("НОВАЯ КРЫСА: подтверждён уровень $level; статистика появления=" +
            counts.toSortedMap().entries.joinToString(",") { "${it.key}:${it.value}" })
    }

    private fun retryOrWaitForMove() {
        val direction = lastMoveDirection
        if (rejectedBoardFingerprint != beforeFingerprint) {
            rejectedBoardFingerprint = beforeFingerprint
            rejectedDirections.clear()
            moveRetryCount = 0
        }
        if (direction != null) rejectedDirections.add(direction)
        moveRetryCount = rejectedDirections.size
        AiDiagnosticLog.add("ТАЙМАУТ: не увидел подтверждённое изменение после свайпа ${direction?.name ?: "?"}; направление исключено для текущего поля ($moveRetryCount/4); frame=${BoardRecognizer.latestSnapshot?.frameId}; frameAge=${BoardRecognizer.latestSnapshot?.capturedAtMs?.let { System.currentTimeMillis() - it }}мс")
        waitingForMove = false
        waitingForGesture = false
        gestureDeadlineMs = 0L
        gestureCompletedAtMs = 0L
        gestureSettleUntilMs = 0L
        postGestureFrameBarrierId = -1L
        beforeBoardState = null
        expectedBoardAfterMove = null
        pendingMerges = emptyList()
        lastMoveDirection = null
        stableFingerprint = emptyList()
        stableFrames = 0
        // Consume this frame. Only a genuinely new capture may trigger another plan.
        lastProcessedFrameId = BoardRecognizer.latestSnapshot?.frameId ?: lastProcessedFrameId
        if (rejectedDirections.containsAll(MoveDirection.values().toSet())) {
            stop("Проверил все четыре направления на этом поле — ни одно не подтвердило изменение. Остановился без повторения одного и того же свайпа.")
        } else {
            publishStatus("Свайв ${direction?.name ?: ""} принят Android, но поле не изменилось. Исключил это направление для текущего поля; проверяю остальные.")
        }
    }

    private fun matchesExpectedTransition(
        expected: BoardState,
        observed: List<CellObservation>,
        mergeIndices: Set<Int>
    ): Boolean = MoveTransitionVerifier.matches(expected, observed, mergeIndices, MIN_LEVEL_CONFIDENCE)

    private fun requiresRatClarification(board: List<CellObservation>): Boolean =
        board.size != 16 || board.any { cell ->
            cell.kind == CellKind.UNKNOWN ||
                (cell.kind == CellKind.OCCUPIED &&
                    (cell.level == null || cell.confidence < MIN_LEVEL_CONFIDENCE))
        }

    private fun decode(board: List<CellObservation>): BoardState? {
        if (requiresRatClarification(board)) return null
        return BoardState(board.map { cell ->
            when (cell.kind) {
                CellKind.EMPTY -> null
                CellKind.OCCUPIED -> cell.level
                CellKind.UNKNOWN -> null
            }
        })
    }

    companion object {
        private const val POLL_MS = 120L
        private const val GAME_LAUNCH_SETTLE_MS = 1400L
        private const val FOREGROUND_SWITCH_TIMEOUT_MS = 35_000L
        private const val MOVE_TIMEOUT_MS = 4200L
        private const val GESTURE_CALLBACK_TIMEOUT_MS = 1800L
        private const val POST_GESTURE_SETTLE_MS = 550L
        private const val MAX_GESTURE_CANCELS = 3
        private const val MAX_MOVE_ATTEMPTS = 3
        private const val PLANNER_WATCHDOG_MS = 8_000L
        private const val FRAME_STALE_MS = 3500L
        private const val CAPTURE_RECOVERY_TIMEOUT_MS = 10_000L
        private const val STALE_STATUS_INTERVAL_MS = 1500L
        private const val REQUIRED_STABLE_FRAMES = 2
        private const val MIN_LEVEL_CONFIDENCE = 0.25f
        private const val AUTO_CHANNEL = "brawl_autoplay"
        private const val AUTO_NOTIFICATION = 42
        private const val STOP_REQUEST = 4201
    }
}
