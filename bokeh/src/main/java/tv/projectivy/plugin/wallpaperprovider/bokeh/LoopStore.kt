package tv.projectivy.plugin.wallpaperprovider.bokeh

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import tv.projectivy.plugin.wallpaperprovider.api.WallpaperProviderContract
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Owns the rendered loops and renders at most one at a time. */
object LoopStore {
    private const val KEEP = 2
    private const val REPEATS = 100     // 40 minutes
    private const val FIRST_CALL_MS = 1_500L
    private const val CALL_AGAIN_MS = 6_000L   // the launcher ignores calls less than 5 s apart
    private const val MAX_CALLS = 9
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    /** Called on the main thread: percent 0..100, -1 on failure. */
    var listener: ((Int) -> Unit)? = null

    /** Why the last render failed, to show to the user: there is no other way to hear about it. */
    @Volatile var error = ""
        private set

    /** True from Apply until the launcher has picked up the new loop. */
    @Volatile var pending = false
        private set
    private val jobs = AtomicInteger()
    private val waiting = mutableListOf<() -> Unit>()   // main thread only
    private var settingsVisible = false
    private var calls = 0

    /**
     * The launcher only acts on an update while its home screen is showing; otherwise it brings back
     * the old video and plays that to its end first. So wait until the settings are closed, and
     * repeat the call until the launcher has asked for the loop.
     */
    fun onSettingsVisible(context: Context, visible: Boolean) {
        settingsVisible = visible
        main.removeCallbacksAndMessages(CALL)
        if (visible) return
        val app = context.applicationContext
        if (pending) startCalling(app) else app.stopService(Intent(app, WallpaperProviderService::class.java))
    }

    fun onServed() { pending = false }

    /** Main thread only: calls [action] now, or once nothing is being rendered any more. */
    fun whenIdle(action: () -> Unit) { if (jobs.get() == 0) action() else waiting += action }

    private fun startCalling(app: Context) {
        calls = 0
        main.removeCallbacksAndMessages(CALL)
        main.postAtTime({ call(app) }, CALL, SystemClock.uptimeMillis() + FIRST_CALL_MS)
    }

    private fun call(app: Context) {
        if (!pending || calls++ >= MAX_CALLS) {
            app.stopService(Intent(app, WallpaperProviderService::class.java))
            return
        }
        notifyLauncher(app)
        main.postAtTime({ call(app) }, CALL, SystemClock.uptimeMillis() + CALL_AGAIN_MS)
    }

    private val CALL = Any()

    fun directory(context: Context) = File(context.filesDir, "loops").apply { mkdirs() }
    private fun file(context: Context, config: BokehConfig) = File(directory(context), config.key + ".mp4")

    /** The last look that finished rendering, or null to use the bundled one. */
    fun current(context: Context): Uri? = context.getSharedPreferences("loops", Context.MODE_PRIVATE)
        .getString("current", null)
        ?.takeIf { File(directory(context), it).isFile }
        ?.let { Uri.parse("content://${context.packageName}.loops/$it") }

    fun render(context: Context, config: BokehConfig) {
        val app = context.applicationContext
        jobs.incrementAndGet()
        worker.execute {
            val target = file(app, config)
            val temporary = File(app.cacheDir, "render.mp4")
            try {
                if (!target.isFile) {
                    val started = System.currentTimeMillis()
                    LoopEncoder.encode(config, Photos.load(app, config.photo), temporary) { report(it) }
                    Mp4Repeater.repeat(temporary, REPEATS)
                    check(temporary.renameTo(target)) { "Could not store the loop" }
                    Log.i("Bokeh", "Rendered ${target.name}: ${target.length()} bytes in ${System.currentTimeMillis() - started} ms")
                }
                target.setLastModified(System.currentTimeMillis())
                app.getSharedPreferences("loops", Context.MODE_PRIVATE).edit().putString("current", target.name).commit()
                directory(app).listFiles().orEmpty().sortedByDescending { it.lastModified() }.drop(KEEP).forEach { it.delete() }
                pending = true
                main.post { if (!settingsVisible) startCalling(app) }
                report(100)
            } catch (e: Throwable) {
                Log.e("Bokeh", "Render failed", e)
                error = e.message ?: e.javaClass.simpleName
                report(-1)
            } finally {
                temporary.delete()
                main.post { if (jobs.decrementAndGet() == 0) waiting.toList().also { waiting.clear() }.forEach { it() } }
            }
        }
    }

    private fun report(percent: Int) { main.post { listener?.invoke(percent) } }

    private fun notifyLauncher(context: Context) = context.sendBroadcast(
        Intent(WallpaperProviderContract.ACTION_WALLPAPER_PROVIDER_UPDATED)
            .setPackage("com.spocky.projengmenu")
            .putExtra(WallpaperProviderContract.EXTRA_PROVIDER_ID, context.getString(R.string.plugin_uuid))
            .putExtra(WallpaperProviderContract.EXTRA_UPDATE_REASON, WallpaperProviderContract.UpdateReason.PREFS_CHANGED)
    )
}

/** Read-only access to finished loops, by exact file name. */
class LoopProvider : ContentProvider() {
    override fun onCreate() = true

    private fun find(uri: Uri): File? {
        val name = uri.pathSegments.singleOrNull() ?: return null
        return LoopStore.directory(context!!).listFiles()?.firstOrNull { it.name == name }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read only")
        Log.i("Bokeh", "Opened ${uri.lastPathSegment}")
        return ParcelFileDescriptor.open(find(uri) ?: throw FileNotFoundException(uri.toString()), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri) = "video/mp4"

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor? {
        val file = find(uri) ?: return null
        return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
            .apply { addRow(arrayOf<Any>(file.name, file.length())) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = throw UnsupportedOperationException()
}
