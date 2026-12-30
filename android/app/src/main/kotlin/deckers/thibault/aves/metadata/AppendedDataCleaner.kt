package deckers.thibault.aves.metadata

import deckers.thibault.aves.metadata.Metadata.TYPE_COMMENT
import deckers.thibault.aves.metadata.Metadata.TYPE_EXIF
import deckers.thibault.aves.metadata.Metadata.TYPE_IPTC
import deckers.thibault.aves.metadata.Metadata.TYPE_PHOTOSHOP_IRB
import deckers.thibault.aves.metadata.Metadata.TYPE_XMP
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

// JPEG files may hold more after the main image: HDR gain map, preview, motion photo video, maker data.
// Metadata is overwritten with zeros instead of being cut, so that sizes and offsets stay valid.
object AppendedDataCleaner {
    private const val EXIF_ID = "Exif\u0000"
    private const val XMP_ID = "http://ns.adobe.com/x"

    // parameters required to render the HDR gain map
    private const val GAIN_MAP_XMP = "hdr-gain-map"

    private val MP4_CONTAINERS = setOf("moov", "trak", "mdia")
    private val MP4_METADATA = setOf("meta", "udta", "uuid")
    private val MP4_DATED_HEADERS = setOf("mvhd", "tkhd", "mdhd")

    // shortcut: maker data around a kept video (e.g. Samsung trailer) is not cleaned, parse it when removing Exif but not XMP matters there
    fun clean(file: File, types: Set<String>) {
        RandomAccessFile(file, "rw").use { raf ->
            val channel = raf.channel
            val buffer = channel.map(FileChannel.MapMode.READ_WRITE, 0, channel.size())
            val size = buffer.limit()
            // end of the main image, or of the last image following it
            var imageEnd = findJpegEnd(buffer, 0) { _, _, _ -> } ?: return
            var i = imageEnd
            while (i < size) {
                val jpegEnd = findJpegEnd(buffer, i) { _, _, _ -> }
                if (jpegEnd != null) {
                    findJpegEnd(buffer, i) { marker, start, end ->
                        if (isRemovable(buffer, marker, start, end, types)) buffer.zero(start, end)
                    }
                    imageEnd = jpegEnd
                    i = jpegEnd
                } else if (types.contains(TYPE_XMP) && buffer.get(i) != 0.toByte()) {
                    // XMP describes what follows, which is useless but still readable without it
                    break
                } else if (types.contains(TYPE_EXIF) && i + 8 <= size && buffer.ascii(i + 4, 4) == "ftyp") {
                    i = cleanMp4(buffer, i, size)
                } else {
                    i++
                }
            }
            buffer.force()
            if (types.contains(TYPE_XMP)) channel.truncate(imageEnd.toLong())
        }
    }

    // returns the offset following the JPEG image at the specified offset, `null` if there is no complete image
    private fun findJpegEnd(buffer: ByteBuffer, offset: Int, onSegment: (marker: Int, start: Int, end: Int) -> Unit): Int? {
        val size = buffer.limit()
        if (offset + 4 > size || buffer.u8(offset) != 0xFF || buffer.u8(offset + 1) != 0xD8 || buffer.u8(offset + 2) != 0xFF) return null

        var i = offset + 2
        while (i + 1 < size) {
            if (buffer.u8(i) != 0xFF) return null
            val marker = buffer.u8(i + 1)
            when (marker) {
                0xFF -> i++ // fill byte
                0xD9 -> return i + 2
                0x01, in 0xD0..0xD7 -> i += 2
                else -> {
                    if (i + 4 > size) return null
                    val end = i + 2 + buffer.u16(i + 2)
                    if (end < i + 4 || end > size) return null
                    onSegment(marker, i + 4, end)
                    i = end
                    if (marker == 0xDA) {
                        // skip image data, up to the next marker which is neither an escaped byte nor a restart
                        while (i + 1 < size && (buffer.u8(i) != 0xFF || buffer.u8(i + 1).let { it == 0 || it in 0xD0..0xD7 })) i++
                    }
                }
            }
        }
        return null
    }

    private fun isRemovable(buffer: ByteBuffer, marker: Int, start: Int, end: Int, types: Set<String>): Boolean {
        fun startsWith(id: String) = end - start >= id.length && buffer.ascii(start, id.length) == id
        return when (marker) {
            0xE1 -> (types.contains(TYPE_EXIF) && startsWith(EXIF_ID)) ||
                    (types.contains(TYPE_XMP) && startsWith(XMP_ID) && !buffer.ascii(start, end - start).contains(GAIN_MAP_XMP))

            0xED -> types.contains(TYPE_IPTC) || types.contains(TYPE_PHOTOSHOP_IRB)
            0xFE -> types.contains(TYPE_COMMENT)
            else -> false
        }
    }

    // returns the offset following the last valid box
    private fun cleanMp4(buffer: ByteBuffer, start: Int, end: Int): Int {
        var i = start
        while (i + 8 <= end) {
            val type = buffer.ascii(i + 4, 4)
            if (!type.all { it.isLetterOrDigit() || it == ' ' }) break
            var header = 8
            val boxSize = when (val size32 = buffer.getInt(i).toLong() and 0xFFFFFFFFL) {
                0L -> (end - i).toLong()
                1L -> {
                    header = 16
                    if (i + header > end) break
                    buffer.getLong(i + 8)
                }

                else -> size32
            }
            if (boxSize < header || boxSize > end - i) break

            val boxEnd = i + boxSize.toInt()
            val content = i + header
            when (type) {
                in MP4_CONTAINERS -> cleanMp4(buffer, content, boxEnd)
                in MP4_METADATA -> {
                    "free".forEachIndexed { index, c -> buffer.put(i + 4 + index, c.code.toByte()) }
                    buffer.zero(content, boxEnd)
                }

                in MP4_DATED_HEADERS -> {
                    // creation and modification dates, in UTC, following version and flags
                    val dates = content + 4
                    val length = if (content < boxEnd && buffer.u8(content) == 1) 16 else 8
                    if (dates + length <= boxEnd) buffer.zero(dates, dates + length)
                }
            }
            i = boxEnd
        }
        // always move forward
        return maxOf(i, start + 1)
    }

    private fun ByteBuffer.u8(index: Int) = get(index).toInt() and 0xFF

    private fun ByteBuffer.u16(index: Int) = (u8(index) shl 8) or u8(index + 1)

    private fun ByteBuffer.ascii(index: Int, length: Int) = String(CharArray(length) { u8(index + it).toChar() })

    private fun ByteBuffer.zero(start: Int, end: Int) {
        for (i in start..<end) put(i, 0)
    }
}
