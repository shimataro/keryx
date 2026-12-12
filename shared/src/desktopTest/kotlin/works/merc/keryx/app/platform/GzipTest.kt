package works.merc.keryx.app.platform

import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * Gzip is the only thing standing between a downloaded cloud file and disk: a small, highly
 * compressed payload can expand enormously, so `decompressFile` must reject that before it
 * exhausts disk rather than after.
 */
class GzipTest {

    private fun tempFile(suffix: String): File =
        File.createTempFile("keryx-gzip-test-", suffix).apply { deleteOnExit() }

    @Test
    fun decompressionWithinTheLimitRoundTrips() {
        val original = ByteArray(64 * 1024) { it.toByte() }
        val src = tempFile(".bin").apply { writeBytes(original) }
        val gz = tempFile(".gz")
        Gzip.compressFile(src.absolutePath, gz.absolutePath)
        val dest = tempFile(".bin")

        Gzip.decompressFile(gz.absolutePath, dest.absolutePath, maxBytes = original.size.toLong())

        assertContentEquals(original, dest.readBytes())
    }

    @Test
    fun decompressionExceedingTheLimitThrows() {
        // Highly repetitive input compresses to a small fraction of its size, so a tiny gzip file
        // can still exceed a limit set below its true decompressed size.
        val original = ByteArray(1024 * 1024) // 1 MB of zero bytes
        val src = tempFile(".bin").apply { writeBytes(original) }
        val gz = tempFile(".gz")
        Gzip.compressFile(src.absolutePath, gz.absolutePath)
        val dest = tempFile(".bin")

        assertFailsWith<GzipFormatException> {
            Gzip.decompressFile(gz.absolutePath, dest.absolutePath, maxBytes = 100 * 1024)
        }
    }

    @Test
    fun aFileThatIsNotGzipIsAFormatError() {
        val notGzip = tempFile(".gz").apply { writeBytes(Random(5).nextBytes(4 * 1024)) }

        assertFailsWith<GzipFormatException> {
            Gzip.decompressFile(notGzip.absolutePath, tempFile(".bin").absolutePath, maxBytes = Long.MAX_VALUE)
        }
    }

    @Test
    fun aTruncatedFileIsAFormatError() {
        val src = tempFile(".bin").apply { writeBytes(Random(4).nextBytes(64 * 1024)) }
        val gz = tempFile(".gz")
        Gzip.compressFile(src.absolutePath, gz.absolutePath)
        val truncated = tempFile(".gz").apply { writeBytes(gz.readBytes().copyOf(100)) }

        assertFailsWith<GzipFormatException> {
            Gzip.decompressFile(truncated.absolutePath, tempFile(".bin").absolutePath, maxBytes = Long.MAX_VALUE)
        }
    }

    @Test
    fun anUnwritableDestinationIsALocalFailure() {
        val src = tempFile(".bin").apply { writeBytes(ByteArray(1024)) }
        val gz = tempFile(".gz")
        Gzip.compressFile(src.absolutePath, gz.absolutePath)
        // A directory where the output should go: the output cannot be written, which is not the input's fault.
        val dest = Files.createTempDirectory("keryx-gzip-test-dir-").toFile()
        try {
            val thrown = assertFailsWith<IOException> {
                Gzip.decompressFile(gz.absolutePath, dest.absolutePath, maxBytes = Long.MAX_VALUE)
            }
            assertFalse(thrown is GzipFormatException, "A local write failure is not a format error: $thrown")
        } finally {
            dest.deleteRecursively()
        }
    }
}
