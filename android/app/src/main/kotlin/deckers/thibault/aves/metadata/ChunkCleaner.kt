package deckers.thibault.aves.metadata

import deckers.thibault.aves.metadata.Metadata.TYPE_C2PA
import deckers.thibault.aves.metadata.Metadata.TYPE_COMMENT
import deckers.thibault.aves.metadata.Metadata.TYPE_EXIF
import deckers.thibault.aves.metadata.Metadata.TYPE_ICC_PROFILE
import deckers.thibault.aves.metadata.Metadata.TYPE_IPTC
import deckers.thibault.aves.metadata.Metadata.TYPE_PHOTOSHOP_IRB
import deckers.thibault.aves.metadata.Metadata.TYPE_XMP
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

// Copies PNG and WebP images without the chunks holding metadata, nor any data following the image.
object ChunkCleaner {
    private const val PNG_SIGNATURE = -0x76AFB1B8F2F5E5F6L // 89 50 4E 47 0D 0A 1A 0A

    // chunks other than critical ones, and required to render the image as intended
    private val PNG_RENDERING_CHUNKS = setOf(
        "tRNS", "cHRM", "gAMA", "sBIT", "sRGB", "cICP", "mDCV", "cLLI", "bKGD", "hIST", "pHYs", "sPLT",
        "acTL", "fcTL", "fdAT", // animation
        "gmAP", "gdAT", // HDR gain map
        "npTc", "npLb", "npOl", // nine-patch
    )
    private val WEBP_RENDERING_CHUNKS = setOf("VP8 ", "VP8L", "VP8X", "ALPH", "ANIM", "ANMF")

    private const val WEBP_FLAG_XMP = 0x04
    private const val WEBP_FLAG_EXIF = 0x08
    private const val WEBP_FLAG_ICC = 0x20

    private const val METADATA_SIZE_MAX = 64 * (1 shl 20) // MiB

    fun cleanPng(input: InputStream, output: OutputStream, types: Set<String>, keepDate: Boolean) {
        val source = DataInputStream(input)
        if (source.readLong() != PNG_SIGNATURE) throw IOException("invalid PNG signature")
        output.write(ByteBuffer.allocate(8).putLong(PNG_SIGNATURE).array())

        do {
            val length = source.readInt()
            val typeBytes = source.readBytes(4)
            val type = String(typeBytes, Charsets.ISO_8859_1)
            if (length < 0) throw IOException("invalid PNG chunk type=$type length=$length")

            if (type[0].isUpperCase() || PNG_RENDERING_CHUNKS.contains(type)) {
                output.write(ByteBuffer.allocate(8).putInt(length).put(typeBytes).array())
                // include CRC
                source.copyBytes(output, length + 4L)
            } else {
                var data: ByteArray? = source.readMetadata(length)
                source.readInt() // CRC
                if (isPngChunkRemovable(type, data!!, types)) {
                    data = if (type == "eXIf") MinimalExif.fromTiff(data, keepDate) else null
                }
                if (data != null) {
                    val crc = CRC32().apply {
                        update(typeBytes)
                        update(data)
                    }
                    output.write(ByteBuffer.allocate(12 + data.size).putInt(data.size).put(typeBytes).put(data).putInt(crc.value.toInt()).array())
                }
            }
        } while (type != "IEND")
    }

    private fun isPngChunkRemovable(type: String, data: ByteArray, types: Set<String>): Boolean = when (type) {
        "iCCP" -> types.contains(TYPE_ICC_PROFILE)
        "caBX" -> types.contains(TYPE_C2PA)
        "tEXt", "zTXt", "iTXt" -> {
            val keyword = String(data.takeWhile { it != 0.toByte() }.toByteArray(), Charsets.ISO_8859_1)
            when (keyword.lowercase()) {
                "xml:com.adobe.xmp", "raw profile type xmp" -> types.contains(TYPE_XMP)
                "raw profile type exif", "raw profile type app1" -> types.contains(TYPE_EXIF)
                "raw profile type iptc", "raw profile type 8bim" -> types.contains(TYPE_IPTC) || types.contains(TYPE_PHOTOSHOP_IRB)
                "raw profile type icc", "raw profile type icm" -> types.contains(TYPE_ICC_PROFILE)
                else -> types.contains(TYPE_COMMENT)
            }
        }
        // Exif, modification date and private chunks
        else -> types.contains(TYPE_EXIF)
    }

    fun cleanWebp(input: InputStream, outputFile: File, types: Set<String>, keepDate: Boolean) {
        val source = DataInputStream(input)
        val header = source.readBytes(12)
        if (String(header, 0, 4, Charsets.ISO_8859_1) != "RIFF" || String(header, 8, 4, Charsets.ISO_8859_1) != "WEBP") throw IOException("invalid WebP header")
        var remaining = (header.littleEndianInt(4).toLong() and 0xFFFFFFFFL) - 4

        var featureOffset: Int? = null
        var features = 0
        outputFile.outputStream().buffered().use { output ->
            output.write(header)
            // ignore incomplete chunk header, as some encoders yield an odd size
            while (remaining >= 8) {
                val chunkHeader = source.readBytes(8)
                val type = String(chunkHeader, 0, 4, Charsets.ISO_8859_1)
                val length = chunkHeader.littleEndianInt(4).toLong() and 0xFFFFFFFFL
                val padding = length % 2
                remaining -= 8 + length + padding
                if (remaining < -padding) throw IOException("invalid WebP chunk type=$type length=$length")

                if (type == "VP8X") {
                    // always directly after the header
                    featureOffset = header.size + chunkHeader.size
                    val data = source.readMetadata(length.toInt())
                    features = data[0].toInt()
                    output.write(chunkHeader)
                    output.write(data)
                } else if (WEBP_RENDERING_CHUNKS.contains(type)) {
                    output.write(chunkHeader)
                    source.copyBytes(output, length)
                    if (padding > 0) output.write(0)
                } else {
                    var data: ByteArray? = source.readMetadata(length.toInt())
                    when (type) {
                        "EXIF" -> if (types.contains(TYPE_EXIF)) {
                            data = MinimalExif.fromTiff(data!!, keepDate)
                            if (data == null) features = features and WEBP_FLAG_EXIF.inv()
                        }

                        "XMP " -> if (types.contains(TYPE_XMP)) {
                            data = null
                            features = features and WEBP_FLAG_XMP.inv()
                        }

                        "ICCP" -> if (types.contains(TYPE_ICC_PROFILE)) {
                            data = null
                            features = features and WEBP_FLAG_ICC.inv()
                        }

                        "C2PA" -> if (types.contains(TYPE_C2PA)) data = null
                        else -> if (types.contains(TYPE_EXIF)) data = null
                    }
                    if (data != null) {
                        output.write(ByteBuffer.allocate(8 + data.size + data.size % 2).order(ByteOrder.LITTLE_ENDIAN).put(chunkHeader, 0, 4).putInt(data.size).put(data).array())
                    }
                }
                // the last chunk may miss its padding
                if (padding > 0 && remaining >= 0) source.readByte()
            }
        }
        RandomAccessFile(outputFile, "rw").use { raf ->
            raf.seek(4)
            raf.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt((raf.length() - 8).toInt()).array())
            featureOffset?.let {
                raf.seek(it.toLong())
                raf.write(features)
            }
        }
    }

    private fun ByteArray.littleEndianInt(offset: Int) = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).getInt(offset)

    private fun DataInputStream.readBytes(length: Int) = ByteArray(length).also { readFully(it) }

    private fun DataInputStream.readMetadata(length: Int): ByteArray {
        if (length !in 0..METADATA_SIZE_MAX) throw IOException("unexpected metadata length=$length")
        return readBytes(length)
    }

    private fun InputStream.copyBytes(output: OutputStream, length: Long) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var remaining = length
        while (remaining > 0) {
            val read = read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (read < 0) throw EOFException("missing $remaining bytes")
            output.write(buffer, 0, read)
            remaining -= read
        }
    }
}
