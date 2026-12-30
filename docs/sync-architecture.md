# Keryx Sync Architecture

[日本語](sync-architecture.ja.md)

Target: cloud sync (Dropbox / OneDrive / Google Drive / Nextcloud). Implementation is in `domain/SyncRepository.kt`
(scheduling, gates, user-facing state), `domain/DeltaSync.kt` (the flow below), `domain/DeltaSyncModels.kt` (its value types),
`domain/SyncDownloadCache.kt` (downloads kept until they are merged), `domain/SyncPointer.kt`,
`domain/TransportCoverage.kt` (what a base covers, the base cache, the recorded send), `domain/LegacyCloudFile.kt` (the
pre-delta migration and the legacy watch), `domain/MergeSql.kt`,
`domain/ReduceSql.kt`, `domain/TransportSchema.kt`, `domain/MergeFailureClassifier.kt`, `domain/MergeSchema.kt`,
`domain/DeltaExportSql.kt`, `domain/BodyUploader.kt` / `domain/BodyFetcher.kt` (body files), `domain/TagFolderIdRekey.kt` (the v2→v3 tag/folder id re-key), `platform/DatabaseMerger`, `platform/DeltaExporter`, `platform/BaseExporter`, `platform/BodyFiles`,
`platform/TransportFiles`.

## Design Philosophy

- **Delta sync.** Each device appends only the changes it made itself to the cloud, as small immutable delta files;
  every other device merges them. Once enough deltas have accumulated, any device folds them into a full snapshot
  (a *base*). Nothing is ever re-uploaded just because it exists: a sync where nothing changed transfers no payload.
- **No limit on the total.** What is sent is split into files of a few MiB ("Splitting"), so how much the library holds is
  bounded by the user's cloud storage, not by what one upload or one file may be — except that two things are not cut, a single row and the
  directory of a base, each of which has to fit into one file ("Splitting", which gives the limits). An article's row and its text
  (its *body*) are kept in different files, so a device need not download the bodies it does not show.
- **State-based, not operation-based.** A delta carries the *current state* of each changed row, with its
  per-field last-write-wins stamps — never "star article X" as an operation. The merge is per-field-group
  last-write-wins, so it is **idempotent** (applying a file twice changes nothing), **commutative** (the order files
  arrive in does not matter) and **associative** (merging files one by one or after folding them together gives the
  same result). Duplicate files, files arriving out of order, and re-applying a file after a crash are therefore all
  harmless — the rest of this document relies on that.
  This holds where one thing is held under different ids or references, too:
  - A feed's folder assignment is stored raw, and `feeds.folder_id` is a cache resolved from it and the folders'
    final state, so a feed assigned to a folder across the folder's deletion and revival ends the same everywhere
    (see "Merge").
  - Tag and folder ids are name-derived (`IdGenerator.tagId` / `folderId`, re-keyed once by the v2→v3 migration), so
    the same name created on two devices carries the same id and the merge matches tags and folders by id alone. A row
    re-keyed by that migration also keeps its pre-upgrade id in `v2_id`; rows renamed differently on two devices
    before they upgraded are linked by that shared id as one identity, and every merge moves both sides onto the
    identity's canonical id — the smallest row id of the identity, never a pre-upgrade id — so the id a device keeps
    never depends on the order files arrived in.
  - Feeds that held one URL under different ids are one feed ("Identities of feeds and articles" under "Merge").
    Whether a device observes such a collision can depend on the order files arrive in — on one device a feed may
    move off a URL before the other takes it, on another not — so which device discovers an identity, and when, can
    differ. But every collision observed is recorded as an identity edge and sent to every other device (from inside
    a merge too), edges are only ever unioned, and the canonical id depends on the set of edges alone, so once the
    same edges have arrived every device ends in the same state. Nothing is lost: the articles, read and star state
    and tag links of both feeds end on the canonical feed. The merged feed takes each field from the newer version,
    so it can come out in the other feed's folder (or, by a newer unsubscribe, unsubscribed). A collision no device
    ever observes — both feeds always seen holding the URL at different times — is missed everywhere: every device keeps
    the two feeds apart in the same way, and nothing is lost (see "Sync: a feed identity collision no device observes
    leaves two feeds" in [known-issues.md](known-issues.md)).
- **No data is lost by a sync.** A merge, fold or garbage collection never removes a row, a field value, an article
  body or a link (tag attachment, folder assignment) unless its field group's own rule supersedes it — last-write-wins,
  or an article body's precedence of `content` (a version with `content` beats one with only a `summary`, and `summary`
  is dropped once there is `content`) — or an explicit fold rule (`RowFold`: the earliest `created_at`, an article's
  latest `cached_at` / `updated_at` / `deleted_cached_at`, the greatest non-NULL `v2_id`) takes the other version's value — or a logical
  deletion removes it. Losing a concurrent write to such a rule is not a loss; a row, child row or value that no rule supersedes disappearing from any device is. The
  body of a deleted article is kept as well, in the cloud too and with no time limit, since the article can be seen again ("Bodies"). Identity merges (feeds, articles, tags, folders) move
  children onto the surviving id instead of dropping them.
- **Eventual consistency.** Sync guarantees eventual consistency, defined as three requirements that every change
  to sync must keep together. A change that cannot keep one of them needs the user's approval and an entry in
  [known-issues.md](known-issues.md) saying what a real fix would need.
  1. **Convergence.** Two devices that have merged the same set of changes hold the same state, whatever order the
     files arrived in, however often one was received, and whether they were merged one by one or as a fold. This is
     *strong eventual consistency*: it needs no coordination between devices, only merge and fold statements that are
     idempotent, commutative and associative ("Conditions every merge rule must meet" under "Merge"; checked by
     `SyncAlgebraTest`). What "the same state" covers is set out below.
  2. **Delivery.** Every change is at every moment in some delta or base in the cloud ("No change is ever
     unreachable" below) and reaches, in the end, every device that keeps syncing.
  3. **Progress.** No sync is left permanently unable to move on: convergence may be delayed, never given up ("When
     guarantees and costs pull apart", (2)).

  Together they mean: as long as every device keeps syncing, the cloud storage offers the baseline ("Only what every cloud
  storage offers"), and no device holds a local change it has not yet sent, every device ends with the same data and
  the same display. Causal consistency is not claimed — changes to different items can arrive in any order (an
  article's read state before its body, say); the ordering sync does guarantee for overwrites of one field is set out
  in "Clock differences between devices". Known defects that break delivery are recorded in [known-issues.md](known-issues.md), among them changes sent into a
  left generation that no device carries over
  ([known-issues.md](known-issues.md#delta-sync-a-delta-reaching-a-left-generation-after-its-grace-period-is-not-carried-over)).

  The same state: once the same files have been merged — including
  the deltas that carry the identity edges merges discovered (see the feeds bullet above) — every device holds the same synced rows, and everything a user sees that derives from them — names, the sort order of feeds, folders and tags,
  folder assignment, the numbering of same-named rows — is identical. No row exists on only some devices and no name
  differs between devices. Device-local data (fetch state, the search index, `local_settings.json`) never feeds a synced
  value or what is displayed from synced data; the feed list's fetch-problem indicator, search results and view
  preferences such as the article list's sort direction are per-device, outside this guarantee. An identity collision
  no device ever observes does not break this either: every device keeps both feeds (see the feeds bullet above).
- **Clock differences between devices.** A last-write-wins stamp is the writing device's own clock, but a local
  write stamps `MAX(now, previous + 1)` (see [db-schema.md](db-schema.md)), so a device that has received another's
  value always stamps its next change above it: a change made after seeing a value wins over it however far that
  device's clock runs behind. Two changes to the same field made without seeing each other are ordered by their
  stamps, not by real time — and on an equal stamp (both clocks behind the stamp they already held, say) by their
  values, as every last-write-wins tie is (`SyncLww`) — so one made later in real time on a slower clock can lose; every device settles on the same side,
  and this is a last-write-wins outcome, not a loss. Ordering such changes by real time would need a clock every
  device shares, which the providers do not offer. A delta's age, which decides when it is garbage-collected and
  which bases imply it, is judged by the cloud storage's clock as well as the writer's ("Bases and Garbage
  Collection"), so a device's clock running behind does not make its deltas look old.
- **Only local changes are sent.** A change that arrived through a merge is never re-sent, so changes do not echo
  back and forth between devices. The one exception is a feed identity edge a merge discovers (a URL collision
  between main and the file): it is recorded for sending even inside the merge, since another device may never
  observe it itself (see "Identities of feeds and articles"). An edge is added only once per device, so it does not
  echo either. Nor is a local change sent once a merge has made it redundant — overwritten by a newer version, or
  matched by the same one — since the cloud already carries what it would say (see "Receiving", step 4).
- **No change is ever unreachable.** Every change is, at every moment, in at least one delta file or base in the
  cloud. Files are deleted only under the garbage-collection rules that keep this true (see "Bases and Garbage
  Collection").
- **Only what every cloud storage offers.** The guarantees above — no data is lost, every device ends with the same
  data, no change is unreachable — rest only on what any cloud storage can be assumed to offer: creating, overwriting,
  reading and deleting a file by its path, listing a folder, a per-file revision identifier that changes whenever the
  content does, and the file's server-side modification time. A storage whose modification time cannot be read only
  keeps old generations and archives instead of deleting them (see "Stale Generations and Archives"); no guarantee
  is weakened. The baseline's weaknesses are assumed too: a listing or a lookup by name can lag behind a write, and
  one path can end up holding two files. Atomic compare-and-set (overwrite only while the revision matches), exclusive
  create (fail when the name exists), locks, transactions across files, strong consistency, reserved ids or
  idempotency keys, and undocumented behavior are not part of the baseline, even where a provider offers them. A
  provider-specific capability may be used to narrow a race's window, to save transfers or requests, to notice a
  problem sooner, or to clear away what the baseline's weaknesses left behind (Google Drive's duplicate pointer, deleted
  by id — "What" under "Stale Generations and Archives"), but never as the sole ground of a guarantee: the guarantee must hold without it, and when it
  behaves other than expected. The pointer's revision-checked write (Dropbox's `rev` with `strict_conflict`, the
  `If-Match` of OneDrive and Nextcloud) and Google Drive's reserved id for the pointer's creation
  (`files.generateIds`) are such double guards: a pointer write that created a pointer removed meanwhile, or overwrote
  another device's unnoticed, still names in `"replaced"` only the generation its writer saw ("Cloud File
  Structure"), and a creation the reservation cannot settle goes as one without it did, which loses nothing ("Google
  Drive: an upload can overwrite another device's upload unnoticed" in [known-issues.md](known-issues.md)). Where a
  guarantee still rests on a capability outside the baseline, that is a defect, recorded in
  [known-issues.md](known-issues.md) with what a real fix would need — today the pre-delta `keryx.db.gz` stub on
  Google Drive (the same entry). Nor is a `create`'s "already exists" answer taken on its own word: a storage can give
  it having written nothing (a lock, a refused write), so whatever counts a file as there on such an answer confirms it
  with a lookup by name first ("Sending", step 3; a retirement marker in "Stale Generations and Archives"), or, like a
  fold's base, deletes nothing on its account before such a lookup ("Bases and Garbage Collection").
- **When guarantees and costs pull apart, no data lost comes first.** Where a design choice cannot have everything,
  it is decided in this order: (1) no data is lost; (2) every device ends with the same data (eventual consistency) — later, if need be, but
  certainly once whatever held it up is gone; (3) everything else — cloud storage used, transfers and requests, speed,
  how soon devices converge or old files go, and the simplicity of the code. The second gives way to the first only in
  time, never for good: keeping data by leaving a sync unable ever to move on solves nothing. Not a loss in this
  sense: a value superseded by its field group's own rule or a fold rule, or removed by a logical deletion (see "No
  data is lost by a sync"), and data the user asked to discard after a confirmation — a reset of the cloud sync data.
  When in doubt, the choice that cannot lose anything wins; only between choices that both lose nothing do (2) and
  (3) decide. Choices made this way: an old generation or archive whose age cannot be told is kept rather than deleted
  ("Stale Generations and Archives"); a device receives from its generation before leaving it, at the cost of a
  download ("Never pointed at again"); a file that
  cannot be downloaded keeps the device in its generation for a day, and is asked for afterwards for as long as it is there
  ("Never pointed at again").
- **The transport files are SQLite** (gzip-compressed), in a dedicated *transport schema* — the synced tables and
  columns only, with no UNIQUE or foreign-key constraints, plus a few metadata tables. The merge attaches them with
  `ATTACH DATABASE`, as before.
- **The database is never held in memory.** `CloudStorage` moves files by local path — `download(path, destPath)`
  streams the response body straight to disk, `upload`/`create` stream the file straight onto the wire — so peak
  memory is a fixed handful of 64 KB buffers per transfer in flight (at most `KS_DOWNLOAD_CONCURRENCY` of them
  at once, see "Receiving"). The shared streaming helpers live in `data/cloud/CloudFileTransfer.kt`
  (on `kotlinx-io`, in `commonMain`). A body that ends early — the connection failed, or fewer bytes came than the
  response's `Content-Length` — is a transient failure, never a shorter file.

## Cloud File Structure

Names are flat: Google Drive, OneDrive and Nextcloud address files by basename only, so the kind of each file is
encoded in its name rather than in a folder.

```bash
/keryx-sync.json                                     ← pointer: {"format":4,"generation":"<genId>"} (plus "created":true when a first device created it where none was, or "replaced":"<genId>"|null when a reset or self-repair wrote it, and "discarded":[…] carrying earlier resets' discards); updated with a revision check
/ks-<gen>-b-<dev>-<n>-<createdAt>-<hash>.db.gz       ← base: every synced row folded together (immutable)
/ks-<gen>-d-<dev>-<seq>-<createdAt>-<hash>.db.gz     ← delta: device <dev>'s <seq>-th batch of changes (immutable)
/ks-<gen>-s-<dev>-<n>-<createdAt>-<hash>.db.gz       ← segment: a part of a base, holding article rows (immutable)
/ks-p-<createdAt>-<pieces>-<hash>.db.gz              ← body file: article bodies by their hash, of no generation (immutable)
/ks-p-<createdAt>-<pieces>-<hash>-unusable.json      ← marks the body file of that name as damaged ("Bodies")
/keryx.db.gz                                         ← after migration: a stub whose user_version is 1000 (see "Migration")
/ks-<gen>-v4-retired.json                            ← retirement marker: empty; generation <gen> is never pointed at again
/ks-<gen>-<new>-v4-retired.json                      ← retirement marker placed by a reset that replaced <gen> by <new>
/ks-<gen>-<into>-<hash>-v4-received.json             ← receipt marker: the files of <gen> — an orphaned generation, or one this device left after receiving from it or moved from — named in its body ({"files":[…]}, <hash> its hash) were received and sent into <into> ("Orphaned generations")
/ks-<gen>-retired.json, /ks-<gen>-<new>-retired.json ← the same markers as an earlier build (transport format 3) places them
/keryx-archive-YYYYMMDD-HHMMSS-<id>.db.gz.bak        ← archive of the pre-delta file; <id> a new UUID (a later sync deletes it once it is 30 days old)
/keryx-YYYYMMDD-HHMMSS[-N].db.gz.bak                 ← archive made by an earlier build, or a file renamed by a reset (kept)
```

- `<gen>` is the current **generation**, named by the pointer. A cloud-data reset starts a new generation; files of
  older generations are never read again; those retired by this build or a later one stay as an archive for 30 days (see
  "Stale Generations and Archives").
- The pointer's optional `"created":true` says it was created where no pointer was in place (step 1's no-pointer
  case: a generation's first device, or a device replacing its own generation — "Never pointed at again" under "Stale
  Generations and Archives"), not written by a reset (over another pointer, or where it found none) or a self-repair,
  which never carry it. A
  device leaving a generation of its own for a pointer that carries it receives from that generation first, since no
  reset retired it (step 1). It stays until the next reset or self-repair rewrites the pointer. Only the JSON boolean
  `true` counts; a missing field or any other value reads as not created. It was added without a format change (format
  3 then): every build since delta sync (v0.30.0) ignores fields it does not know, so an earlier build reads such a
  pointer as before; this build writes it only in format 4, which an earlier build does not read ("Moving from
  transport format 3").
- The pointer's optional `"replaced"` names the generation a reset replaced when it wrote the pointer over another one
  with a revision check (`"replaced":"<genId>"`), or is JSON `null` when that generation could not be told — the
  pointer it replaced could not be read — and always for a self-repair, which receives from the generation it replaces
  before leaving it, so every device in it does the same ("Self-repair" under "Stale Generations and Archives"). A
  pointer a reset creates where it found none carries it too: the reset's own generation when a pointer is known to
  have named it (the known pointer revision), else `null` — so a device in a generation the reset never saw (one another device
  created while no pointer was in place) receives from its own before leaving it, as for an overwritten pointer. Only a
  pointer a generation's first device creates (`"created":true`) never carries it. A device leaving a generation of its own for a pointer whose `"replaced"` names that very
  generation leaves it without a receive, as a reset discards the cloud data; for any other value it receives from its
  generation first, as for `"created":true` (step 1). This holds whatever the write did: a revision-checked write that
  created a pointer removed meanwhile (on a storage that does not refuse it), or overwrote another device's write
  unnoticed (Google Drive), still names only the generation its writer saw, so a device in a generation that writer
  never saw receives from it before leaving. A string that is not a generation id reads as unknown, like `null`; a
  missing field (an earlier build's reset) reads as before — as replacing whatever generation the reader is in. It was
  added without a format change either, and an earlier build ignores the field, as it does `"created"`.
- The pointer's optional `"discarded"` carries every earlier reset's discard the pointer's lineage has recorded:
  `[{"generation":"<X>","replacedBy":"<P>"}, …]`, each pair a generation `<X>` a reset discarded when it replaced it by
  `<P>` — the pair that reset's marker `ks-<X>-<P>-v4-retired.json` names. Every write of this build that replaces a
  pointer it has read — a reset, a self-repair, a move from transport format 3 — writes that pointer's list again, plus
  the pointer's own `"replaced"` pair when it names a generation, and a creation (which read no pointer) carries none.
  The list is trimmed only when the pointer would exceed `SYNC_POINTER_DISCARDED_TRIM_BYTES` (half of
  `SYNC_POINTER_MAX_BYTES`, the largest pointer read): the write then drops the oldest entries whose marker
  `ks-<X>-<P>-v4-retired.json` a lookup by name finds — the confirmation a conflicting marker creation takes — until it
  fits, and keeps every entry a lookup finds absent, wherever it is in the list. With too few entries confirmed, the
  list stays past the threshold and grows by one entry per reset (about 110 bytes each), but never past
  `SYNC_POINTER_MAX_BYTES`: should the pointer still exceed it, the write retires the oldest entries left one by one —
  places the pair's marker the way any retirement marker is placed (written, or found by name after a conflict) — and
  drops each once its marker is in place, until the pointer fits; the generation then goes the usual way, its files
  deleted about 30 days after that marker. An entry naming the generation the new pointer names, or the one the pointer being replaced names, is never
  retired: should the write then fail, the live pointer would name a marked generation, and every device would repair
  it unasked.
  A failed lookup, or a marker that cannot be placed or confirmed, is never taken as an absence: the write fails
  before anything is uploaded and the next sync tries again, and a pointer whose content would still exceed
  `SYNC_POINTER_MAX_BYTES` is never written. A dropped entry's generation is then kept from being taken up by its
  marker alone, as before the list existed (see
  [known-issues.md](known-issues.md#delta-sync-a-resets-discard-can-be-undone-when-its-pointer-is-replaced-unread)).
  `"replaced"` names only the generation the last write replaced, so without the list the discard
  of a reset two writes back would be recorded in the cloud by its marker alone ("Orphaned generations" under "Stale
  Generations and Archives"). An entry that is not an object of two different generation ids is skipped, and a field
  that is not an array reads as empty. Added without a format change too, and ignored by an earlier build.
- The pointer's `format` is the transport format of the generation it names: 4 (chained vectors, "Transport schema")
  for every pointer this build writes. A format-3 pointer names an earlier build's generation, which this build
  receives from and replaces before sending, folding or deleting anything ("Moving from transport format 3"); an
  earlier build reads format 4 as newer than it knows and stops ("update the app") before it lists, sends, folds or
  deletes anything. Any other format is incompatible (a reset rewrites it), and a newer one asks for an update.
- `<dev>` is the writing device's sync identity (`sync_state.ks_device_id`), issued afresh every time the device
  joins a generation.
- `<createdAt>` is the file's creation time (Unix milliseconds, in decimal), the same value as its
  `ks_meta.created_at`: for a delta, the writing device's clock; for a base, the earlier of the server's time and the
  writing device's clock. A folded base takes the server's time from the listing it was folded from (see "Bases and Garbage
  Collection"); a generation's first base, which may have no listed file to tell it, from the `Date` of a small listing request
  (`CloudStorage.serverNow`), and an answer without a readable one leaves the device's clock alone. Whether a base's vector may
  imply a delta is decided from the listing alone, from the two names and the delta's listed server modification
  time (see "Transport schema").
- `<hash>` is the first 32 hex digits of the SHA-256 of the *uncompressed* file (12 in a generation of transport
  format 3, which is still read; a name of either length parses, and a download is checked against the digits its name
  carries). Two files with the same name
  therefore always have the same content, which is what lets every write be a plain `create` whose atomicity does
  not matter (Google Drive's is not atomic): a second `create` of the same name is the same file, and two different
  files never share a name. Every download is checked against it.
- Names are matched against a strict pattern before use; anything that does not match is someone else's file and is
  ignored (a user may keep files of their own in Nextcloud's `/Keryx` folder). Only names that passed the pattern
  are ever embedded in SQL.

Conflicts can arise only on the two files that are ever replaced — the pointer and the `keryx.db.gz` stub — and
both are written with the provider's revision check (Dropbox: `rev`, a real server-side compare-and-set, sent with
`strict_conflict` so a write is refused, not turned into a new file, once the file has been deleted; Google
Drive: `<id>:<version>`, compared client-side, so not atomic — see "Google Drive: an upload can overwrite another
device's upload unnoticed" in [known-issues.md](known-issues.md); OneDrive: `eTag` via `If-Match`; Nextcloud:
`ETag` via `If-Match`, 412 → conflict). No lock file is used. On Nextcloud these files live in the `/Keryx/`
folder of the user's own files rather than an app folder.

### Splitting

A file this device sends is at most `KS_SEND_MAX_GZ_BYTES` (8 MiB) compressed and `KS_SEND_MAX_BYTES` (32 MiB) unpacked
(`domain/SendLimits`), for every storage alike. What bounds it is the device: a body file is held in memory while it is built and
downloaded whole when one article in it is opened, and a segment is merged in one transaction. It is below what Dropbox (150 MB), OneDrive (250 MB) and, as set up by default, Nextcloud take in one upload
request. Google Drive documents 5 MB for one, so there a larger file is created through a resumable upload session
(`GoogleDriveStorage.postCreate`): one request starts it, a second sends the whole file. The file appears only once that is
complete, under the same create-only rules as any other. An interrupted upload is not resumed but sent again by the next sync.
Only creates need it: the two files ever replaced, the pointer and the stub, are small. How each kind of file stays within the
limit:

| File | Split by |
| --- | --- |
| Delta | The outbox is sent in as many deltas as it takes, in order ("Sending") |
| Base | The base's own file, the **directory**, holds the feeds, tags, folders, settings, links and edges, and names its **segments** in `ks_part`: files holding its articles, cut by article id |
| Body file | Bodies are cut into pieces of at most `BodyFileSchema.PIECE_BYTES` (256 KiB), which can be in different files, so one article larger than a file is no exception. How much text a file takes is judged by how the one before it packed; one too large all the same is cut in two |

Two things are not cut, and can make a file larger: a single row (an article's title and URL, say), and the directory: with very many feeds it can pass 8 MiB. Receivers take a delta, base or segment of up to
`MAX_SYNC_DB_SIZE_BYTES` (1 GiB, a bound against damaged files), and a body file of up to `KS_RECEIVE_MAX_GZ_BYTES` /
`KS_RECEIVE_MAX_BYTES` (16 / 64 MiB), twice what is sent, so that a later build can write larger ones.
A segment beyond what receivers take is not uploaded, since a base naming it would keep every device from joining: the send
fails as a storage error, and a fold that needs one is not tried again until the app restarts.

A base is one *logical* file: it is written after its segments and counts as received only once every one of them is
merged, so everything said below of "a base" — what it covers, the cursors, clones, receipts — holds for it with its
segments. Segments and body files stay as they are when a base is replaced: a new base names the same ones ("Bases and
Garbage Collection").

### Listing (`CloudStorage.list`)

`list(prefix)` returns every file whose name starts with `prefix` (name, revision, size), following every page:
Dropbox `list_folder` / `list_folder/continue`, Google Drive `files.list` in `appDataFolder` with `nextPageToken`,
OneDrive the app folder's `/children` with `@odata.nextLink`, Nextcloud a Depth-1 `PROPFIND` on `/Keryx`. A page
link (cursor, page token, `nextLink`) that repeats one already followed is a storage error rather than a loop. Drive's and
OneDrive's listings are eventually consistent — a file just written may be missing for a while — which the receiving
rules tolerate (a gap stops the cursor; it never skips anything). Drive may also list two files of the same name;
for sync files that only ever means two copies of the same content.

A listed sync file is downloaded through its listing entry (`CloudStorage.downloadListed`), which by default is a plain
`download` by name. Google Drive addresses files by id and would otherwise resolve the name again with a `files.list`
query before every download, so it downloads by the id the listed `rev` (`<id>:<version>`) carries — one request per
file instead of two. When that id is gone (404) or the entry's `rev` holds no id, it falls back to the lookup by name:
a file of the same name is the same content, since sync file names carry their content's hash.

Whether a file whose revision this device holds is really gone is asked through that revision
(`CloudStorage.metadataListed`), which by default is a plain `metadata` by name. Google Drive's `metadata` resolves the
name with a `files.list` query, which its listing lag can leave without a file for a while after a write, so it reads
the file by the id the `rev` carries (`files.get`): gone (404), trashed or renamed is absent, and a `rev` that holds no
id falls back to the lookup by name. Step 1 of "Sync Flow" uses it before taking the pointer as absent. A listed
sync file whose download failed is taken as gone only once every copy this device knows of (every listing entry of the
name, the copy the download's fallback by name reached — reported by `downloadListed` before its contents are requested,
so even when they then fail —, the copy a failed download's lookup by name found, and, for a file of a generation this device left, every revision recorded for it — every
copy an earlier listing showed, a fallback reached, or a lookup found, "Receiving afterwards" —, and for a file of the
generation this device is in or is leaving and has not merged, every copy an earlier ordinary receive or attempt at the
receive before leaving listed, reached through a fallback, or found by a failed download's lookup by name,
`ks_departure_copies`) is absent and its name
finds nothing either ("Gone meanwhile" under "Receiving"); a lookup that fails is never a file gone: Drive may list two copies of one name, and the
listed copy's id being gone leaves the other, which a download falls back to by name and a lagging listing or name
lookup can miss.

A create-only write whose outcome may have to be found again — the pointer's creation, whose response can be lost after
the file was created — is made under a reservation (`CloudStorage.reserveCreate`), which the caller records before
the `create` and passes to it: `metadataListed` of an entry whose `rev` is the reservation then answers from the file
created under it, or "absent" while none exists. Google Drive reserves a file id with `files.generateIds`
(`count=1`, `space=appDataFolder`, `type=files`, returned as the `rev` `<id>:0`) and creates the file under it (the
create's metadata carries `"id"`), so `files.get` of that id is a 404 until the create lands and the file once
it has, whatever `files.list` shows. Dropbox, OneDrive and Nextcloud reserve nothing (`null`): their `metadata` is
already a request by path. A failed reservation fails the write before anything is created.

A 404 through the reservation does not prove the create will never land: the request may still be on its way to the
server. Its outcome is settled by sending the create again under the same reservation (`CloudStorage.createReserved`),
as Google Drive documents for an upload under a pre-generated id ("Use a pre-generated ID to upload files": retrying it
after an indeterminate error or timeout is safe, and once the create succeeded a retry gets `409 Conflict` and no
duplicate is created). The create sent again skips the name lookup a `create` makes first, so it reaches the server
whatever the lagging lookup shows. It answers that the file is now created under the reservation, or that the
reservation is in use (Drive's 409: a create under it landed before, so nothing is created); a file of the same name
created meanwhile under another id is reconciled as two concurrent creates are (the lower id stays), and losing that
is a conflict, after a best-effort delete of this request's file (one whose delete fails stays as a duplicate with the
larger id, which the name lookup never picks while the winner's file is there). Whether Drive also answers 409 for an id whose file has since been
deleted is not documented; Keryx takes it to (see "Google Drive: an upload can overwrite another device's upload
unnoticed" in [known-issues.md](known-issues.md)).

A rate limit (a 429, a 503 with `Retry-After`, or Google Drive's rate-limit 403) is waited out and the operation run
again inside the storage layer (see "Layer-by-Layer Handling" in [error-design.md](error-design.md)). During a
receive's parallel delta downloads, a download that waits keeps its slot of `KS_DOWNLOAD_CONCURRENCY`, so while the
provider is throttling, no further request starts either. A *read* that fails transiently and quickly (a dropped
connection, a 5xx) is retried the same way, twice at most; one that ran into a timeout is not retried, and neither is a
write, which is left to the next sync.

### Transport schema (`domain/TransportSchema.kt`)

A delta, base or segment holds the six synced tables (`feeds`, `articles`, `tags`, `feed_tags`, `folders`,
`global_settings`) with their synced columns only — `feeds`' fetch state (now `feed_fetch_state`, device-local) and
`articles.search_text` (recomputed by the receiver) and `articles.held_body_hash` (which body this device holds) are not
in it — and without UNIQUE or foreign-key constraints:
a base folds rows from several devices, and a tag or folder name can legitimately be held by two different ids once
a rename crosses a same-named creation (the name-derived id of a row is the one its original name derived).
A tag's or folder's `v2_id` — the id it carried before the v2→v3 re-key, NULL for a row created afterwards — travels
with it, so a receiver learns the identity edge linking a row renamed differently on two devices before they upgraded
(see "Identities of tags and folders" under "Merge").
Each file carries `PRAGMA user_version` and:

- `folder_v2_edges(v2_id, id)` / `tag_v2_edges(v2_id, id)` (version 2) — identity edges: a pre-upgrade id and a row
  id the row carrying it was re-keyed to, the sender's `ks_v2_edge` (see "Local Bookkeeping") split by kind. Rows
  connected by edges are one identity. Filled in full by a generation's first base, and by the deltas a join queues; any
  other delta carries the edges recorded in the outbox up to its
  high-water mark (an edge a merge run with capture on added, see "Local Bookkeeping") and the folder edges a feed's folder
  reference needs (an alias with no row in the file, see "Sending"); a fold unions them, adding the
  `(v2_id, id)` of every input tag or folder row that carries a `v2_id` (a row keeps only one `v2_id` per id, so a
  link would otherwise be lost when two files carry the same id with different `v2_id`s). No reference check
  applies to the edges themselves: an edge means something without its rows. The 1→2 transport migration creates them empty;
- `feed_edges(a, b)` (version 3) — feed identity edges: two feed ids that held the same `url` at some point,
  normalized `a < b`, the sender's `ks_feed_edge` (see "Local Bookkeeping"). Feeds connected by edges are one feed
  (see "Identities of feeds and articles" under "Merge"). Filled in full by a
  generation's first base, and by the deltas a join queues; any other delta carries the feed edges recorded in the outbox up to its high-water mark; a fold
  unions them and adds every URL collision it sees between its inputs (`ReduceSql.feedUrlEdges`, recorded before a
  feed's `url` can change in the fold). No reference check applies to them either. The 2→3 transport migration
  creates it empty;

- `ks_meta(key, value)` — `format`, `generation`, `device` (the writing device), `created_at`, `kind`
  (`delta`/`base`/`segment`) and `number` (the delta's `seq`, or the `n` of the base, which its segments share); generation, device, kind, number and creation time must match
  the file name;
- `ks_vector(device, seq, chain)` (bases only) — per device, the head of its **chain** (version 4): the highest
  `seq` folded, and a hash naming the exact copies folded at `1..seq` — `chain_0 = SHA-256(device)`,
  `chain_s = SHA-256(chain_{s-1} ‖ name_s)` in lowercase hex (`TransportChain`). Two files can share a `(device, seq)`
  — a cloned database's duplicate, or a send uploaded long after it was built — and the chain tells which one a fold
  went through. A device's own first base (`b-<dev>-1`, "Joining") cannot put its own name in, since the name carries
  the hash of the file; its entry is `SHA-256(chain_0 ‖ <its name without the hash> ‖ <a random UUID>)`, unique to
  that file. A base migrated from version 3 has an empty (unknown) chain, which matches nothing;
- `ks_covered(name, created_at, fork)` (bases only) — the delta files this base names: those its vector does
  **not** imply, each with the delta's own creation time (its `ks_meta.created_at`; NULL when unknown), and `fork` 1
  for a **fork** — a copy at a `seq` the vector reaches that is not on its chain. A fork is named for good;
- `ks_seen(device, seq, name, chain)` (version 4, bases only) — the copies on the chains that the fold's listing
  showed, each with the chain value right after it. It stays as large as the listing at most;
- `ks_checkpoint(device, seq, chain)` (version 4, bases only) — the heads of the listed bases this base folded (and
  the losing head of two lineages it met, below), so a later base can tell it folded every copy another base did;
- `ks_part(name, size, rows)` (version 4, bases only) — the base's segments, each with its size in the cloud and its number of
  articles. A segment has the same tables, with rows in `articles` and `body_locations` only;
- `body_locations(hash, seq, count, pack)` (version 4) — where the text of a body the file's articles name is kept: piece
  `seq` of `count` in the body file `pack`. A body can have several places;
- `ks_body_file(name, size)` (version 4, bases only) — the body files the articles of the base's segments have their texts
  in, each with its size (0 while unknown). Not needed to receive the base, but nothing is deleted on its account while one is
  missing ("Garbage collection").

`articles` carries from version 4 `body_kind` (0 none, 1 `summary` only, 2 `content`) and `body_hash`, the name of the
article's body (`core/ArticleBody`: the first 32 hex digits of the SHA-256 of its kind and text), whether or not the
text itself, `content` / `summary`, is in the file. A **body file** has a schema and a version of its own (`domain/BodyFileSchema`, currently 4):
`ks_meta` and `bodies(hash, kind, size, seq, count, data)`. It says nothing of articles or feeds, so a body stays right
whatever id or feed its article moves to, and it names no generation, so it is used on across generations.

A base covers a delta `(device, seq)` either by its vector (`seq ≤ ks_vector[device]`) or by name (`ks_covered`). The
vector implies a delta only if the delta was created at least `KS_DELTA_GRACE_MS` before the base itself (the
creation times in the two names; `BaseCoverage.vectorCutoff`), only while `ks_covered` names no copy of the same
`(device, seq)` (a fork among them), and — for a delta the listing in hand shows — only if this base folded that very
copy (its name is in `ks_seen`) and the listing shows its server-side modification time
(`CloudFileEntry.serverModifiedMillis`; the latest of its copies, none unknown) no later than that cutoff too. A name
no listing in hand shows (one an input base names, or one checked for domination) is judged by the creation times
alone: a file that is not listed is not received, folded or deleted on that judgment. So a copy the base never folded
is never implied, whether a cloned database wrote it or a listing missed it, and whatever its age: it is received,
folded and kept like any delta no base covers. The vector still counts for the `(device, seq)` itself — the receiving
cursor and the gap search go by sequence, not by file. `ks_covered` therefore stays small — the deltas of the last
`KS_DELTA_GRACE_MS`, deltas past a gap, and forks — rather than growing with every delta ever folded (see "Bases and
Garbage Collection" for when the vector may extend).

The 3→4 transport migration adds `ks_vector.chain` (empty: unknown), `ks_covered.fork` (0) and the empty tables, names
every article's body from its text (`platform/TransportBodyNames`, since SQL cannot compute the hash), and
leaves `ks_meta.format` at 3, so validation holds a migrated file to version 3's coverage (no chain, fork, `ks_seen`
or `ks_checkpoint` row). Such a base is received from — a generation of an earlier build, or one this device left —
but never folded into a base of version 4 or later: its vector says nothing of which copies it folded.

The 4→5 transport migration adds `articles.deleted_cached_at`, NULL: an earlier version's deletion does not say what it was
judged by ("Merge"). The coverage tables are the same, so a version-4 base, whose `ks_meta.format` stays 4, is held to the
current version's coverage and folded like one (`TransportSchema.FIRST_CHAINED_VERSION`), and both versions share a
generation: the pointer's format stays 4. A build that reads up to version 4 takes a version-5
file as any newer one ("Schema Version"): in its current generation the sync stops, asking for an update; in one it has left, the
file is left unseen and the sync completes, asking for the update all the same.

`TransportSchema` holds the DDL, the expected tables/columns/types per version, and the transport migrations.
`KeryxDatabase.Schema.migrate` is never run on a transport file (it would add the device-local tables and triggers).

## Local Bookkeeping

| Object | Purpose |
| --- | --- |
| `sync_outbox(seq INTEGER PRIMARY KEY AUTOINCREMENT, tbl, pk, pk2, heavy)` | Every local change to a synced row, in order, every identity edge a merge run with capture on adds to `ks_v2_edge` (`tbl` `folder_v2_edges` / `tag_v2_edges`, `pk` the pre-upgrade id, `pk2` the row id), and every feed identity edge added to `ks_feed_edge` while capture is on, a merge's included (`tbl` `feed_edges`, `pk` `a`, `pk2` `b`) |
| `sync_capture(id = 1, enabled, full_pending)` | Whether changes are recorded (only while connected), and whether what was held when joining is still to be sent (the **full send**, see "Sending") |
| `sync_merging(flag)` | Present only inside a merge transaction (inserted first, deleted just before `COMMIT`), so no other connection ever sees it |
| `sync_applied(name)` | Cloud files already merged (including this device's own) |
| `sync_cursor(device, seq)` | Per device, the highest `seq` up to which every delta has been merged |
| `ks_search_pending(rowid)` | Articles whose `search_text` must be recomputed (see "FTS5 Handling") |
| `ks_search_awaiting_body(id)` | Articles a merge inserted without the text of their body, kept out of the search index until one arrives (see "FTS5 Handling") |
| `ks_search_title_only(rowid, title)` | Articles the daily rebuild indexed by their title alone, their body not being here, with the title indexed (see "FTS5 Handling") |
| `ks_body_location(hash, seq, count, pack)` | Where the cloud keeps the text of a body: learned from every file merged and from this device's own uploads. Cleared by a disconnect, kept by a join, since body files outlive generations |
| `ks_feed_folder_raw(feed_id, folder_updated_at, folder_id)` | Per feed, its raw folder assignment — the folder id and stamp as the winning version wrote them, whether or not that folder is alive here. The source of truth for a feed's folder: every local move writes it, the merge records the winner into it, and a send carries it; `feeds.folder_id` / `folder_updated_at` are a cache resolved from it (see "Merge"). Every feed has exactly one row, created with the feed. Its `folder_id` is kept exactly as written — never mapped or replaced afterwards — so it can name an alias of a folder identity this device holds no row for (resolved through `ks_id_remap`); only a pre-delta file's orphan reference is recorded as NULL. This device's data, kept across joining and disconnect |
| `ks_feed_folder_resolved` (view) | The one definition of a feed's resolved folder: the raw `folder_id` mapped one hop through `ks_id_remap`, while that folder exists and is alive, else NULL, with the raw stamp. Triggers write it into `feeds` whenever a raw row changes, a folder is inserted, deleted or revived, or a folder entry of `ks_id_remap` is added, changed or removed — in every transaction, the merge's included |
| `ks_id_remap(kind, old_id, new_id)` | Every re-key, by `kind`: `tag` / `folder` — the v2→v3 migration's (`domain/TagFolderIdRekey.kt`) and any a merge makes, which records every alias of an identity it maps onto the canonical id, including aliases only another device's file used (a feed's raw folder assignment can name one, and `ks_feed_folder_resolved` resolves it through this table) —, and `feed` / `article` — a merge's or a refresh's redirect merge's move of a feed, and of each article of the folded feeds, onto its canonical id (see "Identities of feeds and articles"). Recorded through `domain/IdRemapSql.kt`, which folds chains within a kind so an old id maps in one hop to the id its row has now. Ids held outside the database follow it: `domain/IdRemaps.kt` loads the tag, folder and feed moves (not the article ones) in the background after startup and republishes them after every merge's commit, and from that value `SettingsRepository` rewrites the same ids in `local_settings.json` and `HomeViewModel` its selection and expansion; an article id held across a move is resolved one at a time from this table instead. Every write taking a tag, folder, feed or article id resolves it through the table in the same statement. Kept indefinitely, so re-applying it is a no-op. The merges' identity steps read its moves as identity edges too, which normally duplicate edges already in `ks_v2_edge` / `ks_feed_edge` (see "Identities of tags and folders" and "Identities of feeds and articles" under "Merge") |
| `ks_v2_edge(kind, v2_id, id)` | The identity edges of tags and folders (`kind` `tag` / `folder`): a pre-upgrade id and a row id the row carrying it was re-keyed to; rows connected by edges are one identity. A grow-only set: the v2→v3 re-key records the edge of every row carrying a `v2_id`, and every merge adds the cloud file's edge tables (transport files only) and the `(v2_id, id)` of its and main's rows that carry a `v2_id`; never deleted. Full sends carry it, and an edge added while capture is on and no `sync_merging` row exists — only the pre-delta merge's and the trailing receive's — is also recorded in `sync_outbox` by a trigger and rides in the next ordinary delta (see "Transport schema"); the re-key (capture off) and a transport merge (`sync_merging`) record nothing. Unlike `sync_applied` it is not cleared on joining or disconnecting: an edge is a fact about two ids, not about the connection |
| `ks_feed_edge(a, b)` | The identity edges of feeds: two feed ids that held the same `url` at some point, normalized `a < b`; feeds connected by edges are one feed. A grow-only set: every merge adds the URL collisions it observes (between main and the file, and inside the file) and, for a transport file, its `feed_edges`; a refresh whose same-host permanent redirect lands on another feed's URL adds that pair. Never deleted. A trigger records every edge added while capture is on in `sync_outbox` — inside a merge too, the one exception to "a merge never records what it writes" — so the next ordinary delta carries it, and full sends carry the whole table (see "Transport schema"). Not cleared on joining or disconnecting, like `ks_v2_edge` |
| `feed_fetch_state(feed_id, etag, last_modified, error_count, last_error)` | A feed's fetch state on this device — never synced |

**Triggers** on the six synced tables append to `sync_outbox` (`AFTER INSERT` / `AFTER UPDATE`), guarded by
`WHEN (SELECT enabled FROM sync_capture) = 1 AND NOT EXISTS (SELECT 1 FROM sync_merging)` — so a merge never
records what it writes (the feed identity edge trigger on `ks_feed_edge` alone has no `sync_merging` guard, see
"Identities of feeds and articles"). An `UPDATE` is recorded only when a synced column actually changed (`OLD.x IS NOT NEW.x OR
…`), so a refresh that rewrites an unchanged row records nothing. For articles:

- a change to the body's name (`body_kind`, `body_hash`), the name of the text held (`held_body_hash`), `title`, `url`,
  `author`, `published_at`, `thumbnail_url` or the body's stamp `body_updated_at` (or an insert) is recorded with `heavy = 1` — the
  text goes to the cloud with the row or before it ("Bodies");
- a change to the read, star or deletion columns (`deleted_cached_at` included) alone is recorded with `heavy = 0` — the delta carries a *light*
  row, which names the body without its text;
- storing a text fetched from a body file is not recorded: every device can fetch the same. One a refresh fetched is, as a change of
  `held_body_hash`;
- `cached_at` is recorded only when its day (`cached_at / 86400000`) changes — a refresh bumps it on every article
  still in the feed, and sending that every 30 minutes would dwarf every other change (see "Sync Target Article
  Range" for what this means for cache cleanup);
- a change to `updated_at` or `search_text` alone, or of `created_at`, is not recorded.

No local write moves those stamps on their own, but a merge can. A merge run with capture on — the trailing receive
("Receiving afterwards"), the pre-delta merge — therefore queues, right before it writes them, every feed whose content group
or `created_at` it takes from the file and every article whose `created_at` it does (`MergeSql.queueFeedStamps` /
`queueArticleCreationTimes`), under the same condition the triggers have. Otherwise a stamp that changes no content would stay
on this device, and the devices in the current generation could rank later content differently.

For feeds, `folder_id` / `folder_updated_at` are left out of the feeds trigger: they are resolved from
`ks_feed_folder_raw`, and a send carries the raw value, so a trigger on that table records a change of a feed's raw
assignment as the feed's own entry. A re-resolution alone — a folder deleted or revived, re-resolving the feeds
assigned to it — changes nothing a send carries for those feeds and records nothing for them (the folder's own
change is recorded).

No row of a synced table is ever physically deleted by a local change (every delete is a tombstone), so there are no
`DELETE` triggers. Only the identity steps delete rows — a merge's, and a refresh's redirect merge — removing the old
row of a tag, folder, feed or article moved onto its canonical id; that is not sent, since every device makes the same
move from the same edges.

`sync_state` keys: `last_synced_at`, `ks_device_id`, `ks_generation`, `ks_last_seq`, `ks_attempt` (the file being
sent: its number, name, outbox high-water mark, and whether it is part of the full send), `ks_pointer_record` (what this build
knows of the pointer naming `ks_generation`, as `<format>|<generation>|<revision>`: the generation's transport format,
the generation itself — a record naming another one was left by an earlier build's join and says nothing — and the
pointer's revision, empty while none is known), `ks_pointer_rev` (the key an earlier build keeps that revision under;
this build writes it only for a format-3 pointer, mirroring `ks_pointer_record`, and removes it otherwise — see step 1),
`ks_pointer_pending` (the reservation a create-only pointer write was
made under, whether the pointer carried `"created":true` and what it carried as `"replaced"`, as
`<reservation>|<1 or 0>|<replaced>|<format>` — `<replaced>` being `-` for no such field, `null`, or a generation id, and
`<format>` the pointer's format, absent in a record an earlier build made (format 3) —, kept from before
the write until its outcome is known — see step 1), `ks_received_server_at` (the server's time of the listing this device
last completed a receive from, as `<generation>|<device id>|<millis>`; an earlier build's `ks_received_at`, by the device's own clock,
is never read and is removed when this one is written), `ks_catch_up_queued` (the generation and device id, `<generation>|<device id>`, under which
every edge of `ks_feed_edge` was queued once, for those an earlier build's full send left out when it joined), `ks_left_out` (JSON: the rows sends left out because their feed or tag was not here, see "Sending"),
`ks_reset_since` (when the first try of the reset under way was made, until one succeeds: a later try takes over the body files
made since), `ks_body_places_read` (the names of the listed bases and segments whose places of bodies were read again, comma-separated, so that each is read for
that once, see "Bodies"), `ks_body_places_in` (the generations this device has left for new ones no pointer is known to name yet, comma-separated;
see "Bases and Garbage Collection"),
`ks_unreferenced` (JSON: every base a listing showed that is not known to be gone, and the segments and body files no
base names, each with the server's time it was first seen so), `ks_rewritten_rows` (how many rows the segments held after this device last
wrote them anew), `ks_lost_body_files` (the body files found gone or damaged whose bodies this device has put into others), `ks_lost_bodies_searched` (JSON: the deltas and bases
looked through for them, and those that could not be; for these four see "Bases and Garbage Collection") and
`ks_unusable_body_files` (JSON: the body files a sync does not download again for now, each with the copy's revision and size, the transport schema of the build that checked it, when, and whether it is damaged;
see "Bodies"), `ks_bases` (what this device knows of its generation's bases — each one's vector with its chains, `ks_covered` with
its forks, `ks_seen`, checkpoints and creation time; a record an earlier build wrote is unreadable and dropped, and the
bases are learned again — so it can tell what a base covers without downloading it), `ks_own_listed` (for each of this device's own delta
names in `sync_applied`, the latest server modification time a listing showed it with, or unknown once one showed it
without a time — see step 6 of "Receiving"), `ks_failed_downloads` (JSON: the files of a generation being left, or already left, whose download failed, each with the
server's time of the first failure and the number of syncs — "Never pointed at again"), `ks_changes_lost_since` (the server's time since which changes this device has merged are in no listed file of its generation — "Changes in no file any more"),
`ks_unlisted_deltas` (the merged deltas the listing shows no more though no whole base known here holds them, or none is known to have folded them, comma-separated; same section),
`ks_merged_evidence` (JSON: the latest of the bases this device has merged, also in part, and of those naming a delta it has merged, with their coverage, and the merged deltas so named — "Changes that may be in no file any more"),
`ks_rejoin_preparing` (JSON: the files to receive after a rejoin are being downloaded, from when on that is tried again after a failure, and whether they are kept until then; same section),
`ks_changes_unproven_since` (JSON: the files found gone, or bases found without a segment, for which that evidence is wanting, each with the server's time since when; same section), `ks_replacing` (the generation this device set out to replace for what it lacks, until the pointer names another or it is received again — "Self-repair"), `ks_own_written` (the exact name of every file this device uploaded in
its current generation, one per line; cleared by a join — see step 2 of "Sync Flow" and step 6 of "Receiving"),
`ks_retire_pending` (`<old>|<new>`: the generation a reset, a
self-repair or a move replaced, to be retired once its pointer write is known to have won — the last two by a receipt marker; see "Stale Generations and
Archives"), `ks_retire_confirmed` (comma-separated `<old>|<new>` pairs whose pointer write is known to have won and whose
marker is still to be placed — same section), `ks_retire_after_receive` (comma-separated `<old>|<new>` pairs: a move
from transport format 3, or a self-repair, whose pointer write is known to
have won, `<old>` retired by this device's receipt marker rather than a retirement marker, kept until every part of that
receipt is placed; `ks_retire_pending` carries a third field, `received`, for such a move or repair until then — "Moving
from transport format 3", "Self-repair"), `ks_retire_lost` (comma-separated
generations this device created that no pointer is known to have named (a pointer write whose response was lost may have named one before another device's reset replaced it — same section) — it lost the pointer write, or left the generation before any
pointer named it (`retireOwnGenerationIfNeverPointedAt`) — and this device's own generation it left because no pointer
named it any more, or because a pointer that did not replace it by a reset — a created one, or one whose `"replaced"` names another generation or none — named another one (step 1's "Never pointed at again"), or that a reset left for the same reason — its pointer naming another generation, or none found while no pointer was known to have named it — kept until its marker is placed, this device has left the generation and the pointer a sync read does not name
it — same section), `ks_retire_lost_after_send` (comma-separated generations of `ks_retire_lost` this device left after
receiving from them, retired by this device's receipt marker rather than a retirement marker; every sync's retry of the
`ks_retire_lost` markers skips them, and such a generation leaves both records once every part of its receipt is
placed — "Never pointed at again" in the same section),
`ks_stale_delete_after` (the stale file a sync last tried to delete, where the next one goes on from — same section's
"When"), `ks_trailing_receive` (JSON: each generation this device left after receiving from it, or took up as an orphaned one ("Orphaned generations" under "Stale Generations and Archives"), with the names of its
files already merged, covered, found gone, or found unusable there (a file shown unusable on its own), and the names of
its files of a newer transport schema awaiting an update, each with the transport schema version it was met as and the revisions of every copy of it this device has learned of, and, for every other file of it a listing showed and this device has not seen, the revisions of every copy of it learned of — kept until its files may be deleted, every file listed there has
been seen and every file awaiting an update or listed before and not seen is gone (not listed, every recorded revision absent, and not found by name; one awaiting an update recorded without a revision is never taken as gone), or until this device joins it (the revisions it holds for that generation's unseen files, and the version of each file awaiting an update, then move to `ks_departure_copies`); "Receiving afterwards" under "Never pointed at again"), `ks_departure_copies` (JSON: this device's own generation — the one it is in, or is about to leave — with, per file name of it, the revisions of the copies the ordinary receive and the receive before leaving learned of for each of its files not yet merged: every listing entry of each such listed file — recorded before any download (the ordinary receive's for a base right before it downloads it) — and the copies they reached through a download's fallback by name or a failed download's lookup by name found — recorded as each is found, a fallback's before its contents are requested — so a failed or stopped attempt keeps them; cleared by a join of another generation (a rejoin of the same generation after a clone was detected keeps it), the join that leaves the generation moving those of every file not settled into `ks_trailing_receive`; a join of a generation `ks_trailing_receive` records adds the revisions that record holds for its unseen files with the transport schema version of each file awaiting an update — those recorded without a revision by name alone — so a receive before leaving it asks after them too, and the join that leaves it records those files as awaiting an update again — unless that receive settled them or `sync_applied` holds them; while this device is in the generation it names — the one it is in all along, or one it left and is back in — its ordinary receive records the same way the copies of every file of it not in `sync_applied` — every listing entry of each such delta, and of each file it already holds (known copies and files awaiting an update alike), before any download, a base's right before the receive downloads it, and the copies its downloads, and compaction's, reach by name or a failed download's lookup by name finds — so the receive that leaves the generation asks after them too; a file leaves it once in `sync_applied` or covered by a base this device has merged, in the transaction of the receive that drops stale names from `sync_applied`; one naming another generation is ignored — same section), `ks_legacy_stub_rev`, `sync_index_pending` (present
from a merge's commit until the search index has caught up with it — see "Receiving"; without the `ks_` prefix, since
that work belongs to the local search index and survives a disconnect). `sync_state` and the tables
above are device-local and never leave the device — except that a generation's first base copies `ks_v2_edge`'s and
`ks_feed_edge`'s edges into its edge tables, a delta carries the edges recorded in the outbox, and an ordinary delta whose raw folder assignment names an alias copies the folder edges of that alias's
connected component (see "Sending").

## Sync Flow (`SyncRepository.sync()`)

Everything below runs under `SyncRepository`'s `mutex`.

0. **Resume an interrupted send** (once step 1 has named the generation). If `ks_attempt` is set, the file it names
   was written locally (and perhaps uploaded) but never committed. If it was created at most `KS_RESUME_MAX_AGE_MS`
   (12 hours) ago by the creation time in its name, its saved file is decompressed and checked against the hash in its
   name; if it matches, it is uploaded again under the same name and committed (step 4 of "Sending").
   If the send is older than that (or dated in this device's future), the body files it names were listed more than
   `KS_BODY_FILE_NAMED_WITHIN_MS` ago ("What a place is worth"), the file is missing, its hash does not match, or
   the record itself cannot be read, the device takes a **new sync identity** (new `ks_device_id`, `ks_last_seq = 0`): the outbox entries the attempt covered were never deleted,
   so they are sent again under the new identity, and the old identity's file — whether or not it reached the cloud —
   can only ever be applied harmlessly. A disk-corrupted file is never uploaded, and neither is an old one: uploaded
   late under its old creation time, it would look old enough to garbage-collect at once, before a device that syncs
   occasionally had listed it, and could be implied by a vector without having been folded. Resent under the new
   identity, the same changes carry a fresh creation time. (The limit is below `KS_RECEIVE_STALE_MARGIN_MS`.) If the generation has changed since,
   the attempt is simply dropped (the rejoin's full send covers it). With no attempt recorded, every saved file in the
   data directory (`pending-<n>.db.gz`) is left over — by a crash between a commit and its deletion, or between clearing
   a record and deleting its file — and is swept away; so are they whenever a new identity is taken, on joining and on
   disconnecting. The sweep is best effort: a file that cannot be deleted is logged and left for the next sweep, and
   never stops the step around it (only a recorded send is ever uploaded).
1. **Read the pointer.** `metadata(keryx-sync.json)`; the file is downloaded only when its revision differs from
   the known pointer revision (below). When `metadata` finds no pointer but a pointer revision is known, the pointer is looked up through
   that revision (`metadataListed`, "Listing"), since Google Drive's name lookup can miss it for a while after a write;
   if it is still there, it is read through the same entry and counts as present. With no pointer revision known but a
   `ks_pointer_pending`, it is looked up the same way through that reservation: a pointer creation of this device's
   (a first device's, a replacement's, or a reset's with no pointer in place) is made under a
   reservation recorded before it ("Listing"), so one that landed with its response lost — which another device may
   already have joined — is found even while the name lookup misses it, rather than taken as absent and its generation
   left. A 404 there does not mean the creation never landed — the request may still be on its way — so the creation
   is settled by sending it again under the same reservation ("Listing"), with no name lookup first: the pointer it
   writes names this device's generation (every join drops `ks_pointer_pending`, so a pending creation is always the
   current generation's) and carries `"created":true` and `"replaced"` as the creation did, which `ks_pointer_pending`
   records with the reservation (a reset's creation carries `"replaced"` and no `"created"`). Created, the pointer's revision is recorded and the device
   stays in its generation; the first request can no longer land, its reservation being used. If the reservation is
   in use (a create under it landed after all), the pointer is looked up through it again and read if found; if it is
   gone, it was created and removed since, so it is absent and the record is dropped. If the creation sent again loses
   to another device's pointer of the same name that the name lookup missed, its file is deleted best-effort, the
   record is dropped, and the next attempt reads that pointer. Any other failure keeps the record and fails the sync. A failed
   lookup (by revision or by reservation) fails the sync. `ks_pointer_pending` is dropped whenever the pointer revision is
   recorded (the write's own response, or a read of a pointer naming this device's generation), on every join, and
   when the creation conflicts (another device's pointer is in place, which the name lookup finds); any other failure
   of the creation keeps it, since the creation may have landed.
   - Neither the pointer nor a full `keryx.db.gz` exists (no file, or the stub) → this is the first device ("Joining") — unless this device
     already has a generation of its own (`ks_generation`: a first device interrupted before creating the pointer, or
     a generation whose pointer was removed from outside the app — whether or not this device has sent into it): it
     then receives what the other devices sent into that generation, records it in `ks_retire_lost` (to be retired by its
     receipt marker once a send has carried what it received), and only then creates a new generation as the first device does and goes on with the sync there ("Never
     pointed at again" under "Stale Generations and Archives"). Either way the pointer it creates carries
     `"created":true`.
   - No pointer, but `keryx.db.gz` holds a full database → migrate from the pre-delta format ("Migration").
   - A recorded `ks_retire_pending` is settled: it moves to `ks_retire_confirmed` if the pointer names the reset's new
     generation, and is dropped otherwise ("Stale Generations and Archives"). Every pair in `ks_retire_confirmed` and
     every generation in `ks_retire_lost` gets its marker tried again — but one in `ks_retire_lost_after_send`, which
     gets a receipt marker instead ("Never pointed at again") —, and leaves the record once it is placed — a
     generation in `ks_retire_lost` only once it is no longer `ks_generation` too, and the pointer just read does not
     name it.
   - Its generation differs from `ks_generation` → rejoin ("Joining") — another device reset the cloud data, or found
     no pointer and created one. When this device has a generation and the pointer carries `"created":true`, or a
     `"replaced"` that names another generation or is `null`, no reset retired this device's generation, so before the
     rejoin this device receives from it and records it in `ks_retire_lost`, to be retired by its receipt marker, as
     with no pointer ("Never pointed at again"); with a reset's pointer whose `"replaced"` names this device's
     generation — or an earlier build's, which carries neither field — it only marks a generation no pointer is known to
     have named ("Retirement marker" there), receiving nothing.
   - It cannot be parsed or lacks a field → `CloudDataIncompatibleException` (a reset rewrites it).
   - Its `format` is newer than this build knows → `SchemaVersionException` ("update the app").
   - Its `format` is 3 → an earlier build's generation: it is received from and replaced, before anything else of
     this step or the next ("Moving from transport format 3").
   The pointer's revision is recorded with its format and generation (`ks_pointer_record`), and the download is
   skipped on an unchanged revision only when the recorded format is 4. The **known pointer revision** is that record's
   while `ks_pointer_rev` agrees with it — holding the same revision for a format-3 pointer, nothing for a format-4
   one — and otherwise whatever `ks_pointer_rev` holds, which an earlier build wrote after this build last did: that
   revision is read again, its format unknown, since its pointer may name a format-3 generation. A format-4 pointer's
   revision is never left in `ks_pointer_rev`, the key an earlier build reads: an earlier build run on this device
   again (the app downgraded) would otherwise skip downloading a pointer whose revision it holds, never meet its newer
   format, and send its format-3 files into the format-4 generation. Without it, the earlier build downloads the
   pointer and stops with `SchemaVersionException` before sending anything.
   - **Legacy watch:** `metadata(keryx.db.gz)` too; a revision other than `ks_legacy_stub_rev` means an older build
     wrote a full database there, which is merged here and replaced only after step 4 ("Migration"). A local failure to read the downloaded file —
     unpacking it or reading its SQLite header, or SQLite failing to open or read it for a reason other than finding it
     corrupt while telling whether it is the stub — is a transient failure, retried by the next sync, so the stub's
     `user_version` is never read as too new (`SchemaVersionException`).
2. **List** the folder (`CloudStorage.list("")`, every page) — every provider lists the whole folder whatever the
   prefix, so this costs no more than listing `ks-<gen>-*` — and take the current generation's `ks-<gen>-*` files from
   it; the files it shows that may be deleted are kept for step 6. A file carrying this device's own `<dev>` that it did not
   write — a `seq ≤ ks_last_seq` whose name is not in `sync_applied`, or a `seq > ks_last_seq` that is not the
   `ks_attempt` name — means the database was cloned (restored from a backup, or copied to another machine) and both
   copies are writing as the same device: this device rejoins under a new identity. A delta of its own that a known
   base covers is not counted (it may have been garbage-collected and still be listed for a while) — covers by the
   strict rule, the listed file's server time included ("Transport schema"), so a duplicate a copy whose clock runs
   behind writes under an old `seq`, new by the server's clock and covered by no base, is detected. A delta of its own
   that a lagging listing hid is not mistaken for one once listed again: its name stays in `sync_applied` until it is
   old and a known base covers it by this same rule, at the latest server time a listing showed it with — which a copy
   listed again does not exceed (step 6 under "Receiving"). And a file whose exact name — the hash included — this
   device uploaded itself in its current generation (`ks_own_written`) is never counted, whatever `sync_applied`
   holds: it is the very file this device wrote. After receiving,
   a known base covering a delta of this device's identity above `ks_last_seq` means the same — a copy restored from a
   backup older than the grace period sees the original's newer deltas only through the bases — as does a known listed
   base naming as a fork a listed delta of this device's identity that is not in `sync_applied`, not the `ks_attempt`
   name and not in `ks_own_written`; and the device rejoins before sending. Nothing is lost meanwhile — the hash in the name keeps the two copies' files apart, and receivers
   apply both.
   If the listing shows a retirement marker of the generation the pointer names, or that generation is one this device
   created and recorded as lost (`ks_retire_lost`), the sync receives what that generation's files hold, replaces it as
   a reset does and ends there, before the ordinary receive ("Self-repair" under "Stale Generations and Archives").
3. **Receive** (see "Receiving"), then from every generation this device left and still receives from ("Receiving
   afterwards" under "Never pointed at again") — an orphaned generation the listing shows included, which is recorded
   for that receive first ("Orphaned generations" under "Stale Generations and Archives"). Between the two, a sync that finds changes
   merged before to have been in no file for a week replaces the generation and ends there ("Changes in no file any more" under "Self-repair"),
   and one that has not known for a week whether some are replaces it too where a base has lost a segment, or else, once everything below is done, rejoins the generation, receives again and sends what that lacks ("Changes that may be in no file any more" there).
4. **Send** (see "Sending"); then replace the pre-delta files step 1 merged ("Migration"), and place a receipt marker for every generation this device receives from that is
   unmarked and has been received in full ("Orphaned generations") — every generation it left after receiving from it
   (`ks_retire_lost_after_send`, "Never pointed at again") or moved from (`ks_retire_after_receive`, "Moving from
   transport format 3") included, which a receipt retires in place of a retirement marker.
   Then **fetch the bodies** visible articles name and this device does not hold (see "Bodies").
5. **Fold and collect garbage**, when the thresholds are met (see "Bases and Garbage Collection").
6. **Delete stale generations and archives** old enough to go (see "Stale Generations and Archives").
7. Record `last_synced_at`, unless the send left rows behind ("Sending"). A rejoin for changes that may be in no file any more (step 3) comes after this, and
   however it ends, the time stays: everything known to be unsent has been sent by then.

An automatic sync on a network that allows deltas only stops before any bulk transfer these steps would start, and
records nothing in step 7 (see "Network Gate" below).

A sync with nothing to do costs three requests (two `metadata` calls and one listing page) and no payload. The
`keryx.db.gz` watch goes away with the rest of the
pre-delta compatibility at v1.0.0. `SYNC_MAX_RETRY` now bounds
only the retries of a revision-checked write (the pointer, a reset's stub); delta and base names never collide.

### Receiving

1. **What to fetch.** Every listed delta whose name is not in `sync_applied`. Then, per device D, look for a `seq`
   above `sync_cursor[D]` that is neither applied nor listed — a delta that was already garbage-collected. If a base
   covers it, that base is fetched too, and the listed deltas it covers count as applied. What a base covers is read
   from `ks_bases`; a listed base this device has never looked at is downloaded to find out. If no base covers it, the
   gap is taken as the provider's listing not having caught up yet (Drive's and OneDrive's listings are eventually
   consistent): the cursor stops below it, every other file is still merged (the merge is commutative), and the next
   sync looks again. A known base that covers something this device lacks is fetched as well. A delta a base names
   explicitly (`ks_covered`) counts as merged only when its own name is in `sync_applied`: the cursor proves only that
   some file of each `(device, seq)` was merged, and a clone's duplicate of a `seq` below the cursor is a different
   file, whose changes may be nowhere else.
   - **Joining, or away too long.** When joining — and whenever `ks_received_server_at` is older than `KS_DELTA_GRACE_MS`
     minus `KS_RECEIVE_STALE_MARGIN_MS` (one day, for listing delay) — every listed base this
     device does not know is fetched. A delta is garbage-collected only once it is that old (see below), so a device
     that received within that time has seen every delta that can have gone; one that has not may have missed deltas
     that left no gap behind (the last deltas of an identity that went quiet), which only the bases still hold.
     Both times are the server's (the time of the listing received from, against this listing's), as garbage
     collection's are: the device's own clock, set back or forward meanwhile, could show a long absence as a short one.
     A device whose record is missing, of another generation or identity, or later than this listing, or whose listing
     has no server time, counts as away too long; so the first sync after updating from a build without the record
     fetches the unknown bases once (on a metered network under "Changes only", that sync waits).
     `ks_received_server_at` is recorded only by a receive that left no gap, missed no file, and saw at least one base it
     knows — so a joining device whose listing does not show the generation's base yet keeps looking for it. The
     receive before a device leaves its generation does the same whatever `ks_received_server_at` says ("The receive" under
     "Never pointed at again").
   - **Gone meanwhile.** A listed file whose download fails while every copy of it this device knows of — every listing
     entry of the name, the copy its fallback by name reached even if its transfer then failed (Google Drive, "Listing"),
     and for a file of a generation this device left every revision recorded for it, such a copy included — recorded as
     soon as the fallback finds it, before its contents are requested ("Receiving afterwards" under "Never pointed at
     again"), as is the copy a failed download's lookup by name finds, and as are, for a file of this device's own
     generation it has not merged, every listing entry an earlier ordinary receive there or attempt at the receive before
     leaving it listed and every such copy it reached or found (`ks_departure_copies`, "Receiving afterwards" there) — is
     absent (`metadataListed`)
     and its
     name (`metadata`) finds nothing either (garbage-collected, the listing not caught up) counts as not listed (a lookup
     that fails is a failed download, which the next sync tries again): nothing is merged from it, and the cursor stops below it unless a base this receive fetches
     covers it (the cursor's advance takes a fetched base's vector and the names it covers into account). A delta
     found gone this way can leave a gap the listing hid, so the gaps are looked for again without it, and if one is
     left, every listed base this device does not know and has not fetched in this receive is fetched then, in the same
     receive, as for a gap the listing shows: a garbage-collected delta can stay listed for a while, and its change may
     then be in a base alone.
   - **A base with segments.** The base's own rows are merged first, unrecorded, since the articles need their feeds; then
     each segment not in `sync_applied`, in a transaction of its own that records its name, at most
     `KS_DOWNLOAD_CONCURRENCY` downloaded at a time. The base's name, what it covers and the cursors are recorded only with
     the last merge, once every segment is in. Stopped on the way, the next sync goes on with the segments left; what was
     merged is part of the base, and merging it again changes nothing. A segment that is not there (the listing lagging)
     leaves the base unreceived, with the deltas it covers received themselves, and the next sync looks again. A segment
     with an article of a feed its base does not hold is unusable data. (A base of a generation this device has left is
     folded with all its segments and merged at once instead, "Receiving afterwards" below.)
2. **Validate** every file ("Validating Cloud Files"). If any file fails, nothing is merged, except what a base with
   segments has merged before the failing one: its own rows and the segments before that, each in a transaction of its own. The base's name, what
   it covers and the cursors are not recorded then (step 1). Bases are downloaded and
   validated one at a time; the deltas, at most `KS_DOWNLOAD_CONCURRENCY` (4) at once, since a delta is small and its
   round trips dominate the time. Once a file fails, no further download starts (those running finish) and the first
   failure in name order is reported, as a one-by-one download would have stopped at it. A file that ends up in
   nothing but a valid download is removed, cancellation included, and a valid one is kept only once every download
   has ended.

   **Downloads are kept until they are merged.** A downloaded file (still gzipped) stays in a cache directory under
   its name — it lands as `<name>.part` and is moved there once complete, so an interrupted download is never taken
   for a whole file — and a later sync whose receive failed or was cancelled (an iOS app sent to the background, a
   connection lost for minutes) reuses it instead of downloading it again: a join that failed on a delta does not
   fetch the base again. Every check is run again on the cached copy; only the download is saved. That is safe since a
   sync file never changes and its name carries its content's hash: a damaged copy fails its hash check and is
   downloaded afresh. Only a listed file is reused, and the cache is pruned as files stop being needed — right after
   the listing, of every name it does not show (garbage-collected, of another generation, a leftover `.part`); at the
   end of every attempt, of what this device has merged (`sync_applied`, the deltas a fold downloaded included), of a
   base whose coverage it records (`ks_bases`) once it no longer lacks anything that base covers — one downloaded only
   to learn what it covers — and of a base the attempt's garbage collection deleted; on a disconnect, entirely; and of
   a copy that fails a check. A file of a newer transport schema ("Schema Version") fails no check of its own — this
   build only cannot merge it — so its copy is not removed: it stays, like any other file not yet merged, until a build
   that can merge it does so after the app is updated, and, while listings keep showing it, is not downloaded again by
   every sync until then. Beside it stays the revision of the copy it was downloaded as (`<name>.rev`, written to
   `<name>.rev.part` and moved into place once complete, and kept or pruned with the copy), which a sync that takes the
   copy from the cache reports as a download would ("Receiving afterwards"); a copy without one (a sync that stopped
   between caching the copy and writing it, or a copy an earlier build cached) counts as never downloaded, and is removed
   and downloaded again. A listing that omits it (one lagging behind) has its copy pruned with the other names it does
   not show, right after that listing, and it is downloaded again once a listing shows it again. For a file of a
   generation this device left, that loses nothing — nor does a sync stopping between caching such a copy and recording
   the file as awaiting an update: the trailing record already holds the revision the copy was downloaded as (the listed
   copy's from the receive's start, a copy a fallback by name reached as soon as the fallback found it, before its
   contents were requested), so the
   record and the generation's files stay while that copy is found ("Receiving afterwards"). A recorded base that a later receive still needs (it covers a delta this device has not
   merged, so the receive fetches it) stays until it is merged; "still needs" is the same test the receive uses. What stays is therefore at most one sync's worth of files not yet merged (a base with its segments, and the deltas below the folding thresholds), and the directories of bases read only for
   evidence ("Changes that may be in no file any more"), until those bases are listed no more. While a rejoin for such changes is being prepared (`ks_rejoin_preparing`), every listed base, segment and delta stays:
   at most one copy of the generation, for as long as one of its files cannot be had. The cache is
   the platform's cache directory (`AppDirs.cacheDir()/ks-sync`: user-private, never backed up, and the OS may clear
   it, which costs only a download), not the temp directory, which is `/tmp` on Linux and readable by other local
   users there, and so no place for the user's data to stay between syncs. Pruning is best effort and never fails a
   sync.
3. **Fold** the files into one temporary transport database with `ReduceSql` (per primary key, per field group,
   last-write-wins — the same rules as the merge, without its local guards), so the merge runs once however many
   files arrived.
4. **Merge** with `DatabaseMerger.mergeTransport` in a single transaction (see "Merge"): `INSERT INTO sync_merging` first,
   then `MergeSql.transport`, then `OutboxPruneSql` (below), then the `sync_applied`/`sync_cursor` updates for every file merged and the
   `ks_search_pending` registrations and `sync_index_pending`, then `DELETE FROM sync_merging`. The names `sync_applied` records include every
   name a merged base lists explicitly, whether listed or not (garbage-collected meanwhile). Merging and recording what was merged
   therefore commit together or not at all — a crash in between re-merges the same files next time, which the
   merge's idempotence makes harmless.

   **Redundant outbox entries are dropped** (`domain/OutboxPruneSql.kt`). For every key with an outbox entry, the
   merged local row is compared, in the form a send would carry, with the cloud row the merge read for the same id,
   after the identity steps folded its aliases onto the canonical id (for `feed_tags`, any cloud link that maps onto
   the key): when every column is equal (`IS`), every entry of the key is deleted. An article's body is compared by its name.
   A `heavy` entry sends a text, though, so it goes only once the cloud has that text too: in the row itself, or at a known
   place of all of its pieces in body files the listing shows; and an entry of an article whose text this device does not hold, which sends where the text
   is, goes only once the file says every place this device knows, since the others may know none, or only a file that is gone. A
   `heavy` article entry left behind whose body group equals the cloud row's is turned light (`heavy = 0`). Only equality is tested, never a winner: a
   row equal to one in the cloud carries nothing the cloud's versions do not already add up to, and every receiver
   gets those (see "Design Philosophy"), so sending it would change nothing. So a
   local change another device's newer change overwrote is not sent, and when nothing else is left, nothing is
   uploaded. Two devices fetching the same new article still send their row (its earliest `created_at` and newest
   body stamp have to reach every device), light when the other's body already won. An article's entry is also kept
   unless the file holds a row under that very id: an article's canonical id is the smallest id present for its key, so a
   row folded onto an id the cloud never held (this device's own row is the smaller one) must still be sent, or no other
   device would ever re-key onto it. A tag or folder edge entry is dropped when the file carries that edge, a feed edge entry
   never, and the pre-delta merge (`MergeSql.all`) prunes nothing: `keryx.db.gz` never reaches a device that
   receives only deltas. The statements run inside the merge transaction, after the identity steps moved the
   entries onto canonical ids, so no local write interleaves; a write after the commit is recorded under a new
   `seq` and sent.
5. Right after the commit: `driver.notifyListeners(...)` for every synced table and `feed_fetch_state` (which the
   feed identity step moves onto a canonical feed) — the merge wrote through its own
   connection, so SQLDelight's flows must be re-triggered for the UI to reflect it, whatever happens next. Then
   `ftsManager.indexMissing()`, which first recomputes `search_text` for `ks_search_pending` ("FTS5 Handling"),
   `articles`' listeners once more (a search showing then finds the merged rows indexed; told also when the indexing
   failed or was cancelled, for what its earlier transactions indexed), and, once it succeeded, `sync_index_pending` is
   deleted — unless it was set again since the indexing began (every marking counts its value up; an opened article's
   text is stored beside a sync) or a row is still in `ks_search_pending`, in one conditional statement. If indexing fails, the sync fails with a transient error and the key stays: the next sync — even one with
   nothing to merge — runs `indexMissing()` again, notifies, and deletes the key.
6. Names no longer listed are dropped from `sync_applied`; if one ever reappears, applying it again is harmless.
   A name a known listed base lists explicitly stays — step 1 would otherwise take it as missing and fetch that base
   again on every sync. This device's own deltas stay until they are old by this device's own clock —
   `KS_DELTA_GRACE_MS` + `KS_RECEIVE_STALE_MARGIN_MS` since the creation time in the name, which that same clock wrote,
   so no clock difference between devices enters; a clock set back only keeps the name longer — **and** a known base
   covers them by the server-clock rule step 2 judges a listed file by, at the latest server modification time a
   listing showed them with. This step records that time for each of its own names in `sync_applied` the listing shows
   (`ks_own_listed`, the latest of the times seen). Once a listing shows a copy of the name whose time is unknown —
   its only copy, or one of several — the record holds "unknown" for good, since step 2 takes such a name, listed
   again, as one no vector implies; no base's vector then implies it (and a base naming it keeps it anyway, see above),
   so the name stays until the generation changes or the connection is cleared. A name leaves the record when it
   leaves `sync_applied`. A copy listed again later has no later server time, so a listing that does not
   show a just-sent delta yet, or a lagging one that hides it for a while, never makes it look like a clone's once it
   is listed again (step 2 of the sync flow) — whether or not this device's clock runs behind the server's. A name
   never listed (a device that syncs less often than the grace period can see its delta deleted
   before any listing shows it) is judged by the device-time rules alone, or it would stay in `sync_applied` for good.
   What remains: should this device's clock jump forward by the grace period or more, or a listing lag last that
   long — which is also the only way a name never listed can be listed again — a name dropped this
   way can be listed again, with a server time no known base covers or with none. It is still not taken for a clone's:
   every name this device uploads is also kept, exact (the hash included), in `ks_own_written` — added in the
   transaction that commits the send, cleared by a join and on a disconnect — and step 2 never counts a listed file of
   such a name, nor a base naming one as a fork. That record grows by one name per send until the generation changes
   (about a hundred bytes each), which is accepted. Keeping the names costs only about eight days' worth of this
   device's own names in `sync_applied` — longer for a name recorded with an unknown time, which stays until the
   generation changes (or the connection is cleared).

### Sending

1. **Build the delta** with `platform/DeltaExporter` (`commonMain`; the SQL is `domain/DeltaExportSql`, run over
   `TransportConnections`' per-platform connection), which opens its own connection on a new, empty transport file
   and `ATTACH`es the source database to it:
   - **Ordinary delta** — inside one read transaction: `S = MAX(sync_outbox.seq)`, then the **current** row for
     every key with an outbox entry `≤ S`, plus every row those rows reference (a feed's folder, an article's feed,
     a `feed_tags` row's tag and feed), so the receiving merge never finds a referenced row missing. An article
     with no `heavy` entry is written as a light row; `heavy` counts if **any** of the article's entries is, also one after
     `S`, so no row reaches the cloud before the body it names. A feed's `folder_id` / `folder_updated_at` are written from its
     raw assignment (`ks_feed_folder_raw`) exactly as stored, not the resolved `feeds.folder_id`, since receivers rank
     raw against raw; the folder it names is carried even when it is soft-deleted here. A raw value can name an id
     this device holds no row for — an alias of a folder identity that a merge moved onto its canonical id, or one
     only another device's file used (see "Merge") — and then the file also carries that id's identity: every folder
     edge of its connected component in `ks_v2_edge`, and the folder rows this device holds in that component, so
     the receiver can resolve it (check 9 accepts that). Besides these, an ordinary delta carries the identity edges recorded in the outbox up to `S` (`INSERT OR IGNORE`
     into `folder_v2_edges` / `tag_v2_edges` / `feed_edges`), so an edge only a pre-delta merge brought, and a feed
     edge this device discovered — in a merge or a refresh's redirect —, reaches the devices that receive just deltas;
     an outbox holding only edges still yields a delta.
     Because `S` and the rows come from one snapshot, any write
     after it carries a `seq > S` and goes into the next delta.
   - **Limited size.** A delta takes the outbox in order, as much as fits `SendLimits`, and what is left goes into the next
     one, each committed before the next is built, so an interruption leaves only what has not been sent. How much fits is
     estimated from the rows and then judged by the file: one too large is built again of less, and the next
     delta starts from what fitted. At most `DeltaScope.maxEntries` outbox entries are looked at for one, so that a long outbox
     (a join's) is not gone through anew for each. Each delta is closed by itself (check 9). What fits one delta, as nearly every sync does, is one upload.
   - **Rows left behind.** When a body to upload is changed again and again while it is uploaded
     (`MAX_BODY_UPLOADS_PER_DELTA`, 5 times), its row and those after it stay in the outbox for the next sync. Such a sync
     (`SyncOutcome.LeftRowsToSend`) finishes nothing that waits for the send: it leaves the pre-delta file in place, places no
     receipt marker, and records no `last_synced_at`, since what it merged from there may not have gone out yet.
   - **Full send** (when joining) — the same deltas. The transaction that joins queues every row and edge this device holds
     (`domain/JoinQueueSql`: edges, then the rows others refer to, then articles, newest first, as `heavy`); the receive that
     follows drops what the cloud has ("Redundant outbox entries are dropped"), so a device with nothing new sends nothing;
     and the rest goes out as any change does. `full_pending` stays set until the last of these deltas is committed: they may
     be large, so each file of them waits for a network that allows bulk transfers. Feed edges are never dropped: a
     collision this device alone observed may be in no file of the cloud.
   - **A generation's first base** (the first device, a reset, a repair, a migration) is written in the order **body files,
     segments, base, pointer**, so no file ever names what is not in the cloud (`DeltaSync.sendFirstBase`). The bodies held are
     uploaded first, those of visible articles and the newest first. Then one read transaction copies the rows without their texts into
     a snapshot (`ks-first-base.db`; others can read the database meanwhile, but in rollback-journal mode not write to it, so nothing else is done in there), together with the texts changed since, which go into another body file; `S` is read in it
     too, so a later change goes into the next delta. The snapshot's articles are cut into segments, and the base is written
     last. Interrupted, it leaves files no base names; the next try starts another generation but uses the body files again.
     A reset uploads the bodies this device holds anew and names existing files only for those it does not hold.
   - **Orphans are left out, in both.** An article whose feed, or a `feed_tags` row whose feed or tag, this device
     itself does not hold is not written, and their number is logged. Foreign keys rule such rows out, but one written
     while they were not enforced cannot be excluded, and failing the export for it would stop this device's sends for good.
     The row stays in the local database (the app shows it nowhere) and counts as sent, but `ks_left_out` keeps it, recorded
     no later than its outbox entry goes: before each send, a recorded row whose feed and tag are here by then is queued. An
     article is found by its id or guid, and for a tag assignment all of them are queued, since the feed or tag that arrived may
     have moved the row to another id. Any other dangling reference still fails the export.
2. **Record before uploading**: the file is named by the hash of the exporter's own output (never opened for writing
   again — on Android that would add `android_metadata` and change its bytes), written compressed to the app's data
   directory as `pending-<n>.db.gz`, and `ks_attempt = (n = ks_last_seq + 1, name, S, full, when the body files it names were listed)` is recorded. A file with no
   rows at all (only rows left out, above) is not uploaded: the outbox entries it covered are deleted at once.
3. **Upload** with `create(name)`. An "already exists" answer means the same file is there (same name, same
   content), which counts as success — but only once `metadata` finds a file of that name: a storage can answer a
   conflict having written nothing (a lock, a throttled or refused write), and committing then would drop changes that
   never reached the cloud. If the lookup finds nothing, or fails, the sync fails with the send still recorded, and the
   next sync sends the file again (step 0); a lookup lagging behind the write only postpones the send that way.
4. **Commit**, in one transaction: `DELETE FROM sync_outbox WHERE seq ≤ S`, `ks_last_seq = n`, add the name to
   `sync_applied`, clear `ks_attempt`. Then delete the saved file.

Wherever this is interrupted, nothing is lost or doubled: unsent changes are still in the outbox, and a file that
did reach the cloud is re-sent under the same name before the commit (step 0 of the flow).

### Bodies

An article's row says which body it has (`body_kind`, `body_hash`); the text is somewhere in the cloud, and a device
fetches it when it needs it. **A body a row in the cloud names is always in the cloud** is the rule everything here keeps:

- **Where a text goes.** A delta carries a body of up to an eighth of its unpacked size limit (4 MiB) with the row (`SendLimits.inlineBody`), so
  an ordinary change is one file, received whole. Larger ones go into body files first (`domain/BodyUploader`), each recorded in
  `ks_body_location` once it is in the cloud, so an interrupted upload goes on; the delta then says where they are. A
  fold moves the bodies its deltas carry into body files. A device that names a body it does not hold passes on its places,
  and one that learns of a new place from a generation it has left queues the article naming the body, since recording a place
  changes no row (`MergeSql.transportPassedOn`).
- **What a place is worth.** A body file is named as the place of a body only while the listing shows it and every copy is at
  most `KS_BODY_FILE_REUSE_MS` (15 days) old by the server's clock — half of the shortest time in which it can go; otherwise
  the text is uploaded again. A base or delta naming body files is begun within `KS_BODY_FILE_NAMED_WITHIN_MS` (5 days) of the listing
  that showed them (a generation's first base, of the look at where the bodies its device does not hold are), and its
  upload is over within as long of when it was begun, by the device's own clock (a first base can carry an earlier creation
  time), so nothing names a body file older than 25 days,
  5 days short of the earliest deletion. A send asks both, the latter right before the upload and again after it, before what it
  carries counts as sent: a sync that stood still for longer (a device asleep) fails instead, and the next one looks again. A
  send to be resumed too late for it is dropped, and the same sync sends its changes anew. A base's segments go up before it without
  being asked about, since nothing reads them but through it. A
  fold asks before it uploads its base; the texts it moved are still in the deltas, which stay as long as one of the base's body
  files is missing.
- **Receiving.** The name decides which body wins ("Merge"), so a row without its text decides like one with it, whichever arrives first.
  `articles.held_body_hash` is the name of the text actually stored. While it differs from `body_hash` the article **wants** its
  body: the older text stays readable, and is never sent.
- **Fetching** (`domain/BodyFetcher`). After its send a sync fetches the bodies *visible* articles want, the newest first, file by
  file, and stores every wanted body a file holds. A body is found, checked and stored by its hash alone — never by article or feed id — in
  the rows still naming it, so a re-keyed article gets its own, and one edited meanwhile keeps the newer. Nothing of it
  is recorded for sending. The lists and counts are told once, when the texts are searchable, since none of them shows a text; an open article waiting for its own
  is told of each (`SyncRepository.storedBodies`). A body that cannot be had fails no sync: the article keeps wanting it, and the next one tries
  again. With no usable place known, the listed bases and their segments are read again for their places, newest base first,
  each file on its own: what one says is used though another cannot be had.
  A file that is gone costs only itself. One the storage refuses, though it is not known to be gone, or this device cannot save
  or check for now (a disk without room for it, say), is passed over, and
  `KS_BODY_FETCH_MAX_REFUSED` (3) of them end the fetch for this sync, and as many the search for places. From the first one
  on, the rest is taken in random order, and a base ends its turn at a refusal, the last allowed one being left to a base
  taken at random, so that the same files failing at every sync never keep the others from being reached for good.
- **An unusable body file.** One that failed its check, is too large to download, or is of a format only a newer version reads, would be the same if downloaded again. A sync leaves it
  alone (`domain/UnusableBodyFiles`) until the listing shows another revision or size, the app reads another format, or a day
  has passed. A copy the storage gave in place of the listed one (Google Drive can, when that is gone) says nothing about it and is not remembered. A file not there, not reachable, or not saved for a fault of this device is not remembered, and an article the user opens always tries. This
  only spares downloads: it never counts as a lost body.
- **A damaged body file** can keep its size, so no listing shows the damage. A device that finds one whose contents are not what its name
  says, in two downloads and with one copy listed, places the marker `ks-p-…-unusable.json` beside it, best effort: it remembers the file as damaged itself
  (`ks_unusable_body_files`), marked or not, goes by that from the same sync on, and tries again to mark it in its next one. From then on nothing new names the file, and a fold makes it anew as one that is gone ("Bases and Garbage
  Collection"), so the texts are there again as soon as a device holding them, or finding them in a delta, folds. A file that is
  only too large or of a newer format is not marked.
- **A hidden article** (deleted and not starred, `articleVisibleSql`) keeps its body in the cloud, with no time limit, but no
  device downloads a file for it in an ordinary sync. It is stored if a file downloaded for another body holds it as well, and a
  device fetches it where it could otherwise be lost: before leaving its generation, if no file sure to stay has it. While that cannot be had for now, the
  device stays where it is; one whose files are gone or unusable is passed over. Once the article is visible again — a device that did not know of the deletion stars it, say — it wants its body
  like any other, and the cloud has it, but for that case, even if no device that ever held it still syncs. A user about to leave this storage can have it fetched as well:
  the confirmation of a disconnect or switch counts the articles, hidden ones included, whose bodies are not here, and "Download first" runs a manual
  sync that fetches those too (`syncForAllTexts`; "Disconnect / switch"), followed at once by another if it ended by replacing the pointer's generation ("Self-repair"); the two count as one sync, a completed receive only if neither missed anything, which is told once the second is done. An update of the app the first asked for is still asked for when the second fails with a plain storage error; the sync has failed all the same, so `last_synced_at` is not recorded and a sync deferred for the network stays deferred.
- **Opening an article** whose body is not here fetches it at once (`SyncRepository.fetchBody`), beside a running sync and on a
  metered network too, since the user asked for it. That text is stored first, and shown, and the others wanted of the same file behind it. The neighbours a reader keeps ready are not fetched. If it cannot be had, the reader says why
  (`domain/BodyProblem`: not connected, sign-in needed, unreachable, not found, a fault of this device, a file of a newer version) and what to do. A disconnect, connect or switch stops the fetch, and what it met
  over the old connection is not told (credentials being revoked answer like an expired sign-in): once that change is done it begins again
  with the connection there is, or says that there is none.
- **A text that is not what its name says** would make every receiver refuse the body file holding it: a sender that finds one while
  building the file makes the article name the text it holds, as an edit would. A body is read in pieces small enough for Android's
  `CursorWindow` (`ArticleBodyReader`, `forEachBlob`), so an edit can fall between two of them; a text that does not match is
  therefore read once more in one transaction, and only that decides.

Rows stored before schema version 4, and those of files older than format 4, are named by
`data/local/ArticleBodyHashes` and `platform/TransportBodyNames`; the former runs in batches before a sync and records nothing.

### Bases and Garbage Collection

**When.** After sending, once the listed deltas no known base covers reach `KS_COMPACT_MIN_DELTAS` (100) files or
`KS_COMPACT_DELTA_BYTES` (8 MiB), or as soon as there is one while no base is listed — a fold costs what the deltas hold, not what the base does. One fold takes in about
`KS_COMPACT_MAX_INPUT_BYTES` (32 MiB) of deltas; the rest waits for the next. Bases this device does not know are downloaded
first — they may cover those deltas already — and the thresholds checked again. Any device may fold; two folding at
once is safe. Folding is skipped on a metered network or under Data Saver / Low Data Mode, even for a manual sync
(`NetworkUsagePolicy.compactionAllowed`), and may be cancelled at any point — a fold's delta downloads run
`KS_DOWNLOAD_CONCURRENCY` at a time as in "Receiving", so when the network stops allowing the fold, the downloads
already running finish (a few small files) and no further one starts. Nothing waits for a fold: a transient
failure is logged and left to a later sync, one whose directory came out larger than a device accepts (`MAX_SYNC_DB_SIZE_BYTES`) is not
tried again until the app restarts (the deltas stay, and every device receives them), while a corrupt or too-new input is reported like any other cloud file.
A fold's downloads record the copies of every delta of the generation not in `sync_applied`, and of every file
`ks_departure_copies` already holds, as the ordinary receive's do ("Receiving afterwards" under "Never pointed at
again"); a failure to record one is a local failure, not the fold's, and fails the sync.

**How.** Every base that no other base dominates, plus every listed delta none of them covers, is validated and
folded with `ReduceSql` into a new base, in the order of a first base (body files, segments, base): the texts the deltas
carry go into body files, their articles into new segments, and the feeds, tags and so on into the new directory. **The
segments and body files of the bases folded are taken over by name**, neither downloaded nor uploaded. A base with a segment that is not
listed with its size is no input. A base is **never built from the local database**: the local merge skips
rows its guards reject (a feed whose URL main holds under another id, an article whose feed main lacks, say), and a
base built from it would silently drop them for every other
device. The new base is named `ks-<gen>-b-<dev>-<n>-<createdAt>-<hash>`, `n` one above this device's highest listed
base, and `<createdAt>` is the server time of the listing the fold works from (`listingServerNow`: per listed file
its server modification time plus its age, the earliest of them) — or the folding device's clock when that is
earlier. Never later than the device's clock, because an earlier build reads the base's cutoff against the deltas'
creation times alone (device time): a date past the folding device's clock would move that cutoff later and let the
earlier build imply — and collect — a delta the fold never saw. With the device's clock not behind the server, the
creation time is the listing's server time. A listing with no server time at all folds nothing; the fold waits for one
that has it.

The coverage is combined per device (`CoverageState.combine`). Two input bases whose heads for a device are one
**lineage** — either side's head is the other's head, one of its checkpoints, or a chain value one of its `ks_seen`
copies records — keep the longer head. Otherwise they **forked**: the higher `seq` heads (for an equal one, the
greater chain, so every device decides alike), the other head becomes a checkpoint, and the losing side's `ks_seen`
copies of that device that the winning side does not hold (the same `(device, seq, chain)`) become forks in
`ks_covered`. A fork is never dropped, whatever a later listing shows: the vector never vouches for a copy off its
chain. `ks_covered`, `ks_seen` and the checkpoints are unions, and every input base's heads become checkpoints. An
input base of transport format 3 (no chains) is never folded.

`TransportFiles.finalizeBase` then extends each head over the folded deltas that continue it without a gap —
**counting only deltas created at least `KS_DELTA_GRACE_MS` before the base's own creation time**
(`ks_covered.created_at` against the base's `ks_meta.created_at`), and for a delta the fold's listing shows, only
when its server modification time is that old too (a listed delta whose time is unknown is never counted) — the same
cutoff a reader applies when it decides what the vector implies. Of several copies of one `seq`, the smallest name
goes on the chain; each copy taken is recorded in `ks_seen` with the chain after it, and its name leaves `ks_covered`
unless another copy of its `(device, seq)` is named there too. Every other name at a `seq` the head reaches is a fork
unless `ks_seen` holds it, and beside a fork the listed chain copy at its `seq` is named too, since a named `seq` is
implied for no copy. `ks_seen` keeps only the names the fold's listing showed, and the checkpoints only the heads of
the bases it showed. A younger name stays: the new base's vector does not imply it, so without its name the base would
cover a delta it folded by neither rule.

Since a vector implies only the copies on its chain, a copy a fold never saw — a clone's duplicate, or one missing from
the fold's listing, however old — is never implied: it is named as a fork by a later fold that meets it, and no base
that does not hold it can replace one that does (garbage collection, below). Both sides compare the same values: the
fold writes its listing's server time as the base's creation time (an earlier one when the device's clock is behind,
which only makes the vector imply less) and judges each delta by that listing, and a reader compares the delta's
server modification time from its own listing with the base's creation time. A modification time is never earlier
than the upload that created the file, so a resent or re-uploaded file only looks younger. The first base of a
generation (`b-<dev>-1`, "Joining"), whose own chain entry is written directly rather than extended, is read by the
same rule. The new base is uploaded with `create`; an "already exists" answer is taken as the same base being there
without a lookup, since garbage collection confirms a base with `metadata` before deleting anything on its account,
and a base that is not there is built again by a later fold. If any input fails validation, no base is built.

**Smaller and fewer files.** Taking segments over leaves some small, and an article changed since is in two of them. So a fold also:

- makes one segment of 4 to 16 small ones (`KS_SMALL_SEGMENTS`, `KS_SMALL_SEGMENTS_AT_ONCE`; small is under a quarter of the size
  limit);
- **writes every segment anew**, each article once, when the segments hold more than `KS_REWRITE_ROWS_FACTOR` (2) times as many
  rows as there are articles — counted here, or as `ks_rewritten_rows` left it, so a device holding fewer articles does not do it at every fold;
- at such a rewrite, moves what is left of a body file of which less than half (`KS_REPACK_FRACTION`) is in use into new
  ones. **What is in use is judged by the articles of the cloud alone, never by the local database**, so a change not sent
  yet cannot cost others the text it replaces. A body cut over several files stays where it is;
- replaces a body file that is gone (not listed and not found by name, or of another size) or marked as damaged ("Bodies"): its texts are taken from this device's
  articles, or from the deltas still there. Each device does so once per file (`ks_lost_body_files`).

**Garbage collection** keeps "no change is ever unreachable" true. A base is a reason to delete another base or a delta only
while every segment and body file it names is listed with the size it was uploaded with: what it would replace may hold the only
copy of those rows or texts. A body file marked as damaged counts as missing until this device has made it anew as far as it can
(`ks_lost_body_files`): a delta may hold the only good copy of a text in it, but a text nobody has must not stop deletions for good.
Even then a base naming such a file is a reason to delete a delta or another base only if that fold looked through it (`ks_lost_bodies_searched`),
or if it was written more than `KS_DELTA_GRACE_MS` (7 days) after the file was marked, by the server's clock, when every device's listing shows the marker
and nobody relies on the file any more. An older base matters because it can be the last to say in which sound file a text still is, one a fold has since moved
out of there into the file now damaged: so the fold reads the places in the listed deltas and in every listed base that is no input of its own, and takes the text from any
sound file, however old and even if the listing does not show it. What a listing missed then stays, and the next fold looks through everything anew; what could not be read stays until a later such fold can.
A fold the network stops on the way records nothing.

- A delta may be deleted only once a base that is not being deleted in the same collection implies it **by its
  vector** — by the server time this listing shows, as a reader judges it (`BaseCoverage.impliesByVector`) — the base
  confirmed with `metadata` just before, and the delta itself was created at least `KS_DELTA_GRACE_MS` (7 days) ago
  by the creation time in its name (`BaseCoverage.coveredBefore`), and every listed copy of it is that
  old by the server's clock too (`CloudFileEntry.serverAgeMillis`; a copy whose age is unknown keeps it) — so a device that syncs within a week catches
  up from deltas alone, without downloading a base. The base itself must be that old by the server's clock as well:
  this listing shows it, and every listed copy of its name with a known age of at least `KS_DELTA_GRACE_MS`
  (`listedCopiesOldEnough`); a base this sync has just folded is never the reason. This keeps a device that
  syncs within the grace period from finding a delta gone before the base that holds it shows in its listing. Since a base deletes another only once it is
  old itself (below), a base that old always stays however often bases are rebuilt, so deltas keep going on its
  account; a delta therefore goes at the earliest about twice the grace period after it was written (a fold implying
  it once it is old, and that fold old in turn).
- A delta a base only names (`ks_covered`, forks included) is not deleted on that account. Once deleted, its name would no longer be
  listed, and a base naming it would be weighed against other bases (below) by the device-time rules: an older base
  whose vector implies the delta by its writer's clock alone — a clone's late duplicate, written by a clock running
  behind, which that base never folded — could then dominate the base that names it, when that base is dated earlier
  (folded on a clock running behind), and the delta's change would be in neither. A named delta goes instead once a
  later fold, listing it, drops its name and extends its vector over it (`TransportFiles.finalizeBase`, once it is old
  by both clocks): once that fold is old, in one collection the bases go first, while the delta is still listed, so the
  later base dominates the one naming it by the server-time rule, and then the delta goes. So normally no base names a
  delta once it leaves the listing. A naming base can still remain — when its deletion fails (logged, and tried again by
  a later sync), or when the later base does not dominate it (dated earlier, folded on a clock running behind) — and the
  device-time judgement of its unlisted name cannot cost the change either way: the delta went only on the account of a
  base whose vector implies it by the server-time rule, and that base holds the change. The
  price is cloud storage: a named delta stays past the grace period until the next fold, which comes only once new
  deltas reach the thresholds above (a named delta does not count toward them), and the copies a fold names because
  it cannot drop their names stay for good — a fork and the chain's copy beside it, and, while a listing
  shows no modification time for one delta of a device, that delta and every later one of that device, which the
  vector cannot extend over. Nothing is lost, and a device joining from a base does not download them: the base
  names them. See "Delta sync: a delta a base only names stays in the cloud storage" in
  [known-issues.md](known-issues.md).
- A base may be deleted only while another base strictly dominates it (confirmed with `metadata` just before): created
  no earlier (so the other's vector implies everything this one's does), a vector at least as high in every component,
  every delta it names explicitly covered by the other too — a clone copy it lists must be listed by the other, not
  merely implied —, and then more coverage, or for equal coverage a later creation time, or for an equal time too a
  greater name. On top of that the chains must show that the other folded every copy this one did
  (`BaseCoverage.dominates`): each of this one's heads is the other's head, one of its checkpoints or a chain value of
  its `ks_seen`; every fork this one names is a fork or a `ks_seen` copy of the other's; and every `ks_seen` copy of
  this one's that the listing shows is a `ks_seen` copy or a fork of the other's. A head with an unknown chain (a base
  migrated from version 3) is never matched. These only narrow the relation, so two devices can never delete each
  other's bases. A base that never folded the copy another implies at a `seq` cannot replace it, so a fold whose
  listing missed a file or a base leaves both in place until a fold that lists both replaces them. The dominating base
  must also be old by the server's clock, as for a delta's deletion above: listed, and every listed copy of its name at
  least `KS_DELTA_GRACE_MS` old. A base dominated within the last grace period therefore stays until its dominator is
  that old. The price is cloud storage: up to one grace period's worth of superseded bases (one per fold in that time)
  stays before it goes, and two forked bases stay until a fold of both; nothing is lost.

- **A segment** goes once no base names it. A listing can miss a base, so this takes: every listed base read; every base a
  listing ever showed this device and this one does not looked up and found gone; and the segment seen unnamed, and every
  listed copy of it being, at least `KS_DELTA_GRACE_MS` old by the server's clock (`domain/UnreferencedFiles`).
- **A body file** goes once nothing can name it: the same as for a segment but with `KS_BODY_FILE_GRACE_MS` (30 days) — twice as
  long as anything new may name it —, no listed delta names it, no file of another generation is listed and this device receives from none
  (so a reset's previous data stays recoverable for as long as a listing shows it; one that misses it can start the count, and so the deletion, early), and the pointer is still the one this sync read. Before a device leaves
  its generation it looks up the places of the bodies it does not hold, so what it sends elsewhere names files that stay; a text
  found only in a file that may go is fetched first, and sent anew. While
  the network forbids that, or reading fails, it stays in its generation (a base that is unusable or not all there is not waited for,
  nor is a file that cannot be had, as defined under "Never pointed at again": the body then goes on being looked for where it was said to be, and in the bases once
  they can be read). A
  reset that cannot read them for now fails too, with nothing changed, and can be tried again. One that stops later on has already joined
  its new generation, while the others are still in the one it left, and can move bodies there: until a pointer is known to name
  its generation, a device looks through the ones it left as well (`ks_body_places_in`). The marker of a damaged body file goes only after the file, once it is 30 days old itself.

At most `KS_STALE_DELETE_MAX_PER_SYNC` segments and as many body files go in one sync; bases and deltas have no such limit. The bodies of current versions are never deleted, so the data grows with the library;
only superseded versions and duplicates are reclaimed.

**Cost of a new device.** The base's directory, its segments (every article's row, at most about twice over), the deltas
below the thresholds, and the bodies of visible articles only.

### Stale Generations and Archives

The files of a generation the pointer no longer names are never read again, and neither are the pre-delta archives.
A sync deletes only what this build — or a later one — has marked as never to be used again, once it is
`KS_STALE_GENERATION_GRACE_MS` (30 days) old by the cloud storage's clock (`domain/StaleCloudFiles`,
`domain/StaleGenerationCollector`); until then it stays recoverable by hand. What earlier builds left — generations
with no marker, archives named `keryx-YYYYMMDD-HHMMSS(-N).db.gz.bak` — stays for good: they were made under the
promise that nothing is deleted. So does a file this build renamed to that form ("Resetting (Archiving) Cloud Data").

- **Retirement marker.** An empty file `ks-<gen>-v4-retired.json`, or `ks-<gen>-<new>-v4-retired.json` when a reset replaced
  `<gen>` by `<new>` (written with `create`; one already there is fine — but only once `metadata` finds it after the
  conflict, since a storage can answer a conflict having written nothing; otherwise the write counts as failed —, never deleted), marks generation `<gen>` as one
  the pointer will never name again. A reset's marker names the generation that replaced it, so every reset of a
  generation places a marker of its own, dated by that reset: a generation made current again with its marker left in
  place (by an earlier build, a pointer rewritten by hand, or Google Drive's duplicate pointer) and then replaced
  once more by a reset is kept for 30 days from that later reset; a self-repair below places no such marker, but a
  receipt marker, which dates the files' deletion the same way. The markers alone do not guarantee that, though: a reset's
  marker is written after its pointer, best effort, and only the resetting device holds the record that finishes a
  failed one — another device places it only once it reads that pointer ("Orphaned generations" below) —, so for a
  while — or for good — other devices list the new pointer with only the generation's older marker, which can already
  be past 30 days. The pointer's own age covers that (see "The cloud storage's clock"
  below). An earlier build (transport format 3) places the same markers without `-v4` (`ks-<gen>-retired.json`,
  `ks-<gen>-<new>-retired.json`), and reads only that form; this build reads both. Either form retires the generation —
  it sets off the self-repair below and dates the retirement — but only this build's form lets a file of transport
  format 4 or later go ("What" below): this build places a marker only once what the generation holds has reached
  the current generation (received before leaving it) or
  is discarded by a reset — an orphaned generation received in full, and a generation a device left after receiving
  from it or moved from, gets a receipt marker instead, which counts only while the pointer names the generation its
  changes were sent into ("Orphaned generations" below) —, while an earlier build, which cannot
  read that format's file names, marks a format-4 generation having received nothing from it whenever its name lookup
  misses the pointer ("Moving from transport format 3"). It is placed only when that is known:
  - a reset that replaced the pointer marks the generation it replaced (when it knows it: `ks_generation` if the
    pointer's revision is the known pointer revision, else the downloaded pointer's, whose revision must be the one the write is
    checked against). An unusable pointer — which the reset repairs — or one changed since it was found leaves it
    unknown (any other failure to read the pointer fails the reset before anything is written, since the pointer may
    record an earlier reset's discard, see "Orphaned generations" below); the reset then marks its own
    generation (`ks_generation`), which it leaves whatever the pointer named, the same way — recorded before the write,
    marked once the write is known to have won, never before the write: a write that fails leaves the pointer naming
    what it named, possibly that very generation, and a marker on it would set off a self-repair nobody asked for. It finds the
    pointer as step 1 does — by name, then through the known pointer revision — so a name lookup that misses the pointer does not
    make it create a second one. A reset that finds no pointer either way creates one, and records `ks_generation`, when a
    pointer is known to have named it (a pointer revision is known), as the generation it replaced — naming it in the
    pointer's `"replaced"` too, which is `null` otherwise — but a creation's
    success is not taken as winning: on Google Drive it can land next to a pointer both lookups missed, which goes on
    naming the old generation, so only the next sync's step 1, reading the pointer naming `<new>`, settles it (see
    "Google Drive: an upload can overwrite another device's upload unnoticed" in [known-issues.md](known-issues.md) for
    a hidden pointer naming another generation). A reset leaving a generation of its own that the pointer it replaces
    does not name — the pointer names another generation, or none is found while no pointer is known to have named its
    own — does not discard it: it leaves it as a sync leaving it for such a pointer does, receiving from it, then
    recording it in `ks_retire_lost`, then joining, and retiring it with a receipt marker after a later sync's send
    ("Never pointed at again"). Before the
    pointer write it records `ks_retire_pending = <old>|<new>`; once the write is known to have won, the pair moves to
    `ks_retire_confirmed` (in one transaction), the marker `ks-<old>-<new>-v4-retired.json` is tried, and the pair leaves
    `ks_retire_confirmed` once it is placed. A confirmed pair is retried by every sync's step 1 with no winner to check,
    and a later reset's record never overwrites it. The write is known to have won when it succeeds; when the next
    sync's step 1 reads the pointer naming `<new>` (the write's outcome was never seen: its response lost, or the
    process stopped); or when this device's next reset finds the pointer naming `<new>` and replaces it — recording
    that reset first moves the pair still pending to `ks_retire_confirmed`. Otherwise step 1 drops the pending record,
    as a disconnect drops both records — either way the old generation only stays;
  - a reset that loses the pointer write, and a first device that loses the pointer's creation, mark the generation
    they just created, with `ks-<gen>-v4-retired.json`: only they knew of it. So does a device about to join the
    generation the pointer names (step 1's rejoin) while leaving one of its own that no pointer is known to have named
    (no pointer revision is known — every way its generation becomes the pointer's records that revision) and that it has
    sent into (`ks_attempt` names a file of it, or `ks_last_seq ≥ 1`): a first device stopped after its base and before
    creating the pointer, or a reset whose pointer write failed without a conflict. A generation a pointer is known to have
    named is never marked this way — the reset that replaced it places its own marker. A pointer write that landed with
    its response lost (a reset's, or a first device's creation) leaves the pointer revision unknown, though: if another
    device's reset replaces that pointer before this device reads it, the rejoin marks the generation and records it in
    `ks_retire_lost` too. The generation is retired anyway, so this loses nothing: when the reset marked it too, this
    only adds a marker, which can postpone its deletion (it goes once its newest marker and the pointer a sync reads are
    both 30 days old — see "The cloud storage's clock"); when the reset could not (the pointer it replaced could not be
    read, or its marker was never placed), this is the generation's only marker, and lets its files go after the grace
    period like any retired generation's. The generation is added to
    `ks_retire_lost` before the marker is tried, and removed only once the marker is placed **and** this device has
    left the generation (it is no longer `ks_generation` — normally from the sync after the next attempt joins another
    generation) **and** the pointer it read does not name it — while the pointer names it (Google Drive's duplicate
    pointer, say), the record is what makes that attempt repair it even when the marker just placed is not listed yet,
    and the sync after the repair, reading a pointer that names the replacement, removes it; a marker that failed is tried again by every sync's step 1 (no winner needs
    checking: unlike a reset's marker, which waits until its pointer write is known to have won, this one retires a
    generation this device has lost or is leaving whatever any pointer write's outcome, and a pointer still naming it is
    repaired as above). A device leaving its own generation because no pointer names it any more, or for a pointer
    naming another that did not replace it by a reset ("Never pointed at again") — or a reset leaving it for such a
    pointer, or with none found, as above — records it the same way, whether or not a pointer once named it, but places
    no retirement marker: it retires the generation with a receipt marker once a send has carried what it received from
    it ("Never pointed at again" below). A disconnect drops the record, which only leaves the generation unmarked.
- **Never pointed at again.** When no pointer is in place, this build never points at a generation that already has files.
  In step 1's `SyncCloudPointer.Absent` case a device that has a generation of its own — a first device interrupted before
  creating the pointer, or one whose generation's pointer (and perhaps the marker a reset retired it with) was removed
  from outside the app; nothing in the cloud tells the two apart — does not resume into it or re-create its pointer, but
  leaves it, whether or not it has sent into it itself (its full send may have been deferred while the other devices
  sent theirs). It leaves in this order: first it receives what the other devices sent into the generation ("The
  receive" below); then it records the generation in `ks_retire_lost` ("Retirement marker" above) and in
  `ks_retire_lost_after_send`, in one transaction; then it creates a new generation as the first device does ("Joining, Reset,
  Disconnect") — joins it, uploads its full state as the base and creates the pointer (`create`, carrying
  `"created":true`) — and goes on with the sync there. It places no retirement marker for the generation: it retires it
  with a **receipt marker** `ks-<gen>-<into>-<hash>-v4-received.json`, as a device that took up an orphaned generation
  does ("Orphaned generations" below), placed after a sync's send into `<into>`, the generation the pointer names, once
  every file the listing shows of the generation has been received (recorded as seen, none awaiting an update, no
  other unseen copy recorded) and the pointer is still at the revision that sync read. What the receive merged is in
  this device's database alone until a send carries it, and a retirement marker would let any device delete the
  generation's files 30 days later whatever became of that send: should this device stop before its send and never
  sync again, or should a reset discard the generation the send went into — the device read the pointer, then a reset
  replaced that generation, then its send went there —, a change only the left generation held, sent by a device that
  has since stopped syncing, would go with them. A receipt counts only while the pointer names `<into>`, so in the
  second case it stops counting, and every device takes the generation up again and receives from it — for a generation
  of transport format 4. A format-3 one (a device joins it before moving from it, "Moving from transport format 3" step
  2, and leaves it this way should the move not complete) is never taken up as an orphaned generation, so only the devices that
  left it this way or moved from it, which go on receiving from it, do (see "Delta sync: a format-3 generation whose receipt stops counting is
  received only by the devices that were in it" in [known-issues.md](known-issues.md)). Once every part
  of the receipt is placed the generation leaves `ks_retire_lost_after_send` and `ks_retire_lost` together, in one
  transaction; the receipt, counted or not, then has a pointer naming the generation repaired, as the lost record did.
  Until then every sync's step 1 leaves the generation unmarked, and this device does not take it up as an orphaned
  generation (another device may, for a format-4 generation, which only receives from it once more and places a receipt of its own after its
  send); a restart neither loses the wait nor shortens it, and a generation this device is in again (a pointer naming
  it once more, which the `ks_retire_lost` record has the sync repair — a repair that places no retirement marker for it,
  "Self-repair" below) stays waiting until it has left it again, its receipt then naming the repair's generation. One
  this device no longer receives from — its receive ended, which happens only once another marker lets its files go —
  leaves both records with no receipt. The record comes before the join, so however the attempt ends after it — a
  failed full send, a pointer creation lost to another device, the process stopping — a later sync places the
  receipt. So every pointer this build writes names a generation created for
  it, and a generation retired by another device's reset is never made current again here, even once its pointer and
  its marker are both gone.
  - **The receive.** It is an ordinary receive ("Receiving"), so a change only a device that has since stopped syncing
    sent there is merged and carried by the new generation's base — the generation's files go 30 days after its
    receipt marker. It is exhaustive, though: as when joining, every listed base this device does not know, or knows to cover
    something it lacks, is fetched however recently the device received, since a change only a base holds — its delta
    garbage-collected, perhaps still listed — would otherwise be left behind as seen ("Receiving afterwards" below). A device that sent nothing and finds nothing only places a receipt marker naming no file for a generation
    without files, which is harmless. The receive never waits for what is missing: a delta garbage-collected or a base gone only keeps that
    device's cursor below it while everything else is merged; and no clone check runs, since whichever copy wrote a
    file, the full send carries what was merged. A receive that fails fails the sync, and the generation is left only
    by a later sync — never without its files received. A file that cannot be downloaded stops none of the others: they are
    fetched and merged, and the sync fails with it afterwards. Only once it **cannot be had** — its download failed in at
    least 3 syncs (`KS_UNOBTAINABLE_MIN_FAILURES`), the first at least 24 hours ago (`KS_UNOBTAINABLE_AFTER_MS`) by the
    server's clock, with no success since (`ks_failed_downloads`) — is the generation left without it, not settled, so
    receiving afterwards goes on asking for it. The same rule ends the search for the places of bodies before leaving ("Bases and Garbage
    Collection"), and lets receiving afterwards take a base without a segment that has been missing for that long. A file refused for good thus never keeps
    a device in a generation — though several can take a day each, since a sync asks for a few only —, and a passing failure never leaves a change behind. Failures that say nothing of the file do not count: rejected credentials, a download
    this device could not save, unpack or check, a sync that could not tell the server's time. After 3 failures in a row
    (`KS_DOWNLOAD_FAILURES_IN_ROW`) the rest of the receive is left to the next sync, which tries the files that failed
    last, so every other file is reached; what the failed attempt learned of the copies — its listing's
    entries and those a download's fallback by name reached — is kept for that sync, with what the ordinary receives
    before it recorded of the files this device has not merged (`ks_departure_copies`, "Receiving afterwards" below) — with one
    exception: cloud data the receive finds unusable
    (`CloudDataIncompatibleException`: a corrupt file, or a constraint violation that "Merge Failure Classification"
    pins on the cloud rows). Failing the sync with it would offer the cloud-data reset and suspend automatic syncs
    ("Automatic-Sync Suspension"), and a reset replaces the generation the pointer names — a sound one — not the one
    being left, whose data a reset would discard anyway. So the receive stops there, and the device leaves the
    generation all the same: the record, then the new generation or the join, and the receipt marker after a send. A receive folds every file it
    fetches into one file and merges that once, in one transaction ("Receiving"), so nothing of the stopped receive is
    merged, except what a base with segments had merged before the unusable file (step 2 of "Receiving"): what this device merged from the generation in earlier syncs is kept and carried by its full send, and only
    what those syncs settled is recorded as seen. Every other file is left to the trailing receive ("Receiving
    afterwards" below), which merges the files it fetched before the unusable file and stops there: that file alone is
    left only in the generation's files, recoverable by hand until they are deleted 30 days after its marker, while the
    files after it are received by later syncs. Should merging the files fetched before it find the data unusable
    too, they are merged one by one, so only a file shown unusable on its own is left unmerged ("Receiving
    afterwards").
  - **Receiving afterwards.** The receive before leaving sees only what its listing shows: a delta that listing did not
    show yet (Google Drive's `files.list` can lag behind an upload, "Listing"), or one uploaded after it, would
    otherwise be left only in the generation's files, even though the device that sent it may never sync again. So the
    join records the generation left, with the names of the files that receive settled — merged then or before, covered
    by a base merged or known, or found gone — in `ks_trailing_receive` (in the join's transaction); a file it listed and
    did not settle (one after an unusable file, say) is not recorded as seen, so it is received like one it never listed —
    only the revisions of every listing entry of its name, and of every copy a download's fallback by name reached or a
    failed download's lookup by name found, during that receive or an earlier attempt at it, are recorded with it, as
    below. That receive records the listing's entries of every listed file not in `sync_applied` in one transaction
    before any download, as the trailing receive does, each copy a fallback finds as it is found, before its contents
    are requested, and the copy a failed download's lookup by name finds before the failure is returned
    (`ks_departure_copies`, each in its own transaction), so an attempt that fails or stops keeps them: the next attempt asks after them before taking a file as
    gone ("Gone meanwhile"), even while its listing still shows only a copy deleted since, and a file an earlier attempt
    listed or reached that the next one's listing omits is not settled either (unless `sync_applied` holds it). The
    ordinary receive of the generation, in every sync before the one that leaves it, records the same way the copies of every file of it this
    device has not merged (not in `sync_applied`) — every listing entry of each such delta, and of each file
    `ks_departure_copies` already holds, before any download, a base's right before the receive downloads it (a base it
    does not fetch holds nothing beyond the deltas already merged and the unmerged listed deltas recorded before any
    download), and the copies its downloads, and compaction's ("Bases and Garbage Collection"), reach by name or a failed
    download's lookup by name finds, as each is found — so the receive
    before leaving asks after the copy of a file whose ordinary download failed even when its own listing shows only a
    copy deleted since, or none, and its lookup by name lags. A file leaves `ks_departure_copies` once it is in
    `sync_applied` or covered by a base this device has merged, in the transaction of the receive that drops stale names
    from `sync_applied` (so a merged name never comes back as unsettled once it has left `sync_applied`; a sync whose
    unmerged files and their copies are unchanged writes nothing). The join moves the copies
    of every file not settled into `ks_trailing_receive` and clears `ks_departure_copies`, as every join of another
    generation does, since the generation they were reached in is then no longer being left; a rejoin of the same
    generation after a clone was detected (step 2 of "Sync Flow") keeps them, since that generation is still the one being left. A
    join of a generation this device left and still receives from — the pointer naming it again — does not drop what was
    learned of it: in the same transaction it moves the revisions `ks_trailing_receive` holds for that generation's unseen
    files (known, and awaiting an update) into `ks_departure_copies`, with the transport schema version each file awaiting
    an update was met as — one recorded without a revision moving by name alone — so a receive before leaving it — the
    self-repair of a retired generation the pointer names, say — asks after those copies before taking a file as gone, and
    the join that then leaves it moves them back: the known ones as known, and those awaiting an update — unless that
    receive settled them or `sync_applied` holds them — as awaiting an update, with their versions and revisions, whether
    or not its listing showed them. Every
    later sync — the one that left included, after its own receive and before its send — lists
    that generation's files too and receives those not recorded yet: bases first, then deltas, folded into one file
    and merged in one transaction **with capture on** (no `sync_merging`, as the pre-delta merge), which records their
    names in the same transaction. Before downloading anything, it records the revisions of every listing entry of every
    file it has not seen (in one transaction), and then every copy a download's fallback by name reaches or a failed
    download's lookup by name finds, as it is found, so a copy a listing once showed, or a fallback or lookup found, is still asked after when later listings
    and name lookups miss it: a failed download counts as a file gone only once every copy recorded for it, not only this
    listing's, is absent and its name finds nothing ("Gone meanwhile"), and a revision whose lookup finds nothing is
    dropped once another copy is found. It updates no `sync_applied` or `sync_cursor` and prunes no outbox entries, so what
    it changes is recorded in the outbox and reaches the current generation with this sync's send, while a row it
    brings unchanged records nothing (a stamp the triggers do not watch is queued by the merge itself, see "Local
    Bookkeeping"). It never fails the sync, since the generation left is not the current one: a
    file that cannot be downloaded is left unseen and the others are received without it, up to 3 failures in a row, the
    files that failed before being tried last; any other transient failure is logged and tried again by the next sync; a base waits for a network that allows a bulk
    transfer ("Network Gate"), while deltas are still received on a restricted one, and it stays unseen while a segment of it is
    missing or waits for such a network (nothing of that base is merged until then); and unusable cloud data offers no
    reset — a file found unusable is recorded as seen and merged not at all, the files that receive fetched before it
    are merged and recorded as usual, and the files after it, and those listed later, are received by the next sync, while of a
    base with an unusable segment only that segment is left out;
    when the merge itself finds the data unusable, which does not tell the file it came from, nothing is recorded for it
    yet: each file it folded is merged alone, in fetch order, recording its name — a file whose own merge finds the
    data unusable is recorded as seen and merged not at all, and the next goes on, while a transient failure stops there
    with what was merged so far recorded — so only a file shown unusable on its own is left unmerged (a fold equals the
    files it replaces, so merging them one by one loses nothing). A file of a newer transport schema (`SchemaVersionException`)
    is not unusable but needs an updated build: it is left unseen — not recorded as seen but, at once, as awaiting an
    update, with the transport schema version it was met as and the revisions of every copy of it this device learns of
    — one name can have several copies on Google Drive, a resend creating a second one that Drive's create race may later
    delete either of — every listing entry of the name (also in a sync whose receive does not reach the file: a base the
    network holds back, a transient failure on an earlier file), the copy its download actually got (the listing entry's,
    or another a fallback by name found; a cached copy adds the revision it was downloaded as) and a copy a
    name lookup finds, a revision whose lookup
    finds nothing being dropped once another copy is found; so the generation's record and its files stay, even while a lagging listing omits the file — while the files after it are received as usual, and the sync completes all the same and asks the user
    to update the app, as a sync failing with that exception does ("Schema Version"). Every sync asks again while a file
    newer than this build awaits an update there — met by that sync, or listed, or, when the listing omits it, not found
    gone: it counts as gone only once every recorded revision is absent (`metadataListed`, Google Drive's lookup by id,
    which a lagging listing does not affect; asked in order until one finds its copy) and its name (`metadata`, asked
    only then) finds nothing either, so a lookup that fails (logged; it never fails the sync), or a file recorded without
    a revision, asks too — so the request does not lapse with a lagging listing or name lookup; a file found gone, or one
    no newer than the build (the app updated since), asks for nothing. The request lasts through a rejoin of that
    generation: while this device is back in it — the pointer naming it again, its marker not listed yet — every sync asks
    while such a file, moved to `ks_departure_copies` with its version, is still there by the same rule (a listed one counts
    as there, since the ordinary receive does not always fetch a listed file — an unknown base, when that receive is not
    stale and finds no gap; a lookup that finds it adds the copy found there). The ordinary receive there records the
    copies of every file of the generation it has not merged — the known ones the join moved to `ks_departure_copies` and
    those awaiting an update included, and one new to the generation since alike — as a receive before leaving does
    ("Receiving afterwards" above): every listing entry before any download (a base's right before the receive downloads
    it, unless `ks_departure_copies` already holds it), and each copy a download —
    the ordinary receive's, or compaction's ("Bases and Garbage Collection") — reaches by name or a failed download's lookup by name finds as it is found, so the self-repair that leaves the
    generation again asks after those copies before taking a file as gone,
    and a later sync whose listing and name lookup both miss the file still finds it through a revision recorded then, as long
    as that copy is still there (should every recorded copy be deleted while an unrecorded one stays, see
    [known-issues.md](known-issues.md#delta-sync-a-delta-reaching-a-left-generation-after-its-grace-period-is-not-carried-over)); and
    the self-repair that leaves it again asks in its own completed sync, the join having recorded the file as awaiting
    an update once more. Asking never drops a file from the record; a lookup
    that finds it records the copy found by name and drops the revisions found absent before it. The receive after the update
    merges it, if the update comes before the file is deleted: this device's record keeps only its own deletion from
    removing the generation's files, not another device's (see "Delta sync: a delta reaching a left generation after its
    grace period is not carried over" in
    [known-issues.md](known-issues.md#delta-sync-a-delta-reaching-a-left-generation-after-its-grace-period-is-not-carried-over)).
    While the generation is recorded, this device's
    own deletion of stale files leaves its files alone ("What" below). Its record ends in a sync in which its files may
    be deleted ("When" below), every file listed there has been seen, and every file awaiting an update, and every file
    an earlier listing showed (that sync's, the receive before leaving's) that has not been seen, is gone — absent from
    the listing, every recorded revision absent (`metadataListed`), and not found by name (`metadata`), the rule a listed
    file's failed download uses ("Gone meanwhile"); a file listed before and found gone so is recorded as seen, merged
    not at all, as a file gone meanwhile is. A file still found keeps the record — and the generation's files — until a
    listing shows it again and it is received, and a lookup that fails, or a file awaiting an update recorded without a
    revision, keeps it too, for the next sync to look again; while such a file stays, each sync in which the files may be
    deleted makes up to one lookup per recorded revision, plus one by name, for it. A generation this device would place
    a receipt for — one still awaiting this device's own receipt ("Never pointed at again", "Moving from transport format
    3"), or any other whose listing shows no retirement marker of this build's form, a file older than the pointer and a
    file no receipt that counts names, such as an orphaned generation taken up ("Orphaned generations" under "Stale
    Generations and Archives") — is looked up so in every sync, its files' age aside: they may go only once that receipt is placed, which waits for those files to be settled, so a file
    found gone is recorded as seen then too, while the record stays until the files may go. Joining that generation also ends it, and a
    disconnect clears it. A delta that reaches the left generation, or first shows in its listing, after that is not
    carried over — see "Delta sync: a delta reaching a left generation after its grace period is not carried over" in
    [known-issues.md](known-issues.md).
  - **Leaving for a pointer that did not replace this generation.** The device that replaces a generation need not be in the generation every other
    device is in: one that missed a reset while offline finds no pointer (removed from outside the app, with the
    reset's marker) and replaces the generation the reset retired, while the devices that took the reset are still in
    the reset's generation, which a device that has since stopped syncing may have sent into. So a device in step 1's
    rejoin whose pointer carries `"created":true` leaves its own generation the same way — the receive above, then the record, the
    join and, once a send has carried what was received, its receipt marker — and that change reaches the new generation through its full send. A reset's
    pointer carries no such field but names the generation it replaced in `"replaced"` ("Cloud File Structure"): a
    reset discards the cloud data, so a device in that generation leaves it without a receive. A device in any other
    generation leaves its own the same way as for a created pointer, and so does every device when `"replaced"` is
    `null` — always the case after a self-repair, which keeps the data of the generation it replaces ("Self-repair"
    below): the reset's or self-repair's revision-checked write may have created a pointer that was
    removed while it ran, after another device had found none and created a generation of its own (a storage that
    does not refuse such a write — OneDrive does not document doing so), or overwritten another device's reset unnoticed
    (Google Drive's check is not atomic), and the devices in that other generation may hold changes no other device
    has. The fields are read from the pointer itself, so a marker that has yet to be listed does not
    change which way a device goes. Should the receive fail, the sync fails and the device stays in its generation,
    recording nothing (unusable cloud data excepted, "The receive" above); one stopped after the record and before the join receives again on its next sync (merging the
    same files again changes nothing) and then joins. A receive this way is made even from a generation a reset had
    retired before the replacement (a device that missed that reset receives from it too), and a generation whose
    files are unusable stops the receive and is left all the same, as in the `SyncCloudPointer.Absent` case.
  - **What it costs.** When only the pointer was removed, a sound generation is replaced all the same: every other
    device sees the new generation and rejoins it with a full send, so data only another device held comes back; what a
    device that no longer syncs sent into the replaced generation comes back through the receive above — by the
    replacing device, and by every device leaving its own generation for the created pointer — and what reaches it
    later, until its files may go, through receiving afterwards. Since the receive before leaving is exhaustive, a
    device leaving may download one base it would otherwise have skipped. An interrupted first
    device uploads its base once more instead of resuming. Since a reset's pointer names only the generation it
    replaced, a device that missed two or more of them while offline (its generation g0, the pointer
    naming g2 and replacing g1) receives from g0 before leaving it and places a receipt marker of g0 after its send, which postpones g0's
    deletion by as much (it goes 30 days after its newest marker); files of g0 already gone do not hold the receive up ("The
    receive" above). After a reset whose pointer carries `"replaced":null` — one that could not read the pointer it
    replaced (the resetting device, too, receives from its own generation first), or one that found no pointer while
    no pointer was known to have named its own generation —, every device receives from its own generation before
    moving, and one whose data there is unusable stops that receive and leaves all the same; so too after every self-repair. Each such device also retires the replaced generation with
    its receipt marker after its send — none when the receipts that count already name every file of it, so normally only
    the first to get there places one —, so the generation's files may stay until 30 days after that receipt rather than
    after the repair.
  - **Races.** Of two devices replacing at once, one creates the pointer and the other loses the creation: it marks the
    generation it created as lost, and its next attempt joins the winner's; both have already recorded the generation
    they left, which each retires with its receipt after its send (the second finds the first's already naming every
    file, and places none). The winner's pointer carries `"created":true`, so the loser's next attempt
    receives from the generation it had just created before joining — only its own base is there, so this costs at
    most one base download and changes no data. (It is not skipped for being in `ks_retire_lost`: a generation whose
    pointer write landed with its response lost is recorded there too, and may hold other devices' changes.) A reset or
    self-repair that loses its pointer write to another's goes the same way: the winner's `"replaced"` names at most the
    generation both replaced (a self-repair's names none), not the one the loser just created, so the loser's next sync
    receives from that one (only its own base) and records it again before joining (its lost marker is already there; the receipt follows its send), and goes on receiving from it until its files may go, which delays
    their deletion by one sync ("Receiving afterwards"). A
    replacement stopped after its base and before its pointer is replaced
    again by the next sync, which records the generation it created in turn, retired by a receipt after its send; the first
    generation stays recorded until its marker or receipt is placed.
  - **Network.** The replacement is a full send, and so is the rejoin for a created pointer, so an automatic sync that
    may not make a bulk transfer stops before either — and before the receive — ("Network Gate") and changes nothing
    in the cloud or in the device's generation.
  - **Listing lag.** Since an absent pointer now replaces a generation, absence is confirmed through the pointer's
    known revision first (step 1), so Google Drive's name lookup missing the pointer does not set off a replacement; a
    reset looks it up the same way, so it replaces the pointer in place rather than creating a second one.
    So is a pointer this device created whose response was lost, through the reservation it was created under
    (`ks_pointer_pending`, step 1); and a creation that reservation does not find yet is sent again under it rather than
    taken as absent, so a request that lands late never makes a generation this device has left current again. A
    pointer hidden from a device that has no revision of it (one that never read it)
    and did not create it is Google Drive's
    duplicate-pointer case ("What can be lost" under "Google Drive: an upload can overwrite another device's upload
    unnoticed" in [known-issues.md](known-issues.md)), handled as below.
- **Self-repair.** A pointer can still name a generation that must not be current: through Google Drive's duplicate
  pointer, or a device running an earlier build re-creating a removed pointer for its own retired generation. Its files may already be gone, and a receive waits for a base until a listing shows it, so the
  devices would wait for ever. So when step 2's listing shows a marker of any form (an earlier build's included, or a receipt marker) for the generation the pointer
  names, or that generation is in this device's `ks_retire_lost`, the sync replaces it as a reset does ("Joining,
  Reset, Disconnect"), but leaves it as a device with no pointer leaves its own ("Never pointed at again" above). It
  first receives what the generation's files hold — an exhaustive receive that never waits for what is gone, so a change
  only a device that has since stopped syncing sent there reaches the new base — then joins a new generation, recording
  the replaced one for receiving afterwards with what that receive settled, uploads its full state as the base, records
  `ks_retire_pending`, and replaces the pointer checked against the revision this sync read (the known pointer revision). It
  places no retirement marker for the replaced generation, nor records it in `ks_retire_lost`: `ks_retire_pending` carries
  the third field `received`, which moves the record to
  `ks_retire_after_receive` once the write has won, as a move from transport format 3 does, and this device's receipt
  naming the new generation retires it once every listed file of it has been received and a send has gone out — a
  retirement marker would let its files go 30 days later whatever became of the send carrying what was received from it.
  The sync ends there — no receive from the new generation, send,
  fold or deletion — and every other device, an earlier build's included, sees the new generation and rejoins it with
  a full send, so data only another device held comes back. A failure of that receive is treated as
  in "Never pointed at again": a file gone is not waited for, unusable data stops the receive but not the repair, and a
  file that cannot be downloaded fails the sync until it counts as one that cannot be had — the marker that asked for the
  repair may let the generation's files go within days, so what a passing failure missed might never be had again. A file of a newer transport schema the repair's receive
  meets is the exception (`SchemaVersionException`): it is not broken but needs a newer build, so the sync fails with
  it and asks the user to update the app ("Validating Cloud Files"), changing nothing in the cloud; the repair runs
  once the app is updated. A newer file the repair's receive did not meet but that this device recorded as awaiting an
  update — the generation rejoined from `ks_trailing_receive`, every listing omitting the file — is recorded as awaiting
  one again by the join that leaves the generation, and the completed repair asks for the update too, so its sync does
  not clear a request a lagging listing hides from it. The pointer writes `"replaced":null`, so every device in
  the replaced generation — or in one the repair's write overwrote unnoticed — receives from its own before leaving it
  too ("Leaving for a pointer that did not replace this generation" above). This also covers a sound generation marked
  only because the pointer looked absent twice within one sync (the name lookup and the revision lookup both missing
  it): that sync left the generation, marked it as lost and, finding the pointer at last, repairs it, and the receive
  carries over a change another device sent there meanwhile.
  - **Changes in no file any more.** The same replacement serves a sound generation that has lost a base or a segment to something
    other than Keryx (a file deleted by hand, a fault of the storage) after the deltas it stood in for were deleted. The devices
    that merged those changes hold them, but one joining later would never get them. So after its receive a device compares what it
    has merged with what the listed deltas and the bases whose segments are all there hold (`DeltaSync.changesAreLost`), and
    replaces the generation once changes have been missing from every listing for `KS_DELTA_GRACE_MS` (7 days) by the server's clock
    (`ks_changes_lost_since`, dropped as soon as a listing shows them again), no listed base is of unknown coverage, and every file
    that could hold them, asked for by name and by each revision known, is gone — a merged delta the listing stopped showing before a base held it included (`ks_unlisted_deltas`). A delta
    whose name is known (in `sync_applied` or `ks_unlisted_deltas`) is judged by that name, one merged past a gap in the numbers, beyond the cursor, too: a listed delta
    of the same device and number is another file, a clone's, and makes up for nothing, and a base whose vector alone reaches the
    number holds the delta only if the copy it folded is not known to be, or possibly, another one (`BaseCoverage.holds`). Every device then sends all it holds into the
    new generation. It does not judge while its own full send is unfinished, nor start on a network that forbids the full
    send. Changes that only devices no longer syncing hold do not come back; see [known-issues.md](known-issues.md).
  - **Changes that may be in no file any more.** A vector that reaches a number does not say which copy of it was folded: where two
    copies of a cloned database each wrote one, a base can hold one while the other is lost. So a device keeps evidence of what it
    has merged (`ks_merged_evidence`, `MergedEvidence`). A delta no listing shows any more counts as held only if a whole base was
    seen naming it (in `ks_covered` or `ks_seen`). Such a base, and every base merged (recorded in the transaction of the merge, of its first
    part already, since what only a base brings has no name), gives way to one that replaces it: a whole base that dominates it
    (`BaseCoverage.dominates`) and also names every delta it has in `ks_covered` and on none of its chains, which domination alone takes for
    folded by their number, or whose own chain comes out of those names (`BaseCoverage.chainsThrough`); or one this device folded it into itself. What proves this does not last, a replaced base being deleted a week after the
    one replacing it was listed, so as soon as a delta or a base is unproven, the coverage of the listed bases not known is read (the
    directory only, no segment), the newest first, until nothing is unproven. It is used for this alone and does not go into `ks_bases`,
    where a base counts as merged once its vector reaches no further than the
    cursors. A device that syncs at least weekly thus knows, folds and deletions notwithstanding. One away for about two weeks or longer, or
    only on a metered network for that long, may not.
    Each unproven file waits for itself from when a lookup first finds it gone, not merely unlisted, as a new one can be (`ks_changes_unproven_since`).
    When it has been so for `KS_DELTA_GRACE_MS` (7 days) by the server's clock, every listed base has been read, and a lookup finds it gone again, the device rejoins its own generation, as after a detected clone (`DeltaSync.changesAreUnproven`): it receives
    the bases with their segments again and sends what they lack, usually nothing. Nobody else has to do anything. Since a device that joined with one
    file it cannot get would exchange nothing any more, it first downloads and checks everything it would receive, which the receive after the rejoin then
    uses (`DeltaSync.prepareRejoin`). That can take longer than a sync is given, so all else a sync does goes first, and what was downloaded stays for the next sync to go on from
    (`ks_rejoin_preparing`). If something cannot be had, the device does not rejoin, goes on syncing, and tries again a day later (`KS_REJOIN_RETRY_MS`); if it could not save a file, what it has
    downloaded goes meanwhile, to give the room back. If what is gone is a segment of
    a base that a lookup finds still there, the generation is replaced instead, as above: that base can never be received whole again, so a device joining would
    never be done receiving, and on a metered network would exchange nothing. This goes for any listed base that no other replaces, merged here or not,
    after a week of its own (one that was gone altogether and is back without a segment starts it then), and until then nothing rejoins. It is looked for only while something else is unproven, since only then are the bases read: a broken base alone,
    all this device merged being proven, sets off nothing. A sync that did not read a base, on a metered network say, leaves its week running. A lookup that fails changes nothing: it is asked again with the next sync. While a base seen before is there
    but not listed, the listing is not relied on. "Changes in no file any more" goes first, and this waits while that one's week runs. Without a server time,
    during a full send, and on a network that forbids one, the device goes on syncing and keeps the record. An unreadable record vouches for nothing.
  - **No false start.** A marker is positive evidence, and a marker is never deleted, so a listing that lags only
    delays the repair to a later sync; a base missing from the listing is never taken as a sign of retirement, since
    Drive's and OneDrive's lag cannot be told from it, and on its own never sets off a replacement (the item above asks for a week and
    for lookups of the files themselves). Keryx deletes a generation's files only once it has a marker, so one whose files Keryx deleted always shows one.
  - **Concurrent repairs.** The pointer write is revision-checked, so of two devices repairing at once one wins; the
    other drops its `ks_retire_pending`, marks the generation it created as lost (as a reset that loses does), and its
    next attempt reads the winner's generation, which carries no marker, and joins it — so repairs never alternate.
    On Google Drive both writes can pass (the duplicate-pointer case above); everyone then reads the later pointer,
    whose `"replaced"` does not name the earlier one's generation, so a device in that generation receives from it before
    joining, and retires it with its receipt marker after a send, as with two resets. Should no device that was in it ever sync again, every other device
    takes it up as an orphaned generation (below).
  - **Network.** The repair is a full send, so an automatic sync that may not make a bulk transfer stops before it
    ("Network Gate") and changes nothing in the cloud; and its receive stops, changing nothing, before a base download
    the network does not allow (the network can change between the two checks). A manual sync always repairs.
  - **30 days.** The repair writes the pointer, so the replaced generation — and every other generation the pointer no
    longer names — is kept for 30 days from that write, whatever marker it had before ("The cloud storage's
    clock" below).
  - A write that fails for another reason fails the sync; the next sync's step 1 drops the pending record (the pointer
    does not name the new generation) and the repair runs again. So it is with a marker, which that sync meets again. Where a device
    replaces a sound generation for what it lacks (the two items above), it joins that generation again and exchanges changes as usual, so that a
    replacement that keeps failing, for want of room say, holds nothing up; should it still be needed, it is found so after another week. But having joined
    anew, it needs every file there, also those it had merged and could do without: if that receive fails, it goes on with the
    replacement in the same sync, since its receive before leaving does not insist on files that cannot be had (`ks_replacing`).
- **Orphaned generations.** Google Drive's revision check is not atomic, so two devices replacing the pointer at once
  — a move from transport format 3, a self-repair, a reset — can both succeed ("Google Drive: an upload can overwrite
  another device's upload unnoticed" in [known-issues.md](known-issues.md)). The overwritten write's generation is then
  pointed at by nothing and has no marker, yet may hold changes no other device has: its writer's full state (a move
  folds the writer's unsent changes into that base) and any delta a device that read the pointer while it named that
  generation sent there. A device that was in it receives from it before leaving (the winning pointer's `"replaced"`
  does not name it), but if none of them ever syncs again, only the other devices can carry it over. So every device
  takes up such a generation (`DeltaSync.orphanedGenerations`): one its listing shows that
  - has a transport file of the current format (a 32-digit hash) — an earlier build's generation (a 12-digit hash
    alone) keeps that build's rules, and what earlier builds left unmarked stays for good;
  - has no retirement marker of this build's form (`-v4`; an earlier build's marker alone shows nothing was received),
    and is not covered by the receipt markers that count (below) — one of its listed files is named by none of them;
  - is neither the generation the pointer names, one this device already receives from, the generation the pointer
    names in `"replaced"` (a reset discards it; a pointer read without its download is downloaded for that field only
    when such a generation is listed), nor one this device is retiring itself (`ks_retire_lost`, a reset's pending or
    confirmed retirement, a move's or a self-repair's waiting in `ks_retire_after_receive` — it places their markers or receipts; one it
    retires with a receipt is taken up like any other once that receipt is placed and has stopped counting). A pointer naming `"replaced":"<X>"` is itself proof that its
    reset's write won — all the resetting device waits for before placing its marker — so a device that has read that
    field (with the pointer, or downloaded for it) and lists files of `<X>` without the reset's marker
    `ks-<X>-<P>-v4-retired.json` (`<P>` the pointer's generation) places it (`DeltaSync.markDiscardedGeneration`, best
    effort, not while the listing shows two pointers). Every write that replaces a pointer — a reset, a self-repair, a
    move from format 3 — first reads the pointer it replaces and places that marker, and fails before writing anything
    if it cannot (`DeltaSync.keepDiscardBeforeReplacing`; the next attempt tries again); it then carries the pair,
    with the pointer's whole `"discarded"` list, into its own pointer's `"discarded"` ("Cloud File Structure"). A
    generation that list names is not taken up either, and a sync that knows the list places the marker of every pair in
    it whose generation it lists files of without that marker, as for `"replaced"`. So the discard outlives a resetting
    device whose own marker failed and that never syncs again, and every later write: once a later pointer no longer
    names `<X>` in `"replaced"`, a device whose listing lags behind the marker the next write placed — or one whose
    storage lost it — would otherwise take `<X>` for an orphaned generation, the data that reset discarded taken up
    again; the list keeps naming it, for every pointer that follows, until this build's own trimming drops the entry —
    only once a lookup by name confirms its marker, or the write has just placed it ("Cloud File Structure") — after
    which the discard rests on that marker alone, as before the list existed: a device whose listing misses the marker
    can take the generation up while its files still exist (until the stale-file deletion about 30 days after the
    marker). Only a reset over an unusable pointer (one that does not parse, or is too large — what a reset repairs)
    and an earlier build's reset replace the pointer without reading the fields, and drop the list with them, and that
    can still happen then (both cases: see "Delta sync: a reset's discard can be undone when its pointer is replaced
    unread" in [known-issues.md](known-issues.md));
  - has a file older than the pointer this sync read, by the server's clock (`serverModifiedMillis`), with the pointer
    listed at that revision alone and at least `KS_ORPHAN_SETTLE_MS` (one hour) old. Every pointer write is
    revision-checked against the pointer its writer read before uploading the new generation's base, so a generation
    still being created — a first device's, a reset's, a self-repair's, a move's, before its pointer write — has only
    files newer than the pointer in place, or its write fails; and such a write lands within one request's time of its
    check, far less than the hour. A generation about to become current is thus neither taken up nor marked. (Should
    Drive's non-atomic check still make one current after a device marked it, the self-repair above replaces it after
    receiving from it: a needless switch, nothing lost.)

  Such a generation is recorded in `ks_trailing_receive` with nothing seen, in that sync, before its receive (step 3 of
  "Sync Flow"), and from then on it is received from exactly as a generation this device left ("Receiving afterwards"
  under "Never pointed at again"): every file once, each name recorded as seen with its merge — so nothing is
  received twice —, merged with capture on, so what it holds goes out with this sync's send; bases wait for a network
  that allows a bulk transfer; unusable files and files of a newer transport schema are handled as there. Once every
  file the listing showed there has been received — recorded as seen, nothing awaiting an update, no other unseen file
  recorded — and after this sync's send has gone out, the device places a **receipt marker**
  `ks-<gen>-<into>-<hash>-v4-received.json` (`DeltaSync.markReceivedGenerations`, best effort, tried again by every sync),
  whose body, `{"files":[…]}`, names every file of the generation the device has recorded as seen (`<hash>` is the
  first 16 hex digits of the body's SHA-256, so two receipts with different bodies never share a name) — or, where one
  body would be larger than a reader reads (`KS_RECEIPT_MARKER_MAX_BYTES`, 16 MiB), as many receipt markers as it takes
  to keep each body within it, each naming a part of those files (`StaleCloudFiles.receiptParts`: sorted and cut in
  that order, so the same files always give the same markers; the receipt counts as placed once all of them are) —, and
  `<into>` is the generation the pointer names — the one that send went into (what this device merged earlier went
  there with its own sends, or the full send of its join). Right before placing it, the device reads the pointer's
  revision again and places nothing if it is no longer the one the sync worked with. The same applies to any generation
  this device receives from whose listing shows no retirement marker of this build's form, such as one an earlier build
  left ("Moving from transport format 3"), and to every generation this device left after receiving from it ("Never
  pointed at again") or moved from ("Moving from transport format 3"), which it retires with a receipt in place of a
  retirement marker — without waiting for a file older than the pointer, since it knows the generation is no longer
  pointed at. A receipt marker **counts** only while `<into>` is the generation the pointer
  names (`StaleCloudFiles.countedReceipts`). A reset discards the generation it replaces, and what was sent into it
  with it, and once the pointer names another generation no marker reliably tells whether `<into>` was discarded that
  way or left after a receive: a reset's marker can fail and its pointer be replaced before any device read it, and a
  device rejoining with its pointer revision unknown places the fixed form on a generation it leaves without receiving
  (above). So once the pointer names another generation — whatever replaced `<into>`, even right after the re-read —
  the receipt stops counting, and every device takes the orphaned generation up again, receives it, and places a
  receipt naming its own current generation; what the orphaned generation held reaches the new generation through
  those sends, and through the full sends of the devices that had merged it before. Taking it up again needs its files
  to still exist: deletion on the authority of a counted receipt is final once the deleting sync's re-read of the
  pointer has passed (`StaleGenerationCollector.collect`), and a reset that lands during the deletions reaches the same
  state as the serial order "delete all, then reset". The orphaned generation's rows then survive such a reset only
  through the full sends of the devices that merged them — the device that forwarded them, the devices that received
  them from the generation the receipt names, the orphaned generation's writer — and through the resetting device's base
  if it had merged them; like any data held only in the generation a reset discards, they survive in no other way (see
  "Delta sync: an orphan deleted on a receipt into a generation a reset then discards survives only on the devices that
  merged it" in [known-issues.md](known-issues.md)).
  A receipt accounts only for the files its body names: a listing that lags (Google Drive's, OneDrive's) can hide a
  file from the device that placed it. So the generation is **covered** only once every transport file a listing shows
  of it is named by a receipt that counts (`StaleCloudFiles.receiptCoverage`); a device whose listing shows a file no
  such receipt names takes the generation up as above — receives it, and places a receipt of its own naming that file
  too —, and so does the marking device should it list such a file later, while it still receives from the generation.
  A receipt's body is read only for a generation no retirement marker of this build's form retires, once per receipt
  (its name stands for one body) and kept in memory; a body whose hash is not the name's, that cannot be parsed, or
  that is larger than `KS_RECEIPT_MARKER_MAX_BYTES` names nothing, and a generation one of whose receipts could not be read this time is neither covered nor taken up
  until a later sync reads it. Only a retirement marker of this build's form, or a generation covered, lets a file of
  the current format go ("What" below) — and a receipt that does not count lets no file go, an earlier format's
  included —, so no file of an orphaned generation is deleted before a device has received it
  and sent what it holds into a generation the devices still receive from; the receipt sets the usual 30 days going, and
  the marking device goes on receiving from the generation until its files may go — placing a receipt naming the new
  generation should the pointer change meanwhile — so a file listed only later is still carried over, whichever device
  lists it. A device whose listing shows the generation covered before taking it up does not take it up: what the
  generation held reaches it through the marking devices' sends. Any receipt marker, counted or not, sets off the
  self-repair above should the pointer name the generation.

  What it costs: every device downloads an orphaned generation's files once (at least its writer's full base), an
  hour or more after the race; devices taking it up at the same time each send what changed for them, a duplicate the
  merge's idempotence makes harmless; two devices that received the same files place the same receipt marker, a device
  whose listing showed a file another's did not places one more, and every device reads each receipt's body (a few
  bytes per file name) once per launch while the generation is not retired otherwise; a file a receipt does not name,
  and every change of the pointer while the generation's files are still there (a reset, a self-repair, a first
  device's creation), have every device that sees it take the orphaned generation up again, downloading its files once
  more and placing a receipt naming the new generation; the files go 30 days after the receipts that name the
  generation the pointer then names cover them, so a pointer that changes again within those 30 days postpones their
  deletion as often. A generation that never
  becomes orphaned costs nothing but a comparison on the listing — except a reset's replaced generation whose marker
  was never placed, for which a sync downloads the pointer (a few bytes) to read its `"replaced"` until a device places
  that marker. Should every device that syncs stop for good with an
  orphaned generation's files unreceived, those files stay, unmarked, in the cloud storage.
- **What.** Only names matching a strict pattern: a transport file of a generation with a marker, other than the one
  this sync read from the pointer — a file of transport format 4 or later (a 32-digit hash) only when one of the
  generation's markers is of this build's form (`-v4`; an earlier build's alone keeps it, see "Retirement marker"
  above) or the receipt markers that count name every listed file of it ("Orphaned generations" above), an earlier build's file (a 12-digit hash) with a marker of any form —, and an archive named `keryx-archive-YYYYMMDD-HHMMSS-<id>.db.gz.bak`, `<id>` a
  lowercase UUID. Each archive gets a new id, so no two ever share a name — not two made in one second, nor an archive
  made by a device whose clock runs behind and one another device has already deleted while a lagging listing still
  shows it, which a sync deleting that name would otherwise remove in its place. The marker itself, the pointer, the
  `keryx.db.gz` stub, the current generation, a generation without a marker, an archive in the earlier form, a
  `keryx-archive-` name without an id, and anything else (a user's own file in Nextcloud's folder) are never touched.
  Nor is a generation this device still receives from ("Receiving afterwards" under "Never pointed at again"): its
  record ends in a sync in which its files may go — every file of the generation, so only once it has a marker of this
  build's form —, so they go from the next sync on. Nothing at all is deleted while the listing shows `keryx-sync.json` with more than one revision: Google Drive can
  create a second pointer (see "What can be lost" in [known-issues.md](known-issues.md)), and the generation a marker
  names may be the one it names. The files stay until a later sync lists one pointer. So that a duplicate does not
  hold this up for good, a sync whose listing showed two pointers deletes, right before its deletions (and only when it
  gets that far), every pointer file but the one a lookup by name reads (`CloudStorage.deleteDuplicates`: on Drive the
  lowest id; on every other storage it does nothing). It is best-effort — a failure is logged and left to the next
  sync — and nothing rests on it: it only lets the deletion go on, as the provider-specific capability "Only what every
  cloud storage offers" above allows.
- **The cloud storage's clock.** Age is the listing response's `Date` header minus the file's server-side
  modification time (`CloudFileEntry.serverAgeMillis`; no upload sets that time), so a device whose clock is wrong
  neither shortens nor lengthens the 30 days. A generation goes once its newest marker is 30 days old (one per reset that
  replaced it, a receipt marker included, and Google Drive may list a name twice) — and not while any of its markers is of unknown age, since that
  one could be the newest — **and** the pointer this sync read is 30 days old too; an archive goes once it is itself —
  every file listed under its name, since Google Drive can hold two files of one name and a delete by name removes
  both, so an archive sharing its name with a younger one, or one of unknown age, stays.
  The pointer is written only when a generation becomes current (created by a generation's first device — a device
  leaving its own generation with no pointer in place ("Never pointed at again") included — or replaced by a reset or
  a self-repair), so every generation it does not name stopped being current at the latest when it was
  last written: its age bounds a retirement from below even while the reset's own marker has not arrived, or never
  will, and an older marker of a generation made current again (see "Retirement marker" above) cannot date it. The
  pointer counts only when the listing shows it with one revision, the one this sync read (the known pointer revision), and its
  age (every entry's, if Google Drive lists it twice) is known: Google Drive's and OneDrive's listings lag and can still
  show the pointer as it was before its last write, with that older write's age, and "When" below checks that the
  pointer is still at that revision right before deleting, so the age measured is the age of the pointer in place
  when the files go. While pointer writes (resets) keep coming less than 30 days apart, no generation is deleted
  until 30 days after the last one. Only a marker's, the pointer's or an archive's own age counts: a generation's
  transport files go by the markers' and the pointer's age, even when their own cannot be read, while a generation
  whose markers' or pointer's age cannot be read, and an archive whose own age cannot be read, are not deleted.
- **When.** Step 6 of "Sync Flow": only in a sync that got past folding (a failed or deferred sync deletes nothing),
  and like folding only while `NetworkUsagePolicy.compactionAllowed`. The pointer's revision is read again first; if
  it is no longer the known pointer revision, nothing is deleted this time. At most `KS_STALE_DELETE_MAX_PER_SYNC` (50) files
  go in one sync, in name order; the next sync goes on from the first name after the one last tried (deleted or not,
  `ks_stale_delete_after`) and wraps around to the start, so a delete that keeps failing is retried only once the rest
  have had their turn and never holds back the files after it. That re-read does not cover a pointer rewritten during the deletions that
  follow it: no provider offers a delete conditional on another file's revision. This build never points again at a
  generation that has files — with no pointer in place it replaces its own rather than pointing at it ("Never pointed
  at again") — so only an earlier build, or a pointer rewritten by hand, can name such a generation in that window. The
  self-repair, or "Cloud sync: a retired generation can be made current again" in [known-issues.md](known-issues.md),
  covers that case.
- **Best effort.** A delete or a marker that fails is logged and left to a later sync; it never fails the sync or the
  reset.

A device running an earlier build does not look for markers, so it can still make a retired generation current; the
self-repair above undoes that at the next sync of a device running this build. A device of this build never does, even
when the marker and the pointer are both deleted from outside the app ("Never pointed at again"). What remains — no
sync of this build after an earlier build's re-creation — is in "Cloud sync: a retired generation can be made current
again" in [known-issues.md](known-issues.md).

### Joining, Reset, Disconnect

- **Joining** (connecting, switching provider, a generation change, a detected clone, changes that may be in no file any more): issue a new `ks_device_id`
  and clear the cursors, `sync_applied`, the outbox and `ks_attempt` — in the same transaction, set
  `sync_capture = (enabled 1, full_pending 1)`, so every write from then on is recorded, and queue everything held here in it. Then receive everything and
  make the full send (what the cloud does not hold; "Sending"). The result is what the pre-delta "merge, then upload the whole database" produced.
- **The first device** joins a new generation, uploads its data as the first base, and only then creates the
  pointer (`create`) — so whenever a pointer is visible, its base exists. That base, `b-<dev>-1`, covers the device's
  own delta `1` through its vector (`ks_vector = {dev: 1}`, its chain entry its own, "Transport schema") without a
  delta file of that number ever existing, so every
  base is still the fold of the deltas it covers. A device that loses a concurrent pointer creation marks the generation it
  created as retired, sees the other generation on its next sync and rejoins; the base it sent is never pointed at. One
  stopped after its base and before creating the pointer, which finds another device's pointer on its next sync, marks
  its generation as it rejoins ("Retirement marker" under "Stale Generations and Archives"); one that finds no pointer
  replaces its generation by a new one ("Never pointed at again" there).
- **Reset** (`resetCloudData()`, the recovery for unusable cloud data): join a new generation, upload the local
  full state as its base (as the first device does), then replace the pointer with a revision check, the new pointer
  naming the generation it replaces in `"replaced"` (`null` when the old pointer is unusable; a pointer it creates
  where it found none names its own generation if a pointer is known to have named it, else `null` — "Cloud File
  Structure"). Before anything is written it reads the pointer it replaces and places the marker of the generation that
  pointer names in `"replaced"`, failing if it cannot (a pointer that cannot be read for a reason other than being
  unusable, or a marker that cannot be placed; "Orphaned generations" under "Stale Generations and Archives"), and its
  own pointer carries that pair and the replaced pointer's `"discarded"` list on in its `"discarded"`. It looks
  the pointer up as step 1 does, so a name lookup
  that lags finds it through the known pointer revision and the reset replaces it in place. A revision mismatch (another device reset
  first) marks the generation it created as retired, then re-reads the pointer. The replaced generation is marked
  retired (its own, when the old pointer is unusable, once its write is known to have won), and its files stay as an archive for 30 days (see "Stale Generations and Archives"). Every other
  device sees the new generation and rejoins, sending its own full state — so data only another device held comes
  back, as it did when other devices merged the re-created file before. A device in the replaced generation rejoins
  without receiving from it; one in any other generation receives from its own first (step 1). So does the resetting
  device itself, for a generation of its own the pointer it replaces does not name — it names another generation, or
  none is found while no pointer is known to have named its own: the reset receives from it before joining its new
  generation (every transfer is allowed; a failed receive fails the reset, unusable cloud data excepted, as in "The
  receive" under "Never pointed at again"), records it as lost — retiring it with a receipt marker after a later sync's
  send —, and goes on receiving from it afterwards,
  so the new base carries what only that generation held. It receives from its own generation the same way, and goes
  on receiving from it afterwards, when the pointer it replaces is unusable: it cannot tell whether that pointer
  named its generation, and its own pointer, carrying `"replaced":null`, has every other device receive from theirs, so
  what a device that no longer syncs sent there reaches the new base whether or not another device of that generation
  still syncs. That generation is then marked only by the reset's own marker, once its write is known to have won, and is
  not recorded as lost before the write. Once the pointer is replaced, a pre-delta
  `keryx.db.gz` that is not the stub is archived and replaced by it (see "Resetting (Archiving) Cloud Data"). A sync
  that finds the pointer naming a retired generation replaces it by the same steps, without the pre-delta part, after
  receiving from it and naming no replaced generation (`"replaced":null`) ("Self-repair" under "Stale Generations and
  Archives"). A sync that finds no pointer while it has a generation of its
  own instead records that generation as lost — retired by a receipt marker after a send — and creates a new one as the first device does ("Never pointed at again" there),
  and its sync then goes on — the pre-delta file's archive and stub included.
- **Disconnect / switch** (`clearSyncFailureState()`, under the same mutex — a sync or reset holding it, or queued for
  it, is stopped first rather than waited out, since one transfer may take an hour — except a reset that is already writing its
  pointer, "Resetting (Archiving) Cloud Data"; its caller is not cancelled; the credentials
  and the selected provider change under the same lock, once the sync has stopped, so no sync meets them half changed): `sync_capture.enabled = 0` (nothing is
  recorded while local-only), and the `ks_*` keys, the outbox, `sync_applied`, the cursors
  and every saved pending file (the best-effort sweep of step 0) are cleared, and so is the cache of downloaded files
  ("Receiving"), which holds the user's data. The places of bodies (`ks_body_location`), which name files of that storage, go too.
  `ks_search_pending`, `ks_search_awaiting_body` and `ks_search_title_only` stay — they belong to the local search index.
  `ks_feed_folder_raw` stays too, on a disconnect as on joining: it is this device's data — each feed's folder
  assignment, which `feeds.folder_id` is resolved from and the next full send carries — not a record of the files
  merged, so a new generation's files are ranked against the same value this device sends.
  The teardown runs to completion even if its caller is cancelled (`CloudConnectionService.tearDown`, under
  `NonCancellable`), and a new authorization clears the same state again before its credentials are saved
  (`CloudConnectionService.completeConnect`): a new connection never inherits the previous one's sync state. Should
  clearing it fail (a full disk, say), a disconnect still deletes the credentials and the selection, and drops a sync
  waiting for the network with its warning, then reports the failure, while a connect stops there and saves nothing. Choosing
  another provider while one is selected asks for confirmation first, also while the selected one is not shown as
  connected because its credentials read as missing for a moment (`CloudSyncController.connectionReplacedBy`). A body this device
  does not hold is not carried over: rows naming it go to a new storage without it, and their articles get it only by connecting again to one that
  has it, or once a device that holds it syncs with the new one. That can be a storage connected before the old one, so the number says only that the bodies are not on this device. So the question whether to leave (`CloudSyncController.askToLeave`) tells how many
  articles that concerns and offers to download the bodies first ("Bodies"). It is about one connection: it goes away when another is made, to the same provider
  too, and agreeing to it never leaves a later one (`LeaveConfirmation.connection`), which may be another account's; nor does "Download first" fetch from a later one, even when it changes while the download waits to start (`syncForAllTexts`). As a
  safeguard, `completeConnect` tears down another provider still selected then before it saves the new credentials. A
  teardown tries to delete the stored credentials and to revoke the grant, both best-effort: a store or file that
  cannot be written can keep the credentials, and the grant can stay active at the provider (when the credentials
  cannot be read, or the provider cannot be reached, for example). A
  teardown cancelled or cut short by the process ending after the tokens were deleted would otherwise leave
  `ks_generation` behind, and the first sync against the next provider's empty folder would
  take the "no pointer, own generation" branch ("Never pointed at again") for a generation that
  provider never held: it would list and receive from that generation (finding nothing), record it in `ks_retire_lost`
  and go on receiving from it — records about a generation the folder never had —, create a new generation and, after
  its send, place a receipt marker for it with an empty body, `ks-<old>-<new>-<hash>-v4-received.json`, in the new
  provider's folder — a file about a generation the folder never had, which is never deleted —, where it should simply
  start as the first device.

### Moving from transport format 3

Transport format 4 (chained vectors) changes what a base's vector means, so a format-3 base is never folded into a
format-4 one, and the two formats never share a generation. An earlier build writes format-3 pointers and reads a
format-4 pointer as newer than it knows (`SchemaVersionException`, "update the app"), before it lists, sends, folds or
deletes anything, so it never writes into a format-4 generation. This build moves a format-3 generation the way a
self-repair replaces a retired one ("Self-repair" under "Stale Generations and Archives",
`DeltaSync.moveFromEarlierFormat`):

1. It waits for an unrestricted network, as for any bulk transfer.
2. A device not in the pointer's generation joins it first, leaving its own as for any pointer naming another
   generation (a receive before leaving it, when step 1 of "Sync Flow" calls for one).
3. It receives what the generation holds — format-3 deltas and bases are validated, migrated (version 3 → 4) and
   merged as any file — sending, folding and deleting nothing there. As in a self-repair, a transient
   failure (a failed listing, download or merge) fails the sync, changing nothing in the cloud, and the next sync starts the move
   again from the pointer; a file that cannot be downloaded holds it only until it counts as one that cannot be had. Only
   unusable cloud data (`CloudDataIncompatibleException`) is left to the receive afterwards, as for every receive
   before leaving ("The receive" under "Never pointed at again"), and a file of a newer transport schema fails the sync
   and asks for an update. Before that receive it runs the legacy watch ("Migration from the Pre-Delta Format"), which
   the sync would otherwise end without, but only merges: the next sync replaces the files. A failure of it does not hold up the move, but the sync then does not count as
   having received everything ("Sync Target Article Range").
4. It replaces the generation: its full state is uploaded as the base of a new format-4 generation, and the pointer is
   written over the one it read with a revision check, with `"replaced":null`, so every other device in the old
   generation receives from it before leaving it, and goes on receiving from it afterwards ("Receiving afterwards"
   under "Never pointed at again"): what an earlier build sent there just before the move still reaches the new
   generation. The old generation is retired and, like any replaced one, kept for about 30 days from its marker — but
   the moving device places no retirement marker for it, which would let any device delete its files 30 days later
   whatever became of what was sent from it. It retires it with its **receipt marker**
   `ks-<old>-<into>-<hash>-v4-received.json` instead ("Orphaned generations" under "Stale Generations and Archives"),
   which counts only while the pointer names `<into>`: should a reset discard the generation the receipt names, with
   what was sent into it, the receipt stops counting and lets no file go. It records the retirement first in
   `ks_retire_pending` (marked as waiting for the receive), moves it once the write is known to have won — the write
   succeeding, or the next sync's step 1 reading the pointer naming `<new>` — to `ks_retire_after_receive`, and places
   the receipt in a later sync, after its send into `<into>`, the generation the pointer then names, once its record of
   receiving from the old generation (`ks_trailing_receive`) shows every file that sync's listing shows of it seen, none
   awaiting an update and no other unseen copy recorded, and the pointer is still at the revision that sync read (a
   listing that shows no file of it gives a receipt naming only what was received, which covers nothing a later listing
   shows). The pair leaves `ks_retire_after_receive` once every part of the
   receipt is placed (or the receipts that count already name every listed file). Both records survive a restart. A
   join of the old generation (the pointer naming it again) drops the waiting record without a receipt — the move that
   leaves it again records its own —, and so does the end of receiving from it, which comes only once its files may go
   (another marker already lets them); a disconnect drops it with every other `ks_` record, which only leaves the
   generation unmarked. A format-3 generation is never taken up as an orphaned generation, so once its receipt stops
   counting only a device still receiving from it — every device that was in it and left it after receiving, the moving one among them, goes on
   doing so until its files may go — places a receipt naming the generation the pointer then names; until one does, its files stay — unless another marker already lets them go (an earlier build's
   retirement marker for it, which that build places by its own rules, say) (see "Delta sync: a
   format-3 generation whose receipt stops counting is received only by the devices that were in it" in
   [known-issues.md](known-issues.md)).
5. Losing the pointer write (another device moved first) marks the generation just made as lost; the next attempt
   joins the winner's. On Google Drive both writes can pass unnoticed: the overwritten move's generation then holds its
   writer's unsent changes, folded into its base, and whatever another device that followed it sent there. Its writer
   receives from it at its next sync (the winning pointer carries `"replaced":null`), and every other device takes it
   up as an orphaned generation ("Orphaned generations" under "Stale Generations and Archives") an hour later, so its
   changes reach every device even if neither of those devices syncs again.

An earlier build reads the pointer only when it can find it. The released one, v0.30.0, knows no retirement markers: finding no
pointer, a device on it that has sent into its generation creates a format-3 pointer naming that generation again, which this
build moves from as above, receiving from it first. The rest of this section is about the unreleased builds between v0.30.0 and transport
format 4, which do place markers. This build leaves no pointer revision where an earlier
build looks for one (below), so an earlier build run again on a device that has moved to format 4 finds the pointer by
name alone, and on Google Drive a name lookup can miss a pointer just written. It then takes the pointer as absent:
it leaves the format-4 generation as "Never pointed at again" describes — but its receive before leaving lists none of
that format's files (their 32-digit hashes are not names it knows), so it merges nothing —, marks the generation with
its own form of marker (`ks-<gen>-retired.json`), creates a format-3 generation of its own from its full state, and
creates a pointer for it (on Google Drive possibly a second one, beside the format-4 pointer). Its receive from the
generation it left sees nothing to wait for, so it ends once the generation's files may go. Nothing is lost:

- Where the format-4 pointer is the one read, its marker sets off the self-repair ("Stale Generations and Archives")
  at the next sync of a device of this build, which receives from the generation before replacing it, and every other
  device of this build in it receives from it before leaving it (`"replaced":null`). Where the earlier build's format-3
  pointer is read, it is moved from as above, and every device of this build in the format-4 generation receives from
  that generation before leaving it if the earlier build's pointer carries `"created":true`. One without it, as
  v0.30.0 writes, reads as a reset's, so a device leaves without receiving; the format-4 generation is then taken up as an
  orphaned one ("Orphaned generations"). Either way each device
  of this build that leaves it retires it with its receipt marker once it has received from it and a send has carried
  that.
- An earlier build's marker never lets a format-4 file go ("What" under "Stale Generations and Archives"), so until a
  device of this build has received from the generation and marked it, no device deletes its files — not even a
  device that never was in it, nor the earlier build itself, which cannot read their names.
- The device, once updated, takes up receiving from the generation its earlier build left: this build's
  `ks_pointer_record` names that generation while `ks_generation` names another — only an earlier build's join leaves
  them so —, and a record of format 4 or later there puts the generation into `ks_trailing_receive` with nothing seen,
  removing the record in the same transaction, at the start of its next sync or reset
  (`DeltaSync.recoverGenerationAnEarlierBuildLeft`). Every file there is then received ("Receiving afterwards"), and
  this device's own deletion leaves them alone meanwhile. The same transaction removes the generation from
  `ks_retire_lost`, where the earlier build recorded it before its marker and only its next sync would forget it: left
  there, this build's step 1 would place its own form of marker for the generation — which lets every device delete its
  files — before this device has received from it, and would take the generation for a retired one to repair should
  the pointer name it.

What it costs: the earlier build's switch is followed by another (the self-repair or move above), each with a full send
and receive; and the device taken up again downloads the left generation's files once more. A format-4 generation only
an earlier build marked — no device of this build that was in it syncs again — is an orphaned generation to every
device of this build ("Orphaned generations" under "Stale Generations and Archives"): one of them receives from it and
places its receipt marker, and its files go 30 days later (see "Delta sync: an earlier build that misses a format-4
pointer leaves its generation unreceived" in [known-issues.md](known-issues.md)).

An interruption at any step leaves the next sync to start the move again from the pointer. A pointer creation an
earlier build left pending (`ks_pointer_pending` without a format field) is settled with format 3, so its generation is
moved from in turn. An earlier build that is updated reads the format-4 pointer and leaves its generation after
receiving from it; its full send carries what only it held. An earlier build's manual reset writes a format-3 pointer
again; devices of this build move once more, and nothing is lost. Nothing is ever sent into or deleted from a format-3
generation by this build, apart from its retirement after the grace period.

An earlier build never writes into a format-4 generation as long as it reads the pointer, which is why this build never
leaves a format-4 pointer's revision where an earlier build would take it as read (`ks_pointer_rev`, step 1 of "Sync
Flow"). Should format-3 files reach a format-4 generation all the same — written by an earlier build run on a device
that kept such a revision from a build before this rule — they are received, never trusted for coverage:

- A format-3 delta is validated, migrated and merged as any delta, and folded into the next format-4 base as an
  uncovered delta.
- A format-3 base (`ks_meta` format 3; its vector has no chain) is received by its name only
  (`BaseCoverage.byNameOnly`): its rows are merged whole, and it counts as merged once its own name is in
  `sync_applied`, but its vector vouches for nothing — no delta is taken as received through it, and no cursor moves
  on it. Only the delta names in its `ks_covered` count, for that base's own rows. A coverage recorded in `ks_bases`
  without its format is dropped in a format-4 generation and the base read again, so a format-3 base is never taken
  for a format-4 one.
- It is no fold's input, no party to dominance, and no reason or victim of garbage collection: no base can dominate
  it (its heads have no chain), and folding it into a format-4 base is refused (`TransportFiles.fold`), so counting it
  would stop every fold and collection in the generation. It stays until the generation is retired. The deltas it
  names stay uncovered, so the next fold takes them in.

A generation's format comes from `ks_pointer_record`: a generation no record names was joined by an earlier build,
which joins only format-3 generations, and its format-3 bases keep their vectors (the move's receive above).

### Validating Cloud Files

Every downloaded delta, base or pre-delta database passes these checks, in order, before any of it is merged —
including the inputs of a fold. One failure, and nothing from that sync is merged, but for what a
base with segments has merged already (step 2 of "Receiving"). Checks run read-only on the
temporary file.

| # | Check | On failure |
| --- | --- | --- |
| 1 | Name matches the pattern | Not ours — ignored |
| 2 | Download completes | Transient; retried next sync |
| 3 | gzip decompresses (capped at `MAX_SYNC_DB_SIZE_BYTES`; a body file at `KS_RECEIVE_MAX_BYTES`), the SQLite header, the hash in the name (a pre-delta database has no hash in its name) | Any of these failing → downloaded once more in the same sync; failing again → corrupt. A local failure while decompressing (the output cannot be written — a full disk, say) is not the file failing: the sync fails as with any storage error and is tried again, the download kept |
| 4 | `user_version` | Newer than this build → `SchemaVersionException` (at `keryx.db.gz`, an empty file of `user_version` 1000 is the stub, recognized before this check; any other newer version, 1000 with tables included, is this failure) |
| 5 | Expected tables and columns for that version (`TransportSchema`; `MergeSchema` for a pre-delta database). A transport file's expected tables must have exactly the expected columns: a writer that adds a column bumps the transport version, so an extra column at the same version is a broken file, which a fold would otherwise drop without a word. A pre-delta database, a full local database with device-local columns of its own (`search_text`, say), is checked for missing columns only. Tables the expectation does not name are allowed | Missing (or, in a transport file, extra) → corrupt. No expectation registered for the version → undetermined, treated as transient (never answered with a reset) |
| 6 | An older version is migrated up (`TransportSchema` migrations; `KeryxDatabase.Schema.migrate` for a pre-delta database) | An SQLite error while migrating → corrupt |
| 7 | Types and value ranges, by a query generated from the expected schema: ids are non-empty text, stamps are integer or NULL, booleans are 0 or 1, NOT NULL columns hold no NULL | Any violating row → corrupt |
| 8 | `ks_meta` (generation, kind, device, number, creation time) matches the file name; a delta's coverage tables are empty; a base's covered names are deltas of its generation, its chains are well formed (or unknown in `ks_vector`), a `ks_vector` head with a known chain is at seq 1 or above, each `ks_seen` row agrees with its name and lies within its head, each `ks_checkpoint` row lies within its device's head, and a base of format 3 carries no chain, fork, `ks_seen` or `ks_checkpoint` row; only a base names segments and body files; a segment holds nothing but articles and places; an article's text is of the kind `body_kind` says, and `body_hash` is there exactly when there is a body (the text itself is not hashed, below) | Corrupt |
| 9 | References are closed: every feed's folder, every article's feed, every `feed_tags` row's tag and feed is in the same file. In a transport file, a feed's folder may instead reach a folder row of the file through the file's folder edges (`folder_v2_edges`, either direction, transitively) — an alias of a folder identity, carried with its identity (see "Sending"). The identity edge tables (`folder_v2_edges`, `tag_v2_edges`, `feed_edges`) are not checked for references: an edge means something without its rows. A segment's articles need their feeds in the base that names it, checked when it is merged | Corrupt |

A body file passes checks 1–5 and 7 with its own schema, and each body its hash as it is stored. A body file that fails
does not suspend syncing: its articles keep wanting their bodies.

"Corrupt" is `CloudDataIncompatibleException`, handled as before: automatic syncing is suspended, and the
notification center offers a reset (a new generation). A reset recovers even the corrupt file's content as long as
the device that wrote it still exists, since every device re-sends its full state. A corrupt file is never skipped:
skipping it would lose its changes without a word.

Check 7 exists because SQLite does not enforce column types. A text value in a stamp column compares greater than
every number, so it would win every last-write-wins comparison from then on — and once in the local database, the
generated SQLDelight code's `getLong` would throw when reading it, crashing the app. It applies to pre-delta
databases too, which the pre-delta merge never checked.

Validation and merge failures are classified inside `DatabaseMerger`/`SyncRepository` and returned as `Result.Err`
(`CloudDataIncompatibleException`, `SchemaVersionException`, or a transient `CloudStorageException`); only
`CancellationException` propagates. What validation cannot catch is a well-formed file whose content is logically
wrong — a bug in the writing device, such as a row whose text is not the one its `body_hash` names (the text is not hashed
again on receipt); the hash in the file's name only proves the file is what was uploaded.

### Debouncing

How often a local change triggers a sync decides how many delta files are written, so `SyncScheduler` keeps two
windows, both measured from the last change (a burst collapses into one sync):

- **Structural changes** (subscribe/unsubscribe, rename, folders, tags, global settings, a single-feed refresh) call `scheduleSync()` and sync after `SYNC_DEBOUNCE_MS` (5 seconds).
- **Reading-state changes** (read/unread, star, mark-all-read) arrive one by one while reading, so they call `scheduleDeferredSync()` and wait for `DEFERRED_SYNC_DEBOUNCE_MS` (5 minutes) of quiet instead. A structural change arriving meanwhile shortens the wait to the 5-second window, and carries the reading-state changes with it.
- `SyncRepository.flushPendingSync()` syncs at once if anything is still pending, and is called when the app leaves the foreground: Android's `MainActivity.onStop` (not on a configuration change), the iOS scene entering the background (inside a background task), and the desktop window being hidden to the tray — Compose desktop and the native macOS app alike. Quitting the desktop app does not wait on the network for it; the next launch's startup sync sends what is pending. It first waits out a sync already in flight (which cleared the pending flag when it started), so the caller's background grace period covers that upload too. Before that, it waits — for at most `LOCAL_WRITES_FLUSH_WAIT_MS` (10 seconds) — for local writes still queued off the caller's thread (a read/unread or star change, a global-setting change, a feed-list action such as unsubscribing or moving a feed), counted in `PendingLocalWrites`: such a write schedules its sync only once it runs, so a change made just before leaving would otherwise find nothing pending yet.
- On Android and iOS the flush goes through `flushOnLeavingForeground()`, which skips an exit the app caused itself: `BrowserOpener` marks its launch (`ExternalAppLaunch`) and the next exit consumes the mark, so reading an article in the browser does not write one delta per article. The mark is cleared whenever the app is back in front. The changes stay pending for the long window, the next sync, or the next real exit.
- Any sync that runs first — a refresh cycle's, a manual one — picks the pending changes up too: an "unsynced changes" flag is cleared as a sync starts (its delta includes them) and restored on every exit but success — an error result, an exception or a cancellation (iOS cancels the refresh cycle's sync on backgrounding) — and a debounce window that expires with the flag already cleared, and nothing left in the outbox, does nothing.
- The refresh itself (`FeedRepository.refreshFeeds`, only ever run inside a `RefreshCycleRunner` cycle) schedules no sync. A refresh-then-sync cycle syncs right after it; the startup sync-then-refresh cycle has nothing after its refresh, so it schedules one short-window sync (`scheduleSync()`) for what the refresh wrote.
- A read/unread or star call that changes nothing (re-opening an already-read article) writes nothing and schedules nothing: the single-row updates are guarded on the state changing, so `read_at` / `starred_at` are stamped only by a real change. Last-write-wins therefore never lets merely re-opening an article beat another device's later "mark unread" — the unread state stays.

Deferring a change never loses it, even when the sync that would have sent it fails or is cancelled: the next sync of any kind finds it in the outbox (see "Sending" above). Only how soon other devices see it changes.

### Retrying a Failed Sync

While the app runs, `SyncRepository` retries by itself a sync that failed for a reason that may pass, so that neither the unsent
changes nor those of other devices wait for the next change, refresh or launch (`SyncRetries`):

- A sync is retried, whether the user or the app started it, after:
  - a failure `isRetryableSyncFailure` accepts: a `CloudStorageException`, or a `SyncConflictException` left after `SYNC_MAX_RETRY` tries.
    Android's background jobs ask the same. A file larger than a device accepts, to send (`SendTooLargeException`) or to download
    (`CloudDownloadTooLargeException`), is excepted: it fails the same way each time, after transferring a lot;
  - an exception other than a cancellation;
  - a sync that left rows to send because a body kept changing during its upload.
- A failed reset is never done again by itself.
- The wait is `SYNC_RETRY_FIRST_MS` (1 minute) at first and doubles with every retry up to `SYNC_RETRY_MAX_MS` (1 hour). Other syncs that fail
  meanwhile do not move it.
- A sync that completes, stops before a bulk transfer (the network gate resumes that one) or fails for another reason, a
  successful reset, and a connection being made or removed drop the retry and start the waits over. The waiting job takes the retry with an atomic
  `compareAndSet` before it syncs, so a dropped one never runs. One already taken when the connection changes runs over the connection there is
  then, as an ordinary sync, or does nothing without one.
- It is an automatic sync, so the network gate and the automatic-sync suspension apply.
- A retry that fails for the reason `lastSyncError` already gives posts no notification, so one the user has dismissed does not come back each time.

### Sync Progress Feedback

`SyncRepository` exposes `syncPhase: StateFlow<SyncPhase>` (`IDLE`, `CHECKING`, `DOWNLOADING`, `MERGING`,
`INDEXING`, `FETCHING_BODIES`, `PREPARING`, `UPLOADING`, `ARCHIVING`), so the cloud-sync settings tab can show *what* a sync is
currently doing rather than only *whether* one is running (the `syncing` flag of the `ActivityCenter.activity`
snapshot, a plain boolean). Every transition happens inside the same `mutex` `sync()`/`resetCloudData()`
already hold, so a sync queued behind another never observes a stale phase left by the one ahead of it, and the
`finally` inside that lock always resets to `IDLE` on the way out — success, a classified `Result.Err`, or an uncaught exception alike.

The phases map onto the steps above: `CHECKING` for the pointer/stub `metadata()` calls and the listing (steps 1–2),
`DOWNLOADING` for fetching cloud files (receiving, and a fold's inputs), `MERGING` for validation, folding and
`DatabaseMerger.merge()`, `INDEXING` for the `search_text` recomputation and `ftsManager.indexMissing()`,
`FETCHING_BODIES` for fetching article bodies after the send,
`PREPARING` for building a delta or base (`DeltaExporter`, `ReduceSql`, compression), and `UPLOADING` for the
`create` calls and the pointer/stub replacement. `resetCloudData()` goes through `PREPARING`/`UPLOADING` for its new
generation's base; `ARCHIVING` is used while the pre-delta file is archived and the stub put in its place.

An `AUTOMATIC` sync skipped by `autoSyncSuspended` never enters `trackSync` at all (see "Automatic-Sync
Suspension" below), so `syncPhase` stays `IDLE` for its entire (instant) duration — consistent with that skip
not spinning the sync spinner either. There is no byte-level progress (no phase reports a fraction downloaded
or uploaded) — `CloudStorage`'s `download`/`upload`/`create` take no progress callback, so a phase is the
finest granularity available without changing that interface across every provider.

### Automatic-Sync Suspension

`SyncRepository.sync(trigger: SyncTrigger = MANUAL)` takes who is asking. `SyncTrigger.AUTOMATIC` — the
debounced-write consumer, `runStartupMaintenance` (shared by desktop's `StartupTasks.kt`, Android's startup
path, and the Apple SDK's `KeryxSdk`), `backgroundUpdateLoop` (`domain/BackgroundRefreshLoop.kt`, run by
desktop's `main.kt` and the Apple SDK's `KeryxSdk`), and Android's `FeedRefreshWorker` and
`DeferredSyncWorker` — is subject to
a gate: while `autoSyncSuspended` (a `StateFlow<Boolean>`)
is true, an `AUTOMATIC` call skips the download/merge/upload cycle entirely and returns `Result.Ok(Unit)` without
spinning the sync spinner or touching the notification center, so a known-unusable cloud DB is not re-downloaded
and re-merged on every debounced write. `SyncTrigger.MANUAL` (the default, used by every UI-triggered sync — the
toolbar/menu "sync now", "Refresh All", the initial connect-time sync in both `CloudSyncController` and
`SetupViewModel`) **always runs for real**, so a person who explicitly asked for a sync always gets a real attempt
and the failure that explains why, never a silent no-op.

The gate is set by `updateAutoSyncGate` (called from both `sync()` and `resetCloudData()`, right before `emitErrorNotification`): a result carrying `CloudDataIncompatibleException` sets it, any `Result.Ok` clears it. `SchemaVersionException` is deliberately excluded — it is equally permanent, but its fix is "update the app", and gating background syncing on it would hide the moment a newly-installed version starts working again. `scheduleSync()` also checks the gate before enqueueing a debounce signal, so a write burst does not even spin up the debounce wait while the cloud is known-unusable.

`autoSyncSuspended` is deliberately **in-memory, not persisted**: a process restart is a free, honest retry (another device may have fixed the cloud data in the meantime), and the gate's entire purpose — not re-downloading/re-merging the same unusable file, and not re-raising the same notification, within one running process — needs nothing more durable than that. It clears on any successful sync (manual or automatic), on a successful `resetCloudData()`, and via `clearSyncFailureState()` — which also clears the mirrored failure-reason text — called when the connection that produced it is disconnected or switched (`CloudSyncController`).

Nothing about the reset/notification UI is affected by the gate: the notification-center `ResetCloudData` button and the settings screen's reset button are unconditional (not gated), and `lastSyncError` is left untouched by a skipped `AUTOMATIC` call, so the cloud-sync tab keeps showing why sync is currently broken.

### Network Gate (Metered Networks and Data Saver)

A second `AUTOMATIC`-only gate sits beside the one above. Deltas are small, but a sync can still move large files —
a join's or a self-repair's full send, a base to catch up from, the pre-delta `keryx.db.gz`, a fold — so on a metered network an
automatic sync by default exchanges deltas only and waits for an unrestricted network as soon as it needs one of
those bulk transfers. The OS
reports two signals through `platform/NetworkConditionMonitor` (an interface obtained from the
`platformNetworkConditionMonitor()` expect, as a `core/NetworkCondition(metered, dataSaver)` flow):
whether the current network is **metered** (Android: the default network lacks
`NET_CAPABILITY_NOT_METERED` — cellular, tethering, or a Wi-Fi the user marked as metered; iOS:
`nw_path_is_expensive` — cellular or a Personal Hotspot), and whether the user turned on the OS's **data-saving mode** (Android:
Data Saver, i.e. `restrictBackgroundStatus == ENABLED`, which Android applies to metered networks
only; iOS: Low Data Mode, `nw_path_is_constrained`, which can be set on any network including Wi-Fi).
No network at all counts as unrestricted. Desktop and macOS report neither (`supported = false`) and
are never restricted.

`domain/NetworkUsagePolicy` turns that into the one decision every caller shares:

| | Unrestricted | Metered | Data Saver / Low Data Mode |
| --- | --- | --- | --- |
| Automatic sync (`SyncTrigger.AUTOMATIC`), `meteredSyncMode` "never" | full | deferred | deferred |
| Automatic sync, `meteredSyncMode` "changes only" (the default) | full | deltas only: stops before a bulk transfer and is deferred | deferred |
| Automatic sync, `meteredSyncMode` "always" | full | full (no fold) | deferred |
| Automatic feed refresh (an `AUTOMATIC` `RefreshCycleRunner` cycle) | runs | runs | skipped |
| Manual sync / Refresh All / pull-to-refresh (`MANUAL`) | runs | runs (no fold) | runs (no fold) |

`meteredSyncMode` is a device-local setting (`local_settings.json`; `core/MeteredSyncMode`: `never` /
`deltas_only` / `always`, default `deltas_only`). It replaced the boolean `syncOnMeteredNetwork`: a file with no `meteredSyncMode` key (written before the setting, or
rewritten by an older build) is migrated from it when loaded (on → "always", off → "never"), and it is still written
as `mode == always`, so a downgraded build stays on the safe side; a new install starts at "changes only" (see
`docs/db-schema.md` for the trade-off). `LocalSettings.effectiveMeteredSyncMode` is the one place that decides
it. `NetworkUsagePolicy.automaticSyncScope` turns the network and the setting into an `AutoSyncScope` — `NONE`,
`NO_BULK_TRANSFER` (what the setting "changes only" allows on a metered network) or `FULL`. `SyncRepository` takes it as an `automaticSyncScopeFlow: () -> Flow<AutoSyncScope>` lambda —
lazy for the same reason as `cloudProvider`, since `SettingsRepository` depends on `SyncRepository` as its
`SyncScheduler` — which `SharedModule` builds with `NetworkUsagePolicy.automaticSyncScopeFlow` from the monitor and
the setting.

When `sync(AUTOMATIC)` finds the scope `NONE` (and a provider is connected), it does not enter
`trackSync` at all — no spinner, no phase, no notification, `lastSyncError` untouched — and returns
`Result.Ok(Unit)`, but unlike the suspension gate it remembers that something is pending:
`syncDeferredForNetwork` (a `StateFlow<Boolean>`) goes up, and a single waiter on the app scope
(started once, however many syncs are deferred meanwhile) calls `scheduleSync()` the moment the scope reaches
what the deferral needs, and drops the flag at that moment: the deferral is over, and the sync it schedules either
runs (a failure then reaches `lastSyncError` as usual, so the flag never claims a wait nothing is
performing) or is deferred anew if the network turned restrictive again before the debounce elapsed. A
successful sync (a manual one included) also drops the flag and cancels the waiter — unless another sync
was deferred while it ran (a generation counter tells), since that deferral covers changes it did not
upload. One that left rows to send (`SyncOutcome.LeftRowsToSend`) has not completed: the flag and the waiter stay, to send the rest,
while other automatic syncs may exchange deltas, its receive being done. Automatic syncing becoming suspended (`autoSyncSuspended`) and `clearSyncFailureState()`
(disconnect / switch) drop it too; a deferral racing a disconnect never raises the flag.

**No bulk transfer.** With any other scope the sync runs, and `DeltaSync.sync` is given `bulkTransferAllowed` — for an
`AUTOMATIC` sync, whether the scope is `FULL` at that moment; for a `MANUAL` one, always yes. It is asked afresh right
before every bulk transfer, before any local state is changed for it, and once it says no the sync stops there with
`SyncOutcome.DeferredForBulkTransfer`:

- pointer absent and `keryx.db.gz` changed — before it is absorbed ("Migration");
- pointer absent and this device would create a new generation as its first device — before joining;
- pointer absent and this device has a generation of its own — before replacing it ("Never pointed at again");
- the pointer names another generation — before rejoining (and, for a pointer that did not replace this device's
  generation by a reset, before receiving from it);
- the recorded send to resume (step 0) is a full send — before its upload;
- the legacy watch finds `keryx.db.gz` changed — before it is absorbed, and, after the send, before its archive is uploaded;
- a clone detected in the listing or in the bases — before rejoining (for changes that may be in no file any more, the sync does not stop:
  it goes on without reading bases or rejoining; it stops only if the network changes after the rejoin);
- the listing shows that the pointer names a retired generation — before replacing it ("Self-repair"), and again once
  its receive is done, before the replacement's full send: what that receive merged stays (merging is idempotent), and
  the repair resumes on a network that allows it;
- receiving — before each base download (`firstBases`, including every unknown base when away too long, and the
  unknown bases fetched for a gap), discarding what was folded so far: directories and deltas are merged only at the end,
  so nothing of them is merged or recorded, while the segments of an earlier base of the same receive, merged already, stay;
- receiving a base's segments — before each few of them, unless a sound copy of each is in the cache already, as after a prepared rejoin (a base's directory likewise), or a lookup
  finds one it lacks gone: such a base cannot be had whole on any network, so the sync passes it over and goes on, as it does on an unrestricted one; those merged stay merged and recorded;
- sending while `full_pending` is set, and a generation's first base — before **each** file (`domain/SendGate`), so a send of many files stops
  soon after the network turns metered. What is committed or uploaded stays, and the next sync goes on from there (a first
  base in another generation, with the same body files).

Fetching the bodies articles want waits for such a network too, without stopping or deferring the sync.

Receiving from a generation this device left ("Receiving afterwards" under "Never pointed at again") follows the same
rule without stopping the sync: its bases wait for such a network, left unseen (and the generation's record kept) until
then, while its deltas are received — merged and recorded — on any network, and the sync goes on.

There is no partial sync — sending deltas past a base skipped for the network: clone detection relies on the bases, and a send under
a stale generation or a clone's identity would go to the wrong place. Only a base no network can bring whole, one of its segments being gone, is passed over, as on an unrestricted network. A receive merged before the stop stays merged
(merging is idempotent), and a file already being transferred finishes even if the network changes meanwhile, as in a fold. Folding is governed by `compactionAllowed` alone, as before. A sync that stopped this way did reach the cloud,
so as far as errors go it succeeded — `lastSyncError` clears, no notification, `autoSyncSuspended` lifts — but it
may have sent nothing, so the pending-changes flag is restored as on a failure, `last_synced_at` is not recorded
(only a sync that got through step 6 records it), and the deferral is raised requiring `FULL`.

The outcome also says where the sync stopped (`DeferralStage`). A stop before the receive was done (`RECEIVE`: a base,
a join or rejoin, a self-repair or the replacement of this device's own generation, the pre-delta file, a resumed full send) is remembered (`receiveDeferralPending`); while it holds and
the network still does not allow `FULL`, an `AUTOMATIC` sync is deferred at its entry without touching the network, as
a scope `NONE` is, since listing the cloud again would only stop at the same transfer. A stop at `FULL_SEND` (the
receive finished; only the full send is left) is not remembered, so another sync can still receive other devices'
deltas. The flag is cleared with the deferral (a completed sync, a disconnect, the waiter firing). The deferral is
recorded inside the sync `mutex` (lock order `mutex`, then the deferral lock — never the reverse), so a manual sync or a
disconnect queued behind a stopped sync always settles after it, never before.

The waiter waits for "at least what the deferral needs": the required scope (`NO_BULK_TRANSFER` for a sync deferred
outright, `FULL` for one stopped before a bulk transfer) is a `StateFlow` raised only upward under the deferral lock
while the deferral lasts, and reset when it clears; the waiter `combine`s it with the scope flow. So a `FULL`
deferral raised while the waiter already waits for `NO_BULK_TRANSFER` is not dropped when the network allows only deltas,
and once the waiter sees enough it checks again under the lock that the requirement has not been raised meanwhile.

**A deferral that lasts.** An ordinary deferral resolves itself once an unrestricted network returns, so it is shown
only in the Cloud Sync settings tab's connected row. But one that needs a bulk transfer can leave a device syncing
nothing at all for as long as it stays on mobile data, so every time a deferral is recorded, `SyncRepository` also
checks how long ago the last sync completed (`last_synced_at`, recorded only by a sync that got through step 6 with everything sent and on a successful reset of the cloud data, and kept
across processes, unlike the deferral itself). When that is at least `SYNC_DEFERRAL_WARNING_MS` (24 hours) — whatever
the deferral's reason — it posts one coalesced `WARNING` to the notification center
(`NotificationText.SyncDeferredLong`, next action `ShowSettingsTab(cloud_sync)`, where the reason and "Sync Now"
are); a device that never completed a sync gets none. The warning is withdrawn when a sync or a reset of the cloud data completes (inside the sync
`mutex`, after `last_synced_at` is recorded, whatever the deferral generation) and when the deferral is cleared
(disconnect / switch, automatic syncing suspended); the waiter dropping the flag does not withdraw it, since the sync
it schedules has not completed yet. The `last_synced_at` read is best-effort (see [error-design.md](error-design.md)): if it fails, the warning is
skipped and logged, the deferral is recorded and its waiter started all the same, and the next deferral checks again.
The withdrawal after a completed sync or reset runs even if it is cancelled at that point (inside `NonCancellable`), so
a warning is never left up for a sync or reset that completed. The check and the post run under the deferral lock in one step, and so does the
withdrawal, so a check that read a stale `last_synced_at` can never post after a completed sync withdrew. The
notification center is session-only, so after a restart the next deferral posts it again if it still applies.

Like `autoSyncSuspended`, the deferral is **in-memory**: the pending changes themselves are already
persisted in `sync_outbox`, so the next sync that is allowed sends every change made in the meantime. The waiter only covers the time the process stays alive; Android additionally
hands the deferred sync to a `WorkManager` job that waits for a network the sync is allowed on (an unmetered one,
unless the setting is "always" — only an unmetered network is sure to let a deferral through: under "changes only" it
may need a bulk transfer, and Data Saver defers on a metered network too, though switching Data Saver off lets a
metered one through and the job merely waits on the safe side — `NetworkUsagePolicy.deferredSyncNeedsUnmeteredNetwork`), so it also happens
after the app is closed (see "Deferred sync" in [background-update.md](background-update.md)). On iOS a
deferral left by a closed app is picked up by the next background refresh or foreground sync that the
network allows.

The automatic feed refresh stays allowed on a metered network because each fetch is a conditional
request and usually small; only the OS's data-saving mode, the user's explicit request to save data,
stops it.

## Merge (`DatabaseMerger` + `MergeSql`)

The folded transport file (or a validated pre-delta database) is attached as `cloud` and merged table by table.
A transport file goes through `DatabaseMerger.mergeTransport`: `KeryxDatabase.Schema.migrate` is never run on it, its
`user_version` is checked against `TransportSchema.VERSION` (an older one is migrated by `TransportFiles.prepareForMerge`),
and the ambiguous `SQLITE_ERROR` case of the classification below is checked against the transport schema
(`TransportFiles.schemaMatches`) instead of `MergeSchema`. `merge` keeps the pre-delta mode for the migration.

> [!IMPORTANT]
> SQLDelight's JVM `JdbcSqliteDriver` opens a new connection per statement for file DBs. Therefore, executing `ATTACH` through the driver makes it invisible to subsequent merge statements (`no such table: cloud.*`). The merge is done on a **single dedicated connection** in `platform/DatabaseMerger`: attach → version check → merge (transaction) → detach.

**Conditions every merge rule must meet**, so that the guarantees in "Design Philosophy" (no data lost, and the convergence of
eventual consistency) hold for any statement added or changed:

- Every synced column belongs to exactly one field group with one stamp (or an explicit OR rule); a column in no group
  changes only through an explicit fold rule (`RowFold`: the earliest `created_at`, an article's latest `cached_at` /
  `updated_at` / `deleted_cached_at`, the greatest non-NULL `v2_id`), and one with neither diverges between devices. The identity merge
  moves a row's id, and the references it rewrites (`feed_tags.feed_id` / `tag_id`, `articles.feed_id`), onto the
  canonical id; that is not a fold rule, so every other column that has no fold rule — a `UNIQUE` one such as
  `feeds.url`, or a reference that is a value such as a feed's folder assignment — still needs its field group.
- The tie rule is a total order on values (`SyncLww`), so arrival order never decides the result.
- Merge and fold statements stay idempotent, commutative and associative (checked by `SyncAlgebraTest`).
- A statement that drops, folds or re-keys rows moves their children (articles, `feed_tags`, fetch state, raw folder
  assignment) first.
- Folding (`ReduceSql`) and garbage collection obey the same rules, so a fold equals the files it replaces.
- A derived cache (`feeds.folder_id`) is computed from synced state alone, and a displayed name or its numbering
  derives from synced data only.

Merge SQL (`MergeSql`) key points:

- **Explicitly specify columns**, and only columns present both in the transport schema and in a pre-delta database
  migrated to the current schema, so one statement set (`MergeSql.all`) serves deltas, bases and the migration. A
  transport file's merge (`MergeSql.transport`) runs three more statements first, which add its edge tables
  (`folder_v2_edges`, `tag_v2_edges`) to `main.ks_v2_edge` and its `feed_edges` to `main.ks_feed_edge`, and one last, which records
  where the file says bodies are (`recordBodyLocations`, into `main.ks_body_location`). A merge whose changes go on to devices that do not
  receive the file (`MergeSql.transportPassedOn`: receiving afterwards) also queues the articles whose bodies it learns a
  place of; a pre-delta
  database has no edge tables, and its rows' `v2_id` — set by the migration's re-key — carry the same tag/folder
  edges, while its feed URL collisions are observed by the feed identity step like any file's.
- **Identity edges are recorded in every merge**: before anything else, the `(v2_id, id)` of every cloud tag or folder
  row that carries a `v2_id`, and of main's own rows (again at the very end, for a `v2_id` the merge brought in) — all
  `INSERT OR IGNORE` into `ks_v2_edge`. The identity step below reads them.
- **A tie is decided by value, in every statement.** When both sides carry the same stamp, the group whose
  normalized values compare greater wins. Precisely (`SyncLww`), each version of a field group gets the rank row
  value `(stamp IS NOT NULL, COALESCE(stamp, 0), v1 IS NOT NULL, COALESCE(v1, 0), v2 IS NOT NULL, COALESCE(v2, 0),
  …)`, where `v1, v2, …` are the group's values in order, and the two ranks are
  compared with SQLite's row-value `>` (BINARY collation). A version replaces the other only when its rank is
  strictly greater. So a stamped version beats an unstamped one (NULL means "no such event"), the greater stamp wins,
  and at an equal stamp the values decide in column order: NULL lowest, then SQLite's own ordering (integers
  numerically and below text, text byte by byte). Every element is non-NULL, so the comparison is never NULL, and
  identical versions never replace each other. Every group has exactly one stamp; an article's
  body group puts one element, `body_kind`, in front of all of these (below). The pre-delta rule ("a tie goes to the cloud") converged only because the
  cloud held a single file; with deltas, devices merge files in different orders, and a side-based rule would let
  that order decide. A device's own write always stamps above what its row already holds (see "Design Philosophy"
  in [db-schema.md](db-schema.md)), so a tie only arises between writes made independently on two devices — in the
  same millisecond, or at different times when both clocks run behind the stamp they already held (each then stamps
  `previous + 1`).
- **Duplicates inside `cloud` are folded onto one id.** A folded file can hold two rows of one feed (the same
  `url` under different ids) or of one article (the same `(feed_id, guid)` under different ids) from different
  devices. The feed identity step records the first as an edge and reads the cloud side folded onto canonical ids —
  one row per canonical feed id and per canonical article id, by the ordinary per-group rules — so every statement
  after it matches rows by id alone and never has to pick one of two rows. (Tag and folder names are no
  longer unique keys: their ids derive from the creation-time name, so independently-created same-named rows converge
  to the same id, but renames can leave different ids sharing the same current name. The UI numbers such rows.)
- **Rows absent from `cloud` mean nothing.** A delta holds only some rows; the statements whose outcome depends on a
  referenced row (`feedTags`' tag resolution, the pre-delta merge's "a folder main can resolve nowhere → NULL") get
  the same answer as before because every delta carries the rows its rows reference, or for a folder alias the
  identity edges leading to one (checked by validation step 9). A feed's resolved folder never reads `cloud` at all:
  it depends only on main's final raw assignment, identity map and folder state.
- feeds / tags / folders / global_settings: last-write-wins (including logical deletion). The `ON CONFLICT` in the
  feeds statement handles only content fields (url/title/description/… + `updated_at`); the user-edited fields are
  merged by dedicated statements using their own stamps: `mergeFeedFolder` (`folder_id` / `folder_updated_at`),
  `mergeFeedSortOrder`, `mergeFeedCustomTitle`, `mergeFeedDeletedAt`.
  **A feed's folder assignment is stored raw.** `ks_feed_folder_raw` holds each feed's raw assignment — the folder id
  and stamp as the winning version wrote them, whether or not that folder is alive here — and is the source of
  truth: every local move writes it (`feeds.updateFolder` / `updateFolderAndSortOrder`, including the moves out of
  a deleted folder), every file carries it as stored (see "Sending"), and `mergeFeedFolder` ranks the incoming raw
  version against the stored raw one by `SyncLww.FEED_FOLDER` and records the winner — raw against raw, exactly as
  `ReduceSql`'s fold ranks them, so every merge order and every fold picks the same winner. **A raw value is never
  rewritten**: not mapped onto a canonical id when the merge moves a folder identity ("Identities of tags and
  folders" below), not replaced by NULL when it names a folder this device holds no row for. A tie between two
  assignments with the same stamp is settled by their folder id values, so if a value could change after it was
  written — by a re-key here, or by being mapped in a merge but not in a fold — one device or one fold could compare
  different values than another and keep a different winner. The one exception is a pre-delta file (never folded):
  a reference there to a folder with neither a row in main nor an entry in `ks_id_remap` — an older build's orphan —
  is recorded as NULL, since no later send could carry anything for it. `feeds.folder_id` / `folder_updated_at` are
  a cache derived from the raw row by the view `ks_feed_folder_resolved` — the raw folder id mapped one hop through
  `ks_id_remap` (so an alias names its identity's canonical folder), while that folder exists and is alive, else
  NULL, with the raw stamp — which schema triggers write into `feeds` whenever a raw row changes, a folder is
  inserted, deleted or revived, or a folder entry of `ks_id_remap` is added, changed or removed, in the same
  statement, whoever writes: the merge (its `folders` statements, the identity step and `mergeFeedFolder`), a local
  move, a folder's deletion or its reactivation by name. The resolved value therefore depends only on the final raw
  assignment, the identity map and the folder state — a folder deleted by one file and revived by a later one puts
  its feeds back, in any order — and never names a folder that does not exist, so it cannot violate the foreign key.
  A feed's fetch state (`feed_fetch_state`) is device-local and never merged.
  feeds are matched by **`id`**, which is deterministically generated as **UUIDv5** from the `url` a feed was first
  subscribed at (`IdGenerator.feedId`), so the same feed subscribed on two devices has the same id; a feed whose URL
  a permanent redirect changed keeps its id, and the feed identity step below brings it together with a feed
  subscribed anew at its URL.
- **tags / folders: per-field last-write-wins**, like feeds: name (`name_updated_at`), color (`color_updated_at`,
  tags), sort order (`sort_order_updated_at`) each by its own stamp; `updated_at` stamps creation, deletion and
  reactivation only. Two devices changing different fields of the same tag both keep their change, and a rename,
  recolor or reorder concurrent with a delete does not undo the delete (creating the name again does). Rows are matched by
  **id only** — a tag's or folder's id is derived from its creation-time name (`IdGenerator.tagId` /
  `IdGenerator.folderId`; the v2→v3 migration re-keyed the existing rows once), so the same name created
  independently on two devices converges into one row through the ordinary per-field merge. A row whose id main
  does not hold is inserted as-is: a name main holds under another id (two renames that landed on one name) is
  allowed through, so same-named rows coexist and the UI numbers them. One intended consequence of the
  name-derived id, matching feeds' "the same URL is the same feed": a tag renamed on one device and the same name
  created afresh on another before the first sync are ONE row after the merge, and the name is decided by
  `name_updated_at` — so the creator of the name may see it change to the rename ("Work" renamed to "Job" on one
  device, "Work" created on another: one tag named "Job" everywhere).
- **Identities of tags and folders (every merge).** A tag or folder re-keyed by the v2→v3 migration keeps its
  pre-upgrade id in `v2_id`; a row created afterwards has NULL. Two devices that shared a v2 id derive different
  name-derived ids if they renamed that row differently before upgrading, and an id-only match would keep both.
  `V2IdentitySql` therefore runs first in every merge — delta, base and pre-delta — once the edges above are
  recorded, for folders and then tags:
  1. **The identity.** The edges of `ks_v2_edge` (plus the moves of `ks_id_remap`, which normally duplicate them)
     form an undirected graph; the ids it connects — two row ids sharing a `v2_id`, transitively — are one identity.
     A row id is one node whatever row carries it, so rows sharing an id are trivially the same identity.
  2. **The canonical id** is the smallest (byte-wise) row id of the identity: of the ids the edges name as row ids
     and the ids of the rows on either side; a pre-upgrade id is never one. It depends only on the set of edges
     this device has seen — not on the order files arrived in, how they were folded, or what one file happens to
     contain. Edges are never deleted, so the canonical id only ever moves to a smaller id, and every device ends
     on the same one once it has seen the same edges; full sends and bases carry every edge and a delta carries the ones recorded since, so every device
     eventually does.
  3. **The cloud side** is read, not rewritten: its rows are mapped onto their canonical ids and folded into one row
     per id by the ordinary per-group last-write-wins (`created_at` the earliest, `v2_id` the greatest), into a temp
     table the per-field merge reads; `feedTags` maps the cloud's tag references through the same map, and links to
     aliases of one tag fold into one link per `(feed_id, tag_id)` by the ordinary last-write-wins. A feed's folder
     reference is the exception: it is a raw assignment, compared and stored as the file wrote it (above). Leaving
     the attached file untouched keeps a pre-delta file's own foreign keys and triggers out of play.
  4. **The main side is re-keyed.** Each main row whose id has another canonical id is merged into the canonical
     row (created from it when main lacks one) by the same per-group rules; its tag links move (`feed_tags`: a link
     colliding with one the canonical tag already has folds into it by last-write-wins), and so do the unsent
     `sync_outbox` entries naming it (`pk` for `tags` / `folders`, `pk2` for `feed_tags`). Then every id of the
     identity map whose canonical id is another one — main's own, and the aliases only the cloud file used — is
     recorded in `ks_id_remap` (`domain/IdRemapSql.kt`, chains folded; an unchanged entry is not rewritten). For
     folders, that table's triggers re-resolve every feed whose raw assignment names a moving id onto the canonical
     folder, while the raw assignment itself stays as it was. Then the old rows are deleted. Once the merge has committed — never inside it —
     `DeltaSync` republishes `ks_id_remap` (`IdRemaps.publishFromDb`), for a receive's merge and the
     pre-delta migration's alike, so the selection, the feed list's expansion and `local_settings.json` follow the
     move; a failure to publish is logged and does not fail the sync, since the database is the source of truth
     (every write resolves a stale id itself, and the next merge or launch publishes again). A delta or base merge
     records none of this in the outbox (`sync_merging`), and none needs sending: every device reaches the same
     canonical id from the same edges.

  The order is foreign-key safe with foreign keys enforced: a canonical row exists before a child points at it,
  every child has moved before its old parent is deleted, and a moved child changes only its referencing column (an
  orphan link main already held is moved without tripping its feed's check), so nothing in the step can fail on
  main's own state. A second run changes nothing. **An intended behavior change** from the earlier design (which
  kept a cloud row at its own id when the target id was held by an unrelated row): rows connected by the same id or
  the same `v2_id` are always merged into one row — consistent with the name-derived id's rule that the same name is
  the same tag. In particular, two distinct pre-upgrade rows whose names crossed — one device renamed "Work" to
  "Job" and "Job" to "Work" before upgrading, another did not — share name-derived ids across the two devices, so
  their edges join them into one identity and they become one tag or folder holding both rows' feeds. This is
  accepted as intended: such links can only come from migrating v2-era data (a device's own upgrade, or absorbing a
  pre-delta file an older build wrote), never from anything a version-3 device does.
- **Identities of feeds and articles (every merge).** A feed's id is derived from the URL it was first subscribed at
  and kept across a permanent redirect, so a feed subscribed anew at a moved feed's URL — on another device, or here
  before the redirect was seen — holds the same URL under another id. `FeedIdentitySql` runs right after the
  tag/folder step in every merge — delta, base and pre-delta — so tag ids are already canonical when feeds' links move:
  1. **Edges.** Two feed ids that held the same `url` form an edge `(a, b)`, `a < b`, in `ks_feed_edge`, a grow-only
     set that is never cleared. The merge adds every URL collision it can see — between main's feeds and the file's,
     and inside the file — and a transport file's own `feed_edges` (`INSERT OR IGNORE`, so a known edge adds
     nothing). `ks_id_remap`'s feed moves are read as edges too. Edges come only from two ids holding one URL at the
     same time, never from a URL's history: a feed's earlier URL may since have been subscribed by an unrelated feed.
  2. **The canonical feed id** is the smallest (byte-wise) id of the connected component. It depends only on the set
     of edges, which only grows, so it only moves to a smaller id, and every device reaches the same one once the same
     edges have arrived. Whether a collision is observed at all can depend on the order files arrive in, so **an edge
     this device found is recorded for sending even inside a merge** (`ks_capture_feed_edge_insert` has no
     `sync_merging` guard — the one exception to "only local changes are sent"); full sends, bases and deltas carry
     the edges, so once observed anywhere an edge reaches every device.
  3. **Article identity** needs no edges: an article's key is `(canonical feed id of its feed, guid)`, and its
     canonical id is the smallest id among main's and the file's rows with that key. An id main holds keeps main's key,
     even when the file carries it under a feed this device does not yet know to be the same one: the file's row is
     then merged into main's row of that id (its read, star, deletion and body groups by their own stamps, never its
     `feed_id` / `guid`), so nothing it carries waits for the edge — the file is recorded as applied and is not merged
     again, and the edge's later arrival only moves the row onto its identity's id.
  4. **The cloud side** is read, not rewritten: `cloud.feeds` mapped onto canonical ids and folded into one row per id
     by the per-group last-write-wins (content, sort order, custom title, subscription state and the raw folder
     assignment, kept as the file wrote it; `created_at` the earliest), and the touched `cloud.articles` likewise
     folded by canonical id exactly as `ReduceSql` folds them (`RowFold`); articles the identity does not touch are
     read straight from the file, so a merge whose file holds no collision copies no body.
  5. **Main is re-keyed**, in an order that cannot fail on main's own state with foreign keys enforced: (a) the feeds —
     each moving row's `url` is parked on a value no subscription can have, the canonical row is created from the
     moving rows or folded into by the same per-group rules, and the moving rows' raw folder assignments fold into the
     canonical feed's raw row by `SyncLww.FEED_FOLDER`, from which the triggers resolve `feeds.folder_id`; (b) the
     articles — of several main rows of one key, the one with the **largest rowid** survives, the others are folded
     into it (taking the text its final `body_hash` names from whichever of them holds it — or, where the cloud's row will
     win the body and comes without its text, the text that row names) and deleted, every remaining row whose id is not its key's canonical id takes it in place (the rowid
     stays), and the articles of moving feeds take the canonical feed id; (c) `feed_tags` move to the canonical feed,
     a link colliding with one it already has folding into it by last-write-wins, and `feed_fetch_state` (device-local)
     keeps the canonical feed's row if it has one, else the smallest moving id's — without its validators, which belong to the url they were fetched from and are dropped by any change of a feed's `url` (see "feed_fetch_state" in [db-schema.md](db-schema.md)); (d) the unsent `sync_outbox` entries
     naming a moving feed or article id are rewritten; (e) every feed and article id whose canonical id is another one
     — main's, and aliases only the file used or only an edge names — is recorded in `ks_id_remap` as kind `feed` /
     `article` (chains folded); (f) the old feed rows are deleted, every child having moved off them.
     `ks_search_pending` and `ks_search_awaiting_body` follow (see "FTS5 Handling").

  Running the step twice changes nothing. A delta or base merge records none of the re-key in the outbox
  (`sync_merging`), and none needs sending: every device reaches the same canonical ids from the same edges. The
  pre-delta merge and the trailing receive ("Receiving afterwards" under "Never pointed at again") run with capture
  on, so what they write is sent like any other row they change. **Subscription state
  stays plain last-write-wins**: a feed folded with a tombstone carrying a newer `deleted_updated_at` comes out
  unsubscribed, and one subscribed after the tombstone's stamp stays subscribed (every subscription is stamped; one
  from a version that did not stamp it loses to any tombstone), exactly as when two devices hold one URL under the
  same id; the identity step only puts rows of one
  feed on one id and invents no rule of its own. Once the merge has committed, `DeltaSync` republishes `ks_id_remap`
  (`IdRemaps.publishFromDb`) as for tags and folders, and the merge's listener notification includes
  `feed_fetch_state`.

  **A refresh's permanent redirect** runs the main-only half of the step (`FeedIdentitySql.mergeLocally`, inside
  `FeedRepository.applyFetch`'s transaction) when the redirect target is another feed's URL **on the same host** —
  compared case-insensitively, scheme and port ignored. Its first statement is a write (`feeds.recordRedirectEdge`,
  which records the edge only when another feed holds the target), so the reads after it run under the write lock.
  The two feeds are then merged onto the canonical id with `sync_merging` set, so the re-key records nothing while the
  new edge is still recorded for sending — which brings every other device to the same merge. A merged feed that came
  out deleted while the user still had either feed is revived as a stamped re-subscribe (`feeds.reviveAfterMerge`),
  so a redirect never unsubscribes a feed silently (two tombstones stay deleted); the fetched articles land in the
  canonical feed, and the new-article count is recounted against it. After the commit the re-keys are published
  (a failure is logged, not thrown) and the lists are told in a `finally`. A redirect to **another host** is no proof
  the two feeds are one: the URL is left alone (`feeds.updateUrl` writes nothing while another feed holds the target),
  no URL change is announced, and the refresh succeeds rather than failing `UNIQUE(url)` on every cycle.
- articles, four groups:
  - **Body** — the body's name (`body_kind`, `body_hash`), `title`, `url`, `author`, `published_at`, `thumbnail_url` (and
    `feed_id` / `guid`, which the local merge never rewrites on an existing row), stamped by `body_updated_at`.
    `body_kind` comes first, before the stamp: `content` (2) outranks a `summary` alone (1), which outranks no body (0); then
    `body_updated_at`, then the values, the body's by its hash. So `content` is effectively OR-merged, a summary never
    replaces content, and the title, URL, author and the rest always come from the same version as the body. **The text
    follows the name**: `content` / `summary` are taken from a row that carries the text of the winning name, and otherwise
    stay as they are, with `held_body_hash` saying which body they are ("Bodies"). So in the local merge a light row never erases a
    text, and whether the named text or the row alone came first makes no difference. A transport file has no `held_body_hash`, so a
    text in it is always the one its row names: folding two rows keeps the text of the winning name if either row carries it, and
    otherwise leaves the text out, dropping that of the body that lost; the places of both stay until a fold takes in every segment, which
    keeps only those of the bodies its articles name. A body that lost and is then named again by a row with neither its text nor a place would
    therefore stay without it, depending on the order of folding, so no device writes such a row: while the named text is not here, a
    refresh leaves the title and the other columns of this group, and with them `body_updated_at`, as they are, unless it brings
    a body the row takes (`articles.insert`). A device that receives a
    fold without the text keeps the text it already held, but does not get the older text it would have shown meanwhile had the
    files been merged one by one; the synced data is the same either way, and the named text replaces both once it arrives.
    `summary` is dropped to NULL once the article has
    `content`. A refresh's local write follows the same precedence (`articles.insert` keeps the stored `content` when
    the fetch has none), so a device cannot end up holding a body the others' merges refuse. `body_updated_at` moves only when a body column changes (a refresh that rewrites an unchanged article
    leaves it) — the text fetched is compared with the body the row names, not with the text held, so every device treats one
    response alike —, never on a read, star or deletion — so a device that merely opened an article cannot make its older
    body beat another device's newer one.
  - **Read** — `is_read` by `read_at`.
  - **Star** — `is_starred` by `starred_at`.
  - **Deletion** — `deleted_at` by `deleted_updated_at` (a cache cleanup, or the undelete an unstar of a deleted
    article stamps).

  The star and the deletion are **independent**: no rule in the merge or the fold crosses the two groups, so a row
  can come out both starred and deleted — a star from one device, a cache cleanup from another, or the star of one
  row and the cleanup of another row that a feed or article identity merged into it. **Whether an article is shown is
  decided when it is read: an article is visible while it is not deleted, is starred, or was seen in its feed on a later day
  than its deletion was judged by**
  (`(deleted_at IS NULL OR is_starred = 1 OR COALESCE(cached_at / 86400000 > deleted_cached_at / 86400000, 0))`,
  the predicate every article list, count, search and mark-all-read uses —
  `articles.sq`, `data/local/ArticleVisibility.kt`). So a star is never lost to a cleanup made anywhere, in any order.

  `deleted_cached_at` is the `cached_at` a cleanup judged the article by. It is **in no group**: the merge and the fold keep the
  greatest non-NULL value (`RowFold`), like `cached_at`. As a value of the deletion group it would follow the later stamp, and a
  cleanup that went by older information would replace the basis of one that went by newer, bringing an article
  that has expired everywhere back. The comparison is by day, since a delta carries `cached_at` only when its day changes: by the
  millisecond, devices holding different values of one day would show different articles. A deletion by an
  earlier version brings no `deleted_cached_at`, so it is not undone this way while the row has none. A value another cleanup recorded,
  before or after, stays in the row and then decides, whichever deletion has the later stamp. "Sync Target Article Range" has what this is for.

  Locally a star touches only its own group; an unstar of an article already deleted here also stamps an undelete, so
  the article stays on screen until the next cache cleanup deletes it again. An unstar of an article not deleted
  leaves the deletion group alone, so an older deletion from another device that arrives afterwards still wins it and
  the unstarred article is hidden, as in version 2. Version 2 already wrote rows both starred and deleted
  (a star older than another device's cleanup) and hid them; `2.sqm` records each one's star as removed at its
  deletion — for the local database and for a pre-delta cloud file the merge migrates with it alike — so they stay
  hidden after the upgrade. Why: with no rule across the groups, each is a plain last-write-wins of its own, so the
  merge and the fold stay idempotent, commutative and associative; and since visibility is decided when an article is
  read, a cache cleanup never erases a star, nor hides an article another device saw later.

  `cached_at` and `updated_at` take the newer value (`updated_at` is the row's generic stamp, no group's key), and
  `created_at` the earlier. `search_text` is not merged: an article whose body the merge
  filled in or changed is registered in `ks_search_pending`, a newly inserted article starts with `''`, and one inserted
  without a body is recorded in `ks_search_awaiting_body` (see
  "FTS5 Handling"). Articles are matched by **`id`** (UUIDv5 of `(feed_id, guid)`, `IdGenerator.articleId`), after the
  feed identity step has put every article of one key on one id.
- feed_tags: last-write-wins. A link is imported only if its feed and its tag exist in main (both by id — a tag's
  id is name-derived, so the same tag carries the same id on every device); a link whose tag main entirely lacks is
  an orphan and is skipped. A link to a tag main holds only as a tombstone is imported like any other: it rides its
  own `updated_at`.
- `NOT EXISTS` / `EXISTS` guards skip rows colliding with main (a feed's URL or an article's `(feed_id, guid)` under
  a different id — which the feed identity step leaves none of, so these are defensive — or a referenced row main
  lacks) so UNIQUE / FK violations do not fail the whole transaction — except that an article main already holds by
  id is always merged into that row, whatever key the file carries it under (see "Identities of feeds and articles"). Tag and
  folder rows carry no extra guard: a name main holds under another id is allowed through, and same-named rows
  coexist.
- `MergeSql.all` order: the cloud rows' and main's rows' identity edges, the tag/folder identity step
  (`V2IdentitySql`), the feed/article identity step (`FeedIdentitySql`), folders (per-field statements by id, then
  the insert), feeds, the folder merge and the other three `mergeFeed*`, tags (per field, insert), articles,
  feed_tags, global_settings, and main's own rows' identity edges (`MergeSql.transport` puts the edge tables' three
  statements in front: `folder_v2_edges` and `tag_v2_edges` into `ks_v2_edge`, `feed_edges` into `ks_feed_edge`). Folders precede feeds (for
  `feeds.folder_id`), and the `mergeFeed*` statements follow both.
- The bookkeeping tables (`sync_outbox`, `ks_search_pending`, `ks_feed_folder_raw`, `sync_merging`, …) carry no
  constraints beyond their primary keys, and the triggers on them and on `feeds` / `folders` only append to the
  outbox, create a feed's raw row, or write a resolved folder that exists, so the classification below still holds
  that main can only already violate FOREIGN KEY constraints.

`ReduceSql` folds transport files into one with the same per-field rules and tie-break, keyed by primary key only —
no local guards, which belong to each device's own merge. The edge tables fold by union (`INSERT OR IGNORE`), plus
the `(v2_id, id)` of each input's tag and folder rows that carry a `v2_id`, and, for `feed_edges`, every URL collision
between an input's feeds and the accumulator's or within an input — recorded before the feeds upsert can change a
`url`, since the fold still matches feeds by primary key and keeps one `url` per id — so a base built by folding keeps
every edge a merge of its inputs one by one would see. The fold rules the merge's identity steps share (the earliest
`created_at`, the article and feed-row groups, the summary normalization, the greatest `v2_id`) live in one place,
`domain/RowFold.kt`, so a folded base and the merge of its inputs cannot disagree.

### Merge Failure Classification

`DatabaseMerger.merge` classifies a failure from `mergeUnclassified` (its private, unclassified implementation) using SQLite's **error code** — not message text, which is locale- and driver-version-fragile — found by walking the cause chain for an `org.sqlite.SQLiteException` (`findSqliteCause`, bounded against a cause cycle). `SchemaVersionException` is caught and rethrown first, before the classifying catch-all, so it is never reclassified. Classification is deliberately conservative: an error it doesn't recognize (or one with no `SQLiteException` in its cause chain) is rethrown unchanged, so a miss falls through to `SyncRepository`'s own catch-all as a transient `CloudStorageException` rather than regressing behavior.

The split between the two layers is: the desktop `actual` only reduces `resultCode.code and 0xFF` to a driver-independent `SqliteFailureCategory` (`CORRUPT` / `CONSTRAINT` / `STATEMENT_ERROR` / `OTHER`), gathers the evidence the table below needs, and logs the verdict; the policy in the table below is `domain/MergeFailureClassifier.classify` in `commonMain` — a pure function of (category, error-code name, the local foreign-key verdict, a lazily-invoked `validateSchema` callback, a lazily-invoked cloud-integrity callback) returning a `CloudDataIncompatibleException` or `null` (= rethrow the original failure unchanged). The `validateSchema` callback is invoked only for the ambiguous `STATEMENT_ERROR` case and the cloud-integrity callback only for `CORRUPT`, since each reopens the downloaded file. Nothing about the classification itself is platform-specific, so a target whose driver exposes no numeric error code (Android's `android.database.sqlite.SQLiteException`) only has to produce the same category.

The Apple `actual` (`DatabaseMerger.apple.kt`) applies the same mapping and the same `MergeFailureClassifier`, but finds the code differently, walking the cause chain (bounded the same way) for either of two exception types: its own `SqliteException` from `platform/RawSqliteConnection.kt` (the dedicated merge connection), which carries the result code directly, or SQLiter's `SQLiteExceptionErrorCode`, which `NativeSqliteDriver` throws while the cloud file is being opened and migrated. SQLiter keeps the raw `errorCode` private, so `errorType.code` — the primary code only — is the one readable value; that getter throws for a code SQLiter has no enum entry for, which is treated as "no code found" (rethrown unchanged).

Before attaching, the Apple `migrateCloudIfOlder` brings an older cloud file up to the local schema by opening it through `NativeSqliteDriver` in rollback-journal mode. That driver opens (and so migrates) the file lazily, on its first statement — the same reason `DatabaseDriverFactory.apple.kt` runs one on creation — so it runs a trivial `SELECT 1` before closing the driver, then re-reads the file's `user_version` and throws an `IllegalStateException` if it still isn't the local schema version. That exception deliberately carries no SQLite result code, so the merge leaves it unclassified (transient): a migration that silently did nothing may be an app-side fault, and must never be answered with the destructive cloud-data reset.

| SQLite primary result code | Classification |
| --- | --- |
| `SQLITE_NOTADB`, `SQLITE_CORRUPT`, `SQLITE_FORMAT`, `SQLITE_EMPTY` | **Permanent only once the cloud file is shown to be broken.** After the rollback, the downloaded cloud file — a temp file nothing else writes — is opened without creating it and checked with `PRAGMA quick_check`: problems reported, or opening/checking it fails with `SQLITE_NOTADB`/`SQLITE_CORRUPT` → `CloudDataIncompatibleException`; `ok` → the corruption is in the *local* DB, so rethrown unchanged; anything else (undetermined) → rethrown unchanged. A corrupt local DB is therefore never answered with a cloud-data reset. |
| `SQLITE_CONSTRAINT` (covers every extended `SQLITE_CONSTRAINT_*` variant — `_UNIQUE`, `_NOTNULL`, `_FOREIGNKEY`, etc. — since an extended code's low byte is always its primary code) | **Permanent only once *main* is ruled out** → `CloudDataIncompatibleException`. `MergeSql`'s `NOT EXISTS`/`EXISTS` guards already rule out every collision with *main*'s own rows (see above), and UNIQUE / NOT NULL are always enforced on main, so what remains is the cloud DB's own row set violating a constraint — a duplicate `url` inside the cloud DB, a NULL where the cloud's own (laxer) schema allowed one, etc. — or a **foreign-key violation already present in main** (data from before foreign keys were enforced, or a migration), which the merge's `PRAGMA foreign_keys=ON` would expose if a statement modified that row. Today a merge only ever writes a foreign-key column with a value guarded to exist in main, or NULL (the resolution triggers' `feeds.folder_id`, from `ks_feed_folder_resolved`), and deletes a parent only in the identity steps (a tag, folder or feed row moved onto its canonical id), after every child has moved off it, so this guards statements added later. A failure the driver reports, by its extended result code, as a UNIQUE, PRIMARY KEY or NOT NULL violation cannot come from main's existing state — those are enforced on every write — so it is classified at once, without the check or the re-run below, which could only reach the same verdict while holding the merge's write lock longer. Desktop and Apple read that code; Android's requery exposes none, so Android always takes the full path. (main can only already violate FOREIGN KEY constraints; adding CHECK constraints or triggers to the schema must revisit this. The existing triggers were checked against it: they append to the outbox, create a feed's raw folder row, or write a resolved folder that exists, none of which can fail on main's state.) Everything below runs on the merge's connection **inside the failed merge's still-open transaction**, so no other writer can change main in between (a re-subscribe supplying an orphaned article's missing parent, say). (1) `PRAGMA main.foreign_key_check` gives V0, what main already held — earlier statements ran under immediate FK checking, so they added nothing. An empty V0 rules main out → `CloudDataIncompatibleException`. (2) Otherwise it sets `PRAGMA defer_foreign_keys=ON` and re-runs the failed statement and every one after it (`MergeFailureClassifier.remainingStatements`) in the same transaction, so only a non-FK constraint fails immediately. Continuing from the failed statement reaches the same state as starting over — the statements before it already passed immediate FK checking, and a constraint failure undoes the failed statement's own changes — and it is the only option on Android, where requery turns any statement starting with `ROLLBACK` into a rollback of its whole transaction, so a `ROLLBACK TO` savepoint cannot be issued (the reasoning is in `MergeFailureClassifier.mainRuledOut`'s KDoc). A constraint failure in the re-run → a non-FK constraint from the cloud rows → `CloudDataIncompatibleException`. A clean re-run whose `foreign_key_check` (V1) holds a row V0 did not → the cloud rows brought in a new FK violation → `CloudDataIncompatibleException`. A clean re-run with nothing new in V1 → the failure came from a pre-existing local violation → rethrown unchanged. Anything else — another failure, a transaction SQLite had already ended, a check that fails — → rethrown unchanged. Either way the whole transaction is then rolled back; nothing is committed. A local orphan therefore never hides a constraint violation that comes from the cloud. A constraint failure from `migrateCloudIfOlder`, which touches only the cloud file, has main ruled out by construction and is classified. |
| `SQLITE_ERROR` (`no such table`, `no such column`) | **Ambiguous** — this is what a foreign/legacy cloud schema looks like, but also what a broken *local* schema (an unrelated app bug) looks like. Resolved by calling `validateSchema` against the downloaded cloud file: `false` → `CloudDataIncompatibleException`; `true` or `null` (undetermined) → rethrown unchanged, since neither confidently pins the failure on the cloud. |
| Anything else (`SQLITE_CANTOPEN`, `SQLITE_IOERR`, `SQLITE_FULL`, `SQLITE_BUSY`, `SQLITE_LOCKED`, `SQLITE_READONLY`, no `SQLiteException` found, …) | **Transient / app-side** — rethrown unchanged. |

Because classification lives entirely inside `DatabaseMerger.merge` (which only wraps `mergeUnclassified`, not anything the caller does afterward), it structurally cannot see `DeltaSync.mergeFolded`'s post-commit steps — `ftsManager.indexMissing()` and `driver.notifyListeners(...)`, both of which run *after* the merge has already committed. A failure there (e.g. a dropped local `articles_fts` table, itself `SQLITE_ERROR`) reaches `SyncRepository`'s own catch-all unclassified and is reported as `CloudStorageException`, never `CloudDataIncompatibleException` — the merge already succeeded, so offering a destructive cloud-data reset for it would be wrong.

How each `actual` knows the merge transaction is still open differs, since the obvious flags only record what was asked for, not a rollback SQLite performed by itself: desktop registers a rollback listener (`sqlite3_rollback_hook`, via sqlite-jdbc's `SQLiteCommitListener`) on the merge transaction, Apple asks `sqlite3_get_autocommit`, and Android opens a `SAVEPOINT` with the transaction and treats a successful `RELEASE` as proof that it is still inside it — once before the re-run (followed by a fresh `SAVEPOINT`, so nothing re-runs if the transaction has ended) and once after. A re-run starts only once the transaction is proven open, so no statement can ever run outside it and commit into main. The verdict is carried to the classification step for that exact failure only (`MainRuledOutVerdict`), and a failure of the check itself is attached as suppressed, never replacing the original.

`PRAGMA quick_check` on the downloaded cloud DB runs only on the failure path, to tell a corrupt cloud file from a corrupt local DB (see the table above). It is deliberately *not* run on every sync: it is O(DB size), and SQLite already surfaces a corrupt page as a distinct error code the moment the merge touches it, so a whole-file scan on every sync would buy nothing for the pages the merge doesn't visit. Nor could it catch a cloud DB with duplicate/NULL data that violates *this app's* constraints but not the cloud DB's own, since `quick_check` only verifies a DB's internal consistency against its own schema.

## Schema Version

Two versions are in play:

- **The local schema** (`PRAGMA user_version` of `keryx.db`, currently 5). Version 3 (`2.sqm`) adds the sync
  bookkeeping tables and triggers, moves `feeds`' fetch state into `feed_fetch_state`, rebuilds `tags` / `folders`
  (adding their per-field stamps and dropping `UNIQUE(name)`, with the children evacuated and restored around the
  swap and foreign keys left on), adds `articles.body_updated_at` (all initialized from `updated_at`), and registers every article whose `search_text` still equals its raw
  `content`/`summary` (rows written before HTML stripping) in `ks_search_pending`. Version 4 (`3.sqm`) names article
  bodies (`articles.body_kind`, `body_hash`, `held_body_hash`; filled in batches before the next sync, not by the migration)
  and adds `ks_body_location` and `ks_search_title_only`. Version 5 (`4.sqm`) adds `articles.deleted_cached_at`.
- **The transport schema** (`user_version` of each delta, base and segment, currently 5; a body file has a version of its own, currently 4, which
  changes only when its own schema does). A delta, base or segment older than this build is migrated up with
  `TransportSchema`'s migrations before use; a newer one raises `SchemaVersionException`, which stops the sync
  without advancing any cursor, so nothing is skipped once the app is updated. In a generation this device has left
  it does not stop the sync: the trailing receive leaves that file unseen, receives the rest, and the sync completes
  while asking the user to update the app — every sync does, while that file is there, also when the listing omits it
  ("Receiving afterwards" under "Never pointed at again"). A body file is never migrated and never stops a sync: one of an older version is
  rejected as corrupt, one of a newer version is passed over, and the articles wanting its bodies wait for them ("Bodies").

Adding a `.sqm` must update, together, the transport schema (DDL, expectations, migration), `MergeSchema`, and the
column lists the capture triggers compare; a test fails when they disagree. Unknown columns are never ignored: an
older device re-sending a row without them would overwrite the newer columns with NULL. Likewise, a transport file carrying a column its version does not define is rejected as corrupt (check 5 of
"Validating Cloud Files"), never merged or folded with the column dropped.

`DatabaseMerger.validateSchema` / the transport validation return a **nullable** verdict: `null` when no expectation
is registered for a version or the inspection itself fails. `null` is never treated as "incompatible" — it must not
offer a destructive reset for what is really a forgotten registration — and is reported as a transient failure.
`SyncMergerTest.validateSchemaReturnsTrueForValidKeryxDb` and its transport counterpart pin the current versions.

## FTS5 Handling

**Never DROP `articles_fts` on the live DB.** The index never leaves the device: transport files are built from the
synced tables only.

Index maintenance is two-tier:

- **Hot path (after feed refresh / sync merge)**: `FtsManager.indexMissing()` incrementally indexes only unindexed new articles (O(new rows), does not wipe index). Full rebuild (`'rebuild'`) is O(total indexed text) and heavy, and could reject running searches, so it is not used on hot paths. Indexes of existing articles with updated body text remain stale until the next rebuild (acceptable; they still match old tokens so searches do not regress to zero results). The rows are indexed in transactions of at most 500 rows and 1 MiB of text (an article with more goes alone), 120 ms apart: a first sync can bring tens of thousands, which take minutes to index, and other writers and searches give up after `busy_timeout`. The pause is longer than SQLite's busy handler ever waits between two tries, so that a waiting connection gets one in. Each batch checks again which of its rows still need indexing and reads their current text, so an edit in between is indexed as it is by then, and an interruption leaves whole batches done and the rest to the next call.
- **`search_text` after a merge.** `search_text` is not synced. The merge registers every article whose body it
  filled in or changed in `ks_search_pending` (in the merge transaction), and a newly inserted article starts with
  `search_text = ''`. `indexMissing()` itself recomputes `search_text` first — under its writer mutex, before it
  indexes anything — so every caller (after a merge, a feed refresh, a subscription or an import, and at startup)
  catches up. It goes through `ks_search_pending` once, in rowid order, in batches: a batch is read outside any
  transaction, converted with `HtmlText.toPlainText`, then written in one transaction whose statements are all
  writes, each row's update conditional on its `content` and `summary` still being what was read, and the row
  removed from `ks_search_pending` only when that update matched. A body another writer changed in between stays
  pending for the next call, so text computed from an older body is never stored. A row whose conversion throws gets
  `''` (and a log entry) rather than blocking the rest; a body column too long to read in one cursor row (Android's
  `CursorWindow`) is read in chunks. The pending table is committed state, so an interrupted pass resumes at the next
  `indexMissing()`. `indexMissing()` skips rows still in `ks_search_pending`, so a new article is indexed with its
  computed text, never with `''`. An
  article that was already indexed keeps its old tokens until the daily rebuild — the same accepted staleness as a
  body changed by a refresh.
- **An article merged without its body's text.** A row can reach a device before its text does (bodies are fetched after the
  send, a hidden article's not at all), and the merge then inserts it with no `content` or `summary`. The merge records such an
  article in `ks_search_awaiting_body` (in the merge transaction, before the articles statement, matched by id), and
  `indexMissing()` skips it while it has no text. Once it has — from a body file, a later merge or this device's own refresh, all of which register it in
  `ks_search_pending` — `indexMissing()` drops its record and indexes it like any new row. An article that never gets one is
  indexed by its title at the next daily rebuild, which clears the table, and that title is kept in
  `ks_search_title_only`. If the text arrives later still, `indexMissing()` takes the row out of the index with exactly
  the title that went in (what an external-content `'delete'` needs) and indexes it anew, in one transaction.
- **Articles a feed merge re-keys.** The feed identity step ("Identities of feeds and articles") keeps the index
  valid without touching it. An article that takes its canonical id keeps its rowid (the id is updated in place), and
  `articles_fts` keys on the rowid, so its index entry stays its own. Of several rows of one article, the one with the
  largest rowid survives and the others are deleted, so a deleted rowid is never the table's largest and is never
  handed out again: the deleted rows' leftover index entries are never matched to another article (the search joins
  `articles` by rowid) and the daily rebuild drops them. A survivor whose body the fold changed is registered in
  `ks_search_pending`, the deleted rows' rowids leave it, and `ks_search_awaiting_body` follows the moved ids.
- **Healing full rebuild (`rebuildIndex()` = `'rebuild'`)**:
  Executed only in the daily idle pass (`domain/StartupMaintenanceTasks.kt`'s `maybeRebuildFtsIndex`, shared by
  desktop and Android, gated by `local_settings.lastFtsRebuiltAt` 24h gate + `ActivityCenter` idle — no sync, no feed
  refresh, and no refresh-then-sync cycle (`refreshCycleRunning`, which also covers the gap between a cycle's refresh
  and its sync) in flight). Rebuilds stale
  existing rows (body text updated since incremental indexing). `'rebuild'` indexes every article's current
  `search_text`, so `rebuildIndex()` first recomputes the rows in `ks_search_pending`, as `indexMissing()` does —
  otherwise an article left pending with `''` would be indexed with it, and `indexMissing()` would then recompute it
  but skip it as already indexed. A row still pending after that (its body changed meanwhile) is taken back out of the
  index (an external-content `'delete'`) in the same transaction as `'rebuild'`, where its values are exactly what
  `'rebuild'` just indexed, and the next `indexMissing()` recomputes and indexes it. `ks_search_awaiting_body` is
  cleared in the same transaction, since `'rebuild'` has just indexed those articles too. The transaction is atomic and
  starts with a write (readers see only before or after), and searches wait on `busy_timeout`, so running searches
  do not regress to zero results either — as long as the rebuild releases its write lock within `busy_timeout`. The
  database runs in rollback-journal mode, so a search that waits longer fails with `SQLITE_BUSY`, and
  `ArticleRepository.search` then returns no results (its documented best-effort fallback, see
  [error-design.md](error-design.md)).

The two index writers are **mutually exclusive**: `FtsManager` serializes `indexMissing()` and
`rebuildIndex()` behind an internal mutex (both are therefore `suspend`). The daily pass's idle gate is a
lock-free `ActivityCenter` check, so a refresh starting just after it passes would otherwise overlap the
rebuild — always wasted work (a rebuild subsumes an incremental insert), and on a corpus whose rebuild
outlasts `busy_timeout`, a raw `SQLiteException` no caller catches. Searches are deliberately **not**
serialized: they still rely on the rebuild being one atomic transaction plus the `busy_timeout` wait, which holds
only while the rebuild finishes within `busy_timeout` (see above).

On desktop startup, `main.kt` creates the table (`FtsManager.createTable()`) before the window opens, which must not
open on an absent index, and indexes the rows missing from it in the background (`backfillSearchIndex()`): with the pauses
between its transactions, many of them can take a minute. Android instead calls the cheaper `ensureIndexedIfTableAbsent()`
on every process start (see "On startup" in [db-schema.md](db-schema.md)'s `articles_fts` section for why). The
Apple SDK creates the table in `KeryxSdk.start` (best effort) and backfills it from `prepareSearchIndex()`.

## Cloud Authentication (OAuth PKCE + Offline Access)

OAuth 2.0 authorization-code-with-PKCE orchestration (PKCE generation, authorization URL building, opening that URL, state verification, code exchange) is consolidated in `OAuthConnectFlow` (`commonMain`, shared by every platform including the Apple app). Provider differences are only in **redirect reception method (`OAuthRedirectTransport`) and endpoints/scopes (`CloudAuthManager` implementation)**, so `DropboxAuthManager` / `GoogleDriveAuthManager` / `OneDriveAuthManager` implement `CloudAuthManager`. All request offline access (Dropbox: `token_access_type=offline`, Google: `access_type=offline` + `prompt=consent`, OneDrive: `offline_access` scope) to **obtain and save refresh tokens**. Opening the authorize URL itself goes through an injected `domain/AuthorizationLauncher` (default: `DefaultAuthorizationLauncher`, which opens the system browser) — see "OAuth authorization on Apple" below for how the Apple app supplies its own.

**The one exception is Google Drive on Android, which does not go through this flow at all** — no `OAuthConnectFlow`, no `OAuthRedirectTransport`, and no refresh token. Play services' `AuthorizationClient` runs the whole consent interaction and hands the app a short-lived access token directly, re-issuing one on demand instead. Everything in this section up to "Token Storage" therefore describes the three OAuth providers on desktop and the Apple app plus Android's Dropbox and OneDrive (Nextcloud has a sign-in of its own, "Nextcloud (Login Flow v2)"); see "Google Drive on Android" below for the remaining case.

Redirect reception method is chosen per provider (see the `.claude/rules/cloud-oauth-transport.md` design rule — prefer the custom URI scheme when both work):

- **Dropbox / OneDrive — Custom URI scheme** (`CustomUriRedirectTransport`):
  - **Mechanism.** Redirect URI is `keryx://oauth2/callback`, shared by both providers and
    disambiguated by `state`. On desktop/Android the authorization URL is opened in the default
    browser, and the OS delivers the URL to the running instance (desktop's `LaunchArgDispatcher`
    parses it via `parseOAuthUri` and feeds a shared `MutableSharedFlow<OAuthCallbackParams>`); the Apple app
    instead uses an `ASWebAuthenticationSession` — see "OAuth authorization on Apple" below.
  - **OneDrive specifics.** Uses the Microsoft Identity platform (`consumers` tenant) and Microsoft
    Graph; it is a **PKCE public client with no client secret** (unlike Google), and stores the sync
    DB in the hidden app folder (`/me/drive/special/approot`, scope `Files.ReadWrite.AppFolder`).
  - **Why OneDrive is personal-accounts-only.** The tenant segment must stay `consumers` rather than
    `common`: the app registration is a "Personal Microsoft accounts only" one (signInAudience =
    Consumer), which Microsoft rejects on `/common` ("the application must not be configured with
    'Consumer' as the user audience") — and only *after* the user submits their address, so it
    surfaces as a generic authentication failure. Widening the registration to work/school accounts
    is not an option either, because `Files.ReadWrite.AppFolder` is a personal-account-only Graph
    permission: an organizational account would force a far broader scope such as
    `Files.ReadWrite(.All)` over the user's entire drive, against the privacy stance in
    `external-spec.md`.
  - **Revocation and concurrency.** Microsoft has no standard token-revocation endpoint, so
    `OneDriveAuthManager.revoke` is a no-op and disconnect just clears the stored tokens. Optimistic
    concurrency uses the DriveItem `eTag` as the `rev`, sent back via `If-Match` (412 → conflict); how
    Graph answers an `If-Match` upload to an item that has been removed is undocumented — see "OneDrive: a
    revision-checked upload to a removed file is undocumented" in [known-issues.md](known-issues.md);
    `create` uses `@microsoft.graph.conflictBehavior=fail` (409 → conflict).
- **Google Drive (desktop only) — Loopback** (`LoopbackRedirectTransport`): Android does not use this flow at all — see "Google Drive on Android" below. Google's "Desktop app" client does not allow arbitrary custom schemes; only `http://127.0.0.1:<port>` loopback is accepted. A temporary HTTP server (`com.sun.net.httpserver`; `jdk.httpserver` module is bundled) is started to receive the redirect and stopped after reception. No OS scheme registration is required (`keryx://` registration remains for Dropbox / OneDrive). **Unlike Dropbox, the client secret (`GOOGLE_DRIVE_CLIENT_SECRET`) is also sent for both token exchange and refresh** — despite using PKCE, Google's "Desktop app" OAuth client is not treated as a full public client like iOS/Android, and Google's token endpoint rejects token exchange / refresh without `client_secret` with `invalid_request: client_secret is missing` (regardless of PKCE). Scope is `drive.appdata` only (app-specific hidden folder in the user's Drive). During development, set the OAuth consent screen to "Testing" and register test users.

How the scheme is registered with the OS differs per platform. The Compose macOS build (internal verification only) declares it in Info.plist (`CFBundleURLTypes`) at packaging time; the shipped SwiftUI app registers no scheme (see "Google Drive on Apple" below). Windows and Linux register it at startup, from `registerFileAssociations()`: the Windows path writes `HKEY_CURRENT_USER\Software\Classes\keryx` (the per-user hive, so no admin elevation is needed), the Linux path writes a user-level `.desktop` entry (`$XDG_DATA_HOME/applications/keryx-url-handler.desktop`, default `~/.local/share/applications/keryx-url-handler.desktop`) and a `$XDG_CONFIG_HOME/mimeapps.list` (default `~/.config/mimeapps.list`) association via `LinuxUriSchemeRegistrar`. The Linux entry's `Exec` line must end in `%u` — without it the desktop-entry spec does not hand the URI to the process, and the browser cannot resolve the scheme at all (an "unknown protocol" error). On both platforms the OS then launches the app with the URL as a command-line argument, which `main.kt` forwards to the running instance via single-instance.

**Android** registers the same `keryx://oauth2/callback` scheme declaratively:

- **Registration.** Via an `intent-filter` (`VIEW`/`DEFAULT`/`BROWSABLE`, `scheme="keryx"`
  `host="oauth2"`) on `MainActivity` in `AndroidManifest.xml` — no runtime registration step,
  unlike Windows/Linux.
- **Dispatch.** `MainActivity.onCreate`/`onNewIntent` forward the redirect's data URI to
  `dispatchOAuthCallbackIfPresent`, which classifies it via the same `classifyLaunchArg`
  (commonMain) / `parseOAuthUri` (commonMain) code desktop's `main.kt` uses, then emits into the
  same-shaped `MutableSharedFlow<OAuthCallbackParams>` (a separate instance registered in Android's
  own `platformModule`).
- **Configuration changes.** `launchMode="singleTask"` means an already-running instance receives
  the redirect through `onNewIntent` rather than a fresh `onCreate`; the Activity clears the
  intent's data after a successful dispatch so a later configuration-change recreation (which
  replays the same `Intent` into `onCreate`) doesn't resubmit it.
- **Why this is still secure without exclusive scheme ownership.** Unlike desktop, a custom URI
  scheme's `intent-filter` is not something Android lets an app claim exclusively — another app
  could in principle declare the same scheme — so PKCE (already required for every provider here)
  is what actually protects the code exchange: a redirect intercepted by a different app is useless
  without the matching `code_verifier`.

> [!NOTE]
> **Custom-URI providers on every desktop OS**: `./gradlew :composeApp:run` cannot complete Dropbox / OneDrive linking. On macOS (the Compose build, internal verification only), LaunchServices routes `keryx://` to the packaged `Keryx.app`, so the `gradlew run` instance never receives the redirect. On Windows and Linux, the startup registration deliberately no-ops unless the process is a packaged launcher (`packagedLauncherPath()`), because registering the JDK's own `java` binary as the `keryx://` handler would outlive the Gradle run. To test/perform linking, build the app with `./gradlew :composeApp:createDistributable` and launch it (see [setup.md](setup.md) for details). Google Drive uses loopback reception, so this restriction does not apply and `gradlew run` can complete linking. Android has no such restriction either way — the manifest-declared `intent-filter` works the same whether the APK was built via `installGithubDebug` or a release pipeline.

### Google Drive on Android (Play services `AuthorizationClient`)

Android reaches Google Drive through a different mechanism than every other provider-platform pair
here: Play services' `AuthorizationClient`, not a browser redirect. `:androidGms`'s
`data/cloud/PlayServicesGoogleDriveAuth.kt` holds the whole of it, and that module exists in the
`github` and `play` flavors only — the `fdroid` flavor contains no Play services and never offers
Google Drive.

- **Why the desktop configuration cannot be reused.** Google's OAuth policy deprecates *both*
  redirect styles for its Android client type — the custom URI scheme (cited reason: app
  impersonation risk) and, separately, the loopback redirect. That leaves no redirect-based flow to
  run, so desktop's "Desktop app" client (loopback + `client_secret`) has no Android equivalent.
  This is a Google-specific policy decision, not a general Android restriction: Dropbox's and
  OneDrive's custom-URI redirects work identically on Android.
- **What `AuthorizationClient` gives instead.** `authorize()` with the `drive.appdata` scope returns
  a short-lived (one hour) access token directly on the device. The first call shows the consent
  screen via a `PendingIntent`; every later call answers **without user interaction** for as long as
  the grant stands. Play services owns the grant, so there is **no refresh token, no `client_secret`
  and no backend server** — a backend is only required for the *offline* variant
  (`AuthorizationResult.getServerAuthCode()`), which is deliberately not used here.
- **No client id in the build.** The Android OAuth client is matched by package name + signing
  certificate SHA-1, registered in the Cloud Console (see [build.md](build.md)); nothing is read
  from `BuildConfig`. A build signed with an unregistered key therefore fails at `authorize()` time
  rather than at build time. With no client id to check, `PlayServicesGoogleDriveBackend` reports
  `CloudSession.Provider.isConfigured` as `true` — whether Google Drive is offered at all is the
  device gate below.
- **Gated on the device, not on the distribution channel.** `CloudStorageAvailability.googleDriveAvailable`
  asks the registered `AndroidGoogleDriveBackend` (`:androidGms`'s implementation answers
  `GoogleApiAvailability.isGooglePlayServicesAvailable(...) == SUCCESS`), evaluated once per
  process, and `platformModule` registers the provider only when that holds. With no backend
  registered at all — the `fdroid` flavor — the answer is simply "unavailable". A de-Googled ROM
  (GrapheneOS, LineageOS without GApps) simply never sees Google Drive offered; Dropbox, OneDrive
  and local-only are unaffected. Deliberately **not** keyed on the `github`/`play` product flavor —
  a play-flavored APK can be sideloaded and a github-flavored one runs fine where Play services
  exists, the same reasoning `AndroidUpdateInstaller` applies to `REQUEST_INSTALL_PACKAGES`.
- **Token lifecycle inside `CloudSession`.** Because there is no refresh token, the ordinary
  stored-token path (`CloudSession.CredentialLifecycle.OAuth`) would fall through to its "expired with
  no refresh token" branch and hand out a token that is already dead. The provider's
  `CloudSession.CredentialLifecycle.PlatformOwned` lifecycle replaces the token supply for exactly
  this case: each cloud request asks Play services again
  (through `PlayServicesAuthorization.accessToken`, which never shows the consent screen, since a request — least of all the `WorkManager` background
  sync — must never open a consent screen on its own). The connect's token is still written to
  `KeystoreTokenStorage`, but only so `connectedType()` reports the account as connected after a
  restart — and Play services is asked only while that record is there and can be read, so a failed
  read is reported as a `CloudStorageException` like any other provider's rather than letting the
  request through on Play services' grant alone; its `expiresAtMillis` is `null` because Play services does not report an expiry and
  guessing one would be worse than admitting it is unknown.
- **Re-consent.** When the user withdraws the grant in their Google account, sync starts failing
  with `CloudAuthException`, which the existing sync error path records in the notification center
  with a `ShowSettingsTab("cloud_sync")` action — the same treatment an expired Dropbox refresh
  token gets. Recovering from it needs more than pressing connect again, because a withdrawn grant
  leaves the stored tokens untouched: `connectedType()` still reports the account as connected, so
  the row has no connect button in the first place. What repairs it is a disconnect followed by a
  connect, which drops Play services' cached token and asks for consent again (see below).
  `CloudSyncTab` offers exactly that as one action: while `SyncRepository.lastSyncAuthFailed` holds,
  the connected row's first action becomes **reconnect** (`SettingsViewModel.reconnect`, a teardown
  plus a fresh connect to the same provider) in place of *reset sync data*. The two swap rather than
  sitting side by side — a third button would change the row's child count with state and overrun
  the width desktop's labelled buttons share with the provider name — and they are mutually
  exclusive anyway: a reset needs a working authorization of its own, so it is precisely the wrong
  recovery to offer while authorization is what broke. *Disconnect* stays beside it either way, so
  leaving is never gated on repairing first.

  `PlayServicesConnectFlow` drops the cached token and asks again (`freshAccessToken`) for the same reason,
  covering the cases where the app is *not* connected but Play services' cache has outlived the
  grant anyway — a `clearToken` that failed during an earlier disconnect, a reinstall, or app data
  cleared while the Play services cache survived. Without it, connecting in that state silently
  succeeds with a dead token. It costs one extra Play services round trip on an explicit user
  action and changes nothing when the grant is healthy: a fresh token is minted and no consent
  screen appears. A connect only accepts a token the user has just consented to, or one issued after the
  cached one was dropped; when the cached token cannot be dropped, the connect fails and the user tries again.
- **Disconnect.** `PlayServicesGrantRevoker.revoke` does not use the stored access token (an
  hour old by then, so Google's revoke endpoint would reject it), so `CloudSession.disconnect` calls it
  even when the token store cannot be read; skipping it would leave the grant in place. It fetches a fresh one without user
  interaction, and POSTs it to `GOOGLE_REVOKE_ENDPOINT` — the same endpoint desktop uses. If even
  that is unavailable it reports success rather than opening a consent screen in the middle of a
  disconnect; `CloudSession.disconnect` clears the local tokens either way. A Play services task that
  ends cancelled counts as a failure of that call, never as a cancellation of the disconnect (or of a
  sync), which would stop it before the provider is deselected.
  **It then calls `AuthorizationClient.clearToken` on that same token, best-effort.** The revoke
  above travels over plain HTTPS, outside Play services, so Play services never learns the authorization it caches has died; it keeps answering `authorize()` from
  that cache, successfully and with `hasResolution()` clear. A failure here does not leave the next connect
  with that dead token: the connect drops the cached token itself before it accepts one (see **Re-consent**
  above), and fails, for the user to try again, when it cannot.
  `AuthorizationClient.revokeAccess`
  looks like it should replace the HTTPS revoke outright, but it requires an `Account` this flow
  does not otherwise track and fails inside Play services without one
  (`NullPointerException: ... Account.name on a null object reference`).
- **The consent screen needs an Activity.** `AuthorizationClient` answers with a `PendingIntent`
  that only an Activity can start for a result, so `platform/AndroidAuthorizationHost.kt` bridges
  `MainActivity`'s `StartIntentSenderForResult` launcher to the connect flow — the same shape, and
  for the same reason, as `AndroidFilePickerHost`. With no Activity attached the launch resolves to
  `null`, which is the correct background outcome.

`appDataFolder` is scoped **per Cloud project, not per OAuth client**, so adding an Android client
alongside the existing desktop one leaves both devices reading and writing the same hidden folder. To
re-check it, list `appDataFolder` from a second OAuth client in the same project: the file another
client created there is visible. Without that property, desktop and Android would silently sync to
separate files.

### Google Drive on Apple (secretless "iOS"-type OAuth client)

The Apple app (`:shared`'s appleMain, covering macOS and iOS) goes through the ordinary
`OAuthConnectFlow` + `CustomUriRedirectTransport` path — unlike Android, it does not need Play
services or any device-side authorization API — but with its own OAuth client rather than
desktop's.

- **Why desktop's client cannot be reused.** Desktop's "Desktop app" client requires a loopback
  redirect and a `client_secret` (see "Google Drive (desktop only) — Loopback" above); shipping that
  secret inside a native app binary would let it be extracted from the binary itself. Google's
  policy answer for a native Apple app is the **"iOS" application type**: it takes no secret at all
  ("iOS" also covers a native macOS app — see [build.md](build.md)), and Google's token endpoint
  accepts a `client_secret`-less token exchange/refresh for this client type, unlike "Desktop app"
  clients (which reject it with `invalid_request: client_secret is missing` even with PKCE — see
  above). `GoogleDriveAuthManager.clientSecret` is nullable for exactly this: desktop passes its
  secret, the Apple app passes `null` and the parameter is omitted from the request entirely.
- **Redirect URI.** An "iOS"-type client's only valid redirect is its own reversed-client-id custom
  scheme, not the shared `keryx://oauth2/callback` Dropbox/OneDrive use:
  `NNNN-xxxx.apps.googleusercontent.com` → `com.googleusercontent.apps.NNNN-xxxx:/oauth2redirect`.
  `googleIosClientRedirectUri(clientId)` (`data/cloud/GoogleDriveAuthManager.kt`) is the pure
  function that derives it, and `ApplePlatformModule.kt`'s `appleGoogleDriveProvider` passes the
  result as `CustomUriRedirectTransport`'s `redirectUri`, reusing the same shared
  `MutableSharedFlow<OAuthCallbackParams>` `cloudSessionSingles` already wires up for Dropbox/
  OneDrive — the flow is disambiguated by `state` regardless of which scheme delivered the redirect.
  The Swift app never registers this scheme (or `keryx://`) in its Info.plist: it opens an
  `ASWebAuthenticationSession` instead of the OS routing a custom-scheme redirect, so the session's
  own `callbackURLScheme` parameter is all that's needed — see "AuthorizationLauncher" below.
- **Separate client, same Cloud project.** The Apple client is a distinct OAuth client from
  desktop's, exactly like the Android case above, but obtained by hand in the Cloud Console rather
  than matched by package signature — Google's "iOS" client type has no signature-matching
  equivalent to Android's SHA-1 check, so the client id *is* read from a build-time constant
  (`AppleBuildConfig.GOOGLE_DRIVE_CLIENT_ID`, generated the same way as `DesktopBuildConfig`'s, into
  `appleMain` only — see [build.md](build.md)). It must live in the same Cloud project as the
  desktop/Android clients, for the same `appDataFolder`-is-per-project reason documented above; a
  separate project would leave the Apple app reading and writing a different hidden folder than
  every other device.
- **Availability gate.** `CloudStorageAvailability.apple.kt`'s `googleDriveAvailable` is
  `AppleBuildConfig.GOOGLE_DRIVE_CLIENT_ID.isNotEmpty()` — the same "empty id hides the option"
  convention as every other provider/platform pair, so a build with no Apple client configured
  simply doesn't offer Google Drive, the same way an unconfigured Dropbox key hides Dropbox.
- **Tokens and refresh.** Unlike Android's Play-services path, the Apple app owns a real refresh
  token, stored through `KeychainTokenStorage` like Dropbox/OneDrive — its lifecycle is the ordinary
  `CloudSession.CredentialLifecycle.OAuth`, not the Play-services-style `PlatformOwned` one.

### OAuth authorization on Apple (`ASWebAuthenticationSession`)

Every OAuth provider on the Apple app runs the same `OAuthConnectFlow` + `OAuthRedirectTransport` pairing
as desktop (custom URI scheme for all three: Dropbox/OneDrive on `keryx://`, Google Drive on its
own reversed-client-id scheme). What differs is **how the authorize URL gets opened and how the
redirect comes back** — the Apple app never registers a custom URI scheme with the OS and never
opens a browser directly:

- `OAuthConnectFlow` opens the authorize URL through an injected `domain/AuthorizationLauncher`
  (`fun interface { fun launch(authorizeUrl: String, redirectUri: String) }`) rather than calling
  `platform/BrowserOpener` itself. `domain/DefaultAuthorizationLauncher` — the default on every
  platform — opens it in the system browser.
- `KeryxSdk.start`'s `openAuthorization: ((url: String, callbackScheme: String) -> Unit)?` parameter
  lets Swift supply its own launcher. When set, `KeryxSdk` wraps it into an `AuthorizationLauncher`
  that derives `callbackScheme` from the connect flow's own `redirectUri` via `domain/schemeOf`
  (everything before the first `:`) and hands both to the closure. The Swift app opens an
  `ASWebAuthenticationSession(url:callbackURLScheme:)` with them — no Info.plist `CFBundleURLTypes`
  entry is needed for any provider, since the session receives the callback URL directly rather
  than the OS routing it through a registered scheme.
- The session's completion handler passes its callback URL to `KeryxSdk.handleOAuthRedirect(url)`,
  exactly like an OS-routed `keryx://` redirect would be on desktop/Android — `OAuthConnectFlow`
  itself cannot tell the two apart, since both arrive through the same
  `MutableSharedFlow<OAuthCallbackParams>` disambiguated by `state`.
- If the user cancels the session, Swift cancels the connect flow's own coroutine (its `Task`);
  `OAuthConnectFlow` has no separate cancel path of its own to call.

### Nextcloud (Login Flow v2)

Nextcloud is not reached through OAuth and has no app-only folder; everything about it lives in
`data/cloud/nextcloud/`.

- **The server.** The user enters the server's address in a dialog
  (`presentation/settings/NextcloudServerController`, shared by both UIs and every connect route:
  setup, connect, switch, reconnect). `normalizeNextcloudUrl` adds `https://` to an address with no
  scheme, rejects any other scheme (`http://` included) and any address carrying credentials, a query
  or a fragment, and cuts a URL pasted from the browser back to the server's base (`…/index.php/…`,
  `/login`, trailing slashes). `NextcloudServerProbe` then requires `GET {base}/status.php` to answer
  200 with `installed: true`, without following redirects — a 3xx counts as "no Nextcloud here". Each
  failure has its own `ErrorKind` (HTTPS required / not found / unreachable), carried by
  `NextcloudServerException`. Only certificates the OS trusts are accepted. A reconnect starts the
  dialog from the stored server (`CloudSyncController.reconnectServerUrl`, read before the reconnect
  clears the credentials). Choosing Nextcloud while another provider is connected asks for the server
  only after the switch is confirmed, and cancelling the dialog leaves the current connection alone.
- **Sign-in (`NextcloudLoginFlow`).** `POST {base}/index.php/login/v2` returns a sign-in page and a
  poll token/endpoint. The page opens through a `domain/LoginPageLauncher` — the system browser on
  desktop and Android (`BrowserLoginPageLauncher`), an `ASWebAuthenticationSession` with no callback
  scheme on Apple (`KeryxSdk.start`'s `openLoginPage` / `closeLoginPage`). The flow then posts the
  token to the poll endpoint every second (`NEXTCLOUD_LOGIN_POLL_INTERVAL_MS`): 404 until the user has
  granted access, then 200 once with `server`, `loginName` and `appPassword`. The server forgets the
  request after 20 minutes (`NEXTCLOUD_LOGIN_TIMEOUT_MS`); a failed poll in between is simply retried.
  `loginName` need not be the account's user id, which the WebDAV paths need, so the id is read from
  OCS `GET /ocs/v1.php/cloud/user` (`ocs.data.id`). The base, the sign-in page, the poll endpoint and
  the granted `server` must all be HTTPS; an app password the flow cannot finish with (no user id) is
  revoked again. However the flow ends, `LoginPageLauncher.close()` runs once the page was opened:
  Apple cancels the session, desktop brings its window back to the front (a browser tab cannot be
  closed from outside), Android starts its own launch intent with `CLEAR_TOP` so its `singleTask`
  task returns over the Custom Tab. While the sign-in is pending, both UIs say it is waiting for the
  browser, since it can take up to the full 20 minutes. The User-Agent names the device to the server
  (`Keryx (Android)`, …), which becomes the app password's name in the account's "Devices & sessions".
- **Storage (`NextcloudStorage`).** The sync files live in `/Keryx/` under the user's own files
  (`{server}/remote.php/dav/files/{userId}/Keryx/keryx-sync.json`, …); every request carries the app
  password as HTTP Basic credentials and is refused unless the stored server URL is HTTPS. Redirects
  are not followed. `metadata` is a Depth-0 `PROPFIND` for `getetag` (matched by local name, whatever
  the namespace prefix; 404 → absent), `download` a `GET` whose `ETag` is the revision, `upload` a
  `PUT` with the expected revision passed through verbatim as `If-Match`, and `list` a Depth-1 `PROPFIND` for
  `getetag`, `getcontentlength` and `getlastmodified`. The last, against the response's `Date` header, tells a file's age by the
  server's clock ("The cloud storage's clock"). The listing reads each resource's own status in the multistatus: a failed status
  for `/Keryx` itself or for a file Keryx writes (`isKeryxSyncFileName`: `ks-…`, the pointer, the stub, an archive)
  matching the prefix is a storage error (rather than an empty listing), a failed status — or a missing ETag or size —
  for any other member is ignored (it is one of the user's own files, which the sync's whole-folder listing matches
  too), and properties are taken only from a
  successful `propstat`.
- **Revisions.** The revision is the file's ETag, which Nextcloud compares byte for byte, quotes
  included. An `If-Match` that does not match (or names a file that is not there) answers 412 — with no expected
  revision the `PUT` sends no `If-Match` at all and writes unconditionally —, a `SyncConflictException`. A concurrent
  write holding the file's lock answers 423, which wrote nothing: a plain storage error, not a conflict, so the sync
  fails and the next one tries again. The written revision is read from the write's
  own `OC-ETag` / `ETag` header (`headerRevOrConflictOr` in `CloudStorage.kt`), never from a follow-up
  request.
- **Create without overwriting.** Nextcloud does not apply `If-None-Match: *` atomically, so it cannot
  guard the first upload. `create` instead makes sure `/Keryx` exists (`MKCOL`; 405 means it already
  does), uploads to a temporary `/Keryx/.upload-<uuid>.tmp`, then `MOVE`s it onto the real name with
  `Overwrite: F` — an existing destination answers 412 (a conflict) instead of being overwritten, and
  the window in which two devices can both believe they are creating the file shrinks from the whole
  upload to the move itself. A 423 from any step — the `MKCOL`, the temporary upload or the move (another write
  holding a lock on `/Keryx` or that path) — created nothing, so it is a storage error, never a conflict: taken as one,
  it would read as "the file is already there". The sync fails, the notification center shows it like any other
  storage error, and the next sync tries again. The temporary file is deleted again whenever the move does not happen. One
  whose delete also fails stays in `/Keryx`; its name never matches the sync file pattern, so the listing
  ignores it. It is not cleaned up later, which is accepted.
- **Rename.** `MOVE` with `Overwrite: F`, the source's revision as `If-Match` and a full-URL `Destination`: a missing source (404) counts
  as done. After a 412 — an occupied destination, or a source that changed — the source is looked up again: gone, the rename is done;
  still there, it is a conflict (`SyncConflictException`), which the migration's archiving answers with another name.
- **Revocation.** The app password does not expire, so the provider's lifecycle is `Static`;
  disconnecting calls `DELETE /ocs/v2.php/core/apppassword` (with `OCS-APIREQUEST: true`), and the
  local credentials are cleared whether or not that succeeds. When the stored app password cannot be
  read there is nothing to authenticate that call with, so it is not made; the entry then stays in the
  server's Devices & sessions until the user removes it there.
- **Scope.** The app password reaches the whole account, not just `/Keryx` — Nextcloud has no
  app-folder scope like the other providers'. The connect dialog and `PRIVACY.md` say so, along with
  how to revoke it and, on Nextcloud 36 or later, how to limit it to file access.
- **Side effects on the server.** Every upload adds a version (the files_versions app) and an Activity
  entry; a desktop Nextcloud client that syncs the user's files also downloads `/Keryx` unless it is
  excluded there. `PRIVACY.md` and the README carry the user-facing guidance.
- **Local network on Apple.** Reaching a server on the local network shows iOS's (and macOS 15's)
  local-network permission prompt, whose text is `NSLocalNetworkUsageDescription`, localized through
  `InfoPlist.xcstrings` (see "String Catalog for the Apple app" in [build.md](build.md)).

### Token Storage

**Per-provider separate `TokenStorage` instances** are constructed in DI (`platformModule`) (do not share a single instance across providers; each is built for one provider's account and fallback file, and `SecurityCliTokenStorage` caches its result per instance as well). Keychain account name and fallback file name are derived from `CloudStorageType.id` (`"dropbox"`, `"google_drive"`, `"onedrive"`, `"nextcloud"`).

**Stored format.** Every store holds the provider's `CloudCredentials` (`data/cloud/CloudCredentials.kt`) as JSON through `CloudCredentialsSerializer`, which picks the shape from the keys (an `appPassword` key means `AppPasswordCredentials`, anything else `OAuthTokens`) and writes no class discriminator. `OAuthTokens` is therefore stored exactly as it was before `CloudCredentials` existed, and tokens saved by an older build keep loading. Do not switch to the default sealed-class serializer: it requires a `"type"` key, so every stored token would fail to decode and the user would silently find the provider disconnected.

**Credential lifecycles.** Each `CloudSession.Provider` says how its stored credentials stay valid and are revoked through a `CloudSession.CredentialLifecycle`. `OAuth` (Dropbox, OneDrive, and Google Drive on desktop and Apple) renews an expired access token with the stored refresh token, saves the renewed tokens, and revokes the access token on disconnect. `PlatformOwned` (Google Drive on Android) asks the platform for a fresh access token on every request (once the stored credentials have been read), never refreshes or saves anything, and on disconnect asks the platform to end its own grant without using the stored credentials, so it tries even when they cannot be read; this is best-effort, since the platform may have no token to revoke or the revoke may fail — see "Google Drive on Android". `Static` (Nextcloud) hands out credentials that never expire (an app password) exactly as stored and calls the provider's own revoke on disconnect — for Nextcloud, deleting the app password on the server; see "Nextcloud (Login Flow v2)".

A refresh failure is classified the same way: a transient token-endpoint failure (a dropped connection, a timeout, a 408 / 429 / 5xx, or a response that does not decode into usable tokens) becomes a `CloudStorageException` (the next sync retries), while a failure that rejects the stored credentials themselves (`invalid_grant`, `invalid_client`, a 401 / 403) becomes a `CloudAuthException` (the user has to reconnect). A token-store read that cannot complete is also treated as transient: `CloudSession` keeps the provider connected, lets a sync run, and reports the read failure as a `CloudStorageException` rather than telling the user to reconnect. The exception is a backend that cannot tell a read failure from a missing entry: on Windows, java-keyring raises the same `PasswordAccessException` for both, so `KeyringTokenStorage` reads either as nothing stored, and a transient failure there can show the provider as not connected (see "Token-store reads" in [error-design.md](error-design.md)).

`KEYCHAIN_SERVICE` (`works.merc.keryx`, `data/cloud/KeychainCoordinates.kt`) is shared by every desktop OS.

- Windows/Linux: OS secure storage (java-keyring — Credential Manager / Secret Service, `KeyringTokenStorage`).
- macOS (the Compose build, internal verification only): Delegated to Apple-signed `/usr/bin/security` CLI (`SecurityCliTokenStorage`). java-keyring fails to write to Keychain from a shared JVM, so the Compose macOS build uses `security` instead. Its items live in the ordinary login Keychain — the native Apple app below uses the same service name, but a different store.
- Native Apple app (macOS/iOS, `:shared`'s appleMain): `KeychainTokenStorage` writes the Keychain
  directly through the Security framework, service `works.merc.keryx`, same per-provider account for
  every provider — but into the **Data Protection Keychain**
  (`kSecUseDataProtectionKeychain`, gated on the shipping app's `keychain-access-groups`
  entitlement) rather than the ordinary login Keychain `security` reads and writes, so it is a
  separate store the Compose build cannot reach at all even though the service and account match.
  That separation depends entirely on `KeryxSdk.start`'s `useDataProtectionKeychain = true`; its
  default `false` (for tests) would share the Compose build's login-Keychain items. There is no
  plaintext fallback (a failed write is `NOT_PERSISTED`). No migration from the Compose build's own
  items is attempted — the native app always starts by reconnecting, and synced data comes back
  from the cloud. Google Drive is offered there when `AppleBuildConfig.GOOGLE_DRIVE_CLIENT_ID` is
  configured (and hidden when it is empty); see "Google Drive on Apple (secretless "iOS"-type OAuth
  client)" above.
- Linux, inside the Snap package specifically: `LibSecretTokenStorage` instead of `KeyringTokenStorage`, gated on `platform.isSnap`. It calls libsecret directly via JNA, which detects the sandbox and routes through the Secret portal (`org.freedesktop.portal.Secret`) instead of raw Secret Service, encrypting the token JSON in a local file with a per-app master secret obtained from that portal — the snap declares no `password-manager-service` plug at all (Snapcraft reviewers decline auto-connect for that interface on principle, and nothing here would use a manually-connected one anyway, since `KeyringTokenStorage` is unreachable from inside the snap by design). See `build.md`'s "Linux Snap package" for the full reasoning; not applied outside the snap, so existing deb/rpm users' Secret Service items are unaffected.
- **Fallback file and outcome reporting**:
  - On failure for any of the above, fallback to a file in the data directory
    `.{CloudStorageType.id}_tokens.json` (0600. Dropbox is `.dropbox_tokens.json`). DI selects
    between the three using `isMacOs`/`isSnap` (`providerTokenStorage` in
    `PlatformModule.desktop.kt`).
  - `TokenStorage.save()` reports where the tokens actually ended up — `TokenSaveOutcome.SECURE`
    (the secure store, or Android's Keystore-encrypted file), `PLAINTEXT_FILE` (readable in the
    fallback file — either because the secure store could not be reached, or because a secure
    write succeeded but a stale fallback copy could not be deleted afterwards), or `NOT_PERSISTED`
    (neither accepted the write, so the tokens live only until the app exits and the account has to
    be connected again afterwards).
  - **Unpersisted tokens are held in memory.** On `NOT_PERSISTED`, `CloudSession` (a process-wide
    singleton) keeps that provider's tokens in memory and reads them in preference to the store —
    for the connected check, the access-token supply, its refresh, and the revoke on disconnect — so
    the session keeps syncing until the app exits. Without it, the connect would report success
    while every sync was skipped as "not connected". A later save that reaches a store drops the
    in-memory copy, as does a disconnect.
  - **Token writes are serialized with disconnect.** `CloudSession` runs the refresh-and-save, the
    initial save after a connect, and the disconnect's revoke-and-clear under one mutex. Otherwise a
    disconnect landing while a refresh waits on the network would clear the store, and the refresh
    would then save its new (and never revoked) tokens back — on disk, or in the in-memory copy above.
    The lock covers only that token work, never the cloud request that uses the returned token.
  - `CloudSession` raises a coalesced `WARNING` notification (with a `ShowInfoDialog` cause-and-fix
    action) for each of the two degraded outcomes, with its own message for each, on the initial
    connect and on a background token refresh alike. The fallback is still allowed (it is the
    documented degrade-gracefully path, see `SECURITY.md`); it just must not be silent — and a save
    that persisted nothing must not be reported as one that landed in a file.
  - **Clear-on-success.** On a successful secure write, every desktop secure-store backend also
    clears a stale fallback file left over from an earlier degraded save, so a plaintext copy
    doesn't keep sitting on disk once secure storage starts working again — the same clear-on-success
    behavior `KeystoreTokenStorage` uses on Android (see below). `KeyringTokenStorage`/`LibSecretTokenStorage`
    share this composition logic via `SecretStoreTokenStorage`, and so does `SecurityCliTokenStorage`,
    whose `SecurityKeychainStore` backend inherits it and which only adds an in-memory cache on top. A fallback clear
    that does not confirm removal downgrades the outcome to `PLAINTEXT_FILE` rather than falsely
    reporting `SECURE`.
- The Compose macOS build (internal verification only) performs a **read-back verification** after writing (explicitly specifying login keychain), and falls back to file if persistence cannot be confirmed. **Write persistence is session-dependent**: packaged version (GUI login session) persists to login keychain, but `gradlew run` (detached session under Gradle daemon via launchd) may not persist even if `security add` returns success, so file is used. **Read is possible from either session** (once linked via packaged version, `gradlew run` can also reuse the connection).
- **Android**:
  - **Google Drive is the exception to everything in this section.** Its tokens are owned by Play
    services, not by this app (see "Google Drive on Android" above): no refresh token is ever
    stored, and the access token that *is* written here exists only so a restart still reports the
    account as connected — the tokens actually used for requests are fetched from Play services on
    demand. Everything below applies to it in mechanism (same `KeystoreTokenStorage`, same fallback
    and outcome reporting) but guards a far less sensitive secret: a one-hour access token rather
    than a long-lived refresh token.
  - **Encryption.** `KeystoreTokenStorage` encrypts the token JSON with an AES-256/GCM key held in
    the Android Keystore (one key alias per provider, derived from `CloudStorageType.id`; the key
    material itself never leaves the Keystore/TEE where the device supports it) and writes
    `IV || ciphertext` to `.{CloudStorageType.id}_tokens.enc` under `Context.filesDir`. The key is
    created with `setUserAuthenticationRequired(false)` — the periodic `WorkManager` background
    sync must be able to decrypt tokens with the device locked, unlike a typical per-transaction
    secret.
  - **Decryption failure and fallback.** A failure that can never succeed — the key permanently
    invalidated, or the file not authenticating under it (Keystore reset, a device/OS restore that
    cannot carry hardware-backed keys) — is treated exactly like "nothing saved" rather than surfaced
    as a crash, and the unreadable file is deleted so it doesn't linger. Any other Keystore failure
    may pass, so it is a read failure: the file is kept, the provider stays connected and the next
    sync retries — except that before Android 12 an unreachable Keystore can look like a missing key, which
    reads as not connected until the next read that reaches it (the file is still kept; see
    [known-issues.md](known-issues.md#android-11-and-earlier-an-unreachable-keystore-can-read-as-not-connected)). A device with no usable Keystore at all falls back to the same plaintext
    `FileTokenStorage` desktop uses as its last resort.
  - **Clear-on-success.** A successful encrypted save also clears that fallback file, and takes its
    `SECURE`/`PLAINTEXT_FILE` answer from what the clear itself reports: `TokenStorage.clear()`
    returns `TokenClearOutcome.CLEARED` or `DATA_MAY_REMAIN`, and `FileTokenStorage` decides that
    from whether the file is still on disk after the delete attempt (a `File.delete()` that
    returned false leaves it there). So a plaintext copy that survives is reported as
    `PLAINTEXT_FILE` rather than `SECURE`, and gets warned about instead of sitting readable on
    disk unnoticed.
  - **Why the check is file existence, not `fallback.load()`.** `FileTokenStorage.load()` reports a
    file whose JSON no longer decodes as "nothing stored", while the refresh token inside it stays
    perfectly readable — so inferring the cleanup from `load()` claimed `SECURE` for exactly the
    case that most needed the warning.
  - **Backup exclusion.** Both the `.enc` and the plaintext-fallback `.json` files are excluded
    from Android's auto backup/device-transfer (`AndroidManifest.xml`'s
    `dataExtractionRules`/`fullBackupContent`) — a long-lived OAuth refresh token (or Nextcloud's
    app password, which reaches the whole account) should never ride along in a backup, and the Keystore-encrypted file couldn't be usefully restored to a different
    device anyway.

### Future Work (not yet supported)

- **file → Keychain migration heal**: If `.dropbox_tokens.json` exists but Keychain is empty, `SecurityCliTokenStorage.load()` would write the file value back to Keychain and **delete the file only if read-back verification succeeds** (on failure, keep the file to prevent data loss). Not yet implemented — `load()` currently only falls back to the file, without writing back.

## Sync Target Article Range

Startup cache cleanup **soft-deletes** articles past the retention period (stamps `deleted_at` / `deleted_updated_at`,
and records the `cached_at` it went by in `deleted_cached_at`) rather than physically removing them. The tombstones travel as light rows and propagate via the merge
(the deletion group's last-write-wins), so a device that missed the deletion converges instead of re-adding the
article. Tombstones are not physically reclaimed yet (future work).

Since the deletion reaches every device, a device with a provider connected cleans up only once a sync of that startup
has finished receiving (`DeltaSync`'s `onReceived`, counted in `SyncRepository.completedReceives`) without knowing of anything it missed — a gap
in a device's deltas, a listed file already gone, no base seen, or, where the sync also left a generation, a file of
that one not received (a failed receive or listing, a file awaiting an update, the same gaps; no base seen does not count
where none is to be expected: no pointer ever named the generation, or it was retired 30 days ago or more), or a file still
to be received from any generation left earlier (a failed download, a base held back on a metered network, a file awaiting an
update; one found unusable is not waited for), or pre-delta data that may not all be merged (the other `keryx.db.gz` files
of Google Drive could not be listed, or a sync that ends before the legacy watch — a failed first send, a move from
transport format 3 — could not take it in, or removing them after the send ended before the stub's revision check passed;
another file of the name that no sync can merge is not waited for, renamed yet or not): otherwise one that was off for
longer than the retention period would delete articles the others still see. The receive counts whether or not the send
after it succeeds, so a device that cannot send can still clean up. For the same reason a sync whose full send into a new generation fails goes on
to receive from the generations left before it ends — it counts only while the pointer is still the one it read, or still
absent, since a device that has replaced it meanwhile may have sent what this one has not received (Google
Drive's lookup by name can miss one just created) —. A
self-repair that succeeds counts only when no other left generation remains; the next sync receives from those. A cleanup made while no provider was connected is
the exception.

A cleanup can therefore still go by less than the other devices know: one made while disconnected, or after Google Drive's lookup
missed a new pointer. **Its deletion is undone where another device saw the article later**: once the greater `cached_at` and the
deletion meet in a row, on whichever device and in whichever order, the article is visible, since its `cached_at` lies on a
later day than `deleted_cached_at` ("Merge"). An undone deletion keeps its `deleted_at`; the next cleanup that finds the
article expired deletes it again by raising `deleted_cached_at`, and counts it among the latest 10 until then. For this to hold:

- **A refresh never moves the `cached_at` of an article hidden on its device** (`articles.insert`). A feed that answered 304 for
  longer than the retention period moves no `cached_at`, so its articles are cleaned up while still in the feed; its next
  full response would otherwise bring all of them back at once.
- **A refresh never lowers a `cached_at`**, also when the clock was set back: the other devices keep the greater value, so
  they would show an article this one hides. A `cached_at` written by a clock far ahead therefore stays, and keeps its article
  from expiring until then.

What is still deleted everywhere (after a cleanup by a shorter retention period, say) is in "Sync: a cache cleanup by another retention period, or by an earlier version, deletes articles on every device" in
[known-issues.md](known-issues.md#sync-a-cache-cleanup-by-another-retention-period-or-by-an-earlier-version-deletes-articles-on-every-device).

Cleanup decides by the day (UTC) of `cached_at`, the last time an article was seen in its feed: an unstarred article expires once
`cache_retention_days` whole days have passed since that day, so it is kept for up to a day longer than the setting. The
merge keeps the newest value, but a delta carries a `cached_at` change only when its day changes, so devices agree on the
day and not on the time. Judged by the day, an article expires at the same moment on all that hold the same day, given
the same retention period and clocks that agree. A device
that has not received a later day yet may still delete the article, and that is undone once it has (above). Starred
articles and the latest 10 per feed are kept regardless.

## Migration from the Pre-Delta Format

The pre-delta format is a single full database at `/keryx.db.gz` (and, before compression, `/keryx.db`). A device
running this version that finds no pointer but a `keryx.db.gz`:

1. Merges `keryx.db.gz` as before (validated, migrated to the current schema, `MergeSql`) and remembers its
   revision. The merge runs with capture as it stands (no `sync_merging`): on a device that has not joined yet nothing
   is recorded, and the full send of step 2 carries the rows; on a device that already has a generation of its own
   (an earlier attempt interrupted before creating the pointer) the rows it changes enter the outbox, but the device
   then receives from that generation and leaves it for a new one ("Never pointed at again" under "Stale Generations
   and Archives"), and the new generation's base — its full state — carries the merged rows.
2. Joins: its data becomes the first base, and it creates the pointer. If a pointer already exists (another
   device migrated first), this is an ordinary join.
   Steps 3 and 4 come only after the sync's send ("Sync Flow", step 4), so that what was merged has gone out before the
   file goes: a sync that ends earlier, on a device that then never syncs again, leaves the file where another device
   finds it. (After a move from transport format 3 or a self-repair, which end the sync, that is the next sync's.) They touch only
   what this sync looked at: a file found changed or added since is left to the next sync.
3. Uploads the downloaded file as `keryx-archive-YYYYMMDD-HHMMSS-<id>.db.gz.bak` under a new id (`create`; any
   failure, a conflict included — the name is never one already taken — ends the sync before step 4, and the next one
   tries again under another id) — a manual way back, which a later sync deletes once
   it is 30 days old ("Stale Generations and Archives"; an archive an earlier build made is kept).
4. Replaces `keryx.db.gz`, **with a revision check against step 1's revision**, by an empty SQLite file whose
   `user_version` is 1000. It is not renamed away first: between checking it and renaming it, an older build could
   write data that would then be archived without ever being merged.
   - Revision mismatch → left as it is. The next sync's legacy watch downloads and validates it: a stub (another device
     got there first) → its revision is recorded; done. A full database (an older build wrote) → merged **with capture
     on** (no `sync_merging`), so every row it actually changes enters the outbox and reaches every device as a delta;
     then, after the send, steps 3 and 4 again.
   - Success → record the revision as `ks_legacy_stub_rev`.
5. An older build that reads the stub raises `SchemaVersionException` ("update the app") before writing anything:
   it fails visibly instead of silently diverging. (Its `DatabaseMerger.merge` reads the downloaded file's
   `user_version` before it opens the local database — `migrateCloudIfOlder` on every platform.)

**Other files of the name.** Google Drive can hold several files named `keryx.db.gz` (two older builds creating it at
once, the loser's delete failing), and a lookup by name finds only the one with the lowest id. A sync that finds a full
database there therefore (on no other storage: a name holds one file) lists the name and merges each other file listed
(told apart by its id) together with it, with capture on. A copy a migration merges before its first base goes out with
that base; one found only afterwards (the listing failed before) goes out with the sync's later send. After the send, and
before step 3, the sync lists the name again and renames the other files, if every one of them is still at the
revision it took in (or found it cannot, below); otherwise it leaves them all, `keryx.db.gz` included, to the next sync.
Each rename checks the revision once more: one it finds changed is left, with the rest, to the next sync, and those
renamed before it stay renamed. Whether `keryx.db.gz` itself changed is checked only by step 4; the others are renamed
all the same. A file the listing does not show yet, and a write
that lands between the check just before a rename and the rename, are not taken in: see "Google Drive: an upload can
overwrite another device's upload unnoticed" in [known-issues.md](known-issues.md). A renamed file gets the earlier
builds' form of name, which no build deletes: it may be one that could not be merged, and a renamed file's age is not
reliable. One that cannot be taken in — too large to download, or
unusable — is renamed the same way and does not fail the sync. If the listing itself fails, nothing tells whether there
are other files: `keryx.db.gz` is left as it is, without an archive or the stub, the rest of the sync goes on, and the next
one looks again; meanwhile no cache cleanup runs ("Sync Target Article Range"). A reset
that puts the stub in place leaves the other files as they are: it merges nothing.

The stub is recognized by content, not by name or size: `user_version` 1000 and no tables. A file of any other newer
version — 1000 with tables in it included — is a `SchemaVersionException` like any too-new cloud file. A stub found
with no pointer (the pointer removed by hand, say) means there is no pre-delta data: its revision is recorded and the
device starts as the first one.

**Interruptions.** Every step is decided again from the cloud, so a crash anywhere converges on a later sync: before
the pointer exists, the next sync finds no pointer and a full `keryx.db.gz` and starts over: the merge is idempotent,
and a device that already has a generation of its own does not resume into it but receives from the generation and
creates a new one (step 1 of "Sync Flow", "Never pointed at again"), and that same sync then archives the pre-delta file
and puts the stub in place (steps 3–4); once the pointer exists,
the legacy watch finds a full `keryx.db.gz` whose revision is not `ks_legacy_stub_rev` and finishes steps 3–4; after
the stub's upload but before its revision is recorded, the watch downloads the stub and records it. The archive of
step 3 is made by whichever runs it — the migration or the legacy watch — **while this device has no stub revision
recorded**: until then the full database is the original pre-delta data (an interrupted migration's, or one another
device left half done). A full database found after a stub was known is an older build's later write; it is merged
but not archived. A file found changed before the stub replaces it is left to the next sync, however often that happens.

**An unusable `keryx.db.gz`.** A `keryx.db.gz` that fails validation (corrupt, or a full database that cannot be
merged) fails the migration and the legacy watch alike with `CloudDataIncompatibleException`, on every sync. The
notification center's reset is the way out: it archives the file and puts the stub in its place (see "Resetting
(Archiving) Cloud Data").

**An older build writing after the migration.** On Dropbox, OneDrive and Nextcloud its revision-checked upload
fails, and on retry it reads the stub. On Google Drive the revision check is not atomic, so it can overwrite the
stub; the legacy watch (step 1 of "Sync Flow") notices the changed revision and merges it, and puts the stub back once
the sync has sent what it merged. If an older build's overwrite and the stub's replacement land at the same moment on Drive,
that one write of the older build can be lost — the same cause as "Google Drive: an upload can overwrite another
device's upload unnoticed" in [known-issues.md](known-issues.md).

A pre-delta database holds columns the current schema no longer syncs: migrating it to schema 3 moves its fetch
state into `feed_fetch_state` inside the temporary file only (never into the local database), rebuilds its `tags` /
`folders` the same way `2.sqm` does (per-field stamps initialized from `updated_at`, `UNIQUE(name)` dropped, the
pre-upgrade id kept in `v2_id`, the children evacuated and restored) and re-keys them onto their name-derived ids
(`IdGenerator.tagId` / `folderId`, the same `AfterVersion(2)` callback the local migration runs). Its rows therefore
meet an already-migrated device under the same ids when their current names match, and a row renamed on one device
before the cloud file is migrated — which derives a different id — is linked to it by the shared `v2_id` and moved
onto the identity's canonical id in the merge, so it does not become a separate identity. It initializes `articles.body_updated_at` from `updated_at`, and its
articles' `search_text` is recomputed as for any merge.

Builds older than compression (reading only `/keryx.db`) are unaffected by the stub and keep the one-way divergence
documented for them: this version neither reads nor writes `/keryx.db`. The legacy watch and this migration are
removed at v1.0.0.

## Resetting (Archiving) Cloud Data

`SyncRepository.resetCloudData()` is the recovery path for cloud data the app cannot use. It deletes nothing itself: the
device joins a **new generation**, uploads its local full state as that generation's base, and replaces the pointer
with a revision check (a mismatch — another device reset first — aborts and re-reads the pointer), the new pointer
naming the previous generation in `"replaced"` ("Cloud File Structure"). The previous
generation is marked retired, and its files stay in place, unread, as the archive, until a later sync deletes them, no sooner than 30 days after the reset — the age of the
generation's newest retirement marker and of the pointer counts, not the files' own ("Stale Generations and Archives"); when the reset cannot tell the previous generation (an unusable pointer), it marks its own
generation instead, once its write is known to have won, and the pointer carries `"replaced":null`, so every device
receives from its own generation before rejoining. Every other device sees the new generation on its next
sync and rejoins with its own full send, so data that only another device held comes back.

A reset is for the connection it was asked for: one that waited for the sync lock while a disconnect or a switch of
provider went on finds the connection changed once it holds the lock, and fails without touching the cloud, the shown
sync error or the notification center. One already running is stopped by them ("Disconnect / switch"), but not from its
pointer write on: they wait for it to finish the steps below, since the other devices of that storage would be left with an
unusable `keryx.db.gz` and no device to replace it. Such a reset then returns its own outcome, and only one stopped before its
pointer write fails as stopped. That is one request unless the file has to be archived.

Once the pointer is replaced, the reset turns to the pre-delta `keryx.db.gz`, so that one the legacy watch cannot
use (corrupt, a full database failing validation, one whose content cannot be read) stops failing every sync:

1. Absent → nothing to do. Its revision equals `ks_legacy_stub_rev` → nothing to do.
2. Otherwise download it. A download failure (other than the file having gone) fails the reset as a transient
   failure — the file is never replaced without having been archived. One larger than a device downloads
   (`MAX_SYNC_DB_SIZE_BYTES`, `CloudDownloadTooLargeException`) is archived without being read: it is renamed to
   `keryx-YYYYMMDD-HHMMSS-N.db.gz.bak` (`N` random), if it still has the revision read → back to
   step 1 either way (Google Drive can hold several files of the name, and its lookups by name can go on showing the
   renamed one, so from now on the files found are looked up by their ids, in the order a sync picks one,
   until one still has the name), where one small enough to download, and fit to be
   migrated and merged, is now left as it is: an older build may have written it after the
   renamed one, with changes made since the reset. It may also be older than the reset (another file of the name on Google
   Drive); nothing tells which, so the next sync merges it in either case. A rename may keep
   the file's modification time, which an archive's age goes by, so the name has the earlier builds' form, which no build deletes: it stays until removed by hand. No stub is created in its place: Google Drive's creation can
   delete a file an older build writes at that moment as a duplicate, unarchived. An older build still in use
   then writes a full database, which a later sync of any device takes in and replaces by the stub ("Migration"), once
   the network policy allows the transfer. One too large to download as well fails the syncs again and takes another
   reset; until that build is updated, nothing stops it from writing the file.
3. The stub → record its revision as `ks_legacy_stub_rev`; done. Telling whether it is the stub reads the downloaded
   file. A local failure to read it — unpacking it or reading its SQLite header, or SQLite failing to open or read it
   for a reason other than finding it corrupt — fails the reset as a transient failure, archiving and replacing
   nothing: taken as "not the stub", the stub itself would be archived and replaced. A file that is not valid gzip,
   whose header is not SQLite's, or whose content SQLite reports corrupt is not the stub, and goes on to step 4.
4. Anything else → upload its raw, still-compressed bytes as `keryx-archive-YYYYMMDD-HHMMSS-<id>.db.gz.bak` under a new
   id (`create`; any failure, a conflict included, fails the reset), then replace `keryx.db.gz` by the stub **with a revision
   check against the revision just downloaded**. Success → record the stub's revision. A mismatch (the file changed
   in between) → back to step 1, at most `SYNC_MAX_RETRY` times, after which the reset fails transiently.

Nothing in it is merged: a reset replaces the cloud data by this device's state, and the archive keeps the file
recoverable by hand until a later sync deletes it once it is 30 days old (a renamed one stays). Existing `.bak` archives and a valid stub are left alone by the reset, with two exceptions
for a renamed file, where the storage checks nothing with the write itself:

- **On Google Drive the reset cannot verify that the renamed file keeps its contents.** It is the original file under
  another name, not a copy, so a write that another device or an older build had checked before the rename can still
  replace them.
- **On Google Drive and Dropbox its name can change once more**, when two devices reset at the same time and both rename
  it. The contents stay: look for the file under any name of the form above.

Both are in [known-issues.md](known-issues.md), "Google Drive: an upload can overwrite another device's upload unnoticed". Each step is decided again from the
cloud, so a crash anywhere converges: before the stub's upload, the legacy watch still fails the next sync and the
next reset finishes the job (archiving again under its own name); after the upload but before its revision is
recorded, the next sync's legacy watch downloads the stub and records it.

A reset stopped, or failed, after renaming a file too large to download (step 2) is the exception: the renamed file no
longer blocks a sync, so there is nothing for another reset to finish. **Sync instead of resetting again.** What an older
build has written to `keryx.db.gz` since is merged by that sync, but not by another reset, which
archives it unmerged like any other file: it then comes back only by hand, while the archive is kept, or when the device
that wrote it syncs again after being updated. If the sync fails, try it again later: a lost connection or an unavailable
storage passes, and says nothing about the file. Reset again only when no sync can get past the failure: the app reports
the cloud data as unusable and offers the reset (`CloudDataIncompatibleException`), or the log shows that the file is
again too large to download (`CloudDownloadTooLargeException`, which the app shows as an ordinary sync error, at every
sync). The first does not mean that `keryx.db.gz` itself is unusable: a corrupt pointer is reported the same way, and a sync
reads it before that file. The reset is needed all the same, but it archives even a readable `keryx.db.gz` unmerged, so
what only that file holds comes back only in the two ways above.
