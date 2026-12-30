package works.merc.keryx.app.presentation.settings

import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import works.merc.keryx.app.FakeCloudConnectFlow
import works.merc.keryx.app.FakeTokenStorage
import works.merc.keryx.app.SuspendingCloudConnectFlow
import works.merc.keryx.app.awaitCondition
import works.merc.keryx.app.awaitConditionBlocking
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.CloudStorageType
import works.merc.keryx.app.core.MeteredSyncMode
import works.merc.keryx.app.domain.AutoSyncScope
import works.merc.keryx.app.core.ErrorKind
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.valueOrNull
import works.merc.keryx.app.core.SYNC_STATE_LAST_SYNCED_AT
import works.merc.keryx.app.data.cloud.AppPasswordCredentials
import works.merc.keryx.app.data.cloud.CloudCredentials
import works.merc.keryx.app.data.cloud.CloudFileEntry
import works.merc.keryx.app.data.cloud.CloudFileMeta
import works.merc.keryx.app.data.cloud.CloudStorage
import works.merc.keryx.app.data.cloud.DropboxAuthManager
import works.merc.keryx.app.data.cloud.OAuthTokens
import works.merc.keryx.app.data.cloud.TokenStorage
import works.merc.keryx.app.data.local.FtsManager
import works.merc.keryx.app.data.local.LocalSettings
import works.merc.keryx.app.data.local.LocalSettingsStore
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.domain.ActivityCenter
import works.merc.keryx.app.domain.CloudConnectFlow
import works.merc.keryx.app.domain.CloudConnectRequest
import works.merc.keryx.app.domain.CloudConnectionService
import works.merc.keryx.app.domain.CloudSession
import works.merc.keryx.app.domain.NotificationCenter
import works.merc.keryx.app.domain.SettingsRepository
import works.merc.keryx.app.domain.SyncPhase
import works.merc.keryx.app.domain.SyncRepository
import works.merc.keryx.app.domain.SyncScheduler
import works.merc.keryx.app.domain.SyncTrigger
import works.merc.keryx.app.emptyTempDir
import works.merc.keryx.app.inMemoryDb
import works.merc.keryx.app.multiProviderCloudSession
import works.merc.keryx.app.platform.AppDirs
import works.merc.keryx.app.platform.FakeNetworkConditionMonitor
import works.merc.keryx.app.platform.FileIO
import works.merc.keryx.app.platform.NetworkConditionMonitor
import works.merc.keryx.app.platform.UnrestrictedNetworkConditionMonitor
import works.merc.keryx.app.presentation.ManualSyncEdge
import works.merc.keryx.app.presentation.formatTimestamp
import works.merc.keryx.app.singleProviderCloudSession
import works.merc.keryx.app.testThreadDispatcher
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A [CloudStorage] whose every operation fails with an auth error, to drive a sync failure. */
private class AlwaysFailingCloudStorage : CloudStorage {
    private fun <T> fail(): Result<T> = Result.Err(CloudAuthException("no token"))
    override suspend fun authenticate(): Result<Unit> = fail()
    override suspend fun download(path: String, destPath: String): Result<CloudFileMeta> = fail()
    override suspend fun upload(path: String, sourcePath: String, expectedRev: String?): Result<CloudFileMeta> = fail()
    override suspend fun create(path: String, sourcePath: String, reserved: String?): Result<CloudFileMeta> = fail()
    override suspend fun delete(path: String): Result<Unit> = fail()
    override suspend fun rename(from: String, to: String, rev: String): Result<Unit> = fail()
    override suspend fun metadata(path: String): Result<CloudFileMeta?> = fail()
    override suspend fun list(prefix: String): Result<List<CloudFileEntry>> = fail()
    override suspend fun serverNow(): Result<Long?> = fail()
}

/**
 * A [CloudStorage] whose [metadata] suspends until [gate] resolves — for exercising the in-flight
 * state of a still-running sync. Every other method fails cleanly (never called in the "first sync
 * ever" path this drives: two gated [metadata] calls — compressed then legacy, both absent — land
 * on [create]).
 */
private class GatedCloudStorage(
    private val gate: CompletableDeferred<Unit>,
    private val metadataCalls: AtomicInteger? = null,
) : CloudStorage {
    private fun <T> fail(): Result<T> = Result.Err(CloudAuthException("not used by this test"))
    override suspend fun authenticate(): Result<Unit> = Result.Ok(Unit)
    override suspend fun metadata(path: String): Result<CloudFileMeta?> {
        metadataCalls?.incrementAndGet()
        gate.await()
        return Result.Ok(null)
    }
    override suspend fun download(path: String, destPath: String): Result<CloudFileMeta> = fail()
    override suspend fun upload(path: String, sourcePath: String, expectedRev: String?): Result<CloudFileMeta> = fail()
    override suspend fun create(path: String, sourcePath: String, reserved: String?): Result<CloudFileMeta> = fail()
    override suspend fun delete(path: String): Result<Unit> = Result.Ok(Unit)
    override suspend fun rename(from: String, to: String, rev: String): Result<Unit> = Result.Ok(Unit)
    override suspend fun list(prefix: String): Result<List<CloudFileEntry>> = Result.Ok(emptyList())
    override suspend fun serverNow(): Result<Long?> = Result.Ok(null)
}

/**
 * Holds every dispatched block until [release] is called, then runs the held blocks and every later
 * one inline. Holding the body of `withContext(dispatcher)` keeps a sync from reaching
 * [works.merc.keryx.app.domain.ActivityCenter.trackSync], so the controller's `idle` stays true.
 */
private class HoldingDispatcher(holding: Boolean = true) : CoroutineDispatcher() {
    private val held = ArrayDeque<Runnable>()
    private var released = !holding

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        synchronized(this) {
            if (!released) {
                held.addLast(block)
                return
            }
        }
        block.run()
    }

    /** Holds every block dispatched from now on. */
    fun hold() = synchronized(this) { released = false }

    fun release() {
        val pending = synchronized(this) {
            released = true
            held.toList().also { held.clear() }
        }
        pending.forEach { it.run() }
    }
}

/**
 * Once armed, stops the next [pass] after its value was read and before it is returned, until
 * [open] — so a test can change the connection while that read is in flight with a now-stale value.
 */
private class ReadGate {
    private val armed = AtomicBoolean(false)
    private val entered = CountDownLatch(1)
    private val opened = CountDownLatch(1)

    fun arm() = armed.set(true)

    fun awaitEntered() = assertTrue(entered.await(10, TimeUnit.SECONDS), "the gated read never started")

    fun open() = opened.countDown()

    fun <T> pass(value: T): T {
        if (armed.compareAndSet(true, false)) {
            entered.countDown()
            check(opened.await(10, TimeUnit.SECONDS)) { "the gate was never opened" }
        }
        return value
    }
}

/** A [TokenStorage] whose [load] goes through [gate]. */
private class GatedTokenStorage(private val delegate: TokenStorage, private val gate: ReadGate) : TokenStorage by delegate {
    val loads = AtomicInteger(0)

    override fun load(): Result<CloudCredentials?> {
        loads.incrementAndGet()
        return gate.pass(delegate.load())
    }
}

/** A [CloudConnectFlow] that succeeds with [credentials] once [gate] completes. */
private class HeldConnectFlow(private val credentials: CloudCredentials) : CloudConnectFlow {
    val entered = CompletableDeferred<Unit>()
    val gate = CompletableDeferred<Unit>()

    override suspend fun connect(request: CloudConnectRequest): Result<CloudCredentials> {
        entered.complete(Unit)
        gate.await()
        return Result.Ok(credentials)
    }
}

/** A [CloudStorage] that holds every sync at its first call until [gate] completes, and then fails it. */
private class HeldCloudStorage(private val delegate: CloudStorage = AlwaysFailingCloudStorage()) : CloudStorage by delegate {
    val entered = CompletableDeferred<Unit>()
    val gate = CompletableDeferred<Unit>()

    private suspend fun hold() {
        entered.complete(Unit)
        gate.await()
    }

    override suspend fun authenticate(): Result<Unit> { hold(); return delegate.authenticate() }
    override suspend fun metadata(path: String): Result<CloudFileMeta?> { hold(); return delegate.metadata(path) }
    override suspend fun list(prefix: String): Result<List<CloudFileEntry>> { hold(); return delegate.list(prefix) }
    override suspend fun serverNow(): Result<Long?> { hold(); return delegate.serverNow() }
}

/** A [SqlDriver] whose reads of `sync_state` go through [gate]. */
private class GatedSyncStateDriver(private val delegate: SqlDriver, private val gate: ReadGate) : SqlDriver by delegate {
    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> {
        val result = delegate.executeQuery(identifier, sql, mapper, parameters, binders)
        return if ("sync_state" in sql) gate.pass(result) else result
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CloudSyncControllerTest {

    private lateinit var driver: SqlDriver
    private lateinit var db: KeryxDatabase
    private val dir = FileIO.join(AppDirs.tempDir(), "cloud-sync-controller-test-${Random.nextInt()}")

    // Controllers created via newController(). Their viewModelScope is not tied to runTest's scope,
    // so it must be cancelled explicitly before driver.close() — otherwise in-flight coroutines
    // outlive the test and can throw against the closed driver, surfacing (flakily, on another
    // test) as kotlinx.coroutines.test.UncaughtExceptionsBeforeTest.
    private val createdControllers = mutableListOf<CloudSyncController>()

    /** The SyncRepository handed to the most recently built controller, so a test can drive it. */
    private lateinit var createdSyncRepository: SyncRepository

    /** The SettingsRepository handed to the most recently built controller. */
    private lateinit var createdSettingsRepository: SettingsRepository

    // Every SyncRepository built by newController() gets its own scope for scheduleSync(); track
    // them all (not just the latest) so tearDown() can cancel every one, same as createdControllers.
    private val createdSyncScopes = mutableListOf<CoroutineScope>()

    /** Thread-backed dispatchers a test created ([testThreadDispatcher]), closed in [tearDown]. */
    private val testDispatchers = mutableListOf<ExecutorCoroutineDispatcher>()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val (d, database) = inMemoryDb()
        driver = d
        db = database
    }

    @AfterTest
    fun tearDown() {
        // cancelAndJoin (not plain cancel) so no coroutine can still be resuming when
        // driver.close()/resetMain() run below; a still-resuming one throwing against torn-down
        // state is what previously surfaced (flakily, on a later test) as
        // kotlinx.coroutines.test.UncaughtExceptionsBeforeTest.
        runBlocking {
            createdControllers.forEach { it.viewModelScope.coroutineContext.job.cancelAndJoin() }
            createdSyncScopes.forEach { it.coroutineContext.job.cancelAndJoin() }
        }
        createdControllers.clear()
        createdSyncScopes.clear()
        testDispatchers.forEach { it.close() }
        testDispatchers.clear()
        Dispatchers.resetMain()
        driver.close()
        File(dir).deleteRecursively()
    }

    /**
     * A [CloudSession] `selectedType` that reads the provider from the settings the next
     * [newController] builds, the way production's does (`CloudPlatformModule`), seeded with
     * [initial]. Needed wherever a test switches providers: the controller re-derives
     * `connectedType` from the session whenever `cloudStorageType` changes, so a selection pinned to
     * one provider would report the new one as disconnected.
     */
    private fun settingsBackedSelection(initial: CloudStorageType?): () -> CloudStorageType? {
        LocalSettingsStore(dirOverride = dir).save(LocalSettings(cloudStorageType = initial?.id))
        return { CloudStorageType.fromId(createdSettingsRepository.getLocalSettings().cloudStorageType) }
    }

    private fun okAuthClient(): HttpClient =
        HttpClient(MockEngine { respond("{}", HttpStatusCode.OK) }) { expectSuccess = false }

    private fun newController(
        connectResult: Result<OAuthTokens> = Result.Ok(OAuthTokens("AT")),
        tokenStorage: TokenStorage = FakeTokenStorage(),
        clock: Clock = Clock { 0L },
        connectFlow: CloudConnectFlow? = null,
        // Lets a test supply a pre-built (e.g. multi-provider) session instead of the single-Dropbox
        // one built below, for scenarios like switchTo() that need >1 provider registered at once.
        cloudSession: CloudSession? = null,
        // Shared with the SyncRepository built below so a test can drive activityCenter.trackSync {}
        // to simulate a sync completing and assert the controller reacts to it.
        activityCenter: ActivityCenter = ActivityCenter(),
        // Backs the SyncRepository built below. Default: local-only (every sync is a no-op success);
        // a test can supply a failing storage to exercise the sync-error state.
        syncCloudProvider: () -> CloudStorage? = { null },
        // Passed to the controller's own `dispatcher` (blocking token save / sync work). Default
        // matches the rest of newController's Unconfined setup; a test can supply a CoroutineDispatcher
        // to assert it was actually used or to hold work in flight.
        dispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
        // The SyncRepository's network gate (default: always allowed) and the platform's monitor.
        automaticSyncScopeFlow: () -> Flow<AutoSyncScope> = { flowOf(AutoSyncScope.FULL) },
        networkConditionMonitor: NetworkConditionMonitor = UnrestrictedNetworkConditionMonitor,
    ): CloudSyncController {
        val syncScheduler = SyncScheduler {}
        // Unconfined write dispatcher so saveLocalSettings persists inline.
        val settingsRepository =
            SettingsRepository(db, LocalSettingsStore(dirOverride = dir), syncScheduler, clock, writeDispatcher = Dispatchers.Unconfined)
        val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        createdSyncScopes += syncScope
        val syncRepository = SyncRepository(
            driver = driver,
            db = db,
            ftsManager = FtsManager(driver),
            cloudProvider = syncCloudProvider,
            clock = clock,
            scope = syncScope,
            activityCenter = activityCenter,
            notificationCenter = NotificationCenter(),
            localDbPath = "unused",
            tempDir = "unused",
            dataDir = emptyTempDir(),
            automaticSyncScopeFlow = automaticSyncScopeFlow,
        )
        val session = cloudSession ?: run {
            val authClient = HttpClient(MockEngine { respond("{}", HttpStatusCode.OK) }) { expectSuccess = false }
            val authManager = DropboxAuthManager(authClient, clock = clock)
            singleProviderCloudSession(
                client = authClient,
                tokenStorage = tokenStorage,
                authManager = authManager,
                clock = clock,
                connectFlow = connectFlow ?: FakeCloudConnectFlow(connectResult),
            )
        }
        createdSyncRepository = syncRepository
        createdSettingsRepository = settingsRepository
        return CloudSyncController(
            session, syncRepository, CloudConnectionService(session, settingsRepository, syncRepository),
            activityCenter, settingsRepository, dispatcher, networkConditionMonitor,
        ).also { createdControllers += it }
    }

    @Test
    fun connectSuccessUpdatesConnectedTypeAndCloudStorageType() = runTest {
        val tokenStorage = FakeTokenStorage()
        val controller = newController(
            connectResult = Result.Ok(OAuthTokens("AT")),
            tokenStorage = tokenStorage,
        )
        assertNull(controller.connectedType.value)
        assertNull(controller.connectingType.value)

        controller.connect(CloudStorageType.DROPBOX)
        testScheduler.advanceUntilIdle()

        assertEquals(CloudStorageType.DROPBOX, controller.connectedType.value)
        assertNull(controller.connectingType.value)
        assertFalse(controller.canCancelConnect.value)
        assertEquals("AT", (tokenStorage.load().valueOrNull as? OAuthTokens)?.accessToken)
    }

    @Test
    fun connectFailureResetsConnectingButNotConnected() = runTest {
        val controller = newController(
            connectResult = Result.Err(CloudAuthException("connect failed")),
        )

        controller.connect(CloudStorageType.DROPBOX)
        testScheduler.advanceUntilIdle()

        assertNull(controller.connectedType.value)
        assertNull(controller.connectingType.value)
        assertFalse(controller.canCancelConnect.value)
        assertEquals(CloudStorageType.DROPBOX, controller.connectFailedType.value)
    }

    @Test
    fun cancelConnectDuringOAuthWaitResetsConnectingStateAndDoesNotPersist() = runTest {
        val tokenStorage = FakeTokenStorage()
        val controller = newController(tokenStorage = tokenStorage, connectFlow = SuspendingCloudConnectFlow())

        controller.connect(CloudStorageType.DROPBOX)
        testScheduler.advanceUntilIdle()
        assertEquals(CloudStorageType.DROPBOX, controller.connectingType.value)
        assertTrue(controller.canCancelConnect.value)

        controller.cancelConnect()
        testScheduler.advanceUntilIdle()

        assertNull(controller.connectingType.value)
        assertFalse(controller.canCancelConnect.value)
        assertNull(controller.connectedType.value)
        assertNull(controller.connectFailedType.value)
        assertEquals(Result.Ok(null), tokenStorage.load())
    }

    /**
     * The split this whole feature exists to fix: once OAuth and token save finish, connectingType
     * must drop to null immediately — before the (potentially long) initial sync starts — while
     * initialSyncingType picks up covering that sync. Without this split, the cloud-sync tab's
     * "reset"/"switch provider" buttons stay correctly blocked, but so did "disconnect" (the bug),
     * which must not be gated on the same flag.
     */
    @Test
    fun meteredSettingIsOfferedOnlyWhereThePlatformReportsMeteredNetworks() {
        assertFalse(newController().meteredSettingSupported)
        assertTrue(newController(networkConditionMonitor = FakeNetworkConditionMonitor(supported = true)).meteredSettingSupported)
        assertFalse(newController(networkConditionMonitor = FakeNetworkConditionMonitor(supported = false)).meteredSettingSupported)
    }

    @Test
    fun meteredSyncModeFollowsTheSettingWrittenThroughPreferences() {
        val controller = newController()
        assertEquals(MeteredSyncMode.DELTAS_ONLY, controller.meteredSyncMode.value)

        PreferencesController(createdSettingsRepository).setMeteredSyncMode(MeteredSyncMode.ALWAYS)
        assertEquals(MeteredSyncMode.ALWAYS, controller.meteredSyncMode.value)

        PreferencesController(createdSettingsRepository).setMeteredSyncMode(MeteredSyncMode.NEVER)
        assertEquals(MeteredSyncMode.NEVER, controller.meteredSyncMode.value)
    }

    @Test
    fun syncDeferredForNetworkMirrorsTheSyncRepositoryUntilTheDeferralClears() = runTest {
        val controller = newController(
            syncCloudProvider = { AlwaysFailingCloudStorage() },
            automaticSyncScopeFlow = { MutableStateFlow(AutoSyncScope.NONE) },
        )
        assertFalse(controller.syncDeferredForNetwork.value)

        createdSyncRepository.sync(SyncTrigger.AUTOMATIC)
        assertTrue(controller.syncDeferredForNetwork.value)

        createdSyncRepository.clearSyncFailureState()
        assertFalse(controller.syncDeferredForNetwork.value)
    }

    @Test
    fun initialSyncKeepsConnectingTypeClearWhileSettingInitialSyncingType() = runTest {
        val gate = CompletableDeferred<Unit>()
        val controller = newController(syncCloudProvider = { GatedCloudStorage(gate) })
        assertNull(controller.initialSyncingType.value)

        controller.connect(CloudStorageType.DROPBOX)
        testScheduler.advanceUntilIdle()

        assertEquals(CloudStorageType.DROPBOX, controller.connectedType.value)
        assertNull(controller.connectingType.value)
        assertEquals(CloudStorageType.DROPBOX, controller.initialSyncingType.value)

        gate.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertNull(controller.initialSyncingType.value)
    }

    @Test
    fun syncPhaseMirrorsSyncRepositoryDuringTheInitialSync() = runTest {
        val gate = CompletableDeferred<Unit>()
        val controller = newController(syncCloudProvider = { GatedCloudStorage(gate) })
        assertEquals(SyncPhase.IDLE, controller.syncPhase.value)

        controller.connect(CloudStorageType.DROPBOX)
        testScheduler.advanceUntilIdle()

        assertEquals(SyncPhase.CHECKING, controller.syncPhase.value)

        gate.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertEquals(SyncPhase.IDLE, controller.syncPhase.value)
    }

    /**
     * A manual "sync now" from Home (or anywhere else) also travels through [SyncRepository.syncPhase],
     * so the controller's collector must mirror it even when this controller didn't start the sync.
     */
    @Test
    fun syncPhaseMirrorsSyncRepositoryDuringManualSync() = runTest {
        val gate = CompletableDeferred<Unit>()
        val controller = newController(syncCloudProvider = { GatedCloudStorage(gate) })
        assertEquals(SyncPhase.IDLE, controller.syncPhase.value)

        // Drive the sync through the repository directly, not through controller.connect().
        val syncJob = launch { createdSyncRepository.sync() }
        advanceUntilIdle()

        assertEquals(SyncPhase.CHECKING, controller.syncPhase.value)

        gate.complete(Unit)
        syncJob.join()

        assertEquals(SyncPhase.IDLE, controller.syncPhase.value)
    }

    @Test
    fun connectedTypeIsReconciledAfterSyncWhenTokenStoreRecovers() {
        val tokenStorage = FakeTokenStorage(loadFailure = CloudStorageException("locked"))
        val activityCenter = ActivityCenter()
        val controller = newController(tokenStorage = tokenStorage, activityCenter = activityCenter)

        // A token-store read failure is treated as "connected" so sync can retry; the row shows Dropbox.
        assertEquals(CloudStorageType.DROPBOX, controller.connectedType.value)

        // The store recovers but is empty. After a sync completes, the controller must reflect the
        // now-definitive disconnected state instead of keeping the stale connected value.
        tokenStorage.loadFailure = null
        runBlocking { activityCenter.trackSync { } }

        assertNull(controller.connectedType.value)
    }

    /**
     * Reports a sync to [activityCenter] that ends only once [controller] showed it running, so that its
     * end is seen too and the stored state read again. [onObserved] runs before that end.
     */
    private fun trackObservedSync(activityCenter: ActivityCenter, controller: CloudSyncController, onObserved: () -> Unit = {}) =
        runBlocking {
            activityCenter.trackSync {
                awaitCondition { controller.syncing.value }
                onObserved()
            }
        }

    /**
     * Returns once every post-sync read before this call has been applied: reads are served one at a time,
     * so the next one's first query — of `sync_state`, stopped at [next] — comes after them.
     */
    private fun awaitEarlierReadsApplied(activityCenter: ActivityCenter, controller: CloudSyncController, next: ReadGate) {
        next.arm()
        trackObservedSync(activityCenter, controller)
        next.awaitEntered()
    }

    /** Puts a [ReadGate] in front of every `sync_state` read of the controllers built from here on. */
    private fun gateSyncStateReads(): ReadGate {
        val gate = ReadGate()
        driver = GatedSyncStateDriver(driver, gate)
        db = KeryxDatabase(driver)
        return gate
    }

    /** A credential read can wait on a Keychain dialog: the next sync's progress must show meanwhile. */
    @Test
    fun aSyncStartingDuringThePostSyncReadIsShownAtOnce() {
        val gate = ReadGate()
        val activityCenter = ActivityCenter()
        val controller = newController(
            tokenStorage = GatedTokenStorage(FakeTokenStorage(OAuthTokens("AT")), gate),
            activityCenter = activityCenter,
            dispatcher = Dispatchers.IO,
        )
        try {
            trackObservedSync(activityCenter, controller) { gate.arm() }
            gate.awaitEntered()

            // Throws unless the controller shows this sync while the read is still held.
            trackObservedSync(activityCenter, controller)
            assertFalse(controller.syncing.value)
        } finally {
            gate.open()
        }
    }

    /** A sync that ended while the previous one's read was still running gets a read of its own after it. */
    @Test
    fun aSyncEndingDuringThePostSyncReadIsReadAfterIt() {
        val gate = ReadGate()
        val tokenStorage = FakeTokenStorage(OAuthTokens("AT"))
        val activityCenter = ActivityCenter()
        val controller = newController(
            tokenStorage = GatedTokenStorage(tokenStorage, gate),
            activityCenter = activityCenter,
            dispatcher = Dispatchers.IO,
        )
        try {
            trackObservedSync(activityCenter, controller) { gate.arm() }
            gate.awaitEntered()
            trackObservedSync(activityCenter, controller) { tokenStorage.clear() }
            gate.open()

            awaitConditionBlocking { controller.connectedType.value == null }
        } finally {
            gate.open()
        }
    }

    /**
     * The store read as empty for a moment (an unavailable one can) while the disconnect confirmation was
     * open, so the row no longer shows the provider: confirming still disconnects it.
     */
    @Test
    fun disconnectAppliesToTheSelectedProviderThePostSyncReadNoLongerShows() {
        val tokenStorage = FakeTokenStorage(OAuthTokens("AT"))
        val activityCenter = ActivityCenter()
        val session = multiProviderCloudSession(
            client = okAuthClient(),
            dropboxTokenStorage = tokenStorage,
            googleDriveTokenStorage = FakeTokenStorage(),
            selectedType = settingsBackedSelection(CloudStorageType.DROPBOX),
        )
        val controller = newController(cloudSession = session, activityCenter = activityCenter)
        tokenStorage.clear()
        trackObservedSync(activityCenter, controller)
        awaitConditionBlocking { controller.connectedType.value == null }
        tokenStorage.save(OAuthTokens("AT"))

        controller.disconnect()
        awaitConditionBlocking { !controller.disconnecting.value && createdSettingsRepository.getLocalSettings().cloudStorageType == null }

        assertEquals(Result.Ok(null), tokenStorage.load())
    }

    /**
     * Connecting another provider would disconnect the selected one even while it is not shown as connected,
     * so the UIs have to ask first then too.
     */
    @Test
    fun aSelectedProviderThePostSyncReadNoLongerShowsIsStillReportedAsReplaced() {
        val tokenStorage = FakeTokenStorage(OAuthTokens("AT"))
        val activityCenter = ActivityCenter()
        val session = multiProviderCloudSession(
            client = okAuthClient(),
            dropboxTokenStorage = tokenStorage,
            googleDriveTokenStorage = FakeTokenStorage(),
            selectedType = settingsBackedSelection(CloudStorageType.DROPBOX),
        )
        val controller = newController(cloudSession = session, activityCenter = activityCenter)
        assertEquals(CloudStorageType.DROPBOX, controller.connectionReplacedBy(CloudStorageType.GOOGLE_DRIVE))
        tokenStorage.clear()
        trackObservedSync(activityCenter, controller)
        awaitConditionBlocking { controller.connectedType.value == null }

        assertEquals(CloudStorageType.DROPBOX, controller.connectionReplacedBy(CloudStorageType.GOOGLE_DRIVE))
        // Authorizing the selected provider again replaces no other connection.
        assertNull(controller.connectionReplacedBy(CloudStorageType.DROPBOX))

        controller.disconnect()
        awaitConditionBlocking { !controller.disconnecting.value && createdSettingsRepository.getLocalSettings().cloudStorageType == null }
        assertNull(controller.connectionReplacedBy(CloudStorageType.GOOGLE_DRIVE))
    }

    /** Likewise for a confirmed switch: the old provider is torn down, not left with its credentials stored. */
    @Test
    fun switchToTearsDownTheSelectedProviderThePostSyncReadNoLongerShows() {
        val dropboxTokenStorage = FakeTokenStorage(OAuthTokens("AT"))
        val activityCenter = ActivityCenter()
        val session = multiProviderCloudSession(
            client = okAuthClient(),
            dropboxTokenStorage = dropboxTokenStorage,
            googleDriveTokenStorage = FakeTokenStorage(),
            selectedType = settingsBackedSelection(CloudStorageType.DROPBOX),
            googleDriveConnectFlow = FakeCloudConnectFlow(Result.Ok(OAuthTokens("AT2"))),
        )
        val controller = newController(cloudSession = session, activityCenter = activityCenter)
        dropboxTokenStorage.clear()
        trackObservedSync(activityCenter, controller)
        awaitConditionBlocking { controller.connectedType.value == null }
        dropboxTokenStorage.save(OAuthTokens("AT"))

        controller.switchTo(CloudStorageType.GOOGLE_DRIVE)
        awaitConditionBlocking { controller.connectedType.value == CloudStorageType.GOOGLE_DRIVE }

        assertEquals(Result.Ok(null), dropboxTokenStorage.load())
    }

    /**
     * The post-sync read of the connection found Dropbox, then a disconnect completed before the read
     * returned: its stale result must not bring the disconnected provider back.
     */
    @Test
    fun postSyncReadInFlightAcrossADisconnectDoesNotRestoreTheProvider() {
        val gate = ReadGate()
        val next = gateSyncStateReads()
        val activityCenter = ActivityCenter()
        val controller = newController(
            tokenStorage = GatedTokenStorage(FakeTokenStorage(OAuthTokens("AT")), gate),
            activityCenter = activityCenter,
            dispatcher = Dispatchers.IO,
        )
        val history = CopyOnWriteArrayList<CloudStorageType?>()
        val recorder = CoroutineScope(Dispatchers.Unconfined).launch { controller.connectedType.collect { history += it } }
        try {
            trackObservedSync(activityCenter, controller) { gate.arm() }
            gate.awaitEntered()

            controller.disconnect()
            awaitConditionBlocking { controller.connectedType.value == null && !controller.disconnecting.value }
            gate.open()
            awaitEarlierReadsApplied(activityCenter, controller, next)

            assertEquals(listOf(CloudStorageType.DROPBOX, null), history.toList())
        } finally {
            gate.open()
            next.open()
            recorder.cancel()
        }
    }

    /** The other direction: a read that found nothing stored must not undo a connect that completed meanwhile. */
    @Test
    fun postSyncReadInFlightAcrossAConnectDoesNotDropTheProvider() {
        val gate = ReadGate()
        val next = gateSyncStateReads()
        val activityCenter = ActivityCenter()
        val controller = newController(
            tokenStorage = GatedTokenStorage(FakeTokenStorage(), gate),
            activityCenter = activityCenter,
            dispatcher = Dispatchers.IO,
        )
        val history = CopyOnWriteArrayList<CloudStorageType?>()
        val recorder = CoroutineScope(Dispatchers.Unconfined).launch { controller.connectedType.collect { history += it } }
        try {
            trackObservedSync(activityCenter, controller) { gate.arm() }
            gate.awaitEntered()

            controller.connect(CloudStorageType.DROPBOX)
            // Its initial sync too, which queries `sync_state` itself.
            awaitConditionBlocking {
                controller.connectedType.value == CloudStorageType.DROPBOX &&
                    controller.connectingType.value == null && controller.initialSyncingType.value == null
            }
            gate.open()
            awaitEarlierReadsApplied(activityCenter, controller, next)

            assertEquals(listOf(null, CloudStorageType.DROPBOX), history.toList())
        } finally {
            gate.open()
            next.open()
            recorder.cancel()
        }
    }

    /** Likewise for the last-synced time, which is stored across a disconnect but no longer shown after one. */
    @Test
    fun lastSyncedReadInFlightAcrossADisconnectIsNotShown() {
        // In this order: a read held at [gate] is already past [next], so arming that stops only a later one.
        val next = gateSyncStateReads()
        val gate = gateSyncStateReads()
        db.sync_stateQueries.upsert(SYNC_STATE_LAST_SYNCED_AT, "1234567890123")
        val activityCenter = ActivityCenter()
        val controller = newController(
            tokenStorage = FakeTokenStorage(OAuthTokens("AT")),
            activityCenter = activityCenter,
            dispatcher = Dispatchers.IO,
        )
        val history = CopyOnWriteArrayList<String?>()
        try {
            awaitConditionBlocking { controller.lastSyncedAtText.value != null }
            trackObservedSync(activityCenter, controller) { gate.arm() }
            gate.awaitEntered()

            controller.disconnect()
            awaitConditionBlocking { controller.connectedType.value == null && !controller.disconnecting.value }
            val recorder = CoroutineScope(Dispatchers.Unconfined).launch { controller.lastSyncedAtText.collect { history += it } }
            // Armed before the gated read returns: the next read of the stored time would show it again.
            next.arm()
            gate.open()
            awaitEarlierReadsApplied(activityCenter, controller, next)
            recorder.cancel()

            assertEquals(listOf<String?>(null), history.toList())
        } finally {
            gate.open()
            next.open()
        }
    }

    /**
     * A read asked for before a disconnect but started only after it (an earlier read was holding it up)
     * is dropped too: shown, the old connection's time would appear on the one that replaced it.
     */
    @Test
    fun lastSyncedReadQueuedAcrossADisconnectIsNotShownForTheNextConnection() {
        val next = gateSyncStateReads()
        db.sync_stateQueries.upsert(SYNC_STATE_LAST_SYNCED_AT, "1234567890123")
        val gate = ReadGate()
        val tokenStorage = GatedTokenStorage(FakeTokenStorage(OAuthTokens("AT")), gate)
        val cloud = HeldCloudStorage()
        val activityCenter = ActivityCenter()
        val controller = newController(
            tokenStorage = tokenStorage,
            activityCenter = activityCenter,
            syncCloudProvider = { cloud },
            dispatcher = Dispatchers.IO,
        )
        try {
            awaitConditionBlocking { controller.lastSyncedAtText.value != null }
            trackObservedSync(activityCenter, controller) { gate.arm() }
            gate.awaitEntered()
            trackObservedSync(activityCenter, controller)

            controller.disconnect()
            awaitConditionBlocking { controller.connectedType.value == null && !controller.disconnecting.value }
            controller.connect(CloudStorageType.DROPBOX)
            // Held there, the new connection's own sync asks for no read yet.
            runBlocking { cloud.entered.await() }
            next.arm()
            gate.open()
            next.awaitEntered()
            val loadsBefore = tokenStorage.loads.get()
            next.open()
            // The queued request reads the connection after the time, so the time has been handled by then.
            awaitConditionBlocking { tokenStorage.loads.get() > loadsBefore }

            assertEquals(CloudStorageType.DROPBOX, controller.connectedType.value)
            assertNull(controller.lastSyncedAtText.value)
        } finally {
            gate.open()
            next.open()
            cloud.gate.complete(Unit)
        }
    }

    /**
     * Connecting the selected provider again after the post-sync read stopped showing it involves no teardown,
     * and may be for another account: the old connection's time must not appear on the new one.
     */
    @Test
    fun lastSyncedTimeIsNotShownAfterConnectingTheSameProviderAgain() {
        db.sync_stateQueries.upsert(SYNC_STATE_LAST_SYNCED_AT, "1234567890123")
        val tokenStorage = FakeTokenStorage(OAuthTokens("AT"))
        val cloud = HeldCloudStorage()
        val activityCenter = ActivityCenter()
        val controller = newController(tokenStorage = tokenStorage, activityCenter = activityCenter, syncCloudProvider = { cloud })
        try {
            awaitConditionBlocking { controller.lastSyncedAtText.value != null }
            tokenStorage.clear()
            trackObservedSync(activityCenter, controller)
            awaitConditionBlocking { controller.connectedType.value == null }

            controller.connect(CloudStorageType.DROPBOX)
            // Held there, the new connection's own sync has recorded no time yet.
            runBlocking { cloud.entered.await() }

            assertEquals(CloudStorageType.DROPBOX, controller.connectedType.value)
            assertNull(controller.lastSyncedAtText.value)
        } finally {
            cloud.gate.complete(Unit)
        }
    }

    /**
     * A plain connect never replaces a connection, even one that is not shown: that needs the user's consent,
     * which only a switch carries.
     */
    @Test
    fun connectDoesNotReplaceAnotherSelectedProvider() {
        val dropboxTokenStorage = FakeTokenStorage(OAuthTokens("AT"))
        val googleDriveTokenStorage = FakeTokenStorage()
        val activityCenter = ActivityCenter()
        val session = multiProviderCloudSession(
            client = okAuthClient(),
            dropboxTokenStorage = dropboxTokenStorage,
            googleDriveTokenStorage = googleDriveTokenStorage,
            selectedType = settingsBackedSelection(CloudStorageType.DROPBOX),
            googleDriveConnectFlow = FakeCloudConnectFlow(Result.Ok(OAuthTokens("AT2"))),
        )
        val controller = newController(cloudSession = session, activityCenter = activityCenter)
        dropboxTokenStorage.clear()
        trackObservedSync(activityCenter, controller)
        awaitConditionBlocking { controller.connectedType.value == null }
        dropboxTokenStorage.save(OAuthTokens("AT"))

        controller.connect(CloudStorageType.GOOGLE_DRIVE)

        // Refused before anything was started, so there is nothing to wait for.
        assertNull(controller.connectingType.value)
        assertEquals(Result.Ok(OAuthTokens("AT")), dropboxTokenStorage.load())
        assertEquals(Result.Ok(null), googleDriveTokenStorage.load())
        assertEquals("dropbox", createdSettingsRepository.getLocalSettings().cloudStorageType)
    }

    /**
     * Two providers chosen before either row was drawn as disabled: the second connect is not started, so it
     * cannot disconnect the first when it completes.
     */
    @Test
    fun aSecondConnectWhileOneRunsIsIgnored() {
        val dropboxFlow = HeldConnectFlow(OAuthTokens("AT"))
        val googleDriveFlow = HeldConnectFlow(OAuthTokens("AT2"))
        val dropboxTokenStorage = FakeTokenStorage()
        val googleDriveTokenStorage = FakeTokenStorage()
        val session = multiProviderCloudSession(
            client = okAuthClient(),
            dropboxTokenStorage = dropboxTokenStorage,
            googleDriveTokenStorage = googleDriveTokenStorage,
            selectedType = settingsBackedSelection(null),
            dropboxConnectFlow = dropboxFlow,
            googleDriveConnectFlow = googleDriveFlow,
        )
        val controller = newController(cloudSession = session)

        controller.connect(CloudStorageType.DROPBOX)
        controller.connect(CloudStorageType.GOOGLE_DRIVE)
        assertEquals(CloudStorageType.DROPBOX, controller.connectingType.value)
        dropboxFlow.gate.complete(Unit)
        awaitConditionBlocking { controller.connectedType.value == CloudStorageType.DROPBOX && controller.connectingType.value == null }
        googleDriveFlow.gate.complete(Unit)

        assertFalse(googleDriveFlow.entered.isCompleted)
        assertEquals(Result.Ok(OAuthTokens("AT")), dropboxTokenStorage.load())
        assertEquals(Result.Ok(null), googleDriveTokenStorage.load())
    }

    // Note: this test deliberately avoids `runTest`'s virtual scheduler, same reason as
    // lastSyncedAtTextRefreshesWhenActivityCenterReportsSyncCompletion below — the controller's
    // collector runs on the standalone UnconfinedTestDispatcher installed as Main, and the sync's
    // delay resumes on the coroutines' real timer thread, neither on runTest's scheduler, so both the
    // true and the false side of the transition are polled with real wall-clock waits.
    @Test
    fun syncingMirrorsActivityCenter() {
        val activityCenter = ActivityCenter()
        val controller = newController(activityCenter = activityCenter)
        assertFalse(controller.syncing.value)

        val job = CoroutineScope(Dispatchers.Unconfined).launch {
            activityCenter.trackSync { delay(200) }
        }

        awaitConditionBlocking { controller.syncing.value }
        awaitConditionBlocking { !controller.syncing.value }
        runBlocking { job.join() }
    }

    // Note: same reason as syncingMirrorsActivityCenter above — the sync runs on a real thread
    // outside any virtual scheduler, so this polls with real wall-clock waits. Regression test for
    // a `drop(1)`-based bug: the syncing collector used to skip the subscription-time replay of
    // ActivityCenter's sync state on the assumption it always
    // matched the value the property initializer had already captured. That assumption can fail
    // when a sync is already running before the controller is even constructed (e.g. the background
    // loop already syncing when Settings is opened) — the transition back to false can then race
    // past the subscription point and get silently dropped, leaving `syncing` stuck true forever.
    @Test
    fun syncingReflectsActivityCenterAcrossAFullCycleEvenWhenAlreadyRunningAtConstruction() {
        val activityCenter = ActivityCenter()
        val gate = CompletableDeferred<Unit>()
        val job = CoroutineScope(Dispatchers.Unconfined).launch {
            activityCenter.trackSync { gate.await() }
        }
        awaitConditionBlocking { activityCenter.activity.value.syncing }

        val controller = newController(activityCenter = activityCenter)
        assertTrue(controller.syncing.value)

        gate.complete(Unit)
        awaitConditionBlocking { !controller.syncing.value }
        runBlocking { job.join() }
    }

    // Note: same reason as disconnectClearsConnectedTypeAndCloudStorageType below — disconnect
    // performs a real (mocked) HTTP revoke call whose completion is dispatched on a real thread
    // outside the TestCoroutineScheduler, so we poll with real wall-clock waits instead.
    @Test
    fun disconnectSetsDisconnectingUntilTeardownCompletes() {
        val tokenStorage = FakeTokenStorage()
        tokenStorage.save(OAuthTokens("AT"))
        // Holds the revoke open so the teardown cannot finish on Ktor's IO thread before the
        // in-flight assertion below runs.
        val revokeGate = CompletableDeferred<Unit>()
        val authClient = HttpClient(MockEngine { revokeGate.await(); respond("{}", HttpStatusCode.OK) }) {
            expectSuccess = false
        }
        try {
            val session = singleProviderCloudSession(
                client = authClient,
                tokenStorage = tokenStorage,
                authManager = DropboxAuthManager(authClient, clock = Clock { 0L }),
            )
            val controller = newController(tokenStorage = tokenStorage, cloudSession = session)
            assertEquals(CloudStorageType.DROPBOX, controller.connectedType.value)
            assertFalse(controller.disconnecting.value)

            controller.disconnect()
            assertTrue(controller.disconnecting.value)

            revokeGate.complete(Unit)
            awaitConditionBlocking { controller.connectedType.value == null && !controller.disconnecting.value }
            assertFalse(controller.disconnecting.value)
        } finally {
            revokeGate.complete(Unit)
            authClient.close()
        }
    }

    @Test
    fun connectSuccessAfterPriorFailureClearsConnectFailedType() = runTest {
        // A fresh controller per attempt (newController takes a fixed connect result), mirroring how
        // a real retry would resolve to Ok on the second attempt.
        val failedController = newController(
            connectResult = Result.Err(CloudAuthException("connect failed")),
        )
        failedController.connect(CloudStorageType.DROPBOX)
        testScheduler.advanceUntilIdle()
        assertEquals(CloudStorageType.DROPBOX, failedController.connectFailedType.value)

        val retriedController = newController(
            connectResult = Result.Ok(OAuthTokens("AT")),
        )
        retriedController.connect(CloudStorageType.DROPBOX)
        testScheduler.advanceUntilIdle()

        assertEquals(CloudStorageType.DROPBOX, retriedController.connectedType.value)
        assertNull(retriedController.connectFailedType.value)
    }

    // Note: this test deliberately avoids `runTest`'s virtual scheduler. `disconnect`
    // performs a real (mocked) HTTP revoke call whose completion is dispatched on a real
    // thread outside the TestCoroutineScheduler, so we poll with real wall-clock waits instead.
    @Test
    fun disconnectClearsConnectedTypeAndCloudStorageType() {
        val tokenStorage = FakeTokenStorage()
        tokenStorage.save(OAuthTokens("AT"))
        val controller = newController(tokenStorage = tokenStorage)
        assertEquals(CloudStorageType.DROPBOX, controller.connectedType.value)

        controller.disconnect()
        awaitConditionBlocking { controller.connectedType.value == null }

        assertNull(controller.connectedType.value)
        assertEquals(Result.Ok(null), tokenStorage.load())
    }

    // Note: these tests deliberately avoid `runTest`'s virtual scheduler, same reason as
    // disconnectClearsConnectedTypeAndCloudStorageType above — switchTo's disconnect(oldType) call
    // performs a real (mocked) HTTP revoke whose completion is dispatched on a real thread outside
    // the TestCoroutineScheduler, so we poll with real wall-clock waits instead.
    @Test
    fun switchToDisconnectsOldProviderAndConnectsNewProvider() {
        val dropboxTokenStorage = FakeTokenStorage(OAuthTokens("AT"))
        val googleDriveTokenStorage = FakeTokenStorage()
        val session = multiProviderCloudSession(
            client = okAuthClient(),
            dropboxTokenStorage = dropboxTokenStorage,
            googleDriveTokenStorage = googleDriveTokenStorage,
            selectedType = settingsBackedSelection(CloudStorageType.DROPBOX),
            googleDriveConnectFlow = FakeCloudConnectFlow(Result.Ok(OAuthTokens("AT2"))),
        )
        val controller = newController(cloudSession = session)
        assertEquals(CloudStorageType.DROPBOX, controller.connectedType.value)

        controller.switchTo(CloudStorageType.GOOGLE_DRIVE)
        awaitConditionBlocking { controller.connectingType.value == null }

        assertEquals(CloudStorageType.GOOGLE_DRIVE, controller.connectedType.value)
        assertNull(controller.connectingType.value)
        assertEquals(Result.Ok(null), dropboxTokenStorage.load())
        assertEquals("AT2", (googleDriveTokenStorage.load().valueOrNull as? OAuthTokens)?.accessToken)
    }

    /** An article whose text is only in the cloud storage. */
    private fun insertAwaiting(id: String) {
        driver.execute(null, "INSERT OR IGNORE INTO feeds (id, url, title, created_at, updated_at) VALUES ('f', 'u', 'F', 0, 0)", 0)
        driver.execute(
            null,
            "INSERT INTO articles (id, feed_id, guid, url, title, cached_at, updated_at, created_at, body_kind, body_hash, deleted_at) " +
                "VALUES ('$id', 'f', '$id', 'u', 't', 0, 0, 0, 2, 'hash-$id', 1)",
            0,
        )
    }

    /** Every article has its text, stored as a refresh stores it: the queries of the articles are told. */
    private fun holdAllTexts() {
        driver.execute(null, "UPDATE articles SET held_body_hash = body_hash", 0)
        driver.notifyListeners("articles")
    }

    private fun connectedController(
        activityCenter: ActivityCenter = ActivityCenter(),
        dispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
        syncCloudProvider: () -> CloudStorage? = { null },
    ) = newController(
        tokenStorage = FakeTokenStorage().apply { save(OAuthTokens("AT")) }, activityCenter = activityCenter, dispatcher = dispatcher,
        syncCloudProvider = syncCloudProvider,
    )

    @Test
    fun leavingAProviderIsAskedWithTheNumberOfTextsThisDeviceWouldBeWithout() = runTest {
        val controller = connectedController()
        controller.askToLeave()
        val plain = checkNotNull(controller.leaveConfirmation.value)
        assertEquals(listOf(CloudStorageType.DROPBOX, null, 0L, null), plain.run { listOf(from, to, missingTexts, advice) })

        insertAwaiting("a")
        insertAwaiting("b")
        controller.askToLeave(CloudStorageType.ONEDRIVE)
        val asked = checkNotNull(controller.leaveConfirmation.value)
        assertEquals(CloudStorageType.DROPBOX to CloudStorageType.ONEDRIVE, asked.from to asked.to)
        assertEquals(2L to MissingTextsAdvice.DOWNLOAD_FIRST, asked.missingTexts to asked.advice)

        controller.closeLeaveConfirmation()
        assertNull(controller.leaveConfirmation.value)
        assertEquals(CloudStorageType.DROPBOX, controller.connectedType.value, "asking leaves nothing")
    }

    @Test
    fun nothingIsAskedWithoutAProviderToLeave() = runTest {
        val controller = newController()
        controller.askToLeave()
        controller.askToLeave(CloudStorageType.DROPBOX)
        assertNull(controller.leaveConfirmation.value)
    }

    @Test
    fun aDownloadIsOfferedOnlyWhileASyncCanStart() = runTest {
        val activity = ActivityCenter()
        val controller = connectedController(activityCenter = activity)
        insertAwaiting("a")
        val running = CompletableDeferred<Unit>()
        val sync = launch { activity.trackSync { running.await() } }
        testScheduler.runCurrent()

        controller.askToLeave()
        val asked = checkNotNull(controller.leaveConfirmation.value)
        assertEquals(false to MissingTextsAdvice.NOT_NOW, asked.canDownload to asked.advice)
        controller.downloadMissingTexts(asked)
        assertEquals(asked, controller.leaveConfirmation.value, "still open")

        driver.execute(null, "UPDATE articles SET held_body_hash = body_hash", 0)
        insertAwaiting("b")
        insertAwaiting("c")
        driver.notifyListeners("articles")
        running.complete(Unit)
        sync.join()
        testScheduler.advanceUntilIdle()
        assertEquals(MissingTextsAdvice.DOWNLOAD_FIRST, controller.leaveConfirmation.value?.advice, "follows the end of the sync")
    }

    /** A refresh stores texts without a sync step or a fetched text to tell of it. */
    @Test
    fun theNumberIsReadAgainWhenARefreshEnds() = runTest {
        val activity = ActivityCenter()
        val controller = connectedController(activityCenter = activity)
        insertAwaiting("a")
        controller.askToLeave()
        assertEquals(1L, controller.leaveConfirmation.value?.missingTexts)

        val running = CompletableDeferred<Unit>()
        val refresh = launch {
            activity.trackFeedRefresh {
                running.await()
                holdAllTexts()
            }
        }
        testScheduler.runCurrent()
        assertEquals(1L, controller.leaveConfirmation.value?.missingTexts)
        running.complete(Unit)
        refresh.join()
        testScheduler.advanceUntilIdle()
        assertEquals(0L to null, controller.leaveConfirmation.value?.run { missingTexts to advice })
    }

    /**
     * The number follows the articles themselves, not the refresh or sync that changes them, whose start and end could both
     * pass before they are looked at.
     */
    @Test
    fun theNumberFollowsAChangeOfTheArticlesThatNoActivityTellsOf() = runTest {
        val controller = connectedController()
        insertAwaiting("a")
        controller.askToLeave()
        assertEquals(1L, controller.leaveConfirmation.value?.missingTexts)
        holdAllTexts()
        testScheduler.advanceUntilIdle()
        assertEquals(0L to null, controller.leaveConfirmation.value?.run { missingTexts to advice })
    }

    /** The download itself never leaves the provider; asked again, the question tells that some could not be had. */
    @Test
    fun aDownloadClosesTheQuestionAndTheNextOneTellsWhatIsLeft() = runTest {
        var asked = 0
        val controller = connectedController(syncCloudProvider = { asked++; null })
        insertAwaiting("a")
        controller.askToLeave()
        controller.downloadMissingTexts(checkNotNull(controller.leaveConfirmation.value))
        testScheduler.advanceUntilIdle()
        assertTrue(asked > 0, "a sync ran")
        assertNull(controller.leaveConfirmation.value)
        assertEquals(CloudStorageType.DROPBOX, controller.connectedType.value)

        controller.askToLeave()
        assertEquals(MissingTextsAdvice.SOME_LEFT, controller.leaveConfirmation.value?.advice)
        controller.closeLeaveConfirmation()

        driver.execute(null, "UPDATE articles SET held_body_hash = body_hash", 0)
        controller.askToLeave()
        controller.downloadMissingTexts(checkNotNull(controller.leaveConfirmation.value))
        testScheduler.advanceUntilIdle()
        insertAwaiting("b")
        controller.askToLeave()
        assertEquals(MissingTextsAdvice.DOWNLOAD_FIRST, controller.leaveConfirmation.value?.advice, "the last download got them all")
    }

    /**
     * The connection is replaced while the download waits to start: it was asked for that account's storage, so it takes
     * nothing from the next one's, and says nothing about it either.
     */
    @Test
    fun aDownloadStillWaitingWhenItsConnectionChangesDoesNotRunOverTheNextOne() = runTest {
        var asked = 0
        val dispatcher = HoldingDispatcher(holding = false)
        val controller = connectedController(dispatcher = dispatcher, syncCloudProvider = { asked++; null })
        insertAwaiting("a")
        controller.askToLeave()
        val question = checkNotNull(controller.leaveConfirmation.value)
        asked = 0
        dispatcher.hold()
        try {
            controller.downloadMissingTexts(question)
            // The connection is replaced by code that does not wait for the held dispatcher.
            createdSyncRepository.clearSyncFailureState()
        } finally {
            dispatcher.release()
        }
        testScheduler.advanceUntilIdle()
        assertEquals(0, asked, "no sync ran")
        assertTrue(controller.canSyncNow.value, "the next one can start")
        controller.askToLeave()
        assertEquals(MissingTextsAdvice.DOWNLOAD_FIRST, controller.leaveConfirmation.value?.advice)
    }

    /** Pressed in the dialog still on screen, over a connection that has since been replaced: nothing is fetched from that one. */
    @Test
    fun aDownloadAskedForOverAConnectionThatChangedAsksAgain() = runTest {
        var asked = 0
        val controller = connectedController(syncCloudProvider = { asked++; null })
        insertAwaiting("a")
        controller.askToLeave(CloudStorageType.ONEDRIVE)
        val question = checkNotNull(controller.leaveConfirmation.value)
        createdSyncRepository.clearSyncFailureState()
        testScheduler.advanceUntilIdle()
        asked = 0

        controller.downloadMissingTexts(question)
        testScheduler.advanceUntilIdle()
        assertEquals(0, asked, "no sync ran")
        val again = checkNotNull(controller.leaveConfirmation.value) { "asked again" }
        assertEquals(CloudStorageType.DROPBOX to CloudStorageType.ONEDRIVE, again.from to again.to)
        assertTrue(again.connection != question.connection, "about the connection there is now")
    }

    /** The user was asked about one connection, perhaps of another account: the question does not outlive it. */
    @Test
    fun theQuestionGoesAwayWhenTheConnectionChanges() = runTest {
        val controller = connectedController()
        controller.askToLeave()
        assertNotNull(controller.leaveConfirmation.value)
        createdSyncRepository.clearSyncFailureState()
        testScheduler.advanceUntilIdle()
        assertNull(controller.leaveConfirmation.value)
    }

    /** Asked for, but reconnected before the number was known: the question must not appear for the new account. */
    @Test
    fun aQuestionStillBeingPreparedDoesNotAppearForTheNextConnection() = runTest {
        val dispatcher = HoldingDispatcher()
        val controller = connectedController(dispatcher = dispatcher)
        try {
            controller.askToLeave()
            createdSyncRepository.clearSyncFailureState()
        } finally {
            dispatcher.release()
        }
        testScheduler.advanceUntilIdle()
        assertNull(controller.leaveConfirmation.value)
    }

    /** Agreed in the dialog still on screen, over a connection that has since been replaced: that one is not left. */
    @Test
    fun agreeingToLeaveAConnectionThatChangedAsksAgain() = runTest {
        for (to in listOf(null, CloudStorageType.ONEDRIVE, CloudStorageType.NEXTCLOUD)) {
            val controller = connectedController()
            controller.askToLeave(to)
            val asked = checkNotNull(controller.leaveConfirmation.value)
            createdSyncRepository.clearSyncFailureState()
            testScheduler.advanceUntilIdle()

            assertFalse(controller.confirmLeaving(asked), "no server is asked for: $to")
            testScheduler.advanceUntilIdle()
            assertEquals(CloudStorageType.DROPBOX, controller.connectedType.value, "$to")
            assertNull(controller.connectingType.value, "$to")
            val again = checkNotNull(controller.leaveConfirmation.value) { "asked again: $to" }
            assertEquals(CloudStorageType.DROPBOX to to, again.from to again.to)
            assertTrue(again != asked, "about the connection there is now: $to")
        }
    }

    /**
     * A disconnect that has not begun its work yet and a connect agreed to meanwhile: were both to run, the disconnect could
     * take away the provider just connected. Whichever is asked for first is the only one.
     */
    @Test
    fun aDisconnectAndAConnectNeverRunTogether() = runTest {
        for (disconnectFirst in listOf(true, false)) {
            val dispatcher = HoldingDispatcher(holding = false)
            val controller = connectedController(dispatcher = dispatcher)
            controller.askToLeave(CloudStorageType.ONEDRIVE)
            val question = checkNotNull(controller.leaveConfirmation.value)
            dispatcher.hold()
            try {
                if (disconnectFirst) controller.disconnect() else controller.confirmLeaving(question)
                if (disconnectFirst) controller.confirmLeaving(question) else controller.disconnect()
                assertEquals(disconnectFirst, controller.disconnecting.value)
                assertEquals(CloudStorageType.ONEDRIVE.takeIf { !disconnectFirst }, controller.connectingType.value)
                assertNull(controller.leaveConfirmation.value)
            } finally {
                dispatcher.release()
            }
            awaitConditionBlocking { !controller.disconnecting.value && controller.connectingType.value == null }
        }
    }

    @Test
    fun agreeingToLeaveDisconnects() = runTest {
        val controller = connectedController()
        controller.askToLeave()
        assertFalse(controller.confirmLeaving(checkNotNull(controller.leaveConfirmation.value)))
        testScheduler.advanceUntilIdle()
        assertNull(controller.leaveConfirmation.value)
        awaitConditionBlocking { controller.connectedType.value == null }
    }

    /** The server dialog follows the agreement: only the connection agreed to is replaced, and only by one agreement. */
    @Test
    fun aSwitchThatAsksForAServerKeepsToTheConnectionAgreedTo() = runTest {
        val request = CloudConnectRequest("https://cloud.example.com")
        val controller = connectedController()
        controller.switchAsAgreed(CloudStorageType.NEXTCLOUD, request)
        assertNull(controller.connectingType.value)
        val asked = checkNotNull(controller.leaveConfirmation.value) { "never agreed to in this process" }

        assertTrue(controller.confirmLeaving(asked), "the server is asked for")
        assertEquals(CloudStorageType.DROPBOX, controller.connectedType.value, "not left before the server is known")
        createdSyncRepository.clearSyncFailureState()
        controller.switchAsAgreed(CloudStorageType.NEXTCLOUD, request)
        testScheduler.advanceUntilIdle()
        assertEquals(CloudStorageType.DROPBOX, controller.connectedType.value)

        assertTrue(controller.confirmLeaving(checkNotNull(controller.leaveConfirmation.value) { "asked again" }))
        controller.switchAsAgreed(CloudStorageType.NEXTCLOUD, request)
        testScheduler.advanceUntilIdle()
        // No Nextcloud in this session: the connect fails, after the old provider is left.
        awaitConditionBlocking { controller.connectFailedType.value == CloudStorageType.NEXTCLOUD }
        assertNull(controller.connectedType.value)
    }

    /** A reconnect started while the question is open may end with another account connected. */
    @Test
    fun aReconnectClosesTheQuestionAtOnce() = runTest {
        val flow = HeldConnectFlow(OAuthTokens("AT2"))
        val controller = newController(tokenStorage = FakeTokenStorage().apply { save(OAuthTokens("AT")) }, connectFlow = flow)
        controller.askToLeave()
        val asked = checkNotNull(controller.leaveConfirmation.value)
        controller.reconnect()
        assertNull(controller.leaveConfirmation.value)
        assertFalse(controller.confirmLeaving(asked))
        assertNull(controller.leaveConfirmation.value, "nothing to ask about while a connection is being made")
        flow.gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        awaitConditionBlocking { controller.connectingType.value == null }
        assertEquals(CloudStorageType.DROPBOX, controller.connectedType.value, "the new connection stays")
    }

    /** Closed while the number is still being read, it must not appear afterwards. */
    @Test
    fun aQuestionClosedBeforeItAppearedStaysClosed() = runTest {
        val dispatcher = HoldingDispatcher()
        val controller = connectedController(dispatcher = dispatcher)
        try {
            controller.askToLeave()
            assertNull(controller.leaveConfirmation.value, "the number is not known yet")
            controller.closeLeaveConfirmation()
        } finally {
            // Released even when an assertion above fails: tearDown()'s cancelAndJoin would wait on a held block forever.
            dispatcher.release()
        }
        testScheduler.advanceUntilIdle()
        assertNull(controller.leaveConfirmation.value)
    }

    @Test
    fun leavingIsAskedThoughTheNumberCannotBeRead() = runTest {
        val controller = connectedController()
        driver.execute(null, "DROP INDEX idx_articles_body_wanted", 0)
        controller.askToLeave()
        assertEquals(0L, controller.leaveConfirmation.value?.missingTexts)
    }

    @Test
    fun switchToFailureLeavesLocalOnly() {
        val dropboxTokenStorage = FakeTokenStorage(OAuthTokens("AT"))
        val googleDriveTokenStorage = FakeTokenStorage()
        val session = multiProviderCloudSession(
            client = okAuthClient(),
            dropboxTokenStorage = dropboxTokenStorage,
            googleDriveTokenStorage = googleDriveTokenStorage,
            selectedType = settingsBackedSelection(CloudStorageType.DROPBOX),
            googleDriveConnectFlow = FakeCloudConnectFlow(Result.Err(CloudAuthException("connect failed"))),
        )
        val controller = newController(cloudSession = session)
        assertEquals(CloudStorageType.DROPBOX, controller.connectedType.value)

        controller.switchTo(CloudStorageType.GOOGLE_DRIVE)
        awaitConditionBlocking { controller.connectFailedType.value == CloudStorageType.GOOGLE_DRIVE }

        assertNull(controller.connectedType.value)
        assertEquals(CloudStorageType.GOOGLE_DRIVE, controller.connectFailedType.value)
        assertNull(controller.connectingType.value)
        // The Dropbox disconnect already happened (and is irreversible) before the Google Drive
        // connect attempt was made and failed — this is intentional per switchTo's design, not a bug.
        assertEquals(Result.Ok(null), dropboxTokenStorage.load())
        assertEquals(Result.Ok(null), googleDriveTokenStorage.load())
    }

    @Test
    fun lastSyncedAtTextReflectsSyncStateOnInit() {
        val expectedMillis = 1_234_567_890_123L
        db.sync_stateQueries.upsert(SYNC_STATE_LAST_SYNCED_AT, expectedMillis.toString())

        val controller = newController(tokenStorage = FakeTokenStorage(OAuthTokens("AT")))

        awaitConditionBlocking { controller.lastSyncedAtText.value == formatTimestamp(expectedMillis) }
    }

    /**
     * Constructing the controller (which Home's ViewModel depends on, on the UI thread) must not
     * read the last-synced time synchronously: the initial read runs on the controller's
     * `dispatcher`, from the activity collector's subscription replay, and fills
     * [CloudSyncController.lastSyncedAtText] once it gets there.
     *
     * Note: avoids `runTest`'s virtual scheduler for the same reason as
     * disconnectClearsConnectedTypeAndCloudStorageType above.
     */
    @Test
    fun lastSyncedAtTextIsFilledAfterConstructionOffTheConstructingThread() {
        val expectedMillis = 1_234_567_890_123L
        db.sync_stateQueries.upsert(SYNC_STATE_LAST_SYNCED_AT, expectedMillis.toString())
        val dispatcher = HoldingDispatcher()

        val controller = newController(tokenStorage = FakeTokenStorage(OAuthTokens("AT")), dispatcher = dispatcher)
        // The read is queued on the (held) dispatcher, not done inline during construction.
        assertNull(controller.lastSyncedAtText.value)

        dispatcher.release()

        awaitConditionBlocking { controller.lastSyncedAtText.value == formatTimestamp(expectedMillis) }
    }

    // Note: this test deliberately avoids `runTest`'s virtual scheduler, same reason as
    // disconnectClearsConnectedTypeAndCloudStorageType above — the controller's reactive collector
    // runs on the standalone UnconfinedTestDispatcher installed as Main in setUp(), not on
    // runTest's own TestCoroutineScheduler, so we poll with real wall-clock waits instead.
    @Test
    fun lastSyncedAtTextRefreshesWhenActivityCenterReportsSyncCompletion() {
        val activityCenter = ActivityCenter()
        val controller = newController(tokenStorage = FakeTokenStorage(OAuthTokens("AT")), activityCenter = activityCenter)
        assertNull(controller.lastSyncedAtText.value)

        // Simulate what SyncRepository.sync() does on success: write the new sync_state row, then
        // report a sync cycle through the same ActivityCenter the controller observes. A short real
        // delay (every real sync does at least one suspending network call) gives the controller's
        // collector — a StateFlow collector is conflated, so it can miss a value that is replaced
        // straight away — a chance to actually observe the true state before it flips back to false.
        val newMillis = 1_234_567_890_123L
        db.sync_stateQueries.upsert(SYNC_STATE_LAST_SYNCED_AT, newMillis.toString())
        runBlocking { activityCenter.trackSync { delay(50) } }

        awaitConditionBlocking { controller.lastSyncedAtText.value == formatTimestamp(newMillis) }
    }

    // Note: this test deliberately avoids `runTest`'s virtual scheduler, same reason as
    // disconnectClearsConnectedTypeAndCloudStorageType above.
    @Test
    fun disconnectClearsLastSyncedAtText() {
        val tokenStorage = FakeTokenStorage()
        tokenStorage.save(OAuthTokens("AT"))
        db.sync_stateQueries.upsert(SYNC_STATE_LAST_SYNCED_AT, "1234567890123")
        val controller = newController(tokenStorage = tokenStorage)
        assertEquals(CloudStorageType.DROPBOX, controller.connectedType.value)
        awaitConditionBlocking { controller.lastSyncedAtText.value != null }

        controller.disconnect()
        awaitConditionBlocking { controller.connectedType.value == null }

        assertNull(controller.lastSyncedAtText.value)
    }

    /**
     * The cloud-sync tab swaps its reset action for a reconnect one off this flag, so it has to
     * reach the controller at all — it travels on its own collector, separate from the one carrying
     * [CloudSyncController.lastSyncError].
     *
     * Note: avoids `runTest`'s virtual scheduler for the same reason as
     * disconnectClearsConnectedTypeAndCloudStorageType above.
     */
    @Test
    fun lastSyncAuthFailedMirrorsSyncRepositoryFlag() {
        val tokenStorage = FakeTokenStorage()
        tokenStorage.save(OAuthTokens("AT"))
        val cloud = AlwaysFailingCloudStorage()
        val controller = newController(tokenStorage = tokenStorage, syncCloudProvider = { cloud })

        runBlocking { createdSyncRepository.sync() }

        awaitConditionBlocking { controller.lastSyncAuthFailed.value }
        assertTrue(controller.lastSyncAuthFailed.value)
    }

    /**
     * [CloudSyncController.connected] — the shared [works.merc.keryx.app.presentation.ManualSync.connected]
     * that decides whether every UI shows "Sync now" at all — follows this controller's own connect
     * and disconnect.
     *
     * Note: avoids `runTest`'s virtual scheduler for the same reason as
     * disconnectClearsConnectedTypeAndCloudStorageType above.
     */
    @Test
    fun connectedFollowsConnectAndDisconnect() {
        val controller = newController(connectResult = Result.Ok(OAuthTokens("AT")))
        assertFalse(controller.connected.value)

        controller.connect(CloudStorageType.DROPBOX)
        awaitConditionBlocking { controller.connected.value }
        assertEquals(CloudStorageType.DROPBOX, controller.connectedType.value)

        controller.disconnect()
        awaitConditionBlocking { !controller.connected.value }
        assertNull(controller.connectedType.value)
    }

    /**
     * [CloudSyncController.disabledByAuth] is the one "why is Sync now disabled" decision every UI
     * reads; it turns on after a sync fails on authorization, and "sync now" is then disabled too.
     *
     * Note: avoids `runTest`'s virtual scheduler for the same reason as
     * disconnectClearsConnectedTypeAndCloudStorageType above.
     */
    @Test
    fun disabledByAuthIsTrueAfterAnAuthFailedSyncAndCanSyncNowIsFalse() {
        val tokenStorage = FakeTokenStorage()
        tokenStorage.save(OAuthTokens("AT"))
        val cloud = AlwaysFailingCloudStorage()
        val controller = newController(tokenStorage = tokenStorage, syncCloudProvider = { cloud })
        assertFalse(controller.disabledByAuth.value)
        assertTrue(controller.canSyncNow.value)

        runBlocking { createdSyncRepository.sync() }

        awaitConditionBlocking { controller.disabledByAuth.value }
        assertFalse(controller.canSyncNow.value)
    }

    @Test
    fun canSyncNowIsFalseWithNoProviderConnected() {
        val controller = newController()
        assertNull(controller.connectedType.value)

        assertFalse(controller.canSyncNow.value)
    }

    /**
     * A provider connected by code other than this controller — the first-run setup screen's
     * `SetupController`, which on desktop runs while this controller already exists — must still
     * reach [CloudSyncController.connectedType] and [CloudSyncController.canSyncNow] without a
     * restart, and so must a disconnect made the same way.
     *
     * Note: avoids `runTest`'s virtual scheduler for the same reason as syncingMirrorsActivityCenter.
     */
    @Test
    fun providerChangeMadeOutsideTheControllerUpdatesConnectedTypeAndCanSyncNow() {
        val tokenStorage = FakeTokenStorage()
        val authClient = okAuthClient()
        val session = singleProviderCloudSession(
            client = authClient,
            tokenStorage = tokenStorage,
            authManager = DropboxAuthManager(authClient, clock = { 0L }),
        )
        val controller = newController(cloudSession = session)
        assertNull(controller.connectedType.value)
        assertFalse(controller.canSyncNow.value)

        // What SetupController.connect does once OAuth succeeds, through its own service instance.
        val outside = CloudConnectionService(session, createdSettingsRepository, createdSyncRepository)
        runBlocking { outside.completeConnect(CloudStorageType.DROPBOX, OAuthTokens("AT")) }

        awaitConditionBlocking { controller.connectedType.value == CloudStorageType.DROPBOX }
        assertTrue(controller.canSyncNow.value)

        runBlocking { outside.tearDown(CloudStorageType.DROPBOX) }

        awaitConditionBlocking { controller.connectedType.value == null }
        assertFalse(controller.canSyncNow.value)
    }

    /**
     * The cloud-sync tab's "sync now" follows Home's cloud button: enabled only while nothing else
     * is running, including a sync this controller didn't start.
     *
     * Note: avoids `runTest`'s virtual scheduler for the same reason as syncingMirrorsActivityCenter.
     */
    @Test
    fun canSyncNowTracksActivityCenterIdleWhileConnected() {
        val tokenStorage = FakeTokenStorage()
        tokenStorage.save(OAuthTokens("AT"))
        val activityCenter = ActivityCenter()
        val controller = newController(tokenStorage = tokenStorage, activityCenter = activityCenter)
        assertTrue(controller.canSyncNow.value)

        val gate = CompletableDeferred<Unit>()
        val job = CoroutineScope(Dispatchers.Unconfined).launch {
            activityCenter.trackSync { gate.await() }
        }
        awaitConditionBlocking { !controller.idle.value }
        assertFalse(controller.canSyncNow.value)

        gate.complete(Unit)
        awaitConditionBlocking { controller.idle.value }
        assertTrue(controller.canSyncNow.value)
        runBlocking { job.join() }
    }

    /**
     * An authorization failure disables "sync now": a sync would only repeat it, and the row's own
     * "reconnect" is what fixes it.
     *
     * Note: avoids `runTest`'s virtual scheduler for the same reason as
     * disconnectClearsConnectedTypeAndCloudStorageType above.
     */
    @Test
    fun canSyncNowIsFalseWhileLastSyncFailedOnAuthorization() {
        val tokenStorage = FakeTokenStorage()
        tokenStorage.save(OAuthTokens("AT"))
        val cloud = AlwaysFailingCloudStorage()
        val controller = newController(tokenStorage = tokenStorage, syncCloudProvider = { cloud })
        assertTrue(controller.canSyncNow.value)

        runBlocking { createdSyncRepository.sync() }

        awaitConditionBlocking { controller.lastSyncAuthFailed.value }
        assertFalse(controller.canSyncNow.value)
    }

    /**
     * `syncNow()` runs a real sync through [SyncRepository] — observable as the sync the controller
     * mirrors — and the button disables itself for as long as that sync runs.
     *
     * Note: avoids `runTest`'s virtual scheduler for the same reason as syncingMirrorsActivityCenter.
     */
    @Test
    fun syncNowRunsASyncAndDisablesItselfUntilItFinishes() {
        val tokenStorage = FakeTokenStorage()
        tokenStorage.save(OAuthTokens("AT"))
        val gate = CompletableDeferred<Unit>()
        val controller = newController(
            tokenStorage = tokenStorage,
            syncCloudProvider = { GatedCloudStorage(gate) },
            dispatcher = testThreadDispatcher("cloud-sync-controller-test").also { testDispatchers += it },
        )
        assertFalse(controller.syncing.value)

        controller.syncNow()

        // Two separate collectors carry these, so wait on each rather than assume their order.
        awaitConditionBlocking { controller.syncing.value }
        awaitConditionBlocking { controller.syncPhase.value == SyncPhase.CHECKING }
        assertFalse(controller.canSyncNow.value)

        gate.complete(Unit)
        awaitConditionBlocking { !controller.syncing.value }
        assertFalse(controller.syncing.value)
    }

    /**
     * [CloudSyncController.runs] brackets every `syncNow()` with Started then Finished — what Home
     * re-trims its pinned rows on, whichever route started the sync.
     *
     * Note: avoids `runTest`'s virtual scheduler for the same reason as syncingMirrorsActivityCenter.
     */
    @Test
    fun syncNowEmitsStartedThenFinished() {
        val tokenStorage = FakeTokenStorage()
        tokenStorage.save(OAuthTokens("AT"))
        val controller = newController(tokenStorage = tokenStorage)
        val edges = java.util.concurrent.CopyOnWriteArrayList<ManualSyncEdge>()
        val collector = CoroutineScope(Dispatchers.Unconfined).launch { controller.runs.collect { edges += it } }
        try {
            controller.syncNow()

            awaitConditionBlocking { edges.size == 2 }
            assertEquals(listOf(ManualSyncEdge.Started, ManualSyncEdge.Finished), edges.toList())
        } finally {
            runBlocking { collector.cancelAndJoin() }
        }
    }

    /** A failing sync still ends with Finished, so a collector is never left mid-run. */
    @Test
    fun syncNowEmitsFinishedEvenWhenTheSyncFails() {
        val tokenStorage = FakeTokenStorage()
        tokenStorage.save(OAuthTokens("AT"))
        val cloud = AlwaysFailingCloudStorage()
        val controller = newController(tokenStorage = tokenStorage, syncCloudProvider = { cloud })
        val edges = java.util.concurrent.CopyOnWriteArrayList<ManualSyncEdge>()
        val collector = CoroutineScope(Dispatchers.Unconfined).launch { controller.runs.collect { edges += it } }
        try {
            controller.syncNow()

            awaitConditionBlocking { edges.size == 2 }
            assertEquals(listOf(ManualSyncEdge.Started, ManualSyncEdge.Finished), edges.toList())
            awaitConditionBlocking { controller.lastSyncAuthFailed.value }
        } finally {
            runBlocking { collector.cancelAndJoin() }
        }
    }

    /** A `syncNow()` that its guard turns away starts nothing, so it emits no edge either. */
    @Test
    fun syncNowEmitsNothingWhenItCannotSync() {
        val controller = newController()
        assertFalse(controller.canSyncNow.value)
        val edges = java.util.concurrent.CopyOnWriteArrayList<ManualSyncEdge>()
        val collector = CoroutineScope(Dispatchers.Unconfined).launch { controller.runs.collect { edges += it } }
        try {
            controller.syncNow()

            assertTrue(edges.isEmpty())
        } finally {
            runBlocking { collector.cancelAndJoin() }
        }
    }

    /**
     * A second `syncNow()` while the first is still in flight must be ignored. Without a local
     * in-flight flag the second call can race past [CloudSyncController.canSyncNow] before the
     * [ActivityCenter] collector updates [CloudSyncController.idle], causing a redundant sync to
     * queue behind [SyncRepository]'s mutex. A [HoldingDispatcher] holds the sync body so the
     * second call lands while `idle` is still true — the in-flight flag, not the idle gate, must be
     * what rejects it.
     *
     * Note: avoids `runTest`'s virtual scheduler for the same reason as syncingMirrorsActivityCenter.
     */
    @Test
    fun syncNowIgnoresSecondCallWhileFirstIsInFlight() {
        val tokenStorage = FakeTokenStorage()
        tokenStorage.save(OAuthTokens("AT"))
        val gate = CompletableDeferred<Unit>()
        val metadataCalls = AtomicInteger()
        val held = HoldingDispatcher()
        val controller = newController(
            tokenStorage = tokenStorage,
            syncCloudProvider = { GatedCloudStorage(gate, metadataCalls) },
            dispatcher = held,
        )
        assertTrue(controller.canSyncNow.value)

        controller.syncNow()
        try {
            // The sync body is held, so ActivityCenter hasn't seen it: idle is still true and only
            // the in-flight flag can be what disables the button.
            assertTrue(controller.idle.value)
            assertFalse(controller.canSyncNow.value)

            controller.syncNow() // must be ignored by the in-flight flag, not by idle
        } finally {
            // Released even when an assertion above fails: a block still held can never resume,
            // so tearDown()'s cancelAndJoin would wait on it forever.
            held.release()
            gate.complete(Unit)
        }
        awaitConditionBlocking { controller.canSyncNow.value }
        // One sync's worth (the pointer, the pre-delta file, and the pointer again once the send has failed); a second
        // sync queued behind the mutex would double this.
        assertEquals(3, metadataCalls.get())
    }

    /**
     * `reconnect()` must not stop at the teardown half: a disconnect that never connects
     * back would leave the user staring at an unconfigured provider after pressing a button labelled
     * "reconnect".
     *
     * Note: avoids `runTest`'s virtual scheduler for the same reason as
     * disconnectClearsConnectedTypeAndCloudStorageType above.
     */
    @Test
    fun reconnectTearsDownAndConnectsBackToTheSameProvider() {
        val tokenStorage = FakeTokenStorage()
        tokenStorage.save(OAuthTokens("AT"))
        val cloud = AlwaysFailingCloudStorage()
        // Holds the reconnect's authorization so the teardown is observable on its own: the test
        // starts on Dropbox, so awaiting Dropbox alone would pass even if reconnect() did nothing.
        val authorization = CompletableDeferred<Result<OAuthTokens>>()
        val connectFlow = object : CloudConnectFlow {
            override suspend fun connect(request: CloudConnectRequest): Result<CloudCredentials> = authorization.await()
        }
        val controller = newController(tokenStorage = tokenStorage, connectFlow = connectFlow, syncCloudProvider = { cloud })
        runBlocking { createdSyncRepository.sync() }
        awaitConditionBlocking { controller.lastSyncAuthFailed.value }

        controller.reconnect()

        // Torn down first; nothing can set it back while the authorization is held.
        awaitConditionBlocking { controller.connectedType.value == null }
        authorization.complete(Result.Ok(OAuthTokens("AT2")))

        // Back on the same provider — connect re-set it. connectingType stays set from reconnect()
        // until connect has re-set connectedType, so waiting for it to clear waits out the whole
        // cycle. The await is the assertion: re-reading the value afterwards could catch a transient
        // write from the settings watcher, which this test's multi-threaded Unconfined Main lets
        // interleave.
        awaitConditionBlocking {
            controller.connectingType.value == null && controller.connectedType.value == CloudStorageType.DROPBOX
        }
    }

    /**
     * A provider re-read that finished for a selection already superseded must not land. The window
     * collectLatest cannot close: the read completes (its resumption already queued on Main) before
     * the newer selection is persisted, so nothing cancels it. A StandardTestDispatcher Main holds
     * both resumptions until the test runs them, in that order.
     */
    @Test
    fun providerReadFinishedForASupersededSelectionIsNotApplied() {
        val main = StandardTestDispatcher()
        Dispatchers.setMain(main)
        val readDispatcher = HoldingDispatcher()
        val session = multiProviderCloudSession(
            client = okAuthClient(),
            dropboxTokenStorage = FakeTokenStorage(OAuthTokens("AT")),
            googleDriveTokenStorage = FakeTokenStorage(OAuthTokens("AT2")),
            selectedType = settingsBackedSelection(CloudStorageType.DROPBOX),
        )
        val controller = newController(cloudSession = session, dispatcher = readDispatcher)
        val history = mutableListOf<CloudStorageType?>()
        val recorder = CoroutineScope(Dispatchers.Unconfined).launch { controller.connectedType.collect { history += it } }
        try {
            main.scheduler.runCurrent()

            // The watcher starts re-reading for Google Drive; the read itself is held.
            createdSettingsRepository.saveLocalSettings(
                createdSettingsRepository.getLocalSettings().copy(cloudStorageType = CloudStorageType.GOOGLE_DRIVE.id),
            )
            main.scheduler.runCurrent()
            // The read completes (Google Drive), queuing its resumption on Main...
            readDispatcher.release()
            // ...and only then does the selection move on, before Main has run anything.
            createdSettingsRepository.saveLocalSettings(createdSettingsRepository.getLocalSettings().copy(cloudStorageType = null))
            main.scheduler.advanceUntilIdle()

            // Google Drive differs from both the initial and the final value, so it can only appear in
            // the history through the stale read.
            assertEquals(listOf(CloudStorageType.DROPBOX, null), history)
        } finally {
            // Cancel while Main can still be driven, pass or fail: tearDown()'s cancelAndJoin would
            // otherwise wait forever on cancellation work queued on a dispatcher nothing runs any more.
            recorder.cancel()
            controller.viewModelScope.cancel()
            main.scheduler.advanceUntilIdle()
        }
    }

    // Note: this test deliberately avoids `runTest`'s virtual scheduler, same reason as
    // disconnectClearsConnectedTypeAndCloudStorageType above.
    @Test
    fun disconnectClearsLastSyncErrorText() {
        val tokenStorage = FakeTokenStorage()
        tokenStorage.save(OAuthTokens("AT"))
        val cloud = AlwaysFailingCloudStorage()
        val controller = newController(tokenStorage = tokenStorage, syncCloudProvider = { cloud })
        runBlocking { createdSyncRepository.sync() }
        awaitConditionBlocking { controller.lastSyncError.value == ErrorKind.CLOUD_AUTH }

        controller.disconnect()
        // Await the actual condition being asserted, not just connectedType: lastSyncError is
        // updated by an independent collector coroutine (init block) reacting to
        // clearSyncFailureState()'s StateFlow write, so polling connectedType alone gives no
        // happens-before guarantee for it.
        awaitConditionBlocking { controller.connectedType.value == null && controller.lastSyncError.value == null }

        assertNull(controller.lastSyncError.value)
    }

    // Note: this test deliberately avoids `runTest`'s virtual scheduler, same reason as
    // disconnectClearsConnectedTypeAndCloudStorageType above — switchTo's disconnect(oldType) call
    // performs a real (mocked) HTTP revoke whose completion is dispatched on a real thread outside
    // the TestCoroutineScheduler, so we poll with real wall-clock waits instead.
    @Test
    fun switchToClearsLastSyncErrorTextFromOldProvider() {
        val dropboxTokenStorage = FakeTokenStorage(OAuthTokens("AT"))
        val googleDriveTokenStorage = FakeTokenStorage()
        val session = multiProviderCloudSession(
            client = okAuthClient(),
            dropboxTokenStorage = dropboxTokenStorage,
            googleDriveTokenStorage = googleDriveTokenStorage,
            selectedType = settingsBackedSelection(CloudStorageType.DROPBOX),
            // Blocks indefinitely on OAuth, so the new provider's own connect/sync never runs —
            // isolating the fix (clearing on disconnect) from a later successful sync also clearing it.
            googleDriveConnectFlow = SuspendingCloudConnectFlow(),
        )
        val cloud = AlwaysFailingCloudStorage()
        val controller = newController(cloudSession = session, syncCloudProvider = { cloud })
        runBlocking { createdSyncRepository.sync() }
        awaitConditionBlocking { controller.lastSyncError.value == ErrorKind.CLOUD_AUTH }

        controller.switchTo(CloudStorageType.GOOGLE_DRIVE)
        // connectingType flips to GOOGLE_DRIVE synchronously at the top of switchTo(), before the old
        // provider is even disconnected — wait for canCancelConnect instead, which only becomes true
        // once connect(newType) is underway (i.e. after clearSyncFailureState() has already run). Also
        // await lastSyncError directly: it's updated by an independent collector coroutine
        // reacting to clearSyncFailureState()'s StateFlow write, so canCancelConnect alone gives no
        // happens-before guarantee for it (see disconnectClearsLastSyncErrorText for the same race).
        awaitConditionBlocking { controller.canCancelConnect.value && controller.lastSyncError.value == null }

        assertNull(controller.lastSyncError.value)
    }

    // Note: this test deliberately avoids `runTest`'s virtual scheduler, same reason as
    // disconnectClearsConnectedTypeAndCloudStorageType above.
    @Test
    fun lastSyncErrorMirrorsSyncRepositoryLastSyncError() {
        // The cloud-sync tab shows this as the reason the connected provider isn't syncing, so it
        // has to track SyncRepository.lastSyncError in both directions.
        val tokenStorage = FakeTokenStorage()
        tokenStorage.save(OAuthTokens("AT"))
        val cloud = AlwaysFailingCloudStorage()
        var failing = true
        val controller = newController(tokenStorage = tokenStorage, syncCloudProvider = { if (failing) cloud else null })
        assertNull(controller.lastSyncError.value)

        runBlocking { createdSyncRepository.sync() }
        awaitConditionBlocking { controller.lastSyncError.value == ErrorKind.CLOUD_AUTH }

        // Local-only from here on, so the next sync is a success and must clear the reason.
        failing = false
        runBlocking { createdSyncRepository.sync() }
        awaitConditionBlocking { controller.lastSyncError.value == null }
    }

    /** Records every request it is handed and answers each with [result]. */
    private class RecordingConnectFlow(private val result: Result<CloudCredentials>) : CloudConnectFlow {
        val requests = java.util.concurrent.CopyOnWriteArrayList<CloudConnectRequest>()
        override suspend fun connect(request: CloudConnectRequest): Result<CloudCredentials> {
            requests += request
            return result
        }
    }

    private val nextcloudCredentials = AppPasswordCredentials(
        serverUrl = "https://cloud.example.com",
        userId = "alice",
        loginName = "alice",
        appPassword = "pw",
    )

    @Test
    fun connectHandsTheServerRequestToTheConnectFlow() = runTest {
        val flow = RecordingConnectFlow(Result.Ok(OAuthTokens("AT")))
        val controller = newController(connectFlow = flow)
        val request = CloudConnectRequest(serverUrl = "https://cloud.example.com")

        controller.connect(CloudStorageType.DROPBOX, request)
        testScheduler.advanceUntilIdle()

        assertSame(request, flow.requests.single())
        assertEquals(CloudStorageType.DROPBOX, controller.connectedType.value)
    }

    @Test
    fun connectWithoutARequestHandsTheFlowNone() = runTest {
        val flow = RecordingConnectFlow(Result.Ok(OAuthTokens("AT")))
        val controller = newController(connectFlow = flow)

        controller.connect(CloudStorageType.DROPBOX)
        testScheduler.advanceUntilIdle()

        assertSame(CloudConnectRequest.NONE, flow.requests.single())
    }

    /**
     * The reconnect starts by clearing the stored credentials, so the server the dialog starts from
     * has to be read before it — and reading it must change nothing.
     */
    @Test
    fun reconnectServerUrlReturnsTheStoredServerWithoutTearingAnythingDown() = runTest {
        val tokenStorage = FakeTokenStorage(nextcloudCredentials)
        val controller = newController(tokenStorage = tokenStorage)

        assertEquals("https://cloud.example.com", controller.reconnectServerUrl())
        assertEquals(CloudStorageType.DROPBOX, controller.connectedType.value)
        assertEquals(Result.Ok(nextcloudCredentials), tokenStorage.load())
    }

    @Test
    fun reconnectServerUrlIsNullForOAuthTokensOrWhenNotConnected() = runTest {
        assertNull(newController(tokenStorage = FakeTokenStorage(OAuthTokens("AT"))).reconnectServerUrl())
        assertNull(newController(tokenStorage = FakeTokenStorage()).reconnectServerUrl())
    }

    /** Note: avoids `runTest`'s virtual scheduler, like reconnectTearsDownAndConnectsBackToTheSameProvider. */
    @Test
    fun reconnectHandsTheServerRequestToTheConnectFlow() {
        val tokenStorage = FakeTokenStorage(nextcloudCredentials)
        val flow = RecordingConnectFlow(Result.Ok(nextcloudCredentials.copy(appPassword = "pw2")))
        val controller = newController(tokenStorage = tokenStorage, connectFlow = flow)
        val request = CloudConnectRequest(serverUrl = "https://cloud.example.com")

        controller.reconnect(request)
        awaitConditionBlocking { flow.requests.isNotEmpty() && controller.connectingType.value == null }

        assertSame(request, flow.requests.single())
        assertEquals("pw2", (tokenStorage.load().valueOrNull as? AppPasswordCredentials)?.appPassword)
    }

    /** Note: avoids `runTest`'s virtual scheduler, like switchToDisconnectsOldProviderAndConnectsNewProvider. */
    @Test
    fun switchToHandsTheServerRequestToTheNewProvidersConnectFlow() {
        val flow = RecordingConnectFlow(Result.Ok(OAuthTokens("AT2")))
        val session = multiProviderCloudSession(
            client = okAuthClient(),
            dropboxTokenStorage = FakeTokenStorage(OAuthTokens("AT")),
            googleDriveTokenStorage = FakeTokenStorage(),
            selectedType = settingsBackedSelection(CloudStorageType.DROPBOX),
            googleDriveConnectFlow = flow,
        )
        val controller = newController(cloudSession = session)
        val request = CloudConnectRequest(serverUrl = "https://cloud.example.com")

        controller.switchTo(CloudStorageType.GOOGLE_DRIVE, request)
        awaitConditionBlocking { flow.requests.isNotEmpty() && controller.connectingType.value == null }

        assertSame(request, flow.requests.single())
    }
}
