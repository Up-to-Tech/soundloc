package tech.upto.soundloc.sweep

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.sqrt

class GuideTest {
    private val V = SweepMath

    @Test fun figureEightIsAcrossTheViewAndOneMetreWide() {
        // camera at 1.3 m height looking down a little towards -z (ARCore: it looks along -Z)
        val F = GuideGeometry.frame(doubleArrayOf(0.2, 1.3, 0.5), doubleArrayOf(0.0, 0.3, 0.95))
        assertEquals(0.0, F.fwd[1], 1e-9)                                    // forward stays level
        assertEquals(-1.0, F.fwd[2], 1e-9); assertEquals(1.0, F.right[0], 1e-9)
        val p = GuideGeometry.figureEight(F)
        val xs = (0 until p.size / 3).map { p[3 * it].toDouble() }; val ys = (0 until p.size / 3).map { p[3 * it + 1].toDouble() }
        assertEquals(1.0, xs.max() - xs.min(), 0.01); assertEquals(0.5, ys.max() - ys.min(), 0.01)
        assertEquals(0.2, p[0].toDouble(), 1e-6); assertEquals(1.3, p[1].toDouble(), 1e-6)   // starts at the phone
        for (i in 0 until p.size / 3) assertEquals(0.5, p[3 * i + 2].toDouble(), 1e-6)        // in the plane facing the user
    }

    @Test fun ghostPhoneKeepsItsSizeWhileTilting() {
        val F = GuideGeometry.frame(doubleArrayOf(0.0, 1.3, 0.0), doubleArrayOf(0.0, 0.0, 1.0))
        for (t in listOf(0.0, 1.7, 3.3, 5.9)) {
            val (_, c) = GuideGeometry.ghost(F, t)
            assertEquals(0.074, V.norm(V.sub(c[1], c[0])), 1e-6)            // width
            assertEquals(0.156, V.norm(V.sub(c[2], c[1])), 1e-6)            // height
        }
    }

    @Test fun ringHasTheStandingDistance() {
        val r = GuideGeometry.ring(doubleArrayOf(1.0, 0.8, -2.0), 1.5)
        for (i in 0 until r.size / 3) {
            val dx = r[3 * i] - 1.0; val dz = r[3 * i + 2] + 2.0
            assertEquals(1.5, sqrt(dx * dx + dz * dz), 1e-5); assertEquals(0.8, r[3 * i + 1].toDouble(), 1e-6)
        }
    }
}
