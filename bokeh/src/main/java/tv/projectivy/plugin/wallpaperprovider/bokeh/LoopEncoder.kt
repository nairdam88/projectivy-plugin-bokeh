package tv.projectivy.plugin.wallpaperprovider.bokeh

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.view.Surface
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Renders one seamless loop straight from the GPU into the hardware video encoder. If that fails in
 * every way, [SoftwareEncoder] does it, which needs neither.
 */
object LoopEncoder {
    class Quality(val mime: String, val bitRate: Int, val constant: Boolean, val maxQp: Int, val grain: Float, val plain: Boolean = false)

    const val WIDTH = 1920
    private const val FPS = Motion.FPS
    private const val FRAMES = Motion.FRAMES
    /**
     * H.264 first, although HEVC is newer: the Chromecast's HEVC encoder smooths the grain away at
     * any bit rate, and the gradients then show contour lines. Measured with EncoderTestActivity.
     */
    private val QUALITIES = listOf(
        Quality(MediaFormat.MIMETYPE_VIDEO_AVC, 12_000_000, true, 0, 4f),
        Quality(MediaFormat.MIMETYPE_VIDEO_HEVC, 10_000_000, false, 18, 2f),
    )
    /** For encoders that refuse the settings above: nothing optional, so nearly every device accepts it. */
    private val PLAIN = Quality(MediaFormat.MIMETYPE_VIDEO_AVC, 10_000_000, false, 0, 2f, plain = true)
    private const val TIMEOUT_US = 10_000L
    private const val STUCK_NS = 30_000_000_000L

    private class Stuck : Exception("Encoder got stuck")

    private class Attempt(val info: MediaCodecInfo, val quality: Quality, val width: Int, val height: Int) {
        override fun toString() = "${info.name} ${width}x$height"
    }

    /** Best picture first. TVs differ a lot: some have no hardware encoder at all, or only a 720p one. */
    private fun attempts(): List<Attempt> {
        val preferred = QUALITIES.flatMap { q -> encoders(q.mime, hardware = true).map { it to q } }
        val plain = (encoders(PLAIN.mime, hardware = true) + encoders(PLAIN.mime, hardware = false)).map { it to PLAIN }
        return preferred.mapNotNull { (info, q) -> fullSize(info, q.mime)?.let { Attempt(info, q, WIDTH, it) } } +
            plain.mapNotNull { (info, q) -> fullSize(info, q.mime)?.let { Attempt(info, q, WIDTH, it) } } +
            plain.map { (info, q) -> Attempt(info, q, 1280, 720) }
    }

    /**
     * Returns false if the TV's own encoders all failed and the loop is a smaller one made in software.
     * [onProgress] may throw a [CancellationException] to stop it.
     */
    fun encode(config: BokehConfig, photo: Bitmap?, target: File, onProgress: (Int) -> Unit): Boolean {
        val errors = mutableListOf<String>()
        fun failed(what: Any, e: Throwable) {
            android.util.Log.w("Bokeh", "$what failed", e)
            errors += "$what: ${(e.message ?: e.javaClass.simpleName).take(120)}"
        }
        val attempts = try { attempts() } catch (e: Throwable) { failed("Encoder list", e); emptyList() }
        for (attempt in attempts) {
            try {
                target.delete()
                watched(onProgress) { progress ->
                    encodeWith(attempt.info, attempt.quality, config, photo, target, 0, FRAMES, attempt.width, attempt.height, progress)
                }
                android.util.Log.i("Bokeh", "Encoded with $attempt")
                return true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) { // also when out of memory: a smaller size may still fit
                failed(attempt, e)
                if (e is Stuck) break // the others would only cost more time
            }
        }
        try {
            target.delete()
            SoftwareEncoder.encode(config, photo?.let { picture(it) }, target, onProgress = onProgress)
            android.util.Log.i("Bokeh", "Encoded in software")
            return false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            failed("Software", e)
        }
        // The first and the last say the most, and fit on the screen
        error(listOf(errors.first(), errors.last()).distinct().joinToString("\n"))
    }

    internal fun picture(photo: Bitmap) =
        Picture(IntArray(photo.width * photo.height).also { photo.getPixels(it, 0, photo.width, 0, 0, photo.width, photo.height) }, photo.width, photo.height)

    /**
     * Runs [work] on a thread of its own and gives up on it when it makes no progress any more: a
     * broken driver can block a call forever. If that call does return one day, the work ends there.
     */
    internal fun watched(onProgress: (Int) -> Unit, stuckAfter: Long = STUCK_NS, work: ((Int) -> Unit) -> Unit) {
        val lock = Any()
        var lastSign = System.nanoTime()
        var abandoned = false
        val task = FutureTask {
            work { percent ->
                synchronized(lock) {
                    if (abandoned) throw Stuck()
                    lastSign = System.nanoTime()
                    onProgress(percent)
                }
            }
        }
        Thread(task, "Bokeh encoder").apply { isDaemon = true }.start()
        while (true) {
            try {
                task.get(250, TimeUnit.MILLISECONDS)
                return
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            } catch (e: TimeoutException) {
                synchronized(lock) {
                    if (System.nanoTime() - lastSign > stuckAfter) { abandoned = true; throw Stuck() }
                }
            }
        }
    }

    private fun encoders(mime: String, hardware: Boolean) = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter {
        val software = it.name.startsWith("c2.android.") || it.name.startsWith("OMX.google.")
        it.isEncoder && mime in it.supportedTypes && software != hardware
    }

    fun hardwareEncoder(mime: String) = encoders(mime, hardware = true).firstOrNull()

    /** The height to use for full HD, or null if the encoder can't do it. Some only take multiples of 16. */
    private fun fullSize(info: MediaCodecInfo, mime: String): Int? {
        val video = info.getCapabilitiesForType(mime).videoCapabilities
        return intArrayOf(1080, 1088).firstOrNull { video.isSizeSupported(WIDTH, it) }
    }

    fun encodeWith(
        info: MediaCodecInfo, quality: Quality, config: BokehConfig, photo: Bitmap?, target: File, first: Int, count: Int,
        width: Int = WIDTH, height: Int = fullSize(info, quality.mime) ?: 1088, onProgress: (Int) -> Unit
    ) {
        val format = MediaFormat.createVideoFormat(quality.mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, quality.bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 4)
            if (quality.constant) setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            if (quality.maxQp > 0 && android.os.Build.VERSION.SDK_INT >= 31) setInteger(MediaFormat.KEY_VIDEO_QP_MAX, quality.maxQp)
            if (!quality.plain) {
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            }
        }
        val codec = MediaCodec.createByCodecName(info.name)
        var surface: Surface? = null
        var egl: Egl? = null
        var muxer: MediaMuxer? = null
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = codec.createInputSurface()
            codec.start()
            egl = Egl(surface)
            val scene = BokehScene(config, width, height, photo, quality.grain)
            muxer = MediaMuxer(target.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val writer = Writer(codec, muxer)
            for (frame in 0 until count) {
                scene.draw((first + frame).toFloat() / FRAMES)
                egl.present(frame * 1_000_000_000L / FPS)
                writer.drain(untilEnd = false)
                if (frame % 8 == 0) onProgress(frame * 100 / count)
            }
            scene.release()
            codec.signalEndOfInputStream()
            writer.drain(untilEnd = true) { onProgress(99) }
            // An encoder may skip a few frames to keep its bit rate; the one before then just shows longer
            check(writer.samples >= count * 95 / 100) { "Encoded ${writer.samples} of $count frames" }
            muxer.stop()
        } finally {
            runCatching { muxer?.release() }
            runCatching { egl?.release() }
            runCatching { codec.release() }
            runCatching { surface?.release() }
        }
    }

    private class Writer(private val codec: MediaCodec, private val muxer: MediaMuxer) {
        private val info = MediaCodec.BufferInfo()
        private var track = -1
        var samples = 0
            private set

        fun drain(untilEnd: Boolean, onOutput: () -> Unit = {}) {
            var giveUpAt = System.nanoTime() + 15_000_000_000L
            while (true) {
                val index = codec.dequeueOutputBuffer(info, if (untilEnd) TIMEOUT_US else 0)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                    }
                    index >= 0 -> {
                        giveUpAt = System.nanoTime() + 15_000_000_000L // slow is fine, stuck is not
                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (!isConfig && info.size > 0) {
                            muxer.writeSampleData(track, codec.getOutputBuffer(index)!!, info)
                            samples++
                        }
                        codec.releaseOutputBuffer(index, false)
                        onOutput()
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    }
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!untilEnd) return
                        check(System.nanoTime() < giveUpAt) { "Encoder did not finish" }
                    }
                }
            }
        }
    }

    private class Egl(surface: Surface) {
        private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        private val context: android.opengl.EGLContext
        private val window: android.opengl.EGLSurface

        init {
            val version = IntArray(2)
            check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize" }
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            val attributes = intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE
            )
            check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0) { "eglChooseConfig" }
            context = EGL14.eglCreateContext(
                display, configs[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0
            )
            window = EGL14.eglCreateWindowSurface(display, configs[0], surface, intArrayOf(EGL14.EGL_NONE), 0)
            check(EGL14.eglMakeCurrent(display, window, window, context)) { "eglMakeCurrent" }
        }

        fun present(nanos: Long) {
            EGLExt.eglPresentationTimeANDROID(display, window, nanos)
            check(EGL14.eglSwapBuffers(display, window)) { "eglSwapBuffers" }
        }

        // No eglTerminate: the display is shared with the app's own views
        fun release() {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, window)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
        }
    }
}
