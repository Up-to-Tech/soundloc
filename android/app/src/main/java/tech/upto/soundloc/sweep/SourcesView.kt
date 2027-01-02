package tech.upto.soundloc.sweep

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View

/** One card per source: what it sounds like, where it is, the facts behind it, its spectrum and when it was heard. */
class SourcesView(c: Context) : View(c) {
    class Card(val n: Int, val band: Int, val what: String, val confidence: Double, val examples: String, val where: String,
               val facts: String, val excess: FloatArray?, val heard: List<Boolean>, val echo: String?)

    var cards: List<Card> = emptyList()
        set(v) { field = v; invalidate() }

    private val bandCol = intArrayOf(Color.rgb(178, 132, 255), Color.rgb(89, 182, 255), Color.rgb(255, 138, 76), Color.rgb(255, 214, 102))
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val t = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    /** Wrap [s] into lines no wider than [w]. */
    private fun wrap(s: String, w: Float): List<String> {
        val out = ArrayList<String>(); var line = ""
        for (word in s.split(" ")) { val tryL = if (line.isEmpty()) word else "$line $word"; if (t.measureText(tryL) > w && line.isNotEmpty()) { out.add(line); line = word } else line = tryL }
        if (line.isNotEmpty()) out.add(line); return out
    }

    override fun onDraw(cv: Canvas) {
        cv.drawColor(Color.argb(240, 11, 15, 20))
        val pad = 28f; var y = 56f; val w = width - 2 * pad
        t.textSize = 40f; t.isFakeBoldText = true; cv.drawText("What and where", pad, y, t); t.isFakeBoldText = false
        y += 40f; t.textSize = 26f; t.color = Color.argb(180, 255, 255, 255)
        cv.drawText("\"Sounds like\": plain rules on each source's own sound, not certainties · tap to close", pad, y, t); t.color = Color.WHITE
        y += 24f
        if (cards.isEmpty()) { y += 50f; t.textSize = 32f; cv.drawText("No source to describe yet: press Full analysis after a sweep.", pad, y, t); return }
        for (c in cards) {
            if (y > height - 160) break
            y += 24f
            val top = y
            // number disc
            p.style = Paint.Style.FILL; p.color = if (c.band in bandCol.indices) bandCol[c.band] else Color.WHITE
            cv.drawCircle(pad + 26, y + 26, 26f, p); t.color = Color.BLACK; t.textSize = 30f; t.textAlign = Paint.Align.CENTER; cv.drawText("${c.n}", pad + 26, y + 37, t)
            t.textAlign = Paint.Align.LEFT; t.color = Color.WHITE
            val x = pad + 70
            t.textSize = 36f; t.isFakeBoldText = true; cv.drawText("${c.what}  ${(c.confidence * 100).toInt()}%", x, y + 36, t); t.isFakeBoldText = false
            y += 50f; t.textSize = 28f
            t.color = Color.rgb(255, 214, 102); for (l in wrap("Where: ${c.where}", w - 70)) { y += 34f; cv.drawText(l, x, y, t) }
            t.color = Color.argb(220, 255, 255, 255)
            if (c.examples.isNotEmpty()) for (l in wrap("Could be: ${c.examples}", w - 70)) { y += 34f; cv.drawText(l, x, y, t) }
            t.color = Color.argb(170, 255, 255, 255)
            for (l in wrap(c.facts, w - 70)) { y += 34f; cv.drawText(l, x, y, t) }
            c.echo?.let { t.color = Color.rgb(255, 138, 76); for (l in wrap(it, w - 70)) { y += 34f; cv.drawText(l, x, y, t) } }
            // spectrum of its own sound (above the room's background), 150 Hz - 12 kHz
            val ex = c.excess
            if (ex != null) {
                y += 16f; val h = 70f; val bw = (w - 70) / ex.size; val mx = maxOf(6f, ex.maxOrNull() ?: 6f)
                p.color = if (c.band in bandCol.indices) bandCol[c.band] else Color.WHITE
                for (b in ex.indices) { val bh = h * (ex[b] / mx).coerceIn(0f, 1f); cv.drawRect(x + b * bw, y + h - bh, x + (b + 1) * bw - 2, y + h, p) }
                t.textSize = 22f; t.color = Color.argb(150, 255, 255, 255)
                cv.drawText("150 Hz", x, y + h + 24, t); t.textAlign = Paint.Align.CENTER; cv.drawText("1.3 kHz", x + (w - 70) * 0.5f, y + h + 24, t)
                t.textAlign = Paint.Align.RIGHT; cv.drawText("12 kHz", x + w - 70, y + h + 24, t); t.textAlign = Paint.Align.LEFT
                y += h + 30f
            }
            if (c.heard.isNotEmpty()) {
                y += 12f; val bw = minOf(26f, (w - 70 - 120) / c.heard.size); t.textSize = 24f; t.color = Color.argb(170, 255, 255, 255)
                cv.drawText("heard", x, y + 14, t)
                for ((i, on) in c.heard.withIndex()) { p.color = if (on) Color.rgb(255, 138, 76) else Color.argb(60, 255, 255, 255); cv.drawRect(x + 80 + i * bw, y, x + 80 + (i + 1) * bw - 4, y + 18, p) }
                y += 24f
            }
            p.color = Color.argb(40, 255, 255, 255); cv.drawRect(pad, y + 14, width - pad, y + 16, p)
            y += 16f
            if (y - top < 10) y = top + 10
        }
        t.color = Color.WHITE
    }
}
