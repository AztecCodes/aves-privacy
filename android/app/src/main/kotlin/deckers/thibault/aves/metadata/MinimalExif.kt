package deckers.thibault.aves.metadata

import java.nio.ByteBuffer
import androidx.exifinterface.media.ExifInterfaceFork as ExifInterface

// Exif reduced to what is worth keeping when removing it
class MinimalExif(exif: ExifInterface, keepDate: Boolean) {
    // Orientation is always kept, otherwise the image would be displayed rotated.
    val orientation: Int? = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED)
        .takeIf { it != ExifInterface.ORIENTATION_UNDEFINED && it != ExifInterface.ORIENTATION_NORMAL }

    // The date has no time zone, as it hints at the location.
    // shortcut: the date is only read from Exif, read XMP too when items dated by XMP alone matter
    val date: String? = if (keepDate) {
        listOf(
            ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_DATETIME,
        ).firstNotNullOfOrNull { tag ->
            // ignore blank or zero dates
            exif.getAttribute(tag)?.takeIf { date -> date.any { it in '1'..'9' } }
        }
    } else null

    private fun toTiff(): ByteArray? {
        val dateBytes = date?.let { it.toByteArray(Charsets.US_ASCII) + 0 }
        if (orientation == null && dateBytes == null) return null

        val ifd0Count = listOfNotNull(orientation, dateBytes).size
        val ifd0End = 8 + 2 + 12 * ifd0Count + 4
        val exifIfdEnd = ifd0End + 2 + 12 + 4
        return ByteBuffer.allocate(if (dateBytes != null) exifIfdEnd + dateBytes.size else ifd0End).apply {
            put("MM\u0000*".toByteArray()).putInt(8)
            putShort(ifd0Count.toShort())
            // orientation, as a single `SHORT`
            if (orientation != null) putShort(0x0112).putShort(3).putInt(1).putShort(orientation.toShort()).putShort(0)
            if (dateBytes != null) {
                // offset to Exif IFD, as a single `LONG`
                putShort(0x8769.toShort()).putShort(4).putInt(1).putInt(ifd0End)
                putInt(0)
                // original date, as `ASCII`
                putShort(1).putShort(0x9003.toShort()).putShort(2).putInt(dateBytes.size).putInt(exifIfdEnd)
                putInt(0)
                put(dateBytes)
            } else {
                putInt(0)
            }
        }.array()
    }

    companion object {
        private val EXIF_ID = "Exif\u0000\u0000".toByteArray()

        // returns `null` when there is nothing to keep
        fun fromTiff(tiff: ByteArray, keepDate: Boolean): ByteArray? {
            // some WebP files have the identifier meant for JPEG
            val hasId = tiff.size >= EXIF_ID.size && tiff.copyOf(EXIF_ID.size).contentEquals(EXIF_ID)
            val input = if (hasId) tiff else EXIF_ID + tiff
            return MinimalExif(ExifInterface(input.inputStream(), ExifInterface.STREAM_TYPE_EXIF_DATA_ONLY), keepDate).toTiff()
        }
    }
}
