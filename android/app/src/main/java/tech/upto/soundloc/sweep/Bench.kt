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
                    val simCm: Double, val simDeg: Double, val useCase: String, val howTo: String,
                    val oneDevice: Boolean = false, val target: String = "speaker")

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
            "Two speakers about 1.5 m apart, one playing Noise and one Whine (a laptop and a second phone work)."),
        // one device only: the sound comes from your hand or from something already in the room
        Case("knock", "Knock at arm's length", "Knocks", 0.5, 1, 10.0, 8.0, false, Double.NaN, Double.NaN, "Clicks: ticking, knocks, mice",
            "Pick a hard spot you can knock on with a knuckle: a table top or a door.", oneDevice = true, target = "spot"),
        Case("house", "Household sound at 1 m", "A steady sound in the room", 1.0, 1, 15.0, 5.0, false, Double.NaN, Double.NaN, "Steady broadband sounds: fans, hissing, draughts",
            "Pick a steady sound already in the room: a fridge, an extractor fan, a running tap, a computer fan.", oneDevice = true, target = "source"))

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

    /** Mic self-test with the phone's own speakers: clicks from one speaker, then the other. */
    data class SelfRow(val name: String, val tauA: List<Double>, val tauB: List<Double>) {
        private fun cm(v: List<Double>) = median(v) * SweepMath.C * 100
        private fun spread(v: List<Double>): Double { val m = median(v); return median(v.map { abs(it - m) }) * SweepMath.C * 100 }
        val aCm get() = cm(tauA)
        val bCm get() = cm(tauB)
        // Up to 25 cm: sound from a speaker reaches a mic on the other face of the phone around the body,
        // a longer path than the mics' spacing (S26 Ultra: -20.0 and +17.3 cm, 14.3 cm apart).
        private fun good(v: List<Double>) = v.size >= 3 && abs(cm(v)) in 5.0..25.0 && spread(v) < 1.5
        /** Both speakers give a clear lag of opposite sign: the two channels are two separate mics. */
        val strong get() = good(tauA) && good(tauB) && Math.signum(aCm) != Math.signum(bCm)
        /** Same clear lag twice: only one speaker played, still a physical delay between the channels. */
        val oneSpeaker get() = !strong && good(tauA) && good(tauB) && abs(aCm - bCm) < 1.0
        val physical get() = strong || oneSpeaker
        fun line() = "$name: first speaker ${fmt(tauA)}, second speaker ${fmt(tauB)} → " +
            when { strong -> "physical ✓ (the lag flips between the two ends)"; oneSpeaker -> "physical, one speaker only (weaker evidence)"; else -> "not physical ✗" }
        private fun fmt(v: List<Double>) = if (v.isEmpty()) "no clicks heard" else "${"%.1f".format(cm(v))} cm (${v.size} clicks, spread ${"%.1f".format(spread(v))} cm)"
    }

    /** The physical row closest to the expected spacing, or null. */
    fun bestMic(rows: List<MicRow>) = rows.filter { it.physical }.minByOrNull { r -> r.expectedCm?.let { abs(abs(r.spacingCm) - it) } ?: abs(abs(r.spacingCm) - 14.0) }

    // ------------------------------------------------------------------ report card
    fun report(version: String, phone: String, mic: List<MicRow>, runs: Map<String, List<Run>>, ultrasound: String? = null,
               self: List<SelfRow> = emptyList()): List<String> {
        val out = ArrayList<String>()
        out.add(version); out.add(phone); out.add("")
        out.add("1. Mic physics (is the timing between the two channels physical?)")
        if (mic.isEmpty()) out.add("   not run")
        else { mic.forEach { out.add("   " + it.line()) }
            out.add("   → " + (bestMic(mic)?.let { "usable: ${it.name}" } ?: "NO physical source: the built-in mics cannot locate sounds on this phone")) }
        out.add("1b. Mic self-test with the phone's own speakers (one device)")
        if (self.isEmpty()) out.add("   not run") else self.forEach { out.add("   " + it.line()) }
        out.add(""); out.add("2. Test cases (median of runs; pass mark; simulation)")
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
        val physical = (mic.isEmpty() && self.isEmpty()) || bestMic(mic) != null || self.any { it.physical }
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
