package tv.projectivy.plugin.wallpaperprovider.bokeh

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.min

class PhotoColorsTest {
    private fun hue(color: Int) = hsv(color)[0]
    private fun hsv(color: Int) = PhotoColors.toHsv(FloatArray(3) { (color shr (16 - 8 * it) and 255) / 255f })
    private fun near(a: Float, b: Float) = abs(a - b).let { min(it, 1 - it) } < 0.05f

    @Test fun findsBothColorsOfASunset() {
        val (a, b) = PhotoColors.pick(IntArray(3000) { if (it % 3 == 0) 0xE07020 else if (it % 3 == 1) 0x3040A0 else 0x101010 })
        val hues = listOf(hue(a), hue(b))
        assertTrue("$hues", hues.any { near(it, 0.07f) } && hues.any { near(it, 0.64f) })
    }

    @Test fun oneColorGivesTwoNeighbours() {
        val (a, b) = PhotoColors.pick(IntArray(3000) { 0x104010 + (it % 40) * 0x000100 })
        assertTrue(near(hue(a), 0.33f) && hue(a) != hue(b))
    }

    @Test fun greyPhotoStaysNeutral() {
        val (a, b) = PhotoColors.pick(IntArray(3000) { (it % 256) * 0x010101 })
        assertTrue(hsv(a)[1] < 0.15f && hsv(b)[1] < 0.15f)
    }
}
