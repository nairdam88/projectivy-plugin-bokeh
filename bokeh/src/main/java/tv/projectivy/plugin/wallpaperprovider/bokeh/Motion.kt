package tv.projectivy.plugin.wallpaperprovider.bokeh

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/** One shape to draw. Lengths are in screen heights; angles in radians. Reused between calls. */
class Sprite {
    var x = 0f; var y = 0f; var radius = 0f; var softness = 0f; var alpha = 0f; var mix = 0f
    var shape = 0; var rotation = 0f
    /** Stretched by [stretch] along [axis] and squeezed by the same factor across it. */
    var axis = 0f; var stretch = 1f
}

/** Where everything is at a loop position in 0..1. Deterministic, and position 1 equals position 0. */
interface Motion {
    fun forEach(position: Float, draw: (Sprite) -> Unit)

    companion object {
        const val FPS = 30
        const val SECONDS = 24
        const val FRAMES = FPS * SECONDS
        const val CIRCLE = 0
        const val HEXAGON = 1
        const val RING = 2
        const val BLOB = 3

        fun create(config: BokehConfig, aspect: Float): Motion =
            when (config.motion) {
                BokehConfig.COLLIDE -> CollideMotion(config, aspect)
                BokehConfig.FLOAT -> FloatMotion(config, aspect)
                else -> LavaMotion(config, aspect)
            }

        internal fun shapeFor(config: BokehConfig, index: Int) = if (config.shape == BokehConfig.MIXED) index % 3 else config.shape
        internal fun scaleFor(config: BokehConfig) = floatArrayOf(0.65f, 1f, 1.45f)[config.size]
        internal const val TURN = 2 * PI.toFloat()
    }
}

/** Independent bubbles that fade in, drift upwards and fade out. */
class FloatMotion(config: BokehConfig, aspect: Float) : Motion {
    private class Bubble(
        val x: Float, val y: Float, val radius: Float, val softness: Float, val alpha: Float, val mix: Float,
        val offset: Float, val driftX: Float, val driftY: Float, val sway: Float, val phase: Float, val shape: Int
    )

    private val sprite = Sprite()
    private val bubbles: List<Bubble>

    init {
        val random = Random(7 + config.seed * 31)
        fun range(from: Float, to: Float) = from + random.nextFloat() * (to - from)
        val count = intArrayOf(16, 30, 48)[config.amount]
        val travel = floatArrayOf(0.12f, 0.24f, 0.45f)[config.speed]
        bubbles = List(count) { i ->
            val depth = random.nextFloat()          // 0 = far and small, 1 = near and large
            Bubble(
                x = (i + random.nextFloat()) / count * aspect, y = range(-0.05f, 1.05f),
                radius = (0.025f + 0.12f * depth.pow(1.8f)) * Motion.scaleFor(config),
                softness = range(0.12f, 0.55f), alpha = range(0.10f, 0.30f) * (1.15f - 0.55f * depth),
                mix = random.nextFloat(), offset = (i * 0.618034f) % 1f,
                driftX = range(-0.35f, 0.35f) * travel, driftY = range(0.6f, 1.2f) * travel * (0.6f + 0.6f * depth),
                sway = range(0.005f, 0.02f), phase = random.nextFloat(), shape = Motion.shapeFor(config, i)
            )
        }
    }

    override fun forEach(position: Float, draw: (Sprite) -> Unit) {
        for (b in bubbles) {
            val life = (position + b.offset) % 1f
            val fade = sin(PI.toFloat() * life)     // invisible when it jumps back to its start
            sprite.x = b.x + b.driftX * (life - 0.5f) + b.sway * sin(Motion.TURN * (position + b.phase))
            sprite.y = b.y + b.driftY * (life - 0.5f)
            sprite.radius = b.radius; sprite.softness = b.softness; sprite.mix = b.mix
            sprite.alpha = b.alpha * fade * fade
            sprite.shape = b.shape
            sprite.rotation = Motion.TURN * (b.phase + life / 6f)
            draw(sprite)
        }
    }
}

/**
 * Bubbles that bounce off each other, squash on impact and light up briefly.
 * The run is simulated once, [FADE] frames longer than the loop; the extra tail is cross-faded
 * over the beginning, which hides the jump back.
 */
class CollideMotion(config: BokehConfig, private val aspect: Float) : Motion {
    private class Body(
        var x: Float, var y: Float, var vx: Float, var vy: Float, val radius: Float, val speed: Float,
        val softness: Float, val alpha: Float, val mix: Float, val shape: Int, var angle: Float, var spin: Float
    ) {
        val mass = radius * radius
        // Squash as a direction-free tensor (size, twice the angle), so a hit from a new side never makes it jump
        var qx = 0f; var qy = 0f; var qvx = 0f; var qvy = 0f
        var heat = 0f; var glow = 0f
    }

    private val sprite = Sprite()
    private val bodies: List<Body>
    private val track: Array<FloatArray>
    var impacts = 0
        private set

    init {
        val random = Random(11 + config.seed * 31)
        fun range(from: Float, to: Float) = from + random.nextFloat() * (to - from)
        val count = intArrayOf(14, 24, 36)[config.amount]
        val pace = floatArrayOf(0.04f, 0.075f, 0.13f)[config.speed]
        val depths = List(count) { i -> (i + random.nextFloat()) / count }.shuffled(random)
        val raw = depths.map { (0.028f + 0.11f * it.pow(1.7f)) * Motion.scaleFor(config) }
        // Always leave enough room to move
        val cover = raw.fold(0f) { sum, r -> sum + PI.toFloat() * r * r } / aspect
        val fit = min(1f, sqrt(MAX_COVER / cover))
        bodies = List(count) { i ->
            val direction = range(0f, Motion.TURN)
            val speed = pace * (1.35f - 0.7f * depths[i])
            Body(
                range(0f, aspect), range(0f, 1f), speed * sin(direction), speed * sin(direction + PI.toFloat() / 2),
                raw[i] * fit, speed, range(0.12f, 0.45f), range(0.14f, 0.30f) * (1.15f - 0.5f * depths[i]),
                random.nextFloat(), Motion.shapeFor(config, i), range(0f, Motion.TURN), range(-0.15f, 0.15f)
            )
        }
        repeat(SETTLE_SECONDS * STEPS_PER_SECOND) { step() }    // spread out the random start
        impacts = 0
        track = Array(Motion.FRAMES + FADE + 1) {
            val state = FloatArray(count * STRIDE)
            bodies.forEachIndexed { i, b ->
                val o = i * STRIDE
                state[o] = b.x; state[o + 1] = b.y; state[o + 2] = b.qx; state[o + 3] = b.qy
                state[o + 4] = b.glow; state[o + 5] = b.angle
            }
            repeat(STEPS_PER_SECOND / Motion.FPS) { step() }
            state
        }
    }

    private fun step() {
        for (b in bodies) {
            // Ease back to the bubble's own pace, so the scene neither dies down nor speeds up
            val v = hypot(b.vx, b.vy).coerceAtLeast(1e-5f)
            val ease = 1 + (b.speed / v - 1) * min(1f, 0.8f * DT)
            b.vx *= ease; b.vy *= ease
            b.x += b.vx * DT; b.y += b.vy * DT; b.angle += b.spin * DT
            // Turn around about when the centre leaves the picture
            val out = 0.4f * b.radius
            if (b.x < -out && b.vx < 0 || b.x > aspect + out && b.vx > 0) b.vx = -b.vx
            if (b.y < -out && b.vy < 0 || b.y > 1 + out && b.vy > 0) b.vy = -b.vy
            b.qvx += (-STIFFNESS * b.qx - DAMPING * b.qvx) * DT
            b.qvy += (-STIFFNESS * b.qy - DAMPING * b.qvy) * DT
            b.qx += b.qvx * DT; b.qy += b.qvy * DT
            b.heat *= exp(-1.8f * DT)
            b.glow += (b.heat - b.glow) * 10f * DT
        }
        for (i in bodies.indices) for (j in i + 1 until bodies.size) collide(bodies[i], bodies[j])
    }

    private fun collide(a: Body, b: Body) {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val reach = (a.radius + b.radius) * CONTACT
        val squared = dx * dx + dy * dy
        if (squared >= reach * reach || squared < 1e-10f) return
        val distance = sqrt(squared)
        val nx = dx / distance
        val ny = dy / distance
        val shareA = b.mass / (a.mass + b.mass)
        val shareB = 1 - shareA
        // Push apart gently instead of snapping
        val push = (reach - distance) * min(1f, 6f * DT)
        a.x -= nx * push * shareA; a.y -= ny * push * shareA
        b.x += nx * push * shareB; b.y += ny * push * shareB
        val closing = (a.vx - b.vx) * nx + (a.vy - b.vy) * ny
        if (closing <= 0) return
        impacts++
        a.vx -= 2 * closing * shareA * nx; a.vy -= 2 * closing * shareA * ny
        b.vx += 2 * closing * shareB * nx; b.vy += 2 * closing * shareB * ny
        val slide = (a.vx - b.vx) * -ny + (a.vy - b.vy) * nx
        hit(a, closing, shareA, nx, ny, slide)
        hit(b, closing, shareB, nx, ny, slide)
    }

    private fun hit(b: Body, closing: Float, share: Float, nx: Float, ny: Float, slide: Float) {
        val strength = closing * (0.5f + share)
        val kick = min(1.5f, strength * 14f)
        b.qvx -= kick * (nx * nx - ny * ny)
        b.qvy -= kick * 2 * nx * ny
        b.heat = min(1f, b.heat + strength * 7f)
        b.spin = (b.spin * 0.7f + slide * 1.5f).coerceIn(-0.5f, 0.5f)
    }

    override fun forEach(position: Float, draw: (Sprite) -> Unit) {
        val time = position.coerceIn(0f, 1f) * Motion.FRAMES
        if (time < FADE) {
            val t = time / FADE
            val weight = t * t * (3 - 2 * t)
            state(time, weight, draw)
            state(time + Motion.FRAMES, 1 - weight, draw)
        } else state(time, 1f, draw)
    }

    private fun state(time: Float, weight: Float, draw: (Sprite) -> Unit) {
        if (weight <= 0f) return
        val index = time.toInt().coerceAtMost(track.size - 2)
        val f = time - index
        val from = track[index]
        val to = track[index + 1]
        bodies.forEachIndexed { i, b ->
            fun at(k: Int) = from[i * STRIDE + k].let { it + (to[i * STRIDE + k] - it) * f }
            val qx = at(2)
            val qy = at(3)
            sprite.x = at(0); sprite.y = at(1)
            sprite.radius = b.radius; sprite.softness = b.softness; sprite.mix = b.mix; sprite.shape = b.shape
            sprite.alpha = b.alpha * (1 + 1.1f * at(4)) * weight
            sprite.rotation = at(5)
            sprite.axis = 0.5f * atan2(qy, qx)
            sprite.stretch = 1 + min(MAX_STRETCH, hypot(qx, qy))
            draw(sprite)
        }
    }

    companion object {
        const val FADE = 75
        const val MAX_STRETCH = 0.25f
        const val CONTACT = 0.93f           // edges are soft, so let them touch visibly
        private const val STRIDE = 6
        private const val MAX_COVER = 0.30f
        private const val SETTLE_SECONDS = 8
        private const val STEPS_PER_SECOND = 120
        private const val DT = 1f / STEPS_PER_SECOND
        private const val STIFFNESS = 70f   // about 1.3 wobbles per second
        private const val DAMPING = 4f
    }
}
