package tech.upto.soundloc.sweep

import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 3D guide drawn in the camera view: the figure of eight to follow, a ghost phone showing how to move
 * and tilt it, the path the phone has really taken, and for the test bench the marked source and a
 * ring at the distance to stand.  The geometry is pure (unit-tested); [Lines] draws it with OpenGL.
 */
object GuideGeometry {
    /** The sweep's frame: start position of the phone, and right / up / forward unit vectors (world, y up). */
    class Frame(val c: DoubleArray, val right: DoubleArray, val up: DoubleArray, val fwd: DoubleArray)

    fun frame(cam: DoubleArray, camZ: DoubleArray): Frame {
        // the camera looks along -Z; keep the horizontal part as "forward"
        var f = doubleArrayOf(-camZ[0], 0.0, -camZ[2]); val n = SweepMath.norm(f)
        f = if (n < 1e-6) doubleArrayOf(0.0, 0.0, -1.0) else SweepMath.scl(f, 1 / n)
        val up = doubleArrayOf(0.0, 1.0, 0.0)
        val right = doubleArrayOf(f[1] * up[2] - f[2] * up[1], f[2] * up[0] - f[0] * up[2], f[0] * up[1] - f[1] * up[0])
        return Frame(cam.copyOf(), right, up, f)
    }

    private fun at(F: Frame, x: Double, y: Double, z: Double = 0.0) =
        doubleArrayOf(F.c[0] + F.right[0] * x + F.up[0] * y + F.fwd[0] * z, F.c[1] + F.right[1] * x + F.up[1] * y + F.fwd[1] * z,
            F.c[2] + F.right[2] * x + F.up[2] * y + F.fwd[2] * z)

    /** The figure of eight the phone should trace: [w] wide, [h] tall, as in soundloc.sweep.sweep_path. */
    fun figureEight(F: Frame, w: Double = 1.0, h: Double = 0.5, n: Int = 160): FloatArray {
        val out = FloatArray(3 * (n + 1))
        for (i in 0..n) { val u = 2 * PI * i / n; val p = at(F, w / 2 * sin(u), h / 2 * sin(2 * u)); for (k in 0..2) out[3 * i + k] = p[k].toFloat() }
        return out
    }

    /** Where the ghost phone is at time [t] (s) on an [period]-second loop, and its outline (4 corners). */
    fun ghost(F: Frame, t: Double, period: Double = 12.0, w: Double = 1.0, h: Double = 0.5): Pair<DoubleArray, List<DoubleArray>> {
        val u = 2 * PI * ((t / period) % 1.0)
        val x0 = w / 2 * sin(u); val y0 = h / 2 * sin(2 * u)
        val roll = Math.toRadians(60.0) * sin(u / 2) * sin(u / 2); val pitch = Math.toRadians(25.0) * sin(3 * u)
        // phone axes in the sweep frame: x across, y along the phone; roll about forward, then pitch about x
        val xr = doubleArrayOf(cos(roll), -sin(roll), 0.0); val yr = doubleArrayOf(sin(roll), cos(roll), 0.0)
        val yp = doubleArrayOf(yr[0], yr[1] * cos(pitch), yr[1] * sin(pitch))
        val corners = listOf(-1 to -1, 1 to -1, 1 to 1, -1 to 1).map { (sx, sy) ->
            at(F, x0 + 0.037 * sx * xr[0] + 0.078 * sy * yp[0], y0 + 0.037 * sx * xr[1] + 0.078 * sy * yp[1], 0.037 * sx * xr[2] + 0.078 * sy * yp[2]) }
        return Pair(at(F, x0, y0), corners)
    }

    /** A horizontal circle of radius [r] around [c], as alternate segments (dashed, GL_LINES). */
    fun ring(c: DoubleArray, r: Double, n: Int = 72): FloatArray {
        val out = FloatArray(6 * (n / 2)); var k = 0
        for (i in 0 until n step 2) for (j in listOf(i, i + 1)) {
            val a = 2 * PI * j / n
            out[k++] = (c[0] + r * cos(a)).toFloat(); out[k++] = c[1].toFloat(); out[k++] = (c[2] + r * sin(a)).toFloat()
        }
        return out
    }

    /** Three short lines through [p] (GL_LINES), [s] metres long. */
    fun cross(p: DoubleArray, s: Double = 0.12): FloatArray {
        val h = (s / 2).toFloat(); val x = p[0].toFloat(); val y = p[1].toFloat(); val z = p[2].toFloat()
        return floatArrayOf(x - h, y, z, x + h, y, z, x, y - h, z, x, y + h, z, x, y, z - h, x, y, z + h)
    }

    /** Where the phone is in the sweep frame (x right, y up, metres from the start) and its tilt:
     *  roll = how far the long axis leans right of vertical, pitch = how far its top tips forward (degrees). */
    fun planar(F: Frame, p: DoubleArray, axis: DoubleArray): DoubleArray {
        val d = SweepMath.sub(p, F.c)
        fun dot(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
        val roll = Math.toDegrees(Math.atan2(dot(axis, F.right), dot(axis, F.up)))
        val pitch = Math.toDegrees(Math.asin(dot(axis, F.fwd).coerceIn(-1.0, 1.0)))
        return doubleArrayOf(dot(d, F.right), dot(d, F.up), roll, pitch)
    }

    fun flat(pts: List<DoubleArray>) = FloatArray(3 * pts.size) { pts[it / 3][it % 3].toFloat() }
}

/** Coloured 3D lines over the camera image. */
class Lines {
    private var prog = 0
    fun create() {
        val vs = "uniform mat4 u_VP; attribute vec3 a_Pos; void main(){ gl_Position = u_VP * vec4(a_Pos, 1.0); }"
        val fs = "precision mediump float; uniform vec4 u_Color; void main(){ gl_FragColor = u_Color; }"
        fun sh(t: Int, s: String) = GLES20.glCreateShader(t).also { GLES20.glShaderSource(it, s); GLES20.glCompileShader(it) }
        prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, sh(GLES20.GL_VERTEX_SHADER, vs)); GLES20.glAttachShader(prog, sh(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(prog)
    }

    /** [mode]: GLES20.GL_LINE_STRIP, GL_LINE_LOOP or GL_LINES; [rgba] 0..1. */
    fun draw(vp: FloatArray, pts: FloatArray, mode: Int, rgba: FloatArray, width: Float = 6f) {
        if (prog == 0 || pts.size < 6) return
        val b = ByteBuffer.allocateDirect(pts.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(pts); position(0) }
        GLES20.glUseProgram(prog)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST); GLES20.glEnable(GLES20.GL_BLEND); GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "u_VP"), 1, false, vp, 0)
        GLES20.glUniform4fv(GLES20.glGetUniformLocation(prog, "u_Color"), 1, rgba, 0)
        val a = GLES20.glGetAttribLocation(prog, "a_Pos")
        GLES20.glVertexAttribPointer(a, 3, GLES20.GL_FLOAT, false, 0, b); GLES20.glEnableVertexAttribArray(a)
        GLES20.glLineWidth(width)
        GLES20.glDrawArrays(mode, 0, pts.size / 3)
        GLES20.glDisableVertexAttribArray(a); GLES20.glDisable(GLES20.GL_BLEND)
    }
}
