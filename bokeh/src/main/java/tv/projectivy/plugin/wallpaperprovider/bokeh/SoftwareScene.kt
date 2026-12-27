package tv.projectivy.plugin.wallpaperprovider.bokeh

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/** A decoded photo, as the colors of its pixels from the top left. */
internal class Picture(val pixels: IntArray, val width: Int, val height: Int)

/**
 * Draws the same picture as [BokehScene], with the same formulas as its shaders, but without a GPU.
 * Call [prepare] for each position; [rows] may then be called from several threads at once.
 */
internal class SoftwareScene(private val config: BokehConfig, private val width: Int, private val height: Int, photo: Picture?, private val grain: Float) {
    private val aspect = width.toFloat() / height
    private val look = Look(config, photo != null)
    private val motion = Motion.create(config, aspect)
    private val backdrop = photo?.let { SoftwareBackdrop(it, config, look, width, height) }
    private val lava = motion is LavaMotion

    private var count = 0
    private var sprites = FloatArray(16 * STRIDE)
    private val glows = ArrayList<Glow>()
    private var turn = 0f
    private val bendX = FloatArray(width)   // of the lava's ripples
    private val poolLow = FloatArray(width)
    private val poolHigh = FloatArray(width)
    private val away = FloatArray(width) { val p = (it + 0.5f) / width - 0.5f; p * p }

    /** The fixed grain of every pixel, -1..1. The same as in the shader, whose rows start at the bottom. */
    private val noise = FloatArray(width * height) {
        val x = (it % width).toFloat()
        val y = (height - 1 - it / width).toFloat()
        hash(x, y) + hash(x + 71.7f, y + 71.7f) - 1f
    }

    fun prepare(position: Float) {
        turn = 2 * PI.toFloat() * position
        count = 0
        glows.clear()
        look.glows(turn, aspect) { x, y, radius, color, alpha -> glows += Glow(x, y, radius, FloatArray(3) { color[it] * alpha }) }
        motion.forEach(position) { s ->
            if (lava) add(s.x, s.y, s.radius, s.softness, s.mix, 0f, 0f, 0f, stretch = s.stretch) else {
                val alpha = s.alpha * look.light * look.strength
                add(
                    s.x, s.y, s.radius, s.softness,
                    (look.color1[0] + (look.color2[0] - look.color1[0]) * s.mix) * alpha,
                    (look.color1[1] + (look.color2[1] - look.color1[1]) * s.mix) * alpha,
                    (look.color1[2] + (look.color2[2] - look.color1[2]) * s.mix) * alpha,
                    look.cover, s.shape, s.stretch, s.axis, s.rotation
                )
            }
        }
        if (lava) for (i in 0 until width) {
            val x = (i + 0.5f) / width * aspect
            bendX[i] = 0.030f * sin(x * 5f - turn) + 0.014f * sin(x * 11f + 2 * turn + 2f)
            poolLow[i] = 0.035f + 0.025f * sin(x * 2.6f + turn)
            poolHigh[i] = 0.985f - 0.020f * sin(x * 3.1f - turn)
        }
        backdrop?.prepare(turn)
    }

    private class Glow(val x: Float, val y: Float, val radius: Float, val color: FloatArray)

    private fun add(
        x: Float, y: Float, radius: Float, softness: Float, r: Float, g: Float, b: Float, cover: Float,
        shape: Int = 0, stretch: Float = 1f, axis: Float = 0f, rotation: Float = 0f
    ) {
        val o = count++ * STRIDE
        if (o == sprites.size) sprites = sprites.copyOf(o * 2)
        val s = sprites
        s[o] = x; s[o + 1] = y; s[o + 2] = radius; s[o + 3] = softness; s[o + 4] = r; s[o + 5] = g; s[o + 6] = b; s[o + 7] = cover
        s[o + 8] = shape.toFloat(); s[o + 9] = stretch
        s[o + 10] = cos(axis); s[o + 11] = sin(axis); s[o + 12] = cos(rotation); s[o + 13] = sin(rotation)
    }

    /** Working memory of one thread. */
    inner class Strip(val rows: Int) {
        val rgb = FloatArray(width * rows * 3)
        val fields = FloatArray(width * 4)
        val coarse = FloatArray((width / COARSE + 2) * 3)
    }

    /** Draws rows from [top] on into [strip]: red, green and blue in 0..1, without the grain. */
    fun rows(top: Int, strip: Strip) {
        val rgb = strip.rgb
        for (row in 0 until strip.rows) {
            val at = row * width * 3
            val y = 1 - (top + row + 0.5f) / height
            if (backdrop != null) backdrop.row(y, rgb, at) else background(y, strip.coarse, rgb, at)
            if (lava) lava(y, strip.fields, rgb, at) else for (i in 0 until count) shape(i * STRIDE, y, rgb, at)
            finish(y, rgb, at)
        }
    }

    private fun column(x: Float) = (x * height).toInt().coerceIn(0, width)

    /** The plain color with the glows on it: so soft that it is enough to calculate every few pixels and to connect them. */
    private fun background(y: Float, coarse: FloatArray, rgb: FloatArray, at: Int) {
        val points = width / COARSE + 2
        for (i in 0 until points * 3) coarse[i] = look.background[i % 3]
        for (glow in glows) {
            val dy = (y - glow.y) / glow.radius
            for (i in 0 until points) {
                val dx = ((i * COARSE + 0.5f) / height - glow.x) / glow.radius
                val f = 1 - dy * dy - dx * dx
                if (f > 0) for (c in 0..2) coarse[i * 3 + c] += glow.color[c] * f * f
            }
        }
        for (c in 0..2) {
            var o = at + c
            for (i in 0 until points - 1) {
                var v = coarse[i * 3 + c]
                val step = (coarse[i * 3 + 3 + c] - v) / COARSE
                for (k in 0 until minOf(COARSE, width - i * COARSE)) { rgb[o] = v; v += step; o += 3 }
            }
        }
    }

    private fun shape(o: Int, y: Float, rgb: FloatArray, at: Int) {
        val s = sprites
        val scale = 1 / s[o + 2]
        val vy = (y - s[o + 1]) * scale
        val stretch = s[o + 9]
        val across = stretch * stretch - vy * vy    // no shape reaches further than it is stretched
        if (across <= 0) return
        val reach = sqrt(across) * s[o + 2]
        val from = column(s[o] - reach)
        val to = column(s[o] + reach + 1f / height)
        val r = s[o + 4]; val g = s[o + 5]; val b = s[o + 6]
        val cover = s[o + 7]
        val kind = s[o + 8].toInt()
        val ax = s[o + 10]; val ay = s[o + 11]; val rx = s[o + 12]; val ry = s[o + 13]
        val soft = s[o + 3]
        val inner = 1 - soft
        val perSoft = 1 / soft
        val rim = 1 / (1 - 0.5f * soft - 0.35f)
        val brightest = 2 * maxOf(r, g, b)
        for (i in from until to) {
            val vx = ((i + 0.5f) / height - s[o]) * scale
            var qx = (vx * ax + vy * ay) / stretch
            var qy = (vy * ax - vx * ay) * stretch
            var d = sqrt(qx * qx + qy * qy)
            if (kind == Motion.HEXAGON) {
                val px = ax * qx - ay * qy
                val py = ax * qy + ay * qx
                qx = abs(px * rx + py * ry)
                qy = abs(py * rx - px * ry)
                d = maxOf(qy, qx * 0.866f + qy * 0.5f) / 0.866f * 0.75f + d * 0.25f
            }
            if (d >= 1) continue
            var a = 1 - smooth((d - inner) * perSoft)
            a *= 0.75f + 0.45f * smooth((d - 0.35f) * rim) // brighter rim, like a real lens
            if (kind == Motion.RING) a *= 0.12f + 1.1f * smooth((d - 0.45f) / 0.40f)
            val p = at + i * 3
            val keep = if (cover == 0f) 1f else 1 - cover * minOf(1f, brightest * a)
            rgb[p] = rgb[p] * keep + r * a
            rgb[p + 1] = rgb[p + 1] * keep + g * a
            rgb[p + 2] = rgb[p + 2] * keep + b * a
        }
    }

    /** All blobs together: their fields add up, which is what makes them flow into each other. */
    private fun lava(y: Float, fields: FloatArray, rgb: FloatArray, at: Int) {
        val s = sprites
        val bend = 0.030f * sin(y * 6f + turn) + 0.014f * sin(y * 13f - 2 * turn + 1f)
        fields.fill(0f)
        for (blob in 0 until count) {
            val o = blob * STRIDE
            val sx = s[o + 9] / (2 * s[o + 2])
            val sy = 1 / (s[o + 9] * 2 * s[o + 2])
            val near = (abs(y - s[o + 1]) - 0.044f) * sy
            if (near >= 1) continue
            val reach = 1 / sx
            val from = column(s[o] - bend - reach)
            val to = column(s[o] - bend + reach + 1f / height)
            val layer = if (s[o + 3] > 0.5f) 2 else 0
            val tint = s[o + 4]
            for (i in from until to) {
                val dx = ((i + 0.5f) / height + bend - s[o]) * sx
                val dy = (y + bendX[i] - s[o + 1]) * sy
                var f = 1 - dx * dx - dy * dy
                if (f <= 0) continue
                f *= f
                fields[i * 4 + layer] += f
                fields[i * 4 + layer + 1] += f * tint
            }
        }
        val c1 = look.color1; val c2 = look.color2
        val r1 = c1[0]; val g1 = c1[1]; val b1 = c1[2]
        val r2 = c2[0] - r1; val g2 = c2[1] - g1; val b2 = c2[2] - b1
        val light = look.lavaLight
        val cover = look.cover
        val soft = if (look.black) 0f else 1f       // too faint on black: they turn into dull smudges
        val up = 0.13f + 0.13f * (1 - y)            // lit from below, like the lamp
        for (i in 0 until width) {
            var front = fields[i * 4]
            var tint = fields[i * 4 + 1]
            val behind = fields[i * 4 + 2]
            if (soft > 0) {
                val low = pool(poolLow[i] - y - bendX[i])
                val high = pool(y + bendX[i] - poolHigh[i])
                front += low + high
                tint += low * 0.15f + high * 0.85f
            }
            if (front <= 0 && behind <= 0) continue
            val body = smooth((front - 0.42f) / 0.30f)
            val rim = if (body == 0f) 0f else body * (1 - smooth((front - 0.55f) / 1.85f))
            val a = (body * up + rim * 0.17f + smooth(front / 0.56f) * 0.07f * soft) * light
            val b = if (soft == 0f) 0f else smooth((behind - 0.10f) / 0.90f) * 0.16f * light
            val m = tint / maxOf(front, 1e-4f)
            val n = fields[i * 4 + 3] / maxOf(behind, 1e-4f)
            val red = (r1 + r2 * m) * a + (r1 + r2 * n) * b
            val green = (g1 + g2 * m) * a + (g1 + g2 * n) * b
            val blue = (b1 + b2 * m) * a + (b1 + b2 * n) * b
            val keep = if (cover == 0f) 1f else 1 - cover * minOf(1f, 2 * maxOf(red, green, blue))
            val p = at + i * 3
            rgb[p] = rgb[p] * keep + red
            rgb[p + 1] = rgb[p + 1] * keep + green
            rgb[p + 2] = rgb[p + 2] * keep + blue
        }
    }

    private fun pool(depth: Float): Float {
        val q = (0.5f - depth / 0.28f).coerceIn(0f, 1f)
        val f = 1 - q * q
        return f * f
    }

    private fun finish(y: Float, rgb: FloatArray, at: Int) {
        val down = (y - 0.5f) * (y - 0.5f)
        var p = at
        for (i in 0 until width) {
            var shade = 1 - 0.55f * (away[i] + down)
            if (look.black) {
                val light = maxOf(rgb[p], rgb[p + 1], rgb[p + 2]) * shade
                shade *= lit(light) / maxOf(1f, light)
            }
            rgb[p] = minOf(1f, rgb[p] * shade)
            rgb[p + 1] = minOf(1f, rgb[p + 1] * shade)
            rgb[p + 2] = minOf(1f, rgb[p + 2] * shade)
            p += 3
        }
    }

    /** On black: no long fade through the levels just above black, which many OLED panels show as blotches. */
    private fun lit(light: Float) = smooth((light - 0.012f) / 0.063f)

    /** The grain for a pixel in 0..1, to add to all of its colors. None where there is no light on black. */
    private fun grainAt(index: Int, brightest: Float) =
        if (!look.black) noise[index] * grain / 255f else if (brightest <= 0f) 0f else noise[index] * grain / 255f * lit(brightest)

    /** One finished pixel row of [strip] as opaque colors, for showing it on the screen. */
    fun colors(strip: Strip, row: Int, top: Int, target: IntArray, at: Int) {
        var p = row * width * 3
        for (i in 0 until width) {
            val r = strip.rgb[p]; val g = strip.rgb[p + 1]; val b = strip.rgb[p + 2]
            val n = grainAt((top + row) * width + i, maxOf(r, g, b))
            target[at + i] = 0xFF shl 24 or (byte(r + n) shl 16) or (byte(g + n) shl 8) or byte(b + n)
            p += 3
        }
    }

    private fun byte(v: Float) = (v * 255 + 0.5f).toInt().coerceIn(0, 255)

    /** A finished [strip] as BT.709 video levels, with the color at half the resolution. */
    fun video(strip: Strip, top: Int, y: IntArray, u: IntArray, v: IntArray) {
        val rgb = strip.rgb
        for (row in 0 until strip.rows) {
            var p = row * width * 3
            for (i in 0 until width) {
                val r = rgb[p]; val g = rgb[p + 1]; val b = rgb[p + 2]
                val n = grainAt((top + row) * width + i, maxOf(r, g, b))
                y[row * width + i] = (16.5f + 219 * (0.2126f * r + 0.7152f * g + 0.0722f * b + n)).toInt().coerceIn(16, 235)
                p += 3
            }
        }
        val half = width / 2
        for (row in 0 until strip.rows / 2) for (i in 0 until half) {
            val p = row * 2 * width * 3 + i * 6
            val q = p + width * 3
            val r = (rgb[p] + rgb[p + 3] + rgb[q] + rgb[q + 3]) / 4
            val g = (rgb[p + 1] + rgb[p + 4] + rgb[q + 1] + rgb[q + 4]) / 4
            val b = (rgb[p + 2] + rgb[p + 5] + rgb[q + 2] + rgb[q + 5]) / 4
            val light = 0.2126f * r + 0.7152f * g + 0.0722f * b
            u[row * half + i] = (128.5f + 224 / 1.8556f * (b - light)).toInt().coerceIn(16, 240)
            v[row * half + i] = (128.5f + 224 / 1.5748f * (r - light)).toInt().coerceIn(16, 240)
        }
    }

    private companion object {
        const val STRIDE = 14
        const val COARSE = 8

        /** smoothstep(0, 1, t) */
        fun smooth(t: Float) = if (t <= 0) 0f else if (t >= 1) 1f else t * t * (3 - 2 * t)

        fun fract(v: Float) = v - floor(v)
        fun hash(x: Float, y: Float): Float {
            var a = fract(x * 0.1031f)
            var b = fract(y * 0.1031f)
            var c = a
            val d = a * (b + 33.33f) + b * (c + 33.33f) + c * (a + 33.33f)
            a += d; b += d; c += d
            return fract((a + b) * c)
        }
    }
}

/** The photo behind the bubbles: blurred once, then moved slowly. See [PhotoBackdrop]. */
internal class SoftwareBackdrop(photo: Picture, private val config: BokehConfig, look: Look, private val width: Int, height: Int) {
    private val aspect = width.toFloat() / height
    private val w: Int
    private val h: Int
    private val rgb: FloatArray
    private lateinit var view: PhotoView
    private val rippleY = FloatArray(width)

    init {
        // Blurred at a lower resolution when it is strong: same picture, far less work
        val sigma = look.photoBlur(height)
        var scale = 1
        while (sigma / scale > 6f) scale *= 2
        w = width / scale
        h = height / scale
        rgb = shrink(photo, w, h)
        blur(sigma / scale)
        var mean = 0.0
        for (i in 0 until w * h) mean += 0.21f * rgb[i * 3] + 0.72f * rgb[i * 3 + 1] + 0.07f * rgb[i * 3 + 2]
        val gain = look.photoGain((mean / (w * h)).toFloat())
        for (i in 0 until w * h) {
            val o = i * 3
            val grey = 0.21f * rgb[o] + 0.72f * rgb[o + 1] + 0.07f * rgb[o + 2]
            for (c in o..o + 2) {
                val v = (grey + (rgb[c] - grey) * 1.25f).coerceAtLeast(0f) * gain
                rgb[c] = v / (1 + (v - 0.3f).coerceAtLeast(0f) * 1.5f)
            }
        }
    }

    /** Each new pixel is the average of the area it covers. */
    private fun shrink(photo: Picture, w: Int, h: Int): FloatArray {
        val across = FloatArray(w * photo.height * 3)
        fun spread(from: Int, to: Int, add: (Int, Int, Float) -> Unit) {
            val step = from.toFloat() / to
            for (i in 0 until to) {
                val start = i * step
                val end = minOf(start + step, from.toFloat())
                var j = start.toInt()
                while (j < end && j < from) { add(i, j, (minOf(end, j + 1f) - maxOf(start, j.toFloat())) / step); j++ }
            }
        }
        spread(photo.width, w) { x, from, weight ->
            for (y in 0 until photo.height) {
                val c = photo.pixels[y * photo.width + from]
                val o = (y * w + x) * 3
                across[o] += (c shr 16 and 255) * weight / 255
                across[o + 1] += (c shr 8 and 255) * weight / 255
                across[o + 2] += (c and 255) * weight / 255
            }
        }
        val result = FloatArray(w * h * 3)
        spread(photo.height, h) { y, from, weight ->
            for (i in 0 until w * 3) result[y * w * 3 + i] += across[from * w * 3 + i] * weight
        }
        return result
    }

    private fun blur(sigma: Float) {
        val radius = ceil(3 * sigma).toInt()
        if (radius == 0) return
        val weights = FloatArray(radius + 1) { exp(-it * it / (2 * sigma * sigma)) }
        val total = 2 * weights.sum() - weights[0]
        for (i in 0..radius) weights[i] /= total
        fun line(from: FloatArray, length: Int, start: Int, step: Int) {
            for (i in 0 until length) for (c in 0..2) from[i * 3 + c] = rgb[start + i * step + c]
            for (i in 0 until length) for (c in 0..2) {
                var sum = from[i * 3 + c] * weights[0]
                for (k in 1..radius) sum += weights[k] * (from[mirror(i + k, length) * 3 + c] + from[mirror(i - k, length) * 3 + c])
                rgb[start + i * step + c] = sum
            }
        }
        val buffer = FloatArray(maxOf(w, h) * 3)
        for (y in 0 until h) line(buffer, w, y * w * 3, 3)
        for (x in 0 until w) line(buffer, h, x * 3, w * 3)
    }

    private fun mirror(i: Int, length: Int): Int = (if (i < 0) -1 - i else if (i >= length) 2 * length - 1 - i else i).coerceIn(0, length - 1)

    fun prepare(turn: Float) {
        view = PhotoView(config, turn)
        if (view.ripple != 0f) for (i in 0 until width) {
            val x = ((i + 0.5f) / width - 0.5f) * aspect / view.zoom
            rippleY[i] = view.ripple * (0.0060f * sin(x * 7f - view.turn * 2) + 0.0025f * sin(x * 19f + view.turn * 3))
        }
    }

    /** Writes one row of the picture; [y] is its height in 0..1 from the bottom. */
    fun row(y: Float, target: FloatArray, at: Int) {
        val view = view
        val s = sin(view.angle); val c = cos(view.angle)
        val py = (y - 0.5f) / view.zoom
        // The photo never turns while it ripples, so this is the same for the whole row, and the rest for the whole column
        val rippleX = view.ripple * (0.0060f * sin(py * 9f + view.turn * 2) + 0.0025f * sin(py * 23f - view.turn * 3))
        for (i in 0 until width) {
            val px = ((i + 0.5f) / width - 0.5f) * aspect / view.zoom
            val qx = px * c - py * s + rippleX
            val qy = px * s + py * c + rippleY[i]
            // Pictures start at the top
            val tx = ((qx / aspect + 0.5f + view.x) * w - 0.5f).coerceIn(0f, w - 1.001f)
            val ty = ((0.5f - qy - view.y) * h - 0.5f).coerceIn(0f, h - 1.001f)
            val ix = tx.toInt(); val iy = ty.toInt()
            val fx = tx - ix; val fy = ty - iy
            val w11 = fx * fy; val w10 = fx - w11; val w01 = fy - w11; val w00 = 1 - fx - w01
            val o = (iy * w + ix) * 3
            val n = o + w * 3
            val p = at + i * 3
            target[p] = rgb[o] * w00 + rgb[o + 3] * w10 + rgb[n] * w01 + rgb[n + 3] * w11
            target[p + 1] = rgb[o + 1] * w00 + rgb[o + 4] * w10 + rgb[n + 1] * w01 + rgb[n + 4] * w11
            target[p + 2] = rgb[o + 2] * w00 + rgb[o + 5] * w10 + rgb[n + 2] * w01 + rgb[n + 5] * w11
        }
    }
}
