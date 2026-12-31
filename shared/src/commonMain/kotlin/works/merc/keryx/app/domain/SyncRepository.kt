package works.merc.keryx.app.domain

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import works.merc.keryx.app.core.AppNotificationAction
import works.merc.keryx.app.core.AppNotificationLevel
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudDataIncompatibleException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.DEFERRED_SYNC_DEBOUNCE_MS
import works.merc.keryx.app.core.ErrorKind
import works.merc.keryx.app.core.FeedDiscoveryException
import works.merc.keryx.app.core.FeedFetchException
import works.merc.keryx.app.core.FeedNotFoundException
import works.merc.keryx.app.core.FeedParseException
import works.merc.keryx.app.core.FeedTimeoutException
import works.merc.keryx.app.core.KeryxException
import works.merc.keryx.app.core.LOCAL_WRITES_FLUSH_WAIT_MS
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.NextcloudServerException
import works.merc.keryx.app.core.NoFeedOnSiteException
import works.merc.keryx.app.core.NotificationText
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SETTINGS_TAB_CLOUD_SYNC
import works.merc.keryx.app.core.SETTINGS_TAB_UPDATES
import works.merc.keryx.app.core.SYNC_DEBOUNCE_MS
import works.merc.keryx.app.core.SYNC_DEFERRAL_WARNING_MS
import works.merc.keryx.app.core.SYNC_STATE_LAST_SYNCED_AT
import works.merc.keryx.app.core.SchemaVersionException
import works.merc.keryx.app.core.SyncConflictException
import works.merc.keryx.app.core.UpdateException
import works.merc.keryx.app.core.map
import works.merc.keryx.app.core.runCatchingUnlessCancelled
import works.merc.keryx.app.core.syncErrorKind
import works.merc.keryx.app.data.cloud.CloudStorage
import works.merc.keryx.app.data.local.FtsManager
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.platform.AppDirs
import works.merc.keryx.app.platform.ExternalAppLaunch
import works.merc.keryx.app.platform.FileIO
import works.merc.keryx.app.platform.databaseFilePath

/**
 * Who asked for a sync. Only [AUTOMATIC] is subject to the unusable-cloud-DB gate
 * ([SyncRepository.autoSyncSuspended]) and the network gate ([SyncRepository.syncDeferredForNetwork]):
 * a person who pressed "sync" must always get a real attempt (and the failure that explains why),
 * or the app would silently do nothing with no way for them to find out.
 */
enum class SyncTrigger { MANUAL, AUTOMATIC }

/**
 * The step [SyncRepository] is currently on, for live progress feedback in the cloud-sync settings
 * tab. [IDLE] outside any [SyncRepository.sync]/[SyncRepository.resetCloudData] call — including
 * the entire duration of an [SyncTrigger.AUTOMATIC] call skipped by [SyncRepository.autoSyncSuspended]
 * or deferred for the network ([SyncRepository.syncDeferredForNetwork]), neither of which enters
 * [ActivityCenter.trackSync] at all. Updated only from inside the single mutex
 * both of those methods hold, so a queued sync never sees a stale phase left by the one ahead of it.
 */
enum class SyncPhase { IDLE, CHECKING, DOWNLOADING, MERGING, INDEXING, PREPARING, UPLOADING, FETCHING_BODIES, ARCHIVING }

/**
 * Cloud sync. Each device appends only the changes it made itself to the cloud, as small immutable
 * delta files, merges everyone else's, and now and then folds them into a base — the flow in
 * "Sync Flow" of `docs/sync-architecture.md`, run by [DeltaSync]. This class owns what surrounds it:
 * the [mutex] every sync, reset and disconnect holds, the automatic-sync gates, the debounce, and the
 * user-facing state ([lastSyncError], [syncPhase], the notification center).
 *
 * Also acts as the [SyncScheduler] for the rest of the app (debounced sync).
 */
class SyncRepository(
    private val driver: SqlDriver,
    private val db: KeryxDatabase,
    private val ftsManager: FtsManager,
    private val cloudProvider: () -> CloudStorage?,
    private val clock: Clock,
    private val scope: CoroutineScope,
    private val activityCenter: ActivityCenter,
    private val notificationCenter: NotificationCenter,
    private val localDbPath: String = databaseFilePath(),
    private val tempDir: String = AppDirs.tempDir(),
    /**
     * Where a send's file is saved until it is committed ("Sending"): durable storage, since a
     * crash between recording a send and committing it must find the file again.
     */
    private val dataDir: String = AppDirs.appDataDir(),
    /**
     * Where downloaded sync files are kept until they are merged, so a sync that failed or was
     * cancelled does not download them again ("Receiving"). Production passes a directory under the
     * user-private, never-backed-up [AppDirs.cacheDir] (`di/SharedModule.kt`); the default, under
     * [tempDir], keeps tests away from the real one.
     */
    private val syncCacheDir: String = FileIO.join(tempDir, "ks-cache"),
    /**
     * How much an [SyncTrigger.AUTOMATIC] sync may do on the current network
     * ([NetworkUsagePolicy.automaticSyncScope]), as a flow so a deferred sync can wait for the
     * moment it allows enough. A lambda, like [cloudProvider], because what it reads
     * (`SettingsRepository`) itself depends on this class as its [SyncScheduler]. The default
     * (everything, always) is for tests that do not exercise the gate.
     */
    private val automaticSyncScopeFlow: () -> Flow<AutoSyncScope> = { flowOf(AutoSyncScope.FULL) },
    /**
     * The local writes queued but not yet run (a global-setting change, a feed-list action), which
     * schedule their sync only once they run; [flushPendingSync] waits for them. Shared with
     * `SettingsRepository` and `HomeViewModel` in production.
     */
    private val pendingLocalWrites: PendingLocalWrites = PendingLocalWrites(),
    /**
     * Whether a sync may fold deltas into a base now ([NetworkUsagePolicy.compactionAllowed]) — never on
     * a metered network, whatever the trigger. The default (always) is for tests.
     */
    private val compactionAllowedFlow: () -> Flow<Boolean> = { flowOf(true) },
    /** Issues generation and device ids; [IdGenerator.newId] in production, deterministic in tests. */
    newId: () -> String = IdGenerator::newId,
    /**
     * Republishes the tag/folder id re-keys after a merge commits ([IdRemaps.publishFromDb]);
     * the app's one [IdRemaps] in production. A lambda, like [cloudProvider], so resolving it
     * stays lazy. The default (nothing) is for tests that do not observe re-keys.
     */
    publishIdRemaps: suspend () -> Unit = {},
) : SyncScheduler {

    private val mutex = Mutex()

    /** How many [clearSyncFailureState] calls want [mutex] or hold it; see [untilTornDown]. */
    private val teardowns = MutableStateFlow(0)

    /**
     * Grows when [clearSyncFailureState] begins to change the connection and again when it is done; written under
     * [connectionMutex], inside [mutex]. Work over a connection is stopped, or its outcome disbelieved, once this is no
     * longer what it was when the work began: see [resetCloudData] and [fetchBody].
     */
    private val connectionChanges = MutableStateFlow(0)

    /** Held, inside [mutex], while the connection changes; see [withConnectionHeld]. */
    private val connectionMutex = Mutex()
    private val _completedReceives = MutableStateFlow(CompletedReceives(connection = 0, count = 0))
    private val _syncPhase = MutableStateFlow(SyncPhase.IDLE)

    private val engine = DeltaSync(
        driver = driver,
        db = db,
        ftsManager = ftsManager,
        clock = clock,
        localDbPath = localDbPath,
        tempDir = tempDir,
        dataDir = dataDir,
        syncCacheDir = syncCacheDir,
        newId = newId,
        compactionAllowed = { compactionAllowedFlow().first() },
        setPhase = { _syncPhase.value = it },
        publishIdRemaps = publishIdRemaps,
        onReceived = { _completedReceives.update { it.copy(count = it.count + 1) } },
    )

    /** Interrupts or observes a sync at a [SyncHookPoint]; for tests only. */
    internal var testHook: (suspend (SyncHookPoint, String) -> Unit)?
        get() = engine.testHook
        set(value) {
            engine.testHook = value
        }

    /** [DeltaSync.sendLimits]; for tests only. */
    internal var sendLimits: SendLimits
        get() = engine.sendLimits
        set(value) {
            engine.sendLimits = value
        }

    /** [SyncRetries.delayMs]; for tests only. */
    internal var retryDelayMs: (earlier: Int) -> Long
        get() = retries.delayMs
        set(value) {
            retries.delayMs = value
        }

    /** [DeltaSync.foldLimits]; for tests only. */
    internal var foldLimits: FoldLimits
        get() = engine.foldLimits
        set(value) {
            engine.foldLimits = value
        }

    /** [DeltaSync.maxSendBytes]; for tests only. */
    internal var maxSendBytes: Long
        get() = engine.maxSendBytes
        set(value) {
            engine.maxSendBytes = value
        }

    /** [DeltaSync.maxSegmentBytes]; for tests only. */
    internal var maxSegmentBytes: Long
        get() = engine.maxSegmentBytes
        set(value) {
            engine.maxSegmentBytes = value
        }

    /**
     * Runs right before a sync that stopped before a bulk transfer records its deferral; for tests
     * only, to hold the sync at that point while another sync or a disconnect tries to run.
     */
    internal var beforeDeferralRecorded: (suspend () -> Unit)? = null

    /**
     * Runs inside [deferralMutex] after a deferral has read `last_synced_at` and found it old enough
     * to warn, right before the warning is posted; for tests only, to hold the deferral there while a
     * sync tries to complete and withdraw the warning.
     */
    internal var beforeDeferralWarningPosted: (suspend () -> Unit)? = null
    private val _lastSyncError = MutableStateFlow<ErrorKind?>(null)

    /**
     * Whether [lastSyncError] is an authentication failure specifically, rather than any other
     * reason sync can break — i.e. [ErrorKind.CLOUD_AUTH]. Written in the same step as
     * [_lastSyncError] (never derived asynchronously from it), so the two can never be observed
     * disagreeing.
     *
     * The cloud-sync settings tab uses this to offer reconnecting instead of resetting cloud data —
     * a reset needs a working authorization of its own, so it is precisely the wrong recovery to
     * offer while authorization is what failed.
     */
    private val _lastSyncAuthFailed = MutableStateFlow(false)
    private val _autoSyncSuspended = MutableStateFlow(false)
    private val _syncDeferredForNetwork = MutableStateFlow(false)

    /**
     * Guards [deferredSyncWaiter], [deferralGeneration], [requiredScope], [receiveDeferralPending],
     * [deferralWarningId] (and their pairing with [_syncDeferredForNetwork]). Lock order: [mutex]
     * first, then this one — never the reverse, so a sync can record its own deferral inside
     * [mutex] without risking a deadlock.
     */
    private val deferralMutex = Mutex()

    /**
     * What the network must allow before the deferred sync is worth scheduling, while
     * [_syncDeferredForNetwork] is up: [AutoSyncScope.NO_BULK_TRANSFER] for a sync deferred outright,
     * [AutoSyncScope.FULL] once one stopped before a bulk transfer. Only ever raised while a deferral
     * lasts — a weaker deferral arriving later must not let the waiter fire on a network the stronger
     * one cannot use — and back to [AutoSyncScope.NO_BULK_TRANSFER] when the deferral clears. A flow, so
     * the waiter sees a raise while it waits. Written under [deferralMutex] only.
     */
    private val requiredScope = MutableStateFlow(AutoSyncScope.NO_BULK_TRANSFER)

    /**
     * The deferred sync stopped before its receive finished ([DeferralStage.RECEIVE]) and nothing has
     * cleared the deferral since. While it holds, an automatic sync on a network that still does not
     * allow [AutoSyncScope.FULL] is deferred at its entry without touching the network: it would
     * list the cloud again and stop at the same bulk transfer, once per debounced change or
     * background cycle. A stop at [DeferralStage.FULL_SEND] does not set it, and a sync that leaves rows to send
     * ([SyncOutcome.LeftRowsToSend]) takes it back — its receive is done, so another sync can still bring in other
     * devices' deltas. Written under [deferralMutex] only.
     */
    private var receiveDeferralPending = false

    /**
     * Bumped each time a sync is deferred. A sync that completes clears the deferral only if this is
     * unchanged since it started: a deferral raised while it ran covers changes it did not upload.
     */
    private var deferralGeneration = 0

    /**
     * The id of the [NotificationText.SyncDeferredLong] warning this repository posted and has not
     * withdrawn yet, or `null` for none. Posted by a deferral once no sync has completed for
     * [SYNC_DEFERRAL_WARNING_MS]; withdrawn by a completed sync, a successful reset of the cloud
     * data or a cleared deferral. Read and written under [deferralMutex] only, so a deferral's
     * check-and-post and a sync's withdrawal never interleave.
     */
    private var deferralWarningId: String? = null

    /** Waits for the network to allow automatic syncing again, then schedules the deferred sync. */
    private var deferredSyncWaiter: Job? = null

    /**
     * Debounce signals, coalesced. [scheduleSync] is called from the UI thread (tag / folder / feed
     * edits), from `HomeViewModel`'s single-threaded write dispatcher (every mark-as-read / star) and
     * from `Dispatchers.Default` (once per feed in a refresh). Cancelling and reassigning a shared
     * `Job` field from three dispatchers can drop a reference, leaving a pending debounce that
     * nothing can cancel — so a write burst would fire duplicate syncs, each writing a delta.
     * (Integrity is never at risk: [sync] holds [mutex]. The cost is the duplicated work.) A
     * conflated channel with the single consumer below keeps the same trailing-debounce semantics
     * with no shared mutable state, mirroring how `SettingsRepository` coalesces its own disk write.
     *
     * A signal carries no payload: which window applies is read from [soonRequested] each time the
     * window is (re-)armed, since a conflated channel would let a later deferred signal overwrite an
     * earlier urgent one.
     */
    private val syncSignals = Channel<Unit>(capacity = Channel.CONFLATED)

    /**
     * Local changes exist that no sync has picked up yet. Set by [scheduleSync] and
     * [scheduleDeferredSync], cleared when a sync starts (its delta will include them), and restored
     * if that sync does not succeed. [flushPendingSync] and an expiring debounce window both sync
     * only while something is pending ([hasPendingChanges]: this flag, or an outbox entry or a full
     * send still unsent), so a window outlived by a refresh cycle's own sync costs nothing.
     *
     * Neither this nor [soonRequested] is ever collected: a `MutableStateFlow` is used only as a
     * thread-safe flag with an atomic [getAndUpdate], since commonMain has no stable atomic type.
     */
    private val unsyncedChanges = MutableStateFlow(false)

    /**
     * A structural change ([scheduleSync]) is waiting, so the short [SYNC_DEBOUNCE_MS] window
     * applies rather than [DEFERRED_SYNC_DEBOUNCE_MS]. Cleared when the window expires.
     */
    private val soonRequested = MutableStateFlow(false)

    /** Tries a failed sync again by itself. */
    private val retries = SyncRetries(scope, mutex) { runSync(SyncTrigger.AUTOMATIC, allTextsOver = null, isRetry = true) }

    init {
        scope.launch {
            for (signal in syncSignals) {
                // Re-arm as long as calls keep arriving, so the window is measured from the last one.
                // The window is re-read on every re-arm, so an urgent change shortens a deferred wait.
                while (withTimeoutOrNull(debounceWindowMs()) { syncSignals.receive() } != null) {
                    // Another schedule call landed inside the window; restart it.
                }
                soonRequested.value = false
                // This is the *only* consumer, so a throw escaping here would end debounced syncing
                // for the rest of the process while scheduleSync() kept succeeding into a channel
                // nobody reads. Neither the pending check (a DB read) nor sync() is exception-proof
                // (a bare SQLDelight write in setSyncState, resource loading in
                // emitErrorNotification), which is why sync()'s other call sites in main.kt guard the
                // same way. A failure is logged, and the next signal is waited for.
                runCatchingUnlessCancelled {
                    // A sync that ran meanwhile (a refresh cycle, a manual sync, a flush) already
                    // uploaded what this window was waiting for.
                    if (hasPendingChanges()) sync(SyncTrigger.AUTOMATIC)
                }.onFailure { e -> Log.error(TAG, "Debounced sync failed", e) }
            }
        }
    }

    /**
     * Why the last sync failed, or null when it succeeded (or none has run yet) — the same reason
     * as the notification-center entry's [NotificationText.SyncFailed], kept as state so the
     * cloud-sync settings tab can show "why sync is broken right now" even after that notification
     * was dismissed. The UI localizes it.
     */
    val lastSyncError: StateFlow<ErrorKind?> = _lastSyncError

    /** See [_lastSyncAuthFailed]. Always false while [lastSyncError] is null. */
    val lastSyncAuthFailed: StateFlow<Boolean> = _lastSyncAuthFailed

    /**
     * How many syncs of the current connection have finished receiving in this process: grows once a sync has merged
     * everything the cloud held for this device, whether or not its send then succeeds; back to 0, under a new
     * [CompletedReceives.connection], when the connection is torn down. [sync]'s result cannot tell this — a suspended or deferred sync returns [Result.Ok] too. For
     * [cleanUpArticleCacheAfterCycle], which must not judge articles by a state older than the cloud's.
     */
    val completedReceives: StateFlow<CompletedReceives> = _completedReceives

    /**
     * Runs [block] while the connection cannot change ([clearSyncFailureState] waits for it), so what it reads of the
     * connection ([isConnected], [completedReceives]) still holds when it acts on it. A sync may run beside it. [block]
     * must be short, and must not change the connection itself.
     */
    suspend fun <T> withConnectionHeld(block: () -> T): T = connectionMutex.withLock { block() }

    /**
     * Grows whenever texts fetched by a sync or by [fetchBody] are stored: an article awaiting its text is to be read again.
     * The queries of `articles` run again only once, when the texts are searchable.
     */
    val storedBodies: StateFlow<Int> get() = engine.storedBodies

    /** How many articles, deleted ones included, name a text that is not on this device but only in the cloud storage. */
    fun countMissingTexts(): Long = db.articlesQueries.countAwaitingText().executeAsOne()

    /**
     * Emits at once, and again whenever [countMissingTexts] may tell another number: after any change of the articles, and
     * when fetched texts are stored ([storedBodies]), of which the articles' own queries hear only later.
     */
    fun missingTextsChanges(): Flow<Unit> = combine(db.articlesQueries.countAwaitingText().asFlow(), storedBodies) { _, _ -> }

    /**
     * Fetches the text [hash] (`articles.body_hash`) of an article the user has opened and that is not on this device
     * ([Articles.isBodyMissing]), at once: beside a running sync, and on any network, since the user asked for it. Returns
     * `null` once it is stored, else why it could not be had; the next sync tries again either way.
     *
     * A disconnect, connect or switch stops it, and what it found over the old connection is not told: the credentials being
     * revoked, say, answer like an expired sign-in. It then begins again with the connection there is once the change is
     * done — it waits for that change alone, never for a sync.
     */
    suspend fun fetchBody(hash: String): BodyProblem? {
        while (true) {
            val (connection, cloud) = connectionMutex.withLock { connectionChanges.value to cloudProvider() }
            if (cloud == null) return BodyProblem.NOT_CONNECTED
            val problem = fetchBodyOver(connection, cloud, hash)
            // Grows before anything of the old connection is touched, so a failure the change caused is always seen here.
            if (problem == null || connectionChanges.value == connection) return problem
        }
    }

    /**
     * [fetchBody] over the [connection]th connection, [cloud]. It runs in [scope] and answers once the text is stored: the
     * reader that asked moves on at that moment, and neither storing the other texts of the same file nor indexing them all
     * may depend on it. A reader that moves on before that stops the fetch — but not once the text is being stored, since it
     * may have moved on by seeing it.
     */
    private suspend fun fetchBodyOver(connection: Int, cloud: CloudStorage, hash: String): BodyProblem? {
        val answer = CompletableDeferred<BodyProblem?>()
        val storing = MutableStateFlow(false)
        val work = scope.launch {
            try {
                untilConnectionChanges(connection) {
                    answer.complete(
                        engine.fetchOpenedBody(
                            cloud, hash,
                            onStore = { storing.value = true },
                            onStored = { hashes -> if (hash in hashes) answer.complete(null) },
                        ),
                    )
                }
            } finally {
                if (storing.value) indexOpenedBody()
            }
        }
        // Stopped by a change of the connection, which the caller sees, or because the app is ending.
        work.invokeOnCompletion { answer.complete(BodyProblem.UNREACHABLE) }
        try {
            return answer.await()
        } finally {
            if (!answer.isCompleted && !storing.value) work.cancel()
        }
    }

    /** In a job of its own, so that a stopped [fetchBodyOver] still has what it stored indexed. */
    private fun indexOpenedBody() {
        scope.launch {
            runCatchingUnlessCancelled { engine.indexOpenedBody() }
                .onFailure { Log.warn(TAG, "Indexing an opened article's text failed; the next sync retries it", it) }
        }
    }

    /** Whether a cloud provider is connected now. */
    fun isConnected(): Boolean = cloudProvider() != null

    /**
     * True while the cloud DB is known-unusable and automatic syncing is therefore paused (see
     * [sync]). Deliberately in-memory, not persisted: a process restart is a free, honest retry
     * (another device may have reset the cloud in the meantime), and suppressing repeated failures
     * within one running process — the entire point, since every debounced write and every
     * background cycle would otherwise re-download the same unusable file, re-run the merge, and
     * re-raise the same notification — needs nothing more durable than that.
     */
    val autoSyncSuspended: StateFlow<Boolean> = _autoSyncSuspended

    /**
     * The step the currently-running (or most recently finished) sync is on. Mirrors [_syncPhase],
     * which every phase transition writes under [mutex] — see [SyncPhase] for why that ordering
     * matters. The cloud-sync settings tab pairs this with [ActivitySnapshot.syncing] (from
     * [ActivityCenter.activity], via `SettingsViewModel`) to show live progress text on the
     * connected provider's row.
     */
    val syncPhase: StateFlow<SyncPhase> = _syncPhase

    /**
     * True while an [SyncTrigger.AUTOMATIC] sync was held back because the current network does not
     * allow it ([NetworkUsagePolicy.automaticSyncScope] — a metered network under
     * [works.merc.keryx.app.core.MeteredSyncMode.NEVER], or the OS's data-saving mode), or stopped
     * before a bulk transfer the network allows only deltas for ([SyncOutcome.DeferredForBulkTransfer]),
     * and the network has not allowed what it needs since ([requiredScope]). While it is true, a
     * waiter schedules a sync the moment the network allows that (and drops the flag then); Android
     * additionally hands the deferred sync to a `WorkManager` job constrained to a network it can use,
     * so it also happens with the app closed.
     *
     * Deliberately in-memory, like [autoSyncSuspended]: the pending changes themselves are persisted
     * in `sync_outbox`, so the next sync that is allowed sends every change made in the meantime. Also cleared by a successful sync (a manual one included) unless
     * another sync was deferred while it ran, when automatic syncing becomes suspended, and by
     * [clearSyncFailureState]. A sync that fails after the network allowed it reports through
     * [lastSyncError] instead, so the flag never claims a wait that nothing is performing.
     */
    val syncDeferredForNetwork: StateFlow<Boolean> = _syncDeferredForNetwork

    /**
     * Clears everything tied to the current cloud connection — the mirrored failure reason, the
     * automatic-sync pause, and the delta sync's bookkeeping (recording off; the `ks_*` keys, the
     * outbox, the applied names, the cursors and a saved send gone — see "Joining, Reset,
     * Disconnect" in sync-architecture.md) — when the connection is being torn down, so a
     * subsequently-connected provider does not inherit any of it. Its first sync joins afresh.
     *
     * The feeds' raw folder assignments (`ks_feed_folder_raw`) are kept: they are this device's
     * data — what `feeds.folder_id` is resolved from and what a send carries — not a record of the
     * old provider's files.
     *
     * Runs under [mutex], the same lock [sync] holds: without it, a sync already past its commit
     * could re-write the bookkeeping *after* this cleared it, handing the next connection the old
     * provider's identity and cursors — or turn recording back on while local-only. A sync or reset
     * holding it, or queued for it ahead of this call, is stopped rather than waited out
     * ([untilTornDown]): one transfer may take [works.merc.keryx.app.core.CLOUD_TRANSFER_TIMEOUT_MS].
     *
     * @param change What the disconnect or connect changes of the connection itself (its credentials, the selected
     * provider), run under the same lock once everything is cleared: no sync runs beside it, so none meets credentials
     * that are half gone, or starts with one account's and goes on with another's.
     * @param changeEvenIfNotCleared whether [change] runs even when clearing the bookkeeping failed (a full disk), whose
     * failure is thrown afterwards. For a disconnect: the credentials must not stay usable because of it, and the next
     * connect clears the bookkeeping before it goes on. A connect must not go on with what is left of the old one.
     */
    suspend fun clearSyncFailureState(changeEvenIfNotCleared: Boolean = false, change: suspend () -> Unit = {}) {
        teardowns.update { it + 1 }
        try {
            mutex.withLock {
                connectionMutex.withLock {
                    connectionChanges.update { it + 1 }
                    _lastSyncError.value = null
                    _lastSyncAuthFailed.value = false
                    _autoSyncSuspended.value = false
                    retries.cancel()
                    _completedReceives.update { CompletedReceives(it.connection + 1, count = 0) }
                    try {
                        try {
                            engine.clearConnectionState()
                        } catch (e: Throwable) {
                            if (changeEvenIfNotCleared) changeDroppingDeferral(change)
                            throw e
                        }
                        changeDroppingDeferral(change)
                    } finally {
                        // Also when it failed or was cancelled halfway: the connection may be another one by now.
                        connectionChanges.update { it + 1 }
                    }
                }
            }
        } finally {
            teardowns.update { it - 1 }
        }
    }

    /**
     * Runs [change] and drops the old connection's network deferral, as one step under [deferralMutex]: a sync that
     * wants to defer meanwhile waits, and then either finds no connection or records its deferral for the new one, which
     * is thus never dropped with the old one's.
     */
    private suspend fun changeDroppingDeferral(change: suspend () -> Unit) {
        // Not cancellable: a cancelled disconnect still makes its change.
        withContext(NonCancellable) { deferralMutex.lock() }
        try {
            change()
        } finally {
            dropDeferral()
            deferralMutex.unlock()
        }
    }

    /**
     * Runs [block], a sync's or reset's work under [mutex], and returns its value — or `null` once the connection is
     * being torn down ([teardowns]), having cancelled it (or not started it). The caller itself is not cancelled. A
     * cancelled sync leaves only what any interrupted one may, and the teardown clears its bookkeeping next.
     */
    private suspend fun <T : Any> untilTornDown(block: suspend () -> T): T? = until({ teardowns.first { it > 0 } }, block)

    /**
     * [untilTornDown] for work outside [mutex], which a teardown does not wait for: stopped once the connection is no
     * longer the one that [connectionChanges] was [connection] for, however quickly the teardown went by.
     */
    private suspend fun <T : Any> untilConnectionChanges(connection: Int, block: suspend () -> T): T? =
        until({ connectionChanges.first { it != connection } }, block)

    private suspend fun <T : Any> until(stopped: suspend () -> Unit, block: suspend () -> T): T? = coroutineScope {
        val work = async(start = CoroutineStart.LAZY) { block() }
        var tornDown = false
        // Level-triggered, so a teardown that began before this one started is seen too.
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            stopped()
            tornDown = true
            work.cancel()
        }
        try {
            work.await()
        } catch (e: CancellationException) {
            // The caller's own cancellation, or a failure of [block] cancelling this scope, goes on as itself.
            currentCoroutineContext().ensureActive()
            if (!tornDown) throw e
            Log.info(TAG, "Sync stopped: the connection is being torn down")
            null
        } finally {
            watcher.cancel()
        }
    }

    /** Whether anything is waiting to be sent — see [unsyncedChanges]. */
    private fun hasPendingChanges(): Boolean = unsyncedChanges.value || engine.hasPendingChanges()

    private fun debounceWindowMs(): Long = if (soonRequested.value) SYNC_DEBOUNCE_MS else DEFERRED_SYNC_DEBOUNCE_MS

    /**
     * Schedules a debounced cloud synchronization.
     */
    override fun scheduleSync() = schedule(soon = true)

    /** Schedules a sync after [DEFERRED_SYNC_DEBOUNCE_MS] of quiet — see [SyncScheduler.scheduleDeferredSync]. */
    override fun scheduleDeferredSync() = schedule(soon = false)

    private fun schedule(soon: Boolean) {
        if (cloudProvider() == null) return
        if (_autoSyncSuspended.value) return
        unsyncedChanges.value = true
        if (soon) soonRequested.value = true
        syncSignals.trySend(Unit)
    }

    /**
     * [flushPendingSync] for a mobile app leaving the foreground, except when it left only because it
     * sent the user to another app itself (opening an article in the browser — see
     * [ExternalAppLaunch]): that would write one delta per article read that way. The
     * changes stay pending for the long window, the next sync, or the next real exit.
     */
    suspend fun flushOnLeavingForeground() {
        if (ExternalAppLaunch.consumeLaunched()) return
        flushPendingSync()
    }

    /**
     * Syncs now if local changes are still waiting for a debounce window, and returns once that
     * sync has finished; does nothing otherwise. Called when the app leaves the foreground, so
     * deferred reading-state changes reach other devices without waiting out their long window.
     *
     * A sync already in flight is waited out first: it cleared the flag when it started, so checking
     * at once would return while its upload is still running — and on iOS the caller ends its
     * background task on return, letting the OS suspend that upload. Should that sync fail or be
     * cancelled (iOS cancels the refresh cycle's on backgrounding), it restores the flag, and this
     * flush sends the changes itself.
     *
     * Before that, local writes still queued ([pendingLocalWrites] — a global setting changed, or a
     * feed-list action, just before leaving) are waited for, for at most [LOCAL_WRITES_FLUSH_WAIT_MS]:
     * such a write schedules its sync only once it runs, so checking first would miss it. A sync the
     * write's own schedule starts meanwhile is then waited out like any other.
     */
    suspend fun flushPendingSync() {
        withTimeoutOrNull(LOCAL_WRITES_FLUSH_WAIT_MS) { pendingLocalWrites.awaitIdle() }
        mutex.withLock { }
        if (!hasPendingChanges()) return
        sync(SyncTrigger.AUTOMATIC)
    }

    /**
     * Synchronizes the local database with the cloud provider.
     *
     * @param trigger Who is asking. [SyncTrigger.AUTOMATIC] is skipped (returning [Result.Ok]) while
     * [autoSyncSuspended] is true, so a known-unusable cloud DB does not get re-downloaded and
     * re-merged on every debounced write or background cycle, and is deferred (also returning
     * [Result.Ok], see [syncDeferredForNetwork]) while the current network does not allow it — or
     * stops before a bulk transfer where the network allows only deltas
     * ([AutoSyncScope.NO_BULK_TRANSFER]), returning [Result.Ok] and deferring the rest the same way;
     * [SyncTrigger.MANUAL] (the default) always runs in full, so a person who explicitly asked for a
     * sync always gets a real attempt.
     * @return The synchronization result — a [SchemaVersionException] also for a sync that completed while a generation
     * this device left holds a file only a newer build can merge, left unseen ([SyncOutcome.CompletedNeedingUpdate]):
     * every sync returns it while that file awaits an update there — even when the listing omits it but it is found by
     * name, or its lookup fails — until it is merged or gone, or the app is updated; also while this device is back in that
     * generation (the pointer naming it again), and the self-repair of a retired generation whose sync replaced it.
     */
    suspend fun sync(trigger: SyncTrigger = SyncTrigger.MANUAL): Result<Unit> = runSync(trigger, allTextsOver = null)

    /**
     * A manual [sync] that fetches the texts of deleted articles as well, which otherwise stay in the cloud until the article is
     * visible again: for a user about to leave this cloud storage ([countMissingTexts]). [connection] is the one
     * ([CompletedReceives.connection]) the user chose that for, and it runs over no other: it may have to wait, and another
     * account may be connected once it can run. Then it does nothing, returning [Result.Ok].
     */
    suspend fun syncForAllTexts(connection: Int): Result<Unit> = runSync(SyncTrigger.MANUAL, allTextsOver = connection)

    /** Schedules or drops the retry as the [outcome] of a finished sync asks for; called inside [mutex]. */
    private fun settleRetry(outcome: Result<SyncOutcome>) {
        val again = when (outcome) {
            is Result.Ok -> outcome.value is SyncOutcome.LeftRowsToSend
            is Result.Err -> outcome.exception.isRetryableSyncFailure
        }
        if (again) retries.schedule() else retries.cancel()
    }

    /**
     * [sync], or [syncForAllTexts] over the connection [allTextsOver].
     *
     * @param isRetry whether this is a failed sync tried again by [retries], which reports no failure the user has been told already.
     */
    private suspend fun runSync(trigger: SyncTrigger, allTextsOver: Int?, isRetry: Boolean = false): Result<Unit> {
        // Read afresh before each bulk transfer: the network may change while the sync runs.
        val bulkTransferAllowed: suspend () -> Boolean = if (trigger == SyncTrigger.AUTOMATIC) {
            if (_autoSyncSuspended.value) {
                Log.info(TAG, "Automatic sync skipped: cloud data is unusable until it is reset")
                // Nothing will resume a deferral while automatic syncing is suspended.
                clearNetworkDeferral()
                return Result.Ok(Unit)
            }
            // Nothing to defer with no provider connected; syncLocked() would skip it anyway. The provider
            // is looked up only once a deferral is otherwise due, so an unrestricted network never asks.
            val scope = automaticSyncScopeFlow().first()
            if (scope == AutoSyncScope.NONE && cloudProvider() != null) {
                Log.info(TAG, "Automatic sync deferred: the current network does not allow it")
                deferUntilNetworkAllows(AutoSyncScope.NO_BULK_TRANSFER)
                return Result.Ok(Unit)
            }
            if (scope != AutoSyncScope.FULL && deferralMutex.withLock { receiveDeferralPending } && cloudProvider() != null) {
                Log.info(TAG, "Automatic sync deferred: an earlier one waits for a bulk transfer this network does not allow")
                deferUntilNetworkAllows(AutoSyncScope.FULL)
                return Result.Ok(Unit)
            }
            { automaticSyncScopeFlow().first() == AutoSyncScope.FULL }
        } else {
            { true }
        }
        // The gate and the failure text are written inside the lock, not after it: they are two of
        // the four fields clearSyncFailureState() clears, and it takes the same lock so a
        // disconnect can never be undone by a sync that was already in flight. So is the network
        // deferral this sync raises or clears: recorded after the lock were released, it could land
        // after a later sync (a manual one, say) had already settled everything this one left.
        return activityCenter.trackSync {
            mutex.withLock {
                // Under the lock a change of the connection takes too, so it cannot change after this.
                if (allTextsOver != null && completedReceives.value.connection != allTextsOver) {
                    Log.info(TAG, "Sync skipped: the connection it was asked for is no longer the current one")
                    return@withLock Result.Ok(Unit)
                }
                // Read inside the lock: a deferral recorded by the sync ahead of this one belongs to
                // what this sync is about to do, so it clears it; one raised while this runs does not.
                val deferralAtStart = deferralMutex.withLock { deferralGeneration }
                // Cleared before the delta is built, so a change made during this sync re-arms
                // it; restored on every exit but success (an error result, a throw, a cancellation)
                // so a sync that uploaded nothing doesn't drop pending changes.
                val hadUnsyncedChanges = unsyncedChanges.getAndUpdate { false }
                var completed = false
                try {
                    // Stopped by a disconnect, which clears whatever this sync would have reported.
                    val outcome = untilTornDown { syncLocked(allTextsOver != null, bulkTransferAllowed) } ?: return@withLock Result.Ok(Unit)
                    settleRetry(outcome)
                    val completedValue = (outcome as? Result.Ok)?.value
                    completed = completedValue == SyncOutcome.Completed || completedValue is SyncOutcome.CompletedNeedingUpdate
                    // A sync stopped before a bulk transfer, or with rows left to send, did reach the cloud: as far as errors go it
                    // succeeded (the reason shown clears, a suspension lifts). It may not have sent
                    // everything, though, so the pending flag is restored as on a failure.
                    val result = outcome.map { }
                    updateAutoSyncGate(result)
                    // A completed sync that met a left generation's file only a newer build can merge is
                    // reported — and returned — as that sync failing with it would be: the user is asked to
                    // update the app (no reset), while everything else counts as the completion it was.
                    // So is one that also left rows to send.
                    val needsUpdate = when (completedValue) {
                        is SyncOutcome.CompletedNeedingUpdate -> completedValue.cause
                        is SyncOutcome.LeftRowsToSend -> completedValue.needsUpdate
                        else -> null
                    }
                    val reported = needsUpdate?.let { Result.Err(it) } ?: result
                    emitErrorNotification(reported, isRetry)
                    // Not cancellable: once the sync has completed, a cancellation arriving here
                    // must not skip the withdrawal (the lock wait would throw) and leave a warning
                    // up that "no sync for a day" no longer justifies. Only short lock waits.
                    withContext(NonCancellable) {
                        settleNetworkDeferral(outcome, deferralAtStart)
                        // Whatever was deferred meanwhile, a sync just completed (and recorded
                        // last_synced_at), so "no sync for a day" no longer holds.
                        if (completed) deferralMutex.withLock { withdrawDeferralWarning() }
                    }
                    reported
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    retries.schedule()
                    throw e
                } finally {
                    if (!completed && hadUnsyncedChanges) unsyncedChanges.value = true
                    _syncPhase.value = SyncPhase.IDLE
                }
            }
        }
    }

    /** Records what a finished sync leaves of the network deferral; called inside [mutex]. */
    private suspend fun settleNetworkDeferral(outcome: Result<SyncOutcome>, deferralAtStart: Int) {
        when {
            outcome is Result.Ok && outcome.value is SyncOutcome.DeferredForBulkTransfer -> {
                Log.info(TAG, "Automatic sync stopped before a bulk transfer; waiting for a network that allows it")
                beforeDeferralRecorded?.invoke()
                deferUntilNetworkAllows(AutoSyncScope.FULL, stoppedAt = outcome.value.stage)
            }
            // Not completed, so a sync still waiting for the network goes on waiting, to send the rest. The receive is done,
            // though: nothing keeps another automatic sync from exchanging changes meanwhile.
            outcome is Result.Ok && outcome.value is SyncOutcome.LeftRowsToSend ->
                deferralMutex.withLock { receiveDeferralPending = false }
            outcome is Result.Ok -> clearNetworkDeferral(onlyIfGeneration = deferralAtStart)
            // A failure that suspends automatic syncing leaves nothing to resume the deferral.
            _autoSyncSuspended.value -> clearNetworkDeferral()
        }
    }

    /**
     * Marks a sync as deferred for the network until it allows at least [required] ([requiredScope]
     * keeps the strongest requirement of the deferral), and starts — once, however many syncs get
     * deferred meanwhile — a waiter that schedules a sync as soon as [automaticSyncScopeFlow] reaches
     * that, at which point the deferral is over (the flag drops): the sync it schedules either runs,
     * and reports its own failure, or is deferred anew should the network turn restrictive again first.
     *
     * @param stoppedAt Where a sync that stopped before a bulk transfer got to ([receiveDeferralPending]);
     * `null` for a sync deferred before it started, which leaves that as it is.
     */
    private suspend fun deferUntilNetworkAllows(required: AutoSyncScope, stoppedAt: DeferralStage? = null) {
        deferralMutex.withLock {
            // A disconnect may have landed since the caller looked; it must not be undone.
            if (cloudProvider() == null) return
            deferralGeneration++
            if (required > requiredScope.value) requiredScope.value = required
            if (stoppedAt != null) receiveDeferralPending = stoppedAt == DeferralStage.RECEIVE
            _syncDeferredForNetwork.value = true
            if (deferredSyncWaiter?.isActive != true) deferredSyncWaiter = scope.launch {
                val self = currentCoroutineContext()[Job]
                while (true) {
                    // The scope the network allows once it reaches what the deferral needs. A gate flow
                    // that completes without ever allowing that leaves nothing to schedule.
                    val allowed = combine(automaticSyncScopeFlow(), requiredScope) { network, needed ->
                        network.takeIf { it >= needed }
                    }.firstOrNull { it != null } ?: return@launch
                    val decision = deferralMutex.withLock {
                        when {
                            deferredSyncWaiter !== self -> WaiterDecision.STALE
                            // A stronger deferral was raised after the value above was seen: keep waiting.
                            allowed < requiredScope.value -> WaiterDecision.KEEP_WAITING
                            else -> {
                                _syncDeferredForNetwork.value = false
                                requiredScope.value = AutoSyncScope.NO_BULK_TRANSFER
                                receiveDeferralPending = false
                                deferredSyncWaiter = null
                                WaiterDecision.SCHEDULE
                            }
                        }
                    }
                    when (decision) {
                        WaiterDecision.STALE -> return@launch
                        WaiterDecision.KEEP_WAITING -> continue
                        WaiterDecision.SCHEDULE -> {
                            Log.info(TAG, "Network allows automatic sync again; scheduling the deferred sync")
                            scheduleSync()
                            return@launch
                        }
                    }
                }
            }
            // Last, so that a failing check can never leave the deferral half-recorded. Checked on
            // every deferral, not only the one that starts the waiter: the deferral can outlast the
            // warning threshold while one waiter keeps waiting.
            warnIfDeferredLong()
        }
    }

    private enum class WaiterDecision { STALE, KEEP_WAITING, SCHEDULE }

    /**
     * Drops the deferral: nothing is pending any more (a sync took over, or the connection is gone).
     *
     * @param onlyIfGeneration When set, does nothing if another sync was deferred since that
     * [deferralGeneration] was read.
     */
    private suspend fun clearNetworkDeferral(onlyIfGeneration: Int? = null) {
        deferralMutex.withLock {
            if (onlyIfGeneration != null && onlyIfGeneration != deferralGeneration) return
            dropDeferral()
        }
    }

    /** [clearNetworkDeferral]'s work; must be called while holding [deferralMutex]. */
    private fun dropDeferral() {
        _syncDeferredForNetwork.value = false
        requiredScope.value = AutoSyncScope.NO_BULK_TRANSFER
        receiveDeferralPending = false
        deferredSyncWaiter?.cancel()
        deferredSyncWaiter = null
        withdrawDeferralWarning()
    }

    /**
     * Posts the [NotificationText.SyncDeferredLong] warning when none is up yet and the last
     * completed sync is at least [SYNC_DEFERRAL_WARNING_MS] old. A device that has never completed a
     * sync gets none. Must be called while holding [deferralMutex]: the read of `last_synced_at` and
     * the post form one step that a completing sync's [withdrawDeferralWarning] cannot split, so a
     * warning judged on a stale value is never posted after the sync that made it stale withdrew it.
     */
    private suspend fun warnIfDeferredLong() {
        if (deferralWarningId != null) return
        // Best-effort (docs/error-design.md): a failed read only skips the warning, and the next
        // deferral checks again. Throwing would break recording the deferral and starting the waiter.
        val lastSynced = runCatchingUnlessCancelled { lastSyncedAt() }
            .onFailure { e -> Log.warn(TAG, "Could not read the last sync time for the deferral warning", e) }
            .getOrNull() ?: return
        val now = clock.nowMillis()
        if (now - lastSynced < SYNC_DEFERRAL_WARNING_MS) return
        beforeDeferralWarningPosted?.invoke()
        val notification = newNotification(
            level = AppNotificationLevel.WARNING,
            text = NotificationText.SyncDeferredLong,
            nowMillis = now,
            action = AppNotificationAction.ShowSettingsTab(SETTINGS_TAB_CLOUD_SYNC),
        )
        notificationCenter.addCoalescing(notification)
        deferralWarningId = notification.id
    }

    /**
     * Withdraws the [NotificationText.SyncDeferredLong] warning, if one is up. Must be called while
     * holding [deferralMutex].
     */
    private fun withdrawDeferralWarning() {
        val id = deferralWarningId ?: return
        notificationCenter.dismiss(id)
        deferralWarningId = null
    }

    /**
     * Pauses automatic syncing once a sync fails with [CloudDataIncompatibleException], and
     * resumes it the moment a sync (or a reset) succeeds. [SchemaVersionException] is deliberately
     * left out: it is equally permanent, but its fix is "update the app", and silencing background
     * syncing would hide the moment a newly-installed version starts working again.
     */
    private fun updateAutoSyncGate(result: Result<Unit>) {
        when {
            result is Result.Err && result.exception is CloudDataIncompatibleException ->
                _autoSyncSuspended.value = true
            result is Result.Ok -> _autoSyncSuspended.value = false
        }
    }

    /**
     * Resets the cloud sync data — the recovery path for cloud data this app cannot use (see
     * "Resetting (Archiving) Cloud Data" in sync-architecture.md). Deletes nothing: this device joins
     * a new generation, uploads its full state as that generation's base, and replaces the pointer
     * with a revision check; the previous generation's files stay in place, unread, as the archive.
     * Every other device then rejoins with its own full send. A pre-delta `keryx.db.gz` that is not
     * the stub (corrupt, a full database) is then archived as a `.bak` and replaced by the stub, so it
     * no longer blocks syncing.
     *
     * A reset that waited for the lock while the connection was removed or replaced does nothing and fails: it was asked for
     * the connection there was, so it must not discard the data of the one there is now.
     *
     * @return A successful result when the new generation is in place; otherwise the failure.
     */
    suspend fun resetCloudData(): Result<Unit> {
        // Read before the provider: a change between the two reads then stops the reset too.
        val changesBefore = connectionChanges.value
        val cloud = cloudProvider() ?: return Result.Ok(Unit)
        // Gate and failure text written inside the lock, same reason as in sync().
        return activityCenter.trackSync {
            mutex.withLock {
                if (connectionChanges.value != changesBefore) {
                    Log.info(TAG, "Reset stopped: the connection it was asked for has changed")
                    return@withLock Result.Err(CloudStorageException("Reset stopped: the connection has changed"))
                }
                try {
                    // A reset past its pointer write is carried through ([DeltaSync.reset]), so its outcome is told apart from
                    // one stopped before it. Either way there is no connection left to show an error or a notification for.
                    var carriedOut: Result<Unit>? = null
                    val result = untilTornDown { engine.reset(cloud).also { carriedOut = it } }
                        ?: return@withLock carriedOut
                            ?: Result.Err(CloudStorageException("Reset stopped: the connection is being torn down"))
                    // A failed reset is never done again by itself: only the user may ask for one.
                    if (result is Result.Ok) retries.cancel()
                    updateAutoSyncGate(result)
                    emitErrorNotification(result)
                    // A successful reset recorded last_synced_at, so "no sync for a day" no longer
                    // holds. Not cancellable for the same reason as in sync(): a cancellation
                    // arriving at the lock wait must not leave the warning up.
                    if (result is Result.Ok) {
                        withContext(NonCancellable) { deferralMutex.withLock { withdrawDeferralWarning() } }
                    }
                    result
                } finally {
                    _syncPhase.value = SyncPhase.IDLE
                }
            }
        }
    }

    /**
     * Publishes a notification for sync failures that require user attention, and mirrors the same
     * failure into [lastSyncError] so the settings screen can show why sync is currently broken even
     * after the notification is dismissed.
     *
     * Sync conflicts are excluded because they are handled internally (and so leave [lastSyncError]
     * as it was — they are not a user-visible failure either way).
     *
     * @param result The outcome of the sync operation.
     * @param isRetry whether it was a sync tried again by itself: failing for the reason already in [lastSyncError], it
     * notifies of nothing new, so a notification the user has dismissed does not come back with every try.
     */
    private suspend fun emitErrorNotification(result: Result<Unit>, isRetry: Boolean = false) {
        if (result is Result.Err && result.exception !is SyncConflictException) {
            val reason = result.exception.syncErrorKind
            if (isRetry && _lastSyncError.value == reason) return
            _lastSyncError.value = reason
            _lastSyncAuthFailed.value = reason == ErrorKind.CLOUD_AUTH
            notificationCenter.addCoalescing(
                newNotification(
                    level = AppNotificationLevel.ERROR,
                    text = NotificationText.SyncFailed(reason),
                    nowMillis = clock.nowMillis(),
                    action = nextActionFor(result.exception),
                ),
            )
        } else if (result is Result.Ok) {
            // Sync works again — drop the stale reason (a SyncConflictException, handled internally,
            // deliberately falls through both branches and changes nothing).
            _lastSyncError.value = null
            _lastSyncAuthFailed.value = false
        }
    }

    /**
     * Selects the user action associated with a sync failure.
     *
     * @return The action for resolving the failure.
     */
    private fun nextActionFor(exception: KeryxException): AppNotificationAction = when (exception) {
        is CloudDataIncompatibleException -> AppNotificationAction.ResetCloudData
        is SchemaVersionException -> AppNotificationAction.ShowSettingsTab(SETTINGS_TAB_UPDATES)
        is FeedFetchException, is FeedParseException, is FeedDiscoveryException, is FeedTimeoutException,
        is FeedNotFoundException, is CloudAuthException, is CloudStorageException, is SyncConflictException,
        is UpdateException, is NextcloudServerException, is NoFeedOnSiteException,
        -> AppNotificationAction.ShowSettingsTab(SETTINGS_TAB_CLOUD_SYNC)
    }

    /**
     * Synchronizes the local database with the cloud database — the delta flow ("Sync Flow" in
     * sync-architecture.md), run by [engine], which stops before a bulk transfer once
     * [bulkTransferAllowed] says no.
     */
    private suspend fun syncLocked(hiddenBodiesToo: Boolean, bulkTransferAllowed: suspend () -> Boolean): Result<SyncOutcome> {
        val cloud = cloudProvider() ?: run {
            Log.info(TAG, "Sync skipped: no cloud provider connected")
            return Result.Ok(SyncOutcome.Completed)
        }
        return engine.sync(cloud, hiddenBodiesToo, bulkTransferAllowed)
    }

    private fun setSyncState(key: String, value: String) {
        db.sync_stateQueries.upsert(key, value)
    }

    private fun getSyncState(key: String): String? =
        db.sync_stateQueries.get(key).executeAsOneOrNull()

    fun lastSyncedAt(): Long? = getSyncState(SYNC_STATE_LAST_SYNCED_AT)?.toLongOrNull()

    private companion object {
        const val TAG = "Sync"
    }
}

/** [SyncRepository.completedReceives]: [count] receives have finished over the [connection]th connection of this process. */
data class CompletedReceives(val connection: Int, val count: Int) {
    /** Whether a receive has finished over this connection since [earlier], which may be an earlier connection's. */
    fun anySince(earlier: CompletedReceives): Boolean =
        count > (if (connection == earlier.connection) earlier.count else 0)
}
