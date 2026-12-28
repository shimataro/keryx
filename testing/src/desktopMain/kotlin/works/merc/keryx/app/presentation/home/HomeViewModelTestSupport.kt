package works.merc.keryx.app.presentation.home

import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.db.SqlDriver
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import works.merc.keryx.app.InMemoryFaviconMissStore
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.data.cloud.CloudCredentials
import works.merc.keryx.app.data.cloud.DropboxAuthManager
import works.merc.keryx.app.data.cloud.OAuthTokens
import works.merc.keryx.app.data.cloud.TokenClearOutcome
import works.merc.keryx.app.data.cloud.TokenSaveOutcome
import works.merc.keryx.app.data.cloud.CloudStorage
import works.merc.keryx.app.data.cloud.TokenStorage
import works.merc.keryx.app.data.local.FtsManager
import works.merc.keryx.app.data.local.FtsSearch
import works.merc.keryx.app.data.local.SetUpSettingsStore
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.data.remote.FaviconResolver
import works.merc.keryx.app.data.remote.FeedFetcher
import works.merc.keryx.app.domain.ActivityCenter
import works.merc.keryx.app.domain.ArticleRepository
import works.merc.keryx.app.domain.CloudConnectionService
import works.merc.keryx.app.domain.FeedRepository
import works.merc.keryx.app.domain.FolderRepository
import works.merc.keryx.app.domain.LocalWriteFailureReporter
import works.merc.keryx.app.domain.NewArticleNotifier
import works.merc.keryx.app.domain.FakeNotificationMessages
import works.merc.keryx.app.domain.NotificationCenter
import works.merc.keryx.app.domain.PendingLocalWrites
import works.merc.keryx.app.domain.RefreshCycleRunner
import works.merc.keryx.app.domain.SettingsRepository
import works.merc.keryx.app.domain.SyncRepository
import works.merc.keryx.app.domain.SyncScheduler
import works.merc.keryx.app.domain.IdRemaps
import works.merc.keryx.app.domain.TagRepository
import works.merc.keryx.app.ftsManagerIndexed
import works.merc.keryx.app.platform.AppDirs
import works.merc.keryx.app.platform.FileIO
import works.merc.keryx.app.presentation.settings.CloudSyncController
import works.merc.keryx.app.presentation.ManualSync
import works.merc.keryx.app.singleProviderCloudSession
import java.io.File
import kotlin.random.Random

/**
 * Shared [HomeViewModel] test fixture, used by every Compose UI test under `ui/home/` that needs a
 * real, DB-backed `HomeViewModel` (feed-list drag/rename/hit-area/search/notification tests). Kept
 * as its own support file — like [works.merc.keryx.app.DbTestSupport] — rather than embedded in one
 * test file, since burying it in a single test's file is what let several call sites drift out of
 * step with its teardown contract (see [HomeViewModelFixture.close]).
 */

class HomeViewModelFixtureTokenStorage : TokenStorage {
    private var stored: CloudCredentials? = null
    override fun save(credentials: CloudCredentials): TokenSaveOutcome {
        stored = credentials
        return TokenSaveOutcome.SECURE
    }
    override fun load(): Result<CloudCredentials?> = Result.Ok(stored)
    override fun clear(): TokenClearOutcome {
        stored = null
        return TokenClearOutcome.CLEARED
    }
}

private fun notFoundHttpClient(): HttpClient = HttpClient(MockEngine { respond("", HttpStatusCode.NotFound) }) {
    followRedirects = false
    expectSuccess = false
    install(HttpTimeout)
}

/**
 * Bundles the [HomeViewModel] under test with every resource [newHomeViewModel] creates outside
 * its own [HomeViewModel.viewModelScope] — the SQL [driver] itself, [SyncRepository]'s
 * channel-consumer scope, and the MockEngine [HttpClient]s — so a test can release all of them, in
 * the one order that's safe, via [close].
 */
class HomeViewModelFixture(
    val vm: HomeViewModel,
    val syncRepository: SyncRepository,
    private val driver: SqlDriver,
    private val syncScope: CoroutineScope,
    private val httpClients: List<HttpClient>,
    // The CloudSyncController [newHomeViewModel] built as the ViewModel's ManualSync, when it built
    // one (null when the caller supplied its own ManualSync).
    private val ownedManualSync: CloudSyncController? = null,
    // The directories [newHomeViewModel] made for the sync repository; the settings beside them are the caller's to keep.
    private val syncDirs: List<File> = emptyList(),
) {
    /**
     * Cancels every scope this fixture owns and *joins* it before [driver] is closed.
     *
     * `cancelAndJoin`, not a plain `cancel`: cancellation is cooperative, and
     * [ComposeUiTest.waitForIdle] does not pump the AWT event queue — `SkikoComposeUiTest`'s
     * `waitForIdle` only advances Compose's own test clock and checks for pending snapshot/scene
     * invalidations, it never touches `java.awt.EventQueue`. So a continuation already queued on
     * `Dispatchers.Main` (the EDT — where [HomeViewModel.viewModelScope] and its
     * `SharingStarted.Eagerly` DB collectors run) would otherwise still resume against a [driver]
     * this function had already closed. That throws `stmt pointer is closed` with nobody to catch
     * it, which then surfaces flakily — on whichever *other* test happens to run next — as
     * `kotlinx.coroutines.test.UncaughtExceptionsBeforeTest`. Same reasoning, and the same fix, as
     * `SettingsViewModelTest.tearDown`.
     */
    suspend fun close() {
        stop()
        driver.close()
    }

    /**
     * Everything [close] does except closing [driver]: cancels and joins every scope this fixture
     * owns, closes its HTTP clients and deletes its sync directories. For several fixtures over one shared driver — stop every one
     * of them first, then close the driver once, so no fixture's queued DB continuation can resume
     * against a driver another fixture's teardown already closed.
     */
    suspend fun stop() {
        vm.viewModelScope.coroutineContext.job.cancelAndJoin()
        ownedManualSync?.viewModelScope?.coroutineContext?.job?.cancelAndJoin()
        syncScope.coroutineContext.job.cancelAndJoin()
        httpClients.forEach { it.close() }
        syncDirs.forEach { it.deleteRecursively() }
    }
}

/**
 * Builds a real [HomeViewModel] over an already-seeded [db] — every dispatcher is
 * [Dispatchers.Unconfined] so DB writes triggered by a gesture (e.g. via [FeedRepository.moveFeed])
 * apply synchronously within the test.
 *
 * Prefer [ComposeUiTest.useHomeViewModel] in a Compose UI test: it wraps this together with the
 * matching [HomeViewModelFixture.close], so teardown can't be forgotten, misplaced, or
 * mis-ordered. Call this directly only for a plain (non-Compose) `HomeViewModel` test, where the
 * caller must still `try { … } finally { runBlocking { fixture.close() } }` itself.
 *
 * Pass an [activityCenter] explicitly only when the caller needs to observe or drive it itself
 * (e.g. via [ActivityCenter.trackFeedRefresh]); it holds no coroutines, so there is nothing of its
 * own to tear down either way.
 *
 * Everything created below is tracked in `cleanupOnFailure` as it's built, and unwound in reverse
 * if a later step throws — [HomeViewModelFixture.close] is only reachable once this function
 * actually returns a [HomeViewModelFixture], so a throw partway through (e.g. from [HomeViewModel]'s
 * own constructor) would otherwise leak whatever was already created — the MockEngine clients and
 * [SyncRepository]'s channel-consumer scope — well before this function has a fixture to hand back
 * to a caller who could ever release them.
 */
fun newHomeViewModel(
    driver: SqlDriver,
    db: KeryxDatabase,
    syncScheduler: SyncScheduler = SyncScheduler {},
    clock: Clock = Clock { 0L },
    activityCenter: ActivityCenter = ActivityCenter(),
    tokenStorage: TokenStorage = HomeViewModelFixtureTokenStorage(),
    appKey: String = "",
    // [SyncRepository]'s channel-consumer scope. The fixture owns and cancels it either way (in
    // [HomeViewModelFixture.close], or in the failure cleanup below); overridable only so a test
    // can observe that cancellation.
    syncScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
    // Test-only injection point, invoked right after every resource that needs cleanup has been
    // built and before the repositories that use them: lets a test simulate a late constructor
    // throwing, to verify the failure-cleanup below actually runs. A no-op default keeps every
    // other caller unaffected.
    injectFailureAfterActivityCenter: () -> Unit = {},
    // Home's "Sync now" delegate. Null (the default) builds the real one — a CloudSyncController
    // over this fixture's own session, settings, sync repository and [activityCenter], so the sync
    // button's enabled state behaves as in production — which [HomeViewModelFixture.close] tears
    // down. A test that wants to drive it directly passes a FakeManualSync instead.
    manualSync: ManualSync? = null,
    // The ViewModel's background dispatcher (its flows and selectArticle's body lookup) — overridable
    // so a test can hold a hydration mid-flight with a HoldingDispatcher.
    dispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    // Where the ViewModel's read/star writes run — overridable so a test can hold one mid-flight.
    dbWriteDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    // The counter of the ViewModel's requested-but-not-yet-run local writes — overridable so a test
    // can observe it.
    pendingLocalWrites: PendingLocalWrites = PendingLocalWrites(),
    // Where the ViewModel reports a write that failed — overridable so a test can observe it.
    localWriteFailureReporter: LocalWriteFailureReporter = LocalWriteFailureReporter(NotificationCenter(), clock),
    // The tag/folder id re-keys the settings and the ViewModel observe — overridable so a test can
    // publish a re-key ([IdRemaps.publishFromDb]) after changing `ks_id_remap` itself.
    idRemaps: IdRemaps = IdRemaps(db, Dispatchers.Unconfined),
    // The directory holding `local_settings.json`. Null (the default) uses a fresh, unique one; a test
    // that models a process restart passes the previous fixture's, so the saved state is restored.
    settingsDir: String? = null,
    // The connected cloud storage as the sync repository sees it; none by default.
    cloudProvider: () -> CloudStorage? = { null },
    localDbPath: String = "unused",
    // What the feed/article/tag/folder repositories run on — overridable so a test can tell their
    // list queries (off the constructing thread in production) from a read the constructor makes itself.
    repositoryDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    // Reads the restored state the ViewModel is built with. A test can let something happen between
    // that read and the construction, or read it on another thread as production does.
    prepareLaunch: (HomeLaunchSources) -> HomeLaunch = ::readHomeLaunch,
): HomeViewModelFixture {
    // A fresh, unique directory per call (not a fixed name shared across every test in this file):
    // LocalSettingsStore persists lastFilter/collapsedFolderIds/etc. to a JSON file there, and a
    // shared path would leak state between tests within the same run (e.g. a filter selected by
    // one test becoming the *restored* initial filter of the next), exactly like
    // `HomeViewModelTest`'s per-instance `Random.nextInt()`-suffixed directory.
    val dir = settingsDir ?: FileIO.join(AppDirs.tempDir(), "home-vm-test-${Random.nextInt()}")
    val cleanupOnFailure = mutableListOf<() -> Unit>()
    try {
        val fetcherClient = notFoundHttpClient().also { client -> cleanupOnFailure += { client.close() } }
        val faviconClient = notFoundHttpClient().also { client -> cleanupOnFailure += { client.close() } }
        val articleRepository = ArticleRepository(db, FtsSearch(driver), syncScheduler, clock, repositoryDispatcher)
        val feedRepository = FeedRepository(
            db, FeedFetcher(fetcherClient), FaviconResolver(faviconClient), articleRepository,
            ftsManagerIndexed(driver), syncScheduler, NotificationCenter(),
            clock, repositoryDispatcher,
            faviconMisses = InMemoryFaviconMissStore(),
            driver = driver,
        )
        val tagRepository = TagRepository(db, syncScheduler, clock, repositoryDispatcher)
        val folderRepository = FolderRepository(db, feedRepository, syncScheduler, clock, repositoryDispatcher)
        val settingsRepository = SettingsRepository(
            db, SetUpSettingsStore(dir), syncScheduler, clock, writeDispatcher = Dispatchers.Unconfined,
            idRemaps = idRemaps,
        )
        cleanupOnFailure += { syncScope.cancel() }
        injectFailureAfterActivityCenter()
        // Directories of its own: by default these are the app's real ones, and a disconnect deletes saved sends.
        val syncDirs = listOf("sync-temp", "sync-data").map { File(dir, it).apply { mkdirs() } }
        cleanupOnFailure += { syncDirs.forEach { it.deleteRecursively() } }
        val syncRepository = SyncRepository(
            driver = driver,
            db = db,
            ftsManager = FtsManager(driver),
            cloudProvider = cloudProvider,
            clock = clock,
            scope = syncScope,
            activityCenter = activityCenter,
            notificationCenter = NotificationCenter(),
            localDbPath = localDbPath,
            tempDir = syncDirs[0].path,
            dataDir = syncDirs[1].path,
        )
        val authClient = HttpClient(MockEngine { respond("{}", HttpStatusCode.OK) }) { expectSuccess = false }
            .also { client -> cleanupOnFailure += { client.close() } }
        val authManager = DropboxAuthManager(authClient, clock = clock)
        val cloudSession = singleProviderCloudSession(
            client = authClient,
            tokenStorage = tokenStorage,
            authManager = authManager,
            clientId = appKey,
            clock = clock,
        )
        val refreshCycleRunner = RefreshCycleRunner(
            activityCenter, feedRepository, syncRepository, cloudSession, NewArticleNotifier(),
            settingsRepository, FakeNotificationMessages(), NotificationCenter(), clock,
        )
        // The controller this fixture creates (and so must tear down) when the caller passed none.
        var ownedManualSync: CloudSyncController? = null
        val effectiveManualSync: ManualSync = manualSync ?: CloudSyncController(
            cloudSession, syncRepository, CloudConnectionService(cloudSession, settingsRepository, syncRepository),
            activityCenter, settingsRepository, Dispatchers.Unconfined,
        ).also { controller ->
            ownedManualSync = controller
            cleanupOnFailure += { controller.viewModelScope.cancel() }
        }
        val vm = HomeViewModel(
            feedRepository, articleRepository, tagRepository, folderRepository, settingsRepository,
            syncRepository, activityCenter, clock, refreshCycleRunner, effectiveManualSync,
            dispatcher, dbWriteDispatcher, pendingLocalWrites,
            localWriteFailureReporter = localWriteFailureReporter,
            homeLaunch = prepareLaunch(
                HomeLaunchSources(
                    feedRepository, articleRepository, tagRepository, folderRepository, settingsRepository, idRemaps,
                ),
            ),
        )
        return HomeViewModelFixture(
            vm, syncRepository, driver, syncScope, listOf(fetcherClient, faviconClient, authClient), ownedManualSync, syncDirs,
        )
    } catch (e: Throwable) {
        cleanupOnFailure.asReversed().forEach { it() }
        throw e
    }
}
