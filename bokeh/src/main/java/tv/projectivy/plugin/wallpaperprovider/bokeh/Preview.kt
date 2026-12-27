package tv.projectivy.plugin.wallpaperprovider.bokeh

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.opengl.GLSurfaceView
import android.os.SystemClock
import android.util.Log
import android.view.View
import kotlin.concurrent.thread
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/** The live picture behind the settings. */
internal interface Preview {
    val view: View
    var config: BokehConfig
    /** False makes it stand still, to leave the power to the renderer. */
    var running: Boolean
    fun onResume()
    fun onPause()

    companion object {
        private const val PERIOD = Motion.SECONDS * 1000L
        fun position() = (SystemClock.uptimeMillis() % PERIOD) / PERIOD.toFloat()
    }
}

/** Drawn by the same code that renders the video. Calls [onFailure] if the GPU can't do it. */
internal class GpuPreview(context: Context, @Volatile override var config: BokehConfig, private val onFailure: () -> Unit) : Preview, GLSurfaceView.Renderer {
    private val app = context.applicationContext
    private var scene: BokehScene? = null
    private var shown: BokehConfig? = null
    private var photo: Bitmap? = null
    private var photoName = ""
    private var width = 0
    private var height = 0
    private var failed = false

    override val view = GLSurfaceView(context).apply {
        setEGLContextClientVersion(3)
        holder.setFixedSize(640, 360)
        setRenderer(this@GpuPreview)
        isFocusable = false
    }

    override var running = true
        set(value) {
            field = value
            view.renderMode = if (value) GLSurfaceView.RENDERMODE_CONTINUOUSLY else GLSurfaceView.RENDERMODE_WHEN_DIRTY
        }

    override fun onResume() = view.onResume()
    override fun onPause() = view.onPause()

    override fun onSurfaceCreated(gl: GL10?, eglConfig: EGLConfig?) { scene = null }
    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        scene?.release(); scene = null
        width = w; height = h
    }

    override fun onDrawFrame(gl: GL10?) {
        if (failed) return
        try {
            val wanted = config
            if (scene == null || shown != wanted) {
                scene?.release()
                scene = null
                if (photoName != wanted.photo) { photo = Photos.load(app, wanted.photo, halfSize = true); photoName = wanted.photo }
                scene = BokehScene(wanted, width, height, photo)
                shown = wanted
            }
            scene?.draw(Preview.position())
        } catch (e: Throwable) {
            Log.w("Bokeh", "No preview by the GPU", e)
            failed = true
            onFailure()
        }
    }

    companion object {
        fun isSupported(context: Context) =
            context.getSystemService(ActivityManager::class.java).deviceConfigurationInfo.reqGlEsVersion >= 0x30000
    }
}

/** For devices whose GPU can't draw the scene: smaller, but it looks the same. */
internal class SoftwarePreview(context: Context, @Volatile override var config: BokehConfig) : Preview {
    private val app = context.applicationContext
    private val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
    private var drawer: Drawer? = null
    private var resumed = false

    @SuppressLint("ViewConstructor")
    private inner class Screen(context: Context) : View(context) {
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val area = Rect()
        override fun onDraw(canvas: Canvas) {
            area.set(0, 0, width, height)
            canvas.drawBitmap(bitmap, null, area, paint)
        }
    }

    override val view: View = Screen(context)

    override var running = true
        set(value) { field = value; update() }

    override fun onResume() { resumed = true; update() }
    override fun onPause() { resumed = false; update() }

    private fun update() {
        val wanted = resumed && running
        if (wanted == (drawer != null)) return
        drawer?.stopped = true
        drawer = if (wanted) Drawer() else null
    }

    private inner class Drawer {
        @Volatile var stopped = false

        init { thread(name = "Bokeh preview") { run() } }

        private fun run() {
            var scene: SoftwareScene? = null
            var strip: SoftwareScene.Strip? = null
            var shown: BokehConfig? = null
            while (!stopped) {
                val started = SystemClock.uptimeMillis()
                val wanted = config
                if (scene == null || shown != wanted) {
                    val photo = Photos.load(app, wanted.photo, halfSize = true)?.let { LoopEncoder.picture(it) }
                    scene = SoftwareScene(wanted, WIDTH, HEIGHT, photo, 1f)
                    strip = scene.Strip(HEIGHT)
                    shown = wanted
                }
                val colors = IntArray(WIDTH * HEIGHT)
                scene.prepare(Preview.position())
                scene.rows(0, strip!!)
                for (row in 0 until HEIGHT) scene.colors(strip, row, 0, colors, row * WIDTH)
                view.post {
                    bitmap.setPixels(colors, 0, WIDTH, 0, 0, WIDTH, HEIGHT)
                    view.invalidate()
                }
                SystemClock.sleep((40 - (SystemClock.uptimeMillis() - started)).coerceAtLeast(5))
            }
        }
    }

    private companion object {
        const val WIDTH = 320
        const val HEIGHT = 180
    }
}
