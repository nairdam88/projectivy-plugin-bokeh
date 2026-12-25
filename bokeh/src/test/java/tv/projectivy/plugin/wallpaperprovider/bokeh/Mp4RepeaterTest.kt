package tv.projectivy.plugin.wallpaperprovider.bokeh

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class Mp4RepeaterTest {
    /** With MP4_IN and MP4_OUT, writes a copy repeated MP4_TIMES (3) times, to check with ffprobe or to use as default_loop. */
    @Test fun repeatsWithoutGrowingMuch() {
        val source = System.getenv("MP4_IN")
        assumeTrue(source != null)
        val out = File(System.getenv("MP4_OUT"))
        File(source!!).copyTo(out, overwrite = true)
        val before = out.length()
        val times = System.getenv("MP4_TIMES")?.toInt() ?: 3
        Mp4Repeater.repeat(out, times)
        assertTrue(out.length() < before + 35_000L * times)
    }
}
