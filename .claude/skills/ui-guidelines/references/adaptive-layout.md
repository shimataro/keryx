# Adaptive layout and touch

How many panes are shown, the drawer, search placement, back, and the touch gestures on the reader
and the lists. Part of the `ui-guidelines` skill: `../SKILL.md` holds the rules for
every UI and the index of section names.

## Adaptive pane layout & touch affordances

`ui/home/HomePaneLayout.kt`'s `paneLayoutFor` resolves how many of the 3 panes belong side by side
at the current width (`PaneLayout.Triple`/`Dual`/`Single`), derived from the same per-pane width
constants this file already uses for tonal roles — not an independent breakpoint. `Triple`'s
threshold is summed from the two resizable panes' *default* widths rather than their minimums: a
width that fits three panes only by putting all three on their floors at once (an Android tablet in
portrait) is treated as narrow instead, which matters most on touch, where `ResizableDivider` has
no drag affordance to widen one back out. Desktop always
resolves `Triple` (`WINDOW_MIN_WIDTH >= TRIPLE_PANE_MIN_WIDTH`), where the feed list is a permanent
on-screen pane. `feedListIsDrawer(layout)` (`layout != Triple`) is the single source of truth every
other layout decision below branches on: at any narrower width, the feed list instead becomes a
Gmail-style modal navigation drawer (`ModalNavigationDrawer`) — opened by a hamburger button on
`ArticleListPane`'s own header (`onOpenDrawer`), closed by selecting anything in it
(`onSelectionAdvance`), or auto-opened once, on first launch, when there are no feeds yet and no
cloud account configured (`shouldAutoOpenFeedDrawer` — the "+" button that would fix that otherwise
lives inside a drawer closed by default). The two remaining panes — article list, article detail —
show one at a time at a phone width (`PaneLayout.Single`) as a hierarchical stack with its own back
button (`ArticleListPane`'s `onExitSearch` while in Search, `ArticleDetailPane`'s `onNavigateUp`
outside it) and — on Android — the OS back gesture/button (`platform/BackHandler`, or
`platform/PredictiveBackHandler` for the reader → article list pop, see below); at a tablet
width (`PaneLayout.Dual`) both stay on screen together, permanently — `visiblePanes(Dual, depth)`
returns the same `[ArticleList, ArticleDetail]` at every depth, unlike before the drawer existed.
Nothing about either pane's own internal layout (tonal roles, dividers, row chrome) changes between
layouts; only how many are mounted at once does — with two deliberate exceptions. The first is an
affordance that has nowhere else to live once the drawer replaces the sidebar: the search field
(see below). The second is Android's own `NavItem` row shape (`ListRowChrome.android.kt`'s
`listRowShape`), which clips to a full pill only while actually rendered as drawer content
(`LocalFeedListInDrawer`) and to the article list's own large rounded rectangle at
`PaneLayout.Triple`, where the two panes sit side by side and read as one shared design instead —
see "Platform-native list rows" in `lists-and-panes.md` for the full rationale. That
unmounting is state-preserving: `ui/home/NarrowPaneRow.kt` hosts the panes so each one keeps (or
gets restored to) its own scroll position across the stack's comings and goings, which is why **a
pane added there must be emitted from its own fixed `if`, never a loop iteration** — every iteration
of a loop shares one compose group key, so a pane that merely changes position is torn down and
rebuilt. `PaneLayout.Dual` never unmounts either pane at all any more (`visiblePanes` never changes
there); only `PaneLayout.Single`'s article-list↔article-detail transition does. See that file's
KDoc and `app-architecture.md`.

`ui/home/HomePaneLayout.kt`'s `canNavigateBack(layout, depth)` is the pane-only half of "does
going back one step actually change anything on screen" — `false` at `PaneLayout.Triple` (nothing
ever changes there) and at `PaneLayout.Dual` (every depth, not just some — the same two panes show
regardless, see `visiblePanes`' own KDoc), `true` only at `PaneLayout.Single`'s article-list→
article-detail step. `HomeScreen`'s own `BackHandler` is driven by `homeBackAction` instead, which
wraps `canNavigateBack` and adds the other half: closing the expanded search bar (see below)
whenever it's open, which takes priority over popping the pane stack wherever the article list is
actually visible (`Single`'s own depth, every depth at `Dual`) — closing the bar always changes
what's on screen there. **A back press on the article list itself, with the bar closed, is
deliberately left unhandled (`HomeBackAction.None`)** — `HomeScreen`'s `BackHandler` disables itself
for `None`, so the press falls through to the platform's own default (exiting the app on Android)
rather than this codebase swallowing it with nowhere to go.

**The reader → article list pop (`HomeBackAction.PopPane`) is a predictive back on Android; every
other back is not.** `HomeScreen` composes a plain `BackHandler` for `CloseSearchBar` and a
`platform/PredictiveBackHandler` for `PopPane`, both unconditionally with mutually exclusive
`enabled` flags and both gated by `!drawerState.isOpen` (the drawer runs its own predictive back).
During the gesture `NarrowPaneRow` composes the article list behind the reader (`ReaderBackGesture`
/ `ReaderBackController` in `ui/home/ReaderBackGesture.kt`), and the commit still goes through
`goBack()` — never re-implement the pop or its return flash in the gesture path. Rules that keep the
reader's native WebViews intact:

- At `PaneLayout.Single`, `NarrowPaneRow` stacks its two fixed `if` blocks in a `Box`, the article
  list's first and the reader's second, so the list coming and going never changes the reader's
  composition identity. Don't reorder them, wrap them in a branch keyed on the gesture, or move the
  reader under a container that only exists during the gesture.
- Move the panes with `Modifier.offset` only, read at placement time — no `graphicsLayer`
  scale/alpha on the reader's `AndroidView` subtree.
- The list composed for the preview gets `returnRipplePulse = 0` (`readerBackListPulse`), so the
  "where you were" flash plays once, on commit, not when a preview starts.

**Search is orthogonal to the article filter, not a filter (or a pane) of its own.**
`core/ArticleFilter.kt` has no `Search` case — the query (`HomeViewModel.searchQuery`) narrows
whichever feed/folder/tag/Starred/All selection is already active instead of displacing it.
`HomeViewModel.searchActive` is the one derived flag ("is the article list showing search results
right now") every pane reads; there is no snapshot to take or restore when search starts or ends,
because nothing is ever displaced. The sidebar's own selection highlight stays exactly where it was
throughout a search, showing plainly what the query is being matched against — searching within a
single feed only searches that feed (see `FtsSearch.articleScopeSql` in `db-schema.md`), not every
subscription.

**The search field itself moves with the layout, not just its surrounding chrome:** at
`PaneLayout.Triple` it stays the plain, always-editable `KeryxTextField` this app has always had,
in `FeedListPane`'s own sidebar (results render reactively in `ArticleListPane` beside it — the same
composable that shows the plain filtered list, just fed `searchResults` instead of `articles`). At
every narrower layout the feed list has no search field of its own at all — it's a drawer there, not
a screen search results could live on — so `ArticleListPane`'s own header row (`ArticleListTopBar`)
is the only entry point, whether at `Single` or `Dual`: a search icon (`onSearchClick`) sits in its
hamburger-and-title row, and tapping it opens `HomeViewModel.searchBarVisible`, swapping that row
for `ArticleListPane`'s own `KeryxExpandedSearchBar` header, sitting directly above the results it
filters, bound to the same `HomeViewModel.searchQuery` `Triple`'s sidebar field would otherwise also
be editing — never two editable copies of it at once. There is no sidebar "Search" quick-filter row
at any layout any more — the field itself, at whichever layout hosts it, is the only entry point,
so a tap, a keyboard cursor landing on the field, and typed characters all behave identically; there
is no separate "enter search" action for a keyboard shortcut to skip or a tap to trigger that typing
alone doesn't.

This split is driven by the same nullable-callback idiom the rest of this file already uses for
"is this pane narrow": `FeedListPane`'s `onSelectionAdvance` and `ArticleListPane`'s `onOpenDrawer`/
`onExitSearch` are `null` at `PaneLayout.Triple` and non-null otherwise — **not** a `PaneLayout` or
`isTouchPrimary` parameter passed down. `isTouchPrimary` in particular would be wrong here: a
touch-primary Android device in landscape at a tablet width can still resolve `PaneLayout.Triple`
(the same threshold desktop uses), where the field must stay in `FeedListPane` exactly as it does
on desktop. `onOpenDrawer` (opens the drawer; the hamburger button) and `onExitSearch` (closes the
expanded search bar; the field's own back arrow) are two distinct actions on two distinct rows,
both sharing that one null boundary — unlike a "back" action, opening the drawer is never
contextually unavailable, so there is no enabled/disabled state to track the way
`ArticleDetailPane`'s own back button (below) has to.

`HomeViewModel.searchBarVisible` is the one piece of real state a narrow layout's search still
needs: `false` until the search icon opens it, `true` for the whole time `PaneLayout.Triple`'s
permanent sidebar field is on screen (`HomeScreen`'s own `LaunchedEffect(layout)` keeps it that
way). `searchActive` (whether the article list is actually showing results) requires both this and
a non-empty query — closing the bar at a narrow layout must show the underlying filter's own list
again *without* erasing the query, so a later tap on the search icon re-shows the same results.
`HomeViewModel.pendingSearchFocus` is a latched `StateFlow<Boolean>`, not a one-shot `SharedFlow` —
a request raised in the same click that opens the bar can arrive before the destination field
composes. A `SharedFlow` with no subscriber yet would drop a request silently, which is exactly
what used to make Android's search feel broken. The latch stays set until whichever field composes
next consumes it (`consumeSearchFocusRequest()`), and `setSearchBarVisible(false)` clears an
unconsumed one when the bar closes before any field consumed it.

**Closing the expanded search bar.** `ui/home/HomePaneLayout.kt`'s `homeBackAction(layout, depth,
searchBarOpen)` is where `HomeScreen`'s `goBack()` and `BackHandler` resolve whether a back action
means `CloseSearchBar` (closes the bar via `setSearchBarVisible(false)`) or the ordinary `PopPane` —
`CloseSearchBar` applies wherever the article list is actually visible (`Single`'s own depth, every
depth at `Dual`) and never at `PaneLayout.Triple` (the field stays permanently in `FeedListPane`'s
sidebar there, with no bar to close, and back navigation is disabled at every depth regardless).
The search query itself is never cleared by any of this — it survives on the field exactly as it
was, so re-opening the bar shows the same results.

**Touch input on the feed list.** A mouse can drag a draggable row (a folder header, or a feed row
inside a folder group — tag rows and tag-nested feed copies were never drag sources) from anywhere
on it, because a click and a drag-start are already unambiguous with a precise pointer. Touch has
no such distinction — a press-and-move could equally mean "reorder this row" or "scroll the list" —
so on a touch-primary platform (`platform/PlatformOs.kt`'s `isTouchPrimary`), dragging only starts
from a dedicated trailing handle (`ui/home/FeedListRowParts.kt`'s `DragHandle`, a fixed ≡-dot icon;
gating logic in `ui/home/FeedListDragGestures.kt`'s `feedListReorderDrag`). Everywhere else on the
row falls through to the `LazyColumn`'s own scroll gesture untouched. Long-press for the row's
context menu (`nativeContextMenu`) and drag-from-handle for reordering are deliberately different
gestures on the same row — see `platform/NativeMenu.android.kt`'s KDoc for how the two coexist
without one stealing the other's press. All of this works the same way whether `FeedListPane` is
rendering as `Triple`'s sidebar or a narrow layout's drawer content — reordering, renaming,
deleting, and the context menu are unaffected by which one it is.

The touch drag follows Material 3's *dragged* list-item treatment rather than the desktop chip:

- **Handle size.** The drag-start band is M3's 48dp minimum touch target
  (`TOUCH_TARGET_MIN_SIZE`) and the handle icon is the standard 24dp.
- **Lifted row.** `FeedDragGhost` draws, when `isTouchPrimary`, an opaque `surfaceContainerHigh`
  row with an elevation-3 shadow and a 16% `onSurface` state layer — no border, no translucency —
  and `FeedListDragController`'s `lockHorizontal` keeps it at the list's left edge so it moves
  vertically only. An invalid position drops the state layer and dims the row to 60%; it never turns
  `error` red (M3 has no error treatment for a drag). The dragged row itself fades to 38% through
  `dragSourcePlaceholder`, applied between `insertionMarkers` and `listRowSurface` so an insertion
  line on its edge stays at full strength. Desktop keeps the translucent outlined chip.
- **Haptics.** `FeedListDragController`'s `onHaptic`: `GestureThresholdActivate` on lift-off,
  `SegmentFrequentTick` each time the insertion boundary / hovered tag moves onto a new valid
  target (leaving to nothing is silent), `GestureEnd` on an applied drop. A cancelled or rejected
  drop and every mouse drag perform none.
- **Non-drag reordering.** `reorderMoves` builds the "Move up" / "Move down" steps once; both the
  TalkBack custom actions (`reorderAccessibilityActions`) and the long-press menu entries
  (`reorderMenuEntries`) are derived from that one list, so availability, label and effect cannot
  drift apart (constraint #10).

**Touch input on the article reader.** At a narrow layout the article detail pane
(`ui/home/ArticleDetailPane.kt`) renders as a `HorizontalPager` over
`HomeViewModel.pagerArticles`, so a horizontal swipe moves to the next/previous article with that
article's own content really coming in behind the finger. `PaneLayout.Triple` keeps the single,
unconditionally-composed reader instead (see "Nothing Compose-drawn can appear over the article
detail pane's content area" in `native-feel.md` for why that one must never be mounted conditionally).

Two nullable parameters carry the narrow-layout signal, and they are always supplied together:
`ArticleSwipeNavigation` (`ui/home/ArticleSwipeNav.kt`) for the callbacks, `ArticleReaderPaging`
(`ui/home/ArticlePagerSync.kt`) for the pages and their bodies. They are separate because the first
is a deliberately stable `remember`ed bundle whose identity must not churn, while the second changes
as articles load — folding them together would invalidate the callbacks on every load. The branch
between the two reader forms checks `readerPaging != null && selectedRow != null && isTouchPrimary` —
all three, not `readerPaging` alone: `selectedRow != null` (`HomeViewModel.selectedArticleRow` — current the
moment a selection is made, before its body loads, so the pager mounts with the selection rather than once
the body has landed) keeps a `PaneLayout.Dual` reader that has
`readerPaging` but nothing selected yet on its HTML placeholder rather than silently showing
whatever article the pager last happened to rest on, and `isTouchPrimary` is checked again here
even though the caller already only builds `readerPaging` on a touch-primary platform — the
composable that actually decides whether the heavyweight pager mounts is where that invariant has
to hold, not just the caller above it. The gesture and the accessibility actions are gated on
`swipeEnabled` — `isTouchPrimary && swipeNavigation != null && selectedRow != null`. It is deliberately **not**
gated on `onNavigateUp`, despite that being this file's usual narrow-layout signal: `onNavigateUp`
is `null` at `PaneLayout.Dual` (the reader is a permanent neighbor of the article list there, with
no back button of its own, the same as Gmail's own tablet reading pane), but the swipe must still
work there per `external-spec.md` §9 — matching how Gmail/Feedly/Reeder-style readers treat the
swipe as a property of the detail screen itself rather than of how many other panes happen to be
visible beside it.

Three pager settings are load-bearing; `app-architecture.md`'s "Article Reader (native WebView)"
section has the full reasoning, and none of them should be changed without reading it:

- `beyondViewportPageCount = 1` — the entire mechanism behind "swipe away and back and you are
  still where you were reading". At the default `0` the neighbouring page's `WebView` is destroyed
  the moment it leaves the viewport.
- `userScrollEnabled = false` — the pager's own touch handling would fight the `WebView`, which is
  an interop view and takes no part in Compose's nested scroll. The gesture is arbitrated the same
  way this file's touch drag/long-press sections above already do: `articleSwipeNavigation`'s
  `pointerInput` loop watches `PointerEventPass.Initial` and leaves every event unconsumed until
  the drag is confirmed horizontal, then drives `PagerState` itself.
- `key` = the article id, never the page index — the backing list is reshuffled by sync merges,
  refreshes and the "unread only" toggle.

**Confirming "horizontal" is a three-part rule, not just `abs(x) > abs(y)`** (`swipeArmsHorizontally`
/ `swipeLockedOut`): the drag must be past the touch slop *and* more horizontal than vertical by
`SWIPE_DIRECTION_RATIO`; a gesture that passes the slop while pointing more vertically is latched
vertical for the rest of its life; and a gesture beginning within
`SWIPE_AFTER_VERTICAL_LOCKOUT_MS` of a vertical one never arms. That lockout window is *extended*
by every vertical gesture, including ones the window itself already refused to let arm — a run of
scrolls faster than the window is otherwise a gap a stray diagonal flick could turn the page
through. The plain `abs(x) > abs(y)` this replaced let a diagonal flick meant as a scroll turn the
page. Keep any new pointer gate on this pane in the same shape.

The reader's content is still two nested `Box`es, not one: the outer one owns the gesture and the
clip (so nothing can spill into a neighboring pane at `Dual`); the inner one carries the
`Modifier.offset`, the existing `ARTICLE_READER_TEST_TAG`, and the accessibility actions below.
That offset is now **only** the rubber band for a drag pointing at an end of the list — heavily
damped and capped, so the boundary is felt as resistance instead of the gesture doing nothing.
It has to stay hand-rolled: `userScrollEnabled = false` takes the platform's own overscroll effect
with it.

Per "A pointer-only gesture … needs a `CustomAccessibilityAction` equivalent" under Accessibility
in `SKILL.md`, the same next/previous navigation is exposed as `CustomAccessibilityAction`s
(`articleSwipeAccessibilityActions`), mirroring `ui/home/FeedListRowParts.kt`'s
`reorderAccessibilityActions` in shape: a direction with nothing to move to
(`canSelectNext`/`canSelectPrevious`) exposes no action for that direction at all, and the actions
live on the same node `ARTICLE_READER_TEST_TAG` tags (not the outer gesture-owning `Box`), since
that is the node a screen reader actually focuses. These are not a nice-to-have here — disabling
the pager's user scroll disables its own accessibility scroll actions too, so this is the only way
a screen-reader user can move between articles.

**Touch input on the article list.** Pulling the article list down refreshes the feeds behind the
current selection (`external-spec.md` §9) — `ArticleListPaneContent` wraps its list in M3's
`Modifier.pullToRefresh` plus a `PullToRefreshDefaults.Indicator`, at every width on Android. A few
rules keep it consistent with the rest of this file:

- **Always composed, only `enabled` toggles.** The modifier and the indicator are present on every
  platform and in every state; `onPullRefresh == null` merely disables the gesture. Entering or
  leaving search, or the last feed being unsubscribed, therefore never adds or removes a wrapper
  around the `LazyColumn` (see "Layout stability under state changes" in `SKILL.md`).
- **An empty list must stay pullable.** `pullToRefresh` listens through nested scroll, which a
  plain non-scrolling empty-state `Box` never produces. The "no articles" message therefore sits in
  a `verticalScroll` column with `heightIn(min = maxHeight)` — it never overflows, but a pull on it
  still reaches the modifier, and the message stays centered.
- **One rule decides availability.** `ui/home/HomeCommon.kt`'s `pullRefreshAvailable(isTouchPrimary,
  searchActive, hasNoFeeds)` — touch-primary only, never over search results, never with no feeds —
  is read by both `ArticleListPane` (the gesture and its accessibility action) and `HomeScreen`
  (the keyboard shortcut below). Never re-derive the condition at a new call site.
- **The indicator belongs to the list that was pulled.** `HomeViewModel.pullRefreshingFilters`
  holds the `ArticleFilter` each pending pull started on; the pane shows the indicator only when
  `onPullRefresh != null && filter in pullRefreshingFilters`. Switching to another selection
  mid-pull shows that list as idle, and switching back shows the pull again. It is deliberately not
  derived from `ActivityCenter`, which would light it up for background refreshes nobody pulled.
- **Non-pointer equivalents.** Per "A pointer-only gesture … needs a `CustomAccessibilityAction`
  equivalent" under Accessibility, the list's `Box` carries a "Refresh this list"
  (`home_refresh_this_list`) custom action whenever the gesture is enabled (an empty action list
  otherwise, so the modifier chain itself stays stable). A physical keyboard reaches the same
  refresh with Ctrl+Shift+R (`homeKeyboardShortcuts`' `onRefreshList`), passed only where
  `pullRefreshAvailable` holds — so never on desktop, whose app menu owns Ctrl+Shift+R for
  refresh-selected-feed.

**The "new articles" pill.** `ArticleListPaneContent` also floats `NewArticlesPill`
(`ui/home/NewArticlesPill.kt`) over the list — a count of articles that arrived (or were merged in
by a sync) outside the current viewport, tapped to jump to them (`external-spec.md` §7). A few
rules parallel the pull-to-refresh ones above:

- **A sibling of the `LazyColumn`, never one of its items.** It shares the same `Box` the
  pull-to-refresh indicator floats in, positioned via `Modifier.align`. This is not a cosmetic
  choice: the article list's own reuse-pool crash (`known-issues.md`) is sensitive to `LayoutNode`
  count per row, and this pill adds none — putting it inside `items { }` would.
  `HomeViewModel.newArticleCount` (backed by `NewArticleTracking`, seeded from the raw per-filter
  query — see that class's own KDoc) is what it renders, never a value computed inside this
  composable.
- **Always composed; only its own alpha toggles.** `NewArticlesPill` runs its own
  `animateFloatAsState` and returns without drawing once that alpha reaches `0`, rather than the
  caller wrapping it in an `if (count > 0)` — an invisible-but-present button would still sit in
  the layout and intercept taps meant for the list beneath it, so it has to be genuinely absent at
  zero, not just transparent. A short show delay (its own `showDelayMillis`) absorbs the one-frame
  gap between a new query result landing and the list's own visible-id report catching up, so an
  article that lands *inside* the current viewport never flashes the pill for a single frame.
- **Which end it hugs follows sort direction**, not a fixed corner: `Alignment.TopCenter` under
  `newestFirst`, `Alignment.BottomCenter` otherwise — new articles land wherever they'd otherwise
  pile up unseen. The bottom placement carries `WindowInsets.safeDrawing`'s bottom side so it clears
  Android's edge-to-edge navigation bar, applied unconditionally (even at the top placement) so the
  modifier chain itself never branches on direction.
- **An empty-then-filled baseline never counts as "new".** `NewArticleTracking.withList` treats a
  `null` *or empty* previous `knownIds` as still-seeding, not something to diff against — a
  brand-new feed's raw query starting at 0 articles, then landing its first fetch, must re-seed
  rather than mark every one of those articles unseen. This relies on that fetch's insert being one
  DB transaction (every real writer of a whole batch already is — see `withList`'s own KDoc); don't
  reach for two separate non-transactional inserts when seeding a test around this.
  `HomeViewModel.subscribeFeeds` does **not** reset the tracker — a reset would drop unseen ids the
  user hasn't scrolled to yet and, if the current filter never re-emits, leave the baseline
  unseeded so the next real arrival is missed. It instead acknowledges exactly the subscribed feeds'
  articles (`NewArticleTracking.withAcknowledged`), which gives the same result whichever side of it
  the raw query's emission lands on.
- **"New" means newly inserted, not newly in the query.** An id counts only if it is absent from the
  cumulative `knownIds` *and* its row's `rowid` is above the watermark `resetNewArticleTracking`
  takes in `onStart` (`ArticleRepository.maxArticleRowId` / `articleIdsInsertedAfter`) — so an
  existing article re-entering the list (re-starred, its feed moved into the viewed folder/tag, a
  star synced in) is never counted. Tests that stand in for a new arrival must insert a real row
  (`db.insertArticle`), not un-delete or re-tag an existing one.
- **Only the fresh side of the viewport counts.** `HomeViewModel.newArticleCount` counts just the
  unseen ids beyond the viewport toward the fresh end (`freshSideUnseenCount` in
  `NewArticleTracking.kt`), so scrolling to that end always clears the pill — the list is ordered by
  `published_at`, and a new article landing on the stale side would otherwise hold the pill up with
  no scroll able to reach it. The viewport comes from the same visible-id report the list already
  sends (`markArticlesSeen`, in display order), recorded in the ViewModel as a `VisibleRange`;
  don't read `listState.layoutInfo` in composition to compute it instead (see "Scroll
  indicators" in `lists-and-panes.md`).

**Touch density.** Each pane's own click-to-focus background (a mouse-only affordance — see
`ui/home/HomeCommon.kt`'s `paneActivation`) and every interactive list row's minimum height
(`ui/home/ListRowChrome.kt`'s `listRowMinHeight`, matching M3's `NavigationDrawerItem` minimum —
`56.dp` on a touch-primary platform, `0.dp`/no floor elsewhere) are both gated the same way as the
drag handle above: a plain `isTouchPrimary` check, applied via `Modifier.heightIn(min = ...)`
*before* a row's own content padding and immediately after `listRowSurface` — M3's 56dp is an
*outer* height (content plus the row's own padding), so flooring the content alone instead would
add the padding on top and leave each row's floored height depending on how much padding it has.
Never touching `LIST_ROW_VERTICAL_MARGIN` (the drag insertion marker's geometry depends on it —
see "Divider policy" in `lists-and-panes.md`), and never applied outside `listRowSurface` either, or the
floor would swallow that margin instead of the highlight it's meant for — see
`listRowMinHeight`'s own KDoc. A row's individual touch-only elements (the tag color dot, the
folder/tag expand chevron) grow their own click target to a full 48dp the same way, independent of
their drawn/visible size — but, critically, **not independent of the row's own layout footprint**:
`ui/home/ListRowChrome.kt`'s `Modifier.layoutAs(width, height)` reserves only the marker's own
column width in the row's layout (the same width on every platform) and centers the larger 48dp hit
target on top of it, so growing the hit target on a touch-primary platform never widens the feed
list's own indentation columns. Don't make the touch target's own `Modifier.size(48.dp)` the column's
layout width: it once pushed a tag-nested feed row's indent past its own tag's name.
`feedRowIndent()` (`FeedListDragAndDrop.kt`) is a plain constant (44dp on every platform) precisely
because none of the columns it's built from depend on touch density.

**A pane's own click-to-focus background must not use `Modifier.clickable`.** On a mouse platform,
`clickable` takes real Compose focus for itself on the pointer-*down* (`isRequestFocusOnClickEnabled()`
is `true` there), one `Main`-pass step after the node under the cursor has already handled that same
down. Where the pane's content is a `SelectionContainer` — the Compose fallback article reader,
`ui/article/ArticleContentView.kt` — that ordering silently breaks text selection: the container starts
a selection on the down and takes focus for itself, the ancestor's `clickable` immediately takes it
back, and `SelectionManager`'s own focus-loss handler releases the selection that was just started, so
a click-and-drag selects nothing at all. `paneActivation` (`ui/home/HomeCommon.kt`) uses a bare
`Modifier.pointerInput(Unit) { detectTapGestures { ... } }` instead, which wants no focus of its own —
correct anyway, since the pane's own `onActivated` deliberately returns focus to the screen root
(`HomeScreen`'s `activatePane`/`returnKeyboardFocusToRoot`), never to the pane background. Any future
click-to-focus-style affordance wrapping content that might itself contain a `SelectionContainer`
should follow the same pattern.
