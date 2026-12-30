package deckers.thibault.aves.metadata

import deckers.thibault.aves.metadata.Metadata.TYPE_EXIF
import deckers.thibault.aves.utils.MimeTypes
import pixy.meta.image.tiff.ASCIIField
import pixy.meta.image.tiff.TIFFImage
import pixy.meta.image.tiff.TiffTag
import pixy.meta.io.FileCacheRandomAccessInputStream
import pixy.meta.io.FileCacheRandomAccessOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import androidx.exifinterface.media.ExifInterfaceFork as ExifInterface

object MetadataRemover {
    // TIFF stores these directly along the fields describing the image,
    // and PixyMeta does not remove them when removing Exif
    private val TIFF_EXIF_TAGS = listOf(
        TiffTag.ARTIST,
        TiffTag.COPYRIGHT,
        TiffTag.DATETIME,
        TiffTag.DATE_TIME_ORIGINAL,
        TiffTag.DOCUMENT_NAME,
        TiffTag.EXIF_SUB_IFD,
        TiffTag.GPS_SUB_IFD,
        TiffTag.HOST_COMPUTER,
        TiffTag.IMAGE_DESCRIPTION,
        TiffTag.IMAGE_ID,
        TiffTag.MAKE,
        TiffTag.MODEL,
        TiffTag.PAGE_NAME,
        TiffTag.RATING,
        TiffTag.RATING_PERCENT,
        TiffTag.SOFTWARE,
        TiffTag.TARGET_PRINTER,
        TiffTag.WINDOWS_XP_AUTHOR,
        TiffTag.WINDOWS_XP_COMMENT,
        TiffTag.WINDOWS_XP_KEYWORDS,
        TiffTag.WINDOWS_XP_SUBJECT,
        TiffTag.WINDOWS_XP_TITLE,
    )

    // Writes the cleaned image to a new file, leaving the source untouched.
    // Orientation is always kept, otherwise the image would be displayed rotated.
    // The kept date has no time zone, as it hints at the location.
    // shortcut: the date is only read from Exif, read XMP too when items dated by XMP alone matter
    fun remove(
        mimeType: String,
        types: Set<String>,
        keepDate: Boolean,
        openInput: () -> InputStream,
        createTempFile: () -> File,
    ): File {
        val output = createTempFile()
        removeFromMain(mimeType, types, keepDate, openInput, createTempFile, output)
        // an empty file means that the removal failed
        if (mimeType == MimeTypes.JPEG && output.length() > 0) AppendedDataCleaner.clean(output, types)
        return output
    }

    private fun removeFromMain(
        mimeType: String,
        types: Set<String>,
        keepDate: Boolean,
        openInput: () -> InputStream,
        createTempFile: () -> File,
        output: File,
    ) {
        if (!types.contains(TYPE_EXIF)) {
            openInput().use { input -> output.outputStream().use { PixyMetaHelper.removeMetadata(input, it, types) } }
            return
        }

        val exif = openInput().use { ExifInterface(it) }
        val orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED)
        val date = if (keepDate) {
            listOf(
                ExifInterface.TAG_DATETIME_ORIGINAL,
                ExifInterface.TAG_DATETIME_DIGITIZED,
                ExifInterface.TAG_DATETIME,
            ).firstNotNullOfOrNull { tag ->
                // ignore blank or zero dates
                exif.getAttribute(tag)?.takeIf { date -> date.any { it in '1'..'9' } }
            }
        } else null

        if (mimeType == MimeTypes.TIFF) {
            val stripped = createTempFile()
            try {
                openInput().use { input -> stripped.outputStream().use { removeTiffExifFields(input, it, date) } }
                stripped.inputStream().use { input -> output.outputStream().use { PixyMetaHelper.removeMetadata(input, it, types) } }
            } finally {
                stripped.delete()
            }
        } else {
            openInput().use { input -> output.outputStream().use { PixyMetaHelper.removeMetadata(input, it, types) } }
            val isRotated = orientation != ExifInterface.ORIENTATION_UNDEFINED && orientation != ExifInterface.ORIENTATION_NORMAL
            if (output.length() > 0 && (date != null || isRotated)) {
                ExifInterface(output).apply {
                    if (date != null) setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, date)
                    if (isRotated) setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
                    saveAttributes()
                }
            }
        }
    }

    private fun removeTiffExifFields(input: InputStream, output: OutputStream, date: String?) {
        val imageInput = FileCacheRandomAccessInputStream(input)
        val imageOutput = FileCacheRandomAccessOutputStream(output)
        try {
            val image = TIFFImage(imageInput)
            image.forEach { ifd ->
                TIFF_EXIF_TAGS.forEach { tag ->
                    ifd.removeField(tag)
                    ifd.removeChild(tag)
                }
            }
            if (date != null) image.addField(ASCIIField(TiffTag.DATETIME.value, date))
            image.write(imageOutput)
        } finally {
            imageOutput.close()
            imageInput.close()
        }
    }
}
