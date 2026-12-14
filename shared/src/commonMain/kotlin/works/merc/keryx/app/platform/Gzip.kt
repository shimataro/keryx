package works.merc.keryx.app.platform

import kotlinx.io.IOException

/**
 * What [Gzip.decompressFile] throws when the input itself is at fault — not a gzip stream, corrupt or truncated data,
 * or output that would exceed the caller's limit — as opposed to a local I/O failure (the output cannot be created or
 * written, the input cannot be read), which surfaces as any other [IOException].
 */
class GzipFormatException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Gzip compression for the sync transport files.
 *
 * The sync compresses each delta or base before uploading it, and decompresses a downloaded
 * cloud file before handing it to the merger. Both directions stream file-to-file, matching the
 * "never hold the sync DB in memory" discipline the rest of the transfer path follows (see
 * `data/cloud/CloudFileTransfer.kt`).
 */
expect object Gzip {
    /**
     * Compresses the file at [sourcePath] into a new gzip file at [destPath], replacing it if
     * present. Throws on I/O error.
     */
    fun compressFile(sourcePath: String, destPath: String)

    /**
     * Decompresses the gzip file at [sourcePath] into [destPath], replacing it if present.
     *
     * Throws [GzipFormatException] when [sourcePath] is not a valid gzip stream (a foreign, corrupt or
     * truncated cloud file) or when the decompressed output would exceed [maxBytes] (a small,
     * highly-compressed file expanding to exhaust disk space). Only that exception may be classified
     * as the cloud data being unusable, the way an invalid SQLite header is classified elsewhere in
     * the sync flow. Any other exception — [destPath] cannot be opened or written (a full disk, say),
     * [sourcePath] cannot be read — is a local failure, and propagates as it is.
     */
    fun decompressFile(sourcePath: String, destPath: String, maxBytes: Long)
}
