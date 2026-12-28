package works.merc.keryx.app.domain

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import works.merc.keryx.app.core.KS_RECEIPT_MARKER_MAX_BYTES
import works.merc.keryx.app.core.KS_RETIRED_MARKER_CURRENT_TAG
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_AFTER_RECEIVE
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_CONFIRMED
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_LOST
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_LOST_AFTER_SEND
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_PENDING
import works.merc.keryx.app.core.SYNC_STATE_KS_STALE_DELETE_AFTER
import works.merc.keryx.app.core.SyncConflictException
import works.merc.keryx.app.data.cloud.CloudStorage
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.platform.FileIO

/**
 * The cloud side of "Stale Generations and Archives" in `docs/sync-architecture.md`: placing a
 * generation's retirement marker, finishing a reset's marker left unplaced, and deleting what [StaleCloudFiles]
 * selects. [DeltaSync] calls in only
 * under [SyncRepository]'s mutex, so nothing here runs concurrently with itself.
 *
 * A generation is marked only once it is known never to be pointed at again: the generation a reset
 * replaced (the pointer now names another), a generation this device created that no pointer is known to have
 * named and it is leaving — a first device's that lost the race to point at it, or whose pointer was never created or
 * written before another generation took over (a pointer write whose response was lost may have named it, but another
 * device's reset has then replaced it) —, or this device's own generation that no pointer names any more, which it
 * leaves for a new one rather than pointing at it again. The marker is an empty file ([StaleCloudFiles.markerName]) —
 * `ks-<gen>-v4-retired.json` for a generation no pointer is known to have named, `ks-<gen>-<new>-v4-retired.json` for one a
 * reset replaced by `<new>`, so each reset dates its own retirement — written with `create` and never deleted, so a
 * second write of the same name is merely "already there". Only this form ([KS_RETIRED_MARKER_CURRENT_TAG]) lets a
 * file of transport format 4 or later go ([StaleCloudFiles.deletable]): each marker placed here follows a receive from
 * the generation, or retires one a reset discards or only this device wrote into. This build never points at a generation that already
 * has files with no pointer in place — [DeltaSync] replaces it instead — so it never makes a retired generation
 * current again, marker or not. A pointer that names one anyway (an earlier build re-creating a removed pointer,
 * Google Drive's duplicate pointer) is repaired by the next listing that shows the marker, replacing the generation
 * as a reset does ([DeltaSync]'s self-repair).
 */
internal class StaleGenerationCollector(
    private val db: KeryxDatabase,
    private val tempDir: String,
    /** Whether folding — and so deleting — may run now ([NetworkUsagePolicy.compactionAllowed]). */
    private val compactionAllowed: suspend () -> Boolean,
    /** This device's current generation (`ks_generation`), or `null` for none. */
    private val ownGeneration: () -> String?,
    private val testHook: () -> (suspend (SyncHookPoint, String) -> Unit)?,
    /**
     * The largest receipt marker body written ([markReceivedBestEffort]) and read ([receiptBodies]): always
     * [KS_RECEIPT_MARKER_MAX_BYTES] but in tests, which lower it to exercise the split without writing megabytes.
     */
    private val receiptMaxBodyBytes: Long = KS_RECEIPT_MARKER_MAX_BYTES,
) {
    /**
     * Places [generation]'s retirement marker — the reset's form naming [replacedBy] when given, else the fixed
     * one. `Ok` once it is there — written now, or already there: a conflict on `create` counts only once
     * `metadata` finds the marker, since a conflict alone is not taken as proof (a storage may answer one having
     * written nothing; see "Only what every cloud storage offers" in `docs/sync-architecture.md`). A conflict with
     * no marker found, a failed `metadata`, and any other failure are returned for the caller to log, so the caller's record stays and a later
     * sync tries again. Writing the empty local file the upload reads can throw an [IOException]; failing to remove
     * it afterwards is only logged, so it never replaces the outcome.
     */
    suspend fun markRetired(cloud: CloudStorage, generation: String, replacedBy: String? = null): Result<Unit> {
        val name = if (replacedBy == null) {
            StaleCloudFiles.markerName(generation)
        } else {
            StaleCloudFiles.markerName(generation, replacedBy)
        }
        return placeMarker(cloud, name, generation)
    }

    /**
     * Places the receipt markers of [generation], an orphaned generation this device received in full and sent what it
     * holds into [into] ([StaleCloudFiles.receiptMarkerName]), their bodies together naming [files]: one marker per part
     * of [StaleCloudFiles.receiptParts], so every body stays within [receiptMaxBodyBytes] and every device reads what
     * this one placed. Each is placed the way [markRetired] places a retirement marker, and a failure is logged instead
     * of returned, as [markRetiredBestEffort] does. `true` only once every part is placed; the parts placed stay
     * (receipts are never deleted), and the next sync — the generation not covered yet — places the rest, finding the
     * placed ones "already there", since the same [files] give the same parts. A placed part's body is known from then
     * on without a download ([receiptBodies]).
     */
    suspend fun markReceivedBestEffort(cloud: CloudStorage, generation: String, into: String, files: Set<String>): Boolean {
        var allPlaced = true
        for (part in StaleCloudFiles.receiptParts(files, receiptMaxBodyBytes)) {
            val name = StaleCloudFiles.receiptMarkerName(generation, into, part)
            val placed = try {
                placeMarker(cloud, name, generation, StaleCloudFiles.receiptBody(part))
            } catch (e: IOException) {
                Log.warn(TAG, "Stale files: writing generation $generation's receipt marker $name locally failed: ${e.message}")
                allPlaced = false
                continue
            }
            when (placed) {
                is Result.Ok -> receiptBodyCache[name] = part
                is Result.Err -> {
                    Log.warn(TAG, "Stale files: placing generation $generation's receipt marker $name failed: ${placed.exception.message}")
                    allPlaced = false
                }
            }
        }
        return allPlaced
    }

    /**
     * The receipt markers' bodies read so far, by marker name ([receiptBodies]). A receipt's name carries its body's hash,
     * so a name always stands for one body and an entry never goes out of date; only names no longer asked for are
     * dropped.
     */
    private val receiptBodyCache = mutableMapOf<String, Set<String>>()

    /**
     * The files each receipt marker in [names] accounts for ([StaleCloudFiles.receiptFiles]): read from the cloud once
     * and remembered by name. A body that cannot be trusted — its hash not the name's, unparsable, larger than
     * [receiptMaxBodyBytes] ([KS_RECEIPT_MARKER_MAX_BYTES]; this build's writer splits a receipt to stay within it, so
     * only a damaged or foreign body is larger) — accounts for nothing (an empty set, remembered too); one whose download failed is
     * `null` (logged, tried again by the next sync). Entries for names not in [names] are forgotten.
     */
    suspend fun receiptBodies(cloud: CloudStorage, names: Set<String>): Map<String, Set<String>?> {
        receiptBodyCache.keys.retainAll(names)
        val bodies = mutableMapOf<String, Set<String>?>()
        for (name in names.sorted()) {
            receiptBodyCache[name]?.let { bodies[name] = it; continue }
            val path = FileIO.join(tempDir, "ks-receipt-marker.json")
            try {
                when (val downloaded = cloud.download(cloudPathOf(name), path)) {
                    is Result.Err -> {
                        Log.warn(TAG, "Stale files: reading receipt marker $name failed; trying again next sync: ${downloaded.exception.message}")
                        bodies[name] = null
                    }
                    is Result.Ok -> {
                        val size = SystemFileSystem.metadataOrNull(Path(path))?.size ?: 0L
                        val files = if (size > receiptMaxBodyBytes) null else StaleCloudFiles.receiptFiles(name, FileIO.readText(path).orEmpty())
                        if (files == null) Log.warn(TAG, "Stale files: receipt marker $name cannot be trusted; it accounts for no file")
                        receiptBodyCache[name] = files.orEmpty()
                        bodies[name] = files.orEmpty()
                    }
                }
            } catch (e: IOException) {
                Log.warn(TAG, "Stale files: reading receipt marker $name locally failed; trying again next sync: ${e.message}")
                bodies[name] = null
            } finally {
                try {
                    FileIO.delete(path)
                } catch (e: IOException) {
                    Log.warn(TAG, "Stale files: removing the receipt marker's temporary file failed: ${e.message}")
                }
            }
        }
        return bodies
    }

    private suspend fun placeMarker(cloud: CloudStorage, name: String, generation: String, body: String = ""): Result<Unit> {
        val path = FileIO.join(tempDir, "ks-retired-marker.json")
        try {
            FileIO.writeText(path, body)
            testHook()?.invoke(SyncHookPoint.BEFORE_RETIRED_MARKER, name)
            return when (val created = cloud.create(cloudPathOf(name), path)) {
                is Result.Ok -> {
                    Log.info(TAG, "Stale files: placed $name for generation $generation")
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

    /**
     * Whether a lookup by name ([CloudStorage.metadata]) finds marker [name] — the confirmation [markerConfirmed] takes
     * after a conflict: `Ok(true)` found, `Ok(false)` confirmed absent. A failed lookup is returned as the failure it
     * is, never taken as an absence.
     */
    suspend fun markerPresent(cloud: CloudStorage, name: String): Result<Boolean> =
        when (val meta = cloud.metadata(cloudPathOf(name))) {
            is Result.Err -> meta
            is Result.Ok -> Result.Ok(meta.value != null)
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

    // ---- A reset's retirement ----

    /**
     * A retirement recorded before its pointer write ([SYNC_STATE_KS_RETIRE_PENDING]): [old] to be marked as replaced
     * by [new] once the write is known to have won ([SYNC_STATE_KS_RETIRE_CONFIRMED]), or, with [afterReceive] (a move
     * from transport format 3, which may have received only part of [old], or a self-repair of a generation awaiting this
     * device's receipt), to wait instead for this device's receipt
     * marker of [old] once it has received every file of it ([SYNC_STATE_KS_RETIRE_AFTER_RECEIVE]).
     */
    private class PendingRetirement(val old: String, val new: String, val afterReceive: Boolean) {
        val pair: Pair<String, String> get() = old to new
    }

    /**
     * Records, before a reset replaces the pointer naming [old] by one naming [new], that [old] is to be marked
     * ([SYNC_STATE_KS_RETIRE_PENDING]) — once the write is known to have won, or with [afterReceive] (a move from
     * transport format 3, or a self-repair of a generation in [awaitingReceipt]) only once its files have been received too ([SYNC_STATE_KS_RETIRE_AFTER_RECEIVE]). A record
     * left by this device's previous reset whose new generation is [old] is confirmed first rather than overwritten
     * ([confirm]): the pointer names [old] now, so that reset's write won even though its outcome was never seen (its
     * response lost, or the process ended).
     */
    fun recordRetirePending(old: String, new: String, afterReceive: Boolean = false) {
        db.transaction {
            pendingRetirement()?.let { previous -> if (previous.new == old) confirmInTransaction(previous) }
            db.sync_stateQueries.upsert(SYNC_STATE_KS_RETIRE_PENDING, encodePending(PendingRetirement(old, new, afterReceive)))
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
     * [recoverRetireConfirmed] — a later reset's record no longer overwrites it. A retirement recorded to wait for the
     * receive ([recordRetirePending]'s `afterReceive`) moves to [SYNC_STATE_KS_RETIRE_AFTER_RECEIVE] instead, and is
     * not marked here: it waits for this device's receipt marker ([awaitingReceipt]).
     */
    suspend fun completeRetirePending(cloud: CloudStorage, old: String, new: String) {
        val afterReceive = pendingRetirement()?.takeIf { it.pair == old to new }?.afterReceive == true
        confirm(PendingRetirement(old, new, afterReceive))
        if (!afterReceive) markConfirmed(cloud, old to new)
    }

    /**
     * Step 1 of a sync, once the pointer is read: a retirement a reset recorded without seeing its write win (it
     * failed, or the process ended, after the pointer write was sent) is confirmed only if [pointerGeneration]
     * — `null` for no pointer — is the reset's new generation, so this device's reset won; otherwise nothing is
     * known about who won, and the record is only cleared. [recoverRetireConfirmed] then places the marker.
     */
    fun recoverRetirePending(pointerGeneration: String?) {
        val raw = db.sync_stateQueries.get(SYNC_STATE_KS_RETIRE_PENDING).executeAsOneOrNull() ?: return
        val pending = decodePending(raw)
        if (pending == null || pointerGeneration != pending.new) {
            clearRetirePending()
            return
        }
        confirm(pending)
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

    private fun confirm(pending: PendingRetirement) {
        db.transaction {
            confirmInTransaction(pending)
            clearRetirePending()
        }
    }

    /** Records [pending] as won: confirmed, or — waiting for its receive — in [SYNC_STATE_KS_RETIRE_AFTER_RECEIVE]. */
    private fun confirmInTransaction(pending: PendingRetirement) {
        if (pending.afterReceive) {
            writePairs(SYNC_STATE_KS_RETIRE_AFTER_RECEIVE, retireAfterReceive() + pending.pair)
        } else {
            writeRetireConfirmed(retireConfirmed() + pending.pair)
        }
    }

    private suspend fun markConfirmed(cloud: CloudStorage, pair: Pair<String, String>) {
        if (markRetiredBestEffort(cloud, pair.first, replacedBy = pair.second)) writeRetireConfirmed(retireConfirmed() - pair)
    }

    private fun pendingRetirement(): PendingRetirement? =
        db.sync_stateQueries.get(SYNC_STATE_KS_RETIRE_PENDING).executeAsOneOrNull()?.let(::decodePending)

    // ---- A generation left after receiving from it, retired by this device's receipt ----

    /**
     * The retirements of a move from transport format 3, or of a self-repair of a generation in [awaitingReceipt], whose
     * pointer write is known to have won, waiting for this device's receipt marker of the generation replaced ([SYNC_STATE_KS_RETIRE_AFTER_RECEIVE]): `<old>` to `<new>`
     * pairs. An entry that is not a pair of generation ids is dropped when the record is next written.
     */
    fun retireAfterReceive(): Set<Pair<String, String>> = readPairs(SYNC_STATE_KS_RETIRE_AFTER_RECEIVE)

    /**
     * The generations this device left after receiving from them and retires with a receipt marker of its own
     * ([DeltaSync]'s `markReceivedGenerations`) rather than a retirement marker: a move's old generation
     * ([retireAfterReceive]) and a generation recorded by [recordLostGenerationAfterSend]. A receipt names the generation
     * what it held was sent into and counts only while the pointer names that one ([StaleCloudFiles.countedReceipts]),
     * so a send into a generation a reset discarded never lets the generation left go.
     */
    fun awaitingReceipt(): Set<String> = retireAfterReceive().mapTo(linkedSetOf()) { it.first } + retireLostAfterSend()

    /**
     * Once every part of this device's receipt marker of [generation] is placed: forgets every record that kept it
     * waiting for one — its move's retirement ([SYNC_STATE_KS_RETIRE_AFTER_RECEIVE]), and its entry in
     * [SYNC_STATE_KS_RETIRE_LOST] with [SYNC_STATE_KS_RETIRE_LOST_AFTER_SEND] — in one transaction. The receipt itself now
     * keeps a pointer naming [generation] repaired ([StaleCloudFiles.isRetiredIn]), as the lost record did.
     */
    fun settleReceipted(generation: String) {
        db.transaction {
            writePairs(SYNC_STATE_KS_RETIRE_AFTER_RECEIVE, retireAfterReceive().filterNotTo(linkedSetOf()) { it.first == generation })
            writeIds(SYNC_STATE_KS_RETIRE_LOST_AFTER_SEND, retireLostAfterSend() - generation)
            writeRetireLost(retireLost() - generation)
        }
    }

    /**
     * Drops every move's retirement waiting for its receipt whose old generation [isGone] says can no longer be told
     * received — this device joined it again, or no longer receives from it —, placing nothing: its files then stay
     * unless another marker lets them go. Used by [DeltaSync]'s join, in its transaction, and after the trailing receive.
     */
    fun dropRetireAfterReceive(isGone: (old: String) -> Boolean) {
        val pairs = retireAfterReceive()
        val kept = pairs.filterNotTo(linkedSetOf()) { isGone(it.first) }
        if (kept.size != pairs.size) writePairs(SYNC_STATE_KS_RETIRE_AFTER_RECEIVE, kept)
    }

    /**
     * Forgets every generation [recordLostGenerationAfterSend] recorded that this device no longer receives from ([isGone]
     * — its receive ended, which happens only once its files may go, so another marker already lets them), from both
     * [SYNC_STATE_KS_RETIRE_LOST_AFTER_SEND] and [SYNC_STATE_KS_RETIRE_LOST], placing nothing.
     */
    fun dropLostAwaitingReceipt(isGone: (generation: String) -> Boolean) {
        val gone = retireLostAfterSend().filterTo(linkedSetOf(), isGone)
        if (gone.isEmpty()) return
        db.transaction {
            writeIds(SYNC_STATE_KS_RETIRE_LOST_AFTER_SEND, retireLostAfterSend() - gone)
            writeRetireLost(retireLost() - gone)
        }
    }

    private fun retireConfirmed(): Set<Pair<String, String>> = readPairs(SYNC_STATE_KS_RETIRE_CONFIRMED)

    private fun writeRetireConfirmed(pairs: Set<Pair<String, String>>) = writePairs(SYNC_STATE_KS_RETIRE_CONFIRMED, pairs)

    private fun readPairs(key: String): Set<Pair<String, String>> =
        db.sync_stateQueries.get(key).executeAsOneOrNull()
            ?.split(LIST_SEPARATOR)
            ?.mapNotNullTo(linkedSetOf(), ::decodePair)
            .orEmpty()

    private fun writePairs(key: String, pairs: Set<Pair<String, String>>) {
        if (pairs.isEmpty()) {
            db.sync_stateQueries.delete(key)
        } else {
            db.sync_stateQueries.upsert(key, pairs.joinToString(LIST_SEPARATOR, transform = ::encodePair))
        }
    }

    private fun encodePair(pair: Pair<String, String>): String = "${pair.first}$PENDING_SEPARATOR${pair.second}"

    /**
     * [SYNC_STATE_KS_RETIRE_PENDING]'s value: `<old>|<new>`, with a third field [AFTER_RECEIVE_TAG] for a retirement that
     * waits for its receive. An earlier build reads only a two-field record and drops any other, which only leaves the
     * generation unmarked.
     */
    private fun encodePending(pending: PendingRetirement): String =
        encodePair(pending.pair) + if (pending.afterReceive) "$PENDING_SEPARATOR$AFTER_RECEIVE_TAG" else ""

    private fun decodePending(raw: String): PendingRetirement? {
        val afterReceive = raw.endsWith("$PENDING_SEPARATOR$AFTER_RECEIVE_TAG")
        val pair = decodePair(if (afterReceive) raw.removeSuffix("$PENDING_SEPARATOR$AFTER_RECEIVE_TAG") else raw) ?: return null
        return PendingRetirement(pair.first, pair.second, afterReceive)
    }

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
     * A generation this device leaves after receiving from it — because no pointer names it any more, or because a
     * pointer created where none was in place (`"created":true`, [SyncPointer]), or one whose `"replaced"` names another
     * generation or none, names another generation — is recorded the same way but retired by a receipt marker instead
     * ([recordLostGenerationAfterSend]). Recorded in
     * [SYNC_STATE_KS_RETIRE_LOST] before the marker is tried; only [recoverRetireLost] forgets it, once the marker is
     * placed, this device has left the generation **and** the pointer does not name it. Here the generation is always
     * the one this device has just been in, so it is never forgotten here: a failed marker is retried by the next
     * sync's [recoverRetireLost], and until then [isRecordedLost] tells a listing that has yet to show the marker
     * that a pointer naming the generation (Google Drive's duplicate pointer, say) must be repaired.
     */
    suspend fun markLostGeneration(cloud: CloudStorage, generation: String) {
        writeRetireLost(retireLost() + generation)
        markRetiredBestEffort(cloud, generation)
    }

    /**
     * Records [generation], this device's own that it is leaving after receiving from it ([DeltaSync]'s receive before
     * leaving), as lost ([SYNC_STATE_KS_RETIRE_LOST]) — so [isRecordedLost] and the repair of a pointer still naming it
     * work as for [markLostGeneration] — but places no retirement marker: what that receive merged is only in this
     * device's database until a send carries it, and a retirement marker would let the generation's files go 30 days
     * later whatever became of that send — a reset may discard the generation it went into. It also goes into
     * [SYNC_STATE_KS_RETIRE_LOST_AFTER_SEND], in the same transaction, which [recoverRetireLost] leaves alone: the
     * generation is retired by this device's receipt marker instead ([awaitingReceipt], [settleReceipted]), which counts
     * only while the pointer names the generation it was sent into. Called before the join that leaves the generation.
     */
    fun recordLostGenerationAfterSend(generation: String) {
        db.transaction {
            writeRetireLost(retireLost() + generation)
            writeIds(SYNC_STATE_KS_RETIRE_LOST_AFTER_SEND, retireLostAfterSend() + generation)
        }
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
        // A generation left after receiving from it is retired by this device's receipt marker ([awaitingReceipt]).
        val waitingForSend = retireLostAfterSend()
        for (generation in pending - waitingForSend) {
            val placed = markRetiredBestEffort(cloud, generation)
            if (placed && generation != ownGeneration() && generation != pointerGeneration) {
                writeRetireLost(retireLost() - generation)
            }
        }
    }

    /**
     * Removes [generation] from [SYNC_STATE_KS_RETIRE_LOST]: an earlier build's entry for a generation of the current
     * transport format that this build takes up for the trailing receive ([DeltaSync]'s
     * `recoverGenerationAnEarlierBuildLeft`, in its transaction). That earlier build records the generation it leaves
     * there before its own form of marker, and only its next sync would forget it; left in place, [recoverRetireLost]
     * would place this build's marker for the generation — which lets every device delete its files once old — before
     * this device has received from it, and [isRecordedLost] would take a sound generation the pointer names for a
     * retired one.
     */
    fun forgetLost(generation: String) {
        writeRetireLost(retireLost() - generation)
        writeIds(SYNC_STATE_KS_RETIRE_LOST_AFTER_SEND, retireLostAfterSend() - generation)
    }

    /**
     * Whether [generation] lost the pointer write here and is still recorded ([markLostGeneration]): its marker may
     * not be placed yet, this device has not left it since, or the pointer last read named it.
     */
    fun isRecordedLost(generation: String): Boolean = generation in retireLost()

    /**
     * The generations this device itself is retiring: those recorded in [SYNC_STATE_KS_RETIRE_LOST], and the old
     * generation of a reset's (or a self-repair's, or a move's) retirement still pending, confirmed and unmarked, or
     * waiting for its receipt. This device places
     * their markers itself — a reset discards its replaced generation, one a self-repair replaced it receives from
     * already, and one it left after receiving from it gets its receipt ([awaitingReceipt]) — so none of them is an
     * orphaned generation for it to take up ([DeltaSync]). Once that receipt is placed the generation is no longer here,
     * and should the receipt stop counting (the pointer names another generation), this device takes it up as well.
     */
    fun generationsBeingRetired(): Set<String> =
        retireLost() + retireConfirmed().map { it.first } + retireAfterReceive().map { it.first } +
            listOfNotNull(pendingRetirement()?.old)

    private fun retireLost(): Set<String> = readIds(SYNC_STATE_KS_RETIRE_LOST)

    private fun writeRetireLost(generations: Set<String>) = writeIds(SYNC_STATE_KS_RETIRE_LOST, generations)

    /**
     * The lost generations retired by this device's receipt marker ([SYNC_STATE_KS_RETIRE_LOST_AFTER_SEND]). Only those still in
     * [SYNC_STATE_KS_RETIRE_LOST] count; an entry that is not a generation id is dropped.
     */
    private fun retireLostAfterSend(): Set<String> = readIds(SYNC_STATE_KS_RETIRE_LOST_AFTER_SEND).intersect(retireLost())

    private fun readIds(key: String): Set<String> =
        db.sync_stateQueries.get(key).executeAsOneOrNull()
            ?.split(LIST_SEPARATOR)
            ?.filterTo(linkedSetOf(), TransportFileName::isSyncId)
            .orEmpty()

    private fun writeIds(key: String, generations: Set<String>) {
        if (generations.isEmpty()) {
            db.sync_stateQueries.delete(key)
        } else {
            db.sync_stateQueries.upsert(key, generations.joinToString(LIST_SEPARATOR))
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
     * on another file's revision. This build never points again at a generation that has files (with no pointer in
     * place it replaces its own rather than pointing at it), so only an earlier build or a hand-made change can name
     * one meanwhile — left to [DeltaSync]'s self-repair and `docs/known-issues.md`.
     *
     * A reset landing between the re-read and a delete needs nothing more: it reaches only the state of the serial order
     * "deletion, then reset". A reset discards what was forwarded into the generation it replaces, so a stale file this
     * sync deletes after the reset's pointer write is one that the order "deletion first" would have deleted as well, and
     * nothing the reset keeps — its own state, sent whole as its new generation's base — depends on it.
     */
    suspend fun collect(cloud: CloudStorage, doomed: List<String>, pointerRev: String?) {
        if (doomed.isEmpty() || !compactionAllowed()) return
        if (!pointerUnchanged(cloud, pointerRev)) return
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

    /** Whether the pointer still is [pointerRev], the revision this sync worked with; `false` when that cannot be told. */
    suspend fun pointerUnchanged(cloud: CloudStorage, pointerRev: String?): Boolean {
        if (pointerRev == null) return false
        return when (val pointer = cloud.metadata(SYNC_POINTER_PATH)) {
            is Result.Err -> {
                Log.warn(TAG, "Stale files: reading the pointer failed: ${pointer.exception.message}")
                false
            }
            is Result.Ok -> (pointer.value?.rev == pointerRev).also {
                if (!it) Log.info(TAG, "Stale files: the pointer changed during this sync; deleting nothing")
            }
        }
    }

    private companion object {
        const val TAG = "Sync"
        const val PENDING_SEPARATOR = "|"
        const val LIST_SEPARATOR = ","
        const val AFTER_RECEIVE_TAG = "received"
    }
}
