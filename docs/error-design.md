# Error Design

[日本語](error-design.ja.md)

## Design Philosophy

- **Exceptions** are for "unexpected errors"; the **`Result` type** is for "expected errors".
- Network and sync errors can occur frequently, so user notifications are kept restrained (notification center + inline expressions).
- Errors propagate to the UI layer via ViewModel `StateFlow` (never Compose `mutableStateOf`, which a non-Compose UI could not observe).
- **Rarity is not a handled case.** Every reachable failure path and every concurrent interleaving is
  designed for, however unlikely — a failure that "practically never happens" will happen someday.
  A race is closed structurally (a lock, an atomic or conditional write, a transaction, a latest-wins
  token), never by narrowing its window. The best-effort accesses below are chosen by the criterion
  stated there — what their failure costs — not because it is rare.

## Exception vs Result Type

| Case | Handling |
| --- | --- |
| Network error / timeout | Result type |
| Sync conflict / retry failure | Result type |
| Invalid feed URL | Result type |
| DB access failure / program bug | Exception |

**Documented exception to the last row: best-effort writes and reads.** A DB access that only feeds
something cosmetic or derived, and that is retried by the next ordinary run or the user's next attempt
anyway, is logged
(`Log.warn`) and carried on from rather than thrown — because throwing would cancel the work around it
and lose more than the access itself is worth. The accesses that are, today:

Unless a bullet says otherwise, propagating a failure would end the app on Android and Apple; a typical cause is a
lookup that waited out the whole `busy_timeout` behind another write's lock.

- The favicon write at the end of a feed refresh (`FeedRepository.applyFavicon`). A failure leaves the
  feed without a favicon and without a "no favicon found" record, so the next refresh looks it up and
  stores it again; propagating it would cancel the whole refresh, including feeds fetched but not yet
  applied.
- The steps of startup maintenance and of the periodic refresh loop (`runMaintenanceStep`: the refresh cycle's stages, the cache cleanup, the
  update check, the index rebuild). A failure ends its own step alone and the next run does it again; propagating it would skip the
  steps after it, or end the loop for the rest of the session.
- Re-reading the articles of a failed read/star write (`HomeViewModel.revertFailedArticleWrite`, "Local Write Failures" below). The
  failed write is reported already. A failure here drops the pins that write set, and the next change to `articles` brings the rest in
  line; propagating it would end the app over the display alone.
- The FTS search query (`ArticleRepository.search`): a failing index returns no hits rather than an error.
- The "last synced" read for the Cloud Sync settings tab (`CloudSyncController`): UI state only.
- Counting the articles whose text is not on this device, for the question asked before a disconnect or switch
  (`CloudSyncController.countMissingTexts`). A failure asks the question without the number; propagating it would keep the user from
  leaving a provider.
- The search index's catch-up after a subscription (`FeedRepository.subscribeFeedTracked`'s
  `indexMissing()`). The feed and its articles are already stored, and the next `indexMissing()` indexes
  them; propagating the failure would turn a subscription that worked into an error for the caller.
- The Apple SDK's search-index setup (`KeryxSdk.start`'s `createTable()` and `prepareSearchIndex()`). A
  failure leaves search without the missing rows until the next launch or refresh creates and fills the
  table again; propagating it from `start` would keep the whole app from opening.
- Desktop's indexing at launch of the articles missing from the search index (`backfillSearchIndex`). A failure leaves them for the
  next refresh, sync or launch; propagating it, from before the window, would keep the whole app from opening.
- Android's search-index setup before a background refresh (`FeedRefreshWorker`'s
  `createSearchTableIfAbsent()`, and the backfill it starts). A failure leaves the table for the next run or launch to create, as above;
  propagating it would retry the whole cycle, skipping a refresh and sync that do not need the table.
- The Apple app's read of `local_settings.json` before the start (`KeryxSdk.savedLocalSettings`, for the
  theme and "start minimized"). A failure uses the defaults for this launch, and `start`, which reads the
  same file, reports it on the startup-failure screen; propagating it would end the app before that
  screen, since it runs outside `start` through a call Swift cannot catch.
- The selected article's body lookup (`HomeViewModel.applyHydratedSelection`). A failure shows the selection's
  header (`ReaderContent.Header`) without its body, so the list, toolbar and reader stay on the selection, and
  choosing it again retries. On desktop, propagating would leave the previous article under the new selection.
- The reader pager's body lookup for a page (`ArticleContentCache.request`, the pages either side of the one on
  screen). A failure leaves that page without its body; the next request for it (the page shown again, the
  selection moving) retries.
- The launch-time restore of the previously selected article (`readHomeLaunch`). A failure
  restores no article, as if none had been saved. A selection whose body lookup failed is saved for the
  next launch too, so a lookup that fails every time (a row too large for Android's `CursorWindow`, say)
  would otherwise fail every launch, and Home would never open.
- The liveness check of an item this ViewModel deleted that a list still shows (`DeletedItemFallback`, wired
  in `HomeViewModel` through `getFeedById` / `getTagById` / `getFolderById`). A failure is treated as "not live": the
  pending selection fallback stays pending and the next list value decides it. The same holds for a failed
  `HomeViewModel.catchUpIdRemapFromDb` re-read, made before an item a list no longer shows is believed gone; that
  absence is judged on the list value the re-read was made for, never a newer one, which gets its own re-read (see
  "Id re-keys" in [app-architecture.md](app-architecture.md)).
- The `ks_id_remap` read that publishes a merge's tag, folder and feed re-keys (`IdRemaps.publishFromDb`, after a
  sync merge's commit and after a refresh's redirect merge), and its first load at startup, in the background. It feeds
  only ids held outside the database, and every write resolves a stale id itself; propagating would turn a committed
  merge into a failed sync. A failed startup load still opens the `loaded` gate with an empty map; `prepareHomeLaunch`
  reads it once more before restoring the selection, and only if that fails too, a restored tag or folder selection
  under a since-moved id falls back to All Feeds, as one whose item is gone does (a feed selection is resolved from the
  database and is not affected). That fallback is saved as the selection, so a later publish or launch does
  not bring the old one back.
  See "Id re-keys" in [app-architecture.md](app-architecture.md).
- Saving `local_settings.json` (`SettingsRepository.saveLoggingFailure`, the background writer behind
  `saveLocalSettings` / `mutateLocalSettings` and a re-key's rewrite). The in-memory value the UI and `getLocalSettings`
  read is already updated and the next save writes the latest again, so a failure is logged and the writer carries on
  — escaping would end its loop and no save would reach the disk again. `SettingsRepository.completeSetup` (setup
  completion) and `flush` (quitting) are not best-effort: their failure reaches their caller.
- The "last synced" read behind the long-deferral warning (`SyncRepository.warnIfDeferredLong`'s
  `lastSyncedAt()`). It runs inside the deferral lock while a deferral is recorded, and only decides whether
  `NotificationText.SyncDeferredLong` is posted. A failure is logged and skips the warning, and the next deferral
  checks again; propagating it would break recording the deferral and starting the waiter that resumes the sync.
- The trailing receive's local work (`DeltaSync.receiveTrailingFrom`'s fetch and fold, through `trailingLocalStep`): a
  local failure while downloading, validating or folding a file of a generation this device left — not a DB access, but
  the same choice — is logged and taken as a transient failure, merging and recording nothing from there on, and the next
  sync tries again. (A file the cloud storage does not deliver is not a local failure: that file alone is left for the next sync.)
  A failure partway through merging the files one by one (`mergeTrailingFetched`, after the merge of
  the whole fold found the data unusable) leaves the files already merged alone, and their record, committed. The
  generation is no longer current, and throwing would stop the current generation's send in every sync for as long as
  the local fault lasts. Removing its temporary files at the end (the downloads it unpacked and its fold file) is best
  effort too: a file that cannot be removed is logged and left, and neither undoes what the receive merged and recorded
  nor fails the sync — the next fold file's creation deletes what is at its path first, and the next unpack to a download
  path overwrites the file. A `-journal` left beside it is not overwritten, but never reaches the new file: a download
  is first opened read-only, which SQLite refuses rather than rolling the journal back, so that file fails transiently
  and the failure tries to delete it and its journal (each of the two is tried on its own, and a failure is logged,
  not thrown); should that deletion fail as well, the next attempt at the same file fails transiently the
  same way and tries again — the journal still never reaches the new file. Its record reads and writes are not covered: they propagate as before and fail the sync. Its
  merge does not go through `trailingLocalStep` either: a failure comes back as the merge's `Result` (`mergeAndRefresh`),
  which the trailing receive settles without failing the sync — unusable data records only a file shown unusable on its
  own as seen, unmerged (a fold of several files is merged again one file at a time), and anything else is logged as a
  transient failure for the next sync to try again.
- Removing a sync's other temporary files (`DeltaSync`): its unpacked downloads at the end of a sync attempt, and the
  files a send, a fold or a body upload was building (`syncAttempt`); its unpacked downloads at the end of a receive before leaving, and its fold file once its
  receive is done (`receiveBeforeLeaving`); a receive's fold file (`ks-receive.db`) when the receive did not finish (`receive`); a download's partial file
  (`<name>.part`, also as soon as the download fails, `downloadAndValidateUnchecked`) and an unpacked file that was not
  valid (`downloadAndValidate`, and before it is downloaded again: `validCached`, `downloadAndValidateUnchecked`), and the downloads a batch of delta
  downloads that was cancelled leaves (`fetchDeltas`); the local copy of the pointer, once downloaded or written
  (`downloadPointer`, `withPointerFile`), and that of a damaged body file's marker (`markUnusable`); the unpacked copy a resumed send's saved file is checked through
  (`pendingFileMatches`); a send's exported file (also one with no rows, committed without an upload) and a
  saved file that could not be written (`sendDeltas`, `recordAndUpload`); a first base's snapshot, segments and directory
  (`sendFirstBase`); body files downloaded or being built (`BodyFetcher`, `BodyUploader`); and a fold's files (`buildBase`). Not a DB access, but the same choice:
  a file that cannot be removed is logged and left, never thrown. Thrown from the cleanup, it would replace the failure
  already unwinding or about to be returned — a DB failure recording a copy a download reached, say, which must reach the caller as itself — or
  fail a sync that completed. A leftover is harmless: the downloads and fold files for the reasons given for the
  trailing receive's above; a `.part` is overwritten by the next download of its name and removed by the next attempt's
  pruning of the download cache (no listed name ends in `.part`); a pointer's or a checked send's local copy is
  overwritten before it is next read; an export, a snapshot, a segment, a body file being built and a fold file are deleted first by the next
  creation at their path, which fails what it creates should that deletion fail, so nothing is ever built on a leftover (a fold's compressed copy is overwritten by the next fold's); and a saved file no send records is never uploaded, and is overwritten by the next send of
  its number or removed by the next sync's sweep of saved files.
- Fetching article bodies after a send (`BodyFetcher.fetchWanted`) — not a DB access, but the same choice: a body file that cannot be
  downloaded or used is logged, and its articles go on wanting their bodies. The next sync tries one that could not be downloaded again; one whose
  contents are unusable is left alone for up to a day, unless the file or the build changes (`ks_unusable_body_files`). Failing the sync for it would report a sync whose rows
  all arrived as failed. Storing a body is an ordinary DB access and does fail the sync. Its record of the
  unusable ones (`ks_unusable_body_files`) is not: it only spares downloads, so one that cannot be read or written costs a file downloaded once more by the next sync,
  while propagating it would keep the other bodies from being fetched and fail the sync.
- Reading the row of a selected article whose text is awaited (`HomeViewModel.obtainMissingBody`), after a change to it. A failure shows
  `BodyProblem.LOCAL_FAULT` and the row is read again, waiting 1 s at first and doubling up to 30 s, or until other texts are stored, for as long as the article stays selected;
  propagating it would end the app, and giving up would leave a text a later sync brings unseen.
- Indexing the body of an article the user opened, once fetched (`DeltaSync.indexOpenedBody`, started by the commit that stored it, whatever
  becomes of the reader that asked). The text is stored and shown;
  the next `indexMissing()` makes it searchable.

Fetching the body of an opened article (`SyncRepository.fetchBody`) is a user's request, so its failure is shown: the reader names the cause and the next
step in place of the text (`BodyProblem`: `NOT_CONNECTED`, `SIGN_IN_NEEDED`, `UNREACHABLE`, `NOT_FOUND`, `LOCAL_FAULT`, `NEWER_VERSION`), and choosing the article again
retries. So do a connect, disconnect or switch, and the first receive completed over the connection, which may tell where the text is: a reason found before says
nothing about what holds since. `LOCAL_FAULT` covers whatever kept this device from saving the text — a full disk, or a DB access that failed, as when a merge held the write lock
past `busy_timeout` —, which is logged rather than thrown: the article's header is on screen, and the next sync stores the text all the same. It posts no notification.

Any other DB access propagates as before; a new best-effort one is added to this list, with its reason. (An
operation the user started — an OPML import or export — that fails is not an exception to this: it is reported
to the user as that operation's failure, not swallowed.)

## Local Write Failures

A second documented exception to "DB access failure → exception": the local writes the UI hands off and
returns from at once. Once off the caller's thread such a write has no caller left to throw to — thrown, it
would end the app on Android and Apple and silently lose the change on desktop. These writes, and only these,
are therefore caught (cancellation excepted) and reported:

- the feed list's actions — create/rename/delete tag or folder, attach a tag, move a feed, reorder folders,
  unsubscribe, rename a feed (`presentation/home/SerialWriteQueue`);
- read/star changes — selecting an article, mark read/unread, star/unstar, mark all read
  (`HomeViewModel.launchArticleWrite`);
- global settings (`SettingsRepository.setGlobal`, shown through `PreferencesController`).

Each runs through `domain/LocalWriteFailureReporter.runLocalWrite`, which logs the failure (`Log.error`, with
the stack trace) and posts one coalesced `ERROR` per kind, `NotificationText.LocalWriteFailed(kind)`, whose next
action is `ShowInfoDialog` with that kind's explanation. The kind comes from the SQLite result code behind the
failure (`platform/LocalWriteFailure.kt`'s `localWriteFailureKind`, one `actual` per platform), never from
message text: `BUSY` (`SQLITE_BUSY`/`SQLITE_LOCKED` — try again), `DISK_FULL` (`SQLITE_FULL` — free up space)
and `OTHER` (anything else, including a failure with no SQLite code — restart the app). Android's Snackbar and
iOS's toast announce it like any other `ERROR`.

What the UI showed ahead of the write is then put back to what the DB holds, so the data and the display agree
again — unless the user has acted on the same item since, in which case that newer action decides:

- **Read/star**: the article's pins, the selection and its read/star intents take the DB's values (re-read
  behind the write queue), only on articles whose latest read (or star) write is still the failed one. Pins
  are refreshed rather than dropped, so a row does not vanish from the list; an article no longer visible (deleted
  and not starred) loses its pins. See "Optimistic read/star pins" in [app-architecture.md](app-architecture.md).
- **Feed list**: a folder or tag delete or a feed unsubscribe changes the UI — the selection falling back to
  All, the open article closing with it, a folder's or tag's collapsed/expanded state being forgotten — only
  once its write has landed and the feed list has stopped showing the item, so a failed one leaves all of it
  as it was. Creating a tag or folder for a feed
  row is one transaction (`TagRepository.createTagAndAttach`, `FolderRepository.createFolderAndMoveFeed`), so
  a failure leaves neither half behind. The other actions show nothing ahead of their write.
- **Global settings**: `PreferencesController` shows the stored value again, unless the same setting has been
  changed since. Should reading the stored value fail too, the read is tried again on the settings writer
  (`SettingsRepository.retryOnWriter`, waiting 1 s at first and doubling up to 30 s) until it succeeds or a newer
  change of the same setting makes it moot, so the shown value does not stay on one that was never saved.

## Startup Failures

The database could not be opened or migrated, or the state Home restores could not be read. There is no UI to
put a notification in, so a screen of its own replaces the app (Compose's `ui/startup/StartupGate`, SwiftUI's `StartupErrorView`), saying
why and what to do. `presentation/startup/startupFailureKind` decides the kind from the exception type or the SQLite
result code: `DATABASE_TOO_NEW` (update the app; no retry, since it cannot help), `DISK_FULL` (free up space, then
retry) and `OTHER` (retry, then restart the device). A failed migration has been rolled back, so a retry starts from
the same file. Desktop reports a too-new database in a message box before its first window and treats any other
startup failure as an exception.

## Error Types (`core/KeryxException.kt`, `core/Result.kt`)

```kotlin
sealed interface Result<out T> {
    data class Ok<out T>(val value: T) : Result<T>
    data class Err(val exception: KeryxException) : Result<Nothing>
}

sealed class KeryxException(message: String) : Exception(message) {
    val messageText: String get() = message ?: this::class.simpleName.orEmpty() // Throwable.message is nullable
}
```

Main subclasses:

- Taking a leading `message: String`: `FeedFetchException(statusCode, noResponse)`, `FeedParseException`,
  `FeedNotFoundException(isGone)`, `CloudAuthException`, `CloudStorageException` (subclass
  `CloudStorageFullException`: no space left, and `CloudDownloadTooLargeException`: a cloud file larger than a device downloads, `SendTooLargeException` (`domain/DeltaSync.kt`): a file to send larger than a device accepts, and `CloudDownloadNotSavedException`: a download this device could not write, unpack or check, all three shown as any storage error), `CloudDataIncompatibleException`.
- No `message`, a fixed text instead: `FeedDiscoveryException(candidates)`, `FeedTimeoutException`,
  `SyncConflictException`, `SchemaVersionException(localVersion, cloudVersion)`.
- `message` last: `UpdateException(stage, message)`, `NextcloudServerException(problem, message)` (a server address
  rejected before sign-in; each `NextcloudServerProblem` has its own `ErrorKind` — `NEXTCLOUD_HTTPS_REQUIRED`,
  `NEXTCLOUD_NOT_FOUND`, `NEXTCLOUD_UNREACHABLE` — shown in the server dialog).

There is no dedicated "invalid feed URL" exception — the subscribe path never validates a URL's syntax before
attempting to fetch it, so a malformed or unsupported URL surfaces as a `FeedFetchException` once the fetch
itself fails, same as any other fetch error.

Helper extensions: `isOk` / `isErr` / `valueOrNull` / `valueOrElse` (early-return unwrap) / `errorOrNull` / `fold` / `onOk` / `onErr` / `map`.

## Layer-by-Layer Handling

- **DataSource layer**: Converts Ktor / SQLite exceptions into `KeryxException` subclasses. Never leaks raw exceptions upward.
  - `FeedFetcher`: Distinguishes 304 / 301·308 (permanent redirect, URL update) / 302·303·307 (temporary) / 410 / 404 / 4xx / timeout (retried a fixed number of times). If the response is an HTML page, `FeedDiscovery` looks for candidates and returns `FeedDiscoveryException`. Maximum 5 redirect loop guard.
  - `DropboxStorage`: 401/403 → `CloudAuthException`, 409 `path/conflict` (upload) → `SyncConflictException`, 409 `path/not_found` (get_metadata) → does not exist. Dropbox answers every upload error with 409, so only the `path/conflict` tag (a file is at the path, or a revision-checked `strict_conflict` write finds another revision or none) is a conflict; `path/insufficient_space` is `CloudStorageFullException` (below), and every other 409 (`path/too_many_write_operations`, `path/disallowed_name`, `payload_too_large`, …) wrote nothing and is a plain `CloudStorageException`.
  - `NextcloudStorage`: 412 (a stale `If-Match`, or a `MOVE` onto an occupied destination with `Overwrite: F`) → `SyncConflictException`. A 423 (Locked: another write holds a lock on the file or `/Keryx`) wrote nothing and is a plain `CloudStorageException`, so the sync fails and the next one tries again; as a write, it is not retried within the operation.
  - **Rate limits, every provider** (`data/cloud/CloudStorage.kt`): a 429, or a 503 that names a `Retry-After`
    (how OneDrive and Nextcloud throttle), and Google Drive's 403 whose `error.errors[].reason` is
    `userRateLimitExceeded` / `rateLimitExceeded` — which would otherwise read as an authentication failure and tell
    the user to reconnect — are a rate limit, not a failure of their own. `withCloudCredential`, which every storage
    operation runs through, runs the operation again from its start after the `Retry-After` (delay-seconds form) or
    else 1 s, 2 s, 4 s plus up to 0.5 s of jitter: at most `CLOUD_RATE_LIMIT_MAX_RETRIES` (3) times, and never
    waiting longer than `CLOUD_RATE_LIMIT_MAX_WAIT_MS` (30 s) at once, so a sync does not hold its mutex for long. A
    rate-limited request was not carried out, and every operation is safe to run again from its start. Once it gives
    up, the failure is a plain `CloudStorageException`; the rate-limit marker (`CloudRateLimitedException`) never
    leaves `data/cloud`, so no new `ErrorKind` exists for it — the storage error's "try again later" is the right
    next step.
  - **Transient read failures, every provider**: a dropped connection or timeout (an `IOException` — Ktor's and the
    Apple engine's request errors alike), a 408, 500, 502, 504, or a 503 without `Retry-After`. `withCloudCredential`
    runs a **read** (`download`, `downloadListed`, `metadata`, `metadataListed`, `list`, `serverNow`, `authenticate`, and Google Drive's `reserveCreate`, which creates nothing) again after 1 s, then 2 s (plus up to
    0.5 s of jitter), at most `CLOUD_TRANSIENT_MAX_RETRIES` (2) times, and only while the time spent on its failed
    attempts and the waits after them stays within `CLOUD_TRANSIENT_RETRY_BUDGET_MS` (10 s, the connect timeout).
    Retrying pays off only for a failure that comes quickly, so an attempt that ran into the 10 s connect or 60 s request
    timeout is not retried; a started retry runs under the normal timeouts (so a retried large download can finish), so a
    failing read can take about 10 s longer than a single attempt could before it is reported and releases the sync's mutex. Rate-limit
    waits do not count towards the budget. A **write** is never retried this way: one that timed out or got a 5xx may
    already have been carried out, and running it again could mistake the device's own write for another device's (a
    revision-checked pointer write would see its own new revision); its retry is the next sync's. Once a read gives up,
    or for a write, the failure is a plain `CloudStorageException` (the marker `CloudTransientException` never leaves
    `data/cloud`). Rate-limit and transient retries are counted separately.
  - **A download that cannot be saved, every provider** (`data/cloud/CloudFileTransfer.kt`): a failure to open or write the destination file (a
    full disk, say) is an `IOException` as a dropped connection is, but becomes `CloudDownloadNotSavedException` where the file is written, and is not
    retried within the operation; so does a download this device then fails to unpack or check. It is a `CloudStorageException` with no `ErrorKind` of its own, told apart in two places: an opened
    article's text (`BodyProblem.LOCAL_FAULT`), and the count of failed downloads, which must not take a sound file for one that cannot be had (`FailedDownloads`).
  - **How long a transfer may take, every provider** (`data/cloud/CloudFileTransfer.kt`): the 60 s request timeout holds
    for every request except those that carry the contents of a sync data file (a delta, a base, a pre-delta database),
    which can be hundreds of megabytes. Those may take up to `CLOUD_TRANSFER_TIMEOUT_MS` (1 h) as long as data keeps
    moving. A download is given up after `CLOUD_TRANSFER_STALL_TIMEOUT_MS` (60 s) without any, an upload after
    `CLOUD_UPLOAD_STALL_TIMEOUT_MS` (5 min): what the connection took can sit in buffers for minutes on a slow uplink. A download's stall is the
    engine's socket timeout (`fileDownloadTimeout`); an upload's is watched by the bytes the connection takes
    (`uploadFile`), since CIO counts a socket nothing is *read* from as idle and would cut off an upload that is moving.
    The pointer and the markers (`.json`) keep the 60 s: a pointer write must be over soon (`KS_ORPHAN_SETTLE_MS`).
  - **A full cloud storage, every provider** → `CloudStorageFullException` (`ErrorKind.CLOUD_STORAGE_FULL`, whose
    message says to free up space, and that a reset also removes what is no longer needed): Google Drive's 403 with reason `storageQuotaExceeded` (which would otherwise read
    as an authentication failure), Dropbox's 409 `path/insufficient_space`, and a 507 from OneDrive
    (`quotaLimitReached`) or Nextcloud. Dropbox reports a lost write guard with the same 409, told apart by its error
    tag (`path/conflict`): a full account must never become a `SyncConflictException`, which would tell a pointer
    write it lost to another device and make a send look its file up for nothing. It is not retried within the
    operation, since waiting frees no space.
  - `DatabaseMerger.merge` classifies a merge failure from SQLite's **error code** (`SQLiteException.resultCode`,
    not message text). It becomes `CloudDataIncompatibleException` only once the cloud is confirmed as the cause — a
    corrupt downloaded file, a constraint violation from the cloud rows (the local DB ruled out) or from migrating the
    downloaded file, or a foreign/legacy schema — so a local orphan row never hides a violation that comes from the
    cloud. Anything else (a transient failure, an app bug, a corrupt local DB, a foreign-key violation the local DB
    already held, anything unconfirmed) is rethrown unchanged. See "Merge Failure Classification" in
    [sync-architecture.md](sync-architecture.md).
  - **OAuth token refresh and credential supply** (`data/cloud/OAuthTokens.kt`, `domain/CloudSession.kt`). A refresh
    or platform-token request can fail transiently (a dropped connection, a timeout, a 408 / 429 / 5xx from the token
    endpoint, or a response that does not decode into usable tokens) or because the credentials themselves were rejected
    (`invalid_grant`, `invalid_client`, a 401 / 403). The former become `CloudStorageException` and are retried by the
    next sync; only the latter become `CloudAuthException` and prompt the user to reconnect.
  - **Token-store reads** (`data/cloud/TokenStorage.kt`, `domain/CloudSession.kt`). A read failure (Keychain locked,
    Keystore temporarily unreachable, file I/O error, …) is not "not connected". It is reported as `CloudStorageException`,
    and the provider stays connected so the next sync can retry. Only a store that is actually empty or holds permanently
    unreadable credentials returns null and is treated as disconnected. Some backends cannot distinguish a missing entry
    from a read failure (e.g. java-keyring on Windows raises the same `PasswordAccessException` for both, and Android's Keystore before
    Android 12 reports an unreachable service as a missing key — see [known-issues.md](known-issues.md#android-11-and-earlier-an-unreachable-keystore-can-read-as-not-connected)): on those
    platforms a transient failure may be reported as disconnected.
- **Repository layer**: Receives `Result` and applies business logic (retries, etc.).
- **ViewModel layer**: Converts `Result` into UI state.
- **UI layer**: `ui/i18n/ErrorMessages.kt`'s `userMessage(KeryxException)` only localizes a `KeryxException` into a message `String` for inline display (e.g. the add-feed error text); it does not dispatch to the notification center. It goes through `core/NotificationText.kt`'s `ErrorKind` — `KeryxException.errorKind` is the single exception-type → category mapping, shared with the Apple app — and `errorMessage(ErrorKind)` localizes the category. Notification-center entries are populated separately, from the Repository layer (see below).

**Shared code never holds localized prose.** Everything a UI shows travels out of `:shared` as data —
an `ErrorKind`, or a `NotificationText` (which message, plus its arguments) — and each UI localizes it
with its own resources: the Compose app in `ui/i18n/` (`notificationText` / `resolveNotificationText` /
`infoDialogText` / `errorMessage`), the SwiftUI app through its String Catalog. The one exception is the
new-articles OS notification, posted from background work with no UI to hand it to: its text still comes
from the `NotificationMessages` interface (just `newArticles(count)`), which each UI implements.

## Error Message Wording

An error message exists to get the user unstuck, so it is written for someone who knows nothing of
the implementation. This applies to every error text a user can see — inline errors, dialogs, the
notification center, snackbars/toasts, tooltips — in both locales and both UIs.

- **Say why it happened and what to do next, briefly.** "Sign-in expired — reconnect in Settings"
  (`home_sync_auth_failed`) and "Check your internet connection and try again."
  (`apple_update_check_failed_offline`) are the model.
- **A message that only states the failure is not allowed** — "Import failed", "Couldn't X",
  "An error occurred" leave the user with nothing to do. Except as described in "Omitting the next
  step" below.
- **When the cause is unknown, still give a next step** (try again later, check the connection,
  check the URL).
- **No technical detail.** HTTP status codes, exception class names, and raw exception text
  (`messageText`, `localizedDescription`) never reach the screen; they belong in the log.
- **A message is judged together with the control beside it.** A Reconnect button, a
  notification's next action (see below), or a link to the relevant settings can be the "what to
  do" part, so the text itself may then be shorter.
- **The category must be fine-grained enough to explain.** One `ErrorKind` / `NotificationText`
  that covers causes needing different next steps leaves the UI unable to say why; split it rather
  than writing a vaguer message.
- **Omitting the next step.** A message may leave out what to do next only when **both** hold: the
  next step is obvious — reading the message already tells the user what to do ("Couldn't
  connect" means check the connection) — **and** there is no room to write it: the display is too
  narrow, checked against the narrowest place the message appears. "It reads better shorter" is not
  a lack of room. Even then the failure must be recognizable without the text (a warning icon, say),
  and the explanation and the next step must stay available somewhere else, such as the notification
  center. The exceptions today:
  - `home_refresh_failed` ("Couldn't connect"): the iOS refresh status in the bottom bar
    (`RefreshStatusLabel`) claims its own width. The wording that gave a next step measured about
    290pt in ja at the standard size (about 334pt at xLarge) and about 296pt in en at xLarge, and did
    not fit the narrowest place it appears, an iPad mini's article-list column (about 279pt).
    The wording does not say whether the device is offline or the feeds' servers are down, since a
    refresh is judged unreachable on timeouts and empty responses alone (`isUnreachable`), and a
    single feed's server timing out looks the same as being offline. Checking the connection is the
    obvious next step, the warning icon marks the failure, and the notification center keeps the
    full explanation (`notification_refresh_failed_detail`).

  A new exception is added to this list, with its reason, and its key gets a short comment in each
  locale's `strings.xml`, written in that file's language, pointing here.

Status labels that are not messages (a notification's level, such as "Error") are out of scope.

## Notification Center (`domain/NotificationCenter`)

- The notification center (history, manually dismissed) is the primary channel. Desktop has **no in-app snackbar** —
  confirmations use inline expressions instead (copy shows a ✓ near the action source, OPML shows result text near
  the button, subscription shows the list appearance + in-dialog display).
- OPML's inline feedback applies to every route: the File menu's Import/Export items open Settings ▸ Data and run
  there, with the same spinner and result text as the tab's own buttons
  (`presentation/settings/OpmlTransferController`'s shared busy/result state); a result that lands after Settings
  was closed is shown once on the next visit to the Data tab.
- **Article-URL copy confirmation.** The reader's copy button shows ✓ when the copied article is the one the reader
  displays, whichever route the copy came from. Whether a copy also needs a confirmation of the app's own is decided
  for both UIs by the shared `articleUrlCopyPlan` (`confirmInApp`) and carried out in each UI's one copy handler, not
  in the reader, so every route gets it — including a copy made while the reader isn't on screen or for another row
  (see [external-spec.md](external-spec.md#actions-with-more-than-one-route)). Per platform:
  - **Desktop (the Compose app):** the ✓ is the confirmation, and nothing else is shown. Its context menu selects
    its row as it opens, so the copied article is the one the reader displays.
  - **Android:** below API 33, every copy also shows an M3 `Snackbar` ("URL copied"), one per copy at M3's default
    (short) duration — one platform-specific exception to the no-snackbar rule above (the other is
    `ForegroundAlertSnackbar`, below). From API 33 onward the
    OS shows its own clipboard-copy confirmation, which a Snackbar would just duplicate (`platform/PlatformOs.kt`'s
    `platformShowsOwnCopyConfirmation`).
  - **iOS (the SwiftUI app):** iOS shows no clipboard confirmation of its own, and the reader's ✓ is often not on
    screen (a long-pressed row is not selected, and at iPhone width the reader is not shown), so every copy shows a
    transient toast ("URL copied") at the bottom of the screen for about two seconds — above the new-articles pill
    when that pill is showing at the bottom — and VoiceOver announces it once.
  - **macOS (the SwiftUI app):** the desktop convention — no toast, and the ✓ confirms. A copy of an article the
    reader does not show (a context menu opened from the keyboard or VoiceOver does not select its row) is
    announced by VoiceOver instead.
- History is kept only for the session (not persisted to DB). Only things worth looking back at are recorded: errors and warnings, plus `INFO` for a new app version. **New articles are NOT recorded in the notification center** — `NewArticleNotifier` only feeds the OS notification (tray), since their arrival is already visible in the article list and the unread badges. When that notification fires (always for a manual refresh, including one that joined a running automatic refresh via `RefreshCycleRunner.joinAutomaticCycle`; for an automatic one only while the app is not in front, `domain/AppForeground`) is set out in "Refresh feedback" in [external-spec.md](external-spec.md) §9. Either way it goes through the shared `NewArticleNotifier.notifyIfEnabled` gate (new-article count > 0 and the `notificationEnabled` setting).
- **Entry point: a row at the bottom of the feed list, always shown** (`ui/home/NotificationCenterRow.kt`, `NotificationCenterRow.swift`), so the list above never changes height and no toolbar slot is spent on a mostly empty history. Its count (none when empty; opening it then shows "No notifications") is a red pill like the drawer button's badge, never a feed row's plain number; the bell takes the most severe notification's color (`notificationBellTone`), and the alert level is also read out, so severity does not rest on color alone. Clicking it opens the list above it (a bottom sheet on Android, a sheet at an iPhone's compact width); at Compose's narrower widths the count rides on the drawer button. The article list and `ArticleDetailPane` have no entry point. Exact rules: the `ui-guidelines` skill.
- Background-update warnings are recorded only in the notification center (there is no UI context) and produce **no OS notification**, which is reserved for new articles. Since the footer row (or the drawer button's badge) reaches only a user already looking at it, Android's `ForegroundAlertSnackbar` (`ui/home/HomeScreen.kt`) also announces every `WARNING`/`ERROR` (not `INFO`) in a Snackbar when it is raised:
  - It announces each `AlertKey` (level + text + action, `core/AppNotification.kt`) once — not the notification id, which `NotificationCenter.addCoalescing` mints afresh on every recurrence — and only while the window has OS focus (`LocalWindowInfo`), so an alert raised while backgrounded, under the shade, or behind the settings window waits rather than timing out unseen.
  - Its action is the notification's own next action (`notificationRowAction`, as for the rows; `ResetCloudData` gets none, since it needs its own confirmation), and of a simultaneous batch only the newest is announced; the badge carries the count.
- **iOS / iPadOS announce the same alerts in a transient toast** (about four seconds at the bottom, above the "URL copied" toast, spoken once by VoiceOver), since the sidebar holding the row can be off screen. It shares `presentation/home/NotificationAlerts` with the Snackbar, so a recurring alert is announced once, and like it waits while it could not be seen (scene inactive, Settings sheet covering Home) and counts as announced only after staying up (`AlertToastAnnouncement.swift`). Unlike it, a newer alert raised while one is on screen is shown next rather than replacing it; of several raised before the toast gets to them, only the newest is shown (`markAlertsSurfaced(shown)` marks the shown alert and older ones). The toast takes no touch. macOS shows no toast: its sidebar, with the row, is always on screen.
- **Every notification kept in the notification center carries a next action** (`AppNotificationAction`). Clicking the row runs it; only `ResetCloudData` is excluded from row-clicking (destructive) and keeps its own inline confirm button. A clickable row signals itself the same way the settings screen's `LinkRow` does (primary color + underline on hover).

| Next action | Source | Behavior |
| --- | --- | --- |
| `OpenUrl(url)` | New-version notification, when no in-app update path applies here (`UpdatePlan.OpenReleasePage`/`NotOffered` — see "In-App Update" in [background-update.md](background-update.md)) | Opens the release page in the external browser |
| `ShowFeedDetail(feedId)` | Feed gone (410) / URL changed (301/308). The 410 entry is coalesced, since a gone feed is still refreshed every cycle: it stays one entry per feed (keyed on its title, so a rename starts a new one). A URL change is reported once, as it happens | Selects that feed in the feed list (same as clicking it there). At a narrow width it advances to that feed's article list without opening the drawer, which a background notification must not do unprompted (`ui/home/HomePaneLayout.kt`'s `paneForFeedDetail`) |
| `ShowSettingsTab(tabId)` | Sync errors (`SchemaVersionException` → `updates`, everything else → `cloud_sync`); a sync deferred for the network while the last completed sync is a day old or more (`NotificationText.SyncDeferredLong`, a coalesced `WARNING` — see "Network Gate" in [sync-architecture.md](sync-architecture.md) for when it is withdrawn) (`cloud_sync`); a new-version notification when an in-app update path applies here (`updates`) | Opens the settings dialog on that tab (on Android, directly on that category's screen rather than the category list). The `cloud_sync` tab shows `SyncRepository.lastSyncError` as the failure reason, and — when that reason is an authentication failure (`SyncRepository.lastSyncAuthFailed`) — offers the connected provider a **reconnect** action in place of its reset-sync-data one; the `updates` tab auto-checks for an update when opened |
| `ShowInfoDialog(detail)` | macOS translocated warning | Shows an explanatory dialog (cause + fix) without navigating |
| `ShowInfoDialog(detail)` | A feed refresh that reached none of the feeds it covered — every one timed out or got no response at all (`RefreshCycleRunner`, via `reportRefreshOutcome`'s `isUnreachable`) — most likely offline. A feed that answered with an error (an HTTP status, 404/410, an unreadable body) does not count: checking the connection would not help, and the feed list already flags it. Coalesced, so a refresh that keeps failing stays one entry. A manual refresh that joins an automatic cycle whose refresh already ended unreachable (`RefreshCycleRunner.joinAutomaticCycle`) posts it again, since the entry may have been dismissed while that cycle synced and the joining action shows the same failure as its result | Shows an explanatory dialog (cause + fix) without navigating |
| `ShowInfoDialog(detail)` | Token save left the tokens in the plaintext file (`CloudSession`) — `TokenStorage.save()` returned `TokenSaveOutcome.PLAINTEXT_FILE`, because the OS secure credential store was unreachable or (Android) because a secure write succeeded but a stale plaintext copy could not be deleted | Shows an explanatory dialog (cause + fix) without navigating |
| `ShowInfoDialog(detail)` | Token save persisted nothing (`CloudSession`) — neither the secure store nor the plaintext fallback file accepted the write (`TokenSaveOutcome.NOT_PERSISTED`), so the account has to be connected again after a restart | Shows an explanatory dialog (cause + fix) without navigating |
| `ShowInfoDialog(detail)` | A local write the UI had handed off failed (`LocalWriteFailureReporter`, see "Local Write Failures" above) — one entry per `LocalWriteFailureKind`, coalesced, at `ERROR` level | Shows that kind's explanatory dialog (cause + fix) without navigating |
| `ResetCloudData` | `CloudDataIncompatibleException` | Dedicated inline button → confirmation dialog → archives the cloud DB under a timestamped name, then recreates it (see "Resetting (Archiving) Cloud Data" in [sync-architecture.md](sync-architecture.md)) |

`AppNotification(id, level: INFO|WARNING|ERROR, text: NotificationText, timestampMillis, action)`.
A Repository emits a notification's `text` as data (`NotificationText.FeedGone(title)`,
`NotificationText.SyncFailed(ErrorKind)`, …) and never a string; the UI rendering the row localizes it
(hardcoding is prohibited). `ShowInfoDialog`'s `detail` is likewise an `InfoDialogText`. Because both are
plain data classes/enums, `AlertKey` (level + text + action) compares them structurally.

## Error Severity and Notification Destinations (excerpt)

| Error | Auto-retry | Notification Center |
| --- | --- | --- |
| `FeedTimeoutException` / `FeedFetchException` | ✅\* | ✅\*\*\* |
| `FeedParseException` | ❌ | ✅\*\*\* |
| `CloudStorageException` | ✅\*\* | ✅ |
| `SendTooLargeException` / `CloudDownloadTooLargeException` (a sync file larger than a device accepts) | ❌ (it would fail the same way; an ordinary sync still tries) | ✅ |
| `CloudStorageFullException` (no space left in the cloud storage) | ✅\*\* (keeps failing until space is freed up; nothing is lost meanwhile, the unsent changes stay in the outbox) | ✅ |
| `SyncConflictException` | ✅ (within the sync, up to `SYNC_MAX_RETRY` tries; if it still conflicts, by a later sync\*\*) | ❌ |
| `CloudAuthException` / `SchemaVersionException` | ❌ | ✅ |
| `CloudDataIncompatibleException` (corrupt / incompatible cloud DB / constraint-violating data) | ❌ (further **automatic** syncs are suspended entirely — `SyncTrigger.AUTOMATIC` gate, see "Automatic-Sync Suspension" in [sync-architecture.md](sync-architecture.md) — until a reset or a successful manual sync) | ✅ |
| `FeedNotFoundException(isGone=true)` | ❌ | ✅ |
| A failed local write (feed list, read/star, global setting — see "Local Write Failures") | ❌ (the UI is put back; the user makes the change again) | ✅ (one coalesced entry per kind) |
| `UpdateException` (check/download/verify/install failure) | ❌ (retried only via the user clicking Retry — the Updates settings tab, or the tray/Help menu update item, which opens the Updates tab) | ❌ (surfaced there instead — and in the tray/Help menu item's label — see "In-App Update" in [background-update.md](background-update.md); only the informational "update available"/"ready to install" notices reach the notification center, via `ShowSettingsTab`/`OpenUrl` above) |

\* `FeedFetcher` retries only on an actual timeout, for `FEED_TIMEOUT_RETRY_COUNT` extra attempts — a non-timeout
`FeedFetchException` (e.g. a 5xx status) is not retried within the same fetch.

\*\* Within one `sync()` call, `repeat(SYNC_MAX_RETRY)` re-loops only on `SyncConflictException`; any other error
(including `CloudStorageException`) returns immediately. "Auto-retry" here means a later
sync — the next ordinary one, or `SyncRepository`'s own retry after a growing wait ("Retrying a Failed Sync" in
[sync-architecture.md](sync-architecture.md)) — not an in-loop retry (except the storage layer's rate-limit and transient-read retries, see "Layer-by-Layer Handling").

\*\*\* Not one entry per failed feed — the feed list already flags each failing feed. The notification center gets a single
coalesced `NotificationText.RefreshFailed` warning only when a refresh reached none of its feeds (see the next-action
table above); a refresh where some feed answered — successfully or with an error — adds nothing.

## Constants (`core/Constants.kt`, excerpt)

`SYNC_MAX_RETRY=3`, `FEED_TIMEOUT_RETRY_COUNT=1`, `SYNC_DEBOUNCE_MS=5000`,
`CONNECTION_TIMEOUT_MS=10000`, `READ_TIMEOUT_SECONDS_DEFAULT=30`, `MAX_REDIRECTS=5`,
`UPDATE_DOWNLOAD_SOCKET_TIMEOUT_MS=60000`. The file has more (e.g. `SQLITE_BUSY_TIMEOUT_MS`,
`REQUEST_TIMEOUT_MS`, `MAX_SYNC_DB_SIZE_BYTES`, `TOKEN_EXPIRY_SKEW_MS`, `OAUTH_CONNECT_TIMEOUT_MS`) — this lists the
ones most relevant to error handling and retries.
