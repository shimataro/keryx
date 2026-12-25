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
    /** The most bytes of rows a delta is begun with. The file is larger than its rows: pages are not full, and the feeds and tags have indexes. */
    val mostRowBytes: Long get() = unpacked / 4 * 3

    /**
     * The bytes of rows to begin the next file with after [target] of them fitted, the file being [excess] of what it may be:
     * more when there was room, since rows that hardly pack may be over.
     */
    fun next(target: Long, excess: Double): Long = (target / excess * 0.8).toLong().coerceIn(target, mostRowBytes)

    /**
     * How many times too large the file at [path] is, unpacked or packed, whichever is more; at most 1 when it fits — how much
     * less only with [exact], which packs a small file as well.
     */
    fun excessOf(path: String, exact: Boolean = false): Double {
        val size = fileSize(path)
        // Packing never makes a file noticeably larger, so one this small need not be packed to know.
        if (!exact && size <= minOf(packed / 100 * 99, unpacked)) return 1.0
        val gz = "$path.gz"
        try {
            Gzip.compressFile(path, gz)
            return maxOf(size.toDouble() / unpacked, fileSize(gz).toDouble() / packed)
        } finally {
            deleteBestEffort(gz)
        }
    }
}
