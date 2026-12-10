package works.merc.keryx.app.platform

import works.merc.keryx.app.core.IO_CHUNK_BYTES
import java.io.EOFException
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipException

actual object Gzip {
    actual fun compressFile(sourcePath: String, destPath: String) {
        val buffer = ByteArray(IO_CHUNK_BYTES)
        File(sourcePath).inputStream().use { input ->
            GZIPOutputStream(File(destPath).outputStream()).use { output ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                }
            }
        }
    }

    actual fun decompressFile(sourcePath: String, destPath: String, maxBytes: Long) {
        val buffer = ByteArray(IO_CHUNK_BYTES)
        var total = 0L
        // The raw stream must be closed via its own `use` rather than passed inline into
        // GZIPInputStream's constructor: on a bad header that constructor throws without ever
        // closing the stream it was given, leaking the file handle (harmless on POSIX, but on
        // Windows it blocks the caller's later delete of this same path).
        File(sourcePath).inputStream().use { fis ->
            inflating { GZIPInputStream(fis) }.use { input ->
                File(destPath).outputStream().use { output ->
                    while (true) {
                        val read = inflating { input.read(buffer) }
                        if (read <= 0) break
                        total += read
                        if (total > maxBytes) {
                            throw GzipFormatException("Decompressed output exceeds the $maxBytes-byte limit")
                        }
                        output.write(buffer, 0, read)
                    }
                }
            }
        }
    }

    /**
     * Runs [block], a read from the gzip stream, turning what proves the input at fault into a [GzipFormatException]:
     * a [ZipException] (a bad header, corrupt data, a CRC or size mismatch) or an [EOFException] (the input ends
     * mid-stream). Any other failure, such as the source file's own read error, propagates as it is.
     */
    private inline fun <T> inflating(block: () -> T): T = try {
        block()
    } catch (e: ZipException) {
        throw GzipFormatException("Corrupt gzip data: ${e.message}", e)
    } catch (e: EOFException) {
        throw GzipFormatException("Unexpected end of gzip input", e)
    }
}
