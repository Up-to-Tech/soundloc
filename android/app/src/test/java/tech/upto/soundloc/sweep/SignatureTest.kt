package tech.upto.soundloc.sweep

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.*

/** Synthetic sounds through the signature and the rules: each must come out as what it is. */
class SignatureTest {
    private var seed = 11L
    private fun rnd(): Double { seed = (seed * 1103515245 + 12345) and 0x7fffffff; return seed / 2147483647.0 }
    private fun g() = sqrt(-2 * ln(rnd() + 1e-12)) * cos(2 * PI * rnd())
    private val fs = 48000.0; private val n = 4096

    /** Noise kept between [lo] and [hi] Hz (by FFT). */
    private fun bandNoise(lo: Double, hi: Double, len: Int = n): DoubleArray {
        var m = 1; while (m < len) m *= 2
        val re = DoubleArray(m) { g() }; val im = DoubleArray(m)
        SweepMath.fft(re, im, false)
        for (k in 0 until m) { val f = min(k, m - k) * fs / m; if (f < lo || f > hi) { re[k] = 0.0; im[k] = 0.0 } }
        SweepMath.fft(re, im, true)
        val s = sqrt(re.take(len).sumOf { it * it } / len)
        return DoubleArray(len) { re[it] / s }
    }

    private fun room() = bandNoise(150.0, 12000.0).map { it * 0.02 }.toDoubleArray()   // quiet background

    /** [make] gives the window starting at sample t0 of a long sound; both channels get the same signal (the signature ignores direction). */
    private fun sig(windows: Int, make: (Long) -> DoubleArray, clicks: List<Double> = emptyList(), share: Double = 1.0): Signature.What {
        val own = (0 until windows).map { w -> val x = make(w.toLong() * n); val r = room(); val y = DoubleArray(n) { x[it] + r[it] }; Signature.window(y, y, fs) }
        val bg = (0 until 20).map { val r = room(); Signature.window(r, r, fs) }
        val s = Signature.build(own, bg, clicks, share)!!
        val what = Signature.classify(s)
        println("%-32s -> %s (%.0f%%): %s".format(label, what.label, what.confidence * 100, what.facts))
        return what
    }
    private var label = ""

    @Test fun hissIsALeak() { label = "hiss 5-12 kHz, steady"; assertEquals("hiss", sig(40, { bandNoise(5000.0, 12000.0).map { it * 0.5 }.toDoubleArray() }).label) }

    @Test fun toneWithHarmonicsIsAMotor() {
        label = "120 Hz + harmonics, steady"
        val w = sig(40, { t0 -> DoubleArray(n) { i -> val t = (t0 + i) / fs; (1..5).sumOf { k -> sin(2 * PI * 120 * k * t + k) / k } * 0.5 + 0.05 * g() } })
        assertEquals("motor, fan or engine", w.label)
        assertTrue(w.facts.contains("tone 120 Hz"))
    }

    @Test fun mainsToneIsAHum() {
        label = "50 Hz family (150, 200, 250)"
        assertEquals("electrical hum", sig(40, { t0 -> DoubleArray(n) { i -> val t = (t0 + i) / fs; (3..5).sumOf { k -> sin(2 * PI * 50 * k * t + k) } * 0.3 + 0.05 * g() } }).label)
    }

    @Test fun highToneIsAWhine() {
        label = "3.2 kHz tone"
        assertEquals("whine or whistle", sig(40, { t0 -> DoubleArray(n) { i -> sin(2 * PI * 3200 * (t0 + i) / fs) * 0.3 + 0.03 * g() } }).label)
    }

    @Test fun irregularClicksAreCrackling() {
        label = "irregular clicks"
        val times = ArrayList<Double>(); var t = 0.0; repeat(12) { t += 0.2 + rnd() * 1.5; times.add(t) }
        assertEquals("crackling, tapping or scratching", sig(20, { DoubleArray(n) { i -> if (i in 1000..1040) g() * 3 else 0.0 } }, times, 0.3).label)
    }

    @Test fun regularClicksAreDripping() {
        label = "a click every 0.8 s"
        assertEquals("regular ticking or dripping", sig(20, { DoubleArray(n) { i -> if (i in 2000..2040) g() * 3 else 0.0 } }, (1..10).map { it * 0.8 }, 0.3).label)
    }

    @Test fun pitchedSyllablesAreAVoice() {
        label = "voice: pitch 110-200 Hz, syllables"
        // each window a vowel: harmonics of a pitch that changes from window to window, louder around 500-2500 Hz, with a syllable envelope
        assertEquals("voice, TV or music", sig(40, { t0 -> val f0 = 110 + 90 * rnd(); val env = 0.05 + abs(sin(2 * PI * 4 * t0 / fs)) * (if ((t0 / n) % 5 == 0L) 0.1 else 1.0)
            val ph = DoubleArray(25) { 2 * PI * rnd() }
            DoubleArray(n) { i -> var v = 0.0; for (k in 1..24) { val f = k * f0; val a = if (f in 500.0..2500.0) 1.0 else 0.3; v += a / sqrt(k.toDouble()) * sin(2 * PI * f * (t0 + i) / fs + ph[k]) }; 0.2 * env * v } }, share = 0.5).label)
    }

    @Test fun varyingNoiseWithoutPitchIsAMachine() {
        label = "dishwasher: 200-3000 Hz, sloshing"
        // water splashing inside a machine: broadband, its level wandering from window to window, no pitch
        assertEquals("water or a machine cycle", sig(40, { t0 -> val env = 0.1 + 0.9 * abs(sin(2 * PI * 0.7 * t0 / fs + rnd()))
            bandNoise(200.0, 3000.0).map { it * env }.toDoubleArray() }, share = 0.5).label)
    }

    @Test fun windowsGoToTheirSource() {
        // A at one place, B at another: each window's candidate matches one of them
        val A = doubleArrayOf(0.5, 1.0, -1.5); val B = doubleArrayOf(-1.2, 0.6, -0.8)
        val ms = (0 until 100).map { i ->
            val u = 2 * PI * i / 100; val pos = doubleArrayOf(0.5 * sin(u), 1.2, 0.1 * cos(u)); val ax = SweepMath.unit(doubleArrayOf(cos(3 * u), sin(u), 0.3))
            val src = if (i % 2 == 0) A else B; val s = 0.075
            val c = (SweepMath.norm(SweepMath.sub(src, SweepMath.sub(pos, SweepMath.scl(ax, s)))) - SweepMath.norm(SweepMath.sub(src, SweepMath.add(pos, SweepMath.scl(ax, s))))) / 0.15
            SweepMath.Meas(pos, ax, listOf(SweepMath.Cand(c, 1.0)))
        }
        val at = Signature.attribute(ms, listOf(A, B), 0.15)
        val right = at.indices.count { at[it] == it % 2 }; val wrong = at.indices.count { at[it] >= 0 && at[it] != it % 2 }
        println("attribution: $right right, $wrong wrong, ${at.count { it == -2 }} fit both, of ${at.size}")
        assertTrue(right >= 70 && wrong == 0)
    }

    @Test fun whereReadsLikeARoom() {
        val cam = doubleArrayOf(0.0, 1.4, 0.0); val fwd = doubleArrayOf(0.0, 0.0, -1.0)
        val t = Signature.whereText(doubleArrayOf(1.0, 0.5, -1.0), cam, fwd, 0.0)
        println("where: $t")
        assertEquals("1.4 m ahead-right, 0.5 m above the floor", t)
    }
}
