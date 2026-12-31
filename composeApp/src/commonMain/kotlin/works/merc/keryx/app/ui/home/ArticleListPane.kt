package works.merc.keryx.app.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.windowInsetsPadding
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.core.encode
import works.merc.keryx.app.core.searchTerms
import works.merc.keryx.app.domain.ArticleListRow
import works.merc.keryx.app.domain.displayTitle
import works.merc.keryx.app.platform.NativeCheckMenuItem
import works.merc.keryx.app.platform.NativeMenuSeparator
import works.merc.keryx.app.platform.NativeMenuAnchor
import works.merc.keryx.app.platform.NativeMenuEntry
import works.merc.keryx.app.platform.NativeMenuShortcut
import works.merc.keryx.app.platform.VerticalScrollbarIfNeeded
import works.merc.keryx.app.platform.WindowDragArea
import works.merc.keryx.app.platform.nativeContextMenu
import works.merc.keryx.app.presentation.home.ArticleListBody
import works.merc.keryx.app.presentation.home.ArticleListMode
import works.merc.keryx.app.presentation.home.ArticleSwipeAction
import works.merc.keryx.app.presentation.home.listModeChecked
import works.merc.keryx.app.presentation.home.HomeViewModel
import works.merc.keryx.app.presentation.home.articleListCatchingUp
import works.merc.keryx.app.presentation.home.articleListOrdinalName
import works.merc.keryx.app.resources.Res
import works.merc.keryx.app.resources.common_back
import works.merc.keryx.app.resources.home_all_feeds
import works.merc.keryx.app.resources.home_list_mode
import works.merc.keryx.app.resources.home_list_mode_all
import works.merc.keryx.app.resources.home_list_mode_starred
import works.merc.keryx.app.resources.home_list_mode_unread
import works.merc.keryx.app.resources.home_mark_all_read
import works.merc.keryx.app.resources.home_add_feed
import works.merc.keryx.app.resources.home_no_articles
import works.merc.keryx.app.resources.home_no_feeds
import works.merc.keryx.app.resources.home_no_starred_articles
import works.merc.keryx.app.resources.home_open_feed_list
import works.merc.keryx.app.resources.home_open_feed_list_with_notifications
import works.merc.keryx.app.resources.home_refresh_this_list
import works.merc.keryx.app.resources.home_search_clear
import works.merc.keryx.app.resources.home_search_no_results
import works.merc.keryx.app.resources.home_search_placeholder
import works.merc.keryx.app.resources.home_search
import works.merc.keryx.app.resources.home_search_too_short
import works.merc.keryx.app.resources.home_search_try_all_feeds
import works.merc.keryx.app.resources.home_show_all_articles
import works.merc.keryx.app.resources.home_sort_newest
import works.merc.keryx.app.resources.home_sort_oldest
import works.merc.keryx.app.resources.home_starred
import works.merc.keryx.app.ui.common.FlatButton
import works.merc.keryx.app.ui.common.FlatTonalButton
import works.merc.keryx.app.ui.common.KeryxBadgedIcon
import works.merc.keryx.app.ui.common.KeryxExpandedSearchBar
import works.merc.keryx.app.ui.common.KeryxIcon
import works.merc.keryx.app.ui.common.KeryxIcons
import works.merc.keryx.app.ui.common.KeryxPaneTopBar
import works.merc.keryx.app.ui.common.MenuChip
import works.merc.keryx.app.ui.common.ToolbarIconGroup
import works.merc.keryx.app.ui.common.TooltipIconButton

/**
 * Displays the article list for the current filter, narrowed by search when active.
 *
 * Search is orthogonal to [ArticleFilter] (see `HomeViewModel`'s own "Search" section): the query
 * narrows whichever filter is already selected rather than displacing it, so this pane's content
 * is always exactly one of two things — the current filter's own list, or that filter's search
 * results — decided purely by [HomeViewModel.searchActive]. There is no separate "Search pane";
 * both are rendered by the same [ArticleListPaneContent] call below, just fed different `articles`/
 * `listState`, which is what lets each keep its own independent scroll position across a query
 * being typed and cleared again — no snapshot/restore machinery needed.
 *
 * @param vm The view model providing article, feed, selection, and filter state.
 * @param focused Whether the pane currently has focus.
 * @param onActivated Called when the pane becomes active.
 * @param modifier Modifier applied to the pane.
 * @param notifVm Supplies the notification count badged on the drawer button (the notification
 *   center itself is opened from `FeedListPane`'s footer row — see [NotificationCenterRow]).
 * @param onSelectionAdvance Called after an article is selected, in addition to [onActivated] —
 *   see `HomeScreen`'s pane-layout wiring. No-op at both [PaneLayout.Triple] and [PaneLayout.Dual],
 *   where every pane `visiblePanes` returns is already on screen and there is nowhere to advance
 *   to (`HomeScreen` itself gates this to fire only at [PaneLayout.Single], the one layout where
 *   selecting an article actually changes which panes are visible).
 * @param onOpenDrawer Renders the pane's own leading hamburger-button-and-title row when non-null
 *   — this pane is being shown at a narrow [PaneLayout], where the feed list is a modal navigation
 *   drawer (see `HomePaneLayout.kt`'s `feedListIsDrawer`) rather than an on-screen pane, and this is
 *   the button that opens it. `null` (the default) omits that row entirely rather than rendering it
 *   disabled, since a [PaneLayout.Triple] pane has no drawer to open at all — the row's presence
 *   therefore depends only on the layout, never on the navigation stack's current depth. Always
 *   enabled when non-null: unlike a "back" action, opening the drawer is never contextually unavailable.
 * @param onTextInputFocusChange Reports [HomeTextInput.SearchField] while this pane's own expanded
 *   search field (present at a narrow layout — [onExitSearch] non-null — while the bar is open)
 *   holds focus, `null` otherwise — same contract as `FeedListPane`'s own parameter of that name, so
 *   `HomeScreen` can suppress bare-key shortcuts while the user is typing regardless of which pane
 *   the field currently lives in.
 * @param onSearchClick Adds a search entry point to this pane's own top bar when non-null — the
 *   search icon `ui-guidelines`' "Pane structure & tonal roles" section places at the head of this
 *   pane's header row. Omitted once the expanded search bar is already open: there is nowhere
 *   further to advance to.
 * @param onExitSearch The narrow layout's own back arrow inside the expanded search bar — closes
 *   the bar rather than opening the feed-list drawer (a distinct action from [onOpenDrawer] — see
 *   `HomePaneLayout.kt`'s `homeBackAction`/`HomeBackAction.CloseSearchBar`). `null` at
 *   [PaneLayout.Triple], same boundary as [onOpenDrawer] — the field there lives permanently in
 *   `FeedListPane`'s sidebar instead, with no bar of its own to close.
 * @param onAddFeedClick Invoked from the empty state's "Add feed" button, shown instead of the
 *   usual "no articles" message when there are no feeds at all — see [ArticleListPaneContent]'s own
 *   KDoc. `null` hides the button (leaving the message on its own); every real caller supplies it.
 * @param onCopyArticleUrl An article row's "Copy URL" context-menu item. `HomeScreen` routes it
 *   through the same handler as the keyboard shortcut and menu bar so the reader shows the same
 *   copied feedback; the default copies with no feedback.
 * @param onOpenArticleInBrowser An article row's "Open in Browser" context-menu item — the same
 *   guarded handler ([openInBrowserIfAllowed]) as the reader's button, the keyboard shortcut and the
 *   menu bar, so only an http(s) URL is ever opened.
 * @param onShareArticle An article row's "Share" context-menu item — the same [ArticleSharer.share]
 *   as the reader's share button. `null` (the default, and what `HomeScreen` passes where the
 *   platform has no share sheet) leaves the item out.
 */
@Composable
fun ArticleListPane(
    vm: HomeViewModel,
    focused: Boolean,
    onActivated: () -> Unit,
    modifier: Modifier = Modifier,
    notifVm: NotificationCenterViewModel? = null,
    onSelectionAdvance: () -> Unit = {},
    onOpenDrawer: (() -> Unit)? = null,
    onExitSearch: (() -> Unit)? = null,
    onAddFeedClick: (() -> Unit)? = null,
    onTextInputFocusChange: (HomeTextInput?) -> Unit = {},
    onSearchClick: (() -> Unit)? = null,
    returnRipplePulse: Int = 0,
    onCopyArticleUrl: (ArticleListRow) -> Unit = rememberPlainArticleUrlCopy(),
    onOpenArticleInBrowser: (ArticleListRow) -> Unit = openArticleRowInBrowser,
    onShareArticle: ((ArticleListRow) -> Unit)? = null,
    // Overridable only so a desktopTest can exercise the touch-primary pull-to-refresh path without
    // a real touch-primary platform to run on; every real call site relies on the default.
    isTouchPrimary: Boolean = works.merc.keryx.app.platform.isTouchPrimary,
) {
    val filter by vm.filter.collectAsState()
    val feeds by vm.structuralFeeds.collectAsState()
    val labels by vm.tagFolderLabels.collectAsState()
    val title = onOpenDrawer?.let {
        val resolved = articleListOrdinalName(
            filter = filter,
            feeds = feeds,
            labels = labels,
            allLabel = stringResource(Res.string.home_all_feeds),
            starredLabel = stringResource(Res.string.home_starred),
        )
        nameWithOrdinal(resolved)
    }
    val feedTitles = remember(feeds) { feeds.associate { it.id to it.displayTitle() } }
    val feedFavicons = remember(feeds) { feeds.associate { it.id to it.favicon_url } }

    val query by vm.searchQuery.collectAsState()
    val searchBarVisible by vm.searchBarVisible.collectAsState()
    val searchActive by vm.searchActive.collectAsState()
    // The selection itself, not the hydrated article: the highlight and scroll-into-view follow the
    // click at once rather than once the reader's body lookup returns (it can wait out a write lock).
    val selectedId by vm.selectedArticleId.collectAsState()
    // What scrolls the selection into view — not selectedId itself, which also moves back without
    // the user acting (a selection found tombstoned) and must not move the list.
    val revealRequest by vm.selectionRevealRequests.collectAsState()
    val listMode by vm.mode.collectAsState()
    val starredModeEnabled by vm.starredModeEnabled.collectAsState()
    val newestFirst by vm.newestFirst.collectAsState()
    val notificationCount = notificationCountOf(notifVm)

    // Two independent LazyListStates, one per mode, both declared unconditionally so switching
    // between them (typing/clearing a query) never disposes either one's scroll position — see
    // this file's own module KDoc. Reset to the top when the user switches feed/tag/folder/scope,
    // so a new list never opens scrolled to the previous one's offset; only fires on an actual
    // switch (not the first composition), so a restored last-selected article's
    // scroll-into-view isn't clobbered. A switch is a new selection generation
    // (HomeViewModel.filterSelection) to a different filter: a merge re-keying the selected tag or
    // folder changes the filter but keeps the generation, so the list stays where it is; and the
    // saved generation of a previous process (rememberSaveable outlives the ViewModel, whose
    // generation restarts at 0) is compared only under the same ViewModel's token: with another
    // token (a restored process) the generations are not comparable, so the saved filter alone
    // decides — the same list is no switch, a different one is, even when both generations are 0.
    val baseListState = rememberLazyListState()
    val searchListState = rememberLazyListState()
    val filterSelection by vm.filterSelection.collectAsState()
    var lastFilter by rememberSaveable { mutableStateOf(filterSelection.filter.encode()) }
    var lastGeneration by rememberSaveable { mutableStateOf(filterSelection.generation) }
    var lastToken by rememberSaveable { mutableStateOf(vm.instanceToken) }
    // A switch whose scroll to the top has not completed yet, per list. scrollToItem suspends until its
    // list is measured — the search list's, while no search is showing, until one is — so a run of the
    // effect below can be cancelled by the next selection value (a re-key arriving after the user's
    // switch, say) before it has scrolled; that next run still owes the scroll, and only that one.
    var baseTopResetPending by rememberSaveable { mutableStateOf(false) }
    var searchTopResetPending by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(filterSelection) {
        val encoded = filterSelection.filter.encode()
        // A generation saved under another ViewModel's token is not comparable: only the filter says
        // whether the list changed.
        val generationMoved = lastToken != vm.instanceToken || filterSelection.generation != lastGeneration
        if (generationMoved && encoded != lastFilter) {
            baseTopResetPending = true
            searchTopResetPending = true
        }
        // Recorded before scrolling, for the same reason: a cancelled run must not leave this value
        // unrecorded, or the next one would be compared against a stale generation and a re-key taken
        // for a switch.
        lastFilter = encoded
        lastGeneration = filterSelection.generation
        lastToken = vm.instanceToken
        if (baseTopResetPending) {
            launch {
                baseListState.scrollToItem(0)
                baseTopResetPending = false
            }
        }
        if (searchTopResetPending) {
            launch {
                searchListState.scrollToItem(0)
                searchTopResetPending = false
            }
        }
    }
    // The search results list goes back to the top when the user changes the query, as it does for a
    // filter: the new results are a different list, and the position in the previous one (a long way
    // down, say) means nothing in it. The first composition and a pane remount keep the position —
    // `lastQuery` is saved, so coming back from an article leaves the results where they were.
    var lastQuery by rememberSaveable { mutableStateOf(query) }
    LaunchedEffect(query) {
        if (query != lastQuery) {
            searchListState.scrollToItem(0)
            lastQuery = query
        }
    }

    // Whether the expanded search bar (a narrow-layout-only header replacing the hamburger/title
    // row) is actually on screen right now — onExitSearch is non-null at a narrow layout
    // regardless of whether the bar happens to be open.
    val barShown = onExitSearch != null && searchBarVisible

    // Consumes HomeViewModel's pendingSearchFocus latch — only once the bar is actually rendered
    // (barShown), so the FocusRequester below is guaranteed to be attached to something on screen
    // when requestFocus() is called (see HomeViewModel.requestSearchFocus's KDoc on why this is a
    // latch rather than a one-shot event in the first place).
    val searchFocusRequester = remember { FocusRequester() }
    val pendingSearchFocus by vm.pendingSearchFocus.collectAsState()
    LaunchedEffect(pendingSearchFocus, barShown) {
        if (!barShown || !pendingSearchFocus) return@LaunchedEffect
        searchFocusRequester.requestFocus()
        vm.consumeSearchFocusRequest()
    }
    // The field reports its focus as gone whenever the bar hides (searchBarVisible flips false, so
    // KeryxExpandedSearchBar itself leaves composition) or this whole pane unmounts — a
    // LaunchedEffect merely being cancelled does not report false on its own, and a stuck `true`
    // would permanently suppress bare-key shortcuts (see HomeScreen's own textInputFocused KDoc).
    DisposableEffect(barShown) {
        onDispose { onTextInputFocusChange(null) }
    }

    val header: (@Composable () -> Unit)? = if (barShown) {
        // barShown already established onExitSearch != null; captured here as a local val so the
        // lambda below doesn't need a redundant safe call on it.
        val exitSearch = onExitSearch
        {
            val keyboardController = LocalSoftwareKeyboardController.current
            KeryxExpandedSearchBar(
                query = query,
                onQueryChange = { vm.setSearchQuery(it) },
                placeholder = stringResource(Res.string.home_search_placeholder),
                onNavigateUp = exitSearch,
                navigateUpContentDescription = stringResource(Res.string.common_back),
                clearContentDescription = stringResource(Res.string.home_search_clear),
                onSearchAction = { keyboardController?.hide() },
                modifier = Modifier.padding(top = 4.dp),
                fieldModifier = Modifier
                    .focusRequester(searchFocusRequester)
                    .onFocusChanged { onTextInputFocusChange(if (it.isFocused) HomeTextInput.SearchField else null) },
            )
        }
    } else {
        null
    }

    // The two branches below differ only in these values — see ArticleListPaneContent's own
    // KDoc for exactly which. Collecting each mode's own state only inside its branch (rather
    // than both unconditionally) is deliberate: it avoids subscribing to search results/the
    // debounce state while search isn't even active, and vice versa.
    val articles: List<ArticleListRow>
    val listState: LazyListState
    val branchOnAddFeedClick: (() -> Unit)?
    val hasNoFeeds: Boolean
    val loading: Boolean
    val sortEnabled: Boolean
    val titleMarkedById: Map<String, String>?
    val emptyContent: (@Composable () -> Unit)?
    val onShowAllArticles: (() -> Unit)?

    if (!searchActive) {
        val baseArticles by vm.articles.collectAsState()
        val body by vm.articleListBody.collectAsState()
        val viewModelHasRows by vm.articleListHasRows.collectAsState()
        articles = baseArticles
        listState = baseListState
        branchOnAddFeedClick = onAddFeedClick
        hasNoFeeds = body == ArticleListBody.NoFeeds
        loading = body == ArticleListBody.Pending || articleListCatchingUp(baseArticles.size, viewModelHasRows)
        sortEnabled = true
        titleMarkedById = null
        emptyContent = null
        // Starred mode can narrow a list to nothing; its empty state says so and offers the way out.
        onShowAllArticles = if (listMode == ArticleListMode.Starred) {
            { vm.setMode(ArticleListMode.All) }
        } else {
            null
        }
    } else {
        // Rows and their highlights come as one value, so they are always from the same search.
        val display by vm.searchListDisplay.collectAsState()
        val searching by vm.searching.collectAsState()
        // A query has usable terms once at least one word is 2+ characters (searched via the
        // trigram index at 3+, or a LIKE fallback at exactly 2 — see FtsSearch). A lone 1-character
        // word, or "a b" where every word is too short, count as no terms.
        val hasValidTerms = searchTerms(query).isNotEmpty()

        // Keep the keyboard-selected result in view — on the same rule as ArticleListPaneContent's
        // own effect for the base list: when the user selects (revealRequest) and when results first
        // arrive, never because their contents changed. A background write re-running the search,
        // or a selection handed back after a tombstone, must not pull the list to the selection.
        // `display` is read through its State delegate, so the effect sees the latest list.
        LaunchedEffect(revealRequest, display.rows.isNotEmpty()) {
            val index = display.rows.indexOfFirst { it.id == selectedId }
            if (index !in display.rows.indices) return@LaunchedEffect
            searchListState.scrollToIndexIfNeeded(index)
        }

        // Mapped once per snapshot by the ViewModel, so an unrelated recomposition of this pane
        // (a keystroke, the searching flag) hands ArticleListPaneContent the same list instance
        // and lets it skip.
        articles = display.rows
        listState = searchListState
        branchOnAddFeedClick = null
        hasNoFeeds = false
        loading = false
        sortEnabled = false
        titleMarkedById = display.titleMarkedById
        onShowAllArticles = null
        emptyContent = when {
            !hasValidTerms -> {
                { CenteredHint(stringResource(Res.string.home_search_too_short)) }
            }
            // Hold (blank) while the debounced search for the current query/filter is still in
            // flight, instead of flashing "no results" between keystrokes (or right after switching
            // filters) before the real results land. Any previous non-empty results keep showing
            // (the `else` branch below) until the new ones land.
            display.rows.isEmpty() && searching -> {
                {}
            }
            display.rows.isEmpty() -> {
                { NoSearchResultsHint(scopedBelowAllFeeds = filter != ArticleFilter.All) }
            }
            else -> null
        }
    }

    val pullRefreshingFilters by vm.pullRefreshingFilters.collectAsState()
    val onPullRefresh: (() -> Unit)? =
        if (pullRefreshAvailable(isTouchPrimary, searchActive, hasNoFeeds = feeds.isEmpty())) vm::pullToRefresh else null

    // Reports which articles are actually on screen, so HomeViewModel can drop them from the "new
    // articles" pill's count — and measure which side of the viewport the rest sit on, since only
    // the fresh side counts (freshSideUnseenCount). See NewArticleTracking's own KDoc. layoutInfo
    // is read only inside snapshotFlow, never in composition (see the ui-guidelines skill's
    // "Scroll indicators" section), so a scroll never recomposes this pane. Suppressed during
    // search: the pill's own
    // count is already forced to 0 there (HomeViewModel.newArticleCount), so reporting search
    // results as "seen" would just spend cycles on ids that were never counted as unseen anyway.
    LaunchedEffect(listState, searchActive) {
        if (searchActive) return@LaunchedEffect
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? String } }
            .distinctUntilChanged()
            .collect { vm.markArticlesSeen(it) }
    }

    val newArticleCount by vm.newArticleCount.collectAsState()
    val pillScope = rememberCoroutineScope()
    val onNewArticlesClick: () -> Unit = {
        vm.markAllArticlesSeen()
        pillScope.launch {
            listState.scrollToItem(if (newestFirst) 0 else articles.lastIndex.coerceAtLeast(0))
        }
    }

    ArticleListPaneContent(
        articles = articles,
        feedTitles = feedTitles,
        feedFavicons = feedFavicons,
        selectedId = selectedId,
        revealRequest = revealRequest,
        listMode = listMode,
        starredModeEnabled = starredModeEnabled,
        // Deliberately the real sort direction even while search disables the sort items — search
        // order is always FTS5 relevance rank, but the menu still checks the current direction.
        newestFirst = newestFirst,
        focused = focused,
        onSelectListMode = vm::setMode,
        onSetNewestFirst = vm::setNewestFirst,
        onMarkAllRead = { vm.markAllRead() },
        onSelectArticle = { vm.selectArticle(it); onActivated(); onSelectionAdvance() },
        onSetRead = { article, read -> vm.setRead(article, read) },
        onSetStarred = { article, starred -> vm.setStarred(article, starred) },
        onSwipeArticle = vm::performSwipeAction,
        onCopyArticleUrl = onCopyArticleUrl,
        onOpenArticleInBrowser = onOpenArticleInBrowser,
        onShareArticle = onShareArticle,
        modifier = modifier,
        listState = listState,
        returnRipplePulse = returnRipplePulse,
        onActivated = onActivated,
        notificationCount = notificationCount,
        onOpenDrawer = if (barShown) null else onOpenDrawer,
        title = if (barShown) null else title,
        onSearchClick = if (barShown) null else onSearchClick,
        hasNoFeeds = hasNoFeeds,
        loading = loading,
        onAddFeedClick = branchOnAddFeedClick,
        sortEnabled = sortEnabled,
        titleMarkedById = titleMarkedById,
        emptyContent = emptyContent,
        onShowAllArticles = onShowAllArticles,
        header = header,
        // Gated by pullRefreshAvailable (touch-primary only, never over search results or with no
        // feeds). The scope is the current selection's own feeds; see HomeRefreshController.pullToRefresh.
        onPullRefresh = onPullRefresh,
        // Only the list whose own pull is still running shows the indicator — another selection
        // switched to mid-pull is not the list being refreshed.
        pullRefreshing = onPullRefresh != null && filter in pullRefreshingFilters,
        newArticleCount = newArticleCount,
        onNewArticlesClick = onNewArticlesClick,
    )
}

/**
 * The "no matches" hint shown when a search under [scopedBelowAllFeeds] came back empty — with a
 * secondary line pointing at "All Feeds" only when the search was actually narrowed to something
 * less than that, since switching to All wouldn't change anything otherwise. The scope can be a
 * single feed, a folder, a tag, or Starred — anything but All itself.
 */
@Composable
private fun NoSearchResultsHint(scopedBelowAllFeeds: Boolean) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                stringResource(Res.string.home_search_no_results),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (scopedBelowAllFeeds) {
                Text(
                    stringResource(Res.string.home_search_try_all_feeds),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * The top bar shared by every mode [ArticleListPaneContent] renders (the current filter's own list,
 * or its search results): list-mode chip, mark-all-read. The notification center is opened from
 * `FeedListPane`'s footer instead ([NotificationCenterRow]); at a narrow layout its count is badged on
 * the drawer button ([notificationCount]). Hide read is a
 * View-menu command rather than a toolbar button: it is rarely needed, since a manual refresh or
 * sync, a filter switch and choosing Unread all clear the read rows the same way.
 *
 * The list mode ([listMode]) is a pop-up button — a [MenuChip] wearing the filter icon and naming
 * the current mode, opening a native menu ([listModeMenuEntries]) — rather than a segmented control:
 * three labelled segments do not fit the pane's 240dp minimum width beside the other controls. The
 * chip is filled whenever the mode narrows the list, so a narrowed list never looks like the whole
 * filter. The same menu holds the sort order below a separator (as the Apple app's menu does) rather
 * than a toolbar button of its own, since the order is rarely changed; when [sortEnabled] is false
 * (search is active, where the result order is fixed — FTS5 relevance rank, or recency when every
 * term is too short to be ranked, see FtsSearch) those items are disabled.
 *
 * When [onOpenDrawer] is non-null (this pane is shown at a narrow [PaneLayout], where the feed
 * list is a modal navigation drawer rather than an on-screen pane — see `ArticleListPane`'s KDoc),
 * a leading hamburger-button-and-[title] row is added above the controls row rather than folded
 * into it: the controls row is unchanged from [PaneLayout.Triple]/[PaneLayout.Dual] so the
 * mode chip stays reachable at every width instead of being dropped for space. That row
 * is laid out for the whole time the pane stays at a narrow layout — unlike a "back" button,
 * opening the drawer is never contextually unavailable, so there is no enabled/disabled state to
 * track and the row's presence depends only on [onOpenDrawer]'s own nullness.
 *
 * [onSearchClick], when non-null, sits in that same leading row's trailing slot — narrow-only,
 * since [PaneLayout.Triple] has no such row at all and keeps its own editable search field in
 * `FeedListPane`'s sidebar instead (see `ArticleListPane`'s own KDoc).
 *
 * @param onSearchClick The entry point into search at a narrow layout (before this, folded into
 *   [onOpenDrawer]'s own leading row rather than the controls row's [ToolbarIconGroup] below —
 *   see this composable's own KDoc above). `null` once the expanded search bar is already open:
 *   there is nowhere further to advance to.
 */
@Composable
internal fun ArticleListTopBar(
    listMode: ArticleListMode,
    onSelectListMode: (ArticleListMode) -> Unit,
    newestFirst: Boolean,
    onSetNewestFirst: (Boolean) -> Unit,
    onMarkAllRead: () -> Unit,
    starredModeEnabled: Boolean = true,
    sortEnabled: Boolean = true,
    notificationCount: Int = 0,
    onOpenDrawer: (() -> Unit)? = null,
    title: String? = null,
    onSearchClick: (() -> Unit)? = null,
) {
    WindowDragArea(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth()) {
            if (onOpenDrawer != null) {
                val openDrawerLabel = stringResource(Res.string.home_open_feed_list)
                KeryxPaneTopBar(
                    modifier = Modifier.padding(start = 4.dp, end = 8.dp, top = 4.dp),
                    title = title.orEmpty(),
                    navigationIcon = {
                        TooltipIconButton(tooltip = openDrawerLabel, onClick = onOpenDrawer) {
                            // The notification center lives in the drawer's footer, so while the
                            // drawer is closed its count rides on the button that opens it.
                            val drawerDescription = if (notificationCount > 0) {
                                pluralStringResource(Res.plurals.home_open_feed_list_with_notifications, notificationCount, notificationCount)
                            } else {
                                openDrawerLabel
                            }
                            KeryxBadgedIcon(KeryxIcons.Menu, contentDescription = drawerDescription, count = notificationCount)
                        }
                    },
                ) {
                    if (onSearchClick != null) {
                        val searchLabel = stringResource(Res.string.home_search)
                        TooltipIconButton(tooltip = searchLabel, onClick = onSearchClick) {
                            KeryxIcon(KeryxIcons.Search, contentDescription = searchLabel)
                        }
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val modeLabels = ArticleListMode.entries.associateWith { stringResource(listModeLabel(it)) }
                val sortLabels = SortOrderLabels(
                    newestFirst = stringResource(Res.string.home_sort_newest),
                    oldestFirst = stringResource(Res.string.home_sort_oldest),
                )
                NativeMenuAnchor(
                    items = {
                        listModeMenuEntries(listMode, starredModeEnabled, modeLabels, onSelectListMode) +
                            sortOrderMenuEntries(newestFirst, sortEnabled, sortLabels, onSetNewestFirst)
                    },
                ) { open ->
                    MenuChip(
                        icon = KeryxIcons.FilterList,
                        label = modeLabels.getValue(listMode),
                        accessibilityLabel = stringResource(Res.string.home_list_mode),
                        highlighted = listMode != ArticleListMode.All,
                        onClick = open,
                    )
                }
                Spacer(Modifier.weight(1f))
                ToolbarIconGroup {
                    val markAllReadTooltip = stringResource(Res.string.home_mark_all_read)
                    TooltipIconButton(tooltip = markAllReadTooltip, onClick = onMarkAllRead) {
                        KeryxIcon(KeryxIcons.DoneAll, contentDescription = markAllReadTooltip)
                    }
                }
            }
        }
    }
}

/** The label naming [mode] on the article list's mode chip and in its menu. */
internal fun listModeLabel(mode: ArticleListMode): StringResource = when (mode) {
    ArticleListMode.All -> Res.string.home_list_mode_all
    ArticleListMode.Unread -> Res.string.home_list_mode_unread
    ArticleListMode.Starred -> Res.string.home_list_mode_starred
}

/**
 * The mode chip's menu: one check item per [ArticleListMode], checked by [listModeChecked]
 * ([ArticleListMode.Starred] stays checked, greyed out, while [starredModeEnabled] is false).
 * Choosing the current mode again is a no-op (`HomeViewModel.setMode`).
 */
internal fun listModeMenuEntries(
    mode: ArticleListMode,
    starredModeEnabled: Boolean,
    labels: Map<ArticleListMode, String>,
    onSelect: (ArticleListMode) -> Unit,
): List<NativeMenuEntry> = ArticleListMode.entries.map { entry ->
    NativeCheckMenuItem(
        labels.getValue(entry),
        checked = listModeChecked(entry, mode, starredModeEnabled),
        shortcut = NativeMenuShortcut(listModeShortcutKey(entry), ctrl = true),
        enabled = entry != ArticleListMode.Starred || starredModeEnabled,
    ) { onSelect(entry) }
}

/** The localized labels of [sortOrderMenuEntries]' two items. */
internal data class SortOrderLabels(val newestFirst: String, val oldestFirst: String)

/**
 * The sort order's part of the mode chip's menu: a separator, then "Newest first" / "Oldest first"
 * as check items, both disabled while [enabled] is false (search results keep their own order).
 * `NativeMenu` has no section header, so the separator alone sets them apart from the modes; the
 * labels say what they are. Choosing the order already in effect is a no-op
 * (`HomeViewModel.setNewestFirst`).
 */
internal fun sortOrderMenuEntries(
    newestFirst: Boolean,
    enabled: Boolean,
    labels: SortOrderLabels,
    onSetNewestFirst: (Boolean) -> Unit,
): List<NativeMenuEntry> = listOf(
    NativeMenuSeparator,
    NativeCheckMenuItem(labels.newestFirst, checked = newestFirst, enabled = enabled) { onSetNewestFirst(true) },
    NativeCheckMenuItem(labels.oldestFirst, checked = !newestFirst, enabled = enabled) { onSetNewestFirst(false) },
)

/** The key of the View menu's Ctrl/⌘ accelerator for [mode] (`AppMenuShortcut.ListMode*`). */
private fun listModeShortcutKey(mode: ArticleListMode): Key = when (mode) {
    ArticleListMode.All -> Key.One
    ArticleListMode.Unread -> Key.Two
    ArticleListMode.Starred -> Key.Three
}

/**
 * The [returnRipplePulse] a specific row ([articleId]) should receive: [returnRipplePulse] itself
 * when [articleId] is the currently selected row (the one a return-from-detail flash targets),
 * `0` (no ripple) for every other row.
 */
internal fun ripplePulseFor(articleId: String, selectedId: String?, returnRipplePulse: Int): Int =
    if (articleId == selectedId) returnRipplePulse else 0

/**
 * Renders the article list with sorting, unread filtering, selection, and article actions.
 *
 * Used for both of [ArticleListPane]'s two modes — the current filter's own list, and its search
 * results — never both in the same composition. Which mode is which is entirely up to the caller's
 * choice of parameters; this composable itself has no notion of search.
 *
 * The two callers differ exactly on these parameters:
 * - **Search results** supply a separate [listState], set [sortEnabled] = `false`, pass
 *   [titleMarkedById] (FTS highlight markup), and provide a non-null [emptyContent] for the
 *   "no matching articles" / "query too short" hints.
 * - **Current filter list** passes [returnRipplePulse] (for the back-from-article-detail flash),
 *   sets [hasNoFeeds] (to swap the empty-state to the "Add feed" prompt), and leaves
 *   [titleMarkedById], [emptyContent], and [sortEnabled] at their defaults.
 *
 * @param articles The article rows to display.
 * @param feedTitles Display titles keyed by feed identifier.
 * @param feedFavicons Favicon URLs keyed by feed identifier.
 * @param selectedId The identifier of the selected article, if any.
 * @param revealRequest Bumped by each selection the user makes (`HomeViewModel.selectionRevealRequests`);
 *   a change scrolls [selectedId]'s row into view. [selectedId] changing on its own does not.
 * @param listMode Which of the filter's articles the list shows — see [ArticleListMode].
 * @param onSelectListMode Chooses another mode from [ArticleListTopBar]'s mode menu.
 * @param starredModeEnabled Whether [ArticleListMode.Starred] can be chosen (not under the Starred filter).
 * @param newestFirst Whether to sort articles from newest to oldest.
 * @param onSwipeArticle Runs the action a swipe on an article row chose ([articleRowSwipe]) — on a
 *   touch-primary platform only, where every row swipes.
 * @param focused Whether the list has focus.
 * @param sortEnabled Whether the sort order items in [ArticleListTopBar]'s mode menu can be chosen —
 *   `false` while search is active, where the result order is fixed to FTS5 relevance rank.
 * @param titleMarkedById Search-highlight markup (see `FtsSearch`/`markedToAnnotatedString`) keyed
 *   by article id, applied as each row's title override instead of its plain title. `null` (the
 *   default) renders every row's own title unmodified — the current filter's own list has no
 *   search markup to show.
 * @param header Rendered above [ArticleListTopBar] inside this composable's own background/
 *   pane-activation container — [ArticleListPane]'s expanded search bar at a narrow layout while
 *   it's open, `null` everywhere else.
 * @param hasNoFeeds Swaps the empty-state message from `home_no_articles` ("no articles yet, but
 *   you're subscribed to something") to `home_no_feeds` plus an "Add feed" button ([onAddFeedClick])
 *   when there are no feeds at all — otherwise a narrow layout, where the "+" button lives inside
 *   the feed-list drawer, would leave a phone-width user with no visible way to add their first
 *   feed. Only consulted when [emptyContent] is `null`; a non-empty [articles] always wins over both.
 * @param loading Whether the feed list or the article list has yet to load at launch
 *   ([ArticleListBody.Pending]): an empty [articles] then shows no message at all, rather than
 *   flashing "no feeds" / "no articles" before the first DB emission. Only consulted when
 *   [emptyContent] is `null`.
 * @param onAddFeedClick Invoked from the "Add feed" button shown when [hasNoFeeds]. `null` (the
 *   default) omits the button, leaving just the message.
 * @param emptyContent Overrides the ordinary [hasNoFeeds]/`home_no_articles` empty-state message
 *   when [articles] is empty — search's own "too short a query"/"no matching articles" hints, which
 *   have nothing to do with whether the user has any feeds at all. `null` (the default) falls back
 *   to that ordinary message.
 * @param onShowAllArticles When non-null (starred mode), the ordinary empty state is replaced by
 *   "no starred articles here" and a button invoking this to show every article again.
 * @param onPullRefresh Invoked when the list (or its "no articles" empty state) is pulled down past
 *   the refresh threshold. `null` (the default) disables the gesture entirely — desktop, search
 *   results, and a user with no feeds all pass `null`.
 * @param pullRefreshing Whether the pull-to-refresh indicator shows as refreshing.
 * @param newArticleCount Unseen-article count for the floating "new articles" pill
 *   ([NewArticlesPill]) — `0` (the default) renders nothing. Always `0` for search results, since
 *   `NewArticleTracking` is seeded from the filter's own raw query, not search.
 * @param onNewArticlesClick The pill's own tap action.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ArticleListPaneContent(
    articles: List<ArticleListRow>,
    feedTitles: Map<String, String>,
    feedFavicons: Map<String, String?> = emptyMap(),
    selectedId: String?,
    revealRequest: Int = 0,
    listMode: ArticleListMode,
    onSelectListMode: (ArticleListMode) -> Unit,
    starredModeEnabled: Boolean = true,
    onSetNewestFirst: (Boolean) -> Unit,
    newestFirst: Boolean = true,
    onMarkAllRead: () -> Unit,
    onSelectArticle: (ArticleListRow) -> Unit,
    onSetRead: (ArticleListRow, Boolean) -> Unit = { _, _ -> },
    onSetStarred: (ArticleListRow, Boolean) -> Unit = { _, _ -> },
    onSwipeArticle: (ArticleListRow, ArticleSwipeAction) -> Unit,
    onCopyArticleUrl: (ArticleListRow) -> Unit = rememberPlainArticleUrlCopy(),
    onOpenArticleInBrowser: (ArticleListRow) -> Unit = openArticleRowInBrowser,
    onShareArticle: ((ArticleListRow) -> Unit)? = null,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    focused: Boolean = true,
    onActivated: () -> Unit = {},
    notificationCount: Int = 0,
    onOpenDrawer: (() -> Unit)? = null,
    title: String? = null,
    onSearchClick: (() -> Unit)? = null,
    returnRipplePulse: Int = 0,
    hasNoFeeds: Boolean = false,
    loading: Boolean = false,
    onAddFeedClick: (() -> Unit)? = null,
    sortEnabled: Boolean = true,
    titleMarkedById: Map<String, String>? = null,
    header: (@Composable () -> Unit)? = null,
    emptyContent: (@Composable () -> Unit)? = null,
    onShowAllArticles: (() -> Unit)? = null,
    onPullRefresh: (() -> Unit)? = null,
    pullRefreshing: Boolean = false,
    newArticleCount: Int = 0,
    onNewArticlesClick: () -> Unit = {},
) {
    LaunchedEffect(listState, revealRequest, articles.isNotEmpty()) {
        val index = articles.indexOfFirst { it.id == selectedId }
        if (index !in articles.indices) return@LaunchedEffect
        // Before the list's first measure pass layoutInfo is still empty, which
        // scrollToIndexIfNeeded reads as "not rendered anywhere" and answers with an animated
        // scroll — clobbering the scroll position NarrowPaneRow just restored, and pulling the
        // selected row to the top of a viewport it was already sitting comfortably inside. Only
        // ever suspends on that first frame; every later run (a genuine selection change, keyboard
        // navigation) sees a measured list and takes exactly the path it always has.
        if (listState.layoutInfo.totalItemsCount == 0) {
            snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > 0 }
        }
        listState.scrollToIndexIfNeeded(index)
    }
    // One for every row: a run of flicks moves a different row under the finger each time, so only
    // a list-wide lockout sees the previous flick (articleRowSwipe).
    val swipeLockout = remember { VerticalGestureLockout() }
    val searchHighlight = searchHighlightSpanStyle(
        works.merc.keryx.app.platform.isTouchPrimary,
        MaterialTheme.colorScheme,
    )

    Column(
        modifier
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .fillMaxSize()
            .paneActivation(onActivated)
            .nativeContextMenu(items = { emptyList() }, onOpen = onActivated)
            // The pane, not its header, clears the status bar on Android's edge-to-edge layout: which
            // header sits topmost differs by layout (title row, expanded search bar, or just the
            // controls row at PaneLayout.Triple). Consumed here, so a header's own top inset resolves
            // to zero. After the background, so the pane's tone still reaches behind the status bar.
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
    ) {
        header?.invoke()
        ArticleListTopBar(
            listMode = listMode,
            onSelectListMode = onSelectListMode,
            starredModeEnabled = starredModeEnabled,
            newestFirst = newestFirst,
            onSetNewestFirst = onSetNewestFirst,
            onMarkAllRead = onMarkAllRead,
            sortEnabled = sortEnabled,
            notificationCount = notificationCount,
            onOpenDrawer = onOpenDrawer,
            title = title,
            onSearchClick = onSearchClick,
        )

        // The pull-to-refresh modifier and its indicator are always present, merely disabled when
        // onPullRefresh is null, so turning the gesture on/off (e.g. entering search) never adds or
        // removes a wrapper around the LazyColumn — see ui-guidelines' "Layout stability".
        val pullState = rememberPullToRefreshState()
        val refreshActionLabel = stringResource(Res.string.home_refresh_this_list)
        Box(
            Modifier
                .fillMaxSize()
                .imePadding()
                .pullToRefresh(
                    isRefreshing = pullRefreshing,
                    state = pullState,
                    enabled = onPullRefresh != null,
                    onRefresh = { onPullRefresh?.invoke() },
                )
                // The pull is a pointer-only gesture, so a screen reader gets the same refresh as a
                // custom action (see ui-guidelines' Accessibility section). An empty list clears
                // the actions rather than removing the modifier, keeping the chain stable.
                .semantics {
                    customActions = if (onPullRefresh != null) {
                        listOf(CustomAccessibilityAction(refreshActionLabel) { onPullRefresh(); true })
                    } else {
                        emptyList()
                    }
                },
        ) {
            if (articles.isEmpty()) {
                ArticleListEmptyState(emptyContent, loading, hasNoFeeds, onAddFeedClick, onShowAllArticles)
            } else {
                val rowMetrics = rememberArticleRowMetrics()
                val rowStrings = rememberArticleRowStrings()
                // contentPadding's bottom clears the navigation bar on Android's edge-to-edge
                // layout (see HomeScreen's Scaffold); zero on desktop (WindowInsets.safeDrawing). The
                // keyboard is left out: the Box's imePadding() already ends the list above it, and
                // asPaddingValues() ignores what an ancestor consumed, so counting it again would let
                // the last row scroll right out of view.
                LazyColumn(
                    Modifier.fillMaxSize(),
                    state = listState,
                    contentPadding = WindowInsets.safeDrawing.exclude(WindowInsets.ime)
                        .only(WindowInsetsSides.Bottom).asPaddingValues(),
                ) {
                    items(articles, key = { it.id }) { article ->
                        // Kept across the row's recompositions (a selection change re-runs every
                        // visible row) so the highlight isn't rebuilt character by character each time.
                        val marked = titleMarkedById?.get(article.id)
                        val titleOverride = remember(marked, article.title, searchHighlight) {
                            marked?.let { markedToAnnotatedString(it.ifBlank { article.title }, searchHighlight) }
                        }
                        ArticleRow(
                            article = article,
                            feedTitle = feedTitles[article.feed_id].orEmpty(),
                            feedFavicon = feedFavicons[article.feed_id],
                            selected = article.id == selectedId,
                            focused = focused,
                            rowHeight = rowMetrics.rowHeight,
                            faviconSize = rowMetrics.faviconSize,
                            onClick = { onSelectArticle(article) },
                            onSetRead = { read -> onSetRead(article, read) },
                            onSetStarred = { starred -> onSetStarred(article, starred) },
                            onCopyUrl = { onCopyArticleUrl(article) },
                            onOpenInBrowser = { onOpenArticleInBrowser(article) },
                            swipeLockout = swipeLockout,
                            onShare = onShareArticle?.let { share -> { share(article) } },
                            onActivate = onActivated,
                            titleOverride = titleOverride,
                            strings = rowStrings,
                            ripplePulse = ripplePulseFor(article.id, selectedId, returnRipplePulse),
                            onSwipeAction = { action -> onSwipeArticle(article, action) },
                        )
                    }
                }
                VerticalScrollbarIfNeeded(listState)
            }
            PullToRefreshDefaults.Indicator(
                state = pullState,
                isRefreshing = pullRefreshing,
                modifier = Modifier.align(Alignment.TopCenter),
            )
            // Always present as a sibling of the LazyColumn (never one of its items — see
            // known-issues.md's article-list reuse crash) so its own presence/count never affects
            // that list's own LayoutNode count. newestFirst decides which end it hugs: new
            // articles land where they'd otherwise pile up unseen.
            NewArticlesPill(
                count = newArticleCount,
                up = newestFirst,
                onClick = onNewArticlesClick,
                modifier = Modifier
                    .align(if (newestFirst) Alignment.TopCenter else Alignment.BottomCenter)
                    // Only meaningful at the bottom alignment (clears Android's edge-to-edge
                    // navigation bar, matching the LazyColumn's own bottom contentPadding above);
                    // applying it unconditionally keeps this modifier chain identical regardless
                    // of newestFirst, rather than branching it too.
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                    .padding(8.dp),
            )
        }
    }
}

/**
 * What the article list shows in place of rows when it has none: the caller's own [emptyContent],
 * nothing while the first load is still [loading], the "no feeds" prompt, or the "no articles" message.
 */
@Composable
private fun ArticleListEmptyState(
    emptyContent: (@Composable () -> Unit)?,
    loading: Boolean,
    hasNoFeeds: Boolean,
    onAddFeedClick: (() -> Unit)?,
    onShowAllArticles: (() -> Unit)?,
) {
    when {
        emptyContent != null -> emptyContent()
        loading -> {
            // Nothing yet — see ArticleListPaneContent's `loading`.
        }
        hasNoFeeds -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            // A narrow layout's "+" button lives inside the feed-list drawer (closed by
            // default), so this is the one reachable entry point to add a first feed —
            // without it a phone-width user with no feeds yet would have no visible way
            // forward. See ArticleListPaneContent's own KDoc.
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(Res.string.home_no_feeds), color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (onAddFeedClick != null) {
                    FlatButton(onClick = onAddFeedClick) { Text(stringResource(Res.string.home_add_feed)) }
                }
            }
        }
        else -> {
            // Scrollable (though it never overflows) only so a pull here still reaches
            // pullToRefresh, which listens through nested scroll: an empty unread-only list
            // must stay pullable. The min height keeps the message centered in the pane.
            BoxWithConstraints(Modifier.fillMaxSize()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .heightIn(min = maxHeight),
                    contentAlignment = Alignment.Center,
                ) {
                    if (onShowAllArticles != null) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(stringResource(Res.string.home_no_starred_articles), color = MaterialTheme.colorScheme.onSurfaceVariant)
                            FlatTonalButton(onClick = onShowAllArticles) { Text(stringResource(Res.string.home_show_all_articles)) }
                        }
                    } else {
                        Text(stringResource(Res.string.home_no_articles), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
