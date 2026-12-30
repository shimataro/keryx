package works.merc.keryx.app.domain

import app.cash.sqldelight.db.SqlDriver
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.FakeTokenStorage
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudStorageType
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.valueOrNull
import works.merc.keryx.app.core.SYNC_STATE_KS_DEVICE_ID
import works.merc.keryx.app.core.SYNC_STATE_KS_GENERATION
import works.merc.keryx.app.core.SYNC_STATE_KS_LAST_SEQ
import works.merc.keryx.app.data.cloud.CloudCredentials
import works.merc.keryx.app.data.cloud.CloudFileEntry
import works.merc.keryx.app.data.cloud.CloudFileMeta
import works.merc.keryx.app.data.cloud.CloudStorage
import works.merc.keryx.app.data.cloud.DropboxAuthManager
import works.merc.keryx.app.data.cloud.OAuthTokens
import works.merc.keryx.app.data.cloud.TokenClearOutcome
import works.merc.keryx.app.data.cloud.TokenSaveOutcome
import works.merc.keryx.app.data.cloud.TokenStorage
import works.merc.keryx.app.data.local.FtsManager
import works.merc.keryx.app.data.local.LocalSettings
import works.merc.keryx.app.data.local.LocalSettingsStore
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.emptyTempDir
import works.merc.keryx.app.inMemoryDb
import works.merc.keryx.app.multiProviderCloudSession
import works.merc.keryx.app.platform.AppDirs
import works.merc.keryx.app.platform.FileIO
import works.merc.keryx.app.singleProviderCloudSession
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A [CloudStorage] whose every call fails authentication — drives a sync into its auth-failed state. */
private class AuthFailingCloudStorage : CloudStorage {
    private fun fail(): Result.Err = Result.Err(CloudAuthException("token rejected"))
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
 * A [CloudStorage] whose first call suspends until [gate] completes, holding the sync's lock meanwhile even once the
 * teardown stops the sync — as a merge that cannot be cancelled halfway does.
 */
private class GatedCloudStorage(private val delegate: CloudStorage) : CloudStorage by delegate {
    val gate = CompletableDeferred<Unit>()
    val entered = CompletableDeferred<Unit>()
    private suspend fun hold() {
        entered.complete(Unit)
        withContext(NonCancellable) { gate.await() }
    }
    override suspend fun authenticate(): Result<Unit> { hold(); return delegate.authenticate() }
    override suspend fun metadata(path: String): Result<CloudFileMeta?> { hold(); return delegate.metadata(path) }
}

class CloudConnectionServiceTest {
    private val dir = FileIO.join(AppDirs.tempDir(), "cloud-connection-test-${Random.nextInt()}")
    private lateinit var driver: SqlDriver
    private lateinit var db: KeryxDatabase
    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @BeforeTest
    fun setUp() {
        val (d, database) = inMemoryDb()
        driver = d
        db = database
    }

    @AfterTest
    fun tearDown() {
        syncScope.cancel()
        driver.close()
        FileIO.delete(FileIO.join(dir, "local_settings.json"))
    }

    // Unconfined write dispatcher so flush() writes inline and store.load() reflects it at once.
    private fun settingsRepository(database: KeryxDatabase = db): SettingsRepository =
        SettingsRepository(database, LocalSettingsStore(dirOverride = dir), SyncScheduler {}, Clock { 0L }, writeDispatcher = Dispatchers.Unconfined)

    private fun syncRepository(cloud: CloudStorage?, notifications: NotificationCenter = NotificationCenter()): SyncRepository = SyncRepository(
        driver = driver,
        db = db,
        ftsManager = FtsManager(driver),
        cloudProvider = { cloud },
        clock = Clock { 0L },
        scope = syncScope,
        activityCenter = ActivityCenter(),
        notificationCenter = notifications,
        localDbPath = "unused",
        tempDir = "unused",
        dataDir = emptyTempDir(),
    )

    private fun cloudSession(tokenStorage: FakeTokenStorage, settings: SettingsRepository): CloudSession {
        val client = HttpClient(MockEngine { respond("{}", HttpStatusCode.OK) }) { expectSuccess = false }
        return singleProviderCloudSession(
            client = client,
            tokenStorage = tokenStorage,
            authManager = DropboxAuthManager(client, clock = Clock { 0L }),
            // Mirrors production: the selected provider is whatever local settings say.
            selectedType = { CloudStorageType.fromId(settings.getLocalSettings().cloudStorageType) },
        )
    }

    /**
     * The sync bookkeeping cannot be cleared (a full disk, say): a disconnect still removes the credentials and the
     * selection, and reports the failure, while a connect saves nothing, since its first sync would go on from the old state.
     */
    @Test
    fun aFailureToClearTheSyncStateStopsAConnectButNotADisconnect() = runTest {
        val tokenStorage = FakeTokenStorage(OAuthTokens("old", "RT"))
        val settings = settingsRepository()
        settings.mutateLocalSettings { it.copy(cloudStorageType = CloudStorageType.DROPBOX.id) }
        val service = CloudConnectionService(cloudSession(tokenStorage, settings), settings, syncRepository(null))
        db.sync_stateQueries.upsert(SYNC_STATE_KS_GENERATION, "g")
        driver.execute(null, "CREATE TRIGGER fail_clear BEFORE DELETE ON sync_state BEGIN SELECT RAISE(ABORT, 'disk full'); END", 0)

        assertFails { service.completeConnect(CloudStorageType.DROPBOX, OAuthTokens("new", "RT")) }
        assertEquals(Result.Ok(OAuthTokens("old", "RT")), tokenStorage.load())

        assertFails { service.tearDown(CloudStorageType.DROPBOX) }
        assertEquals(Result.Ok(null), tokenStorage.load())
        assertNull(settings.getLocalSettings().cloudStorageType)

        // Connecting again clears what the disconnect could not.
        driver.execute(null, "DROP TRIGGER fail_clear", 0)
        service.completeConnect(CloudStorageType.DROPBOX, OAuthTokens("new", "RT"))
        assertNull(db.sync_stateQueries.get(SYNC_STATE_KS_GENERATION).executeAsOneOrNull())
        assertEquals(CloudStorageType.DROPBOX.id, settings.getLocalSettings().cloudStorageType)
    }

    @Test
    fun completeConnectSavesTokensAndFlushesTheProviderSelectionToDisk() = runTest {
        val tokenStorage = FakeTokenStorage()
        val settings = settingsRepository()
        val session = cloudSession(tokenStorage, settings)
        val service = CloudConnectionService(session, settings, syncRepository(null))
        // Stop the coalesced background writer, so only an explicit flush() can reach the disk:
        // the file below then proves completeConnect flushed rather than left it to that writer.
        settings.close()
        val store = LocalSettingsStore(dirOverride = dir)
        assertNull(store.load().cloudStorageType)

        service.completeConnect(CloudStorageType.DROPBOX, OAuthTokens("AT", "RT"))

        assertEquals(Result.Ok(OAuthTokens("AT", "RT")), tokenStorage.load())
        assertEquals("dropbox", settings.getLocalSettings().cloudStorageType)
        assertEquals("dropbox", store.load().cloudStorageType, "provider selection must be on disk on return")
        assertEquals(CloudStorageType.DROPBOX, session.connectedType())
    }

    /**
     * The selected provider's credentials read as missing for a moment (an unavailable store can), so the
     * UI offered a plain connect to another one. Completing it must not leave the first one's credentials
     * stored and its grant in place.
     */
    @Test
    fun completeConnectTearsDownAnotherProviderThatIsStillSelected() = runTest {
        val revoked = mutableListOf<String>()
        val client = HttpClient(MockEngine { revoked += it.url.host; respond("{}", HttpStatusCode.OK) }) { expectSuccess = false }
        val dropbox = FakeTokenStorage(OAuthTokens("AT", "RT"))
        val googleDrive = FakeTokenStorage()
        LocalSettingsStore(dirOverride = dir).save(LocalSettings(cloudStorageType = "dropbox"))
        val settings = settingsRepository()
        val session = multiProviderCloudSession(
            client = client,
            dropboxTokenStorage = dropbox,
            googleDriveTokenStorage = googleDrive,
            selectedType = { CloudStorageType.fromId(settings.getLocalSettings().cloudStorageType) },
        )
        val service = CloudConnectionService(session, settings, syncRepository(null))

        service.completeConnect(CloudStorageType.GOOGLE_DRIVE, OAuthTokens("AT2", "RT2"))

        assertEquals(Result.Ok(null), dropbox.load())
        assertEquals(listOf("api.dropboxapi.com"), revoked)
        assertEquals(Result.Ok(OAuthTokens("AT2", "RT2")), googleDrive.load())
        assertEquals(CloudStorageType.GOOGLE_DRIVE, session.connectedType())
    }

    /** Authorizing the selected provider again replaces its credentials; nothing of it is revoked. */
    @Test
    fun completeConnectToTheSelectedProviderDoesNotRevokeIt() = runTest {
        val requests = mutableListOf<String>()
        val client = HttpClient(MockEngine { requests += it.url.host; respond("{}", HttpStatusCode.OK) }) { expectSuccess = false }
        val dropbox = FakeTokenStorage(OAuthTokens("AT", "RT"))
        LocalSettingsStore(dirOverride = dir).save(LocalSettings(cloudStorageType = "dropbox"))
        val settings = settingsRepository()
        val session = multiProviderCloudSession(
            client = client,
            dropboxTokenStorage = dropbox,
            googleDriveTokenStorage = FakeTokenStorage(),
            selectedType = { CloudStorageType.fromId(settings.getLocalSettings().cloudStorageType) },
        )

        CloudConnectionService(session, settings, syncRepository(null))
            .completeConnect(CloudStorageType.DROPBOX, OAuthTokens("AT2", "RT2"))

        assertEquals(emptyList(), requests)
        assertEquals(Result.Ok(OAuthTokens("AT2", "RT2")), dropbox.load())
    }

    @Test
    fun tearDownDisconnectsClearsTheSyncFailureStateAndTheProviderSelection() = runTest {
        val tokenStorage = FakeTokenStorage(OAuthTokens("AT", "RT"))
        LocalSettingsStore(dirOverride = dir).save(LocalSettings(cloudStorageType = "dropbox"))
        val settings = settingsRepository()
        val session = cloudSession(tokenStorage, settings)
        val sync = syncRepository(AuthFailingCloudStorage())
        val service = CloudConnectionService(session, settings, sync)
        // Leave behind what a failing connection accumulates: an auth failure and a sync identity.
        assertIs<Result.Err>(sync.sync())
        assertTrue(sync.lastSyncAuthFailed.value)
        assertNotNull(sync.lastSyncError.value)
        db.sync_stateQueries.upsert(SYNC_STATE_KS_DEVICE_ID, "0f0f0f0f-0000-4000-8000-000000000001")
        db.sync_bookkeepingQueries.setCapture(enabled = 1, fullPending = 1)

        service.tearDown(CloudStorageType.DROPBOX)

        assertEquals(Result.Ok(null), tokenStorage.load())
        assertNull(session.connectedType())
        assertFalse(sync.lastSyncAuthFailed.value)
        assertNull(sync.lastSyncError.value)
        assertNull(db.sync_stateQueries.get(SYNC_STATE_KS_DEVICE_ID).executeAsOneOrNull())
        assertEquals(0L, db.sync_bookkeepingQueries.captureState().executeAsOne().enabled)
        assertNull(settings.getLocalSettings().cloudStorageType)
    }

    /**
     * A connect after a teardown that never finished (or with no teardown at all) must not inherit
     * the old generation: with `ks_generation` and `ks_last_seq >= 1` left behind, the first sync
     * against an empty folder would only create a pointer to that generation and never send a base.
     */
    @Test
    fun completeConnectClearsLeftoverSyncStateSoTheFirstSyncSendsAFullBase() = runTest {
        val cloud = FakeCloudStorage()
        val device = SyncDevice("a", cloud, Clock { 1_000L }, backgroundScope, idSource(Random(7)))
        try {
            val oldGeneration = "0f0f0f0f-0000-4000-8000-0000000000aa"
            device.db.sync_stateQueries.upsert(SYNC_STATE_KS_DEVICE_ID, "0f0f0f0f-0000-4000-8000-0000000000bb")
            device.db.sync_stateQueries.upsert(SYNC_STATE_KS_GENERATION, oldGeneration)
            device.db.sync_stateQueries.upsert(SYNC_STATE_KS_LAST_SEQ, "1")
            device.db.sync_bookkeepingQueries.setCapture(enabled = 1, fullPending = 0)
            device.driver.execute(null, "INSERT INTO feeds (id, url, title, updated_at, created_at) VALUES ('f1', 'https://ex.com/f1', 'F1', 1, 1)", 0)
            val settings = settingsRepository(device.db)
            val service = CloudConnectionService(cloudSession(FakeTokenStorage(), settings), settings, device.repo)

            service.completeConnect(CloudStorageType.DROPBOX, OAuthTokens("AT", "RT"))
            assertIs<Result.Ok<Unit>>(device.repo.sync())

            val names = cloud.transportNames()
            val newGeneration = device.state(SYNC_STATE_KS_GENERATION)
            assertNotNull(newGeneration)
            assertTrue(newGeneration != oldGeneration, "must join a fresh generation, not point at the old one")
            assertTrue(names.none { it.generation == oldGeneration }, "nothing may be sent into the old generation: $names")
            assertTrue(
                names.any { it.kind == TransportFileKind.BASE && it.generation == newGeneration },
                "the first sync must send a full base: $names",
            )
        } finally {
            device.close()
        }
    }

    /**
     * Forced interleaving: a sync holds the sync lock (its cloud call is parked on a gate), the
     * teardown is cancelled while it waits for that lock, and only then is the sync released. The
     * teardown must still clear the connection state and the provider selection.
     */
    @Test
    fun tearDownCancelledWhileWaitingForTheSyncLockStillFinishes() = runTest {
        val tokenStorage = FakeTokenStorage(OAuthTokens("AT", "RT"))
        LocalSettingsStore(dirOverride = dir).save(LocalSettings(cloudStorageType = "dropbox"))
        val settings = settingsRepository()
        val session = cloudSession(tokenStorage, settings)
        val cloud = GatedCloudStorage(FakeCloudStorage())
        val sync = syncRepository(cloud)
        val service = CloudConnectionService(session, settings, sync)
        db.sync_stateQueries.upsert(SYNC_STATE_KS_DEVICE_ID, "0f0f0f0f-0000-4000-8000-000000000001")
        db.sync_bookkeepingQueries.setCapture(enabled = 1, fullPending = 1)

        val running = syncScope.async { sync.sync() }
        withContext(Dispatchers.Default) { withTimeout(5_000) { cloud.entered.await() } }

        val teardownScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        // Undispatched: it has reached the lock the parked sync holds once this returns.
        val teardown = teardownScope.launch(start = CoroutineStart.UNDISPATCHED) { service.tearDown(CloudStorageType.DROPBOX) }
        teardown.cancel()
        assertNotNull(tokenStorage.load().valueOrNull, "the credentials stay until the sync has stopped")
        assertFalse(teardown.isCompleted, "the teardown cannot finish while the sync holds the lock")

        cloud.gate.complete(Unit)
        withContext(Dispatchers.Default) {
            withTimeout(10_000) {
                running.await()
                teardown.join()
            }
        }
        teardownScope.cancel()

        assertEquals(Result.Ok(null), tokenStorage.load())
        assertNull(db.sync_stateQueries.get(SYNC_STATE_KS_DEVICE_ID).executeAsOneOrNull())
        assertEquals(0L, db.sync_bookkeepingQueries.captureState().executeAsOne().enabled)
        assertNull(settings.getLocalSettings().cloudStorageType)
        assertNull(session.connectedType())
    }

    /** A sync still running must not meet the missing credentials: it would tell the user to sign in again. */
    @Test
    fun tearDownStopsTheSyncBeforeItRemovesTheCredentials() = runTest {
        val tokenStorage = FakeTokenStorage(OAuthTokens("AT", "RT"))
        LocalSettingsStore(dirOverride = dir).save(LocalSettings(cloudStorageType = "dropbox"))
        val settings = settingsRepository()
        val entered = CompletableDeferred<Unit>()
        val cleared = CompletableDeferred<Unit>()
        val cloud = object : CloudStorage by FakeCloudStorage() {
            override suspend fun metadata(path: String): Result<CloudFileMeta?> {
                entered.complete(Unit)
                cleared.await()
                return Result.Err(CloudAuthException("no credentials"))
            }
        }
        val notifications = NotificationCenter()
        val sync = syncRepository(cloud, notifications)
        val running = syncScope.async { sync.sync() } // Unconfined: runs up to the gate, and on as soon as it opens.
        assertTrue(entered.isCompleted)
        // A sync still running meets the missing credentials, and ends, before this returns.
        val storage = object : TokenStorage by tokenStorage {
            override fun clear(): TokenClearOutcome = tokenStorage.clear().also { cleared.complete(Unit) }
        }
        val client = HttpClient(MockEngine { respond("{}", HttpStatusCode.OK) }) { expectSuccess = false }
        val session = singleProviderCloudSession(
            client = client, tokenStorage = storage, authManager = DropboxAuthManager(client, clock = Clock { 0L }),
            selectedType = { CloudStorageType.fromId(settings.getLocalSettings().cloudStorageType) },
        )

        CloudConnectionService(session, settings, sync).tearDown(CloudStorageType.DROPBOX)

        assertIs<Result.Ok<Unit>>(running.await())
        assertEquals(emptyList<Any>(), notifications.items.value)
        assertEquals(Result.Ok(null), tokenStorage.load())
    }

    /** A sync that starts while a new authorization is being stored waits for it, rather than starting with the old one. */
    @Test
    fun aSyncStartedWhileTheNewCredentialsAreStoredWaitsForThem() = runTest {
        val stored = FakeTokenStorage(OAuthTokens("OLD", "RT"))
        LocalSettingsStore(dirOverride = dir).save(LocalSettings(cloudStorageType = "dropbox"))
        val settings = settingsRepository()
        val seen = mutableListOf<String?>()
        val cloud = object : CloudStorage by FakeCloudStorage() {
            override suspend fun metadata(path: String): Result<CloudFileMeta?> {
                seen += (stored.load().valueOrNull as? OAuthTokens)?.accessToken
                return Result.Err(CloudAuthException("enough"))
            }
        }
        val sync = syncRepository(cloud)
        var during: Deferred<Result<Unit>>? = null
        val storage = object : TokenStorage by stored {
            override fun save(credentials: CloudCredentials): TokenSaveOutcome {
                during = syncScope.async { sync.sync() } // runs as far as it can before this returns
                return stored.save(credentials)
            }
        }
        val client = HttpClient(MockEngine { respond("{}", HttpStatusCode.OK) }) { expectSuccess = false }
        val session = singleProviderCloudSession(
            client = client, tokenStorage = storage, authManager = DropboxAuthManager(client, clock = Clock { 0L }),
            selectedType = { CloudStorageType.fromId(settings.getLocalSettings().cloudStorageType) },
        )

        CloudConnectionService(session, settings, sync).completeConnect(CloudStorageType.DROPBOX, OAuthTokens("NEW", "RT"))
        assertNotNull(during).await()
        sync.sync()

        assertEquals(setOf<String?>("NEW"), seen.toSet())
    }
}
