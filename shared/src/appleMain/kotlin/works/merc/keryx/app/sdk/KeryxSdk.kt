package works.merc.keryx.app.sdk

import app.cash.sqldelight.db.SqlDriver
import androidx.lifecycle.viewModelScope
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import org.koin.core.Koin
import org.koin.core.module.Module
import org.koin.core.parameter.parametersOf
import org.koin.dsl.koinApplication
import platform.Foundation.NSError
import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.core.CloudStorageAvailability
import works.merc.keryx.app.core.CloudStorageType
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.runCatchingUnlessCancelled
import works.merc.keryx.app.data.local.FtsManager
import works.merc.keryx.app.data.local.LocalSettings
import works.merc.keryx.app.data.local.LocalSettingsStore
import works.merc.keryx.app.data.local.findDatabaseTooNew
import works.merc.keryx.app.di.applePlatformModule
import works.merc.keryx.app.di.presentationModule
import works.merc.keryx.app.di.sharedModule
import works.merc.keryx.app.domain.AppForeground
import works.merc.keryx.app.data.cloud.nextcloud.NextcloudServerProbe
import works.merc.keryx.app.domain.AuthorizationLauncher
import works.merc.keryx.app.domain.BrowserLoginPageLauncher
import works.merc.keryx.app.domain.ArticleRepository
import works.merc.keryx.app.domain.CloudSession
import works.merc.keryx.app.domain.DefaultAuthorizationLauncher
import works.merc.keryx.app.domain.LoginPageLauncher
import works.merc.keryx.app.domain.FeedRepository
import works.merc.keryx.app.domain.IdRemaps
import works.merc.keryx.app.domain.NewArticleNotifier
import works.merc.keryx.app.domain.NotificationCenter
import works.merc.keryx.app.domain.NotificationMessages
import works.merc.keryx.app.domain.OAuthCallbackParams
import works.merc.keryx.app.domain.OsNotificationSink
import works.merc.keryx.app.domain.RefreshCycleRunner
import works.merc.keryx.app.domain.SettingsRepository
import works.merc.keryx.app.domain.SharedSubscriptions
import works.merc.keryx.app.domain.SyncRepository
import works.merc.keryx.app.domain.SubscribeOutcome
import works.merc.keryx.app.domain.SyncTrigger
import works.merc.keryx.app.domain.backgroundUpdateLoop
import works.merc.keryx.app.domain.parseOAuthUri
import works.merc.keryx.app.domain.runStartupMaintenance
import works.merc.keryx.app.domain.schemeOf
import works.merc.keryx.app.platform.AppDirs
import works.merc.keryx.app.presentation.home.AddFeedController
import works.merc.keryx.app.presentation.home.ArticleListMode
import works.merc.keryx.app.presentation.home.HomeLaunch
import works.merc.keryx.app.presentation.home.HomeViewModel
import works.merc.keryx.app.presentation.home.NotificationAlerts
import works.merc.keryx.app.presentation.home.prepareHomeLaunch
import works.merc.keryx.app.presentation.menu.MenuUiState
import works.merc.keryx.app.presentation.menu.computeMenuUiState
import works.merc.keryx.app.presentation.settings.NextcloudServerController
import works.merc.keryx.app.presentation.settings.CloudSyncController
import works.merc.keryx.app.presentation.settings.OpmlTransfer
import works.merc.keryx.app.presentation.settings.OpmlTransferController
import works.merc.keryx.app.presentation.home.AddFeedRequests
import works.merc.keryx.app.presentation.home.extractSharedFeedUrl
import works.merc.keryx.app.presentation.home.feedSchemeUrl
import works.merc.keryx.app.presentation.settings.requestOpenedOpmlImport
import works.merc.keryx.app.presentation.settings.withdrawOpenedOpmlImport
import works.merc.keryx.app.presentation.settings.PreferencesController
import works.merc.keryx.app.presentation.setup.SetupController
import works.merc.keryx.app.presentation.startup.StartupFailureKind
import works.merc.keryx.app.presentation.startup.startupFailureKind
import kotlin.coroutines.cancellation.CancellationException

private const val TAG = "KeryxSdk"

/**
 * The native Apple app's one entry point into the shared code: builds the object graph (without
 * exposing Koin to Swift) and hands out the state holders and services a SwiftUI screen observes.
 * One instance per process; see `docs/app-architecture.md`'s "Apple Native Apps (SwiftUI)".
 *
 * Every call that can fail for a reason other than cancellation is declared `@Throws`, so it reaches
 * Swift as a thrown `Error` instead of terminating the process.
 */
class KeryxSdk private constructor(private val koin: Koin) {

    private var homeViewModelCreated = false

    /** What Home restores, once [prepareHome] has read it. Readable by tests, never by Swift. */
    internal var homeLaunch: HomeLaunch? = null
        private set

    /**
     * The home screen's shared state holder (filter, selection, article list, search, …). Built on first
     * use from what [prepareHome] read ahead, so that reads no database: use it on the main thread, right
     * after [prepareHome] returns (its construction starts coroutines there that must not overlap it).
     * Throws before [prepareHome] has succeeded.
     */
    val homeViewModel: HomeViewModel by lazy {
        val launch = checkNotNull(homeLaunch) { "prepareHome() has not succeeded yet" }
        koin.get<HomeViewModel> { parametersOf(launch) }.also { homeViewModelCreated = true }
    }

    /** The read [prepareHome] started and that has not failed, so a caller that went away is not read twice. */
    private var homePreparation: Deferred<HomeLaunch>? = null

    /**
     * Reads what Home restores (`prepareHomeLaunch`: the filter, the article, the list mode, once the id
     * re-keys are in), in the background, for [homeViewModel]. Separate from [start] so work that shows
     * no Home — a background refresh — does not wait for it. Does nothing once it has succeeded; after a
     * failure, calling it again tries again. Call it from the main thread, as [homeViewModel] is used.
     *
     * The read runs on the SDK's app scope, so [close] stops it and waits for it before closing the
     * database; a caller that is cancelled stops waiting, and its next call waits for the same read.
     */
    @Throws(Exception::class, CancellationException::class)
    suspend fun prepareHome() {
        if (homeLaunch != null) return
        val preparation = homePreparation
            ?: koin.get<CoroutineScope>().async { prepareHomeLaunch(koin.get()) }.also { homePreparation = it }
        try {
            homeLaunch = preparation.await()
        } catch (e: Throwable) {
            // Failed (or stopped by close): the next call reads again. A caller cancelled while the read
            // goes on leaves it for the next call to wait for.
            if (preparation.isCompleted && homePreparation === preparation) homePreparation = null
            throw e
        }
    }

    val notificationCenter: NotificationCenter get() = koin.get()

    /** Emits the new-articles text for every refresh that found some (also passed to the OS sink). */
    val newArticleNotifier: NewArticleNotifier get() = koin.get()

    val syncRepository: SyncRepository get() = koin.get()

    val settingsRepository: SettingsRepository get() = koin.get()

    /** Test-only handle on the feed subscriptions, which no screen reaches through this class. */
    internal val feedRepository: FeedRepository get() = koin.get()

    val cloudSession: CloudSession get() = koin.get()

    /** Cloud providers configured in this build, in display order. */
    val availableCloudTypes: List<CloudStorageType> get() = CloudStorageAvailability.available

    private var setupControllerCreated = false

    /** The setup/onboarding screen's shared state holder: local-only vs. connecting a provider. */
    val setupController: SetupController get() = koin.get<SetupController>().also { setupControllerCreated = true }

    private var cloudSyncControllerCreated = false

    /** The settings screen's cloud-sync state and actions (connect/disconnect/switch/reconnect/…). */
    val cloudSyncController: CloudSyncController
        get() = koin.get<CloudSyncController>().also { cloudSyncControllerCreated = true }

    /** Typed setters over `LocalSettings`/`global_settings`. */
    val preferences: PreferencesController get() = koin.get()

    /** Builds/parses the OPML document itself; picking a file to write/read stays with Swift. */
    val opml: OpmlTransfer get() = koin.get()

    /**
     * The one OPML busy/result/request state every route shares — the Data settings tab, the File
     * menu (which only [OpmlTransferController.request]s, then shows Settings ▸ Data), and an opened
     * `.opml` file — mirrored in Swift by `OpmlTransferObservable`.
     */
    val opmlController: OpmlTransferController get() = koin.get()

    /**
     * The URL waiting for Home's Add feed dialog (a link shared to Keryx, or a `feed:` link the app was
     * opened with) — the same holder Android's share route uses. Home watches its `pending` request's id
     * and calls `release()` once it can show the dialog.
     */
    val addFeedRequests: AddFeedRequests get() = koin.get()

    /**
     * Asks Home's Add feed dialog to open pre-filled with the first http(s) URL in [text] — what the
     * share extension received ([extractSharedFeedUrl]). Text holding no such URL is ignored, as on
     * Android. Nothing is subscribed until the user confirms in the dialog.
     */
    fun requestAddFeedFromSharedText(text: String) {
        addFeedRequests.requestFromSharedText(text)
    }

    /**
     * Subscribes to the feeds the user confirmed in the share extension (`SharedSubscriptionApplier`),
     * as the inbox entry named [entry], skipping any this entry has already subscribed
     * ([SharedSubscriptions]). New feeds go at the end of the unfiled group, with no tag: unlike the Add
     * feed dialog, what the user has selected when they are applied has nothing to do with them. Their
     * articles are not acknowledged as seen, so any that land in the list on screen count as new arrivals.
     */
    @Throws(Exception::class, CancellationException::class)
    suspend fun subscribeSharedFeeds(entry: String, urls: List<String>): SubscribeOutcome =
        SharedSubscriptions(koin.get(), koin.get()).subscribe(entry, urls)

    /**
     * Forgets which feeds the inbox entries other than [entries] subscribed: those are gone from the
     * inbox, so they are never applied again ([SharedSubscriptions.forgetAllExcept]). Runs on the app's
     * background scope, like [prepareSearchIndexIfAbsent]: its write transaction can wait for a sync
     * merge's lock, which a main-actor caller must not wait for on its own thread.
     */
    @Throws(Exception::class, CancellationException::class)
    suspend fun forgetSharedSubscriptionsExcept(entries: List<String>) {
        koin.get<CoroutineScope>().async { SharedSubscriptions(koin.get(), koin.get()).forgetAllExcept(entries) }.await()
    }

    /**
     * Asks Home's Add feed dialog to open pre-filled with the feed a `feed:` / `feeds:` link names
     * ([feedSchemeUrl]); a link naming none is ignored. Nothing is subscribed until the user confirms.
     */
    fun requestAddFeedFromFeedUrl(url: String) {
        addFeedRequests.requestFromFeedLink(url)
    }

    private var notificationAlertsCreated = false

    /** Which warning/error still needs announcing in a transient surface with no queue of its own —
     * the iOS alert toast (`AlertToastAnnouncement.swift`), Android's foreground Snackbar
     * equivalent, which uses this rather than reimplementing the recurrence-dedup rule. */
    val notificationAlerts: NotificationAlerts
        get() = koin.get<NotificationAlerts>().also { notificationAlertsCreated = true }

    /**
     * Enabled/checked state for a menu/`Commands` item — see
     * [works.merc.keryx.app.presentation.menu.computeMenuUiState]'s own doc for what each
     * parameter gates. Every parameter is explicit (no defaults), so a Swift caller can't silently
     * leave one at a value that enables an item it shouldn't.
     */
    fun menuState(
        onHome: Boolean,
        hasSelectedArticle: Boolean,
        selectedArticleHasUrl: Boolean,
        selectedArticleCanOpenInBrowser: Boolean,
        canSyncNow: Boolean,
        searchActive: Boolean,
        canHideRead: Boolean,
        listMode: ArticleListMode,
        starredModeAvailable: Boolean,
        opmlBusy: Boolean,
        hasSelectedFeed: Boolean,
        feedListKeysActive: Boolean,
        hasRenamableSelection: Boolean,
        selectedFeedHasSiteUrl: Boolean,
        selectedFeedSiteCanOpenInBrowser: Boolean,
    ): MenuUiState = computeMenuUiState(
        onHome = onHome,
        hasSelectedArticle = hasSelectedArticle,
        selectedArticleHasUrl = selectedArticleHasUrl,
        selectedArticleCanOpenInBrowser = selectedArticleCanOpenInBrowser,
        activity = homeViewModel.activity.value,
        canSyncNow = canSyncNow,
        searchActive = searchActive,
        canHideRead = canHideRead,
        listMode = listMode,
        starredModeAvailable = starredModeAvailable,
        opmlBusy = opmlBusy,
        hasSelectedFeed = hasSelectedFeed,
        feedListKeysActive = feedListKeysActive,
        hasRenamableSelection = hasRenamableSelection,
        selectedFeedHasSiteUrl = selectedFeedHasSiteUrl,
        selectedFeedSiteCanOpenInBrowser = selectedFeedSiteCanOpenInBrowser,
    )

    /** A fresh add-feed state machine, one per add-feed sheet, starting with an empty input. */
    fun newAddFeedController(): AddFeedController = newAddFeedController(initialUrl = "")

    /**
     * A fresh add-feed state machine, one per add-feed sheet. An overload rather than a default
     * argument, which does not reach Swift.
     *
     * @param initialUrl The URL the input starts with — one released from [addFeedRequests], or empty.
     */
    fun newAddFeedController(initialUrl: String): AddFeedController {
        val home = homeViewModel
        return AddFeedController(home::resolvePreview, home::subscribeFeeds, initialUrl)
    }

    /**
     * A fresh Nextcloud server-address state machine, one per server sheet.
     *
     * @param initialUrl The address the field starts with — `cloudSyncController.reconnectServerUrl()`
     *   on a reconnect, empty otherwise.
     */
    fun newNextcloudServerController(initialUrl: String): NextcloudServerController {
        val probe = koin.get<NextcloudServerProbe>()
        return NextcloudServerController(probe::probe, initialUrl)
    }

    private var startupJob: Job? = null
    private var refreshLoopJob: Job? = null

    /** Whether the startup maintenance sequence is currently running — for tests. */
    internal val isStartupMaintenanceActive: Boolean get() = startupJob?.isActive == true

    /** Whether the periodic refresh loop is currently running — for tests. */
    internal val isRefreshLoopActive: Boolean get() = refreshLoopJob?.isActive == true

    /**
     * Starts the startup maintenance sequence ([runStartupMaintenance]: cache cleanup, initial
     * sync, feed refresh, update check, FTS heal) and the periodic background-refresh loop
     * ([backgroundUpdateLoop]) on the SDK's own background scope. Call whenever the app becomes
     * active: idempotent, so a repeated call (e.g. from a view that appears more than once) neither
     * reruns the startup sequence nor starts a second overlapping loop — but after [stopRefreshLoop]
     * it restarts the loop, and the startup sequence too if that call interrupted it (a sequence
     * that completed is never rerun). Neither is awaited — like desktop's `main.kt`, both keep
     * running independently for as long as this instance lives.
     */
    @Throws(Exception::class, CancellationException::class)
    fun startMaintenance() {
        val scope = koin.get<CoroutineScope>()
        val previous = startupJob
        if (previous == null || previous.isCancelled) {
            // Join the interrupted run first, so a quick reactivation never overlaps it.
            startupJob = scope.launch {
                previous?.cancelAndJoin()
                runStartupMaintenance(koin)
            }
        }
        if (!isRefreshLoopActive) {
            refreshLoopJob = scope.launch { backgroundUpdateLoop(koin) }
        }
    }

    /**
     * Stops the periodic refresh loop and any unfinished startup sequence (iOS, when the app leaves the
     * foreground): the OS can wake the suspended process for a `BGAppRefreshTask`, and a loop timer
     * expiring — or the startup sequence still running — would then spend the short background slot on
     * work [runBackgroundRefresh] deliberately skips. The next [startMaintenance] starts the loop again,
     * with a fresh interval, and reruns the startup sequence if it was interrupted. Does nothing for
     * whatever is not running.
     */
    fun stopRefreshLoop() {
        refreshLoopJob?.cancel()
        refreshLoopJob = null
        startupJob?.takeIf { it.isActive }?.cancel()
    }

    /**
     * Reports whether the app is in front ([AppForeground]): on macOS whether the main window is the
     * key window, on iOS whether the scene phase is `active`. While it is, an automatic refresh posts
     * no new-article notification (a manual one still does). Call it on every change.
     */
    fun setAppForeground(inForeground: Boolean) {
        koin.get<AppForeground>().set(inForeground)
    }

    /**
     * One background-wake cycle for the OS's periodic refresh (iOS `BGAppRefreshTask`): refreshes
     * every feed, posts the new-article notification, and syncs when a provider is connected
     * ([RefreshCycleRunner.runIfIdle], so it is skipped while the foreground loop already runs a
     * cycle). Unlike [startMaintenance] it neither runs the startup sequence nor rebuilds the FTS
     * index — a background slot is far too short for either.
     *
     * Does nothing before setup completes (like `FeedRefreshWorker`). Cancelling the caller
     * cancels the work and waits for it to finish, so an expired background slot stops it before
     * this throws.
     *
     * @return The total unread count afterwards, for the app icon badge.
     */
    @Throws(Exception::class, CancellationException::class)
    suspend fun runBackgroundRefresh(): Long {
        val settings = koin.get<SettingsRepository>()
        val articles = koin.get<ArticleRepository>()
        if (!settings.isSetupComplete()) return articles.watchUnreadCount().first()
        val work = koin.get<CoroutineScope>().async {
            koin.get<FtsManager>().ensureIndexedIfTableAbsent()
            koin.get<RefreshCycleRunner>().runIfIdle(ArticleFilter.All, SyncTrigger.AUTOMATIC)
            settings.flush()
            articles.watchUnreadCount().first()
        }
        try {
            return work.await()
        } catch (e: CancellationException) {
            // `work` runs on the SDK's scope, not as a child of the caller, so cancelling the caller
            // does not wait for it. Join it here: iOS treats the background task as finished once the
            // caller returns, and would suspend the app with refresh or sync cleanup still running.
            withContext(NonCancellable) { work.cancelAndJoin() }
            throw e
        }
    }

    /**
     * Asks Settings ▸ Data to import an OPML file the app was opened with (mirrors desktop's/Android's
     * own ".opml file association" handling — see [requestOpenedOpmlImport]); `null` [xml] means
     * the file could not be read, which the Data tab then shows as an import failure. The SwiftUI
     * app's Home shows Settings on the Data tab for the waiting request, so a file opened during
     * Setup is imported once Setup is done.
     */
    fun importOpenedOpml(xml: String?) {
        requestOpenedOpmlImport(koin, xml)
    }

    /**
     * Drops an opened OPML document still waiting for Settings ▸ Data, because a newer file was opened
     * and is still being read (see [withdrawOpenedOpmlImport]). A document already being imported is
     * not affected.
     */
    fun withdrawOpenedOpml() {
        withdrawOpenedOpmlImport(koin)
    }

    /**
     * Routes an OAuth redirect the app received (`keryx://oauth2/callback?…`, e.g. from
     * `onOpenURL` or an `ASWebAuthenticationSession`) back into the waiting connect flow.
     *
     * @return `false` when no connect flow was waiting for it, or when the URL could not be parsed
     *   (a malformed percent-escape); the redirect is then dropped, not kept for a flow that starts
     *   later. Never throws: an exception escaping here would reach Swift as a crash.
     */
    fun handleOAuthRedirect(url: String): Boolean {
        val callbacks = oauthCallbacks
        // With no subscriber a SharedFlow drops the value yet `tryEmit` still reports `true`, so the
        // subscriber check is what makes the result mean "delivered".
        if (callbacks.subscriptionCount.value == 0) return false
        val params = runCatching { parseOAuthUri(url) }.getOrElse { return false }
        return callbacks.tryEmit(params)
    }

    /** The callback flow a connect flow collects while it waits for its redirect. */
    internal val oauthCallbacks: MutableSharedFlow<OAuthCallbackParams> get() = koin.get()

    /**
     * Shuts the graph down: cancels its background work, persists pending device-local settings,
     * and closes the database and the HTTP client. The instance is unusable afterwards. The app normally never calls this (the graph lives as long as the
     * process); tests and previews do.
     */
    @Throws(CancellationException::class)
    suspend fun close() {
        // Every coroutine that can still be reading the database is stopped *and finished* before
        // the driver closes — closing it under a running query corrupts the driver's own pool.
        // The app scope also runs prepareSearchIndex*()'s FTS work, so this waits for (or cancels)
        // that too.
        if (homeViewModelCreated) homeViewModel.viewModelScope.coroutineContext.job.cancelAndJoin()
        if (setupControllerCreated) setupController.viewModelScope.coroutineContext.job.cancelAndJoin()
        // HomeViewModel resolves CloudSyncController itself (as its ManualSync), so creating either
        // one creates the controller.
        if (cloudSyncControllerCreated || homeViewModelCreated) {
            cloudSyncController.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
        if (notificationAlertsCreated) notificationAlerts.viewModelScope.coroutineContext.job.cancelAndJoin()
        closeGraph(koin, saveSettings = true)
        koin.close()
        AppDirs.rootOverride = null
    }

    /**
     * Backfills every row missing from the full-text search index — an `O(articles)` scan — creating
     * the table first if [start] could not. Call once per foreground app launch. Runs on the app's
     * background scope, so a main-actor caller only awaits it.
     *
     * Best effort: a failure is logged, not thrown, because it only leaves search without the rows
     * that are missing — the next refresh or launch indexes them again.
     */
    @Throws(Exception::class, CancellationException::class)
    suspend fun prepareSearchIndex() {
        koin.get<CoroutineScope>().async {
            runCatchingUnlessCancelled { koin.get<FtsManager>().ensureIndexed() }
                .onFailure { Log.warn(TAG, "Preparing the search index failed", it) }
        }.await()
    }

    /**
     * Cheap counterpart to [prepareSearchIndex] for a call repeated on every process start (e.g. a
     * background wake): it only creates and backfills the index when the table does not exist yet,
     * and is a single lookup otherwise. Runs on the app's background scope, like [prepareSearchIndex].
     */
    @Throws(Exception::class, CancellationException::class)
    suspend fun prepareSearchIndexIfAbsent() {
        koin.get<CoroutineScope>().async { koin.get<FtsManager>().ensureIndexedIfTableAbsent() }.await()
    }

    companion object {
        /**
         * Why the start that threw [error] failed, reduced to what the user can do about it. A failure
         * that did not come from Kotlin is [StartupFailureKind.OTHER].
         */
        fun startupFailureKind(error: NSError): StartupFailureKind =
            (error.userInfo["KotlinException"] as? Throwable)?.let(::startupFailureKind) ?: StartupFailureKind.OTHER

        /**
         * The device-local settings as last saved, read from their file alone — for what has to be right
         * before [start] has finished (the theme, "start minimized"). Once it has, read
         * [settingsRepository] or [preferences] instead: this does not see their changes.
         *
         * Best effort: a file that cannot be read (an I/O error, a directory at its path) is logged and the
         * defaults are returned, for this launch's theme and "start minimized" only. It runs before
         * [start], outside its error handling, so thrown it would end the app before the startup-failure
         * screen could appear; [start] then reads the same file and reports the failure there, after a
         * too-new database, which it checks first. Only reads: a failure writes nothing.
         *
         * @param dataDirectory As for [start].
         */
        fun savedLocalSettings(dataDirectory: String?): LocalSettings =
            runCatchingUnlessCancelled { LocalSettingsStore(dataDirectory).load() }
                .onFailure { Log.warn(TAG, "Reading the saved device-local settings failed; using the defaults", it) }
                .getOrDefault(LocalSettings())

        /**
         * Releases what a failed start had built. Never throws: the start's own failure is the one to report.
         *
         * @param settingsBuilt Whether [SettingsRepository] was built. When its construction failed it is not
         *   resolved again here: that would only run the failing constructor a second time.
         */
        private suspend fun release(koin: Koin, databaseOpen: Boolean, settingsBuilt: Boolean) {
            // Without the database nothing that uses it was built, so there is only the graph to drop.
            runCatching { if (databaseOpen) closeGraph(koin, saveSettings = false, settingsBuilt = settingsBuilt) }
                .onFailure { Log.warn(TAG, "Closing a failed start failed", it) }
            koin.close()
            AppDirs.rootOverride = null
        }

        /**
         * Stops the app scope's work, then closes the settings writer, the database and the HTTP client.
         * Each step runs whether or not an earlier one failed, so the database is closed even when the
         * settings writer could not be; the first failure is thrown once all have run, with the others
         * suppressed into it. Cancellation is not a failure and propagates at once.
         *
         * @param saveSettings Whether to persist the device-local settings. Never for a failed start: see
         *   [SettingsRepository.close].
         * @param settingsBuilt Whether [SettingsRepository] exists. Without it there is no writer to close.
         */
        private suspend fun closeGraph(koin: Koin, saveSettings: Boolean, settingsBuilt: Boolean = true) {
            val failures = mutableListOf<Throwable>()
            suspend fun step(block: suspend () -> Unit) {
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    failures += e
                }
            }
            step { koin.get<CoroutineScope>().coroutineContext.job.cancelAndJoin() }
            // IdRemaps reads the database once in the background, on a scope of its own, from the moment
            // it is created (as SettingsRepository's dependency) — so a close right after the start can find
            // it still reading.
            step { koin.get<IdRemaps>().close() }
            // SettingsRepository keeps its own writer scope; flush it and stop it before the database
            // closes and AppDirs is reset, so no late write lands outside this instance's data directory.
            if (settingsBuilt) step { koin.get<SettingsRepository>().close(save = saveSettings) }
            step { koin.get<SqlDriver>().close() }
            step { koin.get<HttpClient>().close() }
            failures.firstOrNull()?.let { first ->
                failures.drop(1).forEach(first::addSuppressed)
                throw first
            }
        }

        /**
         * Builds the shared object graph and opens (creating or migrating) the database; what Home restores
         * is read afterwards, by [prepareHome]. All database work runs in the background, so the main thread
         * may call this: it is suspended, not blocked, however long a migration or another writer takes.
         *
         * A start that fails or is cancelled releases everything it had built, so the next one begins
         * clean. Never run two at once: they would share the data directory override.
         *
         * @param newArticlesText Localized text of the new-articles OS notification for `count`.
         * @param postOsNotification Posts that notification (message, count); may do nothing.
         * @param dataDirectory Where to keep all app data instead of Application Support — for
         *   previews and tests; `null` in the shipping app.
         * @param openAuthorization Opens a cloud provider's OAuth authorize URL for the user —
         *   the shipping app hands both arguments to an `ASWebAuthenticationSession`
         *   (`callbackScheme` is that session's `callbackURLScheme`, derived from the connect
         *   flow's own redirect URI, e.g. `keryx` or a Google reversed-client-id scheme). `null`
         *   (the default) falls back to opening the system browser, which previews and tests that
         *   never actually connect a provider can safely ignore.
         * @param openLoginPage Opens a sign-in page that sends nothing back to the app — Nextcloud's
         *   Login Flow v2, which learns of the sign-in by polling its server. The shipping app shows
         *   it in an `ASWebAuthenticationSession` with no callback scheme. `null` (with
         *   [closeLoginPage]) falls back to the system browser, as for [openAuthorization].
         * @param closeLoginPage Dismisses what [openLoginPage] opened; called once the sign-in ends,
         *   however it ends. `null` does nothing.
         * @param useDataProtectionKeychain Whether cloud tokens go in the Data Protection Keychain
         *   rather than the ordinary login Keychain — see `data/cloud/KeychainTokenStorage.kt`'s own
         *   doc for why. The shipping app passes `true`; it needs the `keychain-access-groups`
         *   entitlement and a real code signature, so this defaults to `false` for tests/previews
         *   that build with an ad-hoc or no signature at all. Never leave it `false` in a shipping
         *   build: the service and account match the Compose desktop build's, so the Data Protection
         *   Keychain is the only thing keeping the two apps off each other's items (one's
         *   disconnect would revoke the other's refresh token).
         * @throws works.merc.keryx.app.data.local.DatabaseTooNewException if a newer build migrated
         *   the database. [startupFailureKind] tells what to show for this or any other failure.
         */
        @Throws(Exception::class, CancellationException::class)
        suspend fun start(
            newArticlesText: (count: Int) -> String,
            postOsNotification: (message: String, count: Int) -> Unit,
            dataDirectory: String?,
            openAuthorization: ((url: String, callbackScheme: String) -> Unit)? = null,
            openLoginPage: ((url: String) -> Unit)? = null,
            closeLoginPage: (() -> Unit)? = null,
            useDataProtectionKeychain: Boolean = false,
        ): KeryxSdk = startWithModules(
            newArticlesText, postOsNotification, dataDirectory, openAuthorization, openLoginPage, closeLoginPage,
            useDataProtectionKeychain,
            extraModules = emptyList(),
        )

        /**
         * The [LoginPageLauncher] [start]'s [openLoginPage] / [closeLoginPage] closures describe: the
         * Swift app's own when [openLoginPage] is given, else the system browser (with nothing to
         * close, since a browser tab cannot be closed from here).
         */
        internal fun loginPageLauncherOf(
            openLoginPage: ((url: String) -> Unit)?,
            closeLoginPage: (() -> Unit)?,
        ): LoginPageLauncher = if (openLoginPage == null) {
            BrowserLoginPageLauncher(returnToApp = { closeLoginPage?.invoke() })
        } else {
            object : LoginPageLauncher {
                override fun open(url: String) = openLoginPage(url)
                override fun close() {
                    closeLoginPage?.invoke()
                }
            }
        }

        /**
         * [start] with [extraModules] registered after the production modules, so they override its
         * bindings — a test seam (e.g. a `MockEngine` `HttpClient`). `internal`, so Swift never sees it.
         */
        internal suspend fun startWithModules(
            newArticlesText: (count: Int) -> String,
            postOsNotification: (message: String, count: Int) -> Unit,
            dataDirectory: String?,
            openAuthorization: ((url: String, callbackScheme: String) -> Unit)? = null,
            openLoginPage: ((url: String) -> Unit)? = null,
            closeLoginPage: (() -> Unit)? = null,
            useDataProtectionKeychain: Boolean = false,
            extraModules: List<Module>,
        ): KeryxSdk {
            AppDirs.rootOverride = dataDirectory
            val messages = object : NotificationMessages {
                override suspend fun newArticles(count: Int): String = newArticlesText(count)
            }
            val sink = OsNotificationSink { message, count -> postOsNotification(message, count) }
            val authorizationLauncher = openAuthorization?.let { open ->
                AuthorizationLauncher { authorizeUrl, redirectUri ->
                    open(authorizeUrl, schemeOf(redirectUri).orEmpty())
                }
            } ?: DefaultAuthorizationLauncher
            val loginPageLauncher = loginPageLauncherOf(openLoginPage, closeLoginPage)
            val koin = koinApplication {
                modules(
                    sharedModule(),
                    presentationModule(),
                    applePlatformModule(messages, sink, authorizationLauncher, loginPageLauncher, useDataProtectionKeychain),
                )
                // Last, so a test's module overrides the production binding of the same type.
                modules(extraModules)
            }.koin
            var databaseOpen = false
            var settingsBuilt = false
            try {
                withContext(Dispatchers.Default) {
                    // Open the database now, so a too-new file is reported here, as a Swift error.
                    koin.get<SqlDriver>()
                    databaseOpen = true
                    // The search index's table is created here, with the database, rather than by the UI's
                    // prepareSearchIndex(): that waits for the scene to become active, and a launch that
                    // never gets there (a permission alert in front, say) would leave a feed subscription
                    // indexing into a table that does not exist. Best effort — search is not worth failing
                    // the start over; prepareSearchIndex() and the background refresh create the table again.
                    runCatchingUnlessCancelled { koin.get<FtsManager>().createTable() }
                        .onFailure { Log.warn(TAG, "Creating the search index failed", it) }
                    // Built on its own first, so a failed start knows whether there is a settings writer to close:
                    // its constructor reads local_settings.json and can fail.
                    koin.get<SettingsRepository>()
                    settingsBuilt = true
                    // Reads the global settings as it is built, so it is built here rather than by the UI.
                    koin.get<PreferencesController>()
                }
                return KeryxSdk(koin)
            } catch (e: Exception) {
                withContext(NonCancellable) { release(koin, databaseOpen, settingsBuilt) }
                // Unwrapped from Koin's own instance-creation wrapper, so the app can recognise it.
                throw findDatabaseTooNew(e) ?: e
            }
        }
    }
}
