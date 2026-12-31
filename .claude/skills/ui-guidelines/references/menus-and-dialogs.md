# Menus and dialogs

Context menus, the Swing-drawn surfaces, text input dialogs, and renaming in the row. Part of the `ui-guidelines` skill: `../SKILL.md` holds the rules for
every UI and the index of section names.

## Context menus

Right-click menus use a real OS-native menu, not Material3's
`DropdownMenu`/`DropdownMenuItem` — a Compose-drawn popup never actually looks
native no matter how it's styled. Attach
[`Modifier.nativeContextMenu`](../../../../composeApp/src/commonMain/kotlin/works/merc/keryx/app/platform/NativeMenu.kt)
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
[`ui/theme/DesktopLookAndFeel.kt`](../../../../composeApp/src/desktopMain/kotlin/works/merc/keryx/app/ui/theme/DesktopLookAndFeel.kt):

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
[TextPromptDialog.kt](../../../../composeApp/src/commonMain/kotlin/works/merc/keryx/app/ui/home/TextPromptDialog.kt)
(shared by the add/edit tag and rename feed dialogs) and the add-feed dialog in
[AddFeedDialog.kt](../../../../composeApp/src/commonMain/kotlin/works/merc/keryx/app/ui/home/AddFeedDialog.kt)
follow this pattern for single-field dialogs. **The field itself is
[`KeryxTextField`](../../../../composeApp/src/commonMain/kotlin/works/merc/keryx/app/ui/common/KeryxTextField.kt),
not M3's `OutlinedTextField`** — an `expect`/`actual` drop-in (desktop `actual`:
`KeryxTextField.desktop.kt`) that renders a flat, thin-bordered native-feel field
(hairline `outlineVariant` border, `shapes.small`, border → `primary` on focus /
`error` when `isError`) instead of M3's tall outlined box with a floating label.
The Android `actual` goes back to M3's own `OutlinedTextField`/`TextField` (Material
is the desirable look there — see the `KeryxTextField` bullet under "Native-feel
restyle" in `native-feel.md` for the full "why fight the platform" reasoning). Don't reach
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
[`InlineRenameField`](../../../../composeApp/src/commonMain/kotlin/works/merc/keryx/app/ui/home/InlineRename.kt),
driven by `FeedListPane`'s single `inlineEdit: InlineEditTarget?` state. Any new row kind that
gains a rename should reuse that composable rather than adding another `TextPromptDialog` call, and
should follow the same rules:

- **Same slot, same height.** The editor goes in the *exact* `Modifier.weight(1f)` slot the label
  occupied, so no sibling (chevron, avatar, color dot, error indicator, `CountBadge`) moves when
  editing starts or ends — the "Layout stability under state changes" rule in `SKILL.md` applies to the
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
