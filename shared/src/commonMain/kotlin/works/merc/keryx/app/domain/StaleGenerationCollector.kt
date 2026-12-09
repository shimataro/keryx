package works.merc.keryx.app.domain

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.IOException
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_CONFIRMED
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_LOST
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_PENDING
import works.merc.keryx.app.core.SYNC_STATE_KS_STALE_DELETE_AFTER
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
 * replaced (the pointer now names another), or a generation this device created that no pointer is known to have
 * named and it is leaving — a first device's that lost the race to point at it, or whose pointer was never created or
 * written before another generation took over (a pointer write whose response was lost may have named it, but another
 * device's reset has then replaced it). The marker is an empty file ([StaleCloudFiles.markerName]) —
 * `ks-<gen>-retired.json` for a generation no pointer is known to have named, `ks-<gen>-<new>-retired.json` for one a
 * reset replaced by `<new>`, so each reset dates its own retirement — written with `create` and never deleted, so a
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
    /** This device's current generation (`ks_generation`), or `null` for none. */
    private val ownGeneration: () -> String?,
    private val testHook: () -> (suspend (SyncHookPoint, String) -> Unit)?,
) {
    /**
     * Places [generation]'s retirement marker — the reset's form naming [replacedBy] when given, else the fixed
     * one. `Ok` once it is there — written now, or already there: a conflict on `create` counts only once
     * `metadata` finds the marker, since a conflict does not prove it (Nextcloud also reports a locked folder or
     * file — a 423 from its MKCOL, temporary PUT or MOVE — as one). A conflict with no marker found, a failed
     * `metadata`, and any other failure are returned for the caller to log, so the caller's record stays and a later
     * sync tries again. Writing the empty local file the upload reads can throw an [IOException]; failing to remove
     * it afterwards is only logged, so it never replaces the outcome.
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
                is Result.Err -> if (created.exception is SyncConflictException) markerConfirmed(cloud, name, created) else created
            }
        } finally {
            try {
                FileIO.delete(path)
            } catch (e: IOException) {
                Log.warn(TAG, "Stale files: removing the marker's temporary file failed: ${e.message}")
            }
        }
    }

    /** After a conflict creating marker [name]: `Ok` if `metadata` finds it, else [conflict] or the lookup's failure. */
    private suspend fun markerConfirmed(cloud: CloudStorage, name: String, conflict: Result.Err): Result<Unit> =
        when (val meta = cloud.metadata(cloudPathOf(name))) {
            is Result.Err -> meta
            is Result.Ok -> if (meta.value != null) Result.Ok(Unit) else conflict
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

    /**
     * Records, before a reset replaces the pointer naming [old] by one naming [new], that [old] is to be marked
     * ([SYNC_STATE_KS_RETIRE_PENDING]). A record left by this device's previous reset whose new generation is [old]
     * is moved to [SYNC_STATE_KS_RETIRE_CONFIRMED] first rather than overwritten: the pointer names [old] now, so that
     * reset's write won even though its outcome was never seen (its response lost, or the process ended).
     */
    fun recordRetirePending(old: String, new: String) {
        db.transaction {
            pendingPair()?.let { previous -> if (previous.second == old) writeRetireConfirmed(retireConfirmed() + previous) }
            db.sync_stateQueries.upsert(SYNC_STATE_KS_RETIRE_PENDING, encodePair(old to new))
        }
    }

    /** Forgets a recorded retirement without marking anything (the reset is known to have lost). */
    fun clearRetirePending() {
        db.sync_stateQueries.delete(SYNC_STATE_KS_RETIRE_PENDING)
    }

    /**
     * Once the reset's pointer write has won: moves the retirement of [old], replaced by [new], from
     * [SYNC_STATE_KS_RETIRE_PENDING] to [SYNC_STATE_KS_RETIRE_CONFIRMED] in one transaction, then marks it and
     * removes it from there if that worked. A failure keeps it confirmed, for every later sync's
     * [recoverRetireConfirmed] — a later reset's record no longer overwrites it.
     */
    suspend fun completeRetirePending(cloud: CloudStorage, old: String, new: String) {
        confirm(old to new)
        markConfirmed(cloud, old to new)
    }

    /**
     * Step 1 of a sync, once the pointer is read: a retirement a reset recorded without seeing its write win (it
     * failed, or the process ended, after the pointer write was sent) is confirmed only if [pointerGeneration]
     * — `null` for no pointer — is the reset's new generation, so this device's reset won; otherwise nothing is
     * known about who won, and the record is only cleared. [recoverRetireConfirmed] then places the marker.
     */
    fun recoverRetirePending(pointerGeneration: String?) {
        val raw = db.sync_stateQueries.get(SYNC_STATE_KS_RETIRE_PENDING).executeAsOneOrNull() ?: return
        val pair = decodePair(raw)
        if (pair == null || pointerGeneration != pair.second) {
            clearRetirePending()
            return
        }
        confirm(pair)
    }

    /**
     * Step 1 of a sync, after [recoverRetirePending]: retries the marker of every retirement known to have won
     * ([SYNC_STATE_KS_RETIRE_CONFIRMED]) and forgets each one placed. No winner needs checking any more. An entry
     * that is not a pair of generation ids is dropped.
     */
    suspend fun recoverRetireConfirmed(cloud: CloudStorage) {
        val raw = db.sync_stateQueries.get(SYNC_STATE_KS_RETIRE_CONFIRMED).executeAsOneOrNull() ?: return
        val confirmed = retireConfirmed()
        if (confirmed.joinToString(LIST_SEPARATOR, transform = ::encodePair) != raw) writeRetireConfirmed(confirmed)
        for (pair in confirmed) markConfirmed(cloud, pair)
    }

    private fun confirm(pair: Pair<String, String>) {
        db.transaction {
            writeRetireConfirmed(retireConfirmed() + pair)
            clearRetirePending()
        }
    }

    private suspend fun markConfirmed(cloud: CloudStorage, pair: Pair<String, String>) {
        if (markRetiredBestEffort(cloud, pair.first, replacedBy = pair.second)) writeRetireConfirmed(retireConfirmed() - pair)
    }

    private fun pendingPair(): Pair<String, String>? =
        db.sync_stateQueries.get(SYNC_STATE_KS_RETIRE_PENDING).executeAsOneOrNull()?.let(::decodePair)

    private fun retireConfirmed(): Set<Pair<String, String>> =
        db.sync_stateQueries.get(SYNC_STATE_KS_RETIRE_CONFIRMED).executeAsOneOrNull()
            ?.split(LIST_SEPARATOR)
            ?.mapNotNullTo(linkedSetOf(), ::decodePair)
            .orEmpty()

    private fun writeRetireConfirmed(pairs: Set<Pair<String, String>>) {
        if (pairs.isEmpty()) {
            db.sync_stateQueries.delete(SYNC_STATE_KS_RETIRE_CONFIRMED)
        } else {
            db.sync_stateQueries.upsert(SYNC_STATE_KS_RETIRE_CONFIRMED, pairs.joinToString(LIST_SEPARATOR, transform = ::encodePair))
        }
    }

    private fun encodePair(pair: Pair<String, String>): String = "${pair.first}$PENDING_SEPARATOR${pair.second}"

    private fun decodePair(raw: String): Pair<String, String>? {
        val parts = raw.split(PENDING_SEPARATOR)
        val old = parts.getOrNull(0)?.takeIf(TransportFileName::isSyncId)
        val new = parts.getOrNull(1)?.takeIf(TransportFileName::isSyncId)
        return if (parts.size == 2 && old != null && new != null) old to new else null
    }

    // ---- A generation that lost the pointer write ----

    /**
     * Marks [generation], which this device created and then lost the pointer write for (a first device's
     * creation, or a reset's replacement), or is leaving with no pointer known to have named it (`ks_pointer_rev`
     * unset — a pointer write whose response was lost may have named it before another device's reset replaced it).
     * Recorded in
     * [SYNC_STATE_KS_RETIRE_LOST] before the marker is tried; only [recoverRetireLost] forgets it, once the marker is
     * placed, this device has left the generation **and** the pointer does not name it. Here the generation is always
     * the one this device has just been in, so it is never forgotten here: a failed marker is retried by the next
     * sync's [recoverRetireLost], and until then [isRecordedLost] keeps this device from pointing at the generation
     * again — even with the marker placed, since a listing that lags can still hide a marker just placed from
     * [isRetired].
     */
    suspend fun markLostGeneration(cloud: CloudStorage, generation: String) {
        writeRetireLost(retireLost() + generation)
        markRetiredBestEffort(cloud, generation)
    }

    /**
     * Step 1 of a sync, once the pointer is read: retries the marker of every generation [markLostGeneration]
     * recorded, and forgets each one placed that is neither this device's generation nor [pointerGeneration], the
     * generation the pointer this sync just read names (`null` for no pointer). One that is still this device's only
     * has its marker tried again (it is already there, so the attempt is an "already there"), and is forgotten by the
     * first sync after this device joins another generation — normally the next attempt. One the pointer names
     * (Google Drive's duplicate pointer, say) stays recorded, so the same attempt's listing knows it is retired
     * ([isRecordedLost]) and repairs it even when the marker just placed is not listed yet; the sync after the repair
     * reads a pointer naming the replacement and forgets it. No winner needs checking: unlike a reset's `<old>|<new>`
     * pair, which waits until its pointer write is known to have won, the marker retires a generation this device has
     * lost or is leaving whatever any pointer write's outcome, and one a pointer still names is repaired. An entry
     * that is not a generation id is dropped.
     */
    suspend fun recoverRetireLost(cloud: CloudStorage, pointerGeneration: String?) {
        val raw = db.sync_stateQueries.get(SYNC_STATE_KS_RETIRE_LOST).executeAsOneOrNull() ?: return
        val pending = retireLost()
        if (pending.joinToString(LIST_SEPARATOR) != raw) writeRetireLost(pending)
        for (generation in pending) {
            val placed = markRetiredBestEffort(cloud, generation)
            if (placed && generation != ownGeneration() && generation != pointerGeneration) {
                writeRetireLost(retireLost() - generation)
            }
        }
    }

    /**
     * Whether [generation] lost the pointer write here and is still recorded ([markLostGeneration]): its marker may
     * not be placed yet, this device has not left it since, or the pointer last read named it.
     */
    fun isRecordedLost(generation: String): Boolean = generation in retireLost()

    private fun retireLost(): Set<String> =
        db.sync_stateQueries.get(SYNC_STATE_KS_RETIRE_LOST).executeAsOneOrNull()
            ?.split(LIST_SEPARATOR)
            ?.filterTo(linkedSetOf(), TransportFileName::isSyncId)
            .orEmpty()

    private fun writeRetireLost(generations: Set<String>) {
        if (generations.isEmpty()) {
            db.sync_stateQueries.delete(SYNC_STATE_KS_RETIRE_LOST)
        } else {
            db.sync_stateQueries.upsert(SYNC_STATE_KS_RETIRE_LOST, generations.joinToString(LIST_SEPARATOR))
        }
    }

    // ---- Deleting ----

    /**
     * Deletes [doomed] ([StaleCloudFiles.deletable] of this sync's listing). Runs only at the end of a
     * sync that got past folding, and like folding only while [compactionAllowed]. The pointer is read
     * again first: if it is no longer [pointerRev], the revision this sync worked with, nothing is
     * deleted this time. Best effort: a failure is logged, and a later sync tries again. Each name tried, deleted or
     * not, is recorded in [SYNC_STATE_KS_STALE_DELETE_AFTER], so the next sync's [StaleCloudFiles.deletable] goes on
     * after it and comes back to a failed one only once it has gone round the rest.
     *
     * The re-read does not cover a pointer rewritten during the deletions: no provider offers a delete conditional
     * on another file's revision. This build never points again at a generation whose marker is 30 days old (it
     * re-creates a pointer only where none exists, and [isRetired] long sees so old a marker), so only an earlier
     * build or a hand-made change can name one meanwhile — left to [DeltaSync]'s self-repair and `docs/known-issues.md`.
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
            db.sync_stateQueries.upsert(SYNC_STATE_KS_STALE_DELETE_AFTER, name)
        }
    }

    private companion object {
        const val TAG = "Sync"
        const val PENDING_SEPARATOR = "|"
        const val LIST_SEPARATOR = ","
    }
}
