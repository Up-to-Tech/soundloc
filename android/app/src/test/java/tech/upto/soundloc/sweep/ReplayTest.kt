package tech.upto.soundloc.sweep

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile
import kotlin.math.*

/**
 * A recording shared from the app (Save raw data) replayed through the app's own code: windows, candidates,
 * signatures, sources over the whole sweep and over time, what each sounds like.  Runs only with
 * SOUNDLOC_REPLAY=/path/to/soundloc-sweep-….zip
 */
class ReplayTest {
    private fun num(meta: String, key: String) = Regex("\"$key\":(-?[0-9.eE+-]+)").find(meta)?.groupValues?.get(1)?.toDouble()

    @Test fun replay() {
        val path = System.getenv("SOUNDLOC_REPLAY"); assumeTrue(path != null && File(path).exists())
        val z = ZipFile(path!!)
        fun text(n: String) = z.getInputStream(z.getEntry(n)).bufferedReader().readText()
        val meta = text("meta.json")
        val fs = num(meta, "fs")!!; val win = num(meta, "window")!!.toInt(); val spacing = num(meta, "spacing")!!; val offset = num(meta, "offset") ?: 0.0
        val sign = num(meta, "order_sign") ?: 1.0
        val wav = z.getInputStream(z.getEntry("audio.wav")).readBytes()
        val bb = ByteBuffer.wrap(wav, 44, wav.size - 44).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val frames = bb.remaining() / 2; val a = DoubleArray(frames); val b = DoubleArray(frames)
        for (i in 0 until frames) { a[i] = bb.get() / 32768.0; b[i] = bb.get() / 32768.0 }
        val times = text("audio_times.csv").lines().drop(1).filter { it.isNotBlank() }.map { it.split(",").let { p -> Pair(p[0].toLong(), p[1].toLong()) } }
        fun nanosAt(f: Long): Long { val i = times.indexOfLast { it.first <= f }.coerceAtLeast(0); val (f0, t0) = times[i]; return t0 + ((f - f0) * 1e9 / fs).toLong() }
        val poses = text("poses.csv").lines().drop(1).filter { it.isNotBlank() }.map { l -> val p = l.split(",").map { it.toDouble() }
            Triple(p[0].toLong(), doubleArrayOf(p[1], p[2], p[3]), doubleArrayOf(p[4], p[5], p[6])) }
        val meas = ArrayList<SweepMath.Meas>(); var t0 = 0L
        var f = 0
        while (f + win <= frames) {
            val x0 = a.copyOfRange(f, f + win); val x1 = b.copyOfRange(f, f + win)
            val tc = nanosAt((f + win / 2).toLong())
            val p = poses.minByOrNull { abs(it.first - tc) }!!
            if (abs(p.first - tc) < 150_000_000L) {
                if (t0 == 0L) t0 = tc
                val (raw, q) = SweepMath.bandCandidates(x0, x1, fs, spacing, offset, SweepMath.BANDS, SweepMath.BANDS.indices.toList())
                meas.add(SweepMath.Meas(p.second, p.third, raw.map { SweepMath.Cand(it.cos * sign, it.w, it.band) }, q, (tc - t0) / 1e9, Signature.window(x0, x1, fs)))
            }
            f += win
        }
        val whole = SweepMath.findSources(meas, spacing)
        val timed = SweepMath.findSourcesOverTime(meas, spacing)
        val ctr = meas.map { it.pos }.reduce { u, v -> SweepMath.add(u, v) }.let { SweepMath.scl(it, 1.0 / meas.size) }
        fun same(u: DoubleArray, v: DoubleArray): Boolean { val p = SweepMath.unit(SweepMath.sub(u, ctr)); val q = SweepMath.unit(SweepMath.sub(v, ctr))
            return SweepMath.norm(SweepMath.sub(u, v)) < 0.5 || p[0] * q[0] + p[1] * q[1] + p[2] * q[2] > cos(Math.toRadians(12.0)) }
        val srcs = (whole + timed.map { it.src }.filter { t -> whole.none { same(it.point, t.point) } }).take(5)
        val masks = Signature.attributeBands(meas, srcs.map { it.point }, spacing)
        println("replay: ${meas.size} windows of ${win} at ${fs.toInt()} Hz, whole ${whole.size}, over time ${timed.size}")
        for ((j, s) in srcs.withIndex()) {
            val act = SweepMath.activity(meas, s.point, spacing)
            val sg = Signature.buildFor(j, meas, masks, if (act.isEmpty()) 1.0 else act.count { it }.toDouble() / act.size)
            val w = sg?.let { Signature.classify(it) }
            println("replay source ${j + 1}: %.2f m from the sweep, fit %.2f, heard %s, %s (%s) voiced %.2f spread %.2f fluct %.1f breadth %.2f".format(SweepMath.norm(SweepMath.sub(s.point, ctr)), s.fit,
                act.joinToString("") { if (it) "●" else "○" }, w?.label, w?.facts, sg?.voiced ?: 0.0, sg?.pitchSpread ?: 0.0, sg?.fluct ?: 0.0, sg?.breadth ?: 0.0))
        }
    }
}
