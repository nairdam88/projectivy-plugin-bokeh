package tv.projectivy.plugin.wallpaperprovider.bokeh

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.InputStream
import kotlin.math.max

/**
 * Photos used as backgrounds. A chosen photo is copied into the app as a 1080p 16:9 picture, so the
 * look keeps working when the original is moved or access is withdrawn. Nothing leaves the device.
 */
object Photos {
    class Entry(val uri: Uri, val name: String, val key: String)

    private const val WIDTH = 1920
    private const val HEIGHT = 1080
    private const val KEEP = 12
    private const val MAX_PIXELS = 16_000_000L
    private val NAME = Regex("[0-9a-f]{1,24}\\.jpg")

    val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE
    fun allowed(context: Context) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private const val ASSETS = "/android_asset/"

    /** Photos packed into the app. */
    fun builtIn(context: Context): List<Entry> = context.assets.list("photos").orEmpty().sorted().mapIndexed { i, name ->
        Entry(Uri.Builder().scheme("file").path(ASSETS + "photos/" + name).build(), name.removeSuffix(".jpg"), "a55e7%x.jpg".format(i))
    }

    /** Built-in ones first, then the device's, newest first; small pictures such as icons are left out. */
    fun list(context: Context): List<Entry> = builtIn(context) + if (allowed(context)) onDevice(context) else emptyList()

    private fun onDevice(context: Context): List<Entry> {
        val table = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val columns = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.DATE_MODIFIED)
        val found = mutableListOf<Entry>()
        context.contentResolver.query(
            table, columns, MediaStore.Images.Media.WIDTH + ">=800", null, MediaStore.Images.Media.DATE_MODIFIED + " DESC"
        )?.use {
            while (it.moveToNext() && found.size < 200) {
                val id = it.getLong(0)
                // The "e" tells these apart from copies made before 1.9, which could be sideways
                found += Entry(ContentUris.withAppendedId(table, id), it.getString(1) ?: "Photo", "e%x%x.jpg".format(id, it.getLong(2)))
            }
        }
        return found
    }

    private fun directory(context: Context) = File(context.filesDir, "photos").apply { mkdirs() }
    fun isName(name: String) = NAME.matches(name)

    fun thumbnail(context: Context, entry: Entry): Bitmap? = decode(context, entry.uri, 256, 144)

    /** Copies the photo into the app and returns the name to put in the config, or null if it can't be read. */
    fun import(context: Context, entry: Entry): String? {
        val target = File(directory(context), entry.key)
        if (!target.isFile) {
            val picture = decode(context, entry.uri, WIDTH, HEIGHT) ?: return null
            val temporary = File(directory(context), entry.key + ".tmp")
            val written = temporary.outputStream().use { picture.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            if (!written || !temporary.renameTo(target)) { // storage full
                temporary.delete()
                return null
            }
            val used = Prefs.load(context).photo
            directory(context).listFiles().orEmpty().sortedByDescending { it.lastModified() }.drop(KEEP)
                .filter { it.name != used }.forEach { it.delete() }
        }
        return entry.key
    }

    fun load(context: Context, name: String, halfSize: Boolean = false): Bitmap? {
        if (!isName(name)) return null
        val options = BitmapFactory.Options().apply { if (halfSize) inSampleSize = 2 }
        return BitmapFactory.decodeFile(File(directory(context), name).path, options)
    }

    fun colors(picture: Bitmap): Pair<Int, Int> {
        val small = cover(picture, 96, 54)
        val pixels = IntArray(96 * 54)
        small.getPixels(pixels, 0, 96, 0, 0, 96, 54)
        return PhotoColors.pick(pixels)
    }

    private fun decode(context: Context, uri: Uri, width: Int, height: Int): Bitmap? = try {
        val asset = uri.path?.takeIf { it.startsWith(ASSETS) }?.removePrefix(ASSETS)
        fun open() = if (asset != null) context.assets.open(asset) else context.contentResolver.openInputStream(uri)
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open()?.use { BitmapFactory.decodeStream(it, null, size) }
        val degrees = runCatching { open()?.use { rotation(it) } }.getOrNull() ?: 0 // not every format can hold it
        val across = if (degrees % 180 == 0) size.outWidth else size.outHeight
        val down = if (degrees % 180 == 0) size.outHeight else size.outWidth
        val options = BitmapFactory.Options().apply { inSampleSize = 1 }
        fun half() = options.inSampleSize * 2
        // The second rule is for panoramas: their short side alone would keep them at full size
        while (across / half() >= width && down / half() >= height || across.toLong() * down / options.inSampleSize / options.inSampleSize > MAX_PIXELS) {
            options.inSampleSize *= 2
        }
        open()?.use { BitmapFactory.decodeStream(it, null, options) }?.let { cover(turn(it, degrees), width, height) }
    } catch (e: Exception) {
        Log.w("Bokeh", "Can't read $uri", e)
        null
    } catch (e: OutOfMemoryError) {
        Log.w("Bokeh", "Too large: $uri", e)
        null
    }

    /** Phones store photos as the sensor saw them, with a note on how to hold them. BitmapFactory ignores it. */
    private fun rotation(stream: InputStream) = when (ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0)) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90
        ExifInterface.ORIENTATION_ROTATE_180 -> 180
        ExifInterface.ORIENTATION_ROTATE_270 -> 270
        else -> 0
    }

    private fun turn(source: Bitmap, degrees: Int) = if (degrees == 0) source else
        Bitmap.createBitmap(source, 0, 0, source.width, source.height, Matrix().apply { setRotate(degrees.toFloat()) }, true)

    /** Scales in halves (no shimmer) and crops to the middle. */
    private fun cover(source: Bitmap, width: Int, height: Int): Bitmap {
        var from = source
        while (from.width >= width * 2 && from.height >= height * 2) from = Bitmap.createScaledBitmap(from, from.width / 2, from.height / 2, true)
        val scale = max(width.toFloat() / from.width, height.toFloat() / from.height)
        val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(result).drawBitmap(from, Matrix().apply {
            setScale(scale, scale)
            postTranslate((width - from.width * scale) / 2, (height - from.height * scale) / 2)
        }, Paint(Paint.FILTER_BITMAP_FLAG))
        return result
    }
}
