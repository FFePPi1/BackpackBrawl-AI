package ru.backpackbrawl.ai

import android.media.Image
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import java.util.concurrent.atomic.AtomicLong

enum class CellKind { EMPTY, OCCUPIED, UNKNOWN }
data class CellObservation(val index: Int, val kind: CellKind, val fingerprint: Long, val confidence: Float)

object BoardRecognizer {
    private val frames = AtomicLong(0)
    @Volatile var latestFingerprint: List<Long> = emptyList()
        private set
    @Volatile var latestBoard: List<CellObservation> = emptyList()
        private set

    fun observe(image: Image) {
        val ctx = AppContext.instance ?: return
        val prefs = ctx.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE)
        val raw = prefs.getString("grid_points", null) ?: return
        val pts = raw.split(";").mapNotNull { s ->
            s.split(",").takeIf { it.size == 2 }?.let {
                it[0].toFloatOrNull()?.let { x -> it[1].toFloatOrNull()?.let { y -> x to y } }
            }
        }
        if (pts.size != 16) return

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
        val observations = pts.mapIndexed { index, (x, y) ->
            val sample = sampleCell(bmp, x, y, cellW, cellH)
            CellObservation(index, sample.first, sample.second, sample.third)
        }
        latestBoard = observations
        latestFingerprint = observations.map { it.fingerprint }
        frames.incrementAndGet()
        prefs.edit().putLong("frames_seen", frames.get())
            .putInt("empty_cells", observations.count { it.kind == CellKind.EMPTY })
            .putInt("occupied_cells", observations.count { it.kind == CellKind.OCCUPIED })
            .putInt("unknown_cells", observations.count { it.kind == CellKind.UNKNOWN })
            .apply()
        bmp.recycle()
    }

    // Initial visual heuristic only. Real thresholds must be tuned against captured game frames.
    // Ambiguous appearances remain UNKNOWN rather than being treated as empty.
    private fun sampleCell(b: Bitmap, cx: Float, cy: Float, w: Float, h: Float): Triple<CellKind, Long, Float> {
        var hash = 0L
        var bit = 0
        var sum = 0.0
        var sumSq = 0.0
        var minL = 255
        var maxL = 0
        for (gy in 0..7) for (gx in 0..7) {
            val x = (cx + (gx - 3.5f) * w * 0.075f).toInt().coerceIn(0, b.width - 1)
            val y = (cy + (gy - 3.5f) * h * 0.075f).toInt().coerceIn(0, b.height - 1)
            val c = b.getPixel(x, y)
            val l = (Color.red(c) * 30 + Color.green(c) * 59 + Color.blue(c) * 11) / 100
            if (l > 100) hash = hash or (1L shl bit)
            bit++
            sum += l
            sumSq += l.toDouble() * l
            minL = minOf(minL, l)
            maxL = maxOf(maxL, l)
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
        return Triple(kind, hash, confidence)
    }
}
