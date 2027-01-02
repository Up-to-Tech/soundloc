package tech.upto.soundloc.sweep

import kotlin.math.*

/**
 * What each source sounds like.  Every window gets a short description (band levels, its tones, how
 * impulsive it is); the windows whose time difference matches one source, and no other, are that
 * source's; their average, less the room's background, is its signature; a few plain rules then say
 * what kind of sound it probably is.  Rules, not a trained model: the app says "sounds like", with the
 * facts it used.
 */
object Signature {
    /** 32 bands, log-spaced from 150 Hz to 12 kHz. */
    val EDGES = DoubleArray(33) { 150.0 * (12000.0 / 150.0).pow(it / 32.0) }
    fun centre(b: Int) = sqrt(EDGES[b] * EDGES[b + 1])

    /** One window: band levels (dB), its tonal peaks (Hz, strongest first), crest (dB, peak over mean of 1/16 blocks), level (dB). */
    class Win(val spec: FloatArray, val peaks: FloatArray, val crest: Float, val level: Float)

    fun window(x0: DoubleArray, x1: DoubleArray, fs: Double): Win {
        val n = x0.size; var m = 1; while (m < n) m *= 2
        val re = DoubleArray(m); val im = DoubleArray(m)
        for (i in 0 until n) re[i] = (x0[i] + x1[i]) * (0.5 - 0.5 * cos(2 * PI * i / (n - 1)))
        SweepMath.fft(re, im, false)
        val half = m / 2
        val pw = DoubleArray(half) { re[it] * re[it] + im[it] * im[it] }
        val spec = FloatArray(32) { b ->
            val k0 = max(1, (EDGES[b] / fs * m).toInt()); val k1 = max(k0 + 1, min(half, (EDGES[b + 1] / fs * m).toInt()))
            var s = 0.0; for (k in k0 until k1) s += pw[k]; (10 * log10(s / (k1 - k0) + 1e-20)).toFloat()
        }
        // tones: local maxima standing 14 dB over the log-average of the bins around them (±24, the peak itself left out;
        // a log-average is little raised by neighbouring harmonics)
        val pre = DoubleArray(half + 1); for (k in 0 until half) pre[k + 1] = pre[k] + ln(pw[k] + 1e-30)
        val kLo = max(8, (90.0 / fs * m).toInt()); val kHi = min(half - 30, (12000.0 / fs * m).toInt())
        val cands = ArrayList<Pair<Double, Double>>()   // prominence, Hz
        for (k in kLo until kHi) {
            val v = pw[k]; if (v <= pw[k - 1] || v < pw[k + 1]) continue
            var isMax = true; for (d in 2..3) if (pw[k - d] > v || pw[k + d] > v) isMax = false
            if (!isMax) continue
            // both sides: an edge (loud on one side, quiet on the other) is not a tone; near the bottom the sides are narrower
            val w = min(24, k - 4)
            val left = exp((pre[k - 3] - pre[k - w]) / (w - 3)); val right = exp((pre[k + w + 1] - pre[k + 4]) / (w - 3))
            val prom = v / (sqrt(left * right) + 1e-30)
            // 14 dB: random bins of a noise reach it about once in a million
            if (prom < 25 || v < 6 * left || v < 6 * right) continue
            if (left > 30 * right || right > 30 * left) continue   // a steep edge of the spectrum, not a tone
            // parabolic interpolation on the log power for a finer frequency
            val a = ln(pw[k - 1] + 1e-30); val b = ln(v + 1e-30); val c = ln(pw[k + 1] + 1e-30)
            val off = (0.5 * (a - c) / (a - 2 * b + c)).takeIf { it.isFinite() }?.coerceIn(-0.5, 0.5) ?: 0.0
            cands.add(Pair(prom, (k + off) * fs / m))
        }
        val peaks = cands.sortedByDescending { it.first }.take(4).map { it.second.toFloat() }.toFloatArray()
        val blk = max(1, n / 16); var mx = 0.0; var sum = 0.0
        for (bI in 0 until 16) { var e = 0.0; for (i in bI * blk until min(n, (bI + 1) * blk)) e += x0[i] * x0[i] + x1[i] * x1[i]; mx = max(mx, e); sum += e }
        val crest = (10 * log10((mx + 1e-20) / (sum / 16 + 1e-20))).toFloat()
        return Win(spec, peaks, crest, (10 * log10(sum / n + 1e-20)).toFloat())
    }

    /**
     * Which source each measurement belongs to: the one whose predicted cosine one of its candidates matches
     * within [tol], when no other source matches too (cones through two sources belong to neither).
     * -1: none, -2: more than one.
     */
    fun attribute(meas: List<SweepMath.Meas>, points: List<DoubleArray>, spacing: Double, tol: Double = 0.06): IntArray {
        val s = abs(spacing) / 2
        return IntArray(meas.size) { r ->
            val m = meas[r]; if (m.cands.isEmpty()) return@IntArray -1
            val a = SweepMath.unit(m.axis); val b = SweepMath.sub(m.pos, SweepMath.scl(a, s)); val t = SweepMath.add(m.pos, SweepMath.scl(a, s))
            var hit = -1; var n = 0
            for ((j, x) in points.withIndex()) {
                val pred = (SweepMath.norm(SweepMath.sub(x, b)) - SweepMath.norm(SweepMath.sub(x, t))) / abs(spacing)
                if (m.cands.any { abs(it.cos - pred) < tol }) { hit = j; n++ }
            }
            if (n == 1) hit else if (n == 0) -1 else -2
        }
    }

    /**
     * Sources playing at once share every window, but usually not every band: for each measurement and source,
     * which of [SweepMath.BANDS] have a candidate matching that source (bit b set).  A candidate with no band
     * (a click, a picked band) counts for all bands.
     */
    fun attributeBands(meas: List<SweepMath.Meas>, points: List<DoubleArray>, spacing: Double, tol: Double = 0.06): Array<IntArray> {
        val s = abs(spacing) / 2; val all = (1 shl SweepMath.BANDS.size) - 1
        return Array(meas.size) { r ->
            val m = meas[r]; val a = SweepMath.unit(m.axis); val b = SweepMath.sub(m.pos, SweepMath.scl(a, s)); val t = SweepMath.add(m.pos, SweepMath.scl(a, s))
            IntArray(points.size) { j ->
                val x = points[j]; val pred = (SweepMath.norm(SweepMath.sub(x, b)) - SweepMath.norm(SweepMath.sub(x, t))) / abs(spacing)
                var mask = 0; for (c in m.cands) if (abs(c.cos - pred) < tol) mask = mask or (if (c.band < 0) all else (1 shl c.band))
                mask
            }
        }
    }

    /** Which of the 32 signature bands fall in each of [SweepMath.BANDS] (below 200 Hz counts as the low band). */
    private val bandOf = IntArray(32) { i -> val f = centre(i); SweepMath.BANDS.indexOfFirst { f >= it.first && f < it.second }.let { if (it >= 0) it else if (f < 200) 0 else SweepMath.BANDS.size - 1 } }

    /**
     * The signature of source [j] from band-level attribution: in each window only the bands that point to it
     * alone count; crest and level only from windows where nothing else matched.  [masks] from [attributeBands].
     */
    fun buildFor(j: Int, meas: List<SweepMath.Meas>, masks: Array<IntArray>, share: Double): Sig? {
        val own = ArrayList<Win>(); val exclusive = ArrayList<Boolean>(); val include = ArrayList<BooleanArray>(); val clicks = ArrayList<Double>()
        // the rest of the room, band by band: every window where that band is not this source's (other sources included)
        val rest = Array(32) { ArrayList<Double>() }
        for (r in meas.indices) {
            val mk = masks[r]; val mine = mk[j]; val others = mk.indices.filter { it != j }.fold(0) { acc, k -> acc or mk[k] }
            val f = meas[r].f
            if (f == null) { if (mine != 0 && others == 0) clicks.add(meas[r].t); continue }
            val only = mine and others.inv()
            for (b in 0 until 32) if ((only shr bandOf[b]) and 1 == 0) rest[b].add(f.spec[b].toDouble())
            if (only == 0) continue
            own.add(f); exclusive.add(others == 0); include.add(BooleanArray(32) { (only shr bandOf[it]) and 1 == 1 })
        }
        val bgDb = DoubleArray(32) { b -> rest[b].sorted().let { if (it.size >= 5) it[it.size / 2] else Double.NaN } }
        return build(own, emptyList(), clicks, share, include, exclusive, bgDb)
    }

    /** A source's signature. */
    class Sig(val excess: FloatArray, val centroidHz: Double, val breadth: Double, val tonalHz: Double?, val harmonics: Int,
              val crest: Double, val fluct: Double, val share: Double, val windows: Int, val clicks: Int, val periodS: Double?,
              val voiced: Double = 0.0, val pitchSpread: Double = 0.0)

    /**
     * [own]: the windows attributed to the source; [background]: windows attributed to none; [clickTimes]: times (s)
     * of clicks attributed to it; [share]: fraction of the sweep it was heard.
     */
    fun build(own: List<Win>, background: List<Win>, clickTimes: List<Double>, share: Double,
              include: List<BooleanArray>? = null, exclusive: List<Boolean>? = null, bgDb: DoubleArray? = null): Sig? {
        if (own.size < 5 && clickTimes.size < 3) return null
        val bands = 32
        fun inc(i: Int, b: Int) = include == null || include[i][b]
        // mean over the windows where this band belongs to the source; a band it never owns stays at the background
        fun meanDb(ws: List<Win>, b: Int): Double { var s = 0.0; var k = 0
            for ((i, w) in ws.withIndex()) if (ws !== own || inc(i, b)) { s += 10.0.pow(w.spec[b] / 10.0); k++ }
            return if (k == 0) -200.0 else 10 * log10(s / k + 1e-20) }
        fun medDb(ws: List<Win>, b: Int) = ws.map { it.spec[b].toDouble() }.sorted().let { it[it.size / 2] }
        val bg = DoubleArray(bands) { if (bgDb != null && !bgDb[it].isNaN()) bgDb[it] else if (background.size >= 5) medDb(background, it) else if (own.isNotEmpty()) own.minOf { w -> w.spec[it].toDouble() } else -200.0 }
        val src = DoubleArray(bands) { if (own.isEmpty()) -200.0 else meanDb(own, it).let { v -> if (v <= -199) bg[it] else v } }
        val excess = FloatArray(bands) { max(0.0, src[it] - bg[it]).toFloat() }
        // the source's own power per band: what stands above the background
        val pow = DoubleArray(bands) { max(0.0, 10.0.pow(src[it] / 10) - 10.0.pow(bg[it] / 10)) * (EDGES[it + 1] - EDGES[it]) }
        val tot = pow.sum()
        val centroid = if (tot > 0) (0 until bands).sumOf { pow[it] * centre(it) } / tot else 0.0
        // breadth: the span holding the middle 80 % of its power, relative to its centre (a hiss 5-12 kHz: about 0.8; a tone: near 0)
        var acc = 0.0; var f10 = 0.0; var f90 = 0.0
        for (b in 0 until bands) { val prev = acc; acc += pow[b]
            if (tot > 0 && prev < 0.1 * tot && acc >= 0.1 * tot) f10 = EDGES[b] + (EDGES[b + 1] - EDGES[b]) * ((0.1 * tot - prev) / max(1e-30, pow[b]))
            if (tot > 0 && prev < 0.9 * tot && acc >= 0.9 * tot) f90 = EDGES[b] + (EDGES[b + 1] - EDGES[b]) * ((0.9 * tot - prev) / max(1e-30, pow[b])) }
        val flat = if (centroid > 0) (f90 - f10) / centroid else 0.0
        // a tone: a peak frequency found (within 20 Hz + 0.5 %) in at least 40 % of the source's windows
        var tonal: Double? = null; var harm = 0
        // only the peaks that fall in the source's own bands of each window
        fun bandIdx(f: Double) = EDGES.indexOfLast { it <= f }.coerceIn(0, bands - 1)
        val ownPeaks = own.mapIndexed { i, w -> w.peaks.filter { inc(i, bandIdx(it.toDouble())) } }
        if (own.size >= 5) {
            val all = ownPeaks.flatten().map { it.toDouble() }
            // a machine's tone stays within a bin or so from window to window
            fun present(f: Double) = ownPeaks.count { ps -> ps.any { abs(it - f) < 20 + 0.005 * f } }.toDouble() / own.size
            val best = all.maxByOrNull { present(it) }
            if (best != null && present(best) >= 0.4) {
                // the fundamental of a harmonic family, even below the range searched (150, 200, 250 Hz -> 50 Hz):
                // the largest divisor whose harmonics explain at least three peaks, some of them not multiples of the strongest
                var f0: Double = best; var bestN = 0
                for (d in 1..8) {
                    val c = best / d; if (c < 25) break
                    val ks = (1..24).filter { k -> k * c >= 140 && k * c < 12000 && present(k * c) >= 0.25 }
                    if (ks.size >= 3 && (d == 1 || ks.any { it % d != 0 }) && ks.size > bestN) { f0 = c; bestN = ks.size }
                }
                tonal = f0; harm = (2..24).count { f0 * it < 12000 && present(f0 * it) >= 0.25 }
            }
        }
        // voiced: a window whose peaks are harmonics of one pitch between 80 and 400 Hz (a voice, a singer, an instrument);
        // a dishwasher or a washing machine varies as much but has no pitch
        fun pitchOf(ps: List<Float>): Double? {
            if (ps.size < 2) return null
            var best: Double? = null; var bestN = 1
            for (p in ps) for (k in 1..12) { val f0 = p.toDouble() / k; if (f0 < 80 || f0 > 400) continue
                val c = ps.count { q -> val r = q / f0; r.roundToInt() >= 1 && abs(r - r.roundToInt()) < 0.03 * r.roundToInt() }
                if (c > bestN || (c == bestN && best != null && f0 > best)) { bestN = c; best = f0 } }
            return best
        }
        val pitches = ownPeaks.mapNotNull { pitchOf(it) }
        val voiced = if (ownPeaks.isEmpty()) 0.0 else pitches.size.toDouble() / ownPeaks.size
        // how much the pitch moves between windows (a machine: under 2 %; a voice: 10 % and more)
        val pitchSpread = if (pitches.size < 4) 0.0 else pitches.sorted().let { (it[it.size * 3 / 4] - it[it.size / 4]) / it[it.size / 2] }
        // crest and level belong to the whole window: only windows where nothing else matched
        val solo = own.filterIndexed { i, _ -> exclusive == null || exclusive[i] }
        val crest = solo.map { it.crest.toDouble() }.sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }
        val lv = solo.map { it.level.toDouble() }; val mu = lv.average().takeIf { it.isFinite() } ?: 0.0
        val fluct = if (lv.size < 2) 0.0 else sqrt(lv.sumOf { (it - mu).pow(2) } / (lv.size - 1))
        var period: Double? = null
        if (clickTimes.size >= 4) {
            val iv = clickTimes.sorted().zipWithNext { a, b -> b - a }.filter { it > 0.05 }.sorted()
            if (iv.size >= 3) { val md = iv[iv.size / 2]; val mad = iv.map { abs(it - md) }.sorted()[iv.size / 2]; if (mad < 0.25 * md) period = md }
        }
        return Sig(excess, centroid, flat, tonal, harm, crest, fluct, share, own.size, clickTimes.size, period, voiced, pitchSpread)
    }

    /** What it probably is: a label, everyday examples relevant to finding faults, confidence 0..1, and the facts used. */
    class What(val label: String, val examples: String, val confidence: Double, val facts: String)

    /** 60 Hz mains in the Americas (most), Korea, Taiwan, the Philippines, Saudi Arabia; 50 Hz elsewhere. */
    fun mainsFor(country: String) = if (country.uppercase() in setOf("US", "CA", "MX", "BR", "CO", "VE", "PE", "EC", "CR", "PA", "GT", "HN", "SV", "NI",
        "DO", "PR", "CU", "KR", "TW", "PH", "SA", "BZ", "GU", "BS", "JM", "TT", "SR", "GY", "LR")) 60.0 else 50.0

    private fun mains(f: Double, hz: Double) = (1..8).any { k -> abs(f - hz * k) < 0.02 * hz * k }

    fun classify(s: Sig, mainsHz: Double = 50.0): What {
        val steady = s.share > 0.6 && s.fluct < 4
        val facts = ArrayList<String>()
        s.tonalHz?.let { facts.add("tone %.0f Hz".format(it) + if (s.harmonics > 0) " with ${s.harmonics} harmonics" else "") }
        facts.add("centre %.1f kHz".format(s.centroidHz / 1000))
        facts.add(if (steady) "steady" else if (s.share < 0.4) "comes and goes" else "varies")
        if (s.crest > 8) facts.add("impulsive")
        if (s.clicks > 0) facts.add("${s.clicks} clicks")
        if (s.voiced >= 0.25 && s.pitchSpread > 0.08) facts.add("pitch moving, ${(s.voiced * 100).roundToInt()}% of the time")
        s.periodS?.let { facts.add("every %.1f s".format(it)) }
        val n = s.windows + s.clicks
        val sure = (n / 40.0).coerceAtMost(1.0)
        val impulsive = s.crest > 8 || (s.clicks >= 5 && s.clicks >= 0.2 * s.windows)
        val w = when {
            impulsive && s.periodS != null -> What("regular ticking or dripping", "a drip, a clock, a relay, a pipe ticking as it heats up", 0.5 + 0.4 * sure, "")
            impulsive -> What("crackling, tapping or scratching", "a fire, a hot pipe expanding, a mouse or insect, a loose part rattling", 0.45 + 0.4 * sure, "")
            s.voiced >= 0.25 && s.pitchSpread > 0.08 && !steady -> What("voice, TV or music", "people talking, a TV or radio, someone singing", 0.45 + 0.35 * sure, "")
            s.tonalHz != null && s.tonalHz < 400 && mains(s.tonalHz, mainsHz) -> What("electrical hum", "a transformer, a fridge or freezer compressor, a ballast, a power supply", 0.5 + 0.4 * sure, "")
            s.tonalHz != null && s.tonalHz < 2000 -> What("motor, fan or engine", "a pump, a fan, a compressor, an engine" +
                if (s.harmonics >= 2) " (about ${(s.tonalHz * 60).roundToInt()} turns a minute if one turn makes one cycle)" else "", 0.45 + 0.4 * sure, "")
            s.tonalHz != null -> What("whine or whistle", "electronics, a charger, a worn bearing, air or gas escaping through a small hole", 0.45 + 0.4 * sure, "")
            s.breadth > 0.5 && s.centroidHz > 4000 -> What("hiss", "a gas, air or steam leak, water under pressure, a ventilation outlet", (if (steady) 0.55 else 0.4) + 0.35 * sure, "")
            s.centroidHz in 300.0..4000.0 && !steady -> What("water or a machine cycle", "a dishwasher or washing machine (water splashing, the drum turning), a tap turned on and off, a bin or cupboard", 0.35 + 0.3 * sure, "")
            s.breadth > 0.5 && s.centroidHz in 800.0..4000.0 -> What("running water or rustling", "a tap, a cistern filling, water in a pipe, a dishwasher spraying", 0.35 + 0.3 * sure, "")
            s.centroidHz in 1.0..800.0 -> What("rumble", "traffic or wind through an open window, a boiler, a pump, a dishwasher or washing machine", 0.35 + 0.3 * sure, "")
            else -> What("unclassified sound", "", 0.2, "")
        }
        return What(w.label, w.examples, w.confidence.coerceAtMost(0.9), facts.joinToString(", "))
    }

    /** "2.1 m ahead-left, 0.4 m above the floor": where a source is, seen from [cam] looking along [fwd]. */
    fun whereText(p: DoubleArray, cam: DoubleArray, fwd: DoubleArray, floorY: Double?): String {
        val dx = p[0] - cam[0]; val dz = p[2] - cam[2]; val d = hypot(dx, dz)
        val fa = atan2(fwd[2], fwd[0]); val pa = atan2(dz, dx)
        var rel = Math.toDegrees(pa - fa); while (rel > 180) rel -= 360; while (rel < -180) rel += 360
        // world y up; looking down -z the right is +x: a positive angle from fwd towards +x-ish is to the right
        val side = listOf("ahead", "ahead-right", "right", "behind-right", "behind", "behind-left", "left", "ahead-left")
        val idx = (((rel + 360 + 22.5) % 360) / 45).toInt() % 8
        val h = if (floorY != null) "%.1f m above the floor".format(max(0.0, p[1] - floorY)) else
            (p[1] - cam[1]).let { if (abs(it) < 0.25) "at phone height" else "%.1f m %s the phone".format(abs(it), if (it > 0) "above" else "below") }
        return "%.1f m %s, %s".format(d, side[idx], h)
    }
}
