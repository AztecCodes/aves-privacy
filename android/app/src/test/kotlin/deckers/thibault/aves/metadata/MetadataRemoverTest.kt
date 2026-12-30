package deckers.thibault.aves.metadata

import deckers.thibault.aves.utils.MimeTypes
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import androidx.exifinterface.media.ExifInterfaceFork as ExifInterface

// The `tagged` samples have an orientation, a date with time zone, GPS coordinates,
// and "Secret*" values in Exif, IPTC and XMP.
class MetadataRemoverTest {
    @TempDir
    lateinit var dir: File

    private val allTypes = setOf(Metadata.TYPE_EXIF, Metadata.TYPE_IPTC, Metadata.TYPE_PHOTOSHOP_IRB, Metadata.TYPE_XMP)

    private fun sample(name: String) = javaClass.getResourceAsStream("/metadata/$name")!!.use { it.readBytes() }

    private fun remove(bytes: ByteArray, mimeType: String, types: Set<String> = allTypes, keepDate: Boolean) = MetadataRemover.remove(
        mimeType = mimeType,
        types = types,
        keepDate = keepDate,
        openInput = { bytes.inputStream() },
        createTempFile = { File.createTempFile("aves", null, dir) },
    )

    private fun assertClean(file: File, date: String?) {
        assertFalse(file.readText(Charsets.ISO_8859_1).contains("Secret"))
        val exif = ExifInterface(file.inputStream())
        assertNull(exif.latLong)
        assertNull(exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL))
        assertEquals(ExifInterface.ORIENTATION_ROTATE_90, exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0))
        assertEquals(date, exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) ?: exif.getAttribute(ExifInterface.TAG_DATETIME))
    }

    @Test
    fun samplesAreTagged() {
        listOf("tagged.jpg", "tagged.tif").forEach {
            assertTrue(sample(it).toString(Charsets.ISO_8859_1).contains("SecretMake"))
            assertEquals("2024:05:06 07:08:09", ExifInterface(sample(it).inputStream()).getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
        }
    }

    @Test
    fun jpeg() {
        assertClean(remove(sample("tagged.jpg"), MimeTypes.JPEG, keepDate = true), date = "2024:05:06 07:08:09")
        assertClean(remove(sample("tagged.jpg"), MimeTypes.JPEG, keepDate = false), date = null)
    }

    @Test
    fun tiff() {
        assertClean(remove(sample("tagged.tif"), MimeTypes.TIFF, keepDate = true), date = "2024:05:06 07:08:09")
        assertClean(remove(sample("tagged.tif"), MimeTypes.TIFF, keepDate = false), date = null)
    }

    @Test
    fun trailerIsKept() {
        // motion photos have a video after the image
        val trailer = ByteArray(5000) { (it % 251).toByte() }
        val edited = remove(sample("tagged.jpg") + trailer, MimeTypes.JPEG, keepDate = true).readBytes()
        assertArrayEquals(trailer, edited.takeLast(trailer.size).toByteArray())
    }

    @Test
    fun otherTypesLeaveExif() {
        val edited = remove(sample("tagged.jpg"), MimeTypes.JPEG, types = setOf(Metadata.TYPE_XMP), keepDate = true)
        val content = edited.readText(Charsets.ISO_8859_1)
        assertFalse(content.contains("SecretCreator"))
        assertTrue(content.contains("SecretMake"))
    }
}
