package tv.projectivy.plugin.wallpaperprovider.bokeh

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** Picks two strong colours that go with a photo. Plain Kotlin, so it can be unit tested. */
object PhotoColors {
    private const val GROUPS = 7

    /** [pixels] are 0xRRGGBB (alpha ignored) of a small version of the photo. */
    fun pick(pixels: IntArray): Pair<Int, Int> {
        val rgb = Array(pixels.size) { i -> FloatArray(3) { k -> (pixels[i] shr (16 - 8 * k) and 255) / 255f } }
        val saturation = FloatArray(rgb.size) { val hi = rgb[it].max(); (hi - rgb[it].min()) / max(hi, 0.02f) }
        val weight = FloatArray(rgb.size) { saturation[it] * rgb[it].max().pow(1.5f) + 1e-6f }

        // k-means over the vivid pixels
        val vivid = weight.indices.sortedByDescending { weight[it] }
        val centres = Array(GROUPS) { rgb[vivid[it * (vivid.size / 3) / GROUPS]].copyOf() }
        val group = IntArray(rgb.size)
        repeat(12) {
            for (i in rgb.indices) group[i] = centres.indices.minBy { c -> distance(rgb[i], centres[c]) }
            for (c in centres.indices) {
                var total = 0f
                val sum = FloatArray(3)
                for (i in rgb.indices) if (group[i] == c) { total += weight[i]; for (k in 0..2) sum[k] += rgb[i][k] * weight[i] }
                if (total > 0f) for (k in 0..2) centres[c][k] = sum[k] / total
            }
        }
        val hsv = centres.map { toHsv(it) }
        val all = weight.sum()
        val share = FloatArray(GROUPS) { c -> group.indices.filter { group[it] == c }.fold(0f) { a, i -> a + weight[i] } / all }
        val light = rgb.fold(0f) { a, p -> a + p.max() } + 1e-3f
        val grey = rgb.indices.fold(0f) { a, i -> a + saturation[i] * rgb[i].max() } / light < 0.12f

        val first = hsv.indices.maxBy { hsv[it][1] * sqrt(hsv[it][2]) * (0.15f + share[it]) }
        val second = hsv.indices.filter { it != first }.maxBy {
            (0.03f + min(hueGap(hsv[it][0], hsv[first][0]), 0.25f)) * hsv[it][1] * sqrt(hsv[it][2]) * sqrt(0.05f + share[it])
        }
        val h1 = hsv[first][0]
        var h2 = hsv[second][0]
        // Nearly the same colour twice: lean over to the neighbouring hue
        if (hueGap(h1, h2) < 0.06f) h2 = (h1 + (if ((h2 - h1 + 1) % 1 < 0.5f) 0.07f else -0.07f) + 1) % 1
        fun lift(h: Float, s: Float) = toRgb(h, if (grey) 0.08f else s.coerceIn(0.42f, 0.60f), 0.80f)
        return lift(h1, hsv[first][1]) to lift(h2, hsv[second][1])
    }

    private fun distance(a: FloatArray, b: FloatArray): Float { var d = 0f; for (k in 0..2) d += (a[k] - b[k]) * (a[k] - b[k]); return d }
    private fun hueGap(a: Float, b: Float) = abs(a - b).let { min(it, 1 - it) }

    fun toHsv(c: FloatArray): FloatArray {
        val hi = c.max(); val span = hi - c.min()
        val h = when {
            span == 0f -> 0f
            hi == c[0] -> (c[1] - c[2]) / span
            hi == c[1] -> 2 + (c[2] - c[0]) / span
            else -> 4 + (c[0] - c[1]) / span
        } / 6
        return floatArrayOf((h + 1) % 1, if (hi == 0f) 0f else span / hi, hi)
    }

    private fun toRgb(h: Float, s: Float, v: Float): Int {
        var out = 0xFF
        for (shift in floatArrayOf(5f, 3f, 1f)) { // red, green, blue
            val k = (shift + h * 6) % 6
            out = (out shl 8) or ((v - v * s * min(k, 4 - k).coerceIn(0f, 1f)) * 255 + 0.5f).toInt()
        }
        return out
    }
}
