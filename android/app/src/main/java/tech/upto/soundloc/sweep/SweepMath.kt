package tech.upto.soundloc.sweep

import kotlin.math.*

/**
 * Sweep maths, a port of docs/sweep/sweep-core.js (and soundloc/sweep.py): per-window GCC
 * candidates between the bottom and top mic, then a robust triangulation of the cones from
 * known phone poses.  Pure Kotlin, no Android classes, so it runs in JVM unit tests.
 */
object SweepMath {
    const val C = 343.0

    data class Cand(val cos: Double, val w: Double)
    /** One measurement: where the mics were, the channel-0 -> channel-1 axis, the candidate cosines, and a quality 0..1. */
    data class Meas(val pos: DoubleArray, val axis: DoubleArray, val cands: List<Cand>, val q: Double = 1.0)
    data class Result(val point: DoubleArray, val distance: Double, val spread: Double,
                      val ambiguity: Double, val used: Int, val centre: DoubleArray, val score: Double = 0.0,
                      val flipped: Boolean = false, val orderMargin: Double = 0.0)

    fun fft(re: DoubleArray, im: DoubleArray, inv: Boolean) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var b = n shr 1
            while (j and b != 0) { j = j xor b; b = b shr 1 }
            j = j xor b
            if (i < j) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t }
        }
        var len = 2
        while (len <= n) {
            val a = (if (inv) 2 else -2) * PI / len; val wr = cos(a); val wi = sin(a); val h = len shr 1
            var i = 0
            while (i < n) {
                var cr = 1.0; var ci = 0.0
                for (k in 0 until h) {
                    val p = i + k; val q = p + h
                    val tr = re[q] * cr - im[q] * ci; val ti = re[q] * ci + im[q] * cr
                    re[q] = re[p] - tr; im[q] = im[p] - ti; re[p] += tr; im[p] += ti
                    val t = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = t
                }
                i += len
            }
            len = len shl 1
        }
        if (inv) for (i in 0 until n) { re[i] /= n; im[i] /= n }
    }

    /** Stereo window -> up to k candidates; tau = t_ch0 - t_ch1, cos = C*(tau-offset)/spacing. */
    fun windowCandidates(x0: DoubleArray, x1: DoubleArray, fs: Double, spacing: Double, offset: Double,
                         k: Int = 3, lo: Double = 200.0, hi: Double = 8000.0, up: Int = 8,
                         beta: Double = 0.8, rel: Double = 0.5): List<Cand> {
        val n = x0.size
        var m = 1; while (m < 2 * n) m *= 2
        val ar = DoubleArray(m); val ai = DoubleArray(m); val br = DoubleArray(m); val bi = DoubleArray(m)
        for (i in 0 until n) { val w = 0.5 - 0.5 * cos(2 * PI * i / (n - 1)); ar[i] = x0[i] * w; br[i] = x1[i] * w }
        fft(ar, ai, false); fft(br, bi, false)
        val M = m * up; val re = DoubleArray(M); val im = DoubleArray(M)
        val f0 = ceil(lo / fs * m).toInt(); val f1 = floor(min(hi, fs / 2 - 1) / fs * m).toInt()
        for (f in f0..f1) {
            val cr = ar[f] * br[f] + ai[f] * bi[f]; val ci = ai[f] * br[f] - ar[f] * bi[f]
            val g = 1 / (hypot(cr, ci).pow(beta) + 1e-12)
            re[f] = cr * g; im[f] = ci * g; re[M - f] = cr * g; im[M - f] = -ci * g
        }
        fft(re, im, true)
        val span = abs(spacing) / C * 1.1
        val l0 = floor((offset - span) * fs * up).toInt(); val l1 = ceil((offset + span) * fs * up).toInt()
        val v = DoubleArray(l1 - l0 + 1) { re[(((l0 + it) % M) + M) % M] }
        val mx = v.maxOrNull() ?: return emptyList()
        if (mx <= 0) return emptyList()
        val peaks = (1 until v.size - 1).filter { v[it] >= v[it - 1] && v[it] > v[it + 1] }.sortedByDescending { v[it] }
        val out = ArrayList<Cand>()
        lastQuality = 0.0
        if (peaks.isNotEmpty()) {
            // PHAT coherence at the best lag: mean of cos(phase error) over the band
            val lag = (l0 + peaks[0]).toDouble() / up; var sc = 0.0; var nb = 0
            for (f in f0..f1) {
                val cr = ar[f] * br[f] + ai[f] * bi[f]; val ci = ai[f] * br[f] - ar[f] * bi[f]; val mg = hypot(cr, ci)
                if (mg <= 0) continue
                val ph = 2 * PI * f * lag / m
                sc += (cr * cos(ph) - ci * sin(ph)) / mg; nb++
            }
            lastQuality = if (nb > 0) max(0.0, sc / nb) else 0.0
        }
        for (i in peaks.take(k)) {
            if (v[i] < rel * v[peaks[0]]) break
            val y0 = v[i - 1]; val y1 = v[i]; val y2 = v[i + 1]; val d = y0 - 2 * y1 + y2
            val li = l0 + i + (if (d < 0) 0.5 * (y0 - y2) / d else 0.0)
            val tau = li / (fs * up)
            out.add(Cand((C * (tau - offset) / spacing).coerceIn(-1.05, 1.05), v[i]))
        }
        return out
    }

    /** Coherence of the last window passed to [windowCandidates], 0..1 (not thread-safe: call from one thread). */
    @Volatile var lastQuality = 0.0

    /** Gated GCC-PHAT time difference for one impulsive sound (finger snaps), seconds. */
    fun snapTdoa(a: DoubleArray, b: DoubleArray, na: DoubleArray, nb: DoubleArray, fs: Double): Double {
        fun hp(x: DoubleArray) = DoubleArray(x.size) { if (it == 0) 0.0 else x[it] - x[it - 1] }
        fun first(x: DoubleArray, noise: DoubleArray): Int {
            val sd = sqrt(noise.sumOf { it * it } / max(1, noise.size)); val pk = x.maxOf { abs(it) }
            val th = max(6 * sd, 0.15 * pk); for (i in x.indices) if (abs(x[i]) >= th) return i; return 0
        }
        val A = hp(a); val B = hp(b); val ia = first(A, hp(na)); val ib = first(B, hp(nb))
        val pre = (0.002 * fs).roundToInt(); val post = (0.010 * fs).roundToInt(); val tp = 24
        fun g(x: DoubleArray, i0: Int): DoubleArray {
            val y = DoubleArray(x.size); val s = max(0, i0 - pre); val e = min(x.size, i0 + post)
            for (i in s until e) y[i] = x[i] * minOf(1.0, (i - s + 1).toDouble() / tp, (e - i).toDouble() / tp); return y
        }
        val ga = g(A, ia); val gb = g(B, ib)
        var n = 1; while (n < 2 * a.size) n *= 2
        val ar = DoubleArray(n); val ai = DoubleArray(n); val br = DoubleArray(n); val bi = DoubleArray(n)
        ga.copyInto(ar); gb.copyInto(br); fft(ar, ai, false); fft(br, bi, false)
        val U = 16; val M = n * U; val re = DoubleArray(M); val im = DoubleArray(M)
        val lo = ceil(400 / fs * n).toInt(); val hi = floor(min(8000.0, fs / 2 - 1) / fs * n).toInt()
        for (f in lo..hi) {
            val cr = ar[f] * br[f] + ai[f] * bi[f]; val ci = ai[f] * br[f] - ar[f] * bi[f]; val mm = hypot(cr, ci) + 1e-12
            re[f] = cr / mm; im[f] = ci / mm; re[M - f] = cr / mm; im[M - f] = -ci / mm
        }
        fft(re, im, true)
        val L = ceil(0.35 / C * fs * U).toInt(); var k = -L; var bv = -1e9
        for (q in -L..L) { val v = re[(q + M) % M]; if (v > bv) { bv = v; k = q } }
        val y0 = re[(k - 1 + M) % M]; val y2 = re[(k + 1 + M) % M]; val d = y0 - 2 * bv + y2
        return (k + (if (d < 0) 0.5 * (y0 - y2) / d else 0.0)) / (fs * U)
    }

    // ------------------------------------------------------------------ geometry
    fun add(a: DoubleArray, b: DoubleArray) = doubleArrayOf(a[0] + b[0], a[1] + b[1], a[2] + b[2])
    fun sub(a: DoubleArray, b: DoubleArray) = doubleArrayOf(a[0] - b[0], a[1] - b[1], a[2] - b[2])
    fun scl(a: DoubleArray, s: Double) = doubleArrayOf(a[0] * s, a[1] * s, a[2] * s)
    fun norm(a: DoubleArray) = sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2])
    fun unit(a: DoubleArray) = scl(a, 1 / norm(a))

    private class Rows(val b: Array<DoubleArray>, val t: Array<DoubleArray>, val c: Array<DoubleArray>,
                       val w: Array<DoubleArray>, val pos: Array<DoubleArray>, val q: DoubleArray, val s2: Double)

    private fun prepare(meas: List<Meas>, spacing: Double, centreOffset: Double): Rows {
        val keep = meas.filter { it.cands.isNotEmpty() }; val s = abs(spacing) / 2
        val b = ArrayList<DoubleArray>(); val t = ArrayList<DoubleArray>(); val c = ArrayList<DoubleArray>()
        val w = ArrayList<DoubleArray>(); val p = ArrayList<DoubleArray>(); val q = ArrayList<Double>()
        for (m in keep) {
            val a = unit(m.axis); val mid = add(m.pos, scl(a, centreOffset)); val top = m.cands.maxOf { it.w }
            b.add(sub(mid, scl(a, s))); t.add(add(mid, scl(a, s)))
            c.add(m.cands.map { it.cos }.toDoubleArray()); w.add(m.cands.map { it.w / top }.toDoubleArray()); p.add(m.pos); q.add(m.q)
        }
        // Weight windows by coherence, relative to the best ones, so echo-dominated moments count less.
        val qs = q.toDoubleArray(); val qref = qs.sortedDescending().let { if (it.isEmpty()) 1.0 else it[it.size / 5] }.coerceAtLeast(1e-6)
        for (i in qs.indices) qs[i] = (qs[i] / qref).coerceIn(0.05, 1.0)
        return Rows(b.toTypedArray(), t.toTypedArray(), c.toTypedArray(), w.toTypedArray(), p.toTypedArray(), qs, abs(spacing))
    }

    private fun score(P: Rows, idx: IntArray, x: DoubleArray, sigma: Double): Double {
        val k = 1 / (2 * sigma * sigma); var s = 0.0
        for (r in idx) {
            val b = P.b[r]; val t = P.t[r]
            val db = sqrt((x[0] - b[0]).pow(2) + (x[1] - b[1]).pow(2) + (x[2] - b[2]).pow(2))
            val dt = sqrt((x[0] - t[0]).pow(2) + (x[1] - t[1]).pow(2) + (x[2] - t[2]).pow(2))
            val pred = (db - dt) / P.s2; var best = 0.0
            val c = P.c[r]; val w = P.w[r]
            for (q in c.indices) { val e = pred - c[q]; val v = w[q] * exp(-e * e * k); if (v > best) best = v }
            s += P.q[r] * best
        }
        return s
    }

    private fun nelderMead(f: (DoubleArray) -> Double, x0: DoubleArray, step: Double, iters: Int): Pair<DoubleArray, Double> {
        var S = arrayOf(x0.copyOf(), x0.copyOf().also { it[0] += step }, x0.copyOf().also { it[1] += step }, x0.copyOf().also { it[2] += step })
        var F = DoubleArray(4) { f(S[it]) }
        repeat(iters) {
            val o = (0..3).sortedBy { F[it] }; S = Array(4) { S[o[it]] }; F = DoubleArray(4) { F[o[it]] }
            if (abs(F[3] - F[0]) < 1e-7 && norm(sub(S[3], S[0])) < 1e-4) return Pair(S[0], F[0])
            val c = scl(add(add(S[0], S[1]), S[2]), 1.0 / 3)
            val xr = add(c, sub(c, S[3])); val fr = f(xr)
            if (fr < F[0]) {
                val xe = add(c, scl(sub(c, S[3]), 2.0)); val fe = f(xe)
                if (fe < fr) { S[3] = xe; F[3] = fe } else { S[3] = xr; F[3] = fr }
            } else if (fr < F[2]) { S[3] = xr; F[3] = fr } else {
                val xc = add(c, scl(sub(S[3], c), 0.5)); val fc = f(xc)
                if (fc < F[3]) { S[3] = xc; F[3] = fc } else for (i in 1..3) { S[i] = add(S[0], scl(sub(S[i], S[0]), 0.5)); F[i] = f(S[i]) }
            }
        }
        val i = F.indices.minByOrNull { F[it] }!!; return Pair(S[i], F[i])
    }

    fun sphere(n: Int) = Array(n) {
        val ph = acos(1 - 2 * (it + 0.5) / n); val th = PI * (1 + sqrt(5.0)) * (it + 0.5)
        doubleArrayOf(cos(th) * sin(ph), sin(th) * sin(ph), cos(ph))
    }

    /** Triangulate a steady source from a sweep; null with fewer than 6 usable windows. */
    fun solve(meas: List<Meas>, spacing: Double, sigma: Double = 0.05, rMax: Double = 8.0,
              centreOffset: Double = -0.06, nDir: Int = 1500): Result? {
        val P = prepare(meas, spacing, centreOffset); val n = P.b.size
        if (n < 6) return null
        val all = IntArray(n) { it }
        var centre = doubleArrayOf(0.0, 0.0, 0.0); for (p in P.pos) centre = add(centre, scl(p, 1.0 / n))
        val U = sphere(nDir); val nR = 36
        val cand = ArrayList<Pair<Double, DoubleArray>>(nDir * nR)
        for (i in 0 until nR) {
            val r = 0.15 * (rMax / 0.15).pow(i / (nR - 1.0))
            for (u in U) { val x = add(centre, scl(u, r)); cand.add(Pair(score(P, all, x, sigma * 2), x)) }
        }
        cand.sortByDescending { it.first }
        val seeds = ArrayList<DoubleArray>()
        for ((_, x) in cand) { if (seeds.all { norm(sub(it, x)) > 0.4 }) seeds.add(x); if (seeds.size == 6) break }
        fun neg(idx: IntArray, x: DoubleArray) = if (norm(sub(x, centre)) > rMax) 0.0 else -score(P, idx, x, sigma)
        val best = seeds.map { s -> val r = nelderMead({ neg(all, it) }, s, 0.05, 600); Pair(-r.second, r.first) }.sortedByDescending { it.first }
        val (top, x) = best[0]
        var amb = 0.0; for ((v, p) in best.drop(1)) if (norm(sub(p, x)) > 0.4) amb = max(amb, v / top)
        // spread: re-solve from the best point with windows drawn at random (bootstrap)
        var seed = 12345L; fun rnd(): Double { seed = (seed * 1103515245 + 12345) and 0x7fffffff; return seed / 2147483647.0 }
        var ss = 0.0
        repeat(10) {
            val idx = IntArray(n) { min(n - 1, (rnd() * n).toInt()) }
            val r = nelderMead({ neg(idx, it) }, x, 0.03, 300); val d = sub(r.first, x); ss += d[0] * d[0] + d[1] * d[1] + d[2] * d[2]
        }
        return Result(x, norm(sub(x, centre)), 2 * sqrt(ss / 10), amb, n, centre, top / P.q.sum())
    }

    /** The same measurements with the two mics swapped: every cosine changes sign. */
    fun swapped(meas: List<Meas>) = meas.map { m -> Meas(m.pos, m.axis, m.cands.map { Cand(-it.cos, it.w) }, m.q) }

    /** Solve with both mic orders and keep the one that fits the sweep better (no calibration needed).
     *  orderMargin: how much better, 0..1; under ~0.1 the order is unclear. */
    fun solveEitherOrder(meas: List<Meas>, spacing: Double, centreOffset: Double = 0.0): Result? {
        val a = solve(meas, spacing, centreOffset = centreOffset)
        val b = solve(swapped(meas), spacing, centreOffset = centreOffset)
        if (a == null || b == null) return a ?: b?.copy(flipped = true)
        val hi = max(a.score, b.score); val margin = if (hi > 0) abs(a.score - b.score) / hi else 0.0
        return if (b.score > a.score) b.copy(flipped = true, orderMargin = margin) else a.copy(orderMargin = margin)
    }

    /** Follow mode: refine an earlier answer from recent windows only, no grid search.  Null if they do not fit. */
    fun refine(meas: List<Meas>, spacing: Double, x0: DoubleArray, sigma: Double = 0.05, centreOffset: Double = 0.0): Result? {
        val P = prepare(meas, spacing, centreOffset); val n = P.b.size
        if (n < 12) return null
        val all = IntArray(n) { it }
        var centre = doubleArrayOf(0.0, 0.0, 0.0); for (p in P.pos) centre = add(centre, scl(p, 1.0 / n))
        val r = nelderMead({ -score(P, all, it, sigma) }, x0, 0.05, 400)
        val fit = -r.second / P.q.sum()
        if (fit < 0.3 || norm(sub(r.first, x0)) > 1.0) return null
        var seed = 777L; fun rnd(): Double { seed = (seed * 1103515245 + 12345) and 0x7fffffff; return seed / 2147483647.0 }
        var ss = 0.0
        repeat(6) {
            val idx = IntArray(n) { min(n - 1, (rnd() * n).toInt()) }
            val b = nelderMead({ -score(P, idx, it, sigma) }, r.first, 0.03, 200); val d = sub(b.first, r.first); ss += d[0] * d[0] + d[1] * d[1] + d[2] * d[2]
        }
        return Result(r.first, norm(sub(r.first, centre)), 2 * sqrt(ss / 6), 0.0, n, centre)
    }

    /** Is a stereo recording really two mics?  Both channels carry sound and they differ. */
    fun isStereo(a: FloatArray, b: FloatArray): Boolean {
        var e0 = 0.0; var e1 = 0.0; var d = 0.0
        for (i in a.indices) { e0 += a[i] * a[i]; e1 += b[i] * b[i]; d += (a[i] - b[i]).toDouble().pow(2) }
        return e0 > 1e-12 && e1 > 1e-12 && min(e0, e1) > 0.01 * max(e0, e1) && d > 1e-4 * (e0 + e1)
    }
}
