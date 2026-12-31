package works.merc.keryx.app.ui.home

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.DrawerDefaults
import androidx.compose.material3.DrawerState
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import works.merc.keryx.app.core.DETAIL_PANE_MIN_WIDTH
import works.merc.keryx.app.core.PANE_DIVIDER_WIDTH
import works.merc.keryx.app.domain.ArticleListRow
import works.merc.keryx.app.presentation.home.HomeViewModel

/** The horizontal insets (side navigation bar, display cutout) the panes keep clear of. Zero on desktop. */
private val horizontalSafeDrawing: WindowInsets
    @Composable get() = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)

/** [horizontalSafeDrawing] measured in dp. */
internal data class HorizontalInsets(val start: Dp, val end: Dp) {
    val total: Dp get() = start + end
}

/**
 * The widths of the insets [TriplePaneContent] and [NarrowPaneContent] apply around their panes, for
 * [HomeScreen] to subtract before it picks a [PaneLayout].
 */
@Composable
internal fun horizontalSafeInsets(): HorizontalInsets {
    val padding = horizontalSafeDrawing.asPaddingValues()
    val direction = LocalLayoutDirection.current
    return HorizontalInsets(padding.calculateStartPadding(direction), padding.calculateEndPadding(direction))
}

/**
 * [HomeScreen]'s [PaneLayout.Triple] branch: the feed list, article list and reader side by side,
 * separated by [ResizableDivider]s. Every piece of state it shows is owned by [HomeScreen] (hoisted
 * outside its `BoxWithConstraints` so it survives a layout flip) and passed in; this only lays the
 * panes out.
 */
@Composable
internal fun TriplePaneContent(
    vm: HomeViewModel,
    layoutVm: HomeLayoutViewModel,
    notifVm: NotificationCenterViewModel,
    contentWidth: Dp,
    feedListPaneWidth: Double,
    articleListPaneWidth: Double,
    keyboardPane: HomePane,
    keyboardNavActive: Boolean,
    dragOverlay: FeedDragOverlayState,
    feedListRenameRequestId: Int,
    feedListDeleteRequestId: Int,
    urlCopier: ArticleUrlCopier,
    copyArticleRowUrl: (ArticleListRow) -> Unit,
    shareArticleRow: ((ArticleListRow) -> Unit)?,
    onActivatePane: (HomePane) -> Unit,
    onAddFeedClick: () -> Unit,
    onFeedListTextInputChange: (HomeTextInput?) -> Unit,
) {
    val density = LocalDensity.current
    // Dual/Triple keep the selection highlight: the selected row's pane stays on screen alongside
    // the pane it opened. (Single's narrow-only suppression lives in NarrowPaneContent, alongside
    // its own drawer-content override.)
    CompositionLocalProvider(LocalRowSelectionVisible provides true) {
        val dividerWidth = PANE_DIVIDER_WIDTH.dp
        // coerceAtLeast(0.dp): with WINDOW_MIN_WIDTH >= TRIPLE_PANE_MIN_WIDTH, this
        // shouldn't go negative in steady state, but a transient pre-layout frame
        // (contentWidth == 0) must not produce a negative Dp, which Modifier.width() rejects.
        val availableForPanes = (contentWidth - dividerWidth * 2 - DETAIL_PANE_MIN_WIDTH.dp).coerceAtLeast(0.dp)
        val (displayedFeedWidth, displayedArticleWidth) =
            triplePaneWidths(availableForPanes, feedListPaneWidth.dp, articleListPaneWidth.dp)

        Row(Modifier.fillMaxSize().windowInsetsPadding(horizontalSafeDrawing)) {
            FeedListPane(
                vm,
                focused = keyboardPane == HomePane.FeedList && keyboardNavActive,
                dragOverlay = dragOverlay,
                onActivated = { onActivatePane(HomePane.FeedList) },
                modifier = Modifier.width(displayedFeedWidth),
                onAddFeedClick = onAddFeedClick,
                onTextInputFocusChange = onFeedListTextInputChange,
                renameSelectedRequestId = feedListRenameRequestId,
                deleteSelectedRequestId = feedListDeleteRequestId,
                notifVm = notifVm,
            )
            ResizableDivider(onDrag = { deltaPx ->
                layoutVm.setFeedListPaneWidth(feedListPaneWidth + with(density) { deltaPx.toDp().value })
            })
            ArticleListPane(
                vm,
                focused = keyboardPane == HomePane.ArticleList && keyboardNavActive,
                onActivated = { onActivatePane(HomePane.ArticleList) },
                modifier = Modifier.width(displayedArticleWidth),
                notifVm = notifVm,
                onAddFeedClick = onAddFeedClick,
                onCopyArticleUrl = copyArticleRowUrl,
                onOpenArticleInBrowser = openArticleRowInBrowser,
                onShareArticle = shareArticleRow,
            )
            ResizableDivider(onDrag = { deltaPx ->
                layoutVm.setArticleListPaneWidth(articleListPaneWidth + with(density) { deltaPx.toDp().value })
            })
            ArticleDetailPane(
                vm,
                modifier = Modifier.weight(1f),
                onActivated = { onActivatePane(HomePane.ArticleDetail) },
                copyPulse = urlCopier.pulse,
                onCopyUrl = copyArticleRowUrl,
                onOpenInBrowser = openArticleRowInBrowser,
                onShare = shareArticleRow,
            )
        }
    }
}

/**
 * [HomeScreen]'s narrow-layout branch ([PaneLayout.Single] / [PaneLayout.Dual]): the feed list as
 * a modal navigation drawer, and the article list and reader hosted by [NarrowPaneRow].
 * [drawerState], [paneState] and [readerBack] are [HomeScreen]'s own, hoisted outside its
 * `BoxWithConstraints` so they survive a Triple<->narrow layout flip — never remember them here.
 */
@Composable
internal fun NarrowPaneContent(
    vm: HomeViewModel,
    notifVm: NotificationCenterViewModel,
    layout: PaneLayout,
    contentWidth: Dp,
    focusedPane: HomePane,
    drawerState: DrawerState,
    paneState: SaveableStateHolder,
    readerBack: ReaderBackController,
    readerBackListBehind: Boolean,
    scope: CoroutineScope,
    keyboardPane: HomePane,
    keyboardNavActive: Boolean,
    dragOverlay: FeedDragOverlayState,
    feedListRenameRequestId: Int,
    feedListDeleteRequestId: Int,
    articleReturnRipplePulse: Int,
    urlCopier: ArticleUrlCopier,
    copyArticleRowUrl: (ArticleListRow) -> Unit,
    shareArticleRow: ((ArticleListRow) -> Unit)?,
    articleSwipeNavigation: ArticleSwipeNavigation,
    onReturnKeyboardFocusToRoot: () -> Unit,
    onActivatePane: (HomePane) -> Unit,
    onSetFocusedPane: (HomePane) -> Unit,
    onBack: () -> Unit,
    onAddFeedClick: () -> Unit,
    onFeedListTextInputChange: (HomeTextInput?) -> Unit,
    onArticleListTextInputChange: (HomeTextInput?) -> Unit,
) {
    // Single/Dual: the feed list is a modal navigation drawer rather than an
    // on-screen pane (see HomePaneLayout.kt's feedListIsDrawer) — no resizable
    // dividers (nothing to drag on a phone/narrow window) and so no persisted pane
    // widths for the two panes NarrowPaneRow does show. Where both are on screen
    // (Dual) it sizes them the same way TriplePaneContent does: the article
    // list at a fixed width capped at its own default (dualPaneArticleListWidth),
    // the reader taking whatever is left. See HomePaneLayout.kt's visiblePanes for
    // what those panes are at each depth, and NarrowPaneRow for why they're emitted
    // from fixed positions there rather than iterated over (it is what preserves
    // each pane's scroll position across the stack's comings and goings).
    val visible = visiblePanes(layout, focusedPane.ordinal + 1)
    ModalNavigationDrawer(
        drawerState = drawerState,
        // ModalNavigationDrawer claims the whole root Box for an edge-swipe-to-open
        // gesture, which would otherwise fight the reader's own swipe-to-navigate
        // (ArticleSwipeNav) for the same horizontal drag. Open: always enabled, so
        // a swipe-to-dismiss and a scrim tap both still close it. Closed: only
        // where the reader isn't on screen to swipe (Single's article list depth) —
        // Dual and Single's article-detail depth open the drawer via the hamburger
        // button only. dragOverlay.item == null additionally guards a feed drag in
        // progress inside the drawer from being misread as this same gesture.
        // An article row's own swipe (articleRowSwipe) is a child of this drawer, so
        // it claims a horizontal drag that starts on a row first: there the drag acts
        // on the row, and only a drag started off the rows opens the drawer.
        gesturesEnabled = dragOverlay.item == null &&
            (drawerState.isOpen || HomePane.ArticleDetail !in visible),
        drawerContent = {
            // The drawer's whole purpose is showing *where you are* — the current
            // feed/folder/tag/quick-filter selection must stay highlighted while
            // it's open, exactly like Gmail highlighting the current label. The
            // Single-only suppression below doesn't apply here: this is an overlay
            // the user is looking at right now, not a screen navigated away from.
            CompositionLocalProvider(LocalRowSelectionVisible provides true) {
                ModalDrawerSheet(
                    drawerState = drawerState,
                    modifier = Modifier.width(
                        drawerSheetWidth(contentWidth, startInset = horizontalSafeInsets().start),
                    ),
                    // The sheet starts at the window's edge, so its content has to clear a display
                    // cutout there as well as the system bars M3's default covers.
                    windowInsets = DrawerDefaults.windowInsets
                        .union(WindowInsets.safeDrawing.only(WindowInsetsSides.Start)),
                ) {
                    FeedListPane(
                        vm,
                        focused = keyboardPane == HomePane.FeedList && keyboardNavActive,
                        dragOverlay = dragOverlay,
                        onActivated = onReturnKeyboardFocusToRoot,
                        onAddFeedClick = onAddFeedClick,
                        onTextInputFocusChange = onFeedListTextInputChange,
                        renameSelectedRequestId = feedListRenameRequestId,
                        deleteSelectedRequestId = feedListDeleteRequestId,
                        notifVm = notifVm,
                        onNotificationNavigated = { scope.launch { drawerState.close() } },
                        onSelectionAdvance = {
                            // Also advances focusedPane, not just the drawer: at
                            // PaneLayout.Dual, closing the drawer without this could
                            // leave focusedPane stuck at whatever it was before the
                            // drawer opened (e.g. ArticleDetail), and the article
                            // list unable to receive ↑/↓ afterwards. Single always
                            // resolves ArticleList already (the drawer is only
                            // reachable from that depth there), so this is a no-op there.
                            onSetFocusedPane(HomePane.ArticleList)
                            scope.launch { drawerState.close() }
                        },
                    )
                }
            }
        },
    ) {
        // Single: tapping a row navigates away from it (drills into the article
        // list, or the article detail), so a lingering selection highlight there
        // would mark a row the user can no longer see — see
        // LocalRowSelectionVisible's own KDoc. Dual keeps it: both panes it shows
        // stay on screen throughout.
        CompositionLocalProvider(LocalRowSelectionVisible provides (layout != PaneLayout.Single)) {
            NarrowPaneRow(
                visible,
                contentWidth,
                Modifier.fillMaxSize().windowInsetsPadding(horizontalSafeDrawing),
                paneState,
                listBehind = readerBackListBehind,
                backGesture = { readerBack.gesture },
            ) { pane, paneModifier ->
                when (pane) {
                    HomePane.FeedList ->
                        error("The feed list is a drawer at a narrow PaneLayout, never a NarrowPaneRow pane.")
                    HomePane.ArticleList -> ArticleListPane(
                        vm,
                        focused = keyboardPane == HomePane.ArticleList && keyboardNavActive,
                        onActivated = { onActivatePane(HomePane.ArticleList) },
                        modifier = paneModifier,
                        notifVm = notifVm,
                        // No-op at PaneLayout.Dual — mirrors ArticleListPane's own
                        // KDoc on this parameter ("No-op at PaneLayout.Triple, where
                        // every pane is already visible and there is nowhere to advance
                        // to"), which applies here just as much: Dual's visiblePanes
                        // never changes with depth (both panes are already on screen),
                        // so advancing focusedPane to ArticleDetail here would only
                        // leave the tapped article-list row unable to receive ↑/↓
                        // afterwards with nothing to show for it on screen.
                        onSelectionAdvance = {
                            if (layout == PaneLayout.Single) onSetFocusedPane(HomePane.ArticleDetail)
                        },
                        onOpenDrawer = { scope.launch { drawerState.open() } },
                        onExitSearch = onBack,
                        onTextInputFocusChange = onArticleListTextInputChange,
                        // Only while the bar is closed: once already open, there is
                        // nowhere further to advance to (see ArticleListTopBar's own
                        // KDoc on onSearchClick). Doesn't advance the navigation stack —
                        // the field lives on this same pane. setFocusedPane is still
                        // required at PaneLayout.Dual: the search icon's own onClick
                        // never reaches paneActivation (a separate, unchained click
                        // handler — see ArticleListPaneContent), so without this,
                        // focusedPane could still be ArticleDetail (both panes are on
                        // screen at Dual) and homeBackAction would never resolve to
                        // CloseSearchBar.
                        onSearchClick = {
                            onSetFocusedPane(HomePane.ArticleList)
                            vm.setSearchBarVisible(true)
                            vm.requestSearchFocus()
                        },
                        returnRipplePulse = readerBackListPulse(articleReturnRipplePulse, readerBackListBehind),
                        onAddFeedClick = onAddFeedClick,
                        onCopyArticleUrl = copyArticleRowUrl,
                        onOpenArticleInBrowser = openArticleRowInBrowser,
                        onShareArticle = shareArticleRow,
                    )
                    HomePane.ArticleDetail -> ArticleDetailPane(
                        vm,
                        modifier = paneModifier,
                        onActivated = { onActivatePane(HomePane.ArticleDetail) },
                        copyPulse = urlCopier.pulse,
                        onCopyUrl = copyArticleRowUrl,
                        onOpenInBrowser = openArticleRowInBrowser,
                        onShare = shareArticleRow,
                        // Only where the article list isn't on screen beside this one
                        // to return to — PaneLayout.Single's article-detail depth. At
                        // Dual the reader is a permanent neighbor of the article list,
                        // like Gmail's own tablet reading pane, with no back button —
                        // swipeNavigation below is what still lets it move between
                        // articles there.
                        onNavigateUp = if (HomePane.ArticleList !in visible) onBack else null,
                        swipeNavigation = articleSwipeNavigation,
                    )
                }
            }
        }
    }
}
