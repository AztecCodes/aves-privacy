package deckers.thibault.aves.metadata

import deckers.thibault.aves.metadata.Metadata.TYPE_C2PA
import deckers.thibault.aves.metadata.Metadata.TYPE_EXIF
import deckers.thibault.aves.metadata.Metadata.TYPE_XMP
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

// Cleans MP4, HEIC and AVIF files. Metadata is overwritten in place instead of being cut,
// so that sizes and offsets stay valid, and large videos do not need to be copied.
// For videos, Exif stands for all metadata but XMP and C2PA, as they do not have Exif.
// All edits are computed before writing, so that a file with an unexpected structure is left untouched.
// shortcut: subtitle tracks are kept, though DJI drones write coordinates there, remove them when drone videos matter
class IsoBmffCleaner(
    private val input: FileChannel,
    // range of the file within the channel
    private val base: Long,
    private val limit: Long,
    types: Set<String>,
    private val keepDate: Boolean,
) {
    private class Box(val type: String, val start: Long, val content: Long, val end: Long)

    // bytes to write, followed by zeros
    private class Edit(val offset: Long, val length: Long, val bytes: ByteArray)

    private val removeExif = types.contains(TYPE_EXIF)
    private val removeXmp = types.contains(TYPE_XMP)
    private val removeC2pa = types.contains(TYPE_C2PA)
    private val edits = ArrayList<Edit>()

    // returns the offset following the last valid box
    fun cleanVideo(output: FileChannel, isWholeFile: Boolean): Long {
        val boxes = readBoxes(base, limit)
        val end = boxes.lastOrNull()?.end ?: base
        if (isWholeFile) checkComplete(boxes, end)

        val isFragmented = boxes.any { it.type == "moof" }
        boxes.forEach {
            when (it.type) {
                in VIDEO_BOXES -> {}
                "moov" -> editMovie(it, isFragmented)
                "uuid" -> editUuid(it)
                else -> if (removeExif) blank(it)
            }
        }
        write(output)
        return end
    }

    // The channel may be truncated, when removing the video of a motion photo.
    fun cleanImage(output: FileChannel) {
        val boxes = readBoxes(base, limit)
        checkComplete(boxes, boxes.lastOrNull()?.end ?: base)

        // the video is in its own box, or directly follows the image
        val videoStart = boxes.drop(1).firstOrNull { it.type == "mpvd" || it.type == "ftyp" }?.start
        var keptEnd = base
        boxes.forEach {
            // XMP describes the video, which is useless but still readable without it
            if (removeXmp && videoStart != null && it.start >= videoStart) {
                blank(it)
                return@forEach
            }
            when (it.type) {
                in VIDEO_BOXES -> {}
                "meta" -> editItems(it)
                "moov" -> editMovie(it, isFragmented = false)
                "uuid" -> editUuid(it)
                "mpvd" -> {
                    // the date of the image is enough
                    val types = setOfNotNull(if (removeExif) TYPE_EXIF else null, if (removeC2pa) TYPE_C2PA else null)
                    val video = IsoBmffCleaner(input, it.content, it.end, types, keepDate = false)
                    video.cleanVideo(output, isWholeFile = false)
                }
                // Samsung trailer, also describing the video if any
                "sefd" -> if (removeExif && videoStart == null) blank(it)
                else -> if (removeExif) blank(it)
            }
            keptEnd = it.end
        }
        write(output)
        if (keptEnd < limit) output.truncate(keptEnd)
    }

    private fun checkComplete(boxes: List<Box>, end: Long) {
        if (boxes.firstOrNull()?.type != "ftyp") throw IOException("missing file type box")
        if (end < limit && (limit - end > READ_SIZE_MAX || read(end, limit).any { it != 0.toByte() })) throw IOException("unexpected data at offset=$end")
    }

    private fun editMovie(movie: Box, isFragmented: Boolean) {
        readBoxes(movie.content, movie.end).forEach {
            when (it.type) {
                "mvhd" -> editDates(it)
                "trak" -> editTrack(it, isFragmented)
                "udta" -> editUserData(it)
                "meta" -> if (removeExif) blank(it)
                "uuid" -> editUuid(it)
            }
        }
    }

    private fun editTrack(track: Box, isFragmented: Boolean) {
        val boxes = readBoxes(track.content, track.end)
        val media = boxes.firstOrNull { it.type == "mdia" }?.let { readBoxes(it.content, it.end) } ?: emptyList()
        val handler = media.firstOrNull { it.type == "hdlr" }
        if (removeExif && handler != null && readType(handler.content + 8) == "meta") {
            // e.g. position throughout the video
            if (isFragmented) throw UnsupportedOperationException("metadata track in fragmented file")
            media.firstOrNull { it.type == "minf" }
                ?.let { info -> readBoxes(info.content, info.end).firstOrNull { it.type == "stbl" } }
                ?.let { editSamples(it) }
            blank(track)
            return
        }

        media.forEach {
            when (it.type) {
                "mdhd" -> editDates(it)
                "udta" -> editUserData(it)
                "meta" -> if (removeExif) blank(it)
            }
        }
        // name, which may be specific to the device
        if (removeExif && handler != null) zero(handler.content + 24, handler.end)

        boxes.forEach {
            when (it.type) {
                "tkhd" -> editDates(it)
                "udta" -> editUserData(it)
                "meta" -> if (removeExif) blank(it)
                "uuid" -> editUuid(it)
            }
        }
    }

    private fun editSamples(table: Box) {
        val boxes = readBoxes(table.content, table.end).associateBy { it.type }
        fun read(type: String) = boxes[type]?.let { ByteBuffer.wrap(read(it.content + 4, it.end)) }

        val sizes = read("stsz") ?: throw IOException("missing sample sizes")
        val chunks = read("stsc") ?: throw IOException("missing sample chunks")
        val largeOffsets = read("co64")
        val offsets = largeOffsets ?: read("stco") ?: throw IOException("missing chunk offsets")

        val fixedSize = sizes.getInt()
        var remainingSamples = sizes.getInt()
        // first chunk and sample count, by run of chunks
        val runs = List(chunks.getInt()) { Pair(chunks.getInt(), chunks.getInt()).also { chunks.getInt() } }
        var run = 0
        for (chunk in 1..offsets.getInt()) {
            val offset = if (largeOffsets != null) offsets.getLong() else offsets.getInt().toLong() and 0xFFFFFFFFL
            while (run + 1 < runs.size && runs[run + 1].first <= chunk) run++
            var length = 0L
            repeat(minOf(runs[run].second, remainingSamples)) {
                length += if (fixedSize != 0) fixedSize else sizes.getInt()
                remainingSamples--
            }
            zero(base + offset, base + offset + length)
        }
        if (remainingSamples > 0) throw IOException("missing $remainingSamples samples")
    }

    private fun editUserData(box: Box) {
        val xmpBoxes = readBoxes(box.content, box.end, isUserData = true).filter { it.type == "XMP_" }
        if (removeExif && (removeXmp || xmpBoxes.isEmpty())) {
            blank(box)
        } else if (removeExif) {
            var start = box.content
            xmpBoxes.forEach {
                blankRange(start, it.start)
                start = it.end
            }
            blankRange(start, box.end)
        } else if (removeXmp) {
            xmpBoxes.forEach { blank(it) }
        }
    }

    private fun editUuid(box: Box) {
        val uuid = read(box.content, minOf(box.end, box.content + 16)).joinToString("") { "%02x".format(it) }
        val isRemovable = when (uuid) {
            UUID_XMP -> removeXmp
            UUID_C2PA -> removeC2pa
            // required to render 360° videos
            UUID_SPHERICAL -> false
            else -> removeExif
        }
        if (isRemovable) blank(box)
    }

    // creation and modification dates in UTC, following version and flags
    private fun editDates(box: Box) {
        if (!removeExif) return
        val dates = box.content + 4
        val length = if (read(box.content, box.content + 1)[0] == 1.toByte()) 8 else 4
        zero(if (keepDate) dates + length else dates, dates + 2 * length)
    }

    // cf HEIF specification (ISO/IEC 23008-12), and ISOBMFF (ISO/IEC 14496-12) for `iinf` and `iloc`
    private fun editItems(meta: Box) {
        val boxes = readBoxes(meta.content + 4, meta.end)
        boxes.filter { it.type == "uuid" }.forEach { editUuid(it) }

        val info = boxes.firstOrNull { it.type == "iinf" } ?: return
        val infoVersion = read(info.content, info.content + 1)[0].toInt()
        val exifIds = HashSet<Int>()
        val xmpIds = HashSet<Int>()
        readBoxes(info.content + if (infoVersion == 0) 6 else 8, info.end).forEach { entry ->
            val data = ByteBuffer.wrap(read(entry.content, entry.end))
            val version = data.get().toInt()
            if (entry.type != "infe" || version < 2) throw UnsupportedOperationException("unexpected item info type=${entry.type} version=$version")
            data.position(4)
            val id = if (version == 2) data.u16() else data.getInt()
            data.getShort() // protection
            val type = data.string(4)
            if (type == "Exif" && removeExif) exifIds.add(id)
            // item name, then content type
            if (type == "mime" && removeXmp && data.string(data.remaining()).split('\u0000').getOrNull(1) == "application/rdf+xml") xmpIds.add(id)
        }
        if (exifIds.isEmpty() && xmpIds.isEmpty()) return

        val location = boxes.firstOrNull { it.type == "iloc" } ?: throw IOException("missing item locations")
        val itemData = boxes.firstOrNull { it.type == "idat" }
        val data = ByteBuffer.wrap(read(location.content, location.end))
        val version = data.get().toInt()
        data.position(4)
        val sizes = data.u16()
        fun number(shift: Int): Long = when (val length = (sizes shr shift) and 0xF) {
            0 -> 0
            4 -> data.getInt().toLong() and 0xFFFFFFFFL
            8 -> data.getLong()
            else -> throw IOException("invalid number length=$length")
        }

        val ranges = HashMap<Int, List<LongRange>>()
        repeat(if (version < 2) data.u16() else data.getInt()) {
            val id = if (version < 2) data.u16() else data.getInt()
            val method = if (version > 0) data.u16() and 0xF else 0
            data.getShort() // data reference
            val itemBase = number(4)
            val extents = List(data.u16()) {
                if (version > 0) number(0) // index
                val offset = itemBase + number(12)
                Pair(offset, number(8))
            }
            if (exifIds.contains(id) || xmpIds.contains(id)) {
                val origin = when (method) {
                    0 -> base
                    1 -> itemData?.content ?: throw IOException("missing item data")
                    else -> throw UnsupportedOperationException("item construction method=$method")
                }
                if (extents.any { it.second == 0L }) throw UnsupportedOperationException("item without length")
                ranges[id] = extents.map { origin + it.first..<origin + it.first + it.second }
            }
        }
        if (!ranges.keys.containsAll(exifIds + xmpIds)) throw IOException("missing item location")

        ranges.forEach { [id, extents] ->
            extents.forEach { zero(it.first, it.last + 1) }
            if (exifIds.contains(id)) {
                val bytes = extents.map { read(it.first, it.last + 1) }.reduce { a, b -> a + b }
                // offset to the TIFF header, usually skipping an identifier
                val tiffStart = 4 + ByteBuffer.wrap(bytes).getInt().toLong()
                if (tiffStart !in 4..bytes.size) throw IOException("invalid Exif offset=$tiffStart")
                val exif = MinimalExif.fromTiff(bytes.copyOfRange(tiffStart.toInt(), bytes.size), keepDate) ?: EMPTY_TIFF
                // the identifier is optional, but expected by the platform
                val replacement = byteArrayOf(0, 0, 0, EXIF_ID.size.toByte()) + EXIF_ID + exif
                val first = extents.first()
                if (first.last + 1 - first.first < replacement.size) throw IOException("not enough space for Exif")
                edits.add(Edit(first.first, replacement.size.toLong(), replacement))
            } else {
                // keep it valid, if possible
                val first = extents.first()
                val length = (first.last + 1 - first.first).toInt()
                if (extents.size == 1 && length >= EMPTY_XMP.length) edits.add(Edit(first.first, length.toLong(), EMPTY_XMP.padEnd(length).toByteArray()))
            }
        }
    }

    // `isUserData`: accept any type, and ignore trailing data
    private fun readBoxes(start: Long, end: Long, isUserData: Boolean = false): List<Box> {
        val boxes = ArrayList<Box>()
        var i = start
        while (i + 8 <= end) {
            val header = ByteBuffer.wrap(read(i, minOf(i + 16, end)))
            val size32 = header.getInt().toLong() and 0xFFFFFFFFL
            val type = header.string(4)
            if (!isUserData && !type.all { it.isLetterOrDigit() || it == ' ' || it == '_' }) break
            var content = i + 8
            val boxSize = when (size32) {
                0L -> end - i
                1L -> {
                    if (header.remaining() < 8) break
                    content += 8
                    header.getLong()
                }

                else -> size32
            }
            if (boxSize < content - i || boxSize > end - i) break
            i += boxSize
            boxes.add(Box(type, i - boxSize, content, i))
        }
        return boxes
    }

    private fun blank(box: Box) {
        edits.add(Edit(box.start + 4, 4, "free".toByteArray()))
        zero(box.content, box.end)
    }

    // replaces a range by a single box
    private fun blankRange(start: Long, end: Long) {
        if (end - start < 8) return zero(start, end)
        edits.add(Edit(start, end - start, ByteBuffer.allocate(8).putInt((end - start).toInt()).put("free".toByteArray()).array()))
    }

    private fun zero(start: Long, end: Long) {
        if (start < base || end > limit) throw IOException("invalid range start=$start end=$end")
        if (end > start) edits.add(Edit(start, end - start, ByteArray(0)))
    }

    private fun readType(offset: Long) = String(read(offset, offset + 4), Charsets.ISO_8859_1)

    private fun read(start: Long, end: Long): ByteArray {
        if (start < base || end > limit || end - start !in 0..READ_SIZE_MAX) throw IOException("invalid range start=$start end=$end")
        val buffer = ByteBuffer.allocate((end - start).toInt())
        while (buffer.hasRemaining()) {
            if (input.read(buffer, start + buffer.position()) < 0) throw EOFException()
        }
        return buffer.array()
    }

    private fun write(output: FileChannel) {
        edits.forEach { edit ->
            var i = 0L
            while (i < edit.length) {
                val bytes = if (i == 0L && edit.bytes.isNotEmpty()) edit.bytes else ByteArray(minOf(edit.length - i, DEFAULT_BUFFER_SIZE.toLong()).toInt())
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) output.write(buffer, edit.offset + i + buffer.position())
                i += bytes.size
            }
        }
    }

    private fun ByteBuffer.u16() = getShort().toInt() and 0xFFFF

    private fun ByteBuffer.string(length: Int) = String(ByteArray(length).also { get(it) }, Charsets.ISO_8859_1)

    companion object {
        private const val READ_SIZE_MAX = 64L * (1 shl 20) // MiB

        // top level boxes describing or holding media
        private val VIDEO_BOXES = setOf("ftyp", "styp", "mdat", "free", "skip", "wide", "pdin", "moof", "sidx", "ssix", "mfra")

        private val EXIF_ID = "Exif\u0000\u0000".toByteArray()
        private val EMPTY_TIFF = "MM\u0000*\u0000\u0000\u0000\u0008\u0000\u0000\u0000\u0000\u0000\u0000".toByteArray()
        private const val EMPTY_XMP = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\"/></x:xmpmeta>"

        private const val UUID_C2PA = "d8fec3d61b0e483c92975828877ec481"
        private const val UUID_SPHERICAL = "ffcc8263f8554a938814587a02521fdd"
        private const val UUID_XMP = "be7acfcb97a942e89c71999491e3afac"
    }
}
