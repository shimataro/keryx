package works.merc.keryx.app.domain

import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import works.merc.keryx.app.core.KS_RECEIVE_MAX_BYTES
import works.merc.keryx.app.core.KS_RECEIVE_MAX_GZ_BYTES
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.MAX_SYNC_DB_SIZE_BYTES
import works.merc.keryx.app.core.hasSqliteHeader
import works.merc.keryx.app.platform.ContentDigest
import works.merc.keryx.app.platform.FileIO
import works.merc.keryx.app.platform.Gzip
import works.merc.keryx.app.platform.GzipFormatException

/** The largest sync file accepted, packed and unpacked. */
internal enum class SyncFileLimits(val packed: Long, val unpacked: Long) {
    /** A delta, a base or a segment: one article is never cut, so a row as large as a feed can make it still arrives. */
    WHOLE(MAX_SYNC_DB_SIZE_BYTES, MAX_SYNC_DB_SIZE_BYTES),

    /** A body file, whose bodies are cut into pieces. */
    PART(KS_RECEIVE_MAX_GZ_BYTES, KS_RECEIVE_MAX_BYTES),
}

/** The size of the file at [path], 0 when there is none. */
internal fun fileSize(path: String): Long = SystemFileSystem.metadataOrNull(Path(path))?.size ?: 0L

/**
 * Unpacks [gz] into [plain] and checks that it is the SQLite file whose SHA-256 starts with [hash] ("Validating Cloud
 * Files", check 3): an empty string, or what failed. Only the file's own content is such a failure — a
 * [GzipFormatException], more than [limits], a header that is not SQLite's, a hash that does not match; anything else —
 * [plain] not being writable, or reading it back failing — is a local failure and is thrown.
 */
internal suspend fun unpackSyncFile(
    gz: String,
    plain: String,
    hash: String,
    limits: SyncFileLimits,
    afterUnpack: suspend () -> Unit = {},
): String {
    if (fileSize(gz) > limits.packed) return "larger than ${limits.packed} bytes"
    try {
        Gzip.decompressFile(gz, plain, limits.unpacked)
    } catch (e: GzipFormatException) {
        return "not a valid gzip file (${e.message})"
    }
    afterUnpack()
    if (!hasSqliteHeader(plain)) return "not a SQLite file"
    // Null only when the file cannot be read: a local failure, not a mismatch.
    val digest = ContentDigest.sha256File(plain) ?: throw IllegalStateException("Could not read the unpacked file")
    return if (digest.lowercase().startsWith(hash)) "" else "hash mismatch"
}

/** Removes the temporary database at [path] and its journal, each tried on its own ([deleteBestEffort]). */
internal fun deleteDbBestEffort(path: String) {
    deleteBestEffort(path)
    deleteBestEffort("$path-journal")
}

/** Removes the temporary file at [path], a failure logged rather than thrown. */
internal fun deleteBestEffort(path: String) {
    try {
        FileIO.delete(path)
    } catch (e: Exception) {
        Log.warn("Sync", "Sync: removing the temporary file $path failed: ${e.message}")
    }
}

/**
 * Removes every file in the directory [dir] whose name [shouldDelete] accepts, each tried on its own. Nothing is thrown: a
 * failure to list the directory or in [shouldDelete] is logged as [listingFailed] and removes nothing, and a failure to
 * remove a file is logged as [deletingFailed] of its name and leaves that file.
 */
internal fun deleteFilesBestEffort(
    dir: String,
    listingFailed: String,
    deletingFailed: (name: String) -> String,
    shouldDelete: (name: String) -> Boolean,
) {
    val entries = try {
        val path = Path(dir)
        if (!SystemFileSystem.exists(path)) return
        SystemFileSystem.list(path).filter { shouldDelete(it.name) }
    } catch (e: Exception) {
        Log.warn("Sync", "$listingFailed: ${e.message}")
        return
    }
    for (path in entries) {
        try {
            SystemFileSystem.delete(path, mustExist = false)
        } catch (e: Exception) {
            Log.warn("Sync", "${deletingFailed(path.name)}: ${e.message}")
        }
    }
}
