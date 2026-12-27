package tv.projectivy.plugin.wallpaperprovider.bokeh

import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** What a [BokehConfig] means in numbers. Shared by [BokehScene] and [SoftwareScene], so both draw the same picture. */
internal class Look(private val config: BokehConfig, private val hasPhoto: Boolean) {
    val background = rgb(config.background)
    val color1 = rgb(config.color1)
    val color2 = rgb(config.color2)
    val light = floatArrayOf(0.6f, 1f, 1.5f)[config.brightness]
    val black = !hasPhoto && config.pureBlack

    // Without the glow behind them the shapes need some more light of their own
    val strength = (100 - config.transparency) / 50f * when {
        !black -> 1f
        config.motion == BokehConfig.LAVA -> 2.2f
        config.motion == BokehConfig.COLLIDE -> 2.4f
        else -> 3.6f // these also fade in and out
    }
    val lavaLight = strength * if (!hasPhoto) light else light * 0.8f

    /** How much a shape hides the photo behind it. */
    val cover = if (!hasPhoto) 0f else 0.35f + 0.5f * (strength - 1).coerceAtLeast(0f)

    /** Large, very soft light areas: the blurred background. [draw] gets x, y, radius, color and alpha. */
    inline fun glows(turn: Float, aspect: Float, draw: (Float, Float, Float, FloatArray, Float) -> Unit) {
        if (hasPhoto || black) return
        draw(0.22f * aspect + 0.10f * cos(turn), 0.75f + 0.08f * sin(turn), 0.95f, color1, 0.26f * light)
        draw(0.80f * aspect + 0.12f * sin(turn), 0.25f + 0.08f * cos(turn), 1.00f, color2, 0.20f * light)
        draw(0.55f * aspect - 0.10f * sin(turn), 0.55f - 0.10f * cos(turn), 0.70f, mix(color1, color2, 0.5f), 0.12f * light)
    }

    /** Every photo ends up equally dark, so icons and text stay readable. [mean] is its own brightness in 0..1. */
    fun photoGain(mean: Float) = min(floatArrayOf(0.08f, 0.13f, 0.20f)[config.brightness] / mean.coerceAtLeast(0.01f), 2.5f)

    /** In pixels, for a picture of this [height]. */
    fun photoBlur(height: Int): Float { val amount = config.blur / 100f; return 0.08f * amount * amount * height }

    companion object {
        fun rgb(c: Int) = floatArrayOf((c shr 16 and 255) / 255f, (c shr 8 and 255) / 255f, (c and 255) / 255f)
        fun mix(a: FloatArray, b: FloatArray, t: Float) = FloatArray(3) { a[it] + (b[it] - a[it]) * t }
    }
}

/** Which part of the photo to show at an angle [position] within the loop (a full circle). Every motion ends where it began. */
internal class PhotoView(config: BokehConfig, position: Float) {
    // Whole rounds only, or the loop would jump. Slower than one round means a shorter way instead.
    val turn = position * intArrayOf(1, 1, 2, 3)[config.photoSpeed]
    var zoom = 1f; private set
    var x = 0f; private set
    var y = 0f; private set
    var angle = 0f; private set
    var ripple = 0f; private set

    init {
        val way = if (config.photoSpeed == 0) 0.5f else 1f
        when (config.photoMotion) {
            BokehConfig.DRIFT -> { zoom = 1.10f; x = 0.040f * way * cos(turn); y = 0.040f * way * sin(turn) }
            BokehConfig.ZOOM -> zoom = 1.12f - 0.11f * way * cos(turn)
            BokehConfig.PAN -> { zoom = 1.16f; x = 0.065f * way * sin(turn) }
            BokehConfig.PAN_VERTICAL -> { zoom = 1.16f; y = 0.065f * way * sin(turn) }
            BokehConfig.KEN_BURNS -> { zoom = 1.20f - 0.10f * way * cos(turn); x = 0.040f * way * cos(turn); y = -0.030f * way * cos(turn) }
            BokehConfig.SWAY -> { zoom = 1.12f; angle = 0.022f * way * sin(turn); x = 0.018f * way * sin(turn); y = 0.008f * way * cos(2 * turn) }
            BokehConfig.RIPPLE -> { zoom = 1.04f; ripple = way }
        }
    }
}
