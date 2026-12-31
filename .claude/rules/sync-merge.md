---
paths:
  - "**/DatabaseMerger*.kt"     # the merge runs here, on a dedicated connection of its own
  - "**/MergeSql.kt"            # merge SQL statements
  - "**/MergeSchema.kt"         # expected tables/columns per local schema version
  - "**/MergeFailureClassifier.kt" # unusable cloud data vs. transient / local fault
  - "**/MergedEvidence.kt"      # whether merged changes are still held by the cloud
  - "**/FeedIdentitySql.kt"     # identity steps run by every merge, and the re-keys they record
  - "**/V2IdentitySql.kt"
  - "**/IdRemap*.kt"
  - "**/TagFolderIdRekey.kt"
  - "**/ReduceSql.kt"           # folding transport files (same per-field rules, no local guards)
  - "**/RowFold.kt"             # the explicit fold rules outside the last-write-wins groups
  - "**/FoldLimits.kt"          # when a fold is due and how much is folded at once
  - "**/SyncLww.kt"             # the value-based tie rank every merge/fold statement uses
  - "**/SyncRepository.kt"      # mutex, gates, debounce, user-facing sync state
  - "**/DeltaSync.kt"           # pointer → list → receive (fold + merge) → send → compact
  - "**/DeltaSyncModels.kt"     # its value types: pointer, listing, merged state, stored records
  - "**/SyncPointer.kt"
  - "**/SyncFileNames.kt"       # the exact shapes of the ks-… file names
  - "**/SyncFileUnpacking.kt"
  - "**/SyncRetry.kt"           # which failures are tried again
  - "**/SyncScheduler.kt"
  - "**/SendGate.kt"            # stopping a long send midway
  - "**/SendLimits.kt"          # where sent files are split
  - "**/JoinQueueSql.kt"        # queueing everything a device holds when it joins
  - "**/FailedDownloads.kt"
  - "**/TrailingReceiveRecord.kt" # what was received from a generation already left
  - "**/SyncDownloadCache.kt"   # downloads kept until they are merged, and their revisions
  - "**/LegacyCloudFile.kt"     # pre-delta keryx.db.gz: migration, legacy watch, reset's stub
  - "**/CloudBackupPath.kt"     # where the pre-delta file is archived to
  - "**/TransportFiles*.kt"     # transport validation, prepareForMerge, the stub
  - "**/TransportSchema.kt"     # the delta/base file schema and its migrations
  - "**/SyncTableSpec.kt"       # what a synced column may hold; the checks built from it
  - "**/SyncValidationSql.kt"
  - "**/TransportChain.kt"      # which files are received, and what they cover
  - "**/TransportCoverage.kt"
  - "**/TransportBlobs.kt"
  - "**/TransportBodyNames.kt"
  - "**/TransportConnections*.kt" # per-platform dedicated connection for export/validation
  - "**/DeltaExport*.kt"        # building deltas and a first base's snapshot (DeltaExporter / DeltaExportSql)
  - "**/BaseExport*.kt"         # a base's segments and directory (BaseExporter / BaseExportSql)
  - "**/BodyFile*.kt"           # body files: name, schema, reading and writing
  - "**/BodyUploader.kt"        # bodies into body files, before the rows naming them
  - "**/BodyFetcher.kt"         # bodies visible articles want, found and stored by hash alone
  - "**/BodySearch.kt"          # looking for the texts of lost body files
  - "**/ArticleBodyPiecesSql.kt"
  - "**/UnusableBodyFiles.kt"
  - "**/OutboxPruneSql.kt"      # which outbox entries a merge makes redundant
  - "**/UnreferencedFiles.kt"   # when a segment or body file no base names may go
  - "**/CloudStorage.kt"        # the download/upload/create/list/metadata contract
  - "**/DropboxStorage.kt"      # per-provider rev semantics (rev / version / eTag)
  - "**/GoogleDriveStorage.kt"
  - "**/OneDriveStorage.kt"
  - "**/NextcloudStorage.kt"    # WebDAV: ETag/If-Match, 412, create via temp PUT + MOVE
  - "**/CloudSession.kt"        # current provider + access-token refresh
  - "**/CloudFileTransfer.kt"   # file-streamed transfers (never buffer a file in memory)
  - "**/StaleGenerationCollector.kt" # retirement markers + deleting stale files
  - "**/StaleCloudFiles.kt"     # which stale files may go (server-side age)
  - "**/Gzip*.kt"               # every transport file and keryx.db.gz is gzip-compressed
---

# Critical constraint: ATTACH-DATABASE merge — DO NOT violate without explicit user approval

**The ATTACH-DATABASE merge runs through `platform/DatabaseMerger`, NOT the
SQLDelight driver.** The desktop driver runs each statement on any of several
kept connections (`SqliteConnectionPool`), so an `ATTACH` on one call may be invisible
to the merge statements on the next, and would stay on the connection it ran on. `DatabaseMerger` does the whole
attach → version-check → merge → detach on a single dedicated connection — JDBC on desktop,
requery's `SQLiteDatabase` on Android, and `RawSqliteConnection` (`appleMain`) on Apple. The same
holds for building and validating transport files (`DeltaExporter`, `TransportFiles`), which go
through `TransportConnections`' per-platform dedicated connection.

**A body a cloud row names is always in the cloud**: a row is sent only with the text it names or after it, and a body file is
deleted only once nothing can name it ("Bodies" and "Garbage collection" in `docs/sync-architecture.md`).

It has two modes: `mergeTransport` for a received delta, base or segment (or the fold of several) — never
`KeryxDatabase.Schema.migrate`, checked against `TransportSchema.VERSION`, an older file brought up by
`TransportFiles.prepareForMerge` — and `merge`, the pre-delta mode, used only for `keryx.db.gz` (the
migration and the legacy watch in `LegacyCloudFile`).

## Capture suppression: `sync_merging`

Every local change to a synced row is recorded in `sync_outbox` by a trigger. A receive's merge
transaction therefore starts with `INSERT INTO sync_merging` and ends with `DELETE FROM sync_merging`
(`DeltaSync.mergeFolded`), so the rows it writes are not re-sent as this device's own changes; the
`sync_applied` / `sync_cursor` updates commit in the same transaction. The pre-delta merge and the
trailing receive (`DeltaSync.mergeTrailing`, which merges files of a generation this device left after
receiving from it, tracked by `ks_trailing_receive`) deliberately run **without** it (capture on), so
rows an older build wrote, or that only a left generation still holds, reach every device as a delta.
The trailing merge also leaves out `OutboxPruneSql` and the `sync_applied` / `sync_cursor` updates,
which belong to the current generation. Do not drop the marker, move it outside the merge transaction,
or add it to either capture-on path.

## Merge-failure classification lives in DatabaseMerger, not the sync flow

Classifying "the cloud file is permanently unusable" vs. "this was transient / our bug" is done
inside `DatabaseMerger` from SQLite's **error codes** (`SQLiteException.resultCode`), and is
surfaced as `CloudDataIncompatibleException`. Do NOT reintroduce message-string matching in
`DeltaSync` / `SyncRepository`: `DeltaSync.mergeAndRefresh` also covers
`driver.notifyListeners()` and then the post-commit indexing (`finishIndexing` →
`ftsManager.indexMissing()`, which recomputes `search_text` first), which run **after** the merge has
committed — classifying those as "the cloud is corrupt" would offer the user a reset for a
local/app-side fault.

`CloudDataIncompatibleException` is what drives `AppNotificationAction.ResetCloudData` (a heavy
action — a new generation replaces the cloud data by this device's state, every other device
rejoins with a full send, and an unusable `keryx.db.gz` is archived and stubbed), so widening what
it covers is a destructive-action decision, not a refactor.

## Invariants every change must keep

- **No data is lost.** Nothing a merge, fold or garbage collection does may remove a row, value, body or link
  unless its field group's own rule (last-write-wins, an article body's `content` precedence), an explicit `RowFold`
  rule (the earliest `created_at`, the latest `cached_at` / `updated_at` / `deleted_cached_at`, the greatest `v2_id`) or a logical deletion
  supersedes it; losing a concurrent write to such a rule is not a loss.
- **Eventual consistency.** Three requirements, kept together: **convergence** — devices that merged the same set
  of changes (identity-edge deltas included) hold and show the same synced data (names and numbering included),
  whatever the arrival order, duplicates or folding (strong eventual consistency: merge and fold stay idempotent,
  commutative and associative, `SyncAlgebraTest`); **delivery** — every change stays in some delta or base and reaches
  every device that keeps syncing; **progress** — no sync is left permanently unable to move on. Device-local data
  never leaks into synced data. Causal consistency is not claimed. A change that breaks one needs the user's approval
  and a `docs/known-issues.md` entry.
- **Only what every cloud storage offers.** A guarantee rests only on the baseline every provider has (create,
  overwrite, read, delete by path; listing; a per-file revision; server-side modification time), assuming listings and
  name lookups can lag and one path can hold two files. Atomic compare-and-set, exclusive create, locks, cross-file
  transactions, strong consistency, reserved ids / idempotency keys and undocumented behavior may narrow a window or
  save requests, never be the sole ground of a guarantee; a remaining dependence is a defect recorded in
  `docs/known-issues.md`.
- **When a trade-off is unavoidable, no data lost comes first.** Decide in this order: no data is lost; every device
  ends with the same data (later if need be, never not at all — a sync left unable ever to move on is no answer);
  then storage, transfers, speed, how soon things converge or go, and simplicity. A superseding rule, a logical
  deletion or a confirmed reset is not a loss. When in doubt, take the choice that cannot lose anything.

See "Design Philosophy" ("Eventual consistency") and "Conditions every merge rule must meet" in `docs/sync-architecture.md`.

## Read the full design before changing any of this

`docs/sync-architecture.md` is **not** imported into the session (it is well over 100KB, so
`.claude/CLAUDE.md` lists it as read-on-demand). This rule is a guard rail, not the design.
**Read `docs/sync-architecture.md` before changing sync behavior** — it is the only place the
pointer/generation, delta and base files, validation, folding, garbage collection, the per-field
merge groups (the independent star and deletion groups, `body_updated_at`), the pre-delta migration and legacy watch, the
automatic-sync suspension gate, the network gate, and the reset/archive semantics are specified.

See also: `docs/sync-architecture.md` ("Sync Flow", "Merge (`DatabaseMerger` + `MergeSql`)",
"Merge Failure Classification", "Migration from the Pre-Delta Format", "Resetting (Archiving)
Cloud Data") and `docs/app-architecture.md` ("DatabaseMerger (expect / actual)").
