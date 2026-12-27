package tech.upto.soundloc.sweep

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * What to do at each step, drawn: the phone, the speaker or sound, where to put the hand, where to
 * stand, and a progress bar while something is being measured.  Animated unless animations are off.
 * Drawn in a 600 x 420 space scaled to the view.
 */
class Illustration(c: Context) : View(c) {
    enum class Scene { NONE, SWEEP, SELF, MIC_TOP, MIC_BOTTOM, MIC_SCREEN, SNAP_TOP, SNAP_BOTTOM, MARK, STEPBACK, KNOCK }

    var scene = Scene.NONE; private set
    private var caption = listOf<String>()
    private var target = "speaker"
    private var distance = 1.0
    /** 0..1 while measuring, -1 when not. */
    var progress = -1f
        set(v) { field = v; invalidate() }

    fun set(s: Scene, captionLines: List<String> = emptyList(), target: String = "speaker", distance: Double = 1.0) {
        scene = s; caption = captionLines; this.target = target; this.distance = distance; progress = -1f
        visibility = if (s == Scene.NONE) GONE else VISIBLE
        invalidate()
    }

    private val orange = Color.rgb(255, 138, 76); private val green = Color.rgb(95, 211, 154); private val blue = Color.rgb(89, 182, 255)
    private val bg = Paint().apply { color = Color.argb(170, 0, 0, 0) }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 5f; color = Color.WHITE; strokeCap = Paint.Cap.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 26f; textAlign = Paint.Align.CENTER }
    private val t0 = android.os.SystemClock.uptimeMillis()
    private val still = try { android.provider.Settings.Global.getFloat(c.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f } catch (e: Exception) { false }
    private fun t() = if (still) 1.3 else (android.os.SystemClock.uptimeMillis() - t0) / 1000.0

    // ---- drawing pieces
    /** A phone seen from the front, centred at (x, y), rotated [deg]; mic dots in orange, earpiece at the top. */
    private fun phone(cv: Canvas, x: Float, y: Float, deg: Float, s: Float = 1f, edgeOn: Boolean = false) {
        cv.save(); cv.translate(x, y); cv.rotate(deg); cv.scale(s, s)
        stroke.color = Color.WHITE; stroke.strokeWidth = 5f
        if (edgeOn) { cv.drawRoundRect(RectF(-7f, -60f, 7f, 60f), 5f, 5f, stroke); fill.color = blue; cv.drawRect(4f, -54f, 7f, 54f, fill) }
        else {
            cv.drawRoundRect(RectF(-28f, -60f, 28f, 60f), 10f, 10f, stroke)
            cv.drawLine(-8f, -52f, 8f, -52f, stroke)                       // earpiece: the top
            fill.color = orange; cv.drawCircle(0f, 57f, 4.5f, fill); cv.drawCircle(14f, -56f, 4.5f, fill)   // bottom mic, top-back mic
        }
        cv.restore()
    }

    private fun speaker(cv: Canvas, x: Float, y: Float) {
        stroke.color = Color.WHITE; stroke.strokeWidth = 5f
        cv.drawRoundRect(RectF(x - 26f, y - 36f, x + 26f, y + 36f), 8f, 8f, stroke)
        cv.drawCircle(x, y + 8f, 14f, stroke); cv.drawCircle(x, y - 20f, 5f, stroke)
    }

    /** Arcs leaving (x, y) towards angle [dirDeg], moving outwards over time. */
    private fun waves(cv: Canvas, x: Float, y: Float, dirDeg: Float, col: Int = orange, span: Float = 70f) {
        stroke.color = col; stroke.strokeWidth = 4f
        val ph = ((t() * 1.2) % 1.0).toFloat()
        for (k in 0 until 3) {
            val r = 18f + (k + ph) * span / 3
            stroke.alpha = (255 * (1 - (k + ph) / 3)).toInt().coerceIn(0, 255)
            cv.drawArc(RectF(x - r, y - r, x + r, y + r), dirDeg - 35f, 70f, false, stroke)
        }
        stroke.alpha = 255
    }

    private fun arrow(cv: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, col: Int = Color.WHITE) {
        stroke.color = col; stroke.strokeWidth = 4f; cv.drawLine(x1, y1, x2, y2, stroke)
        val a = Math.atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
        for (d in listOf(2.6, -2.6)) cv.drawLine(x2, y2, (x2 + 16 * cos(a + d)).toFloat(), (y2 + 16 * sin(a + d)).toFloat(), stroke)
    }

    private fun star(cv: Canvas, x: Float, y: Float, label: String) {
        stroke.color = orange; stroke.strokeWidth = 5f
        val k = if (still) 1f else (0.8f + 0.25f * sin(t() * 6).toFloat())
        for (i in 0 until 4) { val a = i * PI / 4; cv.drawLine(x - (16 * k * cos(a)).toFloat(), y - (16 * k * sin(a)).toFloat(), x + (16 * k * cos(a)).toFloat(), y + (16 * k * sin(a)).toFloat(), stroke) }
        txt.color = orange; cv.drawText(label, x, y - 26f, txt); txt.color = Color.WHITE
    }

    override fun onDraw(cv: Canvas) {
        if (scene == Scene.NONE) return
        cv.save(); val sc = minOf(width / 600f, height / 420f); cv.translate((width - 600 * sc) / 2, (height - 420 * sc) / 2); cv.scale(sc, sc)
        cv.drawRoundRect(RectF(0f, 0f, 600f, 420f), 28f, 28f, bg)
        val tt = t()
        when (scene) {
            Scene.SWEEP -> {
                stroke.color = orange; stroke.strokeWidth = 6f
                val p = Path(); for (i in 0..120) { val u = 2 * PI * i / 120; val x = 300 + 220 * sin(u).toFloat(); val y = 170 - 90 * sin(2 * u).toFloat(); if (i == 0) p.moveTo(x, y) else p.lineTo(x, y) }
                cv.drawPath(p, stroke)
                val u = 2 * PI * ((tt / 12.0) % 1.0)
                val roll = 60 * sin(u / 2) * sin(u / 2); val pitch = 25 * sin(3 * u)
                phone(cv, 300 + 220 * sin(u).toFloat(), 170 - 90 * sin(2 * u).toFloat(), roll.toFloat(), 0.55f * cos(Math.toRadians(pitch)).toFloat().coerceAtLeast(0.7f))
            }
            Scene.SELF -> {
                stroke.color = Color.GRAY; stroke.strokeWidth = 4f; cv.drawLine(60f, 230f, 540f, 230f, stroke)
                phone(cv, 300f, 200f, 90f)                                   // lying flat, seen from above: top to the left
                if (((tt / 1.5).toInt() % 2) == 0) waves(cv, 230f, 200f, 180f) else waves(cv, 370f, 200f, 0f)
                txt.color = Color.WHITE; cv.drawText("clicks from each end in turn", 300f, 290f, txt)
            }
            Scene.MIC_TOP, Scene.MIC_BOTTOM, Scene.MIC_SCREEN -> {
                speaker(cv, 470f, 170f); waves(cv, 440f, 170f, 180f, orange, 90f)
                when (scene) {
                    Scene.MIC_TOP -> phone(cv, 160f, 170f, 90f)            // top points right, at the speaker
                    Scene.MIC_BOTTOM -> phone(cv, 160f, 170f, -90f)        // bottom points right
                    else -> { phone(cv, 160f, 170f, 0f, 1.2f, edgeOn = true); txt.color = blue; cv.drawText("screen faces the speaker", 160f, 270f, txt); txt.color = Color.WHITE }
                }
                arrow(cv, 240f, 260f, 420f, 260f); arrow(cv, 420f, 260f, 240f, 260f)
                cv.drawText("30 to 50 cm", 330f, 295f, txt)
                cv.drawText(when (scene) { Scene.MIC_TOP -> "TOP of the phone towards it"; Scene.MIC_BOTTOM -> "BOTTOM of the phone towards it"; else -> "phone upright" }, 160f, 72f, txt)
            }
            Scene.SNAP_TOP, Scene.SNAP_BOTTOM -> {
                // phone on the left, the snap and its label on the right: nothing can overlap the caption below
                if (scene == Scene.SNAP_TOP) {
                    phone(cv, 240f, 210f, 0f, 1.1f); star(cv, 240f, 105f, "")
                    txt.color = orange; txt.textAlign = Paint.Align.LEFT; cv.drawText("snap here,", 290f, 100f, txt); cv.drawText("10 cm above the top", 290f, 130f, txt)
                } else {
                    phone(cv, 240f, 150f, 0f, 1.1f); star(cv, 240f, 255f, "")
                    txt.color = orange; txt.textAlign = Paint.Align.LEFT; cv.drawText("snap here,", 290f, 250f, txt); cv.drawText("10 cm below the bottom", 290f, 280f, txt)
                }
                txt.textAlign = Paint.Align.CENTER; txt.color = Color.WHITE
            }
            Scene.MARK -> {
                stroke.color = Color.WHITE; stroke.strokeWidth = 5f
                if (target == "speaker") speaker(cv, 420f, 180f) else { fill.color = Color.argb(120, 255, 255, 255); cv.drawRoundRect(RectF(380f, 120f, 520f, 240f), 12f, 12f, fill); cv.drawText(target, 450f, 186f, txt) }
                val k = if (still) 1f else (0.5f + 0.5f * sin(tt * 2.5).toFloat()).coerceIn(0f, 1f)
                phone(cv, 300f + 60f * k, 180f, 90f)                       // the top, with the camera, goes to the target
                fill.color = blue; cv.drawCircle(300f + 60f * k + 56f, 166f, 7f, fill)
                cv.drawText("camera touches the $target, then tap Mark", 300f, 300f, txt)
            }
            Scene.STEPBACK -> {
                stroke.color = green; stroke.strokeWidth = 5f; stroke.pathEffect = DashPathEffect(floatArrayOf(18f, 14f), 0f)
                cv.drawCircle(300f, 190f, 130f, stroke); stroke.pathEffect = null
                fill.color = orange; cv.drawCircle(300f, 190f, 12f, fill); cv.drawText(target, 300f, 228f, txt)
                fill.color = Color.WHITE; cv.drawCircle(300f, 320f, 16f, fill)  // you, on the ring
                arrow(cv, 300f, 300f, 300f, 240f)
                txt.color = green; cv.drawText("stand on the ring: %.1f m".format(distance), 300f, 380f, txt); txt.color = Color.WHITE
                cv.drawText("seen from above", 300f, 40f, txt)
            }
            Scene.KNOCK -> {
                stroke.color = Color.GRAY; stroke.strokeWidth = 4f; cv.drawLine(40f, 300f, 300f, 300f, stroke)
                val up = if (still) 0f else (if (((tt * 2) % 1.0) < 0.3) 0f else 18f)
                fill.color = Color.WHITE; cv.drawCircle(150f, 280f - up, 20f, fill)   // the knuckle
                if (up == 0f || still) waves(cv, 150f, 300f, 270f)
                val sx = if (still) 0f else (50f * sin(tt * 1.4)).toFloat()
                phone(cv, 440f + sx, 200f, 0f)
                arrow(cv, 380f, 320f, 330f, 320f); arrow(cv, 500f, 320f, 550f, 320f)
                cv.drawText("knock twice a second", 150f, 350f, txt); cv.drawText("40 to 70 cm away, moving", 440f, 370f, txt)
            }
            Scene.NONE -> {}
        }
        // caption and progress
        txt.color = Color.WHITE
        caption.forEachIndexed { i, line -> cv.drawText(line, 300f, 395f - (caption.size - 1 - i) * 30f - (if (progress >= 0) 30f else 0f), txt) }
        if (progress >= 0) {
            fill.color = Color.argb(90, 255, 255, 255); cv.drawRoundRect(RectF(60f, 392f, 540f, 404f), 6f, 6f, fill)
            fill.color = orange; cv.drawRoundRect(RectF(60f, 392f, 60f + 480f * progress.coerceIn(0f, 1f), 404f), 6f, 6f, fill)
        }
        cv.restore()
        if (!still && visibility == VISIBLE) postInvalidateOnAnimation()
    }
}
