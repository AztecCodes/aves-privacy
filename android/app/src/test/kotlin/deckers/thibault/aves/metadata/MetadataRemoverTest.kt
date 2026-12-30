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
import java.nio.ByteBuffer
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

    // MP4 with "Secret" metadata, a creation date, and media data looking like metadata
    private fun video(): ByteArray {
        fun box(type: String, content: ByteArray) = ByteBuffer.allocate(8 + content.size).putInt(8 + content.size).put(type.toByteArray()).put(content).array()
        val mvhd = box("mvhd", ByteArray(4) + ByteArray(8) { 0x7E } + ByteArray(88) { 1 })
        val udta = box("udta", "SecretPlace".toByteArray())
        val trak = box("trak", box("tkhd", ByteArray(84)) + box("meta", "SecretKey".toByteArray()))
        return box("ftyp", "isom0000".toByteArray()) + box("moov", mvhd + trak + udta) + box("mdat", "udta-media".toByteArray())
    }

    @Test
    fun appendedImageIsCleaned() {
        val appended = sample("tagged.jpg")
        val edited = remove(sample("tagged.jpg") + ByteArray(7) + appended, MimeTypes.JPEG, keepDate = true)
        assertClean(edited, date = "2024:05:06 07:08:09")
        // same size and image data, so that offsets stay valid
        val editedAppended = edited.readBytes().takeLast(appended.size)
        assertEquals(appended.take(3), editedAppended.take(3))
        assertEquals(appended.takeLast(200), editedAppended.takeLast(200))
    }

    @Test
    fun gainMapParametersAreKept() {
        val parameters = "http://ns.adobe.com/xap/1.0/\u0000 xmlns:hdrgm=\"http://ns.adobe.com/hdr-gain-map/1.0/\"".toByteArray()
        val length = parameters.size + 2
        val sample = sample("tagged.jpg")
        val gainMap = sample.copyOf(2) + byteArrayOf(0xFF.toByte(), 0xE1.toByte(), 0, length.toByte()) + parameters + sample.drop(2)
        val edited = remove(sample + gainMap, MimeTypes.JPEG, keepDate = true)
        assertClean(edited, date = "2024:05:06 07:08:09")
        assertTrue(edited.readText(Charsets.ISO_8859_1).contains("hdr-gain-map"))
    }

    @Test
    fun videoIsRemovedWithXmp() {
        val image = remove(sample("tagged.jpg"), MimeTypes.JPEG, keepDate = true).readBytes()
        val edited = remove(sample("tagged.jpg") + video() + "SecretMakerData".toByteArray(), MimeTypes.JPEG, keepDate = true).readBytes()
        assertArrayEquals(image, edited)
    }

    @Test
    fun videoIsCleanedWithoutXmp() {
        val video = video()
        val edited = remove(sample("tagged.jpg") + video, MimeTypes.JPEG, types = setOf(Metadata.TYPE_EXIF), keepDate = true).readBytes()
        val editedVideo = edited.takeLast(video.size).toByteArray().toString(Charsets.ISO_8859_1)
        assertTrue(editedVideo.substring(4).startsWith("ftyp"))
        assertFalse(editedVideo.contains("Secret"))
        assertFalse(editedVideo.contains('~'))
        assertTrue(editedVideo.endsWith("udta-media"))
    }

    @Test
    fun otherTypesLeaveAppendedData() {
        val appended = sample("tagged.jpg") + video()
        val edited = remove(sample("tagged.jpg") + appended, MimeTypes.JPEG, types = setOf(Metadata.TYPE_COMMENT), keepDate = true).readBytes()
        assertArrayEquals(appended, edited.takeLast(appended.size).toByteArray())
    }

    @Test
    fun otherTypesLeaveExif() {
        val edited = remove(sample("tagged.jpg"), MimeTypes.JPEG, types = setOf(Metadata.TYPE_XMP), keepDate = true)
        val content = edited.readText(Charsets.ISO_8859_1)
        assertFalse(content.contains("SecretCreator"))
        assertTrue(content.contains("SecretMake"))
    }
}
