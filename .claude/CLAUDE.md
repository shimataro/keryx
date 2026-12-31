# Keryx (Kotlin Multiplatform)

A cross-platform RSS reader (Kotlin Multiplatform / Compose Multiplatform).
Local-first, Dropbox / OneDrive / Google Drive sync, no account required.

Windows, Linux and Android run the Compose Multiplatform UI; macOS and iOS run a native
SwiftUI app that shares its logic through `:shared` (see `docs/external-spec.md` §2).

## Working language

Reply in the language of the user's most recent message (when that message is only a URL,
path or command, use the conversation's language), including plans and headers. Quoted English
code, logs or docs do not change it. Source code, log/exception text, and identifiers stay in
English (constraint #9).

## Documentation

**Always loaded** (imported at session start):

- @../docs/external-spec.md — External spec & technology choices
- @../docs/error-design.md — Error design & Result type

**Read on demand** — these are deliberately *not* imported (together they are well over
100k tokens, so importing them would cost that every session, and the instruction files
loaded at startup must stay under the harness's 150k-character total). Read the relevant one
before doing that kind of work; don't work from memory:

- `docs/db-schema.md` — **read before changing `.sq` / `.sqm` files, queries, migrations,
  `local_settings.json`, or the FTS index.**

- `docs/sync-architecture.md` — **read before changing sync, merge SQL, or cloud storage.**
  `.claude/rules/sync-merge.md` auto-loads on those files and points back here.
- `docs/app-architecture.md` — read before changing architecture, directory structure,
  platform abstractions, or navigation/pane layout.
- `docs/background-update.md` — read before changing background refresh, notifications, or
  WorkManager behavior.
- `docs/setup.md` — read when setting up the development environment or troubleshooting
  build/runtime dependencies.
- `docs/testing.md` — read before writing tests or producing manual-QA steps
- `docs/build.md` — read before build/packaging/release work or API-key setup
- `docs/known-issues.md` — known defects deliberately left unfixed, with the evidence, so
  investigations aren't repeated. Read before investigating a bug in an area it covers.
- UI/Compose style guidelines → the **`ui-guidelines` skill** (invoke it when
  adding/modifying Compose under `ui/` or SwiftUI under `appleApp/`: standard
  components over custom drawing, pane tones, divider policy, article card
  style, flat native-feel components, dialog/popup conventions)
- **`README.md` is user-facing only.** It must not mention frameworks,
  languages, libraries, or directory structure — that architecture/implementation
  detail belongs in the `docs/*.md` files above. If a technical detail seems
  worth adding to the README, put a user-facing summary and a link there
  instead, and write the detail in the relevant `docs/` file.

## Commands

```bash
./gradlew build                      # Compile all source sets + run tests
./gradlew :shared:desktopTest :composeApp:desktopTest  # Run tests only
./gradlew :composeApp:run            # Run the desktop app
./gradlew :composeApp:packageDmg     # Package (macOS; use packageMsi/packageDeb on Windows/Linux)
./gradlew :shared:macosArm64Test :shared:iosSimulatorArm64Test  # Apple-target tests (Mac + Xcode)
./gradlew :shared:assembleKeryxSharedReleaseXCFramework         # Framework for the SwiftUI app

# appleApp/ (SwiftUI, macOS + iOS — XcodeGen project, see docs/build.md)
cd appleApp && xcodegen generate                                # (re)generate Keryx.xcodeproj from project.yml
xcodebuild -scheme Keryx -destination 'platform=macOS' build     # Build the SwiftUI app (macOS)
xcodebuild -scheme Keryx -destination 'platform=macOS' test      # Run KeryxTests (Swift Testing)
xcodebuild -scheme Keryx -destination 'generic/platform=iOS Simulator' build  # Build (iOS Simulator)
```

## Branching

When a turn has changed tracked files while the current branch is a version branch
(`v0`, `v1`, … — anything matching `v*`, the default/integration branch), do not
leave the edits on that branch. After making the changes, offer a few candidate
branch names (best first) as choices via the `AskUserQuestion` tool. Once the user
picks one — or supplies their own via "Other" — create that branch and switch to it
(`git switch -c <name>` / `git checkout -b <name>` carries the uncommitted changes
along — no stash needed); the user's selection is the agreement to create it. Never
create or switch branches without the user's selection or explicit name.

Branch names follow the repo convention `<type>/<kebab-summary>`, where `<type>` is
the Conventional Commits type of the change (`feat`, `fix`, `refactor`, `docs`,
`chore`, `build`, `test`, `ci`, `perf`, `style`), e.g. `feat/m17n-english`,
`refactor/split-oversized-ui-panes`. Candidates follow this convention. Once on a
feature branch (i.e. not `v*`), this rule no longer triggers.

## Commit messages

After implementing a plan that changes source code, output a concise commit
message in English for the resulting diff (`git diff`). Do not commit unless
asked, except when the user has explicitly approved auto-commit. Follow the
repo's Conventional Commits style (`fix(scope): ...`, `docs(scope): ...`, etc.).

When changes are not committed, generate a commit comment from the diff and
present it to the user so they can review or use it manually.

## Bug fixes

When fixing a bug, prefer the **root-cause fix over the smallest diff**. A change
that resolves the underlying cause is preferred over a small change that only
papers over the symptom (a stopgap / workaround) — do not optimize for minimal
change at the expense of actually fixing the problem. If only a workaround is
feasible (the root cause is external, or a proper fix is genuinely out of scope),
say so explicitly and note what the real fix would be, rather than presenting the
workaround as a complete fix. (This concerns *bug fixing*; behavior-preserving
refactors and perf work still follow the small, independently-revertible-batch
discipline of the `refactor` / `perf-tune` skills.)

## Error handling and race conditions

**Improbable is not impossible — "it practically never happens" means "it will happen someday".**
Every failure path, and every interleaving that produces a wrong result or breaks a required outcome,
that reading the code shows to be reachable is a defect to close, however narrow its window: two operations completing within the same millisecond, a
cancellation between two steps, a check-then-act gap (TOCTOU), concurrent operations finishing in the
other order, a sync merge or another process/device writing in between, an exception thrown halfway
through a multi-step update.

- **Close it structurally; never just narrow the window.** Use a mutex, an atomic operation or
  conditional `UPDATE`, a transaction, a latest-wins token, or `finally` / `NonCancellable` cleanup.
  A `delay` used for ordering, a retry that relies on timing, or an assumption that "this side
  finishes first" does not close a hole.
- **Rate it by consequence, not likelihood.** A narrow window never lowers a finding's severity or
  makes it optional (`.claude/etc/review/common.md` §4–§6).
- **A race fix is tested by forcing the interleaving**, not by hoping a loop hits the window
  (`docs/testing.md` "Conventions").
- **A hole that genuinely cannot be closed** — its root cause is external, or closing it needs a
  redesign outside the scope of the change that found it — is recorded in `docs/known-issues.md`
  with what a real fix would need, and reported to the user as such (see "Bug fixes" above). "It is rare" is never the reason.

## Review

Code review runs through the **`reviewer` agent**, which dispatches to eleven specialists
(`review-security`, `review-data-integrity`, `review-sync-merge`, `review-concurrency`,
`review-architecture`, `review-performance`, `review-ui`, `review-state-consistency`,
`review-quality`, `review-verification`, `review-docs`) and merges their findings into one
numbered report. Shared conventions: `.claude/etc/review/common.md`.

- Start it in the **foreground** (`run_in_background: false`).
- **Announce the range in one line before launching it** — the agent's own pre-flight output never
  reaches the user. Name a perspective only if the user did; the auto-dispatched set is unknown
  until the report returns.
- **Relay the report verbatim** — do not summarize, renumber, or collapse its tables. The user acts
  on those numbers. Its templates are written in English; emit the report in the session's reply
  language per "Working language" above.

A follow-up may name a number, a severity, or a perspective. Accept the obvious variants in whatever
language it arrives in — severity（重要度 / 重大度）, High（高）, #1 / "the first one"（1 番）,
"only the security ones"（セキュリティのものだけ）. Four cases have a fixed answer:

| Case | Rule |
| --- | --- |
| "all the High ones"（High を全部） vs the Needs-confirmation section | Low-confidence findings sit in Needs confirmation whatever their severity and are **not** included; pull them in only by number or by an explicit request for them |
| Two reports in the conversation | Resolve against the **most recent**, and say which finding you are starting on |
| The report has left the context | Do not guess a number — say so and offer to re-run the review |
| Nothing matches the instruction | Say so rather than picking the nearest finding |

Before fixing a `Medium`- or `Low`-confidence finding — however it was selected (by number, by an
explicit request, or in bulk) — confirm it yourself per `.claude/etc/temporary-instrumentation.md`.
Confirm every selected Medium/Low finding before starting any fix or delegation, so no probe has to
go into a file a fix already changed; then hand `implementer` the recorded evidence, and delegate
nothing for a finding the evidence disproved.
Delegate heavy implementation to `implementer` and tests to `test-writer`. Finish with a table of
number / finding / outcome (fixed, or not addressed with the reason — a finding the evidence
disproved is "not addressed: disproved by evidence", and one it could neither confirm nor refute is
"not addressed: could not be confirmed", each with what was observed or checked), and if a fix could
affect another perspective, offer to re-run just that one.

**Exception — direct dispatch.** The `refactor` and `perf-tune` skills call specific `review-*`
specialists directly instead of going through `reviewer`: each already knows exactly which
perspectives its own work can affect, so the dispatch layer above would only add cost. They still
follow the shape of `reviewer`'s report contract (continuous numbering, reporting an unchecked
perspective) at the point they define it — see each skill's own constraint-review step.

## Architecture

Layered: UI (Compose) → ViewModel (androidx.lifecycle + Koin) → Repository → DataSource (SQLDelight / Ktor)

```text
shared/src/                      # UI-framework-free (also consumed by the Apple native app)
├── commonMain/kotlin/works/merc/keryx/app/
│   ├── core/       # Constants, error types, Result, date parsing, Clock
│   ├── data/       # DataSource (SQLDelight / FeedFetcher / CloudStorage / OPML)
│   ├── domain/     # Repositories + sync (CloudSession, SyncRepository, MergeSql)
│   ├── platform/   # non-Compose expect declarations (AppDirs, DatabaseMerger, Gzip, …)
│   ├── presentation/ # UI-framework-free screen state (HomeViewModel, feed-list rules)
│   └── di/         # sharedModule + updateModule, HttpClientFactory
├── commonMain/sqldelight/       # .sq schema + queries
├── jvmCommonMain/, desktopMain/, androidMain/   # actuals for the expects above
├── appleMain/                   # Apple actuals + sdk/KeryxSdk.kt (the framework's Swift-facing API)
├── macosMain/, iosMain/         # AppKit / UIKit differences within the Apple actuals
├── commonTest/                  # pure + MockEngine (Ktor) tests (also run on Kotlin/Native)
├── desktopTest/                 # SQLDelight (in-memory / file) DB tests
├── appleTest/, macosTest/       # Apple-actual tests (Keychain: macosTest)
└── androidDeviceTest/           # instrumented tests (run on CI's emulator)
composeApp/src/                  # Compose UI for desktop + Android (depends on :shared)
├── commonMain/kotlin/works/merc/keryx/app/
│   ├── ui/         # Compose screens + Compose-side ViewModels + theme + i18n
│   ├── platform/   # Compose-typed expect declarations (NativeMenu, BackHandler, …)
│   └── di/         # appModule + expect platformModule
├── commonMain/composeResources/ # values/ (English, default) + values-ja/ strings.xml (i18n), drawable (tray icons)
├── desktopMain/kotlin/…/        # main.kt, tray, app menu, token storages, update installer
├── androidMain/kotlin/…/        # Android startup, WorkManager refresh, Keystore token storage, OAuth/share/OPML intents
├── commonTest/, desktopTest/    # UI + ViewModel tests
└── androidDeviceTest/           # instrumented tests (not yet run on CI)
androidApp/src/                  # Android application: manifest, MainActivity, KeryxApplication; flavors github / play / fdroid
                                 #   (gms/ is the source dir github + play share to reach androidGms)
androidGms/src/                  # Google Play services code (Google Drive on Android); github + play flavors only, never fdroid
testing/src/                     # test-only helpers (DbTestSupport, fakes) for both modules
appleApp/                        # SwiftUI app (macOS + iOS), consumes :shared as KeryxShared.xcframework
├── project.yml                  # XcodeGen source of truth — Keryx.xcodeproj is generated, never committed
├── Scripts/                     # build-shared.sh (prebuild: assembles the XCFramework + string catalog),
│                                #   verify-store-requirements.sh
├── Config/                      # Shared.xcconfig (includes ../Local.xcconfig)
├── Local.xcconfig               # gitignored, for the real signing team (copy Local.xcconfig.example)
├── Keryx/
│   ├── App/        # KeryxApp, AppModel (owns KeryxSdk), StartupGate, startup waiting/failure views
│   ├── Bridge/     # StateFlow -> @Observable adapters
│   ├── Home/       # SwiftUI screens (feed list, article list, reader)
│   ├── Settings/, Setup/  # settings tabs, first-run setup
│   ├── Platform/   # L()/LF() string lookup, OAuth session, background refresh, badges, VoiceOver
│   ├── Update/     # Sparkle updater (macOS)
│   └── Resources/  # assets, app icon, PrivacyInfo.xcprivacy
└── KeryxTests/                  # Swift Testing, standalone (non-hosted) bundle
```

The package root is `works.merc.keryx.app` (reverse-DNS of `keryx.merc.works`).

## Critical constraints — DO NOT violate without explicit user approval

1. **`articles_fts` is runtime-only (`FtsManager`, raw SQL) — never in a `.sq`
   file, and the live table is never DROPped.** Hot paths index incrementally
   (`indexMissing()`), never a full `'rebuild'`; the index never leaves the
   device — transport files are built from the synced tables only — so nothing
   drops it and concurrent searches never hit `no such table`.
   Full mechanism (daily rebuild heal, `ensureIndexed`, `busy_timeout`) →
   `.claude/rules/fts-index.md` (auto-loads when the Read, Edit or Write tool touches a
   file matching its `paths:` — FTS / sync / driver code. Changing one through a shell
   command such as `sed -i` does not trigger it, so read the rule yourself then).
2. **The ATTACH-DATABASE merge runs through `platform/DatabaseMerger`, NOT the
   SQLDelight driver** (the desktop driver runs each statement on any of several
   kept connections, so the next merge statement might not see an `ATTACH`).
   Details → `.claude/rules/sync-merge.md`.
3. **No hardcoded user-facing strings.** All UI text goes through Compose
   Multiplatform resources. Two locales ship: `composeResources/values/strings.xml`
   (English — the default, and the fallback for any unsupported language) and
   `composeResources/values-ja/strings.xml` (Japanese). **The two must define the
   same key set**; a key added to one and not the other is a bug. The mechanism
   applies to every string a user can see — including tray/notification text built
   outside composition (see `NotificationMessages` + `getString`). Note that a
   hardcoded *English* literal is now as much a violation as a Japanese one, so
   grepping for Japanese characters no longer finds every case. The Apple app's
   String Catalog is **generated** from these same files
   (`./gradlew :composeApp:generateStringCatalog`) — and so are its localized
   Info.plist usage descriptions (`apple_infoplist_*` keys → `InfoPlist.xcstrings`,
   mapped to their Info.plist key in that task's `infoPlistKeys`); never hand-edit a
   `.xcstrings`, and never let shared (`:shared`) code produce user-facing text —
   it emits `NotificationText`/`ErrorKind` data that each UI localizes.
4. **Platform-specific code stays behind `commonMain` `expect` declarations** —
   e.g. `AppDirs`, `BrowserOpener`, `FilePicker`, `DatabaseDriverFactory`,
   `DatabaseMerger`, `TransportConnections`, `Gzip`, `Sha256`, `CloudStorageAvailability`,
   `platformModule`. That list is illustrative, not exhaustive: the real set is
   whatever `commonMain` declares `expect` (mostly under `platform/`, but also spanning
   `core/`, `data/cloud/`, and `di/`) — `grep -rn "expect " shared/src/commonMain composeApp/src/commonMain` for
   the current one, rather than trusting a count here that will drift.
   Desktop implementations live in `desktopMain`, Android ones in `androidMain`,
   and Apple (macOS/iOS) ones in `shared/src/appleMain` (`macosMain`/`iosMain`
   for AppKit/UIKit differences) — a new `:shared` expect needs all three. Code with no Compose/UI dependency belongs in the
   `:shared` module (never import Compose, Compose Resources, AWT/Swing or an
   Android UI API there); `:composeApp` holds the Compose UI.
5. **Follow the design docs.** Do not change the sync algorithm, merge SQL
   semantics, error taxonomy, or feature scope on your own judgment. If
   something in the docs seems wrong, ask before deviating. Sync guarantees **eventual
   consistency** — convergence (strong eventual consistency), delivery and progress, defined in
   `docs/sync-architecture.md` "Design Philosophy"; a change that breaks any of them needs the
   user's approval and a `docs/known-issues.md` entry. `docs/sync-architecture.md`
   is not imported into the session — **Read it before touching sync, merge SQL,
   `DatabaseMerger`, `DeltaSync`, `DeltaExporter`, `TransportFiles`, or any `data/cloud/`
   storage class.**
6. **Riverpod does not exist here** — state management is androidx.lifecycle
   ViewModels resolved via Koin.
7. **New features and bug fixes must come with tests.** Except for UI-only
   changes with no runtime logic (visual tweaks, layout), new or changed logic
   in `domain/`, `data/`, or ViewModels needs a corresponding test in
   `commonTest/`/`desktopTest/`. Read `docs/testing.md` for conventions;
   delegate the actual writing to the `test-writer` agent if useful.
8. **Third-party libraries that require license attribution go in
   `THIRD-PARTY-LICENSES.md`** (repo root). When adding or removing a shipped
   runtime dependency in `gradle/libs.versions.toml` whose license requires
   attribution (Apache-2.0, MIT, BSD, etc.), add/remove its row (library name /
   SPDX / project URL) there too — keep the two in sync. This applies equally to
   **bundled third-party resources that are not Gradle dependencies** (e.g. icon
   assets under `composeResources/`) whose license requires attribution: add/remove
   their row on the same event. Test-only dependencies
   are excluded. This file is surfaced in-app via the About dialog's
   Open Source Licenses link (`LICENSES_URL` in `ui/settings/AboutLicenses.kt`),
   so it is the single source of truth — there is no hardcoded Kotlin list.
9. **Source code (comments, KDoc, log/exception messages, non-UI string
   literals) must be written in English**, regardless of the language used
   in conversation with the user (this file and `docs/*.md` are themselves
   in English — see "Working language" above for reply language; `docs/*.<lang>.md`
   are translations for readers — currently Japanese, `.ja.md` — and UI text goes through the localized
   resource files per constraint #3). Exceptions: (a) UI-facing strings
   still go through Compose Resources per #3 and are localized there (both
   shipped locales); (b)
   test assertions that must match actual rendered UI text (e.g.
   `onNodeWithText("...")` against a real `strings.xml` string) legitimately
   contain the Japanese string being asserted against — that's not a
   violation; (c) a comment inside a localized message file
   (`composeResources/values*/strings.xml`) is written in that file's own
   language — English in `values/`, Japanese in `values-ja/`, and likewise
   for any locale added later. This applies to comments added or changed from
   now on; existing comments are not rewritten. Comments in every other source
   file stay English.
10. **One action, one implementation — never a separate implementation per
    route or per UI.** An action with more than one route (toolbar button, menu
    bar, context menu, keyboard shortcut, gesture, accessibility action, tray)
    or more than one UI (Compose, SwiftUI) gets its effect, its enabled/disabled
    condition and its feedback from a single shared piece of code that every
    route calls. A route only collects its input (which item) and calls it; it
    never re-implements the effect, the enablement or the feedback. A decision
    both UIs need lives in `:shared` `presentation/` (a pure function or a
    ViewModel method); what stays per UI is the platform-side execution
    (clipboard, snackbar, window), and that is one handler per UI, not one per
    route. Adding a route to an existing action means calling its
    handler/predicate; if no shared one exists yet, extract it first, then add
    the route. Behavior → `docs/external-spec.md` §9; conventions → the
    `ui-guidelines` skill ("Actions with more than one route"); placement and
    examples → `docs/app-architecture.md` ("One implementation per action").

## Environment

- Kotlin 2.4.10 / Compose Multiplatform 1.11.1 / Gradle 9.7.1
- **Requires JDK 25 or later** as the JVM that launches `./gradlew` (i.e.
  `JAVA_HOME`). Compilation uses a JDK 25 toolchain auto-provisioned by the
  foojay-resolver plugin, but `:composeApp:run` executes with whatever JVM
  launched Gradle — if that's older than 25, you'll hit `UnsupportedClassVersionError`.
- SQLDelight 2.3.2, sqlite-jdbc 3.53.4.0, Ktor 3.5.2, Koin 4.2.2, coroutines 1.11.0
- Apple targets (`:shared` only): Xcode on an Apple Silicon Mac; SKIE 0.10.15
  shapes the framework's Swift API (check its Kotlin support before bumping Kotlin).
- Config cache is disabled (the `generateBuildConfig` task isn't cache-safe yet).
