package tv.projectivy.plugin.wallpaperprovider.bokeh

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class SoftwareEncoderTest {
    @get:Rule val folder = TemporaryFolder()

    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        process.outputStream.close()
        return process.inputStream.bufferedReader().readText().trim().also { assertTrue(process.waitFor(60, TimeUnit.SECONDS)) }
    }

    private fun assumeFfmpeg() = assumeTrue(runCatching { run("ffmpeg", "-version") }.isSuccess)

    /** Noise, soft and hard shapes, at every kind of quality: a decoder must get exactly what the encoder expects. */
    @Test fun decodesToTheVeryPictureTheEncoderHasInMind() {
        assumeFfmpeg()
        val width = 176
        val height = 144
        for (qp in intArrayOf(0, 5, 14, 23, 30, 38, 51)) for (kind in 0..4) {
            val random = Random(qp + kind)
            val encoder = H264Encoder(width, height, 30, 1 + kind)
            val file = folder.newFile()
            val expected = java.io.ByteArrayOutputStream()
            fun pixel(x: Int, y: Int, frame: Int) = when (kind) {
                0 -> random.nextInt(256)
                1 -> (128 + 100 * sin(x * .07 + frame * .3) * cos(y * .05)).toInt()
                4 -> if (frame % 5 < 3 && x in 20 * frame..20 * frame + 50) random.nextInt(256) else -1
                2 -> if ((x / 7 + y / 5 + frame / 3) % 2 == 0) 255 else 0
                else -> if (random.nextInt(40) == 0) random.nextInt(256) else x + y + frame and 255
            }
            Mp4Writer(file, width, height, 30, encoder.sps, encoder.pps).use { mp4 ->
                for (frame in 0 until 10) {
                    mp4.frame(List(1 + kind) { band ->
                        encoder.encode(band, frame % 5, frame / 5, qp) { row, y, u, v ->
                            for (i in y.indices) y[i] = pixel(i % width, row * 16 + i / width, frame).let { if (it < 0) 16 else it }
                            for (i in u.indices) {
                                u[i] = pixel(i % 88 * 2, row * 16 + i / 88 * 2, frame).let { if (it < 0) 128 else it }
                                v[i] = pixel(i % 88 * 2, row * 16 + i / 88 * 2, frame).let { if (it < 0) 128 else it }
                            }
                        }
                    }, key = frame % 5 == 0)
                    if (kind == 4 && frame % 5 == 4) assertTrue("Leaves a trace on black at QP $qp", encoder.lumaPlane.all { it.toInt() == 16 } && encoder.chromaPlanes.all { plane -> plane.all { it.toInt() == -128 } })
                    expected.write(encoder.lumaPlane)
                    encoder.chromaPlanes.forEach { expected.write(it) }
                }
                mp4.finish()
            }
            val decoded = File(folder.root, "decoded.yuv")
            assertEquals("", run("ffmpeg", "-v", "warning", "-y", "-i", file.path, "-f", "rawvideo", "-pix_fmt", "yuv420p", decoded.path))
            assertArrayEquals("QP $qp, picture $kind", expected.toByteArray(), decoded.readBytes())
        }
    }

    @Test fun makesALoopThatCanBeRepeated() {
        val photo = Picture(IntArray(640 * 360) { it * 7919 }, 640, 360)
        val file = folder.newFile()
        val progress = ArrayList<Int>()
        SoftwareEncoder.encode(BokehConfig(motion = BokehConfig.COLLIDE), photo, file, frames = 24) { progress += it }
        assertEquals(listOf(0, 33, 66), progress)
        val size = file.length()
        Mp4Repeater.repeat(file, 100)
        assertTrue(file.length() < size + 100 * 24 * 8 + 5000)
        assumeFfmpeg()
        assertEquals("", run("ffmpeg", "-v", "warning", "-i", file.path, "-f", "null", "-"))
        assertEquals("1280,720,2400", run("ffprobe", "-v", "error", "-count_packets", "-show_entries", "stream=width,height,nb_read_packets", "-of", "csv=p=0", file.path))
    }

    @Test fun everyLookEndsWhereItBegan() {
        for (motion in 0..2) for (photo in listOf(null, Picture(IntArray(64 * 36) { it * 7919 }, 64, 36))) for (photoMotion in if (photo == null) 0..0 else 0..7) {
            val scene = SoftwareScene(BokehConfig(motion = motion, shape = BokehConfig.MIXED, photoMotion = photoMotion), 160, 96, photo, 1f)
            fun colors(position: Float): FloatArray { val strip = scene.Strip(96); scene.prepare(position); scene.rows(0, strip); return strip.rgb }
            assertArrayEquals("motion $motion, photo motion $photoMotion", colors(0f), colors(1f), 0.004f)
        }
    }

    @Test fun givesUpOnAnEncoderThatIsStuck() {
        val reported = ArrayList<Int>()
        try {
            LoopEncoder.watched({ reported += it }, stuckAfter = 300_000_000L) { progress -> progress(5); Thread.sleep(60_000) }
            fail("Should have given up")
        } catch (e: Exception) {
            assertEquals("Encoder got stuck", e.message)
        }
        assertEquals(listOf(5), reported)
    }

    @Test fun waitsForAnEncoderThatIsOnlySlow() {
        var last = 0
        LoopEncoder.watched({ last = it }, stuckAfter = 600_000_000L) { progress -> for (i in 1..5) { Thread.sleep(200); progress(i) } }
        assertEquals(5, last)
    }

    @Test(expected = CancellationException::class) fun canBeCancelledInsideTheEncoder() =
        LoopEncoder.watched({ if (it == 3) throw CancellationException() }) { progress -> for (i in 1..5) progress(i) }

    @Test(expected = CancellationException::class, timeout = 20_000) fun canBeCancelledInSoftware() =
        SoftwareEncoder.encode(BokehConfig(), null, folder.newFile()) { if (it > 0) throw CancellationException() }

    @Test fun passesOnWhyAnEncoderFailed() {
        try {
            LoopEncoder.watched({}) { error("No thanks") }
            fail("Should have failed")
        } catch (e: IllegalStateException) {
            assertEquals("No thanks", e.message)
        }
    }
}
