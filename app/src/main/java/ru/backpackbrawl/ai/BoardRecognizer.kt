package ru.backpackbrawl.ai

import android.media.Image
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import java.util.concurrent.atomic.AtomicLong

/**
 * Initial visual pipeline: crops calibrated cells and stores compact visual fingerprints.
 * A production classifier will be refined from real captured games; unknown appearances are kept as unknown classes.
 */
object BoardRecognizer {
    private val frames = AtomicLong(0)
    @Volatile var latestFingerprint: List<Long> = emptyList()
        private set

    fun observe(image: Image) {
        val prefsContext = AppContext.instance ?: return
        val raw = prefsContext.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE).getString("grid_points", null) ?: return
        val pts = raw.split(";").mapNotNull { s -> s.split(",").takeIf { it.size == 2 }?.let { it[0].toFloatOrNull()?.let { x -> it[1].toFloatOrNull()?.let { y -> x to y } } } }
        if (pts.size != 16) return
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val bytes = ByteArray(buffer.remaining()); buffer.get(bytes)
        val bmp = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(image.width * image.height)
        for (y in 0 until image.height) for (x in 0 until image.width) {
            val i = y * rowStride + x * pixelStride
            if (i + 3 < bytes.size) pixels[y * image.width + x] = Color.argb(bytes[i+3].toInt() and 255, bytes[i].toInt() and 255, bytes[i+1].toInt() and 255, bytes[i+2].toInt() and 255)
        }
        bmp.setPixels(pixels,0,image.width,0,0,image.width,image.height)
        val xs = pts.map { it.first }; val ys = pts.map { it.second }
        val cellW = ((xs.max()-xs.min())/4f).coerceAtLeast(1f)
        val cellH = ((ys.max()-ys.min())/4f).coerceAtLeast(1f)
        latestFingerprint = pts.map { (x,y) -> fingerprint(bmp,x,y,cellW,cellH) }
        frames.incrementAndGet()
        prefsContext.getSharedPreferences("brawl_ai", Context.MODE_PRIVATE).edit().putLong("frames_seen",frames.get()).apply()
        bmp.recycle()
    }

    private fun fingerprint(b: Bitmap, cx: Float, cy: Float, w: Float, h: Float): Long {
        var hash = 0L
        var bit = 0
        for (gy in 0..7) for (gx in 0..7) {
            val x = (cx + (gx-3.5f)*w*0.075f).toInt().coerceIn(0,b.width-1)
            val y = (cy + (gy-3.5f)*h*0.075f).toInt().coerceIn(0,b.height-1)
            val c = b.getPixel(x,y)
            val l = (Color.red(c)*30 + Color.green(c)*59 + Color.blue(c)*11)/100
            if (l > 100) hash = hash or (1L shl bit)
            bit++
        }
        return hash
    }
}
