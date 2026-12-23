package works.merc.keryx.app.domain

import kotlinx.coroutines.CancellationException
import works.merc.keryx.app.core.map
import works.merc.keryx.app.data.cloud.CloudFileEntry
import works.merc.keryx.app.core.CloudDownloadTooLargeException
import works.merc.keryx.app.core.CLOUD_DB_GZ_PATH
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.CloudDataIncompatibleException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.MAX_SYNC_DB_SIZE_BYTES
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_MAX_RETRY
import works.merc.keryx.app.core.SYNC_STATE_KS_LEGACY_STUB_REV
import works.merc.keryx.app.core.SchemaVersionException
import works.merc.keryx.app.core.SyncConflictException
import works.merc.keryx.app.core.cloudBackupPath
import works.merc.keryx.app.core.hasSqliteHeader
import works.merc.keryx.app.core.onOk
import works.merc.keryx.app.core.onErr
import works.merc.keryx.app.core.KEPT_BACKUP_NUMBER_MAX
import works.merc.keryx.app.core.keptCloudBackupPath
import works.merc.keryx.app.core.valueOrElse
import works.merc.keryx.app.data.cloud.cloudFileName
import works.merc.keryx.app.data.cloud.CloudStorage
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.platform.DatabaseMerger
import works.merc.keryx.app.platform.FileIO
import works.merc.keryx.app.platform.Gzip
import works.merc.keryx.app.platform.GzipFormatException
import works.merc.keryx.app.platform.TransportFiles
import works.merc.keryx.app.platform.TransportValidation
import works.merc.keryx.app.platform.ValidationTarget
import kotlin.random.Random

/**
 * The pre-delta `keryx.db.gz` — "Migration from the Pre-Delta Format" and the legacy watch of step 1
 * of "Sync Flow" in `docs/sync-architecture.md`. [DeltaSync] calls in only under
 * [SyncRepository]'s mutex.
 *
 * Every step is safe to interrupt, because each is either idempotent or decided again from the
 * cloud on the next sync: merging a full database twice changes nothing (the merge is idempotent),
 * the stub is placed only with a revision check against the version just merged, and until this
 * device has recorded a stub revision ([SYNC_STATE_KS_LEGACY_STUB_REV]) every sync looks at the file
 * again and finishes what is left — a full database is merged and stubbed, a stub is recorded.
 */
internal class LegacyCloudFile(
    private val db: KeryxDatabase,
    private val clock: Clock,
    /** A new lowercase UUID per call: an archive's id ([cloudBackupPath]). */
    private val newId: () -> String,
    private val localDbPath: String,
    private val tempDir: String,
    private val setPhase: (SyncPhase) -> Unit,
    /**
     * Runs the given merge (which writes through its own connection, its statements ending with
     * [MARK_INDEX_PENDING_SQL]) and the post-commit steps that follow every merge — SQLDelight's
     * listeners, then the search index (`search_text` recomputed first) — mapping failures to a
     * [Result] like a receive's merge.
     */
    private val mergeAndRefresh: suspend (merge: () -> Unit) -> Result<Unit>,
    private val testHook: () -> (suspend (SyncHookPoint, String) -> Unit)?,
) {
    /** A full pre-delta database downloaded and merged in this sync, still compressed at [gzPath]. */
    class Absorbed(val gzPath: String, val rev: String)

    /** What [absorb] found at `keryx.db.gz`. */
    sealed interface Found {
        /** Nothing there (any more). */
        data object Absent : Found

        /** The stub; its revision is now recorded. */
        data object Stub : Found

        /** A full database, merged into the local database. */
        class Full(val file: Absorbed) : Found
    }

    /**
     * What a sync attempt has merged of the pre-delta files ([takeIn]), for [finish] to remove once it is sent. Left over
     * when the attempt ends before that: [discard] its [absorbed] then.
     */
    class Handoff {
        /** The full database found at `keryx.db.gz`. */
        var absorbed: Absorbed? = null

        /** The revisions of the other files of the name, one that cannot be merged included. */
        val copies = mutableSetOf<String>()

        /** Whether the last [takeIn] merged every file it found or, once [finish] has run, that checked that none is left. */
        var complete = false
    }

    /** How far [takeIn] or [finish] got with the pre-delta data in the cloud. */
    enum class Settled {
        /** Every file of the name found is taken in, or was not there: for [finish], what it left is the next sync's. */
        DONE,

        /** A transfer was not allowed. */
        DEFERRED,

        /**
         * The other files of the name could not be listed, or changed, so some may be left that are not merged: the sync
         * goes on, but [takeIn] has not received everything.
         */
        COPIES_UNKNOWN,
    }

    private var downloads = 0

    /** The stub revision this device placed or last saw, if any. */
    fun stubRev(): String? = db.sync_stateQueries.get(SYNC_STATE_KS_LEGACY_STUB_REV).executeAsOneOrNull()

    /**
     * Whether `keryx.db.gz` needs looking at: it exists with a revision other than [stubRev]. One
     * `metadata` request.
     */
    suspend fun changed(cloud: CloudStorage): Result<Boolean> {
        val meta = cloud.metadata(CLOUD_DB_GZ_PATH).valueOrElse {
            Log.error(TAG, "Sync: metadata of the pre-delta file failed: ${it.exception.message}")
            return it
        } ?: return Result.Ok(false)
        return Result.Ok(meta.rev != stubRev())
    }

    /**
     * Downloads `keryx.db.gz`, validates it ("Validating Cloud Files", the pre-delta target) and —
     * when it is a full database — merges it **with capture on**: no `sync_merging` row, so every
     * row the merge actually changes enters the outbox and reaches the other devices as a delta (a
     * joining device's full send covers them anyway). A stub's revision is recorded. A file failing
     * the gzip/header check is downloaded once more; failing again, it is corrupt.
     *
     * With [copy], another file of the name (Google Drive can hold several) is absorbed instead; a stub found there is not
     * recorded, since [stubRev] is the revision of the file a lookup by name finds.
     *
     * The returned [Found.Full]'s file is the caller's to delete ([discard]).
     */
    suspend fun absorb(cloud: CloudStorage, copy: CloudFileEntry? = null): Result<Found> {
        val n = downloads++
        val gz = FileIO.join(tempDir, "ks-legacy-$n.db.gz")
        val plain = FileIO.join(tempDir, "ks-legacy-$n.db")
        var keepGz = false
        try {
            var problem = ""
            repeat(2) { attempt ->
                setPhase(SyncPhase.DOWNLOADING)
                val downloaded = (if (copy == null) cloud.download(CLOUD_DB_GZ_PATH, gz) else cloud.downloadListed(copy, gz)).valueOrElse { failure ->
                    val current = if (copy == null) cloud.metadata(CLOUD_DB_GZ_PATH) else cloud.metadataListed(copy)
                    if (current is Result.Ok && current.value == null) return Result.Ok(Found.Absent)
                    Log.error(TAG, "Sync: download of the pre-delta file failed: ${failure.exception.message}")
                    return failure
                }
                setPhase(SyncPhase.MERGING)
                problem = try {
                    Gzip.decompressFile(gz, plain, MAX_SYNC_DB_SIZE_BYTES)
                    if (hasSqliteHeader(plain)) "" else "not a SQLite file"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: GzipFormatException) {
                    "not a valid gzip file (${e.message})"
                } catch (e: Exception) {
                    // A local failure (unpacking into [plain], or reading it back, failed), not the pre-delta file's: transient.
                    Log.error(TAG, "Sync: unpacking the pre-delta file failed locally: ${e.message}")
                    return Result.Err(CloudStorageException("Unpacking the pre-delta file failed: ${e.message}"))
                }
                if (problem.isEmpty()) {
                    testHook()?.invoke(SyncHookPoint.BEFORE_STUB_CHECK, CLOUD_DB_GZ_PATH)
                    val stub = try {
                        TransportFiles.isLegacyStub(plain)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Reading the unpacked file failed locally (not its content, which would be `false`): transient,
                        // as the unpacking is. Taken as "not the stub", the stub's user_version would read as too new.
                        Log.error(TAG, "Sync: reading the pre-delta file failed locally: ${e.message}")
                        return Result.Err(CloudStorageException("Reading the pre-delta file failed: ${e.message}"))
                    }
                    if (stub) {
                        if (copy == null) db.sync_stateQueries.upsert(SYNC_STATE_KS_LEGACY_STUB_REV, downloaded.rev)
                        return Result.Ok(Found.Stub)
                    }
                    validate(plain)?.let { return it }
                    mergeAndRefresh {
                        DatabaseMerger.merge(
                            localDbPath = localDbPath,
                            cloudDbPath = plain,
                            localSchemaVersion = KeryxDatabase.Schema.version,
                            mergeStatements = MergeSql.all + MARK_INDEX_PENDING_SQL,
                        )
                    }.valueOrElse { return it }
                    Log.info(TAG, "Merged the pre-delta cloud database (rev ${downloaded.rev})")
                    testHook()?.invoke(SyncHookPoint.AFTER_LEGACY_MERGE, CLOUD_DB_GZ_PATH)
                    keepGz = true
                    return Result.Ok(Found.Full(Absorbed(gz, downloaded.rev)))
                }
                deleteDb(plain)
                Log.warn(TAG, "The pre-delta cloud file failed its integrity check (attempt ${attempt + 1}): $problem")
            }
            return Result.Err(CloudDataIncompatibleException("Cloud file is corrupt: $problem"))
        } finally {
            deleteDb(plain)
            if (!keepGz) FileIO.delete(gz)
        }
    }

    /** "Validating Cloud Files" checks 4–9 for a pre-delta database; `null` when it passes. */
    private fun validate(plain: String): Result.Err? =
        when (val verdict = TransportFiles.validate(plain, ValidationTarget.PreDelta(KeryxDatabase.Schema.version))) {
            TransportValidation.Valid -> null
            is TransportValidation.Corrupt -> {
                Log.warn(TAG, "The pre-delta cloud file is corrupt: ${verdict.reason}")
                Result.Err(CloudDataIncompatibleException("Cloud file is corrupt"))
            }
            is TransportValidation.Undetermined -> {
                Log.warn(TAG, "The pre-delta cloud file could not be validated: ${verdict.reason}")
                Result.Err(CloudStorageException("Cloud file could not be validated"))
            }
            is TransportValidation.TooNew ->
                Result.Err(SchemaVersionException(localVersion = KeryxDatabase.Schema.version, cloudVersion = verdict.version))
        }

    /**
     * Merges what `keryx.db.gz` holds, unless it is what [stubRev] says (nothing to do), and every other file of the name
     * ([takeInCopies]), into [handoff]. Nothing is changed in the cloud: that is [finish]'s part, once a send has carried
     * what was merged, so that a device stopped in between, which may never sync again, leaves every file where another
     * device finds it. Called again with the same [handoff], it takes in only what it has not yet.
     *
     * [bulkTransferAllowed] is asked right before each download; once it says no, this stops with [Settled.DEFERRED], and
     * the next sync allowed to transfer looks again (merging a file again changes nothing).
     */
    suspend fun takeIn(cloud: CloudStorage, handoff: Handoff, bulkTransferAllowed: suspend () -> Boolean): Result<Settled> {
        val main = handoff.absorbed ?: run {
            if (!changed(cloud).valueOrElse { return it }) return Result.Ok(Settled.DONE)
            if (!bulkTransferAllowed()) return Result.Ok(Settled.DEFERRED)
            when (val found = absorb(cloud).valueOrElse { return it }) {
                Found.Absent, Found.Stub -> return Result.Ok(Settled.DONE)
                is Found.Full -> found.file.also { handoff.absorbed = it }
            }
        }
        val settled = takeInCopies(cloud, main.rev, handoff.copies, bulkTransferAllowed).valueOrElse { return it }
        handoff.complete = settled == Settled.DONE
        return Result.Ok(settled)
    }

    /**
     * Replaces `keryx.db.gz` by the stub and renames the other files of the name, once a send has carried what [takeIn]
     * merged from them into [handoff]. Only the revisions merged are touched: a file changed or added since is left as it
     * is, with the rest, for the next sync to merge. Does nothing when [takeIn] merged nothing, or not everything.
     *
     * Before the first stub this device places or sees ([stubRev] absent), the full database is the
     * original pre-delta data, so it is archived first as `keryx-archive-YYYYMMDD-HHMMSS-<id>.db.gz.bak` (`create`;
     * a failure stops here and the next sync tries again under a new id). This
     * covers a migration interrupted before its archive as well as the migration itself. A full
     * database found after a stub was known is an older build's later write, merged and not archived.
     *
     * The stub replaces the file only with a revision check against the version merged — never a
     * rename, which would let an older build's write between the check and the rename be archived
     * without being merged. A local failure preparing the stub ([prepareStub]) is a transient failure, retried by the next
     * sync. The stub's revision is recorded only after
     * the upload succeeded, so a crash in between makes the next sync download the stub and record it.
     *
     * [bulkTransferAllowed] is asked before the archive is uploaded; when it says no, this stops with [Settled.DEFERRED].
     */
    suspend fun finish(cloud: CloudStorage, handoff: Handoff, bulkTransferAllowed: suspend () -> Boolean): Result<Settled> {
        val merged = handoff.absorbed ?: return Result.Ok(Settled.DONE)
        if (!handoff.complete) return Result.Ok(Settled.COPIES_UNKNOWN)
        val stub = FileIO.join(tempDir, "ks-legacy-stub.db")
        val stubGz = "$stub.gz"
        try {
            // Before the stub: once it is in place, no device looks for other files of the name any more. Before the
            // archive too, which a sync failing here would otherwise upload again each time.
            // Until the stub's revision check has passed: this may end at any step before it, not knowing what changed since.
            handoff.complete = false
            if (!renameCopies(cloud, merged.rev, handoff.copies).valueOrElse { return it }) return Result.Ok(Settled.COPIES_UNKNOWN)
            if (stubRev() == null) {
                if (!bulkTransferAllowed()) return Result.Ok(Settled.DEFERRED)
                backup(cloud, merged.gzPath).valueOrElse { return it }
            }
            prepareStub(stub, stubGz).valueOrElse { return it }
            setPhase(SyncPhase.ARCHIVING)
            testHook()?.invoke(SyncHookPoint.BEFORE_STUB_UPLOAD, CLOUD_DB_GZ_PATH)
            return when (val written = cloud.upload(CLOUD_DB_GZ_PATH, stubGz, expectedRev = merged.rev)) {
                is Result.Ok -> {
                    handoff.complete = true
                    testHook()?.invoke(SyncHookPoint.AFTER_STUB_UPLOAD, CLOUD_DB_GZ_PATH)
                    db.sync_stateQueries.upsert(SYNC_STATE_KS_LEGACY_STUB_REV, written.value.rev)
                    Log.info(TAG, "Placed the pre-delta stub (rev ${written.value.rev})")
                    Result.Ok(Settled.DONE)
                }
                is Result.Err -> if (written.exception is SyncConflictException) {
                    Log.info(TAG, "Sync: the pre-delta file changed before the stub replaced it; the next sync takes it in")
                    Result.Ok(Settled.DONE)
                } else {
                    Log.error(TAG, "Sync: placing the pre-delta stub failed: ${written.exception.message}")
                    written
                }
            }
        } finally {
            handoff.absorbed = null
            discard(merged)
            deleteDb(stub)
            FileIO.delete(stubGz)
        }
    }

    /**
     * Merges every file named `keryx.db.gz` other than the one of revision [mainRev], collecting their revisions in
     * [copies]; one of a revision already there is not downloaded again.
     * Google Drive can hold several (two older builds creating it at once, the loser's delete failing), while a lookup by
     * name finds only the lowest id. The device that wrote another one sends its data again when it next syncs, but it may
     * never do so.
     *
     * A copy that no sync could take in (too large to download, or unusable) does not fail the sync: nothing but this
     * looks at it. A failure to look at or merge a
     * copy is returned, and the next sync starts over (merging again changes nothing). Not so a failure to list them:
     * whether there are any is then unknown, so `keryx.db.gz` stays as it is and the rest of the sync, which does not need
     * it, goes on ([Settled.COPIES_UNKNOWN]); the next sync looks again.
     */
    private suspend fun takeInCopies(
        cloud: CloudStorage,
        mainRev: String,
        copies: MutableSet<String>,
        bulkTransferAllowed: suspend () -> Boolean,
    ): Result<Settled> {
        val listed = otherCopies(cloud, mainRev).valueOrElse {
            Log.warn(TAG, "Sync: listing the other pre-delta files failed; the stub waits for a later sync: ${it.exception.message}")
            return Result.Ok(Settled.COPIES_UNKNOWN)
        }
        for (entry in listed) {
            val rev = cloud.metadataListed(entry).valueOrElse { return it }?.rev ?: continue
            if (rev in copies) continue
            if (!bulkTransferAllowed()) return Result.Ok(Settled.DEFERRED)
            when (val found = absorb(cloud, entry.copy(rev = rev))) {
                is Result.Ok -> when (val file = found.value) {
                    Found.Absent -> Unit
                    Found.Stub -> copies += rev
                    is Found.Full -> {
                        copies += file.file.rev
                        discard(file.file)
                    }
                }
                is Result.Err -> when (found.exception) {
                    is CloudDownloadTooLargeException, is CloudDataIncompatibleException -> {
                        Log.warn(TAG, "Sync: another pre-delta file cannot be merged: ${found.exception.message}")
                        copies += rev
                    }
                    else -> return found
                }
            }
        }
        return Result.Ok(Settled.DONE)
    }

    /**
     * Renames every file named `keryx.db.gz` other than the one of revision [mainRev] out of the way, or, if one is not of
     * a revision in [copies] (written since, or not listed before), or they cannot be listed, none of them: `false`. The
     * file of [mainRev], whatever its revision by now, is left to the stub's revision check: renamed, it could take a
     * later write with it unmerged. The others get a name that is never deleted automatically: a copy that could not be
     * merged is among them, and a renamed file's age is not reliable ([keptCloudBackupPath]).
     */
    private suspend fun renameCopies(cloud: CloudStorage, mainRev: String, copies: Set<String>): Result<Boolean> {
        val listed = otherCopies(cloud, mainRev).valueOrElse {
            Log.warn(TAG, "Sync: listing the other pre-delta files failed; the stub waits for a later sync: ${it.exception.message}")
            return Result.Ok(false)
        }
        val revs = listed.mapNotNull { entry -> cloud.metadataListed(entry).valueOrElse { return it }?.rev }
        if (!copies.containsAll(revs)) {
            Log.info(TAG, "Sync: another pre-delta file was written meanwhile; the next sync takes it in")
            return Result.Ok(false)
        }
        for (rev in revs) {
            setPhase(SyncPhase.ARCHIVING)
            val path = keptCloudBackupPath(clock.nowMillis(), Random.nextInt(1, KEPT_BACKUP_NUMBER_MAX + 1))
            val renamed = cloud.rename(CLOUD_DB_GZ_PATH, path, rev)
            if (renamed is Result.Err) {
                Log.warn(TAG, "Sync: renaming another pre-delta file failed: ${renamed.exception.message}")
                // Changed since the look above: the next sync takes it in.
                return if (renamed.exception is SyncConflictException) Result.Ok(false) else renamed
            }
            Log.info(TAG, "Sync: renamed another pre-delta file")
        }
        return Result.Ok(true)
    }

    /** The files named `keryx.db.gz` the listing shows other than the one of revision [mainRev]. */
    private suspend fun otherCopies(cloud: CloudStorage, mainRev: String): Result<List<CloudFileEntry>> {
        // Nothing to look for, so no listing whose failure would hold the migration up.
        if (!cloud.permitsDuplicateNames) return Result.Ok(emptyList())
        val name = cloudFileName(CLOUD_DB_GZ_PATH)
        return cloud.list(name).map { listed -> listed.filter { it.name == name && !cloud.isSameFile(it.rev, mainRev) } }
    }

    /**
     * The reset's step for `keryx.db.gz` ("Resetting (Archiving) Cloud Data"), run once the new
     * generation's pointer is in place: nothing when the file is absent; a stub has its revision
     * recorded; anything else — a corrupt file, a full database, one that cannot be read — is archived
     * as it is (its raw, still-compressed bytes) as `keryx-archive-YYYYMMDD-HHMMSS-<id>.db.gz.bak` and replaced by
     * the stub. Nothing is merged: a reset replaces the cloud by this device's state, and the archive
     * keeps the file recoverable.
     *
     * The stub replaces the file only with a revision check against the version just downloaded and
     * archived, so a version written in between is never discarded unarchived: a mismatch reads the
     * file again and starts over, at most [SYNC_MAX_RETRY] times, after which the reset fails
     * transiently. A download that fails (other than the file being gone) fails the reset the same way
     * rather than replacing a file it could not archive — but one larger than a device downloads is archived by renaming it
     * ([archiveByRenaming]), which leaves no file and no stub —, and so does a local failure preparing the
     * stub ([prepareStub]). Each step is decided again from the cloud, so
     * a crash anywhere converges on the next reset (or, after the stub's upload, on the next sync's
     * legacy watch, which downloads the stub and records it). Stopped or failed after [archiveByRenaming], though, it leaves
     * nothing for the next reset to finish: a file an older build writes there since is merged by the next sync, while
     * another reset would only archive it.
     */
    suspend fun replaceOnReset(cloud: CloudStorage): Result<Unit> {
        val n = downloads++
        val gz = FileIO.join(tempDir, "ks-legacy-$n.db.gz")
        val plain = FileIO.join(tempDir, "ks-legacy-$n.db")
        val stub = FileIO.join(tempDir, "ks-legacy-stub.db")
        val stubGz = "$stub.gz"
        var stubReady = false
        var metTooLarge = false
        try {
            repeat(SYNC_MAX_RETRY) {
                setPhase(SyncPhase.ARCHIVING)
                val file = (if (metTooLarge) stillNamed(cloud) else currentByName(cloud)).valueOrElse {
                    Log.error(TAG, "Reset: metadata of the pre-delta file failed: ${it.exception.message}")
                    return it
                } ?: return Result.Ok(Unit)
                if (file.rev == stubRev()) return Result.Ok(Unit)
                val downloaded = cloud.downloadListed(file, gz).valueOrElse { failure ->
                    val tooLarge = failure.exception as? CloudDownloadTooLargeException
                    if (tooLarge != null) {
                        metTooLarge = true
                        val renamed = archiveByRenaming(cloud, tooLarge.rev ?: file.rev)
                        FileIO.delete(gz)
                        if (renamed is Result.Err && renamed.exception !is SyncConflictException) return renamed
                        // Look again: another file may be there by now, or have been there all along (Google Drive can
                        // hold several of a name).
                        return@repeat
                    }
                    val gone = cloud.metadata(CLOUD_DB_GZ_PATH).let { it is Result.Ok && it.value == null }
                    if (gone) return Result.Ok(Unit)
                    Log.error(TAG, "Reset: download of the pre-delta file failed: ${failure.exception.message}")
                    return failure
                }
                if (isStubFile(gz, plain).valueOrElse { return it }) {
                    db.sync_stateQueries.upsert(SYNC_STATE_KS_LEGACY_STUB_REV, downloaded.rev)
                    return Result.Ok(Unit)
                }
                // It is there beside or after the one that was too large. An older build may have written it after that one was
                // renamed, by this reset or another device's, and then it holds changes made after the reset; it may also be
                // older (Google Drive can hold several files of the name). Nothing tells which, so no change is risked: the
                // next sync merges it, unless it cannot, and then it is archived like any other.
                if (metTooLarge && isMergeable(gz, plain).valueOrElse { return it }) return Result.Ok(Unit)
                backup(cloud, gz).valueOrElse { return it }
                if (!stubReady) {
                    prepareStub(stub, stubGz).valueOrElse { return it }
                    stubReady = true
                }
                setPhase(SyncPhase.ARCHIVING)
                testHook()?.invoke(SyncHookPoint.BEFORE_STUB_UPLOAD, CLOUD_DB_GZ_PATH)
                when (val written = cloud.upload(CLOUD_DB_GZ_PATH, stubGz, expectedRev = downloaded.rev)) {
                    is Result.Ok -> {
                        testHook()?.invoke(SyncHookPoint.AFTER_STUB_UPLOAD, CLOUD_DB_GZ_PATH)
                        db.sync_stateQueries.upsert(SYNC_STATE_KS_LEGACY_STUB_REV, written.value.rev)
                        Log.info(TAG, "Reset: archived the unusable pre-delta file and placed the stub (rev ${written.value.rev})")
                        return Result.Ok(Unit)
                    }
                    is Result.Err -> if (written.exception !is SyncConflictException) {
                        Log.error(TAG, "Reset: placing the pre-delta stub failed: ${written.exception.message}")
                        return written
                    } else {
                        Log.info(TAG, "Reset: the pre-delta file changed before the stub replaced it; reading it again")
                    }
                }
                FileIO.delete(gz)
            }
            // The last attempt may have renamed the last file too large to download; one still there fails the reset.
            if (metTooLarge && stillNamed(cloud).valueOrElse { return it }.let { it == null || it.rev == stubRev() }) return Result.Ok(Unit)
            Log.warn(TAG, "Reset: placing the pre-delta stub failed after $SYNC_MAX_RETRY attempts (the file kept changing)")
            return Result.Err(CloudStorageException("Placing the pre-delta stub failed after $SYNC_MAX_RETRY retries"))
        } finally {
            FileIO.delete(gz)
            deleteDb(plain)
            deleteDb(stub)
            FileIO.delete(stubGz)
        }
    }

    /**
     * Writes the stub to [stub] and its compressed copy to [stubGz]. A failure — a local one, such as
     * a full disk — is never the cloud's fault and is a transient [CloudStorageException]: the cloud
     * file is not touched yet, so the next sync (or reset) tries again.
     */
    private fun prepareStub(stub: String, stubGz: String): Result<Unit> = try {
        TransportFiles.createLegacyStub(stub)
        Gzip.compressFile(stub, stubGz)
        Result.Ok(Unit)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Log.error(TAG, "Preparing the pre-delta stub failed", e)
        Result.Err(CloudStorageException("Preparing the pre-delta stub failed: ${e.message}"))
    }

    /**
     * Whether the downloaded [gz] holds the stub, decompressing it to [plain] (deleted again). A file
     * that is not valid gzip ([GzipFormatException]), whose header is not SQLite's, or whose content
     * SQLite reports corrupt ([TransportFiles.isLegacyStub]) is "not the stub" — a corrupt file, which
     * the reset archives and replaces. Any other failure to decompress or read it is local, not the
     * file's fault, and is a transient [CloudStorageException]: the reset fails before archiving or
     * replacing anything, and is tried again.
     */
    private suspend fun isStubFile(gz: String, plain: String): Result<Boolean> = try {
        try {
            Gzip.decompressFile(gz, plain, MAX_SYNC_DB_SIZE_BYTES)
        } catch (e: GzipFormatException) {
            return Result.Ok(false)
        }
        testHook()?.invoke(SyncHookPoint.AFTER_UNPACK, CLOUD_DB_GZ_PATH)
        // A header that is not SQLite's, or content SQLite reports corrupt, is "not the stub"; failing to read [plain] throws.
        Result.Ok(hasSqliteHeader(plain) && TransportFiles.isLegacyStub(plain))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.error(TAG, "Reset: reading the downloaded pre-delta file failed locally: ${e.message}")
        Result.Err(CloudStorageException("Reading the pre-delta file failed: ${e.message}"))
    } finally {
        deleteDb(plain)
    }

    /** `keryx.db.gz` as a lookup by its name finds it, or `null`. */
    private suspend fun currentByName(cloud: CloudStorage): Result<CloudFileEntry?> =
        cloud.metadata(CLOUD_DB_GZ_PATH).map { meta -> meta?.let { CloudFileEntry(cloudFileName(CLOUD_DB_GZ_PATH), it.rev, size = 0) } }

    /**
     * A file that really is named `keryx.db.gz` now, or `null` when there is none — for after a rename, which Google
     * Drive's lookups by name can miss for a while: they then still show the renamed file, and [currentByName], which
     * finds one file only, may show it in place of another of the name. So every file found under the name, by the listing
     * or that lookup, is looked up itself ([CloudStorage.metadataListed]), in the order a sync picks one (the lowest id,
     * with which a Google Drive revision begins).
     */
    private suspend fun stillNamed(cloud: CloudStorage): Result<CloudFileEntry?> {
        val byName = currentByName(cloud).valueOrElse { return it }
        val name = cloudFileName(CLOUD_DB_GZ_PATH)
        val listed = cloud.list(name).valueOrElse { return it }.filter { it.name == name }
        for (entry in (listed + listOfNotNull(byName)).distinctBy { it.rev }.sortedBy { it.rev }) {
            val current = cloud.metadataListed(entry).valueOrElse { return it }
            if (current != null) return Result.Ok(entry.copy(rev = current.rev))
        }
        return Result.Ok(null)
    }

    /**
     * Whether a sync could merge the downloaded [gz], unpacking it to [plain] (deleted again), validating it as [absorb]
     * does and migrating it as the merge does — a merge of nothing, which leaves the local data alone. A failure that is
     * not the file's fault is a transient [CloudStorageException], as in [isStubFile].
     */
    private suspend fun isMergeable(gz: String, plain: String): Result<Boolean> = try {
        val unpacked = try {
            Gzip.decompressFile(gz, plain, MAX_SYNC_DB_SIZE_BYTES)
            hasSqliteHeader(plain)
        } catch (e: GzipFormatException) {
            false
        }
        val refused = if (unpacked) validate(plain) else null
        when {
            !unpacked -> Result.Ok(false)
            refused == null -> {
                DatabaseMerger.merge(localDbPath, plain, KeryxDatabase.Schema.version, mergeStatements = emptyList())
                Result.Ok(true)
            }
            refused.exception is CloudDataIncompatibleException || refused.exception is SchemaVersionException -> Result.Ok(false)
            else -> refused
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: CloudDataIncompatibleException) {
        Log.info(TAG, "Reset: the pre-delta file cannot be merged: ${e.message}")
        Result.Ok(false)
    } catch (e: Exception) {
        Log.error(TAG, "Reset: reading the downloaded pre-delta file failed locally: ${e.message}")
        Result.Err(CloudStorageException("Reading the pre-delta file failed: ${e.message}"))
    } finally {
        deleteDb(plain)
    }

    /**
     * Archives `keryx.db.gz` by renaming it, whatever it holds by now. No stub is created in its place: a file an older
     * build writes at that moment must be archived or merged first, while on Google Drive a creation can delete it as a
     * duplicate. Should an older build still be in use, the file it writes is taken in, and replaced by the stub, by a
     * later sync of any device ([finish]) — unless it is too large as well, which again takes a reset. [rev] is the
     * revision read of the file. The archive is never deleted automatically ([keptCloudBackupPath]).
     */
    private suspend fun archiveByRenaming(cloud: CloudStorage, rev: String): Result<Unit> {
        setPhase(SyncPhase.ARCHIVING)
        val path = keptCloudBackupPath(clock.nowMillis(), Random.nextInt(1, KEPT_BACKUP_NUMBER_MAX + 1))
        testHook()?.invoke(SyncHookPoint.BEFORE_LEGACY_BACKUP, path)
        return cloud.rename(CLOUD_DB_GZ_PATH, path, rev)
            .onOk { Log.info(TAG, "Reset: renamed the pre-delta file, too large to download") }
            .onErr { Log.error(TAG, "Reset: archiving the pre-delta file, too large to download, failed: ${it.message}") }
    }

    /**
     * Archives the compressed pre-delta file at [gzPath] as `keryx-archive-YYYYMMDD-HHMMSS-<id>.db.gz.bak`, under a
     * new id ([cloudBackupPath]), so the name is never one already taken — by an archive of the same second, or by one
     * another device has deleted while a lagging listing still shows it. A conflict on `create` therefore cannot be a
     * taken name (Nextcloud also reports a lock that way) and fails the archiving like any other failure; the next
     * sync or reset tries again under another id.
     */
    private suspend fun backup(cloud: CloudStorage, gzPath: String): Result<Unit> {
        setPhase(SyncPhase.ARCHIVING)
        val path = cloudBackupPath(clock.nowMillis(), newId())
        testHook()?.invoke(SyncHookPoint.BEFORE_LEGACY_BACKUP, path)
        return when (val created = cloud.create(path, gzPath)) {
            is Result.Ok -> Result.Ok(Unit)
            is Result.Err -> {
                Log.error(TAG, "Sync: archiving the pre-delta file failed: ${created.exception.message}")
                created
            }
        }
    }

    /** Deletes [file]'s local copy. */
    fun discard(file: Absorbed) = FileIO.delete(file.gzPath)

    private companion object {
        const val TAG = "Sync"

        fun deleteDb(path: String) {
            FileIO.delete(path)
            FileIO.delete("$path-journal")
        }
    }
}
