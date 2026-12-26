package ru.backpackbrawl.ai

import android.media.Image
import android.content.Context
import android.graphics.Bitmap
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
    val features: List<Float> = emptyList()
)

data class BoardSnapshot(
    val board: List<CellObservation>,
    val fingerprint: List<Long>,
    val frameId: Long,
    val capturedAtMs: Long
)

object BoardRecognizer {
    private const val MAX_SAMPLES_PER_LEVEL = 12
    private val frames = AtomicLong(0)
    private val captures = AtomicLong(0)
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

    fun saveCurrentCellTemplate(
        context: Context,
        cellIndex: Int,
        level: Int,
        observedBoard: List<CellObservation> = latestSnapshot?.board ?: latestBoard
    ): Boolean {
        if (cellIndex !in 0..15 || level < 0) return false
        val cell = observedBoard.getOrNull(cellIndex) ?: return false
        if (cell.kind != CellKind.OCCUPIED || cell.features.isEmpty()) return false
        val prefs = context.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)
        val levels = prefs.getString("rat_template_levels", "")!!.split(",")
            .filter { it.isNotBlank() }.toMutableSet()
        levels.add(level.toString())
        val key = "rat_template_$level"
        val previous = prefs.getString(key, "") ?: ""
        val sample = cell.features.joinToString(",")
        val savedSamples = previous.split("|").filter { it.isNotBlank() && it != sample }.takeLast(MAX_SAMPLES_PER_LEVEL - 1) + sample
        val combined = savedSamples.joinToString("|")
        prefs.edit()
            .putString(key, combined)
            .putString("rat_template_levels", levels.sorted().joinToString(","))
            .apply()
        return true
    }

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
            }
            levels.add(level.toString())
        }
        prefs.edit().putString("rat_template_levels", levels.sorted().joinToString(",")).apply()
        return learned
    }

    /**
     * A newly spawned rat is a confirmed base-level example: the game creates
     * fresh pieces at the starting stage. Learn it automatically after the
     * deterministic part of a swipe has been verified.
     */
    fun learnSpawnedBaseRat(
        context: Context,
        expectedBoard: BoardState,
        observedBoard: List<CellObservation>
    ): Int {
        if (observedBoard.size != 16) return 0
        val expectedOccupied = expectedBoard.cells.indices.filter { expectedBoard.cells[it] != null }.toSet()
        val spawned = observedBoard.filter { it.kind == CellKind.OCCUPIED && it.index !in expectedOccupied }
        if (spawned.size != 1) return 0
        val cell = spawned.single()
        if (cell.features.size != 40) return 0
        val prefs = context.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)
        val templates = loadTemplates(prefs)
        // Do not relabel a spawn if it already matches a known evolution stage.
        if (matchLevel(cell.features, templates) != null) return 0
        val key = "rat_template_0"
        val previous = prefs.getString(key, "") ?: ""
        val samples = previous.split("|").filter { it.isNotBlank() }
        val sample = cell.features.joinToString(",")
        if (sample in samples) return 0
        val updated = (samples + sample).takeLast(MAX_SAMPLES_PER_LEVEL)
        val levels = (prefs.getString("rat_template_levels", "") ?: "")
            .split(",").filter { it.isNotBlank() }.toMutableSet()
        levels.add("0")
        prefs.edit()
            .putString(key, updated.joinToString("|"))
            .putString("rat_template_levels", levels.sorted().joinToString(","))
            .apply()
        return 1
    }

    fun recordCaptureFailure(message: String) {
        latestCaptureError = message
    }

    fun observe(image: Image) {
        latestCaptureCount = captures.incrementAndGet()
        latestCaptureAtMs = System.currentTimeMillis()
        latestCaptureWidth = image.width
        latestCaptureHeight = image.height
        latestCaptureError = "Кадр получен"
        val ctx = AppContext.instance ?: run {
            latestCaptureError = "Кадр есть, но AppContext недоступен"
            return
        }
        val prefs = ctx.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)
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
        try {
            latestFrameBitmap = makeDiagnosticPreview(image)
            latestPreviewAtMs = latestCaptureAtMs
        } catch (error: Exception) {
            latestCaptureError = "Ошибка подготовки снимка: ${error.message ?: error.javaClass.simpleName}"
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
        val xs = pts.map { it.first }; val ys = pts.map { it.second }
        val cellW = ((xs.max() - xs.min()) / 3f).coerceAtLeast(1f)
        val cellH = ((ys.max() - ys.min()) / 3f).coerceAtLeast(1f)
        val templates = loadTemplates(prefs)
        val observations = pts.mapIndexed { index, (x, y) ->
            val rawSample = sampleCell(pixels, image.width, image.height, rowStride, pixelStride, x, y, cellW, cellH)
            val sample = refineAgainstEmptyBaseline(prefs, index, rawSample)
            // A known rat template takes precedence over an empty/uncertain heuristic.
            val matched = matchLevel(sample.features, templates)
            val finalKind = if (matched != null) CellKind.OCCUPIED else sample.kind
            val finalFingerprint = if (matched != null) fingerprint(CellKind.OCCUPIED, sample.features) else sample.fingerprint
            CellObservation(index, finalKind, finalFingerprint, matched?.second ?: sample.confidence,
                matched?.first, sample.features)
        }
        val frameFingerprint = observations.map { it.fingerprint }
        val frameNumber = frames.incrementAndGet()
        val capturedAt = System.currentTimeMillis()
        latestBoard = observations
        latestFingerprint = frameFingerprint
        latestFrameId = frameNumber
        latestFrameAtMs = capturedAt
        // Publish the frame as one immutable snapshot so the controller never mixes data from adjacent frames.
        latestSnapshot = BoardSnapshot(observations, frameFingerprint, frameNumber, capturedAt)
        prefs.edit().putLong("frames_seen", frameNumber)
            .putInt("empty_cells", observations.count { it.kind == CellKind.EMPTY })
            .putInt("occupied_cells", observations.count { it.kind == CellKind.OCCUPIED })
            .putInt("unknown_cells", observations.count { it.kind == CellKind.UNKNOWN })
            .putInt("recognized_levels", observations.count { it.level != null && it.confidence >= 0.25f })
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

    private data class Sample(val kind: CellKind, val fingerprint: Long, val confidence: Float, val features: List<Float>)

    private fun sampleCell(pixels: ByteBuffer, imageWidth: Int, imageHeight: Int, rowStride: Int, pixelStride: Int, cx: Float, cy: Float, w: Float, h: Float): Sample {
        var sum = 0.0
        var sumSq = 0.0
        var minL = 255
        var maxL = 0
        val histogram = FloatArray(24)
        val luminanceSamples = FloatArray(64)
        var validSamples = 0
        for (gy in 0..7) for (gx in 0..7) {
            val x = (cx + (gx - 3.5f) * w * 0.13f).toInt().coerceIn(0, imageWidth - 1)
            val y = (cy + (gy - 3.5f) * h * 0.13f).toInt().coerceIn(0, imageHeight - 1)
            val offset = y * rowStride + x * pixelStride
            if (offset < 0 || offset + 2 >= pixels.limit()) continue
            // Read only the sampled RGBA_8888 bytes; do not copy or bitmap the full display.
            val red = pixels.get(offset).toInt() and 0xff
            val green = pixels.get(offset + 1).toInt() and 0xff
            val blue = pixels.get(offset + 2).toInt() and 0xff
            validSamples++
            val l = (red * 30 + green * 59 + blue * 11) / 100
            luminanceSamples[gy * 8 + gx] = l / 255f
            sum += l
            sumSq += l.toDouble() * l
            minL = minOf(minL, l); maxL = maxOf(maxL, l)
            histogram[(red * 8 / 256).coerceIn(0,7)]++
            histogram[8 + (green * 8 / 256).coerceIn(0,7)]++
            histogram[16 + (blue * 8 / 256).coerceIn(0,7)]++
        }
        if (validSamples != 64) {
            val unknownFeatures = List(40) { 0f }
            return Sample(CellKind.UNKNOWN, fingerprint(CellKind.UNKNOWN, unknownFeatures), 0f, unknownFeatures)
        }
        val mean = sum / 64.0
        val variance = (sumSq / 64.0) - mean * mean
        val contrast = maxL - minL
        val kind = when {
            variance < 90.0 && contrast < 45 -> CellKind.EMPTY
            variance > 260.0 || contrast > 85 -> CellKind.OCCUPIED
            else -> CellKind.UNKNOWN
        }
        val confidence = when (kind) {
            CellKind.EMPTY -> (1f - (variance / 180.0).toFloat()).coerceIn(0.5f, 0.95f)
            CellKind.OCCUPIED -> ((variance / 900.0).toFloat()).coerceIn(0.5f, 0.95f)
            CellKind.UNKNOWN -> 0.0f
        }
        // Keep the color histogram, but add a coarse 4x4 spatial luminance map.
        // This helps distinguish silhouettes and internal layouts with similar colors.
        val spatial = ArrayList<Float>(16)
        val range = ((maxL - minL).coerceAtLeast(24)).toFloat() / 255f
        for (gy in 0..3) for (gx in 0..3) {
            var local = 0f
            for (dy in 0..1) for (dx in 0..1) {
                local += luminanceSamples[(gy * 2 + dy) * 8 + gx * 2 + dx]
            }
            local /= 4f
            spatial.add(((local - mean.toFloat() / 255f) / range * 0.5f + 0.5f).coerceIn(0f, 1f))
        }
        val features = histogram.map { it / 192f } + spatial
        return Sample(kind, fingerprint(kind, features), confidence, features)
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
        val key = "empty_cell_$index"
        val stored = prefs.getString(key, null)
        if (stored.isNullOrBlank()) {
            if (sample.kind == CellKind.EMPTY && sample.confidence >= 0.8f) {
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
        if (baseline.size != 40 || sample.features.size != 40) return sample
        val distance = featureDistance(sample.features, baseline)
        return when {
            distance <= 0.025f -> Sample(
                CellKind.EMPTY, fingerprint(CellKind.EMPTY, sample.features), (1f - distance / 0.025f).coerceIn(0.75f, 0.98f), sample.features
            )
            distance >= 0.07f -> Sample(
                CellKind.OCCUPIED, fingerprint(CellKind.OCCUPIED, sample.features), ((distance - 0.07f) / 0.15f).coerceIn(0.55f, 0.95f), sample.features
            )
            else -> Sample(CellKind.UNKNOWN, fingerprint(CellKind.UNKNOWN, sample.features), 0f, sample.features)
        }
    }

    private fun featureDistance(a: List<Float>, b: List<Float>): Float {
        if (a.size != 40 || b.size != 40) return Float.MAX_VALUE
        var colorDistance = 0f
        for (i in 0 until 24) {
            val x = a[i]; val y = b[i]
            colorDistance += (x - y) * (x - y) / (x + y + 0.0001f)
        }
        var shapeDistance = 0f
        for (i in 24 until 40) {
            val delta = a[i] - b[i]
            shapeDistance += delta * delta
        }
        return colorDistance + shapeDistance * 0.5f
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

    private fun loadTemplates(prefs: android.content.SharedPreferences): Map<Int, List<List<Float>>> {
        val levels = prefs.getString("rat_template_levels", "") ?: ""
        return levels.split(",").mapNotNull { it.toIntOrNull() }.associateWith { level ->
            (prefs.getString("rat_template_$level", "") ?: "").split("|").map { sample ->
                sample.split(",").mapNotNull { it.toFloatOrNull() }
            }.filter { it.size == 40 }
        }.filterValues { it.isNotEmpty() }
    }

    private fun matchLevel(features: List<Float>, templates: Map<Int, List<List<Float>>>): Pair<Int, Float>? {
        if (templates.isEmpty() || features.size != 40) return null
        val ranked = templates.mapNotNull { (level, samples) ->
            val distances = samples.filter { it.size == 40 }.map { template ->
                var colorDistance = 0f
                for (i in 0 until 24) {
                    val a = features[i]; val b = template[i]
                    colorDistance += (a - b) * (a - b) / (a + b + 0.0001f)
                }
                var shapeDistance = 0f
                for (i in 24 until 40) {
                    val delta = features[i] - template[i]
                    shapeDistance += delta * delta
                }
                colorDistance + shapeDistance * 0.5f
            }
            distances.minOrNull()?.let { level to it }
        }.sortedBy { it.second }
        val best = ranked.firstOrNull() ?: return null
        // Reject visually ambiguous matches between two different levels.
        if (best.second > 0.12f) return null
        val secondDifferentLevel = ranked.drop(1).firstOrNull { it.first != best.first }
        if (secondDifferentLevel != null && secondDifferentLevel.second - best.second < 0.008f) return null
        return best.first to (1f - best.second / 0.12f).coerceIn(0f, 1f)
    }
}
