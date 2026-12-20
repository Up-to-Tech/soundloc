package tech.upto.soundloc.sweep

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.*

/** The Kotlin port must locate a simulated sweep as the web page does (docs/sweep/sweep-core.js demo). */
class SweepMathTest {
    private var seed = 7L
    private fun rnd(): Double { seed = (seed * 1103515245 + 12345) and 0x7fffffff; return seed / 2147483647.0 }
    private fun g() = sqrt(-2 * ln(rnd() + 1e-12)) * cos(2 * PI * rnd())

    @Test fun findsSimulatedSource() {
        val fs = 48000.0; val n = 4096; val sp = 0.15; val N = 120; val C = SweepMath.C
        val src = doubleArrayOf(0.35, 1.0, -1.6); val img = doubleArrayOf(0.35, -1.0, -1.6)
        val meas = ArrayList<SweepMath.Meas>()
        for (i in 0 until N) {
            val u = 2 * PI * i / (N - 1)
            val pos = doubleArrayOf(0.5 * sin(u), 1.3 + 0.25 * sin(2 * u), 0.1 * cos(u))
            val roll = Math.toRadians(60.0) * sin(u / 2).pow(2); val pitch = Math.toRadians(25.0) * sin(3 * u)
            val a = SweepMath.unit(doubleArrayOf(sin(roll), cos(roll) * cos(pitch), -cos(roll) * sin(pitch)))
            val mid = SweepMath.add(pos, SweepMath.scl(a, -0.06))
            val mics = listOf(SweepMath.sub(mid, SweepMath.scl(a, sp / 2)), SweepMath.add(mid, SweepMath.scl(a, sp / 2)))
            val m = 2 * n; val re = Array(2) { DoubleArray(m) }; val im = Array(2) { DoubleArray(m) }
            for (f in 1 until m / 2) {
                val sr = g(); val si = g(); val w = 2 * PI * f / m * fs
                for (k in 0..1) {
                    var r = 0.0; var q = 0.0
                    for ((p, gain) in listOf(src to 1.0, img to 0.5)) {
                        val d = SweepMath.norm(SweepMath.sub(p, mics[k])); val ph = -w * d / C; r += gain / d * cos(ph); q += gain / d * sin(ph)
                    }
                    re[k][f] = sr * r - si * q; im[k][f] = sr * q + si * r; re[k][m - f] = re[k][f]; im[k][m - f] = -im[k][f]
                }
            }
            for (k in 0..1) SweepMath.fft(re[k], im[k], true)
            val x0 = DoubleArray(n) { re[0][it + n / 2] }; val x1 = DoubleArray(n) { re[1][it + n / 2] }
            val sd = sqrt(x0.sumOf { it * it } / n) * 0.1
            for (k in 0 until n) { x0[k] += g() * sd; x1[k] += g() * sd }
            val cands = SweepMath.windowCandidates(x0, x1, fs, sp, 0.0)
            val pn = SweepMath.add(pos, doubleArrayOf(g() * 0.01, g() * 0.01, g() * 0.01))
            val an = SweepMath.unit(SweepMath.add(a, SweepMath.scl(doubleArrayOf(g(), g(), g()), PI / 180)))
            meas.add(SweepMath.Meas(pn, an, cands))
        }
        val r = SweepMath.solve(meas, sp)!!
        val e = SweepMath.norm(SweepMath.sub(r.point, src))
        println("error ${"%.1f".format(e * 100)} cm, spread ${"%.1f".format(r.spread * 100)} cm, distance ${"%.2f".format(r.distance)} m")
        assertTrue("error $e", e < 0.05)
    }
}
