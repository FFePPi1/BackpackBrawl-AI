package ru.backpackbrawl.ai

import android.media.Image
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import java.util.concurrent.atomic.AtomicLong
import java.nio.ByteBuffer

enum class CellKind { EMPTY, OCCUPIED, UNKNOWN }
data class CellObservation(
    val index: Int,
    val kind: CellKind,
    val fingerprint: Long,
    val confidence: Float,
    val level: Int? = null,
    val features: List<Float> = emptyList(),
    val silhouetteMask: List<Float> = emptyList()
)

data class BoardSnapshot(
    val board: List<CellObservation>,
    val fingerprint: List<Long>,
    val frameId: Long,
    val capturedAtMs: Long
)

object BoardRecognizer {
    private const val MAX_SAMPLES_PER_LEVEL = 12
    private const val FEATURE_VERSION = 4
    private const val USER_TEMPLATE_MAX_DISTANCE = 0.34f
    private const val LEVEL_TEMPLATE_MAX_DISTANCE = 0.32f
    private const val TEMPLATE_MIN_MARGIN = 0.045f
    private const val TEMPLATE_REVISION_KEY = "rat_templates_revision"
    private val templateCacheLock = Any()
    @Volatile private var cachedTemplatesRevision = Long.MIN_VALUE
    @Volatile private var cachedRatTemplates: Map<Int, List<List<Float>>> = emptyMap()
    @Volatile private var cachedUserTemplates: Map<Int, List<List<Float>>> = emptyMap()
    @Volatile private var cachedUserSilhouetteMasks: Map<Int, List<List<Float>>> = emptyMap()
    @Volatile private var cachedBundledGuideTemplates: Map<Int, Pair<List<Float>, List<Float>>>? = null
    private val frames = AtomicLong(0)
    private val captures = AtomicLong(0)
    // Limit expensive pixel analysis to a useful cadence instead of processing every display frame.
    private var lastAnalysisAtMs = 0L
    private const val MIN_ANALYSIS_INTERVAL_MS = 110L
    @Volatile var latestFrameBitmap: Bitmap? = null
        private set
    @Volatile var latestCaptureAtMs: Long = 0L
        private set
    @Volatile var latestPreviewAtMs: Long = 0L
        private set
    @Volatile var latestCaptureWidth: Int = 0
        private set
    @Volatile var latestCaptureHeight: Int = 0
        private set
    @Volatile var latestCaptureError: String = "Кадры ещё не поступали"
        private set
    @Volatile var latestCaptureCount: Long = 0L
        private set
    @Volatile var latestAnalysisDurationMs: Long = 0L
        private set
    private val emptyCandidateFingerprints = LongArray(16)
    private val emptyCandidateFrames = IntArray(16)
    @Volatile var latestFingerprint: List<Long> = emptyList()
        private set
    @Volatile var latestBoard: List<CellObservation> = emptyList()
        private set
    @Volatile var latestFrameId: Long = 0L
        private set
    @Volatile var latestFrameAtMs: Long = 0L
        private set
    @Volatile var latestSnapshot: BoardSnapshot? = null
        private set

    /**
     * Learns the appearance of newly-created levels from the known merge result.
     * The game rules tell us which cells must contain level+1 after a settled swipe.
     */
    fun learnPredictedMerges(
        context: Context,
        mergedCells: List<Pair<Int, Int>>,
        observedBoard: List<CellObservation> = latestBoard
    ): Int {
        if (mergedCells.isEmpty()) return 0
        val current = observedBoard
        val prefs = context.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)
        val levels = (prefs.getString("rat_template_levels", "") ?: "")
            .split(",").filter { it.isNotBlank() }.toMutableSet()
        var learned = 0
        var templatesChanged = false
        for ((index, level) in mergedCells.distinct()) {
            val cell = current.getOrNull(index) ?: continue
            if (cell.kind != CellKind.OCCUPIED || cell.features.size != 40) continue
            val key = "rat_template_$level"
            val sample = cell.features.joinToString(",")
            val previous = prefs.getString(key, "") ?: ""
            // Avoid storing the same frame repeatedly as multiple identical templates.
            val savedSamples = previous.split("|").filter { it.isNotBlank() }
            if (sample !in savedSamples) {
                val updatedSamples = (savedSamples + sample).takeLast(MAX_SAMPLES_PER_LEVEL)
                prefs.edit().putString(key, updatedSamples.joinToString("|")).apply()
                learned++
                templatesChanged = true
            }
            levels.add(level.toString())
        }
        val levelString = levels.sorted().joinToString(",")
        if (prefs.getString("rat_template_levels", "") != levelString) {
            prefs.edit().putString("rat_template_levels", levelString).apply()
            templatesChanged = true
        }
        if (templatesChanged) invalidateTemplateCache(prefs)
        return learned
    }

    /**
     * Learns the deterministic expected level for occupied cells that vision mislabeled.
     * Only mismatching cells are stored, avoiding duplicate samples for already-correct rats.
     */
    fun learnPredictedBoard(
        context: Context,
        expectedBoard: BoardState,
        observedBoard: List<CellObservation> = latestBoard
    ): Int {
        if (expectedBoard.cells.size != 16 || observedBoard.size != 16 ||
            observedBoard.indices.any { observedBoard[it].index != it }) return 0
        val prefs = context.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)
        val levels = (prefs.getString("rat_template_levels", "") ?: "")
            .split(",").filter { it.isNotBlank() }.toMutableSet()
        val editor = prefs.edit()
        var learned = 0
        var changed = false
        for (index in 0 until 16) {
            val expectedLevel = expectedBoard.cells[index] ?: continue
            val cell = observedBoard[index]
            if (cell.kind != CellKind.OCCUPIED || cell.level == expectedLevel ||
                cell.features.size != 40 || cell.features.any { !it.isFinite() } ||
                cell.features.take(24).sum() !in 2.5f..3.5f) continue
            val key = "rat_template_$expectedLevel"
            val sample = cell.features.joinToString(",")
            val saved = (prefs.getString(key, "") ?: "").split("|").filter { it.isNotBlank() }
            if (sample in saved) continue
            editor.putString(key, (saved + sample).takeLast(MAX_SAMPLES_PER_LEVEL).joinToString("|"))
            levels.add(expectedLevel.toString())
            learned++
            changed = true
            AiDiagnosticLog.add(
                "АВТООБУЧЕНИЕ УРОВНЯ: клетка=${index + 1}; распознано=${cell.level ?: "?"}; " +
                    "ожидалось=$expectedLevel; confidence=${"%.2f".format(java.util.Locale.US, cell.confidence)}"
            )
        }
        if (changed) {
            editor.putString("rat_template_levels", levels.sorted().joinToString(",")).apply()
            invalidateTemplateCache(prefs)
        }
        return learned
    }

    /**
     * Manual visual labels are 0=EMPTY and 1..1000=rat levels 0..999.
     * A confirmed rat sample is stored in BOTH the user-template matcher and
     * the normal rat-level matcher. This lets it remain recognizable after a
     * swipe even when the stricter user-template distance is exceeded.
     */
    fun saveUserVisualTemplate(context: Context, features: List<Float>, label: Int, cellIndex: Int = -1, silhouetteMask: List<Float> = emptyList()): Boolean {
        // Save the exact feature vector shown in the prompt. Do not read latestBoard
        // here: capture frames continue arriving while the user is answering.
        if (features.size != 40 || label !in 0..1000 || features.any { !it.isFinite() }) return false
        // Every valid sample has three normalized color histograms (one per RGB channel).
        // Reject blank/invalid frames instead of permanently teaching an empty feature vector.
        val histogramMass = features.take(24).sum()
        if (histogramMass !in 2.5f..3.5f) return false
        val prefs = context.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)
        val sample = features.joinToString(",")
        val userKey = "user_visual_templates_$label"
        val userSamples = (prefs.getString(userKey, "") ?: "").split("|").filter { it.isNotBlank() }
        val updatedUserSamples = (userSamples.filterNot { it == sample } + sample).takeLast(MAX_SAMPLES_PER_LEVEL)

        val editor = prefs.edit().putString(userKey, updatedUserSamples.joinToString("|"))
        if (label == 0 && cellIndex in 0..15) {
            // Position-specific negative example from the user's explicit confirmation.
            val encodedEmpty = sample
            editor.putString("confirmed_empty_cell_$cellIndex", encodedEmpty)
                .putString("empty_cell_$cellIndex", encodedEmpty)
        }
        var ratSampleCount = 0
        if (label >= 1) {
            // Keep a separate outline sample as well: black silhouettes can share
            // nearly identical RGB histograms, but their foreground shapes differ.
            if (silhouetteMask.size == 64 && silhouetteMask.all { it.isFinite() }) {
                val maskKey = "user_visual_mask_templates_$label"
                val maskSamples = (prefs.getString(maskKey, "") ?: "").split("|").filter { it.isNotBlank() }
                val maskSample = silhouetteMask.joinToString(",")
                editor.putString(maskKey, (maskSamples.filterNot { it == maskSample } + maskSample)
                    .takeLast(MAX_SAMPLES_PER_LEVEL).joinToString("|"))
            }
            // UI level 0 (the brown rat) is stored as user label 1 and rat_template_0.
            // Label 0 is reserved exclusively for an explicitly confirmed EMPTY cell.
            val ratLevel = label - 1
            val ratKey = "rat_template_$ratLevel"
            val ratSamples = (prefs.getString(ratKey, "") ?: "").split("|").filter { it.isNotBlank() }
            val updatedRatSamples = (ratSamples.filterNot { it == sample } + sample).takeLast(MAX_SAMPLES_PER_LEVEL)
            val levels = (prefs.getString("rat_template_levels", "") ?: "")
                .split(",").filter { it.isNotBlank() }.toMutableSet()
            levels.add(ratLevel.toString())
            editor.putString(ratKey, updatedRatSamples.joinToString("|"))
                .putString("rat_template_levels", levels.sorted().joinToString(","))
            ratSampleCount = updatedRatSamples.size
        }
        editor.apply()
        invalidateTemplateCache(prefs)
        AiDiagnosticLog.add(
            "ОБУЧЕНИЕ сохранено: cell=${if (cellIndex >= 0) cellIndex + 1 else "?"}; " +
                if (label == 0) "метка=ПУСТО" else "метка крысы: UI level=${label - 1}; internal rat level=${label - 1}; userSamples=${userSamples.size}->${updatedUserSamples.size}; ratSamples=$ratSampleCount"
        )
        return true
    }

    /**
     * Clears all learned rat appearance samples while preserving the 4x4 board calibration.
     * This includes both automatically learned merge/spawn samples and manually confirmed labels.
     */
    fun resetRatLearning(context: Context): Int {
        val prefs = context.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)
        val editor = prefs.edit()
        val keys = prefs.all.keys.filter { key ->
            key == "rat_template_levels" ||
                key.startsWith("rat_template_") ||
                key.startsWith("user_visual_templates_") ||
                key.startsWith("user_visual_mask_templates_") ||
                key == "guide_templates_seen" ||
                key == "guide_levels_seen" ||
                key == "unmatched_rat_cells"
        }
        keys.forEach { editor.remove(it) }
        editor.apply()
        invalidateTemplateCache(prefs)
        return keys.count { it.startsWith("user_visual_templates_") || it.startsWith("rat_template_") && it != "rat_template_levels" }
    }

    fun userTemplateCounts(context: Context): Map<Int, Int> {
        val prefs = context.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)
        return prefs.all.keys.mapNotNull { key ->
            val label = key.removePrefix("user_visual_templates_").toIntOrNull()
                ?.takeIf { key.startsWith("user_visual_templates_") && it in 0..1000 } ?: return@mapNotNull null
            val count = (prefs.getString(key, "") ?: "").split("|").count { it.isNotBlank() }
            if (count > 0) label to count else null
        }.toMap()
    }

    fun deleteUserTemplate(context: Context, label: Int, sampleIndex: Int): Boolean {
        if (label !in 0..1000 || sampleIndex < 0) return false
        val prefs = context.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)
        val key = "user_visual_templates_$label"
        val samples = (prefs.getString(key, "") ?: "").split("|").filter { it.isNotBlank() }.toMutableList()
        if (sampleIndex !in samples.indices) return false
        val removedSample = samples.removeAt(sampleIndex)
        // A manual rat label is mirrored into rat_template_(label-1). Remove the
        // exact same feature vector there too, otherwise "delete" leaves the rat
        // active in the normal matcher and it can keep being recognized from memory.
        val editor = prefs.edit().putString(key, samples.joinToString("|"))
        if (label >= 1) {
            val ratKey = "rat_template_${label - 1}"
            val ratSamples = (prefs.getString(ratKey, "") ?: "").split("|").filter { it.isNotBlank() }
            editor.putString(ratKey, ratSamples.filterNot { it == removedSample }.joinToString("|"))
            val maskKey = "user_visual_mask_templates_$label"
            val masks = (prefs.getString(maskKey, "") ?: "").split("|").filter { it.isNotBlank() }
            // Mask and color samples are aligned when their counts match. For older
            // data with different counts, clear the masks for this class rather than
            // leave a deleted sample active through the silhouette matcher.
            if (masks.size == samples.size + 1) {
                editor.putString(maskKey, masks.filterIndexed { index, _ -> index != sampleIndex }.joinToString("|"))
            } else {
                editor.remove(maskKey)
            }
        }
        editor.apply()
        invalidateTemplateCache(prefs)
        return true
    }

    fun deleteUserTemplates(context: Context, label: Int): Boolean {
        if (label !in 0..1000) return false
        val prefs = context.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)
        val editor = prefs.edit().remove("user_visual_templates_$label")
            .remove("user_visual_mask_templates_$label")
        if (label >= 1) editor.remove("rat_template_${label - 1}")
        editor.apply()
        invalidateTemplateCache(prefs)
        return true
    }

    private fun loadUserVisualTemplatesUncached(prefs: android.content.SharedPreferences): Map<Int, List<List<Float>>> {
        return prefs.all.keys.mapNotNull { key ->
            if (!key.startsWith("user_visual_templates_")) return@mapNotNull null
            val label = key.removePrefix("user_visual_templates_").toIntOrNull()?.takeIf { it in 0..1000 }
                ?: return@mapNotNull null
            val samples = (prefs.getString(key, "") ?: "").split("|").mapNotNull { sample ->
                sample.split(",").mapNotNull { it.toFloatOrNull() }.takeIf { it.size == 40 }
            }
            if (samples.isEmpty()) null else label to samples
        }.toMap()
    }

    private fun loadUserSilhouetteMasksUncached(
        prefs: android.content.SharedPreferences
    ): Map<Int, List<List<Float>>> {
        return prefs.all.keys.mapNotNull { key ->
            if (!key.startsWith("user_visual_mask_templates_")) return@mapNotNull null
            val label = key.removePrefix("user_visual_mask_templates_").toIntOrNull()
                ?.takeIf { it in 1..1000 } ?: return@mapNotNull null
            val samples = (prefs.getString(key, "") ?: "").split("|").mapNotNull { sample ->
                sample.split(",").mapNotNull { it.toFloatOrNull() }.takeIf { it.size == 64 }
            }
            if (samples.isEmpty()) null else label to samples
        }.toMap()
    }

    private fun matchUserSilhouetteMask(
        mask: List<Float>,
        templates: Map<Int, List<List<Float>>>
    ): Pair<Int, Float>? {
        if (mask.size != 64 || templates.isEmpty()) return null
        val ranked = templates.mapNotNull { (label, samples) ->
            val distance = samples.minOfOrNull { silhouetteMaskDistance(mask, it) } ?: return@mapNotNull null
            label to distance
        }.sortedBy { it.second }
        val best = ranked.firstOrNull() ?: return null
        val second = ranked.getOrNull(1)?.second ?: Float.MAX_VALUE
        if (best.second > 0.48f || second - best.second < 0.06f) return null
        return best.first to (1f - best.second / 0.48f).coerceIn(0f, 1f)
    }

    private fun matchUserVisualTemplate(templates: Map<Int, List<List<Float>>>, features: List<Float>, cellIndex: Int = -1): Pair<Int, Float>? {
        if (features.size != 40 || templates.isEmpty()) return null
        var bestLabel = -1
        var bestDistance = Float.MAX_VALUE
        var secondDistance = Float.MAX_VALUE
        for ((label, samples) in templates) {
            var labelDistance = Float.MAX_VALUE
            for (sample in samples) {
                // Color alone made one brown-rat sample match unrelated rats.
                // Include the 4x4 spatial luminance descriptor as well.
                val distance = featureDistance(features, sample)
                if (distance < labelDistance) labelDistance = distance
            }
            if (labelDistance < bestDistance) {
                secondDistance = bestDistance
                bestDistance = labelDistance
                bestLabel = label
            } else if (labelDistance < secondDistance) {
                secondDistance = labelDistance
            }
        }
        // A manually labelled sample is a narrow visual class, not a wildcard.
        // Keep the conservative threshold, but record why a saved class was rejected.
        val margin = if (secondDistance < Float.MAX_VALUE) secondDistance - bestDistance else Float.MAX_VALUE
        // Weak matches must not be promoted to high-confidence rat levels.
        val visualConfidence = (1f - bestDistance / USER_TEMPLATE_MAX_DISTANCE).coerceIn(0f, 1f)
        val reason = when {
            bestLabel < 0 -> "no_templates"
            bestDistance > USER_TEMPLATE_MAX_DISTANCE -> "distance_over_limit"
            visualConfidence < 0.25f -> "confidence_below_minimum"
            margin < TEMPLATE_MIN_MARGIN -> "ambiguous_margin"
            else -> "matched"
        }
        if (cellIndex >= 0 && latestCaptureCount % 10L == 0L) {
            val counts = templates.toSortedMap().entries.joinToString(",") { "${it.key}:${it.value.size}" }
            AiDiagnosticLog.add("ШАБЛОНЫ cell=${cellIndex + 1}: levels={$counts}; best=$bestLabel dist=${"%.4f".format(java.util.Locale.US, bestDistance)} second=${if (secondDistance == Float.MAX_VALUE) "none" else "%.4f".format(java.util.Locale.US, secondDistance)} margin=${if (margin == Float.MAX_VALUE) "none" else "%.4f".format(java.util.Locale.US, margin)} limit=$USER_TEMPLATE_MAX_DISTANCE minMargin=$TEMPLATE_MIN_MARGIN result=$reason")
        }
        if (reason != "matched") return null
        return bestLabel to bestDistance
    }

    internal fun matchUserVisualTemplateForTest(
        templates: Map<Int, List<List<Float>>>,
        features: List<Float>
    ): Pair<Int, Float>? = matchUserVisualTemplate(templates, features)

    fun recordCaptureFailure(message: String) {
        latestCaptureError = message
    }

    fun observe(image: Image) {
        latestCaptureCount = captures.incrementAndGet()
        latestCaptureAtMs = System.currentTimeMillis()
        if (latestCaptureAtMs - lastAnalysisAtMs < MIN_ANALYSIS_INTERVAL_MS) return
        lastAnalysisAtMs = latestCaptureAtMs
        val analysisStartedAtNs = System.nanoTime()
        latestCaptureWidth = image.width
        latestCaptureHeight = image.height
        latestCaptureError = "Кадр получен"
        val ctx = AppContext.instance ?: run {
            latestCaptureError = "Кадр есть, но AppContext недоступен"
            return
        }
        val prefs = ctx.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)
        ensureFeatureVersion(prefs)
        val selectedGame = prefs.getString("game_package", null)
        // Keep the diagnostic preview from the selected game, not from the bot screen
        // after the user returns here to inspect it.
        val isSelectedGameForeground = !selectedGame.isNullOrBlank() &&
            GameAccessibilityService.foregroundPackageName == selectedGame
        if (!isSelectedGameForeground) {
            // Do not overwrite the last recognized game board with the bot/launcher screen.
            latestCaptureError = "Кадр получен вне игры; сохранено последнее игровое поле"
            return
        }
        // Full-screen preview is diagnostic only. Building it on every display frame
        // starves the recognizer/controller on mid-range phones; refresh it at most twice per second.
        if (latestCaptureAtMs - latestPreviewAtMs >= 1800L || latestFrameBitmap == null) {
            try {
                latestFrameBitmap = makeDiagnosticPreview(image)
                latestPreviewAtMs = latestCaptureAtMs
            } catch (error: Exception) {
                latestCaptureError = "Ошибка подготовки снимка: ${error.message ?: error.javaClass.simpleName}"
            }
        }
        val raw = prefs.getString("grid_points", null) ?: return
        val pts = raw.split(";").mapNotNull { s ->
            s.split(",").takeIf { it.size == 2 }?.let {
                it[0].toFloatOrNull()?.let { x -> it[1].toFloatOrNull()?.let { y -> x to y } }
            }
        }
        if (pts.size != 16) {
            latestCaptureError = "Кадр есть, но распознано точек: ${pts.size}/16. Повтори разметку и проверь сохранение."
            return
        }
        if (image.planes.isEmpty()) {
            latestCaptureError = "Кадр получен без доступных pixel planes"
            return
        }
        latestCaptureError = "Кадр и 16 точек получены; анализирую клетки"
        val plane = image.planes[0]
        val pixels = plane.buffer.slice()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        // Saved coordinates are user taps, not guaranteed cell centers.
        // Fit a regular 4x4 lattice so per-cell click offsets do not shift sampling.
        val grid = fitGridGeometry(pts)
        val xs = grid.centers.map { it.first }
        val ys = grid.centers.map { it.second }
        val cellW = grid.cellW
        val cellH = grid.cellH
        if (latestCaptureCount % 10L == 0L) {
            val residuals = pts.indices.map { index ->
                val dx = pts[index].first - grid.centers[index].first
                val dy = pts[index].second - grid.centers[index].second
                kotlin.math.sqrt(dx * dx + dy * dy)
            }
            AiDiagnosticLog.add("СЕТКА: fitted cell=" + "%.1f".format(java.util.Locale.US, cellW) + "x" + "%.1f".format(java.util.Locale.US, cellH) + "px; tapResidual avg=" + "%.1f".format(java.util.Locale.US, residuals.average()) + " max=" + "%.1f".format(java.util.Locale.US, residuals.maxOrNull() ?: 0f) + "px")
        }
        val templates = loadTemplates(prefs).toMutableMap()
        // Seed all 17 evolution stages, including the locked black silhouettes.
        // The bundled guide image is stable even when the in-game guide only shows
        // the first ten stages or the later stages are still locked.
        val bundledGuideTemplates = loadBundledGuideTemplates(ctx)
        bundledGuideTemplates.forEach { (level, descriptor) ->
            templates[level] = listOf(descriptor.first) + (templates[level] ?: emptyList())
        }
        val bundledSilhouetteMasks = bundledGuideTemplates
            .filterKeys { it >= 9 }
            .mapValues { it.value.second }
        // Decode persisted user samples once per frame, not once for every board cell.
        val userTemplates = cachedUserVisualTemplates(prefs)
        val guideTemplates = loadGuideTemplates(pixels, image.width, image.height, rowStride, pixelStride, xs, ys, cellW, cellH)
        guideTemplates.forEach { (level, features) ->
            templates[level] = listOf(features) + (templates[level] ?: emptyList())
        }
        val observations = pts.mapIndexed { index, (x, y) ->
            val rawSample = sampleCell(pixels, image.width, image.height, rowStride, pixelStride, x, y, cellW, cellH)
            val sample = refineAgainstEmptyBaseline(prefs, index, rawSample)
            if (latestCaptureCount % 10L == 0L) {
                val rawConfidence = "%.2f".format(java.util.Locale.US, rawSample.confidence)
                val refinedConfidence = "%.2f".format(java.util.Locale.US, sample.confidence)
                AiDiagnosticLog.add("КЛЕТКА cell=" + (index + 1) + ": raw=" + rawSample.kind + "/" + rawConfidence + " refined=" + sample.kind + "/" + refinedConfidence + " fg=" + sample.foregroundCount + " component=" + sample.largestForegroundComponent)
            }
            val isDarkSilhouette = isDarkRatAppearance(sample.features) &&
                sample.foregroundCount >= 3 && sample.largestForegroundComponent >= 2
            val userSilhouetteMatch = if (isDarkSilhouette) {
                matchUserSilhouetteMask(sample.silhouetteMask, cachedUserSilhouetteMasks)
                    ?.let { (label, confidence) -> (label - 1) to confidence }
            } else null
            // Always evaluate the color sample too. A weak outline match used to block
            // a strong manually learned color match, causing the same rat to be queried
            // again and again even though the user had already taught it.
            val userMatch = matchUserVisualTemplate(userTemplates, sample.features, index)
            val normalMatch = matchLevel(sample.features, templates)
            val confidentUserSilhouette = userSilhouetteMatch?.takeIf { it.second >= 0.25f }
            val confidentUserColor = userMatch?.takeIf { it.second >= 0.25f }
                ?.let { (label, confidence) -> (label - 1) to confidence }
            val bundledSilhouette = if (confidentUserSilhouette == null)
                matchBundledSilhouette(sample.silhouetteMask, bundledSilhouetteMasks)
                    ?.takeIf { it.second >= 0.25f }
            else null
            // For dark silhouettes, prefer a confident user outline, then a confident
            // user color match, then the bundled outline. Weak mask matches never win.
            val matched = when {
                isDarkSilhouette && confidentUserSilhouette != null -> confidentUserSilhouette
                isDarkSilhouette && confidentUserColor != null -> confidentUserColor
                isDarkSilhouette && bundledSilhouette != null -> bundledSilhouette
                // Without a confident outline/color match, only trust a very strong
                // known-stage match. Otherwise ask once rather than guessing.
                isDarkSilhouette && normalMatch != null && normalMatch.first < 9 &&
                    normalMatch.second >= 0.80f -> normalMatch
                isDarkSilhouette -> null
                else -> normalMatch
            }
            if (isDarkSilhouette && latestCaptureCount % 10L == 0L) {
                AiDiagnosticLog.add(
                    "СИЛУЭТ cell=${index + 1}; maskMass=${"%.2f".format(java.util.Locale.US, sample.silhouetteMask.sum())}; " +
                        "match=${(confidentUserSilhouette ?: confidentUserColor ?: bundledSilhouette)?.first ?: "неоднозначно"}; " +
                        "confidence=${"%.2f".format(java.util.Locale.US, (confidentUserSilhouette ?: confidentUserColor ?: bundledSilhouette)?.second ?: 0f)}"
                )
            }
            // Prefer the closer visual example. A newly learned deterministic post-swipe
            // sample must be able to correct an older, broader manual visual match.
            val userDistance = userMatch?.second ?: Float.MAX_VALUE
            val levelDistance = matched?.let { (1f - it.second).coerceAtLeast(0f) * LEVEL_TEMPLATE_MAX_DISTANCE }
                ?: Float.MAX_VALUE
            if (userMatch != null && userDistance <= levelDistance) {
                val label = userMatch.first
                val kind = if (label == 0) CellKind.EMPTY else CellKind.OCCUPIED
                val level = if (label >= 1) label - 1 else null
                CellObservation(index, kind, fingerprint(kind, sample.features),
                    (1f - userMatch.second / USER_TEMPLATE_MAX_DISTANCE).coerceIn(0f, 1f), level, sample.features,
                    sample.silhouetteMask)
            } else {
                val finalKind = if (matched != null || isDarkSilhouette) CellKind.OCCUPIED else sample.kind
                val finalFingerprint = if (matched != null) fingerprint(CellKind.OCCUPIED, sample.features) else sample.fingerprint
                CellObservation(index, finalKind, finalFingerprint, matched?.second ?: sample.confidence,
                    matched?.first, sample.features, sample.silhouetteMask)
            }
        }
        // Animation changes sprite pixels every frame. Autoplay needs a logical
        // board fingerprint (cell kind + recognized level), not a raw-image hash,
        // otherwise the "3 stable frames" gate can wait forever while rats animate.
        val frameFingerprint = observations.map { cell ->
            (cell.kind.ordinal.toLong() shl 56) xor
                ((cell.level?.toLong() ?: -1L) and 0x00FFFFFFFFFFFFFFL)
        }
        val frameNumber = frames.incrementAndGet()
        val capturedAt = System.currentTimeMillis()
        latestBoard = observations
        latestFingerprint = frameFingerprint
        latestFrameId = frameNumber
        latestFrameAtMs = capturedAt
        // Publish the frame as one immutable snapshot so the controller never mixes data from adjacent frames.
        latestSnapshot = BoardSnapshot(observations, frameFingerprint, frameNumber, capturedAt)
        latestAnalysisDurationMs = ((System.nanoTime() - analysisStartedAtNs) / 1_000_000L).coerceAtLeast(0L)
        prefs.edit().putLong("frames_seen", frameNumber)
            .putLong("last_frame_analysis_ms", latestAnalysisDurationMs)
            .putInt("empty_cells", observations.count { it.kind == CellKind.EMPTY })
            .putInt("occupied_cells", observations.count { it.kind == CellKind.OCCUPIED })
            .putInt("unknown_cells", observations.count { it.kind == CellKind.UNKNOWN })
            .putInt("recognized_levels", observations.count { it.level != null && it.confidence >= 0.25f })
            .putString("recognized_board_matrix", observations.chunked(4).joinToString("/") { row ->
                row.joinToString(",") { cell ->
                    when (cell.kind) {
                        CellKind.EMPTY -> "."
                        CellKind.UNKNOWN -> "?"
                        CellKind.OCCUPIED -> cell.level?.toString() ?: "!"
                    }
                }
            })
            .putInt("guide_templates_seen", guideTemplates.size)
            .putString("guide_levels_seen", guideTemplates.keys.sorted().joinToString(","))
            .putString("unmatched_rat_cells", observations.filter { it.kind == CellKind.OCCUPIED && it.level == null }.map { it.index + 1 }.joinToString(","))
            .apply()
    }

    /**
     * Keeps a small live preview for diagnostics without retaining full-resolution frames.
     * The preview is independent from grid calibration, so it also works when points are missing.
     */
    private fun makeDiagnosticPreview(image: Image): Bitmap {
        val plane = image.planes.firstOrNull() ?: throw IllegalStateException("Нет плоскости изображения")
        val scale = maxOf(1, kotlin.math.ceil(maxOf(image.width / 420f, image.height / 900f)).toInt())
        val outWidth = (image.width + scale - 1) / scale
        val outHeight = (image.height + scale - 1) / scale
        val pixels = IntArray(outWidth * outHeight)
        val buffer = plane.buffer.duplicate()
        for (y in 0 until outHeight) for (x in 0 until outWidth) {
            val sx = (x * scale).coerceAtMost(image.width - 1)
            val sy = (y * scale).coerceAtMost(image.height - 1)
            val offset = sy * plane.rowStride + sx * plane.pixelStride
            if (offset + 3 >= buffer.limit()) continue
            val red = buffer.get(offset).toInt() and 0xff
            val green = buffer.get(offset + 1).toInt() and 0xff
            val blue = buffer.get(offset + 2).toInt() and 0xff
            val alpha = buffer.get(offset + 3).toInt() and 0xff
            pixels[y * outWidth + x] = Color.argb(alpha, red, green, blue)
        }
        return Bitmap.createBitmap(pixels, outWidth, outHeight, Bitmap.Config.ARGB_8888)
    }

    private data class GridGeometry(
        val centers: List<Pair<Float, Float>>,
        val cellW: Float,
        val cellH: Float
    )

    /**
     * Least-squares fit of x/y coordinates to a regular row-major 4x4 grid.
     * Each saved point may be anywhere inside its tile; fitting all 16 points
     * estimates the grid centers and rejects individual tap offsets.
     */
    private fun fitGridGeometry(points: List<Pair<Float, Float>>): GridGeometry {
        val meanX = points.map { it.first }.average().toFloat()
        val meanY = points.map { it.second }.average().toFloat()
        var colX = 0f; var rowX = 0f
        var colY = 0f; var rowY = 0f
        for (index in 0 until 16) {
            val column = (index % 4) - 1.5f
            val row = (index / 4) - 1.5f
            colX += column * (points[index].first - meanX)
            rowX += row * (points[index].first - meanX)
            colY += column * (points[index].second - meanY)
            rowY += row * (points[index].second - meanY)
        }
        // Sum of squared centered row/column coordinates is 20 for a 4x4 grid.
        colX /= 20f; rowX /= 20f
        colY /= 20f; rowY /= 20f
        val centers = (0 until 16).map { index ->
            val column = (index % 4) - 1.5f
            val row = (index / 4) - 1.5f
            (meanX + column * colX + row * rowX) to
                (meanY + column * colY + row * rowY)
        }
        val cellW = kotlin.math.sqrt(colX * colX + colY * colY).coerceAtLeast(1f)
        val cellH = kotlin.math.sqrt(rowX * rowX + rowY * rowY).coerceAtLeast(1f)
        return GridGeometry(centers, cellW, cellH)
    }

    private data class Sample(
        val kind: CellKind,
        val fingerprint: Long,
        val confidence: Float,
        val features: List<Float>,
        val foregroundCount: Int = 0,
        val largestForegroundComponent: Int = 0,
        val silhouetteMask: List<Float> = emptyList()
    )

    private fun sampleCell(pixels: ByteBuffer, imageWidth: Int, imageHeight: Int, rowStride: Int, pixelStride: Int, cx: Float, cy: Float, w: Float, h: Float): Sample {
        var sum = 0.0
        var sumSq = 0.0
        var minL = 255
        var maxL = 0
        val histogram = FloatArray(24)
        val luminanceSamples = FloatArray(64)
        val redSamples = IntArray(64)
        val greenSamples = IntArray(64)
        val blueSamples = IntArray(64)
        var validSamples = 0
        for (gy in 0..7) for (gx in 0..7) {
            val x = (cx + (gx - 3.5f) * w * 0.085f).toInt().coerceIn(0, imageWidth - 1)
            val y = (cy + (gy - 3.5f) * h * 0.085f).toInt().coerceIn(0, imageHeight - 1)
            val offset = y * rowStride + x * pixelStride
            if (offset < 0 || offset + 2 >= pixels.limit()) continue
            // Read only the sampled RGBA_8888 bytes; do not copy or bitmap the full display.
            val red = pixels.get(offset).toInt() and 0xff
            val green = pixels.get(offset + 1).toInt() and 0xff
            val blue = pixels.get(offset + 2).toInt() and 0xff
            validSamples++
            val l = (red * 30 + green * 59 + blue * 11) / 100
            val sampleIndex = gy * 8 + gx
            luminanceSamples[sampleIndex] = l / 255f
            redSamples[sampleIndex] = red
            greenSamples[sampleIndex] = green
            blueSamples[sampleIndex] = blue
            sum += l
            sumSq += l.toDouble() * l
            minL = minOf(minL, l); maxL = maxOf(maxL, l)
        }
        if (validSamples != 64) {
            val unknownFeatures = List(40) { 0f }
            return Sample(CellKind.UNKNOWN, fingerprint(CellKind.UNKNOWN, unknownFeatures), 0f, unknownFeatures)
        }
        val mean = sum / 64.0
        val variance = (sumSq / 64.0) - mean * mean
        val contrast = maxL - minL
        // Occupancy is finalized below using a local sprite-vs-tile mask.
        var kind = CellKind.UNKNOWN
        var confidence = 0f
        // Remove the flat tile/background color before building the rat descriptor.
        // The same sprite appears on a light board tile and on the dark evolution strip.
        val edgeColors = (0 until 64).filter { index ->
            val x = index % 8; val y = index / 8
            x == 0 || x == 7 || y == 0 || y == 7
        }
        fun median(values: List<Int>): Int = values.sorted().let { it[it.size / 2] }
        val bgR = median(edgeColors.map { redSamples[it] })
        val bgG = median(edgeColors.map { greenSamples[it] })
        val bgB = median(edgeColors.map { blueSamples[it] })
        val foreground = BooleanArray(64)
        var foregroundCount = 0
        for (i in 0 until 64) {
            val dr = redSamples[i] - bgR
            val dg = greenSamples[i] - bgG
            val db = blueSamples[i] - bgB
            val distance = kotlin.math.sqrt((dr * dr + dg * dg + db * db).toFloat())
            if (distance >= 20f) {
                foreground[i] = true
                foregroundCount++
            }
        }
        // Empty cells have no foreground; retaining all pixels keeps their per-cell
        // baseline stable, while rat templates are normalized over sprite pixels only.
        val useForeground = foregroundCount >= 4
        // Count the largest 8-connected foreground cluster. Tile grain and
        // anti-aliasing usually form isolated specks; even a low-contrast gray
        // rat forms a compact connected silhouette.
        val visited = BooleanArray(64)
        var largestComponent = 0
        for (start in 0 until 64) {
            if (!foreground[start] || visited[start]) continue
            var componentSize = 0
            val queue = IntArray(64)
            var head = 0
            var tail = 0
            queue[tail++] = start
            visited[start] = true
            while (head < tail) {
                val current = queue[head++]
                componentSize++
                val px = current % 8
                val py = current / 8
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = px + dx
                    val ny = py + dy
                    if (nx !in 0..7 || ny !in 0..7) continue
                    val next = ny * 8 + nx
                    if (foreground[next] && !visited[next]) {
                        visited[next] = true
                        queue[tail++] = next
                    }
                }
            }
            largestComponent = maxOf(largestComponent, componentSize)
        }
        // Do not infer occupancy from the tile's average brightness.
        // Empty board slots can be bright on some themes/scales, and the old
        // mean > 92 shortcut classified an entire bright empty tile as a rat.
        // Occupancy must be supported by a connected foreground sprite shape.
        when {
            foregroundCount >= 9 && largestComponent >= 5 -> {
                kind = CellKind.OCCUPIED
                confidence = (0.60f + (maxOf(foregroundCount, largestComponent) - 5) / 32f).coerceIn(0.60f, 0.95f)
            }
            foregroundCount in 4..8 && largestComponent >= 3 -> {
                kind = CellKind.OCCUPIED
                confidence = 0.62f
            }
            foregroundCount <= 8 && largestComponent <= 2 -> {
                kind = CellKind.EMPTY
                confidence = 0.78f
            }
            variance < 75.0 && contrast < 55 -> {
                kind = CellKind.EMPTY
                confidence = 0.58f
            }
            variance > 190.0 || contrast > 70 -> {
                kind = CellKind.UNKNOWN
                confidence = 0f
            }
            else -> {
                kind = CellKind.UNKNOWN
                confidence = 0f
            }
        }
        val histogramCount = if (useForeground) foregroundCount.toFloat() else 64f
        for (i in 0 until 64) {
            if (useForeground && !foreground[i]) continue
            histogram[(redSamples[i] * 8 / 256).coerceIn(0,7)]++
            histogram[8 + (greenSamples[i] * 8 / 256).coerceIn(0,7)]++
            histogram[16 + (blueSamples[i] * 8 / 256).coerceIn(0,7)]++
        }
        // Keep a spatial descriptor for diagnostics, but visual identity matching
        // below uses the position-independent color histogram. A rat can move anywhere
        // inside its tile after a swipe without becoming a new class.
        val spatial = ArrayList<Float>(16)
        for (gy in 0..3) for (gx in 0..3) {
            var local = 0f
            var count = 0
            for (dy in 0..1) for (dx in 0..1) {
                val index = (gy * 2 + dy) * 8 + gx * 2 + dx
                if (!useForeground || foreground[index]) {
                    local += luminanceSamples[index]
                    count++
                }
            }
            spatial.add(if (count == 0) 0f else local / count)
        }
        val features = histogram.map { it / histogramCount } + spatial
        val silhouetteMask = foreground.map { if (it) 1f else 0f }
        return Sample(kind, fingerprint(kind, features), confidence, features, foregroundCount, largestComponent, silhouetteMask)
    }

    /**
     * Learns a quiet empty-cell appearance per board position and uses it to
     * distinguish an empty slot from a visually textured rat sprite.
     */
    private fun refineAgainstEmptyBaseline(
        prefs: android.content.SharedPreferences,
        index: Int,
        sample: Sample
    ): Sample {
        if (sample.features.size != 40) return sample

        // Explicitly confirmed empty samples are position-specific and take priority.
        val confirmed = prefs.getString("confirmed_empty_cell_$index", null)
        if (!confirmed.isNullOrBlank()) {
            val confirmedFeatures = confirmed.split(",").mapNotNull { it.toFloatOrNull() }
            if (confirmedFeatures.size == 40) {
                val confirmedDistance = featureDistance(sample.features, confirmedFeatures)
                val hasRatSilhouette = sample.foregroundCount >= 4 && sample.largestForegroundComponent >= 3
                if (confirmedDistance <= 0.22f && !hasRatSilhouette) {
                    return Sample(CellKind.EMPTY, fingerprint(CellKind.EMPTY, sample.features),
                        (1f - confirmedDistance / 0.22f).coerceIn(0.55f, 0.99f), sample.features,
                        sample.foregroundCount, sample.largestForegroundComponent, sample.silhouetteMask)
                }
            }
        }

        val key = "empty_cell_$index"
        val stored = prefs.getString(key, null)
        if (stored.isNullOrBlank()) {
            // A dark rat must not become an empty baseline. Require an almost featureless tile.
            if (sample.kind == CellKind.EMPTY && sample.confidence >= 0.8f &&
                sample.foregroundCount <= 2 && sample.largestForegroundComponent <= 2) {
                if (emptyCandidateFingerprints[index] == sample.fingerprint) {
                    emptyCandidateFrames[index]++
                } else {
                    emptyCandidateFingerprints[index] = sample.fingerprint
                    emptyCandidateFrames[index] = 1
                }
                if (emptyCandidateFrames[index] >= 3) {
                    prefs.edit().putString(key, sample.features.joinToString(",")).apply()
                }
            } else {
                emptyCandidateFrames[index] = 0
            }
            return sample
        }
        val baseline = stored.split(",").mapNotNull { it.toFloatOrNull() }
        if (baseline.size != 40) return sample
        val distance = featureDistance(sample.features, baseline)
        return when {
            distance <= 0.025f -> Sample(
                CellKind.EMPTY, fingerprint(CellKind.EMPTY, sample.features), (1f - distance / 0.025f).coerceIn(0.75f, 0.98f), sample.features,
                sample.foregroundCount, sample.largestForegroundComponent, sample.silhouetteMask
            )
            // A changed baseline alone is not evidence of an occupied tile.
            distance >= 0.07f && sample.foregroundCount >= 4 && sample.largestForegroundComponent >= 3 ->
                Sample(CellKind.OCCUPIED, fingerprint(CellKind.OCCUPIED, sample.features),
                    ((distance - 0.07f) / 0.15f).coerceIn(0.55f, 0.95f), sample.features,
                    sample.foregroundCount, sample.largestForegroundComponent, sample.silhouetteMask)
            else -> sample
        }
    }

    private fun featureDistance(a: List<Float>, b: List<Float>): Float {
        if (a.size != 40 || b.size != 40) return Float.MAX_VALUE

        // The first 24 values are three independent, normalized RGB histograms.
        // Average the chi-square distance per channel; the old raw sum made
        // otherwise similar samples from different tiles exceed the tiny cutoff.
        var colorDistance = 0f
        for (i in 0 until 24) {
            val x = a[i]
            val y = b[i]
            colorDistance += (x - y) * (x - y) / (x + y + 0.0001f)
        }
        colorDistance /= 3f

        // The final 16 values describe a 4x4 luminance grid. A rat can shift
        // inside its tile after a swipe/animation, so compare small translations
        // and keep the best alignment instead of treating its screen position as
        // part of its identity. Out-of-grid values remain zero and are penalized.
        var bestShapeDistance = Float.MAX_VALUE
        for (shiftY in -1..1) for (shiftX in -1..1) {
            var shapeDistance = 0f
            var shapeWeight = 0f
            // Include the translated template's spill outside the 4x4 grid;
            // otherwise a shift toward an edge could hide unmatched silhouette bins.
            for (y in -1..4) for (x in -1..4) {
                val source = if (x in 0..3 && y in 0..3) a[24 + y * 4 + x] else 0f
                val otherX = x - shiftX
                val otherY = y - shiftY
                val target = if (otherX in 0..3 && otherY in 0..3) {
                    b[24 + otherY * 4 + otherX]
                } else 0f
                val delta = source - target
                shapeDistance += delta * delta
                shapeWeight += maxOf(source, target)
            }
            val normalized = shapeDistance / maxOf(0.35f, shapeWeight / 4f)
            if (normalized < bestShapeDistance) bestShapeDistance = normalized
        }
        return colorDistance + bestShapeDistance * 0.22f
    }

    /**
     * Stable per-cell signature from quantized color and spatial features.
     * Unlike the old single brightness threshold hash, this notices changes in rat identity.
     */
    private fun fingerprint(kind: CellKind, features: List<Float>): Long {
        var hash = -3750763034362895579L // FNV-1a 64-bit offset basis
        fun mix(value: Int) {
            hash = hash xor (value.toLong() and 0xffL)
            hash *= 1099511628211L
        }
        mix(kind.ordinal)
        for (value in features) mix((value.coerceIn(0f, 1f) * 31f).toInt())
        return hash
    }

    private fun ensureFeatureVersion(prefs: android.content.SharedPreferences) {
        if (prefs.getInt("vision_feature_version", 0) == FEATURE_VERSION) return
        val previousVersion = prefs.getInt("vision_feature_version", 0)
        val preservedUserCounts = prefs.all.keys.filter { it.startsWith("user_visual_templates_") }.sorted().joinToString(",")
        AiDiagnosticLog.add("VISION_VERSION: $previousVersion -> $FEATURE_VERSION; userTemplates preserved=$preservedUserCounts")
        val oldLevels = (prefs.getString("rat_template_levels", "") ?: "")
            .split(",").mapNotNull { it.toIntOrNull() }
        val edit = prefs.edit().remove("rat_template_levels")
        oldLevels.forEach { edit.remove("rat_template_$it") }
        for (index in 0 until 16) edit.remove("empty_cell_$index")
        edit.putInt("vision_feature_version", FEATURE_VERSION).apply()
        invalidateTemplateCache(prefs)
    }

    /**
     * The in-game evolution guide is two rows of five sprites, ordered 0..4
     * on the first row and 5..9 on the second. Sample both rows; the old
     * single-row offset landed between them and could label the wrong sprite.
     * Coordinates are derived from the one-time 4x4 calibration.
     */
    private fun loadGuideTemplates(
        pixels: ByteBuffer,
        imageWidth: Int,
        imageHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        xs: List<Float>,
        ys: List<Float>,
        cellW: Float,
        cellH: Float
    ): Map<Int, List<Float>> {
        if (xs.size != 16 || ys.size != 16 || cellW <= 0f || cellH <= 0f) return emptyMap()
        val boardLeft = xs.min() - cellW * 0.5f
        val boardBottom = ys.max() + cellH * 0.5f
        val firstX = boardLeft + cellW * 0.42f
        val columnStep = cellW * 0.62f
        val firstRowY = boardBottom + cellH * 0.98f
        val rowStep = cellH * 0.52f
        val guideW = cellW * 0.62f
        val guideH = cellH * 0.68f
        val result = LinkedHashMap<Int, List<Float>>()
        for (row in 0..1) for (column in 0..4) {
            val cx = firstX + column * columnStep
            val cy = firstRowY + row * rowStep
            if (cx - guideW * 0.46f < 0f || cx + guideW * 0.46f >= imageWidth ||
                cy - guideH * 0.46f < 0f || cy + guideH * 0.46f >= imageHeight) continue
            val sample = sampleCell(pixels, imageWidth, imageHeight, rowStride, pixelStride, cx, cy, guideW, guideH)
            if (sample.largestForegroundComponent >= 2 && sample.features.size == 40) {
                result[row * 5 + column] = sample.features
            }
        }
        return result
    }

    /**
     * Extracts all 17 rat stages from the bundled evolution-guide screenshot.
     * The guide shows four sprites per row for four rows, then the final stage.
     * Normalized coordinates keep the crops valid if the asset is recompressed
     * or its resolution changes. These templates include the black locked forms.
     */
    private fun loadBundledGuideTemplates(context: Context): Map<Int, Pair<List<Float>, List<Float>>> {
        cachedBundledGuideTemplates?.let { return it }
        synchronized(templateCacheLock) {
            cachedBundledGuideTemplates?.let { return it }
            val bitmap = try {
                context.assets.open("rat_guide_full.jpg").use { BitmapFactory.decodeStream(it) }
            } catch (error: Exception) {
                AiDiagnosticLog.add("ВСТРОЕННЫЙ СПРАВОЧНИК КРЫС: не удалось открыть asset: ${error.message}")
                null
            }
            if (bitmap == null) {
                cachedBundledGuideTemplates = emptyMap()
                return emptyMap()
            }
            try {
                // Coordinates measured against the 819x1792 reference screenshot.
                // Each crop is centered on the sprite and excludes the adjacent arrow.
                val columns = floatArrayOf(193f, 310f, 430f, 548f)
                val rows = floatArrayOf(430f, 514f, 606f, 697f)
                val result = LinkedHashMap<Int, Pair<List<Float>, List<Float>>>()
                var level = 0
                for (y in rows) for (x in columns) {
                    val features = sampleBitmapFeatures(
                        bitmap,
                        x / 819f * bitmap.width,
                        y / 1792f * bitmap.height,
                        130f / 819f * bitmap.width,
                        130f / 1792f * bitmap.height
                    )
                    if (features != null) result[level] = features
                    level++
                }
                val finalFeatures = sampleBitmapFeatures(
                    bitmap,
                    194f / 819f * bitmap.width,
                    786f / 1792f * bitmap.height,
                    130f / 819f * bitmap.width,
                    140f / 1792f * bitmap.height
                )
                if (finalFeatures != null) result[16] = finalFeatures

                // Latest evolution strip: armored brown rat is level 9,
                // electric blue rat is level 10. The locked shadow remains level 11.
                try {
                    context.assets.open("rat_guide_additions.jpg").use { input ->
                        val additions = BitmapFactory.decodeStream(input)
                        if (additions != null) {
                            try {
                                sampleBitmapFeatures(additions, 30f, 30f, 60f, 60f)
                                    ?.let { result[9] = it }
                                sampleBitmapFeatures(additions, 90f, 30f, 60f, 60f)
                                    ?.let { result[10] = it }
                            } finally {
                                additions.recycle()
                            }
                        }
                    }
                } catch (error: Exception) {
                    AiDiagnosticLog.add("ДОПОЛНЕНИЕ СПРАВОЧНИКА КРЫС: " + (error.message ?: error.javaClass.simpleName))
                }
                cachedBundledGuideTemplates = result
                AiDiagnosticLog.add(
                    "ВСТРОЕННЫЕ ШАБЛОНЫ КРЫС: загружено=${result.size}/17; " +
                        "уровни=${result.keys.sorted().joinToString(",")}"
                )
                return result
            } finally {
                bitmap.recycle()
            }
        }
    }

    /** Builds the same 40-value descriptor used for live board cells from a bitmap crop. */
    private fun sampleBitmapFeatures(
        bitmap: Bitmap,
        cx: Float,
        cy: Float,
        w: Float,
        h: Float
    ): Pair<List<Float>, List<Float>>? {
        val red = IntArray(64)
        val green = IntArray(64)
        val blue = IntArray(64)
        val luminance = FloatArray(64)
        for (gy in 0..7) for (gx in 0..7) {
            val x = (cx + (gx - 3.5f) * w * 0.085f).toInt().coerceIn(0, bitmap.width - 1)
            val y = (cy + (gy - 3.5f) * h * 0.085f).toInt().coerceIn(0, bitmap.height - 1)
            val color = bitmap.getPixel(x, y)
            val index = gy * 8 + gx
            red[index] = Color.red(color)
            green[index] = Color.green(color)
            blue[index] = Color.blue(color)
            luminance[index] = (red[index] * 30 + green[index] * 59 + blue[index] * 11) / 25500f
        }
        val edge = (0 until 64).filter { index ->
            val x = index % 8
            val y = index / 8
            x == 0 || x == 7 || y == 0 || y == 7
        }
        fun median(values: List<Int>): Int = values.sorted()[values.size / 2]
        val bgR = median(edge.map { red[it] })
        val bgG = median(edge.map { green[it] })
        val bgB = median(edge.map { blue[it] })
        val foreground = BooleanArray(64)
        var foregroundCount = 0
        for (i in 0 until 64) {
            val dr = red[i] - bgR
            val dg = green[i] - bgG
            val db = blue[i] - bgB
            if (kotlin.math.sqrt((dr * dr + dg * dg + db * db).toFloat()) >= 20f) {
                foreground[i] = true
                foregroundCount++
            }
        }
        if (foregroundCount < 3) return null
        val useForeground = foregroundCount >= 4
        val histogram = FloatArray(24)
        val denominator = if (useForeground) foregroundCount.toFloat() else 64f
        for (i in 0 until 64) {
            if (useForeground && !foreground[i]) continue
            histogram[(red[i] * 8 / 256).coerceIn(0, 7)]++
            histogram[8 + (green[i] * 8 / 256).coerceIn(0, 7)]++
            histogram[16 + (blue[i] * 8 / 256).coerceIn(0, 7)]++
        }
        val spatial = ArrayList<Float>(16)
        for (gy in 0..3) for (gx in 0..3) {
            var local = 0f
            var count = 0
            for (dy in 0..1) for (dx in 0..1) {
                val index = (gy * 2 + dy) * 8 + gx * 2 + dx
                if (!useForeground || foreground[index]) {
                    local += luminance[index]
                    count++
                }
            }
            spatial.add(if (count == 0) 0f else local / count)
        }
        val mask = foreground.map { if (it) 1f else 0f }
        return (histogram.map { it / denominator } + spatial) to mask
    }

    private fun isDarkRatAppearance(features: List<Float>): Boolean {
        if (features.size != 40) return false
        // Each RGB histogram occupies eight bins. Black sprites concentrate in bins 0-1.
        val darkMass = (0..2).map { channel ->
            features[channel * 8] + features[channel * 8 + 1]
        }.sum() / 3f
        return darkMass >= 0.72f
    }

    private fun matchBundledSilhouette(
        mask: List<Float>,
        templates: Map<Int, List<Float>>
    ): Pair<Int, Float>? {
        if (mask.size != 64 || templates.isEmpty()) return null
        val ranked = templates.mapNotNull { (level, candidate) ->
            if (candidate.size != 64) null else level to silhouetteMaskDistance(mask, candidate)
        }.sortedBy { it.second }
        val best = ranked.firstOrNull() ?: return null
        val second = ranked.getOrNull(1)?.second ?: Float.MAX_VALUE
        val margin = second - best.second
        if (best.second > 0.48f || margin < 0.06f) return null
        return best.first to (1f - best.second / 0.48f).coerceIn(0f, 1f)
    }

    private fun silhouetteMaskDistance(a: List<Float>, b: List<Float>): Float {
        if (a.size != 64 || b.size != 64) return Float.MAX_VALUE
        var best = Float.MAX_VALUE
        // IoU is tolerant of a few antialiasing/sample-position changes while
        // still distinguishing different silhouettes with similar black colors.
        for (shiftY in -1..1) for (shiftX in -1..1) {
            var intersection = 0f
            var union = 0f
            for (y in -1..8) for (x in -1..8) {
                val av = if (x in 0..7 && y in 0..7) a[y * 8 + x] else 0f
                val bx = x - shiftX
                val by = y - shiftY
                val bv = if (bx in 0..7 && by in 0..7) b[by * 8 + bx] else 0f
                intersection += minOf(av, bv)
                union += maxOf(av, bv)
            }
            val distance = if (union <= 0f) 1f else 1f - intersection / union
            best = minOf(best, distance)
        }
        return best
    }

    internal fun matchSilhouetteForTest(
        mask: List<Float>,
        templates: Map<Int, List<Float>>
    ): Pair<Int, Float>? = matchBundledSilhouette(mask, templates)

    internal fun matchLevelForTest(
        features: List<Float>,
        templates: Map<Int, List<List<Float>>>
    ): Pair<Int, Float>? = matchLevel(features, templates)

    private fun ensureTemplateCache(prefs: android.content.SharedPreferences) {
        val revision = prefs.getLong(TEMPLATE_REVISION_KEY, 0L)
        if (revision == cachedTemplatesRevision) return
        synchronized(templateCacheLock) {
            val currentRevision = prefs.getLong(TEMPLATE_REVISION_KEY, 0L)
            if (currentRevision != cachedTemplatesRevision) {
                cachedRatTemplates = loadTemplatesUncached(prefs)
                cachedUserTemplates = loadUserVisualTemplatesUncached(prefs)
                cachedUserSilhouetteMasks = loadUserSilhouetteMasksUncached(prefs)
                cachedTemplatesRevision = currentRevision
            }
        }
    }

    private fun cachedUserVisualTemplates(prefs: android.content.SharedPreferences): Map<Int, List<List<Float>>> {
        ensureTemplateCache(prefs)
        return cachedUserTemplates
    }

    private fun invalidateTemplateCache(prefs: android.content.SharedPreferences) {
        synchronized(templateCacheLock) {
            val nextRevision = prefs.getLong(TEMPLATE_REVISION_KEY, 0L) + 1L
            prefs.edit().putLong(TEMPLATE_REVISION_KEY, nextRevision).apply()
            cachedTemplatesRevision = Long.MIN_VALUE
        }
    }

    private fun loadTemplates(prefs: android.content.SharedPreferences): Map<Int, List<List<Float>>> {
        ensureTemplateCache(prefs)
        return cachedRatTemplates
    }

    private fun loadTemplatesUncached(prefs: android.content.SharedPreferences): Map<Int, List<List<Float>>> {
        val levels = prefs.getString("rat_template_levels", "") ?: ""
        return levels.split(",").mapNotNull { it.toIntOrNull() }.associateWith { level ->
            (prefs.getString("rat_template_$level", "") ?: "").split("|").map { sample ->
                sample.split(",").mapNotNull { it.toFloatOrNull() }
            }.filter { it.size == 40 }
        }.filterValues { it.isNotEmpty() }
    }

    private fun matchLevel(features: List<Float>, templates: Map<Int, List<List<Float>>>): Pair<Int, Float>? {
        if (templates.isEmpty() || features.size != 40) return null
        var bestLevel = -1
        var bestDistance = Float.MAX_VALUE
        var secondDistance = Float.MAX_VALUE
        for ((level, samples) in templates) {
            var levelDistance = Float.MAX_VALUE
            for (template in samples) {
                // Use both color distribution and the spatial descriptor.
                // Histogram-only matching collapsed visually different stages into one class.
                val distance = featureDistance(features, template)
                if (distance < levelDistance) levelDistance = distance
            }
            if (levelDistance < bestDistance) {
                secondDistance = bestDistance
                bestDistance = levelDistance
                bestLevel = level
            } else if (levelDistance < secondDistance) {
                secondDistance = levelDistance
            }
        }
        if (bestLevel < 0 || bestDistance > LEVEL_TEMPLATE_MAX_DISTANCE) return null
        if (secondDistance < Float.MAX_VALUE && secondDistance - bestDistance < TEMPLATE_MIN_MARGIN) return null
        return bestLevel to (1f - bestDistance / LEVEL_TEMPLATE_MAX_DISTANCE).coerceIn(0f, 1f)
    }
}
