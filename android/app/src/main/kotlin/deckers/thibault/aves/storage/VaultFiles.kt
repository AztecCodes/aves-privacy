package deckers.thibault.aves.storage

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.SeekableByteChannel
import java.security.DigestOutputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypted vault files. Each file has its own key in the Android Keystore,
 * so that erasing this key makes the file unreadable, whatever remains of it on flash storage.
 *
 * The Keystore is too slow for bulk data, so its key only wraps a data key, stored in the file header:
 * magic (8) | Keystore key ID (16) | IV (12) | wrapped data key (32 + 16) | Tink stream (AES-256-GCM segments)
 *
 * The content key is derived from both the data key and the key of the vault (cf `VaultKeys`),
 * so that files are only readable while their vault is unlocked.
 */
object VaultFiles {
    private val MAGIC = "AVESVLT2".toByteArray()

    // files from before vaults had a key, with the data key as content key
    private val MAGIC_WITHOUT_VAULT_KEY = "AVESVLT1".toByteArray()
    private const val KEY_ID_SIZE = 16
    private const val IV_SIZE = 12
    private const val TAG_SIZE = 16
    private const val DATA_KEY_SIZE = 32
    private const val SEGMENT_SIZE = 1 shl 16
    private val ID_END = MAGIC.size + KEY_ID_SIZE
    private val HEADER_SIZE = ID_END + IV_SIZE + DATA_KEY_SIZE + TAG_SIZE

    internal interface Keys {
        fun create(id: String): SecretKey
        fun get(id: String): SecretKey?
        fun delete(id: String)
    }

    // replaced in tests, as the Android Keystore is not available on the JVM
    internal var keys: Keys = KeystoreKeys

    fun isEncrypted(file: File) = readHeader(file) != null

    fun needsVaultKey(file: File) = readHeader(file)?.let(::needsVaultKey) == true

    private fun needsVaultKey(header: ByteArray) = header.copyOf(MAGIC.size).contentEquals(MAGIC)

    // also reads files which were added to a vault before they were encrypted
    fun openChannel(file: File) = openChannel(file) { getVaultKey(file) }

    private fun openChannel(file: File, getVaultKey: () -> ByteArray): SeekableByteChannel {
        val header = readHeader(file) ?: return FileInputStream(file).channel

        val key = keys.get(getKeyId(header)) ?: throw IOException("missing key for file=$file")
        val cipher = Cipher.getInstance(WRAP_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_SIZE * 8, header, ID_END, IV_SIZE))
        cipher.updateAAD(header, 0, ID_END)
        val dataKey = cipher.doFinal(header, ID_END + IV_SIZE, DATA_KEY_SIZE + TAG_SIZE)

        val channel = FileInputStream(file).channel
        return try {
            val contentKey = if (needsVaultKey(header)) getContentKey(getVaultKey(), dataKey) else dataKey
            DecryptingChannel(streaming(contentKey).newSeekableDecryptingChannel(channel, header))
        } catch (ex: Exception) {
            channel.close()
            throw ex
        }
    }

    fun openInputStream(file: File): InputStream = Channels.newInputStream(openChannel(file))

    fun getSize(file: File): Long = openChannel(file).use { it.size() }

    // creates or replaces `file`, which is left as it was in case of failure
    // `tempFile` must be on the same volume, and it only ever holds encrypted content
    fun write(file: File, tempFile: File, write: (OutputStream) -> Unit) {
        val vaultKey = getVaultKey(file)
        val replacedKeyId = readHeader(file)?.let(::getKeyId)

        val keyIdBytes = ByteArray(KEY_ID_SIZE).also { SecureRandom().nextBytes(it) }
        val keyId = toHex(keyIdBytes)
        try {
            val dataKey = ByteArray(DATA_KEY_SIZE).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance(WRAP_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, keys.create(keyId))
            cipher.updateAAD(MAGIC + keyIdBytes)
            val header = MAGIC + keyIdBytes + cipher.iv + cipher.doFinal(dataKey)
            check(header.size == HEADER_SIZE) { "unexpected header size=${header.size}" }

            val written = MessageDigest.getInstance("SHA-256")
            FileOutputStream(tempFile).use { output ->
                output.write(header)
                DigestOutputStream(streaming(getContentKey(vaultKey, dataKey)).newEncryptingStream(output, header), written).use(write)
            }
            RandomAccessFile(tempFile, "rw").use { it.fd.sync() }

            // the original may be deleted next, so make sure that the content can be read back
            val read = MessageDigest.getInstance("SHA-256")
            Channels.newInputStream(openChannel(tempFile) { vaultKey }).use { input ->
                val buffer = ByteArray(SEGMENT_SIZE)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    read.update(buffer, 0, count)
                }
            }
            if (!MessageDigest.isEqual(written.digest(), read.digest())) throw IOException("failed to verify encrypted file=$file")

            if (!tempFile.renameTo(file)) throw IOException("failed to move encrypted content to file=$file")
        } catch (ex: Exception) {
            tempFile.delete()
            keys.delete(keyId)
            throw ex
        }

        replacedKeyId?.let(keys::delete)
    }

    fun erase(file: File) {
        readHeader(file)?.let { keys.delete(getKeyId(it)) }
        if (file.exists() && !file.delete()) throw IOException("failed to delete file=$file")
    }

    private fun getVaultKey(file: File) = VaultKeys.get(file.parentFile!!.name) ?: throw FileNotFoundException("vault is locked for file=$file")

    private fun getContentKey(vaultKey: ByteArray, dataKey: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(vaultKey, "HmacSHA256")) }.doFinal(dataKey)

    private fun streaming(contentKey: ByteArray) = AesGcmHkdfStreaming(contentKey, "HmacSha256", DATA_KEY_SIZE, SEGMENT_SIZE, HEADER_SIZE)

    private fun getKeyId(header: ByteArray) = toHex(header.copyOfRange(MAGIC.size, ID_END))

    private fun toHex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    // returns null when the file is missing or not encrypted
    private fun readHeader(file: File): ByteArray? {
        if (!file.isFile || file.length() < HEADER_SIZE) return null
        val header = ByteArray(HEADER_SIZE)
        RandomAccessFile(file, "r").use { it.readFully(header) }
        return header.takeIf { needsVaultKey(it) || it.copyOf(MAGIC.size).contentEquals(MAGIC_WITHOUT_VAULT_KEY) }
    }

    // Tink may return 0 instead of -1 when reading from the end, and callers would loop forever
    private class DecryptingChannel(private val channel: SeekableByteChannel) : SeekableByteChannel by channel {
        override fun read(dst: ByteBuffer): Int = if (dst.hasRemaining() && channel.position() >= channel.size()) -1 else channel.read(dst)
    }

    private const val WRAP_TRANSFORMATION = "AES/GCM/NoPadding"

    private object KeystoreKeys : Keys {
        private const val PROVIDER = "AndroidKeyStore"

        private val store: KeyStore get() = KeyStore.getInstance(PROVIDER).apply { load(null) }

        private fun alias(id: String) = "vault_file_$id"

        override fun create(id: String): SecretKey = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply {
            init(
                KeyGenParameterSpec.Builder(alias(id), KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(DATA_KEY_SIZE * 8)
                    .build()
            )
        }.generateKey()

        override fun get(id: String): SecretKey? = store.getKey(alias(id), null) as SecretKey?

        override fun delete(id: String) = store.deleteEntry(alias(id))
    }
}
