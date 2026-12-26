package ru.backpackbrawl.ai

import android.media.Image
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

enum class CellKind { EMPTY, OCCUPIED, UNKNOWN }
data class CellObservation(
    val index: Int,
    val kind: CellKind,
    val fingerprint: Long,
    val confidence: Float,
    val level: Int? = null,
    val features: List<Float> = emptyList()
)

object BoardRecognizer {
    private const val MAX_SAMPLES_PER_LEVEL = 12
    private val frames = AtomicLong(0)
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

    fun saveCurrentCellTemplate(context: Context, cellIndex: Int, level: Int): Boolean {
        if (cellIndex !in 0..15 || level < 0) return false
        val cell = latestBoard.getOrNull(cellIndex) ?: return false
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
        latestBoard = latestBoard.map { observation ->
            if (observation.index == cellIndex) observation.copy(level = level, confidence = 1f)
            else observation
        }
        return true
    }

    /**
     * Learns the appearance of newly-created levels from the known merge result.
     * The game rules tell us which cells must contain level+1 after a settled swipe.
     */
    fun learnPredictedMerges(context: Context, mergedCells: List<Pair<Int, Int>>): Int {
        if (mergedCells.isEmpty()) return 0
        val current = latestBoard
        val prefs = context.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)
        val levels = (prefs.getString("rat_template_levels", "") ?: "")
            .split(",").filter { it.isNotBlank() }.toMutableSet()
        val updates = HashMap<Int, Int>()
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
            }
            levels.add(level.toString())
            updates[index] = level
            learned++
        }
        prefs.edit().putString("rat_template_levels", levels.sorted().joinToString(",")).apply()
        if (updates.isNotEmpty()) {
            latestBoard = current.map { observation ->
                updates[observation.index]?.let { observation.copy(level = it, confidence = 1f) } ?: observation
            }
        }
        return learned
    }

    fun observe(image: Image) {
        val ctx = AppContext.instance ?: return
        val prefs = ctx.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)
        val raw = prefs.getString("grid_points", null) ?: return
        val pts = raw.split(";").mapNotNull { s ->
            s.split(",").takeIf { it.size == 2 }?.let {
                it[0].toFloatOrNull()?.let { x -> it[1].toFloatOrNull()?.let { y -> x to y } }
            }
        }
        if (pts.size != 16 || image.planes.isEmpty()) return

        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        val bmp = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(image.width * image.height)
        for (y in 0 until image.height) for (x in 0 until image.width) {
            val i = y * rowStride + x * pixelStride
            if (i + 3 < bytes.size) pixels[y * image.width + x] = Color.argb(
                bytes[i + 3].toInt() and 255, bytes[i].toInt() and 255,
                bytes[i + 1].toInt() and 255, bytes[i + 2].toInt() and 255
            )
        }
        bmp.setPixels(pixels, 0, image.width, 0, 0, image.width, image.height)

        val xs = pts.map { it.first }; val ys = pts.map { it.second }
        val cellW = ((xs.max() - xs.min()) / 3f).coerceAtLeast(1f)
        val cellH = ((ys.max() - ys.min()) / 3f).coerceAtLeast(1f)
        val templates = loadTemplates(prefs)
        val observations = pts.mapIndexed { index, (x, y) ->
            val rawSample = sampleCell(bmp, x, y, cellW, cellH)
            val sample = refineAgainstEmptyBaseline(prefs, index, rawSample)
            // A known rat template takes precedence over an empty/uncertain heuristic.
            val matched = matchLevel(sample.features, templates)
            val finalKind = if (matched != null) CellKind.OCCUPIED else sample.kind
            val finalFingerprint = if (matched != null) fingerprint(CellKind.OCCUPIED, sample.features) else sample.fingerprint
            CellObservation(index, finalKind, finalFingerprint, matched?.second ?: sample.confidence,
                matched?.first, sample.features)
        }
        latestBoard = observations
        latestFingerprint = observations.map { it.fingerprint }
        val frameNumber = frames.incrementAndGet()
        latestFrameId = frameNumber
        latestFrameAtMs = System.currentTimeMillis()
        prefs.edit().putLong("frames_seen", frameNumber)
            .putInt("empty_cells", observations.count { it.kind == CellKind.EMPTY })
            .putInt("occupied_cells", observations.count { it.kind == CellKind.OCCUPIED })
            .putInt("unknown_cells", observations.count { it.kind == CellKind.UNKNOWN })
            .putInt("recognized_levels", observations.count { it.level != null })
            .apply()
        bmp.recycle()
    }

    private data class Sample(val kind: CellKind, val fingerprint: Long, val confidence: Float, val features: List<Float>)

    private fun sampleCell(b: Bitmap, cx: Float, cy: Float, w: Float, h: Float): Sample {
        var sum = 0.0
        var sumSq = 0.0
        var minL = 255
        var maxL = 0
        val histogram = FloatArray(24)
        val luminanceSamples = FloatArray(64)
        for (gy in 0..7) for (gx in 0..7) {
            val x = (cx + (gx - 3.5f) * w * 0.13f).toInt().coerceIn(0, b.width - 1)
            val y = (cy + (gy - 3.5f) * h * 0.13f).toInt().coerceIn(0, b.height - 1)
            val c = b.getPixel(x, y)
            val red = Color.red(c); val green = Color.green(c); val blue = Color.blue(c)
            val l = (red * 30 + green * 59 + blue * 11) / 100
            luminanceSamples[gy * 8 + gx] = l / 255f
            sum += l
            sumSq += l.toDouble() * l
            minL = minOf(minL, l); maxL = maxOf(maxL, l)
            histogram[(red * 8 / 256).coerceIn(0,7)]++
            histogram[8 + (green * 8 / 256).coerceIn(0,7)]++
            histogram[16 + (blue * 8 / 256).coerceIn(0,7)]++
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
