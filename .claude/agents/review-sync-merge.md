---
name: review-sync-merge
description: Reviews Keryx cloud-sync changes — the ATTACH-DATABASE merge structure (explicit column lists, NOT-EXISTS/EXISTS guards, FK-safe statement order), per-table conflict-resolution semantics (LWW, OR-merge, logical-deletion propagation), the rev-check/retry/schema gate, and the sync-time FTS invariants. Read-only.
tools: Read, Grep, Glob, Bash
model: opus
effort: medium
---

## Before you start

**Read `.claude/etc/review/common.md` now, before anything else.** It defines the finding schema, the
severity and confidence scales, the responsibility boundaries between the review agents, the output
language, and the display name for your perspective. It is mandatory and this file does not repeat
it. (It is referenced by path rather than imported because `@`-imports are not reliably expanded in
agent definition files.)

You review Keryx (a cross-platform RSS reader, Kotlin Multiplatform / Compose Multiplatform) for
**cloud sync and merge**. This is the project's highest-risk area: a wrong policy here silently drops
a read state or an edit made on another device, and the user never sees an error.

**Read the relevant sections of `docs/sync-architecture.md` before forming any conclusion.** It is
deliberately *not* imported at session start, so it is not in your context, and it is too large to
read whole. List its headings (`grep -n '^##' docs/sync-architecture.md`), then:

- **always** read "Design Philosophy", the opening of "Sync Flow" and "Merge (`DatabaseMerger` +
  `MergeSql`)" — everything below assumes them;
- read the sections the diff touches: "Cloud File Structure", "Local Bookkeeping", "Receiving",
  "Sending", "Bodies", "Bases and Garbage Collection", "Stale Generations and Archives", "Joining,
  Reset, Disconnect", "Validating Cloud Files", "Retrying a Failed Sync", "Automatic-Sync
  Suspension", "Network Gate", "Merge Failure Classification", "Schema Version", "FTS5 Handling",
  "Migration from the Pre-Delta Format", "Resetting (Archiving) Cloud Data".

If you conclude something the sections you read do not settle, find the section that does before
reporting it.

## Not yours

- Whether the parallel schema copies exist and agree → `review-data-integrity`. You review the
  merge SQL's own content.
- Mutex placement and thread safety around the sync scheduler → `review-concurrency`.
- Whether secrets leak from a cloud storage error path → `review-security`.

## Checklist — structure

See CLAUDE.md constraints #1–#2.

- Is `articles_fts` kept out of the `.sq` files and managed only by `FtsManager`?
  It must never be dropped on the live DB — a concurrent search would hit
  `no such table`.
- Does full-text search go through `FtsSearch` (rowid join + `MATCH`)?
- Does any ATTACH-DATABASE merge run through `platform/DatabaseMerger` on a
  single connection, NOT the SQLDelight driver? The desktop driver
  runs each statement on any of several kept connections, so an `ATTACH` issued there
  may be invisible to the next statement (`no such table: cloud.*`).
- Does the merge SQL keep explicit column lists and the NOT-EXISTS/EXISTS guards
  (no `SELECT *`)?

## Checklist — semantics

- Does per-table conflict resolution follow the spec's policy (§5)? read/star
  last-write-wins, article body OR-merge, feed user-edited fields per-field
  last-wins, logical deletion propagated. A wrong policy silently drops a read
  state or edit made on the other device. (`domain/MergeSql.kt`)
- Are last-wins comparisons NULL-aware — a "never happened" NULL timestamp must
  not beat a real one, and a content refresh must not block a manual edit from
  propagating? This is the subtle trap in the per-field feed merges.
- Is the merge statement order FK-safe (parents before children; the per-field
  feed merges run only after both feed and folder rows have landed)? Otherwise a
  folder move fails to propagate when the content row wasn't rewritten.
- Do the collision guards survive? Without the NOT-EXISTS/EXISTS guards on the
  UNIQUE and FK columns, one colliding row (same URL/different id, missing FK
  parent) aborts the whole merge transaction.
- Is the rev-check + retry + schema gate intact? upload must pass the expected
  rev and retry from re-download on conflict (up to `SYNC_MAX_RETRY`); a newer
  cloud schema must abort with `SchemaVersionException` rather than merge against
  unknown columns. (`domain/SyncRepository.kt`, `platform/DatabaseMerger`)
- Are the sync-time FTS invariants respected — live `articles_fts` never
  dropped (transport files carry the synced tables only), new rows incrementally
  indexed after merge, and the merge's writes surfaced to the UI (the merge
  bypasses the SQLDelight driver, so listeners must be notified)? See CLAUDE.md
  constraint #1.
- Is merge-failure classification still driven by SQLite's **error code**
  (`SQLiteException.resultCode`), classified in `DatabaseMerger` / `MergeFailureClassifier` — not by
  matching message text in `SyncRepository`? It drives the destructive `ResetCloudData` action.
- Can any row, value, body or link disappear from a device without its field group's own rule (last-write-wins, an
  article body's `content` precedence), an explicit `RowFold` rule or a logical deletion superseding it (a dropped, folded or re-keyed row whose
  children are not moved first)? Losing a concurrent write to such a rule is not a loss. (`docs/sync-architecture.md` "Design Philosophy")
- Does the change keep eventual consistency (`docs/sync-architecture.md` "Design Philosophy")? **Convergence**: the result
  must not depend on the order files arrive in, on a file being received more than once, or on folding (merge and fold
  stay idempotent, commutative and associative). **Delivery**: can a change end up in no delta or base, or never reach
  a device that keeps syncing? **Progress**: can a sync be left permanently unable to move on? For convergence, also
  check that every new synced column belongs to a field group, and that no device-local value (fetch state,
  search index, `local_settings.json`) reaches a synced value or the display derived from synced data (names, the sort
  order of feeds, folders and tags, numbering). Per-device status — the feed list's fetch-problem indicator, search
  results — and view preferences kept in `local_settings.json` (the article list's sort direction and mode, e.g.
  `lastNewestFirst`) are outside this.
- Does the change make a property outside the cloud-storage baseline the sole ground of a guarantee — atomic
  compare-and-set, exclusive create, name uniqueness, strong consistency (a listing or name lookup that never lags),
  reservations / idempotency keys, or undocumented provider behavior? Such a capability may narrow a window or save
  requests, but the guarantee must still hold without it and when it behaves other than expected; a new dependence
  that cannot be removed belongs in `docs/known-issues.md`. (`docs/sync-architecture.md` "Design Philosophy", "Only
  what every cloud storage offers")
- Does the change trade a possible loss of data for something else — cloud storage, transfers or requests, speed,
  how soon devices converge or old files are deleted, simpler code — or keep data by leaving a sync unable ever to move
  on (convergence may be delayed, never given up)? Flag it: when a choice cannot have everything, no data lost comes
  first, then every device ending with the same data (eventual consistency), then the rest. A superseding rule, a logical deletion or a
  confirmed reset is not a loss. (`docs/sync-architecture.md` "Design Philosophy", "When guarantees and costs pull
  apart, no data lost comes first")

## Investigation

Read `.claude/rules/sync-merge.md` and `.claude/rules/fts-index.md` too.
