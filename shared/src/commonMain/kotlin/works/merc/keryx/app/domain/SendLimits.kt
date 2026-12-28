package works.merc.keryx.app.domain

import works.merc.keryx.app.core.KS_SEND_MAX_BYTES
import works.merc.keryx.app.core.KS_SEND_MAX_GZ_BYTES
import works.merc.keryx.app.platform.Gzip

/**
 * The size the files this device sends are split at, [packed] and [unpacked]. A file goes beyond it only for a single row that
 * does not fit; a body never does, since it can be cut into pieces.
 *
 * @property inlineBody the largest body a delta carries itself rather than in a body file.
 */
data class SendLimits(
    val packed: Long = KS_SEND_MAX_GZ_BYTES,
    val unpacked: Long = KS_SEND_MAX_BYTES,
    val inlineBody: Long = unpacked / 4,
) {
    /** How many times too large the file at [path] is, unpacked or packed, whichever is more; at most 1 when it fits. */
    fun excessOf(path: String): Double {
        val size = fileSize(path)
        // Packing never makes a file noticeably larger, so one this small need not be packed to know.
        if (size <= minOf(packed / 100 * 99, unpacked)) return 1.0
        val gz = "$path.gz"
        try {
            Gzip.compressFile(path, gz)
            return maxOf(size.toDouble() / unpacked, fileSize(gz).toDouble() / packed)
        } finally {
            deleteBestEffort(gz)
        }
    }
}
