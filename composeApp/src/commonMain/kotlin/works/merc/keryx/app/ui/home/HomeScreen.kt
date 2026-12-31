package works.merc.keryx.app.ui.home

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import works.merc.keryx.app.core.AppNotificationAction
import works.merc.keryx.app.data.local.db.Feeds
import works.merc.keryx.app.domain.ArticleListRow
import works.merc.keryx.app.platform.BackHandler
import works.merc.keryx.app.platform.PredictiveBackHandler
import works.merc.keryx.app.platform.isTouchPrimary
import works.merc.keryx.app.presentation.home.HomeViewModel
import works.merc.keryx.app.presentation.home.buildOrderedFeedListRows
import works.merc.keryx.app.presentation.home.hasUsableUrl
import works.merc.keryx.app.presentation.home.nextFeedListRow
import works.merc.keryx.app.presentation.home.selectedFeedFor
import works.merc.keryx.app.resources.Res
import works.merc.keryx.app.resources.common_ok
import works.merc.keryx.app.resources.notification_detail_title
import works.merc.keryx.app.resources.notification_snackbar_action
import works.merc.keryx.app.ui.article.ArticleScrollUnit
import works.merc.keryx.app.ui.article.FallbackReaderScrollHost
import works.merc.keryx.app.ui.article.LocalFallbackReaderScrollHost
import works.merc.keryx.app.ui.common.KeryxAlertDialog
import works.merc.keryx.app.ui.settings.ResetCloudDataConfirmDialog
import works.merc.keryx.app.ui.i18n.infoDialogText
import works.merc.keryx.app.ui.i18n.resolveNotificationText
import works.merc.keryx.app.ui.menu.MenuCommand
import works.merc.keryx.app.ui.menu.MenuController
import works.merc.keryx.app.ui.navigation.AddFeedRequests
import works.merc.keryx.app.ui.navigation.Screen

/**
 * Renders the home screen and coordinates feed selection, article actions, pane focus, keyboard shortcuts, menu commands, feed subscriptions, and pending notification actions.
 */
@Composable
fun HomeScreen() {
    val vm = koinInject<HomeViewModel>()
    val layoutVm = koinInject<HomeLayoutViewModel>()
    val notifVm = koinInject<NotificationCenterViewModel>()
    val menuController = koinInject<MenuController>()

    // Note: the selected article is deliberately NOT collected at this scope. It's only needed
    // inside the keyboard-shortcut callbacks below, which read vm.selectedArticleRow.value live at
    // invocation (same pattern as openSelectedInBrowser/copySelectedUrl) — collecting it here would
    // recompose the whole HomeScreen on every arrow-key selection change for no rendering benefit.
    val feeds by vm.structuralFeeds.collectAsState()
    val searchActive by vm.searchActive.collectAsState()
    // Whether the expanded search bar is open — see homeBackAction's own KDoc.
    val searchBarVisible by vm.searchBarVisible.collectAsState()
    val tags by vm.tags.collectAsState()
    val folders by vm.folders.collectAsState()
    val collapsedFolderIds by vm.collapsedFolderIds.collectAsState()
    val expandedTagIds by vm.expandedTagIds.collectAsState()
    val feedTagMap by vm.feedTagMap.collectAsState()
    val selectedRowInstance by vm.selectedRowInstance.collectAsState()
    val feedListPaneWidth by layoutVm.feedListPaneWidth.collectAsState()
    val articleListPaneWidth by layoutVm.articleListPaneWidth.collectAsState()

    // Saveable so an open dialog survives an Android configuration change (rotation, multi-window
    // resize); AddFeedDialog saves its own typed URL the same way.
    var showAddFeed by rememberSaveable { mutableStateOf(false) }
    // What the next Add feed dialog's input starts with (a link shared from another app, or empty),
    // and a token bumped per open: the dialog is keyed on it, so a link shared while the dialog is
    // already open replaces its input instead of being ignored by the dialog's own saved state.
    var addFeedInitialUrl by rememberSaveable { mutableStateOf("") }
    var addFeedOpenToken by rememberSaveable { mutableStateOf(0) }
    fun openAddFeed(initialUrl: String = "") {
        // A plain open (button, menu) of an already-open dialog keeps what the user has typed.
        if (showAddFeed && initialUrl.isEmpty()) return
        addFeedInitialUrl = initialUrl
        addFeedOpenToken++
        showAddFeed = true
    }
    // A link shared to Keryx from another app (AddFeedRequests' KDoc). This screen only composes
    // while Home is current, so a request made during first-run Setup stays latched until then.
    val addFeedRequests = koinInject<AddFeedRequests>()
    val pendingAddFeedUrl by addFeedRequests.pending.collectAsState()
    LaunchedEffect(pendingAddFeedUrl) {
        addFeedRequests.release(Screen.Home)?.let { openAddFeed(it) }
    }
    // The feed list's drag ghost is hosted here, not in FeedListPane: the chip has to be able to
    // float across the whole window (past the feed pane's right edge, over the article list), and a
    // composable inside FeedListPane would be painted before — and therefore under — its siblings.
    val dragOverlay = remember { FeedDragOverlayState() }
    // Lets ↑/↓/Space/PageUp/PageDown reach the Compose-drawn fallback reader's own scroll state
    // from the keyboard handler below, without threading a callback down through
    // ArticleDetailPane/ArticleWebViewCarousel/the reader lambda — see KeyboardNav.kt's own KDoc
    // and FallbackReaderScrollHost's. A no-op wherever the native WebView is showing instead.
    val fallbackReaderScrollHost = remember { FallbackReaderScrollHost() }
    // Desktop has no in-app snackbar convention (see LocalSnackbarHostState's own KDoc), so the
    // host is only created — and provided — on a touch-primary platform.
    val snackbarHostState = if (isTouchPrimary) remember { SnackbarHostState() } else null
    // The one handler behind every route to "copy article URL" — the reader's button, the keyboard
    // shortcut, the menu bar and the article-row context menu — including its feedback: the pulse
    // ArticleDetailPane watches to flash its copy button's inline ✓ (only for the article it shows:
    // an Android long-press menu doesn't select its row first, so it can copy a different one), and
    // Android's "URL copied" snackbar, which therefore appears even when the reader isn't on screen.
    val urlCopier = rememberArticleUrlCopier(snackbarHostState) { vm.selectedArticleId.value }
    // The one handler every article-row route (toolbar, context menu, shortcut, menu bar) copies through.
    val copyArticleRowUrl = remember(urlCopier) { { row: ArticleListRow -> urlCopier.copy(row.url, row.id) } }
    val copyUrl = rememberCopyUrlAction()
    // The one handler behind every "Share" route — the reader's button and the article-row context
    // menu. Null where the platform has no share sheet (desktop), which keeps both routes off screen.
    val articleSharer = rememberArticleSharer()
    val shareArticleRow: ((ArticleListRow) -> Unit)? = remember(articleSharer) {
        articleSharer?.let { sharer -> { row: ArticleListRow -> sharer.share(row.url, row.title) } }
    }
    val articleSwipeNavigation = rememberArticleSwipeNavigation(vm)
    // Bumped by goBack() whenever shouldFlashReturnedArticle says so; ArticleListPane threads it
    // down to the returned-to article's own row, which plays a one-shot ripple so the user can
    // tell where they were reading (see ListRowChrome.kt's playPulseRipple).
    var articleReturnRipplePulse by remember { mutableStateOf(0) }
    // Bumped by the F2(Enter)/Delete feed-list shortcuts; FeedListPane observes these and resolves
    // the currently selected filter (feed/folder/tag) against its own already-collected rows to
    // trigger the same rename/edit and delete/unsubscribe dialogs the context menu uses.
    var feedListRenameRequestId by remember { mutableStateOf(0) }
    var feedListDeleteRequestId by remember { mutableStateOf(0) }
    val focusRequester = remember { FocusRequester() }
    var focusedPane by remember { mutableStateOf(layoutVm.getInitialFocusedPane()) }
    // Hoisted (not NarrowPaneRow's own internal default) so it isn't recreated across a
    // Triple<->narrow layout flip — declared outside BoxWithConstraints below, alongside
    // drawerState.
    val paneState = rememberSaveableStateHolder()
    // The feed list is a modal drawer at every narrow PaneLayout (see feedListIsDrawer). Hoisted
    // here — outside BoxWithConstraints, like paneState above — so it isn't recreated across a
    // Triple<->narrow layout flip, and deliberately NOT rememberSaveable: an overlay must not be
    // restored as "the screen you were on" after process death, unlike focusedPane (which is also
    // a persisted setting shared with PaneLayout.Triple, where there is no drawer to restore).
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    // Two separate flags, one per pane that can host a text input — not a single shared
    // `textInputFocused` — because at PaneLayout.Dual (depth <= 2) FeedListPane and ArticleListPane
    // are both on screen at once, and a single `var` would let one pane's `null` (e.g. its field
    // unmounting) clobber the other's still-current value. See FeedListPane's/ArticleListPane's own
    // DisposableEffect for why a pane reliably reports `null` when it unmounts. Each holds a
    // HomeTextInput? rather than a plain Boolean — see KeyboardNav.kt's own KDoc on that type —
    // because ↓/↑ need to know *which* field is focused, not just that one is.
    var feedListTextInput by remember { mutableStateOf<HomeTextInput?>(null) }
    var articleListTextInput by remember { mutableStateOf<HomeTextInput?>(null) }
    // Non-null while a text input in either pane holds focus — the feed list's search field (or a
    // row's inline name editor), or the article list's own search field at a narrow layout. Only
    // one of the two panes ever hosts a text input at PaneLayout.Triple's own dedicated search
    // field (the other is FeedListPane's inline row editor, which is mutually exclusive with a
    // narrow layout's ArticleListPane search field since the two panes host different content at
    // different layouts) — arbitrary precedence here would only matter if both were somehow
    // non-null at once, which never happens in practice.
    val focusedTextInput = feedListTextInput ?: articleListTextInput
    // True while a text input in either pane holds focus, so the root keyboard shortcuts step aside
    // and let typed letters/left-right/arrows reach it (they'd otherwise be swallowed by
    // homeKeyboardShortcuts) — ↓/↑ are the one exception; see KeyboardNav.kt's own KDoc.
    val textInputFocused = focusedTextInput != null
    // Hoists the value of `paneLayoutFor(contentWidth)` from the `BoxWithConstraints` scope below so
    // that code outside that scope — `focusSearch()`, `goBack()`, keyboard shortcuts, and
    // `PendingNotificationActionHost` — can read the current layout. Initialized to Triple so
    // desktop is already correct on the very first frame, before `BoxWithConstraints` has measured
    // anything.
    var paneLayout by remember { mutableStateOf(PaneLayout.Triple) }
    // Whether HomeScreen has already clamped focusedPane for a narrow layout at least once this
    // session — see the one-shot LaunchedEffect inside BoxWithConstraints below for why this must
    // never re-fire (a mid-session narrow<->Triple flip, e.g. a window resize, must not yank the
    // user off whatever article they're reading). rememberSaveable, not remember: on Android, a
    // rotation (with no configChanges declared in the manifest) recreates the whole Activity —
    // and with it this composition — from scratch, so plain `remember` would reset to false and
    // the clamp/drawer-auto-open effect below would fire again on every rotation.
    var initialPaneClamped by rememberSaveable { mutableStateOf(false) }
    // Arrow keys only actually reach a pane when this window has real OS focus (not a modal dialog,
    // Settings/About, or another application) and the search field isn't the one consuming them —
    // panes must render their selection dimmed in every other case, not just when focus moved to a
    // different pane within this window.
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val keyboardNavActive = windowFocused && !textInputFocused
    // Latches true on the first hardware KeyDown homeKeyboardShortcuts observes (see
    // KeyboardNav.kt's onKeyboardEngaged) and never resets — gates the Android keyboard-focus ring
    // (LocalKeyboardEngaged, provided below) so a touch-only session never shows a focus indicator
    // meant for keyboard navigation.
    var keyboardEngaged by remember { mutableStateOf(false) }
    // Whether the feed-list drawer is actually open *and* currently rendered as a drawer — plain
    // drawerState.isOpen is not enough on its own: drawerState is hoisted to survive a
    // Triple<->narrow layout flip (see its own comment above), so a drawer left open at a narrow
    // layout and then rotated into Triple would otherwise still read as "open" with nothing on
    // screen to back that up. Used wherever "is the feed list the thing the user is keyboard-
    // interacting with right now" matters: pane focus (below), and the F2/Delete feed-list
    // shortcuts.
    val feedDrawerOpen = feedListIsDrawer(paneLayout) && drawerState.isOpen
    // The single pane keyboard input (arrow-key pane navigation, J/K, F2/Delete, and the
    // focus-ring/dimming shown on its selected row) actually targets right now — see
    // HomePaneLayout.kt's keyboardPaneFor for why this, and not focusedPane or feedDrawerOpen
    // alone, is the one value every one of those call sites should read.
    val keyboardPane = keyboardPaneFor(focusedPane, feedDrawerOpen)
    // Whether F2/Return and Delete/Backspace act on the selected feed-list row right now — the one
    // rule both the key handler below and the menu bar's bare accelerators read (see
    // HomePaneLayout.kt's feedListItemKeysActive).
    val feedListKeysActive = feedListItemKeysActive(keyboardPane, textInputFocused)
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current

    fun setFocusedPane(pane: HomePane) {
        if (pane == focusedPane) return
        focusedPane = pane
        layoutVm.setFocusedPane(pane)
    }

    // A pane's own onActivated always returns real Compose focus to the root Box, on top of
    // whatever it does to focusedPane — a tap on a row/button anywhere in a pane is this app's one
    // mechanism for moving focus off a text field (the search field, a row's inline name editor)
    // without a Compose-level clearFocus()/moveFocus() call (there is no equivalent for "focus the
    // nearest focusable ancestor" here — see KeyboardNav.kt's own KDoc). Reads focusRequester
    // directly rather than taking it as a parameter, since the root Box below is always composed
    // for the whole lifetime of this screen. Whichever field actually still wants focus after this
    // frame (the search field's own pendingSearchFocus latch — see FeedListPane's/
    // ArticleListPane's own LaunchedEffect) simply requests it again after this composes, which
    // wins because it runs later in the same frame.
    fun returnKeyboardFocusToRoot() = focusRequester.requestFocus()
    fun activatePane(pane: HomePane) {
        returnKeyboardFocusToRoot()
        setFocusedPane(pane)
    }

    // Moves the article selection one step: back for a negative delta, forward otherwise.
    fun stepArticle(delta: Int) {
        if (delta < 0) vm.selectPrevious() else vm.selectNext()
    }

    // ↓/↑ reach here even while a text field holds focus (KeyboardNav.kt's own guard lets them
    // through — see its KDoc) — used by onUp/onDown below only when focusedTextInput is
    // HomeTextInput.SearchField. Descends into the results list rather than moving whatever
    // selection keyboardPane would otherwise resolve to: at PaneLayout.Triple the field lives in
    // FeedListPane's own sidebar, where keyboardPane still reads FeedList, but moving *that*
    // selection would move the feed-list cursor instead of the article the user is actually
    // searching through.
    fun moveArticleSelectionFromSearchField(delta: Int) {
        returnKeyboardFocusToRoot()
        setFocusedPane(HomePane.ArticleList)
        stepArticle(delta)
    }

    // At a narrow PaneLayout, focusedPane doubles as the navigation stack's depth cursor (see
    // HomePane's KDoc) — one step back is just the previous ordinal, with no separate depth state
    // to keep in sync. See homeBackAction's own KDoc for why closing the expanded search bar is
    // resolved as a distinct action rather than always popping the pane stack.
    fun goBack() {
        when (homeBackAction(paneLayout, focusedPane.ordinal + 1, searchBarVisible)) {
            HomeBackAction.CloseSearchBar -> vm.setSearchBarVisible(false)
            HomeBackAction.PopPane -> {
                if (shouldFlashReturnedArticle(paneLayout, focusedPane)) articleReturnRipplePulse++
                val previous = focusedPane.ordinal - 1
                if (previous >= 0) setFocusedPane(HomePane.entries[previous])
            }
            HomeBackAction.None -> {}
        }
    }

    // Drives the predictive back gesture from the reader to the article list at PaneLayout.Single
    // (see ReaderBackGesture.kt). Hoisted here, outside BoxWithConstraints, like drawerState. Its
    // commit is goBack() itself — the one implementation of popping the pane (and of the return
    // flash) — read through rememberUpdatedState so the remembered controller never calls a
    // stale copy.
    val currentGoBack by rememberUpdatedState(::goBack)
    val readerBack = remember(scope) { ReaderBackController(scope, onCommit = { currentGoBack() }) }
    // Derived, so composition only re-reads these when they flip — not on every gesture frame,
    // whose offsets NarrowPaneRow reads at placement time instead.
    val readerBackListBehind by remember(readerBack) { derivedStateOf { readerBack.gesture.showsListBehind } }
    val readerBackAccepting by remember(readerBack) { derivedStateOf { readerBack.gesture.acceptsNewGesture } }

    // Mirrors feedListKeysActive into MenuController (composition-local state -> StateFlow, same
    // pattern App.kt already uses for currentScreen): a native Swing accelerator can't defer to a
    // focused text field or another pane the way homeKeyboardShortcuts does, so AppMenuBar attaches
    // the Feed menu's bare F2/Return and Delete accelerators only while this holds — the items
    // themselves stay clickable either way.
    LaunchedEffect(feedListKeysActive) { menuController.feedListKeysActive.value = feedListKeysActive }

    val orderedRows = remember(tags, folders, feeds, collapsedFolderIds, expandedTagIds, feedTagMap) {
        buildOrderedFeedListRows(tags, folders, feeds, collapsedFolderIds, expandedTagIds, feedTagMap)
    }
    fun moveFeedSelection(delta: Int) {
        nextFeedListRow(selectedRowInstance, orderedRows, delta)?.let { vm.selectFilter(it.filter, it) }
    }

    // Shared by the keyboard shortcuts and the menu bar (via MenuController). Read the current
    // selection at call time (vm.selectedArticleRow.value) so a command collected once stays correct
    // — and acts on the article just selected even while its body is still loading.
    fun openSelectedInBrowser() {
        openInBrowserIfAllowed(vm.selectedArticleRow.value?.url)
    }
    fun copySelectedUrl() {
        vm.selectedArticleRow.value?.let(copyArticleRowUrl)
    }
    fun focusSearch() {
        // Opens the bar at a narrow layout (a no-op at Triple, where HomeScreen's own
        // LaunchedEffect(layout) below keeps it open already) and moves focusedPane onto whichever
        // pane hosts the editable field, matching initialPaneFor's own narrow-layout clamp: at
        // Triple the field stays in FeedListPane's sidebar; at a narrow layout it lives in
        // ArticleListPane's own expanded search bar instead (see FeedListPane's own KDoc).
        vm.setSearchBarVisible(true)
        setFocusedPane(if (paneLayout == PaneLayout.Triple) HomePane.FeedList else HomePane.ArticleList)
        vm.requestSearchFocus()
    }

    // Same live-read-at-call-time pattern as openSelectedInBrowser/copySelectedUrl, resolving the
    // selected feed the same way AppMenuBar does (filter.value against the already-collected feeds).
    fun selectedFeedForMenu(): Feeds? = selectedFeedFor(vm.filter.value, feeds)
    fun copySelectedFeedLink(link: (Feeds) -> String?) {
        selectedFeedForMenu()?.let(link)?.takeIf { hasUsableUrl(it) }?.let(copyUrl)
    }

    // Keyboard scrolling of the Compose-drawn fallback reader — see KeyboardNav.kt's own KDoc and
    // FallbackReaderScrollHost's.
    fun scrollFallbackReader(direction: Int, unit: ArticleScrollUnit) {
        scope.launch { fallbackReaderScrollHost.scroll(direction, unit) }
    }
    fun scrollFallbackReaderIfFocused(direction: Int, unit: ArticleScrollUnit) {
        if (keyboardPane == HomePane.ArticleDetail) scrollFallbackReader(direction, unit)
    }

    // Up (-1) / Down (+1). Branches on focusedTextInput first — see KeyboardNav.kt's own KDoc for
    // why these alone still reach the key handler while a text field holds focus.
    fun onVerticalKey(delta: Int) {
        when (focusedTextInput) {
            HomeTextInput.SearchField -> moveArticleSelectionFromSearchField(delta)
            HomeTextInput.RowNameEditor -> {}
            null -> when (keyboardPane) {
                HomePane.FeedList -> moveFeedSelection(delta)
                HomePane.ArticleList -> stepArticle(delta)
                // The native WebView reader handles its own scrolling once it holds real focus (see
                // "Article Reader (native WebView)" in app-architecture.md); this only reaches the
                // Compose-drawn fallback reader, via fallbackReaderScrollHost — see KeyboardNav.kt's
                // own KDoc and FallbackReaderScrollHost's.
                HomePane.ArticleDetail -> scrollFallbackReader(delta, ArticleScrollUnit.Line)
            }
        }
    }

    // Menu commands whose target state lives in this screen's composition.
    LaunchedEffect(Unit) {
        menuController.commands.collect { command ->
            when (command) {
                MenuCommand.AddFeed -> openAddFeed()
                MenuCommand.FocusSearch -> focusSearch()
                MenuCommand.OpenInBrowser -> openSelectedInBrowser()
                MenuCommand.CopyUrl -> copySelectedUrl()
                MenuCommand.CopyFeedUrl -> copySelectedFeedLink { it.url }
                MenuCommand.CopySiteUrl -> copySelectedFeedLink { it.site_url }
                else -> {}
            }
        }
    }

    // contentWindowInsets = WindowInsets(0): each pane applies its own inset instead of one
    // consumed here — see KeryxPaneTopBar's Android `actual` and ArticleListPaneContent (top),
    // FeedListPane's footer and ArticleListPane's LazyColumn `contentPadding` (bottom), and
    // TriplePaneContent / NarrowPaneContent (horizontal). This is what lets a narrow layout's modal
    // navigation drawer span the whole window: its scrim reaches every edge, and the closed sheet
    // rests off-screen instead of showing in the strip beside a cutout or navigation bar.
    Scaffold(contentWindowInsets = WindowInsets(0)) { _ ->
        CompositionLocalProvider(
            LocalSnackbarHostState provides snackbarHostState,
            LocalFallbackReaderScrollHost provides fallbackReaderScrollHost,
        ) {
            Box(
                Modifier.fillMaxSize()
                    .focusRequester(focusRequester)
                    .focusable()
                    .homeKeyboardShortcuts(
                        textInputFocused = textInputFocused,
                        onEscape = { dragOverlay.cancel() },
                        // Every handler below reads keyboardPane, not focusedPane directly — it already
                        // folds in the drawer-open precedence (see HomePaneLayout.kt's keyboardPaneFor),
                        // so there is exactly one branch to write per handler instead of a
                        // feedDrawerOpen-guarded when(focusedPane) at each one. onUp/onDown additionally
                        // branch on focusedTextInput first (see onVerticalKey).
                        onUp = { onVerticalKey(-1) },
                        onDown = { onVerticalKey(1) },
                        onPageUp = { scrollFallbackReaderIfFocused(-1, ArticleScrollUnit.Page) },
                        onPageDown = { scrollFallbackReaderIfFocused(1, ArticleScrollUnit.Page) },
                        onHome = { scrollFallbackReaderIfFocused(-1, ArticleScrollUnit.Edge) },
                        onEnd = { scrollFallbackReaderIfFocused(1, ArticleScrollUnit.Edge) },
                        onLeft = {
                            // FeedList -> {} covers the drawer-open case too (keyboardPane resolves to
                            // FeedList whenever the drawer is open) — there is nothing further left to
                            // move to from the feed list either way.
                            when (keyboardPane) {
                                HomePane.FeedList -> {}
                                HomePane.ArticleList -> setFocusedPane(HomePane.FeedList)
                                HomePane.ArticleDetail -> setFocusedPane(HomePane.ArticleList)
                            }
                        },
                        onRight = {
                            if (feedDrawerOpen) {
                                // Closing the drawer *is* "advance to the article list" at a narrow
                                // layout — mirrors selectFilterFromRow's own onSelectionAdvance. This
                                // must also advance focusedPane itself: at PaneLayout.Dual,
                                // ArticleListPane's own hamburger (onOpenDrawer) can open the drawer
                                // without touching focusedPane, which can therefore still be
                                // ArticleDetail (both panes stay on screen together at Dual) from an
                                // earlier visit — closing the drawer without this would leave the
                                // article list unable to receive ↑/↓ afterwards.
                                setFocusedPane(HomePane.ArticleList)
                                scope.launch { drawerState.close() }
                            } else {
                                when (focusedPane) {
                                    HomePane.FeedList -> {
                                        if (vm.selectedArticleId.value == null) vm.currentArticles().firstOrNull()?.let { vm.selectArticle(it) }
                                        setFocusedPane(HomePane.ArticleList)
                                    }
                                    HomePane.ArticleList -> setFocusedPane(HomePane.ArticleDetail)
                                    HomePane.ArticleDetail -> {}
                                }
                            }
                        },
                        onNextArticle = { vm.selectNext() },
                        onPreviousArticle = { vm.selectPrevious() },
                        // Null (key left unconsumed) whenever the feed list isn't the keyboard target —
                        // the same rule that decides whether the menu bar shows these keys.
                        onFeedListRename = if (feedListKeysActive) ({ feedListRenameRequestId++ }) else null,
                        onFeedListDelete = if (feedListKeysActive) ({ feedListDeleteRequestId++ }) else null,
                        onSearch = { focusSearch() },
                        onKeyboardEngaged = { keyboardEngaged = true },
                        // Same rule the article list's own pull gesture uses, plus the list actually
                        // being on screen (not the reader alone, not behind the open drawer), so the
                        // shortcut exists exactly where the gesture can be made.
                        onRefreshList = if (
                            pullRefreshAvailable(isTouchPrimary, searchActive, hasNoFeeds = feeds.isEmpty()) &&
                            articleListOnScreen(paneLayout, focusedPane, feedDrawerOpen)
                        ) {
                            vm::pullToRefresh
                        } else {
                            null
                        },
                    ),
            ) {
                // Wraps both the Triple and narrow-layout branches below (and FeedDragGhost) in one
                // place, rather than duplicating the provide call in each branch, where it would be
                // easy to add a new branch later and forget it.
                CompositionLocalProvider(LocalKeyboardEngaged provides keyboardEngaged) {
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        // The width the panes really have: the window minus the horizontal insets
                        // the pane contents below apply (zero on desktop).
                        val contentWidth = (maxWidth - horizontalSafeInsets().total).coerceAtLeast(0.dp)
                        val layout = paneLayoutFor(contentWidth)
                        LaunchedEffect(layout) {
                            paneLayout = layout
                            // At Triple, FeedListPane's own field is permanent, so the bar is always
                            // "open" there. Dropping below Triple keeps it open only if there's a query to
                            // keep showing — otherwise an idle bar would reappear at a narrower width for
                            // no reason (see HomeViewModel.searchBarVisible's own KDoc).
                            vm.setSearchBarVisible(layout == PaneLayout.Triple || vm.searchQuery.value.isNotEmpty())
                        }
                        // Clamps focusedPane for a narrow layout exactly once, on the first frame with a
                        // real (post-layout) width — a transient pre-layout frame reports a width of 0.dp,
                        // which paneLayoutFor resolves to Single regardless of the eventual layout, and
                        // clamping against that would misfire even on desktop. See initialPaneFor's own
                        // KDoc for why restoring straight into ArticleDetail at a narrow layout is wrong;
                        // this effect fires whenever contentWidth changes, but the body is gated by
                        // initialPaneClamped so it only runs once per composition instance.
                        LaunchedEffect(contentWidth) {
                            if (!initialPaneClamped && contentWidth > 0.dp) {
                                initialPaneClamped = true
                                val clamped = initialPaneFor(layout, focusedPane)
                                if (clamped != focusedPane) setFocusedPane(clamped)
                                // A one-time nudge into the drawer for the dead end it exists to remove —
                                // see shouldAutoOpenFeedDrawer's own KDoc. Runs in the same once-per-session
                                // effect as the clamp above, so a later resize/rotation/feed deletion can't
                                // re-trigger it.
                                if (shouldAutoOpenFeedDrawer(layout, vm.cloudConnected.value, vm.hasAnyFeed())) {
                                    drawerState.open()
                                }
                            }
                        }
                        // BackHandler is always called (its own `enabled` gates the actual interception).
                        // homeBackAction is false (None) at PaneLayout.Triple (visiblePanes never changes
                        // there — desktop's WINDOW_MIN_WIDTH never resolves to anything else, see
                        // TRIPLE_PANE_MIN_WIDTH's KDoc), so the app's default (OS back gesture /
                        // Alt+F4-equivalent) is left alone there. It is also None at PaneLayout.Dual depth
                        // 1->2 while the search bar is closed (visiblePanes' sliding window shows the same
                        // two panes at both depths), so a back press that would produce no visible change
                        // falls through instead of being swallowed — but CloseSearchBar still applies there
                        // while the bar is open, since closing it always changes what's on screen.
                        val backAction = homeBackAction(layout, focusedPane.ordinal + 1, searchBarVisible)
                        // The drawer's own back handling lives in ModalDrawerSheet(drawerState = ...) ->
                        // PredictiveBackHandler(enabled = drawerState.isOpen) — this gate makes this
                        // BackHandler stand down while it's open, independent of registration order, so
                        // the drawer always wins a back press over whatever's behind it (the only case
                        // where the two could otherwise race is Dual + the search bar open + the drawer
                        // open). Both handlers below are composed unconditionally with mutually exclusive
                        // `enabled` flags: closing the search bar stays a plain back, while popping the
                        // reader (PopPane, PaneLayout.Single only) previews the article list behind it
                        // during Android's predictive back gesture and commits through goBack(). It also
                        // stands down while a committed gesture is still animating out (acceptsNewGesture),
                        // so a second back can't pop past the article list.
                        BackHandler(enabled = backAction == HomeBackAction.CloseSearchBar && !drawerState.isOpen) { goBack() }
                        PredictiveBackHandler(
                            enabled = backAction == HomeBackAction.PopPane &&
                                !drawerState.isOpen &&
                                readerBackAccepting,
                        ) { progress -> readerBack.handle(progress) }

                        if (layout == PaneLayout.Triple) {
                            TriplePaneContent(
                                vm = vm,
                                layoutVm = layoutVm,
                                notifVm = notifVm,
                                contentWidth = contentWidth,
                                feedListPaneWidth = feedListPaneWidth,
                                articleListPaneWidth = articleListPaneWidth,
                                keyboardPane = keyboardPane,
                                keyboardNavActive = keyboardNavActive,
                                dragOverlay = dragOverlay,
                                feedListRenameRequestId = feedListRenameRequestId,
                                feedListDeleteRequestId = feedListDeleteRequestId,
                                urlCopier = urlCopier,
                                copyArticleRowUrl = copyArticleRowUrl,
                                shareArticleRow = shareArticleRow,
                                onActivatePane = ::activatePane,
                                onAddFeedClick = { openAddFeed() },
                                onFeedListTextInputChange = { feedListTextInput = it },
                            )
                        } else {
                            NarrowPaneContent(
                                vm = vm,
                                notifVm = notifVm,
                                layout = layout,
                                contentWidth = contentWidth,
                                focusedPane = focusedPane,
                                drawerState = drawerState,
                                paneState = paneState,
                                readerBack = readerBack,
                                readerBackListBehind = readerBackListBehind,
                                scope = scope,
                                keyboardPane = keyboardPane,
                                keyboardNavActive = keyboardNavActive,
                                dragOverlay = dragOverlay,
                                feedListRenameRequestId = feedListRenameRequestId,
                                feedListDeleteRequestId = feedListDeleteRequestId,
                                articleReturnRipplePulse = articleReturnRipplePulse,
                                urlCopier = urlCopier,
                                copyArticleRowUrl = copyArticleRowUrl,
                                shareArticleRow = shareArticleRow,
                                articleSwipeNavigation = articleSwipeNavigation,
                                onReturnKeyboardFocusToRoot = { returnKeyboardFocusToRoot() },
                                onActivatePane = ::activatePane,
                                onSetFocusedPane = ::setFocusedPane,
                                onBack = ::goBack,
                                onAddFeedClick = { openAddFeed() },
                                onFeedListTextInputChange = { feedListTextInput = it },
                                onArticleListTextInputChange = { articleListTextInput = it },
                            )
                        }
                    }
                    // Last child of the root Box, so the floating drag chip paints above every pane.
                    FeedDragGhost(dragOverlay)
                }
            }
        }
        LaunchedEffect(Unit) { focusRequester.requestFocus() }
    }

    if (snackbarHostState != null) HomeSnackbarPopup(snackbarHostState)
    ForegroundAlertSnackbar(notifVm, snackbarHostState, windowFocused)

    if (showAddFeed) {
        key(addFeedOpenToken) {
            AddFeedDialog(
                vm = vm,
                feeds = feeds,
                onDismiss = { showAddFeed = false },
                // Full success closes silently — the new feed appearing in the list is the confirmation.
                // Partial/total failure keeps the dialog open (see runSubscribe) to show what failed.
                onSubscribed = { showAddFeed = false },
                initialUrl = addFeedInitialUrl,
            )
        }
    }

    PendingNotificationActionHost(vm, notifVm, paneLayout, onFocusPane = { setFocusedPane(it) })
}

/**
 * Resolves a notification's next action whose target lives on this screen — hosted at the screen
 * level, outside the notification panel, which dismisses on focus loss. `ShowSettingsTab` is resolved by
 * `App` instead (the settings dialog lives there).
 */
@Composable
internal fun PendingNotificationActionHost(
    vm: HomeViewModel,
    notifVm: NotificationCenterViewModel,
    layout: PaneLayout,
    onFocusPane: (HomePane) -> Unit,
) {
    val pending = notifVm.pendingAction.collectAsState().value ?: return
    when (val action = pending.action) {
        AppNotificationAction.ResetCloudData ->
            // Corrupt/incompatible cloud DB: confirm the destructive reset, then clear the
            // now-stale error notification.
            ResetCloudDataConfirmDialog(
                onConfirm = {
                    vm.resetCloudData()
                    pending.notificationId?.let(notifVm::dismiss)
                    notifVm.clearPendingAction()
                },
                onDismiss = { notifVm.clearPendingAction() },
            )
        // Same effect as clicking that feed in the feed list — except at PaneLayout.Single,
        // where that list is a screen of its own and focusing it would navigate backwards; see
        // paneForFeedDetail's own KDoc.
        is AppNotificationAction.ShowFeedDetail -> LaunchedEffect(pending) {
            vm.showFeedDetail(action.feedId)
            onFocusPane(paneForFeedDetail(layout))
            notifVm.clearPendingAction()
        }
        // Explanation only (e.g. the macOS translocation warning) — no navigation, one button.
        is AppNotificationAction.ShowInfoDialog ->
            KeryxAlertDialog(
                onDismissRequest = { notifVm.clearPendingAction() },
                title = stringResource(Res.string.notification_detail_title),
                text = { Text(infoDialogText(action.detail)) },
                confirmText = stringResource(Res.string.common_ok),
                onConfirm = { notifVm.clearPendingAction() },
            )
        is AppNotificationAction.OpenUrl, is AppNotificationAction.ShowSettingsTab -> Unit
    }
}

/** The gap between Home's snackbar and whatever sits below it: the window's edge, a system bar or the keyboard. */
private val SNACKBAR_BOTTOM_GAP = 24.dp

/**
 * Home's snackbar, above the navigation bar and the on-screen keyboard.
 *
 * A plain `Scaffold(snackbarHost = ...)` composes the [SnackbarHost] in the same layer as every
 * other pane content — including the article reader's native WebView, which (like desktop's
 * heavyweight AWT WebView — see app-architecture.md's "Article Reader") always composites above
 * ordinary Compose content in the same window. A [Popup] instead renders through its own separate
 * window-level layer, so the snackbar stays visible with an article open.
 *
 * The bottom inset is read here, in the main window, rather than inside the popup: a popup's window
 * is not reliably given the insets (on API 26 they are zero there). It moves the popup by `offset`
 * rather than padding its content, since the popup takes every touch within its bounds and a padded
 * one would cover the keyboard. Its own composable, so the keyboard's animation recomposes only this.
 */
@Composable
private fun HomeSnackbarPopup(hostState: SnackbarHostState) {
    val density = LocalDensity.current
    val bottomInsetPx = WindowInsets.safeDrawing.getBottom(density)
    val gapPx = with(density) { SNACKBAR_BOTTOM_GAP.roundToPx() }
    Popup(
        alignment = Alignment.BottomCenter,
        offset = IntOffset(0, -(bottomInsetPx + gapPx)),
        properties = PopupProperties(focusable = false, dismissOnClickOutside = false),
    ) {
        SnackbarHost(hostState)
    }
}

/**
 * Announces a warning/error in a Snackbar the moment it is raised, wherever the user happens to be.
 *
 * The notification center's footer row (and, at a narrow layout, the drawer button's badge) is a
 * passive signal — it only reaches a user who is already looking at it, and these alerts are raised asynchronously by the startup tasks and the
 * background refresh worker, neither of which posts an OS notification (see `error-design.md`).
 * A Snackbar is Material 3's own answer for a non-blocking problem report, and this app's host for
 * it already renders through a `Popup`, so it stays visible above the article reader's WebView at
 * every pane layout and depth.
 *
 * Desktop passes a `null` [hostState] (it has no in-app snackbar convention — see
 * `LocalSnackbarHostState`'s KDoc), which makes this a no-op there.
 *
 * @param windowFocused Whether this window actually has OS focus. Announcing into a window nobody
 *   is looking at would burn the alert — the Snackbar would time out unseen and
 *   [NotificationCenterViewModel.markAlertsSurfaced] would stop it ever coming back. False covers
 *   the app being backgrounded, the notification shade being pulled down, and the settings dialog
 *   (a window of its own) being open; the alert simply waits, and `alertToSurface` being a
 *   `StateFlow` is what lets it still be there when focus returns.
 */
@Composable
internal fun ForegroundAlertSnackbar(
    notifVm: NotificationCenterViewModel,
    hostState: SnackbarHostState?,
    windowFocused: Boolean,
) {
    if (hostState == null) return
    val actionLabel = stringResource(Res.string.notification_snackbar_action)
    LaunchedEffect(hostState, windowFocused) {
        if (!windowFocused) return@LaunchedEffect
        notifVm.alertToSurface.filterNotNull().collectLatest { alert ->
            // collectLatest: a newer alert cancels whatever is showing and replaces it, matching
            // Material 3's one-Snackbar-at-a-time rule. The replacement's markAlertsSurfaced(alert)
            // covers the cancelled, older one too, so nothing is left to re-announce itself later.
            val act = notificationRowAction(
                alert,
                onRequestHostAction = { notifVm.requestAction(alert) },
                onNavigated = {},
            )
            val result = hostState.showSnackbar(
                message = resolveNotificationText(alert.text),
                actionLabel = actionLabel.takeIf { act != null },
                withDismissAction = true,
                duration = SnackbarDuration.Long,
            )
            // After, not before: marking first would burn an alert whose Snackbar is cancelled a
            // moment later by a lost window focus, leaving it announced but never actually seen.
            notifVm.markAlertsSurfaced(alert)
            if (result == SnackbarResult.ActionPerformed) act?.invoke()
        }
    }
}
