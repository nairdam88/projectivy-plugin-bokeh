package tv.projectivy.plugin.wallpaperprovider.bokeh

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile

/** Stores H.264 frames of equal duration as an MP4 file. Like [H264Encoder], it uses nothing of the device's own video code. */
internal class Mp4Writer(private val file: File, private val width: Int, private val height: Int, private val fps: Int, private val sps: ByteArray, private val pps: ByteArray) : Closeable {
    private val out = DataOutputStream(BufferedOutputStream(file.outputStream(), 1 shl 16))
    private val sizes = ArrayList<Int>()
    private val keys = ArrayList<Int>()
    private var length = 0L

    init {
        out.write(box("ftyp") { text("isom"); writeInt(0x200); text("isom"); text("iso2"); text("avc1"); text("mp41") })
        out.writeInt(0) // the length follows at the end
        out.writeBytes("mdat")
    }

    fun frame(slices: List<ByteArray>, key: Boolean) {
        slices.forEach { out.write(it) }
        val size = slices.sumOf { it.size }
        sizes += size
        length += size
        if (key) keys += sizes.size
    }

    /** Without this the file can't be played. */
    fun finish() {
        val frames = sizes.size
        out.write(box("moov") {
            write(box("mvhd") {
                writeInt(0); writeInt(0); writeInt(0); writeInt(fps); writeInt(frames)
                writeInt(0x10000); writeShort(0x100); write(ByteArray(10)); matrix(); write(ByteArray(24)); writeInt(2)
            })
            write(box("trak") {
                write(box("tkhd") {
                    writeInt(3); writeInt(0); writeInt(0); writeInt(1); writeInt(0); writeInt(frames)
                    write(ByteArray(16)); matrix(); writeInt(width shl 16); writeInt(height shl 16)
                })
                write(box("mdia") {
                    write(box("mdhd") { writeInt(0); writeInt(0); writeInt(0); writeInt(fps); writeInt(frames); writeShort(0x55C4); writeShort(0) })
                    write(box("hdlr") { writeInt(0); writeInt(0); text("vide"); write(ByteArray(12)); text("Video"); writeByte(0) })
                    write(box("minf") {
                        write(box("vmhd") { writeInt(1); writeLong(0) })
                        write(box("dinf") { write(box("dref") { writeInt(0); writeInt(1); write(box("url ") { writeInt(1) }) }) })
                        write(box("stbl") { tables() })
                    })
                })
            })
        })
        out.flush()
        RandomAccessFile(file, "rw").use { it.seek(FTYP); it.writeInt((length + 8).toInt()) }
    }

    private fun DataOutputStream.tables() {
        write(box("stsd") {
            writeInt(0); writeInt(1)
            write(box("avc1") {
                write(ByteArray(6)); writeShort(1); write(ByteArray(16))
                writeShort(width); writeShort(height); writeInt(72 shl 16); writeInt(72 shl 16)
                writeInt(0); writeShort(1); write(ByteArray(32)); writeShort(24); writeShort(-1)
                write(box("avcC") {
                    writeByte(1); write(sps, 1, 3); writeByte(0xFF)     // lengths take 4 bytes
                    writeByte(0xE1); writeShort(sps.size); write(sps)
                    writeByte(1); writeShort(pps.size); write(pps)
                })
            })
        })
        write(box("stts") { writeInt(0); writeInt(1); writeInt(sizes.size); writeInt(1) })
        write(box("stss") { writeInt(0); writeInt(keys.size); keys.forEach { writeInt(it) } })
        write(box("stsc") { writeInt(0); writeInt(1); writeInt(1); writeInt(sizes.size); writeInt(1) })
        write(box("stsz") { writeInt(0); writeInt(0); writeInt(sizes.size); sizes.forEach { writeInt(it) } })
        write(box("stco") { writeInt(0); writeInt(1); writeInt(FTYP.toInt() + 8) })
    }

    override fun close() = out.close()

    private fun box(type: String, body: DataOutputStream.() -> Unit): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).run { writeInt(0); text(type); body() }
        return bytes.toByteArray().also { for (i in 0..3) it[i] = (it.size shr (24 - 8 * i)).toByte() }
    }

    private fun DataOutputStream.text(value: String) = writeBytes(value)
    private fun DataOutputStream.matrix() = intArrayOf(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000).forEach { writeInt(it) }

    private companion object { const val FTYP = 32L }
}
