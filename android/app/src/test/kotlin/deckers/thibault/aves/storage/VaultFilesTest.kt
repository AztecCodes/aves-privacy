package deckers.thibault.aves.storage

import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

@Timeout(20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class VaultFilesTest {
    @TempDir
    lateinit var dir: File

    private val stored = HashMap<String, SecretKey>()

    private val file get() = File(dir, "photo.jpg")
    private val temp get() = File(dir, "temp")

    @BeforeEach
    fun setUp() {
        VaultFiles.keys = object : VaultFiles.Keys {
            override fun create(id: String): SecretKey = SecretKeySpec(Random.nextBytes(32), "AES").also { stored[id] = it }
            override fun get(id: String) = stored[id]
            override fun delete(id: String) {
                stored.remove(id)
            }
        }
        VaultKeys.setPass(this, TestStore(), dir, "password", "secret")
    }

    @AfterEach
    fun tearDown() = VaultKeys.lockAllExcept(this, emptySet())

    private fun write(bytes: ByteArray) = VaultFiles.write(file, temp) { it.write(bytes) }

    private fun read() = VaultFiles.openInputStream(file).use { it.readBytes() }

    @Test
    fun roundTripAroundSegmentLimits() {
        // the first segment is shorter, because of the headers
        val first = (1 shl 16) - 84 - 40 - 16
        val next = (1 shl 16) - 16
        listOf(0, 1, first - 1, first, first + 1, first + next, first + next + 1, 300_000).forEach { size ->
            val bytes = Random.nextBytes(size)
            write(bytes)
            assertArrayEquals(bytes, read(), "size=$size")
            assertEquals(size.toLong(), VaultFiles.getSize(file))
        }
        assertEquals(1, stored.size, "keys of replaced content should be erased")
        assertFalse(temp.exists())
    }

    @Test
    fun contentIsNotReadableOnStorage() {
        write(ByteArray(200_000) { 'S'.code.toByte() })
        assertTrue(VaultFiles.isEncrypted(file))
        assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains("SSSSSSSS"))
    }

    @Test
    fun randomAccess() {
        val bytes = Random.nextBytes(300_000)
        write(bytes)
        VaultFiles.openChannel(file).use { channel ->
            listOf(299_990, 0, 131_000, 65_530).forEach { offset ->
                val buffer = ByteBuffer.allocate(10)
                channel.position(offset.toLong())
                while (buffer.hasRemaining() && channel.read(buffer) > 0) Unit
                assertArrayEquals(bytes.copyOfRange(offset, offset + 10), buffer.array())
            }
        }
        VaultFiles.openChannel(file).use { channel ->
            channel.position(bytes.size.toLong())
            assertEquals(-1, channel.read(ByteBuffer.allocate(10)), "end of file without reading the last segment first")
        }
    }

    @Test
    fun erasedKeyMakesContentUnreadable() {
        write(Random.nextBytes(1000))
        val leftover = file.readBytes()
        VaultFiles.erase(file)
        assertFalse(file.exists())
        assertTrue(stored.isEmpty())

        file.writeBytes(leftover)
        assertThrows(IOException::class.java) { read() }
    }

    @Test
    fun modifiedOrTruncatedContentIsRejected() {
        write(Random.nextBytes(200_000))
        val encrypted = file.readBytes()

        listOf(30, 50, 100, 150_000).forEach { offset ->
            file.writeBytes(encrypted.clone().also { it[offset] = (it[offset] + 1).toByte() })
            assertThrows(Exception::class.java, { read() }, "modified at $offset")
        }
        listOf(encrypted.size - 1, 1 shl 16).forEach { size ->
            file.writeBytes(encrypted.copyOf(size))
            assertThrows(Exception::class.java, { read() }, "truncated to $size")
        }
    }

    @Test
    fun failedWriteKeepsPreviousContent() {
        val bytes = Random.nextBytes(1000)
        write(bytes)
        assertThrows(IllegalStateException::class.java) {
            VaultFiles.write(file, temp) {
                it.write(1)
                throw IllegalStateException()
            }
        }
        assertArrayEquals(bytes, read())
        assertEquals(1, stored.size)
        assertFalse(temp.exists())
    }

    @Test
    fun lockedVaultIsNotReadable() {
        val bytes = Random.nextBytes(1000)
        write(bytes)
        VaultKeys.keepUnlocked {
            VaultKeys.lockAllExcept(this, emptySet())
            assertArrayEquals(bytes, read(), "a running operation goes on")
        }
        assertThrows(FileNotFoundException::class.java) { read() }
        assertThrows(FileNotFoundException::class.java) { write(Random.nextBytes(10)) }
        assertEquals(1, stored.size)

        // another key does not help
        VaultKeys.setPass(this, TestStore(), dir, "password", "secret")
        assertThrows(IOException::class.java) { read() }
    }

    @Test
    fun fileFromBeforeVaultKeysIsReadAndConverted() {
        val bytes = Random.nextBytes(100_000)
        val dataKey = Random.nextBytes(32)
        val magicAndId = "AVESVLT1".toByteArray() + ByteArray(16) { 0x0a }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, VaultFiles.keys.create("0a".repeat(16)))
        cipher.updateAAD(magicAndId)
        val header = magicAndId + cipher.iv + cipher.doFinal(dataKey)
        file.outputStream().use { output ->
            output.write(header)
            AesGcmHkdfStreaming(dataKey, "HmacSha256", 32, 1 shl 16, header.size).newEncryptingStream(output, header).use { it.write(bytes) }
        }

        assertTrue(VaultFiles.isEncrypted(file))
        assertFalse(VaultFiles.needsVaultKey(file))
        assertArrayEquals(bytes, read())

        VaultFiles.write(file, temp) { output -> VaultFiles.openInputStream(file).use { it.copyTo(output) } }
        assertTrue(VaultFiles.needsVaultKey(file))
        assertArrayEquals(bytes, read())
        assertEquals(1, stored.size)
    }

    @Test
    fun unencryptedFileIsReadAsIs() {
        val bytes = Random.nextBytes(1000)
        file.writeBytes(bytes)
        assertFalse(VaultFiles.isEncrypted(file))
        assertArrayEquals(bytes, read())
        assertEquals(1000, VaultFiles.getSize(file))
    }
}
