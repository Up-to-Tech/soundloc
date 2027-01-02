package tech.upto.soundloc.sweep

import kotlin.math.*

/**
 * Sweep maths, a port of docs/sweep/sweep-core.js (and soundloc/sweep.py): per-window GCC
 * candidates between the bottom and top mic, then a robust triangulation of the cones from
 * known phone poses.  Pure Kotlin, no Android classes, so it runs in JVM unit tests.
 */
object SweepMath {
    const val C = 343.0

    /** A candidate cosine with its weight, and the frequency band (index in [BANDS]) it came from, or -1. */
    data class Cand(val cos: Double, val w: Double, val band: Int = -1)
    /** One measurement: where the mics were, the channel-0 -> channel-1 axis, the candidate cosines, and a quality 0..1. */
    /** One window or click: mic midpoint, mic axis, candidate cosines, coherence, and time in seconds (for sounds that come and go). */
    data class Meas(val pos: DoubleArray, val axis: DoubleArray, val cands: List<Cand>, val q: Double = 1.0, val t: Double = 0.0, val f: Signature.Win? = null)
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

    private class Rows(val bd: Array<IntArray>, val b: Array<DoubleArray>, val t: Array<DoubleArray>, val c: Array<DoubleArray>,
                       val w: Array<DoubleArray>, val pos: Array<DoubleArray>, val q: DoubleArray, val s2: Double)

    private fun prepare(meas: List<Meas>, spacing: Double, centreOffset: Double): Rows {
        val keep = meas.filter { it.cands.isNotEmpty() }; val s = abs(spacing) / 2
        val b = ArrayList<DoubleArray>(); val t = ArrayList<DoubleArray>(); val c = ArrayList<DoubleArray>()
        val w = ArrayList<DoubleArray>(); val p = ArrayList<DoubleArray>(); val q = ArrayList<Double>(); val bd = ArrayList<IntArray>()
        for (m in keep) {
            val a = unit(m.axis); val mid = add(m.pos, scl(a, centreOffset)); val top = m.cands.maxOf { it.w }
            b.add(sub(mid, scl(a, s))); t.add(add(mid, scl(a, s)))
            c.add(m.cands.map { it.cos }.toDoubleArray()); w.add(m.cands.map { it.w / top }.toDoubleArray()); p.add(m.pos); q.add(m.q)
            bd.add(m.cands.map { it.band }.toIntArray())
        }
        // Weight windows by coherence, relative to the best ones, so echo-dominated moments count less.
        val qs = q.toDoubleArray(); val qref = qs.sortedDescending().let { if (it.isEmpty()) 1.0 else it[it.size / 5] }.coerceAtLeast(1e-6)
        for (i in qs.indices) qs[i] = (qs[i] / qref).coerceIn(0.05, 1.0)
        return Rows(bd.toTypedArray(), b.toTypedArray(), t.toTypedArray(), c.toTypedArray(), w.toTypedArray(), p.toTypedArray(), qs, abs(spacing))
    }

    private fun score(P: Rows, idx: IntArray, x: DoubleArray, sigma: Double, band: Int = -2, excluded: List<DoubleArray> = emptyList()): Double {
        val k = 1 / (2 * sigma * sigma); var s = 0.0
        for (r in idx) {
            val b = P.b[r]; val t = P.t[r]
            val db = sqrt((x[0] - b[0]).pow(2) + (x[1] - b[1]).pow(2) + (x[2] - b[2]).pow(2))
            val dt = sqrt((x[0] - t[0]).pow(2) + (x[1] - t[1]).pow(2) + (x[2] - t[2]).pow(2))
            val pred = (db - dt) / P.s2; var best = 0.0
            val c = P.c[r]; val w = P.w[r]
            val bd = P.bd[r]
            // cones already explained by a stronger source do not count again
            val ex = if (excluded.isEmpty()) null else DoubleArray(excluded.size) { j -> val y = excluded[j]
                (sqrt((y[0] - b[0]).pow(2) + (y[1] - b[1]).pow(2) + (y[2] - b[2]).pow(2)) - sqrt((y[0] - t[0]).pow(2) + (y[1] - t[1]).pow(2) + (y[2] - t[2]).pow(2))) / P.s2 }
            for (q in c.indices) {
                if (band != -2 && bd[q] != band) continue
                if (ex != null && ex.any { abs(it - c[q]) < 2 * sigma }) continue
                val e = pred - c[q]; val v = w[q] * exp(-e * e * k); if (v > best) best = v
            }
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
    fun swapped(meas: List<Meas>) = meas.map { m -> Meas(m.pos, m.axis, m.cands.map { Cand(-it.cos, it.w, it.band) }, m.q, m.t, m.f) }

    /** Solve with both mic orders and keep the one that fits the sweep better (no calibration needed).
     *  orderMargin: how much better, 0..1; under ~0.1 the order is unclear. */
    fun solveEitherOrder(meas: List<Meas>, spacing: Double, centreOffset: Double = 0.0): Result? {
        // the two orders are independent: solve them side by side
        var bs: Result? = null
        val other = Thread { bs = solve(swapped(meas), spacing, centreOffset = centreOffset) }.also { it.start() }
        val a = solve(meas, spacing, centreOffset = centreOffset)
        other.join()
        val b = bs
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

    /** Frequency bands for the sound map: low hum, mid, whine, hiss. */
    val BANDS = listOf(200.0 to 700.0, 700.0 to 2000.0, 2000.0 to 5000.0, 5000.0 to 12000.0)
    /** Low bands give broad cones (wavelengths of 0.5-1.7 m against a ~15 cm spacing) and pick up room
     *  modes, so they count less when several bands are used. */
    val BAND_WEIGHT = listOf(0.35, 0.7, 1.0, 1.0)
    val BAND_NAMES = listOf("low hum, 0.2-0.7 kHz", "mid, 0.7-2 kHz", "whine, 2-5 kHz", "hiss, 5-12 kHz")

    /** Candidates in each band separately, so sounds in different bands each get their own cones.
     *  Weight = that band's coherence, so a band carrying a clean sound counts more.  Returns (cands, best coherence). */
    fun bandCandidates(x0: DoubleArray, x1: DoubleArray, fs: Double, spacing: Double, offset: Double,
                       bands: List<Pair<Double, Double>>, bandIds: List<Int>, k: Int = 2): Pair<List<Cand>, Double> {
        val out = ArrayList<Cand>(); var bestQ = 0.0
        for ((i, b) in bands.withIndex()) {
            val hi = min(b.second, fs / 2 - 1); if (hi <= b.first + 50) continue
            val c = windowCandidates(x0, x1, fs, spacing, offset, k = k, lo = b.first, hi = hi)
            val bw = if (bandIds[i] in BAND_WEIGHT.indices) BAND_WEIGHT[bandIds[i]] else 1.0
            val q = lastQuality; bestQ = max(bestQ, q * bw)
            if (q < 0.05) continue
            val top = c.maxOfOrNull { it.w } ?: continue
            for (cd in c) out.add(Cand(cd.cos, bw * q * cd.w / top, bandIds[i]))
        }
        return Pair(out, bestQ)
    }

    /** The sweep's fit at any point: how well a source there explains all the windows. */
    class Model(meas: List<Meas>, spacing: Double, centreOffset: Double = 0.0, val sigma: Double = 0.05) {
        private val P = prepare(meas, spacing, centreOffset)
        private val all = IntArray(P.b.size) { it }
        val rows get() = P.b.size
        val total = P.q.sum().coerceAtLeast(1e-9)
        val centre: DoubleArray = run { var c = doubleArrayOf(0.0, 0.0, 0.0); for (p in P.pos) c = add(c, scl(p, 1.0 / max(1, P.pos.size))); c }
        /** 0..1: share of the windows a source at [x] explains. */
        fun at(x: DoubleArray, s: Double = sigma) = score(P, all, x, s) / total
        fun inBand(x: DoubleArray, band: Int, s: Double = sigma) = score(P, all, x, s, band) / total
        /** Fit at [x] counting only the cones none of [stronger] already explains. */
        fun atExcluding(x: DoubleArray, stronger: List<DoubleArray>) = score(P, all, x, sigma, excluded = stronger) / total
    }

    /** A source must explain at least this share of the windows: random cones reach about 0.14 (simulated),
     *  real sources 0.4-0.95. */
    const val MIN_FIT = 0.25

    /** For a live map before the mic order is settled: the model of whichever order fits better so far
     *  (the other one is a mirror image).  [around]: a point near the sweep, searched within 0.3-3 m. */
    fun liveModel(meas: List<Meas>, spacing: Double, orderKnown: Boolean, around: DoubleArray): Model {
        val a = Model(meas, spacing); if (orderKnown) return a
        val b = Model(swapped(meas), spacing)
        val dirs = sphere(300); val radii = doubleArrayOf(0.3, 0.6, 1.0, 1.6, 2.4, 3.0)
        fun peak(x: Model) = radii.maxOf { r -> dirs.maxOf { u -> x.at(add(around, scl(u, r)), x.sigma * 2) } }
        return if (peak(b) > peak(a)) b else a
    }

    data class Source(val point: DoubleArray, val fit: Double, val strength: Double, val band: Int, val bandShare: Double)

    /** All the distinct sound sources the sweep supports, strongest first (up to [maxN]). */
    fun findSources(meas: List<Meas>, spacing: Double, maxN: Int = 5, rMax: Double = 8.0, minFit: Double = MIN_FIT, dirs: Int = 900, nR: Int = 24): List<Source> {
        val M = Model(meas, spacing)
        if (M.rows < 6) return emptyList()
        val U = sphere(dirs)
        val pts = ArrayList<DoubleArray>(U.size * nR)
        for (i in 0 until nR) { val r = 0.15 * (rMax / 0.15).pow(i / (nR - 1.0)); for (u in U) pts.add(add(M.centre, scl(u, r))) }
        // Seeds from each band on its own, then from all bands: a broad low hum must not crowd out a sharp whine.
        val seeds = ArrayList<DoubleArray>()
        fun seedFrom(score: (DoubleArray) -> Double, n: Int) {
            val sc = pts.map { Pair(score(it), it) }.sortedByDescending { it.first }
            var added = 0
            for ((v, x) in sc) { if (v <= 0) break; if (seeds.all { norm(sub(it, x)) > 0.5 }) { seeds.add(x); added++ }; if (added == n) break }
        }
        seedFrom({ M.at(it, M.sigma * 2) }, 6)
        for (b in BANDS.indices) seedFrom({ M.inBand(it, b, M.sigma * 2) }, 3)
        // a quieter source can still own its band: a low rumble under a loud hiss explains most of the low band
        // (low bands weigh 0.35, so over all bands it can never reach 40 % of the hiss)
        // ... but only in a band no stronger source already explains (else it is that source's ghost)
        fun strongInBand(x: DoubleArray, stronger: List<DoubleArray>) = BANDS.indices.any { b ->
            M.inBand(x, b) / BAND_WEIGHT[b] >= 0.6 && stronger.none { k -> M.inBand(k, b) / BAND_WEIGHT[b] >= 0.3 } }
        val found = ArrayList<Pair<Double, DoubleArray>>()
        for (s0 in seeds) {
            val r = nelderMead({ if (norm(sub(it, M.centre)) > rMax) 0.0 else -M.at(it) }, s0, 0.05, 500)
            found.add(Pair(-r.second, r.first))
        }
        // strongest first; the same source if closer than 40 cm or within 10 degrees seen from the sweep
        // (a far peak smears along its ray into several nearby maxima)
        fun same(a: DoubleArray, b: DoubleArray): Boolean { val u = unit(sub(a, M.centre)); val v = unit(sub(b, M.centre))
            return norm(sub(a, b)) < 0.4 || u[0] * v[0] + u[1] * v[1] + u[2] * v[2] > cos(Math.toRadians(10.0)) }
        found.sortByDescending { it.first }
        val kept = ArrayList<Pair<Double, DoubleArray>>()
        for (f in found) {
            if (kept.any { same(it.second, f.second) }) continue
            // a further source must explain windows of its own, not the stronger sources' cones crossing again
            if (kept.isNotEmpty()) { val own = M.atExcluding(f.second, kept.map { it.second }); if (own < max(minFit, 0.4 * kept[0].first) && !strongInBand(f.second, kept.map { it.second })) continue }
            kept.add(f)
        }
        found.clear(); found.addAll(kept)
        val best = found.firstOrNull()?.first ?: return emptyList()
        val strong = found.mapIndexed { i, f -> strongInBand(f.second, found.take(i).map { it.second }) }
        // a point at the edge of the search is not a source: nothing fitted inside
        return found.filterIndexed { i, it -> (it.first >= 0.4 * best || strong[i]) && it.first > minFit && norm(sub(it.second, M.centre)) < 0.9 * rMax }.take(maxN).map { (f, x) ->
            val shares = BANDS.indices.map { M.inBand(x, it) }
            val b = shares.indices.maxByOrNull { shares[it] } ?: -1
            Source(x, f, f / best, if (shares.isEmpty() || shares[b] <= 0) -1 else b, if (b >= 0) shares[b] / max(1e-9, shares.sum()) else 0.0)
        }
    }

    /** A source heard only part of the time: where, how well it fits while it is heard, and when. */
    data class TimedSource(val src: Source, val activeShare: Double, val spans: List<Pair<Double, Double>>, val segments: Int)

    /** Fit a segment needs: fewer windows, so chance fits run higher than over a whole sweep. */
    const val SEG_MIN_FIT = 0.4

    /**
     * Sounds that come and go (a crackling fire, voices, snoring) are each heard in a small share of a sweep,
     * so over the whole sweep none explains [MIN_FIT] of the windows.  Here the sweep is cut into overlapping
     * segments of [segS] seconds; sources are found in each, matched across segments by place, and kept if
     * they are heard in at least two segments or very clearly in one.  Their fit is then measured over the
     * windows of the segments where they are heard.  [baseline]: sources already found over the whole sweep.
     */
    fun findSourcesOverTime(meas: List<Meas>, spacing: Double, segS: Double = 6.0, rMax: Double = 8.0, cancelled: () -> Boolean = { false }): List<TimedSource> {
        if (meas.size < 40) return emptyList()
        val t0 = meas.minOf { it.t }; val t1 = meas.maxOf { it.t }
        val centre = meas.map { it.pos }.reduce { a, b -> add(a, b) }.let { scl(it, 1.0 / meas.size) }
        fun same(a: DoubleArray, b: DoubleArray): Boolean { val u = unit(sub(a, centre)); val v = unit(sub(b, centre))
            return norm(sub(a, b)) < 0.5 || u[0] * v[0] + u[1] * v[1] + u[2] * v[2] > cos(Math.toRadians(12.0)) }
        class Seg(val a: Double, val b: Double, val m: List<Meas>)
        val segs = ArrayList<Seg>()
        var a = t0
        while (a < t1 - segS * 0.5 || segs.isEmpty()) {
            val b = a + segS; val m = meas.filter { it.t >= a && it.t < b }
            if (m.size >= 30) segs.add(Seg(a, b, m))
            a += segS / 2; if (a >= t1) break
        }
        if (segs.size < 2) return emptyList()
        // the whole sweep's spread must be there in a segment too: a near-still segment cannot triangulate
        class Hit(val seg: Int, val src: Source)
        // segments are independent: one per core (a coarser grid only spots them; the place is refined below)
        val perSeg = arrayOfNulls<List<Source>>(segs.size)
        java.util.stream.IntStream.range(0, segs.size).parallel().forEach { i ->
            val sg = segs[i]
            val lo = DoubleArray(3) { 1e9 }; val hi = DoubleArray(3) { -1e9 }
            for (x in sg.m) for (k in 0..2) { lo[k] = min(lo[k], x.pos[k]); hi[k] = max(hi[k], x.pos[k]) }
            perSeg[i] = if (cancelled() || norm(sub(hi, lo)) < 0.3) emptyList()
                        else findSources(sg.m, spacing, maxN = 3, rMax = rMax, minFit = SEG_MIN_FIT, dirs = 400, nR = 16)
        }
        if (cancelled()) return emptyList()
        val hits = ArrayList<Hit>()
        for (i in segs.indices) for (s in perSeg[i] ?: emptyList()) hits.add(Hit(i, s))
        // clusters by place, strongest hits first
        val clusters = ArrayList<MutableList<Hit>>()
        for (h in hits.sortedByDescending { it.src.fit }) {
            val c = clusters.firstOrNull { cl -> same(cl[0].src.point, h.src.point) }
            if (c == null) clusters.add(mutableListOf(h)) else if (c.none { it.seg == h.seg }) c.add(h)
        }
        val out = ArrayList<TimedSource>()
        for (cl in clusters) {
            val best = cl.maxOf { it.src.fit }
            if (cl.size < 2 && best < 0.6) continue
            // place: fit-weighted mean of the hits, then refined on the windows of the segments where it is heard
            var p = DoubleArray(3); var wsum = 0.0
            for (h in cl) { p = add(p, scl(h.src.point, h.src.fit)); wsum += h.src.fit }
            p = scl(p, 1 / wsum)
            val segIdx = cl.map { it.seg }.toSortedSet()
            val active = segIdx.flatMap { segs[it].m }.distinct()
            val M = Model(active, spacing)
            val r = nelderMead({ if (norm(sub(it, M.centre)) > rMax) 0.0 else -M.at(it) }, p, 0.05, 400)
            val fit = -r.second
            if (fit < SEG_MIN_FIT || norm(sub(r.first, centre)) > 0.9 * rMax) continue
            val shares = BANDS.indices.map { M.inBand(r.first, it) }
            val bnd = shares.indices.maxByOrNull { shares[it] } ?: -1
            // spans: merge overlapping active segments
            val spans = ArrayList<Pair<Double, Double>>()
            for (i in segIdx) { val sa = segs[i].a - t0; val sb = min(segs[i].b, t1) - t0
                if (spans.isNotEmpty() && sa <= spans.last().second) spans[spans.size - 1] = Pair(spans.last().first, max(spans.last().second, sb)) else spans.add(Pair(sa, sb)) }
            val dur = max(1e-6, t1 - t0)
            out.add(TimedSource(Source(r.first, fit, 0.0, if (shares.isEmpty() || shares[bnd] <= 0) -1 else bnd, if (bnd >= 0) shares[bnd] / max(1e-9, shares.sum()) else 0.0),
                (spans.sumOf { it.second - it.first } / dur).coerceAtMost(1.0), spans, segIdx.size))
        }
        // one entry per place
        val kept = ArrayList<TimedSource>()
        for (x in out.sortedByDescending { it.src.fit * sqrt(it.segments.toDouble()) }) if (kept.none { same(it.src.point, x.src.point) }) kept.add(x)
        val top = kept.firstOrNull()?.src?.fit ?: return emptyList()
        return kept.take(5).map { it.copy(src = it.src.copy(strength = it.src.fit / top)) }
    }

    /** When a source at [point] was heard: one flag per [binS] seconds, set when the windows of that stretch fit it. */
    fun activity(meas: List<Meas>, point: DoubleArray, spacing: Double, binS: Double = 3.0): List<Boolean> {
        if (meas.isEmpty()) return emptyList()
        val t0 = meas.minOf { it.t }; val n = max(1, ceil((meas.maxOf { it.t } - t0 + 1e-6) / binS).toInt())
        return (0 until min(n, 40)).map { k ->
            val m = meas.filter { it.t >= t0 + k * binS && it.t < t0 + (k + 1) * binS }
            m.size >= 8 && Model(m, spacing).at(point) >= 0.3
        }
    }

    /**
     * Echo handling: the start of a sound reaches the mics straight from the source, a few milliseconds before
     * its echoes off walls and floor.  Returns the [len] samples from just before the first onset in the window
     * (energy in 1/16-window blocks rising 4x over the quietest block before it, or over [prevTail], the last
     * block of the previous window), or null when the window holds no onset.
     */
    fun onsetSegment(x0: DoubleArray, x1: DoubleArray, prevTail: Double, len: Int = x0.size / 2): Pair<DoubleArray, DoubleArray>? {
        val n = x0.size; val nb = 16; val blk = n / nb
        val e = DoubleArray(nb) { b -> var s = 0.0; for (i in b * blk until (b + 1) * blk) s += x0[i] * x0[i] + x1[i] * x1[i]; s / blk }
        var quiet = if (prevTail > 0) prevTail else Double.MAX_VALUE
        for (b in 0 until nb) {
            if (quiet < Double.MAX_VALUE && e[b] > 4 * quiet && e[b] > 1e-12) {
                val start = max(0, min(n - len, (b - 1) * blk + blk / 2))
                return Pair(x0.copyOfRange(start, start + len), x1.copyOfRange(start, start + len))
            }
            quiet = min(quiet, e[b])
        }
        return null
    }

    /** Energy of the last 1/16 of a window, for [onsetSegment] on the next one. */
    fun tailEnergy(x0: DoubleArray, x1: DoubleArray): Double { val n = x0.size; val blk = n / 16; var s = 0.0
        for (i in n - blk until n) s += x0[i] * x0[i] + x1[i] * x1[i]; return s / blk }

    /** The mirror image of [x] in a plane through [p0] with unit normal [nrm]: where an echo off that plane seems to come from. */
    fun mirror(x: DoubleArray, p0: DoubleArray, nrm: DoubleArray): DoubleArray {
        val d = (x[0] - p0[0]) * nrm[0] + (x[1] - p0[1]) * nrm[1] + (x[2] - p0[2]) * nrm[2]
        return doubleArrayOf(x[0] - 2 * d * nrm[0], x[1] - 2 * d * nrm[1], x[2] - 2 * d * nrm[2])
    }

    /** One mic copied to both channels (slightly differently processed): the delay is always 0 and the channels
     *  agree almost perfectly.  S26 Ultra, "mic" source with the back mic: 0 samples in 226 of 226 windows. */
    fun isCopy(a: FloatArray, b: FloatArray, fs: Double): Boolean {
        val (tau, coh) = tdoaMedian(a, b, fs)
        return coh > 0.6 && abs(tau) * fs < 0.5
    }

    /** Median time difference t_ch0 - t_ch1 (s) and median coherence over 4096-sample windows of a still recording. */
    fun tdoaMedian(a: FloatArray, b: FloatArray, fs: Double): Pair<Double, Double> {
        val taus = ArrayList<Double>(); val qs = ArrayList<Double>(); val n = 4096; var i = 0
        while (i + n <= a.size) {
            val x0 = DoubleArray(n) { a[i + it].toDouble() }; val x1 = DoubleArray(n) { b[i + it].toDouble() }
            val c = windowCandidates(x0, x1, fs, 0.3, 0.0, k = 1, lo = 200.0, hi = min(8000.0, fs / 2 - 1))
            if (c.isNotEmpty()) { taus.add(c[0].cos * 0.3 / C); qs.add(lastQuality) }
            i += n
        }
        fun med(v: List<Double>) = if (v.isEmpty()) Double.NaN else v.sorted()[v.size / 2]
        return Pair(med(taus), med(qs))
    }

    /** Time differences of each click in a recording (s): onsets found on the high-passed sum,
     *  each timed by its first arrival with [snapTdoa].  Used by the speaker self-test. */
    fun clickTdoas(a: FloatArray, b: FloatArray, fs: Double): List<Double> {
        val fr = (0.002 * fs).toInt(); val nF = a.size / fr
        if (nF < 20) return emptyList()
        val e = DoubleArray(nF) { k -> var s = 0.0; for (i in k * fr + 1 until (k + 1) * fr) { val v = (a[i] + b[i] - a[i - 1] - b[i - 1]).toDouble(); s += v * v }; s }
        val floor = e.sorted()[nF / 2] + 1e-12
        val out = ArrayList<Double>(); var last = -1000
        for (k in 1 until nF) if (e[k] > 60 * floor && e[k - 1] < 60 * floor && k - last > (0.15 * fs / fr)) {
            last = k; val i = k * fr
            val s0 = i - (0.01 * fs).toInt(); val s1 = i + (0.03 * fs).toInt(); val n0 = i - (0.2 * fs).toInt(); val n1 = i - (0.03 * fs).toInt()
            if (n0 < 0 || s1 > a.size) continue
            fun seg(x: FloatArray, p: Int, q: Int) = DoubleArray(q - p) { x[p + it].toDouble() }
            out.add(snapTdoa(seg(a, s0, s1), seg(b, s0, s1), seg(a, n0, n1), seg(b, n0, n1), fs))
        }
        return out
    }

    /** Is a stereo recording really two mics?  Both channels carry sound and they differ. */
    fun isStereo(a: FloatArray, b: FloatArray): Boolean {
        var e0 = 0.0; var e1 = 0.0; var d = 0.0
        for (i in a.indices) { e0 += a[i] * a[i]; e1 += b[i] * b[i]; d += (a[i] - b[i]).toDouble().pow(2) }
        return e0 > 1e-12 && e1 > 1e-12 && min(e0, e1) > 0.01 * max(e0, e1) && d > 1e-4 * (e0 + e1)
    }
}
