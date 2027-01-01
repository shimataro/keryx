# Testing Conventions

[日本語](testing.ja.md)

## Structure

- `commonTest/` — Pure logic and Ktor `MockEngine` tests (parsers, fetchers, URL resolvers, OPML, Dropbox storage/auth, local settings). Runs on the desktop target, where `expect` declarations resolve to desktop `actual`s (`AppDirs` available with temp directories; `FileIO` is plain kotlinx-io), and on a Mac also natively — see the Apple targets item below.
- `desktopTest/` — Tests requiring the actual SQLDelight driver (`JdbcSqliteDriver`) (schema, article upsert, ATTACH merge). Helpers are in `DbTestSupport.kt` (`inMemoryDb()`, `fileDb()`, `insertFeed()`), in the `:testing` module so both `:shared`'s and `:composeApp`'s tests can use them. The same module also holds `HoldingDispatcher.kt`, a coroutine dispatcher that can hold dispatched blocks and release them on demand, used by controller and ViewModel cancellation tests (`OpmlTransferControllerTest`, `CloudSyncControllerTest`, `SettingsViewModelTest`) to keep a cancelled coroutine from making progress while they observe who waits for it, and `AwaitCondition.kt` (`awaitCondition` / `awaitConditionBlocking`, timing out after `AWAIT_CONDITION_TIMEOUT_MS`), which polls a condition in real time on a thread of its own (not the shared `Dispatchers.Default`, so work an earlier test left running there cannot stall it) — so it can wait for work on a real dispatcher (an HTTP engine's threads, `Dispatchers.Default`) that `runTest`'s virtual-time scheduler cannot advance; use it instead of an ad-hoc `delay`/`Thread.sleep` loop. `TestThreadDispatcher.kt` (`testThreadDispatcher(name)`) gives code under test a thread of its own, for when it needs a real thread while the test blocks waiting on it; use it (closing it after the test) rather than `Dispatchers.Default`, which the whole test JVM shares, so work an earlier test left running cannot delay it. Where the test is itself a coroutine (`runBlocking`), start the concurrent work with a plain `launch`/`async` on the test's own thread instead. This directory also contains Compose UI tests that render actual Composables (`androidx.compose.ui.test.runDesktopComposeUiTest`, no JUnit4 rule needed) (e.g. `ArticleListPaneTest.kt`). Requires the actual Skia/AWT renderer, so placed in `desktopTest` rather than `commonTest`.
- **Apple targets (`:shared` only).** `commonTest` also runs natively as `:shared:macosArm64Test` and
  `:shared:iosSimulatorArm64Test` (both part of `./gradlew build` on a Mac with Xcode; skipped on
  Linux/Windows), so a common test must not use JVM APIs — temp files go through `:testing`'s
  `tempFilePath()`/`tempFileWith()` (kotlinx-io); a test that genuinely needs the JVM belongs in
  `desktopTest`. `appleTest/` holds what only the Apple actuals can show — `AppleDatabaseTest`
  (NativeSqliteDriver, FTS5 trigram search and a real merge on the system SQLite),
  `ApplePlatformTest` (gzip, digests, files), `KeryxSdkTest`. `macosTest/` holds
  `KeychainTokenStorageTest`: Kotlin/Native runs iOS tests as a bare executable outside any app
  bundle, where no keychain exists (`errSecNotAvailable`), while on macOS it reaches the login
  keychain (under a random, cleaned-up service name, never `works.merc.keryx`). **Never let an Apple
  test reach `AppDirs.appDataDir()` unoverridden** — on macOS that is the user's real
  `~/Library/Application Support/Keryx`; pass `dataDirectory` to `KeryxSdk.start` or build the
  driver with `DatabaseDriverFactory().createDriver(dir)`.
- `androidDeviceTest/` — Instrumented tests that need Android's real, bundled SQLite or platform APIs and
  therefore cannot run as a plain JVM unit test — see `.claude/rules/android-sqlite-bundling.md`. Needs a
  connected device or running emulator. The source set exists in two modules, each with its own helper (a
  device-test source set cannot be shared across modules). There is no `androidUnitTest`/`androidHostTest`
  source set in either, since none of their Android-specific logic is JVM-testable without either a device or
  Robolectric (not currently a dependency). Each test is scoped narrowly to what is genuinely Android-specific:
  - `shared/src/androidDeviceTest/` — the database instrumented tests. New DB instrumented tests go here.
    Helpers are in `AndroidDbTestSupport.kt` (`createSchemaDbFile()`, mirroring `DbTestSupport.kt`'s
    `fileDb()` but driven through a real `AndroidSqliteDriver` so the schema is installed the same way
    production creates it).
    - `DatabaseMergerDeviceTest.kt` — the schema-version guard, the
      migration path, and merge behavior against the bundled `requery` SQLite (a native library);
      not a full port of `desktopTest`'s suites, since the merge SQL itself (`MergeSql`) is pure and already
      covered there.
    - `TransportConnectionsDeviceTest.kt`, `BodyUploaderDeviceTest.kt` — the files sync sends, with bodies beyond a
      `CursorWindow`, and that reading the live database for them locks no reader out. The former runs the scenarios of
      `TransportFixture` (`testing/src/sharedFixture`), as `DeltaExporterPlatformTest` in `commonTest` does on desktop and Apple.
    - `MergeFailureClassificationDeviceTest.kt` — exception-*class*-based failure classification (Android's
      `SQLiteException` carries no numeric result code, unlike the JDBC driver desktop's `DatabaseMerger`
      reads `resultCode` from), and the `NoOpDatabaseErrorHandler` regression (the bundled SQLite's default
      error handler deletes a database file it judges corrupt, confirmed by disassembling the AAR).
  - `composeApp/src/androidDeviceTest/` — the `androidMain`-only logic that has nowhere else to live. Helpers
    are in `AndroidTestSupport.kt` (`testContext()`).
    - `data/cloud/KeystoreTokenStorageDeviceTest.kt` — `KeystoreTokenStorage.save()`'s fallback path against
      the real Android Keystore.
    - `platform/FilePickerDeviceTest.kt` — the Storage Access Framework file picker's write-failure path
      (`ContentUriPickedFile.writeText` when no provider can open the stream).
    - `platform/AndroidAuthorizationHostDeviceTest.kt` — the lifetime of the consent-screen request slot
      `AndroidAuthorizationHost` hands to the Activity.

- `androidGms/src/test/` — plain JVM unit tests (`:androidGms:testDebugUnitTest`, part of
  `./gradlew build`): `PlayServicesGoogleDriveAuthTest.kt` — Play services' Google Drive
  authorization result, including the partially-granted consent where only some of the requested
  scopes come back. `tokenFrom` touches neither Play services nor an `AuthorizationResult`, so it
  needs no device.

- `androidApp/src/androidTest/` — Instrumented Compose UI tests that need a real Android
  application module to host `androidx.compose.ui.test.junit4.v2.createComposeRule` (e.g.
  `NativeMenuAndroidGestureTest.kt`, covering the long-press gesture policy of `nativeContextMenu`'s
  Android `actual` — including the regression where a plain `clickable` nested inside a row (e.g. a
  tag row's color dot) would fire its own tap once a confirmed long press released, before the
  claim loop moved to `PointerEventPass.Initial`; `KeryxSearchBarAndroidTest.kt`, covering `ui/common/KeryxSearchBar.kt`'s Android
  `actual`s — this is where the M3-specific risk `desktopTest` cannot exercise at all lives: the
  editable field's `SearchBarDefaults.InputField` must not clip once the font-size setting scales
  text past its 56dp minimum height, confirmed here at the largest (1.4×) setting); `KeryxSettingRowAndroidGestureTest.kt`,
  covering `ui/common/KeryxSettingRow.kt`'s Android `actual`'s toggle semantics — a `Role.Switch`/checked-state
  regression a plain visual check would not catch). `composeApp`
  itself is an Android *library* module (`com.android.kotlin.multiplatform.library`), not an
  application — its own instrumented tests (`androidDeviceTest` above) are scoped to `androidMain`-only
  logic that doesn't need a Compose UI tree, so a Compose-rendering test lives here instead, in
  the one module that is an actual Android application.

- `appleApp/KeryxTests/` — Swift Testing (`import Testing`, `@Suite`/`@Test`/`#expect`) for the
  SwiftUI app itself, distinct from `:shared`'s Kotlin `appleTest`/`macosTest` above. **A standalone
  (non-hosted) unit-test bundle** — `project.yml` declares no `dependencies: [{target: Keryx}]`/
  `TEST_HOST` for it, because a hosted bundle on a `supportedDestinations: [macOS, iOS]` target hits
  a real XcodeGen/Xcode bug where `TEST_HOST` path computation uses iOS's flat `Keryx.app/Keryx`
  layout even when building for macOS, whose bundle actually nests the executable under
  `Keryx.app/Contents/MacOS/Keryx` (see [app-architecture.md](app-architecture.md)'s "The
  `appleApp/` Xcode project"). Being host-less means these tests cannot drive `AppModel`/`HomeView`
  directly. Instead, the logic-only Swift files a test needs are listed in the test target's own
  `sources:` in `appleApp/project.yml` and tested without hosting the app — for example `Bridge/` files
  such as `OpmlTransferObservable.swift` and `SidebarModel.swift`, and
  `Home/FeedListSelectionEquality.swift` — fed fakes/known values rather
  than a running `KeryxSdk`. It does statically link
  `KeryxShared.xcframework` (`project.yml`'s own `dependencies:` for this target), so a test can also
  build and compare real Kotlin sealed-type values directly — see `FeedListSelectionEqualityTests`,
  which exercises `FeedListSelectionEquality.swift`'s own `ArticleFilter`/`FeedListRowSelection`/
  `DropBoundary` comparison and keying functions this way. Run via
  `xcodebuild -scheme Keryx -destination 'platform=macOS' test` (see
  [build.md](build.md)'s "Building the SwiftUI app").
  One macOS-only suite hosts real AppKit views without the app: `SidebarDropGuardTests` puts a `List`
  shaped like the sidebar in an offscreen window and sends it drops through a stand-in
  `NSDraggingInfo`. It checks what the sidebar's drop guard assumes about SwiftUI's internals, so a
  new SDK or macOS that changes them fails CI — see "macOS: dropping a folder between folders crashes
  inside SwiftUI" in [known-issues.md](known-issues.md).
  `SharedLinkInboxTests` drives the share extension's inbox (`Platform/SharedLinkInbox.swift`) on a
  temporary directory, forcing a share written mid-claim through its `beforeClaim` hook, a failed
  deletion through `removeItem`, and a clock set back between two shares through `now`; its
  `beforePublish` hook checks that a share keeps the sequence lock until it is in the inbox. A failed read through
  `readItem` is forced both ways: a newer share that fails is claimed by the next claim, and an older one that fails
  is dropped once the newer share has been delivered — also while the delivered mark cannot be written, and with the
  sequence file lost, after which a new share is still claimed.
  `SharedLinkInboxTests` also checks that a confirmed subscription is claimed apart from links, in share order, and is
  neither dropped by the delivered mark nor claimed again once applied. `SharedSubscriptionApplierTests` drives
  `App/SharedSubscriptionApplier.swift` with stand-ins for the inbox and the SDK, holding a subscribe on a continuation
  to force a second call during a run, and checks the fallback link's new sequence, a cancelled subscribe, a failed
  write-back, an app not yet set up, several failures written back one at a time without replacing a link waiting to be
  shown, and that the markers of entries gone from the inbox are forgotten before
  subscribing, a failure to forget them not stopping it. `SharedSubscriptionsTest` (`desktopTest`) forces the order that
  would bring an unsubscribed feed back — an entry subscribed, the feed unsubscribed, the entry applied again — and
  checks that the feed stays unsubscribed, that a failed fetch or a rolled-back write (a trigger aborting the article
  insert) leaves no marker, that a partly failed entry fetches only what failed on a retry, and that the markers outlive
  a disconnect.
  `AddFeedLinkDeliveryTests` drives the one slot shares and `feed:` links go through
  (`App/AddFeedLinkDelivery.swift`) with the app's start held back, so a share and a `feed:` link arriving in
  either order before it are both tried. `SidebarDialogStateTests` checks that each sheet, popover and alert,
  the notification center and the tag color picker included, holds a link back from the "Add feed" sheet, and
  that a color picker whose tag is gone (deleted, or re-keyed by a merge) is forgotten so it holds nothing back.

New tests are placed at the same relative path as the code under test.

## Conventions

- Framework: `kotlin.test` (`@Test`, `assertEquals`, `assertIs`, `assertTrue`, `assertFailsWith`).
  Coroutines: `kotlinx.coroutines.test.runTest`.
- HTTP: Ktor `MockEngine` + `respond(...)`. Clients are built with the same config as production DI
  (`followRedirects=false`, `expectSuccess=false`, fetcher installs `HttpTimeout`).
- Time is faked via `Clock { fixedMillis }`, scheduling via `SyncScheduler {}`.
- Merge is verified by calling `platform/DatabaseMerger.merge(...)` on two `fileDb()` instances
  (close the SQLDelight driver before merging on the raw connection). Merge-failure classification
  (a corrupt/incompatible cloud DB vs. a transient/app-side failure — see "Merge Failure
  Classification" in [sync-architecture.md](sync-architecture.md)) is verified the same way:
  `SyncMergerTest.kt`'s `mergeThrows*`/`mergeDoesNotClassify*`/`mergeRethrows*` tests call `merge`
  directly against hand-built cloud DB files (a foreign schema, a `feeds` table missing its
  `NOT NULL` constraints so it can hold data that violates the real schema, a byte-
  flipped corrupt file, a `PRAGMA user_version` newer than local), and assert the thrown exception
  type. A `feeds` table missing `UNIQUE(url)` is no longer a violation case: a folded transport file
  legitimately holds such duplicates, and `duplicateUniqueKeysInsideCloudMergeOntoTheSmallestId` checks that the merge
  records them as one feed identity and folds them onto its smallest id.
  The hand-built files must carry every column of the current schema (`articles.body_updated_at` included),
  or validation reports them as corrupt before the case under test is reached; `SyncRepositoryTest.kt` covers the cloud-file classification end-to-end through `sync()`, and `DatabaseMergerTest` the transport mode (`mergeTransport`: no local migration on the file, a newer `user_version` as `SchemaVersionException`, a missing transport table as incompatible). The decision
  itself is a pure function tested in commonTest (`MergeFailureClassifierTest`: the category verdicts and
  `mainRuledOut`'s V0 / deferred re-run / V1 cases), and each platform's `actual` — the in-transaction
  foreign-key check, the deferred re-run from the failed statement, the liveness checks, the cloud-file
  `quick_check` — is exercised against its own SQLite by `DatabaseMergerTest` (desktop), `AppleDatabaseTest`
  (Apple) and `MergeFailureClassificationDeviceTest` (Android, `androidDeviceTest`).
- `androidx.lifecycle.ViewModel` tests (depending on `viewModelScope` using `Dispatchers.Main.immediate`) must call `Dispatchers.setMain(StandardTestDispatcher())` in `@BeforeTest` and `Dispatchers.resetMain()` in `@AfterTest` (`HomeViewModelTest.kt` is the first example). If the `StateFlow` uses `SharingStarted.WhileSubscribed(...)`, the test must explicitly `collect` to start subscription, or values will not update.
- A Compose UI test that needs a real `HomeViewModel` must go through `ui/home/ComposeHomeViewModelTestSupport.kt`'s `ComposeUiTest.useHomeViewModel(driver, db) { fixture -> … }`, never a hand-rolled `try`/`finally`. `HomeViewModel`'s DB collectors use `SharingStarted.Eagerly`, and closing the driver without first `cancelAndJoin`-ing `viewModelScope` lets an already-queued continuation on the EDT resume against the closed connection — an *uncaught* exception that surfaces flakily, on whichever *other* test runs next, as `kotlinx.coroutines.test.UncaughtExceptionsBeforeTest`. `ComposeUiTest.waitForIdle()` does not help here: it only advances Compose's own test clock, it never pumps the AWT event queue.
- Classes that directly use `CloudStorage` like `SyncRepository` are verified by swapping `CloudStorage` with a hand-rolled fake (in-memory Map + rev management) instead of mocking the HTTP layer (`SyncRepositoryTest.kt`). `DropboxStorage`/`DropboxAuthManager` tests themselves mock the HTTP layer via Ktor `MockEngine` as usual.
- Combining `runTest` (virtual time) with Ktor `MockEngine`'s `HttpTimeout` or real socket I/O can cause false timeout detection and flakiness. Affected tests switch to `kotlinx.coroutines.runBlocking` (or real-time polling) (`FeedFetcherTest.kt`, `FeedRepositoryTest.kt`, `OAuthConnectFlowTest.kt`, etc.). The one safe exception is a `MockEngine` whose `MockEngineConfig.dispatcher` is the test's own `StandardTestDispatcher(testScheduler)` and whose handler answers *without suspending* (`HomeViewModelTest`'s `fetcherWith(engineDispatcher)`): the fetch then resumes on the test scheduler, so `advanceUntilIdle()` drains it deterministically. A handler that waits on a gate must keep the real IO dispatcher — in virtual time its request timeout would fire while it waits.
- **Never assert that two collectors of the same `StateFlow` observed an identical sequence.** A
  `StateFlow` is conflating: it only guarantees the latest value arrives, and intermediate values are
  dropped *per collector, independently*. A comparison of two recorded sequences therefore only holds
  on a machine fast enough that nothing got conflated for one collector but not the other — it fails
  on a slow/low-core CI runner (observed: `windows-latest`, 2 cores, in
  `UpdateRepositoryTest.everyCollectorObservesTheSameSharedStateProgression`, back when it compared
  the two lists with `assertEquals`). Assert instead that each recorded sequence is a *subsequence*
  of the one canonical progression the run emits (`assertSubsequenceOf` in that file), payloads
  included, and that both converge on the same terminal value. Two further rules go with it: wait for
  the *collectors* to reach the terminal value, not just for `flow.value` — they run on their own
  threads and lag it; and record into a thread-safe list (`CopyOnWriteArrayList`), since a plain
  `ArrayList` appended from `Dispatchers.Default` and read from the test thread has no happens-before
  edge between the two.
- **A test for a race fix forces the interleaving; it never hopes to hit the window.** A loop, a
  `delay`/`Thread.sleep`, or repeating the test until it fails proves nothing on a machine whose timing
  differs. Hold each side at the critical point and release it in the order that exposes the race: in
  `desktopTest`, with `HoldingDispatcher` and `testThreadDispatcher` (both in `testing/src/desktopMain`,
  so `desktopTest` only); in `commonTest`, with `CompletableDeferred` gates (a fake that suspends on one
  at the critical point) and a `StandardTestDispatcher`. Control *when* each side runs, never replace the
  synchronization the test is about. Confirm the test fails without the fix — a race test that passes
  either way covers nothing. A window too narrow to occur "in practice" still gets this test (see
  "Error handling and race conditions" in `.claude/CLAUDE.md`).
- **A test of a `snapshotFlow` outside a composition changes the state inside `Snapshot.withMutableSnapshot { … }`**, which
  notifies on the calling thread before it returns. A plain write followed by `Snapshot.sendApplyNotifications()` is
  flaky: once any Compose UI test has run in the same JVM, Compose's `GlobalSnapshotManager` also sends the notifications
  of every write, from the UI thread, and when it takes the change first, the test's own call returns before the flow has
  been told. It then fails only in a full run, never alone (`ReaderNeighbourHoldTest`'s `applyState`).
- A test that drives concurrent DB writes with real `Thread`s needs `fileDb()`, not `inMemoryDb()` — the latter pins every caller to one shared JDBC connection with no synchronization of its own, so two real threads can corrupt SQLDelight's transaction bookkeeping.
- **Article visibility.** Whether an article is shown is
  `(deleted_at IS NULL OR is_starred = 1 OR COALESCE(cached_at / 86400000 > deleted_cached_at / 86400000, 0))` (see "articles"
  in [db-schema.md](db-schema.md)), and every check of it goes through the shared rule: the `articles.sq` queries spell
  out the predicate, raw SQL in Kotlin uses `articleVisibleSql` and Kotlin code uses `Articles.isVisible`
  (`data/local/ArticleVisibility.kt`). Only the `.sq` side is guarded mechanically (`ArticleVisibilityQueriesTest`
  fails on a `deleted_at IS NULL` used alone outside its allow-list). Raw SQL and Kotlin code are not: neither can tell
  an article's `deleted_at` from a feed's by type, so a scan would mostly flag the feed checks. A change there that
  filters articles is covered instead by a test with a starred, deleted article (or one whose deletion a later sighting undid), which must be treated as visible —
  `FtsSearchTest`, `ArticleContentCacheTest` and `FtsManagerTest`'s
  `indexMissingAndTheDailyRebuildIndexAStarredDeletedArticle` are the examples.
- New Android Compose UI instrumented tests go in `androidApp/src/androidTest/` (`composeApp` is a
  library module, so its own instrumented tests live in the application module instead — see
  Structure above). A DB test that depends on the bundled `requery` SQLite goes in
  `shared/src/androidDeviceTest/`; any other test of `composeApp`'s `androidMain`-only logic that
  needs a device goes in `composeApp/src/androidDeviceTest/`. **There is no `androidUnitTest`/`androidHostTest` source
  set** (Robolectric isn't set up) — pure logic that happens to live in an Android-specific class
  should be extracted into `commonMain` and tested from `commonTest` instead, the way
  `domain/BackgroundRefreshSchedule.kt` (tested by `BackgroundRefreshScheduleTest.kt`) already is.

## `Result<T>` Testing Policy

Test both success (`Result.Ok`) and failure (`Result.Err`) branches; on failure, verify the specific `KeryxException` subtype (`FeedTimeoutException`, `FeedNotFoundException(isGone=…)`, `SyncConflictException`, `CloudAuthException`, `FeedDiscoveryException`, etc.).

## Execution

One test is `@Ignore`d on purpose: `ArticleReuseCrashRepro` reproduces an outstanding Compose
defect, but only against the structure `ArticleRow` had before its mitigation. Against the current row
it passes whether or not the defect is fixed, so an ordinary run of it says nothing. See
[known-issues.md](known-issues.md) for how to check whether a Compose upgrade has fixed the bug.

```bash
./gradlew :shared:desktopTest :composeApp:desktopTest
```

`:shared:desktopTest` runs up to two test classes at once, each in a JVM of its own (`maxParallelForks` in
`shared/build.gradle.kts`). So a test there must not write to a path another test may use: pass a directory of its own to
whatever takes one (`SyncRepository`'s `tempDir` and `dataDir`), or use `File.createTempFile`. Gradle hands the classes to
the two JVMs by turns, in order of name, and never splits one, so one very long class leaves the other JVM idle at the end;
that is why the simulation is in two classes whose names come next to each other.

Android has three separate instrumented suites, easy to conflate since not all of them are wired
into CI:

| Suite | Task | Covers | CI |
| --- | --- | --- | --- |
| `shared/src/androidDeviceTest/` | `:shared:connectedAndroidDeviceTest` | `DatabaseMerger` against the real bundled SQLite | ✓ every branch push (`android-instrumented-test` job, same emulator as the row below) |
| `composeApp/src/androidDeviceTest/` | `:composeApp:connectedAndroidDeviceTest` | The `androidMain`-only logic that has nowhere else to live (SAF writes, Keystore token storage, the consent-screen request slot) | ✗ local only |
| `androidApp/src/androidTest/` | `:androidApp:connectedGithubDebugAndroidTest` | Compose UI (long-press gesture, search bar) | ✓ every branch push |

The two `androidDeviceTest` suites need a connected device or a running emulator — see
[setup.md](setup.md) for how to create an AVD (`<name>` below):

```bash
$ANDROID_HOME/emulator/emulator -avd <name> -no-snapshot -no-boot-anim &
./gradlew :shared:connectedAndroidDeviceTest :composeApp:connectedAndroidDeviceTest
```

(the task name comes from AGP 9's `com.android.kotlin.multiplatform.library` plugin's own
`withDeviceTestBuilder` DSL — run `./gradlew :composeApp:tasks --all | grep -i device` if it's
renamed in a future AGP release). Of the two, only `:shared:connectedAndroidDeviceTest` is wired
into `ci.yml` (the `android-instrumented-test` job); `:composeApp:connectedAndroidDeviceTest` is not,
so it only runs locally.

`androidApp`'s own instrumented suite (Compose UI gesture tests, see `androidApp/src/androidTest/`
above) uses the regular `com.android.application` task naming instead — flavor-qualified, since
`androidApp` has `github`/`play`/`fdroid` product flavors (see `build.md`'s "Android (APK / AAB)"):

```bash
$ANDROID_HOME/emulator/emulator -avd <name> -no-snapshot -no-boot-anim &
./gradlew :androidApp:connectedGithubDebugAndroidTest
```

Only `github` runs in CI (and is the one to run locally too) — the suite doesn't exercise anything
flavor-specific: for **debug** builds, the flavors differ only in the `REQUEST_INSTALL_PACKAGES`
manifest permission, the `fdroid` self-update opt-out meta-data and whether Play services is linked (release builds also differ in signing key — see `build.md`'s "Publishing to
Google Play" — but `androidComponents` only repoints `playRelease`, never a debug variant, so that
difference is irrelevant to this debug-only suite). There is no `connectedPlayDebugAndroidTest` to
fall back to either way: `androidApp/build.gradle.kts` disables the `playDebug` and `fdroidDebug`
variants entirely (nothing debug-build-specific to exercise there that `githubDebug` doesn't already
cover — see
that file's own comment), so `connectedAndroidTest` (no flavor) now runs only `githubDebug`, the
sole remaining debug variant.

That the `github`/`play` **release** manifests differ only in that permission — and that `fdroid`
carries neither it nor anything but the `SELF_UPDATE_CHECK` opt-out — is itself checked on every
branch push, by `ci.yml`'s "Verify REQUEST_INSTALL_PACKAGES is github-only (Linux)" step: it runs
`:androidApp:processGithubReleaseManifest`/`processPlayReleaseManifest`/`processFdroidReleaseManifest`
and greps the three **merged** manifests, so the assertion holds against what AGP actually produces rather than against the flavor
source sets. Merged output is what matters here — a transitive library manifest could reintroduce
the permission into `play` without either flavor's own `AndroidManifest.xml` changing, and that is
exactly the case Google Play would reject. This check is scoped to the manifest alone; it says
nothing about (and does not need to, for its own purpose) the release variants' signing keys.

The other half of the `fdroid` flavor's contract — no Google Play services — is checked by the next
step, "Verify the fdroid flavor has no Google Play services (Linux)": it resolves
`:androidApp:dependencies --configuration fdroidReleaseRuntimeClasspath` and fails if
`com.google.android.gms`, `com.google.firebase` or `:androidGms` shows up. Reproduce it locally with
the same command and a `grep`; the `github` classpath must show them, the `fdroid` one must not.

Like `androidDeviceTest`, this is not part of `./gradlew build` — AGP's `build` lifecycle for an
application module only runs `lintAnalyzeDebugAndroidTest` (static analysis) on the `androidTest`
source set, not `compileDebugAndroidTestKotlin`/`assembleDebugAndroidTest`. A dedicated
`android-instrumented-test` job in `.github/workflows/ci.yml` runs this suite on every branch push.

Project-wide, this is on top of the three Android instrumented suites above:

- `commonTest`/`desktopTest` (run via `./gradlew :shared:desktopTest :composeApp:desktopTest` above) covers parser, fetcher redirect/304/404/410/timeout/discovery, OPML, Dropbox storage/auth, PKCE, OAuth loopback server, merge (last-write-wins / OR merge / collision guard / FK guard), schema, local settings, article upsert, URL resolver, datetime parser, Result, Repository layer (Article/Feed/Tag/Settings), CloudSession, NotificationCenter, IdGenerator, SyncRepository, the shared `presentation/` state holders every UI (including the SwiftUI app) can reuse — `HomeViewModel`, `SetupController`, `CloudSyncController`, `PreferencesController`, `OpmlTransfer`, `OpmlTransferController`, `NotificationAlerts`, `FeedListExpansion`, `SelectionReadIntents`, `DerivedStateFlow`, `computeMenuUiState`, `isDuplicateFolderName`/`isDuplicateTagName` — each tested directly in `:shared`'s own `commonTest`/`desktopTest`, right next to the production code (e.g. `CloudSyncControllerTest.kt` beside `presentation/settings/CloudSyncController.kt`), plus each UI's own thin wrapper where one exists (composeApp's `SettingsViewModel`/`NotificationCenterViewModel` delegate to the shared controllers and are tested only for that delegation plus what stays Compose-only — the in-app updater and OPML's file-picking/busy-state, e.g. `SettingsViewModel`'s OPML import/export paths: the built document/read file round-tripping through the picked path, the localized request fields reaching a `FakeFileSelector`, cancellation, and the document build/write/import work actually running on the injected dispatcher rather than the EDT)
- the Linux/macOS/Windows file-dialog backend split (`FilePickerTest` for `defaultFilePickerBackend`'s OS selection, the extension predicate agreeing with `FileNameExtensionFilter` including accepting directories, the overwrite-confirmation resolution, and dialog-owner selection)
- the feed-list drag-and-drop rewrite (`parseFeedListDragSourceKey` in `HomeCommonTest.kt` for the pure key-parsing logic; `FeedListDragTest.kt` for the real end-to-end gesture via `performMouseInput`/`performKeyInput` against actual rendered composables — dragging a feed above another and asserting the persisted order, the sub-threshold-move-still-selects case, dropping onto a folder header / a tag row, a right-click landing mid-drag not opening the context menu or aborting the drag, the ghost overlay's appear/disappear lifecycle, Escape-cancel, folder-onto-folder reordering, and a drag pushed out past the pane's horizontal bounds never resolving to a valid target or applying a drop even when it lines up with a row's height)
- the feed list's in-row rename editor (`InlineRenameValidationTest` in `commonTest` for the shared blank-is-not-an-error validation rule and `toInlineEditTarget` in `HomeCommonTest.kt`; `FeedListInlineRenameTest.kt` for the real end-to-end flow against rendered composables — F2 opening the editor and Enter committing, Escape and the "×" icon cancelling, blur committing a valid name, a duplicate folder name blocking Enter and reverting silently on blur, a blank folder name simply not committing, a blank feed title resetting `custom_title` with the feed's own title shown as the placeholder, renaming a tag leaving its color alone, the tag color dot's popover applying a color immediately both outside and during a rename, and the Feed-menu `RenameFeed` command opening the editor for the current selection)
- the metadata lines that pair a name with a timestamp (`ArticleRowMetadataTest`: a long feed title ellipsizes without eating the article card's timestamp, which stays at its full width pinned to the trailing edge; `ArticleMetaTextTest`: `articleMetaText`'s join of author and timestamp and its dropping of a null or blank author so no leading separator dangles)
- the article reader's native WebView (`ArticleWebViewHtmlTest` for `extractLinks` and the three document builders `wrapArticleHtml`/`articleNoContentHtml`/`articlePlaceholderHtml` — including every document sharing one `<style>` block and painting the theme's colors/font scale so none of them can flash a default page, the shared document's `color-scheme` declaration choosing light/dark from `ArticleHtmlTheme.surface`'s relative luminance rather than a raw channel value (with the boundary pinned on both sides, applying to the placeholder too), and no `::-webkit-scrollbar`/`scrollbar-width`/`scrollbar-color` rule ever being emitted; `ArticleDetailLoadGuardTest` for `shouldLoadArticleHtml`'s reload decision, keyed on the rendered document string rather than an article id since the placeholder/no-content states share the WebView with real articles, and for `newReaderWebViewState` handing the library no document of its own, so the reader's push is each document's only load; `ReaderWebViewReadinessTest` (desktopTest) for desktop's `isReaderWebViewReady`; `ArticleDetailPaneTest` for the reader staying composed and its measured bounds staying fixed across a selection change, plus the toolbar's disabled-rather-than-hidden treatment when nothing is selected or the selected article has no URL)
- the Android scroll indicator's pure thumb-fraction math (`ScrollIndicatorGeometryTest`: `scrollIndicatorLengthFraction`/`scrollIndicatorStartFraction` for the top/bottom/clamped-minimum-length invariants and the `Int.MAX_VALUE` "not measured yet" sentinel `ScrollIndicatorState` documents, plus `minLengthFraction`'s track-length guard) and the composable itself (`ScrollIndicatorOverlayTest`: hidden-until-scrolling then visible, the fade effect following a `ScrollableState` swap made mid-composition, and adding no node that carries semantics properties of its own — the fade-*out* timing and touch-input behavior can only be confirmed on a device or emulator, see the manual-QA section below)
- AppFont (Pango font-description parsing for the Linux UI font)
- custom URI scheme registration (`UriSchemeRegistration`'s per-OS dispatch and packaged-launcher gate, `LinuxUriSchemeRegistrar`'s desktop-entry generation including the `%u` field code, non-destructive `mimeapps.list` merge, and idempotency)
- the `.opml` file association (`LaunchArg`'s classification of an OAuth URI vs. an `.opml` path, `registerWindowsOpmlAssociation`'s ProgID registry writes, `LinuxOpmlAssociationRegistrar`'s desktop-entry generation including the `%f` field code, its shared-mime-info package XML, and idempotency, and `OpmlImporter`'s added/failed counting and folder/tag reconciliation)
- FTS (FtsManager/FtsSearch, including `indexMissing` incremental insert / non-destructive behavior, a search, a write or an interruption between two of its batches, `rebuildIndex` requiring table existence)
- the Linux SNI tray (`TrayPixmapTest` for the big-endian ARGB32 / RGBA encoders and alpha preservation, `TrayMenuModelTest` for the dbusmenu layout, `TrayMenuRevisionTest` for revision / `AboutToShow` / event dispatch, `DBusSignatureTest` for the exported D-Bus signatures)
- the Windows tray menu (`WindowsTrayMenuTest` for the built Swing widgets, their labels, their callbacks, and the forced-heavyweight popup — the AWT widgets it replaces overlap their own labels on a HiDPI Windows desktop)
- the KDE Global Menu / AppMenu (`AppMenuTreeTest` for the shared menu-tree model shape / `isMacOs` omissions / enabled-checked mirroring / the optional "Show Menu Bar" item, `AppMenuLayoutBuilderTest` for the recursive `com.canonical.dbusmenu` layout / property filtering / checkbox mapping / pre-order id stability, `AppMenuRevisionTest` for revision bump / `AboutToShow` / click dispatch / no-dedup, `AppMenuSignatureTest` for the `com.canonical.AppMenu.Registrar` wire signatures, `MenuBarVisibilityTest` for the AWT key-code map / shortcut→node matcher / visibility persistence)
- `SqliteConnectionPropertiesTest` (the production connection properties really reach every connection — foreign keys enforced, `busy_timeout` applied — which a one-off `PRAGMA` does not, since the JVM driver runs statements on any of several connections)
- `SqliteConnectionPoolTest` / `ImmediateTransactionSqliteDriverTest` (the desktop driver's kept connections: used again by any thread, never by two at once — a query inside a query included —, at most `MAX_IDLE_CONNECTIONS` kept, one anything failed on closed so that a refused `COMMIT` holds no lock, another connection's changes seen)
- `FormatTimestampTest` (pins `formatTimestamp`'s exact output, which the other timestamp assertions cannot because they derive their expected value from the function itself)
- `LazyNativePopupTest` (nothing native is built until the first right-click; not observable through a Compose UI test, where `LocalNativeWindow` is null — plus a click resolving against the entries the menu was last shown with, never the call site's later ones)
- `WindowGeometryTest` (dialog window geometry: owner-centering and the screen-bounds clamp, the auto-fit arithmetic `fitWindowSize`/`sizeMatches`, and `nextDialogFit`'s drift-correction state machine — including the regression case where a size applied behind Compose's back *after* the fit had settled must still be corrected, plus the per-target attempt cap that keeps a window manager that refuses the geometry from spinning the guard forever, and the `presentable` flag that keeps a dialog invisible until its fit has landed — including its release once that cap is spent, so a window manager refusing the geometry can never leave a dialog invisible)
- the merge/fold algebra (`SyncAlgebraTest`, over `TransportFixtures`' hand-built transport files): `MergeSql` and `ReduceSql` idempotent, commutative over every order of three files, associative over folds of folds, and merging a fold equal to merging its inputs; each field group following its own winner, ties decided by value; the article body group ranked by `body_updated_at` so a newer body wins whatever reads or stars the other side made, and a light row never erasing a body; the star and the deletion as two independent groups — a deletion, a later star and a still later unstar on three devices converging in every merge and fold order, and a star kept beside a newer deletion; the greatest `deleted_cached_at` kept whichever deletion's stamp is the later, a NULL one on either side included, and a deletion with a later sighting from three devices visible in every order. `SyncMergerTest` covers the local writes against a merge: same-millisecond stamps, a star made after a merged deletion keeping that deletion and showing the article, an unstar of a deleted row stamping an undelete, a cleanup after a merged undelete winning the deletion group, and `body_updated_at` moving only when a body column changes (never on a read, star or deletion). `FeedIdentityMergeTest` covers a star on one row and a cleanup of the other surviving a feed identity merge (sync and local), and `ArticleVisibilityQueriesTest` that every list, unread count, `aliveFlagsIn` / `idsByFeeds` and mark-all-read query shows a starred deleted article and one whose deletion a later-day sighting undid, but not one seen the same day or deleted without a `deleted_cached_at` — with a guard that fails on an `articles.sq` filter on `deleted_at IS NULL` alone outside its allow-list (`FtsSearchTest` covers search). `SchemaV3MigrationTest` covers `2.sqm` initializing `body_updated_at` from `updated_at`; `SyncCaptureTriggerTest` that a `body_updated_at` change is recorded as heavy
- cloud-data corruption/incompatibility recovery (`SyncRepositoryTest.kt`/`SyncMergerTest.kt`: constraint-violating cloud data — a NOT-NULL-violating NULL only the cloud DB's own laxer schema allowed — classified as `CloudDataIncompatibleException` alongside corrupt-file and foreign-schema cases, `SyncMergerTest.mergeDoesNotClassifyABrokenLocalSchemaAsCloudDataIncompatible` guarding the inverse, and `SyncRepositoryTest.aFailureAfterTheMergeCommittedIsNeverBlamedOnTheCloud` guarding that a post-commit `FtsManager.indexMissing()` failure — which shares the same ambiguous SQLite error code as a broken cloud schema — is never misclassified as the cloud's fault; `core/SqliteFileTest.kt` for the downloaded-bytes SQLite-header rejection symmetric with the upload-side check)
- `GoogleDriveStorage.metadataListed` (`GoogleDriveStorageTest.kt`): read by the id in the rev with no name lookup (the current version returned), `null` for a 404, a trashed file or one renamed, the name lookup for a rev without an id, and any other failure mapped
- `CloudStorage.serverNow` (each provider's storage test): the response's `Date`, also where the sync folder does not exist yet, `null` without one, and a failure mapped
- `CloudStorage.reserveCreate` and a create under its reservation (`GoogleDriveReservedCreateTest.kt`, against `DriveEmulator` — a stateful emulation of the Drive API v3 endpoints `GoogleDriveStorage` uses, served through `MockEngine`, whose KDoc cites the Google documentation each endpoint follows): `files.generateIds` called with `count=1`, `space=appDataFolder`, `type=files` and its id returned as the rev `<id>:0`; the create's metadata carrying that `"id"` (and none without a reservation) and the file created under it; `metadataListed` of the reservation `null` (404) before the create and the file after it; a create whose response was lost (the emulator carrying it out, then dropping the connection) found and read through its reservation while `files.list` still misses it; `createReserved` creating the file under the
reservation with no name lookup first, answering "in use" (Drive's 409) once a create under it landed or its file was
deleted (the emulator's documented assumption), losing to a lower-id file of the name (its own file deleted, a conflict),
and failing as a storage error otherwise; the emulator carrying out a delayed create later unless its id is in use by
then; the emulator refusing `generateIds` outside the app-data space; and Dropbox, OneDrive and Nextcloud reserving nothing, with no request
- Google Drive's resumable create (`GoogleDriveResumableUploadTest.kt`, against `DriveEmulator`): a file of 5,000,000 bytes going in one request and one a byte
  larger through a session, whole and with the long transfer timeout; an answer without the version having the file read by its id; a failure of either of
  the two requests mapped like any other (a full storage, sign-in, a 5xx, a 404, a 308) and not retried, but for a rate limit, which starts a new session; a
  session URL that is missing, relative, not HTTPS, or on another host or port refused before anything is sent to it, and never in an error's message; a lost
  answer not doubling the file; a reserved id sent with the start; and the lower id staying of two files created at once
- `CloudStorage.rename` per provider (`DropboxStorageTest.kt`/`GoogleDriveStorageTest.kt`/`OneDriveStorageTest.kt`, including the destination-conflict and absent-source cases) and `core/CloudBackupPathTest.kt` for the archive name the pre-delta migration uses (the UTC-formatted stamp and the
  archive's id, two archives of one second named apart, an id that is not a lowercase UUID refused), and
  for telling an archive name's form (`cloudBackupForm`: `CURRENT` for the `keryx-archive-<stamp>-<id>` names this
  version writes, `LEGACY` for an earlier version's `keryx-…`, its `-N` form accepted; a `keryx-archive-` name without
  a well-formed id — none, a `-N` suffix, an uppercase, short or long id — the slash form and a zero, zero-padded or
  too-long suffix rejected; the stamp not read, so a date that does not exist is still accepted; any other name
  rejected), and `isKeryxSyncFileName` there (true exactly for a transport file name, a
  retirement marker of either form, the pointer, the stub and an archive of either form; false for a user's
  `ks-notes.txt` or `keryx-notes.txt`, a bare `ks-`, and a marker or transport name whose ids are not UUIDs)
- the file-streamed cloud transfers (`StreamedDownloadTest.kt`: every provider writes a download to disk while it is still arriving; `CloudFileTransferTest.kt`: a response body written to its destination verbatim across several read chunks, a shorter payload replacing rather than appending to an existing destination file, and `FileUploadContent` streaming a file — optionally wrapped in the prefix/suffix that make Drive's `multipart/related` envelope possible — while reporting the right `contentLength`; `ContentDigestTest.kt` for the chunked SHA-256 the upload skip is keyed on, including a change in the final chunk still registering and a missing file yielding no digest rather than a false match; `SqliteFileTest.kt` for the path-based header check deciding from the first 16 bytes of a file far larger than any buffer)
- the Nextcloud provider (`data/cloud/nextcloud/`): `NextcloudUrlTest` (address normalization, table-driven: scheme added, browser URLs cut back to the base, `http://` and other schemes as HTTPS-required, credentials/query/fragment/bad hosts rejected); `NextcloudServerProbeTest` (`status.php` with `installed: true`, a 3xx not followed and counted as not-Nextcloud, no response as unreachable); `NextcloudStorageTest` (every `CloudStorage` method over `MockEngine`: Basic auth and User-Agent on each request, `If-Match` passed through verbatim, 412 as a conflict and 423 (a lock, nothing written) as a storage error at every write step, `create`'s `MKCOL` → temporary `PUT` → `MOVE Overwrite: F` and the temporary file's removal on a 412 or a failed upload, `rename`'s 412 as a storage error, a missing ETag, 401 as auth, cancellation, non-app-password or non-HTTPS credentials refused without a request, `PROPFIND` parsed whatever the namespace prefix, a member the account cannot read failing the listing only when it is a file Keryx writes — a user's `ks-notes.txt` does not, a real transport file does); `CloudStorageResponseTest` (`headerRevOrConflictOr`); `NextcloudLoginFlowTest` (404 → 200 polling, about one poll per second, the 20-minute timeout in virtual time — its `MockEngine` runs on the test scheduler, so a request in flight cannot let virtual time skip to the timeout — `LoginPageLauncher.close()` on success, failure and cancellation, non-HTTPS endpoint/page/granted server refused, the user id read from OCS and an unfinished app password revoked); `NextcloudServerControllerTest`; and the registration in `CloudSessionTest` (the Static revoke calls `DELETE core/apppassword`, `serverUrlOf`), `CloudSyncControllerTest`/`SetupControllerTest` (the `CloudConnectRequest` reaching the flow, `reconnectServerUrl`), `CloudStorageAvailabilityTest` (Nextcloud last and offered without any key), `TokenBackupExclusionTest`, `CloudProviderRowTest`/`NextcloudServerDialogContentTest`, `StringCatalogParityTest` (`InfoPlist.xcstrings`) and `KeryxSdkTest` (`openLoginPage`/`closeLoginPage`, `newNextcloudServerController`)
- the delta sync (`SyncRepositoryTest.kt`, against `SyncTestSupport.kt`'s `FakeCloudStorage` — a listing that lags,
  repeats names and keeps showing deleted files, a 404 for a missing file, create-only and revision-checked writes —
  and `SyncDevice`, one file database and repository per device; see "Sync Flow" in
  [sync-architecture.md](sync-architecture.md)):
  - The steps: the first device uploading its base before creating the pointer, a sync with nothing to do moving no
    payload (two `metadata` — the pointer and `keryx.db.gz`), a local change sent as the next delta and its outbox entries deleted, a write made while
    a delta is being sent going into the next one, a joining device merging the cloud and sending only the rows the
    cloud lacks (nothing at all when it has nothing new), a generation change making a device rejoin.
  - Classification: a malformed pointer and a corrupt, hash-mismatched or wrongly typed delta as
    `CloudDataIncompatibleException` with nothing from that sync merged (a corrupt file downloaded twice first); a
    pointer or delta of a newer format as `SchemaVersionException` advancing no cursor; a transient download failure
    retried by the next sync; a failure after the merge committed never blamed on the cloud.
  - Receiving: a delta merged and recorded once (never downloaded again), a gap in the listing stopping the cursor
    while later deltas still merge, duplicate names fetched once, a listed file gone by its download treated as not
    listed yet, someone else's files ignored, the merged articles' `search_text` and index and the listeners' poke.
  - Redundant outbox entries (`OutboxPruneTest.kt`): after a receive's merge, an entry whose row now equals the cloud's
    is dropped and one that still wins is kept and sent — for read state, a setting, a feed title, a feed-tag link,
    tag name / color, folder name, a feed's folder move (the raw assignment), and two feeds of one URL folded onto the
    canonical id (feed row and link dropped, the identity edge kept); a new article is sent light when the cloud carries
    its body and heavy, with its content, when its body stamp wins; a write between the merge and the send is sent;
    a pre-delta file absorbed by the legacy watch prunes nothing. Platform smoke tests run every table's prune
    statement — the article downgrade and the feed's raw-folder join included — through
    `DatabaseMerger.mergeTransport` on the system / bundled SQLite (`AppleDatabaseTest`, `DatabaseMergerDeviceTest`),
    all from one shared fixture (`OutboxPruneFixture`, in `testing/src/sharedFixture`), which desktop runs too.
  - Interruptions at every send step (a test hook throws, then the repository is recreated over the same database):
    before the upload (resumed under the same name), after it (committed on resume, no second file), after the commit
    (the stale saved file cleaned up, nothing re-sent), a damaged saved file (a new identity, the changes re-sent), a
    failed upload (the attempt kept).
  - Clones: a restored copy that sees the original's later delta rejoining before it sends; two copies writing the same
    `seq` unseen by each other both rejoining with nothing lost.
  - Folding and garbage collection: a fold dominating and replacing the first base, covered deltas deleted only once
    older than the grace period, a new device converging from what is left; a base listing only what its vector does
    not imply; folding skipped when the network does not allow it; a device away longer than the grace period
    fetching the bases for deltas that left no gap; a dominated base kept while its dominator cannot be confirmed; two
    devices folding at once (forced inside the other's fold) converging without deleting each other's bases.
  - Stale generations and archives (`StaleCloudFilesTest` for the pure rules — the marker name, whether a listing
    shows a generation's marker (`isRetiredIn`: any form, an earlier build's included, whatever its age, never another
    generation's), an earlier build's marker letting only its own format's files (12-digit hashes) go — a format-4 file
    and `generationMayGo` waiting for a marker of this build's form (`-v4`) —, which files are
    deletable by the server-side age, the newest of a generation's markers deciding (a reset's `ks-<old>-<new>-v4-retired.json`
    beside an older one, and a marker of unknown age keeping its generation), a transport file of unknown age still going
    by its generation's marker while an archive of unknown age stays, a retired generation also waiting for the pointer
    this sync read to be 30 days old (not a millisecond short; kept when the pointer's age is unknown — for any entry
    Drive lists — when it is listed at another revision or not at all, or with no pointer revision held), while an
    archive goes by its own age whatever the pointer — an archive sharing its name with a younger one or one of unknown
    age kept, two old ones of one name deleted once —, the 50-file cap, going on after the name the previous sync last
    tried and wrapping around (before, among, after the names, one no longer among them, none); `AgeByServerClockTest`
    and each provider's `*StorageTest` for `ageByServerClock`, the listing page's `Date` minus the file's server-side
    modification time, `null` when either is missing or unreadable, with Drive's `fields` and Nextcloud's PROPFIND
    body asking for that time; `StaleGenerationRetirementSyncTest`, `StaleCloudFilesGuardsSyncTest`, `StaleCloudFilesCapSyncTest` and `RetiredGenerationRepairSyncTest` (sharing `StaleCloudFilesSyncTestBase`) through `SyncDevice`, with `FakeCloudStorage.serverClock` as
    the server's clock): a reset placing `ks-<old>-<new>-v4-retired.json`, the retired generation going exactly 30 days after
    its marker and a `keryx-archive-…` archive 30 days after it was written, by the server's clock and
    not a millisecond before, while the devices' clocks jumping ahead deletes nothing; a generation being created
    never deleted — a different device lists it mid-reset (forced from the resetting device's `AFTER_SEND_UPLOAD`)
    with its clock 60 days ahead; an unmarked generation (an earlier version's reset) and a `keryx-…` archive of the
    earlier form kept for years, and so is a `keryx-archive-` name without an id; an archive made — by a device whose
    clock reads its very second — while another device's deletion of an old archive is under way (forced from
    `BEFORE_STALE_DELETE`, the old one already gone from the fake) named apart from it, and left in place; the current
    generation, the pointer, the stub, the markers and foreign names never
    deleted; a generation made current again with its marker left (the pointer rewritten in the fake) and replaced by a
    later reset — made before any sync, which would replace the generation itself — staying 30 days from that reset — also when that reset's own marker never arrives (its write failed
    from `BEFORE_RETIRED_MARKER` and the resetting device not syncing again), with another device keeping the
    generation until exactly 30 days after the reset's pointer write and deleting it then, and when another device
    syncs between the reset's pointer write and its marker (forced inside `BEFORE_RETIRED_MARKER`), with the only
    listed marker past 30 days in both; a device whose own generation another device's reset retired replacing it —
    not pointing at it again — when the pointer is gone, marking it as lost, with the other device rejoining and its
    change made after the reset reaching the first, also with the reset's marker removed too (the pointer
    and the marker both deleted from outside the app, so nothing in the cloud says the generation is retired); a marker the reset failed to place (failed
    from `BEFORE_RETIRED_MARKER`, a crash there followed by `restart()`, or a local I/O failure writing its temporary
    file — which neither fails the reset nor skips replacing the pre-delta file) kept in `ks_retire_confirmed` and placed
    by the next sync; a reset whose pointer write failed without a conflict dropped without a marker once the pointer
    names another generation; a confirmed retirement surviving a second reset made before any sync, both markers placed
    by the next sync — also when the first reset's write landed but its response was lost (the pointer rewritten from
    `BEFORE_POINTER_REPLACE`, the upload failed), which the second reset, replacing that generation, confirms; a
    disconnect dropping `ks_retire_confirmed`, and a malformed one dropped; a reset over an unreadable pointer marking its own generation with its own marker once its write wins — whether or not
    a pointer is known to have named it (a first device whose pointer creation lost its response,
    `queueCreateLostResponse`, the pointer's download failing through `queueDownload`) — and that generation's files
    going 30 days later; the same reset whose base upload then fails without a conflict (`queueCreate` from
    `BEFORE_SEND_UPLOAD`) marking nothing and recording no lost generation, so the pointer's generation, which another
    device joined, is not repaired by that device's next sync; a reset over a pointer naming another generation (no
    fields) receiving from its own generation first — a change of a device there that never syncs again reaching a
    device joining later — marking it as lost and receiving from it afterwards until its files may go, which they then
    do; the same reset whose receive from its own generation fails (`queueDownload`, HTTP 503 from `downloadHook`)
    failing with that error while it stays in its generation, the pointer untouched, nothing marked or recorded as lost
    and nothing recorded for the trailing receive, the next reset going through with the change received;
    a reset finding no pointer marking its generation only once the next sync reads the pointer naming the reset's, one
    whose creation only seemed to win (`queueCreateOf`, both lookups missing the pointer) marking nothing, and one whose
    generation no pointer ever named marking it as lost; a reset on Google Drive while `files.list` misses the pointer
    (`GoogleDriveRevisionCheckedWriteSyncTest`, `DriveEmulator`) replacing it in place and marking the replaced generation;
    a duplicate pointer with a larger id deleted by a sync whose listing shows both, stale deletion going on in the next
    (the same test, `DriveEmulator.listingDate` giving every listed file an age; `GoogleDriveDeleteDuplicatesTest` for
    the storage keeping the lowest id);
    a reset losing its pointer write to another device's reset (forced inside it) marking its own generation and
    joining the winner's (receiving from it first, since the winner's `"replaced"` names another generation, so its
    files go one sync after the grace period), and a first device losing the pointer's creation marking its generation, each going after
    30 days; on both of those paths a failed marker write (injected with `queueCreate`) leaving the generation in
    `ks_retire_lost` until a later sync places it — so does a conflict on the marker's `create` with no marker there,
    on both a reset's and a lost generation's marker, while a conflict over a marker already there counts as placed —, the first device not pointing at its lost generation while it is
    recorded even with the pointer gone — also once its marker is placed but not listed yet (`listingDelay`), and while a
    pointer create would pass (Drive's duplicate pointer, also in `StaleCloudFilesGuardsSyncTest`'s two-pointer case),
    starting a fresh generation instead (its marker tried again under the same name, so no second marker), the record
    kept until the sync after the device left it, and the fresh generation left as lost in turn for the other device's
    created pointer —; a first device
    stopped after its base (a crash from `AFTER_SEND_COMMIT`) or in the middle of it (from `AFTER_SEND_UPLOAD`) and
    finding another device's pointer marking its generation as it joins that one, while one that sent nothing is
    marked as lost all the same when that pointer was created where none was (a harmless marker of a generation
    without files), also when it is a reset's whose `"replaced"` names another generation, and a generation a pointer named (replaced by another device's
    reset) gets no fixed-form marker; a disconnect dropping the record, and a malformed record dropped; a pointer
    naming a retired generation replaced by the next sync (`RetiredGenerationRepairSyncTest`): the reported case — the
    generation's files deleted and the pointer re-created naming it — after which the device left in it rejoins with a
    full send and its unreceived change reaches the other device, with no further replacement; no repair for an unmarked
    generation whose base only the listing lag hides; the repair receiving from the retired generation first — a change
    of a device that never syncs again reaching the new generation, the pointer carrying `"replaced":null`, no marker
    placed and no pending record left, and the generation recorded for receiving afterwards, which its receipt retires; a sound
    generation recorded as lost only because the pointer looked absent twice in one sync (`metadataHook` queueing two absent
    lookups, another device's change forced inside the first leaving's `BEFORE_LEAVING_JOIN`), its change kept by the
    repair's receive, and the repair placing no retirement marker for that generation, which it left after receiving
    from it: it waits in `ks_retire_after_receive` and the next sync's receipt naming the repair's generation retires it,
    settling every record that kept it waiting; a repair over unusable data replacing the generation all the
    same with no reset offered, what it did not receive arriving through receiving afterwards; one whose receive's download
    fails failing the sync, the next one receiving the file and repairing (`RefusedDownloadSyncTest`: a file refused for a
    day no longer holds a generation being left, repaired or reset, nor the other files of one already left); a repair over a delta of
    a newer transport schema failing the sync with `SchemaVersionException` instead, nothing written and the device
    still in the generation; a receive stopped before
    a base download when the network turns metered after the repair's own gate (`FakeCloudStorage.listHook`), with
    nothing written and the pointer and the device's generation unchanged; two devices repairing at once (one's whole sync forced inside the
    other's `BEFORE_POINTER_REPLACE`) settling on one winner, the loser marking its own generation and keeping no pending
    record (its lost generation stays in `ks_retire_lost` until its next sync, in the winner's generation); two repairs at
    once on Google Drive whose pointer writes both pass (the later one overwriting the earlier unnoticed,
    `FakeCloudStorage.skipNextRevisionCheck`; the earlier repair, a join of its generation and a change sent there forced
    from the same hook), the later pointer naming no replaced generation, so the earlier repair's device
    receives the change from its generation before moving and retires it by its receipt, and a device joining later gets the change
    though its sender never synced again; a pointer re-created once more repaired again; an automatic sync on a metered network stopping before the
    repair with the cloud untouched (and the next one there not listing at all), then repairing once unrestricted; a
    generation known to be retired only from `ks_retire_lost` repaired; a lost
    generation whose marker the same sync places, hidden from that sync's listing (`listingDelay`), kept in
    `ks_retire_lost` while the pointer names it — so repaired rather than rejoined — and forgotten by the sync after; the replaced generation kept until
    exactly 30 days after the repair's pointer write while its only listed marker is long past 30 days (a repair places none), the sync in which they may go ending the device's receiving from them and the next deleting them; and a repair's pointer write failing without a conflict failing the sync, the next sync dropping the
    pending record and repairing again; at most 50 deletions per sync, the next sync going on after the last name tried, so names
    whose delete keeps failing at the start of the order do not keep the rest from being deleted; nothing deleted from a listing that reports no server-side age at all (neither the
    markers' nor the archives'). Guards and costs carried
    over: nothing deleted when the pointer's revision changes or its re-read fails or finds it gone (forced through
    `metadataHook`) — and after a rewrite, the retired generation waiting 30 days from it —, while folding is not allowed, by a sync deferred for the network before a base download or a
    full send, or by a sync that fails before its end; a failed delete not failing the sync; no extra request when
    there is nothing to delete, one pointer read more when there is; a device left in a generation since deleted
    rejoining with its unsent change and losing nothing; a device that did not reset deleting too, and two devices
    deleting the same files (one forced inside the other's deletion) both succeeding; a deleted file still listed
    deleted again; and a sync cancelled at its second deletion leaving the rest for the next sync. With no pointer, a
    device that has a generation of its own replacing it rather than pointing at it
    (`PointerAbsentReplacementSyncTest`): a pointer removed from a sound generation — the generation replaced and marked
    as lost, the other device rejoining with a change it had not sent, everything converging, quiet afterwards; a change
    only the left generation holds (its device sending a delta and never syncing again) received before the
    replacement, so it is in the replacing device and — after the left generation's files are deleted 30 days later —
    reaches a device joining the new generation; a left generation with every base and a delta before the last one
    gone still received from past the gap and replaced; a receive from it that fails (a queued download error) failing
    the sync with nothing written to the cloud, the device still in its generation and nothing recorded, the next sync
    receiving and replacing; an unusable delta planted in it (not gzip) instead stopping the receive and the generation
    left all the same — retired by its receipt, replaced, no cloud-data reset offered and automatic syncs not suspended — with what
    earlier syncs merged from it kept and what the stopped receive fetched (another device's later change) merged
    instead by the trailing receive of the same sync, which fetched it before the unusable file,
    that device leaving for the created pointer the same way and bringing its change along, and a valid delta whose name
    sorts after the unusable one — never recorded as seen, since the stopped receive did not settle it — received by
    the leaving device's next trailing receive and reaching every device; the replacement's full send failing (`queueCreate`
    from `BEFORE_SEND_UPLOAD`): no marker or receipt is placed, since the receipt waits for a send, the left generation
    stays in `ks_retire_lost`, and the next sync creates a new generation and places the receipt after its send. A device
    leaving its generation for a created pointer after receiving another device's change from it, stopped right before its
    full send's upload (`BEFORE_SEND_UPLOAD`): no marker or receipt of the left generation, of any form, exists; after a
    restart the next sync's step 1 places none before its send either, and the receipt naming the current generation is
    placed once the send has carried the change, the lost record going with it. The same device, with another device's
    reset forced inside its `BEFORE_SEND_UPLOAD` so its send goes into the generation the reset discards: the left
    generation gets no retirement marker and no receipt that counts, may not go once the grace period has passed, and a
    device joining the reset's generation takes it up as an orphaned generation and receives the change from it. A first
    device stopped after its base upload (`AFTER_SEND_UPLOAD`) or commit (`AFTER_SEND_COMMIT`) making a new generation and
    retiring the interrupted one with its receipt, which a second device joins; two devices replacing at once (one's whole
    sync forced inside the other's `BEFORE_POINTER_CREATE`) settling on one winner, the generation they left retired by a
    receipt, the loser's own new generation marked as lost (and retired by its receipt once left) and no pending record
    left; an automatic sync on a metered network stopping before the replacement with the cloud and the
    device's generation untouched, replacing once unrestricted; and a pointer the name lookup misses once (a queued
    `metadata` answer, Google Drive's lag) read through its known revision (`metadataListed`) — no replacement, the sync
    receiving as usual — or, rewritten meanwhile by another device's reset, read and joined; and that check failing
    (`queueMetadataListed`) failing the sync with nothing uploaded and the generation unchanged. A device that has sent
    nothing into its generation (its full send deferred by the network turning metered during the join's base
    download) still receiving another device's last change from it before replacing it, marking it and creating a
    pointer that carries `"created":true`, the change reaching a device joining later. Leaving for a created pointer: a
    device that missed a reset while offline finds the pointer and the reset's marker removed and replaces its old
    generation; a device in the reset's generation, into which a third device sent a change and stopped, receives that
    change before rejoining, marks the reset's generation as lost, and every device — one joining later included —
    ends with it, also after the reset's generation's files are deleted 30 days later. A reset's pointer, which carries
    no `"created"`, joined without receiving from the replaced generation and with only the reset's marker. On the
    created-pointer path, a failed receive (a download error queued from `downloadHook` on the left generation's first
    file) failing the sync with nothing written and nothing recorded, the next sync receiving and rejoining; an unusable
    delta in the left generation stopping the receive instead, the device marking it and rejoining with no reset offered,
    the changes that receive would have merged arriving through the same sync's trailing receive, which fetched them
    before the unusable file, and a valid delta sorting after the unusable one received by
    its next sync; an
    automatic sync on a metered network stopping before the receive with the cloud and the device untouched; and a stop
    after the left generation is recorded and before the join (a crash from `BEFORE_LEAVING_JOIN`) taken up by the
    next sync, which receives again and rejoins. A pointer creation whose outcome is unknown (`ks_pointer_pending`,
    with `FakeCloudStorage.reservesCreates` reserving as Google Drive does): a first device's creation that lands with
    its response lost (`queueCreateLostResponse`), joined by a second device that sends into it, then missed once by
    the name lookup — found through the reservation, the first device staying in its generation with no marker and
    receiving the change, the second going on there; a creation that never reached the cloud (`queueCreateOf`) not
    found through the reservation (404) and sent again under it (`createReserved`), the pointer created for the device's
    generation, which it keeps; a creation the server carries out only after that check (`queueCreateDelayed`, landed by
    `landDelayedCreates`) settled the same way, the late request then creating nothing, a second device joining and
    nothing replaced later; the late request landing just before the creation is sent again (`createReservedHook`),
    which then finds the reservation in use and reads the pointer through it; a pointer created and then removed from
    outside the app, sent again, in use, still absent, and replaced; a failed resend (`queueCreateReserved`) failing
    the sync with nothing written and the record kept, the next sync settling it; a reset's pending creation sent again
    without `"created"` and with the same `"replaced"` (recorded in `ks_pointer_pending` with the reservation), another
    device joining without marking its own generation; a reset by a device never in a generation, with no pointer,
    recording its `"replaced":null` as `null` and sending it again so; a record that cannot be read (the earlier
    two-field form, a `created` field other than `0`/`1`, a `replaced` field that is no generation id, no separator)
    dropped with nothing sent again under it, the sync creating the pointer as a first device; a resend losing to another device's
    pointer the name lookup missed, the record dropped and the winner joined; checking the reservation failing
    (`queueMetadataListed`) failing the sync with nothing uploaded; a reset with no pointer whose creation lost its
    response, joined by another device, keeping its generation the same way; a creation that conflicts (the other
    device's whole sync forced inside `BEFORE_POINTER_CREATE`) dropping the reservation before the retry; and a failed
    reservation (`queueReserve`) failing the sync before any pointer creation. The same two cases end to end on Google
    Drive (`GoogleDrivePointerCreationSyncTest`: two devices through the real `GoogleDriveStorage` against
    `DriveEmulator`, its `files.list` hiding the pointer once): the lost response found by the reserved id, the device
    staying in the generation with no marker; a create dropped before Drive saw it sent again under that id and kept; a
    create Drive carries out only after the lookup by that id (`DriveEmulator.delayCreate`, `landDelayedCreates`) settled
    by sending it again, the late request getting a 409 and no second pointer appearing; and a pointer created and then
    deleted, sent again, answered with a 409 and replaced.
    A delta found gone that leaves a gap the listing hid (`SyncRepositoryTest`: deleted but still listed through
    `ghostListings`, covered only by a base the device never looked at) has that base fetched in the same receive, the
    change arriving in one sync. The receive before leaving is exhaustive (`TrailingReceiveSyncTest`): a device that received recently, leaving its
    generation while a delta that only a base it never looked at covers (named in the base's `ks_covered`) is gone but
    still listed (`ghostListings`), fetches that base before leaving, records it as seen, and the change reaches a
    device joining the new generation. A delta that lands in the generation a device is leaving after its receive before
    leaving (forced at `BEFORE_LEAVING_JOIN`), whose download in the trailing receive fails and which is then deleted, is
    looked up by the next sync although the generation's files may not go yet, since they wait for that device's receipt:
    found gone, it is recorded as seen and the receipt retires the generation, the record ending only once the grace
    period has passed. So is a file of an orphaned generation taken up whose download failed and which was then deleted
    (`OrphanedGenerationSyncTest`): no marker lets its files go and only this device would place a receipt, yet the next
    sync finds it gone, records it as seen and places the receipt, the record staying. A trailing receive that meets an unusable delta (not gzip, its device id sorting
    last) after two valid ones merges the valid ones and records all three as seen, with no reset offered, the valid
    changes reaching a device joining later; meeting it first, it records that one alone and leaves the valid delta
    after it to the next sync. When merging the files fetched before the unusable one fails as unusable too (forced by
    overwriting the trailing receive's fold file from `downloadHook` while the unusable file downloads, since files
    that passed validation merge cleanly), every file of that receive is recorded as seen, none merged, and the sync
    succeeds.
    A reset's pointer naming the generation it replaced (`ReplacedPointerSyncTest`): a reset whose
    revision-checked write creates the pointer after it was removed meanwhile (`FakeCloudStorage.revisionCheckedUploadCreatesMissing`,
    what OneDrive does not document refusing) while another device found none, created a generation and a third device
    joined it and sent a change — all forced from the resetting device's `BEFORE_POINTER_REPLACE` — the device in that
    generation receiving the change before leaving it and marking it, a device joining later getting it though its
    sender never synced again; two resets at once, the later write overwriting the earlier one unnoticed
    (`FakeCloudStorage.skipNextRevisionCheck`, Google Drive's non-atomic check; the earlier reset, a join and a change
    forced from the same hook), the devices in the overwritten reset's generation receiving from it and marking it, the
    change reaching a device joining later, and every device converging; a device in the generation the pointer names
    as replaced joining without receiving, with only the reset's marker, and so is one reading an earlier build's reset
    pointer with no `"replaced"`; a reset over an unreadable pointer writing `"replaced":null`, the other device
    receiving from its own generation and marking it before rejoining; the resetting device itself receiving from its
    own generation first when no other device there syncs any more — the change of a device that never synced again in
    the reset's base and reaching a device joining later, the generation recorded for the trailing receive and marked
    only by the reset's marker, not recorded as lost; and a device that missed two resets receiving from
    its generation past its missing bases and a deleted delta, marking it once more. A reset that finds no pointer
    (`PointerAbsentReplacementSyncTest`) creating one that names its own generation in `"replaced"`: a device in a
    generation the resetting device never saw — created by another device while no pointer was in place, joined by a
    third that sent a change and stopped syncing — receiving that change before leaving and marking its generation, the
    change reaching a device joining later; and a device in the reset's own generation leaving it without receiving,
    with only the reset's marker.
  - Reset (a new generation every device rejoins, the old one left as the archive; losing to another device's reset
    joins that generation; recovering from unusable data resumes automatic sync) and disconnect (recording off, the
    connection's bookkeeping and saved send gone, `ks_search_pending` kept, not undone by a sync in flight — succeeding
    or failing — and a reconnect joining afresh with what was written while local-only).
- the pre-delta migration and the legacy watch (`LegacyMigrationTest.kt`, against the same `FakeCloudStorage` and
  `SyncDevice`, with `SyncTestSupport.kt`'s `PreDeltaFiles` building version-2 databases and the stub; see "Migration
  from the Pre-Delta Format" in [sync-architecture.md](sync-architecture.md)): a device migrating a cloud that holds only
  `keryx.db.gz` (every row merged with its `search_text`; the first base carrying the pre-delta and the device's own
  rows; base, pointer, `.bak` holding the downloaded bytes, then the stub, in that order; the stub's revision recorded;
  the next sync two `metadata` calls and nothing more; a second device joining and only recording the stub); a pointer
  created by another device's whole migration while the first is between its merge and its pointer (an ordinary join,
  one archive); a stub placed by another device first (recorded, left in place); an older build writing a full database
  just before the stub replaces it (merged with capture on, so its rows leave in the next delta and reach a second
  device, and not archived); the stub replacement losing every revision check (a transient failure after
  `SYNC_MAX_RETRY` attempts, finished by the next sync); a crash at each step — after the merge, around the base's
  upload and commit, after the pointer, before the archive, before and after the stub — converging on the next sync
  with a quiet sync after it, every generation besides the pointer's marked (a crash after the base reached the cloud
  and before the pointer leaves that generation replaced); a migration stopped after its base commit and before the
  pointer replacing its generation and still archiving and stubbing the pre-delta file; the legacy watch absorbing a full database written over the stub
  (Google Drive's case), putting the stub back and the rows reaching the other device; a stub with no pointer treated
  as a first device's cloud; a corrupt, wrongly typed or dangling pre-delta file as `CloudDataIncompatibleException` (a
  corrupt one downloaded twice), and one of a newer `user_version` — including 1000 with tables in it — as
  `SchemaVersionException`, each with nothing merged or written; and the pre-delta `DatabaseMerger.merge` an older build
  runs refusing the stub with `SchemaVersionException` before its local database changes by a byte. The reset's
  pre-delta step (see "Resetting (Archiving) Cloud Data"): a corrupt `keryx.db.gz` written over the stub blocking
  every sync until a reset, after which syncing works on every device, a `.bak` holds the corrupt file's raw bytes and
  the stub is back with its revision recorded; a full database failing validation archived the same way and never
  merged; a valid stub left in place (recorded by a device that had not seen it, nothing written or archived); no
  `keryx.db.gz` left absent; the file changing before the stub's revision-checked upload (archived again, then
  replaced), and changing every time (a transient failure after `SYNC_MAX_RETRY` attempts, the file left as written,
  finished by the next reset); a failed download failing the reset without replacing the file; and a crash before
  the archive or before or after the stub's upload converging on the next reset or sync. A reset that crashes or fails
  right after renaming a file too large to download: the next sync succeeds, and merges what an older build wrote there
  since, which another reset instead archives unmerged; the renamed file stays.
- the split files and article bodies, each with small limits injected (`SendLimits`) and stops forced at the hooks
  (`SyncHookPoint`):
  - Sending (`SplitSendSyncTest`): one delta while all fits, several within the limits otherwise; a body never sent after the row naming it;
    a body beyond a delta in body files first; a send or an upload stopped between files, or halfway through a body, going on without sending any
    again; a body file about to expire not relied on; a join sending only what the cloud lacks. A conflict answered with nothing
    written is not taken for sent, for a body file here and for a segment in `FirstBaseSyncTest`. `LargeBodySyncTest`: bodies of
    several MiB read for sending on every path through a stand-in for Android's `CursorWindow`, which refuses a row beyond 2 MiB, and one edited between two reads.
    `BodyUploaderPackingTest`: how full body files are, whatever the text packs to.
  - A generation's first base (`FirstBaseSyncTest`): the directory last, rows alone beyond one file, a body beyond one file, a stop at
    any step, a body changed during the upload, a reset.
  - Receiving (`SegmentReceiveSyncTest`): segments missing, late, damaged, repeated or of a feed the base does not hold; a base
    counted as received only once whole; a stop between segments. `BodyFetchSyncTest`: visible articles only, bodies in pieces, a
    file gone or damaged, a metered network, a disconnect meanwhile, an opened article beside a running sync.
  - Folding and deleting (`FoldSyncTest`, `UnreferencedFilesTest`): nothing unchanged downloaded or uploaded; small segments joined, all
    rewritten, body files repacked, and replaced when lost or damaged, no text of a damaged one lost whichever moment a fold is stopped at; no segment or body file deleted while anything may name it.
  - Changes gone from the cloud (`LostChangesSyncTest`): a generation that lost a base or a segment replaced after a week, by one device
    when two find it at once; never on a listing's word alone, nor while a base's coverage is unknown.
  - The bodies of hidden articles (`HiddenArticleBodySyncTest`): a body stays in the cloud however long ago its article was deleted, and
    reaches a device that joined afterwards once the article is seen again, though every device that held it is gone — in every arrival
    order: a star unaware of the deletion, an undelete, a fold of a starred and a hidden row, a star received from a left generation.
  - Names of bodies (`ArticleBodyTest`, `ArticleBodyHashesTest`, `ArticleBodyNameMergeTest`, `TransportBodyNamesTest`,
    `SchemaV4MigrationTest`) and the files' schemas and checks (`BodyFilesTest`, `SegmentFilesTest`).
- Schema version 5: `SchemaV5MigrationTest` (a deletion already there gets no basis), and a generation of version-4 transport files gone on
  with rather than replaced (`ChainedVectorSyncTest`, `TransportFilesTest`).
- the multi-device simulation (`SyncSimulationTest`, and `SyncSimulationFaultTest` for clocks apart, clones, listings
  that miss files, and a storage that loses, damages and refuses files): three devices with their own databases share one
  `FakeCloudStorage` whose listing lags, repeats names and shows deleted files; seeded random operations (subscribing
  and unsubscribing through `FeedRepository` over a `MockEngine` feed, renaming, folders, tags, read/unread, star/unstar,
  cache cleanup, a global setting) interleave with syncs in random order, syncs interrupted at every hook point (then a
  restart), injected transient cloud failures, another device's sync run inside a fold or a garbage-collection
  deletion, multi-day clock jumps, and one reset. Once everyone has synced until a round changes nothing, every device
  must show the same observable state, every field group anyone wrote must hold its newest write (an oracle built from
  every device's rows after every step — so no change was lost), and nothing may be left to send. The run asserts it
  exercised crashes, interleavings, folds, deletions and both generations, so it cannot pass vacuously. A second run
  starts from a pre-delta cloud that the first device migrates, while an older build now and then writes a full
  database over the stub (Google Drive's case); at the end the stub must be back, every device must hold the pre-delta
  rows and have recorded the stub's revision.
- the app's own work during a sync merge (`WritesDuringSyncMergeTest`): device B's receive merge is held right
  after it has taken the write lock (`DatabaseMerger.afterMergeLockTaken`, desktop only), and the operations start
  while it is held. The writes the UI makes — read/unread, star, mark all read, moving a feed, reordering and renaming
  folders, creating a tag, unsubscribing, a global setting — wait for the lock and all land once the merge commits,
  with no `LocalWriteFailed`, next to the rows the merge brought; a search answers while the merge is still held, and
  a refresh started then stores its article afterwards; a write that would wait past its `busy_timeout` is reported
  once as `LocalWriteFailed(BUSY)`, changes nothing, and succeeds when made again after the sync.
- the pure rules (`TransportCoverageTest`, commonTest): what a base covers by vector or by name (a clone's duplicate
  not implied), when a covered delta is old enough to collect, domination as a strict order that a vector alone cannot
  satisfy for listed clone copies, the base cache, the pointer's parsing (`SchemaVersionException` for a newer format,
  `CloudDataIncompatibleException` for anything unusable; `"created"` round-tripping, read as true only for the JSON
  boolean `true` and as false when missing, unknown fields ignored; `"replaced"` round-tripping as a generation id or
  `null`, left out when absent, and read as unknown for `null`, a number or a malformed id; `"discarded"` round-tripping
  in order with each pair once, left out when empty, malformed entries skipped, and `discardsToCarry` adding the
  `"replaced"` pair; `trimDiscarded` dropping only confirmed entries, oldest first, and only past its limit, retiring the oldest left past
  the cap, and failing on a failed lookup or retirement), the
  recorded send's encoding, and
  `NetworkUsagePolicy.compactionAllowed`; `TransportFilesTest` for a fold keeping each covered delta's earliest known
  creation time and `finalizeBase` extending the vector only over old deltas and keeping clone copies listed.
- deferred reading-state syncs (`SyncRepositoryTest.kt`): `scheduleDeferredSync` waits the long window while `scheduleSync` uses the short one and returns to it after expiring, a structural change shortening a pending deferred window into one sync, `flushPendingSync` syncing only when changes are pending and waiting out a sync in flight, and waiting (up to its bound) for local writes still queued (`PendingLocalWrites`, counted by `SettingsRepositoryTest` / `SerialWriteQueueTest` through success, failure and a dropped write, and `HomeViewModelTest` for read/star writes), `flushOnLeavingForeground` skipping the app's own launch mark (`ExternalAppLaunchTest`), and the unsynced-changes flag surviving an error result, an exception and a cancellation and being re-armed by a change made mid-sync; `SyncSchedulerTest` for the default `scheduleDeferredSync` delegation; `ArticleRepositoryTest` for read/star writes that change nothing stamping and scheduling nothing; `RefreshCycleRunnerTest` for the startup cycle's post-refresh `scheduleSync`
- no settings file before Setup is complete: `SettingsRepositoryTest` (a change, a re-key, `flush` and `close` write
  nothing until `completeSetup`, which writes what was changed before it; a save queued ahead of it; a failed one leaves
  Setup incomplete), `LocalSettingsStoreTest` (a failed save keeps the previous file, or none) and `KeryxSdkTest`
  (quitting during Setup shows it again). A desktopTest that needs settings persisted starts from
  `SetUpSettingsStore` (`testing/src/desktopMain`, JVM only); a commonTest or Apple test, which cannot use it, writes the
  file first with `LocalSettingsStore(dir).save(...)` or calls `SettingsRepository.completeSetup()`, as `KeryxSdkTest`
  does.
- local write failures (see "Local Write Failures" in `error-design.md`): `LocalWriteFailureDesktopTest` (BUSY / DISK_FULL / OTHER from the real JDBC driver's exceptions — a lost write lock, `max_page_count` exhausted, a read-only connection — plus a wrapped cause and a non-SQLite failure), `LocalWriteFailureAppleTest` (the result-code mapping, extended codes included) and `LocalWriteFailureDeviceTest` (androidDeviceTest: synthetic `android.database.sqlite` exceptions, as `MergeFailureClassificationDeviceTest`); `LocalWriteFailureReporterTest` (the notification's level, text and `ShowInfoDialog` action per kind, one coalesced entry per kind, `runLocalWrite`'s result and cancellation passing through unreported); `NotificationTextsTest` (rows and dialog bodies resolve); `SerialWriteQueueTest` (a failed write runs only its `onFailure`, the next write still runs, nothing is uncaught, the pending count returns to zero); `HomeViewModelWriteFailureTest` (mark unread, selection, a selection still loading, unstar under Starred and mark all read each put pins, selection and intents back to the DB's values and post one notification; a newer star made before the revert applied is not overwritten, nor is a mark all read of the whole filter that landed between the revert's re-read and its applying); `FeedListActionsTest` and `HomeViewModelTest` (a folder/tag delete changes the filter, the selected row and the collapsed/expanded state only once its write has landed, and one that fails changes none of them and is reported; likewise an unsubscribe, which also keeps the open article when it fails); `TagRepositoryTest` / `FolderRepositoryTest` (`createTagAndAttach` / `createFolderAndMoveFeed` leave nothing behind when the assignment fails, place the feed first in a new folder and after the feeds a reactivated one holds); `SettingsRepositoryTest` / `PreferencesControllerTest` (a failed global write is reported and runs only its `onFailed`, the shown value goes back to the stored one — once it can be read, when the re-read fails too — and a newer change of the same setting is not overwritten, nor kept waiting on by a pending re-read)
- creating a folder or tag by name (`FolderRepositoryTest` / `TagRepositoryTest`): a same-named row another writer — a sync merge, a concurrent create — inserts in the middle of the call (`SameNameInsertingDriver` in `testing/`, which inserts right after the first lookup by name, unless one exists already) is reused rather than doubled, for `createFolder` / `createTag` and their create-and-assign variants; which row of a name is reused — the canonical one, alive over deleted, then earliest `created_at`, then smallest id — when several same-named rows exist; and a rename landing on a name an alive or deleted row holds (no UNIQUE(name) forbids it any more); plus the values a create keeps: a new folder appended to the end, an active folder's name moving it to the end, a reactivated tag keeping its sort order and `created_at`, and a given color replacing the old one while a null one keeps it
- a delete and its undoing within one millisecond (`TagRepositoryTest` / `FolderRepositoryTest` for a tag or folder deleted and recreated, `FeedRepositoryTest` for an unsubscribe and resubscribe, all at a fixed clock): the stamps (`updated_at`, `deleted_updated_at`) still strictly increase; `DeletedItemFallbackTest` / `HomeViewModelTest` for a delete's pending selection fallback being dropped — checked at the request as well as on each newer list value — when the item is recreated in that same millisecond or already shown recreated when the fallback is requested, so a later deletion from elsewhere leaves the selection alone
- a subscribe racing a refresh of the same feed (`FeedRepositoryTest`): a refresh that lands after the prefetch keeps its validators and its article bodies, while articles only the subscribe fetched are still added; with nothing written since the prefetch, the fetched bodies replace the stored ones; and a refresh committed right where the subscribe's feed write ends and its article write begins (a file-backed DB, the refresh on another thread so on another connection, put there by `BeforeFirstArticleInsertDriver`) cannot leave its validators beside the subscribe's older bodies, since the two writes are one transaction; and in an OPML batch, a batch write and a refresh trying to commit between a prefetch's read of the batch count and its read of the row (put there by `BeforeFeedByUrlReadDriver`, the batch write on another thread) cannot make the prefetch take that older batch write as its baseline, since the batch's writes and its prefetch reads exclude each other (`SubscribeBatch`)
- the date of a generation's first base (`ServerClockSyncTest.kt`): the server's time where the device's clock runs ahead (the connect and a reset succeed, a later fold replaces the base), the device's clock where it runs behind or no server time is known, and nothing sent when asking for it fails
- retrying a failed sync (`SyncRetryTest.kt`, in virtual time): what is retried and what is not, the growing waits, a retry dropped before its time or already taken when the connection goes, the notifications, and the network gate. `SyncDevice` retries nothing unless `retriesFailedSyncs` is set, so that no other test gets a sync it did not ask for
- the automatic-sync suspension gate (`SyncRepositoryTest.kt`: an `AUTOMATIC`-triggered sync skipped while `autoSyncSuspended`, a `MANUAL` one never gated, `scheduleSync()` likewise suppressed, and the gate clearing on a successful sync/reset/`clearSyncFailureState()` — `SchemaVersionException` deliberately never triggers the gate)
- the in-app update pipeline:
  - `UpdateCheckerTest.kt`: `assets[]`/`body` parsing into `asset`/`releaseNotes`, a non-`sha256` or
    malformed `digest` yielding no asset, an asset whose `state` isn't `"uploaded"` excluded.
  - `UpdateAssetSelectorTest.kt`: per-`InstallKind` asset-suffix matching, `.aab` never selected
    regardless of what a release ships.
  - `UpdateInstallPolicyTest.kt`: `InstallLocation` × asset → `UpdatePlan`, and
    `canInstallAndroidApkUpdate`'s plan-kind/OS-consent gating — the one piece of
    `AndroidUpdateInstaller`'s decision pulled out as a pure function specifically so it's
    exercisable here, since `androidMain` itself has no JVM-testable unit-test source set (see
    "Known uncovered areas" below).
  - `UpdateDownloaderTest.kt`: the host allowlist (leading-dot-anchored suffix match, rejecting a
    bare-IP or lookalike host), manual redirect-following capped at `MAX_REDIRECTS`, a digest or
    size mismatch leaving neither the `.part` file nor the final one behind, and progress emission
    monotonically reaching `bytesTotal`.
  - `UpdateStateMachineTest.kt`: `Ready` surviving a `UpToDate`/same-version re-check but not a
    newer one, and never being interrupted by `Downloading`/`Verifying`/`Installing`.
  - `UpdateRepositoryTest.kt`: `startDownload()` called twice starting exactly one download,
    `cancelDownload()` removing the `.part` file and reverting to `Available` rather than `Failed`,
    the sweep protecting an in-progress `.part` and the current `Ready` file while removing
    everything else, and a newer version's check deleting a superseded `Ready` version's directory.
  - `ReleaseNotesTextTest.kt`.
- the desktop self-replace/installer scripts:
  - `UpdateScriptWriterTest.kt`: the generated script text itself, per template — the
    retreat-before-delete ordering, the rollback branch on a failed placement, and the health check
    gating the old copy's removal.
  - `DesktopUpdateInstallerTest.kt`: `canInstall`'s per-`InstallKind`/asset-kind gating, the exact
    command line launched for each of macOS/Windows/Linux self-replace and the Windows MSI path via
    a fake `ProcessLauncher` that never actually runs one, a version-mismatched or executable-less
    extracted bundle failing before the launcher is ever called, an `ArchiveExtractor` that rejects
    the archive failing before it too (with its own reason carried through to the caller), a
    stale partial `extracted/` tree being cleared before extraction starts, and `readPlistStringValue`'s
    edge cases (a missing file, key, `<string>` or `</string>` yields `null`; the value is stripped of
    control characters and capped at `MAX_PLIST_VALUE_LENGTH`).
  - `ZipExtractorTest.kt`: zip-slip rejection, the `maxBytes` limit, restoring only the listed
    entries' executable bit, and the same two guards again through `validate`, which must
    additionally not create the destination directory it only resolves against (the entry-count
    limit itself — `MAX_ZIP_ENTRIES` in `ZipExtractor.kt`, 100,000 — is unverified for either
    function: no practical fixture exists for it, since exercising it means actually building and
    extracting a hundred-thousand-plus-entry ZIP in a unit test).
  - `FileSystemExtrasTest.kt`/`InstallLocationDesktopTest.kt` extended for
    `setExecutable`/`isDirectoryWritable`/`move`, `copyTree` reproducing a symlink (file or
    directory) as a link rather than dereferencing it, and the per-OS `InstallLocation` detection.
- the shared Compose components and theme under `ui/common/`/`ui/theme/` (e.g. `KeryxTextFieldTest`,
  `KeryxDialogTabsTest`, `KeryxSearchBarTest`, `ListRowHeightTest`, `SelectionBackgroundTest`,
  `IconBadgeTest`, `KeryxThemeTest`, `PlatformThemeTest` — roughly twenty files in total)
- startup/background maintenance orchestration (`StartupMaintenanceTasksTest`,
  `RunMaintenanceStepTest`, `ActivityCenterTest`) and log/secret hygiene
  (`SanitizeForLogTest`, `UntrustedTextTest`, `TokenBackupExclusionTest`, `SecretStoreTokenStorageTest`)

Beyond this list, `SchemaTest` / `SyncMergerTest` / `SyncRepositoryTest` failures specifically indicate a regression in DB schema / merge SQL / sync orchestration and warrant extra attention.

Known uncovered areas:

- `SettingsViewModel.exportOpml`/`importOpml` now have a test seam (`FileSelector`, faked as `FakeFileSelector`) and are covered — what remains uncovered is the native dialog actually appearing (a real `JFileChooser`/`FileDialog` needs a display and a human, so it stays a manual check below) and `FilePicker.desktop.kt`'s `resolveDialogOwner()` against real windows (only the pure `chooseDialogOwner` selection it delegates to is tested).
- The browser-launch → callback-wait → code-exchange portion of `OAuthConnectFlow.connect()` (depends on actual `BrowserOpener`/`LoopbackRedirectTransport` I/O and cannot be mocked without a seam; only the immediate-error branch for empty App Key is covered in `OAuthConnectFlowTest`), `DatabaseDriverFactory.create()` itself (it references `AppDirs.appDataDir()` and cannot be pointed at a test directory) — though the part that matters, the connection configuration, is now covered: it is extracted as `sqliteConnectionProperties()` and exercised against a real file DB by `SqliteConnectionPropertiesTest`, and `inMemoryDb()`/`fileDb()` build their drivers with it too.
- For dialog auto-sizing, `WindowGeometryTest` covers the whole decision — what size to request and whether to re-apply it — but not the *application* of that size to a real `DialogWindow` (that needs an OS window with a native peer, so it stays a manual check below).
- **Not actually uncovered — noted here for contrast:** the feed/folder reorder gesture (`ui/home/FeedListDragController.kt`/`FeedListDragGestures.kt`) is a hand-rolled Compose-native drag rather than OS-level DnD, specifically so it could be exercised directly: `FeedListDragTest.kt` drives it end to end via `performMouseInput`/`performKeyInput` (drag-and-reorder, threshold gating, folder/tag drop, right-click-during-drag, ghost lifecycle, Escape-cancel). The reordering calculation logic itself (`reorderIds`, a top-level function in `ReorderUtil.kt`) and its consumers `FeedRepository.moveFeed`/`FolderRepository.reorderFolders` are tested normally.
- On the Linux SNI tray, `SniConnection` (connecting, claiming the bus name, exporting, registering, re-registering, closing) needs a live session bus and a running `org.kde.StatusNotifierWatcher`, which CI runners do not have; likewise the actual delivery of `NewIcon`/`NewToolTip`/`LayoutUpdated` (the *decision* to emit them is covered), the `NameOwnerChanged` re-registration path, host-initiated `Activate`/`Event` arriving through dbus-java's worker threads, `LinuxNotifier.notify` reaching a real daemon, and the `LinuxTray` composable wiring. Whether the icon actually renders transparently on a panel is inherently a visual check.
- For the KDE Global Menu the same applies: `X11WindowId.findOwnWindowId()` (needs a real X server + a mapped window with `_NET_WM_PID`), the real `AppMenuConnection` connect/detect/`RegisterWindow`/reregister/`close` round trip, KWin/Plasma actually writing `_KDE_NET_WM_APPMENU_*` and a panel widget / titlebar button rendering the menu, the `startMinimized` XID timing/retry path, whether Compose's own `MenuBar` shortcut handling truly depends on frame attachment (verified manually), and the live `MenuShortcutDispatcher` Ctrl+M/N/W/,/Q/R interception through `KeyboardFocusManager` are all uncovered (only the pure matcher it delegates to is tested).
- On Android, most of what the instrumented suites described in Execution don't reach is still uncovered: `WorkManager`'s actual periodic-job scheduling/execution (only the pure schedule mapping in `BackgroundRefreshSchedule.kt` is tested), real notification posting through `NotificationManagerCompat`, and `AndroidUpdateInstaller`'s `PackageInstaller` session/`BroadcastReceiver`/`canRequestPackageInstalls()` handling (only the pure plan/consent decision it delegates to, `canInstallAndroidApkUpdate`, is tested — see the in-app update pipeline above).
- **Not actually uncovered — noted here for contrast:** the Storage Access Framework file picker's write-failure path, Keystore-backed token storage's fallback path, and Play services' partially-granted Google Drive consent **are** covered, by `FilePickerDeviceTest.kt`, `KeystoreTokenStorageDeviceTest.kt` and — a plain JVM unit test in `:androidGms` — `PlayServicesGoogleDriveAuthTest.kt` respectively, as is the consent-screen request slot's lifetime, by `AndroidAuthorizationHostDeviceTest.kt` (see `androidDeviceTest/` and `androidGms/src/test/` in "Structure" above).
- Likewise on desktop, the actual execution of a self-replace/`msiexec` script (`UpdateScriptWriter`'s output) — its own generated text is asserted directly and `DesktopUpdateInstaller` never runs one in a test (see the fake `ProcessLauncher` above) — is a manual check only; see "In-App Update" below. Two more pieces of that path are out of reach of a *unit* test and are covered elsewhere instead.
- `DittoArchiveExtractor` actually running `ditto` is exercised by `ArchiveExtractorTest.kt`'s `isMacOs`-gated cases (the `macos-latest` leg of `ci.yml`'s `build` job runs them, so they really run; the Linux/Windows runners have no `ditto`, and the installer's own tests inject `InProcessArchiveExtractor` by default). A real signed `.app` surviving the `zip -ry` → `ditto` → `codesign --verify --strict --deep` round trip needs macOS *and* a jpackage bundle, which no test source set has — so `ci.yml`'s "Verify packaging (macOS)" step performs exactly that round trip against the freshly built app image, asserting the symlink count is unchanged and the extracted bundle still verifies. Its companion is `createDistributable`'s own `verifyMacOsBundleSeal`/signature-property guard, which fails the build if the *pre*-zip bundle is already broken (see [build.md](build.md)); between them, neither half of the original defect can reach a release unnoticed.
- `FileSystemExtras.move`'s cross-volume fallback is likewise unreachable from a test (a second filesystem cannot be provoked), which is why the link-preserving copy it delegates to is split out as `copyTree` and tested directly.
- On desktop, `LibSecretTokenStorage`'s actual libsecret binding — `Native.load`ing `libsecret-1.so.0`, the `SecretSchema`/`GError` JNA structures, and the real D-Bus round-trip to `org.freedesktop.portal.Secret` — needs a real Linux desktop session and only runs meaningfully inside the Snap package; only the `LibSecretAccess` seam behind it (store/lookup/clear success and failure) is exercised by `LibSecretTokenStorageTest`, the same split `KeyringAccess`/`KeyringTokenStorageTest` and `CommandRunner`/`SecurityCliTokenStorage` already use. See the manual Snap verification steps in `build.md`'s "Linux Snap package" for what has to be confirmed by hand instead.

## Manual Confirmation (UI)

Launch with `./gradlew :composeApp:run` and visually verify 3-pane UI, theme switching, feed addition, and search. `FeedListDragTest.kt` covers the drag mechanics end to end (reorder, threshold gating, folder/tag drop, right-click guard, ghost lifecycle, Escape), but the actual pixel rendering — colors, animation smoothness, the ghost's appearance over real content — is inherently visual, so confirm the following by hand too:

Also relaunch once with the English locale forced —
`JAVA_TOOL_OPTIONS="-Duser.language=en -Duser.country=US" ./gradlew :composeApp:run`
(or switch the OS display language) — and confirm labels render in English throughout, including
the plural strings at a count of 1 and at 2+ (Add Feed's article-count preview and success/failure
text, the OPML import result, the tray's new-articles notification), and that Settings' "Website"
link opens the `/en/` page. `StringsXmlParityTest` catches a forgotten translation at the resource
level, but only this manual pass catches wording that reads oddly in context.

- Pressing down on a feed row / folder header and moving less than the
  drag-start threshold (`Modifier.feedListReorderDrag` in
  `FeedListDragGestures.kt`) does not start a drag — the row still
  registers a plain click (selection) normally, with no visible drag ghost or
  drop-target highlight anywhere in the list. Moving past the threshold starts
  the drag.
- A drag shows an in-app, Compose-drawn chip ghost (icon + title) that follows the pointer,
  identical on macOS/Windows/Linux — Linux included, since the drag does not use OS-level DnD at all.
  Confirm the chip is legible over both light and dark content, and that it never shows the OS's own
  forbidden/no-drop cursor — the pointer just stays the ordinary arrow throughout, on every platform.
- The chip is semi-transparent (`DRAG_GHOST_ALPHA` in `FeedListDragController.kt`) so the row/highlight
  underneath it stays visible rather than being fully covered. Over a position that would actually
  accept the drop it tints neutral; over blank space, a section header, or
  (dragging a folder) the folder hovering itself, it tints toward `error`/`errorContainer` instead —
  confirm this switch is visually obvious in both light and dark theme, and that it tracks the pointer
  immediately as it crosses in and out of valid rows (no lag or stale tinting).
- Drag a feed or folder out past the feed pane's right edge, over the article list — the ghost must
  tint invalid (`error`) regardless of vertical position, even if it happens to line up with a row's
  height, and releasing there must never apply a move/reorder/tag-attach (`isWithinHost` in
  `FeedListDragController.kt`; regression-tested by `FeedListDragTest.kt`'s
  `draggingOutsideTheHostHorizontallyNeverAppliesADrop` — row hit-testing is vertical-only, so this
  horizontal check is what actually excludes a sibling pane, not the highlighting happening to line up).
- Right-click mid-drag opens no context menu and doesn't abort the drag; the drag still completes
  normally on release.
- Dragging the feed pane's vertical scrollbar thumb scrolls the list as usual and never starts a
  feed/folder drag, even after moving past the drag threshold.
- Pressing Escape mid-drag cancels it with no reorder applied and the ghost disappears immediately;
  pressing Escape with no drag in progress is not swallowed by the drag handling.
- Alt-Tabbing (or otherwise losing window focus) mid-drag cancels it the same way.
- Drag folders to reorder; order persists after app restart.
- Drag feeds inside a folder to reorder; order persists after restart.
- Reorder feeds inside the "No Folder" group.
- Drop a feed onto another folder (and onto the "No Folder" group) at any position (line position):
  the header tints `secondaryContainer` and gains a `secondary`-colored (green) border while hovered,
  folder move and positioning are applied simultaneously, and no "+" badge appears (a move has no
  "adding" semantics).
- "Move to folder" dialog moves the feed to the end of the destination group.
- Drag a feed onto a tag row: the row highlights in a *different* tone from a folder drop-target
  (`tertiaryContainer` vs. `secondaryContainer`), gains a `tertiary`-colored (blue) border — vs. the
  folder's `secondary`-colored (green) border — and its color dot is replaced by a filled "+" badge
  while hovered — distinct at a glance, including in dark mode, from both the folder "move" highlight
  and the drag ghost's own neutral chip. Dropping attaches the tag without moving the feed out of its
  folder. Re-dropping an already-attached feed on the same tag changes nothing. Dragging over a feed
  listed under an expanded tag highlights that tag's row the same way, and dropping there attaches
  the tag. Over blank space nothing is highlighted and the pointer stays the ordinary arrow — there is
  no special "can't drop here" cursor, since the drag isn't OS-level.
- Expand a tag with its chevron: its attached feeds are listed beneath it (a feed with several tags
  appears once per expanded tag, plus once under its folder — expected, not a duplicate bug). The
  expanded/collapsed state persists after restart, tags default to collapsed, and deleting a tag
  leaves no stale expansion behind.
- Right-click a feed listed under an expanded tag → its "Assign tags" submenu → unchecking
  that tag detaches it from that tag only (its folder placement and other tags are untouched);
  dragging it out of the tag list onto a folder or another tag still works.
- With a subscription list long enough to scroll, hold a dragged feed (and separately, a dragged
  folder) near the top and the bottom edge of the feed list: the list auto-scrolls in that
  direction, faster the closer the pointer is to the edge, stops in the middle dead zone, and stops
  at either end of the list without error. The drop lands where the insertion line says it will
  after the auto-scroll, and the list stops scrolling the instant the drag is dropped or released —
  it must not keep drifting for a further fraction of a second. The pane's own scrollbar and the
  drag ghost keep behaving normally.
  Specifically confirm the scroll stays smooth (no stutter or stop-start) while crossing the
  "Folders"/"Tags" section headers, the divider above "Tags", and the top sidebar rows — not just
  while scrolling through folder/feed rows.
- With the "Folders"/"Tags" section headers pinned while scrolling (VSCode-Explorer-style),
  confirm each header visually covers the rows scrolling underneath it with no flicker/see-through,
  and that dragging a feed or folder so the pointer sits over a *pinned* header resolves the
  hover/drop target to the header's own row, not any row hidden behind it — then confirm the pinned
  header correctly hands off to the next section's header the moment that header reaches the top.
- **Drop onto a row revealed only by auto-scroll, without leaving the window**: start dragging a feed
  from well above the tags section, hold near the bottom edge until a tag scrolls into view, then drop
  directly on it — the tag highlights and the drop succeeds on the first try. Repeat dropping into a
  folder that was off-screen at drag-start. (This is what the pane's single centralized drop target is
  for: a row that auto-scroll revealed after the drag began accepts the drop like any other.)
- Hold a dragged feed over a *collapsed* folder's header for about a second: the folder expands by
  itself (Finder/Explorer-style spring loading), its feeds become drop targets, and the folder
  **stays** expanded after the drop — the same persisted state as a click on its chevron. Merely
  passing over the header on the way elsewhere does not expand it, and dragging a *folder* over
  another collapsed folder's header (a reorder gesture) never expands it either.
- **(Linux, X11 and Wayland)** The drag ghost and drop behavior are indistinguishable between the
  two session types — repeat the reorder/folder-drop/tag-drop checks above on both a Plasma X11
  session and a Plasma Wayland (XWayland) session and confirm they behave identically (the
  hand-rolled Compose-native drag means no XDnD/XWayland cursor negotiation happens at all on either
  session type, so the OS's forbidden "no-drop" cursor never appears during a drag on Wayland).

The parallel feed refresh's core concurrency (overlapping fetches + complete per-feed writes) is covered automatically by `refreshAllFetchesFeedsConcurrentlyAndAppliesEveryWrite`, and the no-revert guarantee by `refreshAllDoesNotRevertConcurrentUnsubscribe` / `refreshAllDoesNotRevertConcurrentReorder`. The genuinely visual / end-to-end parts still need eyeballs, so with a multi-feed subscription visually confirm:

- "Refresh all" over many feeds: articles still appear incrementally (feed by feed) rather than all at once at the end, and the final list order is stable.
- Feed error / 301·308 URL-change / 410 Gone notifications still fire, and missing favicons still fill in after a refresh.

Delta sync (see "Sync Flow" in [sync-architecture.md](sync-architecture.md)) is covered end to end by `SyncRepositoryTest` and the multi-device simulation test, but only against the `CloudStorage` fake — that each real provider lists files completely (every page), returns a usable revision from its own write, and refuses a stale revision-checked replace is not something a MockEngine test can prove. Confirm by hand, once per connected provider (Dropbox / OneDrive / Google Drive / Nextcloud):

- Sync, then sync again immediately with nothing changed on either side: the second sync transfers no file. The app log shows only the pointer/stub metadata checks and the listing, and the provider's activity shows no new file.
- Toggle one article's read state and wait out the 5-minute reading-state window (or hide the window to the tray / send the app to the background to flush at once): exactly one new `ks-<gen>-d-…` file appears, a few KB in size, and nothing is downloaded. Rename a feed instead: a delta appears after about 5 seconds, and carries any pending read-state change with it.
- On each platform, mark articles read, then leave the app (Android/iOS: go to the home screen; Compose desktop and the native macOS app: hide the window to the tray): the change reaches a second device without waiting for the next refresh. On Android and iOS, opening an article in the browser and coming back must *not* write a delta.
- Change something on a *second* device, then sync on the first: its delta is downloaded and the change appears.
- Star an article and sync both devices once, so both hold the star; then — before either syncs again — unstar it on device A and unstar-then-star it on device B, and sync both twice: both end up starred (the later action wins). This presumes the two devices' clocks are roughly in sync — each device stamps `starred_at` from its own clock and the merge keeps the greater stamp, so enough clock skew reverses the winner. An operation that does not change the value writes nothing (the star updates are guarded on the state changing), so the initial state must make both devices' operations real changes.
- Connect a third, freshly installed device: it downloads one `ks-<gen>-b-…` base plus the deltas after it — not every delta ever written — and its first upload is small.
- Make enough changes to pass the fold threshold (or lower `KS_COMPACT_MIN_DELTAS` in a debug build): a new base appears; a week later (or with `KS_DELTA_GRACE_MS` lowered) the deltas it covers are deleted, and a device that had been offline the whole time still catches up.
- Connect with a library of several hundred articles: the storage holds `ks-<gen>-s-…` and `ks-p-…` files, none above about 8 MiB, beside one
  `ks-<gen>-b-…`. Connect a second, empty device: every article arrives, and the settings row shows that article text is being fetched.
- On a device that has just received an article, open it before its text has arrived (stop the sync by going offline): the title shows
  with an explanation; go online and choose it again: the text appears.
- With no room left in the storage, sync: the message says to free up space; after doing so, "Sync now" sends what was waiting.
- Reconnect the account (disconnect → connect) and confirm the first sync afterwards still works and makes a full send under a new device id.

Cloud-data corruption recovery and the migration need a real cloud connection end to end, so confirm by hand, once per connected provider:

- Replace one `ks-<gen>-d-…` file with an arbitrary non-gzip file (keeping its name), then sync on another device: the notification center's entry offers "Reset sync data" (`ResetCloudData`), and nothing from that sync is merged. Running the reset writes a new `keryx-sync.json` generation and a new base; the old generation's files stay in the folder, untouched. Every other device rejoins on its next sync and nothing it held is lost.
- Download a delta, decompress it, set one article's `read_at` to a text value with the `sqlite3` CLI, re-compress it and re-upload it under a name whose hash matches the new content: the same `ResetCloudData` notification appears and the app does not crash — confirms the type check.
- **Unusable pre-delta file**: after the migration, replace `keryx.db.gz` with an arbitrary non-gzip file: every
  sync fails with the `ResetCloudData` entry. Running the reset leaves a new `keryx-archive-YYYYMMDD-HHMMSS-<id>.db.gz.bak` holding
  that file and puts the stub back, and syncing works again on every device.
- **Migration**: with a cloud last written by a build older than delta sync (`keryx.db.gz` present, no `keryx-sync.json`), sync with this build: a `keryx-sync.json`, a first base and a `keryx-archive-YYYYMMDD-HHMMSS-<id>.db.gz.bak` appear, and `keryx.db.gz` becomes a small stub. The older build, synced afterwards, reports that the app must be updated and writes nothing.
- With the cloud data still unusable, trigger several automatic syncs (toggle read/star repeatedly, or wait for the background interval) and confirm no further download happens (no network activity, no repeated/duplicate notification) until the data is reset — then confirm a manual "sync now" *does* still attempt a real sync (and fails again) even while automatic syncs are suppressed.
- After a successful reset, confirm automatic syncing resumes (a read/star toggle triggers a real sync again).

"Sync now" has three routes — the feed list toolbar's cloud button, Feed ▸ Sync now in the menu bar
(the SwiftUI app's `Commands` too), and the button in Settings ▸ Cloud sync — which all run
`ManualSync.syncNow()` and follow `ManualSync.canSyncNow` (`presentation/ManualSync.kt`).
`MenuStateTest`/`HomeViewModelTest`/`CloudSyncControllerTest` cover the predicate and delegation;
confirm the routes really agree on screen, with a provider connected:

- While a provider is connecting, disconnecting, resetting its cloud data, or running its
  connect-time initial sync, and while any refresh or sync is running, the toolbar button, the Feed
  menu item and the Settings button are all disabled; once it ends all three are enabled again
  together. (Keep Settings open while checking the menu bar.)
- iOS: while a sync runs, the sidebar's sync button turns into a spinner and comes back once it
  ends, without the "+" button beside it, the settings button or the bar's glass group moving or
  changing size; VoiceOver reads the spinner as "Syncing…".
- Make the provider reject the token (e.g. revoke the app's access in the provider's account
  settings), then sync: once the authorization failure is recorded, all three are disabled, and
  hovering (long-pressing, on Android) the toolbar button shows "Sign-in expired — reconnect in
  Settings". Reconnecting from Settings ▸ Cloud sync enables all three again.
- Under "unread only", read a few articles on Home, then press Sync now in Settings ▸ Cloud sync:
  back on Home the read rows other than the selected one are gone, exactly as after pressing the
  toolbar button.
- On a fresh profile, finish first-run Setup by connecting a provider: Home's sync button, Feed ▸
  Sync now and the Settings button are enabled straight away (once the initial sync finishes), and
  Settings ▸ Cloud sync shows the provider as connected — no restart needed.

Every route that opens Settings goes through one router, `SettingsOpenRequests`
(`ui/navigation/`), which never lets the dialog open over first-run Setup
(`SettingsOpenRequestsTest`). Confirm on a fresh profile, with Setup on screen:

- The tray's update item and Help ▸ the update item are disabled (their label still follows the
  update state), and ⌘, / Settings… (macOS app menu) does nothing — no Settings window appears, and
  none appears later once Setup is finished either.
- After finishing Setup, the tray/Help update item is enabled again and opens Settings on Updates.

The Feed menu's Rename/Delete items and their bare keys (F2 — Return on macOS — and Delete) share one
rule, `feedListItemKeysActive` (`ui/home/HomePaneLayout.kt`): the keys act, and the menu shows them,
only while the feed list has keyboard focus and no text field does; the items stay enabled whenever
something renamable is selected. `MenuStateTest`/`AppMenuTreeTest`/`KeyboardNavTest` cover the rule;
confirm on screen that the native menu really follows it:

- Select a feed, then click an article so the article list has focus: Feed ▸ Rename and Delete are
  enabled but show no F2/Delete hint, F2 and Delete do nothing, and clicking Rename starts the feed
  row's inline editor. Click back into the feed list: the hints reappear and F2/Delete act again.
- (macOS) With the article list focused, Return never starts a rename; with the feed list focused it
  does.
- Type into the search field: the Feed menu's items (Refresh Feed, Tags, Move to Folder, Copy Feed URL,
  …, Rename, Delete) stay enabled, Delete/Backspace edit the query rather than deleting the feed, and
  Feed ▸ Rename starts the inline editor. Check the SwiftUI app's Feed menu the same way.
- Select a feed inside a folder, then collapse that folder (the selection stays on the hidden feed). Press F2
  (Return on macOS) with the feed list focused: the folder expands and the feed's row opens in the inline
  editor. Collapse it again and use Feed ▸ Rename: same result. Restart the app — the folder stays expanded
  (collapse state is saved locally like any manual expand). A feed selected through an expanded tag's nested
  row never expands its collapsed folder.
- With a feed selected, Feed ▸ Tags ▸ New tag… and Feed ▸ Move to Folder ▸ New folder… (the last item of each
  submenu, also present when there are no tags yet) open the same dialog as the feed row's own context-menu
  items, and confirming it attaches the new tag to / moves the feed into the new folder. The feed row's
  context menu lists Refresh, Tags, Move to Folder in that order — the Feed menu's order — on every platform;
  check the SwiftUI app's Feed menu (both "New …" items) and sidebar row menu (macOS and iOS) the same way.

The article reader's native WebView (`ui/home/ArticleWebView.kt`) is a heavyweight AWT surface
that Compose UI tests cannot host at all, so its actual on-screen behavior — beyond the bounds/
enabled-state checks `ArticleDetailPaneTest` covers — needs manual confirmation:

- With no article selected, click an article, then click back to an empty selection (or a feed
  with no articles), repeatedly, alternating with articles that do and don't have a body — no part
  of the window (feed list, article list, window frame) flickers, in both light and dark theme.
- With nothing selected, the placeholder text renders centered on the pane's theme background with
  no default white flash, and the toolbar above it (star / mark read-unread / open in browser /
  copy URL) is visible but disabled; selecting an article with a URL enables all four, while an
  article with a blank URL leaves the open-in-browser/copy pair visible but disabled rather than
  hiding them. The toolbar's position and height never change between any of these states.
- With an article selected, press the reader toolbar's read/unread button (hover tooltip "Mark as unread"): the
  icon turns into a filled primary-colored dot, its tooltip / screen-reader label becomes "Mark as read", and the
  article's list row shows its unread dot. Press it again: the outline returns and the row reads as read. Check
  this at a phone width on Android with the reader shown alone, where nothing else on screen changes.
  A screen reader also announces the state ("Unread" / "Read") with the button. On the native iOS and macOS
  apps, step between articles with the keyboard or swipe and check that the button never flickers to the
  previous article's state while the next one loads, and that pressing it right after the step marks the
  article now showing, not the one just left.
- Subscribe to a local test feed whose item `<link>` is not http(s) (e.g. `file:///etc/hosts`), and whose
  channel `<link>` (the site URL) is too, then select that article: "Open in Browser" is greyed out in the
  article row's context menu, the reader toolbar, and the menu bar's Article menu (⌘/Ctrl+Shift+O does
  nothing), while "Copy URL" stays enabled in all three. With the feed selected, Feed ▸ Open Site and the feed
  row's "Open site" are greyed out while "Copy site URL" stays enabled. Check the SwiftUI app's row menu,
  reader toolbar, Article/Feed menus and sidebar menu the same way.
- Select the last article in the list, mark it unread (⌘/Ctrl+Shift+U or the reader's button), then press J
  (and ↓ with the article list focused): nothing happens and the article stays unread. Likewise select the
  first article, mark it unread and press K / ↑: it stays unread. (`HomeViewModelTest` covers the rule.)
- Toggling light/dark theme (and the font-size setting) while an article is open re-renders the
  reader in the new theme/scale immediately (scroll resets to the top — expected).
- (Windows) On startup, the reader renders in its correct pane position (no stray blank/misplaced
  rectangle) and clicking anywhere in the window never freezes the app — the regression check for
  WebView2's `dataDirectory` Access Denied failure when left at its default (an uncaught exception
  from the failed creation would leave the library's own creation-retry timer running forever,
  freezing the app on the next click; see "Article Reader (native WebView)" in
  [app-architecture.md](app-architecture.md)). Running with
  `WRYWEBVIEW_LOG=1` set should show no `WebViewException` in the console.

Native context menus (`nativeContextMenu`, backed by a real `JPopupMenu` on Windows/Linux and
`java.awt.PopupMenu` on macOS — not a Compose-drawn popup) cannot be exercised by Compose
UI tests, so visually confirm. Note the widgets are now built on the **first right-click** rather
than at composition (`LazyNativePopup`), so these checks are the only verification that the native
peer creation still works from inside the click's own call stack:

- Right-clicking a feed row, a folder header, and an article row shows the native menu with the
  correct actions.
- The feed row's "Tags" submenu shows a checkmark on every currently attached tag, and its
  "Move to folder" submenu shows a checkmark on the feed's current folder; toggling either updates
  the checkmark immediately.
- Right-clicking a feed row (both under its folder and under an expanded tag) shows "Copy feed
  URL", "Copy site URL", and "Open site", grouped with a separator on each side (matching the app
  menu bar's Feed menu ordering — see below), and each does what it says. For a feed with no
  discovered site URL, the latter two render grayed out (disabled) rather than being omitted, and
  re-enable once a refresh discovers one — without needing to reopen the menu.
- The separators in a feed row's menu render as real native dividers on every platform (a
  dash-labelled item on macOS, a `JPopupMenu.Separator` on Windows/Linux) — not as a visible menu
  item — and stay in place across a resync (e.g. toggling a tag) without the menu rebuilding.
- Right-clicking an unread, unselected article row selects it (marking it read) and its menu
  offers "Mark as unread" — matching what ⌘/Ctrl+Shift+U would do. Choosing it leaves the
  article unread (the dot comes back and stays). Right-clicking that same, still-selected row again
  offers "Mark as read" and does not mark it read on its own.
- Right-clicking an article row with no usable URL still shows "Copy URL" and "Open in Browser"
  grayed out (disabled) rather than omitting them; an article with a URL shows both enabled.
- Copying an article's URL from its row's right-click menu flashes the reader's copy button to ✓
  for about 1.5 seconds, exactly as ⌘/Ctrl+Shift+C, the menu bar, and the button itself do — also
  when the row wasn't selected before the right-click (it becomes selected, then shows ✓).
- After copying an article's URL and letting the ✓ revert, narrowing the window from three panes
  to two (or widening it back) does not flash the ✓ again.
- Right-clicking a tag row shows "Edit", "Change color", and "Delete"; choosing "Change color"
  opens the same anchored popover the color dot itself opens (positioned at the dot, not at the
  click), and picking a swatch there applies immediately.
- With a feed row's menu open on its "Move to folder" (or "Tags") submenu, let a cloud sync that
  reorders, adds, or removes folders (or tags) land from another device, then click an entry: the
  feed moves to (or toggles) exactly the folder (or tag) whose label was clicked, never whichever
  one the sync shifted into that slot. A click always performs what the open menu displayed.
- Opening any of these menus while the article reader's WebView is visible renders the menu above
  the WebView, not behind it.
- (Linux) After switching the in-app theme (light ↔ dark) with no restart: the menu bar and an
  open dialog's button row restyle immediately, and a context menu opened afterward picks up the
  new theme.

(Android) `nativeContextMenu`'s Android `actual` is a long-press-triggered Material 3
`DropdownMenu`, covered by `NativeMenuAndroidGestureTest.kt`'s instrumented tests for the gesture
policy itself (long-press opens without selecting, a short tap or a scroll-sized move does not open
it — see `androidApp/src/androidTest/` above). What those tests cannot cover end to end against the
real app UI, so confirm manually on a device or emulator:

- Long-pressing an article row shows the menu, and the article is **not** marked read and the pane
  does not advance (Single/Dual layout) — unlike a plain tap on the same row.
- Pressing down on an article row and slowly dragging it vertically before releasing scrolls the
  list as a normal drag; the menu does not open and the row is not activated.
- Long-pressing a feed row, a folder header, and a tag row shows the menu with the correct actions,
  and the row's selection does not change as a side effect of the long-press itself.
- Long-pressing a tag row's color dot, a folder/tag row's expand chevron, or an inline-rename
  field's "×" cancel icon opens only that row's context menu — releasing the finger does not also
  open the color picker, toggle the expanded state, or discard the in-progress edit. A short tap on
  any of these still performs its own action (open the picker / toggle expand / cancel the edit)
  without opening the menu. Choosing "Change color" from a tag row's menu opens the same color
  picker the dot itself opens, and picking a swatch applies it immediately.

(Android, narrow layout) Search — `KeryxSearchBarAndroidTest.kt` covers `KeryxExpandedSearchBar`'s
semantics/text-input/font-scale behavior in isolation (see `androidApp/src/androidTest/` above);
confirm the full navigation flow manually on a device or emulator. Search is orthogonal to the
article filter (`core/ArticleFilter.kt` has no `Search` case) — it narrows whichever
feed/folder/tag/Starred/All selection is already active rather than displacing it, so there is no
snapshot to restore when it ends; these checks focus on that.

- On launch, a saved `HomePane.ArticleDetail` comes back as the article list, not the last-read
  article — `initialPaneFor`'s clamp. A saved `HomePane.FeedList` (left over from before the feed
  list became a drawer) also comes back as the article list now, not a screen of its own.
- Tapping the article list's own search icon opens the bar with the keyboard already up and the
  field focused. The feed list/drawer has no search entry point of its own at a narrow layout — at
  `PaneLayout.Triple`, `FeedListPane` has its own permanent field instead.
- Typing 2+ characters shows results on the same screen, below the field — no pane change needed.
  Typing exactly 1 character shows the "enter at least 2 characters" hint rather than the
  underlying list or an empty-results message.
- With the keyboard still open, the results list scrolls all the way to its last item without the
  keyboard covering it.
- Opening a result, then going back, returns to the bar with the query and results still in place
  (no keyboard auto-reopening).
- From an article list already showing some other feed/tag/folder, tapping its own search icon,
  typing a query, then going back returns to **that same article list**, still showing that same
  feed/tag/folder selected (nothing was ever displaced) — `homeBackAction`'s `CloseSearchBar`, since the
  search icon never advances the stack.
- Searching while a single feed (or a folder, or a tag) is selected only matches articles in that
  scope — an article that would match in a different feed does not appear. Selecting "All Feeds"
  before searching (or switching to it mid-search) searches everywhere.
- A scoped search (anything other than "All Feeds") that comes back with zero matches shows a
  second line inviting the user to select "All Feeds" to search everywhere; a search under "All
  Feeds" itself never shows that line.
- Clearing the query (with the "×" button, or by deleting it) shows the underlying filter's own
  list again, unchanged and at the same scroll position, without needing to go back first.
- Rotating to a tablet-width landscape (`PaneLayout.Dual`) mid-session does not eject the user from
  whatever they were reading, and a back press from the article list there (with nothing else
  pending) exits the app rather than doing nothing — `Dual` always shows the same two panes now, so
  there is no "no-op" depth transition left to guard against, only the article-list-itself case
  (see "The feed-list navigation drawer" below for that). Opening the search bar at `Dual` and
  pressing back closes it the same way it does at phone width, at every depth.
- At a tablet-width landscape wide enough to reach `PaneLayout.Triple`, the layout matches desktop
  exactly — the search field is back in the feed list sidebar, and the article list carries no
  search bar of its own. Back navigation stays disabled at every depth there, same as desktop.
  Rotating back to a narrower width with the query still empty must not leave the bar open there.
- Opening an article from partway down the article list and then going back returns to the list at
  the same scroll position, with **no visible scroll animation** — at phone width (where the pane is
  genuinely unmounted) and at tablet-width landscape alike (where the article list is never
  unmounted at all, since `PaneLayout.Dual` shows it at every depth). The same holds for a search
  results list.
- With an article open, using a notification's "show feed" action to switch to a different feed and
  then going back opens that feed's list at the **top**, not at the previous feed's scroll position.
- Scroll the article list down, open the search bar from its own icon, type a query, then close the
  bar without picking anything — the underlying list returns at the same scroll position, not the
  top. Applies at every `PaneLayout`, including desktop's `Triple` (`ArticleListPane` keeps the
  filter's own list and its search results in two independent scroll states, so this isn't
  narrow-layout-specific).
- With "unread only" on, select an unread article (it stays visible, shown read, while browsing),
  then search for it and close the bar without picking anything — that article must still be there
  in the underlying list, still shown read, not silently dropped. The selection itself, and the
  article detail pane, must also be unaffected — nothing about them was ever touched by opening or
  closing the bar.
- With an article open in search results (not the same one that was selected beforehand), mark it
  unread from its own row and then close the bar — the underlying list, if it also matches that
  article, must show it as unread too, not stuck read.
- With an article selected (and therefore pinned read under "unread only"), have another device sync
  a "mark unread" for that same article — it must switch to showing unread reactively, without
  needing a filter switch or app restart. The same for a re-star synced in while browsing under
  "unstarred" browsing of the Starred filter.

(Android) The feed-list navigation drawer — `HomeDrawerTest.kt` covers the drawer's own wiring
(closing on selection, `LocalRowSelectionVisible`, no search field) against a desktop Compose UI
test; what it can't cover is real touch input, a real WebView, and real system-bar insets. Confirm
on a device or emulator:

- **★ Highest priority — z-order against the reader's `WebView` at `PaneLayout.Dual`.** Force a
  width in the `Dual` range (a 7–8" tablet emulator, or `adb shell wm size 1600x1000 && adb shell wm
  density 240`), select an article so the reader actually renders its body, then open the drawer
  via the hamburger button. Judge from a **screenshot**, not the on-device GPU-overdraw debug
  option: does the sheet visibly overlap the WebView, does the scrim darken it, and — tapping the
  WebView area while the drawer is open — does the scrim intercept the tap and close the drawer
  (checked separately from the first two, since paint order and hit-test order can disagree). Repeat
  on API 33 and 34+ (predictive back differs). `PaneLayout.Single` never shows the drawer and the
  reader at once, so this risk is `Dual`-only — confirm that too, for the record. See the
  `ui-guidelines` skill's own note on this (an unresolved contradiction between two existing claims
  about `Popup` vs. the WebView) and its fallback (`setNativeWebViewVisible`'s Android `actual`,
  currently a no-op) if the drawer loses.
- Single: a back press from the article list exits the app (does not reopen the feed list); a back
  press from the article detail returns to the article list; a back press while the drawer is open
  only closes the drawer.
- Dual: a back press with an article open exits the app (the article list stays visible beside it,
  with nowhere further to go back to).
- Dual: swipe-to-navigate between articles works in both orientations. An edge swipe does not open
  the drawer while the reader is on screen (`gesturesEnabled`) — only the hamburger button does.
- Inside the drawer: drag-and-drop reordering (including auto-scroll), the long-press context menu,
  inline rename (IME), and the currently selected feed/folder/tag staying highlighted while the
  drawer is open.
- At `PaneLayout.Triple` (tablet landscape), select a feed and then an article: the feed-list row's
  selection highlight must stay the same `secondaryContainer` strength it started at, not dim the
  instant the article list gains focus (`rowSelectionColors()`'s `ListRowChrome.android.kt` `actual`
  deliberately drops the desktop pane-focus dimming — Android's selection color never changes with
  focus). Confirm in both light and dark theme.
- With a hardware keyboard attached (an emulator's Extended Controls, or a Bluetooth keyboard on a
  real tablet): pressing an arrow key latches `LocalKeyboardEngaged` and shows a `secondary`
  keyboard-focus ring (`listRowOutline`, `ListRowSelection.kt`) around the selected row in whichever pane
  holds keyboard focus — the *background* color stays the same either way (see the bullet above).
  Confirm at `PaneLayout.Triple` (the ring moves between the feed-list and article-list panes as
  arrow-key focus moves) and inside the drawer at a narrower layout (↑/↓ move the feed selection
  without closing the drawer; → closes it). With no keyboard ever attached (touch only), no ring
  should ever appear.
- Rotate a narrow layout into `PaneLayout.Triple` while the drawer is open: the feed-list pane and
  the article-list pane must not both show a keyboard-focus ring at once. At `PaneLayout.Dual`,
  open the drawer via the hamburger button (not by rotation) and confirm the same thing — this is
  the case `keyboardPaneFor` (`HomePaneLayout.kt`) exists to make structurally impossible: only the
  drawer's `FeedListPane` should ever show the ring while it's open, never the article list beside
  it too.
- Dual: tap an article row, then press ↑/↓ with a hardware keyboard — the selection must keep
  moving from the tapped article, not stop dead. (Regression check for a bug where selecting an
  article at `PaneLayout.Dual` silently advanced `focusedPane` to `HomePane.ArticleDetail`, even
  though the reader has no on-screen change to show for it there — see `ArticleListPane`'s own
  `onSelectionAdvance` KDoc.)
- Triple: focus the sidebar search field (tap it), then tap an article row or
  a feed row. The field must lose focus (its border color reverts, the soft keyboard — if it was
  showing — dismisses), and a following ↑/↓ must move the tapped pane's selection on the **first**
  press, not the second. (Regression check for a bug where a tap left the field holding real
  Compose focus, and the first arrow-key press was silently absorbed reassigning that focus rather
  than moving any selection.)
- Triple: tap "All Feeds", then press ↓ twice with a hardware keyboard — selection must land on
  "Starred", and "All Feeds" must show no lingering gray background afterward. (Regression check
  for the same bug above: the stray background was Android's own M3 ripple painting its
  focus-state layer on a row that had picked up real Compose focus — `ListRowChrome.kt`'s
  `listRowClickable` now disables that with `Modifier.focusProperties { canFocus = false }`, so no
  row can take real focus at all any more.)
- At `PaneLayout.Triple` (tablet landscape), select a feed and then an article: the feed-list
  row's selection highlight and the article-list row's must be the **same large-rounded-rectangle
  shape** (`listRowShape`'s `LocalFeedListInDrawer`-gated branch) — not the feed-list one a pill.
  Confirm the drop-target border and keyboard-focus ring on a feed/folder row trace that same
  rounded-rectangle shape too. Then rotate the device to a narrower width so the feed list becomes
  the drawer: opening it must show the **same feed row back as a pill**.
- The drawer's header shows "Keryx" and its footer shows a "Settings" row that opens Settings; with
  many feeds, the footer stays fixed and does not scroll away.
- Edge-to-edge: the scrim reaches the status/navigation bars; no pane's top bar or list bottom is
  cut off by a system bar.
- Raise a sync error while the drawer is open: the Snackbar still appears above the drawer.
- Rotating through Single ⇄ Dual ⇄ Triple preserves scroll position and the article being read.
- **No feeds yet**: clear app data and finish Setup as "local only" — Home appears with the drawer
  already open, and the article list shows the no-feeds message with an "Add feed" button. Add a
  feed and relaunch — the drawer is closed. Finishing Setup with cloud sync connected instead does
  not auto-open the drawer, even before the first sync delivers any feeds. Deleting the last feed
  while the app is running does not reopen the drawer on its own.

**Display scaling.** Every check above must also be run at a **non-100% display scale**, on Windows
in particular — 200% first, then 150%. The JDK's AWT menu peer never converts between Java user
space and device pixels: at those settings a menu opened away from the cursor and its rows drew
their labels overlapping, while looking perfect at 100% (`1 / scale` still equals 1 there). Nothing
in this list at 100% scale would have caught it. Change it in Windows Settings →
System → Display → Scale, and restart the app so AWT re-reads it. Confirm for each menu that it
opens **at the cursor** and that no two labels overlap, and do the same for the tray menu below.

The tray menu is also a native widget outside Compose's reach (a `JPopupMenu` driven by
`WindowsTray` on Windows, a `java.awt.PopupMenu` on macOS via `MacTray`, `com.canonical.dbusmenu` on
Linux SNI), so confirm by hand:

- Right-clicking the tray icon opens the menu **at the cursor**, sitting above the taskbar — not
  pinned to a screen edge or clipped off it. Check this from both an icon shown directly in the
  notification area and one inside the overflow flyout, since the two sit at very different
  distances from the screen's right edge. This is the regression check for the same AWT device-pixel
  bug above, since `WindowsTray`'s menu is the same `JPopupMenu` peer; with more than one monitor at
  different scale factors, check it on each.
- Right-clicking the tray icon opens the menu with the show/hide entry reflecting the window's
  current visibility, and both entries do what they say.
- Clicking outside the open tray menu dismisses it, leaving no stray window behind and no entry in
  the taskbar or Alt+Tab.
- (Windows) A double click on the tray icon, and a click on a new-article notification, both still
  reach `onTrayAction` — i.e. they show or hide the window per `shouldHideOnTrayAction`.
- (Windows) New-article notifications still appear, with the unread badge on the icon updating.

The OPML file dialogs are real OS windows (an `NSSavePanel` on macOS, `GetOpenFileName` on Windows, a
`JFileChooser` `JDialog` on Linux) and cannot be driven by a Compose UI test, so confirm by hand.
Linux is the platform this backend split exists for — do these on a **packaged** build
(`createDistributable` → `bin/Keryx`), on a Plasma **X11** and a Plasma **Wayland** (XWayland)
session, and on GNOME:

- **Select an article first** so the reader's WebKitGTK WebView is live in-process (the condition
  under which the old AWT `GtkFileDialogPeer` crashed the JVM with a SIGSEGV — see "Native file
  dialogs (platform branch)" in [app-architecture.md](app-architecture.md)), then Settings ▸
  Data Management ▸ Import OPML. A Swing chooser opens — not a GTK one — the app does not crash, and
  the chosen file imports. Repeat for Export OPML. Nothing in `<appDataDir>/logs/keryx.0.log` and no
  `hs_err_pid*.log` next to the launcher.
- The chooser renders **above** the article reader's WebView, never behind it.
- Import: only `.opml`/`.xml` files are listed with the "OPML files" filter selected; switching to
  the chooser's own "All Files" filter lists everything; double-clicking a folder navigates into it (a filter that
  rejects directories would freeze navigation there).
- Export: the name is prefilled `keryx.opml`. Picking an **existing** file shows a "Confirm
  Overwrite" prompt with "Replace" / "Cancel"; "Cancel" returns to the chooser rather than aborting
  the export; "Replace" overwrites. A new file name saves with no prompt.
- With the locale set to Japanese (`JAVA_TOOL_OPTIONS="-Duser.language=ja -Duser.country=JP"`, or the
  OS display language), all chooser chrome (the open/cancel buttons, the file-name label, …) renders
  in **Japanese** on a packaged build — this is what the `jdk.localedata` module in
  `composeApp/build.gradle.kts`'s module list is for; if it reads in English, that module list is the
  first thing to check.
- Invoke import/export from all three places — (1) the Settings dialog's buttons; (2) the in-window
  menu bar File ▸; (3) the KDE Global Menu File ▸ with the in-window bar hidden. (2) and (3) first
  open Settings ▸ Data (`OpmlTransferController`'s pending request); in every case the chooser
  appears **above** Settings, never behind it, and the spinner and the result text appear on the Data
  tab's buttons. While one runs, File ▸ Import/Export are disabled.
- Start an import from File ▸, close Settings while it is still running, then reopen Settings ▸ Data
  after it finishes: the result text is shown once; switching tabs and back (or reopening Settings
  later) shows no stale result.
- Switch the in-app theme light ↔ dark without restarting, then reopen the chooser: it renders in the
  new FlatLaf theme.
- While a large OPML import runs, the app stays responsive — the import button's spinner keeps
  animating and the feed/article panes still scroll (the check that the OPML build/write/import work
  runs off the EDT).

macOS and Windows use `java.awt.FileDialog`, owned by the window that opened it and shown from the
EDT, so confirm there too:

- The panel/dialog appears **centred over the window that opened it** (over the Settings dialog when
  opened from its buttons), and the Compose window behind it **keeps repainting** while the dialog is
  up (the check for showing it from the EDT's own secondary event loop rather than a background
  thread).
- macOS: the extension filter still hides non-OPML files on import, and saving over an existing file
  still raises the system's own replace prompt.
- Windows: import/export complete. The extension filter does not hide non-OPML files on import —
  AWT's `FilenameFilter` has no effect in the Windows native dialog — which is expected, not a failure.

Dialog auto-sizing (`DialogWindow` OS window behavior) cannot be auto-tested, so visually confirm:

- Open Settings, About, add feed and rename feed **ten times in a row each**; every open shows its
  full content at the correct size **and at its final position, from the very first visible frame**.
  Content must never appear in one place and then warp to another (typically upward, by half the
  difference between the 240pt placeholder and the fitted height) — the window is held invisible
  until its fit has landed. Never a short ~240pt-tall window, never a tiny ~80x28 one, never a narrow
  one with the trailing tabs clipped. The repetition is the point — the races these guard against
  reproduced on roughly 7 of 10 opens.
- In those same ten opens, the dialog must appear **already centred** — never at the screen's
  top-left corner for a frame before jumping to the centre. That is what AWT's default location for
  a freshly constructed `Window` looks like, and it shows whenever the fitted size reaches the
  native window ahead of the fitted position.
- Repeat those opens in **dark mode**: not a single frame may show a light rectangle or a
  lighter-toned band — not around the card's edges, and not around the native button row at the
  bottom (the native window background and the full-bleed fill are both painted with the dialog's own
  container color, so nothing should differ in tone from the card).
- The invisible-until-fitted gate must not be **perceptible**: each dialog still appears immediately
  on click, with no dead time where nothing is on screen. If one ever takes visibly long, suspect the
  500ms `DIALOG_PRESENT_FALLBACK_MS` safety net having been what released it, and check the log for
  the `Dialog stayed at …` warning below.
- **Autofocus still works**: in a text-prompt dialog (rename feed/folder/tag, add feed) the caret is
  in the text field the moment it appears, and typing straight away goes into it. The delayed visibility
  is the most likely thing to break it — check it every time.
- Type continuously in a rename dialog so its supporting text appears and disappears: no judder, and
  the native button row does not flicker or re-lay-out per keystroke (it revalidates only when a
  button *label* changes, not when the confirm button's enabled state does).
- Settings: switch tabs repeatedly, including between the tallest (general) and the shortest
  (notifications) tab. **The window must not resize at all** — same height on every tab, no movement
  of any edge, and no frame where the tab labels or the card sit displaced within the window before
  snapping back. The dialog's tab-content area is a fixed height precisely so this cannot happen; a
  resize reappearing here means something has reintroduced per-tab sizing — do not "fix" it by
  forcing a layout pass right after the resize (`window.validate()`/`renderImmediately()`); on
  Metal that is what skiko itself avoids doing outside Direct3D, and doing it anyway turns a
  transient flicker into a permanent Δ-tall offset (`KeryxTabDialog`'s fixed-height tab-content
  area, `KERYX_TAB_DIALOG_CONTENT_HEIGHT` in `ui/common/KeryxDialogs.desktop.kt`, is the actual fix).
- Settings, tallest tab: the general tab's content must fit **without scrolling** at font size
  "Medium" (1.0). If it scrolls, `KERYX_TAB_DIALOG_CONTENT_HEIGHT` needs bumping — cosmetic, not a
  correctness bug. At "Large"/"XL" the taller tabs are expected to scroll.
- Switch the in-app theme light ↔ dark while running, then reopen each dialog: the *native* window
  background follows too — visible as the tone behind and around the native button row, and in any
  surplus area — not just the Compose-drawn card.
- Drag a dialog off-centre, then make its content change (add-feed URL → candidate list). The alert
  dialog re-centres on the content change (expected); the Settings dialog stays where it was dropped.
  That expansion is a resize of an *already visible* dialog, so seeing it resize is expected; what
  must not happen is the newly exposed area, or the strip around the native button row, flashing
  light while it settles (dark mode especially).
- On a multi-monitor setup with different scale factors (e.g. macOS Retina + an external 1x
  display): open both dialogs with the main window on each screen in turn, and drag an open dialog
  across the boundary. Correctly sized on both — the fit converts the measured content with the
  *dialog's* own density, not the owner window's.
- Minimize the app to the tray (or fully occlude the main window) immediately after opening
  Settings, then restore: the dialog is still correctly sized. The fit does not depend on the
  dialog's frame clock, which stops delivering frames while nothing is rendered.
- Through all of the above: no visible size oscillation, no CPU spin, and no
  `Dialog stayed at … after … attempts to fit …` warning in `<appDataDir>/logs/keryx.0.log`
  (macOS: `~/Library/Application Support/Keryx/logs/`).
- (Linux, Plasma **X11** and **Wayland**) Repeat the checks above to confirm the two earlier dialog
  defects have not regressed: a modeless dialog (Settings, About) opens at the correct size, and its
  width does not creep narrower over the following second.
- In feed addition, entering a URL for an HTML page with multiple feed links → on confirmation, **the dialog expands to show candidate list (checkboxes)**. Editing the URL shrinks it again. No shaking or flickering during input→candidate transition.
- Candidate list "Select All / Deselect All" toggle and selection count display; "Subscribe" disabled at 0 selections, enabled after selection; subscribe button always visible below candidate list. Button label toggles between Confirm ↔ Subscribe; can submit with Enter.
- Single feed URL input shows title and "N articles" and is subscribable.
- macOS merged title bar / traffic light margins and Windows/Linux decoration height do not break in expanded state.

Dock/taskbar icons (`Taskbar` / Cocoa activation policy native path) cannot be auto-tested, so visually confirm the following. macOS: confirm with both `./gradlew :composeApp:createDistributable`'s `Keryx.app` and `./gradlew :composeApp:run`:

- On launch, the brand Keryx icon (with badge if unread) appears in the Dock.
- (macOS) Minimize to tray → restore via tray toggle; Dock icon remains the brand icon (does not change to terminal/JVM style). If the default icon flickers/remains briefly on restore, add a short `delay` before reapplying `applyBrandedDockIcon` in `main.kt`.
- (macOS) On restart-while-running (double-launch activation), Dock icon remains the brand icon.
- Repeated hide/restore with unread > 0 preserves the badge.
- No regression on Windows/Linux taskbar icon/unread overlay.

(macOS) `MacTray` has no notification-click handling of its own (removed — see known-issues.md
"macOS: clicking a notification banner does not restore a tray-hidden window" for why: it never
worked, and every case it appeared to cover turned out to be macOS's own default
click-to-activate behavior for a visible app, independent of any app code). So clicking a
notification banner is not app-tested behavior on macOS at all; confirm by hand only that the
*OS default* still holds — trigger a new-article notification (e.g. via a manual refresh with
unread articles) and click it while the window is in each of these states:

- Behind other windows on the same Space → the window comes to front and gets focus (OS default,
  not app code).
- **Minimized to the tray (hidden) → does *not* restore the window — known, unfixed limitation,
  not a regression to chase.** Restoring from tray-hidden still works via the ordinary tray-icon
  click or by relaunching the app (single-instance forwarding) — confirm those two still work
  instead.
- On a different Space → macOS switches to that Space and brings the window to front (OS default;
  confirm it still holds on the OS version under test).
- Also confirm a plain click on the tray icon itself hides the window only while it is shown and
  focused, and brings it to front otherwise (shown but another app active, minimized, or hidden to
  the tray) — the same `shouldHideOnTrayAction` rule as Windows, without the notification bias.

(Linux, SNI host present — KDE/GNOME) Clicking a notification's body (`LinuxNotifier`'s `"default"`
action, routed through `SniConnection.notificationActionInvoked` and filtered by
`LinuxNotifier.consumeIfOwn`) also cannot be auto-tested, so confirm by hand — same window-state
cases as the macOS list above (behind other windows, minimized to the tray, on a different
workspace), plus:

- **Critical regression check**: trigger a notification from a *different* application (e.g. a
  chat client, a mail client) while Keryx is running, and click it — Keryx's window must **not**
  come to front. This is the check for the id-filtering in `PendingNotificationIds`/
  `consumeIfOwn` — the `ActionInvoked` D-Bus signal is unscoped by sender, so without correct
  filtering, any application's notification click would wrongly activate Keryx.
- Also confirm a plain click on the tray icon itself hides the window only while it is shown and
  focused, and brings it to front otherwise, as on macOS (the SNI icon's
  `Activate`/`SecondaryActivate` path is unrelated to `ActionInvoked`, but worth reconfirming
  alongside the above).
- If no notification daemon is present, or the daemon doesn't honor the `"default"` action key,
  notifications should still display (best-effort) with no crash — clicking them just does
  nothing.

(Windows, and Linux without an SNI host — the Compose `Tray()` fallback) Since this path funnels
both a tray-icon click and a notification-balloon click through the same `onAction` hook
(`KeryxTray`'s `onTrayAction`, decided by `shouldHideOnTrayAction` in `tray/TrayActionPolicy.kt` —
a focus-aware "hide if visible-and-focused, else bring to front" heuristic, biased for
`TRAY_ACTION_NOTIFICATION_RECENCY_MS` (5s) after a notification is sent so a balloon click landing
while the window happens to already be visible and focused still activates instead of hiding —
see the KDoc on `shouldHideOnTrayAction` and the wiring in `main.kt`), confirm by hand:

- With the window visible and focused, click the tray icon **more than 5s after any new-article
  notification** → the window hides.
- Trigger a new-article notification while the window is already visible and focused, then click
  the tray icon (or the balloon, if the daemon fires `onAction` for it) **within 5s** → the window
  stays visible and gets focus, rather than being hidden. Click the icon again after waiting out
  the 5s → it hides normally. (The residual gap this doesn't cover: a genuine icon click landing
  inside that same 5s window still activates instead of hiding — an accepted, narrower trade-off.)
- With the window visible but *not* focused (click another app, or move it behind another window,
  then trigger a new-article notification and click it — or click the tray icon itself while
  unfocused) → the window comes to front and gets focus, rather than being hidden.
- With the window minimized to the tray (hidden), click the tray icon or a notification → the
  window restores and comes to front.
- The Show/Hide tray menu item does not look at focus (opening the tray menu itself takes focus from
  the window on Windows): it reads "Hide" and hides whenever the window is shown, and reads "Show"
  otherwise (`trayWindowShown`).

**Minimized windows, every tray (macOS, Windows, Linux SNI, and the AWT fallback).** Minimize the
window (not hide it to the tray), then:

- Open the tray menu → the item reads "Show" (not "Hide"). Choose it → the window is un-minimized,
  brought to front and focused — the same `activationRequests` path a second launch uses — rather
  than staying minimized or being hidden.
- Minimize again and click the tray icon (left-click on macOS/SNI, double-click on Windows) → the
  window is likewise restored and focused, never hidden.
- Restore the window, then open the tray menu → it reads "Hide" again.

- The tray icon asset depends on how the platform draws it. macOS and Linux-with-an-SNI-host get the white glyph +
  black outline (`tray_icon_outlined.png`), which needs real alpha and at least ~22px. The Windows notification area
  and the Linux AWT fallback get the full-colour glyph (`tray_icon.png`), because Windows renders at 16px and never
  tints tray icons, and the AWT fallback paints an opaque white box behind the icon. With unread > 0 the red dot is
  drawn on either. Confirm each on its own platform:
  - (Windows) The icon reads clearly on a **light** taskbar as well as a dark one — the light theme is where an
    outlined glyph would wash out, so it is the case worth checking.
  - (Linux, no SNI host) The full-colour glyph is legible inside the white box AWT draws around it.
  - (macOS / Linux with an SNI host) Still the outlined glyph, legible on both light and dark backgrounds.

The Linux SNI tray cannot be auto-tested at all, so on a KDE Plasma session confirm (roughly in order of how
likely each is to be wrong):

- The icon is **not** inside a white box at 22px and 24px, on both a light and a dark panel, and at 2x panel scaling.
  If a bad entry is picked, trim `SNI_ICON_SIZES`.
- Package with `./gradlew :composeApp:createDistributable` and launch `build/compose/binaries/main/app/Keryx/bin/Keryx`
  — a missing jlink module (`jdk.security.auth`) only shows up there, never under `run`.
- Left-click hides a shown, focused window and brings it to front otherwise (this depends on `ItemIsMenu = false`; if the menu opens instead, that property is wrong).
- Right-click shows the menu with the correct labels, and the Show/Hide label flips after toggling the window
  *without* reopening the menu (exercises `AboutToShow` + `ItemsPropertiesUpdated`).
- The unread dot appears/disappears live (`NewIcon` reaches the host).
- After `systemctl --user restart plasma-plasmashell` the icon comes back without restarting Keryx.
- A background refresh raises a desktop notification with the app icon.
- A notification's id is forgotten once it closes for any reason (clicked, dismissed, or
  auto-expired) - trigger several notifications, let some expire/dismiss without clicking, and
  confirm no leftover state affects later click-to-front handling (best confirmed indirectly,
  since PendingNotificationIds has no visible size counter).
- On GNOME **with** the AppIndicator extension, repeat the Show/Hide label check above — **this is
  the one Plasma cannot stand in for**: GNOME's dbusmenu client never re-requests `label`/`enabled`
  via `GetLayout` on its own — it only learns of a change through `ItemsPropertiesUpdated`, and if
  that signal arrives while the menu is closed, applying it waits until the menu reopens and the
  client re-reads every item via `GetGroupProperties`. Toggle the window several times in a row and
  confirm the label keeps up every
  time (the failure mode is the label staying stuck on its very first value). Do the same for
  the in-app update entry: start a download from Settings and confirm the tray item's label/enabled
  actually progress through "Download update…" → "Downloading… N%" → "Restart to update…" instead of
  staying frozen. **A brief flash of the previous label as the menu opens is expected here and is
  not a regression** — the extension applies parked property updates without blocking the first
  paint; see `known-issues.md`. What must not happen is the old label *staying*.
- On GNOME without the AppIndicator extension it silently falls back to the AWT tray (no crash, no stack trace), and
  launching without `DBUS_SESSION_BUS_ADDRESS` neither hangs nor throws.
- Same behaviour on a Plasma Wayland session.
- Scrolling over the icon logs no errors in `journalctl --user -f`.
- Quitting from the menu leaves nothing behind in `busctl --user list | grep StatusNotifierItem`.
- `GetGroupProperties`/`AboutToShowGroup`/`EventGroup` behave (their `ai` / `a(isvu)` inputs are deserialized by
  dbus-java; `DBusSignatureTest` only proves the declared signature). If they misbehave, switch those parameters to
  `IntArray` / `Array<DBusMenuEventEntry>`.

The KDE Global Menu (AppMenu) likewise cannot be auto-tested (it needs a real X server, the
`com.canonical.AppMenu.Registrar` kded module, and a panel consumer), so on a KDE Plasma session confirm (roughly
in order of how likely each is to be wrong):

- With no Global Menu consumer configured: the in-window menu bar hides itself automatically shortly after launch
  (once `RegisterWindow` succeeds), and **Ctrl+N, Ctrl+W, Ctrl+, , Ctrl+Q, Ctrl+R still work** even though the bar
  is hidden (the regression this feature specifically guards against). **Ctrl+M** and the Global-Menu-exported
  **"Show Menu Bar" checkbox** both bring the in-window bar back, and the choice persists across restart. Shortcuts
  fire **exactly once** (not twice) in both states — bar visible (native accelerator) and hidden
  (`MenuShortcutDispatcher`) — a mishandled handoff between the two could double-fire an action like Add Feed,
  a `Ctrl+Shift+<letter>` item like Toggle Star, and a bare-key item like Rename Feed (F2).
- Add the "Application Menu Bar" panel widget: File/View/Article/Feed/Help appear there with correct labels,
  and items with a shortcut show the matching accelerator hint — the plain `Ctrl+<letter>` items (Add Feed,
  Close Window, Settings, Quit, Refresh All, Show Menu Bar, Search, Import/Export OPML, Unread Only), the
  `Ctrl+Shift+<letter>` Article/Feed items (Toggle Read, Toggle Star, Open in Browser, Copy URL, Refresh Feed),
  and the bare-key Feed items (Rename: F2, Delete: Delete — these two act on whatever feed list item is
  selected, a feed *or* a folder *or* a tag, so their label follows the selected item's type). The Feed menu's
  Copy Feed URL / Copy Site URL / Open Site items (no shortcut) sit between Move to Folder and Rename.
- Select a **folder**, then a **tag**, and confirm the Feed menu's rename/delete pair is enabled with the
  matching wording ("Rename folder"/"Delete folder", "Rename tag"/"Delete tag") and that **F2 and
  Delete fire through the Global Menu path** with the in-window bar hidden. The feed-specific items above them
  (Refresh Feed, Assign Tags, Move to Folder, Copy Feed URL, Copy Site URL, Open Site) stay disabled for a
  folder/tag selection.
- Select a feed with no discovered site URL: Copy Feed URL stays enabled, but Copy Site URL and Open Site are
  greyed out; selecting a feed that does have one enables all three.
- Enable the titlebar "Application Menu" button instead: same check.
- Dynamic state (enabled/disabled items, the "Unread only" checkbox check state) and every click action match the
  in-window menu exactly.
- Clicking a **greyed-out** item (e.g. "Sync Now" while no cloud account is connected, or a Feed-menu item with
  nothing selected) never runs its action — confirms the D-Bus click handler's `isEnabled()` guard
  (`AppMenuBarHost.kt`) actually blocks a `clicked` event the host still delivers for a disabled item, mirroring
  what `MenuShortcutDispatcher` already enforced for the keyboard-shortcut path.
- With the in-window bar hidden (`MenuShortcutDispatcher` active): type into the search field and press
  Delete/Backspace — the query is edited and the selected feed is **not** unsubscribed. F2 and Delete act on
  the selected feed-list item only while the feed list itself has focus (click an article first: they do
  nothing, and the Global Menu shows no F2/Delete hint beside Rename/Delete). A key whose item is greyed out
  passes through instead of being swallowed (e.g. with nothing selected in the article list, Ctrl+Shift+C does
  nothing and reaches whatever has focus). `MenuBarVisibilityTest` covers the dispatcher's rules.
- `startMinimized`: launch minimized, restore, confirm the Global Menu populates (validates the deferred/retried
  XID lookup) and the in-window bar still hides once ready.
- `systemctl --user restart plasma-plasmashell`: the Global Menu keeps working without restarting Keryx (validates
  the `NameOwnerChanged` reregistration).
- Repeat the key checks on a **Plasma Wayland** session (Keryx is an XWayland client there).
- **No regression** on GNOME/XFCE/other DEs (registrar absent → `AppMenuConnection.tryCreate()` returns `null` →
  the in-window menu bar shows, all shortcuts work natively, no errors in `journalctl --user -f`)
  and on Windows/macOS (the whole path is `isLinux`-gated; macOS keeps its screen-menu-bar behavior unchanged).
- Quit Keryx: the Global Menu entry disappears immediately (no stale/frozen last-known menu for a dead process).

`AppMenuConnection` speaks the plain `com.canonical.AppMenu.Registrar` interface with no KDE-specific
assumption, so it is expected to work identically wherever else that interface is implemented and an
X11 window ID is available (registration resolves the window's XID the same way as the KDE path above,
so a pure-Wayland session with no XWayland falls back to the in-window bar here too) — notably
`vala-panel-appmenu` (the Global Menu applet for `vala-panel`/`xfce4-panel`/`mate-panel`, paired with the
`appmenu-gtk-module`/`unity-gtk-module` client-side GTK module). On an XFCE/MATE/Budgie X11/XWayland
session with `vala-panel-appmenu` and `appmenu-gtk-module`/`unity-gtk-module` installed and the panel
applet added, confirm:

- The menu appears in the panel applet the same way it does in KDE's Global Menu widget.
- Dynamic state (enabled/disabled items, the "Unread only" checkbox) and every click action match the
  in-window menu exactly.
- **Ctrl+M** and the exported **"Show Menu Bar" checkbox** both recover the in-window bar.
- With the applet/module not installed, Keryx falls back to the in-window menu bar exactly as on any DE
  without a registrar (`AppMenuConnection.tryCreate()` returns `null`) — note that some distributions ship
  `vala-panel-appmenu` without its registrar actually owning the bus name (a known packaging issue, e.g.
  [Debian #930572](https://bugs.debian.org/930572)); that is an environment issue on the registrar side, not
  something Keryx's client-side code can detect or work around.

The `keryx://` scheme registration writes real files into the user's home and depends on the desktop environment, so
the end-to-end path can only be confirmed on a Linux machine (the unit tests cover the file contents and the merge, not
the OS routing). Install a packaged build (`./gradlew :composeApp:packageDeb` → `sudo dpkg -i`), launch it
once so startup registers the scheme, and confirm:

- `xdg-mime query default x-scheme-handler/keryx` returns `keryx-url-handler.desktop`.
- With Keryx running, `xdg-open 'keryx://oauth2/callback?code=test&state=test'` brings the window to the front.
- Dropbox and OneDrive linking both complete through the browser round trip.
- `./gradlew :composeApp:run` does **not** create `$XDG_DATA_HOME/applications/keryx-url-handler.desktop`
  (default `~/.local/share/applications/keryx-url-handler.desktop`).
- Unrelated entries in `$XDG_CONFIG_HOME/mimeapps.list` (default `~/.config/mimeapps.list`) survive the
  registration untouched.

The `.opml` file association is the same kind of OS-integration behavior and needs the same manual
confirmation, on all three desktop platforms (build with `createDistributable`/`packageDeb`/etc. —
`./gradlew :composeApp:run` never registers it, exactly like the `keryx://` scheme):

- **macOS**: launch `Keryx.app` once, then double-click an `.opml` file in Finder → Keryx activates,
  Settings opens on the Data tab with the import button's spinner, the result text appears there and
  the subscriptions appear; also confirm right-click → "Open With" → Keryx. Nothing is added to the
  notification center.
- **Windows**: launch the installed app once, then double-click an `.opml` file in Explorer.
- **Linux**: launch the packaged app once (registers on startup), then confirm
  `xdg-mime query filetype some.opml` reports `application/x-opml+xml` and
  `xdg-mime query default application/x-opml+xml` reports `keryx-opml-handler.desktop`, then
  double-click an `.opml` file in the file manager.
- On all three: repeat while Keryx is already running (second launch) to confirm single-instance
  forwarding activates the existing window and imports without spawning a second process.
- On all three: on a fresh profile, quit Keryx and double-click an `.opml` file (cold start) while
  first-run Setup is showing → Setup stays on screen with no Settings window over it; finish Setup →
  Settings opens on the Data tab and the file is imported there.
- Open an unreadable file (e.g. one whose read permission was removed) → Settings ▸ Data shows the
  import error inline.
- Open a second `.opml` file while a large import is still running → it is imported right after the
  first one finishes, with its own result text.
- (Android) "Open with Keryx" on an `.opml` from a file manager behaves the same: Settings ▸ Data
  opens and imports it (after Setup on a fresh install).

### (Android) A slow or failed database open at startup

`AppStartupTest` (which thread each step runs on, one open however many ask, cancellation, retry, a background job's open releasing what waits for the database), `HomeLaunchTest` (no
query on the constructing thread, and a merge forced between the read and the construction), `StartupGateTest` and
`DatabaseDriverFactoryDeviceTest` (concurrent first queries migrate once, a newer file is refused) cover the logic. On a
device or emulator, with a debug build: replace `databases/keryx.db` (`run-as works.merc.keryx`) with a large file of an
older schema version (a few hundred thousand articles make the migration take seconds), then start the app.

- The launch icon gives way to "Preparing your data…" with a moving spinner, never a frozen screen.
- Rotating, sharing a link to Keryx and opening an `.opml` meanwhile all work: the request is carried out once Home shows.
- Home opens on the saved filter. An ordinary start shows no waiting screen.
- With `PRAGMA user_version` set above the build's, the screen asks to update and offers no retry.

### (Android) The overlay scroll indicator

`ScrollIndicatorGeometryTest.kt` covers the thumb-fraction arithmetic in isolation, and
`ScrollIndicatorOverlayTest.kt` (`desktopTest`) drives the real `ScrollIndicatorOverlay` composable
through an actual `LazyListState` to automate three more things: the thumb staying hidden until
scrolling starts and then becoming visible (non-white pixels in the right-edge strip — it does not
assert an alpha of exactly 1), that reaction following a `ScrollableState` swap made mid-composition
(the search-list-swap case below), and that the indicator adds no node carrying semantics properties
of its own (structural, property-less nodes are not counted). Its fade-*out* timing, and whether it
stays out of the way of touch input, can still only be seen on a device or emulator — verified with
an isolated repro against this project's Compose Multiplatform version, `captureToImage()` never
reflects an isolated `graphicsLayer.alpha` change under `CompositingStrategy.ModulateAlpha` (in
either direction) once nothing else in the layout is changing at the same time, which is exactly
what the `delay` + `animateTo` fade-out is once scrolling has actually stopped; becoming opaque
*while* scrolling is unaffected because the scroll's own continuous relayout carries the alpha
change with it. This is a test-harness limitation, not a production one, so confirm the rest by
hand:

- Flinging the article list shows a thin pill at the right edge immediately, opaque while the list
  is still moving (including during fling deceleration, not just while a finger is down), then fades
  out roughly a second after it actually comes to rest. In both light and dark theme it stays legible
  over the article cards it overlaps.
- Starting a new scroll while the indicator is mid-fade snaps it back to opaque rather than letting
  it finish fading and reappear (no flicker).
- Search the article list, let results show, then clear the query and fling the now-restored base
  list — the indicator must still appear (this is the real-app instance of the swap
  `ScrollIndicatorOverlayTest.kt` automates at the composable level: `ArticleListPane` swaps between
  its base and search `LazyListState` through the same call site, and the indicator's own effect must
  follow that swap rather than staying latched onto whichever state was current the first time it
  composed).
- Scrolling to the very end of the list brings the thumb to the track's bottom edge, and it never
  dips under the navigation bar — check both three-button and gesture navigation.
- The feed list (as the sidebar and as the drawer) shows the same indicator, stopping above the
  drawer's own Settings footer row rather than covering it.
- Pressing down directly on the thumb and dragging never starts a feed reorder drag — the indicator
  carries no pointer input of its own, so the press reaches the list underneath and just scrolls.
  Long-pressing the same spot still opens the row's context menu.
- The feed list mixes row heights (sticky headers, folder headers, dividers), so the thumb's length
  visibly breathes a little during a scroll — that's expected (it's an estimate, the same one
  Android's own lists use) — but it must never overshoot the track or move opposite the scroll
  direction.
- Sending an article list forward with J/K or arrow keys (a tablet with a physical keyboard attached)
  also flashes the indicator briefly — this is the same native behavior as a `RecyclerView`'s own
  programmatic scroll, not a bug.
- Scrolling the setup screen at the largest font size (1.4×) shows the same indicator, clear of the
  status/navigation bars.
- With TalkBack on, swiping linearly through the article list never stops on the indicator — it adds
  no accessibility node of its own (also covered directly by `ScrollIndicatorOverlayTest.kt`).

### (Android) The article reader's scrollbar

`setNativeWebViewScrollbarColor` (`platform/NativeWebViewScrollbar.android.kt`) calls
`View#setVerticalScrollbarThumbDrawable`/`setHorizontalScrollbarThumbDrawable` directly on the
reader's `android.webkit.WebView` — no unit or instrumented test exercises this: it needs a real
`WebView` (not available to a JVM unit test) painting an actual pixel a human can look at (not
something an instrumented assertion can check either). Confirm by hand, on a device or emulator
running API 29+ (below that, this code path is a no-op by design):

- With the app theme set to dark, open an article with enough content to scroll — the scrollbar
  thumb is clearly visible against the dark reader background, not a light-theme grey that is
  nearly invisible there.
- Switch the app theme between light/dark/system without restarting, with an article already open —
  the thumb color follows immediately, matching the article list's own scroll indicator color.
- Open an article whose content is wider than the screen (a `<table>` or a `<pre>` block) and scroll
  it horizontally — the horizontal scrollbar thumb is colored the same way.
- Swipe to a neighboring article and back — each of the three pages the carousel keeps mounted
  (see "The article reader's swipe pager" below) shows the correctly colored scrollbar, not just the
  one that was active when the theme last changed.
- On a device with Material You (Android 12+), switch the wallpaper-derived dynamic color scheme —
  the scrollbar thumb follows the new `outline` color the same way the article list's own indicator
  does.

### (Android) The article reader's swipe pager

`ArticleSwipeNavTest.kt` / `ArticleSwipeGestureTest.kt` cover the gesture's own thresholds and
`ArticleReaderPagerSyncTest.kt` the page↔selection synchronization, but none of them hosts a real
`WebView`: whether a reading position actually survives a page staying composed, and how three live
`WebView`s behave on real hardware, can only be seen on a device. Confirm on a phone-sized
device/emulator unless a step says otherwise:

- Scroll partway into a long article, swipe to the next one, swipe back: **it resumes at the same
  place**, not at the top.
- Swipe two or more articles away and back: it starts from the top again (the expected limit of
  `ArticleWebViewCarousel`'s slot reuse — see `app-architecture.md`).
- Go back to the article list and reopen the same article: from the top again, likewise expected.
- Flick down through a long article repeatedly, letting some flicks come out diagonal while still
  travelling further vertically than horizontally — and let one of them start straight down and veer
  sideways halfway: the article never changes underneath. A flick that lands in the middle of such a
  run is refused on its start time alone (`SWIPE_AFTER_VERTICAL_LOCKOUT_MS`), whichever way it
  points.
- Then pause a beat and drag on a clear sideways slant: this one **does** turn the page — a diagonal
  is only refused for being vertical enough, not for being diagonal. A slant only just past 45° is
  still refused, since `swipeArmsHorizontally` wants horizontal travel comfortably past the vertical
  (`SWIPE_DIRECTION_RATIO`), not merely greater than it.
- During a swipe there is no blank band — the next article's own content is what comes in — and the
  drag tracks the finger smoothly.
- Swipe forward (to the next article) repeatedly, including between the same two articles several
  times in a row: the article being swiped away from never flashes blank at the start of the drag
  (a past regression — the pager's own lazily-composed page slots tore down and rebuilt the native
  `WebView` behind it; see `app-architecture.md`'s "Article Reader" section for the fix).
- At the first and last article, the drag still gives a little and springs back on release.
- With "unread only" on, keep swiping: the current page never disappears from under you and the
  pager never jumps.
- Trigger a background refresh or a cloud sync mid-swipe: the article on screen does not change.
- **Tablet width, right after launch** (two panes, nothing selected): the reader stays on its
  placeholder and the first article is *not* silently marked read. Selecting one from the list
  switches to the pager.
- Rotate between phone and tablet width: the article on screen stays the same one (its reading
  position is not expected to survive).
- On the lowest-spec device available, page back and forth for a while: three live `WebView`s do not
  make scrolling stutter or the app get killed.
- **Desktop** (`PaneLayout.Triple`): selecting an article still does not flicker the whole window,
  and J/K still moves between articles — that path keeps the single unconditionally-composed reader.
- Drag past the commit threshold (30% of the pane width), then slowly drag back below it and
  release with a slow, deliberate lift (well under the fling-velocity threshold) — a cancelled
  swipe: the article does not change, and its unread state (check the article list) is unaffected
  — a neighbouring page's body is fetched but must never be marked read on its own.
- Subscribe to a feed whose articles contain a self-navigating link or embed (e.g. a script that
  sets `location.href`, or a meta-refresh): swiping so that article becomes a *neighbour* (without
  swiping to it) never opens the system browser or navigates anywhere; it only does once the swipe
  actually lands on it.
- With TalkBack on: linear-swipe past the currently-open article's content — it must not continue
  into a neighbouring, unopened article's body. Use the "next/previous article" custom actions to
  move between articles — the destination's title is announced.

### (Android) The notification center row and the foreground alert Snackbar

Where the notification center's entry point is drawn is covered by
`NotificationCenterPlacementTest.kt`: a row in the feed list's footer, always shown, never in the
article list, and at a narrow layout reached through the drawer, whose button carries the count as a
badge (see "Notification Center" in `error-design.md`). The Snackbar's own policy by `ForegroundAlertSnackbarTest.kt` / `NotificationCenterViewModelTest.kt`.
What no test can cover is that the Snackbar is actually *visible* where the platform draws it, and
whether `LocalWindowInfo`'s focus flag behaves as assumed on a real device. Confirm on a phone-sized
device/emulator:

- With a cloud provider connected, launch in airplane mode: the startup sync fails and a Snackbar
  announces it, with an action that opens Settings directly on the Cloud sync category's screen.
- Subscribe to an unreachable feed URL, then refresh: the Snackbar's action lands on **that feed's
  article list**, not back on the feed list.
- With an article open, raise an alert: the Snackbar draws above the reader's `WebView`.
- The Snackbar does not collide with the navigation bar, with both 3-button and gesture navigation.
- Raise an alert while the settings dialog is open (or the notification shade is pulled down):
  nothing is announced then, and the Snackbar appears once it is closed. If it is instead announced
  and lost underneath, `LocalWindowInfo.isWindowFocused` does not go false for a Compose `Dialog`
  on this platform — record that as a known limitation rather than removing the gate.
- Rotate to landscape (two panes) and try a tablet-width device (three panes): exactly one
  notification row — in the drawer at two panes, in the sidebar at three — or, with the drawer
  closed, the drawer button's badge, showing the right count.
- With cloud sync connected, the feed list toolbar's icons — add feed, refresh and sync (sync is
  shown only while connected) — fit without wrapping, including at the OS's largest display size.
- At a phone width, in Settings ▸ Cloud sync with a provider connected: the provider name fits on
  one line and the two trailing icon buttons sit beside it on the same row (including at the OS's
  largest display size combined with the app's largest font size).
  - On an unconnected row, verify that the connect button reads as a `primary` fill.
  - On a connected row, verify that reset uses an `errorContainer` fill and disconnect uses an outline;
    both remain distinguishable against the connected row's teal background.
  - On both rows, long-press each icon to check its tooltip. While a reset is running, the spinner is
    visible against its container and the row's height doesn't change. Check in both light and dark
    themes.

### (Android) The URL-copied Snackbar

`ArticleUrlCopierTest.kt` covers when the shared copy handler shows the Snackbar; confirm on an
emulator that it really appears from every route:

- On API 26–32 at phone width, with the article list on screen (no reader), long-press a row →
  "Copy URL": exactly one "URL copied" Snackbar appears. Long-press a row other than the selected
  one at a tablet width and copy: again exactly one Snackbar, and the reader's copy button does not
  turn ✓ (it shows a different article). Copying from the reader's own button also shows exactly
  one, and its ✓ appears too. Copying twice quickly leaves one Snackbar on screen, not two in turn.
- On API 33+, none of those routes shows a Snackbar from the app (only the OS's own clipboard
  confirmation).

### (Android) Ctrl+Shift+R refresh-list shortcut

`HomePaneLayoutTest` covers `articleListOnScreen`; confirm on an emulator with a hardware keyboard:

- With the article list on screen (phone or tablet width, and a large tablet's 3-pane layout), Ctrl+Shift+R
  shows the pull-to-refresh indicator and refreshes the selected list's feeds, as a pull does.
- At phone width with an article open (the reader alone), Ctrl+Shift+R does nothing. Open the feed-list
  drawer at phone or tablet width: Ctrl+Shift+R does nothing until the drawer is closed again.
- While search results are showing, Ctrl+Shift+R does nothing.

### (Android) Reordering with TalkBack while renaming

`FeedListDragTest.kt` covers that no reorder action is exposed while a row is being renamed; confirm with
TalkBack on an emulator:

- Without an open editor, a feed or folder row's TalkBack actions menu offers "Move up"/"Move down"
  where a move is possible. Start renaming that row (long-press → Rename, or F2 on a hardware keyboard):
  while the editor is open, neither that row nor any other offers the move actions, and the drag handle
  does not start a drag. Close the editor (× or Enter): the actions come back.

### (Android) The settings category list

`SettingsEntryTest.kt`, `TabDialogBackTest.kt` and `SettingsDialogTabStateTest.kt` cover where Settings
opens and what a back step does; the Android screens themselves need an emulator or device:

- The feed list's Settings row opens the category list (titled "Settings"). Tapping a category opens its
  screen, titled with the category's name. The top bar's back arrow and the system back (gesture and
  3-button) both return to the list; from the list, either one closes Settings.
- A sync-error notification's action opens the Cloud sync category's screen directly; a new-version
  notification's action opens Updates, which checks for an update exactly once. Back from either returns
  to the list.
- Rotate on the list and on a category's screen: each stays where it was (including the category's
  scroll position).
- With TalkBack, every category row is read as one item with its name; the back arrow is read as "Back".
- At a tablet width, the list and a category's screen fill the dialog without clipping.

### (Android) Predictive back from the reader

`ReaderBackGestureTest.kt` covers the gesture's state machine, the pane offsets and the
commit/cancel/no-preview outcomes, and `NarrowPaneRowTest.kt` that the article list is composed behind
the reader during a preview without the reader being recreated. The gesture itself needs an emulator or
device at phone width (`PaneLayout.Single`), on Android 13 (with the developer option "Predictive back
animations"), 14, 15 and 16:

- Open an article from a scrolled article list, then start a back swipe from either edge and hold it:
  the reader slides with the finger and the article list shows behind it at the position it was left at.
  The reader's page does not flash blank or reload.
- Cancel the swipe (move back to the edge and release): the reader slides back into place, still showing
  the same page at the same scroll position, and the article list behind it has not moved or changed its
  selection when you later return to it.
- Complete the swipe: the reader slides out, the article list stays (no jump or re-scroll), and the row
  you were reading flashes once.
- With 3-button navigation, and on Android 13 without the developer option, Back returns to the list at
  once with the flash.
- Elsewhere, Back closes the open drawer (with its own predictive animation), closes the
  expanded search bar, dismisses dialogs and bottom sheets, steps through Settings (category screen →
  list → closed), and on the article list itself leaves the app (with the system's back-to-home preview).

### (Android) Restoring the reader after the process dies

`ReaderScrollRestorationTest` (`:shared`) covers the restore rule and `ReaderScrollRestorationSaverTest` the
saved state, but the process and renderer deaths themselves need an emulator or device. With an article whose
body is several screens long and contains images:

- Open the article, scroll about halfway down, press Home, then run `adb shell am kill works.merc.keryx`.
  Reopen Keryx from the recents screen: the same article is shown at the same position, and it stays there
  while the images load.
- Scroll the restored article (or tap it) while its images are still arriving: it stays where you moved it
  rather than jumping back.
- Kill the WebView renderer while the article is on screen (on a rootable emulator: `adb root`, then
  `adb shell pidof` the `sandboxed_process` running the WebView renderer and `adb shell kill` it): Keryx does
  not crash, and the article is shown again at the position it was at.
- With TalkBack on, repeat the first step, then scroll the restored article with TalkBack's two-finger swipe
  before its images finish loading: the page is not pulled back to the restored position.

### The reader's loading indicator

`ReaderLoadingIndicatorTest` (`:shared`) covers the rule, `ReaderLoadingBarTest` and
`ArticleDetailPaneTest` the Compose side, and `ReaderLoadingProgressTests` (`KeryxTests`) which
messages the SwiftUI reader accepts; the network itself needs a manual check. Throttle the network
(Network Link Conditioner on a Mac, the emulator's network speed setting on Android) and open an article:

- After a moment a thin bar appears along the bottom edge of the reader's toolbar (Android, Windows,
  Linux) or the top edge of the reader (macOS), or a spinning indicator near the top centre of the reader
  just below its toolbar (iOS), and goes once the text shows, even while images are still arriving. Nothing in the reader or the toolbar moves when it comes and goes.
- Without throttling, opening articles shows no bar at all.
- Switch quickly from a slow article to another: the bar follows the new article; on Android and iOS,
  swiping to a neighbour that has already loaded shows no bar.
- With TalkBack or VoiceOver, the bar is read as "Loading article" when focused, and nothing is
  announced when it appears.

### The reader shows the header before the body

`ReaderHeaderBeforeBodyTest` (`:shared`) covers when the header goes first, `ReaderHeaderPushTest`,
`ReaderDocumentTest` and `ArticleDetailPaneTest` the Compose side's order of pushes and its fallbacks,
`ReaderNeighbourHoldTest` the Android carousel's neighbour holding its document until the page on screen
has pushed its own (pushed in that order whichever side runs first, released at the timeout, on coming on
screen, never by an earlier selection or an earlier hold),
and `ReaderHeaderStageTests` (`KeryxTests`) which signals end the SwiftUI reader's header stage — the
header's paint, never its parse, a stale paint after an article switch, the timeout when no paint
comes, and a view out of sight loading its document directly; `ArticleWebViewHtmlTest` covers the
shared paint script and header-only document. Whether the engine paints the header and keeps it
painted needs a manual check. Serve a feed (a local server will do) whose
item's body starts with `<script src="…/slow.js"></script>`, a script the server answers only after
several seconds, and open it on each platform — macOS and iOS (WebKit) above all:

- Switching to that article from another one shows its title, feed name and date at once, while the
  loading indicator stays up; the body follows once the script has run. The header stays on screen for
  the whole wait; a reader that goes blank means the full document was loaded before the header had
  painted.
- Switch to another article while the slow one's header is showing: the other article shows, and the
  slow one's body never replaces it.
- Change the theme (or text size) while an ordinary article is on screen: it redraws in place, with no
  header-only step.
- On Android and iOS, once the article on screen has shown its body, swipe to a neighbour the reader has
  kept ready: it already shows its whole article (a view out of sight loads its document with no header
  stage of its own), and swiping back keeps the previous article's scroll position.
- On Android, swipe to a neighbour right after opening an article whose body is slow to arrive, before
  that body shows: the neighbour, still holding its document for the page on screen, shows its header
  first and fills in its body at once, with no further wait for the article it was swiped away from.
- On Android, with several articles whose bodies load the **same** slow script URL (sent with
  `Cache-Control: no-store`), open one of them from the list at a phone width, with no reader open before
  (so no page kept across the selection is still downloading that script) and its body stored already (so
  it arrives well within the hold's timeout): its body shows about as soon as with the control — each
  article given its own script URL — not after the neighbours' downloads of the same script as well. The
  time is what passes or fails; the order of the script requests in a server log is only something to
  look at when it fails, since pushing first does not guarantee Chromium's request order (see the entry in
  [known-issues.md](known-issues.md)).
- With a reading position restored after the process was killed in the background (see "(Android)
  Restoring the reader after the process dies" above), the article comes back at that position, not at the top.

### (iOS) The sidebar

The iOS sidebar is a UIKit collection view (see "Sidebar (iOS)" in [app-architecture.md](app-architecture.md));
its drop mapping is covered by `SidebarDropResolverTests`, but the gestures themselves need a simulator or
device. On an iPhone and an iPad (both orientations), with folders, unfoldered feeds and a tag:

- Long-press a feed row and drag it onto a collapsed folder's row: the row highlights, the folder opens
  after about half a second without becoming selected, and releasing moves the feed into it.
- Drag a feed onto the "No Folder" header: it leaves its folder. Drag it onto a tag row: the tag is
  attached (expand the tag to see it listed).
- Drag a feed between rows — within its folder, into another folder, to the end of a folder, below an empty
  folder, among the unfoldered feeds: a gap opens there and the feed lands in it, with no flicker while the
  finger rests over the opened gap.
- Over All/Starred, inside the tags, between the Folders header and the first folder, and just below a
  collapsed folder, the drag shows it is refused and releasing changes nothing.
- Drag a folder between folders: they reorder, and the folder is never highlighted as a drop target. A
  folder that was expanded when lifted is expanded again afterwards.
- A long press without moving opens the context menu (and selects the row); pressing and moving at once
  lifts the row instead. The row being renamed cannot be dragged.
- Tapping still selects (and on iPhone opens the article list); folder, tag and section disclosure states
  survive a relaunch.

### (iOS) The reader pager

The iOS reader's swipe pager is a `UIPageViewController` (see "Apple Native Apps (SwiftUI)" in
[app-architecture.md](app-architecture.md)); its neighbour lookup and retained range are covered by
`ReaderPageSourceTests`, but the paging itself needs a simulator or device. On an iPhone and an iPad (both
orientations), with a feed of a few dozen articles whose bodies are longer than a screen:

- Swiping moves to the next/previous article in the list's own order; at the first and last article it only
  springs back.
- Only the article a swipe comes to rest on is marked read; the neighbour that was visible beside it stays
  unread.
- Scroll down an article, swipe one article away and straight back: it is where it was. Swipe two away and
  back: it starts from the top.
- A drag that is mostly vertical scrolls the article instead of turning the page, and a swipe right after a
  flick scroll does not turn it either.
- Selecting another article in the list, or J/K from a hardware keyboard, moves the pager to it. While
  search results are showing, a swipe steps through the results.
- With VoiceOver on, a three-finger swipe turns the page.
- Rotating, or (iPad) switching between the reader-only and two-pane layouts, keeps the same article on
  screen.
- No crash (regression check for the v0.26.0 crash): pull to refresh a feed that gains new articles, open an
  article near the end of the list while the refresh is landing, and edge-swipe back to the list straight
  away; repeat, also opening and going back immediately, without a refresh.

### (iOS) Going back to the article list

`ArticleListScrollRequestTests` covers when the list counts as showing rows. Whether a scroll is carried
out once the list is back on screen, and the crash itself (v0.27.0's crash on going back, see "Article list (iOS)"
in [app-architecture.md](app-architecture.md)), need a simulator or device. On an iPhone, with a
feed of a few dozen articles:

- No crash: open an article, swipe through a few, and edge-swipe back to the list; repeat with the back
  button, and while a refresh or sync is landing. Also start an edge swipe, cancel it, and go back afterwards.
- After swiping past the rows that were on screen, going back shows the selected row, without the list
  jumping a long way once it is back.
- Open an article, send the app to the background and have iOS terminate it, relaunch into the reader, and go
  back: the selected row is shown, and the row touched next does not jump.
- Picking the same item again from the sidebar keeps the list where it was, and switching the filter goes
  back to the top.
- Pull the list, go back to the sidebar, pick the same item and pull again: the spinner shows both times.
  On iOS 17 or 18, where the pull also brings out the search field, the spinner stays up without
  flickering until the refresh finishes.
- Going back still flashes the row just read.
- On an iPad, selecting an article off screen with a hardware keyboard and switching the filter still scroll
  the list, in the three-pane layout and in portrait.

### (iOS) The article list title

On iOS 17 or 18 and on iOS 26 or later, each on an iPhone and an iPad:

- The list's name is in the bar from the start and stays there however far the list scrolls; choosing
  another feed names it there at once.
- On a narrow iPhone (iPhone SE) with a long feed name, the name is truncated in the bar and the mode
  menu and Mark All as Read stay toolbar buttons.
- An empty list, a Starred mode with nothing in it and a search with no results show their message with
  no heading above it.
- The search field: in the bottom bar on an iPhone from iOS 26, under the bar otherwise; on an iPad from
  iOS 26 it appears when the list is pulled down, and ⌘F opens it.

### (iOS) Restoring Home after termination

`HomeRestorationTests` covers when the restored column and reader position are used and withdrawn, and
`ReaderScrollRestorationTest` (`:shared`) the restore rule, but iOS's own termination and scene restoration
need a simulator or device. On an iPhone, with an article whose body is several screens long and contains
images, run Keryx from Xcode:

- Open the article, scroll about halfway down, go to the Home Screen, then stop the app from Xcode (iOS's
  own background termination keeps the scene's state the same way). Launch it again: the reader is shown at
  once — not the article list — on the same article at the same position, and it stays there while the
  images load.
- Do the same from the article list (no reader open): the relaunch shows the article list.
- Quit Keryx from the app switcher instead, then launch it again: it starts at the sidebar.
- With the article open, kill its WebContent process (on the simulator, `pkill -f com.apple.WebKit.WebContent`
  on the Mac; on a device, open enough other apps that iOS reclaims it), then return to Keryx: the article is
  shown again at the position it was at.
- With VoiceOver on, repeat the first step, then scroll the restored article with a three-finger swipe before
  its images finish loading: the page is not pulled back to the restored position.

### (SwiftUI) A slow or failed start

`StartupGateTests` covers what waits for the start and how each wait ends, and `KeryxSdkTest` the thread the database is
opened on, the cleanup after a failed or cancelled start, and that the start and a background refresh do not wait for
the id re-keys' initial load while `prepareHome` does (and restores a re-keyed tag filter validated), and that a close
stops a `prepareHome` still waiting. On macOS, point `KERYX_DATA_DIR` at a scratch directory
holding a `keryx.db` of an older schema version with a few hundred thousand articles, then launch the app binary:

- "Preparing your data…" appears and the window stays responsive; Home then opens on the saved filter and article.
- The saved theme and "start minimized" apply from the first moment, also while waiting.
- An `.opml` opened while waiting is imported once Home shows.
- The menu bar has its File menu while waiting (its items disabled), after any start, and once Home shows (enabled).
- With `PRAGMA user_version` set above the build's, the screen asks to update and offers no retry; with a database that
  cannot be read, "Try again" opens Home once the file has been repaired.

### (SwiftUI) Copy URL feedback

Every article "Copy URL" route in the SwiftUI app goes through `HomeObservable.copyArticleUrl`
(the decision itself is `ArticleUrlCopy`, covered by `ArticleUrlCopyTests`); confirm on screen, on
macOS (and on iPad, where the reader shares the screen with the list):

- Right-click (long-press, on iPad) an article row and choose "Copy URL": the reader's copy button
  flashes ✓, exactly as Article ▸ Copy URL (⌘⇧C) and the button itself do, and the pasteboard holds
  that article's URL.
- Feed ▸ Copy feed URL and Feed ▸ Copy site URL copy their URL but do **not** flash the reader's ✓
  (the reader shows an article, not that feed).
- (macOS) No toast appears for any of these: the reader's ✓ is the on-screen confirmation.
- (macOS) With VoiceOver on, open the context menu of a row the reader does not show from the keyboard
  (VO-Shift-M, which does not select the row) and choose "Copy URL": "URL copied" is announced once and
  the reader's ✓ does not flash.
- (iOS, iPhone and iPad) Long-press an article row that is not the one the reader shows and choose
  "Copy URL": a "URL copied" toast appears at the bottom of the screen and fades out after about two
  seconds, and the reader's ✓ does not flash. Copying again before it fades keeps it up for another two
  seconds rather than hiding it early.
- (iOS, iPhone width) Go back from the reader to the article list (the reader is no longer on screen),
  long-press a row (including the one just read) and choose "Copy URL": the toast appears. Copying from
  the reader's own button (and, with a hardware keyboard, ⌘⇧C) shows the toast as well as the ✓.
- (iOS) With VoiceOver on, copy a URL from a row's menu, and again from the reader's button: each copy
  is announced as "URL copied" exactly once, even if the menu is still closing as it is spoken, and the
  VoiceOver focus does not move to the toast. While it is up, swiping to it reads "URL copied".
- (iOS) With the article list sorted oldest first and the new-articles pill showing at its bottom, copy a
  URL: the toast appears above the pill rather than covering it, and both stay readable.

### (SwiftUI) Article row menu read state

The read item of the SwiftUI article row's context menu is labelled from the state the row is in once
the menu is open (the shared `articleReadAfterContextMenuOpen`, covered by
`ArticleReadAfterContextMenuOpenTest`), and each item sets that explicit state rather than toggling. On
macOS whether the open selects the row is predicted from the pointer hover
(`ArticleRowMenuState.opensBySelecting`, covered by `ArticleRowModelTests`), using the same hover the
right-click's selection runs on (`ContextMenuSelectionTracker`, covered by
`ContextMenuSelectionTrackerTests`). Whether SwiftUI rebuilds the
menu after the right-click's selection lands, and whether the hover prediction holds, can only be seen
in the running app; confirm:

- (macOS) With the pointer on an unread, unselected article row, right-click it: the row becomes
  selected (and read) and the menu says "Mark as unread". Choosing it leaves the article unread — as
  ⌘⇧U would right now. The star item still matches the article's current star state, and choosing it
  sets the opposite.
- (macOS) With the pointer away from the row (e.g. over the reader), move the VoiceOver cursor to an
  unread, unselected article row and open its menu with VO+Shift+M: the menu says "Mark as read"
  (the row's current state), and the row does not become selected. Choosing it marks the article
  read. (Opening it with VO+Shift+M while the pointer happens to rest on that row is the known
  limitation: the menu then says "Mark as unread", and choosing it changes nothing.)
- (macOS) Rest the pointer on a row and scroll the list with the keyboard or the scroll wheel so that a
  different, unread and unselected row ends up under the pointer without moving it, then right-click:
  the row now under the pointer is the one selected, and its menu says "Mark as unread".
- (macOS) Right-click the selected row after marking it unread: the menu says "Mark as read" and the
  article stays unread until that is chosen (the row is not selected again).
- (iOS) Long-press an unread row: nothing is selected, the menu says "Mark as read", and choosing it
  marks the article read.

### (SwiftUI) OPML from the File menu

The SwiftUI File menu's Import/Export only request the operation (`OpmlTransferObservable`, covered
by `OpmlTransferObservableTests`); confirm on macOS:

- File ▸ Import OPML… (⌘I) opens Settings on the Data tab and the open panel appears from there; the
  spinner and the result text (both counts when some feeds failed) appear on the Data tab. Export
  (⌘E) likewise ends with the result text on the Data tab.
- While an import runs, File ▸ Import/Export are disabled.
- While the export's save panel is open, both buttons are disabled; after Cancel (on iOS, also after swiping the panel
  down) they work again, no result text appears, and the next export opens the panel.
- While another process keeps the database from being read, Export shows the spinner and the window stays responsive; the
  panel opens once it is released, or not at all if the window was closed meanwhile. With a scratch database, a POSIX
  write lock on bytes 120–127 of `keryx.db-shm` (SQLite's WAL locks; Python's `fcntl.lockf`) does this — `BEGIN
  EXCLUSIVE` does not, since it never blocks a reader in WAL mode.

### Links sent to Keryx

The URL handling is covered by `SharedFeedUrlTest`, `AddFeedRequestsTest`, `IncomingLinkTest` (Android's
routing), `AddFeedRequestOpenerTest` (Compose reopening the dialog for a request), `AddFeedPreviewResolverTest`
(the site's feed search), `AddFeedPreviewerTest`, `ShareExtensionSdkTest` (the extension's confirm handing the chosen feeds over, `appleTest`),
`SharedLinkInboxTests`, `SharedSubscriptionApplierTests` and `AddFeedLinkDeliveryTests`; the routes themselves need a device. On iOS (Simulator
or device), on macOS (both a running and a quit Keryx), and on Android:

- Share a feed's URL, then a page that links to a feed, from Safari (Android: from a browser) to Keryx. On iOS and
  macOS the share sheet shows "Add feed" and previews at once (the page offers its feeds as candidates); subscribing
  says the subscription is confirmed, and bringing Keryx to the front (on macOS, with Keryx running, at once) adds the
  feed at the end of the feeds in no folder. Android opens the dialog in Keryx at once.
- On iOS and macOS, share a page of a site with no feed: the share sheet says so and offers "Send to Keryx"; after it
  and "Done", bringing Keryx to the front opens "Add feed" with the URL filled in, on an iPhone with the reader
  showing too. Confirm a feed in the share sheet, then make it unreachable (turn the network off, or stop a local
  server) before bringing Keryx to the front: "Add feed" opens with the shared link.
- In the items below, on iOS and macOS, "share a page" means handing it over with "Send to Keryx" (a page of a site
  with no feed offers it).
- Share a page whose URL ends in `!` or `.` (`https://example.com/news/wow!`): the URL is filled in with it.
- Share two pages before opening Keryx: only the second is shown, and it is not shown again on the next
  launch or activation.
- On iOS and macOS, share plain text with no link (from Notes, say): the extension says there is no link to send,
  and Keryx shows nothing. Share a page, then such text: the page is still shown.
- On iOS and macOS, share a page, then open a `feed:` link before bringing Keryx to the front: the `feed:` link is
  shown.
- Share while "Add feed" is open: what was typed is replaced. Share during first-run Setup: the dialog
  appears once Setup is done. On iOS, share while Settings or "New folder" is open: the dialog appears
  once that sheet is closed; the same with the notification center or a tag's color picker open.
- Open a `feed://example.com/feed` and a `feed:https://example.com/feed` link (Safari on iOS and macOS, a
  browser on Android): "Add feed" opens with `example.com/feed` and `https://example.com/feed`.
- Enter an article URL of a site whose article pages link to no feed: candidates found on its top page or
  at the usual feed paths are offered. On a site with no feed at all, the dialog says so and to enter the feed's
  URL, rather than that the feed format could not be parsed.
- The existing routes still open "Add feed" (the feed list's menu, the empty list's button, ⌘N); ⌘N with
  the dialog open keeps what was typed, and ⌘N just after launch leaves the focus in the URL field.

### Quitting during Setup

With a scratch data directory, launch to Setup and quit without choosing anything. The directory is set per platform,
as `AppDirs` reads it: `KERYX_DATA_DIR` for the macOS app, `XDG_DATA_HOME` on Linux, `APPDATA` on Windows (a separate home
directory isolates neither: both variables come first), and `-Duser.home` for the desktop build on macOS. Try it also after changing the theme
in Settings (macOS) and after resizing the window (desktop). The next launch shows Setup again, and no
`local_settings.json` exists. After "Use locally only", it opens Home.

### (SwiftUI) Setup on a small screen

`SetupView` scrolls when its content does not fit; that layout can only be seen in the running app.
Delete and reinstall the app to bring first-run Setup back, then confirm:

- (iOS) On an iPhone SE (3rd generation) in portrait and landscape, at the largest Dynamic Type
  size, in English and Japanese: no text is truncated with "…" (it wraps instead), every cloud
  provider button can be reached by scrolling, and the scroll indicator flashes briefly as the
  screen appears.
- (iOS) On a large iPhone and an iPad, where everything fits: the content is vertically centered and
  does not bounce when dragged.
- (macOS) Shrink the window to its minimum: both option cards are still shown in full, with nothing
  truncated or cut off. At the default window size nothing scrolls until a connection is in progress
  or an error is shown below the cards.

### Leaving a cloud storage with texts not downloaded

On each platform, with a second device that deleted (cleaned up) some articles before this one joined:

- Settings ▸ Cloud sync ▸ Disconnect, and choosing another provider: the confirmation tells how many articles' texts are not on this device, all
  of it readable (on a phone too), with "Download first". Cancel leaves everything as it is.
- "Download first" closes the confirmation, and the row shows the sync's progress; the provider stays connected afterwards. Asking again shows no number.
- While a sync or refresh runs, the button is disabled and the text says why. (Compose) It becomes available when that ends.
- With every text on the device, the confirmation is the short one, without the button.

### Nextcloud

Use test servers only (never a real account): the official `nextcloud` Docker image behind HTTPS with a
certificate the OS trusts (see [setup.md](setup.md)'s "Testing Nextcloud locally"), at the newest stable
release and the oldest maintained one.

- **Each platform** (Windows, Linux, Android including the F-Droid build, macOS, iOS): connect from Setup and
  from Settings ▸ Cloud sync; a mistyped address, a `http://` address and a server that is not Nextcloud each
  show their own message in the dialog; an account with two-factor authentication connects; aborting while
  the sign-in is pending works (and closes the sign-in page on Apple); switching from another provider (the
  server dialog appears only after the switch is confirmed, and cancelling it keeps the old connection) and
  reconnecting (the dialog starts from the stored server) both work.
- **Two devices** editing and syncing at the same time converge through the conflict retry.
- **Reset sync data** writes a new `keryx-sync.json` generation and base in the `Keryx` folder, leaving the old
  generation's files in place.
- **Disconnect** removes the app password from the server's Settings ▸ Security ▸ Devices & sessions.
- **Only on real devices / servers:**
  - iOS / macOS: an `ASWebAuthenticationSession` opened with no callback scheme is closed by `cancel()` once the
    sign-in completes.
  - Android: the launch intent closes the Custom Tab and brings the app back to the front after the sign-in.
    If Android's background-activity-start restriction blocks it, returning by hand must still complete the
    connection (the app learns of the sign-in by polling).
  - Overwriting `PUT` and `MOVE` responses carry `OC-ETag` / `ETag` (an upload without one fails with
    "Missing ETag").
  - iOS and macOS 15 or later: connecting to a LAN server over HTTPS shows the local-network permission prompt
    with the English and Japanese explanation; the built `.app`'s `Info.plist` has
    `NSLocalNetworkUsageDescription` and `ja.lproj/InfoPlist.strings` its Japanese text.

### In-App Update

Nothing past `canInstallAndroidApkUpdate`/the pure state-machine functions is exercised by an
automated test (see "Known uncovered areas" above) — the whole self-replace/installer path needs a
real, packaged build. Build with `./gradlew :composeApp:createDistributable` (not `:run`, which has
no `jpackage.app-path` and is always treated as a development install — see `InstallLocation.desktop.kt`)
and launch the packaged app, not a developer's own already-installed copy: **the first self-replace
test on any platform should run against a throwaway copy** of the `.app`/install directory, in case
a rollback path has a bug that leaves it damaged.

- **macOS**: launch an older build, trigger the tray/Updates-tab download, let it verify and reach
  "ready to install", then install. Confirm the app relaunches at the new version, `xattr -l` on the
  new `.app` shows no `com.apple.quarantine` (this app wrote the file itself — see
  `background-update.md`'s "In-App Update"), and the old `.app` is gone (not left as a stray `.old`
  directory next to it). Then check the swapped-in bundle itself, since these are the two things no
  automated test on any platform can reach and "it relaunched" does not imply either:
  - `codesign --verify --strict --deep` on the relaunched `.app` passes, and `codesign -dv` still
    reports the same `flags=`/`hashes=13+N` as the downloaded asset — a bundle can relaunch fine and
    still have lost its entitlements or its seal (see [build.md](build.md)).
  - `find <app>/Contents/runtime -type l | wc -l` is non-zero, i.e. the bundled JDK's
    `legal/` symlinks came through the archive round trip as links. A regression here otherwise
    shows up only as "the install failed", with nothing naming the cause.
  - Run it once more with the install directory on a **second volume** (a RAM disk —
    `hdiutil attach -nomount ram://…` — or a scratch APFS volume), so the cross-volume staging copy
    (`FileSystemExtras.copyTree`) is actually exercised. The default `~/Library/Caches` +
    `/Applications` layout is always same-volume, so an ordinary run never enters that code at all.
- **Windows (MSI-installed)**: same flow; confirm the UAC elevation prompt appears once, the app
  relaunches at the new version from the same install path, and declining the UAC prompt (or the
  upgrade otherwise failing) still relaunches the previous, still-working install rather than
  leaving nothing running.
- **Windows / Linux (portable ZIP)**: same self-replace flow as macOS; confirm the relaunched app
  runs from the same directory and no `.new`/`.old` sibling directories are left behind.
- **Linux (deb/rpm)**: confirm the Updates tab falls back to its release-page link rather than
  offering a download, and that the tray/Help item ("New version available") opens that tab and
  re-checks rather than offering a download or opening the browser — `updatePlan` always returns
  `OpenReleasePage` for `LINUX_PACKAGE`.
- **Tray/Help update item, every desktop platform**: with the window hidden to the tray, click the
  tray's update item in each outcome — up to date, a failed check (network off), an update this
  install can't apply (deb/rpm, or a translocated macOS `.app`), and an installable one. Every time
  the window comes to front with Settings ▸ Updates open, and the result (up to date / the error
  with Retry / the release-page link / the download progress) is shown inline there, exactly as
  after pressing "Check for updates" on the tab itself; nothing else (no dialog, no browser) appears.
  Opening the tab this way must not start a second check (one "Checking…" only).
- **Android**: sideload a `github`-flavor APK (see `build.md`'s flavor split), trigger a download
  and install, and confirm the OS's own install-confirmation dialog appears and the app updates in
  place. Separately, sideload a `play`-flavor APK and confirm the Updates tab never offers a
  download at all (`canInstallAndroidApkUpdate` requires `REQUEST_INSTALL_PACKAGES`, which only the
  `github` manifest declares). An `fdroid`-flavor build goes one step further — there is no Updates
  category in Settings at all, and Google Drive is not among the cloud providers (Dropbox, OneDrive
  and local-only are). If "install unknown apps" hasn't been granted yet, confirm clicking
  install opens that system settings screen instead of a session, and that returning without
  granting it leaves the Updates tab back at "ready to install" rather than stuck. Both the
  sideloaded APK and the release it updates to have to be signed with the **same** key, since
  Android will not let one replace the other otherwise — so a debug build cannot stand in for
  either half, and going back to `installGithubDebug` afterwards needs
  `./gradlew :androidApp:uninstallGithubDebug` first (see [setup.md](setup.md)'s "Common Issues").
  This also means the `github`- and `play`-flavor sideloads above can't simply be installed one
  after the other on the same device if a local `android.upload.keystore.*` is configured (see
  `build.md`'s "Publishing to Google Play") — both flavors share `works.merc.keryx` as their
  `applicationId`, so `play` then carries a different signing certificate than `github` and the
  second install fails as an update conflict; uninstall the first flavor before sideloading the
  other, or use two separate devices/profiles.
- **Failure paths, each platform**: cancel a download mid-transfer (state returns to `Available`,
  not `Failed`, and the `.part` file is gone); disconnect the network mid-download (state becomes
  `Failed` with a retry action); fill the disk before starting a download (the pre-flight free-space
  check refuses before any bytes are written). On desktop, killing the app between "ready to
  install" and clicking Install, then relaunching, should re-offer the same version as `Available`
  again on the next check rather than resuming a stale `Ready`.
