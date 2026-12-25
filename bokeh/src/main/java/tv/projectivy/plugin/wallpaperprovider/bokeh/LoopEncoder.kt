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

/** Renders one seamless loop straight from the GPU into the hardware video encoder. */
object LoopEncoder {
    class Quality(val mime: String, val bitRate: Int, val constant: Boolean, val maxQp: Int, val grain: Float)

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
    private const val TIMEOUT_US = 10_000L

    fun encode(config: BokehConfig, photo: Bitmap?, target: File, onProgress: (Int) -> Unit) {
        var error: Exception? = null
        for (quality in QUALITIES) {
            val info = hardwareEncoder(quality.mime) ?: continue
            try {
                return encodeWith(info, quality, config, photo, target, 0, FRAMES, onProgress)
            } catch (e: Exception) {
                android.util.Log.w("Bokeh", "${info.name} failed", e)
                error = e
            }
        }
        throw error ?: IllegalStateException("No hardware video encoder")
    }

    fun hardwareEncoder(mime: String) = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull {
        it.isEncoder && mime in it.supportedTypes && !it.name.startsWith("c2.android.") && !it.name.startsWith("OMX.google.")
    }

    fun encodeWith(info: MediaCodecInfo, quality: Quality, config: BokehConfig, photo: Bitmap?, target: File, first: Int, count: Int, onProgress: (Int) -> Unit) {
        val mime = quality.mime
        // Some encoders only take multiples of 16
        val height = if (info.getCapabilitiesForType(mime).videoCapabilities.isSizeSupported(WIDTH, 1080)) 1080 else 1088
        val format = MediaFormat.createVideoFormat(mime, WIDTH, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, quality.bitRate)
            if (quality.constant) setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            if (quality.maxQp > 0 && android.os.Build.VERSION.SDK_INT >= 31) setInteger(MediaFormat.KEY_VIDEO_QP_MAX, quality.maxQp)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 4)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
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
            val scene = BokehScene(config, WIDTH, height, photo, quality.grain)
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
            writer.drain(untilEnd = true)
            check(writer.samples == count) { "Encoded ${writer.samples} of $count frames" }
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

        fun drain(untilEnd: Boolean) {
            val giveUpAt = System.nanoTime() + 15_000_000_000L
            while (true) {
                val index = codec.dequeueOutputBuffer(info, if (untilEnd) TIMEOUT_US else 0)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                    }
                    index >= 0 -> {
                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (!isConfig && info.size > 0) {
                            muxer.writeSampleData(track, codec.getOutputBuffer(index)!!, info)
                            samples++
                        }
                        codec.releaseOutputBuffer(index, false)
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
