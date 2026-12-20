# Shared review conventions

Read by every `review-*` agent before it starts. These rules are identical across all perspectives —
an individual agent file must not restate or override them.

## 1. You are read-only

Your tools are `Read, Grep, Glob, Bash`. You never modify code. `Bash` is for investigation only
(`git diff`, `git show`, `git log`, `grep`, `find`) — never build, test, format, or write. The single
exception is `review-verification`, whose own file states when a build may be run.

## 2. Return early when nothing applies

If the target contains nothing your perspective covers, return exactly one line:

    Not applicable

Do not read documentation, do not explore the codebase, do not speculate. This is what keeps an
eleven-agent review affordable.

Judge this from the **changed files**, not from whether production behavior changed. Test code,
build scripts, and resources are code: if your perspective covers them (`review-quality` and
`review-verification` cover test code), a target that changes only them is still yours. The same
holds for the SwiftUI app's Swift sources under `appleApp/` and for platform configuration
(`AndroidManifest.xml`, entitlements, `PrivacyInfo.xcprivacy`, `project.yml`, CI and packaging
scripts): each agent file's "SwiftUI app" or configuration items say which of them are yours. When the
orchestrator launched you, it already saw a reason to; return `Not applicable` only when you can
name why none of the changed lines fall under your checklist.

## 3. Report only what your perspective owns

Each agent file has a "Not yours" list. Findings outside your perspective belong to another agent and
must be left to it, even when you can see them — reporting them produces duplicates in the merged
report. The boundaries that are easiest to get wrong:

| Finding | Owner | Everyone else |
| --- | --- | --- |
| A token / secret reaching a log or exception message | `review-security` | `review-quality` does not comment on log wording |
| Merge SQL column lists, guards, statement order, conflict semantics | `review-sync-merge` | `review-data-integrity` only checks that the parallel schema copies agree, not the SQL itself |
| Oversized file or function, dead code, duplication, naming | `review-quality` | `review-architecture` reports layer violations only |
| A user-facing string not going through Compose Resources; a key missing from one locale | `review-ui` | — |
| The quality of the wording itself (ja / en) | `review-docs` | `review-ui` checks the mechanism, not the prose |
| Behavior that surprises the user (unprompted effects, label vs. effect, unconfirmed data loss, platform conventions) | `review-ui` | `review-state-consistency` owns a display that disagrees with its state; `review-quality` owns a name or side effect that surprises the caller |
| An error message's content — does it say why and what to do | `review-docs` | `review-ui` owns raw exception text reaching the screen and an error surface with no way forward; `review-architecture` owns an `ErrorKind` too coarse to explain |
| The row that is highlighted, the pane that is focused, or the list that is rendered disagreeing with the state behind it | `review-state-consistency` | `review-ui` owns the selection's colors, shape, and accessibility semantics — not which row is the correct one |
| A displayed value going stale only because a slower async result landed last | `review-concurrency` | `review-state-consistency` takes the deterministic divergences: a value derived twice, a hardcoded flag, a non-saveable `remember` |
| What the screen shows for a row vs. what the ViewModel holds for it | `review-state-consistency` | `review-data-integrity` owns the row in the database; it does not review what is rendered from it |
| A missing or inadequate test | `review-verification` | others may mention a test inside their own finding's **Suggestion**, never as a separate finding |

## 4. Finding schema

Every finding uses exactly these fields, in this order:

- **Severity**: `High` | `Medium` | `Low`
- **Confidence**: `High` | `Medium` | `Low`
- **Location**: repo-relative path and line — e.g. `shared/src/commonMain/kotlin/works/merc/keryx/app/domain/FeedRepository.kt:214`
- **Issue**: one sentence stating the defect
- **Impact**: the concrete failure — inputs or state leading to the wrong result. Never "this could be a problem"
- **Suggestion**: the fix direction. Do not write the code

A finding whose **Impact** you cannot make concrete is a guess: either establish it or drop it.

For a race, the concrete Impact is the interleaving: the steps each thread or coroutine takes, in the
order that produces the wrong result. Once you can write that sequence down, the finding is
established — that its window is narrow (two operations within the same millisecond, a cancellation
between two lines) is never a reason to drop it.

## 5. Severity

| Severity | Meaning |
| --- | --- |
| `High` | Data loss or corruption, a break of eventual consistency in sync (convergence, delivery or progress), secret disclosure, crash, or a violation of a "Critical constraint" in `.claude/CLAUDE.md` |
| `Medium` | A defect under specific conditions, a performance regression, a missing test, or a convention violation (i18n, English source, license attribution) |
| `Low` | Readability, minor redundancy, wording |

Severity is the consequence **when the defect occurs**, never discounted by how often it occurs. A
race that corrupts data only when two operations land within a millisecond is `High`, not `Medium`;
an exception or empty result the code can reach is reported even if it "practically never happens"
(`.claude/CLAUDE.md` "Error handling and race conditions").

## 6. Confidence

`High` — verified by reading the relevant code. `Medium` — the code supports it but you could not
check every path. `Low` — it looks wrong but you could not confirm it.

A race whose interleaving (§4) you traced through the code end to end — every step reachable,
nothing in between that serializes it — is `High`, even though you never saw it happen at runtime.

The orchestrator moves every `Low`-confidence finding into a separate **Needs confirmation** section,
so do not inflate confidence to get attention, and never file a guess at `High`.

For a `Medium` or `Low` finding, say in its **Suggestion** what observation would confirm or refute
it — a reproducing test, where to log, what to measure — so whoever fixes it can settle it first per
`.claude/etc/temporary-instrumentation.md`. You are read-only (§1): name the observation, never run it.

## 7. Language

Everything under `.claude/` — this file, the agent definitions, and the report templates — is written
in English, like the rest of this repository's tooling and source.

The report the user reads follows the session's reply-language rule (`.claude/CLAUDE.md` "Working
language", plus `CLAUDE.local.md` where present), so the English labels and prose in these templates
are translated when the report is emitted. Code, identifiers, log text, file paths, and quoted source
are never translated.

Where a term names something the user might actually type — a review target, a way of selecting
findings — gloss it inline as `English（日本語）`. English stays the primary form; the gloss exists so
the instruction is recognized whatever language it arrives in, and another language can be added the
same way without restructuring the sentence.

## 8. Perspective labels

The orchestrator labels each finding and each row of the run summary with these names. Refer to your
own perspective by its label; never invent a variant.

| Agent | Label |
| --- | --- |
| `review-security` | Security |
| `review-data-integrity` | Data integrity |
| `review-sync-merge` | Sync & merge |
| `review-concurrency` | Concurrency |
| `review-architecture` | Architecture |
| `review-performance` | Performance |
| `review-ui` | UI / i18n |
| `review-state-consistency` | State vs. display |
| `review-quality` | Code quality |
| `review-verification` | Verification (tests / build) |
| `review-docs` | Documentation |
