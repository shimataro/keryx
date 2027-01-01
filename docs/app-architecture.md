# Keryx App Architecture

[日本語](app-architecture.ja.md)

## Design Philosophy

- Layered architecture (UI → ViewModel → Repository → DataSource)
- Dependency injection with Koin, state management with androidx.lifecycle ViewModel
- Type-safe local DB management with SQLDelight
- Sync processing is confined to the Repository layer; the UI layer is unaware of sync
- Shared platform abstractions are declared in `commonMain` and implemented in
  `jvmCommonMain` when possible, or in target-specific source sets
  (`desktopMain` / `androidMain`) otherwise.
- UI-framework-free code lives in the `:shared` module, the Compose UI in `:composeApp` (see
  "Directory Structure" below).

## Directory Structure

The code is split across the Gradle modules below. All share the package root `works.merc.keryx.app`
and the same source-set names, so the tree below is their combined `src/` tree. The file names in the
table and the tree are an excerpt, not a complete list:

| Module | Contents |
| --- | --- |
| `:shared` | Everything UI-framework-free: `core/`, `data/`, `domain/`, `presentation/` (the screen state holders every UI shares, e.g. `HomeViewModel`), `LaunchArg.kt`, the SQLDelight schema (`commonMain/sqldelight/`), `di/SharedModule.kt` (`sharedModule`, the optional `updateModule`, and `presentationModule` — the shared screen state holders, included by both `:composeApp`'s `appModule` and the Apple app's `KeryxSdk`) and `di/HttpClientFactory.kt`, the non-Compose `platform/` expects (AppDirs, BrowserOpener, ContentDigest, DatabaseFile, DatabaseMerger, FileSystemExtras, Gzip, InstallLocation, NetworkConditionMonitor, PlatformOs, SecureRandom, SelfUpdateCheck, Sha1, Sha256, TransportConnections, ZipExtractor) with their desktop/Android/Apple actuals, plus `FileIO` (kotlinx-io, no expect), all of `jvmCommonMain`, and the generated `BuildConfig`/`DesktopBuildConfig`. Must never reference Compose, Compose Resources, AWT/Swing or an Android UI API — a native Apple app consumes it too (see "Apple Native Apps (SwiftUI)"). |
| `:composeApp` | The Compose UI for desktop and Android: `ui/`, `App.kt`, `di/AppModule.kt` (`appModule` — includes `:shared`'s modules — and `expect val platformModule`), the Compose-typed `platform/` expects, `composeResources/`, and the desktop app shell (`main.kt`, tray, app menu, token storages, in-app update installer, Linux D-Bus). Depends on `:shared` via `api`. |
| `:androidApp` | The Android application (manifest, `MainActivity`, `KeryxApplication`) — see below. |
| `:androidGms` | Everything that needs Google Play services: Google Drive on Android (`PlayServicesGoogleDriveAuth.kt`). Its own module so the `fdroid` flavor can omit it — only `:androidApp`'s `github`/`play` flavors depend on it (see below). |
| `:testing` | Test-only helpers used by both modules' tests (`DbTestSupport`, `CloudTestSupport`, `FakeNotificationMessages`, token-storage fakes). Never a main-source dependency. |

Tests live next to the code they test: `shared/src/{commonTest,desktopTest,appleTest,macosTest,androidDeviceTest}`
and `composeApp/src/{commonTest,desktopTest,androidDeviceTest}`. `appleTest`/`macosTest` test the Apple
actuals — see "Apple targets in `:shared`" below.

```text
{shared,composeApp}/src/
  commonMain/kotlin/works/merc/keryx/app/
    core/      Constants, Result, KeryxException, ArticleFilter, AppNotification, Clock, DateTimeParser, CloudStorageAvailability(expect),
               AppInfo, Cancellation, CloudBackupPath, DbFlag, HtmlText, Log, NetworkCondition, NotificationText, SearchQuery, SemVer,
               SqliteFile, UntrustedText, UpdateDistribution
    data/local/   DatabaseDriverFactory(expect), FtsManager, FtsSearch, LocalSettings(Store)
    data/remote/  FeedFetcher, FeedParser, FeedDiscovery, FaviconResolver, UrlResolver, FeedModels, UpdateDownloader, ReleaseFeedSource (in-app update — see "In-App Update" below)
    data/cloud/   CloudStorage, CloudAuthManager, DropboxStorage, DropboxAuthManager, GoogleDriveStorage, GoogleDriveAuthManager, OneDriveStorage, OneDriveAuthManager, Pkce, TokenStorage, OAuthTokens, CloudCredentials (+ AppPasswordCredentials, CloudCredentialsSerializer),
                  CloudFileTransfer, SecretStoreTokenStorage
    data/cloud/nextcloud/  NextcloudStorage (WebDAV), NextcloudLoginFlow (Login Flow v2), NextcloudServerProbe (status.php), normalizeNextcloudUrl, revokeNextcloudAppPassword — see "Nextcloud (Login Flow v2)" in sync-architecture.md
    data/opml/    OpmlCodec
    domain/       Feed/Article/Tag/Settings/SyncRepository, OpmlImporter, CloudSession, NotificationCenter, MergeSql, MergeFailureClassifier, MergeSchema, IdGenerator, V2IdentitySql (the sync merge's identity step: moves every row of one tag/folder identity onto its canonical id), TagFolderIdRekey (`KERYX_SCHEMA_CALLBACKS`: the v2→v3 re-key of tags/folders onto their name-derived ids, run by every platform's database driver and by `DatabaseMerger`), FeedIdentitySql (the sync merge's and a redirect merge's feed/article identity step: moves every feed of one identity, and its articles, onto the canonical ids), RowFold (the fold rules the transport fold and the identity steps share), SendLimits (the size a sync file may have), BodyUploader / BodyFetcher (body files, see "Bodies" in sync-architecture.md), IdRemapSql/IdRemaps (tag, folder, feed and article id re-keys — see "Id re-keys" below), CloudConnectFlow, OAuthConnectFlow, OAuthRedirectTransport (interface + CustomUri), AuthorizationLauncher (interface + schemeOf — how OAuthConnectFlow opens the authorize URL; desktop/Android default to the system browser, the Apple app hands it to Swift instead, see "KeryxSdk" below), LoginPageLauncher (interface + BrowserLoginPageLauncher — how Nextcloud's Login Flow v2 shows its sign-in page and gets back from it), OAuthCallbackParams, OAuthUriParser (parseOAuthUri, shared by every `keryx://` and loopback redirect handler), StartupMaintenanceTasks (runStartupMaintenance/checkForUpdateAndNotify/maybeRebuildFtsIndex), BackgroundRefreshLoop (backgroundUpdateLoop — the desktop app's own polling loop, also used by the Apple app's `KeryxSdk.startMaintenance()`; Android has no equivalent, since it schedules through `WorkManager` instead), RefreshCycleRunner (the refresh → notify → sync cycle every refresh path shares), NetworkUsagePolicy (which automatic network work the current network allows — see "Network Gate" in sync-architecture.md), UpdateChecker/UpdateRepository/UpdateAsset/UpdateInstallPolicy/UpdateInstaller(expect-like interface)/AvailableUpdate/UpdateState (in-app update — see "In-App Update" below)
    di/           SharedModule (sharedModule + updateModule + presentationModule), HttpClientFactory and CloudPlatformModule (the cloud-provider DI wiring every platform's module uses — cloudSessionSingles and the provider builders) [:shared]; AppModule (+ expect platformModule) and ImageLoaderSetup [:composeApp]
    presentation/ [:shared] UI-framework-free screen state shared by every UI: home/ (HomeViewModel — the
                  home screen's filter/selection/article list/search/unread-only/new-article state and
                  actions; ArticleContentCache, HomeRefreshController, NewArticleTracking, NewArticleTracker; FeedListExpansion —
                  which folders/tags are collapsed/expanded, persisted device-locally; NameOrdinals — the "(2)" ordinal that tells same-named tags/folders apart, decided once for both UIs (`tagFolderLabels`); IdRemapping — moves every tag, folder and feed id `HomeViewModel` holds onto the id a merge re-keyed it to; SelectionReadIntents —
                  the explicit read/unread actions taken while a selection's body is still loading, so they win
                  over that selection's implicit read; FeedListModel —
                  FeedListRowSelection and the feed-list ordering/grouping rules; ArticleListModel; ReaderPaging —
                  the reader pager's page/selection rules; ReaderContent — what the single (non-pager) reader
                  shows (none / header-first / full) and the selected row every per-selection action acts on,
                  decided once for both UIs; AddFeedController — the add-feed dialog's state machine;
                  HomeShortcuts — the keyboard-shortcut table over logical keys; NotificationAlerts —
                  which warning/error still needs announcing in a transient surface with no queue of
                  its own, e.g. Android's foreground Snackbar; NameValidation — the folder/tag
                  duplicate-name check every create/rename dialog shares; FeedListDrag —
                  DropBoundary/FeedListDropIndex/buildFeedListDropIndex/resolveFeedListDropAction/
                  resolveFeedListDropHighlight, the feed-list drag-and-drop drop-target resolution
                  shared by Compose and the Apple app; TagColors — TAG_COLOR_PALETTE, the tag
                  color-picker's shared 8-color palette), article/ (ArticleWebViewHtml —
                  the reader's HTML document, CSP and theme CSS; ReaderScrollRestoration — where the
                  reader scrolls a document back to after loading it again, the one rule the Compose
                  and SwiftUI readers both follow), startup/ (AppStartup — opens the database and prepares
                  Home off the UI thread, see "Startup" below; StartupFailureKind), setup/ (SetupController — choosing
                  local-only vs. a cloud provider and running the connect flow through to the initial
                  sync), settings/ (CloudSyncController — connect/disconnect/switch/reconnect/reset/
                  sync-now and `canSyncNow`, re-reading the connected provider whenever
                  `cloudStorageType` changes so a connect made in Setup reaches it; it is also the one
                  ManualSync — `canSyncNow`/`connected`/`disabledByAuth`/`syncNow()`/`runs` — that every "Sync now" route shares:
                  Home's toolbar button and the Feed menu (via `HomeViewModel.sync()`/`canSyncNow`/`cloudConnected`/`syncDisabledByAuth`,
                  which re-trims its read-state pins on every `runs` edge) as well as the cloud-sync
                  tab; PreferencesController — typed setters over `LocalSettings`
                  and `global_settings`; OpmlTransfer — building/parsing the OPML document itself,
                  leaving file picking to each UI; OpmlOpenHandler (requestOpenedOpmlImport — an `.opml`
                  file the app was opened with, on every platform, only *requests* an import, which
                  Settings ▸ Data carries out once Home is showing; nothing goes to the notification
                  center); OpmlTransferController — the one OPML busy flag,
                  last result and pending request (`OpmlRequest`) every route and UI shares: the File
                  menu only `request`s, Settings ▸ Data carries the request out (`consumeRequest`,
                  handed out only while nothing runs), a result is kept until the Data tab shows
                  it, an import runs on the app scope, so `KeryxSdk.close()` waits for — and
                  cancels — one started from any UI, and every import path — `importDocument`,
                  Compose's file picker, the SwiftUI panel and opened-file paths — ends in
                  `importBegun`, the one step that runs an import already held by `tryBegin` and
                  always `finish`es it, with no result when cancelled), menu/ (MenuUiState + computeMenuUiState — enabled/
                  checked state for every dynamic menu item, taking a plain `onHome: Boolean` rather
                  than Compose's own `Screen` type), Formatting (formatTimestamp, articleMetaText —
                  the reader's "author · date" meta line, shared by Compose's 3-pane reader and the
                  Apple app's own reader), RelativeTime (relativeTimeOf — buckets a timestamp's age
                  into now/minutes/hours/days/absolute, shared by both apps' notification center
                  rows), ManualSync (the "Sync now" contract Home and Settings both depend on,
                  implemented by `settings/CloudSyncController`), DerivedStateFlow (a read-only StateFlow computed from
                  other state flows on every read, so a derived value can never be observed out of step with its
                  inputs — used by HomeViewModel, CloudSyncController and OpmlTransferController). Pane layout/focus/widths stay per UI (`ui/home/HomeLayoutViewModel`)
    platform/     AppDirs, FileIO (kotlinx-io, no expect), BrowserOpener, FilePicker, DatabaseMerger, TransportConnections, DatabaseFile, InstallLocation, FileSystemExtras, ZipExtractor,
                  BackHandler, ClipboardEntries, ContentDigest, CursorIcons, FileSelector, Gzip, NativeMenu, NativeWebViewAccessibility,
                  NativeWebViewScroll, NativeWebViewScrollbar, NativeWebViewSupport, NativeWebViewVisibility, NetworkConditionMonitor, NotificationPermission, PlatformOs, PlatformScrollbar,
                  ReaderWebViewFactory, SelfUpdateCheck, Sha1, WindowChrome, WindowDragArea (mostly `expect` declarations, though InstallLocation.kt already mixes its
                  one `expect fun` with plain data types — see also `ScrollIndicatorOverlay.kt`/`ScrollIndicatorGeometry.kt` in "Android" below,
                  wholly platform-independent shared Compose code with no `expect` of their own that happens to live in this same directory)
    ui/           theme/, navigation/ (Navigator; SettingsOpenRequests — the one router every "open Settings"
                  route goes through, holding a request made during Setup until Home shows), setup/, home/ (adaptive 1/2/3-pane layout + search + notification
                  center), article/, settings/, i18n/, common/ (KeryxTextField/KeryxDialogs/KeryxIcons/
                  FlatButtons/FlatToggles/SegmentedControl/KeryxSearchBar/… — expect/actual-split, plain-M3-
                  feel components shared by every pane), menu/ (MenuController)
    LaunchArg.kt  Classifies a raw launch argument (`keryx://` URI vs `.opml` path) — platform-independent, package root
  commonMain/sqldelight/works/merc/keryx/app/data/local/db/  *.sq (schema + queries), *.sqm (migrations)
  commonMain/composeResources/  values/strings.xml (English, default/fallback), values-ja/strings.xml
    (Japanese, same key set), drawable/ (icons are Android Vector Drawable XML,
    not SVG — Compose Multiplatform's SVG decoder is desktop/iOS-only and crashes on Android at
    runtime; VectorDrawable XML is the one *vector* format `painterResource` renders on every
    target — bitmap assets (`app_icon.png`, the tray PNGs) are unaffected)
    The cloud providers (Dropbox, OneDrive, Google Drive, Nextcloud) have no icon or logo anywhere — Setup and Settings ▸
    Cloud sync name them in text only, on every platform including the Apple app. Microsoft licenses the OneDrive
    icon separately (Microsoft 365 Trademark Guidelines), and naming them all in text, which every provider allows
    without a license, keeps them alike.
  jvmCommonMain/kotlin/…/  actuals shared by desktop and Android, needing no platform API either
    target lacks: Gzip, Sha1, Sha256, SecureRandom (secureRandomBytes), ContentDigest, FileTokenStorage,
    AppInfo (just reads the shared generated BuildConfig), FileSystemExtras, ZipExtractor (in-app
    update — see "In-App Update" below)
  desktopMain/kotlin/…/  main.kt (with its startup steps in DesktopStartup, LaunchArgDispatcher, ActivationRequests and MainWindowSupport) + StartupTasks.kt (runStartupTasks/handleOpenedOpmlFile — the desktop-only orchestration; the actual maintenance work, and the periodic loop, both live in commonMain's StartupMaintenanceTasks/BackgroundRefreshLoop) + actual implementations of the `platform/` expects not covered by jvmCommonMain (e.g. AppDirs, FilePicker, DatabaseMerger, TransportConnections, DatabaseFile, PlatformModule, InstallLocation, PlatformScrollbar, BackHandler, ClipboardEntries, CursorIcons, NotificationPermission, NativeMenu, SelfUpdateCheck, WindowChrome, and the WebView-hosting set NativeWebViewSupport/NativeWebViewScrollbar/NativeWebViewAccessibility/NativeWebViewVisibility/NativeWebViewScroll/ReaderWebViewFactory — the last two no-ops / the library's default factory there, see "Article Reader" below) + LoopbackRedirectTransport, SingleInstanceCoordinator, UriSchemeRegistration + LinuxUriSchemeRegistrar + LinuxOpmlAssociationRegistrar, TokenStorage implementation (KeyringTokenStorage/SecurityCliTokenStorage/LibSecretTokenStorage — all three take their outcome-composition logic from commonMain's SecretStoreTokenStorage; SecurityCliTokenStorage does so through its SecurityKeychainStore backend, wrapped in an in-memory cache), DesktopOs (isMacOs/isWindows/isLinux/isSnap/isTouchPrimary=false/hasNativeAppMenu=true/hasSystemTray=true), DesktopLookAndFeel (Swing L&F: FlatLaf on Linux, plus text-antialiasing hint normalization — missing hint, VALUE_TEXT_ANTIALIAS_DEFAULT, and VALUE_TEXT_ANTIALIAS_OFF are resolved to greyscale antialiasing so Swing surfaces do not look jagged next to the Compose-rendered UI), plus package-root, non-`expect`-backed desktop-only classes: IconBadge (Dock/taskbar/window-icon unread digit badge — see external-spec.md §7), MacActivationPolicy (raw `objc_msgSend` calls — see "What a real fix would need" under "macOS: clicking a notification banner does not restore a tray-hidden window" in known-issues.md), WindowStatePersistence, UpdateMenuActions (onUpdateMenuItemClicked — the click handler behind the tray's and the menu bar's update entry), DesktopShell (window raise/focus, Dock icon, and `java.awt.Desktop` handler helpers for main.kt)
    tray/      KeryxTray (platform branch), MacTray, LinuxTray, WindowsTray + the
               StatusNotifierItem/dbusmenu D-Bus objects; TrayActionPolicy (what a tray icon/menu
               click and the update entry do — pure), TrayMenuModel (the tray menu's pure,
               `@Composable`-free model), UpdateMenuEntry (the one update entry the tray and the
               Help menu share — label, and enablement derived from TrayActionPolicy's
               updateMenuAction)
    appmenu/   KDE Global Menu / D-Bus application-menu integration (AppMenuBarHost, AppMenuConnection,
               AppMenuDBusMenu, AppMenuRegistrar) — see external-spec.md §9
    platform/update/  DesktopUpdateInstaller, UpdateScriptWriter (pure self-replace/msiexec script templates), ProcessLauncher/RealProcessLauncher (the detached-launch seam a test fakes), ArchiveExtractor (DittoArchiveExtractor on macOS, where the signed bundle seals its own symlinks; InProcessArchiveExtractor in process elsewhere), CodeSigningVerifier/RealCodeSigningVerifier (the `codesign --verify` seam)
  androidMain/composeResources/drawable/  the Android `KeryxIcons` actual's own icon set — Material
    Symbols Outlined (Apache-2.0) vector drawables — see "Icon set" below
  androidMain/kotlin/…/  actual implementations not covered by jvmCommonMain: DatabaseDriverFactory
    (bundled SQLite, see below), DatabaseFile (`databaseFilePath()` — `Context.getDatabasePath`,
    a different directory than AppDirs.appDataDir()/`Context.filesDir`; see db-schema.md),
    InstallLocation (always ANDROID_SIDELOADED or ANDROID_STORE — see "In-App Update" below),
    PlatformScrollbar (`VerticalScrollbarIfNeeded` — two thin actuals that hand a `ScrollableState`
    and two inset callbacks (`trackStartInsetPx`/`trackEndInsetPx`) to
    `platform/ScrollIndicatorOverlay.kt`'s commonMain `ScrollIndicatorOverlay`, a non-interactive,
    fading overlay scroll indicator rather than desktop's draggable `VerticalScrollbar`; see the
    `ui-guidelines` skill's "Scroll indicators" for the full contract. That overlay's pure
    thumb-fraction math lives in `platform/ScrollIndicatorGeometry.kt`'s pure functions
    (`scrollIndicatorLengthFraction`/`scrollIndicatorStartFraction`/`minLengthFraction` — see
    `testing.md` for what each covers), in commonMain for the same reason as
    `canInstallAndroidApkUpdate` below even though nothing on desktop calls them. The thumb's
    position and length are an estimate derived from the average size of a `LazyListState`'s
    currently *visible* items, so on a list with unevenly sized rows (`FeedListPane`'s sticky
    headers/folder headers/dividers/feed rows) the thumb visibly breathes a little as scrolling
    brings different rows into view — the same estimate Android's own lists make, and accepted for
    the same reason: it's a non-interactive indicator, not a precise position),
    NativeWebViewScroll (the reader's scroll position and the user's own input, through
    `android.webkit.WebView`'s own listeners, and whether TalkBack's touch exploration is on),
    ReaderWebViewFactory (a `WebView` subclass that survives its renderer process dying — both in
    "Article Reader" below),
    AppDirs/BrowserOpener/ClipboardEntries (via AndroidAppContext, a
    static Context holder set once from KeryxApplication.onCreate, which also weakly tracks the
    resumed Activity so BrowserOpener can launch an http(s) link's Custom Tab — androidx.browser —
    from it rather than from the application context; the launch kind itself is commonMain's pure
    `browserLaunchKind`), PlatformModule (Ktor OkHttp
    engine, CloudSession with Dropbox/OneDrive/Nextcloud providers plus Google Drive where the app registered
    an `AndroidGoogleDriveBackend` and Play services works — see Provider/DI below — plus AndroidNotificationSink, see [background-update.md](background-update.md)),
    CloudStorageAvailability (Dropbox/OneDrive read their BuildConfig keys; Nextcloud needs none and is
    always available, F-Droid included; Google Drive is instead
    a once-per-process `AndroidGoogleDriveBackend.isAvailable` check (`:androidGms`'s
    `GoogleApiAvailability`; no backend registered ⇒ unavailable), since it goes through Play
    services rather than a build-time client id — see sync-architecture.md's "Google Drive on Android"), KeryxTextField/KeryxAlertDialog/
    KeryxIcons/FlatButtons/FlatToggles/SegmentedControl (plain M3 — the last four are
    `expect`/`actual` split the same way, with Material Symbols (icons) or M3's own
    `Button`/`FilledTonalButton`/`TextButton`/`Switch`/`Checkbox`/
    `SingleChoiceSegmentedButtonRow`+`SegmentedButton`/`FilterChip` (components) as the Android side —
    see "Icon set" below), KeryxTabDialog (a modal, near-fullscreen `Dialog`, safe-drawing-padded
    for edge-to-edge, that has no tab row: Android's own settings pattern, a category list of M3
    `ListItem`s (icon + name) whose rows open each category as a detail screen. Both screens are
    topped by a real M3 `TopAppBar` — back arrow + the screen's own name on the list, the
    category's name on a detail. A `null` selection is the list; the arrow and the system back
    (a `BackHandler` inside the dialog) share the one back step `goBackInTabDialog` — detail →
    list, list → dismissed. Unlike desktop's tab bar, see the `ui-guidelines` skill), PlatformTheme
    (`platformShapes` = M3's own default `Shapes()`,
    `ProvidePlatformInteraction` a no-op — leaving `LocalIndication`/`LocalRippleConfiguration` at
    their M3 defaults is what gives every `clickable` and M3 component a real ripple; see "UI
    Direction" in external-spec.md), `ui/home/ListRowChrome.kt`'s `listRowSurface` (a single commonMain
    function, not an `expect`/`actual` — a 12dp inset for both `ListRowKind`s via
    `listRowHorizontalMargin()` (`isTouchPrimary`-gated: 12dp touch / 8dp mouse, matching M3's own
    `NavigationDrawerItemDefaults.ItemPadding` on the touch side) — clipped to `listRowShape(kind)`: `ListItem` rows
    always a large rounded rectangle, `NavItem` rows the same shape too while rendered as
    `PaneLayout.Triple`'s permanent sidebar pane (beside the article list, so the two read as one
    design) or a `NavigationDrawerItem`-style pill while actually rendered as feed-list
    navigation-drawer content instead (`LocalFeedListInDrawer`, provided by `FeedListPane`'s own
    `onSelectionAdvance` nullness) — with selection colors from `rowSelectionColors()`'s
    `secondaryContainer`/`onSecondaryContainer` pair, unchanged by which pane holds keyboard
    focus (pane focus is instead shown as a `secondary` outline via
    `RowSelectionColors.paneFocus`'s `PaneFocusIndication.Ring`, drawn by `ListRowSelection.kt`'s
    `listRowOutline` — see that file's own KDoc), TooltipIconButton/ToolbarIconGroup/
    FlatTooltipContent (M3's own icon-button family inside a `TooltipBox` with its own native
    long-press trigger — `IconButtonKind` picks the member: `IconButton` (`Standard`),
    `FilledIconButton` (`Primary`), `OutlinedIconButton` (`Secondary`) and `FilledTonalIconButton`
    recolored to `errorContainer` (`Destructive`) — an unadorned `Row` instead of desktop's
    macOS-toolbar-style capsule, and M3's own `PlainTooltip`, respectively), KeryxRaisedSurface (a distinctly-tinted
    `colorScheme.surfaceContainerHigh` tonal container instead of desktop's hairline-bordered flat
    card), KeryxBadgedIcon (M3's own `BadgedBox`/`Badge` instead of desktop's hand-rolled pill —
    used by the drawer button's notification count), KeryxSettingRow (a real M3 `ListItem`, whose own tap target covers
    the whole row — backs `SettingsComponents.kt`'s `LinkRow`/`ActionLinkRow`/`SwitchRow`),
    KeryxAnchoredPanel (a real M3 `ModalBottomSheet` — backs `NotificationCenterRow`'s notification
    panel and `TagColorPickerPopup`; necessary, not just idiomatic, since a bare `Popup` there
    would composite behind the article reader's `WebView` the same way a bare Compose overlay does
    on desktop, see "Article Reader" below), KeryxPaneTopBar (a real M3 `TopAppBar` — backs each of
    the 3 panes' own header row, not a shared app-wide bar), DatabaseMerger/TransportConnections
    (real implementations against a dedicated `io.requery.android.database.sqlite.SQLiteDatabase`
    connection — the Android equivalent of the desktop actual's dedicated JDBC connection; see
    "DatabaseMerger" below), AndroidSqliteSupport.kt (`NoOpDatabaseErrorHandler` — the bundled
    SQLite's default handler deletes a database file it judges corrupt, confirmed by disassembling
    the AAR — plus `setBusyTimeout()`/`userVersion()` shared by both), FilePicker (Storage Access
    Framework `OpenDocument`/`CreateDocument`, routed through AndroidFilePickerHost since this
    `expect object` cannot itself hold an `ActivityResultLauncher`), KeystoreTokenStorage
    (AES-256/GCM key held in the Android Keystore per cloud provider; see sync-architecture.md's
    "Token Storage"), AndroidOAuthCallback.kt (`dispatchOAuthCallbackIfPresent`, called from
    `:androidApp`'s `MainActivity` for the `keryx://` OAuth redirect — the Android counterpart of
    desktop's `main.kt` URI routing), AndroidOpmlOpen.kt (`handleOpmlOpenIfPresent`, called from the
    same `MainActivity` for an `.opml` "open with Keryx" `ACTION_VIEW` intent — the Android
    counterpart of desktop's `.opml` file association; reads the `content://` `Uri` via
    `platform/FilePicker.android.kt`'s `readTextFromUri`, then delegates to commonMain's
    `presentation/settings/OpmlOpenHandler.kt`'s `requestOpenedOpmlImport`, passing `null` for an
    unreadable file so Settings ▸ Data shows the failure), nativeContextMenu (a real long-press `DropdownMenu`, added in
    the adaptive-layout phase — see its
    KDoc for the tap-vs-long-press disambiguation), BackHandler (delegates to
    `androidx.activity.compose.BackHandler`; its `PredictiveBackHandler` companion delegates to
    `androidx.activity.compose.PredictiveBackHandler`, mapping each `BackEventCompat` to a
    `BackProgress`), PlatformOs (isTouchPrimary = true, hasNativeAppMenu = false, hasSystemTray = false — Android has no menu bar or system tray,
    so `FeedListPane`'s own settings footer row (below the scrolling folder/tag/feed list) is Android's
    Settings entry point, and `GeneralTab` carries About instead), SelfUpdateCheck (installer-package-based, see [background-update.md](background-update.md)),
    NotificationPermission (wraps `rememberLauncherForActivityResult` for `POST_NOTIFICATIONS`, re-reads the grant on resume, and opens `Settings.ACTION_APP_NOTIFICATION_SETTINGS`; the flow around it is `ui/settings/NotificationPermissionFlow.kt`) +
    AndroidStartupTasks.kt (`runAndroidStartupTasks`, called from `:androidApp`'s `MainActivity`) +
    background/ (`FeedRefreshWorker` + `BackgroundRefresh.kt`'s `startBackgroundRefresh`,
    `WorkManager`-based — see [background-update.md](background-update.md) for the whole Android
    background/notification story), platform/update/AndroidUpdateInstaller (a `PackageInstaller`
    session + a dynamically-registered `BroadcastReceiver` for its result — see "In-App Update"
    below)
  androidMain/res/  a conventional AGP resource directory (`values/`, `drawable/`, …) generating
    `works.merc.keryx.app.R` — distinct from `commonMain/composeResources/` above (Compose
    Multiplatform's own mechanism, generating typed `Res.drawable.*` accessors instead of resource
    IDs). `:composeApp` cannot depend on `:androidApp`'s own `res/`, so any Android resource a raw
    `@DrawableRes Int` is needed for (e.g. `NotificationCompat.Builder.setSmallIcon`) has to live
    here instead — currently just `drawable/ic_stat_keryx.xml`, the status-bar/notification-dot
    icon `AndroidNotificationSink.kt` posts with (see background-update.md)
  commonTest/ + desktopTest/ + androidDeviceTest/ (instrumented tests for the Android actuals that
    need a real device/emulator — not just DatabaseMerger's bundled-SQLite native
    library, but also the Android Keystore (`KeystoreTokenStorageDeviceTest`), the consent-screen
    host (`AndroidAuthorizationHostDeviceTest`), and the Storage
    Access Framework (`FilePickerDeviceTest`); see testing.md)
```

The package root is `works.merc.keryx.app` (reverse DNS of `keryx.merc.works`).

A separate root-level module, `androidApp` (`com.android.application`, not part of the Kotlin
Multiplatform source-set layout above), holds `AndroidManifest.xml`, `KeryxApplication`
(process-wide setup: `AndroidAppContext.init`, `startKoin`, `configureImageLoader`, an
`ensureIndexedIfTableAbsent()` FTS backfill (the cheaper, every-process-start variant — see
db-schema.md's `articles_fts` section), `startBackgroundRefresh`), and `MainActivity`
(`setContent { App() }`, then `runAndroidStartupTasks`) — plus its own `res/` (launcher icon,
`values/strings.xml`, `backup_rules.xml`, `data_extraction_rules.xml`), a `github`-flavor
`AndroidManifest.xml` that separates the sideloadable GitHub build from the Play Store one (plus an
`fdroid`-flavor one that opts out of the in-app update check — see below), the per-flavor
`FlavorIntegration.kt` (`src/gms/` for `github`/`play`, `src/fdroid/`) that supplies the Google Drive
backend, and
`androidTest/` (`KeryxSearchBarAndroidTest`, `NativeMenuAndroidGestureTest`,
`KeryxSettingRowAndroidGestureTest` — instrumented Compose UI tests that need a real device/emulator,
unlike `androidDeviceTest` above). It exists because AGP
9's `com.android.application` plugin cannot be applied to the same module as the Kotlin Multiplatform
plugin — `composeApp` is instead an Android library via `com.android.kotlin.multiplatform.library`,
and `androidApp` depends on it to produce the installable APK.

**`:androidGms` and the three distribution flavors.** `androidApp` has three product flavors
(`github`, `play`, `fdroid` — see build.md's "Android (APK / AAB)"). `:shared` and `:composeApp` are
KMP libraries and so cannot have flavors: a Google Play services dependency in their `androidMain`
would reach every flavor, and F-Droid's inclusion policy forbids it. Everything that needs Play
services therefore sits in `:androidGms` (an Android library, depending on `:composeApp`), which only
the `github` and `play` flavors depend on. The two sides meet at one interface in `:shared`,
`AndroidGoogleDriveBackend` (`isAvailable(context)` + `provider(client, tokenStorage)`), and its holder
`AndroidGoogleDriveSupport`: each flavor's `FlavorIntegration.kt` exposes `googleDriveBackend`
(`PlayServicesGoogleDriveBackend` for `github`/`play`, `null` for `fdroid`), and
`KeryxApplication.onCreate` installs it right after `AndroidAppContext.init`, before Koin starts.
`CloudStorageAvailability.googleDriveAvailable` and `platformModule`'s `extraProviders` both read the
installed backend, so with none installed Google Drive is unavailable and unregistered — exactly the
state of a device without Play services, which no UI needs to tell apart.

## Layer Responsibilities

| Layer | Responsibility | Main Technology |
| --- | --- | --- |
| UI | Screen rendering, input reception | Compose |
| ViewModel | UI state retention, delegates events to Repository | androidx.lifecycle + Koin |
| Repository | Business logic, sync, conflict resolution | Kotlin classes |
| DataSource | DB / HTTP / file IO | SQLDelight / Ktor / java.io equivalent |

### One implementation per action

An action with more than one route (toolbar button, menu bar, context menu, keyboard shortcut,
gesture, accessibility action, tray) or more than one UI (Compose, SwiftUI) gets its effect, its
enabled/disabled condition and its feedback from a single shared piece of code that every route
calls. A route only collects its input (which item) and calls it; it never re-implements the
effect, the enablement or the feedback. This is what keeps the routes behaving identically, as
`external-spec.md` §9 ("Actions with more than one route") requires.

The work is split in two:

- **The decision and the enablement predicate** live in `:shared` `presentation/` — a pure function
  or a ViewModel method — whenever both UIs need them, so Compose and SwiftUI call the same code
  rather than each re-deriving it. This follows from the state holders already living in shared
  code (see "Shared Kotlin code" under "Apple Native Apps (SwiftUI)").
- **The platform-side execution** (writing the clipboard, showing a snackbar, moving a window)
  stays per UI, and is one handler per UI — not one per route.

Examples in the code today:

| Action | The one implementation | Routes that call it |
| --- | --- | --- |
| Sync now | `presentation/ManualSync.kt` (`canSyncNow` / `syncNow`, plus `connected` — whether the action is offered — and `disabledByAuth` — the disabled reason a tooltip names), implemented by `CloudSyncController` | Home's toolbar button and Feed menu (through `HomeViewModel`), the SwiftUI `Commands`, and Settings ▸ Cloud sync |
| Choose a cloud provider: connect at once, or confirm a switch | `CloudSyncController.connectionReplacedBy` (the provider that would be disconnected, named in the confirmation; null means a plain `connect`) | Settings ▸ Cloud sync in Compose (`CloudSyncTab.kt`) and SwiftUI (`CloudSyncSettingsTab.swift`) |
| Leave the connected provider (disconnect, or switch to another): the question asked first | `CloudSyncController.askToLeave` → `leaveConfirmation` (`LeaveConfirmation`: what is left for what, how many articles' texts are not on this device, and the advice), `downloadMissingTexts`, `closeLeaveConfirmation`; agreeing calls `confirmLeaving` (then `switchAsAgreed` once a self-hosted provider's server is given). Leaving and downloading apply only to the connection the user was asked about, and ask again when it has changed | Settings ▸ Cloud sync in Compose (`LeaveConfirmationText`) and SwiftUI (`leaveConfirmationMessage`) |
| Connect Nextcloud (the server address) | `presentation/settings/NextcloudServerController.kt` (normalize + `status.php` probe → a `CloudConnectRequest`), then `SetupController.connect` / `CloudSyncController.connect` / `switchAsAgreed` / `reconnect` with that request | Setup and Settings ▸ Cloud sync (connect, switch after its confirmation, reconnect from `reconnectServerUrl`), in Compose (`NextcloudServerDialog`) and SwiftUI (`NextcloudServerSheet`) alike |
| Open Settings | `ui/navigation/SettingsOpenRequests.kt` (`request` / `requestIfReachable`; latched until Home shows, released by `App.kt` alone; a `null` tab is the default entry — Android's category list, desktop's first tab — while a notification, the update entry and OPML name their tab) | The application menu's Settings… / ⌘, (and Android's feed-list settings row), a notification's `ShowSettingsTab` row, the tray / Help menu update entry, and OPML import/export |
| Menu item enablement | `presentation/menu/MenuState.kt`'s `computeMenuUiState` → `MenuUiState` flags | The desktop menu bar (`AppMenuBar.kt`) and the SwiftUI `Commands` (`HomeCommands.swift`, via `KeryxSdk.menuState`) |
| Set read / starred | `HomeViewModel.setRead` / `setStarred` — the explicit-state write plus its optimistic pin | Every route that sets a specific state, e.g. the article row's context menu |
| Finish an OPML import | `presentation/settings/OpmlTransferController.kt`'s `importBegun` (run an import already held by `tryBegin`; always `finish` it, with no result when cancelled) | `OpmlTransferController.importDocument`, Compose's `SettingsViewModel.importOpml` (after the picker) and SwiftUI's `OpmlTransferObservable` (the panel's `importOpml(from:)` and an opened file's `importDocument(_:)`, which puts a request the controller refuses back rather than dropping it) |
| Open Settings ▸ Data for a waiting OPML request | `presentation/settings/OpmlTransferController.kt`'s `shouldPresentOpmlRequest` (a request is waiting and nothing runs) | Compose's `App.kt` and SwiftUI's `OpmlRequestPresenter` (through `OpmlTransferObservable.shouldPresentRequest`) |
| Article row menu's read label | `presentation/home/ArticleListModel.kt`'s `articleReadAfterContextMenuOpen` (read once the menu is open: already read, or the open selected the row) | Compose's `articleRowMenuEntries` and SwiftUI's `ArticleRowMenuState.items` (calling it directly); each UI only works out whether its own open selected the row (SwiftUI on macOS: `ArticleRowMenuState.opensBySelecting`, from the same pointer hover `.selectsOnContextMenu` selects on; on iOS a long press never selects) |
| Article row menu (SwiftUI) | `Bridge/ArticleRowModel.swift`'s `ArticleRowMenuState.items` (the items, their order, labels, enablement and groups) and `Home/ArticleRowMenu.swift`'s `ArticleRowMenu.perform` (what an item does) | macOS's `.contextMenu` in `ArticleRowView` and iOS's `UIMenu` from `ArticleRowMenu.configuration`, which the article list's collection view (`ArticleCollectionView`) shows |
| Copy article URL (decision) | `presentation/home/ArticleListModel.kt`'s `articleUrlCopyPlan` → `ArticleUrlCopyPlan` (write the clipboard? flash the reader's ✓? confirm in-app? — the last from the shared `platformShowsOwnCopyConfirmation` and whether the ✓ confirms on this platform: never where the OS confirms, on a desktop only when the ✓ does not flash, on a touch platform every copy) | Compose's `ArticleUrlCopier.copy` and SwiftUI's `ArticleUrlCopy.perform` (`HomeObservable.copyArticleUrl`), which only carry it out |
| Copy article URL (Compose) | `ui/home/ArticleUrlCopier.kt`'s `ArticleUrlCopier.copy` — clipboard, the reader's ✓ pulse and Android's snackbar | The reader's copy button, ⌘/Ctrl+Shift+C, the menu bar and the article row's context menu |
| Share an article (Compose, Android) | `ui/home/ArticleSharer.kt`'s `ArticleSharer` — `canShare` / `share`, both on `:shared`'s `canShareArticleUrl`, the latter calling the `platform/ShareSheet` expect (Android: `Intent.createChooser` around `ACTION_SEND`). `rememberArticleSharer` returns `null` where `platformSupportsShare` is `false` (desktop), which leaves every route out | The reader's share button and the article row's long-press menu |
| Swipe an article row | `presentation/home/ArticleSwipeActions.kt`'s `articleSwipeLeadingAction` / `articleSwipeTrailingAction` (which action each edge shows) and `HomeViewModel.performSwipeAction` (which runs it through `setRead` / `setStarred`) | iOS's `.swipeActions` and macOS's table row actions (both through `ArticleSwipeActionStyle`), and Android's `articleRowSwipe` with its TalkBack custom actions |
| Pre-fill Add feed from outside the app | `:shared`'s `presentation/home/AddFeedRequests.kt` (`requestFromSharedText` / `requestFromFeedLink`; latched until Home shows, each request with an id of its own so the same URL asked for again still reopens the dialog, released by Home alone — Compose's `AddFeedRequestOpener` in `HomeScreen`, SwiftUI's `AddFeedRequestPresenter`, which also waits while another sheet, popover or alert is up), `presentation/home/SharedFeedUrl.kt` (`extractSharedFeedUrl` picks the URL out of shared text, `feedSchemeUrl` out of a `feed:`/`feeds:` link) and `presentation/home/IncomingLink.kt` (`isFeedLinkScheme`, and `incomingLinkRoute`, which tells Android's `MainActivity` whether an intent is a share, a `feed:` link, a replay from the recents list, or something else such as an OPML file) | A link shared to Keryx from another Android app and a `feed:` link opened on Android (`AndroidSharedLink.kt`); on Apple, a link handed over by the `KeryxShare` extension (left in `SharedLinkInbox`, handed over by `AppModel.takeSharedLinks` through `KeryxSdk.requestAddFeedFromSharedText`; a subscription confirmed in the extension goes instead through `App/SharedSubscriptionApplier.swift` and `KeryxSdk.subscribeSharedFeeds`, and back to this route as a link should it fail) and a `feed:` link from `onOpenURL` (`KeryxSdk.requestAddFeedFromFeedUrl`) |

**Adding a route to an existing action** means calling its existing handler/predicate. If no shared
one exists yet — the action's logic still sits inside one route — extract it first, move the other
routes onto it, and only then add the new route.

## Key Classes

### DatabaseDriverFactory (expect / actual)

`expect class DatabaseDriverFactory { fun create(): SqlDriver }` in `commonMain`. The desktop `actual` creates an `ImmediateTransactionSqliteDriver` (a wrapper around SQLDelight's `JdbcSqliteDriver`), checks `PRAGMA user_version`, and manually drives `KeryxDatabase.Schema` create / migrate (because SQLDelight's JVM driver does not auto-track schema version).

That driver keeps its connections open between statements (`SqliteConnectionPool`), where `JdbcSqliteDriver` alone would open
one per statement and have SQLite read the whole schema each time. A thread has one connection to itself while it uses it, any
number can be in use at once, and at most `MAX_IDLE_CONNECTIONS` (4) stay open unused, holding no lock. A connection anything failed
on is closed instead of kept: a `COMMIT` refused with `SQLITE_BUSY` leaves its transaction, and so the write lock, on it. Which
connection a statement gets is not fixed, and what a statement sets on its connection stays there, so an `ATTACH`, a `PRAGMA` that sets the
connection (`user_version` is the file's) or a raw `BEGIN` never goes through the driver, and a temporary table only inside one
transaction that also drops it. The database file is open for as long as the app runs.

A `user_version` **newer** than `KeryxDatabase.Schema.version` means a newer build migrated the file
(an older release reinstalled over a newer one, or a newer development build run against the same data
directory; the sandboxed SwiftUI app never shares it — see "Apple Native Apps (SwiftUI)" below). The desktop `actual`
refuses it before writing anything: `requireSupportedSchemaVersion` (`data/local/DatabaseSchemaGuard.kt`)
throws `DatabaseTooNewException`, and `main.kt` opens the driver eagerly right after Koin starts so
the failure surfaces once, as a localized message box (`DatabaseTooNewDialog.kt`), before the app
exits. On Android the open helper's `onDowngrade` throws the same exception, which the startup screen
reports ("Startup: nothing reads the database on the UI thread" below).

The Android `actual` creates an `AndroidSqliteDriver`, which drives `Schema.create`/`migrate`
automatically via its own `onCreate`/`onUpgrade` callbacks — no manual `PRAGMA user_version`
handling needed, unlike desktop. It uses `com.github.requery:sqlite-android`'s bundled SQLite
(`RequerySQLiteOpenHelperFactory`, an `androidx.sqlite.db.SupportSQLiteOpenHelper.Factory`) rather
than the device's own SQLite: AOSP's SQLite build omits FTS5 entirely, so `articles_fts`'s
`tokenize='trigram'` cannot work against the system SQLite at any API level. See
`.claude/rules/android-sqlite-bundling.md` for the full rationale and exit criteria.
`busy_timeout`/`foreign_keys` are set from `AndroidSqliteDriver.Callback.onConfigure`; note that
`PRAGMA busy_timeout=N` returns the new value as a result row, so it must go through
`SupportSQLiteDatabase.query`, not `execSQL` (which requery rejects for statements returning rows).

### FtsManager / FtsSearch

Manages `articles_fts` (FTS5 trigram, `content='articles'`) via raw SQL. Not included in the SQLDelight schema. `FtsSearch.search()` splits terms by length: 3+-character terms run through `articles_fts MATCH` (rank-ordered), while the trigram tokenizer can't index anything shorter, so a 2-character term is applied as a `LIKE` filter instead — an extra AND clause on the MATCH-narrowed rows when at least one long term is present, or (when every term is that short) a standalone `LIKE` scan over `articles` ordered by `published_at DESC` and capped at `SEARCH_FALLBACK_RESULT_LIMIT` (no FTS rank exists to sort by). Highlight markup for both paths is produced in Kotlin (`markTerms`), not via FTS5's `highlight()`, so short LIKE-matched terms get marked consistently with FTS-matched ones. See the `articles_fts` section in [db-schema.md](db-schema.md) for the exact term-length thresholds.
- **Never DROP the live DB's `articles_fts`** — it never leaves the device: transport files are built
  from the synced tables only (`DeltaExporter`), so nothing needs dropping and concurrent searches never hit `no such table`.
- **Hot paths** (feed refresh, sync merge) incrementally index new rows via
  `FtsManager.indexMissing()` — never a full `'rebuild'`, which is O(all indexed text) and would
  block/zero-out concurrent searches.
- **Healing.** The whole index is only rebuilt in the rare healing pass: a once-per-24h idle pass
  (`maybeRebuildFtsIndex` in commonMain's `domain/StartupMaintenanceTasks.kt`, gated on
  `lastFtsRebuiltAt` + `ActivityCenter` idle, called from both desktop's `StartupTasks.kt` and
  Android's startup path), which re-indexes content that incremental indexing left stale.
- **Startup.** Desktop creates the table (`FtsManager.createTable()`) before its window opens and
  backfills any missing rows in the background; Android calls the cheaper `ensureIndexedIfTableAbsent()` instead on
  every process start (see db-schema.md's `articles_fts` section for why). The Apple SDK creates the table in
  `KeryxSdk.start` and backfills it from `prepareSearchIndex()`, so the table does not depend on the scene
  becoming active.
- **Concurrency.** `busy_timeout` (set in `DatabaseDriverFactory`) lets a search wait out, rather
  than error on, the brief write lock of an incremental insert or a rebuild.

### NetworkConditionMonitor (expect / actual)

`platform/NetworkConditionMonitor.kt` declares an interface — `condition: Flow<NetworkCondition>`
(`core/NetworkCondition(metered, dataSaver)`, the current value first, then every change) and
`supported: Boolean` — plus `expect fun platformNetworkConditionMonitor()`, which `sharedModule`
registers as a singleton. An interface rather than an `expect class` so tests can substitute
`:testing`'s `FakeNetworkConditionMonitor`. The actuals:

- **Android** (`androidMain`): `ConnectivityManager` through `AndroidAppContext`. The initial value
  is read synchronously from `activeNetwork`'s capabilities, so a `WorkManager` wakeup never acts on
  a placeholder; `registerDefaultNetworkCallback` and the runtime-registered
  `ACTION_RESTRICT_BACKGROUND_CHANGED` receiver follow later changes. Needs `ACCESS_NETWORK_STATE`.
- **iOS** (`iosMain`): `nw_path_monitor` (`isExpensive` / `isConstrained`); nothing is emitted until
  the first path update.
- **desktop / macOS** (`desktopMain`, `macosMain`): `UnrestrictedNetworkConditionMonitor` — always
  unrestricted, `supported = false`.

Its only consumer is `domain/NetworkUsagePolicy`, wired into `SyncRepository` and
`RefreshCycleRunner` in `SharedModule` (and `CloudSyncController.meteredSettingSupported` reads
`supported`); see "Network Gate" in [sync-architecture.md](sync-architecture.md).

On Android and iOS the Cloud Sync settings tab shows "Automatic sync over mobile data" — a three-way
choice ("Never" / "Changes only" / "Always", a `SegmentedControl` in Compose and a `Picker` in SwiftUI, with both
explanations always shown so the choice never changes the layout, and each segment announced with the setting's
heading through `SegmentedControl`'s `label`) — whether or not a provider is connected, since it is a device-local setting
that can be chosen before connecting. While `SyncRepository.syncDeferredForNetwork` is up, the connected provider's row
says the sync is paused to save data and will run on an unrestricted network; it does not say which
restriction applies, since it may be a metered network, a bulk transfer the "Changes only" setting holds
back, or Data Saver / Low Data Mode, which no setting overrides.

### DatabaseMerger (expect / actual) — Key to Sync Merge

ATTACH DATABASE merge runs through `platform/DatabaseMerger`, NOT the SQLDelight driver. The desktop driver runs each statement on any of several kept connections, so an `ATTACH` on one call may be invisible to the merge statements on the next. `DatabaseMerger` does the whole attach → version check → merge → detach on a single dedicated JDBC connection.

It has two entry points with one implementation per `actual`: `mergeTransport` for a delta-sync transport file
(checked against `TransportSchema` — its version, its migrations through `TransportFiles.prepareForMerge`, and
`TransportFiles.schemaMatches` for the classification's schema check; `KeryxDatabase.Schema.migrate` never runs on it)
and `merge` for a pre-delta database (migrated with `KeryxDatabase.Schema.migrate`, checked against `MergeSchema`).

Only the SQLite-driver conversation is platform-specific. The decision *policy* lives in
`commonMain`: `domain/MergeFailureClassifier` (a pure function of the failure category and the
evidence each category needs → `CloudDataIncompatibleException?`; the inputs and the checks each
`actual` runs to gather them are in "Merge Failure Classification" in
[sync-architecture.md](sync-architecture.md)) and `domain/MergeSchema`
(the expected tables/columns per schema version, plain data). The desktop `actual` only walks the
cause chain for an `org.sqlite.SQLiteException`, reduces `resultCode.code and 0xFF` to a
`SqliteFailureCategory`, logs the verdict, and runs `PRAGMA table_info` for `validateSchema` against
`MergeSchema.EXPECTED_SCHEMAS`. The Android `actual` supplies the same category by a different
route — its `android.database.sqlite.SQLiteException` exposes no numeric result code (unlike the
JDBC driver desktop reads), so it switches on the thrown exception's own subclass instead
(`SQLiteConstraintException` → `CONSTRAINT`, `SQLiteDatabaseCorruptException` → `CORRUPT`, a handful
of other named subclasses → `OTHER`, a plain `SQLiteException` → `STATEMENT_ERROR`, matching the
ambiguity `validateSchema` exists to resolve) — and otherwise does the same attach → version check
→ merge → detach sequence on a dedicated `io.requery.android.database.sqlite.SQLiteDatabase`
connection, opened with `NoOpDatabaseErrorHandler` rather than the library's default (which deletes
a database file it judges corrupt — confirmed by disassembling the bundled AAR; see
`platform/AndroidSqliteSupport.kt`).

The same "policy in commonMain, connection in the actual" split applies to `DeltaExporter`, which
builds the deltas this device sends (and `BaseExporter`, the segments and directory of a base): `domain/DeltaExportSql` (plain data, like `MergeSql`)
holds every statement a delta or a first base's snapshot runs, so every platform runs the same statements in the same order. Only the connection differs, supplied
by the `TransportConnections` `expect` (JDBC, requery's bundled SQLite, `RawSqliteConnection`).
Android's `android_metadata` table, which requery creates on any writable connection, is dropped from
every transport file by `DeltaExportSql.platformCleanupStatements` rather than special-cased per platform.

### CloudSession / SyncRepository

`CloudSession` provides the current `CloudStorage` (Dropbox / OneDrive / Google Drive / Nextcloud on
desktop; the same four on Android and Apple, with Google Drive present only where Play services is on
Android and only where its client id is configured on Apple) and handles
automatic access-token refresh — except for Android's Google Drive, whose tokens belong to Play
services rather than to this app, so its provider supplies them itself via
its `CloudSession.CredentialLifecycle.PlatformOwned` lifecycle and nothing is ever refreshed. See
sync-architecture.md's "Google Drive on Android". Each provider's `CloudSession.CredentialLifecycle` is
one of three. `OAuth` refreshes an expired access token with the stored refresh token and revokes the
access token on disconnect. `PlatformOwned` asks the platform for a fresh access token on every request,
refreshes nothing, and on disconnect asks the platform to end its grant without needing the stored credentials (best-effort: it can fail, or have no token to revoke). `Static` (Nextcloud) hands out never-expiring credentials (an app password) as stored and
calls the provider's own revoke on disconnect. `CloudSession.serverUrlOf` reads the server an
app-password provider is connected to, which a Nextcloud reconnect offers again. See "Credential lifecycles" in
sync-architecture.md. `SyncRepository` owns scheduling, the gates and the
user-facing state, along with debouncing (`SyncScheduler`), and runs the flow itself through `DeltaSync`:
read the pointer → list → receive (merge each delta and base with `DatabaseMerger`, then recompute pending
`search_text` and index new articles with `indexMissing`) → send (`DeltaExporter` writes the
outbox into deltas, `BodyUploader` large article bodies into body files) → fetch missing article bodies (`BodyFetcher`) → fold and collect garbage — see "Sync Flow" in
sync-architecture.md. Transport files carry the synced tables only, so the live DB's FTS is untouched. `SyncRepository`'s `localDbPath`
defaults to `platform/DatabaseFile.kt`'s `databaseFilePath()`, the single `expect` function that
resolves the live DB's real path per platform (see `db-schema.md`).

### In-App Update

`domain/UpdateRepository` is the same kind of app-lifetime, Koin-`single` orchestrator as
`SyncRepository` above — a `StateFlow<UpdateState>` the UI surfaces that show the update's state
(Updates tab, tray) read, so a closed settings dialog doesn't cancel an in-flight download. The
notification center does not read this state: `UpdateRepository` posts only selected notices to
`NotificationCenter` (see "In-App Update" in `background-update.md`). It composes three seams:
`domain/UpdateChecker` (candidate selection and version-comparison policy only — the GitHub
Releases HTTP request and JSON parsing live in `data/remote/ReleaseFeedSource`, which
`UpdateChecker` builds internally from the same constructor params rather than taking one as a
dependency, so its own constructor — used directly by a large number of tests — didn't have to
change shape for what's an internal layering detail), `data/remote/UpdateDownloader`
(manual redirect-following + host allowlist + digest verification, the same "no shared-client
plugin, roll it by hand" shape `FeedFetcher` already uses for its own redirect handling), and
`domain/UpdateInstaller` (new `expect`-like interface — its own implementations live in
`platform/update/`, not alongside it — bound via `platformModule` exactly like
`OsNotificationSink` — a `single<UpdateInstaller>` per platform, fakeable in tests). Two pure
`domain/` functions decide *what* to do without touching the network or filesystem, so both are
plain `commonTest` targets: `UpdateAsset.kt`'s `selectUpdateAsset` (which release asset, given
`platform/InstallLocation.kt`'s `detectInstallLocation()`) and `UpdateInstallPolicy.kt`'s
`updatePlan` (what to do with it — self-replace, hand off to the OS installer, or fall back to the
release page). `UpdateInstaller.canInstall(plan)` is deliberately *not* pure — it's the one place a
platform `actual` gets to say "not right now" for a reason `updatePlan` itself has no way to know
(Android's runtime install-consent state, most notably); `UpdateInstallPolicy.kt`'s
`canInstallAndroidApkUpdate` still pulls the *decision* itself out as a pure function of one
boolean, so it's covered by `commonTest` despite `androidMain` having no JVM-testable unit-test
source set (see `testing.md`). `platform/ScrollIndicatorGeometry.kt`'s pure functions follow the
same shape for the same reason: the Android scroll indicator's thumb-fraction arithmetic is pure.
They live in `commonMain` and are covered by `commonTest` even though nothing on desktop ever calls
them.

Another pure function sits alongside `selectUpdateAsset` and `updatePlan` above but deliberately
outside `domain/`: `ui/settings/ReleaseNotesText.kt`'s `plainTextReleaseNotes` (Markdown-to-plain-text for the Updates
tab's read-only summary) is UI-layer presentation formatting, not update policy — the same
reasoning that keeps `:shared`'s `presentation/Formatting.kt` (`formatTimestamp`) and `ui/i18n/ErrorMessages.kt` out
of `domain/` too, and its sole caller (`ui/settings/UpdatesTab.kt`).

The desktop and Android `UpdateInstaller` actuals share no code at all — desktop
(`platform/update/DesktopUpdateInstaller.kt`) extracts a ZIP via
`platform/update/ArchiveExtractor.kt` (`ditto` on macOS, whose signed bundle seals its own symlinks;
`platform/ZipExtractor.kt` — `jvmCommonMain`, shared with Android exactly like `Gzip` —
everywhere else, see [background-update.md](background-update.md)), stages it next to the current
install, and hands off to a detached helper script (`platform/update/UpdateScriptWriter.kt`, pure
string templates — tested by asserting their text directly, never by running one) via
`platform/update/DetachedProcess.kt`'s `ProcessLauncher` seam (mirroring
`data/cloud/SecurityCliTokenStorage.kt`'s `CommandRunner`/`RealCommandRunner` split). `main.kt`
exits the whole app only on `UpdateRepository.installLaunched`, the signal emitted once that
hand-off has actually returned `Launched` — never on `UpdateState.Installing`, which is set while
the installer is still extracting; Android (`platform/update/AndroidUpdateInstaller.kt`) streams the
downloaded APK into a `PackageInstaller` session instead. See "In-App Update" in
`background-update.md` for the full behavioral flow (state machine, per-platform install steps,
presentation) and `SECURITY.md` for the integrity-verification trust model.

### Provider / DI (Koin)

`appModule` (`commonMain`) registers repositories, services, and ViewModels — used by both desktop and Android.
Each platform has its own `platformModule`: desktop's registers HttpClient, TokenStorage, CloudSession,
CloudConnectFlow, `OsNotificationSink`, and `UpdateInstaller`; Android's registers the Android-specific
equivalents (OkHttp-backed HttpClient, `KeystoreTokenStorage`, a `CloudSession` carrying Dropbox, OneDrive and
Nextcloud plus — only where Play services is available — Google Drive, etc. — see "Android" sections above).
Every platform's `platformModule` hands `cloudSessionSingles` its own `LoginPageLauncher` for Nextcloud: desktop's
opens the browser and brings the main window back to the front afterwards (`activationRequests`, collected in `main.kt`),
Android's opens a Custom Tab and brings the app's task back over it (`bringAppTaskToFront`), and the Apple app's
wraps the `openLoginPage` / `closeLoginPage` closures Swift passes to `KeryxSdk.start` (an
`ASWebAuthenticationSession` with no callback scheme).
ViewModels are registered as app-scope `single` and obtained via `koinInject()`.

### Article Reader (native WebView)

`ui/home/ArticleDetailPane.kt`'s reader renders article HTML through a native WebView (`ui/home/ArticleWebView.kt`)
(`io.github.kdroidfilter.webview`, a heavyweight AWT `SwingPanel` wrapping a real OS browser view —
Edge WebView2 on Windows, WebKit on macOS, WebKitGTK on Linux), not a Compose-drawn texture. It is
composed unconditionally for the pane's lifetime — never behind an `if` — because Compose Desktop's
`SwingInteropContainer` revalidates and repaints the *whole window* whenever a heavyweight
component is added, removed, or moved, not just this pane. Consequently, states that have no article to render — "no article
selected" and "no content" — are rendered as HTML *inside* the same WebView rather than as Compose
`Text`, via `presentation/article/ArticleWebViewHtml.kt` (`:shared`)'s `articlePlaceholderHtml`/`articleNoContentHtml`
(sharing one `<style>` block with the real-article `wrapArticleHtml` builder, so every state paints
the same theme colors). That shared `<style>` block also declares a single `color-scheme` (`dark` or
`light`, derived from `ArticleHtmlTheme.surface`'s own luminance via `ArticleHtmlTheme.isDark` rather
than from `themeMode` directly, since the reader has no access to `resolveDarkTheme`'s inputs) —
never `light dark` — so the browser paints its own form controls and scrollbar to match the app's
theme instead of following the OS setting independently. No `::-webkit-scrollbar` (or
`scrollbar-width`/`scrollbar-color`) rule is defined: on an engine that draws an overlay scrollbar
in the first place (Android's WebView, WebKit on macOS/Linux), any one of those switches it off and
onto a classic, layout-consuming one instead, narrowing the article body — see the `ui-guidelines`
skill's "Scroll indicators". (Windows' WebView2 already renders a classic scrollbar by default, so
the rule has nothing to switch off there, but is kept the same across all four engines rather than
carved out as a per-platform exception.) The toolbar above the reader is likewise always present,
with actions disabled rather than hidden when nothing is selected. It also shows the selected
article's feed name and favicon (`FeedAvatar`) when one is selected, swapped in for the empty title
slot via `KeryxPaneTopBar`'s `titleContent` — so the toolbar's Compose structure does change between
states, but its *measured height* does not: the always-present row of `TooltipIconButton` actions is
what actually pins it, keeping the reader's own measured bounds identical across states regardless
of which title-slot content is composed. (The native iOS reader's toolbar omits the feed name —
it would truncate beside the four actions on a phone — and the name leads the byline in the
article's own header instead, via `articleMetaText`'s `feedName`, behind the feed's favicon (`wrapArticleHtml`'s `metaIconUrl` — an `<img>` the WebView loads itself, dropped on failure); each pager page resolves it from
its own row's `feed_id`, so a neighbour in All Feeds names its own feed. macOS keeps the toolbar
name. Compose follows the same platform split: on a touch-primary platform (Android) the toolbar's
title slot stays empty and `ArticleDetailPaneContent` names the feed in the byline instead, each
page looking its feed up by `feed_id` in a map built from `HomeViewModel.structuralFeeds` — keyed
by the resolved name and favicon, so an unrelated feeds emission never rebuilds a page's document;
desktop keeps the toolbar name.)

**`color-scheme` alone is not enough on Android.** `android.webkit.WebView`'s default style,
`Widget.WebView`, sets `scrollbars="horizontal|vertical"`, so its root-frame scrollbar is drawn by
the Android **View framework**, not by the rendering engine — no CSS, including `color-scheme`,
reaches it. Its thumb is the platform's own drawable, tinted `?attr/colorControlNormal` resolved
against the hosting Activity's theme, `:androidApp`'s `Theme.Keryx` — a platform
`Theme.Material.Light.NoActionBar`, or `Theme.Material.NoActionBar` when the *OS* is in dark mode
(`values-night/`, which exists so a cold start doesn't flash a white window) — while the app's own
light/dark setting is independent of the OS. Left alone, the thumb stays a light-theme dark grey over a dark reader background — all but
invisible. `platform/NativeWebViewScrollbar.kt`'s `setNativeWebViewScrollbarColor` fixes this
directly: on Android (API 29+ only — `setVerticalScrollbarThumbDrawable`/
`setHorizontalScrollbarThumbDrawable` have no public equivalent below it) it replaces both the
vertical and horizontal thumb drawable with a solid shape colored `MaterialTheme.colorScheme.outline`
— the same role `platform/ScrollIndicatorOverlay.kt` uses for the article list's own indicator — so
it tracks the in-app theme (and Material You's dynamic palette) the same way the CSS does for
everything else in the document. `ArticleWebView` re-applies it in a `LaunchedEffect` keyed on the
color, so a theme change while an article is already open still repaints it. The desktop `actual` is
a no-op: WebView2/WebKit/WebKitGTK already paint their own scrollbar from `color-scheme`, so nothing
else is needed there.

**`color-scheme` alone is not enough on iOS either.** The iOS reader's `WKWebView` is transparent
(`isOpaque = false`, so the reader's own background shows through until the first document paints),
and WebKit then no longer derives the scroll indicator's style from the page, leaving a dark
indicator over the dark reader. `ArticleWebView.updateUIView` therefore sets
`scrollView.indicatorStyle` from the in-app theme on every update (`ReaderScrollIndicator` decides
which: a light indicator for a dark theme, a dark one for a light theme), so a theme change while an
article is open — and a page the swipe pager reaches — is covered. macOS needs nothing: its
`WKWebView` draws its scroller from the window's appearance and `color-scheme`.

**The feed body is third-party content, and the document is built to survive it.** A body is
embedded raw (so its rich markup renders) beneath a `<base href>` at the article's own origin,
which also lets it reach the source site's own stylesheets — either a `<link rel="stylesheet">` it
carries, or one its own script appends to `<head>`. Such a sheet arrives a beat after the first
paint and, being later in the cascade, would otherwise win over the shared `<style>` block and
restyle the reader around the article (padding, title color, font scale). `articleDocument` therefore emits
`<meta http-equiv="Content-Security-Policy" content="style-src 'unsafe-inline'">`: naming no URL
source for `style-src` means no external stylesheet is ever fetched, while `'unsafe-inline'` keeps
the app's own `<style>` block and the body's `style=""` attributes working. No `script-src` and no
`default-src` are declared, deliberately — the body's scripts, and the SNS embeds that need them
(see the link-interception note above), keep running. Every declaration in the reader's own
*chrome* rules additionally carries `!important`, hardening it against a lower-specificity
override — an engine that ignores a meta CSP, or the ordinary inline `<style>` the body carries
(which `'unsafe-inline'` still admits). That is hardening, not isolation, and it covers only the
declarations actually listed: a property none of them marks `!important` goes straight through
(a body-supplied `.article-title { display: none !important }` hides the title outright), and an
equally-or-more-specific `!important` rule of the body's own wins on document order, since the
body follows the `<style>` block. Containing the body outright would take sanitization or a
separate rendering boundary — see "What a real fix would need" in
[known-issues.md](known-issues.md). The limit to chrome is itself deliberate: the content-facing
rules (`a`, `img`/`video`/`iframe`, `table`, `td`/`th`) stay plain, so a feed author's own
`style=""` can still override them.

`ArticleWebView` also sets `webSettings.desktopWebSettings.dataDirectory` explicitly, to
`AppDirs.cacheDir()` plus a `webview` subdirectory, applied identically on all three desktop
platforms (no OS branch). Left at its `null` default, WebView2 tries to create its data folder next
to the host executable, which fails with Access Denied whenever that location isn't user-writable
(an uncaught exception from the failed creation also left the library's creation-retry timer
running forever, which was the cause of an
app-wide freeze on click).

**A pushed document is pushed as soon as the view is ready, and checked until it is on screen.**
That push is the only load of a document: the library's state is created with no content of its own
(`newReaderWebViewState`, `WebContent.NavigatorOnly`), since the library loads whatever that content
holds, and handing it the HTML as well started a second, untagged load of every document that
cancelled the first one's subresource fetches and, landing last, made the check below load it once
more. The view is ready (`platform/ReaderWebViewReadiness.kt`'s `isReaderWebViewReady`) once the
library's poll has seen the native view report ready on desktop (past `Initializing`), and as soon as
the library has created its `android.webkit.WebView` on Android, whose loading state leaves
`Initializing` only when a page starts loading. `shouldLoadArticleHtml` pushes a new document
whenever the view is ready, without waiting for `Finished`: while the article on screen keeps starting navigations of its own (its script
setting `location`), the native view stays loading and a guard that waited for `Finished` never
pushed the next document at all. Such a navigation also drops a document load still in flight, and
the library reports nothing about it — the loading flag stays set and the URL is `about:blank`
either way — so `ArticleWebView` tags each document with a `<meta name="keryx-document">` carrying
a marker unique to that push (`readerDocumentMarker`, not a hash of the HTML, which could collide
with the document still on screen) and, every second after a push, reads that tag back from the page; a document
not yet on screen is pushed again, up to `:shared`'s `READER_DOCUMENT_RELOAD_LIMIT` times
(`presentation/article/ReaderDocumentLoad.kt`, the rule the SwiftUI reader follows too). Measured on
desktop with an article whose script sets `location` every millisecond: the previous article stayed
on screen under the new selection in 4 of 150 quick switches before, 0 after.

**Reader loading indicator.** Both readers show an indeterminate indicator while the document they asked
for has not parsed yet (external-spec §9, "Reader loading feedback"). The rule is `:shared`'s
`presentation/article/ReaderLoadingIndicator.kt`: visible only while the current document is unparsed
— `document.readyState` past `"loading"`, i.e. `DOMContentLoaded`, not the load event, so images still
loading do not keep it up — and at least `READER_LOADING_INDICATOR_DELAY_MS` (300 ms) after its load
started, so a fast load never flashes it. Latest wins: each new document gets a token, and a "parsed"
signal is accepted only under the current one, so a late signal about the previous document can never
hide the bar for the next. A document the reader gives up on (its reload budget spent, or WebContent
dying again) is abandoned, which hides the bar too.
- **A body still on its way keeps the indicator up.** A document shown while its article's body has not
  loaded yet — the header alone over an empty body (Compose's readers and the macOS reader, for
  `ReaderContent.Header` and a pager page whose body is not held yet), or, in the iOS pager, no document
  at all (the page shows only the reader's background) — does not end the wait by parsing: the indicator
  tracks whether the current document has parsed and whether it still waits for its body separately, and
  shows while either holds, after the same delay. The body's own document, requested for the same
  article, takes over the load's start time (`documentRequested`'s `articleId` / `bodyPending`), so the
  delay is not started over when the body lands. The wait ends — and the bar goes once the document has
  parsed — as soon as the body is known not to come: the selection's lookup failed
  (`ReaderContent.Header.bodyPending` false, from `HomeViewModel`'s failed-lookup id, cleared when the
  article is chosen again), or a pager page's held-copy lookup failed or found no visible row
  (`ArticleContentCache.unavailable`, published as `HomeViewModel.articleContentsUnavailable`; an article
  leaves it as soon as its page's body is requested again, so the page waits for that new lookup). Both
  pagers decide a page's wait with `:shared`'s `readerPageBodyPending` (`presentation/home/ReaderPaging.kt`),
  pending from the page's first frame until its body is there or the lookup it follows ended without it.
  The selected page follows the selection's own lookup alone, so an earlier held-copy failure of the same
  article does not end its wait while the selection's lookup is still running; the held-copy
  `unavailable` stops only the other pages. (A selection whose lookup finds no visible row moves the
  cursor back, so its page is no longer selected and follows its held copy again.)
  When only the wait changes, with the document unchanged, the reader tells the indicator through
  `bodyPendingChanged` (to true when the article is chosen again after a failed lookup: the delay then
  starts over); a signal under an older token is ignored. In Compose, `ReaderWebViewHost` does so only
  for a document already pushed (a later push reads the latest value itself), and
  `trackReaderDocumentParse` keeps the reveal scheduled past the parse while the body is pending. In
  SwiftUI, `ArticleWebView.Coordinator` counts an iOS page without a document as a load
  (`awaitBody`) and abandons it once its body is known not to come — no document will be parsed then —
  while a page that keeps its built article after its held copy was dropped shows no indicator over it.
- **Compose (desktop, Android).** `ArticleWebView` polls the page every
  `READER_DOCUMENT_PARSE_POLL_MS` (100 ms) with `READER_DOCUMENT_STATE_PROBE` — the push's marker (the
  same `<meta name="keryx-document">` the load check reads) and `readyState` — only until its document
  has parsed (`trackReaderDocumentParse`); an answer counts only when the marker is the current push's.
  The pane draws the bar (`ui/home/ReaderLoadingBar.kt`, an M3 `LinearProgressIndicator`) over the
  bottom edge of the reader's toolbar, inside the toolbar's bounds: the desktop reader is a heavyweight
  `SwingPanel` that Compose cannot draw over, and a slot of its own would move the reader. The reader
  web view reports its visibility through `LocalReaderLoadingReport`, and only while it is the page on
  screen (`active`), so in the narrow layout's carousel a neighbour still loading never shows the bar;
  a report is owned, so a page leaving the screen cannot clear the report of the page that replaced
  it. The Linux arm64 fallback (`ArticleContentView`) reports nothing and shows no bar.
- **SwiftUI (macOS, iOS).** A `WKUserScript` at document start, in the same content world as the
  reader's other scripts, posts a message on `DOMContentLoaded` (at once if the document is already
  past `loading`) to a handler held through a weak proxy and removed when the view is torn down. That
  script runs in every document the view shows, the previous article's included, so
  `ReaderLoadingProgress` (`appleApp/Keryx/Home/`) accepts a message only after the current load's own
  navigation has committed, and closes that gate again on every load (a retry included); the
  navigation's `didFinish` is a fallback for a page that keeps `DOMContentLoaded` from reaching the
  listener. `ReaderPageView` lays a `ProgressView` over its page — on macOS a linear one along the top
  edge, on iOS the circular spinner near the top centre, just below the toolbar, since iOS's
  indeterminate linear `ProgressView` does not animate (it draws a static, faint track) — so in the iOS
  pager each page shows its own state and only the page on screen is seen.

**The article's header is shown before its body.** A feed body can hold the engine's first paint
back — a blocking `<script src>` at its top keeps WebKit from painting anything, the reader's own
title included, until the script has run (measured on the iOS Simulator: an 8 s script left the reader
blank for all 8 s; Chromium on Android painted the header within about 0.5 s regardless). So when a
reader web view switches to **another article** whose document has a body, it first loads that
article's header alone — title, byline and date over an empty body, the same document the reader shows
while a body is still loading (on Compose with a tiny script of the app's own added, below) — and
loads the article's own document once the header has **painted**. The header has no feed content, so it paints within a
few frames, and WebKit keeps that paint on screen while the next document holds its own first paint
back (paint holding across navigations; on the iOS Simulator the header stayed up for the whole 8 s
until the body replaced it). Waiting for the header's paint rather than its parse is what makes this
work: loaded as soon as the header had parsed, the article's document replaced it before WebKit had
ever painted it, and the reader stayed blank as before. "Painted" is `DOMContentLoaded` followed by
two animation frames — a callback of the first frame runs before that frame is painted, one of the
second once it has been — defined once in `:shared` as `readerAfterPaintScript`
(`presentation/article/ArticleWebViewHtml.kt`). The decision is `:shared`'s
`presentation/article/ReaderHeaderBeforeBody.kt` (`readerShowsHeaderBeforeBody`, used by both UIs
through `ReaderHeaderBeforeBody`): only for a document of a different article than the one the view
was last given (a view with nothing loaded counts as different — it is blank), only when that document
has a body, and only for a view that is on screen. A re-render of the same article (a theme or font
change, its full document replacing its own header, a reload after the content process died) loads
directly, as do the placeholder and the "no content" notice, which paint at once anyway.
- **Latest wins, and the document is never left unloaded.** Each header stage has a token; a newer
  document retires it, so a header that paints after another article was selected never loads the
  previous article's document, and a token is accepted once, so the document loads once whichever end
  comes first. The stage ends when the header has painted, or when the reader stops waiting for it:
  `READER_HEADER_PAINT_TIMEOUT_MS` (2 s) without a paint, the header's load given up on (its reload
  budget spent), its load failing, or the content process dying — each of which loads the document at
  once. The header's parse, and its load finishing, do not end the stage: neither means it has been
  painted.
- **A view out of sight loads its document directly.** Engines run no animation frame for a view
  nobody can see, so a header loaded there would never report its paint, and the stage would only
  hold the document back for the whole timeout — eating into the head start a neighbour is preloaded
  for, without anyone seeing the header. `readerShowsHeaderBeforeBody` therefore takes whether the view
  is on screen: the Compose reader passes its `active` flag (false for a carousel neighbour), the
  SwiftUI reader whether the web view is in a window (`webView.window != nil` — an iOS pager page kept
  or built off screen is not). The article is still recorded as the one the view was given, so when
  that neighbour comes on screen with the same article nothing is loaded again. A view that leaves the
  screen during a stage — or a window hidden meanwhile — gets no paint, and the timeout ends its stage.
- **A carousel neighbour waits for the page on screen (Android).** The page on screen pushes its document
  only once its header has painted, so a neighbour pushing at once would start its requests first, and
  when both load the same script URL the engine makes the later request wait for the earlier one: the
  article the user opened would wait for its neighbour's download. So within the narrow layout's
  carousel a neighbour given an article with a body, while the page on screen has not yet pushed its own
  document for the current selection, pushes that article's header alone and holds its document until
  then — or until it comes on screen itself, or `READER_NEIGHBOUR_HOLD_TIMEOUT_MS` (3 s, longer than the
  header stage, so a header that never paints still goes first) has passed. The cost: right after an
  article is opened, its neighbours start loading a little later, and one swiped to meanwhile shows its
  header before its body. Requests a neighbour started before the selection changed are not held back,
  and neither is a document going back to a reading position (`ReaderScrollRestoration.hasPositionFor`:
  a reload after the renderer died, a restore after the process died) — loading late, it could still be
  loading when swiped to, and the first touch there ends the restore. A kept page loading its article again
  in that window with no position to go back to (its renderer rebuilt while at the top) holds like a new
  preload, since its requests would compete the same way; once the page on screen has pushed, the
  selection stays settled, so a later re-render (a theme or text-size change) never holds.
- **The loading indicator covers the document, not the header.** Its delay starts when the header is
  loaded, and only the document's own parse hides it; nothing of the header's does.
- **The scroll position belongs to the document.** `ReaderScrollRestoration` is told about the
  document when the document itself is loaded, never at its header, so a position restored after the
  process was killed is offered to the document and the header's own finish cannot spend it.
- **Compose (desktop, Android).** `ReaderDocument` carries `articleId` and `headerHtml` (built by
  `readerDocument` only for a document with a body), and `ReaderDocumentPusher`
  (`ui/home/ReaderHeaderPush.kt`) pushes the header and then the document, each a push of its own with
  its own marker, so `verifyReaderDocument` checks each one. The header document is built by
  `:shared`'s `wrapArticleHeaderHtml`, whose inline script (`readerAfterPaintScript`) sets
  `READER_PAINTED_ATTRIBUTE` (`data-keryx-painted`) on `<html>` once it has painted — the reader's CSP
  restricts styles only, so the app's own inline script runs. `awaitReaderHeaderPaint` polls the
  header's marker and that attribute (`READER_DOCUMENT_PAINT_PROBE`, `isReaderDocumentPainted`) like
  `trackReaderDocumentParse` polls `readyState`, bounded by the timeout, and keeps revealing the
  indicator meanwhile; an answer carrying another push's marker never counts, and the pusher accepts
  the stage's end only for the current token. `verifyReaderDocument` giving up on the header pushes the
  document too. The scroll restore first checks, with the key probe, that the page on screen carries the document's
  marker, since a header can report `Finished` after the document was pushed. `ReaderHeaderBeforeBody`
  is held outside the renderer key, so a WebView rebuilt after its renderer died reloads the same
  article's document directly. The Android carousel's slots follow the same rule as the single reader:
  the decision lives in each slot's own web view, and a slot that is not the active one is out of
  sight, so it goes through no header stage; only the active slot switching to another article does.
  The neighbour's hold is `ReaderOnScreenSettlement` (`ui/home/ReaderNeighbourHold.kt`): the carousel
  makes one per selection and hands it to its slots, the page on screen settles it once the document it
  last pushed is the one it is given and no body is pending (`readerOnScreenSettled`), and a held slot
  waits in `awaitReaderNeighbourRelease`, which calls `ReaderDocumentPusher.release` right where it sees
  the condition hold, with no suspension in between, so a selection changed meanwhile cannot slip in
  unseen. A new selection's
  settlement reaches the slots in the same composition that changes the selection, so no slot reads an
  earlier one's, and every request retires the previous hold's token. The Linux arm64 fallback (`ArticleContentView`) draws with Compose and is
  unaffected.
- **SwiftUI (macOS, iOS).** `ReaderDocument` carries `articleId` and `headerHtml`, and
  `ArticleWebView.Coordinator.show` loads the header and then the document through the same `load` that
  `ReaderNavigationGate`, `ReaderDocumentLoad` and the WebContent-process recovery already govern.
  `parseReporter`, the user script that reports every document's parse to the indicator, also posts a
  "painted" message (`readerAfterPaintScript` again, run in the reader's own content world, so the
  page's scripts cannot post it). `ReaderHeaderStage` (`appleApp/Keryx/Home/`) ends the stage on that
  message only after the header's own navigation has committed, as `ReaderLoadingProgress` does for the
  document's parse, so a paint the previous document reports never counts, and a new document retires
  the stage's token, so a paint arriving for a header no longer current loads nothing. The header's
  parse and its `didFinish` do not end the stage, and its timeout is a `Task`. A lost header load is
  retried like any document load, and once its budget is spent the document is loaded instead. When
  WebContent dies during a header stage, the stage ends and the document itself is what comes back. A
  restore runs only on the `didFinish` of the current load's own committed navigation, so a header's
  finish never applies it. On iOS each pager page is one article whose first document is its full one,
  so a page that is in a window when its body is already there goes through a header stage; a page
  built out of the window loads its document directly.

**The reading position survives Android killing the process in the background.** `ArticleWebView`
records the native view's vertical scroll position as a fraction of its scrollable height
(`platform/NativeWebViewScroll.kt`'s `observeNativeWebViewScroll`, through `android.webkit.WebView`'s
own scroll, touch, mouse-wheel and key listeners) and saves it with `rememberSaveable`, keyed by the
document it belongs to (the hash of its HTML, for the same reason the load guard compares documents
rather than article ids). After the process is restored, that position is offered to its document
the first time it loads — a document loading first (the placeholder shown while the body is still
loading) leaves the offer in place — and applied once `loadingState` is `Finished`, then re-applied
while the content grows (images arriving) for up to `READER_SCROLL_SETTLE_WINDOW_MS`, stopping at once
when the user touches, scrolls or presses a key. The rule is `:shared`'s
`presentation/article/ReaderScrollRestoration.kt`, the one the SwiftUI reader follows too;
`ui/home/ReaderScrollRestoration.kt` holds only its `Saver`, which restores a saved value of any other
shape (one from an older build) as no position at all. While TalkBack's touch exploration is on
(`isNativeWebViewScreenReaderActive`), the position is applied once when the load finishes and never
re-applied: TalkBack's own scrolling inside the page reaches none of the view's listeners, so it cannot
be told apart from the reader's, and re-applying would pull the page back from it. Within a running
app nothing changes: another document in the same view starts at the top. The desktop `actual`s are no-ops — `WryWebViewPanel` exposes no scroll position,
and the process is never killed under a live window there.

**A dead Android renderer rebuilds the reader instead of taking the app down.** Android's WebView
renderer is a separate process the OS can kill (memory pressure) or that can crash, and unless a
`WebViewClient.onRenderProcessGone` returns true for every WebView it hosted, Android kills the app
process with it. The web view library's own client (at the `composewebview` version in
`gradle/libs.versions.toml`) does not implement that callback, so `ArticleWebView` passes the library a `factory` (`platform/ReaderWebViewFactory.kt`'s
`readerWebViewFactory`) whose Android `actual` builds a `WebView` subclass that wraps whatever client
the library assigns in one delegating the library's five callbacks and adding `onRenderProcessGone`,
which reports the death and returns true. A WebView whose renderer died cannot be reused, so
`ArticleWebView` then rebuilds it under a new `key` — the HTML is loaded again and the reading position
restored through the same `ReaderScrollRestoration` as above. The renderer is shared by every reader
WebView, so each carousel slot rebuilds its own. The subclass can go once the library handles the
callback itself. Desktop's `actual` returns null, keeping the library's default factory.

**At a narrow layout the reader is a `HorizontalPager` instead** (`ui/home/ArticleDetailPane.kt`,
shared `commonMain` composable) — a horizontal drag moves to the next/previous article, and the
pages either side of the one on screen are real, mounted `WebView`s, rendered through
`ArticleWebViewCarousel` rather than the pager's own item content (see below for why).
`PaneLayout.Triple` (every
desktop window, and a wide tablet in landscape) keeps the single unconditionally-composed reader
described above; the branch between the two forms checks `readerPaging != null && selectedRow != null
&& isTouchPrimary` — all three, not `readerPaging` alone. `selectedRow != null` (`HomeViewModel.selectedArticleRow`,
current the moment a selection is made) keeps a `PaneLayout.Dual`
reader that has paging data but nothing selected yet on its HTML placeholder, rather than resting
the pager on whatever page it last happened to show; `isTouchPrimary` is checked again at this level
even though `ArticleDetailPane` (the ViewModel-facing wrapper) already only builds `readerPaging` on
a touch-primary platform — a transient pre-layout frame can resolve `PaneLayout.Single` even on
desktop (see `HomeScreen`'s own comment on `BoxWithConstraints`), and the composable that actually
decides whether the heavyweight pager mounts is where that invariant has to hold, not just the
caller above it.

`ArticleSwipeNavigation` and `ArticleReaderPaging` are the same "null means `PaneLayout.Triple`"
signal, kept as separate parameters because the first is a deliberately stable, `remember`ed
callback bundle while the second carries data that changes as articles load — `ArticleDetailPane`
wraps its own construction in `remember(pages, contents, selectedRow, loaded)` so building it does not
recompose the whole reader on every article write. The signal is `swipeNavigation`, not
`onNavigateUp` — at `PaneLayout.Dual` the reader has no back control (`onNavigateUp` is `null`) but
swipe must still work there (see "Home's adaptive pane layout" below).

**The `HorizontalPager` itself renders no `WebView` — it is composed invisibly, purely to drive
scroll physics, snapping, and settle detection** (`pagerState.currentPage` /
`currentPageOffsetFraction` / `settledPage`); its own item content is an empty `Box`.
`ArticleWebViewCarousel`, a sibling composed alongside it, is what actually shows the three pages:
a fixed set of `ARTICLE_READER_SLOT_COUNT` (3) always-alive `ArticleWebView`s, composed
unconditionally at fixed call sites — the same "compose it once, never behind an `if`" idiom used
for the `PaneLayout.Triple` reader above — and positioned by hand (a lambda-based `Modifier.offset`
reading `pagerState.currentPage`/`currentPageOffsetFraction`, read at layout time like the gesture's
own rubber band) to track wherever the invisible pager says they should sit. `slotIndex` assigns
each slot the page index sharing its residue modulo 3; since any three consecutive indices always
land on three distinct residues, the settled page and both neighbours get distinct slots, and
stepping to an adjacent page reassigns at most one of the three.

This split exists because letting the *pager's own* lazily-composed item slots host the `WebView`s
directly — as an earlier version of this code did — flickered on Android: a `LazyLayout` disposes a
page's composition (and therefore any `AndroidView`-hosted native view inside it) the instant that
page scrolls past `beyondViewportPageCount`, and recreates it from scratch when the page re-enters
range. That recreation tears down and rebuilds the real `android.webkit.WebView`, not just its
Compose content, and briefly shows nothing — confirmed on-device with frame-by-frame capture,
reproducing every time on a forward swipe (never backward, and never at the last article) because
of how Compose Foundation's own pager prefetch/disposal happens to be asymmetric between the two
directions; disabling Compose's cache-window prefetch flag (`ComposeFoundationFlags`,
`isCacheWindowForPagerEnabled`) did **not** fix it — the teardown/recreate cycle is inherent to
`LazyLayout` item disposal, not that specific prefetch strategy. `ArticleWebViewCarousel` sidesteps
the whole mechanism by keeping the `WebView`s outside any lazily-composed range in the first place.

Four things about the (now invisible) pager, and the carousel that reads its state, are
load-bearing:

- **`slotIndex`'s modulo-3 residue assignment.** This — not `beyondViewportPageCount` — is what
  makes "a swipe away and back returns you where you were" work now: the physical slot holding the
  settled page keeps holding it (just repositioned) as the user steps to a neighbour and back, since
  a 1-away step only ever reassigns the *other* slot. Its limits are the same as before (two
  articles away and back loses the position — the slot gets reassigned to whatever newly falls in
  range, reloading fresh content — as does leaving for the article list or a layout change, since
  those unmount the pane itself). Desktop, which never uses the pager, never restores a reading
  position at all. At an edge of the list one slot has no assignment and is released — Compose
  disposes a slot that emits nothing — but it only ever holds a page two or more away from the
  settled one, so nothing on screen (or one swipe from it) is torn down and no preserved reading
  position is lost.
- **`beyondViewportPageCount = 1`** on the invisible pager. The carousel's own slot assignment does
  not read this value, so it is no longer what preserves reading position — but it is kept anyway to
  minimize how much of the pager's *other* internal behavior (precomposition scheduling, the
  `LazyLayoutKeyIndexMap`-based remapping `key` relies on when the list shifts underneath) changes
  from before this split, since those are exercised by tests that predate it.
- **`userScrollEnabled = false`.** Android's `WebView` (embedded via `AndroidView`) is an ordinary
  in-tree view, but it consumes touch input on its own terms and takes no part in Compose's nested
  scroll, so the pager's own gesture handling would fight it. Instead the gesture is arbitrated the
  same way `platform/NativeMenu.android.kt`'s long-press and `ui/home/FeedListDragGestures.kt`'s
  reorder drag already are: `ui/home/ArticleSwipeNav.kt`'s `pointerInput` loop watches
  `PointerEventPass.Initial` (which reaches this ancestor before the WebView's own interop handling)
  and leaves every event unconsumed until the drag is confirmed horizontal, then drives the pager
  itself. Disabling user scroll also removes the pager's own accessibility scroll actions, which
  `articleSwipeAccessibilityActions` already replaces. It removes the platform's overscroll effect
  too, which is why the reader keeps its own rubber band (`swipeDragOffset`, a plain
  `Modifier.offset` on the pager) for a drag pointing at an end of the list.
- **`key` is the article id, not the page index.** A sync merge, a feed refresh or an "unread only"
  toggle reshuffles the backing list under the pager. `ui/home/ArticlePagerSync.kt` holds both
  directions of the selection↔page synchronization, wired together by its own `@Composable`
  `ArticleReaderPagerSync`:
  - **Settle → selection** (`settledPageSelects`) only promotes a settle to `HomeViewModel.selectArticle`
    (which is what marks the article read) when `ArticleSwipeController` itself recorded that page as
    the target of a committed swipe (`pendingSelectionPage`/`consumePendingSelection`). `PagerState`
    clamps its own current page whenever the backing list shrinks below it — a search, a sync merge
    leaving an article no longer visible (deleted and not starred), "unread only" hiding the article
    just read — with no swipe involved at all; without
    this gate that clamp would select, and therefore mark read, whatever article happened to land at
    the clamped index. It also refuses to act when nothing is selected yet, so a `PaneLayout.Dual`
    reader sitting on page 0 beside an untouched list cannot open the first article by itself.
  - **Selection → page** (`pageIndexToRestore`) follows a selection made elsewhere (the article
    list, J/K, the reader's own accessibility actions) and re-anchors the pager when the list shifts
    underneath it, standing down while `ArticleSwipeController.gestureInProgress` is `true`. That
    flag, not `PagerState.isScrollInProgress`, is what the gate is measured against: the controller
    holds it from the first confirmed drag sample through the end of the settle/turn animation,
    covering the gap — after the finger lifts but before that animation starts — where
    `isScrollInProgress` has already gone false but the swipe still owns the pager.

  Both directions compare ids rather than indexes for the same reason `key` does.

**The gesture drives the pager through a single scroll session per drag, not one `scrollBy` call
per pointer sample.** `ScrollableState` mutations go through a `MutatorMutex`, which *cancels* a
mutation already in flight rather than queueing behind it — calling `scrollBy` per sample would
silently drop the delta of every sample that arrived while the previous one's mutation was still
being cancelled, and because a pager scroll is a relative delta (unlike the absolute
`Animatable.snapTo` the pre-pager reader used), a dropped delta is lost for good and the content
drifts away from the finger. `ArticleSwipeController.onDragStart` instead opens one
`PagerState.scroll { }` session and feeds it deltas through a `Channel`, closing it only at
`onDragEnd`/`onDragCancel`; the settle/page-turn animation that follows joins that session first, so
it is never racing a still-open one. Holding the session open for the gesture's whole duration is
also what keeps `PagerState.isScrollInProgress` from going false mid-drag, which is why
`gestureInProgress` (above) has to be tracked separately rather than reusing it.

Pages are hydrated by `HomeViewModel.requestArticleContent`, which delegates to
`presentation/home/ArticleContentCache.kt` (`:shared`) — a small, independently-testable collaborator, not inline
`HomeViewModel` state — and fills `articleContents` (bounded at `ARTICLE_CONTENT_CACHE_LIMIT`,
oldest evicted first) with a plain `getArticleById` read projected down to `ArticleReaderRow`
(`domain/ArticleRepository.kt`) rather than the full `Articles` row: the full row also carries
`search_text`, a second HTML-stripped copy of the body the reader never reads. **Loading a body is
not selecting it**: `selectArticle` is the only path that marks an article read, so a neighbouring
page renders without counting as opened. The cache deliberately does *not* skip the currently
selected article — `presentation/home/ReaderPaging.kt`'s (`:shared`) `readerContents` merges the selection's own
authoritative row in ahead of the cache, but the cache still holds its own copy, which is what keeps
the page the user just swiped away from rendered (rather than blanking out and reloading) once the
selection moves on to its neighbour. `readerPages` is the equivalent fallback on the list side: if
the selected article is not in `pagerArticles` yet (that flow starts empty, being `WhileSubscribed`
rather than `Eagerly` — see below) or has just become no longer visible (deleted and not starred), the pager
renders a synthesized
one-page list built from the selection alone rather than swapping between an empty pager and a
populated one, which would tear down and rebuild the one page's `WebView`. `HomeViewModel.pagerArticles`
is `WhileSubscribed`, unlike its `Eagerly` siblings, precisely because only the reader's pager (and
therefore only a touch-primary platform, at a narrow layout) ever collects it; `ArticleContentCache`
is cleared via `HomeViewModel.clearArticleContents` when the reader leaves the composition
(`DisposableEffect` in `ArticleDetailPane`), so a long reading session does not hold every body it
ever paged past for the ViewModel's whole life.

Loading a neighbouring page's body does mean its images, embeds and scripts are fetched and
rendered before the user has swiped to it; `external-spec.md` §10 records that. What it must not
mean is that page acting as though it were on screen: `ArticleWebView`'s `active` parameter (`true`
only for the page at the pager's current position) gates two things directly on the native view,
independent of Compose's own semantics tree, since a native `WebView`'s accessibility nodes and
navigation events bypass that tree entirely —
- **Navigation.** An inactive page's `RequestInterceptor` rejects every URL, including ones the
  library reports for a script-driven `location.href` or a meta refresh (it does not distinguish
  those from a real tap). Without this, a feed's own auto-navigating or malicious content could open
  the system browser, or drive an off-screen `WebView` to an arbitrary origin in the shared profile,
  from an article the user has never opened.
- **Accessibility.** `platform/NativeWebViewAccessibility.kt`'s `setNativeWebViewImportantForAccessibility`
  sets Android's `IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS` on an inactive page's `WebView`,
  removing its whole subtree — where the article body actually lives — from a screen reader's
  linear traversal. The surrounding Compose `Box` also gets `clearAndSetSemantics {}`, but that
  alone does not reach a native view's own accessibility nodes, which is why both exist. Desktop's
  `actual` is a no-op: `PaneLayout.Triple` never mounts an inactive page. The active page's own
  container instead carries a `liveRegion = Polite` announcement of the article title, since
  disabling the pager's user scroll (above) also disables its built-in page-change announcement,
  leaving `articleSwipeAccessibilityActions`'s custom actions as the only way a screen-reader user
  can move between articles.

**Where the native web view cannot be created at all**, the reader falls back to drawing the
article with Compose. `platform/NativeWebViewSupport.kt`'s `isNativeWebViewSupported()` probes the
library's own native entry point once — the library ships one prebuilt binary per platform/
architecture pair, and a pair it has no binary for fails with an `UnsatisfiedLinkError` that,
raised from inside composition, freezes the window behind a modal error dialog. When the probe
fails, `ArticleWebView` renders `ui/article/ArticleContentView.kt` instead of the `WebView`.

That fallback takes the *same assembled document string* the web view would have received and
re-parses it with ksoup (`ui/article/ArticleContentParser.kt`), rather than taking the raw article
body: the four reader states (placeholder, "no content", header-only while the body loads, full
article) are already decided by the document builders above, so re-deriving them would duplicate
that logic and let the two readers drift. It reproduces block structure (including `<figure>`/
`<figcaption>` grouping and `<dl>`/`<dt>`/`<dd>` definition lists), inline decorations (including a
feed's own `style=""` color/size/weight/decoration — see `ui/article/InlineCss.kt` — merged the same
way an inline style wins in a real CSS cascade), and images (including `srcset`/lazy-load
attributes, and an image-only paragraph or link promoted to a real block image rather than
collapsing to nothing); content that genuinely needs a browser engine — iframes, script-driven
widgets, video — becomes a button that opens it externally. The whole body is wrapped in a
`SelectionContainer`, so its text stays selectable/copyable the way the web view's own document text
is, coexisting with the title/inline links (`LinkAnnotation.Clickable`, not a competing
`Modifier.clickable`). Note that almost none of the reader's own CSS is what has to be ported: the
document declares only five content rules, and everything else a browser contributes implicitly
(paragraph spacing, heading sizes, list markers, `pre` monospacing, blockquote indent) is what the
Compose renderer has to state outright — as plain functions of the *document's own* type scale
(`ui/article/ArticleTextStyles.kt`: UA-default heading ratios and block margins, converted through
`sp` so they still scale with the font-size setting the same way the web view's `font-size: N%`
does), deliberately **not** `MaterialTheme.typography`, since this reader is reconstructing a
browser's rendering of the article rather than this app's own UI chrome. A handful of decisions stay
the app's own rather than the UA default's, by design: the quote's vertical bar, the code block's
tinted background, and the table's row rule are all kept rather than reverted to a browser's plainer
defaults, and the table's column widths are measured from content (a custom `Layout` in
`ArticleBlockViews.kt`) rather than fixed.

None of the heavyweight-interop rules above apply on that path, because no AWT surface is created:
nothing repaints the whole window, and Compose can draw freely over the pane. The branch sits
inside the `reader` lambda, so the pane's own structure stays unconditional either way. The concrete
platform this exists for today is Linux on arm64 — see `known-issues.md` for the evidence, the
`-Dkeryx.reader.webview` override, and why moving to a backend that does ship an arm64 Linux binary
is a much larger change.

Unlike the native WebView, this fallback has no scrolling of its own to inherit from a browser
engine, so `ui/home/KeyboardNav.kt`'s shared handler drives its `LazyListState` directly: ↑/↓ move
by a fixed line amount, Space/Page Down (Shift+Space/Page Up to reverse) move by most of a
viewport, and Home/End jump straight to the article's top/bottom, matching an ordinary browser.
`ArticleContentView.kt`'s `FallbackReaderScrollHost`, a
`staticCompositionLocalOf` provided once in `HomeScreen.kt`, is what lets that handler reach the
currently active reader instance without threading a callback down through
`ArticleDetailPane`/`ArticleWebViewCarousel`/the `reader` lambda — the same pattern
`LocalSnackbarHostState` already uses for a different cross-cutting concern. None of this affects
the native WebView reader, which keeps handling its own scrolling whenever it holds real focus.

### Desktop Tray (platform branch)

`tray/KeryxTray.kt` picks one of four implementations:

| Platform | Implementation | Why |
| --- | --- | --- |
| macOS | `MacTray` (raw AWT `TrayIcon`) | Compose's `Tray()` wires the menu through `TrayIcon.setPopupMenu()`, which opens it on *any* click on macOS. |
| Linux (SNI host present) | `LinuxTray` (D-Bus StatusNotifierItem) | AWT cannot draw a transparent tray icon on X11 — see below. |
| Windows | `WindowsTray` (raw AWT `TrayIcon` + `JPopupMenu`) | `Tray()`'s menu is a `java.awt.PopupMenu`, which the JDK's Windows peer paints with overlapping labels above 100% display scaling — the same defect that moved the context menus off AWT (see "Native context menus" below). |
| Linux (no SNI host) | Compose `Tray()` | Works as-is. |

`MacTray` and `WindowsTray` both bypass `Tray()` by driving a raw `TrayIcon`, but for unrelated
reasons and with two deliberate differences. `MacTray`'s invoker frame is permanently shown and
non-focusable, because an AWT `PopupMenu` runs its own native modal loop, whereas `WindowsTray`'s is
focusable and hidden between uses, because a `JPopupMenu` only closes on an outside click if its
owning window can hold — and lose — focus. And `MacTray` positions the menu from the event's own
`xOnScreen`/`yOnScreen`, while `WindowsTray` goes through `trayMenuAnchor` and `MouseInfo` instead:
a `TrayIcon` MouseEvent carries *device* pixels on Windows but *points* on macOS, and
`Window.setLocation` wants user space on both. Both consume `newArticleNotifications` themselves,
since only Compose's `Tray()` turns a queued `TrayState` notification into a real OS one.

All four share one visibility check, `tray/TrayActionPolicy.kt`'s `trayWindowShown` (visible **and**
not minimized), for the Show/Hide label and for `main.kt`'s single menu-item handler, which hides a
shown window and otherwise goes through `activationRequests` (un-minimize, raise, focus); an icon
click hides only a shown *and focused* window (`shouldHideOnTrayAction`) and activates otherwise.
Both decisions resolve to a `TrayWindowAction` (`trayMenuToggleAction` for the Show/Hide item,
`trayIconAction` for an icon click), and `main.kt`'s `applyTrayWindowAction` is the only place that
carries one out.

**Why Linux needs SNI.** `sun.awt.X11.XTrayIconPeer.IconCanvas.paint()` fills the whole 24x24 canvas
with the component background *before* drawing the icon, and `sun.awt.X11.XSystemTrayPeer` never reads
the tray manager's `_NET_SYSTEM_TRAY_VISUAL`, so the XEmbed window has no alpha channel at all. An AWT
tray icon therefore always appears inside an opaque (white) box, whatever the PNG contains. SNI hands
the panel raw ARGB pixels instead.

Two objects are exported on a dedicated session-bus connection (`SniConnection`, `withShared(false)`,
well-known name `org.kde.StatusNotifierItem-<pid>-1`):

- `/StatusNotifierItem` — `SniStatusNotifierItem`, serving `org.kde.StatusNotifierItem`. `IconPixmap`
  carries the badged glyph as big-endian ARGB32 (`TrayPixmap.kt`) at several sizes; `ItemIsMenu = false`
  so a primary click reaches `Activate` instead of opening the menu.
- `/StatusNotifierItem/menu` — `SniDBusMenu`, serving `com.canonical.dbusmenu` (the in-app update
  entry, then a separator, then Show/Hide, then Quit — `tray/TrayMenuModel.kt`'s `MENU_UPDATE_ID`,
  `MENU_SEPARATOR_ID`, `MENU_TOGGLE_ID`, `MENU_QUIT_ID`, in that order). A label/enabled change —
  including the update entry's own `enabled` toggling — bumps a revision and emits
  `ItemsPropertiesUpdated` naming just the item(s) that changed (`changedItemProperties` in
  `TrayMenuModel.kt`) — **not** `LayoutUpdated`, since the
  menu's shape (which items exist) never changes and some clients (GNOME Shell's AppIndicator extension) never re-request
  `label`/`enabled` via `GetLayout` on their own, so a `LayoutUpdated`-only host update would leave an
  already-open menu stuck on stale labels forever. `AboutToShow` still compares the desired labels
  against what `GetLayout` last served, so a dropped signal still heals. GNOME parks the signal until
  its menu opens and then repaints without blocking the first frame, so a changed label flashes its
  previous value there for an instant — a known, unfixable-from-here artifact (`known-issues.md`),
  not a reason to reach for `LayoutUpdated` again.

The icon asset follows the same split as the branch: the outlined glyph (`tray_icon_outlined.png`) on the two
paths that composite it with real alpha at 22px or more, and the full-colour one (`tray_icon.png`) on the Windows
notification area and the Linux AWT fallback, where the icon is small, never tinted, or drawn over an opaque box.

Neither exported object holds the connection — signal emission is injected as a callback — so both are
unit-testable without a bus. Desktop notifications go through `org.freedesktop.Notifications` on the same
connection (`LinuxNotifier`), replacing the AWT balloon; note its `image-data` hint wants **RGBA**, not
the SNI pixmaps' big-endian ARGB32.

Detection happens in `main.kt` before `application {}` (bounded by a timeout so an unresponsive session
bus cannot stop startup) and yields `null` when there is no session bus or no `StatusNotifierWatcher`,
which is what selects the AWT fallback. If the watcher only appears *after* launch, Keryx stays on the
AWT path until restart; a watcher that restarts later is handled via `NameOwnerChanged`.

All of this lives in `desktopMain` rather than behind an `expect`/`actual` pair: it is reachable only
from `main.kt`, no ViewModel or Repository touches it, and a Linux panel protocol has no mobile
counterpart.

### Native context menus (platform branch)

`platform/NativeMenu.android.kt`'s `nativeContextMenu` backs the same call sites (article rows,
feed / folder / tag rows) with a long-press-triggered Material 3 `DropdownMenu` instead: a
self-contained `awaitEachGesture` loop that never consumes the initial *down* — only once the
press survives `viewConfiguration.longPressTimeoutMillis` with no up and no consumption elsewhere
(e.g. a `LazyColumn` scroll claiming the gesture) does it treat this as a long press. That
detection loop reads `PointerEventPass.Main` (descendant to ancestor) deliberately, since it needs
to observe whether a descendant has already claimed the gesture. Once confirmed, though, the
*claim* loop that follows switches to `PointerEventPass.Initial` (ancestor to descendant): this
node's own consumption then reaches every other node before it can observe the event as
unconsumed — both `ui/home/ListRowChrome.kt`'s `listRowClickable` (chained right before it, the
*more outer* node) and any plain `clickable` **nested inside** the row (a descendant — e.g. a tag
row's color dot or a folder/tag row's expand chevron — which on `Main` alone would see the event
*before* this node and fire its own tap on release). `PointerInputChange.isConsumed` is shared
across every node for a given change, so a single `Initial`-pass consume is enough; there is no
need to also consume on `Main`. This is what keeps a long press on an embedded control from both
opening the row's menu *and* triggering that control's own tap action once the finger lifts.
`NativeSubMenu` drills into its own items in place (a leading "back" row swaps the top level
for the submenu's own items) rather than opening a nested popup. Two behaviours are Android-specific,
unlike the desktop backends below: a confirmed long-press never invokes `onOpen` (desktop's
right-click-selects-the-row hook — an Android long-press only opens the menu, never selects the
row), and the same `awaitEachGesture` loop cancels the long-press once the pointer moves past
`viewConfiguration.touchSlop`, so a `LazyColumn` scroll that starts as a slow drag on a row cannot
be mistaken for a long-press-and-hold.

`platform/NativePopupHandles.desktop.kt`'s `defaultPopupHandle` backs the same call sites on desktop with
one of two implementations, triggered by a right-click instead of a long-press:

| Platform | Implementation | Why |
| --- | --- | --- |
| macOS | `AwtPopupHandle` (`java.awt.PopupMenu`) | AWT maps it onto a genuine `NSMenu`, and AppKit is point-based, so the Dp-space coordinates the modifier computes need no device-pixel conversion. |
| Windows / Linux | `SwingPopupHandle` (`javax.swing.JPopupMenu`) | On Linux, AWT's `PopupMenu` is a heavyweight XAWT widget that ignores the Swing Look & Feel, keeping a Motif-era appearance. On Windows, the JDK's AWT menu peer never converts between Java user space and device pixels: the menu opens at `windowOrigin + clickOffset / scale`, and its rows measure `1 / scale` as tall as the glyphs drawn into them, so the labels overlap above 100% display scaling. |

`macOs` is a parameter of `defaultPopupHandle` (defaulting to the process constant) only so
`NativeMenuTest` can pin the mapping on any CI host. Two behaviours follow the chosen backend
rather than the app: separators are a `JPopupMenu.Separator` on the Swing path and a `"-"`-labelled
`MenuItem` on the AWT one, and modifier-less shortcuts (F2 / Delete) render in the accelerator
column only on the Swing path — `java.awt.MenuShortcut` always bakes in the platform's primary
modifier and structurally cannot express them. `forceHeavyweight`
(`isLightWeightPopupEnabled = false`) is what keeps a Swing popup from being drawn behind the
article reader's WebView; it is redundant under FlatLaf on Linux but load-bearing on Windows, which
takes `installLookAndFeel`'s system-L&F branch instead.

### Native file dialogs (platform branch)

`platform/FilePicker.desktop.kt`'s `defaultFilePickerBackend` picks one of two implementations, the
same Linux-Swing-vs-AWT split as `NativePopupHandles.desktop.kt`'s `defaultPopupHandle` — except that the
file dialog keeps Windows on the AWT side, because `java.awt.FileDialog` there is a real
`GetOpenFileName` panel with none of the menu peer's scaling problems:

| Platform | Implementation | Why |
| --- | --- | --- |
| macOS / Windows | `AwtFilePickerBackend` (`java.awt.FileDialog`) | AWT maps it onto the real native panel (`NSSavePanel` / `GetOpenFileName`), including native overwrite prompting. |
| Linux | `SwingFilePickerBackend` (`javax.swing.JFileChooser`) | `sun.awt.X11.XToolkit.createFileDialog()` selects `GtkFileDialogPeer`, whose native GTK callbacks dereference a NULL `JNU_GetEnv` result once the article reader's WebView makes WebKitGTK a second GTK consumer in the process — a JVM-crashing SIGSEGV. `JFileChooser` is pure Swing on every Look & Feel (including the FlatLaf-failed system-L&F fallback, since `GTKLookAndFeel`'s own `GTKFileChooserUI` is itself pure Swing) and never reaches that native code, and it picks up FlatLaf like the app's other Linux Swing surfaces. |

The dialog's owner window is resolved *inside* the desktop `actual`
(`KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow`, falling back to any showing
`Frame`), not threaded in from the caller — `LocalNativeWindow` only ever resolves to the main
window, which would be the wrong owner for a dialog opened from the modeless Settings window. Since
`JFileChooser` has no native overwrite-confirmation of its own (unlike the AWT `FileDialog` it
replaced on Linux, which had `gtk_file_chooser_set_do_overwrite_confirmation(dialog, TRUE)` set
unconditionally for the SAVE action — matching what macOS/Windows still provide natively),
`SwingFilePickerBackend` restores it explicitly (`resolveSavePath` + a `JOptionPane` confirmation)
rather than silently regressing Linux relative to its own prior behavior.

**Future work**: an `org.freedesktop.portal.FileChooser` (XDG Desktop Portal) backend could be
dropped into the same `FilePickerBackend` seam, spoken over the dbus-java connection this app
already uses for the SNI tray and AppMenu, giving a genuinely native KDE/GNOME dialog (and
sandbox-correct behavior) — the pre-crash Linux `FileDialog` already had native overwrite
confirmation via GTK, so a portal-backed dialog likely would too, needing none of
`SwingFilePickerBackend`'s explicit `resolveSavePath`/`JOptionPane` fallback. It would fall back to
`JFileChooser` when no portal backend is present, detected the same way `KeryxTray` picks SNI vs.
AWT: probing for `org.freedesktop.portal.Desktop` on the session bus at startup.

### Icon set

`ui/common/KeryxIcons.kt` is the sole indirection point for every UI call site (semantic name →
bundled Android Vector Drawable XML under `composeResources/drawable/`), and it is `expect`/`actual`
per platform since the two targets intentionally bundle different icon sets: the desktop `actual`
uses Tabler Icons (MIT) — chosen for a thin-stroke, rounded-terminal look closer to macOS's own
iconography than Material Design's (see the `ui-guidelines` skill for the full rationale) — while the
Android `actual` uses Material Symbols Outlined (Apache-2.0), bundled under
`androidMain/composeResources/drawable/`, matching Android's own native visual
language. `KeryxIcon(...)` (the `Icon` wrapper composable) stays a single `commonMain` definition;
only the `KeryxIcons` object's icon selection differs per platform. The SwiftUI app on macOS and
iOS/iPadOS (`appleApp/`) is independent of Kotlin's `KeryxIcons`: it uses SF Symbols directly
(`Image(systemName:)`, `Label(_:systemImage:)`), so no Kotlin-side switching mechanism exists for it.

## Domain Model Policy

SQLDelight generated classes (`Feeds` / `Articles` / …) are used as-is in all layers. Column names become properties in snake_case (e.g. `feed.site_url`). Booleans and timestamps are kept as `Long` (0/1, Unix millis) and converted with kotlinx-datetime at display time. No separate domain model classes are defined.

The one exception is `domain/ArticleRepository.kt`'s **`ArticleListRow`**: the eight columns the
article list renders (`id` / `feed_id` / `title` / `url` / `published_at` / `created_at` / `is_read` /
`is_starred`). It exists for cost, not for modelling — the full `Articles` row also carries
`content`, `summary` and `search_text`, i.e. the article body twice over, so selecting `*` for the
list made one emission proportional to the whole corpus's text, and the list query re-runs on every
write to `articles` or `feeds`. The list queries in `articles.sq` project exactly those eight columns
and map them with `::ArticleListRow`; the body is loaded per selected article via
`getArticleById`, and `_selectedArticle` therefore stays a full `Articles`. That load runs off the
UI thread and applies latest-wins — it pulls `content` on a connection of the thread's
own, so under a merge's or refresh's write lock it could otherwise burn the whole
`busy_timeout` on the UI thread, ~30 times a second under a held arrow key. `HomeViewModel` keeps a
synchronous `selectionCursorId` alongside it, so keyboard navigation steps from where the user
actually is rather than from the last hydration to land. Because a narrowed
`SELECT` makes SQLDelight generate a distinct type per query, the shared hand-written row is what
lets `watchArticles`' five branches keep one return type — and its parameter order is positionally
bound to the SELECT column order (guarded by
`ArticleRepositoryTest.articleListRowMapsEveryProjectedColumnToItsOwnField`).

The reader toolbar's read/unread button is drawn from that cursor rather than from `_selectedArticle`,
which lags it while a body loads: `HomeViewModel.selectedArticleShownUnread` (and its synchronous twin
`isSelectedArticleShownUnread()`, which the SwiftUI app reads right after a selection so the pushed reader
does not first draw the previous article's state, and again on each delivery of the flow rather than taking the
delivered value, which may predate that selection) is true only for an unread article the cursor points at
(`isShownUnread`), so the button shows "read" for the incoming article until its body lands — unless a
read/unread has already been made on it in that window, which the button reads back from `SelectionReadIntents`
(the record `setRead` and `markAllRead` write and the hydration later applies; `pendingReadIntent`, counting
only intents made after that selection) so it shows at once whichever route made it. The toggle is bound to the
same value: `toggleReadSelected` acts on the cursor's article and sets it to the opposite of what the button
shows, so a tap during that window can never land on the previous article, and a second tap undoes the first.

Everything else about the selection follows the cursor too, through two values `HomeViewModel` derives from
it (both `DerivedStateFlow`s — `presentation/DerivedStateFlow.kt` — so neither can be read out of step with the cursor):
`selectedArticleId` (the cursor itself — what the article list highlights and scrolls to, what the narrow
layouts' pager follows, and what a URL copy's ✓ is matched against) and `selectedArticleRow` (the loaded
article once it is the cursor's, otherwise the list row the selection was made with, carrying every optimistic
read/star write made on it meanwhile — what the reader toolbar's star, open, copy and share, the menu bar,
the keyboard shortcuts and the toolbar's feed name act on). `toggleStarSelected` targets the cursor's article
like `toggleReadSelected`, and a star toggled while the body loads is recorded (a second `SelectionReadIntents`)
and laid over the hydrated row, since that lookup runs outside `dbWriteDispatcher`'s FIFO and can read the row
from before the write. Only the read/unread button keeps `selectedArticleShownUnread` as its one source.

The list scrolls the selection into view on `selectionRevealRequests`, not on `selectedArticleId`: that counts the
selections the user moves to another article (one per such `selectArticle`, from any route; choosing the article
that is already selected is not one), whereas the cursor also moves on its own —
a selection whose row a sync merge has left no longer visible (deleted and not starred) hands it back to the
article before it — and the list must not
scroll back to that article unprompted. Clearing the selection with a filter switch and a restored selection are
not requests either (the first composition brings a restored selection into view itself). The search results
list follows the same rule: it scrolls to the selection on a request or when its results first arrive, never because
its contents changed — a background write re-running the search, or a selection handed back after its row became no
longer visible (deleted and not starred),
must not pull the list back to the selected row. Changing the query is the user asking for a different list, so the
results go back to the top, as they do when the filter changes (a pane remount keeps the position).

The single (non-pager) reader is driven by `readerContent` (`None` / `Header(row)` / `Full(article)`).
Normally it goes straight from the previous article to the new one in `Full` — one document load. When there is no
previously loaded article to keep on screen (the first selection after launch or after a filter switch), `Header`
shows at once instead — never the "no article selected" placeholder, which the toolbar and the list highlight
(already on the new selection) would contradict. Only when
the body lookup has not returned within `READER_HEADER_FIRST_GRACE_MS` (50 ms — a lookup waiting out a sync
merge's or an FTS rebuild's write lock) does the grace timer `hydrateSelection` starts publish `Header`: the
new article's title, date and link from its list row over an empty body, the same document the pager draws for
a page whose body has not loaded. The timer is cancelled on every exit from the hydration and re-checks on
firing that its selection is still the newest, still the cursor's and still unloaded. The header is cleared
once the body lands, by `selectFilter` and by a lookup that finds the article no longer visible; a newer selection made while a header is
showing takes the header over at once rather than returning the reader to the previously loaded article for
another grace period. Compose's single reader and the macOS SwiftUI reader both render it; the iOS pager does
not (a page with no body yet shows only the reader's background, as before, with the loading indicator's
spinner over it while that body is on its way). A body lookup that fails (best effort, see
[error-design.md](error-design.md)) also publishes `Header`, but with `bodyPending` false: the body is not
coming until the article is chosen again, so the reader's loading indicator goes rather than staying up for it
(see "Reader loading indicator" above); every `selectArticle` (choosing it again retries the lookup), the body
landing, `selectFilter` and a lookup finding the row no longer visible clear the failure.

**An article whose body is not on this device.** Its row can arrive before its text ("Bodies" in
[sync-architecture.md](sync-architecture.md)). When such an article is selected, `HomeViewModel.obtainMissingBody` waits
`OPENED_BODY_FETCH_DELAY_MS`, so that running through the list with J/K fetches nothing, and then asks `SyncRepository.fetchBody`. Until it answers the reader shows
`Header` with `bodyPending` true; afterwards `showRow` shows the text, or `Header.problem` (`BodyProblem`) says
why there is none and what to do. The article's row stays watched (after each write to `articles`, and each commit of fetched texts, `SyncRepository.storedBodies`) after a failure, one of this device's own included, so a text a later sync brings is still shown. Compose words it in `ui/i18n/BodyProblemMessages.kt`, SwiftUI in `NotificationMapping.swift`. A result for an article no longer
selected is stored but changes nothing on screen, and a pager page picks it up through `ArticleContentCache.arrived`. Only the selected article is fetched, never a neighbour the
pager keeps ready.

### Startup: nothing reads the database on the UI thread

Opening the database can mean migrating it, and even an open one can keep a reader waiting behind another
writer (a `WorkManager` refresh, a merge). So the UI neither opens it nor reads it while being built:

- **`presentation/startup/AppStartup`** (a Koin single, Compose app) runs three steps off the UI thread, once
  each, under one lock, on the app scope: open the database, build `PreferencesController`, then read what Home
  restores (`prepareHomeLaunch` → `HomeLaunch`: filter, article, list mode) and build `HomeViewModel` from it.
  Composition stops at `ui/startup/StartupGate` until the state allows it, so an Activity recreated meanwhile just
  waits on the same state.
- **The restored state is read ahead rather than filled in later**: `filterRestoredOnLaunch`, `initialHomePane` and
  the article list's first emission are fixed at construction, so Home's first frame is already the final one. The
  Koin definition of `HomeViewModel` requires the `HomeLaunch` parameter, so resolving it too early throws instead of
  quietly reading on the UI thread.
- **`HomeViewModel` itself is built on the main thread**: coroutines it starts there use properties initialized further
  down, so building it elsewhere would let them see it half-built. A write committed between the read and the
  construction is picked up by the collectors that handle one committed right after it.
- **Whoever queries first opens the file.** On Android that may be a background job instead of `AppStartup`;
  `SQLiteOpenHelper` lets one thread open and migrate it and has the others wait. `KeryxApplication` only opens it: what
  Home restores is read when a UI asks, since the process may be running for a background job alone. `FeedRefreshWorker`
  opens it through `AppStartup.openDatabaseAndAwait()`, which tries a failed open again, so a process with no UI
  still releases what waits for `awaitDatabase()` (the search-index backfill) once the job's open succeeds. It returns
  as soon as the database is open, without waiting for a UI's later steps under the same lock (Home's preparation).
- **Desktop** opens the database before any window exists (`openDatabaseOrExit`) and `main.kt` waits for
  `prepareHomeAndAwait()`, so its window never shows the waiting screen.
- **The Apple app** does the same steps in two `suspend` functions that run them in the background: `KeryxSdk.start`
  opens the database and builds the graph, then `KeryxSdk.prepareHome` reads what Home restores with the same
  `prepareHomeLaunch`. `AppModel` awaits both, then builds `homeViewModel` and every observable in one main-actor
  turn, so no view sees a half-built model. What arrives earlier waits in `App/StartupGate.swift` rather than being
  dropped: an opened `.opml` outlasts a failed start and its retry, while a background refresh gives up on a failure or
  when its slot ends. The background refresh waits for `start` alone, in a gate of its own, since it shows no Home and
  its slot must not go on reading what Home restores; a retry after `prepareHome` failed prepares Home again on the
  SDK already started. `prepareHome`'s read runs on the SDK's app scope, so `KeryxSdk.close()` stops it and waits for
  it before closing the database. The scene phase (iOS) or key state (macOS) is remembered and applied when the SDK
  exists. The theme and "start minimized" are needed sooner, so they come from `local_settings.json` alone
  (`KeryxSdk.savedLocalSettings`). A failed start stops its own work before closing the database, and never writes
  that file: an older build that cannot open a newer one's database would drop the settings it does not know.

### Id re-keys

**Layering exception: the `DatabaseDriverFactory` actuals depend on `domain/`.** Every platform's
`DatabaseDriverFactory` actual (`data/local/`) installs `KERYX_SCHEMA_CALLBACKS`, whose `TagFolderIdRekey`
(`domain/`) uses `IdGenerator` and `IdRemapSql`, so `data/local/` reaches into `domain/` here, against the usual
direction. It is deliberate and left in place: `IdGenerator` is the single source of the name-derived ids, shared with
the repositories that create tags and folders, so the migration must call that very code rather than a copy that
could drift; `TagFolderIdRekey` is also run by `DatabaseMerger` on a downloaded file's migration and used by
`V2IdentitySql` and many tests, so moving it (and `IdGenerator` / `IdRemapSql` with it) to `data/local/` would only
swap which layer points the wrong way, at the cost of a wide package rename.

A tag's or folder's id can move: the v2→v3 migration re-keys every row onto its name-derived id, and a sync merge
moves a row onto its identity's canonical id (`domain/V2IdentitySql.kt`; "Identities of tags and folders" in
[sync-architecture.md](sync-architecture.md)). So can a feed's and an article's: a sync merge, or a refresh whose
same-host permanent redirect lands on another feed's URL, moves every feed of one identity onto its canonical id and
each of its articles onto the canonical id of its `(feed, guid)` key (`domain/FeedIdentitySql.kt`; "Identities of
feeds and articles" there). Every move is recorded in `ks_id_remap` (kind `tag`, `folder`, `feed` or `article`)
through `domain/IdRemapSql.kt`, which folds chains so an old id maps in one hop to the id its row has now (see
[db-schema.md](db-schema.md)). What holds such an id outside the database follows it, so a re-key never strands a
selection or a user's write:

- **Publication.** `domain/IdRemaps` (a Koin single) holds the tag, folder and feed moves of the folded table as a
  `StateFlow` (`IdRemap`: old → new, per kind), read with `idRemapPublished`. `DeltaSync` calls `publishFromDb()`
  after every merge's commit (a receive's and the pre-delta migration's), and `FeedRepository` after a refresh's
  redirect merge has committed, never inside either; a failure is logged and does not fail the sync or the refresh,
  since the next merge or launch catches up and every write resolves a stale id itself. A redirect merge's own
  generated statements notify the lists at its commit, before the publish, and a sync merge's lists can be re-run by
  another write before it, so a holder that finds an id gone first catches the map up from the database (below).
  Article moves are deliberately left out: a feed merge moves every article of the folded feeds, far more than
  anything outside the database holds, so the few article ids held across time are resolved from the database one
  at a time instead (see "Articles" below).
  A whole-map `StateFlow` rather than a stream of batches is deliberate: a holder that starts collecting late still
  gets every re-key so far, a superseded value is contained in the newer one, and applying a value again changes
  nothing (the map is folded and no live row carries an old id), so nothing is lost and nothing is double-applied.
- **Local settings.** `SettingsRepository` applies the published value to `lastFilter` (a `tag:`, `folder:` or
  `feed:` filter), `collapsedFolderIds`, `expandedTagIds` and the feed keys of `faviconMissedAt` (two folded feeds
  that both had a miss keep the earlier one) — one rewrite for the loaded table and every later value, persisted only
  when it changes something. `lastArticleId` is not rewritten: `HomeViewModel` resolves it when it restores it.
- **`HomeViewModel`.** On each published value (`presentation/home/IdRemapping.kt`) it moves the selected filter and
  row (`filterSelection`, `_selectedRowInstance` — a feed row, nested under a folder or a re-keyed tag, included)
  onto the new ids — directly, not through
  `selectFilter`, so the selection does not fall back to All Feeds and its article, pins and cursor stay (external-spec
  §9, "Least surprise") —, moves a pending pull's filter with it (`HomeRefreshController.remapPulls`; pulls are
  tracked by a token of their own, so the pull's end still removes it), remaps `FeedListExpansion`'s collapsed/expanded sets, and moves pending delete fallbacks
  (`DeletedItemFallback.remapPending`) onto the id the deleted item has now, whose fallback then compares and
  forgets that id. A row the feed list rendered before the re-key may still be clicked with its old id, so
  `selectFilter`, the folder/tag toggles and `revealFeedListRow` resolve the ids they are given through the current
  value as well. Feed ids also follow in the selected article's feed name and favicon and in the per-row refresh
  spinner (a refresh counts its feeds under the ids it started with). A saved feed filter is restored through
  `feeds.resolveId`, so it survives a merge made while the app was closed even before the published map has loaded,
  and a refresh started from a row rendered before the move resolves its id (`FeedRepository.resolveFeedId`).
  Before it decides that a held tag, folder or feed is gone — a pending delete's fallback, an inline rename's row —
  it catches the map up from the database (`catchUpIdRemapFromDb`), since the lists can reach it ahead of the map.
- **Articles.** An article id held across time is resolved from the database the moment it stops naming a row,
  rather than through a published map. When the pin/selection reconcile (run on every `articles` write) finds a held
  id with no visible row, it first asks which of those ids moved (`articles.movedIdsIn`, through
  `ArticleRepository.movedArticleIds`) and carries every holder over to the id each has now (`remapHeldArticleIds`):
  the read-state and unstarred pins, the selection, its cursor (without counting as a selection, so the list does not
  scroll), pending row and header, the read/star intents and write generations, the new-articles tracking and its
  viewport, and the saved article — only then is anything left taken for deleted. Each move is kept, folded, for the
  session, and an operation started before it (a body lookup, a read/star write's completion or revert) translates
  the ids it captured through `currentArticleId`, which is public so the SwiftUI reader can compare its saved scroll
  position's article with the selection. The selection's body lookup and the launch-time restore read the row through
  `articles.getByIdResolved`, so a lookup racing the merge lands on the article it became. The article list's
  new-article diff asks `articles.rekeysOnto` which candidate ids a move landed on, and treats those as the article
  it already showed, carrying its unseen state, so a merged article is not counted as a new arrival.
- **"Show feed".** A notification's `ShowFeedDetail` keeps the id the feed had when the notification was raised.
  `HomeViewModel.showFeedDetail` — the one implementation both UIs call, each then focusing its own pane — catches the
  re-key map up from the database first and then selects the feed through `selectFilter`, so it lands on the feed's
  canonical row even when a merge has moved it since and not yet published the move.
- **Writes.** Every repository write that takes a tag, folder, feed or article id resolves it in the write
  statement itself (`tags.sq` / `folders.sq` / `feeds.sq` / `feed_fetch_state.sq` / `feed_tags.sq` / `articles.sq`;
  the statements are listed in [db-schema.md](db-schema.md)), so a refresh that fetched under a feed id a merge moved
  meanwhile, a rename field left open, a queued
  `SerialWriteQueue` item or a drag that predates the re-key applies to the row it became, instead of matching
  nothing or failing a foreign key (which would be a local-write failure). Being part of the statement, the
  resolution adds no read ahead of a transaction's first write. `FolderRepository.reorderFolders` also resolves its
  two ids before computing the new order, outside its transaction as before.
- **Reads keyed by the selection.** The article list's tag and folder queries (`articles.sq`'s `watchByTag` /
  `watchByFolder`), the search scope (`FtsSearch`'s `articleScopeSql`) and the feeds a pull covers
  (`feed_tags.sq`'s `watchFeedIdsForTag`, `feeds.sq`'s `getByFolder`) resolve the id the same way. A merge's commit
  re-runs the list before `publishFromDb()` has moved the selection, so without it the list would briefly be
  empty under the old id — dropping the new-articles pill's count and the scroll position — whichever of the two
  steps runs first.

- **The article list stays put.** The selected filter travels with the generation of the user's selection
  (`FilterSelection` in `presentation/home/HomeListScopes.kt`, `HomeViewModel.filterSelection`): `selectFilter`
  starts a new generation, a re-key keeps it. Everything that answers a switch to another list keys on the
  generation rather than on the filter value — the new-articles tracking behind the pill restarts only for a new
  generation (`filteredArticles`), Compose's `ArticleListPane` scrolls back to the top only for a new generation to
  a different filter (a process restored with a saved generation of its own is not a switch either), the SwiftUI
  list's `ArticleListTopReset` and macOS table reset key on `HomeObservable.filterGeneration`, and only a new
  generation ends the iOS pull's wait. So a re-key of the selected tag or folder keeps the scroll position, the pill
  and a pull's indicator.
- **The feed list stays put too.** `HomeViewModel.selectedRowGeneration` counts the user's selections of a row, and the
  feed list's scroll-into-view (Compose's `FeedListPane`, macOS's `FeedListView`) keys on it rather than on
  `selectedRowInstance`, whose id a re-key replaces. An inline rename keeps naming its row by the id it started under and
  is compared with rows through `HomeViewModel.idRemap`, a tag, folder or feed row alike (Compose's
  `InlineEditTarget.remappedBy` / `resolvedIn`; the lists and the map reach the UI on separate flows,
  in either order), and the text typed so far is held by the pane (`InlineEditState`, `SidebarDialogState.renamingDraft`)
  so the row composed afresh under the new id carries on from it; an editor taken out of the composition by a re-key
  does not count as losing focus, so it commits nothing. Tag and folder names are rendered only from
  `HomeViewModel.tagFolderLabels` — one flow of each row's name together with its ordinal — so a name and its ordinal never
  come from two snapshots.

The Apple app holds no tag, folder or feed id of its own beyond what it reads from `HomeViewModel` and transient UI
state (an inline rename's row key, a pending delete confirmation's row, a drag), whose action goes through the
resolving writes above; the sidebar compares a held row key with the rows through `SidebarIdRemap`, which carries the
tag, folder and feed re-keys of `HomeViewModel.idRemap`. Its one article id of its own, the iOS reader's saved scroll
position, is compared with the selection through `HomeViewModel.currentArticleId`, and its notification row's "show
feed" calls `HomeViewModel.showFeedDetail`.

## Navigation

`ui/navigation/Navigator.kt` holds a single current `Screen` (`Setup` or `Home` — not a stack, and there is no
third `Settings` value) and switches it via `replace()`. Settings is a dialog shown over Home, and article view is
a pane inside Home — neither is a route of its own.

### Home's adaptive pane layout

`ui/home/HomePaneLayout.kt` resolves how many of the three home panes (feed list / article list /
article detail) `HomeScreen` renders side by side, purely as a function of the available width:
`PaneLayout.Triple` (all three — desktop always resolves here, since `WINDOW_MIN_WIDTH` is
guaranteed `>= TRIPLE_PANE_MIN_WIDTH`, see that constant's KDoc in `core/Constants.kt`),
`PaneLayout.Dual` (article list + article detail), or `PaneLayout.Single` (one pane, phone width).
Both thresholds are summed from the pane-width constants rather than being independent
breakpoints, and `TRIPLE_PANE_MIN_WIDTH` specifically from the two resizable panes' *default*
widths, not their minimums: a width that fits three panes only by putting all three on their floors
at once — an Android tablet held in portrait — is treated as narrow instead. That matters most on a
touch-primary platform, where `ResizableDivider` has no drag affordance and the user cannot widen a
pane back out (see that constant's KDoc).
`feedListIsDrawer(layout)` (`layout != Triple`) is the single source of truth every layout decision
below branches on: at every layout but `Triple`, the feed list is a Gmail-style modal navigation
drawer (`ModalNavigationDrawer`) rather than an on-screen pane, opened by a hamburger button on
`ArticleListPane`'s own header (`onOpenDrawer`) and closed by selecting anything in it
(`onSelectionAdvance`). `HomePane.FeedList` itself still exists as an enum entry — it's what
`Triple` renders — but `visiblePanes` never returns it at a narrow layout, and `NarrowPaneRow`
enforces that invariant with its own `require()`.

The navigation stack itself is always three deep (`HomePane.FeedList` → `ArticleList` →
`ArticleDetail`), but at a narrow layout depth 1 (the feed list) is unreachable — the drawer isn't
part of the stack `focusedPane` ever points into; opening it doesn't advance `focusedPane`, and
`initialPaneFor`/`paneForFeedDetail` (below) never resolve to it there either. Because of this,
`focusedPane` alone can't answer "is the feed list what the user is keyboard-navigating right
now" at a narrow layout (a physical keyboard can be attached to an Android tablet) — every call
site that needs that answer (arrow-key routing, the F2/Delete feed-list shortcuts, and each pane's
own `focused` parameter that drives its selected row's keyboard-focus ring/dimming) instead reads
`HomePaneLayout.kt`'s **`keyboardPaneFor(focusedPane, feedDrawerOpen)`** — a single pure function
that resolves to `HomePane.FeedList` whenever the drawer is open (`feedDrawerOpen =
feedListIsDrawer(paneLayout) && drawerState.isOpen`, always the topmost thing on screen while
open, regardless of `focusedPane`) and to `focusedPane` itself otherwise. Reading `focusedPane` and
`feedDrawerOpen` separately at each call site used to require re-deriving that same drawer
precedence by hand every time, and disagreeing about it once was a real bug: `HomeScreen`'s
`Triple`/drawer `FeedListPane` and its `ArticleListPane` each computed their own `focused` flag,
which could both resolve `true` at once (`PaneLayout.Dual` with the drawer open) and paint a
keyboard-focus ring on two panes simultaneously — `keyboardPaneFor` makes that structurally
impossible, since every consumer now reads the one value it resolves to at most once.

The F2/Delete feed-list shortcuts narrow that one step further through
**`feedListItemKeysActive(keyboardPane, textInputFocused)`** (same file): the keys act only while
`keyboardPane` is the feed list *and* no text field (the search field, a row's inline editor) holds
focus. `HomeScreen` passes `homeKeyboardShortcuts` its rename/delete handlers only while it holds —
a `null` handler leaves the key unconsumed — and mirrors it into `MenuController.feedListKeysActive`,
from which `computeMenuUiState` derives `renameOrDeleteShortcutActive`: the application menu's
Feed ▸ Rename/Delete carry their bare accelerator only then (`AppMenuTree.kt` sets the item's
`shortcut` to `null` otherwise, which Swing renders as no accelerator at all), while the items
themselves stay enabled for any selection, like the row's context menu. The SwiftUI app feeds its
own equivalent (`HomeCommands.bareKeysActive`) into the same `renameOrDeleteShortcutActive`.

**`focusedPane` itself only ever *advances* at `PaneLayout.Single`.** `HomePane.ordinal + 1`
doubles as the navigation stack's current depth, so `HomeScreen` needs no separate depth state —
`platform/BackHandler` (a real back-gesture/button interception on Android, a no-op on desktop)
pops it by one, gated on `homeBackAction(layout, depth, searchBarOpen)` (below), and
selecting an article advances it forward the same way — but only where `visiblePanes` actually
changes with depth: `ArticleListPane`'s `onSelectionAdvance` (and the drawer `FeedListPane`'s own,
which additionally always moves `focusedPane` to `HomePane.ArticleList` on a row selection, not
just closing the drawer) is a no-op at both `PaneLayout.Triple` and `PaneLayout.Dual`, where every
pane `visiblePanes` returns is already on screen and advancing `focusedPane` further would only
leave the article list pane reporting `focused = false` on the very next frame with nothing to
show for it — see `ArticleListPane`'s own KDoc on that parameter. **Real Compose keyboard focus,
independent of this `focusedPane` state, lives in exactly two places for the whole screen: the
root `Box` `homeKeyboardShortcuts` is attached to, and whichever text field (the sidebar search
field, a narrow layout's own search field, or a feed-list row's inline name editor) is currently
being typed into.** A list row itself never takes real focus (`ListRowChrome.kt`'s
`listRowClickable` disables it via `Modifier.focusProperties { canFocus = false }`) — row
reachability is entirely this app's own arrow-key/J-K model, not Tab order or click-to-focus, and
every pane's own `onActivated` routes through a small `HomeScreen` helper that returns real focus
to the root `Box` on top of whatever it does to `focusedPane`, which is what lets a tap on any row
or button also move focus off whichever text field it had been on.

`homeBackAction(layout, depth, searchBarOpen)`, which wraps the pane-only predicate
`canNavigateBack(layout, depth)` (`false` whenever stepping back wouldn't actually change what's on
screen: always at `Triple`; always at `Dual`, since `visiblePanes(Dual, *)` returns the same two
panes at every depth — a back press there used to be silently swallowed before `canNavigateBack`
existed) with the other half of "what does going back actually do": closing the expanded search bar
instead of popping a pane, when it's open (see "Search is orthogonal to `ArticleFilter`" below) —
this takes priority over `canNavigateBack` wherever the article list is actually visible (`Single`
depth 2, `Dual` at every depth), since closing the bar always changes what's on screen there.
**`canNavigateBack`/`homeBackAction` resolving to `false`/`None` for the article list's own depth
(with the bar closed) is deliberate, not an oversight** — `HomeScreen`'s `BackHandler` disables
itself for `None`, so a back press there falls through to the platform's own default (exiting the
app on Android) rather than this codebase swallowing it with nowhere to go.

**The reader → article list pop is a predictive back on Android.** `HomeScreen` composes two
handlers unconditionally, with mutually exclusive `enabled` flags, both standing down while the
drawer is open (which handles its own predictive back): a plain `BackHandler` for
`HomeBackAction.CloseSearchBar`, and `platform/PredictiveBackHandler` for `HomeBackAction.PopPane`
(`PaneLayout.Single`'s reader depth only). While the gesture is in progress, `NarrowPaneRow`
composes the article list *behind* the reader — at `PaneLayout.Single` it stacks its two fixed
`if` blocks in a `Box` (list first, reader second), so the list appearing or disappearing never
changes the reader's composition identity and its WebView slots are never recreated — and slides
both by `Modifier.offset` alone (the reader with the swipe, the list in from a small parallax).
`ui/home/ReaderBackGesture.kt` holds the pure state machine (`Idle` / `Tracking` / `Settling`) and
the progress → offset functions, and `ReaderBackController` runs it: the progress flow completing
means commit (animate the reader out, then call `goBack()` — still the one implementation of the
pop and of the return flash), a `CancellationException` means cancel (animate back, then drop the
list), and a back that reported no progress at all (3-button navigation, Android before 14)
calls `goBack()` at once, exactly as before. The manifest's `enableOnBackInvokedCallback` opts
Android 13–15 in. Closing the search bar, the drawer, dialogs and settings keep their own back
handling; the article list's own depth still falls through (`None`).

Unlike before the drawer existed, `PaneLayout.Dual` is *not* a sliding window over the stack: the
feed list being a drawer rather than a pane means `visiblePanes(Dual, depth)` returns the same
`[ArticleList, ArticleDetail]` regardless of depth — the article detail pane is a permanent neighbor
of the article list, the same shape as Gmail's own tablet reading pane, with no back control of its
own (`ArticleDetailPane`'s `onNavigateUp` is `null` there; see "Search is orthogonal to
`ArticleFilter`" below for why `swipeNavigation` is a separate, still-non-null signal).

At a narrow layout the two remaining panes are hosted by `ui/home/NarrowPaneRow.kt`, which is what
keeps each one's scroll position across the stack's comings and goings. `Dual` never unmounts
either pane at all (`visiblePanes` never changes there), but `NarrowPaneRow` still emits each pane
from its own fixed source position rather than a `visible.forEach` loop — a loop gives every
iteration the same compose group key, so a future pane whose position in the list *can* change
would be torn down and rebuilt even though it never left the screen (a pane added here must
likewise get its own `if`, never a loop iteration). `Single` genuinely unmounts every pane but one
as the stack's depth changes between `ArticleList` and `ArticleDetail`, and there a
`rememberSaveableStateHolder` saves each pane's `rememberSaveable` state — in practice its
`LazyListState`, which `rememberLazyListState` stores that way — and restores it as the list
state's *initial* index/offset, so nothing scrolls and no new call lands in the
`scrollToIndexIfNeeded` code path `known-issues.md` implicates in an unfixed upstream Compose
crash. The reader → article list predictive back (above) mounts the list earlier — at gesture
start, behind the reader — and a cancel unmounts it again; each mount runs the same restore, plus
`ArticleListPane`'s existing scroll-the-selection-into-view effect, which waits for the first
measure and is a no-op when the selected row is already fully visible (it scrolls only when the
reader moved the selection off the restored viewport, as it already did on a plain back). The
list takes no touch input during the gesture, so that scroll cannot coincide with the user scroll
the crash also needs. `ArticleListPane`'s `lastFilter` is a `rememberSaveable` holding `ArticleFilter.encode()`'s
string for the same reason: the filter can change while the pane is unmounted (a notification's
`ShowFeedDetail`, or deleting the feed being viewed), and a plain `remember` would re-initialize to
the new filter on remount, leaving the restored position pointing into the previous filter's list
with no reset to the top.

This is why the article reader's WebView being unconditionally composed (see "Article Reader
(native WebView)" above) is safe on desktop specifically: desktop can only ever resolve `Triple`, where all three
panes — including the one hosting the WebView — stay mounted for the app's whole lifetime. `Dual`
now never unmounts it either (the article detail pane is always one of the two shown), and only
`Single`'s depth 2↔3 transition unmounts it, which is fine on Android (no heavyweight AWT interop
concern there).

At a narrow layout, `initialPaneFor(layout, saved)` always resolves to `ArticleList` regardless of
`saved` — a saved `HomePane.FeedList` included, since a narrow layout has no feed-list pane to restore
into (the feed list is a drawer there) — while `Triple` returns `saved` unchanged (the article the user
was last reading): restoring straight into a
detail pane with no list around it and no context for how the user got there would be disorienting
on a phone-shaped session. This clamp is applied exactly once, on the first frame with a real
(post-layout) width, and never again — a later resize or rotation must not yank the user off
whatever they're reading. The same first-frame effect also opens the feed drawer automatically when
`shouldAutoOpenFeedDrawer` says so — a narrow layout with no feeds and no cloud account configured,
where the "+" button that would otherwise fix that lives inside a drawer closed by default (see
`HomeViewModel.hasAnyFeed()`, a one-shot DB query distinct from the already-collected `feeds`
`StateFlow`, whose `Eagerly`-shared initial value can't tell "empty" apart from "not loaded yet").

**Search is orthogonal to `ArticleFilter`, not a variant of it.** `core/ArticleFilter.kt` only has
`All`/`Starred`/`Feed`/`Tag`/`Folder` — there is no `Search` case. The query
(`HomeViewModel.searchQuery`) narrows whichever filter is already selected instead of displacing it:
`HomeViewModel.searchActive` (`searchBarVisible.value && searchQuery.value.isNotEmpty()`) is the single
derived flag that says whether the article list is currently showing search results
(`HomeViewModel.searchResults`, itself scoped to the current filter — see `FtsSearch.articleScopeSql`
below) or the filter's own list (`HomeViewModel.articles`); `ArticleListPane` reads it to pick which
one to feed into the one `ArticleListPaneContent` call that renders either. Because the filter is
never displaced, there is nothing to snapshot and nothing to restore when search ends. Typing into
`FeedListPane`'s permanent field (or into the narrow layout's expanded bar once open) is the whole
entry point: once the field is open — always, at `PaneLayout.Triple` — `searchActive` follows from the
query, so a tap, a keyboard cursor landing on the field, and arrow-key navigation all start a search
the same way.

**`HomeViewModel.searchBarVisible` says whether the search field is open**, which matters only at narrow layouts:
at `PaneLayout.Triple`, `FeedListPane`'s own query field is permanent, so `HomeScreen`'s own
`LaunchedEffect(layout)` keeps it `true` there the whole time; on dropping to a narrow layout the same
effect keeps it open only while the query has text, and otherwise it is toggled by `ArticleListTopBar`'s
search icon (`onSearchClick` → `setSearchBarVisible(true)`) and the expanded bar's own back arrow
(`onExitSearch` → `homeBackAction`'s `CloseSearchBar` case → `setSearchBarVisible(false)`). Its purpose
is exactly the gap between "the query still has text" and "the bar is currently open": closing the
bar at a narrow layout must show the filter's own list again without erasing the query, so a later
tap on the search icon re-shows the same results — `searchActive` requiring both is what makes that
true. `HomeViewModel.pendingSearchFocus` is a latched `StateFlow<Boolean>` rather than a one-shot
event: a request to focus the field is raised in the same click that opens the bar, so the composable
that will own the field hasn't composed yet, and a `SharedFlow` with no subscriber yet would drop the
request silently. The latch stays set until the field that gains focus consumes it
(`consumeSearchFocusRequest()`), and `setSearchBarVisible(false)` drops an unconsumed request, so a
stale one can never steal focus from an unrelated field later.

**Search's own scope is the currently selected filter, not always every feed.** Selecting a
different feed/folder/tag while a query is active re-scopes the *same* search immediately
(`_rawSearchResults` combines `_filter` alongside the debounced query); switching to "All Feeds"
searches everywhere. `FtsSearch.articleScopeSql` builds the `WHERE`-clause fragment for each
`ArticleFilter` variant, matching `articles.sq`'s own `watchAll`/`watchStarred`/`watchByFeed`/
`watchByTag`/`watchByFolder` queries row-for-row — including their existing asymmetry (`Starred`
and `Feed` don't join `feeds` at all, so an unsubscribed feed's starred articles/own articles still
show under those scopes; `All`/`Tag`/`Folder` do). See "FTS5 Handling" in `sync-architecture.md` and
`db-schema.md`'s own `articles_fts` section for the query mechanics this composes with.

**Nothing about ending a search restores anything.** Clearing the query (or, at a narrow layout,
closing the bar) simply switches `ArticleListPane`'s content back to the filter's own list —
`selectFilter` and `setSearchQuery` are independent of each other (switching filters never touches
the query; changing the query never touches the filter), and `_pinnedReadStates` is deliberately
shared between the filter's own list and its search results rather than cleared on a query change,
so an article read from inside a search stays visible under unread-only exactly as if it had been
read from the plain list.

`ArticleListPane` therefore renders one continuous composable regardless of `searchActive` — no
early `return`, and no per-branch (un)mounting the way `PaneLayout.Single`'s `NarrowPaneRow` panes
get. Its `baseListState`/`searchListState` (two independent `LazyListState`s) and `lastFilter` are
all declared unconditionally at the top, so switching in and out of search never disposes either
list's scroll position — a round trip through search leaves the filter's own list exactly where it
was, with no snapshot/restore step.

**Swiping away from an article and straight back returns to where it was being read**, rather than to
its top: the reader keeps the immediate neighbours on either side ready, so the one just left is still
exactly as it was. That memory covers one article in each direction and lasts as long as the reader
stays on screen — swiping two or more articles away and back, going back to the article list, or
rotating the device between phone and tablet width all start the article from the top again, as does
reopening it later. Dragging past either end of the list still moves the content a little before
springing back, so the boundary is felt rather than the gesture simply doing nothing.

#### iOS

The iOS / iPadOS app is the SwiftUI app, so this Compose layout does not apply to it. See "Apple Native
Apps (SwiftUI)" below for its own layout.

### Optimistic read/star pins

`HomeViewModel._pinnedReadStates`/`_pinnedUnstarredArticles` are how the article list avoids
shifting under the user the instant they act on it: selecting an unread article marks it read in the
DB asynchronously (`dbWriteDispatcher`), but the row must show as read *now*, and — under
unread-only — must not simply vanish from the list before the next filter switch. The `articles`
combine resolves each row's `is_read`/`is_starred` from the pin when present, falling back to the
raw query's value otherwise.

A read-state pin holds the *confirmed value in either direction* — a *read pin* or an *unread pin*:
"mark as unread" (`setRead(read = false)`) overwrites it with an unread value rather than removing
it. Until that write lands the raw query still says "read", so without the pin an unread-only list
would have no reason to keep the row. The reader's pager, which pages through `pagerArticles`, would
then collapse to the selected article and rebuild every page it holds, visibly reloading the open
article. The starred pin works the same way (`setStarred`).

Under unread-only, a row with a read pin is kept by its membership in the pin alone ("currently
unread enough to show"), while a row with an unread pin is shown on its own resolved
`is_read == 0`. Unlike a read pin, an unread pin only corrects a row the raw query still returns and
never re-adds one it has dropped (say, an article unstarred elsewhere while browsing Starred). For
the selection this means, by design, that a selected article which has already left the filter's
query (kept on screen until then by its read pin) leaves the list once it is marked unread, while
the reader keeps showing it.

These pins are therefore a deliberately optimistic cache that can outrun the DB by design — but
nothing about setting one re-checks that the DB actually caught up, so without revalidation a pin
could hide an external change (another device's sync propagating a "mark unread"/restar, or a
deletion of an unstarred article) forever, not just for the brief window the write is in flight for.

`HomeViewModel.reconcilePinnedArticlesAndSelection` closes that gap: it runs on every write to `articles` (via
an `articleChangeSignal` collector), revalidating every pinned id — and the current selection's own
cached flags — against `ArticleRepository.aliveArticleFlags` in one query, dropping (or, for the
selection, refreshing) anything whose article is gone or whose flags no longer match what was
pinned. The selection's own read-state pin (the cursor's, while a newer selection is still loading
its body) is likewise refreshed rather than dropped while its article is alive, so an external
"mark read" of an article the user just marked unread cannot take the open article out of an
unread-only list (and the reader's pager). The reconcile's flags read is
deliberately routed through `dbWriteDispatcher`, the same serial
(`limitedParallelism(1)`) dispatcher every pin-setting call site (`selectArticle`/
`toggleRead`/`toggleStar`/`markAllRead`) dispatches its own DB write to — and
every one of those call sites dispatches that write *before* updating the pin/selection, never
after. Since the pin/selection fields are `MutableStateFlow`s, observing a given pin here implies
(by the flow's memory-visibility guarantee) that the write which justified it was already enqueued
onto `dbWriteDispatcher`; routing this read through the same FIFO dispatcher then guarantees it runs
*after* that write lands, so this function can never mistake a still-in-flight optimistic write for
an external change and drop a pin that is actually still correct. This is a real hazard only under
genuine multi-threaded dispatchers (`Dispatchers.Default`), not something the existing single-
scheduler test suite can reproduce directly — the invariant is enforced by code review and the
comments at each call site, not a dedicated race test.

The reconcile skips any pin added or replaced after its snapshot (compared by identity). Its flags
were read before the write that justified such a pin was enqueued, so they have no verdict on it,
and a rapid read/unread/read sequence cannot have its newest pin dropped for a not-yet-landed DB
value.

**A write that fails** (see "Local Write Failures" in [error-design.md](error-design.md)) is reported
rather than thrown, and its optimistic state is undone by `revertFailedArticleWrite`: the articles'
flags are re-read through `dbWriteDispatcher` — behind every write queued so far — and each article's
read-state and unstarred pins, the selection (`_selectedArticle`, `_pendingSelectedRow`) and its
read/star intent (recorded anew, so a selection still loading its body lays the DB's value over its
row) take the DB's value for the flag that write set. Pins are replaced with fresh instances rather
than dropped, so a row shown only through its pin does not vanish from an unread-only or Starred
list; an article no longer alive loses its pins, as in the reconcile. Search results showing are
re-run. All of this applies only to articles whose latest write of that kind is still the failed one
(`ArticleWriteGenerations`, one per flag, stamped by every read or star write): an article the user
has acted on again since is left to that newer action. The revert waits until the call site has set
its pins (`ArticleWrite.register`), so it can never run ahead of the state it undoes; if the re-read
itself fails, only the pins that write set (still the very instances) are dropped, and the next change
to `articles` reconciles the rest.

A same-filter re-selection leaves both pins, the selection, and the cursor untouched
(`selectFilter`'s early return above): the article list is always either an on-screen pane
(`Triple`/`Dual`) or the one pane a narrow layout keeps on screen except while reading (`Single`), so
re-selecting the active filter never enters a list that would have to start afresh. A genuine filter
change clears `_selectedArticle` along with
both pins on every path that reaches it, which matters for the pins' own sake — left set,
`HomeViewModel.retrimPinnedReadStates` would simply re-seed the read-state pins from it the
next time the user toggles unread-only back on, defeating the reset entirely.

`retrimPinnedReadStates()` re-trims `_pinnedReadStates` down to its unread entries plus
the current selection (if it is read). Unread entries never keep a row on screen by membership, but
their "mark as unread" write may still be in flight, and dropping one would let an unread-only list
lose the row until that write lands. The selection's pin is decided inside one `update`, against the
map being updated, so a re-trim composes with a concurrent reconcile pass. A pin that pass dropped
since stays dropped, and an existing pin is kept as it is: it is never re-created from the
selection, which the pass refreshes only after the pin. Whether the selection is still visible (a sync
merge may have deleted it; a starred article stays visible even when deleted — see `articles` in
[db-schema.md](db-schema.md)) is checked afterwards, by a read on `dbWriteDispatcher` rather than on
the calling (main) thread, so a write lock held by a merge never stalls the UI; the pin of a selection
no longer visible is then dropped, but only if it is still the very pin the re-trim kept.

Every call site that runs it is a moment the read-state pins are expected to have accumulated
entries worth dropping: turning unread-only on (`setUnreadOnly`), either side of a refresh
(`HomeRefreshController`: before the cycle starts, and as soon as its refresh stage ends — not after
the sync that follows, so an article read while that sync is still running keeps its pin) or of a
manual sync (each `ManualSync.runs` edge, so a sync
started from the settings screen counts too), and the View menu's explicit "Hide Read Articles"
command (`HomeViewModel.hideRead`) — the one call site the user triggers directly, for pulling
a list that's drifted from strictly-unread back to it without leaving unread-only itself. `hideRead`
gates on `canHideRead` (a `StateFlow` combining `unreadOnly`, the list currently on screen — search
results while searching, the filter's own list otherwise, the same resolution `pagerArticles` uses
— and the selection), so the action is a no-op once no read row other than the selection is left on
screen.

**Article list modes.** `HomeViewModel.mode` is an `ArticleListMode` (`All` / `Unread` / `Starred`,
`presentation/home/ArticleListMode.kt`), one of three rather than two independent toggles — see
`external-spec.md` §7 for why. It is derived from three pieces of state: the persisted `_unreadOnly`
(`lastUnreadOnly`) and `_unreadOnlyStarred` (`lastUnreadOnlyStarred`, read only under the Starred
filter), plus `_starredMode`, which is session-only and never persisted. `selectFilter` keeps
`_starredMode` across every filter switch, `ArticleFilter.Starred` included: there
`starredModeEnabled` is false and `articleListModeFor` ignores it, and `setMode(All/Unread)` leaves
it as it was, so leaving the filter returns to the mode it was entered with. Like unread-only, starred mode narrows in memory over the
filter's raw query result (and over search results) — `articles`' combine filters on `is_starred`,
keeping a row by its unstarred pin the way unread-only keeps one by its read pin — so changing mode
never re-runs the list query. `setStarred` pins an unstarred article whenever the Starred filter or
starred mode applies, `setMode(Starred)` drops the pins left from before, and `markAllRead` under
starred mode or the Starred filter marks exactly the rows shown, through the same id-list path
search uses (the Starred filter can still show an article just unstarred, which its own query no
longer reaches). Since the list catches up with a filter or mode switch asynchronously, `markAllRead`
acts only once the rows on screen belong to the current filter and mode (`ListScope`), and does
nothing if the selection moves on again before then. Every route —
the toolbar's mode menu on both UIs, the View menu (`computeMenuUiState`'s `listMode` /
`starredModeEnabled`) and its ⌘/Ctrl+1–3 accelerators — calls `setMode`. Which items those menus
check is likewise one shared rule, `listModeChecked`: the current mode, plus Starred under the
Starred filter (checked and disabled there — see below); the menu bar reads it as
`MenuUiState.starredModeChecked`, and both UIs' toolbar menus call it directly.

What the user sees of the modes, beyond `external-spec.md` §7's summary:

- Choosing the current mode again changes nothing. The pop-up button is filled whenever the mode
  narrows the list. On Windows, Linux and the Compose macOS build its own menu shows the same
  ⌘/Ctrl+1–3 keys; on iOS / iPadOS, where the toolbar has no room for the mode's name, it shows a
  filter icon alone (filled while the mode narrows the list), which reads as a menu by itself. There it
  leads the trailing cluster, ahead of Mark All as Read, on every iOS version: it is a view option, and
  an iPhone's leading edge holds the back button. It is not a `.navigation` item, whose side the system
  picks (iOS 26 put it leading, iOS 27 trailing). macOS shows the mode's name and keeps the button at
  the column's leading edge.
- Starred mode cannot be chosen while the subscription list's own Starred item is selected, which
  already shows nothing else and is the only place starred articles of an unsubscribed feed remain.
  Selecting that item does not leave Starred mode: going back to a feed, folder, tag or All Feeds shows
  it starred again. There Starred is shown **checked and disabled**, beside the All or Unread check that
  still chooses among the starred articles, and the toolbar's button names that All or Unread. This is
  the one place two of the three are checked at once — a deliberate exception to their being mutually
  exclusive: a list of starred articles only, with Starred unchecked in its own menus, would read as if
  Starred did not apply there.
- An article unstarred while in Starred mode (or under the Starred item) stays in the list until the
  selection or the mode changes, and "Mark all as read" marks only the articles shown.
- A Starred-mode list with nothing in it says so, with a button that shows all articles again.

### Refresh indicators and pull-to-refresh

`external-spec.md` §9 summarizes these; "Refresh feedback" there sets which feedback each kind of
refresh gets.

**Pull-to-refresh** works on Android at every width (including the 3-pane layout a large tablet
reaches) and in the native iOS / iPadOS app, using each platform's own indicator (Material 3's
pull-to-refresh on Android, the system refresh control on iOS); desktop has no pull gesture. Unlike
Refresh All, a pull refreshes only the feeds behind the list currently on screen:

| Selected in the feed list | Feeds a pull refreshes |
| --- | --- |
| All Feeds / Starred | Every feed (starred articles can come from any feed) |
| A feed | That feed alone |
| A folder | The feeds filed in that folder |
| A tag | The feeds carrying that tag |

- A selection that covers no subscribed feed at all (an empty folder or tag) finishes at once, fetching
  and syncing nothing. The gesture works on an empty list too, but is disabled while search results are
  showing — pulling a result list isn't a request to refresh the feeds behind it — and while there are
  no feeds at all.
- As with Refresh All, a pull is followed by a cloud sync when one is connected, but the indicator
  stays up only until the feeds have been refreshed — not through that sync, whose progress the sync
  button's spinner shows. On iOS, where the system starts the refresh the moment the pull crosses its
  threshold, the indicator also stays up for at least about a second.
- A pull made while a refresh or sync is already running starts nothing new. While feeds are being
  refreshed the indicator stays up until that refresh finishes; while only a sync is running it ends at
  once. When what is running is an automatic refresh, the pull joins it, so on iOS its result still
  appears in the status described below. A pull that joins the startup cycle while it is still syncing
  (that cycle syncs first and refreshes second) keeps its indicator until the cycle's refresh has
  finished, since that refresh is the one answering the pull. Selecting another item in the feed list
  while a pull's indicator is up leaves no indicator over the newly selected list; the refresh itself
  carries on.
- On Android the same refresh is also reachable as a TalkBack custom action on the list ("Refresh this
  list") and with Ctrl+Shift+R while the article list is on screen — not while a phone-width screen
  shows the reader alone, and not while the feed-list drawer covers the list. On desktop the same chord
  is Feed ▸ Refresh, which refreshes only the selected feed: a different action on a different
  platform, not two routes to one action. The native iOS app has no non-gesture route to this scoped
  refresh; an iPad's hardware keyboard reaches the Feed menu's Refresh All (⌘R) and Refresh (⌘⇧R, the
  selected feed alone) instead — likewise different actions.
- On iOS the sidebar can be pulled down as well, and that pull is Refresh All: it refreshes every feed
  whatever is selected, followed by a cloud sync when one is connected, with the indicator staying up
  until the refresh has finished (not through the sync); it is disabled while there are no feeds. It takes the place of a Refresh All
  button in the iOS navigation bar, as Mail's mailbox list is refreshed. Android's feed-list drawer has
  no pull (it is a modal surface laid over the article list and keeps its refresh button in its
  header), and neither does the macOS sidebar, which keeps its toolbar button.

**iOS refresh status.** iOS shows a refresh the user started in the toolbar's status area — the centre
of the bottom bar, where Mail says "Checking for Mail…" — in both the sidebar and the article list:

- Refreshes the user starts while another is still running (a feed's Refresh during a pull, say)
  count as one check: the spinner stays until the last has finished, and the result counts them all.
  A pull or Refresh All made while an automatic refresh is running joins it and shows its result, as if
  it had started it. One made while only a sync is running, or while the user's own refresh is already
  running, adds no result of its own.
- The count covers the feeds just fetched; articles a sync brought in from another device are not
  counted.
- A sync on its own (the sync button, or the automatic sync after reading) never shows there: its
  button's spinning icon is its feedback. Idle shows nothing, not a last-updated time, so the bar
  leaves the room to the list.
- The status is never drawn as a pull indicator started by the app itself, which would pull the list
  down unasked, and VoiceOver is not told when it changes.

**Per-feed refresh spinner.** Every feed a refresh covers shows its spinner from the moment the
refresh starts — including while the feed waits its turn to be fetched — until its own new articles
have landed, so the spinners clear one by one and the unread count updates as each goes
(`FeedRepository.refreshingFeedIds`; see [background-update.md](background-update.md)). The spinner
sits inside the icon's own slot, and the unread count and error indicator stay as they are. A
collapsed folder shows it while any of its feeds does; an expanded folder, a tag, All Feeds and Starred
show none (the toolbar's refresh spinner covers the refresh as a whole).

## Apple Native Apps (SwiftUI)

The macOS and iOS/iPadOS apps are native SwiftUI apps that share their logic through `:shared`
(`external-spec.md` §2). This section records the decisions the shared Kotlin code and the rest of
these docs are built around.

### Distribution and coexistence

- **Only the SwiftUI app is distributed to users on macOS.** The GitHub Release's macOS assets
  (`Keryx-<version>-macos-arm64.{dmg,zip}`, `release.yml`'s `package-macos` job) are the SwiftUI app;
  the Compose Multiplatform macOS build is no longer released and stays in the repo for local and CI
  verification only. Windows, Linux and Android keep the Compose app.
- **An installed Compose macOS app moves to the SwiftUI app through its own in-app updater.** It
  picks up the same `.zip` (the asset name did not change, and the bundle passes the Compose
  updater's checks — see "In-App Update" in [background-update.md](background-update.md)) and
  replaces itself with the SwiftUI app, which then updates through Sparkle. Its data is left where it
  was and not carried over (see "The two apps do not share data" below).
- The SwiftUI app ships through **both the Mac App Store and Developer ID** (GitHub Releases +
  Sparkle). Both builds are sandboxed with the same entitlements apart from Sparkle's exception, so
  there is one code path; the Developer ID build adds Sparkle, which the App Store build must not
  contain (guideline 2.4.5(vii)). The App Store build is therefore a target of its own,
  `KeryxMacAppStore`, since linking is decided per target and a build configuration could not drop
  Sparkle (see "The `appleApp/` Xcode project" below for how the two share their definition).
  - **Where Sparkle sits today.** It is linked into the `Keryx` target's macOS build only
    (`project.yml`'s package dependency is filtered to macOS, so the iOS build never sees it, and
    `KeryxMacAppStore` does not declare it). That target leaves `Update/` out of its sources, and
    the `MAC_APP_STORE` compilation condition removes the updater's call sites, so the App Store
    build has neither control below. `Update/AppUpdater.swift` wraps it for the two controls the app
    has: the app menu's "Check for Updates…" and the General tab's automatic-check toggle (the
    setting itself lives in Sparkle's own `UserDefaults`, not in `LocalSettings`). `AppModel` holds
    it outside the SDK, so the menu item also works on the startup-failure screen — a database that
    a newer build already migrated is cured by updating. It builds `SPUUpdater` itself, with a user
    driver that is Sparkle's standard one except for one message: when a check the user started
    cannot read the feed (a 404 in the window after a release is published and before its macOS job
    attaches `appcast.xml`, or being offline), it says so and what to do (`UpdateCheckFailure`),
    instead of Sparkle's generic error. A scheduled check shows nothing on failure — Sparkle only
    reports errors to a user who knows a check is running.
  - **It is on in Release builds only.** `Config/Shared.xcconfig` sets `SPARKLE_PUBLIC_ED_KEY`
    (the Info.plist's `SUPublicEDKey`) for the Release configuration alone. While it is empty — a
    Debug build, unless `Local.xcconfig` sets it — the updater never starts, so the app makes no
    update request and both controls are disabled. The feed is the `appcast.xml` asset of the
    latest GitHub Release (`SUFeedURL`).
  - **Sandbox.** The Developer ID build signs with `Keryx-macOS.entitlements` — the iOS file plus
    the mach-lookup exception a sandboxed Sparkle needs to reach its installer
    (`SUEnableInstallerLauncherService` in the Info.plist). The App Store build has no Sparkle to
    need it, so it signs with the iOS file itself. Keep the two files' shared entries in step. The
    Developer ID build also sets its run path to `Contents/Frameworks`; the default only fits iOS
    and the app would fail to launch with "Library not loaded: Sparkle.framework".
- **The Mac App Store and Developer ID builds are the same app to the system.** They share the
  bundle ID (`works.merc.keryx`, which App Store Connect also requires for iOS and macOS to share one
  app record) and so the sandbox container, including the database. Since macOS 14 the system
  admits an app to its container by its code signature's designated requirement, and Xcode signs
  the App Store and Developer ID variants with designated requirements that accept each other, so
  either build opens that container without a prompt. A new schema a Developer ID build migrated
  that database to therefore stops an App Store build still waiting on review from opening it
  (`DatabaseTooNewException`) until that build catches up. A local Apple Development build has a
  different designated requirement, so macOS asks before letting it into the container, and
  denying that at launch keeps the build from launching.
- **The internal Compose macOS build and the SwiftUI app are never run at the same time.** They
  share the bundle ID (`works.merc.keryx`) and the OPML document types. Launching one through
  LaunchServices (Finder, `open`) while the other is running just activates the running one.
  `./gradlew :composeApp:run` bypasses LaunchServices and cannot detect the SwiftUI app, so not
  running both is an operating rule, not an enforced one.
- **The two apps do not share data.** The SwiftUI app is sandboxed, so its container
  (`~/Library/Containers/works.merc.keryx/Data/...`) is a different filesystem location than the
  Compose build's `~/Library/Application Support/Keryx`, and there is no migration between them —
  a deliberate decision, not a gap: the two remain independent installs indefinitely, and the
  Compose macOS build stays available for internal/development use after the SwiftUI app ships
  (see the bullet above). Each app's own `PRAGMA user_version` guard (see "DatabaseDriverFactory"
  above) exists for the ordinary case of two builds of the *same* app disagreeing on schema
  version, not for cross-app access, since neither app ever opens the other's database file.
- **The SwiftUI app does not register the `keryx://` scheme.** It has no use for it: OAuth is
  driven by Swift's own `ASWebAuthenticationSession` with each provider's own callback scheme (see
  "Apple targets in `:shared`" below), never the custom-URI redirect desktop/Android use. Only the
  Compose build owns `keryx://`.
- **The two apps never write to the same Keychain item.** Sharing one would let either app's
  disconnect (which also revokes the provider's refresh token) silently break the other's sync, and
  the Compose build predates the SwiftUI app owning this bundle ID at all. Both use the same
  service name, `works.merc.keryx` (`KEYCHAIN_SERVICE` in `data/cloud/KeychainCoordinates.kt` on
  the Compose side), and the same per-provider account — what keeps them apart is the store, not
  the name: the SwiftUI app stores every item in the **Data Protection Keychain**
  (`kSecUseDataProtectionKeychain`, gated on the `keychain-access-groups` entitlement) rather than
  the ordinary login Keychain the Compose build's `security` CLI reads and writes, a separate store
  the Compose build cannot reach at all. That separation therefore rests entirely on the SwiftUI app
  passing `useDataProtectionKeychain = true` to `KeryxSdk.start`: with `false` (the parameter's
  default, meant for tests) it would land in the login Keychain on exactly the Compose build's
  items. The Compose build's own service name is deliberately left unchanged, so its existing
  users' tokens need no migration. See
  "Token Storage" in [sync-architecture.md](sync-architecture.md) and
  `data/cloud/KeychainTokenStorage.kt`'s own doc.

### Shared Kotlin code

The SwiftUI app consumes the shared Kotlin code as a Kotlin/Native framework. UI stays per
platform:

- **Shared** (Kotlin, UI-framework-free): core, data, domain, the SQLDelight schema, and the
  *state holders* behind the screens — the filter, the selection, the article list, unread-only,
  hide-read, sort order, search query and results, the new-article count, unread counts, and every
  action on them. These implement `external-spec.md` behavior directly, so writing them twice would
  let the two apps drift.
- **Per UI**: pane layout and focus (`HomePane`, the focused pane, pane widths), keyboard event
  handling (each UI maps its own key events onto the shared shortcut table, `presentation/home/HomeShortcuts.kt`),
  window restoration, and all rendering. Search-bar visibility is an input the UI sets on the shared
  state (it decides whether a query is showing results), not state it owns. SwiftUI covers these
  with `NavigationSplitView`, `@FocusState`, `@SceneStorage` and its own window restoration; the
  Compose app keeps its own implementations. On an iPhone the collapsed stack's column (sidebar,
  article list or reader) is kept in `@SceneStorage`, so a relaunch after iOS terminated the app in
  the background reopens on that column from the first frame — the reader only together with the
  article `HomeViewModel` restores as selected, otherwise the article list
  (`Home/CompactColumnRestoration.swift`). `HomeObservable` mirrors that restored selection in its own
  init, so it is already there on the first frame the check runs against; `Home/HomeRestoration.swift`
  decides when the restored state is used and withdrawn. Quitting from the app switcher discards scene
  storage, so that launch starts at the sidebar. The reader's scroll position in the selected article is
  kept the same way (article id plus a fraction of the scrollable height, `Home/ReaderScrollPosition.swift`)
  and applied once that article's document has loaded, through the same restore the WebContent
  recovery uses (see "The SwiftUI reader reloads its document when WebKit's content process dies"
  below). It is offered only to the selected article's own page, never to the neighbours kept ready
  for a swipe, and only until the user selects another article or moves the stack — the restored
  selection arriving is not such a change. No
  `local_settings` key is involved. Pane widths follow each platform's input: the macOS app
  saves the widths the dividers are dragged to and restores them, like desktop, while the iPad app,
  like Android's touch layouts, asks for the default widths every time and saves nothing, leaving
  `NavigationSplitView` to fit them into the screen without going below each column's minimum.
- Swift observes the shared state holders' `StateFlow`s through a thin `@Observable` adapter.
- **Localized text is resolved in the UI layer, never in shared code.** Shared code emits
  message IDs plus arguments. The Compose app resolves them through Compose Resources, and the
  SwiftUI app through a String Catalog generated from the same `strings.xml` files, so the two
  locales keep one source. The Info.plist usage descriptions (the local-network permission prompt's
  text) are generated from them too, into `InfoPlist.xcstrings` — see "String Catalog for the Apple
  app" in [build.md](build.md).

### Apple targets in `:shared`

`:shared` builds for `macosArm64`, `iosArm64` and `iosSimulatorArm64` (Apple Silicon only, like
the macOS release; `lifecycle-viewmodel` has no `macosX64` variant) and assembles the static
**`KeryxShared` XCFramework** (`./gradlew :shared:assembleKeryxSharedReleaseXCFramework`). The
source sets are wired by hand (the custom `jvmCommonMain` disables Kotlin's default hierarchy
template): `appleMain` → `macosMain`/`iosMain`, and `appleTest` → `macosTest` for tests.

The Apple actuals use system libraries only: CommonCrypto (SHA-1/SHA-256), Security (random
bytes, Keychain), zlib (gzip), Foundation/POSIX (files), AppKit/UIKit (open a URL), and the system
sqlite3 — through SQLDelight's `NativeSqliteDriver` for the app database, and
`platform/RawSqliteConnection.kt` (SQLiter's sqlite3 bindings) for the ATTACH merge and the
transport files, which need one dedicated connection. **No bundled SQLite**: FTS5 with the
trigram tokenizer is present in the system SQLite of every supported OS version
(the oldest checked is iOS 17.0's 3.39.5, so nothing newer can be relied on), verified by `appleTest` on macOS and the iOS simulator. Tokens go to the Data
Protection Keychain (`data/cloud/KeychainTokenStorage.kt`; readable after first unlock, no
plaintext fallback — see "Token Storage" in [sync-architecture.md](sync-architecture.md) for the
service/account and how it stays apart from the Compose build's items, and "Distribution and coexistence" above). Google Drive is offered once an Apple-type
("iOS") OAuth client (no client secret) is configured for it via `AppleBuildConfig.GOOGLE_DRIVE_CLIENT_ID`
— gated the same "empty id hides the option" way as every other provider — and, unlike Dropbox/
OneDrive's shared `keryx://oauth2/callback` redirect (a scheme the Apple app itself never registers
— see below), uses that client's own reversed-client-id custom scheme
(`com.googleusercontent.apps.<id>:/oauth2redirect`); see sync-architecture.md's "Google Drive on
Apple". The in-app updater (`updateModule`) is not installed: the App Store or Sparkle update this
app.

Every provider's connect flow still builds its authorize URL and redirect URI exactly as desktop
does (`OAuthConnectFlow` + `CustomUriRedirectTransport`), but the Apple app never opens a browser
and never registers a custom URI scheme with the OS: `KeryxSdk.start`'s `openAuthorization` closure
supplies an `AuthorizationLauncher` that hands the URL straight to Swift, which opens an
`ASWebAuthenticationSession` — `domain/schemeOf` derives that session's required
`callbackURLScheme` from the connect flow's own redirect URI, so Swift needs no separate, hardcoded
copy of each provider's scheme. The session's callback URL is handed to `handleOAuthRedirect`
exactly like an OS-routed `keryx://` redirect would be; desktop and Android are unaffected
(`AuthorizationLauncher` defaults to opening the system browser, their existing behavior).

**App Transport Security.** The SwiftUI app's Info.plist sets `NSAppTransportSecurity` →
`NSAllowsArbitraryLoads` (`appleApp/project.yml`). Feed URLs are chosen by the user and some servers
only offer plain `http://`; `external-spec.md` §10 says an explicit `http://` is honored, and
without the exception the Darwin engine (feeds), the favicon fetch and the reader's `WKWebView`
(images, embeds) would all fail with `-1022`. `NSAllowsArbitraryLoadsInWebContent` is deliberately
**not** set as well: on iOS 10+/macOS 10.12+ its presence makes the OS ignore
`NSAllowsArbitraryLoads`. App Review requires a justification for this key; the review notes live in
`distribution/app-store/`. Keryx's own traffic (cloud sync, OAuth) stays HTTPS-only in code.

### The `appleApp/` Xcode project

`appleApp/` holds the SwiftUI app, sitting beside `composeApp/`/`androidApp/`. The `.xcodeproj` is
never committed — **XcodeGen** generates it from `appleApp/project.yml` (`xcodegen generate`), the
same way SQLDelight/Compose Resources generate code from their own source files elsewhere in the
repo. One target, `Keryx`, covers iOS and the Developer ID macOS build
(`supportedDestinations: [macOS, iOS]`); there is no separate iOS target to keep in sync.
`KeryxMacAppStore` is the same macOS app without Sparkle (see "Distribution and coexistence"
above). Both are built from `project.yml`'s `KeryxApp` target template and add only what is theirs
alone, so a setting that must not reach the App Store build, such as a `[sdk=macosx*]` entitlements
override, stays out of the template. Both embed `KeryxShare`, the share extension (iOS and macOS, see
"Links sent to Keryx" below).

```text
appleApp/
  project.yml                 XcodeGen's source of truth
  Scripts/                    build-shared.sh (prebuild of the app and the extension: the XCFramework and the string catalog), verify-store-requirements.sh
  Config/                     Shared.xcconfig (includes ../Local.xcconfig, which is gitignored)
  Keryx/
    App/                      KeryxApp, AppModel (owns KeryxSdk), StartupGate, the startup waiting and failure views
    Bridge/                   StateFlow -> @Observable adapters
    Home/                     the feed list, article list and reader
    Settings/, Setup/         settings tabs, first-run setup
    Platform/                 L()/LF() string lookup, OAuth session, background refresh, badges, VoiceOver
    Update/                   the Sparkle updater (macOS)
    Resources/                assets, app icon, PrivacyInfo.xcprivacy
  KeryxShare/                 the share extension: ShareViewController (the app's Add feed sheet on ShareExtensionSdk), its entitlements and PrivacyInfo.xcprivacy
  KeryxTests/                 Swift Testing, a standalone (non-hosted) bundle
```

- **Consuming `:shared`**: `project.yml`'s `dependencies:` links the prebuilt
  `KeryxShared.xcframework` into the app and the share extension (`embed: false, link: true` — appropriate for a *static* framework,
  which has nothing to embed at runtime). This is XcodeGen's native framework-dependency mechanism,
  not `FRAMEWORK_SEARCH_PATHS`/`OTHER_LDFLAGS -framework` (which only resolves a bare `.framework`
  bundle, not an `.xcframework`'s per-platform slices) and not Kotlin/Native's
  `embedAndSignAppleFrameworkForXcode` convenience task (built for live-embedding a *dynamic*
  framework into a single-platform target; it does not resolve against this repo's
  `supportedDestinations`-grouped multiplatform target at all). A `prebuildScripts` entry
  (`Scripts/build-shared.sh`) runs `:shared:assembleKeryxSharedReleaseXCFramework` and
  `:composeApp:generateStringCatalog` before every build, so the Xcode project always links the
  current Kotlin source — **always the Release XCFramework variant**, even for an Xcode Debug
  build of the Swift app, since there is no separate debug slice wired in `project.yml`.
- **Signing and entitlements**: `Keryx/Keryx.entitlements` declares `app-sandbox`, `network.client`,
  `files.user-selected.read-write`, and `keychain-access-groups`
  (`$(AppIdentifierPrefix)works.merc.keryx`, the Data Protection Keychain access group — see
  "Distribution and coexistence" above). iOS and `KeryxMacAppStore` sign with it; the `Keryx`
  target's macOS build signs with `Keryx/Keryx-macOS.entitlements` instead. **A sandboxed
  entitlement can only be signed by a real identity and team** — Apple Development (local builds),
  Apple Distribution (the App Store builds) or Developer ID Application (the Developer ID build);
  ad-hoc signing (`CODE_SIGN_IDENTITY=-`) fails even under `CODE_SIGN_STYLE=Manual` ("requires a
  provisioning profile"), so there is no way to produce a runnable, entitled build without one.
  `Config/Shared.xcconfig` sets ad-hoc/no-team defaults and then `#include?`s a gitignored
  `Local.xcconfig` (templated by `Local.xcconfig.example`), so a developer's own team overrides
  cleanly without touching the committed config. CI has no team available, so it builds with
  `CODE_SIGNING_ALLOWED=NO` instead — this compiles and links but never codesigns, so it verifies
  the build only, not a runnable sandboxed app (see `docs/testing.md`).
- **Links sent to Keryx.** `KeryxShare` (`works.merc.keryx.share`, a `com.apple.share-services`
  extension) takes a shared web URL, or else shared text, picks the URL out (`extractSharedFeedUrl`, as the app does for
  Android's share) and shows the app's own `Home/AddFeedSheet.swift` (with `Bridge/AddFeedObservable.swift`,
  `Home/NotificationMapping.swift` and `Home/KotlinSendableBridging.swift`), previewing as it appears. It links
  `KeryxShared` but starts none of the app: `sdk/ShareExtensionSdk.kt` builds an `AddFeedController` on
  `domain/AddFeedPreviewer` and `FeedFetcher.fetchForPreview` — the preview the app's `AddFeedPreviewResolver` delegates
  to — with no Koin, database or sync (about 65 MB in a Debug build on the Simulator, against an iOS share extension's
  limit of about 120 MB). A confirm hands the chosen URLs to Swift with the address they were previewed from (`onConfirmed`, fed by
  `AddFeedController`'s `beforeSubscribe` from the state subscribing started in, with `https://` added to one typed with
  no scheme, since the app opens only an http(s) link; `submit()` then reports success), which
  leaves them, with that address, in an inbox in the App Group container (`group.works.merc.keryx`, which app and
  extension both carry) as a *confirmed subscription*; when the preview fails, "Send to Keryx" leaves the URL there as
  a *link* instead. Either way it then posts the Darwin notification `group.works.merc.keryx.sharedLinks` (a sandboxed
  process may post only names under its App Group). The inbox is `Keryx/Platform/SharedLinkInbox.swift`. Each share is one file,
  written under a hidden name and renamed into `Inbox/`. The app claims files by renaming them into
  `Claimed/`, so a share written while it reads is taken whole or left for the next claim, never lost or
  taken twice; it shows the latest — by a sequence number each share takes under an exclusive `flock` in
  the container, not by the clock, which can be set back — and the older ones go with it. The claimed names are recorded as delivered in the app's `UserDefaults` only once Home's
  `AddFeedRequestPresenter` takes the link, so one claimed before the app ended is claimed again; a
  delivered file whose deletion fails is never shown again, and its deletion is retried at the next
  claim. The highest sequence delivered is kept as a mark (`SharedLinks/delivered-sequence` in the container, which a
  share whose sequence file is lost numbers itself after, and a copy in the app's `UserDefaults`): a share at or below it
  — an older one whose read failed before a newer one was delivered, say — is deleted as it is claimed rather than shown
  after the newer one, and a delivered file is deleted only once the container's mark covers it. A share that holds no link (`extractSharedFeedUrl` finds none) is deleted as it is claimed and never
  replaces one that does; the extension already declines text with no `http(s)://` in it, saying so. The app claims
  whenever it comes to the front (iOS's `scenePhase == .active`, macOS's
  `didBecomeActiveNotification`), never on a background launch. A `feed:`/`feeds:` link arrives through
  `onOpenURL` (`CFBundleURLTypes` in the `KeryxApp` template). Both go through one slot,
  `App/AddFeedLinkDelivery.swift` (on `App/DeliveryAfterStart.swift`, which waits for the app to start and
  delivers the latest value once): the newer link replaces the older, except that a share claimed in the same
  front period (counted by `AppModel.leftFront`) never replaces a `feed:` link, whichever arrived first. A `feed:` link that names no feed (`feedSchemeUrl` finds none) is dropped before the slot, so it never sets a share aside. The "Add feed" sheet hangs on `HomeView`,
  not the sidebar, so it opens at a compact width with the reader showing; every route opens it through
  `SidebarDialogState.openAddFeed`, which, like Compose's `HomeScreen`, keeps what was typed on a plain
  open and starts afresh for a link.

  A confirmed subscription (`Entry.subscribe`) is never shown as a link: `claimLatest` passes it over, before the delivered
  mark or the has-a-link check could drop it. `App/SharedSubscriptionApplier.swift` claims them all (`claimSubscriptions`,
  in sequence order) and subscribes each through `KeryxSdk.subscribeSharedFeeds` (`domain/SharedSubscriptions.kt`:
  at the end of the feeds in no folder, in order, no tag, no new-article acknowledgement). It runs when the app comes to the front
  (beside `takeSharedLinks`, which does not wait for it), on the Darwin notification (`Platform/SharedLinkInboxObserver.swift`;
  macOS hears it in the background too, iOS only while running), when Setup completes, and before iOS's background
  refresh — each only once the SDK has started (`sdkStartup`, since a background launch starts no Home) and Setup is
  done. One run at a time: a call during a run starts one more after it, so an entry is never subscribed twice at once.
  A subscribed entry is discarded (`markApplied`: recorded as delivered and deleted, without raising the delivered mark,
  which would drop an older link still waiting behind Setup). A failed one, except in the background refresh (and, on iOS, a
  run the Darwin notification starts while the app is not in front), is written
  back as a link under a new sequence — its own is at or below the mark once a newer link has been delivered, and would
  be dropped — then discarded, and `takeSharedLinks` runs again if the app is in front, so the sheet opens at once; in
  those runs, or when the subscribe is cancelled, it stays for the next run. It is written back only while no link waits
  to be shown — in the inbox (`hasWaitingLink`) or on its way to the sheet (`AddFeedLinkDelivery.holdsUntakenLink`) —
  since only the latest link is shown and it would replace that one; otherwise it too stays, and is tried again, for a
  later run, so of several failures one opens the sheet at a time. An app that ends between
  subscribing and discarding applies the entry again, so each feed it subscribes leaves a marker,
  `shared_subscribed:<entry>|<url>` in `sync_state`, written in the subscription's own transaction
  (`FeedRepository.subscribeFeedTracked`'s `appliedMarker`, first in the transaction): a URL with its marker is skipped,
  so a feed unsubscribed in between, here or by a sync, stays unsubscribed. The markers of entries no longer in the
  inbox are deleted at the start of each run (`KeryxSdk.forgetSharedSubscriptionsExcept`).

  The extension is built before the app that embeds it, so its own prebuild runs `build-shared.sh` as the app's does.
  It carries the network client entitlement (macOS's sandbox), the app's ATS keys, and DiskSpace (`E174.1`) in its
  privacy manifest for `KeryxShared`'s free-space check; `verify-store-requirements.sh` checks the last two. Signing it
  takes a profile of its own — see `docs/build.md`.
- **Where About lives.** macOS shows it as the app menu's About window (`App/AboutView.swift`); iOS has
  no such menu, so Settings carries an About row (`Settings/AboutSettingsPage.swift`) — the version plus
  the website, project page, contact, terms, privacy policy and licenses links, which App Review
  expects to be reachable inside the app (guideline 5.1.1(i)). Both read the one link list in
  `App/AboutLinks.swift`. It is a page local to the iOS `SettingsView`, not a `SettingsNavigation.Tab`:
  no notification routes to it and the macOS tab bar has no About tab.
- **The SwiftUI reader never navigates the page itself.** `Home/ReaderNavigationGate.swift` answers
  every `WKWebView` navigation: the document's own load and an iframe's own navigation (script-based
  SNS embeds) load in place, whatever URL they target; any click that would replace the top-level
  page (a link in the article, a script-built link, `target="_top"`, `target="_blank"`) opens in the
  external browser through `openInBrowserIfAllowed` (http/https only); a top-level navigation nobody clicked
  (`location`, meta refresh) is cancelled, even when it targets one of the article's links. A click a
  script synthesizes (`a.click()`, a dispatched `click` event) does not count as a click, though WebKit
  reports it as `.linkActivated` just like a person's — otherwise a feed body or an embed could open any
  page externally (or launch another app) as soon as an article is shown or merely preloaded for a
  swipe. `ArticleWebView` installs user scripts in their own content world and in every frame: one
  cancels any link activation whose event is not trusted, and one reports the user's own (trusted)
  clicks, and a link's context menu being opened (for its "Open Link") with the link in its path that
  WebKit would follow (a resource reference such as SVG's `<image>` or `<use>` inside a link counts as
  that link); on iOS, WebKit also names the link a long press opens its menu on (`WKUIDelegate`'s
  `contextMenuWillPresentForElement`), which the page cannot see inside a closed shadow root. The
  gate opens a click only within a second of such a click, wherever it leads (the
  page's own click handler may set that, which a script could equally use, so matching the link would
  only refuse working links), or within 30 seconds of that link's context menu, only once per report,
  and only in the document it came from: the reader drops it when it loads another document, and takes
  none while that load is in flight. JavaScript stays enabled; see "A feed body's own JavaScript runs inside the
  article reader" in [known-issues.md](known-issues.md) for what remains. This keeps the app from
  being an in-app browser, which Apple's age-rating questionnaire would count as unrestricted web
  access. The Compose readers do not apply the main-frame rule. Because WebKit drops a document load
  still in flight when another top-level navigation starts (one the gate refuses included), the
  reader tracks its own load until it commits and loads the document again when a top-level
  navigation is refused or its load fails before then, up to a fixed number of times per document
  (`:shared`'s `presentation/article/ReaderDocumentLoad.kt`) — otherwise the previous article stayed
  on screen while the list showed the new selection.
- **The SwiftUI reader reloads its document when WebKit's content process dies.** iOS may terminate
  the `WKWebView`'s WebContent process while the app is in the background — while the external
  browser a link opened is in front, say — which leaves the reader blank. `ArticleWebView`'s
  `webViewWebContentProcessDidTerminate` loads the HTML it holds again and scrolls it back to where
  the user was. The page reports its scroll position, as a fraction of its scrollable height, to a
  message handler registered in the same content world as the click scripts above (so the page's own
  scripts cannot post to it); once the reloaded document finishes loading the reader scrolls it to
  the last fraction, and re-applies it for a few seconds while the content grows (images arriving),
  stopping at once when the user scrolls, taps or presses a key (`:shared`'s
  `presentation/article/ReaderScrollRestoration.kt`, the same rule as the Compose reader's, on iOS and
  macOS alike). While VoiceOver is running the position is applied once and not re-applied as the
  content grows, since VoiceOver's own scrolling inside the page cannot be told apart from the
  reader's. `Home/ReaderProcessRecovery.swift` allows one such reload per
  document: if the process dies again — before or after the reloaded document commits, so a page
  that crashes WebContent cannot loop — the reader gives up and stays blank. A different document,
  or the app becoming active again, earns a new reload, and a document given up on is loaded once
  more at that activation: the usual termination happens in the background, where the one reload
  may die too, and the reader must not still be blank when the user comes back. That load returns to
  the last position too.
- **The iOS reader's swipe pager is a `UIPageViewController`, not a page-style `TabView`.**
  `Home/ReaderPageController.swift` wraps one and asks for the article either side of the page on
  screen by id (`ReaderPagerPages.id(before:)` / `id(after:)`) on every swipe, keeping only that page
  and its two neighbours alive (`retainedIds(around:)`, which is what lets a swipe one away and back
  keep its scroll position). The page set changes under the reader all the time — the one-page
  fallback becoming the whole list once `pagerArticles` first emits, and every refresh or sync that
  lands while it is open — and a page-style `TabView` keeps its item count and its current page
  in step only loosely: v0.26.0 crashed when a layout forced during the interactive pop back to the
  article list scrolled its collection view to a page past the end of its items, an
  `NSInternalInconsistencyException`. Looking neighbours up by id leaves no count to fall out of
  step with.
- **`KeryxTests` is a standalone (non-hosted) Swift Testing bundle** — it does not declare
  `dependencies: [{target: Keryx}]`/`TEST_HOST`. A hosted test bundle on a
  `supportedDestinations: [macOS, iOS]` target hits a real XcodeGen/Xcode bug: `TEST_HOST` path
  computation uses the iOS-style flat `Keryx.app/Keryx` layout even when the active destination is
  macOS, whose bundle actually nests the executable under `Keryx.app/Contents/MacOS/Keryx`, so the
  test bundle fails to find its host. Being host-less means `KeryxTests` cannot exercise `AppModel`/
  `HomeView` directly. Logic-only Swift files are instead listed in the test target's own `sources:`
  in `appleApp/project.yml` and tested without hosting the app — for example files under `Bridge/`
  and `Home/` such as `Home/FeedListSelectionEquality.swift`.
- iOS Simulator only ships an arm64 slice (`EXCLUDED_ARCHS[sdk=iphonesimulator*]: x86_64` in
  `project.yml`), matching the rest of the repo's Apple-Silicon-only convention.

### Sidebar (macOS)

The sidebar is a native source list — `List(selection:)` in `.sidebar` style, with folders and tags
as `DisclosureGroup`s and rows as `Label`s with `.badge` unread counts — so row height, font, icon
size (the system's sidebar icon size setting), selection shape, disclosure triangles and
indentation all come from `NSOutlineView`, as in Notes and Finder (`Home/FeedListView+SourceList.swift`). The
native selection is bridged to the shared one by row key (`feedListRowSelection(forKey:in:)`), and
←/→ are taken before the outline's own expand/collapse so they keep moving between panes
(`external-spec.md` §9).

Groups are told apart the way Finder and Mail do it: by section headers, not divider lines as in
Compose. The Folders and Tags headers collapse (the state is native-only view state, stored in
`@AppStorage`), and the spacing between sections is left to the system's source-list defaults
rather than overridden with fixed values. The echo of the selected filter's other copies (Compose's
faint SECONDARY fill) is the title in `Color.accentColor` with no fill — the icons are already
accent-tinted by the source list — while the selection and a drop target keep the system's own
colors.

Drag and drop applies the same shared rules as Compose
(`presentation/home/FeedListDrag.kt`'s `resolveFeedListDropHighlight`/`resolveFeedListDropAction`).
On macOS, `SidebarDropGuard` decides where a drop lands and applies it (the positions are read in
`Home/FeedListDropPresentation.swift`), and the feedback is `NSOutlineView`'s own, as in Finder.

- **A drag starts through `.itemProvider`, the `List`'s own row-drag hook.** The list then tells a
  click from a drag anywhere in the row. SwiftUI's gesture-based sources do not work in these rows:
  `.onDrag`/`.draggable` take the mouse-down wherever the row's content is drawn, so clicking an
  icon or title never selects, and a `Button` row swallows the drag altogether.
- The provider closure runs when the drag begins; every drop target validates against that
  in-progress item. The payload uses an exported type of its own per kind of item
  (`works.merc.keryx.app.feedlistitem.feed` and `works.merc.keryx.app.feedlistitem.folder`, declared under `UTExportedTypeDeclarations` in `project.yml`), so a text drag from another app is
  never taken for a reorder.
- **Every feed and folder drop is decided and applied by `SidebarDropGuard`
  (`Home/Sidebar/SidebarDropGuard.swift`), never by SwiftUI.** SwiftUI's own drop handling crashed
  applying a folder drop, refused or misplaced others, and marked the cursor with "+" (see "macOS:
  dropping a folder between folders crashes inside SwiftUI" in [known-issues.md](known-issues.md)),
  so the `List` carries no `.onInsert`/`.onDrop`. The guard adds methods to the `NSOutlineView`
  behind the `List` and to its data source:
  - The data source's `outlineView(_:validateDrop:proposedItem:proposedChildIndex:)` reads the
    proposed row (`SidebarDropOutline`) by the marker it carries (`SidebarRowMarker`, an invisible view
    behind each row's content naming its `SidebarItemID`), never by where the row sits, so a row
    SwiftUI adds of its own (the search field before macOS 26) changes nothing; it only checks that a
    folder or tag row sits at its own index among its siblings. Next it picks where the item lands
    (`sidebarDropDestination`), and accepts it only when the shared rules resolve an action there
    (`feedListInsertAction` / `resolveFeedListDropAction`). It then sets that destination with
    `setDropItem` and returns "move", keeping the action it resolved. The outline's
    `performDragOperation:` applies that action through `applyFeedListDropAction` only if the
    destination still resolves to it — a sync that reorders the sidebar under the drag makes the
    drop refused rather than sent somewhere other than what was highlighted.
  - A folder only goes between folders: anywhere on or inside a folder (its row, its feeds) is the
    slot just after it, and the Folders header is the first slot. The slots just before and after
    the dragged folder show a line too, and dropping there leaves the order as it is.
  - A feed goes onto a folder, "No folder" or a tag row, or between the feeds of a folder or of "No
    folder". A feed's copy under a tag stands for that tag (the shared `FeedListDropTarget.FeedInTag`,
    as in Compose and on iOS), and the tag's own row is highlighted. Anything else (inside a feed row) is
    refused, and the outline proposes the next position instead.
  - Drags of any other type go on to SwiftUI's implementation untouched.
- Feedback is the outline's own: the insertion line, the full-row highlight of a drop target, and
  spring-loading (a collapsed folder or tag opens under a hovering feed). A folder drag springs
  nothing open: the guard refuses it in the outline's `expandItem:`, which SwiftUI's outline
  overrides to record the row as expanded, so a refused one leaves the sidebar's state as it was;
  SwiftUI applies its own expansion state another way, so an expansion it asks for mid-drag still
  happens. The cursor stays the system's: a drop that resolves to nothing is refused and the item
  slides back, with no forbidden cursor.
- A feed's copy under a tag gets an id of its own (`TagFeedRowID`: tag id + feed id). With the
  feed's id, the outline would take the copy and the original for one item, highlighting the wrong
  row and proposing positions that do not exist.
- If SwiftUI's internals change so that the guard cannot be installed, sidebar drag and drop does
  nothing (it does not crash), and moving and tagging remain available from the context menu. A
  fault is logged (`SidebarDropGuard` category) when the outline is found but cannot be guarded. `KeryxTests/SidebarDropGuardTests.swift` hosts a
  `List` shaped like the sidebar and checks the guard's assumptions, so CI catches such a change.

### Sidebar (iOS)

The iOS sidebar is a UIKit `UICollectionView` list rather than SwiftUI's `List`
(`Home/Sidebar/SidebarCollectionView.swift`, wrapped in a `UIViewControllerRepresentable`), so that the
sidebar owns the collection view's delegates — the reason is drag and drop, see below.
`FeedListView` keeps the frame both platforms share (toolbar, sheets, alerts, the rename auto-cancel)
and only swaps the rows: the source list under `#if os(macOS)`, the collection view on iOS. The
`.searchable` field is macOS-only here: iOS attaches it to `ArticleListView` instead — the column
whose contents it narrows, the HIG's placement for searching the current view and the one Mail uses —
since at a compact width a sidebar field's results would land in a column not on screen. There its
`isPresented` is two-way bound to `HomeViewModel.searchBarVisible` (Android's own open/close flag for
its narrow-layout search bar), and a search-focus request at a compact width first brings the article
list forward (`CompactSearchNavigation`).

- **Data flow.** `FeedListView.body` builds a `SidebarRenderState` — the `SidebarOutline` (each
  section's tree and which items are expanded), every row's `SidebarRowContent` (title, icon, error
  state, echo highlight, whether it is being renamed), the displayed selection and the
  rename/color-picker keys — from UIKit-free models under `Home/Sidebar/` that `KeryxTests` covers. The
  controller applies it in three steps: only the section snapshots whose structure differs, then
  reconfiguring only the rows whose content changed (in place, so scroll position and the SwiftUI
  state inside a cell, like a half-typed name, survive), then the selection. Items are
  `SidebarItemID`s built from strings alone, so they are `Sendable` for the diffable data source.
- **Unread counts.** The counts are deliberately not part of `SidebarRenderState`: they change on
  every article read and every feed fetched during a refresh, and reading them in `FeedListView.body`
  would rebuild the outline and every row's contents each time. The controller instead observes
  `HomeObservable`'s five counts itself (`withObservationTracking`, re-registered after each change,
  which coalesces a burst into one read) into a `SidebarUnreadCounts` snapshot, and reconfigures only
  the cells whose shown count changed (`SidebarUnreadCounts.changedItems`, with
  `SidebarItemID.unreadSource` mapping a row to the same `SidebarUnreadSource` the macOS source-list
  rows read). A row is always configured from the latest snapshot; mid-drag the reconfiguring is held
  back, and the forced apply at the drag's end catches the cells up.
- **Sections and headers.** The same groups as macOS: All/Starred (no header), Folders, the
  always-present "No folder", Tags. The headers are the *first item* of their section
  (`headerMode = .firstItemInSection`), not supplementary views, because only an item can be a drop
  destination; the Folders and Tags headers collapse with a header-style outline disclosure and keep
  the same `@AppStorage` flags as macOS. Folder and tag rows carry a cell-style disclosure, so tapping
  the row selects it and only the chevron expands or collapses it; the toggles feed
  `toggleFolderCollapsed`/`toggleTagExpanded`, with the requested state held until the view model
  publishes it so an unrelated update in between cannot fold the row back.
- **Rows.** Each row is a `UICollectionViewListCell` hosting the shared `SidebarRowLabel` through
  `UIHostingConfiguration`; the unread count is a `UICellAccessory.label`. The list is inset grouped at
  a compact width and sidebar-styled at a regular one. The background configuration paints the selection
  and, while dragging, the drop target in `SelectionColor` with white text and icons; the echo of the
  selected filter's other copies is no fill at all, only the title and icon in `AccentColor` (a faint
  fill of the selection color reads as a dull smudge on a light list); otherwise the hosted content
  takes the text color a system cell would use in that state. A tap goes through the same `CompactSidebarSelection` rules as the `List` did; while the
  collapsed sidebar shows no selection (it is the topmost column on an iPhone), it shows no echo either.
- **Above the notification-center row.** The list extends under the navigation bar and the side insets
  (`.ignoresSafeArea(edges: [.top, .horizontal])`), but ends above the notification-center row pinned to
  the bottom. That row is a SwiftUI safe-area inset (`safeAreaInset(edge: .bottom)`), which never reaches
  UIKit's own insets, so a list laid out under it could not scroll its last row clear of it.
- **Context menus are `UIMenu`s** from `contextMenuConfigurationForItemsAt`
  (`Home/Sidebar/SidebarContextMenus.swift`), with the same items, order, enablement and checkmarks as the
  macOS SwiftUI menus — a SwiftUI `.contextMenu` inside a cell would compete with the cell's own lift and
  drag. Opening a menu does not select its row (as in the system apps, and Android's long-press menu): the
  menu is built from the pressed row itself, so its actions land on that row whatever is selected. An erroring
  feed's menu is titled with the reason (gone, or a fetch error) — the row's warning icon has no hover tooltip
  on touch. The menu's press highlight and dismissal target `ContextMenuPressHighlight`'s clear view, and its
  preview is an image of the row, taken as the press begins; UIKit's default, highlighting the row itself,
  makes a swipe recognized late in the press start with a jump ("iOS: a row jumps when a swipe starts" in
  [known-issues.md](known-issues.md)). The pressed cell is hidden while the menu is up.
- **Renaming** a folder, tag or feed opens the same form sheet that creates one (`NamePromptSheet`, Cancel /
  Save in the navigation bar, a Clear button at the end of the name field), not an in-row editor: an
  Escape-driven editor inside a cell does not suit touch, and the HIG's cancel is the sheet's Cancel. It is
  shown for as long as `SidebarDialogState.renamingRowKey` names a row that still exists (the menu, the
  swipe action and the keyboard all go through `startRename`); `SidebarRenameTarget` resolves the row to what
  the sheet edits, and the rules are the shared `inlineRenameValidation`'s. macOS keeps `InlineRenameField`.
- **Reordering without a drag.** A screen reader cannot drag, so a feed or folder row offers VoiceOver
  "Move up" / "Move down" actions, each only where the row can move that way — the same scopes as Compose's
  (a feed among its folder group's or the unfoldered feeds, a folder among the folders; a feed's copy under a
  tag and tags themselves never move). `SidebarReorderTargets` resolves the landing position with the shared
  `reorderTargetWithinScope` and the move applies the mutation a completed drop would; the availability is part
  of `SidebarRowContent`, so a reorder that changes a neighbour's options reconfigures that row.
- **Pull to refresh.** Pulling the sidebar down (`UIRefreshControl` through `ListPullToRefresh`, shared
  with the article list; present only while there are feeds) refreshes every feed and syncs, through `HomeViewModel.pullToRefreshAll()` — the same cycle as Refresh All,
  tracked as the `All` filter in `pullRefreshingFilters` — and the indicator stays up until the refresh
  finishes, not through the sync that follows. It
  replaces the navigation bar's Refresh All button on iOS (which keeps Sync, Add and Settings); an iPad
  keyboard still has ⌘R from the Feed menu.
- **Swipe actions.** A feed row swipes to "Unsubscribe" and "Rename", a folder or tag row to "Delete" and
  "Rename" (`SidebarSwipeActions`, `trailingSwipeActionsConfigurationProvider`). Each only opens the sheet or
  confirmation its context-menu item does, so a full swipe is off (the first action is the destructive one)
  and nothing is offered mid-drag.
- **A tag's color** is changed from its long-press menu: "Change color ▸" opens the swatches as a palette
  (`UIMenu` with `.displayAsPalette`), each named by `TagColorNames` and the current one checked. There is
  no popover on iOS — it is a poor fit on an iPhone — so the tag's color dot is only decoration there
  (macOS keeps its dot popover, `TagColorPicker`). The new-tag sheet's swatches (`TagColorSwatchRow`,
  shared with the macOS popover) are 44pt touch targets read out by color name.
- UI tests find rows by accessibility identifier: the row's `feedListRowSelectionKey`, or
  `header:<section>` for a header. Arrow keys stay with `HomeView`'s own key handling
  (`allowsFocus = false` on the collection view), as on macOS.

**Drag and drop** applies the same shared rules as macOS and Compose, and is why this sidebar is not
a SwiftUI `List`. On iOS that `List` is itself a `UICollectionView` whose drag and drop delegates
SwiftUI keeps to itself (`CollectionViewListDragAndDropController`): a row's `.onDrop`/
`.dropDestination`, an `.onDrop` on the whole `List`, and `.onInsert` for an item dragged from
elsewhere in the same list are never called — only `.onMove` within one `ForEach` works — and
starting a drag also calls *other* rows' `.onDrag` providers, so a side channel recording the dragged
item gets overwritten. As in Notes, the collection view therefore takes the delegates itself
(`Home/Sidebar/SidebarCollectionViewController+DragDrop.swift`), with the mapping in the UIKit-free
`SidebarDropResolver` (tested in `KeryxTests`):

- **The dragged row travels as the drag item's `localObject`** and a `SidebarDragContext` as the
  session's `localContext`; the session is restricted to the app and its item provider carries no data.
  Only the lifted row is dragged — never a header, All/Starred, a tag, or the row being renamed.
- **Onto a row or between rows.** A feed over a folder row (below its top quarter, which stays the gap
  above it), the "No folder" header, a tag row or a feed's copy under a tag (which stands for the tag,
  `FeedListDropTarget.FeedInTag`) is proposed as `.insertIntoDestinationIndexPath`, and
  the cell's drop state paints it in `SelectionColor`; anywhere else it is a gap
  (`.insertAtDestinationIndexPath`), which UIKit draws by opening space. A gap's index is counted the way
  UIKit numbers a move: with the dragged row (and, for a folder, its feeds — the outline collapses a
  lifted folder) left out. While the finger is over the gap it has already opened, UIKit reports the
  dragged row's own index path, so the previous position is kept then; at the drop the coordinator's
  destination is the real gap. Every position becomes a `FeedListDropTarget` and half, goes through
  `resolveFeedListDropAction` — `nil` is `.forbidden`, e.g. between rows of the tags, above a section's first
  row for a feed, or just below a collapsed folder — and is applied with `applyFeedListDropAction`.
- **Dropping onto a row shrinks the preview into its center** (`UIDragPreviewTarget`) instead of using
  UIKit's default, a snapshot of the dragged row fitted to the target's bounds, which would lay the dragged
  feed's name over the target's title for the whole drop animation.
- **Spring loading** is a timer of the system's `springLoadingDelay()` started when a feed would drop
  into a collapsed folder and checked again when it fires, not UIKit's `isSpringLoaded`, which selects
  the row it springs.
- **The drop's own result is applied inside `performDropWith`**, ahead of the shared state: UIKit expects the
  data source to show it when that returns, and the view model's state only arrives afterwards, which used to
  let the dropped row land, its gap close, and the row move in a second animation. `SidebarDropPreview`
  (UIKit-free, tested in `KeryxTests`) predicts the outline with the repositories' `reorderIds` rules;
  the state that follows has the same structure, so it changes nothing.
- **State is not applied mid-drag** (it would disturb UIKit's placeholder and gap); the latest state is
  applied when the drag ends, which also re-expands a lifted folder that UIKit left collapsed.

### Article list (macOS)

The macOS article list is an `NSTableView` with one fixed row height
(`Home/ArticleTableView.swift`, an `NSViewRepresentable`), not SwiftUI's `List`; iOS uses a
`UICollectionView` list instead (see "Article list (iOS)").

- **Why.** The macOS `List` is itself an `NSTableView`, but with automatic row heights, and applying a
  change measures every row inserted above the top visible one (`_doAutomaticRowHeightsForInsertedAndVisibleRows`
  under `_keepTopRowStableAtLeastOnce`) to keep that row in place. Turning "unread only" off with an
  old unread article on screen, or re-sorting the full list, inserts thousands of rows at once: with
  11,585 articles and 18 unread, 99.6% of the main thread's samples were in that measuring, the app
  stopped responding for minutes, and it sometimes crashed on an assertion in UIFoundation's line
  breaker (`-[_NSLineMetrics widthOfSubstringWithRange:]`). How long it took depended only on how many
  rows landed above the anchor row — the same toggle with the unread articles near the top of the
  full list finished in 0.4s.
- **Fixed height.** Every article row has the same height (the title always reserves two lines, the
  feed/timestamp line one), so the table measures one sample row once — Japanese text and an emoji
  in both lines, at the pane's minimum width — and never measures another. Each cell lays its row out
  at the row's own ideal height (`fixedSize(vertical:)`): proposed the cell's fixed height instead,
  SwiftUI sets a title that fits in exactly two lines on one.
- **Updates.** A change to the set or order of rows reloads the table and puts the top visible row
  back where it was on screen from its index alone (`Home/ArticleTableLayout.swift`, tested in
  `KeryxTests`), so rows inserted above it land out of view — which the new-articles pill relies on
  (`freshSideUnseenCount`). A filter switch goes back to the top instead. The table is laid out
  between the reload and the scroll (`Home/ArticleTableReload.swift`): `reloadData()` defers
  shrinking the table's frame, and a scroll made before that lands is shifted again once it does,
  leaving the list scrolled above its first row — fewer rows (a refresh dropping the read articles
  kept on screen, hide-read) then float mid-list over blank space. A change that keeps the rows
  re-renders only the visible cells whose `ArticleRowView` differs.
- **Everything else stays SwiftUI's.** Rows are the same hosted `ArticleRowView`s: selection, clicks
  and context menus are theirs. The table takes the first responder for the pane focus, as the
  `List`'s own table did, but passes every key on up the responder chain, so `HomeView`'s key
  handling is unchanged; a row's hosting view never takes it. Unlike a `List`, a representable is not
  focused through a binding on a container above it, so the pane's `.focused` sits on the
  representable itself, with `.focusable(interactions: .edit)` — the default follows the system's
  keyboard-navigation setting, which is off by default, and the pane then took no focus at all. The visible-row report for
  the new-articles count comes from the clip view's bounds rather than `onAppear`/`onDisappear`. A
  hosted row does not inherit SwiftUI's environment, so the context-menu tracker is passed in
  explicitly, and the soft scroll edge effect under the toolbar, which the `List` got for free, is
  asked for with `scrollEdgeEffectStyle`.

### Article row swipe

An article row swipes on iOS, macOS and touch-primary Android (`external-spec.md` §9 "Swipe on
article rows"): read/unread from the leading edge, star/unstar from the trailing one. Which action each
edge shows and what it does are decided once in `:shared` (`ArticleSwipeActions.kt`,
`HomeViewModel.performSwipeAction`); each UI only presents it.

- **iOS.** The article list's collection view returns one `UIContextualAction` per edge from its list
  configuration's swipe providers (`Home/ArticleCollectionView.swift`), with a full swipe running it;
  `ArticleSwipeActionStyle` supplies the symbols (the state the action leaves the article in, except
  unstar, which is `star.slash` as Mail's unflag is `flag.slash`), the colors (the accent color, and
  orange for star as Mail's flag: the button's icon is always white, and the row's star yellow left it
  at about 1.5:1) and the context menu's labels. The buttons show only the icon: a title would widen
  them, and from iOS 26 UIKit draws it under the icon. The label goes in the image's accessibility label
  instead, which VoiceOver reads as the action's name.
  - *The row's long-press menu goes through the collection view's delegate.* A menu that highlights the
    row itself while the finger is down makes a swipe recognized late in the press start with a jump
    ("iOS: a row jumps when a swipe starts" in [known-issues.md](known-issues.md)), so the delegate
    points the highlight at `ContextMenuPressHighlight`'s clear view and shows the row's look
    (`ArticleRowLabel`) as the preview (`ArticleRowMenu.configuration`). The items and their actions are
    the same as macOS's (`ArticleRowMenuState.items`, `ArticleRowMenu.perform`).
  - *A tap reaches the row through the list's own selection, not a `Button`.* A button inside the hosted
    cell takes the tap before UIKit sees it, so a tap on another row while a row's actions were showing
    opened that row and left the actions out. The collection view allows selection and its
    `didSelectItemAt` calls the row's `onSelect`, clearing the list's selection at once (the row draws
    the selection itself); a tap that closes open actions never reaches it, as in Mail and Notes.
    `ArticleRowView` gives VoiceOver the same single activatable element the button did.
- **macOS.** The article table's `tableView(_:rowActionsForRow:edge:)` returns one
  `NSTableViewRowAction` per edge (`Home/ArticleTableView.swift`), as Mail's message list does; AppKit
  draws them, slides the row and runs a full swipe. AppKit widens a row action's button to fit its
  title (about 125pt for "既読にする", 157pt for "Mark as read", against Mail's 85–105pt), so the title
  is empty and the label goes in the image's accessibility description, which VoiceOver reads; the
  button is then 48pt. `shouldSelectRow` stays `false`, so the row is not selected.
  - *A click while actions are showing only closes them.* The rows are hosted SwiftUI buttons, so a
    click on one never reached the table and the actions stayed out. While `rowActionsVisible`,
    `ArticleNSTableView.hitTest` sends a left click on a hosted row to the table, whose `mouseDown`
    closes the actions and consumes it, as in Mail. The action buttons, and the menu a right-click or
    Control-click opens (a Control-click is a left mouse-down too, so it is let through), are left alone.
- **Android.** `ui/home/ArticleRowSwipe.kt`'s `Modifier.articleRowSwipe`, applied by `ArticleRow` only
  where `isTouchPrimary`. It is built from modifiers on the row's own node (`pointerInput`, `drawBehind`,
  `absoluteOffset`) rather than M3's `SwipeToDismissBox`, which would add nodes to a row that sits next
  to the `LazyColumn` reuse-pool crash in [known-issues.md](known-issues.md).
  - *Arming.* The gesture loop runs on the Main pass, so the row sees each event before the
    `LazyColumn` and the drawer, and consumes nothing until it arms. It arms on the reader swipe's own
    rule, `swipeArmsHorizontally` (past the touch slop and 1.5× more horizontal than vertical). It never
    arms for a gesture latched vertical, one an ancestor consumed first (read on the same event's Final
    pass: the list's scroll, or the drawer), or one starting within `SWIPE_AFTER_VERTICAL_LOCKOUT_MS`
    of a vertical gesture. That lockout is a `VerticalGestureLockout` shared with the reader's
    `ArticleSwipeController`; `ArticleListPaneContent` remembers one for all its rows, since a run of
    flicks puts a different row under the finger each time.
  - *Dragging and release.* Once armed, moves are consumed (cancelling the row's tap and long press);
    crossing `ARTICLE_SWIPE_THRESHOLD` (56dp) gives a haptic tick and turns the revealed strip to a tonal
    container of the action's color (`primaryContainer` with `onPrimaryContainer`; for star,
    `StarredColor` at 30% over the strip with `onSurface`, as M3 has no amber container role). Released past it,
    the row runs the action of the side drawn (`showsLeading`) and springs back as a job the next
    armed gesture cancels; until it settles, the strip keeps the state it had at release, so it does
    not flip to the opposite action the moment the row's state changes.
  - Both actions are also TalkBack custom actions. Being a child of the narrow layout's
    `ModalNavigationDrawer`, the row takes a clearly horizontal drag that starts on it first; a drag
    started off the rows, or a diagonal one the drawer claims first, opens the drawer.

### Selection display (iOS)

At a compact width (the split view collapsed into one stack), the sidebar's and the article list's
rows are navigation links, so neither list keeps a selection on screen once it is the topmost column
again (`CompactSidebarSelection`, `CompactArticleSelection`); the shared selection in `HomeViewModel`
is unchanged. Popping the reader back to the article list flashes the row just read in a neutral gray
that fades out over about 0.35 s — the iOS list idiom, and the role Android's neutral ripple pulse
plays there.

At a regular width (iPad, a large iPhone in landscape) the selection stays, in both the sidebar and the
article list, filled with `SelectionColor` under white text. That asset is Keryx's teal — `#00897B` in
light mode, the same as the Compose app's selection — but `#00796B` in dark mode, darker than
`AccentColor`'s `#4DB6AC`, on which white text would be unreadable (2.4:1). Unlike macOS it is not
dimmed when another pane holds the focus: touch input moves the focus as a side effect, and Android,
touch-first too, does not dim either (`external-spec.md` §9).

### Article list (iOS)

The iOS article list is a UIKit `UICollectionView` list rather than SwiftUI's `List`
(`Home/ArticleCollectionView.swift`, wrapped in a `UIViewControllerRepresentable`), as the sidebar is
(see "Sidebar (iOS)"). `ArticleListView` keeps everything around it — the toolbar, the search field,
the empty states and the new-articles pill — and only swaps the rows on iOS. Why it is not a `List`:

- **Scrolls run against the rows the list holds.** A `List` scrolls through `ScrollViewProxy.scrollTo`,
  which SwiftUI carries out in a later layout, against rows that may have changed by then. v0.27.0
  crashed in UIKit's validation of such a scroll as the reader was popped (`NSInternalInconsistencyException`
  from `-[UICollectionView _validateScrollingTargetIndexPath:…]`); the crash was never reproduced, so
  that this change is what stops it is not confirmed. A report of the same stack from a later build
  needs investigating, and does not rule out the current list's own scrolls: a scroll to any row but
  the first goes through `UICollectionView.scrollToItem`, which runs that same validation — twice, the
  second time once the rows have sized themselves.
- **The refresh control is the list's own.** SwiftUI hung a `.refreshable` list's control under the
  navigation bar and dropped it once the column was popped, so the list had to be rebuilt each time a
  phone-width split view brought it back from the sidebar, which lost its scroll position.
- **The long-press menu is told where to point its highlight**, through the collection view's delegate
  (see "Article row swipe").

How it works:

- **Rows.** A list configuration (`.plain`, no separators) over a diffable data source keyed by article
  id. Each cell hosts the row's `ArticleRowView` through `UIHostingConfiguration`, redrawn only when the
  row changes, so the row's drawing, selection fill and tap stay SwiftUI's, as in the macOS table. A
  content change re-renders only the rows on screen.
- **Under the bars.** The list is laid out under the navigation bar and the toolbar
  (`.ignoresSafeArea()`), as a UIKit list in a navigation stack is, and `setContentScrollView` lets the
  bar follow its scrolling. Laid out below the bar instead, the search field's drawer (iOS 17 and 18)
  and the refresh control kept resetting each other's top inset, and the pull's spinner flickered.
- **Pull to refresh.** `ListPullToRefresh`, shared with the sidebar, puts a `UIRefreshControl` on the
  list while `PullToRefreshAvailability` allows it and runs `HomeObservable.pullToRefresh` with the
  pulled spinner up.
- **Visible rows.** The rows on screen are reported, in display order and debounced, as the scroll moves
  or the rows change; none while the list is out of its window (under the reader).
- **Scrolls.** `ArticleListView` asks for a scroll through `ArticleListScrollRequest`: a filter switch's
  reset, an off-screen selection (keyboard or the reader's swipe), the restored selection once rows first
  show, and the new-articles pill's jump. The controller carries the latest one out once the list has
  appeared — before that, the navigation bar's height is not yet part of its insets — and drops one whose
  row is gone. A row already fully on screen is not scrolled to. Rows never shown have estimated heights,
  so a scroll is repeated once after the rows it brought on screen have sized themselves. A list resting
  at the top stays there while its top inset settles.

A filter switch goes back to the top, but only once the rows on screen belong to the new filter
(`Home/ArticleListTopReset.swift`, tested in `KeryxTests`): `HomeObservable.filter` and the rows arrive
on separate flows, in either order, so right after a switch the list can still hold the previous
filter's rows. The rows therefore come paired with the filter that produced them —
`HomeViewModel.articlesWithFilter` / `searchResultsWithFilter` — and
`HomeObservable.articleRowsMatchFilter` / `searchRowsMatchFilter` say whether the rows on screen are the
current filter's. The switch is carried out once; a refresh landing later never scrolls the list.
Picking the same item again from the sidebar is not a switch, so the list stays where it was.

### Article list title (iOS)

The article list is named by the standard inline navigation title on every iOS version, as the sidebar
is (`navigationBarTitleDisplayMode(.inline)` in `ArticleListView`), so the name stays in the bar however
far the list scrolls — a large title would only take room from the rows above the first scroll and,
from iOS 26, could not be expanded again after a filter switch. A filter switch's reset goes to the
first row (`ArticleListTopReset`).

The system search field (`.searchable(placement: .automatic)`) keeps its standard place for an inline
title: the bottom bar on an iPhone from iOS 26, and a drawer under the bar otherwise — on an iPad from
iOS 26 that drawer waits until the list is pulled down (or ⌘F opens it).

### iPhone Duo (iOS)

iPhone Duo's outer display, and its inner display in landscape, show the navigation bar, toolbar and
tab bar as one vertical bar on the trailing edge. The system does this by itself for toolbars built with
`.toolbar` on a `NavigationSplitView`, which is all this app uses, so no Duo-specific layout code
exists. What was measured on the iOS 27.1 simulator, and what follows from it:

- **Toolbar priorities.** A vertical bar overflows its items into "…" from the bottom up, which on the
  outer display in landscape hid Mark All as Read first and squeezed the search button into an empty
  circle. From iOS 27 the article list's items carry `visibilityPriority`: Mark All as Read (a frequent
  action) `.high`, the list mode menu (which also holds the sort order) `.low` — the order the HIG
  asks for. A horizontal bar ignores these priorities (measured
  while the bar still held a sort button, the inner display's 360pt article list column in landscape
  overflowed sort and Mark All as Read),
  so this changes vertical bars only. Before iOS 27 the two items stay in one trailing group
  (`.primaryAction`). `visibilityPriority` exists only in the iOS 27 SDK, so this branch compiles only
  under `#if compiler(>=6.4)` (Xcode 27). Releases build with Xcode 27 or later, so they take this
  branch on iOS 27; an older Xcode keeps the one group even on iOS 27. Either way the items sit at the same trailing edge.
- **The band above the outer display's lists** (82pt, against 24pt above the reader, which has no
  navigation title) is the navigation title's own area, and the system Settings app leaves the same
  band above its own lists. It is left as is, and holds the article list's inline title (see "Article
  list title (iOS)"). The 82pt was measured on iOS 27.1 while the list kept that area empty; to re-measure
  it, run the iPhone Duo simulator on its outer display and compare the band above the article list with
  the one above the reader.
- **The inner display in portrait** (669pt, a regular width) shows the reader alone, with the article
  list over it on demand. That is the split view's own decision: neither `.balanced` with a
  `.doubleColumn` visibility nor a 300pt ideal width for the list made the two columns tile, and the
  HIG asks for the system container rather than a custom one. The half-folded pose needs nothing
  either: the split view lines its columns up with the fold by itself.
- **Not measured:** the narrowest width two apps get side by side on the inner display. The simulator's
  resize mode works on the outer display only (where 466pt is already the minimum).

### `KeryxSdk`: the Swift entry point

`sdk/KeryxSdk.kt` (appleMain) is the only thing the Swift app constructs:
`KeryxSdk.companion.start(newArticlesText:postOsNotification:dataDirectory:openAuthorization:openLoginPage:closeLoginPage:useDataProtectionKeychain:)`,
a `suspend` function whose database work never runs on the caller's thread (see "Startup" above), builds the object graph (`sharedModule()` + `presentationModule()` + `applePlatformModule(…)`, Koin
kept internal),
opens the database — a failure surfaces here as a Swift error, which `startupFailureKind(error:)` reduces
to what the startup-failure screen shows — and hands out
`homeViewModel`, `notificationCenter`, `newArticleNotifier` (the new-articles text of every refresh
that found some, also passed to the OS notification sink), `syncRepository`, `settingsRepository`,
`cloudSession`, `availableCloudTypes` (the cloud providers configured in this build, in display
order — `CloudStorageAvailability.available`), `newAddFeedController()`,
`handleOAuthRedirect(url)`, and the same `presentation/` controllers the Compose settings/setup
screens now wrap rather than reimplement — `setupController`, `cloudSyncController`,
`preferences` (`PreferencesController`), `opml` (`OpmlTransfer`), `opmlController`
(`OpmlTransferController`, mirrored by Swift's `OpmlTransferObservable`; the SwiftUI File menu only
requests, and a Home-only `OpmlRequestPresenter` shows Settings on the Data tab, which carries the
request out; like an import, an export reads the database on the SDK's scope, never on the main thread, and is busy
until its save panel reports back or the tab closes; each report names its export, so a late one from a released
export never ends the next, and is shown only if no other operation has begun since its release), `notificationAlerts`, and
`menuState(…)` (a direct passthrough to `presentation/menu/computeMenuUiState` for a
`Commands`/menu item's enabled/checked state). `startMaintenance()` starts
`domain/StartupMaintenanceTasks.kt`'s `runStartupMaintenance` and `domain/BackgroundRefreshLoop.kt`'s
`backgroundUpdateLoop` on the SDK's own background scope — call whenever the app becomes active;
idempotent, so a repeated call neither reruns the startup sequence nor starts a second overlapping loop.
`stopRefreshLoop()` stops the loop and any unfinished startup sequence when iOS leaves the foreground (the next `startMaintenance()` restarts the loop, and reruns the startup sequence only if it was interrupted).
`runBackgroundRefresh()` is the iOS background-refresh entry point: one `RefreshCycleRunner.runIfIdle` cycle
without the startup sequence (see [background-update.md](background-update.md)).
`importOpenedOpml(xml)` wraps `presentation/settings/OpmlOpenHandler.kt`'s `requestOpenedOpmlImport`,
for a document the app was opened with (`null` when it could not be read; mirrors desktop's/Android's
own ".opml file association" handling): it only requests the import, which Settings ▸ Data carries out
once Home shows it. The Apple app opens such a document in place (`LSSupportsOpeningDocumentsInPlace`), so
`AppModel.importOpenedOpml(url:)` reads the original file — which may live in iCloud Drive and not be
downloaded yet — through `NSFileCoordinator` before handing its text over. The read runs off the main actor,
so waiting for that download never freezes the UI; the text is handed over once the SDK has started. Only the
latest opened document waits for the start, in one slot (the controller keeps only the latest request anyway), so a
slow or failed start never holds every file opened meanwhile. Opening a newer file also withdraws an older one
already handed over and still waiting for Settings ▸ Data (`KeryxSdk.withdrawOpenedOpml`), so finishing Setup while
the newer file is still being read never imports the older one.
The SDK offers no connect or disconnect of its own: Swift goes through the shared `CloudSyncController`, whose
`connectionReplacedBy` tells the UI when to confirm a replacement, and `SetupController`, which has no such check:
it is for first-run Setup only, when nothing is connected yet (macOS can open Settings beside Setup, so its Cloud
Sync tab is left out until Setup is done — `SettingsNavigation.offersCloudSync`). Both call
`domain/CloudConnectionService.kt` — the ordering every UI's connect/disconnect must follow:
`completeConnect` tears down a different provider still selected, saves the credentials, selects the provider and writes the local settings (completing Setup, if
it is under way) before any sync may start, and `tearDown` disconnects (revoking the tokens), clears the sync failure state and
per-provider sync markers, and clears the provider selection. Its calls may block on the Keychain, so the
controllers run them on their `dispatcher`. `dataDirectory` puts every app directory
under a given path, for previews and tests that must not open the user's real data.
`openAuthorization` is `((url: String, callbackScheme: String) -> Unit)?` — `null` (the default)
falls back to opening the system browser, which previews and tests that never actually connect a
provider can safely ignore; the shipping app passes a closure that opens an
`ASWebAuthenticationSession` (see "Apple targets in `:shared`" above). `openLoginPage`
(`((url: String) -> Unit)?`) and `closeLoginPage` (`(() -> Unit)?`) open and dismiss Nextcloud's sign-in
page, which sends nothing back to the app; a `null` `openLoginPage` falls back to the system browser too.
**Every callback passed to `start` (`newArticlesText`, `postOsNotification`, `openAuthorization`,
`openLoginPage`, `closeLoginPage`) must be built in a `nonisolated` context** — Kotlin invokes them from its own background dispatchers (e.g. a background/startup
refresh's `NewArticleNotifier` runs on `Dispatchers.Default`), and a closure literal written
inside a `@MainActor` type/method would inherit that isolation; Swift 6 then guards it with a
runtime executor check that traps when Kotlin calls it off the main thread. `close()` stops
and joins every coroutine that can still read the database before closing it, flushes and stops
the settings writer, and closes the HTTP client; a failed `start()` releases its graph and the
`dataDirectory` override the same way. `handleOAuthRedirect` returns `false`, and drops the
redirect, when no connect flow is collecting it. `prepareSearchIndex()` (once per foreground
launch: backfill missing rows, creating the FTS table first if `start()` could not — a failure is logged, not
thrown; `start()` itself creates the table, best effort) and `prepareSearchIndexIfAbsent()` (cheap,
for every process start or background wake) both run on the SDK's own background scope, never on
the Swift caller's thread. The Koin modules
are functions, not `val`s, because a Koin module caches its singletons inside its definitions.

**SKIE** shapes the framework's Swift API: `suspend` functions become `async throws`, sealed
hierarchies get an exhaustive `onEnum(of:)` switch, and a `StateFlow<T>` property reaches Swift as
`SkieSwiftStateFlow<T>` — an `AsyncSequence` with a synchronous `.value` — which is what the
`@Observable` adapter iterates. Members that can fail for a reason other than cancellation are
`@Throws`, so a failure is a thrown Swift error rather than a process abort.

### Spike measurements (macOS 15, Apple Silicon, release build)

| Measure | Result |
| --- | --- |
| Shared code's contribution to a linked arm64 binary | ~18 MB (~11 MB stripped) |
| `KeryxSdk.start` creating a new database | 4–12 ms |
| `KeryxSdk.start` on an existing database | ~1.5 ms |
| 10,000-row `homeViewModel.articles` reaching Swift after subscribing | 24–28 ms |
| Re-sorted 10,000-row list reaching Swift | ~1 ms |
| Reading `articles.value` (10,000 rows) from Swift | <1 ms |

Bridging a large list is cheap at this size; revisit with paging only if real lists grow by an
order of magnitude.
