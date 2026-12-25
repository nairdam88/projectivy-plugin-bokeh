package tv.projectivy.plugin.wallpaperprovider.bokeh

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Makes a single-track MP4 play its content many times over without storing it more than once:
 * the sample tables are repeated and keep pointing at the same data. The launcher pauses for about
 * a second when it restarts a video, so a long running time makes that rare.
 */
object Mp4Repeater {
    private class Box(val type: String, val body: ByteArray)

    fun repeat(file: File, times: Int) = RandomAccessFile(file, "rw").use { f ->
        var position = 0L
        var moovAt = -1L
        var moovSize = 0L
        while (position + 8 <= f.length()) {
            f.seek(position)
            val small = f.readInt().toLong() and 0xFFFFFFFFL
            val type = ByteArray(4).also { f.readFully(it) }.toString(Charsets.ISO_8859_1)
            val size = when (small) { 0L -> f.length() - position; 1L -> f.readLong(); else -> small }
            check(size >= 8) { "Broken box $type" }
            if (type == "moov") { moovAt = position; moovSize = size }
            position += size
        }
        check(moovAt >= 0) { "No moov box" }
        val body = ByteArray((moovSize - 8).toInt())
        f.seek(moovAt + 8)
        f.readFully(body)
        val moov = box("moov", container(body, times))
        if (moovAt + moovSize == f.length()) {
            f.setLength(moovAt)
        } else {
            f.seek(moovAt + 4)      // leave a hole, so the data offsets stay valid
            f.write("free".toByteArray())
        }
        f.seek(f.length())
        f.write(moov)
    }

    private fun parse(bytes: ByteArray): List<Box> = buildList {
        val b = ByteBuffer.wrap(bytes)
        while (b.remaining() >= 8) {
            val size = b.getInt()
            val type = ByteArray(4).also { b.get(it) }.toString(Charsets.ISO_8859_1)
            check(size >= 8 && size - 8 <= b.remaining()) { "Broken box $type" }
            add(Box(type, ByteArray(size - 8).also { b.get(it) }))
        }
    }

    private fun box(type: String, body: ByteArray): ByteArray =
        ByteBuffer.allocate(body.size + 8).putInt(body.size + 8).put(type.toByteArray(Charsets.ISO_8859_1)).put(body).array()

    private fun container(body: ByteArray, times: Int): ByteArray {
        val children = parse(body)
        check(children.count { it.type == "trak" } <= 1) { "More than one track" }
        val samples = children.firstOrNull { it.type == "stsz" }?.let { ByteBuffer.wrap(it.body).getInt(8) } ?: 0
        val chunks = children.firstOrNull { it.type == "stco" || it.type == "co64" }?.let { ByteBuffer.wrap(it.body).getInt(4) } ?: 0
        val out = ByteArrayOutputStream()
        for (c in children) {
            val new = when (c.type) {
                "trak", "mdia", "minf", "stbl" -> container(c.body, times)
                "mvhd", "mdhd" -> duration(c.body, times, 16, 24)
                "tkhd" -> duration(c.body, times, 20, 28)
                "stts", "ctts" -> table(c.body, times, 8)
                "stco" -> table(c.body, times, 4)
                "co64" -> table(c.body, times, 8)
                "stss" -> table(c.body, times, 4, samples)
                "stsc" -> table(c.body, times, 12, chunks)
                "stsz" -> sizes(c.body, times)
                "edts", "sdtp", "sbgp" -> null  // optional, and would no longer fit
                else -> c.body
            }
            if (new != null) out.write(box(c.type, new))
        }
        return out.toByteArray()
    }

    /** Multiplies the duration, whose place depends on the version of the box. */
    private fun duration(body: ByteArray, times: Int, at0: Int, at1: Int): ByteArray = body.copyOf().also {
        val b = ByteBuffer.wrap(it)
        if (it[0].toInt() == 0) b.putInt(at0, b.getInt(at0) * times) else b.putLong(at1, b.getLong(at1) * times)
    }

    /** Repeats the rows of a table; [step] is added to the first column on every round. */
    private fun table(body: ByteArray, times: Int, row: Int, step: Int = 0): ByteArray {
        val count = ByteBuffer.wrap(body).getInt(4)
        val out = ByteArrayOutputStream()
        val data = DataOutputStream(out)
        data.write(body, 0, 4)
        data.writeInt(count * times)
        val rows = body.copyOfRange(8, 8 + count * row)
        val b = ByteBuffer.wrap(rows)
        repeat(times) {
            data.write(rows)
            if (step != 0) for (i in 0 until count) b.putInt(i * row, b.getInt(i * row) + step)
        }
        return out.toByteArray()
    }

    private fun sizes(body: ByteArray, times: Int): ByteArray {
        val b = ByteBuffer.wrap(body)
        val fixed = b.getInt(4)
        val count = b.getInt(8)
        val out = ByteArrayOutputStream()
        val data = DataOutputStream(out)
        data.write(body, 0, 8)
        data.writeInt(count * times)
        if (fixed == 0) repeat(times) { data.write(body, 12, count * 4) }
        return out.toByteArray()
    }
}
