package tech.upto.soundloc.sweep

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Raw test data, so a run can be replayed off the phone (soundloc/replay.py).  Format 1, a zip of:
 *  - audio.wav        stereo 16-bit PCM, channels as recorded
 *  - audio_times.csv  frame,nanos  boot-clock time of the first frame of each audio block
 *  - poses.csv        t_nanos, mid (mics' midpoint), axis (channel-0 -> channel-1 mic), cam position,
 *                     sensor quaternion (qx,qy,qz,qw); ARCore world frame, metres
 *  - meta.json        app version, phone, mic source, spacing, offset, geometry, test case, truth, result
 */
object ExportWriter {
    class PoseRow(val t: Long, val mid: DoubleArray, val axis: DoubleArray, val cam: DoubleArray, val q: FloatArray)

    fun wav(samples: ShortArray, fs: Int, channels: Int = 2): ByteArray {
        val data = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (v in samples) data.putShort(v)
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()); h.putInt(36 + samples.size * 2); h.put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(channels.toShort()); h.putInt(fs)
        h.putInt(fs * channels * 2); h.putShort((channels * 2).toShort()); h.putShort(16)
        h.put("data".toByteArray()); h.putInt(samples.size * 2)
        return h.array() + data.array()
    }

    fun write(file: File, samples: ShortArray, fs: Int, times: List<LongArray>, poses: List<PoseRow>, metaJson: String): File {
        file.parentFile?.mkdirs()
        ZipOutputStream(FileOutputStream(file)).use { z ->
            fun entry(name: String, bytes: ByteArray) { z.putNextEntry(ZipEntry(name)); z.write(bytes); z.closeEntry() }
            entry("audio.wav", wav(samples, fs))
            entry("audio_times.csv", ("frame,nanos\n" + times.joinToString("\n") { "${it[0]},${it[1]}" } + "\n").toByteArray())
            val sb = StringBuilder("t_nanos,mid_x,mid_y,mid_z,axis_x,axis_y,axis_z,cam_x,cam_y,cam_z,qx,qy,qz,qw\n")
            for (p in poses) sb.append(p.t).append(',').append((p.mid.toList() + p.axis.toList() + p.cam.toList()).joinToString(",") { "%.6f".format(java.util.Locale.ROOT, it) })
                .append(',').append(p.q.joinToString(",") { "%.6f".format(java.util.Locale.ROOT, it) }).append('\n')
            entry("poses.csv", sb.toString().toByteArray())
            entry("meta.json", metaJson.toByteArray())
        }
        return file
    }

    /** A tiny JSON writer for flat maps of numbers, strings, booleans, number lists and nested maps. */
    fun json(m: Map<String, Any?>): String {
        fun v(x: Any?): String = when (x) {
            null -> "null"
            is String -> "\"" + x.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
            is Boolean -> x.toString()
            is Double -> if (x.isFinite()) "%.6g".format(java.util.Locale.ROOT, x) else "null"
            is Float -> v(x.toDouble())
            is Number -> x.toString()
            is DoubleArray -> x.joinToString(",", "[", "]") { v(it) }
            is List<*> -> x.joinToString(",", "[", "]") { v(it) }
            is Map<*, *> -> x.entries.joinToString(",", "{", "}") { "\"${it.key}\":" + v(it.value) }
            else -> v(x.toString())
        }
        return v(m)
    }
}
