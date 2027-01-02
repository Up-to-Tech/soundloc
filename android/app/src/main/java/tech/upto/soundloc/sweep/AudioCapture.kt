package tech.upto.soundloc.sweep

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.media.MicrophoneInfo
import android.os.Build
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Stereo capture from the phone's own mics.  Web pages only get one channel on some phones;
 * an app can ask for the camcorder or unprocessed source, which on most phones records the
 * bottom and top mics as two channels.  [check] finds the first source and device that give
 * two separate channels; [start] then streams it, with every sample timed on the boot clock
 * (the clock ARCore camera frames use on most phones).
 */
const val SPEC_BANDS = 48

class AudioCapture(private val ctx: Context) {
    @Volatile var fs = 48000
    data class Choice(val source: Int, val sourceName: String, val device: AudioDeviceInfo?, val deviceName: String, val rate: Int = 48000)

    interface Listener {
        fun onWindow(x0: DoubleArray, x1: DoubleArray, centreNanos: Long)
        /** A short sound (snap, click, knock, scratch): gated windows and the time of its onset. */
        fun onSnap(a: DoubleArray, b: DoubleArray, na: DoubleArray, nb: DoubleArray, onsetNanos: Long)
        fun onLevel(db: Double)
        /** Level in [SPEC_BANDS] log-spaced bands from 100 Hz to fs/2, dB. */
        fun onSpectrum(db: FloatArray, fs: Int)
    }

    /** Mic of channel 1 minus mic of channel 0, device frame (x right, y up, z out of the screen), metres; null if unknown. */
    @Volatile var pairVector: DoubleArray? = null
    @Volatile var activeReport: List<String> = emptyList()

    private fun known(p: MicrophoneInfo.Coordinate3F) =
        p != MicrophoneInfo.POSITION_UNKNOWN && listOf(p.x, p.y, p.z).all { it.isFinite() && it > -0.5f && it < 0.5f }

    /** The vector between the two active mics with known positions, order unknown (processed channels). */
    @Volatile var pairAny: DoubleArray? = null

    /** Which physical mic feeds each channel, from AudioRecord.getActiveMicrophones (Android 9+). */
    private fun activeInfo(r: AudioRecord): Pair<List<String>, DoubleArray?> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return Pair(listOf("active microphones: needs Android 9"), null)
        return try {
            val lines = ArrayList<String>(); val pos = HashMap<Int, DoubleArray>()
            val anyPos = ArrayList<DoubleArray>(); val seen = HashSet<Int>()
            for (m in r.activeMicrophones) {
                val p = m.position
                val known = known(p)
                // only mics that feed a channel count, once each (Samsung can list extra active mics with no channel)
                if (known && m.channelMapping.isNotEmpty() && seen.add(m.id)) anyPos.add(doubleArrayOf(p.x.toDouble(), p.y.toDouble(), p.z.toDouble()))
                if (m.channelMapping.isEmpty()) lines.add("active, no channel: mic ${m.id} '${m.description}'" + if (known) " at x ${"%.3f".format(p.x)} y ${"%.3f".format(p.y)}" else "")
                for (cm in m.channelMapping) {
                    val direct = cm.second == MicrophoneInfo.CHANNEL_MAPPING_DIRECT
                    lines.add("channel ${cm.first}: mic ${m.id} '${m.description}', ${if (direct) "direct" else "processed"}, " +
                        if (known) "at x ${"%.3f".format(p.x)} y ${"%.3f".format(p.y)} z ${"%.3f".format(p.z)} m" else "position unknown")
                    if (known && direct && !pos.containsKey(cm.first)) pos[cm.first] = doubleArrayOf(p.x.toDouble(), p.y.toDouble(), p.z.toDouble())
                }
            }
            lastAny = if (anyPos.size == 2) SweepMath.sub(anyPos[1], anyPos[0]) else null
            val a = pos[0]; val b = pos[1]
            val d = if (a != null && b != null) SweepMath.sub(b, a) else null
            Pair(lines.ifEmpty { listOf("active microphones: none reported") }, if (d != null && SweepMath.norm(d) in 0.03..0.4) d else null)
        } catch (e: Exception) { Pair(listOf("active microphones unavailable: ${e.message}"), null) }
    }

    private var lastAny: DoubleArray? = null

    // ---- raw recording for export: interleaved 16-bit stereo plus (frame, boot-clock nanos) pairs
    @Volatile var rawOn = false
    private val rawBlocks = ArrayList<ShortArray>()
    private val rawTimes = ArrayList<LongArray>()
    @Volatile private var rawFrames = 0L
    fun rawReset() = synchronized(rawBlocks) { rawBlocks.clear(); rawTimes.clear(); rawFrames = 0L }
    /** (interleaved samples, times as (frame, nanos)) of everything recorded since [rawReset] while [rawOn]. */
    fun rawSnapshot(): Pair<ShortArray, List<LongArray>> = synchronized(rawBlocks) {
        val n = rawBlocks.sumOf { it.size }; val out = ShortArray(n); var k = 0
        for (b in rawBlocks) { b.copyInto(out, k); k += b.size }
        Pair(out, ArrayList(rawTimes))
    }
    private val rawMaxFrames get() = 90L * fs                    // keep at most 90 s

    @Volatile var sweeping = false
    /** Windows also go to the listener for the live map. */
    @Volatile var live = false
    @Volatile var snapping = false
    /** Detect short sounds during a sweep too (clicks, knocks, scratches). */
    @Volatile var events = false
    var listener: Listener? = null
    private var thread: Thread? = null
    @Volatile private var running = false

    private fun sources(): List<Pair<Int, String>> {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val out = ArrayList<Pair<Int, String>>()
        if (am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true")
            out.add(MediaRecorder.AudioSource.UNPROCESSED to "unprocessed")
        out.add(MediaRecorder.AudioSource.CAMCORDER to "camcorder")
        out.add(MediaRecorder.AudioSource.MIC to "mic")
        out.add(MediaRecorder.AudioSource.VOICE_RECOGNITION to "voice recognition")
        if (out.none { it.second == "unprocessed" }) out.add(MediaRecorder.AudioSource.UNPROCESSED to "unprocessed (not announced)")
        return out
    }

    private fun builtInMics(): List<AudioDeviceInfo> {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return am.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
    }

    /** What the phone says about its mics: names, positions in metres (device frame, y up). */
    fun micInfo(): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return emptyList()
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return try {
            am.microphones.map { m ->
                val p = m.position
                if (!known(p)) "mic ${m.id} '${m.description}', position unknown"
                else "mic ${m.id} '${m.description}' at x ${"%.3f".format(p.x)} y ${"%.3f".format(p.y)} z ${"%.3f".format(p.z)} m"
            }
        } catch (e: Exception) { listOf("microphone list unavailable: ${e.message}") }
    }

    @SuppressLint("MissingPermission")
    private fun open(choice: Choice): AudioRecord? {
        val rate = choice.rate
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
        if (min <= 0) return null
        return try {
            val r = AudioRecord.Builder().setAudioSource(choice.source)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build())
                .setBufferSizeInBytes(max(min, rate * 2 * 4 / 4)).build()
            if (r.sampleRate != rate) { r.release(); return null }
            if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); return null }
            if (choice.device != null) r.preferredDevice = choice.device
            r
        } catch (e: Exception) { null }
    }

    /** Try every source x built-in mic; returns (first stereo choice or null, report lines). */
    /** Tries every source and device and keeps the best: channels mapped directly to single mics first,
     *  then the least processed source (unprocessed, camcorder, voice recognition, mic). */
    fun check(progress: (String) -> Unit): Pair<Choice?, List<String>> {
        val found = ArrayList<Pair<Choice, Int>>()
        val report = ArrayList<String>()
        report.add("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
        report.addAll(micInfo())
        val devices = listOf<AudioDeviceInfo?>(null) + builtInMics()
        for ((src, name) in sources()) for (d in devices) {
            val dn = if (d == null) "default device" else "built-in mic '${d.address}'"
            val choice = Choice(src, name, d, dn)
            val r = open(choice)
            if (r == null) { report.add("$name, $dn: cannot open in stereo"); progress(report.last()); continue }
            val n = fs; val buf = FloatArray(2 * n); var got = 0; var direct = false; var bothMics = false
            try {
                r.startRecording()
                val t0 = System.currentTimeMillis()
                while (got < buf.size && System.currentTimeMillis() - t0 < 2500) {
                    val k = r.read(buf, got, buf.size - got, AudioRecord.READ_BLOCKING); if (k <= 0) break; got += k
                }
                if (got > 0) { val (lines, d) = activeInfo(r); report.addAll(lines.map { "    $it" }); direct = d != null; bothMics = lastAny != null }
                r.stop()
            } catch (e: Exception) { }
            r.release()
            val frames = got / 2
            val a = FloatArray(frames) { buf[2 * it] }; val b = FloatArray(frames) { buf[2 * it + 1] }
            val ok0 = frames > fs / 2 && SweepMath.isStereo(a.copyOfRange(fs / 10, frames), b.copyOfRange(fs / 10, frames))
            var e0 = 0.0; var e1 = 0.0; for (i in 0 until frames) { e0 += a[i] * a[i]; e1 += b[i] * b[i] }
            val gap = if (e0 > 0 && e1 > 0) "%.1f dB".format(10 * log10(e0 / e1)) else "-"
            // how consistent the two channels are on the room's own sound: processing (noise reduction, stereo effects) lowers it
            val (_, coh) = if (ok0) SweepMath.tdoaMedian(a.copyOfRange(fs / 10, frames), b.copyOfRange(fs / 10, frames), fs.toDouble()) else Pair(0.0, 0.0)
            // one mic copied to both channels (slightly differently processed): the delay is always 0 and the channels agree almost perfectly
            val copy = ok0 && SweepMath.isCopy(a.copyOfRange(fs / 10, frames), b.copyOfRange(fs / 10, frames), fs.toDouble())
            val ok = ok0 && !copy
            report.add("$name, $dn: ${if (ok) "two separate channels ✓" else if (copy) "one mic copied to both channels ✗ (delay always 0)" else "one channel"} (level gap $gap${if (ok0) ", coherence on the room's sound ${"%.2f".format(coh)}" else ""})")
            progress(report.last())
            if (ok) {
                // Both physical mics active matters more than the source name: Samsung marks every channel "processed".
                val rank = (if (direct) 20 else 0) + (if (bothMics) 10 else 0) + when { name.startsWith("unprocessed") -> 3; name == "camcorder" -> 2; name == "voice recognition" -> 1; else -> 0 }
                found.add(choice to rank)
                if (direct) report.add("    channels map directly to single mics ✓")
            }
        }
        stereoChoices = found.sortedByDescending { it.second }.map { it.first }
        val best = found.maxByOrNull { it.second }?.first ?: return Pair(null, report)
        report.add("chosen: ${best.sourceName}, ${best.deviceName}")
        progress(report.last())
        val hi = tryHigh(best, report); progress(report.last())
        return Pair(hi ?: best, report)
    }

    /** Every source that gave two channels in the last [check], best first. */
    @Volatile var stereoChoices: List<Choice> = emptyList()
    /** The ultrasound line of the last [check]. */
    @Volatile var ultrasoundNote: String? = null

    /** Record [seconds] of stereo from [choice] (streaming must be stopped).  Null if it cannot open. */
    @SuppressLint("MissingPermission")
    fun record(choice: Choice, seconds: Double): Pair<FloatArray, FloatArray>? {
        val r = open(choice) ?: return null
        val n = (choice.rate * seconds).toInt(); val buf = FloatArray(2 * n); var got = 0
        try {
            r.startRecording(); val t0 = System.currentTimeMillis()
            while (got < buf.size && System.currentTimeMillis() - t0 < (seconds * 1000 + 1500)) { val k = r.read(buf, got, buf.size - got, AudioRecord.READ_BLOCKING); if (k <= 0) break; got += k }
            r.stop()
        } catch (e: Exception) { } finally { r.release() }
        val fr = got / 2; val skip = min(fr, choice.rate / 10)      // drop the first 100 ms
        return Pair(FloatArray(fr - skip) { buf[2 * (it + skip)] }, FloatArray(fr - skip) { buf[2 * (it + skip) + 1] })
    }

    /** Play clicks (4 per second) on one output channel of the phone's own speakers.  On phones with
     *  stereo speakers the left and right channels come out of opposite ends of the phone. */
    fun playClicks(seconds: Double, left: Boolean) {
        val rate = 48000; val n = (seconds * rate).toInt(); val buf = FloatArray(2 * n)
        val rnd = java.util.Random(1); val len = (0.003 * rate).toInt()
        var t = (0.2 * rate).toInt()
        while (t + len < n) { for (i in 0 until len) buf[2 * (t + i) + (if (left) 0 else 1)] = (rnd.nextGaussian() * 0.5 * Math.exp(-i / (0.0006 * rate))).toFloat().coerceIn(-1f, 1f); t += rate / 4 }
        val track = android.media.AudioTrack.Builder()
            .setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build())
            .setTransferMode(android.media.AudioTrack.MODE_STATIC).setBufferSizeInBytes(buf.size * 4).build()
        try { track.write(buf, 0, buf.size, android.media.AudioTrack.WRITE_BLOCKING); track.play(); Thread.sleep((seconds * 1000).toLong() + 100) }
        catch (e: Exception) { } finally { try { track.stop() } catch (e: Exception) { }; track.release() }
    }

    /** Record from [choice] while the phone plays clicks on one speaker; returns the clicks' time differences. */
    fun selfTest(choice: Choice, left: Boolean, seconds: Double = 2.5): List<Double> {
        var rec: Pair<FloatArray, FloatArray>? = null
        val t = Thread { rec = record(choice, seconds + 0.4) }.also { it.start() }
        Thread.sleep(250); playClicks(seconds, left); t.join()
        val r = rec ?: return emptyList()
        return SweepMath.clickTdoas(r.first, r.second, choice.rate.toDouble())
    }

    /** Can this source record two channels at 96 kHz?  Reports how much sound there is above 22 kHz. */
    @SuppressLint("MissingPermission")
    private fun tryHigh(c: Choice, report: MutableList<String>): Choice? {
        val hc = c.copy(rate = 96000); val r = open(hc)
        if (r == null) { report.add("96 kHz (ultrasound): not available, so 48 kHz, up to 24 kHz"); return null }
        val n = 96000; val buf = FloatArray(2 * n); var got = 0
        try {
            r.startRecording(); val t0 = System.currentTimeMillis()
            while (got < buf.size && System.currentTimeMillis() - t0 < 2500) { val k = r.read(buf, got, buf.size - got, AudioRecord.READ_BLOCKING); if (k <= 0) break; got += k }
            r.stop()
        } catch (e: Exception) { }
        r.release()
        val fr = got / 2
        if (fr < 16384) { report.add("96 kHz (ultrasound): no data, so 48 kHz"); return null }
        val a = FloatArray(fr) { buf[2 * it] }; val b = FloatArray(fr) { buf[2 * it + 1] }
        if (!SweepMath.isStereo(a.copyOfRange(fr / 10, fr), b.copyOfRange(fr / 10, fr))) { report.add("96 kHz (ultrasound): one channel only, so 48 kHz"); return null }
        val m = 8192; val re = DoubleArray(m) { a[fr - m + it].toDouble() * (0.5 - 0.5 * Math.cos(2 * Math.PI * it / (m - 1))) }; val im = DoubleArray(m)
        SweepMath.fft(re, im, false)
        fun band(f0: Double, f1: Double): Double { var e = 0.0; var k = 0; for (f in (f0 / 96000 * m).toInt()..(f1 / 96000 * m).toInt()) { e += re[f] * re[f] + im[f] * im[f]; k++ }; return e / max(1, k) }
        val ultra = 10 * log10(band(25000.0, 40000.0) + 1e-20) - 10 * log10(band(16000.0, 19000.0) + 1e-20)
        report.add("96 kHz (ultrasound): two channels ✓, room sound at 25-40 kHz is ${"%.0f".format(ultra)} dB vs 16-19 kHz " +
            if (ultra < -40) "(the mics or the system probably filter out ultrasound)" else "(ultrasound seems to pass)")
        ultrasoundNote = if (ultra < -40) "not possible with the built-in mics (sound above about 20 kHz is filtered out, ${"%.0f".format(ultra)} dB)" else "may be possible (sound above 22 kHz gets through)"
        return hc
    }

    /** Stream [choice]; windows of [win] frames go to the listener while [sweeping]. */
    fun start(choice: Choice) {
        stop(); pairVector = null; activeReport = emptyList()
        fs = choice.rate
        val win = 4096 * fs / 48000                      // about 85 ms at any rate
        val r = open(choice) ?: return
        running = true
        thread = Thread {
            val block = 1024; val buf = FloatArray(2 * block)
            val ringN = 2 * fs; val ring0 = FloatArray(ringN); val ring1 = FloatArray(ringN)
            var w = 0L                                   // frames written so far
            val ts = AudioTimestamp(); var tsFrame = -1L; var tsNanos = 0L
            val wb0 = DoubleArray(win); val wb1 = DoubleArray(win); var wn = 0; var wStart = 0L
            var floor = Double.NaN; var last = -fs.toLong(); val pending = ArrayList<Long>()
            var level = -120.0
            val sm = 4096; val sbuf = DoubleArray(sm); var sn = 0; var lastSpec = 0L
            val edges = DoubleArray(SPEC_BANDS + 1) { 100.0 * Math.pow((fs / 2.0) / 100.0, it.toDouble() / SPEC_BANDS) }
            r.startRecording()
            activeInfo(r).let { (lines, d) -> activeReport = lines; pairVector = d; pairAny = lastAny }
            while (running) {
                val k = r.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING); if (k <= 0) continue
                val n = k / 2
                if (r.getTimestamp(ts, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS) { tsFrame = ts.framePosition; tsNanos = ts.nanoTime }
                if (rawOn && rawFrames < rawMaxFrames) synchronized(rawBlocks) {
                    val sh = ShortArray(k) { (buf[it].coerceIn(-1f, 1f) * 32767f).toInt().toShort() }
                    // time of this block's first frame on the boot clock
                    val nanos = if (tsFrame >= 0) tsNanos + ((w - tsFrame) * 1e9 / fs).toLong() else android.os.SystemClock.elapsedRealtimeNanos() - (n * 1e9 / fs).toLong()
                    rawTimes.add(longArrayOf(rawFrames, nanos)); rawBlocks.add(sh); rawFrames += n
                }
                var e = 0.0
                for (i in 0 until n) {
                    val a = buf[2 * i]; val b = buf[2 * i + 1]; val idx = ((w + i) % ringN).toInt()
                    ring0[idx] = a; ring1[idx] = b; e += (a * a + b * b).toDouble()
                    if (sweeping || live) {
                        if (wn == 0) wStart = w + i
                        wb0[wn] = a.toDouble(); wb1[wn] = b.toDouble(); wn++
                        if (wn == win) {
                            val centre = wStart + win / 2
                            val nanos = if (tsFrame >= 0) tsNanos + ((centre - tsFrame) * 1e9 / fs).toLong()
                                        else android.os.SystemClock.elapsedRealtimeNanos() - ((w + n - centre) * 1e9 / fs).toLong()
                            listener?.onWindow(wb0.copyOf(), wb1.copyOf(), nanos); wn = 0
                        }
                    } else wn = 0
                }
                level = 0.8 * level + 0.2 * 10 * log10(e / (2 * n) + 1e-14); listener?.onLevel(level)
                // live spectrum for "pick the sound", about 8 times a second
                for (i in 0 until n) { if (sn < sm) sbuf[sn++] = (buf[2 * i] + buf[2 * i + 1]).toDouble() }
                if (sn == sm) {
                    val now = System.currentTimeMillis()
                    if (now - lastSpec > 120) {
                        lastSpec = now
                        val re = DoubleArray(sm) { sbuf[it] * (0.5 - 0.5 * Math.cos(2 * Math.PI * it / (sm - 1))) }; val im = DoubleArray(sm)
                        SweepMath.fft(re, im, false)
                        val out = FloatArray(SPEC_BANDS)
                        for (bnd in 0 until SPEC_BANDS) {
                            val k0 = max(1, (edges[bnd] / fs * sm).toInt()); val k1 = max(k0, (edges[bnd + 1] / fs * sm).toInt())
                            var en = 0.0; for (k in k0..min(k1, sm / 2 - 1)) en += re[k] * re[k] + im[k] * im[k]
                            out[bnd] = (10 * log10(en / (k1 - k0 + 1) + 1e-20)).toFloat()
                        }
                        listener?.onSpectrum(out, fs)
                    }
                    sn = 0
                }
                // onset detector on 5 ms frames of the high-passed sum, for finger snaps
                if (snapping || events) {
                    val fr = (0.005 * fs).roundToInt(); var s = w
                    while (s + fr <= w + n) {
                        var en = 0.0
                        for (i in s until s + fr) {
                            val q = (i % ringN).toInt(); val qm = ((i - 1 + ringN) % ringN).toInt()
                            val v = ring0[q] + ring1[q] - ring0[qm] - ring1[qm]; en += v * v
                        }
                        val db = 10 * log10(en / fr + 1e-14); if (floor.isNaN()) floor = db
                        if (db > floor + 12 && s - last > 0.3 * fs) { last = s; pending.add(s) }
                        floor += (if (db < floor + 3) 0.05 else 0.002) * (db - floor); s += fr
                    }
                }
                w += n
                val post = (0.03 * fs).toLong()
                val iter = pending.iterator()
                while (iter.hasNext()) {
                    val o = iter.next(); if (w < o + post) continue; iter.remove()
                    fun get(ring: FloatArray, a: Long, b: Long) = DoubleArray((b - a).toInt()) { ring[(((a + it) % ringN + ringN) % ringN).toInt()].toDouble() }
                    val a = o - (0.01 * fs).toLong(); val b = o + post
                    val na = a - (0.3 * fs).toLong(); val nb = a - (0.02 * fs).toLong()
                    val nanos = if (tsFrame >= 0) tsNanos + ((o - tsFrame) * 1e9 / fs).toLong()
                                else android.os.SystemClock.elapsedRealtimeNanos() - ((w - o) * 1e9 / fs).toLong()
                    if (na > 0) listener?.onSnap(get(ring0, a, b), get(ring1, a, b), get(ring0, na, nb), get(ring1, na, nb), nanos)
                }
            }
            try { r.stop() } catch (e: Exception) { }
            r.release()
        }.also { it.isDaemon = true; it.start() }
    }

    fun stop() { running = false; thread?.join(500); thread = null }
}
