package works.merc.keryx.app.domain

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.CloudDataIncompatibleException
import works.merc.keryx.app.core.CloudDownloadNotSavedException
import works.merc.keryx.app.core.CloudDownloadTooLargeException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.ErrorKind
import works.merc.keryx.app.core.KS_BODY_FETCH_MAX_REFUSED
import works.merc.keryx.app.core.KS_BODY_FILE_GRACE_MS
import works.merc.keryx.app.core.KS_BODY_FILE_NAMED_WITHIN_MS
import works.merc.keryx.app.core.KS_BODY_FILE_REUSE_MS
import works.merc.keryx.app.core.KS_BODY_PLACES_READ_UNLISTED_MAX
import works.merc.keryx.app.core.KS_COMPACT_MIN_DELTAS
import works.merc.keryx.app.core.KS_REWRITE_ROWS_FACTOR
import works.merc.keryx.app.core.KS_SMALL_SEGMENTS
import works.merc.keryx.app.core.KS_SMALL_SEGMENTS_AT_ONCE
import works.merc.keryx.app.core.KS_STALE_DELETE_MAX_PER_SYNC
import works.merc.keryx.app.core.KS_DELTA_GRACE_MS
import works.merc.keryx.app.core.KS_DOWNLOAD_CONCURRENCY
import works.merc.keryx.app.core.KS_DOWNLOAD_FAILURES_IN_ROW
import works.merc.keryx.app.core.KS_ORPHAN_SETTLE_MS
import works.merc.keryx.app.core.KS_RECEIVE_STALE_MARGIN_MS
import works.merc.keryx.app.core.KS_REJOIN_RETRY_MS
import works.merc.keryx.app.core.KS_RESUME_MAX_AGE_MS
import works.merc.keryx.app.core.KeryxException
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.MAX_SYNC_DB_SIZE_BYTES
import works.merc.keryx.app.core.MILLIS_PER_HOUR
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_MAX_RETRY
import works.merc.keryx.app.core.SYNC_POINTER_DISCARDED_TRIM_BYTES
import works.merc.keryx.app.core.SYNC_POINTER_FORMAT
import works.merc.keryx.app.core.SYNC_POINTER_FORMAT_EARLIER
import works.merc.keryx.app.core.SYNC_POINTER_MAX_BYTES
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_INDEX_PENDING
import works.merc.keryx.app.core.SYNC_STATE_KS_ATTEMPT
import works.merc.keryx.app.core.SYNC_STATE_KS_BASES
import works.merc.keryx.app.core.SYNC_STATE_KS_BODY_PLACES_IN
import works.merc.keryx.app.core.SYNC_STATE_KS_BODY_PLACES_READ
import works.merc.keryx.app.core.SYNC_STATE_KS_CATCH_UP_QUEUED
import works.merc.keryx.app.core.SYNC_STATE_KS_DEPARTURE_COPIES
import works.merc.keryx.app.core.SYNC_STATE_KS_DEVICE_ID
import works.merc.keryx.app.core.SYNC_STATE_KS_GENERATION
import works.merc.keryx.app.core.SYNC_STATE_KS_LAST_SEQ
import works.merc.keryx.app.core.SYNC_STATE_KS_LEFT_OUT
import works.merc.keryx.app.core.SYNC_STATE_KS_REJOIN_PREPARING
import works.merc.keryx.app.core.SYNC_STATE_KS_REPLACING
import works.merc.keryx.app.core.SYNC_STATE_KS_RESET_SINCE
import works.merc.keryx.app.core.SYNC_STATE_KS_MERGED_EVIDENCE
import works.merc.keryx.app.core.SYNC_STATE_KS_OWN_LISTED
import works.merc.keryx.app.core.SYNC_STATE_KS_OWN_WRITTEN
import works.merc.keryx.app.core.SYNC_STATE_KS_POINTER
import works.merc.keryx.app.core.SYNC_STATE_KS_POINTER_PENDING
import works.merc.keryx.app.core.SYNC_STATE_KS_POINTER_REV_EARLIER
import works.merc.keryx.app.core.SYNC_STATE_KS_RECEIVED_AT_EARLIER
import works.merc.keryx.app.core.SYNC_STATE_KS_RECEIVED_SERVER_AT
import works.merc.keryx.app.core.SYNC_STATE_KS_STALE_DELETE_AFTER
import works.merc.keryx.app.core.SYNC_STATE_KS_CHANGES_LOST_SINCE
import works.merc.keryx.app.core.SYNC_STATE_KS_CHANGES_UNPROVEN_SINCE
import works.merc.keryx.app.core.SYNC_STATE_KS_FAILED_DOWNLOADS
import works.merc.keryx.app.core.SYNC_STATE_KS_LOST_BODIES_SEARCHED
import works.merc.keryx.app.core.SYNC_STATE_KS_LOST_BODY_FILES
import works.merc.keryx.app.core.SYNC_STATE_KS_UNLISTED_DELTAS
import works.merc.keryx.app.core.SYNC_STATE_KS_REWRITTEN_ROWS
import works.merc.keryx.app.core.SYNC_STATE_KS_TRAILING_RECEIVE
import works.merc.keryx.app.core.SYNC_STATE_KS_UNREFERENCED
import works.merc.keryx.app.core.SYNC_STATE_LAST_SYNCED_AT
import works.merc.keryx.app.core.SchemaVersionException
import works.merc.keryx.app.core.SyncConflictException
import works.merc.keryx.app.core.SyncFileNames
import works.merc.keryx.app.core.TRANSPORT_HASH_HEX_DIGITS
import works.merc.keryx.app.core.hasSqliteHeader
import works.merc.keryx.app.core.onErr
import works.merc.keryx.app.core.onOk
import works.merc.keryx.app.core.errorKind
import works.merc.keryx.app.core.errorOrNull
import works.merc.keryx.app.core.valueOrElse
import works.merc.keryx.app.core.valueOrNull
import works.merc.keryx.app.data.cloud.CloudFileEntry
import works.merc.keryx.app.data.cloud.CloudFileMeta
import works.merc.keryx.app.data.cloud.CloudStorage
import works.merc.keryx.app.data.cloud.ReservedCreate
import works.merc.keryx.app.data.cloud.cloudFileName
import works.merc.keryx.app.data.local.ArticleBodyHashes
import works.merc.keryx.app.data.local.FtsManager
import works.merc.keryx.app.data.local.articleVisibleSql
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.platform.ContentDigest
import works.merc.keryx.app.platform.DatabaseMerger
import works.merc.keryx.app.platform.DeltaExport
import works.merc.keryx.app.platform.BaseExporter
import works.merc.keryx.app.platform.DeltaExporter
import works.merc.keryx.app.platform.NeededBody
import works.merc.keryx.app.platform.DeltaScope
import works.merc.keryx.app.platform.FileIO
import works.merc.keryx.app.platform.Gzip
import works.merc.keryx.app.platform.GzipFormatException
import works.merc.keryx.app.platform.TransportFiles
import works.merc.keryx.app.platform.TransportValidation
import works.merc.keryx.app.platform.ValidationTarget

/** Points in a sync where a test can interrupt it (by throwing) or observe it — see [DeltaSync.testHook]. */
internal enum class SyncHookPoint {
    /** A send is recorded (`ks_attempt`) and its file saved; the upload is next. */
    BEFORE_SEND_UPLOAD,

    /** The send's file is in the cloud; the commit is next. */
    AFTER_SEND_UPLOAD,

    /** The send is committed; deleting its saved file is next. */
    AFTER_SEND_COMMIT,

    /** A new base is built; its upload is next. */
    BEFORE_BASE_UPLOAD,

    /** A garbage-collection deletion of the named file is next. */
    BEFORE_GC_DELETE,

    /** Deleting the named cloud file of no current use (a retired generation's, or a `.bak`) is next. */
    BEFORE_STALE_DELETE,

    /**
     * Placing the named retirement marker (`ks-<gen>-v4-retired.json`, or a reset's `ks-<gen>-<new>-v4-retired.json`), or
     * receipt marker (`ks-<gen>-<into>-v4-received.json`), is next.
     */
    BEFORE_RETIRED_MARKER,

    /**
     * This device, as the first device of the generation it has just created, is about to create the pointer (none
     * in the cloud); the create is next.
     */
    BEFORE_POINTER_CREATE,

    /** This device created the pointer; the rest of the sync is next. */
    AFTER_POINTER_CREATE,

    /**
     * A new generation's base is in the cloud and the revision-checked pointer write that makes it current is
     * next — by a reset, or by a sync replacing a retired generation the pointer names.
     */
    BEFORE_POINTER_REPLACE,

    /** A full pre-delta database was merged; what follows it (joining, archiving, the stub) is next. */
    AFTER_LEGACY_MERGE,

    /** The pre-delta file's archive (the named `.bak`) is to be uploaded next — by a sync or a reset. */
    BEFORE_LEGACY_BACKUP,

    /** The stub is to replace the pre-delta file next — by a sync or a reset. */
    BEFORE_STUB_UPLOAD,

    /** The stub is in place; recording its revision is next. */
    AFTER_STUB_UPLOAD,

    /**
     * The named downloaded file was unpacked: a delta or base, whose header and hash are checked next — or the pre-delta
     * file a reset reads (`keryx.db.gz`), checked for the stub next.
     */
    AFTER_UNPACK,

    /**
     * The pre-delta file a sync downloaded (`keryx.db.gz`, by the migration or the legacy watch) is unpacked and its
     * header is SQLite's; reading it to tell whether it is the stub is next.
     */
    BEFORE_STUB_CHECK,

    /**
     * The trailing receive's fold file is built and its merge is next: the name is the one file merged alone (after the
     * merge of the whole fold found the data unusable), or empty for the whole fold.
     */
    BEFORE_TRAILING_MERGE,

    /**
     * The trailing receive met the named file as a newer transport schema, with the revision of the copy it came from
     * known; recording it as awaiting an update (`addTrailingPending`) is next.
     */
    BEFORE_TRAILING_PENDING,

    /** The named segment of a base is downloaded and checked; merging it on its own is next. */
    BEFORE_SEGMENT_MERGE,

    /** Bodies read from the named body file are to be stored next. */
    BEFORE_BODY_STORE,

    /** Bodies read from the named body file are committed; nobody has been told of them yet. */
    AFTER_BODY_STORE,

    /** The named body file is built; its upload is next. */
    BEFORE_BODY_UPLOAD,

    /** The named body file is in the cloud; recording which bodies it holds is next. */
    AFTER_BODY_UPLOAD,

    /** The named segment of a new generation's first base is built; its upload is next. */
    BEFORE_SEGMENT_UPLOAD,

    /** The named segment of a new generation's first base is in the cloud; the next one, or the base itself, is next. */
    AFTER_SEGMENT_UPLOAD,

    /** A receive is done; its fold file (the path, or empty when it folded none) is handed to its caller next. */
    AFTER_RECEIVE,

    /** A send's file is exported; recording it (or, when it has no rows, committing it at once) is next. */
    BEFORE_SEND_RECORD,

    /**
     * This device received from the named generation, its own, before leaving it (a sync or a reset), and recorded it as
     * lost where it does so; the join that leaves it is next.
     */
    BEFORE_LEAVING_JOIN,

    /** The search index has caught up with a merge or with stored bodies; clearing the mark that asked for it is next. */
    BEFORE_INDEX_MARK_CLEARED,
}

/**
 * How a [DeltaSync.sync] that did not fail ended.
 */
internal sealed interface SyncOutcome {
    /** The sync ran to its end, and `last_synced_at` is recorded. */
    data object Completed : SyncOutcome

    /**
     * The sync ran to its end — received, sent, compacted, collected, `last_synced_at` recorded — as [Completed], but a
     * generation this device left holds a file of a newer transport schema ([cause]) that only an updated build can
     * merge: the trailing receive left it unseen and went on with the rest ("Receiving afterwards" in
     * `docs/sync-architecture.md`). Every sync ends this way while such a file newer than this build awaits an update
     * there — met by this sync, or recorded before and listed or found by name now, a failed lookup included — until it
     * is merged or gone, or the app is updated: also while this device is back in that generation, the pointer naming it
     * again (the file then awaits an update in the departure copies, [SYNC_STATE_KS_DEPARTURE_COPIES]), and the
     * self-repair of a retired generation whose sync replaced it ([DeltaSync]'s `repairRetiredGeneration`), which
     * receives before leaving and replaces the generation but does not send, compact or collect. The caller asks the user
     * to update the app, as for a [SchemaVersionException] the sync failed with, without the sync having failed.
     */
    data class CompletedNeedingUpdate(val cause: SchemaVersionException) : SyncOutcome

    /**
     * The sync received all there was, but sent only part of the outbox: a body kept changing while it was uploaded. Nothing
     * that relies on everything received being sent on is done — the pre-delta file stays, no receipt is placed — and
     * `last_synced_at` is not recorded; the next sync sends the rest. [needsUpdate] as [CompletedNeedingUpdate.cause].
     */
    data class LeftRowsToSend(val needsUpdate: SchemaVersionException?) : SyncOutcome

    /**
     * The sync stopped before a bulk transfer — a base download, a full send, the pre-delta
     * `keryx.db.gz`, or a join that leads to them — because its `bulkTransferAllowed` said no
     * ("Network Gate" in `docs/sync-architecture.md`). Nothing was left half done: a receive
     * committed before the stop stays merged (merging is idempotent), and what the stop skipped is
     * picked up by the next sync allowed to transfer it. `last_synced_at` is not recorded.
     *
     * [stage] says how far it got, which decides what a later automatic sync may do meanwhile.
     */
    data class DeferredForBulkTransfer(val stage: DeferralStage) : SyncOutcome
}

/** How far a sync got before [SyncOutcome.DeferredForBulkTransfer] stopped it. */
internal enum class DeferralStage {
    /**
     * Before the receive is done (a base, a join or rejoin, the pre-delta file, a resumed full
     * send): another device's deltas are not all merged yet, so a sync run again on a network that
     * still forbids the transfer would only list the cloud again and stop at the same place.
     */
    RECEIVE,

    /** The receive finished; only the full send is left, so another sync can still receive deltas. */
    FULL_SEND,
}

/**
 * The delta sync flow — "Sync Flow", "Receiving", "Sending", "Bases and Garbage Collection" and
 * "Joining, Reset, Disconnect" in `docs/sync-architecture.md`. [SyncRepository] owns the scheduling,
 * the gates, the mutex and the user-facing state, and calls into this class **only while holding
 * its mutex**, so nothing here runs concurrently with itself.
 *
 * Every local bookkeeping change that must happen together is one SQLDelight transaction (joining,
 * committing a send, disconnecting), or part of the merge's own transaction (what a receive merged),
 * so a crash at any point leaves either the state before or the state after. Cloud files are
 * immutable and named by their content's hash, so every upload is a plain `create` whose "already
 * exists" answer means the same file is there.
 */
internal class DeltaSync(
    private val driver: SqlDriver,
    private val db: KeryxDatabase,
    private val ftsManager: FtsManager,
    private val clock: Clock,
    private val localDbPath: String,
    private val tempDir: String,
    /** Where a send's file is saved until it is committed — durable storage, never a temp dir. */
    private val dataDir: String,
    /**
     * Where downloaded sync files (still gzipped) are kept until they are merged, so a sync that
     * failed or was cancelled does not download them again — this class's alone, so pruning it never
     * touches anything else. See [downloadAndValidate].
     */
    private val syncCacheDir: String,
    private val newId: () -> String,
    /** Whether folding may run now ([NetworkUsagePolicy.compactionAllowed]). */
    private val compactionAllowed: suspend () -> Boolean,
    private val setPhase: (SyncPhase) -> Unit,
    /**
     * Republishes `ks_id_remap` to the ids held outside the database ([IdRemaps.publishFromDb])
     * after a merge has committed — a merge may have moved tags or folders onto their canonical ids
     * ([V2IdentitySql]). Never called inside the merge's transaction.
     */
    private val publishIdRemaps: suspend () -> Unit = {},
    /**
     * Called in a sync once this device holds everything the cloud's current sync data held for it — whatever becomes of
     * the send that follows ([SyncRepository.completedReceives]).
     */
    private val onReceived: () -> Unit = {},
) {
    /** Called at each [SyncHookPoint] with the file name concerned; for tests only. */
    var testHook: (suspend (SyncHookPoint, String) -> Unit)? = null

    /**
     * The largest file this device sends, unpacked and packed: what every device still accepts ([Gzip.decompressFile], a
     * storage's download). For tests to lower.
     */
    var maxSendBytes: Long = MAX_SYNC_DB_SIZE_BYTES

    /** The largest segment this device sends, unpacked: what every device still accepts. For tests to lower. */
    var maxSegmentBytes: Long = SyncFileLimits.WHOLE.unpacked

    /** The size the files this device sends are split at. For tests to lower. */
    var sendLimits: SendLimits = SendLimits()

    /** When and how much this device folds. For tests to lower. */
    var foldLimits: FoldLimits = FoldLimits()

    /**
     * The generation whose fold came out larger than [maxSendBytes], or with a segment larger than [maxSegmentBytes], in this
     * process: not folded again until the app restarts, rather than downloading and folding every input again at each sync.
     */
    private var tooLargeToFold: String? = null

    /**
     * Whether this sync, any of its attempts included, knows it missed something outside the current generation: a
     * receive before leaving a generation ([receiveBeforeLeaving]) did, or pre-delta data may be left that is not merged
     * ([LegacyCloudFile.Settled]). The sync then does not count as having received everything ([onReceived]). Kept for the
     * whole sync, since an attempt that lost the pointer to another device is followed by one that no longer knows of
     * the generation left. Set anew by each [sync]; one sync or reset runs at a time ([SyncRepository]'s lock).
     */
    private var missedElsewhere = false

    /** The files whose failed download this sync has counted already ([noteFailedDownloads]): once each, however many attempts it makes. */
    private val failuresCounted = mutableSetOf<String>()

    /** Whether this sync ended by replacing the pointer's generation ([repairRetiredGeneration]), before it fetched any body. */
    private var endedByReplacing = false

    /**
     * Whether a repair that replaces the pointer's generation ends this sync, and so tells itself that everything is received
     * ([onReceived]). Not when the sync goes on in the new generation ([sync]): what is told cannot be taken back, and the
     * second part may still miss something.
     */
    private var replacingEndsSync = true


    /** Asked before each file a fold uploads. */
    private val foldGate = SendGate(DeferralStage.FULL_SEND) { compactionAllowed() }

    private val bodyUploader = BodyUploader(db, driver, tempDir, clock, testHook = { testHook })

    private val bodyFetcher = BodyFetcher(driver, tempDir, clock, testHook = { testHook })

    /** Names the bodies stored without a hash, before anything of them is sent or compared. */
    private val bodyHashes = ArticleBodyHashes(driver)

    /** The pre-delta `keryx.db.gz`: the migration from it and the legacy watch. */
    private val legacy = LegacyCloudFile(
        db = db,
        clock = clock,
        newId = newId,
        localDbPath = localDbPath,
        tempDir = tempDir,
        setPhase = setPhase,
        mergeAndRefresh = { merge -> mergeAndRefresh(merge) },
        testHook = { testHook },
    )

    /** Retirement markers and the deletion of retired generations and archives ("Stale Generations and Archives"). */
    private val stale = StaleGenerationCollector(
        db = db,
        tempDir = tempDir,
        compactionAllowed = compactionAllowed,
        ownGeneration = { ownGeneration() },
        testHook = { testHook },
    )

    private sealed interface Pointer {
        data object Absent : Pointer
        /**
         * The pointer at [rev] names [generation]; [created] when it carries `"created":true` — written where no
         * pointer was in place, not over another one by a reset or self-repair ([SyncPointer]) — and [replaced], what
         * its `"replaced"` says of the generation a reset's write replaced (a self-repair's always says `null`).
         */
        data class Present(
            val generation: String,
            val rev: String,
            val created: Boolean = false,
            val replaced: SyncPointer.Replaced = SyncPointer.Replaced.Absent,
            /** The pointer's `format`, [SYNC_POINTER_FORMAT] or [SYNC_POINTER_FORMAT_EARLIER] ([SyncPointer.Parsed]). */
            val format: Long = SYNC_POINTER_FORMAT,
            /**
             * Whether [created] and [replaced] were read from the pointer itself (or this device's record of its own
             * creation); `false` when its download was skipped for an unchanged revision, so they are the defaults.
             */
            val fieldsRead: Boolean = true,
            /** The earlier resets' discards the pointer carries (`"discarded"`, [SyncPointer]); empty unless [fieldsRead]. */
            val discarded: List<SyncPointer.Discard> = emptyList(),
        ) : Pointer {
            /** Whether [generation] is an earlier build's, which this build moves from ([moveFromEarlierFormat]). */
            val earlierFormat: Boolean get() = format < SYNC_POINTER_FORMAT

            /** The generation [replaced] names as the one a reset discarded, or `null` for none. */
            val replacedGeneration: String? get() = (replaced as? SyncPointer.Replaced.Generation)?.generation

            /**
             * Every discard this pointer records — [discarded], and the generation [replaced] names with [generation] —
             * which a write replacing it writes as its own `"discarded"` ([SyncPointer.discardsToCarry]).
             */
            val discardsToCarry: List<SyncPointer.Discard> get() = SyncPointer.discardsToCarry(generation, replaced, discarded)

            /**
             * Whether a device leaving [own], a generation of its own, for this pointer receives from [own] first: the
             * pointer was [created] where none was in place, or it replaced a generation other than [own] — or one
             * its writer could not tell. A write that created a pointer removed meanwhile, or (Google Drive) overwrote
             * another device's, replaced a generation its writer never saw, so only a pointer whose `"replaced"` names
             * [own] — or an earlier build's reset with no such field — retired [own] by a reset.
             */
            fun leavesAfterReceiving(own: String): Boolean = created || when (replaced) {
                SyncPointer.Replaced.Absent -> false
                is SyncPointer.Replaced.Generation -> replaced.generation != own
                SyncPointer.Replaced.Unknown -> true
            }
        }
    }

    /**
     * The current generation's files, deduplicated by name (Drive can list a name twice), with the revisions of
     * every entry the listing shows per name ([revs], duplicates included — the copies of one name Google Drive can
     * hold, which the deduplication keeps one of, and which tell whether a file whose download failed is gone,
     * [lookUpCopies]), the names of the retired generations' files and archives the same listing showed old enough to delete
     * ([doomed], see [StaleCloudFiles.deletable]), and whether the generation the pointer names must not be
     * current ([currentRetired]: the listing shows its retirement marker, or this device lost the pointer write for
     * it) — which [syncAttempt] repairs by replacing it — and, for every generation this device still receives from
     * ([SYNC_STATE_KS_TRAILING_RECEIVE]), its files the same listing shows ([trailing]); and whether it shows the
     * pointer with more than one revision ([duplicatePointer], see [deleteDuplicatePointers]).
     *
     * [copies] holds every listing entry of each listed delta, duplicates included, for its server-side times
     * ([seen], and garbage collection's age check, [listedCopiesOldEnough]); [baseCopies] the same for each listed segment and
     * base, for the age garbage collection requires of a base it deletes a delta on the account of; [serverNow] is the
     * server's time of the listing ([listingServerNow]), which a fold dates its base by — `null` when unknown.
     */
    private class Listing(
        val deltas: Map<TransportFileName, CloudFileEntry>,
        val bases: MutableMap<TransportFileName, CloudFileEntry>,
        val doomed: List<String>,
        val currentRetired: Boolean,
        val copies: Map<TransportFileName, List<CloudFileEntry>>,
        val serverNow: Long?,
        val trailing: Map<String, TrailingFiles> = emptyMap(),
        val duplicatePointer: Boolean = false,
        val revs: Map<TransportFileName, Set<String>> = emptyMap(),
        val baseCopies: Map<TransportFileName, List<CloudFileEntry>> = emptyMap(),
        /**
         * The orphaned generations this listing shows ([orphanedGenerations]) that this device does not receive from
         * yet: [syncAttempt] records each for the trailing receive before receiving, and [trailing] already holds their
         * files.
         */
        val orphans: Set<String> = emptySet(),
        /**
         * Whether the generation was retired so long ago that its files are deleted by now
         * ([StaleCloudFiles.retiredForGracePeriod]): that this listing shows none of them then hides nothing.
         */
        val currentFilesMayBeGone: Boolean = false,
        /** The body files the listing shows, whichever generation's rows name them. */
        val bodyFiles: Map<BodyFileName, CloudFileEntry> = emptyMap(),
        /** Every listing entry of each of them, for garbage collection's age check. */
        val bodyCopies: Map<BodyFileName, List<CloudFileEntry>> = emptyMap(),
        /** The body files a listed marker says are unusable ([markUnusable]), listed themselves or not, with the marker's entries. */
        val unusableBodies: Map<BodyFileName, List<CloudFileEntry>> = emptyMap(),
        /** Those this device found damaged itself, marked or not; a file found so in this sync is added at once. */
        val damagedBodies: MutableSet<BodyFileName> = mutableSetOf(),
        /** Whether the listing shows a transport file of any generation but this one. */
        val otherGenerations: Boolean = false,
        /** The generation's segments the listing shows, deduplicated as [bases]. */
        val segments: Map<TransportFileName, CloudFileEntry> = emptyMap(),
        /** When it was asked for, by this device's clock ([mayNameBodyFiles]); long ago where nothing is named by it. */
        val listedAt: Long = 0L,
    ) {
        val deltaNames: MutableSet<TransportFileName> = deltas.keys.toMutableSet()

        /** The body files not to be relied on: marked, or found damaged here. */
        fun isUnusable(file: BodyFileName): Boolean = file in unusableBodies || file in damagedBodies

        /** Whether every segment [base] names is listed as it was uploaded, so that the base holds what it covers. */
        fun isWhole(base: BaseCoverage): Boolean =
            base.parts.all { (name, size) -> TransportFileName.parseSegment(name)?.let { segments[it]?.size } == size }

        /**
         * Whether every body file [base] has texts in is listed as it was uploaded: a base with one of unknown size is not. One
         * that is unusable ([isUnusable]) counts as missing, since a delta may hold the only good copy of a text in it, until this device has
         * put into others what could be had of it ([replaced]).
         */
        fun hasBodies(base: BaseCoverage, replaced: Set<BodyFileName>): Boolean = base.bodyFiles.all { (name, size) ->
            val file = BodyFileName.parse(name)
            size > 0 && file != null && bodyFiles[file]?.size == size && (!isUnusable(file) || file in replaced)
        }

        /**
         * What this listing shows of the delta [name], for [BaseCoverage.covers]: its listed copies' server-side
         * modification time. A delta added to [deltaNames] after the listing (this sync's own send) is taken as listed
         * with an unknown time — it is in the cloud, and its server time is not known yet — so no base's vector implies
         * it on the device-time rules alone (a resumed send's old creation time, say); only a name neither listed nor
         * sent is [ServerSeen.Unlisted].
         */
        fun seen(name: TransportFileName): ServerSeen =
            copies[name]?.let(ServerSeen::ofCopies) ?: if (name in deltaNames) ServerSeen.Listed(null) else ServerSeen.Unlisted
    }

    /**
     * A generation this device left and still receives from ([receiveTrailing]): its files a listing shows,
     * deduplicated as [Listing]'s, the revisions of every entry the listing shows per name ([revs], duplicates included —
     * the copies of one name Google Drive can hold, which the deduplication keeps one of), and whether that listing lets
     * its files be deleted ([StaleCloudFiles.generationMayGo]), which is what ends the trailing receive. [copies]: every
     * listing entry of each listed delta, as [Listing.copies]. [markable]: the listing shows no retirement marker of this
     * build's form for the generation, and one of its files is older than the pointer this sync read, by the server's
     * clock ([generationsPredatingPointer]) — so once every listed file has been received, this device places its receipt
     * marker ([markReceivedGenerations]); [covered]: the receipt markers that count already name every file the listing
     * shows of it ([StaleCloudFiles.receiptCoverage]), so this device places none.
     */
    private class TrailingFiles(
        val deltas: Map<TransportFileName, CloudFileEntry>,
        val bases: Map<TransportFileName, CloudFileEntry>,
        val mayGo: Boolean,
        val copies: Map<TransportFileName, List<CloudFileEntry>>,
        val revs: Map<TransportFileName, Set<String>> = emptyMap(),
        val markable: Boolean = false,
        val covered: Boolean = false,
        val segments: Map<TransportFileName, CloudFileEntry> = emptyMap(),
    ) {
        /** The files to receive. Not the segments: they are received as part of the bases that name them. */
        val names: Set<String> get() = (deltas.keys + bases.keys).mapTo(mutableSetOf()) { it.fileName }
    }

    /**
     * What a receive before leaving ([receiveBeforeLeaving]) leaves for the join to record for the trailing receive
     * ([join]): the names of the generation's listed files it settled ([seen]), and, for every listed file it did not
     * settle, the revisions of every listing entry of its name and of every copy of it a download's fallback by name
     * reached or a failed download's lookup by name found during the receives before leaving the generation — this
     * attempt's or an earlier one's ([unsettled],
     * [SYNC_STATE_KS_DEPARTURE_COPIES]) — what
     * tells, while later listings omit the file, whether it is gone ([TrailingReceiveRecord.Record.known],
     * [endTrailingIfDone]). A file the departure copies record as awaiting an update
     * ([TrailingReceiveRecord.DepartureCopies.pending] — moved there by the join that rejoined the generation) that the
     * receive did not settle and `sync_applied` does not hold is in [pending] instead, with its version and those
     * revisions (possibly none), whether or not the listing shows it, so the join records it as awaiting an update again
     * ([TrailingReceiveRecord.Record.pending]).
     */
    private class LeftFiles(
        val seen: Set<String>,
        val unsettled: Map<String, Set<String>>,
        val pending: Map<String, TrailingReceiveRecord.PendingFile> = emptyMap(),
    )

    /**
     * What this device has merged — `sync_applied`, the delta seqs among it and the cursor per device —
     * as both a receive (which bases to fetch) and the cache prune (which bases to keep) read it, so the
     * two can never disagree on whether a base is still needed.
     */
    private class MergedState(
        val applied: Set<String>,
        val appliedSeqs: Set<Pair<String, Long>>,
        val cursor: Map<String, Long>,
    ) {
        /**
         * Whether [base] covers something this device has not merged. A delta a base names explicitly
         * is merged only if its own name is in `sync_applied`: the cursor proves only that *some* file of
         * each (device, seq) was merged, and a clone's duplicate of a seq below it is a different file
         * whose changes may be nowhere else. A base that vouches only by name ([BaseCoverage.nameOnly]) lacks
         * something until its own name is in `sync_applied`: what its vector holds is merged only with the base itself.
         */
        fun lacks(base: BaseCoverage): Boolean =
            (base.nameOnly && base.name !in applied) ||
                base.vector.any { (device, seq) ->
                val from = cursor[device] ?: 0L
                seq > from && ((from + 1)..seq).any { (device to it) !in appliedSeqs }
            } || base.covered.keys.mapNotNull(TransportFileName::parse).any { it.fileName !in applied }
    }

    /**
     * Validated files downloaded during one sync, by name, so a fold does not download them twice.
     * These are the unpacked copies, gone with the attempt; the downloads themselves stay in
     * [syncCacheDir] until merged, for the next sync to reuse.
     */
    private class Downloads(private val tempDir: String, private val prefix: String = "ks-in") {
        private val paths = mutableMapOf<String, String>()
        private var counter = 0

        fun pathFor(name: TransportFileName): String? = paths[name.fileName]

        fun newPath(): String = FileIO.join(tempDir, "$prefix-${counter++}.db")

        fun record(name: TransportFileName, path: String) {
            paths[name.fileName] = path
        }

        /** Removes the file recorded for [name], once nothing needs it any more; best effort, as [deleteAllBestEffort]. */
        fun discard(name: TransportFileName) {
            paths.remove(name.fileName)?.let(::deleteDbBestEffort)
        }

        /**
         * Removes every recorded file, best effort: each is tried on its own, and a failure is logged, never thrown, so
         * the rest are still removed and the caller's own outcome stands ([deleteDbBestEffort]).
         */
        fun deleteAllBestEffort() {
            for (path in paths.values) deleteDbBestEffort(path)
            paths.clear()
        }
    }

    // ---- Entry points ----

    /**
     * One sync of [cloud] — steps 0–6 of "Sync Flow".
     *
     * [bulkTransferAllowed] is asked, each time anew, right before every bulk transfer would start
     * and before any local state is changed for it — a base download, a full send (and the join that
     * leads to one), the pre-delta file, the resumption of a full send. Once it says no, the sync
     * stops there with [SyncOutcome.DeferredForBulkTransfer]: never a partial sync that sends deltas
     * past a base skipped for the network, since clone detection relies on the bases, and a send from a stale
     * generation or a clone's identity would go to the wrong place. Only a base no network can bring whole is passed
     * over, as on any other ([receiveSegments]). A file already being transferred
     * finishes; a send of many files stops between two of them ([SendGate]). Folding is governed by [compactionAllowed] instead.
     *
     * With [hiddenBodiesToo], the bodies of hidden articles are fetched like those of visible ones ([fetchBodies]). They are
     * what the caller asked for, so a sync that ended by replacing the pointer's generation, which fetches none, is
     * followed by another in the new one, whose result is returned — unless the replaced generation asked to update the app
     * and the second one failed with nothing more to tell than to try again: then the sync has failed with that request, not
     * completed, so that whatever waits for a completed sync goes on waiting. Both are one sync: what the first missed, the
     * sync has missed ([missedElsewhere]), and only the second tells that everything is received and
     * records `last_synced_at` ([replacingEndsSync]).
     */
    suspend fun sync(
        cloud: CloudStorage,
        hiddenBodiesToo: Boolean = false,
        bulkTransferAllowed: suspend () -> Boolean = { true },
    ): Result<SyncOutcome> {
        recoverGenerationAnEarlierBuildLeft()
        bodyHashes.fillMissing()
        missedElsewhere = false
        failuresCounted.clear()
        replacingEndsSync = !hiddenBodiesToo
        val result = attemptSync(cloud, hiddenBodiesToo, bulkTransferAllowed)
        if (!hiddenBodiesToo || !endedByReplacing) return result
        Log.info(TAG, "Sync: the generation is replaced; syncing again for the bodies asked for")
        replacingEndsSync = true
        val second = attemptSync(cloud, hiddenBodiesToo, bulkTransferAllowed)
        val failure = second.errorOrNull ?: return second
        val needsUpdate = (result.valueOrNull as? SyncOutcome.CompletedNeedingUpdate)?.cause
        if (needsUpdate == null || failure.errorKind != ErrorKind.CLOUD_STORAGE) return second
        Log.warn(TAG, "Sync: syncing again failed; still asking for an update: ${failure.message}")
        return Result.Err(needsUpdate)
    }

    /** Runs [syncAttempt] until one is not to start over, at most [SYNC_MAX_RETRY] times. */
    private suspend fun attemptSync(
        cloud: CloudStorage,
        hiddenBodiesToo: Boolean,
        bulkTransferAllowed: suspend () -> Boolean,
    ): Result<SyncOutcome> {
        endedByReplacing = false
        repeat(SYNC_MAX_RETRY) {
            val handoff = LegacyCloudFile.Handoff()
            try {
                val result = syncAttempt(cloud, handoff, hiddenBodiesToo, bulkTransferAllowed) ?: return@repeat
                val stopped = (result as? Result.Err)?.exception as? BulkSendStopped ?: return result
                return deferred("the rest of a send", stopped.stage)
            } finally {
                // Left over only when the attempt ended before legacy.finish took the file over.
                handoff.absorbed?.let(legacy::discard)
            }
        }
        Log.warn(TAG, "Sync failed after $SYNC_MAX_RETRY attempts (the pointer kept changing)")
        return Result.Err(CloudStorageException("Sync failed after $SYNC_MAX_RETRY retries"))
    }

    /**
     * One attempt of [sync]: its result, or `null` when the pointer changed under it (another device
     * created it first — also over a pending creation of this device's that [readPointer] settled — or replaced it
     * before this attempt's [repairRetiredGeneration] could) and the attempt must start over. When step 2's listing shows that the pointer names a retired generation, the attempt
     * replaces that generation ([repairRetiredGeneration]) — after receiving what its files hold, as a device leaving
     * its own generation does — and ends there, as a reset does: no receive from the new generation, send, fold or
     * deletion follows.
     *
     * With no pointer in the cloud, this build never points at a generation that already has files: a device that
     * has a generation of its own receives what the other devices sent into it ([receiveBeforeLeaving]), then
     * records it as lost before leaving it ([StaleGenerationCollector.recordLostGenerationAfterSend] — it is
     * retired by its receipt marker, placed only once a send has carried what that receive merged), then creates a new one as a first device does —
     * its pointer carrying `"created":true` ([SyncPointer]) — and goes on with the sync there. So every pointer this build writes names a generation created for it, and a generation retired by
     * another device's reset is never made current again here, even once its pointer and marker are both gone. The
     * record comes before the join, so an attempt ended anywhere after it (a failed full send, a lost pointer
     * creation) still leaves the generation to be retired by a later sync.
     *
     * A pointer naming another generation that was created that way, not written by a reset or self-repair, retired
     * this device's own generation without a reset: another device found no pointer and replaced the generation it
     * was in, which need not be this one (a device that missed a reset while offline). So this device leaves its own
     * the same way — received from, recorded as lost (marked once a send has carried what it received) — before
     * joining the pointer's, and a change only a device that has since stopped syncing sent into it still reaches the
     * new generation. A reset's pointer names the generation it replaced in `"replaced"` ([SyncPointer]): only a device
     * whose own generation is that one leaves it without a receive, as a reset discards the cloud data. Any other — the write created a pointer removed meanwhile,
     * or overwrote another device's write unnoticed (Google Drive), or could not tell what it replaced (`null`, which a
     * self-repair always writes) — leaves its own as for a created pointer ([Pointer.Present.leavesAfterReceiving]).
     * An earlier build's reset pointer carries no `"replaced"`, and is read as replacing this device's generation.
     */
    private suspend fun syncAttempt(
        cloud: CloudStorage,
        handoff: LegacyCloudFile.Handoff,
        hiddenBodiesToo: Boolean,
        bulkTransferAllowed: suspend () -> Boolean,
    ): Result<SyncOutcome>? {
        setPhase(SyncPhase.CHECKING)
        val generation: String
        var joining = false
        // This device's generation it leaves in this attempt after receiving from it, with what that receive settled and
        // the copies of what it listed and did not settle: the join that leaves it starts receiving from it in later syncs
        // too ([receiveTrailing]).
        var leaving: Pair<String, LeftFiles>? = null
        // Null: settling a pointer creation of this device's lost it to another device's pointer, which the next
        // attempt reads.
        val pointer = readPointer(cloud).valueOrElse { return it } ?: return null
        // A reset's retirement whose win was not seen is confirmed only if its pointer is the one in place; every
        // confirmed retirement left unmarked is marked.
        val pointerGeneration = (pointer as? Pointer.Present)?.generation
        stale.recoverRetirePending(pointerGeneration)
        // The generation this device set out to replace has been, by this device or another.
        if (pointerGeneration != null && state(SYNC_STATE_KS_REPLACING).let { it != null && it != pointerGeneration }) deleteState(SYNC_STATE_KS_REPLACING)
        stale.recoverRetireConfirmed(cloud)
        // So is the marker of a generation this device lost the pointer write for — kept recorded while the pointer
        // names it, so this attempt's listing repairs it even if the marker just placed is not listed yet.
        stale.recoverRetireLost(cloud, pointerGeneration)
        when (pointer) {
            Pointer.Absent -> {
                // No pointer but a pre-delta database ("Migration"): merge it first, so the full
                // send below — the first base, or an ordinary join's — carries its rows.
                // The other files of the name too, so that a sync whose full send fails has received them.
                takeInLegacy(cloud, handoff, bulkTransferAllowed)?.let { return it }
                val own = ownGeneration()
                if (own != null) {
                    // This device has a generation, which no pointer names now: a first device interrupted before
                    // creating the pointer, or a generation whose pointer — and perhaps the marker a reset retired it
                    // with — was removed from outside the app. Nothing here can tell the two apart, and pointing at it
                    // again could make a retired generation whose files are about to go current; so this device
                    // leaves it for a new generation whose base is its full state ("Never pointed at again"). What the
                    // other devices sent into it is received first, so that base carries it — even when this device
                    // has sent nothing there itself (its full send deferred, say), since the others may have. The
                    // generation is recorded as lost before the join, so however the replacement below ends, a later
                    // sync places its receipt — only once a send has carried what the receive merged
                    // ([StaleGenerationCollector.recordLostGenerationAfterSend]).
                    if (!bulkTransferAllowed()) return deferred("replacing this device's generation")
                    Log.warn(TAG, "Sync: no pointer names this device's generation $own; replacing it")
                    val left = receiveBeforeLeaving(cloud, bulkTransferAllowed).valueOrElse { return it }
                        ?: return deferred("downloading a base")
                    leaving = own to left
                    stale.recordLostGenerationAfterSend(own)
                    testHook?.invoke(SyncHookPoint.BEFORE_LEAVING_JOIN, own)
                }
                // Joining a new generation as its first device means a full send as its base.
                if (!bulkTransferAllowed()) return deferred("creating a generation")
                val fresh = newId()
                val placesAt = clock.nowMillis()
                refreshBodyLocations(cloud, bulkTransferAllowed).valueOrElse { return it }
                join(fresh, pointerRev = null, leaving = leaving)
                sendFirstBase(cloud, fresh, bulkTransferAllowed, placesAt).valueOrElse {
                    // Nothing else to receive in a current generation: no pointer names one. Not done when the send
                    // succeeds: the pointer may still be lost to another device, whose data the next attempt receives.
                    return receiveAfterFailedReplacement(cloud, it, pointerRev = null, bulkTransferAllowed)
                }
                when (val created = createPointer(cloud, fresh)) {
                    // Another device created the pointer first: the next read sees its generation
                    // and this device rejoins there. The base just sent is never pointed at, so
                    // its generation is retired.
                    is Result.Err -> return if (created.exception is SyncConflictException) {
                        stale.markLostGeneration(cloud, fresh)
                        null
                    } else {
                        created
                    }
                    is Result.Ok -> Unit
                }
                generation = fresh
            }
            is Pointer.Present -> {
                // An earlier build's generation: received from and replaced, before anything is sent, folded or deleted.
                if (pointer.earlierFormat) return moveFromEarlierFormat(cloud, pointer, handoff, bulkTransferAllowed)
                generation = pointer.generation
                val own = ownGeneration()
                if (pointer.generation != own) {
                    // Another device reset the cloud data, or found no pointer and created one: rejoining means its
                    // bases and a full send.
                    if (!bulkTransferAllowed()) return deferred("rejoining a new generation")
                    if (own != null && pointer.leavesAfterReceiving(own)) {
                        // No reset retired this device's generation: another device found no pointer and replaced
                        // the generation it was in, or a reset's write replaced a generation other than this one
                        // (or one it could not tell). Leave this one as a device with no pointer leaves its own
                        // ("Never pointed at again"): what the other devices sent into it is received first, so the
                        // full send below carries it, and it is recorded as lost before the join — retired by its receipt once
                        // that send has gone out ([StaleGenerationCollector.recordLostGenerationAfterSend]).
                        Log.warn(TAG, "Sync: the pointer names another generation and did not replace $own by a reset; leaving it after receiving from it")
                        val left = receiveBeforeLeaving(cloud, bulkTransferAllowed).valueOrElse { return it }
                            ?: return deferred("downloading a base")
                        leaving = own to left
                        stale.recordLostGenerationAfterSend(own)
                        testHook?.invoke(SyncHookPoint.BEFORE_LEAVING_JOIN, own)
                    } else {
                        retireOwnGenerationIfNeverPointedAt(cloud)
                    }
                    refreshBodyLocations(cloud, bulkTransferAllowed).valueOrElse { return it }
                    join(pointer.generation, pointer.rev, leaving = leaving, pointerFormat = pointer.format)
                    joining = true
                } else if (!resumeAttempt(cloud, generation, bulkTransferAllowed).valueOrElse { return it }) {
                    return deferred("resuming a full send")
                }
            }
        }

        // Every sync's legacy watch ("Migration"); after a migration's first base, only what that did not carry yet.
        takeInLegacy(cloud, handoff, bulkTransferAllowed)?.let { return it }

        val read = ReadPointer(cloud, pointer)
        val listing = list(cloud, generation, read).valueOrElse { return it }
        if (listing.currentRetired) {
            return repairRetiredGeneration(cloud, generation, bulkTransferAllowed)
        }
        recordOrphans(listing.orphans)
        // Only a listed file may be reused: anything else is gone from the cloud, of another
        // generation (but one this device still receives from), or a download that never completed.
        val listed = (listing.deltas.keys + listing.bases.keys + listing.segments.keys).mapTo(mutableSetOf()) { it.fileName } +
            listing.trailing.values.flatMap { files -> files.names + files.segments.keys.map { it.fileName } }
        pruneCache { it in listed }
        if (!joining && cloneDetectedInListing(listing)) {
            if (!bulkTransferAllowed()) return deferred("rejoining after a clone was detected")
            Log.warn(TAG, "Sync: another copy of this database writes as this device; rejoining")
            rejoin(generation)
            joining = true
        }
        // The copies of every file of the current generation this device has not merged are recorded in its departure
        // copies, as a receive before leaving records them, so the receive that leaves the generation — its own replaced
        // without a reset, a self-repair — asks after them before taking a file as gone, even when its listing shows only a
        // copy deleted since, or none, and its lookup by name lags (an ordinary download that failed would otherwise leave
        // nothing of the copy it was after): every listing entry of each listed delta not in `sync_applied`, and of each
        // listed file the departure copies already hold (the known copies and the files awaiting an update the join
        // rejoining a generation this device left moved there, or those a receive before leaving recorded and its join
        // has not taken yet), before any download; a listed base's entries right before the receive fetches it
        // ([receive]'s `onCopiesFound`) — a base the receive does not fetch (an unknown one, when it is not stale and finds
        // no gap) holds nothing beyond the deltas already merged and the unmerged listed deltas recorded here, and would
        // never be merged or pruned; and the copies the
        // ordinary receive's downloads reach by name, or a failed download's lookup by name finds, as each is found. A
        // later sync whose listing and name lookup both miss a file awaiting an update still finds it through a revision
        // recorded here ([pendingNeedingUpdate]). Recording only adds revisions; it never marks a file as awaiting an
        // update. What is recorded leaves the record once merged or covered by a merged base ([dropUnlisted]), and
        // nothing changed writes nothing ([addDepartureCopiesInTransaction]). No download runs yet, so this write needs no
        // [recording] lock; a failure fails the sync, before any cloud call, as the local failure it is.
        // [applied] is read again after a rejoin (which clears `sync_applied`) and before compaction (after this sync's
        // merge), never while a download records.
        var applied = appliedNames()
        fun recordUnmerged() {
            val departure = departureCopies(generation)
            val recordedNames = departure.copies.keys + departure.pending.keys
            addDepartureCopies(
                generation,
                (listing.deltas.keys + listing.bases.keys)
                    .filter { it.fileName !in applied && (it.kind == TransportFileKind.DELTA || it.fileName in recordedNames) }
                    .associate { it.fileName to listing.revs[it].orEmpty() },
            )
        }
        recordUnmerged()
        // Serialised: [fetchDeltas]' downloads run concurrently, and their recordings queue here rather than on the
        // database's write lock.
        val recording = Mutex()
        val recordDepartureCopy: suspend (TransportFileName, Set<String>) -> Unit = { name, revs ->
            if (name.fileName !in applied) recording.withLock { addDepartureCopies(generation, mapOf(name.fileName to revs)) }
        }
        // Compaction's downloads record the same copies ([compact]) of a delta not merged, or of a file the record already
        // holds — not of a base it only reads for its coverage, which this device never merges, as above. [compact] logs
        // and swallows every failure, while a failure to record is a local DB failure, not a fold's: its first one is held
        // here (set under [recording]) and rethrown as soon as [compact] returns, so the sync fails as with the ordinary
        // receive's recorder.
        var compactionRecordFailure: Throwable? = null
        var recordedBeforeCompacting: Set<String> = emptySet()
        val recordDepartureCopyWhileCompacting: suspend (TransportFileName, Set<String>) -> Unit = { name, revs ->
            if (
                name.fileName !in applied &&
                (name.kind == TransportFileKind.DELTA || name.fileName in recordedBeforeCompacting)
            ) {
                recording.withLock {
                    try {
                        addDepartureCopies(generation, mapOf(name.fileName to revs))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        if (compactionRecordFailure == null) compactionRecordFailure = e
                        throw e
                    }
                }
            }
        }
        val downloads = Downloads(tempDir)
        // A left generation's file only a newer build can merge, which this sync completing still reports.
        var needsUpdate: SchemaVersionException? = null
        var receivedAll = false
        var sentAll = false
        try {
            val received = receive(cloud, listing, joining, downloads, bulkTransferAllowed, onCopiesFound = recordDepartureCopy).valueOrElse {
                if (state(SYNC_STATE_KS_REPLACING) != generation) return it
                // Joined again after a replacement that was stopped, this device needs files it had done without. The replacement
                // goes on without those that cannot be had ([receiveBeforeLeaving]); the ordinary receive never would.
                return repairRetiredGeneration(
                    cloud, generation, bulkTransferAllowed, resumable = true,
                    why = "a generation whose replacement was stopped cannot be received (${it.exception.message})",
                )
            }
            if (received !is Received.Done) return deferred("downloading a base")
            // Merged once more, nothing in it is needed again. What is wrong with it is found as before, in a week.
            if (state(SYNC_STATE_KS_REPLACING) != null) deleteState(SYNC_STATE_KS_REPLACING)
            receivedAll = received.complete
            suspend fun rejoinAndReceive(): Result<Received> {
                rejoin(generation)
                // The rejoin cleared `sync_applied`: every listed delta is unmerged again.
                applied = appliedNames()
                recordUnmerged()
                return receive(cloud, listing, joining = true, downloads, bulkTransferAllowed, onCopiesFound = recordDepartureCopy)
                    .onOk { if (it is Received.Done) receivedAll = it.complete }
            }
            if (!joining && cloneDetectedInBases(listing)) {
                if (!bulkTransferAllowed()) return deferred("rejoining after a clone was detected")
                Log.warn(TAG, "Sync: a base covers deltas this device never wrote; rejoining")
                if (rejoinAndReceive().valueOrElse { return it } !is Received.Done) return deferred("downloading a base")
            }
            // Not with pre-delta files still to be settled, which the rest of this sync does: the next one looks again.
            if (!joining && handoff.absorbed == null && changesAreLost(cloud, listing, downloads, bulkTransferAllowed, recordDepartureCopy)) {
                return repairRetiredGeneration(cloud, generation, bulkTransferAllowed, resumable = true, why = "changes are in no file of the current generation any more")
            }
            // Of a base only read for this, a copy is recorded only if the record holds that file already, as with compaction's.
            val recordKnownCopy: suspend (TransportFileName, Set<String>) -> Unit = { name, revs ->
                if (departureCopies(generation).let { name.fileName in it.copies || name.fileName in it.pending }) recordDepartureCopy(name, revs)
            }
            val unproven = if (joining || handoff.absorbed != null) {
                UnprovenChanges.NONE
            } else {
                changesAreUnproven(cloud, listing, downloads, bulkTransferAllowed, recordKnownCopy)
            }
            if (unproven == UnprovenChanges.LOST) {
                return repairRetiredGeneration(cloud, generation, bulkTransferAllowed, resumable = true, why = "a base of the current generation has lost a segment for good")
            }
            // Before the send, so what it merges — recorded in the outbox — goes out with this sync's send.
            needsUpdate = receiveTrailing(cloud, listing, bulkTransferAllowed)
            // Not after a receive that knows it missed something, here or in a generation left: the cache cleanup would
            // judge articles without it. The send below does not wait for it.
            val receivedEverything = receivedAll && !missedElsewhere && needsUpdate == null && receivedAllTrailing(cloud, listing)
            // With pre-delta files to remove, only once all of that is done, which looks at them again and may find one not
            // merged — or once this sync ends without a send, and so without getting there.
            val countAfterLegacy = receivedEverything && handoff.absorbed != null
            if (receivedEverything && !countAfterLegacy) onReceived()
            queueCatchUpOnce(generation)
            queueLeftOut()
            if (sendIsFull() && !bulkTransferAllowed()) {
                if (countAfterLegacy) onReceived()
                return deferred("a full send", DeferralStage.FULL_SEND)
            }
            val sent = sendDeltas(cloud, generation, listing, bulkTransferAllowed).valueOrElse {
                if (countAfterLegacy) onReceived()
                return it
            }
            listing.deltaNames += sent.files
            sentAll = sent.all
            if (sentAll) {
                // Only now that what was merged from the pre-delta files has gone out with a send, or before with a first base:
                // until then they are the only copy another device can find.
                val finished = legacy.finish(cloud, handoff, bulkTransferAllowed)
                if (countAfterLegacy && handoff.complete) onReceived()
                if (finished.valueOrElse { return it } == LegacyCloudFile.Settled.DEFERRED) {
                    return deferred("archiving the pre-delta file")
                }
                // Only now that what the trailing receive merged has gone out with the send.
                markReceivedGenerations(cloud, generation, listing)
            } else if (countAfterLegacy) {
                onReceived()
            }
            // What this sync's receive merged is not recorded again, and the record as the receive's prune left it
            // ([dropUnlisted]) decides which bases compaction's downloads record.
            applied = appliedNames()
            recordedBeforeCompacting = departureCopies(generation).let { it.copies.keys + it.pending.keys }
            fetchBodies(cloud, listing, downloads, hiddenBodiesToo, bulkTransferAllowed).valueOrElse { return it }
            val compacted = compact(cloud, generation, listing, downloads, onCopiesFound = recordDepartureCopyWhileCompacting)
            compactionRecordFailure?.let { throw it }
            compacted.valueOrElse { return it }
            if (listing.duplicatePointer) deleteDuplicatePointers(cloud)
            stale.collect(cloud, listing.doomed, knownPointerRev())
            if (sentAll) setState(SYNC_STATE_LAST_SYNCED_AT, clock.nowMillis().toString())
            // Last: the downloads can take longer than the time a sync gets, over and over, and must hold up nothing else.
            if (sentAll && unproven == UnprovenChanges.UNKNOWN && prepareRejoin(cloud, listing, downloads, bulkTransferAllowed, recordKnownCopy)) {
                Log.warn(TAG, "Sync: nothing tells whether some changes merged before are in a file still; rejoining to send what the cloud lacks")
                // Another device's to the new identity, not merged by it: the next listing shows them.
                listing.deltaNames -= sent.files.toSet()
                if (rejoinAndReceive().valueOrElse { return it } !is Received.Done) return deferred("downloading a base")
                queueCatchUpOnce(generation)
                queueLeftOut()
                if (sendIsFull() && !bulkTransferAllowed()) return deferred("a full send", DeferralStage.FULL_SEND)
                val lacking = sendDeltas(cloud, generation, listing, bulkTransferAllowed).valueOrElse { return it }
                listing.deltaNames += lacking.files
                sentAll = lacking.all
            }
        } finally {
            // Best effort ([downloadAndValidate]): a temporary file left behind must neither replace a failure unwinding
            // through here (a failure to record a copy compaction reached, say) nor fail a sync that completed.
            downloads.deleteAllBestEffort()
            pruneMergedFromCache(listing)
        }
        if (!sentAll) return Result.Ok(SyncOutcome.LeftRowsToSend(needsUpdate))
        return Result.Ok(needsUpdate?.let(SyncOutcome::CompletedNeedingUpdate) ?: SyncOutcome.Completed)
    }

    /**
     * Before this device leaves its own generation, which no pointer names any more and no reset retired ([syncAttempt]
     * — no pointer at all, a created one naming another generation, or a reset's or self-repair's whose `"replaced"`
     * does not name this device's generation): receives what the
     * other devices sent into it, as an ordinary receive (not a joining one). A device that has stopped syncing may hold
     * its changes nowhere else, and the generation's files go once its marker is 30 days old; merged here, they reach
     * the new generation in its base, which is this device's full state. The merge is idempotent, and a gap — a delta
     * garbage-collected, a base gone — only keeps that device's cursor below it while everything else is merged, so a
     * generation whose files are partly gone never holds the replacement up. No clone detection runs here: whichever
     * copy wrote a file, the full send carries what was merged.
     *
     * The receive is exhaustive ([receive]'s `failures`): every listed base this device does not know, or knows to
     * cover something it lacks, is fetched, however recently this device received — what a base alone holds (its
     * deltas garbage-collected, perhaps still listed) must not be left behind.
     *
     * Returns the names of the generation's listed files this receive settled ([Received.Done.settled]: merged now or
     * before, covered by a base merged or known, or gone) for the join that leaves the generation to record as seen
     * ([join]): later syncs go on receiving every file of the generation not recorded ([receiveTrailing]) — one that
     * listing did not show, or one it showed that this receive did not settle. For each listed file it did not settle,
     * the revisions of every listing entry of its name, and of every copy of it a download's fallback by name reached or
     * a failed download's lookup by name found, during this receive or an earlier attempt at it, come with them
     * ([LeftFiles.unsettled]), which the join records too ([TrailingReceiveRecord.Record.known]): should every later
     * listing omit the file, those copies still tell whether it is gone before the trailing receive may end
     * ([endTrailingIfDone]). Each such copy is recorded ([SYNC_STATE_KS_DEPARTURE_COPIES]) — the listing's entries of
     * every listed file not in `sync_applied` in one transaction before any download, a copy a download's fallback finds
     * as it is found, before its contents are requested, and a copy a failed download's lookup by name finds before the
     * failure is returned — so an attempt that fails or stops keeps it: the next attempt asks after it before taking its
     * file as gone, and a file an earlier attempt listed, reached or found that this listing omits is not settled
     * either, unless `sync_applied` holds it. `null`,
     * having merged nothing, when the receive stopped before a base download the network does not allow. A failure is returned for the sync to fail
     * with: the generation is then left only by a later sync, never without its files received — except
     * [CloudDataIncompatibleException], which [DatabaseMerger] and the download's validation raise only once the cloud
     * is confirmed as the cause (a corrupt file, a constraint violation from the cloud rows). Failing the sync with it
     * would offer the cloud-data reset and suspend automatic syncs, and a reset replaces the generation the pointer
     * names — a sound one — not the one being left, whose data a reset would have discarded anyway; so the receive
     * stops there and the generation is left all the same, with only what earlier receives settled ([settledWithoutReceive])
     * returned as seen (and every other listed file as not settled). A receive is one fold merged at its end in one transaction ([receive]), so nothing of the
     * stopped receive is merged; the trailing receive then takes up every other file of the generation, merges what it
     * fetched before the unusable one — one by one, should their merge together find the data unusable too — and records
     * that one as seen, unmerged ([receiveTrailingFrom]), and goes on with the rest.
     *
     * A file that cannot be downloaded does not stop the receive: the others are fetched and merged, and the failure is
     * counted ([FailedDownloads]). The sync still fails with it, and the next one tries again, until it has failed for so
     * long that it counts as one that cannot be had. Only then is the generation left without it, unsettled: the trailing
     * receive goes on asking for it. So a passing failure never leaves a change behind, and a file refused for good never
     * keeps this device in the generation. A
     * [SchemaVersionException] (a file of a newer transport schema) is returned at once: that file is not unusable but
     * needs a newer build, which the sync failing with it asks the user for. Whatever is left behind — a gap, a file
     * not settled or awaiting an update — is noted in [missedElsewhere]. (The trailing receive, by contrast, leaves
     * a file of a newer schema unseen until the app is updated and goes on with the rest, [receiveTrailingFrom].)
     */
    private suspend fun receiveBeforeLeaving(
        cloud: CloudStorage,
        bulkTransferAllowed: suspend () -> Boolean,
    ): Result<LeftFiles?> {
        val generation = checkNotNull(ownGeneration()) { "No generation" }
        val ownListing = list(cloud, generation).valueOrElse { return it }
        // Every listing entry of each listed file not merged yet is recorded before any download, as the trailing receive
        // records its listing's: a later attempt whose listing omits the file, or shows only a copy deleted since, still
        // asks after every copy this one learned of before taking the file as gone. No download runs yet, so this write
        // needs no [recording] lock; a failure fails the sync, before any cloud call, as the local failure it is.
        val applied = appliedNames()
        addDepartureCopies(
            generation,
            (ownListing.deltas.keys + ownListing.bases.keys)
                .filter { it.fileName !in applied }
                .associate { it.fileName to ownListing.revs[it].orEmpty() },
        )
        // What this and earlier attempts recorded — their listings' entries and the copies their fallbacks reached — is
        // asked after too before a file is taken as gone.
        val recorded = departureCopies(generation)
        val listing = Listing(
            deltas = ownListing.deltas,
            bases = ownListing.bases,
            doomed = ownListing.doomed,
            currentRetired = ownListing.currentRetired,
            copies = ownListing.copies,
            serverNow = ownListing.serverNow,
            trailing = ownListing.trailing,
            duplicatePointer = ownListing.duplicatePointer,
            baseCopies = ownListing.baseCopies,
            revs = (ownListing.deltas.keys + ownListing.bases.keys + ownListing.segments.keys)
                .associateWith { ownListing.revs[it].orEmpty() + recorded.copies[it.fileName].orEmpty() },
            segments = ownListing.segments,
        )
        // Only a listed file may be reused, as in the main flow.
        val listed = (listing.deltas.keys + listing.bases.keys + listing.segments.keys).mapTo(mutableSetOf()) { it.fileName } +
            listing.trailing.values.flatMap { files -> files.names + files.segments.keys.map { it.fileName } }
        pruneCache { it in listed }
        val downloads = Downloads(tempDir)
        // The copies this receive's downloads resolve by name are recorded as each is found, before its contents are
        // requested, so a failed or stopped attempt keeps them. Serialised: [fetchDeltas]' downloads run concurrently,
        // and their recordings queue here rather than on the database's write lock.
        val recording = Mutex()
        val earlier = failedDownloads()
        val failures = ReceiveFailures(earlier, unobtainable = unobtainable(earlier, listing.serverNow))
        try {
            val result = receive(cloud, listing, joining = false, downloads, bulkTransferAllowed, failures) { name, revs ->
                recording.withLock { addDepartureCopies(generation, mapOf(name.fileName to revs)) }
            }
            noteFailedDownloads(failures.failed.keys, listing.serverNow)
            val merged = appliedNames() + (result.valueOrNull as? Received.Done)?.settled.orEmpty()
            clearFailedDownloads(
                earlier.keys.filter { fileName ->
                    // Not a segment, forgotten as it is downloaded ([receiveSegments]): one merged before can still be refused
                    // where its places are asked for ([refreshBodyLocations]), and that count must add up over the syncs. Nor a body file.
                    val name = TransportFileName.parse(fileName) ?: return@filter false
                    // A listed base settled without a download still counts where its places are asked for ([refreshBodyLocations]).
                    name !in failures.failed && (downloads.pathFor(name) != null || fileName in merged && name !in listing.bases)
                },
            )
            val unobtainable = unobtainable(failedDownloads(), listing.serverNow)
            val refused = failures.failed.entries.firstOrNull { it.key.fileName !in unobtainable }?.value
            val outcome = when (result) {
                is Result.Ok -> result.value
                is Result.Err -> {
                    if (result.exception !is CloudDataIncompatibleException) return result
                    if (refused != null) return Result.Err(refused)
                    Log.warn(TAG, "Sync: generation $generation holds unusable cloud data; leaving the rest of its receive to the trailing receive: ${result.exception.message}")
                    missedElsewhere = true
                    return Result.Ok(leftFiles(listing, settledWithoutReceive(listing), departureCopies(generation)))
                }
            }
            return when (val received = outcome) {
                Received.Deferred -> Result.Ok(null)
                is Received.Done -> {
                    if (refused != null) return Result.Err(refused)
                    // Not reached after too many failures in a row, all of files that cannot be had but this one.
                    failures.untried.firstOrNull { it.fileName !in unobtainable }?.let {
                        return Result.Err(CloudStorageException("Not received yet: $it"))
                    }
                    if (failures.failed.isNotEmpty()) {
                        Log.warn(TAG, "Sync: ${failures.failed.size} file(s) of generation $generation cannot be downloaded; leaving them to the trailing receive")
                    }
                    val left = leftFiles(listing, received.settled, departureCopies(generation))
                    // A generation no pointer ever named holds no base until this device's full send makes one, and one
                    // retired long ago has lost its files: neither shows a base, and nothing is missed. For any other, no
                    // base means the listing does not show what is there yet.
                    val baseMissing = !received.sawBase && knownPointerRev() != null && !ownListing.currentFilesMayBeGone
                    if (received.missed || baseMissing || left.unsettled.isNotEmpty() || left.pending.isNotEmpty()) missedElsewhere = true
                    Result.Ok(left)
                }
            }
        } finally {
            // Best effort, as in [syncAttempt].
            downloads.deleteAllBestEffort()
            pruneMergedFromCache(listing)
        }
    }

    /**
     * [settled], the names of [listing]'s files a receive before leaving settled, with the revisions of every listing
     * entry of each listed file it did not settle, and of every copy of it the receives before leaving this generation
     * learned of — their listings' entries and the copies their downloads resolved by name ([recorded], per file name,
     * [SYNC_STATE_KS_DEPARTURE_COPIES]) ([LeftFiles]). A recorded file [listing] does not show (an earlier attempt's
     * listing did, or its fallback reached it, or the join that rejoined the generation moved it there) is not settled either, unless `sync_applied` holds it: its recorded copies come with it. A file
     * [recorded] holds as awaiting an update ([TrailingReceiveRecord.DepartureCopies.pending]) not settled that way goes
     * to [LeftFiles.pending] with its version and those revisions, possibly none, rather than to [LeftFiles.unsettled].
     */
    private fun leftFiles(listing: Listing, settled: Set<String>, recorded: TrailingReceiveRecord.DepartureCopies): LeftFiles {
        val unsettled = mutableMapOf<String, Set<String>>()
        for (name in listing.deltas.keys + listing.bases.keys) {
            if (name.fileName in settled) continue
            unsettled[name.fileName] = unsettled[name.fileName].orEmpty() + listing.revs[name].orEmpty() + recorded.copies[name.fileName].orEmpty()
        }
        val unlisted = (recorded.copies.keys + recorded.pending.keys).filter { it !in unsettled && it !in settled }
        val applied = if (unlisted.isNotEmpty()) appliedNames() else emptySet()
        for (name in unlisted) {
            if (name in applied) continue
            unsettled[name] = recorded.copies[name].orEmpty()
        }
        val pending = mutableMapOf<String, TrailingReceiveRecord.PendingFile>()
        for ((name, version) in recorded.pending) {
            val revs = unsettled.remove(name) ?: continue
            pending[name] = TrailingReceiveRecord.PendingFile(version, revs)
        }
        return LeftFiles(seen = settled, unsettled = unsettled, pending = pending)
    }

    /**
     * The departure copies of [generation] ([SYNC_STATE_KS_DEPARTURE_COPIES]), this device's own generation (the one it
     * is in, or is about to leave): the revisions of the copies the ordinary receive (compaction's downloads included)
     * and the receive before leaving learned of for each of its files not yet merged, per file name — every listing
     * entry of each such listed file, and every copy their downloads reached by name or a failed download's lookup by
     * name found (see [syncAttempt] for which the ordinary receive records) — and those the
     * trailing-receive record held for [generation]'s unseen files when this device joined it, with the versions of the
     * files it held as awaiting an update ([join], [TrailingReceiveRecord.DepartureCopies.pending]); empty when it records
     * another generation or none.
     */
    private fun departureCopies(generation: String): TrailingReceiveRecord.DepartureCopies =
        TrailingReceiveRecord.decodeDepartureCopies(state(SYNC_STATE_KS_DEPARTURE_COPIES))
            ?.takeIf { it.generation == generation }
            ?: TrailingReceiveRecord.DepartureCopies(generation, emptyMap())

    /**
     * Adds [copies] — revisions per file name — to the copies recorded for [generation], this device's own generation
     * that its ordinary receive or the receive before leaving records them for ([SYNC_STATE_KS_DEPARTURE_COPIES]), in
     * one transaction that reads the record again
     * ([addDepartureCopiesInTransaction]).
     */
    private fun addDepartureCopies(generation: String, copies: Map<String, Set<String>>) {
        if (copies.values.all { it.isEmpty() }) return
        db.transaction { addDepartureCopiesInTransaction(generation, copies) }
    }

    /**
     * [addDepartureCopies]' body, for a caller already inside a transaction ([join]): reads the record again, replaces
     * one naming another generation, skips an empty set of revisions, and writes nothing when nothing changes. [pending]
     * — the transport schema versions of files awaiting an update, by name ([TrailingReceiveRecord.DepartureCopies.pending])
     * — is added too, with or without revisions in [copies]; a name already recorded keeps the greater version.
     */
    private fun addDepartureCopiesInTransaction(
        generation: String,
        copies: Map<String, Set<String>>,
        pending: Map<String, Long> = emptyMap(),
    ) {
        val adding = copies.filterValues { it.isNotEmpty() }
        if (adding.isEmpty() && pending.isEmpty()) return
        val stored = TrailingReceiveRecord.decodeDepartureCopies(state(SYNC_STATE_KS_DEPARTURE_COPIES))
            ?.takeIf { it.generation == generation }
        val before = stored?.copies.orEmpty()
        val pendingBefore = stored?.pending.orEmpty()
        if (
            stored != null &&
            adding.all { (name, revs) -> before[name].orEmpty().containsAll(revs) } &&
            pending.all { (name, version) -> (pendingBefore[name] ?: Long.MIN_VALUE) >= version }
        ) {
            return
        }
        val after = before.toMutableMap()
        for ((name, revs) in adding) after[name] = after[name].orEmpty() + revs
        val pendingAfter = pendingBefore.toMutableMap()
        for ((name, version) in pending) pendingAfter[name] = maxOf(pendingAfter[name] ?: version, version)
        val record = TrailingReceiveRecord.DepartureCopies(generation, after, pendingAfter)
        setState(SYNC_STATE_KS_DEPARTURE_COPIES, TrailingReceiveRecord.encodeDepartureCopies(record))
    }

    /**
     * The files of [listing] that earlier receives have settled, for a receive before leaving that stopped
     * ([receiveBeforeLeaving]): every listed file in `sync_applied`, every listed base this device knows that covers
     * nothing it lacks, and every listed delta such a base covers. Nothing else counts as seen, so the trailing receive
     * fetches it.
     */
    private fun settledWithoutReceive(listing: Listing): Set<String> {
        val merged = readMergedState()
        val listedNames = listing.bases.keys.mapTo(mutableSetOf()) { it.fileName }
        val complete = loadBases().values.filter { it.name in listedNames && !merged.lacks(it) }
        return buildSet {
            (listing.deltas.keys + listing.bases.keys).filter { it.fileName in merged.applied }.mapTo(this) { it.fileName }
            complete.mapTo(this) { it.name }
            listing.deltas.keys.filter { name -> complete.any { it.covers(name, listing.seen(name)) } }.mapTo(this) { it.fileName }
        }
    }

    // ---- The trailing receive ----

    /**
     * The trailing receive ("Never pointed at again"): for every generation this device left after receiving from it, or
     * took up as an orphaned one ([recordOrphans]), and still records ([SYNC_STATE_KS_TRAILING_RECEIVE]), merges the files
     * [listing] shows there that it has not seen — a delta that reached the generation after the receive before leaving listed it, or one that listing did not
     * show yet — so a change only a device that has since stopped syncing sent there still reaches the current
     * generation. The merge runs with capture on ([mergeTrailing]): what it changes is recorded in the outbox and goes
     * out with this sync's send, as the pre-delta merge's changes do.
     *
     * It never fails the sync: the generation left is not the current one, and a problem there must not stop this one
     * ([receiveTrailingFrom] says what happens instead). Returns the first [SchemaVersionException] a generation's
     * receive met — a file left unseen until the app is updated — for the completed sync to report
     * ([SyncOutcome.CompletedNeedingUpdate]); failing that, one for a file recorded as awaiting an update that is still
     * there ([pendingNeedingUpdate]) — in a generation the record holds, or in the current one when this device rejoined
     * it — so the request does not lapse while a lagging listing omits it, or a receive did not reach it this time; or
     * `null`.
     */
    private suspend fun receiveTrailing(
        cloud: CloudStorage,
        listing: Listing,
        bulkTransferAllowed: suspend () -> Boolean,
    ): SchemaVersionException? {
        var first: SchemaVersionException? = null
        for ((generation, files) in listing.trailing.entries.sortedBy { it.key }) {
            val newer = receiveTrailingFrom(cloud, generation, files, listing.serverNow, bulkTransferAllowed)
            if (first == null) first = newer
        }
        return first ?: pendingNeedingUpdate(
            cloud,
            listing.trailing.mapValues { it.value.names },
            (listing.deltas.keys + listing.bases.keys).mapTo(mutableSetOf()) { it.fileName },
        )
    }

    /**
     * Merges the pre-delta files ([LegacyCloudFile.takeIn]); returns what to end the sync with, or `null` to go on — also
     * when some may be left, which the sync then notes ([missedElsewhere]).
     */
    private suspend fun takeInLegacy(
        cloud: CloudStorage,
        handoff: LegacyCloudFile.Handoff,
        bulkTransferAllowed: suspend () -> Boolean,
    ): Result<SyncOutcome>? {
        when (legacy.takeIn(cloud, handoff, bulkTransferAllowed).valueOrElse { return it }) {
            LegacyCloudFile.Settled.DONE -> Unit
            LegacyCloudFile.Settled.DEFERRED -> return deferred("the pre-delta file")
            LegacyCloudFile.Settled.COPIES_UNKNOWN -> missedElsewhere = true
        }
        return null
    }

    /**
     * Receives from the generations this device left ([receiveTrailing]) after a sync that replaced its generation failed
     * with [failure], and counts the sync as having received everything ([onReceived]) if nothing is missed. The failed
     * send must not hold that receive up: a send may keep failing because there is too much to send, which only a cache
     * cleanup changes, and the cleanup must not judge articles without what those files hold. What it merges is in the
     * full send of the next attempt. Best effort ([receiveTrailing]). Returns the failure to end the sync with.
     *
     * [pointerRev] is the revision of the pointer that was to be replaced, `null` when there was none. A pointer that is
     * another by now, written by a device faster than this failed send, may name a base this sync has not received: the
     * sync then does not count, and the next one receives it. One just created may still be missed, since Google
     * Drive's lookup by name can lag (`docs/known-issues.md`).
     */
    private suspend fun receiveAfterFailedReplacement(
        cloud: CloudStorage,
        failure: Result.Err,
        pointerRev: String?,
        bulkTransferAllowed: suspend () -> Boolean,
    ): Result.Err {
        suspend fun pointerUnchanged() = when (val current = cloud.metadata(SYNC_POINTER_PATH)) {
            is Result.Ok -> current.value?.rev == pointerRev
            is Result.Err -> false
        }
        if (trailingRecord().isEmpty()) {
            if (!missedElsewhere && pointerUnchanged()) onReceived()
            return failure
        }
        val generation = checkNotNull(ownGeneration()) { "No generation" }
        val listing = list(cloud, generation).valueOrElse { return failure }
        val needsUpdate = receiveTrailing(cloud, listing, bulkTransferAllowed)
        if (!missedElsewhere && needsUpdate == null && receivedAllTrailing(cloud, listing) && pointerUnchanged()) onReceived()
        return failure
    }

    /**
     * Whether this device has received every file [listing] shows of each generation it still receives from, and no other
     * file it knows of there is left: one the listing does not show is asked after by its recorded copies, as
     * [endTrailingIfDone] does, but whether or not the generation's files may go yet. A file found unusable counts as
     * received: it is recorded as seen, and nothing would ever change that.
     */
    private suspend fun receivedAllTrailing(cloud: CloudStorage, listing: Listing): Boolean {
        val record = trailingRecordFull()
        // The listed files first: no lookup is made while one of them is still to be received.
        if (listing.trailing.any { (left, files) -> record.seen[left]?.containsAll(files.names) == false }) return false
        for (left in listing.trailing.keys) {
            for ((fileName, revs) in record.known[left].orEmpty()) {
                val lookup = lookUpCopies(cloud, fileName, revs, "of left generation $left")
                if (lookup is CopyLookup.Present) recordLookup(left, fileName, lookup)
                if (lookup != CopyLookup.Gone) return false
            }
            for ((fileName, file) in record.pending[left].orEmpty()) {
                if (pendingFileGone(cloud, left, fileName, file) != CopyLookup.Gone) return false
            }
        }
        return true
    }

    /**
     * A [SchemaVersionException] for the first file recorded as awaiting an update ([TrailingReceiveRecord.Record.pending],
     * by generation and name) that is newer than this build and still there: shown in [listed] (the names a listing
     * showed, per left generation) — met there before and not reached by this sync's receive (a transient failure, a
     * base waiting for the network) — or, when the listing omits it, not gone ([pendingFileGone]: found through a
     * recorded revision or by name, a lookup that failed — taken as the file being there, as it was when last seen,
     * logged and never failing the sync — or no revision recorded). Failing that, the same for a file of the current
     * generation the departure copies hold as awaiting an update ([TrailingReceiveRecord.DepartureCopies.pending]): this
     * device rejoined a generation it had left — the pointer naming it again, its retirement marker not listed yet — and
     * the file is shown in [listedCurrent] (the names this sync's listing showed in the current generation: the ordinary
     * receive does not always fetch a listed file — an unknown base, when that receive is not stale and finds no gap —
     * so a listed one counts as there) or, when the listing omits it, is not gone by the same rule over the revisions
     * recorded there — which the rejoined generation's ordinary receive adds to, for every file the departure copies
     * hold (known copies and files awaiting an update alike), as a receive before leaving does: every listing entry of
     * such a file, and every copy its download reached by name or a failed download's lookup by name found
     * ([syncAttempt]). `null` when there is none — a file older
     * than or as new as this build (recorded before the app was updated) needs no update, and one gone needs none either.
     * A pending name is never dropped here (that stays [TrailingReceiveRecord]'s, [endTrailingIfDone]'s and [join]'s); a
     * lookup that finds the file only updates the revisions recorded for it ([recordLookup], or for the current
     * generation [addDepartureCopies], which adds the copy found and removes none).
     */
    private suspend fun pendingNeedingUpdate(
        cloud: CloudStorage,
        listed: Map<String, Set<String>>,
        listedCurrent: Set<String>,
    ): SchemaVersionException? {
        for ((generation, names) in trailingRecordFull().pending.entries.sortedBy { it.key }) {
            val listedThere = listed[generation].orEmpty()
            for ((fileName, file) in names.entries.sortedBy { it.key }) {
                if (file.version <= TransportSchema.VERSION) continue
                val stillThere = fileName in listedThere || when (val lookup = pendingFileGone(cloud, generation, fileName, file)) {
                    CopyLookup.Gone -> false
                    CopyLookup.Unknown -> true
                    is CopyLookup.Present -> {
                        recordLookup(generation, fileName, lookup)
                        true
                    }
                }
                if (stillThere) {
                    Log.info(TAG, "Sync: left generation $generation still holds $fileName, of a newer transport schema; asking for an update")
                    return SchemaVersionException(localVersion = TransportSchema.VERSION, cloudVersion = file.version)
                }
            }
        }
        val current = ownGeneration() ?: return null
        val departure = departureCopies(current)
        for ((fileName, version) in departure.pending.entries.sortedBy { it.key }) {
            if (version <= TransportSchema.VERSION) continue
            val file = TrailingReceiveRecord.PendingFile(version, departure.copies[fileName].orEmpty())
            val stillThere = fileName in listedCurrent || when (val lookup = pendingFileGone(cloud, current, fileName, file)) {
                CopyLookup.Gone -> false
                CopyLookup.Unknown -> true
                is CopyLookup.Present -> {
                    addDepartureCopies(current, mapOf(fileName to setOfNotNull(lookup.foundRev)))
                    true
                }
            }
            if (stillThere) {
                Log.info(TAG, "Sync: rejoined generation $current still holds $fileName, of a newer transport schema; asking for an update")
                return SchemaVersionException(localVersion = TransportSchema.VERSION, cloudVersion = version)
            }
        }
        return null
    }

    /**
     * [receiveTrailing] for one [generation]: fetches and validates every file of [files] not yet seen (bases first,
     * each name order), folds them into one file and merges that in one transaction, which also records their names as
     * seen. Afterwards — or right away, with nothing left to fetch — the record of the generation ends once its files may
     * be deleted ([TrailingFiles.mayGo]) and every file awaiting an update, and every unseen file an earlier listing
     * showed, is gone ([endTrailingIfDone]): every file the listing showed has then been seen, and the generation's files
     * go from the next sync on (until then this device's own deletions skip them, [StaleCloudFiles.deletable]'s `keep`).
     *
     * Before any download, the revisions of every listing entry of every unseen file are added to those recorded for it
     * ([TrailingReceiveRecord.Record.known], or [TrailingReceiveRecord.Record.pending] for a file awaiting an update), so
     * a stop or failure later in this receive — or a file it does not reach — keeps them; a failed download is then taken
     * as a file gone only once every recorded copy, of this listing or an earlier one, is absent and its name finds
     * nothing ([lookUpCopies]), never because this sync's listing and name lookup both miss a copy still there.
     *
     * - A base the network does not allow now ([bulkTransferAllowed]) is skipped with every unseen base after it, left
     *   unseen for a later sync on a network that allows it, while the unseen deltas are still fetched, merged and
     *   recorded (a fold equals the files it replaces, so merging them without the bases loses nothing); the generation's
     *   record stays until its bases are seen.
     * - A file that cannot be downloaded is left unseen for the next sync, which tries it after the others, and the rest
     *   are received without it, until [KS_DOWNLOAD_FAILURES_IN_ROW] downloads in a row have failed ([ReceiveFailures]).
     * - Any other transient failure (rejected credentials, a validation that could not decide, a merge failing, or a local
     *   failure while fetching or folding — [trailingLocalStep]) is logged and merges and records nothing from there on; the next sync
     *   tries again. One partway through merging the files one by one ([mergeTrailingFetched]) leaves the files already
     *   merged alone, and their names recorded with them, committed.
     *   A failure after the merge's commit (indexing) leaves the names recorded, since they commit with the merge, and
     *   `sync_index_pending` retries the indexing.
     * - Unusable cloud data ([CloudDataIncompatibleException]) is not offered as a reset, which would replace the sound
     *   current generation. A file whose validation finds it unusable is recorded as seen and merged not at all — left in
     *   the generation's files, recoverable by hand until they are deleted — while the files this receive fetched before
     *   it are merged and recorded as usual; the files after it, and those listed later, are received by the next sync.
     *   An unusable segment of a base is left the same way, alone: the base's own rows and its other segments are merged
     *   and the base is recorded as seen, once no segment of it is missing any more ([fetchSegments]).
     *   When the merge itself finds the data unusable, which does not tell the file it came from, the files it folded are
     *   merged one by one ([mergeTrailingFetched]), so only a file shown unusable on its own is recorded unmerged.
     * - A file of a newer transport schema ([SchemaVersionException]) is not unusable but needs an updated build: it is
     *   skipped and not recorded as seen but, at once, as awaiting an update with the version it was met as
     *   ([TrailingReceiveRecord.Record.pending]), so it stays unseen until the app is updated, and the generation's
     *   record, with its files, stays while the file is there — also while a lagging listing omits it
     *   ([endTrailingIfDone]). The files after it are fetched, folded, merged and recorded as usual (a fold equals the
     *   files it replaces, so merging them without it loses nothing). The first one is returned, for the sync to ask the
     *   user to update the app without failing; while the file stays there, later syncs ask too, also when they do not
     *   meet it ([receiveTrailing]).
     * - Cancellation before the merge commits merges and records nothing (the merge is one transaction); once it has
     *   committed — during the post-commit id publication or indexing ([mergeAndRefresh]) — the merged rows and the names
     *   recorded with them stay, and `sync_index_pending` retries the indexing.
     */
    private suspend fun receiveTrailingFrom(
        cloud: CloudStorage,
        generation: String,
        files: TrailingFiles,
        serverNow: Long?,
        bulkTransferAllowed: suspend () -> Boolean,
    ): SchemaVersionException? {
        val seen = trailingRecord()[generation] ?: return null
        val earlierFailures = failedDownloads()
        val failures = ReceiveFailures(earlierFailures)
        // Bases first, but any file that failed before after every one that has not.
        val unseen = (files.bases.keys + files.deltas.keys).filter { it.fileName !in seen }.sortedWith(
            compareBy<TransportFileName> { it.fileName in earlierFailures }
                .thenBy { if (it.fileName in earlierFailures) 0 else if (it.kind == TransportFileKind.BASE) 1 else 2 }
                .then(failures.order),
        )
        // Every copy the listing shows of every unseen file is recorded now, in one transaction before any download, so a
        // stop or a failure later in this receive keeps them, also when it does not reach the file (a base the network
        // gate skips, a transient failure on an earlier file): they tell whether the file is gone while later listings and
        // name lookups miss it.
        recordRevs(generation, add = unseen.associate { it.fileName to files.revs[it].orEmpty() })
        if (unseen.isEmpty()) {
            endTrailingIfDone(cloud, generation, files)
            return null
        }
        // The first file only a newer build can merge, left unseen.
        var newer: SchemaVersionException? = null
        // Whether the network refused a base, so this and the remaining bases are left unseen.
        var basesSkipped = false
        // Whether a base was left unseen for want of a segment.
        var incompleteBase = false
        // The segments the bases received are without.
        val goneSegments = mutableSetOf<String>()
        // Its own download paths and fold file: the ordinary receive's are still in use until the send.
        // With every copy this device knows of per name — the listing's entries, and the revisions recorded for the file,
        // read after the write above — so a failed download is taken as a file gone only once every one is absent
        // (lookUpCopies).
        val recorded = trailingRecordFull().let { record ->
            record.known[generation].orEmpty() + record.pending[generation].orEmpty().mapValues { it.value.revs }
        }
        val source = Listing(
            deltas = files.deltas,
            bases = files.bases.toMutableMap(),
            doomed = emptyList(),
            currentRetired = false,
            copies = files.copies,
            // Never folded into a base of its own.
            serverNow = null,
            revs = unseen.associateWith { files.revs[it].orEmpty() + recorded[it.fileName].orEmpty() } +
                files.segments.keys.associateWith { files.revs[it].orEmpty() },
            segments = files.segments,
        )
        val downloads = Downloads(tempDir, prefix = "ks-trailing-in")
        val accumulator = FileIO.join(tempDir, "ks-trailing.db")
        var accumulatorCreated = false
        val fetched = mutableListOf<String>()
        // The files of [fetched] folded into [accumulator] (not found gone), by name: each with the segments folded with it.
        val folded = mutableMapOf<String, List<TransportFileName>>()
        try {
            for (name in unseen) {
                if (failures.stopped) {
                    Log.warn(TAG, "Sync: $KS_DOWNLOAD_FAILURES_IN_ROW downloads from left generation $generation failed in a row; the next sync tries the rest")
                    break
                }
                if (name.kind == TransportFileKind.BASE && (basesSkipped || !bulkTransferAllowed())) {
                    if (!basesSkipped) {
                        Log.info(TAG, "Sync: the bases of left generation $generation wait for a network that allows bulk transfers; receiving its deltas")
                    }
                    basesSkipped = true
                    continue
                }
                // The copy a newer-schema file came from: the one a download actually got (a fallback by name may find
                // another copy), or, for a cached copy, the one it was downloaded as.
                var tooNewRev: String? = null
                val fetchedFile = trailingLocalStep(generation) {
                    // A copy a fallback by name finds is in the trailing record before its contents are requested — so
                    // before a failure's lookup and the cache move, and a process killed during the transfer keeps it
                    // too: whatever follows, it is asked after until the file is seen or gone ([recordRevs]).
                    fetch(
                        cloud,
                        name,
                        source,
                        downloads,
                        onTooNew = { tooNewRev = it },
                        onCopiesFound = { addKnownRevs(generation, name.fileName, it) },
                    )
                } ?: return newer
                // The segments of a base come with it, but for those unusable on their own.
                val parts = trailingLocalStep(generation) {
                    if (fetchedFile.valueOrNull == null) Result.Ok(emptyList()) else fetchSegments(cloud, name, source, downloads, serverNow, goneSegments, bulkTransferAllowed)
                } ?: return newer
                if (parts is Result.Ok && parts.value == null) {
                    // Left unseen, and with it the generation's record: nothing of it is merged.
                    incompleteBase = true
                    continue
                }
                val received = if (parts is Result.Err) parts else fetchedFile
                failures.count(name, received)
                if (failures.takes(name, received)) {
                    // Left unseen, and with it the generation's record; the others are received without it.
                    Log.warn(TAG, "Sync: receiving ${name.fileName} from left generation $generation failed; the next sync tries again")
                    noteFailedDownloads(listOf(name), serverNow)
                    continue
                }
                val coverage = when (val result = received) {
                    is Result.Ok -> result.value
                    is Result.Err -> {
                        val failure = result.exception
                        if (failure is SchemaVersionException) {
                            Log.warn(TAG, "Sync: left generation $generation holds ${name.fileName}, of a newer transport schema; leaving it unseen until the app is updated")
                            // Recorded at once: a later failure in this receive records nothing more, and the next
                            // sync's listing may omit the file, which must not end the record while it is still there.
                            // With the revision of every copy the listing shows and of the copy downloaded (for a cached
                            // copy, the one it was downloaded as), which later tell whether a copy is still there even
                            // while a lagging listing and name lookup miss it (pendingFileGone). The revisions recorded
                            // before stay.
                            val revs = checkNotNull(files.revs[name]) { "An unseen file not listed" } + setOfNotNull(tooNewRev)
                            testHook?.invoke(SyncHookPoint.BEFORE_TRAILING_PENDING, name.fileName)
                            addTrailingPending(generation, name.fileName, TrailingReceiveRecord.PendingFile(failure.cloudVersion, revs))
                            if (newer == null) newer = failure
                            continue
                        }
                        if (failure is CloudDataIncompatibleException && accumulatorCreated) {
                            // The files folded before this one passed validation: merge them, recording them and then
                            // this one as seen; the files after it are left to the next sync.
                            Log.warn(TAG, "Sync: left generation $generation holds an unusable file, ${name.fileName}; merging the files fetched before it and leaving it unmerged: ${result.exception.message}")
                            if (mergeTrailingFetched(generation, accumulator, fetched, folded, downloads, unusable = name.fileName)) {
                                Log.info(TAG, "Sync: received ${fetched.size} file(s) from left generation $generation")
                            }
                        } else {
                            settleTrailingFailure(generation, failure, fetched + name.fileName)
                        }
                        return newer
                    }
                }
                fetched += name.fileName
                // Gone meanwhile: nothing to merge, and nothing to wait for.
                if (coverage == null) continue
                if (!accumulatorCreated) {
                    val meta = TransportMeta(generation, TransportFileKind.BASE, deviceId(), 1, clock.nowMillis())
                    // Marked created only once it is: a failed creation may have found the path occupied by something
                    // not ours, and the next creation deletes what it left first.
                    trailingLocalStep(generation) { TransportFiles.createEmpty(accumulator, meta) } ?: return newer
                    accumulatorCreated = true
                }
                setPhase(SyncPhase.MERGING)
                trailingLocalStep(generation) { foldAll(accumulator, listOf(name) + parts.valueOrNull.orEmpty(), downloads) } ?: return newer
                folded[name.fileName] = listOf(name) + parts.valueOrNull.orEmpty()
            }
            clearFailedDownloads(fetched + goneSegments)
            if (accumulatorCreated) {
                if (!mergeTrailingFetched(generation, accumulator, fetched, folded, downloads, unusable = null)) return newer
            } else {
                db.transaction { saveTrailingRecord(trailingRecordWith(generation, fetched)) }
            }
            Log.info(TAG, "Sync: received ${fetched.size} file(s) from left generation $generation")
            // A file left unseen keeps the record, and with it the generation's files.
            if (newer == null && !basesSkipped && !incompleteBase && !failures.any) endTrailingIfDone(cloud, generation, files)
            return newer
        } finally {
            // Best effort: a temporary file left behind must not overturn what this receive merged and recorded, nor fail
            // the sync ([receiveTrailing] never does). It is harmless: the next fold file's creation deletes what is at its
            // path first. The next unpack to a download path overwrites the file but not a `-journal` left beside it; such a
            // journal never reaches the new file, since every download is first opened read-only (validation), which
            // SQLite refuses rather than rolling a hot journal back, so the file fails as undetermined, and that failure
            // tries to delete the file and its journal (`downloadAndValidate`); should that fail, the next attempt fails
            // the same way.
            downloads.deleteAllBestEffort()
            if (accumulatorCreated) deleteDbBestEffort(accumulator)
        }
    }

    /**
     * Runs [step], a piece of [receiveTrailingFrom]'s local work for [generation] (a fetch, creating or folding into its
     * fold file), and returns its value — or `null` when it threw: anything but cancellation is logged and taken as a
     * transient failure, so the caller returns merging and recording nothing more — what [mergeTrailingFetched] already
     * merged one file at a time stays committed, with its names recorded — and the next sync tries again. The
     * generation is no longer the current one, and throwing would stop the current generation's send in every sync for as
     * long as the local fault lasts ([receiveTrailing] never fails the sync; error-design.md's best-effort list).
     */
    private inline fun <T : Any> trailingLocalStep(generation: String, step: () -> T): T? =
        try {
            step()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.warn(TAG, "Sync: receiving from left generation $generation failed locally; the next sync tries again", e)
            null
        }

    /**
     * The trailing receive's merge of what it fetched from [generation] ([fetched], in fetch order — the files [folded]
     * into [accumulator] and those found gone), recording those names — and then [unusable], a file whose validation
     * found it unusable, unmerged — as seen. Returns whether every name was recorded.
     *
     * Should the merge of the whole fold find the data unusable while it holds more than one file — which does not tell
     * the file it came from — nothing is recorded for it: instead each folded file is merged alone, in fetch order, from
     * its downloaded copy ([downloads]) in a fresh fold file, recording its name and those found gone before it. A file
     * whose own merge finds the data unusable is recorded as seen, merged not at all, and the next one goes on; a transient
     * failure stops there, leaving what was merged so far recorded and the rest to the next sync. A fold equals the files
     * it replaces, so merging them one by one loses nothing, and only a file shown unusable on its own is left unmerged.
     * With one folded file the failure names it, so it is recorded unmerged at once ([settleTrailingFailure]).
     *
     * A base with segments is such files too: its own rows are merged first, then each segment, with them since its articles
     * need their feeds. Its name is recorded with the last, so a failure on the way leaves all of it to the next sync.
     */
    private suspend fun mergeTrailingFetched(
        generation: String,
        accumulator: String,
        fetched: List<String>,
        folded: Map<String, List<TransportFileName>>,
        downloads: Downloads,
        unusable: String?,
    ): Boolean {
        val all = fetched + listOfNotNull(unusable)
        testHook?.invoke(SyncHookPoint.BEFORE_TRAILING_MERGE, "")
        val whole = mergeTrailing(accumulator, trailingRecordWith(generation, all))
        val failure = (whole as? Result.Err)?.exception ?: return true
        if (failure !is CloudDataIncompatibleException || folded.values.sumOf { it.size } <= 1) {
            settleTrailingFailure(generation, failure, all)
            return false
        }
        Log.warn(TAG, "Sync: the fold of ${folded.values.sumOf { it.size }} file(s) from left generation $generation holds unusable data; merging them one by one: ${failure.message}")
        // Names found gone since the last file settled, recorded with the next one.
        val pending = mutableListOf<String>()
        for (fileName in fetched) {
            val files = folded[fileName]
            if (files == null) {
                pending += fileName
                continue
            }
            val meta = TransportMeta(generation, TransportFileKind.BASE, deviceId(), 1, clock.nowMillis())
            for (file in files) {
                val names = if (file == files.last()) pending + fileName else emptyList()
                trailingLocalStep(generation) {
                    TransportFiles.createEmpty(accumulator, meta)
                    foldAll(accumulator, listOf(files.first(), file).distinct(), downloads)
                } ?: return false
                testHook?.invoke(SyncHookPoint.BEFORE_TRAILING_MERGE, file.fileName)
                val alone = mergeTrailing(accumulator, trailingRecordWith(generation, names))
                if (alone is Result.Err) {
                    settleTrailingFailure(generation, alone.exception, names, file.fileName)
                    if (alone.exception !is CloudDataIncompatibleException) return false
                }
            }
            pending.clear()
        }
        val rest = pending + listOfNotNull(unusable)
        if (rest.isNotEmpty()) {
            db.transaction { saveTrailingRecord(trailingRecordWith(generation, rest)) }
        }
        return true
    }

    /**
     * Downloads the segments of [base], already in [downloads], for a trailing receive, which merges them with it, and returns
     * those there are to merge: one that is unusable is left out, as an unusable file is, and costs neither [base] nor the
     * others. `null` when one is missing, or not started since the network does not allow it: the base is left for a later sync.
     * One that was missing for as long as it takes a file to count as impossible to have ([FailedDownloads]) is left out as well
     * and added to [gone],
     * or a base whose segment someone deleted would keep this device receiving from the generation for good.
     */
    private suspend fun fetchSegments(
        cloud: CloudStorage,
        base: TransportFileName,
        listing: Listing,
        downloads: Downloads,
        serverNow: Long?,
        gone: MutableSet<String>,
        bulkTransferAllowed: suspend () -> Boolean,
    ): Result<List<TransportFileName>?> {
        val path = checkNotNull(downloads.pathFor(base))
        val segments = TransportFiles.segments(path)
        if (segments.isEmpty()) return Result.Ok(emptyList())
        val feeds = TransportFiles.feedIds(path)
        val usable = mutableListOf<TransportFileName>()
        val missing = mutableSetOf<TransportFileName>()
        var forbidden = false
        val fetched = fetchEach(
            cloud, segments, listing, downloads, mayStart = { bulkTransferAllowed().also { if (!it) forbidden = true } }, stopAt = { it !is CloudDataIncompatibleException },
        )
        clearFailedDownloads(segments.filter { downloads.pathFor(it) != null }.map { it.fileName })
        for ((segment, result) in fetched) {
            when {
                result is Result.Err && result.exception !is CloudDataIncompatibleException -> return result
                result is Result.Err ->
                    Log.warn(TAG, "Sync: segment $segment of base $base is unusable; leaving it unmerged: ${result.exception.message}")
                result.valueOrNull == null -> missing += segment
                !TransportFiles.articleFeeds(checkNotNull(downloads.pathFor(segment))).all(feeds::contains) -> danglingSegment(segment, base)
                else -> usable += segment
            }
        }
        if (missing.isNotEmpty()) {
            // Whether one is missing or was not asked for is not told apart then.
            if (!forbidden) noteFailedDownloads(missing, serverNow)
            val unobtainable = unobtainable(failedDownloads(), serverNow)
            if (forbidden || missing.any { it.fileName !in unobtainable }) {
                Log.info(TAG, "Sync: ${missing.size} of the ${segments.size} segments of base $base are not received; leaving the base")
                return Result.Ok(null)
            }
            Log.warn(TAG, "Sync: ${missing.size} of the ${segments.size} segments of base $base are gone; receiving the base without them")
            missing.mapTo(gone) { it.fileName }
        }
        return Result.Ok(usable)
    }

    /** The failure for a [segment] with articles of a feed its [base] does not have. */
    private fun danglingSegment(segment: TransportFileName, base: TransportFileName): Result.Err {
        Log.warn(TAG, "Sync: segment $segment holds articles of a feed base $base does not have")
        return Result.Err(CloudDataIncompatibleException("Cloud file is corrupt"))
    }

    /** Folds [files], all in [downloads], into the fold file of a trailing receive: rows only. */
    private fun foldAll(accumulator: String, files: List<TransportFileName>, downloads: Downloads) {
        for (file in files) TransportFiles.fold(accumulator, checkNotNull(downloads.pathFor(file)), file, extendVector = false, coverage = false)
    }

    /** The trailing-receive record with [names] added to [generation]'s seen names (kept as is when it is not recorded). */
    private fun trailingRecordWith(generation: String, names: Collection<String>): Map<String, Set<String>> {
        val record = trailingRecord().toMutableMap()
        record[generation]?.let { record[generation] = it + names }
        return record
    }

    /**
     * What a failed trailing merge or fetch leaves: for unusable cloud data, [fetched] recorded as seen, merged not at
     * all — a file found unusable with only files found gone before it, or the one file a merge was of; for anything
     * else, nothing (the next sync tries again). [unmerged] is what the log names.
     */
    private fun settleTrailingFailure(
        generation: String,
        failure: KeryxException,
        fetched: List<String>,
        unmerged: String = "${fetched.size} file(s) of this receive",
    ) {
        if (failure !is CloudDataIncompatibleException) {
            Log.warn(TAG, "Sync: receiving from left generation $generation failed; the next sync tries again: ${failure.message}")
            return
        }
        Log.warn(TAG, "Sync: left generation $generation holds unusable cloud data; leaving $unmerged unmerged: ${failure.message}")
        db.transaction {
            val record = trailingRecord().toMutableMap()
            val seen = record[generation]
            if (seen != null) {
                record[generation] = seen + fetched
                saveTrailingRecord(record)
            }
        }
    }

    /**
     * Records [fileName], a file of [generation] met as a newer transport schema, as awaiting an update with [file] —
     * the version it was met as and the revisions of the copies it was met through
     * ([TrailingReceiveRecord.Record.pending]) — only while [generation] is still recorded. A file met again takes the
     * version met now (the later meeting knows best) and keeps every revision recorded before beside the new ones — those
     * recorded while it was not yet pending ([TrailingReceiveRecord.Record.known]) move over with it, in the same
     * transaction: a copy learned of is dropped only once a lookup finds it absent and another copy is found
     * ([recordLookup]).
     */
    private fun addTrailingPending(generation: String, fileName: String, file: TrailingReceiveRecord.PendingFile) {
        db.transaction {
            val record = trailingRecordFull()
            if (generation !in record.seen) return@transaction
            val known = record.known[generation].orEmpty()
            val earlier = record.pending[generation]?.get(fileName)?.revs.orEmpty() + known[fileName].orEmpty()
            val merged = file.copy(revs = earlier + file.revs)
            val pending = record.pending + (generation to record.pending[generation].orEmpty() + (fileName to merged))
            saveTrailingRecord(record.copy(pending = pending, known = record.known + (generation to known - fileName)))
        }
    }

    /**
     * Adds [add] to, and removes [remove] from, the revisions recorded for files of [generation], by name: for a file
     * awaiting an update its [TrailingReceiveRecord.PendingFile.revs], for any other unseen one its
     * [TrailingReceiveRecord.Record.known] revisions. In one transaction that reads the record again, so it does nothing
     * once the generation is no longer recorded or for a name seen meanwhile (or after a disconnect), and writes only when
     * the revisions change. A removal that would leave a file no revision is not made (a file with none is never taken as
     * gone).
     */
    private fun recordRevs(generation: String, add: Map<String, Set<String>>, remove: Map<String, Set<String>> = emptyMap()) {
        if (add.values.all { it.isEmpty() } && remove.values.all { it.isEmpty() }) return
        db.transaction {
            val record = trailingRecordFull()
            val seen = record.seen[generation] ?: return@transaction
            val pending = record.pending[generation].orEmpty().toMutableMap()
            val known = record.known[generation].orEmpty().toMutableMap()
            var changed = false
            for (name in add.keys + remove.keys) {
                if (name in seen) continue
                val plus = add[name].orEmpty()
                val minus = remove[name].orEmpty()
                val file = pending[name]
                val before = file?.revs ?: known[name].orEmpty()
                val revs = before - minus + plus
                if (revs.isEmpty() || revs == before) continue
                if (file != null) pending[name] = file.copy(revs = revs) else known[name] = revs
                changed = true
            }
            if (changed) {
                saveTrailingRecord(record.copy(pending = record.pending + (generation to pending), known = record.known + (generation to known)))
            }
        }
    }

    /** Adds [revs] to the revisions recorded for [fileName], an unseen file of [generation] ([recordRevs]). */
    private fun addKnownRevs(generation: String, fileName: String, revs: Set<String>) {
        recordRevs(generation, add = mapOf(fileName to revs))
    }

    /**
     * What a lookup that found [fileName] of [generation] ([CopyLookup.Present]) teaches about its copies: the copy
     * found by name is recorded, and the recorded revisions found absent before it are dropped — another copy is there,
     * so they are no longer what tells whether the file is ([recordRevs]).
     */
    private fun recordLookup(generation: String, fileName: String, lookup: CopyLookup.Present) {
        recordRevs(generation, add = mapOf(fileName to setOfNotNull(lookup.foundRev)), remove = mapOf(fileName to lookup.absentRevs))
    }

    /**
     * Ends the trailing receive from [generation] once its files may be deleted ([TrailingFiles.mayGo]), every file of it
     * awaiting an update ([TrailingReceiveRecord.Record.pending]) — met as a newer transport schema, and not listed now,
     * or it would have been fetched again — is gone ([pendingFileGone]: every recorded revision absent and nothing found
     * by name), and so is every other unseen file an earlier listing showed ([TrailingReceiveRecord.Record.known] — not
     * listed now either, since every listed file was seen or made pending before this runs), by the same rule
     * ([lookUpCopies] over its recorded revisions). A known file found gone is recorded as seen, unmerged, as a listed
     * file gone meanwhile is. A file not found gone — still found, a lookup that failed, or (pending) no revision
     * recorded — keeps the record, and with it the generation's files; the next sync looks again, and a listing that shows
     * the file again has it received. A lookup that finds it records what it learned of its copies ([recordLookup]).
     *
     * While the files may not go, the record stays anyway, so no lookup is made — except for a generation this device
     * would place a receipt for ([markReceivedGenerations]): one awaiting this device's own receipt
     * ([StaleGenerationCollector.awaitingReceipt]: one it left after receiving from it, or moved from), or any other the
     * listing shows markable and not covered ([TrailingFiles.markable], [TrailingFiles.covered]) — an orphaned generation
     * taken up, say. Its files may go only once a receipt is placed, and that waits for every file awaiting an update or
     * unseen to be settled, so the same lookups are made then, a file found gone is recorded as seen (unmerged), and the
     * record is kept: otherwise each would wait for the other, and the generation would stay for good.
     */
    private suspend fun endTrailingIfDone(cloud: CloudStorage, generation: String, files: TrailingFiles) {
        // The same condition [markReceivedGenerations] places a receipt on (markable implies a listed file).
        val receiptPending = generation in stale.awaitingReceipt() || (files.markable && !files.covered)
        if (!files.mayGo && !receiptPending) return
        for ((fileName, file) in trailingRecordFull().pending[generation].orEmpty().entries.sortedBy { it.key }) {
            val lookup = pendingFileGone(cloud, generation, fileName, file)
            if (lookup != CopyLookup.Gone) {
                if (lookup is CopyLookup.Present) recordLookup(generation, fileName, lookup)
                Log.info(TAG, "Sync: left generation $generation may still hold $fileName, awaiting an update; receiving from it goes on")
                return
            }
            if (!files.mayGo) {
                // Settled for the receipt; the record itself stays until the files may go.
                Log.info(TAG, "Sync: $fileName of left generation $generation, awaiting an update, no longer exists")
                db.transaction { saveTrailingRecord(trailingRecordWith(generation, listOf(fileName))) }
            }
        }
        for ((fileName, revs) in trailingRecordFull().known[generation].orEmpty().entries.sortedBy { it.key }) {
            val lookup = lookUpCopies(cloud, fileName, revs, "of left generation $generation")
            if (lookup != CopyLookup.Gone) {
                if (lookup is CopyLookup.Present) recordLookup(generation, fileName, lookup)
                Log.info(TAG, "Sync: left generation $generation may still hold $fileName, listed before and not seen; receiving from it goes on")
                return
            }
            Log.info(TAG, "Sync: $fileName of left generation $generation, listed before, no longer exists")
            db.transaction { saveTrailingRecord(trailingRecordWith(generation, listOf(fileName))) }
        }
        if (!files.mayGo) return
        db.transaction {
            val record = trailingRecord().toMutableMap()
            if (record.remove(generation) != null) saveTrailingRecord(record)
        }
        Log.info(TAG, "Sync: left generation $generation's files may go now; receiving from it ends")
    }

    /** What [lookUpCopies] found of a file. */
    private sealed interface CopyLookup {
        /** Every revision asked absent, and nothing found by name. */
        data object Gone : CopyLookup

        /**
         * Found: through a revision asked ([foundRev] `null`), or by name ([foundRev], the revision of the copy the
         * name finds); [absentRevs] are the revisions whose lookup found nothing before it.
         */
        class Present(val foundRev: String?, val absentRevs: Set<String>) : CopyLookup

        /** Not known to be gone: a lookup failed (logged), or — for [pendingFileGone] — no revision is recorded. */
        data object Unknown : CopyLookup
    }

    /**
     * Fetches the bodies visible articles — with [hiddenToo], all articles — name and this device does not hold
     * ([BodyFetcher]), after the send: the rows are all merged, so a body that cannot be had now leaves its article wanting it, and the next sync tries again. Only a
     * failure to index what was stored fails the sync, as after a merge.
     */
    private suspend fun fetchBodies(
        cloud: CloudStorage,
        listing: Listing,
        downloads: Downloads,
        hiddenToo: Boolean,
        bulkTransferAllowed: suspend () -> Boolean,
    ): Result<Unit> {
        val search = PlaceSearch()
        // Of several copies of the name only one was seen to be damaged.
        suspend fun mark(file: BodyFileName) {
            if (listing.bodyCopies[file]?.size == 1 && file !in listing.unusableBodies) markUnusable(cloud, file)
        }
        // Where that failed before.
        listing.damagedBodies.toList().forEach { mark(it) }
        val stored = bodyFetcher.fetchWanted(
            cloud,
            listing.bodyFiles,
            mayTransfer = { bulkTransferAllowed().also { if (it) setPhase(SyncPhase.FETCHING_BODIES) } },
            reread = { rereadBodyLocations(cloud, listing, downloads, search, bulkTransferAllowed) },
            hiddenToo = hiddenToo,
            onCorrupt = { file ->
                // Before this sync's garbage collection, which must not take the file for a good copy of its texts.
                if (listing.damagedBodies.add(file)) mark(file)
            },
        )
        return if (stored) finishIndexing() else Result.Ok(Unit)
    }

    /**
     * Tells every device that the contents of the body file [file] are not what its name says, which no listing shows: from then
     * on nothing new names it ([reusable]), and a device holding its texts, or finding them in a delta, puts them into another
     * file at its next fold ([lostBodyFiles]). Best effort: this device goes by its own record ([BodyFetcher.damagedFiles]) and tries
     * again in its next sync.
     */
    private suspend fun markUnusable(cloud: CloudStorage, file: BodyFileName) {
        val path = FileIO.join(tempDir, "ks-unusable-marker.json")
        try {
            FileIO.writeText(path, "{}")
            val created = cloud.create(cloudPathOf(file.unusableMarker), path)
            if (created is Result.Err && created.exception !is SyncConflictException) {
                Log.warn(TAG, "Sync: marking body file $file as unusable failed: ${created.exception.message}")
            } else {
                Log.warn(TAG, "Sync: body file $file is damaged; marked as unusable")
            }
        } catch (e: IOException) {
            Log.warn(TAG, "Sync: writing the marker of body file $file failed: ${e.message}")
        } finally {
            deleteBestEffort(path)
        }
    }

    /** The marked body files among [entries], each with its marker's entries ([markUnusable]). */
    private fun unusableBodiesIn(entries: List<CloudFileEntry>): Map<BodyFileName, List<CloudFileEntry>> =
        entries.mapNotNull { entry -> BodyFileName.parseUnusableMarker(entry.name)?.let { it to entry } }.groupBy({ it.first }, { it.second })

    /** [BodyFetcher.storedBodies]. */
    val storedBodies: StateFlow<Int> get() = bodyFetcher.storedBodies

    /** Fetches the body [hash] of an article the user opened ([BodyFetcher.fetchOne]); may run beside a sync. */
    suspend fun fetchOpenedBody(cloud: CloudStorage, hash: String, onStore: (Set<String>) -> Unit, onStored: (Set<String>) -> Unit): BodyProblem? =
        bodyFetcher.fetchOne(cloud, hash, onStore, onStored)

    /**
     * Makes what [fetchOpenedBody] stored searchable. [SYNC_STATE_INDEX_PENDING] stays, so the next sync does it if this
     * fails or is cut short.
     */
    suspend fun indexOpenedBody() = indexMissing()

    /** What one sync's search for the places of bodies ([rereadBodyLocations]) met, over all its calls. */
    private class PlaceSearch(private val unobtainable: Set<String> = emptySet()) {
        /** The bases and segments that could not be read, not asked for again in this sync. */
        val passedOver = mutableSetOf<TransportFileName>()

        /** How many of them for a reason that may be the storage's, or this device's, rather than the file's. */
        var refused = 0
            private set

        /** Those of them whose download failed for such a reason, for [FailedDownloads]. */
        val failed = mutableSetOf<TransportFileName>()

        /** The failure of the last of the [refused]. */
        var failure: KeryxException? = null
            private set
        val refusalsLeft get() = KS_BODY_FETCH_MAX_REFUSED - refused
        val ended get() = refusalsLeft <= 0

        /** The body files the bases read name. */
        val named = mutableSetOf<String>()

        /**
         * [name] could not be read because of [why]: its download failed, or, when not [downloading], this device could not record
         * what it says. One known not to be had for a long time ([FailedDownloads]) neither ends the search nor keeps anyone
         * waiting; a failure of this device always does, since the file is there to be had.
         */
        fun refuse(name: TransportFileName, why: KeryxException, downloading: Boolean) {
            if (downloading && FailedDownloads.counts(why)) {
                failed += name
                if (name.fileName in unobtainable) return
            }
            refused++
            failure = why
        }
    }

    /**
     * Reads the places of bodies ([TransportSchema.BODY_LOCATIONS]) again from the newest listed base with a file this has not
     * been done for, itself or one of its segments, and returns whether it read any: a device that merged every change
     * through deltas never reads the base that says where a body was moved to. Nothing else of the files is merged or recorded.
     *
     * Each file stands for itself: what one says is recorded though another cannot be had, which is left for a later sync and
     * never keeps the rest from being read. [search] counts those; too many end it for this sync. After the first each base is
     * taken at random, and no base may use up what is left before another could be, so that the same files refused at every
     * sync do not stop each at the same place.
     */
    private suspend fun rereadBodyLocations(
        cloud: CloudStorage,
        listing: Listing,
        downloads: Downloads,
        search: PlaceSearch,
        bulkTransferAllowed: suspend () -> Boolean,
    ): Boolean {
        // Without a body file there is nothing a place could name.
        if (listing.bodyFiles.isEmpty()) return false
        while (!search.ended && bulkTransferAllowed()) {
            val read = placesRead(listing)
            val bases = listing.bases.keys.filter { it.fileName !in read && it !in search.passedOver }
            val base = when {
                bases.isEmpty() -> return false
                search.refused > 0 -> bases.random()
                else -> bases.maxWith(compareBy({ it.createdAt }, { it.fileName }))
            }
            if (readPlacesOfBase(cloud, base, read, listing, downloads, search, bulkTransferAllowed)) return true
        }
        return false
    }

    /** The names in [SYNC_STATE_KS_BODY_PLACES_READ]. A listing can lag, so one not showing a file does not make it unread: a number of those are kept. */
    private fun placesRead(listing: Listing): List<String> {
        val listed = (listing.bases.keys + listing.segments.keys).mapTo(mutableSetOf()) { it.fileName }
        val (present, omitted) = state(SYNC_STATE_KS_BODY_PLACES_READ).orEmpty().split(',').filter { it.isNotEmpty() }.partition { it in listed }
        return omitted.takeLast(KS_BODY_PLACES_READ_UNLISTED_MAX) + present
    }

    /**
     * Records the places in [base] itself and in its segments not [read] yet, and its name as read once all of them are;
     * returns whether [base] could be read, which may have told new places. It ends at a refusal, so that another base can have
     * its turn ([rereadBodyLocations]); with no segment left to ask for in this sync, [base] is passed over from then on.
     */
    private suspend fun readPlacesOfBase(
        cloud: CloudStorage,
        base: TransportFileName,
        read: List<String>,
        listing: Listing,
        downloads: Downloads,
        search: PlaceSearch,
        bulkTransferAllowed: suspend () -> Boolean,
    ): Boolean {
        val neededElsewhere = downloads.pathFor(base) != null
        if (readPlaces(cloud, listOf(base), listing, downloads, search).isEmpty()) return false
        val recorded = read.toMutableList()
        fun record(names: Collection<TransportFileName>) {
            recorded += names.map { it.fileName }
            setState(SYNC_STATE_KS_BODY_PLACES_READ, recorded.joinToString(","))
        }
        val segments = TransportFiles.segments(checkNotNull(downloads.pathFor(base))).filter { it.fileName !in read }
        if (!neededElsewhere) downloads.discard(base)
        // In any order from the start, since several are asked for at once.
        val left = segments.filter { it !in search.passedOver }.shuffled().toMutableList()
        var got = 0
        val refusedBefore = search.refused
        while (left.isNotEmpty() && search.refused == refusedBefore && !search.ended && bulkTransferAllowed()) {
            // Fewer at once than may still be refused, unless that is only one: it is for a base taken at random.
            val names = left.take(minOf(KS_DOWNLOAD_CONCURRENCY, maxOf(1, search.refusalsLeft - 1)))
            left.subList(0, names.size).clear()
            val done = readPlaces(cloud, names, listing, downloads, search)
            if (done.isNotEmpty()) record(done)
            got += done.size
            // Only their places were wanted.
            done.forEach(downloads::discard)
        }
        if (got == segments.size) record(listOf(base)) else if (left.isEmpty()) search.passedOver += base
        return true
    }

    /**
     * Before this device leaves its generation for another: finds out where the bodies it does not hold are now, if not all of
     * their places are listed, and sure to stay so for now ([rereadBodyLocations]). What it sends into the other generation
     * names the places it knows, and a body whose file nothing there names is deleted with the generation left. A file that is
     * listed can be about to go: another device deletes one no base has named for a while ([collectBodyFiles]), and may have
     * looked at the pointer already. One a listed base names, or a new one ([isReusable]), stays for longer than leaving
     * takes; a body found in neither is fetched ([BodyFetcher.fetchLeaving]), so that this device sends it itself. While no pointer
     * is known to name this device's generation, as after a reset that stopped halfway, the others move bodies in the one it left
     * for it: that is looked through as well ([SYNC_STATE_KS_BODY_PLACES_IN]). So this device
     * stays where it is while the network forbids reading them ([BulkSendStopped]) or reading them fails; only a file that is
     * unusable, not there, or by now counts as impossible to have ([FailedDownloads]) is passed over, since waiting for it could
     * take forever.
     */
    private suspend fun refreshBodyLocations(cloud: CloudStorage, bulkTransferAllowed: suspend () -> Boolean): Result<Unit> {
        val own = ownGeneration() ?: return Result.Ok(Unit)
        if (!bodyFetcher.lacksPlace(emptySet())) return Result.Ok(Unit)
        val elsewhere = if (knownPointerRev() == null) generationsLeftUnnamed() - own else emptyList()
        val listings = (listOf(own) + elsewhere).map { generation -> list(cloud, generation).valueOrElse { return it } }
        val bodyFiles = listings.map { it.bodyFiles }.reduce { files, more -> files + more }
        val unusable = listings.flatMapTo(mutableSetOf()) { it.unusableBodies.keys + it.damagedBodies }
        val downloads = Downloads(tempDir, "ks-places")
        val serverNow = listings.first().serverNow
        val unobtainable = unobtainable(failedDownloads(), serverNow)
        val search = PlaceSearch(unobtainable)
        val bases = loadBases()
        val named = listings.first().bases.keys.mapNotNull { bases[it.fileName] }.flatMapTo(mutableSetOf()) { it.bodyFiles.keys }
        fun staying() = bodyFiles.filter { (file, entry) ->
            file !in unusable && (isReusable(entry) || file.fileName in named || file.fileName in search.named)
        }.keys
        var forbidden = false
        val mayTransfer = suspend { bulkTransferAllowed().also { if (!it) forbidden = true } }
        try {
            for (listing in listings) {
                while (bodyFetcher.lacksPlace(staying())) {
                    currentCoroutineContext().ensureActive()
                    if (rereadBodyLocations(cloud, listing, downloads, search, mayTransfer)) continue
                    if (forbidden) return Result.Err(BulkSendStopped(DeferralStage.RECEIVE))
                    search.failure?.let { return Result.Err(it) }
                    break
                }
            }
            // What is left may be in no other file, so it is had from there, and sent anew, before that one goes.
            val fetched = bodyFetcher.fetchLeaving(
                cloud, bodyFiles, staying(), unobtainable.mapNotNullTo(mutableSetOf(), BodyFileName::parse), mayTransfer,
            )
            noteFailedNames(fetched.refused.map { it.fileName }, serverNow)
            // Should this fail, the next sync does it: nothing here depends on it.
            if (fetched.stored) finishIndexing()
            if (forbidden) return Result.Err(BulkSendStopped(DeferralStage.RECEIVE))
            return fetched.failure?.let { Result.Err(it) } ?: Result.Ok(Unit)
        } finally {
            noteFailedDownloads(search.failed, serverNow)
            downloads.deleteAllBestEffort()
        }
    }

    /**
     * Downloads [names] and records the places they have; returns those it did for. Each of the others is passed over by
     * [search] from then on.
     */
    private suspend fun readPlaces(
        cloud: CloudStorage,
        names: List<TransportFileName>,
        listing: Listing,
        downloads: Downloads,
        search: PlaceSearch,
    ): List<TransportFileName> {
        fun passOver(name: TransportFileName, failure: KeryxException?, downloading: Boolean = true) {
            Log.warn(TAG, "Sync: where $name has its bodies could not be read; a later sync tries again: ${failure?.message ?: "it is not in the cloud"}")
            search.passedOver += name
            when (failure) {
                // Not there, or not usable, is this file's failure alone, and trying again would find the same.
                null, is CloudDataIncompatibleException, is SchemaVersionException, is CloudDownloadTooLargeException -> Unit
                else -> search.refuse(name, failure, downloading)
            }
        }
        val fetchedAll = fetchEach(cloud, names, listing, downloads).toList()
        // Had, whatever becomes of recording what they say.
        clearFailedDownloads(fetchedAll.filter { (_, fetched) -> fetched.valueOrNull != null }.map { (name, _) -> name.fileName })
        return fetchedAll.filter { (name, fetched) ->
            val coverage = fetched.valueOrElse {
                passOver(name, it.exception)
                return@filter false
            }
            if (coverage == null) {
                passOver(name, null)
                return@filter false
            }
            val recorded = mergeTransportFile(checkNotNull(downloads.pathFor(name)), listOf(MergeSql.recordBodyLocations))
            if (recorded is Result.Err) passOver(name, recorded.exception, downloading = false) else search.named += coverage.bodyFiles.keys
            recorded is Result.Ok
        }.map { it.first }
    }

    /**
     * Whether [fileName] is gone, over every copy of it this device knows of ([revs]): each revision, in sorted order, is
     * looked up (`metadataListed` — Google Drive's lookup by id, which a lagging listing does not affect) until one finds
     * its copy; only when every one is absent is the name asked (`metadata`), since another copy of the same name may
     * remain. Gone only when that finds nothing too; with no revision, the name alone decides. A lookup that fails is
     * [CopyLookup.Unknown] (logged, as [where] the file is), never a file gone: taking a file still there for one gone
     * could lose the changes it carries (`docs/external-spec.md` §5), while keeping one that is in fact gone only waits
     * for a later listing or lookup to settle it. The one rule every "gone" decision uses: a listed file whose download
     * failed ([downloadAndValidateUnchecked]), a file awaiting an update that a listing did not show ([pendingFileGone]),
     * and an unseen file of a left generation an earlier listing showed and this one does not ([endTrailingIfDone]).
     */
    private suspend fun lookUpCopies(cloud: CloudStorage, fileName: String, revs: Set<String>, where: String): CopyLookup {
        fun failed(lookup: Result.Err, how: String): CopyLookup {
            Log.warn(TAG, "Sync: looking up $fileName $where $how failed; taking it as still there: ${lookup.exception.message}")
            return CopyLookup.Unknown
        }
        val absent = mutableSetOf<String>()
        for (rev in revs.sorted()) {
            when (val lookup = cloud.metadataListed(CloudFileEntry(fileName, rev, size = 0))) {
                is Result.Ok -> if (lookup.value != null) return CopyLookup.Present(foundRev = null, absentRevs = absent) else absent += rev
                is Result.Err -> return failed(lookup, "by a revision")
            }
        }
        return when (val lookup = cloud.metadata(cloudPathOf(fileName))) {
            is Result.Ok -> lookup.value?.let { CopyLookup.Present(foundRev = it.rev, absentRevs = absent) } ?: CopyLookup.Gone
            is Result.Err -> failed(lookup, "by name")
        }
    }

    /**
     * Whether [fileName], a file of [generation] awaiting an update ([file]) that a listing did not show, is gone — by the
     * rule a listed file's failed download uses ([lookUpCopies]), over every revision recorded for it. No revision
     * recorded (by a build before revisions were recorded) is [CopyLookup.Unknown], since the name lookup alone can miss a
     * file a lagging listing omits.
     */
    private suspend fun pendingFileGone(
        cloud: CloudStorage,
        generation: String,
        fileName: String,
        file: TrailingReceiveRecord.PendingFile,
    ): CopyLookup {
        if (file.revs.isEmpty()) return CopyLookup.Unknown
        return lookUpCopies(cloud, fileName, file.revs, "of left generation $generation")
    }

    /**
     * The trailing receive's merge: one [DatabaseMerger.mergeTransport] transaction of [MergeSql.transportPassedOn], the
     * trailing-receive [record] with the merged names seen, and [MARK_INDEX_PENDING_SQL] — **with capture on**: no
     * `sync_merging` row, so every row the merge changes enters the outbox and goes out as this device's change to the
     * current generation (the files merged belong to a generation no other device receives from any more), and
     * [OutboxPruneSql] is left out, since it would drop exactly those entries. `sync_applied` and `sync_cursor` are the
     * current generation's, and are not touched. The post-commit steps are [mergeAndRefresh]'s.
     */
    private suspend fun mergeTrailing(accumulator: String, record: Map<String, Set<String>>): Result<Unit> {
        // Generation ids and transport file names hold no quote, but a recorded revision (a pending or known file's) is
        // the server's string and may (TrailingReceiveRecord.encode): the literal is escaped as SQLite quotes one. The
        // whole stored record is written, with only its seen names replaced, since the upsert replaces the whole value.
        val encoded = checkNotNull(TrailingReceiveRecord.encode(trailingRecordFull().copy(seen = record))) { "An empty trailing-receive record" }
        val literal = encoded.replace("'", "''")
        val statements = buildList {
            addAll(MergeSql.transportPassedOn)
            add(
                "INSERT INTO main.sync_state (key, value) VALUES ('$SYNC_STATE_KS_TRAILING_RECEIVE', '$literal') " +
                    "ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            )
            add(MARK_INDEX_PENDING_SQL)
        }
        return mergeAndRefresh {
            DatabaseMerger.mergeTransport(localDbPath = localDbPath, transportPath = accumulator, mergeStatements = statements)
        }
    }

    /**
     * The self-repair of a pointer that names a retired [generation] ("Stale Generations and Archives"): a
     * generation with a retirement marker, or one this device lost the pointer write for, was made current again —
     * by an earlier build re-creating a removed pointer, or Google Drive's duplicate pointer (this build never points
     * at an existing generation with no pointer in place, see [syncAttempt]) — or the pointer merely looked absent for
     * a moment (a name lookup that missed it, twice in one sync), so this device marked a sound generation as lost
     * before reading the pointer again. Its files may already be gone (a marker is what lets them go), so an ordinary
     * receive could wait for its base for ever; instead the generation is replaced as a reset replaces it
     * ([replaceGeneration]), and every device, an earlier build's included, rejoins the new one with a full send. A
     * marker is positive evidence, so a listing that lags only delays this to a later sync and never starts it
     * wrongly; the new generation carries no marker, so concurrent repairs settle on one winner and never alternate.
     *
     * Unlike a reset, it leaves [generation] as a device with no pointer leaves its own ([receiveBeforeLeaving]): it
     * first receives what [generation]'s files hold — without waiting for what is gone — so a change only a device
     * that has since stopped syncing sent there reaches the new generation's base, and the join records [generation]
     * for the trailing receive with what that receive settled ([receiveTrailing]). The network is asked before the repair
     * and again before its replacement ([bulkTransferAllowed]); a receive that stops before a base download the network
     * does not allow, or a network that no longer allows the replacement's full send once the receive is done, defers
     * the repair, the receive's merge staying (it is idempotent). A transient failure of the receive fails the sync, and the
     * next one starts again; unusable data does not stop the repair, nor does a file that by now counts as impossible to have
     * ([FailedDownloads]), since waiting for either could take forever: it is left to the trailing receive. A file of a newer transport schema
     * the receive meets fails the sync instead ([receiveBeforeLeaving]); one it did not reach — stopped earlier by
     * unusable data — is left to the trailing receive too, which leaves it unseen and has a later sync ask the user to
     * update the app, without offering a reset ([receiveTrailingFrom], [SyncOutcome.CompletedNeedingUpdate]). One the
     * receive did not meet but that was recorded as awaiting an update — [generation] rejoined, the join moving it to the
     * departure copies, and the join leaving it moving it back ([LeftFiles.pending]) — has the repair's own completed
     * sync ask for the update already ([pendingNeedingUpdate]), so that sync does not clear an update request a lagging
     * listing hides from it. No file is
     * scanned ahead of the replacement for it, which would download every listed file before every repair. The pointer
     * written names no
     * replaced generation (`"replaced":null`, [SyncPointer]), so every device in [generation] — or in a generation the
     * repair's revision-checked write may have overwritten unnoticed — receives from its own before leaving it too.
     * The repair does not mark [generation] as lost.
     *
     * On the rejoin path this device already joined [generation] in this attempt; the repair's own join
     * overwrites that, and its full send carries everything this device holds, so nothing is lost.
     *
     * [generation] gets no retirement marker from here, which would let every device delete its files 30 days later whatever
     * became of what was sent from it: this device's receipt marker retires it once it has received every file of it
     * ([markReceivedGenerations]), counted only while the pointer names the generation the receipt names. That holds for a
     * move from transport format 3 ([moveFromEarlierFormat]), whose generation is a sound one, for one this device left
     * before and a pointer names again, and for one already marked retired: what this device received from it is only in
     * its database until a send carries it, and a file that cannot be downloaded is still to come. A marker placed there
     * earlier stays and still counts.
     *
     * With [resumable], for a reason no marker tells the next sync, [generation] is recorded with the join
     * ([SYNC_STATE_KS_REPLACING]): stopped before the pointer is written, this device joins it again, and replaces it at once if it
     * cannot receive it any more ([syncAttempt]).
     *
     * Returns the attempt's result, or `null` when another device replaced the pointer first (the next attempt
     * reads its generation and joins it as usual).
     */
    private suspend fun repairRetiredGeneration(
        cloud: CloudStorage,
        generation: String,
        bulkTransferAllowed: suspend () -> Boolean,
        why: String = "the pointer names a retired generation",
        resumable: Boolean = false,
    ): Result<SyncOutcome>? {
        Log.warn(TAG, "Sync: $why; replacing it")
        if (!bulkTransferAllowed()) return deferred("replacing a retired generation")
        // Every path to here leaves the revision of the pointer naming [generation] known (read, joined at, or created);
        // without it the write below would be an unconditional overwrite.
        val expectedRev = checkNotNull(knownPointerRev()) { "No pointer revision for the current generation" }
        val left = receiveBeforeLeaving(cloud, bulkTransferAllowed).valueOrElse { return it }
            ?: return deferred("downloading a base")
        // Asked again before the replacement's full send, as the `Pointer.Absent` path does: the network may have changed
        // during the receive. What the receive merged stays (merging is idempotent), and the repair resumes on a network
        // that allows it.
        if (!bulkTransferAllowed()) return deferred("replacing a retired generation")
        // The generation the pointer being replaced names as discarded keeps its marker before the write drops that
        // field ([keepDiscardBeforeReplacing]); a pointer that cannot be read, or a marker that cannot be placed, fails
        // the sync before anything is written, and the next one tries again. Every discard that pointer records goes
        // into the new one's `"discarded"`.
        val read = keepDiscardBeforeRepair(cloud, expectedRev).valueOrElse { return it }
        val replaced = replaceGeneration(
            cloud,
            expectedRev = expectedRev,
            retire = generation,
            named = SyncPointer.Replaced.Unknown,
            leaving = generation to left,
            discarded = read.carried,
            retireAfterReceive = true,
            liveGenerations = setOfNotNull(read.generation),
            bulkTransferAllowed = bulkTransferAllowed,
            replacing = generation.takeIf { resumable },
        ).valueOrElse {
            return receiveAfterFailedReplacement(cloud, it, expectedRev, bulkTransferAllowed)
        }
        return when (replaced) {
            Replaced.Won -> {
                endedByReplacing = true
                // Nothing was received from the generations left earlier: the next sync tells whether anything is missed.
                if (replacingEndsSync && !missedElsewhere && (trailingRecord().keys - generation).isEmpty()) onReceived()
                if (replacingEndsSync) setState(SYNC_STATE_LAST_SYNCED_AT, clock.nowMillis().toString())
                // A file of a newer transport schema [generation] holds that its receive did not meet but that the join
                // leaving it recorded as awaiting an update again (no listing is passed: none was made of the record's
                // generations in this sync, so every such file is asked after by its recorded revisions and name; the
                // current generation is the replacement, whose departure copies are empty).
                val needsUpdate = pendingNeedingUpdate(cloud, emptyMap(), emptySet())
                Result.Ok(needsUpdate?.let(SyncOutcome::CompletedNeedingUpdate) ?: SyncOutcome.Completed)
            }
            Replaced.Lost -> null
        }
    }

    /**
     * [keepDiscardBeforeReplacing] for a self-repair's write over the pointer at [expectedRev], downloaded through that
     * revision ([CloudStorage.downloadListed]), so a name lookup that misses the pointer (Google Drive's listing lag)
     * still reads it. A pointer read at another revision has changed since (the write then fails, but on Google Drive it can still land
     * over the one read), so its `"replaced"` is kept all the same. Any failure to read the pointer is returned: a pointer
     * a sync cannot read fails that sync anyway. Returns every discard the pointer records
     * ([Pointer.Present.discardsToCarry]), for the write to carry as its own `"discarded"`.
     */
    private suspend fun keepDiscardBeforeRepair(cloud: CloudStorage, expectedRev: String): Result<ReplacedPointer> {
        val pointer = downloadPointer(cloud, pointerEntry(expectedRev)).valueOrElse {
            Log.warn(TAG, "Sync: the pointer to be replaced cannot be read for the generation it names as discarded: ${it.exception.message}")
            return it
        }
        if (pointer.rev != expectedRev) Log.info(TAG, "Sync: the pointer changed before its replacement; keeping its discard all the same")
        keepDiscardBeforeReplacing(cloud, pointer).valueOrElse { return it }
        return Result.Ok(ReplacedPointer(pointer.generation, pointer.discardsToCarry, read = pointer.generation))
    }

    /**
     * Moving from an earlier build's generation (the pointer's `format` is [SYNC_POINTER_FORMAT_EARLIER], "Moving from
     * transport format 3" in `docs/sync-architecture.md`). Its bases carry no chained vector, so this build never sends,
     * folds or deletes anything in it: it receives what the generation holds and replaces it by a new one of the current
     * format, the way a retired generation is repaired ([repairRetiredGeneration]) — its full state uploaded as the new
     * generation's base, then the pointer written over the one read with a revision check, with `"replaced":null`, so
     * every other device in [pointer]'s generation receives from it before leaving it, and goes on receiving from it
     * afterwards ([receiveTrailing]): what an earlier build sent there just before the move still reaches the new one.
     * Losing the write (another device moved first) marks the generation just made as lost, and the next attempt joins
     * the winner's.
     *
     * A device not in [pointer]'s generation joins it first — leaving its own as for any pointer naming another
     * generation ([Pointer.Present.leavesAfterReceiving]) — so the receive takes in every file of it.
     *
     * As in a self-repair, a transient failure of that receive fails the sync, and the next sync starts the move again
     * from the pointer; unusable data does not (it is left to the trailing receive, as for every receive before leaving).
     * The old generation is not marked once the write wins: its retirement is recorded to wait
     * ([StaleGenerationCollector.recordRetirePending]'s `afterReceive`) for this device's receipt marker, placed once its
     * trailing receive has every file of it and a send has gone out ([markReceivedGenerations]). The receipt counts only
     * while the pointer names the generation it names, so a reset discarding that generation, with what was sent into it,
     * never lets the old one's files go.
     *
     * An earlier build reads the new pointer's format as newer than it understands and stops before doing anything;
     * once updated, it leaves the old generation after receiving from it, and its full send carries what only it held.
     * An earlier build's reset writes a format-3 pointer again, which the next sync here moves from once more.
     */
    private suspend fun moveFromEarlierFormat(
        cloud: CloudStorage,
        pointer: Pointer.Present,
        handoff: LegacyCloudFile.Handoff,
        bulkTransferAllowed: suspend () -> Boolean,
    ): Result<SyncOutcome>? {
        if (!bulkTransferAllowed()) return deferred("moving from an earlier transport format")
        val own = ownGeneration()
        if (own != pointer.generation) {
            var leaving: Pair<String, LeftFiles>? = null
            if (own != null && pointer.leavesAfterReceiving(own)) {
                val left = receiveBeforeLeaving(cloud, bulkTransferAllowed).valueOrElse { return it }
                    ?: return deferred("downloading a base")
                leaving = own to left
                stale.recordLostGenerationAfterSend(own)
                testHook?.invoke(SyncHookPoint.BEFORE_LEAVING_JOIN, own)
            } else {
                retireOwnGenerationIfNeverPointedAt(cloud)
            }
            refreshBodyLocations(cloud, bulkTransferAllowed).valueOrElse { return it }
            join(pointer.generation, pointer.rev, leaving = leaving, pointerFormat = pointer.format)
        }
        // This sync ends with the move, before the legacy watch every other sync makes, and may count as having received
        // everything. Best effort: the move does not need it, and the next sync makes it again — and removes the files, which
        // nothing does here.
        val settled = legacy.takeIn(cloud, handoff, bulkTransferAllowed)
        if (settled is Result.Err) Log.warn(TAG, "Sync: the pre-delta files are left to a later sync: ${settled.exception.message}")
        if (settled.valueOrNull != LegacyCloudFile.Settled.DONE) missedElsewhere = true
        // A transient failure of the receive fails the sync, and the marker waits for every file to be received: the
        // generation is sound, and its marker would start the 30 days after which any device deletes its files.
        return repairRetiredGeneration(
            cloud,
            pointer.generation,
            bulkTransferAllowed,
            why = "the pointer names generation ${pointer.generation} of an earlier transport format",
        )
    }

    /**
     * Whether this device has sent into [generation], its own: `ks_attempt` names a file of it (a send under way,
     * perhaps uploaded), or [lastSeq] is at least 1 (the first delta or base is seq 1, so a device below it has sent
     * nothing and its generation was never anyone's but its own to name). A generation not sent into holds no files of
     * this device's, so [retireOwnGenerationIfNeverPointedAt] leaves it unmarked.
     */
    private fun sentInto(generation: String): Boolean =
        SendAttempt.decode(state(SYNC_STATE_KS_ATTEMPT))?.name?.generation == generation || lastSeq() >= 1

    /**
     * Before this device leaves its own generation for the one the pointer names (a reset's pointer that replaced it):
     * marks it as lost
     * ([StaleGenerationCollector.markLostGeneration]) when no pointer ever named it and it holds files this device
     * sent ([sentInto]) — a first device stopped after its base and before creating the pointer, or whose creation
     * then lost, and a reset whose pointer write failed without a conflict. "Never named" is no pointer revision being
     * known ([knownPointer]; `ks_pointer_rev` in earlier builds): every way this device's generation becomes the
     * pointer's — creating the pointer, reading it, a reset's or self-repair's successful write — records the revision, and joining a new generation clears it (true of every
     * build since delta sync, v0.30.0). A generation once named keeps its revision and is never marked here: a reset
     * that replaced it places its own marker — and the pointer that replaced it names it in `"replaced"`, since a
     * pointer that does not has [syncAttempt] leave the generation after receiving from it instead. A pointer write
     * that landed with its response lost leaves the revision unknown; should another device's reset then replace that
     * generation, this marks a generation that is retired anyway: an extra marker, which can postpone its deletion,
     * when that reset marked it too, or its only one, which lets it go after the grace period like any retired
     * generation's, when that reset could not. A generation already recorded as lost is not marked twice.
     */
    private suspend fun retireOwnGenerationIfNeverPointedAt(cloud: CloudStorage) {
        val own = ownGeneration() ?: return
        if (knownPointerRev() != null || !sentInto(own) || stale.isRecordedLost(own)) return
        Log.info(TAG, "Sync: generation $own was never pointed at; marking it retired before leaving it")
        stale.markLostGeneration(cloud, own)
    }

    /**
     * Deletes a duplicate pointer the listing showed (Google Drive: two pointer files of one name, see
     * [CloudStorage.deleteDuplicates]), keeping the one every device's lookup by name reads. While a listing shows two
     * pointers of different revisions no stale file is deleted ([StaleCloudFiles.deletable]) and no trailing receive
     * ends ([StaleCloudFiles.generationMayGo]); the duplicate was left by a creation that lost the race, so it would
     * otherwise hold those up for good. Best effort and only in a sync that got this far: a failure is logged and
     * leaves the duplicate to the next sync, and nothing else rests on it.
     */
    private suspend fun deleteDuplicatePointers(cloud: CloudStorage) {
        Log.warn(TAG, "Sync: the listing shows more than one pointer; deleting the duplicates")
        cloud.deleteDuplicates(SYNC_POINTER_PATH).onErr {
            Log.warn(TAG, "Sync: deleting a duplicate pointer failed; the next sync tries again: ${it.messageText}")
        }
    }

    /** Ends a sync attempt before [what], a bulk transfer the network does not allow now. */
    private fun deferred(what: String, stage: DeferralStage = DeferralStage.RECEIVE): Result<SyncOutcome> {
        Log.info(TAG, "Sync: stopped before $what; it waits for a network that allows bulk transfers")
        return Result.Ok(SyncOutcome.DeferredForBulkTransfer(stage))
    }

    /**
     * `resetCloudData()`: a new generation whose base is this device's full state, then the pointer
     * replaced with a revision check. Losing that check to another device's reset aborts and syncs
     * into the generation it created instead. Once the pointer is in place, the generation it named
     * before is marked retired ([StaleGenerationCollector]) — recorded first, so a marker the reset did
     * not place is placed by a later sync — and an unusable pre-delta `keryx.db.gz` is archived and
     * replaced by the stub ([LegacyCloudFile.replaceOnReset]), so the legacy watch stops failing every
     * sync on it. A pointer replaced carries the generation it named in `"replaced"` — JSON `null` when that could not
     * be told ([replacedGeneration]) — so only the devices in that generation leave it without a receive ([SyncPointer]).
     * A pointer the reset creates where none was found carries `"replaced"` too: this device's generation when a pointer
     * is known to have named it ([knownPointer]), else `null` — never `"created"`, and never nothing, since the
     * devices of a generation this device never saw (one another device created while no pointer was in place) must
     * receive from theirs before leaving it.
     *
     * The pointer is looked up as a sync's step 1 looks it up ([locatePointer]): when the name lookup misses it
     * (Google Drive's listing lag), it is still found through the revision this device knows, and replaced in place
     * rather than a second pointer being created next to it. Should it not be found that way either, it is created;
     * this device's own generation, when a pointer is known to have named it, is then recorded to be retired but marked
     * only once a later sync reads the pointer naming the reset's generation ([StaleGenerationCollector.recoverRetirePending]):
     * on Google Drive a creation can appear to win next to a pointer still in place, which goes on naming the old
     * generation.
     *
     * The reset discards the cloud data of the generation it replaces — the one the pointer names — not that of a
     * generation of this device's own that the pointer does not name (it names another generation, or none is found
     * while no pointer is known to have named this device's): devices in that generation may hold changes no other
     * device has, and they do not see this reset replace it. So this device leaves it as a sync leaves its own for such
     * a pointer ([syncAttempt]): it first receives what the other devices sent into it ([receiveBeforeLeaving], every
     * transfer allowed; a failure fails the reset, unusable cloud data excepted), then records it as lost
     * ([StaleGenerationCollector.recordLostGenerationAfterSend]: marked once a send has carried what that receive merged
     * — the reset's own base, once its pointer write wins, or a later sync's send), and the join records it for the
     * trailing receive with what that receive settled ([receiveTrailing]), so the new generation's base carries it.
     *
     * Before anything is written, the generation the pointer being replaced names in `"replaced"` — an earlier reset's
     * discard — has its marker placed ([keepDiscardBeforeReplacing]), since this reset's pointer drops that record; a
     * pointer that cannot be read for it (a transient failure, a newer format) or a marker that cannot be placed fails
     * the reset, which the user tries again ([replacedGeneration]). Only a pointer that is unusable — what a reset
     * repairs — is replaced without it.
     *
     * A pointer found but unusable names a generation the reset cannot tell ([replacedGeneration] is `null`). The
     * pointer the reset writes then carries `"replaced":null`, so every other device receives from its own generation
     * before leaving it, and this device does too: it receives from its own generation first ([receiveBeforeLeaving],
     * as above), and the join records it for the trailing receive, so what a device that no longer syncs sent there
     * reaches the new base whether or not another device of that generation still syncs. That generation is then the
     * one retired — the reset leaves it whatever the pointer named — but only through [replaceGeneration]'s record,
     * marked once the write is known to have won, never recorded as lost before the write: marked before it, a write
     * that then failed would leave the pointer naming a marked generation, possibly this very one, which every
     * device's next sync would take for a retired generation to repair.
     */
    suspend fun reset(cloud: CloudStorage): Result<Unit> {
        failuresCounted.clear()
        setPhase(SyncPhase.CHECKING)
        recoverGenerationAnEarlierBuildLeft()
        bodyHashes.fillMissing()
        val known = knownPointerRev()
        val own = ownGeneration()
        val lookup = when (val located = locatePointer(cloud, known).valueOrElse { return it }) {
            // This device's pending creation lost to a pointer the name lookup missed: look it up by name once more.
            PointerLookup.Superseded -> cloud.metadata(SYNC_POINTER_PATH).valueOrElse { return it }
                ?.let { PointerLookup.Found(it.rev, listed = null) } ?: PointerLookup.Absent
            else -> located
        }
        // The generation the pointer about to be replaced names as discarded has its marker placed before anything else,
        // and the reset fails if it cannot be: this reset's pointer no longer names it, and would otherwise leave it
        // looking like an orphaned generation ([keepDiscardBeforeReplacing]).
        // Every discard the pointer being replaced records goes into the reset's own pointer (`"discarded"`), so a
        // later write's dropping of a `"replaced"` never leaves an earlier discard looking like an orphaned generation.
        var carried = emptyList<SyncPointer.Discard>()
        // The generation the pointer read names, even one that changed since it was found: a write that fails leaves the
        // live pointer naming it, so trimming the discards never retires it ([writePointer]).
        var readGeneration: String? = null
        val (expectedRev, replaced) = when (lookup) {
            is PointerLookup.Found -> {
                val read = replacedGeneration(cloud, lookup.rev, lookup.listed).valueOrElse { return it }
                carried = read.carried
                readGeneration = read.read
                lookup.rev to read.generation
            }
            is PointerLookup.Recreated -> {
                // This device's own creation, settled: its fields are the ones it recorded with the reservation (a
                // creation carries no `"discarded"`).
                if (own != null) {
                    val recreated = Pointer.Present(own, lookup.rev, lookup.created, lookup.replaced, lookup.format)
                    keepDiscardBeforeReplacing(cloud, recreated).valueOrElse { return it }
                    carried = recreated.discardsToCarry
                }
                lookup.rev to own
            }
            PointerLookup.Absent, PointerLookup.Superseded -> null to null
        }
        // This device's own generation is not the one the reset replaces when the pointer names another generation, or
        // when none is found and no pointer is known to have named it: no reset retires it, so it is left the way a sync
        // leaves it for such a pointer — received from (every transfer is allowed here), recorded as lost (retired by its
        // receipt after a send) — and the join records it for receiving afterwards. When the pointer names it, or once named it, the reset
        // discards it. When the pointer is unusable (or changed since it was found), the reset cannot tell whether it named this device's generation,
        // and its own pointer says as much (`"replaced":null`), so every other device receives from its own generation
        // before leaving it: this device does the same, received from and recorded for receiving afterwards, but not
        // marked here — [replaceGeneration] marks it once its write wins, since a write that fails leaves the pointer
        // naming what it named, which may be this very generation.
        val replacedUnknown = expectedRev != null && replaced == null
        val notReplaced = (replaced != null && replaced != own) || (expectedRev == null && known == null)
        var leaving: Pair<String, LeftFiles>? = null
        if (own != null && (notReplaced || replacedUnknown)) {
            if (replacedUnknown) {
                Log.warn(TAG, "Reset: the pointer is unusable or changed; leaving this device's generation $own after receiving from it")
            } else {
                Log.warn(TAG, "Reset: the pointer does not name this device's generation $own; leaving it after receiving from it")
            }
            val left = checkNotNull(receiveBeforeLeaving(cloud, bulkTransferAllowed = { true }).valueOrElse { return it }) {
                "A receive that may make every transfer deferred one"
            }
            // Marked once a send has carried what that receive merged — the base below, once its pointer write wins, or a
            // later sync's send — as when a sync leaves it.
            if (!replacedUnknown) stale.recordLostGenerationAfterSend(own)
            leaving = own to left
            testHook?.invoke(SyncHookPoint.BEFORE_LEAVING_JOIN, own)
        }
        val bodiesSince = resetSince()
        val written = if (expectedRev != null) {
            val named = replaced?.let(SyncPointer.Replaced::Generation) ?: SyncPointer.Replaced.Unknown
            // A pointer found but unusable (or changed): the generation it named is unknown, but this device's own is left by the
            // reset whatever it was, so that one is retired — marked only once the write wins, since a write that fails
            // leaves the pointer naming what it named, which may be this very generation.
            replaceGeneration(
                cloud, expectedRev = expectedRev, retire = replaced ?: own, named = named, leaving = leaving, discarded = carried,
                liveGenerations = setOfNotNull(readGeneration, replaced, own),
                finishOnWin = { legacy.replaceOnReset(cloud) }, bodiesSince = bodiesSince,
            )
        } else {
            // Marked once a later sync reads the pointer naming the new generation, not on this creation's success.
            val retire = own?.takeIf { known != null }
            // The creation names what the reset replaces — this device's generation, when a pointer is known to have
            // named it, else none — so a device in any other generation (one this device never saw) receives from it
            // before leaving it.
            val named = retire?.let(SyncPointer.Replaced::Generation) ?: SyncPointer.Replaced.Unknown
            replaceGeneration(
                cloud, expectedRev = null, retire = retire, named = named, leaving = leaving, confirmOnWin = false,
                finishOnWin = { legacy.replaceOnReset(cloud) }, bodiesSince = bodiesSince,
            )
        }
        val outcome = written.valueOrElse { return it }
        deleteState(SYNC_STATE_KS_RESET_SINCE)
        return when (outcome) {
            Replaced.Won -> {
                setState(SYNC_STATE_LAST_SYNCED_AT, clock.nowMillis().toString())
                Result.Ok(Unit)
            }
            Replaced.Lost -> {
                Log.warn(TAG, "Reset: another device reset the cloud data first; joining its generation")
                // Every transfer is allowed here, so the sync never stops before one.
                when (val synced = sync(cloud)) {
                    is Result.Ok -> Result.Ok(Unit)
                    is Result.Err -> synced
                }
            }
        }
    }

    /** When the reset under way was first tried ([SYNC_STATE_KS_RESET_SINCE]): now, unless a recent try did not succeed. */
    private fun resetSince(): Long {
        val now = clock.nowMillis()
        state(SYNC_STATE_KS_RESET_SINCE)?.toLongOrNull()?.takeIf { now - it in 0..KS_BODY_FILE_REUSE_MS }?.let { return it }
        setState(SYNC_STATE_KS_RESET_SINCE, now.toString())
        return now
    }

    /** How [replaceGeneration]'s revision-checked pointer write ended. */
    private enum class Replaced {
        /** The pointer now names the new generation. */
        Won,

        /** Another device wrote the pointer first; the new generation is never pointed at, and is marked retired. */
        Lost,
    }

    /**
     * Replaces the generation the pointer names by a new one — what a reset does, and what a sync does to a pointer
     * naming a retired generation ([repairRetiredGeneration]): join a new generation — recording [leaving], the
     * generation this device leaves after receiving from it with what that receive settled and the copies of what it
     * listed and did not settle, for the trailing receive in the join's transaction ([join]) — upload this device's full state as its base, then write the pointer
     * checked against [expectedRev] — the revision the caller read before the join, which clears the known revision —
     * creating it when [expectedRev] is `null`. The pointer carries [named] as its `"replaced"` ([SyncPointer]), a
     * creation's included (a reset that found no pointer), and [discarded] — every discard the pointer it replaces records
     * ([Pointer.Present.discardsToCarry]) — as its `"discarded"`; a creation carries none, having read no pointer.
     *
     * [retire], the generation to be marked retired when there is one, is recorded first (`ks_retire_pending`) and —
     * with [confirmOnWin] — marked once the write wins ([StaleGenerationCollector]), or with [retireAfterReceive] (a self-repair or a move)
     * retired by this device's receipt marker once it has also received every file of it ([markReceivedGenerations]);
     * without [confirmOnWin] the record stays
     * pending for the next sync's step 1, which confirms it only if the pointer it reads names the new generation. Losing
     * the write forgets that record and marks the new generation as lost ([StaleGenerationCollector.markLostGeneration]).
     * Any other failure is returned as is; a recorded retirement is then settled by the next sync's step 1. A conflict is
     * taken as lost without looking the pointer up, even though a storage can answer one having written nothing: that is
     * safe, since the sync that follows reads the pointer again and, finding none, creates one as a first device does,
     * from this device's state.
     *
     * With [finishOnWin], what must follow a won write is done here, and from that write on nothing can be cancelled: a
     * disconnect stopping a reset in between ([SyncRepository.clearSyncFailureState]) would leave the other devices with
     * what only the rest of it removes, and nobody left to do it. Its failure is returned.
     */
    private suspend fun replaceGeneration(
        cloud: CloudStorage,
        expectedRev: String?,
        retire: String?,
        named: SyncPointer.Replaced,
        leaving: Pair<String, LeftFiles>? = null,
        confirmOnWin: Boolean = true,
        discarded: List<SyncPointer.Discard> = emptyList(),
        retireAfterReceive: Boolean = false,
        liveGenerations: Set<String> = emptySet(),
        finishOnWin: (suspend () -> Result<Unit>)? = null,
        bodiesSince: Long? = null,
        bulkTransferAllowed: suspend () -> Boolean = { true },
        replacing: String? = null,
    ): Result<Replaced> {
        require(expectedRev != null || discarded.isEmpty()) { "A creation carries no discards" }
        val generation = newId()
        val placesAt = clock.nowMillis()
        // A reset stops here as well, with nothing changed yet: it is the way out of data that is unusable, which this passes
        // over, not of a storage that cannot be read for now.
        refreshBodyLocations(cloud, bulkTransferAllowed).valueOrElse { return it }
        join(generation, pointerRev = null, leaving = leaving, replacing = replacing)
        sendFirstBase(cloud, generation, bulkTransferAllowed, placesAt, bodiesSince).valueOrElse { return it }
        setPhase(SyncPhase.UPLOADING)
        if (retire != null) stale.recordRetirePending(old = retire, new = generation, afterReceive = retireAfterReceive)
        testHook?.invoke(SyncHookPoint.BEFORE_POINTER_REPLACE, SYNC_POINTER_PATH)
        suspend fun replacePointer(): Result<Replaced> {
            val written = if (expectedRev == null) {
                writePointer(cloud, generation, expectedRev = null, createOnly = true, replaced = named)
            } else {
                writePointer(
                    cloud, generation, expectedRev = expectedRev, createOnly = false, replaced = named, discarded = discarded,
                    liveGenerations = liveGenerations + setOfNotNull(retire),
                )
            }
            return pointerReplaced(cloud, written, generation, retire?.takeIf { confirmOnWin })
        }
        if (finishOnWin == null) return replacePointer()
        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) {
            val replaced = replacePointer()
            if (replaced is Result.Ok && replaced.value == Replaced.Won) finishOnWin().valueOrElse { return@withContext it }
            replaced
        }
    }

    /** Settles [replaceGeneration]'s pointer write by its outcome [written]; [retire] is the generation it retires on winning. */
    private suspend fun pointerReplaced(cloud: CloudStorage, written: Result<String>, generation: String, retire: String?): Result<Replaced> {
        return when (written) {
            is Result.Ok -> {
                recordPointerRev(written.value, SYNC_POINTER_FORMAT)
                if (retire != null) stale.completeRetirePending(cloud, retire, generation)
                Result.Ok(Replaced.Won)
            }
            is Result.Err -> if (written.exception is SyncConflictException) {
                // The pointer was not replaced, so the generation it names is not retired by this write.
                stale.clearRetirePending()
                // The generation just created is never pointed at, as with a first device that lost the
                // pointer's creation: mark it, so its base goes after the grace period.
                stale.markLostGeneration(cloud, generation)
                Result.Ok(Replaced.Lost)
            } else {
                written
            }
        }
    }

    /**
     * Disconnect / switch: recording off, and everything tied to the connection gone — the `ks_*` keys,
     * the outbox, `sync_applied`, the cursors and every saved send file ([sweepPendingFiles] — including
     * one a commit left behind, which no record names any more). `ks_search_pending` stays (it belongs
     * to the local search index), and so do the feeds' raw folder assignments (`ks_feed_folder_raw`):
     * they are this device's data — the source of truth `feeds.folder_id` is resolved from — not a
     * record of the connection's files. The cache of downloaded files ([syncCacheDir]) is emptied too.
     */
    fun clearConnectionState() {
        db.transaction {
            db.sync_stateQueries.deleteConnectionKeys()
            db.sync_bookkeepingQueries.clearOutbox()
            db.sync_bookkeepingQueries.clearApplied()
            db.sync_bookkeepingQueries.clearCursors()
            db.sync_bookkeepingQueries.clearBodyLocations()
            db.sync_bookkeepingQueries.setCapture(enabled = 0, fullPending = 0)
        }
        sweepPendingFiles()
        // The downloads are the user's data: none of it stays once the connection is gone.
        pruneCache { false }
    }

    /** Whether there is anything to send: an outbox entry or a full send due, while recording. */
    fun hasPendingChanges(): Boolean {
        val capture = db.sync_bookkeepingQueries.captureState().executeAsOneOrNull() ?: return false
        if (capture.enabled != 1L) return false
        return capture.full_pending == 1L || db.sync_bookkeepingQueries.outboxNonEmpty().executeAsOne()
    }

    // ---- Step 1: the pointer ----

    /**
     * Step 1: the pointer, downloaded only when its revision is not the known one of the current format
     * ([knownPointer]).
     *
     * `metadata` finding no pointer is not taken at its word while this device knows the pointer's revision
     * ([knownPointer]): Google Drive answers it through an eventually consistent name lookup, which can miss a
     * pointer for a while after it was written, and a pointer that looks absent now makes this device replace its own
     * generation ([syncAttempt]). [CloudStorage.metadataListed] then asks the file that revision addresses (Drive: by
     * its id); only if that is gone too is the pointer absent. With no revision known, the same is asked through the
     * reservation of a pointer creation of this device's whose outcome is unknown (`ks_pointer_pending`,
     * [writePointer]), and the creation is settled if that finds nothing ([locatePointer]). Found that way, the pointer
     * is read through the same entry ([CloudStorage.downloadListed]), since a download by name would miss it the same
     * way. A pointer rewritten
     * between the two can be reported under the confirmed revision rather than the downloaded one; that revision is
     * then only out of date, so a revision-checked write against it conflicts and the next sync downloads it again.
     *
     * `null` when settling the creation lost it to another device's pointer: the attempt starts over and reads that one.
     */
    private suspend fun readPointer(cloud: CloudStorage): Result<Pointer?> {
        val known = knownPointer()
        val location = when (val lookup = locatePointer(cloud, known?.rev).valueOrElse { return it }) {
            PointerLookup.Absent -> return Result.Ok(Pointer.Absent)
            PointerLookup.Superseded -> return Result.Ok(null)
            is PointerLookup.Recreated -> {
                val own = checkNotNull(ownGeneration()) { "A pointer creation settled with no generation" }
                return Result.Ok(Pointer.Present(own, lookup.rev, lookup.created, lookup.replaced, lookup.format))
            }
            is PointerLookup.Found -> lookup
        }
        val own = ownGeneration()
        // A revision recorded without its format (by an earlier build) is read again: its pointer may name an
        // earlier-format generation, which this build has to move from.
        if (own != null && known != null && location.rev == known.rev && known.format == SYNC_POINTER_FORMAT) {
            return Result.Ok(Pointer.Present(own, location.rev, fieldsRead = false))
        }
        val downloaded = downloadPointer(cloud, location.listed).valueOrElse { return it }
        if (downloaded.generation == own) recordPointerRev(downloaded.rev, downloaded.format)
        return Result.Ok(downloaded)
    }

    /** What [locatePointer] found. */
    private sealed interface PointerLookup {
        /** The pointer at [rev], to be read through [listed] when only that found it (by name otherwise). */
        class Found(val rev: String, val listed: CloudFileEntry?) : PointerLookup

        /**
         * This device's pending creation was sent again and created the pointer at [rev], naming this device's
         * generation, with [created] and [replaced] as recorded with the reservation; its revision is recorded.
         */
        class Recreated(val rev: String, val created: Boolean, val replaced: SyncPointer.Replaced, val format: Long) : PointerLookup

        /** No pointer is in place. */
        data object Absent : PointerLookup

        /** This device's pending creation lost to another device's pointer of the same name, which the name lookup missed. */
        data object Superseded : PointerLookup
    }

    /**
     * The pointer for [readPointer]: found by name, or — when the name lookup finds nothing while this device knows a
     * revision of it ([known]) — through that revision ([CloudStorage.metadataListed]), to be read through the same
     * entry; absent when it is gone that way too, or by name with no revision or pending creation known.
     *
     * With no revision known, a creation whose outcome this device does not know (`ks_pointer_pending`, see
     * [writePointer]) is confirmed the same way through its reservation: its response lost, it may have created the
     * pointer the name lookup has yet to show, which another device may already have joined. Finding nothing there does
     * not prove it never will: the request may still be on its way to the server, and landing after this device left
     * the generation it names, it would make that generation current again. So the creation is settled by sending it
     * again under the same reservation ([resendPointerCreation]) — the server, which knows whether the reservation was
     * used, decides.
     */
    private suspend fun locatePointer(cloud: CloudStorage, known: String?): Result<PointerLookup> {
        val meta = cloud.metadata(SYNC_POINTER_PATH).valueOrElse {
            Log.error(TAG, "Sync: pointer metadata failed: ${it.exception.message}")
            return it
        }
        if (meta != null) return Result.Ok(PointerLookup.Found(meta.rev, listed = null))
        val pending = if (known == null) pendingCreation() ?: return Result.Ok(PointerLookup.Absent) else null
        val confirmed = confirmPointer(cloud, known ?: checkNotNull(pending).reserved).valueOrElse { return it }
        if (confirmed != null) return Result.Ok(confirmed)
        return if (pending != null) resendPointerCreation(cloud, pending) else Result.Ok(PointerLookup.Absent)
    }

    /** The pointer looked up through [rev], a revision or a reservation ([CloudStorage.metadataListed]); `null` if it is not there. */
    private suspend fun confirmPointer(cloud: CloudStorage, rev: String): Result<PointerLookup.Found?> {
        val confirmed = cloud.metadataListed(pointerEntry(rev)).valueOrElse {
            Log.error(TAG, "Sync: confirming the pointer's absence failed: ${it.exception.message}")
            return it
        } ?: return Result.Ok(null)
        Log.info(TAG, "Sync: the pointer is missing from the name lookup but still exists; reading it by its revision")
        return Result.Ok(PointerLookup.Found(confirmed.rev, listed = pointerEntry(confirmed.rev)))
    }

    /**
     * Settles [pending], a pointer creation of this device's that its reservation does not find ([locatePointer]), by
     * sending it again under the same reservation ([CloudStorage.createReserved]) with no name check, so it reaches the
     * server. The pointer names this device's generation — every join drops `ks_pointer_pending`, so a pending creation
     * is always one for the current generation — and carries `"created":true` and `"replaced"` as the creation did.
     *
     * - Created: the pointer is in place; its revision is recorded ([recordPointerRev]) and the device stays in its
     *   generation. The first request can no longer land: its reservation is used.
     * - The reservation is in use: a create under it reached the server after all. Looked up through it again, the
     *   pointer is read if it is there; if not, it was created and has since been removed, so it is really absent, and
     *   the record is dropped.
     * - Lost to another device's pointer of the same name ([SyncConflictException]): the reservation is used, so nothing
     *   can land under it any more, and this request's file is deleted best-effort (one left behind is a duplicate with
     *   the larger id, which the name lookup never picks while the winner's pointer is there); the record is dropped and
     *   the next attempt reads the winner's pointer.
     * - Any other failure keeps the record (the outcome is still unknown) and fails the sync.
     */
    private suspend fun resendPointerCreation(cloud: CloudStorage, pending: PendingCreation): Result<PointerLookup> {
        val own = checkNotNull(ownGeneration()) { "A pending pointer creation with no generation" }
        Log.warn(TAG, "Sync: a pending pointer creation is not found by its reservation; sending it again to settle it")
        val sent = withPointerFile(own, pending.created, pending.replaced, pending.format) { path ->
            cloud.createReserved(SYNC_POINTER_PATH, path, pending.reserved)
        }
        return when (sent) {
            is Result.Ok -> when (val outcome = sent.value) {
                is ReservedCreate.Created -> {
                    recordPointerRev(outcome.meta.rev, pending.format)
                    Result.Ok(PointerLookup.Recreated(outcome.meta.rev, pending.created, pending.replaced, pending.format))
                }
                ReservedCreate.ReservationUsed -> {
                    val landed = confirmPointer(cloud, pending.reserved).valueOrElse { return it }
                    if (landed == null) {
                        Log.warn(TAG, "Sync: the pending pointer creation landed and the pointer was removed since; it is absent")
                        deleteState(SYNC_STATE_KS_POINTER_PENDING)
                    }
                    Result.Ok(landed ?: PointerLookup.Absent)
                }
            }
            is Result.Err -> if (sent.exception is SyncConflictException) {
                Log.warn(TAG, "Sync: another device's pointer won over the pending creation; reading it next")
                deleteState(SYNC_STATE_KS_POINTER_PENDING)
                Result.Ok(PointerLookup.Superseded)
            } else {
                Log.error(TAG, "Sync: sending the pending pointer creation again failed: ${sent.exception.message}")
                sent
            }
        }
    }

    /**
     * The pointer as a listed entry at [rev], for [CloudStorage.metadataListed] and [CloudStorage.downloadListed]: they
     * address the file by its name and revision only, so the size, which no listing reported here, is given as 0.
     */
    private fun pointerEntry(rev: String) = CloudFileEntry(cloudFileName(SYNC_POINTER_PATH), rev, size = 0)

    /**
     * Downloads and parses the pointer: the generation it names, with the revision downloaded — by name, or through
     * [listed] when given ([CloudStorage.downloadListed]).
     */
    private suspend fun downloadPointer(cloud: CloudStorage, listed: CloudFileEntry? = null): Result<Pointer.Present> {
        val path = FileIO.join(tempDir, "ks-pointer.json")
        try {
            val downloaded = (if (listed != null) cloud.downloadListed(listed, path) else cloud.download(SYNC_POINTER_PATH, path))
                .valueOrElse { return it }
            val size = SystemFileSystem.metadataOrNull(Path(path))?.size ?: 0L
            if (size > SYNC_POINTER_MAX_BYTES) {
                return Result.Err(CloudDataIncompatibleException("Cloud sync pointer is unusable: too large"))
            }
            val parsed = SyncPointer.parse(FileIO.readText(path).orEmpty()).valueOrElse { return it }
            return Result.Ok(
                Pointer.Present(parsed.generation, downloaded.rev, parsed.created, parsed.replaced, parsed.format, discarded = parsed.discarded),
            )
        } finally {
            // Best effort ([deleteBestEffort]): the download's own outcome stands. A leftover is never read: the next
            // download to the path overwrites it before it is parsed.
            deleteBestEffort(path)
        }
    }

    /**
     * The generation the pointer at revision [rev] names, which a reset is about to replace — this device's own when
     * [rev] is the one it last read or wrote, otherwise read from the pointer itself — once the generation that pointer
     * names in `"replaced"` has its marker ([keepDiscardBeforeReplacing]). The pointer is downloaded through [listed] when
     * only the lookup by revision found it ([locatePointer]), by name otherwise.
     *
     * `Ok(null)` when the generation cannot be told: the pointer changed since [rev] (the reset's revision-checked write
     * then fails anyway; the `"replaced"` of the pointer read in its place is kept all the same, since on Google Drive the
     * write can still land over it), or it is unusable — it does not parse, or is too large
     * ([CloudDataIncompatibleException]), which is what a reset repairs, so the reset goes on without knowing what it
     * replaced: it retires only this device's own generation, after receiving from it ([reset]), whatever the old
     * pointer named only stays in the cloud, and the pointer the reset writes carries `"replaced":null`, so every device
     * receives from its own generation before leaving it ([SyncPointer]). Any other failure to read it — a transient one,
     * a pointer of a newer format — or to place the marker fails the reset, before anything is written: a reset that went
     * on would drop the only record of an earlier reset's discard.
     *
     * With it comes every discard the pointer read records ([Pointer.Present.discardsToCarry]) — also for a pointer that
     * changed since [rev], for the same reason —, which the reset's pointer carries as its `"discarded"`; none for an
     * unusable pointer, whose content cannot be read (see "Delta sync: a reset's discard can be undone when its pointer is
     * replaced unread" in `docs/known-issues.md`).
     */
    private suspend fun replacedGeneration(cloud: CloudStorage, rev: String, listed: CloudFileEntry?): Result<ReplacedPointer> {
        val ownNamed = ownGeneration()?.takeIf { rev == knownPointerRev() }
        val pointer = when (val downloaded = downloadPointer(cloud, listed)) {
            is Result.Ok -> downloaded.value
            is Result.Err -> return if (downloaded.exception is CloudDataIncompatibleException) {
                Log.warn(TAG, "Reset: the replaced pointer is unusable, so what it names stays unmarked: ${downloaded.exception.message}")
                Result.Ok(ReplacedPointer(ownNamed, carried = emptyList(), read = null))
            } else {
                Log.warn(TAG, "Reset: the pointer it replaces cannot be read; the reset fails: ${downloaded.exception.message}")
                downloaded
            }
        }
        keepDiscardBeforeReplacing(cloud, pointer).valueOrElse { return it }
        return Result.Ok(ReplacedPointer(ownNamed ?: pointer.takeIf { it.rev == rev }?.generation, pointer.discardsToCarry, read = pointer.generation))
    }

    /**
     * What [replacedGeneration] (or [keepDiscardBeforeRepair]) read of the pointer a write replaces: the [generation] it
     * names (`null`: cannot be told), the discards it records, which the new pointer [carried] over, and the generation
     * the pointer downloaded names ([read]; `null` when unusable), even one that changed since it was found.
     */
    private class ReplacedPointer(val generation: String?, val carried: List<SyncPointer.Discard>, val read: String?)

    /**
     * Creates the pointer for [generation] where none is in place (step 1's `Pointer.Absent`), carrying
     * `"created":true` ([SyncPointer]); a conflict means another device created one first. It is taken so without
     * looking the pointer up, even though a storage can answer a conflict having written nothing: that is safe, since the
     * next sync reads the pointer again and, finding none, creates one then.
     */
    private suspend fun createPointer(cloud: CloudStorage, generation: String): Result<Unit> {
        setPhase(SyncPhase.UPLOADING)
        testHook?.invoke(SyncHookPoint.BEFORE_POINTER_CREATE, SYNC_POINTER_PATH)
        val rev = writePointer(cloud, generation, expectedRev = null, createOnly = true, created = true).valueOrElse { return it }
        recordPointerRev(rev, SYNC_POINTER_FORMAT)
        testHook?.invoke(SyncHookPoint.AFTER_POINTER_CREATE, SYNC_POINTER_PATH)
        return Result.Ok(Unit)
    }

    /**
     * Writes the pointer for [generation]: created when [createOnly], else replaced checked against [expectedRev].
     * [created] marks a pointer created where none was in place ([createPointer]); a reset's or self-repair's
     * ([replaceGeneration]) never carries it, even when a reset's write creates the file (a self-repair always
     * replaces a pointer it read, so it never creates one). [replaced] is what a reset's or self-repair's write
     * ([replaceGeneration]) names as the generation it replaced ([SyncPointer]) — a reset's the one it read, or for a
     * creation this device's generation when a pointer is known to have named it, a self-repair's none (`null`), since it
     * receives from the generation it replaces and leaves it the way a device leaving its own does; a first device's
     * creation ([createPointer]) never carries it. A revision-checked write that creates the file anyway (a
     * pointer removed meanwhile, on a storage that does not refuse it) or overwrites another device's write unnoticed
     * (Google Drive) therefore still names at most the generation its writer replaced, and a device in any other
     * generation receives from its own before leaving it. [discarded] is the `"discarded"` a replacement carries over
     * from the pointer it replaces ([replaceGeneration]).
     *
     * A creation is made under a reservation ([CloudStorage.reserveCreate]) recorded first in `ks_pointer_pending`, so
     * that should it reach the cloud with its response lost, the next [readPointer] still finds the pointer by it when
     * the name lookup misses it ([locatePointer]) — rather than taking it as absent and leaving the generation it
     * names; and should the reservation not find it, the next [readPointer] settles it by sending it again under the
     * same reservation ([resendPointerCreation]), since the request may still land. The record stays until the outcome
     * is known: the caller recording the revision on success ([recordPointerRev]) clears it, and so does a conflict
     * (another device's pointer is in place, which the name lookup finds); any other failure keeps it, since the
     * creation may have landed. A failed reservation fails the write before anything is created: creating without one
     * would bring the hole back.
     *
     * [discarded] is trimmed first ([SyncPointer.trimDiscarded]); its retire pass never marks [generation] nor any of
     * [liveGenerations] — the generation the pointer being replaced names, or may name — since a write that then fails
     * leaves that pointer live.
     */
    private suspend fun writePointer(
        cloud: CloudStorage,
        generation: String,
        expectedRev: String?,
        createOnly: Boolean,
        created: Boolean = false,
        replaced: SyncPointer.Replaced = SyncPointer.Replaced.Absent,
        discarded: List<SyncPointer.Discard> = emptyList(),
        liveGenerations: Set<String> = emptySet(),
    ): Result<String> {
        // Past the threshold, the oldest discards whose marker is confirmed present go; should the pointer still pass the
        // cap, the oldest left are retired (their marker placed and confirmed) and go too. A failed lookup or placement
        // fails the write before anything is uploaded ([SyncPointer.trimDiscarded]).
        val encodedSize: (List<SyncPointer.Discard>) -> Int =
            { SyncPointer.encode(generation, created, replaced, discarded = it).encodeToByteArray().size }
        val kept = SyncPointer.trimDiscarded(
            discarded,
            limitBytes = SYNC_POINTER_DISCARDED_TRIM_BYTES,
            capBytes = SYNC_POINTER_MAX_BYTES,
            encodedSize = encodedSize,
            confirmed = { stale.markerPresent(cloud, StaleCloudFiles.markerName(it.generation, it.replacedBy)) },
            retire = { d ->
                Log.info(TAG, "Sync: the pointer would pass its size cap; marking generation ${d.generation}, discarded for ${d.replacedBy}, retired")
                try {
                    stale.markRetired(cloud, d.generation, replacedBy = d.replacedBy)
                } catch (e: IOException) {
                    Result.Err(CloudStorageException("Writing the marker of generation ${d.generation} locally failed: ${e.message}"))
                }
            },
            // Neither the generation the new pointer names nor one the pointer it replaces names (or may name): should the
            // write fail, the live pointer would name a marked generation, and every device would repair it unasked.
            retirable = { it.generation != generation && it.generation !in liveGenerations },
        ).valueOrElse {
            Log.warn(TAG, "Sync: trimming the pointer's discards failed; writing nothing: ${it.exception.message}")
            return it
        }
        if (kept.size < discarded.distinct().size) {
            Log.info(TAG, "Sync: the pointer drops ${discarded.distinct().size - kept.size} discards whose markers are present")
        }
        // The last guard: a pointer past the cap reads as unusable on every device ([downloadPointer]).
        val size = encodedSize(kept)
        if (size > SYNC_POINTER_MAX_BYTES) {
            Log.error(TAG, "Sync: the pointer would be $size bytes, past the cap; writing nothing")
            return Result.Err(CloudStorageException("The sync pointer would exceed $SYNC_POINTER_MAX_BYTES bytes"))
        }
        val written = withPointerFile(generation, created, replaced, discarded = kept) { path ->
            if (createOnly) createPointerFile(cloud, path, created, replaced) else cloud.upload(SYNC_POINTER_PATH, path, expectedRev)
        }
        return when (written) {
            is Result.Ok -> Result.Ok(written.value.rev)
            is Result.Err -> written
        }
    }

    /**
     * Runs [write] with a local file holding the pointer for [generation] ([SyncPointer.encode]) in [format], with
     * [discarded] as its `"discarded"`, deleted afterwards.
     */
    private inline fun <T> withPointerFile(
        generation: String,
        created: Boolean,
        replaced: SyncPointer.Replaced = SyncPointer.Replaced.Absent,
        format: Long = SYNC_POINTER_FORMAT,
        discarded: List<SyncPointer.Discard> = emptyList(),
        write: (path: String) -> T,
    ): T {
        val path = FileIO.join(tempDir, "ks-pointer-out.json")
        try {
            FileIO.writeText(path, SyncPointer.encode(generation, created, replaced, format, discarded))
            return write(path)
        } finally {
            // Best effort ([deleteBestEffort]): the write's own outcome stands. A leftover is never read: the next
            // write overwrites it before it is sent.
            deleteBestEffort(path)
        }
    }

    /**
     * [writePointer]'s creation of the pointer from the local file [source], under a reservation recorded in
     * `ks_pointer_pending` — with [created] and [replaced], so that settling it ([resendPointerCreation]) writes the same
     * pointer — when the storage makes one. A conflict clears the record; any other failure keeps it.
     */
    private suspend fun createPointerFile(
        cloud: CloudStorage,
        source: String,
        created: Boolean,
        replaced: SyncPointer.Replaced,
    ): Result<CloudFileMeta> {
        val reserved = cloud.reserveCreate(SYNC_POINTER_PATH).valueOrElse {
            Log.error(TAG, "Sync: reserving the pointer's creation failed: ${it.exception.message}")
            return it
        }
        if (reserved != null) {
            setState(SYNC_STATE_KS_POINTER_PENDING, PendingCreation(reserved, created, replaced, SYNC_POINTER_FORMAT).encode())
        }
        val result = cloud.create(SYNC_POINTER_PATH, source, reserved)
        if (result is Result.Err && result.exception is SyncConflictException) deleteState(SYNC_STATE_KS_POINTER_PENDING)
        return result
    }

    /**
     * A pointer creation whose outcome is unknown, as `ks_pointer_pending` holds it
     * (`<reserved>|<1 or 0>|<replaced>|<format>`): the reservation it was made under, whether the pointer carried
     * `"created":true`, what it carried as `"replaced"` — `-` for no such field, `null` for JSON `null`, else the
     * generation id — and its `format`. A record without the last field was made by an earlier build, whose pointers
     * are of [SYNC_POINTER_FORMAT_EARLIER]: settling it writes that format, so the generation it names is moved from
     * as an earlier build's.
     */
    private class PendingCreation(val reserved: String, val created: Boolean, val replaced: SyncPointer.Replaced, val format: Long) {
        fun encode(): String {
            val replacedToken = when (replaced) {
                SyncPointer.Replaced.Absent -> NO_REPLACED
                SyncPointer.Replaced.Unknown -> UNKNOWN_REPLACED
                is SyncPointer.Replaced.Generation -> replaced.generation
            }
            return "$reserved|${if (created) 1 else 0}|$replacedToken|$format"
        }

        companion object {
            private const val NO_REPLACED = "-"
            private const val UNKNOWN_REPLACED = "null"

            private val FORMAT_TOKEN = Regex("^[0-9]{1,3}$")

            fun decode(record: String): PendingCreation? {
                // The format field, which an earlier build's record lacks (its last field, `replaced`, is never digits).
                val formatAt = record.lastIndexOf('|')
                val formatToken = if (formatAt > 0) record.substring(formatAt + 1) else ""
                val (value, format) = if (FORMAT_TOKEN.matches(formatToken)) {
                    record.substring(0, formatAt) to formatToken.toLong()
                } else {
                    record to SYNC_POINTER_FORMAT_EARLIER
                }
                if (format != SYNC_POINTER_FORMAT && format != SYNC_POINTER_FORMAT_EARLIER) return null
                val replacedAt = value.lastIndexOf('|')
                if (replacedAt <= 0) return null
                val createdAt = value.lastIndexOf('|', replacedAt - 1)
                if (createdAt <= 0) return null
                val created = when (value.substring(createdAt + 1, replacedAt)) {
                    "1" -> true
                    "0" -> false
                    else -> return null
                }
                val replaced = when (val token = value.substring(replacedAt + 1)) {
                    NO_REPLACED -> SyncPointer.Replaced.Absent
                    UNKNOWN_REPLACED -> SyncPointer.Replaced.Unknown
                    else -> SyncPointer.Replaced.Generation(token.takeIf(TransportFileName::isSyncId) ?: return null)
                }
                return PendingCreation(value.substring(0, createdAt), created, replaced, format)
            }
        }
    }

    /**
     * The pending pointer creation (`ks_pointer_pending`), or `null` when none is recorded. A record that cannot be
     * read (never expected: only this build writes it) is dropped, leaving the pointer to its name lookup.
     */
    private fun pendingCreation(): PendingCreation? {
        val raw = state(SYNC_STATE_KS_POINTER_PENDING) ?: return null
        return PendingCreation.decode(raw) ?: run {
            Log.warn(TAG, "Sync: the pending pointer creation's record is unreadable; dropping it")
            deleteState(SYNC_STATE_KS_POINTER_PENDING)
            null
        }
    }

    /**
     * Records [rev] as the revision of the pointer naming this device's generation, of [format] ([writePointerRecord]),
     * and drops a pending creation's reservation (`ks_pointer_pending`) with it: the pointer's whereabouts are known now.
     */
    private fun recordPointerRev(rev: String, format: Long) {
        val generation = checkNotNull(ownGeneration()) { "A pointer revision recorded with no generation" }
        db.transaction {
            writePointerRecord(generation, rev, format)
            deleteState(SYNC_STATE_KS_POINTER_PENDING)
        }
    }

    /**
     * Records what is known of the pointer naming [generation], this device's (or the one it is joining, in the same
     * transaction): its [format] and revision [rev] ([SYNC_STATE_KS_POINTER]). The earlier builds' key
     * ([SYNC_STATE_KS_POINTER_REV_EARLIER]) mirrors [rev] only for a pointer of [SYNC_POINTER_FORMAT_EARLIER], which an
     * earlier build run on this device again reads as it always has; for any other it is removed, so such a build
     * downloads the pointer, meets its newer format and stops ([SchemaVersionException]) before sending anything. A
     * `null` [format] is an earlier build's record carried over (a rejoin): only its revision is kept, under that key.
     */
    private fun writePointerRecord(generation: String, rev: String?, format: Long?) {
        if (format == null) {
            deleteState(SYNC_STATE_KS_POINTER)
        } else {
            setState(SYNC_STATE_KS_POINTER, PointerRecord(format, generation, rev).encode())
        }
        if (rev != null && (format == null || format < SYNC_POINTER_FORMAT)) {
            setState(SYNC_STATE_KS_POINTER_REV_EARLIER, rev)
        } else {
            deleteState(SYNC_STATE_KS_POINTER_REV_EARLIER)
        }
    }

    /**
     * Takes up receiving from a generation of transport format 4 or later that an earlier build, run on this device
     * after this build, left without receiving from it ("Moving from transport format 3" in
     * `docs/sync-architecture.md`). Such a build cannot read that format's file names, and on Google Drive a name lookup
     * missing the pointer — this build leaves no pointer revision where it would look ([writePointerRecord]) — has it
     * leave the generation for one of its own, marking it with its form of marker, having received nothing. What
     * another device sent there and nobody has received since would then go with the generation's files.
     *
     * Only an earlier build's join leaves [SYNC_STATE_KS_POINTER] naming another generation than
     * [SYNC_STATE_KS_GENERATION] (every join of this build rewrites or removes it), and only this build writes it, so a
     * record naming such a generation of format [SYNC_POINTER_FORMAT] or later shows exactly that case. The generation
     * goes into the trailing-receive record ([SYNC_STATE_KS_TRAILING_RECEIVE]) with nothing seen — every file there is
     * received again, merging nothing a second time that is already held — and the record is removed in the same
     * transaction, so it is taken up once. While the generation is in the record, this device's own deletion leaves its
     * files alone, and no device's deletes a file of that format there until a build of this format or later marks it
     * ([StaleCloudFiles.generationMayGo]). The earlier build's [SYNC_STATE_KS_RETIRE_LOST] entry for the generation —
     * recorded before its marker, forgotten only by its next sync — is removed in the same transaction
     * ([StaleGenerationCollector.forgetLost]), so this build never places its own marker for the generation on that
     * entry's account ([StaleGenerationCollector.recoverRetireLost]) before it has received from it, and
     * [StaleGenerationCollector.isRecordedLost] never takes a sound generation the pointer names for a retired one; a
     * marker of its own form the earlier build already placed counts as it did. A generation of
     * [SYNC_POINTER_FORMAT_EARLIER] the earlier build could read, and received from as usual, is left as it is.
     */
    private fun recoverGenerationAnEarlierBuildLeft() {
        db.transaction {
            val record = PointerRecord.decode(state(SYNC_STATE_KS_POINTER)) ?: return@transaction
            val own = ownGeneration()
            if (record.generation == own || record.format < SYNC_POINTER_FORMAT) return@transaction
            Log.warn(TAG, "Sync: an earlier build left generation ${record.generation} without receiving from it; receiving from it again")
            val trailing = trailingRecordFull()
            val seen = trailing.seen.toMutableMap()
            if (record.generation !in seen) seen[record.generation] = emptySet()
            saveTrailingRecord(trailing.copy(seen = seen))
            deleteState(SYNC_STATE_KS_POINTER)
            stale.forgetLost(record.generation)
        }
    }

    /** This build's record of the pointer naming a generation ([SYNC_STATE_KS_POINTER]). */
    private class PointerRecord(val format: Long, val generation: String, val rev: String?) {
        fun encode(): String = "$format|$generation|${rev.orEmpty()}"

        companion object {
            fun decode(raw: String?): PointerRecord? {
                val parts = raw?.split('|', limit = 3)?.takeIf { it.size == 3 } ?: return null
                val format = parts[0].toLongOrNull() ?: return null
                if (!TransportFileName.isSyncId(parts[1])) return null
                return PointerRecord(format, parts[1], parts[2].takeIf { it.isNotEmpty() })
            }
        }
    }

    /** The revision of the pointer naming this device's generation, with its format (`null`: unknown). */
    private class KnownPointer(val rev: String, val format: Long?)

    /** [SYNC_STATE_KS_POINTER] when it is about this device's generation (an earlier build's join leaves it stale). */
    private fun ownPointerRecord(): PointerRecord? =
        PointerRecord.decode(state(SYNC_STATE_KS_POINTER))?.takeIf { it.generation == ownGeneration() }

    /**
     * The revision of the pointer naming this device's generation, or `null` when none is known: this build's record
     * ([SYNC_STATE_KS_POINTER]) while the earlier builds' key agrees with it — holding its revision for a format-3
     * pointer, nothing for any other — and otherwise what that key holds, which an earlier build wrote after this build
     * last did: its revision, its format unknown.
     */
    private fun knownPointer(): KnownPointer? {
        val earlier = state(SYNC_STATE_KS_POINTER_REV_EARLIER)
        val own = ownPointerRecord()
        val ownRev = own?.rev
        return when {
            ownRev != null && earlier == ownRev.takeIf { own.format < SYNC_POINTER_FORMAT } -> KnownPointer(ownRev, own.format)
            earlier != null -> KnownPointer(earlier, format = null)
            else -> null
        }
    }

    private fun knownPointerRev(): String? = knownPointer()?.rev

    /**
     * Whether this device's generation is of the current transport format: this build's record says so. A generation
     * no record of this build's names was joined by an earlier build, which joins only generations of
     * [SYNC_POINTER_FORMAT_EARLIER].
     */
    private fun inCurrentFormatGeneration(): Boolean = (ownPointerRecord()?.format ?: SYNC_POINTER_FORMAT_EARLIER) >= SYNC_POINTER_FORMAT

    /** Joins [generation] again — a rejoin after a clone was detected — keeping what is known of its pointer. */
    private fun rejoin(generation: String) {
        val known = knownPointer()
        join(generation, known?.rev, pointerFormat = if (known != null) known.format else ownPointerRecord()?.format)
    }

    // ---- Joining and identities ----

    /**
     * Joins [generation] ("Joining"): a new sync identity, and — in the same transaction — the cursors,
     * `sync_applied` (with its own names' listed times, [SYNC_STATE_KS_OWN_LISTED]), the outbox, the base cache and a
     * pending send cleared, recording on, and everything this device holds queued to be sent ([JoinQueueSql]), so every
     * write from then on is recorded and everything before it is in the outbox. The receive that follows drops from it what
     * the cloud has already ([OutboxPruneSql]); a new generation's first base ([sendFirstBase]) carries all of it. Every
     * saved send file goes afterwards ([sweepPendingFiles]), orphans included.
     *
     * [leaving] — the generation this device leaves after receiving from it, with the names that receive settled and the
     * revisions of every listing entry of each listed file it did not settle ([receiveBeforeLeaving], [LeftFiles]) — is
     * added to [SYNC_STATE_KS_TRAILING_RECEIVE] in the same transaction (the names as seen, the revisions as the copies
     * learned of, [TrailingReceiveRecord.Record.known]), so leaving it and going on receiving from it
     * ([receiveTrailing]) happen together or not at all. [generation] itself leaves that record: once joined, the
     * ordinary receive takes it over. The copies the receives before leaving reached ([SYNC_STATE_KS_DEPARTURE_COPIES])
     * are kept when [generation] is the one they name — a rejoin of this device's own generation after a clone was
     * detected — and cleared by any other join. The copies that record held for [generation]'s unseen files — the known
     * ones' and the revisions of those awaiting an update ([TrailingReceiveRecord.Record.known],
     * [TrailingReceiveRecord.Record.pending]) — move, in the same transaction, to the departure copies of [generation],
     * so a receive before leaving it — the self-repair of a retired generation the pointer names again, say — asks after
     * them before taking a file as gone ([leftFiles] hands them back to the record when it leaves). The version of every
     * file awaiting an update moves with them ([TrailingReceiveRecord.DepartureCopies.pending]), one recorded without a
     * revision included, so the join that leaves [generation] again records it as awaiting an update once more
     * ([LeftFiles.pending]) rather than as a known copy, or drops it for want of a revision.
     *
     * [replacing], the generation [generation] is made to replace, is recorded as [SYNC_STATE_KS_REPLACING]; any other join keeps
     * what is there, that of the replaced generation after a stop above all.
     */
    private fun join(
        generation: String,
        pointerRev: String?,
        leaving: Pair<String, LeftFiles>? = null,
        pointerFormat: Long? = SYNC_POINTER_FORMAT,
        replacing: String? = null,
    ) {
        val device = newId()
        db.transaction {
            if (replacing != null) setState(SYNC_STATE_KS_REPLACING, replacing)
            val placesIn = bodyPlacesIn(joining = generation, named = pointerRev != null)
            if (placesIn.isEmpty()) deleteState(SYNC_STATE_KS_BODY_PLACES_IN) else setState(SYNC_STATE_KS_BODY_PLACES_IN, placesIn.joinToString(","))
            val record = trailingRecordFull()
            val seen = record.seen.toMutableMap()
            val known = record.known.toMutableMap()
            val pending = record.pending.toMutableMap()
            if (leaving != null) {
                val (left, files) = leaving
                seen[left] = seen[left].orEmpty() + files.seen
                val copies = known[left].orEmpty().toMutableMap()
                for ((name, revs) in files.unsettled) copies[name] = copies[name].orEmpty() + revs
                known[left] = copies
                // The files the departure copies held as awaiting an update go back to awaiting one, with every
                // revision learned of; a known entry of the same name gives way to it (TrailingReceiveRecord's rule).
                if (files.pending.isNotEmpty()) {
                    val awaiting = pending[left].orEmpty().toMutableMap()
                    for ((name, file) in files.pending) {
                        val before = awaiting[name]
                        val revs = before?.revs.orEmpty() + copies[name].orEmpty() + file.revs
                        awaiting[name] = TrailingReceiveRecord.PendingFile(maxOf(before?.version ?: file.version, file.version), revs)
                    }
                    pending[left] = awaiting
                }
            }
            // The copies recorded for [generation]'s unseen files, and the versions of those awaiting an update, which
            // leave the record with it below.
            val carried = mutableMapOf<String, Set<String>>()
            for ((name, revs) in record.known[generation].orEmpty()) carried[name] = carried[name].orEmpty() + revs
            for ((name, file) in record.pending[generation].orEmpty()) carried[name] = carried[name].orEmpty() + file.revs
            val carriedPending = record.pending[generation].orEmpty().mapValues { it.value.version }
            seen.remove(generation)
            saveTrailingRecord(record.copy(seen = seen, known = known, pending = pending))
            // A move's retirement of [generation] waits for a receive that has ended with the join: the generation is
            // current again, and leaving it later retires it anew.
            stale.dropRetireAfterReceive { it == generation }
            // Only the receives of this device's own generation — its ordinary receive (and compaction's downloads) while
            // it is in it, and the receive before leaving it — or a join moving the copies above, write the departure
            // copies, so they name the generation it is in. A rejoin of that generation (a clone detected) keeps them: it
            // is still this device's generation, and the receive that leaves it asks after them. Any other join
            // leaves it behind, [leaving]'s copies being in the record now (none when another device's reset retired
            // it). The copies [generation]'s record held are added, so a receive before leaving it asks after them.
            val departure = TrailingReceiveRecord.decodeDepartureCopies(state(SYNC_STATE_KS_DEPARTURE_COPIES))
            if (departure?.generation != generation) deleteState(SYNC_STATE_KS_DEPARTURE_COPIES)
            addDepartureCopiesInTransaction(generation, carried, carriedPending)
            setState(SYNC_STATE_KS_DEVICE_ID, device)
            setState(SYNC_STATE_KS_GENERATION, generation)
            setState(SYNC_STATE_KS_LAST_SEQ, "0")
            writePointerRecord(generation, pointerRev, pointerFormat)
            // A pointer creation made for the generation left behind is of no use to this one.
            deleteState(SYNC_STATE_KS_POINTER_PENDING)
            deleteState(SYNC_STATE_KS_ATTEMPT)
            deleteState(SYNC_STATE_KS_RECEIVED_AT_EARLIER)
            deleteState(SYNC_STATE_KS_RECEIVED_SERVER_AT)
            deleteState(SYNC_STATE_KS_BASES)
            deleteState(SYNC_STATE_KS_UNREFERENCED)
            deleteState(SYNC_STATE_KS_REWRITTEN_ROWS)
            deleteState(SYNC_STATE_KS_LOST_BODY_FILES)
            deleteState(SYNC_STATE_KS_LOST_BODIES_SEARCHED)
            deleteState(SYNC_STATE_KS_CHANGES_LOST_SINCE)
            deleteState(SYNC_STATE_KS_UNLISTED_DELTAS)
            deleteState(SYNC_STATE_KS_MERGED_EVIDENCE)
            deleteState(SYNC_STATE_KS_CHANGES_UNPROVEN_SINCE)
            deleteState(SYNC_STATE_KS_REJOIN_PREPARING)
            // What held the generation left has been let go of; a later leaving counts anew.
            clearFailedDownloads(failedDownloads().keys.filter { BodyFileName.parse(it) != null })
            deleteState(SYNC_STATE_KS_OWN_LISTED)
            deleteState(SYNC_STATE_KS_OWN_WRITTEN)
            db.sync_bookkeepingQueries.clearCursors()
            db.sync_bookkeepingQueries.clearApplied()
            db.sync_bookkeepingQueries.clearOutbox()
            JoinQueueSql.statements.forEach { driver.execute(null, it, 0) }
            db.sync_bookkeepingQueries.setCapture(enabled = 1, fullPending = 1)
        }
        sweepPendingFiles()
        Log.info(TAG, "Joined generation $generation as device $device")
    }

    /**
     * What [SYNC_STATE_KS_BODY_PLACES_IN] holds once this device has joined the generation [joining], which the pointer names if
     * [named]. The other devices are in the one it named last. One whose first base this device never finished sending is left
     * out, since nobody else can be in it: tries failing one after another then add nothing.
     */
    private fun bodyPlacesIn(joining: String, named: Boolean): List<String> {
        val own = ownGeneration()
        val before = generationsLeftUnnamed()
        return when {
            named || own == null -> emptyList()
            own == joining -> before
            knownPointerRev() != null || before.isEmpty() -> listOf(own)
            state(SYNC_STATE_KS_CATCH_UP_QUEUED) == caughtUp(own) -> before + own
            else -> before
        }
    }

    private fun generationsLeftUnnamed(): List<String> = state(SYNC_STATE_KS_BODY_PLACES_IN).orEmpty().split(',').filter { it.isNotEmpty() }

    /**
     * A new sync identity within the current generation, keeping the outbox (so the changes an
     * unverifiable or too old send covered are sent again, with a fresh creation time) — step 0 of
     * "Sync Flow".
     */
    private fun takeNewIdentity() {
        db.transaction {
            setState(SYNC_STATE_KS_DEVICE_ID, newId())
            setState(SYNC_STATE_KS_LAST_SEQ, "0")
            deleteState(SYNC_STATE_KS_ATTEMPT)
        }
        sweepPendingFiles()
    }

    // ---- Step 0: resuming a send ----

    /**
     * Step 0. Returns `false` — having changed nothing — when the send to resume is a full send and
     * [bulkTransferAllowed] says no; `true` otherwise.
     */
    private suspend fun resumeAttempt(
        cloud: CloudStorage,
        generation: String,
        bulkTransferAllowed: suspend () -> Boolean,
    ): Result<Boolean> {
        val raw = state(SYNC_STATE_KS_ATTEMPT)
        if (raw == null) {
            // No send is being resumed, so every saved send file is left over: from a crash between a
            // commit and deleting its file, or from a record cleared before its file was deleted.
            sweepPendingFiles()
            return Result.Ok(true)
        }
        val attempt = SendAttempt.decode(raw) ?: run {
            // Unreadable (never expected): what it named may be in the cloud, so its number must not
            // be reused under this identity.
            Log.warn(TAG, "Sync: the recorded send is unreadable; taking a new sync identity")
            db.transaction {
                setState(SYNC_STATE_KS_DEVICE_ID, newId())
                setState(SYNC_STATE_KS_LAST_SEQ, "0")
                deleteState(SYNC_STATE_KS_ATTEMPT)
            }
            return Result.Ok(true)
        }
        val pending = pendingPath(attempt.number)
        if (attempt.name.generation != generation || attempt.name.device != state(SYNC_STATE_KS_DEVICE_ID)) {
            Log.warn(TAG, "Sync: dropping a send of another generation or identity")
            takeNewIdentity()
            return Result.Ok(true)
        }
        val age = clock.nowMillis() - attempt.name.createdAt
        if (age !in 0..KS_RESUME_MAX_AGE_MS) {
            // Uploaded now under its old creation time, it could be garbage-collected before a device
            // that syncs occasionally lists it; a send dated in the future proves nothing about its age.
            Log.warn(TAG, "Sync: the recorded send is too old to resume; taking a new sync identity")
            takeNewIdentity()
            return Result.Ok(true)
        }
        if (!mayNameBodyFiles(attempt.bodyFilesSeenAt)) {
            // Refused for this before, most likely ([uploadAndCommit]): the body files it names may be gone by now.
            Log.warn(TAG, "Sync: the recorded send names files listed too long ago; taking a new sync identity")
            takeNewIdentity()
            return Result.Ok(true)
        }
        if (!pendingFileMatches(pending, attempt.name.hash)) {
            Log.warn(TAG, "Sync: the saved send is missing or damaged; taking a new sync identity")
            takeNewIdentity()
            return Result.Ok(true)
        }
        if (attempt.full && !bulkTransferAllowed()) return Result.Ok(false)
        setPhase(SyncPhase.UPLOADING)
        return when (val uploaded = uploadAndCommit(cloud, attempt, pending)) {
            is Result.Ok -> Result.Ok(true)
            is Result.Err -> uploaded
        }
    }

    private fun pendingFileMatches(pending: String, hash: String): Boolean {
        if (!FileIO.exists(pending)) return false
        val plain = FileIO.join(tempDir, "ks-verify.db")
        return try {
            Gzip.decompressFile(pending, plain, MAX_SYNC_DB_SIZE_BYTES)
            ContentDigest.sha256File(plain)?.lowercase()?.startsWith(hash) == true
        } catch (e: Exception) {
            Log.warn(TAG, "Sync: the saved send cannot be read: ${e.message}")
            false
        } finally {
            // Best effort ([deleteDbBestEffort]): the check's own outcome stands. A leftover is never read: the next
            // check's unpacking overwrites it before it is hashed.
            deleteDbBestEffort(plain)
        }
    }

    // ---- Step 2: listing and clones ----

    /**
     * Step 2's listing. It lists the whole folder — every provider fetches the whole folder for any
     * prefix anyway, so this costs no extra request — and from it also selects the retired
     * generations' files and archives old enough to delete in step 6 ([StaleCloudFiles.deletable]), and
     * tells whether [generation] itself is retired ([Listing.currentRetired]).
     */
    private suspend fun list(
        cloud: CloudStorage,
        generation: String,
        read: ReadPointer? = null,
    ): Result<Listing> {
        val listedAt = clock.nowMillis()
        val entries = cloud.list("").valueOrElse {
            Log.error(TAG, "Sync: listing failed: ${it.exception.message}")
            return it
        }
        val pointerRev = knownPointerRev()
        val recorded = trailingRecord().keys - generation
        // A receipt marker counts only while it names the pointer's generation. Without [read] (a receive before
        // leaving, which deletes nothing and ends no trailing receive), no receipt counts.
        val currentFormMarked = entries.filter { SyncFileNames.isCurrentFormMarker(it.name) }
            .mapNotNullTo(mutableSetOf()) { StaleCloudFiles.markerGeneration(it.name) }
        val coverage = if (read == null) {
            StaleCloudFiles.ReceiptCoverage.NONE
        } else {
            // A counted receipt marker's body is read only for a generation no retirement marker of this build's form
            // already retires (whose files go by that marker alone), other than the current one.
            val counted = StaleCloudFiles.countedReceipts(entries, generation)
                .filterKeys { it != generation && it !in currentFormMarked }
            StaleCloudFiles.receiptCoverage(entries, counted, stale.receiptBodies(cloud, counted.values.flatten().toSet()))
        }
        val orphans = if (read == null) {
            emptySet()
        } else {
            (orphanedGenerations(entries, generation, pointerRev, currentFormMarked + coverage.covered + coverage.unknown) - recorded)
                .takeIf { it.isNotEmpty() }
                ?.let { orphansAmong(read, it) }
                .orEmpty()
        }
        if (read != null) markDiscardedGeneration(cloud, read, entries)
        val trailingGenerations = recorded + orphans
        val deltas = mutableMapOf<String, MutableMap<TransportFileName, CloudFileEntry>>()
        val bases = mutableMapOf<String, MutableMap<TransportFileName, CloudFileEntry>>()
        val segments = mutableMapOf<String, MutableMap<TransportFileName, CloudFileEntry>>()
        // Every listed revision per name, by generation, before the deduplication below keeps one entry per name.
        val revs = mutableMapOf<String, MutableMap<TransportFileName, MutableSet<String>>>()
        // Every listing entry of each delta, by generation, for its server-side times (duplicates included).
        val copies = mutableMapOf<String, MutableMap<TransportFileName, MutableList<CloudFileEntry>>>()
        // The same for each base and segment of the current generation, for garbage collection's age checks.
        val baseCopies = mutableMapOf<TransportFileName, MutableList<CloudFileEntry>>()
        for (entry in entries) {
            // Anything that does not match the pattern is not ours, and is ignored.
            val name = TransportFileName.parseAny(entry.name)
                ?.takeIf { it.generation == generation || it.generation in trailingGenerations } ?: continue
            val target = when (name.kind) {
                TransportFileKind.DELTA -> deltas
                TransportFileKind.BASE -> bases
                TransportFileKind.SEGMENT -> segments
            }.getOrPut(name.generation) { mutableMapOf() }
            val existing = target[name]
            if (existing == null || entry.size > existing.size) target[name] = entry
            revs.getOrPut(name.generation) { mutableMapOf() }.getOrPut(name) { mutableSetOf() } += entry.rev
            if (name.kind == TransportFileKind.DELTA) {
                copies.getOrPut(name.generation) { mutableMapOf() }.getOrPut(name) { mutableListOf() } += entry
            } else if (name.generation == generation) {
                baseCopies.getOrPut(name) { mutableListOf() } += entry
            }
        }
        val predating = generationsPredatingPointer(entries, pointerRev)
        if (generation == ownGeneration()) recordBasesSeen(revs[generation].orEmpty().filterKeys { it.kind == TransportFileKind.BASE })
        return Result.Ok(
            Listing(
                listedAt = listedAt,
                deltas = deltas[generation].orEmpty(),
                bases = bases[generation] ?: mutableMapOf(),
                doomed = StaleCloudFiles.deletable(
                    entries,
                    generation,
                    pointerRev,
                    after = state(SYNC_STATE_KS_STALE_DELETE_AFTER),
                    // A generation this device still receives from keeps its files until that receive is over.
                    keep = trailingGenerations,
                    covered = coverage.covered,
                ),
                currentRetired = StaleCloudFiles.isRetiredIn(entries, generation) || stale.isRecordedLost(generation),
                copies = copies[generation].orEmpty(),
                serverNow = listingServerNow(entries),
                trailing = trailingGenerations.associateWith { left ->
                    TrailingFiles(
                        deltas = deltas[left].orEmpty(),
                        bases = bases[left].orEmpty(),
                        mayGo = StaleCloudFiles.generationMayGo(entries, left, generation, pointerRev, coverage.covered),
                        copies = copies[left].orEmpty(),
                        revs = revs[left].orEmpty(),
                        markable = left !in currentFormMarked && left in predating,
                        covered = left in coverage.covered,
                        segments = segments[left].orEmpty(),
                    )
                },
                duplicatePointer = StaleCloudFiles.hasDuplicatePointer(entries),
                revs = revs[generation].orEmpty(),
                baseCopies = baseCopies,
                orphans = orphans,
                currentFilesMayBeGone = StaleCloudFiles.retiredForGracePeriod(entries, generation),
                segments = segments[generation].orEmpty(),
                bodyFiles = bodyFilesIn(entries),
                bodyCopies = entries.mapNotNull { entry -> BodyFileName.parse(entry.name)?.let { it to entry } }.groupBy({ it.first }, { it.second }),
                unusableBodies = unusableBodiesIn(entries),
                damagedBodies = bodyFetcher.damagedFiles(bodyFilesIn(entries)).toMutableSet(),
                otherGenerations = entries.any { entry -> TransportFileName.parseAny(entry.name)?.let { it.generation != generation } == true },
            ),
        )
    }

    /**
     * The generations [entries] (a listing of the whole folder) shows files of, other than [generation], whose earliest
     * listed transport file is older than the pointer this sync read ([pointerRev]), by the server's clock: the listing
     * shows the pointer, at that revision alone, with a known modification time, and the file's time is known and
     * strictly earlier. Every pointer write is revision-checked against a pointer its writer read before uploading the
     * new generation's base, so a generation still being created (a first device's, a reset's, a self-repair's, a move's,
     * before its pointer write) has only files newer than the pointer in place — its writer read that pointer before
     * uploading them, or its write cannot succeed (it is checked against an older revision). A generation with a file
     * older than the pointer therefore never becomes current through a write still to come (Google Drive's non-atomic
     * check excepted, which would replace the generation the pointer names — repaired as any retired generation made
     * current is). Only once the pointer is [KS_ORPHAN_SETTLE_MS] old by the server's clock, too: such a write lands within
     * one request's time of its check, so by then it has either landed — the pointer is then newer — or never will. Empty
     * while the listing shows no pointer, another revision, two revisions, no time or age for it, or one younger than
     * that.
     */
    private fun generationsPredatingPointer(entries: List<CloudFileEntry>, pointerRev: String?): Set<String> {
        if (pointerRev == null) return emptySet()
        val pointers = entries.filter { it.name == cloudFileName(SYNC_POINTER_PATH) }
        if (pointers.isEmpty() || pointers.any { it.rev != pointerRev }) return emptySet()
        if (pointers.any { (it.serverAgeMillis ?: return emptySet()) < KS_ORPHAN_SETTLE_MS }) return emptySet()
        val pointerTime = pointers.map { it.serverModifiedMillis ?: return emptySet() }.min()
        return entries.mapNotNullTo(mutableSetOf()) { entry ->
            val modified = entry.serverModifiedMillis ?: return@mapNotNullTo null
            TransportFileName.parseAny(entry.name)?.generation?.takeIf { modified < pointerTime }
        }
    }

    /**
     * The **orphaned** generations [entries] shows ("Orphaned generations" under "Stale Generations and Archives"): a
     * generation other than [generation] that has a file of the current transport format (a hash of
     * [TRANSPORT_HASH_HEX_DIGITS] digits — an earlier build's generation keeps that build's rules), no retirement marker of
     * this build's form, is not [excluded] — those, plus the generations whose receipt markers that count name every
     * listed file ([StaleCloudFiles.receiptCoverage]: one naming a generation a reset discarded does not count, and one
     * accounts only for the files it names, so a file a lagging listing hid from its writer has the generation taken up
     * again), or that cannot be told this time —, and has a file older than the pointer this sync read
     * ([generationsPredatingPointer]). Google Drive's
     * non-atomic revision check can let two pointer writes both succeed (a move from format 3, a self-repair, a reset), so
     * the overwritten one's generation is pointed at by nothing, while it may hold changes no other device has — the
     * writer's full state, a delta another device sent there while the pointer named it. Only a device that was in it
     * would otherwise receive from it ([Pointer.Present.leavesAfterReceiving]); every device now does, through the
     * trailing receive, until one that has received every file of it places its marker ([markReceivedGenerations]). No
     * file of it is deleted before then: only a marker of this build's form lets a file of this format go
     * ([StaleCloudFiles.deletable]).
     */
    private fun orphanedGenerations(
        entries: List<CloudFileEntry>,
        generation: String,
        pointerRev: String?,
        excluded: Set<String>,
    ): Set<String> {
        val predating = generationsPredatingPointer(entries, pointerRev)
        if (predating.isEmpty()) return emptySet()
        val marked = excluded
        return entries.mapNotNullTo(mutableSetOf()) { entry ->
            TransportFileName.parseAny(entry.name)
                ?.takeIf { it.hash.length == TRANSPORT_HASH_HEX_DIGITS }
                ?.generation
                ?.takeIf { it != generation && it !in marked && it in predating }
        }
    }

    /**
     * Of the orphaned generations [candidates] ([orphanedGenerations]) this device does not receive from yet, those it
     * takes up: all but the ones it is retiring itself ([StaleGenerationCollector.generationsBeingRetired] — it places
     * their markers, and a reset it made discards the generation it replaced), the generation [pointer] names as the
     * one a reset replaced (`"replaced"`), which that reset discards, as a device in it leaving it without a receive does,
     * and every generation its `"discarded"` lists — an earlier reset's discard, whose `"replaced"` a later write dropped
     * ([SyncPointer]), and whose marker this device's listing may not show yet. A pointer read without its download (its
     * revision unchanged, [Pointer.Present.fieldsRead]) is downloaded for those fields; a download that fails, or finds
     * another revision, takes up nothing this sync — the next one tries again, and the orphans' files stay meanwhile (no
     * marker of this build's form is on them).
     */
    private suspend fun orphansAmong(read: ReadPointer, candidates: Set<String>): Set<String> {
        val remaining = candidates - stale.generationsBeingRetired()
        if (remaining.isEmpty()) return emptySet()
        val replaced = read.replaced(download = true)
        if (!replaced.known) return emptySet()
        return remaining - setOfNotNull(replaced.generation) - replaced.discarded.mapTo(mutableSetOf()) { it.generation }
    }

    /**
     * Places the marker `ks-<X>-<P>-v4-retired.json` of the generation `X` the pointer this sync read ([read], naming
     * `P`) names in `"replaced"` — the one a reset discarded —, and of every pair `X`→`P` its `"discarded"` lists (an
     * earlier reset's, [SyncPointer]), when this sync knows those fields (read with the pointer, or downloaded for them,
     * [ReadPointer.replaced]) and [entries] shows files of `X` but not that marker. A readable pointer naming `P` is proof
     * that the reset's write won, all its writer waits for before placing the same marker; a listed pair was carried by
     * a write that placed its marker first ([keepDiscardBeforeReplacing]), which a lagging listing may hide or a
     * storage lose. So the discard is kept in the cloud even when the resetting device's own marker failed and it never
     * syncs again. Without it, `X` would look like an orphaned generation once no field names it, and the data the reset
     * discarded would be taken up again. Nothing is placed while the listing shows two pointers (Google Drive's duplicate,
     * which may name `X` still). Best effort: a failure is logged and a later sync that knows the fields tries again, and
     * every write replacing the pointer places the `"replaced"` one first or fails ([keepDiscardBeforeReplacing]).
     */
    private suspend fun markDiscardedGeneration(cloud: CloudStorage, read: ReadPointer, entries: List<CloudFileEntry>) {
        val pointer = read.pointer as? Pointer.Present ?: return
        if (StaleCloudFiles.hasDuplicatePointer(entries)) return
        val replaced = read.replaced(download = false).takeIf { it.known } ?: return
        val pairs = replaced.discarded + listOfNotNull(replaced.generation?.let { SyncPointer.Discard(it, pointer.generation) })
        for ((discarded, replacedBy) in pairs.distinct()) {
            if (discarded == pointer.generation) continue
            if (entries.none { TransportFileName.parseAny(it.name)?.generation == discarded }) continue
            if (entries.any { it.name == StaleCloudFiles.markerName(discarded, replacedBy) }) continue
            Log.info(TAG, "Sync: generation $discarded, which a reset discarded for $replacedBy, has no marker of that reset; placing it")
            stale.markRetiredBestEffort(cloud, discarded, replacedBy = replacedBy)
        }
    }

    /**
     * Before a pointer write replaces [pointer] — a reset ([reset]), a self-repair or a move from format 3
     * ([repairRetiredGeneration]): places the marker `ks-<X>-<P>-v4-retired.json` of the generation `X` that [pointer]
     * (naming `P`) names in `"replaced"`, the one an earlier reset discarded, as a sync reading it does
     * ([markDiscardedGeneration]) — without a listing, so a marker already there only makes the `create` an "already
     * there". The write that follows drops that field, the only record of the discard in the cloud should that reset's
     * own marker have failed and no other device have placed it since (one reading the pointer places it only best effort, and
     * not while the listing shows two pointers or none of that generation's files); so the marker must be in place first, and a
     * failure to place it is returned, for the caller to fail before writing anything — the next attempt tries again.
     * Nothing is placed for a pointer naming no such generation.
     */
    private suspend fun keepDiscardBeforeReplacing(cloud: CloudStorage, pointer: Pointer.Present): Result<Unit> {
        val discarded = pointer.replacedGeneration?.takeIf { it != pointer.generation } ?: return Result.Ok(Unit)
        return stale.markRetired(cloud, discarded, replacedBy = pointer.generation).onErr {
            Log.warn(TAG, "Sync: placing the marker of generation $discarded, which the pointer it replaces names as discarded, failed: ${it.messageText}")
        }
    }

    /**
     * The pointer this sync read ([pointer]), with what its `"replaced"` names ([replaced]): read with the pointer, or —
     * when its download was skipped for an unchanged revision ([Pointer.Present.fieldsRead]) — downloaded at most once in
     * the sync, and only when asked to. A download that fails, or finds another revision or generation, leaves it not
     * known ([StaleCloudFiles.PointerReplaced.NOT_KNOWN]) for the rest of the sync: whatever depends on it waits for the
     * next one.
     */
    private inner class ReadPointer(private val cloud: CloudStorage, val pointer: Pointer) {
        private var downloaded: StaleCloudFiles.PointerReplaced? = null

        suspend fun replaced(download: Boolean): StaleCloudFiles.PointerReplaced {
            val present = when (pointer) {
                Pointer.Absent -> return StaleCloudFiles.PointerReplaced.of(null)
                is Pointer.Present -> pointer
            }
            if (present.fieldsRead) return StaleCloudFiles.PointerReplaced.of(present.replacedGeneration, present.discarded)
            downloaded?.let { return it }
            if (!download) return StaleCloudFiles.PointerReplaced.NOT_KNOWN
            val fields = when (val result = downloadPointer(cloud)) {
                is Result.Err -> {
                    Log.warn(TAG, "Sync: reading the pointer's replaced generation failed; trying again next sync: ${result.exception.message}")
                    null
                }
                is Result.Ok -> result.value.takeIf { it.rev == present.rev && it.generation == present.generation }
            }
            return (fields?.let { StaleCloudFiles.PointerReplaced.of(it.replacedGeneration, it.discarded) } ?: StaleCloudFiles.PointerReplaced.NOT_KNOWN)
                .also { downloaded = it }
        }
    }

    /**
     * Records [orphans] ([Listing.orphans]) for the trailing receive with nothing seen, in one transaction, so this
     * sync's [receiveTrailing] merges their files — with capture on, so what they hold goes out with this sync's send —
     * and this device's own deletions leave them alone until that receive is over. One recorded meanwhile stays as it is.
     */
    private fun recordOrphans(orphans: Set<String>) {
        if (orphans.isEmpty()) return
        db.transaction {
            val trailing = trailingRecordFull()
            val seen = trailing.seen.toMutableMap()
            for (orphan in orphans.sorted()) {
                if (orphan in seen) continue
                Log.warn(TAG, "Sync: generation $orphan is pointed at by nothing and unmarked; receiving from it")
                seen[orphan] = emptySet()
            }
            saveTrailingRecord(trailing.copy(seen = seen))
        }
    }

    /**
     * After this sync's send into [generation], the generation the pointer names: places the receipt marker
     * `ks-<gen>-<generation>-<hash>-v4-received.json` ([StaleCloudFiles.receiptMarkerName]) — its body naming every file
     * of the generation this device has recorded as seen — of every generation this device receives from
     * ([Listing.trailing]) that the listing shows unmarked by this build's retirement markers and with a file older than
     * the pointer ([TrailingFiles.markable]), and whose listed files the receipts that count do not all name yet
     * ([TrailingFiles.covered]), once every file the listing showed there has been received — recorded as seen, with no
     * file awaiting an update and no other unseen file recorded. A file received since an earlier receipt — one a lagging
     * listing hid then — thus gets a receipt of its own, naming it too. What those files hold has then
     * gone out with a send into [generation] — this one, or the full send of this device's join of [generation], since what
     * was merged stays in this device's state — so the marker never comes before the changes reached [generation].
     *
     * The marker names [generation], and counts only while the pointer names [generation]
     * ([StaleCloudFiles.countedReceipts]): once the pointer names another generation — a reset may have discarded what was
     * sent into [generation] — the marker stops counting, and every device takes the generation up again, this one
     * included (it places a marker naming the new generation once its send there has gone out). The pointer's revision is read again right before
     * placing any marker, and nothing is placed unless it is still the one this sync worked with, so a marker is not
     * placed after a replacement already known; one placed just before a replacement is covered by the rule above.
     *
     * A generation this device left after receiving from it — its own, left for another one the pointer named
     * ([StaleGenerationCollector.recordLostGenerationAfterSend]), or one it moved from transport format 3
     * ([StaleGenerationCollector.retireAfterReceive]) — is retired the same way rather than by a retirement marker, which
     * would let its files go whatever became of the send that carried what was received from it: its receipt is placed on
     * the same condition, without waiting for [TrailingFiles.markable] (this device knows the generation is no longer
     * pointed at) and even while the listing shows no file of it (the receipt then names only what this device
     * received, so a file a lagging listing hid is covered by no receipt and has the generation taken up), and once every
     * part of it is placed — or the receipts that count already name every listed file — the records that kept it
     * waiting are forgotten ([StaleGenerationCollector.settleReceipted]). Until then they keep
     * it out of the generations this device takes up as orphaned, and a pointer naming it repaired. One this device no
     * longer receives from — its receive ended, which happens only once another marker lets its files go — is forgotten
     * without a receipt; one this device is in again, as [generation], waits.
     *
     * This device goes on receiving from the generation until its files may go ([endTrailingIfDone]), so a file the
     * listing did not show yet is still received. Best effort: a failure is logged and the next sync tries again.
     */
    private suspend fun markReceivedGenerations(cloud: CloudStorage, generation: String, listing: Listing) {
        // A generation this device left after receiving from it, or moved from, that it no longer receives from: its
        // receive ended, which happens only once its files may go — another marker already lets them —, so nothing waits.
        val receiving = trailingRecordFull().seen.keys
        stale.dropRetireAfterReceive { it !in receiving }
        stale.dropLostAwaitingReceipt { it !in receiving && it != generation }
        // This device's own retirements of the generations it left after receiving from them.
        val own = stale.awaitingReceipt()
        var pointerChecked = false
        for ((left, files) in listing.trailing.entries.sortedBy { it.key }) {
            val retiring = left in own
            // A receipt names only what this device received, so one placed while a listing shows none of the
            // generation's files — a lagging listing hiding them — covers nothing a later listing shows. Segments alone,
            // whose base was never sent, hold nothing to receive: the receipt lets them go.
            if (!retiring && (!files.markable || files.names.isEmpty() && files.segments.isEmpty())) continue
            if (files.covered) {
                // The receipts that count already name every listed file, and this sync's send has carried what this
                // device received: its own retirement needs no receipt of its own.
                if (retiring) stale.settleReceipted(left)
                continue
            }
            val record = trailingRecordFull()
            val seen = record.seen[left] ?: continue
            val complete = files.names.all { it in seen } &&
                record.pending[left].isNullOrEmpty() &&
                record.known[left].isNullOrEmpty()
            if (!complete) continue
            if (!pointerChecked) {
                val current = cloud.metadata(SYNC_POINTER_PATH)
                if (current !is Result.Ok || current.value?.rev == null || current.value?.rev != knownPointerRev()) {
                    Log.info(TAG, "Sync: the pointer changed during this sync, or could not be read; placing no receipt marker this time")
                    return
                }
                pointerChecked = true
            }
            Log.info(TAG, "Sync: every listed file of generation $left is received and sent into $generation; placing its receipt marker")
            val placed = stale.markReceivedBestEffort(cloud, left, into = generation, files = seen)
            if (placed && retiring) stale.settleReceipted(left)
        }
    }

    /**
     * Step 2's rule: a delta carrying this device's identity that it did not write — a `seq <=
     * ks_last_seq` it never committed, or a `seq > ks_last_seq` that is not its pending send — means a
     * copy of this database writes as the same device. A delta of its own that a known base covers is
     * not counted (it may have been garbage-collected and still be listed for a while). Coverage here is judged by the
     * strict rule, the listed file's server time included ([Listing.seen]), so a duplicate that a copy whose clock runs
     * behind wrote under an old `seq` — new by the server's clock, so no base covers it — is detected. A delta of this
     * device's own that a lagging listing hid is not mistaken for such a duplicate once it is listed again:
     * [dropUnlisted] keeps an own delta's name in `sync_applied` until it is old by this device's own clock, long after
     * any ordinary listing lag, and a known base covers it by the same server-time rule, at the latest server time a
     * listing showed it with ([SYNC_STATE_KS_OWN_LISTED]) — which a copy listed again later does not exceed. And a file
     * of a name this device wrote itself in this generation ([SYNC_STATE_KS_OWN_WRITTEN], the hash included) is never
     * counted, whatever `sync_applied` holds: a name that has left it (old by this device's clock, and covered by a known
     * base when last listed) and is listed again — with no server time, or one no base covers — is the same file.
     */
    private fun cloneDetectedInListing(listing: Listing): Boolean {
        val self = state(SYNC_STATE_KS_DEVICE_ID) ?: return false
        val last = lastSeq()
        val attemptName = SendAttempt.decode(state(SYNC_STATE_KS_ATTEMPT))?.name
        val applied = appliedNames()
        val written = ownWritten()
        val known = loadBases().values
        return listing.deltas.keys.any { name ->
            name.device == self && name.fileName !in written && if (name.number <= last) {
                name.fileName !in applied && known.none { it.covers(name, listing.seen(name)) }
            } else {
                name != attemptName
            }
        }
    }

    /**
     * A listed base this device knows of that covers a delta of its own above `ks_last_seq`, or that names as a fork a
     * listed delta of its own identity this device did not write (not in `sync_applied`, not its pending send): a fold
     * met two copies of one of its `(device, seq)`. Correctness does not rest on this — a fork is named for good, so no
     * copy is taken as implied — but rejoining stops the copy and this device writing more of them. A fork of a name this
     * device wrote itself ([SYNC_STATE_KS_OWN_WRITTEN]) is its own copy, not the clone's, whatever `sync_applied` holds.
     */
    private fun cloneDetectedInBases(listing: Listing): Boolean {
        val self = state(SYNC_STATE_KS_DEVICE_ID) ?: return false
        val last = lastSeq()
        val applied = appliedNames()
        val written = ownWritten()
        val attemptName = SendAttempt.decode(state(SYNC_STATE_KS_ATTEMPT))?.name
        return loadBases().values.filter { b -> listing.bases.keys.any { it.fileName == b.name } }.any { base ->
            (base.vector[self] ?: 0L) > last ||
                base.covered.keys.mapNotNull(TransportFileName::parse).any { it.device == self && it.number > last } ||
                base.forks.mapNotNull(TransportFileName::parse).any {
                    it.device == self && it in listing.deltas && it.fileName !in applied && it.fileName !in written &&
                        it != attemptName
                }
        }
    }

    // ---- Step 3: receiving ----

    /** What [receive] did. */
    private sealed interface Received {
        /**
         * Merged what there was. [settled] names the listed files
         * the receive has accounted for — merged now or before, covered by a base merged now or a known one that lacks
         * nothing, or gone by the time they were downloaded — which is what a receive before leaving reports as seen
         * ([receiveBeforeLeaving]). [missed] is whether it knows of something it missed: a gap in a device's deltas, or a
         * listed file gone before its download. [sawBase] is whether the listing showed a base.
         */
        class Done(val settled: Set<String>, val missed: Boolean, val sawBase: Boolean) : Received {
            /** A generation the pointer names holds a base, so seeing none means a listing that does not show it yet. */
            val complete: Boolean get() = !missed && sawBase
        }

        /** Stopped before a base download that the network does not allow; no base or delta was recorded as merged. */
        data object Deferred : Received
    }

    /**
     * The files a receive could not download, which it goes on without ([receiveBeforeLeaving], [receiveTrailingFrom]).
     * [earlier] is what former syncs recorded: a file that failed before is tried after the others, the one that failed in the
     * most syncs last, so whichever files cannot be had, every other is reached in some sync. Once too many downloads have failed
     * in a row ([stopped]) — the connection is gone, most likely — the rest are not tried; a failure of one of [unobtainable],
     * which is to be expected, does not count towards that.
     */
    private class ReceiveFailures(earlier: Map<String, FailedDownloads.Failure>, private val unobtainable: Set<String> = emptySet()) {
        val order: Comparator<TransportFileName> =
            compareBy<TransportFileName> { earlier[it.fileName]?.syncs ?: 0 }.thenBy { it.fileName }

        /** The files whose download failed, with the failure. */
        val failed = mutableMapOf<TransportFileName, KeryxException>()

        /** The files not tried, since the receive had [stopped]. */
        val untried = mutableSetOf<TransportFileName>()

        /** Counted on the downloads' own coroutines, several at a time. */
        private val inRow = MutableStateFlow(0)

        val stopped: Boolean get() = inRow.value >= KS_DOWNLOAD_FAILURES_IN_ROW
        val any: Boolean get() = failed.isNotEmpty() || untried.isNotEmpty()

        fun count(name: TransportFileName, fetched: Result<*>) {
            when {
                fetched is Result.Ok -> inRow.value = 0
                name.fileName !in unobtainable -> inRow.update { it + 1 }
            }
        }

        /** Notes [fetched] as [name]'s failed download, if it is one ([FailedDownloads.counts]). */
        fun takes(name: TransportFileName, fetched: Result<*>): Boolean {
            val failure = (fetched as? Result.Err)?.exception ?: return false
            if (!FailedDownloads.counts(failure)) return false
            failed[name] = failure
            return true
        }
    }

    private fun failedDownloads(): Map<String, FailedDownloads.Failure> = FailedDownloads.decode(state(SYNC_STATE_KS_FAILED_DOWNLOADS))

    /** The files of [record] that count as impossible to have; none while the server's time is unknown. */
    private fun unobtainable(record: Map<String, FailedDownloads.Failure>, serverNow: Long?): Set<String> =
        if (serverNow == null) emptySet() else record.filterValues { it.isUnobtainable(serverNow) }.keys

    /**
     * Records that the download of [names] failed in this sync. At an unknown server time a failure is recorded without a
     * time to count from, for the order of the next receive only ([ReceiveFailures.order]).
     */
    private fun noteFailedDownloads(names: Collection<TransportFileName>, serverNow: Long?) = noteFailedNames(names.map { it.fileName }, serverNow)

    private fun noteFailedNames(names: Collection<String>, serverNow: Long?) {
        val new = names.filter(failuresCounted::add)
        if (new.isEmpty()) return
        db.transaction { saveFailedDownloads(FailedDownloads.withFailures(failedDownloads(), new, serverNow ?: Long.MAX_VALUE)) }
    }

    /** Forgets the failures of [names], which have been received or are gone. */
    private fun clearFailedDownloads(names: Collection<String>) {
        db.transaction {
            val record = failedDownloads()
            if (names.any(record::containsKey)) saveFailedDownloads(record - names.toSet())
        }
    }

    /** Saves [record], but for the files of generations this device is neither in nor receives from any more. */
    private fun saveFailedDownloads(record: Map<String, FailedDownloads.Failure>) {
        val generations = trailingRecord().keys + setOfNotNull(ownGeneration()) + generationsLeftUnnamed()
        val encoded = FailedDownloads.encode(record.filterKeys { BodyFileName.parse(it) != null || FailedDownloads.generationOf(it) in generations })
        if (encoded == null) deleteState(SYNC_STATE_KS_FAILED_DOWNLOADS) else setState(SYNC_STATE_KS_FAILED_DOWNLOADS, encoded)
    }

    /**
     * Whether changes this device has merged can no longer be had from its generation, so that a device joining it would never
     * get them: a base or a segment is gone, by someone's hand or the storage's fault, and so are the deltas it stood in for.
     * Then the generation is replaced ([repairRetiredGeneration]): every device sends all it holds into the new one.
     *
     * That costs every device a full send, so it takes more than a listing's word, which can miss a file for a while: the
     * changes have been missing from every listing for [KS_DELTA_GRACE_MS] by the server's clock ([SYNC_STATE_KS_CHANGES_LOST_SINCE]),
     * no base is left whose coverage is not known, and every file that could hold them is looked up, by name and through every
     * revision known, and found gone. A segment there with another size is no reason: were that the storage's way of telling
     * sizes, it would be so in each new generation. Never while this device's own state is still to be sent, nor on a network
     * that forbids the full send: the sync goes on as usual then.
     */
    private suspend fun changesAreLost(
        cloud: CloudStorage,
        listing: Listing,
        downloads: Downloads,
        bulkTransferAllowed: suspend () -> Boolean,
        onCopiesFound: suspend (name: TransportFileName, revs: Set<String>) -> Unit,
    ): Boolean {
        val serverNow = listing.serverNow ?: return false
        if (sendIsFull()) return false
        val since = state(SYNC_STATE_KS_CHANGES_LOST_SINCE)?.toLongOrNull()
        fun found(): Boolean {
            if (since != null) deleteState(SYNC_STATE_KS_CHANGES_LOST_SINCE)
            return false
        }
        if (missingChanges(listing).isEmpty()) return found()
        if (since == null || since > serverNow) {
            Log.warn(TAG, "Sync: the listing shows no file that holds some of the changes merged before")
            setState(SYNC_STATE_KS_CHANGES_LOST_SINCE, serverNow.toString())
            return false
        }
        if (serverNow - since < KS_DELTA_GRACE_MS || !bulkTransferAllowed()) return false
        val known = loadBases().toMutableMap()
        for (name in listing.bases.keys.filter { it.fileName !in known }.sortedBy { it.fileName }) {
            if (!bulkTransferAllowed()) return false
            known[name.fileName] = fetch(cloud, name, listing, downloads, onCopiesFound = { onCopiesFound(name, it) })
                .valueOrElse { return false } ?: return false
        }
        saveBases(known.values.filter { base -> listing.bases.keys.any { it.fileName == base.name } })
        val missing = missingChanges(listing)
        if (missing.isEmpty()) return found()
        val listedBases = listing.bases.keys.mapTo(mutableSetOf()) { it.fileName }
        val segments = known.values.filter { it.name in listedBases }.flatMapTo(mutableSetOf()) { base ->
            base.parts.filterNot { (name, size) -> TransportFileName.parseSegment(name)?.let { listing.segments[it]?.size } == size }.keys
        }
        val candidates = UnreferencedFiles.decode(state(SYNC_STATE_KS_UNREFERENCED)).bases.filterKeys { it !in listedBases } +
            (segments + missing.deltas).associateWith { emptySet() }
        for ((name, revs) in candidates) {
            currentCoroutineContext().ensureActive()
            when (lookUpCopies(cloud, name, revs, "that holds changes no listed file does")) {
                CopyLookup.Gone -> Unit
                CopyLookup.Unknown -> return false
                is CopyLookup.Present -> return found()
            }
        }
        return true
    }

    /** The [deltas] whose changes are in no listed file, by name, and the [numbers], per device, of others whose name is not known any more. */
    private class MissingChanges(val deltas: Set<String>, val numbers: Set<Pair<String, Long>>) {
        fun isEmpty() = deltas.isEmpty() && numbers.isEmpty()
    }

    /**
     * The changes that this device has merged or sent and that neither a listed delta nor a whole base it knows
     * ([Listing.isWhole]) holds. A delta whose name is known is judged by it ([deltasHeldByNone]), wherever its number is: a
     * listed copy with the same number is another file with other changes, and one above a gap is past the cursor. The rest is
     * judged by its number. A base of an earlier format counts by the names it covers.
     */
    private fun missingChanges(listing: Listing): MissingChanges {
        val bases = loadBases()
        val whole = listing.bases.keys.mapNotNull { bases[it.fileName] }.filter(listing::isWhole)
        val listed = listing.deltas.keys.mapTo(mutableSetOf()) { it.device to it.number }
        val merged = readMergedState().cursor + (deviceId() to lastSeq())
        val numbers = merged.flatMapTo(mutableSetOf()) { (device, last) ->
            val covered = whole.maxOfOrNull { it.vector[device] ?: 0L } ?: 0L
            ((covered + 1)..last).map { device to it }.filter { (_, seq) -> (device to seq) !in listed && whole.none { it.coversSeq(device, seq) } }
        }
        return MissingChanges(deltasHeldByNone(appliedNames() + unlistedDeltas(), listing, whole), numbers)
    }

    /** Those of [names] that are deltas [listing] does not show and whose changes none of the bases [whole] holds ([BaseCoverage.holds]). */
    private fun deltasHeldByNone(names: Set<String>, listing: Listing, whole: List<BaseCoverage>): Set<String> {
        val known = names.mapNotNull(TransportFileName::parse).filter { it.kind == TransportFileKind.DELTA } + listing.deltas.keys
        return known.groupBy { it.device to it.number }.values.flatMapTo(mutableSetOf()) { copies ->
            val copyNames = copies.mapTo(mutableSetOf()) { it.fileName }
            copies.filter { copy -> copy !in listing.deltas && whole.none { it.holds(copy, copyNames - copy.fileName) } }.map { it.fileName }
        }
    }

    /** [SYNC_STATE_KS_UNLISTED_DELTAS]. */
    private fun unlistedDeltas(): Set<String> = state(SYNC_STATE_KS_UNLISTED_DELTAS).orEmpty().split(',').filterTo(mutableSetOf()) { it.isNotEmpty() }

    private fun saveUnlistedDeltas(names: Set<String>) =
        if (names.isEmpty()) deleteState(SYNC_STATE_KS_UNLISTED_DELTAS) else setState(SYNC_STATE_KS_UNLISTED_DELTAS, names.joinToString(","))

    /** [SYNC_STATE_KS_MERGED_EVIDENCE]. */
    private fun evidence(): MergedEvidence =
        MergedEvidence.decode(state(SYNC_STATE_KS_MERGED_EVIDENCE)).let { record -> state(SYNC_STATE_KS_GENERATION)?.let(record::of) ?: record }

    private fun saveEvidence(evidence: MergedEvidence) = setState(SYNC_STATE_KS_MERGED_EVIDENCE, evidence.encode())

    /** What [changesAreUnproven] makes of the changes this device has merged. */
    private enum class UnprovenChanges {
        /** Nothing to do, or not yet. */
        NONE,

        /** Whether some are in a file still is not known: this device sends what the cloud lacks. */
        UNKNOWN,

        /**
         * A base has lost a segment, and no other is known to hold what it did. It can never be received whole again, nor folded,
         * so no device joining the generation would ever be done receiving: only a new generation ends that.
         */
        LOST,
    }

    /** What the storage says of an unproven file. */
    private enum class Fate {
        /** There, with all it names. */
        THERE,

        /** Not known: a lookup failed. */
        UNKNOWN,

        /** Found nowhere. */
        GONE,

        /** A base that is there, one of its segments found nowhere. */
        BROKEN,
    }

    /** An entry of [SYNC_STATE_KS_CHANGES_UNPROVEN_SINCE]: gone [since] then, by the server's clock, or, a base with a segment gone, [broken]. */
    @Serializable
    private data class Missing(val since: Long, val broken: Boolean = false)

    /** [SYNC_STATE_KS_CHANGES_UNPROVEN_SINCE]; one that cannot be read counts anew. */
    private fun unprovenSince(): Map<String, Missing> = state(SYNC_STATE_KS_CHANGES_UNPROVEN_SINCE)
        ?.let { runCatching { Json.decodeFromString<Map<String, Missing>>(it) }.getOrNull() }.orEmpty()

    private fun saveUnprovenSince(since: Map<String, Missing>) =
        if (since.isEmpty()) deleteState(SYNC_STATE_KS_CHANGES_UNPROVEN_SINCE) else setState(SYNC_STATE_KS_CHANGES_UNPROVEN_SINCE, Json.encodeToString(since))

    /**
     * [SYNC_STATE_KS_REJOIN_PREPARING]: a rejoin is due, and what it receives is being downloaded, or tried again from [notBefore] on
     * by the server's clock. Until then the files downloaded are kept, if [keep].
     */
    @Serializable
    private data class RejoinPreparation(val notBefore: Long = 0L, val keep: Boolean = true)

    private fun rejoinPreparation(): RejoinPreparation? = state(SYNC_STATE_KS_REJOIN_PREPARING)
        ?.let { runCatching { Json.decodeFromString<RejoinPreparation>(it) }.getOrDefault(RejoinPreparation()) }

    private fun saveRejoinPreparation(preparation: RejoinPreparation) = setState(SYNC_STATE_KS_REJOIN_PREPARING, Json.encodeToString(preparation))

    /** Nothing is to be rejoined for any more: the segments downloaded for it, which no receive is waiting for, go. */
    private fun endRejoinPreparation(listing: Listing) {
        if (state(SYNC_STATE_KS_REJOIN_PREPARING) == null) return
        val applied = appliedNames()
        listing.segments.keys.filter { it.fileName !in applied }.forEach(::evictCached)
        deleteState(SYNC_STATE_KS_REJOIN_PREPARING)
    }

    /** What this device has merged of which nothing tells it that it is in the cloud still ([MergedEvidence]). */
    private class Unproven(val deltas: Set<String>, val bases: List<BaseCoverage>, val broken: Boolean) {
        fun isEmpty() = names().isEmpty()

        /** The files concerned, with an empty name for a record that could not be read. */
        fun names(): Set<String> = deltas + bases.map { it.name } + if (broken) setOf("") else emptySet()
    }

    /** The deltas this device has merged whose names it still knows. */
    private fun mergedDeltas(): Set<String> =
        (appliedNames() + unlistedDeltas()).filterTo(mutableSetOf()) { TransportFileName.parse(it)?.kind == TransportFileKind.DELTA }

    /** Brings the evidence up to [listing], with the coverage of the bases [read] beside those known, and returns what is left without any. */
    private fun followEvidence(listing: Listing, read: Collection<BaseCoverage>): Unproven {
        val before = evidence()
        val listedBases = listing.bases.keys.mapTo(mutableSetOf()) { it.fileName }
        val whole = (loadBases().values + read + before.bases).distinctBy { it.name }.filter { it.name in listedBases && listing.isWhole(it) }
        val deltas = mergedDeltas()
        val after = before.follow(whole, deltas, listing::seen).let { it.copy(settled = it.settled intersect deltas) }
        if (after != before) saveEvidence(after)
        val listedDeltas = listing.deltas.keys.mapTo(mutableSetOf()) { it.fileName }
        val gone = after.gone(whole.mapTo(mutableSetOf()) { it.name })
        return Unproven(deltas - after.settled - listedDeltas, after.bases.filter { it.name in gone }, after.broken)
    }

    /**
     * Whether nothing has told this device for a week that some change it has merged is in a file of its generation still, so
     * that the change may be in none: the listing shows neither its delta nor a base known to have folded that very file
     * ([MergedEvidence]). A base whose vector reaches the number may have folded another copy of it, a cloned database's. The
     * device then joins its generation anew, which sends what the cloud does not have, and nothing else.
     * A base that has lost a segment for good is the exception ([UnprovenChanges.LOST]): the generation is replaced.
     *
     * What proves it does not last: a base replaced by another is deleted a week later. So the coverage of the listed bases
     * is read as soon as something is unproven, until nothing is, for this alone: known to the receive ([SYNC_STATE_KS_BASES]), such a base would
     * count as merged by its vector ([MergedState.lacks]), though it may hold a copy this device never had.
     *
     * It joins only once it has sent what it has to and has everything it then has to receive at hand ([prepareRejoin]).
     *
     * As with [changesAreLost], which goes first and whose wait this one leaves alone, a listing is not taken at its word, and
     * where a transfer is not allowed or fails, the sync goes on as usual.
     */
    private suspend fun changesAreUnproven(
        cloud: CloudStorage,
        listing: Listing,
        downloads: Downloads,
        bulkTransferAllowed: suspend () -> Boolean,
        onCopiesFound: suspend (name: TransportFileName, revs: Set<String>) -> Unit,
    ): UnprovenChanges {
        fun proven(): UnprovenChanges {
            if (state(SYNC_STATE_KS_CHANGES_UNPROVEN_SINCE) != null) deleteState(SYNC_STATE_KS_CHANGES_UNPROVEN_SINCE)
            endRejoinPreparation(listing)
            return UnprovenChanges.NONE
        }
        if (followEvidence(listing, emptyList()).isEmpty()) return proven()
        val known = loadBases().keys + evidence().bases.map { it.name }
        val read = mutableListOf<BaseCoverage>()
        var allRead = true
        // The newest first, and no more than it takes: it has most likely folded what the others hold.
        for (name in listing.bases.keys.filter { it.fileName !in known }.sortedWith(compareByDescending<TransportFileName> { it.createdAt }.thenBy { it.fileName })) {
            val coverage = if (bulkTransferAllowed()) {
                fetch(cloud, name, listing, downloads, onCopiesFound = { onCopiesFound(name, it) }).valueOrNull
            } else {
                null
            }
            if (coverage == null) {
                allRead = false
                continue
            }
            read += coverage
            if (followEvidence(listing, read).isEmpty()) return proven()
        }
        val unproven = followEvidence(listing, read)
        if (unproven.isEmpty()) return proven()
        val serverNow = listing.serverNow ?: return UnprovenChanges.NONE
        val revs = UnreferencedFiles.decode(state(SYNC_STATE_KS_UNREFERENCED)).bases
        val listedBases = listing.bases.keys.mapTo(mutableSetOf()) { it.fileName }
        val coverages = (loadBases().values + read + evidence().bases).associateBy { it.name }
        val whole = coverages.values.filter { it.name in listedBases && listing.isWhole(it) }
        val names = unproven.names()
        // A base this device relies on for nothing, but which nothing replaces, would hold up a rejoin just the same.
        val lackingParts = coverages.values.filter { base ->
            base.name in listedBases && base.name !in names && !listing.isWhole(base) && whole.none { it.replaces(base, listing::seen) }
        }.map { it.name }
        suspend fun fate(name: String): Fate {
            currentCoroutineContext().ensureActive()
            if (name.isEmpty()) return Fate.GONE
            when (lookUpCopies(cloud, name, revs[name].orEmpty(), "that may alone hold changes merged here")) {
                // A base can still be listed for a while after it was deleted, its segments before it: that is one gone, not broken.
                CopyLookup.Gone -> return Fate.GONE
                CopyLookup.Unknown -> return Fate.UNKNOWN
                else -> Unit
            }
            val lacking = coverages[name]?.takeIf { name in listedBases }?.parts?.keys?.filter { part -> listing.segments.keys.none { it.fileName == part } }.orEmpty()
            val parts = lacking.map { lookUpCopies(cloud, it, emptySet(), "that a base there names") }
            return when {
                parts.any { it == CopyLookup.Gone } -> Fate.BROKEN
                parts.any { it == CopyLookup.Unknown } -> Fate.UNKNOWN
                else -> Fate.THERE
            }
        }
        fun concerns(name: String, fate: Fate) = fate == Fate.BROKEN || fate == Fate.GONE && name in names
        // Each waits from when it was itself found gone: a new file can be listed late, and one unproven a week ago says nothing of another.
        val before = unprovenSince().filterValues { it.since <= serverNow }
        // Nothing new is known of a listed base that was not read this time, on a metered network say.
        val unread = before.filterKeys { it in listedBases && it !in coverages }
        val since = unread + (names + lackingParts).mapNotNull { name ->
            val known = before[name]
            if (known != null) return@mapNotNull name to known
            val fate = fate(name)
            if (concerns(name, fate)) name to Missing(serverNow, broken = fate == Fate.BROKEN) else null
        }
        if (since != unprovenSince()) saveUnprovenSince(since)
        fun due(from: Map<String, Missing>) = from.filterValues { serverNow - it.since >= KS_DELTA_GRACE_MS }.keys
        if (due(since).isEmpty()) endRejoinPreparation(listing)
        if (due(since).isEmpty() || state(SYNC_STATE_KS_CHANGES_LOST_SINCE) != null) return UnprovenChanges.NONE
        if (!allRead || sendIsFull() || !bulkTransferAllowed()) return UnprovenChanges.NONE
        // A base seen before that the listing misses may be what tells of them.
        for ((name, copies) in revs - listedBases - names) {
            if (lookUpCopies(cloud, name, copies, "that a listing no longer shows") != CopyLookup.Gone) return UnprovenChanges.NONE
        }
        val fates = since.keys.associateWith { fate(it) }
        // A lookup that failed tells nothing: what was found before stands. A base that was gone and is there again without a segment
        // is another matter than it was: the segment has not been looked for in all that time.
        val left = since.filterKeys { name -> fates.getValue(name).let { it == Fate.UNKNOWN || concerns(name, it) } }
            .mapValues { (name, missing) -> if (fates[name] == Fate.BROKEN && !missing.broken) Missing(serverNow, broken = true) else missing }
        if (left != since) saveUnprovenSince(left)
        val dueFates = due(left).mapTo(mutableSetOf()) { fates.getValue(it) }
        return when {
            Fate.BROKEN in dueFates -> UnprovenChanges.LOST
            // One whose week still runs could not be received whole after a rejoin.
            Fate.BROKEN in fates.values || Fate.UNKNOWN in fates.values || Fate.GONE !in dueFates -> UnprovenChanges.NONE
            // A time further ahead than any wait is a server's clock set back since.
            rejoinPreparation()?.let { it.notBefore - serverNow in 1..KS_REJOIN_RETRY_MS } == true -> UnprovenChanges.NONE
            else -> UnprovenChanges.UNKNOWN
        }
    }

    /**
     * Whether this device may rejoin now: all it then has to receive is at hand ([canReceiveAnew]). From the first download on
     * it is on record that they are being made ([SYNC_STATE_KS_REJOIN_PREPARING]), so that what is had stays in [syncCacheDir]
     * ([pruneMergedFromCache]) and a sync that is stopped, or meets a failure, is gone on from by a later one. After a failure that is a
     * day later, not with every sync; where the device could not save a file, what it has goes meanwhile, to give the room back.
     */
    private suspend fun prepareRejoin(
        cloud: CloudStorage,
        listing: Listing,
        downloads: Downloads,
        bulkTransferAllowed: suspend () -> Boolean,
        onCopiesFound: suspend (name: TransportFileName, revs: Set<String>) -> Unit,
    ): Boolean {
        // Asked again after the lookups: once rejoined, a device that may not receive the bases exchanges nothing at all.
        if (!bulkTransferAllowed()) return false
        if (rejoinPreparation() != RejoinPreparation()) saveRejoinPreparation(RejoinPreparation())
        val notBefore = (listing.serverNow ?: return false) + KS_REJOIN_RETRY_MS
        when (canReceiveAnew(cloud, listing, downloads, bulkTransferAllowed, onCopiesFound)) {
            Preparation.READY -> return bulkTransferAllowed()
            Preparation.NOT_ALLOWED -> Unit
            Preparation.UNAVAILABLE -> saveRejoinPreparation(RejoinPreparation(notBefore))
            Preparation.NOT_SAVED -> {
                // The room first: without any, the record could not be written either.
                val without = RejoinPreparation(notBefore, keep = false)
                pruneMergedFromCache(listing, without)
                saveRejoinPreparation(without)
            }
        }
        return false
    }

    /** What [canReceiveAnew] came to. */
    private enum class Preparation {
        /** Everything is at hand. */
        READY,

        /** The network does not allow going on. */
        NOT_ALLOWED,

        /** A file cannot be had, or not be used. */
        UNAVAILABLE,

        /** This device could not save a file. */
        NOT_SAVED,
    }

    /**
     * Downloads and checks everything [listing] shows that a device joining its generation receives ([receive]), and returns whether
     * all of it can be received. A device that joined with one file it cannot
     * get would neither receive nor send any more, though it did without that file before. What is had stays in [downloads] and
     * [syncCacheDir], where the receive after the rejoin takes it from, whatever becomes of the files in the cloud meanwhile.
     */
    private suspend fun canReceiveAnew(
        cloud: CloudStorage,
        listing: Listing,
        downloads: Downloads,
        bulkTransferAllowed: suspend () -> Boolean,
        onCopiesFound: suspend (name: TransportFileName, revs: Set<String>) -> Unit,
    ): Preparation {
        fun not(file: TransportFileName, why: String, failure: KeryxException? = null): Preparation {
            Log.warn(TAG, "Sync: not rejoining to send what the cloud may lack: $file $why" + failure?.let { ": ${it.message}" }.orEmpty())
            return if (failure is CloudDownloadNotSavedException) Preparation.NOT_SAVED else Preparation.UNAVAILABLE
        }
        val bases = mutableListOf<BaseCoverage>()
        // Per segment, the feeds of each base naming it.
        val segments = mutableMapOf<TransportFileName, MutableList<Set<String>>>()
        for (name in listing.bases.keys.sortedWith(BY_NAME)) {
            if (!bulkTransferAllowed() && !takeCached(name, downloads)) return Preparation.NOT_ALLOWED
            val fetched = fetch(cloud, name, listing, downloads, onCopiesFound = { onCopiesFound(name, it) })
            // One gone though listed is passed over by the receive too.
            bases += fetched.valueOrElse { return not(name, "cannot be had", it.exception) } ?: continue
            val path = checkNotNull(downloads.pathFor(name))
            val feeds = TransportFiles.feedIds(path)
            for (segment in TransportFiles.segments(path)) segments.getOrPut(segment) { mutableListOf() } += feeds
        }
        for (names in segments.keys.sortedWith(BY_NAME).chunked(KS_DOWNLOAD_CONCURRENCY)) {
            if (!bulkTransferAllowed() && !names.all { takeCached(it, downloads) }) return Preparation.NOT_ALLOWED
            val fetched = fetchDeltas(cloud, names, listing, downloads).valueOrElse { return not(names.first(), "or one after it cannot be had", it.exception) }
            for ((name, coverage) in fetched) {
                if (coverage == null) return not(name, "is gone")
                val articleFeeds = TransportFiles.articleFeeds(checkNotNull(downloads.pathFor(name)))
                if (!segments.getValue(name).all { it.containsAll(articleFeeds) }) return not(name, "has articles of no feed")
                // The download itself stays in the cache.
                downloads.discard(name)
            }
        }
        val deltas = listing.deltas.keys.filter { name -> bases.none { it.covers(name, listing.seen(name)) } }
        fetchDeltas(cloud, deltas, listing, downloads, onCopiesFound = onCopiesFound)
            .valueOrElse { return not(deltas.first(), "or another delta cannot be had", it.exception) }
        return Preparation.READY
    }

    /** What [receive] made of a base it set out to fetch. */
    private sealed interface BaseReceipt {
        /** Folded in, its segments merged. */
        data object Folded : BaseReceipt

        /** It, or one of its segments, is no longer in the cloud. */
        data object Missing : BaseReceipt

        /** The network does not allow the download. */
        data object Deferred : BaseReceipt
    }

    /** How [receiveSegments] ended. */
    private enum class SegmentsReceived { ALL, MISSING, DEFERRED }

    /**
     * "Receiving": decides what to fetch, validates and folds it into one temporary transport file,
     * and merges that once.
     *
     * Right before each base it would download, and before each few of its segments, [bulkTransferAllowed] is asked; once
     * it says no, the receive stops with [Received.Deferred], discarding what it folded so far — that merge runs only at the
     * end, so no base, delta or cursor is recorded. Only a base's segments are merged before ([receiveSegments]), and a
     * base one of whose segments is gone is passed over rather than waited for.
     *
     * With [failures] it fetches every listed base this device does not know, or knows to cover something it lacks, as a
     * joining or long-away device does, however recently it received: a receive before leaving
     * ([receiveBeforeLeaving]) is the last ordinary receive from its generation, and a change only a base holds — its
     * delta garbage-collected, still listed or no longer — must not be left behind as seen.
     *
     * [onCopiesFound] gets, for a file this receive downloads, the revision of each copy its download resolves by name, as
     * the copy is found and before its contents are requested, and of the copy a failed download's lookup by name finds
     * ([downloadAndValidateUnchecked]) — on the download's
     * coroutine, so for deltas possibly concurrently ([fetchDeltas]). For a base it also gets, before its download, the
     * revisions of every listing entry of its name.
     */
    private suspend fun receive(
        cloud: CloudStorage,
        listing: Listing,
        joining: Boolean,
        downloads: Downloads,
        bulkTransferAllowed: suspend () -> Boolean,
        failures: ReceiveFailures? = null,
        onCopiesFound: suspend (name: TransportFileName, revs: Set<String>) -> Unit = { _, _ -> },
    ): Result<Received> {
        val self = checkNotNull(state(SYNC_STATE_KS_DEVICE_ID)) { "No sync identity" }
        val generation = checkNotNull(ownGeneration()) { "No generation" }
        val cache = loadBases().filterKeys { name -> listing.bases.keys.any { it.fileName == name } }.toMutableMap()
        val merged = readMergedState()
        val applied = merged.applied
        val appliedSeqs = merged.appliedSeqs
        val cursor = merged.cursor
        // By the server's clock, which decides when a delta may be garbage-collected: the device's own may have been set
        // back or forward since, and would then show a long absence as a short one. An unknown time, or one before
        // the last receive's, proves nothing about what was seen.
        val receivedPrefix = "$generation|$self|"
        val receivedAt = state(SYNC_STATE_KS_RECEIVED_SERVER_AT)?.takeIf { it.startsWith(receivedPrefix) }?.removePrefix(receivedPrefix)?.toLongOrNull()
        val sinceReceived = receivedAt?.let { listing.serverNow?.minus(it) }
        val stale = failures != null || joining || sinceReceived == null || sinceReceived < 0 || sinceReceived > KS_DELTA_GRACE_MS - KS_RECEIVE_STALE_MARGIN_MS

        fun lacks(base: BaseCoverage): Boolean = merged.lacks(base)

        val fetchedBases = mutableListOf<BaseCoverage>()
        val accumulator = FileIO.join(tempDir, "ks-receive.db")
        var accumulatorCreated = false

        // A listed file that is gone by the time it is downloaded (garbage-collected, and the listing
        // not caught up yet) counts as not listed: the cursor stops below it unless a base this receive
        // fetches covers it (its vector or [BaseCoverage.coversSeq]), and the next sync looks again —
        // exactly like a file the listing does not show yet.
        val gone = mutableSetOf<TransportFileName>()
        // Bases there while a segment of theirs is not: taken as not listed too, but never as accounted for.
        val incomplete = mutableSetOf<TransportFileName>()
        // The files folded in, where they are.
        // What this device knew of the listed bases before this receive, for [Received.Done.settled].
        val knownBefore = cache.values.toList()

        fun foldIn(name: TransportFileName) {
            if (!accumulatorCreated) {
                TransportFiles.createEmpty(accumulator, TransportMeta(generation, TransportFileKind.BASE, self, 1, clock.nowMillis()))
                accumulatorCreated = true
            }
            setPhase(SyncPhase.MERGING)
            val path = checkNotNull(downloads.pathFor(name))
            TransportFiles.fold(accumulator, path, name, extendVector = false, coverage = false)
        }

        // A base already downloaded, in this sync (before a rejoin) or an earlier one, costs no transfer.
        suspend fun mayFetchBase(name: TransportFileName): Boolean = downloads.pathFor(name) != null || bulkTransferAllowed() || takeCached(name, downloads)

        suspend fun fetchAndFold(name: TransportFileName): Result<BaseReceipt> {
            if (failures?.stopped == true) {
                failures.untried += name
                incomplete += name
                return Result.Ok(BaseReceipt.Missing)
            }
            if (!mayFetchBase(name)) return Result.Ok(BaseReceipt.Deferred)
            // Only bases come here: their listing entries go to [onCopiesFound] before the download, as a delta's are
            // recorded before the receive ([syncAttempt]).
            onCopiesFound(name, listing.revs[name].orEmpty())
            val fetched = fetch(cloud, name, listing, downloads, onCopiesFound = { onCopiesFound(name, it) })
            failures?.count(name, fetched)
            if (failures?.takes(name, fetched) == true) {
                incomplete += name
                return Result.Ok(BaseReceipt.Missing)
            }
            val coverage = fetched.valueOrElse { return it } ?: run {
                gone += name
                return Result.Ok(BaseReceipt.Missing)
            }
            when (receiveSegments(cloud, name, coverage, listing, downloads, bulkTransferAllowed, failures).valueOrElse { return it }) {
                SegmentsReceived.ALL -> Unit
                SegmentsReceived.DEFERRED -> return Result.Ok(BaseReceipt.Deferred)
                SegmentsReceived.MISSING -> {
                    incomplete += name
                    return Result.Ok(BaseReceipt.Missing)
                }
            }
            foldIn(name)
            fetchedBases += coverage
            cache[coverage.name] = coverage
            return Result.Ok(BaseReceipt.Folded)
        }

        try {
            // Bases first: what they cover decides which deltas are still needed.
            val firstBases = listing.bases.keys.filter { name ->
                val known = cache[name.fileName]
                if (known != null) lacks(known) else stale
            }
            for (name in firstBases.sortedWith(failures?.order ?: BY_NAME)) {
                if (fetchAndFold(name).valueOrElse { return it } == BaseReceipt.Deferred) return Result.Ok(Received.Deferred)
            }

            fun deltasToFetch() = listing.deltas.keys.filter { name ->
                name.fileName !in applied && fetchedBases.none { it.covers(name, listing.seen(name)) }
            }

            // A delta found gone counts as not listed ([gone]).
            fun gaps(toFetch: List<TransportFileName>): Boolean {
                val listedSeqs = (listing.deltas.keys - gone).mapTo(mutableSetOf()) { it.device to it.number }
                val maxSeq = listing.deltas.keys.groupBy { it.device }.mapValues { (_, names) -> names.maxOf { it.number } }
                return maxSeq.any { (device, top) ->
                    val from = cursor[device] ?: 0L
                    from < top && ((from + 1)..top).any { seq ->
                        (device to seq) !in appliedSeqs && (device to seq) !in listedSeqs &&
                            fetchedBases.none { it.coversSeq(device, seq) } &&
                            toFetch.none { it.device == device && it.number == seq && it !in gone }
                    }
                }
            }

            // A delta was garbage-collected: a base this device has not looked at may cover it. Each is fetched at
            // most once per receive, and one found gone is not tried again.
            suspend fun fetchUnknownBases(): Result<Received.Deferred?> {
                val unknown = listing.bases.keys.filter { name ->
                    name.fileName !in cache && name !in gone && name !in incomplete && fetchedBases.none { it.name == name.fileName }
                }
                for (name in unknown.sortedWith(failures?.order ?: BY_NAME)) {
                    if (fetchAndFold(name).valueOrElse { return it } == BaseReceipt.Deferred) return Result.Ok(Received.Deferred)
                }
                return Result.Ok(null)
            }

            var toFetch = deltasToFetch()
            if (gaps(toFetch)) {
                fetchUnknownBases().valueOrElse { return it }?.let { return Result.Ok(it) }
                toFetch = deltasToFetch()
            }
            val fetchedDeltas = mutableListOf<TransportFileName>()
            // Downloaded several at a time, folded one by one in name order.
            for ((name, coverage) in fetchDeltas(cloud, toFetch, listing, downloads, failures = failures, onCopiesFound = onCopiesFound).valueOrElse { return it }) {
                if (coverage == null) {
                    gone += name
                    continue
                }
                foldIn(name)
                fetchedDeltas += name
            }
            // A delta gone since the listing counts as not listed, so it can leave a gap the listing hid: looked for
            // in the bases now, in this receive, rather than only once this device is away long enough to fetch every
            // base — the gone delta may stay listed for a while, and its change may be in no other file.
            if (toFetch.any { it in gone } && gaps(toFetch)) {
                fetchUnknownBases().valueOrElse { return it }?.let { return Result.Ok(it) }
            }
            val gapsRemain = gaps(toFetch)

            if (accumulatorCreated) {
                // A merged base's explicitly covered names are recorded too, listed or not (garbage-
                // collected meanwhile), so `lacks` does not fetch that base again for them.
                val merged = fetchedBases.map { it.name } + fetchedDeltas.map { it.fileName } +
                    listing.deltas.keys.filter { name -> fetchedBases.any { it.covers(name, listing.seen(name)) } }.map { it.fileName } +
                    fetchedBases.flatMap { it.covered.keys }.filter { TransportFileName.parse(it) != null }
                val mergedSeqs = merged.mapNotNull(TransportFileName::parse).filter { it.kind == TransportFileKind.DELTA }
                    .mapTo(mutableSetOf()) { it.device to it.number }
                val devices = cursor.keys + fetchedBases.flatMap { it.vector.keys } + mergedSeqs.map { it.first }
                val cursorUpdates = devices.associateWith { device ->
                    var seq = maxOf(cursor[device] ?: 0L, fetchedBases.maxOfOrNull { it.vector[device] ?: 0L } ?: 0L)
                    while ((device to seq + 1).let { it in appliedSeqs || it in mergedSeqs } ||
                        fetchedBases.any { it.coversSeq(device, seq + 1) }
                    ) {
                        seq++
                    }
                    seq
                }.filter { (device, seq) -> seq > (cursor[device] ?: 0L) }
                mergeFolded(accumulator, merged, cursorUpdates, fetchedBases, listing).valueOrElse { return it }
            } else if (state(SYNC_STATE_INDEX_PENDING) != null) {
                // An earlier merge committed but its indexing failed: retry it now.
                finishIndexing().valueOrElse { return it }
            }
            dropUnlisted(listing, self, cache.values)
            saveBases(cache.values)
            // Only once every base is accounted for: a joining device whose listing does not show the
            // generation's base yet keeps looking for it ("stale") until it does.
            val sawBase = listing.bases.keys.any { it.fileName in cache }
            val covering = fetchedBases + knownBefore.filterNot(::lacks)
            val settled = buildSet {
                fetchedBases.mapTo(this) { it.name }
                fetchedDeltas.mapTo(this) { it.fileName }
                gone.mapTo(this) { it.fileName }
                listing.deltas.keys.filter { name -> name.fileName in applied || covering.any { it.covers(name, listing.seen(name)) } }.mapTo(this) { it.fileName }
                listing.bases.keys.filter { name -> knownBefore.any { it.name == name.fileName && !lacks(it) } }.mapTo(this) { it.fileName }
            }
            // The listing's time, not the receive's end: what appeared since the listing was not seen.
            val done = Received.Done(settled, missed = gapsRemain || gone.isNotEmpty() || incomplete.isNotEmpty() || failures?.any == true, sawBase)
            if (done.complete && listing.serverNow != null) {
                db.transaction {
                    setState(SYNC_STATE_KS_RECEIVED_SERVER_AT, "$receivedPrefix${listing.serverNow}")
                    deleteState(SYNC_STATE_KS_RECEIVED_AT_EARLIER)
                }
            }
            testHook?.invoke(SyncHookPoint.AFTER_RECEIVE, if (accumulatorCreated) accumulator else "")
            return Result.Ok(done)
        } finally {
            // Best effort, as in [syncAttempt]: a failure unwinding through here (a failure to record a copy a download
            // reached, say) reaches the caller as itself. The next fold file's creation deletes what is left first.
            if (accumulatorCreated) deleteDbBestEffort(accumulator)
        }
    }

    /**
     * Merges the segments of the downloaded base [base] this device has not merged, each in a transaction of its own that
     * records its name, so a receive stopped half-way goes on from there and none holds the write lock for the whole base.
     * The base's own rows go first, unrecorded: a segment's articles need their feeds. Nothing tells the receive of the
     * base — neither its name nor what it covers, only [MergedEvidence] does — until [receive] merges it with everything else, which it does only when this
     * returns [SegmentsReceived.ALL]; the rows merged by then are ones the base holds, and merging them again changes nothing.
     */
    private suspend fun receiveSegments(
        cloud: CloudStorage,
        base: TransportFileName,
        coverage: BaseCoverage,
        listing: Listing,
        downloads: Downloads,
        bulkTransferAllowed: suspend () -> Boolean,
        failures: ReceiveFailures?,
    ): Result<SegmentsReceived> {
        val path = checkNotNull(downloads.pathFor(base))
        val feeds = TransportFiles.feedIds(path)
        val applied = appliedNames()
        val missing = TransportFiles.segments(path).filter { it.fileName !in applied }
        if (missing.isEmpty()) return Result.Ok(SegmentsReceived.ALL)
        // Recorded from its first part on, not once it is whole: what is pruned here counts on the base to hold it.
        mergeTransportFile(path, MergeSql.transport + pruneStatements(path, listing) + evidenceStatement(listOf(coverage))).valueOrElse { return it }
        for (names in missing.sortedWith(failures?.order ?: BY_NAME).chunked(KS_DOWNLOAD_CONCURRENCY)) {
            // Those at hand already, after a rejoin above all, cost no transfer.
            if (!bulkTransferAllowed() && !names.all { takeCached(it, downloads) }) {
                // A base that cannot be had whole on any network must not keep this device from exchanging its changes on this one. What else
                // it lacks of it, a later receive gets. Not when leaving: what is passed over then is as good as given up.
                val hopeless = failures == null && missing.any { part ->
                    part !in listing.segments && lookUpCopies(cloud, part.fileName, emptySet(), "that base $base names") == CopyLookup.Gone
                }
                return Result.Ok(if (hopeless) SegmentsReceived.MISSING else SegmentsReceived.DEFERRED)
            }
            val result = fetchDeltas(cloud, names, listing, downloads, failures = failures)
            // Also of those had before another one ended the receive.
            clearFailedDownloads(names.filter { downloads.pathFor(it) != null }.map { it.fileName })
            val fetched = result.valueOrElse { return it }
            for ((name, coverage) in fetched) {
                if (coverage == null) {
                    Log.warn(TAG, "Sync: base $base names segment $name, which is not in the cloud (yet); leaving the base")
                    return Result.Ok(SegmentsReceived.MISSING)
                }
                currentCoroutineContext().ensureActive()
                val segment = checkNotNull(downloads.pathFor(name))
                if (!TransportFiles.articleFeeds(segment).all(feeds::contains)) {
                    return danglingSegment(name, base)
                }
                testHook?.invoke(SyncHookPoint.BEFORE_SEGMENT_MERGE, name.fileName)
                // A parsed name: lowercase hex, digits, '-' and '.' only.
                val record = "INSERT OR IGNORE INTO main.sync_applied (name) VALUES ('${name.fileName}')"
                mergeTransportFile(segment, MergeSql.transport + pruneStatements(segment, listing) + record).valueOrElse { return it }
                // Recorded as merged: neither copy is needed again.
                downloads.discard(name)
                evictCached(name)
            }
        }
        if (failures != null && missing.any { it in failures.failed || it in failures.untried }) return Result.Ok(SegmentsReceived.MISSING)
        return Result.Ok(SegmentsReceived.ALL)
    }

    /**
     * Downloads and validates [name] ("Validating Cloud Files") into a file [downloads] records, and
     * returns its coverage — or `null` when the download failed because the file no longer exists
     * (no copy of it this device knows of, nor its name, finds it — [lookUpCopies], through
     * [downloadAndValidateUnchecked]). A file failing check 3 is downloaded once more; failing again, it is
     * corrupt. A file of a newer transport schema calls [onTooNew] with the revision of the copy it came from — the copy
     * downloaded now, or, for a cached copy, the one it was downloaded as ([validCached]) — before its error is returned.
     * [onCopiesFound] gets the revision of each copy a download resolves by name, as it is found, and of the copy a failed
     * download's lookup by name finds ([downloadAndValidateUnchecked]).
     */
    private suspend fun fetch(
        cloud: CloudStorage,
        name: TransportFileName,
        listing: Listing,
        downloads: Downloads,
        onTooNew: (rev: String) -> Unit = {},
        onCopiesFound: suspend (revs: Set<String>) -> Unit = {},
    ): Result<BaseCoverage?> {
        downloads.pathFor(name)?.let { return Result.Ok(asMet(TransportFiles.readCoverage(it, name))) }
        return when (val outcome = downloadAndValidate(cloud, name, listing, downloads.newPath(), setPhase, onCopiesFound)) {
            is Fetched.Valid -> {
                downloads.record(name, outcome.path)
                Result.Ok(asMet(outcome.coverage))
            }
            Fetched.Gone -> Result.Ok(null)
            is Fetched.Failed -> {
                outcome.rev?.let(onTooNew)
                outcome.error
            }
        }
    }

    /** What [downloadAndValidate] made of one file. */
    private sealed interface Fetched {
        /** Downloaded and valid, at [path]. */
        class Valid(val path: String, val coverage: BaseCoverage) : Fetched

        /** Listed, but no longer in the cloud. */
        data object Gone : Fetched

        /**
         * Failed with [error]; for a file of a newer transport schema, [rev] is the revision of the copy it came from —
         * the copy downloaded, or the one a cached copy was downloaded as — and never `null`; `null` for any other failure.
         */
        class Failed(val error: Result.Err, val rev: String? = null) : Fetched
    }

    /**
     * [fetch] for several deltas at once: downloads and validates [names] up to
     * [KS_DOWNLOAD_CONCURRENCY] at a time, records each valid one in [downloads] (reusing those
     * already there), and returns every name in name order with its coverage — `null` for a file
     * no longer in the cloud.
     *
     * With [failures], a file that cannot be downloaded is left out of the result and noted there, and so is one not started after
     * too many failures in a row; the others are fetched all the same. Without it, and for any other failure (unusable data, say):
     * once a file fails, no further download starts; those already running finish, and the first
     * failure in name order is returned — the one a one-by-one fetch would have stopped at. An
     * exception is rethrown the same way. Files are recorded only once every download has ended, so
     * nothing touches [downloads] concurrently, and a download that ends in anything but a valid
     * file removes what it wrote.
     *
     * [onCopiesFound] gets, per file, the revision of each copy its download resolves by name, as the copy is found and
     * before its contents are requested, and of the copy a failed download's lookup by name finds
     * ([downloadAndValidateUnchecked]) — called on that download's coroutine, so several
     * downloads can call it at once.
     */
    private suspend fun fetchDeltas(
        cloud: CloudStorage,
        names: Collection<TransportFileName>,
        listing: Listing,
        downloads: Downloads,
        mayStart: suspend () -> Boolean = { true },
        failures: ReceiveFailures? = null,
        onCopiesFound: suspend (name: TransportFileName, revs: Set<String>) -> Unit = { _, _ -> },
    ): Result<List<Pair<TransportFileName, BaseCoverage?>>> {
        val stopAt: (KeryxException) -> Boolean = { failures == null || !FailedDownloads.counts(it) }
        var first: Result.Err? = null
        val present = buildList {
            for ((name, fetched) in fetchEach(cloud, names, listing, downloads, mayStart, onCopiesFound, stopAt, failures)) {
                when {
                    failures != null && (name in failures.untried || failures.takes(name, fetched)) -> Unit
                    fetched is Result.Ok -> add(name to fetched.value)
                    fetched is Result.Err -> if (first == null) first = fetched
                }
            }
        }
        return first ?: Result.Ok(present)
    }

    /**
     * [fetchDeltas], but with each file's own result; only a failure [stopAt] holds for keeps further downloads from starting.
     * All downloads are over when this returns; only an exception one ended with is not thrown before the sequence gets there.
     */
    private suspend fun fetchEach(
        cloud: CloudStorage,
        names: Collection<TransportFileName>,
        listing: Listing,
        downloads: Downloads,
        mayStart: suspend () -> Boolean = { true },
        onCopiesFound: suspend (name: TransportFileName, revs: Set<String>) -> Unit = { _, _ -> },
        stopAt: (KeryxException) -> Boolean = { false },
        failures: ReceiveFailures? = null,
    ): Sequence<Pair<TransportFileName, Result<BaseCoverage?>>> {
        val sorted = names.sortedWith(failures?.order ?: BY_NAME)
        // Allocated here, one by one, so the downloads below never touch [downloads].
        val paths = sorted.filter { downloads.pathFor(it) == null }.associateWith { downloads.newPath() }
        if (paths.isNotEmpty()) setPhase(SyncPhase.DOWNLOADING)
        val stop = MutableStateFlow(false)
        val permits = Semaphore(KS_DOWNLOAD_CONCURRENCY)
        // Per started download: its outcome, or what it threw. Absent: never started.
        val outcomes: Map<TransportFileName, kotlin.Result<Fetched>> = try {
            coroutineScope {
                paths.map { (name, path) ->
                    async {
                        permits.withPermit {
                            if (stop.value || failures?.stopped == true || !mayStart()) return@withPermit null
                            val outcome = try {
                                kotlin.Result.success(
                                    downloadAndValidate(cloud, name, listing, path, setPhase = {}, onCopiesFound = { onCopiesFound(name, it) }),
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                kotlin.Result.failure(e)
                            }
                            if (outcome.isFailure || (outcome.getOrNull() as? Fetched.Failed)?.let { stopAt(it.error.exception) } == true) stop.value = true
                            when (val fetched = outcome.getOrNull()) {
                                is Fetched.Failed -> failures?.count(name, fetched.error)
                                null -> Unit
                                else -> failures?.count(name, Result.Ok(null))
                            }
                            name to outcome
                        }
                    }
                }.awaitAll().filterNotNull().toMap()
            }
        } catch (e: Throwable) {
            // Cancelled (or [mayStart] threw): nothing is recorded yet, so the valid files the
            // finished downloads left go with the rest — best effort, so what is thrown stays [e] and every path
            // is tried ([downloadAndValidate] says why a leftover is harmless).
            for (path in paths.values) deleteDbBestEffort(path)
            throw e
        }
        for ((name, outcome) in outcomes) {
            (outcome.getOrNull() as? Fetched.Valid)?.let { downloads.record(name, it.path) }
        }
        return sorted.asSequence().map { name ->
            val outcome = outcomes[name]
            name to when {
                name !in paths -> Result.Ok(TransportFiles.readCoverage(checkNotNull(downloads.pathFor(name)), name))
                outcome == null -> {
                    failures?.untried?.add(name)
                    Result.Ok(null)
                }
                else -> when (val fetched = outcome.getOrThrow()) {
                    is Fetched.Valid -> Result.Ok(fetched.coverage)
                    Fetched.Gone -> Result.Ok(null)
                    is Fetched.Failed -> fetched.error
                }
            }
        }
    }

    /**
     * Downloads [name] to [plain] and validates it ("Validating Cloud Files"), touching nothing
     * shared, so several can run at once. A file failing check 3 is downloaded once more; failing
     * again, it is corrupt. Whatever it wrote is removed unless the outcome is [Fetched.Valid] —
     * also when it is cancelled or throws. The removal is best effort ([deleteDbBestEffort]): a file
     * that cannot be removed is logged and left, so a failure unwinding through here (a failure to record
     * a copy the download reached, say) reaches the caller as itself. A leftover is harmless: the next
     * download of the name overwrites `<name>.part`, and the next attempt's [pruneCache] removes it (no
     * listed name ends in `.part`); the next unpack to [plain] overwrites it, and a `-journal` left beside
     * it never reaches the new file, since validation opens it read-only, which SQLite refuses rather than
     * rolling a hot journal back.
     *
     * The download itself (still gzipped) is kept in [syncCacheDir] under the file's name until it
     * is merged, and a later call — the next sync's, after this one failed or was cancelled — unpacks
     * and validates that copy instead of downloading it again. Every check is run again on it: the
     * name carries the content's hash, so a damaged copy fails and is downloaded afresh. A file of a
     * newer transport schema fails no check of its own, so its copy stays until an updated build merges
     * it ([validCached]), with the revision it was downloaded as beside it ([keepCachedRev]). A download
     * lands in `<name>.part` and is moved under its name only once complete, so an interrupted one is
     * never mistaken for a whole file. [onCopiesFound]: see [downloadAndValidateUnchecked].
     */
    private suspend fun downloadAndValidate(
        cloud: CloudStorage,
        name: TransportFileName,
        listing: Listing,
        plain: String,
        setPhase: (SyncPhase) -> Unit,
        onCopiesFound: suspend (revs: Set<String>) -> Unit = {},
    ): Fetched {
        val part = partPath(name)
        var outcome: Fetched? = null
        try {
            outcome = validCached(name, plain, setPhase)
                ?: downloadAndValidateUnchecked(cloud, name, listing, plain, part, setPhase, onCopiesFound)
            return outcome
        } finally {
            deleteBestEffort(part)
            if (outcome !is Fetched.Valid) deleteDbBestEffort(plain)
        }
    }

    /** Whether [downloads] has [name], taken from the cache if a sound copy is there ([validCached]): without any transfer. */
    private suspend fun takeCached(name: TransportFileName, downloads: Downloads): Boolean {
        if (downloads.pathFor(name) != null) return true
        val plain = downloads.newPath()
        var valid = false
        try {
            valid = validCached(name, plain, setPhase) is Fetched.Valid
            if (valid) downloads.record(name, plain)
            return valid
        } finally {
            if (!valid) deleteDbBestEffort(plain)
        }
    }

    /**
     * The cached download of [name], unpacked into [plain] and validated, or `null` (the copy removed)
     * when there is none or it fails any check. A copy of a newer transport schema
     * ([TransportValidation.TooNew]) passed every check this build can make of the file itself, so it
     * is kept and reported as such ([SchemaVersionException]) — with the revision it was downloaded as
     * ([cachedRev]) — instead of being downloaded again: once the app is updated, the same copy is
     * checked again and merged. One without a readable revision beside it (a sync stopped between the
     * cache move and writing it, or a copy an earlier build cached) counts as never downloaded: it is
     * removed and downloaded again, so the revision of the copy it came from is never lost.
     */
    private suspend fun validCached(name: TransportFileName, plain: String, setPhase: (SyncPhase) -> Unit): Fetched? {
        val cached = cachedPath(name)
        if (!FileIO.exists(cached)) return null
        setPhase(SyncPhase.MERGING)
        val failure = try {
            val problem = unpackAndCheck(cached, plain, name)
            if (problem.isEmpty()) {
                when (val verdict = TransportFiles.validate(plain, ValidationTarget.Transport(name))) {
                    TransportValidation.Valid -> return Fetched.Valid(plain, TransportFiles.readCoverage(plain, name))
                    is TransportValidation.TooNew -> {
                        cachedRev(name)?.let { return tooNew(verdict, it) }
                        "of a newer transport schema, with no record of the copy it was downloaded as"
                    }
                    else -> verdict.toString()
                }
            } else {
                problem
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Whatever the copy did, a fresh download decides: it fails the same way if the cloud
            // file is at fault.
            "${e::class.simpleName}: ${e.message}"
        }
        Log.info(TAG, "Sync: the cached copy of $name failed its check ($failure); downloading it again")
        // Best effort ([deleteDbBestEffort]), as in [downloadAndValidate]: the fresh download goes ahead, and its unpack
        // overwrites [plain].
        deleteDbBestEffort(plain)
        evictCached(name)
        return null
    }

    /**
     * Unpacks [gz] into [plain] and runs check 3 on it ([unpackSyncFile]): an empty string, or what failed.
     */
    private suspend fun unpackAndCheck(gz: String, plain: String, name: TransportFileName): String {
        return unpackSyncFile(gz, plain, name.hash, SyncFileLimits.WHOLE) { testHook?.invoke(SyncHookPoint.AFTER_UNPACK, name.fileName) }
    }

    /**
     * A file of a newer transport schema ([verdict]): one only an updated build can merge — downloaded as the copy of
     * [rev].
     */
    private fun tooNew(verdict: TransportValidation.TooNew, rev: String): Fetched.Failed =
        Fetched.Failed(Result.Err(SchemaVersionException(localVersion = TransportSchema.VERSION, cloudVersion = verdict.version)), rev)

    /**
     * [downloadAndValidate]'s download and checks. A copy a listed file's download resolves by name — another of the same
     * name a fallback found (`CloudStorage.downloadListed`'s `onFound`) — is passed to [onCopiesFound] at once, as it is
     * found and before its contents are requested, so a caller recording it (the trailing receive, the receive before
     * leaving) keeps it whatever follows, the process being killed during the transfer included; and a failed download is
     * asked after it too, so a copy found and then not transferred is never taken for a file gone while it is still there.
     * The copy a failed download's lookup by name finds ([lookUpCopies]' [CopyLookup.Present.foundRev]) is passed to
     * [onCopiesFound] too, under [NonCancellable], before the failure is returned.
     *
     * A failure of [onCopiesFound] (a local DB failure) never reaches the cloud layer, which would report it as a
     * [CloudStorageException]: it is held, and thrown once the download returns — whatever its result, which is
     * discarded — so it surfaces as the local failure it is. Should the download unwind instead (a cancellation, say),
     * every copy found and not recorded — one whose recording failed or was cancelled (waiting for a lock) — is passed
     * to [onCopiesFound] once more under [NonCancellable], and what unwinds stays the throwable propagated, a failure of
     * that delivery and a held one added to it as suppressed. [onCopiesFound] is called on this coroutine.
     */
    private suspend fun downloadAndValidateUnchecked(
        cloud: CloudStorage,
        name: TransportFileName,
        listing: Listing,
        plain: String,
        part: String,
        setPhase: (SyncPhase) -> Unit,
        onCopiesFound: suspend (revs: Set<String>) -> Unit = {},
    ): Fetched {
        var problem = ""
        repeat(2) { attempt ->
            setPhase(SyncPhase.DOWNLOADING)
            SystemFileSystem.createDirectories(Path(syncCacheDir))
            // A listed file is downloaded through its listing entry, which lets a provider skip a
            // lookup (Google Drive); a file the listing does not show (yet) is downloaded by name.
            val entry = listing.deltas[name] ?: listing.bases[name] ?: listing.segments[name]
            // The copies the download resolved by name (Google Drive's fallback), which may be another than the entry's.
            val found = mutableSetOf<String>()
            // Those of [found] not passed to [onCopiesFound], and the first failure of that delivery.
            val unrecorded = mutableSetOf<String>()
            var recordFailure: Throwable? = null
            val downloaded = try {
                if (entry != null) {
                    cloud.downloadListed(entry, part, onFound = { rev ->
                        found += rev
                        try {
                            onCopiesFound(setOf(rev))
                        } catch (e: CancellationException) {
                            unrecorded += rev
                            throw e
                        } catch (e: Throwable) {
                            // Held: thrown here, it would come back from the cloud layer as a CloudStorageException.
                            unrecorded += rev
                            val held = recordFailure
                            if (held == null) recordFailure = e else held.addSuppressed(e)
                        }
                    })
                } else {
                    cloud.download(cloudPathOf(name.fileName), part)
                }
            } catch (e: Throwable) {
                // Unwinding (a cancellation after the fallback found a copy, say): a copy found and not recorded is
                // recorded now, and what unwinds stays the throwable propagated.
                if (unrecorded.isNotEmpty()) {
                    try {
                        withContext(NonCancellable) { onCopiesFound(unrecorded.toSet()) }
                    } catch (reportFailure: Throwable) {
                        e.addSuppressed(reportFailure)
                    }
                }
                recordFailure?.let(e::addSuppressed)
                throw e
            }
            recordFailure?.let { throw it }
            if (downloaded is Result.Err) {
                // Best effort ([deleteBestEffort]): the download's own failure is returned. A partial file left behind
                // never passes for the whole file, which only a completed download is moved to; the next download of
                // the name overwrites it, and the next attempt's [pruneCache] removes it (no listed name ends in `.part`).
                deleteBestEffort(part)
                // A listed file is gone only once every copy of it this device knows of is absent — every listing entry
                // of the name, and for an unseen file of a left generation every revision recorded for it
                // ([Listing.revs]) — and its name finds nothing either (lookUpCopies): one copy can be gone (Google
                // Drive's id) while another of the same name and content is still there, which a lagging listing or
                // name lookup can miss. A file
                // downloaded by name (not listed) is asked by its name alone. A failed lookup is never a file gone. A
                // copy the download found by name is asked after too: it was there a moment ago.
                val revs = if (entry != null) listing.revs[name].orEmpty() + entry.rev + found else emptySet()
                val lookup = lookUpCopies(cloud, name.fileName, revs, "of generation ${name.generation}")
                if (lookup == CopyLookup.Gone) {
                    Log.info(TAG, "Sync: $name is listed but no longer exists")
                    return Fetched.Gone
                }
                // A copy the name lookup found is one more this device knows of, which a later listing and name lookup
                // can both miss: passed to [onCopiesFound] like one a fallback found — outside any cloud call, so a
                // failure of it surfaces as the local failure it is, and under [NonCancellable], so a cancellation
                // (waiting for a lock, say) does not lose it. One found through a revision asked is recorded already.
                if (lookup is CopyLookup.Present && lookup.foundRev != null) {
                    val foundRev = lookup.foundRev
                    withContext(NonCancellable) { onCopiesFound(setOf(foundRev)) }
                }
                Log.error(TAG, "Sync: download of $name failed: ${downloaded.exception.message}")
                return Fetched.Failed(downloaded)
            }
            // Complete: keep it under its name, for a later sync should this one not merge it. A revision left beside an
            // earlier copy goes first, so it can never pass for this copy's ([validCached]).
            val cached = cachedPath(name)
            FileIO.delete(revPath(name))
            SystemFileSystem.atomicMove(Path(part), Path(cached))
            setPhase(SyncPhase.MERGING)
            problem = try {
                unpackAndCheck(cached, plain, name)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A local failure (unpacking into [plain], or reading it back, failed — a full disk, say) is not the
                // cloud file's fault: a transient failure, as a local write failure during the download itself is. The
                // download is a valid gzip file, so it stays cached for the next sync.
                Log.error(TAG, "Sync: unpacking $name failed locally: ${e.message}")
                return Fetched.Failed(Result.Err(CloudDownloadNotSavedException("Unpacking a downloaded file failed: ${e.message}")))
            }
            if (problem.isEmpty()) {
                val verdict = TransportFiles.validate(plain, ValidationTarget.Transport(name))
                // A file of a newer transport schema is the cloud's own file, its header and hash checked: it stays
                // cached until an updated build merges it, rather than being downloaded again by every sync until then.
                if (verdict is TransportValidation.Corrupt || verdict is TransportValidation.Undetermined) evictCached(name)
                return when (verdict) {
                    TransportValidation.Valid -> Fetched.Valid(plain, TransportFiles.readCoverage(plain, name))
                    is TransportValidation.Corrupt -> {
                        Log.warn(TAG, "Cloud file $name is corrupt: ${verdict.reason}")
                        Fetched.Failed(Result.Err(CloudDataIncompatibleException("Cloud file is corrupt")))
                    }
                    is TransportValidation.Undetermined -> {
                        Log.warn(TAG, "Cloud file $name could not be validated: ${verdict.reason}")
                        Fetched.Failed(Result.Err(CloudDownloadNotSavedException("Cloud file could not be validated")))
                    }
                    // The copy downloaded: the listing entry's, or another of the same name a fallback by name found —
                    // kept beside the cached copy, which a later sync reports with it.
                    is TransportValidation.TooNew -> {
                        val rev = checkNotNull(downloaded.valueOrNull).rev
                        keepCachedRev(name, rev)
                        tooNew(verdict, rev)
                    }
                }
            }
            // Best effort ([deleteDbBestEffort]), as in [downloadAndValidate]: the second download, or the file found
            // corrupt, stands; the next unpack overwrites [plain].
            deleteDbBestEffort(plain)
            evictCached(name)
            Log.warn(TAG, "Cloud file $name failed its integrity check (attempt ${attempt + 1}): $problem")
        }
        return Fetched.Failed(Result.Err(CloudDataIncompatibleException("Cloud file is corrupt: $problem")))
    }

    /**
     * Step 4 of "Receiving": one [DatabaseMerger.mergeTransport] transaction that marks itself as a
     * merge (so the capture triggers record nothing), merges, drops the outbox entries the merge made
     * redundant ([OutboxPruneSql]), records what it merged, the whole [bases] in it among them, and marks the
     * search index as behind ([SYNC_STATE_INDEX_PENDING]) — then the post-commit steps (step 5).
     */
    private suspend fun mergeFolded(
        accumulator: String,
        merged: List<String>,
        cursorUpdates: Map<String, Long>,
        bases: List<BaseCoverage>,
        listing: Listing,
    ): Result<Unit> {
        val statements = buildList {
            addAll(MergeSql.transport)
            // Local changes the merge has overwritten or matched are not sent again.
            addAll(pruneStatements(accumulator, listing))
            for (name in merged.distinct()) {
                // Only names that parsed (lowercase hex, digits, '-' and '.') reach SQL.
                checkNotNull(TransportFileName.parse(name)) { "Malformed name" }
                add("INSERT OR IGNORE INTO main.sync_applied (name) VALUES ('$name')")
            }
            for ((device, seq) in cursorUpdates) {
                check(TransportFileName.isSyncId(device)) { "Malformed device" }
                add(
                    "INSERT INTO main.sync_cursor (device, seq) VALUES ('$device', $seq) " +
                        "ON CONFLICT(device) DO UPDATE SET seq = MAX(seq, excluded.seq)",
                )
            }
            if (bases.isNotEmpty()) add(evidenceStatement(bases))
        }
        return mergeTransportFile(accumulator, statements)
    }

    /** Records [bases] as merged ([MergedEvidence]), within the merge: what only a base brings has no name to look for later. */
    private fun evidenceStatement(bases: List<BaseCoverage>): String {
        val value = evidence().plus(bases).encode().replace("'", "''")
        return "INSERT INTO main.sync_state (key, value) VALUES ('$SYNC_STATE_KS_MERGED_EVIDENCE', '$value') " +
            "ON CONFLICT(key) DO UPDATE SET value = excluded.value"
    }

    /** [OutboxPruneSql] for the transport file at [path], given the body files [listing] shows. */
    private fun pruneStatements(path: String, listing: Listing): List<String> =
        OutboxPruneSql.statements(gone = BaseExporter.namedBodyFiles(path).mapNotNull(BodyFileName::parse).filter { it !in listing.bodyFiles || listing.isUnusable(it) })

    /** Merges the transport file at [path] of this device's generation with [statements], as a merge ([mergeFolded]). */
    private suspend fun mergeTransportFile(path: String, statements: List<String>): Result<Unit> {
        val merge = listOf("INSERT INTO main.sync_merging (flag) VALUES (1)") + statements +
            MARK_INDEX_PENDING_SQL + "DELETE FROM main.sync_merging"
        return mergeAndRefresh {
            DatabaseMerger.mergeTransport(localDbPath = localDbPath, transportPath = path, mergeStatements = merge)
        }
    }

    /**
     * Runs [merge] (a [DatabaseMerger] call, which writes through its own connection and whose
     * statements end with [MARK_INDEX_PENDING_SQL]) and the steps after its commit (step 5):
     * SQLDelight's listeners, then [finishIndexing]. A [KeryxException] (an unusable or too-new cloud
     * file, classified by the merger) is returned as is; anything else, including a post-commit
     * failure, is never the cloud's fault and is a transient [CloudStorageException].
     */
    private suspend fun mergeAndRefresh(merge: () -> Unit): Result<Unit> {
        setPhase(SyncPhase.MERGING)
        try {
            merge()
        } catch (e: KeryxException) {
            if (e is SchemaVersionException) {
                Log.warn(TAG, "Merge aborted: cloud version ${e.cloudVersion} is newer than ${e.localVersion}")
            } else {
                Log.warn(TAG, "Merge aborted: ${e.message}")
            }
            return Result.Err(e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // DatabaseMerger classifies an unusable cloud file itself; anything else is never the
            // cloud's fault.
            Log.error(TAG, "Merge failed", e)
            return Result.Err(CloudStorageException("Merge failed: ${e.message}"))
        }
        // Committed. Ids held outside the database are brought onto any re-key first, so a list query
        // that the notification below re-runs is never delivered to a holder (the feed list's delete
        // fallback, say) that still knows the old ids. The holders also read the published map at each
        // decision, so this order is a reinforcement, not the only guard.
        try {
            publishIdRemapsAfterCommit()
        } finally {
            // The merge wrote through its own connection, bypassing SQLDelight's listeners, so the UI is
            // told at once — whatever happens to the indexing after it, and even when the sync is
            // cancelled while publishing (waiting for the re-key map's lock, say): the changes are
            // committed, so they are always announced. The cancellation still propagates.
            driver.notifyListeners(*MERGED_TABLES)
        }
        return finishIndexing()
    }

    /**
     * Brings the ids held outside the database (the selection, the feed list's expansion, the local
     * settings) onto any canonical ids the committed merge moved tags or folders to. A failure is
     * logged, not returned: the merge is committed and the database is the source of truth — every
     * write resolves a stale id itself (tags.sq / folders.sq), the next merge publishes again, and the
     * next launch re-reads the table — so failing the sync for it would only report a fault that
     * leaves nothing wrong behind.
     */
    private suspend fun publishIdRemapsAfterCommit() {
        try {
            publishIdRemaps()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.warn(TAG, "Publishing tag/folder id re-keys failed; the next merge or launch catches up: ${e.message}")
        }
    }

    /**
     * Step 5's indexing: `indexMissing()` recomputes the search_text of the rows a merge registered in
     * `ks_search_pending` before it indexes anything, so they are indexed with their real text. Only
     * once it succeeds is [SYNC_STATE_INDEX_PENDING] cleared; a failure — never the cloud's fault —
     * leaves it for the next sync to retry. It stays, too, if it was set anew meanwhile — an opened article's body
     * ([fetchOpenedBody]) is stored beside a sync — or if a row is still pending: it has the value read before the indexing
     * only while nothing was stored since, as every marking changes it ([MARK_INDEX_PENDING_SQL]).
     */
    private suspend fun finishIndexing(): Result<Unit> {
        setPhase(SyncPhase.INDEXING)
        val mark = state(SYNC_STATE_INDEX_PENDING)
        try {
            indexMissing()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.error(TAG, "Indexing merged articles failed; the next sync retries it", e)
            return Result.Err(CloudStorageException("Indexing merged articles failed: ${e.message}"))
        }
        testHook?.invoke(SyncHookPoint.BEFORE_INDEX_MARK_CLEARED, "")
        if (mark != null) db.sync_stateQueries.deleteOnceNothingToIndex(SYNC_STATE_INDEX_PENDING, mark)
        return Result.Ok(Unit)
    }

    /**
     * [FtsManager.indexMissing], after which a search showing re-runs, as it does on an `articles` change, and finds the rows
     * indexed. So it does when the indexing failed or was cancelled: the transactions before that are committed.
     */
    private suspend fun indexMissing() {
        try {
            ftsManager.indexMissing()
        } finally {
            driver.notifyListeners("articles")
        }
    }

    /**
     * Step 6: names no longer listed leave `sync_applied` — except a name a known listed base ([known])
     * names explicitly, which `lacks` would otherwise take as missing and fetch that base for again.
     *
     * This device's own deltas stay until they are old by this device's own clock — at least [KS_DELTA_GRACE_MS] +
     * [KS_RECEIVE_STALE_MARGIN_MS] since the name's creation time, which this device's clock wrote, so no other device's
     * clock is involved (a clock set back, an age negative or small, only keeps the name longer) — **and** a known base
     * covers them by the latest server-side modification time a listing showed them with ([SYNC_STATE_KS_OWN_LISTED],
     * [ServerSeen.Listed]), which this step records for every own name in `sync_applied` the listing shows — as unknown
     * for good once a listing shows a copy whose time is unknown ([ServerSeen.ofCopies], [OwnListedRecord.merge]), so
     * that no vector implies it, as for step 2 once it is listed again; since a base naming it keeps it anyway, such a
     * name stays until the generation changes or the connection is cleared. That is the
     * server-time rule step 2's clone detection judges a listed file by, and a copy of the same file listed again later
     * has no later server time, so a delta a lagging listing hid for a while is never mistaken for a clone's duplicate
     * once it is listed again — whether or not this device's clock runs behind the server's. A name never listed
     * (sent and deleted between two syncs of a device that syncs less often than the grace period, say)
     * is judged by the device-time rules alone ([ServerSeen.Unlisted]), or it would stay in `sync_applied` for good.
     * A name leaving `sync_applied` leaves the record with it.
     *
     * In the same transaction, the departure copies of this device's generation ([SYNC_STATE_KS_DEPARTURE_COPIES]) drop
     * every file now settled ([settledDepartureNames]): in `sync_applied` — read before the stale names leave it, so a
     * merged name never comes back as unsettled once it has left — or covered by a known base this device has merged.
     * Nothing is lost by keeping a merged name longer: a receive before leaving skips a name `sync_applied` holds
     * ([leftFiles]). No copy is recorded while this runs: [receive] calls it once its downloads and merge are done, and
     * compaction's recording ([syncAttempt]) starts only after [receive] has returned; the record is read again inside
     * the transaction all the same.
     *
     * A delta whose name leaves `sync_applied` while no whole base known here holds its change ([deltasHeldByNone]), or none is
     * known to have folded it ([MergedEvidence]), is kept in [SYNC_STATE_KS_UNLISTED_DELTAS], until one is or it is
     * merged again (that very file: another copy of its number makes up for nothing; a listing can show it that lags behind its
     * deletion): it may only be missing from the listing, which
     * [changesAreLost] and [changesAreUnproven] ask the storage about by that name. A sync that changes none of this writes
     * nothing.
     */
    private fun dropUnlisted(listing: Listing, self: String, known: Collection<BaseCoverage>) {
        val listed = (listing.deltas.keys + listing.bases.keys + listing.segments.keys).mapTo(mutableSetOf()) { it.fileName }
        val namedByBases = known.flatMapTo(mutableSetOf()) { it.covered.keys }
        val now = clock.nowMillis()
        val applied = appliedNames()
        val before = loadOwnListed()
        val record = before.toMutableMap()
        for ((name, copies) in listing.copies) {
            if (name.device != self || name.fileName !in applied) continue
            val key = name.fileName
            record[key] = OwnListedRecord.merge(key in record, record[key], ServerSeen.ofCopies(copies))
        }
        val stale = applied.filter { name ->
            if (name in listed || name in namedByBases) return@filter false
            val parsed = TransportFileName.parse(name) ?: return@filter true
            parsed.kind == TransportFileKind.BASE || parsed.device != self ||
                ownDeltaPrunable(parsed, if (name in record) ServerSeen.Listed(record[name]) else ServerSeen.Unlisted, known, now)
        }.toSet()
        // Names no longer in `sync_applied` (leaving it now, or before) leave the record.
        record.keys.retainAll { it in applied && it !in stale }
        val generation = ownGeneration()
        fun settled(departure: TrailingReceiveRecord.DepartureCopies?): Set<String> =
            if (departure == null) emptySet() else settledDepartureNames(departure, listing, applied, known)
        fun storedDeparture() = generation?.let { g ->
            TrailingReceiveRecord.decodeDepartureCopies(state(SYNC_STATE_KS_DEPARTURE_COPIES))?.takeIf { it.generation == g }
        }
        val unlistedBefore = unlistedDeltas()
        val evidence = evidence()
        // Judged beside the names staying in `sync_applied`, which can be other copies of the same number.
        val heldByNone = deltasHeldByNone(applied + unlistedBefore, listing, known.filter(listing::isWhole))
        val unlisted = (unlistedBefore + stale).filterTo(mutableSetOf()) { name ->
            name in heldByNone || (name in stale || name !in applied) && name !in evidence.settled && evidence.bases.none { it.names(name) } &&
                TransportFileName.parse(name)?.kind == TransportFileKind.DELTA
        }
        val left = stale + unlistedBefore - unlisted
        if (stale.isEmpty() && record == before && unlisted == unlistedBefore && settled(storedDeparture()).isEmpty()) return
        db.transaction {
            val departure = storedDeparture()
            val settledNow = settled(departure)
            if (departure != null && settledNow.isNotEmpty()) {
                val pruned = TrailingReceiveRecord.DepartureCopies(
                    departure.generation,
                    departure.copies - settledNow,
                    departure.pending - settledNow,
                )
                setState(SYNC_STATE_KS_DEPARTURE_COPIES, TrailingReceiveRecord.encodeDepartureCopies(pruned))
            }
            stale.forEach { db.sync_bookkeepingQueries.deleteApplied(it) }
            if (unlisted != unlistedBefore) saveUnlistedDeltas(unlisted)
            if (left.any { it in evidence.settled }) saveEvidence(evidence.copy(settled = evidence.settled - left))
            saveOwnListed(record)
        }
    }

    /**
     * The names [departure] records that are settled, for [dropUnlisted] to drop: in [applied] (`sync_applied`, merged),
     * or a delta a known base ([known]) this device has merged (its name in [applied]) covers — by name ([BaseCoverage.covered]),
     * or, while [listing] shows it, as that listing shows it ([BaseCoverage.covers]), the rule [receive] decides which
     * deltas to fetch by. A delta only the vector of such a base implies while no listing shows it is kept: what decides it
     * is the device-time rule alone, and a lagging listing may be what hides it. A known base this device has not merged
     * (one compaction read only for its coverage) settles nothing here.
     */
    private fun settledDepartureNames(
        departure: TrailingReceiveRecord.DepartureCopies,
        listing: Listing,
        applied: Set<String>,
        known: Collection<BaseCoverage>,
    ): Set<String> {
        val merged = known.filter { it.name in applied }
        return (departure.copies.keys + departure.pending.keys).filterTo(mutableSetOf()) { name ->
            if (name in applied) return@filterTo true
            if (merged.any { name in it.covered }) return@filterTo true
            val parsed = TransportFileName.parse(name) ?: return@filterTo false
            parsed in listing.deltas && merged.any { it.covers(parsed, listing.seen(parsed)) }
        }
    }

    /**
     * Whether an unlisted delta of this device's own may leave `sync_applied` (see [dropUnlisted]): old by this device's
     * own clock, and covered by a known base as [seen] — [ServerSeen.Listed] at its recorded server time when a listing
     * has shown it ([OwnListedRecord]; with an unknown time no base covers it here: no vector implies it, and a name a
     * known base names never reaches this check — [dropUnlisted] keeps it), otherwise [ServerSeen.Unlisted], the
     * device-time rules alone.
     */
    private fun ownDeltaPrunable(name: TransportFileName, seen: ServerSeen, known: Collection<BaseCoverage>, now: Long): Boolean {
        if (now - name.createdAt < KS_DELTA_GRACE_MS + KS_RECEIVE_STALE_MARGIN_MS) return false
        return known.any { it.covers(name, seen) }
    }

    // ---- Step 4: sending ----

    /**
     * Whether what is to be sent includes what this device held when it joined, all of which is in the outbox
     * ([JoinQueueSql]), and so may be large.
     */
    private fun sendIsFull(): Boolean = db.sync_bookkeepingQueries.captureState().executeAsOne().full_pending == 1L

    /** The [files] a send uploaded, and whether they hold [all] there was to send. */
    private class Sent(val files: List<TransportFileName>, val all: Boolean)

    /**
     * "Sending": sends the outbox as it is now, in as many deltas as [sendLimits] makes of it — one, nearly always — each committed
     * before the next is built, so what an interruption leaves is only what has not been sent. A body too large for a delta
     * goes into a body file first ([BodyUploader]). Once all of it is sent, so is what a join queued. What a join queued may
     * be large, so [bulkTransferAllowed] is asked before each file of it. Returns what was sent: not [Sent.all] when a body kept
     * changing while it was uploaded, so that it and the rows after it are left to the next sync.
     */
    private suspend fun sendDeltas(
        cloud: CloudStorage,
        generation: String,
        listing: Listing,
        bulkTransferAllowed: suspend () -> Boolean,
    ): Result<Sent> {
        val sent = mutableListOf<TransportFileName>()
        val full = sendIsFull()
        val gate = SendGate(DeferralStage.FULL_SEND) { !full || bulkTransferAllowed() }
        val until = db.sync_bookkeepingQueries.lastOutboxSeq().executeAsOne().seq ?: 0L
        val usable = reusable(listing).toMutableSet()
        var uploads = 0
        // How much fits, one delta tells the next.
        var target = sendLimits.mostRowBytes
        while (db.sync_bookkeepingQueries.outboxNonEmptyUpTo(until).executeAsOne()) {
            currentCoroutineContext().ensureActive()
            gate.pass().valueOrElse { return it }
            // [usable] is what [listing] showed.
            if (!mayNameBodyFiles(listing.listedAt)) return Result.Err(bodyFilesTooOld())
            setPhase(SyncPhase.PREPARING)
            val meta = TransportMeta(generation, TransportFileKind.DELTA, deviceId(), lastSeq() + 1, clock.nowMillis())
            val plain = FileIO.join(tempDir, "ks-send.db")
            val (export, fitted) = buildDelta(plain, meta, usable, target).valueOrElse { return it } ?: break
            target = fitted
            if (export.bodiesNeeded.isNotEmpty()) {
                deleteDbBestEffort(plain)
                // More than once in a row only when a body changed while it was uploaded.
                if (uploads++ == MAX_BODY_UPLOADS_PER_DELTA) {
                    Log.warn(TAG, "Sync: the bodies to send keep changing; the next sync sends them")
                    return Result.Ok(Sent(sent, all = false))
                }
                setPhase(SyncPhase.UPLOADING)
                usable += bodyUploader.upload(cloud, export.bodiesNeeded, usable, sendLimits, gate).valueOrElse { return it }
                continue
            }
            uploads = 0
            val name = recordAndUpload(
                cloud, plain, meta, export.highWaterSeq, full,
                empty = export.rowCounts.values.all { it == 0L }, leftOut = export.leftOut, bodyFilesSeenAt = listing.listedAt,
            ).valueOrElse { return it }
            if (name != null) sent += name
        }
        if (full) db.sync_bookkeepingQueries.clearFullPending()
        return Result.Ok(Sent(sent, all = true))
    }

    /**
     * Writes the next delta to [plain], of as much of the outbox as fits [sendLimits]; `null` for an empty outbox. How much
     * that is, is estimated from the rows, about [firstTarget] bytes, and then judged by the file: one that came out too large
     * is built again of less. Returned with the bytes to begin the next with
     * ([SendLimits.next]).
     */
    private fun buildDelta(plain: String, meta: TransportMeta, usable: Set<BodyFileName>, firstTarget: Long): Result<Pair<DeltaExport, Long>?> {
        val limits = sendLimits
        var target = firstTarget
        try {
            while (true) {
                val export = DeltaExporter.exportDelta(localDbPath, plain, meta, DeltaScope(target, limits.inlineBody, usable)) ?: return Result.Ok(null)
                if (export.bodiesNeeded.isNotEmpty() || export.keys <= 1) return Result.Ok(export to target)
                val excess = limits.excessOf(plain, exact = target < limits.mostRowBytes)
                if (excess <= 1.0) return Result.Ok(export to limits.next(target, excess))
                target = minOf((target / excess * 0.8).toLong(), target / 4 * 3)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.error(TAG, "Building the delta failed", e)
            // Best effort ([deleteDbBestEffort]): the delta's own failure is returned. The next export deletes what is
            // left at [plain] first ([TransportFiles.createEmpty]).
            deleteDbBestEffort(plain)
            return Result.Err(CloudStorageException("Building the delta failed: ${e.message}"))
        }
    }

    /**
     * Once per generation, queues what an earlier build may have left unsent and nothing else would send: every feed
     * identity edge, since a joining device's full send left out those only its own fold had found. A receiver that has an
     * edge records nothing. A join of this build queues all of them by itself ([JoinQueueSql]).
     */
    private fun queueCatchUpOnce(generation: String) {
        if (state(SYNC_STATE_KS_CATCH_UP_QUEUED) == caughtUp(generation)) return
        db.transaction {
            if (!sendIsFull()) {
                driver.execute(null, "INSERT INTO sync_outbox (tbl, pk, pk2) SELECT 'feed_edges', a, b FROM ks_feed_edge", 0)
            }
            setState(SYNC_STATE_KS_CATCH_UP_QUEUED, caughtUp(generation))
        }
    }

    /** Adds [rows], left out of a file, to `ks_left_out`, inside the transaction that records the file. */
    private fun recordLeftOut(rows: List<DeltaExportSql.LeftOut>) {
        if (rows.isNotEmpty()) setState(SYNC_STATE_KS_LEFT_OUT, Json.encodeToString((leftOut() + rows).distinct()))
    }

    private fun leftOut(): List<DeltaExportSql.LeftOut> =
        state(SYNC_STATE_KS_LEFT_OUT)?.let { Json.decodeFromString<List<DeltaExportSql.LeftOut>>(it) }.orEmpty()

    /**
     * Queues the rows earlier sends left out ([DeltaExportSql.orphans]) whose feed and tag are here now: they arrive by any
     * route (a merge, a new subscription), and change nothing in the row itself, so no capture trigger queues it.
     */
    private fun queueLeftOut() {
        if (state(SYNC_STATE_KS_LEFT_OUT) == null) return
        db.transaction {
            val still = DeltaExportSql.orphans.flatMapTo(mutableSetOf()) { orphan ->
                driver.executeQuery(
                    null, orphan.keyQuery,
                    { cursor ->
                        QueryResult.Value(
                            buildList {
                                while (cursor.next().value) {
                                    add(DeltaExportSql.LeftOut(orphan.table, checkNotNull(cursor.getString(0)), checkNotNull(cursor.getString(1))))
                                }
                            },
                        )
                    },
                    0,
                ).value
            }
            val (waiting, back) = leftOut().partition { it in still }
            // One tag assignment stands for all ([DeltaExportSql.LeftOut.queueStatement]).
            back.distinctBy { if (it.table == "articles") it else it.table }.forEach { row ->
                driver.execute(null, row.queueStatement, 2) {
                    bindString(0, row.first)
                    bindString(1, row.second)
                }
            }
            if (waiting.isEmpty()) {
                deleteState(SYNC_STATE_KS_LEFT_OUT)
            } else {
                setState(SYNC_STATE_KS_LEFT_OUT, Json.encodeToString(waiting))
            }
        }
    }

    /** What `ks_catch_up_queued` holds once this device has caught up in [generation]: not after an earlier build joined it again. */
    private fun caughtUp(generation: String): String = "$generation|${state(SYNC_STATE_KS_DEVICE_ID)}"

    /**
     * Whether a file may still go up that names body files chosen at [since] ([KS_BODY_FILE_NAMED_WITHIN_MS]). Asked right
     * before each upload, since the process can have stood still at any point before it, for as long as the device slept. A
     * clock put right by a little meanwhile does not matter.
     */
    private fun mayNameBodyFiles(since: Long): Boolean = clock.nowMillis() - since in -MILLIS_PER_HOUR..KS_BODY_FILE_NAMED_WITHIN_MS

    private fun bodyFilesTooOld() = CloudStorageException("The sync stood still for too long; the body files to name may be gone")

    /** Whether the body file [entry] is young enough for something new to rely on it: far from being deleted as unused. */
    private fun isReusable(entry: CloudFileEntry): Boolean = entry.serverAgeMillis.let { it != null && it <= KS_BODY_FILE_REUSE_MS }

    /** The body files [entries] show, of several entries of one name the largest. */
    private fun bodyFilesIn(entries: List<CloudFileEntry>): Map<BodyFileName, CloudFileEntry> =
        entries.sortedBy { it.size }.mapNotNull { entry -> BodyFileName.parse(entry.name)?.let { it to entry } }.toMap()

    /** The files of [bodyFiles] something new may name as the place of a body whose text is at hand ([isReusable]): none [unusable]. */
    private fun reusable(bodyFiles: Map<BodyFileName, CloudFileEntry>, unusable: Set<BodyFileName>): Set<BodyFileName> =
        bodyFiles.filterValues(::isReusable).keys - unusable

    private fun reusable(listing: Listing): Set<BodyFileName> = reusable(listing.bodyFiles, listing.unusableBodies.keys + listing.damagedBodies)

    private fun sizes(bodyFiles: Map<BodyFileName, CloudFileEntry>): Map<BodyFileName, Long> = bodyFiles.mapValues { it.value.size }

    /**
     * Sends everything this device holds as the first base of [generation], which it has just joined (the first device's, a
     * reset's): the bodies into body files, then the articles in segments, and last the base itself, the directory that names
     * the segments and holds everything else — so no file names what is not in the cloud, and a stop before the last one
     * leaves no base at all. The next try, in yet another generation, takes over the body files. The rows are all from one
     * snapshot; a change made after it is in the outbox. The base covers its own delta `1` through its vector and is uploaded
     * even when empty, since a pointer must always name a generation that has a base.
     *
     * @param bulkTransferAllowed asked before each file but the last ([SendGate]).
     * @param placesAt when the places of the bodies not held here were looked up ([refreshBodyLocations]): too long ago, their
     *   files may be gone ([mayNameBodyFiles]).
     * @param bodiesSince if given, only body files made since then are named for the bodies held here (a reset's first try).
     */
    private suspend fun sendFirstBase(
        cloud: CloudStorage,
        generation: String,
        bulkTransferAllowed: suspend () -> Boolean,
        placesAt: Long,
        bodiesSince: Long? = null,
    ): Result<TransportFileName?> {
        val gate = SendGate(DeferralStage.RECEIVE, bulkTransferAllowed)
        setPhase(SyncPhase.PREPARING)
        val plain = FileIO.join(tempDir, "ks-send.db")
        val snapshotPath = FileIO.join(tempDir, "ks-first-base.db")
        val device = deviceId()
        val n = lastSeq() + 1
        val meta = TransportMeta(generation, TransportFileKind.BASE, device, n, clock.nowMillis())
        // From here on, the time since the base's creation is asked about ([uploadAndCommit]).
        if (!mayNameBodyFiles(placesAt)) return Result.Err(bodyFilesTooOld())
        // It is its device's first file (a join has just reset ks_last_seq): its own chain entry carries its
        // name without the hash, which its content decides, and a random UUID (TransportChain.ownEntry).
        check(n == 1L) { "A new generation's base must be its device's first file" }
        val vector = listOf(VectorHead(device, n, TransportChain.ownEntry(TransportChain.origin(device), meta.namePrefix, newId())))
        try {
            // Nothing is listed while this device knows of no place.
            val entries = if (db.sync_bookkeepingQueries.hasBodyLocations().executeAsOne()) {
                cloud.list("").valueOrElse { return it }
            } else {
                emptyList()
            }
            val listed = bodyFilesIn(entries)
            // Of a body not held here every place known is named, listed or not, unless it is wholly in files that are sure to stay:
            // a listing can miss a file, and an older one it shows can be about to go ([refreshBodyLocations]).
            val staying = reusable(listed, unusableBodiesIn(entries).keys)
            val usable = staying.filterTo(mutableSetOf()) { bodiesSince == null || it.createdAt >= bodiesSince }
            val bodies = bodyUploader.Run(cloud, usable, sendLimits, gate)
            sendHeldBodies(bodies).valueOrElse { return it }
            setPhase(SyncPhase.PREPARING)
            val snapshot = building(plain) { BaseExporter.snapshot(localDbPath, snapshotPath, meta, vector, bodies.usable, staying) }.valueOrElse { return it }
            sendLeftovers(bodies, snapshotPath).valueOrElse { return it }
            // Its rows are this device's own: a base that names one has nothing in it to receive.
            val parts = sendSegments(cloud, snapshotPath, meta, gate) { db.sync_bookkeepingQueries.insertApplied(it.fileName) }.valueOrElse { return it }
            setPhase(SyncPhase.PREPARING)
            building(plain) { BaseExporter.directory(snapshotPath, plain, meta, parts, sizes(listed) + bodies.uploaded) }.valueOrElse { return it }
            deleteDbBestEffort(snapshotPath)
            return recordAndUpload(cloud, plain, meta, snapshot.highWaterSeq, full = true, empty = false, leftOut = snapshot.leftOut).onOk {
                // A new generation's base: it carries all [queueCatchUpOnce] would queue.
                setState(SYNC_STATE_KS_CATCH_UP_QUEUED, caughtUp(generation))
            }
        } finally {
            // Best effort ([deleteDbBestEffort]): the send's own outcome stands. The next snapshot deletes what is left at
            // its path first ([TransportFiles.createEmpty]).
            deleteDbBestEffort(snapshotPath)
        }
    }

    /**
     * Hands every body held here to [bodies], those of visible articles first and the newest first, so that a device that
     * fetches only those needs few files.
     */
    private suspend fun sendHeldBodies(bodies: BodyUploader.Run): Result<Unit> {
        setPhase(SyncPhase.UPLOADING)
        for (visible in listOf(articleVisibleSql(), "NOT ${articleVisibleSql()}")) {
            var before = Long.MAX_VALUE
            while (true) {
                currentCoroutineContext().ensureActive()
                val page = driver.executeQuery(
                    null,
                    "SELECT rowid, id, body_hash, LENGTH(CAST(COALESCE(content, summary) AS BLOB)) FROM articles " +
                        "WHERE rowid < ? AND held_body_hash = body_hash AND (content IS NOT NULL OR summary IS NOT NULL) AND $visible " +
                        "ORDER BY rowid DESC LIMIT $BODY_PAGE",
                    { cursor ->
                        QueryResult.Value(
                            buildList {
                                while (cursor.next().value) {
                                    add(cursor.getLong(0)!! to NeededBody(cursor.getString(1)!!, cursor.getString(2)!!, cursor.getLong(3) ?: 0L))
                                }
                            },
                        )
                    },
                    1,
                ) { bindLong(0, before) }.value
                bodies.add(page.map { it.second }).valueOrElse { return it }
                before = page.lastOrNull()?.first ?: break
            }
        }
        return bodies.flush()
    }

    /**
     * Uploads the texts the snapshot keeps beside — changed or added while a first base's others went up, or carried by the
     * deltas of a fold —, those already in a file of [bodies] excepted, and records their places in it.
     */
    private suspend fun sendLeftovers(bodies: BodyUploader.Run, snapshotPath: String): Result<Unit> {
        val leftovers = building(snapshotPath) { BaseExporter.leftovers(snapshotPath) }.valueOrElse { return it }
        if (leftovers.isEmpty()) return Result.Ok(Unit)
        for (some in leftovers.inParts { (_, size) -> size }) {
            currentCoroutineContext().ensureActive()
            val texts = building(snapshotPath) { BaseExporter.readLeftovers(snapshotPath, some.map { it.first }) }.valueOrElse { return it }
            // Its article is made to name what it holds by the next try ([BodyUploader]).
            if (texts.any { !it.matches }) return Result.Err(CloudStorageException("An article does not hold the body it names"))
            bodies.addStored(texts).valueOrElse { return it }
        }
        bodies.flush().valueOrElse { return it }
        return building(snapshotPath) { BaseExporter.placeLeftovers(snapshotPath, localDbPath, bodies.usable) }
    }

    /**
     * Cuts the articles of the snapshot into segments of at most [sendLimits] for the base of [base], uploads them, and
     * returns them; [gate] is asked before each, and [onUploaded] gets each once it is in the cloud.
     */
    private suspend fun sendSegments(
        cloud: CloudStorage,
        snapshotPath: String,
        base: TransportMeta,
        gate: SendGate,
        onUploaded: (TransportFileName) -> Unit = {},
    ): Result<List<BasePart>> {
        val meta = base.copy(kind = TransportFileKind.SEGMENT)
        val plain = FileIO.join(tempDir, "ks-segment.db")
        val gz = "$plain.gz"
        val limits = sendLimits
        val parts = mutableListOf<BasePart>()
        var after: String? = null
        // How much fits, one segment tells the next.
        var target = limits.mostRowBytes
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                gate.pass().valueOrElse { return it }
                setPhase(SyncPhase.PREPARING)
                val export = building(plain) { BaseExporter.segment(snapshotPath, plain, meta, after, target) }.valueOrElse { return it } ?: break
                val excess = building(plain) {
                    Gzip.compressFile(plain, gz)
                    maxOf(fileSize(plain).toDouble() / limits.unpacked, fileSize(gz).toDouble() / limits.packed)
                }.valueOrElse { return it }
                if (excess > 1.0 && export.rows > 1) {
                    target = minOf((target / excess * 0.8).toLong(), target / 4 * 3)
                    continue
                }
                // One article alone. A base naming a segment no device takes would keep every device from joining.
                if (fileSize(plain) > maxSegmentBytes || fileSize(gz) > SyncFileLimits.WHOLE.packed) {
                    Log.error(TAG, "Sync: a segment to send is ${fileSize(plain)} bytes, ${fileSize(gz)} packed, more than a device accepts")
                    return Result.Err(SegmentTooLargeException())
                }
                val name = building(plain) {
                    meta.fileName(checkNotNull(ContentDigest.sha256File(plain)) { "The segment cannot be read" })
                }.valueOrElse { return it }
                setPhase(SyncPhase.UPLOADING)
                testHook?.invoke(SyncHookPoint.BEFORE_SEGMENT_UPLOAD, name.fileName)
                cloud.createOnce(name.fileName, gz).valueOrElse { return it }
                testHook?.invoke(SyncHookPoint.AFTER_SEGMENT_UPLOAD, name.fileName)
                onUploaded(name)
                target = limits.next(target, excess)
                parts += BasePart(name, fileSize(gz), export.rows)
                after = export.lastId
            }
            return Result.Ok(parts)
        } finally {
            deleteDbBestEffort(plain)
            deleteBestEffort(gz)
        }
    }

    /** What [build] returns; a failure of it is logged, and what it leaves at [path] deleted. */
    private fun <T> building(path: String, build: () -> T): Result<T> = try {
        Result.Ok(build())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Log.error(TAG, "Building the base failed", e)
        deleteDbBestEffort(path)
        Result.Err(CloudStorageException("Building the base failed: ${e.message}"))
    }

    /**
     * Steps 2–4 of "Sending" for the file at [plain]: name it by its hash (computed on the exporter's
     * own output, which is never opened for writing again), save it compressed in the data directory
     * and record `ks_attempt`, upload, commit. A file with no rows is not uploaded: what it covered is
     * committed at once.
     *
     * @param leftOut what the file leaves out ([recordLeftOut]), recorded no later than its outbox entries go.
     * @param bodyFilesSeenAt when the listing was made that showed the body files the file names, if before the file was begun.
     */
    private suspend fun recordAndUpload(
        cloud: CloudStorage,
        plain: String,
        meta: TransportMeta,
        highWaterSeq: Long?,
        full: Boolean,
        empty: Boolean,
        leftOut: List<DeltaExportSql.LeftOut>,
        bodyFilesSeenAt: Long = meta.createdAt,
    ): Result<TransportFileName?> {
        testHook?.invoke(SyncHookPoint.BEFORE_SEND_RECORD, "")
        if (empty) {
            // Best effort ([deleteDbBestEffort]), as the removal below: the commit goes ahead. The next export deletes what
            // is left at [plain] first ([TransportFiles.createEmpty]).
            deleteDbBestEffort(plain)
            db.transaction {
                highWaterSeq?.let { db.sync_bookkeepingQueries.deleteOutboxUpTo(it) }
                recordLeftOut(leftOut)
            }
            return Result.Ok(null)
        }
        val pending = pendingPath(meta.number)
        if (fileSize(plain) > maxSendBytes) {
            Log.error(TAG, "Sync: the file to send is ${fileSize(plain)} bytes, more than the $maxSendBytes a device accepts")
            deleteDbBestEffort(plain)
            return Result.Err(CloudStorageException("The sync data to send is larger than $maxSendBytes bytes"))
        }
        var coverage: BaseCoverage? = null
        val name = try {
            val hash = checkNotNull(ContentDigest.sha256File(plain)) { "The file to send cannot be read" }.lowercase()
            val name = meta.fileName(hash)
            if (meta.kind == TransportFileKind.BASE) coverage = TransportFiles.readCoverage(plain, name)
            Gzip.compressFile(plain, pending)
            name
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.error(TAG, "Preparing the send failed", e)
            deleteBestEffort(pending)
            return Result.Err(CloudStorageException("Preparing the send failed: ${e.message}"))
        } finally {
            // Best effort ([deleteDbBestEffort]), as the removal above: the send's own outcome stands. A saved file
            // left behind is never uploaded, since only a recorded send is, and the next send of the same number
            // overwrites it, or the next sync's sweep removes it ([sweepPendingFiles]); the next export deletes what
            // is left at [plain] first ([TransportFiles.createEmpty]).
            deleteDbBestEffort(plain)
        }
        if (fileSize(pending) > maxSendBytes) {
            Log.error(TAG, "Sync: the packed file to send is ${fileSize(pending)} bytes, more than the $maxSendBytes a device accepts")
            deleteBestEffort(pending)
            return Result.Err(CloudStorageException("The sync data to send is larger than $maxSendBytes bytes"))
        }
        // Only now: a base refused above is not sent at all.
        coverage?.let { saveBases(loadBases().values + it) }
        val attempt = SendAttempt(meta.number, name, highWaterSeq, full, bodyFilesSeenAt)
        db.transaction {
            setState(SYNC_STATE_KS_ATTEMPT, attempt.encode())
            recordLeftOut(leftOut)
        }
        setPhase(SyncPhase.UPLOADING)
        uploadAndCommit(cloud, attempt, pending).valueOrElse { return it }
        return Result.Ok(name)
    }

    /**
     * Steps 3–4 of "Sending": uploads [pending] under [attempt]'s name and commits what it covered. A failure leaves
     * everything as it was — the outbox, `ks_last_seq`, `sync_applied`, the cursor and `ks_attempt` — so the next sync
     * sends the same file again (step 0) — or, once it is too old for that, a new one, as is the case when the body files it
     * names may be gone by now ([mayNameBodyFiles]): judged by when they were listed ([SendAttempt.bodyFilesSeenAt]) and by
     * the file's creation, before the upload and again after it, which can stand still itself (waiting out a rate limit, a
     * device asleep). What went up then is merged by the others, but not taken for sent here.
     */
    private suspend fun uploadAndCommit(
        cloud: CloudStorage,
        attempt: SendAttempt,
        pending: String,
    ): Result<Unit> {
        val name = attempt.name.fileName
        testHook?.invoke(SyncHookPoint.BEFORE_SEND_UPLOAD, name)
        if (!mayNameBodyFiles(attempt.bodyFilesSeenAt) || !mayNameBodyFiles(attempt.name.createdAt)) return Result.Err(bodyFilesTooOld())
        cloud.createOnce(name, pending).valueOrElse { return it }
        if (!mayNameBodyFiles(attempt.bodyFilesSeenAt) || !mayNameBodyFiles(attempt.name.createdAt)) return Result.Err(bodyFilesTooOld())
        testHook?.invoke(SyncHookPoint.AFTER_SEND_UPLOAD, name)
        db.transaction {
            attempt.highWaterSeq?.let { db.sync_bookkeepingQueries.deleteOutboxUpTo(it) }
            setState(SYNC_STATE_KS_LAST_SEQ, attempt.number.toString())
            db.sync_bookkeepingQueries.insertApplied(name)
            addOwnWritten(name)
            db.sync_bookkeepingQueries.upsertCursor(attempt.name.device, attempt.number)
            // Of the deltas after a join only the last does ([sendDeltas]).
            if (attempt.name.kind == TransportFileKind.BASE) {
                db.sync_bookkeepingQueries.clearFullPending()
                saveEvidence(evidence().plus(listOfNotNull(loadBases()[name])))
            }
            deleteState(SYNC_STATE_KS_ATTEMPT)
        }
        testHook?.invoke(SyncHookPoint.AFTER_SEND_COMMIT, name)
        FileIO.delete(pending)
        return Result.Ok(Unit)
    }

    // ---- Step 5: folding and garbage collection ----

    /**
     * "Bases and Garbage Collection". Folding is skipped unless [compactionAllowed]; a transient
     * failure is logged and left to a later sync (nothing waits for a fold), while a corrupt or too-new
     * input is reported like any other cloud file.
     *
     * [onCopiesFound] gets, per file its downloads fetch, the revision of each copy a download resolves by name, and of
     * the copy a failed download's lookup by name finds ([fetch], [fetchDeltas]) — for the departure copies of this
     * device's own generation ([syncAttempt]). A failure of it is swallowed here like any other; the caller holds and rethrows it.
     */
    private suspend fun compact(
        cloud: CloudStorage,
        generation: String,
        listing: Listing,
        downloads: Downloads,
        onCopiesFound: suspend (name: TransportFileName, revs: Set<String>) -> Unit = { _, _ -> },
    ): Result<Unit> {
        if (!compactionAllowed()) return Result.Ok(Unit)
        val outcome = try {
            compactUnchecked(cloud, generation, listing, downloads, onCopiesFound)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.error(TAG, "Folding failed", e)
            Result.Ok(Unit)
        }
        return when (outcome) {
            is Result.Err -> when (outcome.exception) {
                is CloudDataIncompatibleException, is SchemaVersionException -> outcome
                else -> {
                    Log.warn(TAG, "Folding skipped: ${outcome.exception.message}")
                    Result.Ok(Unit)
                }
            }
            is Result.Ok -> outcome
        }
    }

    private suspend fun compactUnchecked(
        cloud: CloudStorage,
        generation: String,
        listing: Listing,
        downloads: Downloads,
        onCopiesFound: suspend (name: TransportFileName, revs: Set<String>) -> Unit,
    ): Result<Unit> {
        val self = deviceId()
        val cache = loadBases().toMutableMap()
        // A base of an earlier format sent into this generation by an earlier build is no fold's input, no dominance's
        // party and no garbage collection's reason or victim: its vector has no chain ([TransportFiles.fold] refuses
        // it), so it would never be dominated, and every fold would stop on it. It is received by name ([asMet]); the
        // deltas it names stay uncovered here, so the next fold takes them in.
        fun listedAll() = listing.bases.keys.mapNotNull { cache[it.fileName] }.filterNot { it.earlierFormat || it.nameOnly }
        // Nor is one while a segment it names is not listed as it was uploaded: what it covers is not all there.
        fun listedKnown() = listedAll().filter(listing::isWhole)
        fun nonDominated(bases: List<BaseCoverage>) = bases.filter { b -> bases.none { it.dominates(b, listing::seen) } }
        fun uncovered(bases: List<BaseCoverage>) = listing.deltaNames.filter { d -> bases.none { it.covers(d, listing.seen(d)) } }
        fun thresholdMet(bases: List<BaseCoverage>): Boolean {
            val pending = uncovered(bases)
            if (pending.isEmpty()) return false
            if (pending.size >= KS_COMPACT_MIN_DELTAS) return true
            // A fold costs what the deltas hold, not what the base does: its segments and body files stay as they are.
            return listing.bases.isEmpty() || pending.sumOf { listing.deltas[it]?.size ?: 0L } >= foldLimits.due
        }

        if (tooLargeToFold != generation && thresholdMet(listedKnown())) {
            // Bases this device has never looked at may already cover those deltas.
            for (name in listing.bases.keys.filter { it.fileName !in cache }.sortedBy { it.fileName }) {
                currentCoroutineContext().ensureActive()
                // The network may stop allowing folding mid-way: stop the whole compaction, as [compact] does.
                if (!compactionAllowed()) return Result.Ok(Unit)
                // Gone meanwhile (garbage-collected by another device): nothing to learn from it.
                cache[name.fileName] = fetch(cloud, name, listing, downloads, onCopiesFound = { onCopiesFound(name, it) })
                    .valueOrElse { return it } ?: continue
            }
            saveBases(cache.values.filter { b -> listing.bases.keys.any { it.fileName == b.name } })
            if (thresholdMet(listedKnown())) {
                val listedHeads = listedKnown().flatMapTo(mutableSetOf()) { it.heads }
                val inputs = nonDominated(listedKnown())
                val built = buildBase(cloud, generation, self, inputs, listedHeads, listing, downloads, onCopiesFound)
                    .valueOrElse { return it }
                if (built != null) {
                    cache[built.first.name] = built.first
                    listing.bases[built.first.fileName] = built.second
                    val evidence = evidence()
                    val folded = evidence.folded(built.first, inputs.mapTo(mutableSetOf()) { it.name }, mergedDeltas())
                    if (folded != evidence) saveEvidence(folded)
                    saveBases(cache.values.filter { b -> listing.bases.keys.any { it.fileName == b.name } })
                }
            }
        }
        collectGarbage(cloud, listing, listedAll())
        return collectUnnamed(cloud, listing, downloads, onCopiesFound)
    }

    /**
     * Folds [inputBases] and the listed deltas none of them covers — as many as [foldLimits] takes at once — into a new base,
     * **never from the local database**, whose merge may have skipped rows, and uploads it: the texts the deltas carry go
     * into body files, their articles into new segments, and last the base itself, the directory. The segments and body files
     * of [inputBases] are taken over by name, neither downloaded nor uploaded — only small segments, once there are enough
     * ([KS_SMALL_SEGMENTS]), are read and made one with the new ones, or every segment, once most of their rows have been
     * replaced since ([KS_REWRITE_ROWS_FACTOR]; [SYNC_STATE_KS_REWRITTEN_ROWS] keeps a device holding fewer articles than
     * the cloud from doing so at every fold). A stop on the way leaves files no base names; the body
     * files among them the next fold finds again. Returns the new base's coverage and listing entry, or `null` when it would
     * add nothing or [compactionAllowed] stops allowing the fold before an input's download or an upload.
     * [onCopiesFound]: see [compact].
     */
    private suspend fun buildBase(
        cloud: CloudStorage,
        generation: String,
        self: String,
        inputBases: List<BaseCoverage>,
        listedHeads: Set<VectorHead>,
        listing: Listing,
        downloads: Downloads,
        onCopiesFound: suspend (name: TransportFileName, revs: Set<String>) -> Unit,
    ): Result<Pair<BaseCoverage, CloudFileEntry>?> {
        val inputDeltas = foldInput(listing.deltaNames.filter { d -> inputBases.none { it.covers(d, listing.seen(d)) } }, listing)
        if (inputDeltas.isEmpty()) return Result.Ok(null)
        // The base is dated by the server's time of this listing, so whether its vector implies a delta compares two
        // server times (the delta's listed modification time against this one), never the writing device's clock —
        // but never later than this device's clock: an earlier build reads the cutoff against the deltas' creation
        // times alone, and a date past this device's time would let it imply more than the base would by that time.
        val serverNow = listing.serverNow?.takeIf { it >= 0 } ?: run {
            Log.warn(TAG, "Folding skipped: the listing carries no server time")
            return Result.Ok(null)
        }
        val createdAt = minOf(clock.nowMillis(), serverNow).takeIf { it >= 0 } ?: run {
            Log.warn(TAG, "Folding skipped: the device's clock is before 1970")
            return Result.Ok(null)
        }
        val number = (listing.bases.keys.filter { it.device == self }.maxOfOrNull { it.number } ?: 0L) + 1
        val accumulator = FileIO.join(tempDir, "ks-base.db")
        val directory = FileIO.join(tempDir, "ks-base-directory.db")
        val gz = "$directory.gz"
        try {
            setPhase(SyncPhase.PREPARING)
            // The name carries the same creation time, and finalizeBase derives the impliable cutoff from it.
            val meta = TransportMeta(generation, TransportFileKind.BASE, self, number, createdAt)
            TransportFiles.createEmpty(accumulator, meta)
            // Each covered delta carries its creation time into ks_covered (TransportFiles.fold).
            for (name in inputBases.map { it.fileName }) {
                currentCoroutineContext().ensureActive()
                // The network may stop allowing a fold midway (a switch to a metered network): stop
                // before the next download rather than finish a fold the policy no longer allows.
                if (!compactionAllowed()) return Result.Ok(null)
                // An input gone meanwhile leaves the base incomplete: build it on a later sync.
                fetch(cloud, name, listing, downloads, onCopiesFound = { onCopiesFound(name, it) })
                    .valueOrElse { return it } ?: return Result.Ok(null)
                setPhase(SyncPhase.PREPARING)
                TransportFiles.fold(accumulator, checkNotNull(downloads.pathFor(name)), name, extendVector = false)
            }
            // The deltas are downloaded several at a time; once the network stops allowing the fold,
            // no further download starts (those already running finish). A delta gone meanwhile or
            // never started leaves the base incomplete: build it on a later sync.
            val deltas = fetchDeltas(cloud, inputDeltas, listing, downloads, mayStart = { compactionAllowed() }, onCopiesFound = onCopiesFound)
                .valueOrElse { return it }
            if (deltas.any { (_, coverage) -> coverage == null }) return Result.Ok(null)
            setPhase(SyncPhase.PREPARING)
            for ((name, _) in deltas) {
                currentCoroutineContext().ensureActive()
                TransportFiles.fold(accumulator, checkNotNull(downloads.pathFor(name)), name, extendVector = false)
            }
            val lost = lostBodyFiles(cloud, inputBases, listing)
            val rewrite = (lost - bodyFilesReplaced()).isNotEmpty() || BaseExporter.partRows(accumulator) > KS_REWRITE_ROWS_FACTOR *
                maxOf(db.articlesQueries.countArticles().executeAsOne(), state(SYNC_STATE_KS_REWRITTEN_ROWS)?.toLongOrNull() ?: 0L)
            val merged = if (rewrite) segmentsOf(inputBases) else smallSegments(inputBases, listing)
            // Some at a time, each removed once folded: a rewrite reads every segment there is.
            for (names in merged.chunked(KS_DOWNLOAD_CONCURRENCY)) {
                val fetched = fetchDeltas(cloud, names, listing, downloads, mayStart = { compactionAllowed() }, onCopiesFound = onCopiesFound)
                    .valueOrElse { return it }
                if (fetched.any { (_, coverage) -> coverage == null }) return Result.Ok(null)
                setPhase(SyncPhase.PREPARING)
                for (name in names) {
                    currentCoroutineContext().ensureActive()
                    TransportFiles.fold(accumulator, checkNotNull(downloads.pathFor(name)), name, extendVector = false)
                    downloads.discard(name)
                }
            }
            // Every delta this listing shows (or this sync sent), with its server-side time; a name an input base
            // carries that is in neither is unlisted.
            TransportFiles.finalizeBase(
                accumulator,
                listing.deltaNames.associate { d -> d.fileName to (listing.seen(d) as? ServerSeen.Listed)?.modified },
                listedHeads,
            )
            if (!compactionAllowed()) return Result.Ok(null)
            building(accumulator) { BaseExporter.snapshotOfFold(accumulator, merged) }.valueOrElse { return it }
            val unread = mutableSetOf<TransportFileName>()
            val bodies = if (rewrite) {
                moveBodies(cloud, accumulator, listing, inputBases, lost, downloads, unread, onCopiesFound).valueOrElse { return it } ?: return Result.Ok(null)
            } else {
                bodyUploader.Run(cloud, reusable(listing), sendLimits, foldGate)
            }
            setPhase(SyncPhase.UPLOADING)
            sendLeftovers(bodies, accumulator).valueOrElse { return it }
            if (rewrite) building(accumulator) { BaseExporter.dropUnusedBodyFiles(accumulator) }.valueOrElse { return it }
            if (!compactionAllowed()) return Result.Ok(null)
            val parts = sendSegments(cloud, accumulator, meta, foldGate).valueOrElse {
                if (it.exception is SegmentTooLargeException) tooLargeToFold = generation
                return it
            }
            setPhase(SyncPhase.PREPARING)
            building(directory) { BaseExporter.directory(accumulator, directory, meta, parts, sizes(listing.bodyFiles) + bodies.uploaded) }
                .valueOrElse { return it }
            Gzip.compressFile(directory, gz)
            // Not an error: the deltas and bases it would have replaced stay, so every device still receives everything.
            if (maxOf(fileSize(directory), fileSize(gz)) > maxSendBytes) {
                Log.warn(TAG, "Folding skipped: the new base is ${fileSize(directory)} bytes, more than the $maxSendBytes a device accepts")
                tooLargeToFold = generation
                return Result.Ok(null)
            }
            val hash = checkNotNull(ContentDigest.sha256File(directory)) { "The new base cannot be read" }.lowercase()
            val name = meta.fileName(hash)
            val coverage = TransportFiles.readCoverage(directory, name)
            val size = fileSize(gz)
            currentCoroutineContext().ensureActive()
            if (!compactionAllowed()) return Result.Ok(null)
            setPhase(SyncPhase.UPLOADING)
            testHook?.invoke(SyncHookPoint.BEFORE_BASE_UPLOAD, name.fileName)
            // The bodies the deltas carried are in files nothing in the cloud names yet.
            if (!mayNameBodyFiles(listing.listedAt)) return Result.Err(bodyFilesTooOld())
            // Not asked again after the upload, unlike a send ([uploadAndCommit]): the texts are still in the deltas, and no
            // device deletes one on the account of a base whose body files are not all listed ([Listing.hasBodies]).
            when (val created = cloud.create(cloudPathOf(name.fileName), gz)) {
                is Result.Ok -> Unit
                // Taken as "already there" (the same name is the same content) without a lookup, unlike a send's
                // conflict ([uploadAndCommit]): a storage may answer a conflict having written nothing, but no change
                // is dropped on the base's account without confirming it. The only deletion it allows is garbage
                // collection's, and [collectGarbage] looks the covering base up (`metadata`) before deleting anything
                // it dominates or covers; a base that is not there is retried by a later fold.
                is Result.Err -> if (created.exception !is SyncConflictException) return created
            }
            if (rewrite) {
                db.transaction {
                    setState(SYNC_STATE_KS_REWRITTEN_ROWS, parts.sumOf { it.rows }.toString())
                    setState(SYNC_STATE_KS_LOST_BODY_FILES, lost.joinToString(",") { it.fileName })
                    // The new base names what this found, so there is no more in it either.
                    val searched = listing.deltas.keys + listing.bases.keys + name - unread
                    setState(
                        SYNC_STATE_KS_LOST_BODIES_SEARCHED,
                        BodySearch(searched.mapTo(mutableSetOf()) { it.fileName }, unread.mapTo(mutableSetOf()) { it.fileName }).encode(),
                    )
                }
            }
            Log.info(TAG, "Folded ${inputDeltas.size} deltas into base $name${if (rewrite) ", its segments written anew" else ""}")
            return Result.Ok(coverage to CloudFileEntry(name.fileName, "", size))
        } finally {
            // Best effort ([deleteDbBestEffort]): the fold's own outcome stands. The next fold's creation deletes what
            // is left at [accumulator] and [directory] first ([TransportFiles.createEmpty]), and its compression overwrites [gz].
            deleteDbBestEffort(accumulator)
            deleteDbBestEffort(directory)
            deleteBestEffort(gz)
        }
    }

    /** The lost body files whose bodies this device has put into others ([SYNC_STATE_KS_LOST_BODY_FILES]). */
    private fun bodyFilesReplaced(): Set<BodyFileName> =
        if (bodySearch() == null) emptySet() else state(SYNC_STATE_KS_LOST_BODY_FILES).orEmpty().split(',').mapNotNullTo(mutableSetOf(), BodyFileName::parse)

    /** What was looked through for the texts of [bodyFilesReplaced]. */
    private fun bodySearch(): BodySearch? = BodySearch.decode(state(SYNC_STATE_KS_LOST_BODIES_SEARCHED))

    /** The body files [bases] name that are gone: not listed and not found by name, listed with another size, or marked unusable. */
    private suspend fun lostBodyFiles(cloud: CloudStorage, bases: List<BaseCoverage>, listing: Listing): Set<BodyFileName> {
        val replaced = bodyFilesReplaced()
        return bases.flatMap { it.bodyFiles.entries }.mapNotNullTo(mutableSetOf()) { (name, size) ->
            currentCoroutineContext().ensureActive()
            val file = BodyFileName.parse(name) ?: return@mapNotNullTo null
            val listed = listing.bodyFiles[file]
            val gone = when {
                listing.isUnusable(file) -> true
                listed != null -> size > 0 && listed.size != size
                // Not asked about again: it matters no more, as long as no listing shows it.
                file in replaced -> true
                else -> cloud.metadata(cloudPathOf(name)).let { it is Result.Ok && it.value == null }
            }
            file.takeIf { gone }
        }
    }

    /**
     * For a fold that writes every segment anew, the snapshot of its articles being at [snapshotPath]: puts what is in use of
     * a body file into others where that is little ([KS_REPACK_FRACTION]), and the bodies of the files [lost], as far as this
     * device holds them, a listed delta carries them, or a listed base that is no input of the fold ([inputBases]) says in which
     * other file they are: another device may have moved a text out of that one into the one now lost. A delta can say so as
     * well, and can be the only one to. What is in use is judged by the articles of the cloud alone, never by the local database. A body
     * that cannot be had stays where it is said to be; [unread] gets the deltas and bases that
     * could not be looked through ([BodySearch]). Returns what the rest of the fold's bodies are to be sent with, or
     * `null` when [compactionAllowed] stops allowing the fold.
     */
    private suspend fun moveBodies(
        cloud: CloudStorage,
        snapshotPath: String,
        listing: Listing,
        inputBases: List<BaseCoverage>,
        lost: Set<BodyFileName>,
        downloads: Downloads,
        unread: MutableSet<TransportFileName>,
        onCopiesFound: suspend (name: TransportFileName, revs: Set<String>) -> Unit,
    ): Result<BodyUploader.Run?> {
        val moves = building(snapshotPath) { BaseExporter.chooseBodies(snapshotPath, listing.bodyFiles.keys - lost, lost) }
            .valueOrElse { return it }
        val bodies = bodyUploader.Run(cloud, reusable(listing) - moves.sparse.keys - lost, sendLimits, foldGate)
        for ((file, hashes) in moves.sparse) {
            currentCoroutineContext().ensureActive()
            if (!compactionAllowed()) return Result.Ok(null)
            setPhase(SyncPhase.DOWNLOADING)
            bodyFetcher.read(cloud, file, listing.bodyFiles.getValue(file), hashes, bodies::addStored).valueOrElse { return it }
        }
        for (some in moves.lost.chunked(HASHES_AT_ONCE)) bodies.add(held(some)).valueOrElse { return it }
        // What this device does not hold, a delta can still carry: none goes while a base that covers it lacks a body file.
        var missing = bodies.missing(moves.lost)
        for (names in listing.deltas.keys.sortedBy { it.fileName }.chunked(KS_DOWNLOAD_CONCURRENCY)) {
            if (missing.isEmpty()) break
            // One not started is not one gone: it may hold what is missing, and this fold's record says it was looked through.
            var stopped = false
            val fetched = fetchDeltas(
                cloud, names, listing, downloads, mayStart = { compactionAllowed().also { if (!it) stopped = true } }, onCopiesFound = onCopiesFound,
            ).valueOrElse { return it }
            if (stopped) return Result.Ok(null)
            for ((name, coverage) in fetched) {
                if (coverage == null) continue
                if (coverage.earlierFormat) {
                    unread += name
                    continue
                }
                val path = checkNotNull(downloads.pathFor(name))
                bodies.addStored(building(snapshotPath) { BaseExporter.carriedBodies(path, missing) }.valueOrElse { return it }.filter { it.matches })
                    .valueOrElse { return it }
                // One covered by the base this device joined from was never merged here, so what it knows may be new.
                if (mergeTransportFile(path, listOf(MergeSql.recordBodyLocations)) is Result.Err) unread += name
                downloads.discard(name)
            }
            missing = bodies.missing(missing)
        }
        if (missing.isNotEmpty()) {
            val inputs = inputBases.mapTo(mutableSetOf()) { it.name }
            val others = listing.bases.keys.filter { it.fileName !in inputs }.sortedBy { it.fileName }
            val search = PlaceSearch()
            for (base in others) {
                currentCoroutineContext().ensureActive()
                if (!compactionAllowed()) return Result.Ok(null)
                val refused = search.refused
                val alone = downloads.pathFor(base) == null
                if (!search.ended && readPlaces(cloud, listOf(base), listing, downloads, search).isNotEmpty()) {
                    for (segments in TransportFiles.segments(checkNotNull(downloads.pathFor(base))).chunked(KS_DOWNLOAD_CONCURRENCY)) {
                        if (!compactionAllowed()) return Result.Ok(null)
                        readPlaces(cloud, segments, listing, downloads, search).forEach(downloads::discard)
                    }
                    if (alone) downloads.discard(base)
                }
                if (search.ended || search.refused > refused) unread += base
            }
            val unusable = lost + listing.bodyFiles.keys.filter(listing::isUnusable)
            val all = bodyFetcher.readFrom(cloud, listing.bodyFiles, unusable, missing, mayTransfer = { compactionAllowed() }, bodies::addStored)
                .valueOrElse { return it } ?: return Result.Ok(null)
            // Which of them named the file that could not be had is not told apart.
            if (!all) unread += others + listing.deltas.keys
        }
        if (!compactionAllowed()) return Result.Ok(null)
        setPhase(SyncPhase.UPLOADING)
        bodies.flush().valueOrElse { return it }
        val moved = moves.sparse.values.flatten() + moves.lost
        building(snapshotPath) { BaseExporter.moveBodies(snapshotPath, localDbPath, moved, bodies.usable) }.valueOrElse { return it }
        return Result.Ok(bodies)
    }

    /**
     * When every device had to know that the unusable body files [base] names are lost, by the server's clock: a listing shows
     * their markers [KS_DELTA_GRACE_MS] after they were placed at the latest, as it does any file. `null` when one is not marked.
     */
    private fun settledAt(base: BaseCoverage, listing: Listing): Long? {
        val files = base.bodyFiles.keys.mapNotNull(BodyFileName::parse).filter(listing::isUnusable)
        val marked = files.map { file -> listing.unusableBodies[file].orEmpty().mapNotNull { it.serverModifiedMillis }.minOrNull() ?: return null }
        return marked.maxOrNull()?.plus(KS_DELTA_GRACE_MS)
    }

    /** Those of the bodies [hashes] whose text this device holds, each with an article that does. */
    private fun held(hashes: List<String>): List<NeededBody> = driver.executeQuery(
        null,
        "SELECT id, body_hash, LENGTH(CAST(COALESCE(content, summary) AS BLOB)) FROM articles " +
            "WHERE body_hash IN (${hashes.joinToString { "?" }}) AND held_body_hash = body_hash",
        { cursor ->
            QueryResult.Value(
                buildList {
                    while (cursor.next().value) add(NeededBody(cursor.getString(0)!!, cursor.getString(1)!!, cursor.getLong(2) ?: 0L))
                },
            )
        },
        hashes.size,
    ) { hashes.forEachIndexed { index, hash -> bindString(index, hash) } }.value.distinctBy { it.hash }

    /**
     * Those of [uncovered] one fold takes in ([FoldLimits.input], at least one): each device's in the order it sent them, so
     * that its vector can go on. The others wait for the next fold.
     */
    private fun foldInput(uncovered: List<TransportFileName>, listing: Listing): List<TransportFileName> {
        var bytes = 0L
        return uncovered.sortedWith(compareBy({ it.device }, { it.number }, { it.fileName })).takeWhile { name ->
            val first = bytes == 0L
            bytes += maxOf(listing.deltas[name]?.size ?: 0L, 1L)
            first || bytes <= foldLimits.input
        }
    }

    private fun segmentsOf(bases: List<BaseCoverage>): List<TransportFileName> =
        bases.flatMapTo(mutableSetOf()) { it.parts.keys }.mapNotNull(TransportFileName::parseSegment).sortedBy { it.fileName }

    /** The segments of [bases] a fold makes one of: none while there are fewer than [KS_SMALL_SEGMENTS] small ones. */
    private fun smallSegments(bases: List<BaseCoverage>, listing: Listing): List<TransportFileName> {
        val small = segmentsOf(bases).filter { name -> listing.segments[name]?.let { it.size < sendLimits.packed / KS_SMALL_SEGMENTS } == true }
        return if (small.size < KS_SMALL_SEGMENTS) emptyList() else small.take(KS_SMALL_SEGMENTS_AT_ONCE)
    }

    /**
     * Garbage collection, keeping every change reachable: a base goes only while another base strictly
     * dominates it, and a delta only once a base that is not being deleted implies it by its vector, by the server
     * time this listing shows, and the delta itself was created at least [KS_DELTA_GRACE_MS] ago
     * ([BaseCoverage.coveredBefore]) — and every listed copy of it was last modified at least that long ago by the
     * server's clock ([listedCopiesOldEnough]) — the dominating or covering base confirmed to exist (`metadata`) just
     * before.
     *
     * The dominating or covering base must itself be at least [KS_DELTA_GRACE_MS] old by the server's clock: every
     * listed copy of its name ([Listing.baseCopies]) with a known age that long ([listedCopiesOldEnough]). A base this
     * listing does not show (one this sync just folded) is never the reason. Until then another device's listing can
     * show the deleted file gone but not the base. A base its fold never saw cannot be replaced on that account: a base
     * dominates another only if its chains show it folded every copy the other did ([BaseCoverage.dominates]), and its
     * vector never implies a copy off its chain. Because a base never deletes another before it is that old,
     * a base at least that old always stays for deltas to go on the account of, however often folds come; the price is
     * the bases dominated within the last grace period, kept until their dominator is old enough.
     *
     * A delta a base only names (`ks_covered`) is not deleted: once unlisted, its name is judged by the device-time
     * rules when bases are weighed against each other, which could let an older base that never folded it dominate
     * the one naming it. It goes once a later fold drops its name and extends its vector over it, and is old; in that
     * collection the bases go first, while the delta is still listed, so the later base normally dominates the one
     * naming it by the server-time rule. A naming base can still stay — its deletion failed, or the later base, dated
     * earlier (folded on a clock running behind), does not dominate it — but the delta went only on the account of a
     * base whose vector implies it by the server-time rule, which holds its change. A fork and the chain's copy beside it,
     * whose names no fold drops, stay. Best effort: a failure is logged, and a later sync tries again.
     *
     * A base that names a body file whose texts could not all be put elsewhere is no reason to delete a delta or a base the search
     * for them did not look through ([BodySearch]), as one a listing missed then: that stays, and the next fold searches anew.
     * What was written once every device had to know the file is lost holds nothing more ([settledAt]).
     */
    private suspend fun collectGarbage(cloud: CloudStorage, listing: Listing, bases: List<BaseCoverage>) {
        val confirmed = mutableMapOf<String, Boolean>()
        suspend fun exists(base: BaseCoverage): Boolean = confirmed.getOrPut(base.name) {
            cloud.metadata(cloudPathOf(base.name)).let { it is Result.Ok && it.value != null }
        }
        // A base is the reason for deleting a file — another base it dominates, or a delta it covers — only once every
        // listed copy of it is old enough by the server's clock, so every other device's listing has had the grace
        // period to show it. A base this listing does not show (one this sync just folded) never is.
        // Nor is one a segment ([Listing.isWhole]) or a body file ([Listing.hasBodies]) is missing from: what it is to stand
        // in for may hold the only copy of those rows or texts.
        val replaced = bodyFilesReplaced()
        fun mayReplace(base: BaseCoverage): Boolean =
            listing.isWhole(base) && listing.hasBodies(base, replaced) && listedCopiesOldEnough(listing.baseCopies[base.fileName].orEmpty())
        val search = bodySearch()
        var overlooked = false
        // The first of [reasons] on whose account the file [name] may go.
        fun reason(name: String, modified: Long?, reasons: List<BaseCoverage>): BaseCoverage? = reasons.firstOrNull { base ->
            if (search == null || listing.hasBodies(base, emptySet())) return@firstOrNull true
            val settledAt = settledAt(base, listing)
            val more = search.mayHoldMore(name, modified, settledAt)
            // Not for an unmarked file, or every fold would search: each device goes on relying on it.
            if (more && settledAt != null && name !in search.unread) overlooked = true
            !more
        }
        fun modified(copies: List<CloudFileEntry>?): Long? = if (copies.isNullOrEmpty()) null else ServerSeen.ofCopies(copies).modified
        val deleted = mutableSetOf<String>()
        for (base in bases.sortedBy { it.name }) {
            currentCoroutineContext().ensureActive()
            val dominators = bases.filter { it.name !in deleted && mayReplace(it) && it.dominates(base, listing::seen) }
            val dominator = reason(base.name, modified(listing.baseCopies[base.fileName]), dominators) ?: continue
            if (!exists(dominator)) continue
            testHook?.invoke(SyncHookPoint.BEFORE_GC_DELETE, base.name)
            when (val r = cloud.delete(cloudPathOf(base.name))) {
                is Result.Ok -> deleted += base.name
                is Result.Err -> Log.warn(TAG, "GC: deleting base ${base.name} failed: ${r.exception.message}")
            }
        }
        if (deleted.isNotEmpty()) {
            listing.bases.keys.removeAll { it.fileName in deleted }
            saveBases(loadBases().values.filter { it.name !in deleted })
        }
        val cutoff = clock.nowMillis() - KS_DELTA_GRACE_MS
        val alive = bases.filter { it.name !in deleted }
        for (delta in listing.deltaNames.sortedBy { it.fileName }) {
            currentCoroutineContext().ensureActive()
            // Every listed copy must also be old enough by the server's clock: a copy whose age is unknown, or one
            // written within the grace period (a clone's duplicate uploaded late, say), stays.
            if (!listedCopiesOldEnough(listing.copies[delta].orEmpty())) continue
            val covering = alive.filter { mayReplace(it) && it.coveredBefore(delta, listing.seen(delta), cutoff) }
            val base = reason(delta.fileName, modified(listing.copies[delta]), covering) ?: continue
            if (!exists(base)) continue
            testHook?.invoke(SyncHookPoint.BEFORE_GC_DELETE, delta.fileName)
            val r = cloud.delete(cloudPathOf(delta.fileName))
            if (r is Result.Err) Log.warn(TAG, "GC: deleting delta $delta failed: ${r.exception.message}")
        }
        if (overlooked) {
            Log.info(TAG, "GC: a file was not looked through for the texts of damaged body files; the next fold does it")
            db.transaction {
                deleteState(SYNC_STATE_KS_LOST_BODY_FILES)
                deleteState(SYNC_STATE_KS_LOST_BODIES_SEARCHED)
            }
        }
    }

    /**
     * Deletes the segments no base names any more — those of bases that are gone, once a fold made one of them, and those of
     * a fold or a send that never got as far as its base — and the body files nothing names ([collectBodyFiles]). A listing
     * can miss a base for a while, and deleting what it names would leave it unusable, with changes whose deltas are gone;
     * so a segment goes only once
     *
     * - every listed base has been read, and every base a listing ever showed this device and this one does not is looked up,
     *   through the revisions it was listed with and by name, and found gone — else nothing is newly taken for unnamed, and nothing is deleted;
     * - it has been seen unnamed for [KS_DELTA_GRACE_MS] by the server's clock ([UnreferencedFiles]), the time every other
     *   device's new base has to be listed here; and
     * - every listed copy of it is that old itself.
     *
     * A fold still running elsewhere could name it only if it took in a base replaced longer ago than that. Best effort, as
     * [collectGarbage].
     */
    private suspend fun collectUnnamed(
        cloud: CloudStorage,
        listing: Listing,
        downloads: Downloads,
        onCopiesFound: suspend (name: TransportFileName, revs: Set<String>) -> Unit,
    ): Result<Unit> {
        val serverNow = listing.serverNow ?: return Result.Ok(Unit)
        val listed = listing.bases.keys.mapTo(mutableSetOf()) { it.fileName }
        val cache = loadBases().toMutableMap()
        val coverages = { listing.bases.keys.mapNotNull { cache[it.fileName] } }
        fun segments(): List<TransportFileName> {
            val named = coverages().flatMapTo(mutableSetOf()) { it.parts.keys }
            return listing.segments.keys.filter { it.fileName !in named }
        }
        fun bodyFiles(): List<BodyFileName> {
            // What another generation's files name is not known here, and they stay recoverable by hand for a while.
            if (listing.otherGenerations) return emptyList()
            val named = coverages().flatMapTo(mutableSetOf()) { it.bodyFiles.keys }
            return listing.bodyFiles.keys.filter { it.fileName !in named }
        }
        if (segments().isNotEmpty() || bodyFiles().isNotEmpty()) {
            for (name in listing.bases.keys.filter { it.fileName !in cache }) {
                if (!compactionAllowed()) return Result.Ok(Unit)
                cache[name.fileName] = fetch(cloud, name, listing, downloads, onCopiesFound = { onCopiesFound(name, it) })
                    .valueOrElse { return it } ?: return Result.Ok(Unit)
            }
            saveBases(cache.values.filter { b -> listing.bases.keys.any { it.fileName == b.name } })
        }
        val before = UnreferencedFiles.decode(state(SYNC_STATE_KS_UNREFERENCED))
        var known = before
        for ((name, revs) in before.bases - listed) {
            currentCoroutineContext().ensureActive()
            when (val lookup = lookUpCopies(cloud, name, revs, "that a listing no longer shows")) {
                CopyLookup.Gone -> known = known.copy(bases = known.bases - name)
                CopyLookup.Unknown -> Unit
                is CopyLookup.Present -> if (lookup.foundRev != null) {
                    // Another copy the name finds is looked up through its own revision from now on, also if this stops here.
                    known = known.copy(bases = known.bases + (name to (revs - lookup.absentRevs + lookup.foundRev)))
                    setState(SYNC_STATE_KS_UNREFERENCED, known.encode())
                }
            }
        }
        val hidden = known.bases.keys - listed
        val unnamed = segments().map { it.fileName } + bodyFiles().map { it.fileName }
        val record = if (hidden.isEmpty()) known.seen(unnamed, serverNow) else known.retaining(unnamed)
        if (record != before) setState(SYNC_STATE_KS_UNREFERENCED, record.encode())
        // A hidden base may name any of them, also one on record since before that base was made.
        if (hidden.isNotEmpty()) return Result.Ok(Unit)
        val due = record.due(serverNow, KS_DELTA_GRACE_MS)
        val old = segments().filter { it.fileName in due && listedCopiesOldEnough(listing.baseCopies[it].orEmpty()) }
        for (segment in old.sortedBy { it.fileName }.take(KS_STALE_DELETE_MAX_PER_SYNC)) deleteUnnamed(cloud, segment.fileName)
        collectUnusableMarkers(cloud, listing)
        return collectBodyFiles(cloud, listing, downloads, bodyFiles(), record, serverNow, onCopiesFound)
    }

    /**
     * Deletes the markers ([markUnusable]) whose body file is no longer listed, and only after it: while the file is there, the
     * marker is all that tells of its damage. Each once as old as a body file has to be; one deleted too early, by a listing
     * that misses the file, is made again by whoever downloads the file.
     */
    private suspend fun collectUnusableMarkers(cloud: CloudStorage, listing: Listing) {
        val left = listing.unusableBodies.filter { (file, markers) -> file !in listing.bodyFiles && listedCopiesOldEnough(markers, KS_BODY_FILE_GRACE_MS) }
        for (file in left.keys.sortedBy { it.fileName }.take(KS_STALE_DELETE_MAX_PER_SYNC)) deleteUnnamed(cloud, file.unusableMarker)
    }

    /**
     * Puts [bases], which a listing of this device's generation shows, on record with their revisions ([UnreferencedFiles]): with
     * every listing, not only where something may be deleted, since a base seen once has to be looked up from then on, whether
     * it was read or not.
     */
    private fun recordBasesSeen(bases: Map<TransportFileName, Set<String>>) {
        val record = UnreferencedFiles.decode(state(SYNC_STATE_KS_UNREFERENCED))
        val seen = record.shown(bases.mapKeys { it.key.fileName })
        if (seen != record) setState(SYNC_STATE_KS_UNREFERENCED, seen.encode())
    }

    /**
     * Deletes those of the body files [unnamed] by any listed base that nothing else can name either: this device receives
     * from no other generation, and the listing shows no file of one; the file has been on [record] as unnamed for
     * [KS_BODY_FILE_GRACE_MS] and every listed copy of it is as old by the server's clock, twice as long as anything new may
     * name it ([KS_BODY_FILE_REUSE_MS]); no listed delta names it; and the pointer is still the one this sync worked with,
     * so no reset has made another generation meanwhile. A device that knows an old place only can still send a row naming
     * the file afterwards; the body is then in the file it was moved to, and a fold finds it there ([moveBodies]).
     */
    private suspend fun collectBodyFiles(
        cloud: CloudStorage,
        listing: Listing,
        downloads: Downloads,
        unnamed: List<BodyFileName>,
        record: UnreferencedFiles,
        serverNow: Long,
        onCopiesFound: suspend (name: TransportFileName, revs: Set<String>) -> Unit,
    ): Result<Unit> {
        if (trailingRecord().isNotEmpty()) return Result.Ok(Unit)
        val due = record.due(serverNow, KS_BODY_FILE_GRACE_MS)
        val old = unnamed.filter { it.fileName in due && listedCopiesOldEnough(listing.bodyCopies[it].orEmpty(), KS_BODY_FILE_GRACE_MS) }
            .sortedBy { it.fileName }.take(KS_STALE_DELETE_MAX_PER_SYNC)
        if (old.isEmpty()) return Result.Ok(Unit)
        val named = mutableSetOf<String>()
        for (names in listing.deltaNames.sortedBy { it.fileName }.chunked(KS_DOWNLOAD_CONCURRENCY)) {
            val fetched = fetchDeltas(cloud, names, listing, downloads, mayStart = { compactionAllowed() }, onCopiesFound = onCopiesFound)
                .valueOrElse { return it }
            for ((name, coverage) in fetched) {
                if (coverage == null) return Result.Ok(Unit)
                if (!coverage.earlierFormat) named += BaseExporter.namedBodyFiles(checkNotNull(downloads.pathFor(name)))
                downloads.discard(name)
            }
        }
        // One a delta names waits anew: the deltas are not read again for it at every sync.
        if (old.any { it.fileName in named }) setState(SYNC_STATE_KS_UNREFERENCED, record.copy(since = record.since - named).encode())
        if (!compactionAllowed() || !stale.pointerUnchanged(cloud, knownPointerRev())) return Result.Ok(Unit)
        for (file in old.filter { it.fileName !in named }) {
            if (deleteUnnamed(cloud, file.fileName)) db.sync_bookkeepingQueries.deleteBodyLocationsIn(file.fileName)
        }
        return Result.Ok(Unit)
    }

    private suspend fun deleteUnnamed(cloud: CloudStorage, fileName: String): Boolean {
        currentCoroutineContext().ensureActive()
        testHook?.invoke(SyncHookPoint.BEFORE_GC_DELETE, fileName)
        val deleted = cloud.delete(cloudPathOf(fileName))
        if (deleted is Result.Err) Log.warn(TAG, "GC: deleting $fileName failed: ${deleted.exception.message}")
        return deleted is Result.Ok
    }

    // ---- State helpers ----

    private fun pendingPath(number: Long): String = FileIO.join(dataDir, "pending-$number.db.gz")

    /**
     * Deletes every saved send file in [dataDir], whether or not a record still names it. Called only
     * once no send is being resumed (its record cleared, or none recorded). Best effort: a file that
     * cannot be deleted is logged and left for the next sweep, and nothing is thrown, so a disconnect
     * or a join is never stopped by it — a leftover file is never uploaded, since only a recorded send
     * is.
     */
    private fun sweepPendingFiles() {
        val entries = try {
            val dir = Path(dataDir)
            if (!SystemFileSystem.exists(dir)) return
            SystemFileSystem.list(dir).filter { PENDING_FILE_NAME.matches(it.name) }
        } catch (e: Exception) {
            Log.warn(TAG, "Sync: listing saved send files failed: ${e.message}")
            return
        }
        for (path in entries) {
            try {
                SystemFileSystem.delete(path, mustExist = false)
            } catch (e: Exception) {
                Log.warn(TAG, "Sync: deleting the saved send file ${path.name} failed: ${e.message}")
            }
        }
    }

    // ---- The cache of downloaded files ([syncCacheDir]) ----

    private fun cachedPath(name: TransportFileName): String = FileIO.join(syncCacheDir, name.fileName)

    private fun partPath(name: TransportFileName): String = FileIO.join(syncCacheDir, "${name.fileName}.part")

    /**
     * Beside the cached copy of a file of a newer transport schema: the revision of the copy it was downloaded as. No
     * transport file name ends in [CACHED_REV_SUFFIX], so it never takes another file's place.
     */
    private fun revPath(name: TransportFileName): String = FileIO.join(syncCacheDir, name.fileName + CACHED_REV_SUFFIX)

    /**
     * Writes [rev] beside the cached copy of [name] ([revPath]): to `<name>.rev.part`, moved into place only once
     * complete, so a torn write never passes for a revision. Best effort: a failure is logged and carried on from — the
     * revision still reaches the caller now, and the next sync, finding none, downloads the file again.
     */
    private fun keepCachedRev(name: TransportFileName, rev: String) {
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
    private fun cachedRev(name: TransportFileName): String? =
        try {
            FileIO.readText(revPath(name))?.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            Log.warn(TAG, "Sync: reading which copy of $name was cached failed: ${e.message}")
            null
        }

    /** Removes the cached copy of [name] and the revision beside it, each best effort. */
    private fun evictCached(name: TransportFileName) {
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
     * Removes every file in [syncCacheDir] whose name [keep] rejects — a copy's revision ([revPath]) judged by the
     * copy's name, so the two are kept or dropped together. Best effort, like
     * [sweepPendingFiles]: a failure is logged and the file left for the next pass, never thrown —
     * a sync's own outcome, a disconnect or a join must not be overturned by a cache file.
     */
    private fun pruneCache(keep: (String) -> Boolean) {
        val entries = try {
            val dir = Path(syncCacheDir)
            if (!SystemFileSystem.exists(dir)) return
            SystemFileSystem.list(dir).filterNot { keep(it.name.removeSuffix(CACHED_REV_SUFFIX)) }
        } catch (e: Exception) {
            Log.warn(TAG, "Sync: listing the download cache failed: ${e.message}")
            return
        }
        for (path in entries) {
            try {
                SystemFileSystem.delete(path, mustExist = false)
            } catch (e: Exception) {
                Log.warn(TAG, "Sync: removing the cached file ${path.name} failed: ${e.message}")
            }
        }
    }

    /** [rejoinPreparation] for [pruneMergedFromCache], which must not throw. */
    private fun recordedPreparation(): RejoinPreparation? = try {
        rejoinPreparation()
    } catch (e: Exception) {
        Log.warn(TAG, "Sync: reading whether a rejoin is being prepared failed: ${e.message}")
        null
    }

    /**
     * At the end of every attempt, successful or not, keeps only the cached downloads a later receive
     * still needs: drops what this device has merged (`sync_applied`) — the deltas a fold downloaded
     * included —, every base whose coverage it already records (`ks_bases`) once it no longer lacks
     * anything the base covers ([MergedState.lacks], the same test a receive fetches a base by) — one
     * downloaded only to learn what it covers, which would otherwise stay in the cache for as long as it
     * is listed —, and whatever [listing] no longer holds (a base this attempt's garbage collection
     * deleted). A recorded base a later receive still needs stays until it is merged, and so does one a
     * failed receive downloaded before recording it. While a rejoin is being prepared ([prepareRejoin]), every listed file stays;
     * once this device had no room for it, no segment does until it is tried again. [preparation] is what is recorded of it, or, before that
     * is written, about to be.
     * Never throws: it runs in a `finally`, where an exception would hide the attempt's own outcome.
     */
    private fun pruneMergedFromCache(listing: Listing, preparation: RejoinPreparation? = recordedPreparation()) {
        val (merged, knownBases) = try {
            readMergedState() to loadBases()
        } catch (e: Exception) {
            Log.warn(TAG, "Sync: reading what to prune from the download cache failed: ${e.message}")
            return
        }
        val listed = (listing.deltaNames + listing.bases.keys + listing.segments.keys).mapTo(mutableSetOf()) { it.fileName }
        // A file of a generation this device still receives from stays until it has been seen.
        val trailingUnseen = try {
            val record = trailingRecord()
            listing.trailing.flatMap { (generation, files) ->
                val unseen = files.names - record[generation].orEmpty()
                // A base left to receive needs its segments.
                if (files.bases.keys.any { it.fileName in unseen }) unseen + files.segments.keys.map { it.fileName } else unseen
            }.toSet()
        } catch (e: Exception) {
            Log.warn(TAG, "Sync: reading the trailing-receive record to prune the download cache failed: ${e.message}")
            emptySet()
        }
        pruneCache { name ->
            name in trailingUnseen ||
                preparation?.keep == true && name in listed ||
                name in listed && !(preparation?.keep == false && TransportFileName.parseSegment(name) != null) && name !in merged.applied && knownBases[name].let { it == null || merged.lacks(it) }
        }
    }

    private fun state(key: String): String? = db.sync_stateQueries.get(key).executeAsOneOrNull()

    private fun setState(key: String, value: String) = db.sync_stateQueries.upsert(key, value)

    private fun deleteState(key: String) = db.sync_stateQueries.delete(key)

    private fun ownGeneration(): String? = state(SYNC_STATE_KS_GENERATION)?.takeIf(TransportFileName::isSyncId)

    private fun deviceId(): String = checkNotNull(state(SYNC_STATE_KS_DEVICE_ID)?.takeIf(TransportFileName::isSyncId)) { "No sync identity" }

    private fun lastSeq(): Long = state(SYNC_STATE_KS_LAST_SEQ)?.toLongOrNull() ?: 0L

    private fun appliedNames(): Set<String> = db.sync_bookkeepingQueries.appliedAll().executeAsList().toSet()

    private fun readMergedState(): MergedState {
        val applied = appliedNames()
        val appliedSeqs = applied.mapNotNull(TransportFileName::parse).filter { it.kind == TransportFileKind.DELTA }
            .mapTo(mutableSetOf()) { it.device to it.number }
        val cursor = db.sync_bookkeepingQueries.cursorAll().executeAsList().associate { it.device to it.seq }
        return MergedState(applied, appliedSeqs, cursor)
    }

    /**
     * The bases this device knows of ([SYNC_STATE_KS_BASES]), each as [asMet]. In a generation of the current format, a
     * recorded coverage of this generation whose format is unknown is left out, so the base is read again.
     */
    private fun loadBases(): Map<String, BaseCoverage> {
        val bases = SyncBaseCache.decode(state(SYNC_STATE_KS_BASES))
        val generation = ownGeneration()
        if (generation == null || !inCurrentFormatGeneration()) return bases
        return bases.filterValues { it.format != null || it.fileName.generation != generation }.mapValues { asMet(it.value) }
    }

    /**
     * [coverage] as this device takes it: a base of an earlier transport format in its own generation of the current
     * format — sent there by an earlier build ("Moving from transport format 3") — vouches only by name
     * ([BaseCoverage.byNameOnly]); any other as it is.
     */
    private fun asMet(coverage: BaseCoverage): BaseCoverage {
        if (!coverage.earlierFormat || coverage.nameOnly) return coverage
        val generation = ownGeneration() ?: return coverage
        if (coverage.fileName.generation != generation || !inCurrentFormatGeneration()) return coverage
        return coverage.byNameOnly()
    }

    private fun trailingRecord(): Map<String, Set<String>> = trailingRecordFull().seen

    private fun trailingRecordFull(): TrailingReceiveRecord.Record =
        TrailingReceiveRecord.decodeRecord(state(SYNC_STATE_KS_TRAILING_RECEIVE))

    /**
     * Saves [seen] (the seen names), keeping the stored names awaiting an update and the other unseen names' revisions of
     * each generation it still holds and has not seen them in ([TrailingReceiveRecord.encode]).
     */
    private fun saveTrailingRecord(seen: Map<String, Set<String>>) = saveTrailingRecord(trailingRecordFull().copy(seen = seen))

    /** Saves [record], or removes the stored record when it holds no generation ([TrailingReceiveRecord.encode]). */
    private fun saveTrailingRecord(record: TrailingReceiveRecord.Record) {
        val encoded = TrailingReceiveRecord.encode(record)
        if (encoded == null) deleteState(SYNC_STATE_KS_TRAILING_RECEIVE) else setState(SYNC_STATE_KS_TRAILING_RECEIVE, encoded)
    }

    private fun saveBases(bases: Collection<BaseCoverage>) = setState(SYNC_STATE_KS_BASES, SyncBaseCache.encode(bases.distinctBy { it.name }))

    /** The names this device uploaded in its current generation ([SYNC_STATE_KS_OWN_WRITTEN]). */
    private fun ownWritten(): Set<String> =
        state(SYNC_STATE_KS_OWN_WRITTEN)?.split('\n')?.filterTo(mutableSetOf()) { it.isNotEmpty() } ?: emptySet()

    /** Adds [name] to [SYNC_STATE_KS_OWN_WRITTEN]; called in the transaction committing its send. */
    private fun addOwnWritten(name: String) {
        val written = ownWritten()
        if (name in written) return
        setState(SYNC_STATE_KS_OWN_WRITTEN, (written + name).joinToString("\n"))
    }

    private fun loadOwnListed(): Map<String, Long?> = OwnListedRecord.decode(state(SYNC_STATE_KS_OWN_LISTED))

    /** Saves [listed] ([OwnListedRecord]), or removes the stored record when it is empty. */
    private fun saveOwnListed(listed: Map<String, Long?>) {
        if (listed.isEmpty()) deleteState(SYNC_STATE_KS_OWN_LISTED) else setState(SYNC_STATE_KS_OWN_LISTED, OwnListedRecord.encode(listed))
    }

    private companion object {
        const val TAG = "Sync"

        val BY_NAME: Comparator<TransportFileName> = compareBy { it.fileName }

        /** How often bodies are uploaded for one delta before it is left to the next sync. */
        const val MAX_BODY_UPLOADS_PER_DELTA = 5

        /** How many articles are looked at at once for bodies to send. */
        const val BODY_PAGE = 1_000

        /** How many bodies one query asks for by hash. */
        const val HASHES_AT_ONCE = 200

        /** The suffix of a cached copy's revision ([revPath]). */
        const val CACHED_REV_SUFFIX = ".rev"

        /** A saved send's file name ([pendingPath]). */
        val PENDING_FILE_NAME = Regex("pending-\\d+\\.db\\.gz")

        /**
         * The tables a merge writes whose queries the UI watches: the synced tables, plus
         * `feed_fetch_state`, which the feed identity step moves onto a feed's canonical id.
         */
        val MERGED_TABLES = arrayOf("folders", "feeds", "tags", "feed_tags", "articles", "global_settings", "feed_fetch_state")

        fun deleteDb(path: String) {
            FileIO.delete(path)
            FileIO.delete("$path-journal")
        }
    }
}

/**
 * The merge statement that marks the search index as behind ([SYNC_STATE_INDEX_PENDING]) in the
 * merge's own transaction, so an indexing failure after the commit is retried by the next sync. Every
 * merge run through `DeltaSync.mergeAndRefresh` — a receive's and the pre-delta migration's — ends
 * with it, and so does storing bodies ([BodyFetcher]). Each marking counts the value up, so that whoever clears the mark can
 * tell whether it was set again since it was read.
 */
internal const val MARK_INDEX_PENDING_SQL =
    "INSERT INTO main.sync_state (key, value) VALUES ('$SYNC_STATE_INDEX_PENDING', '1') " +
        "ON CONFLICT(key) DO UPDATE SET value = CAST(CAST(value AS INTEGER) + 1 AS TEXT)"

/**
 * A segment came out larger than a device accepts, which takes a single row beyond any plausible size. To the user an ordinary
 * storage error; told apart so that a fold it ends is not tried again at every sync.
 */
private class SegmentTooLargeException : CloudStorageException("A segment to send is larger than a device accepts")
