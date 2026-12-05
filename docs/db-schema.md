# Keryx DB Schema

[日本語](db-schema.ja.md)

Target: local SQLite (managed by SQLDelight). `.sq` files are located at
`shared/src/commonMain/sqldelight/works/merc/keryx/app/data/local/db/`.

The live file's path differs by platform: desktop opens `AppDirs.appDataDir()/keryx.db`, Android
`Context.getDatabasePath("keryx.db")` (`<dataDir>/databases/`, not `AppDirs.appDataDir()`'s `<dataDir>/files`).
`platform/DatabaseFile.kt`'s `databaseFilePath()` resolves it, and code that works by path rather than through the
driver (`DatabaseMerger`, `DeltaExporter`) must always go through it.

## Design Philosophy

- All tables are managed by SQLDelight (`.sq`). `articles_fts` is created/maintained separately via raw SQL (`FtsManager`).
- The **synced tables** are `feeds`, `articles`, `tags`, `feed_tags`, `folders` and `global_settings`, minus the
  columns noted as device-local below (`articles.search_text`; a feed's fetch state lives in its own table). Every
  local change to a synced row is recorded in `sync_outbox` by a trigger, and sent as a delta — see
  [sync-architecture.md](sync-architecture.md).
- Logical deletion uses `deleted_at` (NULL = alive). Sync timestamp is `updated_at`.
- **Last-write-wins stamps only move forward.** Every local write that sets a last-write-wins stamp writes
  `MAX(now, previous + 1)` on its row, and a per-field stamp moves only when its own field actually changes. The
  merge orders only differing stamps; an equal one falls to its value-based tie rule (see
  [sync-architecture.md](sync-architecture.md)), which knows nothing of which write came later — so a write stamped
  at the row's current value (two writes in one millisecond, or one right after a merge brought that stamp in)
  could lose to the older value. In particular, a delete and the event that undoes it never share a stamp:
  `tags` / `folders` `updated_at` and `feeds.deleted_updated_at` move this way on a soft delete, a recreation by
  name (`reactivateByName`, which revives the existing row) and a resubscribe (`stampResubscribed`), so a recreated
  row stays distinguishable from the one before its delete. A tie is thereby left only to two devices' independent
  writes. The stamps: `feeds.updated_at` (content), `custom_title_updated_at`, `folder_updated_at`,
  `sort_order_updated_at`, `deleted_updated_at`; `articles.read_at`, `starred_at`, `deleted_updated_at` (the star
  and the deletion are separate groups, each above its own previous value), `body_updated_at`;
  `tags.name_updated_at` / `color_updated_at` / `sort_order_updated_at`; `folders.name_updated_at` /
  `sort_order_updated_at`; `feed_tags.updated_at`; `global_settings.updated_at`.
- **Ids can move; writes resolve them.** A tag, folder, feed or article can be re-keyed (the v2→v3 migration, a
  sync merge's identity step, a refresh's redirect merge), and every move is recorded in `ks_id_remap`. Every write
  that takes such an id resolves it **inside the write statement** — the id unchanged while a row has it, else the
  id `ks_id_remap` maps it to — so a write issued with a stale id (an open rename field, a queued feed-list write,
  a drag) lands on the row it became instead of matching nothing or failing a foreign key. Being part of the
  statement, not a read before it, the resolution adds no read ahead of a transaction's first write and leaves no
  gap for a re-key to slip into. A read that needs the row too resolves in the same statement. Each table below
  lists its resolving queries.
- Booleans and timestamps are **INTEGER (`Long`)**. Booleans are 0/1; times are Unix milliseconds.

### Schema versioning

- `PRAGMA user_version` (currently 3). Desktop's `DatabaseDriverFactory` drives create/migrate off it; Android's
  `AndroidSqliteDriver` does so through its own `onCreate`/`onUpgrade`. SQLDelight derives the version from the
  highest migration file + 1, so a schema change adds `<from-version>.sqm`.
- Version 2 (`1.sqm`) adds `articles.deleted_at` / `deleted_updated_at`.
- Version 3 (`2.sqm`) adds the sync bookkeeping (below), moves `feeds`' `etag` / `last_modified` / `error_count` /
  `last_error` into `feed_fetch_state` (`ALTER TABLE … DROP COLUMN`, SQLite 3.35+), rebuilds `tags` / `folders`
  with their per-field stamps, without `UNIQUE(name)` and with each row's pre-upgrade id in `v2_id` (foreign keys
  stay on and no new `foreign_key_check` violation appears; a `feed_tags` link whose feed is gone is dropped — see
  `2.sqm` for how the children are evacuated and restored), adds `articles.body_updated_at`, records the star of
  every article both starred and deleted as removed at its deletion (see "articles"), and registers in
  `ks_search_pending` every article whose `search_text` still equals its raw `content` / `summary`. New stamps start
  from `updated_at`. The `AfterVersion(2)` callback (`domain/TagFolderIdRekey.kt`, wired as `KERYX_SCHEMA_CALLBACKS`
  into every platform's driver and `DatabaseMerger`'s cloud-file migration) then re-keys every tag and folder onto
  the id its name derives from (`IdGenerator.tagId` / `folderId`), recording each move in `ks_id_remap` and the pair
  `(v2_id, id)` in `ks_v2_edge`. Idempotent: running again changes nothing.
- A schema change updates `domain/MergeSchema.EXPECTED_SCHEMAS` (checked by `DatabaseMerger.validateSchema`),
  `domain/TransportSchema` (the delta file schema and its migrations) and the capture triggers' column lists in
  lockstep. A new synced table or column gets its merge field group and stamp in the same change: a column in
  neither a group nor a fold rule (`RowFold`: the earliest `created_at`, an article's latest `cached_at` /
  `updated_at`, the greatest non-NULL `v2_id`) diverges between devices. The identity merge's move of ids and the
  references it rewrites is not a fold rule, so a `UNIQUE` column such as `feeds.url` or a reference held as a value
  such as a feed's folder still needs a group.
- A file whose `user_version` is newer than the build's schema is never opened: desktop throws
  `DatabaseTooNewException` (`data/local/DatabaseSchemaGuard.kt`) before writing anything; Apple's `createDriver`
  runs the same guard (`requireSupportedSchemaVersion`) before `NativeSqliteDriver` opens the file, and
  `KeryxSdk.start()` unwraps it (`findDatabaseTooNew`) so it reaches Swift as a thrown error; Android's open helper
  refuses a downgrade by default.

## Table List

`feeds` / `feed_fetch_state` / `articles` / `tags` / `feed_tags` / `folders` / `global_settings` / `sync_state` /
the sync bookkeeping tables / `articles_fts` (virtual).

### feeds

`id`(PK, UUID), `url`(UNIQUE), `site_url`, `title`, `description`, `favicon_url`,
`custom_title`, `folder_id`(FK→folders, nullable),
`deleted_at`, `updated_at`, `created_at`, `sort_order`, `folder_updated_at`(nullable),
`sort_order_updated_at`(nullable), `custom_title_updated_at`(nullable), `deleted_updated_at`(nullable).

- `url` is the unique key for a subscription but not the primary key (so the same feed can be treated as the same entity even if the URL changes).
- `id` is deterministically generated from (redirect-resolved) `url` as **UUIDv5** at subscription time (`IdGenerator.feedId`). The same feed gets the same id on all devices, so sync merge (`feeds` matched by `id`) can converge independently subscribed feeds, and article ids (derived from `feed_id`) also match. Re-subscribing to an existing URL reuses the existing id. A new subscription takes a random id (`IdGenerator.newId`) instead when the derived id is taken (`feeds.isIdTaken`): held by another URL's row (a feed a permanent redirect has since moved, which an upsert would otherwise rewrite) or mapped away by `ks_id_remap`, so no row ever carries an id a write would resolve onto another feed. The choice is made from the subscribe transaction's own reads.
- **A feed's id can move.** A permanent redirect keeps the id, so a feed subscribed anew at a moved feed's URL holds that URL under another id. Two feed ids that held one URL are an identity edge (`ks_feed_edge`), and a sync merge — or a refresh whose same-host permanent redirect lands on another feed's URL — moves every feed of the identity onto its canonical id (the smallest id), together with its articles, tag links, fetch state and raw folder assignment, records the move in `ks_id_remap` (kind `feed`) and deletes the old row (see "Identities of feeds and articles" in [sync-architecture.md](sync-architecture.md)). Writes that resolve a feed id ("Ids can move" above): `feeds.sq`: `softDelete`, `stampResubscribed`, `reviveAfterMerge`, `updateCustomTitle`, `updateFaviconUrlIfMissing`, `updateContent`, `updateUrl`, `recordRedirectEdge`, `updateFolder`, `updateSortOrder`, `updateFolderAndSortOrder`; `feed_fetch_state.sq`: `upsertValidators`, `incrementErrorCount`, `resetErrorCount`, `markGone`; `feed_tags.sq`: `upsert`; `articles.sq`: `insert`, `insertIfAbsent`, `markAllReadByFeed` (and the list query `watchByFeed`). `feeds.resolveId` (`FeedRepository.resolveFeedId`) is the same resolution as a read, for a saved feed filter restored before the published re-key map has loaded and a refresh of a row rendered before the move. `feeds.getByIdResolved` (a refresh by id) and `feeds.groupForMove` (`moveFeed`'s destination group) resolve and read the row in one statement, so a merge committing in between cannot hand back an id whose row it has just deleted. `feeds.reviveAfterMerge` revives a redirect-merged feed that came out deleted while the user still had either feed, as a stamped re-subscribe.
- `updated_at` is the content group's stamp. The capture trigger does not watch it, so on an existing row it moves only together with a captured change: `upsert` when a column it writes changes, `updateUrl` only when the URL changes (and no other feed holds it), `updateContent` (a refresh's content write) only when site URL, title or description changes. A stamp moved without being sent would beat a peer's later content change here and lose to it there.
- Logical deletion via `deleted_at`. Re-subscribing resets it to NULL.
- `folder_id` is the folder a feed belongs to (1 feed = max 1 folder). This is an independent classification axis from tags (`feed_tags`, many-to-many). `feeds.upsert` (for subscription/refresh) does not touch this column at all; folder assignment changes are only made via `feeds.updateFolder` / `updateFolderAndSortOrder` (so they are not overwritten by subscription/refresh).
- **`folder_id` / `folder_updated_at` are a cache.** The source of truth is the feed's raw assignment in
  `ks_feed_folder_raw` (below) — the folder id and stamp as the winning version wrote them, even when that folder is
  soft-deleted: `updateFolder` / `updateFolderAndSortOrder` write it, the merge records into it, a send carries it.
  The raw value is never rewritten (not mapped onto a canonical id, not replaced when this device holds no row for
  the folder), so a tie is settled by the same values everywhere (see "Merge" in
  [sync-architecture.md](sync-architecture.md)); only a pre-delta file's orphan reference is recorded as NULL. The
  view `ks_feed_folder_resolved` resolves `folder_id` — the raw id mapped one hop through `ks_id_remap`, while that
  folder exists and is alive, else NULL — and `folder_updated_at` is the raw stamp; triggers rewrite both in the same
  statement whenever the raw row, a folder (insert, delete, revival) or a folder entry of `ks_id_remap` changes. So
  a feed assigned to a deleted folder shows as "no folder" and is back in it when the folder is revived, if its raw
  assignment still names it (deleting a folder also moves its feeds to "no folder", see "folders"). The capture
  trigger ignores these derived columns and captures the raw change. `updateFolder` writes the feeds row first, so
  its FOREIGN KEY still rejects a folder that does not exist.
- `folder_updated_at` / `sort_order_updated_at` / `custom_title_updated_at` / `deleted_updated_at` are the
  **per-field stamps of the user-edited fields** (folder assignment, sort order, manual rename, subscription state),
  each last-write-wins on its own in the merge, kept apart from the content `updated_at` so another device's refresh
  cannot undo a manual edit. Only the query editing a field stamps it; `upsert` (refresh) touches none, except that
  a re-subscribe stamps `sort_order_updated_at` with its new end-of-group `sort_order`. NULL means "no such event"
  (distinct from "happened at time 0"). Unsubscription is `softDelete`; re-subscription stamps `deleted_updated_at`
  through `stampResubscribed` inside `subscribeFeed`.

### feed_fetch_state (device-local, non-sync)

`feed_id`(PK, FK→feeds), `etag`, `last_modified`, `error_count`(default 0), `last_error`.

- What this device learned the last time it fetched the feed. It is never synced: another device's validators
  (`etag` / `last_modified`) would make this device send a conditional request for content it never fetched, and an
  error belongs to the device that saw it. A row is created on the first fetch; a feed without one is treated as
  "never fetched, no errors".
- The validators belong to the url they were fetched from: **a change of the feed's `url` drops them** (trigger
  `ks_fetch_state_validators_url_change`; `error_count` and `last_error` stay), whatever changed it (a merge, a feed
  identity merge, a permanent redirect), so the next fetch is unconditional. A refresh stores its validators after
  its own url write and any redirect merge, and only while the row still holds the url they were fetched from
  (`upsertValidators` checks it in the statement), since a merge may have moved the feed while the fetch was out.
- The feed list flags a feed as erroring whenever `error_count > 0` (or the feed is gone, see below) — that is,
  when fetching it failed **on this device**. `FEED_TIMEOUT_RETRY_COUNT` is a separate, unrelated constant — the
  fetch-attempt retry budget `FeedFetcher` spends before giving up on a single fetch (`core/Constants.kt`).
- `last_error` holds the last failed fetch's raw error text, or, for a 410 Gone feed, the fixed internal marker
  `FEED_ERROR_REASON_GONE` (`"gone"`, written by `markGone`). A 410 deliberately does not bump `error_count` (it is
  permanent, not a retry candidate), so the marker is the only signal the feed is gone and what makes the feed list
  flag it (with its own localized tooltip; the column value is never shown). `resetErrorCount` clears it on the next
  successful fetch.

### articles

`id`(PK), `feed_id`(FK→feeds), `guid`, `url`, `title`, `summary`, `content`, `author`,
`published_at`, `thumbnail_url`, `is_read`, `read_at`, `is_starred`, `starred_at`, `cached_at`,
`search_text`, `updated_at`, `created_at`, `deleted_at`, `deleted_updated_at`, `body_updated_at`(nullable).
`UNIQUE(feed_id, guid)`.
Indexes: `feed_id`, `is_read`, `is_starred`, and a composite `(published_at DESC, created_at DESC, id DESC)` for list ordering.

- `id` is deterministically generated from `(feed_id, guid)` as **UUIDv5** (`IdGenerator.articleId`). The same article gets the same ID on all devices, so sync merge (articles matched by `id`) can propagate read/star states via last-write-wins. Existing rows keep their id via `insert`'s `ON CONFLICT(feed_id, guid)` (`insertIfAbsent` leaves them as they are) — deterministic generation only applies to new rows.
- **An article's id can move.** When a feed moves onto its identity's canonical id, each of its articles is keyed by `(canonical feed id, guid)` and moves onto the smallest id of that key; of several rows of one key the one with the largest rowid survives (the others are folded into it and deleted), keeping its rowid. The move is recorded in `ks_id_remap` (kind `article`). Resolving writes: `updateReadStatus`, `updateReadStatusByIds` (as a set), `updateStarStatus`; `insert` / `insertIfAbsent` resolve the feed id and leave the article id as given, since an id moved away belongs to an article whose key the moved row now has, so the insert hits the conflict target. `resolveId` / `getByIdResolved` resolve an id held across time, and `movedIdsIn` / `rekeysOnto` tell which of a set of ids moved, and which ids moves landed on (`HomeViewModel`, see "Id re-keys" in [app-architecture.md](app-architecture.md)).
- Read conflict resolution is last-write-wins via `read_at`; the star is last-write-wins via `starred_at`, a group of its own, independent of the deletion (below). Both are stamped only when the state actually changes (`updateReadStatus` / `updateStarStatus` are guarded on it), so re-opening an already-read article does not move them.
- `body_updated_at` is the body's own stamp — for `content`, `summary`, `title`, `url`, `author`, `published_at`
  and `thumbnail_url`, which the merge takes together from one version. `insert` / `insertIfAbsent` set it on a new
  row and move it only when a body column actually changes; read, star and deletion writes never touch it, so a
  device that merely opened an article cannot make its older body beat another device's newer one. `updated_at`
  stays the row's generic stamp (moved by every write) and is no merge group's key. The column is nullable only
  because `2.sqm` adds it; every write sets it.
- `content` is displayed in preference to `summary`. If both are NULL, the reader shows a localized "no content" placeholder in place (with a link/button to open the article in the external browser); nothing opens automatically.
- `search_text` = the HTML-stripped plain text of `content` (falling back to `summary`), folded for search by `normalizeForSearch` (full-width ASCII made half-width, then every character case-folded on its own — upper-cased, then lower-cased, so `ς` and `σ` or `ſ` and `s` fold together as in FTS5's case folding; the dotless `ı` stays as it is), or `""` if both are NULL. Computed at insert/update time (`ArticleRepository`, `HtmlText.toSearchText`, which `FtsManager`'s recompute uses too). It is **device-local**: never synced, since it is derived. An article whose body a sync merge filled in or changed is listed in `ks_search_pending`, and its `search_text` is recomputed by the next `FtsManager.indexMissing()` before it indexes anything (a newly inserted one starts as `""`); `indexMissing()` skips rows still listed.
  - **Rows stored unfolded.** Builds before this one stored the plain text unfolded. Such a row is recognized from the
    row itself: the fold leaves no ASCII capital, no full-width ASCII character, and none of the characters it turns
    into a letter whose case forms do not give them back — the Kelvin sign (into `k`), `ſ` (into `s`), `ς`, `İ` and a
    few more (the full set is `FtsManager.UNNORMALIZED_SEARCH_TEXT_CHARS`, derived from the fold) — so a
    `search_text` matching `GLOB '*[A-Z！-～…]*'` (`FtsManager.UNNORMALIZED_SEARCH_TEXT_GLOB`, whose character class
    also lists those characters) is unfolded. Those characters are recognized because neither a 2-character term's
    `LIKE` forms nor FTS5's folding reach them from what the user types. No marker records that the migration is
    done. The daily `rebuildIndex()` folds every such row in a pass of its own, after it recomputes the
    pending rows; that pass never registers a row in `ks_search_pending`, so it never takes a row out of the index (a
    row it cannot fold — its body changed meanwhile, or its conversion failed — keeps its value, stays indexed and is
    tried again by the next rebuild). The first rebuild after the upgrade therefore folds every such row once (rows already equal to their folded value are not touched),
    and the search narrows the body fully once it has run. That rebuild is due once 24 hours have passed since the
    previous one, but runs only at startup or in a periodic background pass, and only while no refresh or sync is
    running, so it can come later — while the app is not running on desktop, between launches on Apple (only a launch
    runs it), while Android defers its background work, or while a refresh is in progress. Until then such a row stays a search candidate
    whatever its body says, so results are already correct. A row whose only unfolded characters are other capitals,
    whose case forms do reach them (Cyrillic or `É`, say), is not recognized; it keeps its earlier value until its body changes, and the search still finds
    it, whatever case the term is typed in (see "articles_fts" below).
  - **Downgrade.** The earlier (released) build asks for every term as typed, without folding its width; its `LIKE`
    and trigram index ignore ASCII case (the trigram index the case of other letters too). So after a downgrade a
    full-width term of any length no longer finds a body that spelled it full-width before it was folded, and a
    2-character term typed with a capital that is not ASCII (`Éa`) no longer finds a body that spelled it so, since
    that `LIKE` does not fold that case. Rows the earlier build writes meanwhile are unfolded; after upgrading again
    they are search candidates whatever their body says until the next daily rebuild folds them.
- **An article is visible while it is not deleted or is starred**: `(deleted_at IS NULL OR is_starred = 1)`,
  decided when it is read. Every list, unread count, search, `aliveFlagsIn` / `idsByFeeds` lookup and mark-all-read
  uses exactly that predicate (`articles.sq`; `data/local/ArticleVisibility.kt` for raw SQL and Kotlin), so a star is
  never lost to a cleanup.
- Logical deletion via `deleted_at` (NULL = not deleted), with `deleted_updated_at` as its own last-write-wins stamp,
  kept apart from `updated_at` so a content refresh or read change cannot clobber a deletion in the merge. Cache
  cleanup (`softDeleteExpired`) is the only **local** originator of a deletion and never deletes a starred article;
  the merge propagates other devices' deletions instead of resurrecting the article from the cloud. The star
  (`is_starred` by `starred_at`) and the deletion are **two independent merge groups** with no rule across them, so
  a row can be both starred and deleted (a star on one device and a cleanup on another, merged in either order, or
  two rows an identity merge folded into one). `2.sqm` records the star of each such row version 2 wrote — which
  version 2 hid — as removed at its deletion, locally and in a pre-delta cloud file the merge migrates alike, so it
  stays hidden after the upgrade. A star touches only its group
  (`updateStarStatus`). Unstarring a row already deleted on this device also stamps an undelete (`deleted_at` NULL,
  `deleted_updated_at` moved forward), so the article stays visible until the next cleanup; unstarring a row that is
  not deleted leaves the deletion alone, so an older deletion from another device arriving afterwards still hides it.
- Rows are never physically removed here, except the surplus rows of one article that a feed identity merge folds
  into the survivor (above). `getByFeedAndGuid` / `getGuidsByFeed` deliberately include deleted rows (a refresh
  must not re-add one), and `insert` / `insertIfAbsent` (feed refresh) never touch `deleted_at`, so a refresh cannot
  revive a deleted article.

### tags / feed_tags

`tags`: `id`(PK), `name`, `color`, `sort_order`, `deleted_at`, `updated_at`, `created_at`,
`name_updated_at`, `color_updated_at`, `sort_order_updated_at`, `v2_id`(nullable).

- `id` is deterministically generated from the creation-time name as **UUIDv5** (`IdGenerator.tagId`,
  case-sensitive, exact). The same tag gets the same id on all devices, so the sync merge (matched by
  id) converges same-named tags created independently on each device into one row. A row keeps its id
  when renamed — so its id is the one its ORIGINAL name derived, and a later creation of that original
  name falls back to a random UUIDv4 (`tags.insertIfNameAbsent` picks between the two in the statement
  itself) rather than colliding.
- **A tag's id can move** (the v2→v3 re-key, a merge's identity step; see "Ids can move" above). Resolving writes:
  `tags.sq` `updateName`, `updateColor`, `softDelete`; `feed_tags.upsert`; `articles.markAllReadByTag`.
  `insertIfNameAbsent` treats an id `ks_id_remap` maps as held, so a new row never takes one and no resolution is
  diverted onto a newly created row.
- `v2_id` is the id the row carried before the v2→v3 re-key (NULL for a row created afterwards). It decides
  nothing itself: `(v2_id, id)` is an identity edge (`ks_v2_edge`), through which the merge moves the rows two
  devices renamed differently before upgrading onto one canonical id — the smallest row id of the identity, never a
  pre-upgrade id (`domain/V2IdentitySql.kt`; "Identities of tags and folders" in
  [sync-architecture.md](sync-architecture.md)). Transport files carry it, and a merge or fold keeps the greatest
  non-NULL value, so every device converges on the same value. Temporary: see "`tags.v2_id` / `folders.v2_id` are
  temporary and must be removed eventually" in [known-issues.md](known-issues.md).
- `name` is **not** UNIQUE (schema version 3 dropped the constraint): same-named rows coexist where a rename
  crosses a same-named creation (the create dialog still warns about duplicates among live rows, `NameValidation`),
  and the UI tells them apart with an ordinal. The non-unique index `tags_name` backs the by-name lookups. Every path
  that resolves a tag by name (creation, reactivation) lands on the one **canonical row** of the name: an alive row
  over a deleted one, then the earliest `created_at`, then the smallest id (`tags.getByName`).
- Name, color and sort order are each last-write-wins by their own stamp (like the user-edited fields of `feeds`),
  so two devices changing different fields of the same tag both keep their change. `updated_at` stamps creation,
  deletion and reactivation.
`feed_tags`: `feed_id` + `tag_id`(composite PK), `deleted_at`, `updated_at`. Tag attach/detach is represented via `deleted_at`.

### folders

`id`(PK), `name`, `sort_order`, `deleted_at`, `updated_at`, `created_at`, `name_updated_at`,
`sort_order_updated_at`, `v2_id`(nullable).

- `id` is deterministically generated from the creation-time name as **UUIDv5**
  (`IdGenerator.folderId`), exactly as `tags.id` is (its own namespace, so a tag and a folder of the
  same name never share an id), with the same fallback to a random id when the derived id is held (or mapped
  in `ks_id_remap`). Writes that resolve a folder id: `folders.sq` `updateName`, `softDelete`, `updateSortOrder`;
  `feeds.sq` `updateFolder`, `updateFolderAndSortOrder`, `getByFolder`, `nextSortOrderInGroup`;
  `articles.markAllReadByFolder`.
- `v2_id`: as `tags.v2_id` (above).
- `name` is **not** UNIQUE (schema version 3 dropped the constraint), for the same reason as `tags.name`: same-named
  rows coexist where a rename crosses a creation, shown with an ordinal, backed by the non-unique index `folders_name`, and every by-name
  lookup lands on the canonical row of the name (see `tags` above and `folders.getByName`).
- Name and sort order are each last-write-wins by their own stamp; `updated_at` stamps creation, deletion and
  reactivation, as for `tags`.
- Independent classification axis from tags. Since 1 feed = max 1 folder (`feeds.folder_id`, not many-to-many), there is no junction table like `feed_tags`.
- When deleting a folder, `FolderRepository.deleteFolder` moves the linked feeds to "no folder" in the same transaction, as an ordinary stamped change of each feed's raw folder assignment (`feeds.updateFolderAndSortOrder`), and then logically deletes the folder itself. The move syncs like any other, so other devices unassign those feeds as well; a feed another device moved into the folder concurrently with the delete keeps its raw assignment and returns to the folder if it is revived (see `feeds` above). The UI (`groupFeedsByFolder`) still treats a feed pointing at a deleted or missing folder defensively as "no folder", for the window before a sync arrives.

### global_settings (KVS, sync target)

`key`(PK), `value`(plain string — an int/boolean encoded as its `toString()`, not JSON), `updated_at`. Known keys:

| Key | Type | Default |
| --- | --- | --- |
| `read_timeout_seconds` | INTEGER | 30 |
| `cache_retention_days` | INTEGER \| "null" | 30 ("null" = unlimited) |
| `article_list_default_unread_only` | boolean | false |

### sync_state (KVS, non-sync)

`key`(PK), `value`. Known keys: `last_synced_at` (Unix millis), `ks_device_id` (this device's sync identity in the
current generation), `ks_generation`, `ks_last_seq` (the last delta this device committed), `ks_attempt` (the file
being sent: number, name, outbox high-water mark, whether it is the full send), `ks_pointer_rev`, `ks_received_at`
(when this device last completed a receive), `ks_bases` (JSON: what this device knows of its generation's bases),
`ks_legacy_stub_rev`, `sync_index_pending` (present from a sync merge's commit until the search index has caught up
with it, so a failed indexing is retried by the next sync). Device-local; cleared (all but `last_synced_at` and
`sync_index_pending`) when the cloud connection is disconnected or switched.

### Sync bookkeeping (device-local, non-sync)

| Table | Content |
| --- | --- |
| `sync_outbox` | `seq`(PK, AUTOINCREMENT), `tbl`, `pk`, `pk2` (`feed_tags` only: the tag id), `heavy` — one row per local change to a synced row, appended by triggers; also one row per identity edge recorded for sending (see the edge tables below): `tbl` `folder_v2_edges` / `tag_v2_edges` (`pk` the pre-upgrade id, `pk2` the row id) or `feed_edges` (`pk` `a`, `pk2` `b`). A receive's merge deletes the entries of a synced row it has made equal to the cloud's, and turns an article's `heavy` entries light once the cloud carries the same body (`OutboxPruneSql`; see "Receiving" in [sync-architecture.md](sync-architecture.md)) |
| `sync_capture` | a single row: `enabled` (recording on while connected), `full_pending` (a full send is due) |
| `sync_merging` | a marker row present only inside a merge transaction, which suppresses recording |
| `sync_applied` | `name`(PK) — cloud files already merged |
| `sync_cursor` | `device`(PK), `seq` — per device, the highest delta number up to which everything is merged |
| `ks_search_pending` | `rowid`(PK) — articles whose `search_text` must be recomputed |
| `ks_search_awaiting_body` | `id`(PK) — articles a merge inserted without a body (a light row), kept out of the search index until one arrives or the daily rebuild indexes them |
| `ks_feed_folder_raw` | `feed_id`(PK), `folder_updated_at`, `folder_id` — per feed, its raw folder assignment, the source of truth of `feeds.folder_id` / `folder_updated_at` (see "feeds"), what the merge ranks raw against raw and what a send carries. One row per feed, created with it (trigger) and filled for existing feeds by `2.sqm`. `folder_id` is kept as written, so it can name an alias of a folder identity this device holds no row for (resolved through `ks_id_remap`), and is NULL only for no folder or a pre-delta file's orphan reference. Kept across joining and disconnect |
| `ks_id_remap` | `kind` + `old_id`(composite PK), `new_id` — every re-key: the id a row had and the id it moved to. `kind` `tag` / `folder`: the v2→v3 re-key (`domain/TagFolderIdRekey.kt`) and a sync merge's move onto the identity's canonical id; `feed` / `article`: a sync or redirect merge's move of a feed, and of each article of the folded feeds, onto its canonical id. A merge records every alias of the identity, including ones only another device's file or an identity edge names (a feed's raw folder assignment can name one). Recorded only through `domain/IdRemapSql.kt`, which folds chains within a kind as it adds a move (`a → b` then `b → c` leaves `a → c`, `b → c`; a move back drops the entry of the id that is live again), so a lookup takes one hop and no row ever carries an old id (`insertIfNameAbsent` and `feeds.isIdTaken` treat a mapped id as held). Writes resolve through it ("Ids can move" above), and the sync merge reads its moves as identity edges too, so an id this device moved away from stays in the identity it moved to. Ids held outside the database follow it — the tag, folder and feed moves are published (`domain/IdRemaps.kt`) to `local_settings.json` and `HomeViewModel`, and an article id is resolved one at a time (`articles.resolveId`): see "Id re-keys" in [app-architecture.md](app-architecture.md). Kept indefinitely, so applying it again is a no-op; empty on a fresh database until something re-keys |
| `ks_v2_edge` | `kind` + `v2_id` + `id`(composite PK) — the identity edges of tags and folders (`kind` `tag` / `folder`): a pre-upgrade id and a row id the row carrying it was re-keyed to. Written by the v2→v3 re-key for every row carrying a `v2_id` and by every merge (the cloud file's edge tables and the `(v2_id, id)` of its and main's rows carrying a `v2_id`). Transport files carry it as `folder_v2_edges` / `tag_v2_edges`; an edge added while capture is on and outside a merge transaction marker is also recorded in `sync_outbox` (trigger `ks_capture_v2_edge_insert`). The canonical id is the smallest row id of the identity ("Identities of tags and folders" in [sync-architecture.md](sync-architecture.md)) |
| `ks_feed_edge` | `a` + `b`(composite PK, `WITHOUT ROWID`) — the identity edges of feeds: two feed ids that held the same `url` at some point, normalized `a < b` by the writers. Written by every merge (the URL collisions it observes between main and the file and inside the file, and a transport file's `feed_edges`) and by a refresh whose same-host permanent redirect lands on another feed's URL (`feeds.recordRedirectEdge`). Transport files carry it as `feed_edges`; every edge added while capture is on is recorded in `sync_outbox` (trigger `ks_capture_feed_edge_insert`) — inside a merge too, unlike every other capture trigger, since whether a device observes a collision depends on arrival order. The canonical id is the smallest (byte-wise) id of the component ("Identities of feeds and articles" in [sync-architecture.md](sync-architecture.md)) |

Both edge tables are grow-only sets — ids connected by edges are one identity — never deleted, and not cleared on
joining or disconnecting (an edge is a fact about two ids, not about the connection); full sends and bases carry
them whole, and an ordinary delta the ones its outbox recorded (plus, when a raw folder assignment it carries
names an alias, the folder edges of that alias's component). Nothing else here, nor `sync_state`,
`feed_fetch_state` or `articles_fts`, ever leaves the device: transport files are built from the synced tables only,
with a feed's `folder_id` / `folder_updated_at` taken from its `ks_feed_folder_raw` row (see "Transport schema" and
"Sending" in [sync-architecture.md](sync-architecture.md)).

### articles_fts (FTS5 virtual table, outside SQLDelight management)

```sql
CREATE VIRTUAL TABLE articles_fts USING fts5(
  title, search_text,
  content='articles', content_rowid='rowid',
  tokenize='trigram'
);
INSERT INTO articles_fts(articles_fts) VALUES('rebuild');
```

External content mode keeps only the index, referencing `articles.search_text` for body text.

- **Never DROP `articles_fts` on the live DB.** It never leaves the device: transport files are built from the
  synced tables only — see "FTS5 Handling" in [sync-architecture.md](sync-architecture.md).
- After feed refresh or sync merge, `FtsManager.indexMissing()` **incrementally indexes only unindexed new
  articles**. Never use a full `'rebuild'` on a hot path — it is `O(total indexed text)` and too heavy to run there.
- Full rebuild (`rebuildIndex()` = `'rebuild'`) runs only in the daily idle pass (`local_settings.lastFtsRebuiltAt`
  24h gate + `ActivityCenter` idle), to rebuild stale existing rows whose body text changed since incremental
  indexing.
- `'rebuild'` is atomic and waits on `busy_timeout`, so a search running concurrently never regresses to zero
  results — as long as the rebuild releases its write lock within `busy_timeout`. A search that waits longer fails
  with `SQLITE_BUSY`, and `ArticleRepository.search` then returns no results (see
  [sync-architecture.md](sync-architecture.md) "FTS5 Handling").

**On startup, `FtsManager.ensureIndexed()` creates the table on first run and backfills any missing rows.**
Android instead calls the cheaper `ensureIndexedIfTableAbsent()` on every process start (`WorkManager` wakeups
included, up to ~96 times/day): once the table exists it is a no-op, rather than re-running `indexMissing()`'s
`O(articles)` scan on every wakeup. The Apple SDK creates the table in `KeryxSdk.start`
(`createTable()`, best effort), so a subscription made before the scene is active has a table to index into, and
`prepareSearchIndex()` backfills once it is.

`tokenize='trigram'` needs SQLite ≥3.34, which AOSP's own SQLite build never provides (it omits
FTS5 entirely, at any API level) — Android's `DatabaseDriverFactory` actual uses a bundled SQLite
instead. See `.claude/rules/android-sqlite-bundling.md` for the rationale and exit criteria.

**The trigram tokenizer produces no tokens for a term under 3 characters** — a `MATCH` against one silently
returns zero rows. Search's minimum term length (`SEARCH_MIN_TERM_LENGTH` in `core/Constants.kt`, 2) is below the
trigram floor (`TRIGRAM_MIN_TERM_LENGTH`, 3), so a 2-character term is matched with a bind-parameterized, escaped
`LIKE '%term%'` over `articles`' title and `search_text`, bypassing `articles_fts` (`data/local/FtsSearch.kt`).

**The search syntax is evaluated in two steps; `articles_fts` itself is unchanged.** `core/SearchQuery.kt`'s
`parseSearchQuery` turns the query into a `SearchQuery` — AND-ed `OrGroup`s of `Term`s plus excluded `Term`s, each
`Term` carrying its text, whether it is a phrase, whether it is `title:`-only and whether it is word-bounded (see
[external-spec.md](external-spec.md) §7 for the syntax). `FtsSearch` then:

1. **Asks SQL for a superset of the matches.** Each term is asked as a substring in every width form it could take
   (`searchVariants`: full-width ASCII made half-width, and — for a term with ASCII — the full-width form as typed,
   in lower case and in upper case), ORed: a 3+-character term as `a.rowid IN (SELECT rowid FROM articles_fts WHERE
   articles_fts MATCH ?)`, every form a quoted FTS5 string (behind the `title :` column filter for a `title:` term),
   so no user input is ever FTS5 syntax; a 2-character term as escaped `LIKE`s. The groups are ANDed, a group's terms
   ORed. A word-bounded term (`AI`) is narrowed to a word boundary — the column is the term, starts with it, ends with
   it or holds it, each time next to a character that is not an ASCII letter or digit (`GLOB`, with the term's own
   metacharacter-free text); a 3+-character one adds this to its `MATCH`. So `AI` no longer pulls in every `said` and
   `MAIL`; Kotlin still decides each candidate. **The title and the body are asked differently**, since the title is
   stored as the feed wrote it and `search_text` folded:
   - **Title**: a 2-character `LIKE` asks every width form; the word-boundary `GLOB` runs on `lower(title)`, and a
     title holding a full-width ASCII letter or digit (Ａ–Ｚ, ａ–ｚ, ０–９), or one of the few other letters the fold turns
     into ASCII but `lower()` leaves (`İ`, the Kelvin sign, `ſ`), stays a candidate, whose width and case only
     Kotlin can judge. Full-width punctuation alone does not: it folds into ASCII punctuation, which the patterns
     already take as a boundary.
   - **Body (`search_text`)**: the `LIKE` and the `GLOB` ask for the folded term alone (a 2-character `LIKE` also for
     every mix of each character's cases — as typed, lower, upper — with its width folded, one of which a row the
     unfolded check misses spells), each
     ORed with `search_text GLOB '*[A-Z！-～…]*'` (the unfolded-row check above, which also lists the characters the
     case forms cannot reach), so a row stored unfolded stays a candidate.
   - The `MATCH` asks every width form either way, and the folded term too, since the tokenizer folds a few letters
     differently from the fold the body is stored in (`İ`). An excluded term is excluded in SQL only when it is not word-bounded, and only with `NOT (… LIKE
   …)` on the live columns — never through the index, which can still hold a row's earlier text until the daily
   rebuild — so SQL never drops an article Kotlin would keep.
2. **Decides each candidate exactly in Kotlin.** `SearchQuery.matches` runs on the candidate's `title` and
   `search_text` folded by `normalizeForSearch` (full-width ASCII U+FF01–U+FF5E to half-width, then each character
   case-folded as above, keeping the length), honoring word boundaries (a word-bounded term's neighbors must not be ASCII
   letters or digits) and title-only terms; a phrase never matches across title and body. Highlighting
   (`markTerms`) marks the positive terms the same way.

When the query has AND groups of a single positive 3+-character term, results are joined on those terms' `MATCH`
(at most `SEARCH_MAX_RANK_TERMS`, 64) and ordered by FTS rank; otherwise by `published_at DESC, created_at DESC, id
DESC` — that is, by relevance when at least one 3+-character term is not in an `OR` group.
A query whose positive terms are all 2 characters has no index to narrow it, so it stops at
`SEARCH_FALLBACK_RESULT_LIMIT` (200) matches — the rows the scope's `WHERE` returns that pass the Kotlin check are
counted, and the cursor is read only that far. The body is read and folded only when a term that is not `title:` needs
it; a query of `title:` terms alone does not select `search_text` at all.
The SQL binds at most `SEARCH_MAX_BOUND_PARAMETERS` (500) values, keeping clear of the lowest bound-parameter limit
(999) and of SQLite's expression depth limit; a group or exclusion that would go over it is left out of the SQL
(the candidates stay a superset) and checked in Kotlin only.

Known gaps, documented in [external-spec.md](external-spec.md) §7, all in the title only (the body is stored folded,
so a folded term finds it): text mixing widths within one term (「ＡI」) is not found, and a 2-character term keeps
`LIKE`'s ASCII-only case folding (so the case of other letters, full-width ones included, must match one of the asked
forms) — SQL would not return those candidates for Kotlin to accept. Half-width katakana is not folded anywhere. A body
an earlier build stored unfolded can still miss a 3+-character term written there in mixed widths, since the `MATCH`
asks only whole width forms, or written with `İ`, which the tokenizer does not fold, until the daily rebuild folds it.

**Search is scoped to the selected `ArticleFilter`.** `FtsSearch.search(rawQuery, scope)` appends
`articleScopeSql`'s `WHERE` fragment, matching row for row what the corresponding `articles.sq` list query shows
for that filter (its asymmetries included — see "Search is orthogonal to `ArticleFilter`" in
[app-architecture.md](app-architecture.md), which also covers which scope `HomeViewModel` passes). The scope is an
`EXISTS (...)` predicate, binding at most one parameter however many feeds it spans, and
`SEARCH_FALLBACK_RESULT_LIMIT` applies within the scope, so an unrelated feed's hits never fill the cap.

## local_settings.json (outside keryx.db, non-sync)

Location: directly under the app data directory (`AppDirs.appDataDir()`. macOS: `~/Library/Application Support/Keryx`).
Setup completion = file exists.

| Key | Type | Default |
| --- | --- | --- |
| `themeMode` | string | "system" |
| `fontSizeScale` | number | 1.0 |
| `refreshIntervalMinutes` | int | 30 |
| `startMinimized` | boolean | false |
| `cloudStorageType` | string\|null (`"dropbox"` / `"google_drive"` / `"onedrive"` / null=local only. `CloudStorageType.id`) | null |
| `notificationEnabled` | boolean | true |
| `lastCacheCleanupAt` | int\|null | null |
| `lastFtsRebuiltAt` | int\|null | null (24h gate for FTS full rebuild. Updated by daily heal) |
| `updateCheckIntervalHours` | int | 24 |
| `lastUpdateCheckAt` | int\|null | null |
| `windowWidth` / `windowHeight` / `windowX` / `windowY` | number\|null | null (the window's floating-state bounds, independent of `windowPlacement` — this is what a maximized/fullscreen window restores to once un-maximized) |
| `windowPlacement` | string | "floating" ("floating" \| "maximized" \| "fullscreen"; an unrecognized value restores as floating) |
| `feedListPaneWidth` / `articleListPaneWidth` | number | 260 / 360 |
| `collapsedFolderIds` | string[] | `[]` (folders default to *expanded*, so only the collapsed ones are tracked) |
| `expandedTagIds` | string[] | `[]` (tags are the opposite — they default to *collapsed*, keeping the sidebar short) |
| `lastFilter` | string\|null | null |
| `lastArticleId` | string\|null | null |
| `lastFocusedPane` | string\|null | null |
| `lastUnreadOnly` | boolean\|null | null (the article list's All/Unread mode; its Starred mode is session-only and never saved) |
| `lastUnreadOnlyStarred` | boolean\|null | null (scoped to the Starred filter alone, independent of `lastUnreadOnly`) |
| `lastNewestFirst` | boolean\|null | null |
| `appMenuBarVisible` | boolean\|null | null (Linux KDE Global Menu: null=auto (shown until `RegisterWindow` succeeds, then hidden); true/false=explicit override via Ctrl+M / the exported "Show Menu Bar" checkbox. No effect where no `com.canonical.AppMenu.Registrar` is present) |
| `meteredSyncMode` | string\|null | "deltas_only" (how much automatic cloud sync may do on a metered network: `"never"`, `"deltas_only"` (changes only; stops before a bulk transfer) or `"always"`. Offered only on Android and iOS; never overrides the OS's Data Saver / Low Data Mode — see "Network Gate" in [sync-architecture.md](sync-architecture.md). A string, not an enum, so a value a later build adds does not fail an older build's decode of the whole file. A new install starts at `"deltas_only"`; a file without the key is migrated from `syncOnMeteredNetwork` on load (`LocalSettingsStore.load`): true → `"always"`, otherwise → `"never"`, as is an unknown value. Trade-off: `"deltas_only"` is stored with `syncOnMeteredNetwork` false, so selecting it, downgrading and upgrading again brings it back as `"never"` (the safe side)) |
| `syncOnMeteredNetwork` | boolean | false (the legacy on/off form of `meteredSyncMode`, read only when that holds no known value. Still written, as `meteredSyncMode == "always"`, so a downgraded build that reads only this key stays on the safe side) |
| `faviconMissedAt` | object (feed id → Unix ms) | `{}` (when a refresh's favicon lookup last found none for a feed; that feed is not looked up again for `FAVICON_RETRY_INTERVAL_MS` (24 h). Entries older than that are dropped whenever one is added. Device-local, not synced) |

## Cache Cleanup

Based on `cache_retention_days`, runs in the background at startup if 24+ hours have passed since the last cleanup. Starred articles and the latest 10 articles per feed are preserved regardless of retention period (a starred article that another device's cleanup deleted stays visible all the same, see `articles` above). If `null` (unlimited), cleanup is skipped. Cleanup **soft-deletes** (stamps `articles.deleted_at` / `deleted_updated_at`) rather than physically removing rows, so the deletion propagates via the sync merge instead of being resurrected from the cloud. Physical reclamation of old tombstones is future work.

Cleanup decides by `cached_at` (the last time the article was seen in its feed). Sync carries a `cached_at` change
only when its day changes, so a device that does not refresh a feed itself can see another device's `cached_at` up to
about a day late, and may clean up an unstarred article at the edge of the retention period up to a day earlier than
when every sync carried the exact value. The starred and latest-10 protections are unaffected.

## Favicon / Thumbnail

Image binaries are not stored in the DB; only URLs are kept (non-sync target). Favicons are displayed (Coil3 `AsyncImage`); article thumbnail (`thumbnail_url`) display is still omitted in α.
