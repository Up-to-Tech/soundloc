package tech.upto.soundloc.sweep

import org.junit.Test
import kotlin.math.*
import kotlin.random.Random
import org.junit.Assert.assertTrue

class SpeedTest {
    var refQ = 0.0
    /** Stereo window -> up to k candidates; tau = t_ch0 - t_ch1, cos = C*(tau-offset)/spacing. */
    fun refCandidates(x0: DoubleArray, x1: DoubleArray, fs: Double, spacing: Double, offset: Double,
                         k: Int = 3, lo: Double = 200.0, hi: Double = 8000.0, up: Int = 8,
                         beta: Double = 0.8, rel: Double = 0.5): List<SweepMath.Cand> {
        val n = x0.size
        var m = 1; while (m < 2 * n) m *= 2
        val ar = DoubleArray(m); val ai = DoubleArray(m); val br = DoubleArray(m); val bi = DoubleArray(m)
        for (i in 0 until n) { val w = 0.5 - 0.5 * cos(2 * PI * i / (n - 1)); ar[i] = x0[i] * w; br[i] = x1[i] * w }
        SweepMath.fft(ar, ai, false); SweepMath.fft(br, bi, false)
        val M = m * up; val re = DoubleArray(M); val im = DoubleArray(M)
        val f0 = ceil(lo / fs * m).toInt(); val f1 = floor(min(hi, fs / 2 - 1) / fs * m).toInt()
        for (f in f0..f1) {
            val cr = ar[f] * br[f] + ai[f] * bi[f]; val ci = ai[f] * br[f] - ar[f] * bi[f]
            val g = 1 / (hypot(cr, ci).pow(beta) + 1e-12)
            re[f] = cr * g; im[f] = ci * g; re[M - f] = cr * g; im[M - f] = -ci * g
        }
        SweepMath.fft(re, im, true)
        val span = abs(spacing) / SweepMath.C * 1.1
        val l0 = floor((offset - span) * fs * up).toInt(); val l1 = ceil((offset + span) * fs * up).toInt()
        val v = DoubleArray(l1 - l0 + 1) { re[(((l0 + it) % M) + M) % M] }
        val mx = v.maxOrNull() ?: return emptyList()
        if (mx <= 0) return emptyList()
        val peaks = (1 until v.size - 1).filter { v[it] >= v[it - 1] && v[it] > v[it + 1] }.sortedByDescending { v[it] }
        val out = ArrayList<SweepMath.Cand>()
        refQ = 0.0
        if (peaks.isNotEmpty()) {
            // PHAT coherence at the best lag: mean of cos(phase error) over the band
            val lag = (l0 + peaks[0]).toDouble() / up; var sc = 0.0; var nb = 0
            for (f in f0..f1) {
                val cr = ar[f] * br[f] + ai[f] * bi[f]; val ci = ai[f] * br[f] - ar[f] * bi[f]; val mg = hypot(cr, ci)
                if (mg <= 0) continue
                val ph = 2 * PI * f * lag / m
                sc += (cr * cos(ph) - ci * sin(ph)) / mg; nb++
            }
            refQ = if (nb > 0) max(0.0, sc / nb) else 0.0
        }
        for (i in peaks.take(k)) {
            if (v[i] < rel * v[peaks[0]]) break
            val y0 = v[i - 1]; val y1 = v[i]; val y2 = v[i + 1]; val d = y0 - 2 * y1 + y2
            val li = l0 + i + (if (d < 0) 0.5 * (y0 - y2) / d else 0.0)
            val tau = li / (fs * up)
            out.add(SweepMath.Cand((SweepMath.C * (tau - offset) / spacing).coerceIn(-1.05, 1.05), v[i]))
        }
        return out
    }


    @Test fun sameAnswersAsTheUpsampledInverseFft() {
        val r = Random(7); var worst = 0.0; var worstQ = 0.0; var nCmp = 0; var missing = 0
        for (trial in 0 until 300) {
            val fs = if (trial % 2 == 0) 48000.0 else 96000.0; val n = 4096
            val d = r.nextDouble(-18.0, 18.0) * fs / 48000; val noise = r.nextDouble(0.05, 1.5)
            val s = DoubleArray(n + 64) { r.nextDouble(-1.0, 1.0) }
            fun at(t: Double): Double { val i = floor(t).toInt(); val fr = t - i; return s[i.coerceIn(0, s.size - 1)] * (1 - fr) + s[(i + 1).coerceIn(0, s.size - 1)] * fr }
            val x0 = DoubleArray(n) { at(it + 32.0) + noise * r.nextDouble(-1.0, 1.0) }; val x1 = DoubleArray(n) { at(it + 32.0 - d) + noise * r.nextDouble(-1.0, 1.0) }
            for (b in SweepMath.BANDS) {
                val hi = min(b.second, fs / 2 - 1)
                val a = refCandidates(x0, x1, fs, 0.143, 0.0, k = 3, lo = b.first, hi = hi); val qa = refQ
                val c = SweepMath.windowCandidates(x0, x1, fs, 0.143, 0.0, k = 3, lo = b.first, hi = hi); val qc = SweepMath.lastQuality
                if (a.isEmpty()) continue
                if (c.isEmpty()) { missing++; continue }
                worst = max(worst, abs(a[0].cos - c[0].cos)); worstQ = max(worstQ, abs(qa - qc)); nCmp++
            }
        }
        println("speed: compared %d band-windows, best candidate worst |cos diff| %.4f, coherence worst diff %.3f, %d missing".format(nCmp, worst, worstQ, missing))
        assertTrue(worst < 0.01 && worstQ < 0.05 && missing == 0)
    }

    @Test fun perWindowCost() {
        for (fs in listOf(48000.0, 96000.0)) {
            val r = Random(1); val n = 4096
            val x0 = DoubleArray(n) { r.nextDouble(-1.0, 1.0) }; val x1 = DoubleArray(n) { if (it >= 20) x0[it - 20] * 0.8 + r.nextDouble(-0.2, 0.2) else 0.0 }
            repeat(50) { SweepMath.bandCandidates(x0, x1, fs, 0.143, 0.0, SweepMath.BANDS, SweepMath.BANDS.indices.toList()); Signature.window(x0, x1, fs) }
            var t = System.nanoTime(); repeat(200) { SweepMath.bandCandidates(x0, x1, fs, 0.143, 0.0, SweepMath.BANDS, SweepMath.BANDS.indices.toList()) }
            val a = (System.nanoTime() - t) / 200 / 1e6
            t = System.nanoTime(); repeat(200) { Signature.window(x0, x1, fs) }
            val b = (System.nanoTime() - t) / 200 / 1e6
            val c = SweepMath.bandCandidates(x0, x1, fs, 0.143, 0.0, SweepMath.BANDS, SweepMath.BANDS.indices.toList()).first
            println("speed fs=%.0f: candidates %.2f ms, signature %.2f ms, window lasts %.1f ms; cands %s".format(fs, a, b, n / fs * 1000, c.map { "%.3f/%d".format(it.cos, it.band) }))
        }
    }
}
