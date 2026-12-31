---
name: refactor
description: Refactor the Keryx source code for internal quality — reduce duplication, split oversized files/functions/composables, remove dead code, clarify naming, hoist magic numbers, flatten deep nesting, and modernize non-idiomatic Kotlin — behavior-preservingly, keeping the test suite green and never altering the sync/merge/FTS/error-taxonomy invariants or feature behavior. Works across the whole codebase or a single given path. After a one-time scope approval, each approved batch is verified and committed independently (one commit per batch) with no further per-batch confirmation. Invoke explicitly with /refactor (optionally /refactor <path>), or when asked to "refactor the source code", "clean up the code", "reduce duplication", "improve code quality".
model: opus
effort: medium
context: fork
---

# Refactor

> This skill involves **high-accuracy judgments** — proving a change is genuinely
> behavior-preserving, and not silently altering the sync / merge / FTS / error-taxonomy
> invariants. It runs in a forked subagent context, whose frontmatter pins `model: opus` at
> `effort: medium` for the fork phase — the baseline and the candidate inventory. The approved
> batches are applied in the main conversation on the session's model, which this frontmatter
> does not pin: each batch's application — including fixing it when its tests go red, and the
> Step 6 doc fix that rides along — is delegated to the opus-pinned `implementer` agent, its
> tests to the opus-pinned `test-writer` agent, and the Step 7 constraint review dispatches the
> `review-*` agents, each pinned by its own frontmatter. Verification, reverts and commit
> decisions stay in the main conversation.
>
> **Two-phase workflow.** `context: fork` removes `AskUserQuestion`, `EnterPlanMode` and
> `ExitPlanMode` from this subagent, so the fork phase runs **Steps 1–2** only: it establishes a
> green baseline and inventories refactoring candidates (plus test debt). It returns a prioritized
> batch list and a plan file as one report. **The Step 3 scope-approval gate and Steps 4–7
> (apply, test, doc consistency, constraint review) run in the main conversation** after it
> receives the report, following the hand-off instructions at the end of the fork's output.
>
> **Default scope is a starting point.** When `/refactor` is invoked without a path argument, the
> fork phase inventories the default scope listed below. That inventory is a proposal. If the main
> conversation has already agreed on a different scope — or if the user specifies one when
> re-running the skill — that agreed scope is applied at the Step 3 gate in the main conversation
> (or passed as the skill argument so the fork phase inventories exactly that scope). A
> domain-limited agreement is never silently widened back to the default.

Improve the internal quality of Keryx's source **without changing observable
behavior**. The existing test suite is the oracle: it must stay green from the
first step to the last. Work in small, reviewable, independently-revertible
batches (Survey → confirm → batches). After the one-time scope confirmation
(Step 3), each approved batch is applied, verified, and **committed
independently — one commit per batch** — with no further per-batch approval,
per `.claude/etc/per-item-commit.md`, rather than
left for the user to commit. This is *refactoring*, not redesign and
not optimization — if a change alters what the program does, it does not belong
here.

> **Does not work in Plan Mode.** It runs builds, edits code and commits. Leave Plan Mode first
> (Shift+Tab), then run it. If Plan Mode is active when this skill starts, do nothing: say that it
> needs Plan Mode off, and stop. The forked run inherits Plan Mode, so it makes this check itself.

## Scope

- Argument (`$ARGUMENTS`) is an optional path to narrow the sweep (e.g.
  `/refactor domain/`, `/refactor composeApp/src/commonMain/kotlin/.../ui/home`).
- **Default (no argument):** production source under
  `shared/src/{commonMain,jvmCommonMain,desktopMain}/kotlin` + `composeApp/src/commonMain/kotlin` +
  `composeApp/src/desktopMain/kotlin`.
- **Always excluded (every invocation, even an explicit path argument):**
  `build/` and generated code (SQLDelight, Compose Resources, `BuildConfig`) —
  those are regenerated, never hand-edited.
- Test code (`commonTest/`, `desktopTest/`) may be tidied, but **never in the
  same batch as the production code it verifies** (don't weaken the oracle and
  the code under test at the same time) and **never by deleting or weakening
  coverage** — every existing assertion must still hold.

## Refactoring targets (choose appropriately)

Pick the items that genuinely apply; don't churn code that is already clean.

- **Duplication** → extract a shared private helper or a `core/` utility. First
  **reuse what exists** instead of reinventing: `Result` extensions
  (`fold` / `onOk` / `onErr` / `map`), `IdGenerator`, `ReorderUtil`,
  `DateTimeParser`, `ErrorMessages`, `NotificationMessages`, `core/Constants.kt`.
- **Oversized files / functions / large `@Composable`s, and mixed
  responsibilities** → split into cohesive smaller units. A unit doing more
  than one job (e.g. a ViewModel that also formats display strings, a
  Repository method that both fetches and persists unrelated state) is a split
  candidate even if it isn't long. Natural candidates: `ui/home/FeedListPane.kt`,
  `desktopMain/main.kt`,
  `ui/common/KeryxDialogs.desktop.kt`, `presentation/home/HomeViewModel.kt` (examples, not
  a mandate — split only where it improves clarity).
- **Ambiguous ownership** → logic sitting in the wrong layer relative to
  `docs/app-architecture.md`'s layer-responsibility table — e.g. a ViewModel
  carrying multi-step DB/business logic that belongs in a Repository, or two
  Repositories independently mutating the same table/state. Relocate to the
  owning layer without changing behavior.
- **Dependency direction** → UI (`ui/`) calling `data/` directly instead of
  going through a Repository, or platform-specific types (`java.io`,
  `java.sql`, `java.awt`, Ktor CIO engine types) leaking into `commonMain`
  outside an `expect` declaration. Realign to the layered / `expect`-`actual`
  shape (constraints #4, #6) — never introduce a new layer or pattern to do so.
- **Over/under abstraction** → an interface with exactly one implementation and
  no test-seam or multiplatform reason to exist → inline it. Several
  near-identical concrete classes that differ only in a parameter → collapse
  into one — but never by introducing new architecture (constraint #6).
- **Dead / unused code** → unused private declarations, parameters, imports,
  unreachable branches. Lean on compiler warnings from a build.
- **Naming clarity and file placement** → intention-revealing English names,
  **local/private only**. Do **not** rename public/serialized identifiers,
  SQLDelight-derived snake_case properties, Compose Resource keys, or Koin/DI
  qualifiers. Also covers a file/class living in a package that doesn't match
  its layer per `docs/app-architecture.md`'s directory structure — move it and
  update imports, **only when the move stays behavior- and API-compatible**
  (references are internal and compiler-checked, and no serialized identity or
  DI/reflection lookup depends on the package). A move that would change a
  publicly-referenced or serialized identifier is surfaced report-only (`## How
  to report`), not applied.
- **Magic numbers / literals** → named constants in `core/Constants.kt` where a
  name adds clarity. Don't over-abstract one-off literals.
- **Deep nesting / complex conditionals, non-idiomatic Kotlin** → flatten and use
  the idiomatic construct. Leave already-idiomatic code alone.
- **Comment / KDoc hygiene** → drop stale/redundant comments; ensure English
  (constraint #9 — except a comment in a localized message file such as
  `values-ja/strings.xml`, which follows that file's own language; never translate it).
  **Keep** the "why" comments that document the FTS / merge /
  `expect`-`actual` invariants — those are load-bearing.
- **Type / contract clarity** → a nullable used where the value is always
  present (or the reverse), a non-exhaustive `when` over a sealed type papered
  over with an `else` branch, or a case that chooses `Result` vs. exception
  contrary to `docs/error-design.md`'s table. Tighten to match the documented
  contract — never change the `Result`/`KeryxException` taxonomy itself — but
  **only when the tightening is observably behavior-preserving** and keeps a
  public signature callers depend on intact. If aligning to the documented
  contract would change observable behavior (e.g. a method that currently throws
  would now return `Result`, or a public signature's nullability flips), that is
  a behavior change (`## Do NOT touch` #1) — surface it report-only (`## How to
  report`) for separate approval, don't apply it inline. **DB
  schema ambiguity is out of scope here**: the meaning of a column is owned by
  `docs/db-schema.md`, not fixed by refactoring code around it.
- **Error handling / logging consistency** → a DataSource path that leaks a raw
  exception instead of converting it to a `KeryxException` subclass, a
  `Result`/exception choice that contradicts `docs/error-design.md`, or a
  non-English log/exception message (constraint #9). Align to the existing
  pattern — don't invent a new one.
- **Config / environment-difference complexity** → duplicated or diverging
  logic across an `expect`/`actual` pair that could be shared as a common
  helper called from each `actual`, or an environment check (e.g. `isMacOs`)
  repeated at multiple call sites that could read from one already-established
  source. Simplify without collapsing the platform boundary itself
  (constraint #4).

**Performance / algorithmic optimization is NOT applied here.** Refactoring is
behavior-preserving by definition; speed / memory / algorithm / data-structure
optimization is a separate discipline that needs benchmarks, its own tests, and
a risk review — that is the **`perf-tune` skill** (`/perf-tune`), which this
skill hands its performance findings off to.

- **Allowed:** incidental, obviously-safe, behavior-preserving micro-efficiencies
  that fall out of a structural refactor — **only those that leave asymptotic
  complexity unchanged**: a constant-factor tidy-up, never a better algorithm or
  data structure. Examples: dropping a redundant recomputation of the same pure
  value within one scope, collapsing two adjacent passes over the same collection
  into one. Only when observable results are identical and the code is not on a
  protected hot path.
- **Not applied:** any change to algorithmic complexity or data structures —
  **including replacing a linear scan with a map/set lookup, and hoisting a
  loop-invariant computation out of a loop** — or any change to the constrained
  hot paths (FTS `indexMissing()` / `'rebuild'`, `DatabaseMerger` connection,
  incremental indexing). These belong to `perf-tune`, whose before/after
  measurement gate applies to **every** candidate, including Green-tier ones.
  **Surface them as report-only recommendations** (see `## How to report`) for a
  separate `/perf-tune` run.

## Do NOT touch (invariants)

`.claude/CLAUDE.md` "Critical constraints" #1–#10 and `docs/*.md` are hard stops; a
refactor that crosses one is a redesign — stop and ask. Two need a refactoring-specific
reading:

1. **No behavior / API / feature change** (#5). Don't alter the sync algorithm,
   `MergeSql` statement semantics or application order, the error taxonomy, or
   feature scope (`docs/sync-architecture.md`, `docs/error-design.md`).
2. **No new architecture / patterns** (#6, `docs/app-architecture.md`): keep the
   layered UI → ViewModel → Repository → DataSource shape, and use SQLDelight
   generated classes as-is (no separate domain model classes).

When a batch touches `ui/`, read the **`ui-guidelines` skill** first (pane tones,
divider policy, article card style, flat native-feel components, dialog rules).

## Steps

### Step 1 — Establish a green baseline (fork)

First, if Plan Mode is active, return one line saying this skill needs Plan Mode off, and stop.

Check `git status --porcelain` before anything else: if it prints anything,
warn and stop — proceeding would
contaminate the baseline below and risk an unrelated file getting swept into
(or clobbered by a revert during) a later batch's commit. Right after that check,
**before running anything**, note the current commit (`git rev-parse HEAD`) and the
current branch (`git branch --show-current`). Then run the build — or invoke the
**`build` skill**:

```bash
./gradlew build
```

This is the same command Step 4 verifies each batch with: it compiles every source set,
the Android ones included, and runs the desktop tests, so a failure that predates the run —
an Android compile error included — stops it here as a red baseline instead of reverting
every batch.
Record the baseline **from this run itself**, never from a count written in a doc:
capture both the passing **count** and the **set of test identities** (class + method
names) from the `desktopTest` reports of **both** modules
(`shared/build/test-results/desktopTest/*.xml` and
`composeApp/build/test-results/desktopTest/*.xml`, or the HTML reports under each
module's `build/reports/tests/desktopTest/`). This recorded set is the oracle
checked in Step 4. If the baseline is **red** — a failing test or a build error — stop
and report; never refactor on top of a failing build.

Once the build has finished, re-check: `git status --porcelain` must still print
nothing, and `git rev-parse HEAD` and `git branch --show-current` must still equal
what was noted before the run. If any differs, the baseline does not belong to one
commit — stop and report it as not established. Otherwise record the noted commit
as `BASE_SHA` and the noted branch as `BASE_BRANCH` — Step 4 re-checks both after
the Step 3 approval, before the first batch is applied, and Step 7 needs `BASE_SHA`
to review the accumulated per-batch commits, since by then the working tree itself
will be clean. `BASE_BRANCH` is the
**run's branch** of `.claude/etc/per-item-commit.md` §1 (the branch the run starts
on): §4 step 2 checks it before each commit until §4 step 3's `/feature-branch` (run
only when `BASE_BRANCH` is `v*`) creates a branch, and that created feature branch
alone from then on.

### Step 2 — Inventory candidates (fork)

Survey the in-scope files with read-only tools (Grep / Read, plus compiler
warnings from a build). Optionally run the **`review-quality` agent** to surface
smells (dead code, duplication, oversized units, naming, non-idiomatic Kotlin).
Call it directly rather than going through the `reviewer` orchestrator — you know
which perspective you need, and skipping the dispatch layer keeps this cheap.
This call is an **internal candidate inventory**, not the user-facing report —
it does not follow `reviewer`'s numbering/dedup contract; that contract applies
later, at Step 7, to the findings that actually get reported to the user.
Group findings into small, **independent** batches
by the target categories above, and **prioritize** (highest clarity gain / lowest
risk first).

In the same pass, also **inventory test debt** — this is **report-only, never a
batch to apply** (what test debt is and how it's emitted is defined in Step 5 and
`## How to report`): (a) **coverage gaps** — in-scope `domain/` / `data/` /
ViewModel logic with no corresponding test; (b) **fragile patterns** — a
wall-clock assertion, or `runTest` mixed with real IO / `HttpTimeout` per
`docs/testing.md`'s known gotchas. Record each item for the Step 5 hand-off. If
the pass finds none, note **None** explicitly, so an empty result reads as
deliberate rather than a forgotten check.

#### Fork-phase report

Return a single report containing:
- The Step 1 baseline result (pass/fail, passing count, baseline test set).
- The `BASE_SHA` captured in Step 1 (`git rev-parse HEAD`), for Step 4's checks and Step 7's
  `git diff "$BASE_SHA" <last committed sha>` — where `<last committed sha>` is the last
  `Committed <sha>` this run recorded; skipped when the run recorded no commit. The range
  ends at the recorded commit because a branch or HEAD mismatch stop can leave `HEAD` on
  a commit that is not this run's last one (another process's commit, or `BASE_SHA` after
  a `git reset --keep`). This diff works even if a reset made the commit unreachable from
  `HEAD`: the object still exists as long as the SHA is recorded. Also capture the
  `BASE_BRANCH` with it, for Step 4's checks.
- The prioritized batch list. For each batch: category, files, why it is
  behavior-preserving, and any risk/invariant it touches.
- A plan file written to `~/.claude/plans/refactor-{timestamp}.md` with:
  - **Context** — scope and goal.
  - **One section per batch**, in priority order, each with:
    - **Files to modify**
    - **Changes** — concrete actions
    - **Verification** — tests, build targets, manual checks
    - **Commit message suggestion**
  - **Commit Strategy** — one commit per approved batch, in priority order, per
    `.claude/etc/per-item-commit.md` §4, made after that batch's verification passes.
- A **hand-off block** that tells the main conversation exactly what to do (see
  Steps 3–7 below). The hand-off carries the `BASE_SHA` and `BASE_BRANCH` captured in
  Step 1 and tells the main conversation to re-check the baseline against them after
  the Step 3 approval, before the first batch is applied (Step 4).

### Step 3 — Confirm scope (the single gate)

**Executed in the main conversation** per the hand-off block from Step 2.

Present the prioritized batch list and use **`AskUserQuestion`** once to
confirm or narrow what to apply (e.g. all of it, only `domain/`, or exclude
`ui/`). Proceed with only the approved batches.

This approval is also the **one-time run confirmation**
(`.claude/etc/per-item-commit.md` §1, where each batch is an item). Step 1's
worktree check is the clean baseline.

### Step 4 — Apply batches (behavior-preserving, verified)

**Executed in the main conversation** per the hand-off block from Step 2.

**Before the first batch is applied**, re-check the baseline: `git status --porcelain`
must print nothing, `git branch --show-current` must equal the `BASE_BRANCH` the hand-off
carries, and `git rev-parse HEAD` must equal its `BASE_SHA`. The inventory and the
approval both rest on that commit, and the user may have edited, committed or switched
branches while the Step 3 gate was open. If any check fails, apply nothing and ask the
user to re-run `/refactor`.

Delegate each batch's application to the **`implementer` agent** — its own frontmatter pins
`model: opus`, which this skill's frontmatter cannot do for the main conversation. One dispatch
per batch covers the change (step 1) and the doc fix of step 5; when step 3 finds the batch red
or missing a baseline test, send the failure back to the same agent with `SendMessage` to fix it.
Tell the agent to skip its post-implementation checklist items 2–5: tests come as their own
batch from `test-writer` (Step 5), and the main conversation runs the build and test
verification below, Apple targets included. Items 1, 6 and 7 still apply.
Keep the verification, revert and commit decisions below in the main conversation.

For each approved batch:

1. Make one cohesive change set — small enough to review and revert on its own.
2. Recompile and re-run tests, plus the Apple targets per
   `.claude/etc/per-item-commit.md` §2:

   ```bash
   ./gradlew build
   ```

   `build` compiles every source set — the Android ones too, which the desktop tests never
   compile — and runs the desktop tests whose reports the Step 1 baseline set is checked
   against.

3. The **full suite must stay green** and the **Step 1 baseline set must survive
   in full** — every recorded baseline test still runs and passes. A
   matching-or-higher count is *not* sufficient: a deleted test hidden behind a
   new one leaves the count unchanged. Only a **net addition** of tests is
   allowed, unless an approved **test-only batch (Step 5)** deliberately changed
   the set. On red **or a missing baseline test**, have the `implementer` fix *that
   batch* (feedback loop: change → test → fix → repeat, the main conversation re-running
   the tests each round); if it cannot be made green, revert it per
   `.claude/etc/per-item-commit.md` §3 and record the reason for the "How to
   report" closing summary.
4. Never cross an invariant from `## Do NOT touch`.
5. If this batch changed something a doc *names* (per Step 6's criteria below),
   the `implementer` fixes the stale doc reference now, **inside this same change
   set** — Step 6 is applied inline here, immediately before this batch's commit,
   not as a separate later pass.
6. On success, commit per `.claude/etc/per-item-commit.md` §4 — its step 2
   checks `BASE_BRANCH` (§1's run's branch) until its step 3's `/feature-branch`
   (run only when `BASE_BRANCH` is `v*`) creates a branch, and that created
   feature branch alone from then on — with any doc fix from step 5
   riding along, e.g. `refactor(domain): extract shared merge-guard helper`.

Watch `SchemaTest` / `SyncMergerTest` / `SyncRepositoryTest` especially — a
failure there means a DB/merge/sync regression slipped in.

### Step 5 — Tests

**Directed by the main conversation** inline inside Step 4's loop; the tests are written by the
`test-writer` agent.

Existing tests are the oracle: they must stay green, and a refactor must
**never delete or weaken coverage** (no removed or loosened assertions). Two
kinds of test change are allowed, each in its **own batch, never mixed with the
production code it verifies** (per `## Scope`): (a) **test-only tidying** — the
same behavior-preserving cleanups you apply to production code, as long as every
existing assertion still holds; (b) **new coverage** for a newly extracted seam
(constraint #7). Delegate the writing to the **`test-writer` agent** (its frontmatter pins
`model: opus`); running the tests and judging the result stay in Step 4's loop in the main
conversation.
Follow `docs/testing.md` conventions. Each of these is a batch like any other —
it goes through Step 4's apply → verify → commit flow and gets its own single
commit, independent of the production batch it accompanies.

Test debt inventoried in Step 2 — logic in `domain/`/`data/`/a ViewModel with no
corresponding test, or a fragile pattern (a wall-clock assertion, `runTest`
mixed with real IO/`HttpTimeout` per `docs/testing.md`'s known gotchas) — is
**not** fixed inline beyond the two kinds above. Surface it as **report-only**
(see `## How to report`), the same hand-off shape as the performance list
below.

### Step 6 — Doc consistency check (targeted, auto-fix)

**Carried out by the batch's `implementer` dispatch** inline inside Step 4's loop (step 5); the
main conversation passes these criteria along and checks the reported doc changes before the
commit.

This check is applied **inline inside Step 4's loop**, immediately before the
commit for the batch that triggered it — not as a separate later pass — so the
doc fix rides along in that same batch's single commit.

Refactoring doesn't change behavior, so user-facing docs stay put — but the
architecture docs name specific classes, files, and constants, which a split /
move / rename / constant change can leave stale. **Only when a batch actually
changed something the docs *name*** (a moved/split/renamed class or file, a
changed directory layout, or an added/removed/renamed constant), re-check the
affected docs and **update the stale references in place**:

- `.claude/CLAUDE.md` — the Architecture block, "Critical constraints" that cite
  method names (e.g. `indexMissing()`, `maybeRebuildFtsIndex`), and Environment.
- `docs/app-architecture.md` — "Key Classes" + the directory-structure listing.
- `docs/error-design.md` — `core/Constants.kt` constant names.
- `docs/db-schema.md` / `docs/sync-architecture.md` — only if a named class/flow
  moved.

**Doc edits follow the doc's own language.** `.claude/CLAUDE.md` and `docs/*.md`
files other than their translations (`docs/*.<lang>.md`) are English (source code stays English
too, #9); each translation is in its own language. Every `docs/X.md` you edit has a translation per
documentation locale (`docs/X.<lang>.md` for each locale `ls docs/README.*.md` lists — today `docs/X.ja.md`): update all of them in the same step
(`.claude/rules/docs-translation.md`). **Do NOT edit `README.md` or
`docs/external-spec.md`**
— behavior is unchanged and `README.md` is user-facing only (see
`.claude/CLAUDE.md` "Documentation"). This is a targeted pass, not a full re-read
of every doc.

### Step 7 — Constraint review + closing summary

**Executed in the main conversation** after Step 4–6 finish.

Optionally review the accumulated changes (`git diff "$BASE_SHA" <last committed sha>`,
using the `BASE_SHA` captured in Step 1, the `<last committed sha>` recorded as this run's
last `Committed <sha>`, and carried by the hand-off) for constraint violations
before finishing — that range, not a plain `git diff`, which shows nothing once every
batch has committed itself, is the one each specialist reviews.
Skipped when the run recorded no commit. When the run stopped on a branch or HEAD mismatch
(`.claude/etc/per-item-commit.md` §4 step 2), on §4 step 5's failed `git commit-tree` or
failed compare-and-swap, on §4 step 5's empty staged diff or staged diff holding unrelated
changes, or on §4 step 5's post-update branch and HEAD check — every run-ending stop of §4 —
review
two targets instead, labelled, and give each specialist both: (a) the committed batches as
`git diff "$BASE_SHA" <last committed sha>` — the last `Committed <sha>` of this run;
skipped when none committed — and (b) the retained uncommitted batch, from two labelled sources — `git diff --cached`
(staged: the index against HEAD) and `git diff` (unstaged: the working tree against the
index), so a staged change whose working-tree copy was reverted afterwards is still
reviewed — plus the untracked (`??`) files `git status --porcelain` lists, noting that the
staged source is shown against the current HEAD and the unstaged one against the index,
rather than against the last committed batch. Target (b) exists after a step 2 mismatch, a failed `git commit-tree`, a failed
compare-and-swap, or a staged diff holding unrelated changes (all leave the batch's changes
uncommitted) — and after §4 step 5's
empty staged diff too: the batch is staged for nothing there, so the staged source
(`git diff --cached`) shows nothing and the unstaged one (`git diff`) shows the batch's edits
only when the working tree still holds them, so review what target (b)'s definition sources
(the staged and unstaged sources and the untracked (`??`) batch files) show then, and when
they all show nothing (no staged or unstaged edits and no untracked batch file), nothing of the batch remains
to review and the closing summary still reports that nothing of it was staged. A
post-update branch and HEAD check leaves the stopped batch committed when §4 step 5's
containment check still finds its commit on the confirmed branch, where it is (a)'s last
committed batch — but the checkout can still hold the batch's uncommitted changes: another
process can switch the checkout from the confirmed branch to another branch at the same commit
before `update-ref` (a switch at the same commit carries the staged changes along), the commit
still lands on the confirmed branch, and the post-update branch or HEAD check stops the run
with the staged batch still in the switched checkout's index. When the run stopped on the
post-update branch or HEAD check, check `git status --porcelain` and report in the closing
summary what the checkout holds, distinguishing the batch already committed on the confirmed
branch from any uncommitted changes it still shows. Launch these five
specialist agents **in parallel, in one message** — not the `reviewer` orchestrator,
whose dispatch table would also pull in perspectives a behavior-preserving refactor
cannot affect. When the user's or local instructions (`CLAUDE.local.md`) cap how many agents may
run at once, launch them in groups of that size instead, starting the next as one finishes, and
combine the findings only after all five have returned:
**`review-architecture`**, **`review-data-integrity`**, **`review-sync-merge`**,
**`review-verification`**, **`review-state-consistency`** — the last because
splitting a composable moves `remember`/`rememberSaveable` across a new function
boundary, and an extracted helper can quietly re-derive a value
`ui/home/HomePaneLayout.kt` already resolves. Their responsibilities are mutually
exclusive (see `.claude/etc/review/common.md`), so sorting the combined findings
by severity is enough — no deduplication needed. Number the combined findings
continuously, 1..n, across all five perspectives, the same reason `reviewer.md`
§4 numbers its report — so a follow-up can name a finding by number. If one of
the five fails to run, report it as `unchecked` in the closing summary rather
than silently omitting its row. Each batch already
committed itself independently in Step 4, so there is no aggregate commit
message to produce here — finish by outputting the closing summary (see
`## How to report`).

## How to report

- One line per applied batch: category → files → why behavior is preserved →
  `Committed <sha>` with its one-line message (noting
  "Apple targets not verified locally" when `.claude/etc/per-item-commit.md` §2
  calls for it), or `Reverted: <reason>` if it could not be made green.
- The final test result — passing count plus confirmation the Step 1 baseline
  test set is intact (e.g. "all baseline tests pass, 0 failures, N added").
- Any doc files updated for consistency (Step 6) — which file and what drifted.
- Anything deferred or skipped, with the reason.
- If the run stopped on a branch or HEAD mismatch (`.claude/etc/per-item-commit.md` §4 step 2),
  on §4 step 5's failed `git commit-tree` or failed compare-and-swap, or on §4 step 5's empty
  staged diff or staged diff holding unrelated changes: the expected and the current branch, the expected SHA and the
  checkout's actual HEAD SHA (`git rev-parse HEAD`, against the expected SHA), the batch left
  uncommitted, the batches left unprocessed, and which diff ranges Step 7's review covered. For
  a failed compare-and-swap, report the reference value the confirmed branch held at the
  failure — the value the update-ref failure message names — as the confirmed branch's ref
  value, not as the checkout's HEAD (the checkout may have switched to another branch before
  the failure). For a failed `git commit-tree`, report its error output (no usable signing
  key, say) and that the batch's changes are still staged. For a staged-diff stop, also report what `git status --porcelain` shows in the
  checkout — for the empty staged diff, that nothing of the batch was staged (its edits may
  still be in the working tree, unstaged), and for one holding unrelated changes, what the
  staged diff held beyond the batch's changes.
- If the run stopped on §4 step 5's post-update branch and HEAD check: the branch the run
  commits on and the one the checkout named as the mismatch, the stopped batch's
  `Committed <sha>` (its commit landed on the confirmed branch only if §4 step 5's containment
  check still finds it there; when it does not, report the commit's SHA and the branch's state
  as two separate facts and do not say the branch includes it), the batches left unprocessed,
  which diff ranges Step 7's review covered, and what `git status --porcelain` shows in the
  checkout — any uncommitted residue of the committed batch in the checkout, reported as such.
- If the run stopped on §4 step 5's post-update branch and HEAD check because `git rev-parse
  HEAD` no longer equals the commit just created: the expected commit (the stopped batch's
  `Committed <sha>`; its commit landed on the confirmed branch only if §4 step 5's containment
  check still finds it there — when it does not, report the commit's SHA and the branch's
  state as two separate facts and do not say the branch includes it) and the actual HEAD, the
  batches left unprocessed, which diff ranges Step 7's review covered, and what
  `git status --porcelain` shows in the checkout — any uncommitted residue of the committed
  batch in the checkout, reported as such.
- A **"Performance opportunities (report-only, not applied)"** list — each item:
  location + the suspected speed/memory win + why it was left out
  (behavior-affecting / needs a benchmark / on a protected hot path). This is the
  hand-off to the **`perf-tune` skill** — it feeds that skill's Step 3 candidate
  inventory, but each item there still has to be measured before it is acted on.
  Reads **None** when the Step 2 pass found no such opportunity.
- A **"Test debt (report-only, not applied)"** list — each item: location +
  whether it's a coverage gap or a fragile pattern + why it wasn't fixed inline
  (broader than the newly-extracted-seam / test-only-tidying allowance in
  Step 5). Hand off to the **`test-writer` agent** or a dedicated pass. Reads
  **None** when the Step 2 inventory found no test debt.
