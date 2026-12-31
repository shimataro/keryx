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
Material 3's own shapes, ripple, and components; macOS and iOS ship a native SwiftUI app. **Most
rules in the `references/` files describe the desktop `actual` specifically**, not a shared
app-wide style — where a rule doesn't already say "on Android" or "the Android `actual`", assume
it's a desktop-only convention and check the component's own `expect`/`actual` split (grep the
component name) before assuming the same rule applies verbatim on Android. Do not read "flat",
"no ripple", or "hairline border" anywhere in these files as a target for Android; those phrases
describe desktop's own choice, not a default the Android `actual` is deviating from.

Two sections of this file also govern the SwiftUI app (`appleApp/`): "Standard components over
custom drawing" and "Actions with more than one route". Read them for SwiftUI work too.

## Where the rest is

Read the file for the work at hand, not all of them. Comments and docs cite these guidelines by section
name; find the name here.

| When you touch | Read |
| --- | --- |
| A button, toggle, chip, text field, icon, badge, tooltip, settings row, raised surface, top bar, popup, color scheme or shape; anything drawn over the reader | `references/native-feel.md` |
| How many panes show, the drawer, search placement, back, pull-to-refresh, the new-articles pill, swipe, drag handles, touch target sizes | `references/adaptive-layout.md` |
| A pane's contents or tone, a divider, a scroll indicator, a list row or its selection, a section header, the article card, a metadata line, the Compose fallback reader | `references/lists-and-panes.md` |
| A context menu, a Swing-drawn surface, a text prompt, renaming in a row | `references/menus-and-dialogs.md` |

| Section or item name | File |
| --- | --- |
| Layout stability under state changes ("Layout stability"; "Prefer disabled over hidden") | this file |
| Actions with more than one route | this file |
| Standard components over custom drawing (and its exceptions 1–4) | this file |
| Accessibility | this file |
| Native-feel restyle, also cited as "Platform-native chrome components": Press feedback and shapes; `FlatButtons` (why `errorContainer`, not `error`); Color scheme; `SegmentedControl` / `MenuChip`; `FlatSwitch` / `FlatCheckbox`; `KeryxTextField`; Icon set (the icon-set section); `KeryxSettingRow`; `KeryxAnchoredPanel`; `KeryxPaneTopBar`; `KeryxExpandedSearchBar`; Raised surfaces; Icon grouping; Other native-migration candidates; `TooltipIconButton`; `IconButtonKind`; Popup vs. Dialog; Nothing Compose-drawn can appear over the article detail pane's content area | `references/native-feel.md` |
| Adaptive pane layout & touch affordances | `references/adaptive-layout.md` |
| Pane structure & tonal roles; Divider policy; Scroll indicators; Platform-native list rows (the per-platform selection palette); Sticky section headers in scrollable lists; Article card style; Gaps and node count; Metadata lines; Compose fallback article reader | `references/lists-and-panes.md` |
| Context menus (Backends, Selected text); Swing Look & Feel; Text input dialogs; Inline row editing | `references/menus-and-dialogs.md` |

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
   (see "Other native-migration candidates" in `references/native-feel.md`).
3. **A defect in the standard component that users would otherwise hit, with no behavioral fix.**
   Draw only what the defect breaks, and record it in `docs/known-issues.md` with what would let it
   go.
4. **A requirement in `external-spec.md` that the standard component cannot meet.** The spec names
   the requirement, and the custom part covers only that requirement.

Not exceptions: matching the Compose app's look, "it looks nicer", saving a few lines.

**Recording an exception.** A source comment at the custom drawing says why the standard component
will not do, which exception applies, and when it can go. Exception 3 also gets its
`known-issues.md` entry.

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
  `Box` (see "Article card style" in `references/lists-and-panes.md`) instead of the title row.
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
