package works.merc.keryx.app.presentation.home

import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.db.SqlDriver
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpStatusCode
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import works.merc.keryx.app.InMemoryFaviconMissStore
import works.merc.keryx.app.core.ARTICLE_CONTENT_CACHE_LIMIT
import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.core.READER_HEADER_FIRST_GRACE_MS
import works.merc.keryx.app.core.SearchQueryKind
import works.merc.keryx.app.core.SEARCH_DEBOUNCE_MS
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.DiscoveredFeedLink
import works.merc.keryx.app.core.FeedNotFoundException
import works.merc.keryx.app.core.decodeArticleFilter
import works.merc.keryx.app.core.encode
import works.merc.keryx.app.data.cloud.CloudCredentials
import works.merc.keryx.app.data.cloud.DropboxAuthManager
import works.merc.keryx.app.data.cloud.OAuthTokens
import works.merc.keryx.app.presentation.settings.FakeManualSync
import works.merc.keryx.app.presentation.ManualSync
import works.merc.keryx.app.presentation.ManualSyncEdge
import works.merc.keryx.app.singleProviderCloudSession
import works.merc.keryx.app.data.cloud.TokenClearOutcome
import works.merc.keryx.app.data.cloud.TokenSaveOutcome
import works.merc.keryx.app.data.cloud.TokenStorage
import works.merc.keryx.app.data.local.FtsManager
import works.merc.keryx.app.data.local.FtsSearch
import works.merc.keryx.app.data.local.LocalSettingsStore
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.data.remote.FaviconResolver
import works.merc.keryx.app.data.remote.FeedFetcher
import works.merc.keryx.app.domain.ActivityCenter
import works.merc.keryx.app.domain.ActivitySnapshot
import works.merc.keryx.app.domain.AddFeedPreview
import works.merc.keryx.app.domain.addFeedAlreadySubscribed
import works.merc.keryx.app.domain.addFeedCanSubscribe
import works.merc.keryx.app.domain.ArticleRepository
import works.merc.keryx.app.domain.toListRow
import works.merc.keryx.app.domain.FeedRepository
import works.merc.keryx.app.domain.FolderRepository
import works.merc.keryx.app.domain.LocalWriteFailureReporter
import works.merc.keryx.app.domain.NewArticleNotifier
import works.merc.keryx.app.domain.RefreshCycleRunner
import works.merc.keryx.app.domain.RefreshOutcome
import works.merc.keryx.app.domain.FakeNotificationMessages
import works.merc.keryx.app.domain.NotificationCenter
import works.merc.keryx.app.domain.PendingLocalWrites
import works.merc.keryx.app.domain.SettingsRepository
import works.merc.keryx.app.domain.SyncRepository
import works.merc.keryx.app.domain.SyncScheduler
import works.merc.keryx.app.domain.SyncTrigger
import works.merc.keryx.app.domain.TagRepository
import works.merc.keryx.app.CountingSqlDriver
import works.merc.keryx.app.HoldingDispatcher
import works.merc.keryx.app.awaitCondition
import works.merc.keryx.app.ftsManager
import works.merc.keryx.app.ftsManagerIndexed
import works.merc.keryx.app.inMemoryDb
import works.merc.keryx.app.insertFeed
import works.merc.keryx.app.setFeedFetchState
import works.merc.keryx.app.insertFeedTag
import works.merc.keryx.app.insertFolder
import works.merc.keryx.app.insertTag
import works.merc.keryx.app.rekeyTagForTest
import works.merc.keryx.app.stampArticleDeleted
import works.merc.keryx.app.platform.AppDirs
import works.merc.keryx.app.platform.FileIO
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.fail
import kotlin.test.assertTrue

/** In-memory [TokenStorage] fake (never actually used since appKey is empty in these tests). */
private class HomeViewModelTestTokenStorage : TokenStorage {
    private var stored: CloudCredentials? = null

    override fun save(credentials: CloudCredentials): TokenSaveOutcome {
        stored = credentials
        return TokenSaveOutcome.SECURE
    }

    override fun load(): CloudCredentials? = stored

    override fun clear(): TokenClearOutcome {
        stored = null
        return TokenClearOutcome.CLEARED
    }
}

/** Inserts an article directly (bypassing the repository) for viewmodel tests. */
private fun KeryxDatabase.insertArticle(
    id: String,
    feedId: String,
    title: String = "Title $id",
    content: String? = null,
    isRead: Long = 0L,
    isStarred: Long = 0L,
    publishedAt: Long? = null,
    createdAt: Long = 0L,
) {
    articlesQueries.insert(
        id = id, feed_id = feedId, guid = id, url = "https://article/$id", title = title,
        summary = null, content = content, author = null, published_at = publishedAt,
        thumbnail_url = null, is_read = isRead, read_at = null, is_starred = isStarred, starred_at = null,
        cached_at = 0L, search_text = content ?: "", updated_at = 0L, created_at = createdAt,
    )
}

/**
 * Fails the article-by-id lookup (`articles.getById` / `getByIdResolved`, the body a selection loads) while [failGetById]
 * is set — standing in for a lookup whose connection waited out the whole `busy_timeout`.
 */
private class GetByIdFailingSqlDriver(private val delegate: SqlDriver) : SqlDriver by delegate {
    @kotlin.concurrent.Volatile var failGetById = false

    /** Runs as an article's by-id lookup starts — lets a test act at that exact point. */
    @kotlin.concurrent.Volatile var onGetById: (() -> Unit)? = null

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (app.cash.sqldelight.db.SqlCursor) -> app.cash.sqldelight.db.QueryResult<R>,
        parameters: Int,
        binders: (app.cash.sqldelight.db.SqlPreparedStatement.() -> Unit)?,
    ): app.cash.sqldelight.db.QueryResult<R> {
        // `getById`, or `getByIdResolved` (the selection's and the restore's lookup, which resolves an id a
        // feed merge moved).
        val isGetById = sql.startsWith("SELECT articles.") &&
            (sql.endsWith("FROM articles WHERE id = ?") || sql.contains("FROM articles\nWHERE id = COALESCE((SELECT id FROM articles WHERE id = ?)"))
        if (isGetById) onGetById?.invoke()
        if (failGetById && isGetById) {
            throw IllegalStateException("database is locked")
        }
        return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
    }

    /** Fails every statement it matches, as a locked database would — lets a test fail a write. */
    @kotlin.concurrent.Volatile var failExecute: ((sql: String) -> Boolean)? = null

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (app.cash.sqldelight.db.SqlPreparedStatement.() -> Unit)?,
    ): app.cash.sqldelight.db.QueryResult<Long> {
        if (failExecute?.invoke(sql) == true) throw IllegalStateException("database is locked")
        return delegate.execute(identifier, sql, parameters, binders)
    }
}

/** Counts the FTS `MATCH` queries run through it — one per search that reached the index. */
private class SearchCountingSqlDriver(private val delegate: SqlDriver) : SqlDriver by delegate {
    var matchQueries = 0

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (app.cash.sqldelight.db.SqlCursor) -> app.cash.sqldelight.db.QueryResult<R>,
        parameters: Int,
        binders: (app.cash.sqldelight.db.SqlPreparedStatement.() -> Unit)?,
    ): app.cash.sqldelight.db.QueryResult<R> {
        if (sql.contains("articles_fts MATCH")) matchQueries++
        return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
    }
}

/** How long [HomeViewModelTest.pumpUntil] waits for real-thread work before failing the test. */
private const val PUMP_UNTIL_TIMEOUT_MS = 5_000L

/** The real-time yield between two drains of the virtual scheduler in `pumpUntil`. */
private const val PUMP_UNTIL_YIELD_MS = 5L

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class HomeViewModelTest {

    private lateinit var driver: CountingSqlDriver
    private lateinit var lookups: GetByIdFailingSqlDriver
    private lateinit var db: KeryxDatabase
    private val dir = FileIO.join(AppDirs.tempDir(), "home-vm-test-${Random.nextInt()}")

    // ViewModels created via newViewModel(). Their viewModelScope is not tied to runTest's scope,
    // so it must be cancelled explicitly before driver.close() — otherwise the eager DB-backed
    // collectors (SharingStarted.Eagerly) outlive the test and can throw against the closed driver,
    // surfacing (flakily, on another test) as kotlinx.coroutines.test.UncaughtExceptionsBeforeTest.
    private val createdViewModels = mutableListOf<HomeViewModel>()

    /** The runner the most recent [newViewModel] built, so a test can run an automatic cycle on it. */
    private var lastRunner: RefreshCycleRunner? = null

    /** The scheduler Main (and so every `runTest`'s TestScope) shares; lets newViewModel build a test dispatcher on it. */
    private lateinit var mainScheduler: TestCoroutineScheduler

    @BeforeTest
    fun setUp() {
        mainScheduler = TestCoroutineScheduler()
        Dispatchers.setMain(StandardTestDispatcher(mainScheduler))
        val (d, _) = inMemoryDb()
        // Wrapped so a test can assert which actions re-execute the article-list query.
        lookups = GetByIdFailingSqlDriver(d)
        driver = CountingSqlDriver(lookups)
        db = KeryxDatabase(driver)
    }

    @AfterTest
    fun tearDown() {
        createdViewModels.forEach { it.viewModelScope.cancel() }
        createdViewModels.clear()
        Dispatchers.resetMain()
        driver.close()
        FileIO.delete(FileIO.join(dir, "local_settings.json"))
    }

    /** A [FeedFetcher] whose HTTP calls always fail fast, for tests that trigger refresh/sync but don't need real fetches. */
    private fun failingFetcher(): FeedFetcher {
        val client = HttpClient(MockEngine { respond("", HttpStatusCode.NotFound) }) {
            followRedirects = false
            expectSuccess = false
            install(HttpTimeout)
        }
        return FeedFetcher(client)
    }

    /** A [FeedFetcher] backed by [handler] (mirrors production DI: followRedirects off, HttpTimeout on). */
    private fun fetcherWith(
        // Optional: run the engine on a test dispatcher so advanceUntilIdle() drains a wrongly started
        // request deterministically instead of leaving it on MockEngine's real IO dispatcher.
        engineDispatcher: CoroutineDispatcher? = null,
        handler: MockRequestHandler,
    ): FeedFetcher {
        val engine = MockEngine(
            MockEngineConfig().apply {
                engineDispatcher?.let { dispatcher = it }
                addHandler(handler)
            },
        )
        val client = HttpClient(engine) {
            followRedirects = false
            expectSuccess = false
            install(HttpTimeout)
        }
        return FeedFetcher(client)
    }

    private fun missingFaviconResolver(): FaviconResolver {
        val client = HttpClient(MockEngine { respond("", HttpStatusCode.NotFound) }) {
            followRedirects = false
            expectSuccess = false
            install(HttpTimeout)
        }
        return FaviconResolver(client)
    }

    private fun newViewModel(
        syncScheduler: SyncScheduler = SyncScheduler {},
        clock: Clock = Clock { 0L },
        appKey: String = "",
        feedFetcher: FeedFetcher = failingFetcher(),
        activityCenter: ActivityCenter = ActivityCenter(),
        newArticleNotifier: NewArticleNotifier = NewArticleNotifier(),
        tokenStorage: HomeViewModelTestTokenStorage = HomeViewModelTestTokenStorage(),
        // Overridable so a test can pause a read/star write mid-flight (e.g. with a virtual-time
        // StandardTestDispatcher) instead of the default Unconfined, which always runs it inline.
        dbWriteDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
        // The ViewModel's background dispatcher (flows, selectArticle's body lookup) — overridable
        // so a test can hold a hydration mid-flight (e.g. with a HoldingDispatcher).
        dispatcher: CoroutineDispatcher = UnconfinedTestDispatcher(mainScheduler),
        // Consulted once per sync() — a test can count invocations to tell whether a sync ran.
        // Passing one also connects the CloudSession (a client ID plus stored tokens), since a
        // refresh-then-sync cycle only syncs while a provider is connected.
        cloudProvider: (() -> works.merc.keryx.app.data.cloud.CloudStorage?)? = null,
        // What FtsSearch runs its queries through — a test can wrap `driver` to count searches.
        ftsDriver: SqlDriver = driver,
        // Home's "Sync now" delegate; a test that needs to drive or inspect it passes its own.
        manualSync: ManualSync = FakeManualSync(),
        // The FeedRepository's placement lock — a test can hold it to keep a feed-list move waiting.
        feedPlacementMutex: Mutex = Mutex(),
        // What the feed/tag/folder repositories run on — their list queries (watchAllFeeds /
        // watchAllTags / watchAllFolders) included. A test can hold it (a HoldingDispatcher) to keep
        // the feed list showing an item whose delete has already been written.
        listDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
        // The counter of the ViewModel's requested-but-not-yet-run read/star writes.
        pendingLocalWrites: PendingLocalWrites = PendingLocalWrites(),
        // Where a failed write is reported; a test can pass one over its own NotificationCenter.
        localWriteFailureReporter: LocalWriteFailureReporter = LocalWriteFailureReporter(NotificationCenter(), clock),
        // The tag/folder re-keys the ViewModel observes — a test publishes one through it.
        idRemaps: works.merc.keryx.app.domain.IdRemaps = works.merc.keryx.app.domain.IdRemaps(db, Dispatchers.Unconfined),
    ): HomeViewModel {
        val articleRepository = ArticleRepository(db, FtsSearch(ftsDriver), syncScheduler, clock, Dispatchers.Unconfined)
        // Mirror startup: ensureIndexed() creates articles_fts so the subscribe/refresh path's indexMissing() works.
        val feedRepository = FeedRepository(
            db, feedFetcher, missingFaviconResolver(), articleRepository, ftsManagerIndexed(driver), syncScheduler,
            NotificationCenter(), clock, listDispatcher,
            faviconMisses = InMemoryFaviconMissStore(),
            feedPlacementMutex = feedPlacementMutex,
            driver = driver,
        )
        val tagRepository = TagRepository(db, syncScheduler, clock, listDispatcher)
        val folderRepository = FolderRepository(db, feedRepository, syncScheduler, clock, listDispatcher)
        // Unconfined write dispatcher so saveLocalSettings persists inline (store.load() assertions
        // in these tests are synchronous).
        val settingsRepository =
            SettingsRepository(
                db, LocalSettingsStore(dirOverride = dir), syncScheduler, clock, writeDispatcher = Dispatchers.Unconfined,
                idRemaps = idRemaps,
            )
        val syncRepository = SyncRepository(
            driver = driver,
            db = db,
            ftsManager = FtsManager(driver),
            cloudProvider = cloudProvider ?: { null },
            clock = clock,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            activityCenter = activityCenter,
            notificationCenter = NotificationCenter(),
            localDbPath = "unused",
            tempDir = "unused",
        )
        val authClient = HttpClient(MockEngine { respond("{}", HttpStatusCode.OK) }) { expectSuccess = false }
        val authManager = DropboxAuthManager(authClient, clock = clock)
        if (cloudProvider != null) tokenStorage.save(OAuthTokens(accessToken = "token"))
        val cloudSession = singleProviderCloudSession(
            client = authClient,
            tokenStorage = tokenStorage,
            authManager = authManager,
            clientId = if (cloudProvider != null && appKey.isEmpty()) "APPKEY" else appKey,
            clock = clock,
        )
        val refreshCycleRunner = RefreshCycleRunner(
            activityCenter, feedRepository, syncRepository, cloudSession, newArticleNotifier,
            settingsRepository, FakeNotificationMessages(), NotificationCenter(), clock,
        ).also { lastRunner = it }
        return HomeViewModel(
            feedRepository, articleRepository, tagRepository, folderRepository, settingsRepository,
            syncRepository, activityCenter, clock, refreshCycleRunner, manualSync,
            dispatcher,
            // dbWriteDispatcher: Unconfined by default so read/star writes run inline for
            // deterministic assertions; overridable via the dbWriteDispatcher parameter above.
            dbWriteDispatcher,
            pendingLocalWrites,
            localWriteFailureReporter = localWriteFailureReporter,
        ).also { createdViewModels += it }
    }

    /**
     * The viewmodel's exposed StateFlows use `SharingStarted.Eagerly` (see [HomeViewModel]), so they
     * begin collecting their DB-backed upstreams as soon as the ViewModel is created — but under the
     * virtual test scheduler those collectors only advance once the scheduler is pumped. This helper
     * keeps an explicit live subscriber per flow so that, together with `testScheduler.advanceUntilIdle()`,
     * every `.value` reflects the current DB state when asserted.
     */
    private fun TestScope.subscribeAll(vm: HomeViewModel) {
        backgroundScope.launch { vm.feeds.collect {} }
        backgroundScope.launch { vm.tags.collect {} }
        backgroundScope.launch { vm.feedTagMap.collect {} }
        backgroundScope.launch { vm.unreadByFeed.collect {} }
        backgroundScope.launch { vm.unreadByTag.collect {} }
        backgroundScope.launch { vm.folders.collect {} }
        backgroundScope.launch { vm.unreadByFolder.collect {} }
        backgroundScope.launch { vm.totalUnread.collect {} }
        backgroundScope.launch { vm.starredUnreadCount.collect {} }
        backgroundScope.launch { vm.articles.collect {} }
        backgroundScope.launch { vm.searchResults.collect {} }
        backgroundScope.launch { vm.pagerArticles.collect {} }
        backgroundScope.launch { vm.newArticleCount.collect {} }
    }

    @Test
    fun exposedStateFlowsReflectDbState() = runTest {
        db.insertFolder("d1", "Kotlin folder")
        db.insertFeed("f1", folderId = "d1")
        db.insertTag("t1", "Kotlin")
        db.insertArticle("a1", "f1", isRead = 0L)
        db.insertArticle("a2", "f1", isRead = 1L, isStarred = 1L)

        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("f1"), vm.feeds.value.map { it.id })
        assertEquals(listOf("t1"), vm.tags.value.map { it.id })
        assertEquals(mapOf("f1" to 1L), vm.unreadByFeed.value)
        assertEquals(listOf("d1"), vm.folders.value.map { it.id })
        assertEquals(mapOf("d1" to 1L), vm.unreadByFolder.value)
        assertEquals(1L, vm.totalUnread.value)
        assertEquals(0L, vm.starredUnreadCount.value)
    }

    @Test
    fun hasAnyFeedIsFalseWithNoFeedsAndTrueOnceOneExists() = runTest {
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        assertEquals(false, vm.hasAnyFeed())

        db.insertFeed("f1")

        assertEquals(true, vm.hasAnyFeed())
    }

    @Test
    fun feedRefreshingReflectsActivityCenter() = runTest {
        // Unconfined scope so the gated track call below starts (and registers) inline.
        val activityScope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val activityCenter = ActivityCenter()
        try {
            val vm = newViewModel(activityCenter = activityCenter)
            assertFalse(vm.activity.value.feedRefreshing)

            // Hold a refresh open on the injected ActivityCenter; the VM must expose the same state.
            val gate = CompletableDeferred<Unit>()
            val job = activityScope.launch { activityCenter.trackFeedRefresh { gate.await() } }
            assertTrue(vm.activity.value.feedRefreshing)

            gate.complete(Unit)
            job.join()
            assertFalse(vm.activity.value.feedRefreshing)
        } finally {
            activityScope.cancel()
        }
    }

    @Test
    fun refreshAllIsGuardedWhileAlreadyRefreshing() = runTest {
        db.insertFeed("f1")
        val activityScope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val activityCenter = ActivityCenter()
        try {
            val vm = newViewModel(activityCenter = activityCenter)
            subscribeAll(vm)
            testScheduler.advanceUntilIdle()

            // Simulate an in-flight refresh (e.g. the background loop) holding the indicator on.
            val gate = CompletableDeferred<Unit>()
            val job = activityScope.launch { activityCenter.trackFeedRefresh { gate.await() } }
            assertTrue(vm.activity.value.feedRefreshing)

            // A manual refresh while busy must be a no-op (guard) and must not throw or clear state early.
            vm.refreshAll()
            testScheduler.advanceUntilIdle()
            assertTrue(vm.activity.value.feedRefreshing)

            gate.complete(Unit)
            job.join()
            testScheduler.advanceUntilIdle()
            assertFalse(vm.activity.value.feedRefreshing)
        } finally {
            activityScope.cancel()
        }
    }

    /**
     * Drains the virtual scheduler until [done] holds, yielding briefly in real time between drains:
     * feed fetches on an engine without a test dispatcher resume on Ktor's real MockEngine dispatcher,
     * off the test scheduler (see docs/testing.md), so a single advanceUntilIdle() can race them.
     * Fails (rather than silently carrying on) if [done] has not held after [PUMP_UNTIL_TIMEOUT_MS].
     */
    private fun TestScope.pumpUntil(done: () -> Boolean) {
        val deadline = System.nanoTime() + PUMP_UNTIL_TIMEOUT_MS * 1_000_000
        testScheduler.advanceUntilIdle()
        while (!done()) {
            if (System.nanoTime() >= deadline) {
                fail("pumpUntil: condition not met within $PUMP_UNTIL_TIMEOUT_MS ms")
            }
            Thread.sleep(PUMP_UNTIL_YIELD_MS)
            testScheduler.advanceUntilIdle()
        }
        testScheduler.advanceUntilIdle()
    }

    /** The coroutines [HomeViewModel.viewModelScope] has running right now — a baseline for [pumpUntilSettled]. */
    private fun HomeViewModel.launchedJobs(): Set<Job> = viewModelScope.coroutineContext.job.children.toSet()

    /**
     * Waits until nothing is in flight and every coroutine [vm] launched in its viewModelScope since
     * [baseline] was taken ([launchedJobs]) has completed — a refresh or pull's own coroutine, the
     * ones it hands its refresh stage to, and so their hops back to Main.
     *
     * Idleness alone is not enough: the fetch resumes on MockEngine's real dispatcher, and the cycle
     * goes idle on that thread before `withContext(dispatcher)` hands the refresh coroutine back to
     * Main. A test that ends in between has that hop land after tearDown's resetMain(), failing
     * whichever test runs next with "Dispatchers.Main was accessed when ... the test dispatcher was
     * unset". Every coroutine launched after the baseline here is finite; the long-lived ones (the
     * eager StateFlows, the article-change reconcile) start with the ViewModel.
     */
    private fun TestScope.pumpUntilSettled(vm: HomeViewModel, baseline: Set<Job>) {
        pumpUntil { vm.activity.value.idle && vm.launchedJobs().all { it in baseline } }
    }

    /** Runs [HomeViewModel.refreshAll] and waits until its cycle has settled ([pumpUntilSettled]). */
    private fun TestScope.refreshAllAndSettle(vm: HomeViewModel) {
        val baseline = vm.launchedJobs()
        vm.refreshAll()
        pumpUntilSettled(vm, baseline)
    }

    /** Whether any pull-to-refresh is still pending, whichever selection it was started on. */
    private val HomeViewModel.pulling: Boolean get() = pullRefreshingFilters.value.isNotEmpty()

    /** A no-cloud provider for [newViewModel] that counts how many syncs consulted it. */
    private class CountingNoCloud : () -> works.merc.keryx.app.data.cloud.CloudStorage? {
        val syncs = java.util.concurrent.atomic.AtomicInteger(0)
        override fun invoke(): works.merc.keryx.app.data.cloud.CloudStorage? {
            syncs.incrementAndGet()
            return null
        }
    }

    @Test
    fun pullToRefreshKeepsTheIndicatorUpThroughTheRefreshThenSyncs() = runTest {
        db.insertFeed("f1")
        val gate = CompletableDeferred<Unit>()
        val activityCenter = ActivityCenter()
        val cloud = CountingNoCloud()
        val vm = newViewModel(
            feedFetcher = fetcherWith { gate.await(); respond(RSS, HttpStatusCode.OK) },
            activityCenter = activityCenter,
            cloudProvider = cloud,
        )
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        val baseline = vm.launchedJobs()
        vm.pullToRefresh()
        // Raised synchronously, before the refresh coroutine has even started running.
        assertTrue(vm.pulling)
        testScheduler.runCurrent()
        assertTrue(activityCenter.activity.value.feedRefreshing)
        assertTrue(vm.pulling)

        gate.complete(Unit)
        pumpUntil { !vm.pulling }

        assertFalse(vm.pulling)
        assertFalse(activityCenter.activity.value.feedRefreshing)
        // The indicator ends with the refresh stage; the cycle's sync may still be running.
        pumpUntilSettled(vm, baseline)
        assertEquals(1, cloud.syncs.get(), "the pull must sync after refreshing, like refreshAll()")
        assertEquals(1, db.articlesQueries.watchAll().executeAsList().size)
    }

    @Test
    fun aManualRefreshChecksThroughItsCycleThenReportsItsOutcome() = runTest {
        db.insertFeed("f1")
        val gate = CompletableDeferred<Unit>()
        val activityCenter = ActivityCenter()
        val vm = newViewModel(
            feedFetcher = fetcherWith { gate.await(); respond(RSS, HttpStatusCode.OK) },
            activityCenter = activityCenter,
            cloudProvider = CountingNoCloud(),
        )
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        assertEquals(ManualRefreshStatus.Idle, vm.manualRefreshStatus.value)

        val baseline = vm.launchedJobs()
        vm.refreshAll()
        pumpUntil { activityCenter.activity.value.feedRefreshing }
        assertIs<ManualRefreshStatus.Checking>(vm.manualRefreshStatus.value)

        gate.complete(Unit)
        pumpUntil { vm.manualRefreshStatus.value !is ManualRefreshStatus.Checking }

        assertEquals(
            RefreshOutcome(newArticleCount = 1, unreachable = false),
            assertIs<ManualRefreshStatus.Finished>(vm.manualRefreshStatus.value).outcome,
        )
        // The status ends with the refresh stage; the cycle's sync may still be running.
        pumpUntilSettled(vm, baseline)
    }

    @Test
    fun aFeedsOwnRefreshReportsItsOutcome() = runTest {
        db.insertFeed("f1")
        val vm = newViewModel(feedFetcher = fetcherWith(StandardTestDispatcher(testScheduler)) { respond(RSS, HttpStatusCode.OK) })
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        vm.refreshFeed("f1")
        pumpUntil { vm.manualRefreshStatus.value is ManualRefreshStatus.Finished }

        assertEquals(
            RefreshOutcome(newArticleCount = 1, unreachable = false),
            assertIs<ManualRefreshStatus.Finished>(vm.manualRefreshStatus.value).outcome,
        )
    }

    @Test
    fun twoFeedRefreshesWithTheSameOutcomeFinishUnequal() = runTest {
        db.insertFeed("f1")
        val vm = newViewModel(feedFetcher = fetcherWith(StandardTestDispatcher(testScheduler)) { throw IOException("unreachable") })
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        vm.refreshFeed("f1")
        pumpUntil { vm.manualRefreshStatus.value is ManualRefreshStatus.Finished }
        val first = assertIs<ManualRefreshStatus.Finished>(vm.manualRefreshStatus.value)
        vm.refreshFeed("f1")
        pumpUntil { (vm.manualRefreshStatus.value as? ManualRefreshStatus.Finished)?.let { it != first } == true }
        val second = assertIs<ManualRefreshStatus.Finished>(vm.manualRefreshStatus.value)

        assertEquals(RefreshOutcome(newArticleCount = 0, unreachable = true), first.outcome)
        assertEquals(first.outcome, second.outcome)
        assertTrue(second.generation > first.generation, "a StateFlow would otherwise conflate the second result away")
    }

    @Test
    fun aFeedRefreshDuringAPullKeepsCheckingAndAddsToItsOutcome() = runTest {
        db.insertFolder("d1", "Folder")
        db.insertFeed("f1", folderId = "d1")
        db.insertFeed("f2")
        val gate = CompletableDeferred<Unit>()
        val activityCenter = ActivityCenter()
        val vm = newViewModel(
            feedFetcher = fetcherWith { request ->
                if (request.url.toString().endsWith("f1")) gate.await()
                respond(RSS, HttpStatusCode.OK)
            },
            activityCenter = activityCenter,
        )
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Folder("d1"))
        testScheduler.advanceUntilIdle()

        vm.pullToRefresh()
        pumpUntil { activityCenter.activity.value.feedRefreshing }
        vm.refreshFeed("f2")
        pumpUntil { (vm.manualRefreshStatus.value as? ManualRefreshStatus.Checking)?.pending != null }
        assertEquals(
            ManualRefreshStatus.Checking(running = 1, pending = RefreshOutcome(newArticleCount = 1, unreachable = false)),
            vm.manualRefreshStatus.value,
            "the feed's result waits for the pull rather than replacing its check",
        )

        gate.complete(Unit)
        pumpUntil { !vm.pulling }

        assertEquals(
            RefreshOutcome(newArticleCount = 2, unreachable = false),
            assertIs<ManualRefreshStatus.Finished>(vm.manualRefreshStatus.value).outcome,
        )
    }

    @Test
    fun aRefreshTheUserDidNotStartLeavesTheStatusIdle() = runTest {
        val activityScope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val activityCenter = ActivityCenter()
        try {
            val vm = newViewModel(activityCenter = activityCenter)
            subscribeAll(vm)
            testScheduler.advanceUntilIdle()

            // A background cycle (startup, the refresh loop) runs outside the ViewModel.
            val gate = CompletableDeferred<Unit>()
            val job = activityScope.launch {
                activityCenter.trackRefreshCycle { activityCenter.trackFeedRefresh { gate.await() } }
            }
            testScheduler.advanceUntilIdle()
            assertEquals(ManualRefreshStatus.Idle, vm.manualRefreshStatus.value)

            gate.complete(Unit)
            job.join()
            assertEquals(ManualRefreshStatus.Idle, vm.manualRefreshStatus.value)
        } finally {
            activityScope.cancel()
        }
    }

    /** Starts an AUTOMATIC cycle on the view model's own runner and waits until it is joinable. */
    private fun TestScope.startAutomaticCycle(scope: CoroutineScope, activityCenter: ActivityCenter) {
        val runner = checkNotNull(lastRunner)
        scope.launch { runner.run(trigger = SyncTrigger.AUTOMATIC) }
        pumpUntil { activityCenter.activity.value.feedRefreshing && runner.joinableAutomaticCycle() != null }
        assertNotNull(runner.joinableAutomaticCycle())
    }

    private fun TestScope.finishWithOutcome(vm: HomeViewModel): RefreshOutcome {
        pumpUntil { vm.manualRefreshStatus.value is ManualRefreshStatus.Finished }
        return assertIs<ManualRefreshStatus.Finished>(vm.manualRefreshStatus.value).outcome
    }

    @Test
    fun aPullDuringAnAutomaticCycleChecksThenReportsThatCyclesOutcome() = runTest {
        db.insertFeed("f1")
        val gate = CompletableDeferred<Unit>()
        val activityCenter = ActivityCenter()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val vm = newViewModel(
                feedFetcher = fetcherWith { gate.await(); respond(RSS, HttpStatusCode.OK) },
                activityCenter = activityCenter,
            )
            subscribeAll(vm)
            testScheduler.advanceUntilIdle()
            startAutomaticCycle(scope, activityCenter)
            assertEquals(ManualRefreshStatus.Idle, vm.manualRefreshStatus.value)

            vm.pullToRefresh()
            pumpUntil { vm.manualRefreshStatus.value is ManualRefreshStatus.Checking }
            assertEquals(ManualRefreshStatus.Checking(running = 1, pending = null), vm.manualRefreshStatus.value)

            gate.complete(Unit)
            assertEquals(RefreshOutcome(newArticleCount = 1, unreachable = false), finishWithOutcome(vm))
            pumpUntil { !vm.pulling }
        } finally {
            gate.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun refreshAllDuringAnAutomaticCycleChecksThenReportsThatCyclesOutcome() = runTest {
        db.insertFeed("f1")
        val gate = CompletableDeferred<Unit>()
        val activityCenter = ActivityCenter()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val vm = newViewModel(
                feedFetcher = fetcherWith { gate.await(); respond(RSS, HttpStatusCode.OK) },
                activityCenter = activityCenter,
            )
            subscribeAll(vm)
            testScheduler.advanceUntilIdle()
            startAutomaticCycle(scope, activityCenter)
            assertEquals(ManualRefreshStatus.Idle, vm.manualRefreshStatus.value)

            vm.refreshAll()
            pumpUntil { vm.manualRefreshStatus.value is ManualRefreshStatus.Checking }
            assertIs<ManualRefreshStatus.Checking>(vm.manualRefreshStatus.value)

            gate.complete(Unit)
            assertEquals(RefreshOutcome(newArticleCount = 1, unreachable = false), finishWithOutcome(vm))
        } finally {
            gate.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun aPullAndRefreshAllDuringTheSameAutomaticCycleCountItOnce() = runTest {
        db.insertFeed("f1")
        val gate = CompletableDeferred<Unit>()
        val activityCenter = ActivityCenter()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val vm = newViewModel(
                feedFetcher = fetcherWith { gate.await(); respond(RSS, HttpStatusCode.OK) },
                activityCenter = activityCenter,
            )
            subscribeAll(vm)
            testScheduler.advanceUntilIdle()
            startAutomaticCycle(scope, activityCenter)

            vm.pullToRefresh()
            pumpUntil { vm.manualRefreshStatus.value is ManualRefreshStatus.Checking }
            vm.refreshAll()
            testScheduler.advanceUntilIdle()
            assertEquals(
                ManualRefreshStatus.Checking(running = 1, pending = null),
                vm.manualRefreshStatus.value,
                "the second join of the same cycle must not add a second check",
            )

            gate.complete(Unit)
            assertEquals(RefreshOutcome(newArticleCount = 1, unreachable = false), finishWithOutcome(vm))
        } finally {
            gate.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun aPullDuringASyncAloneLeavesTheStatusIdle() = runTest {
        db.insertFeed("f1")
        val activityScope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val activityCenter = ActivityCenter()
        try {
            val vm = newViewModel(activityCenter = activityCenter)
            subscribeAll(vm)
            testScheduler.advanceUntilIdle()

            val gate = CompletableDeferred<Unit>()
            val job = activityScope.launch { activityCenter.trackSync { gate.await() } }
            testScheduler.advanceUntilIdle()
            vm.pullToRefresh()
            testScheduler.advanceUntilIdle()
            assertFalse(vm.pulling, "a sync alone is no refresh for the pull to wait out")
            assertEquals(ManualRefreshStatus.Idle, vm.manualRefreshStatus.value, "a sync alone is not joinable")

            gate.complete(Unit)
            job.join()
            testScheduler.advanceUntilIdle()
            assertEquals(ManualRefreshStatus.Idle, vm.manualRefreshStatus.value)
        } finally {
            activityScope.cancel()
        }
    }

    @Test
    fun articlesWithFilterNeverPairsANewFilterWithThePreviousFiltersRows() = runTest {
        db.insertFolder("d1", "Folder")
        db.insertFolder("empty", "Empty")
        db.insertFeed("f1", folderId = "d1")
        db.insertFeed("f2")
        db.insertArticle("a1", "f1")
        db.insertArticle("a2", "f2")
        val vm = newViewModel()
        subscribeAll(vm)
        val seen = mutableListOf<FilteredArticleRows>()
        backgroundScope.launch { vm.articlesWithFilter.collect { seen += it } }
        testScheduler.advanceUntilIdle()
        assertEquals(ArticleFilter.All, vm.articlesWithFilter.value.filter)
        assertEquals(setOf("a1", "a2"), vm.articlesWithFilter.value.rows.map { it.id }.toSet())

        vm.selectFilter(ArticleFilter.Folder("d1"))
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Folder("empty"))
        testScheduler.advanceUntilIdle()

        assertEquals(ArticleFilter.Folder("empty"), vm.articlesWithFilter.value.filter)
        assertEquals(emptyList(), vm.articlesWithFilter.value.rows)
        val expected = mapOf(
            ArticleFilter.All to setOf("a1", "a2"),
            ArticleFilter.Folder("d1") to setOf("a1"),
            ArticleFilter.Folder("empty") to emptySet(),
        )
        seen.filter { it.filter != null }.forEach { emission ->
            assertEquals(expected[emission.filter], emission.rows.map { it.id }.toSet(), "rows of ${emission.filter}")
        }
        assertEquals(
            listOf(ArticleFilter.All, ArticleFilter.Folder("d1"), ArticleFilter.Folder("empty")),
            seen.mapNotNull { it.filter }.distinct(),
        )
    }

    @Test
    fun articlesWithFilterFollowsAFilterSwitchThatLeavesTheRowsUnchanged() = runTest {
        // Every feed is in the folder, so the folder's rows are All's rows: only the filter moves.
        db.insertFolder("d1", "Folder")
        db.insertFeed("f1", folderId = "d1")
        db.insertArticle("a1", "f1")
        val vm = newViewModel()
        subscribeAll(vm)
        backgroundScope.launch { vm.articlesWithFilter.collect {} }
        testScheduler.advanceUntilIdle()

        vm.selectFilter(ArticleFilter.Folder("d1"))
        testScheduler.advanceUntilIdle()

        assertEquals(ArticleFilter.Folder("d1"), vm.articlesWithFilter.value.filter)
        assertEquals(listOf("a1"), vm.articlesWithFilter.value.rows.map { it.id })
    }

    @Test
    fun searchResultsWithFilterCarriesTheFilterTheSearchWasScopedTo() = runTest {
        db.insertFolder("d1", "Folder")
        db.insertFeed("f1", folderId = "d1")
        db.insertFeed("f2")
        db.insertArticle("a1", "f1", title = "Kotlin One", content = "kotlin content")
        db.insertArticle("a2", "f2", title = "Kotlin Two", content = "kotlin content")
        ftsManagerIndexed(driver)
        val vm = newViewModel()
        subscribeAll(vm)
        backgroundScope.launch { vm.searchResultsWithFilter.collect {} }

        vm.setSearchBarVisible(true)
        vm.setSearchQuery("Kotlin")
        advanceForSearchDebounce()
        assertEquals(ArticleFilter.All, vm.searchResultsWithFilter.value.filter)
        assertEquals(setOf("a1", "a2"), vm.searchResultsWithFilter.value.rows.map { it.article.id }.toSet())

        vm.selectFilter(ArticleFilter.Folder("d1"))
        advanceForSearchDebounce()

        assertEquals(ArticleFilter.Folder("d1"), vm.searchResultsWithFilter.value.filter)
        assertEquals(listOf("a1"), vm.searchResultsWithFilter.value.rows.map { it.article.id })
    }

    @Test
    fun aPullThatStartsNoCycleLeavesTheStatusIdle() = runTest {
        db.insertFolder("empty", "Empty")
        db.insertFeed("f1")
        val activityScope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val activityCenter = ActivityCenter()
        try {
            val vm = newViewModel(activityCenter = activityCenter)
            subscribeAll(vm)
            vm.selectFilter(ArticleFilter.Folder("empty"))
            testScheduler.advanceUntilIdle()

            vm.pullToRefresh()
            pumpUntil { !vm.pulling }
            assertEquals(ManualRefreshStatus.Idle, vm.manualRefreshStatus.value, "nothing to refresh")

            // A pull that joins a refresh already in flight starts nothing of its own either.
            val gate = CompletableDeferred<Unit>()
            val job = activityScope.launch { activityCenter.trackFeedRefresh { gate.await() } }
            vm.selectFilter(ArticleFilter.All)
            testScheduler.advanceUntilIdle()
            vm.pullToRefresh()
            testScheduler.advanceUntilIdle()
            assertTrue(vm.pulling)
            assertEquals(ManualRefreshStatus.Idle, vm.manualRefreshStatus.value, "busy")

            gate.complete(Unit)
            job.join()
            pumpUntil { !vm.pulling }
            assertEquals(ManualRefreshStatus.Idle, vm.manualRefreshStatus.value)
        } finally {
            activityScope.cancel()
        }
    }

    @Test
    fun pullToRefreshInAFolderFetchesOnlyThatFoldersFeeds() = runTest {
        db.insertFolder("d1", "Folder")
        db.insertFeed("f1", folderId = "d1")
        db.insertFeed("f2", folderId = "d1")
        db.insertFeed("f3")
        val requested = java.util.Collections.synchronizedList(mutableListOf<String>())
        val activityCenter = ActivityCenter()
        val vm = newViewModel(
            feedFetcher = fetcherWith(StandardTestDispatcher(testScheduler)) { request ->
                requested += request.url.toString()
                respond("", HttpStatusCode.NotFound)
            },
            activityCenter = activityCenter,
        )
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Folder("d1"))
        testScheduler.advanceUntilIdle()

        vm.pullToRefresh()
        pumpUntil { !vm.pulling }

        assertFalse(vm.pulling)
        assertEquals(setOf("https://feed/f1", "https://feed/f2"), requested.toSet())
    }

    @Test
    fun pullToRefreshAllFetchesEveryFeedWhateverIsSelectedAndIsTrackedAsAll() = runTest {
        db.insertFolder("d1", "Folder")
        db.insertFeed("f1", folderId = "d1")
        db.insertFeed("f2")
        val gate = CompletableDeferred<Unit>()
        val requested = java.util.Collections.synchronizedList(mutableListOf<String>())
        val cloud = CountingNoCloud()
        val vm = newViewModel(
            feedFetcher = fetcherWith { request ->
                gate.await()
                requested += request.url.toString()
                respond("", HttpStatusCode.NotFound)
            },
            cloudProvider = cloud,
        )
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Folder("d1"))
        testScheduler.advanceUntilIdle()

        val baseline = vm.launchedJobs()
        vm.pullToRefreshAll()
        // Keyed by All, not by the folder the article list happens to show.
        assertEquals(setOf<ArticleFilter>(ArticleFilter.All), vm.pullRefreshingFilters.value)

        gate.complete(Unit)
        pumpUntil { !vm.pulling }

        assertEquals(setOf("https://feed/f1", "https://feed/f2"), requested.toSet())
        // The indicator ends with the refresh stage; the cycle's sync may still be running.
        pumpUntilSettled(vm, baseline)
        assertEquals(1, cloud.syncs.get(), "the pull must sync after refreshing, like refreshAll()")
    }

    @Test
    fun pullToRefreshAllRightAfterRefreshAllWaitsForItWithoutStartingAnother() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        db.insertFeed("f1")
        val gate = CompletableDeferred<Unit>()
        val fetches = java.util.concurrent.atomic.AtomicInteger(0)
        val cloud = CountingNoCloud()
        val vm = newViewModel(feedFetcher = gatedCountingFetcher(gate, fetches), cloudProvider = cloud)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        val baseline = vm.launchedJobs()
        vm.refreshAll()
        vm.pullToRefreshAll()
        pumpUntil { fetches.get() >= 1 }
        assertTrue(vm.pulling, "the pull waits for the in-flight refresh")

        gate.complete(Unit)
        pumpUntil { !vm.pulling }

        assertEquals(1, fetches.get(), "the pull must join the running refresh, not start its own")
        // The indicator ends with the refresh stage; the cycle's sync may still be running.
        pumpUntilSettled(vm, baseline)
        assertEquals(1, cloud.syncs.get())
    }

    @Test
    fun pullToRefreshDuringAnInFlightRefreshJoinsItWithoutFetching() = runTest {
        db.insertFeed("f1")
        val fetches = java.util.concurrent.atomic.AtomicInteger(0)
        val activityScope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val activityCenter = ActivityCenter()
        try {
            val vm = newViewModel(
                feedFetcher = fetcherWith { fetches.incrementAndGet(); respond("", HttpStatusCode.NotFound) },
                activityCenter = activityCenter,
            )
            subscribeAll(vm)
            testScheduler.advanceUntilIdle()

            // Simulate an in-flight refresh (e.g. the background loop).
            val gate = CompletableDeferred<Unit>()
            val job = activityScope.launch { activityCenter.trackFeedRefresh { gate.await() } }
            assertTrue(vm.activity.value.feedRefreshing)

            vm.pullToRefresh()
            testScheduler.advanceUntilIdle()
            assertTrue(vm.pulling, "the pull waits for the in-flight refresh")
            assertEquals(0, fetches.get())

            gate.complete(Unit)
            job.join()
            testScheduler.advanceUntilIdle()
            assertFalse(vm.pulling)
            assertEquals(0, fetches.get(), "joining must not start a refresh of its own")
        } finally {
            activityScope.cancel()
        }
    }

    @Test
    fun pullToRefreshDuringASyncAloneEndsAtOnceWithoutRefreshing() = runTest {
        db.insertFeed("f1")
        val fetches = java.util.concurrent.atomic.AtomicInteger(0)
        val activityScope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val activityCenter = ActivityCenter()
        try {
            val vm = newViewModel(
                feedFetcher = fetcherWith { fetches.incrementAndGet(); respond("", HttpStatusCode.NotFound) },
                activityCenter = activityCenter,
            )
            subscribeAll(vm)
            testScheduler.advanceUntilIdle()

            val gate = CompletableDeferred<Unit>()
            val job = activityScope.launch { activityCenter.trackSync { gate.await() } }
            assertTrue(vm.activity.value.syncing)

            vm.pullToRefresh()
            testScheduler.advanceUntilIdle()
            assertFalse(vm.pulling, "the sync control shows the sync; the pull has no refresh to wait out")
            assertFalse(vm.activity.value.feedRefreshing)

            gate.complete(Unit)
            job.join()
            testScheduler.advanceUntilIdle()
            assertFalse(vm.pulling)
            assertFalse(vm.activity.value.feedRefreshing)
            assertEquals(0, fetches.get())
        } finally {
            activityScope.cancel()
        }
    }

    /**
     * Regression: a refresh-then-sync cycle (e.g. the background loop) has a gap between its
     * refresh and its sync where neither [ActivitySnapshot.feedRefreshing] nor
     * [ActivitySnapshot.syncing] is up. A pull that found the cycle busy used to treat that gap as
     * "done" and drop its indicator early. It stays up through the gap (the refresh indicator still
     * shows there) and ends once the sync starts, which the sync control shows instead.
     */
    @Test
    fun pullToRefreshWaitingOnARefreshCycleStaysUpAcrossTheGapUntilItsSyncStarts() = runTest {
        db.insertFeed("f1")
        val fetches = java.util.concurrent.atomic.AtomicInteger(0)
        val activityScope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val activityCenter = ActivityCenter()
        try {
            val vm = newViewModel(
                feedFetcher = fetcherWith { fetches.incrementAndGet(); respond("", HttpStatusCode.NotFound) },
                activityCenter = activityCenter,
            )
            subscribeAll(vm)
            testScheduler.advanceUntilIdle()

            val refreshGate = CompletableDeferred<Unit>()
            val gap = CompletableDeferred<Unit>()
            val syncGate = CompletableDeferred<Unit>()
            val cycle = activityScope.launch {
                activityCenter.trackRefreshCycle {
                    activityCenter.trackFeedRefresh { refreshGate.await() }
                    gap.await()
                    activityCenter.trackSync { syncGate.await() }
                }
            }

            vm.pullToRefresh()
            testScheduler.advanceUntilIdle()
            assertTrue(vm.pulling)

            // Into the gap: the refresh is over and the sync hasn't started yet.
            refreshGate.complete(Unit)
            testScheduler.advanceUntilIdle()
            assertFalse(activityCenter.activity.value.feedRefreshing)
            assertFalse(activityCenter.activity.value.syncing)
            assertTrue(vm.pulling, "the gap still shows the refresh indicator, so the pull waits it out")

            gap.complete(Unit)
            testScheduler.advanceUntilIdle()
            assertTrue(activityCenter.activity.value.syncing)
            assertFalse(vm.pulling, "the pull does not wait through the sync")

            syncGate.complete(Unit)
            cycle.join()
            testScheduler.advanceUntilIdle()
            assertFalse(vm.pulling)
            assertEquals(0, fetches.get(), "joining must not start a refresh of its own")
        } finally {
            activityScope.cancel()
        }
    }

    @Test
    fun refreshAllStartsNothingInTheGapOfARefreshCycle() = runTest {
        db.insertFeed("f1")
        val fetches = java.util.concurrent.atomic.AtomicInteger(0)
        val activityScope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val activityCenter = ActivityCenter()
        try {
            val cloud = CountingNoCloud()
            val vm = newViewModel(
                feedFetcher = fetcherWith(StandardTestDispatcher(testScheduler)) {
                    fetches.incrementAndGet()
                    respond("", HttpStatusCode.NotFound)
                },
                activityCenter = activityCenter,
                cloudProvider = cloud,
            )
            subscribeAll(vm)
            testScheduler.advanceUntilIdle()

            // A cycle sitting in the gap between its refresh and its sync: only the cycle flag is up.
            val gap = CompletableDeferred<Unit>()
            val cycle = activityScope.launch { activityCenter.trackRefreshCycle { gap.await() } }
            assertTrue(vm.activity.value.refreshCycleRunning)
            assertFalse(vm.activity.value.feedRefreshing)

            vm.refreshAll()
            // The engine runs on the test scheduler, so one drain runs a wrongly started fetch to completion.
            testScheduler.advanceUntilIdle()
            assertEquals(0, fetches.get(), "refreshAll must not refresh while a cycle is running")
            assertEquals(0, cloud.syncs.get(), "refreshAll must not sync while a cycle is running")

            gap.complete(Unit)
            cycle.join()
            testScheduler.advanceUntilIdle()
            assertFalse(vm.activity.value.refreshCycleRunning)
        } finally {
            activityScope.cancel()
        }
    }

    /**
     * A feed fetcher that counts its requests and holds each one at [gate], so a refresh stays in
     * flight until the test releases it.
     */
    private fun gatedCountingFetcher(gate: CompletableDeferred<Unit>, fetches: java.util.concurrent.atomic.AtomicInteger) =
        fetcherWith {
            fetches.incrementAndGet()
            gate.await()
            respond("", HttpStatusCode.NotFound)
        }

    /**
     * Regression: [HomeViewModel.refreshAll]'s double-start guard used to read ActivityCenter's
     * per-flag `stateIn` copies, which only catch up once their sharing coroutine is dispatched
     * (on a dispatcher, so a second call right after the first could still see "not refreshing"
     * and start a second refresh). [ActivityCenter] now exposes its backing `MutableStateFlow`
     * directly, so this test pins that the guard never lags again.
     *
     * Main is unconfined here, like production's `Main.immediate` on the UI thread: each
     * `viewModelScope.launch` runs inline up to its first suspension, so the first call's refresh
     * cycle is already registered by the time it returns, and only a stale read could let the
     * second call through.
     */
    @Test
    fun refreshAllTwiceInARowStartsASingleRefresh() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        db.insertFeed("f1")
        val gate = CompletableDeferred<Unit>()
        val fetches = java.util.concurrent.atomic.AtomicInteger(0)
        val cloud = CountingNoCloud()
        val vm = newViewModel(feedFetcher = gatedCountingFetcher(gate, fetches), cloudProvider = cloud)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        val baseline = vm.launchedJobs()
        vm.refreshAll()
        vm.refreshAll()

        gate.complete(Unit)
        pumpUntilSettled(vm, baseline)

        assertTrue(vm.activity.value.idle)
        assertEquals(1, fetches.get(), "the second refreshAll() must be a no-op while the first runs")
        assertEquals(1, cloud.syncs.get())
    }

    /**
     * Regression: same stale read as [refreshAllTwiceInARowStartsASingleRefresh], via
     * [HomeViewModel.pullToRefresh]'s own "anything in flight?" check — a pull right after
     * [HomeViewModel.refreshAll] started a refresh of its own instead of waiting for that one.
     */
    @Test
    fun pullToRefreshRightAfterRefreshAllWaitsForItWithoutStartingAnother() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        db.insertFeed("f1")
        val gate = CompletableDeferred<Unit>()
        val fetches = java.util.concurrent.atomic.AtomicInteger(0)
        val cloud = CountingNoCloud()
        val vm = newViewModel(feedFetcher = gatedCountingFetcher(gate, fetches), cloudProvider = cloud)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        val baseline = vm.launchedJobs()
        vm.refreshAll()
        vm.pullToRefresh()
        pumpUntil { fetches.get() >= 1 }
        assertTrue(vm.pulling, "the pull waits for the in-flight refresh")

        gate.complete(Unit)
        pumpUntil { !vm.pulling }

        assertFalse(vm.pulling)
        // The indicator ends with the refresh stage; the cycle's sync may still be running.
        pumpUntilSettled(vm, baseline)
        assertEquals(1, fetches.get(), "the pull must join the running refresh, not start its own")
        assertEquals(1, cloud.syncs.get())
    }

    @Test
    fun repeatedPullsStartASingleRefresh() = runTest {
        db.insertFeed("f1")
        val gate = CompletableDeferred<Unit>()
        val fetches = java.util.concurrent.atomic.AtomicInteger(0)
        val activityCenter = ActivityCenter()
        val vm = newViewModel(
            feedFetcher = fetcherWith {
                fetches.incrementAndGet()
                gate.await()
                respond("", HttpStatusCode.NotFound)
            },
            activityCenter = activityCenter,
        )
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        vm.pullToRefresh()
        vm.pullToRefresh()
        testScheduler.runCurrent()
        vm.pullToRefresh()
        testScheduler.runCurrent()

        gate.complete(Unit)
        pumpUntil { !vm.pulling }

        assertFalse(vm.pulling)
        assertEquals(1, fetches.get())
    }

    @Test
    fun pullToRefreshOnASelectionWithNoFeedsNeitherFetchesNorSyncs() = runTest {
        db.insertFolder("d1", "Empty folder")
        db.insertFeed("f1")
        val fetches = java.util.concurrent.atomic.AtomicInteger(0)
        val activityCenter = ActivityCenter()
        val cloud = CountingNoCloud()
        val vm = newViewModel(
            feedFetcher = fetcherWith { fetches.incrementAndGet(); respond("", HttpStatusCode.NotFound) },
            activityCenter = activityCenter,
            cloudProvider = cloud,
        )
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Folder("d1"))
        testScheduler.advanceUntilIdle()

        vm.pullToRefresh()
        testScheduler.advanceUntilIdle()

        assertFalse(vm.pulling)
        assertEquals(0, fetches.get())
        assertEquals(0, cloud.syncs.get(), "an empty target must not sync")
    }

    @Test
    fun thePullIndicatorBelongsToTheSelectionThePullStartedOn() = runTest {
        db.insertFeed("f1")
        db.insertFeed("f2")
        val gate = CompletableDeferred<Unit>()
        val fetches = java.util.concurrent.atomic.AtomicInteger(0)
        val vm = newViewModel(feedFetcher = gatedCountingFetcher(gate, fetches))
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Feed("f1"))
        testScheduler.advanceUntilIdle()

        vm.pullToRefresh()
        pumpUntil { fetches.get() >= 1 }
        assertEquals(setOf<ArticleFilter>(ArticleFilter.Feed("f1")), vm.pullRefreshingFilters.value)

        // Another selection is not the list being refreshed...
        vm.selectFilter(ArticleFilter.Feed("f2"))
        testScheduler.advanceUntilIdle()
        assertFalse(vm.filter.value in vm.pullRefreshingFilters.value)

        // ...and switching back shows the still-running pull again.
        vm.selectFilter(ArticleFilter.Feed("f1"))
        testScheduler.advanceUntilIdle()
        assertTrue(vm.filter.value in vm.pullRefreshingFilters.value)

        gate.complete(Unit)
        pumpUntil { !vm.pulling }
        assertEquals(emptySet(), vm.pullRefreshingFilters.value)
        assertEquals(1, fetches.get(), "only the first selection's feed is fetched")
    }

    @Test
    fun aPullInFlightOnATagFollowsTheTagsReKeyAndEndsWithItsRefresh() = runTest {
        db.insertFeed("f1")
        db.insertTag("t-old", "News")
        db.insertFeedTag("f1", "t-old")
        val gate = CompletableDeferred<Unit>()
        val fetches = java.util.concurrent.atomic.AtomicInteger(0)
        val remaps = works.merc.keryx.app.domain.IdRemaps(db, Dispatchers.Unconfined)
        val vm = newViewModel(feedFetcher = gatedCountingFetcher(gate, fetches), idRemaps = remaps)
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Tag("t-old"))
        testScheduler.advanceUntilIdle()

        val baseline = vm.launchedJobs()
        vm.pullToRefresh()
        pumpUntil { fetches.get() >= 1 }
        assertEquals(setOf<ArticleFilter>(ArticleFilter.Tag("t-old")), vm.pullRefreshingFilters.value)

        driver.rekeyTagForTest("t-old", "t-new")
        remaps.publishFromDb()
        testScheduler.advanceUntilIdle()

        assertEquals(ArticleFilter.Tag("t-new"), vm.filter.value)
        assertEquals(setOf<ArticleFilter>(ArticleFilter.Tag("t-new")), vm.pullRefreshingFilters.value)
        assertTrue(vm.filter.value in vm.pullRefreshingFilters.value, "the list still shows its pull")

        gate.complete(Unit)
        pumpUntil { !vm.pulling }
        assertEquals(emptySet(), vm.pullRefreshingFilters.value)
        pumpUntilSettled(vm, baseline)
    }

    @Test
    fun aPullOnAnotherSelectionWaitsForTheFirstAndEndsWithItsRefresh() = runTest {
        db.insertFeed("f1")
        db.insertFeed("f2")
        val gate = CompletableDeferred<Unit>()
        val fetches = java.util.concurrent.atomic.AtomicInteger(0)
        val cloud = CountingNoCloud()
        val vm = newViewModel(feedFetcher = gatedCountingFetcher(gate, fetches), cloudProvider = cloud)
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Feed("f1"))
        testScheduler.advanceUntilIdle()

        val baseline = vm.launchedJobs()
        vm.pullToRefresh()
        pumpUntil { fetches.get() >= 1 }
        vm.selectFilter(ArticleFilter.Feed("f2"))
        testScheduler.advanceUntilIdle()
        vm.pullToRefresh()
        testScheduler.advanceUntilIdle()

        assertEquals(
            setOf<ArticleFilter>(ArticleFilter.Feed("f1"), ArticleFilter.Feed("f2")),
            vm.pullRefreshingFilters.value,
        )

        gate.complete(Unit)
        pumpUntil { !vm.pulling }

        assertEquals(emptySet(), vm.pullRefreshingFilters.value)
        // The indicators end with the refresh stage; the cycle's sync may still be running.
        pumpUntilSettled(vm, baseline)
        assertEquals(1, fetches.get(), "the second pull must wait for the first, not start its own")
        assertEquals(1, cloud.syncs.get())
    }

    @Test
    fun aPullWaitsForACycleSomeoneElseClaimedFirst() = runTest {
        db.insertFeed("f1")
        val fetches = java.util.concurrent.atomic.AtomicInteger(0)
        val activityScope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val activityCenter = ActivityCenter()
        try {
            val vm = newViewModel(
                feedFetcher = fetcherWith { fetches.incrementAndGet(); respond("", HttpStatusCode.NotFound) },
                activityCenter = activityCenter,
            )
            subscribeAll(vm)
            testScheduler.advanceUntilIdle()

            val gate = CompletableDeferred<Unit>()
            val other = activityScope.launch { activityCenter.tryTrackRefreshCycle { gate.await() } }
            assertTrue(activityCenter.activity.value.refreshCycleRunning)

            vm.pullToRefresh()
            testScheduler.advanceUntilIdle()
            assertTrue(vm.pulling, "the pull waits for the cycle that got there first")

            gate.complete(Unit)
            other.join()
            testScheduler.advanceUntilIdle()
            assertFalse(vm.pulling)
            assertEquals(0, fetches.get(), "waiting must not start a refresh of its own")
        } finally {
            activityScope.cancel()
        }
    }

    @Test
    fun refreshAllDuringASyncStartsNothing() = runTest {
        db.insertFeed("f1")
        val fetches = java.util.concurrent.atomic.AtomicInteger(0)
        val activityScope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val activityCenter = ActivityCenter()
        try {
            val cloud = CountingNoCloud()
            val vm = newViewModel(
                feedFetcher = fetcherWith(StandardTestDispatcher(testScheduler)) {
                    fetches.incrementAndGet()
                    respond("", HttpStatusCode.NotFound)
                },
                activityCenter = activityCenter,
                cloudProvider = cloud,
            )
            subscribeAll(vm)
            testScheduler.advanceUntilIdle()

            val gate = CompletableDeferred<Unit>()
            val sync = activityScope.launch { activityCenter.trackSync { gate.await() } }

            vm.refreshAll()
            // The engine runs on the test scheduler, so one drain runs a wrongly started fetch to completion.
            testScheduler.advanceUntilIdle()
            gate.complete(Unit)
            sync.join()
            testScheduler.advanceUntilIdle()

            assertEquals(0, fetches.get(), "refreshAll must not refresh while a sync is running")
            assertEquals(0, cloud.syncs.get(), "refreshAll must not queue a sync of its own either")
            assertTrue(vm.activity.value.idle)
        } finally {
            activityScope.cancel()
        }
    }

    /**
     * The list flow carries only the columns the list renders, so selecting has to load the body
     * for the detail pane. Guards that hydration: without it the reader would show an empty article.
     */
    @Test
    fun selectArticleLoadsTheArticleBodyForTheDetailPane() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, content = "<p>the whole article body</p>")
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        vm.selectArticle(vm.articles.value.single())
        testScheduler.advanceUntilIdle()

        assertEquals("<p>the whole article body</p>", vm.selectedArticle.value?.content)
    }

    /**
     * A sync merge can tombstone the row between the list emission the user clicked and the click
     * itself. Blanking the reader on that race would be worse than leaving the previous article up,
     * so the selection is kept and the pin the selection gave the row is taken back; the read write
     * still goes out, and leaves the deletion itself untouched.
     */
    @Test
    fun selectingAnArticleTombstonedSinceTheEmissionKeepsThePreviousSelection() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, content = "<p>first</p>")
        db.insertArticle("a2", "f1", isRead = 0L, content = "<p>second</p>")
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        val stale = vm.articles.value.first { it.id == "a2" }
        vm.selectArticle(vm.articles.value.first { it.id == "a1" })
        testScheduler.advanceUntilIdle()

        driver.stampArticleDeleted("a2", deletedAt = 10L)
        vm.selectArticle(stale)
        testScheduler.advanceUntilIdle()

        assertEquals("a1", vm.selectedArticle.value?.id)
        assertEquals("<p>first</p>", vm.selectedArticle.value?.content)
        // The cursor, the toolbar's row and the reader all stay on the article that is on screen.
        assertEquals("a1", vm.selectedArticleId.value)
        assertEquals("a1", vm.selectedArticleRow.value?.id)
        // Nothing about the dead article may be applied: pinning it would let the `articles` merge
        // step re-add it to the visible list, and persisting it would restore it on the next launch.
        assertTrue(vm.articles.value.none { it.id == "a2" && it.is_read == 1L })
        assertEquals("a1", LocalSettingsStore(dirOverride = dir).load().lastArticleId)
        // The read write that still went out must leave the deletion itself untouched.
        val dead = db.articlesQueries.getById("a2").executeAsOne()
        assertEquals(10L, dead.deleted_at)
        assertEquals(10L, dead.deleted_updated_at)
    }

    /**
     * The body load runs off the UI thread, so several selections can be in flight at once. Only
     * the newest may reach the reader — an earlier lookup that happened to finish later must not
     * put its article back on screen. Every article passed over is still marked read, because
     * selecting an article marks it read (external-spec §7) whether or not it stays selected.
     */
    @Test
    fun rapidSelectionsApplyOnlyTheNewestButMarkEveryTraversedArticleRead() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 3L, createdAt = 3L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a3", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()

        // No pump in between: all three hydrations are in flight together.
        vm.selectArticle(vm.articles.value.first { it.id == "a1" })
        vm.selectArticle(vm.articles.value.first { it.id == "a2" })
        vm.selectArticle(vm.articles.value.first { it.id == "a3" })
        testScheduler.advanceUntilIdle()

        assertEquals("a3", vm.selectedArticle.value?.id)
        assertEquals("a3", LocalSettingsStore(dirOverride = dir).load().lastArticleId)
        assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_read)
        assertEquals(1L, db.articlesQueries.getById("a2").executeAsOne().is_read)
        assertEquals(1L, db.articlesQueries.getById("a3").executeAsOne().is_read)
    }

    /**
     * Keyboard navigation steps from a synchronous cursor, not from [HomeViewModel.selectedArticle]
     * (which only catches up once the body has loaded). Stepping from the latter would make a held
     * arrow key re-read the same stale index on every repeat and never advance past the first row.
     */
    @Test
    fun selectNextStepsOneRowPerCallWithoutWaitingForTheBodyToLoad() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 1L, publishedAt = 3L, createdAt = 3L)
        db.insertArticle("a2", "f1", isRead = 1L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a3", "f1", isRead = 1L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()

        // Three repeats with no pump, as a held arrow key produces.
        vm.selectNext()
        vm.selectNext()
        vm.selectNext()
        testScheduler.advanceUntilIdle()

        assertEquals("a3", vm.selectedArticle.value?.id)
    }

    /**
     * A filter switch clears the selection and every pin. A body load still in flight across that
     * switch must not restore either — re-adding the pin would put an article from the previous
     * scope back into the new one, since the `articles` merge re-adds any pinned id.
     */
    @Test
    fun switchingFilterCancelsASelectionWhoseBodyIsStillLoading() = runTest {
        db.insertFeed("f1")
        db.insertFeed("f2")
        db.insertArticle("a1", "f1", isRead = 0L)
        db.insertArticle("a2", "f2", isRead = 0L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()

        vm.selectArticle(vm.articles.value.first { it.id == "a1" })
        vm.selectFilter(ArticleFilter.Feed("f2"))
        testScheduler.advanceUntilIdle()

        assertNull(vm.selectedArticle.value)
        assertEquals(listOf("a2"), vm.articles.value.map { it.id })
        assertNull(LocalSettingsStore(dirOverride = dir).load().lastArticleId)
    }

    /**
     * The same switch, but with a selection made under the *new* filter before the old body load
     * lands. That refills the selection cursor, so a null check alone reads the stale hydration as
     * still current and pins its article — which the `articles` merge then re-adds to a list it
     * does not belong to. Only the browsing epoch can tell the two apart.
     */
    @Test
    fun aSelectionUnderTheNewFilterDoesNotLetAStaleLoadPinThePreviousFiltersArticle() = runTest {
        db.insertFeed("f1")
        db.insertFeed("f2")
        db.insertArticle("a1", "f1", isRead = 0L)
        db.insertArticle("a2", "f2", isRead = 0L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()

        // Read from the DB rather than the list: after the switch below, vm.articles hasn't
        // recomputed yet, and pumping it would complete the very hydration this test holds open.
        val a1 = db.articlesQueries.getById("a1").executeAsOne().toListRow()
        val a2 = db.articlesQueries.getById("a2").executeAsOne().toListRow()

        // No pump in between: a1's body load is still in flight across both the switch and the
        // selection that follows it.
        vm.selectArticle(a1)
        vm.selectFilter(ArticleFilter.Feed("f2"))
        vm.selectArticle(a2)
        testScheduler.advanceUntilIdle()

        assertEquals("a2", vm.selectedArticle.value?.id)
        assertEquals(listOf("a2"), vm.articles.value.map { it.id })
    }

    /** The same guard at startup: a tombstone that landed while the app was closed. */
    @Test
    fun restoringALastArticleThatWasTombstonedWhileClosedSelectsNothing() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 1L)
        val store = LocalSettingsStore(dirOverride = dir)
        store.save(store.load().copy(lastArticleId = "a1"))
        driver.stampArticleDeleted("a1", deletedAt = 10L)

        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        assertNull(vm.selectedArticle.value)
        assertTrue(vm.articles.value.none { it.id == "a1" })
    }

    /**
     * A starred article stays visible even when another device's cache cleanup deleted it (the star and
     * the deletion are separate merge groups), so the launch-time restore and a selection both keep it.
     */
    @Test
    fun aStarredArticleDeletedElsewhereIsRestoredAndSelectableAsVisible() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 1L, isStarred = 1L, content = "<p>kept</p>")
        db.insertArticle("a2", "f1", isRead = 0L, isStarred = 1L, content = "<p>also kept</p>")
        val store = LocalSettingsStore(dirOverride = dir)
        store.save(store.load().copy(lastArticleId = "a1"))
        driver.stampArticleDeleted("a1", deletedAt = 10L)
        driver.stampArticleDeleted("a2", deletedAt = 10L)

        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        assertEquals("a1", vm.selectedArticle.value?.id)
        assertEquals(setOf("a1", "a2"), vm.articles.value.map { it.id }.toSet())

        vm.selectArticle(vm.articles.value.first { it.id == "a2" })
        testScheduler.advanceUntilIdle()
        assertEquals("a2", vm.selectedArticle.value?.id)
        assertEquals("<p>also kept</p>", vm.selectedArticle.value?.content)
    }

    /**
     * The read-state pin set is revalidated on every `articles` write, and "mark all read" sizes it to
     * the whole visible list. Doing that with one `getById` per pin was an N+1 of full-row reads —
     * each on its own connection, inside a `MutableStateFlow.update` CAS lambda that can re-run it.
     * One `id IN (...)` existence query replaces the lot.
     */
    @Test
    fun revalidatingPinnedArticlesDoesNotIssueOneQueryPerPin() = runTest {
        db.insertFeed("f1")
        repeat(60) { db.insertArticle("a$it", "f1", isRead = 0L) }
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.markAllRead()
        testScheduler.advanceUntilIdle()
        assertTrue(vm.articles.value.size >= 60)

        val before = driver.articleGetByIdExecutions
        // Any articles write re-triggers the revalidation.
        vm.toggleRead(vm.articles.value.first())
        testScheduler.advanceUntilIdle()

        assertTrue(
            driver.articleGetByIdExecutions - before <= 1,
            "expected at most the selection's own row fetch, got " +
                "${driver.articleGetByIdExecutions - before} getById calls for 60 pins",
        )
    }

    /**
     * A tombstone that lands while an article is pinned must still drop it, or the `articles` merge
     * step would re-add deleted content to the visible list.
     */
    @Test
    fun revalidatingPinnedArticlesStillDropsATombstonedPin() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L)
        db.insertArticle("a2", "f1", isRead = 0L)
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectArticle(vm.articles.value.first { it.id == "a1" })
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()
        assertTrue(vm.articles.value.any { it.id == "a1" }, "the read article stays pinned")

        driver.stampArticleDeleted("a1", deletedAt = 10L)
        vm.toggleRead(vm.articles.value.first { it.id == "a2" })
        testScheduler.advanceUntilIdle()

        assertTrue(vm.articles.value.none { it.id == "a1" }, "a tombstoned pin must be dropped")
    }

    @Test
    fun selectArticleMarksReadAndUpdatesSelectedState() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L)
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        val article = db.articlesQueries.getById("a1").executeAsOne()

        vm.selectArticle(article.toListRow())
        testScheduler.advanceUntilIdle()

        assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_read)
        assertEquals(1L, vm.selectedArticle.value?.is_read)
        assertEquals("a1", vm.selectedArticle.value?.id)
    }

    /**
     * One feed holding an unread article per id in [ids] (newest first), and a ViewModel whose
     * background [dispatcher] — the one `selectArticle`'s body lookup runs on — the test controls.
     *
     * @return The ViewModel, already subscribed and settled.
     */
    private fun TestScope.newViewModelWithHydrationOn(
        dispatcher: CoroutineDispatcher,
        vararg ids: String,
        dbWriteDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    ): HomeViewModel {
        db.insertFeed("f1")
        ids.forEachIndexed { index, id ->
            val order = (ids.size - index).toLong()
            db.insertArticle(id, "f1", isRead = 0L, publishedAt = order, createdAt = order, content = "<p>$id</p>")
        }
        val vm = newViewModel(dispatcher = dispatcher, dbWriteDispatcher = dbWriteDispatcher)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        return vm
    }

    private fun HomeViewModel.row(id: String) = articles.value.single { it.id == id }

    private fun dbIsRead(id: String) = db.articlesQueries.getById(id).executeAsOne().is_read

    private fun dbIsStarred(id: String) = db.articlesQueries.getById(id).executeAsOne().is_starred

    // --- Article row swipe (performSwipeAction) ---

    /**
     * Each swipe action writes the state it names, and a swipe never selects the row. Each action is
     * run twice: a swipe writes an explicit state rather than toggling, so a row whose snapshot is
     * already stale (the article read on another device, say) still ends in the state the swipe named.
     */
    @Test
    fun eachSwipeActionWritesItsStateWithoutSelectingTheRow() = runTest {
        val vm = newViewModelWithHydrationOn(UnconfinedTestDispatcher(testScheduler), "a1")

        vm.performSwipeAction(vm.row("a1"), ArticleSwipeAction.MarkRead)
        testScheduler.advanceUntilIdle()
        assertEquals(1L, dbIsRead("a1"))
        vm.performSwipeAction(vm.row("a1"), ArticleSwipeAction.MarkRead)
        testScheduler.advanceUntilIdle()
        assertEquals(1L, dbIsRead("a1"))

        vm.performSwipeAction(vm.row("a1"), ArticleSwipeAction.MarkUnread)
        testScheduler.advanceUntilIdle()
        assertEquals(0L, dbIsRead("a1"))
        vm.performSwipeAction(vm.row("a1"), ArticleSwipeAction.MarkUnread)
        testScheduler.advanceUntilIdle()
        assertEquals(0L, dbIsRead("a1"))

        vm.performSwipeAction(vm.row("a1"), ArticleSwipeAction.Star)
        testScheduler.advanceUntilIdle()
        assertEquals(1L, dbIsStarred("a1"))
        vm.performSwipeAction(vm.row("a1"), ArticleSwipeAction.Star)
        testScheduler.advanceUntilIdle()
        assertEquals(1L, dbIsStarred("a1"))

        vm.performSwipeAction(vm.row("a1"), ArticleSwipeAction.Unstar)
        testScheduler.advanceUntilIdle()
        assertEquals(0L, dbIsStarred("a1"))
        vm.performSwipeAction(vm.row("a1"), ArticleSwipeAction.Unstar)
        testScheduler.advanceUntilIdle()
        assertEquals(0L, dbIsStarred("a1"))

        assertNull(vm.selectedArticleId.value)
    }

    /** Unread mode keeps a row swiped read in place, as it does for any other read write. */
    @Test
    fun aRowSwipedReadInUnreadModeStaysInTheList() = runTest {
        val vm = newViewModelWithHydrationOn(UnconfinedTestDispatcher(testScheduler), "a1", "a2")
        vm.setMode(ArticleListMode.Unread)
        testScheduler.advanceUntilIdle()

        vm.performSwipeAction(vm.row("a1"), ArticleSwipeAction.MarkRead)
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("a1", "a2"), vm.articles.value.map { it.id })
        assertEquals(1L, vm.row("a1").is_read)
    }

    // --- Header-first reader: selectedArticleId / selectedArticleRow / readerContent ---

    /** [newViewModelWithHydrationOn] with [first] already selected and loaded. */
    private fun TestScope.newViewModelShowing(first: String, holding: HoldingDispatcher, vararg ids: String, dbWriteDispatcher: CoroutineDispatcher = Dispatchers.Unconfined): HomeViewModel {
        val vm = newViewModelWithHydrationOn(holding, *ids, dbWriteDispatcher = dbWriteDispatcher)
        vm.selectArticle(vm.row(first))
        testScheduler.advanceUntilIdle()
        assertEquals(first, vm.selectedArticle.value?.id)
        return vm
    }

    private fun HomeViewModel.readerArticleId(): String? = when (val content = readerContent.value) {
        ReaderContent.None -> null
        is ReaderContent.Header -> "header:" + content.row.id
        is ReaderContent.Full -> content.article.id
    }

    /**
     * An ordinary lookup lands well inside the grace period, so the reader goes straight from the
     * previous article to the new one in full — one document load, never a header in between.
     */
    @Test
    fun readerContentStaysFullWhenHydrationBeatsGrace() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelShowing("a1", holding, "a1", "a2")
        val seen = mutableListOf<String?>()
        backgroundScope.launch { vm.readerContent.collect { seen += vm.readerArticleId() } }
        testScheduler.runCurrent()

        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        testScheduler.runCurrent()

        assertEquals("a2", vm.readerArticleId())
        assertTrue(seen.none { it?.startsWith("header:") == true }, "no header in $seen")
        assertEquals("<p>a2</p>", (vm.readerContent.value as ReaderContent.Full).article.content)
    }

    /** A lookup held past the grace period (a write lock) shows the new article's header, then the article. */
    @Test
    fun readerContentShowsHeaderAfterGraceThenFull() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelShowing("a1", holding, "a1", "a2")

        holding.hold()
        vm.selectArticle(vm.row("a2"))
        testScheduler.runCurrent()
        assertEquals("a1", vm.readerArticleId(), "inside the grace period the previous article stays")
        testScheduler.advanceTimeBy(READER_HEADER_FIRST_GRACE_MS - 1)
        assertEquals("a1", vm.readerArticleId())
        testScheduler.advanceTimeBy(2)
        assertEquals("header:a2", vm.readerArticleId())
        assertEquals(1L, (vm.readerContent.value as ReaderContent.Header).row.is_read, "selecting reads it")

        holding.release()
        testScheduler.advanceUntilIdle()

        assertEquals("a2", vm.readerArticleId())
    }

    /**
     * With nothing loaded to keep on screen, the first selection shows its header at once rather
     * than the "no article selected" placeholder, which the toolbar and the list highlight (already
     * on the new selection) would contradict.
     */
    @Test
    fun theFirstSelectionShowsItsHeaderAtOnceWhileItsBodyLoads() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelWithHydrationOn(holding, "a1", "a2")
        assertEquals(ReaderContent.None, vm.readerContent.value)

        holding.hold()
        vm.selectArticle(vm.row("a1"))

        assertEquals("header:a1", vm.readerArticleId(), "no grace period when there is nothing to keep")
        assertEquals("a1", vm.selectedArticleRow.value?.id)
        holding.release()
        testScheduler.advanceUntilIdle()
        assertEquals("a1", vm.readerArticleId())
    }

    @Test
    fun aFirstSelectionFoundTombstonedLeavesTheReaderOnThePlaceholder() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelWithHydrationOn(holding, "a1", "a2")

        holding.hold()
        vm.selectArticle(vm.row("a1"))
        assertEquals("header:a1", vm.readerArticleId())
        driver.stampArticleDeleted("a1", deletedAt = 10L)
        holding.release()
        testScheduler.advanceUntilIdle()

        assertEquals(ReaderContent.None, vm.readerContent.value)
        assertNull(vm.selectedArticleRow.value)
    }

    @Test
    fun headerIsClearedBySelectFilterAndBySupersedingSelection() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelShowing("a1", holding, "a1", "a2", "a3")

        holding.hold()
        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        assertEquals("header:a2", vm.readerArticleId())
        // A newer selection replaces the header at once — with its own, rather than the reader going
        // back to a1 for another grace period while the lookups are still held.
        vm.selectArticle(vm.row("a3"))
        assertEquals("header:a3", vm.readerArticleId())
        assertEquals("a3", vm.selectedArticleRow.value?.id)

        vm.selectFilter(ArticleFilter.Starred)
        assertEquals(ReaderContent.None, vm.readerContent.value)
        assertNull(vm.selectedArticleRow.value)
        testScheduler.advanceUntilIdle()
        assertEquals(ReaderContent.None, vm.readerContent.value, "a grace timer firing later shows nothing")

        holding.release()
        testScheduler.advanceUntilIdle()
        assertEquals(ReaderContent.None, vm.readerContent.value, "the held lookups do not bring anything back")
    }

    /**
     * The list scrolls a selection into view when the user makes one. The cursor handed back to the
     * article before it (the selection's row turned out to be tombstoned) must not count as one:
     * scrolling the list back to that article would move it with nothing asked for.
     */
    @Test
    fun aSelectionFoundTombstonedCountsAsOneRevealRequestNotTwo() = runTest {
        val vm = newViewModelShowing("a1", HoldingDispatcher(), "a1", "a2")
        val afterFirst = vm.selectionRevealRequests.value

        driver.stampArticleDeleted("a2", deletedAt = 10L)
        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()

        // The user's click is the one request; the cursor going back to a1 is not another.
        assertEquals(afterFirst + 1, vm.selectionRevealRequests.value)
        assertEquals("a1", vm.selectedArticleId.value)
    }

    @Test
    fun everySelectionThatMovesToAnotherArticleIsARevealRequest() = runTest {
        val vm = newViewModelShowing("a1", HoldingDispatcher(), "a1", "a2", "a3")
        val start = vm.selectionRevealRequests.value

        vm.selectArticle(vm.row("a2"))
        vm.selectArticle(vm.row("a3"))
        testScheduler.advanceUntilIdle()

        assertEquals(start + 2, vm.selectionRevealRequests.value)
    }

    /**
     * Choosing the article that is already selected (a second click, a right-click) is not a request:
     * the list stays where it is, as it did when it followed the selection's id.
     */
    @Test
    fun selectingTheAlreadySelectedArticleIsNotARevealRequest() = runTest {
        val vm = newViewModelShowing("a1", HoldingDispatcher(), "a1", "a2")
        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        val start = vm.selectionRevealRequests.value

        vm.selectArticle(vm.row("a2"))
        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()

        assertEquals(start, vm.selectionRevealRequests.value)
    }

    @Test
    fun selectingAgainAfterAFilterSwitchClearedTheSelectionIsARevealRequest() = runTest {
        val vm = newViewModelShowing("a1", HoldingDispatcher(), "a1", "a2")
        vm.selectFilter(ArticleFilter.Starred)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        val start = vm.selectionRevealRequests.value

        // The same article as before the switch, but the selection was cleared: this is a new one.
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()

        assertEquals(start + 1, vm.selectionRevealRequests.value)
    }

    @Test
    fun clearingTheSelectionWithAFilterSwitchIsNotARevealRequest() = runTest {
        val vm = newViewModelShowing("a1", HoldingDispatcher(), "a1", "a2")
        val start = vm.selectionRevealRequests.value

        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()

        assertEquals(start, vm.selectionRevealRequests.value)
    }

    @Test
    fun headerIsClearedWhenHydrationFindsTombstone() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelShowing("a1", holding, "a1", "a2")

        holding.hold()
        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        assertEquals("header:a2", vm.readerArticleId())
        driver.stampArticleDeleted("a2", deletedAt = 10L)
        holding.release()
        testScheduler.advanceUntilIdle()

        assertEquals("a1", vm.readerArticleId())
        assertEquals("a1", vm.selectedArticleId.value)
        assertEquals("a1", vm.selectedArticleRow.value?.id)
    }

    @Test
    fun selectedArticleIdUpdatesSynchronously() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelShowing("a1", holding, "a1", "a2")

        holding.hold()
        vm.selectArticle(vm.row("a2"))

        assertEquals("a2", vm.selectedArticleId.value)
        assertEquals("a2", vm.selectedArticleRow.value?.id)
        assertEquals("a1", vm.selectedArticle.value?.id, "the body is still loading")
        holding.release()
        testScheduler.advanceUntilIdle()
        assertEquals("a2", vm.selectedArticleRow.value?.id)
    }

    @Test
    fun selectedArticleRowReflectsStarToggleWhilePending() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelShowing("a1", holding, "a1", "a2")

        holding.hold()
        vm.selectArticle(vm.row("a2"))
        vm.toggleStarSelected()

        assertEquals(1L, vm.selectedArticleRow.value?.is_starred)
        holding.release()
        testScheduler.advanceUntilIdle()
        assertEquals(1L, vm.selectedArticleRow.value?.is_starred)
        assertEquals(1L, vm.selectedArticle.value?.is_starred)
    }

    /**
     * The lookup runs outside the DB-write FIFO, so it can read the row before a star toggled while it
     * was waiting has landed; the toggle must still win in the reader.
     */
    @Test
    fun starToggledWhilePendingSurvivesAStaleHydration() = runTest {
        val holding = HoldingDispatcher()
        val writes = HoldingDispatcher()
        val vm = newViewModelShowing("a1", holding, "a1", "a2", dbWriteDispatcher = writes)

        holding.hold()
        writes.hold()
        vm.selectArticle(vm.row("a2"))
        vm.toggleStarSelected()
        // The lookup reads the row while the star write is still queued behind it.
        holding.release()
        testScheduler.advanceUntilIdle()
        assertEquals(0L, db.articlesQueries.getById("a2").executeAsOne().is_starred, "the write has not landed")

        assertEquals("a2", vm.selectedArticle.value?.id)
        assertEquals(1L, vm.selectedArticle.value?.is_starred)
        assertEquals(1L, vm.selectedArticleRow.value?.is_starred)

        writes.release()
        testScheduler.advanceUntilIdle()
        assertEquals(1L, db.articlesQueries.getById("a2").executeAsOne().is_starred)
        assertEquals(1L, vm.selectedArticle.value?.is_starred)
    }

    @Test
    fun toggleStarSelectedTargetsCursorWhilePending() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelShowing("a1", holding, "a1", "a2")

        holding.hold()
        vm.selectArticle(vm.row("a2"))
        vm.toggleStarSelected()
        vm.toggleStarSelected()
        vm.toggleStarSelected()

        assertEquals(1L, db.articlesQueries.getById("a2").executeAsOne().is_starred)
        assertEquals(0L, db.articlesQueries.getById("a1").executeAsOne().is_starred, "never the previous article")
        holding.release()
        testScheduler.advanceUntilIdle()
        assertEquals(1L, vm.selectedArticle.value?.is_starred)
        assertEquals(0L, db.articlesQueries.getById("a1").executeAsOne().is_starred)
    }

    @Test
    fun selectedFeedNameFollowsTheCursor() = runTest {
        db.insertFeed("f1")
        db.insertFeed("f2")
        db.insertArticle("a1", "f1", publishedAt = 2L, createdAt = 2L, content = "<p>a1</p>")
        db.insertArticle("a2", "f2", publishedAt = 1L, createdAt = 1L, content = "<p>a2</p>")
        val holding = HoldingDispatcher()
        val vm = newViewModel(dispatcher = holding)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()
        assertEquals("Feed f1", vm.selectedFeedName.value)

        holding.hold()
        vm.selectArticle(vm.row("a2"))

        assertEquals("Feed f2", vm.selectedFeedName.value)
        assertNull(vm.selectedFeedFaviconUrl.value)
        holding.release()
        testScheduler.advanceUntilIdle()
        assertEquals("Feed f2", vm.selectedFeedName.value)
    }

    /**
     * A right-click on an unselected row selects it (its `onOpen`) and then runs "Mark as unread"
     * while the selection's body lookup can still be waiting (e.g. out a sync's busy_timeout). The
     * explicit unread must win everywhere: the selection's own read write is enqueued at select
     * time, so it lands before the unread one, and the late hydration must not show it read in the
     * reader.
     */
    @Test
    fun markingUnreadWhileTheSelectionIsStillLoadingWins() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelWithHydrationOn(holding, "a1")
        val row = vm.row("a1")

        holding.hold()
        vm.selectArticle(row)
        testScheduler.advanceUntilIdle()
        vm.setRead(row, read = false)
        holding.release()
        testScheduler.advanceUntilIdle()

        assertEquals(0L, dbIsRead("a1"))
        assertEquals("a1", vm.selectedArticle.value?.id)
        assertEquals(0L, vm.selectedArticle.value?.is_read)
        assertEquals(0L, vm.row("a1").is_read)
    }

    /** Without an explicit intent in between, a held hydration still ends up read everywhere. */
    @Test
    fun aHeldSelectionWithoutAnExplicitIntentEndsUpRead() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelWithHydrationOn(holding, "a1")

        holding.hold()
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()
        holding.release()
        testScheduler.advanceUntilIdle()

        assertEquals(1L, dbIsRead("a1"))
        assertEquals("a1", vm.selectedArticle.value?.id)
        assertEquals(1L, vm.selectedArticle.value?.is_read)
        assertEquals(1L, vm.row("a1").is_read)
    }

    /**
     * An intent made *before* a selection must not override it: selecting the article again after
     * "mark as unread" is a fresh "read", and its writes land read → unread → read.
     */
    @Test
    fun anUnreadIntentMadeBeforeAReselectionDoesNotOverrideIt() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelWithHydrationOn(holding, "a1")
        val row = vm.row("a1")

        holding.hold()
        vm.selectArticle(row)
        vm.setRead(row, read = false)
        vm.selectArticle(row.copy(is_read = 0L))
        testScheduler.advanceUntilIdle()
        holding.release()
        testScheduler.advanceUntilIdle()

        assertEquals(1L, dbIsRead("a1"))
        assertEquals(1L, vm.selectedArticle.value?.is_read)
        assertEquals(1L, vm.row("a1").is_read)
    }

    /**
     * Two selections of the same article, the older one's lookup finishing last: the reader must
     * keep the newer one's result. Here the older selection saw a later "mark as unread" that the
     * newer one supersedes, so letting it through would show the article unread while the DB says
     * read.
     */
    @Test
    fun anOlderSelectionOfTheSameArticleFinishingLastDoesNotOverwriteTheReader() = runTest {
        val parking = ParkingDispatcher()
        val vm = newViewModelWithHydrationOn(parking, "a1")
        val row = vm.row("a1")

        parking.hold()
        vm.selectArticle(row)
        val older = parking.parkLast()
        vm.setRead(row, read = false)
        vm.selectArticle(row.copy(is_read = 0L))
        val newer = parking.parkLast()
        settle(parking)
        parking.run(newer)
        settle(parking)
        parking.run(older)
        settle(parking)
        parking.release()
        testScheduler.advanceUntilIdle()

        assertEquals(1L, dbIsRead("a1"))
        assertEquals("a1", vm.selectedArticle.value?.id)
        assertEquals(1L, vm.selectedArticle.value?.is_read)
    }

    /**
     * Two selections of different articles whose lookups finish in the opposite order (the first
     * one's body is slower to load): once the newer selection is on screen, the older lookup
     * landing late must neither replace it nor touch the toolbar's row.
     */
    @Test
    fun aSlowerEarlierSelectionFinishingAfterTheNewerOneDoesNotReplaceIt() = runTest {
        val parking = ParkingDispatcher()
        val vm = newViewModelWithHydrationOn(parking, "a1", "a2")

        parking.hold()
        vm.selectArticle(vm.row("a1"))
        val older = parking.parkLast()
        vm.selectArticle(vm.row("a2"))
        val newer = parking.parkLast()
        // The newer lookup lands inside the grace period, before the older one.
        parking.run(newer)
        testScheduler.runCurrent()
        assertEquals("a2", vm.readerArticleId())
        parking.run(older)
        settle(parking)
        parking.release()
        testScheduler.advanceUntilIdle()

        assertEquals("a2", vm.readerArticleId())
        assertEquals("a2", vm.selectedArticleId.value)
        assertEquals("a2", vm.selectedArticleRow.value?.id)
    }

    /**
     * [aSlowerEarlierSelectionFinishingAfterTheNewerOneDoesNotReplaceIt] with both lookups held past
     * the grace period, so the newer selection's header is shown first: the older lookup landing
     * after the newer one's body must not replace it either.
     */
    @Test
    fun aSlowerEarlierSelectionLandingAfterTheNewerOnesHeaderAndBodyDoesNotReplaceIt() = runTest {
        val parking = ParkingDispatcher()
        val vm = newViewModelWithHydrationOn(parking, "a1", "a2")

        parking.hold()
        vm.selectArticle(vm.row("a1"))
        val older = parking.parkLast()
        vm.selectArticle(vm.row("a2"))
        val newer = parking.parkLast()
        settle(parking)
        assertEquals("header:a2", vm.readerArticleId())
        parking.run(newer)
        settle(parking)
        assertEquals("a2", vm.readerArticleId())
        parking.run(older)
        settle(parking)
        parking.release()
        testScheduler.advanceUntilIdle()

        assertEquals("a2", vm.readerArticleId())
        assertEquals("a2", vm.selectedArticleId.value)
        assertEquals("a2", vm.selectedArticleRow.value?.id)
    }

    /**
     * A body lookup that fails inside the grace period (its connection waited out the whole
     * busy_timeout) must not leave the previous article in the reader under the new selection: the
     * reader shows the new selection's header, matching the list and the toolbar, and the failure is
     * not thrown out of the ViewModel (where it would end the app on Android and Apple).
     */
    @Test
    fun aBodyLookupThatFailsShowsTheNewSelectionsHeaderNotThePreviousArticle() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelShowing("a1", holding, "a1", "a2")

        lookups.failGetById = true
        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        lookups.failGetById = false

        assertEquals("header:a2", vm.readerArticleId())
        assertEquals("a2", vm.selectedArticleId.value)
        assertEquals("a2", vm.selectedArticleRow.value?.id)
    }

    /** [aBodyLookupThatFailsShowsTheNewSelectionsHeaderNotThePreviousArticle] after the grace period. */
    @Test
    fun aBodyLookupThatFailsAfterTheGracePeriodKeepsTheNewSelectionsHeader() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelShowing("a1", holding, "a1", "a2")

        holding.hold()
        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceTimeBy(READER_HEADER_FIRST_GRACE_MS + 1)
        assertEquals("header:a2", vm.readerArticleId())
        lookups.failGetById = true
        holding.release()
        testScheduler.advanceUntilIdle()
        lookups.failGetById = false

        assertEquals("header:a2", vm.readerArticleId())
        assertEquals("a2", vm.selectedArticleId.value)
        assertEquals("a2", vm.selectedArticleRow.value?.id)
    }

    /**
     * A selection whose body lookup failed is still the one the list, the toolbar and the reader show,
     * so it is the one the next launch restores — not the article selected before it.
     */
    @Test
    fun aBodyLookupThatFailsStillPersistsTheNewSelectionForTheNextLaunch() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelShowing("a1", holding, "a1", "a2")
        assertEquals("a1", LocalSettingsStore(dirOverride = dir).load().lastArticleId)

        lookups.failGetById = true
        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        lookups.failGetById = false

        // A successful lookup persists a2 as well, so check this went through the failure path.
        assertEquals("header:a2", vm.readerArticleId())
        assertEquals("a2", LocalSettingsStore(dirOverride = dir).load().lastArticleId)
    }

    /** Choosing the article again after a failed lookup loads its body. */
    @Test
    fun choosingTheArticleAgainAfterAFailedLookupLoadsItsBody() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelShowing("a1", holding, "a1", "a2")

        lookups.failGetById = true
        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        lookups.failGetById = false
        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()

        assertEquals("a2", vm.readerArticleId())
    }

    /** Whether [HomeViewModel.readerContent]'s header still waits for its body, or `null` for no header. */
    private fun HomeViewModel.headerBodyPending(): Boolean? = (readerContent.value as? ReaderContent.Header)?.bodyPending

    /**
     * A failed body lookup leaves the header standing in for the body, no longer pending — so the
     * reader's loading indicator goes rather than spinning for a body that is not coming. Choosing the
     * article again makes it pending again while the retry runs, until the body lands.
     */
    @Test
    fun aFailedBodyLookupLeavesAHeaderNoLongerPendingUntilChosenAgain() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelShowing("a1", holding, "a1", "a2")

        lookups.failGetById = true
        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        lookups.failGetById = false
        assertEquals("header:a2", vm.readerArticleId())
        assertEquals(false, vm.headerBodyPending())

        holding.hold()
        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        assertEquals("header:a2", vm.readerArticleId())
        assertEquals(true, vm.headerBodyPending(), "the retry is on its way")

        holding.release()
        testScheduler.advanceUntilIdle()
        assertEquals("a2", vm.readerArticleId())
    }

    /** A header whose lookup is merely slow (not failed) still waits for its body. */
    @Test
    fun aSlowBodyLookupShowsAHeaderStillPending() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelShowing("a1", holding, "a1", "a2")

        holding.hold()
        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        assertEquals("header:a2", vm.readerArticleId())
        assertEquals(true, vm.headerBodyPending())
        holding.release()
        testScheduler.advanceUntilIdle()
    }

    /** A filter switch forgets the failure along with the selection: a later header waits for its body. */
    @Test
    fun aFilterSwitchForgetsAFailedBodyLookup() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelShowing("a1", holding, "a1", "a2")

        lookups.failGetById = true
        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        lookups.failGetById = false
        assertEquals(false, vm.headerBodyPending())

        vm.selectFilter(ArticleFilter.Starred)
        assertEquals(ReaderContent.None, vm.readerContent.value)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        holding.hold()
        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        assertEquals("header:a2", vm.readerArticleId())
        assertEquals(true, vm.headerBodyPending())
        holding.release()
        testScheduler.advanceUntilIdle()
    }

    /**
     * The reader's own "mark as unread" ([HomeViewModel.toggleReadSelected] on a read article) made while a
     * re-selection of the displayed article is still loading wins, just like [HomeViewModel.setRead].
     */
    @Test
    fun toggleReadSelectedToUnreadWhileAReselectionIsStillLoadingWins() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelWithHydrationOn(holding, "a1")
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()

        holding.hold()
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()
        vm.toggleReadSelected()
        holding.release()
        testScheduler.advanceUntilIdle()

        assertEquals(0L, dbIsRead("a1"))
        assertEquals(0L, vm.selectedArticle.value?.is_read)
        assertEquals(0L, vm.row("a1").is_read)
    }

    /**
     * "Mark all read" after a "mark as unread" on a still-loading selection is the newest intent: the
     * reader must end up read like the DB, not keep the earlier unread.
     */
    @Test
    fun markAllReadAfterAnUnreadIntentOnALoadingSelectionWins() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelWithHydrationOn(holding, "a1", "a2")
        val row = vm.row("a1")

        holding.hold()
        vm.selectArticle(row)
        vm.setRead(row, read = false)
        vm.markAllRead()
        testScheduler.advanceUntilIdle()
        holding.release()
        testScheduler.advanceUntilIdle()

        assertEquals(1L, dbIsRead("a1"))
        assertEquals("a1", vm.selectedArticle.value?.id)
        assertEquals(1L, vm.selectedArticle.value?.is_read)
    }

    /**
     * Under unread-only, the selection's read write can commit while its body lookup is still
     * waiting. The row must stay in the list (read) through that window, not vanish until the
     * hydration catches up.
     */
    @Test
    fun unreadOnlyKeepsASelectedRowWhoseReadWriteLandedBeforeItsHydration() = runTest {
        val parking = ParkingDispatcher()
        val vm = newViewModelWithHydrationOn(parking, "a1", "a2")
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()

        parking.hold()
        vm.selectArticle(vm.row("a1"))
        val hydration = parking.parkLast()
        settle(parking)

        assertEquals(1L, dbIsRead("a1"))
        assertEquals(1L, vm.row("a1").is_read)

        parking.run(hydration)
        parking.release()
        testScheduler.advanceUntilIdle()

        assertEquals(1L, vm.row("a1").is_read)
        assertEquals("a1", vm.selectedArticle.value?.id)
    }

    /** Pumps [parking]'s queued (non-parked) blocks and the test scheduler until both are idle. */
    private fun TestScope.settle(parking: ParkingDispatcher) {
        do {
            parking.drain()
            testScheduler.advanceUntilIdle()
        } while (parking.hasQueued())
    }

    @Test
    fun selectNextAndSelectPreviousMoveThroughListAndStopAtEnds() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 1L, publishedAt = 3L, createdAt = 3L)
        db.insertArticle("a2", "f1", isRead = 1L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a3", "f1", isRead = 1L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()

        // Newest first ordering: a1, a2, a3.
        assertEquals(listOf("a1", "a2", "a3"), vm.articles.value.map { it.id })

        // selectedArticle only catches up once the body has loaded, so each step is pumped before
        // it is asserted. The cursor that drives the stepping itself is synchronous — see
        // [selectNextStepsOneRowPerCallWithoutWaitingForTheBodyToLoad].
        // No selection yet: selectNext should select the first item.
        vm.selectNext()
        testScheduler.advanceUntilIdle()
        assertEquals("a1", vm.selectedArticle.value?.id)

        vm.selectNext()
        testScheduler.advanceUntilIdle()
        assertEquals("a2", vm.selectedArticle.value?.id)

        vm.selectNext()
        testScheduler.advanceUntilIdle()
        assertEquals("a3", vm.selectedArticle.value?.id)

        // Stop at the last item.
        vm.selectNext()
        testScheduler.advanceUntilIdle()
        assertEquals("a3", vm.selectedArticle.value?.id)

        vm.selectPrevious()
        testScheduler.advanceUntilIdle()
        assertEquals("a2", vm.selectedArticle.value?.id)

        vm.selectPrevious()
        testScheduler.advanceUntilIdle()
        assertEquals("a1", vm.selectedArticle.value?.id)

        // Stop at the first item.
        vm.selectPrevious()
        testScheduler.advanceUntilIdle()
        assertEquals("a1", vm.selectedArticle.value?.id)
    }

    @Test
    fun selectNextAtTheLastArticleDoesNotReMarkItRead() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 1L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        vm.selectArticle(vm.articles.value.first { it.id == "a2" })
        testScheduler.advanceUntilIdle()
        vm.toggleReadSelected()
        testScheduler.advanceUntilIdle()
        assertEquals(0L, db.articlesQueries.getById("a2").executeAsOne().is_read)

        // J at the last article is a no-op, like a swipe: the article stays unread.
        vm.selectNext()
        testScheduler.advanceUntilIdle()

        assertEquals("a2", vm.selectedArticle.value?.id)
        assertEquals(0L, db.articlesQueries.getById("a2").executeAsOne().is_read)
        assertEquals(0L, vm.selectedArticle.value?.is_read)
    }

    @Test
    fun selectPreviousAtTheFirstArticleDoesNotReMarkItRead() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = 1L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        vm.selectArticle(vm.articles.value.first { it.id == "a1" })
        testScheduler.advanceUntilIdle()
        vm.toggleReadSelected()
        testScheduler.advanceUntilIdle()
        assertEquals(0L, db.articlesQueries.getById("a1").executeAsOne().is_read)

        vm.selectPrevious()
        testScheduler.advanceUntilIdle()

        assertEquals("a1", vm.selectedArticle.value?.id)
        assertEquals(0L, db.articlesQueries.getById("a1").executeAsOne().is_read)
        assertEquals(0L, vm.selectedArticle.value?.is_read)
    }

    @Test
    fun moveSelectionNeverSelectsWhereCanSelectReportsFalse() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 1L, publishedAt = 3L, createdAt = 3L)
        db.insertArticle("a2", "f1", isRead = 1L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a3", "f1", isRead = 1L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()

        // Walk the whole list in both directions: whenever canSelectNext/canSelectPrevious says
        // false, the matching keyboard step must leave the selection exactly where it was (and
        // whenever it says true, the step must move) — keyboard and swipe agree at every row.
        for (id in listOf("a1", "a2", "a3")) {
            for (forward in listOf(true, false)) {
                vm.selectArticle(vm.articles.value.first { it.id == id })
                testScheduler.advanceUntilIdle()
                val can = if (forward) vm.canSelectNext() else vm.canSelectPrevious()

                if (forward) vm.selectNext() else vm.selectPrevious()
                testScheduler.advanceUntilIdle()

                val moved = vm.selectedArticle.value?.id != id
                assertEquals(can, moved, "row $id, forward=$forward")
            }
        }
    }

    @Test
    fun canSelectNextAndCanSelectPreviousReflectPositionAndClampAtEnds() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 1L, publishedAt = 3L, createdAt = 3L)
        db.insertArticle("a2", "f1", isRead = 1L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a3", "f1", isRead = 1L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()

        // No selection yet: the reader has nothing on screen to swipe away from.
        assertFalse(vm.canSelectNext())
        assertFalse(vm.canSelectPrevious())

        vm.selectArticle(vm.articles.value.first { it.id == "a1" })
        testScheduler.advanceUntilIdle()
        // First article: nothing to move back to.
        assertTrue(vm.canSelectNext())
        assertFalse(vm.canSelectPrevious())

        vm.selectNext()
        testScheduler.advanceUntilIdle()
        // Middle article: both directions available.
        assertTrue(vm.canSelectNext())
        assertTrue(vm.canSelectPrevious())

        vm.selectNext()
        testScheduler.advanceUntilIdle()
        // Last article: nothing further to move to.
        assertFalse(vm.canSelectNext())
        assertTrue(vm.canSelectPrevious())
    }

    @Test
    fun canSelectNextAndCanSelectPreviousAreFalseForAnEmptyList() = runTest {
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()

        assertFalse(vm.canSelectNext())
        assertFalse(vm.canSelectPrevious())
    }

    @Test
    fun canSelectNextAndCanSelectPreviousReflectPositionWithinSearchResults() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Kotlin One", content = "kotlin content", isRead = 1L)
        db.insertArticle("a2", "f1", title = "Kotlin Two", content = "kotlin content", isRead = 1L)
        ftsManagerIndexed(driver)
        val vm = newViewModel()
        subscribeAll(vm)

        vm.setSearchBarVisible(true)
        vm.setSearchQuery("Kotlin")
        advanceForSearchDebounce()
        val results = vm.searchResults.value.map { it.article }
        assertEquals(2, results.size)

        vm.selectArticle(results[0])
        testScheduler.advanceUntilIdle()
        assertTrue(vm.canSelectNext())
        assertFalse(vm.canSelectPrevious())
    }

    @Test
    fun selectingUnreadArticleWhileUnreadOnlyKeepsItPinnedInList() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("a1", "a2"), vm.articles.value.map { it.id })

        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        testScheduler.advanceUntilIdle()

        // a1 is now read but stays visible in the unread-only list because it's pinned.
        assertEquals(listOf("a1", "a2"), vm.articles.value.map { it.id })
    }

    @Test
    fun enablingUnreadOnlyHidesReadArticlesExceptTheCurrentSelection() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 3L, createdAt = 3L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a3", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()

        // Read through all three articles while unread-only is off.
        vm.selectArticle(db.articlesQueries.getById("a1").executeAsOne().toListRow())
        vm.selectArticle(db.articlesQueries.getById("a2").executeAsOne().toListRow())
        vm.selectArticle(db.articlesQueries.getById("a3").executeAsOne().toListRow())
        testScheduler.advanceUntilIdle()

        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()

        // Only the currently-selected article (a3) stays visible; a1/a2 are read and not selected.
        assertEquals(listOf("a3"), vm.articles.value.map { it.id })
    }

    @Test
    fun selectFilterClearsPinnedReadStatesAndSelection() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Feed("f1"))
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()
        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("a1"), vm.articles.value.map { it.id })

        // A genuine filter change (Feed("f1") -> All) clears pin/selection.
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()

        assertNull(vm.selectedArticle.value)
        // a1 is now read and no longer pinned, so it drops out of the unread-only list.
        assertTrue(vm.articles.value.isEmpty())
    }

    @Test
    fun selectFilterOnSameFilterKeepsPinnedReadStatesAndSelection() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Feed("f1"))
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()
        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("a1"), vm.articles.value.map { it.id })

        // Re-clicking the already-selected feed must not hide the just-read selected article.
        vm.selectFilter(ArticleFilter.Feed("f1"))
        testScheduler.advanceUntilIdle()

        assertEquals("a1", vm.selectedArticle.value?.id)
        assertEquals(listOf("a1"), vm.articles.value.map { it.id })
    }

    @Test
    fun selectFilterOnSameFilterStillMovesTheSelectedRowInstance() = runTest {
        // Clicking the tag-nested copy of a feed already selected under its folder must move the
        // primary highlight to that row without disturbing the loaded article/pin state (the
        // filter itself is unchanged, so none of selectFilter's reset side effects may fire).
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Feed("f1"))
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()
        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        testScheduler.advanceUntilIdle()
        assertEquals(FeedListRowSelection.FeedInFolderGroup("f1"), vm.selectedRowInstance.value)

        vm.selectFilter(ArticleFilter.Feed("f1"), FeedListRowSelection.FeedInTag("f1", "t1"))
        testScheduler.advanceUntilIdle()

        assertEquals(FeedListRowSelection.FeedInTag("f1", "t1"), vm.selectedRowInstance.value)
        assertEquals(ArticleFilter.Feed("f1"), vm.filter.value)
        assertEquals("a1", vm.selectedArticle.value?.id)
        assertEquals(listOf("a1"), vm.articles.value.map { it.id })
    }

    @Test
    fun selectFilterWithoutAnInstanceFallsBackToTheCanonicalRow() = runTest {
        // The ~40 call sites that pass only a filter (search jump, notification action, menus) must
        // land on the folder-group row, not keep a stale tag-nested instance.
        db.insertFeed("f1")
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Feed("f1"), FeedListRowSelection.FeedInTag("f1", "t1"))
        testScheduler.advanceUntilIdle()

        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()
        assertEquals(FeedListRowSelection.Starred, vm.selectedRowInstance.value)

        vm.selectFilter(ArticleFilter.Feed("f1"))
        testScheduler.advanceUntilIdle()
        assertEquals(FeedListRowSelection.FeedInFolderGroup("f1"), vm.selectedRowInstance.value)

        // Same-filter early-return path: selecting a tag-nested instance while its filter is
        // already active, then re-selecting the bare filter, must demote it too.
        vm.selectFilter(ArticleFilter.Feed("f1"), FeedListRowSelection.FeedInTag("f1", "t1"))
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Feed("f1"))
        testScheduler.advanceUntilIdle()
        assertEquals(FeedListRowSelection.FeedInFolderGroup("f1"), vm.selectedRowInstance.value)
    }

    /**
     * Shared setup for the unread-pin tests below: feed f1 with a1 (newer, unread) and a2 (older,
     * [a2IsRead]), the All filter with unread-only set to [unreadOnly], and a1 selected — so a1 ends up
     * read, its read pin's write landed.
     */
    private fun TestScope.viewModelWithA1Selected(
        unreadOnly: Boolean,
        a2IsRead: Long = 0L,
        writes: CoroutineDispatcher = Dispatchers.Unconfined,
    ): HomeViewModel {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = a2IsRead, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel(dbWriteDispatcher = writes)
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        vm.setUnreadOnly(unreadOnly)
        testScheduler.advanceUntilIdle()
        vm.selectArticle(listRow("a1"))
        testScheduler.advanceUntilIdle()
        assertEquals(1L, dbIsRead("a1"))
        return vm
    }

    /**
     * Shared setup for the Starred unread-pin tests below: feed f1 with a1 (newer, unread) and a2
     * (older, read), both starred, under the Starred filter with unread-only set to [unreadOnly].
     */
    private fun TestScope.starredViewModel(
        unreadOnly: Boolean,
        writes: CoroutineDispatcher = Dispatchers.Unconfined,
    ): HomeViewModel {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, isStarred = 1L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = 1L, isStarred = 1L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel(dbWriteDispatcher = writes)
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Starred)
        vm.setUnreadOnly(unreadOnly)
        testScheduler.advanceUntilIdle()
        return vm
    }

    private fun HomeViewModel.pagerRow(id: String) = pagerArticles.value.single { it.id == id }

    /** The article's current DB row as a list row — e.g. one an unread-only list is not showing. */
    private fun listRow(id: String) = db.articlesQueries.getById(id).executeAsOne().toListRow()

    /** Simulates another device's sync propagating a "mark read"; the write also ticks reconcile. */
    private fun markReadExternally(id: String) {
        db.articlesQueries.updateReadStatus(
            is_read = 1L, read_at = EXTERNAL_WRITE_AT, updated_at = EXTERNAL_WRITE_AT, id = id,
        )
    }

    /** Simulates another device's sync propagating a "mark unread"; the write also ticks reconcile. */
    private fun markUnreadExternally(id: String) {
        db.articlesQueries.updateReadStatus(
            is_read = 0L, read_at = EXTERNAL_WRITE_AT, updated_at = EXTERNAL_WRITE_AT, id = id,
        )
    }

    /** Simulates another device's sync propagating an unstar; the write also ticks reconcile. */
    private fun unstarExternally(id: String) {
        db.articlesQueries.updateStarStatus(
            is_starred = 0L, starred_at = EXTERNAL_WRITE_AT, updated_at = EXTERNAL_WRITE_AT, id = id,
        )
    }

    /**
     * While a newer selection is still loading its body, the reconcile must treat *it* (the cursor) as
     * the selection, as the re-trim does: its unread pin read externally is refreshed, not dropped, so
     * the article being opened does not leave the unread-only list.
     */
    @Test
    fun reconcileTreatsASelectionStillLoadingAsTheSelection() = runTest {
        val parking = ParkingDispatcher()
        val vm = newViewModelWithHydrationOn(parking, "a1", "a2")
        vm.setUnreadOnly(true)
        settle(parking)
        vm.selectArticle(vm.row("a1"))
        settle(parking)

        parking.hold()
        vm.selectArticle(vm.row("a2"))
        val hydration = parking.parkLast()
        settle(parking)
        vm.toggleRead(vm.row("a2"))
        settle(parking)
        assertEquals(0L, dbIsRead("a2"))
        assertEquals("a1", vm.selectedArticle.value?.id)

        markReadExternally("a2")
        settle(parking)

        assertEquals(1L, vm.row("a2").is_read)
        parking.run(hydration)
        parking.release()
        testScheduler.advanceUntilIdle()
        assertEquals("a2", vm.selectedArticle.value?.id)
        assertEquals(1L, vm.row("a2").is_read)
    }

    /**
     * A re-trim that runs while a reconcile pass waits on its flags read must compose with it: the
     * selection's existing pin is kept as the same instance, so the reconcile still judges it (and
     * refreshes it to the externally changed value) instead of mistaking a re-created copy for a fresh
     * user write — which left the row read while the selection showed unread.
     */
    @Test
    fun reTrimDuringAReconcileKeepsTheSelectionsRowAndToolbarInAgreement() = runTest {
        val writes = ParkingDispatcher()
        val vm = viewModelWithA1Selected(unreadOnly = false, writes = writes)
        // A read pin the re-trim will drop, so the re-trimmed map differs from the current one (an equal
        // map would leave the StateFlow, and with it a1's pin instance, untouched).
        vm.toggleRead(vm.row("a2"))
        testScheduler.advanceUntilIdle()

        writes.hold()
        // Another device's sync propagates a "mark unread" of the selection; the reconcile it starts
        // snapshots a1's read pin and waits on its flags read.
        markUnreadExternally("a1")
        testScheduler.advanceUntilIdle()
        assertTrue(writes.hasQueued())
        vm.setUnreadOnly(true)
        writes.release()
        testScheduler.advanceUntilIdle()

        assertEquals(0L, vm.selectedArticle.value?.is_read)
        assertEquals(0L, vm.row("a1").is_read)
    }

    /**
     * A row kept on screen only by its read pin (its feed moved out of the folder being viewed) is
     * drawn from that pin, so starring it must update the pin too — or the row stays unstarred while
     * the reader shows it starred.
     */
    @Test
    fun starringASelectionKeptOnlyByItsReadPinStarsItsRow() = runTest {
        db.insertFolder("d1", "Folder")
        db.insertFeed("f1", folderId = "d1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Folder("d1"))
        testScheduler.advanceUntilIdle()
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()
        vm.moveFeed("f1", null)
        testScheduler.advanceUntilIdle()
        // Out of the folder's query, kept by the read pin.
        assertEquals(listOf("a1"), vm.articles.value.map { it.id })

        vm.toggleStarSelected()
        testScheduler.advanceUntilIdle()

        assertEquals(1L, vm.selectedArticle.value?.is_starred)
        assertEquals(1L, vm.row("a1").is_starred)
    }

    /**
     * An unread pin only corrects a row the raw query still returns; it never re-adds one. An article
     * marked unread under Starred and then unstarred elsewhere must leave the Starred list rather than
     * linger as a row that is neither starred nor in the filter.
     */
    @Test
    fun anUnreadPinDoesNotKeepARowTheFilterNoLongerReturns() = runTest {
        val vm = starredViewModel(unreadOnly = false)
        vm.toggleRead(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        assertEquals(0L, dbIsRead("a2"))

        unstarExternally("a2")
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("a1"), vm.articles.value.map { it.id })
    }

    /**
     * Regression guard for the reader reloading every page on "mark as unread": under unread-only the
     * row must stay in `articles` / `pagerArticles` (as unread) while the unread write is still in flight,
     * i.e. while the raw query still reports the row as read. Dropping the pin there would collapse the
     * pager to the selected article and rebuild all of its pages.
     */
    @Test
    fun markingTheSelectionUnreadUnderUnreadOnlyKeepsItListedWhileTheWriteIsInFlight() = runTest {
        val writes = ParkingDispatcher()
        val vm = viewModelWithA1Selected(unreadOnly = true, writes = writes)

        writes.hold()
        vm.toggleReadSelected()
        testScheduler.advanceUntilIdle()

        // The unread write has not landed: the DB (and so the raw query) still says read.
        assertTrue(writes.hasQueued())
        assertEquals(1L, dbIsRead("a1"))
        assertEquals(0L, vm.row("a1").is_read)
        assertEquals(0L, vm.pagerRow("a1").is_read)

        writes.release()
        testScheduler.advanceUntilIdle()

        assertEquals(0L, dbIsRead("a1"))
        assertEquals(0L, vm.row("a1").is_read)
        assertEquals(0L, vm.pagerRow("a1").is_read)
    }

    /** Rapid read -> unread -> read -> unread toggles with no write landing in between never drop the row. */
    @Test
    fun rapidReadUnreadTogglingUnderUnreadOnlyNeverDropsTheSelectionFromTheList() = runTest {
        val writes = ParkingDispatcher()
        val vm = viewModelWithA1Selected(unreadOnly = true, writes = writes)

        writes.hold()
        // After the selection's read: unread, read, unread. Each step shows the latest intent at once.
        val expectedIsRead = listOf(0L, 1L, 0L)
        for (expected in expectedIsRead) {
            vm.toggleReadSelected()
            testScheduler.advanceUntilIdle()
            assertEquals(expected, vm.row("a1").is_read)
            assertEquals(expected, vm.pagerRow("a1").is_read)
        }

        writes.release()
        testScheduler.advanceUntilIdle()

        assertEquals(0L, dbIsRead("a1"))
        assertEquals(0L, vm.row("a1").is_read)
        assertEquals(0L, vm.selectedArticle.value?.is_read)
    }

    /**
     * An unselected row's unread pin is dropped by reconcile once another device (or anything else)
     * reads the article: the list must then follow the DB (read) instead of showing the stale unread
     * pin forever. (The selection's own pin is refreshed instead — see the test after next.)
     */
    @Test
    fun unreadPinnedArticleReadExternallyIsDroppedByReconcileAndShowsAsRead() = runTest {
        val vm = viewModelWithA1Selected(unreadOnly = false)
        // a2 ends up with a landed unread pin: read, then unread again.
        vm.toggleRead(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        vm.toggleRead(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        // The unread pin is in force and agrees with the DB.
        assertEquals(0L, dbIsRead("a2"))
        assertEquals(0L, vm.row("a2").is_read)

        markReadExternally("a2")
        testScheduler.advanceUntilIdle()

        assertEquals(1L, vm.row("a2").is_read)
    }

    /**
     * A pin replaced while a reconcile pass is waiting on its DB read is a write that read knows nothing
     * about, so the pass must not drop it — even though the flags it read disagree with the pin the
     * snapshot held. Uses a row other than the selection, so the selection's own refresh-on-mismatch rule
     * cannot keep it either.
     */
    @Test
    fun reconcileKeepsAPinReplacedAfterItsSnapshot() = runTest {
        val writes = ParkingDispatcher()
        val vm = viewModelWithA1Selected(unreadOnly = true, writes = writes)
        // a2 ends up with a landed unread pin: read, then unread again.
        vm.toggleRead(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        vm.toggleRead(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        assertEquals(0L, dbIsRead("a2"))

        writes.hold()
        // The external "mark read" starts a reconcile that snapshots a2's unread pin and queues its flags
        // read, which will see a2 as read.
        markReadExternally("a2")
        testScheduler.advanceUntilIdle()
        assertTrue(writes.hasQueued())
        // The user re-reads a2 after that snapshot: its pin is replaced (read), and its write queues
        // behind the reconcile's flags read.
        vm.toggleRead(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        assertEquals(1L, vm.row("a2").is_read)

        writes.release()
        testScheduler.advanceUntilIdle()

        // The flags (read) disagreed with the snapshot's pin (unread), but the replaced read pin is kept,
        // so a2 stays listed under unread-only.
        assertEquals(1L, dbIsRead("a2"))
        assertEquals(1L, vm.row("a2").is_read)
    }

    /**
     * The selection's unread pin read externally (another device's sync) is refreshed to read rather
     * than dropped: under unread-only a dropped pin would take the open article out of the list and the
     * reader's pager, just as a "mark as unread" write in flight once did.
     */
    @Test
    fun selectionsUnreadPinReadExternallyUnderUnreadOnlyIsRefreshedAndKeepsItListed() = runTest {
        val vm = viewModelWithA1Selected(unreadOnly = true)
        vm.toggleReadSelected()
        testScheduler.advanceUntilIdle()
        assertEquals(0L, dbIsRead("a1"))

        markReadExternally("a1")
        testScheduler.advanceUntilIdle()

        assertEquals(1L, vm.row("a1").is_read)
        assertEquals(1L, vm.pagerRow("a1").is_read)
        assertEquals(1L, vm.selectedArticle.value?.is_read)
    }

    /**
     * A re-trim keeps every unread pin, not just the selection's: a row other than the selection marked
     * unread must not drop out of the new unread-only list while its write is still in flight.
     */
    @Test
    fun turningUnreadOnlyOnKeepsAnUnselectedRowsUnreadPinWhileItsWriteIsInFlight() = runTest {
        val writes = ParkingDispatcher()
        val vm = viewModelWithA1Selected(unreadOnly = false, a2IsRead = 1L, writes = writes)

        writes.hold()
        vm.toggleRead(vm.row("a2"))
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()

        // The unread write has not landed: the DB (and so the raw query) still says read.
        assertEquals(1L, dbIsRead("a2"))
        assertEquals(0L, vm.row("a2").is_read)

        writes.release()
        testScheduler.advanceUntilIdle()

        assertEquals(0L, dbIsRead("a2"))
        assertEquals(0L, vm.row("a2").is_read)
    }

    /**
     * Turning unread-only on re-trims the read-state pin; the selection's unread pin, whose "mark as
     * unread" write is still in flight, must survive it, or the row drops out of the new unread-only
     * list (the raw query still says read) and the reader's pager rebuilds every page.
     */
    @Test
    fun turningUnreadOnlyOnKeepsTheSelectionsUnreadPinWhileItsWriteIsInFlight() = runTest {
        val writes = ParkingDispatcher()
        val vm = viewModelWithA1Selected(unreadOnly = false, writes = writes)

        writes.hold()
        vm.toggleReadSelected()
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()

        // The unread write has not landed: the DB (and so the raw query) still says read.
        assertTrue(writes.hasQueued())
        assertEquals(1L, dbIsRead("a1"))
        assertEquals(0L, vm.row("a1").is_read)
        assertEquals(0L, vm.pagerRow("a1").is_read)

        writes.release()
        testScheduler.advanceUntilIdle()

        assertEquals(0L, dbIsRead("a1"))
        assertEquals(0L, vm.row("a1").is_read)
        assertEquals(0L, vm.pagerRow("a1").is_read)
    }

    @Test
    fun toggleReadSelectedOnAReadArticlePinsItUnreadAndUpdatesSelectedState() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()
        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        testScheduler.advanceUntilIdle()

        vm.toggleReadSelected()
        testScheduler.advanceUntilIdle()

        assertEquals(0L, db.articlesQueries.getById("a1").executeAsOne().is_read)
        assertEquals(0L, vm.selectedArticle.value?.is_read)
        // Pinned unread (never removed), and unread in the DB too, so it stays visible as unread.
        assertEquals(listOf("a1"), vm.articles.value.map { it.id })
        assertEquals(0L, vm.row("a1").is_read)
    }

    /** hideRead drops the read pins other than the selection's, but keeps an unread pin whose write is in flight. */
    @Test
    fun hideReadKeepsAnUnreadPinWhileItsWriteIsInFlight() = runTest {
        val writes = ParkingDispatcher()
        val vm = viewModelWithA1Selected(unreadOnly = true, writes = writes)
        db.insertArticle("a3", "f1", isRead = 1L, publishedAt = 0L, createdAt = 0L)
        // a2 read: a hideable row other than the selection.
        vm.toggleRead(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        assertTrue(vm.canHideRead.value)

        writes.hold()
        vm.toggleRead(listRow("a3"))
        vm.hideRead()
        testScheduler.advanceUntilIdle()

        // The unread write has not landed: the DB (and so the raw query) still says read.
        assertEquals(1L, dbIsRead("a3"))
        assertEquals(listOf("a1", "a3"), vm.articles.value.map { it.id })
        assertEquals(0L, vm.row("a3").is_read)

        writes.release()
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("a1", "a3"), vm.articles.value.map { it.id })
        assertEquals(0L, vm.row("a3").is_read)
    }

    /** Under Starred, a row just marked unread whose write is still in flight is read again, not left unread. */
    @Test
    fun markAllReadUnderStarredMarksARowJustMarkedUnreadBeforeItsWriteLands() = runTest {
        val writes = ParkingDispatcher()
        val vm = starredViewModel(unreadOnly = true, writes = writes)
        vm.selectArticle(listRow("a1"))
        testScheduler.advanceUntilIdle()

        writes.hold()
        vm.toggleRead(listRow("a2"))
        vm.markAllRead()
        testScheduler.advanceUntilIdle()
        writes.release()
        testScheduler.advanceUntilIdle()

        assertEquals(1L, dbIsRead("a2"))
        assertTrue(vm.articles.value.none { it.id == "a2" && it.is_read == 0L })
    }

    @Test
    fun markAllReadUnderStarredMarksAnArticleUnstarredThereToo() = runTest {
        val vm = starredViewModel(unreadOnly = false)
        vm.setStarred(vm.row("a1"), starred = false)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("a1", "a2"), vm.articles.value.map { it.id })

        vm.markAllRead()
        testScheduler.advanceUntilIdle()

        assertEquals(1L, dbIsRead("a1"))
        assertEquals(1L, vm.row("a1").is_read)
    }

    @Test
    fun markAllReadUnderStarredAndUnreadOnlyKeepsTheRowsAsReadPins() = runTest {
        val vm = starredViewModel(unreadOnly = true)
        assertEquals(listOf("a1"), vm.articles.value.map { it.id })

        vm.markAllRead()
        testScheduler.advanceUntilIdle()

        assertEquals(1L, dbIsRead("a1"))
        assertEquals(listOf("a1"), vm.articles.value.map { it.id })
        assertEquals(1L, vm.row("a1").is_read)
    }

    /**
     * Under search, mark-all-read writes exactly the unread rows it pins: a row marked unread whose
     * search snapshot still says read (the re-run has not caught up) is read again, not just pinned.
     */
    @Test
    fun markAllReadUnderSearchMarksARowJustMarkedUnreadBeforeTheSnapshotCatchesUp() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Kotlin One", content = "kotlin content", isRead = 0L)
        db.insertArticle("a2", "f1", title = "Kotlin Two", content = "kotlin content", isRead = 1L)
        db.insertArticle("other", "f1", title = "Something else", content = "unrelated content", isRead = 0L)
        ftsManagerIndexed(driver)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.setSearchBarVisible(true)
        vm.setSearchQuery("Kotlin")
        advanceForSearchDebounce()
        assertEquals(setOf("a1", "a2"), vm.searchResults.value.map { it.article.id }.toSet())

        // No time advances between the two: the search re-run the unread write schedules has not run.
        vm.toggleRead(vm.searchResults.value.single { it.article.id == "a2" }.article)
        assertEquals(0L, dbIsRead("a2"))
        vm.markAllRead()
        testScheduler.advanceUntilIdle()

        assertEquals(1L, dbIsRead("a1"))
        assertEquals(1L, dbIsRead("a2"))
        // Outside the match: proves this ran the search-scoped mark, not the whole filter's.
        assertEquals(0L, dbIsRead("other"))
    }

    /** Search results resolve an unread pin too, so a row marked unread shows (as unread) before its write lands. */
    @Test
    fun searchResultsUnderUnreadOnlyShowAnUnreadPinWhileItsWriteIsInFlight() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Kotlin One", content = "kotlin content", isRead = 0L)
        db.insertArticle("a2", "f1", title = "Kotlin Two", content = "kotlin content", isRead = 1L)
        ftsManagerIndexed(driver)
        val writes = ParkingDispatcher()
        val vm = newViewModel(dbWriteDispatcher = writes)
        subscribeAll(vm)
        vm.setUnreadOnly(true)
        vm.setSearchQuery("Kotlin")
        advanceForSearchDebounce()
        assertEquals(listOf("a1"), vm.searchResults.value.map { it.article.id })

        writes.hold()
        vm.toggleRead(listRow("a2"))
        testScheduler.advanceUntilIdle()

        // The unread write has not landed: the search snapshot still has a2 as read.
        assertEquals(1L, dbIsRead("a2"))
        assertEquals(0L, vm.searchResults.value.single { it.article.id == "a2" }.article.is_read)

        writes.release()
        advanceForArticleChangeDebounce()

        assertEquals(0L, vm.searchResults.value.single { it.article.id == "a2" }.article.is_read)
    }

    /**
     * The reader toolbar's button shows "mark as read" while the article is unread, and it must be able to
     * undo its own unread: toggling an unread selection reads it again, in the DB and on screen.
     */
    @Test
    fun toggleReadSelectedOnAnUnreadSelectionMarksItReadAgain() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L)
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectArticle(db.articlesQueries.getById("a1").executeAsOne().toListRow())
        testScheduler.advanceUntilIdle()
        vm.toggleReadSelected()
        testScheduler.advanceUntilIdle()
        assertEquals(0L, vm.selectedArticle.value?.is_read)

        vm.toggleReadSelected()
        testScheduler.advanceUntilIdle()

        assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_read)
        assertEquals(1L, vm.selectedArticle.value?.is_read)
    }

    /** An explicit unread on the displayed article is what the read/unread button shows as unread. */
    @Test
    fun selectedArticleShownUnreadFollowsAnExplicitUnreadOnTheSelection() = runTest {
        val vm = newViewModelWithHydrationOn(HoldingDispatcher(), "a1")
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()
        assertFalse(vm.selectedArticleShownUnread.value)

        vm.toggleReadSelected()
        testScheduler.advanceUntilIdle()

        assertTrue(vm.selectedArticleShownUnread.value)
    }

    /**
     * While a newly selected article's body is still loading, `selectedArticle` is the previous one; its
     * unread state must not be shown, or the button flips (and animates on iOS) when the new, read, article
     * arrives.
     */
    @Test
    fun selectedArticleShownUnreadIsFalseWhileANewSelectionLoads() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelWithHydrationOn(holding, "a1", "a2")
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()
        vm.toggleReadSelected()
        testScheduler.advanceUntilIdle()
        assertTrue(vm.selectedArticleShownUnread.value)

        holding.hold()
        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        assertEquals("a1", vm.selectedArticle.value?.id)
        assertFalse(vm.selectedArticleShownUnread.value)

        holding.release()
        testScheduler.advanceUntilIdle()
        assertEquals("a2", vm.selectedArticle.value?.id)
        assertFalse(vm.selectedArticleShownUnread.value)
    }

    /**
     * While a newly selected article's body is still loading, the reader's button is drawn for the incoming
     * article (shown read), so toggling must act on that article — not on the previous one the reader still
     * holds — and show the result at once, so a second tap undoes the first.
     */
    @Test
    fun toggleReadSelectedWhileANewSelectionLoadsActsOnTheIncomingArticleAndCanBeUndone() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelWithHydrationOn(holding, "a1", "a2")
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()
        vm.toggleReadSelected()
        testScheduler.advanceUntilIdle()
        assertEquals(0L, dbIsRead("a1"))

        holding.hold()
        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        assertFalse(vm.selectedArticleShownUnread.value)

        vm.toggleReadSelected()
        testScheduler.advanceUntilIdle()
        assertTrue(vm.selectedArticleShownUnread.value)
        assertTrue(vm.isSelectedArticleShownUnread())

        vm.toggleReadSelected()
        testScheduler.advanceUntilIdle()
        assertFalse(vm.selectedArticleShownUnread.value)

        holding.release()
        testScheduler.advanceUntilIdle()

        assertEquals(0L, dbIsRead("a1"))
        assertEquals(1L, dbIsRead("a2"))
        assertEquals("a2", vm.selectedArticle.value?.id)
        assertFalse(vm.selectedArticleShownUnread.value)
    }

    /** An unread made while the body loads stays shown unread across the body's arrival, with no read flash. */
    @Test
    fun anUnreadMadeWhileTheBodyLoadsStaysShownUnreadOnceItArrives() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelWithHydrationOn(holding, "a1", "a2")
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()

        holding.hold()
        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        vm.toggleReadSelected()
        testScheduler.advanceUntilIdle()
        assertTrue(vm.selectedArticleShownUnread.value)

        holding.release()
        testScheduler.advanceUntilIdle()

        assertEquals("a2", vm.selectedArticle.value?.id)
        assertEquals(0L, vm.selectedArticle.value?.is_read)
        assertEquals(0L, dbIsRead("a2"))
        assertTrue(vm.selectedArticleShownUnread.value)
    }

    /** Re-selecting the loading article starts it over: an intent made before the re-selection does not linger. */
    @Test
    fun reselectingTheLoadingArticleDropsAnEarlierIntent() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelWithHydrationOn(holding, "a1", "a2")
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()

        holding.hold()
        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        vm.toggleReadSelected()
        testScheduler.advanceUntilIdle()
        assertTrue(vm.selectedArticleShownUnread.value)

        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        assertFalse(vm.selectedArticleShownUnread.value)

        holding.release()
        testScheduler.advanceUntilIdle()
        assertEquals(1L, vm.selectedArticle.value?.is_read)
        assertFalse(vm.selectedArticleShownUnread.value)
    }

    /**
     * "Mark all read" is another route that records a read intent on the loading article: the button must follow
     * it at once (read), not stay on an earlier unread until the body lands and then flip.
     */
    @Test
    fun markAllReadWhileTheBodyLoadsOverridesAnEarlierUnreadOnTheButton() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelWithHydrationOn(holding, "a1", "a2")
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()

        holding.hold()
        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        vm.toggleReadSelected()
        testScheduler.advanceUntilIdle()
        assertTrue(vm.selectedArticleShownUnread.value)

        vm.markAllRead()
        testScheduler.advanceUntilIdle()
        assertFalse(vm.selectedArticleShownUnread.value)

        holding.release()
        testScheduler.advanceUntilIdle()
        assertEquals(1L, vm.selectedArticle.value?.is_read)
        assertFalse(vm.selectedArticleShownUnread.value)
        assertEquals(1L, dbIsRead("a2"))
    }

    /** An intent made on a superseded selection must not colour the article the cursor moved on to. */
    @Test
    fun anIntentOnASupersededSelectionDoesNotAffectTheNextOne() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelWithHydrationOn(holding, "a1", "a2", "a3")
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()

        holding.hold()
        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        vm.toggleReadSelected()
        testScheduler.advanceUntilIdle()
        assertTrue(vm.selectedArticleShownUnread.value)

        vm.selectArticle(vm.row("a3"))
        testScheduler.advanceUntilIdle()
        assertFalse(vm.selectedArticleShownUnread.value)

        holding.release()
        testScheduler.advanceUntilIdle()
        assertEquals("a3", vm.selectedArticle.value?.id)
        assertFalse(vm.selectedArticleShownUnread.value)
    }

    /**
     * The SwiftUI app reads `isSelectedArticleShownUnread()` right after a selection, because the flow's values
     * reach it a moment later: the answer must already be right the instant `selectArticle` returns, with no
     * dispatcher turn in between.
     */
    @Test
    fun isSelectedArticleShownUnreadIsRightTheInstantASelectionIsMade() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelWithHydrationOn(holding, "a1", "a2")
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()
        vm.toggleReadSelected()
        testScheduler.advanceUntilIdle()
        assertTrue(vm.isSelectedArticleShownUnread())

        holding.hold()
        vm.selectArticle(vm.row("a2"))

        assertFalse(vm.isSelectedArticleShownUnread())
    }

    /**
     * Reopening the article that was just marked unread selects it again: it must show as read from that
     * instant (the selection reads it), not once its body has reloaded — else the button starts out unread
     * and then flips.
     */
    @Test
    fun selectedArticleShownUnreadIsFalseAsSoonAsTheSameArticleIsReselected() = runTest {
        val holding = HoldingDispatcher()
        val vm = newViewModelWithHydrationOn(holding, "a1")
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()
        vm.toggleReadSelected()
        testScheduler.advanceUntilIdle()
        assertTrue(vm.isSelectedArticleShownUnread())

        holding.hold()
        vm.selectArticle(vm.row("a1"))
        assertFalse(vm.isSelectedArticleShownUnread())
        testScheduler.advanceUntilIdle()
        assertFalse(vm.selectedArticleShownUnread.value)

        holding.release()
        testScheduler.advanceUntilIdle()
        assertFalse(vm.selectedArticleShownUnread.value)
        assertEquals(1L, dbIsRead("a1"))
    }

    /** A restored article is not re-marked read at startup, so one that is unread is shown as unread. */
    @Test
    fun selectedArticleShownUnreadIsTrueForARestoredUnreadArticle() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L)
        val store = LocalSettingsStore(dirOverride = dir)
        store.save(store.load().copy(lastArticleId = "a1"))

        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        assertTrue(vm.selectedArticleShownUnread.value)
    }

    /**
     * The article list is collected eagerly from the ViewModel's construction, on a background
     * dispatcher; production's Main.immediate starts that collector at once. A restored read article
     * must already be pinned when the first list is published, or an unread-only list subscribed to
     * right then lacks its row — and the iOS list's one-time scroll to the restored selection is lost.
     * Here the restore lookup holds the background dispatcher, standing in for a background thread that
     * has not caught up with the pin yet: whatever the list holds by then is what a subscriber sees.
     * A subscriber receives every list published, not just the last, so each loaded one is checked.
     */
    @Test
    fun restoredReadArticleIsPinnedInTheFirstPublishedUnreadOnlyList() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(mainScheduler))
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 1L)
        db.insertArticle("a2", "f1", isRead = 0L)
        val store = LocalSettingsStore(dirOverride = dir)
        store.save(store.load().copy(lastArticleId = "a1", lastUnreadOnly = true))
        val holding = HoldingDispatcher()
        lookups.onGetById = { holding.hold() }

        val vm = newViewModel(dispatcher = holding)
        lookups.onGetById = null
        val published = mutableListOf<List<String>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.articlesWithFilter.collect { published += it.rows.map { row -> row.id } }
        }

        holding.release()
        val loaded = published.filter { it.isNotEmpty() }
        assertTrue(loaded.isNotEmpty(), "no loaded list was published: $published")
        assertTrue(loaded.all { "a1" in it }, "published without the pin: $published")
        assertTrue("a1" in vm.articlesWithFilter.value.rows.map { it.id })
    }

    @Test
    fun toggleStarUpdatesDbAndRefreshesSelectedStateOnlyWhenSelected() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1")
        db.insertArticle("a2", "f1")
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        val a1 = db.articlesQueries.getById("a1").executeAsOne()
        val a2 = db.articlesQueries.getById("a2").executeAsOne()

        // Not selected: DB updates, but selectedArticle stays null.
        vm.toggleStar(a2.toListRow())
        assertEquals(1L, db.articlesQueries.getById("a2").executeAsOne().is_starred)
        assertNull(vm.selectedArticle.value)

        // Select a1, then toggle its star: selectedArticle should refresh.
        vm.selectArticle(a1.toListRow())
        testScheduler.advanceUntilIdle()
        vm.toggleStar(db.articlesQueries.getById("a1").executeAsOne().toListRow())

        assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_starred)
        assertEquals(1L, vm.selectedArticle.value?.is_starred)
    }

    @Test
    fun unstarringArticleUnderStarredFilterKeepsItPinnedInList() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isStarred = 1L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isStarred = 1L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("a1", "a2"), vm.articles.value.map { it.id })

        vm.toggleStar(db.articlesQueries.getById("a2").executeAsOne().toListRow())
        testScheduler.advanceUntilIdle()

        // a2 is now unstarred in the DB but stays visible in the Starred list because it's pinned.
        assertEquals(0L, db.articlesQueries.getById("a2").executeAsOne().is_starred)
        assertEquals(listOf("a1", "a2"), vm.articles.value.map { it.id })
        assertEquals(0L, vm.articles.value.first { it.id == "a2" }.is_starred)
    }

    @Test
    fun unstarringSelectedArticleUnderStarredFilterKeepsKeyboardNavigationWorking() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isStarred = 1L, publishedAt = 3L, createdAt = 3L)
        db.insertArticle("a2", "f1", isStarred = 1L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a3", "f1", isStarred = 1L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()
        val a2 = db.articlesQueries.getById("a2").executeAsOne()
        vm.selectArticle(a2.toListRow())
        testScheduler.advanceUntilIdle()

        vm.toggleStarSelected()
        testScheduler.advanceUntilIdle()

        // The unstarred, still-selected a2 stays in place rather than being spliced out.
        assertEquals(listOf("a1", "a2", "a3"), vm.articles.value.map { it.id })

        // Stepping past it lands on its actual neighbor, not a reset to the top of the list.
        vm.selectNext()
        testScheduler.advanceUntilIdle()
        assertEquals("a3", vm.selectedArticle.value?.id)
    }

    @Test
    fun switchingFilterAwayAndBackDropsTheUnstarredPin() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isStarred = 1L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isStarred = 1L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()
        vm.toggleStar(db.articlesQueries.getById("a2").executeAsOne().toListRow())
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("a1", "a2"), vm.articles.value.map { it.id })

        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()

        // The pin was reset by the filter switch; a2 is genuinely unstarred, so it's gone.
        assertEquals(listOf("a1"), vm.articles.value.map { it.id })
    }

    @Test
    fun restarringAnUnstarredPinnedArticleSettlesBackToTheUnpinnedRow() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isStarred = 1L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isStarred = 1L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()
        vm.toggleStar(db.articlesQueries.getById("a2").executeAsOne().toListRow())
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("a1", "a2"), vm.articles.value.map { it.id })

        vm.toggleStar(vm.articles.value.first { it.id == "a2" })
        testScheduler.advanceUntilIdle()

        assertEquals(1L, db.articlesQueries.getById("a2").executeAsOne().is_starred)
        assertEquals(listOf("a1", "a2"), vm.articles.value.map { it.id })
        assertEquals(1L, vm.articles.value.first { it.id == "a2" }.is_starred)
    }

    /**
     * Regression guard for a "scrolls down by one row" UX glitch: re-starring updates the pin to
     * the confirmed value (rather than clearing it) precisely so the article's presence in the
     * merged list stays continuous across the write, which is what this test pins down by
     * inspecting the list *before* the (here, deliberately delayed) DB write has completed. A
     * naive eager-clear would drop the article from the list for this window, which is what trips
     * a LazyColumn keyed by article id into shifting its scroll anchor to the next row.
     */
    @Test
    fun restarringAnArticleNeverDropsItFromTheMergedListWhileTheWriteIsInFlight() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isStarred = 1L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isStarred = 1L, publishedAt = 1L, createdAt = 1L)
        // A controllable (non-inline) write dispatcher, so the DB write triggered by the second
        // toggleStar() call below stays queued until explicitly advanced, mirroring production
        // where dbWriteDispatcher is genuinely asynchronous.
        val vm = newViewModel(dbWriteDispatcher = StandardTestDispatcher(testScheduler))
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()
        vm.toggleStar(db.articlesQueries.getById("a2").executeAsOne().toListRow())
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("a1", "a2"), vm.articles.value.map { it.id })

        vm.toggleStar(vm.articles.value.first { it.id == "a2" })

        // The write hasn't run yet (dbWriteDispatcher is still queued), but the merged list must
        // already show a2 continuously via the updated pin.
        assertEquals(listOf("a1", "a2"), vm.articles.value.map { it.id })

        testScheduler.advanceUntilIdle()
        assertEquals(1L, db.articlesQueries.getById("a2").executeAsOne().is_starred)
        assertEquals(listOf("a1", "a2"), vm.articles.value.map { it.id })
    }

    @Test
    fun unstarringArticleUnderStarredFilterResolvesTheFieldWhileTheWriteIsInFlight() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isStarred = 1L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isStarred = 1L, publishedAt = 1L, createdAt = 1L)
        // A controllable (non-inline) write dispatcher, so the unstar write stays queued until
        // explicitly advanced, mirroring production where dbWriteDispatcher is genuinely asynchronous.
        val vm = newViewModel(dbWriteDispatcher = StandardTestDispatcher(testScheduler))
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()

        vm.toggleStar(db.articlesQueries.getById("a2").executeAsOne().toListRow())

        // The write hasn't landed yet, so a2 is still is_starred=1 in `list` (the raw query result) —
        // the merge must still resolve the pin's field onto that already-present row, or the star icon
        // would flash as still-starred until the write commits.
        assertEquals(1L, db.articlesQueries.getById("a2").executeAsOne().is_starred)
        assertEquals(0L, vm.articles.value.first { it.id == "a2" }.is_starred)

        testScheduler.advanceUntilIdle()
        assertEquals(0L, db.articlesQueries.getById("a2").executeAsOne().is_starred)
        assertEquals(0L, vm.articles.value.first { it.id == "a2" }.is_starred)
    }

    @Test
    fun markingArticleReadResolvesTheFieldWhileTheWriteIsInFlight() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        // watchArticles(All) doesn't filter by read state, so a1 stays present in `list` throughout —
        // it's the row's own is_read field, not list membership, that would otherwise read stale.
        val vm = newViewModel(dbWriteDispatcher = StandardTestDispatcher(testScheduler))
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        vm.toggleRead(vm.articles.value.first { it.id == "a1" })

        // The write hasn't landed yet, but the merged list must resolve the pin's is_read onto the
        // already-present row.
        assertEquals(0L, db.articlesQueries.getById("a1").executeAsOne().is_read)
        assertEquals(1L, vm.articles.value.first { it.id == "a1" }.is_read)

        testScheduler.advanceUntilIdle()
        assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_read)
        assertEquals(1L, vm.articles.value.first { it.id == "a1" }.is_read)
    }

    @Test
    fun resolvingAPinReplacesOnlyThePinnedRow() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel(dbWriteDispatcher = StandardTestDispatcher(testScheduler))
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        val before = vm.articles.value

        vm.toggleRead(before.first { it.id == "a1" })

        // The write is still queued, so only a1's field is resolved from its pin; a2 keeps the very
        // instance the raw query produced.
        val after = vm.articles.value
        assertEquals(listOf("a1", "a2"), after.map { it.id })
        assertEquals(1L, after[0].is_read)
        assertTrue(after[1] === before[1])
    }

    @Test
    fun pinsThatAlreadyMatchTheQueryResultLeaveItsRowsUntouched() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.toggleRead(vm.articles.value.first { it.id == "a1" })
        testScheduler.advanceUntilIdle()
        // The write has landed: a1 is still pinned, but the query result already agrees with it.
        val settled = vm.articles.value
        assertEquals(1L, settled[0].is_read)

        // Re-runs the merge over the same query result without touching the pins.
        vm.toggleSort()
        testScheduler.advanceUntilIdle()
        vm.toggleSort()
        testScheduler.advanceUntilIdle()

        val rerun = vm.articles.value
        assertEquals(settled.size, rerun.size)
        settled.indices.forEach { assertTrue(rerun[it] === settled[it]) }
    }

    @Test
    fun toggleReadUpdatesDbAndRefreshesSelectedStateOnlyWhenSelected() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L)
        db.insertArticle("a2", "f1", isRead = 0L)
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        val a2 = db.articlesQueries.getById("a2").executeAsOne()

        // Not selected: unread -> read updates DB, but selectedArticle stays null.
        vm.toggleRead(a2.toListRow())
        assertEquals(1L, db.articlesQueries.getById("a2").executeAsOne().is_read)
        assertNull(vm.selectedArticle.value)

        // Not selected: read -> unread updates DB, still no selection.
        vm.toggleRead(db.articlesQueries.getById("a2").executeAsOne().toListRow())
        assertEquals(0L, db.articlesQueries.getById("a2").executeAsOne().is_read)
        assertNull(vm.selectedArticle.value)

        // Select a1 (marks it read), then toggle it back to unread: selectedArticle should refresh.
        val a1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(a1.toListRow())
        testScheduler.advanceUntilIdle()
        assertEquals(1L, vm.selectedArticle.value?.is_read)

        vm.toggleRead(db.articlesQueries.getById("a1").executeAsOne().toListRow())

        assertEquals(0L, db.articlesQueries.getById("a1").executeAsOne().is_read)
        assertEquals(0L, vm.selectedArticle.value?.is_read)
    }

    @Test
    fun setReadIsIdempotentForAnAlreadyReadArticle() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        val a1 = vm.articles.value.first { it.id == "a1" }

        // Unlike toggleRead, an explicit "read" on an already-read article never flips it unread.
        vm.setRead(a1, read = true)
        testScheduler.advanceUntilIdle()
        vm.setRead(a1, read = true)
        testScheduler.advanceUntilIdle()

        assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_read)
        assertEquals(1L, vm.articles.value.first { it.id == "a1" }.is_read)
    }

    /**
     * The article row's context menu: right-clicking an unread row selects it (marking it read),
     * then "Mark as unread" is chosen with the row's pre-selection snapshot, which still says unread.
     * The explicit intent must win over that snapshot — toggleRead would have marked it read again.
     */
    @Test
    fun setReadFalseClearsThePinAndUpdatesSelection() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()
        val staleUnreadSnapshot = vm.articles.value.first { it.id == "a1" }
        vm.selectArticle(staleUnreadSnapshot)
        testScheduler.advanceUntilIdle()
        // Selecting marked it read; the read pin keeps it in the unread-only list.
        assertEquals(1L, vm.selectedArticle.value?.is_read)
        assertEquals(1L, vm.articles.value.first { it.id == "a1" }.is_read)

        vm.setRead(staleUnreadSnapshot, read = false)
        testScheduler.advanceUntilIdle()

        assertEquals(0L, db.articlesQueries.getById("a1").executeAsOne().is_read)
        assertEquals(0L, vm.selectedArticle.value?.is_read)
        // No stale read pin left overriding the row: it resolves to unread from the query itself.
        assertEquals(0L, vm.articles.value.first { it.id == "a1" }.is_read)
    }

    @Test
    fun setStarredAppliesTheRequestedStateRegardlessOfTheSnapshot() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        val unstarredSnapshot = vm.articles.value.first { it.id == "a1" }

        vm.setStarred(unstarredSnapshot, starred = true)
        testScheduler.advanceUntilIdle()
        vm.setStarred(unstarredSnapshot, starred = true)
        testScheduler.advanceUntilIdle()

        assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_starred)
    }

    @Test
    fun markAllReadDelegatesToRepositoryAndPinsVisibleUnread() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L)
        db.insertArticle("a2", "f1", isRead = 0L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()

        vm.markAllRead()
        testScheduler.advanceUntilIdle()

        assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_read)
        assertEquals(1L, db.articlesQueries.getById("a2").executeAsOne().is_read)
        // Both visible unread articles are pinned in their read state and remain visible
        // under unread-only until the filter is switched.
        assertEquals(listOf("a2", "a1"), vm.articles.value.map { it.id })
    }

    @Test
    fun setUnreadOnlyIsANoOpWhenTheValueAlreadyMatches() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L)
        db.insertArticle("a2", "f1", isRead = 0L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()

        vm.markAllRead()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("a2", "a1"), vm.articles.value.map { it.id })

        // A redundant call with the already-current value must not re-derive the pin map from
        // scratch (which would keep only the selected article and drop markAllRead()'s pins).
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("a2", "a1"), vm.articles.value.map { it.id })
    }

    @Test
    fun markAllReadKeepsSelectedArticlePinnedAndVisibleUnderUnreadOnly() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()

        vm.markAllRead()
        testScheduler.advanceUntilIdle()

        assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_read)
        assertEquals(1L, db.articlesQueries.getById("a2").executeAsOne().is_read)
        // Both a1 and a2 were visible unread articles, so both are pinned in their read state
        // and remain visible under unread-only until the filter is switched.
        assertEquals(listOf("a1", "a2"), vm.articles.value.map { it.id })
        assertEquals(1L, vm.selectedArticle.value?.is_read)
    }

    @Test
    fun refreshAllKeepsSelectedArticlePinnedAndVisibleUnderUnreadOnly() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()

        refreshAllAndSettle(vm)

        // a1 was selected (now read) and must stay pinned/visible; a2 is still unread on its own.
        assertEquals(listOf("a1", "a2"), vm.articles.value.map { it.id })
    }

    @Test
    fun syncKeepsSelectedArticlePinnedAndVisibleUnderUnreadOnly() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()

        vm.sync()
        testScheduler.advanceUntilIdle()

        // a1 was selected (now read) and must stay pinned/visible; a2 is still unread on its own.
        assertEquals(listOf("a1", "a2"), vm.articles.value.map { it.id })
    }

    // --- "Sync now" delegates to the shared ManualSync ---

    @Test
    fun syncDelegatesToTheSharedManualSync() = runTest {
        val manualSync = FakeManualSync()
        val vm = newViewModel(manualSync = manualSync)

        vm.sync()

        assertEquals(1, manualSync.syncNowCalls)
    }

    @Test
    fun canSyncNowPassesTheSharedManualSyncPredicateThrough() = runTest {
        val manualSync = FakeManualSync(canSyncNow = false)
        val vm = newViewModel(manualSync = manualSync)
        assertFalse(vm.canSyncNow.value)

        manualSync.canSyncNow.value = true

        assertTrue(vm.canSyncNow.value)
    }

    /**
     * A manual sync started from another route (the cloud-sync settings tab) must re-trim Home's
     * read-state pins just like one started from Home's own button: the re-trim follows
     * [ManualSync.runs], not [HomeViewModel.sync].
     */
    @Test
    fun manualSyncEdgesReTrimPinnedRowsEvenWhenHomeDidNotStartTheSync() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val manualSync = FakeManualSync()
        val vm = newViewModel(manualSync = manualSync)
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()
        vm.selectArticle(db.articlesQueries.getById("a1").executeAsOne().toListRow())
        testScheduler.advanceUntilIdle()
        vm.selectArticle(db.articlesQueries.getById("a2").executeAsOne().toListRow())
        testScheduler.advanceUntilIdle()
        // Both were read by selecting them; both stay pinned while browsing.
        assertEquals(listOf("a1", "a2"), vm.articles.value.map { it.id })

        manualSync.emit(ManualSyncEdge.Started)
        manualSync.emit(ManualSyncEdge.Finished)
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("a2"), vm.articles.value.map { it.id })
        assertEquals(0, manualSync.syncNowCalls)
    }

    // --- articleListBody ---

    @Test
    fun articleListBodyIsPendingUntilTheArticleListHasLoaded() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        // The feed list and the article list are both built on `dispatcher`; holding it keeps both
        // first emissions back, so neither the feeds nor the body can have been decided yet.
        val holding = HoldingDispatcher().apply { hold() }
        val vm = newViewModel(dispatcher = holding)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        assertEquals(ArticleListBody.Pending, vm.articleListBody.value)
        assertEquals(emptyList(), vm.feeds.value)
        assertEquals(emptyList(), vm.articles.value)

        holding.release()
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("f1"), vm.feeds.value.map { it.id })
        assertEquals(ArticleListBody.Content, vm.articleListBody.value)
        assertEquals(listOf("a1"), vm.articles.value.map { it.id })
    }

    /**
     * A UI decides "still catching up" from this flag, so it must be a flow it collects: the last
     * change here (back to false) is one the UI may never see rows for, and only the flag's own
     * emission can wake it.
     */
    @Test
    fun articleListHasRowsEmitsEveryChangeIncludingTheLastBackToFalse() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        // Held, so the article list has not been built when the collector attaches.
        val holding = HoldingDispatcher().apply { hold() }
        val vm = newViewModel(dispatcher = holding)
        val seen = mutableListOf<Boolean>()
        backgroundScope.launch(Dispatchers.Unconfined) { vm.articleListHasRows.collect { seen += it } }
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        holding.release()
        testScheduler.advanceUntilIdle()
        assertEquals(true, vm.articleListHasRows.value)

        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()

        // false until the list loaded, true with rows, and false again for the empty Starred list.
        assertEquals(listOf(false, true, false), seen)
        assertEquals(false, vm.articleListHasRows.value)
    }

    @Test
    fun articleListBodyIsNoFeedsOnceLoadedWithoutAnyFeed() = runTest {
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        assertEquals(ArticleListBody.NoFeeds, vm.articleListBody.value)
    }

    @Test
    fun articleListBodyDoesNotReturnToPendingOnAFilterSwitch() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val holding = HoldingDispatcher()
        val vm = newViewModel(dispatcher = holding)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        assertEquals(ArticleListBody.Content, vm.articleListBody.value)

        holding.hold()
        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()

        assertEquals(ArticleListBody.Content, vm.articleListBody.value)
        holding.release()
    }

    // --- refreshFeed ---

    @Test
    fun refreshFeedSendsTheFeedsCurrentConditionalHeadersReadFromTheDb() = runTest {
        db.insertFeed("f1")
        driver.setFeedFetchState("f1", etag = "etag-current")
        val sentEtags = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val vm = newViewModel(feedFetcher = fetcherWith { request ->
            sentEtags += request.headers[io.ktor.http.HttpHeaders.IfNoneMatch]
            respond("", HttpStatusCode.NotModified)
        })
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        vm.refreshFeed("f1")
        awaitCondition { sentEtags.isNotEmpty() && vm.activity.value.idle }

        assertEquals(listOf<String?>("etag-current"), sentEtags.toList())
    }

    @Test
    fun refreshFeedOfAnUnsubscribedFeedFetchesNothing() = runTest {
        db.insertFeed("f1", deletedAt = 1L)
        val fetches = java.util.concurrent.atomic.AtomicInteger(0)
        val vm = newViewModel(feedFetcher = fetcherWith {
            fetches.incrementAndGet()
            respond(RSS, HttpStatusCode.OK)
        })
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        vm.refreshFeed("f1")
        // The launched refresh runs only once the test scheduler is pumped; before that the activity
        // counter is still idle and a wait on it would pass without anything having run.
        testScheduler.advanceUntilIdle()
        awaitCondition { vm.activity.value.idle }

        assertEquals(0, fetches.get())
    }

    // --- canHideRead / hideRead ---

    @Test
    fun canHideReadIsFalseUntilAnUnselectedArticleIsReadUnderUnreadOnly() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()

        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()
        assertFalse(vm.canHideRead.value)

        // Selecting a1 marks it read and pins it, but it's still the only (selected) read row.
        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        testScheduler.advanceUntilIdle()
        assertFalse(vm.canHideRead.value)

        // Reading down to a2 leaves a1 read-but-unselected — now there's something to hide.
        val article2 = db.articlesQueries.getById("a2").executeAsOne()
        vm.selectArticle(article2.toListRow())
        testScheduler.advanceUntilIdle()
        assertTrue(vm.canHideRead.value)
    }

    @Test
    fun hideReadRemovesLingeringReadArticlesButKeepsTheSelectedOne() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 3L, createdAt = 3L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a3", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()

        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        testScheduler.advanceUntilIdle()
        val article2 = db.articlesQueries.getById("a2").executeAsOne()
        vm.selectArticle(article2.toListRow())
        testScheduler.advanceUntilIdle()
        // a1 (read, unselected), a2 (read, selected) and a3 (still unread) are all visible.
        assertEquals(listOf("a1", "a2", "a3"), vm.articles.value.map { it.id })
        assertTrue(vm.canHideRead.value)

        vm.hideRead()
        testScheduler.advanceUntilIdle()

        // a1 is hidden; a2 stays because it's selected; a3 stays because it's still unread.
        assertEquals(listOf("a2", "a3"), vm.articles.value.map { it.id })
        assertTrue(vm.unreadOnly.value)
        assertFalse(vm.canHideRead.value)
    }

    @Test
    fun hideReadKeepsAPendingReselectionOfAnAlreadyReadArticleVisible() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 3L, createdAt = 3L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a3", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()
        vm.selectArticle(db.articlesQueries.getById("a1").executeAsOne().toListRow())
        testScheduler.advanceUntilIdle()
        vm.selectArticle(db.articlesQueries.getById("a2").executeAsOne().toListRow())
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("a1", "a2", "a3"), vm.articles.value.map { it.id })

        // a1 is already read; its body is still loading, so the selection is still a2.
        vm.selectArticle(vm.articles.value.first { it.id == "a1" })
        vm.hideRead()
        testScheduler.advanceUntilIdle()

        assertEquals("a1", vm.selectedArticle.value?.id)
        assertEquals(listOf("a1", "a3"), vm.articles.value.map { it.id })
    }

    @Test
    fun turningUnreadOnlyOnKeepsAPendingSelectionOfAnAlreadyReadArticleVisible() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 1L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        vm.selectArticle(db.articlesQueries.getById("a2").executeAsOne().toListRow())
        testScheduler.advanceUntilIdle()

        // a1 was read before this session, so it is not pinned; its body is still loading.
        vm.selectArticle(vm.articles.value.first { it.id == "a1" })
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()

        assertEquals("a1", vm.selectedArticle.value?.id)
        assertEquals(listOf("a1"), vm.articles.value.map { it.id })
    }

    @Test
    fun hideReadIsANoOpWhenUnreadOnlyIsOff() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()

        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        testScheduler.advanceUntilIdle()
        val article2 = db.articlesQueries.getById("a2").executeAsOne()
        vm.selectArticle(article2.toListRow())
        testScheduler.advanceUntilIdle()

        assertFalse(vm.unreadOnly.value)
        assertFalse(vm.canHideRead.value)

        vm.hideRead()
        testScheduler.advanceUntilIdle()

        // Nothing to hide while unread-only is off — every article stays visible regardless of read state.
        assertEquals(setOf("a1", "a2"), vm.articles.value.map { it.id }.toSet())
    }

    @Test
    fun hideReadReadsFromSearchResultsWhileSearchIsActive() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Kotlin One", content = "kotlin content", isRead = 0L)
        db.insertArticle("a2", "f1", title = "Kotlin Two", content = "kotlin content", isRead = 0L)
        db.insertArticle("a3", "f1", title = "Kotlin Three", content = "kotlin content", isRead = 0L)
        ftsManagerIndexed(driver)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.setSearchBarVisible(true)
        vm.setSearchQuery("Kotlin")
        vm.setUnreadOnly(true)
        advanceForSearchDebounce()
        assertEquals(setOf("a1", "a2", "a3"), vm.searchResults.value.map { it.article.id }.toSet())

        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        testScheduler.advanceUntilIdle()
        val article2 = db.articlesQueries.getById("a2").executeAsOne()
        vm.selectArticle(article2.toListRow())
        testScheduler.advanceUntilIdle()
        assertTrue(vm.canHideRead.value)

        vm.hideRead()
        advanceForArticleChangeDebounce()

        // a1 (read, unselected) is hidden from the search results; a2 (selected) and a3 (unread) stay.
        assertEquals(setOf("a2", "a3"), vm.searchResults.value.map { it.article.id }.toSet())
        assertFalse(vm.canHideRead.value)
    }

    @Test
    fun hideReadWorksTheSameWayUnderTheStarredFiltersOwnUnreadOnlyToggle() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, isStarred = 1L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = 0L, isStarred = 1L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()

        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        testScheduler.advanceUntilIdle()
        val article2 = db.articlesQueries.getById("a2").executeAsOne()
        vm.selectArticle(article2.toListRow())
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("a1", "a2"), vm.articles.value.map { it.id })
        assertTrue(vm.canHideRead.value)

        vm.hideRead()
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("a2"), vm.articles.value.map { it.id })
        assertFalse(vm.canHideRead.value)
    }

    @Test
    fun refreshAllDropsStaleSelectionPinnedBeforeCompletionWhenSelectionChangesMidFlight() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        // Gate the feed fetch open with a CompletableDeferred so refreshAll() genuinely suspends
        // mid-flight, giving us a window to change the selection before it completes.
        val gate = CompletableDeferred<Unit>()
        val activityCenter = ActivityCenter()
        val vm = newViewModel(
            feedFetcher = fetcherWith { gate.await(); respond("", HttpStatusCode.NotFound) },
            activityCenter = activityCenter,
        )
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()

        vm.refreshAll()
        // viewModelScope.launch{} bodies are only queued, not run inline; runCurrent() starts the
        // coroutine so it reaches (and suspends on) the gate before we proceed.
        testScheduler.runCurrent()
        assertTrue(activityCenter.activity.value.feedRefreshing)
        // The refresh is genuinely in flight here — simulate the user moving on to a2 before it completes.
        val article2 = db.articlesQueries.getById("a2").executeAsOne()
        vm.selectArticle(article2.toListRow())
        gate.complete(Unit)

        // The fetch resumes off the virtual scheduler (real MockEngine dispatch, see docs/testing.md),
        // so poll until the cycle has ended on Main. Not on ActivityCenter going idle: that happens on
        // the fetch thread, before the final re-trim back on Main has even been queued. The Finished
        // status is set on Main, and the final re-trim follows it there without suspending.
        pumpUntil { vm.manualRefreshStatus.value is ManualRefreshStatus.Finished }

        // Only a2 (the current selection) should remain pinned; a1 must not survive the refresh.
        assertEquals(listOf("a2"), vm.articles.value.map { it.id })
    }

    @Test
    fun syncDropsStaleSelectionPinnedBeforeCompletionWhenSelectionChangesMidFlight() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        testScheduler.advanceUntilIdle()
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()

        vm.sync()
        // viewModelScope.launch{} for sync() is only queued at this point (cloudProvider() == null
        // makes the actual sync a fast no-op once it runs, but it hasn't run yet) — selecting a2
        // now reproduces a selection change made while sync is still in flight.
        val article2 = db.articlesQueries.getById("a2").executeAsOne()
        vm.selectArticle(article2.toListRow())
        testScheduler.advanceUntilIdle()

        // Only a2 (the current selection) should remain pinned; a1 must not survive the sync.
        assertEquals(listOf("a2"), vm.articles.value.map { it.id })
    }

    @Test
    fun pinnedArticleSoftDeletedByAnotherDeviceIsDroppedFromPinsReactively() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()

        // Simulate another device's sync propagating a soft-delete tombstone for the pinned article.
        driver.stampArticleDeleted("a1", deletedAt = 100L)
        val article2 = db.articlesQueries.getById("a2").executeAsOne()
        vm.toggleStar(article2.toListRow()) // ordinary write to `articles` -> ticks articleChangeSignal
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("a2"), vm.articles.value.map { it.id })
    }

    /**
     * The read pin is a deliberately optimistic cache (see [HomeViewModel.reconcilePinnedArticles]'s
     * own KDoc) — it must not hide an external change forever. Mirrors
     * [pinnedArticleSoftDeletedByAnotherDeviceIsDroppedFromPinsReactively] above, but for another
     * device syncing a "mark unread" instead of a tombstone. Asserted via the row's own `is_read`
     * field, not list membership: under [ArticleFilter.All] (no unread-only) a1 stays in the list
     * either way, so only the field's value tells a stale pin from a dropped one apart.
     */
    @Test
    fun pinnedArticleMarkedUnreadByAnotherDeviceShowsAsUnreadAgainReactively() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        vm.selectArticle(db.articlesQueries.getById("a1").executeAsOne().toListRow())
        testScheduler.advanceUntilIdle()
        // Selecting a1 marks it read and pins it, so it displays as read.
        assertEquals(1L, vm.articles.value.first { it.id == "a1" }.is_read)

        // Simulate another device's sync propagating a "mark unread" for the pinned article.
        db.articlesQueries.updateReadStatus(is_read = 0L, read_at = null, updated_at = 200L, id = "a1")
        vm.toggleStar(db.articlesQueries.getById("a2").executeAsOne().toListRow()) // ticks articleChangeSignal
        testScheduler.advanceUntilIdle()

        // The pin must have been dropped, so the row now reflects the DB's current (unread) value.
        assertEquals(0L, vm.articles.value.first { it.id == "a1" }.is_read)
    }

    /**
     * The star pin's equivalent of [pinnedArticleMarkedUnreadByAnotherDeviceShowsAsUnreadAgainReactively].
     * Asserted the same way, via `is_starred`, not list membership: [ArticleFilter.Starred]'s own
     * raw query would re-include a1 the moment it is genuinely re-starred regardless of the pin, so
     * only the field's value distinguishes a stale pin from a dropped one.
     */
    @Test
    fun pinnedArticleRestarredByAnotherDeviceShowsAsStarredAgainReactively() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isStarred = 1L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()
        vm.toggleStar(db.articlesQueries.getById("a1").executeAsOne().toListRow())
        testScheduler.advanceUntilIdle()
        // Unstarring while browsing Starred pins a1 in place so it doesn't vanish mid-browse.
        assertEquals(0L, vm.articles.value.single { it.id == "a1" }.is_starred)

        // Simulate another device's sync re-starring the article the optimistic unstar-pin hid.
        db.articlesQueries.updateStarStatus(is_starred = 1L, starred_at = 200L, updated_at = 200L, id = "a1")
        db.articlesQueries.updateReadStatus(is_read = 1L, read_at = 100L, updated_at = 100L, id = "a2") // ticks articleChangeSignal
        testScheduler.advanceUntilIdle()

        // The pin must have been dropped, so the row now reflects the DB's current (starred) value.
        assertEquals(1L, vm.articles.value.single { it.id == "a1" }.is_starred)
    }

    /**
     * A sync that tombstones the *selected* article must not leave it in the visible list. The
     * trailing re-pin that `sync()` / `refreshAll()` perform (to keep the selection visible across
     * a refresh) must not resurrect a row that no longer exists, which is the same invariant
     * [pinnedArticleSoftDeletedByAnotherDeviceIsDroppedFromPinsReactively] covers for the
     * reactive reconcile path.
     */
    @Test
    fun syncDoesNotResurrectTheSelectedArticleAfterItIsTombstoned() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()
        vm.selectArticle(db.articlesQueries.getById("a1").executeAsOne().toListRow())
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("a1", "a2"), vm.articles.value.map { it.id })

        // Another device's sync propagates a soft-delete tombstone for the selected article.
        driver.stampArticleDeleted("a1", deletedAt = 100L)
        vm.sync()
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("a2"), vm.articles.value.map { it.id })
    }

    /**
     * The re-trim's alive check for the selection runs on dbWriteDispatcher, not on the caller's
     * (main) thread — a DB write lock held by a sync merge would otherwise stall the UI for as long
     * as the merge runs. A tombstoned selection's pin is dropped once that read has run.
     */
    @Test
    fun retrimChecksTheSelectionIsAliveOnTheDbWriteDispatcherThenDropsATombstonedPin() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val writes = HoldingDispatcher()
        val vm = newViewModel(dbWriteDispatcher = writes)
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()
        vm.selectArticle(db.articlesQueries.getById("a1").executeAsOne().toListRow())
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("a1", "a2"), vm.articles.value.map { it.id })

        writes.hold()
        driver.stampArticleDeleted("a1", deletedAt = 100L)
        vm.setUnreadOnly(false)
        testScheduler.advanceUntilIdle()
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()
        // The alive check is queued behind the held dispatcher; nothing read the DB on this thread.
        assertTrue(writes.queuedCount > 0)
        assertEquals(listOf("a1", "a2"), vm.articles.value.map { it.id })

        writes.release()
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("a2"), vm.articles.value.map { it.id })
    }

    @Test
    fun markAllReadOnStarredFilterMarksTheShownRowsAndTheSelection() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, isStarred = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()
        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        testScheduler.advanceUntilIdle()
        // Flip the selected article back to unread while keeping it selected, so it enters
        // markAllRead() as unread (selecting an article always marks it read immediately).
        vm.toggleReadSelected()
        testScheduler.advanceUntilIdle()
        assertEquals(0L, vm.selectedArticle.value?.is_read)

        vm.markAllRead()
        testScheduler.advanceUntilIdle()

        assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_read)
        assertEquals(1L, vm.selectedArticle.value?.is_read)
    }

    @Test
    fun unreadOnlyFiltersTheStarredFilterTheSameAsEveryOtherFilter() = runTest {
        db.insertFeed("f1")
        // Starred-but-unread is a state sync merge can genuinely produce — read/star are merged
        // independently (see MergeSql / db-schema.md) — so the toggle must not special-case Starred.
        db.insertArticle("a1", "f1", isRead = 0L, isStarred = 1L)
        db.insertArticle("a2", "f1", isRead = 1L, isStarred = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()

        assertEquals(setOf("a1", "a2"), vm.articles.value.map { it.id }.toSet())

        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("a1"), vm.articles.value.map { it.id })
    }

    @Test
    fun unreadOnlyIsScopedIndependentlyForTheStarredFilter() = runTest {
        db.insertFeed("f1")
        // Most starred articles are already read by the time they're starred, so a global toggle
        // inherited from the feed list would leave the Starred view looking empty.
        db.insertArticle("a1", "f1", isRead = 1L, isStarred = 1L)
        val vm = newViewModel()
        subscribeAll(vm)

        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()
        assertTrue(vm.unreadOnly.value)

        // Switching to Starred does not inherit the feed list's "unread only" state — it starts
        // at its own (unset) default, so the already-read starred article is still shown.
        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()
        assertFalse(vm.unreadOnly.value)
        assertEquals(listOf("a1"), vm.articles.value.map { it.id })

        // Turning it on within Starred filters correctly, and does not touch the feed list's toggle.
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()
        assertTrue(vm.unreadOnly.value)
        assertEquals(emptyList(), vm.articles.value.map { it.id })

        // Switching back to All restores the feed list's own (still-on) toggle state.
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        assertTrue(vm.unreadOnly.value)
    }

    @Test
    fun setUnreadOnlyOnTheStarredFilterPersistsSeparatelyFromTheSharedToggle() = runTest {
        val store = LocalSettingsStore(dirOverride = dir)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()

        vm.setUnreadOnly(true)

        assertEquals(true, store.load().lastUnreadOnlyStarred)
        assertNull(store.load().lastUnreadOnly)
    }

    @Test
    fun restartRestoresUnreadOnlyStarredIndependentlyFromTheSharedToggle() = runTest {
        val vm1 = newViewModel()
        subscribeAll(vm1)
        vm1.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()
        vm1.setUnreadOnly(true)

        val vm2 = newViewModel()
        subscribeAll(vm2)
        vm2.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()
        assertTrue(vm2.unreadOnly.value)

        vm2.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        assertFalse(vm2.unreadOnly.value)
    }

    @Test
    fun searchInheritsUnderlyingFilterUnreadOnlyState() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Kotlin One", content = "kotlin content", isRead = 1L)
        ftsManagerIndexed(driver)
        val vm = newViewModel()
        subscribeAll(vm)

        // All filter with unread-only on: search inherits it.
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()
        assertTrue(vm.unreadOnly.value)

        vm.setSearchBarVisible(true)
        testScheduler.advanceUntilIdle()
        vm.setSearchQuery("Kotlin")
        advanceForSearchDebounce()
        assertTrue(vm.unreadOnly.value)
        assertEquals(emptyList(), vm.searchResults.value.map { it.article.id })

        // Switch to Starred filter with its own unread-only on: search inherits Starred's toggle.
        vm.setSearchBarVisible(false)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()
        assertTrue(vm.unreadOnly.value)

        vm.setSearchBarVisible(true)
        testScheduler.advanceUntilIdle()
        vm.setSearchQuery("Kotlin")
        advanceForSearchDebounce()
        assertTrue(vm.unreadOnly.value)
    }

    @Test
    fun setUnreadOnlyWhileSearchingWritesToUnderlyingFilterKey() = runTest {
        val store = LocalSettingsStore(dirOverride = dir)
        val vm = newViewModel()
        subscribeAll(vm)

        // Searching on All writes to lastUnreadOnly.
        vm.setSearchBarVisible(true)
        vm.setSearchQuery("Kotlin")
        advanceForSearchDebounce()
        vm.setUnreadOnly(true)

        assertEquals(true, store.load().lastUnreadOnly)
        assertNull(store.load().lastUnreadOnlyStarred)

        // Searching on Starred writes to lastUnreadOnlyStarred.
        vm.setSearchBarVisible(false)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()
        vm.setSearchBarVisible(true)
        vm.setSearchQuery("Kotlin")
        advanceForSearchDebounce()
        vm.setUnreadOnly(true)

        assertEquals(true, store.load().lastUnreadOnlyStarred)
    }

    @Test
    fun restartRestoresUnderlyingFilterToggleUsedBySearch() = runTest {
        val vm1 = newViewModel()
        subscribeAll(vm1)
        vm1.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()
        vm1.setSearchBarVisible(true)
        vm1.setSearchQuery("Kotlin")
        advanceForSearchDebounce()
        assertTrue(vm1.unreadOnly.value)

        val vm2 = newViewModel()
        subscribeAll(vm2)
        vm2.setSearchBarVisible(true)
        vm2.setSearchQuery("Kotlin")
        advanceForSearchDebounce()
        assertTrue(vm2.unreadOnly.value)

        vm2.setSearchBarVisible(false)
        testScheduler.advanceUntilIdle()
        assertTrue(vm2.unreadOnly.value)
    }

    @Test
    fun setUnreadOnlyAndToggleSortFlipExposedState() = runTest {
        val vm = newViewModel()
        subscribeAll(vm)

        assertFalse(vm.unreadOnly.value)
        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()
        assertTrue(vm.unreadOnly.value)

        assertTrue(vm.newestFirst.value)
        vm.toggleSort()
        assertFalse(vm.newestFirst.value)
        vm.toggleSort()
        assertTrue(vm.newestFirst.value)
    }

    /**
     * The unread-only, sort and read-state pin inputs are pure display transforms over whatever the
     * article-list query returned, so only a filter change may re-execute that query. Guards against
     * putting them back into the `flatMapLatest` key, which made every selection re-run the whole
     * unbounded list query (invisible to behavioral assertions, but O(all articles) per click).
     */
    @Test
    fun displayOnlyChangesDoNotReExecuteTheArticleListQuery() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()

        val afterFilter = driver.listQueryExecutions
        vm.setUnreadOnly(true)
        vm.toggleSort()
        testScheduler.advanceUntilIdle()
        assertEquals(
            afterFilter,
            driver.listQueryExecutions,
            "unread-only and sort are display transforms and must not re-query",
        )

        // Selecting marks the article read, which does legitimately notify the articles table —
        // but exactly once, not once for the write plus once for the resulting pin.
        vm.selectArticle(db.articlesQueries.getById("a1").executeAsOne().toListRow())
        testScheduler.advanceUntilIdle()
        assertEquals(
            afterFilter + 1,
            driver.listQueryExecutions,
            "a selection should re-query only for its own mark-as-read write",
        )

        // A filter change must still switch queries.
        val beforeSwitch = driver.listQueryExecutions
        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()
        assertTrue(
            driver.listQueryExecutions > beforeSwitch,
            "changing the filter must re-execute the list query",
        )
    }

    @Test
    fun toggleSortReversesTheArticleListOrder() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 3L, createdAt = 3L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a3", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("a1", "a2", "a3"), vm.articles.value.map { it.id })

        vm.toggleSort()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("a3", "a2", "a1"), vm.articles.value.map { it.id })

        vm.toggleSort()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("a1", "a2", "a3"), vm.articles.value.map { it.id })
    }

    @Test
    fun oldestFirstOrderHoldsWithAPinnedArticleMergedIn() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 3L, createdAt = 3L)
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("a3", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        vm.setUnreadOnly(true)
        vm.toggleSort()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("a3", "a2", "a1"), vm.articles.value.map { it.id })

        // Selecting a2 marks it read; it stays pinned and keeps its oldest-first position.
        vm.selectArticle(db.articlesQueries.getById("a2").executeAsOne().toListRow())
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("a3", "a2", "a1"), vm.articles.value.map { it.id })
    }

    @Test
    fun legacySearchFilterDecodesToAll() {
        // "search" was Search's own encoding from when it was still a filter that could displace
        // the one being browsed. encode() no longer produces it (Search isn't an ArticleFilter any
        // more), but decode-only compatibility keeps an older-app-version persisted value from
        // resolving to null.
        assertEquals(ArticleFilter.All, decodeArticleFilter("search"))
    }

    @Test
    fun requestSearchFocusLatchesUntilConsumed() = runTest {
        val vm = newViewModel()

        assertEquals(false, vm.pendingSearchFocus.value)
        vm.requestSearchFocus()
        assertEquals(true, vm.pendingSearchFocus.value)
        // Deliberately not consumed here — this is the case a plain one-shot SharedFlow used to
        // drop silently when no collector existed yet (see requestSearchFocus's own KDoc): the
        // latch must still be true for whatever field composes and collects it later.
        assertEquals(true, vm.pendingSearchFocus.value)
    }

    @Test
    fun consumeSearchFocusRequestClearsTheLatch() = runTest {
        val vm = newViewModel()

        vm.requestSearchFocus()
        assertEquals(true, vm.pendingSearchFocus.value)
        vm.consumeSearchFocusRequest()
        assertEquals(false, vm.pendingSearchFocus.value)
    }

    @Test
    fun collapsingTheSearchBarDropsAnUnconsumedFocusRequest() = runTest {
        val vm = newViewModel()
        subscribeAll(vm)

        vm.setSearchBarVisible(true)
        vm.requestSearchFocus()
        assertEquals(true, vm.pendingSearchFocus.value)

        // Closing the bar before any field consumed the request must drop it — otherwise it would
        // steal focus at whatever unrelated field appears next.
        vm.setSearchBarVisible(false)
        assertEquals(false, vm.pendingSearchFocus.value)
    }

    @Test
    fun selectFilterNeverTouchesAPendingSearchFocusRequest() = runTest {
        val vm = newViewModel()
        subscribeAll(vm)

        vm.setSearchBarVisible(true)
        vm.requestSearchFocus()
        assertEquals(true, vm.pendingSearchFocus.value)

        // Search is orthogonal to the filter now, so switching feeds while the bar is open must not
        // disturb a focus request still waiting to be consumed — only setSearchBarVisible(false)
        // (closing the bar) does that.
        vm.selectFilter(ArticleFilter.Feed("f1"))
        assertEquals(true, vm.pendingSearchFocus.value)
    }

    @Test
    fun setSearchQueryDoesNotChangeTheFilter() = runTest {
        val vm = newViewModel()
        subscribeAll(vm)

        assertEquals(ArticleFilter.All, vm.filter.value)

        // Typing narrows whatever filter is already selected rather than switching to one of its
        // own — the whole point of search being orthogonal to ArticleFilter.
        vm.setSearchQuery("ko")
        assertEquals(ArticleFilter.All, vm.filter.value)
        assertEquals("ko", vm.searchQuery.value)

        vm.selectFilter(ArticleFilter.Feed("f1"))
        assertEquals(ArticleFilter.Feed("f1"), vm.filter.value)
        // The query survives the filter switch — it now narrows the new filter instead.
        assertEquals("ko", vm.searchQuery.value)
    }

    @Test
    fun currentArticlesSwitchesSourceToSearchResultsWhileSearchActive() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1")
        db.insertArticle("a2", "f1")

        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        // Not searching: currentArticles (used by J/K/arrow navigation) mirrors the feed-backed list.
        assertEquals(setOf("a1", "a2"), vm.currentArticles().map { it.id }.toSet())

        // Once searchActive (bar open + non-empty query), it draws from searchResults instead —
        // empty here (no FTS index set up), which proves the source switched away from the feed
        // list. (Real FTS hit ranking is covered by FtsSearchTest.)
        vm.setSearchBarVisible(true)
        vm.setSearchQuery("kotlin")
        testScheduler.advanceUntilIdle()
        assertEquals(emptyList(), vm.currentArticles())
    }

    @Test
    fun articlesDoesNotBrieflyGoEmptyWhenSearchEnds() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1")
        db.insertArticle("a2", "f1")

        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        assertEquals(setOf("a1", "a2"), vm.articles.value.map { it.id }.toSet())

        vm.setSearchBarVisible(true)
        vm.setSearchQuery("kotlin")
        testScheduler.advanceUntilIdle()

        // Exiting search must not cancel/restart the underlying watchArticles(f) query — `articles`
        // should already hold the correct list the instant search ends, with no async gap.
        // Deliberately no advanceUntilIdle() call before this assertion.
        vm.setSearchQuery("")
        assertEquals(setOf("a1", "a2"), vm.articles.value.map { it.id }.toSet())
    }

    @Test
    fun legacySearchFilterRestoresToAllOnRestart() = runTest {
        // Simulates a user who had the removed ArticleFilter.Search selected before upgrading (back
        // when it was still a filter of its own): the persisted "search" lastFilter must not
        // restore into an empty view, since the query text was never persisted.
        val store = LocalSettingsStore(dirOverride = dir)
        store.save(store.load().copy(lastFilter = "search"))

        val vm = newViewModel()

        assertEquals(ArticleFilter.All, vm.filter.value)
    }

    @Test
    fun theSearchQuerySurvivesAFilterSwitch() = runTest {
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Feed("f1"))
        vm.setSearchQuery("kotlin")

        vm.selectFilter(ArticleFilter.Feed("f2"))

        assertEquals("kotlin", vm.searchQuery.value)
    }

    /**
     * Lets [HomeViewModel.setSearchQuery]'s [SEARCH_DEBOUNCE_MS] debounce elapse in virtual time.
     * The view model's background dispatcher is an `UnconfinedTestDispatcher` on the shared test
     * scheduler (see [newViewModel]), so the debounce's `delay()` is a [Delay] the scheduler
     * controls; advancing past it and draining runs the FTS query + StateFlow update too.
     */
    private fun TestScope.advanceForSearchDebounce() {
        testScheduler.advanceUntilIdle()
        testScheduler.advanceTimeBy(SEARCH_DEBOUNCE_MS + 1)
        testScheduler.advanceUntilIdle()
    }

    /**
     * Lets an active search re-run after an article write: the change signal is debounced by
     * [SEARCH_ARTICLE_CHANGE_DEBOUNCE_MS], elapsed here in virtual time like the query debounce above.
     */
    private fun TestScope.advanceForArticleChangeDebounce() {
        testScheduler.advanceUntilIdle()
        testScheduler.advanceTimeBy(SEARCH_ARTICLE_CHANGE_DEBOUNCE_MS + 1)
        testScheduler.advanceUntilIdle()
    }

    @Test
    fun searchingIsTrueWhileDebouncedResultsAreStillPendingThenFalse() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Kotlin One", content = "kotlin content", isRead = 0L)
        ftsManagerIndexed(driver)
        val vm = newViewModel()
        subscribeAll(vm)
        backgroundScope.launch { vm.searching.collect {} }

        // A valid query is typed but the debounced FTS results haven't arrived yet.
        vm.setSearchQuery("Kotlin")
        // runCurrent, not advanceUntilIdle: the latter would also elapse the debounce.
        testScheduler.runCurrent()
        assertTrue(vm.searching.value)

        // Once the debounce elapses and the search runs, searching clears and results appear.
        advanceForSearchDebounce()
        assertFalse(vm.searching.value)
        assertEquals(listOf("a1"), vm.searchResults.value.map { it.article.id })

        // Too-short (1-character) query has no usable terms, so it's not "searching" (shows the
        // too-short hint) — SEARCH_MIN_TERM_LENGTH is 2, so "a" alone is dropped by parseSearchQuery.
        vm.setSearchQuery("a")
        testScheduler.advanceUntilIdle()
        assertFalse(vm.searching.value)
    }

    @Test
    fun excludedOnlyQueryIsActiveButSearchesNothing() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Kotlin One", content = "kotlin content")
        ftsManagerIndexed(driver)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.setSearchBarVisible(true)

        vm.setSearchQuery("-ads")
        testScheduler.advanceUntilIdle()
        assertTrue(vm.searchActive.value)
        assertFalse(vm.searching.value)
        assertTrue(vm.searchResults.value.isEmpty())
        assertEquals(SearchQueryKind.EXCLUDED_ONLY, vm.searchQueryKind.value)

        vm.setSearchQuery("Kotlin -ads")
        advanceForSearchDebounce()
        assertEquals(SearchQueryKind.SEARCHABLE, vm.searchQueryKind.value)
        assertEquals(listOf("a1"), vm.searchResults.value.map { it.article.id })

        vm.setSearchQuery("a")
        assertEquals(SearchQueryKind.EMPTY, vm.searchQueryKind.value)
    }

    @Test
    fun anExcludedOnlyQueryHidesThePreviousResultsBeforeTheDebounce() = runTest {
        assertPreviousResultsHiddenBeforeTheDebounce("-ads")
    }

    @Test
    fun aTooShortQueryHidesThePreviousResultsBeforeTheDebounce() = runTest {
        assertPreviousResultsHiddenBeforeTheDebounce("a")
    }

    /**
     * Turning a searchable query into one that searches nothing ([query]) hides the previous results at
     * once — not only after the debounced search empties them — from every consumer of "what is shown":
     * the list, the pager, keyboard navigation, "Mark all read" and "Hide Read Articles". The test
     * scheduler is never advanced past [SEARCH_DEBOUNCE_MS] after the query change, so the stale snapshot
     * is still in place for every assertion.
     */
    private fun TestScope.assertPreviousResultsHiddenBeforeTheDebounce(query: String) {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Kotlin One", content = "kotlin content", isRead = 0L, publishedAt = 3L)
        db.insertArticle("a2", "f1", title = "Kotlin Two", content = "kotlin content", isRead = 0L, publishedAt = 2L)
        db.insertArticle("a3", "f1", title = "Kotlin Three", content = "kotlin content", isRead = 0L, publishedAt = 1L)
        ftsManagerIndexed(driver)
        val vm = newViewModel()
        subscribeAll(vm)
        backgroundScope.launch { vm.searchResultsWithFilter.collect {} }
        backgroundScope.launch { vm.searchListDisplay.collect {} }
        backgroundScope.launch { vm.canHideRead.collect {} }
        vm.setSearchBarVisible(true)
        vm.setUnreadOnly(true)
        vm.setSearchQuery("Kotlin")
        advanceForSearchDebounce()
        vm.selectArticle(vm.searchResults.value.single { it.article.id == "a1" }.article)
        testScheduler.advanceUntilIdle()
        vm.selectArticle(vm.searchResults.value.single { it.article.id == "a2" }.article)
        testScheduler.advanceUntilIdle()
        assertEquals(setOf("a1", "a2", "a3"), vm.currentArticles().map { it.id }.toSet())
        assertTrue(vm.canHideRead.value, "a1 is a read row other than the selection")

        vm.setSearchQuery(query)
        // runCurrent only: advancing time would let the debounced search empty the snapshot itself.
        testScheduler.runCurrent()

        assertTrue(vm.searchActive.value)
        assertEquals(emptyList(), vm.currentArticles())
        assertEquals(emptyList(), vm.pagerArticles.value)
        assertEquals(emptyList(), vm.searchListDisplay.value.rows)
        assertEquals(emptyList(), vm.searchResultsWithFilter.value.rows)
        assertEquals(emptyList(), vm.searchResults.value)
        assertFalse(vm.canHideRead.value)
        assertFalse(vm.canSelectNext())

        vm.selectNext()
        vm.markAllRead()
        testScheduler.runCurrent()

        assertEquals("a2", vm.selectedArticle.value?.id, "nothing is shown to move to")
        assertEquals(0L, dbIsRead("a3"), "mark all read marks no hidden row")
    }

    /**
     * While a selection's body is still loading, an excluded-only query hides the list — but the
     * reader's read/unread toggle still acts on that selection, and its write lands.
     */
    @Test
    fun theReadToggleStillActsOnALoadingSelectionUnderAnExcludedOnlyQuery() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Kotlin One", content = "kotlin content", isRead = 0L)
        ftsManagerIndexed(driver)
        // Background work (the body lookup included) waits for the scheduler, so the selection below
        // stays loading until the test pumps it.
        val vm = newViewModel(dispatcher = StandardTestDispatcher(testScheduler))
        subscribeAll(vm)
        vm.setSearchBarVisible(true)
        vm.setSearchQuery("Kotlin")
        advanceForSearchDebounce()
        val row = vm.searchResults.value.single().article

        vm.selectArticle(row)
        vm.setSearchQuery("-ads")
        assertEquals(emptyList(), vm.currentArticles())
        assertEquals(null, vm.selectedArticle.value?.id, "the body is still loading")

        vm.toggleReadSelected()
        testScheduler.advanceUntilIdle()

        assertEquals(0L, dbIsRead("a1"), "the toggle undid the selection's read")
        assertEquals("a1", vm.selectedArticle.value?.id)
    }

    @Test
    fun searchResultsFilterToUnreadOnlyWhenToggled() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Kotlin One", content = "kotlin content", isRead = 0L)
        db.insertArticle("a2", "f1", title = "Kotlin Two", content = "kotlin content", isRead = 1L)
        ftsManagerIndexed(driver)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.setSearchQuery("Kotlin")
        advanceForSearchDebounce()

        assertEquals(setOf("a1", "a2"), vm.searchResults.value.map { it.article.id }.toSet())

        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("a1"), vm.searchResults.value.map { it.article.id })
    }

    @Test
    fun selectingSearchResultKeepsItPinnedAndVisibleUnderUnreadOnlyAfterBeingMarkedRead() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Kotlin One", content = "kotlin content", isRead = 0L)
        db.insertArticle("a2", "f1", title = "Kotlin Two", content = "kotlin content", isRead = 0L)
        ftsManagerIndexed(driver)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.setSearchQuery("Kotlin")
        vm.setUnreadOnly(true)
        advanceForSearchDebounce()
        assertEquals(setOf("a1", "a2"), vm.searchResults.value.map { it.article.id }.toSet())

        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        testScheduler.advanceUntilIdle()

        // a1 is now read (selecting always marks read immediately) but stays visible because it's pinned.
        assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_read)
        assertEquals(setOf("a1", "a2"), vm.searchResults.value.map { it.article.id }.toSet())
    }

    /**
     * Unlike a filter switch, a query change does not start a fresh browsing context — it narrows
     * the *same* one (see [HomeViewModel.setSearchQuery]'s own KDoc). A pin set under the previous
     * query must therefore survive: `search_text` no longer matching the new query is exactly the
     * "pinned but no longer in the raw results" case [searchResults] deliberately does *not* merge
     * back in (unlike the base `articles` list), so an old query's pin cannot resurface a stale
     * result under the new one.
     */
    @Test
    fun changingSearchQueryKeepsPinnedReadStates() = runTest {
        db.insertFeed("f1")
        // a1 matches both queries, a2 only "Kotlin", a3 only "Java".
        db.insertArticle("a1", "f1", title = "Kotlin and Java", content = "kotlin java", isRead = 0L)
        db.insertArticle("a2", "f1", title = "Kotlin Only", content = "kotlin", isRead = 0L)
        db.insertArticle("a3", "f1", title = "Java Only", content = "java", isRead = 0L)
        ftsManagerIndexed(driver)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.setSearchBarVisible(true)
        vm.setSearchQuery("Kotlin")
        vm.setUnreadOnly(true)
        advanceForSearchDebounce()
        assertEquals(setOf("a1", "a2"), vm.searchResults.value.map { it.article.id }.toSet())

        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        testScheduler.advanceUntilIdle()

        // a1 is read but pinned, so it stays visible under unread-only.
        assertEquals(setOf("a1", "a2"), vm.searchResults.value.map { it.article.id }.toSet())

        // Change query: the pin survives. "Java"'s own raw results (a1, a3) still contain a1, and
        // the pin resolves its read state the same way it did under "Kotlin" — so a1 stays visible.
        vm.setSearchQuery("Java")
        advanceForSearchDebounce()
        assertEquals(setOf("a1", "a3"), vm.searchResults.value.map { it.article.id }.toSet())
    }

    /**
     * The same survival, but with the query changed while the selected article's body is still
     * loading — unlike a filter switch, [HomeViewModel.setSearchQuery] no longer bumps the
     * browsing epoch, so the in-flight [HomeViewModel.selectArticle] completes and pins normally
     * rather than being vetoed as belonging to a since-abandoned context.
     */
    @Test
    fun changingSearchQueryKeepsAPinWhoseBodyIsStillLoading() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Kotlin and Java", content = "kotlin java", isRead = 0L)
        db.insertArticle("a2", "f1", title = "Kotlin Only", content = "kotlin", isRead = 0L)
        ftsManagerIndexed(driver)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.setSearchBarVisible(true)
        vm.setSearchQuery("Kotlin")
        advanceForSearchDebounce()
        assertEquals(setOf("a1", "a2"), vm.searchResults.value.map { it.article.id }.toSet())

        // No pump between the selection and the query change: a1's body load spans both.
        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        vm.setSearchQuery("Java")
        advanceForSearchDebounce()

        // a1 (the only "Java" match) landed its pin despite the query changing mid-load.
        assertEquals(listOf("a1"), vm.searchResults.value.map { it.article.id })
        assertEquals(1L, vm.searchResults.value.single().article.is_read)
    }

    @Test
    fun markAllReadWhileSearchingMarksOnlyUnreadMatchesAndKeepsSelectedOnePinned() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Kotlin One", content = "kotlin content", isRead = 0L)
        db.insertArticle("a2", "f1", title = "Kotlin Two", content = "kotlin content", isRead = 0L)
        db.insertArticle("a3", "f1", title = "Kotlin Three", content = "kotlin content", isRead = 0L)
        ftsManagerIndexed(driver)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.setSearchBarVisible(true)
        vm.setSearchQuery("Kotlin")
        vm.setUnreadOnly(true)
        advanceForSearchDebounce()
        assertEquals(setOf("a1", "a2", "a3"), vm.searchResults.value.map { it.article.id }.toSet())

        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        testScheduler.advanceUntilIdle()

        vm.markAllRead()
        testScheduler.advanceUntilIdle()

        assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_read)
        assertEquals(1L, db.articlesQueries.getById("a2").executeAsOne().is_read)
        assertEquals(1L, db.articlesQueries.getById("a3").executeAsOne().is_read)
        // All three were visible unread matches, so all are pinned in their read state and remain
        // visible under unread-only until the filter or query changes.
        assertEquals(listOf("a1", "a2", "a3"), vm.searchResults.value.map { it.article.id })
    }

    @Test
    fun markAllReadWhileSearchingDoesNotAffectUnreadArticlesOutsideTheMatch() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Kotlin One", content = "kotlin content", isRead = 0L)
        db.insertArticle("other", "f1", title = "Something else", content = "unrelated content", isRead = 0L)
        ftsManagerIndexed(driver)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.setSearchBarVisible(true)
        vm.setSearchQuery("Kotlin")
        advanceForSearchDebounce()
        assertEquals(listOf("a1"), vm.searchResults.value.map { it.article.id })

        vm.markAllRead()
        testScheduler.advanceUntilIdle()

        assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_read)
        // "other" never matched the search, so marking read while searching must not touch it —
        // proving this isn't a blanket mark-everything-read fallback.
        assertEquals(0L, db.articlesQueries.getById("other").executeAsOne().is_read)
    }

    @Test
    fun markAllReadAfterMarkSelectedUnreadWhileSearchingMarksSelectedArticleRead() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Kotlin One", content = "kotlin content")
        ftsManagerIndexed(driver)
        // Use a controllable dispatcher so toggleReadSelected()'s unread write stays queued until
        // markAllRead() has already inspected the stale search snapshot.
        val vm = newViewModel(dbWriteDispatcher = StandardTestDispatcher(testScheduler))
        subscribeAll(vm)
        vm.setSearchBarVisible(true)
        vm.setSearchQuery("Kotlin")
        advanceForSearchDebounce()

        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        testScheduler.advanceUntilIdle()
        assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_read)

        vm.toggleReadSelected()
        // Do not advance: the unread DB write is still queued and _rawSearchResults still reflects
        // the pre-unread snapshot, so markAllRead() must not treat the operation as a no-op.
        vm.markAllRead()
        testScheduler.advanceUntilIdle()

        assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_read)
        assertEquals(1L, vm.selectedArticle.value?.is_read)
    }

    @Test
    fun markAllReadWhileSearchingDoesNotMarkStaleSelectedArticleOutsideResults() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Kotlin One", content = "kotlin content", isRead = 0L)
        db.insertArticle("a2", "f1", title = "Something else", content = "other content", isRead = 0L)
        ftsManagerIndexed(driver)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.setSearchBarVisible(true)
        vm.setSearchQuery("Kotlin")
        advanceForSearchDebounce()
        assertEquals(listOf("a1"), vm.searchResults.value.map { it.article.id })

        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        testScheduler.advanceUntilIdle()
        assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_read)

        // Make the selected article unread again, then change the query so it falls outside the results.
        vm.toggleReadSelected()
        testScheduler.advanceUntilIdle()
        vm.setSearchQuery("other")
        advanceForSearchDebounce()
        assertEquals(listOf("a2"), vm.searchResults.value.map { it.article.id })
        assertEquals("a1", vm.selectedArticle.value?.id)
        assertEquals(0L, vm.selectedArticle.value?.is_read)

        vm.markAllRead()
        testScheduler.advanceUntilIdle()

        // a2 is the only visible unread match and must be marked read.
        assertEquals(1L, db.articlesQueries.getById("a2").executeAsOne().is_read)
        // a1 is no longer in the search results, so markAllRead must not touch it.
        assertEquals(0L, db.articlesQueries.getById("a1").executeAsOne().is_read)
        assertEquals(0L, vm.selectedArticle.value?.is_read)
    }

    @Test
    fun toggleSortHasNoEffectOnSearchResultsOrdering() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Zzz Kotlin", content = "kotlin kotlin kotlin filler padding words")
        db.insertArticle("a2", "f1", title = "Kotlin", content = "kotlin")
        ftsManagerIndexed(driver)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.setSearchBarVisible(true)
        vm.setSearchQuery("Kotlin")
        advanceForSearchDebounce()
        val before = vm.searchResults.value.map { it.article.id }
        assertEquals(2, before.size)

        vm.toggleSort()
        testScheduler.advanceUntilIdle()

        assertFalse(vm.newestFirst.value)
        // The relevance-rank order is unaffected by the (search-irrelevant) sort toggle.
        assertEquals(before, vm.searchResults.value.map { it.article.id })
    }

    @Test
    fun toggleReadInSearchUpdatesSearchResults() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Kotlin One", content = "kotlin content", isRead = 0L)
        ftsManagerIndexed(driver)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.setSearchQuery("Kotlin")
        advanceForSearchDebounce()

        assertEquals(0L, vm.searchResults.value.single().article.is_read)

        vm.toggleRead(db.articlesQueries.getById("a1").executeAsOne().toListRow())
        testScheduler.advanceUntilIdle()

        assertEquals(1L, vm.searchResults.value.single().article.is_read)
    }

    @Test
    fun toggleStarInSearchUpdatesSearchResults() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Kotlin One", content = "kotlin content")
        ftsManagerIndexed(driver)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.setSearchQuery("Kotlin")
        advanceForSearchDebounce()

        assertEquals(0L, vm.searchResults.value.single().article.is_starred)

        vm.toggleStar(db.articlesQueries.getById("a1").executeAsOne().toListRow())
        advanceForArticleChangeDebounce()

        assertEquals(1L, vm.searchResults.value.single().article.is_starred)
    }

    @Test
    fun starAfterReadInSearchKeepsStarVisible() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Kotlin One", content = "kotlin content", isRead = 0L)
        ftsManagerIndexed(driver)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.setSearchQuery("Kotlin")
        advanceForSearchDebounce()

        // Read the result first: this pins it (is_read=1) with its is_starred snapshot (0).
        vm.selectArticle(vm.searchResults.value.single().article)
        testScheduler.advanceUntilIdle()
        assertEquals(1L, vm.searchResults.value.single().article.is_read)

        // Star the already-read result: the stale pinned snapshot must not hide the fresh star.
        vm.toggleStar(vm.searchResults.value.single().article)
        advanceForArticleChangeDebounce()

        val result = vm.searchResults.value.single().article
        assertEquals(1L, result.is_starred)
        assertEquals(1L, result.is_read)
    }

    @Test
    fun aBurstOfArticleChangesReRunsAnActiveSearchOnce() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Kotlin One", content = "kotlin content")
        ftsManagerIndexed(driver)
        val counting = SearchCountingSqlDriver(driver)
        val vm = newViewModel(ftsDriver = counting)
        subscribeAll(vm)
        vm.setSearchQuery("Kotlin")
        advanceForSearchDebounce()
        assertEquals(listOf("a1"), vm.searchResults.value.map { it.article.id })
        counting.matchQueries = 0

        // Several commits in quick succession, as a refresh lands one per fetched feed.
        repeat(5) { i -> db.insertArticle("b$i", "f1", title = "Other $i") }
        // runCurrent, not advanceUntilIdle: the latter would also elapse the debounce.
        testScheduler.runCurrent()
        assertEquals(0, counting.matchQueries)

        // One millisecond short of the debounce window, the search still must not have run.
        testScheduler.advanceTimeBy(SEARCH_ARTICLE_CHANGE_DEBOUNCE_MS - 1)
        assertEquals(0, counting.matchQueries)

        // Exactly at the window's end the rerun is due; runCurrent runs what advanceTimeBy leaves at the target time.
        testScheduler.advanceTimeBy(1)
        testScheduler.runCurrent()
        assertEquals(1, counting.matchQueries)

        // Draining everything still leaves exactly one rerun for the whole burst.
        advanceForArticleChangeDebounce()
        assertEquals(1, counting.matchQueries)
    }

    @Test
    fun aBurstOfKeystrokesRunsTheSearchOnceAfterTheQueryDebounce() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Kotlin One", content = "kotlin content")
        ftsManagerIndexed(driver)
        val counting = SearchCountingSqlDriver(driver)
        val vm = newViewModel(ftsDriver = counting)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        counting.matchQueries = 0

        vm.setSearchQuery("Kot")
        testScheduler.advanceTimeBy(SEARCH_DEBOUNCE_MS - 50)
        vm.setSearchQuery("Kotl")
        testScheduler.advanceTimeBy(SEARCH_DEBOUNCE_MS - 50)
        vm.setSearchQuery("Kotlin")
        // Each keystroke restarted the window, so nothing has run yet.
        testScheduler.advanceTimeBy(SEARCH_DEBOUNCE_MS - 1)
        assertEquals(0, counting.matchQueries)
        assertTrue(vm.searchResults.value.isEmpty())

        testScheduler.advanceTimeBy(2)
        testScheduler.runCurrent()
        assertEquals(1, counting.matchQueries)
        assertEquals(listOf("a1"), vm.searchResults.value.map { it.article.id })
    }

    @Test
    fun syncAndRefreshAllDelegateWithoutThrowingWhenCloudDisconnected() = runTest {
        db.insertFeed("f1")
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        vm.sync()
        testScheduler.advanceUntilIdle()

        refreshAllAndSettle(vm)
        // No exception thrown; reaching here is the assertion.
    }

    @Test
    fun refreshAllRaisesTrayNotificationWhenNewArticlesArrive() = runTest {
        db.insertFeed("f1")
        val notifier = NewArticleNotifier()
        val tray = mutableListOf<String>()
        // Plain launch (not backgroundScope): a SharedFlow needs an actively-collecting subscriber
        // to observe an emission at all (unlike a StateFlow's cached .value, which subscribeAll's
        // helpers rely on elsewhere in this file), and this scope's advanceUntilIdle() below reliably
        // pumps it, matching NewArticleNotifierTest's established pattern.
        val trayJob = launch { notifier.trayEvents.collect { tray.add(it) } }
        val activityCenter = ActivityCenter()
        val vm = newViewModel(
            feedFetcher = fetcherWith(StandardTestDispatcher(testScheduler)) { respond(RSS, HttpStatusCode.OK) },
            newArticleNotifier = notifier,
            activityCenter = activityCenter,
        )
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        vm.refreshAll()
        // The fetch runs on an engine with no test dispatcher (it hops onto Ktor's real MockEngine
        // dispatcher, off the virtual scheduler), so pumpUntil alternates drains with short real yields
        // and fails if the tray event never lands.
        pumpUntil { tray.isNotEmpty() }

        // The single fetched article (guid g1) is reported via the fake NotificationMessages
        // as "new:1"; this proves manual refresh now reaches the tray, not just the background loop.
        assertEquals(listOf("new:1"), tray)
        trayJob.cancel()
    }

    /**
     * `cloudConnected` is the shared [ManualSync.connected] — the same connection state "Sync now"
     * is gated on — rather than a secret-store read of Home's own.
     */
    @Test
    fun cloudConnectedMirrorsTheSharedManualSyncConnectedState() = runTest {
        val manualSync = FakeManualSync(connected = false)
        val vm = newViewModel(manualSync = manualSync)
        assertFalse(vm.cloudConnected.value)

        manualSync.connected.value = true

        assertTrue(vm.cloudConnected.value)
    }

    /**
     * Why "Sync now" is disabled comes from the shared [ManualSync.disabledByAuth], so every UI's
     * tooltip reads one decision instead of combining flags of its own.
     */
    @Test
    fun syncDisabledByAuthMirrorsTheSharedManualSync() = runTest {
        val manualSync = FakeManualSync()
        val vm = newViewModel(manualSync = manualSync)
        assertFalse(vm.syncDisabledByAuth.value)

        manualSync.disabledByAuth.value = true

        assertTrue(vm.syncDisabledByAuth.value)
    }

    @Test
    fun unsubscribeFeedResetsFilterWhenViewingThatFeed() = runTest {
        db.insertFeed("f1")
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        val feed = db.feedsQueries.getById("f1").executeAsOne()
        vm.selectFilter(ArticleFilter.Feed("f1"))

        vm.unsubscribeFeed(feed.id)
        // Falls back once the write has landed and the feed list has stopped showing it.
        testScheduler.advanceUntilIdle()

        assertEquals(ArticleFilter.All, vm.filter.value)
        assertNotNull(db.feedsQueries.getById("f1").executeAsOne().deleted_at)
    }

    @Test
    fun unsubscribeFeedLeavesFilterAloneWhenViewingSomethingElse() = runTest {
        db.insertFeed("f1")
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.All)

        vm.unsubscribeFeed("f1")

        assertEquals(ArticleFilter.All, vm.filter.value)
    }

    // --- Feed-list writes run on dbWriteDispatcher, never on the caller's (UI) thread ---

    @Test
    fun unsubscribeFeedWritesOnTheDbWriteDispatcherAndResetsTheFilterOnlyOnceItLands() = runTest {
        db.insertFeed("f1")
        val writes = HoldingDispatcher()
        val vm = newViewModel(dbWriteDispatcher = writes)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Feed("f1"))
        writes.hold()

        vm.unsubscribeFeed("f1")

        // While the DB write waits for the write dispatcher, the feed stays selected.
        assertEquals(ArticleFilter.Feed("f1"), vm.filter.value)
        assertNull(db.feedsQueries.getById("f1").executeAsOne().deleted_at)

        writes.release()
        testScheduler.advanceUntilIdle()

        assertNotNull(db.feedsQueries.getById("f1").executeAsOne().deleted_at)
        assertEquals(ArticleFilter.All, vm.filter.value)
    }

    @Test
    fun anUnsubscribeWhoseWriteFailedIsReportedAndKeepsTheFeedAndItsArticleOpen() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1")
        val notifications = NotificationCenter()
        val vm = newViewModel(localWriteFailureReporter = LocalWriteFailureReporter(notifications, Clock { 0L }))
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Feed("f1"))
        testScheduler.advanceUntilIdle()
        vm.selectArticle(vm.articles.value.single())
        testScheduler.advanceUntilIdle()
        lookups.failExecute = { it.startsWith("UPDATE feeds SET deleted_at") }

        vm.unsubscribeFeed("f1")
        testScheduler.advanceUntilIdle()
        lookups.failExecute = null

        assertNull(db.feedsQueries.getById("f1").executeAsOne().deleted_at)
        assertEquals(ArticleFilter.Feed("f1"), vm.filter.value)
        assertEquals("a1", vm.selectedArticle.value?.id)
        assertEquals(1, notifications.items.value.size)
    }

    @Test
    fun renameFeedWritesOnTheDbWriteDispatcher() = runTest {
        db.insertFeed("f1")
        val writes = HoldingDispatcher()
        val vm = newViewModel(dbWriteDispatcher = writes)
        subscribeAll(vm)
        writes.hold()

        vm.renameFeed("f1", "Renamed")

        assertNull(db.feedsQueries.getById("f1").executeAsOne().custom_title)

        writes.release()

        assertEquals("Renamed", db.feedsQueries.getById("f1").executeAsOne().custom_title)
    }

    @Test
    fun feedListStructureActionsWriteOnTheDbWriteDispatcherInOrder() = runTest {
        db.insertFeed("f1", sortOrder = 0)
        db.insertFeed("f2", sortOrder = 1)
        db.insertTag("t1", "Old tag")
        db.insertTag("t2", "Doomed tag")
        db.insertFolder("d1", "Old folder", sortOrder = 0)
        db.insertFolder("d2", "Second folder", sortOrder = 1)
        db.insertFolder("d3", "Doomed folder", sortOrder = 2)
        val writes = HoldingDispatcher()
        val vm = newViewModel(dbWriteDispatcher = writes)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Tag("t2"))
        writes.hold()

        vm.renameTag("t1", "New tag")
        vm.setTagColor("t1", "#123456")
        vm.deleteTag("t2")
        vm.setFeedTag("f1", "t1", attached = true)
        vm.updateFolder("d1", "New folder")
        vm.reorderFolders("d2", "d1")
        vm.moveFeed("f2", "d1")
        vm.deleteFolder("d3")

        // Nothing has reached the DB yet, so the deleted tag is still selected.
        assertEquals(ArticleFilter.Tag("t2"), vm.filter.value)
        assertEquals("Old tag", db.tagsQueries.getById("t1").executeAsOne().name)
        assertNull(db.tagsQueries.getById("t2").executeAsOne().deleted_at)
        assertTrue(db.feed_tagsQueries.watchAllActive().executeAsList().isEmpty())
        assertEquals("Old folder", db.foldersQueries.getById("d1").executeAsOne().name)
        assertEquals(listOf("d1", "d2", "d3"), db.foldersQueries.watchAll().executeAsList().map { it.id })
        assertNull(db.feedsQueries.getById("f2").executeAsOne().folder_id)
        assertNull(db.foldersQueries.getById("d3").executeAsOne().deleted_at)
        // The writes wait in the ViewModel's serial feed-list queue, whose one consumer is held on
        // the write dispatcher with the first of them; the other seven wait behind it in the queue.
        assertEquals(1, writes.queuedCount)

        writes.release()
        testScheduler.advanceUntilIdle()

        // The tag's delete has landed and the list no longer shows it, so the selection fell back.
        assertEquals(ArticleFilter.All, vm.filter.value)
        assertEquals("New tag", db.tagsQueries.getById("t1").executeAsOne().name)
        assertEquals("#123456", db.tagsQueries.getById("t1").executeAsOne().color)
        assertNotNull(db.tagsQueries.getById("t2").executeAsOne().deleted_at)
        assertEquals(
            listOf("f1" to "t1"),
            db.feed_tagsQueries.watchAllActive().executeAsList().map { it.feed_id to it.tag_id },
        )
        assertEquals("New folder", db.foldersQueries.getById("d1").executeAsOne().name)
        assertEquals(listOf("d2", "d1"), db.foldersQueries.watchAll().executeAsList().map { it.id })
        assertEquals("d1", db.feedsQueries.getById("f2").executeAsOne().folder_id)
        assertNotNull(db.foldersQueries.getById("d3").executeAsOne().deleted_at)
    }

    /**
     * Feed-list writes land in the order they were made even when one of them has to wait: a move
     * held up on the feed placement lock must not let an unsubscribe made after it land first (and
     * the move then write its folder onto the unsubscribed row).
     */
    @Test
    fun feedListWritesLandInOrderWhileAnEarlierOneWaitsForThePlacementLock() = runTest {
        db.insertFolder("d1", "Kotlin")
        db.insertFeed("x")
        var now = 1000L
        val placement = Mutex()
        val vm = newViewModel(clock = Clock { ++now }, feedPlacementMutex = placement)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        placement.lock()

        vm.moveFeed("x", "d1")
        vm.unsubscribeFeed("x")

        placement.unlock()
        testScheduler.advanceUntilIdle()

        val row = db.feedsQueries.getById("x").executeAsOne()
        assertEquals("d1", row.folder_id)
        assertNotNull(row.deleted_at)
        val movedAt = assertNotNull(row.folder_updated_at)
        val unsubscribedAt = assertNotNull(row.deleted_updated_at)
        assertTrue(unsubscribedAt > movedAt, "unsubscribe ($unsubscribedAt) must land after the move ($movedAt)")
    }

    @Test
    fun createTagAndFolderWriteOnTheDbWriteDispatcher() = runTest {
        val writes = HoldingDispatcher()
        val vm = newViewModel(dbWriteDispatcher = writes)
        subscribeAll(vm)
        writes.hold()

        vm.createTag("Kotlin")
        vm.createFolder("Tech")

        assertTrue(db.tagsQueries.watchAll().executeAsList().isEmpty())
        assertTrue(db.foldersQueries.watchAll().executeAsList().isEmpty())

        writes.release()

        assertEquals(listOf("Kotlin"), db.tagsQueries.watchAll().executeAsList().map { it.name })
        assertEquals(listOf("Tech"), db.foldersQueries.watchAll().executeAsList().map { it.name })
    }

    @Test
    fun createTagAndFolderForAFeedApplyTheNewItemToIt() = runTest {
        db.insertFeed("f1")
        val vm = newViewModel()
        subscribeAll(vm)

        vm.createTag("Kotlin", attachToFeedId = "f1")
        vm.createFolder("Tech", moveFeedId = "f1")

        val tagId = db.tagsQueries.watchAll().executeAsList().single().id
        assertEquals(
            listOf("f1" to tagId),
            db.feed_tagsQueries.watchAllActive().executeAsList().map { it.feed_id to it.tag_id },
        )
        val folderId = db.foldersQueries.watchAll().executeAsList().single().id
        assertEquals(folderId, db.feedsQueries.getById("f1").executeAsOne().folder_id)
    }

    @Test
    fun deleteTagResetsFilterWhenViewingThatTag() = runTest {
        db.insertTag("t1", "Kotlin")
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Tag("t1"))

        vm.deleteTag("t1")
        // Falls back once the write has landed and the feed list has stopped showing it.
        testScheduler.advanceUntilIdle()

                assertEquals(ArticleFilter.All, vm.filter.value)
        assertNotNull(db.tagsQueries.getById("t1").executeAsOne().deleted_at)
    }

    @Test
    fun createTagWithBlankNameIsNoOp() = runTest {
        val vm = newViewModel()
        subscribeAll(vm)

        vm.createTag("   ")

        assertTrue(db.tagsQueries.watchAll().executeAsList().isEmpty())
    }

    @Test
    fun createTagWithValidNameCreatesTag() = runTest {
        val vm = newViewModel()
        subscribeAll(vm)

        vm.createTag("  Kotlin  ")

        assertEquals("Kotlin", db.tagsQueries.watchAll().executeAsList().single().name)
    }

    @Test
    fun renameTagWithBlankNameIsNoOp() = runTest {
        db.insertTag("t1", "Old")
        val vm = newViewModel()
        subscribeAll(vm)

        vm.renameTag("t1", "   ")

        assertEquals("Old", db.tagsQueries.getById("t1").executeAsOne().name)
    }

    @Test
    fun renameTagWithValidNameUpdatesTag() = runTest {
        db.insertTag("t1", "Old", color = "#111111")
        val vm = newViewModel()
        subscribeAll(vm)

        vm.renameTag("t1", "  New  ")

        assertEquals("New", db.tagsQueries.getById("t1").executeAsOne().name)
        assertEquals("#111111", db.tagsQueries.getById("t1").executeAsOne().color)
    }

    @Test
    fun createTagPropagatesColorToRepository() = runTest {
        val vm = newViewModel()
        subscribeAll(vm)

        vm.createTag("Kotlin", "#FF0000")

        assertEquals("#FF0000", db.tagsQueries.watchAll().executeAsList().single().color)
    }

    @Test
    fun setTagColorPropagatesColorToRepositoryWithoutLosingIt() = runTest {
        db.insertTag("t1", "Old")
        val vm = newViewModel()
        subscribeAll(vm)

        vm.setTagColor("t1", "#00FF00")

        // A non-null color passed to setTagColor must actually be persisted, not silently dropped
        // to null (the old hardcoded behavior before per-tag color selection existed).
        assertEquals("#00FF00", db.tagsQueries.getById("t1").executeAsOne().color)
        assertEquals("Old", db.tagsQueries.getById("t1").executeAsOne().name)
    }

    @Test
    fun deleteFolderResetsFilterWhenViewingThatFolder() = runTest {
        db.insertFolder("d1", "Kotlin")
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Folder("d1"))

        vm.deleteFolder("d1")
        // Falls back once the write has landed and the feed list has stopped showing it.
        testScheduler.advanceUntilIdle()

                assertEquals(ArticleFilter.All, vm.filter.value)
        assertNotNull(db.foldersQueries.getById("d1").executeAsOne().deleted_at)
    }

    @Test
    fun createFolderWithBlankNameIsNoOp() = runTest {
        val vm = newViewModel()
        subscribeAll(vm)

        vm.createFolder("   ")

        assertTrue(db.foldersQueries.watchAll().executeAsList().isEmpty())
    }

    @Test
    fun toggleFolderCollapsedPersistsToLocalSettings() = runTest {
        db.insertFolder("d1", "Kotlin")
        // A fresh reader (not the viewmodel's own cached SettingsRepository) verifies the write
        // actually reached disk (LocalSettingsStore.load() re-reads the file each call).
        val store = LocalSettingsStore(dirOverride = dir)
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        assertFalse("d1" in store.load().collapsedFolderIds)

        vm.toggleFolderCollapsed("d1")

        assertTrue("d1" in vm.collapsedFolderIds.value)
        assertTrue("d1" in store.load().collapsedFolderIds)

        vm.toggleFolderCollapsed("d1")

        assertFalse("d1" in vm.collapsedFolderIds.value)
        assertFalse("d1" in store.load().collapsedFolderIds)
    }

    @Test
    fun revealExpandsOnlyTheSelectedInstancesFolderAndPersists() = runTest {
        db.insertFolder("d1", "Kotlin")
        db.insertFolder("d2", "Other")
        db.insertFeed("f1", folderId = "d1")
        db.insertTag("t1", "Tag")
        val store = LocalSettingsStore(dirOverride = dir)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.toggleFolderCollapsed("d1")
        vm.toggleFolderCollapsed("d2")
        testScheduler.advanceUntilIdle()

        vm.revealFeedListRow(FeedListRowSelection.FeedInFolderGroup("f1"))

        assertEquals(setOf("d2"), vm.collapsedFolderIds.value)
        assertEquals(setOf("d2"), store.load().collapsedFolderIds)
        // Revealing the folder-group row leaves the feed's tags alone.
        assertTrue(vm.expandedTagIds.value.isEmpty())

        vm.revealFeedListRow(FeedListRowSelection.FeedInTag("f1", "t1"))

        assertEquals(setOf("t1"), vm.expandedTagIds.value)
        assertEquals(setOf("t1"), store.load().expandedTagIds)
    }

    @Test
    fun revealIsANoOpForAnAlreadyVisibleRow() = runTest {
        db.insertFolder("d1", "Kotlin")
        db.insertFeed("f1", folderId = "d1")
        db.insertTag("t1", "Tag")
        val vm = newViewModel()
        subscribeAll(vm)
        vm.toggleTagExpanded("t1")
        testScheduler.advanceUntilIdle()
        val collapsedBefore = vm.collapsedFolderIds.value
        val expandedBefore = vm.expandedTagIds.value

        vm.revealFeedListRow(FeedListRowSelection.FeedInFolderGroup("f1"))
        vm.revealFeedListRow(FeedListRowSelection.FeedInTag("f1", "t1"))
        vm.revealFeedListRow(FeedListRowSelection.Folder("d1"))

        assertEquals(collapsedBefore, vm.collapsedFolderIds.value)
        assertEquals(expandedBefore, vm.expandedTagIds.value)
    }

    @Test
    fun deleteFolderRemovesItFromCollapsedFolderIds() = runTest {
        db.insertFolder("d1", "Kotlin")
        val store = LocalSettingsStore(dirOverride = dir)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.toggleFolderCollapsed("d1")
        assertTrue("d1" in vm.collapsedFolderIds.value)

        vm.deleteFolder("d1")
        // Falls back once the write has landed and the feed list has stopped showing it.
        testScheduler.advanceUntilIdle()

                assertFalse("d1" in vm.collapsedFolderIds.value)
        assertFalse("d1" in store.load().collapsedFolderIds)
    }

    @Test
    fun toggleTagExpandedPersistsToLocalSettings() = runTest {
        db.insertTag("t1", "Kotlin")
        // A fresh reader (not the viewmodel's own cached SettingsRepository) verifies the write
        // actually reached disk (LocalSettingsStore.load() re-reads the file each call).
        val store = LocalSettingsStore(dirOverride = dir)
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        assertFalse("t1" in store.load().expandedTagIds)

        vm.toggleTagExpanded("t1")

        assertTrue("t1" in vm.expandedTagIds.value)
        assertTrue("t1" in store.load().expandedTagIds)

        vm.toggleTagExpanded("t1")

        assertFalse("t1" in vm.expandedTagIds.value)
        assertFalse("t1" in store.load().expandedTagIds)
    }

    @Test
    fun deleteTagRemovesItFromExpandedTagIds() = runTest {
        db.insertTag("t1", "Kotlin")
        val store = LocalSettingsStore(dirOverride = dir)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.toggleTagExpanded("t1")
        assertTrue("t1" in vm.expandedTagIds.value)

        vm.deleteTag("t1")
        // Falls back once the write has landed and the feed list has stopped showing it.
        testScheduler.advanceUntilIdle()

                assertFalse("t1" in vm.expandedTagIds.value)
        assertFalse("t1" in store.load().expandedTagIds)
    }

    @Test
    fun toggleTagExpandedDemotesStaleTagNestedRowInstanceWhenCollapsed() = runTest {
        db.insertFeed("f1")
        db.insertTag("t1", "Kotlin")
        db.insertFeedTag("f1", "t1")
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.toggleTagExpanded("t1")
        vm.selectFilter(ArticleFilter.Feed("f1"), FeedListRowSelection.FeedInTag("f1", "t1"))
        testScheduler.advanceUntilIdle()
        assertEquals(FeedListRowSelection.FeedInTag("f1", "t1"), vm.selectedRowInstance.value)

        // Collapsing the tag stops rendering the nested row, so the stale instance must fall
        // back to the feed's canonical (folder-group) row.
        vm.toggleTagExpanded("t1")

        assertEquals(FeedListRowSelection.FeedInFolderGroup("f1"), vm.selectedRowInstance.value)
    }

    @Test
    fun deleteTagDemotesStaleTagNestedRowInstance() = runTest {
        db.insertFeed("f1")
        db.insertTag("t1", "Kotlin")
        db.insertFeedTag("f1", "t1")
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.toggleTagExpanded("t1")
        // The active filter stays Feed("f1"), not Tag("t1"), so deleteTag's
        // selectFilter(ArticleFilter.All) reset branch does not fire — this exercises the
        // separate demotion path for a selection that just happens to be tag-nested.
        vm.selectFilter(ArticleFilter.Feed("f1"), FeedListRowSelection.FeedInTag("f1", "t1"))
        testScheduler.advanceUntilIdle()
        assertEquals(FeedListRowSelection.FeedInTag("f1", "t1"), vm.selectedRowInstance.value)

        vm.deleteTag("t1")
        // Falls back once the write has landed and the feed list has stopped showing it.
        testScheduler.advanceUntilIdle()

                assertEquals(FeedListRowSelection.FeedInFolderGroup("f1"), vm.selectedRowInstance.value)
    }

    // --- A selection moved back onto a deleted item before its delete landed ---
    //
    // The delete's write is queued, so the feed list still shows the item until it lands; a
    // selection made on it in between must fall back once the write has landed, as it did at once.

    @Test
    fun deleteTagFallsBackAgainWhenTheTagWasReselectedBeforeTheWriteLanded() = runTest {
        db.insertTag("t1", "Kotlin")
        val writes = HoldingDispatcher()
        val vm = newViewModel(dbWriteDispatcher = writes)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        writes.hold()

        vm.deleteTag("t1")
        vm.selectFilter(ArticleFilter.Tag("t1"))
        writes.release()
        testScheduler.advanceUntilIdle()

        assertNotNull(db.tagsQueries.getById("t1").executeAsOne().deleted_at)
        assertEquals(ArticleFilter.All, vm.filter.value)
    }

    @Test
    fun deleteTagDemotesATagNestedRowReselectedBeforeTheWriteLanded() = runTest {
        db.insertFeed("f1")
        db.insertTag("t1", "Kotlin")
        db.insertFeedTag("f1", "t1")
        val writes = HoldingDispatcher()
        val vm = newViewModel(dbWriteDispatcher = writes)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        writes.hold()

        vm.deleteTag("t1")
        vm.selectFilter(ArticleFilter.Feed("f1"), FeedListRowSelection.FeedInTag("f1", "t1"))
        writes.release()
        testScheduler.advanceUntilIdle()

        assertEquals(FeedListRowSelection.FeedInFolderGroup("f1"), vm.selectedRowInstance.value)
    }

    @Test
    fun deleteFolderFallsBackAgainWhenTheFolderWasReselectedBeforeTheWriteLanded() = runTest {
        db.insertFolder("d1", "Kotlin")
        val writes = HoldingDispatcher()
        val vm = newViewModel(dbWriteDispatcher = writes)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        writes.hold()

        vm.deleteFolder("d1")
        vm.selectFilter(ArticleFilter.Folder("d1"))
        writes.release()
        testScheduler.advanceUntilIdle()

        assertNotNull(db.foldersQueries.getById("d1").executeAsOne().deleted_at)
        assertEquals(ArticleFilter.All, vm.filter.value)
    }

    @Test
    fun unsubscribeFeedFallsBackAgainWhenTheFeedWasReselectedBeforeTheWriteLanded() = runTest {
        db.insertFeed("f1")
        val writes = HoldingDispatcher()
        val vm = newViewModel(dbWriteDispatcher = writes)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        writes.hold()

        vm.unsubscribeFeed("f1")
        vm.selectFilter(ArticleFilter.Feed("f1"))
        writes.release()
        testScheduler.advanceUntilIdle()

        assertNotNull(db.feedsQueries.getById("f1").executeAsOne().deleted_at)
        assertEquals(ArticleFilter.All, vm.filter.value)
    }

    // --- A selection moved back onto a deleted item after its write landed, before the list updated ---
    //
    // The feed list stops showing a deleted item only once its list flow delivers the DB change,
    // which can be after the write has landed. A selection made on it in between must fall back once
    // the list stops showing it — and only for a delete this ViewModel made.

    @Test
    fun deleteTagFallsBackOnceTheListStopsShowingATagReselectedAfterTheWriteLanded() = runTest {
        db.insertTag("t1", "Kotlin")
        val lists = HoldingDispatcher()
        val vm = newViewModel(listDispatcher = lists)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        lists.hold()

        vm.deleteTag("t1")
        testScheduler.advanceUntilIdle()
        assertNotNull(db.tagsQueries.getById("t1").executeAsOne().deleted_at)
        assertTrue(vm.tags.value.any { it.id == "t1" }, "the list still shows the deleted tag")
        vm.selectFilter(ArticleFilter.Tag("t1"))
        lists.release()
        testScheduler.advanceUntilIdle()

        assertTrue(vm.tags.value.none { it.id == "t1" })
        assertEquals(ArticleFilter.All, vm.filter.value)
    }

    @Test
    fun deleteTagDemotesATagNestedRowReselectedAfterTheWriteLandedOnceTheListUpdates() = runTest {
        db.insertFeed("f1")
        db.insertTag("t1", "Kotlin")
        db.insertFeedTag("f1", "t1")
        val lists = HoldingDispatcher()
        val vm = newViewModel(listDispatcher = lists)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        lists.hold()

        vm.deleteTag("t1")
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Feed("f1"), FeedListRowSelection.FeedInTag("f1", "t1"))
        lists.release()
        testScheduler.advanceUntilIdle()

        assertEquals(FeedListRowSelection.FeedInFolderGroup("f1"), vm.selectedRowInstance.value)
    }

    @Test
    fun deleteFolderFallsBackOnceTheListStopsShowingAFolderReselectedAfterTheWriteLanded() = runTest {
        db.insertFolder("d1", "Kotlin")
        val lists = HoldingDispatcher()
        val vm = newViewModel(listDispatcher = lists)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        lists.hold()

        vm.deleteFolder("d1")
        testScheduler.advanceUntilIdle()
        assertNotNull(db.foldersQueries.getById("d1").executeAsOne().deleted_at)
        assertTrue(vm.folders.value.any { it.id == "d1" }, "the list still shows the deleted folder")
        vm.selectFilter(ArticleFilter.Folder("d1"))
        lists.release()
        testScheduler.advanceUntilIdle()

        assertTrue(vm.folders.value.none { it.id == "d1" })
        assertEquals(ArticleFilter.All, vm.filter.value)
    }

    @Test
    fun unsubscribeFeedFallsBackOnceTheListStopsShowingAFeedReselectedAfterTheWriteLanded() = runTest {
        db.insertFeed("f1")
        val lists = HoldingDispatcher()
        val vm = newViewModel(listDispatcher = lists)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        lists.hold()

        vm.unsubscribeFeed("f1")
        testScheduler.advanceUntilIdle()
        assertNotNull(db.feedsQueries.getById("f1").executeAsOne().deleted_at)
        assertTrue(vm.structuralFeeds.value.any { it.id == "f1" }, "the list still shows the unsubscribed feed")
        vm.selectFilter(ArticleFilter.Feed("f1"))
        lists.release()
        testScheduler.advanceUntilIdle()

        assertTrue(vm.structuralFeeds.value.none { it.id == "f1" })
        assertEquals(ArticleFilter.All, vm.filter.value)
    }

    @Test
    fun aDeleteWhoseWriteFailedLeavesTheSelectionAloneWhenTheTagLaterDisappears() = runTest {
        db.insertTag("t1", "Kotlin")
        val notifications = NotificationCenter()
        val vm = newViewModel(localWriteFailureReporter = LocalWriteFailureReporter(notifications, Clock { 0L }))
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        lookups.failExecute = { it.startsWith("UPDATE tags") }

        vm.selectFilter(ArticleFilter.Tag("t1"))
        testScheduler.advanceUntilIdle()

        vm.deleteTag("t1")
        testScheduler.advanceUntilIdle()
        lookups.failExecute = null
        assertNull(db.tagsQueries.getById("t1").executeAsOne().deleted_at)
        // Reported rather than thrown, and the selection never left the tag.
        assertEquals(1, notifications.items.value.size)
        assertEquals(ArticleFilter.Tag("t1"), vm.filter.value)
        // A deletion arriving later (as from a sync merge).
        db.tagsQueries.softDelete(5L, 5L, "t1")
        testScheduler.advanceUntilIdle()

        assertTrue(vm.tags.value.none { it.id == "t1" })
        assertEquals(ArticleFilter.Tag("t1"), vm.filter.value)
    }

    @Test
    fun aFolderDeleteWhoseWriteFailedIsReportedAndKeepsTheFolderSelectedAndCollapsed() = runTest {
        db.insertFolder("d1", "News")
        val notifications = NotificationCenter()
        val vm = newViewModel(localWriteFailureReporter = LocalWriteFailureReporter(notifications, Clock { 0L }))
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.toggleFolderCollapsed("d1")
        vm.selectFilter(ArticleFilter.Folder("d1"))
        testScheduler.advanceUntilIdle()
        lookups.failExecute = { it.contains("UPDATE folders") || it.contains("UPDATE feeds") }

        vm.deleteFolder("d1")
        testScheduler.advanceUntilIdle()
        lookups.failExecute = null

        assertNull(db.foldersQueries.getById("d1").executeAsOne().deleted_at)
        assertTrue(vm.folders.value.any { it.id == "d1" })
        assertEquals(setOf("d1"), vm.collapsedFolderIds.value)
        assertEquals(ArticleFilter.Folder("d1"), vm.filter.value)
        assertEquals(1, notifications.items.value.size)
    }

    /**
     * A tag deleted and recreated within the same millisecond (the fixed clock here), before the list
     * ever showed it gone, must still show as recreated: its stamp moves forward, so the list value
     * changes and the delete's pending fallback is dropped. A later deletion from elsewhere then leaves
     * the selection alone instead of completing that old request.
     */
    @Test
    fun aTagRecreatedInTheSameMillisecondAsItsDeleteDropsThePendingFallback() = runTest {
        db.insertTag("t1", "Kotlin")
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        vm.deleteTag("t1")
        vm.createTag("Kotlin")
        testScheduler.advanceUntilIdle()
        assertTrue(vm.tags.value.any { it.id == "t1" })
        vm.selectFilter(ArticleFilter.Tag("t1"))
        testScheduler.advanceUntilIdle()
        // A deletion arriving later, as from a sync merge.
        db.tagsQueries.softDelete(5L, 5L, "t1")
        testScheduler.advanceUntilIdle()

        assertTrue(vm.tags.value.none { it.id == "t1" })
        assertEquals(ArticleFilter.Tag("t1"), vm.filter.value)
    }

    @Test
    fun aDeletionThisViewModelDidNotMakeLeavesTheSelectionAlone() = runTest {
        db.insertTag("t1", "Kotlin")
        db.insertFolder("d1", "News")
        db.insertFeed("f1")
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        // Deletions arriving as from a sync merge, each while its item is selected.
        vm.selectFilter(ArticleFilter.Tag("t1"))
        testScheduler.advanceUntilIdle()
        db.tagsQueries.softDelete(5L, 5L, "t1")
        testScheduler.advanceUntilIdle()
        assertTrue(vm.tags.value.none { it.id == "t1" })
        assertEquals(ArticleFilter.Tag("t1"), vm.filter.value)

        vm.selectFilter(ArticleFilter.Folder("d1"))
        testScheduler.advanceUntilIdle()
        db.foldersQueries.softDelete(5L, 5L, "d1")
        testScheduler.advanceUntilIdle()
        assertTrue(vm.folders.value.none { it.id == "d1" })
        assertEquals(ArticleFilter.Folder("d1"), vm.filter.value)

        vm.selectFilter(ArticleFilter.Feed("f1"))
        testScheduler.advanceUntilIdle()
        db.feedsQueries.softDelete(5L, 5L, 5L, "f1")
        testScheduler.advanceUntilIdle()
        assertTrue(vm.structuralFeeds.value.none { it.id == "f1" })
        assertEquals(ArticleFilter.Feed("f1"), vm.filter.value)
    }

    @Test
    fun aTagRecreatedBeforeTheListUpdatedIsNotFallenBackFromNowOrOnALaterDeletion() = runTest {
        db.insertTag("t1", "Kotlin")
        val lists = HoldingDispatcher()
        val vm = newViewModel(listDispatcher = lists)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        lists.hold()

        vm.deleteTag("t1")
        testScheduler.advanceUntilIdle()
        // Re-creating the same name reactivates the same tag id; the new color makes its row differ.
        vm.createTag("Kotlin", "#ff0000")
        testScheduler.advanceUntilIdle()
        assertNull(db.tagsQueries.getById("t1").executeAsOne().deleted_at)
        vm.selectFilter(ArticleFilter.Tag("t1"))
        lists.release()
        testScheduler.advanceUntilIdle()

        assertEquals("#ff0000", vm.tags.value.single { it.id == "t1" }.color)
        assertEquals(ArticleFilter.Tag("t1"), vm.filter.value)

        // A deletion arriving later (as from a sync merge) is not this ViewModel's delete.
        db.tagsQueries.softDelete(5L, 5L, "t1")
        testScheduler.advanceUntilIdle()
        assertTrue(vm.tags.value.none { it.id == "t1" })
        assertEquals(ArticleFilter.Tag("t1"), vm.filter.value)
    }

    // --- Restart persistence / restoration ---

    @Test
    fun selectFilterPersistsLastFilterAndClearsLastArticleId() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1")
        val store = LocalSettingsStore(dirOverride = dir)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm.selectArticle(article1.toListRow())
        testScheduler.advanceUntilIdle()
        assertEquals("a1", store.load().lastArticleId)

        vm.selectFilter(ArticleFilter.Feed("f1"))

        assertEquals("feed:f1", store.load().lastFilter)
        assertNull(store.load().lastArticleId)
    }

    @Test
    fun selectArticlePersistsLastArticleId() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1")
        val store = LocalSettingsStore(dirOverride = dir)
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        val article = db.articlesQueries.getById("a1").executeAsOne()

        vm.selectArticle(article.toListRow())
        testScheduler.advanceUntilIdle()

        assertEquals("a1", store.load().lastArticleId)
    }

    @Test
    fun restartRestoresFilterAndArticle() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L)
        val vm1 = newViewModel()
        subscribeAll(vm1)
        vm1.selectFilter(ArticleFilter.Feed("f1"))
        testScheduler.advanceUntilIdle()
        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm1.selectArticle(article1.toListRow())
        testScheduler.advanceUntilIdle()

        // Simulate an app restart: a fresh HomeViewModel over the same db/dir.
        val vm2 = newViewModel()
        subscribeAll(vm2)
        testScheduler.advanceUntilIdle()

        assertEquals(ArticleFilter.Feed("f1"), vm2.filter.value)
        assertEquals("a1", vm2.selectedArticle.value?.id)
    }

    @Test
    fun restartFallsBackToAllWhenFilterTargetWasDeletedMeanwhile() = runTest {
        db.insertFolder("d1", "Kotlin")
        val vm1 = newViewModel()
        subscribeAll(vm1)
        vm1.selectFilter(ArticleFilter.Folder("d1"))
        testScheduler.advanceUntilIdle()

        // Simulate the folder being soft-deleted independently (e.g. by another device's sync)
        // without going through vm1, so the persisted lastFilter still points at "folder:d1".
        db.foldersQueries.softDelete(1L, 1L, "d1")

        val vm2 = newViewModel()
        subscribeAll(vm2)
        testScheduler.advanceUntilIdle()

        assertEquals(ArticleFilter.All, vm2.filter.value)
    }

    /**
     * A tag filter saved under an id a re-key has since moved is restored on the id the tag has now,
     * not dropped to All Feeds as a deleted tag would be.
     */
    @Test
    fun restartRestoresATagFilterUnderItsReKeyedId() = runTest {
        db.insertTag("t-old", "News")
        val vm1 = newViewModel()
        subscribeAll(vm1)
        vm1.selectFilter(ArticleFilter.Tag("t-old"))
        testScheduler.advanceUntilIdle()
        driver.rekeyTagForTest("t-old", "t-new")

        val vm2 = newViewModel()
        subscribeAll(vm2)
        testScheduler.advanceUntilIdle()

        assertEquals(ArticleFilter.Tag("t-new"), vm2.filter.value)
        assertTrue(vm2.filterRestoredOnLaunch)
    }

    /**
     * The same restore with the re-key map still loading in the background when the ViewModel is
     * built: the saved filter is taken as is for now (the UI thread does not wait), then follows the
     * re-key once the map lands — it never falls back to All Feeds because of the stale id.
     */
    @Test
    fun aTagFilterRestoredBeforeTheReKeyMapHasLoadedFollowsItsReKey() = runTest {
        db.insertTag("t-old", "News")
        val vm1 = newViewModel()
        subscribeAll(vm1)
        vm1.selectFilter(ArticleFilter.Tag("t-old"))
        testScheduler.advanceUntilIdle()
        driver.rekeyTagForTest("t-old", "t-new")

        val loader = StandardTestDispatcher(mainScheduler)
        val vm2 = newViewModel(idRemaps = works.merc.keryx.app.domain.IdRemaps(db, loader))
        subscribeAll(vm2)
        assertEquals(ArticleFilter.Tag("t-old"), vm2.filter.value, "held as saved while the map loads")
        assertTrue(vm2.filterRestoredOnLaunch)

        mainScheduler.advanceUntilIdle()
        testScheduler.advanceUntilIdle()

        assertEquals(ArticleFilter.Tag("t-new"), vm2.filter.value)
    }

    /** A filter restored before the map has loaded, whose target is gone for good, still falls back to All. */
    @Test
    fun aDeletedTagFilterRestoredBeforeTheReKeyMapHasLoadedFallsBackToAll() = runTest {
        db.insertTag("t1", "News")
        val vm1 = newViewModel()
        subscribeAll(vm1)
        vm1.selectFilter(ArticleFilter.Tag("t1"))
        testScheduler.advanceUntilIdle()
        db.tagsQueries.softDelete(1L, 1L, "t1")

        val loader = StandardTestDispatcher(mainScheduler)
        val vm2 = newViewModel(idRemaps = works.merc.keryx.app.domain.IdRemaps(db, loader))
        subscribeAll(vm2)
        mainScheduler.advanceUntilIdle()
        testScheduler.advanceUntilIdle()

        assertEquals(ArticleFilter.All, vm2.filter.value)
    }

    @Test
    fun firstLaunchRestoresNothingAndFocusesTheFeedList() = runTest {
        val vm = newViewModel()

        assertFalse(vm.filterRestoredOnLaunch)
        assertFalse(vm.articleRestoredOnLaunch)
        assertEquals(InitialHomePane.FeedList, vm.initialHomePane)
    }

    @Test
    fun restartRestoresTheSavedPaneWhenFilterAndArticleSurvive() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1")
        val store = LocalSettingsStore(dirOverride = dir)
        store.save(store.load().copy(lastFilter = "feed:f1", lastArticleId = "a1", lastFocusedPane = "ArticleDetail"))

        val vm = newViewModel()

        assertTrue(vm.filterRestoredOnLaunch)
        assertTrue(vm.articleRestoredOnLaunch)
        assertEquals(InitialHomePane.ArticleDetail, vm.initialHomePane)
    }

    @Test
    fun restartFocusesTheFeedListWhenTheSavedFeedWasDeleted() = runTest {
        db.insertFeed("f1", deletedAt = 10L)
        val store = LocalSettingsStore(dirOverride = dir)
        store.save(store.load().copy(lastFilter = "feed:f1", lastFocusedPane = "ArticleList"))

        val vm = newViewModel()

        assertEquals(ArticleFilter.All, vm.filter.value)
        assertFalse(vm.filterRestoredOnLaunch)
        assertEquals(InitialHomePane.FeedList, vm.initialHomePane)
    }

    @Test
    fun restartKeepsTheFilterButFocusesTheFeedListWhenOnlyTheArticleWasDeleted() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1")
        driver.stampArticleDeleted("a1", deletedAt = 10L)
        val store = LocalSettingsStore(dirOverride = dir)
        store.save(store.load().copy(lastFilter = "feed:f1", lastArticleId = "a1", lastFocusedPane = "ArticleList"))

        val vm = newViewModel()

        assertEquals(ArticleFilter.Feed("f1"), vm.filter.value)
        assertTrue(vm.filterRestoredOnLaunch)
        assertFalse(vm.articleRestoredOnLaunch)
        assertEquals(InitialHomePane.FeedList, vm.initialHomePane)
    }

    /**
     * A selection whose body lookup failed is persisted for the next launch, so a lookup that fails
     * every time (a row too large for Android's CursorWindow, say) must not throw out of the
     * ViewModel's construction there — Home would never open, on every launch. It is restored as
     * nothing instead.
     */
    @Test
    fun restartRestoresNothingWhenTheSavedArticlesLookupFails() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1")
        val store = LocalSettingsStore(dirOverride = dir)
        store.save(store.load().copy(lastFilter = "feed:f1", lastArticleId = "a1", lastFocusedPane = "ArticleDetail"))

        lookups.failGetById = true
        val vm = newViewModel()
        lookups.failGetById = false

        assertEquals(ArticleFilter.Feed("f1"), vm.filter.value)
        assertFalse(vm.articleRestoredOnLaunch)
        assertNull(vm.selectedArticleId.value)
        assertEquals(InitialHomePane.FeedList, vm.initialHomePane)
    }

    @Test
    fun restartPinsRestoredReadArticleSoItStaysVisibleInUnreadOnlyList() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 1L, publishedAt = 1L, createdAt = 1L)
        val vm1 = newViewModel()
        subscribeAll(vm1)
        vm1.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm1.selectArticle(article1.toListRow())
        testScheduler.advanceUntilIdle()

        val vm2 = newViewModel()
        vm2.setUnreadOnly(true)
        subscribeAll(vm2)
        testScheduler.advanceUntilIdle()

        assertEquals("a1", vm2.selectedArticle.value?.id)
        // Without pinning the restored (already-read) article, it would drop out of this list.
        assertEquals(listOf("a1"), vm2.articles.value.map { it.id })
    }

    @Test
    fun restartDoesNotReMarkRestoredArticleAsRead() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L)
        val vm1 = newViewModel(clock = Clock { 1000L })
        subscribeAll(vm1)
        vm1.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        val article1 = db.articlesQueries.getById("a1").executeAsOne()
        vm1.selectArticle(article1.toListRow())
        testScheduler.advanceUntilIdle()

        val readAtAfterFirstSelection = db.articlesQueries.getById("a1").executeAsOne().read_at
        assertNotNull(readAtAfterFirstSelection)

        val vm2 = newViewModel(clock = Clock { 999999L })
        subscribeAll(vm2)
        testScheduler.advanceUntilIdle()

        assertEquals("a1", vm2.selectedArticle.value?.id)
        assertEquals(readAtAfterFirstSelection, db.articlesQueries.getById("a1").executeAsOne().read_at)
    }

    // --- Unread-only / newest-first restoration ---

    @Test
    fun setUnreadOnlyAndToggleSortPersistToLocalSettings() = runTest {
        val store = LocalSettingsStore(dirOverride = dir)
        val vm = newViewModel()
        subscribeAll(vm)
        assertNull(store.load().lastUnreadOnly)
        assertNull(store.load().lastNewestFirst)

        vm.setUnreadOnly(true)
        assertEquals(true, store.load().lastUnreadOnly)

        vm.toggleSort()
        assertEquals(false, store.load().lastNewestFirst)
    }

    @Test
    fun restartRestoresUnreadOnlyAndNewestFirst() = runTest {
        val vm1 = newViewModel()
        subscribeAll(vm1)
        vm1.setUnreadOnly(true)
        vm1.toggleSort()

        val vm2 = newViewModel()
        subscribeAll(vm2)

        assertTrue(vm2.unreadOnly.value)
        assertFalse(vm2.newestFirst.value)
    }

    @Test
    fun setNewestFirstUpdatesTheOrderAndPersistsIt() = runTest {
        val store = LocalSettingsStore(dirOverride = dir)
        val vm = newViewModel()
        subscribeAll(vm)

        vm.setNewestFirst(false)
        assertFalse(vm.newestFirst.value)
        assertEquals(false, store.load().lastNewestFirst)

        vm.setNewestFirst(true)
        assertTrue(vm.newestFirst.value)
        assertEquals(true, store.load().lastNewestFirst)
    }

    @Test
    fun setNewestFirstToTheCurrentOrderWritesNothing() = runTest {
        val store = LocalSettingsStore(dirOverride = dir)
        val vm = newViewModel()
        subscribeAll(vm)

        vm.setNewestFirst(true)

        assertTrue(vm.newestFirst.value)
        assertNull(store.load().lastNewestFirst)
    }

    @Test
    fun toggleSortAndSetNewestFirstShareOneState() = runTest {
        val vm = newViewModel()
        subscribeAll(vm)

        vm.setNewestFirst(false)
        vm.toggleSort()
        assertTrue(vm.newestFirst.value)

        vm.toggleSort()
        vm.setNewestFirst(false)
        assertFalse(vm.newestFirst.value)
    }

    @Test
    fun unreadOnlyAndNewestFirstFallBackToDefaultsWhenNothingSaved() = runTest {
        val vm = newViewModel()
        subscribeAll(vm)

        assertFalse(vm.unreadOnly.value)
        assertTrue(vm.newestFirst.value)
    }

    @Test
    fun unreadOnlyStarredIgnoresTheDeviceWideDefaultUnlikeEveryOtherFilter() = runTest {
        // article_list_default_unread_only is the fallback for the *shared* toggle only — the
        // Starred-specific one always starts OFF regardless, so it never inherits the device-wide
        // "start with unread only" preference.
        val settingsRepository = SettingsRepository(
            db, LocalSettingsStore(dirOverride = dir), SyncScheduler {}, Clock { 0L }, writeDispatcher = Dispatchers.Unconfined,
        )
        settingsRepository.setArticleListDefaultUnreadOnly(true)

        val vm = newViewModel()
        subscribeAll(vm)
        assertTrue(vm.unreadOnly.value)

        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()
        assertFalse(vm.unreadOnly.value)
    }

    @Test
    fun legacyUnreadFilterMigratesToAllFilterWithUnreadOnlyForced() = runTest {
        // Simulates a user who had the removed `ArticleFilter.Unread` selected before upgrading:
        // the persisted "unread" lastFilter should now map to All + unreadOnly=true.
        val store = LocalSettingsStore(dirOverride = dir)
        store.save(store.load().copy(lastFilter = "unread"))

        val vm = newViewModel()
        subscribeAll(vm)

        assertEquals(ArticleFilter.All, vm.filter.value)
        assertTrue(vm.unreadOnly.value)
    }

    // --- Add-feed preview / subscribe logic ---
    // runBlocking (not runTest) so real MockEngine socket I/O + HttpTimeout don't get a false
    // timeout under virtual time (see docs/testing.md).

    @Test
    fun resolvePreviewReturnsSingleForDirectFeed() = runBlocking {
        val vm = newViewModel(feedFetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) })
        val result = vm.resolvePreview("https://ex.com/feed")
        assertIs<AddFeedPreview.Single>(result)
        assertEquals("Feed", result.title)
        assertEquals(1, result.articleCount)
        assertEquals("https://ex.com/feed", result.resolvedUrl)
    }

    @Test
    fun resolvePreviewReturnsMultipleForHtmlWithFeedLinks() = runBlocking {
        val vm = newViewModel(feedFetcher = fetcherWith { respond(DISCOVERY_HTML, HttpStatusCode.OK) })
        val result = vm.resolvePreview("https://ex.com/")
        assertIs<AddFeedPreview.Multiple>(result)
        assertEquals(
            listOf("https://ex.com/feed.xml", "https://ex.com/atom.xml"),
            result.candidates.map { it.url },
        )
    }

    @Test
    fun resolvePreviewFallsBackToHttpWhenSchemeOmitted() = runBlocking {
        // No scheme typed: https attempt 404s (non-discovery), so it retries over http, which serves
        // the feed. The resolved URL must reflect the http scheme that actually worked.
        val vm = newViewModel(
            feedFetcher = fetcherWith { request ->
                if (request.url.protocol.name == "https") respond("", HttpStatusCode.NotFound)
                else respond(RSS, HttpStatusCode.OK)
            },
        )
        val result = vm.resolvePreview("ex.com/feed")
        assertIs<AddFeedPreview.Single>(result)
        assertEquals("http://ex.com/feed", result.resolvedUrl)
    }

    @Test
    fun resolvePreviewReturnsFailedForNonDiscoveryError() {
        runBlocking {
            val vm = newViewModel(feedFetcher = fetcherWith { respond("", HttpStatusCode.NotFound) })
            val result = vm.resolvePreview("https://ex.com/feed")
            assertIs<AddFeedPreview.Failed>(result)
            assertIs<FeedNotFoundException>(result.exception)
        }
    }

    @Test
    fun subscribeFeedsTalliesSuccessesAndFailures() {
        runBlocking {
            val vm = newViewModel(
                feedFetcher = fetcherWith { request ->
                    if (request.url.host == "good.com") respond(RSS, HttpStatusCode.OK)
                    else respond("", HttpStatusCode.NotFound)
                },
            )
            val outcome = vm.subscribeFeeds(listOf("https://good.com/feed", "https://bad.com/feed"))
            assertEquals(1, outcome.successCount)
            assertEquals(1, outcome.failCount)
            assertIs<FeedNotFoundException>(outcome.firstError)
        }
    }

    @Test
    fun subscribeFeedsFilesIntoTheSelectedFolder() {
        db.insertFolder("d1", "Kotlin folder")
        runBlocking {
            val vm = newViewModel(feedFetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) })
            vm.selectFilter(ArticleFilter.Folder("d1"))

            val outcome = vm.subscribeFeeds(listOf("https://ex.com/feed"))

            assertEquals(1, outcome.successCount)
            assertEquals("d1", db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne().folder_id)
        }
    }

    @Test
    fun subscribeFeedsFilesIntoTheFolderOfTheSelectedFeed() = runTest {
        db.insertFolder("d1", "Kotlin folder")
        db.insertFeed("f1", folderId = "d1")
        val vm = newViewModel(feedFetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) })
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Feed("f1"))

        val outcome = vm.subscribeFeeds(listOf("https://ex.com/feed"))

        assertEquals(1, outcome.successCount)
        assertEquals("d1", db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne().folder_id)
    }

    @Test
    fun subscribeFeedsBeforeTheFirstFeedEmissionStillFilesIntoTheSelectedFeedsFolder() = runTest {
        db.insertFolder("d1", "Kotlin folder")
        db.insertFeed("f1", folderId = "d1", sortOrder = 0L)
        db.insertFeed("f2", folderId = "d1", sortOrder = 1L)
        // A StandardTestDispatcher holds the feed list's collector back until the scheduler runs,
        // so feeds.value is still the pre-load empty list when subscribeFeeds is called.
        val vm = newViewModel(
            feedFetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) },
            dispatcher = StandardTestDispatcher(testScheduler),
        )
        vm.selectFilter(ArticleFilter.Feed("f1"))
        assertTrue(vm.feeds.value.isEmpty())

        val outcome = vm.subscribeFeeds(listOf("https://ex.com/feed"))

        assertEquals(1, outcome.successCount)
        val newFeed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
        assertEquals("d1", newFeed.folder_id)
        assertEquals(listOf("f1", newFeed.id, "f2"), db.feedsQueries.getByFolder("d1").executeAsList().map { it.id })
    }

    @Test
    fun subscribeFeedsLeavesNewFeedUnfiledWhenAnUnfiledFeedIsSelected() = runTest {
        // f1 has no folder (folderId omitted), so the new feed must also land unfiled instead of
        // inheriting some stale/unrelated folder id.
        db.insertFeed("f1")
        val vm = newViewModel(feedFetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) })
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Feed("f1"))

        val outcome = vm.subscribeFeeds(listOf("https://ex.com/feed"))

        assertEquals(1, outcome.successCount)
        assertNull(db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne().folder_id)
    }

    @Test
    fun subscribeFeedsInsertsNewFeedDirectlyAfterTheSelectedFeedWithinItsFolder() = runTest {
        db.insertFolder("d1", "Kotlin folder")
        db.insertFeed("f1", folderId = "d1", sortOrder = 0L)
        db.insertFeed("f2", folderId = "d1", sortOrder = 1L)
        val vm = newViewModel(feedFetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) })
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Feed("f1"))

        val outcome = vm.subscribeFeeds(listOf("https://ex.com/feed"))

        assertEquals(1, outcome.successCount)
        val newFeed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
        assertEquals("d1", newFeed.folder_id)
        val ordered = db.feedsQueries.getByFolder("d1").executeAsList()
        assertEquals(listOf("f1", newFeed.id, "f2"), ordered.map { it.id })
    }

    @Test
    fun subscribeFeedsInsertsNewFeedDirectlyAfterTheSelectedUnfiledFeed() = runTest {
        db.insertFeed("f1", sortOrder = 0L)
        db.insertFeed("f2", sortOrder = 1L)
        val vm = newViewModel(feedFetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) })
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Feed("f1"))

        val outcome = vm.subscribeFeeds(listOf("https://ex.com/feed"))

        assertEquals(1, outcome.successCount)
        val newFeed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
        assertNull(newFeed.folder_id)
        val ordered = db.feedsQueries.getByFolder(null).executeAsList()
        assertEquals(listOf("f1", newFeed.id, "f2"), ordered.map { it.id })
    }

    @Test
    fun subscribeFeedsInsertsMultipleNewFeedsDirectlyAfterTheSelectedFeedInInputOrder() = runTest {
        db.insertFeed("f1", sortOrder = 0L)
        db.insertFeed("f2", sortOrder = 1L)
        val vm = newViewModel(feedFetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) })
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Feed("f1"))

        val outcome = vm.subscribeFeeds(listOf("https://ex.com/a", "https://ex.com/b"))

        assertEquals(2, outcome.successCount)
        val newFeedA = db.feedsQueries.getByUrl("https://ex.com/a").executeAsOne()
        val newFeedB = db.feedsQueries.getByUrl("https://ex.com/b").executeAsOne()
        assertNull(newFeedA.folder_id)
        assertNull(newFeedB.folder_id)
        val ordered = db.feedsQueries.getByFolder(null).executeAsList()
        assertEquals(listOf("f1", newFeedA.id, newFeedB.id, "f2"), ordered.map { it.id })
    }

    @Test
    fun subscribeFeedsKeepsChainingSuccessesAfterTheSelectedFeedAcrossAFailedSubscription() = runTest {
        db.insertFeed("f1", sortOrder = 0L)
        db.insertFeed("f2", sortOrder = 1L)
        val vm = newViewModel(
            feedFetcher = fetcherWith { request ->
                if (request.url.host == "bad.com") respond("", HttpStatusCode.NotFound)
                else respond(RSS, HttpStatusCode.OK)
            },
        )
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Feed("f1"))

        val outcome = vm.subscribeFeeds(listOf("https://ex.com/a", "https://bad.com/feed", "https://ex.com/b"))

        assertEquals(2, outcome.successCount)
        assertEquals(1, outcome.failCount)
        val newFeedA = db.feedsQueries.getByUrl("https://ex.com/a").executeAsOne()
        val newFeedB = db.feedsQueries.getByUrl("https://ex.com/b").executeAsOne()
        val ordered = db.feedsQueries.getByFolder(null).executeAsList()
        assertEquals(listOf("f1", newFeedA.id, newFeedB.id, "f2"), ordered.map { it.id })
    }

    @Test
    fun subscribeFeedsInsertsNewFeedAtTheStartOfTheSelectedFolder() = runTest {
        db.insertFolder("d1", "Kotlin folder")
        db.insertFeed("f1", folderId = "d1", sortOrder = 0L)
        db.insertFeed("f2", folderId = "d1", sortOrder = 1L)
        val vm = newViewModel(feedFetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) })
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Folder("d1"))

        val outcome = vm.subscribeFeeds(listOf("https://ex.com/feed"))

        assertEquals(1, outcome.successCount)
        val newFeed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
        assertEquals("d1", newFeed.folder_id)
        val ordered = db.feedsQueries.getByFolder("d1").executeAsList()
        assertEquals(listOf(newFeed.id, "f1", "f2"), ordered.map { it.id })
    }

    @Test
    fun subscribeFeedsAppendsIntoAnEmptySelectedFolder() = runTest {
        db.insertFolder("d1", "Kotlin folder")
        val vm = newViewModel(feedFetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) })
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Folder("d1"))

        val outcome = vm.subscribeFeeds(listOf("https://ex.com/feed"))

        assertEquals(1, outcome.successCount)
        val newFeed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
        assertEquals("d1", newFeed.folder_id)
        assertEquals(0L, newFeed.sort_order)
    }

    @Test
    fun subscribeFeedsInsertsMultipleNewFeedsAtTheStartOfTheSelectedFolderInInputOrder() = runTest {
        db.insertFolder("d1", "Kotlin folder")
        db.insertFeed("f1", folderId = "d1", sortOrder = 0L)
        db.insertFeed("f2", folderId = "d1", sortOrder = 1L)
        val vm = newViewModel(feedFetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) })
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Folder("d1"))

        val outcome = vm.subscribeFeeds(listOf("https://ex.com/a", "https://ex.com/b"))

        assertEquals(2, outcome.successCount)
        val newFeedA = db.feedsQueries.getByUrl("https://ex.com/a").executeAsOne()
        val newFeedB = db.feedsQueries.getByUrl("https://ex.com/b").executeAsOne()
        val ordered = db.feedsQueries.getByFolder("d1").executeAsList()
        assertEquals(listOf(newFeedA.id, newFeedB.id, "f1", "f2"), ordered.map { it.id })
    }

    @Test
    fun subscribeFeedsWithNoSelectionInsertsAtTheStartOfTheUnfiledGroup() = runTest {
        db.insertFeed("f1", sortOrder = 0L)
        db.insertFeed("f2", sortOrder = 1L)
        val vm = newViewModel(feedFetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) })
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.All)

        val outcome = vm.subscribeFeeds(listOf("https://ex.com/feed"))

        assertEquals(1, outcome.successCount)
        val newFeed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
        val ordered = db.feedsQueries.getByFolder(null).executeAsList()
        assertEquals(listOf(newFeed.id, "f1", "f2"), ordered.map { it.id })
    }

    @Test
    fun subscribeFeedsWithNoSelectionInsertsMultipleNewFeedsAtTheStartOfTheUnfiledGroupInInputOrder() = runTest {
        db.insertFeed("f1", sortOrder = 0L)
        db.insertFeed("f2", sortOrder = 1L)
        val vm = newViewModel(feedFetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) })
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.All)

        val outcome = vm.subscribeFeeds(listOf("https://ex.com/a", "https://ex.com/b"))

        assertEquals(2, outcome.successCount)
        val newFeedA = db.feedsQueries.getByUrl("https://ex.com/a").executeAsOne()
        val newFeedB = db.feedsQueries.getByUrl("https://ex.com/b").executeAsOne()
        val ordered = db.feedsQueries.getByFolder(null).executeAsList()
        assertEquals(listOf(newFeedA.id, newFeedB.id, "f1", "f2"), ordered.map { it.id })
    }

    @Test
    fun subscribeFeedsAttachesTheSelectedTagToTheNewFeed() = runTest {
        db.insertTag("t1", "Kotlin")
        val vm = newViewModel(feedFetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) })
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Tag("t1"))

        val outcome = vm.subscribeFeeds(listOf("https://ex.com/feed"))

        assertEquals(1, outcome.successCount)
        val newFeed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
        val row = db.feed_tagsQueries.watchAllActive().executeAsList().single()
        assertEquals(newFeed.id, row.feed_id)
        assertEquals("t1", row.tag_id)
    }

    @Test
    fun subscribeFeedsAttachesTheTagOfTheSelectedFeedRowNestedUnderThatTag() = runTest {
        db.insertFeed("f1")
        db.insertTag("t1", "Kotlin")
        db.insertFeedTag("f1", "t1")
        val vm = newViewModel(feedFetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) })
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Feed("f1"), FeedListRowSelection.FeedInTag("f1", "t1"))

        val outcome = vm.subscribeFeeds(listOf("https://ex.com/feed"))

        assertEquals(1, outcome.successCount)
        val newFeed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
        val tagged = db.feed_tagsQueries.watchAllActive().executeAsList()
            .filter { it.tag_id == "t1" }
            .map { it.feed_id }
            .toSet()
        assertEquals(setOf("f1", newFeed.id), tagged)
    }

    @Test
    fun subscribeFeedsAttachesTheSelectedTagToEveryFeedInTheBatch() = runTest {
        db.insertTag("t1", "Kotlin")
        val vm = newViewModel(feedFetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) })
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Tag("t1"))

        val outcome = vm.subscribeFeeds(listOf("https://ex.com/a", "https://ex.com/b"))

        assertEquals(2, outcome.successCount)
        val newFeedA = db.feedsQueries.getByUrl("https://ex.com/a").executeAsOne()
        val newFeedB = db.feedsQueries.getByUrl("https://ex.com/b").executeAsOne()
        val tagged = db.feed_tagsQueries.watchAllActive().executeAsList()
            .filter { it.tag_id == "t1" }
            .map { it.feed_id }
            .toSet()
        assertEquals(setOf(newFeedA.id, newFeedB.id), tagged)
    }

    @Test
    fun subscribeFeedsAttachesNoTagWhenNoTagIsSelected() = runTest {
        // A folder selection carries no tag context, so the new feed must stay untagged.
        db.insertFolder("d1", "Kotlin folder")
        db.insertTag("t1", "Kotlin")
        val vm = newViewModel(feedFetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) })
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Folder("d1"))

        val outcome = vm.subscribeFeeds(listOf("https://ex.com/feed"))

        assertEquals(1, outcome.successCount)
        assertTrue(db.feed_tagsQueries.watchAllActive().executeAsList().isEmpty())
    }

    @Test
    fun subscribeFeedsSkipsPositionAnchorForAnAlreadySubscribedFeedInTheBatch() = runTest {
        // "existing" is already subscribed and sits at the folder's start. The batch re-lists its
        // URL before a genuinely new one, under the same folder selection that would normally place
        // a new feed at the start via beforeFeedId.
        db.insertFolder("d1", "Kotlin folder")
        db.insertFeed("existing", folderId = "d1", sortOrder = 0L, url = "https://ex.com/existing")
        val vm = newViewModel(feedFetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) })
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Folder("d1"))

        val outcome = vm.subscribeFeeds(listOf("https://ex.com/existing", "https://ex.com/new"))

        assertEquals(2, outcome.successCount)
        val newFeed = db.feedsQueries.getByUrl("https://ex.com/new").executeAsOne()
        val ordered = db.feedsQueries.getByFolder("d1").executeAsList()
        assertEquals(listOf(newFeed.id, "existing"), ordered.map { it.id })
    }

    @Test
    fun subscribeFeedsDoesNotTagAnAlreadySubscribedFeedInTheBatch() = runTest {
        db.insertFeed("existing", url = "https://ex.com/existing")
        db.insertTag("t1", "Kotlin")
        val vm = newViewModel(feedFetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) })
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Tag("t1"))

        val outcome = vm.subscribeFeeds(listOf("https://ex.com/existing", "https://ex.com/new"))

        assertEquals(2, outcome.successCount)
        val newFeed = db.feedsQueries.getByUrl("https://ex.com/new").executeAsOne()
        val tagged = db.feed_tagsQueries.watchAllActive().executeAsList().map { it.feed_id }.toSet()
        assertEquals(setOf(newFeed.id), tagged)
    }

    @Test
    fun addFeedCanSubscribeReflectsPreviewAndSelection() {
        val candidates = listOf(DiscoveredFeedLink("https://ex.com/a"), DiscoveredFeedLink("https://ex.com/b"))
        val single = AddFeedPreview.Single("https://ex.com/feed", "Feed", 1)
        val multiple = AddFeedPreview.Multiple(candidates)

        assertFalse(addFeedCanSubscribe(null, emptySet()))
        assertTrue(addFeedCanSubscribe(single, emptySet()))
        assertFalse(addFeedCanSubscribe(multiple, emptySet()))
        assertTrue(addFeedCanSubscribe(multiple, setOf("https://ex.com/a")))
    }

    @Test
    fun addFeedAlreadySubscribedMatchesExistingUrlAfterSchemeNormalization() {
        db.insertFeed("f1", url = "https://feed/f1")
        val feeds = db.feedsQueries.watchAll().executeAsList()

        assertFalse(addFeedAlreadySubscribed("", feeds))
        assertFalse(addFeedAlreadySubscribed("https://feed/other", feeds))
        assertTrue(addFeedAlreadySubscribed("https://feed/f1", feeds))
        // No scheme typed: withDefaultScheme prepends https:// before comparing.
        assertTrue(addFeedAlreadySubscribed("feed/f1", feeds))
    }

    @Test
    fun addFeedAlreadySubscribedSetOverloadMatchesAfterSchemeNormalization() {
        val urls = setOf("https://feed/f1")

        assertFalse(addFeedAlreadySubscribed("", urls))
        assertFalse(addFeedAlreadySubscribed("   ", urls))
        assertFalse(addFeedAlreadySubscribed("https://feed/other", urls))
        assertTrue(addFeedAlreadySubscribed("https://feed/f1", urls))
        // No scheme typed: withDefaultScheme prepends https:// before comparing.
        assertTrue(addFeedAlreadySubscribed("feed/f1", urls))
        assertFalse(addFeedAlreadySubscribed("feed/f1", emptySet()))
    }

    /**
     * [HomeViewModel.structuralFeeds] must skip a refresh's re-emission that only rewrites
     * `updated_at`, while still passing on a change a view reads (here, a rename) — and
     * [HomeViewModel.feeds] itself keeps emitting both.
     */
    @Test
    fun structuralFeedsSkipsUpdatedAtOnlyChangesButEmitsOtherChanges() = runTest {
        db.insertFeed("f1")
        val vm = newViewModel()
        subscribeAll(vm)
        val emissions = mutableListOf<List<String?>>()
        backgroundScope.launch { vm.structuralFeeds.collect { list -> emissions += list.map { it.custom_title } } }
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("f1"), vm.structuralFeeds.value.map { it.id })
        val afterLoad = emissions.size

        // The same content, stamped later (no query writes updated_at alone, so raw SQL; the lists re-run
        // on the notification).
        driver.execute(null, "UPDATE feeds SET updated_at = 1000 WHERE id = 'f1'", 0)
        driver.notifyListeners("feeds")
        testScheduler.advanceUntilIdle()
        assertEquals(1_000L, vm.feeds.value.single().updated_at)
        assertEquals(afterLoad, emissions.size)
        // The structural list keeps the row it last emitted, so its updated_at lags.
        assertEquals(0L, vm.structuralFeeds.value.single().updated_at)

        db.feedsQueries.updateCustomTitle("Mine", 2_000L, 2_000L, "f1")
        testScheduler.advanceUntilIdle()
        // advanceUntilIdle stops once only backgroundScope work is left, which can include the
        // collector above resuming on the structural list's last emission; run it too.
        testScheduler.runCurrent()
        assertEquals(afterLoad + 1, emissions.size)
        assertEquals(listOf<String?>("Mine"), emissions.last())
        assertEquals(2_000L, vm.structuralFeeds.value.single().updated_at)
    }

    // --- Reader pager: pagerArticles / articleContents / requestArticleContent ---

    /**
     * The pager and `selectNext`/`selectPrevious` must agree about what "the next article" is, so
     * [HomeViewModel.pagerArticles] has to resolve exactly as `currentArticles()` does — including
     * swapping to the search results while a search is running.
     */
    @Test
    fun pagerArticlesFollowsTheVisibleListAndSwapsToSearchResults() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 2L, createdAt = 2L, title = "Kotlin One")
        db.insertArticle("a2", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L, title = "Swift Two")
        ftsManagerIndexed(driver)
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("a1", "a2"), vm.pagerArticles.value.map { it.id })

        vm.setSearchBarVisible(true)
        vm.setSearchQuery("Swift")
        advanceForSearchDebounce()

        assertTrue(vm.searchActive.value)
        assertEquals(vm.searchResults.value.map { it.article.id }, vm.pagerArticles.value.map { it.id })
        assertEquals(listOf("a2"), vm.pagerArticles.value.map { it.id })
        val display = vm.searchListDisplay.value
        assertEquals(vm.searchResults.value.map { it.article }, display.rows)
        assertEquals(vm.searchResults.value.associate { it.article.id to it.titleMarked }, display.titleMarkedById)
        assertSame(display, vm.searchListDisplay.value)
    }

    /**
     * While a search runs, [HomeViewModel.currentArticles] — what keyboard and swipe navigation step
     * through — is the search results' own articles, in their order, and follows a read toggle the
     * results pin (the rows are derived after pin resolution, not from the raw search).
     */
    @Test
    fun currentArticlesFollowsSearchResultsIncludingTheirPinnedReadState() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", title = "Kotlin One", content = "kotlin content", isRead = 0L)
        db.insertArticle("a2", "f1", title = "Kotlin Two", content = "kotlin content", isRead = 0L)
        db.insertArticle("a3", "f1", title = "Swift Three", content = "swift content", isRead = 0L)
        ftsManagerIndexed(driver)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.setSearchBarVisible(true)
        vm.setSearchQuery("Kotlin")
        advanceForSearchDebounce()
        assertTrue(vm.searchActive.value)
        assertEquals(setOf("a1", "a2"), vm.searchResults.value.map { it.article.id }.toSet())
        assertEquals(vm.searchResults.value.map { it.article }, vm.currentArticles())

        vm.selectArticle(vm.currentArticles().first())
        testScheduler.advanceUntilIdle()

        assertEquals(vm.searchResults.value.map { it.article }, vm.currentArticles())
        assertEquals(1L, vm.currentArticles().first().is_read)
    }

    /**
     * The whole point of hydrating a neighbouring page separately from selecting it: the pager
     * composes the articles either side of the one on screen, and those must not be marked read —
     * `selectArticle` is the only path allowed to do that (external-spec §7).
     */
    @Test
    fun requestArticleContentLoadsTheBodyWithoutMarkingItReadOrSelectingIt() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, content = "<p>neighbour</p>")
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        vm.requestArticleContent("a1")
        testScheduler.advanceUntilIdle()

        assertEquals("<p>neighbour</p>", vm.articleContents.value["a1"]?.content)
        assertNull(vm.selectedArticle.value)
        assertEquals(0L, vm.articles.value.single { it.id == "a1" }.is_read)
    }

    /**
     * A sync merge can tombstone the row between the page composing and the lookup returning.
     * Caching it would put deleted content on screen — the same race `selectArticle` guards.
     */
    @Test
    fun requestArticleContentDiscardsARowTombstonedSinceThePageComposed() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, content = "<p>gone</p>")
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        driver.stampArticleDeleted("a1", deletedAt = 10L)
        vm.requestArticleContent("a1")
        testScheduler.advanceUntilIdle()

        assertFalse("a1" in vm.articleContents.value)
    }

    /**
     * The cache does *not* skip the currently selected article — its body has to still be there
     * after the selection moves on to a neighbour, or the page the user just swiped away from
     * would blank out and reload, losing the reading position the pager exists to preserve
     * (`ArticlePagerSync.readerContents` is what merges the selection's own authoritative row in
     * ahead of this one while it is still current).
     */
    @Test
    fun requestArticleContentAlsoLoadsTheCurrentlySelectedArticle() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, content = "<p>selected</p>")
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.selectArticle(vm.articles.value.single())
        testScheduler.advanceUntilIdle()

        vm.requestArticleContent("a1")
        testScheduler.advanceUntilIdle()

        assertEquals("<p>selected</p>", vm.articleContents.value["a1"]?.content)
        assertEquals("<p>selected</p>", vm.selectedArticle.value?.content)
    }

    /**
     * Bodies survive the selection moving to a neighbour — otherwise the page just swiped away
     * from would blank out under the pager, exactly the regression this cache exists to prevent.
     */
    @Test
    fun requestedContentSurvivesTheSelectionMovingElsewhere() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, content = "<p>first</p>")
        db.insertArticle("a2", "f1", isRead = 0L, content = "<p>second</p>")
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        val a1 = vm.articles.value.first { it.id == "a1" }
        val a2 = vm.articles.value.first { it.id == "a2" }
        vm.selectArticle(a1)
        testScheduler.advanceUntilIdle()
        vm.requestArticleContent("a1")
        testScheduler.advanceUntilIdle()

        vm.selectArticle(a2)
        testScheduler.advanceUntilIdle()

        assertEquals("<p>first</p>", vm.articleContents.value["a1"]?.content)
    }

    /** Forgetting the cache is what keeps a long reading session from holding every body it ever
     * paged past for the ViewModel's whole life once the reader leaves the composition. */
    @Test
    fun clearArticleContentsForgetsEveryHeldBody() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1", isRead = 0L, content = "<p>content</p>")
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        vm.requestArticleContent("a1")
        testScheduler.advanceUntilIdle()
        assertTrue("a1" in vm.articleContents.value)

        vm.clearArticleContents()

        assertTrue(vm.articleContents.value.isEmpty())
    }

    /**
     * A long reading session must not accumulate every body it has ever paged past —
     * `ARTICLE_CONTENT_CACHE_LIMIT` bounds the map, dropping the oldest entry first.
     */
    @Test
    fun articleContentsEvictsTheOldestEntryPastTheCacheLimit() = runTest {
        db.insertFeed("f1")
        val ids = (1..ARTICLE_CONTENT_CACHE_LIMIT + 2).map { "a$it" }
        ids.forEachIndexed { index, id ->
            db.insertArticle(id, "f1", isRead = 0L, content = "<p>$id</p>", publishedAt = index.toLong(), createdAt = index.toLong())
        }
        val vm = newViewModel()
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        ids.forEach { id ->
            vm.requestArticleContent(id)
            testScheduler.advanceUntilIdle()
        }

        assertEquals(ARTICLE_CONTENT_CACHE_LIMIT, vm.articleContents.value.size)
        // The two requested first are the two dropped; the most recent are all still in hand.
        assertEquals(ids.drop(2).toSet(), vm.articleContents.value.keys)
    }

    // --- newArticleCount (the article list's "new articles" pill) ---

    @Test
    fun newArticleCountIsZeroOnInitialLoad() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1")
        db.insertArticle("a2", "f1")
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()

        // Nothing was "missed" yet — the first emission only seeds the baseline.
        assertEquals(0, vm.newArticleCount.value)
    }

    @Test
    fun newArticleCountIncreasesWhenArticlesAreAddedAfterTheBaselineIsSeeded() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1")
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        assertEquals(0, vm.newArticleCount.value)

        db.insertArticle("a2", "f1")
        db.insertArticle("a3", "f1")
        testScheduler.advanceUntilIdle()

        assertEquals(2, vm.newArticleCount.value)
    }

    @Test
    fun markArticlesSeenDropsOnlyTheReportedIdsFromTheCount() = runTest {
        db.insertFeed("f1")
        // A non-empty baseline before the VM even starts — an empty-then-filled one is its own
        // "still seeding" case (see NewArticleTracking.withList) and would leave nothing here for
        // markArticlesSeen to trim.
        db.insertArticle("seed", "f1", publishedAt = 100L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()

        db.insertArticle("a1", "f1", publishedAt = 200L)
        db.insertArticle("a2", "f1", publishedAt = 300L)
        testScheduler.advanceUntilIdle()
        assertEquals(2, vm.newArticleCount.value)

        // Display order is a2, a1, seed: reporting a1 as the viewport leaves a2 above it, on the
        // fresh side, so it still counts (see freshSideUnseenCount).
        vm.markArticlesSeen(listOf("a1"))
        testScheduler.advanceUntilIdle()
        assertEquals(1, vm.newArticleCount.value)
    }

    @Test
    fun anArticleLandingBelowTheViewportIsNotCountedButOneAboveIs() = runTest {
        db.insertFeed("f1")
        db.insertArticle("s1", "f1", publishedAt = 1000L)
        db.insertArticle("s2", "f1", publishedAt = 2000L)
        db.insertArticle("s3", "f1", publishedAt = 3000L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        // Scrolled partway down: only s2 is on screen (display order s3, s2, s1).
        vm.markArticlesSeen(listOf("s2"))
        testScheduler.advanceUntilIdle()

        // An older publish date sorts it below the viewport — scrolling to the top would never
        // bring it on screen, so it must not hold the pill up.
        db.insertArticle("old", "f1", publishedAt = 500L)
        testScheduler.advanceUntilIdle()
        assertEquals(0, vm.newArticleCount.value)

        db.insertArticle("fresh", "f1", publishedAt = 4000L)
        testScheduler.advanceUntilIdle()
        assertEquals(1, vm.newArticleCount.value)
    }

    @Test
    fun scrollingToTheFreshEndClearsTheCountEvenWithUnseenArticlesFurtherDown() = runTest {
        db.insertFeed("f1")
        db.insertArticle("s1", "f1", publishedAt = 1000L)
        db.insertArticle("s2", "f1", publishedAt = 2000L)
        db.insertArticle("s3", "f1", publishedAt = 3000L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        vm.markArticlesSeen(listOf("s3"))
        testScheduler.advanceUntilIdle()

        // The reported bug: new articles land above the viewport and below it while the user is
        // scrolled away from the top.
        db.insertArticle("fresh", "f1", publishedAt = 4000L)
        db.insertArticle("old", "f1", publishedAt = 500L)
        testScheduler.advanceUntilIdle()
        assertEquals(1, vm.newArticleCount.value)

        // Scrolled back to the top: "old" is still unseen, but the pill must be gone.
        vm.markArticlesSeen(listOf("fresh", "s3"))
        testScheduler.advanceUntilIdle()
        assertEquals(0, vm.newArticleCount.value)
    }

    @Test
    fun theFreshSideFollowsSortDirection() = runTest {
        db.insertFeed("f1")
        db.insertArticle("s1", "f1", publishedAt = 1000L)
        db.insertArticle("s2", "f1", publishedAt = 2000L)
        db.insertArticle("s3", "f1", publishedAt = 3000L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        vm.markArticlesSeen(listOf("s2"))
        testScheduler.advanceUntilIdle()

        db.insertArticle("fresh", "f1", publishedAt = 4000L)
        db.insertArticle("old1", "f1", publishedAt = 500L)
        db.insertArticle("old2", "f1", publishedAt = 400L)
        testScheduler.advanceUntilIdle()
        assertEquals(1, vm.newArticleCount.value)

        // Oldest first: display is old2, old1, s1, s2, s3, fresh. The fresh side is now below s2,
        // so it is still "fresh" alone that counts — not the two older ones now above the viewport.
        vm.toggleSort()
        testScheduler.advanceUntilIdle()
        assertEquals(1, vm.newArticleCount.value)
    }

    @Test
    fun markAllArticlesSeenClearsTheCount() = runTest {
        db.insertFeed("f1")
        // See markArticlesSeenDropsOnlyTheReportedIdsFromTheCount for why a seed article is needed.
        db.insertArticle("seed", "f1")
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()

        db.insertArticle("a1", "f1")
        db.insertArticle("a2", "f1")
        testScheduler.advanceUntilIdle()
        assertEquals(2, vm.newArticleCount.value)

        vm.markAllArticlesSeen()
        testScheduler.advanceUntilIdle()
        assertEquals(0, vm.newArticleCount.value)
    }

    @Test
    fun switchingFiltersDoesNotCountThePreviousFilterSExistingArticlesAsNew() = runTest {
        db.insertFeed("f1")
        db.insertArticle("a1", "f1")
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Feed("f1"))
        testScheduler.advanceUntilIdle()
        assertEquals(0, vm.newArticleCount.value)

        // All still contains a1 — already present before tracking on this filter began — so
        // switching must not treat it as new just because the query itself is now different.
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        assertEquals(0, vm.newArticleCount.value)
    }

    @Test
    fun togglingUnreadOnlyOrSortDirectionDoesNotChangeTheCount() = runTest {
        db.insertFeed("f1")
        // See markArticlesSeenDropsOnlyTheReportedIdsFromTheCount for why a seed article is needed.
        db.insertArticle("seed", "f1", isRead = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()

        db.insertArticle("a1", "f1", isRead = 0L)
        testScheduler.advanceUntilIdle()
        assertEquals(1, vm.newArticleCount.value)

        vm.setUnreadOnly(true)
        testScheduler.advanceUntilIdle()
        assertEquals(1, vm.newArticleCount.value)

        vm.setUnreadOnly(false)
        vm.toggleSort()
        testScheduler.advanceUntilIdle()
        assertEquals(1, vm.newArticleCount.value)
    }

    @Test
    fun newArticleCountIsZeroWhileSearchIsActive() = runTest {
        db.insertFeed("f1")
        // See markArticlesSeenDropsOnlyTheReportedIdsFromTheCount for why a seed article is needed.
        db.insertArticle("seed", "f1", content = "<p>unrelated</p>")
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        vm.setSearchBarVisible(true)
        testScheduler.advanceUntilIdle()

        db.insertArticle("a1", "f1", content = "<p>hello world</p>")
        testScheduler.advanceUntilIdle()
        assertEquals(1, vm.newArticleCount.value)

        vm.setSearchQuery("hello")
        testScheduler.advanceUntilIdle()
        assertTrue(vm.searchActive.value)
        assertEquals(0, vm.newArticleCount.value)
    }

    @Test
    fun newArticleCountStaysZeroWhenAFilterThatStartedEmptyGetsItsFirstArticles() = runTest {
        // A brand-new feed: selecting its filter before anything has been fetched starts the raw
        // query at an empty list, matching the real subscribe flow this guards against.
        db.insertFeed("f1")
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Feed("f1"))
        testScheduler.advanceUntilIdle()
        assertEquals(0, vm.newArticleCount.value)

        // The initial fetch lands — nothing in the empty list could have been missed, so this
        // becomes the new baseline rather than a batch of "new" articles. A single transaction,
        // matching FeedRepository.applyFetch's own real insert (a whole fetch's articles commit
        // together): SQLDelight coalesces query-listener notifications per transaction, so two
        // separate (non-transactional) inserts here would instead surface as two raw-query
        // emissions — the first re-seeding the baseline to {a1}, the second then correctly (but
        // misleadingly, for this test) detecting a2 as new relative to that baseline.
        db.transaction {
            db.insertArticle("a1", "f1")
            db.insertArticle("a2", "f1")
        }
        testScheduler.advanceUntilIdle()

        assertEquals(0, vm.newArticleCount.value)
    }

    @Test
    fun subscribingAFeedDoesNotCountItsArticlesAsNew() = runTest {
        db.insertFeed("f1")
        // A non-empty baseline on the currently selected filter (All), established before
        // subscribing — otherwise this couldn't be distinguished from the already-covered
        // empty-baseline case (see NewArticleTracking.withList).
        db.insertArticle("seed", "f1")
        val vm = newViewModel(feedFetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) })
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        assertEquals(0, vm.newArticleCount.value)

        vm.subscribeFeeds(listOf("https://ex.com/feed"))
        testScheduler.advanceUntilIdle()

        // The new feed's own fetched article is right there in the list the user is already
        // looking at — it was never "missed".
        assertEquals(0, vm.newArticleCount.value)
    }

    @Test
    fun subscribingAFeedKeepsExistingUnseenArticlesCounted() = runTest {
        db.insertFeed("f1")
        // See markArticlesSeenDropsOnlyTheReportedIdsFromTheCount for why a seed article is needed.
        db.insertArticle("seed", "f1")
        val vm = newViewModel(feedFetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) })
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()

        db.insertArticle("a1", "f1")
        db.insertArticle("a2", "f1")
        testScheduler.advanceUntilIdle()
        assertEquals(2, vm.newArticleCount.value)

        vm.subscribeFeeds(listOf("https://ex.com/feed"))
        testScheduler.advanceUntilIdle()

        // Only the subscribed feed's own article is acknowledged; a1/a2 are still unseen.
        assertEquals(2, vm.newArticleCount.value)
    }

    @Test
    fun anArrivalAfterSubscribingAFeedOutsideTheCurrentFilterIsStillCounted() = runTest {
        db.insertFeed("f1")
        // See markArticlesSeenDropsOnlyTheReportedIdsFromTheCount for why a seed article is needed.
        db.insertArticle("seed", "f1")
        val vm = newViewModel(feedFetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) })
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Feed("f1"))
        testScheduler.advanceUntilIdle()
        assertEquals(0, vm.newArticleCount.value)

        // The new feed is outside Feed(f1), so this filter's raw query never re-emits for it — the
        // baseline must survive rather than being left unseeded.
        vm.subscribeFeeds(listOf("https://ex.com/feed"))
        testScheduler.advanceUntilIdle()
        assertEquals(0, vm.newArticleCount.value)

        db.insertArticle("a1", "f1")
        testScheduler.advanceUntilIdle()

        assertEquals(1, vm.newArticleCount.value)
    }

    @Test
    fun reStarringAnExistingArticleWhileBrowsingStarredIsNotCountedAsNew() = runTest {
        db.insertFeed("f1")
        db.insertArticle("seed", "f1", isStarred = 1L)
        db.insertArticle("a1", "f1", isStarred = 1L)
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()
        assertEquals(0, vm.newArticleCount.value)

        // Unstarring drops a1 from Starred's raw query (the row stays on screen via the unstar pin)...
        vm.toggleStar(vm.articles.value.first { it.id == "a1" })
        testScheduler.advanceUntilIdle()
        assertEquals(0, vm.newArticleCount.value)

        // ...and re-starring brings it back into the query: new to the id set, but an existing row,
        // so it must not surface as a "new article".
        vm.toggleStar(vm.articles.value.first { it.id == "a1" })
        testScheduler.advanceUntilIdle()
        assertEquals(1L, vm.articles.value.first { it.id == "a1" }.is_starred)
        assertEquals(0, vm.newArticleCount.value)
    }

    @Test
    fun anExistingArticleStarredElsewhereWhileBrowsingStarredIsNotCountedAsNew() = runTest {
        db.insertFeed("f1")
        db.insertArticle("seed", "f1", isStarred = 1L)
        db.insertArticle("a1", "f1")
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()
        assertEquals(0, vm.newArticleCount.value)

        // e.g. a star made on another device arriving via sync: a1 enters Starred's query for the
        // first time, but it is an existing row, not a newly arrived article.
        db.articlesQueries.updateStarStatus(1L, 100L, 100L, "a1")
        testScheduler.advanceUntilIdle()
        assertEquals(setOf("seed", "a1"), vm.articles.value.map { it.id }.toSet())
        assertEquals(0, vm.newArticleCount.value)
    }

    @Test
    fun movingAnExistingFeedIntoTheViewedFolderDoesNotCountItsArticlesAsNew() = runTest {
        db.insertFolder("d1", "Folder")
        db.insertFeed("f1", folderId = "d1")
        db.insertFeed("f2")
        db.insertArticle("seed", "f1")
        db.insertArticle("a1", "f2")
        db.insertArticle("a2", "f2")
        val vm = newViewModel()
        subscribeAll(vm)
        vm.selectFilter(ArticleFilter.Folder("d1"))
        testScheduler.advanceUntilIdle()
        assertEquals(0, vm.newArticleCount.value)

        vm.moveFeed("f2", "d1")
        testScheduler.advanceUntilIdle()
        assertEquals(setOf("seed", "a1", "a2"), vm.articles.value.map { it.id }.toSet())
        assertEquals(0, vm.newArticleCount.value)

        // A genuinely new article in the moved feed still counts.
        db.insertArticle("a3", "f2")
        testScheduler.advanceUntilIdle()
        assertEquals(1, vm.newArticleCount.value)
    }

    // --- ArticleListMode.Starred ---

    /** Feed f1 in folder d1 and tag t1: s1 starred+read, s2 starred+unread, u1 unstarred+unread, newest first. */
    private fun TestScope.starredModeViewModel(dispatcher: CoroutineDispatcher = UnconfinedTestDispatcher(testScheduler)): HomeViewModel {
        db.insertFolder("d1", "Folder")
        db.insertFeed("f1", folderId = "d1")
        db.insertTag("t1", "Tag")
        db.insertFeedTag("f1", "t1")
        db.insertArticle("s1", "f1", title = "Kotlin s1", content = "kotlin", isRead = 1L, isStarred = 1L, publishedAt = 3L, createdAt = 3L)
        db.insertArticle("s2", "f1", title = "Kotlin s2", content = "kotlin", isRead = 0L, isStarred = 1L, publishedAt = 2L, createdAt = 2L)
        db.insertArticle("u1", "f1", title = "Kotlin u1", content = "kotlin", isRead = 0L, isStarred = 0L, publishedAt = 1L, createdAt = 1L)
        val vm = newViewModel(dispatcher = dispatcher)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        return vm
    }

    @Test
    fun starredModeNarrowsEveryNonStarredFilterToStarredArticlesIncludingRead() = runTest {
        val vm = starredModeViewModel()
        vm.setMode(ArticleListMode.Starred)
        for (filter in listOf(ArticleFilter.All, ArticleFilter.Feed("f1"), ArticleFilter.Folder("d1"), ArticleFilter.Tag("t1"))) {
            vm.selectFilter(filter)
            testScheduler.advanceUntilIdle()
            assertEquals(ArticleListMode.Starred, vm.mode.value, "mode under $filter")
            assertEquals(listOf("s1", "s2"), vm.articles.value.map { it.id }, "rows under $filter")
            assertFalse(vm.unreadOnly.value)
        }
    }

    @Test
    fun starredModeIsUnavailableUnderTheStarredFilterAndSurvivesAVisitToIt() = runTest {
        val vm = starredModeViewModel()
        vm.setMode(ArticleListMode.Starred)
        testScheduler.advanceUntilIdle()
        assertTrue(vm.starredModeEnabled.value)

        vm.selectFilter(ArticleFilter.Starred)
        testScheduler.advanceUntilIdle()
        assertFalse(vm.starredModeEnabled.value)
        assertEquals(ArticleListMode.All, vm.mode.value)
        // Choosing it there is ignored.
        vm.setMode(ArticleListMode.Starred)
        testScheduler.advanceUntilIdle()
        assertEquals(ArticleListMode.All, vm.mode.value)

        vm.selectFilter(ArticleFilter.Feed("f1"))
        testScheduler.advanceUntilIdle()
        assertTrue(vm.starredModeEnabled.value)
        assertEquals(ArticleListMode.Starred, vm.mode.value)
        assertEquals(listOf("s1", "s2"), vm.articles.value.map { it.id })
    }

    @Test
    fun choosingUnreadUnderTheStarredFilterKeepsStarredModeForTheWayBack() = runTest {
        val vm = starredModeViewModel()
        vm.setMode(ArticleListMode.Starred)
        vm.selectFilter(ArticleFilter.Starred)
        vm.setMode(ArticleListMode.Unread)
        testScheduler.advanceUntilIdle()
        assertEquals(ArticleListMode.Unread, vm.mode.value)

        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()

        assertEquals(ArticleListMode.Starred, vm.mode.value)
        val saved = LocalSettingsStore(dirOverride = dir).load()
        assertEquals(true, saved.lastUnreadOnlyStarred)
        assertNotEquals(true, saved.lastUnreadOnly)
    }

    @Test
    fun aVisitToTheStarredFilterLeavesStarredModeOffWhenItWasOff() = runTest {
        val vm = starredModeViewModel()
        vm.selectFilter(ArticleFilter.Starred)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()

        assertEquals(ArticleListMode.All, vm.mode.value)
        assertEquals(listOf("s1", "s2", "u1"), vm.articles.value.map { it.id })
    }

    /** The reported round trip must still bring Unread back, whatever is chosen inside Starred. */
    @Test
    fun unreadModeSurvivesAVisitToTheStarredFilterWithOrWithoutStarredMode() = runTest {
        val vm = starredModeViewModel()
        vm.setMode(ArticleListMode.Unread)
        vm.selectFilter(ArticleFilter.Starred)
        vm.setMode(ArticleListMode.Unread)
        vm.setMode(ArticleListMode.All)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        assertEquals(ArticleListMode.Unread, vm.mode.value)
        assertEquals(true, LocalSettingsStore(dirOverride = dir).load().lastUnreadOnly)

        vm.setMode(ArticleListMode.Starred)
        vm.selectFilter(ArticleFilter.Starred)
        vm.selectFilter(ArticleFilter.All)
        testScheduler.advanceUntilIdle()
        assertEquals(ArticleListMode.Starred, vm.mode.value)
        assertEquals(true, LocalSettingsStore(dirOverride = dir).load().lastUnreadOnly)
    }

    @Test
    fun starredModeIsNotPersistedAndANewSessionStartsFromTheSavedUnreadState() = runTest {
        val vm = starredModeViewModel()
        vm.setMode(ArticleListMode.Unread)
        vm.setMode(ArticleListMode.Starred)
        testScheduler.advanceUntilIdle()
        assertEquals(ArticleListMode.Starred, vm.mode.value)

        val next = newViewModel()
        subscribeAll(next)
        testScheduler.advanceUntilIdle()
        assertEquals(ArticleListMode.Unread, next.mode.value)
    }

    @Test
    fun leavingStarredModeRestoresTheSavedUnreadState() = runTest {
        val vm = starredModeViewModel()
        vm.setMode(ArticleListMode.Unread)
        vm.setMode(ArticleListMode.Starred)
        vm.setMode(ArticleListMode.All)
        testScheduler.advanceUntilIdle()
        assertEquals(ArticleListMode.All, vm.mode.value)
        assertEquals(listOf("s1", "s2", "u1"), vm.articles.value.map { it.id })
        assertEquals(false, LocalSettingsStore(dirOverride = dir).load().lastUnreadOnly)
    }

    @Test
    fun choosingTheCurrentModeAgainChangesNothing() = runTest {
        val vm = starredModeViewModel()
        vm.selectFilter(ArticleFilter.Feed("f1"))
        vm.setMode(ArticleListMode.Starred)
        testScheduler.advanceUntilIdle()
        vm.setStarred(vm.row("s2"), starred = false)
        testScheduler.advanceUntilIdle()

        // ⌘/Ctrl+3 while already starred: the unstarred row is not dropped.
        vm.setMode(ArticleListMode.Starred)
        testScheduler.advanceUntilIdle()
        assertEquals(ArticleListMode.Starred, vm.mode.value)
        assertEquals(true, "s2" in vm.articles.value.map { it.id })
    }

    @Test
    fun articleUnstarredInStarredModeStaysUntilTheModeIsChosenAgain() = runTest {
        val vm = starredModeViewModel()
        vm.selectFilter(ArticleFilter.Feed("f1"))
        vm.setMode(ArticleListMode.Starred)
        testScheduler.advanceUntilIdle()

        vm.setStarred(vm.row("s2"), starred = false)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("s1", "s2"), vm.articles.value.map { it.id })
        assertEquals(0L, vm.row("s2").is_starred)

        vm.setMode(ArticleListMode.All)
        vm.setMode(ArticleListMode.Starred)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("s1"), vm.articles.value.map { it.id })
    }

    @Test
    fun starredModeNarrowsSearchResults() = runTest {
        val vm = starredModeViewModel()
        ftsManagerIndexed(driver)
        vm.setSearchQuery("Kotlin")
        advanceForSearchDebounce()
        assertEquals(setOf("s1", "s2", "u1"), vm.searchResults.value.map { it.article.id }.toSet())

        vm.setMode(ArticleListMode.Starred)
        testScheduler.advanceUntilIdle()
        assertEquals(setOf("s1", "s2"), vm.searchResults.value.map { it.article.id }.toSet())
    }

    @Test
    fun markAllReadInStarredModeMarksOnlyTheRowsShown() = runTest {
        val vm = starredModeViewModel()
        vm.selectFilter(ArticleFilter.Feed("f1"))
        vm.setMode(ArticleListMode.Starred)
        testScheduler.advanceUntilIdle()

        vm.markAllRead()
        testScheduler.advanceUntilIdle()
        assertEquals(1L, dbIsRead("s2"))
        assertEquals(0L, dbIsRead("u1"))
    }

    @Test
    fun markAllReadRightAfterEnteringStarredModeLeavesUnstarredArticlesUnread() = runTest {
        // A lagging background dispatcher, as in production: the starred rows land after the switch.
        val vm = starredModeViewModel(dispatcher = StandardTestDispatcher(testScheduler))
        vm.selectFilter(ArticleFilter.Feed("f1"))
        testScheduler.advanceUntilIdle()

        // No advance in between: the mode is switched at its source, but the derived mode (and the
        // list on screen) still say All when markAllRead runs — its wait must not take that for a match.
        vm.setMode(ArticleListMode.Starred)
        assertEquals(ArticleListMode.All, vm.mode.value)
        vm.markAllRead()
        testScheduler.advanceUntilIdle()
        assertEquals(1L, dbIsRead("s2"))
        assertEquals(0L, dbIsRead("u1"))
    }

    @Test
    fun markAllReadRightAfterSwitchingToTheStarredFilterMarksOnlyItsRows() = runTest {
        // A lagging background dispatcher, as in production: the new filter's query lands after the switch.
        val vm = starredModeViewModel(dispatcher = StandardTestDispatcher(testScheduler))
        vm.selectFilter(ArticleFilter.Feed("f1"))
        testScheduler.advanceUntilIdle()

        vm.selectFilter(ArticleFilter.Starred)
        vm.markAllRead()
        testScheduler.advanceUntilIdle()
        assertEquals(1L, dbIsRead("s2"))
        assertEquals(0L, dbIsRead("u1"))
    }

    @Test
    fun markAllReadRightAfterAFilterSwitchDoesNotPinThePreviousFiltersRows() = runTest {
        db.insertFeed("f2")
        db.insertArticle("x1", "f2", isRead = 0L, publishedAt = 5L, createdAt = 5L)
        // A lagging background dispatcher, as in production: the new filter's query lands after the switch.
        val vm = starredModeViewModel(dispatcher = StandardTestDispatcher(testScheduler))
        vm.selectFilter(ArticleFilter.Feed("f1"))
        testScheduler.advanceUntilIdle()

        vm.selectFilter(ArticleFilter.Feed("f2"))
        vm.markAllRead()
        testScheduler.advanceUntilIdle()
        assertEquals(1L, dbIsRead("x1"))
        assertEquals(0L, dbIsRead("u1"))
        assertEquals(listOf("x1"), vm.articles.value.map { it.id })
    }

    @Test
    fun markAllReadIsDroppedWhenTheSelectionMovesOnBeforeTheListCatchesUp() = runTest {
        val vm = starredModeViewModel()
        vm.selectFilter(ArticleFilter.Feed("f1"))
        testScheduler.advanceUntilIdle()

        vm.setMode(ArticleListMode.Starred)
        vm.markAllRead()
        vm.setMode(ArticleListMode.All)
        testScheduler.advanceUntilIdle()
        assertEquals(0L, dbIsRead("s2"))
        assertEquals(0L, dbIsRead("u1"))
    }

    // --- Pending local writes (foreground-exit flush waits on PendingLocalWrites) ---

    /** Starts a waiter on [pending]'s `awaitIdle()`; it is `isCompleted` once the counter is idle. */
    private fun TestScope.awaitIdleWaiter(pending: PendingLocalWrites): Job =
        backgroundScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { pending.awaitIdle() }

    /** Whether [waiter] has finished, after letting the scheduler deliver its resumption. */
    private fun TestScope.isIdle(waiter: Job): Boolean {
        testScheduler.runCurrent()
        return waiter.isCompleted
    }

    /** Builds a ViewModel over one feed of unread articles whose read/star writes are held. */
    private fun TestScope.newViewModelWithHeldWrites(
        pending: PendingLocalWrites,
        writes: HoldingDispatcher,
    ): HomeViewModel {
        db.insertFeed("f1")
        listOf("a1", "a2").forEachIndexed { index, id ->
            db.insertArticle(id, "f1", isRead = 0L, publishedAt = 2L - index, createdAt = 2L - index, content = "<p>$id</p>")
        }
        val vm = newViewModel(dbWriteDispatcher = writes, pendingLocalWrites = pending)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()
        return vm
    }

    @Test
    fun selectArticleCountsItsReadWriteAsPendingUntilItRuns() = runTest {
        val pending = PendingLocalWrites()
        val writes = HoldingDispatcher()
        val vm = newViewModelWithHeldWrites(pending, writes)
        writes.hold()

        vm.selectArticle(vm.row("a1"))
        val waiter = awaitIdleWaiter(pending)

        assertFalse(isIdle(waiter), "a queued mark-as-read must keep the counter busy")
        assertEquals(0L, dbIsRead("a1"))

        writes.release()
        testScheduler.advanceUntilIdle()

        assertTrue(isIdle(waiter))
        assertEquals(1L, dbIsRead("a1"))
    }

    @Test
    fun setReadCountsItsWriteAsPendingUntilItRuns() = runTest {
        val pending = PendingLocalWrites()
        val writes = HoldingDispatcher()
        val vm = newViewModelWithHeldWrites(pending, writes)
        writes.hold()

        vm.setRead(vm.row("a1"), read = true)
        val waiter = awaitIdleWaiter(pending)

        assertFalse(isIdle(waiter))
        assertEquals(0L, dbIsRead("a1"))

        writes.release()
        testScheduler.advanceUntilIdle()

        assertTrue(isIdle(waiter))
        assertEquals(1L, dbIsRead("a1"))
    }

    @Test
    fun setStarredCountsItsWriteAsPendingUntilItRuns() = runTest {
        val pending = PendingLocalWrites()
        val writes = HoldingDispatcher()
        val vm = newViewModelWithHeldWrites(pending, writes)
        writes.hold()

        vm.setStarred(vm.row("a1"), starred = true)
        val waiter = awaitIdleWaiter(pending)

        assertFalse(isIdle(waiter))
        assertEquals(0L, dbIsStarred("a1"))

        writes.release()
        testScheduler.advanceUntilIdle()

        assertTrue(isIdle(waiter))
        assertEquals(1L, dbIsStarred("a1"))
    }

    @Test
    fun markAllReadCountsItsWriteAsPendingUntilItRuns() = runTest {
        val pending = PendingLocalWrites()
        val writes = HoldingDispatcher()
        val vm = newViewModelWithHeldWrites(pending, writes)
        writes.hold()

        vm.markAllRead()
        val waiter = awaitIdleWaiter(pending)

        assertFalse(isIdle(waiter))
        assertEquals(0L, dbIsRead("a1"))
        assertEquals(0L, dbIsRead("a2"))

        writes.release()
        testScheduler.advanceUntilIdle()

        assertTrue(isIdle(waiter))
        assertEquals(1L, dbIsRead("a1"))
        assertEquals(1L, dbIsRead("a2"))
    }

    /**
     * Right after a filter switch the rows on screen are still the previous list's, so markAllRead
     * defers its write until the list catches up; the counter must stay busy through that wait too.
     */
    @Test
    fun markAllReadStaysPendingWhileTheDisplayedScopeCatchesUp() = runTest {
        val pending = PendingLocalWrites()
        db.insertFeed("f1")
        db.insertFeed("f2")
        db.insertArticle("a1", "f1", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        db.insertArticle("b1", "f2", isRead = 0L, publishedAt = 1L, createdAt = 1L)
        // Holding the ViewModel's background dispatcher keeps the list queries from re-running, so
        // the displayed rows stay All's after the switch.
        val background = HoldingDispatcher()
        val vm = newViewModel(dispatcher = background, pendingLocalWrites = pending)
        subscribeAll(vm)
        testScheduler.advanceUntilIdle()

        background.hold()
        vm.selectFilter(ArticleFilter.Feed("f2"))
        vm.markAllRead()
        val waiter = awaitIdleWaiter(pending)

        assertFalse(isIdle(waiter), "the deferred markAllRead must keep the counter busy")
        assertEquals(0L, dbIsRead("b1"))

        background.release()
        testScheduler.advanceUntilIdle()

        assertTrue(isIdle(waiter))
        assertEquals(1L, dbIsRead("b1"))
        assertEquals(0L, dbIsRead("a1"), "only the requested scope is marked")
    }

    /** A read action on a ViewModel whose scope is already cancelled must not leave the counter busy. */
    @Test
    fun readActionAfterTheScopeIsCancelledLeavesTheCounterIdle() = runTest {
        val pending = PendingLocalWrites()
        val vm = newViewModelWithHeldWrites(pending, HoldingDispatcher())
        val row = vm.row("a1")
        vm.viewModelScope.cancel()

        vm.setRead(row, read = true)
        val waiter = awaitIdleWaiter(pending)

        assertTrue(isIdle(waiter), "a launch into a cancelled scope must still be matched by end()")
        assertEquals(0L, dbIsRead("a1"))
    }
}

private const val RSS = """<?xml version="1.0"?><rss version="2.0"><channel>
<title>Feed</title><link>https://ex.com</link>
<item><title>Post</title><link>https://ex.com/1</link><guid>g1</guid></item>
</channel></rss>"""

private const val DISCOVERY_HTML = """<html><head>
<link rel="alternate" type="application/rss+xml" href="/feed.xml" title="RSS"/>
<link rel="alternate" type="application/atom+xml" href="/atom.xml" title="Atom"/>
</head><body>site</body></html>"""

/**
 * Like [HoldingDispatcher], but lets a test set individual queued blocks aside ([parkLast]) and run
 * them in any order ([run]), while everything else queued can be drained on its own ([drain]).
 * `selectArticle`'s body lookup is the last block it dispatches, so [parkLast] right after the call
 * captures that hydration — and only it — whatever DB-flow work the call queued before it.
 */
private class ParkingDispatcher : CoroutineDispatcher() {
    private val lock = Any()
    private val queue = ArrayDeque<Runnable>()
    private val parked = mutableListOf<Runnable>()
    private var holding = false

    fun hold() {
        synchronized(lock) { holding = true }
    }

    /** Sets the most recently queued block aside until [run] or [release]. */
    fun parkLast(): Runnable = synchronized(lock) { queue.removeLast().also { parked += it } }

    fun hasQueued(): Boolean = synchronized(lock) { queue.isNotEmpty() }

    /** Runs every queued (non-parked) block, including ones queued while draining. */
    fun drain() {
        while (true) {
            val next = synchronized(lock) { queue.removeFirstOrNull() } ?: return
            next.run()
        }
    }

    /** Runs one parked block on the calling thread. */
    fun run(block: Runnable) {
        synchronized(lock) { check(parked.remove(block)) { "not parked" } }
        block.run()
    }

    /** Stops holding and runs every parked, then every queued, block. */
    fun release() {
        val drained = synchronized(lock) {
            holding = false
            (parked + queue).also { parked.clear(); queue.clear() }
        }
        drained.forEach { it.run() }
    }

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        val queued = synchronized(lock) { holding.also { if (it) queue.addLast(block) } }
        if (!queued) block.run()
    }
}

/** Timestamp of a simulated external (another device's sync) write in the unread-pin tests. */
private const val EXTERNAL_WRITE_AT = 200L
