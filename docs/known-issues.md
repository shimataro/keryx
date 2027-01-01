# Known Issues

[日本語](known-issues.ja.md)

Defects that are understood but deliberately not fixed, with the evidence behind that decision.
Each entry records what was ruled out, so a later investigation doesn't repeat the same work.

An entry needs a reason other than low likelihood: the root cause is external (an OS, JDK, library or
platform limitation), or closing the hole needs a redesign outside the scope of the change that found it.
"It rarely happens" or "the window is too narrow to hit" is never enough — such a defect is fixed
(see "Error handling and race conditions" in `.claude/CLAUDE.md`). Every entry whose cause is known
states what a real fix would need — which may be a change upstream.

## Triage labels

Every entry carries a `**Triage**` line with one or more of the labels below, listed in the table's
order, which runs from most to least severe — so an entry's first label is its most severe one. Each
label is written as code (in backticks), and labels are separated by `, `. A new
entry gets its labels when it is added. A resolved entry gets no label: it is deleted.

An entry with several cases may carry a label that fits only one of them; its `**Status**` line then says which
case each such label covers. `Must fix before release` and `Should fix before release` go only on an entry this
side can fix, now or with a redesign: an entry labelled `Not fixable (external)` never carries them, and its
Status says what it can lose instead.

| Label | Meaning |
| --- | --- |
| `Must fix before release` | Left as is, it corrupts data, opens a vulnerability or causes a comparably serious failure; to be fixed before the next release |
| `Should fix before release` | Not serious, but fixing it makes the product noticeably better; to be fixed before the next release |
| `Fixable with a redesign` | Hard to fix in the current architecture, but a redesign of it would close it |
| `Not fixable (external)` | Caused by an OS, framework or external API: the real fix is upstream, and nothing on this side is planned to close it — a way around the component, where one exists, has been judged not worth its cost |
| `Re-check on each update` | Its workaround or mitigation is still needed only as long as the OS or library defect is there; re-check on each update |
| `Expires over time` | Goes away by itself — once older builds stop syncing, or when a planned release removes the mechanism |
| `Accepted as spec` | Can be treated as specified behavior. Never on an entry that can lose data: where keeping data costs something else, keeping it wins ("When guarantees and costs pull apart, no data lost comes first" in [sync-architecture.md](sync-architecture.md)) |
| `Non-shipping build only` | Affects only a build that is not released, or CI; no user sees it |

## macOS: clicking a notification banner does not restore a tray-hidden window

**Triage**: `Not fixable (external)`, `Non-shipping build only`

**Status**: not fixed — external (JDK/AWT) limitation. Applies to the **Compose macOS build only**,
which is kept for internal verification and not released; the shipped macOS app is the native
SwiftUI app (`external-spec.md` §2), which is not affected. The tray icon click and relaunching the
app (single-instance forwarding, e.g. clicking the Dock icon while running) both restore the window,
so it is never unreachable; only the banner's own click-through fails, and only while tray-hidden.

### Symptom

With the window hidden to the tray on macOS, clicking a new-article desktop notification does
nothing at all — no window, no Dock icon, no sound. The banner's "Show" action button dismisses
the banner and likewise does nothing else. When the window is merely backgrounded (visible but
behind other windows), the same click brings it to front.

### Diagnosis

AWT's `TrayIcon.addActionListener(...)` is the only API `TrayIcon` offers for a click on a
`displayMessage(...)` banner, and logging on a real packaged build showed **the `ActionListener` is
never invoked** when the click happens while the window is tray-hidden (Accessory activation
policy). The restore logic itself (`main.kt`'s `activationRequests` collector) is fine: reached via
the tray-icon click or a forwarded second launch, it restores the window every time.

The likely cause is `TrayIcon`'s native macOS peer (`CTrayIcon`), which bridges
`displayMessage(...)` through the deprecated `NSUserNotification` API; its click delegate callback
(`userNotificationCenter:didActivateNotification:`) apparently is not bridged back to Java while
the app has no Dock icon (`NSApplicationActivationPolicyAccessory`). Narrowing it further would
need decompiling `CTrayIcon` or a minimal pure-AWT reproduction, neither of which has been done.

The backgrounded case working is macOS's own default click-to-activate behavior for a
Regular-policy app, not app code: it behaves the same with no notification-click wiring at all. So
`MacTray` registers no `ActionListener` and has no notification-click handling of its own. Linux's
notification-click handling (`LinuxTray`, via `LinuxNotifier`'s D-Bus `ActionInvoked` signal) is
separate and works; `KeryxTray`'s `onNotificationClicked` parameter and `main.kt`'s
`activationRequests.tryEmit(Unit)` callback exist for it.

### Ruled out

- **A bug in `main.kt`'s restore/activation-policy logic** — the same `activationRequests`
  collector restores the window correctly when reached via the tray icon or a forwarded launch.
- **Ordering of the Cocoa activation-policy promotion vs. showing the window** — promoting to
  Regular and activating first, with showing/fronting/focusing deferred a further EDT turn, made no
  difference to the notification click. The ordering stays in `main.kt` because it is what makes
  restore-from-tray via the single-instance/reopen path work.

### Workaround

None applied — the tray icon click and relaunching the app are the supported ways to bring a
tray-hidden window back on macOS.

### What a real fix would need

Bypass AWT's `TrayIcon.displayMessage()`/`ActionListener` on macOS and drive
`NSUserNotificationCenter` (or the non-deprecated `UserNotifications` framework) directly through a
JNA-based Objective-C bridge — like `MacActivationPolicy`'s raw `objc_msgSend` calls, but much
larger: it needs a runtime Objective-C class (`objc_allocateClassPair`/`class_addMethod` with a JNA
`Callback` as the implementation) as the notification center's delegate, which is high-risk native
interop (a mistake can crash the JVM) and needs several real-hardware iterations.

It will not be built: the affected Compose macOS build is not released, and the shipped SwiftUI app
gets notification clicks through `UNUserNotificationCenterDelegate` in the ordinary app lifecycle.

## Article list crashes the UI thread during heavy scroll + selection churn

**Triage**: `Not fixable (external)`, `Re-check on each update`

**Status**: not fixed — upstream Compose defect, waiting on a library update. When it fires, the window
stops responding until the app is restarted; no data is lost.

### Symptom

While the article list (middle pane) is being scrolled, the AWT event thread dies with:

```text
java.lang.IllegalArgumentException: onReuse is only expected on attached node
    at androidx.compose.ui.node.LayoutNode.onReuse(LayoutNode.kt:2262)
    at androidx.compose.runtime.Applier.reuse(Applier.kt:185)
    ...
    at androidx.compose.ui.layout.LayoutNodeSubcompositionsState.subcompose(SubcomposeLayout.kt:719)
    at androidx.compose.foundation.lazy.LazyListMeasureKt.measureLazyList-pIk1_oM(LazyListMeasure.kt:179)
    at androidx.compose.foundation.lazy.LazyListState.onScroll$foundation(LazyListState.kt:549)
```

The same exception is logged three times (captured in composition → `SEVERE [Main] Uncaught
exception in window` → `Exception in thread "AWT-EventQueue-0"`); it is the *first* error, not a
knock-on failure from an earlier one.

After it fires the window stops responding. **No data is lost** — the crash is confined to the UI
layer and never reaches the DB write path. Recovery is restarting the app.

### What triggers it

`LazyColumn` recycles the composition of rows that scroll out of view. The crash needs **two**
things at once:

1. The article list's scroll-into-view effect running — `ArticleListPaneContent`'s
   `LaunchedEffect(listState, revealRequest, …)` → `scrollToIndexIfNeeded` (`ui/home/HomeCommon.kt`).
   Of its keys only `revealRequest` changes during use: it counts the selections the user moves to another article
   (`HomeViewModel.selectionRevealRequests`). The selection's id changing on its own — a selection
   found tombstoned hands the cursor back to the article before it — does not re-key it.
2. A row with enough layout nodes. `ArticleRow`'s current structure is past the threshold.

Measured with an automated harness (see below), the crash needs the selection change and the wheel
event to alternate **15 or more times**. It is sharply deterministic around that point:

| Interleaved selection changes | Reproduced |
| --- | --- |
| 14 | 0 / 5 |
| 15 | 5 / 5 |
| 20, 60 | 5 / 5 |

In terms of real gestures, that means one of:

- **Holding ↓ / ↑ / J / K** (the OS key auto-repeat fires ~25–30 times a second, so 15 repeats is
  roughly half a second) while the wheel or trackpad is also scrolling.
- Pressing those keys **while macOS inertial scrolling is still running** — a flick keeps emitting
  wheel events for over a second after the fingers lift, so the two overlap without the user doing
  anything deliberately simultaneous. This is the most likely way it is hit in practice.
- Clicking through articles very rapidly while scrolling. A click on a row that is only
  *partially* visible at a viewport edge also scrolls (`scrollToIndexIfNeeded` is a no-op only when
  the row is fully in view); right-click counts too, since it selects the row as well.

### What does *not* trigger it

Verified not to reproduce, so "it crashed while I left it alone" is not this bug:

- A **single** selection change, even with the wheel turned during its scroll animation (0 / 5).
- The list going from empty to non-empty — startup restore, or a refresh landing with unread-only
  on (0 / 5).
- Background feed refresh, cloud sync, cache cleanup, read/unread and star toggles, and
  "mark all read". None of these is a selection the user makes, so the effect never re-keys.

### Cause

An internal invariant violation inside Compose's own lazy-list item recycling: the `LayoutNode`
pulled from the reuse pool has already been detached when `onReuse()` asserts it is attached. No
misuse of the Compose API was found on the app side — a programmatic scroll concurrent with a user
scroll is legitimate and should not corrupt the reuse pool.

The bug is **latent and sensitive to the number of layout nodes per row**, not to anything specific
the row does. This was established by taking the article card's *previous* metadata line (a single
joined `Text`) and wrapping it in the same extra `Row`/`Spacer` nesting the current one uses: that
alone reproduces the crash. So the metadata-line change that preceded the first report did not
introduce the defect — it only pushed the row past the threshold that exposes it.

Upstream reports of the same assertion:
[compose-multiplatform#3977](https://github.com/JetBrains/compose-multiplatform/issues/3977),
[issuetracker 303256075](https://issuetracker.google.com/issues/303256075).
The crash still reproduces on the versions this app uses — see "Re-checking after a library update"
below for the last check.

### Mitigation: fewer nodes per row

Since the bug is node-count sensitive, `ArticleRow`'s node count was reduced without any visible
change: three `Spacer`s (a fixed-gap composable, and therefore its own `LayoutNode`) were replaced
with a leading/trailing `Modifier.padding` on the adjacent element instead (a modifier attaches to
the *existing* `LayoutNode`, so it adds no node), and the favicon's wrapping `Box` was replaced
with a direct `AsyncImage`/`Spacer` choice. This took the row from 12 always-present nodes down to
8 — fewer than the row had *before* the metadata-line change that first exposed this bug (9 nodes).
See "Gaps and node count" in the `ui-guidelines` skill for the pattern; do not reintroduce a
`Spacer` for a plain fixed gap in this row (or any other `LazyColumn` row).

Measured effect: at 12 nodes, `ArticleReuseCrashRepro` reproduced the crash 5/5 with the
selection/wheel alternation threshold at 15. After the reduction to 8 nodes, it no longer
reproduces at all in that harness, even at 10x the original threshold (150 alternations, 3/3
clean; the committed test runs 60, comfortably above the old threshold, also 0/5).

**This is a mitigation, not a fix.** It does not touch the underlying Compose defect, so:

- It is not proof the crash can never happen — only that it takes more provocation than the
  harness's most aggressive tested setting to trigger with the current row structure.
- A future change that adds nodes back to this row (or any other `LazyColumn` row sharing the same
  reuse pool) can reduce or remove this margin again, the same way the metadata-line change did.
- `gutter Box` (the 8dp-wide star/unread-dot container) was **not** touched — removing it would
  need the star icon and unread dot repositioned via manual offsets instead of `Box`/`align()`,
  which was judged too risky for the node it would save.
- The Android row swipe (`ui/home/ArticleRowSwipe.kt`) is built from modifiers on the row's own node
  (`pointerInput`, `drawBehind`, `absoluteOffset`) rather than M3's `SwipeToDismissBox`, which would wrap
  the row in two to three more nodes. Move it to `SwipeToDismissBox` once this defect is fixed upstream
  (see "Standard components over custom drawing" exception 3 in the `ui-guidelines` skill).

### Ruled out

Each of these was tested against the deterministic repro and made no difference:

- The pane's `VerticalScrollbarIfNeeded` sharing the `LazyListState`.
- `Modifier.nativeContextMenu` on the row (its per-row `remember` / effects / `pointerInput`).
- Coil's `AsyncImage` — never composes in the repro, since no favicon is set.
- `stringResource` lookups in the row.
- Compose version skew: `runtime` / `foundation` / `ui` all resolve to a single version, and the
  `org.jetbrains.compose.*` and `androidx.compose.*` desktop artifacts on the classpath are empty
  alias jars, so there is no duplicate-class conflict. The `compose-material3` pin (currently `1.9.0`,
  `gradle/libs.versions.toml`) is also not a factor — re-check the latest stable release before
  ruling this out again on a future bump, per "Re-checking after a library update" below.

### Workarounds that did not work

Listed so they are not tried again:

- Replacing the animated scroll (`animateScrollToItem` / `animateScrollBy`) with the instant
  `scrollToItem` / `scrollBy`.
- Waiting for `isScrollInProgress` to clear before scrolling into view.
- Both of the above combined.
- `requestScrollToItem`, which defers the scroll to the next measure pass.
- Upgrading to a newer Compose Multiplatform pre-release (confirmed to actually resolve in the
  dependency graph): it still reproduced 5 / 5. Whether a later release fixes it is tracked under
  "Re-checking after a library update" below.

The only thing that prevents it is removing the scroll-into-view behaviour entirely, which would
mean the selected article can sit off-screen during keyboard navigation. That is a worse trade than
the crash's low frequency, so it was not taken.

### What a real fix would need

A fix upstream in Compose's lazy-list item reuse, so that a `LayoutNode` taken from the reuse pool is never
already detached (the reports linked under "Cause"). "Re-checking after a library update" below shows when it
has landed; the node-count mitigation, the harness's `@Ignore` and the "Gaps and node count" section of the
`ui-guidelines` skill can then go, and the Android row swipe moves to `SwipeToDismissBox` (see "Mitigation: fewer nodes per row" above).

### Re-checking after a library update

A disabled regression harness is kept at
`composeApp/src/desktopTest/kotlin/works/merc/keryx/app/ui/home/ArticleReuseCrashRepro.kt`. It
drives the same desktop code path as a real wheel scroll, so it needs no manual interaction.

**Test against the pre-mitigation structure, not the current one** — per "Measured effect" above,
the current 8-node `ArticleRow` already passes this harness cleanly regardless of whether the
upstream bug is fixed, so running it as-is proves nothing. First revert `ArticleRow`
(`ArticleRowComponents.kt`) to its pre-mitigation structure: `Spacer`-separated gaps and a
`Box`-wrapped favicon, rather than the `Modifier.padding`-folded gaps and `AsyncImage`/`Spacer`
branch currently there (see the inline comment at the favicon branch, and the "cut ArticleRow's
LazyColumn item node count" commit, a0d35cbd (#66), for the diff to reverse — the row has changed
since, so rebuild that structure by hand rather than reverse-applying it, and count the row's
always-present nodes: 12, against the current 8). Then remove `@Ignore` and run it
a few times:

```bash
./gradlew :composeApp:desktopTest --tests '*ArticleReuseCrashRepro*' --rerun-tasks
```

The harness bumps `revealRequest` with each selection, since that is what re-keys the scroll-into-view
effect (see "What triggers it" above). A harness that only changes the selected id never runs the
effect and passes whether or not the bug is there.

Last re-checked on 2026-11-20, with Compose Multiplatform 1.11.1 and `compose-material3` 1.9.0: the
pre-mitigation structure reproduced the crash 5 / 5, and the current structure 0 / 5.

If it passes repeatedly at this pre-mitigation structure, the upstream fix has landed: delete this
entry (or keep the test as a normal regression test), keep `ArticleRow` reverted to the
pre-mitigation structure, and remove the "Gaps and node count" section from the `ui-guidelines`
skill — it only exists to document this workaround. If it still fails, restore both the `@Ignore`
and the node-count mitigation (revert the temporary change).

## macOS: clicking exactly at a list row's edge selects the neighbouring row

**Triage**: `Accepted as spec`, `Non-shipping build only`

**Status**: not fixed — it is macOS's own behaviour, reproduced with the same aim in Apple's Notes
app. The app-side geometry it was first blamed on was measured and found exact (`ListRowHitAreaTest`,
in `composeApp/src/desktopTest/.../ui/home/`, pins it).
This entry concerns the **Compose desktop build on macOS** (kept for internal verification; the
shipped macOS app is the native SwiftUI app, `external-spec.md` §2) — the list rows, test and
measurements below are all the Compose ones.

### Symptom

Aim at the very bottom edge of a selected feed / folder / tag / article row — close enough that the
cursor visibly overlaps the selection highlight — and click: the row *below* is selected instead.
Since rows are separated by a 4dp gap, the newly selected row's highlight then begins a visible
distance below where the click appeared to land, which reads as the selection jumping past the
click. Reported repeatedly as "clicking inside the highlight selects the item underneath".

### Diagnosis

Both halves of the obvious explanation — "the highlight and the hit area disagree" and "the
pointer coordinates are offset" — were measured directly, and both are exact.

**The highlight matches the band.** A temporary test captured the rendered pane and read back
pixels: at density 2.0 the three article bands were `[48, 126)`, `[126, 204)`, `[204, 282)` — that
is, adjacent bands are contiguous with no unaccounted-for space between them — and the selected
row's highlight painted rows 126..203 of that middle band, i.e. every pixel of it.

**The coordinates match too.** A temporary AWT `MouseMotionAdapter` on the window logged the raw
event Y alongside the Y that Compose's pointer input received for the same motion. The difference
was **0**, at both the top and the bottom of the pane, at density 2.0. There is no offset to
correct.

**What is left is the cursor itself.** macOS draws the arrow cursor as a black glyph with a white
outline, and the hotspot is the tip of the *black* glyph — so the point the eye reads as "the tip"
sits 1–2 physical pixels *above* the real hotspot. Aiming to just touch an edge therefore puts the
hotspot just past it. This matches every observed detail: it happens at the edge and nowhere else,
it is independent of scroll position, and the size of the effect does not change with the gap.

**It reproduces in a native app.** The same aim in Apple's Notes app selects the neighbouring note
the same way. Whatever the exact per-pixel cause, matching it is not a defect in this app.

### Ruled out

- **`apple.awt.fullWindowContent` / `transparentTitleBar`.** Suspected of shifting the window's
  content coordinate origin relative to what AppKit hit-tests. Disabled experimentally — the title
  bar came back and the behaviour was unchanged.
- **The feed list's drag machinery.** `FeedListDragController` resolves boundaries and row halves
  for drop placement only; it never calls `selectFilter`. Selection is entirely each row's own
  `listRowClickable`, so `bandAt` / `resolveHitBand` / `resolveRowHalf` cannot influence it.
- **Modifier order, asymmetric padding, and the gap split.** `ListRowHitAreaTest` sweeps 1px at a
  time across each boundary (article↔article, folder header↔first feed, feed↔feed, tag-nested
  feed↔feed) and asserts that adjacent bands are contiguous and that the resolution flips exactly
  at the shared boundary.
- **Shrinking the gap.** Tried at 6dp, 4dp, 2dp, and 0dp (highlight filling the whole band, no
  margin at all). Each step narrowed the window in which the effect occurs but none removed it —
  consistent with the cause being where the click lands, not where the rows are.
- **Compose itself.** Notes is a native AppKit app and behaves the same way, and the cursor
  hotspot is decided by the OS, so nothing here is specific to the Compose build. (The SwiftUI app's
  native lists were not measured for this.)

### Why this is not worked around

Compensating would mean biasing each row's hit area upwards relative to its highlight. That trades
one edge for the other: clicking near the *top* of a highlight would then select the row above.
There is no bias that fixes both edges, and the platform's own apps do not apply one.

### What a real fix would need

Nothing on this side: the rows' geometry is exact, and the click lands where macOS puts the cursor's
hotspot. Only macOS drawing the cursor so that its visible tip is the hotspot would remove it.

## A sync merge holds the database's write lock for its whole length

**Triage**: `Fixable with a redesign`

**Status**: not fixed — closing it needs a redesign of the merge outside the scope of the change that
found it (see "What a real fix would need"). It is limited in size where data is large: an ordinary sync merges only
the few rows that changed, and a base is merged segment by segment, each at most a few MiB and in a transaction of its own
("Receiving" in [sync-architecture.md](sync-architecture.md)). What can still hold the lock long is a receive of very many
deltas no base covers yet, which are folded and merged at once, a receive from a generation this device has left, whose base is folded
with all its segments and merged at once, and the merge of a pre-delta database.

### Symptom

While a sync merges, every other write to the local database waits. A write that waits longer than
`busy_timeout` (`SQLITE_BUSY_TIMEOUT_MS`, 5 s) fails with `SQLITE_BUSY`: a read/star change or a feed-list or
settings write handed off by the UI is reported as a local-write failure in the notification center
(`LocalWriteFailureReporter`) and the UI undoes it, and a feed refresh's apply step fails for that cycle.

### Diagnosis

`DatabaseMerger.merge` runs every `MergeSql` statement inside one transaction on its dedicated connection,
so the write lock is held from the first statement to the commit or rollback, and the time grows with the
number of rows merged. A segment or an ordinary receive is short. The deltas of one receive are folded into one
file, though, and their number is bounded only by the folds other devices make; the base of a left generation and a pre-delta database hold every synced row. With
enough of any, the merge exceeds `busy_timeout`. A constraint failure whose verdict needs the deferred re-run (a FOREIGN KEY failure with
violations already in main, and on Android any constraint failure with violations already in main) holds
it longer still, since the remaining statements run a second time; other constraint failures do not re-run
(see "Merge Failure Classification" in [sync-architecture.md](sync-architecture.md)).

For scale only: a one-off measurement on one desktop machine, with 20,000 articles of about 2 KB each,
took about 350 ms for a successful merge and about 1.7x that for a failure that needed the re-run. No test
in the repository reproduces these figures, so they go stale as the merge changes; the claims above do not
depend on them.

### Ruled out

- **A longer `busy_timeout`** only moves the size at which writes start failing, and makes every write
  that waits on the merge wait longer.
- **WAL mode** lets readers run alongside the merge, but writers are still serialized behind it.
- **Splitting such a merge as it stands** would let a failure or a crash leave a half-applied merge behind while
  `sync_applied` says nothing about it. A base's segments avoid it by each recording its own name.

### What a real fix would need

The deltas of a receive merged in bounded groups, each recorded in `sync_applied` with its own rows and leaving the
database consistent (foreign-key-safe order), and a pre-delta database applied in bounded transactions, taken as merged only
after the last one, so the lock is released between them and a merge interrupted at any point is simply completed by the next
sync. It has to keep every guarantee in "Merge (`DatabaseMerger` + `MergeSql`)" and "Merge Failure
Classification" in [sync-architecture.md](sync-architecture.md) — including the classification's
in-transaction checks — and the FTS rule that the merge is followed by the `search_text` recomputation and
`indexMissing()`.

## The daily rebuild of the search index holds the database for its whole length

**Triage**: `Fixable with a redesign`

**Status**: not fixed. Indexing new articles, which a sync can bring by the tens of thousands, is done in short transactions
(`FtsManager.indexMissing`); the daily rebuild is not.

### Symptom

With very many articles, a change made or a search run while the index is being rebuilt can wait longer than `busy_timeout` (5 s). The change is
then reported as a local-write failure and undone, and the search shows no hits.

### Diagnosis

`FtsManager.rebuildIndex` runs FTS5's `'rebuild'`, a single statement that indexes every article again, in one transaction. It starts
only while the app is idle, at most once a day, but nothing keeps the user from acting while it runs. How long it takes has not
been measured; indexing 20,000 articles of 6 KB in one transaction took 39 s on a desktop.

### Why it is not closed

`'rebuild'` cannot be cut into parts, and the article text it replaces is no longer known, which an external-content index needs
to take a single row out.

### What a real fix would need

Keeping, for each indexed article, the text it was indexed with (or a mark set by every change of it), so that only stale rows are
indexed anew, some at a time; or building a second index beside the live one and switching over.

## `tags.v2_id` / `folders.v2_id` are temporary and must be removed eventually

**Triage**: `Expires over time`

**Status**: not fixed — a deliberate transitional column. It is needed only while devices that ran schema
version 2 are upgrading, and removing it needs the steps under "What a real fix would need".

### Why it exists

Before version 3 a tag's or folder's id was a random UUIDv4; the v2→v3 migration re-keyed each row onto the id its
creation-time name derives from and kept the pre-upgrade id in `v2_id`. Two devices that shared that v2 id still
recognise each other's row even if one renamed it before the rename reached the other, which would otherwise derive
a different name-derived id on each device: the pair `(v2_id, id)` is an identity edge (`ks_v2_edge`), and every merge
moves all rows of one identity onto its canonical id, the smallest row id of the identity — never a pre-upgrade id (see "Identities of tags
and folders" in [sync-architecture.md](sync-architecture.md)). The column travels in transport files, as do the edge
tables in full sends and bases, and is NULL on a row created after the migration.

### Why it cannot simply be dropped once every device has upgraded

A device converges on the canonical id only once it has seen every edge of the identity — in practice, once every
device that shared the v2 row has synced its full send (or a base containing it) and every other device has merged
it. Until then two devices can still hold the identity under different ids, and the edges (from the column and from
`ks_v2_edge`) are what lets the next merge move them together. Dropping the column, or the edges, before that would
let a merge import the other device's row under a second id: both rows share the name (same-named rows are allowed)
and are numbered by the UI — one logical tag or folder split in two.

### What a real fix would need

`v2_id` may be removed only when the following conditions hold:

- **Every device has converged on the canonical ids.** Every device that ran schema version 2 has joined with a full
  send (which carries its edges), and every device has merged a state containing all of them — so no two devices hold
  one identity under different ids, and no cloud file still carries a row at a non-canonical id. This is an
  operational assumption about which devices still exist and how old the cloud data is, not something one device can
  verify; a version that drops the column should, for example, first ship a release that keeps the edges for a long
  enough period, or reset the cloud data once (a new generation, which every device rejoins with a full send from its
  converged state).
- **SQLite `DROP COLUMN` is supported on every targeted platform.** `ALTER TABLE … DROP COLUMN` needs SQLite ≥ 3.35. Check the bundled versions in `gradle/libs.versions.toml`
  (`sqlite-jdbc` on desktop, `requery-sqlite-android` on Android — see `.claude/rules/android-sqlite-bundling.md`)
  rather than trusting a number written here, and on Apple (which uses the OS's own SQLite) confirm on a real device
  of the oldest supported OS before relying on it.

The removal must be performed by a schema migration after version 3 (the next version not used yet) and must follow this order:

1. **Move any remaining row onto its canonical id before dropping anything**, by the same rule as the merge's identity
   step (`V2IdentitySql`: smallest row id of each identity in `ks_v2_edge`), moving `feed_tags.tag_id`, unsent
   `sync_outbox` entries and — through `ks_id_remap` — `local_settings` references, and **ensure `ks_id_remap` maps
   every non-canonical id of every identity in `ks_v2_edge` onto its canonical id** — including ids only another
   device used, and pre-upgrade ids. `ks_feed_folder_raw.folder_id` is **not** rewritten: a raw assignment is never
   changed by canonicalization (it is what ties between assignments are settled on), so an alias stays there, and the
   remap triggers re-resolve `feeds.folder_id` through `ks_id_remap` — which is why every alias must have its entry
   before the edges that would otherwise reveal it are dropped.
2. **Drop `v2_id` from `tags` and `folders`, and drop `ks_v2_edge`.**
3. **Remove the identity step and the edges from the sync code and transport format:** `V2IdentitySql`, the edge
   recording in `MergeSql`, `TransportSchema` (`v2_id` and `folder_v2_edges` / `tag_v2_edges`, with a transport
   migration), `ReduceSql`'s edge fold, `DeltaExportSql`, `MergeSchema`, and the re-key logic itself. `ks_id_remap`
   stays (stale ids held outside the database still resolve through it).

## Google Drive: an upload can overwrite another device's upload unnoticed

**Triage**: `Not fixable (external)`, `Expires over time`

**Status**: not fixed — external (Google Drive API) limitation: Drive offers no conditional content
update. Delta sync confines it to the two files that are ever replaced — the sync pointer and the
pre-delta `keryx.db.gz` stub; delta and base files are never overwritten. One case can still lose data (see
"What can be lost").
The stub's case goes away at v1.0.0 (the `Expires over time` part); the pointer's stays for as long as Drive offers
no conditional content update.

### Symptom

Two devices replacing the same file through Google Drive at the same moment can both pass the revision check;
the later write then replaces the earlier one without either device seeing a conflict.

### Diagnosis

Every other provider makes the revision check part of the write itself (Dropbox's `rev`, sent with
`strict_conflict` so that a file deleted since is not written either; the `If-Match` of OneDrive and Nextcloud), so the server refuses a write based on a stale revision. Drive has no such
precondition: neither `files.update` nor its media upload documents an ETag / `If-Match` check or a
`412` response in the Drive API v3 reference. `GoogleDriveStorage.upload` therefore reads the current
`version` and compares it before writing, which leaves a window between the read and the write. It reads
the file the expected revision names by its id, since the name query — `files.list` can lag behind a write — may miss
that file or show it as it was, and never creates one, so the lag cannot turn a revision-checked write into a second
file, nor send it into a file renamed since. To
re-check whether this still holds, look in the official `files.update` reference (and its media upload)
for an ETag / `If-Match` precondition or a documented `412`.

Drive has no atomic create-if-absent either, and its listing is eventually consistent, so two devices
creating the same name can both succeed. For delta and base files that is harmless: a name embeds the hash of
the content, so two files with one name are the same file.

### What can be lost

- **The pointer** (`keryx-sync.json`): every pointer replacement is revision-checked — a reset, a self-repair of a
  retired generation, and the move from transport format 3, which every device of this build makes on its own, so two
  devices updated at about the same time can race in ordinary sync — and two devices replacing it at once can both
  succeed. The overwritten write's generation is then pointed at by nothing, yet may hold what no other generation does:
  its writer's full state (a move folds the writer's unsent changes into it) and any delta a device that read the
  pointer while it named that generation sent there. Nothing is lost: no file of it is deleted until a device of this
  build has received it, and it reaches every device even when neither its writer nor the device that sent there ever
  syncs again. The winning pointer names in `"replaced"` only the generation its writer replaced (a move's and a
  self-repair's name none), so every device in the overwritten generation receives from it before leaving and retires it with its receipt
  marker after its send ("Cloud File Structure" in [sync-architecture.md](sync-architecture.md)); and every other device takes it up as an
  orphaned generation — unmarked, pointed at by nothing, a file of it older than the pointer — receives every file of
  it once and sends what it holds, and only then marks it, which starts the usual 30 days ("Orphaned generations" under
  "Stale Generations and Archives" in [sync-architecture.md](sync-architecture.md)). What remains is cost: every device
  downloads the overwritten generation's files once (at least one full base), an hour or more after the race, since a
  generation is taken up only once the pointer is an hour old, so a generation still being created is never taken for
  an orphaned one; and should Drive's check let such a generation become current after a device marked it anyway, the
  self-repair replaces it once more (a needless switch, with its full sends). Two first devices creating the pointer at
  once resolve the same way. A reset that loses this race to a move from transport format 3 ends with what it would have had after
  losing cleanly: the move received the format-3 generation before replacing it, so the move's generation, now current,
  holds what the reset's discard of that generation drops — as a reset refused by the move's write would have left it —
  and the reset's own generation is handled as any overwritten one above. A move interrupted after uploading its base
  and before its pointer write leaves a generation no pointer ever named, which other devices take up as an orphaned
  generation after a later reset, with the same result as a reset that lost to a move.
  - One case of this window leaves two pointers: a first device that lost the pointer's creation marks its own
    generation retired ("Stale Generations and Archives" in [sync-architecture.md](sync-architecture.md)) and syncs
    again at once; if Drive's lookup still does not show the winner's pointer, the device creates a second pointer.
    It keeps the lost generation recorded (`ks_retire_lost`) until it has left it and the pointer it read does not name
    it, so that pointer names a fresh generation, never the retired one, whether or not the marker is listed yet. No
    data is lost: while the listing shows two pointers of different revisions a sync deletes no stale file and ends no
    receiving from a left generation, so the retired generation's files stay while a listing shows both pointers; a
    listing that shows only one lets the usual 30-day rule apply, which is harmless here, since neither pointer names the
    retired generation. A duplicate left in place would hold those up for good, so a sync whose listing shows two
    pointers deletes, at its end and best-effort, every pointer file but the one with the lowest id — the one every
    device's lookup by name reads ("What" under "Stale Generations and Archives" in
    [sync-architecture.md](sync-architecture.md)); one the name lookup does not show yet is left alone, and the next sync
    that lists one pointer deletes as usual. Nothing rests on that deletion: it only lets the deletion of stale files and
    the end of receiving from a left generation go on. A device reading either pointer syncs into a
    generation that is not retired. Should a pointer still name a retired generation (an earlier build), a device of
    this build that lists its marker replaces that generation ("Self-repair" under "Stale Generations and Archives").
  - A pointer creation is made under a reserved file id (`ks_pointer_pending`, step 1 of "Sync Flow" in
    [sync-architecture.md](sync-architecture.md)), so one that landed with its response lost is still found by that id
    while the listing misses it. Two creations at nearly the same time defeat that: the race resolution keeps the file
    with the lower id and deletes the other, so a device whose create's outcome it never learned (the response lost, or
    the check after the create failing) and whose file was the one deleted finds a 404 by its id, gets "in use" when it
    sends the creation again under that id, finds a 404 again and, while the listing still misses the winner's pointer,
    takes the pointer as absent, and the case above follows. Nor is a creation settled when step 1's name lookup finds another device's pointer while it is
    pending: the device reads and joins that pointer, and the join drops the record without sending the creation again.
    Should the original request still land after that, it makes a second pointer naming the generation the device left
    — which no pointer was known to name, so it marked it when leaving (step 1 of "Sync Flow") — and this is the case
    above: a device reading that pointer replaces the generation ("Self-repair"). A reserved creation that loses the race
    deletes its own file only best-effort: should that delete fail too, a duplicate pointer with the larger id remains.
    It names the generation this device goes on to leave (marking it as it leaves), so it is the same duplicate pointer
    "Self-repair" handles.
  - A creation whose reserved id does not find it (404) is settled by sending it again under the same id, which Drive
    documents as safe and answers with `409 Conflict` once a create under the id has succeeded ("Use a pre-generated ID
    to upload files" in the Drive API's upload guide). The documentation does not say what a create under the id of a
    file that has since been deleted gets; Keryx takes it to be the same 409 (the file is then really absent, and the
    device replaces its generation). Were Drive to create the file again instead, a pointer created by this device and
    then removed from outside the app would be re-created for its generation rather than that generation replaced ("Never
    pointed at again" in [sync-architecture.md](sync-architecture.md)) — the earlier builds' behavior, repaired as
    above if that generation is retired; were it to answer another error, the device's syncs would fail until it
    disconnects and connects again. A real fix needs Drive to document the answer.
  - A reset looks the pointer up as a sync does — by name, then through the revision this device knows — so the
    listing's lag alone does not make it create a second pointer. Should both lookups miss it, though (the device knows
    no revision of the pointer in place: another device's reset replaced it, which this device has not seen yet), the
    reset creates a second pointer next to it, and only that pointer is retired by nothing: the reset marks no
    generation that pointer names, since it never learned it. This device's own generation is recorded to be marked
    only once a later sync reads the pointer naming the reset's generation, so a creation that only seemed to win marks
    nothing wrongly. The generation the hidden pointer names then stays in the cloud unmarked until a device that does
    not read that pointer takes it up as an orphaned generation, receives from it and marks it ("Orphaned generations"
    in [sync-architecture.md](sync-architecture.md)) — while the listing shows both pointers, no device does, and its
    files are not deleted. Its data is not at stake: the created pointer names as replaced only the reset's own
    generation (or none, `"replaced":null`), so a device in the hidden pointer's generation that reads it receives from
    its own generation before leaving it, and one that reads the hidden pointer stays where it is (should it find the
    marker, it repairs the generation after receiving from it). Storage and transfers, not data, are what this costs,
    and only on Drive. A real fix needs the lookup by name to be
    consistent, or a create-if-absent on Drive.
- **The pre-delta stub** (`keryx.db.gz`): a build older than delta sync can overwrite the stub with its full
  database. The legacy watch notices the changed revision, merges that database (recording what it changes, so
  it reaches every device as deltas) and puts the stub back. If the older build's overwrite and the stub's
  replacement land in the same window, that one write of the older build is lost. The window also reaches a file a
  reset renamed because it was too large to download ("Resetting (Archiving) Cloud Data" in
  [sync-architecture.md](sync-architecture.md)): Drive writes by file id, so a write another device or an older build
  had already checked against the file before the rename lands in the archive and replaces what it kept (a stub, say).
  The reverse holds too: contents an older build writes into the
  same file between the reset's last look at it and the rename go into the archive, unmerged, and are recovered by hand;
  so do those written into another file of the name while a migration renames it (see below). Dropbox's move takes no
  revision either, but its answer shows that the contents changed, and the file is moved back for the next look at it; there
  they stay in the archive only when the move back fails, another file has taken the name by then, or the app is stopped
  between the two moves. Such a file can be reached by
  a late write as well: a stub another device had already checked against it replaces what the renamed file kept. That
  device had merged what it checked, so only what an older build wrote after the check is lost, as in the case above.
  Two devices that reset at the same time can also both rename the file, on Dropbox as well: it then ends under the second
  name, with its contents intact. Moving it by its path instead of its id would avoid that on Dropbox, but could archive,
  unmerged, a file an older build has written there since.
  Archiving a copy instead would need room for a second file of over 1 GiB, and would miss what is written between the
  copy and the removal of the original. Another file of the same name, which two older builds creating it at once can leave,
  is taken in before the stub is placed ("Migration from the Pre-Delta Format"), but not one the listing does not show
  yet, nor one left where v0.30.0 had already placed the stub: what only that file holds reaches the others when the
  device that wrote it syncs again, and otherwise stays in it, to be recovered by hand. This lasts only as long as
  builds older than delta sync are still syncing to the same Drive; the stub and the watch go away at v1.0.0.
  This case is an exception to sync resting only on what every cloud storage offers ("Only what every cloud storage
  offers" under "Design Philosophy" in [sync-architecture.md](sync-architecture.md)): keeping that write needs the
  compare-and-set Drive lacks.

### Ruled out

- **The sync retry loop** retries only a conflict it detected; an overwrite inside the window is not
  one.
- **Inferring the overwrite from the version the write returns** — `version` counts every server-side
  change to the file, metadata included, so a jump of more than one does not prove another upload.
- **A lock file** — creating it is itself an unconditional Drive write, with the same window.

### What a real fix would need

A server-side precondition on Drive's content update (an `If-Match` on `files.update`, or equivalent).
With it, `upload` would pass `expectedRev` to the write itself, as the OneDrive and Nextcloud storages do.

## Android 11 and earlier: an unreachable Keystore can read as "not connected"

**Triage**: `Not fixable (external)`

**Status**: not fixed — external (Android's Keystore API before Android 12). Nothing is lost: the encrypted
token file is kept, so the next read that reaches the Keystore finds the account connected again, and local
changes made meanwhile stay recorded for the next sync. Android 12 (API 31) and later are not affected.

### Symptom

While the Keystore service cannot be reached, the cloud provider is shown as not connected, and an automatic
sync is skipped instead of failing with "try again later". A sync already running can report that the account
has to be connected again. Connecting again works, but is not needed.

### Diagnosis

`KeystoreTokenStorage.loadSecret` looks the key up with `KeyStore.getKey`, and takes null as "no such key". On
API 26–30 null also covers a lost connection to the Keystore service: `android.security.KeyStore.contains()`
catches the `RemoteException` and returns false, and `AndroidKeyStoreSpi.engineGetKey()` turns that into null
(AOSP release branches for Android 8 to 11). From API 31 on, only `KEY_NOT_FOUND` gives null, and any other
failure is thrown, which `loadSecret` reports as a read failure.

### Ruled out

- **Asking in another way.** `containsAlias`, `isKeyEntry` and `aliases` rest on the same calls and hide the
  failure the same way.
- **Taking null as a read failure while the encrypted file exists.** A device whose key is really gone (a
  Keystore reset) would then stay connected, failing every sync with "try again later", when what helps is
  connecting again.
- **Probing the Keystore with another key.** The probe is a separate call at another moment, so its success
  does not show that the lookup before or after it reached the service.

### What a real fix would need

A public API that tells the two apart, or a `minSdk` of 31 or later.

## Windows / Linux: a secret store that cannot be opened at startup reads as "not connected"

**Triage**: `Fixable with a redesign`

**Status**: not fixed — telling a store that is down for now from one the system does not have needs a design of its
own, outside the scope of the change that found this. The stored credentials are not touched, so a later start that
can open the store finds the account connected again.

### Symptom

The cloud provider is shown as not connected, and automatic syncs are skipped, until the app is restarted with the
store available. Connecting again works, but saves the new credentials to the plaintext file (with the usual
warning), and a later start that can open the store reads the older ones in it first. If the user connected **another account** in
between, the app then goes back to the earlier account without a word: this device's data is sent there, and nothing more is
exchanged with the account chosen last. Disconnecting while the store can be opened, then connecting the wanted account, ends it.

### Diagnosis

`KeyringTokenStorage` opens the store once, when it is constructed, and `LibSecretTokenStorage` (inside the Snap)
loads libsecret once per process. When that fails the backend is null for the rest of the process, and `loadSecret`
answers `Ok(null)`, the same as an empty store. With no plaintext file either, `CloudSession.connectedType()` then
reports the provider as disconnected. A failure after the store was opened is not affected: it is an `Err`, except
where the backend itself cannot tell it from a missing entry (see "Token-store reads" in
[error-design.md](error-design.md)).

### Ruled out

- **Answering `Err` whenever the backend is null.** On a system that has no secret store, a selected provider whose
  credentials are gone would stay connected, failing every sync with "try again later", when what helps is
  connecting again.

### What a real fix would need

Opening the store again on a later read instead of keeping the first failure, and a way to know that credentials were
saved to it (a marker kept outside the store, say), so that only then does a store that cannot be opened count as a
read failure — and that says where the latest credentials were saved, so that older ones are never read before them.

## OneDrive: a revision-checked upload to a removed file is undocumented

**Triage**: `Not fixable (external)`

**Status**: not fixed — external (Microsoft Graph) documentation gap. Under RFC 9110 OneDrive does not create the
file. A 412 is taken as a conflict; a 404 or another error fails that sync for now, and the next sync reads the
pointer again and finds it gone. Either way nothing is lost. Should Microsoft create the file against the RFC, nothing
is lost either: the pointer written names in `"replaced"` the generation its writer replaced, so a device that started a
generation of its own meanwhile receives from it before leaving it ("Cloud File Structure" and "Never pointed at again"
in [sync-architecture.md](sync-architecture.md)). A stub written that way is harmless, since what is put in place is
the stub.

### Symptom

None observed. A revision-checked write — the sync pointer on a reset, a self-repair or the move from transport
format 3, the pre-delta `keryx.db.gz` stub — whose file is removed between the device's read and its write gets an answer from OneDrive that the
documentation does not pin down.

### Diagnosis

`CloudStorage.upload` promises that a revision-checked write never creates the file. `OneDriveStorage.upload` sends
the expected `eTag` as `If-Match` on `PUT …:/content` and takes a 412 as a conflict. Graph's `driveitem-put-content`
reference does not mention `If-Match`; its error table has only "412: A precondition provided in the request (such
as an if-match header) doesn't match the resource's current state". RFC 9110 §13.1.1 says a server must not perform a
request whose `If-Match` is false, as it is for a missing resource, so the file should not be created; whether the
answer is 412 or 404 is not determined. The other providers keep the promise in a documented or verifiable way:
Dropbox through `strict_conflict` (`CommitInfo` in Dropbox's `files.stone`), Nextcloud by answering 412 (sabre/dav's
`Server::checkPreconditions`), and Google Drive by reading the file by id before updating it, never creating one.

### What a real fix would need

Microsoft documenting the behavior. To re-check, look in Graph's `driveitem-put-content` reference and its
documentation of conditional requests for `If-Match` and how a missing item is answered.

## Delta sync: a reset's discard can be undone when its pointer is replaced unread

**Triage**: `Fixable with a redesign`

**Status**: not fixed — keeping a reset's discard apart from the pointer's content needs a redesign of how discards
are recorded (see "What a real fix would need"). Nothing is lost: what a confirmed reset discarded can come back on
every device, only while its marker is unplaced and the pointer naming it was replaced by a write that could not read
it (a reset over a pointer it reads as unusable, or an earlier build's reset). A discard the pointer's `"discarded"`
list carried, or one this build trimmed from it, can come back the same way while a device's listing misses its
marker and the generation's files still exist (see "Symptom").

### Symptom

A reset of generation `<X>` to `<P>` places the marker `ks-<X>-<P>-v4-retired.json` after its pointer write, best
effort; should that fail, the resetting device retries it in each later sync
(`ks_retire_confirmed`), and until a placement succeeds the discard is kept in the cloud only by `<P>`'s
pointer, whose `"replaced"` names `<X>`. A device whose sync knows that field places the marker too, best effort — not
while its listing shows two pointers (Google Drive's duplicate) or no file of `<X>`, and a failure is only logged, for
its next sync to try again — so a device can read the field and still place none. Every write of this build that
replaces that pointer — a reset, a self-repair, a move from format 3 — reads it first and places the marker, failing
before it writes anything if it cannot ("Orphaned generations" under "Stale Generations and Archives" in
[sync-architecture.md](sync-architecture.md)). Two writes replace the pointer without that step:

- a reset over a pointer it reads as **unusable** — it does not parse, or is too large (a pointer that cannot be
  downloaded, or is of a newer format, fails the reset instead). Repairing such a pointer is what a reset is for, so it
  goes on, and the field is gone with the pointer's content — and with it the pointer's `"discarded"` list, which
  every other write of this build carries on (each earlier reset's discard, "Cloud File Structure" in
  [sync-architecture.md](sync-architecture.md));
- a reset by an **earlier build** (one without the `"replaced"` field), which writes a format-3 pointer over it and
  drops the `"discarded"` list the same way.

On Google Drive a write can also land over a pointer its writer never read: "Google Drive: an upload can overwrite another device's
upload unnoticed" above, which says what an interrupted move or repair can then bring back.

The same holds for every pair that list carried: a generation an earlier reset discarded, whose marker this build's
next write placed before carrying the pair on, is left with only that marker once the list is dropped — and a device
whose listing lags behind the marker, or whose storage lost it, can then take it up as below.

The list is also trimmed by this build itself, once the pointer would exceed `SYNC_POINTER_DISCARDED_TRIM_BYTES`: the
oldest entries go first, and only those whose marker a lookup by name found, or — should the pointer still pass
`SYNC_POINTER_MAX_BYTES` — whose marker the write has just placed and confirmed ("Cloud File Structure" in
[sync-architecture.md](sync-architecture.md)); a lookup or placement that fails fails the write instead, so the
pointer never passes the cap. A trimmed entry's generation is then in the same place: a device whose listing misses
that marker (lagging behind, or the storage having lost it) can take it up as below, but only while its files still
exist — until the stale-file deletion about 30 days after the marker. The discarded rows then return; nothing is lost,
and every device converges on them. Once the files are deleted, nothing of that generation can return.

`<X>` then stays unmarked while no pointer names it any more, and a device can take it up as an orphaned generation:
once its listing shows the replacing pointer at a single revision and at least an hour (`KS_ORPHAN_SETTLE_MS`) old by
the server's clock, and a file of `<X>` older than that pointer — both with server times the provider reports — and its
sync knows the new pointer's `"replaced"` field ("Orphaned generations" in [sync-architecture.md](sync-architecture.md)
has the full conditions). The changes only `<X>` held, which the reset discarded, are then merged and sent again. Where
the provider's listing gives no such times, `<X>` is never taken up and the discard holds. (A write that Google
Drive's non-atomic revision check lets land over a pointer its writer never read is a separate case, in which both
writes took effect: see "Google Drive: an upload can overwrite another device's upload unnoticed".)

### Diagnosis

The discard is recorded only in the pointer and in the resetting device's local record (`ks_retire_confirmed`) until
some device places the marker. A pointer whose content cannot be read takes that record with it, and an unmarked
generation the pointer does not name cannot be told from one a Google Drive race orphaned, which must be taken up.

### Ruled out

- **Holding a reset back until it can read the pointer it replaces** — a reset is the repair for an unusable pointer;
  it could then never run. (A pointer that is merely unreachable does hold the reset back: it fails and is tried again.)
- **Placing the reset's own marker before its pointer write** — a write that then fails leaves the pointer naming a
  marked generation, which every device's next sync takes for a retired generation and repairs.
- **Treating every unmarked generation older than the last reset as discarded** — an orphaned generation (the Drive race)
  holds changes no other device has; dropping it would lose them.

### What a real fix would need

A record of each reset's discard kept apart from the pointer's content and not counted before the reset is known to have
won — for example a marker the reset places before its write whose effect waits until a pointer naming the reset's
generation has been seen, readable by every build. The earlier-build case goes away once no earlier build syncs.

## Delta sync: a fork a listing gap creates stays in the cloud storage

**Triage**: `Accepted as spec`

**Status**: not fixed — nothing is lost; the cost is cloud storage: a copy a fold cannot place on a chain is named
for good.

### Symptom

A fold names as a **fork** (`ks_covered.fork`) every copy at a `(device, seq)` a head reaches that the head's chain
does not pass through (`CoverageState.combine`, `finalize`; see "Bases and Garbage Collection" in
[sync-architecture.md](sync-architecture.md)). That covers a cloned database's duplicate, as it should, but also two
bases of one lineage whose relation the fold cannot see: a head is known to lie on another's chain only when it is
that base's head, one of its checkpoints, or the chain value of one of its `ks_seen` copies, and `ks_seen` keeps only
the names the fold's listing showed. When the files that would show the relation are no longer listed (deleted
already, or missing from that listing — one file missing from the listing of one fold is enough), the two are taken as forked, and the losing side's copies the winner does not
hold are named as forks. A fork is never dropped from a later base's names, and the chain's copy beside it is named
too while it is listed, so neither is implied by a vector; each goes only once another base whose chain passes
through it implies it, which in practice means once the generation is replaced (by a reset, say). Until then both stay in the cloud storage. A device joining from a base does not download
them: the base names them.

### Diagnosis

Taking a fork for a lineage would let a vector vouch for a copy its base never folded — exactly the loss the chains
close — so a fold that cannot decide takes a fork, which costs only names and storage.

### Ruled out

- **Dropping a fork once it is old or unlisted** — the fork's name is the only thing that keeps a vector from implying
  a copy its base never folded; dropped, the old loss path is back.
- **Keeping every chain value in `ks_seen`** — decides every lineage, but grows with every delta ever written, which
  is what the vector exists to avoid.

### What a real fix would need

A compact record of every chain value a lineage passed through (an accumulator rather than a list), so lineage is
decidable without the files being listed; forks shown to be one lineage could then be dropped.

## Delta sync: an earlier build in a transport-format-3 generation keeps its clone and listing hole

**Triage**: `Expires over time`

**Status**: not fixed on this side — it lives in earlier builds (v0.30.0 up to transport format 4), and ends once
every device is updated.

### Symptom

In a generation of transport format 3, an earlier build folds, implies and deletes by its own rules: a clone's
duplicate that one listing misses can be implied by a vector without having been folded and then garbage-collected,
its change in no file, and, since every such build predates the server-clock rules, a delta written by a clock
running behind can be taken for an old one. This build never sends into, folds in or deletes from a format-3 generation: it receives from
it and replaces it by a format-4 one ("Moving from transport format 3" in [sync-architecture.md](sync-architecture.md)),
after which an earlier build stops at the format-4 pointer ("update the app") before writing anything — unless its
name lookup misses that pointer ("Delta sync: an earlier build that misses a format-4 pointer leaves its generation
unreceived" below), when it starts a format-3 generation of its own, which this build moves from again. The exposure is
the time an earlier build syncs in a format-3 generation before a device of this build moves it — including again
after an earlier build's manual reset, which writes a format-3 pointer.

### Ruled out

- **Letting this build go on in a format-3 generation** — its bases would carry vectors without chains, which an
  earlier build reads by the old rule, so the hole would stay open there.

### What a real fix would need

Every device on a build of transport format 4 or later.

## Delta sync: an earlier build that misses a format-4 pointer leaves its generation unreceived

**Triage**: `Expires over time`

**Status**: not fixed on this side — it lives in earlier builds (v0.30.0 up to transport format 4), and ends once every
device is updated. Nothing is lost; the costs are generation switches, transfers and cloud storage.

### Symptom

This build leaves no pointer revision where an earlier build looks for one (`ks_pointer_rev` is written only for a
format-3 pointer), so that an earlier build run again on a device that moved to format 4 downloads the pointer and
stops at its format. Such a build finds the pointer by name only, though, and on Google Drive a name lookup can miss a
pointer just written. It then takes the pointer as absent: it leaves the format-4 generation after a receive that
merges nothing (it cannot read that format's file names), marks it with its own form of marker
(`ks-<gen>-retired.json`), creates a format-3 generation of its own from its full state, and creates a pointer for it —
on Google Drive possibly beside the format-4 one. Every device of this build then switches again: a self-repair of the
marked generation, or a move from the format-3 pointer, each receiving from the format-4 generation before leaving it
("Moving from transport format 3" in [sync-architecture.md](sync-architecture.md)). v0.30.0, the released build, knows no
markers: a device on it that misses the pointer creates one naming its own generation again instead ("Cloud sync: a
retired generation can be made current again" below). The earlier build reads the format-4
pointer at its next sync and stops — or, should both of its lookups miss it again, starts another format-3 generation.

The earlier build's marker never lets a format-4 file go: only this build's form (`-v4`) does, and a device of this
build places it only after receiving from the generation ("Stale Generations and Archives"). So a change only a device
that never syncs again sent there is kept until a device of this build receives it — one that was in the generation
and leaves it, or the earlier build's device once updated, which takes the generation up in its trailing receive
(`ks_pointer_record` names it while `ks_generation` names another). The cost: each such miss adds one or two
generation switches, with a full send and receive on every device; the updated device downloads the left
generation's files once more; and when no device of this build that was in the generation syncs again, only the
earlier build's marker is there, so every other device of this build takes the generation up as an orphaned one
("Orphaned generations" under "Stale Generations and Archives" in [sync-architecture.md](sync-architecture.md)),
downloading its files once, and the first to have received them all places its receipt marker.

### Ruled out

- **Leaving the format-4 pointer's revision where the earlier build reads it** — it then takes the pointer as read
  without downloading it and sends format-3 files into the format-4 generation, whose bases it cannot fold.
- **Letting an earlier build's marker retire a format-4 generation's files as before** — the earlier build received
  nothing there, so a change only a device that never syncs again sent there would go with the files.

### What a real fix would need

Every device on a build of transport format 4 or later; an earlier build cannot be changed.

## Delta sync: an orphan deleted on a receipt into a generation a reset then discards survives only on the devices that merged it

**Triage**: `Fixable with a redesign`

**Status**: not fixed — data is lost only if every device holding the orphaned generation's rows never syncs again.

### Symptom

This holds for every generation a receipt retires, one a device left after receiving from it or moved from as much as an orphaned one,
which the text below takes as its example.

An orphaned generation is retired by a receipt marker naming the generation its taker sent it into ("Orphaned
generations" under "Stale Generations and Archives" in [sync-architecture.md](sync-architecture.md)). Once that receipt
is more than 30 days old, a sync deletes the orphaned generation's files; should a manual reset of the receipt's
generation land around those deletions — by a device that has not synced within those 30 days, so never merged the
orphaned generation —, the reset discards the generation the rows were forwarded into, and the orphaned generation can
no longer be taken up again: its files are gone. Its rows then survive only through the full sends of the devices that
merged them (the forwarding device, the devices that received the receipt's generation, the orphaned generation's
writer); if every one of them never syncs again, they are lost. The race adds nothing over the serial order: a reset
landing during the deletions reaches the same state as "delete all, then reset" (`StaleGenerationCollector.collect`),
which loses the same rows in the same case — as a reset loses any data held only in the generation it discards.

### Ruled out

- **A reset taking up every orphaned generation first** — it narrows the loss but does not close it (a generation
  already deleted is not there to take up), and costs every reset the orphans' downloads.
- **A "retake" list in the pointer, naming the orphaned generations a reset's discard should have taken up again** —
  deletions already in flight still land, so the files may be gone before any device reads the list.
- **A cloud confirmation that survives a reset** (that the forwarded rows reached a generation still current) — no
  provider offers one, and a reset replaces the pointer such a record would hang on.

### What a real fix would need

A reset that never discards data forwarded into the generation it replaces (merging it into its own base first, say),
or never deleting an orphaned generation's files.

## Delta sync: a format-3 generation whose receipt stops counting is received only by the devices that were in it

**Triage**: `Fixable with a redesign`, `Expires over time`

**Status**: not fixed — this build deletes nothing on the receipt's account; what is at stake is carrying the generation's changes over should no
device that was in it sync again. New cases end once no earlier build writes format-3 generations any more
(`Expires over time`); a generation already left this way does not resolve by itself — it stays unreceived by the
other devices until a device that was in it syncs again (`Fixable with a redesign`, below).

### Symptom

A device moving from a transport-format-3 generation retires it with its receipt marker, which counts only while the
pointer names the generation the receipt names ("Moving from transport format 3" in
[sync-architecture.md](sync-architecture.md)); so does a device that was in a format-3 generation and leaves it after
receiving from it ("Never pointed at again" there — after a move that did not complete, say), which is then in the same
position. Should a reset discard that generation — say the move's send went there
after another device's reset had replaced it —, the receipt stops counting and lets none of the format-3 files go, but
no other device takes a format-3 generation up as an orphaned one ("Orphaned generations" under "Stale Generations and
Archives"): only the devices that were in it — every one that left it after receiving, the
moving one among them —, which go on receiving from it until its files may go and join the reset's generation with a full send,
carry what they received from there and place a receipt naming the new generation. If none of them ever syncs again, the format-3 generation's files stay in the cloud storage — unless an earlier build's
retirement marker lets them go, by that build's rules —, unreceived by any other device, with a change only they hold (sent there by an earlier build that has since stopped syncing too).

### Ruled out

- **A retirement marker for the generation moved from** — it lets every device delete the files 30 days later
  whatever became of the send, so the change would go with them.

### What a real fix would need

Taking up a format-3 generation that a receipt of this build names, but that no counted receipt covers, as an
orphaned generation on every device — a change to the orphan rules ("an earlier build's generation keeps that build's
rules").

## Delta sync: a delta a base only names stays in the cloud storage

**Triage**: `Accepted as spec`

**Status**: not fixed — nothing is lost; the cost is cloud storage. Deleting a delta on a base's name alone can lose
its change (below), so a delta goes only once a base implies it by its vector. Earlier builds, which delete by name,
do so only in a generation of transport format 3 ("Delta sync: an earlier build in a transport-format-3 generation
keeps its clone and listing hole" above).

### Symptom

Garbage collection deletes a delta only once a base implies it by its `ks_vector` (`BaseCoverage.impliesByVector`,
see "Bases and Garbage Collection" in [sync-architecture.md](sync-architecture.md)); a delta a base only names in
`ks_covered` stays. Four kinds of delta files therefore stay in the cloud storage past the grace period:

- **Deltas the latest fold named.** A fold names the deltas still within the grace period; they go once a later fold
  drops their names and is itself `KS_DELTA_GRACE_MS` old by the server's clock; that fold happens only when new deltas
  reach the folding thresholds — a named delta does not count toward them. On an account with few changes, they can
  stay for a long time.
- **A fork and the chain's copy beside it.** A fork's name is never dropped, and while it is there the chain's copy
  of the same `(device, seq)` is named too, so no vector implies either, and both stay until another base whose chain
  passes through the fork implies it ("Delta sync: a fork a listing gap creates stays in the cloud storage" above).
- **A delta whose modification time a listing does not show, and possibly the later deltas of its device.** The
  vector extends only over deltas whose server time is known, and only without a gap, so while one delta's time cannot
  be read, a fold cannot extend the vector past it: that delta stays named, and so do the later deltas of its device,
  until the time can be read. A later delta is dropped all the same where the vector an input base brings already
  reaches past it (`TransportFiles.fold` carries an input base's vector over): that vector implies it.

- **A delta made while its device's clock ran ahead, and the later deltas of its device.** A delta counts as old by the time in its
  name as well as by the server's, so one dated a year ahead stays named for that year, and, the vector having no gaps, so do that
  device's later deltas, also those made once the clock was put right. Nothing is lost. A reset of the sync data ends it.

A device joining from a base does not download any of them: the base names them.

### Diagnosis

Once a delta is deleted its name is no longer listed, and when two bases are weighed against each other
(`BaseCoverage.dominates`) an unlisted name is judged by the device-time rules (`ServerSeen.Unlisted`), which an
unlisted name must be: otherwise a base naming a delta already deleted could never be dominated. Deleting a delta on a
base's name alone then lost a change in this order: an old base O implies a `(device, seq)` by its vector, and a
clone's duplicate X of it, written late by a clock running days behind, is implied by O by the device-time rules but
not by the server's; a base E, folded on a clock running behind and so dated earlier than O, folds and names X; X was
deleted on E's name; with X unlisted, O covered it by the device-time rules and dominated E, and E was deleted —
leaving X's change in no file. Requiring a vector closes this: the fold that drops X's name lists X, so in its garbage
collection, which deletes bases before deltas, the new base dominates E by the server-time rule while X is still
listed, and only then is X deleted. So normally no base names a delta once it leaves the listing. One can still
remain when its deletion fails (logged, and tried again by a later sync) or when the later base does not dominate it —
dated earlier, folded on a clock running behind. Its name, then judged by the device-time rules, cannot cost the
change either way: the delta went only on the account of a base whose vector implies it by the server-time rule, and
that base holds the change.

### Ruled out

- **Judging an unlisted name strictly in `dominates`** (a name no listing shows counts as not covered) — a base naming
  a delta already deleted could then never be dominated, so old bases piled up and every fold downloaded them.
- **Deleting named deltas on the name and keeping the device-time judgement** — the order above loses a change.

### What a real fix would need

A way to delete a delta that only a base names without later weighing that base against others by the device-time
rules — for instance a record, kept with the bases, of which named deltas were deleted and when, so that `dominates`
can judge each by the server time it was listed with.

## Delta sync: a base dated by a clock running behind cannot dominate a newer input base

**Triage**: `Accepted as spec`

**Status**: not fixed — no data is lost, and it lasts only as long as the clock difference. Applies to bases an
earlier build folded on a device whose clock runs behind, and to bases this build makes on a device whose clock runs
behind the server; also to a first base dated ahead of the server (below), which a reset normally ends.

### Symptom

`BaseCoverage.dominates()` requires `createdAt >= other.createdAt`. A base folded by this build takes its creation
time from the server time of its listing, or from the folding device's clock when that is earlier, so between bases
folded on devices whose clocks are not behind the server the comparison is on one clock. A base an earlier build
folded carries its device's clock, and a base this build folds on a device whose clock runs behind the server carries
that clock too; either, folded under a clock running behind, cannot dominate an input base created later by another
clock. Both stay, so garbage collection does not delete the
input base, and every fold downloads it again as an input — until a later fold builds a base that dominates both.

A base dated by a clock running behind also has an earlier cutoff, so its vector implies fewer of the recent deltas, which
stay named a little longer.

A generation's first base can be dated **ahead** of the server only where an earlier build made it, or the cloud storage's answer
carried no readable time: no later base dominates it until that date has come, so it stays, with every file it names, and every
fold downloads it again. A reset ends that, unless the answer carries no readable time then either and the clock of the device
that resets runs ahead too: the reset's own base is then dated ahead the same way. No further fix is planned for it.

### Diagnosis

`vectorCutoff` is `createdAt − KS_DELTA_GRACE_MS`. A base may replace another only if it implies every delta the
other implies, which needs a cutoff — so a creation time — at least as late.

### Ruled out

- **Giving a new base the latest creation time among its inputs** — an input base from a clock running ahead would
  pass its future time on to every later base, whose vectors would then imply deltas that are still young.
- **Dating this build's bases by the listing's server time alone** — on a device whose clock runs behind the server,
  that is later than the device's clock, and an earlier build, which reads the cutoff against the deltas' creation
  times alone, would then imply (and collect) a duplicate the fold never saw: data loss, where this case loses nothing.

### What a real fix would need

Every device on a build that judges implication by the server's time too; bases could then be dated by the
listing's server time alone, and the remaining bases dated by a clock running behind are replaced by the next folds.

## Sync: v0.30.0 and earlier can put a feed's old URL or title back

**Triage**: `Expires over time`

**Status**: not fixed on this side — it lives in v0.30.0 and earlier, and ends once every device is updated.

Up to v0.30.0, renaming, moving, reordering, unsubscribing or resubscribing a feed also moved `feeds.updated_at`, the
stamp of the feed's URL, site URL, title, description and favicon URL. When another device had stored a newer URL or
title that the editing device had not received yet, the edit made the old values win on every device. A later refresh
that meets the redirect or the changed title again repairs it, unless the old URL no longer redirects.

Later builds move that stamp only when one of those values changes.

### What a real fix would need

Updating every device. Nothing on the receiving side can do it: what an earlier build has stamped cannot be told from a real
content change.

## Delta sync: a row's search tokens are not replaced when its text changes

**Triage**: `Fixable with a redesign`

**Status**: not fixed for a title or body that changes; the staleness lasts until the next daily rebuild. An article whose body
arrives late is indexed with it at once ("FTS5 Handling" in [sync-architecture.md](sync-architecture.md)). No synced data is affected.

### Symptom

An article already indexed whose title or body then changes — by a refresh, a merge or a newer body fetched — is found by its
earlier title and text, not its new ones, until the next daily rebuild.

### Cause

`articles_fts` is an external-content FTS5 table. Removing a row's tokens takes an external-content `'delete'`
with exactly the values that were indexed, and those are not kept anywhere — a row whose text changed after it
was indexed (a refresh or a merge changing its body) no longer holds them. `indexMissing()` therefore only adds
rows that are not indexed yet and never revisits one that is. Normally that only leaves a row with its earlier
tokens until the daily rebuild ("FTS5 Handling" in [sync-architecture.md](sync-architecture.md)) — stale, but
still found by its earlier text.

### What a real fix would need

A way to replace an indexed row's tokens when its text changes, on the hot path (`indexMissing()` re-indexing
the rows whose text it just recomputed, or that a refresh changed), without a full `'rebuild'`. Candidates,
to be chosen when this is taken up:

- **B1. A contentless FTS5 table with `contentless_delete=1`** — out while iOS 17 is supported. It deletes by
  rowid without the indexed values and stores no copy of the text, and Keryx never reads FTS5 columns back, so
  nothing would be lost; but it needs SQLite 3.43, and the Apple app uses the system SQLite, which is 3.39.5 on
  iOS 17.0 (checked in the simulator runtime; iOS 18.0 has 3.43.2).
- **B2. Keep the indexed `title` / `search_text` in a device-local table**, so the exact `'delete'` is always
  possible. Works on every platform, at the cost of storing the plain text of every body twice.
- **B3. A regular (non-external-content) FTS5 table**, which keeps its own copy and deletes by rowid. About the
  same size cost as B2, with a larger migration.

Whichever is chosen, the live `articles_fts` must not be dropped during the switch; `ks_search_awaiting_body` and
`ks_search_title_only` then become unnecessary.

## Sync: a feed identity collision no device observes leaves two feeds

**Triage**: `Accepted as spec`

**Status**: not fixed — no data is lost and every device ends the same; closing it needs evidence of identity
beyond a shared URL, which is a redesign of feed identity discovery.

### Symptom

One feed shows as two rows in the feed list, each with its own copy of the articles, and the read and star state
of an article split between the two. Once every device has synced the same changes, every device shows the same two
rows.

### Diagnosis

A feed keeps the id derived from the URL it was first subscribed at across a permanent redirect, so the same feed
can be held under two ids. Two ids become one feed only through an identity edge, and an edge comes only from two
ids holding the same `url` at the same time — a merge (or a fold) that meets both, or a refresh whose same-host
permanent redirect lands on the other feed's URL ("Identities of feeds and articles" in
[sync-architecture.md](sync-architecture.md); `FeedIdentitySql`, `ReduceSql.feedUrlEdges`). Whether that happens
depends on the order the two meet: `a@X`, `a@Y`, `b@X` records no edge, while `a@X`, `b@X`, `a@Y` does.

`feeds.url` is `UNIQUE`, so a device that would come to hold both feeds at one URL observes the collision in that
merge, and the edge it records reaches every other device. A device that never observes it holds the two feeds at
different URLs. When no device ever observes it, every device therefore holds the same two rows once every device
has synced the same changes and none holds a change it has not yet sent: nothing diverges and nothing is lost — the
feed is only duplicated.

### Ruled out

- **Edges from a URL's history.** A feed's earlier URL may since have been subscribed by an unrelated feed, so
  linking every id that ever held a URL would merge feeds that are not the same.

### What a real fix would need

Evidence that two feeds are one beyond a URL they happened to share. Candidates, to be chosen when this is taken
up:

- **A user-initiated merge** of two feeds the user knows to be the same.
- **Matching article guids** between the two feeds. This needs checking that unrelated feeds (two feeds of one
  site, a mirror) cannot match.

Whichever is chosen, it must stay an identity edge — a grow-only set whose canonical id depends on the set of edges
alone — so the result never depends on the order files arrive in.

## Linux/GNOME: the tray menu briefly shows the previous label when it opens

**Triage**: `Not fixable (external)`, `Accepted as spec`

**Status**: not fixed — external (GNOME Shell AppIndicator extension) design limitation, and not
fixable from Keryx's side at all (see "Why no emission timing helps" below). Cosmetic only: the
label settles on the correct value within a frame or two, and every click does the right thing.
Affects GNOME with the AppIndicator extension only, and only when the label changed while the menu
was closed. KDE Plasma, macOS, Windows and the Linux AWT tray fallback are all unaffected — none of
them read the label back out of a host-side cache.

### Symptom

With the window hidden to the tray on GNOME (AppIndicator extension), opening the tray menu shows
"Hide" for an instant before it switches to "Show". The final label is correct; only
the first painted frame carries the previous one. The in-app update entry behaves the same way while
a download is running — its label and greyed-out state are a beat behind on that first frame.

A label that **stays** stale is a different defect, which emitting `ItemsPropertiesUpdated` prevents (see that
paragraph in `app-architecture.md`).

### Diagnosis

Keryx's own side works correctly and was verified first: `SniDBusMenu.updateState` computes the
changed properties (`changedItemProperties` in `TrayMenuModel.kt`) and emits `ItemsPropertiesUpdated`
the moment the label changes, with no delay of its own. There is nothing to re-investigate in the app.

The delay is entirely in the extension's dbusmenu client (`dbusMenu.js` in
`ubuntu/gnome-shell-extension-appindicator`), in three steps:

1. An incoming property signal is gated on the client's own `active` flag, and simply parked while
   that flag is false:

   ```js
   if (signal === 'ItemsPropertiesUpdated') {
       if (!this._active && this.getRoot()?.hasChildren()) {
           this._flagItemsUpdateRequired = true;
           return;                                    // parked, not applied
       }
       this._onPropertiesUpdated(params.deep_unpack());
   }
   ```

2. `active` is assigned in exactly one place — `_onMenuOpenStateChanged(menu, state)` does
   `this._client.active = state` — so it is true only while the menu is open. Keryx's label changes
   always happen while it is closed (the window is hidden either from its own close button, or from
   this very menu item, which closes the menu as it fires), so in practice the signal is always parked.

3. Opening the menu runs `set active(true)`, which calls `_doPropertiesUpdate()` to re-read every
   known item through `GetGroupProperties`. That call is fire-and-forget — an `IdlePromise` plus a
   D-Bus round trip — and is **not** awaited before the menu is drawn.

So the menu is painted from the stale cache, then repainted an idle cycle plus one round trip later.

### Why no emission timing helps

The parking branch in step 1 is unconditional while the menu is closed, so emitting earlier, later,
or repeatedly all land in it. There is no dbusmenu call a server can make to push a property into a
client that has decided not to listen yet.

### Ruled out

- **Emitting `ItemsPropertiesUpdated` and `LayoutUpdated` together.** The `active` setter is
  `if (this._flagLayoutUpdateRequired) … else if (this._flagItemsUpdateRequired) …`, so the layout
  branch wins and the property refresh is postponed to the *next* open — strictly worse than the
  single flash we have now.
- **Making `AboutToShow` always report the layout stale.** The client answers a stale report with
  the same `_requestLayoutUpdate()`, whose `GetLayout` asks for `['type', 'children-display']` only
  and never `label`. It cannot refresh a label at all.
- **Any change to what `changedItemProperties` sends.** The client has to fetch *some* value when it
  first creates the item, and that value is whatever was current at the time; keeping properties out
  of the diff only makes its cache staler.

### What a real fix would need

Either the extension applying its parked updates before the first paint (awaiting
`_doPropertiesUpdate()` on the open path — an upstream change, not ours), or Keryx giving the toggle
item a label that does not depend on window visibility at all: one static "Show/Hide window" entry,
or two permanent "Show" / "Hide" entries.

The second was considered and **rejected**: it removes the menu's state indication on every platform
(or forces a platform-conditional menu shape) to erase a sub-frame artifact on one desktop
environment. The dynamic label is correct and instant on macOS, Windows, KDE Plasma and the AWT
fallback, and that is not worth trading away.

## A feed body's own JavaScript runs inside the article reader

**Triage**: `Accepted as spec`

**Status**: not fixed, deliberately — script-based SNS embeds need the body's scripts, and
`ArticleWebView`'s link interception exists precisely to keep those embeds working. External
stylesheets are closed off: the reader's document declares a `style-src 'unsafe-inline'` CSP, so none
a feed body reaches for is ever fetched (see "Article Reader" in
[app-architecture.md](app-architecture.md)).

### Cause

`presentation/article/ArticleWebViewHtml.kt` (`:shared`) embeds the feed body raw beneath a `<base href>` at the
article's own origin, and the reader's WebView has JavaScript enabled (`composewebview`'s
`WebSettings.isJavaScriptEnabled` defaults to `true`; the app overrides only
`desktopWebSettings.dataDirectory`).

### What is deliberately left

No `script-src` is declared, so the body's scripts still run: ad and analytics code executes and
makes its own network requests to servers that have nothing to do with the feature in use, which
does not sit comfortably with [external-spec.md](external-spec.md) §10's "Keryx contacts only servers
directly relevant to the feature in use", and a script can still inject an inline
`<style>` element (which `'unsafe-inline'` admits — the `!important` chrome rules absorb the
ordinary case, but only for the declarations they list: a property none of them marks
`!important`, or an equally-specific `!important` rule of the body's own, still restyles the
chrome, since the body follows the reader's `<style>` block). The trade is intentional: turning
JavaScript off would also take script-based SNS embeds with it.

The SwiftUI app's reader (`ReaderNavigationGate`) additionally refuses to become a browser: scripts
still run, but a navigation that would replace the whole page never loads in place — a click on it
opens in the external browser (http/https only), a top-level navigation nobody clicked (`location = …`,
a meta refresh) is dropped, and only an embed's own navigation inside an iframe loads. A click a script
synthesizes (`a.click()`, a cancelable dispatched `click`) is cancelled in the page itself, and a click
opens externally only right after the page reported the user's own (trusted) click, or the opening of
that link's context menu for its "Open Link" — so a non-cancelable synthetic click, or one on an anchor
inside a shadow root, opens nothing unless such an unused input has just come before. What remains, each
at most once per input: within a second of a user's click anywhere in the page, a script can open a link
of its choice (as a page's own click handler can by rewriting the clicked link, so the gate does not
match the link); and within 30 seconds of the user opening a link's context menu and closing it without
"Open Link", a script's non-cancelable synthetic click on that same link opens it. That last case is kept
on purpose: it opens only a link the user opened the menu on, once, over http/https, and the public API
cannot tell a dismissed menu from a chosen "Open Link" — refusing the menu altogether would leave its
"Open Link" doing nothing. On macOS, "Open Link"
from the context menu of a link inside a closed shadow root opens nothing: the page cannot see that link,
so it reports no menu for it (iOS learns of the link from WebKit itself); a click on it still opens. The
Compose
readers (desktop, Android) keep their own link interception and do not have this rule. Apple's age
rating counts in-app browsing of arbitrary pages as "unrestricted web access" (16+), which this keeps
the SwiftUI app clear of.

A script's top-level navigation can also cost the *next* article its load, since a web view drops a
document load still in flight when another top-level navigation starts. Every reader detects this and
loads the document again, up to `READER_DOCUMENT_RELOAD_LIMIT` times (`:shared`'s
`presentation/article/ReaderDocumentLoad.kt`) — see "A pushed document is pushed as soon as the view is
ready" (Compose) and "The SwiftUI reader never navigates the page itself" in
[app-architecture.md](app-architecture.md).

### What a real fix would need

Treating the body as untrusted markup rather than only containing its effects — stripping
`<script>`, `<link>`, `<style>`, `<base>`, `<meta>`, `<noscript>` and `on*` attributes with ksoup
and setting `isJavaScriptEnabled = false` (SNS embeds then degrade to the `<blockquote>` fallback
their own embed code ships), or isolating the body in an `<iframe sandbox srcdoc>` so it cannot
reach the reader's document at all.

For the SwiftUI reader's context-menu cases, the gate would have to know that a link's context menu
closed without "Open Link" and that a navigation came from the menu, not the page, and on macOS learn the
menu's link from WebKit as iOS does. WebKit offers no public way to tell any of this on macOS; iOS's
`WKUIDelegate` context-menu callbacks may serve there. Otherwise the body would have to be isolated as
above.

## Android: a carousel neighbour's script request already in flight can still delay the article on screen

**Triage**: `Accepted as spec`

**Status**: not fixed — the article's body only shows later, with its header and the loading bar up meanwhile; no
data is lost, and the delay is at most the rest of a download of the same URL already under way. Stopping that
download would cost a kept page its reading position (see "What a real fix would need"), so the delay is accepted.
A neighbour the carousel preloads holds its full document until the page on screen has pushed its own
(`ReaderOnScreenSettlement`, "A carousel neighbour waits for the page on screen" in
[app-architecture.md](app-architecture.md)), so it does not push its document ahead of the article just opened.
What the hold does not cover: a request a neighbour started **before** the selection changed, and one
it starts once its hold times out (`READER_NEIGHBOUR_HOLD_TIMEOUT_MS`) while the page on screen still has not
pushed its document — its article's body slow to arrive, say. And pushing first does not by itself make Chromium
start the page on screen's request first (see Diagnosis), though in every measured run it did.
Applies to the narrow-layout reader carousel on Android only (`ArticleWebViewCarousel`, shown where touch is
the primary input); desktop has no carousel, and the iOS pager was not observed to do it.

### Symptom

On a slow network, an article whose feed body loads a parser-blocking `<script src>` can show its body later
than that script takes to arrive, when a page the carousel keeps across the selection change — one that was
already a neighbour, or the article on screen before — is still downloading the **same script URL**. For
example, at a tablet width, choosing from the list an article two rows from the one on screen while that one's
neighbours are still loading. While it waits, the reader shows the article's header and the loading bar.

### Diagnosis

The hold covers only a neighbour's push made while the selection's page on screen has not yet pushed its
document; a page that keeps its article across the selection change pushes nothing new, so a request it already
started goes on, and with the same no-store URL the article on screen's request waits for it.

Measured on an Android emulator against a local feed server whose script took 8 s and was sent with
`Cache-Control: no-store`, the article opened from the list among articles sharing `slow.js?d=8`:

- Before the hold: its body showed after about 24 s in each of three runs (about 16 s and 26 s in earlier
  runs), the server recording the requests for that URL completing one at a time, 8 s apart, the article on
  screen's last.
- With the hold: its body showed after 8.2–8.5 s in each of three runs, its request the first to reach the
  server — as with a script URL of its own per article (about 8.2 s).
- Opening an article, going back within a second and opening another two rows down: the second article's
  body showed after about 8.3 s, its request running alongside the first one's rather than after it, which
  had stopped holding the URL once its document was replaced. The case above, where the page keeps its
  document, was not reproduced.

That Chromium makes a second request for a URL wait on the first one in flight (its HTTP cache's per-URL
lock) is an inference from its known behaviour and from the server log, not something observed inside
Chromium. Nor does the hold make Chromium start the page on screen's request first: it pushes that page's
document first, and in every measured run its request reached the server first. With a script that can be
cached — a shared embed script such as `https://platform.twitter.com/widgets.js` usually is — a waiting
request is answered from the cache, so the delay is at most the rest of the download already running.

### Ruled out

- **`verifyReaderDocument` reloading the document.** With temporary logging in its loop, the full
  document's marker was confirmed on the first probe and no reload was recorded.

### What a real fix would need

When the selection changes, stop the downloads a kept page has in flight before the page on screen pushes its
document — for example, by reloading a kept page's document (or holding it again) while its own document has
not finished loading. Not taken: it throws away downloads already under way, and a kept page reloaded that way
starts again from the top, so swiping back to it loses the reading position the carousel exists to keep — a
worse surprise than a body that arrives a little later.

## Linux on arm64: the article reader has no native web-view binary, and the window freezes

**Triage**: `Fixable with a redesign`

**Status**: worked around, not fixed — the reader falls back to a Compose-drawn simplified view on
any platform/architecture pair the web-view library ships no binary for
(`platform/NativeWebViewSupport.kt` + `ui/article/ArticleContentView.kt`). The real fix is a
backend that has an arm64 Linux binary, which is a much larger change (see below). Linux arm64 is a
released target (`build.md`'s "Release (CD)"), so every Linux arm64 user gets the simplified reader.

### Symptom

On ARM64 Ubuntu (a VMware Fusion guest on an M2 Mac), `./gradlew :composeApp:run` opened the window
and then froze it completely: nothing painted inside, nothing responded. A `.deb` built and
installed on the same machine appeared to do nothing at all when launched.

### Diagnosis

Both are the same failure. `keryx.0.log` records it:

```text
java.lang.UnsatisfiedLinkError: Unable to load library 'composewebview_wry':
Native library (linux-aarch64/libcomposewebview_wry.so) not found in resource path
    at io.github.kdroidfilter.webview.wry.WryWebViewPanel.<clinit>
    at works.merc.keryx.app.ui.home.ArticleDetailPaneKt.ArticleWebView
```

`wrywebview-1.0.0-beta-02.jar` bundles exactly four native builds — `darwin-aarch64`,
`darwin-x86-64`, `linux-x86-64`, `win32-x86-64`. There is no `linux-aarch64`. macOS gets an arm64
build; Linux does not.

The freeze itself is what that error does on its way out. `UnsatisfiedLinkError` is an `Error`, not
an `Exception`, and it is raised from inside composition, so Compose's default window exception
handler catches it and opens a **modal** error dialog. A thread dump taken while "frozen" shows the
event-dispatch thread parked inside that dialog's own nested event loop, at ~0% CPU:

```text
"AWT-EventQueue-0" ... java.lang.Thread.State: WAITING (parking)
    at java.awt.Dialog.show(Dialog.java:1051)
    at androidx.compose.ui.window.WindowExceptionHandlerFactory_desktopKt.showErrorDialog
```

The packaged `.deb` hits the identical error; it simply has no console to show it on.

### Ruled out

Recorded so they are not retried:

- **Graphics / Skiko / OpenGL.** The obvious guess on a VM with no GPU passthrough, and wrong. The
  guest's `glxinfo -B` reports `llvmpipe` with `direct rendering: Yes` and GL 4.5, and the thread
  dump shows Skiko already running happily through `LinuxSoftwareRedrawer` /
  `AbstractDirectSoftwareRedrawer`. `-Dskiko.renderApi=SOFTWARE` changes nothing because software
  rendering is already in use.
- **A missing jlink module in the packaged runtime.** There is precedent for that class of bug
  (`jdk.security.auth`, `jdk.localedata` — see `composeApp/build.gradle.kts`'s `modules(...)`), so
  it was the first suspicion for the `.deb`. The log shows the same `UnsatisfiedLinkError` under
  `/opt/keryx/bin/Keryx`, so it is not that.
- **The single-instance lock.** A frozen `./gradlew run` left holding the lock would make a second
  launch forward its activation and exit silently, which looks exactly like "nothing happens". The
  log line for that path (`Single-instance lock held by another instance`) does not appear; the
  packaged run logs `Acquired single-instance lock` and then fails on the same error.
- **AWT/X11 being broken in the guest.** A plain Swing `JFrame` with a button renders and responds
  normally there.

### The workaround

`isNativeWebViewSupported()` probes the library's own UniFFI entry point once, before the reader
would have loaded it anyway, and `ArticleWebView` renders the article with Compose when the probe
fails. That fallback (`ui/article/ArticleContentView.kt` + `ArticleBlockViews.kt`) reproduces block
structure (including `<figure>`/`<figcaption>` and `<dl>`/`<dt>`/`<dd>`), inline decorations
(including a feed's own `style=""` color/size/weight — `ui/article/InlineCss.kt`), and images
(`srcset`/lazy-load attributes, and an image-only paragraph or link promoted to a real block image);
embedded content that genuinely needs a browser engine (iframes, script-driven widgets, video)
becomes a button that opens it externally. Its type scale and block margins are plain functions of
the document's own UA-default sizing (`ArticleTextStyles.kt`), not this app's `MaterialTheme
.typography` — see "Article Reader (native WebView)" in `app-architecture.md` for the reasoning.

`-Dkeryx.reader.webview=false` forces the fallback on any desktop machine — the practical way to
work on its appearance on machines where the native web view is available. Linux arm64 uses the
fallback by default because no native web view is available for that target. `-Dkeryx.reader.webview=true` forces the web view back on, which matters if a library
upgrade ever renames the probed class and turns the probe into a permanent false negative (that
case logs a distinct warning) — but it does so by skipping the probe entirely rather than re-running
it, so it is only safe where a native binary actually exists; passed on Linux arm64, it reaches the
same native initialization and reproduces the `UnsatisfiedLinkError`/frozen-looking modal dialog
documented above. Both properties are read only by the desktop (JVM) `actual`
(`NativeWebViewSupport.desktop.kt`), relayed there from `./gradlew :composeApp:run`'s own JVM by a
`tasks.withType<JavaExec>().configureEach` block in `composeApp/build.gradle.kts` (a `JavaExec` task
does not otherwise inherit the launching JVM's system properties, so this relay is what makes
`-Dkeryx.reader.webview` reach the running app rather than being silently swallowed by Gradle
itself). Android's `actual` always reports the web view as available — `android.webkit.WebView`
comes from the OS itself — so neither property has any effect there.

### What a real fix would need

The upstream library has moved to `dev.nucleusframework:composewebview`. Its `composewebview-jvm` 1.0.3 on Maven
Central bundles `nucleus/native/linux-aarch64/libcompose_webview_linux.so` and depends on Compose 1.12.0 (compare
`compose-multiplatform` in `gradle/libs.versions.toml`); for a later release, check its jar's `nucleus/native/` directory and its
POM. Adopting it is not a
version bump: the Wry desktop backend is gone, and its README states that the desktop web view now
requires the Nucleus Tao backend — *"Desktop is Tao-only … Swing/Compose Desktop without Tao will
not host the WebView"*, with the app's entry point becoming
`nucleusApplication(backend = NucleusBackend.Tao)`. That replaces Compose Desktop's own
`application`/`Window`, which `main.kt` builds the SNI tray, the AWT menu bar, `WindowChrome`,
`FilePicker` and the macOS `Desktop` handlers on top of. Worth doing only as its own project: the
simplified reader's gap on a released target does not by itself justify replacing the app's entry point.

## CI-only: macOS `packageDmg` fails with `hdiutil detach` "Resource busy"

**Triage**: `Not fixable (external)`, `Non-shipping build only`

**Status**: external (macOS runner) flakiness, mitigated with a retry rather than fixed. jpackage's
own DMG step is outside this app's control. When the retries do not clear it, the CI run's
macOS packaging step fails and has to be re-run; no released build or user is affected (`packageDmg` runs only
in CI, and releases build the DMG another way).

### Symptom

`./gradlew packageDmg` fails on a `macos-latest` GitHub Actions runner with:

```text
Execution failed for task ':composeApp:packageDmg' (registered by plugin 'org.jetbrains.compose').
> Command failed (exit 16): hdiutil detach /dev/disk31s1
```

It is intermittent: when first seen, the runs just before it had passed on the same code, with
only a docs-only commit in between.

### Ruled out

- **Not caused by a code change.** The branch it was first seen on changed nothing that feeds the
  macOS packaging (no Compose plugin version, packaging configuration or macOS CI step).
- **Not concurrent `packageDmg` runs on the same runner.** GitHub Actions runners are single-use
  VMs, so even runs that `ci.yml`'s `concurrency:` setting lets overlap (any two v* runs, or runs
  on different branches) never share a disk, and a stale mount can't come from a second run.

jpackage builds a DMG by mounting a scratch disk image, copying the app bundle in, and detaching it
again; the orphan-process cleanup in the same log (`Terminate orphan process: pid (diskimages-help)`)
shows a disk-image helper process still alive at job teardown, consistent with the detach racing
against something (Spotlight/`mdworker`, most likely) still holding the volume open.

### Mitigation

`.github/workflows/ci.yml`'s "Verify packaging (macOS)" step retries `packageDmg` up to 3 times, but
only when the failure log actually contains `hdiutil` — any other failure (a real packaging
regression) still fails on the first attempt. Before retrying, any volume still mounted under
`/Volumes/Keryx*` is force-detached so the next attempt doesn't land on a differently-named mount
point.

### What a real fix would need

There is no app-side lever here — the mount/detach is entirely inside jpackage's native DMG
assembly, and the race is a property of the CI runner's environment (Spotlight indexing a freshly
mounted volume), not of anything this app configures. A retry is the only available mitigation
short of GitHub or the JDK addressing it upstream.

## macOS: dropping a folder between folders crashes inside SwiftUI

**Triage**: `Not fixable (external)`, `Re-check on each update`

**Status**: worked around, not fixed — external (SwiftUI) defect. Every feed and folder drop is
decided and applied without SwiftUI's drop handling (`Home/Sidebar/SidebarDropGuard.swift`). While the
workaround holds, nothing is lost; without it, every such drop crashes the app and the drop is not made.

### Symptom

Without the guard, dropping a folder between folders in the sidebar traps on macOS 26
(`EXC_BREAKPOINT`, a Swift assertion; observed with v0.27.0 on macOS 26.7.1):
`-[NSOutlineView performDragOperation:]` → `OutlineListCoordinator.outlineView(_:acceptDrop:item:childIndex:)` →
`outlineView(_:performDropInsertion:with:at:)` → `ListOutlineItem.subscript` → `HeterogeneousViewIDs.subscript` →
`HeterogeneousCollection.element(at:)`. No Keryx frame is on the stack. It happens on every such drop,
including with all folders collapsed.

### Cause

A bug in SwiftUI's `List` on macOS, reproduced in a standalone app with the same structure: a
`ForEach` of folder rows with `.onInsert`, inside a `List` in sidebar style. Dropping a folder between
folders crashed whenever the folder rows had any one of a `DisclosureGroup`, a `.badge`, a context menu
or an `.onDrop`; with rows carrying only `.itemProvider` and `.tag` (like the unfoldered feed rows) it did
not. Feeds inserted between other feeds — in another folder or the same one — never crashed.

### What was ruled out

| Change | Result |
| --- | --- |
| Folders `Section` without `isExpanded`, or with a `header:` view | Crashes |
| No `.onInsert` on the feeds inside each folder | Crashes |
| No `.tag`, no `.badge`, or no `.onDrop`/context menu on the folder row | Crashes |
| Folder rows without `DisclosureGroup` (but with the row's other modifiers) | Crashes |
| `.onMove` instead of `.onInsert` on the folders | No crash, but a feed can no longer be inserted between another folder's feeds |
| Wrapping SwiftUI's outline data source in a forwarding proxy | Breaks SwiftUI's own drop handling (no insertion line, no drop onto a folder row) |

Every row element the sidebar needs is enough to trigger it, so no change to the view structure avoids it.
A Swift assertion is a trap, not an exception, so it cannot be caught.

### The workaround

Beyond the crash, SwiftUI's drop handling refuses some positions (a folder over a feed row inside a
folder, the middle of a folder row), accepts positions that do not exist (children of a feed row,
which crash too), moves the drop target while refusing it, and answers "copy", which puts "+" on the
cursor. So `SidebarDropGuard` keeps SwiftUI out of feed and folder drops altogether, and the `List`
carries no `.onInsert`/`.onDrop`:

- It adds methods to the class of the `NSOutlineView` behind the `List` and to the class of its data
  source (SwiftUI's `OutlineListCoordinator`) — `class_addMethod` where the class only inherits the
  method, `method_setImplementation` (keeping the old implementation) where it has its own. Each
  method acts only for an outline that has the guard's handler attached and a drag carrying a feed
  or folder type; everything else goes on to the original implementation (looked up from the
  superclass on every call where none was replaced, as `super` would).
- The data source's `outlineView(_:validateDrop:proposedItem:proposedChildIndex:)` decides the
  destination and sets it with `setDropItem`; the outline's `performDragOperation:` applies it, if
  the destination still resolves to the same action. SwiftUI's `validateDrop`/`acceptDrop` are
  never called for these drags.
- The outline's `expandItem:` refuses to spring anything open during a folder drag.
  SwiftUI's outline overrides `expandItem:` to record the row as expanded before expanding it, so
  refusing there — not in `expandItem:expandChildren:`, which it calls next — keeps that record
  unchanged; SwiftUI applies its own expansion state another way, which is left alone.
- The guard registers the two drag types itself (`registerForDraggedTypes`), since no SwiftUI drop
  modifier does any more.
- A feed's copy under a tag gets an id of its own; with the feed's id, the outline mistook the copy
  for the original.

The rules for where an item lands are in "Sidebar (macOS)" in [app-architecture.md](app-architecture.md).

The class, not the instance, is changed because something else may already have swizzled the
instance: in the test host, KVO had replaced the outline's class before the guard's first chance to
install, and subclassing KVO's class would break KVO's undoing it. Swift's `type(of:)` skips KVO's
class, so the methods land on SwiftUI's own classes either way.

How it turns out when something does not go as intended:

| Case | Result |
| --- | --- |
| No outline is found next to the guard | The guard is not installed: sidebar drag and drop does nothing (no crash), and moving and tagging remain available from the context menu. No fault is logged: the outline is looked for again on every update, and missing it for a moment right after launch is normal. The integration test catches this case |
| The outline is found, but it has no data source or its classes lack a method the guard overrides | The guard is not installed, with the same result. A fault is logged once (`SidebarDropGuard` category) |
| A proposed row carries no readable marker (`SidebarRowMarker`), or its position disagrees with the sidebar's own order | The guard is installed, but each affected drop is refused and nothing moves. A row that should be marked but is not logs a fault once (`SidebarDropGuard` category) |
| KVO observes the outline, before or after the guard is installed | No effect: the methods are on SwiftUI's classes, which KVO's class inherits from. Covered by a test |
| Another `List` in the app shares the classes | Its outline has no handler attached, so every method goes on to the original implementation |
| SwiftUI's own implementation of a replaced method changes later | Other drags get the kept original, or the superclass's method looked up per call |

`KeryxTests/SidebarDropGuardTests.swift` hosts a `List` shaped like the sidebar in an offscreen
window and checks what the guard relies on: that the `List` is an `NSOutlineView` whose data source
answers `validateDrop`, that each row's marker is read from its row, that each row is read as the
row it is — also with unmarked sections and rows before and between the sidebar's own — that a drop
onto an unmarked row is refused, and that drops sent through a stand-in `NSDraggingInfo` are decided and applied by the guard. CI
runs it on macOS 26 (`apple-release-toolchain`) and macOS 15 (`apple-oldest-supported`), so a new SDK or macOS
that changes these fails there. It cannot cover macOS 14, which users can still run, or a real mouse drag; re-check those by hand on each
new macOS: drop a folder at the top, the middle and the bottom of a folder row, over a feed inside a
folder, at the top and at the end, and drop a feed onto a folder, "No folder", a tag and a feed's
copy under a tag.

Before macOS 26 the sidebar's search field (`.searchable(placement: .sidebar)`) is a root item of
the outline too, ahead of the sections, and not a group item as every section is. The guard
therefore never tells a row by its position among the roots or within a section; it only checks that
a folder or tag row read by its marker sits at its own index among its siblings. Every row the guard
needs carries an invisible marker view behind its content (`SidebarRowMarker`), naming its
`SidebarItemID`, which the guard finds in the outline's existing row view (`makeIfNecessary: false`
— a freshly made row gets its content only on a later turn). The Folders section is told by a marked
child, the Tags section is reached as the parent of a marked tag row, the "No folder" section by its
header's marker, and a feed's folder by its parent's marker. An accessibility identifier cannot
serve: SwiftUI exposes it neither on the row views nor on the outline's accessibility rows. The test
sidebar carries the same search field, so this structure is covered wherever the tests run on macOS
15, as CI's `apple-oldest-supported` does; on 14, re-check it with the manual drops listed above.

### What a real fix would need

A fix in SwiftUI. Even then, the guard stays as long as SwiftUI's drop handling misplaces or refuses
drops as described above. Driving the outline directly instead (an `NSOutlineView` wrapped in
`NSViewRepresentable`, as the iOS sidebar does with a `UICollectionView`) would remove the reliance on
SwiftUI's internals, at the cost of drawing the rows, selection and metrics the `List` now provides.

## iOS: a row jumps when a swipe starts

**Triage**: `Not fixable (external)`, `Re-check on each update`

**Status**: worked around, not fixed — external (UIKit/SwiftUI) defect. A row with a context menu
and swipe actions (both part of the spec, `external-spec.md` §9) jumps when a swipe starts. Keryx
avoids it on the article list and the sidebar by pointing each menu's press highlight at a clear view
(see "Workaround" below); the defect itself is still there. While the workaround holds, nothing is lost;
without it, a swipe's first frames are drawn wrong — visual only, the swipe still works.

### Symptom

Swiping an article row on iOS, the row did not follow the finger at first. Its leading edge was cut
away (the unread dot shaved off from the left) while the rest stayed still, and a few frames later
the whole row jumped to catch up with the finger and followed it normally from there. Swiping left, it
read as "the left side disappears, then the row slides". The swipe still worked; only its first
frames were wrong. Sidebar rows (feeds, folders, tags) did the same.

Measured with a slow (60 pt/s) XCUITest drag, recorded with `simctl io recordVideo` and read frame by
frame at 60 fps: the row stayed put for about 200 ms, then moved about 30 pt in one frame on the
iOS 17.0 simulator (iPhone 15 Pro), and about 17 pt on the iOS 26.5 simulator (iPhone 17 Pro); a
sidebar row moved 27 pt and 17–18 pt.

### Diagnosis

Temporary logging of the cell's view tree showed what UIKit does as the swipe starts: it puts a mask
on the cell and moves the cell, the mask counter-moving so that it stays at the screen's leading edge.
The positions read in the app moved smoothly, about one point per frame, from the first frame. The
recording did not: the mask was drawn at its new place while the cell's content was still drawn where
it started, so the strip between them was cut away, until the content caught up in one frame.

**The cause is the context menu's press highlight.** While the finger is down, the menu highlights
the row (the view its highlight preview targets), and that highlight keeps the row drawn in place
while the swipe moves the cell under its mask. A touch probe showed that it depends only on when the
swipe is recognized: a swipe recognized more than about 375 ms after the finger landed jumps, and an
earlier one does not. How long the row had been left alone beforehand does not matter; swipes made in
quick succession only looked fine because the finger moved sooner.

Each element was taken away in turn, four swipes each on iOS 17.0, measuring the largest move in one
frame at the start of the drag:

| Variant | Largest move in one frame |
| --- | --- |
| The app before the workaround | 31–35 pt |
| Without the row's context menu | 2–3 pt |
| The row as a tap gesture instead of a `Button`, context menu kept | 30–35 pt |
| The menu on the `List` (`contextMenu(forSelectionType:)`) with a selection, so it opens | 15–31 pt |

A minimal SwiftUI app with none of Keryx's code (a plain `List` of rows with `.swipeActions` on
both edges and a one-item `.contextMenu`) does the same: with the menu, 20–31 pt on iOS 17.0
(three swipes in four) and 15–16 pt on iOS 26.5 (all four); without it, 2.3 pt at most on both. The
sidebar, a plain `UICollectionView` list with UIKit's own context menu, did it too.

### Ruled out

- **This app's own code.** The minimal app above has the jump, and taking out the measuring code
  changed nothing.
- **The row's `Button`.** Replacing it with a tap gesture kept the jump.
- **Rebuilding the list or a scroll made just before**, and the return flash. The jump happened just as
  often long after any of them.
- **Moving the menu from the row to the `List`.** The jump went away only while the menu could not
  open (the list had no selection); once it could, the jump came back.
- **SwiftUI redrawing the row during the swipe.** No row was redrawn during any swipe measured.
- **Other ways of attaching the menu**, tried in the minimal app with four swipes each. In the same
  runs, the plain menu measured 30 pt on iOS 17.0 and 11–15 pt on iOS 26.5.

  | Variant | iOS 17.0 | iOS 26.5 |
  | --- | --- | --- |
  | `.contextMenu` before `.swipeActions` instead of after | 7–30 pt | 6–15 pt |
  | A `.contextMenu(menuItems:preview:)` preview | 7–30 pt | 9–15 pt |
  | `.contentShape(.contextMenuPreview, …)` | 30–31 pt | 10–16 pt |
  | A UIKit `UIContextMenuInteraction` on the cell, highlighting the cell (UIKit's default) | 30 pt | 2–15 pt |

- **Moving to a `UICollectionView`.** The sidebar already is one, using UIKit's own context menu, and
  it jumped just the same.

### Workaround

Each row's menu points its press highlight, and its dismissal, at a clear view the size of the cell
(`ContextMenuPressHighlight`). The clear view leaves nothing behind when the cell moves, and the menu's
own preview shows the row instead. Since nothing visible is highlighted, the row itself is hidden
while the menu is up and comes back as the menu closes. Otherwise it would show beside the preview
where the background is only dimmed, not blurred (iPad).

- **Article list** (`ArticleCollectionViewController`): the collection view's own menu, with the
  highlight and dismissal previews returned from its delegate, and the row's look (`ArticleRowLabel`)
  hosted as the preview. SwiftUI's `.contextMenu` cannot be told where to point its highlight.
  macOS keeps SwiftUI's `.contextMenu`.
- **Sidebar** (`SidebarCollectionViewController`): the same, with an image of the cell as the preview.

The one visible difference is the press itself: the row no longer swells slightly while the finger is
down, before the menu opens.

With the workaround, a slow swipe moved at most 3 pt in one frame on every swipe measured:

| Row | iOS 17.0 | iOS 26.5 |
| --- | --- | --- |
| Article list | 2.0–3.0 pt | 1.3–2.3 pt |
| Sidebar | 2.3–2.7 pt | 1.3–1.7 pt |

### What a real fix would need

A fix in UIKit, so that a swipe that starts on a row with a context menu moves the row from its first
frame, whatever the menu highlights. The workaround could then go.

### Re-checking after an iOS or Xcode update

On each new iOS release, check on a simulator whether the workaround is still needed:

1. Take out the highlight and dismissal previews: remove `highlightPreviewForItemAt` /
   `dismissalPreviewForItemAt` from both collection views (`ArticleCollectionView`,
   `SidebarCollectionView`).
2. Swipe a row slowly, so that the swipe is recognized late (see "Diagnosis"): by hand, pause briefly after
   touching the row before moving; with an XCUITest drag, hold 0.1–0.15 s and then drag at 60 pt/s (with
   XCUITest, a hold of 0.2 s or more started no swipe, or opened the menu). Record it with
   `xcrun simctl io <device> recordVideo` and step through the frames.
3. If the row follows the finger from the start, with no part of its leading edge cut away first, the
   defect is fixed for that version.

Once it is fixed on every supported iOS version, remove the workaround and delete this entry.

Last re-checked on 2026-12-16 with Xcode 27.2, on the article list: the defect is still there and the
workaround still needed. The row's first move at the start of the swipe:

| Simulator | Without the workaround | With it |
| --- | --- | --- |
| iOS 27.0 (iPhone 18 Pro, four swipes each) | 6–8 pt | 1–2 pt |
| iOS 27.1 (iPhone Duo, two swipes each) | 6–7 pt | 1 pt |

## iOS: the pull-to-refresh spinner disappears after navigating

**Triage**: `Not fixable (external)`, `Re-check on each update`

**Status**: worked around, not fixed — external (UIKit) defect. Keryx replaces a refresh control UIKit
has dropped from the window when the user starts dragging the list (see "Workaround" below); the
defect itself is still there. While the workaround holds, nothing is lost; without it, a pull shows no
spinner, though the refresh still runs and its progress shows in the bottom bar and the feed rows' spinners.

### Symptom

At a phone width, pulling the article list showed the spinner right after launch, but after going back
and forth between the sidebar, the article list and the reader a few times, a pull showed no spinner at
all. The refresh still ran (the bottom bar's "Checking for new articles…" and the feed rows' spinners
showed it); only the pull's own indicator was missing, and it stayed missing for every later pull.
Seen on the iOS 27.0 and 27.1 simulators; not reproduced on iOS 17.0.

### Cause

From iOS 26, the navigation bar hosts the `UIRefreshControl` of the scroll view it tracks
(`setContentScrollView`) in a plain `UIView` container of its own, placed just below the bar. In the
broken state, inspected with lldb on the live process:

- the collection view's `refreshControl` was still the same control, and pulling still sent its
  `valueChanged`;
- the control's superview was that container, with `alpha = 0`, and the container had no superview and
  no window — a navigation transition had removed it from the hierarchy and nothing put it back.

So the spinner animated off screen. When it is dropped is not known: the list had come back into the
window a second before the first broken pull.

### What was ruled out

| Attempt | Result |
| --- | --- |
| Ending the spinner before the list leaves the window (the first hypothesis) | Not the cause: in the logs every `endRefreshing()` ran on screen before the transition |
| Re-assigning the same control (`refreshControl = nil`, then the same instance) | It goes into the collection view, but keeps the zero width it was given while detached: the spinner shows half off the leading edge |
| Assigning a new `UIRefreshControl` | Shown in the middle of the pulled-down area, as it should be |

### Workaround

`ListPullToRefresh.listWillBeginDragging()` (`appleApp/Keryx/Home/RefreshableListCollectionView.swift`),
called from `scrollViewWillBeginDragging` of both the article list and the sidebar, checks whether the
list is in a window while its refresh control is not; if so it drops that control (and the wait of any
refresh it started, which has no visible spinner left to end) and installs a new one with the same
action. It runs at drag start rather than when the list appears, since when the container is dropped is
not known; the check costs two `window` reads per drag, and the replacement happens only when the
control was detached.

### What a real fix would need

A fix in UIKit, so that the navigation bar puts its refresh-control container back when the tracked
scroll view returns. The workaround could then go.

### Re-checking after an iOS or Xcode update

On each new iOS release, take the `listWillBeginDragging()` call out of both collection views, go back
and forth between the sidebar, the article list and the reader on a phone-width simulator, and pull the
article list each time. If the spinner keeps showing, inspect
`collectionView.refreshControl?.window` with lldb as well; once it never turns `nil` on any supported
iOS version, remove the workaround and delete this entry.

Last re-checked on 2026-12-16 with Xcode 27.2, on the iOS 27.0 (iPhone 18 Pro) and 27.1 (iPhone Duo)
simulators: the defect is still there and the workaround still needed. Without it, the pull right after
launch showed the spinner and each of the three pulls made after navigating did not; with it, every pull did.

## Cloud sync: a retired generation can be made current again

**Triage**: `Expires over time`

**Status**: mostly closed — with the pointer gone, a sync of this build never points at a generation that already has
files but leaves it for a new one, retired by its receipt marker once a send has carried what it received from it
("Never pointed at again" under "Stale Generations and Archives" in
[sync-architecture.md](sync-architecture.md)), and it replaces a generation the pointer names once its listing shows
that generation's retirement marker ("Self-repair" in the same section). One case remains: a device still running a
build older than the markers (v0.30.0, the released one) re-creates a deleted pointer and no device of this build has since made a sync that may
transfer in bulk. This closes once every device syncing to the folder is updated; such a build cannot be changed after
the fact.

### Symptom

If the pointer is deleted from outside the app, a device running a build older than the retirement markers whose own
generation was retired can recreate the pointer for it (that build's "no pointer, own generation already sent into"
branch): it does not look for markers, so it does this whenever the pointer is gone.

A sync deletes a marked generation's files once the marker and the pointer it read are 30 days old, so that
generation's base may be gone: devices that join it wait for a base that never appears, and data only that device held
does not reach them (it believes it has sent it).

The next sync of a device running this build that may make a bulk transfer (an automatic sync on a metered network
waits; a manual sync always repairs — "Network Gate" in [sync-architecture.md](sync-architecture.md)) finds the
re-created pointer of transport format 3 and moves from it ("Moving from transport format 3" in
[sync-architecture.md](sync-architecture.md)): it receives what the generation's files still hold and replaces the
generation by a new one, which every device of this build rejoins with a full send. The earlier build reads the new
pointer as newer than it understands and stops ("update the app"); once updated, it receives from its old generation
and rejoins with a full send, and the data only it held comes back. The state lasts until a
device running this build makes such a sync after the pointer was re-created — for example while every device syncing
to the folder runs an earlier build, or while those of this build sync only automatically on a metered network.

### Why it is not closed

The earlier build's device does not check, and no provider lets the cloud refuse its pointer write; the repair needs a
device of this build to make a sync that may transfer in bulk, which moves from the re-created format-3 pointer.

It needs a pointer deleted from outside the app, and can then happen at the device's next sync. It loses data only
once the generation's files are gone, which also needs the device to have stayed on the old generation for 30 days.

### What a real fix would need

Updating that device.

## Delta sync: a delta reaching a left generation after its grace period is not carried over

**Triage**: `Fixable with a redesign`

**Status**: open, in three cases set out under "Symptom". In each, a file of a generation a device has left is still
unmerged when that generation's files may be deleted (30 days after its newest marker and the pointer): (1) it reaches
the generation, or first shows in its listing, only then, from a device that never syncs again — or every device
receiving from it stops syncing before its listing shows the file; (2) it is of a newer
transport schema than every device still receiving from the generation can merge, and those devices are updated only
after the deletion; (3) on Google Drive, every copy of it the device recorded is deleted, and no listing or lookup by
name of that device shows the copy that remains.

### Symptom

A device that leaves its generation ("Never pointed at again" under "Stale Generations and Archives" in
[sync-architecture.md](sync-architecture.md)) goes on receiving from it in later syncs ("Receiving afterwards"), so a
delta its leaving listing did not show, or one uploaded later, still reaches the current generation through its outbox.
It retires the generation with a receipt marker, which starts the 30 days, placed only once a send has carried what the
receive before leaving merged, and counted only while the pointer names the generation that send went into: nothing
received from the generation is left in that device's database alone, or only in a generation a reset discarded, when
the generation's files may go.
That receive ends in a sync in which the generation's files may be deleted, and from then on any device's stale-file
deletion removes them. A delta that only reaches that generation afterwards (a device offline the whole time, which
sends its last delta into the generation it still believes current and then stops syncing) — or that a listing first
shows only then — is deleted unmerged with the rest, or left in the generation's files without any device receiving
it. The same holds for a file that reached the generation in time but that no listing of a device still receiving from
it has shown when every such device stops syncing: a device that moved from transport format 3 places its marker only
once its receive has every file its listing shows, so a file a lagging listing hides then is left to the devices that
still sync, and when none of them lists it before they stop, it is deleted unmerged once the marker is 30 days old.

A file that reaches the generation in time can be lost the same way when it is of a newer transport schema
("Receiving afterwards"): a device whose build cannot merge it leaves it unseen until the app is updated, and its
record keeps only its own deletion from removing the generation's files. If every device still receiving from the
generation is such an older build, none merges the file, while a device without that record — one that never was in
the generation, or whose receive from it has ended — deletes the generation's files once they may go; the older builds,
updated after that, no longer find the file, and its changes are not carried over.

The record can also end while a file of the generation that a listing showed the device, and that it has not merged —
such a file awaiting an update, or any other — is still there. Whether it is still there rests on the copies of it the
device has learned of — every listing entry of its name in a sync that receives from the generation as one being or
having been left (a receive before leaving, the trailing receive, and the ordinary receive of the generation the departure
copies (`ks_departure_copies`) name, for a file it has not merged), the copy such a receive's download got, a copy a lookup by name finds —
and on Google Drive one name can have several copies: a resend whose name lookup lags creates a second one, and Drive's
create race then keeps one of them and deletes the other. If every copy the device recorded is deleted and no listing
or lookup by name of that device shows the copy that remains before the generation's files may go, the file counts as
gone, the record ends, and the remaining copy is deleted with the rest of the generation's files — the case above of a
file a listing first shows only then.

### Why it is not closed

Keeping the receive going for longer only moves the boundary: a device's deletion cannot know whether a device that
has not synced for 30 days will still send, and no device keeps a left generation's files from another device's
deletion. Nor can a device learn of a copy that neither its listing nor a lookup by name shows, and Google Drive offers
no other way to find it; a copy a download's fallback by name found, or a failed download's lookup by name found, that
the device could not record — the app stopped, or the write failed, between the lookup's answer and the write, which
comes before the copy's contents are requested (a fallback's) or before the failure is returned (a failed download's) —
counts as one the device never learned of. Closing it needs the devices to agree when a left generation's files may go.

### What a real fix would need

Coordinating stale-generation deletion across devices — for example each device recording in the cloud which left
generations it has finished receiving from, and a generation's files going only once every device that was in it has
recorded so (with a rule for devices that never sync again) — or a device that finds its generation gone rejoining
with its unsent changes through a full send rather than sending into it. Persisting an "unresolved" mark for a file
before its lookup by name does not close the copy that could not be recorded: the mark carries no revision, so it can
never tell the file gone (it stays even if the app stops after the lookup answered "none" and before the mark is
cleared), which only turns a possible loss into a hold that never ends, and ending it would need a redesign of how the
receive before leaving and the receive afterwards end.

## Sync: a cache cleanup by another retention period, or by an earlier version, deletes articles on every device

**Triage**: `Fixable with a redesign`, `Expires over time`

**Status**: open. One of the cases below, a clock set ahead, needs nothing more, and occurs on a device that is
connected and has received everything too. The others need a cache cleanup that ran before the device had received what the other devices hold, whose deletions are
sent later. For example, another device's longer retention period had not been sent yet when this one, connected, received and
cleaned up; or the cleanup ran with no cloud provider connected (or, on Windows and Linux, with a credential store that could not be
opened at startup, which reads as not connected; a store that opens but reports a read error counts as connected, so the
cleanup waits for a sync); or, on Google Drive with no sync data in it yet, the device's first full send failed while another
device created the sync data, and the lookup by name did not show it yet. `Expires over time` covers only the deletions made by
an earlier version.

### Symptom

Such a deletion is undone wherever another device saw the article in its feed on a later day than the one it was judged by
("Sync Target Article Range" in [sync-architecture.md](sync-architecture.md#sync-target-article-range)). It still reaches every device in
these cases:

- **The retention period differed.** The device cleaned up by a shorter `cache_retention_days` than the one the other devices
  use, and none of them saw the article on a later day: they would have kept it, but it disappears there too.
- **The deleting device's clock was ahead**, so its retention period ended early: the same happens.
- **An earlier version made the deletion** (up to schema version 4). It does not say what it was judged by, so nothing undoes it
  while the row has no `deleted_cached_at` from another cleanup. Where it has one, that value decides.

Starred articles stay visible, and the latest 10 per feed as the deleting device knew them are not deleted. The rows and
their bodies stay in each device's database.

### Why it is not closed

A deletion says up to when its device had seen the article (`deleted_cached_at`), not by which retention period it was judged.
Not cleaning up while disconnected would leave a device used without a cloud growing without bound. On Google Drive, not
counting a sync whose first full send failed as a full receive would keep a device whose sends go on failing for another
reason (a full cloud storage, say) from ever cleaning up, since it has nothing to receive that would count instead. What an earlier
version deleted by cannot be recovered.

### What a real fix would need

For the retention period: deciding whether an article has expired from the synced `cached_at` and the synced setting when it is
read, instead of recording a deletion — a redesign of the cleanup and of what a deletion means in the merge. A clock set ahead would
then hide the article on that device only.

## Sync: a feed subscribed at another feed's former URL is merged with it

**Triage**: `Fixable with a redesign`

**Status**: not fixed — the merge cannot tell a reused URL from a shared one. Needs a feed that moved by a permanent redirect,
a different feed served later at the URL it left, and a device that has not yet received the move when it meets the second one.

### Symptom

Two unrelated feeds become one row on every device. It keeps the URL, title and folder of whichever version is newer; the articles
of both end up in it, with their read and star state and tags. From then on only that one URL is refreshed, so the other
feed's new articles stop arriving, and subscribing to it again under its old id leads back to the merged row.

### Diagnosis

Feed `a` moves from X to Y on device 1. Another feed is then served at X, and device 1 or a third device subscribes to it as
`b`. Device 2 still holds `a@X`. When it merges a file with `b@X`, two ids hold one URL at once, which is exactly what makes a feed
identity edge (`FeedIdentitySql.recordUrlEdges`; a fold does the same, `ReduceSql.feedUrlEdges`). That `a` had already left X
is not known there yet. No edge is needed when a device that has not received the move subscribes to X itself, or did so under the id
`a` was made with: a feed's id derives from its URL, so the new feed takes `a`'s own id at once. The edge set only grows, so the merge is never undone once the move arrives.

### Ruled out

- **Dropping the edge once the move arrives.** An edge another device has acted on cannot be taken back without the
  result depending on arrival order, which breaks convergence.
- **Not merging on a shared URL.** `feeds.url` is `UNIQUE`, and the same feed under two ids is the common case.

### What a real fix would need

Synced evidence of when a feed held which URL (a stamped URL history per feed), so that a collision counts only when both
held the URL at the same time — a transport format change and a redesign of feed identity discovery (and of how a feed's id is
derived, for the case where both have the same one), as in
"Sync: a feed identity collision no device observes leaves two feeds".

## Cloud sync: a very large feed list can make one sync file larger than a provider takes in one upload

**Triage**: `Fixable with a redesign`

**Status**: open. Needs so many feeds, tags or settings, or one article with a title, URL and other short fields so long, that they alone
take more than 150 MB compressed — less on a Nextcloud server set up to take only smaller uploads.

### Symptom

The sync fails with the ordinary storage error on every attempt, or a fold is given up every time and the deltas pile up.
Nothing is lost: the unsent changes stay in the outbox and receiving goes on, but this device's changes do not reach the others.
A provider's refusal reads as any storage error, so while the app runs the sync is retried by itself, up to once an hour, and uploads again
what it sends before the refused file.

### Diagnosis

What a device sends is split into files of at most 8 MiB compressed ("Splitting" in
[sync-architecture.md](sync-architecture.md#splitting)), except two things: the directory of a base, which holds every feed, tag, folder,
setting, link and identity edge in one file, and a single row. Such a file can be larger than a storage takes: every upload but Google Drive's
is one request, for which Dropbox documents 150 MB and OneDrive 250 MB, while Nextcloud's limit depends on the server and any proxy before
it. Google Drive takes a file over 5 MB through a resumable upload session, so there only what a device accepts
(`MAX_SYNC_DB_SIZE_BYTES`, 1 GiB) is the limit. Article bodies are always split.

### What a real fix would need

Splitting the directory as well, into parts whose references are checked across files, and rows cut into pieces — or uploading in
parts through the other providers' upload sessions too, while keeping the create-only guard a single request gives today.

## Delta sync: a file that cannot be downloaded holds a generation for a day, and its old data for good

**Triage**: `Not fixable (external)`

**Status**: a storage refusing its own file is outside Keryx; the change in the file is lost only where the generation
already had a retirement marker (below), or when the file is removed by hand.

A device leaves a generation only once it has received its files ("Never pointed at again" in
[sync-architecture.md](sync-architecture.md)). When the cloud storage lists a file but refuses its download every time:

- in the generation in use, every sync that needs the file fails until the sync data is reset, or the file removed by hand. A
  reset of it does not ask for the file, unless this device lacks an article's text and the file may tell where that is; it then has to be tried again
  for about a day, as below;
- while the generation is being left or repaired, every sync fails for about a day (3 syncs and 24 hours; a few days when
  many files are refused and an article's text is looked for in them). Unsent changes stay
  on the device meanwhile, and the other files are received;
- afterwards the old generation's files, and body files nothing names, are not deleted while the refused file is there, since
  its change may be in no other place. Resetting does not help: removing the file by hand does, and gives up its change;
- a generation that already had a retirement marker of this version's form when it was repaired is deleted about 30 days after
  the later of that marker and the repair, the refused file with it;
- a refusal that reads as rejected credentials (HTTP 403) is not counted, since nothing tells the two apart: Keryx asks to
  reconnect, and the generation is not left until the file is removed by hand.

### What a real fix would need

A storage that serves the file again, which ends all of it. Which change is in a file that cannot be read is unknown, so
nothing better can be done in Keryx.

## Delta sync: changes in a lost base come back only from a device that holds them

**Triage**: `Not fixable (external)`

**Status**: a base, a segment or a delta no base holds yet, deleted from the cloud storage by something other than Keryx (by hand, say), or lost by the storage.

Once the deltas a base folded are deleted, the base and its segments are the only copy in the cloud. When one of them is lost, a device that
merged it replaces the sync data after about a week ("Self-repair" in [sync-architecture.md](sync-architecture.md)), and every device
sends what it holds. What this cannot bring back, or not at once:

- a change held only by devices that never sync again is gone for every device that had not received it;
- until the replacement, a device that joins, or was away for longer than the deltas stay, lacks those changes;
- where every device syncs automatically on a metered network only, the replacement, a full send, waits for another network, a manual sync,
  or the mobile-data setting "Always";
- where a device cannot tell whether a change it merged is still there (it was away for long, say, and another copy of a cloned database sent
  one under the same number), it sends what the cloud lacks only after about another week of syncing, on a network as in the item above, and
  once every file the generation lists can be downloaded;
- a base sent by an earlier version, whose format does not show which changes it folded, is taken for replaced by a later base that names the changes it
  names; a change of it that is in no other file is not missed when it is lost.

### Workaround

Restoring the file from the storage's trash within the week, where the storage has one, ends all of it. Resetting the cloud
sync data does not bring back more, but at once: every device then sends all it holds.

### What a real fix would need

A storage that keeps every file until Keryx deletes it. A change whose only copy is gone cannot be had back from anywhere else.

## Delta sync: a device whose syncs are all cut short may never finish preparing a rejoin

**Triage**: `Fixable with a redesign`

**Status**: open. Needs a device that has not known for a week whether changes it merged are still in the cloud ("Changes that may be in no
file any more" in [sync-architecture.md](sync-architecture.md)), and whose every sync ends early (an iOS app sent to the background, say),
before it has checked all the sync data. The device keeps its own data.

### Symptom

The device goes on sending and receiving changes and fetching article text as usual, but does not get to send what the cloud may lack. A change that is
indeed in no file any more stays missing on the devices that never received it. The downloads stay in the cache meanwhile, at most one copy of
the generation.

### Diagnosis

Before it rejoins, the device downloads everything it will then receive (`DeltaSync.prepareRejoin`). A sync cut short leaves the files it had,
and the next one goes on from them, but unpacks and checks each of them anew (`DeltaSync.canReceiveAnew`, `validCached`), since nothing records
which copies were found sound. With much data, that alone can take all the time a sync gets. A file whose download does not fit into one
sync starts over each time too.

### Workaround

Leaving the app open once until a sync has finished ("Sync now"). After a download that failed, or that the device had no room for, the preparation
is not tried again for a day, and a sync in that time finishes without it: what kept the file from being had must be put right (space freed
up, say), and the app left open for a sync again once the day has passed.

### What a real fix would need

A lasting record of the cached copies found sound, tied to the very files, so that a later sync need not check them before the rejoin (the
receive after it does so anyway), and downloads that go on from where they stopped, with every provider.

## Delta sync: after a stopped replacement, automatic sync over mobile data can wait for another network

**Triage**: `Fixable with a redesign`

**Status**: open. Needs a base that has lost a segment to something other than Keryx, a device whose replacement of the sync data was stopped
halfway (the app was ended, or the storage was full, say), and then a new base another device folds. Nothing is lost: the changes stay
on the device and are sent later.

### Symptom

Until the sync data is replaced, which that device tries again only after about another week, its automatic syncs on a network that allows
changes only neither send nor receive once another device has folded a new base. One sync on an unrestricted network, or a manual one, sets this right until
the next fold. The Cloud Sync settings tab shows the sync as waiting, and a warning follows after a day.

### Diagnosis

Stopped after it left the generation, the device joins it again, and can never receive the broken base whole. So no receive counts as
complete (`ks_received_server_at` is not recorded), and each one fetches every base the device does not know, as after a long absence
(`stale` in `DeltaSync.receive`). The broken base itself is passed over on any network, but a new one is a bulk transfer, for which the sync waits. A
device that joins such a generation for the first time is in the same position.

### Workaround

"Sync now", a sync over Wi-Fi, or the mobile-data setting "Always".

### What a real fix would need

A receive that counts as complete but for the bases known to be broken, with a record of these, so that a device that syncs regularly takes
the deltas and leaves new bases alone. Whatever only a broken base holds must go on counting as not received.

## Delta sync: a body file gone from the cloud and from every device stops deletions

**Triage**: `Fixable with a redesign`

**Status**: open. Needs a body file that is deleted from the cloud storage by something other than Keryx (by hand, say), or
left there with another size, and a body in it that no device still syncing holds and no listed delta carries.

### Symptom

The article shows its title without its text. From then on no base and no delta of that generation is deleted (segments and body files no
base names still are), so the cloud storage fills faster.
Syncing goes on, and nothing else is lost. (A body file that is still there but damaged is marked, and stops deletions only until a
folding device has made anew what it can: see "Bodies" in [sync-architecture.md](sync-architecture.md#bodies).)

### Diagnosis

A base is a reason to delete older files only while every body file it names is listed ("Garbage collection" in
[sync-architecture.md](sync-architecture.md#bases-and-garbage-collection)), since an older file could hold the only copy of a
body. A device that has the bodies replaces the file, when it is the one that folds, but
here none has: Keryx cannot tell a body nobody has from one a device not
syncing at the moment has.

### Workaround

"Reset sync data" on a device that has everything: it starts a generation that names no lost file.

### What a real fix would need

A record in the cloud that a body is given up, which every fold honors and a device that has the body after all can undo.

## Delta sync: a body cut over several files is never moved out of a file hardly in use

**Triage**: `Accepted as spec`

**Status**: open; it costs only cloud storage. Needs an article body over 256 KiB, which is cut into pieces, that falls on
the boundary of two body files (one over 8 MiB compressed always does).

### Symptom

A body file of which little is in use stays in the cloud as long as a current body has a piece in it, where the rest of such a file
is otherwise moved and the file deleted.

### Diagnosis

A repack replaces a body's place as a whole ("Smaller and fewer files" in
[sync-architecture.md](sync-architecture.md#bases-and-garbage-collection)). Moving one piece would leave places of two copies mixed, and
moving all would fetch files that need no repack.

### What a real fix would need

Places recorded per piece, so that pieces of different copies can be combined. Starting a new body file before a body that would fit in
one whole would avoid most cases, not one over 8 MiB.

## Apple: a subscription confirmed in the share extension can come back after an unsubscribe elsewhere

**Triage**: `Fixable with a redesign`

**Status**: not fixed — the subscription and the record that it was applied cannot be written as one. Needs the app to end
between subscribing a feed confirmed in the share extension and discarding its inbox entry, and the feed to be
unsubscribed on another device, with that unsubscribe synced here, before the entry is applied again.

### Symptom

A feed the user unsubscribed on another device is subscribed again, on every device, the next time Keryx applies
the subscriptions confirmed in the share extension (when it comes to the front, say).

### Diagnosis

`App/SharedSubscriptionApplier.swift` subscribes an entry through `KeryxSdk.subscribeSharedFeeds`, a database
transaction, and then discards the entry (`SharedLinkInbox.markApplied`: a name recorded in the app's `UserDefaults`
and a file deleted in the App Group container). An app that ends between the two — quit, killed, out of background
time — finds the entry again and subscribes it again. For a feed still subscribed that changes nothing. But a
subscription made after an unsubscribe wins over it (`docs/external-spec.md` §5), so if the unsubscribe has arrived
in between, the second subscribe brings the feed back.

### Ruled out

- **Discarding the entry first.** An app that ends before subscribing then loses the confirmed subscription, which
  the user was told would be added.
- **Skipping a feed that is deleted in the database.** It cannot tell an unsubscribe that came in between from one
  made before the share, which the user's new subscription is meant to override.

### What a real fix would need

Recording the entry as applied in the same database transaction that subscribes it (a table of applied inbox
entries, say, keyed by the entry's name), so that a retry sees it applied and only discards the file. That is a
schema change, local-only, with its own cleanup of old rows.
