package tv.projectivy.plugin.wallpaperprovider.bokeh

import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Renders a loop with nothing but the CPU: [SoftwareScene] draws it, [H264Encoder] compresses it and
 * [Mp4Writer] stores it. All three are part of this app, so no TV can lack them or have a broken version.
 */
internal object SoftwareEncoder {
    const val WIDTH = 1280
    const val HEIGHT = 720
    private const val BANDS = 9         // more than there are processors, so that none has to wait long for the others
    private const val KEY_FRAMES = 120  // 4 seconds apart, like the other encoders
    private const val KEY_QP = 14
    private const val MIN_QP = 14
    private const val MAX_QP = 40
    private const val BIT_RATE = 12_000_000
    private const val GRAIN = 1.5f

    fun encode(config: BokehConfig, photo: Picture?, target: File, frames: Int = Motion.FRAMES, onProgress: (Int) -> Unit) {
        val scene = SoftwareScene(config, WIDTH, HEIGHT, photo, GRAIN)
        val encoder = H264Encoder(WIDTH, HEIGHT, Motion.FPS, BANDS)
        val pool = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors().coerceIn(1, BANDS)) {
            Thread(it, "Bokeh renderer").apply { priority = Thread.NORM_PRIORITY - 1 } // whoever uses the TV meanwhile goes first
        }
        try {
            Mp4Writer(target, WIDTH, HEIGHT, Motion.FPS, encoder.sps, encoder.pps).use { file ->
                val strips = List(BANDS) { scene.Strip(16) }
                var qp = MIN_QP
                var debt = 0L   // bits over (or under) the planned rate
                for (frame in 0 until frames) {
                    scene.prepare(frame.toFloat() / Motion.FRAMES)
                    val number = frame % KEY_FRAMES
                    val slices = pool.invokeAll(List(BANDS) { band ->
                        Callable {
                            encoder.encode(band, number, frame / KEY_FRAMES, if (number == 0) maxOf(KEY_QP, qp - 2) else qp) { row, y, u, v ->
                                scene.rows(row * 16, strips[band])
                                scene.video(strips[band], row * 16, y, u, v)
                            }
                        }
                    }).map { it.get() }
                    file.frame(slices, key = number == 0)
                    // Sharp, moving photos need more bits than planned: then store them more coarsely
                    val bits = slices.sumOf { it.size } * 8L
                    debt = (debt + bits - BIT_RATE / Motion.FPS).coerceIn(-BIT_RATE.toLong() / 2, BIT_RATE.toLong() * 2)
                    if (number > 0) {
                        val share = BIT_RATE / Motion.FPS - debt / Motion.FPS
                        if (bits > share * 9 / 8) qp++ else if (bits < share * 3 / 4) qp--
                        qp = qp.coerceIn(MIN_QP, MAX_QP)
                    }
                    if (frame % 8 == 0) onProgress(frame * 100 / frames)
                }
                file.finish()
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
