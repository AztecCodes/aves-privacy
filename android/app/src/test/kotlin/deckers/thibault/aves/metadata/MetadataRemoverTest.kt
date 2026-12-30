package deckers.thibault.aves.metadata

import deckers.thibault.aves.utils.MimeTypes
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import androidx.exifinterface.media.ExifInterfaceFork as ExifInterface

// The `tagged` samples have an orientation, a date with time zone, GPS coordinates,
// and "Secret*" values in Exif, IPTC and XMP.
class MetadataRemoverTest {
    @TempDir
    lateinit var dir: File

    private val allTypes = setOf(Metadata.TYPE_COMMENT, Metadata.TYPE_EXIF, Metadata.TYPE_IPTC, Metadata.TYPE_PHOTOSHOP_IRB, Metadata.TYPE_XMP)

    private fun sample(name: String) = javaClass.getResourceAsStream("/metadata/$name")!!.use { it.readBytes() }

    private fun remove(bytes: ByteArray, mimeType: String, types: Set<String> = allTypes, keepDate: Boolean) = MetadataRemover.remove(
        mimeType = mimeType,
        types = types,
        keepDate = keepDate,
        openInput = { bytes.inputStream() },
        createTempFile = { File.createTempFile("aves", null, dir) },
    )

    private fun assertClean(file: File, date: String?, timeZone: String? = date?.let { "+02:00" }) {
        assertFalse(file.readText(Charsets.ISO_8859_1).contains("Secret"))
        val exif = ExifInterface(file.inputStream())
        assertNull(exif.latLong)
        assertEquals(timeZone, exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL))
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
        assertClean(remove(sample("tagged.tif"), MimeTypes.TIFF, keepDate = true), date = "2024:05:06 07:08:09", timeZone = null)
        assertClean(remove(sample("tagged.tif"), MimeTypes.TIFF, keepDate = false), date = null)
    }

    private fun box(type: String, content: ByteArray) = ByteBuffer.allocate(8 + content.size).putInt(8 + content.size).put(type.toByteArray()).put(content).array()

    // MP4 with "Secret" metadata, a creation date, and media data looking like metadata
    private fun video(): ByteArray {
        val mvhd = box("mvhd", ByteArray(4) + ByteArray(8) { 0x7E } + ByteArray(88) { 1 })
        val udta = box("udta", "SecretPlace".toByteArray())
        val trak = box("trak", box("tkhd", ByteArray(84)) + box("meta", "SecretKey".toByteArray()))
        return box("ftyp", "isom0000".toByteArray()) + box("moov", mvhd + trak + udta) + box("mdat", "udta-media".toByteArray())
    }

    @Test
    fun invalidTimeZoneIsRemoved() {
        listOf("tagged.jpg" to MimeTypes.JPEG, "tagged.png" to MimeTypes.PNG).forEach { [name, mimeType] ->
            val sample = sample(name).toString(Charsets.ISO_8859_1).replace("+02:00", "Secret").toByteArray(Charsets.ISO_8859_1)
            assertClean(remove(sample, mimeType, keepDate = true), date = "2024:05:06 07:08:09", timeZone = null)
        }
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

    private fun String.count(other: String) = windowed(other.length).count { it == other }

    // `ExifInterface` relies on the platform for HEIC and AVIF, which is not available here
    private fun assertKept(file: File, date: Boolean) {
        val content = file.readText(Charsets.ISO_8859_1)
        assertFalse(content.contains("Secret"))
        assertEquals(if (date) 1 else 0, content.count("2024:05:06 07:08:09"))
        assertEquals(if (date) 1 else 0, content.count("+02:00"))
    }

    @Test
    fun png() {
        assertClean(remove(sample("tagged.png"), MimeTypes.PNG, keepDate = true), date = "2024:05:06 07:08:09")
        assertClean(remove(sample("tagged.png") + "SecretTrailer".toByteArray(), MimeTypes.PNG, keepDate = false), date = null)
    }

    @Test
    fun webp() {
        assertClean(remove(sample("tagged.webp"), MimeTypes.WEBP, keepDate = true), date = "2024:05:06 07:08:09")
        assertClean(remove(sample("tagged.webp") + "SecretTrailer".toByteArray(), MimeTypes.WEBP, keepDate = false), date = null)
    }

    @Test
    fun heicAndAvif() {
        listOf("tagged.heic" to MimeTypes.HEIC, "tagged.avif" to "image/avif").forEach { [name, mimeType] ->
            val dated = remove(sample(name), mimeType, keepDate = true)
            assertKept(dated, date = true)
            // the platform expects this identifier
            assertTrue(dated.readText(Charsets.ISO_8859_1).contains("\u0000\u0000\u0000\u0006Exif\u0000\u0000MM"))
            // can be cleaned again
            assertArrayEquals(dated.readBytes(), remove(dated.readBytes(), mimeType, keepDate = true).readBytes())
            val edited = remove(sample(name), mimeType, keepDate = false)
            assertKept(edited, date = false)
            assertEquals(sample(name).size.toLong(), edited.length())
        }
    }

    @Test
    fun heicMotionPhoto() {
        val image = sample("tagged.heic")
        val motionPhoto = image + box("mpvd", video()) + box("sefd", "SecretMakerData".toByteArray())
        // the video is removed with XMP
        val still = remove(motionPhoto, MimeTypes.HEIC, keepDate = true)
        assertKept(still, date = true)
        assertEquals(image.size.toLong(), still.length())
        // otherwise it is only cleaned
        val edited = remove(motionPhoto, MimeTypes.HEIC, types = setOf(Metadata.TYPE_EXIF), keepDate = true).readText(Charsets.ISO_8859_1)
        assertEquals(motionPhoto.size, edited.length)
        assertTrue(edited.contains("udta-media"))
        assertFalse(edited.contains("SecretPlace"))
    }

    // the track with positions has its samples interleaved with other media data
    private fun videoWithPositions(): ByteArray {
        fun ints(vararg values: Int) = ByteBuffer.allocate(4 * values.size).apply { values.forEach { putInt(it) } }.array()
        fun moov(offset: Int): ByteArray {
            val stbl = box(
                "stbl",
                // 3 samples, by chunks of 2 samples at most
                box("stsz", ints(0, 0, 3, 7, 8, 9)) + box("stsc", ints(0, 1, 1, 2, 1)) + box("stco", ints(0, 2, offset, offset + 20)),
            )
            val hdlr = box("hdlr", ints(0, 0) + "meta".toByteArray() + ByteArray(12) + "SecretName".toByteArray())
            val mvhd = box("mvhd", ints(0, 0x7E7E7E7E, 0x7D7D7D7D) + ByteArray(88))
            return box("moov", mvhd + box("trak", box("mdia", hdlr + box("minf", stbl))))
        }

        val ftyp = box("ftyp", "isom0000".toByteArray())
        val offset = ftyp.size + moov(0).size + 8
        return ftyp + moov(offset) + box("mdat", "Secret1Secret22VIDEOSecret333VIDEO".toByteArray())
    }

    private fun cleanVideo(bytes: ByteArray, keepDate: Boolean, types: Set<String> = allTypes): String {
        val file = File(dir, "video.mp4").apply { writeBytes(bytes) }
        RandomAccessFile(file, "rw").use { IsoBmffCleaner(it.channel, 0, it.length(), types, keepDate).cleanVideo(it.channel, isWholeFile = true) }
        return file.readText(Charsets.ISO_8859_1)
    }

    @Test
    fun video_positionTrackIsRemoved() {
        val source = videoWithPositions()
        val edited = cleanVideo(source, keepDate = true)
        assertEquals(source.size, edited.length)
        assertFalse(edited.contains("Secret"))
        assertTrue(edited.endsWith("\u0000".repeat(15) + "VIDEO" + "\u0000".repeat(9) + "VIDEO"))
        // creation date, but not modification date
        assertTrue(edited.contains("~~~~"))
        assertFalse(edited.contains("}}}}"))
        assertFalse(cleanVideo(source, keepDate = false).contains("~~~~"))
    }

    @Test
    fun video_typesAreSeparate() {
        val source = box("ftyp", "isom0000".toByteArray()) + box("moov", box("udta", box("XMP_", "SecretXmp".toByteArray()) + box("name", "SecretName".toByteArray())))
        val withoutExif = cleanVideo(source, keepDate = true, types = setOf(Metadata.TYPE_EXIF))
        assertTrue(withoutExif.contains("SecretXmp"))
        assertFalse(withoutExif.contains("SecretName"))
        val withoutXmp = cleanVideo(source, keepDate = true, types = setOf(Metadata.TYPE_XMP))
        assertFalse(withoutXmp.contains("SecretXmp"))
        assertTrue(withoutXmp.contains("SecretName"))
    }

    @Test
    fun video_unexpectedDataIsLeftUntouched() {
        val source = video() + "SecretUnknown".toByteArray()
        assertThrows(IOException::class.java) { cleanVideo(source, keepDate = true) }
        assertArrayEquals(source, File(dir, "video.mp4").readBytes())
    }
}
