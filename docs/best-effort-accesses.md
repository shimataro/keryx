# Best-Effort Accesses

[日本語](best-effort-accesses.ja.md)

The database accesses, and a few file and network operations, whose failure is logged (`Log.warn`) and carried on
from rather than thrown. What qualifies one is in "Exception vs Result Type" in
[error-design.md](error-design.md#exception-vs-result-type): it feeds only something cosmetic or derived, and the next
ordinary run or the user's next attempt retries it. Any other DB access propagates. A new best-effort one is added here,
with its reason.

Unless a bullet says otherwise, propagating a failure would end the app on Android and Apple; a typical cause is a
lookup that waited out the whole `busy_timeout` behind another write's lock.

- The favicon write at the end of a feed refresh (`FeedRepository.applyFavicon`). A failure leaves the
  feed without a favicon and without a "no favicon found" record, so the next refresh looks it up and
  stores it again; propagating it would cancel the whole refresh, including feeds fetched but not yet
  applied.
- The steps of startup maintenance and of the periodic refresh loop (`runMaintenanceStep`: the refresh cycle's stages, the cache cleanup, the
  update check, the index rebuild). A failure ends its own step alone and the next run does it again; propagating it would skip the
  steps after it, or end the loop for the rest of the session.
- Re-reading the articles of a failed read/star write (`HomeViewModel.revertFailedArticleWrite`, "Local Write Failures" in [error-design.md](error-design.md#local-write-failures)). The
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
- Forgetting which feeds the share extension's applied inbox entries subscribed (`SharedSubscriptionApplier`'s
  `forgetAppliedExcept`, through `KeryxSdk.forgetSharedSubscriptionsExcept`). A failure leaves those markers for the next
  run, and they are never read again, since their entries are gone; propagating it would hold back the subscriptions the
  user confirmed.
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
