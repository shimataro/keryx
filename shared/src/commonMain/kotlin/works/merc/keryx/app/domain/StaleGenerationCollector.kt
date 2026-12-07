package works.merc.keryx.app.domain

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_PENDING
import works.merc.keryx.app.core.SyncConflictException
import works.merc.keryx.app.core.valueOrElse
import works.merc.keryx.app.data.cloud.CloudStorage
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.platform.FileIO

/**
 * The cloud side of "Stale Generations and Archives" in `docs/sync-architecture.md`: placing a
 * generation's retirement marker, finishing a reset's marker left unplaced, refusing to point at a
 * retired generation again, and deleting what [StaleCloudFiles] selects. [DeltaSync] calls in only
 * under [SyncRepository]'s mutex, so nothing here runs concurrently with itself.
 *
 * A generation is marked only once it is known never to be pointed at again: the generation a reset
 * replaced (the pointer now names another), or the generation a first device created and lost the race
 * to point at (only this device ever knew of it). The marker is a fixed-name empty file
 * ([StaleCloudFiles.markerName]), written with `create` and never deleted, so a second write is merely
 * "already there", and a device that finds it before pointing at its own generation again
 * ([isRetired]) never does — the files go only once the marker is 30 days old, by which time it has long
 * been visible.
 */
internal class StaleGenerationCollector(
    private val db: KeryxDatabase,
    private val tempDir: String,
    /** Whether folding — and so deleting — may run now ([NetworkUsagePolicy.compactionAllowed]). */
    private val compactionAllowed: suspend () -> Boolean,
    private val testHook: () -> (suspend (SyncHookPoint, String) -> Unit)?,
) {
    /**
     * Places [generation]'s retirement marker. `Ok` once it is there — written now, or already there
     * (a conflict on `create`); any other failure is returned for the caller to log.
     */
    suspend fun markRetired(cloud: CloudStorage, generation: String): Result<Unit> {
        val name = StaleCloudFiles.markerName(generation)
        val path = FileIO.join(tempDir, "ks-retired-marker.json")
        try {
            FileIO.writeText(path, "")
            testHook()?.invoke(SyncHookPoint.BEFORE_RETIRED_MARKER, name)
            return when (val created = cloud.create(cloudPathOf(name), path)) {
                is Result.Ok -> {
                    Log.info(TAG, "Stale files: marked generation $generation as retired")
                    Result.Ok(Unit)
                }
                is Result.Err -> if (created.exception is SyncConflictException) Result.Ok(Unit) else created
            }
        } finally {
            FileIO.delete(path)
        }
    }

    /** [markRetired], logging a failure instead of returning it: a missing marker only keeps the files. */
    suspend fun markRetiredBestEffort(cloud: CloudStorage, generation: String): Boolean =
        when (val marked = markRetired(cloud, generation)) {
            is Result.Ok -> true
            is Result.Err -> {
                Log.warn(TAG, "Stale files: marking generation $generation as retired failed: ${marked.exception.message}")
                false
            }
        }

    /**
     * Whether [generation] carries a retirement marker — checked before this device points at its own
     * generation again with no pointer in the cloud, so a retired generation is never made current.
     */
    suspend fun isRetired(cloud: CloudStorage, generation: String): Result<Boolean> {
        val meta = cloud.metadata(cloudPathOf(StaleCloudFiles.markerName(generation))).valueOrElse {
            Log.error(TAG, "Sync: checking whether generation $generation is retired failed: ${it.exception.message}")
            return it
        }
        return Result.Ok(meta != null)
    }

    // ---- A reset's retirement ----

    /** Records, before a reset replaces the pointer naming [old] by one naming [new], that [old] is to be marked. */
    fun recordRetirePending(old: String, new: String) {
        db.sync_stateQueries.upsert(SYNC_STATE_KS_RETIRE_PENDING, "$old$PENDING_SEPARATOR$new")
    }

    /** Forgets a recorded retirement without marking anything (the reset is known to have lost). */
    fun clearRetirePending() {
        db.sync_stateQueries.delete(SYNC_STATE_KS_RETIRE_PENDING)
    }

    /**
     * Marks [old] once the reset has replaced the pointer, and forgets the record if that worked. A
     * failure keeps it, for the next sync's [recoverRetirePending].
     */
    suspend fun completeRetirePending(cloud: CloudStorage, old: String) {
        if (markRetiredBestEffort(cloud, old)) clearRetirePending()
    }

    /**
     * Step 1 of a sync, once the pointer is read: a retirement a reset recorded but did not mark (it
     * failed, or the process ended, after the pointer write was sent) is marked only if [pointerGeneration]
     * — `null` for no pointer — is the reset's new generation, so this device's reset won; otherwise
     * nothing is known about who won, and the record is only cleared. A failed marker write keeps the
     * record for the next sync.
     */
    suspend fun recoverRetirePending(cloud: CloudStorage, pointerGeneration: String?) {
        val raw = db.sync_stateQueries.get(SYNC_STATE_KS_RETIRE_PENDING).executeAsOneOrNull() ?: return
        val parts = raw.split(PENDING_SEPARATOR)
        val old = parts.getOrNull(0)?.takeIf(TransportFileName::isSyncId)
        val new = parts.getOrNull(1)?.takeIf(TransportFileName::isSyncId)
        if (parts.size != 2 || old == null || new == null || pointerGeneration != new) {
            clearRetirePending()
            return
        }
        completeRetirePending(cloud, old)
    }

    // ---- Deleting ----

    /**
     * Deletes [doomed] ([StaleCloudFiles.deletable] of this sync's listing). Runs only at the end of a
     * sync that got past folding, and like folding only while [compactionAllowed]. The pointer is read
     * again first: if it is no longer [pointerRev], the revision this sync worked with, nothing is
     * deleted this time. Best effort: a failure is logged, and a later sync tries again.
     */
    suspend fun collect(cloud: CloudStorage, doomed: List<String>, pointerRev: String?) {
        if (doomed.isEmpty() || !compactionAllowed()) return
        if (pointerRev == null) return
        when (val pointer = cloud.metadata(SYNC_POINTER_PATH)) {
            is Result.Err -> {
                Log.warn(TAG, "Stale files: reading the pointer failed: ${pointer.exception.message}")
                return
            }
            is Result.Ok -> if (pointer.value?.rev != pointerRev) {
                Log.info(TAG, "Stale files: the pointer changed during this sync; deleting nothing")
                return
            }
        }
        for (name in doomed) {
            currentCoroutineContext().ensureActive()
            testHook()?.invoke(SyncHookPoint.BEFORE_STALE_DELETE, name)
            when (val r = cloud.delete(cloudPathOf(name))) {
                is Result.Ok -> Log.info(TAG, "Stale files: deleted $name")
                is Result.Err -> Log.warn(TAG, "Stale files: deleting $name failed: ${r.exception.message}")
            }
        }
    }

    private companion object {
        const val TAG = "Sync"
        const val PENDING_SEPARATOR = "|"
    }
}
