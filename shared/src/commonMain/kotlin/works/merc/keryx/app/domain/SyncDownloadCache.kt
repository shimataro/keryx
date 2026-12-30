package works.merc.keryx.app.domain

import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.platform.FileIO

/**
 * The cache of downloaded sync files (still gzipped) in [dir], kept until they are merged ("Downloads are kept until
 * they are merged" in `docs/sync-architecture.md`). It holds files only: which are still needed, and whether a copy is
 * sound, is [DeltaSync]'s to decide.
 *
 * Removing files, and keeping or reading a copy's revision, are best effort: a failure is logged, never thrown. [createDirectory] and
 * [storeDownloaded], which a download cannot do without, throw.
 */
internal class SyncDownloadCache(private val dir: String) {
    fun cachedPath(name: TransportFileName): String = FileIO.join(dir, name.fileName)

    fun partPath(name: TransportFileName): String = FileIO.join(dir, "${name.fileName}.part")

    /**
     * Beside the cached copy of a file of a newer transport schema: the revision of the copy it was downloaded as. No
     * transport file name ends in [CACHED_REV_SUFFIX], so it never takes another file's place.
     */
    private fun revPath(name: TransportFileName): String = FileIO.join(dir, name.fileName + CACHED_REV_SUFFIX)

    /** Creates [dir] if it is missing. Not best effort: a failure is thrown. */
    fun createDirectory() {
        SystemFileSystem.createDirectories(Path(dir))
    }

    /**
     * Moves the complete download of [name] from [partPath] to [cachedPath]. Not best effort: a failure of either step is
     * thrown. A revision left beside an earlier copy goes first, so it can never pass for this copy's ([cachedRev]).
     */
    fun storeDownloaded(name: TransportFileName) {
        FileIO.delete(revPath(name))
        SystemFileSystem.atomicMove(Path(partPath(name)), Path(cachedPath(name)))
    }

    /**
     * Writes [rev] beside the cached copy of [name] ([revPath]): to `<name>.rev.part`, moved into place only once
     * complete, so a torn write never passes for a revision. Best effort: a failure is logged and carried on from — the
     * revision still reaches the caller now, and the next sync, finding none, downloads the file again.
     */
    fun keepCachedRev(name: TransportFileName, rev: String) {
        val part = revPath(name) + ".part"
        try {
            FileIO.writeText(part, rev)
            SystemFileSystem.atomicMove(Path(part), Path(revPath(name)))
        } catch (e: Exception) {
            Log.warn(TAG, "Sync: recording which copy of $name was cached failed; the next sync downloads it again: ${e.message}")
            try {
                FileIO.delete(part)
            } catch (e: Exception) {
                Log.warn(TAG, "Sync: removing ${part.substringAfterLast('/')} failed: ${e.message}")
            }
        }
    }

    /** The revision the cached copy of [name] was downloaded as ([keepCachedRev]), or `null` when none can be read. */
    fun cachedRev(name: TransportFileName): String? =
        try {
            FileIO.readText(revPath(name))?.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            Log.warn(TAG, "Sync: reading which copy of $name was cached failed: ${e.message}")
            null
        }

    /** Removes the cached copy of [name] and the revision beside it, each best effort. */
    fun evictCached(name: TransportFileName) {
        try {
            FileIO.delete(cachedPath(name))
        } catch (e: Exception) {
            Log.warn(TAG, "Sync: removing the cached copy of $name failed: ${e.message}")
        }
        try {
            FileIO.delete(revPath(name))
        } catch (e: Exception) {
            Log.warn(TAG, "Sync: removing the cached revision of $name failed: ${e.message}")
        }
    }

    /**
     * Removes every file in [dir] whose name [keep] rejects — a copy's revision ([revPath]) judged by the
     * copy's name, so the two are kept or dropped together. Best effort ([deleteFilesBestEffort]): a failure
     * is logged and the file left for the next pass, never thrown —
     * a sync's own outcome, a disconnect or a join must not be overturned by a cache file.
     */
    fun pruneCache(keep: (String) -> Boolean) = deleteFilesBestEffort(
        dir = dir,
        listingFailed = "Sync: listing the download cache failed",
        deletingFailed = { "Sync: removing the cached file $it failed" },
    ) { !keep(it.removeSuffix(CACHED_REV_SUFFIX)) }

    private companion object {
        const val TAG = "Sync"

        /** The suffix of a cached copy's revision ([revPath]). */
        const val CACHED_REV_SUFFIX = ".rev"
    }
}
