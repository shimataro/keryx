package works.merc.keryx.app.presentation.setup

import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.db.SqlDriver
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import works.merc.keryx.app.FakeCloudConnectFlow
import works.merc.keryx.app.FakeTokenStorage
import works.merc.keryx.app.SuspendingCloudConnectFlow
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudStorageType
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.valueOrNull
import works.merc.keryx.app.data.cloud.CloudCredentials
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
import works.merc.keryx.app.domain.NotificationCenter
import works.merc.keryx.app.domain.SettingsRepository
import works.merc.keryx.app.domain.SyncRepository
import works.merc.keryx.app.domain.SyncScheduler
import works.merc.keryx.app.emptyTempDir
import works.merc.keryx.app.inMemoryDb
import works.merc.keryx.app.platform.AppDirs
import works.merc.keryx.app.platform.FileIO
import works.merc.keryx.app.singleProviderCloudSession
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Counts [dispatch] calls, so a test can assert that `withContext(dispatcher)` actually ran — then
 * runs the block immediately rather than delegating to [Dispatchers.Unconfined], whose real
 * synchronous-execution trick lives behind `isDispatchNeeded() == false` and isn't reached when
 * `dispatch()` is invoked directly.
 */
private class CountingDispatcher : CoroutineDispatcher() {
    var dispatchCount = 0
        private set

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        dispatchCount++
        block.run()
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SetupControllerTest {

    private lateinit var driver: SqlDriver
    private lateinit var db: KeryxDatabase
    private val dir = FileIO.join(AppDirs.tempDir(), "setup-vm-test-${Random.nextInt()}")

    // ViewModels created via newViewModel(). Their viewModelScope is not tied to runTest's scope,
    // so it must be cancelled explicitly before driver.close() — otherwise in-flight coroutines
    // outlive the test and can throw against the closed driver, surfacing (flakily, on another
    // test) as kotlinx.coroutines.test.UncaughtExceptionsBeforeTest.
    private val createdViewModels = mutableListOf<SetupController>()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        val (d, database) = inMemoryDb()
        driver = d
        db = database
    }

    @AfterTest
    fun tearDown() {
        createdViewModels.forEach { it.viewModelScope.cancel() }
        createdViewModels.clear()
        Dispatchers.resetMain()
        driver.close()
        FileIO.delete(FileIO.join(dir, "local_settings.json"))
    }

    private fun newViewModel(
        connectResult: Result<OAuthTokens> = Result.Ok(OAuthTokens("AT")),
        tokenStorage: TokenStorage = FakeTokenStorage(),
        clock: Clock = Clock { 0L },
        connectFlow: CloudConnectFlow? = null,
        dispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    ): SetupController {
        val syncScheduler = SyncScheduler {}
        // Unconfined write dispatcher so SettingsRepository.completeSetup() runs its disk write
        // inline, keeping the store.load() assertions deterministic under runTest.
        val settingsRepository =
            SettingsRepository(db, LocalSettingsStore(dirOverride = dir), syncScheduler, clock, writeDispatcher = Dispatchers.Unconfined)
        val syncRepository = SyncRepository(
            driver = driver,
            db = db,
            ftsManager = FtsManager(driver),
            cloudProvider = { null },
            clock = clock,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            activityCenter = ActivityCenter(),
            notificationCenter = NotificationCenter(),
            localDbPath = "unused",
            tempDir = "unused",
            dataDir = emptyTempDir(),
        )
        val authClient = HttpClient(MockEngine { respond("{}", HttpStatusCode.OK) }) { expectSuccess = false }
        val authManager = DropboxAuthManager(authClient, clock = clock)
        val cloudSession = singleProviderCloudSession(
            client = authClient,
            tokenStorage = tokenStorage,
            authManager = authManager,
            clock = clock,
            connectFlow = connectFlow ?: FakeCloudConnectFlow(connectResult),
        )
        return SetupController(
            settingsRepository, cloudSession, syncRepository,
            CloudConnectionService(cloudSession, settingsRepository, syncRepository), dispatcher,
        )
            .also { createdViewModels += it }
    }

    @Test
    fun chooseLocalOnlySavesNullCloudStorageTypeAndInvokesOnDone() = runTest {
        val vm = newViewModel()
        var onDoneCalled = false

        vm.chooseLocalOnly { onDoneCalled = true }
        testScheduler.advanceUntilIdle()

        assertTrue(onDoneCalled)
        assertEquals(SetupPhase.IDLE, vm.phase.value)
        assertTrue(LocalSettingsStore(dirOverride = dir).isSetupComplete())
    }

    @Test
    fun chooseLocalOnlyClearsPreviouslySetCloudStorageType() = runTest {
        val store = LocalSettingsStore(dirOverride = dir)
        store.save(LocalSettings(cloudStorageType = "dropbox"))
        val vm = newViewModel()

        vm.chooseLocalOnly {}
        testScheduler.advanceUntilIdle()

        assertNull(store.load().cloudStorageType)
    }

    @Test
    fun connectSuccessSavesTokensAndSettingsThenInvokesOnDone() = runTest {
        val tokenStorage = FakeTokenStorage()
        val store = LocalSettingsStore(dirOverride = dir)
        val vm = newViewModel(
            connectResult = Result.Ok(OAuthTokens("AT", "RT")),
            tokenStorage = tokenStorage,
        )
        var onDoneCalled = false

        vm.connect(CloudStorageType.DROPBOX) { onDoneCalled = true }
        testScheduler.advanceUntilIdle()

        assertEquals(SetupPhase.IDLE, vm.phase.value)
        assertFalse(vm.canCancelConnect.value)
        assertTrue(onDoneCalled)
        assertEquals("AT", (tokenStorage.load().valueOrNull as? OAuthTokens)?.accessToken)
        assertEquals("dropbox", store.load().cloudStorageType)
        assertTrue(store.isSetupComplete())
    }

    @Test
    fun connectFailureEndsInErrorPhaseAndDoesNotInvokeOnDone() = runTest {
        val vm = newViewModel(
            connectResult = Result.Err(CloudAuthException("connect failed")),
        )
        var onDoneCalled = false

        vm.connect(CloudStorageType.DROPBOX) { onDoneCalled = true }
        testScheduler.advanceUntilIdle()

        assertEquals(SetupPhase.ERROR, vm.phase.value)
        assertFalse(vm.canCancelConnect.value)
        assertFalse(onDoneCalled)
        assertFalse(LocalSettingsStore(dirOverride = dir).isSetupComplete())
    }

    @Test
    fun cancelConnectDuringOAuthWaitResetsPhaseAndDoesNotPersistSettings() = runTest {
        val tokenStorage = FakeTokenStorage()
        val store = LocalSettingsStore(dirOverride = dir)
        val vm = newViewModel(tokenStorage = tokenStorage, connectFlow = SuspendingCloudConnectFlow())
        var onDoneCalled = false

        vm.connect(CloudStorageType.DROPBOX) { onDoneCalled = true }
        testScheduler.advanceUntilIdle()
        assertEquals(SetupPhase.CONNECTING, vm.phase.value)
        assertTrue(vm.canCancelConnect.value)

        vm.cancelConnect()
        testScheduler.advanceUntilIdle()

        assertEquals(SetupPhase.IDLE, vm.phase.value)
        assertFalse(vm.canCancelConnect.value)
        assertFalse(onDoneCalled)
        assertEquals(Result.Ok(null), tokenStorage.load())
        assertFalse(store.isSetupComplete())
    }

    @Test
    fun connectSuccessRunsTokenSaveFlushAndSyncOnTheInjectedDispatcher() = runTest {
        val counting = CountingDispatcher()
        val vm = newViewModel(
            connectResult = Result.Ok(OAuthTokens("AT", "RT")),
            dispatcher = counting,
        )

        vm.connect(CloudStorageType.DROPBOX) {}
        testScheduler.advanceUntilIdle()

        assertEquals(SetupPhase.IDLE, vm.phase.value)
        // Two withContext(dispatcher) hops: CloudConnectionService.completeConnect() (token save +
        // settings flush) and sync().
        assertTrue(counting.dispatchCount >= 2)
    }

    /** Records the request it was handed, then suspends until cancelled — an in-flight sign-in. */
    private class RecordingSuspendingConnectFlow : CloudConnectFlow {
        var request: CloudConnectRequest? = null
        override suspend fun connect(request: CloudConnectRequest): Result<CloudCredentials> {
            this.request = request
            awaitCancellation()
        }
    }

    @Test
    fun connectHandsTheServerRequestToTheFlowAndReportsTheConnectingType() = runTest {
        val flow = RecordingSuspendingConnectFlow()
        val vm = newViewModel(connectFlow = flow)
        val request = CloudConnectRequest(serverUrl = "https://cloud.example.com")

        vm.connect(CloudStorageType.DROPBOX, request) {}
        testScheduler.advanceUntilIdle()

        assertSame(request, flow.request)
        assertEquals(CloudStorageType.DROPBOX, vm.connectingType.value)

        vm.cancelConnect()
        testScheduler.advanceUntilIdle()

        assertNull(vm.connectingType.value)
    }

    @Test
    fun connectWithoutARequestHandsTheFlowNone() = runTest {
        val flow = RecordingSuspendingConnectFlow()
        val vm = newViewModel(connectFlow = flow)

        vm.connect(CloudStorageType.DROPBOX) {}
        testScheduler.advanceUntilIdle()

        assertSame(CloudConnectRequest.NONE, flow.request)
        vm.cancelConnect()
        testScheduler.advanceUntilIdle()
    }

    @Test
    fun connectingTypeClearsOnceTheConnectFinishes() = runTest {
        val vm = newViewModel(connectResult = Result.Err(CloudAuthException("connect failed")))

        vm.connect(CloudStorageType.DROPBOX) {}
        testScheduler.advanceUntilIdle()

        assertNull(vm.connectingType.value)
    }
}
