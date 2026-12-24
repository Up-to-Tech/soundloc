package tech.upto.soundloc.sweep

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The test bench: a mic physics test (is the timing between the two channels physical?) and
 * standard cases with a known answer, scored against pass marks and against what the simulation
 * expects, ending in a verdict per use case.  Pure Kotlin, so it is unit-tested.
 */
object Bench {
    /** A standard test.  [passCm]: max median position error; [passDeg]: max median direction error
     *  (used instead of position when [byDirection]).  [simCm]/[simDeg]: simulated medians (NaN: none). */
    data class Case(val id: String, val title: String, val sound: String, val distance: Double, val sources: Int,
                    val passCm: Double, val passDeg: Double, val byDirection: Boolean,
                    val simCm: Double, val simDeg: Double, val useCase: String, val howTo: String)

    val CASES = listOf(
        Case("noise1", "Noise at 1 m", "Noise", 1.0, 1, 10.0, 5.0, false, 2.4, 0.7, "Steady broadband sounds: fans, hissing, draughts",
            "One speaker playing Noise."),
        Case("noise2", "Noise at 2 m", "Noise", 2.0, 1, 40.0, 5.0, true, 16.0, 0.9, "Steady sounds from a distance (direction)",
            "One speaker playing Noise. Judged on direction: the distance blurs beyond 1.5 m."),
        Case("whine1", "Whine at 1 m", "Whine", 1.0, 1, 15.0, 5.0, false, 4.2, 0.9, "Whines: bearings, belts",
            "One speaker playing Whine."),
        Case("hum1", "Hum at 1 m", "Hum", 1.0, 1, 20.0, 8.0, false, 3.8, 0.6, "Hums: motors, transformers",
            "One speaker playing Hum."),
        Case("clicks1", "Clicks at 1 m", "Clicks", 1.0, 1, 15.0, 8.0, false, Double.NaN, Double.NaN, "Clicks: ticking, knocks, mice",
            "One speaker playing Clicks."),
        Case("two", "Two sources", "Noise + Whine", 1.2, 2, 20.0, 8.0, false, Double.NaN, Double.NaN, "Several sources at once",
            "Two speakers about 1.5 m apart, one playing Noise and one Whine (a laptop and a second phone work)."))

    /** One run of a case: worst error over its sources (cm), direction error (deg), uncertainty, sources found. */
    data class Run(val errCm: Double, val dirDeg: Double, val spreadCm: Double, val found: Int, val orderMargin: Double)

    fun passed(c: Case, r: Run) = if (c.byDirection) r.dirDeg <= c.passDeg else r.errCm <= c.passCm

    fun median(v: List<Double>): Double { if (v.isEmpty()) return Double.NaN; val s = v.sorted(); return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2 }

    /** Score one run: match each true source to the nearest found source. */
    fun score(truths: List<DoubleArray>, found: List<DoubleArray>, centre: DoubleArray, spreadCm: Double, margin: Double): Run {
        var worst = 0.0; var worstDir = 0.0
        for (t in truths) {
            val f = found.minByOrNull { SweepMath.norm(SweepMath.sub(it, t)) }
            if (f == null) { worst = Double.POSITIVE_INFINITY; worstDir = 180.0; continue }
            worst = maxOf(worst, SweepMath.norm(SweepMath.sub(f, t)) * 100)
            val u = SweepMath.unit(SweepMath.sub(f, centre)); val v = SweepMath.unit(SweepMath.sub(t, centre))
            worstDir = maxOf(worstDir, Math.toDegrees(Math.acos((u[0] * v[0] + u[1] * v[1] + u[2] * v[2]).coerceIn(-1.0, 1.0))))
        }
        return Run(worst, worstDir, spreadCm, found.size, margin)
    }

    // ------------------------------------------------------------------ mic physics
    /** One mic source measured with the speaker at the top, at the bottom and broadside. */
    data class MicRow(val name: String, val tauTop: Double, val tauBottom: Double, val tauSide: Double, val coherence: Double,
                      val expectedCm: Double?) {
        val spacingCm get() = SweepMath.C * (tauTop - tauBottom) / 2 * 100      // signed: + when channel 1 is the top mic
        val offsetUs get() = (tauTop + tauBottom) / 2 * 1e6
        val sideCm get() = SweepMath.C * (tauSide - (tauTop + tauBottom) / 2) * 100
        val physical get() = coherence >= 0.3 && abs(sideCm) <= 2.5 &&
            (if (expectedCm != null) abs(abs(spacingCm) - expectedCm) <= 2.5 else abs(spacingCm) in 8.0..20.0)
        fun line() = "$name: spacing ${"%.1f".format(abs(spacingCm))} cm" + (expectedCm?.let { " (expected ${"%.1f".format(it)})" } ?: "") +
            ", side ${"%.1f".format(sideCm)} cm (expected 0), coherence ${"%.2f".format(coherence)}, channel 1 is the ${if (spacingCm > 0) "top" else "bottom"} mic → " +
            if (physical) "physical ✓" else "not physical ✗"
    }

    /** The physical row closest to the expected spacing, or null. */
    fun bestMic(rows: List<MicRow>) = rows.filter { it.physical }.minByOrNull { r -> r.expectedCm?.let { abs(abs(r.spacingCm) - it) } ?: abs(abs(r.spacingCm) - 14.0) }

    // ------------------------------------------------------------------ report card
    fun report(version: String, phone: String, mic: List<MicRow>, runs: Map<String, List<Run>>, ultrasound: String? = null): List<String> {
        val out = ArrayList<String>()
        out.add(version); out.add(phone); out.add("")
        out.add("1. Mic physics (is the timing between the two channels physical?)")
        if (mic.isEmpty()) out.add("   not run")
        else { mic.forEach { out.add("   " + it.line()) }
            out.add("   → " + (bestMic(mic)?.let { "usable: ${it.name}" } ?: "NO physical source: the built-in mics cannot locate sounds on this phone")) }
        out.add(""); out.add("2. Standard cases (median of runs; pass mark; simulation)")
        val good = LinkedHashSet<String>(); val bad = LinkedHashSet<String>(); val untested = LinkedHashSet<String>()
        for (c in CASES) {
            val rs = runs[c.id].orEmpty()
            if (rs.isEmpty()) { out.add("   ${c.title}: not run"); untested.add(c.useCase); continue }
            val e = median(rs.map { it.errCm }); val d = median(rs.map { it.dirDeg })
            val ok = rs.count { passed(c, it) } * 2 > rs.size
            val mark = if (c.byDirection) "direction ≤ ${c.passDeg.roundToInt()}°" else "≤ ${c.passCm.roundToInt()} cm"
            val sim = if (c.simCm.isNaN()) "" else "; simulated ${"%.0f".format(c.simCm)} cm, ${"%.1f".format(c.simDeg)}°"
            out.add("   ${c.title}: ${rs.size} run(s), error ${fmtCm(e)}, direction ${"%.1f".format(d)}° (pass $mark$sim) → ${if (ok) "PASS" else "FAIL"}")
            if (ok) good.add(c.useCase) else bad.add(c.useCase)
        }
        bad.forEach { good.remove(it) }
        out.add(""); out.add("3. Verdict")
        val physical = mic.isEmpty() || bestMic(mic) != null
        if (!physical) out.add("   This phone is NOT good enough with its built-in mics: no source gives physical timing. An external two-mic accessory is needed.")
        else {
            out.add("   Good enough for: " + (if (good.isEmpty()) "nothing tested yet" else good.joinToString("; ")))
            if (bad.isNotEmpty()) out.add("   Not good enough for: " + bad.joinToString("; "))
            if (untested.isNotEmpty()) out.add("   Not tested: " + untested.joinToString("; "))
            if (ultrasound != null) out.add("   Ultrasound (air and gas leaks): $ultrasound")
        }
        return out
    }

    private fun fmtCm(e: Double) = if (e.isInfinite()) "missed" else "${"%.0f".format(e)} cm"
}
