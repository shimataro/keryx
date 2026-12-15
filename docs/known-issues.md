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
compose-multiplatform#3977 was closed in April 2024, yet the crash still reproduces on the versions
this app uses — see "Re-checking after a library update" below for the last check.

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
  dependency graph; still reproduces 5 / 5 as of the version tested — re-check per "Re-checking
  after a library update" below rather than trusting this version number indefinitely).

The only thing that prevents it is removing the scroll-into-view behaviour entirely, which would
mean the selected article can sit off-screen during keyboard navigation. That is a worse trade than
the crash's low frequency, so it was not taken.

### What a real fix would need

A fix upstream in Compose's lazy-list item reuse, so that a `LayoutNode` taken from the reuse pool is never
already detached (the reports linked under "Cause"). "Re-checking after a library update" below shows when it
has landed; the node-count mitigation, the harness's `@Ignore` and the "Gaps and node count" section can then go.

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
effect and passes whether or not the bug is there — which it did for a while, after the effect's key
changed.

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
app. The app-side geometry it was first blamed on was measured and found exact. The genuine
hit-area defects the investigation *did* uncover are fixed — see "What was actually fixed" below.
This entry concerns the **Compose desktop build on macOS** (kept for internal verification; the
shipped macOS app is the native SwiftUI app, `external-spec.md` §2) — the list rows, test and
measurements below are all the Compose ones.

### Symptom

Aim at the very bottom edge of a selected feed / folder / tag / article row — close enough that the
cursor visibly overlaps the selection highlight — and click: the row *below* is selected instead.
Since rows are separated by a 4dp gap, the newly selected row's highlight then begins a visible
distance below where the click appeared to land, which reads as the selection jumping past the
click. Reported repeatedly as "clicking inside the highlight selects the item underneath".

That distance grew when the gap went from 2dp to 4dp (a drag insertion marker no longer fills the
gap, so `LIST_ROW_GUIDE_CLEARANCE` now holds it clear of both highlights — see the `ui-guidelines`
skill). The cause below is unchanged and lives in the OS, so this is a slightly more visible
symptom of the same thing, not a new defect.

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

### What was actually fixed

The hit-area defects found while investigating this are fixed, and `ListRowHitAreaTest`
(`composeApp/src/desktopTest/.../ui/home/`) pins the current geometry:

- **A row's hit area is its whole band**, margin and rounded corners included, while the painted
  highlight is inset and clipped — `listRowClickable` / `listRowSurface`
  (`ui/home/ListRowChrome.kt`) keep the two apart, so no point inside a row selects nothing.
- **The hit boundary between two rows is the gap's midpoint.** The drag insertion marker is painted
  into the rows' own margins (`insertionMarkers`) rather than laid out, so it takes no space from
  either row.
- **A row's band height does not depend on its state** (a folder header collapsed or last, a feed
  row last in its group).

What remains is only the edge case above.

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

## A concurrent write can fail a read-then-write transaction with a non-retryable SQLITE_BUSY

**Triage**: `Should fix before release`, `Fixable with a redesign`

**Status**: not fixed — a real fix needs a purpose-built JDBC driver that issues `BEGIN IMMEDIATE`
(see "What a real fix would need" below), a change to the core data-access layer outside the scope of
the change that found it. Worked around in the one test it made flaky.

### Symptom

Under concurrent writers, a subscribe's `feeds.upsert` (`FeedRepository.doSubscribeFeedWrite`, the
write phase of `subscribeFeedWrite`) can throw
`org.sqlite.SQLiteException: [SQLITE_BUSY] The database file is locked`. This is an *uncaught*
exception on the calling thread, not a `Result.Err` — there is no `try`/`catch` around that
`db.transactionWithResult {}` block, so the exception propagates past `FeedRepository` entirely.

First observed via a CI-only flake in
`FeedRepositoryTest.subscribeFeedSerializesSortOrderAllocationAcrossConcurrentCalls` (two real
`Thread`s calling `subscribeFeed` concurrently against a file-backed DB), then reproduced locally
(1 failure in 30 runs) with the same stack trace.

### Diagnosis

A subscribe's write transaction (`doSubscribeFeedWrite`'s `db.transactionWithResult {}`) reads before
it writes (`feeds.getByUrl`, and for a new or resubscribed row `insertionSortOrderForNewFeed` /
`feeds.nextSortOrderInGroup`, then `feeds.upsert`). SQLDelight's `JdbcSqliteDriver` always issues a
plain `BEGIN TRANSACTION` (SQLite's default *deferred* mode), so the transaction starts by taking
only a SHARED lock at the read and has to **upgrade** to RESERVED at the write.

SQLite's own lock-upgrade rule (documented behavior of `sqlite3_busy_handler`) is: if granting the
upgrade could deadlock against another connection that is itself waiting to upgrade, SQLite returns
`SQLITE_BUSY` **immediately, without invoking the busy handler**. `busy_timeout` (this app's
`SQLITE_BUSY_TIMEOUT_MS`, applied via `sqliteConnectionProperties()`) only governs waiting to
*acquire* a lock that has no conflicting upgrade in progress — it does not apply here.

The two overlapping writers in the failing test, as the code stood when it was observed: the first
`subscribeFeedWrite` call held RESERVED inside `feedPlacementMutex.withLock { db.transaction { ... } }`,
but the *next* thing that call did after releasing the mutex — `articleRepository.upsertParsed(feedId, fetched.articles)`, a
separate per-feed `db.transaction {}` — could still be mid-flight, still holding a lock, when the
second call's own transaction tried to upgrade its SHARED read lock to RESERVED for its write.

That particular overlap is gone: a subscribe now writes its articles inside the same transaction as its
feed row, under the mutex (`writePrefetchedSubscription` → `doSubscribeFeedWrite`). The search index's
catch-up (`indexMissing()`) still writes after the mutex is released. The transaction still reads before
it writes, so another writer — a refresh, or an earlier subscribe's catch-up — can still make its upgrade
fail the same way, and the conclusion below stands: the real fix is `BEGIN IMMEDIATE`.

### Ruled out

- **`busy_timeout` does not help.** It is set (`SQLITE_BUSY_TIMEOUT_MS = 5_000`), yet the failing
  test run completed in well under a second — no waiting occurred, consistent with a failed lock
  *upgrade* bypassing the busy handler rather than a slow acquisition timing out.
- **Switching to WAL mode would not remove this**, only narrow the window: WAL still serializes
  writers, and a writer that needs to upgrade past another writer's held lock fails with
  `SQLITE_BUSY_SNAPSHOT` for the same underlying reason.

### What a real fix would need

A `ConnectionManager`/`JdbcDriver` that issues `BEGIN IMMEDIATE TRANSACTION` instead of a plain
`BEGIN`, so a transaction that is going to write takes its write lock up front instead of upgrading
into it later — turning the failure mode into an ordinary, retryable "wait for the lock" case that
`busy_timeout` already covers. `app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver` is a
`class` (not `open`), and its transaction begin/end/rollback come from a private
`connectionManager(url, properties)` factory, so this cannot be done by subclassing — it needs a
purpose-built `JdbcDriver` implementation in `desktopMain`, reimplementing
`ThreadedConnectionManager`'s per-thread connection handling and the listener bookkeeping
`JdbcSqliteDriver` itself does. Because every transaction would become a writer up front, this needs
separate evaluation of its interaction with FTS incremental indexing and the sync merge before it
could be applied — out of scope for a CI-flake fix.

### Where this can happen

Confirmed by inspection (not by triggering each one) — a transaction reads before it writes:

- `FeedRepository.doSubscribeFeedWrite` (`FeedRepository.kt`, the `db.transactionWithResult {}`
  covering `getByUrl` and `insertionSortOrderForNewFeed`/`nextSortOrderInGroup`, then `upsert` and the
  articles' insert) — the one this was observed against, back when it was `subscribeFeedWrite`'s own
  `db.transaction {}`.
- `FolderRepository.deleteFolder`'s transaction. `FeedRepository.moveFeedsOutOfFolderLocked` reads
  `getByFolder`/`nextSortOrderInGroup` before opening its own `db.transaction {}`, but `deleteFolder`
  calls it inside its transaction, so those reads still come first in that outer transaction, ahead of
  the per-feed writes and the folder's soft delete.

`FeedRepository.moveFeed` and `FolderRepository.reorderFolders` read their ordering *before*
opening `db.transaction {}`, so they don't have this shape. (`moveFeed` holds `feedPlacementMutex`
across that read and its transaction, so it cannot interleave with a subscribe placing a feed in the
same group, while keeping the read outside the transaction.) Neither does the feed-refresh apply
transaction (`FeedRepository.kt`, around `applyFetch`), which only writes — its first statement is
a write even for a redirect (the redirect's own reads come after it).
`TagRepository.createTagAndAttach` and `FolderRepository.createFolderAndMoveFeed` write first (`reactivateByName`,
then `insertIfNameAbsent`) and read only after it, so their transactions hold the write lock from their
first statement.

### How the test was worked around

`FeedRepositoryTest.subscribeFeedSerializesSortOrderAllocationAcrossConcurrentCalls` now subscribes
a feed with no `<item>`s. With no articles to write and no search-index catch-up, the first
call's post-mutex work is read-only, so there is no longer a second writer left to race the upgrade.
See `testing.md`'s note on concurrent-write tests for the general pattern.

## A sync merge holds the database's write lock for its whole length

**Triage**: `Fixable with a redesign`

**Status**: not fixed — closing it needs a redesign of the merge outside the scope of the change that
found it (see "What a real fix would need"). Delta sync narrows it: an ordinary sync merges only the few rows
that changed, so the long hold is now limited to the merges that apply a whole base — a device joining, or
catching up after more than a week offline.

### Symptom

While a sync merges, every other write to the local database waits. A write that waits longer than
`busy_timeout` (`SQLITE_BUSY_TIMEOUT_MS`, 5 s) fails with `SQLITE_BUSY`: a read/star change or a feed-list or
settings write handed off by the UI is reported as a local-write failure in the notification center
(`LocalWriteFailureReporter`) and the UI undoes it, and a feed refresh's apply step fails for that cycle.

### Diagnosis

`DatabaseMerger.merge` runs every `MergeSql` statement inside one transaction on its dedicated connection,
so the write lock is held from the first statement to the commit or rollback, and the time grows with the
number of rows merged. A delta holds only the rows changed since, so an ordinary merge is short; a base holds
every synced row, so with enough articles — which an unlimited cache retention allows — merging it exceeds
`busy_timeout`. A constraint failure whose verdict needs the deferred re-run (a FOREIGN KEY failure with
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
- **Splitting a base merge into several transactions as it stands** would let a failure or a crash leave a
  half-applied merge behind while `sync_applied` says nothing about it.

### What a real fix would need

A base merge applied in bounded transactions that each leave the database consistent (foreign-key-safe
order) and can be re-applied idempotently, with the base recorded in `sync_applied` only after the last one,
so the lock is released between them and a merge interrupted at any point is simply completed by the next
sync. It has to keep every guarantee in "Merge (`DatabaseMerger` + `MergeSql`)" and "Merge Failure
Classification" in [sync-architecture.md](sync-architecture.md) — including the classification's
in-transaction checks — and the FTS rule that the merge is followed by the `search_text` recomputation and
`indexMissing()`.

## Home reads the database on the main thread while it is constructed

**Triage**: `Should fix before release`, `Fixable with a redesign`

**Status**: not fixed — moving the first database open and the first reads off the main thread needs the
whole startup flow redesigned, which is outside the scope of the change that found it (see "What a real fix
would need"). The re-key map's own load (`IdRemaps`) was moved to the background; the
reads below remain.

### Symptom

`HomeViewModel`'s construction runs on the main thread (`koinViewModel` during the first composition) and
reads the database synchronously: the restored selected article (`restoredArticle`, the
`ArticleRepository.getArticleByIdResolved` of `lastArticleId`) and the filter's target
(`validateFilterTarget`) — for a feed filter always, since the feed id is resolved from the database whether or not
the re-key map has loaded, and for a tag/folder filter whose map has already loaded. On Android the driver opens the
file, and runs its schema migration, lazily on the first query, so a first launch after an update can do that
work on the main thread, where a long migration shows as a frozen start or an ANR.

### Diagnosis

Found while tracing the re-key map's load (`App.kt` → `koinInject<SettingsRepository>()` →
`IdRemaps`), which read `ks_id_remap` in its constructor on the same thread. The reads in
`HomeViewModel` are older than the re-key work. Nothing on the path switches dispatchers before the first
query. The ViewModel needs the restored filter and article at construction because `filterRestoredOnLaunch`,
`articleRestoredOnLaunch` and `initialHomePane` are fixed from them, and the article list's first emission
pins the restored article (see `restoredArticle`).

### What a real fix would need

The first database open, and with it the schema migration, run before the UI is shown (on a background
dispatcher, behind a splash or the existing startup-failure view), so every later read — these included —
finds an open, migrated database and is fast. Restoring the filter and the article would then either wait on
that step or become asynchronous, with `initialHomePane` decided once they have landed; the second is a change
to what Home shows on its first frame, so it needs the layout's own handling of a not-yet-restored selection.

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
- **SQLite `DROP COLUMN` is supported on every targeted platform.** `ALTER TABLE … DROP COLUMN` needs SQLite ≥ 3.35. Check the bundled versions in `gradle/libs.versions.toml` (desktop sqlite-jdbc) and `.claude/rules/android-sqlite-bundling.md` (Android) rather than trusting a number written here, and on Apple (which uses the OS's own SQLite) confirm on a real device of the oldest supported OS before relying on it.

The removal must be performed by a schema migration after version 3 (i.e., version 4 or later) and must follow this order:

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
`version` and compares it before writing, which leaves a window between the read and the write. When its
name query finds no file — `files.list` can lag behind a write — it reads the file the expected revision names
by its id instead, and never creates one, so the lag cannot turn a revision-checked write into a second file. To
re-check whether this still holds, look in the official `files.update` reference (and its media upload)
for an ETag / `If-Match` precondition or a documented `412`.

Drive has no atomic create-if-absent either, and its listing is eventually consistent, so two devices
creating the same name can both succeed. For delta and base files that is harmless: a name embeds the hash of
the content, so two files with one name are the same file.

### What can be lost

- **The pointer** (`keryx-sync.json`): two devices resetting the cloud data at once can both replace it. The
  losing device's generation is simply never used; on its next sync it sees the winning generation and rejoins
  with its full state, so nothing is lost. Another device may already have joined the losing reset's generation and
  sent into it: the winning pointer names in `"replaced"` the generation its writer replaced, not the overwritten one,
  so every device in the overwritten reset's generation receives from it before leaving and marks it ("Cloud File
  Structure" in [sync-architecture.md](sync-architecture.md)), and a change sent there reaches the winning generation
  even when the device that sent it never syncs again. Two first devices creating the pointer at once resolve the same way.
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
    takes the pointer as absent — as it did before the reservation, and the case above follows. The reservation does
    not make this worse. Nor is a creation settled when step 1's name lookup finds another device's pointer while it is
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
    nothing wrongly. The generation the hidden pointer names then stays in the cloud unmarked, and its files are never
    deleted. Its data is not at stake: the created pointer names as replaced only the reset's own generation (or none,
    `"replaced":null`), so a device in the hidden pointer's generation that reads it receives from its own generation
    before leaving it, and one that reads the hidden pointer stays where it is. Storage, not data, is what this costs,
    and only on Drive. A real fix needs the lookup by name to be
    consistent, or a create-if-absent on Drive.
- **The pre-delta stub** (`keryx.db.gz`): a build older than delta sync can overwrite the stub with its full
  database. The legacy watch notices the changed revision, merges that database (recording what it changes, so
  it reaches every device as deltas) and puts the stub back. If the older build's overwrite and the stub's
  replacement land in the same window, that one write of the older build is lost. This lasts only as long as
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

## OneDrive: a revision-checked upload to a removed file is undocumented

**Triage**: `Not fixable (external)`

**Status**: not fixed — external (Microsoft Graph) documentation gap. Under RFC 9110 OneDrive does not create the
file. A 412 is taken as a conflict; a 404 or another error fails that sync for now, and the next sync reads the
pointer again and finds it gone. Either way nothing is lost. Should Microsoft create the file against the RFC, nothing
is lost either: the pointer written names in `"replaced"` the generation its writer replaced, so a device that started a
generation of its own meanwhile receives from it before leaving it ("Cloud File Structure" and "Never pointed at again"
in [sync-architecture.md](sync-architecture.md)). A stub written that way is harmless, since what is put in place is
the stub. The entry stays because the behavior is still undocumented.

### Symptom

None observed. A revision-checked write — the sync pointer on a reset or self-repair, the pre-delta `keryx.db.gz`
stub — whose file is removed between the device's read and its write gets an answer from OneDrive that the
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

## Delta sync measures a delta's age by the clock of the device that wrote it

**Triage**: `Fixable with a redesign`

**Status**: not fixed — closing it needs a time source the devices share, which the providers do not offer
in a form every one of them supports (a redesign outside delta sync's scope). With ordinary clocks nothing
happens; a clock far behind delays another device's convergence, and in one case (a cloned database writing under a
shared identity) can leave a change unreachable for devices that join later. That case is also reachable with
correct clocks, through a provider listing that lags for about the grace period.

### Symptom

Two rules of "Bases and Garbage Collection" in [sync-architecture.md](sync-architecture.md) compare a delta's
creation time — `ks_meta.created_at`, also in its name, from the writing device's clock — with another device's clock:

- a delta is garbage-collected once it is `KS_DELTA_GRACE_MS` old by the collecting device's clock, and
- a base's `ks_vector` implies only deltas created at least `KS_DELTA_GRACE_MS` before the base itself, by the base's
  own creation time — the folding device's clock (so a duplicate of an implied `(device, seq)`, written by a cloned
  database, is not taken as folded when it was not).

A device whose clock runs far behind writes deltas that look old at once. Its delta can then be collected as
soon as a base covers it, before a device that last received less than a week ago lists it. That device sees no
gap when the writer has gone quiet, and merges the change only when its own last receive becomes older than
`KS_DELTA_GRACE_MS − KS_RECEIVE_STALE_MARGIN_MS` and it fetches the bases — up to six days late.

Two cases can leave a change unreachable:

- **A duplicate written under a clock off by days.** If the slow writer is a cloned copy of another device, a
  duplicate it writes under the shared identity, of a `(device, seq)` a base already implies, carries a creation time
  days in the past. It can then fall before that base's cutoff and be implied without having been folded: no device
  folds it, receivers that know the base skip it, and once it is collected a device joining afterwards does not get
  it (the devices that merged it while it was listed keep it).
- **A listing lag lasting about the grace period.** With correct clocks, a duplicate created before a base's cutoff
  but missing from every listing until that base was built — at least `KS_DELTA_GRACE_MS` later — is implied the same
  way. Ordinary listing delays are far shorter.

A send resumed after an interruption is not a third case: it is uploaded under its recorded name only within
`KS_RESUME_MAX_AGE_MS` of its creation, and otherwise resent with a fresh creation time (step 0 of "Sync Flow").

### Diagnosis

The providers' listings carry no reliable server-side creation time across all four providers, so the age has to
come from inside the file. `KS_RECEIVE_STALE_MARGIN_MS` (one day) absorbs ordinary clock differences and listing
delay; only a clock off by more than that reaches the cases above. A receive time in this device's future (its
clock set back since) is treated as stale, so a device's own clock jump never stops it from fetching the bases.

### Ruled out

- **The base's creation time instead of the delta's** — an active account rebuilds its base more often than
  weekly, and a dominated base is deleted, so no base would ever reach the grace period and no delta would ever
  be collected.
- **Listing every folded delta in `ks_covered`** (no vector implication) — closes the clone case, but the list
  grows with every delta ever written, which is what the vector exists to avoid.

### What a real fix would need

A creation time the server assigns, read from the listing of every provider (Dropbox's `server_modified`, Drive's
`createdTime`, OneDrive's `createdDateTime`, Nextcloud's `getlastmodified`), carried into `CloudFileEntry` and used
in place of `ks_meta.created_at` for both rules. That closes the clock case; the listing-lag case would also need
every provider's listing to show a file within a bounded time of its creation, which Drive and OneDrive do not
promise.

## Delta sync: a base naming one copy of a `(device, seq)` stops implying the other copies

**Triage**: `Accepted as spec`

**Status**: not fixed — no data is lost, and the extra work ends with the next fold. The simple way to close it
would weaken the last defense against the clock case above.

### Symptom

`BaseCoverage.covers()` does not let a base's `ks_vector` imply a `(device, seq)` whose name the base's `ks_covered`
lists for another copy. When a new base folds an input base that implies an old copy and also names a young copy of
the same `(device, seq)` (a cloned database's duplicate, kept by `TransportFiles.finalizeBase` until its grace
period ends), the new base no longer covers the old copy. While that old copy is still listed, a device joining
from the new base downloads it, and the next fold takes it as an input. That fold lists both copies by name (two
copies of one `(device, seq)` are always kept), after which both are covered and collected normally. The input base
that implied the old copy is likewise no longer dominated by the new base (`BaseCoverage.dominates()` refuses a base
that names a `(device, seq)` the other's vector implies), so it stays — and every fold downloads it as an input —
until the young name ages past the grace period and is pruned, or a later fold also names the old copy.

### Diagnosis

With correct clocks the rule is redundant: limiting the vector to deltas created before `vectorCutoff` already
keeps it from implying a copy it never folded. A duplicate written under a clock running days behind (the first
case of the entry above) looks old and passes that time limit; when the base names another copy of the same
`(device, seq)`, this rule is what still keeps the vector from implying it. The same holds with correct clocks for a
duplicate missing from every listing until after a base's cutoff (the second case of the entry above): when the base
names another copy of that `(device, seq)`, this rule keeps the vector from implying it.

### Ruled out

- **Dropping the rule** — removes the extra fetch and fold, but widens both holes of the entry above: the
  "duplicate written under a clock off by days" and the "listing lag lasting about the grace period".

### What a real fix would need

The same as the entry above: creation times the server assigns, read from every provider's listing in place of
`ks_meta.created_at`. Once the writer's clock no longer decides a delta's age, and every provider's listing shows a
file within a bounded time of its creation, the rule can be dropped safely.

## Delta sync: a base built under a clock running behind cannot dominate a newer input base

**Triage**: `Accepted as spec`

**Status**: not fixed — no data is lost, and it lasts only as long as the clock difference.

### Symptom

`BaseCoverage.dominates()` requires `createdAt >= other.createdAt`. A base folded on a device whose clock runs
behind therefore cannot dominate an input base created later by another device's clock. Both stay, so garbage
collection does not delete the input base, and every fold downloads it again as an input — until the slow clock
passes that base's creation time, or a device with a correct clock builds the next base.

### Diagnosis

`vectorCutoff` is `createdAt − KS_DELTA_GRACE_MS`. A base may replace another only if it implies every delta the
other implies, which needs a cutoff — so a creation time — at least as late.

### Ruled out

- **Giving a new base the latest creation time among its inputs** — an input base from a clock running ahead would
  pass its future time on to every later base, whose vectors would then imply deltas that are still young, widening
  the data-loss cases of the entry above.

### What a real fix would need

The same as the entry above: creation times the server assigns, used for bases too, so device clocks no longer
enter the domination rule. Alternatively, a cutoff per vector component, which changes the transport format and
the validation, folding, garbage-collection and domination rules.

## Delta sync: a row's search tokens are not replaced when its text changes

**Triage**: `Fixable with a redesign`

**Status**: partly fixed. The case that left an article unsearchable by its body on one device — the one
`SyncSimulationTest`'s seed 37 found — is closed by `ks_search_awaiting_body`. The underlying cause remains:
an indexed row's tokens are never replaced on a hot path, so one narrow case of the same failure is still
reachable (below). Fixing that needs a change to how `articles_fts` is maintained, outside the scope of the
pre-delta migration change that exposed it. No synced data is affected.

### Cause

`articles_fts` is an external-content FTS5 table. Removing a row's tokens takes an external-content `'delete'`
with exactly the values that were indexed, and those are not kept anywhere — a row whose text changed after it
was indexed (a refresh or a merge changing its body) no longer holds them. `indexMissing()` therefore only adds
rows that are not indexed yet and never revisits one that is. Normally that only leaves a row with its earlier
tokens until the daily rebuild ("FTS5 Handling" in [sync-architecture.md](sync-architecture.md)) — stale, but
still found by its earlier text.

It becomes a real failure when the text a row was indexed with is `''`. A light row (a read, star or deletion
change) can reach a device before the file carrying the article's body, since an eventually consistent listing
can show a later delta first. The merge then inserts the article with no body, it was indexed at once with its
title and `''`, and once the body arrived, the article could not be found by its body on that device until the
daily rebuild — while every other device found it. Seed 37 indexed exactly 12 articles that way, the 12 its
diverging device was missing; it surfaced only when the pre-delta migration's extra crash points changed the
simulation's random sequence.

### What is fixed

The merge records an article it inserts without a body in `ks_search_awaiting_body`, in the merge transaction,
and `indexMissing()` skips it while it still has no body; once a body arrives (a later merge, or this device's
own refresh) it is indexed like any new row. See "FTS5 Handling" in [sync-architecture.md](sync-architecture.md).
Tested by `SearchIndexAfterMergeTest`, and `SyncSimulationTest` converges again on seed 37.

### What remains

A delta cannot tell a light row from a feed item that genuinely has no body, so an article still waiting is
indexed by its title at the next daily rebuild (otherwise such an item could never be found by its title). If
the body arrives only after that rebuild — the file carrying it listed more than about a day after the light
row — the article is again indexed with `''` and unsearchable by its body until the following rebuild. The same
root also keeps the accepted staleness of a body changed by a refresh or a merge.

### What a real fix would need

A way to replace an indexed row's tokens when its text changes, on the hot path (`indexMissing()` re-indexing
the rows whose text it just recomputed, or that a refresh changed), without a full `'rebuild'`. Candidates,
to be chosen when this is taken up:

- **B1. A contentless FTS5 table with `contentless_delete=1`.** Deletes by rowid without the indexed values and
  stores no copy of the text. Keryx highlights matches in Kotlin and never reads FTS5 columns back, so nothing
  is lost. Needs SQLite 3.43 or later: desktop (sqlite-jdbc 3.53) and Android (bundled 3.49) have it; whether
  the system SQLite of iOS 17 / macOS 14 does was not checked, and if not, this option is out.
- **B2. Keep the indexed `title` / `search_text` in a device-local table**, so the exact `'delete'` is always
  possible. Works on every platform, at the cost of storing the plain text of every body twice.
- **B3. A regular (non-external-content) FTS5 table**, which keeps its own copy and deletes by rowid. About the
  same size cost as B2, with a larger migration.

Whichever is chosen, the live `articles_fts` must not be dropped during the switch, and `ks_search_awaiting_body`
becomes unnecessary once a body arriving later simply re-indexes the row.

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
"非表示" (Hide) for an instant before it switches to "表示" (Show). The final label is correct; only
the first painted frame carries the previous one. The in-app update entry behaves the same way while
a download is running — its label and greyed-out state are a beat behind on that first frame.

This is the residue of a *different*, already-fixed bug, where the label stayed stale **forever** on
GNOME (see the `ItemsPropertiesUpdated` paragraph in `app-architecture.md`). Do not confuse the two.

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

**Status**: half fixed — the stylesheet half is closed (the reader's document declares a
`style-src 'unsafe-inline'` CSP, so an external stylesheet a feed body reaches for is never
fetched). The script half is deliberately left open: script-based SNS embeds need it, and
`ArticleWebView`'s link interception exists precisely to keep those embeds working.

### Symptom

On Android, opening `https://alfalfalfa.com/articles/11110022.html` rendered correctly for one to
two seconds and then restyled itself: the document padding disappeared, the title turned brownish
red and moved up, the font shrank, headings grew a thick brown left bar, and a "続きを読む" link
became a blue-violet button. Desktop did not reproduce it.

### Diagnosis

`presentation/article/ArticleWebViewHtml.kt` (`:shared`) embeds the feed body raw beneath a `<base href>` at the
article's own origin, and the reader's WebView has JavaScript enabled (`composewebview`'s
`WebSettings.isJavaScriptEnabled` defaults to `true`; the app overrides only
`desktopWebSettings.dataDirectory`).

That article's `content:encoded` carries a script that appends `/css/smartphone.css` to
`document.head` when the user agent matches `/iPhone|iPod|Android.*Mobile|Windows Phone/i`, plus a
`<link rel="stylesheet">` for the same file inside `<noscript>`, another for
`https://blogroll.livedoor.net/css/default2.css`, and four ad `<script>` tags. On Android the user
agent matches, `<base>` resolves the path to `https://alfalfalfa.com/css/smartphone.css`, and the
sheet applies once fetched — later in the cascade than the reader's own `<style>`, so it wins.
Every symptom maps to a rule in that sheet:

| Symptom | Rule |
| --- | --- |
| padding gone, lines tighten | `html, body, h1, … {margin:0; padding:0}` / `body {line-height:1}` |
| font shrinks | the same reset's `font-size:100%`, cancelling `html {font-size:N%}` |
| title turns brownish red | `a:link {color:#a52a2a}` — same specificity as `.article-title a {color:inherit}`, declared later |
| brown left bar on headings | `div.daily_popular_title {border-left:12px solid #8D4225; color:#532E0C}` |
| "続きを読む" button | `.article_bodyfooter .readmore a {background:#444499; color:#fff}` |

Desktop is spared only because its user agent fails that script's test, so `smartphone.css` is
never injected there. The code path itself is shared `commonMain`.

### What was fixed

`articleDocument` now emits `<meta http-equiv="Content-Security-Policy" content="style-src
'unsafe-inline'">`. With no URL source named for `style-src`, no external stylesheet is fetched —
statically linked, `@import`ed, or appended by script alike — while `'unsafe-inline'` keeps the
app's own `<style>` block and the body's `style=""` attributes working. The reader's chrome rules
additionally carry `!important`, which hardens the declarations they actually list against a
lower-specificity override — hardening, not isolation (see "Article Reader" in
[app-architecture.md](app-architecture.md)).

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
synthesizes (`a.click()`, a cancelable dispatched `click`) is cancelled in the page itself. It is not
airtight, in two ways. `preventDefault` does nothing on a non-cancelable event, so a script
dispatching `new MouseEvent('click', {bubbles: true})` at a link still activates it. And the guard
finds the link through the event's `composedPath()` on `window`, treating any element with an `href`
or `xlink:href` attribute as one (so SVG and MathML anchors count, not only HTML's `<a>` and
`<area>`), so an anchor inside a *closed* shadow root (which `composedPath()` omits) or a
non-composed click dispatched inside a shadow root (which never reaches `window`) can also activate
the link. WebKit reports each of these as a user click — the page opens in the external browser
(http/https only) without anyone clicking. The Compose
readers (desktop, Android) keep their own link interception and do not have this rule. Apple's age
rating counts in-app browsing of arbitrary pages as "unrestricted web access" (16+), which this keeps
the SwiftUI app clear of.

A script's top-level navigation can also cost the *next* article its load. WebKit stops a document
load still in flight as soon as another top-level navigation starts, even one the gate then refuses,
and often reports nothing about the dropped load — so an article whose script keeps setting
`location` (measured: one doing so every millisecond lost the next article's load in 12 of 150 quick
switches) left itself on screen while the list showed the newly selected article. The SwiftUI
reader therefore tracks its own load until it commits and loads the document again when a
top-level navigation is refused or its load fails while it is still in flight, up to
`READER_DOCUMENT_RELOAD_LIMIT` times per document (`:shared`'s
`presentation/article/ReaderDocumentLoad.kt`; 0 of 150 after the change). The Compose readers, which
let such a navigation through rather than refusing it, lost loads the same way (4 of 150 on desktop)
and follow the same rule, checking a tag the document carries — see "A pushed document is pushed as
soon as the view is ready" in [app-architecture.md](app-architecture.md).

### What a real fix would need

Treating the body as untrusted markup rather than only containing its effects — stripping
`<script>`, `<link>`, `<style>`, `<base>`, `<meta>`, `<noscript>` and `on*` attributes with ksoup
and setting `isJavaScriptEnabled = false` (SNS embeds then degrade to the `<blockquote>` fallback
their own embed code ships), or isolating the body in an `<iframe sandbox srcdoc>` so it cannot
reach the reader's document at all.

For the shadow-DOM gap in the SwiftUI reader specifically, `WKNavigationAction` has no public way to
tell a user's click from a script's, so the fix is to record genuine user activation instead of
inferring it from the event path: the in-page script reports each trusted `click`/`pointerup`/key
event to the native side (a `WKScriptMessageHandler`), and `ReaderNavigationGate` opens a
`.mainFrameClick` externally only while such a report is fresh (about a second old) and unused. The
cost is that actions with no DOM click — iOS's long-press "Open Link", macOS's context-menu "Open
Link" — must be checked on a device so they are not cancelled too.

## Android: a preloaded neighbour article can delay the article on screen when both load the same script

**Triage**: `Should fix before release`

**Status**: not fixed — part of the cause is external (Chromium serializing requests for one URL),
and closing it needs the carousel's preloading to be coordinated across its pages, a redesign outside
the change that found it. Applies to the narrow-layout reader carousel on Android only
(`ArticleWebViewCarousel`, shown where touch is the primary input); desktop has no carousel, and the
iOS pager was not observed to do it.

### Symptom

On a slow network, an article whose feed body loads a parser-blocking `<script src>` shows its body
later than that script takes to arrive when a neighbour article the carousel is preloading loads the
**same script URL**. While it waits, the reader shows the article's header and the loading bar.

### Diagnosis

The carousel keeps a web view for each neighbour of the article on screen
(`HorizontalPager`'s `beyondViewportPageCount = 1` in `ArticleDetailPane.kt`), and each loads its
article's document while out of sight. Since the header is shown before the body
(`ReaderHeaderBeforeBody`, `:shared`), the page on screen pushes its full document only after its
header has painted, while an out-of-sight neighbour (`onScreen = false`) pushes its full document at
once — so a neighbour's requests tend to start about a second ahead of those of the page on screen.

Measured on an Android emulator against a local feed server whose script took 8 s and was sent with
`Cache-Control: no-store`:

- Several articles sharing `slow.js?d=8`: the article on screen showed its body after about 16 s in
  one run and about 26 s in another, and the server log recorded the requests for that URL completing
  one at a time, 8 s apart.
- Each article with its own URL (`slow.js?d=8&a=5`): the body showed after about 8 s, as the script's
  delay alone predicts.

That Chromium makes a second request for a URL wait on the first one in flight (its HTTP cache's
per-URL lock) is an inference from its known behaviour, not something observed inside Chromium. With
a script that can be cached — a shared embed script such as `https://platform.twitter.com/widgets.js`
usually is — the waiting request is then answered from the cache, so the delay is at most the rest of
the neighbour's own download. It roughly doubles only when the script may not be cached.

### Ruled out

- **`verifyReaderDocument` reloading the document.** With temporary logging in its loop, the full
  document's marker was confirmed on the first probe and no reload was recorded.

### What a real fix would need

Hold a neighbour's full document until the page on screen has pushed its own: the carousel shares,
across its pages, whether the page on screen has started its full document, and a neighbour waits for
that — bounded (for example by `READER_HEADER_PAINT_TIMEOUT_MS`), since the page on screen may push no
full document at all (a placeholder, an article without a body). The cost is that a neighbour swiped to
right after an article is opened shows a little later.

## Linux on arm64: the article reader has no native web-view binary, and the window freezes

**Triage**: `Fixable with a redesign`

**Status**: worked around, not fixed — the reader falls back to a Compose-drawn simplified view on
any platform/architecture pair the web-view library ships no binary for
(`platform/NativeWebViewSupport.kt` + `ui/article/ArticleContentView.kt`). The real fix is a
backend that has an arm64 Linux binary, which is a much larger change (see below). **Linux arm64 is
now a supported, released target** (`build.md`'s "Release (CD)" lists it alongside x86_64, and CI
publishes `-linux-arm64.{zip,deb,rpm,snap}` artifacts) — so this workaround is no longer only about
a development machine; every Linux arm64 user gets the simplified reader in the shipped build, not
just whoever happens to build from source.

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

The upstream library has moved to `dev.nucleusframework:composewebview`, and its current release
**does** bundle `nucleus/native/linux-aarch64/libcompose_webview_linux.so`. Adopting it is not a
version bump: the Wry desktop backend is gone, and its README states that the desktop web view now
requires the Nucleus Tao backend — *"Desktop is Tao-only … Swing/Compose Desktop without Tao will
not host the WebView"*, with the app's entry point becoming
`nucleusApplication(backend = NucleusBackend.Tao)`. That replaces Compose Desktop's own
`application`/`Window`, which `main.kt` builds the SNI tray, the AWT menu bar, `WindowChrome`,
`FilePicker` and the macOS `Desktop` handlers on top of. Worth doing only as its own project —
Linux arm64 being a released target now (see "Status" above) makes the simplified reader's UX gap
more visible, but doesn't by itself justify replacing the app's entry point.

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

## macOS: dropping a folder between folders crashed inside SwiftUI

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
sidebar row moved 27 pt and 17–18 pt. It was smaller on iOS 26, which is likely why it was first
noticed on iOS 17.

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
- **Rebuilding the list or a scroll made just before** (the `List`'s rebuild on window attachment and
  on return from the sidebar, and its held scrolls, since removed with the `List`), and the return
  flash. The jump happened just as often long after any of them.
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
  hosted as the preview. SwiftUI's `.contextMenu` cannot be told where to point its highlight; while
  the list was a SwiftUI `List`, the workaround had to find the `List`'s own cell by walking up the view
  tree. macOS keeps SwiftUI's `.contextMenu`.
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
2. Swipe a row slowly, starting the move about half a second after touching it. Or record it with
   `xcrun simctl io <device> recordVideo` and step through the frames.
3. If the row follows the finger from the start, with no part of its leading edge cut away first, the
   defect is fixed for that version.

Once it is fixed on every supported iOS version, remove the workaround and delete this entry.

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
Seen on the iOS 27.0 simulator; not reproduced on iOS 17.0.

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

## Cloud sync: a retired generation can be made current again

**Triage**: `Expires over time`

**Status**: mostly closed — with the pointer gone, a sync of this build never points at a generation that already has
files but leaves it, marked, for a new one ("Never pointed at again" under "Stale Generations and Archives" in
[sync-architecture.md](sync-architecture.md)), and it replaces a generation the pointer names once its listing shows
that generation's retirement marker ("Self-repair" in the same section). One case remains: a device still running a
build older than the markers re-creates a deleted pointer and no device of this build has since made a sync that may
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
waits; a manual sync always repairs — "Network Gate" in [sync-architecture.md](sync-architecture.md)) lists the
generation's marker, which is never deleted, and replaces the generation as a reset does; every device, the earlier
build's included, then rejoins the new generation with a full send, and that data comes back. The state lasts until a
device running this build makes such a sync after the pointer was re-created — for example while every device syncing
to the folder runs an earlier build, or while those of this build sync only automatically on a metered network.

### Why it is not closed

The earlier build's device does not check, and no provider lets the cloud refuse its pointer write; the repair needs a
device of this build to make a sync that may transfer in bulk and to see the marker.

It needs a pointer deleted from outside the app, and can then happen at the device's next sync. It loses data only
once the generation's files are gone, which also needs the device to have stayed on the old generation for 30 days.

### What a real fix would need

Updating that device.

## Cloud sync: an earlier build rejoins a created pointer's generation without receiving from its own

**Triage**: `Expires over time`

**Status**: open only for devices running a build older than the pointer's `"created"` field (for a reset's or
self-repair's pointer, its `"replaced"` field); it closes once every
device syncing to the folder is updated, and such a build cannot be changed after the fact.

### Symptom

When the pointer is removed from outside the app, a device of this build that finds no pointer replaces the generation
it is in and creates a pointer carrying `"created":true` ("Cloud File Structure" and "Never pointed at again" under
"Stale Generations and Archives" in [sync-architecture.md](sync-architecture.md)). A device of this build in another
generation — one a reset made, which the replacing device missed while offline — receives from its own generation
before rejoining the new one, so a change only a device that has since stopped syncing sent there reaches the new
generation. A device running an earlier build ignores the field (as it ignores every unknown field) and rejoins without
receiving; it ignores a reset's or self-repair's `"replaced"` the same way, so it also rejoins without receiving when
that names a generation other than its own. If it is the only device left in that generation, such a change stays only in that generation's files, which
are deleted 30 days after the generation is marked.

### Why it is not closed

The earlier build's behavior cannot be changed, and keeping it from reading the pointer at all (a new pointer format)
would stop it syncing altogether. It needs a pointer removed from outside the app, a reset the replacing device missed,
and a device that stopped syncing after sending into the reset's generation that no device of this build received
from.

### What a real fix would need

Updating that device.

## Delta sync: a delta reaching a left generation after its grace period is not carried over

**Triage**: `Fixable with a redesign`

**Status**: open. It needs a delta that reaches a generation no pointer names, or first shows in its listing, only
once that generation's files may be deleted — 30 days after its newest marker and the pointer — sent by a device that
never syncs again afterwards; or a file of a newer transport schema that reaches such a generation in time, while every
device still receiving from it is an older build that cannot merge it and is updated only after a device that does not
receive from it has deleted the generation's files; or a file of such a generation that a device's listing showed and
that device has not merged — awaiting an update, or any other — whose every copy that device recorded is deleted on
Google Drive, while no listing or lookup by name of that device shows the copy that remains until the generation's files
may go; or a file of the generation a device is in that its departure copies (`ks_departure_copies`) do not hold — a file
of a generation it never left, or one new to a generation it rejoined — whose remaining copy only an ordinary receive
listed or reached by name, left unmerged (its download failed), while the receive before leaving that generation sees
only a copy deleted since, or none, and its lookup by name lags.

### Symptom

A device that leaves its generation ("Never pointed at again" under "Stale Generations and Archives" in
[sync-architecture.md](sync-architecture.md)) goes on receiving from it in later syncs ("Receiving afterwards"), so a
delta its leaving listing did not show, or one uploaded later, still reaches the current generation through its outbox.
That receive ends in a sync in which the generation's files may be deleted, and from then on any device's stale-file
deletion removes them. A delta that only reaches that generation afterwards (a device offline the whole time, which
sends its last delta into the generation it still believes current and then stops syncing) — or that a listing first
shows only then — is deleted unmerged with the rest, or left in the generation's files without any device receiving
it.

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
copies name, for a file they hold), the copy such a receive's download got, a copy a lookup by name finds —
and on Google Drive one name can have several copies: a resend whose name lookup lags creates a second one, and Drive's
create race then keeps one of them and deletes the other. If every copy the device recorded is deleted and no listing
or lookup by name of that device shows the copy that remains before the generation's files may go, the file counts as
gone, the record ends, and the remaining copy is deleted with the rest of the generation's files — the case above of a
file a listing first shows only then.

The ordinary receive of the current generation records no copy of a file the departure copies do not hold: a file of a
generation the device never left, or one new to a generation it rejoined (the join moved there only what the
trailing-receive record held). If such a file's copy B is listed (or reached by name) by an ordinary receive whose
download of it fails, the file stays unmerged with nothing recorded of B. Should the device then leave the generation
(its own replaced without a reset, or a self-repair of the rejoined one) while its listing shows only a copy deleted
since, or none, and its lookup by name lags, the receive before leaving takes the file as gone and records it as seen,
and B is deleted with the generation's files.

### Why it is not closed

Keeping the receive going for longer only moves the boundary: a device's deletion cannot know whether a device that
has not synced for 30 days will still send, and no device keeps a left generation's files from another device's
deletion. Nor can a device learn of a copy that neither its listing nor a lookup by name shows, and Google Drive offers
no other way to find it; a copy a download's fallback by name found, or a failed download's lookup by name found, that
the device could not record — the app stopped, or the write failed, between the lookup's answer and the write, which
comes before the copy's contents are requested (a fallback's) or before the failure is returned (a failed download's) —
counts as one the device never learned of. Closing it needs the devices to agree when a left generation's files may go.
Recording the copies of every unmerged file of the current generation in every ordinary receive, for the case of a file
the departure copies do not hold, is a change to the sync algorithm and to persisted state, with a write in every sync
that lists unmerged files; it was left out of the fix that records the copies of the files they do hold.

### What a real fix would need

Coordinating stale-generation deletion across devices — for example each device recording in the cloud which left
generations it has finished receiving from, and a generation's files going only once every device that was in it has
recorded so (with a rule for devices that never sync again) — or a device that finds its generation gone rejoining
with its unsent changes through a full send rather than sending into it. Persisting an "unresolved" mark for a file
before its lookup by name does not close the copy that could not be recorded: the mark carries no revision, so it can
never tell the file gone (it stays even if the app stops after the lookup answered "none" and before the mark is
cleared), which only turns a possible loss into a hold that never ends, and ending it would need a redesign of how the
receive before leaving and the receive afterwards end. For a file the departure copies do not hold: every ordinary
receive recording, before any download, every listing entry of each listed file of the current generation not in
`sync_applied` — and the copies its downloads reach by name or a failed download's lookup by name finds — in a persisted
record the receive before leaving reads, pruned as files merge.
