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

- The favicon write at the end of a feed refresh (`FeedRepository.applyFavicon`). A failure leaves the
  feed without a favicon and without a "no favicon found" record, so the next refresh looks it up and
  stores it again; propagating it would cancel the whole refresh, including feeds fetched but not yet
  applied.
- The FTS search query (`ArticleRepository.search`): a failing index returns no hits rather than an error.
- The "last synced" read for the Cloud Sync settings tab (`CloudSyncController`): UI state only.
- The search index's catch-up after a subscription (`FeedRepository.subscribeFeedTracked`'s
  `indexMissing()`). The feed and its articles are already stored, and the next `indexMissing()` indexes
  them; propagating the failure would turn a subscription that worked into an error for the caller.
- The Apple SDK's search-index setup (`KeryxSdk.start`'s `createTable()` and `prepareSearchIndex()`). A
  failure leaves search without the missing rows until the next launch or refresh creates and fills the
  table again; propagating it from `start` would be shown as the "database too new" screen.
- The selected article's body lookup (`HomeViewModel.applyHydratedSelection`). A failure — the
  lookup's connection waited out the whole `busy_timeout`, say — shows the selection's header
  (`ReaderContent.Header`) without its body, so the article list, the toolbar and the reader all stay
  on the selection, and choosing it again retries the lookup. Propagating it would end the app on
  Android and Apple, and on desktop leave the previous article in the reader under the new selection.
- The reader pager's body lookup for a page (`ArticleContentCache.request`), which loads the bodies of the
  pages either side of the one on screen. A failure — the lookup's connection waited out the whole
  `busy_timeout`, say — leaves that page without its body, and the next request for it (the page shown
  again, the selection moving) retries the lookup. Propagating it would escape the lookup's coroutine and
  end the app on Android and Apple.
- The launch-time restore of the previously selected article (`HomeViewModel`'s construction). A failure
  restores no article, as if none had been saved. A selection whose body lookup failed is saved for the
  next launch too, so a lookup that fails every time (a row too large for Android's `CursorWindow`, say)
  would otherwise throw out of the ViewModel's construction on every launch, and Home would never open.
- The liveness check of an item this ViewModel deleted that a list still shows (`DeletedItemFallback`, wired
  in `HomeViewModel` through `getFeedById` / `getTagById` / `getFolderById`). It runs when the delete's fallback
  is requested while the list still shows the item, and again whenever a list value still showing it arrives —
  right after another write or during a sync merge, when a write lock is likely held — so it can wait out the
  whole `busy_timeout`. A failure is treated as "not live": the pending selection
  fallback stays pending and the next list value decides it. Propagating it would end the app on Android and
  Apple.
  A tag, folder or feed that a list no longer shows is not believed gone while the published re-key map might be
  stale (a merge publishes it only after it commits, and another write in between re-runs the lists over the
  re-keyed rows): the map is first re-read from `ks_id_remap` (`HomeViewModel.catchUpIdRemapFromDb`), and only an
  absence that survives that falls back. That absence is judged on the list value the re-read was made for, never
  on a newer one delivered meanwhile, which can show a later re-key the re-read missed; such a newer value gets a
  re-read of its own. A failed re-read is treated the same way — undecided, the next list value
  asks again. The Compose and SwiftUI inline renames use the same catch-up before ending an edit whose row
  vanished, and `HomeViewModel.showFeedDetail` (a notification's "show feed", for both UIs) before selecting the
  feed. An article that no list, pin or selection finds any more is not dropped before the database is asked whether
  a feed merge moved it onto another id (`ArticleRepository.movedArticleIds`, read behind the same write queue as the
  check that found it missing); a moved one is carried to its new id (`HomeViewModel.remapHeldArticleIds`), since
  article re-keys are not published as a whole.
- The `ks_id_remap` read that publishes a merge's tag, folder and feed re-keys (`DeltaSync.publishIdRemapsAfterCommit` →
  `IdRemaps.publishFromDb`; `FeedRepository.publishIdRemapsAfterMerge` after a refresh's redirect merge, which
  also tells the lists in a `finally`, so a failed or cancelled publish still refreshes them). It runs right after
  the merge has committed, so it can wait out the whole `busy_timeout` behind another write lock, and what it feeds
  is only ids held outside the database (selection, expansion, `local_settings.json`). A failure is logged and
  carried on from: every write that takes a tag, folder, feed or article id resolves a stale one itself in the same
  statement, and the next merge's publish or the next launch's read catches the holders up. Propagating it would turn a merge that committed into a failed sync (and a
  reset offer for a local fault).
  The same read also runs once at startup, in the background (`IdRemaps`'s initial load, which takes
  the same lock as a publish): it must not run in the constructor, which the UI thread reaches. A failure there is
  logged, and the map stays empty with its `loaded` gate opened anyway, so nothing waits on it for good — a
  restored tag or folder selection saved under a since-moved id then falls back to All Feeds, the same as one
  whose item is gone (a feed selection is resolved from the database instead, so it is not affected), and the
  next publish or launch catches the holders up. Propagating it would end the app on Android and Apple for a
  read the holders can live without.
- Saving `local_settings.json` (`SettingsRepository.saveLoggingFailure`, the background writer behind
  `saveLocalSettings` / `mutateLocalSettings`, and the write of a re-key's rewrite). It is a file, not the
  database, and nothing waits on it: the in-memory value that the UI and `getLocalSettings` read is already
  updated, so the app behaves correctly with it, and the next save writes the latest value again. A failure is
  logged and the writer carries on — letting it escape would end the writer's loop, after which no save would
  ever reach the disk. What a failure costs is a change the next save does not overwrite, lost only if the
  process ends before any save succeeds. `SettingsRepository.flush`, which setup completion and the shutdown hook
  call because durability matters there, is not best-effort: its failure reaches its caller.
- The "last synced" read behind the long-deferral warning (`SyncRepository.warnIfDeferredLong`'s
  `lastSyncedAt()`). It runs inside the deferral lock while a deferral is recorded, and only decides whether
  `NotificationText.SyncDeferredLong` is posted. A failure is logged and skips the warning, and the next deferral
  checks again; propagating it would break recording the deferral and starting the waiter that resumes the sync.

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

Main subclasses. Most take a leading `message: String` (omitted below): `FeedFetchException(statusCode, noResponse)`,
`FeedParseException`, `FeedNotFoundException(isGone)`, `CloudAuthException`, `CloudStorageException` (and its
subclass `CloudStorageFullException`, a cloud storage with no space left), `CloudDataIncompatibleException`. A few take no `message` at all and carry a fixed
message text instead: `FeedDiscoveryException(candidates)` ("Feed links found on page"), `FeedTimeoutException`
("Feed request timed out"), `SyncConflictException` ("Sync conflict detected"),
`SchemaVersionException(localVersion, cloudVersion)`. `UpdateException(stage, message)` is the one exception with
a `message` parameter that comes *after* its other argument rather than before it, and
`NextcloudServerException(problem, message)` — a Nextcloud server address rejected before sign-in — likewise
takes its `NextcloudServerProblem` first; each problem has its own `ErrorKind` (`NEXTCLOUD_HTTPS_REQUIRED`,
`NEXTCLOUD_NOT_FOUND`, `NEXTCLOUD_UNREACHABLE`), shown in the server dialog.

There is no dedicated "invalid feed URL" exception — the subscribe path never validates a URL's syntax before
attempting to fetch it, so a malformed or unsupported URL surfaces as a `FeedFetchException` once the fetch
itself fails, same as any other fetch error.

Helper extensions: `isOk` / `isErr` / `valueOrNull` / `valueOrElse` (early-return unwrap) / `errorOrNull` / `fold` / `onOk` / `onErr` / `map`.

## Layer-by-Layer Handling

- **DataSource layer**: Converts Ktor / SQLite exceptions into `KeryxException` subclasses. Never leaks raw exceptions upward.
  - `FeedFetcher`: Distinguishes 304 / 301·308 (permanent redirect, URL update) / 302·303·307 (temporary) / 410 / 404 / 4xx / timeout (retried a fixed number of times). If the response is an HTML page, `FeedDiscovery` looks for candidates and returns `FeedDiscoveryException`. Maximum 5 redirect loop guard.
  - `DropboxStorage`: 401/403 → `CloudAuthException`, 409 (upload) → `SyncConflictException`, 409 `path/not_found` (get_metadata) → does not exist.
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
    runs a **read** (`download`, `downloadListed`, `metadata`, `list`, `authenticate`) again after 1 s, then 2 s (plus up to
    0.5 s of jitter), at most `CLOUD_TRANSIENT_MAX_RETRIES` (2) times, and only while the time spent on its failed
    attempts and the waits after them stays within `CLOUD_TRANSIENT_RETRY_BUDGET_MS` (10 s, the connect timeout).
    Retrying pays off only for a failure that comes quickly; an attempt that ran into the 10 s connect timeout or the 60 s
    request timeout is not retried. A retry that is started is not cut off at the budget — it runs under the ordinary
    timeouts, so a retried large download can finish — and so a failing read is reported, and releases the sync's
    mutex, at most about 10 s later than a single attempt's worst case: about 70 s rather than 60 s, when a retry after
    a quick failure runs into the request timeout. Rate-limit waits do not count towards that budget. A **write** is never retried this way: one that timed out or got a 5xx may already have been carried
    out, and running it again could mistake the device's own write for another device's (a revision-checked pointer
    write would see its own new revision). Its retry is the next sync's, as before. When a read gives up, or for a write,
    the failure is a plain `CloudStorageException`; the transient marker (`CloudTransientException`) never leaves
    `data/cloud`. Rate-limit and transient retries are counted separately.
  - **A full cloud storage, every provider** → `CloudStorageFullException` (`ErrorKind.CLOUD_STORAGE_FULL`, whose
    message says to free up space): Google Drive's 403 with reason `storageQuotaExceeded` (which would otherwise read
    as an authentication failure), Dropbox's 409 `path/insufficient_space`, and a 507 from OneDrive
    (`quotaLimitReached`) or Nextcloud. Dropbox reports a lost write guard with the same 409, but a full account must
    never become a `SyncConflictException`: a send takes a conflict on `create` to mean the same file is already
    there, and would commit — and drop from the outbox — changes that never reached the cloud. It is not retried
    within the operation, since waiting frees no space.
  - `DatabaseMerger.merge` classifies a merge failure from SQLite's **error code** (`SQLiteException.resultCode`,
    not message text), never from unchanged behavior alone:
    - → `CloudDataIncompatibleException` only once the cloud is confirmed as the cause: a corrupt file (once
      `quick_check` on the downloaded file finds it broken), a constraint violation from the cloud rows (once
      the local DB is ruled out — the driver reports a UNIQUE, PRIMARY KEY or NOT NULL violation by its
      extended result code, which the local DB's existing rows cannot cause, so neither check below runs
      (desktop and Apple; Android's driver exposes no extended code); its foreign-key check is clean; or,
      re-running the failed statement onward in the same transaction with foreign keys deferred, a non-FK
      constraint still fails or a new FK violation appears), a constraint violation while the downloaded file
      is migrated to the app's schema (that step touches only the downloaded file, never the local DB), or a
      foreign/legacy schema (once `validateSchema` confirms the downloaded file doesn't match
      the app's schema). A local orphan row therefore never hides a violation that comes from the cloud.
    - → left unchanged (rethrown as-is) for a transient failure, an app bug, a corrupt local DB, a failure
      caused by a foreign-key violation the local DB already held, or anything those checks couldn't confirm.
    - See "Merge Failure Classification" in [sync-architecture.md](sync-architecture.md) for the full decision table.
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
  displays, whichever route the copy came from (the button, the keyboard shortcut, the menu bar, or the article
  row's context menu). Whether a copy also needs a confirmation of the app's own is decided for both UIs by the
  shared `articleUrlCopyPlan` (`confirmInApp`); each UI carries it out in its one copy handler (Compose's
  `ui/home/ArticleUrlCopier.kt`, SwiftUI's `HomeObservable.copyArticleUrl` through `ArticleUrlCopy.perform`), not in
  the reader, so every route gets it — including a copy made while the reader isn't on screen or for a row other
  than the one it shows. See "Actions with more than one route" in
  [external-spec.md](external-spec.md#actions-with-more-than-one-route). Per platform:
  - **Desktop (the Compose app):** the ✓ is the confirmation, and nothing else is shown. Its context menu selects
    its row as it opens, so the copied article is the one the reader displays.
  - **Android:** below API 33, every copy also shows an M3 `Snackbar` ("URL copied"), one per copy at M3's default
    (short) duration — the one platform-specific exception to the no-snackbar rule above. From API 33 onward the
    OS shows its own clipboard-copy confirmation, which a Snackbar would just duplicate (`platform/PlatformOs.kt`'s
    `platformShowsOwnCopyConfirmation`). Android's second Snackbar use is `ui/home/HomeScreen.kt`'s
    `ForegroundAlertSnackbar`, described below.
  - **iOS (the SwiftUI app):** iOS shows no clipboard confirmation of its own, and the reader's ✓ is often not on
    screen (a long-pressed row is not selected, and at iPhone width the reader is not shown), so every copy shows a
    transient toast ("URL copied") at the bottom of the screen for about two seconds — above the new-articles pill
    when that pill is showing at the bottom — and VoiceOver announces it once.
  - **macOS (the SwiftUI app):** the desktop convention — no toast, and the ✓ confirms. A copy of an article the
    reader does not show (a context menu opened from the keyboard or VoiceOver does not select its row) is
    announced by VoiceOver instead.
- History is kept only for the session (not persisted to DB). Only things worth looking back at are recorded: errors and warnings, plus `INFO` for a new app version. **New articles are NOT recorded in the notification center** — `NewArticleNotifier` only feeds the OS notification (tray), because their arrival is already durably visible in the article list and the unread badges. This OS notification fires for a manual refresh ("Refresh All", a pull) always — including one that joined an automatic refresh already running (`RefreshCycleRunner.joinAutomaticCycle`), which then posts that refresh's notification, or the one it held back — and for an automatic one (startup, the periodic loop, Android's `FeedRefreshWorker`, iOS's background refresh) only while the app is not in front (`domain/AppForeground`, checked by `RefreshCycleRunner`) — a user looking at the app already sees the new articles land, so a refresh they did not ask for is not worth interrupting them over (see "Refresh feedback" in [external-spec.md](external-spec.md) §9). Either way it goes through the shared `NewArticleNotifier.notifyIfEnabled` gate (new-article count > 0 and the `notificationEnabled` setting).
- **Entry point: a row at the bottom of the feed list, always shown.** It names the notification
  center and shows the count while there is something in it; when it is empty the row shows no
  count, and opening it shows "No notifications". The count is a red pill — the same badge the drawer
  button carries — rather than the feed rows' plain number, so it never reads as one more unread
  count, and the bell takes the color of the most severe notification (the error color for a warning
  or an error, the accent color for new-version notices alone; the shared
  `presentation/home/NotificationSeverity.kt`'s `notificationBellTone`). While the Compose row holds
  keyboard focus and is highlighted, the bell takes the highlight's content color instead, since the
  severity colors cannot keep their contrast on the selection background. An alert's level is also read
  out with the row's name and count (Compose reports it as the button's state description — and on
  desktop, whose accessibility bridge does not pass state descriptions on, also in the button's
  accessible name with the row's name and count — SwiftUI as the bell's label in the combined element), so the severity does not rest on color alone. Clicking the row opens the list above it — a
  bottom sheet on Android, a sheet at an iPhone's compact width. The row is
  `ui/home/NotificationCenterRow.kt` in Compose and `NotificationCenterRow.swift` in SwiftUI. It takes
  no toolbar slot, since the history is empty most of the time, and it stays in place rather than
  appearing and disappearing, so the list above it never changes height. Where the feed list is a
  drawer (Compose's narrower widths), the count rides as a badge on the button that opens the drawer.
  Neither the article list nor `ArticleDetailPane` has an entry point of its own; the `ui-guidelines`
  skill has the exact rule.
- Background-update warnings are recorded only in the notification center (because there is no UI context), and produce **no OS notification** — the OS notification channel is reserved for new articles (see above). On Android, `ForegroundAlertSnackbar` (`ui/home/HomeScreen.kt`) therefore also announces every `WARNING`/`ERROR` in a Snackbar the moment it is raised: the footer row (or the drawer button's badge) only reaches a user already looking at it, and these alerts are raised asynchronously by `runAndroidStartupTasks` and `FeedRefreshWorker`. `INFO` is excluded (a new-version notice is not an alert). Details:
  - Already-announced bookkeeping keys on `core/AppNotification.kt`'s `AlertKey` (level + text + action), not the notification id, which `NotificationCenter.addCoalescing` mints afresh on every recurrence — so a permanently failing sync announces itself once, not once per background attempt. Both go through the same helper so they cannot drift.
  - The collector is gated on the window actually having OS focus (`LocalWindowInfo`). While the app is backgrounded, the notification shade is down, or the settings dialog (a window of its own) is open, the alert simply waits — announcing it into a window nobody is looking at would time the Snackbar out unseen and consume it for good. It is surfaced once focus returns.
  - The Snackbar's action runs the notification's own next action (see the table below), through the same `notificationRowAction` the notification center's rows use. `ResetCloudData` is announced without an action, since it must go through its own confirmation.
  - Only the newest of a simultaneous batch is announced (Material 3 shows one Snackbar at a time); the badge carries the count.
- **iOS / iPadOS announce the same alerts in a transient toast.** The sidebar holding the entry point is on screen only at an iPhone's root and can be hidden on an iPad, so a newly raised `WARNING`/`ERROR` is shown in a toast at the bottom of the screen for about four seconds (above the "URL copied" toast when both show) and spoken once by VoiceOver. It is driven by the same shared `presentation/home/NotificationAlerts` as the Android Snackbar, so a recurring alert is announced once either way. Like the Snackbar it waits while it could not be seen — the scene inactive, or the Settings sheet covering Home — and counts as announced only after it has stayed up (`AlertToastAnnouncement.swift`). Unlike the Snackbar, a newer alert does not replace one on screen: it is shown next, since `NotificationAlerts.markAlertsSurfaced(shown)` marks only the alert that was shown and older ones, leaving newer ones pending. When several are raised before the toast gets to them — while it waits, or while another toast is up — only the newest of them is shown, as with the Snackbar: `markAlertsSurfaced(shown)` marks the older ones announced with it, and the notification center's row carries the count. The toast takes no touch; the message itself and the notification center's row carry the next step. macOS shows no toast: its sidebar, with the row, is always on screen.
- **Every notification kept in the notification center carries a next action** (`AppNotificationAction`). Clicking the row runs it; only `ResetCloudData` is excluded from row-clicking (destructive) and keeps its own inline confirm button. A clickable row signals itself the same way the settings screen's `LinkRow` does (primary color + underline on hover).

| Next action | Source | Behavior |
| --- | --- | --- |
| `OpenUrl(url)` | New-version notification, when no in-app update path applies here (`UpdatePlan.OpenReleasePage`/`NotOffered` — see "In-App Update" in [background-update.md](background-update.md)) | Opens the release page in the external browser |
| `ShowFeedDetail(feedId)` | Feed gone (410) / URL changed (301/308). The 410 entry is coalesced, since a gone feed is still refreshed every cycle: it stays one entry per feed (keyed on its title, so a rename starts a new one). A URL change is reported once, as it happens | Selects that feed in the feed list (same as clicking it there). At a narrow width the feed list is a modal navigation drawer rather than a pane, and opening it unprompted would be a surprising side effect of a background notification, so this advances to that feed's article list without touching the drawer — see `ui/home/HomePaneLayout.kt`'s `paneForFeedDetail` |
| `ShowSettingsTab(tabId)` | Sync errors (`SchemaVersionException` → `updates`, everything else → `cloud_sync`); a sync deferred for the network while the last completed sync is a day old or more (`NotificationText.SyncDeferredLong`, a coalesced `WARNING` withdrawn once a sync or a reset of the cloud data completes or the deferral is cleared — see "Network Gate" in [sync-architecture.md](sync-architecture.md)) (`cloud_sync`); a new-version notification when an in-app update path applies here (`updates`) | Opens the settings dialog on that tab (on Android, directly on that category's screen rather than the category list). The `cloud_sync` tab shows `SyncRepository.lastSyncError` as the failure reason, and — when that reason is an authentication failure (`SyncRepository.lastSyncAuthFailed`) — offers the connected provider a **reconnect** action in place of its reset-sync-data one; the `updates` tab auto-checks for an update when opened |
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
| `CloudStorageFullException` (no space left in the cloud storage) | ✅\*\* (keeps failing until space is freed up; nothing is lost meanwhile, the unsent changes stay in the outbox) | ✅ |
| `SyncConflictException` | ✅ (internal) | ❌ |
| `CloudAuthException` / `SchemaVersionException` | ❌ | ✅ |
| `CloudDataIncompatibleException` (corrupt / incompatible cloud DB / constraint-violating data) | ❌ (further **automatic** syncs are suspended entirely — `SyncTrigger.AUTOMATIC` gate, see "Automatic-Sync Suspension" in [sync-architecture.md](sync-architecture.md) — until a reset or a successful manual sync) | ✅ |
| `FeedNotFoundException(isGone=true)` | ❌ | ✅ |
| A failed local write (feed list, read/star, global setting — see "Local Write Failures") | ❌ (the UI is put back; the user makes the change again) | ✅ (one coalesced entry per kind) |
| `UpdateException` (check/download/verify/install failure) | ❌ (retried only via the user clicking Retry — the Updates settings tab, or the tray/Help menu update item, which opens the Updates tab) | ❌ (surfaced there instead — and in the tray/Help menu item's label — see "In-App Update" in [background-update.md](background-update.md); only the informational "update available"/"ready to install" notices reach the notification center, via `ShowSettingsTab`/`OpenUrl` above) |

\* `FeedFetcher` retries only on an actual timeout, for `FEED_TIMEOUT_RETRY_COUNT` extra attempts — a non-timeout
`FeedFetchException` (e.g. a 5xx status) is not retried within the same fetch.

\*\* Within one `sync()` call, `repeat(SYNC_MAX_RETRY)` re-loops only on `SyncConflictException`; any other error
(including `CloudStorageException`) returns immediately. "Auto-retry" here means the next scheduled sync attempt,
not an in-loop retry. The exceptions are a rate limit and a transient failure of a read (a dropped connection, a
timeout, a 5xx), which the storage layer waits out and retries within the operation itself (see "Layer-by-Layer
Handling"); either becomes a `CloudStorageException` only once that gives up.

\*\*\* Not one entry per failed feed — the feed list already flags each failing feed. The notification center gets a single
coalesced `NotificationText.RefreshFailed` warning only when a refresh reached none of its feeds (see the next-action
table above); a refresh where some feed answered — successfully or with an error — adds nothing.

## Constants (`core/Constants.kt`, excerpt)

`SYNC_MAX_RETRY=3`, `FEED_TIMEOUT_RETRY_COUNT=1`, `SYNC_DEBOUNCE_MS=5000`,
`CONNECTION_TIMEOUT_MS=10000`, `READ_TIMEOUT_SECONDS_DEFAULT=30`, `MAX_REDIRECTS=5`,
`UPDATE_DOWNLOAD_SOCKET_TIMEOUT_MS=60000`. The file has more (e.g. `SQLITE_BUSY_TIMEOUT_MS`,
`REQUEST_TIMEOUT_MS`, `MAX_SYNC_DB_SIZE_BYTES`, `TOKEN_EXPIRY_SKEW_MS`, `OAUTH_CONNECT_TIMEOUT_MS`) — this lists the
ones most relevant to error handling and retries.
