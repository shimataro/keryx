package works.merc.keryx.app.di

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.koin.core.module.Module
import org.koin.core.parameter.parametersOf
import org.koin.dsl.bind
import org.koin.dsl.module
import works.merc.keryx.app.core.AppInfo
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.SystemClock
import works.merc.keryx.app.data.local.DatabaseDriverFactory
import works.merc.keryx.app.data.local.FtsManager
import works.merc.keryx.app.data.local.FtsSearch
import works.merc.keryx.app.data.local.LocalSettingsStore
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.data.remote.FaviconResolver
import works.merc.keryx.app.data.remote.FeedFetcher
import works.merc.keryx.app.data.remote.UpdateDownloader
import works.merc.keryx.app.domain.ActivityCenter
import works.merc.keryx.app.domain.AppForeground
import works.merc.keryx.app.domain.ArticleRepository
import works.merc.keryx.app.domain.CloudConnectionService
import works.merc.keryx.app.domain.CloudSession
import works.merc.keryx.app.domain.FeedRepository
import works.merc.keryx.app.domain.FolderRepository
import works.merc.keryx.app.domain.NetworkUsagePolicy
import works.merc.keryx.app.domain.NewArticleNotifier
import works.merc.keryx.app.domain.LocalWriteFailureReporter
import works.merc.keryx.app.domain.NotificationCenter
import works.merc.keryx.app.domain.OpmlImporter
import works.merc.keryx.app.domain.PendingLocalWrites
import works.merc.keryx.app.domain.RefreshCycleRunner
import works.merc.keryx.app.domain.SettingsFaviconMissStore
import works.merc.keryx.app.domain.SettingsRepository
import works.merc.keryx.app.domain.SyncRepository
import works.merc.keryx.app.domain.SyncScheduler
import works.merc.keryx.app.domain.IdRemaps
import works.merc.keryx.app.domain.TagRepository
import works.merc.keryx.app.domain.UpdateChecker
import works.merc.keryx.app.domain.UpdateRepository
import works.merc.keryx.app.platform.AppDirs
import works.merc.keryx.app.platform.FileIO
import works.merc.keryx.app.platform.NetworkConditionMonitor
import works.merc.keryx.app.platform.SelfUpdateCheckSupport
import works.merc.keryx.app.platform.detectInstallLocation
import works.merc.keryx.app.platform.platformNetworkConditionMonitor
import works.merc.keryx.app.platform.selfUpdateCheckSupported
import works.merc.keryx.app.presentation.home.AddFeedRequests
import works.merc.keryx.app.presentation.home.HomeLaunchSources
import works.merc.keryx.app.presentation.home.HomeViewModel
import works.merc.keryx.app.presentation.home.NotificationAlerts
import works.merc.keryx.app.presentation.home.prepareHomeLaunch
import works.merc.keryx.app.presentation.settings.CloudSyncController
import works.merc.keryx.app.presentation.ManualSync
import works.merc.keryx.app.presentation.settings.OpmlTransfer
import works.merc.keryx.app.presentation.settings.OpmlTransferController
import works.merc.keryx.app.presentation.settings.PreferencesController
import works.merc.keryx.app.presentation.setup.SetupController
import works.merc.keryx.app.presentation.startup.AppStartup

/**
 * Bindings every app built on :shared needs — database, repositories, sync, notifications.
 *
 * Not self-contained: the embedding app's own modules must also provide the
 * [io.ktor.client.HttpClient], token storage, [CloudSession] and the
 * [works.merc.keryx.app.domain.NotificationMessages] for OS notifications (the Compose app's
 * `platformModule` and `appModule` do).
 *
 * These are functions, not `val`s, on purpose: a Koin module caches its singletons inside its own
 * definitions, so reusing one module instance for a second graph (a `KeryxSdk` started again after
 * `close()`, or a test) would hand back the first graph's — possibly closed — instances.
 */
fun sharedModule(): Module = module {
    single<SqlDriver> { DatabaseDriverFactory().create() }
    single { KeryxDatabase(get()) }
    single { FtsManager(get<SqlDriver>()) }
    single { FtsSearch(get<SqlDriver>()) }
    single { LocalSettingsStore() }
    single<Clock> { SystemClock }
    single { NotificationCenter() }
    // Reports the local writes the UI hands off and returns from (see LocalWriteFailureReporter).
    single { LocalWriteFailureReporter(get(), get()) }
    single { ActivityCenter() }
    single { AppForeground() }
    single { NewArticleNotifier(get()) }
    single<NetworkConditionMonitor> { platformNetworkConditionMonitor() }
    // The gate on whether [updateModule] may be used at all (checkForUpdateAndNotify reads it
    // before touching the updater), so it lives here rather than in that optional module: a build
    // without the updater — the Apple app — must still be able to ask, and be told no.
    single<SelfUpdateCheckSupport> { SelfUpdateCheckSupport { selfUpdateCheckSupported } }

    // Long-lived scope for debounced sync + background work. The handler doesn't change any
    // existing behavior (SupervisorJob's semantics and every launch/async's own exception handling
    // are unaffected) — it only keeps an exception that would otherwise reach the platform default
    // handler (stderr, invisible in a packaged .app with no attached console) from vanishing
    // without a trace. That silence is exactly what made a launch()-time IllegalArgumentException
    // in the in-app updater look like a hang instead of a logged failure (see DetachedProcess.kt).
    single {
        val exceptionHandler = CoroutineExceptionHandler { _, e -> Log.error("AppScope", "Uncaught coroutine exception", e) }
        CoroutineScope(SupervisorJob() + Dispatchers.Default + exceptionHandler)
    }

    // Local writes queued off the caller's thread (global settings, feed-list actions) that a
    // foreground-exit sync flush must wait for — one counter shared by those writers and SyncRepository.
    single { PendingLocalWrites() }

    single {
        SyncRepository(
            driver = get(),
            db = get(),
            ftsManager = get(),
            cloudProvider = { get<CloudSession>().current() },
            clock = get(),
            scope = get(),
            activityCenter = get(),
            notificationCenter = get(),
            // Downloaded sync files wait here until merged: user-private and never backed up, unlike
            // the shared temp dir (/tmp on Linux) or the app data dir.
            syncCacheDir = FileIO.join(AppDirs.cacheDir(), "ks-sync"),
            // localDbPath left at its constructor default (platform/DatabaseFile.kt's
            // databaseFilePath(), already the platform-correct real DB path on both desktop and
            // Android) rather than passed here — see that function's own KDoc for why it exists.
            // Lazy for the same reason as cloudProvider: SettingsRepository depends on this class
            // (as its SyncScheduler), so resolving it eagerly here would be a cycle.
            automaticSyncScopeFlow = {
                NetworkUsagePolicy.automaticSyncScopeFlow(
                    condition = get<NetworkConditionMonitor>().condition,
                    mode = get<SettingsRepository>().localSettings.map { it.effectiveMeteredSyncMode },
                )
            },
            compactionAllowedFlow = {
                NetworkUsagePolicy.compactionAllowedFlow(get<NetworkConditionMonitor>().condition)
            },
            pendingLocalWrites = get(),
            // A merge can move tags or folders onto their canonical ids; once it commits, the ids held
            // outside the database follow (IdRemaps). Lazy like the lambdas above.
            publishIdRemaps = { get<IdRemaps>().publishFromDb() },
        )
    }
    single<SyncScheduler> { get<SyncRepository>() }
    single { CloudConnectionService(get(), get(), get()) }

    single { FeedFetcher(get()) { get<SettingsRepository>().getReadTimeoutSeconds() } }
    single { FaviconResolver(get()) }

    // The tag/folder id re-keys (ks_id_remap), republished after a merge re-keys rows; one instance, so
    // SettingsRepository and HomeViewModel rewrite their ids from the same value.
    single { IdRemaps(get<KeryxDatabase>()) }
    single { SettingsRepository(get(), get(), get(), get(), localWriteFailureReporter = get(), pendingLocalWrites = get(), idRemaps = get()) }
    single { ArticleRepository(get(), get(), get(), get()) }
    single { TagRepository(get(), get(), get()) }
    single {
        FeedRepository(
            get(), get(), get(), get(), get(), get(), get(), get(),
            faviconMisses = SettingsFaviconMissStore(get()),
            driver = get(),
            // A refresh's redirect can merge two feeds (FeedIdentitySql.mergeLocally); once it commits,
            // the ids held outside the database follow, as after a sync merge.
            publishIdRemaps = { get<IdRemaps>().publishFromDb() },
        )
    }
    single { FolderRepository(get(), get(), get(), get()) }
    single { OpmlImporter(get(), get(), get()) }
    single {
        val monitor = get<NetworkConditionMonitor>()
        RefreshCycleRunner(get(), get(), get(), get(), get(), get(), get(), get(), get(), appForeground = get()) {
            NetworkUsagePolicy.automaticRefreshAllowed(monitor.condition.first())
        }
    }
}

/**
 * The in-app updater (check → download → install), for apps that update themselves: the Compose
 * desktop and sideloaded-Android builds. An app store or Sparkle build leaves it out — nothing in
 * [sharedModule] depends on it. The embedding app provides the
 * [works.merc.keryx.app.domain.UpdateInstaller].
 */
fun updateModule(): Module = module {
    // Resolved once here rather than left to each of UpdateChecker/UpdateRepository/
    // DesktopUpdateInstaller's own constructor-default detectInstallLocation() call: that default
    // exists only so tests can supply a fake location without DI, not as an invitation for three
    // independent live filesystem probes (InstallLocation.parentWritable actually creates and
    // deletes a temp file) to disagree with each other, or to run three times on the startup path.
    single { detectInstallLocation() }
    single { UpdateChecker(client = get(), currentVersion = AppInfo.version, repoSlug = AppInfo.updateRepo, location = get()) }
    single { UpdateDownloader(get()) }
    single { UpdateRepository(checker = get(), downloader = get(), installer = get(), notificationCenter = get(), scope = get(), location = get()) }
}

/**
 * The shared screen state holders (see `presentation/`), which every UI binds the same way: the
 * Compose app's `appModule` and the Apple app's `KeryxSdk` both include it.
 */
fun presentationModule(): Module = module {
    // Built with a HomeLaunch parameter (parametersOf), never without: whoever resolves it first must
    // have run prepareHomeLaunch off the UI thread, or resolving it throws — it would otherwise read
    // the database on the UI thread.
    single { params ->
        HomeViewModel(
            get(), get(), get(), get(), get(), get(), get(), get(), get(), get(),
            pendingLocalWrites = get(), localWriteFailureReporter = get(), idRemaps = get(),
            homeLaunch = params.get(),
        )
    }
    single { HomeLaunchSources(get(), get(), get(), get(), get(), get()) }
    single {
        AppStartup(
            scope = get(),
            // Any statement opens the file, and creates or migrates it, where the driver does so lazily (Android).
            openDatabase = { get<SqlDriver>().executeQuery(null, "SELECT 1", { QueryResult.Unit }, 0) },
            prepareUi = { get<PreferencesController>() },
            readHomeLaunch = { prepareHomeLaunch(get()) },
            createHome = { launch -> get<HomeViewModel> { parametersOf(launch) } },
        )
    }
    single { SetupController(get(), get(), get(), get()) }
    single { NotificationAlerts(get()) }
    // Also Home's "Sync now" (HomeViewModel takes it as ManualSync), so every route shares one sync.
    single { CloudSyncController(get(), get(), get(), get(), get(), networkConditionMonitor = get()) } bind ManualSync::class
    single { PreferencesController(get()) }
    single { OpmlTransfer(get(), get(), get(), get()) }
    // Every OPML route (Data tab, File menu, opened .opml file) shares this one busy/result state.
    // Imports run on the app scope (above), so KeryxSdk.close() waits for/cancels one from any UI.
    single { OpmlTransferController(get(), get()) }
    // A link shared to Keryx or a feed: link the app was opened with, held for Home's Add feed dialog.
    single { AddFeedRequests() }
}
