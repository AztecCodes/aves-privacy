package deckers.thibault.aves.metadata

import java.nio.ByteBuffer
import androidx.exifinterface.media.ExifInterfaceFork as ExifInterface

// Exif reduced to what is worth keeping when removing it
class MinimalExif(exif: ExifInterface, keepDate: Boolean) {
    // Orientation is always kept, otherwise the image would be displayed rotated.
    val orientation: Int? = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED)
        .takeIf { it != ExifInterface.ORIENTATION_UNDEFINED && it != ExifInterface.ORIENTATION_NORMAL }

    // shortcut: the date is only read from Exif, read XMP too when items dated by XMP alone matter
    private val dateTags = if (keepDate) {
        listOf(
            ExifInterface.TAG_DATETIME_ORIGINAL to ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
            ExifInterface.TAG_DATETIME_DIGITIZED to ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
            ExifInterface.TAG_DATETIME to ExifInterface.TAG_OFFSET_TIME,
        ).firstOrNull { [dateTag, _] ->
            // ignore blank or zero dates
            exif.getAttribute(dateTag)?.any { it in '1'..'9' } == true
        }
    } else null

    val date: String? = dateTags?.let { exif.getAttribute(it.first) }

    // Without time zone, the Media Store ignores the date when the file is modified more than a day later.
    val timeZone: String? = dateTags?.let { exif.getAttribute(it.second) }?.takeIf { TIME_ZONE_PATTERN.matches(it) }

    private fun toTiff(): ByteArray? {
        // original date and its time zone
        val exifFields = listOfNotNull(date?.let { 0x9003 to it }, timeZone?.let { 0x9011 to it })
            .map { [tag, value] -> tag to value.toByteArray(Charsets.US_ASCII) + 0 }
        val hasExifIfd = exifFields.isNotEmpty()
        if (orientation == null && !hasExifIfd) return null

        val ifd0Count = (if (orientation != null) 1 else 0) + (if (hasExifIfd) 1 else 0)
        val ifd0End = 8 + 2 + 12 * ifd0Count + 4
        val exifIfdEnd = ifd0End + 2 + 12 * exifFields.size + 4
        return ByteBuffer.allocate(if (hasExifIfd) exifIfdEnd + exifFields.sumOf { it.second.size } else ifd0End).apply {
            put("MM\u0000*".toByteArray()).putInt(8)
            putShort(ifd0Count.toShort())
            // orientation, as a single `SHORT`
            if (orientation != null) putShort(0x0112).putShort(3).putInt(1).putShort(orientation.toShort()).putShort(0)
            if (hasExifIfd) {
                // offset to Exif IFD, as a single `LONG`
                putShort(0x8769.toShort()).putShort(4).putInt(1).putInt(ifd0End)
                putInt(0)
                // `ASCII` fields
                putShort(exifFields.size.toShort())
                var valueOffset = exifIfdEnd
                exifFields.forEach { [tag, value] ->
                    putShort(tag.toShort()).putShort(2).putInt(value.size).putInt(valueOffset)
                    valueOffset += value.size
                }
                putInt(0)
                exifFields.forEach { put(it.second) }
            } else {
                putInt(0)
            }
        }.array()
    }

    companion object {
        private val EXIF_ID = "Exif\u0000\u0000".toByteArray()

        // ignore anything else than a time zone
        private val TIME_ZONE_PATTERN = Regex("[+-]\\d{2}:\\d{2}")

        // returns `null` when there is nothing to keep
        fun fromTiff(tiff: ByteArray, keepDate: Boolean): ByteArray? {
            // some WebP files have the identifier meant for JPEG
            val hasId = tiff.size >= EXIF_ID.size && tiff.copyOf(EXIF_ID.size).contentEquals(EXIF_ID)
            val input = if (hasId) tiff else EXIF_ID + tiff
            return MinimalExif(ExifInterface(input.inputStream(), ExifInterface.STREAM_TYPE_EXIF_DATA_ONLY), keepDate).toTiff()
        }
    }
}
