package tech.upto.soundloc.sweep

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock

/**
 * A heat grid drawn smoothly: one pixel per cell, stretched with bilinear filtering (soft blobs, no blocks),
 * and each new grid faded in from what is on screen over [durMs] (no jumps between updates).
 */
class SmoothHeat(private val durMs: Long = 500, private val alphaLo: Int = 60, private val alphaHi: Int = 120) {
    private var from = FloatArray(0); private var to = FloatArray(0); private var cols = 0; private var rows = 0; private var t0 = 0L
    private var bmp: Bitmap? = null; private var px = IntArray(0)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    val isEmpty get() = to.isEmpty()

    @Synchronized fun set(v: FloatArray, c: Int, r: Int) {
        val now = SystemClock.uptimeMillis()
        val cur = current(now)
        from = if (cur.size == v.size && c == cols) cur else FloatArray(v.size)
        to = v.copyOf(); cols = c; rows = r; t0 = now
    }

    @Synchronized fun clear() { from = FloatArray(0); to = FloatArray(0) }

    private fun current(now: Long): FloatArray {
        if (to.isEmpty() || from.size != to.size) return to.copyOf()
        val a = ((now - t0).toFloat() / durMs).coerceIn(0f, 1f); val e = a * a * (3 - 2 * a)
        return FloatArray(to.size) { from[it] + (to[it] - from[it]) * e }
    }

    /** Draw into [dst]; row 0 at the top unless [flipY]. True while still fading (draw again next frame). */
    @Synchronized fun draw(cv: Canvas, dst: RectF, flipY: Boolean = false): Boolean {
        if (to.isEmpty() || cols == 0) return false
        val now = SystemClock.uptimeMillis(); val v = current(now)
        var b = bmp
        if (b == null || b.width != cols || b.height != rows) { b = Bitmap.createBitmap(cols, rows, Bitmap.Config.ARGB_8888); bmp = b; px = IntArray(cols * rows) }
        for (j in 0 until rows) for (i in 0 until cols) {
            val x = v[j * cols + i]
            // fade in from 0.3 so a blob has a soft edge; yellow -> orange -> red as the fit rises
            val t = ((x - 0.4f) / 0.6f).coerceIn(0f, 1f)
            val a = if (x < 0.3f) 0 else if (x < 0.4f) ((x - 0.3f) / 0.1f * alphaLo).toInt() else (alphaLo + alphaHi * t).toInt()
            px[(if (flipY) rows - 1 - j else j) * cols + i] = Color.argb(a, 255, (214 - 170 * t).toInt(), (102 - 80 * t).toInt())
        }
        b.setPixels(px, 0, cols, 0, 0, cols, rows)
        cv.drawBitmap(b, null, dst, paint)
        return now - t0 < durMs
    }
}
