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
import java.io.RandomAccessFile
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
    fun remove(
        mimeType: String,
        types: Set<String>,
        keepDate: Boolean,
        openInput: () -> InputStream,
        createTempFile: () -> File,
    ): File {
        val output = createTempFile()
        when {
            mimeType == MimeTypes.PNG -> openInput().buffered().use { input -> output.outputStream().buffered().use { ChunkCleaner.cleanPng(input, it, types, keepDate) } }
            mimeType == MimeTypes.WEBP -> openInput().buffered().use { input -> ChunkCleaner.cleanWebp(input, output, types, keepDate) }
            MimeTypes.isIsoBMFFImage(mimeType) -> {
                openInput().use { input -> output.outputStream().use { input.copyTo(it) } }
                RandomAccessFile(output, "rw").use { IsoBmffCleaner(it.channel, 0, it.length(), types, keepDate).cleanImage(it.channel) }
            }

            else -> removeWithPixyMeta(mimeType, types, keepDate, openInput, createTempFile, output)
        }
        return output
    }

    private fun removeWithPixyMeta(
        mimeType: String,
        types: Set<String>,
        keepDate: Boolean,
        openInput: () -> InputStream,
        createTempFile: () -> File,
        output: File,
    ) {
        val kept = if (types.contains(TYPE_EXIF)) MinimalExif(openInput().use { ExifInterface(it) }, keepDate) else null
        if (kept != null && mimeType == MimeTypes.TIFF) {
            val stripped = createTempFile()
            try {
                openInput().use { input -> stripped.outputStream().use { removeTiffExifFields(input, it, kept.date) } }
                stripped.inputStream().use { input -> output.outputStream().use { PixyMetaHelper.removeMetadata(input, it, types) } }
            } finally {
                stripped.delete()
            }
            return
        }

        openInput().use { input -> output.outputStream().use { PixyMetaHelper.removeMetadata(input, it, types) } }
        // an empty file means that the removal failed
        if (mimeType != MimeTypes.JPEG || output.length() == 0L) return

        if (kept?.date != null || kept?.orientation != null) {
            ExifInterface(output).apply {
                kept.date?.let { setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, it) }
                kept.timeZone?.let { setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, it) }
                kept.orientation?.let { setAttribute(ExifInterface.TAG_ORIENTATION, it.toString()) }
                saveAttributes()
            }
        }
        AppendedDataCleaner.clean(output, types)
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
            // no time zone, as the Media Store ignores the date of TIFF anyway
            if (date != null) image.addField(ASCIIField(TiffTag.DATETIME.value, date))
            image.write(imageOutput)
        } finally {
            imageOutput.close()
            imageInput.close()
        }
    }
}
