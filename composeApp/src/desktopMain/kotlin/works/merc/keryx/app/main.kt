package works.merc.keryx.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.window.LocalWindowExceptionHandlerFactory
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.application
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.painterResource
import org.koin.core.context.startKoin
import org.koin.mp.KoinPlatform
import works.merc.keryx.app.appmenu.AppMenuBarHost
import works.merc.keryx.app.core.APP_NAME
import works.merc.keryx.app.core.SystemClock
import works.merc.keryx.app.data.local.FtsManager
import works.merc.keryx.app.data.local.LocalSettingsStore
import works.merc.keryx.app.di.appModule
import works.merc.keryx.app.di.configureImageLoader
import works.merc.keryx.app.di.platformModule
import works.merc.keryx.app.domain.AppForeground
import works.merc.keryx.app.domain.ArticleRepository
import works.merc.keryx.app.domain.NewArticleNotifier
import works.merc.keryx.app.domain.SettingsRepository
import works.merc.keryx.app.domain.SyncRepository
import works.merc.keryx.app.domain.UpdateRepository
import works.merc.keryx.app.domain.backgroundUpdateLoop
import works.merc.keryx.app.platform.AppDirs
import works.merc.keryx.app.platform.LocalNativeWindow
import works.merc.keryx.app.platform.LocalWindowDragArea
import works.merc.keryx.app.platform.isMacOs
import works.merc.keryx.app.presentation.startup.AppStartup
import works.merc.keryx.app.resources.Res
import works.merc.keryx.app.resources.app_icon
import works.merc.keryx.app.resources.tray_icon
import works.merc.keryx.app.tray.KeryxTray
import works.merc.keryx.app.tray.NO_NOTIFICATION_MILLIS
import works.merc.keryx.app.tray.TrayWindowAction
import works.merc.keryx.app.tray.trayIconAction
import works.merc.keryx.app.tray.trayMenuToggleAction
import works.merc.keryx.app.tray.trayWindowShown
import works.merc.keryx.app.ui.menu.MenuCommand
import works.merc.keryx.app.ui.menu.MenuController
import works.merc.keryx.app.ui.navigation.Screen
import works.merc.keryx.app.ui.navigation.SettingsOpenRequests
import works.merc.keryx.app.ui.settings.SettingsViewModel
import works.merc.keryx.app.ui.theme.installLookAndFeel
import works.merc.keryx.app.ui.theme.keryxSurfaceColor
import works.merc.keryx.app.ui.theme.resolveDarkTheme
import works.merc.keryx.app.ui.theme.updateLookAndFeel
import java.awt.Taskbar
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities

/**
 * Starts the Keryx desktop application and coordinates its initialization, single-instance behavior,
 * native integrations, background tasks, and main window.
 *
 * @param args Command-line arguments, including an optional `keryx://` callback URI or an `.opml`
 * file path.
 */
@OptIn(ExperimentalComposeUiApi::class)
fun main(args: Array<String>) {
    // If the OS launched us with a custom-scheme redirect URI or an .opml file path
    // (Windows/Linux), capture it before single-instance coordination.
    val normalizedArgs = args.map(::normalizeFileUriArg)
    val incomingArg = normalizedArgs.firstOrNull { classifyLaunchArg(it) != null }
    // Must be set before any AWT/Compose initialization, otherwise macOS falls back to the main class name.
    System.setProperty("apple.awt.application.name", APP_NAME)
    // Render the application menu bar (AppMenuBar) in the macOS system menu bar rather than inside the
    // window — the window uses a merged/transparent title bar (apple.awt.fullWindowContent), so an
    // in-window menu bar would be out of place. Must also be set before AWT initializes.
    if (isMacOs) {
        System.setProperty("apple.laf.useScreenMenuBar", "true")
    }

    val singleInstanceCoordinator = acquirePrimaryInstanceOrForward(incomingArg) ?: return
    // startActivationListener is registered after Koin initialization (see below)
    // so we can inject the URI callback flow.

    startKoin { modules(appModule, platformModule) }
    val koin = KoinPlatform.getKoin()

    // Install the Swing Look & Feel (and, on macOS, the appearance property) before the database is
    // opened below, so the "database too new" message box — the first Swing surface this process can
    // show — already renders in the app's own FlatLaf/system L&F rather than the default Metal one.
    // The theme is read straight from LocalSettingsStore (local_settings.json only), not through
    // SettingsRepository: that depends on KeryxDatabase, so resolving it here would open keryx.db
    // before the too-new check below gets a chance to report it.
    //
    // Both still before any AWT/Compose initialization (SingleInstanceCoordinator/Koin/settings
    // loading above don't touch AWT) — kept together since it's unconfirmed whether
    // installLookAndFeel itself begins toolkit init, which would make setting the appearance
    // property afterwards too late.
    //
    // "system" can't be resolved to dark/light here — isSystemInDarkTheme() is a Compose API and
    // Compose hasn't started yet — so assume light and let the effect inside the window (which
    // does have it) correct the choice. The only Swing surface that can exist before Compose's first
    // composition is the "database too new" message box below; the menu bar is created inside the
    // composition, and menus/dialog buttons are on demand.
    val startupThemeMode = koin.get<LocalSettingsStore>().load().themeMode
    installLookAndFeel(resolveDarkTheme(startupThemeMode, systemDark = false))
    // Without this, Aqua's Swing L&F always paints light-mode colors regardless of the OS's
    // actual Dark Mode setting (JDK-8235363), which looks mismatched against this app's own dark
    // theme. Follow the app's own theme choice rather than a static "system" value so Swing's
    // native buttons match the rest of the (Compose-themed) dialog card even when the user has
    // overridden the app's theme independently of the OS. Note: changing the in-app theme without
    // restarting won't update this — it's read once at startup.
    if (isMacOs) {
        System.setProperty("apple.awt.application.appearance", macAppearanceFor(startupThemeMode))
    }

    // Open the database before anything can reach it from a background coroutine (an .opml
    // dispatched just below), so a keryx.db migrated by a newer build is reported here, once, rather
    // than failing inside whichever caller happened to touch it first.
    openDatabaseOrExit(koin)

    // Register activation listener now that Koin is ready so we can emit incoming URIs into the
    // shared callback flow (LaunchArgDispatcher resolves it, and its own .opml-import dependencies,
    // from Koin — appScope is declared further down and would not be in scope here).
    val launchArgDispatcher = LaunchArgDispatcher(koin)
    singleInstanceCoordinator.startActivationListener { uri ->
        if (!uri.isNullOrBlank()) launchArgDispatcher.dispatchLaunchArg(uri)
        activationRequests.tryEmit(Unit)
    }
    // startActivationListener only fires for a *second* launch forwarding to this one — the
    // primary instance's own launch args need dispatching separately. This matters mainly for an
    // .opml file-association cold start on Windows/Linux: unlike the OAuth callback (which only
    // ever arrives while Keryx is already running), double-clicking a file when Keryx isn't running
    // yet is the primary way this feature gets used.
    incomingArg?.let { launchArgDispatcher.dispatchLaunchArg(it) }

    configureImageLoader(koin.get<HttpClient>(), AppDirs.cacheDir())

    // Startup recovery: recreate articles_fts if a previous sync dropped it, and backfill any
    // articles missing from the index (e.g. fetched before the FTS index existed). Blocking here is
    // deliberate: the window must not open on an absent index. The index-writer mutex it takes is
    // effectively free — only an .opml import dispatched just above could hold it, for one INSERT —
    // and it is coroutine-based on the app scope's Dispatchers.Default, so waiting on the main
    // thread cannot deadlock it.
    runBlocking { koin.get<FtsManager>().ensureIndexed() }

    val settingsRepository = koin.get<SettingsRepository>()
    // Holds the most recently observed window placement/size/position, updated from inside the
    // Compose window content below (see the LaunchedEffect collecting observedWindowState) and read
    // here by the shutdown hook, which runs on its own JVM thread with no access to Compose state.
    // This matters because macOS's own Quit menu item (Cmd+Q) — unlike the tray's own Quit, which
    // goes through exitApp/persistWindowStateImmediately — terminates the JVM directly without ever
    // calling back into application code, so the shutdown hook is the only chance to persist a
    // resize/move/maximize that happened just before quitting that way.
    val latestWindowState = AtomicReference<ObservedWindowState?>(null)
    // Writes an observed window placement into local settings (persisted off-thread, coalesced).
    fun persistWindowState(observed: ObservedWindowState) {
        settingsRepository.mutateLocalSettings { persistedWindowState(it, observed) }
    }
    // Local settings are persisted off-thread and coalesced (see SettingsRepository), so a change
    // made shortly before quitting may not have hit disk yet. Flush on JVM shutdown so the latest
    // value (theme, pane widths, last-selected article, setup completion, …) is never lost on exit.
    addShutdownHook {
        latestWindowState.get()?.let { observed -> persistWindowState(observed) }
        runBlocking { settingsRepository.flush() }
    }
    val saved = settingsRepository.getLocalSettings()

    val appScope = koin.get<CoroutineScope>()

    // Pre-warm HomeViewModel (and its eagerly-shared query flows, see HomeViewModel.started)
    // before the window is shown, so feeds/articles are already populated by the time Home
    // is first composed instead of flashing empty lists. Done before setup is complete too: the menu
    // bar (AppMenuBar) resolves the ViewModel with its first composition, whichever screen shows.
    // AppStartup builds it on the EDT, where the coroutines it starts run, so none of them can see it
    // half-built. A failure ends the launch, like one of openDatabaseOrExit's.
    runBlocking { koin.get<AppStartup>().prepareHomeAndAwait() }

    appScope.launch { runStartupTasks(koin) }

    // Bridges background "new articles" counts to the OS (KeryxTray picks the per-platform
    // sink: TrayIcon.displayMessage, org.freedesktop.Notifications, or TrayState, which only
    // exists inside the application {} scope) and to the in-app UI (HomeViewModel).
    val newArticleNotifier = koin.get<NewArticleNotifier>()
    val appForeground = koin.get<AppForeground>()
    val newArticleNotifications = newArticleNotifier.trayEvents
    appScope.launch { backgroundUpdateLoop(koin) }

    val updateRepository = koin.get<UpdateRepository>()
    val settingsOpenRequests = koin.get<SettingsOpenRequests>()
    // Resolved on first use (the tray update entry's click), not at startup: before this, nothing
    // built the settings ViewModel until the settings dialog first opened.
    val settingsVm by lazy { koin.get<SettingsViewModel>() }

    val menuController = koin.get<MenuController>()

    // macOS application-level handlers (About, Settings…, keryx:// URIs, opened .opml files,
    // reopen). Registered after the apple.awt.* properties above, since touching Desktop
    // initializes AWT.
    installAppEventHandlers(
        menuController = menuController,
        onOAuthCallback = launchArgDispatcher::dispatchOAuthCallback,
        onOpmlFile = launchArgDispatcher::dispatchOpmlFile,
        onReopen = { activationRequests.tryEmit(Unit) },
    )

    // Tell the OS how to handle keryx:// URIs and .opml files (Windows registry / Linux .desktop +
    // mimeapps.list). macOS declares both in Info.plist at packaging time, so it needs nothing here.
    registerFileAssociations()

    // Linux StatusNotifierItem tray and KDE Global Menu (see openLinuxDBusIntegrations); both
    // resolved here, before the window exists, so the tray is up even with startMinimized.
    val linuxDBus = openLinuxDBusIntegrations()
    val sniConnection = linuxDBus.sniConnection
    val appMenuConnection = linuxDBus.appMenuConnection
    val resolvedAppMenuXid = linuxDBus.resolvedAppMenuXid

    application {
        var windowVisible by remember { mutableStateOf(!saved.startMinimized) }
        // Mirrors windowVisible's role: mutated inside Window{}'s content (the only place
        // LocalWindowInfo.current is resolvable, see the LaunchedEffect further down) and read
        // here, before Window{} is even composed, by the tray's onIconClick/onTrayAction below -
        // they need to know whether a click should hide the window (shown and focused - a
        // deliberate icon click) or bring it to front (everything else, which also covers a
        // minimized window and a notification click landing while it is merely backgrounded).
        var windowFocused by remember { mutableStateOf(false) }
        // Read by onTrayAction below (see trayIconAction) so a notification-balloon click
        // landing while the window happens to already be visible and focused still activates
        // instead of hiding it, on the Windows/Linux fallback where the two clicks share one hook.
        var lastNotificationSentAtMillis by remember { mutableStateOf(NO_NOTIFICATION_MILLIS) }
        val windowState = remember {
            val restored = restoredWindowState(saved, screenBounds())
            WindowState(
                placement = restored.placement,
                position = restored.position,
                size = restored.size,
            )
        }

        val persistWindowStateImmediately = {
            val observed = observedWindowState(windowState)
            latestWindowState.set(observed)
            persistWindowState(observed)
        }

        val persistAndFlushSettings = {
            persistWindowStateImmediately()
            runBlocking { settingsRepository.flush() }
        }
        val exitApp = {
            persistAndFlushSettings()
            exitApplication()
        }
        // Closing the window hides it to the tray (the window close button and the menu's Close
        // Window alike), saving its state first as exitApp does.
        val hideToTray = {
            persistAndFlushSettings()
            windowVisible = false
        }

        // Tracks the window's placement/size/position and persists it (debounced, so a transient
        // mid-transition value while animating into/out of fullscreen isn't the one saved) — see
        // WindowStatePersistence.kt. Also updates latestWindowState on every change (not debounced)
        // so the shutdown hook always has an up-to-date snapshot even if the debounce window hasn't
        // elapsed yet when the JVM exits.
        PersistWindowStateEffect(windowState, latestWindowState, ::persistWindowState)

        // Tracks when a new-article notification was last sent, for onTrayAction's recency bias
        // below (trayIconAction). A plain additional collector of the same SharedFlow
        // KeryxTray itself collects - safe and already the established pattern for this flow.
        LaunchedEffect(Unit) {
            newArticleNotifications.collect { lastNotificationSentAtMillis = SystemClock.nowMillis() }
        }

        // Stabilized with remember: without it, koin.get<ArticleRepository>().watchUnreadCount()
        // built a brand-new Flow instance on every recomposition of this application {} scope
        // (including one triggered by every download-progress tick below), and collectAsState's own
        // key1 is the flow instance itself — so an unstable Flow kept cancelling and restarting its
        // underlying SQLDelight query collection instead of ever settling.
        val unreadCountFlow = remember { koin.get<ArticleRepository>().watchUnreadCount() }
        val unreadCount by unreadCountFlow.collectAsState(0L)

        // Exit only once the OS installer / self-replace script has actually been launched — that
        // process is already waiting for this one to exit (see UpdateInstaller's own KDoc on
        // desktop), and nothing else in this state needs the app still running.
        //
        // Deliberately NOT keyed on `updateState is UpdateState.Installing`: that state is set the
        // moment an install starts, while the installer is still extracting and staging, so exiting
        // on it killed this process (and the extraction coroutine with it) before the script had
        // even been written. See UpdateRepository.installLaunched.
        LaunchedEffect(Unit) {
            updateRepository.installLaunched.collect { exitApplication() }
        }

        // Dock/taskbar icon override (used below) needs the full branded icon, not the
        // small transparent tray glyph windowBaseImage uses for the window's own
        // title-bar/taskbar icon. Declared here (before the Dock activation-policy effect)
        // so that effect can re-apply the icon after a visibility toggle.
        val badgeRoute = remember {
            val taskbarSupported = Taskbar.isTaskbarSupported()
            val taskbar = if (taskbarSupported) Taskbar.getTaskbar() else null
            unreadBadgeRoute(
                taskbarSupported = taskbarSupported,
                windowBadgeSupported = taskbar?.isSupported(Taskbar.Feature.ICON_BADGE_IMAGE_WINDOW) == true,
                iconImageSupported = taskbar?.isSupported(Taskbar.Feature.ICON_IMAGE) == true,
            )
        }
        // Decoded on every platform: besides the badged icon below, it is the Linux notification
        // icon (KeryxTray's notificationIcon). Only the per-unread-count redraw is skipped where
        // the badged icon is never applied.
        val dockBaseImage = rememberDrawableImage(Res.drawable.app_icon)
        val dockBadgedImage = remember(dockBaseImage, unreadCount) {
            if (badgeRoute == UnreadBadgeRoute.AppIcon) dockBaseImage?.let { drawUnreadBadge(it, unreadCount) } else null
        }

        // Hiding the window to the tray (close button, the menu bar's Close, or the tray's Hide —
        // every route ends in windowVisible = false) is when deferred reading-state changes should
        // reach other devices. Quitting deliberately doesn't wait on the network for this: the
        // next launch's startup sync uploads whatever is still pending.
        // The flush runs on appScope, not the effect's own scope: the effect is cancelled when the
        // composition leaves (on exit), and the upload should not be cut off with it. With
        // startMinimized the effect also fires on the first composition; nothing is pending then, so
        // flushPendingSync returns at once.
        LaunchedEffect(windowVisible) {
            if (!windowVisible) appScope.launch { koin.get<SyncRepository>().flushPendingSync() }
        }

        // macOS only: the Dock icon / Cmd+Tab entry doesn't follow window visibility
        // on its own (apple.awt.UIElement is read once at AWT startup), so drive it
        // explicitly via the Cocoa activation policy whenever visibility changes.
        LaunchedEffect(windowVisible) {
            if (isMacOs) {
                SwingUtilities.invokeLater { MacActivationPolicy.setDockIconVisible(windowVisible) }
                if (windowVisible) {
                    // Switching the policy back to Regular recreates the Dock tile from
                    // scratch and discards the runtime taskbar.iconImage override, so
                    // re-apply the branded icon on a *later* EDT turn (guaranteed FIFO,
                    // after the tile is recreated).
                    SwingUtilities.invokeLater { applyBrandedDockIcon(dockBadgedImage) }
                }
            }
        }

        val windowBaseImage = rememberDrawableImage(Res.drawable.tray_icon)
        val windowBadgedImage = remember(windowBaseImage, unreadCount) { windowBaseImage?.let { drawUnreadBadge(it, unreadCount) } }
        val windowBadgedPainter = rememberBitmapPainter(windowBadgedImage)

        // The tray's update entry acts on the settings dialog's Updates tab, so it is disabled while
        // Settings is unreachable (first-run Setup) — the same gate the Help menu's copy follows.
        val currentScreen by menuController.currentScreen.collectAsState()

        // Every tray route ends here: the decision is the route's own pure function in
        // tray/TrayActionPolicy.kt, the effect is applied in this one place.
        fun applyTrayWindowAction(action: TrayWindowAction) {
            when (action) {
                TrayWindowAction.Hide -> windowVisible = false
                TrayWindowAction.Activate -> activationRequests.tryEmit(Unit)
            }
        }

        KeryxTray(
            sniConnection = sniConnection,
            notificationIcon = dockBaseImage,
            unreadCount = unreadCount,
            // trayWindowShown (tray/TrayActionPolicy.kt): a minimized window is not "shown", so
            // every tray offers "Show" for it and showing goes through activationRequests, which
            // un-minimizes, raises and focuses it — the one path every "show" route takes.
            windowShown = trayWindowShown(windowVisible, windowState.isMinimized),
            // Deliberately NOT collected here (`.collectAsState()`) — this application {} scope
            // composes the window, the Dock icon, and single-instance/reopen handling, all of which
            // would otherwise recompose on every download-progress tick. KeryxTray collects the flow
            // itself, confining that recomposition to the tray's own composable.
            updateStateFlow = updateRepository.state,
            settingsReachable = currentScreen == Screen.Home,
            onToggle = { applyTrayWindowAction(trayMenuToggleAction(windowVisible, windowState.isMinimized)) },
            // macOS's left click and Linux SNI's Activate cannot be a notification click (see
            // onNotificationClicked below), so no notification timestamp is passed for them.
            onIconClick = {
                applyTrayWindowAction(
                    trayIconAction(windowVisible, windowState.isMinimized, windowFocused, SystemClock.nowMillis()),
                )
            },
            onQuit = exitApp,
            onUpdateAction = { onUpdateMenuItemClicked(updateRepository, settingsOpenRequests, settingsVm::checkForUpdate) },
            // Reuses the same activation signal as the single-instance/reopen paths below
            // (window.toFront/requestFocus, de-iconify, activateIgnoringOtherApps) - see the
            // LaunchedEffect(Unit) collecting activationRequests further down.
            onNotificationClicked = { activationRequests.tryEmit(Unit) },
            // Windows/Linux-fallback's Compose Tray() has only one click hook shared between the
            // icon and a notification balloon (unlike onNotificationClicked above, which Linux SNI
            // can wire separately - see KeryxTray's KDoc; macOS has no equivalent, see
            // known-issues.md), with no platform way to tell them apart. trayIconAction
            // (tray/TrayActionPolicy.kt) decides with the notification timestamp: hide only what looks like a deliberate icon
            // click, otherwise activate - see its KDoc for the exact heuristic and its documented
            // residual gap.
            onTrayAction = {
                applyTrayWindowAction(
                    trayIconAction(
                        windowVisible, windowState.isMinimized, windowFocused, SystemClock.nowMillis(), lastNotificationSentAtMillis,
                    ),
                )
            },
            newArticleNotifications = newArticleNotifications,
        )

        // Logs window exceptions before the default handler — see rememberLoggingExceptionHandlerFactory.
        val exceptionHandlerFactory = rememberLoggingExceptionHandlerFactory()
        CompositionLocalProvider(LocalWindowExceptionHandlerFactory provides exceptionHandlerFactory) {
            Window(
                onCloseRequest = hideToTray,
                title = APP_NAME,
                state = windowState,
                visible = windowVisible,
                icon = windowBadgedPainter ?: painterResource(Res.drawable.tray_icon),
            ) {
                // The resolved theme's surface color, used just below to pre-fill the native window
                // background. Resolved from the startup theme snapshot (enough for the launch flash;
                // runtime theme switches are covered by Compose's own full-window Surface fill).
                val windowSurface = keryxSurfaceColor(resolveDarkTheme(saved.themeMode, isSystemInDarkTheme()))

                // Run synchronously during composition (not via LaunchedEffect, which is
                // dispatched as a coroutine after composition commits) so the chrome switch
                // happens as early as possible, minimizing the standard-title-bar flash.
                remember {
                    applyInitialWindowChrome(window, windowSurface)
                    Unit
                }

                // Keep the Swing look and feel (menu bar, context menus, dialog buttons) on the same
                // light/dark side as the Compose UI. Unlike `saved`, this follows the live setting, so
                // an in-app theme change applies without a restart (Linux only — see
                // updateLookAndFeel). Collected inside the effect rather than via collectAsState so a
                // theme-unrelated local-settings write (pane widths change on every drag frame) can't
                // recompose the window content.
                val systemDark = isSystemInDarkTheme()
                LaunchedEffect(systemDark) {
                    settingsRepository.localSettings
                        .map { resolveDarkTheme(it.themeMode, systemDark) }
                        .distinctUntilChanged()
                        .collect { dark -> withContext(Dispatchers.Swing) { updateLookAndFeel(dark) } }
                }

                // Application menu bar (macOS: system menu bar; Windows/Linux: in-window). On KDE with a
                // Global Menu registrar, AppMenuBarHost also exports it over D-Bus and hides the in-window
                // bar once registered. Closing the window hides to the tray, matching onCloseRequest.
                AppMenuBarHost(
                    appMenuConnection = appMenuConnection,
                    windowVisible = windowVisible,
                    onCloseWindow = hideToTray,
                    onQuit = exitApp,
                    resolvedXid = resolvedAppMenuXid,
                )

                // A second launch signals this instance (via SingleInstanceCoordinator's
                // loopback socket) instead of opening its own window. Bring this window
                // to front and restore it from the tray / OS-level minimized state. Also fed
                // by a Linux SNI notification click (onNotificationClicked below) - macOS has
                // no equivalent path here; see known-issues.md "macOS: clicking a notification
                // banner does not restore a tray-hidden window" for why.
                LaunchedEffect(Unit) {
                    activationRequests.collect {
                        windowVisible = true
                        SwingUtilities.invokeLater {
                            if (isMacOs) {
                                // Promote to Regular + activate *before* touching the window at all.
                                // Showing/ordering the window first and only promoting the app
                                // afterward left the window never actually rendering when starting
                                // from tray-hidden (Accessory policy) - the window server can drop an
                                // order-front that lands while the app is still Accessory, in the same
                                // tick as an immediately-following policy promotion. This didn't
                                // reproduce when the window was merely backgrounded (Regular the whole
                                // time already, no transition to race).
                                // LaunchedEffect(windowVisible) above only re-fires on a value change, so
                                // it won't call activateIgnoringOtherApps when the window was already
                                // visible. Call it unconditionally here on every activation signal
                                // instead - harmless no-op when the Dock policy is already REGULAR.
                                MacActivationPolicy.setDockIconVisible(true)
                                // Defer showing/fronting/focusing the window (and the Dock icon
                                // re-application) to a later EDT turn, giving the Accessory->Regular
                                // transition - which recreates the Dock tile from scratch - time to
                                // settle first (guaranteed FIFO, after the tile is recreated).
                                SwingUtilities.invokeLater {
                                    window.showRestoredAndFocus { applyBrandedDockIcon(dockBadgedImage) }
                                }
                            } else {
                                window.showRestoredAndFocus()
                            }
                        }
                    }
                }

                // Mirrors the observed focus state into the app-scope windowFocused var declared
                // above (outside Window{}, where onTrayAction needs to read it) - LocalWindowInfo is
                // only resolvable inside Window{}'s own content, unlike windowState.size above.
                val currentWindowFocused = LocalWindowInfo.current.isWindowFocused
                // Also reported as the app's "in front" state, which holds back an automatic refresh's
                // new-article notification (AppForeground). A settings window in front takes the focus
                // and so counts as not in front.
                LaunchedEffect(currentWindowFocused) {
                    windowFocused = currentWindowFocused
                    appForeground.set(currentWindowFocused)
                }

                // Menu commands that must be visible on screen — "About Keryx" and "Settings…" from the
                // native macOS app menu — may fire while the window is tray-hidden, so surface it. App()
                // handles the actual navigation/dialog off the same MenuController.commands flow.
                LaunchedEffect(Unit) {
                    menuController.commands.collect { command ->
                        if (command == MenuCommand.About || command == MenuCommand.OpenSettings) {
                            windowVisible = true
                        }
                    }
                }

                // Dock/taskbar badge. Native macOS badge API (Taskbar.setIconBadge) was
                // tried and confirmed to call through without error but never actually
                // render on this macOS/JDK combination (verified via temporary logging)
                // - so macOS uses the same full-icon-composite fallback as other
                // platforms below instead.
                LaunchedEffect(unreadCount, dockBadgedImage) {
                    when (badgeRoute) {
                        UnreadBadgeRoute.WindowBadge -> {
                            val taskbar = Taskbar.getTaskbar()
                            SwingUtilities.invokeLater { taskbar.setWindowIconBadge(window, drawBadgeOnlyImage(unreadCount)) }
                        }
                        UnreadBadgeRoute.AppIcon -> SwingUtilities.invokeLater { applyBrandedDockIcon(dockBadgedImage) }
                        UnreadBadgeRoute.None -> Unit
                    }
                }

                // macOS's merged title bar needs WindowDraggableArea around the header strip to keep
                // drag-to-move; elsewhere a pass-through (see windowDragWrapper).
                val dragWrapper = windowDragWrapper(this)
                CompositionLocalProvider(
                    LocalNativeWindow provides window,
                    LocalWindowDragArea provides dragWrapper,
                ) {
                    App()
                }
            }
        }
    }
}
