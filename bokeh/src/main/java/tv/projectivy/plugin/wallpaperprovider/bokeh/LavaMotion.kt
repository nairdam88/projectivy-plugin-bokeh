package tv.projectivy.plugin.wallpaperprovider.bokeh

import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

/**
 * Blobs of wax that rise, linger, and sink again. They are drawn as one liquid (see BokehScene), so
 * they merge and pinch off by themselves. Every cycle count is a whole number, so the loop is exact.
 * Sprites use [Sprite.softness] 0 for the front layer and 1 for the blurred layer behind it.
 */
class LavaMotion(config: BokehConfig, aspect: Float) : Motion {
    private class Blob(
        val home: Float, val middle: Float, val travel: Float, val radius: Float, val mix: Float, val back: Boolean,
        val cycles: Int, val phase: Float, val sway: Float, val swayCycles: Int, val swayPhase: Float
    )

    private val sprite = Sprite().apply { shape = Motion.BLOB; alpha = 1f }
    private val blobs: List<Blob>

    init {
        val random = Random(23 + config.seed * 31)
        fun range(from: Float, to: Float) = from + random.nextFloat() * (to - from)
        val front = intArrayOf(7, 11, 16)[config.amount]
        val behind = intArrayOf(3, 4, 6)[config.amount]
        fun layer(count: Int, back: Boolean): List<Blob> {
            // Spread evenly over the size range and the width, in random order: always a real mix of sizes
            val sizes = List(count) { (it + random.nextFloat()) / count }.shuffled(random)
            val homes = List(count) { (it + random.nextFloat()) / count }.shuffled(random)
            return List(count) { i ->
                val radius = if (back) 0.12f + 0.12f * sizes[i] else 0.03f + 0.135f * sizes[i].pow(1.7f)
                val quick = !back && sizes[i] < 0.5f    // small drops move faster
                Blob(
                    home = homes[i] * aspect, middle = range(0.42f, 0.58f), travel = range(0.36f, 0.62f),
                    radius = radius * Motion.scaleFor(config), mix = random.nextFloat(), back = back,
                    cycles = when (config.speed) { 0 -> 1; 1 -> if (quick) 2 else 1; else -> if (quick) 3 else 2 },
                    phase = random.nextFloat(), sway = range(0.03f, 0.12f),
                    swayCycles = 1 + random.nextInt(2), swayPhase = random.nextFloat()
                )
            }
        }
        blobs = layer(behind, true) + layer(front, false)
    }

    override fun forEach(position: Float, draw: (Sprite) -> Unit) {
        for (b in blobs) {
            val angle = Motion.TURN * (b.cycles * position + b.phase)
            val eased = angle + 0.2f * sin(2 * angle)       // quick through the middle, slow at the ends
            val pace = cos(eased) * (1 + 0.4f * cos(2 * angle)) / 1.4f
            val swayAngle = Motion.TURN * (b.swayCycles * position + b.swayPhase)
            sprite.x = b.home + b.sway * sin(swayAngle)
            sprite.y = b.middle + b.travel * sin(eased)
            sprite.radius = b.radius * (1 + 0.07f * sin(swayAngle + 2 * angle))
            sprite.stretch = 1 + 0.3f * pace * pace         // drawn out while moving
            sprite.mix = b.mix
            sprite.softness = if (b.back) 1f else 0f
            draw(sprite)
        }
    }

    companion object { const val MAX_BLOBS = 24 }
}
