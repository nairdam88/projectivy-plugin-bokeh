package tv.projectivy.plugin.wallpaperprovider.bokeh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BokehConfigTest {
    private val black = 0xFF000000.toInt()

    @Test fun onlyAPlainBlackBackgroundIsPureBlack() {
        assertTrue(BokehConfig(background = black).pureBlack)
        assertFalse(BokehConfig().pureBlack)
        assertFalse(BokehConfig(background = 0xFF010101.toInt()).pureBlack)
        assertFalse(BokehConfig(background = black, photo = "leaves.jpg").pureBlack)
    }

    @Test fun existingLooksKeepTheirFileAndOldBlackOnesAreRenderedAgain() {
        assertEquals("v5-0b2018-3fbf7f-c6e36b-111120-0", BokehConfig().key)
        assertTrue(BokehConfig(background = black).key.contains("black"))
    }

    @Test fun everyPaletteHasItsOwnNameAndLook() {
        val looks = BokehConfig.PALETTES.map { it.applyTo(BokehConfig()).key }
        assertEquals(looks.size, looks.toSet().size)
        assertEquals(looks.size, BokehConfig.PALETTES.map { it.name }.toSet().size)
    }

    @Test fun palettesKeepTheRestOfTheLook() {
        val mine = BokehConfig(motion = BokehConfig.COLLIDE, amount = 2, seed = 12, size = 2)
        val ocean = BokehConfig.PALETTES.first { it.name == "Ocean" }.applyTo(mine)
        assertEquals(mine.copy(background = ocean.background, color1 = ocean.color1, color2 = ocean.color2), ocean)
        assertNotEquals(mine.background, ocean.background)
        val oled = BokehConfig.PALETTES.first { it.name == "OLED Amber" }.applyTo(mine)
        assertTrue(oled.pureBlack)
        assertEquals(12, oled.seed)
        assertEquals(2, oled.size)
    }
}
