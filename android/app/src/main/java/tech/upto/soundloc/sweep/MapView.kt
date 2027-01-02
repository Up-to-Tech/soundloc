package tech.upto.soundloc.sweep

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * The scene seen from above, the direction you faced at the start pointing up: floor and walls
 * found by the camera, where the sweep went and where you are, the heat of where sound comes from,
 * the sources found and any marked test source.  Coordinates: u to the right, v forward, metres
 * from the centre of the sweep.
 */
class MapView(c: Context) : View(c) {
    /** A source from an earlier sweep: where (u, v), band, and a label such as "×3 · 2 min ago". */
    class Mem(val at: DoubleArray, val band: Int, val label: String)
    class Data(
        val path: List<DoubleArray> = emptyList(),            // u, v
        val you: DoubleArray? = null,                         // u, v, heading (rad, 0 = forward, + = right)
        val heat: FloatArray = FloatArray(0), val heatN: Int = 0, val heatR: Double = 4.0,   // heatN x heatN cells over [-R, R]
        val sources: List<Triple<DoubleArray, Int, Double>> = emptyList(),   // (u, v), band, strength
        val truths: List<DoubleArray> = emptyList(),
        val floors: List<List<DoubleArray>> = emptyList(),    // polygons (u, v)
        val walls: List<List<DoubleArray>> = emptyList(),
        val note: String = "",
        val memory: List<Mem> = emptyList(),
        val furniture: List<List<DoubleArray>> = emptyList(),   // tables, seats: outlines
        val room: List<DoubleArray> = emptyList(),              // estimated room rectangle, 4 corners
        val peaks: List<Pair<DoubleArray, String>> = emptyList(),
        // the map's frame in the world, so that you can move on it between refreshes
        val centre: DoubleArray? = null, val right: DoubleArray? = null, val fwd: DoubleArray? = null) // live: where sound probably comes from now

    /** Small corner version: no legend, smaller marks; tapping it opens the full map. */
    var compact = false
    /** Legend under the map (full screen only). */
    var legend = true
    /** Where you are and where you look, updated many times a second between map refreshes. */
    private var youLive: DoubleArray? = null
    fun setYou(cam: DoubleArray, fwd: DoubleArray?) {
        val d = data; val c = d.centre ?: return; val r = d.right ?: return; val f = d.fwd ?: return
        val x = cam[0] - c[0]; val y = cam[1] - c[1]; val z = cam[2] - c[2]; val g = fwd ?: f
        youLive = doubleArrayOf(x * r[0] + y * r[1] + z * r[2], x * f[0] + y * f[1] + z * f[2], Math.atan2(g[0] * r[0] + g[2] * r[2], g[0] * f[0] + g[2] * f[2]))
        postInvalidateOnAnimation()
    }
    @Volatile var data = Data()
        set(v) { field = v; youLive = null; if (v.heatN > 0 && v.heat.size == v.heatN * v.heatN) heatS.set(v.heat, v.heatN, v.heatN) else heatS.clear(); postInvalidateOnAnimation() }
    // the heat fades from one update to the next (about every 0.7 s) instead of jumping
    private val heatS = SmoothHeat(durMs = 380, alphaLo = 50, alphaHi = 130)
    private val heatR = android.graphics.RectF()

    private val bandCol = intArrayOf(Color.rgb(178, 132, 255), Color.rgb(89, 182, 255), Color.rgb(255, 138, 76), Color.rgb(255, 214, 102))
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 30f }

    override fun onDraw(cv: Canvas) {
        val d0 = data; val yl = youLive
        val d = if (yl != null) Data(d0.path, yl, d0.heat, d0.heatN, d0.heatR, d0.sources, d0.truths, d0.floors, d0.walls, d0.note, d0.memory, d0.furniture, d0.room, d0.peaks, d0.centre, d0.right, d0.fwd) else d0
        val k = if (compact) 0.55f else 1f
        if (compact) { p.style = Paint.Style.FILL; p.color = Color.argb(200, 11, 15, 20); cv.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 24f, 24f, p) }
        else cv.drawColor(Color.argb(235, 11, 15, 20))
        // scale: everything within 8 m, at least 3 m around the centre (2 m when small)
        var R = if (compact) 2.0 else 3.0
        for (q in d.path + d.sources.map { it.first } + d.truths + listOfNotNull(d.you)) R = max(R, minOf(8.0, Math.hypot(q[0], q[1]) + 0.5))
        val cx = width / 2f; val cy = if (compact) height / 2f else height * 0.55f; val s = (minOf(width, height) * 0.45f / R).toFloat()
        fun X(u: Double) = (cx + u * s).toFloat()
        fun Y(v: Double) = (cy - v * s).toFloat()
        // heat
        if (d.heatN > 0) {
            // smooth: one pixel per cell stretched with filtering; row 0 is the far side (v = -R), so flipped
            heatR.set(X(-d.heatR), Y(d.heatR), X(d.heatR), Y(-d.heatR))
            if (compact) { cv.save(); val clip = Path().apply { addRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 24f, 24f, Path.Direction.CW) }; cv.clipPath(clip) }
            if (heatS.draw(cv, heatR, flipY = true)) postInvalidateOnAnimation()
            if (compact) cv.restore()
        }
        // floor (lowest surfaces), furniture outlines, the room's rectangle and walls found by the camera
        fun poly(pts: List<DoubleArray>): Path { val q = Path(); pts.forEachIndexed { i, a -> if (i == 0) q.moveTo(X(a[0]), Y(a[1])) else q.lineTo(X(a[0]), Y(a[1])) }; q.close(); return q }
        p.style = Paint.Style.FILL; p.color = Color.argb(45, 200, 200, 200)
        for (pl in d.floors) if (pl.size > 2) cv.drawPath(poly(pl), p)
        p.style = Paint.Style.STROKE; p.strokeWidth = 3f * k; p.color = Color.argb(150, 170, 150, 120)
        for (pl in d.furniture) if (pl.size > 2) cv.drawPath(poly(pl), p)
        if (d.room.size == 4) { p.strokeWidth = 6f * k; p.color = Color.argb(220, 235, 235, 235); cv.drawPath(poly(d.room), p) }
        p.strokeWidth = 8f * k; p.color = Color.argb(200, 200, 200, 200)
        for (pl in d.walls) if (pl.size > 1) {
            var a = pl[0]; var b = pl[0]; var best = -1.0
            for (x in pl) for (y in pl) { val dd = Math.hypot(x[0] - y[0], x[1] - y[1]); if (dd > best) { best = dd; a = x; b = y } }
            cv.drawLine(X(a[0]), Y(a[1]), X(b[0]), Y(b[1]), p)
        }
        // distance rings
        p.strokeWidth = 2f; p.color = Color.argb(110, 255, 255, 255); p.pathEffect = DashPathEffect(floatArrayOf(10f, 10f), 0f)
        txt.textSize = 24f; txt.color = Color.argb(170, 255, 255, 255)
        var r = 1.0
        while (r <= R) { cv.drawCircle(cx, cy, (r * s).toFloat(), p); if (!compact) cv.drawText("${r.toInt()} m", X(r) + 6, cy - 6, txt); r += if (R > 5) 2.0 else 1.0 }
        p.pathEffect = null
        // the sweep's path and you
        if (d.path.size > 1) {
            p.color = Color.rgb(89, 182, 255); p.strokeWidth = 5f
            val q = Path(); d.path.forEachIndexed { i, a -> if (i == 0) q.moveTo(X(a[0]), Y(a[1])) else q.lineTo(X(a[0]), Y(a[1])) }; cv.drawPath(q, p)
        }
        d.you?.let { y ->
            cv.save(); cv.translate(X(y[0]), Y(y[1])); cv.rotate(Math.toDegrees(y[2]).toFloat())
            // what the camera sees: a wedge about 65 degrees wide
            p.style = Paint.Style.FILL; p.color = Color.argb(45, 255, 255, 255)
            val L = (1.6 * s).toFloat(); val wg = Path(); wg.moveTo(0f, 0f)
            wg.lineTo(-L * sin(Math.toRadians(32.0)).toFloat(), -L * cos(Math.toRadians(32.0)).toFloat()); wg.lineTo(L * sin(Math.toRadians(32.0)).toFloat(), -L * cos(Math.toRadians(32.0)).toFloat()); wg.close()
            cv.drawPath(wg, p)
            p.color = Color.WHITE
            val tri = Path(); tri.moveTo(0f, -26f * k); tri.lineTo(16f * k, 16f * k); tri.lineTo(-16f * k, 16f * k); tri.close(); cv.drawPath(tri, p)
            cv.restore(); p.style = Paint.Style.STROKE
        }
        // marked test sources
        p.color = Color.rgb(95, 211, 154); p.strokeWidth = 7f
        for (t in d.truths) { cv.drawLine(X(t[0]) - 16, Y(t[1]) - 16, X(t[0]) + 16, Y(t[1]) + 16, p); cv.drawLine(X(t[0]) + 16, Y(t[1]) - 16, X(t[0]) - 16, Y(t[1]) + 16, p) }
        // live: where the sound probably comes from now
        txt.textAlign = Paint.Align.CENTER
        for ((q, label) in d.peaks) {
            p.style = Paint.Style.STROKE; p.strokeWidth = 5f * k; p.color = Color.rgb(255, 92, 92); cv.drawCircle(X(q[0]), Y(q[1]), 22f * k, p)
            p.style = Paint.Style.FILL; cv.drawCircle(X(q[0]), Y(q[1]), 7f * k, p)
            if (!compact) { txt.color = Color.WHITE; txt.textSize = 26f; cv.drawText(label, X(q[0]), Y(q[1]) - 32f, txt) }
        }
        // sources from earlier sweeps: rings
        p.style = Paint.Style.STROKE; p.strokeWidth = 5f * k
        txt.textSize = if (compact) 18f else 24f; txt.textAlign = Paint.Align.CENTER
        for (m in d.memory) {
            p.color = if (m.band in bandCol.indices) bandCol[m.band] else Color.WHITE
            cv.drawCircle(X(m.at[0]), Y(m.at[1]), 18f * k, p)
            if (!compact) { txt.color = Color.WHITE; cv.drawText(m.label, X(m.at[0]), Y(m.at[1]) + 46f, txt) }
        }
        // sources found
        txt.textSize = 28f; txt.color = Color.BLACK; txt.textAlign = Paint.Align.CENTER
        d.sources.forEachIndexed { i, (q, band, strength) ->
            p.style = Paint.Style.FILL; p.color = if (band in bandCol.indices) bandCol[band] else Color.WHITE
            cv.drawCircle(X(q[0]), Y(q[1]), (18f + 8f * strength.toFloat()) * k, p)
            if (!compact) cv.drawText("${i + 1}", X(q[0]), Y(q[1]) + 10f, txt)
        }
        p.style = Paint.Style.STROKE
        if (compact || !legend) { txt.textAlign = Paint.Align.CENTER; txt.color = Color.WHITE; txt.textSize = if (compact) 22f else 28f; cv.drawText(d.note.ifEmpty { "tap for the full map" }, cx, height - 14f, txt); p.style = Paint.Style.STROKE; return }
        // legend
        txt.textAlign = Paint.Align.LEFT; txt.color = Color.WHITE; txt.textSize = 28f
        var ly = height - 228f
        cv.drawText("Seen from above · the way you faced is up", 30f, ly, txt); ly += 38f
        val names = listOf("low hum", "mid", "whine", "hiss")
        var lx = 30f
        for (k in names.indices) { p.style = Paint.Style.FILL; p.color = bandCol[k]; cv.drawCircle(lx + 12, ly - 9, 12f, p); cv.drawText(names[k], lx + 32, ly, txt); lx += 70 + txt.measureText(names[k]) }
        ly += 38f
        p.color = Color.rgb(89, 182, 255); cv.drawRect(30f, ly - 14, 60f, ly - 8, p); cv.drawText("your path", 70f, ly, txt)
        p.color = Color.argb(160, 200, 200, 200); cv.drawRect(230f, ly - 18, 260f, ly - 4, p); cv.drawText("floor, walls", 270f, ly, txt)
        p.color = Color.rgb(95, 211, 154); cv.drawRect(470f, ly - 14, 500f, ly - 8, p); cv.drawText("marked", 510f, ly, txt)
        ly += 38f; p.style = Paint.Style.STROKE; p.strokeWidth = 4f; p.color = Color.WHITE; cv.drawCircle(42f, ly - 9, 11f, p); p.style = Paint.Style.FILL
        cv.drawText("earlier sweep · tap: close · hold: forget earlier sweeps", 70f, ly, txt)
        if (d.note.isNotEmpty()) { ly += 38f; txt.color = Color.rgb(255, 138, 76); cv.drawText(d.note, 30f, ly, txt) }
        p.style = Paint.Style.STROKE
    }
}
