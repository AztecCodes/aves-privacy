package deckers.thibault.aves.storage

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.SeekableByteChannel

// shares files having a file:// URI, decrypting vault files on the fly
class MediaFileProvider : FileProvider() {
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val context = context!!
        val file = getVaultFile(context, uri) ?: return super.openFile(uri, mode)
        if (mode != "r") throw FileNotFoundException("vault files are read-only for uri=$uri")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val storageManager = context.getSystemService(StorageManager::class.java)
            val channel = VaultFiles.openChannel(file)
            return try {
                storageManager.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, ChannelCallback(channel, getRange(uri, channel.size())), ioHandler)
            } catch (ex: Exception) {
                channel.close()
                throw ex
            }
        }

        // shortcut: before Android 8, a decrypted copy goes through storage, drop this when `minSdk` reaches 26
        val channel = VaultFiles.openChannel(file)
        val range = getRange(uri, channel.size())
        channel.position(range.first)
        val tempFile = StorageUtils.createTempFile(context, Channels.newInputStream(channel), range.byteCount())
        return ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_ONLY).also { tempFile.delete() }
    }

    // the size of the file on storage is not the size of the decrypted content
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val file = getVaultFile(context!!, uri) ?: return super.query(uri, projection, selection, selectionArgs, sortOrder)
        val columns = (projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
            .filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }
        return MatrixCursor(columns.toTypedArray(), 1).apply {
            addRow(columns.map { if (it == OpenableColumns.SIZE) getRange(uri, VaultFiles.getSize(file)).byteCount() else file.name })
        }
    }

    override fun getType(uri: Uri): String? = uri.getQueryParameter(PARAM_MIME_TYPE) ?: super.getType(uri)

    @RequiresApi(Build.VERSION_CODES.O)
    private class ChannelCallback(private val channel: SeekableByteChannel, private val range: LongRange) : ProxyFileDescriptorCallback() {
        override fun onGetSize(): Long = range.byteCount()

        override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
            try {
                val available = (range.byteCount() - offset).coerceIn(0, size.toLong()).toInt()
                val buffer = ByteBuffer.wrap(data, 0, available)
                channel.position(range.first + offset)
                while (buffer.hasRemaining() && channel.read(buffer) > 0) Unit
                return buffer.position()
            } catch (ex: Exception) {
                throw ErrnoException("onRead", OsConstants.EIO, ex)
            }
        }

        override fun onRelease() = channel.close()
    }

    companion object {
        // cf `provider_paths.xml`
        private const val VAULT_PATH_NAME = "vault"

        private const val PARAM_OFFSET = "offset"
        private const val PARAM_SIZE = "size"
        private const val PARAM_MIME_TYPE = "mimeType"

        private val ioHandler by lazy { Handler(HandlerThread("vault-io").apply { start() }.looper) }

        // gives access to content embedded in a vault file, without extracting it to storage
        fun getEmbeddedUri(context: Context, vaultUri: Uri, offset: Long, size: Long, mimeType: String): Uri =
            StorageUtils.getReadableUri(context, vaultUri).buildUpon()
                .appendQueryParameter(PARAM_OFFSET, offset.toString())
                .appendQueryParameter(PARAM_SIZE, size.toString())
                .appendQueryParameter(PARAM_MIME_TYPE, mimeType)
                .build()

        private fun getRange(uri: Uri, fileSize: Long): LongRange {
            val offset = uri.getQueryParameter(PARAM_OFFSET)?.toLongOrNull() ?: 0
            val size = uri.getQueryParameter(PARAM_SIZE)?.toLongOrNull() ?: (fileSize - offset)
            if (offset !in 0..fileSize || size !in 0..(fileSize - offset)) throw FileNotFoundException("invalid range for uri=$uri")
            return offset until offset + size
        }

        // `LongRange.count()` yields an `Int`, by iterating over all values
        private fun LongRange.byteCount(): Long = last - first + 1

        private fun getVaultFile(context: Context, uri: Uri): File? {
            val segments = uri.pathSegments
            if (segments.firstOrNull() != VAULT_PATH_NAME) return null

            val root = File(StorageUtils.getVaultRoot(context)).canonicalFile
            val file = File(root, segments.drop(1).joinToString(File.separator)).canonicalFile
            if (!file.startsWith(root) || !file.isFile) throw FileNotFoundException("no vault file for uri=$uri")
            return file
        }
    }
}
