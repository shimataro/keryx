package works.merc.keryx.app.presentation.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import works.merc.keryx.app.core.CloudStorageAvailability
import works.merc.keryx.app.core.CloudStorageType
import works.merc.keryx.app.core.ErrorKind
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.MeteredSyncMode
import works.merc.keryx.app.core.runCatchingUnlessCancelled
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.domain.ActivityCenter
import works.merc.keryx.app.domain.CloudConnectRequest
import works.merc.keryx.app.domain.CloudConnectionService
import works.merc.keryx.app.domain.CloudSession
import works.merc.keryx.app.domain.SettingsRepository
import works.merc.keryx.app.domain.SyncRepository
import works.merc.keryx.app.domain.awaitCancellableConnect
import works.merc.keryx.app.data.local.LocalSettings
import works.merc.keryx.app.platform.NetworkConditionMonitor
import works.merc.keryx.app.platform.UnrestrictedNetworkConditionMonitor
import works.merc.keryx.app.presentation.DerivedStateFlow
import works.merc.keryx.app.presentation.ManualSync
import works.merc.keryx.app.presentation.ManualSyncEdge
import works.merc.keryx.app.presentation.derived
import works.merc.keryx.app.presentation.formatTimestamp

/**
 * The settings screen's cloud-sync state and actions: connecting/disconnecting/switching/
 * reconnecting a provider, resetting cloud data, and running a manual sync — shared with the
 * SwiftUI app (via `KeryxSdk.cloudSyncController`) so both UIs follow the same connect →
 * complete-connect → initial-sync ordering. Also the one [ManualSync]: Home's toolbar button and
 * the Feed menu's "Sync now" run [syncNow] and follow [canSyncNow] exactly like this tab's own
 * button does. Split out of what was `SettingsViewModel` (see `.claude/CLAUDE.md`'s "Apple
 * Native Apps (SwiftUI)" in `docs/app-architecture.md`); [SettingsViewModel] in `:composeApp` now
 * wraps this rather than owning the logic itself.
 */
class CloudSyncController(
    private val cloudSession: CloudSession,
    private val syncRepository: SyncRepository,
    private val cloudConnectionService: CloudConnectionService,
    private val activityCenter: ActivityCenter,
    // Watched for provider changes made outside this controller (see [connectedType]).
    private val settingsRepository: SettingsRepository,
    // Token store / sync touch the OS Keychain (macOS shells out to `security`, which may
    // block and show an authorization dialog), so keep them off the Main/EDT dispatcher.
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    // Whether this platform reports metered networks at all (see [meteredSettingSupported]).
    networkConditionMonitor: NetworkConditionMonitor = UnrestrictedNetworkConditionMonitor,
    // The build's configured providers; a test pins its own list so it does not depend on the
    // build's OAuth keys.
    availableCloudTypes: List<CloudStorageType> = CloudStorageAvailability.available,
) : ViewModel(), ManualSync {

    /** Cloud providers configured in this build, in display order. */
    val availableCloudTypes: List<CloudStorageType> = availableCloudTypes

    /** The provider selection [connectedType]'s initial value was read against. */
    private val initialCloudStorageTypeId = settingsRepository.localSettings.value.cloudStorageType

    /**
     * The currently-connected provider, or null (local-only). At most one at a time.
     *
     * This controller's own connect / disconnect / switch paths write it directly, so the row
     * updates the instant they finish; it is also re-derived from [CloudSession.connectedType]
     * whenever the persisted provider selection (`cloudStorageType`) changes, because a provider
     * can be connected or disconnected by code that never goes through this controller — the
     * first-run setup screen's own connect (`SetupController`), most importantly, which on desktop
     * runs while this controller already exists. Without that, [canSyncNow] would stay false and
     * the cloud-sync tab would show "not connected" until the app restarted.
     *
     * Seeded synchronously, once, at construction (one secure-store read), so the first frame
     * already shows the real connection state; every later re-read runs on [dispatcher].
     */
    private val _connectedType = MutableStateFlow(cloudSession.connectedType())
    val connectedType = _connectedType.asStateFlow()

    /**
     * Counts every write of [_connectedType] ([setConnectedType]), so a read of the connection that
     * was in flight across one can tell its result is stale (see [readSettledConnectedType]). Read
     * and written on the Main dispatcher only, like [lastSyncedAtRevision].
     */
    private var connectionRevision = 0

    /** Counts [forgetLastSyncedAt] calls, so a last-synced read requested before one is dropped (see [refreshLastSyncedAt]). */
    private var lastSyncedAtRevision = 0

    /** The provider whose connect flow is currently running, or null. */
    private val _connectingType = MutableStateFlow<CloudStorageType?>(null)
    val connectingType: StateFlow<CloudStorageType?> = _connectingType.asStateFlow()

    /** The provider whose connect-time initial sync is running, or null (see [connect]). */
    private val _initialSyncingType = MutableStateFlow<CloudStorageType?>(null)
    val initialSyncingType: StateFlow<CloudStorageType?> = _initialSyncingType.asStateFlow()

    /** The provider whose last connect attempt failed, or null. */
    private val _connectFailedType = MutableStateFlow<CloudStorageType?>(null)
    val connectFailedType: StateFlow<CloudStorageType?> = _connectFailedType.asStateFlow()

    private var authorizationJob: Job? = null

    /** True only while actively waiting on the OAuth browser redirect for [connectingType]. */
    private val _canCancelConnect = MutableStateFlow(false)
    val canCancelConnect = _canCancelConnect.asStateFlow()

    /** True while a "reset cloud data" (delete + fresh re-upload) is running. */
    private val _resetting = MutableStateFlow(false)
    val resetting = _resetting.asStateFlow()

    private val _lastSyncedAtText = MutableStateFlow<String?>(null)

    /**
     * Timestamp of the last successful sync, formatted for display. null when never synced or not connected
     * — derived on read from [connectedType], since the stored time outlives a disconnect.
     */
    val lastSyncedAtText: StateFlow<String?> = DerivedStateFlow(
        compute = { _lastSyncedAtText.value.takeIf { _connectedType.value != null } },
        changes = combine(_lastSyncedAtText, _connectedType) { text, type -> text.takeIf { type != null } },
    )

    /**
     * Why the last sync failed, or null when sync is healthy. Mirrors [SyncRepository.lastSyncError],
     * so the cloud-sync tab shows the current reason even after the notification was dismissed.
     * Distinct from [connectFailedType], which only covers a failed connect (OAuth) flow.
     */
    private val _lastSyncError = MutableStateFlow<ErrorKind?>(null)
    val lastSyncError: StateFlow<ErrorKind?> = _lastSyncError.asStateFlow()

    /**
     * Whether [lastSyncError] is an authentication failure specifically. Mirrors
     * [SyncRepository.lastSyncAuthFailed].
     */
    private val _lastSyncAuthFailed = MutableStateFlow(false)
    val lastSyncAuthFailed = _lastSyncAuthFailed.asStateFlow()

    /**
     * [ManualSync.connected]: [connectedType] is non-null. Derived on read (see [canSyncNow]'s
     * init), so it can never disagree with [connectedType] or [canSyncNow].
     */
    override val connected: StateFlow<Boolean> = _connectedType.derived { it != null }

    /**
     * [ManualSync.disabledByAuth]: the same flag as [lastSyncAuthFailed]. [canSyncNowNow] is false
     * whenever it is true, so "disabled because of authorization" never shows on an enabled action.
     */
    override val disabledByAuth: StateFlow<Boolean> = _lastSyncAuthFailed.asStateFlow()

    /**
     * Mirrors [ActivityCenter.activity]'s [works.merc.keryx.app.domain.ActivitySnapshot.syncing] —
     * true for every sync in progress (manual "sync now" on Home, a debounced sync, the background
     * loop, and the connect-time initial sync this controller itself starts), not only the ones
     * this controller initiates. The cloud-sync tab pairs this with [syncPhase] to show live
     * progress on the connected provider's row.
     */
    private val _syncing = MutableStateFlow(activityCenter.activity.value.syncing)
    val syncing = _syncing.asStateFlow()

    /**
     * A request to read again the stored state a sync may have changed.
     *
     * @property number Counts the requests, so that each is a new value.
     * @property lastSyncedAtRevision [CloudSyncController.lastSyncedAtRevision] when it was made.
     */
    private data class PostSyncRead(val number: Int, val lastSyncedAtRevision: Int)

    /**
     * The latest [PostSyncRead], one for each time [syncing]'s collector saw no sync running; null before
     * the first. A [StateFlow], so a request made while an earlier one is still being served is never lost,
     * and any number of those become one read.
     */
    private val postSyncRead = MutableStateFlow<PostSyncRead?>(null)

    /** Mirrors [SyncRepository.syncPhase] — the step the current (or most recent) sync is on. */
    private val _syncPhase = MutableStateFlow(syncRepository.syncPhase.value)
    val syncPhase = _syncPhase.asStateFlow()

    /**
     * Whether to offer the "automatic sync over mobile data" setting
     * ([LocalSettings.meteredSyncMode]) — only where the platform reports metered networks
     * (Android, iOS). Both UIs also show it only while a provider is connected.
     */
    val meteredSettingSupported: Boolean = networkConditionMonitor.supported

    /**
     * The [MeteredSyncMode] in effect ([LocalSettings.effectiveMeteredSyncMode]), for the setting's
     * three-way choice. Written through `PreferencesController.setMeteredSyncMode`, the one setter
     * for it.
     */
    val meteredSyncMode: StateFlow<MeteredSyncMode> = settingsRepository.localSettings.derived { it.effectiveMeteredSyncMode }

    /**
     * True while an automatic sync is waiting for a network that allows it — the connected
     * provider's row says it will sync once on Wi-Fi. Mirrors [SyncRepository.syncDeferredForNetwork];
     * "sync now" stays available meanwhile and clears it by succeeding.
     */
    val syncDeferredForNetwork: StateFlow<Boolean> = syncRepository.syncDeferredForNetwork

    /**
     * The connection ([connectionNumber]) over which [downloadMissingTexts] last ran and left some texts missing, or null. It
     * tells nothing about any other one, however late that download ends.
     */
    private val downloadLeftSomeOver = MutableStateFlow<Int?>(null)

    /** The number of the current connection, a new one after every disconnect and connect, to the same provider too. */
    private fun connectionNumber(): Int = syncRepository.completedReceives.value.connection

    /** True while [disconnect] is tearing down the connected provider — see that function's KDoc. */
    private val _disconnecting = MutableStateFlow(false)
    val disconnecting = _disconnecting.asStateFlow()

    /**
     * Mirrors [works.merc.keryx.app.domain.ActivitySnapshot.idle] — no refresh or sync running
     * anywhere. Gates [canSyncNow] the same way Home's cloud button is gated.
     */
    private val _idle = MutableStateFlow(activityCenter.activity.value.idle)
    val idle = _idle.asStateFlow()

    /**
     * Whether "sync now" is enabled — on every route (see [ManualSync]): a provider is connected,
     * nothing else is running (see [idle]), no connect / switch / disconnect / reset is in flight
     * (each would race the sync), and the last sync did not fail on authorization — a sync then
     * would only repeat that failure, and the row's own "reconnect" is the action that fixes it.
     */
    override val canSyncNow: StateFlow<Boolean>

    /** [canSyncNow]'s condition, read synchronously — what [syncNow]'s own guard checks. */
    private fun canSyncNowNow(): Boolean =
        _connectedType.value != null && _idle.value && _connectingType.value == null && _initialSyncingType.value == null &&
            !_disconnecting.value && !_resetting.value && !_lastSyncAuthFailed.value && !_manualSyncInFlight.value

    /**
     * True while a manual sync started by [syncNow] is in flight. Prevents a second click from
     * racing past [canSyncNow] before the [ActivityCenter] collector updates [idle]: a redundant
     * call would otherwise queue behind the mutex in [syncRepository.sync] and run a second sync
     * once the first finishes.
     */
    private val _manualSyncInFlight = MutableStateFlow(false)

    // Buffered so tryEmit never drops an edge for a collector that is merely slow; a run emits two.
    private val _runs = MutableSharedFlow<ManualSyncEdge>(extraBufferCapacity = 4)
    override val runs: SharedFlow<ManualSyncEdge> = _runs.asSharedFlow()

    init {
        // Derived, not stateIn'd: its value is recomputed from the inputs on every read, so it can
        // never lag them (a stateIn copy would briefly show a stale answer right after an input
        // changed), while collectors still hear about every change.
        val busy = combine(_disconnecting, _resetting, _lastSyncAuthFailed, _manualSyncInFlight) { a, b, c, d -> a || b || c || d }
        canSyncNow = DerivedStateFlow(
            compute = ::canSyncNowNow,
            changes = combine(_connectedType, _idle, _connectingType, _initialSyncingType, busy) { _, _, _, _, _ -> canSyncNowNow() },
        )
    }

    init {
        viewModelScope.launch {
            // Skips the subscription-time replay while it still matches what the initializer above
            // already read, so construction does not pay a second secure-store round trip; any
            // later (or already-different) selection re-reads it. collectLatest: a newer selection
            // supersedes a read still in flight, so a slow read can never land after a newer one.
            var skipUnchanged = true
            settingsRepository.localSettings.map { it.cloudStorageType }.distinctUntilChanged().collectLatest { id ->
                val unchanged = skipUnchanged && id == initialCloudStorageTypeId
                skipUnchanged = false
                if (unchanged) return@collectLatest
                val type = withContext(dispatcher) { cloudSession.connectedType() }
                // Defensive: if a newer selection was persisted while this read ran, its own
                // emission re-reads, and this result may predate a connect/disconnect that already
                // wrote the newer state. collectLatest normally cancels such a read first; this
                // keeps it from landing regardless of the dispatcher's threading.
                if (settingsRepository.localSettings.value.cloudStorageType == id) setConnectedType(type)
            }
        }
        viewModelScope.launch {
            syncRepository.lastSyncError.collect { _lastSyncError.value = it }
        }
        viewModelScope.launch {
            syncRepository.lastSyncAuthFailed.collect { _lastSyncAuthFailed.value = it }
        }
        viewModelScope.launch {
            syncRepository.syncPhase.collect { _syncPhase.value = it }
        }
        viewModelScope.launch {
            // Collects the subscription-time replay too, not just later changes: the property
            // initializer above reads activityCenter.activity.value synchronously at construction,
            // but this launch only starts collecting once viewModelScope actually dispatches it,
            // so the StateFlow's value can have moved on in between. Dropping that replay (as a
            // once-tried `drop(1)` did) would silently swallow a real transition happening in that
            // window. The replay is also what first fills [lastSyncedAtText]: construction does no
            // synchronous DB read of its own, so when no sync is running at subscription time the
            // replayed `false` triggers the initial (off-UI-thread) read.
            //
            // Only mirrors, never reads: a read can wait on a Keychain dialog, and the next sync's start
            // would not show until it returned.
            activityCenter.activity.map { it.syncing }.distinctUntilChanged().collect { isSyncing ->
                _syncing.value = isSyncing
                if (!isSyncing) postSyncRead.update { PostSyncRead((it?.number ?: 0) + 1, lastSyncedAtRevision) }
            }
        }
        viewModelScope.launch {
            // One at a time, so an older read never lands after a newer one.
            postSyncRead.filterNotNull().collect { request ->
                // Guarded: a transient read failure must not kill this long-lived collector (which
                // would silently stop all future last-synced refreshes) or leak as an uncaught
                // exception. Best-effort UI state — log and carry on. Cancellation still propagates.
                runCatchingUnlessCancelled { refreshLastSyncedAt(request.lastSyncedAtRevision) }
                    .onFailure { e -> Log.warn(TAG, "Failed to refresh last-synced time", e) }
                // A sync may have discovered the credentials are permanently gone (e.g.
                // invalid_grant) or that a previously-unreadable store is now empty. Re-read the
                // connection so the row does not stay stale until the next setting change.
                runCatchingUnlessCancelled { setConnectedType(readSettledConnectedType()) }
                    .onFailure { e -> Log.warn(TAG, "Failed to reconcile connection state after sync", e) }
            }
        }
        viewModelScope.launch {
            activityCenter.activity.map { it.idle }.distinctUntilChanged().collect { _idle.value = it }
        }
    }

    /**
     * Runs a manual sync ([SyncRepository.sync]) — for every route, see [ManualSync]. Progress,
     * the new last-synced time and any failure all surface through the state this controller
     * already mirrors ([syncing], [syncPhase], [lastSyncedAtText], [lastSyncError]); [runs] brackets
     * it with a started/finished pair.
     */
    override fun syncNow() {
        runManualSync()
    }

    /**
     * [syncNow]'s work, followed by [then] while no other manual sync can start; false when a sync cannot be started now.
     * [allTextsOver] is [syncLoggingFailure]'s.
     */
    private fun runManualSync(allTextsOver: Int? = null, then: suspend () -> Unit = {}): Boolean {
        if (!canSyncNowNow()) return false
        _manualSyncInFlight.value = true
        viewModelScope.launch {
            try {
                _runs.tryEmit(ManualSyncEdge.Started)
                syncLoggingFailure("Manual sync", allTextsOver)
                then()
            } finally {
                _manualSyncInFlight.value = false
                _runs.tryEmit(ManualSyncEdge.Finished)
            }
        }
        return true
    }

    /**
     * Runs one sync on [dispatcher], logging (rather than propagating) any failure other than
     * cancellation as "[what] failed". With [allTextsOver], it fetches the texts of deleted articles too, and runs over that
     * connection only ([connectionNumber]).
     */
    private suspend fun syncLoggingFailure(what: String, allTextsOver: Int? = null) {
        runCatchingUnlessCancelled {
            withContext(dispatcher) { if (allTextsOver == null) syncRepository.sync() else syncRepository.syncForAllTexts(allTextsOver) }
        }.onFailure { e -> Log.error(TAG, "$what failed", e) }
    }

    /**
     * Connects to the selected cloud storage provider and starts synchronization after successful
     * authorization.
     *
     * Split into two distinct phases against [connectingType] / [initialSyncingType]: OAuth and
     * token save are comparatively quick and cannot yet be exited from mid-flight ([cancelConnect]
     * is the only way out), so every other cloud-storage action on this provider's row stays
     * blocked for that phase. The initial sync that follows is often the longest sync this app ever
     * runs (a first-ever connection merges the *entire* existing cloud database), so it gets its
     * own, looser phase: [initialSyncingType] still blocks "reset"/"switch provider" (both would
     * race the sync still writing to this row), but leaves "disconnect" available throughout, since
     * disconnecting is always a safe exit regardless of what a sync is doing.
     *
     * Does nothing while another connect runs ([claimConnect]), or when it would disconnect another
     * provider ([connectionReplacedBy]): replacing one needs the user's consent, which only [switchTo]
     * carries. Both are checked again here because a UI decides from what it showed at the time: two rows
     * tapped before either is drawn as disabled would otherwise both connect, and the one finishing last
     * would disconnect the other.
     *
     * @param type The cloud storage provider to connect to.
     * @param request What the user supplied first — the checked server address for a provider that
     *   [CloudStorageType.requiresServerUrl]; [CloudConnectRequest.NONE] otherwise.
     */
    fun connect(type: CloudStorageType, request: CloudConnectRequest = CloudConnectRequest.NONE) {
        if (connectionReplacedBy(type) != null || !claimConnect(type)) return
        viewModelScope.launch { runClaimedConnect(type, request) }
    }

    /**
     * Takes [connectingType] for a connect to [type]; false when one is already running, or a [disconnect] is. Held until that
     * connect has saved its selection or failed, so no second one can start from a state the first is
     * about to change, and no disconnect can take away what it connected.
     */
    private fun claimConnect(type: CloudStorageType): Boolean {
        if (_disconnecting.value || !_connectingType.compareAndSet(null, type)) return false
        // It may end with another account connected, which the user was not asked about.
        closeLeaveConfirmation()
        return true
    }

    /**
     * [connect]'s body, once [claimConnect] succeeded; releases that claim.
     *
     * @param replacing The connection to tear down first, which the user agreed to.
     */
    private suspend fun runClaimedConnect(
        type: CloudStorageType,
        request: CloudConnectRequest,
        replacing: CloudStorageType? = null,
    ) {
        val connected = try {
            if (replacing != null) tearDownConnection(replacing)
            _connectFailedType.value = null
            runConnectFlow(type, request)
        } finally {
            _connectingType.value = null
        }
        if (!connected) return
        _initialSyncingType.value = type
        try {
            syncLoggingFailure("Initial sync")
        } finally {
            _initialSyncingType.value = null
        }
    }

    /**
     * Runs the OAuth authorization for [type] and, on success, saves its tokens and marks it
     * connected. Returns whether it succeeded; [connect] runs the initial sync only when it did,
     * and always after this function returns — see [connect]'s KDoc for why sync is deliberately
     * kept out of [connectingType].
     */
    private suspend fun runConnectFlow(type: CloudStorageType, request: CloudConnectRequest): Boolean {
        val flow = cloudSession.connectFlow(type)
        if (flow == null) {
            _connectFailedType.value = type
            return false
        }
        val result = coroutineScope {
            awaitCancellableConnect(
                flow,
                request,
                onJobChange = { authorizationJob = it },
                onCanCancelChange = { _canCancelConnect.value = it },
            )
        } ?: return false
        return when (result) {
            is Result.Ok -> {
                // Saves the tokens and flushes the provider selection to disk before [connect]
                // starts the initial sync — see CloudConnectionService.completeConnect.
                withContext(dispatcher) { cloudConnectionService.completeConnect(type, result.value) }
                // No teardown ran before a connect to the provider still selected but no longer shown as
                // connected, and this authorization may be for another account.
                forgetLastSyncedAt()
                setConnectedType(type)
                true
            }
            is Result.Err -> {
                _connectFailedType.value = type
                false
            }
        }
    }

    fun cancelConnect() {
        authorizationJob?.cancel()
    }

    /**
     * Disconnects [type] and clears everything a subsequent connect must not inherit: the domain
     * state via [CloudConnectionService.tearDown] (tokens, sync failure reason — so a fresh connect
     * doesn't start out showing the old provider's error — and the persisted provider setting),
     * then this controller's connected state and last-synced timestamp. Shared by [disconnect] and
     * [switchTo], which differ only in what runs before/after this teardown.
     */
    private suspend fun tearDownConnection(type: CloudStorageType) {
        withContext(dispatcher) { cloudConnectionService.tearDown(type) }
        forgetLastSyncedAt()
        setConnectedType(null)
    }

    /**
     * Drops the last-synced time, with every read of it already asked for: what is stored belongs to the
     * connection that just ended or was replaced.
     */
    private fun forgetLastSyncedAt() {
        lastSyncedAtRevision++
        _lastSyncedAtText.value = null
    }

    /** The one writer of [_connectedType] after construction: every write moves [connectionRevision]. */
    private fun setConnectedType(type: CloudStorageType?) {
        connectionRevision++
        _connectedType.value = type
    }

    /**
     * Reads [CloudSession.connectedType] on [dispatcher], reading again for as long as the connection
     * changed while the read ran: a connect or disconnect by this controller ([connectionRevision]),
     * or a provider selection persisted by other code. A result read before such a change would
     * otherwise land after it and put the old state back — a disconnected provider shown as
     * connected, or a freshly connected one as not. The caller applies the result without suspending
     * in between, so nothing on Main can change the connection after the check.
     */
    private suspend fun readSettledConnectedType(): CloudStorageType? {
        while (true) {
            val revision = connectionRevision
            val selection = settingsRepository.localSettings.value.cloudStorageType
            val type = withContext(dispatcher) { cloudSession.connectedType() }
            if (revision == connectionRevision && selection == settingsRepository.localSettings.value.cloudStorageType) return type
        }
    }

    /**
     * The provider an action on the connected one applies to, or null when there is none: the one shown as
     * connected, else the persisted selection. The fallback is for a row the user acted on while it was
     * connected, with a confirmation or server dialog open since: a credential store that is briefly
     * unavailable can read as empty (see "Token-store reads" in docs/error-design.md), so the post-sync
     * read can clear [connectedType] under that dialog, and confirming it must not silently do nothing.
     * Only a disconnect clears the selection.
     */
    private fun actionTarget(): CloudStorageType? =
        _connectedType.value ?: CloudStorageType.fromId(settingsRepository.localSettings.value.cloudStorageType)

    /**
     * The provider that choosing [type] would disconnect, or null when there is none to replace. Both UIs
     * ask for confirmation, naming it ([askToLeave]), when there is one; otherwise they call
     * [connect], which refuses to replace one. Decided from [actionTarget], not from [connectedType] alone:
     * a provider that is still selected but briefly not shown as connected is replaced all the same, and
     * that needs the user's consent.
     */
    fun connectionReplacedBy(type: CloudStorageType): CloudStorageType? = actionTarget()?.takeIf { it != type }

    private val _leaveConfirmation = MutableStateFlow<LeaveConfirmation?>(null)

    /** The open question whether to leave the connected provider, or null; both UIs show it as their dialog ([askToLeave]). */
    val leaveConfirmation: StateFlow<LeaveConfirmation?> = _leaveConfirmation.asStateFlow()

    /** Keeps [leaveConfirmation] up to date while it is open. */
    private var leaveConfirmationJob: Job? = null

    /** The question the user last agreed to ([confirmLeaving]), until it is acted on. */
    private var agreedToLeave: LeaveConfirmation? = null

    /**
     * Asks the user to confirm leaving the connected provider: disconnecting it ([to] null), or replacing it by [to]
     * ([connectionReplacedBy]). Does nothing when there is none to leave. The question is shown in [leaveConfirmation] once it
     * is known how many texts this device would be without, and follows that number while a sync or refresh goes on. The UI answers
     * it with [confirmLeaving] or [closeLeaveConfirmation]. It is about the connection there is now, so it goes away by itself
     * when that changes, and does not appear while one is being made or ended.
     */
    fun askToLeave(to: CloudStorageType? = null) {
        val from = (if (to == null) actionTarget() else connectionReplacedBy(to)) ?: return
        closeLeaveConfirmation()
        if (_connectingType.value != null || _disconnecting.value) return
        val connection = connectionNumber()
        leaveConfirmationJob = viewModelScope.launch {
            launch {
                syncRepository.completedReceives.first { it.connection != connection }
                closeLeaveConfirmation()
            }
            val missing = syncRepository.missingTextsChanges().conflate().map { countMissingTexts() }
            combine(missing, canSyncNow, downloadLeftSomeOver) { count, canDownload, leftSomeOver ->
                LeaveConfirmation(from, to, count, canDownload, leftSomeOver == connection, connection)
            }.collect { _leaveConfirmation.value = it }
        }
    }

    /** Takes [leaveConfirmation] away, or keeps one asked for from still appearing. */
    fun closeLeaveConfirmation() {
        leaveConfirmationJob?.cancel()
        leaveConfirmationJob = null
        _leaveConfirmation.value = null
    }

    /**
     * The user agreed to [leaving]: closes the question and leaves the provider as it says. Returns true when the new
     * provider's server address must be asked for first ([CloudStorageType.requiresServerUrl]); the UI then hands it to
     * [switchAsAgreed], and leaves the current connection alone when the user cancels. When the connection is no longer the
     * one the user was asked about, nothing is left: they are asked again.
     */
    fun confirmLeaving(leaving: LeaveConfirmation): Boolean {
        closeLeaveConfirmation()
        if (!isAboutCurrentConnection(leaving)) {
            askToLeave(leaving.to)
            return false
        }
        val to = leaving.to
        when {
            to == null -> disconnect()
            to.requiresServerUrl -> {
                agreedToLeave = leaving
                return true
            }
            else -> switchTo(to)
        }
        return false
    }

    /**
     * The second half of [confirmLeaving], once the user gave the server of [to] in [request]. Asks again instead when the
     * connection has changed meanwhile, or when what the user agreed to is not known any more: the server dialog may outlive
     * this process.
     */
    fun switchAsAgreed(to: CloudStorageType, request: CloudConnectRequest) {
        val agreed = agreedToLeave
        agreedToLeave = null
        when {
            agreed != null && agreed.to == to && isAboutCurrentConnection(agreed) -> switchTo(to, request)
            else -> askToLeave(to)
        }
    }

    /** Whether the connection is still the one [leaving] asks about, and is not being ended or another made. */
    private fun isAboutCurrentConnection(leaving: LeaveConfirmation): Boolean =
        leaving.connection == connectionNumber() && _connectingType.value == null && !_disconnecting.value

    /**
     * "Download first" in [leaveConfirmation]: closes it and runs a manual sync that also fetches the texts of deleted
     * articles. It never leaves the provider by itself: the user asks again when it is done. Does nothing, and leaves the
     * question open, while a sync cannot be started ([LeaveConfirmation.canDownload]). Like [confirmLeaving], it holds only for
     * the connection [leaving] asks about: the user is asked again when that has changed, and a download still waiting to start
     * then does nothing.
     */
    fun downloadMissingTexts(leaving: LeaveConfirmation) {
        if (!isAboutCurrentConnection(leaving)) {
            askToLeave(leaving.to)
            return
        }
        val connection = leaving.connection
        val started = runManualSync(allTextsOver = connection) {
            downloadLeftSomeOver.value = connection.takeIf { countMissingTexts() > 0 }
        }
        if (started) closeLeaveConfirmation()
    }

    /** Best-effort (docs/error-design.md): the question must still be asked when the number cannot be read. */
    private suspend fun countMissingTexts(): Long =
        runCatchingUnlessCancelled { withContext(dispatcher) { syncRepository.countMissingTexts() } }
            .onFailure { e -> Log.warn(TAG, "Could not count the articles whose text is not on this device", e) }
            .getOrDefault(0L)

    /**
     * Disconnects the connected provider ([actionTarget]), which the user agreed to ([confirmLeaving]). [disconnecting] covers this whole call, because
     * [tearDownConnection] calls [SyncRepository.clearSyncFailureState], which takes the same
     * mutex a running sync holds (see "Skipping Unchanged Transfers" in sync-architecture.md) — so
     * disconnecting while a sync is in flight waits until it has stopped. Without a state to show for that wait,
     * the row would look exactly as stuck as the bug this whole feature exists to fix. It is set before anything is waited for,
     * so that no connect can start meanwhile ([claimConnect]); while one runs, or another disconnect, this does nothing.
     */
    internal fun disconnect() {
        val type = actionTarget() ?: return
        if (_connectingType.value != null || !_disconnecting.compareAndSet(expect = false, update = true)) return
        closeLeaveConfirmation()
        viewModelScope.launch {
            try {
                tearDownConnection(type)
            } finally {
                _disconnecting.value = false
            }
        }
    }

    /**
     * Re-authorizes the connected provider: the same teardown [disconnect] performs, immediately
     * followed by a fresh [connect] to the same provider. Offered in place of a cloud-data reset
     * while [lastSyncAuthFailed] holds (see `CloudSyncTab`).
     *
     * Disconnecting first keeps the rejected credentials, and the sync state that belongs to them, from
     * outliving a connect that then fails or is cancelled. The same shape as [switchTo], differing only in
     * connecting back to the provider it just tore down.
     *
     * @param request As for [connect]. For a provider that [CloudStorageType.requiresServerUrl], the
     *   UI asks for the server again first, starting from [reconnectServerUrl].
     */
    fun reconnect(request: CloudConnectRequest = CloudConnectRequest.NONE) {
        val type = actionTarget() ?: return
        tearDownAndConnect(from = type, to = type, request = request)
    }

    /**
     * The server the connected provider's stored credentials point at (Nextcloud), or null. Read it
     * before [reconnect] — the reconnect starts by clearing those credentials — to fill the server
     * dialog with the address the user last connected to. A secure-store read, so on [dispatcher].
     */
    suspend fun reconnectServerUrl(): String? {
        val type = actionTarget() ?: return null
        return withContext(dispatcher) { cloudSession.serverUrlOf(type) }
    }

    /**
     * Discards the cloud sync data and re-uploads this device's local DB fresh — recovery for a
     * corrupt / incompatible cloud DB. Errors surface via the notification center (from
     * [SyncRepository]); on success a new sync timestamp is shown.
     */
    fun resetCloudData() {
        if (actionTarget() == null) return
        val requestedAt = lastSyncedAtRevision
        viewModelScope.launch {
            _resetting.value = true
            try {
                withContext(dispatcher) { syncRepository.resetCloudData() }
            } finally {
                _resetting.value = false
            }
            refreshLastSyncedAt(requestedAt)
        }
    }

    /**
     * Switches from the currently connected provider to [newType]. Only ever called
     * when there is one to replace ([connectionReplacedBy]; otherwise the UI calls [connect]) and the user
     * agreed to it ([confirmLeaving], [switchAsAgreed]) — the guard below is a no-op for every real caller,
     * matching [resetCloudData]'s own style.
     *
     * @param request As for [connect]. The UI asks for it (the server dialog) only after the user
     *   confirmed the switch, and cancelling that dialog never reaches here — the old connection stays.
     */
    internal fun switchTo(newType: CloudStorageType, request: CloudConnectRequest = CloudConnectRequest.NONE) {
        val oldType = actionTarget() ?: return
        tearDownAndConnect(from = oldType, to = newType, request = request)
    }

    /** Tears down the connection to [from], then connects to [to] as [connect] does — shared by [reconnect] and [switchTo]. */
    private fun tearDownAndConnect(from: CloudStorageType, to: CloudStorageType, request: CloudConnectRequest) {
        if (!claimConnect(to)) return
        viewModelScope.launch { runClaimedConnect(to, request, replacing = from) }
    }

    /**
     * Re-reads the last successful sync time (a DB read, so on [dispatcher]) into [lastSyncedAtText].
     * Dropped when the connection ended or was replaced after the read was asked for ([revision], the
     * [lastSyncedAtRevision] then) — while it ran, or before it started: the time belongs to the old
     * connection, and [forgetLastSyncedAt] has already cleared it. Not read again either — the stored
     * time outlives a disconnect, so a second read would only bring it back.
     */
    private suspend fun refreshLastSyncedAt(revision: Int) {
        val lastSyncedAt = withContext(dispatcher) { syncRepository.lastSyncedAt() }
        if (revision == lastSyncedAtRevision) _lastSyncedAtText.value = lastSyncedAt?.let { formatTimestamp(it) }
    }

    private companion object {
        const val TAG = "CloudSyncController"
    }
}

/**
 * What a user about to leave the connected provider [from] is asked, to disconnect ([to] null) or to switch to [to]:
 * the text of [missingTexts] articles, deleted ones included, is not on this device. Whether that storage has it is not known:
 * it may be only in one connected before.
 *
 * @property canDownload Whether [CloudSyncController.downloadMissingTexts] can start now.
 * @property downloadLeftSome Whether that ran before and could not get them all.
 * @property connection The connection asked about: agreeing to leave it says nothing about a later one, which may be another
 * account's ([CloudSyncController.confirmLeaving]).
 */
data class LeaveConfirmation(
    val from: CloudStorageType,
    val to: CloudStorageType?,
    val missingTexts: Long,
    val canDownload: Boolean,
    private val downloadLeftSome: Boolean,
    internal val connection: Int,
) {
    /** What to tell about the missing texts, or null when there are none. */
    val advice: MissingTextsAdvice? = when {
        missingTexts == 0L -> null
        !canDownload -> MissingTextsAdvice.NOT_NOW
        downloadLeftSome -> MissingTextsAdvice.SOME_LEFT
        else -> MissingTextsAdvice.DOWNLOAD_FIRST
    }
}

/** What a [LeaveConfirmation] says the user can do about the texts that are not on this device. */
enum class MissingTextsAdvice {
    /** Download them first, then ask again. */
    DOWNLOAD_FIRST,

    /** A download cannot be started now: something else is running, or the sign-in has expired. */
    NOT_NOW,

    /** A download could not get them all. */
    SOME_LEFT,
}
