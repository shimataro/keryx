---
name: perf-tune
description: Measurement-driven performance work on the Keryx source — reduce total work (CPU / SQL / IO / allocation), improve perceived speed (show what's ready, report progress, optimistic display), and fix concurrency/scheduling — while never weakening security, data integrity, or observable behavior. After a one-time gate approval (bulk for Green/Yellow, individual for each Red), each approved item is measured, verified, and committed independently (one commit per item) with no further per-item confirmation. Invoke explicitly with /perf-tune (optionally /perf-tune <path>), or when asked to "make it faster", "optimize performance", "speed up startup", "reduce memory", or "the app feels slow".
model: opus
effort: medium
context: fork
---

# Perf Tune

> This skill involves **high-accuracy judgments** — interpreting measurements, and
> deciding whether a change trades away durability, security, or observable behavior.
> It runs in a forked subagent context, whose frontmatter pins `model: opus` at `effort: medium`
> for the fork phase — the baseline, the measurements, the candidate inventory and the mandatory
> review gate. The approved items are applied in the main conversation on the session's model,
> which this frontmatter does not pin: each item's change is delegated to the opus-pinned
> `implementer` agent and its tests to the opus-pinned `test-writer` agent, and the Step 3 and
> Step 8 reviews dispatch the `review-*` agents, each pinned by its own frontmatter. Each item's
> re-measurement — measuring and judging whether the improvement is real — is delegated to
> `implementer` too, and so is the Step 7 doc fix that rides along with an item. Verification,
> reverts and commit decisions stay in the main conversation.
>
> **Two-phase workflow.** `context: fork` removes `AskUserQuestion`, `EnterPlanMode` and
> `ExitPlanMode` from this subagent, so the fork phase runs **Steps 1–3** only: it establishes a
> green baseline, measures, inventories candidates, tiers them, runs the mandatory Yellow/Red
> review gate and returns a tiered candidate list plus an application plan as one report. **The
> Step 4 approval gate and Steps 5–8 (apply, test, docs, constraint review) run in the main
> conversation** after it receives the report, following the hand-off instructions at the end of
> the fork's output.

> **Default scope is a starting point.** When `/perf-tune` is invoked without a path argument, the
> fork phase sweeps the default scope listed below. That sweep is a proposal. If the main
> conversation has already agreed on a target that maps to a path, it is passed as the skill
> argument so the fork phase inventories exactly that path. A target that maps to no path (e.g.
> startup speed, how one screen feels) cannot narrow the fork's sweep, so the main conversation
> applies it at the Step 4 gate instead: candidates outside the agreed target are marked as such
> and left out of the approval by default. An agreed target is never silently widened back to the
> default.

> **Does not work in Plan Mode.** It runs builds and measurements, edits code and commits. Leave
> Plan Mode first (Shift+Tab), then run it. If Plan Mode is active when this skill starts, do
> nothing: say that it needs Plan Mode off, and stop. The forked run inherits Plan Mode, so it
> makes this check itself.

Make Keryx faster **without ever trading away durability, security, or observable
behavior**. Every change must be justified by a measurement taken before it, and
confirmed by the same measurement after it. This is the deliberate optimization
task that the `refactor` skill explicitly defers to (see its "Performance
opportunities (report-only, not applied)" hand-off) — so a `/refactor` report is
a good starting inventory, but never a substitute for measuring.

Work in small, independently-revertible steps: baseline → measure → propose →
gate → apply one at a time → re-measure. The existing test suite is the oracle
for behavior and must stay green throughout. After the Step 4 gate approval,
each approved item is applied, re-measured, verified, and **committed
independently — one commit per item** — with no further per-item approval,
per `.claude/etc/per-item-commit.md`, rather than
left for the user to commit.

## Scope

- Argument (`$ARGUMENTS`) is an optional path to narrow the sweep (e.g.
  `/perf-tune domain/`, `/perf-tune composeApp/src/commonMain/kotlin/.../ui/home`).
- **Default (no argument):** `shared/src/commonMain/kotlin`, `shared/src/desktopMain/kotlin`,
  `shared/src/commonMain/sqldelight`, `composeApp/src/commonMain/kotlin`, and
  `composeApp/src/desktopMain/kotlin`
  — unlike `refactor`, `.sq` files **are** in scope; they are where most of the
  hot paths live.
- **Always excluded:** `build/` and generated code (SQLDelight, Compose
  Resources, `BuildConfig`) — regenerated, never hand-edited.
- Test code may be read as a measurement aid and extended, but **no existing
  assertion may be deleted or loosened**.

## Three axes

Fix what "faster" means before touching anything. Each axis has its own valid
measurement method (see Step 2); one candidate can span several axes.

1. **Reduce total work** — do less CPU, SQL, IO, or allocation.
2. **Improve perceived speed** — same total time, shorter wait *experience*:
   render what is ready, report progress, show results incrementally, update
   optimistically.
3. **Concurrency & scheduling** — stop blocking the UI thread and the DB write
   lock, overlap sequential IO, move blocking work to the right dispatcher.
   This axis also covers **auditing for concurrency hazards** — a shared
   mutable resource touched from more than one dispatcher/coroutine without the
   serialization the surrounding code assumes. Finding one is a correctness
   risk, not a speed one, so it is tiered and gated like any other candidate
   (see "Concurrency hazard audit" under Optimization targets and the Step 2 measurement note below).

Always label which axis a change belongs to. An axis-2 change is **not** a
speed-up and must never be reported as one.

## Non-negotiable invariants

Hard stops. See `.claude/CLAUDE.md` "Critical constraints" #1–#10 and `docs/*.md`.
Each entry says *why* it breaks — a bare prohibition list does not survive
contact with a tempting optimization.

### Data integrity

- **Never trade durability for speed.** No `synchronous=OFF|NORMAL`, no
  `journal_mode=MEMORY|OFF`. A crash-corrupted local DB is not a local problem:
  its rows ride the next delta or full send up to the cloud and propagate to
  every device.
- Do not turn off `PRAGMA foreign_keys=ON`, and do not lower `busy_timeout=5000`
  (both set in `DatabaseDriverFactory.desktop.kt`). A lower busy timeout turns a
  concurrent search into `SQLITE_BUSY` — which the repository absorbs as *zero
  hits*, so the user silently sees an empty result set rather than an error.
- `MergeSql` statement semantics, the `MergeSql.all` application order, and the
  last-write-wins timestamp meaning are fixed (#5, `docs/sync-architecture.md`).
- **FTS rules** (#1): never add `articles_fts` to a `.sq` file, never DROP the
  live index, never swap `FtsManager.indexMissing()` for a full `'rebuild'` on a
  hot path. "`indexMissing` is slow, let's just rebuild" is the exact move this
  rule exists to forbid — `'rebuild'` is O(all indexed text).
- The merge stays on `DatabaseMerger`'s dedicated JDBC connection (#2).
- **Do not loosen transaction boundaries for speed.** The `db.transaction {}` in
  `upsertParsed` / `markArticlesAsRead` / `moveFeed` exists to prevent partial
  application. Allowed directions: fewer statements *inside* a transaction, and
  moving *CPU work out of* a transaction. Forbidden direction: splitting one
  transaction into several.
- **No cache layer that can miss a write.** A dropped read/starred update is not
  just a stale pixel: `read_at` / `starred_at` last-write-wins propagates the
  wrong value to every other device on the next sync.
- **Optimistic UI must always be paired with the corresponding persisted write.**
  This is the central risk of axis 2. Existing `selectArticle` / `toggleRead` /
  `toggleStar` update UI state first *and* always dispatch
  the write on `dbWriteDispatcher`. Any new optimistic display must keep that
  shape and must not swallow write failures. Display without persistence means
  the next sync reverts to the other device's value — the user sees an article
  they marked read come back unread.
- Do not change soft-delete / tombstone semantics (`deleted_at` /
  `deleted_updated_at` / `deleted_cached_at`), and never drop or simplify the
  visibility predicate of a UI/list/count/search query to save a term. It is one
  shared predicate — `articleVisibleSql` / `isVisible` in
  `data/local/ArticleVisibility.kt`, spelled out in `articles.sq` — and a bare
  `deleted_at IS NULL` is **not** equivalent: it hides a starred article another
  device's cleanup deleted, and one seen in its feed after that cleanup.
- **Schema changes carry a sync-compatibility cost (mandatory Red-tier
  disclosure).** Even adding a single index means a new `.sqm` numbered with the
  current version, which bumps `user_version` (highest `.sqm` number + 1 — read it
  from the directory, never from a doc). Read `docs/sync-architecture.md`
  "Schema Version" first, then state in the report:
  1. **what an older build does** — it cannot open the migrated local database
     (`DATABASE_TOO_NEW`), and, when the change adds or alters a **synced column**,
     the transport schema version rises too, so older devices stop syncing with
     `SchemaVersionException` until they update; and
  2. **what is registered in the same change** — the new version in
     `MergeSchema.EXPECTED_TABLES` (from which `EXPECTED_SCHEMAS` derives; an
     unregistered version leaves `DatabaseMerger.validateSchema` undetermined, so
     the merge fails as transient), and for a synced column also `TransportSchema`
     and the capture triggers' column lists.

  Never add an index without stating both points in the report.

### Security

- HTTPS only. Never relax TLS or certificate validation for latency.
- Do not remove the `MAX_REDIRECTS=5` loop guard, nor the
  `followRedirects = false` / `expectSuccess = false` client config in
  `di/HttpClientFactory.kt` — `FeedFetcher`'s redirect classification (301/308
  vs 302/303/307 vs 410) depends on receiving those responses itself.
- Never skip OAuth PKCE or `state` verification to shave a round trip.
- Do not widen token-storage permissions or cache lifetimes (Keychain, or the
  `0600` `.{CloudStorageType.id}_tokens.json` fallback).
- **No string-concatenated SQL for speed.** Keep placeholders and binders
  (injection). `FtsSearch`'s per-term quoting/escaping is both MATCH-syntax
  protection and input neutralization — do not "simplify" it.
- `HtmlText.toPlainText` and `escapeHtml` are **sanitization paths**, not just
  formatting. Do not replace them with regex stripping to save a parse.
- Measurement instrumentation must never log article bodies, tokens, or URLs
  carrying credentials (`main.kt` already carries a "do not log the URI itself"
  comment on the OAuth callback). Do not add an external profiler or telemetry
  service — `docs/external-spec.md` §10 promises no data leaves the device.

### Behavior parity

- List ordering, search relevance order (`articles_fts.rank`), unread counts, and
  highlight markup must stay byte-identical. The test suite is the oracle.
- **Do not break an existing deliberate perceived-speed trade by looking at only
  one side of it.** `SharingStarted.Eagerly` plus the `HomeViewModel` pre-warm in
  `main.kt` deliberately delays the window in exchange for not flashing empty
  lists; the `searching` StateFlow deliberately holds rather than showing "no
  results" mid-keystroke. Both have their reasoning in code comments. Proposing
  the opposite trade is legitimate — but present **both sides** and get approval.
- New user-visible strings (e.g. a progress label) go through Compose Resources
  (#3). `expect`/`actual` boundaries (#4) and the layered architecture (#6) are
  unchanged.
- When a change touches `ui/`, read the **`ui-guidelines` skill** first.

## Risk tiers

Tier every candidate; the tier decides the gate.

| Tier | What it covers | Gate |
| --- | --- | --- |
| **Green** | Local, behavior-preserving, integrity-irrelevant (narrowing a projection, hoisting a loop invariant, moving CPU work out of a transaction) | Covered by the single Step 4 approval |
| **Yellow** | Semantics must be *proven* equal (batching an N+1, changing concurrency, changing dispatchers, reworking Flow operators, adding a progress indicator) | Step 4 approval **plus** a test and a measurement |
| **Red** | PRAGMA / `.sq` schema / migrations / merge / FTS / sync / OAuth paths / any **new** optimistic display / a **latent concurrency hazard** found by the concurrency hazard audit (a serialization-boundary bypass, Red even when no speed win is claimed — distinct from the Yellow row's *deliberate* concurrency/dispatcher change) | **Individually approved, one at a time**, with the integrity and sync-compatibility impact spelled out first |

## Optimization targets

Where to look, by axis. These are **candidates, not verified hot spots and not a
mandate**: the code moves faster than this list. Confirm that each still holds in the
current source before proposing it, drop the ones already done, and only act on what
you actually measured. Refer to a target by its name, never by its number.

### Axis 1 — reduce total work

1. **Per-article HTML DOM parse.** `HtmlText.toPlainText` runs a full
   `Ksoup.parse` per fetched article in `ArticleRepository.prepareRows`. That is
   already outside the write transaction (one rare path in
   `FeedRepository.subscribeFeedTracked` prepares again inside it, on purpose), so
   what is left is the CPU cost itself. `ArticleWebViewHtml.extractLinks` runs
   another full parse per rendered article.
2. **Whole-list recomputation.** The article list applies pins and the mode filter
   over *every* row on each emission (`presentation/home/PinnedArticles.kt`; it
   keeps the row instances and sorts only when a pinned row has to be added back).
   Same family: the linear scans in `groupFeedsByFolder` / `FeedListModel.kt`, and
   the per-character `AnnotatedString` build in `markedToAnnotatedString` for every
   search row.
3. **Unbounded query.** `articles.sq`'s `watchAll` has no `LIMIT`, so every visible
   article becomes a row in memory. The projection is already narrow (no body or
   `search_text`): do not re-propose that part.
4. **Expensive statements.** `FtsManager`'s `TO_INDEX` condition, with its `NOT IN`
   subqueries over `articles_fts_docsize` and `ks_search_pending`;
   `softDeleteExpired`'s window function over the visible articles.
5. **Index design.** `idx_articles_is_read` is low-cardinality. The unread counts
   (`watchUnreadCountsByFeed` and friends: `is_read = 0`, the visibility predicate,
   `GROUP BY feed_id`) are a composite- or partial-index candidate — **Red**, with
   the schema-compatibility cost above.
6. **Memory.** Cloud transfers stream between files (`CloudStorage.download` /
   `upload` take paths, not bytes) — keep it that way: reading a sync file
   into a `ByteArray` is a spike of its whole size (a pre-delta one: of the whole DB).
7. **PRAGMA / connection settings.** WAL is unused; `cache_size` / `mmap_size` are
   untuned — **Red**. WAL introduces `-wal` / `-shm` side files, so it must not be
   adopted without verifying the interaction with `DatabaseMerger`'s and
   `DeltaExporter`'s separate connections.
8. **Sync payload.** A delta carries only the rows changed locally, and a full
   send leaves out rows identical to the base just merged; tombstones are carried
   forever. Physical tombstone GC is documented as future work — do not implement it on
   your own judgment (#5).

### Axis 2 — perceived speed

Understand the perceived-speed work that already exists before proposing more:
optimistic read/star updates, `SharingStarted.Eagerly` + the `HomeViewModel`
pre-warm, the `searching` hold, the favicon letter-avatar fallback, the per-feed
refresh spinner (`FeedRepository.refreshingFeedIds`), the sync progress readout, and
the reader showing an article's header before its body. Remaining headroom:

9. **Progress granularity.** Each feed's row already shows a spinner until its own
   articles land, but nothing says how far the refresh as a whole is: `ActivityCenter`
   carries only counters of running operations. An "M of N" readout improves the wait
   experience at **zero** change to total time — the model axis-2 change. It has to
   fit `docs/external-spec.md` §9 "Refresh feedback".
10. **Time to first window.** Opening the database and the `HomeViewModel`
    pre-warm both run synchronously in `main.kt` *before* `application {}`,
    delaying the window itself. Showing the window first with a skeleton is the
    opposite trade — legitimate to propose, but the pre-warm is a deliberate
    choice against empty-list flashing, so present both sides and get approval.
11. **Incremental rendering.** Paginating the article list (the same change as
    "Unbounded query", but justified as "first screenful sooner").

### Axis 3 — concurrency & scheduling

12. **Sequential IO.** `FeedRepository.refreshAll` fetches feed data concurrently
    (bounded semaphore) but applies DB writes serially — **DB writes must stay
    serialized** — the JVM driver keeps several connections, so
    concurrent writes contend for the write lock and can hit `SQLITE_BUSY`.
13. **Dispatchers.** Blocking JDBC and file IO mostly run on `Dispatchers.Default`
    (bounded by CPU count). The one exception is `DesktopUpdateInstaller.install`,
    which uses `runInterruptible(Dispatchers.IO)` because it blocks for minutes. But
    `HomeViewModel.dbWriteDispatcher` and `SettingsRepository.writeDispatcher` are
    single-threaded **on purpose, for serialization** — never widen those.
14. **Lock hold time.** Look for CPU work, file IO or avoidable reads inside a
    write transaction.
15. **Concurrency hazard audit — Red.** Look for a new code path that bypasses a
    serialization boundary — `HomeViewModel.dbWriteDispatcher` (serializes the
    article read/star and feed-list **DB** writes) or
    `SettingsRepository.writeDispatcher` (through `writeScope`, serializes both the
    `global_settings` writes of `setGlobal` and the coalesced
    `local_settings.json` **file** write) — or a `Flow` that assumes a
    single collector (e.g. `SharingStarted` replay/state semantics) being
    collected from more than one place. A latent
    race is a correctness risk regardless of whether it has caused a visible
    bug yet, so treat any finding as **Red tier** — gate it individually even
    when no speed win is claimed.

> `SettingsRepository`'s `local_settings.json` write is **already** coalesced
> (`DROP_OLDEST`) and serialized on a single thread. Do not re-propose work that
> is already done.

## Steps

### Step 1 — Establish a green baseline (fork)

First, if Plan Mode is active, return one line saying this skill needs Plan Mode off, and stop.

Check `git status --porcelain` before anything else: if it prints anything,
warn and stop — proceeding would
contaminate the baseline below and risk an unrelated file getting swept into
(or clobbered by a revert during) a later item's commit. Right after that check,
**before running anything**, note the current commit (`git rev-parse HEAD`) and the
current branch (`git branch --show-current`). Then run the build —
or invoke the **`build` skill**:

```bash
./gradlew build
```

This is the same command Step 5 verifies each item with: it compiles every source set,
the Android ones included, and runs the desktop tests, so a failure that predates the run —
an Android compile error included — stops it here as a red baseline instead of reverting
every item.
Record the baseline **from this run itself**: both the passing count and the set
of test identities (class + method) from the `desktopTest` reports of **both** modules —
`shared/build/test-results/desktopTest/*.xml` and
`composeApp/build/test-results/desktopTest/*.xml` (or the HTML reports under each
module's `build/reports/tests/desktopTest/`). Do not take a count from any doc.
If the baseline is **red** — a failing test or a build error — stop and report; never
optimize on top of a failing build.

Once the build has finished, re-check: `git status --porcelain` must still print
nothing, and `git rev-parse HEAD` and `git branch --show-current` must still equal
what was noted before the run. If any differs, the baseline does not belong to one
commit — stop and report it as not established. Otherwise record the noted commit
as `BASE_SHA` — Step 8 needs it to review the accumulated per-item commits, since
by then the working tree itself will be clean — and the noted branch as
`BASE_BRANCH`. `BASE_BRANCH` is the **run's branch** of
`.claude/etc/per-item-commit.md` §1 (the branch the run starts on): §4 step 2 checks
it before each commit until §4 step 3's `/feature-branch` (run only when
`BASE_BRANCH` is `v*`) creates a branch, and that created feature branch alone from
then on. Step 2 measures
on this same commit and re-checks it once more at its end.

### Step 2 — Measure (never guess) (fork)

Each axis has its own method.

- **Axis 1, SQL — `EXPLAIN QUERY PLAN` first, then time it.** Run it against a
  copy of the DB (or a throwaway seeded one) in the scratch directory with
  `sqlite3` (present at `/usr/bin/sqlite3` on macOS), and record whether the plan
  shows `SCAN`, `SEARCH ... USING INDEX`, or `USE TEMP B-TREE`. The plan is
  deterministic and noise-free — a good **diagnostic signal** — but it is a
  *strategy*, not a *cost*: a flip to `USING INDEX` does not by itself prove less
  execution time, CPU, or work, and an added index amplifies every write on the
  `articles` insert / feed-refresh hot path, so a read-side plan win can regress
  the write side. **Pair the plan diff with a repeatable query-execution
  measurement** — the same seeded workload timed before and after with the same
  sampling discipline as the CPU/memory axis below (warm-up, several samples,
  median plus spread) — before proposing an SQL candidate. Where the CLI is
  unavailable, use a throwaway JDBC connection.
- **Axis 1, CPU / memory** — run the **same seeded workload** (disposable code
  under the scratch directory) before and after, with warm-up and enough repeated
  samples to report a **median plus spread**; a single timing lets JIT / GC /
  scheduler noise pass the gate. When the claimed win is memory or allocation
  rather than speed, measure that resource directly and say which measure you used
  and its limits — elapsed time does not show it. Never add a profiler dependency
  or a telemetry service (see the security invariant above). **Call counts are candidate evidence only** (e.g. how
  many `Ksoup.parse` calls N articles cost): reading the code establishes how often
  something runs, never whether CPU, memory, or allocation cost improved, so a count
  ranks a candidate in Step 3 but is never the before/after evidence. For work moved
  *out of* a transaction, the count is identical on both sides — measure it as
  lock hold time (axis 3 below).
- **Axis 2, perceived speed** — measure **milestone timestamps**, not total
  duration: window shown, first non-empty list paint, first moment the UI accepts
  input. Add temporary timestamps via the existing `core/Log` and read them from a
  manual launch. Report as "time until the user first sees something", never as
  "N seconds faster".
- **Axis 3** — total elapsed time before/after the serial→parallel switch, plus
  confirmation (via a test) that DB writes remained serialized. For moving CPU work
  out of a transaction ("Lock hold time"), the measurement is **transaction / lock hold duration**
  before and after — not total elapsed time, which barely moves, and not a call
  count, which does not move at all.
- **Concurrency hazard candidates** — there is nothing to time: the
  "measurement" is a **regression test that deterministically exercises the
  concurrent path**, fails before the fix (reproduces the race under a test
  dispatcher / controlled interleaving) and passes after. A candidate without
  a reproducing test is not proposed as fixed, only as a Red-tier finding for
  approval.

**Measurement code is never committed** — do not grow permanent instrumentation
hooks in production code. Inserting, tagging, removing, and checking for leftover
measurement code follows `.claude/etc/temporary-instrumentation.md` §3. Every candidate must carry axis-appropriate before/after
evidence — a timed before/after, milestone timestamps, or (for a concurrency
hazard, where there is nothing to time) a deterministic controlled-interleaving
regression test that fails before the fix and passes after; an `EXPLAIN` diff may
support an SQL candidate but must be paired with a repeatable query-execution
measurement. A candidate without one is not proposed.

**Tests the item keeps are not measurement code.** A concurrency hazard's reproducing regression
test, and an axis-3 test confirming DB writes stay serialized, are the item's
permanent tests (CLAUDE.md constraint #7) — the keep decision
`.claude/etc/temporary-instrumentation.md` §2 leaves to the caller. The copy run
here in Step 2 is removed like any other probe; Step 5 adds the test back as part
of the change, without the `TEMP-INSTRUMENTATION` marker, keeps it through Step
5's measurement cleanup, and commits it with the item.

**When the measurements are done** and every probe is removed, repeat Step 1's
re-check against `BASE_SHA` and `BASE_BRANCH`: a clean `git status --porcelain`,
the same branch, the same HEAD. If any differs, the measurements do not rest on
`BASE_SHA` — stop and report the baseline as not established. These figures are
the proposal and ranking evidence for Steps 3–4, taken at `BASE_SHA`; Step 5
re-baselines each item immediately before its change, because earlier items'
commits can shift what the same measurement observes.

### Step 3 — Inventory, tier, and gate the candidates (fork)

Label each candidate with its axis and its Green/Yellow/Red tier, then prioritize
by benefit ÷ risk. Every Red carries its integrity and sync-compatibility impact.
Every axis-2 candidate states **both sides of the trade**.

**Mandatory gate for Yellow/Red candidates.** If the tiered list contains any Yellow
or Red item, first write the plan file (see "Fork-phase report" below) — at least the
sections of the Yellow/Red candidates — so their proposed changes exist. Then launch
**`review-architecture`**, **`review-data-integrity`**, **`review-sync-merge`**,
**`review-concurrency`**, **`review-security`**, and **`review-state-consistency`** in
one message, in parallel — or, when the user's or local instructions (`CLAUDE.local.md`) cap how
many agents may run at once, in groups of that size, starting the next as one finishes; never
conclude before all six have returned. Pass each Yellow/Red candidate's proposed change — its
location, and its **Files to modify** and **Changes** as the plan file states them — as
the review target, and tell each specialist that these proposed changes stand in for the
"changed files" of `.claude/etc/review/common.md` §2: it judges applicability and
findings against them and the code they would touch, not against the working-tree diff,
which is empty at this point (Step 2's re-check). This must complete before the report
is returned. It is not optional, unlike a Green-only list: Green is integrity-irrelevant
by this file's own tier definition (see "Risk tiers" above), so a candidate set with no
Yellow/Red item skips this gate entirely. Do **not** call `review-performance` — you are the
performance analysis; what you need from review is whether the ground you are about
to touch is load-bearing. `review-state-consistency` is on the list because
narrowing a query, memoizing a derived list, or changing a flow's sharing strategy
can silently drop state the UI is still showing. If any of the six fails to run,
do not return a candidate list: stop, name which perspective is unchecked, and report
that the run is blocked (never hide a gap — `.claude/etc/review/common.md` §"Never
hide a gap").

#### Fork-phase report

Return a single report containing:
- The Step 1 baseline result (pass/fail, passing count, baseline test set).
- The `BASE_SHA` captured in Step 1 (`git rev-parse HEAD`), for Step 8's
  `git diff "$BASE_SHA" <last committed sha>` — where `<last committed sha>` is the last
  `Committed <sha>` this run recorded; skipped when the run recorded no commit. The range
  ends at the recorded commit because a branch or HEAD mismatch stop can leave `HEAD` on
  a commit that is not this run's last one (another process's commit, or `BASE_SHA` after
  a `git reset --keep`). This diff works even if a reset made the commit unreachable from
  `HEAD`: the object still exists as long as the SHA is recorded. Also capture the
  `BASE_BRANCH` with the `BASE_SHA`, for Step 5's checks.
- The tiered, prioritized candidate list. For each candidate: axis, tier, location,
  measured baseline, suspected win, integrity/sync-compatibility impact (Red only),
  both sides of the trade (axis-2 only).
- The mandatory-review gate result (completed or blocked, and which perspectives
  ran). Every finding the six mandatory reviews produced — each naming the
  candidate it affects and its severity — passes through unchanged.
- A plan file written to `~/.claude/plans/perf-tune-{timestamp}.md` (before the
  mandatory gate when it runs, whose review target it supplies) with:
  - **Context** — what is being optimized and why.
  - **One section per candidate**, in priority order, each with:
    - **Files to modify**
    - **Changes** — concrete actions
    - **Measurement method** — the exact axis-appropriate measurement to re-run
    - **Verification** — tests, build targets, manual checks
    - **Commit message suggestion**
  - **Commit Strategy** — one commit per approved item, in priority order, per
    `.claude/etc/per-item-commit.md` §4, made after that item's verification passes.
- A **hand-off block** that tells the main conversation exactly what to do (see
  Steps 4–8 below). The hand-off carries the `BASE_SHA` and `BASE_BRANCH` captured in
  Step 1 and the mandatory-review findings unchanged, and tells the main conversation to
  re-check the baseline against that `BASE_SHA` and `BASE_BRANCH` after the Step 4
  approval, before the first item is applied (Step 5).

### Step 4 — Confirm scope (the single gate)

**Executed in the main conversation** per the hand-off block from Step 3.

Present the tiered, prioritized list together with every mandatory-review finding that
names each candidate, and use **`AskUserQuestion`** once to confirm the Green and Yellow
batches. Take Red items **one at a time**, each with its impact and every associated
finding shown. Proceed with only what was approved. If the list contains any Yellow/Red
item, Step 3's mandatory review must have completed first — this gate is downstream of
that one, not a substitute for it. A candidate with an unresolved integrity finding is
not approved unless that finding was shown. If the conversation agreed on a target the fork's
path scope could not express (see "Default scope is a starting point" above), mark every
candidate outside that target as such and leave it out of the approval unless the user opts it
in.

Each of these approvals is also its item's **one-time run confirmation**
(`.claude/etc/per-item-commit.md` §1): the bulk Green/Yellow approval covers
every item in that batch, and each individual Red approval covers that one
item. Step 1's worktree check is the clean baseline.

### Step 5 — Apply one at a time, verified

**Executed in the main conversation** per the hand-off block from Step 3.

**Before the first item is applied**, re-check the baseline: `git status --porcelain`
must print nothing, `git branch --show-current` must equal the `BASE_BRANCH` the hand-off
carries, and `git rev-parse HEAD` must equal its `BASE_SHA`. The measurements, tiers and
approvals all rest on that commit, and the user may have edited, committed or switched
branches while the Step 4 gate was open. If any check fails, apply nothing and ask the
user to re-run `/perf-tune`.

Delegate each item's application to the **`implementer` agent** — its own frontmatter pins
`model: opus`, which this skill's frontmatter cannot do for the main conversation. One dispatch
per item covers steps 1–3 below up to the snapshot confirmation: the fresh before-measurement,
the change, its re-measurement, the judgment of whether the improvement is real, and removing
the measurement code. The agent returns the before/after figures, its verdict, and the path of
the change-only §4 snapshot it took. Once step 4 is green and the improvement confirmed, send
step 6's doc fix to the same agent with `SendMessage`.
Tell the agent to skip its post-implementation checklist items 2–5: tests come from
`test-writer` (Step 6), and the main conversation runs the build and test verification below,
Apple targets included. Items 1, 6 and 7 still apply.
The main conversation does not interpret the measurement itself; it keeps the snapshot
confirmation and the verification, revert and commit decisions below.

For each approved item:

1. Measure the item's axis with that axis's Step 2 method on the tree as it
   stands after any earlier items' commits — probes inserted and removed as in
   Step 2; this fresh figure is the before the item is judged against
   (`implementer`).
2. Make one cohesive change (`implementer`).
3. Re-measure with that axis's method and judge whether the improvement is real
   against the fresh before-measurement from step 1 rather than the Step 2
   figure (`implementer`), then remove the measurement code again (never a test
   the item keeps — see Step 2) per `.claude/etc/temporary-instrumentation.md`
   §3–§4 **whatever the outcome** — including when the improvement is not
   confirmed or the run fails. The main conversation then confirms a fresh §4
   snapshot matches the change-only one taken before re-inserting it, before
   doing anything else.
4. Re-run the build and tests, plus the Apple targets per `.claude/etc/per-item-commit.md` §2:

   ```bash
   ./gradlew build
   ```

   `build` compiles every source set — the Android ones too, which the desktop tests never
   compile — and runs the desktop tests whose reports the Step 1 baseline set is checked
   against.

   The full suite must be green **and the Step 1 baseline set must survive in
   full** — a matching count is not sufficient, since a deleted test can hide
   behind a new one.
5. If the improvement cannot be measured, the improvement is not confirmed (the
   `implementer` verdict from step 3), or the suite goes red, revert the item per
   `.claude/etc/per-item-commit.md` §3 and record the reason for the "How to report"
   closing summary.
6. If this item changed something a doc *names* (per Step 7's criteria below),
   the `implementer` fixes the stale doc reference now, **inside this same
   change**, so it rides along in this item's commit rather than a separate later
   one.
7. On success, commit per `.claude/etc/per-item-commit.md` §4 — its step 2
   checks `BASE_BRANCH` (§1's run's branch) until its step 3's `/feature-branch`
   (run only when `BASE_BRANCH` is `v*`) creates a branch, and that created
   feature branch alone from then on — with any doc fix from step 6
   riding along, e.g. `perf(data): batch getByFeedAndGuid lookups`.

Watch `SchemaTest` / `SyncMergerTest` / `SyncRepositoryTest` especially — a
failure there means a DB/merge/sync regression slipped in.

### Step 6 — Tests

**Directed by the main conversation** inline inside Step 5's loop; the tests are written by the
`test-writer` agent.

Changed logic in `domain/`, `data/`, or a ViewModel needs a test (#7). For
performance work, the valuable tests are **semantic-equivalence** tests: a batched
query returns the same rows in the same order as the loop it replaced; a
parallelized refresh still serializes its writes; an optimistic display still
dispatches its persisted write. Delegate the writing to the **`test-writer` agent**
(its frontmatter pins `model: opus`), following `docs/testing.md`; running the tests
and judging the result stay in Step 5's loop in the main conversation.

**Never assert on wall-clock timings** — those tests are flaky by construction.

An axis-2 change can be UI-only with no runtime logic, which falls under #7's
UI-only exception; in that case add the check to `docs/testing.md`'s manual
verification list instead.

### Step 7 — Doc consistency

**Carried out by the item's `implementer` dispatch** inline inside Step 5's loop (step 6); the
main conversation passes these criteria along and checks the reported doc changes before the
commit.

This check is applied immediately before the commit for the item that triggered
it — not as a separate later pass — so the doc fix rides along in that same
item's single commit.

Update only the docs whose stated performance characteristics actually changed.
**Every `docs/` page has an English `X.md` and a translation `X.<lang>.md` per
documentation locale (today `X.ja.md`), so all of them must be updated together.** Likely targets:

- `docs/db-schema.md` — indexes, PRAGMAs, schema version.
- `docs/sync-architecture.md` — FTS index maintenance, merge, upload flow.
- `docs/background-update.md` — startup tasks, background loop.
- `docs/testing.md` — manual verification steps.
- `.claude/CLAUDE.md` — "Critical constraints" entries that name methods (e.g.
  `indexMissing()`, `maybeRebuildFtsIndex`).

**Do not edit `README.md` or `docs/external-spec.md`** — user-facing only (see
CLAUDE.md "Documentation").

### Step 8 — Constraint review + closing summary

**Executed in the main conversation** after Step 5–7 finish.

This is a supplementary final sweep, not the primary gate — Step 3 already required
review of every Yellow/Red candidate before it was applied. What this step catches
instead is **interaction effects across the accumulated diff**: something that only
becomes a problem once several independently-fine items are combined. Optionally
review the accumulated changes (`git diff "$BASE_SHA" <last committed sha>`,
using the `BASE_SHA` captured in Step 1, the `<last committed sha>` recorded as this run's
last `Committed <sha>`, and carried by the hand-off) for invariants broken by the optimization.
Skipped when the run recorded no commit. When the run stopped on a branch or HEAD mismatch
(`.claude/etc/per-item-commit.md` §4 step 2), on §4 step 5's failed `git commit-tree` or
failed compare-and-swap, on §4 step 5's empty staged diff or staged diff holding unrelated
changes, or on §4 step 5's post-update branch and HEAD check — every run-ending stop of §4 —
review
two targets instead, labelled, and give each specialist both: (a) the committed items as
`git diff "$BASE_SHA" <last committed sha>` — the last `Committed <sha>` of this run;
skipped when none committed — and (b) the retained uncommitted item, from two labelled sources — `git diff --cached`
(staged: the index against HEAD) and `git diff` (unstaged: the working tree against the
index), so a staged change whose working-tree copy was reverted afterwards is still
reviewed — plus the untracked (`??`) files `git status --porcelain` lists, noting that the
staged source is shown against the current HEAD and the unstaged one against the index,
rather than against the last committed item. Target (b) exists after a step 2 mismatch, a failed `git commit-tree`, a failed
compare-and-swap, or a staged diff holding unrelated changes (all leave the item's changes
uncommitted) — and after §4 step 5's
empty staged diff too: the item is staged for nothing there, so the staged source
(`git diff --cached`) shows nothing and the unstaged one (`git diff`) shows the item's edits
only when the working tree still holds them, so review what target (b)'s definition sources
(the staged and unstaged sources and the untracked (`??`) item files) show then, and when
they all show nothing (no staged or unstaged edits and no untracked item file), nothing of the item remains
to review and the closing summary still reports that nothing of it was staged. A
post-update branch and HEAD check leaves the stopped item committed when §4 step 5's
containment check still finds its commit on the confirmed branch, where it is (a)'s last
committed item — but
the checkout can still hold the item's uncommitted changes: another process can switch the
checkout from the confirmed branch to another branch at the same commit before `update-ref`
(a switch at the same commit carries the staged changes along), the commit still lands on the
confirmed branch, and the post-update branch or HEAD check stops the run with the staged item
still in the switched checkout's index. When the run stopped on the post-update branch or HEAD
check, check
`git status --porcelain` and report in the closing summary what the checkout holds,
distinguishing the item already committed on the confirmed branch from any uncommitted
changes it still shows. Launch
**`review-architecture`**, **`review-data-integrity`**, **`review-sync-merge`**,
**`review-concurrency`**, **`review-security`**, and **`review-state-consistency`** in
parallel, within any cap on concurrent agents as in Step 3 — `review-concurrency` matters here specifically because performance work
reorders, parallelizes, and caches, `review-state-consistency` because a cache or a
narrowed re-query can stop the UI from following the state it displays, and
`review-architecture` catches a layering/constraint violation the per-item Step 3
gate could still miss once items are combined. Again not `review-performance`, and
not the `reviewer` orchestrator.
**Deduplicate** findings at the same `file:line` that make the same point. Keep one
entry and list **every contributing perspective** in its label — `[Architecture / Concurrency / Security]`.
Never drop one silently. Then **number** this step's findings continuously, 1..n,
across all six perspectives — the same reason `reviewer.md` §4 numbers its report:
so a follow-up can name a finding by number.
If any of the six specialists fails to run, say so in the closing summary as
`unchecked`, the same way Step 3 reports a blocked gate — by this point every item
has already committed itself independently in Step 5, so a plain `git diff` against
a clean working tree would show nothing. There is no aggregate commit message to
produce here — finish by outputting the closing summary (see `## How to report`).

## How to report

- One entry per applied change: **axis** → location → **before/after measurement
  or milestone timestamps** (an SQL entry gives the execution measurement *and* its
  `EXPLAIN` diff, not the plan diff alone) → why the semantics are identical →
  tier → `Committed <sha>` with its one-line message (noting
  "Apple targets not verified locally" when `.claude/etc/per-item-commit.md` §2
  calls for it), or `Reverted: <reason>` if it could not be confirmed.
- For axis-2 changes, state explicitly that **total time is unchanged** — never
  let a perceived-speed improvement read as a speed-up.
- The final test result, confirming the Step 1 baseline test set is intact
  (e.g. "all baseline tests pass, 0 failures, N added").
- For any applied Red change: the sync-compatibility impact (`user_version`
  change and what older devices will do).
- Docs updated — naming both languages of each pair.
- If the run stopped on a branch or HEAD mismatch (`.claude/etc/per-item-commit.md` §4 step 2),
  on §4 step 5's failed `git commit-tree` or failed compare-and-swap, or on §4 step 5's empty
  staged diff or staged diff holding unrelated changes: the expected and the current branch, the expected SHA and the
  checkout's actual HEAD SHA (`git rev-parse HEAD`, against the expected SHA), the item left
  uncommitted, the items left unprocessed, and which diff ranges Step 8's review covered. For
  a failed compare-and-swap, report the reference value the confirmed branch held at the
  failure — the value the update-ref failure message names — as the confirmed branch's ref
  value, not as the checkout's HEAD (the checkout may have switched to another branch before
  the failure). For a failed `git commit-tree`, report its error output (no usable signing
  key, say) and that the item's changes are still staged. For a staged-diff stop, also report what
  `git status --porcelain` shows in the checkout — for the empty staged diff, that nothing of
  the item was staged (its edits may still be in the working tree, unstaged), and for one
  holding unrelated changes, what the staged diff held beyond the item's changes.
- If the run stopped on §4 step 5's post-update branch and HEAD check because the checkout no
  longer names the branch the run commits on: the branch the run commits on and
  the one the checkout named as the mismatch, the stopped item's `Committed <sha>` (its commit
  landed on the confirmed branch only if §4 step 5's containment check still finds it there;
  when it does not, report the commit's SHA and the branch's state as two separate facts and do
  not say the branch includes it), the items left unprocessed, which diff ranges Step 8's
  review covered, and what `git status --porcelain` shows in the checkout — any uncommitted
  residue of the committed item in the checkout, reported as such.
- If the run stopped on §4 step 5's post-update branch and HEAD check because `git rev-parse
  HEAD` no longer equals the commit just created: the expected commit (the stopped item's
  `Committed <sha>`; its commit landed on the confirmed branch only if §4 step 5's containment
  check still finds it there — when it does not, report the commit's SHA and the branch's
  state as two separate facts and do not say the branch includes it) and the actual HEAD, the
  items left unprocessed, which diff ranges Step 8's review covered, and what
  `git status --porcelain` shows in the checkout — any uncommitted residue of the committed
  item in the checkout, reported as such.
- Anything deferred, with the reason (integrity risk / no measurable win /
  schema-compatibility cost not worth it / not worth overturning an existing
  deliberate trade).
