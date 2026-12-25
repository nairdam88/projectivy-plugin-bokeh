package tv.projectivy.plugin.wallpaperprovider.bokeh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.hypot

class MotionTest {
    private val aspect = 16f / 9f
    private val configs = buildList {
        for (motion in 0..2) for (amount in 0..2) for (size in 0..2) for (speed in 0..2)
            add(BokehConfig(amount = amount, size = size, speed = speed, motion = motion, shape = BokehConfig.MIXED))
    }

    private fun values(motion: Motion, position: Float) = buildList {
        motion.forEach(position) { s ->
            if (s.alpha > 1e-4f) add(floatArrayOf(s.x, s.y, s.radius, s.alpha, s.stretch, s.rotation))
        }
    }

    @Test fun startAndEndMatch() = configs.forEach { c ->
        val m = Motion.create(c, aspect)
        val start = values(m, 0f)
        val end = values(m, 1f)
        assertEquals("$c", start.size, end.size)
        start.zip(end).forEach { (a, b) -> for (k in 0..4) assertEquals("$c value $k", a[k], b[k], 2e-3f) }
    }

    @Test fun sameConfigGivesSameMotion() = configs.forEach { c ->
        val a = values(Motion.create(c, aspect), 0.4f)
        val b = values(Motion.create(c, aspect), 0.4f)
        assertTrue(a.indices.all { a[it].contentEquals(b[it]) })
    }

    @Test fun shuffleChangesTheArrangement() = (0..2).forEach { motion ->
        val a = values(Motion.create(BokehConfig(motion = motion, seed = 1), aspect), 0.4f)
        val b = values(Motion.create(BokehConfig(motion = motion, seed = 2), aspect), 0.4f)
        assertTrue(a.zip(b).any { (p, q) -> hypot(p[0] - q[0], p[1] - q[1]) > 0.1f })
    }

    @Test fun lavaHasMixedSizesAndFitsTheShader() = configs.filter { it.motion == BokehConfig.LAVA }.forEach { c ->
        for (seed in 0..20) {
            val sizes = mutableListOf<Float>()
            var count = 0
            LavaMotion(c.copy(seed = seed), aspect).forEach(0.3f) { s -> count++; if (s.softness == 0f) sizes += s.radius }
            assertTrue("$c: $count blobs", count <= LavaMotion.MAX_BLOBS)
            assertTrue("$c: sizes $sizes", sizes.max() > 2.5f * sizes.min())
        }
    }

    @Test fun collisionsStayPlausible() = configs.filter { it.motion == BokehConfig.COLLIDE }.forEach { c ->
        val m = CollideMotion(c, aspect)
        assertTrue("$c: only ${m.impacts} impacts", m.impacts >= 5)
        var deepest = 0f
        var previous: List<FloatArray>? = null
        for (f in CollideMotion.FADE + 1 until Motion.FRAMES) {
            val now = values(m, f.toFloat() / Motion.FRAMES)
            for (s in now) {
                assertTrue("$c", s.all { it.isFinite() })
                assertTrue("$c left the screen", s[0] > -s[2] && s[0] < aspect + s[2] && s[1] > -s[2] && s[1] < 1 + s[2])
            }
            previous?.zip(now)?.forEach { (p, n) -> assertTrue("$c jumped", hypot(p[0] - n[0], p[1] - n[1]) < 0.02f) }
            for (i in now.indices) for (j in i + 1 until now.size) {
                val reach = (now[i][2] + now[j][2]) * CollideMotion.CONTACT
                deepest = maxOf(deepest, 1 - hypot(now[i][0] - now[j][0], now[i][1] - now[j][1]) / reach)
            }
            previous = now
        }
        println("${c.key} impacts=${m.impacts} deepest overlap=${"%.2f".format(deepest)}")
        assertTrue("$c overlap $deepest", deepest < 0.35f)
    }

    /** With BOKEH_DUMP=folder, writes every motion and shape for tools/render_loop.py; BOKEH_SPEED = 0..2. */
    @Test fun dump() {
        val folder = File(System.getenv("BOKEH_DUMP") ?: return)
        val speed = System.getenv("BOKEH_SPEED")?.toInt() ?: 1
        for (motion in 0..2) for (shape in 0..3) {
            if (motion == BokehConfig.LAVA && shape > 0) continue
            val m = Motion.create(BokehConfig(motion = motion, shape = shape, speed = speed), aspect)
            File(folder, "motion$motion-shape$shape.txt").printWriter().use { out ->
                for (f in 0 until Motion.FRAMES) m.forEach(f.toFloat() / Motion.FRAMES) { s ->
                    out.println("$f ${s.x} ${s.y} ${s.radius} ${s.softness} ${s.alpha} ${s.mix} ${s.shape} ${s.rotation} ${s.axis} ${s.stretch}")
                }
            }
        }
    }
}
