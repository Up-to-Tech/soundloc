package tech.upto.soundloc.sweep

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BenchTest {
    private val C = SweepMath.C

    @Test fun physicalMicTimingPasses() {
        // 14 cm pair, channel 1 on top: speaker at the top -> t0 - t1 = +d/c; bottom -> -d/c; side -> 0
        val d = 0.14
        val ok = Bench.MicRow("camcorder", d / C, -d / C, 0.0, 0.8, 14.0)
        assertTrue(ok.physical); assertEquals(14.0, ok.spacingCm, 0.01)
        // processed stereo: the lag barely moves when the phone turns
        val processed = Bench.MicRow("mic", 0.00002, -0.00001, 0.0, 0.9, 14.0)
        assertFalse(processed.physical)
        // swapped channels are still physical, with a negative spacing
        val swapped = Bench.MicRow("unprocessed", -d / C, d / C, 0.0, 0.7, 14.0)
        assertTrue(swapped.physical); assertTrue(swapped.spacingCm < 0)
        assertEquals("camcorder", Bench.bestMic(listOf(processed, ok))!!.name)
    }

    @Test fun scoringAndReport() {
        val truth = doubleArrayOf(1.0, 0.0, -1.0)
        val run = Bench.score(listOf(truth), listOf(doubleArrayOf(1.05, 0.0, -1.0)), doubleArrayOf(0.0, 0.0, 0.0), 6.0, 0.4)
        assertEquals(5.0, run.errCm, 0.01)
        val c = Bench.CASES.first { it.id == "noise1" }
        assertTrue(Bench.passed(c, run))
        val lines = Bench.report("v", "phone", listOf(Bench.MicRow("camcorder", 0.14 / C, -0.14 / C, 0.0, 0.8, 14.0)),
            mapOf("noise1" to listOf(run, run, run)), "not possible")
        println(lines.joinToString("\n"))
        assertTrue(lines.any { it.contains("Good enough for: Steady broadband sounds") })
        assertTrue(lines.any { it.contains("Noise at 1 m: 3 run(s)") && it.endsWith("PASS") })
    }

    @Test fun noPhysicalSourceMeansNotGoodEnough() {
        val lines = Bench.report("v", "phone", listOf(Bench.MicRow("mic", 0.0, 0.0, 0.0, 0.9, 14.0)), emptyMap())
        assertTrue(lines.any { it.contains("NOT good enough") })
    }

    @Test fun selfTestVerdicts() {
        val l = listOf(0.00036, 0.00035, 0.00037, 0.00036); val r = listOf(-0.00039, -0.00040, -0.00038, -0.00039)
        assertTrue(Bench.SelfRow("camcorder", l, r).strong)                       // lag flips between the ends
        assertTrue(Bench.SelfRow("mic", l, l).oneSpeaker)                         // one speaker: same clear lag twice
        val fake = listOf(0.00001, -0.00001, 0.0, 0.00002)                      // processed stereo: no lag
        assertFalse(Bench.SelfRow("voice", fake, fake).physical)
        val lines = Bench.report("v", "phone", emptyList(), emptyMap(), null, listOf(Bench.SelfRow("voice", fake, fake)))
        assertTrue(lines.any { it.contains("NOT good enough") })
        assertEquals(2, Bench.CASES.count { it.oneDevice })
        // measured on a Galaxy S26 Ultra, camcorder source: the path around the body is longer than the spacing
        val s26 = Bench.SelfRow("camcorder", List(9) { -0.200 / C }, List(9) { 0.173 / C })
        assertTrue(s26.strong)
    }

    @Test fun clickTimingInARecording() {
        val fs = 48000; val n = fs * 2; val rnd = java.util.Random(3)
        val a = FloatArray(n) { (rnd.nextGaussian() * 1e-4).toFloat() }; val b = FloatArray(n) { (rnd.nextGaussian() * 1e-4).toFloat() }
        val delay = 17                                                          // channel 1 hears each click 17 samples later
        var t = 9000
        while (t + 400 < n) { for (i in 0 until 150) { val v = (rnd.nextGaussian() * Math.exp(-i / 30.0)).toFloat(); a[t + i] += v; b[t + delay + i] += v }; t += fs / 4 }
        val taus = SweepMath.clickTdoas(a, b, fs.toDouble())
        println("clicks: ${taus.size}, median ${"%.2f".format(Bench.median(taus) * fs)} samples (true ${-delay})")
        assertTrue(taus.size >= 6)
        assertEquals(-delay.toDouble(), Bench.median(taus) * fs, 0.3)
    }

    @Test fun exportWritesTheReplayFormat() {
        val fs = 48000; val n = 4800
        val samples = ShortArray(2 * n) { (if (it % 2 == 0) 1000 else -1000).toShort() }
        val poses = listOf(ExportWriter.PoseRow(5L, doubleArrayOf(0.0, 1.3, 0.0), doubleArrayOf(0.0, 1.0, 0.0), doubleArrayOf(0.0, 1.36, 0.0), floatArrayOf(0f, 0f, 0f, 1f)))
        val meta = ExportWriter.json(mapOf("format" to 1, "fs" to fs, "spacing" to 0.143, "truths" to listOf(listOf(1.0, 2.0, 3.0)), "case" to "noise1", "note" to "a \"quoted\" word"))
        val f = File(System.getProperty("java.io.tmpdir"), "soundloc-export-test.zip")
        ExportWriter.write(f, samples, fs, listOf(longArrayOf(0, 5)), poses, meta)
        val names = java.util.zip.ZipFile(f).use { z -> z.entries().toList().map { it.name } }
        assertEquals(listOf("audio.wav", "audio_times.csv", "poses.csv", "meta.json"), names)
        println("export: ${f.absolutePath}")
    }
}
