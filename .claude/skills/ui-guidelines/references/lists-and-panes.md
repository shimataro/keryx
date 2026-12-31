# Lists and panes

What each pane holds, tones, dividers, scroll indicators, and how rows, cards, headers and metadata
are built; also the Compose fallback reader. Part of the `ui-guidelines` skill: `../SKILL.md` holds the rules for
every UI and the index of section names.

## Pane structure & tonal roles

The 3 panes (`FeedListPane` / `ArticleListPane` / `ArticleDetailPane`) do not
share a common `TopAppBar`. Each action icon lives in the pane it operates on,
not in global chrome:

- Feed-management icons (add feed / refresh all / cloud sync) — top of
  `FeedListPane` (unchanged whether it renders as `Triple`'s permanent pane or
  a narrow layout's
  drawer content — see "Adaptive pane layout & touch affordances" in
  `adaptive-layout.md`)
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
  drawer there (see the same section), not a
  screen search results could live on — so `ArticleListPane`'s own header row
  (`ArticleListTopBar`) is the only entry point, folding into
  `ArticleListPane`'s own `KeryxExpandedSearchBar` once the bar is open and
  otherwise showing a search icon (`onSearchClick`) in its hamburger-and-title
  row. There is no separate "Search" filter or sidebar row — typing
  into the field narrows whichever feed/folder/tag is already selected (see the same section).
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
  changes the list's height. While the feed list is a drawer the row cannot be seen;
  that gap is covered by a count badge on `ArticleListTopBar`'s
  drawer button (`KeryxBadgedIcon`), plus Android's `ForegroundAlertSnackbar`
  for the moment an alert arrives. `ArticleListPane` and `ArticleDetailPane`
  have no entry point of their own (`NotificationCenterPlacementTest` pins
  this). The SwiftUI app puts the same row at the bottom of its sidebar.

Panes are tinted left-to-right with increasingly bright Material3 tonal
surface roles, so boundaries read from tone alone rather than requiring a
hard line: `surfaceContainerLow` (`FeedListPane`) → `surfaceContainer`
(`ArticleListPane`) → `surface` (`ArticleDetailPane`). See
[KeryxTheme.kt](../../../../composeApp/src/commonMain/kotlin/works/merc/keryx/app/ui/theme/KeryxTheme.kt)
for the base color scheme and each pane file for where the tone is applied.

The macOS traffic-light inset (`WindowChrome.titleBarInsetDp`) is applied
only to the pane that sits in the window's top-left corner — currently
`FeedListPane`'s header row.

## Divider policy

- **Between panes**: keep `ResizableDivider`, but de-emphasize it — idle
  color `MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)`, hover
  color `MaterialTheme.colorScheme.primary` (signals it's draggable). See
  [ResizableDivider.kt](../../../../composeApp/src/commonMain/kotlin/works/merc/keryx/app/ui/home/ResizableDivider.kt).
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
  modifier chain**: the drag insertion marker is painted, not laid out (see
  `insertionMarkers` below), so `FeedRow`/`FolderGroupHeader` need no wrapping
  `Column`. Don't put `clip`/`background` before the interactive modifiers, and
  don't wrap a row: either leaves real dead zones — the outer margin, the four
  rounded corners, or any point outside a padded descendant's own bounds
  (confirmed empirically — see `listRowClickable`'s KDoc). Use the two helpers in
  [ListRowChrome.kt](../../../../composeApp/src/commonMain/kotlin/works/merc/keryx/app/ui/home/ListRowChrome.kt)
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
  [known-issues.md](../../../../docs/known-issues.md) for the measurements and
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
   "Gaps and node count" below for why item-level node count is sensitive here.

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

`listRowSurface` (see "Divider policy" above) is `expect`/`actual` and takes a `ListRowKind` — `NavItem` for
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
(see "Adaptive pane layout & touch affordances" in `adaptive-layout.md`): on a phone-width screen, tapping a row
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
affordances" in `adaptive-layout.md`) — narrowing the window doesn't change how that list
scrolls, only how many *other* panes are visible alongside it. The SwiftUI
app's lists are native ones, so none of this applies there.

## Article card style

`ArticleRow` in
[ArticleRowComponents.kt](../../../../composeApp/src/commonMain/kotlin/works/merc/keryx/app/ui/home/ArticleRowComponents.kt):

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
  [ImageLoaderSetup.kt](../../../../composeApp/src/commonMain/kotlin/works/merc/keryx/app/di/ImageLoaderSetup.kt)
  (called from [main.kt](../../../../composeApp/src/desktopMain/kotlin/works/merc/keryx/app/main.kt)):
  network fetch via the app's existing `HttpClient`, SVG decoding support,
  and an on-disk cache under `AppDirs.cacheDir()`.

## Gaps and node count

`ArticleRow` sits inside the article list's `LazyColumn`, close to a known
Compose reuse-pool crash threshold that is sensitive to how many `LayoutNode`s
each row has (see [known-issues.md](../../../../docs/known-issues.md)). A `Spacer`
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
| List rows ([ArticleRowComponents.kt](../../../../composeApp/src/commonMain/kotlin/works/merc/keryx/app/ui/home/ArticleRowComponents.kt), `ArticleRow`) | `weight(1f)` (fill) | Timestamp pinned to the trailing edge, so dates align down the list |
| Detail header ([ArticleWebViewHtml.kt](../../../../shared/src/commonMain/kotlin/works/merc/keryx/app/presentation/article/ArticleWebViewHtml.kt), `.article-meta`) | n/a (flowing HTML) | Timestamp stays inline right after the leading value |

The detail header is rendered as flowing HTML text inside the article reader's own WebView
(`.article-meta` in [ArticleWebViewHtml.kt](../../../../shared/src/commonMain/kotlin/works/merc/keryx/app/presentation/article/ArticleWebViewHtml.kt)),
not as a Compose `Row` like the list row above — see "Nothing Compose-drawn can appear over the
article detail pane's content area" in `native-feel.md` for why nothing in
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
