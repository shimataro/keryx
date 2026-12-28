# Background Update

[日本語](background-update.ja.md)

## Platform Strategy

| Platform | Update | Implementation |
| --- | --- | --- |
| Windows / macOS / Linux | ✅ Runs reliably at the specified interval | Coroutine-based periodic loop (current) |
| Android | ✅ Roughly at the specified interval (subject to Doze/App Standby) | `WorkManager` `PeriodicWorkRequest` (current) |
| iOS | ⚠️ OS decides execution timing | `BGAppRefreshTask` (current) |

## Desktop Implementation (`desktopMain/main.kt` + `StartupTasks.kt`)

`main()` launches an app-scope coroutine that runs `backgroundUpdateLoop` (`StartupTasks.kt`), looping
at `refreshIntervalMinutes` intervals. The sketch below is abridged — per-cycle error handling and the
separately-scheduled update check are omitted. `backgroundUpdateLoop` itself is desktop-only (a plain
coroutine loop; Android's equivalent is a `WorkManager` `PeriodicWorkRequest`, see the Platform
Strategy table above and "Android Implementation" below), but what it runs each cycle is
platform-independent commonMain code, so the Android worker calls the same implementations instead of
duplicating them: `domain/RefreshCycleRunner.kt`'s `RefreshCycleRunner.run` (the refresh → new-article
notification → sync cycle — also what the manual refresh and pull-to-refresh go through, via its
`runIfIdle`; a manual refresh that finds an automatic cycle already running starts nothing but joins
it, reporting that cycle's outcome — and getting its new-article notification — through `joinAutomaticCycle`), plus `checkForUpdateAndNotify` and `maybeRebuildFtsIndex` from
`domain/StartupMaintenanceTasks.kt`.

```kotlin
while (true) {
    val minutes = settings.refreshIntervalMinutes
    delay(if (minutes <= 0) 60_000L else minutes * 60_000L)  // "Manual only" (minutes <= 0) wakes every minute
    if (minutes > 0) {
        refreshCycleRunner.run()  // One refresh cycle: refresh all feeds (ETag / Last-Modified
                                  // differential fetch), NewArticleNotifier.notifyIfEnabled(...) when
                                  // new articles arrived and notifications are enabled, then cloud
                                  // sync if CloudSession.isConnected()
    }
    maybeRebuildFtsIndex()        // Daily idle FTS rebuild heal (see below)
}
```

- The interval setting is re-read every loop, so changes take effect from the next cycle (no explicit rescheduling needed).
- Errors during update do not crash the app; they are recorded in the notification center (handled inside `FeedRepository.refreshFeed`). On Android they are additionally announced in a Snackbar — but only while the app's window actually has focus, so one raised by `FeedRefreshWorker` in the background waits and is announced once the user comes back, rather than timing out unseen. See "Notification Center" in [error-design.md](error-design.md).
- New-article notifications reach the OS through one of four platform paths, all fed by the same
  `NewArticleNotifier.trayEvents` flow (`TrayState` can only be created inside Compose's `application {}`
  scope, so a `MutableSharedFlow` bridges it), following `KeryxTray`'s own dispatch order: macOS's
  `MacTray` and Windows' `WindowsTray` both call `TrayIcon.displayMessage`, Linux with a
  StatusNotifierItem host uses `LinuxTray`'s `org.freedesktop.Notifications.Notify`, and only the
  remaining case — Linux without an SNI host — falls through to Compose's own `Tray()` composable and
  its `TrayState.sendNotification`. See "Desktop Tray" in [app-architecture.md](app-architecture.md).
- **An automatic refresh posts no new-article notification while the app is in front.** Every
  automatic cycle (the startup refresh, this loop, Android's `FeedRefreshWorker`, iOS's background
  refresh) checks `domain/AppForeground` in `RefreshCycleRunner` before notifying, and holds the
  notification back while it reads "in front" — the user is already looking at the new articles
  landing. A manual refresh (Refresh All, a pull) still notifies as before. Each UI only reports the
  state: desktop while the main window has focus (`main.kt`, from `LocalWindowInfo.isWindowFocused`),
  Android while `MainActivity` is resumed (`onResume`/`onPause`), macOS while the main window is the
  key window (`AppDelegate`), and iOS while the scene phase is `active` (`KeryxApp`) — the Apple app
  through `KeryxSdk.setAppForeground`. A settings window in front of the main window takes the focus
  (desktop) or the key status (macOS), so it counts as not in front. A process with no UI (a
  `WorkManager` or `BGAppRefreshTask` wakeup) starts as not in front. See "Refresh feedback" in
  [external-spec.md](external-spec.md) §9.

## iOS Implementation (`KeryxSdk.runBackgroundRefresh` + `appleApp/Keryx/Platform/BackgroundRefresh.swift`)

The SwiftUI app's `backgroundUpdateLoop` only runs while the process does, so iOS additionally
schedules a `BGAppRefreshTask` (`works.merc.keryx.refresh`; `UIBackgroundModes: fetch` and
`BGTaskSchedulerPermittedIdentifiers` in `project.yml`). `BackgroundRefresh.schedule` maps
`refreshIntervalMinutes` through the same `backgroundRefreshSchedule` Android uses (15-minute floor;
"Manual only" cancels the request) and sets it as the request's `earliestBeginDate`. A request is
one-shot, so it is submitted again whenever the scene moves to the background, when the setting
changes, and at the start of every background run — before waiting for the SDK to start, so a slot that ends during
a long migration does not end the chain.

The SwiftUI `.backgroundTask(.appRefresh(…))` handler calls `AppModel.runBackgroundRefresh`, which
calls `KeryxSdk.runBackgroundRefresh`: one `RefreshCycleRunner.runIfIdle` cycle (refresh, the
new-article OS notification through the same `OsNotificationPoster`, then sync if a provider is
connected). Like every automatic cycle, it holds the notification back while the app is in front —
on iOS, while the scene phase is `active` (see `AppForeground` above), which a background run never is. It does nothing before setup completes. It skips the startup sequence, the update
check and the FTS full rebuild (a background slot lasts about 30 seconds); only
`ensureIndexedIfTableAbsent` runs, which does nothing once `KeryxSdk.start` has created the table. `runIfIdle` makes it a no-op while a foreground cycle is running;
conversely, a pull or Refresh All made while this automatic cycle runs joins it and shows its outcome
(`joinAutomaticCycle`). Cancelling the task at the end of its slot cancels the shared work with it.

For the same reason `AppModel` starts `startMaintenance()` (the startup sequence and the refresh
loop) only when the scene first becomes active, not as soon as the SDK has started, which a background launch also
does (macOS, resident in the menu bar, does start it then). The refresh loop then runs only while
the app is in the foreground: `AppModel` stops it (`KeryxSdk.stopRefreshLoop`) when the scene enters the
background and the next activation restarts it with a fresh interval, so a loop timer that expires while
the OS has woken the suspended process for a background refresh cannot spend the slot on the update
check or the FTS rebuild. The startup sequence is stopped the same way if it is still running then, and the next activation reruns it from the start; once it has completed, it is not run again in that process.

**Metered networks and Low Data Mode.** A background run goes through the same `RefreshCycleRunner`
gates as every other automatic cycle (see "Network Gate" in [sync-architecture.md](sync-architecture.md)):
on cellular or tethering the sync follows the "automatic sync over mobile data" setting (by default it
exchanges changes only and is deferred once it needs a bulk transfer), and under Low Data Mode the sync
is deferred and the refresh is skipped as well. iOS has no counterpart of Android's
unmetered-network job: a sync deferred when the app was suspended happens in the next background run
or foreground sync that the network allows.

**App icon badge.** The app icon shows the total unread count (`setBadgeCount`, the same value as
macOS's Dock badge), updated while running and after each background run. It needs the
notification authorization, which the app requests whenever its "notifications" setting is on.

**Limits.** iOS decides when and how often the task runs — the setting is only a lower bound on the
delay. Force-quitting the app from the app switcher stops background runs until the next manual launch.

## Android Implementation (`androidMain/background/` + `AndroidStartupTasks.kt`)

`KeryxApplication.onCreate` calls `startBackgroundRefresh` (`background/BackgroundRefresh.kt`),
which observes `SettingsRepository.localSettings`' `refreshIntervalMinutes` for the rest of the
process's life and keeps a `WorkManager` unique periodic job (`"feed_refresh"`) in sync with it —
so a setting change takes effect immediately, with no restart needed. The mapping from the setting
to a schedule is a pure function, `domain/BackgroundRefreshSchedule.kt`'s `backgroundRefreshSchedule`
(commonMain, unit-tested — this module has no `androidUnitTest` source set to test Android-specific
classes in): "Manual only" (`<= 0`) cancels the job outright; a positive value below `WorkManager`'s
own 15-minute floor (`PeriodicWorkRequest.MIN_PERIODIC_INTERVAL_MILLIS`) is coerced up to it rather
than silently disabled. The app's own UI never offers a value below 15 minutes, so this only
matters for a hand-edited or migrated `local_settings.json`.

`background/FeedRefreshWorker.kt` (a `CoroutineWorker`, instantiated by `WorkManager`'s own
`WorkerFactory` via reflection — dependencies are resolved from `KoinPlatform.getKoin()` inside
`doWork()` rather than constructor-injected) runs exactly the same sequence desktop's
`backgroundUpdateLoop` runs each cycle: `RefreshCycleRunner.run` (the feed refresh and its
new-article notification, then — if `CloudSession.isConnected()` — `SyncRepository.sync(SyncTrigger.AUTOMATIC)`), then `checkForUpdateAndNotify` if `shouldCheckForUpdate` says it is due, then `maybeRebuildFtsIndex`.
On Android, `CloudSession` carries Dropbox and OneDrive plus — only where Play services is available —
Google Drive (see [sync-architecture.md](sync-architecture.md)'s "Google Drive on Android"), so `sync()`
is a genuine no-op when the user hasn't connected any of them, or — even when connected — while
`autoSyncSuspended` is true (a prior `CloudDataIncompatibleException` gates further
`SyncTrigger.AUTOMATIC` attempts until a reset or a successful manual sync; see
`SyncRepository.sync`'s own KDoc). A caught exception (an unexpected failure, not `sync()`'s own
`Result` type) returns `Result.retry()`, deferring to `WorkManager`'s own backoff policy; `sync()`
returning a `Result.Err` instead is handled separately — `Result.retry()` only for the category
`error-design.md`'s auto-retry table marks retryable (`CloudStorageException`), leaving the
permanent failures it marks non-retryable (`CloudAuthException`/`SchemaVersionException`/
`CloudDataIncompatibleException`) for the next regularly-scheduled run instead.

**Metered networks and Data Saver.** The periodic job keeps its `NetworkType.CONNECTED` constraint:
on a metered network the feed refresh still runs, and the sync step follows the "automatic sync over
mobile data" setting (by default it exchanges changes only and is deferred once it needs a bulk
transfer); with Data Saver on, the sync is deferred and the cycle skips its refresh too — see
"Network Gate" in [sync-architecture.md](sync-architecture.md). A user who allows the app
unrestricted data in the OS is exempt from Data Saver, and is treated as such.

**Deferred sync.** `KeryxApplication.onCreate` also calls `startDeferredSyncHandoff`
(`background/DeferredSync.kt`), which watches `SyncRepository.syncDeferredForNetwork` for the rest of
the process's life. Each time it goes up, it enqueues a unique one-time `DeferredSyncWorker`
(`"deferred_sync"`, `ExistingWorkPolicy.KEEP`, so a burst of deferrals leaves one job) constrained to
`NetworkType.UNMETERED` — or `NetworkType.CONNECTED` when the setting lets automatic sync do everything
on a metered network ("always"; `NetworkUsagePolicy.deferredSyncNeedsUnmeteredNetwork`). Only an unmetered network is
sure to let a deferral through: under "changes only" it may need a bulk transfer, and Data Saver defers on a
metered network too (switching Data Saver off lets a metered one through, but the job waits on the safe side). The effective mode is read
from `LocalSettings.effectiveMeteredSyncMode`. At startup and whenever the setting changes — whether or not a
deferral is pending, and whichever process enqueued the job — the constraint of the unfinished job is brought in
line with the setting through `WorkManager.updateWork` (`NetworkUsagePolicy.deferredSyncJobNeedsUpdate`): the job,
its enqueue time and its attempt count are kept, an attempt already running is not interrupted, and the next
attempt waits on the new constraint. The worker just runs `SyncRepository.sync(SyncTrigger.AUTOMATIC)`, which
on a network that allows it passes the network gate (and remains subject to `autoSyncSuspended`), retrying
a `CloudStorageException` as `FeedRefreshWorker` does — and also when the flag is up again afterwards
(the network turned restrictive before the gate ran, or the sync stopped before a bulk transfer, so the
sync was deferred and this job is the only one left to run it; the retry keeps the job's network
constraint). This is what syncs the pending changes once
the device reaches Wi-Fi after the app has been closed — `SyncRepository`'s own in-process waiter
covers only the time the process is alive. When the flag drops in this process (the in-process waiter took over, a sync succeeded, or
the connection was removed), the job is cancelled; a job left by an earlier process is never cancelled
at startup, since its changes have not been synced yet.

`MainActivity.onCreate` calls `runAndroidStartupTasks` (`AndroidStartupTasks.kt`) — the Android
counterpart to desktop's `runStartupTasks`, minus the macOS-specific translocation warning (which
has no Android equivalent). It runs five steps, each in isolation (`runMaintenanceStep`) so one
throwing — e.g. `maybeRebuildFtsIndex` hitting `FtsManager`'s `busy_timeout` — does not skip the rest:

1. The initial cloud sync — same gate and position as desktop's `runStartupTasks`.
2. The feed refresh and its new-article notification (steps 1 and 2 run as one sync-first
   `RefreshCycleRunner.run` cycle)
3. The cache cleanup, `cleanUpArticleCacheAfterCycle` (see below).
4. `checkForUpdateAndNotify`
5. `maybeRebuildFtsIndex`

(Steps 2, 4 and 5 are the same three maintenance functions `FeedRefreshWorker` runs — see below — minus the
sync step already covered by step 1.)

This deliberately lives in the *Activity*, not `Application.onCreate`: the latter also runs when
`WorkManager` wakes the process to run `FeedRefreshWorker`, and running the full startup sequence on
every background wakeup would duplicate the refresh/sync/update-check/FTS work the worker itself just
did. A process-local guard (`domain/MaintenanceGate`) keeps it to once per process even though `onCreate`
re-runs on configuration changes (e.g. rotation) that recreate the Activity without restarting the
process.

**The guard is set only once every step has been attempted, not before.** A call that returns early
because setup isn't finished yet, or fails, does not consume this process's only chance to run
`cleanUpArticleCacheIfDue`, which `FeedRefreshWorker` never runs itself. For the same reason the sequence
waits, rather than being skipped, while `FeedRefreshWorker` holds the maintenance lock (a worker that
started while the database was opening, say); the worker, in turn, is skipped while the sequence runs. The sequence first waits for the database to open (`AppStartup`), so
Activities recreated meanwhile are all released at once; the guard is therefore checked with the lock held.

New-article notifications reach the OS through `domain/OsNotificationSink.kt`, a `fun interface`
(`post(message: String, count: Int)`) Android binds (in `platformModule`) to
`platform/AndroidNotificationSink.kt`, a `NotificationManagerCompat` poster — a different path from
desktop's `NewArticleNotifier.trayEvents` collection (see that class's own KDoc for why: a
`WorkManager`-woken process has no guarantee a `trayEvents` collector is already attached by the
time a refresh finishes, since `trayEvents` has replay 0 and silently drops anything emitted before
a collector exists; desktop's own binding is a no-op for the same reason). An automatic refresh
(startup or `FeedRefreshWorker`) posts nothing while `MainActivity` is resumed (`AppForeground`, see
above); a `WorkManager`-woken process with no Activity reads as not in front. `AndroidNotificationSink`
guards every post on `NotificationManagerCompat.areNotificationsEnabled()`, which alone covers both
the Android 13+ `POST_NOTIFICATIONS` runtime permission and a user-level app/channel block — the
permission itself is asked for through `platform/NotificationPermission.kt`'s
`rememberNotificationPermission` (a `NotificationPermissionController` reporting `isGranted`, re-read
on resume, and the outcome of each request), driven by `ui/settings/NotificationPermissionFlow.kt`.
The user's own "notifications enabled" setting follows the permission rather than being left on
while it is refused. When Home is first shown with that setting on but the permission not granted,
`App.kt` shows an in-app explanation once; "Allow" goes on to the system request, and "Not now" or a
denial turns the setting off, so the explanation does not return on every launch. Turning the
setting on from `NotificationsTab` goes straight to the system request (the context is already
clear) and leaves the switch off if it is denied. Once a user has denied the system dialog twice
("don't ask again"), Android answers later requests with an immediate denial and no dialog, so after
any denial the tab shows a row below the switch that opens the app's notification settings in the OS
(`Settings.ACTION_APP_NOTIFICATION_SETTINGS`), where it can still be granted. Only the device-local
`local_settings.json` `notificationEnabled` is written; nothing synced changes.

The posted notification's small icon is `composeApp/src/androidMain/res/drawable/ic_stat_keryx.xml`
— a monochrome, alpha-only VectorDrawable silhouette of the Keryx logo mark (converted by hand from
`design/icons/svg/app_icon_foreground.svg`, since VectorDrawable has no `<rect>`/`<circle>`
primitives), living in `:composeApp`'s own `androidMain/res/` (a conventional AGP resource
directory generating `works.merc.keryx.app.R`, distinct from Compose Multiplatform's own
`composeResources/`) — `:composeApp` cannot depend on `:androidApp`'s resources, so this could not
live alongside the launcher icon in `androidApp/src/main/res/`. The `count` parameter passed to
`OsNotificationSink.post` is forwarded to `NotificationCompat.Builder.setNumber`, which only affects
the count shown in the launcher icon's long-press menu — **not** any digit drawn on the icon itself.
There is no Android API to set an app-icon badge count independent of an active notification (unlike
iOS's `setApplicationIconBadgeNumber`), so unlike desktop's `IconBadge.kt` (`drawUnreadBadge`, which
composites the total unread count directly onto the Dock/taskbar/window icon), Android relies
entirely on the OS's own notification dot — tied to whether a notification is currently active, not
to the unread count — plus the long-press count above. This is a deliberate asymmetry, not a gap to
close: posting one persistent, undismissable notification just to keep an icon-level badge alive
would fight Android's own notification model. See `external-spec.md` §7 for the user-facing summary.

The in-app "check for update" (`checkForUpdateAndNotify`, and the Updates settings tab) is gated on
`platform/SelfUpdateCheck.kt`'s `selfUpdateCheckSupported`, backed by
`core/UpdateDistribution.kt`'s `isSelfUpdateCheckSupported` fed this app's own installer package
name (`com.android.vending` / the legacy `com.google.android.feedback`, and the F-Droid clients —
`org.fdroid.fdroid`, `org.fdroid.basic`, `org.fdroid.fdroid.privileged`, Droid-ify, Neo Store →
disabled; anything else, including `null`, → enabled, matching desktop's always-on behavior) plus
whether the build itself allows it: the `fdroid` flavor's manifest sets the
`works.merc.keryx.SELF_UPDATE_CHECK` meta-data to `false`
(`SelfUpdateCheck.android.kt`'s `distributionAllowsSelfUpdate`), which turns the check off whichever
installer delivered that APK — F-Droid updates that build through its own client, and a GitHub
update would swap it for the `github` flavor, with Google Drive and the update check back in. This is a UX call, not a
Google Play policy requirement — Play only disallows an app replacing *itself* outside Play's own
mechanism or downloading executable code from elsewhere, neither of which this feature does — the
reason is that Play (or the F-Droid client) already updates the app, so a second, GitHub-flavored
update path next to it would only confuse the user about which one to use.

## In-App Update

Where `selfUpdateCheckSupported` offers a check at all, `domain/UpdateRepository` (a Koin `single`,
so it and any in-flight download outlive a closed settings dialog) drives it past a plain
"here's a link" into an actual download-and-install, behind one `StateFlow<UpdateState>`:
`Idle → Checking → (UpToDate | Available) → Downloading → Verifying → Ready → Installing`, with
`Failed` reachable from `Checking`/`Downloading`/`Verifying`/`Installing` (`retryFailed` branches an
`Installing`-stage failure to `retryInstall`, matching `UpdateStage`'s four values `CHECK`, `DOWNLOAD`,
`VERIFY`, `INSTALL` — see below for the one Android install failure that never reaches `Failed` at
all). Every surface that shows the update's state — the Updates settings
tab, and the one update menu item the desktop tray and the Help menu share (both resolved by
`tray/UpdateMenuEntry.kt`'s `updateMenuEntry`) — reads this same
state, so they can never disagree about what's currently true. The notification center is not one
of them: it gets only the notices `UpdateRepository` posts to it at a few moments (see below), so a
state change such as a download failure need not appear there. **No step ever runs unattended**: a
check never auto-downloads, and a downloaded file never auto-installs — download and install are
each a separate, explicit click (Updates tab button, or that menu item).

This is the Compose app's updater. The macOS release is the SwiftUI app, which updates through
Sparkle instead, or through the App Store for the Mac App Store build (see "Distribution and coexistence" in [app-architecture.md](app-architecture.md)).
On macOS, the `.app` path below — `ditto` extraction, the `codesign` and `Info.plist` checks, App
Translocation — therefore serves only the one-time move of an installed Compose app to the SwiftUI
app (whose `.zip` passes those same checks) and internal builds.

- **Which file, and what to do with it.** `UpdateChecker` parses the GitHub release's `assets[]`;
  `domain/UpdateAsset.kt`'s `selectUpdateAsset` picks the one matching this build's install form
  (never an asset GitHub hasn't finished processing, and never one with no verifiable `sha256`
  digest — see "Integrity verification" below) — `.aab` is never a candidate at all, since no
  `UpdateAssetKind` suffix ends in it. Linux is the one platform released for more than one
  architecture (`platform/PlatformOs.kt`'s `hostArchitecture`, backed by `os.arch` on desktop), so
  its asset suffix alone is picked per-architecture (`-linux-x86_64.zip` / `-linux-arm64.zip`); an
  architecture this project ships no asset for (`HostArchitecture.UNKNOWN`) makes `selectUpdateAsset`
  find nothing, the same as a release genuinely missing that asset — never a guess at the nearest
  one. macOS (arm64-only) and Windows (x86_64-only) asset names stay fixed regardless of
  `hostArchitecture`. Two more guards in `selectUpdateAsset` exist purely for hardening against a
  malformed or hostile release response, not for any legitimate release GitHub would ever serve: its
  `assetNamePattern` requires an **exact** match (`^Keryx-[A-Za-z0-9._+-]+<suffix>$`), rejecting
  rather than sanitizing a name containing `/` or `\` — load-bearing because
  `UpdateAsset.name` becomes a path element under `<cacheDir>/updates/<version>/`, so an unchecked
  name would be a path-traversal vector; and `sizeBytes` must fall in
  `1..MAX_PLAUSIBLE_UPDATE_ASSET_SIZE_BYTES` (1 GiB), guarding the free-space arithmetic above
  against overflow from an implausible reported size. `domain/UpdateInstallPolicy.kt`'s `updatePlan`
  then decides
  what an update should actually *do* with that asset, purely from the install location
  (`platform/InstallLocation.kt`'s `detectInstallLocation()` — a macOS `.app`, a Windows/Linux
  portable ZIP, a Windows MSI install, an Android sideload, …) and the already-selected asset (or
  its absence) — touching neither the network nor the filesystem itself: `SelfReplace` (replace
  files in place, then relaunch), `RunInstaller` (hand
  off to the OS's own installer), `OpenReleasePage` (this install form can't be updated in place —
  a Linux deb/rpm install, a Linux Snap install (`InstallKind.LINUX_SNAP`, detected via the `SNAP`
  environment variable snapd sets — its `/snap/keryx/<revision>/` mount is read-only, so self-replace
  is impossible there regardless of the distribution channel), macOS App Translocation, an unwritable
  install directory, no matching asset in this release), or `NotOffered` (a development run, or an
  Android build installed through Google Play). `di/AppModule.kt` resolves `InstallLocation` exactly
  once, as a Koin `single` shared by `UpdateChecker`/`UpdateRepository`/the desktop `UpdateInstaller`
  alike, rather than letting each call its own constructor-default `detectInstallLocation()` —
  `parentWritable` actually probes the filesystem (creates and deletes a temp file), so three
  independent live probes could in principle disagree with each other, and three repeats on the
  startup path would be wasted anyway. One consequence: whatever this probe read at process start
  (`translocated`/`parentWritable` in particular) is frozen for the rest of that process's life — it
  can only change across a restart, never mid-session; the asset each `check()` sees is the only
  thing in this decision that *can* legitimately change within one running process, which is exactly
  what the release-watch handling below relies on. `UpdateInstaller.canInstall(plan)` is a separate, narrower question the platform
  `actual` answers at runtime — not just "what should happen" but "is this instance currently
  allowed to" (Android's install-unknown-apps consent, most notably) — and gates whether a download
  even starts. `check()` resolves this once per found update and folds it into
  `AvailableUpdate.installable`, so the Updates tab and the tray read that instead of `plan`'s own
  `isInstallable` — a plan can call for `SelfReplace`/`RunInstaller` while the platform still
  refuses it, and both surfaces need to agree with `startDownload()`'s own gate about whether
  "Download" does anything.
- **A release with no asset yet is treated as not released here, not as `OpenReleasePage`.** The
  release workflow (`.github/workflows/release.yml`) triggers on `release: published` and attaches
  each platform's package only after that: a GitHub release is briefly visible with an empty
  `assets[]` (to re-check how long, compare a recent release's `published_at` with its assets'
  `created_at` in the GitHub Releases API) before every package lands. `UpdateChecker`
  itself doesn't special-case this — it just reports whatever `selectUpdateAsset` found (`null` in
  that window) — so `domain/UpdateInstallPolicy.kt`'s `awaitsReleaseAsset(location, asset)` is the
  one place that asks "is a missing asset here *the only reason* this install form would fall back
  to `OpenReleasePage`?" (mirroring `updatePlan`'s own `when (location.kind)`, so a new `InstallKind`
  has to answer both). Only true for a self-replaceable/installer-driven form with nothing else
  wrong (not translocated, parent writable, …); an asset that's genuinely absent for a *durable*
  reason (Linux deb/rpm, Linux Snap, an asset present but the platform refusing it — Android's
  install-unknown-apps consent) is `false` and notifies immediately.

  `domain/UpdateState.kt`'s `nextStateAfterCheck` folds a `true` verdict into the same branch as
  `UpdateStatus.UpToDate` — no `Available(installable = false)` is produced for it, so `check()`'s
  own notification block (gated on `after is UpdateState.Available`) never fires and the tray/Updates
  tab read it as "up to date" rather than "manual update available". `UpdateRepository` then starts
  (or continues) a **release watch**: `runCheck(quiet = true)` polls every `UPDATE_RELEASE_WATCH_INTERVAL_MS`
  (30 s — the observed gap is a few minutes, so this catches the asset shortly after it lands) for up
  to `UPDATE_RELEASE_WATCH_MAX_ATTEMPTS` (360, ≈3 h) attempts, tracked as a single in-memory counter
  rather than per-version — a release can also be unpublished and recreated by hand (delete the tag,
  push it again) mid-watch, so both `UpdateStatus.UpToDate` (withdrawn) and `UpdateStatus.Failed` (a
  transient network hiccup) *continue* an already-running watch instead of ending it; only an asset
  actually appearing, or the budget running out, ends one (`recordWatchOutcome`, always resetting the
  counter when it does, so a later, unrelated `UpToDate` under the normal schedule is never mistaken
  for "still watching"). `quiet` is what keeps this invisible: no `UpdateState.Checking` flash every
  30 s, and a quiet poll's own transient failure never surfaces as `UpdateState.Failed` — both are
  reserved for a check the user actually asked for. A budget exists because some combinations never
  resolve: an MSI install offered a pre-release tag, say, since `release.yml` skips `packageMsi` for
  one entirely — that environment falls back to the ordinary `updateCheckIntervalHours` schedule
  rather than polling forever, with no notification either way (there is still nothing installable
  to announce from that environment's point of view).

  `UpdateRepository`'s own `checkMutex` serializes every call to `runCheck` — a quiet poll and a
  user-triggered `check()` never have their network calls in flight at the same time, so a check
  that started earlier can never apply its (by then stale) result after a later one already did.

  `nextStateAfterCheck` also requires a `Ready` download's asset digest, not just its version, to
  still match before treating a fresh `Available` status as "the same download already in hand" —
  otherwise a release rebuilt under the same tag (a failed upload redone by hand) could hand a
  stale, already-verified file to the installer instead of fetching the rebuilt one.
- **Downloading.** Before fetching a single byte, `hasEnoughFreeSpaceForUpdate` (`UpdateRepository.kt`)
  checks the cache directory's usable space against the asset's size times `REQUIRED_FREE_SPACE_MULTIPLE`
  (3, for headroom); if it doesn't clear that bar the state goes straight to
  `Failed(UpdateException(UpdateStage.DOWNLOAD, "Not enough free disk space"))` with no network request
  made at all. `data/remote/UpdateDownloader` manually follows redirects (the shared HTTP client
  has no redirect plugin at all) against a small host allowlist — exact-match `github.com` and
  `api.github.com` (where the Releases API itself answers), plus a leading-dot-required suffix
  match against `.githubusercontent.com` (the signed-asset redirect target, e.g.
  `release-assets.githubusercontent.com`; the leading dot means `evilgithubusercontent.com` must
  never match) — re-validated at every hop, `https` only, capped at `MAX_REDIRECTS`. The file streams to a `.part`
  path under `<cacheDir>/updates/<version>/`; only once its exact size and SHA-256 both match the
  release's own values does it get an atomic rename to its final name — "the final name exists" is
  the invariant the rest of the pipeline relies on for "this file is verified". A per-request
  timeout override replaces the shared client's ordinary (much shorter) request timeout, since an
  update asset can be 100MB+. Every request goes through `prepareGet(…).execute { … }` rather than
  a plain `client.get()`, and that is load-bearing rather than stylistic: Ktor installs its
  `SaveBody` plugin by default, which reads the *whole* response body into memory before a plain
  `get()` even returns, so no progress could be reported until the transfer ended and 100MB+ would
  sit in RAM (`skipSavingBody()` is a deprecated no-op in Ktor 3.5; the streaming form is the only
  way out). Progress is throttled to once per
  whole-percent change (`shouldEmitProgress` — gated on the percentage itself, not a fixed byte
  delta, since that's the finest resolution any consumer can show and scales correctly regardless
  of asset size — a separate, coarser 5% rounding happens downstream in the tray menu label, see
  "Presentation" below), and cancelling reverts to `Available` rather than `Failed` — a
  user-requested stop is not a failure. There is no resume-from-partial: the redirect target is a
  signed URL that expires in about an hour, so a failed/cancelled download is simply restarted, not
  resumed. `check()` also sweeps `<cacheDir>/updates/` of every version except whichever one the
  current state is still using (protecting an in-progress `.part` as well as a `Ready` file), so an
  update this repository stops referencing doesn't accumulate on disk forever.
- **Installing.** The two platform `UpdateInstaller` actuals do not share an approach:
  - **Desktop** (`platform/update/DesktopUpdateInstaller.kt`):
    - **Extract, verify, stage, hand off.** Extracts a self-replace ZIP into a staging directory
      through `platform/update/ArchiveExtractor.kt` (zip-slip rejection, entry-count and byte-size
      limits — see "Why extraction sits behind a seam" below for why this is a seam at all),
      health-checks it (the executable exists; on macOS, its `Info.plist` version and its own code
      signature also match — `codesign --verify --strict --deep`), moves the extraction onto the
      same volume as the current install (so the swap is a plain rename), and hands off to a
      detached helper script (`platform/update/UpdateScriptWriter.kt`) via `ProcessLauncher`. Only
      once that hand-off has actually happened — the installer returning `Launched`, which makes
      `UpdateRepository` emit its `installLaunched` signal — does `main.kt` exit the app.
    - **Why the app doesn't exit on `Installing`.** That state is set the moment an install starts,
      while the extraction is still running, so exiting on it would kill the process before the
      script had even been written.
    - **Script shape.** Every script follows the same shape regardless of OS: wait for this
      process's PID to exit, **retreat** the running install aside (`mv`, never delete first),
      **place** the new one, **verify** it, and **roll back** to the retreated copy on any failure
      along the way — so a crash mid-swap never leaves the install directory empty.
    - **Cleanup.** Because that retreat is always a plain `mv` rather than delete-then-move,
      `DesktopUpdateInstaller` clears both the `.new` staging directory and the `.old` retreat
      directory immediately before staging a fresh attempt (a stale one from a past attempt that
      failed before the script could run would otherwise make the `mv` nest into it instead of
      overwriting it). The `extracted/` staging directory is cleared first for a different reason:
      an attempt killed *mid-extraction* leaves a partial tree, and both extractors merge into an
      existing destination rather than replacing it, so without the clear a retried install would
      blend two versions into one bundle. `cleanUpStaleSelfReplaceArtifacts` sweeps the other two
      on every startup — safe unconditionally, since reaching that line at all means the current
      `appRoot` is the live install this process is running from, which a script mid-swap never
      leaves behind.
    - **Platform routing.** A Windows MSI-installed build instead launches a script that waits out
      the PID and then runs `msiexec /i ... /passive /norestart` (WiX's fixed `upgradeUuid` makes
      this a MajorUpgrade, not a fresh install), relaunching whatever ends up at the exe path
      either way — a declined UAC prompt or a failed upgrade relaunches the previous, still-working
      install rather than leaving nothing running. A Linux deb/rpm install is never self-replaced
      at all (`updatePlan` above already routes it to `OpenReleasePage`) — running `pkexec`/`sudo`
      from a GUI with no recovery path if it fails was judged not worth the risk. A Linux Snap
      install is routed the same way, for the more basic reason that its `/snap/keryx/…` mount is
      a read-only squashfs image — there is nothing an in-app update could write to even if it
      wanted to. `release.yml`'s `package-snap` job publishes to the Snap Store once
      `SNAPCRAFT_STORE_CREDENTIALS` is configured (see `build.md`); a Store-installed snap gets
      snapd's own background auto-refresh there, independent of this app's own update path.
      `OpenReleasePage` stays the routing for every `LINUX_SNAP` install regardless of Store
      status, because a `.snap` sideloaded `--dangerous` from a GitHub Release attachment — the
      same asset — is never auto-refreshed, and `InstallLocation` has no way to tell the two apart
      at runtime.
    - **Why extraction sits behind a seam.** A **signed** macOS bundle cannot be unpacked in
      process at all: its `CodeResources` seals the 43 symbolic links in the bundled JDK's
      legal-notices directory *as links*, and `java.util.zip` exposes no way to tell a stored link
      from a regular file — it writes each one out as a file holding the link target, which fails
      the `codesign` check above every single time. macOS therefore extracts with `ditto -x -k`
      (`DittoArchiveExtractor`), preceded by `ZipExtractor.validate` so the zip-slip, entry-count
      and uncompressed-size guards still apply to an extraction `ditto` performs with no limits of
      its own — and are the only limits in play, since `ditto` itself is bounded only by a
      300-second ceiling, past which the child is force-destroyed and the install fails (rather
      than hanging) with the exit status in its reason. `validate` establishes the size bound by
      inflating every entry and discarding it, so a macOS install decompresses the archive twice
      (order of +1-2 s for a ~190MB bundle, on a path the user triggered by hand). That is
      deliberate: a local header's declared size can be absent, so reading it from the central
      directory instead would mean trusting the archive's own metadata for a bound whose whole
      purpose is to survive a crafted one, and overlapping the pass with `ditto` would give up the
      property that a rejected archive leaves nothing on disk at all.
    - **What still needs to be checked after `ditto` runs.** `validate` cannot check a stored
      link's *target* (same `java.util.zip` blind spot), so `DittoArchiveExtractor.verifyExtractedTree`
      walks the extracted tree afterwards and rejects any symlink that, resolved **through the
      filesystem**, lands outside the destination — textual resolution is not enough, since a `..`
      following another symlink collapses against the link rather than its target. `ditto` is not
      that guard (it declines to *traverse* links, not to *create* an escaping one, and exits 0
      having done so); what it does contribute is normalizing a `..` entry *name* into the
      destination, which is the only defense against something written *outside* the destination,
      where a walk that starts there cannot look. The `codesign` check is deliberately not counted
      as a defense against an *escape* at all — it inspects the bundle directory only, so an entry
      written beside the bundle is never looked at (see [SECURITY.md](../SECURITY.md)). All of this
      sits on top of the SHA-256 digest the archive already had to match.
    - **Windows and Linux.** Their app images carry no signature for a flattened link to
      invalidate, so they stay on the in-process path (`InProcessArchiveExtractor` →
      `platform/ZipExtractor.kt`, which restores the executable bit only on the entries the caller
      names). Their `legal/` links do come out of an in-app update flattened into files holding a
      relative path, which is accepted rather than overlooked: they are license text, never a path
      the app executes. The staging move has the same requirement and the same trap:
      `FileSystemExtras`'s cross-volume fallback copies with `NOFOLLOW_LINKS`, since both
      `Files.copy` and `Files.isDirectory` follow links by default and would otherwise flatten them
      right back on any install whose cache and install directory sit on different volumes.
  - **Android** (`platform/update/AndroidUpdateInstaller.kt`) streams the downloaded APK into a
    `PackageInstaller` session and commits it; the OS takes over from there (showing its own install
    confirmation, and — on success — killing this process itself, so nothing here has to). If
    `canRequestPackageInstalls()` is false when Install is clicked (declared but not yet granted, or
    revoked since the download started), the app instead opens the "install unknown apps" system
    settings screen and leaves state at `Ready` rather than failing outright, so a later click
    retries once consent is granted. `REQUEST_INSTALL_PACKAGES` is declared only in the `github`
    distribution flavor's manifest (the `fdroid` flavor omits it too and turns the check off altogether) (`androidApp/build.gradle.kts`'s `flavorDimensions` — see
    `build.md`) — not the one submitted to Google Play, both because Play policy restricts that
    permission to apps whose primary purpose is installing other apps and because Play already
    updates the app itself. The gate this drives, `canInstallAndroidApkUpdate`
    (`domain/UpdateInstallPolicy.kt`), reads the *merged manifest's* permission via
    `canRequestPackageInstalls()` rather than branching on which flavor built the running APK, since
    a `play`-flavored APK can still reach this code sideloaded outside Play (a Play Console test
    track, `bundletool`, internal distribution) and must still correctly refuse there. A terminal
    failure after the session is committed (most notably `STATUS_FAILURE_INCOMPATIBLE` — a
    signing-key mismatch between this install and the one being installed over, see `build.md`'s
    Play App Signing note) is logged but not fed back into `UpdateRepository.state`, which already
    moved to `Installing` synchronously on commit and has no channel for a later async result to
    revise it — a known, narrow UX gap this installer accepts for now rather than adding a
    cross-layer callback for a case a successful install never even reaches (the OS kills the
    process first).
- **Presentation.** Surfaced from the moment `check()` finds something, not only once it's ready:
  the single update menu item — shown identically in the desktop tray and in the application menu
  bar's Help menu, both built by `tray/UpdateMenuEntry.kt`'s `updateMenuEntry` — cycles through
  "Download update %1$s", "Downloading… N%" (a separate, coarser 5% rounding of the same underlying
  progress described in "Downloading" above — needed here specifically to avoid flooding the Linux SNI
  D-Bus menu with layout-change signals), "Verifying…", "Restart to update to %1$s", and "Update failed"
  as `state` moves (`%1$s` is the target version — see `tray_update_download`/`tray_update_restart`
  in `strings.xml`). That item is **always present**, whatever the state: `Idle`/`UpToDate` show
  "Check for updates"/"Up to date" and are the user's way to ask for a check on demand, a
  non-installable find reads "New version available", and the states with an action already in flight
  (`Checking`/`Downloading`/`Verifying`/`Installing`) are shown disabled rather than removed so the
  menu never changes shape underneath the user. While first-run Setup is showing, every state of
  the item is disabled (label unchanged) in both the tray and the Help menu, because whatever it
  does lands on the settings dialog's Updates tab and Settings never opens over Setup — the same
  gate as the Settings… item itself (`updateMenuEntry`'s `settingsReachable`; every route that
  opens Settings goes through `ui/navigation/SettingsOpenRequests.kt`). **Clicking the item always
  opens the Updates tab**, whatever it currently says, which then runs the check or the primary
  action and shows the result inline — the same place and the same feedback as the tab's own buttons,
  so an up-to-date, failed or non-installable outcome reads exactly as it does after "Check for
  updates" there, with nothing shown on the menu item beyond its label. `Idle`/`UpToDate` and a
  non-installable `Available` run a check (through `SettingsViewModel.checkForUpdate`, the same
  in-flight-guarded call as the tab's button and its check-on-open, so the two never start a second
  check between them); an installable `Available`, `Failed` (per-stage retry) and `Ready` run
  `UpdateRepository.performPrimaryAction` — see `UpdateMenuActions.kt`'s `onUpdateMenuItemClicked` and
  `tray/TrayActionPolicy.kt`'s `updateMenuAction`. A click from a hidden window brings it to front
  first. The Updates tab's own headline row follows the
  same rule — no "Download" button renders there at all for that plan, rather than a disabled one
  (see `ui-guidelines`'s "prefer disabled over hidden" carve-out, which this is: there is nothing
  *temporarily* inactive about a form the in-app installer can never handle) — replaced by the
  `settings_update_manual_only` caption underneath explaining why, plus a link to the release page
  (`LinkRow`, always present once a release is known, whether or not it's installable) as the
  manual alternative. The tab's own "Check for updates" button is a separate element entirely,
  underneath the check-interval control at the bottom of the tab — always present regardless of
  `plan`, not something the headline row's own button "falls back" to. The notification center
  gets one row per meaningful moment —
  "a new version is available" when `check()` finds one, then that same row is dismissed and
  replaced (never left to accumulate alongside it) by "ready to install" once a download finishes —
  reusing the existing `ShowSettingsTab("updates")`/`OpenUrl(releaseUrl)` actions rather than adding
  a dedicated one (see "Notification Center" in [error-design.md](error-design.md)). A download
  failure itself is deliberately **not** posted to the notification center — the tray item and the
  Updates tab (with its own "Retry" button) already surface it, and a `postNotification` call for every
  transient network hiccup would be noisier than useful.

**Integrity verification** relies entirely on the GitHub Releases API's own `assets[].digest`
(`"sha256:…"`) matching the downloaded file's own SHA-256. This detects transport corruption and a tampered download,
but **not** publisher compromise: if the GitHub account/token that produces a release were itself
compromised, the attacker-substituted asset and its digest would still match each other. See
[SECURITY.md](../SECURITY.md) for this limitation and what a stronger guarantee (e.g. a
minisign/cosign detached signature) would require.

**Conditional requests.** `ReleaseFeedSource` caches each endpoint's `ETag` in memory (one slot for
`releases/latest`, one for the `releases` list — an `UpdateChecker` instance only ever calls the one
its `currentVersion` picks, per its own KDoc) and sends it back as `If-None-Match` on the next call;
a 304 replays the cached parsed result rather than a fresh, empty-bodied response being treated as
"nothing found". This is intentionally **not** persisted to `local_settings.json` the way
`FeedFetcher`'s validators are saved in the `feeds` table (see "Feed Update Efficiency" below) —
`ReleaseFeedSource` already lives for the app's whole process lifetime as part of the
`UpdateChecker` Koin `single`, so an in-memory cache already covers what actually matters (skipping
a re-fetch/re-parse on every periodic background re-check); persisting release payloads across
restarts as well would add real complexity for the comparatively rare case of a restart landing
between two checks.

## Feed Update Efficiency

`FeedFetcher` sends `If-None-Match` (ETag) / `If-Modified-Since` (Last-Modified), and returns empty on 304 (no new articles). Updated ETag / Last-Modified values are saved in the `feeds` table.

A 304 answer is flagged as `FetchedFeed.notModified`, and `FeedRepository` then leaves the stored
validators alone, so the next poll sends the same conditional headers again. It keeps none, so that the next poll sends no
conditional headers, while a visible article of the feed that awaits its text ("Bodies" in [sync-architecture.md](sync-architecture.md))
could not take a new title or other header value the feed gave: answered 304 from then on, it would keep the old one.

Every `feeds` write on the refresh path is also guarded on the value actually changing. The
article-list query joins `feeds`, so SQLDelight re-runs it on any `feeds` write; a refresh where
nothing changed writes nothing and triggers no re-query.

`FeedRepository.refreshAll` fetches feeds' network data **concurrently** (bounded to `FEED_FETCH_CONCURRENCY` simultaneous fetches), and applies each feed's DB writes **serially**, as soon as that feed's own fetch completes — so a slow feed never holds back the articles of the feeds that have already arrived. A large subscription list therefore refreshes in roughly the time of its slowest fetches rather than the sum of every fetch. DB writes stay single-threaded — one coroutine applies them all, since the JVM SQLite driver opens a fresh connection per statement and concurrent writes could contend — and each feed's articles are committed one feed at a time, so they appear incrementally in the list as the refresh progresses. The CPU-heavy part of preparing a feed's articles — stripping each article's HTML into its search text — runs on that feed's own fetch coroutine, concurrently with the other feeds, so the single writer only reads what it needs from the DB and writes. At most `REFRESH_PENDING_APPLY_LIMIT` (twice the fetch concurrency) feeds may sit between starting their fetch and being committed — a bound separate from `FEED_FETCH_CONCURRENCY`. A fetched feed holds its parsed articles (and their prepared search text) in memory until the writer commits it, so a writer held back (waiting out a sync merge's write lock, say) pauses further fetches rather than letting a large subscription list fetch its whole contents into memory at once. A writer that keeps up never reaches the bound, so the fetch concurrency is unchanged. The search index is brought up to date once, after every feed has been applied. A feed that still has no favicon gets its lookup only after its own articles are written (under a fetch slot of its own, so it never delays them); a lookup that finds none is not repeated for that feed for `FAVICON_RETRY_INTERVAL_MS` (24 hours), remembered in the device-local settings (`faviconMissedAt`) rather than in memory, since Android starts a new process for most background refreshes and a miss kept only in memory would not stop the next one probing the site again, and a favicon found is written only while the feed is still subscribed and still has none. The returned per-feed results are still in feed order.

Each feed is also tracked in memory (`FeedRepository.refreshingFeedIds`) from the moment its refresh is requested — including while it waits for a fetch slot — until its articles are committed, whatever started the refresh — manual, pull-to-refresh, background or startup. The feed list shows it as the per-row refreshing indicator (see "Adaptive layout (width) and touch input" in [external-spec.md](external-spec.md)). It is never written to the DB, since any `feeds` write re-runs the article-list query.

## Startup Tasks (`runStartupTasks` / `runAndroidStartupTasks`)

The shared five-step maintenance sequence itself — initial cloud sync, feed refresh, cache cleanup,
update check, FTS heal — lives in one place, commonMain's `domain/StartupMaintenanceTasks.kt`'s
`runStartupMaintenance`, not duplicated per platform. Desktop's `runStartupTasks`
(`desktopMain/StartupTasks.kt`) just adds two desktop-specific steps ahead of it — warning about a
macOS-translocated app install, and cleaning up stale self-replace artifacts left behind by a
previous in-app update install — then calls `runStartupMaintenance` for the rest. Android's
`runAndroidStartupTasks` (see above) has no desktop-specific steps of its own to add; it wraps the
same `runStartupMaintenance` call in a `MaintenanceGate` (once per process, never alongside the worker: it waits for a running one) instead (see
its own KDoc for why):

1. If a cloud provider is connected, initial sync (`SyncRepository.sync(SyncTrigger.AUTOMATIC)`) —
   Dropbox / OneDrive / Google Drive on desktop; on Android the same three, with Google Drive
   only where Play services is available. Startup doesn't bypass the `SyncTrigger.AUTOMATIC` gate
   described above either: while `autoSyncSuspended` is true, this call downloads, merges and
   uploads nothing.
2. Feed refresh and its new-article notification. Steps 1 and 2 run as one `RefreshCycleRunner.run`
   cycle in `SYNC_THEN_REFRESH` order, so the gap between them still counts as busy.
3. Cache cleanup (`cleanUpArticleCacheAfterCycle`, if 24+ hours since last run). While a provider is or was
   connected during the sequence, only if a sync has received the cloud's changes in it: see "Cache Cleanup" in
   [db-schema.md](db-schema.md). A skipped cleanup is tried again at the next startup.
4. Update check on the automatic/background schedule (`checkForUpdateAndNotify`).
5. FTS full rebuild (`maybeRebuildFtsIndex`, only if 24+ hours since last run **and** idle; see below).

Separately from that five-step sequence, the FTS table is created and the rows missing from the index are inserted
once per process. It starts beside `runStartupTasks`/`runAndroidStartupTasks`, and neither waits for the other to start, except that
desktop has created the table before it starts them. They do share the index's write lock (`FtsManager.indexWriteMutex`): while
the missing rows are being inserted, a step that indexes — of a sync that received something, of the refresh, the rebuild —
waits for that to end, and the steps after it with it. The window waits for none of this:

- **Desktop.** `main.kt` creates the table (`FtsManager.createTable()`) before `application {}`, and
  launches the insertion of the missing rows (`backfillSearchIndex()`) on the app scope, beside
  `runStartupTasks` and best effort, so many of them do not hold up the first window.
- **Android.** `KeryxApplication.onCreate` instead launches `FtsManager.ensureIndexedIfTableAbsent()`
  fire-and-forget on the shared app-scope `CoroutineScope` — blocking `Application.onCreate` would
  delay every Android cold start instead of just the first window, and a search performed in the
  brief window before it completes just returns fewer/no hits rather than failing. It runs once
  the database is open through `AppStartup`, so after a failed open it waits for another: the UI's retry, or
  `FeedRefreshWorker`, which opens the database through `AppStartup.openDatabaseAndAwait()` before its
  refresh (trying a failed open again). The backfill then runs beside the worker rather than before it, so the
  worker creates the table itself before its refresh, whose indexing needs it — best effort, so a failure there
  never keeps the cycle from running (see [error-design.md](error-design.md)). If it created the table, it starts
  the backfill (`indexMissing()`) on the app scope without waiting for it, so the refresh and sync are not held up
  by a long backfill (after a sync reset, say); both run on the app scope, since once the table exists every later
  call takes the backfill as done, and stopping the worker must not stop the backfill between the two.
- **Apple.** `KeryxSdk.start` creates the table (`FtsManager.createTable()`, best effort, logged on failure),
  so it exists even for a launch whose scene never becomes active — a permission alert in front of it, say.
  `AppModel` then calls `prepareSearchIndex()` once the scene is active, which backfills the missing rows.
- **Why the cheaper variant.** `Application.onCreate` also runs on every `WorkManager` wakeup that
  starts the process to run `FeedRefreshWorker` (up to ~96 times/day at the platform's 15-minute
  minimum interval, see "Android Implementation" above) — the `indexMissing()`
  call is an `O(articles)` scan, which `ensureIndexedIfTableAbsent()` skips entirely (a single
  `sqlite_master` lookup) once the table has already been created and backfilled once.
- New articles keep getting indexed as normal through the hot-path `indexMissing()` calls in
  the `RefreshCycleRunner` refresh/sync and the daily rebuild heal below.

## Daily FTS Rebuild Heal (`maybeRebuildFtsIndex`)

Hot paths (feed refresh, sync merge) use `FtsManager.indexMissing()` to incrementally index only new articles (no full rebuild). Therefore, to resolve the staleness of existing-article indexes when body text is updated, the full rebuild is demoted to **daily idle** execution. `runStartupTasks`, each iteration of `backgroundUpdateLoop`, `runAndroidStartupTasks`, and each run of `FeedRefreshWorker` all call `maybeRebuildFtsIndex`, and `rebuildIndex()` is executed only when the `local_settings.lastFtsRebuiltAt` 24h gate and `ActivityCenter` idle state (no sync / update running, and no refresh-then-sync cycle — `refreshCycleRunning`, which also covers the gap between a cycle's refresh and its sync) are both satisfied, then `lastFtsRebuiltAt` is recorded. `'rebuild'` is atomic + `busy_timeout` wait, so running searches also do not regress to zero results. See [sync-architecture.md](sync-architecture.md) "FTS5 handling" for details.
