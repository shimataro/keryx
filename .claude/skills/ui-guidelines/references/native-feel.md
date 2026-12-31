# Native feel

Per-platform press feedback, buttons, toggles, icons, surfaces, top bars, popups, and what can be
drawn over the reader. Part of the `ui-guidelines` skill: `../SKILL.md` holds the rules for
every UI and the index of section names.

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
  persistent Compose-tree node (see "Context menus" in `menus-and-dialogs.md`).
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
- **Color scheme — `PlatformTheme.kt`'s `platformColorScheme`** (`expect`/`actual`): on Android
  12+ (API 31+), this returns Material You dynamic color derived from the system wallpaper
  (`dynamicLightColorScheme`/`dynamicDarkColorScheme`), falling back to the app's fixed teal
  `LightColors`/`DarkColors` on older Android versions. Desktop's `actual` always returns the fixed
  teal scheme — there is no desktop equivalent of wallpaper-derived color. Don't assume Android's
  colors are always the app's own teal palette when reasoning about contrast or a hardcoded color
  value; on a 12+ device they come from the user's wallpaper instead.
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
  aesthetic is the one that's out of place). See "Text input
  dialogs" in `menus-and-dialogs.md`; don't use `OutlinedTextField`/`BasicTextField` directly at a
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
  without breaking compilation or tests, which has happened here. Where practical, prefer swapping
  between two distinct icon assets for a
  two-state icon (as the folder/tag expand chevron already does, picking
  between `ExpandMore`/`ChevronRight`) over transforming one shared asset —
  it's immune to this class of mistake by construction.
  **A transform can be invisible in one of the two sets.** A former sort button flipped one icon
  vertically for ascending/descending: desktop's Tabler glyph has an arrow beside its bars, but
  Material Symbols' `sort` has none, so on Android the flip showed nothing. Material Symbols ships
  no directional sort glyph (google/material-design-icons#189). `KeryxIcons.ArrowBack` exists for
  the same reason: "back" has its own dedicated entry (Android = Material's `arrow_back`, desktop = Tabler's `arrow-left`),
  so `ChevronRight` means only "expand" and no
  call site transforms it.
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
  & tonal roles" in `lists-and-panes.md`) — each pane still calls it separately with its own `actions`. Desktop's
  `actual` is a plain `Row` reproducing each former call site's exact layout; because the three
  differed in padding, `KeryxPaneTopBar` applies none of its own — a caller supplies padding (and
  keeps `WindowDragArea`/`WindowChrome.titleBarInsetDp` wrapped *around* the call, since neither is
  shared across all three panes either) via its own `modifier`. Android's `actual` is a real M3
  `TopAppBar` with a transparent container, so the bar takes the tone of the pane it heads
  (M3's opaque `surface` default would band the `surfaceContainerLow`/`surfaceContainer` panes).
- **`KeryxExpandedSearchBar`** (`ui/common/KeryxSearchBar.kt`, expect/actual): the narrow-layout
  header `ArticleListPane` swaps in described in "Adaptive pane layout & touch affordances" in
  `adaptive-layout.md` —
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
  look, since Compose Multiplatform has no native glass/blur primitive. Don't try to fake glass in
  Compose; the SwiftUI app uses the system's own toolbar grouping. **Android's `actual` renders no capsule at
  all** — a plain, unadorned `Row` — since M3's own toolbars don't wrap their icons in a container;
  wrapping one there would itself be the non-native choice. Only wrap icons in `ToolbarIconGroup`
  where the cluster always has 2+ icons — a single icon in a desktop capsule reads as visual noise,
  so lone icons (e.g. the settings icon) stay bare (this consideration doesn't apply to Android,
  which never draws a capsule regardless of cluster size).
- **Other native-migration candidates**: besides desktop's `ToolbarIconGroup` capsule, these are
  Compose-side approximations of something SwiftUI/AppKit has natively. The SwiftUI app uses the
  native one (or, where noted, deliberately does not); never port the Compose approximation to it:
  - `ResizableDivider` (`ui/home/ResizableDivider.kt`) — hand-built pane divider with manual
    hover/cursor/drag handling → native `NSSplitView`/SwiftUI `NavigationSplitView`/`HSplitView` divider.
    It is `isTouchPrimary`-aware: on Android, where a tablet-width
    landscape viewport can reach `PaneLayout.Triple` the same as desktop, it renders as a plain static
    divider with no hover/drag affordances at all — M3 has no touch-oriented pane-splitter idiom, and
    8dp is well under any usable touch target. Pane widths stay at whatever `local_settings` last
    recorded there.
  - `WindowChrome.titleBarInsetDp` (`platform/WindowChrome.kt`) — manual inset math to dodge the
    traffic-light buttons → not needed with a native window toolbar.
  - Article search — at `PaneLayout.Triple`, `FeedListPane`'s search `KeryxTextField` bound to
    `HomeViewModel.searchQuery` (results render reactively in `ArticleListPane`, scoped to whichever
    filter is selected — `SearchResults.kt`'s `CenteredHint` covers the too-short-query / no-results
    states); at a narrow layout, `ArticleListPane`'s own `KeryxExpandedSearchBar`
    (`ui/common/KeryxSearchBar.kt`) instead, reached through `ArticleListTopBar`'s search icon — see "Adaptive pane layout & touch affordances"
    in `adaptive-layout.md` → `.searchable()`:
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
  - `SettingsDialog`'s `SwitchRow` (`FlatSwitch`, `ui/common/FlatToggles.kt`) → `Toggle`.
  - The drag-and-drop insertion-marker system in `FeedListDragAndDrop.kt` (`insertionMarkers`)
    and `FeedListRowKeys.kt` (`RowHalf`, `resolveRowHalf`) and the shared `presentation/home/FeedListDrag.kt` (`DropBoundary`,
    `FeedListDropIndex`, `resolveFeedListDropAction`/`resolveFeedListDropHighlight`) — hand-computed
    row-half hit-testing and a manually drawn insertion line (explicitly modeled on macOS Notes'
    reorder UI) → deliberately **not** `.onMove`/`.onInsert`, which have no equivalent for
    this feature's other drop kinds (move-to-folder, tag-attach). The Apple app resolves a drop
    through the same shared `FeedListDrag.kt` functions, so both UIs turn an identical drop into an
    identical action, and leaves showing where it lands to the native sidebar view: macOS's outline
    draws an insertion line, iOS's collection view opens a gap between the rows instead, and a row
    dropped onto is highlighted on both (see "Sidebar (macOS)" and "Sidebar (iOS)" in
    `docs/app-architecture.md`).
  - `homeKeyboardShortcuts` (`ui/home/KeyboardNav.kt`) — an `onPreviewKeyEvent` key trap for app
    shortcuts (⌘/Ctrl+F, J/K, U, S, arrow-key pane nav) that's invisible from outside the app → SwiftUI's
    menu-bar `Commands`/`.keyboardShortcut()`, which register real, discoverable menu items with standard
    key-equivalent conflict resolution.
  - `Snackbar`/`SnackbarHost` (Android only) — SwiftUI has no equivalent, so iOS shows a `TransientToast`
    and macOS nothing. It has exactly two uses. The first is the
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
    actual in `KeryxDialogs.desktop.kt`) uses Material3's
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
    transition animation between the two. The SwiftUI app uses a native `TabView`
    in its `Settings` scene. Don't try Swing interop for the tabs (`SwingPanel` + Aqua
    `JToggleButton`s): `"segmented"` read as a cramped joined pill, and `"toolbarItem"` didn't
    reliably show the selected state (JDK-8250953).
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
  tonal roles" in `lists-and-panes.md`), is the first example (a `Box` around the row holds local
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
  `KeryxExpandedSearchBar` header alongside the results — see "Adaptive pane layout & touch affordances"
  in `adaptive-layout.md`.) Don't reach for `KeryxAnchoredPanel` for anything that should block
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
