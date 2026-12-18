package works.merc.keryx.app.sdk

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.koin.core.error.InstanceCreationException
import org.koin.dsl.module
import platform.Foundation.NSError
import platform.posix.pthread_self
import platform.posix.usleep
import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.core.CloudStorageType
import works.merc.keryx.app.core.DB_FILE_NAME
import works.merc.keryx.app.core.LOCAL_SETTINGS_FILE_NAME
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.data.local.DatabaseDriverFactory
import works.merc.keryx.app.data.local.DatabaseTooNewException
import works.merc.keryx.app.data.local.FtsManager
import works.merc.keryx.app.data.local.LocalSettings
import works.merc.keryx.app.data.local.LocalSettingsStore
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.domain.IdRemap
import works.merc.keryx.app.domain.IdRemaps
import works.merc.keryx.app.domain.OAuthCallbackParams
import works.merc.keryx.app.platform.AppDirs
import works.merc.keryx.app.platform.FileIO
import works.merc.keryx.app.platform.FileSystemExtras
import works.merc.keryx.app.platform.RawSqliteConnection
import works.merc.keryx.app.presentation.home.ArticleListMode
import works.merc.keryx.app.tempFilePath
import works.merc.keryx.app.presentation.settings.OpmlRequest
import works.merc.keryx.app.presentation.settings.OpmlResult
import works.merc.keryx.app.presentation.startup.StartupFailureKind
import kotlin.concurrent.AtomicInt
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val FEED_URL = "https://example.com/feed.xml"

/** A driver that reports being closed through [onClose], and passes everything through. */
private class CloseReportingDriver(private val delegate: SqlDriver, private val onClose: () -> Unit) : SqlDriver by delegate {
    override fun close() {
        onClose()
        delegate.close()
    }
}

/**
 * A driver that fails every attempt to create the search index's virtual table with [failure],
 * counting them in [createAttempts], and passes everything else through.
 */
private class FtsCreateFailingDriver(private val delegate: SqlDriver) : SqlDriver by delegate {
    var createAttempts = 0
        private set
    var failure: Throwable = IllegalStateException("simulated table creation failure")

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> {
        if (sql.contains("CREATE VIRTUAL TABLE")) {
            createAttempts++
            throw failure
        }
        return delegate.execute(identifier, sql, parameters, binders)
    }
}

/** Reports every statement to [onSql] before passing it through. */
private class ObservedDriver(private val delegate: SqlDriver, private val onSql: (String) -> Unit) : SqlDriver by delegate {
    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> {
        onSql(sql)
        return delegate.execute(identifier, sql, parameters, binders)
    }

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> {
        onSql(sql)
        return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class KeryxSdkTest {

    private val dir = tempFilePath("keryx-sdk-", "")

    // HomeViewModel's viewModelScope runs on Dispatchers.Main, which has no run loop in a test.
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        AppDirs.rootOverride = null
        FileSystemExtras.deleteRecursively(dir)
    }

    /** A started SDK with Home prepared, as the app has it once its startup screen is gone. */
    private suspend fun start() = KeryxSdk.start(
        newArticlesText = { count -> "$count new" },
        postOsNotification = { _, _ -> },
        dataDirectory = dir,
    ).also { it.prepareHome() }

    private var serverItems = 1

    /** Runs inside the SDK's OS-notification sink, on whichever thread the cycle posted from. */
    private var onNotify: () -> Unit = {}

    /** When set, the feed server signals [feedRequests] once per request and then holds every response until it completes. */
    private var feedGate: CompletableDeferred<Unit>? = null
    private val feedRequests = Channel<Unit>(Channel.UNLIMITED)

    private fun rss(articleCount: Int) = buildString {
        append("""<?xml version="1.0"?><rss version="2.0"><channel><title>Feed</title><link>https://example.com</link>""")
        repeat(articleCount) { append("<item><title>Post $it</title><link>https://example.com/$it</link><guid>g$it</guid></item>") }
        append("</channel></rss>")
    }

    /** An SDK whose HTTP client serves [serverItems] articles at [url] instead of using the network. */
    private suspend fun startWithFeedServer(url: String): KeryxSdk {
        val client = HttpClient(
            MockEngine { request ->
                check(request.url.toString() == url) { "unexpected request ${request.url}" }
                feedGate?.let {
                    feedRequests.trySend(Unit)
                    it.await()
                }
                respond(rss(serverItems), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/rss+xml"))
            },
        ) {
            followRedirects = false
            expectSuccess = false
        }
        return KeryxSdk.startWithModules(
            newArticlesText = { count -> "$count new" },
            postOsNotification = { _, _ -> onNotify() },
            dataDirectory = dir,
            extraModules = listOf(module { single<HttpClient> { client } }),
        ).also { it.prepareHome() }
    }

    @Test
    fun startKeepsEverythingUnderTheGivenDataDirectory() = runTest {
        val sdk = start()

        assertEquals(dir, AppDirs.appDataDir())
        val dbPath = FileIO.join(dir, DB_FILE_NAME)
        assertEquals(KeryxDatabase.Schema.version, RawSqliteConnection.userVersionOf(dbPath))
        try {
            sdk.prepareSearchIndex()
            assertTrue(sdk.homeViewModel.feeds.value.isEmpty())
            assertTrue(sdk.newAddFeedController().state.value.url.isEmpty())
        } finally {
            sdk.close()
        }
    }

    private fun tableNames(): List<String> = RawSqliteConnection.open(FileIO.join(dir, DB_FILE_NAME)).use {
        it.queryColumn("SELECT name FROM sqlite_master WHERE type = 'table'", "name")
    }

    /** The driver behind [startWithFailingFtsTable]'s search index, set once that SDK has started. */
    private lateinit var failingFtsDriver: FtsCreateFailingDriver

    /** An SDK whose search index table cannot be created, as if the statement failed at run time. */
    private suspend fun startWithFailingFtsTable() = KeryxSdk.startWithModules(
        newArticlesText = { count -> "$count new" },
        postOsNotification = { _, _ -> },
        dataDirectory = dir,
        extraModules = listOf(
            module {
                single { FtsManager(FtsCreateFailingDriver(get<SqlDriver>()).also { failingFtsDriver = it }) }
            },
        ),
    )

    /**
     * The table exists as soon as the SDK has started, not only once the UI calls
     * prepareSearchIndex(): a launch whose scene never becomes active (a permission alert in front)
     * must still be able to index a subscription's articles.
     */
    @Test
    fun startCreatesTheSearchIndexTableWithoutPrepareSearchIndex() = runTest {
        val sdk = start()
        try {
            assertTrue("articles_fts" in tableNames())
        } finally {
            sdk.close()
        }
    }

    @Test
    fun startSucceedsWhenTheSearchIndexTableCannotBeCreated() = runTest {
        val sdk = startWithFailingFtsTable()
        try {
            assertFalse("articles_fts" in tableNames())
        } finally {
            sdk.close()
        }
    }

    @Test
    fun prepareSearchIndexDoesNotThrowWhenTheIndexCannotBeBuilt() = runTest {
        val sdk = startWithFailingFtsTable()
        try {
            val attemptsAtStart = failingFtsDriver.createAttempts
            sdk.prepareSearchIndex()
            assertTrue(failingFtsDriver.createAttempts > attemptsAtStart)
            assertFalse("articles_fts" in tableNames())
        } finally {
            sdk.close()
        }
    }

    @Test
    fun prepareSearchIndexPropagatesCancellation() = runTest {
        val sdk = startWithFailingFtsTable()
        try {
            // Only now: start() rethrows a cancellation too, so failing with one earlier would fail the start.
            failingFtsDriver.failure = CancellationException("simulated cancellation")
            assertFailsWith<CancellationException> { sdk.prepareSearchIndex() }
        } finally {
            sdk.close()
        }
    }

    @Test
    fun theSdkCanBeStartedAgainAfterClose() = runTest {
        start().close()
        val again = start()
        try {
            assertTrue(again.homeViewModel.feeds.value.isEmpty())
        } finally {
            again.close()
        }
    }

    /**
     * An SDK whose id re-keys' initial load signals [reading] and then holds the thread, as a query
     * does, until [release] completes; [loadJob] is the load's own job. [driverClosed] completes when
     * the database closes.
     */
    private suspend fun startWithHeldIdRekeyLoad(
        reading: CompletableDeferred<Unit>,
        release: CompletableDeferred<Unit>,
        loadJob: CompletableDeferred<Job> = CompletableDeferred(),
        driverClosed: CompletableDeferred<Unit> = CompletableDeferred(),
        loaded: IdRemap = IdRemap.EMPTY,
        appScope: CoroutineScope? = null,
    ): KeryxSdk {
        val loadDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                loadJob.complete(context.job)
                Dispatchers.Default.dispatch(context, block)
            }
        }
        return KeryxSdk.startWithModules(
            newArticlesText = { count -> "$count new" },
            postOsNotification = { _, _ -> },
            dataDirectory = dir,
            extraModules = listOf(
                module {
                    single<SqlDriver> {
                        CloseReportingDriver(DatabaseDriverFactory().create()) { driverClosed.complete(Unit) }
                    }
                    single {
                        IdRemaps({
                            reading.complete(Unit)
                            // Blocks the thread as a query does: cancellation cannot interrupt it.
                            while (!release.isCompleted) usleep(1_000u)
                            loaded
                        }, loadDispatcher)
                    }
                    if (appScope != null) single<CoroutineScope> { appScope }
                },
            ),
        )
    }

    /**
     * Runs nothing it is given until [runQueued] runs it on the caller's thread, or [pump] hands it on:
     * a test can see a coroutine run as far as it goes without anything else.
     */
    private class HoldingDispatcher : CoroutineDispatcher() {
        private val queue = Channel<Runnable>(Channel.UNLIMITED)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.trySend(block)
        }

        /** Runs every task queued so far, and those they queue, on this thread. */
        fun runQueued() {
            while (true) (queue.tryReceive().getOrNull() ?: return).run()
        }

        /** Runs every task as it arrives, until cancelled. */
        suspend fun pump() {
            for (task in queue) task.run()
        }
    }

    /**
     * The start does not wait for the id re-keys' initial load, so neither does a background refresh, which
     * shows no Home. The load is held in the middle of its read until both have returned.
     */
    @Test
    fun startAndBackgroundRefreshDoNotWaitForTheIdRekeys() = runBlocking<Unit> {
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        try {
            val sdk = startWithHeldIdRekeyLoad(reading, release)
            try {
                reading.await()
                assertEquals(0L, sdk.runBackgroundRefresh())
                assertFailsWith<IllegalStateException> { sdk.homeViewModel }
            } finally {
                // Before closing: the close waits for the held load.
                release.complete(Unit)
                sdk.close()
            }
        } finally {
            release.complete(Unit)
        }
    }

    /**
     * What Home restores waits for the id re-keys' initial load. The SDK's scope runs nothing on its own
     * here, so the preparation is run as far as it goes while the load is held, before the load is
     * released; the load's map re-keys the saved tag filter, which a preparation that did not wait would
     * have read as the stale id, unvalidated.
     */
    @Test
    fun prepareHomeWaitsForTheIdRekeys() = runBlocking<Unit> {
        start().close()
        RawSqliteConnection.open(FileIO.join(dir, DB_FILE_NAME)).use {
            it.exec("INSERT INTO tags (id, name, sort_order, deleted_at, updated_at, created_at) VALUES ('t-new', 'News', 0, NULL, 0, 0)")
        }
        LocalSettingsStore(dir).save(LocalSettings(lastFilter = "tag:t-old"))
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val app = HoldingDispatcher()
        var pumping: Job? = null
        try {
            val sdk = startWithHeldIdRekeyLoad(
                reading, release,
                loaded = IdRemap(tagIds = mapOf("t-old" to "t-new"), folderIds = emptyMap()),
                appScope = CoroutineScope(SupervisorJob() + app),
            )
            try {
                reading.await()
                val preparing = async(start = CoroutineStart.UNDISPATCHED) { sdk.prepareHome() }
                app.runQueued()

                release.complete(Unit)
                pumping = launch(Dispatchers.Default) { app.pump() }
                preparing.await()

                val prepared = assertNotNull(sdk.homeLaunch)
                assertEquals(ArticleFilter.Tag("t-new"), prepared.filter)
                assertTrue(prepared.filterValidated)
            } finally {
                release.complete(Unit)
                if (pumping == null) pumping = launch(Dispatchers.Default) { app.pump() }
                sdk.close()
            }
        } finally {
            release.complete(Unit)
            pumping?.cancel()
        }
    }

    /** A close while Home is being prepared stops the preparation and waits for it before closing the database. */
    @Test
    fun aCloseStopsAPreparationOfHomeThatIsStillWaiting() = runBlocking<Unit> {
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val driverClosed = CompletableDeferred<Unit>()
        try {
            val sdk = startWithHeldIdRekeyLoad(reading, release, driverClosed = driverClosed)
            reading.await()
            // Undispatched: the preparation has begun (and is waiting for the load) before the close starts.
            val preparing = async(start = CoroutineStart.UNDISPATCHED) { runCatching { sdk.prepareHome() } }
            val closing = launch(Dispatchers.Default) { sdk.close() }
            // The load is still held: only the close's cancellation can end the preparation now.
            val outcome = preparing.await()
            assertIs<CancellationException>(outcome.exceptionOrNull())
            assertFalse(driverClosed.isCompleted, "the driver closed while the load was still reading")
            release.complete(Unit)

            closing.join()
            assertTrue(driverClosed.isCompleted)
        } finally {
            release.complete(Unit)
        }
    }

    /**
     * The id re-keys' initial load runs on a scope of its own, and the start does not wait for it, so a
     * close right after the start can meet it mid-read. Held in the middle of its read here, so the close
     * is certain to meet it: the driver may only close once that read has finished.
     *
     * No time limit decides when the read is released. Once the load is seen cancelled, the close is
     * either waiting for it or, if it did not wait, already past closing the driver.
     */
    @Test
    fun aCloseWaitsForTheIdRekeysInitialLoadBeforeClosingTheDatabase() = runBlocking {
        val loadJob = CompletableDeferred<Job>()
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val driverClosed = CompletableDeferred<Unit>()
        try {
            val sdk = startWithHeldIdRekeyLoad(reading, release, loadJob, driverClosed)
            reading.await()
            val load = loadJob.await()
            val closing = launch(Dispatchers.Default) { sdk.close() }
            while (!load.isCancelled && !driverClosed.isCompleted) yield()

            assertFalse(driverClosed.isCompleted, "the driver closed while the load was still reading")
            release.complete(Unit)
            closing.join()
            assertTrue(driverClosed.isCompleted)
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun aDatabaseFromANewerBuildIsReportedByStart() = runTest {
        FileIO.writeBytes(FileIO.join(dir, "placeholder"), ByteArray(0))
        RawSqliteConnection.open(FileIO.join(dir, DB_FILE_NAME), create = true).use { it.exec("PRAGMA user_version = 99") }

        assertFailsWith<DatabaseTooNewException> { start() }
    }

    @Test
    fun aFailedStartReleasesTheDirectoryOverrideAndAllowsAnotherStart() = runTest {
        val dbPath = FileIO.join(dir, DB_FILE_NAME)
        FileIO.writeBytes(FileIO.join(dir, "placeholder"), ByteArray(0))
        RawSqliteConnection.open(dbPath, create = true).use { it.exec("PRAGMA user_version = 99") }
        assertFailsWith<DatabaseTooNewException> { start() }
        assertNull(AppDirs.rootOverride)

        FileIO.delete(dbPath)
        val again = start()
        try {
            assertEquals(dir, AppDirs.appDataDir())
            assertEquals(KeryxDatabase.Schema.version, RawSqliteConnection.userVersionOf(dbPath))
            again.prepareSearchIndexIfAbsent()
        } finally {
            again.close()
        }
        assertNull(AppDirs.rootOverride)
    }

    /** The production driver wrapped by [onSql], which sees every statement on the thread that runs it. */
    private suspend fun startObservingSql(onSql: (String) -> Unit): KeryxSdk = KeryxSdk.startWithModules(
        newArticlesText = { count -> "$count new" },
        postOsNotification = { _, _ -> },
        dataDirectory = dir,
        extraModules = listOf(
            module {
                single<SqlDriver> {
                    onSql("open")
                    ObservedDriver(DatabaseDriverFactory().create(), onSql)
                }
            },
        ),
    )

    @Test
    fun startAndPrepareHomeOpenAndReadTheDatabaseOffTheCallingThread() = runBlocking {
        val caller = pthread_self()
        val onCaller = AtomicInt(0)
        val elsewhere = AtomicInt(0)
        val sdk = startObservingSql { (if (pthread_self() == caller) onCaller else elsewhere).incrementAndGet() }
        try {
            sdk.prepareHome()
            assertEquals(0, onCaller.value)
            assertTrue(elsewhere.value > 0)
        } finally {
            sdk.close()
        }
    }

    @Test
    fun aStartFailingAfterTheDatabaseOpenedLeavesSetupUndoneAndAllowsAnotherStart() = runTest {
        // Wrapped by Koin, whose definition was running.
        assertFailsWith<InstanceCreationException> {
            startObservingSql { sql -> check("global_settings" !in sql) { "simulated read failure" } }
        }
        assertNull(AppDirs.rootOverride)
        // The settings file's existence is what marks Setup as complete.
        assertFalse(FileIO.exists(FileIO.join(dir, LOCAL_SETTINGS_FILE_NAME)))

        val again = start()
        try {
            assertFalse(again.settingsRepository.isSetupComplete())
        } finally {
            again.close()
        }
    }

    @Test
    fun aStartCancelledWhileTheDatabaseOpensReleasesEverything() = runBlocking {
        val opening = CompletableDeferred<Unit>()
        val mayOpen = CompletableDeferred<Unit>()
        val starting = async(start = CoroutineStart.UNDISPATCHED) {
            startObservingSql { sql ->
                if (sql == "open") {
                    opening.complete(Unit)
                    runBlocking { mayOpen.await() }
                }
            }
        }
        opening.await()
        starting.cancel()
        mayOpen.complete(Unit)
        starting.join()
        assertTrue(starting.isCancelled)
        assertNull(AppDirs.rootOverride)

        start().close()
    }

    @Test
    fun theSavedFilterIsRestoredByTheTimeHomeIsBuilt() = runTest {
        LocalSettingsStore(dir).save(LocalSettings(lastFilter = "starred"))
        val sdk = start()
        try {
            assertEquals(ArticleFilter.Starred, sdk.homeViewModel.filter.value)
        } finally {
            sdk.close()
        }
    }

    private fun nsError(cause: Throwable?) =
        NSError("KotlinException", 0, cause?.let { mapOf<Any?, Any?>("KotlinException" to it) })

    @Test
    fun aFailureReachingSwiftIsReducedToWhatTheUserCanDo() {
        assertEquals(StartupFailureKind.DATABASE_TOO_NEW, KeryxSdk.startupFailureKind(nsError(DatabaseTooNewException(99, 3))))
        assertEquals(StartupFailureKind.OTHER, KeryxSdk.startupFailureKind(nsError(IllegalStateException("x"))))
        assertEquals(StartupFailureKind.OTHER, KeryxSdk.startupFailureKind(nsError(null)))
    }

    @Test
    fun theSavedSettingsAreReadWithoutStarting() {
        assertEquals(LocalSettings(), KeryxSdk.savedLocalSettings(dir))
        assertFalse(FileIO.exists(FileIO.join(dir, LOCAL_SETTINGS_FILE_NAME)))

        LocalSettingsStore(dir).save(LocalSettings(themeMode = "dark", startMinimized = true))
        val saved = KeryxSdk.savedLocalSettings(dir)
        assertEquals("dark", saved.themeMode)
        assertTrue(saved.startMinimized)
        assertFalse(FileIO.exists(FileIO.join(dir, DB_FILE_NAME)))
    }

    /**
     * The pre-start read runs outside [KeryxSdk.start]'s error handling, through a call Swift cannot
     * catch, so a file it cannot read gives the defaults rather than ending the app.
     */
    @Test
    fun anUnreadableSettingsFileGivesTheDefaultsBeforeStarting() {
        val settingsPath = FileIO.join(dir, LOCAL_SETTINGS_FILE_NAME)
        SystemFileSystem.createDirectories(Path(settingsPath))

        assertEquals(LocalSettings(), KeryxSdk.savedLocalSettings(dir))
        assertTrue(SystemFileSystem.metadataOrNull(Path(settingsPath))?.isDirectory == true)
    }

    /**
     * A start whose settings file cannot be read fails building SettingsRepository. Its release must not
     * build that again (the same failure would skip the rest of the cleanup) and must close the database.
     */
    @Test
    fun aStartFailingOnAnUnreadableSettingsFileStillClosesTheDatabase() = runBlocking {
        SystemFileSystem.createDirectories(Path(FileIO.join(dir, LOCAL_SETTINGS_FILE_NAME)))
        val closes = AtomicInt(0)

        val failure = assertFails {
            KeryxSdk.startWithModules(
                newArticlesText = { count -> "$count new" },
                postOsNotification = { _, _ -> },
                dataDirectory = dir,
                extraModules = listOf(
                    module {
                        single<SqlDriver> { CloseReportingDriver(DatabaseDriverFactory().create()) { closes.incrementAndGet() } }
                    },
                ),
            )
        }

        assertTrue(
            generateSequence(failure) { it.cause }.any { it is IOException },
            "the start reports the settings read's own failure: $failure",
        )
        assertEquals(1, closes.value)
    }

    @Test
    fun anOAuthRedirectWithNobodyWaitingIsReportedUndeliveredAndDropped() = runTest {
        val sdk = start()
        try {
            assertFalse(sdk.handleOAuthRedirect("keryx://oauth2/callback?code=early&state=s"))

            val received = mutableListOf<OAuthCallbackParams>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                sdk.oauthCallbacks.collect { received += it }
            }
            assertTrue(received.isEmpty())
        } finally {
            sdk.close()
        }
    }

    @Test
    fun aMalformedOAuthRedirectIsReportedUndeliveredInsteadOfThrowing() = runTest {
        val sdk = start()
        try {
            val received = mutableListOf<OAuthCallbackParams>()
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                sdk.oauthCallbacks.collect { received += it }
            }

            assertFalse(sdk.handleOAuthRedirect("keryx://oauth2/callback?code=abc%zz&state=xyz"))
            assertTrue(received.isEmpty())
            collector.cancel()
        } finally {
            sdk.close()
        }
    }

    @Test
    fun anOAuthRedirectReachesAWaitingConnectFlow() = runTest {
        val sdk = start()
        try {
            val received = mutableListOf<OAuthCallbackParams>()
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                sdk.oauthCallbacks.collect { received += it }
            }

            assertTrue(sdk.handleOAuthRedirect("keryx://oauth2/callback?code=abc&state=xyz"))
            assertEquals(listOf("abc"), received.map { it.code })
            assertEquals("xyz", received.single().state)
            collector.cancel()
        } finally {
            sdk.close()
        }
    }

    @Test
    fun backgroundRefreshBeforeSetupDoesNothingAndLeavesSetupIncomplete() = runTest {
        val sdk = start()
        try {
            assertEquals(0L, sdk.runBackgroundRefresh())
            assertFalse(sdk.settingsRepository.isSetupComplete())
        } finally {
            sdk.close()
        }
    }

    /** Quitting macOS flushes the settings; during Setup that must not make the next launch skip it. */
    @Test
    fun quittingDuringSetupShowsSetupAgain() = runTest {
        val sdk = start()
        sdk.preferences.setThemeMode("dark")
        sdk.settingsRepository.flush()
        sdk.close()

        val again = start()
        try {
            assertFalse(again.settingsRepository.isSetupComplete())
        } finally {
            again.close()
        }
    }

    @Test
    fun backgroundRefreshAfterSetupRunsACycleAndReturnsTheUnreadCount() = runBlocking {
        val sdk = startWithFeedServer(FEED_URL)
        try {
            sdk.settingsRepository.completeSetup()
            assertTrue(sdk.settingsRepository.isSetupComplete())
            // The app creates the search index at launch; subscribing indexes into it.
            sdk.prepareSearchIndex()
            assertTrue(sdk.feedRepository.subscribeFeed(FEED_URL) is Result.Ok)
            assertEquals(1L, sdk.runBackgroundRefresh())
            // A skipped cycle would leave the count at the subscribe-time value; a second item
            // served on the next fetch is only counted if the cycle actually fetched.
            serverItems = 2
            assertEquals(2L, sdk.runBackgroundRefresh())
        } finally {
            sdk.close()
        }
    }

    @Test
    fun cancellingBackgroundRefreshReturnsOnlyAfterTheWorkHasStopped() = runBlocking {
        val sdk = startWithFeedServer(FEED_URL)
        try {
            sdk.settingsRepository.completeSetup()
            sdk.prepareSearchIndex()
            assertTrue(sdk.feedRepository.subscribeFeed(FEED_URL) is Result.Ok)

            // The refresh finds a new article, so the cycle posts the OS notification — a plain,
            // non-cancellable call inside the work: the one place it can be caught mid-flight.
            val notifying = CompletableDeferred<Unit>()
            var notified = false
            onNotify = {
                notifying.complete(Unit)
                usleep(300_000u)
                notified = true
            }
            serverItems = 2
            val caller = launch(Dispatchers.Default) { sdk.runBackgroundRefresh() }
            notifying.await()
            caller.cancelAndJoin()

            // Joined: the work has run past the blocking call, not merely been asked to stop.
            assertTrue(notified)
            assertFalse(sdk.homeViewModel.activity.value.refreshCycleRunning)
        } finally {
            onNotify = {}
            sdk.close()
        }
    }

    @Test
    fun theRefreshLoopStopsOnRequestAndRestartsWithTheNextStartMaintenance() = runBlocking {
        val sdk = start()
        try {
            assertFalse(sdk.isRefreshLoopActive)
            sdk.startMaintenance()
            assertTrue(sdk.isRefreshLoopActive)
            sdk.startMaintenance() // idempotent while running
            assertTrue(sdk.isRefreshLoopActive)

            sdk.stopRefreshLoop()
            assertFalse(sdk.isRefreshLoopActive)
            sdk.stopRefreshLoop() // nothing to stop is fine
            assertFalse(sdk.isRefreshLoopActive)

            sdk.startMaintenance()
            assertTrue(sdk.isRefreshLoopActive)
        } finally {
            sdk.close()
        }
    }

    @Test
    fun anInterruptedStartupSequenceRerunsOnTheNextStartMaintenance() = runBlocking {
        val sdk = startWithFeedServer(FEED_URL)
        try {
            sdk.settingsRepository.completeSetup()
            sdk.prepareSearchIndex()
            assertTrue(sdk.feedRepository.subscribeFeed(FEED_URL) is Result.Ok)

            // The startup sequence's refresh stage is held at the server, so it is still running.
            val gate = CompletableDeferred<Unit>()
            feedGate = gate
            sdk.startMaintenance()
            withTimeout(30_000) { feedRequests.receive() }
            // Exactly one request so far, so the next receive can only be the replacement run's.
            assertTrue(feedRequests.tryReceive().isFailure)
            assertTrue(sdk.isStartupMaintenanceActive)

            sdk.stopRefreshLoop()
            assertFalse(sdk.isStartupMaintenanceActive)

            sdk.startMaintenance()
            // The replacement run's own request: it got past joining the interrupted run and into
            // runStartupMaintenance, not merely launched.
            withTimeout(30_000) { feedRequests.receive() }
            assertTrue(sdk.isStartupMaintenanceActive)
            gate.complete(Unit)
            Unit
        } finally {
            feedGate?.complete(Unit)
            sdk.close()
        }
    }

    @Test
    fun aCompletedStartupSequenceIsNotRerunAfterTheLoopRestarts() = runBlocking {
        val sdk = startWithFeedServer(FEED_URL)
        try {
            sdk.settingsRepository.completeSetup()
            sdk.prepareSearchIndex()
            assertTrue(sdk.feedRepository.subscribeFeed(FEED_URL) is Result.Ok)

            sdk.startMaintenance()
            withTimeout(30_000) { while (sdk.isStartupMaintenanceActive) delay(10) }

            sdk.stopRefreshLoop()
            sdk.startMaintenance()
            assertFalse(sdk.isStartupMaintenanceActive)
            assertTrue(sdk.isRefreshLoopActive)
        } finally {
            sdk.close()
        }
    }

    @Test
    fun theSharedControllersAreReachableAndStartInTheirLocalOnlyState() = runTest {
        val sdk = start()
        try {
            assertNull(sdk.cloudSyncController.connectedType.value)
            assertEquals(sdk.availableCloudTypes, sdk.setupController.availableCloudTypes)
            assertTrue(sdk.preferences.localSettings.value.notificationEnabled)
            assertNull(sdk.notificationAlerts.alertToSurface.value)
        } finally {
            sdk.close()
        }
    }

    @Test
    fun opmlExportsAndImportsTheSameEmptyDocumentThroughTheSdk() = runTest {
        val sdk = start()
        try {
            val exported = sdk.opml.exportOpml()
            val outcome = sdk.opml.importOpml(exported)
            assertEquals(0, outcome.added)
            assertEquals(0, outcome.failed)
        } finally {
            sdk.close()
        }
    }

    @Test
    fun menuStateGatesEverythingOnHome() = runTest {
        val sdk = start()
        try {
            val onHome = sdk.menuState(
                onHome = true,
                hasSelectedArticle = false,
                selectedArticleHasUrl = false,
                selectedArticleCanOpenInBrowser = false,
                canSyncNow = false,
                searchActive = false,
                canHideRead = false,
                listMode = ArticleListMode.All,
                starredModeAvailable = true,
                opmlBusy = false,
                hasSelectedFeed = false,
                feedListKeysActive = false,
                hasRenamableSelection = false,
                selectedFeedHasSiteUrl = false,
                selectedFeedSiteCanOpenInBrowser = false,
            )
            assertTrue(onHome.addItemsEnabled)

            val awayFromHome = sdk.menuState(
                onHome = false,
                hasSelectedArticle = false,
                selectedArticleHasUrl = false,
                selectedArticleCanOpenInBrowser = false,
                canSyncNow = false,
                searchActive = false,
                canHideRead = false,
                listMode = ArticleListMode.All,
                starredModeAvailable = true,
                opmlBusy = false,
                hasSelectedFeed = false,
                feedListKeysActive = false,
                hasRenamableSelection = false,
                selectedFeedHasSiteUrl = false,
                selectedFeedSiteCanOpenInBrowser = false,
            )
            assertFalse(awayFromHome.addItemsEnabled)

            // "Sync now" follows the shared ManualSync predicate it is handed, on Home only.
            fun syncEnabled(onHome: Boolean, canSyncNow: Boolean) = sdk.menuState(
                onHome = onHome,
                hasSelectedArticle = false,
                selectedArticleHasUrl = false,
                selectedArticleCanOpenInBrowser = false,
                canSyncNow = canSyncNow,
                searchActive = false,
                canHideRead = false,
                listMode = ArticleListMode.All,
                starredModeAvailable = true,
                opmlBusy = false,
                hasSelectedFeed = false,
                feedListKeysActive = false,
                hasRenamableSelection = false,
                selectedFeedHasSiteUrl = false,
                selectedFeedSiteCanOpenInBrowser = false,
            ).syncEnabled
            assertTrue(syncEnabled(onHome = true, canSyncNow = true))
            assertFalse(syncEnabled(onHome = true, canSyncNow = false))
            assertFalse(syncEnabled(onHome = false, canSyncNow = true))

            // Rename/Delete stay clickable with a selection; only their bare accelerator follows
            // whether the sidebar's own item keys are live (HomeCommands' `.keyboardShortcut`).
            fun renameState(feedListKeysActive: Boolean) = sdk.menuState(
                onHome = true,
                hasSelectedArticle = false,
                selectedArticleHasUrl = false,
                selectedArticleCanOpenInBrowser = false,
                canSyncNow = false,
                searchActive = false,
                canHideRead = false,
                listMode = ArticleListMode.All,
                starredModeAvailable = true,
                opmlBusy = false,
                hasSelectedFeed = true,
                feedListKeysActive = feedListKeysActive,
                hasRenamableSelection = true,
                selectedFeedHasSiteUrl = false,
                selectedFeedSiteCanOpenInBrowser = false,
            )
            assertTrue(renameState(feedListKeysActive = false).renameOrDeleteEnabled)
            assertFalse(renameState(feedListKeysActive = false).renameOrDeleteShortcutActive)
            assertTrue(renameState(feedListKeysActive = true).renameOrDeleteShortcutActive)

            // Import/Export follow the shared OPML busy flag the SwiftUI menu passes in.
            fun opmlEnabled(opmlBusy: Boolean) = sdk.menuState(
                onHome = true,
                hasSelectedArticle = false,
                selectedArticleHasUrl = false,
                selectedArticleCanOpenInBrowser = false,
                canSyncNow = false,
                searchActive = false,
                canHideRead = false,
                listMode = ArticleListMode.All,
                starredModeAvailable = true,
                opmlBusy = opmlBusy,
                hasSelectedFeed = false,
                feedListKeysActive = false,
                hasRenamableSelection = false,
                selectedFeedHasSiteUrl = false,
                selectedFeedSiteCanOpenInBrowser = false,
            ).opmlEnabled
            assertTrue(opmlEnabled(opmlBusy = false))
            assertFalse(opmlEnabled(opmlBusy = true))
        } finally {
            sdk.close()
        }
    }

    @Test
    fun importOpenedOpmlRequestsTheImportFromTheDataTabWithoutNotifying() = runTest {
        val sdk = start()
        try {
            sdk.importOpenedOpml("<opml><body></body></opml>")

            assertEquals(OpmlRequest.ImportDocument("<opml><body></body></opml>"), sdk.opmlController.pendingRequest.value)
            assertTrue(sdk.notificationCenter.items.value.isEmpty(), "the result is shown on the Data tab instead")

            // An unreadable file is still requested, so the Data tab shows the failure.
            sdk.importOpenedOpml(null)
            assertEquals(OpmlRequest.ImportDocument(null), sdk.opmlController.pendingRequest.value)

            // A newer file being read drops the one still waiting.
            sdk.withdrawOpenedOpml()
            assertNull(sdk.opmlController.pendingRequest.value)
        } finally {
            sdk.close()
        }
    }

    @Test
    fun theRealOpmlControllerHoldsAnImportedDocumentUntilItFinishesAndRefusesASecondRun() = runTest {
        val sdk = start()
        try {
            val controller = sdk.opmlController
            // No feeds, so the import needs no network.
            val document = "<opml><body></body></opml>"

            // UNDISPATCHED: runs up to the import's first suspension (awaiting the import on the app
            // scope), so the controller is held when this returns and the run cannot finish before
            // the test body suspends.
            val first = async(start = CoroutineStart.UNDISPATCHED) { controller.importDocument(document) }
            assertTrue(controller.busy.value, "busy from the moment the import begins")
            assertFalse(controller.importDocument(document), "a second run is refused while the first holds it")

            assertTrue(first.await())
            assertFalse(controller.busy.value)
            assertEquals(OpmlResult.Imported(added = 0, failed = 0), controller.result.value)
        } finally {
            sdk.close()
        }
    }

    @Test
    fun theOpmlControllerRunsItsImportsOnTheScopeCloseStops() = runTest {
        val sdk = start()
        // Taken before close(), which closes the Koin graph it comes from.
        val controller = sdk.opmlController

        sdk.close()

        // Had the graph wired the controller to any scope other than the one close() cancels, this
        // import would start (against the closed database) instead of being refused as cancelled.
        // (A null document returns ImportFailed before reaching the scope, so this passes a real one.)
        assertFailsWith<CancellationException> { controller.importResult("<opml><body></body></opml>") }
    }

    @Test
    fun startMaintenanceIsIdempotent() = runTest {
        val sdk = start()
        try {
            // A fresh dataDirectory has no completed setup, so runStartupMaintenance's own gate
            // makes both calls near-instant no-ops; this only asserts calling it twice doesn't
            // start a second overlapping loop (which close() below would then fail to join cleanly).
            sdk.startMaintenance()
            sdk.startMaintenance()
        } finally {
            sdk.close()
        }
    }

    @Test
    fun theSwiftLoginPageClosuresBecomeTheLoginPageLauncher() {
        val events = mutableListOf<String>()
        val launcher = KeryxSdk.loginPageLauncherOf(
            openLoginPage = { url -> events += "open $url" },
            closeLoginPage = { events += "close" },
        )
        launcher.open("https://cloud.example.com/login/v2/flow/abc")
        launcher.close()
        assertEquals(listOf("open https://cloud.example.com/login/v2/flow/abc", "close"), events)
    }

    @Test
    fun startAcceptsTheLoginPageClosures() = runTest {
        val sdk = KeryxSdk.start(
            newArticlesText = { count -> "$count new" },
            postOsNotification = { _, _ -> },
            dataDirectory = dir,
            openAuthorization = { _, _ -> },
            openLoginPage = { },
            closeLoginPage = { },
        )
        sdk.close()
    }

    @Test
    fun aNextcloudServerControllerStartsFromTheGivenAddress() = runTest {
        val sdk = start()
        try {
            val controller = sdk.newNextcloudServerController("https://cloud.example.com")
            assertEquals("https://cloud.example.com", controller.state.value.url)
            assertTrue(CloudStorageType.NEXTCLOUD in sdk.cloudSyncController.availableCloudTypes)
        } finally {
            sdk.close()
        }
    }
}
