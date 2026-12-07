package works.merc.keryx.app.domain

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.IOException
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_LOST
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
 * to point at (only this device ever knew of it). The marker is an empty file ([StaleCloudFiles.markerName]) —
 * `ks-<gen>-retired.json` for a generation nobody pointed at, `ks-<gen>-<new>-retired.json` for one a reset
 * replaced by `<new>`, so each reset dates its own retirement — written with `create` and never deleted, so a
 * second write of the same name is merely "already there", and a device that finds one before pointing at its
 * own generation again ([isRetired]) never does — the files go only once the newest marker is 30 days old, by
 * which time it has long been visible. A marker the check does not see — placed just before it but hidden by Google
 * Drive's or OneDrive's listing lag, or placed after it but before the pointer's creation lands (no provider can make
 * the creation conditional on another file's absence) — does not stop it. The pointer then names a
 * retired generation, which the next listing that shows the marker — this device's own in the same sync, or any
 * later sync of this build — repairs by replacing the generation as a reset does ([DeltaSync]'s self-repair).
 */
internal class StaleGenerationCollector(
    private val db: KeryxDatabase,
    private val tempDir: String,
    /** Whether folding — and so deleting — may run now ([NetworkUsagePolicy.compactionAllowed]). */
    private val compactionAllowed: suspend () -> Boolean,
    private val testHook: () -> (suspend (SyncHookPoint, String) -> Unit)?,
) {
    /**
     * Places [generation]'s retirement marker — the reset's form naming [replacedBy] when given, else the fixed
     * one. `Ok` once it is there — written now, or already there (a conflict on `create`); any other failure is
     * returned for the caller to log. Writing the empty local file the upload reads can throw an [IOException];
     * failing to remove it afterwards is only logged, so it never replaces the outcome.
     */
    suspend fun markRetired(cloud: CloudStorage, generation: String, replacedBy: String? = null): Result<Unit> {
        val name = if (replacedBy == null) {
            StaleCloudFiles.markerName(generation)
        } else {
            StaleCloudFiles.markerName(generation, replacedBy)
        }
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
            try {
                FileIO.delete(path)
            } catch (e: IOException) {
                Log.warn(TAG, "Stale files: removing the marker's temporary file failed: ${e.message}")
            }
        }
    }

    /**
     * [markRetired], logging a failure instead of returning it: a missing marker only keeps the files. A local
     * I/O failure counts as one too, so it never stops the reset or sync around it (a reset's record then stays
     * for the next sync); anything else unexpected still propagates.
     */
    suspend fun markRetiredBestEffort(cloud: CloudStorage, generation: String, replacedBy: String? = null): Boolean {
        val marked = try {
            markRetired(cloud, generation, replacedBy)
        } catch (e: IOException) {
            Log.warn(TAG, "Stale files: writing generation $generation's marker locally failed: ${e.message}")
            return false
        }
        return when (marked) {
            is Result.Ok -> true
            is Result.Err -> {
                Log.warn(TAG, "Stale files: marking generation $generation as retired failed: ${marked.exception.message}")
                false
            }
        }
    }

    /**
     * Whether [generation] carries a retirement marker of either form — checked before this device points at
     * its own generation again with no pointer in the cloud, so a generation whose marker the listing shows is not
     * made current. One whose marker the listing does not show yet (its lag) or that is retired between the check and
     * the pointer's creation can be, and is then repaired — see the class comment.
     * A reset's marker names its replacement, which this device cannot know, so the markers are found by
     * listing the generation's prefix rather than by one `metadata` call; every provider lists the whole
     * folder anyway, and this runs only when the pointer is gone.
     */
    suspend fun isRetired(cloud: CloudStorage, generation: String): Result<Boolean> {
        val listed = cloud.list(TransportFileName.prefixOf(generation)).valueOrElse {
            Log.error(TAG, "Sync: checking whether generation $generation is retired failed: ${it.exception.message}")
            return it
        }
        return Result.Ok(StaleCloudFiles.isRetiredIn(listed, generation))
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
     * Marks [old] as replaced by [new] once the reset has replaced the pointer, and forgets the record if that
     * worked. A failure keeps it, for the next sync's [recoverRetirePending].
     */
    suspend fun completeRetirePending(cloud: CloudStorage, old: String, new: String) {
        if (markRetiredBestEffort(cloud, old, replacedBy = new)) clearRetirePending()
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
        completeRetirePending(cloud, old, new)
    }

    // ---- A generation that lost the pointer write ----

    /**
     * Marks [generation], which this device created and then lost the pointer write for (a first device's
     * creation, or a reset's replacement) — so nothing ever pointed at it. Recorded in
     * [SYNC_STATE_KS_RETIRE_LOST] before the marker is tried and forgotten once it is placed: a failed marker
     * is retried by the next sync's [recoverRetireLost], and meanwhile [isRecordedLost] keeps this device
     * from pointing at the generation again even if the marker is not there to find.
     */
    suspend fun markLostGeneration(cloud: CloudStorage, generation: String) {
        writeRetireLost(retireLost() + generation)
        if (markRetiredBestEffort(cloud, generation)) writeRetireLost(retireLost() - generation)
    }

    /**
     * Step 1 of a sync: retries the marker of every generation [markLostGeneration] left unmarked, and forgets
     * each one placed. No winner needs checking: nothing ever pointed at such a generation. An entry that is
     * not a generation id is dropped.
     */
    suspend fun recoverRetireLost(cloud: CloudStorage) {
        val raw = db.sync_stateQueries.get(SYNC_STATE_KS_RETIRE_LOST).executeAsOneOrNull() ?: return
        val pending = retireLost()
        if (pending.joinToString(LOST_SEPARATOR) != raw) writeRetireLost(pending)
        for (generation in pending) {
            if (markRetiredBestEffort(cloud, generation)) writeRetireLost(retireLost() - generation)
        }
    }

    /** Whether [generation] lost the pointer write here and its marker may not be placed yet ([markLostGeneration]). */
    fun isRecordedLost(generation: String): Boolean = generation in retireLost()

    private fun retireLost(): Set<String> =
        db.sync_stateQueries.get(SYNC_STATE_KS_RETIRE_LOST).executeAsOneOrNull()
            ?.split(LOST_SEPARATOR)
            ?.filterTo(linkedSetOf(), TransportFileName::isSyncId)
            .orEmpty()

    private fun writeRetireLost(generations: Set<String>) {
        if (generations.isEmpty()) {
            db.sync_stateQueries.delete(SYNC_STATE_KS_RETIRE_LOST)
        } else {
            db.sync_stateQueries.upsert(SYNC_STATE_KS_RETIRE_LOST, generations.joinToString(LOST_SEPARATOR))
        }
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
        const val LOST_SEPARATOR = ","
    }
}
