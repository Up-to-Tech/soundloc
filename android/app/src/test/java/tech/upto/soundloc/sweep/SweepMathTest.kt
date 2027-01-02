package tech.upto.soundloc.sweep

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.*

/**
 * Simulated sweeps (direct sound plus a floor echo, mic noise, 1 cm / 1 degree tracking error)
 * through the same code the app runs.
 */
class SweepMathTest {
    private var seed = 7L
    private fun rnd(): Double { seed = (seed * 1103515245 + 12345) and 0x7fffffff; return seed / 2147483647.0 }
    private fun g() = sqrt(-2 * ln(rnd() + 1e-12)) * cos(2 * PI * rnd())
    private val V = SweepMath

    /** A steady noise source at [pos], band-limited to [lo]-[hi] Hz, with amplitude [gain]. */
    class Src(val pos: DoubleArray, val lo: Double, val hi: Double, val gain: Double)

    /** Mic positions for each window plus the true channel-0 -> channel-1 axis. */
    private class Path(val mid: List<DoubleArray>, val axis: List<DoubleArray>)

    private fun path(N: Int, pairDevice: DoubleArray): Path {
        val mids = ArrayList<DoubleArray>(); val axes = ArrayList<DoubleArray>()
        for (i in 0 until N) {
            val u = 2 * PI * i / (N - 1)
            val pos = doubleArrayOf(0.5 * sin(u), 1.3 + 0.25 * sin(2 * u), 0.1 * cos(u))
            val roll = Math.toRadians(60.0) * sin(u / 2).pow(2); val pitch = Math.toRadians(25.0) * sin(3 * u)
            // device -> world: roll about z (viewing axis), then pitch about x
            fun rot(v: DoubleArray): DoubleArray {
                val a = doubleArrayOf(v[0] * cos(roll) + v[1] * sin(roll), -v[0] * sin(roll) + v[1] * cos(roll), v[2])
                return doubleArrayOf(a[0], a[1] * cos(pitch) + a[2] * sin(pitch), -a[1] * sin(pitch) + a[2] * cos(pitch))
            }
            mids.add(V.add(pos, rot(doubleArrayOf(0.0, -0.06, 0.0)))); axes.add(V.unit(rot(pairDevice)))
        }
        return Path(mids, axes)
    }

    /** Simulate windows; the measurements use [useAxis] (default: the true axis). */
    private fun sweep(srcs: List<Src>, pairDevice: DoubleArray = doubleArrayOf(0.0, 0.15, 0.0), N: Int = 120,
                      lo: Double = 200.0, hi: Double = 8000.0, flipAxis: Boolean = false, bands: Boolean = false, sig: Boolean = false): List<SweepMath.Meas> {
        val fs = 48000.0; val n = 4096; val sp = V.norm(pairDevice); val P = path(N, pairDevice)
        val out = ArrayList<SweepMath.Meas>()
        for (i in 0 until N) {
            val a = P.axis[i]; val mid = P.mid[i]
            val mics = listOf(V.sub(mid, V.scl(a, sp / 2)), V.add(mid, V.scl(a, sp / 2)))   // channel 0, channel 1
            val m = 2 * n; val re = Array(2) { DoubleArray(m) }; val im = Array(2) { DoubleArray(m) }
            for (s in srcs) {
                val img = doubleArrayOf(s.pos[0], -s.pos[1], s.pos[2])
                for (f in 1 until m / 2) {
                    val fr = f * fs / m; if (fr < s.lo || fr > s.hi) continue
                    val sr = g() * s.gain; val si = g() * s.gain; val w = 2 * PI * fr
                    for (k in 0..1) {
                        var r = 0.0; var q = 0.0
                        for ((p, gain) in listOf(s.pos to 1.0, img to 0.5)) {
                            val d = V.norm(V.sub(p, mics[k])); val ph = -w * d / V.C; r += gain / d * cos(ph); q += gain / d * sin(ph)
                        }
                        re[k][f] += sr * r - si * q; im[k][f] += sr * q + si * r
                    }
                }
            }
            for (k in 0..1) { for (f in 1 until m / 2) { re[k][m - f] = re[k][f]; im[k][m - f] = -im[k][f] }; V.fft(re[k], im[k], true) }
            val x0 = DoubleArray(n) { re[0][it + n / 2] }; val x1 = DoubleArray(n) { re[1][it + n / 2] }
            val sd = sqrt(x0.sumOf { it * it } / n) * 0.1
            for (k in 0 until n) { x0[k] += g() * sd; x1[k] += g() * sd }
            val (cands, q) = if (bands) V.bandCandidates(x0, x1, fs, sp, 0.0, V.BANDS, V.BANDS.indices.toList())
                             else Pair(V.windowCandidates(x0, x1, fs, sp, 0.0, lo = lo, hi = hi), V.lastQuality)
            val pn = V.add(mid, doubleArrayOf(g() * 0.01, g() * 0.01, g() * 0.01))
            val an = V.unit(V.add(if (flipAxis) V.scl(a, -1.0) else a, V.scl(doubleArrayOf(g(), g(), g()), PI / 180)))
            out.add(SweepMath.Meas(pn, an, cands, q, i * 4096 / fs, if (sig) Signature.window(x0, x1, fs) else null))
        }
        return out
    }

    private val target = doubleArrayOf(0.35, 1.0, -1.6)
    private fun err(r: SweepMath.Result?, truth: DoubleArray) = if (r == null) 99.0 else V.norm(V.sub(r.point, truth))

    /** Errors over [k] random draws, so one unlucky draw neither passes nor fails a test. */
    private fun errors(k: Int, pair: DoubleArray = doubleArrayOf(0.0, 0.15, 0.0)): List<Double> = (1..k).map {
        seed = 1000L + it * 7919
        err(V.solve(sweep(listOf(Src(target, 200.0, 8000.0, 1.0)), pairDevice = pair), V.norm(pair), centreOffset = 0.0), target)
    }.sorted()

    @Test fun findsSimulatedSource() {
        val e = errors(5)
        println("plain: errors " + e.map { "%.1f".format(it * 100) } + " cm")
        assertTrue("median ${e[2]}", e[2] < 0.05); assertTrue("worst ${e[4]}", e[4] < 0.10)
    }

    @Test fun micPairNotAlongTheLongAxis() {
        // e.g. bottom mic on the front edge and top mic on the back, near the camera
        val e = errors(5, doubleArrayOf(0.02, 0.14, -0.008))
        println("tilted pair: errors " + e.map { "%.1f".format(it * 100) } + " cm")
        assertTrue("median ${e[2]}", e[2] < 0.05); assertTrue("worst ${e[4]}", e[4] < 0.10)
    }

    @Test fun swappedChannelsPutTheSoundOnTheOtherSide() {
        // The failure seen on the S26 Ultra: the mic order assumed backwards.
        val meas = sweep(listOf(Src(target, 200.0, 8000.0, 1.0)), flipAxis = true)
        val r = V.solve(meas, 0.15, centreOffset = 0.0)!!
        val c = r.centre; val u = V.unit(V.sub(r.point, c)); val v = V.unit(V.sub(target, c))
        val ang = Math.toDegrees(acos((u[0] * v[0] + u[1] * v[1] + u[2] * v[2]).coerceIn(-1.0, 1.0)))
        println("swapped channels: ${"%.0f".format(ang)} degrees off, ambiguity ${"%.2f".format(r.ambiguity)}")
        assertTrue("a swapped pair must not look right", ang > 90)
    }

    @Test fun sweepDecidesTheMicOrder() {
        // Mics taken the wrong way round, no calibration: trying both orders must find the right one.
        seed = 4242L
        val meas = sweep(listOf(Src(target, 200.0, 8000.0, 1.0)), flipAxis = true)
        val r = V.solveEitherOrder(meas, 0.15)!!
        println("either order: flipped ${r.flipped}, margin ${"%.2f".format(r.orderMargin)}, error ${"%.1f".format(err(r, target) * 100)} cm")
        assertTrue(r.flipped); assertTrue(r.orderMargin > 0.1); assertTrue(err(r, target) < 0.08)
        seed = 4243L
        val ok = V.solveEitherOrder(sweep(listOf(Src(target, 200.0, 8000.0, 1.0))), 0.15)!!
        assertTrue(!ok.flipped); assertTrue(err(ok, target) < 0.08)
    }

    @Test fun soundMapFindsTwoSourcesWithTheirBands() {
        seed = 777L
        val hum = doubleArrayOf(-1.0, 0.5, -1.2)
        val meas = sweep(listOf(Src(target, 2500.0, 4500.0, 1.0), Src(hum, 250.0, 650.0, 1.0)), N = 160, bands = true)
        val srcs = V.findSources(meas, 0.15)
        for ((i, x) in srcs.withIndex()) println("map source ${i + 1}: ${x.point.joinToString { "%.2f".format(it) }}, ${V.BAND_NAMES.getOrElse(x.band) { "?" }}, strength ${"%.2f".format(x.strength)}, fit ${"%.2f".format(x.fit)}")
        val w = srcs.firstOrNull { V.norm(V.sub(it.point, target)) < 0.15 }
        val h = srcs.firstOrNull { V.norm(V.sub(it.point, hum)) < 0.35 }
        assertTrue("whine found", w != null && w.band == 2)
        assertTrue("hum found", h != null && h.band == 0)
        // the heat map's cost: 18 x 36 directions x 9 distances
        val M = SweepMath.Model(meas, 0.15); val t0 = System.nanoTime(); var acc = 0.0
        for (k in 0 until 18 * 36 * 9) acc += M.at(doubleArrayOf(k * 1e-4, 1.0, -1.0))
        println("heat map: ${(System.nanoTime() - t0) / 1_000_000} ms on this machine for ${meas.size} windows")
    }

    @Test fun oneFarSourceIsOneSource() {
        // far peaks smear along their ray: they must not come out as several sources side by side
        seed = 314L
        val far = doubleArrayOf(0.6, 1.1, -3.0)
        val srcs = V.findSources(sweep(listOf(Src(far, 2000.0, 8000.0, 1.0)), bands = true), 0.15)
        println("one far source: ${srcs.size} found, " + srcs.joinToString { "%.2f m off at ${it.point.joinToString { v -> "%.2f".format(v) }}, strength %.2f, fit %.2f, band ${it.band}".format(V.norm(V.sub(it.point, far)), it.strength, it.fit) })
        assertTrue(srcs.size == 1)
    }

    @Test fun liveMapPicksTheRightMicOrder() {
        seed = 2718L
        val meas = sweep(listOf(Src(target, 200.0, 8000.0, 1.0)), N = 60, flipAxis = true)   // mics taken the wrong way round
        val m = V.liveModel(meas, 0.15, false, meas[0].pos)
        val right = m.at(target); val mirror = SweepMath.Model(meas, 0.15).at(target)
        println("live map: fit at the true source ${"%.2f".format(right)} (chosen order) vs ${"%.2f".format(mirror)} (as listed)")
        assertTrue(right > 0.5 && right > mirror)
    }

    /** 30 s of sweeping (three loops): A heard 0-8 s and 20-26 s, B only 12-17 s, room noise (random cones) otherwise. */
    private fun intermittent(): Triple<List<SweepMath.Meas>, DoubleArray, DoubleArray> {
        val A = doubleArrayOf(0.35, 1.0, -1.6); val B = doubleArrayOf(-1.1, 0.5, -1.0)
        seed = 4242L
        val sA = sweep(listOf(Src(A, 2000.0, 8000.0, 1.0)), bands = true)
        val sB = sweep(listOf(Src(B, 700.0, 2000.0, 1.0)), bands = true)
        val P = path(120, doubleArrayOf(0.0, 0.15, 0.0))
        val out = (0 until 360).map { j ->
            val i = j % 120; val t = j * 4096.0 / 48000
            val m = when { t < 8 || (t >= 20 && t < 26) -> sA[i]; t >= 12 && t < 17 -> sB[i]
                else -> SweepMath.Meas(P.mid[i], P.axis[i], listOf(SweepMath.Cand(2 * rnd() - 1, 0.3, 0)), 0.15) }
            m.copy(t = t)
        }
        return Triple(out, A, B)
    }

    @Test fun soundsThatComeAndGoAreFoundOverTime() {
        val (meas, A, B) = intermittent()
        var t = System.nanoTime()
        val whole = V.findSources(meas, 0.15)
        println("timing: whole sweep %.1f s".format((System.nanoTime() - t) / 1e9)); t = System.nanoTime()
        val timed = V.findSourcesOverTime(meas, 0.15)
        println("timing: over time %.1f s".format((System.nanoTime() - t) / 1e9)); t = System.nanoTime()
        timed.forEach { V.activity(meas, it.src.point, 0.15) }
        println("timing: activity %.1f s".format((System.nanoTime() - t) / 1e9)); t = System.nanoTime()
        V.solveEitherOrder(meas, 0.15, 0.0)
        println("timing: solveEitherOrder %.1f s".format((System.nanoTime() - t) / 1e9))
        fun near(p: DoubleArray) = timed.minOfOrNull { V.norm(V.sub(it.src.point, p)) } ?: 99.0
        println("come and go: whole sweep ${whole.size} sources " + whole.joinToString { "%.2f m from A, %.2f m from B, fit %.2f".format(V.norm(V.sub(it.point, A)), V.norm(V.sub(it.point, B)), it.fit) })
        for (x in timed) println("come and go: timed %.2f m from A, %.2f m from B, fit %.2f, heard %.0f%% %s".format(V.norm(V.sub(x.src.point, A)), V.norm(V.sub(x.src.point, B)), x.src.fit, x.activeShare * 100,
            x.spans.joinToString { "%.0f-%.0f s".format(it.first, it.second) }))
        assertTrue("A found over time", near(A) < 0.4)
        assertTrue("B found over time", near(B) < 0.4)
        val b = timed.minByOrNull { V.norm(V.sub(it.src.point, B)) }!!
        assertTrue("B heard around 12-17 s", b.spans.any { it.first <= 15 && it.second >= 14 } && b.activeShare < 0.6)
    }

    private fun wav(name: String): Triple<FloatArray, FloatArray, Double> {
        val bytes = javaClass.classLoader!!.getResourceAsStream(name)!!.readBytes()
        val fs = java.nio.ByteBuffer.wrap(bytes, 24, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int.toDouble()
        val bb = java.nio.ByteBuffer.wrap(bytes, 44, bytes.size - 44).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val n = bb.remaining() / 2
        return Triple(FloatArray(n) { bb.get(2 * it) / 32768f }, FloatArray(n) { bb.get(2 * it + 1) / 32768f }, fs)
    }

    @Test fun copiedChannelsAreNotAMicPair() {
        // a real recording from the S26 Ultra ("mic", back mic, 96 kHz): one mic on both channels
        val (a, b, fs) = wav("s26_mic_back_copy_1s.wav")
        val (tau, coh) = V.tdoaMedian(a, b, fs)
        println("S26 mic/back: delay ${"%.1f".format(tau * fs)} samples, coherence ${"%.2f".format(coh)}, copy ${V.isCopy(a, b, fs)}")
        assertTrue(V.isCopy(a, b, fs))
        // two real mics 15 cm apart hearing room noise from all around, and one noise from a side: not copies
        seed = 77L
        val n = 48000; val d = 15
        val src = FloatArray(n + 100) { g().toFloat() }
        val diffuseA = FloatArray(n) { g().toFloat() }; val diffuseB = FloatArray(n) { g().toFloat() }
        val sideA = FloatArray(n) { src[it + 50] + 0.3f * diffuseA[it] }; val sideB = FloatArray(n) { src[it + 50 - d] + 0.3f * diffuseB[it] }
        // a diffuse room: 80 noises from random directions, each reaching the two mics up to 21 samples apart (14 cm at 48 kHz, around the body)
        val roomA = FloatArray(n); val roomB = FloatArray(n)
        repeat(80) { val lag = ((2 * rnd() - 1) * 21).roundToInt(); val z = FloatArray(n + 60) { g().toFloat() }
            for (i in 0 until n) { roomA[i] += z[i + 30]; roomB[i] += z[i + 30 - lag] } }
        for (i in 0 until n) { roomA[i] += 0.3f * diffuseA[i] * 9f; roomB[i] += 0.3f * diffuseB[i] * 9f }
        val (_, qRoom) = V.tdoaMedian(roomA, roomB, 48000.0); val (_, qSide) = V.tdoaMedian(sideA, sideB, 48000.0)
        println("coherence: copy ${"%.2f".format(coh)}, diffuse room ${"%.2f".format(qRoom)}, side source ${"%.2f".format(qSide)}")
        println("side source 15 samples: copy ${V.isCopy(sideA, sideB, 48000.0)}; diffuse room: copy ${V.isCopy(roomA, roomB, 48000.0)}")
        assertTrue(!V.isCopy(sideA, sideB, 48000.0) && !V.isCopy(roomA, roomB, 48000.0))
    }

    @Test fun liveMapIsQuickEnough() {
        // one live update: 160 windows scored on 48 x 48 cells at 4 heights (the app does this about every 1.5 s)
        seed = 31L
        val meas = sweep(listOf(Src(target, 700.0, 8000.0, 1.0)), N = 160, bands = true)
        val m = SweepMath.Model(meas, 0.15)
        val t = System.nanoTime(); var best = 0.0
        for (j in 0 until 48) for (i in 0 until 48) for (h in 0 until 4) best = max(best, m.at(doubleArrayOf(-4.8 + i * 0.2, 0.2 + h * 0.5, -4.8 + j * 0.2)))
        val s = (System.nanoTime() - t) / 1e9
        println("live update: %.2f s on this machine, best fit %.2f".format(s, best))
        assertTrue(s < 0.5)
    }

    @Test fun firstSoundOnlyBeatsReverberation() = reverb(1.0, listOf(512, 1024, 2048), "open view", mustWin = false)

    @Test fun firstSoundOnlyFindsAHiddenSource() = reverb(0.35, listOf(256, 512, 1024), "hidden (direct 0.35)", mustWin = true)

    private fun reverb(direct: Double, lens: List<Int>, label: String, mustWin: Boolean) {
        // a 4 x 5 x 2.6 m room: short sounds (20 ms bursts) 2 m away, its six first echoes (walls, floor, ceiling, gain 0.75)
        // and a late reverberant tail as loud as the direct sound, different at each mic
        seed = 909L
        val fs = 48000.0; val n = 4096; val sp = 0.15
        val room = doubleArrayOf(4.0, 2.6, 5.0); val srcPos = doubleArrayOf(3.2, 0.9, 3.8)
        val images = ArrayList<Pair<DoubleArray, Double>>(); images.add(srcPos to direct)
        for (k in 0..2) { val a = srcPos.copyOf(); a[k] = -srcPos[k]; images.add(a to 0.75); val b = srcPos.copyOf(); b[k] = 2 * room[k] - srcPos[k]; images.add(b to 0.75) }
        var okFull = 0; val okOn = IntArray(lens.size); var seen = 0; val trials = 100
        repeat(trials) { t ->
            val mid = doubleArrayOf(1.6 + 0.4 * sin(t * 0.3), 1.2 + 0.2 * cos(t * 0.7), 2.0 + 0.2 * sin(t * 0.5))
            val ax = V.unit(doubleArrayOf(cos(t * 0.9), 0.4 * sin(t * 0.4), sin(t * 0.9)))
            val mics = listOf(V.sub(mid, V.scl(ax, sp / 2)), V.add(mid, V.scl(ax, sp / 2)))
            val burst = DoubleArray(960) { g() * sin(PI * it / 960) }
            val start = 600 + (rnd() * 1500).toInt()
            val x = Array(2) { DoubleArray(n) { g() * 0.01 } }
            val dDirect = V.norm(V.sub(srcPos, mid))
            for (k in 0..1) {
                for ((p, gain) in images) { val d = V.norm(V.sub(p, mics[k])); val lag = (d / V.C * fs).roundToInt()
                    for (i in burst.indices) { val q = start + lag + i; if (q in 0 until n) x[k][q] += gain * burst[i] / d } }
                // late tail from 10 ms after the direct sound, decaying with T60 = 0.5 s, same energy as the direct sound
                val t0 = start + (dDirect / V.C * fs).roundToInt() + 480
                var e = 0.0; val tail = DoubleArray(n) { i -> if (i < t0) 0.0 else g() * exp(-6.9 * (i - t0) / (0.5 * fs)) }
                for (v in tail) e += v * v
                val de = burst.sumOf { it * it } / (dDirect * dDirect); val gn = sqrt(de / e)   // tail as loud as an unblocked direct sound
                for (i in 0 until n) x[k][i] += tail[i] * gn
            }
            val truth = (V.norm(V.sub(srcPos, mics[0])) - V.norm(V.sub(srcPos, mics[1]))) / sp
            val full = V.windowCandidates(x[0], x[1], fs, sp, 0.0, k = 1)
            if (full.isNotEmpty() && abs(full[0].cos - truth) < 0.1) okFull++
            for ((li, L) in lens.withIndex()) {
                val seg = V.onsetSegment(x[0], x[1], 0.0002, L)
                if (seg != null) { if (li == 0) seen++; val c = V.windowCandidates(seg.first, seg.second, fs, sp, 0.0, k = 1); if (c.isNotEmpty() && abs(c[0].cos - truth) < 0.1) okOn[li]++ }
            }
        }
        println("reverberant room, $label: right direction, whole window %d of %d; first sound only: %s (onsets found %d)".format(okFull, trials,
            lens.indices.joinToString { "%d samples %d".format(lens[it], okOn[it]) }, seen))
        assertTrue(seen > trials * 0.9 && (if (mustWin) okOn.max() > okFull + trials / 10 else okOn[1] >= okFull - trials / 20))
    }

    @Test fun twoSourcesAtOnceEachGetTheirOwnSignature() {
        // a hiss (leak, 5-12 kHz) at A and a rumble (200-700 Hz) at B, both all the time: every window holds both
        seed = 2024L
        val A = doubleArrayOf(0.35, 1.0, -1.6); val B = doubleArrayOf(-1.0, 0.4, -1.2)
        val meas = sweep(listOf(Src(A, 5000.0, 12000.0, 1.0), Src(B, 200.0, 700.0, 1.5)), bands = true, sig = true)
        val srcs = V.findSources(meas, 0.15)
        val masks = Signature.attributeBands(meas, srcs.map { it.point }, 0.15)
        val labels = srcs.indices.map { j -> Signature.buildFor(j, meas, masks, 1.0)?.let { Signature.classify(it) } }
        for ((j, x) in srcs.withIndex()) println("two at once: source ${j + 1} %.2f m from A, %.2f m from B: %s, %s".format(V.norm(V.sub(x.point, A)), V.norm(V.sub(x.point, B)),
            labels[j]?.label ?: "-", labels[j]?.facts ?: ""))
        val nearA = srcs.indexOfFirst { V.norm(V.sub(it.point, A)) < 0.3 }; val nearB = srcs.indexOfFirst { V.norm(V.sub(it.point, B)) < 0.3 }
        assertTrue("both found", nearA >= 0 && nearB >= 0)
        assertTrue("A is a hiss", labels[nearA]?.label == "hiss")
        assertTrue("B is a rumble", labels[nearB]?.label == "rumble")
    }

    @Test fun swappingKeepsBandsAndTimes() {
        val m = SweepMath.Meas(doubleArrayOf(0.0, 0.0, 0.0), doubleArrayOf(0.0, 1.0, 0.0), listOf(SweepMath.Cand(0.3, 1.0, 2)), 0.5, 12.5)
        val s = V.swapped(listOf(m))[0]
        assertTrue(s.cands[0].band == 2 && s.cands[0].cos == -0.3 && s.t == 12.5 && s.q == 0.5)
    }

    @Test fun noiseOverTimeGivesNoSource() {
        for (k in 1..3) {
            seed = 500L + k
            val P = path(120, doubleArrayOf(0.0, 0.15, 0.0))
            val meas = (0 until 360).map { j -> SweepMath.Meas(P.mid[j % 120], P.axis[j % 120], listOf(SweepMath.Cand(2 * rnd() - 1, 1.0, 0)), 1.0, j * 4096.0 / 48000) }
            val timed = V.findSourcesOverTime(meas, 0.15)
            println("noise over time, draw $k: ${timed.size} sources, fits ${timed.map { "%.2f".format(it.src.fit) }}")
            assertTrue("random cones over time must give no source", timed.isEmpty())
        }
    }

    @Test fun noSourceAtTheEdgeOfTheSearch() {
        // cones that fit nothing (random cosines): nothing may be reported at the 8 m search limit
        seed = 99L
        val P = path(120, doubleArrayOf(0.0, 0.15, 0.0))
        val meas = (0 until 120).map { SweepMath.Meas(P.mid[it], P.axis[it], listOf(SweepMath.Cand(2 * rnd() - 1, 1.0, 0)), 1.0) }
        val srcs = V.findSources(meas, 0.15)
        val c = srcs.firstOrNull()?.let { V.norm(V.sub(it.point, P.mid.reduce { a, b -> V.add(a, b) }.let { s -> V.scl(s, 1.0 / P.mid.size) })) }
        println("random cones: ${srcs.size} sources, fits ${srcs.map { "%.2f".format(it.fit) }}, nearest at ${c?.let { "%.2f".format(it) } ?: "-"} m")
        assertTrue("random cones must give no source", srcs.isEmpty())
    }

    @Test fun pickTheSoundIgnoresALouderNoiseElsewhere() {
        val other = doubleArrayOf(-1.2, 0.6, -0.8)
        val srcs = listOf(Src(target, 2500.0, 4500.0, 1.0), Src(other, 200.0, 1800.0, 2.0))
        val all = V.solve(sweep(srcs), 0.15, centreOffset = 0.0)
        val picked = V.solve(sweep(srcs, lo = 2300.0, hi = 4700.0), 0.15, centreOffset = 0.0)
        println("two sounds: all bands error ${"%.0f".format(err(all, target) * 100)} cm, picked band error ${"%.1f".format(err(picked, target) * 100)} cm")
        assertTrue(err(picked, target) < 0.08)
        assertTrue(err(picked, target) < err(all, target))
    }

    @Test fun clickTimingMatchesGeometry() {
        val fs = 48000.0; val n = 2400; val delay = 9.4                       // channel 1 hears it 9.4 samples earlier
        val click = DoubleArray(n); for (i in 0 until 200) click[600 + i] = g() * exp(-i / 30.0)
        fun shifted(d: Double): DoubleArray {
            var m = 1; while (m < 2 * n) m *= 2
            val re = DoubleArray(m); val im = DoubleArray(m); click.copyInto(re); V.fft(re, im, false)
            for (f in 0 until m) { val k = if (f <= m / 2) f else f - m; val ph = -2 * PI * k * d / m
                val r = re[f] * cos(ph) - im[f] * sin(ph); val q = re[f] * sin(ph) + im[f] * cos(ph); re[f] = r; im[f] = q }
            V.fft(re, im, true); return re.copyOf(n)
        }
        val noise = DoubleArray(4000) { g() * 1e-4 }
        val tau = V.snapTdoa(shifted(delay), click, noise, noise, fs)
        println("click: measured ${"%.2f".format(tau * fs)} samples, true $delay")
        assertTrue(abs(tau * fs - delay) < 0.3)
    }

    @Test fun followModeHomesInFromAnEarlierAnswer() {
        val meas = sweep(listOf(Src(target, 200.0, 8000.0, 1.0)), N = 70)
        val start = V.add(target, doubleArrayOf(0.2, -0.15, 0.15))
        val r = V.refine(meas, 0.15, start)
        println("follow: from ${"%.0f".format(err(null, target).let { V.norm(V.sub(start, target)) * 100 })} cm to ${"%.1f".format(err(r, target) * 100)} cm")
        assertTrue(err(r, target) < 0.05)
    }
}
