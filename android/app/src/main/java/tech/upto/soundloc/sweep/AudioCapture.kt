package tech.upto.soundloc.sweep

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.os.Build
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Stereo capture from the phone's own mics.  Web pages only get one channel on some phones;
 * an app can ask for the camcorder or unprocessed source, which on most phones records the
 * bottom and top mics as two channels.  [check] finds the first source and device that give
 * two separate channels; [start] then streams it, with every sample timed on the boot clock
 * (the clock ARCore camera frames use on most phones).
 */
class AudioCapture(private val ctx: Context) {
    val fs = 48000
    data class Choice(val source: Int, val sourceName: String, val device: AudioDeviceInfo?, val deviceName: String)

    interface Listener {
        fun onWindow(x0: DoubleArray, x1: DoubleArray, centreNanos: Long)
        fun onSnap(a: DoubleArray, b: DoubleArray, na: DoubleArray, nb: DoubleArray)
        fun onLevel(db: Double)
    }

    @Volatile var sweeping = false
    @Volatile var snapping = false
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
                "mic ${m.id} '${m.description}' at x ${"%.3f".format(p.x)} y ${"%.3f".format(p.y)} z ${"%.3f".format(p.z)} m"
            }
        } catch (e: Exception) { listOf("microphone list unavailable: ${e.message}") }
    }

    @SuppressLint("MissingPermission")
    private fun open(choice: Choice): AudioRecord? {
        val min = AudioRecord.getMinBufferSize(fs, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
        if (min <= 0) return null
        return try {
            val r = AudioRecord.Builder().setAudioSource(choice.source)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(fs).setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build())
                .setBufferSizeInBytes(max(min, fs * 2 * 4 / 4)).build()
            if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); return null }
            if (choice.device != null) r.preferredDevice = choice.device
            r
        } catch (e: Exception) { null }
    }

    /** Try every source x built-in mic; returns (first stereo choice or null, report lines). */
    fun check(progress: (String) -> Unit): Pair<Choice?, List<String>> {
        val report = ArrayList<String>()
        report.add("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
        report.addAll(micInfo())
        val devices = listOf<AudioDeviceInfo?>(null) + builtInMics()
        for ((src, name) in sources()) for (d in devices) {
            val dn = if (d == null) "default device" else "built-in mic '${d.address}'"
            val choice = Choice(src, name, d, dn)
            val r = open(choice)
            if (r == null) { report.add("$name, $dn: cannot open in stereo"); progress(report.last()); continue }
            val n = fs; val buf = FloatArray(2 * n); var got = 0
            try {
                r.startRecording()
                val t0 = System.currentTimeMillis()
                while (got < buf.size && System.currentTimeMillis() - t0 < 2500) {
                    val k = r.read(buf, got, buf.size - got, AudioRecord.READ_BLOCKING); if (k <= 0) break; got += k
                }
                r.stop()
            } catch (e: Exception) { }
            r.release()
            val frames = got / 2
            val a = FloatArray(frames) { buf[2 * it] }; val b = FloatArray(frames) { buf[2 * it + 1] }
            val ok = frames > fs / 2 && SweepMath.isStereo(a.copyOfRange(fs / 10, frames), b.copyOfRange(fs / 10, frames))
            var e0 = 0.0; var e1 = 0.0; for (i in 0 until frames) { e0 += a[i] * a[i]; e1 += b[i] * b[i] }
            val gap = if (e0 > 0 && e1 > 0) "%.1f dB".format(10 * log10(e0 / e1)) else "-"
            report.add("$name, $dn: ${if (ok) "two separate channels ✓" else "one channel"} (level gap $gap)")
            progress(report.last())
            if (ok) return Pair(choice, report)
        }
        return Pair(null, report)
    }

    /** Stream [choice]; windows of [win] frames go to the listener while [sweeping]. */
    fun start(choice: Choice, win: Int = 4096) {
        stop()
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
            r.startRecording()
            while (running) {
                val k = r.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING); if (k <= 0) continue
                val n = k / 2
                if (r.getTimestamp(ts, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS) { tsFrame = ts.framePosition; tsNanos = ts.nanoTime }
                var e = 0.0
                for (i in 0 until n) {
                    val a = buf[2 * i]; val b = buf[2 * i + 1]; val idx = ((w + i) % ringN).toInt()
                    ring0[idx] = a; ring1[idx] = b; e += (a * a + b * b).toDouble()
                    if (sweeping) {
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
                // onset detector on 5 ms frames of the high-passed sum, for finger snaps
                if (snapping) {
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
                    if (na > 0) listener?.onSnap(get(ring0, a, b), get(ring1, a, b), get(ring0, na, nb), get(ring1, na, nb))
                }
            }
            try { r.stop() } catch (e: Exception) { }
            r.release()
        }.also { it.isDaemon = true; it.start() }
    }

    fun stop() { running = false; thread?.join(500); thread = null }
}
