package tech.upto.soundloc.sweep

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * During a sweep: the figure of eight to follow (orange), the white ghost phone to copy, and where the
 * phone really is (blue trail, blue phone tilted as the real one), in the plane facing you.
 * Fed from the AR thread with [add]; draws itself about 30 times a second while visible.
 */
class LiveSweepView(c: Context) : View(c) {
    private val trail = ArrayDeque<DoubleArray>()               // x, y, roll, pitch
    private var t0 = android.os.SystemClock.uptimeMillis()
    @Volatile var warning: String? = null
    private val orange = Color.rgb(255, 138, 76); private val blue = Color.rgb(89, 182, 255)
    private val bg = Paint().apply { color = Color.argb(170, 0, 0, 0) }
    private val st = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 26f; textAlign = Paint.Align.CENTER }
    private val still = try { android.provider.Settings.Global.getFloat(c.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f } catch (e: Exception) { false }

    fun reset() { synchronized(trail) { trail.clear() }; t0 = android.os.SystemClock.uptimeMillis(); warning = null; postInvalidate() }
    fun add(p: DoubleArray) { synchronized(trail) { trail.addLast(p); while (trail.size > 180) trail.removeFirst() } }

    private fun phone(cv: Canvas, x: Float, y: Float, roll: Float, pitch: Float, col: Int, w: Float) {
        cv.save(); cv.translate(x, y); cv.rotate(roll)
        val h = 40f * cos(Math.toRadians(pitch.toDouble())).toFloat().coerceAtLeast(0.35f)   // tipping shortens it, seen from the front
        st.color = col; st.strokeWidth = w; cv.drawRoundRect(RectF(-19f, -h, 19f, h), 8f, 8f, st)
        cv.restore()
    }

    override fun onDraw(cv: Canvas) {
        cv.save(); val sc = minOf(width / 600f, height / 340f); cv.translate((width - 600 * sc) / 2, (height - 340 * sc) / 2); cv.scale(sc, sc)
        cv.drawRoundRect(RectF(0f, 0f, 600f, 340f), 28f, 28f, bg)
        // 1 m across = 440 px; the figure of eight: 1 m x 0.5 m around the start
        val cx = 300f; val cy = 150f; val k = 440f
        fun X(x: Double) = (cx + k * x).toFloat()
        fun Y(y: Double) = (cy - k * y).toFloat()
        st.color = orange; st.strokeWidth = 9f
        val p = Path(); for (i in 0..120) { val u = 2 * PI * i / 120; val x = X(0.5 * sin(u)); val y = Y(0.25 * sin(2 * u)); if (i == 0) p.moveTo(x, y) else p.lineTo(x, y) }
        cv.drawPath(p, st)
        // the ghost phone to copy
        val t = if (still) 1.3 else (android.os.SystemClock.uptimeMillis() - t0) / 1000.0
        val u = 2 * PI * ((t / 12.0) % 1.0)
        phone(cv, X(0.5 * sin(u)), Y(0.25 * sin(2 * u)), (60 * sin(u / 2) * sin(u / 2)).toFloat(), (25 * sin(3 * u)).toFloat(), Color.WHITE, 5f)
        // where the phone really is
        val tr = synchronized(trail) { trail.toList() }
        if (tr.size > 1) {
            st.color = blue; st.strokeWidth = 7f
            val q = Path(); tr.forEachIndexed { i, a -> val x = X(a[0].coerceIn(-0.65, 0.65)); val y = Y(a[1].coerceIn(-0.33, 0.33)); if (i == 0) q.moveTo(x, y) else q.lineTo(x, y) }
            cv.drawPath(q, st)
            val last = tr.last()
            phone(cv, X(last[0].coerceIn(-0.65, 0.65)), Y(last[1].coerceIn(-0.33, 0.33)), last[2].toFloat(), last[3].toFloat(), blue, 8f)
        }
        val w = warning
        if (w != null) { txt.color = orange; cv.drawText(w, 300f, 318f, txt) }
        else { txt.color = Color.WHITE; cv.drawText("you (blue) · follow the white phone on the orange path", 300f, 318f, txt) }
        cv.restore()
        if (visibility == VISIBLE) postInvalidateOnAnimation()
    }
}
