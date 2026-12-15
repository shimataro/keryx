---
name: ui-guidelines
description: Keryx UI/Compose style guidelines. Read when adding or modifying Compose under `ui/` (home / common / settings / setup / article) or `platform/NativeMenu`, or SwiftUI under `appleApp/`. Defines the standard-components-over-custom-drawing rule (all UIs), pane tonal roles, divider policy, article card style, layout stability, platform-native components (buttons / toggles / text fields / list rows / overflow menus / theme), dialog/popup conventions, and icon usage rules.
---

# UI Guidelines (Compose Multiplatform)

Style conventions for Keryx's Compose UI. Follow these when adding or modifying
UI anywhere under `ui/` — the Home screen's 3-pane layout and list rows
(`ui/home/`), the shared controls (`ui/common/`), settings (`ui/settings/`),
setup (`ui/setup/`), the article reader (`ui/article/`), and the native
overflow menu (`platform/NativeMenu`).

**The governing principle is "each platform follows its own native UI idiom"** — see
`external-spec.md` §9. Desktop (macOS, and Windows/Linux sharing its look for the Java/Swing
reasons documented there) gets a flat, hairline-bordered, non-ripple aesthetic; Android gets
Material 3's own shapes, ripple, and components; macOS and iOS ship a native SwiftUI app. Most of
this document was originally written when Keryx was desktop-only, so **most rules below describe
the desktop `actual` specifically**, not a shared app-wide style — where a rule doesn't already say
"on Android" or "the Android `actual`", assume it's a desktop-only convention and check the
component's own `expect`/`actual` split (grep the component name) before assuming the same rule
applies verbatim on Android. Do not read "flat", "no ripple", or "hairline border" anywhere below
as a target for Android; those phrases describe desktop's own choice, not a default the Android
`actual` is deviating from.

Two sections also govern the SwiftUI app (`appleApp/`): "Standard components over custom drawing"
and "Actions with more than one route". Read them for SwiftUI work too.

## Layout stability under state changes

**A value's on/off state must never change a sibling's position, and must
never add/remove a layout slot.** If an element (icon, badge, indicator) only
sometimes renders based on data (e.g. starred/unread/error), always reserve
its layout space unconditionally and make only the *innermost* content
conditional — never wrap the reservation itself in an `if`, and never let a
conditional element sit as a plain sibling in a `Row`/`Column` next to
content whose position must stay fixed (e.g. a title `Text`).

- Bad: `if (starred) { Icon(...); Spacer(...) }` before a `Text` — the `Text`
  shifts horizontally by the icon+spacer width depending on `starred`.
- Good: an always-present `Box`/fixed-size slot that conditionally shows the
  `Icon` inside it, so the slot's size never depends on the condition.
- This applies to *aggregate* size too, not just presence: stacking two
  conditional slots in one `Column` (e.g. "star slot on top, dot slot below")
  and centering the whole `Column` still shifts the *dot's* position from
  where it sat before the star slot existed, because centering an 18dp-tall
  column is not the same as centering an 8dp one. Prefer one `Box` sized to
  a stable reference (e.g. the row height or the favicon height) with each
  indicator placed via its own `Modifier.align(...)`, so each indicator's
  position is independent of whether its siblings are shown.
- Real incident: `ArticleRow`'s star icon used to render conditionally right
  before the title `Text`, shifting the title ~18dp depending on
  `is_starred`. Fixed by moving the star into an always-present indicator
  `Box` (see Article card style below) instead of the title row.
- Compose gotcha to watch for when reserving space like this:
  `Modifier.size(x)` **clamps to the parent's incoming constraints** — if the
  reserved slot has a fixed narrow width (e.g. `8.dp`) and the inner icon
  needs to render *larger* than that width, `Modifier.size(20.dp)` silently
  gets shrunk back down to `8.dp` with no error. Use
  `Modifier.requiredSize(x)` when the child is meant to overflow its
  container's declared bounds.
- **A count after a `weight(1f)` label is the exception: it may draw
  nothing at zero, with no reserved slot.** The feed rows' unread counts
  (`CountBadge`) and the notification center row's `KeryxCountBadge`
  (`SidebarRow`'s `trailing`) work this way. The weighted label absorbs the
  width the count takes or gives back, so nothing moves — not the elements
  before the label, and not those after the count that sit at the row's end
  (a folder row's touch `DragHandle`). A reserved slot could not keep the size
  fixed anyway, since a count widens with its number of digits. What it costs
  instead: the label's room shrinks when a count appears, so at a very large
  font scale it may truncate — accepted. Not covered: a data-dependent element
  *before* the weighted label (the `ArticleRow` star incident above), or a row with
  no weighted element to absorb the change; those reserve their slot as usual.
- **Prefer disabled over hidden.** When a control's availability depends on
  state (an action needs a selection, a precondition isn't met yet, a
  feature is temporarily unavailable), render it in a disabled/inactive
  visual state (lowered opacity, non-interactive, `enabled = false`) rather
  than conditionally hiding it. Hiding a control moves every element after
  it and makes the surrounding layout jump each time the condition flips;
  showing it disabled keeps the layout stable and tells the user the
  feature exists but isn't currently usable, instead of having it vanish
  unpredictably. Reserve actual hide/show (not just disable) for elements
  that are conceptually never relevant in the current context (e.g. a
  Dropbox-only menu item when `CloudStorageAvailability.dropboxAvailable`
  is `false`), not for elements that are merely temporarily inactive.
- **A reserved-but-empty slot still costs layout space — for something purely
  decorative that never needs to report its own size or receive input, draw
  it instead of laying it out.** Real incident: the feed list's drag
  insertion marker used to be a `Box` reserving 2dp of height as a sibling
  inside the row, on or off. That slot's space belonged entirely to whichever
  row's layout contained it, so the *visual* gap between two rows (their own
  margins plus the reserved slot) could only ever split unevenly, never
  at its true midpoint — a click just past one row's highlight, closer to it
  than to its neighbor, could still resolve to the neighbor. Fixed by
  `insertionMarkers` (`ui/home/FeedListDragAndDrop.kt`), a draw-only
  modifier that paints directly into the row's own existing margin — no
  layout slot, on or off, so the fix in the previous bullet's spirit
  (reserve unconditionally) does not apply here: the *right* fix for a
  draw-only element is to not lay it out at all.

## Pane structure & tonal roles

The 3 panes (`FeedListPane` / `ArticleListPane` / `ArticleDetailPane`) do not
share a common `TopAppBar`. Each action icon lives in the pane it operates on,
not in global chrome:

- Feed-management icons (add feed / refresh all / cloud sync) — top of
  `FeedListPane` (unchanged whether it renders as `Triple`'s permanent pane or
  a narrow layout's drawer content — see "Adaptive pane layout & touch
  affordances" below)
- Settings — reached through the native application menu bar (macOS
  Preferences…/AppMenuBar/KDE Global Menu — see `MenuCommand.OpenSettings`).
  On platforms with no such menu (Android — `platform/PlatformOs.kt`'s
  `hasNativeAppMenu == false`), `FeedListPane` grows its own settings entry
  point instead, sending the same command — a labelled row fixed to the
  bottom of the pane, below its scrolling drag-host `Box`, with
  `FeedListToolbarRow`'s header showing the app's own name (`app_name`) in
  the space that button used to occupy. About gets the equivalent treatment
  as an `ActionLinkRow` at the bottom of `GeneralTab`.
- Search is layout-dependent rather than a fixed icon: at `PaneLayout.Triple`
  the real, editable field lives in `FeedListPane`, unchanged; at a narrow
  layout the feed list has no search field of its own at all — it's a modal
  drawer there (see "Adaptive pane layout & touch affordances" below), not a
  screen search results could live on — so `ArticleListPane`'s own header row
  (`ArticleListTopBar`) is the only entry point, folding into
  `ArticleListPane`'s own `KeryxExpandedSearchBar` once the bar is open and
  otherwise showing a search icon (`onSearchClick`) in its hamburger-and-title
  row. There is no separate "Search" filter or sidebar row any more — typing
  into the field narrows whichever feed/folder/tag is already selected (see
  "Adaptive pane layout & touch affordances" below).
- Mark all read — header row of `ArticleListPane`, unchanged at every layout.
- List mode and sort order — the same header row, leading: a `MenuChip`
  wearing `KeryxIcons.FilterList` and naming the current `ArticleListMode`
  (All / Unread / Starred) inside a `NativeMenuAnchor`, whose native menu
  offers all three, then a separator and "Newest first" / "Oldest first"
  (`sortOrderMenuEntries`; `NativeMenu` has no section header). A pop-up
  button rather than a `SegmentedControl`, because three labelled segments do
  not fit the pane's 240dp minimum width beside the other controls; the chip
  is filled whenever the mode narrows the list. The sort order has no toolbar
  button of its own (it is rarely changed — `external-spec.md` §7); the
  SwiftUI app puts it in the same menu, in a titled `Section`.
- Hide read — not in the header row: a View-menu command only (`AppMenuTree`,
  the SwiftUI `HomeCommands`), since a manual refresh or sync, a filter switch
  and choosing Unread already clear the kept read rows (`external-spec.md` §7).
- Notifications — not in any toolbar: `NotificationCenterRow`, a `SidebarRow`
  in `FeedListPane`'s fixed footer (above Android's settings row), always
  shown so it stays in one place, its count drawn only above zero — as a
  `KeryxCountBadge` pill (through `SidebarRow`'s `trailing` slot), not the
  feed rows' plain `CountBadge`, so it matches the drawer button's badge and
  never reads as one more unread count; the bell is tinted by the most severe
  notification (`notificationBellTone`: `error` for a warning or an error,
  `primary` for new-version notices alone) — except while the row holds
  keyboard focus and is highlighted, when it takes the selection's content
  color, since the severity colors lose their contrast on the selection
  background — and an alert's level is reported as the button's
  `stateDescription` (`notificationAlertStateDescription`), the bell itself
  staying decorative, so the tint is not the only sign. Desktop's AWT
  accessibility bridge drops `stateDescription`
  (`accessibilityBridgeReadsStateDescription`), so there the level also goes
  into the button's `contentDescription`, spelled out with the row's name and
  count (`notificationRowAlertAccessibleName`), since that name replaces the
  row's text. The history
  is empty most of the time, so a permanent toolbar slot for it was wasted room;
  a sidebar row costs little and, unlike a row that comes and goes, never
  changes the list's height. The bell lived
  in the feed list once before and moved to `ArticleListPane`'s header when the
  feed list became a drawer at narrower widths, where it could no longer be
  seen; that gap is now covered by a count badge on `ArticleListTopBar`'s
  drawer button (`KeryxBadgedIcon`), plus Android's `ForegroundAlertSnackbar`
  for the moment an alert arrives. `ArticleListPane` and `ArticleDetailPane`
  have no entry point of their own (`NotificationCenterPlacementTest` pins
  this). The SwiftUI app puts the same row at the bottom of its sidebar.

Panes are tinted left-to-right with increasingly bright Material3 tonal
surface roles, so boundaries read from tone alone rather than requiring a
hard line: `surfaceContainerLow` (`FeedListPane`) → `surfaceContainer`
(`ArticleListPane`) → `surface` (`ArticleDetailPane`). See
[KeryxTheme.kt](../../../composeApp/src/commonMain/kotlin/works/merc/keryx/app/ui/theme/KeryxTheme.kt)
for the base color scheme and each pane file for where the tone is applied.

The macOS traffic-light inset (`WindowChrome.titleBarInsetDp`) is applied
only to the pane that sits in the window's top-left corner — currently
`FeedListPane`'s header row.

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
see "Platform-native list rows" below for the full rationale. That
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
detail pane's content area" below for why that one must never be mounted conditionally).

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
below, the same next/previous navigation is exposed as `CustomAccessibilityAction`s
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
  around the `LazyColumn` (see "Layout stability under state changes").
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
  don't read `listState.layoutInfo` in composition to compute it instead (see "Scroll indicators").

**Touch density.** Each pane's own click-to-focus background (a mouse-only affordance — see
`ui/home/HomeCommon.kt`'s `paneActivation`) and every interactive list row's minimum height
(`ui/home/ListRowChrome.kt`'s `listRowMinHeight`, matching M3's `NavigationDrawerItem` minimum —
`56.dp` on a touch-primary platform, `0.dp`/no floor elsewhere) are both gated the same way as the
drag handle above: a plain `isTouchPrimary` check, applied via `Modifier.heightIn(min = ...)`
*before* a row's own content padding and immediately after `listRowSurface` — M3's 56dp is an
*outer* height (content plus the row's own padding), so flooring the content alone instead would
add the padding on top and leave each row's floored height depending on how much padding it has.
Never touching `LIST_ROW_VERTICAL_MARGIN` (the drag insertion marker's geometry depends on it —
see the Divider policy section above), and never applied outside `listRowSurface` either, or the
floor would swallow that margin instead of the highlight it's meant for — see
`listRowMinHeight`'s own KDoc. A row's individual touch-only elements (the tag color dot, the
folder/tag expand chevron) grow their own click target to a full 48dp the same way, independent of
their drawn/visible size — but, critically, **not independent of the row's own layout footprint**:
`ui/home/ListRowChrome.kt`'s `Modifier.layoutAs(width, height)` reserves only the marker's own
column width in the row's layout (the same width on every platform) and centers the larger 48dp hit
target on top of it, so growing the hit target on a touch-primary platform never widens the feed
list's own indentation columns. This replaced an earlier version where the touch target's own
`Modifier.size(48.dp)` *was* the column's layout width, which forced `feedRowIndent()` in
`FeedListDragAndDrop.kt` to grow in lockstep with it — and, for the tag color dot specifically,
which the indent calculation never accounted for at all, silently inverted a tag-nested feed row's
indent past its own tag's name on a touch-primary platform. `feedRowIndent()` is now a plain
constant (44dp on every platform) precisely because none of the columns it's built from depend on
touch density any more.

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

## Divider policy

- **Between panes**: keep `ResizableDivider`, but de-emphasize it — idle
  color `MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)`, hover
  color `MaterialTheme.colorScheme.primary` (signals it's draggable). See
  [ResizableDivider.kt](../../../composeApp/src/commonMain/kotlin/works/merc/keryx/app/ui/home/ResizableDivider.kt).
- **Within a pane, where a fixed control row meets a scrollable area**
  (header → list, list → footer): no `HorizontalDivider()`. Both sides share
  the same tone inside one `Column`, so spacing alone is enough to separate
  them.
- **Semantic section breaks inside a scrollable list** (e.g. `FeedListPane`'s
  "All Feeds/Unread/Starred" → "Tags" → "Feeds" groups) may still use a
  `HorizontalDivider()` — that's a different kind of boundary (grouping
  unrelated list sections), not a fixed-row/scroll-area boundary.
- **Between individual rows in a list** (e.g. article rows): no divider.
  Separate rows with the selection-highlight background (`selectionBackground`)
  instead. The highlight is a rounded rectangle inset by
  `listRowHorizontalMargin()` / `LIST_ROW_VERTICAL_MARGIN`, while the
  **clickable/drag band is the row's whole reported bounds** — full width,
  margin included, no outer-margin dead strip and no unclickable wedge under
  the rounded corners — so every list row is a **single composable with a single
  modifier chain**: `FeedRow`/`FolderGroupHeader` no longer need a wrapping
  `Column` to lay out their drag insertion marker as a sibling `Box`, now that
  the marker is painted rather than laid out (see `insertionMarkers`
  below). This used to be the other way around (`clip`/`background` before
  the interactive modifiers, so hit-testing matched the rounded inset) until
  that was found to leave real dead zones — the outer margin and the four
  rounded corners — permanently unclickable, and for the old `Column`-wrapped
  rows, worse: any point outside a padded descendant's own bounds, even
  squarely inside the wrapping `Column`'s reported bounds (confirmed
  empirically — see `listRowClickable`'s KDoc). Use the two helpers in
  [ListRowChrome.kt](../../../composeApp/src/commonMain/kotlin/works/merc/keryx/app/ui/home/ListRowChrome.kt)
  instead of hand-rolling the chain:
  - `Modifier.fillMaxWidth().listRowClickable(interactionSource, onClick)` —
    the click/drag hit area, applied with **nothing** before it in the chain
    (no padding, no clip) so it covers the row's entire reported bounds.
    Passes `indication = null` deliberately; press feedback is `listRowSurface`'s
    job, confined to the inset highlight. Also disables real Compose focus on
    the row itself (`Modifier.focusProperties { canFocus = false }`, ahead of
    the `selectable` it wraps) — a list row is reached by this app's own
    arrow-key/J-K model, never by Tab order or click-to-focus, and leaving a
    row focusable let Android's own M3 ripple keep showing its focus-state
    layer on whichever row last actually took focus, independent of where
    keyboard/tap selection had since moved on to. `selected`/`Role.Tab` still
    reach accessibility services exactly as before; only real focusability is
    removed.
  - `.nativeContextMenu(...)`, then — for a feed-list row that can be a drag
    insertion boundary — `.insertionMarkers(top, bottom)`
    (`ui/home/FeedListDragAndDrop.kt`), then
    `.listRowSurface(background, kind, interactionSource, decoration)` — `kind`
    is a `ListRowKind` (`NavItem` for feed/folder/tag rows, `ListItem` for
    article rows) that only matters on Android; see "Platform-native list
    rows" below for what each `expect`/`actual` does with it. On desktop this
    is still the row's standard `listRowHorizontalMargin()`/
    `LIST_ROW_VERTICAL_MARGIN` outer margin, `MaterialTheme.shapes.small`
    clip, `background`, an optional `decoration` (e.g. a drop-target border),
    then the shared `interactionSource`'s flat press feedback via
    `Modifier.indication` — then the row's own inner content padding.
    `insertionMarkers` must sit *before* `listRowSurface`: it paints into the
    margin `listRowSurface`'s leading `padding` reserves, which applying it
    afterwards would inset it away from, and whose `decoration` slot is
    clipped to the rounded rect
    regardless.
  - For `ArticleRow`, the `.heightIn(min = rowHeight)` call must stay *after*
    the inner content padding (see Article card style below).

  **The space between two rows is expressed in two chosen values —
  `LIST_ROW_GUIDE_THICKNESS` (2dp) and `LIST_ROW_GUIDE_CLEARANCE` (1dp) — from
  which `LIST_ROW_VERTICAL_MARGIN` is *derived*, not chosen:**

  ```kotlin
  LIST_ROW_VERTICAL_MARGIN = LIST_ROW_GUIDE_CLEARANCE + LIST_ROW_GUIDE_THICKNESS / 2f  // 2dp
  ```

  It is exactly what one row has to give up to hold its half of the guide line
  plus its clearance from it, so changing either chosen value carries the margin
  with it. (Declaration order matters: Kotlin initializes a file's top-level
  properties in order, so the derived one must come last or it silently reads
  0dp.) Three things follow at once, so change any of them only deliberately:

  - the **visible gap** between two rows is twice the margin (4dp), stacked as
    clearance + guide + clearance; with no guide drawn, all of it is pane color
    between the two highlights;
  - the **hit boundary** is that gap's midpoint — which is also the guide line's
    centre — because each row's `clickable` covers its own band *including* its
    own margin, so a click anywhere in the gap (clearance or guide) selects the
    **nearer** row and no strip ever selects nothing;
  - the **drag insertion marker** is half the guide thickness per side, so the
    two rows touching a boundary together make one 2dp line centred on the very
    boundary the click resolves against, while each keeps its highlight one
    clearance clear of it.

  `insertionMarkers` therefore takes its thickness from
  `LIST_ROW_GUIDE_THICKNESS` rather than carrying its own, paints into the
  *outer* part of the margin (the clearance is the inner part), and draws with
  `drawWithContent` (after the content) so nothing the row paints can hide it.
  Both rows touching a boundary paint their own side, which makes the line a
  literal picture of where a click will go: its upper half selects the row above,
  its lower half the row below. Note it deliberately does **not** fill the gap —
  a marker flush against both highlights is what the clearance exists to prevent.

  There is no always-visible rule between rows: the guide line appears only
  while a drag is looking for a drop position. Row separation at rest is the
  selection highlight and the gap, per the bullets above.

  Clicking *precisely* on a highlight's edge still tends to select the
  neighbour. That is macOS's own behaviour and shrinking the margin does not fix
  it (it was tried down to zero) — see
  [known-issues.md](../../../docs/known-issues.md) for the measurements and
  everything ruled out, rather than re-investigating it.

## Scroll indicators

`platform/PlatformScrollbar.kt`'s `VerticalScrollbarIfNeeded` (`ScrollState` and `LazyListState`
overloads) is called from three sites — `ArticleListPane`, `FeedListPane`, `SetupScreen` — always as
a direct child of a `Box`, always as a **sibling** of the scrollable element rather than wrapping it.
(`ArticleListPane`'s call site only composes once `articles` is non-empty; `FeedListPane`'s and
`SetupScreen`'s are unconditional.) None of the three branch per platform; the `expect`/`actual` pair
does that instead:

- **Desktop**: a permanent, draggable `androidx.compose.foundation.VerticalScrollbar`
  (`PlatformScrollbar.desktop.kt`), themed via `LocalScrollbarStyle` to `onSurface` alpha 0.12 idle /
  0.5 hover.
- **Android**: a non-interactive fading overlay (`PlatformScrollbar.android.kt`) — opaque while the
  list is scrolling, faded out ~800ms after it stops. This is the same `SCROLLBARS_INSIDE_OVERLAY`
  idiom Android's own View-based lists use, not a port of desktop's draggable thumb; Compose's
  `LazyColumn`/`Modifier.verticalScroll` draw no scrollbar of their own, so without this Android has
  no scroll-position cue at all. Thumb geometry comes from
  `androidx.compose.foundation.ScrollIndicatorState` (`ScrollableState.scrollIndicatorState`),
  reduced to fractions by the pure `scrollIndicatorLengthFraction`/`scrollIndicatorStartFraction` in
  `platform/ScrollIndicatorGeometry.kt` — split into two primitive-returning functions rather than
  one data-class-returning one, so the draw phase allocates nothing per frame. That state is itself
  an estimate for a `LazyListState` (derived from the average size of the currently visible items),
  so a list with unevenly sized rows makes the thumb visibly breathe a little during a scroll —
  accepted, since this is a non-interactive indicator rather than a precise position (see
  `FeedListPane`'s own mixed row heights in `docs/app-architecture.md`).

Three rules the Android `actual` must keep, all there to avoid disturbing the article list's own
`LazyColumn` item-reuse crash history (see known-issues.md) and `FeedListPane`'s reorder-drag host:

1. **No pointer input on the indicator itself.** It is a plain `Spacer` painted with
   `Modifier.drawBehind` — no `pointerInput`, no click/drag modifier of any kind — so it never enters
   hit testing and can never intercept a press meant for content or a drag handle beneath it. This is
   *why* the sibling-not-child placement above is safe for `FeedListPane`'s reorder-drag host: an
   ancestor is always in a hit-tested descendant's path, so a scrollbar nested *inside* the drag host
   would risk turning a thumb press into a feed drag — a non-interactive sibling with no pointer input
   cannot, but the placement is kept anyway so desktop's draggable scrollbar stays safe too.
2. **Never read scroll state in composition.** `scrollIndicatorState`, `layoutInfo`,
   `isScrollInProgress` etc. are read only inside `snapshotFlow` or the `drawBehind` draw phase, never
   as a plain composable property read (and never through `derivedStateOf`, which would recompose the
   pane on every scrolled pixel). A scroll must never recompose the pane hosting the indicator.
3. **One node, and it's a sibling, not a list item.** The indicator adds exactly one `LayoutNode` per
   pane, outside the `LazyColumn`/`verticalScroll` content entirely — never inside `items {}`. See
   "Gaps and node count" above for why item-level node count is sensitive here.

The track clears a `LazyColumn`'s own `contentPadding` (e.g. the navigation-bar inset
`ArticleListPane`/`FeedListPane` apply as `afterContentPadding`) via `layoutInfo.beforeContentPadding`
/ `afterContentPadding` directly — never by reading `WindowInsets.safeDrawing` in the `actual` itself.
A sibling `Box`'s own `Modifier.windowInsetsPadding` never consumes inset on this indicator's behalf,
so reading the raw inset there would shrink the track even where the list isn't actually padded by it
(`FeedListPane`'s list has no bottom content padding at all).

This inset handling is specific to the `LazyListState` overload. The `ScrollState` overload passes
a hardcoded zero inset on both ends, relying on its sole caller (`SetupScreen`) already wrapping
itself in `safeDrawingPadding()`. `VerticalScrollbarIfNeeded` does not clear insets on a caller's
behalf in general — a new `ScrollState`-based screen that isn't already inset-padded would need to
either wrap itself the same way `SetupScreen` does, or thread its own inset into a `ScrollState`
overload change, before this indicator could be trusted to stay off the navigation bar there too.

The article reader's own scrollbar is whatever the native WebView draws — see
`app-architecture.md`'s "Article Reader (native WebView)" for why no `::-webkit-scrollbar` (or
`scrollbar-width`/`scrollbar-color`) rule belongs in its CSS. Android is the one exception: its
`WebView` draws that scrollbar outside the rendering engine, so no CSS (including `color-scheme`)
reaches it, and `setNativeWebViewScrollbarColor` (`platform/NativeWebViewScrollbar.kt`) sets its
thumb color natively to `MaterialTheme.colorScheme.outline` — the same role the article list's own
indicator above uses — so the two read the same color instead of drifting apart.

## Platform-native list rows

`listRowSurface` (see above) is `expect`/`actual` and takes a `ListRowKind` — `NavItem` for
feed/folder/tag rows, `ListItem` for article rows — because the two platforms don't just differ in
color/shape here, they follow genuinely different native row idioms. The vertical inset
(`LIST_ROW_VERTICAL_MARGIN`) is the same for both `kind`s on both platforms (see the Divider policy
section above for why it must stay put). The horizontal inset (`listRowHorizontalMargin()`) is the
same for both `kind`s on a given platform, but differs *between* platforms — `8dp` on desktop,
`12dp` on Android (M3's own `NavigationDrawerItemDefaults.ItemPadding`) — while still keeping both
`kind`s equal to each other: the two panes sit side by side at `PaneLayout.Triple`, so a row that
used a different inset than its neighbor kind would read as two unrelated designs rather than two
levels of one hierarchy. The corner treatment, via `listRowShape(kind)` (its own `expect`/`actual`,
also used by `listRowOutline` so a drop-target border or keyboard-focus ring always traces the
exact shape the row itself is clipped to — see below), differs by `kind` on Android and by more
than `kind` alone:

- **Desktop**: one look regardless of `kind` — the inset, rounded-rectangle highlight described
  throughout the Divider policy section above (`MaterialTheme.shapes.small`). Desktop has no
  equivalent split between "nav item" and "content list item" chrome, so the desktop `actual`
  ignores `kind` entirely.
- **Android**: `ListItem` (article rows) always clips to `MaterialTheme.shapes.large` — a card-like
  rounded rectangle, rather than M3's plain (unclipped, full-bleed) `ListItem`. `NavItem`
  (feed/folder/tag rows) shares that *same* `shapes.large` shape while rendered as
  `PaneLayout.Triple`'s permanent sidebar pane (`LocalFeedListInDrawer` false there) — the feed
  list and article list sit side by side then, so one shared shape reads as one design rather than
  two unrelated ones, the same reasoning the shared horizontal inset above already follows. Only
  while `NavItem` is actually rendered as feed-list navigation-drawer content
  (`LocalFeedListInDrawer` true — `FeedListPane` provides it from its own `onSelectionAdvance`
  nullness) does it clip to a full pill (`CircleShape`) instead, matching M3's own
  `NavigationDrawerItem`: a drawer overlay is never on screen at the same time as the pane it
  replaces, so it has no need to visually match a sibling pane the way `Triple`'s two simultaneous
  panes do. Article rows are never a drag target, so nothing depends on the vertical spacing there
  the way `NavItem`'s does, but the horizontal inset is shared with `NavItem` regardless (see
  above).

**When adding a new list row**, decide which `ListRowKind` it is by asking the same question M3
asks: does this row represent a navigation/filter target (a feed, folder, tag — something you tap to
change what's showing), or a content item in a list (an article — something you tap to open)? Pass
`kind` explicitly; it has no default (see `listRowSurface`'s own KDoc for why — a forgotten `kind`
should be a compile error, not a silently wrong Android row style).

`selectionBackground`/`selectionContentColorOrNull` (`ui/home/ListRowSelection.kt`) resolve their actual
colors from `rowSelectionColors()` (`ui/home/ListRowChrome.kt`'s `expect`/`actual`,
`RowSelectionColors`) — the shared logic in `ListRowSelection.kt` only handles the `LocalRowSelectionVisible`
gate, the `RowSelectionTone` fan-out (a feed rendered once under its folder and again under every
expanded tag; the non-primary instances get a faint tint of `RowSelectionColors.selectedBackground`
at `SECONDARY_SELECTION_ALPHA`), and deriving a non-focused row's actual color from
`RowSelectionColors.paneFocus`, a `PaneFocusIndication` (`Dim` or `Ring`) that names *how* this
platform shows pane focus rather than each platform repeating its own copy of the derivation logic.
The palette itself is per-platform:

- **Desktop**: `primary`/`onPrimary` at `RowSelectionColors.selectedBackground`/`selectedContent`,
  with `paneFocus = PaneFocusIndication.Dim(0.4f)` — a selected row in the pane that does *not*
  hold keyboard focus dims to that alpha, with no content-color override (the dimmed background
  still has enough contrast with each element's own default color). The focused/unfocused split
  itself is "which pane will keyboard input land in", a concept a pointer-and-keyboard platform has
  and a touch one doesn't.
- **Android**: `secondaryContainer`/`onSecondaryContainer` at the same two properties, the same
  regardless of pane focus — M3's own `NavigationDrawerItem` tokens don't recolor on focus either
  (`ActiveFocusLabelTextColor` equals `ActiveLabelTextColor`). An Android tablet can have a physical
  keyboard attached, though, so pane focus still exists there and still needs to be shown somewhere:
  it's carried by `paneFocus = PaneFocusIndication.Ring(secondary)` instead — a `secondary` outline
  drawn by `listRowOutline` (`ui/home/ListRowSelection.kt`, shared logic; see below) around the selected
  row in whichever pane holds keyboard focus, M3's own `FocusIndicatorColor` concept (a token that
  ships with no Compose implementation, so Android's `actual` supplies its own).

`PaneFocusIndication`'s two cases are mutually exclusive by construction — a platform picks exactly
one — which is why it is a sealed type rather than a `RowSelectionColors` carrying both a nullable
dim alpha and a nullable ring color, each platform leaving the other's field unused.

`listRowOutline` (`ui/home/ListRowSelection.kt`, two overloads mirroring `selectionBackground`'s
boolean/`RowSelectionTone` split) draws a row's outline decoration: a drop-target border when the row
is an active drop target, otherwise — gated on `LocalKeyboardEngaged` (below) — the keyboard-focus
ring above, for whichever selected row is `focused`. A drop target always wins over the focus ring;
only the one actual `RowSelectionTone.PRIMARY` instance of a selected feed is ever eligible for a
focus ring, never a `SECONDARY` echo. `LocalKeyboardEngaged`, a `CompositionLocal` `HomeScreen`
latches `true` on the first hardware `KeyDown` `homeKeyboardShortcuts` observes (`ui/home/
KeyboardNav.kt`'s `onKeyboardEngaged` parameter) and never resets, gates the ring the same way the
web's `:focus-visible` gates its own outline: a touch-only session (no keyboard ever attached, or
one attached but never used) should never show a focus indicator meant for keyboard navigation.

`LocalRowSelectionVisible`, a `CompositionLocal` `HomeScreen` sets to `false` at `PaneLayout.Single`
(see "Adaptive pane layout & touch affordances" above): on a phone-width screen, tapping a row
navigates *away* from it (drills into the article list or the article detail), so a lingering
highlight there would mark a row the user can no longer see, unlike at `Dual`/`Triple` where the
selected row's pane stays on screen alongside whichever pane it opened. This gate is
desktop-and-Android shared logic (desktop is unaffected — it never resolves `Single`), not a
per-platform `actual`.

## Sticky section headers in scrollable lists

**Desktop only** — see the note at the end of this section.

A scrollable list whose content is split into distinct, named sections (e.g.
`FeedListPane`'s "フォルダー" and "タグ" groups) pins each section's header to
the top of the scrollable area while scrolling through that section, handing
off to the next section's header once it reaches the top — the same
interaction VSCode's Explorer sidebar uses for stacked sections ("Outline",
"Timeline", etc.). Use `LazyListScope.stickyHeader(key, contentType, content)`
(stable in this project's Compose Multiplatform version, no `@OptIn` needed)
rather than a plain `item(...)` for any such header, following
`FeedListPane`'s "フォルダー"/"タグ" headers as the reference implementation:

- Paint the header's own background with the *same* tonal-role token the pane
  itself uses (e.g. `surfaceContainerLow` for `FeedListPane`, per "Pane
  structure & tonal roles" above), placed between `Modifier.fillMaxWidth()`
  and the row's `Modifier.padding(...)` so it fills edge-to-edge. A
  `stickyHeader` draws above content scrolling beneath it but has no opacity
  of its own — without this, rows scrolling underneath would show through.
- No hairline border, divider, or drop shadow on the header itself — per the
  Divider policy above, a fixed row meeting a scroll area needs no divider
  ("both sides share the same tone… spacing alone is enough"), and a pinned
  header is that same relationship, just achieved by pinning instead of
  static layout. A shadow would also reintroduce the M3 tonal-elevation look
  this app avoids everywhere else.
- A semantic divider between two sections (e.g. `FeedListPane`'s
  `"tags-divider"`) stays a plain, unpinned `item(...)` — do not fold it into
  either section's sticky header. The header's own opaque background already
  separates it from content scrolling beneath; baking a divider into the
  header would show it permanently, even at rest with both sections fully
  visible — exactly the "fixed row/scroll boundary" case the Divider policy
  says needs none.
- This does not change how a list's rows are hit-tested for drag-and-drop
  (`FeedListDragController`/`FeedListRowKeys.kt`'s `resolveHitBand`):
  `LazyListState.layoutInfo.visibleItemsInfo` keeps every item — sticky or
  not — in ascending index order, so a pinned header's band is always
  resolved before any row hidden behind it, with no extra code needed.

**Desktop only.** `FeedListPane`'s sticky "フォルダー"/"タグ" headers keep this
behavior at every `PaneLayout` (see "Adaptive pane layout & touch
affordances" below) — narrowing the window doesn't change how that list
scrolls, only how many *other* panes are visible alongside it. iOS is still
only planned (see `external-spec.md` §2); defer whether/how sticky section
headers apply there until that platform's own layout is designed, the same
way `app-architecture.md` defers the Android icon-set question.

## Article card style

`ArticleRow` in
[ArticleRowComponents.kt](../../../composeApp/src/commonMain/kotlin/works/merc/keryx/app/ui/home/ArticleRowComponents.kt):

- Row height and favicon size are computed once per pane (not per row) via
  `rememberArticleRowMetrics()`, from typography `lineHeight`s and density/fontScale
  only — never from per-article content (title length, starred state, etc.). This
  avoids a past bug where `Modifier.height(IntrinsicSize.Min)` + `fillMaxHeight(fraction)`
  produced a few px of row-to-row jitter, because Compose's intrinsic-measurement pass
  gives the weighted title/metadata `Column` a different width share than the real
  measurement pass. Do not reintroduce `IntrinsicSize.Min`/`fillMaxHeight`/`aspectRatio`
  for this row.
- Layout, left to right: unread dot (8dp) → favicon (a Coil `AsyncImage` using
  `ContentScale.Crop` and a `primaryContainer` background chip behind it so
  transparent-background favicons stay visible against the dark theme, falling back to
  `Icons.Filled.Public` on load failure, or a same-size `Spacer` placeholder when there is
  no favicon URL yet — **not** a wrapping `Box`, see "Gaps and node count" below) → a
  column with the title and metadata.
- Title uses `minLines = 2, maxLines = 2` (matching the height computed by
  `rememberArticleRowMetrics()`); `FontWeight.Bold` + `onSurface` when unread, normal
  weight + `onSurfaceVariant` when read.
- Metadata line uses `labelSmall` + `onSurfaceVariant.copy(alpha = 0.7f)`, laid out per the
  "Metadata lines" rule below: the feed name carries `Modifier.weight(1f)` (filling, so the
  timestamp is pinned to the trailing edge and dates line up down the list), then the
  timestamp with an 8.dp leading `Modifier.padding` (not a `Spacer` — see "Gaps and node
  count" below).
- No divider between rows (see Divider policy above).
- Favicon loading goes through Coil3's `AsyncImage`; the `ImageLoader` is
  configured once at startup via `configureImageLoader(...)` in
  [ImageLoaderSetup.kt](../../../composeApp/src/commonMain/kotlin/works/merc/keryx/app/di/ImageLoaderSetup.kt)
  (called from [main.kt](../../../composeApp/src/desktopMain/kotlin/works/merc/keryx/app/main.kt)):
  network fetch via the app's existing `HttpClient`, SVG decoding support,
  and an on-disk cache under `AppDirs.cacheDir()`.

## Gaps and node count

`ArticleRow` sits inside the article list's `LazyColumn`, close to a known
Compose reuse-pool crash threshold that is sensitive to how many `LayoutNode`s
each row has (see [known-issues.md](../../../docs/known-issues.md)). A `Spacer`
is its own composable — its own `LayoutNode` — so a fixed gap between two
elements in this row is a leading/trailing `Modifier.padding` on one of the
elements themselves, never a `Spacer`, wherever a `padding` addition can
reproduce the same visual gap. `Modifier.padding` attaches to the existing
element's `LayoutNode` rather than creating a new one, so this costs nothing
visually while keeping the row's node count down. Do not reintroduce a
`Spacer` here (or in any other `LazyColumn` row) for a plain fixed gap.
The same reasoning keeps the row's Android swipe (`ui/home/ArticleRowSwipe.kt`)
to modifiers on its own node instead of wrapping it in `SwipeToDismissBox`.

This is a workaround for the crash above, not a general style preference — once the upstream
fix lands and the mitigation in `ArticleRow` is reverted (see known-issues.md's re-check
procedure), delete this section and go back to using `Spacer` normally in `LazyColumn` rows.

## Metadata lines

An `A · B` metadata line (feed name · timestamp, author · timestamp) must be a `Row` of
**two** `Text`s — never one joined string. `Row` measures its unweighted children first, so
putting `Modifier.weight(1f)` on the **leading** half only (plus `maxLines = 1` +
`TextOverflow.Ellipsis`) guarantees the trailing half is laid out at its full intrinsic width
and only the leading half ellipsizes. Joining them into one `Text` makes both share a single
ellipsis budget, and a long leading value truncates the trailing one away completely — the
timestamp simply stops being rendered.

Whether the trailing half is pinned to the edge or stays inline is the `fill` flag:

| Context | Weight | Result |
| --- | --- | --- |
| List rows ([ArticleRowComponents.kt](../../../composeApp/src/commonMain/kotlin/works/merc/keryx/app/ui/home/ArticleRowComponents.kt), `ArticleRow`) | `weight(1f)` (fill) | Timestamp pinned to the trailing edge, so dates align down the list |
| Detail header ([ArticleWebViewHtml.kt](../../../shared/src/commonMain/kotlin/works/merc/keryx/app/presentation/article/ArticleWebViewHtml.kt), `.article-meta`) | n/a (flowing HTML) | Timestamp stays inline right after the leading value |

The detail header is rendered as flowing HTML text inside the article reader's own WebView
(`.article-meta` in [ArticleWebViewHtml.kt](../../../shared/src/commonMain/kotlin/works/merc/keryx/app/presentation/article/ArticleWebViewHtml.kt)),
not as a Compose `Row` like the list row above — see "Popup vs. Dialog" below for why nothing in
this pane is drawn by Compose. That `div` deliberately has no `white-space`/`text-overflow`/`overflow`
rules — it wraps instead of clipping, so the timestamp is never lost there. Do not add single-line
clamping CSS to it.

When the leading half is optional, the separator travels with the **trailing** `Text`
(`" · $timestamp"`), so it can never dangle after an ellipsized or absent leading value.

## Compose fallback article reader (no native web view)

`ui/article/ArticleContentView.kt` + `ArticleBlockViews.kt` (the reader used where no native web
view can be created — see "Article Reader (native WebView)" in `app-architecture.md`) is the one
place in `ui/article/` where reaching for `MaterialTheme.typography` is *wrong*. This reader is
reconstructing a browser's rendering of the article — not this app's own UI chrome — so its type
scale and block margins are plain functions of the article document's own UA-default sizing
(`ArticleTextStyles.kt`: heading ratios and block margins as multiples of the document's own base
size, converted through `sp` so they scale with the font-size setting the same way the WebView's
`font-size: N%` does), not this app's `bodyMedium`/`headlineSmall`/etc. scale. Basing a heading or
body style on `MaterialTheme.typography` here would leave the fallback's text visibly smaller (M3's
14sp default vs. the WebView's 16px) and its heading ratios wrong relative to the *article*, even
though it would look perfectly normal by this app's own UI conventions elsewhere.

A handful of decorations are the deliberate exception — kept as this app's own choice rather than
reverted to a browser's plainer UA default: the blockquote's vertical bar, the code block's tinted
background, and the table's row rule. The table's column widths, by contrast, are measured from
content via a custom `Layout` rather than fixed, so a narrow or wide column doesn't waste space or
clip — see that composable's own KDoc before changing its cell/row index math.

A feed's own `style=""` attribute is honored (color, size, weight, decoration, `text-align`,
monospace `font-family` — `ui/article/InlineCss.kt`), merged over a tag's own UA-default decoration
the way an inline style outranks a plain element selector in a real CSS cascade. This includes a
feed's own color winning even against the app's dark theme — see `InlineStyle`'s KDoc for why that
is the faithful behavior, not a bug to "fix" by forcing every span through the theme's own colors.

## Actions with more than one route

**One action, one implementation** (`.claude/CLAUDE.md` constraint #10): an action with more than
one route (toolbar button, menu bar, context menu, keyboard shortcut, gesture, accessibility action,
tray) or more than one UI (Compose, SwiftUI) gets its effect, its enabled/disabled condition and its
feedback from a single shared piece of code that every route calls. A route only collects its input
(which item) and calls it. That is how `docs/external-spec.md`'s "Actions with more than one route"
(§9) — the same effect, enablement and feedback whichever route runs it — stays true. Where each
part lives, with the current examples, is `docs/app-architecture.md`'s "One implementation per
action". In practice:

- Give an action set **one order on every route**: the menu bar, the context menu and the toolbar
  list the same actions in the same sequence. For an article: star, read/unread, open in browser,
  copy URL, share (Android only). The two menus also split it into the same two groups with a
  separator (star, read/unread │ open in browser, copy URL, share); the toolbar is a single
  `ToolbarIconGroup` cluster, so it has no divider and shares only the order. The most-used action
  comes first; related actions sit together (copy and share both hand the URL to something else).
  Adding or moving an item on one route means changing every route.
- **An article row's swipe** (iOS, macOS, touch-primary Android) is one more route to two of those
  actions, with the same edges on every platform: read/unread from the leading edge, star/unstar from
  the trailing one. Which action an edge shows and what it does come from `:shared`
  (`ArticleSwipeActions.kt`, `HomeViewModel.performSwipeAction`); a UI only presents it. Folders,
  feeds and tags swipe only on iOS (a Mac source list and an Android drawer have no row swipe).
- Route every entry point through **one shared handler** rather than re-implementing the effect
  (and forgetting the feedback) at each call site. Example: what one "copy article URL" does is
  decided by the shared `articleUrlCopyPlan` (`:shared`, used by both UIs); in Compose every route —
  the reader's button included — calls `ArticleUrlCopier.copy` (`ui/home/ArticleUrlCopier.kt`),
  which carries that plan out: it writes the clipboard when the URL is usable, flashes the reader's
  copy button ✓ only when the copied article is the one the reader displays, and shows the "URL
  copied" snackbar only when the plan's `confirmInApp` asks for it (Android below API 33). The reader
  only watches the pulse. (SwiftUI: iOS shows a transient toast on every copy; macOS shows the ✓ and
  announces, via VoiceOver, a copy of an article the reader does not show.) Keep feedback in the shared handler
  rather than in one pane, or it goes missing whenever that pane isn't composed.
- **A decision both UIs need goes in `:shared` `presentation/`, and Swift calls it** — a pure
  function or a ViewModel method — rather than being re-derived in Compose and again in SwiftUI.
  Examples: "Sync now"'s `ManualSync.canSyncNow`/`syncNow`, and the menu's enabled/checked flags
  from `computeMenuUiState` (the desktop menu bar and SwiftUI's `Commands` read the same
  `MenuUiState`). Only the platform-side execution (clipboard, snackbar, window) stays per UI, as
  one handler per UI.
- A context-menu item that shows a shortcut hint (`NativeMenuShortcut`) is promising the user it is
  the same command as that shortcut — check the two really share a handler.
- A toggle item's label must match what its shortcut would do **right now**. Example: right-clicking
  an unread article row selects it and so marks it read, which means ⌘/Ctrl+Shift+U would now mark it
  *unread* — so the row's menu must say "Mark as unread", not the "Mark as read" the pre-click
  snapshot suggests (`articleRowMenuEntries`). Have the item request the explicit state its label
  promises (`HomeViewModel.setRead`/`setStarred`) rather than a blind toggle.
- **A bare-key accelerator is attached only while its key route is live — detach it, don't disable
  the item.** A menu item's enablement follows the selection, like the matching context-menu item;
  a key that only works in one pane (Feed ▸ Rename's F2/Return, Delete's Delete — they act only
  while the feed list has keyboard focus and no text field does) is shown and bound beside the item
  only while pressing it would run it. Read the same predicate the key handler reads
  (`feedListItemKeysActive` → `MenuUiState.renameOrDeleteShortcutActive` → `shortcut = null` in
  `AppMenuTree.kt`; SwiftUI's `.keyboardShortcut(… ? … : nil)`), and have the key handler leave the
  key unconsumed (`null` handler) whenever it doesn't hold. Disabling the item instead would make it
  unclickable for a reason unrelated to clicking; leaving the accelerator attached would let a
  native menu fire it from another pane or from inside a text field.
- **Adding a route to an existing action means calling its existing handler/predicate.** If there
  isn't a shared one yet — the logic still lives inside one route — extract it first, move the
  existing routes onto it, then add the new route. Never copy the logic of the route you started
  from.
- When adding or changing a route, compare it against every existing route for the same action,
  not just the one it was copied from.

## Context menus

Right-click menus use a real OS-native menu, not Material3's
`DropdownMenu`/`DropdownMenuItem` — a Compose-drawn popup never actually looks
native no matter how it's styled. Attach
[`Modifier.nativeContextMenu`](../../../composeApp/src/commonMain/kotlin/works/merc/keryx/app/platform/NativeMenu.kt)
(`platform/NativeMenu.kt`, desktop `actual` in `NativeMenu.desktop.kt`) to the
row or pane the menu belongs to:

```kotlin
Modifier.nativeContextMenu(
    items = {
        listOf(
            NativeMenuItem(someActionLabel) { onSomeAction() },
            NativeCheckMenuItem(tagLabel, checked = isAttached) { onToggleTag() },
            NativeSubMenu(moveLabel, items = folders.map { NativeCheckMenuItem(...) { ... } }),
            NativeMenuSeparator,
            NativeMenuItem(destructiveActionLabel) { onDestructiveAction() },
        )
    },
    onOpen = { if (!selected) onClick() },
)
```

- Entry types: `NativeMenuItem` (plain action, optionally `enabled = false` to
  gray it out rather than omit it), `NativeCheckMenuItem` (action with an
  on/off state), `NativeSubMenu` (nested), and `NativeMenuSeparator` (a plain
  `data object`, no parameters — a visual divider between groups). Use
  `NativeCheckMenuItem` for anything the user toggles — never mark the state in
  the label text yourself; the platform draws its own checkmark. Order and
  group a row's menu to match the equivalent app-menu-bar section when one
  exists (see `AppMenuTree.kt`'s Feed menu), separators included, so the two
  surfaces read as the same menu.
- `onOpen` fires just before the menu shows; call sites typically use it to
  select the right-clicked row. `items` is read immediately after it, **before
  any recomposition**, so the row's captured state is still the pre-`onOpen`
  snapshot: labels must describe the state *after* `onOpen`'s side effects
  (selecting an article marks it read — see `ArticleRow`'s `selectedByOpen`).
  Select only when not already selected, so a right-click never re-applies a
  side effect the user just undid. On Android, `onOpen` is intentionally ignored:
  a long-press only opens the menu and never selects the row. Keep any side
  effects inside `onOpen` desktop-only (e.g. row selection), not required for
  the action to work on Android. An **empty** `items` list shows no menu and
  makes `onOpen` the only effect on desktop — that's how a pane background
  moves focus on right-click without selecting anything. On Android, an empty
  `items` list also shows no menu and simply consumes the long-press gesture.
- The menu's **shape** (the kind of each entry, plus each submenu's child
  count) is expected to be stable per call site across ordinary
  recompositions. It may still change when the underlying data does (a folder
  is added), which rebuilds the native widgets; labels and checked states are
  re-synced on every right-click without a rebuild.
- **A click performs exactly what the open menu displayed.** `items` is read
  once per right-click (after `onOpen`), and a click resolves against that
  shown list (`LazyNativePopup`'s `shownEntries`), never against what the call
  site would build by the time the user clicks — the row may have recomposed
  in between (`onOpen`'s own side effects, a sync reordering folders/tags).
  So the action captured in each entry must be the one its label and
  checkmark promise; don't write an `onClick` that re-reads live state to
  decide what to do.
- Do not reach for `androidx.compose.material3.DropdownMenu` for this kind of
  menu going forward.
- **A `clickable` nested inside a row that also carries `nativeContextMenu`
  (a tag row's color dot, a folder/tag row's expand chevron) never fires from
  a long press on Android** — once the long press is confirmed, the Android
  `actual` claims the rest of the gesture on `PointerEventPass.Initial`
  (ancestor to descendant), which reaches the nested `clickable` before its
  own `Main`-pass tap recognition does, so releasing the finger over it does
  not also fire its `onClick`. Long-pressing anywhere on the row — including
  on top of an embedded control — is meant to open only that row's menu. If a
  control reachable only through such an embedded element needs a long-press
  equivalent, expose it as a menu item instead (`TagRow`'s "Change color",
  which reaches the same color popover the dot itself opens, is the reference
  implementation) — don't try to give the embedded control its own long-press
  handling.

### Backends

The desktop `actual` has two, chosen by platform in `defaultPopupHandle` — see
the Look & Feel section below. macOS uses `java.awt.PopupMenu` (`AwtPopupHandle`),
which AWT maps onto a genuine `NSMenu`. Windows and Linux use
`javax.swing.JPopupMenu` (`SwingPopupHandle`), for unrelated reasons: on Linux
AWT's `PopupMenu` is a heavyweight XAWT widget that ignores the Swing Look & Feel
entirely and keeps a Motif-era appearance no matter how the app is themed, and on
Windows the JDK's menu peer ignores display scaling, so above 100% it opens away
from the cursor and paints its labels on top of each other (see "Native context menus"
in `docs/app-architecture.md`).
Swing popups are forced heavyweight (`isLightWeightPopupEnabled = false`) so
they get their own window and paint *above* the article reader's native WebView
rather than behind it.

### Selected text

A `SelectionContainer`'s own right-click menu (Copy) is built by Compose
Foundation, not by this app, and its default is a Compose-drawn popup — the
exact thing the rule above rejects. Wrap such a container in
`NativeTextSelectionContextMenu` (`platform/NativeMenu.kt`) so the menu is drawn
with the same native widgets instead; `ArticleContentView` is the reference call
site. Only the widget is swapped — the items, the right-click detection
(including macOS's select-the-word-under-the-cursor behavior) and when the menu
opens stay Compose's, so it adds no gesture handling that could compete with the
selection drag. It is the identical widget to a row menu's on every platform:
the desktop `actual` plugs its own `ContextMenuRepresentation` into Compose
rather than using Compose's ready-made `JPopupTextMenu` (which is hard-typed to
a `javax.swing.JPopupMenu`), so the backend comes from the same
`defaultPopupHandle` every row menu uses — `AwtPopupHandle` on macOS,
`SwingPopupHandle` elsewhere.

## Swing Look & Feel (the non-Compose surfaces)

A few surfaces are drawn by Swing, not Compose: the application menu bar
(Compose's `MenuBar` is a real `JMenuBar` underneath), context menus, and the
dialog button row. Which Look & Feel they get is decided once in
[`ui/theme/DesktopLookAndFeel.kt`](../../../composeApp/src/desktopMain/kotlin/works/merc/keryx/app/ui/theme/DesktopLookAndFeel.kt):

- **macOS / Windows** — the system L&F (`UIManager.getSystemLookAndFeelClassName()`).
  Aqua and the Windows L&F already render these natively.
- **Linux** — FlatLaf, tinted to this app's own theme. The system L&F there is
  Java's GTK2-era emulation, which looks dated next to a modern GTK/Qt desktop.

Two FlatLaf keys carry the whole tint: `@accentColor` (from `keryxAccentColor`)
and `@background` (from `keryxSurfaceColor`). FlatLaf derives the rest —
menu-item selection, checkmarks, focus rings, the default button, menu bar and
popup backgrounds and their borders. **Don't add per-widget color overrides**;
adjust the two source colors in `KeryxTheme.kt` instead. Corner radii are
deliberately not overridden either — FlatLaf's `Button.arc = 6` already matches
`platformShapes.small`.

Light/dark follows the in-app theme at runtime (an effect in `main.kt` calls
`updateLookAndFeel`, which re-runs setup and `FlatLaf.updateUI()`), so a theme
change applies without a restart. Anything platform-conditional here keys off
`platform/DesktopOs.kt`'s `isMacOs`/`isLinux` — don't re-derive `os.name`.

## Text input dialogs

`TextPromptDialog` in
[TextPromptDialog.kt](../../../composeApp/src/commonMain/kotlin/works/merc/keryx/app/ui/home/TextPromptDialog.kt)
(shared by the add/edit tag and rename feed dialogs) and the add-feed dialog in
[AddFeedDialog.kt](../../../composeApp/src/commonMain/kotlin/works/merc/keryx/app/ui/home/AddFeedDialog.kt)
follow this pattern for single-field dialogs. **The field itself is
[`KeryxTextField`](../../../composeApp/src/commonMain/kotlin/works/merc/keryx/app/ui/common/KeryxTextField.kt),
not M3's `OutlinedTextField`** — an `expect`/`actual` drop-in (desktop `actual`:
`KeryxTextField.desktop.kt`) that renders a flat, thin-bordered native-feel field
(hairline `outlineVariant` border, `shapes.small`, border → `primary` on focus /
`error` when `isError`) instead of M3's tall outlined box with a floating label.
The Android `actual` goes back to M3's own `OutlinedTextField`/`TextField` (Material
is the desirable look there — see the `KeryxTextField` bullet under "Native-feel
restyle" below for the full "why fight the platform" reasoning). Don't reach
for `OutlinedTextField`/`TextField`/`BasicTextField` directly at a call site — use
`KeryxTextField`. Its `modifier` param lands on the inner text field, so a
`focusRequester` / `onFocusChanged { it.isFocused }` on it behaves as it did on
`OutlinedTextField`.

- **Validation**: a `blockingError: (String) -> String?` callback returns a
  message that blocks confirm (e.g. duplicate tag name); a separate
  `infoHint: (String) -> String?` returns a non-blocking hint (e.g. "leaving
  this blank resets to the default title"). Either feeds `isError` /
  `supportingText` on `KeryxTextField`; both return `null` when there's
  nothing to show.
- **Blank input**: blocked by default; pass `allowBlank = true` when an empty
  value is meaningful (e.g. "reset to default") rather than invalid.
- **Confirm**: also triggerable via IME Done —
  `KeyboardOptions(imeAction = ImeAction.Done)` +
  `KeyboardActions(onDone = { submit() })` — and the confirm button is
  `enabled = false` while validation fails.
- **Autofocus**: a `FocusRequester` + `LaunchedEffect(Unit) { focusRequester.requestFocus() }`
  focuses the field as soon as the dialog appears.
- **Placeholder contrast**: handled inside `KeryxTextField` (placeholder drawn at
  `onSurfaceVariant.copy(alpha = 0.6f)`) — call sites no longer pass a
  `colors = OutlinedTextFieldDefaults.colors(...)` override. Material3's default
  `onSurfaceVariant` placeholder color was too close in brightness to the
  entered-text color (`onSurface`, alpha 1.0) to tell empty-with-hint apart from
  filled-in at a glance; the flat field bakes in the darker placeholder.

## Inline row editing

Renaming a feed, folder, or tag happens **in the row**, not in a dialog: the row's label `Text` is
swapped for
[`InlineRenameField`](../../../composeApp/src/commonMain/kotlin/works/merc/keryx/app/ui/home/InlineRename.kt),
driven by `FeedListPane`'s single `inlineEdit: InlineEditTarget?` state. Any new row kind that
gains a rename should reuse that composable rather than adding another `TextPromptDialog` call, and
should follow the same rules:

- **Same slot, same height.** The editor goes in the *exact* `Modifier.weight(1f)` slot the label
  occupied, so no sibling (chevron, avatar, color dot, error indicator, `CountBadge`) moves when
  editing starts or ends — the "Layout stability under state changes" rule above applies to the
  edit/not-edit flip like any other state. That is what
  `KeryxTextField`'s `minHeight`/`horizontalPadding` parameters are for: `InlineRenameField` passes
  `minHeight = 0.dp` so the field is exactly one text line tall, matching the `Text` it replaced.
  Don't give the editor a `supportingText` — it would add a second line and grow the row. Say it
  with `placeholder` instead (the feed editor shows the feed's own title there, so a blanked
  custom title visibly announces what it falls back to).
- **The field is `KeryxTextField`**, like every other text input (see "Text input dialogs" above).
- **Commit/cancel convention** (desktop file managers): Enter — or the IME `Done` action, so a
  future touch target needs no second path — commits *when valid* and is otherwise swallowed with
  the editor left open; **Escape cancels**; **losing focus commits when valid and silently cancels
  when not** (focus has already moved on, so never drag it back). Every editor also shows a small
  "×" cancel affordance while open, via `KeryxTextField`'s existing `trailingIcon` — Escape has no
  touch equivalent and is undiscoverable even on desktop. Keep the "×" smaller than one line of row
  text so showing it can't change the row's height.
- **Validation is `TextPromptDialog`'s model, not a new one** (`inlineRenameValidation`): a blank
  value is *not* an error — no message, no red frame, it simply cannot be committed — unless
  `allowBlank` says a blank value is itself meaningful. `blockingError` (e.g. the duplicate-name
  check) is what turns the frame red. Per-row-kind differences are real and deliberate: a feed
  title allows blank and has no duplicate check; folder and tag names allow neither. The frame
  turns red only once the value differs from the one the editor opened with — a row whose own
  name is already shared opens unmarked — and the reason a red frame stands for is exposed through
  the field's error semantics (and a hover tooltip), since the editor has no supporting text to
  carry it.
- **The whole state machine stays platform-agnostic.** `inlineEdit`, commit/cancel, and validation
  know nothing about right-click menus, F2/Return, or hover — starting an edit is just an
  `onRename`/`onEdit` lambda, so a touch long-press could call the same one later.
- **Nothing else may claim the row's pointers or keys while an editor is open.** The feed pane's
  reorder drag watches the `Initial` pointer pass on an ancestor, so it is switched off
  (`feedListReorderDrag(enabled = …)`) while editing, or a press-and-sweep to select text would
  become a row drag. The drag and its accessibility actions ("Move up"/"Move down",
  `reorderAccessibilityActions`) share one gate, `FeedListPane`'s `reorderAllowed`, so a screen
  reader can't reorder rows under an open editor either. Likewise the pane reports editing focus through `onTextInputFocusChange`, the
  same channel as the search field, which is what makes the root's bare-key shortcuts stand aside
  and detaches the menu bar's F2/Delete accelerators (`feedListItemKeysActive`) — the Feed menu's
  items themselves stay enabled.

The SwiftUI macOS app follows the same rules with `appleApp/Keryx/Home/InlineRenameField.swift` (iOS renames
in `NamePromptSheet` instead — see "Sidebar (iOS)" in `docs/app-architecture.md`), driven by
`SidebarDialogState.renamingRowKey` (a `feedListRowSelectionKey`, so only the rendered copy that was
asked for edits); the editing state stands the bare Return/Delete accelerators aside through
`SidebarDialogState.isEditingInline` (not a `HomeFocusedPane` case — on macOS the editor is an AppKit
field that takes focus itself, so `focusedPane` cannot report it), and it shares
`inlineRenameValidation` from `:shared`.

Creating still uses a dialog (`FeedListDialogs.kt`'s add folder / add tag): there is no row to edit
in place yet, and a new tag picks its name and color at once.

## Standard components over custom drawing

Applies to every UI: SwiftUI (macOS, iOS), Android, and desktop Compose within exception 2 below.
The principle is "Standard components first" in `external-spec.md` §9: a standard component
follows the OS when its look changes and when the user changes system settings (contrast,
transparency, text size), with no work in the app; a look-alike has to be redone every time.

**Rule**

- Use the standard component or view, and its own drawing: SwiftUI `List`/`Toggle`/`Picker`/`Menu`,
  AppKit and UIKit views, Material 3 components on Android.
- Do not paint over or beside a standard component to imitate a state it can draw itself — a row
  highlight painted onto `NSTableRowView`, a hand-drawn insertion line, a custom cursor, a custom
  spring-loading timer.
- Do not override a standard component's own metrics with fixed values (row height, section
  spacing, list insets). Spacing inside the app's own content is fine. Where a size has to follow
  text size, use `@ScaledMetric`.
- Colors for UI chrome are semantic: `Color.accentColor`, `.secondary`, `NSColor`/`UIColor` system
  colors, Material 3 color roles — never a literal color. Colors that are content are not chrome,
  e.g. a tag's own color (`colorFromHex`).
- When a standard component behaves wrongly, correct what it is told — its data source's answer,
  its delegate, its ids — and keep its drawing. The model is the macOS sidebar's drop guard
  (`appleApp/Keryx/Home/Sidebar/SidebarDropGuard.swift`): it decides each drop, and `NSOutlineView`
  draws the insertion line, the row highlight and the spring-loading (`app-architecture.md`
  "Sidebar (macOS)").
- The rule applies to new and changed code. Existing custom drawing is moved to standard components
  when that code is next changed, not in a sweep of its own.

**Exceptions** (each recorded where it is made — see below)

1. **No standard component exists for the purpose** — the iOS transient toast
   (`appleApp/Keryx/Home/TransientToast.swift`), the new-articles pill
   (`appleApp/Keryx/Home/PillLabel.swift`). Build it from standard pieces (system materials, semantic
   colors, system fonts, `@ScaledMetric`) so its parts still follow the OS: `PillLabel` fills with
   `Color.accentColor`, and the toast is a `PillLabel`.
2. **The desktop Compose app** (Windows, Linux, the internal macOS build). Compose has no native
   components there; its flat look is the style §9 decided, defined by this skill's tokens. When the
   same feature reaches SwiftUI, use the native component rather than porting the approximation
   (see "Other native-migration candidates").
3. **A defect in the standard component that users would otherwise hit, with no behavioral fix.**
   Draw only what the defect breaks, and record it in `docs/known-issues.md` with what would let it
   go.
4. **A requirement in `external-spec.md` that the standard component cannot meet.** The spec names
   the requirement, and the custom part covers only that requirement.

Not exceptions: matching the Compose app's look, "it looks nicer", saving a few lines.

**Recording an exception.** A source comment at the custom drawing says why the standard component
will not do, which exception applies, and when it can go. Exception 3 also gets its
`known-issues.md` entry.

## Native-feel restyle (per-platform press feedback, icon set, popovers)

The app does not embed AWT/Swing widgets via `SwingPanel` for ordinary controls
(e.g. `Switch`/dropdowns) — JetBrains Compose Multiplatform has unresolved
z-order/overdraw/crash bugs for `SwingPanel` inside scrollable containers, and
every candidate control here lives inside one (`SettingsDialog`'s
`verticalScroll` `Column`, `FeedListPane`/`ArticleListPane`'s `LazyColumn`).
This whole constraint — and everything under it about Swing interop — is desktop-only; Android has
no AWT/Swing layer at all.

Three native-widget exceptions exist on desktop, all outside scrollable containers, and
**none of them is a pattern to extend**:

- `platform/NativeMenu.kt` — shows a menu on demand rather than embedding a
  persistent Compose-tree node (see above).
- `ui/common/NativeButtonRow.desktop.kt` (used by `KeryxDialogs.desktop.kt`) — the dialog
  button row (`JButton`s in a `SwingPanel`), so confirm/cancel get the platform's real buttons.
- `ui/home/ArticleWebView.kt` — the reader `WebView`, a heavyweight AWT
  panel wrapping an OS browser view. This is also *why* every dialog is a
  separate `DialogWindow`: a heavyweight panel always paints over in-window
  Compose `Popup`s.

For everything else, each platform's native *feel* comes entirely from Compose-side
theme/shape/indication/icon choices — desktop's flat/hairline-border/no-ripple aesthetic on one
side, Android's own Material 3 ripple/shapes/components on the other:

- **Press feedback and shapes — `ui/theme/PlatformTheme.kt`** (`expect`/`actual`): the single
  seam that switches the whole app's interaction feel and corner-radius scale at once. Desktop's
  `actual` provides a custom `IndicationNodeFactory` (`FlatIndication`) via
  `CompositionLocalProvider(LocalIndication provides ...)` — an immediate, non-animated
  `onSurface`-ish low-alpha rectangle overlay while pressed, no ripple spread/fade — plus
  `platformShapes`, a tighter corner-radius scale than M3's default. Android's `actual` provides
  neither override: leaving `LocalIndication`/`LocalRippleConfiguration`/`platformShapes` at their
  M3 defaults is exactly what gives every `clickable` and M3 component (`Button`/`IconButton`/
  `Switch`/`Checkbox`/…) its own real ripple and M3's own shape scale — a real ripple is what
  "native" means on Android, the same way flat, non-animated press feedback is what "native" means
  on desktop. `KeryxTheme.kt` (`commonMain`) composes `ProvidePlatformInteraction` around
  `MaterialTheme(shapes = platformShapes, …)`; **don't add per-call-site `indication = ripple(...)`
  overrides on desktop** — if a desktop control needs a different feel, change `FlatIndication`
  itself in `PlatformTheme.desktop.kt` so the app stays consistent there. `LocalIndication` only
  affects plain `Modifier.clickable`/`selectable`/`toggleable` call sites — M3 components hardcode
  `ripple()` internally and never consult it, which is why desktop's `PlatformTheme.desktop.kt`
  *also* provides `CompositionLocalProvider(LocalRippleConfiguration provides ...)` with every
  `RippleAlpha` channel zeroed, as a global safety net for those (there's no public API to disable
  the ripple *animation* itself, but zero alpha makes it invisible); Android's `actual` skips this
  entirely, since a visible M3 ripple on those components is exactly the point there. For buttons
  specifically, prefer
  `ui/common/FlatButtons.kt`'s `FlatButton` (primary/filled — `primary` fill),
  `FlatTonalButton` (secondary — on desktop a neutral `surfaceContainerHighest`
  fill + hairline `outlineVariant` border, for actions that still need clear
  button affordance like OPML import/export, cloud disconnect, update check,
  setup cards), and
  `FlatTextButton` (bare, inline) over M3's `Button`/`FilledTonalButton`/
  `TextButton` at a **`commonMain` call site** — they're `expect`/`actual`
  (like `KeryxTextField`/`KeryxDialogs` below), and the desktop `actual`s are
  built on plain `Modifier.clickable` so they pick up `FlatIndication`
  directly rather than relying on the `RippleConfiguration` fallback. A solid
  fill (not a transparent outline) is what makes a secondary action read as a
  tactile button rather than a link, so there is intentionally no transparent
  "outlined" flat button. The Android `actual`s delegate straight to M3's own
  `Button`/`FilledTonalButton`/`TextButton` — see the `KeryxTextField`
  bullet below for why that's the right call on that platform.
  **Desktop's `actual`s wrap their content in
  `ProvideTextStyle(MaterialTheme.typography.labelLarge)`** — the same style M3's own `Button`
  gives its label, so the Android `actual`s already have it — and that is load-bearing, not a
  redundant wrapper to tidy away later: a bare `Text` would fall back to `TextStyle.Default`,
- **Color scheme — `PlatformTheme.kt`'s `platformColorScheme`** (`expect`/`actual`): on Android
  12+ (API 31+), this returns Material You dynamic color derived from the system wallpaper
  (`dynamicLightColorScheme`/`dynamicDarkColorScheme`), falling back to the app's fixed teal
  `LightColors`/`DarkColors` on older Android versions. Desktop's `actual` always returns the fixed
  teal scheme — there is no desktop equivalent of wallpaper-derived color. Don't assume Android's
  colors are always the app's own teal palette when reasoning about contrast or a hardcoded color
  value; on a 12+ device they come from the user's wallpaper instead.
  whose `lineHeight` is unspecified, making the label's height (and with it the button's) come
  from whichever font the *host* resolves for the label's own glyphs. Two buttons whose labels are
  worded differently then measure differently on one machine and identically on another — which is
  how the Updates tab's headline row came to be 36dp beside "ダウンロード" and 40dp beside
  "再起動しています…" on a CI runner and nowhere else. `desktopTest`'s `FlatButtonsTest` pins the
  invariant (a flat button is 32dp tall regardless of its label — desktop's label style is
  `labelLarge` scaled to 13sp on an 18sp line, plus 7dp vertical padding). It also means these labels go
  through the app's `Typography`, hence its OS-native font family (`AppFont.kt`), like every other
  string in the app.
  **Desktop button sizing and color follow a macOS push button, not M3.** Keep the rounded
  rectangle (`shapes.small`): macOS keeps mini–medium controls rectangular and rounds only
  large/extra-large ones into a capsule (WWDC25 "Build an AppKit app with the new design"), so a
  capsule would drift further from the dialogs' native `JButton` row, not closer. Keep the
  secondary fill neutral too — painting it `primary` would make a button indistinguishable from a
  selected `SegmentedControl` segment or a highlighted `MenuChip`, and erase the primary/secondary
  distinction.
  **A button whose action destroys data takes `FlatTonalButton(destructive = true)`**
  (`CloudSyncTab`'s "reset sync data", `NotificationCenterSheet`'s
  `ResetCloudData` row button), which paints the container
  `errorContainer`/`onErrorContainer` on **both** platforms — desktop keeps its
  hairline `outlineVariant` border, Android overrides
  `ButtonDefaults.filledTonalButtonColors`. M3 defines `errorContainer` as the
  restrained container tone for an error-role component, which is what a rare,
  dangerous recovery action wants; the `error` role itself is for high-priority
  errors and emergency actions, so **don't reach for it here**. M3 has no
  "destructive button" variant of its own, so this flag *is* the app's
  convention — don't hand-roll `colors = ...` at a call site. Disabled state
  keeps the neutral `onSurface` 12%/38% dim on both platforms (a disabled
  button carries no meaning to color). And **color is never the only signal**
  (WCAG 1.4.1): such a button always also carries its own glyph
  (`KeryxIcons.Delete`) plus either a label or a tooltip, and a prose
  confirmation dialog behind it.
  **That confirmation dialog passes `KeryxAlertDialog(destructive = true)`** — as
  does every confirmation whose action deletes or resets something (delete
  folder/tag, unsubscribe, reset sync data, from Settings or the notification center). Android's
  `actual` paints the confirm `TextButton`'s *text* in `colorScheme.error` (a
  text button has no container, so `errorContainer` has nothing to tint; this is
  M3's own treatment of a destructive dialog action); desktop's `actual` ignores
  the flag, since its confirm button is a native Swing `JButton`. The confirm
  label itself always names the action ("Delete", "Reset"), so color is again
  not the only signal.
- **`SegmentedControl<T>` / `MenuChip`**
  (`ui/common/SegmentedControl.kt`, expect/actual): the replacement for
  Material3's `FilterChip` for both "pick one of N" (`SegmentedControl`, used
  by `SettingsDialog`'s theme/font-size/cache/timeout/refresh-interval rows)
  and a pop-up button naming the current choice of a menu (`MenuChip`, used by
  `ArticleListPane`'s list mode inside a `NativeMenuAnchor` — a native menu
  opened by a click rather than a right-click), **at a `commonMain` call site**
  — reach for these, not `FilterChip`, there. `MenuChip`'s desktop `actual` is
  the bordered block described below with a trailing chevron, filled when
  `highlighted`; its Android `actual` is M3's `FilterChip` with a dropdown
  arrow. The desktop `actual`s render as a bordered
  (`outlineVariant`) block that, when selected/checked, fills solid with
  `primary` and switches its label to `onPrimary`, using
  `Modifier.selectable`/`Modifier.clickable` rather than `FilterChip`'s pill
  shape. The label is always `FontWeight.Bold` (selected and unselected
  alike) rather than only bolding on selection — `MenuChip` sits before a
  `weight(1f)` `Spacer` in `ArticleListPane`'s header row, so a
  selection-only weight change would shift the icons after it by a few px
  each time it's toggled; keeping the weight constant avoids that jitter, and
  the solid fill + `onPrimary` contrast already reads as clearly selected on
  its own. The Android `actual`s delegate to M3's own
  `SingleChoiceSegmentedButtonRow`+`SegmentedButton` and `FilterChip` — see
  the `KeryxTextField` bullet below for why.
- **`FlatSwitch` / `FlatCheckbox`** (`ui/common/FlatToggles.kt`, expect/actual):
  the replacement for M3's `Switch`/`Checkbox` **at a `commonMain` call site** —
  don't call M3's `Switch`/`Checkbox` directly there. The desktop `actual`s are
  built on plain `Modifier.toggleable` (no ripple) with the same tokens as
  `SegmentedControl` (hairline `outlineVariant` border, `primary` fill when on,
  `onPrimary` content): `FlatSwitch` is a pill track with a snapping thumb (no
  slide animation, matching the app's immediate on/off convention);
  `FlatCheckbox` is a rounded square that fills `primary` + shows a `Check`
  when checked. The Android `actual`s delegate to M3's own `Switch`/`Checkbox`
  — see the `KeryxTextField` bullet below for why that's the right call on
  that platform. `KeryxBadgedIcon` (`ui/common/KeryxBadge.kt`, expect/actual) —
  the count badge overlaid on an icon (currently only `ArticleListTopBar`'s
  drawer button, carrying the notification center's count), and
  `KeryxCountBadge`, the same pill on its own (`NotificationCenterRow`'s
  count, so the row visibly matches the drawer button) — follow
  the same split: desktop's `actual` draws a
  hand-rolled `Box`/`Text` pill (`error` fill, `onError` text), Android's
  `actual` uses M3's own `BadgedBox`/`Badge`. Don't add a raw `Box`/`Text` pill
  or a raw `BadgedBox`/`Badge` at a `commonMain` call site — use
  `KeryxBadgedIcon` / `KeryxCountBadge`.
- **`KeryxTextField`** (`ui/common/KeryxTextField.kt`, expect/actual): the
  replacement for M3's `OutlinedTextField` for every text input — a flat,
  thin-bordered field on desktop, plain M3 on Android (same "why fight the
  platform" reasoning `KeryxDialogs`/`KeryxIcons`/`FlatButtons`/
  `FlatToggles`/`SegmentedControl`'s Android `actual`s follow: Android's own
  users expect M3's native look, touch-target sizing, and accessibility
  behavior for standard controls, where desktop's macOS-leaning flat
  aesthetic is the one that's out of place). See the Text input dialogs
  section above; don't use `OutlinedTextField`/`BasicTextField` directly at a
  call site.
- **Icon set — chrome vs. semantic state**: action/chrome icons (add, refresh,
  cloud sync, settings, folder/tag management, search, notifications, filter,
  mark-all-read, open-in-browser, back, close) use the
  `KeryxIcons.XOutlined` (or bare-name, single-variant) entry. Icons that
  encode persistent state rather than an action — `Star`/`StarBorder`,
  `Folder`, `ErrorFilled`, `PublicFilled`, `Article` — use the `XFilled` entry,
  since they're meant to read as "on/set" indicators, not as clickable chrome.
  The reader's read/unread toggle is a state pair of its own: the bare-name `Circle` (outline) once
  the article is read, and `CircleFilled` (a filled primary dot) while it is unread.
  Follow this split for any new icon: ask "is this a button, or a status
  marker?" `KeryxIcons` (`ui/common/KeryxIcons.kt`) is `expect`/`actual`:
  the desktop `actual` bundles Tabler Icons (MIT) svgs (thin stroke, rounded
  terminals — picked over Material Design's stock glyphs for a
  closer-to-macOS feel; not literal SF Symbols, since Apple's license
  restricts those to Apple-platform apps and this app also ships
  Windows/Linux builds), while the Android `actual` bundles Material Symbols
  Outlined (Apache-2.0), matching Android's own native visual language. Both
  live under their own source set's `composeResources/drawable/` and are
  referenced only through `ui/common/KeryxIcons.kt` — never add a raw
  `painterResource(Res.drawable.ic_*)` call at a UI call site.
  **When remapping either `actual` to a different icon set later**
  (or adding a new one), don't just match each icon by semantic name — grep
  for `graphicsLayer`/`rotate`/`scaleX`/`scaleY` modifiers applied around each
  `KeryxIcon(...)` call site first. A handful of icons are transformed at
  their call site to represent state with a single asset — swapping in a
  same-named but differently-shaped glyph (e.g. a symmetric double-arrow
  instead of a directional bars+arrow icon) silently breaks the transform
  without breaking compilation or tests, which is exactly what happened when
  Tabler's `arrows-sort` initially replaced the directional Material "sort"
  glyph. Where practical, prefer swapping
  between two distinct icon assets for a
  two-state icon (as the folder/tag expand chevron already does, picking
  between `ExpandMore`/`ChevronRight`) over transforming one shared asset —
  it's immune to this class of mistake by construction.
  **`ArticleListPane.kt`'s former sort button is the case that proved the
  rule** (the button has since been replaced by check items in the list mode
  menu, so the assets below are gone; the lesson stands). It used to flip a single `KeryxIcons.Sort` vertically for
  ascending/descending, and this document previously recorded that as
  "confirmed still safe" on Android because Material Symbols' `sort` is the
  same three-bar shape. That reasoning was wrong: desktop's Tabler
  `sort-descending` conveys direction through the **arrow** beside its bars
  (whose own lengths are 9/7/7, not a staircase), and Material Symbols' `sort`
  has no arrow at all, so the flip was effectively invisible on Android —
  where, with no menu bar and a tooltip that only appears on long-press,
  nothing else showed the current order either. It then used
  `KeryxIcons.SortDescending`/`SortAscending`, while retaining the selected directional glyph
  when the button is disabled (the search
  scope) — on Android a local composite of the stock `sort` and
  `arrow_downward`/`arrow_upward` paths, since Material Symbols ships no
  directional sort glyph (google/material-design-icons#189). `KeryxIcons.ArrowBack`
  is the other concrete instance of this fix: `ChevronRight` used to double as
  a flipped (`scaleX = -1f`) "back" icon at three call sites
  (`ArticleListPane`/`ArticleDetailPane`'s back buttons,
  `NativeMenu.android.kt`'s submenu-back row) on top of its real job as the
  unflipped tree-expand chevron. `ArrowBack` gives "back" its own dedicated
  entry (Android = Material's `arrow_back`, desktop = Tabler's `arrow-left`),
  so `ChevronRight` now means only one thing and no call site transforms it.
- **`KeryxSettingRow`** (`ui/common/KeryxSettingRow.kt`, expect/actual): the replacement for
  `SettingsComponents.kt`'s `LinkRow`/`ActionLinkRow`/`SwitchRow` (now thin wrappers around it) **at
  a `commonMain` call site** — don't hand-roll a hover-styled `Text` row there. Desktop's `actual`
  reproduces the former exact look: primary-colored text with underline + hand cursor on hover
  (`onClick` given, no `trailing`), or a plain-colored label beside a `trailing` control with only
  that control interactive (`SwitchRow`'s case) — hover has no touch equivalent, so this is the one
  `KeryxSettingRow` shape Android's `actual` doesn't reproduce. Android's `actual` is a real M3
  `ListItem`, whose own tap target covers the *whole row* when `onClick` is given (including the
  `SwitchRow` case — Android's `ListItem` doesn't distinguish "trailing control only"), and
  `supporting` (a hover tooltip on desktop) renders as `ListItem`'s own `supportingContent` line.
- **`KeryxAnchoredPanel`** (`ui/common/KeryxAnchoredPanel.kt`, expect/actual): the replacement for a
  raw `androidx.compose.ui.window.Popup` at a `commonMain` call site — see "Popup vs. Dialog" below
  for when a Popup (vs. a Dialog) is the right choice in the first place; this is what backs that
  choice on each platform once it is. Desktop's `actual` is the former `Popup` call, unchanged.
  Android's `actual` is a real M3 `ModalBottomSheet` — besides matching Android's own idiom for a
  lightweight overlay, this is *necessary* there: `NotificationCenterSheet`/`TagColorPickerPopup`
  can be opened while an article is showing, and Android's `WebView` (embedded via `AndroidView`,
  the platform's own approximation of desktop's heavyweight-AWT z-order problem — see "Nothing
  Compose-drawn can appear..." below) composites above a bare `Popup` the same way desktop's WebView
  does above a bare Compose overlay; `ModalBottomSheet`'s own dedicated window layer avoids this.
  Content passed to `KeryxAnchoredPanel` should have **no `KeryxRaisedSurface`/shadow/width
  wrapping of its own** — desktop's bare `Popup` supplies no container (the content must still
  provide the flat-surface wrapping itself there), but `ModalBottomSheet` already supplies one, so
  callers gate their own surface wrapping behind `isTouchPrimary` (see `NotificationCenterSheet`/
  `TagColorPickerPopup` for the pattern).
- **`KeryxPaneTopBar`** (`ui/common/KeryxPaneTopBar.kt`, expect/actual): the replacement for a
  hand-rolled `navigationIcon`/title/trailing-`actions` `Row` at a `commonMain` call site — see
  `FeedListToolbarRow`, `ArticleListTopBar`'s back+title row, and `ArticleDetailToolbar`, all now
  built on this. This does **not** create a shared top bar across the 3 panes (see "Pane structure
  & tonal roles" above) — each pane still calls it separately with its own `actions`. Desktop's
  `actual` is a plain `Row` reproducing each former call site's exact layout; because the three
  differed in padding, `KeryxPaneTopBar` applies none of its own — a caller supplies padding (and
  keeps `WindowDragArea`/`WindowChrome.titleBarInsetDp` wrapped *around* the call, since neither is
  shared across all three panes either) via its own `modifier`. Android's `actual` is a real M3
  `TopAppBar` with a transparent container, so the bar takes the tone of the pane it heads
  (M3's opaque `surface` default would band the `surfaceContainerLow`/`surfaceContainer` panes).
- **`KeryxExpandedSearchBar`** (`ui/common/KeryxSearchBar.kt`, expect/actual): the narrow-layout
  header `ArticleListPane` swaps in described in "Adaptive pane layout & touch affordances" above —
  a back arrow, an editable query field, and a clear action, all on one bar. **Deliberately not built on
  `KeryxPaneTopBar`**: an editable field's own minimum height (56dp) grows past `TopAppBar`'s fixed
  64dp container once the font-size setting scales it up (to 1.4×), clipping it — a plain pill
  shape has no fixed height to clip against. Android's `actual` matches M3's own search-bar tokens
  (`SearchBarDefaults.inputFieldShape`/`InputFieldHeight`/`TonalElevation`/`ShadowElevation`), and
  uses `SearchBarDefaults.InputField` itself (not a self-drawn `BasicTextField`) — a `TextFieldState`
  overload specifically, since the simpler `query`/`onQueryChange` one resets the caret to the
  start of the text on every remount whose initial query is already non-empty (confirmed
  on-device), which is exactly the case every time the user reopens this pane with a query left
  over from an earlier visit. Desktop's `actual` never renders in production (desktop always
  resolves `PaneLayout.Triple`, where the feed list is a permanent pane with its own editable field
  instead), and exists only so `desktopTest` can render and assert this composable directly.
- **Raised surfaces — `KeryxRaisedSurface`** (`ui/common/KeryxSurface.kt`, expect/actual): the
  container `NotificationCenterSheet`, `SetupScreen`'s `OptionCard`, `TagColorPicker`'s popup, and
  `SettingsCard` all use for a "raised" panel instead of M3's tonal-elevation `Card` **at a
  `commonMain` call site** — don't build a raw `Surface(...)` with these tokens by hand there.
  Desktop's `actual` is the flat surface pattern: `Surface(shape = shape, color =
  MaterialTheme.colorScheme.surfaceContainerLow, border = BorderStroke(1.dp,
  MaterialTheme.colorScheme.outlineVariant), tonalElevation = 0.dp)` — a flat fill plus a hairline
  border reads as native chrome there; M3's default tonal elevation (mixing primary into the
  surface color to fake a shadow) doesn't. Android's `actual` instead uses a distinctly-tinted
  tonal container tier (`MaterialTheme.colorScheme.surfaceContainerHigh`), no border — M3's own
  elevation idiom is a tonal-container color step, not a hairline border, and a bordered card reads
  as desktop chrome there. `KeryxAlertDialog` follows the same split for its own `containerColor`/
  `tonalElevation` parameters: desktop's `actual` honors whatever the caller passes (typically
  `surfaceContainerLow` / `0.dp`, matching the flat pattern — no border needed there since the scrim
  already separates the dialog), but Android's `actual` **ignores both** and lets `AlertDialogDefaults`'
  own values apply, for the same reason `KeryxRaisedSurface` does.
- **Icon grouping — `ToolbarIconGroup`** (`ui/common/TooltipIconButton.kt`, expect/actual): related
  toolbar icons (e.g. add feed/refresh/cloud sync, search/notifications/mark-all-read,
  the article reader's star / read-unread / open-in-browser / copy-url / share, which is one cluster) are clustered via `ToolbarIconGroup`, separated from
  other clusters in the same row by an 8dp `Spacer`. Desktop's `actual` renders the cluster as a
  rounded capsule with the flat surface pattern's tokens (`surfaceContainerHighest` fill +
  `outlineVariant` 1.dp border, `tonalElevation = 0.dp`) — a stand-in for a native grouped-toolbar
  look (e.g. macOS's glass/blur toolbar clustering), adopted because Compose Multiplatform has no
  native glass/blur primitive; when this app gets a native SwiftUI UI (iOS/iPadOS/macOS, see
  `external-spec.md`), replace that usage with SwiftUI's native toolbar grouping (glass effect
  included) rather than trying to fake glass in Compose. **Android's `actual` renders no capsule at
  all** — a plain, unadorned `Row` — since M3's own toolbars don't wrap their icons in a container;
  wrapping one there would itself be the non-native choice. Only wrap icons in `ToolbarIconGroup`
  where the cluster always has 2+ icons — a single icon in a desktop capsule reads as visual noise,
  so lone icons (e.g. the settings icon) stay bare (this consideration doesn't apply to Android,
  which never draws a capsule regardless of cluster size).
- **Other native-migration candidates**: besides desktop's `ToolbarIconGroup` capsule, these are Compose-side hand-rolled
  approximations of something with a genuine native macOS/SwiftUI equivalent — worth swapping for the
  real thing during a future SwiftUI port rather than porting the Compose approximation as-is:
  - `ResizableDivider` (`ui/home/ResizableDivider.kt`) — hand-built pane divider with manual
    hover/cursor/drag handling → native `NSSplitView`/SwiftUI `NavigationSplitView`/`HSplitView` divider.
    Already `isTouchPrimary`-aware (not just a SwiftUI-port target): on Android, where a tablet-width
    landscape viewport can reach `PaneLayout.Triple` the same as desktop, it renders as a plain static
    divider with no hover/drag affordances at all — M3 has no touch-oriented pane-splitter idiom, and
    8dp is well under any usable touch target. Pane widths stay at whatever `local_settings` last
    recorded there.
  - `WindowChrome.titleBarInsetDp` (`platform/WindowChrome.kt`) — manual inset math to dodge the
    traffic-light buttons → disappears entirely with a native full-size-content-view + unified toolbar.
  - Article search — at `PaneLayout.Triple`, `FeedListPane`'s search `KeryxTextField` bound to
    `HomeViewModel.searchQuery` (results render reactively in `ArticleListPane`, scoped to whichever
    filter is selected — `SearchResults.kt`'s `CenteredHint` covers the too-short-query / no-results
    states); at a narrow layout, `ArticleListPane`'s own `KeryxExpandedSearchBar`
    (`ui/common/KeryxSearchBar.kt`) instead, reached through `ArticleListTopBar`'s search icon — see
    "Adaptive pane layout & touch affordances" below → **already ported, to `.searchable()`**:
    on macOS `FeedListView` (`appleApp/Keryx/Home/FeedListView.swift`) attaches
    `.searchable(text:placement: .sidebar, …)`; on iOS `ArticleListView` attaches
    `.searchable(text:isPresented:placement: .automatic, …)` instead, at every width — the column
    whose contents it narrows (HIG, as Mail does), with `isPresented` bound to `searchBarVisible`.
    Either way `SearchFocusModifier` (`HomeFocus.swift`) binds the field to
    `focusedPane`'s `.search` case through `.searchFocused(_:equals:)` only where that exists
    (macOS 15 / iOS 18+). On macOS 14 / iOS 17 the field cannot report its focus, so
    `HomeView`'s own `textInputFocused` stays false there and the shortcut/focus-handoff logic
    (`HomeShortcutsKt.homeShortcutFor`'s `textInputFocused`, moving into the results with ↓/↑) does
    not see it.
  - `selectionBackground()` (`ui/home/ListRowSelection.kt`) row highlight in `ArticleListPane`/`FeedListPane` —
    hand-computed focused/unfocused-pane dimming → native `List` row selection already dims the same way.
  - `SettingsDialog`'s `SwitchRow` — now uses `FlatSwitch` (`ui/common/FlatToggles.kt`), consistent with
    the app's other flat controls → SwiftUI's native `Toggle` on a future SwiftUI port.
  - The drag-and-drop insertion-marker system in `FeedListDragAndDrop.kt` (`insertionMarkers`)
    and `FeedListRowKeys.kt` (`RowHalf`, `resolveRowHalf`) and the shared `presentation/home/FeedListDrag.kt` (`DropBoundary`,
    `FeedListDropIndex`, `resolveFeedListDropAction`/`resolveFeedListDropHighlight`) — hand-computed
    row-half hit-testing and a manually drawn insertion line (explicitly modeled on macOS Notes'
    reorder UI) → **already ported, deliberately not to `.onMove`/`.onInsert`**: the Apple app
    (`appleApp/Keryx/Home/FeedListDragAndDrop.swift`) calls the same shared `FeedListDrag.kt`
    functions through a custom `DropDelegate`, so both UIs resolve an identical drop to an identical
    action/insertion line — porting to `List`'s native reordering would mean re-deriving that same
    logic a second time in SwiftUI's own terms, and still wouldn't cover this feature's other drop
    kinds (move-to-folder, tag-attach) that `.onMove` has no equivalent for.
  - `homeKeyboardShortcuts` (`ui/home/KeyboardNav.kt`) — an `onPreviewKeyEvent` key trap for app
    shortcuts (⌘/Ctrl+F, J/K, U, S, arrow-key pane nav) that's invisible from outside the app → SwiftUI's
    menu-bar `Commands`/`.keyboardShortcut()`, which register real, discoverable menu items with standard
    key-equivalent conflict resolution.
  - `Snackbar`/`SnackbarHost` (Android only) — weaker candidate than the
    others since SwiftUI has no 1:1 Snackbar equivalent; a SwiftUI port would need a bespoke transient
    banner view rather than a drop-in native replacement. It has exactly two uses. The first is the
    URL-copied confirmation — see `ArticleUrlCopier`'s own KDoc: reported via a real M3 `Snackbar`,
    from the shared copy handler on every route, below API 33 only, where the OS itself doesn't
    already show a clipboard-copy confirmation. The second is `HomeScreen`'s `ForegroundAlertSnackbar`,
    which announces a warning/error the moment it is raised — the notification center's footer row
    (or the drawer button's badge) only reaches a user already looking at it, and these alerts are raised asynchronously by the
    startup tasks and the background worker with no OS notification behind them; see
    `docs/error-design.md`. OPML import/export results are not among them: they are shown inline in
    Settings ▸ Data on every route. Desktop has no snackbar at all, per this app's
    no-in-app-snackbar convention.
  - **Desktop only.** The Settings dialog's tab switcher (desktop's `KeryxTabDialog`
    actual in `KeryxDialogs.desktop.kt`) now uses Material3's
    `SecondaryScrollableTabRow`/`Tab` via the shared `KeryxDialogTabs` helper, making
    it a standard Compose Multiplatform component. Android's `KeryxTabDialog` actual has
    no tab row at all: it follows Android's own settings pattern — a category list of M3
    `ListItem`s (the tab's icon as `leadingContent`, its label as the headline, M3's 56dp
    one-line height) on `surfaceContainerLow`, each row opening that category as a detail
    screen whose `TopAppBar` is titled with the category's name; the list's bar carries the
    screen's own name. A `null` `selectedTabId` is the list (desktop shows its first tab
    for it). Back is one step, `goBackInTabDialog` (detail → list, list → dismissed), called
    by both the bar's back arrow and the system back (a `BackHandler` inside the `Dialog`,
    with `dismissOnBackPress = false`) — never a second implementation per route. A route
    that leads to one category (a notification's `ShowSettingsTab`, OPML, the update entry)
    opens its detail directly; the plain "Open Settings" command opens the list. No
    transition animation between the two. The previous hand-rolled flat
    `KeryxDialogTabBar` was removed. On a future SwiftUI port, replace this with a
    native NSToolbar-style preferences tab switcher rather than porting the Compose
    approximation as-is. Two earlier rounds of AWT/Swing interop (`SwingPanel` +
    `JToggleButton`s with Aqua `JButton.buttonType` client properties) were abandoned:
    `"segmented"` read as a cramped joined pill and `"toolbarItem"` didn't reliably
    indicate selected state under Aqua (JDK-8250953). Treat the current M3 tab row the
    same as `ToolbarIconGroup`/`ResizableDivider`/etc. above: a SwiftUI-port target,
    not a Compose-Swing-interop target.
- **`TooltipIconButton` and its tooltip trigger** (`ui/common/TooltipIconButton.kt`, expect/actual):
  every icon button with a tooltip goes through this **at a `commonMain` call site** — don't
  hand-roll `IconButton` + `TooltipBox` there. Desktop's `actual` re-implements M3's `IconButton`
  with plain `Modifier`s so pressing it uses `FlatIndication` (see "Press feedback and shapes"
  above) instead of M3's hardcoded ripple, and shows a subtle circular highlight on hover
  (`MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)`, no animation, same immediate on/off
  convention as `FlatIndication`/`ResizableDivider`), using `hoverable` on the same
  `MutableInteractionSource` passed to its `clickable`. Android's `actual` is a plain M3
  `IconButton` (a real ripple, no hover mechanism — hover has no touch equivalent) inside the same
  `TooltipBox` desktop uses; `TooltipBox` already triggers its tooltip on long-press on a
  touch-primary platform — matching Android's own tooltip convention — with no extra gesture code
  needed on either `actual`'s part. Don't add a separate hover mechanism per call
  site — extend the desktop `actual` itself if that platform's feel needs to change everywhere.
  Its tooltip content is `FlatTooltipContent` (also `ui/common/TooltipIconButton.kt`,
  expect/actual — shared with `LinkRow` and the feed-gone indicator's own `TooltipBox` calls, which
  are otherwise untouched by this split): desktop's `actual` is the flat surface pattern (see
  "Raised surfaces" above, `surfaceContainerHighest` variant); Android's `actual` is M3's own
  `PlainTooltip`.
- **`IconButtonKind` — how much container an icon button carries**
  (`ui/common/TooltipIconButton.kt`): `TooltipIconButton`'s one emphasis axis, defaulting to
  `Standard`. `Standard` has no container at all (the pane toolbars' own look, and every existing
  call site); `Primary` is a `primary` fill for the surface's own main action; `Secondary` is an
  **outline**, for a secondary action that must still read as a button; `Destructive` is an
  `errorContainer` fill (see the `FlatButtons` bullet above for why `errorContainer` and not
  `error`). Android maps these onto M3's own icon-button family
  (`IconButton`/`FilledIconButton`/`OutlinedIconButton`/`FilledTonalIconButton` recolored), desktop
  onto the same flat tokens `FlatButton`/`FlatTonalButton` use, layering its hover highlight *over*
  the kind's fill rather than replacing it, and dimming container and content together with the one
  `alpha(0.38f)` it already applied when disabled. **A kind's container tone must not equal the tone
  of the row or surface it sits on** — that is exactly why `Secondary` is outlined rather than
  tonal-filled: a tonal fill is `secondaryContainer`, which is the tone `CloudSyncTab`'s connected
  provider row itself is painted with, so the container would vanish into it. The glyph inside never
  needs its own `tint`; it inherits the container's content color.
- **A settings card row's trailing actions are icon-only on a touch-primary platform**
  (`isTouchPrimary`) and icon + label buttons on desktop — see `ui/settings/CloudSyncTab.kt`'s
  `ProviderActionButton`, which routes both through one helper so the emphasis is expressed once,
  as an `IconButtonKind`. This is not a taste call: two labelled buttons plus the row's own name
  need ~340-366dp of the ~288dp a phone-width settings category screen actually has, and a `Row` measures
  its non-weighted children first, so the labelled buttons take their intrinsic width and the name
  gets only the remainder — which is how the connected provider row used to wrap "OneDrive" onto
  four lines. Desktop's settings dialog is a fixed `KERYX_TAB_DIALOG_WIDTH`, so it keeps its
  labels. Belt and braces: also give such a name `maxLines = 1` +
  `overflow = TextOverflow.Ellipsis`, so a future locale or font scale degrades by truncating
  rather than reflowing.
- **Popup vs. Dialog**: non-modal, anchored info panels (no scrim, dismiss on
  outside click, positioned relative to the control that opened them) use
  `KeryxAnchoredPanel` (see above) — `NotificationCenterSheet`, opened from
  `NotificationCenterRow` at the bottom of the feed list (see "Pane structure &
  tonal roles" above), is the first example (a `Box` around the row holds local
  `showNotifications` state and anchors the panel with `alignment =
  Alignment.BottomStart` + minus the row's measured height as `anchorOffsetY`, so
  it opens above the row rather than off the bottom of the window — desktop-only
  positioning, see `KeryxAnchoredPanel`'s own KDoc). The tag
  color picker is the second: `TagColorPickerPopup`
  (`ui/home/TagColorPicker.kt`), anchored to the tag row's own color dot, which
  is clickable at all times and independent of whether that row is being
  renamed — picking a swatch applies immediately, so there is nothing to
  confirm and nothing to block the window for. The same popover is also
  reachable from the tag row's own context menu ("Change color"), for a
  long-press user who cannot reliably land a tap on the small dot itself —
  both paths open the identical popover anchored at the dot. Note the container and the
  swatches are deliberately separate composables, so both share the same
  swatches with no changes needed there. Both render as a real M3
  `ModalBottomSheet` on Android (`KeryxAnchoredPanel`'s Android `actual`) —
  matching that platform's own idiom for this kind of lightweight overlay, and
  necessary for `NotificationCenterSheet` specifically (see `KeryxAnchoredPanel`'s
  own entry above for why a bare `Popup` there would end up behind the article
  reader's `WebView` on Android). Anything
  that demands full attention and blocks the rest of the UI (confirmations,
  text-prompt forms, the add-feed flow) stays an `AlertDialog`/`Dialog`
  — see `TextPromptDialog`, the various `AlertDialog` usages
  in `FeedListDialogs.kt`. (Search is neither a Popup nor a Dialog — nor, on
  Android, M3's own `ExpandedFullScreenSearchBar` dialog, which was
  considered and deliberately not used: it can't host the search results,
  which is exactly the problem the narrow-layout redesign exists to fix. It
  is instead a plain step of Home's navigation — an editable field at
  `PaneLayout.Triple` (`FeedListPane`), or, at a narrow layout, the `[🔍]`
  icon in `ArticleListPane`'s own title row opening its own
  `KeryxExpandedSearchBar` header alongside the results — see "Adaptive pane
  layout & touch affordances" below.) Don't reach for `KeryxAnchoredPanel` for anything that should block
  interaction with the rest of the window, and don't reach for `Dialog` for
  something that's meant to feel like a lightweight, dismissable overlay.
- **Nothing Compose-drawn can appear over the article detail pane's content area**: the article
  reader (`ArticleDetailPane.kt`) is a heavyweight native `SwingPanel` WebView, and a heavyweight
  AWT surface always composites above lightweight Compose content in the same window (the same
  limitation `KeryxDialogs.kt` documents for why dialogs are real `DialogWindow`s, not `Popup`).
  **At `PaneLayout.Triple` — which is every desktop window — the reader is composed
  unconditionally for the pane's whole lifetime, never behind an `if`**, because
  mounting/unmounting it (or moving its bounds) makes Compose Desktop's `SwingInteropContainer`
  revalidate and repaint the *entire window*, not just this pane (see `docs/app-architecture.md`'s
  "Article Reader (native WebView)"). A narrow layout renders a `HorizontalPager` instead, where
  pages legitimately mount and unmount — that is an Android-only path, and Android's `WebView` is
  an ordinary in-tree view with no such interop cost. The one exception is `ArticleWebView`'s
  `key(rendererGeneration)`, which rebuilds the reader's WebView when Android's renderer process
  dies (`platform/ReaderWebViewFactory`). It only ever happens on Android — desktop's
  `readerWebViewFactory` returns `null`, so the generation never changes there. Consequently, empty/error states for this pane (no article selected, no content) are
  rendered as HTML *inside* the WebView (`presentation/article/ArticleWebViewHtml.kt` (`:shared`)), not as Compose
  `Text`, and the toolbar above it keeps the exact same Compose structure (same buttons, only
  `enabled` toggles) across every state rather than conditionally hiding an action — hiding one
  would change the row's child count, and while that happens not to move this particular row's
  height today (all its children are fixed-size icons), don't rely on that; keep the structure
  literally unconditional. Do not reintroduce an early return that skips composing the WebView.
  **Android's `WebView` (embedded via `AndroidView`) has the same limitation**: it composites above
  ordinary Compose content in the same Activity window, so a plain `Scaffold(snackbarHost = ...)`
  drawn as regular Compose content is invisible whenever an article is open. `HomeScreen.kt`'s
  Snackbar host works around this by rendering through a `Popup` instead (which attaches its own
  window-level layer, above the WebView) rather than `Scaffold`'s own slot — see
  `LocalSnackbarHostState`'s own KDoc. Any future Android-side "float something over the current
  pane" UI needs the same `Popup`/`KeryxAnchoredPanel`-style treatment, not a plain Compose overlay.
  **This bullet's own claim (a bare `Popup` composites *above* the WebView) and the
  `KeryxAnchoredPanel` bullet's claim above it (a bare `Popup` composites *below* the WebView, the
  reason `ModalBottomSheet` is necessary on Android) are in direct tension and have not been
  reconciled against a real device — treat neither as settled until one is. This matters concretely
  for `HomeScreen`'s narrow-layout feed-list drawer (`ModalNavigationDrawer`): unlike a `Popup`, it
  renders as ordinary same-window Compose content, so its z-order against the WebView at
  `PaneLayout.Dual` (where the reader is on screen behind an open drawer) is itself unverified — see
  `docs/testing.md`'s manual QA item for the on-device check this needs (scrim/sheet visibility,
  and separately whether the scrim still intercepts taps if it turns out to lose the paint order)
  and the fallback (`platform/NativeWebViewVisibility.kt`'s Android `actual`, currently a no-op,
  hiding the WebView for as long as the drawer is open) if it does.

## Accessibility

Conventions established piecemeal across the codebase (each currently only documented on its own
KDoc) — follow these for any new `expect`/`actual` control or list-row interaction under `ui/`:

- **Give a new interactive `expect`/`actual` control a `Role`.** A row/control that merely
  `clickable`s conveys nothing about *what kind* of control it is to a screen reader. Use
  `Modifier.selectable(selected, role = ...)` for a row that participates in a mutually-exclusive
  selection (see `ui/home/ListRowChrome.kt`'s `listRowClickable`, backing every feed/folder/tag/
  article row) and `Modifier.toggleable(value, role = Role.Switch)` for a row whose click flips a
  boolean the row itself represents (see `ui/common/KeryxSettingRow.android.kt`'s toggle-row path).
  When a control has its own inner interactive child (e.g. a trailing `FlatSwitch` inside a
  toggle row), wrap that child's container in `Modifier.clearAndSetSemantics {}` so its semantics
  don't merge in as a second, separately-focusable stop for what is visually one control.
- **A purely decorative icon gets `contentDescription = null`, with the label on the clickable
  parent's `onClickLabel` instead** — never on both, or a screen reader announces the label twice
  (once for the icon, once for the click action). `ui/home/HomeCommon.kt`'s
  `ExpandCollapseChevron` is the reference implementation; its own KDoc explains why.
  **`TooltipIconButton` is the standing exception**: neither `actual` sets an `onClickLabel`, so
  there is no parent to carry the label — an icon-only button therefore puts it on the icon's own
  `contentDescription` (what every existing call site already does), and the tooltip text is
  normally the same string. A glyph that sits *beside* its own visible label (desktop's
  `ProviderActionButton`) goes back to `contentDescription = null`, since the `Text` announces the
  action.
- **Route state-description text through `ui/i18n/AccessibilityDescriptions.kt`** (e.g.
  `checkedStateDescription()`/`uncheckedStateDescription()`) rather than inlining a literal at the
  call site — this is also where constraint #3's "no hardcoded user-facing strings" applies to
  accessibility-only text nobody sees on screen. `platform/NativeMenu.android.kt`'s checkable menu
  items are the reference call site (`Modifier.semantics { this.stateDescription = ... }`).
- **A pointer-only gesture (drag-to-reorder, long-press context menu) needs a
  `CustomAccessibilityAction` equivalent**, since a screen reader user cannot perform either. See
  `ui/home/FeedListRowParts.kt`'s `reorderAccessibilityActions` (a "move up"/"move down" action
  pair, driven by the exact same `HomeViewModel` mutation a completed drag would trigger) for the
  pattern: only expose an action for a direction that is actually available (`onMoveUp`/
  `onMoveDown` is `null` when already first/last in scope), and gate the whole modifier on the
  same `isTouchPrimary` condition the underlying gesture itself is gated on.
