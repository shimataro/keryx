import Foundation
import KeryxShared
import Observation
#if os(iOS)
import UIKit
#endif

/// Builds and holds the shared `KeryxSdk` graph for the lifetime of the app, and the
/// `@Observable` adapters SwiftUI views read from. One instance per process — see
/// `docs/app-architecture.md`'s "Apple Native Apps (SwiftUI)".
@MainActor
@Observable
final class AppModel {
    /// `nil` until the shared code has started (`startup`), which opens the database and so can take a
    /// while: the app shows `StartupWaitingView` meanwhile, or `StartupErrorView` when it failed.
    private(set) var sdk: KeryxSdk?
    private(set) var home: HomeObservable?
    private(set) var preferences: PreferencesObservable?
    private(set) var cloudSync: CloudSyncObservable?
    private(set) var opmlTransfer: OpmlTransferObservable?
    private(set) var notifications: NotificationCenterObservable?
    /// Why the last start failed; `nil` while one is running or has succeeded.
    private(set) var startupFailure: StartupFailureKind?
    /// Who waits for the start, Home included — see `StartupGate`.
    private let startup = StartupGate<KeryxSdk, StartupFailureKind>()
    /// Who waits for the SDK alone, without Home (`KeryxSdk.prepareHome`): a background refresh, which
    /// shows no Home and so must not spend its slot on reading what Home restores.
    private let sdkStartup = StartupGate<KeryxSdk, StartupFailureKind>()
    /// The SDK once `KeryxSdk.start` has returned, before Home is prepared: a retry after Home's
    /// preparation failed prepares it again on the same SDK rather than starting another.
    private var startedSdk: KeryxSdk?
    /// The device-local settings as saved by the previous run, read from their file alone: what has to
    /// be right before the database is open (the theme, "start minimized").
    private let savedSettings = KeryxSdk.companion.savedLocalSettings(dataDirectory: AppModel.dataDirectory)
    /// The id of the link waiting for Home's Add feed sheet — `KeryxSdk.addFeedRequests.pending`,
    /// mirrored for `AddFeedRequestPresenter`. New for every request (`AddFeedRequest.id`).
    private(set) var pendingAddFeedRequestId: Int64?
    /// Whether the first-launch Setup screen should show instead of Home — read once at startup;
    /// `SetupView`'s `onDone` flips this directly rather than this property re-polling
    /// `isSetupComplete()` reactively (there is nothing else that would change it mid-session).
    private(set) var needsSetup = false

    /// Sidebar dialog state (add feed / create-rename-delete folder-tag / unsubscribe confirm) —
    /// owned here rather than by `HomeView` so both `FeedListView`'s own context menus and the
    /// app-level `Commands`/keyboard handling can trigger the same dialogs.
    let sidebarDialogs = SidebarDialogState()
    let oauthCoordinator = OAuthSessionCoordinator()
    /// The Settings window's selected tab — see `SettingsNavigation`'s own doc for why it lives here.
    let settingsNavigation = SettingsNavigation()
    #if os(macOS) && !MAC_APP_STORE
    /// Not behind `sdk`: it must work on the startup-failure screen too (a newer build having
    /// migrated the database is fixed by updating).
    let updater = AppUpdater()
    #endif

    init() {
        start()
        if sharedLinkInbox != nil {
            sharedLinkObserver = SharedLinkInboxObserver { [weak self] in
                Task { @MainActor in
                    guard let self else { return }
                    #if os(iOS)
                    // A notification heard during a background refresh leaves a failure for a later run,
                    // as the refresh's own run does, rather than turning it into a link.
                    let fallbackOnFailure = self.isInForeground
                    #else
                    let fallbackOnFailure = true
                    #endif
                    await self.applySharedSubscriptions(fallbackOnFailure: fallbackOnFailure)
                }
            }
        }
    }

    /// The theme to show: the saved one until the preferences exist.
    var themeMode: String { preferences?.themeMode ?? savedSettings.themeMode }

    /// Whether the app was set to start hidden in the menu bar, as of this launch.
    var startsMinimized: Bool { savedSettings.startMinimized }

    /// Starts the shared code in the background, then prepares Home. The app's lifetime bounds it, not a
    /// view's.
    private func start() {
        Task {
            do {
                let sdk: KeryxSdk
                if let started = startedSdk {
                    sdk = started
                } else {
                    sdk = try await Self.startSdk(oauthCoordinator: oauthCoordinator)
                    startedSdk = sdk
                    sdkStartup.started(sdk)
                }
                try await sdk.prepareHome()
                // Nothing suspends from here on, so no view ever sees a half-built model, and Home is
                // built right after its saved state was read.
                adopt(sdk)
                startup.started(sdk)
            } catch {
                let failure = KeryxSdk.companion.startupFailureKind(error: error as NSError)
                startupFailure = failure
                startup.failed(failure)
                if startedSdk == nil { sdkStartup.failed(failure) }
            }
        }
    }

    /// Tries a failed start again — only Home's preparation, if the SDK itself had started. Does nothing
    /// while one is running, however often it is asked. When the SDK itself is started again, what was
    /// confirmed in the share extension meanwhile is applied once it has started: every chance to apply
    /// it while the start had failed gave up, and the app, in front, may see no other chance for long.
    func retryStart() {
        guard startup.retry() else { return }
        let retriesSdk = sdkStartup.retry()
        startupFailure = nil
        start()
        // Waits for this start (`canApply`), and does nothing should it fail again.
        if retriesSdk { Task { await applySharedSubscriptions(fallbackOnFailure: true) } }
    }

    private func adopt(_ sdk: KeryxSdk) {
        self.sdk = sdk
        oauthCoordinator.sdk = sdk
        self.home = HomeObservable(
            viewModel: sdk.homeViewModel,
            // `newAddFeedController` in Kotlin — Swift sees `doNewAddFeedController()` because
            // ObjC's "new"-prefix method-family convention (implicitly-owned return) requires
            // Kotlin/Native's ObjC export to rename any Kotlin method literally named `newXxx`.
            makeAddFeedController: { sdk.doNewAddFeedController(initialUrl: $0) }
        )
        let preferences = PreferencesObservable(controller: sdk.preferences)
        self.preferences = preferences
        // The one observation of the preferences, for the app's lifetime: the theme and the
        // Settings window both need it with or without the main window open (see
        // `PreferencesObservable.startObserving`).
        Task { await preferences.startObserving() }
        self.cloudSync = CloudSyncObservable(
            controller: sdk.cloudSyncController,
            makeServerController: { sdk.doNewNextcloudServerController(initialUrl: $0) }
        )
        let opmlTransfer = OpmlTransferObservable(controller: sdk.opmlController)
        self.opmlTransfer = opmlTransfer
        // The one observation of the shared OPML state, for the app's lifetime: the File menu,
        // the Settings window and Home's request presenter all read it.
        Task { await opmlTransfer.startObserving(sdk.opmlController) }
        // The one observation of the link waiting for the Add feed sheet, for the app's lifetime.
        Task {
            for await request in sdk.addFeedRequests.pending { pendingAddFeedRequestId = request?.id }
        }
        self.notifications = NotificationCenterObservable(center: sdk.notificationCenter, alerts: sdk.notificationAlerts)
        self.needsSetup = !sdk.settingsRepository.isSetupComplete()
        // Requesting authorization is `KeryxApp`'s job now, gated on `notificationEnabled`
        // (both at startup and whenever the setting is switched on) — see its own
        // `.onChange(of: model.preferences?.notificationEnabled)`, matching
        // desktop's own gate (`App.kt:69-72`).

        // What the scene or the main window reported while there was no SDK to tell.
        sdk.setAppForeground(inForeground: isInForeground)
        #if os(macOS)
        // macOS stays resident, so its maintenance starts with the process. iOS starts it when
        // the scene first becomes active instead (`startForegroundWorkIfNeeded`): the OS also
        // launches the process for a background refresh, which must not run the startup
        // sequence and the refresh loop.
        startForegroundWork(sdk)
        #else
        if wantsForegroundWork { startForegroundWork(sdk) }
        #endif
    }

    private var isInForeground = false
    /// Counts opened `.opml` files, so a read that finishes after a newer file was opened is dropped.
    private var openedDocumentGeneration = 0
    /// The latest opened document's text waiting for the start (`nil`: it could not be read).
    @ObservationIgnored private lazy var openedDocuments = DeliveryAfterStart<String?>(
        started: { [weak self] in await self?.startup.value() != nil },
        deliver: { [weak self] xml in self?.sdk?.importOpenedOpml(xml: xml) }
    )

    /// Where the share extension leaves what was shared to Keryx; `nil` without the App Group.
    private let sharedLinkInbox = SharedLinkInbox.appGroup()
    /// Gets a share or a `feed:` link to Home's Add feed sheet once the SDK has started.
    @ObservationIgnored private lazy var addFeedLinks = AddFeedLinkDelivery(
        started: { [weak self] in await self?.startup.value() != nil },
        hand: { [weak self] link in
            guard let sdk = self?.sdk else { return }
            switch link {
            case .share(let claim): sdk.requestAddFeedFromSharedText(text: claim.text)
            case .feedLink(let url): sdk.requestAddFeedFromFeedUrl(url: url)
            }
        },
        markDelivered: { [weak self] claim in self?.sharedLinkInbox?.markDelivered(claim) },
        holdsFeedLink: { SharedFeedUrlKt.feedSchemeUrl(uri: $0) != nil }
    )

    /// Applies the subscriptions confirmed in the share extension (`SharedSubscriptionApplier`), once the
    /// SDK has started and Setup is done; `nil` without the App Group. Built on first use, so an app that
    /// never has one waiting starts no observer.
    @ObservationIgnored private lazy var sharedSubscriptions: SharedSubscriptionApplier? = sharedLinkInbox.map { inbox in
        SharedSubscriptionApplier(
            inbox: inbox,
            canApply: { [weak self] in
                guard let sdk = await self?.sdkStartup.valueUnlessFailed() else { return false }
                return sdk.settingsRepository.isSetupComplete()
            },
            linkOnItsWay: { [weak self] in self?.addFeedLinks.holdsUntakenLink ?? false },
            forgetAppliedExcept: { [weak self] entries in
                guard let sdk = await self?.sdkStartup.valueUnlessFailed() else { return }
                try await sdk.forgetSharedSubscriptionsExcept(entries: entries)
            },
            subscribe: { [weak self] claim in
                guard let sdk = await self?.sdkStartup.valueUnlessFailed() else { return false }
                let outcome = try await sdk.subscribeSharedFeeds(entry: claim.fileName, urls: claim.urls)
                return outcome.failCount == 0 && Int(outcome.successCount) == claim.urls.count
            }
        )
    }
    /// Applies what the extension confirms while the app runs (on iOS, only while not suspended).
    @ObservationIgnored private var sharedLinkObserver: SharedLinkInboxObserver?

    /// Subscribes to what was confirmed in the share extension (`SharedSubscriptionApplier.apply`). A
    /// failure written back as a link opens the Add feed sheet at once when the app is in front, or the
    /// next time it comes there.
    func applySharedSubscriptions(fallbackOnFailure: Bool) async {
        guard let applier = sharedSubscriptions else { return }
        guard await applier.apply(fallbackOnFailure: fallbackOnFailure), isInForeground else { return }
        takeSharedLinks()
    }

    /// Takes what was shared to Keryx through the share extension since the last look, and opens the
    /// latest in the Add feed sheet once the SDK has started (see `SharedLinkInbox`). Called whenever
    /// the app comes to the front (launch included), which is when a share made in another app can
    /// have arrived — never from a background launch, which shows no Home to take it. A claim replaces
    /// one still waiting: it stands for the older shares too.
    func takeSharedLinks() {
        guard let claim = sharedLinkInbox?.claimLatest(holdsLink: { SharedFeedUrlKt.extractSharedFeedUrl(text: $0) != nil })
        else { return }
        addFeedLinks.offer(.share(claim))
    }

    /// The app has left the front (`AddFeedLinkDelivery.leftFront`).
    func leftFront() {
        addFeedLinks.leftFront()
    }

    /// Takes the link waiting for Home's Add feed sheet (`AddFeedRequests.release`), and marks the
    /// shares it stands for delivered.
    func releaseAddFeedRequest() -> String? {
        guard let url = sdk?.addFeedRequests.release() else { return nil }
        addFeedLinks.linkTaken()
        return url
    }

    /// Opens a `feed:` / `feeds:` link the app was opened with in the Add feed sheet, once the SDK has
    /// started; only the latest waits.
    func openFeedLink(_ url: URL) {
        addFeedLinks.offer(.feedLink(url.absoluteString))
    }

    /// Reports whether the app is in front (`KeryxSdk.setAppForeground`), now or as soon as there is an
    /// SDK to tell: the latest state counts, not the one the start began with.
    func setAppForeground(_ inForeground: Bool) {
        isInForeground = inForeground
        sdk?.setAppForeground(inForeground: inForeground)
    }

    /// KERYX_DATA_DIR lets a manual verification run point at a scratch directory instead
    /// of the real ~/Library/Application Support/Keryx — unset (nil) in every normal
    /// launch, which keeps production behavior unchanged.
    nonisolated private static var dataDirectory: String? { ProcessInfo.processInfo.environment["KERYX_DATA_DIR"] }

    /// `nonisolated` on purpose: Kotlin invokes these callbacks from its own background dispatchers
    /// (e.g. `NewArticleNotifier` runs on `Dispatchers.Default` when a background/startup refresh
    /// finds new articles). Closures written inside the `@MainActor` `init` would inherit main-actor
    /// isolation, and Swift 6 guards each such closure with a runtime executor check that traps when
    /// Kotlin calls it off the main thread — see `docs/app-architecture.md`'s "`KeryxSdk`: the Swift
    /// entry point" for the calling convention this satisfies. Every callee below is safe on any
    /// thread (see each type's own doc): `L`/`LF`, `OsNotificationPoster.post`, and
    /// `OAuthSessionCoordinator.open` / `openLoginPage` / `closeLoginPage` (each hops to `@MainActor`
    /// internally).
    nonisolated private static func startSdk(oauthCoordinator: OAuthSessionCoordinator) async throws -> KeryxSdk {
        try await KeryxSdk.companion.start(
            newArticlesText: { count in LF("home_new_articles", count.int64Value) },
            postOsNotification: { message, _ in OsNotificationPoster.post(message: message) },
            dataDirectory: dataDirectory,
            openAuthorization: { url, scheme in
                oauthCoordinator.open(url: url, callbackScheme: scheme)
            },
            openLoginPage: { url in oauthCoordinator.openLoginPage(url: url) },
            closeLoginPage: { oauthCoordinator.closeLoginPage() },
            useDataProtectionKeychain: true
        )
    }

    private var searchIndexPrepared = false
    #if os(iOS)
    private var wantsForegroundWork = false
    #endif

    /// Starts the startup maintenance and the refresh loop — and restarts the loop after
    /// `stopForegroundLoop()` (the startup maintenance too, if that interrupted it); both are
    /// idempotent — and prepares the search index, once. Asked for before the SDK has started, it
    /// happens then, unless the scene has left the foreground meanwhile.
    func startForegroundWorkIfNeeded() {
        #if os(iOS)
        wantsForegroundWork = true
        #endif
        guard let sdk else { return }
        startForegroundWork(sdk)
    }

    private func startForegroundWork(_ sdk: KeryxSdk) {
        try? sdk.startMaintenance()
        guard !searchIndexPrepared else { return }
        searchIndexPrepared = true
        Task { try? await sdk.prepareSearchIndex() }
    }

    #if os(iOS)
    /// Stops the periodic refresh loop and any unfinished startup maintenance when the scene leaves the
    /// foreground: the OS may wake the suspended process for a background refresh, and neither must run then
    /// (`runBackgroundRefresh` is the only work wanted in that slot).
    func stopForegroundLoop() {
        wantsForegroundWork = false
        sdk?.stopRefreshLoop()
    }
    #endif

    /// Sends local changes still waiting for their sync debounce window (marked read / starred) as the
    /// app leaves the foreground (iOS) or its window hides to the menu bar (macOS), so they reach other
    /// devices without waiting for the next refresh. Never called on quit: that must not wait on the
    /// network, and the next launch's startup sync sends what is pending.
    ///
    /// On iOS it runs inside a background task so suspension doesn't cut the upload short, and skips
    /// the exit the app caused itself by opening a link (`flushOnLeavingForeground`); if the OS ends
    /// that grace period first, nothing is lost — the next sync uploads the same changes.
    func flushPendingSync() {
        guard let sdk else { return }
        #if os(iOS)
        var taskId = UIBackgroundTaskIdentifier.invalid
        let endTask = {
            guard taskId != .invalid else { return }
            UIApplication.shared.endBackgroundTask(taskId)
            taskId = .invalid
        }
        taskId = UIApplication.shared.beginBackgroundTask(withName: "FlushPendingSync") { endTask() }
        let flush = Task.detached(priority: .utility) {
            try? await sdk.syncRepository.flushOnLeavingForeground()
        }
        Task {
            _ = await flush.value
            endTask()
        }
        #else
        Task.detached(priority: .utility) { try? await sdk.syncRepository.flushPendingSync() }
        #endif
    }

    #if os(iOS)
    /// The iOS background refresh: schedules the next run (a request is one-shot), runs one
    /// refresh cycle, then shows the unread count on the app icon. The OS may have launched the app for
    /// this alone, so it waits for the SDK's start, but not for Home's preparation, which it does not
    /// use — the next run is scheduled first, since the slot can expire (which cancels the wait, not the
    /// start) during a long migration.
    func runBackgroundRefresh() async {
        BackgroundRefresh.schedule(
            refreshIntervalMinutes: preferences?.refreshIntervalMinutes ?? savedSettings.refreshIntervalMinutes
        )
        guard let sdk = await sdkStartup.valueUnlessFailed() else { return }
        // Before the refresh, so the feeds are refreshed with the rest. A failure (offline, say) stays
        // for the next time the app comes to the front, rather than opening the Add feed sheet then.
        await applySharedSubscriptions(fallbackOnFailure: false)
        guard let unread = try? await sdk.runBackgroundRefresh() else { return }
        updateAppIconBadge(unreadCount: unread.int64Value)
    }
    #endif

    func completeSetup() {
        needsSetup = false
        // What was confirmed during Setup waited for it; the app is in front, so apply it now.
        Task { await applySharedSubscriptions(fallbackOnFailure: true) }
    }

    /// Asks Settings ▸ Data to import an `.opml` document the app was opened with (`onOpenURL`) —
    /// see `KeryxSdk.importOpenedOpml`'s own doc. A file that can't be read is still requested (as
    /// `nil`), so the failure is shown on the Data tab rather than silently dropped. Home's
    /// `OpmlRequestPresenter` then shows Settings, so a file opened during Setup waits until Setup is
    /// done. The file is read off the main actor (`readOpenedDocument`) — waiting for a download must
    /// not freeze the UI — and its text (or `nil`) is handed to the SDK back on the main actor, once
    /// there is one: opening the file may be what launched the app. It is read before that wait, while
    /// the access granted with the URL is certainly still valid.
    ///
    /// Only the latest document waits for the start, in one slot, as the controller keeps only the
    /// latest request: an earlier one is dropped as soon as a newer file is opened — here, and in the
    /// controller if it was already handed over (`withdrawOpenedOpml`) — so a slow or failed start never
    /// holds the contents of every file opened meanwhile, and an older file is never imported once a
    /// newer one has been opened, even if Setup finishes while the newer one is still being read.
    func importOpenedOpml(url: URL) {
        openedDocumentGeneration += 1
        let generation = openedDocumentGeneration
        // An earlier document already read and waiting is superseded now, not once this one is read:
        // a start in between must not deliver it, nor Settings take one already handed to the SDK
        // (Setup holds it back until it is done).
        openedDocuments.waiting = nil
        sdk?.withdrawOpenedOpml()
        Task {
            let xml = await Self.readOpenedDocument(url)
            // A newer file was opened while this one was read: that one replaces it.
            guard generation == openedDocumentGeneration else { return }
            openedDocuments.offer(xml)
        }
    }

    /// Reads an opened document off the main actor, keeping its security-scoped access active until
    /// the read has finished.
    @concurrent
    private nonisolated static func readOpenedDocument(_ url: URL) async -> String? {
        // Ignores the boolean result: LaunchServices delivering a document this way already grants
        // the access `.fileImporter`'s own security-scoped URLs need `startAccessing…` to unlock, so
        // requiring it to return `true` here silently dropped every normal file-association open.
        let didStartAccessing = url.startAccessingSecurityScopedResource()
        defer { if didStartAccessing { url.stopAccessingSecurityScopedResource() } }
        return readCoordinated(url)
    }

    /// Reads a document opened in place (`LSSupportsOpeningDocumentsInPlace`): iOS hands over the
    /// original file — possibly in iCloud Drive or another file provider, possibly not downloaded
    /// yet — so the read goes through file coordination, which waits for the provider to make the
    /// file available, as Apple requires for in-place documents. `nil` when it can't be read.
    /// That wait blocks the calling thread, so this is only ever called off the main actor
    /// (`readOpenedDocument`).
    private nonisolated static func readCoordinated(_ url: URL) -> String? {
        var coordinationError: NSError?
        var text: String?
        NSFileCoordinator().coordinate(readingItemAt: url, options: [], error: &coordinationError) { readURL in
            text = try? String(contentsOf: readURL, encoding: .utf8)
        }
        return text
    }
}
