package works.merc.keryx.app.ui.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.data.local.db.Articles
import works.merc.keryx.app.insert
import works.merc.keryx.app.platform.NativeCheckMenuItem
import works.merc.keryx.app.platform.NativeMenuSeparator
import works.merc.keryx.app.platform.NativeMenuShortcut
import works.merc.keryx.app.presentation.home.ArticleListMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.domain.ActivityCenter
import works.merc.keryx.app.domain.ArticleListRow
import works.merc.keryx.app.HoldingDispatcher
import works.merc.keryx.app.ftsManagerIndexed
import works.merc.keryx.app.inMemoryDb
import works.merc.keryx.app.insertFeed
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ArticleListPaneTest {

    /**
     * Pulls the pane down from below its top bar, far enough to pass the pull-to-refresh
     * threshold (the drag is damped by half before it counts against the threshold).
     */
    private fun ComposeUiTest.pullDown() {
        onRoot().performTouchInput { swipeDown(startY = height * 0.3f, endY = height * 0.95f, durationMillis = 300) }
        waitForIdle()
    }

    @Composable
    private fun PullablePane(items: List<ArticleListRow>, onPullRefresh: (() -> Unit)?) {
        ArticleListPaneContent(
            articles = items,
            feedTitles = emptyMap(),
            selectedId = null,
            listMode = ArticleListMode.All,
            onSelectListMode = {},
            onSetNewestFirst = {},
            onMarkAllRead = {},
            onSelectArticle = {},
            onSwipeArticle = { _, _ -> },
            modifier = Modifier.size(360.dp, 600.dp),
            onPullRefresh = onPullRefresh,
        )
    }

    @Test
    fun pullingTheListDownInvokesOnPullRefresh() = runDesktopComposeUiTest {
        var pulls = 0
        setContent { PullablePane(articles(30)) { pulls++ } }
        waitForIdle()

        pullDown()

        assertEquals(1, pulls)
    }

    /** An empty unread-only list must still be pullable, even though there is nothing to scroll. */
    @Test
    fun pullingTheNoArticlesEmptyStateInvokesOnPullRefresh() = runDesktopComposeUiTest {
        var pulls = 0
        setContent { PullablePane(emptyList()) { pulls++ } }
        waitForIdle()
        onNodeWithText("記事がありません").assertIsDisplayed()

        pullDown()

        assertEquals(1, pulls)
    }

    /** A null callback (desktop, search, no feeds) disables the gesture, and re-enabling it works. */
    @Test
    fun pullToRefreshIsDisabledWhileOnPullRefreshIsNull() = runDesktopComposeUiTest {
        var pulls = 0
        var enabled by mutableStateOf(false)
        setContent { PullablePane(articles(30), if (enabled) ({ pulls++ }) else null) }
        waitForIdle()

        pullDown()
        assertEquals(0, pulls)

        enabled = true
        waitForIdle()
        pullDown()
        assertEquals(1, pulls)
    }

    // --- The floating "new articles" pill (see NewArticlesPill) ---

    @Composable
    private fun PaneWithPill(newArticleCount: Int, onNewArticlesClick: () -> Unit) {
        ArticleListPaneContent(
            articles = articles(5),
            feedTitles = emptyMap(),
            selectedId = null,
            listMode = ArticleListMode.All,
            onSelectListMode = {},
            onSetNewestFirst = {},
            onMarkAllRead = {},
            onSelectArticle = {},
            onSwipeArticle = { _, _ -> },
            modifier = Modifier.size(360.dp, 600.dp),
            newArticleCount = newArticleCount,
            onNewArticlesClick = onNewArticlesClick,
        )
    }

    /**
     * Mirrors `waitForNoSearchResultsHint`'s own reasoning: the pill's own show delay is a real
     * wall-clock wait `waitForIdle` cannot pump.
     */
    private fun ComposeUiTest.waitForPillText(text: String) =
        waitUntil(timeoutMillis = 2000) { onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun theNewArticlesPillShowsTheGivenCount() = runDesktopComposeUiTest {
        setContent { PaneWithPill(newArticleCount = 4, onNewArticlesClick = {}) }
        waitForPillText("新着 4 件")

        onNodeWithText("新着 4 件").assertIsDisplayed()
    }

    @Test
    fun theNewArticlesPillIsAbsentAtZeroCount() = runDesktopComposeUiTest {
        setContent { PaneWithPill(newArticleCount = 0, onNewArticlesClick = {}) }
        waitForIdle()

        assertEquals(0, onAllNodesWithText("新着", substring = true).fetchSemanticsNodes().size)
    }

    @Test
    fun clickingTheNewArticlesPillInvokesOnNewArticlesClick() = runDesktopComposeUiTest {
        var clicks = 0
        setContent { PaneWithPill(newArticleCount = 2, onNewArticlesClick = { clicks++ }) }
        waitForPillText("新着 2 件")

        onNodeWithText("新着 2 件").performClick()

        assertEquals(1, clicks)
    }

    // --- The pull's screen-reader counterpart: a "refresh this list" custom accessibility action,
    // exposed exactly where pullRefreshAvailable allows the gesture itself. ---

    private val refreshListLabel = "この一覧を更新"

    private val hasRefreshListAction = SemanticsMatcher("has the refresh-this-list custom action") { node ->
        node.config.getOrElse(SemanticsActions.CustomActions) { emptyList() }.any { it.label == refreshListLabel }
    }

    @Test
    fun refreshListAccessibilityActionIsExposedAndStartsAPull() = runDesktopComposeUiTest {
        val (driver, db) = inMemoryDb()
        db.insertFeed("f1")
        val activityCenter = ActivityCenter()
        val busyScope = CoroutineScope(Dispatchers.Unconfined)
        try {
            useHomeViewModel(driver, db, activityCenter = activityCenter) { fixture ->
                val vm = fixture.vm
                setContent {
                    ArticleListPane(vm = vm, focused = true, onActivated = {}, isTouchPrimary = true)
                }
                waitForIdle()

                val action = onNode(hasRefreshListAction).fetchSemanticsNode()
                    .config[SemanticsActions.CustomActions].single { it.label == refreshListLabel }
                // A real refresh cycle against MockEngine can complete synchronously on the EDT before
                // the assertion runs; an in-flight refresh makes the pull deterministically wait for idle.
                val busyGate = CompletableDeferred<Unit>()
                busyScope.launch { activityCenter.trackFeedRefresh { busyGate.await() } }
                runOnIdle { action.action() }
                assertTrue(vm.filter.value in vm.pullRefreshingFilters.value, "the action must start the same pull")

                busyGate.complete(Unit)
                waitUntil { vm.filter.value !in vm.pullRefreshingFilters.value }
            }
        } finally {
            busyScope.cancel()
        }
    }

    @Test
    fun refreshListAccessibilityActionIsAbsentWhileSearching() = runDesktopComposeUiTest {
        val (driver, db) = inMemoryDb()
        db.insertFeed("f1")
        useHomeViewModel(driver, db) { fixture ->
            val vm = fixture.vm
            setContent {
                ArticleListPane(vm = vm, focused = true, onActivated = {}, isTouchPrimary = true)
            }
            waitForIdle()
            onNode(hasRefreshListAction).assertExists()

            vm.setSearchBarVisible(true)
            vm.setSearchQuery("kotlin")
            waitForIdle()

            onNode(hasRefreshListAction).assertDoesNotExist()
        }
    }

    @Test
    fun refreshListAccessibilityActionIsAbsentWithNoFeeds() = runDesktopComposeUiTest {
        val (driver, db) = inMemoryDb()
        useHomeViewModel(driver, db) { fixture ->
            setContent {
                ArticleListPane(vm = fixture.vm, focused = true, onActivated = {}, isTouchPrimary = true)
            }
            waitForIdle()

            onNode(hasRefreshListAction).assertDoesNotExist()
        }
    }

    @Test
    fun refreshListAccessibilityActionIsAbsentWhenNotTouchPrimary() = runDesktopComposeUiTest {
        val (driver, db) = inMemoryDb()
        db.insertFeed("f1")
        useHomeViewModel(driver, db) { fixture ->
            setContent {
                ArticleListPane(vm = fixture.vm, focused = true, onActivated = {}, isTouchPrimary = false)
            }
            waitForIdle()

            onNode(hasRefreshListAction).assertDoesNotExist()
        }
    }

    @Test
    fun scrollsOffscreenSelectionIntoFullView() = runDesktopComposeUiTest {
        val items = articles(30)
        lateinit var state: LazyListState
        var selected by mutableStateOf<ArticleListRow?>(null)
        var revealRequest by mutableStateOf(0)

        setContent {
            state = rememberLazyListState()
            ArticleListPaneContent(
                articles = items,
                feedTitles = emptyMap(),
                selectedId = selected?.id,
                revealRequest = revealRequest,
                listMode = ArticleListMode.All,
                onSelectListMode = {},
                onSetNewestFirst = {},
                onMarkAllRead = {},
                onSelectArticle = {},
                onSwipeArticle = { _, _ -> },
                modifier = Modifier.size(360.dp, 400.dp),
                listState = state,
            )
        }
        waitForIdle()

        selected = items[25]
        revealRequest++
        waitForIdle()

        onNodeWithTag("article-a25").assertIsDisplayed()
        val info = state.layoutInfo.visibleItemsInfo.first { it.index == 25 }
        assertTrue(info.offset >= state.layoutInfo.viewportStartOffset)
        assertTrue(info.offset + info.size <= state.layoutInfo.viewportEndOffset)
    }

    /**
     * The selection's id also changes without the user acting — a selection found tombstoned hands
     * the cursor back to the article before it — and the list must stay where it is then: only a
     * user's selection (a new `revealRequest`) scrolls.
     */
    @Test
    fun doesNotScrollWhenTheSelectedIdChangesWithoutARevealRequest() = runDesktopComposeUiTest {
        val items = articles(30)
        lateinit var state: LazyListState
        var selectedId by mutableStateOf<String?>(items[25].id)
        var revealRequest by mutableStateOf(1)

        setContent {
            state = rememberLazyListState()
            ArticleListPaneContent(
                articles = items,
                feedTitles = emptyMap(),
                selectedId = selectedId,
                revealRequest = revealRequest,
                listMode = ArticleListMode.All,
                onSelectListMode = {},
                onSetNewestFirst = {},
                onMarkAllRead = {},
                onSelectArticle = {},
                onSwipeArticle = { _, _ -> },
                modifier = Modifier.size(360.dp, 400.dp),
                listState = state,
            )
        }
        waitForIdle()
        // The user selected a25, far down: it was scrolled into view.
        onNodeWithTag("article-a25").assertIsDisplayed()
        val before = state.firstVisibleItemIndex

        // The cursor goes back to a0 (off screen) on its own.
        selectedId = items[0].id
        waitForIdle()

        assertEquals(before, state.firstVisibleItemIndex)
        onNodeWithTag("article-a25").assertIsDisplayed()
    }

    /**
     * The pane can be composed with its list already positioned partway down — `NarrowPaneRow`
     * restores a saved scroll position as `rememberLazyListState`'s *initial* index/offset when the
     * pane comes back at a narrow layout. On that first frame `layoutInfo` is still empty, which
     * `scrollToIndexIfNeeded` would otherwise read as "the selection isn't rendered anywhere" and
     * answer with an animated scroll, yanking the restored position to put the selected row at the
     * top of a viewport it was already sitting inside.
     */
    @Test
    fun doesNotScrollAwayFromARestoredPositionThatAlreadyShowsTheSelection() = runDesktopComposeUiTest {
        val items = articles(60)
        lateinit var state: LazyListState

        setContent {
            state = rememberLazyListState(initialFirstVisibleItemIndex = 20)
            ArticleListPaneContent(
                articles = items,
                feedTitles = emptyMap(),
                selectedId = items[22].id,
                listMode = ArticleListMode.All,
                onSelectListMode = {},
                onSetNewestFirst = {},
                onMarkAllRead = {},
                onSelectArticle = {},
                onSwipeArticle = { _, _ -> },
                modifier = Modifier.size(360.dp, 400.dp),
                listState = state,
            )
        }
        waitForIdle()

        onNodeWithTag("article-a22").assertIsDisplayed()
        assertEquals(20, state.firstVisibleItemIndex)
        assertEquals(0, state.firstVisibleItemScrollOffset)
    }

    @Test
    fun doesNotScrollWhenSelectionAlreadyFullyVisible() = runDesktopComposeUiTest {
        val items = articles(30)
        lateinit var state: LazyListState
        var selected by mutableStateOf<ArticleListRow?>(null)

        setContent {
            state = rememberLazyListState()
            ArticleListPaneContent(
                articles = items,
                feedTitles = emptyMap(),
                selectedId = selected?.id,
                listMode = ArticleListMode.All,
                onSelectListMode = {},
                onSetNewestFirst = {},
                onMarkAllRead = {},
                onSelectArticle = {},
                onSwipeArticle = { _, _ -> },
                modifier = Modifier.size(360.dp, 400.dp),
                listState = state,
            )
        }
        waitForIdle()

        val indexBefore = state.firstVisibleItemIndex
        val offsetBefore = state.firstVisibleItemScrollOffset

        selected = items[1]
        waitForIdle()

        assertEquals(indexBefore, state.firstVisibleItemIndex)
        assertEquals(offsetBefore, state.firstVisibleItemScrollOffset)
        onNodeWithTag("article-a1").assertIsDisplayed()
    }

    @Test
    fun allRowsHaveIdenticalHeightRegardlessOfTitleLengthOrStarredState() = runDesktopComposeUiTest {
        val items = listOf(
            article("short").copy(title = "Hi", is_starred = 0L),
            article("long").copy(title = "A very long article title ".repeat(6), is_starred = 1L),
            article("medium").copy(title = "A normal length title here", is_starred = 0L),
        )
        lateinit var state: LazyListState

        setContent {
            state = rememberLazyListState()
            ArticleListPaneContent(
                articles = items,
                feedTitles = emptyMap(),
                selectedId = null,
                listMode = ArticleListMode.All,
                onSelectListMode = {},
                onSetNewestFirst = {},
                onMarkAllRead = {},
                onSelectArticle = {},
                onSwipeArticle = { _, _ -> },
                modifier = Modifier.size(360.dp, 400.dp),
                listState = state,
            )
        }
        waitForIdle()

        val heights = state.layoutInfo.visibleItemsInfo.map { it.size }.toSet()
        assertEquals(1, heights.size, "article rows must have identical height regardless of title length/starred state: $heights")
    }

    @Test
    fun scrollsJustEnoughToRevealPartiallyClippedSelection() = runDesktopComposeUiTest(height = 2500) {
        val items = articles(30)
        lateinit var state: LazyListState
        var selected by mutableStateOf<ArticleListRow?>(null)
        var revealRequest by mutableStateOf(0)
        // First frame: tall enough that a single row is never clipped, so we can measure it.
        var containerHeight by mutableStateOf(2000.dp)

        setContent {
            state = rememberLazyListState()
            ArticleListPaneContent(
                articles = items,
                feedTitles = emptyMap(),
                selectedId = selected?.id,
                revealRequest = revealRequest,
                listMode = ArticleListMode.All,
                onSelectListMode = {},
                onSetNewestFirst = {},
                onMarkAllRead = {},
                onSelectArticle = {},
                onSwipeArticle = { _, _ -> },
                modifier = Modifier.size(360.dp, containerHeight),
                listState = state,
            )
        }
        waitForIdle()

        // Calibrate the total container height so the LazyColumn's own viewport (excluding the
        // filter-chip toolbar row + divider above it) is exactly 3.5 rows tall, so the 4th row
        // (index 3) straddles the bottom edge. Use the LazyListItemInfo size (as measured by the
        // list itself), not a semantics node bounds, since the testTag only covers the row content.
        val initialViewportPx = state.layoutInfo.viewportEndOffset - state.layoutInfo.viewportStartOffset
        val totalPxAt2000 = with(density) { 2000.dp.toPx() }
        val headerHeightPx = totalPxAt2000 - initialViewportPx
        val rowHeightPx = state.layoutInfo.visibleItemsInfo.first { it.index == 0 }.size
        val desiredViewportPx = rowHeightPx * 3.5f
        containerHeight = with(density) { (headerHeightPx + desiredViewportPx).toDp() }
        waitForIdle()

        val targetIndex = 3
        val straddling = state.layoutInfo.visibleItemsInfo.first { it.index == targetIndex }
        assertTrue(straddling.offset + straddling.size > state.layoutInfo.viewportEndOffset)

        val indexBefore = state.firstVisibleItemIndex
        selected = items[targetIndex]
        revealRequest++
        waitForIdle()

        val info = state.layoutInfo.visibleItemsInfo.first { it.index == targetIndex }
        assertTrue(info.offset >= state.layoutInfo.viewportStartOffset)
        assertTrue(info.offset + info.size <= state.layoutInfo.viewportEndOffset)
        assertTrue(state.firstVisibleItemIndex - indexBefore in 0..2)
    }

    @Test
    fun rightClickOnEmptyBackgroundActivatesPaneWithoutSelectingArticle() = runDesktopComposeUiTest {
        var activateCount = 0
        var selectCount = 0

        setContent {
            ArticleListPaneContent(
                articles = emptyList(),
                feedTitles = emptyMap(),
                selectedId = null,
                listMode = ArticleListMode.All,
                onSelectListMode = {},
                onSetNewestFirst = {},
                onMarkAllRead = {},
                onSelectArticle = { selectCount++ },
                onSwipeArticle = { _, _ -> },
                onActivated = { activateCount++ },
                modifier = Modifier.size(360.dp, 400.dp),
            )
        }
        waitForIdle()

        onRoot().performMouseInput { rightClick() }
        waitForIdle()

        assertEquals(1, activateCount)
        assertEquals(0, selectCount)
    }

    @Test
    fun emptyStateShowsNoFeedsMessageAndAddButtonWhenThereAreNoFeeds() = runDesktopComposeUiTest {
        var addFeedClicked = false

        setContent {
            ArticleListPaneContent(
                articles = emptyList(),
                feedTitles = emptyMap(),
                selectedId = null,
                listMode = ArticleListMode.All,
                onSelectListMode = {},
                onSetNewestFirst = {},
                onMarkAllRead = {},
                onSelectArticle = {},
                onSwipeArticle = { _, _ -> },
                modifier = Modifier.size(360.dp, 400.dp),
                hasNoFeeds = true,
                onAddFeedClick = { addFeedClicked = true },
            )
        }
        waitForIdle()

        onNodeWithText("フィードが登録されていません").assertIsDisplayed()
        onNodeWithText("フィードを追加").assertIsDisplayed()
        onNodeWithText("フィードを追加").performClick()
        waitForIdle()

        assertTrue(addFeedClicked)
    }

    @Test
    fun emptyStateShowsNoArticlesMessageWithoutAddButtonWhenFeedsExistButArticlesDoNot() = runDesktopComposeUiTest {
        setContent {
            ArticleListPaneContent(
                articles = emptyList(),
                feedTitles = emptyMap(),
                selectedId = null,
                listMode = ArticleListMode.All,
                onSelectListMode = {},
                onSetNewestFirst = {},
                onMarkAllRead = {},
                onSelectArticle = {},
                onSwipeArticle = { _, _ -> },
                modifier = Modifier.size(360.dp, 400.dp),
                hasNoFeeds = false,
                onAddFeedClick = { error("must not be reachable when hasNoFeeds is false") },
            )
        }
        waitForIdle()

        onNodeWithText("記事がありません").assertIsDisplayed()
        onNodeWithText("フィードを追加").assertDoesNotExist()
    }

    @Test
    fun emptyStateShowsNeitherMessageWhileTheListsAreStillLoading() = runDesktopComposeUiTest {
        setContent {
            ArticleListPaneContent(
                articles = emptyList(),
                feedTitles = emptyMap(),
                selectedId = null,
                listMode = ArticleListMode.All,
                onSelectListMode = {},
                onSetNewestFirst = {},
                onMarkAllRead = {},
                onSelectArticle = {},
                onSwipeArticle = { _, _ -> },
                modifier = Modifier.size(360.dp, 400.dp),
                hasNoFeeds = false,
                loading = true,
                onAddFeedClick = {},
            )
        }
        waitForIdle()

        onNodeWithText("記事がありません").assertDoesNotExist()
        onNodeWithText("フィードが登録されていません").assertDoesNotExist()
        onNodeWithText("フィードを追加").assertDoesNotExist()
    }

    @Test
    fun rightClickOnArticleRowSelectsWithoutActivatingPaneFocus() = runDesktopComposeUiTest {
        val items = articles(3)
        var activateCount = 0
        var selectCount = 0

        setContent {
            ArticleListPaneContent(
                articles = items,
                feedTitles = emptyMap(),
                selectedId = null,
                listMode = ArticleListMode.All,
                onSelectListMode = {},
                onSetNewestFirst = {},
                onMarkAllRead = {},
                onSelectArticle = { selectCount++ },
                onSwipeArticle = { _, _ -> },
                onActivated = { activateCount++ },
                modifier = Modifier.size(360.dp, 400.dp),
            )
        }
        waitForIdle()

        onNodeWithTag("article-a0").performMouseInput { rightClick() }
        waitForIdle()

        assertEquals(1, selectCount)
        assertEquals(0, activateCount)
    }

    /**
     * The highlight follows the click itself rather than the reader's body lookup, which can wait out
     * a write lock (a sync merge, an FTS rebuild) for seconds.
     */
    @Test
    fun theHighlightMovesBeforeTheSelectionsBodyHasLoaded() = runDesktopComposeUiTest {
        val (driver, db) = inMemoryDb()
        db.insertFeed("f1")
        db.insertArticleRow("a1", "f1", createdAt = 2L)
        db.insertArticleRow("a2", "f1", createdAt = 1L)
        val holding = HoldingDispatcher()
        useHomeViewModel(driver, db, dispatcher = holding) { fixture ->
            val vm = fixture.vm
            setContent { ArticleListPane(vm = vm, focused = true, onActivated = {}) }
            waitForIdle()

            holding.hold()
            try {
                onNodeWithText("Title a2").performClick()
                waitForIdle()

                assertNull(vm.loadedArticleId(), "the body lookup is still held")
                onNodeWithText("Title a2").assertIsSelected()
                onNodeWithText("Title a1").assertIsNotSelected()
            } finally {
                holding.release()
            }
        }
    }

    @Test
    fun drawerButtonShowsTheNotificationCountAsABadge() = runDesktopComposeUiTest {
        setContent {
            ArticleListTopBar(
                listMode = ArticleListMode.All,
                onSelectListMode = {},
                newestFirst = true,
                onSetNewestFirst = {},
                onMarkAllRead = {},
                notificationCount = 2,
                onOpenDrawer = {},
            )
        }
        waitForIdle()

        // The count is read with the button's name, not as a bare number after it.
        onNodeWithContentDescription("フィード一覧を開く（通知 2 件）").assertExists()
        onAllNodesWithText("2").assertCountEquals(0)
    }

    @Test
    fun drawerButtonShowsNoBadgeWithoutNotifications() = runDesktopComposeUiTest {
        setContent {
            ArticleListTopBar(
                listMode = ArticleListMode.All,
                onSelectListMode = {},
                newestFirst = true,
                onSetNewestFirst = {},
                onMarkAllRead = {},
                notificationCount = 0,
                onOpenDrawer = {},
            )
        }
        waitForIdle()

        onNodeWithContentDescription("フィード一覧を開く").assertExists()
        onNodeWithText("0").assertDoesNotExist()
    }

    @Test
    fun articleListTopBarHasNoSortButton() = runDesktopComposeUiTest {
        // The sort order lives in the mode chip's menu (sortOrderMenuEntries), not on the toolbar.
        setContent {
            ArticleListTopBar(
                listMode = ArticleListMode.All,
                onSelectListMode = {},
                newestFirst = true,
                onSetNewestFirst = {},
                onMarkAllRead = {},
            )
        }
        waitForIdle()

        onNodeWithContentDescription("古い順").assertDoesNotExist()
        onNodeWithContentDescription("新しい順").assertDoesNotExist()
    }

    @Test
    fun articleListTopBarHasNoHideReadButton() = runDesktopComposeUiTest {
        // Hide read is a View-menu command (AppMenuTree), not a toolbar button.
        setContent {
            ArticleListTopBar(
                listMode = ArticleListMode.Unread,
                onSelectListMode = {},
                newestFirst = true,
                onSetNewestFirst = {},
                onMarkAllRead = {},
            )
        }
        waitForIdle()

        onNodeWithContentDescription("既読記事を非表示").assertDoesNotExist()
    }

    @Test
    fun articleListTopBarModeChipNamesTheCurrentMode() = runDesktopComposeUiTest {
        var mode by mutableStateOf(ArticleListMode.Unread)
        setContent {
            ArticleListTopBar(
                listMode = mode,
                onSelectListMode = {},
                newestFirst = true,
                onSetNewestFirst = {},
                onMarkAllRead = {},
            )
        }
        waitForIdle()

        onNodeWithContentDescription("表示する記事").assertIsEnabled()
        onNodeWithText("未読").assertIsDisplayed()

        mode = ArticleListMode.Starred
        waitForIdle()
        onNodeWithText("スター付き").assertIsDisplayed()
    }

    @Test
    fun listModeMenuEntriesCheckTheCurrentModeAndGreyOutStarredWhenUnavailable() {
        val labels = ArticleListMode.entries.associateWith { it.name }
        val chosen = mutableListOf<ArticleListMode>()

        val entries = listModeMenuEntries(ArticleListMode.Unread, starredModeEnabled = false, labels) { chosen += it }
            .map { it as NativeCheckMenuItem }

        assertEquals(listOf("All", "Unread", "Starred"), entries.map { it.label })
        // Starred stays checked (greyed out) while it cannot be chosen.
        assertEquals(listOf(false, true, true), entries.map { it.checked })
        assertEquals(listOf(true, true, false), entries.map { it.enabled })
        assertEquals(
            listOf(Key.One, Key.Two, Key.Three).map { NativeMenuShortcut(it, ctrl = true) },
            entries.map { it.shortcut },
        )
        entries[0].onClick()
        entries[2].onClick()
        assertEquals(listOf(ArticleListMode.All, ArticleListMode.Starred), chosen)
        assertTrue(listModeMenuEntries(ArticleListMode.All, starredModeEnabled = true, labels) {}.all { (it as NativeCheckMenuItem).enabled })
    }

    @Test
    fun sortOrderMenuEntriesFollowASeparatorAndCheckTheCurrentOrder() {
        val labels = SortOrderLabels(newestFirst = "Newest", oldestFirst = "Oldest")
        val chosen = mutableListOf<Boolean>()

        val entries = sortOrderMenuEntries(newestFirst = false, enabled = true, labels) { chosen += it }

        assertEquals(NativeMenuSeparator, entries.first())
        val items = entries.drop(1).map { it as NativeCheckMenuItem }
        assertEquals(listOf("Newest", "Oldest"), items.map { it.label })
        assertEquals(listOf(false, true), items.map { it.checked })
        assertTrue(items.all { it.enabled })
        items[0].onClick()
        items[1].onClick()
        assertEquals(listOf(true, false), chosen)
    }

    @Test
    fun sortOrderMenuEntriesAreDisabledButStillCheckedDuringSearch() {
        val labels = SortOrderLabels(newestFirst = "Newest", oldestFirst = "Oldest")

        val items = sortOrderMenuEntries(newestFirst = true, enabled = false, labels) {}
            .drop(1).map { it as NativeCheckMenuItem }

        assertTrue(items.none { it.enabled })
        // The current order stays checked while it cannot be changed (search keeps FTS rank order).
        assertEquals(listOf(true, false), items.map { it.checked })
    }

    @Test
    fun anEmptyStarredModeListOffersToShowAllArticles() = runDesktopComposeUiTest {
        var showAllCount = 0
        setContent {
            ArticleListPaneContent(
                articles = emptyList(),
                feedTitles = emptyMap(),
                selectedId = null,
                listMode = ArticleListMode.Starred,
                onSelectListMode = {},
                onSetNewestFirst = {},
                onMarkAllRead = {},
                onSelectArticle = {},
                onSwipeArticle = { _, _ -> },
                onShowAllArticles = { showAllCount++ },
            )
        }
        waitForIdle()

        onNodeWithText("ここにはスター付きの記事がありません").assertIsDisplayed()
        onNodeWithText("すべての記事を表示").performClick()
        waitForIdle()
        assertEquals(1, showAllCount)
    }

    /**
     * The hamburger-and-title row is omitted entirely when [ArticleListTopBar] gets no
     * `onOpenDrawer` at all — [PaneLayout.Triple], the only case where it doesn't apply, since
     * opening the drawer (unlike a "back" action) is never contextually unavailable while the row
     * itself stays on screen — there is no disabled state to keep the controls row stable across.
     */
    @Test
    fun articleListTopBarOmitsTheNavigationRowWhenNoDrawerCallbackIsGivenAtAll() = runDesktopComposeUiTest {
        setContent {
            ArticleListTopBar(
                listMode = ArticleListMode.All,
                onSelectListMode = {},
                newestFirst = true,
                onSetNewestFirst = {},
                onMarkAllRead = {},
            )
        }
        waitForIdle()

        onNodeWithContentDescription("フィード一覧を開く").assertDoesNotExist()
        onNodeWithContentDescription("表示する記事").assertIsDisplayed()
    }

    @Test
    fun articleListPaneModeChipStaysEnabledForStarredFilter() = runDesktopComposeUiTest {
        val (driver, db) = inMemoryDb()
        useHomeViewModel(driver, db) { fixture ->
            val vm = fixture.vm
            setContent {
                ArticleListPane(vm = vm, focused = true, onActivated = {})
            }
            waitForIdle()

            vm.selectFilter(ArticleFilter.Starred)
            waitForIdle()
            onNodeWithContentDescription("表示する記事").assertIsEnabled()

            vm.selectFilter(ArticleFilter.All)
            waitForIdle()
            onNodeWithContentDescription("表示する記事").assertIsEnabled()
        }
    }

    /**
     * At a narrow layout, the query field itself lives in this pane's own top bar
     * (`KeryxExpandedSearchBar`) once the bar is open — see `ArticleListPane`'s own module KDoc for
     * why it can't stay in `FeedListPane` there.
     */
    @Test
    fun articleListPaneShowsAnEditableSearchFieldAtANarrowLayoutOnceTheBarIsOpen() = runDesktopComposeUiTest {
        val (driver, db) = inMemoryDb()
        useHomeViewModel(driver, db) { fixture ->
            val vm = fixture.vm
            setContent {
                ArticleListPane(vm = vm, focused = true, onActivated = {}, onOpenDrawer = {}, onExitSearch = {})
            }
            waitForIdle()

            vm.setSearchBarVisible(true)
            waitForIdle()

            onNode(hasSetTextAction()).assertIsDisplayed()
            onNodeWithContentDescription("戻る").assertIsDisplayed()
        }
    }

    /**
     * Desktop regression guard: at [PaneLayout.Triple] (no `onOpenDrawer`), `FeedListPane`'s own
     * field already covers search input, so this pane must not render its own editable field even
     * when [HomeViewModel.searchBarVisible] is true (`onExitSearch == null` is the real gate).
     */
    @Test
    fun articleListPaneOmitsTheEditableSearchFieldAtTripleEvenWithTheBarVisible() = runDesktopComposeUiTest {
        val (driver, db) = inMemoryDb()
        useHomeViewModel(driver, db) { fixture ->
            val vm = fixture.vm
            setContent {
                ArticleListPane(vm = vm, focused = true, onActivated = {})
            }
            waitForIdle()

            vm.setSearchBarVisible(true)
            waitForIdle()

            onNode(hasSetTextAction()).assertDoesNotExist()
        }
    }

    @Test
    fun articleListPaneNarrowSearchFieldReportsEditsUpstreamAndClears() = runDesktopComposeUiTest {
        val (driver, db) = inMemoryDb()
        useHomeViewModel(driver, db) { fixture ->
            val vm = fixture.vm
            setContent {
                ArticleListPane(vm = vm, focused = true, onActivated = {}, onOpenDrawer = {}, onExitSearch = {})
            }
            waitForIdle()

            vm.setSearchBarVisible(true)
            waitForIdle()

            onNode(hasSetTextAction()).performTextInput("kotlin")
            waitForIdle()
            assertEquals("kotlin", vm.searchQuery.value)

            onNodeWithContentDescription("クリア").performClick()
            waitForIdle()
            assertEquals("", vm.searchQuery.value)
        }
    }

    /**
     * The search icon this test targets is [ArticleListTopBar]'s own entry point into search at a
     * narrow layout ("Native-feel restyle"/"Pane structure" in the `ui-guidelines` skill) — distinct
     * from the query field inside the pane's own `KeryxExpandedSearchBar`, which is never present
     * at the same time (the icon only shows while the bar is closed). It sits in the same
     * leading row [onOpenDrawer] draws (see that composable's own KDoc), so both must be supplied
     * together to reach it — exactly how every real caller wires it.
     */
    @Test
    fun articleListTopBarSearchIconInvokesOnSearchClickWhenProvided() = runDesktopComposeUiTest {
        var clicked = false
        setContent {
            ArticleListTopBar(
                listMode = ArticleListMode.All,
                onSelectListMode = {},
                newestFirst = true,
                onSetNewestFirst = {},
                onMarkAllRead = {},
                onOpenDrawer = {},
                onSearchClick = { clicked = true },
            )
        }
        waitForIdle()

        onNodeWithContentDescription("記事を検索").performClick()
        waitForIdle()
        assertEquals(true, clicked)
    }

    @Test
    fun articleListTopBarOmitsTheSearchIconWhenNotProvidedEvenWithTheDrawerRowPresent() = runDesktopComposeUiTest {
        setContent {
            ArticleListTopBar(
                listMode = ArticleListMode.All,
                onSelectListMode = {},
                newestFirst = true,
                onSetNewestFirst = {},
                onMarkAllRead = {},
                onOpenDrawer = {},
            )
        }
        waitForIdle()

        onNodeWithContentDescription("記事を検索").assertDoesNotExist()
    }

    @Test
    fun articleListTopBarOmitsTheEntireLeadingRowAtTriple() = runDesktopComposeUiTest {
        // No onOpenDrawer at all (PaneLayout.Triple) omits the leading row itself, so the search
        // icon has nowhere to sit even if onSearchClick were supplied alongside it.
        setContent {
            ArticleListTopBar(
                listMode = ArticleListMode.All,
                onSelectListMode = {},
                newestFirst = true,
                onSetNewestFirst = {},
                onMarkAllRead = {},
                onSearchClick = {},
            )
        }
        waitForIdle()

        onNodeWithContentDescription("記事を検索").assertDoesNotExist()
        onNodeWithContentDescription("フィード一覧を開く").assertDoesNotExist()
    }

    /**
     * At `PaneLayout.Single` this pane is unmounted while the article detail is on screen, and the
     * filter can change underneath it while it is gone — a notification's `ShowFeedDetail`, or
     * deleting the feed being viewed. `NarrowPaneRow` restores the scroll position it saved on the
     * way out, so the reset-to-top has to notice a filter change that happened across that gap;
     * `lastFilter` being a plain `remember` would re-initialize to the *new* filter on remount and
     * silently leave the new feed's list scrolled to the old one's offset.
     */
    @Test
    fun resetsToTheTopWhenTheFilterChangedWhileThePaneWasUnmounted() = runDesktopComposeUiTest {
        val (driver, db) = inMemoryDb()
        db.insertFeed("fa")
        db.insertFeed("fb", url = "https://feed/fb")
        repeat(40) { db.insertArticleRow("a$it", "fa", createdAt = it.toLong()) }
        repeat(40) { db.insertArticleRow("b$it", "fb", createdAt = it.toLong()) }
        useHomeViewModel(driver, db) { fixture ->
            val vm = fixture.vm
            var depth by mutableStateOf(2)
            setContent {
                NarrowPaneRow(visiblePanes(PaneLayout.Single, depth), 360.dp, Modifier.size(360.dp, 400.dp)) { pane, paneModifier ->
                    when (pane) {
                        HomePane.ArticleList -> ArticleListPane(
                            vm = vm,
                            focused = true,
                            onActivated = {},
                            modifier = paneModifier,
                        )
                        else -> Box(paneModifier.fillMaxSize())
                    }
                }
            }
            vm.selectFilter(ArticleFilter.Feed("fa"))
            waitForIdle()

            // Newest first, so a39 is feed A's top row — scroll until it is gone.
            onRoot().performMouseInput { moveTo(center); repeat(12) { scroll(3f) } }
            waitForIdle()
            onNodeWithTag("article-a39").assertDoesNotExist()

            // Drill into the article detail (this pane unmounts), switch feeds while it is
            // gone — as PendingNotificationActionHost's ShowFeedDetail does — then come back.
            depth = 3
            waitForIdle()
            vm.selectFilter(ArticleFilter.Feed("fb"))
            waitForIdle()
            depth = 2
            waitForIdle()

            // Feed B's own top row, not whatever sat at feed A's restored offset.
            onNodeWithTag("article-b39").assertIsDisplayed()
        }
    }

    /**
     * The current filter's own list and search results now share one [ArticleListPaneContent] call
     * site but keep independent `LazyListState`s (see `ArticleListPane`'s own module KDoc) — so a
     * round trip through search must leave the filter's own scroll position exactly where it was,
     * with no snapshot/restore machinery needed to make that true.
     */
    @Test
    fun returningFromSearchPreservesTheArticleListsScrollPosition() = runDesktopComposeUiTest {
        val (driver, db) = inMemoryDb()
        db.insertFeed("fa")
        repeat(40) { db.insertArticleRow("a$it", "fa", createdAt = it.toLong()) }
        useHomeViewModel(driver, db) { fixture ->
            val vm = fixture.vm
            setContent {
                ArticleListPane(vm = vm, focused = true, onActivated = {})
            }
            vm.selectFilter(ArticleFilter.Feed("fa"))
            waitForIdle()

            // Newest first, so a39 is the top row — scroll until it is gone.
            onRoot().performMouseInput { moveTo(center); repeat(12) { scroll(3f) } }
            waitForIdle()
            onNodeWithTag("article-a39").assertDoesNotExist()

            vm.setSearchBarVisible(true)
            vm.setSearchQuery("kotlin")
            waitForIdle()
            vm.setSearchQuery("")
            vm.setSearchBarVisible(false)
            waitForIdle()

            // Still scrolled past the top row, not reset by the round trip through search.
            onNodeWithTag("article-a39").assertDoesNotExist()
        }
    }

    /**
     * `KeryxExpandedSearchBar` and `ArticleListTopBar` are two separate composables stacked in the
     * same `Column` (see `ArticleListPane`'s own `header` slot) — the clear button appearing/
     * disappearing inside the former must not shift the latter's controls row (see the
     * `ui-guidelines` skill's "Layout stability under state changes").
     */
    @Test
    fun theSearchFieldsClearButtonAppearingDoesNotMoveTheControlsRowBelowIt() = runDesktopComposeUiTest {
        val (driver, db) = inMemoryDb()
        useHomeViewModel(driver, db) { fixture ->
            val vm = fixture.vm
            setContent {
                ArticleListPane(vm = vm, focused = true, onActivated = {}, onOpenDrawer = {}, onExitSearch = {})
            }
            waitForIdle()

            vm.setSearchBarVisible(true)
            waitForIdle()
            val boundsWhenEmpty = onNodeWithContentDescription("表示する記事").fetchSemanticsNode().boundsInRoot

            vm.setSearchQuery("kotlin")
            waitForIdle()

            assertEquals(
                boundsWhenEmpty,
                onNodeWithContentDescription("表示する記事").fetchSemanticsNode().boundsInRoot,
                "the controls row must not move when the search field's clear button appears",
            )
        }
    }

    /**
     * `assertExists` rather than `assertIsDisplayed`, here and in the scoped-search test below:
     * these two open the expanded search bar, whose desktop `actual` exists only so tests like this
     * can render it (production desktop is always `PaneLayout.Triple` — see
     * `KeryxExpandedSearchBar.desktop.kt`) and whose `TooltipIconButton` stretches to the full
     * height the pane offers it, leaving the empty-state text laid out past the window's bottom
     * edge. The hint's *content* is what these two are about, and that is what is asserted.
     */
    @Test
    fun searchNoResultsHintShowsOnlyOneLineForAllFeedsScope() = runDesktopComposeUiTest {
        val (driver, db) = inMemoryDb()
        db.insertFeed("f1")
        db.insertArticleRow("a1", "f1", createdAt = 0L)
        ftsManagerIndexed(driver)
        useHomeViewModel(driver, db) { fixture ->
            val vm = fixture.vm
            setContent {
                ArticleListPane(vm = vm, focused = true, onActivated = {}, onOpenDrawer = {}, onExitSearch = {})
            }
            waitForIdle()

            vm.setSearchBarVisible(true)
            waitForIdle()
            vm.setSearchQuery("nonexistentquery12345")
            waitForNoSearchResultsHint()

            onNodeWithText("該当する記事がありません").assertExists()
            onNodeWithText("すべてのフィードから探すには", substring = true).assertDoesNotExist()
        }
    }

    @Test
    fun searchNoResultsHintShowsTwoLinesForScopedFeedSearch() = runDesktopComposeUiTest {
        val (driver, db) = inMemoryDb()
        db.insertFeed("f1")
        db.insertFeed("f2")
        db.insertArticleRow("a1", "f1", createdAt = 0L)
        ftsManagerIndexed(driver)
        useHomeViewModel(driver, db) { fixture ->
            val vm = fixture.vm
            setContent {
                ArticleListPane(vm = vm, focused = true, onActivated = {}, onOpenDrawer = {}, onExitSearch = {})
            }
            waitForIdle()

            vm.selectFilter(ArticleFilter.Feed("f2"))
            waitForIdle()
            vm.setSearchBarVisible(true)
            waitForIdle()
            vm.setSearchQuery("nonexistentquery12345")
            waitForNoSearchResultsHint()

            onNodeWithText("該当する記事がありません").assertExists()
            onNodeWithText("すべてのフィードから探すには", substring = true).assertExists()
        }
    }

    /**
     * Waits out the search pipeline's `SEARCH_DEBOUNCE_MS` (250ms). It runs on
     * `Dispatchers.Unconfined` in these tests, so that delay is a real wall-clock wait
     * [ComposeUiTest.waitForIdle] cannot pump, and until it elapses `HomeViewModel.searching`
     * deliberately holds the pane blank rather than flashing "no results". Waits on the rendered
     * node instead of `searching` itself, which isn't guaranteed to have flipped to `true` yet the
     * instant `setSearchQuery` returns. The timeout sits well past the 250ms window so this doesn't
     * flake on a loaded CI machine.
     */
    private fun ComposeUiTest.waitForNoSearchResultsHint() =
        waitUntil(timeoutMillis = 2000) {
            onAllNodesWithText("該当する記事がありません").fetchSemanticsNodes().isNotEmpty()
        }
}

/** Inserts an article row for the DB-backed tests above (`article`/`articles` build UI rows). */
private fun KeryxDatabase.insertArticleRow(id: String, feedId: String, createdAt: Long) {
    articlesQueries.insert(
        id = id, feed_id = feedId, guid = id, url = "https://article/$id", title = "Title $id",
        summary = null, content = null, author = null, published_at = null, thumbnail_url = null,
        is_read = 0L, read_at = null, is_starred = 0L, starred_at = null, cached_at = 0L,
        search_text = "", updated_at = 0L, created_at = createdAt,
    )
}

private fun article(id: String, publishedAt: Long = 0L): ArticleListRow = ArticleListRow(
    id = id,
    feed_id = "f1",
    title = "Article $id",
    url = "u$id",
    published_at = publishedAt,
    created_at = 0L,
    is_read = 1L,
    is_starred = 0L,
)

private fun articles(count: Int): List<ArticleListRow> = List(count) { article("a$it", publishedAt = it.toLong()) }
