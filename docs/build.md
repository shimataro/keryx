# Build & Packaging

[日本語](build.ja.md)

## Requirements

- **JDK 25 or later** (`JAVA_HOME`, the JVM that launches `./gradlew`).
  The JDK 25 compilation toolchain is auto-provisioned by Gradle's foojay-resolver.
  However, JavaExec tasks such as `:composeApp:run` are executed with the JVM that launched Gradle, so if it is older than 25 you will hit `UnsupportedClassVersionError` at runtime.
- Use the bundled wrapper (`./gradlew`, Gradle 9.7.1).
- **Android SDK** (`local.properties`' `sdk.dir` or the `ANDROID_HOME` environment variable) —
  both `:shared` and `:composeApp` configure an Android library target, so the root `./gradlew build`
  needs the SDK resolvable even for a desktop-only change. See [setup.md](setup.md) for install/AVD
  setup; a desktop-scoped task like `:composeApp:compileKotlinDesktop`/`:shared:desktopTest`/`:composeApp:desktopTest`
  avoids this requirement.

- **Xcode** (an Apple Silicon Mac only) for `:shared`'s Apple targets — the `KeryxShared` XCFramework
  (`./gradlew :shared:assembleKeryxSharedReleaseXCFramework`, output under
  `shared/build/XCFrameworks/release/`) and its macOS/iOS-simulator tests. Without Xcode (or on
  Linux/Windows) Gradle skips those targets and everything else builds as before.
  One consequence is a known, accepted limitation rather than a bug: the CodeQL workflow
  (`.github/workflows/codeql.yml`) runs on `ubuntu-latest`, where Gradle silently skips the Apple
  targets, so Apple-target source (`shared/src/appleMain`, `macosMain`, `iosMain` — e.g.
  `KeychainTokenStorage.kt`, `RawSqliteConnection.kt`, `DatabaseMerger.apple.kt`, `KeryxSdk.kt`)
  is never compiled under CodeQL's build tracer and gets no CodeQL coverage.

If a sandbox disables toolchain auto-download, enable it explicitly:
`./gradlew -Dorg.gradle.java.installations.auto-download=true ...`.

## Build & Run

```bash
./gradlew build                       # Compile all source sets + run tests
./gradlew :shared:desktopTest :composeApp:desktopTest  # Tests only
./gradlew :composeApp:run             # Launch the desktop app

./gradlew :androidApp:assembleDebug        # Build a debug APK
./gradlew :androidApp:installGithubDebug   # Build + install it on a connected device/emulator
```

`:androidApp` has a `distribution` product-flavor dimension (see "Android (APK / AAB)" below), so
installing is a per-variant task — there is no `installDebug`, and `githubDebug` is the only debug
variant (`playDebug` and `fdroidDebug` are disabled). `assembleDebug` remains an aggregate over the enabled debug
variants and so still works as written.

## Cloud Storage Integration

Specify API keys at build time to enable cloud storage (sync) integration.

Property values are referenced from [local.properties.example](../local.properties.example).
Copy this file to `local.properties` and edit it during the build.

Services without an API key will not show integration options. Nextcloud is the exception: it needs no key or
build setting at all (the user names their own server and signs in there), so every build — the F-Droid build
included — always offers it, and cloud sync therefore always appears.
**Only one cloud storage can be connected at a time**, and data cannot be distributed across multiple storages.

This is implemented via Gradle custom tasks in `shared/build.gradle.kts` (`generateBuildConfig`, plus `generateDesktopBuildConfig` for the desktop-only Google Drive credentials and `generateAppleBuildConfig` for the Apple app's own, secretless Google Drive client id — see "Apple (macOS / iOS)" below).

Below is how to obtain API keys for each service.

If the production Dropbox or OneDrive app registration is ever recreated, so that its App Key /
Client ID changes, update the `release.yml` secrets (`DROPBOX_APP_KEY` / `ONEDRIVE_CLIENT_ID`) and the
F-Droid recipe (the draft and the one in `fdroiddata`) together — the recipe has to build with the same
values for F-Droid to publish the release APK (see
[`distribution/fdroid/README.md`](../distribution/fdroid/README.md)).

### Dropbox

1. Create an app on [DBX Platform](https://www.dropbox.com/developers/apps/create)
   - If already created, search from [App Console](https://www.dropbox.com/developers/apps)
   - "Choose an API": `Scoped access`
   - "Choose the type of access you need": `App folder`
   - This grants access only to the app-specific folder, not arbitrary files in the drive.
2. In "Settings", configure the following:
   - "Redirect URIs": `keryx://oauth2/callback`
   - "Allow public clients (Implicit Grant & PKCE)": `Allow`
3. Check the following in "Permissions":
   - `files.content.write`
   - `files.content.read`
4. Specify the "App key" in `local.properties` (copy of [local.properties.example](../local.properties.example)).

### Google Drive

1. Create a project in the [Google Cloud Console](https://console.cloud.google.com)
2. Navigate to "APIs & Services" → "Library" and find the "Google Drive API"
   - Enter "drive" in the search box, or narrow down from "Storage" in the sidebar
   - Click "Enable"
3. Navigate to "Google Auth Platform" → "Data Access" (this replaced the old "OAuth consent screen" page)
   - Click "Add or remove scopes"
   - Check `.../auth/drive.appdata` for "Google Drive API"
   - Click "Update" to confirm the selection, then click "Save" on the Data Access page to persist it
   - This grants access only to the app-specific folder, not arbitrary files in the drive.
4. Navigate to "Google Auth Platform" → "Clients" and create a client
   - "Create client" at the top
   - Application type: "Desktop app"
   - Specify the "Client ID" and "Client Secret" shown on the same page in `local.properties` (copy of [local.properties.example](../local.properties.example))

The redirect after OAuth2 cannot be arbitrarily determined like Dropbox, so it is received via loopback at `http://127.0.0.1:<port>` (the app temporarily sets up an HTTP server with `LoopbackRedirectTransport` to receive it).
The flow uses PKCE (`code_verifier`), but **a client secret is also required separately** — unlike iOS/Android, Google's "Desktop app" OAuth client is not treated as a full public client, and Google's token endpoint rejects token exchange / refresh without `client_secret` with `invalid_request: client_secret is missing` (regardless of PKCE). The scope requested is `drive.appdata` only (an app-specific hidden folder in the user's Drive). During development, set the publishing status to "Testing" on the "Audience" tab and register test users.

> [!IMPORTANT]
> **Testing status expires refresh tokens after 7 days.** While the OAuth consent screen's
> publishing status stays "Testing", Google issues refresh tokens that expire 7 days after
> being granted, so a Google Drive sync connection needs to be re-linked roughly weekly (the
> app surfaces this as a `CloudAuthException` notification-center entry, not a silent
> failure). For long-running use, move the publishing status to "In production" on the
> "Audience" tab — `drive.appdata` is a non-sensitive scope, so publishing does not require
> Google's sensitive/restricted-scope verification at all; only the optional, lighter-weight
> "brand verification" is needed if you want the app name and logo shown on the consent
> screen instead of Google's default unverified-app presentation.

### OneDrive

1. Register an app in the [Azure Portal](https://portal.azure.com) → "Microsoft Entra ID" → "App registrations" → "New registration"
   - "Supported account types": choose "Personal Microsoft accounts only".
     This is **paired with the `consumers` tenant segment** hardcoded in
     `core/Constants.kt`'s `ONEDRIVE_AUTHORIZE_ENDPOINT`/`ONEDRIVE_TOKEN_ENDPOINT` — Microsoft
     rejects a `Consumer`-audience registration on the `/common` endpoint, and only after the
     user submits their address, so the mismatch shows up as a generic "authentication failed".
     Do not change one without the other. Work/school accounts are deliberately unsupported:
     `Files.ReadWrite.AppFolder` below is a personal-account-only Graph permission (see
     [sync-architecture.md](sync-architecture.md)).
2. In "Authentication" → "Add a platform" → **"Mobile and desktop applications"**:
   - Under "Custom redirect URIs" add `keryx://oauth2/callback`.
   - Set "Allow public client flows" to **Yes** (OneDrive is a PKCE public client — no client secret).
3. In "API permissions" → "Add a permission" → "Microsoft Graph" → "Delegated permissions", add **`Files.ReadWrite.AppFolder`** (access is limited to the app's hidden folder, not arbitrary files). `offline_access` is requested at runtime for a refresh token.
4. Copy the "Application (client) ID" from "Overview" into `local.properties` (copy of [local.properties.example](../local.properties.example)) as `onedrive.client.id`.

OneDrive reuses the same custom URI scheme as Dropbox (`keryx://oauth2/callback`, disambiguated by `state`), so no additional OS registration is needed. **No client secret is required** (unlike Google, Microsoft treats a "Mobile and desktop applications" registration as a full public client with PKCE). The sync DB is stored in OneDrive's hidden app folder (`/me/drive/special/approot`). As with Dropbox, macOS routes `keryx://` to the packaged app, so `./gradlew :composeApp:run` cannot complete linking — build `Keryx.app` with `createDistributable` to test it on macOS.

### Android

Dropbox and OneDrive use the same `local.properties` keys as above (`dropbox.app.key` /
`onedrive.client.id`, or their `DROPBOX_APP_KEY`/`ONEDRIVE_CLIENT_ID` environment-variable
equivalents).

**Google Drive takes a different route on Android** — Play services' `AuthorizationClient`, because
Google deprecates both the custom-URI and loopback redirects for its Android OAuth client type (see
`sync-architecture.md`'s "Google Drive on Android"). It needs **no client secret and no backend**,
and the `googledrive.client.*` keys above have no effect on the Android build. What it needs instead
is an OAuth client registered against this app's identity:

1. In the **same Cloud project** as the desktop client (this matters: `appDataFolder` is scoped per
   project, so sharing the project is what lets a phone and a desktop see the same sync file), go to
   "Google Auth Platform" → "Clients" → "Create client" and choose application type **"Android"**.
2. Package name: `works.merc.keryx`.
3. SHA-1 of the signing certificate. Register **one client per signing certificate that actually
   reaches a device**:
   - the **app signing key**'s certificate (see "App signing key vs. upload key" under
     "Release (CD)" below) — Google re-signs every APK with this key before it reaches a device,
     regardless of which key the AAB was uploaded with, so this is the certificate to register, not
     the upload key's (which never reaches a device at all); one entry covers both the sideloaded
     GitHub APK and the Play-installed one, since both carry this same certificate in the end;
   - your local **debug** keystore, or `installGithubDebug` builds cannot authorize at all
     (`keytool -list -v -keystore ~/.android/debug.keystore -alias androiddebugkey -storepass android`).
4. No client ID or secret is copied into the project — Play services matches the app by package name
   + signing certificate at runtime. An unregistered key surfaces as an authorization failure on the
   device, not as a build error.

Google Drive is offered only where `GoogleApiAvailability.isGooglePlayServicesAvailable` reports
`ConnectionResult.SUCCESS` — Play services installed, enabled, and up to date. Anything short of
that (a de-Googled ROM, but equally a device where Play services is disabled or needs an update)
sees just Dropbox / OneDrive / Nextcloud / local-only, since an authorization request could not be served there
anyway. See `CloudStorageAvailability.android.kt`.

Unlike desktop, where `keryx://` needs an OS-level registration step (see each provider's note
above), Android receives the `keryx://oauth2/callback` redirect through a plain manifest
declaration — an `ACTION_VIEW` intent-filter (`scheme="keryx"` `host="oauth2"`) in
`androidApp/src/main/AndroidManifest.xml` — so there is no packaged-vs-unpackaged distinction like
the desktop `./gradlew :composeApp:run` limitation above. To verify linking in an emulator, it
needs a real browser to actually complete the OAuth flow — a Google Play system image (Chrome) is
the recommended way to get one — see [setup.md](setup.md).

### Apple (macOS / iOS)

Dropbox and OneDrive use the same `local.properties` keys as above; both are PKCE public clients
over the same `keryx://oauth2/callback` redirect the desktop app uses, so nothing Apple-specific is
needed for them.

**Google Drive needs its own OAuth client**, separate from desktop's "Desktop app" one, because a
native app binary must not ship a client secret and Google's "Desktop app" client type requires one
(see the "Google Drive" section above). Google's answer for a native Apple app is the **"iOS"**
application type — it takes no secret at all (Google also uses this type for a native macOS app,
not just iOS/iPadOS).

1. In the **same Cloud project** as the desktop (and Android) client — this matters, the same way it
   does for Android above: `appDataFolder` is scoped per project, so sharing it is what lets the
   Apple app see the same sync file as every other device. The Drive API and OAuth consent
   screen/scope from the "Google Drive" section above are shared too; nothing new to set up there.
2. "Google Auth Platform" → "Clients" → "Create client" → application type **"iOS"**.
   - Bundle ID: `works.merc.keryx` (the macOS and iOS apps share this bundle ID, so one client
     serves both).
   - App Store ID / Team ID are optional and can be filled in later.
3. Copy the **Client ID** shown after creation (`NNNN-xxxx.apps.googleusercontent.com`) into
   `local.properties` (copy of [local.properties.example](../local.properties.example)) as
   `googledrive.apple.client.id` — or `-PgoogleDriveAppleClientId=...` / the
   `GOOGLE_DRIVE_APPLE_CLIENT_ID` environment variable, same resolution order as every other key
   here. This feeds `AppleBuildConfig.GOOGLE_DRIVE_CLIENT_ID`, generated into `appleMain` only by
   `shared/build.gradle.kts`'s `generateAppleBuildConfig` task — analogous to
   `generateDesktopBuildConfig`, but with no secret counterpart since this client type has none.
4. No separate redirect-URI registration is needed with Google: it is the client's own
   reversed-client-id custom scheme, `com.googleusercontent.apps.NNNN-xxxx:/oauth2redirect`, which
   Google derives from the Client ID automatically (`googleIosClientRedirectUri`,
   `data/cloud/GoogleDriveAuthManager.kt`).
5. **The shipped `appleApp/` project registers no `CFBundleURLTypes` at all — neither the shared
   `keryx` scheme nor the Google client's reversed-client-id scheme from step 4.** Both would only
   be needed for the OS redirect-delivery path desktop uses (`NSApplicationDelegate.application
   (_:open:)` handing the URL to the already-running app after the user finishes sign-in in the
   system browser). `appleApp/` instead opens every provider's authorize URL through
   `ASWebAuthenticationSession`, passing the scheme as its `callbackURLScheme` parameter
   (`domain/schemeOf` derives it from the connect flow's own redirect URI, so Swift never
   hardcodes a copy of it) — that session intercepts the redirect itself and needs no
   `CFBundleURLTypes` entry for it. See [app-architecture.md](app-architecture.md)'s "Apple targets
   in `:shared`" for the launcher wiring. (If a future need for the OS redirect-delivery path ever
   arises instead, `CFBundleURLTypes` would take one `<dict>` per scheme, each with its own
   `CFBundleURLName` and a `CFBundleURLSchemes` array holding just that one scheme string — the same
   shape the desktop app's Compose packaging already uses for `keryx`
   (`composeApp/build.gradle.kts`'s `nativeDistributions.macOS.infoPlist.extraKeysRawXml`) — but
   this is not what the app does today.)

Leaving `googledrive.apple.client.id` empty hides Google Drive on the Apple app only — it has no
effect on desktop's or Android's own Google Drive keys, and vice versa. See
[sync-architecture.md](sync-architecture.md)'s "Google Drive on Apple" for the full mechanism, and
[app-architecture.md](app-architecture.md)'s "Apple Native Apps (SwiftUI)" for how `:shared`'s
appleMain is structured.

## String Catalog for the Apple app

The SwiftUI app localizes through an Xcode String Catalog generated from the Compose app's own
`composeResources/values/strings.xml` (English, the source/fallback language) and
`values-ja/strings.xml`, so both UIs share one source of truth for every user-facing text:

```bash
./gradlew :composeApp:generateStringCatalog
# -> composeApp/build/generated/stringCatalog/Localizable.xcstrings
# -> composeApp/build/generated/stringCatalog/InfoPlist.xcstrings
```

The generator resolves Android resource escapes (`\n`, `\'`, …), maps positional placeholders to
Apple's (`%1$s` → `%1$@`, `%1$d` → `%1$lld`) and turns `<plurals>` into plural variations. The file
is a build output — never edit or commit it; change `strings.xml` instead.
`StringCatalogParityTest` (run by `desktopTest`, which generates the catalog first) fails if the
catalog and the resources disagree on keys, plural forms or placeholders.

The Info.plist usage descriptions are generated the same way. An `apple_infoplist_*` key in
`strings.xml` (today `apple_infoplist_local_network_usage`, the explanation in the local-network
permission prompt iOS and macOS 15 or later show when the app first reaches a server on the local
network, such as a home Nextcloud) is written to `InfoPlist.xcstrings` instead of
`Localizable.xcstrings`, under the Info.plist key it localizes (`NSLocalNetworkUsageDescription`).
`generateStringCatalog`'s `infoPlistKeys` maps one to the other, and the build fails on an
`apple_infoplist_*` key it does not map. `project.yml`'s `info.properties` carries the English text as
the Info.plist default; `StringCatalogParityTest` checks that it matches `strings.xml`.

`appleApp/project.yml`'s `sources:` list references the generated file directly
(`../composeApp/build/generated/stringCatalog/Localizable.xcstrings`, and `InfoPlist.xcstrings` beside
it), so `xcodegen generate` bundles whatever `build-shared.sh`'s prebuild step most recently wrote —
the files only need to exist once, before the first `xcodegen generate`.

**A Swift call site never uses a literal English string as the
key** the way `Text("Some Label")` ordinarily would: the catalog's own top-level keys are exactly the
Android resource names (`home_all_feeds`, `common_cancel`, …), so `appleApp/Keryx/Platform/Localized.swift`'s
`L(_ key: String) -> String` / `LF(_ key: String, _ args: CVarArg...) -> String` resolve a key through
`String(localized:)` and hand back a plain, already-localized `String` — pass that into whichever
view initializer takes a bare `String` (`Text(L("home_all_feeds"))`, `.help(L("article_star"))`, an
`.alert(LF("home_delete_folder_confirm", folder.name), …)` title, etc.), never the `LocalizedStringKey`-taking
overload, since the key text itself is not meant to be shown.

A `<plurals>` whose forms use more than
one argument (e.g. "%1$d feed added, %2$d failed") is emitted as a **substitution** rather than plain
plural variations: a plain variation cannot say which argument picks the plural category, and Xcode
warns "Use an explicit substitution instead". The first argument drives the category, matching the
Android convention of passing the counted value first (it is also the `quantity` handed to
`pluralStringResource`). The Apple app still uses its own fixed-wording, non-plural
`apple_add_feed_partial_result` for that message (see its comment in `strings.xml`).

`project.yml` sets `developmentLanguage: en` to match the catalog's source language: Xcode refuses to
export localizations when the two differ, and the development language is also the app's fallback
(`CFBundleDevelopmentRegion`), which must be English like the Compose app's — a Japanese system gets
Japanese, every other language falls back to English.

Xcode's localization sync would otherwise warn "Skipping extraction of localizable string with
non-literal key" once per `Text(L("…"))` call, since it cannot tell that these already pass a
localized `String`. `project.yml` therefore sets `LOCALIZED_STRING_SWIFTUI_SUPPORT = NO` (nothing in the
Swift sources is meant to be extracted — the catalog is generated), and `LF` looks the format up
through `Bundle.localizedString(forKey:)` instead of `NSLocalizedString`, which the sync scans for too.

## Building the SwiftUI app (`appleApp/`)

`appleApp/project.yml` is the source of truth; the `.xcodeproj` is a generated artifact and is
never committed (see `.gitignore`). Requires **XcodeGen** (`brew install xcodegen`) in addition to
Xcode itself.

```bash
cd appleApp
xcodegen generate                              # writes Keryx.xcodeproj from project.yml
xcodebuild -scheme Keryx -destination 'platform=macOS' build
xcodebuild -scheme Keryx -destination 'platform=macOS' test
xcodebuild -scheme Keryx -destination 'generic/platform=iOS Simulator' build
```

The scheme's Run and Test actions use the Debug configuration, so the Swift side is built
unoptimized (`-Onone`). Measure performance with a Release build
(`xcodebuild -scheme Keryx -configuration Release …`, or Product > Profile in Xcode), never a
Debug one; the Kotlin XCFramework is Release in every configuration either way. Point a
measurement run at a scratch database with the `KERYX_DATA_DIR` environment variable rather than
your real data directory.

`project.yml`'s `prebuildScripts` entry (`Scripts/build-shared.sh`) runs
`:shared:assembleKeryxSharedReleaseXCFramework` and `:composeApp:generateStringCatalog`
automatically before each Xcode/`xcodebuild` build, so a plain build picks up the current Kotlin
source without a separate manual step — there is no Debug variant of the XCFramework wired in;
every configuration links Release. On a clean checkout, though, Xcode checks that the release
XCFramework exists while planning the build — before the prebuild script has run — and
`xcodegen generate` refuses to run while the String Catalog it lists as a source is missing, so run
`./gradlew :shared:assembleKeryxSharedReleaseXCFramework :composeApp:generateStringCatalog` once
first (CI does the same). CI then sets `KERYX_SKIP_SHARED_BUILD=1`, which makes the prebuild
script only check that both outputs exist instead of running Gradle: CI restores the XCFramework
from its cache when nothing that goes into it changed (`shared/`'s Apple and common sources, the root
build configuration, the Xcode version), and such a restored framework has no Gradle task
history, so the prebuild's Gradle run would otherwise relink every slice. Leave it unset for local
and release builds. CI also passes `-PskipIosDeviceSlice=true` where it does not need the XCFramework's
iOS device slice (see the two jobs below); never set that for a device or release build, which links
the slice. See [app-architecture.md](app-architecture.md)'s "The `appleApp/`
Xcode project" for why the dependency is wired through `dependencies:` (framework linking) rather
than `FRAMEWORK_SEARCH_PATHS` or Kotlin/Native's `embedAndSignAppleFrameworkForXcode`, and why
`KeryxTests` is a standalone (non-hosted) test bundle.

### Signing

The app's entitlements (`Keryx/Keryx.entitlements` on iOS, `Keryx/Keryx-macOS.entitlements` on macOS —
the same entries plus the mach-lookup exception Sparkle's sandboxed installer needs; both carry
`app-sandbox`, `keychain-access-groups`, …) **require signing with a real Apple Development or Developer ID identity and team** — ad-hoc
signing (`CODE_SIGN_IDENTITY=-`) cannot produce a runnable sandboxed build, even under
`CODE_SIGN_STYLE=Manual` (fails with "requires a provisioning profile"). To build and run locally:

1. Copy `appleApp/Local.xcconfig.example` to `appleApp/Local.xcconfig` (gitignored).
2. Fill in `DEVELOPMENT_TEAM` (your Apple ID's team — a free "Personal Team" works) and
   `CODE_SIGN_IDENTITY` (`Apple Development` is usually right).
3. `appleApp/Config/Shared.xcconfig` `#include?`s this file, so XcodeGen/Xcode picks it up on the
   next `xcodegen generate` with no other change.

The share extension (`KeryxShare`, `works.merc.keryx.share`) is signed too, with a development profile
of its own that carries the App Group `group.works.merc.keryx`. Xcode's automatic signing makes it the
first time the project is built in Xcode; from the command line, the first build needs
`-allowProvisioningUpdates` to let `xcodebuild` make it.

Without a `Local.xcconfig`, `Shared.xcconfig`'s ad-hoc defaults apply, which compile and link but
cannot codesign a sandboxed binary. CI skips signing entirely instead (below); neither yields a
binary you can launch.

### CI

The macOS CI job has no Apple ID/team available, so it verifies the build with
`CODE_SIGNING_ALLOWED=NO` (compiles and links, skips codesigning entirely) rather than a real
signed build:

```bash
xcodebuild -scheme Keryx -destination 'platform=macOS' CODE_SIGNING_ALLOWED=NO build
xcodebuild -scheme Keryx -destination 'generic/platform=iOS Simulator' CODE_SIGNING_ALLOWED=NO build
xcodebuild -scheme Keryx -destination 'platform=macOS' CODE_SIGNING_ALLOWED=NO test
xcodebuild archive -scheme Keryx -configuration Release -destination 'generic/platform=macOS' \
  -archivePath "$RUNNER_TEMP/Keryx.xcarchive" CODE_SIGNING_ALLOWED=NO
xcodebuild archive -scheme KeryxMacAppStore -configuration Release -destination 'generic/platform=macOS' \
  -archivePath "$RUNNER_TEMP/KeryxMacAppStore.xcarchive" CODE_SIGNING_ALLOWED=NO
```

The Swift code has `#if compiler(>=6.4)` branches for iOS 27 SDK APIs (`visibilityPriority`), and each
Xcode compiles only one side of them, so CI builds with two:

- The `apple-release-toolchain` job runs on the `xcode-27` runner, a preview label, with the Xcode the release
  workflows use, so the builds above compile the side releases ship. No CI build runs for an iOS device,
  so only version branches (`v*`) link the XCFramework's iOS device slice here; other branches just
  compile its Kotlin code, and a failure to link it shows up after the merge.
- The `apple-oldest-supported` job runs on `macos-15` with the newest release Xcode 26 there (26.3 at
  the time of writing, picked by `select-xcode.sh`), the oldest environment the app supports developing
  in. It builds the iOS app (the only platform with such a branch), compiling the other side, and also
  builds and tests the macOS app on macOS 15. It fails if the runner is not macOS 15 or the Xcode is not 26.
  It never links the iOS device slice.

**Which Xcode builds a release.** `apple-release-toolchain`, `release.yml`'s `package-macos` and
`publish-app-store.yml`'s `publish` all run on `xcode-27` and start with `.github/scripts/select-xcode.sh`,
which picks the newest release Xcode on the image and sets `DEVELOPER_DIR` for the rest of the job. No
version is pinned, so a newer Xcode on the image is picked up without a workflow change. A beta is never
picked (by its path, or by the `licenseType` in its `LicenseInfo.plist`): App Store Connect does not accept
an app built with one. The script checks no minimum SDK; it reports the Xcode and SDK versions it picked
as a notice on the run and in the job summary. The App Store shows the iPhone Duo badge only for an app
built with the iOS 27.1 SDK or later, so for an App Store release run `publish-app-store.yml` with
`submit` off, check the iOS SDK there, and only then submit. `xcode-27` is the
only GitHub-hosted image with Xcode 27 (`macos-26` has 26.x only); move the jobs to the regular macOS
label once its image ships it.

The Debug builds compile only the active architecture and never take the Release-only settings, so
the unsigned Release archive is what exercises them before a release does: the macOS x86_64
exclusion and `SPARKLE_PUBLIC_ED_KEY` (the job also fails if the archived app's `SUPublicEDKey` is
empty). The `KeryxMacAppStore` archive is there because that target leaves Sparkle out, so an updater
call site left outside its `#if` breaks only that build. Signing and notarization still only run in
the release job (see "SwiftUI macOS app" under "Release (CD)").

`KeryxTests` (Swift Testing, standalone/non-hosted) runs with the same `CODE_SIGNING_ALLOWED=NO` on
macOS: it produces a `.xctest` bundle rather than a sandboxed app, so nothing needs signing. The
`apple-release-toolchain` job also runs it on an iOS simulator (any available iPhone on the image), since a
test guarded by `#if os(iOS)` is never compiled by the macOS run.

### App Store submission materials

The listing copy, App Store Connect answers, review notes and the pre-submission checklist for the
iOS / Mac App Store builds live in [`distribution/app-store/`](../distribution/app-store/README.md).
They are drafts to copy by hand; no build reads them.

CI guards the build settings those materials rely on: `appleApp/Scripts/verify-store-requirements.sh <Keryx.app>`
fails when the built app, or the share extension embedded in it (each bundle has a privacy manifest of its own), lacks the
privacy manifest's required-reason declarations, the ATS exception
(`NSAllowsArbitraryLoads`, with `NSAllowsArbitraryLoadsInWebContent` absent), `ITSAppUsesNonExemptEncryption = NO`, or
(iOS) the four iPad orientations. The `apple-release-toolchain` job runs it on the iOS Simulator build and on the macOS Release
archive. With `--mac-app-store` it also fails on Sparkle's Info.plist keys or an embedded `Sparkle.framework`; the job
runs it that way on the `KeryxMacAppStore` archive.

## Packaging

Artifacts are written under `composeApp/build/compose/binaries/main` (relative to the repository root).

Only the package for the host platform can be built; cross-compilation is not supported.

```bash
# Execution-platform-dependent run folder
./gradlew :composeApp:createDistributable

# macOS
./gradlew :composeApp:packageDmg

# Windows
./gradlew :composeApp:packageMsi

# Linux
./gradlew :composeApp:packageDeb
./gradlew :composeApp:packageRpm
```

### Linux package metadata (license, homepage, vendor)

`nativeDistributions` fills in metadata that jpackage's own Linux defaults leave wrong or blank,
plus one field it has no Compose DSL property for at all:

- `vendor = "Mercury Works"` — the publishing identity, kept separate from `appName` ("Keryx", the
  product's own display name). Surfaces as the rpm `Vendor:` tag and the Windows installer's
  Publisher property.
- `linux { rpmLicenseType = "MIT" }` — without it, jpackage's own default is the literal string
  `Unknown` in the rpm's `License:` tag.
- `licenseFile` (set only when building on Linux, gated on `System.getProperty("os.name")`) —
  installs `LICENSE` as the deb's `/usr/share/doc/<pkg>/copyright` and the rpm's `%license` file.
  Gated to Linux so it doesn't also add a license-acceptance page to the Windows MSI.
- `linux { debMaintainer = "keryx@merc.works" }` — the email written into the deb's
  `Maintainer:` tag. jpackage prefixes the configured `vendor`, so the output is
  "Mercury Works <keryx@merc.works>". Without it, jpackage's own default is
  `<build-user>@<build-host>` (the CI runner's own account). A role address, not a personal
  one — it lands in every published `.deb` permanently and is readable via `apt show`.
- `linux { appCategory = "net" }` — the deb `Section:` / rpm `Group:` tag. Distinct from
  `menuGroup`, which maps to the `.desktop` file's `Categories=`.
- `--about-url` — fills the deb's `Homepage:` and the rpm's `URL:` tags with the project's
  website. The Compose `nativeDistributions` DSL has no matching property, so this is added
  directly to the `packageDeb`/`packageRpm` jpackage invocations via
  `tasks.withType<AbstractJPackageTask>().configureEach { freeArgs.addAll(...) }` in
  `composeApp/build.gradle.kts`.

None of the above makes a Linux **software center** (GNOME Software, Ubuntu App Center, KDE
Discover) show a license or a homepage link, though: those read
[AppStream metainfo](https://www.freedesktop.org/software/appstream/docs/), not the package
control file — the `.deb` control file has no license field at all. So `packageDeb` also runs a
finalizer (`injectDebMetainfo` in `composeApp/build.gradle.kts`) that extracts the built `.deb`
with `dpkg-deb -R`, writes `composeApp/packaging/linux/works.merc.keryx.metainfo.xml.in` into
`usr/share/metainfo/works.merc.keryx.metainfo.xml` with its placeholders substituted
(`@DESKTOP_ID@` — the actual `.desktop` filename jpackage placed in the package, discovered by
walking the extracted payload rather than assumed, since jpackage derives the name from
`packageName`/the launcher name; `@VERSION@`; `@DATE@`). The same finalizer also adds a
`Comment[ja]=` line to that same `.desktop` file (right after its own `Comment=`, per the
freedesktop.org Desktop Entry Specification's locale-suffixed-key convention), so a Japanese
desktop environment shows a localized tooltip in the applications menu — `snap/gui/keryx.desktop`
carries the same `Comment[ja]=` independently, since it's a separately-maintained static file, not
jpackage-generated. Both edits are done in the same `dpkg-deb -R` extraction before a single
`dpkg-deb --build --root-owner-group` repack. This finalizer is a no-op when `dpkg-deb` isn't on
`PATH` (a local macOS/Windows build never produces a `.deb` at all).

`.rpm` gets no equivalent metainfo injection — deliberately asymmetric. jpackage's own
`--resource-dir` is fixed by the Compose plugin to a temp directory it clears mid-task, so the rpm
`.spec` template can't be substituted the way the `.deb` control files can, and repacking an
already-built `.rpm` needs an extra tool (`rpmrebuild`) this project doesn't otherwise depend on.
This isn't a functional gap, though: unlike `.deb`, the rpm `.spec` template already has native
`License:` and `URL:` tags, so `rpmLicenseType` and `--about-url` alone are enough for both
`rpm -qi` and PackageKit-based software centers to show correct values. The same limitation
applies to `Comment[ja]=`: the rpm's own `.desktop` entry only ever carries the unlocalized
`Comment=` (from the shared `description` above), since adding a localized variant would need the
same kind of `.rpm` unpack/repack this project already declined to depend on for metainfo.

AppStream metainfo requires the `<launchable type="desktop-id">` file to actually exist under
`/usr/share/applications` after install for the entry to validate and link correctly, which is
why `linux { shortcut = true }` is load-bearing here too: without it, jpackage's own
`DesktopIntegration` never emits a `.desktop` file into the `.deb` at all (its condition is "has a
shortcut or a file association"), leaving the injected metainfo's `<launchable>` pointing at
nothing. This does not change how the `keryx://` custom URI scheme is registered — see below.

### Linux Snap package

Unlike `.deb`/`.rpm` (built by jpackage via the tasks above), the Snap is built by `snapcraft`
directly from `snap/snapcraft.yaml`, which `dump`s the same `createDistributable` app image
(`composeApp/build/compose/binaries/main/app/Keryx`) rather than rebuilding anything — so run
`createDistributable` first:

```bash
./gradlew :composeApp:createDistributable
sudo snap install snapcraft --classic   # if not already installed
platform=amd64   # arm64 on an arm64 host
sudo env "PATH=$PATH" snapcraft pack --destructive-mode --platform "$platform"
```

Unlike deb/rpm (see "Linux package metadata" above), `snap/snapcraft.yaml` needs no Gradle-side
help to carry its license and links: `license: MIT` and the `website` / `contact` / `issues` /
`source-code` top-level keys are read directly by the Snap Store / `snap info` from the file
itself — no AppStream metainfo or extra build step involved. `contact` and `issues` accept either
an email address or a URL; `website` and `source-code` are URL-only (see the
[Snapcraft reference](https://ubuntu.com/docs/snapcraft/stable/reference/snapcraft-yaml/) for the
exact key types).

`--destructive-mode` builds directly on the host with no sandboxing, so the host itself
must match `snap/snapcraft.yaml`'s `base: core24` (Ubuntu 24.04) and the command needs
root access — and it can modify the host environment. `platforms:` declares more than one
entry (`amd64` and `arm64`), and destructive mode can only ever produce one snap per run, so
`--platform` above must name the one matching the host's own architecture. CI (`release.yml`) already runs it
in a dedicated `package-snap` job pinned to `ubuntu-24.04`/`ubuntu-24.04-arm` (one matrix
leg per architecture — not `ubuntu-latest`, which would silently drift away from
`base: core24` whenever GitHub retargets that label to a newer LTS). Bump `base:` and
both `runs-on:` values together. For a local build on a different
host, use `snapcraft pack --use-lxd` instead, which builds inside an isolated LXD
container — this needs LXD installed, initialized, and accessible to the current user first:

```bash
sudo snap install lxd
sudo usermod -a -G lxd "$USER" && newgrp lxd   # logging out and back in also works instead of newgrp
sudo lxd init --auto
snapcraft pack --use-lxd
```

`confinement: strict` (Ubuntu's default for Store distribution) means the app only gets the
plugs declared in `snap/snapcraft.yaml` plus any [extensions](https://snapcraft.io/docs/supported-extensions).
To avoid manually enumerating every X11 client library, font stack, and GTK dependency that
AWT/Swing, FlatLaf, Skiko, and WebKitGTK need, the snap uses the `gnome` extension, which
stages the common GNOME/GTK runtime libraries automatically. The `gpu-2404` content
interface (plug) provides Mesa GPU drivers without bloating the snap with `libllvm17`
(~100 MB) that would come from staging `libgl1-mesa-dri` directly.

Token storage inside the snap does **not** go through `java-keyring`/Secret Service the way the
deb/rpm builds do, and the snap declares **no `password-manager-service` plug at all**. That
interface is not auto-connected by snapd policy, and Snapcraft's reviewers decline auto-connect
requests for it on principle — it would grant a snap access to every secret in the user's
session, not just its own (requests such as the
[NordPass](https://forum.snapcraft.io/t/nordpass-auto-connection-request-to-password-manager-service/50469)
one are declined with "use the Secret portal instead"; check
[store-requests › privileged-interfaces](https://forum.snapcraft.io/c/store-requests/privileged-interfaces/27)
for the current stance before relying on this) — but declaring the plug anyway, for a user to
manually `snap connect`, would be pointless here regardless of that policy: `LibSecretTokenStorage`
is used for every provider inside the snap (wired in `PlatformModule.desktop.kt`'s
`providerTokenStorage`, gated on `platform.isSnap`), and it never falls through to raw Secret
Service — `KeyringTokenStorage` (the class deb/rpm use for that) is simply not reachable from
inside the snap at all, by design. So the plug would sit declared without anything in the app ever
using the access it grants, needlessly widening the snap's declared privilege for no benefit.

`LibSecretTokenStorage` calls libsecret directly via JNA rather than going through
`org.freedesktop.secrets`. libsecret itself detects the snap sandbox (via `SNAP_NAME`) and
transparently routes through `org.freedesktop.portal.Secret` instead, storing the actual token
JSON in a local file it encrypts with a per-app master secret it obtains from that portal — access
to the portal comes from the `desktop` plug the `gnome` extension already adds, so neither a
privileged interface nor a manual `snap connect` is needed. Whenever libsecret (or the portal)
cannot be reached, `LibSecretTokenStorage` falls back to the same permission-restricted plaintext
file every platform already uses when the OS store is unavailable, see `SECURITY.md` — this is not
silent: `CloudSession` raises a notification-center warning, see `error-design.md`. In that
(expected to be rare, given the portal is part of the desktop baseline the `gnome` extension
already requires) case there is no privileged-interface fallback to reach for — updating
`xdg-desktop-portal` and its desktop-specific backend is the actual fix, which is what the
warning's own detail text says.

**Manual verification (no CI coverage — `ci.yml` never builds the Snap):** that the `gnome`
extension's platform snap actually resolves `libsecret-1.so.0` at runtime is a runtime-only
assumption (the lint step can't see a `dlopen`, see the `lint.ignore` comment below). Before a
release, `snapcraft pack --destructive-mode` (or `--use-lxd`) → `snap install --dangerous` the
result, connect a cloud provider, and confirm (a) no plaintext-fallback warning appears in the
notification center, and (b) that this holds **without** ever running
`snap connect keryx:password-manager-service` (there is nothing to connect — see above). If
libsecret failed to resolve, `stage-packages: [libsecret-1-0]` under `parts.keryx` is the fix.

`home` is what lets the OPML import/export file picker (`JFileChooser`, see
`app-architecture.md`) reach non-hidden files anywhere under the user's home directory — but it
explicitly excludes hidden files and directories. The `keryx://` URI scheme and `.opml` association
self-registration described below (`LinuxUriSchemeRegistrar`/`LinuxOpmlAssociationRegistrar`)
therefore could never reach the host's `~/.local/share/applications` and `~/.config/mimeapps.list`.
In the snap they do not even try: both registrars resolve their targets from `XDG_DATA_HOME` /
`XDG_CONFIG_HOME`, which the `gnome` extension already points into the snap's own writable area
(see the next paragraph), so the writes *succeed* — into a private directory no host desktop ever
reads. Either way the self-registration has no effect on the host, and nothing crashes (a failure
is caught and logged as a warning).

The Snap build's host-side registration comes from `snap/gui/keryx.desktop` instead: it declares
`MimeType=` for both `x-scheme-handler/keryx` and the `.opml` MIME types plus an `Exec=keryx %u`
field code, which snapd processes at install time. A `file://` URI that some desktop environments
hand to `%u` for a local file is normalized back to a plain path in `main()`
(`normalizeFileUriArg`) before classification.

The app also writes its own data (database, settings, lock file, and log file) under
`~/.local/share`, which the strict `home` plug blocks just the same, so those XDG variables have
to be remapped into the snap's own writable area or the app cannot even start. The `gnome`
extension already does most of that: its `snap/command-chain/desktop-launch` unconditionally
exports `XDG_CONFIG_HOME=$SNAP_USER_DATA/.config`,
`XDG_DATA_HOME=$SNAP_USER_DATA/.local/share` and `XDG_CACHE_HOME=$SNAP_USER_COMMON/.cache`.

`$SNAP_USER_DATA` (`~/snap/keryx/<revision>`) is the wrong home for the database, though: it is
revision-scoped, so snapd copies the whole directory on every `snap refresh` and rolls it back on
`snap revert` — taking the article database, and the sync bookkeeping in `sync_state`, with it. An
`environment:` entry cannot move it, because snapd applies that block *before* the command chain
runs and `desktop-launch`'s own `export` then wins. `snap/snapcraft.yaml` therefore declares its
own `command-chain` entry, `bin/keryx-xdg-launch` (staged from `snap/local/keryx-xdg-launch`,
which must keep its executable bit), which snapcraft appends *after* the extension's; it
re-exports `XDG_DATA_HOME=$SNAP_USER_COMMON/.local/share` — `~/snap/keryx/common`, shared by every
revision — and then execs the app. `XDG_CACHE_HOME` is deliberately left alone, since the
extension already points it at `$SNAP_USER_COMMON`. `AppDirs.desktop.kt` reads these environment
variables, so no source code change is needed.

WebKitGTK's nested sandbox (`bwrap`) cannot start inside strict confinement, so
`WEBKIT_DISABLE_SANDBOX=1` is set in the app's environment block. This disables the
renderer sandbox for the article reader's WebView only; the snap's own strict confinement
still isolates the process from the host.

`stage-packages` lists only two entries by hand — `libxtst6` (the X11 XTEST library AWT needs) and
`libffi8` (for JNA); the `gnome` extension covers the rest.

**WebKitGTK in particular must not be staged.** The `gnome-46-2404` platform snap the extension
plugs into already ships `libwebkit2gtk-4.1-0` along with the `libjavascriptcoregtk-4.1-0` /
`libsoup-3.0-0` / `libsecret-1-0` it depends on; the extension's launcher puts that snap's
`usr/lib/<triplet>` on `LD_LIBRARY_PATH`, and it also adds a `layout` binding
`/usr/lib/<triplet>/webkit2gtk-4.1` — the injected bundle plus the
`WebKitWebProcess`/`WebKitNetworkProcess` helpers — to the platform's copy no matter what the
snap itself stages. Staging our own copy therefore duplicates a library that is already mounted
(and pairs our `.so` with the platform's helper processes, which only works while the two
versions happen to agree), while pulling in WebKitGTK's entire apt dependency closure —
GStreamer's base/good plugin sets, `libicu74`, `libvpx`, `libwoff1`, `libenchant`, … — which by
itself roughly doubled the size of the `.snap` against the equivalent `.deb`.

`snapcraft pack` also runs built-in linters. One of their findings is worth explaining rather
than "fixing": the `library` linter only inspects ELF `DT_NEEDED` entries, so it cannot see
libraries loaded at runtime via `dlopen()`, and it reports the JVM's own runtime libraries
(`lib/runtime/lib/*.so`, `lib/libapplauncher.so`) as "unused library". These are false positives
snapcraft's own documentation says not to act on; removing any of them would break the app
(`libfontmanager.so`, for one, is the JDK's font-rendering library). `snap/snapcraft.yaml`'s
`lint.ignore` suppresses these specific paths.

**That suppression also disables the linter's *missing*-dependency detection for the same
paths** — the check that catches a runtime library (X11, fonts, HarfBuzz, …) missing from the
snap. Whenever
`stage-packages` or the bundled JDK version changes, comment out the `lint:` block in
`snap/snapcraft.yaml` and re-pack once to confirm no new missing-dependency warnings appear, then
restore it.

The top-level `title: Keryx` is the display name shown in the Snap Store / GNOME Software,
separate from `snap/gui/keryx.desktop`'s `Name=`, which the desktop shell uses.

**Benign startup log lines under strict confinement.** A few lines that look like errors at
launch are expected and need no fix, seen especially inside a GPU-less VM guest (e.g. VMware) or
a host where no GL stack is reachable from the sandbox:

- `[SKIKO] warn: Fallback to next API` followed by `org.jetbrains.skiko.RenderException: Cannot
  create Linux GL context`, then a run of `libEGL warning: ... DRI3 ...` / `... failed to create
  dri2 screen` / `VMware: No 3D enabled`: Skiko (Compose's Skia renderer) tried hardware-accelerated
  GL first and fell back to software rendering because no GPU is reachable — inside a VM without
  3D-accelerated `virtio`/`vmwgfx` passthrough, or on a host where the `gpu-2404` content interface
  isn't connected. The first line is that fallback itself succeeding; the app still renders
  correctly, just off the CPU.
- `Could not open /sys/class/dmi/id/chassis_type` / `/sys/firmware/acpi/pm_profile:
  Permission denied`: GLib/GTK probing hardware chassis info (used elsewhere to guess a
  tablet/convertible form factor), blocked by snapd's device cgroup under strict confinement.
  GTK already handles a missing answer here gracefully; nothing in this app reads either path.
- `GDBus.Error:org.freedesktop.portal.Error.NotAllowed: This call is not available inside the
  sandbox`: an underlying native toolkit (GTK/AWT) probing an xdg-desktop-portal call the strict
  sandbox doesn't expose. Keryx's own file dialogs and menus go through `JFileChooser` /
  `java.awt.FileDialog` / AWT popups (see "UI Direction" in `external-spec.md`), never a portal,
  so this is not the app's own call failing.

The desktop runtime's `slf4j` provider is `slf4j-jdk14` (`composeApp/build.gradle.kts`,
`gradle/libs.versions.toml`), routing dbus-java's own logging — and any other third-party `slf4j`
caller — through `java.util.logging`, where `Log.desktop.kt` installs its own formatter/handlers on
the JUL root logger. This is why third-party log lines (e.g. dbus-java's own
`TransportBuilder - Using transport dbus-java-transport-native-unixsocket`) land in `keryx.<n>.log`
with the same format as the app's own, rather than going to stderr in a different format.

### Android (APK / AAB)

Unlike the desktop packages above, an APK/AAB can be built on **any** OS — there is no
cross-compilation restriction here.

`androidApp` splits into three product flavors on a `distribution` dimension — `github`, `play`
and `fdroid`, same `applicationId`:

- `github` and `play` differ in one thing: `androidApp/src/github/AndroidManifest.xml` declares
  `REQUEST_INSTALL_PACKAGES`, needed for the in-app update installer's `PackageInstaller` session
  (see [background-update.md](background-update.md)'s "In-App Update"); the `play` flavor's manifest
  omits it, since Play already updates the app itself and Play policy restricts that permission to
  apps whose primary purpose is installing other apps.
- `fdroid` is the flavor F-Droid builds from source (and, when its build reproduces the
  developer-signed APK `release.yml` attaches, publishes with the app's own signature — see
  "Publishing to F-Droid"), and it contains **no Google Play services at all** — F-Droid's inclusion policy forbids them. Everything that needs Play services (Google
  Drive on Android) lives in the `:androidGms` module, which only `github` and `play` depend on;
  `fdroid` therefore never offers Google Drive (Dropbox, OneDrive, Nextcloud and local-only work as usual), the
  same state as a device without Play services. Its manifest
  (`androidApp/src/fdroid/AndroidManifest.xml`) also carries the `works.merc.keryx.SELF_UPDATE_CHECK`
  meta-data set to `false`, which turns the in-app update check off whichever installer delivered
  the APK, and omits `REQUEST_INSTALL_PACKAGES` like `play` does. `ci.yml` checks both facts on
  every branch push (merged manifest, and that the flavor's runtime classpath holds no
  `com.google.android.gms` / `com.google.firebase` / `:androidGms`).

`composeApp` (a KMP library module) has no flavor dimension of its own and is consumed identically
by every flavor — which is exactly why `:androidGms` has to be a module of its own: a Play services
dependency declared in `composeApp`'s or `shared`'s `androidMain` would reach all three.

```bash
./gradlew :androidApp:assembleGithubRelease -PappVersion=1.2.3   # APK (GitHub Releases)
./gradlew :androidApp:bundlePlayRelease     -PappVersion=1.2.3   # AAB (Play Store submission format)
./gradlew :androidApp:assembleFdroidRelease -PappVersion=1.2.3   # APK (what F-Droid builds)
```

Output goes to `androidApp/build/outputs/apk/github/release/`,
`androidApp/build/outputs/bundle/playRelease/` and `androidApp/build/outputs/apk/fdroid/release/`
respectively (a different location than the desktop
packages' `composeApp/build/compose/binaries/main` above). `assembleGithubRelease` is reachable
through the default `build` lifecycle's aggregate `assembleRelease`/`build` tasks (which build every
flavor's release variant); `bundlePlayRelease` is not part of any aggregate lifecycle task and must
be invoked explicitly — see "Release (CD)" below for how `release.yml` uses both. Run
`./gradlew :androidApp:tasks --all | grep -i release` after touching `androidApp/build.gradle.kts`'s
`flavorDimensions` to confirm these task names and output paths before changing `release.yml` — AGP
derives them from the flavor/build-type names, and a rename there silently breaks the workflow only
once a release tag is pushed.

Every release variant is shrunk, optimized and obfuscated by **R8** (`isMinifyEnabled` /
`isShrinkResources` in `buildTypes.release`, with `proguard-android-optimize.txt` and
`androidApp/proguard-rules.pro`). Google Play flags an app whose DEX falls below its optimization
threshold, and R8 also halves the APK and lowers memory use. No app-specific keep rules exist: the app
uses no reflection, and the libraries that do (kotlinx-serialization, WorkManager's workers, the
bundled SQLite's JNI, Play services) ship their own consumer rules. `proguard-rules.pro` only keeps
line numbers (`SourceFile,LineNumberTable`, with the source file name hidden). A debug build is never
minified, so a release-only failure — a `ClassNotFoundException`, `NoSuchMethodError` or
`SerializationException` in logcat — has to be checked on a release APK, after adding a dependency
that relies on reflection in particular.

A stack trace from a release build shows obfuscated names; R8 writes the mapping that undoes them to
`androidApp/build/outputs/mapping/<variant>/mapping.txt`. The `play` AAB carries its own mapping
(`BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map`), so Play Console deobfuscates
its crash reports by itself; `release.yml` attaches the `github` and `fdroid` mappings to the GitHub
Release (see "Release (CD)"). To read a trace, retrace it with the mapping of the same release and
flavor:

```bash
$ANDROID_HOME/cmdline-tools/latest/bin/retrace Keryx-1.2.3-android-universal-mapping.txt trace.txt
```

`androidApp/build.gradle.kts`'s `versionCodeOf` folds `appVersion` into Android's single,
strictly-increasing `versionCode` integer: `MAJOR*1_000_000 + MINOR*10_000 + PATCH*100 +
preReleaseOrdinal`, where `preReleaseOrdinal` comes from an optional SemVer pre-release label
(`-alpha`, `-beta.2`, `-rc.1`, ...) — `0` for a bare `alpha`, `0 + N` (`N` in `1..29`) for
`alpha.N`, `30`/`30 + N` for `beta`/`beta.N`, `60`/`60 + N` for `rc`/`rc.N`, or `99` with no
suffix at all. A bare label gets its own ordinal rather than defaulting to `.1`'s, since SemVer
itself orders `v1.2.0-alpha` strictly before `v1.2.0-alpha.1`:

| Tag | `versionCode` |
| --- | --- |
| `v1.2.0-alpha` | `1020000` |
| `v1.2.0-alpha.1` | `1020001` |
| `v1.2.0-beta.1` | `1020031` |
| `v1.2.0-rc.1` | `1020061` |
| `v1.2.0` | `1020099` |

This keeps every pre-release of a given `MAJOR.MINOR.PATCH` strictly below its own eventual final
release's `versionCode`, and the alpha → beta → rc → final progression itself strictly increasing —
Google Play rejects a re-upload at a `versionCode` it has already seen, so a scheme that let two
tags collide could never actually publish both of them to a test track. `ci.yml`'s "Verify Android
versionCode scheme" step is a regression guard against exactly that (see `printAndroidVersionCodes`,
a plain stdout probe task since `versionCodeOf` lives in this `*.gradle.kts` script and has no test
source set of its own).

Debug variants do not take their `versionCode` from `appVersion` at all: `androidApp/build.gradle.kts`
pins every debug output to a fixed `debugVersionCode` (2,000,000,000 — below Play's ceiling, above
anything `versionCodeOf` can fold to, since `MAJOR` is capped at 1999). A local build passes no
`-PappVersion`, so it would otherwise be a low `versionCode` and the package manager would reject
`installGithubDebug` as a downgrade over any real-version APK already on the device. Release variants
are unaffected. See [setup.md](setup.md)'s "Common Issues" for the install failure this leaves — a
release-signed and a debug-signed APK still cannot replace each other.

Release signing is resolved from three sources, in this priority order — a Gradle project property,
an environment variable, then `local.properties` — and all four values are required together (an
incomplete set fails the build immediately rather than falling back to an unsigned/half-signed
result); see [setup.md](setup.md) for how to generate a keystore for local use:

| `-P` property | Environment variable | `local.properties` key |
| --- | --- | --- |
| `androidReleaseKeystorePath` | `ANDROID_RELEASE_KEYSTORE_PATH` | `android.release.keystore.path` |
| `androidReleaseKeystorePassword` | `ANDROID_RELEASE_KEYSTORE_PASSWORD` | `android.release.keystore.password` |
| `androidReleaseKeyAlias` | `ANDROID_RELEASE_KEY_ALIAS` | `android.release.key.alias` |
| `androidReleaseKeyPassword` | `ANDROID_RELEASE_KEY_PASSWORD` | `android.release.key.password` |

With none of the three sources set, the build still succeeds but produces an **unsigned** release
APK (a build warning, no fallback to debug signing) — see "Release (CD)" below for how CI handles
signing, and setup.md's "Software Required to Build" for the reasoning behind that design.

The `playRelease` variant as a whole — `:androidApp:bundlePlayRelease`'s AAB, and any APK
`assemblePlayRelease` produces too — additionally accepts a second, **optional** signing identity
under the same three-source priority — the *upload* key, distinct from the app signing key above:

| `-P` property | Environment variable | `local.properties` key |
| --- | --- | --- |
| `androidUploadKeystorePath` | `ANDROID_UPLOAD_KEYSTORE_PATH` | `android.upload.keystore.path` |
| `androidUploadKeystorePassword` | `ANDROID_UPLOAD_KEYSTORE_PASSWORD` | `android.upload.keystore.password` |
| `androidUploadKeyAlias` | `ANDROID_UPLOAD_KEY_ALIAS` | `android.upload.key.alias` |
| `androidUploadKeyPassword` | `ANDROID_UPLOAD_KEY_PASSWORD` | `android.upload.key.password` |

With none of these four set, `playRelease` simply signs with the app signing key instead — a
legitimate choice for a local, unpublished build. `release.yml` and `publish-play.yml` require all
four regardless (via `-PandroidReleaseSigningRequired=true`), since this project has a dedicated
upload key registered with Play and an AAB signed any other way is not publishable — see
"Publishing to Google Play" below for why this project uses a separate upload key at all.

App icons are at `composeApp/icons/{keryx.icns, keryx.ico, keryx.png}`. Tray icons are at
`composeApp/src/commonMain/composeResources/drawable/tray_icon*.png` — `tray_icon_outlined.png` (white glyph +
black outline) for the macOS menu bar and the Linux SNI panel, `tray_icon.png` (full colour) for the Windows
notification area, the Linux AWT fallback and the window's own title-bar icon. The SwiftUI app's macOS menu bar also
uses `tray_icon.png`, referenced in place by `appleApp/project.yml` and drawn as a template image. These are generated from shared artwork via
`design/icons/make_desktop_icons.sh` (it is preferable to commit generated files).

The SwiftUI app's own icon (macOS and iOS alike) is the Icon Composer file
`appleApp/Keryx/Resources/AppIcon.icon` rather than a PNG set: a teal gradient fill plus the glyph as two
layers (`pole.svg`, `waves.svg`), from which Xcode renders Liquid Glass, dark and tinted variants and the
flattened fallbacks for pre-26 OS versions (building it needs Xcode 26 or later). The layer SVGs are copies of
`design/icons/svg/app_icon_apple_{pole,waves}.svg` — the desktop glyph at the same size (about 65% of the canvas wide), with the
waves drawn as filled outlines rather than strokes, since the icon renderer draws a stray seam through a stroked
arc. Edit it in Icon Composer (bundled with Xcode) and keep the two SVG copies in sync.

The app's store/menu category is set per platform in `nativeDistributions`: macOS uses
`appCategory = "public.app-category.news"` (`LSApplicationCategoryType`) since Apple's App Store
taxonomy has no plain "Internet" category; Linux uses `menuGroup = "Network;News;Feed;"`, written
verbatim into the generated `.desktop` file's `Categories=` field — `Network` is the relevant main
category in the freedesktop.org Desktop Menu Specification, with `News` and `Feed` as matching
registered additional categories. Windows/jpackage has no category concept (its `menuGroup` is only
the Start Menu folder name), so nothing is set there.

The deb/rpm package ships a system `.desktop` file (`linux { shortcut = true }`, needed for
AppStream's `<launchable>` — see "Linux package metadata" above) but does **not**
register the `keryx://` custom URI scheme: jpackage's own `.desktop` template has no `%u` on its
`Exec` line, so the URI would never reach the process that way regardless. Instead the app
registers itself on first launch (`LinuxUriSchemeRegistrar`), writing
`$XDG_DATA_HOME/applications/keryx-url-handler.desktop` (default `~/.local/share/applications`) and an
association in `$XDG_CONFIG_HOME/mimeapps.list` (default `~/.config/mimeapps.list`). This also covers
`createDistributable` app images and tarball installs. Both files live in the user's home and are **not removed when the
package is uninstalled**, and there is no uninstall hook to clean them up. This is not harmless: the surviving
`[Default Applications]` entry in `mimeapps.list` keeps pointing `keryx://` at a launcher path that no longer exists,
so `xdg-open` (or a browser resolving the scheme) can fail until the two are removed manually — delete
`keryx-url-handler.desktop` from the applications directory and drop the `x-scheme-handler/keryx` line(s) from
`mimeapps.list`.

> [!IMPORTANT]
> **Custom-URI linking confirmation**: `./gradlew :composeApp:run` cannot complete Dropbox / OneDrive linking on any desktop OS — macOS routes `keryx://` to the packaged app, and the Windows/Linux startup registration deliberately skips non-packaged launchers. To verify linking behavior, build with `createDistributable` and launch the packaged app (see [setup.md](setup.md) "Common Issues" for details).

### `.opml` file association

Double-clicking (or "Open With Keryx" on) an `.opml` file launches Keryx, opens Settings ▸ Data
and imports its subscriptions there, with the tab's own spinner and inline result
(`requestOpenedOpmlImport` → `OpmlTransferController` — see [app-architecture.md](app-architecture.md));
a file opened during first-run Setup is imported once Setup is done, and one that can't be read
shows the import error on that tab. Registration mirrors the `keryx://` scheme above,
per platform:

- **macOS**: declared at build time via `CFBundleDocumentTypes` in the same
  `infoPlist { extraKeysRawXml }` block as `CFBundleURLTypes`. `LSHandlerRank` is `Default` (not
  `Alternate`) so a plain double-click launches Keryx directly rather than only adding it to the
  "Open With" submenu. macOS has no single built-in system UTI for OPML, and the third-party feed
  reader ecosystem never converged on one either — NetNewsWire uses `org.opml.opml` (the closest
  thing to a de facto standard, since OPML itself predates Apple's UTI system), Reeder uses
  `com.reederapp.opml`, and Overcast uses `unofficial.opml`. Exporting a Keryx-owned UTI for `.opml`
  (`works.merc.keryx.opml`) instead of these would make Keryx invisible in Finder's "Open With" menu
  on any Mac where another app has already claimed the `.opml` extension for one of these
  other identifiers — the file resolves to whichever UTI is already bound to that extension, and a
  competing export doesn't win that binding. `LSItemContentTypes` therefore lists all three known
  identifiers, declared via `UTImportedTypeDeclarations` (Keryx is a consumer of these identifiers,
  not their owner) rather than `UTExportedTypeDeclarations`, so Keryx is offered as a handler
  whichever one (if any) is already bound to `.opml` on the user's machine.
- **Windows**: registered at startup (`registerWindowsOpmlAssociation`) under a dedicated
  `Keryx.opml` ProgID (`HKEY_CURRENT_USER\Software\Classes\.opml` → `Keryx.opml` →
  `shell\open\command`), the same per-user, no-admin-needed mechanism as the URI scheme.
- **Linux**: registered at startup (`LinuxOpmlAssociationRegistrar`), writing a *second* user-level
  `.desktop` entry (`keryx-opml-handler.desktop`, `Exec=... %f` — a bare local path, not a URI) plus
  a shared-mime-info package XML at `$XDG_DATA_HOME/mime/packages/keryx-opml.xml` mapping the
  `*.opml` glob to `application/x-opml+xml`, since that MIME type isn't guaranteed to be predefined
  by the distro's own `shared-mime-info` package. As on macOS, no single OPML MIME type is
  standardized across Linux feed readers either, so the `.desktop` entry's `MimeType=` also lists
  the other candidate seen in the wild, `text/x-opml` (`OPML_MIME_TYPE_ALT`) — but only there, not
  in Keryx's own shared-mime-info package, so Keryx becomes an eligible opener if another
  already-installed reader's package has bound `.opml` to that type instead, without Keryx itself
  asserting a second, conflicting glob mapping for `.opml`. Same gate as the URI scheme: only
  registers from a packaged launcher, so `./gradlew :composeApp:run` never creates these files
  either. Like the `keryx://` scheme's `keryx-url-handler.desktop` and `mimeapps.list` entry, all of
  these files live in the user's home and are **not removed when the package is uninstalled** — the
  same leftover-association risk applies (a stale entry pointing at a removed launcher), with the
  same manual cleanup: delete `keryx-opml-handler.desktop` and `keryx-opml.xml`, and drop the
  `application/x-opml+xml` and `text/x-opml` line(s) from `mimeapps.list`. Also rerun
  `update-mime-database` against `$XDG_DATA_HOME/mime` (default `~/.local/share/mime`) afterward —
  deleting `keryx-opml.xml` alone leaves the compiled MIME cache pointing at the removed type until
  the database is rebuilt.
- **Android**: declared entirely in `androidApp/src/main/AndroidManifest.xml` as two more
  `ACTION_VIEW` intent-filters on `MainActivity` — unlike the three desktop OSes above, there is no
  startup-time registration step; the manifest declaration alone is what makes Keryx appear in the
  system's "Open with" chooser. As on macOS and Linux, there is no single standardized OPML MIME
  type, and Android content providers commonly report a plain `.opml` file as
  `application/octet-stream` rather than any XML-flavored type — so MIME matching alone would miss
  most real files. A MIME-based filter (`application/x-opml+xml`, `text/x-opml`, `text/xml`,
  `application/xml` — the last two being generic types the Linux entry above deliberately omits) and an
  extension-based fallback filter (`scheme="content"`, `host="*"`, `mimeType="*/*"`,
  `pathPattern=".*\\.opml"`, matching on the `content://` URI's path regardless of the reported MIME
  type) are declared as **two separate intent-filters**, not combined `<data>` tags within one:
  Android pools every `<data>` element's scheme/host/mimeType/pathPattern within a single
  `<intent-filter>` into one shared match set (`IntentFilter.matchData`), so a `pathPattern`
  declared on one `<data>` tag would silently apply to every other `<data>` tag's plain MIME type in
  the same filter too — an intent whose MIME type matched but whose `content://` path lacked a
  literal `.opml` suffix (the common case, since SAF document IDs are often opaque) would then fail
  to match the filter at all, defeating the MIME-based tags entirely. Splitting them keeps a
  plain-MIME match independent of the `.opml` suffix. The fallback filter's `host="*"` is required,
  not decorative: `IntentFilter.matchData` only evaluates a `pathPattern` at all when the filter also
  declares a host, so without one the fallback would silently never match any real `content://` URI
  (whose actual authority is the serving provider, e.g. `com.android.externalstorage.documents`, and
  can't be enumerated up front) — `"*"` is `IntentFilter`'s documented wildcard for "any host".
  `AndroidOpmlOpen.kt`'s `handleOpmlOpenIfPresent` reads the incoming `content://` `Uri`
  via `ContentResolver` and excludes the `keryx://` OAuth redirect, which shares the same
  `MainActivity`/`ACTION_VIEW` handling through a separate intent-filter. Accepting `text/xml`/
  `application/xml` means Keryx also appears in the chooser for unrelated XML files — a trade-off
  Linux avoids by not declaring those types — and malformed input is
  handled the same way as the other platforms: the read or `OpmlImporter.import` failure is shown
  as the Data tab's inline import error rather than propagated.

## Release (CD)

`.github/workflows/release.yml` builds the packages and attaches the installers to the GitHub
Release — **macOS (arm64), Linux (x86_64 and arm64), Windows (x86_64), and Android (universal
APK)** (cross-compilation is not supported, so each architecture needs its own runner) — and
separately **publishes the Android AAB to Google Play** (see "Publishing to Google Play" below).
The AAB itself is never attached to the GitHub Release: neither a user nor the in-app updater can
install one (`selectUpdateAsset` never matches a `.aab`), so the only place it belongs is Play.

Linux arm64 ships with the same caveat noted in `known-issues.md`: the article reader's web-view
library ships no `linux-aarch64` binary, so on that architecture the reader falls back to a
Compose-drawn simplified view instead of using the native web view (never a freeze — the fallback
covers block structure, inline decorations, and images, and embedded content that needs a real
browser engine becomes a button that opens it externally).

**Workflow lint.** Most of what this section describes (`release.yml`, `publish-play.yml`,
`publish-app-store.yml`, `.github/scripts/`) only ever runs when a release is cut or a store
submission is made, so `.github/workflows/lint-workflows.yml`
checks it on every push that touches `.github/**`, statically with `shellcheck` (preinstalled on
`ubuntu-latest`) over `.github/scripts/*.sh`, and `actionlint` over every workflow — undefined
`inputs`/`matrix`/`needs` references, unknown action inputs, expression type errors, and each `run:`
block through shellcheck. It cannot catch a misspelled `steps.<id>.outputs.<name>`, since step
outputs are only written at run time through `$GITHUB_OUTPUT`. Beyond these static checks it also runs
`.github/scripts/test-play-tracks.sh`, which checks the Play track rules in `play-tracks.sh`, since
those rules decide what reaches production. The test hardcodes the same expectations as the table
in "Publishing to Google Play" rather than reading it, so a change to the rules updates the table,
`play-tracks.sh` and the test's expectations together. `test-publish-play.sh` then runs
`publish-play.sh` end to end against a stubbed `curl` (with a throwaway key it generates), checking
which tracks it publishes to, whether it commits, and its job summary when some or all tracks are
skipped. actionlint is not preinstalled, so
the workflow downloads a pinned release tarball and verifies it against a hardcoded SHA-256; to
upgrade, update `ACTIONLINT_VERSION` and `ACTIONLINT_SHA256` together (the digest is listed in that
release's `actionlint_<version>_checksums.txt`). A runner label that version does not know yet (now the
`xcode-27` preview label) is declared in `.github/actionlint.yaml`, which both the workflow and a local
run read. Run the same checks locally, with no install, via Docker (keep the image tag in step with
`ACTIONLINT_VERSION`):

```bash
docker run --rm -v "$PWD:/repo" -w /repo rhysd/actionlint:1.7.12
docker run --rm -v "$PWD:/mnt" -w /mnt koalaman/shellcheck:stable .github/scripts/*.sh
bash .github/scripts/test-play-tracks.sh   # needs jq
bash .github/scripts/test-publish-play.sh  # needs jq, openssl and bash 4.4+
```

Flow:

1. Publish a GitHub Release with a `vMAJOR.MINOR.PATCH` tag, optionally with a SemVer-style
   pre-release suffix (e.g. `v0.1.0`, `v1.2.0-beta.1`).
2. The workflow triggers on `release: published`, strips the leading `v`, and passes the result as `-PappVersion`.
3. Eight jobs, ten runs in total:
   - Five `package-*` jobs have no dependencies and run in parallel: `package-macos`,
     `package-linux`, `package-snap`, `package-windows` and `package-android`. `package-linux` and
     `package-snap` are each an `x86_64`/`arm64` matrix (`ubuntu-latest`/`ubuntu-24.04-arm` and
     `ubuntu-24.04`/`ubuntu-24.04-arm` respectively), so those five jobs make seven runs.
   - `attach-fdroid-version` (see "Publishing to F-Droid") and `publish-play` (see its own bullet
     below) depend only on `package-android`.
   - `deploy-pages` is gated on `package-macos`, `package-linux`, `package-windows` and
     `package-android` — not on `package-snap`.

   The arm64 matrix legs run `android-actions/setup-android@v3` first, since `:composeApp`'s Android
   target needs `ANDROID_HOME` merely to configure and the `ubuntu-24.04-arm` image — unlike
   `ubuntu-latest` — ships no Android SDK at all. What the jobs do:

   - `package-macos` builds the native SwiftUI macOS app (`appleApp/`, with Xcode on a macOS
     runner), Developer ID signed and notarized, and attaches `Keryx-<version>-macos-arm64.dmg`,
     `Keryx-<version>-macos-arm64.zip` and the Sparkle `appcast.xml`. **For a pre-release tag, no
     `.dmg` is built; the `.zip` and `appcast.xml` are still attached.** A missing secret fails the
     job — see "SwiftUI macOS app" below. The Compose macOS app is no longer released.
   - `:composeApp:packageDeb :composeApp:packageRpm` (Linux runner, once per architecture, after installing `fakeroot`/`rpm` for jpackage), attached as `Keryx-<version>-linux-<arch>.deb`, `Keryx-<version>-linux-<arch>.rpm` **and `Keryx-<version>-linux-<arch>.zip`** for `<arch>` in `x86_64`, `arm64`. **For a pre-release tag, `packageDeb`/`packageRpm` are skipped and only the `.zip` is attached** (same reasoning as the Windows MSI case below). A failure on one architecture's leg (`fail-fast: false`) does not withhold the other's assets.
   - `package-snap`, a separate job (also an `x86_64`/`arm64` matrix, `ubuntu-24.04`/`ubuntu-24.04-arm`)
     so a `snapcraft` failure on either architecture can never block the deb/rpm/zip job above from
     reaching the release (see "Linux Snap package" above for why it also needs its own
     `ubuntu-24.04`-family runner rather than `ubuntu-latest`).
     - **Build and attach.** It runs
       `sudo snapcraft pack --destructive-mode --platform <platform> --output "Keryx-$VERSION-linux-<arch>.snap"`
       against `snap/snapcraft.yaml` (after `sudo snap install snapcraft --classic`) and attaches the
       resulting `Keryx-<version>-linux-<arch>.snap` — unlike `.deb`/`.rpm`, this **is** attached for
       pre-release tags too, since snapcraft's `version:` field isn't restricted to
       `MAJOR.MINOR.PATCH` the way jpackage's packaging metadata is. `--platform` (`amd64` or `arm64`,
       snapcraft's own vocabulary — `<arch>` in the output filename spells it `x86_64`/`arm64` to
       match the `.zip`/`.deb`/`.rpm` convention instead) is required as soon as `snapcraft.yaml`
       declares more than one entry under `platforms:` (core24's replacement for the old
       `architectures:` key): `--destructive-mode` builds directly on the unsandboxed host and
       refuses to produce more than one snap per invocation, so each matrix leg must say which
       declared platform it is building.
     - **Snap Store publish.** After the GitHub Release attachment, the same job also **publishes
       the snap to the Snap Store** (`snapcraft upload --release=<channel>`, gated on the
       `SNAPCRAFT_STORE_CREDENTIALS` secret below being set at all) — once per architecture, each
       creating its own revision under that channel.
     - **Channel selection.** The channel is `edge` when the tag carries a pre-release suffix **or**
       the GitHub Release itself is marked as a pre-release, and `stable` otherwise (the deb/rpm/msi
       skip checks above key on the tag suffix alone; only the Snap Store channel and the Play
       tracks also honour the Release's own pre-release flag, since a snap mis-channelled to
       `stable` is pushed to every Store user by snapd's own auto-refresh with no way to recall it,
       and a Play production release can likewise be halted but not recalled — see "Publishing to
       Google Play"). Because a plain tag is a
       full release even while the major version is still 0 (see "GitHub Release flags" below), a
       plain 0.x release goes to `stable`.
   - `:composeApp:createDistributable :composeApp:packageMsi` (Windows runner — `windows-latest` ships a compatible WiX Toolset version (v3/v4/v5) preinstalled, so no separate WiX setup step is needed; see [setup.md](setup.md)), attached as `Keryx-<version>-windows-x86_64.msi` **and `Keryx-<version>-windows-x86_64.zip`**. **For a pre-release tag, `packageMsi` is skipped and only the `.zip` is attached** — MSI's `ProductVersion` must be purely numeric (see below), so every pre-release of a given target version would collapse to the same `ProductVersion` under the fixed `upgradeUuid`, and WiX would not recognize a later pre-release or the eventual final release as an upgrade of an earlier one.
   - `:androidApp:assembleGithubRelease`, `:androidApp:bundlePlayRelease` and
     `:androidApp:assembleFdroidRelease` (Ubuntu runner), building the APK from the `github` flavor (carries `REQUEST_INSTALL_PACKAGES`, since it's the one an
     in-app update installs over — see the "Android (APK / AAB)" section above) and the AAB from
     `play` (the Play Console submission artifact, which must not carry that permission). Unlike
     the desktop installers, Android packages are built for pre-release tags too, because Android has
     no equivalent version-metadata restriction — `versionCodeOf` (see "Android (APK / AAB)" above)
     keeps every pre-release version distinct on its own — and testers need a signed APK.
     - **Build and attach.** Only the APK is attached to the GitHub Release, as
       `Keryx-<version>-android-universal.apk` — the AAB is never attached (see the note at the top
       of this section for why); instead it is uploaded as a build artifact
       (`actions/upload-artifact`) for the separate `publish-play` job below to consume.
     - **Developer-signed `fdroid` APK.** The `fdroid` flavor is built in the same invocation, signed
       with the same app signing key as the `github` APK, and attached as
       `Keryx-<version>-android-fdroid.apk`. It is not meant for anyone to download: F-Droid rebuilds
       the tag and, if its result matches this APK apart from the signature, publishes this one, so
       F-Droid users share every other channel's signature (see "Publishing to F-Droid" below). The
       in-app updater only ever picks the `-android-universal.apk` asset, so it never offers this
       one to a sideloaded install.
     - **R8 mappings.** `Keryx-<version>-android-universal-mapping.txt` and
       `Keryx-<version>-android-fdroid-mapping.txt` are the R8 mappings of those two APKs, attached so a
       stack trace from either can be retraced (see "Android (APK / AAB)" above). Since F-Droid's build
       matches the attached `fdroid` APK, its mapping also reads a trace from F-Droid's copy. The step
       fails if either mapping is missing. The `play` AAB carries its own mapping for Play Console, so
       none is attached for it. Neither name ends in `-android-universal.apk`, so the in-app updater
       never picks one.
   - `attach-fdroid-version`, a separate job (needs `package-android`, whose output carries the
     version) that attaches `fdroid-version.json` (`{"versionName":"<version>","versionCode":<n>}`, the
     code taken from `versionCodeOf` through the `printAndroidVersionCodes` probe). F-Droid's update
     checker reads it from the latest release — see "Publishing to F-Droid" below. Without it that
     release never reaches F-Droid, so a failure turns the whole run red; but being its own job, it
     holds back neither `publish-play` nor `deploy-pages`, which depend on `package-android` alone.
     If it fails, re-run just this job ("Re-run failed jobs"). It is not an `.apk`, so the in-app
     updater's asset selection never considers it.
   - `publish-play`, a separate job (needs `package-android`, so it starts only once that job's AAB
     artifact exists) that downloads that artifact and **publishes it to Google Play**
     (`.github/scripts/publish-play.sh`, one atomic Play Developer API edit that uploads the AAB
     once and assigns it to every configured track), gated on the `PLAY_SERVICE_ACCOUNT_JSON` secret below being set
     at all — same skip-if-unconfigured pattern as the Snap Store publish above. Kept as its own job
     (rather than a step inside `package-android`) so a Play publish failure never withholds the APK
     already attached to the GitHub Release, the same reasoning as `package-snap`'s own separation
     from `package-linux`. See "Publishing to Google Play" below for the full setup and the tracks
     this targets.

   `deploy-pages` (triggers the Cloudflare Pages deploy hook for the download page) waits on
   `package-macos` / `package-linux` / `package-windows` / `package-android`, but deliberately
   **not** `package-snap` — a Store publish delay shouldn't hold back updating the page once every
   other installer is already live.

   The Linux and Windows `.zip` files are archives of the non-packaged app image produced by
   `:composeApp:createDistributable`, for users who prefer not to use an installer package. The macOS `.zip` is the
   notarized app itself, and is what the macOS app updates itself from.

The **tag is the single source of truth for the version**. `appVersion` in `shared/build.gradle.kts` and
`composeApp/build.gradle.kts` (the same resolution, in both) resolves
`-PappVersion` > `APP_VERSION` env var > the literal in the file, and drives `BuildConfig.VERSION` (shown in the
About screen, and used by the update checker) as the full tag, pre-release suffix included.
`composeApp/build.gradle.kts` separately derives `appPackageVersion` from it by stripping any pre-release suffix,
and that drives the native-distribution `packageVersion` for every target — jpackage's packaging metadata
(CFBundleVersion, RPM `%version`, MSI `ProductVersion`) must stay purely numeric `MAJOR.MINOR.PATCH` and cannot
carry a pre-release suffix. For a plain (non-prerelease) tag the two are identical, so nothing changes; local
builds fall through to the same `"0.0.0"` literal for both. A tag that does not yield a jpackage-compatible
`MAJOR.MINOR.PATCH[-<pre-release>]` version fails the workflow early with an explicit message.

The macOS app is built for arm64 only (the shared framework has no Intel slice), hence the architecture in the
artifact name — it leaves room for an x86_64 or universal build alongside it later.

### 0.x versions and pre-release tags on macOS

> This section and "Signing & Notarization (Compose macOS build)" below concern the Compose macOS build,
> which is no longer released: it is still packaged locally and by `ci.yml`'s "Verify packaging (macOS)"
> step, whose checks keep the Compose app's own in-app updater working.

jpackage refuses a macOS `--app-version` whose first component is `0` (it enforces the CFBundleVersion rule that
versions start at 1), and it fails `createDistributable` — not just the DMG step — so a `0.x` release would
otherwise be impossible to package at all. jpackage also requires the packaging version to be purely numeric
(`MAJOR.MINOR.PATCH`), so a pre-release-suffixed tag like `1.2.0-beta.1` can't be handed to it either — the same
restriction applies to RPM's `%version` field and MSI's `ProductVersion` on the other two platforms. jpackage has
no separate `--mac-app-version` input, and the Compose plugin's own validation covers neither case, so neither
can be configured away.

`composeApp/build.gradle.kts` works around both with `appPackageVersion` (`appVersion` with any pre-release
suffix stripped, see above), which feeds the shared `packageVersion` for deb/rpm/msi, and its macOS-only
derivative `macOsPackageVersion`: when `appPackageVersion`'s major component is `0`, macOS is additionally
packaged under the placeholder `1.0.0` (applied via `macOS { packageVersion }` only — deb/rpm/msi accept `0.x`
and are left alone). A major version of 1 or higher is passed through untouched. Whenever the packaged
`macOsPackageVersion` ends up different from the true `appVersion` — the 0.x placeholder, a stripped pre-release
suffix, or both at once — `restoreMacOsShortVersion` rewrites `CFBundleShortVersionString` back to the real
version in `createDistributable`'s `doLast`; when they already match (a plain, non-prerelease, major-1-or-higher
tag) it is a no-op.

jpackage signs the bundle *before* that `doLast` runs, so a write-back invalidates the ad-hoc seal — which is
why the same `doLast` then **re-signs** the bundle (`resealMacOsBundle`: `codesign --force --deep
--preserve-metadata=entitlements,flags,runtime --sign -`), **checks that the re-sign changed nothing about the
signature but its hashes** (`macSignatureProperties` compares `codesign -dv`'s `flags=` and `hashes=13+N`
before and after), and finally **verifies** it (`verifyMacOsBundleSeal`: `codesign --verify --strict --deep`),
failing the build outright at any of them.

`--preserve-metadata` is what makes that middle step pass, and it is load-bearing rather than defensive.
Compose Desktop signs the app image with its own `default-entitlements.plist` — `allow-jit`,
`allow-unsigned-executable-memory`, `disable-library-validation` — **and** the hardened-runtime flag, all of
which a JVM needs to run at all on Apple Silicon. Naming `--options runtime` by hand reproduces the flag while
silently dropping the entitlements (`hashes=13+7` becomes `13+3`), which yields a bundle that passes
`codesign --verify` and is then killed by AMFI the moment it launches — a failure `verifyMacOsBundleSeal` alone
cannot see, since the seal really is valid. Hence both the metadata preservation and the before/after
comparison; neither is redundant with the seal verify. The verify runs on every macOS build whether or not anything was patched; on Windows and
Linux all three steps are no-ops, since no `.app` exists there. This is not cosmetic: the in-app updater runs
that exact check against every downloaded bundle before swapping it in (see
[background-update.md](background-update.md)), so an app image that cannot pass it leaves the release ZIP
un-installable **by the in-app updater** — a manual install of the very same ZIP keeps working, since the kernel
never re-hashes `Info.plist` at launch — so ordinary manual smoke-testing of a downloaded ZIP cannot catch a
broken seal; the build-time verify is the only thing that does. The DMG is unaffected either way, because
jpackage re-signs its own copy of the app image while building it — only the ZIP asset, made straight from
`binaries/main/app`, can carry a broken seal.

The net effect for `0.1.1`: the tag, `BuildConfig.VERSION` (About screen), the update checker, and the version
Finder shows are all `0.1.1`. Only `CFBundleVersion` keeps the `1.0.0` placeholder, which is an internal build
identifier that never surfaces. The intermediate artifact is named `Keryx-1.0.0.dmg`, but the workflow's rename
step derives the final asset name from the tag, so the attached file is still `Keryx-0.1.1-macos-arm64.dmg`. For a
pre-release tag such as `1.2.0-beta.1`, the same split applies to the numeric metadata: `BuildConfig.VERSION`,
Finder's displayed version, and the release asset name are all `1.2.0-beta.1`, while `CFBundleVersion` / RPM
`%version` / MSI `ProductVersion` are all the stripped `1.2.0`.

Set `DROPBOX_APP_KEY` / `GOOGLE_DRIVE_CLIENT_ID` / `GOOGLE_DRIVE_CLIENT_SECRET` / `ONEDRIVE_CLIENT_ID` as
**repository secrets**. If they are unset the build still succeeds, but the released app has the corresponding
cloud integration hidden entirely (see `CloudStorageAvailability`).

For Snap Store publishing, register the snap name once (`snapcraft register keryx`) and set
`SNAPCRAFT_STORE_CREDENTIALS` as a repository secret — the value comes from `snapcraft export-login`
(scoped to the `keryx` snap with the `package_access,package_push,package_update,package_release`
ACLs), not a plain username/password. Like the cloud-provider keys above, an unset secret does not
fail the build: the "Publish to Snap Store" step is skipped entirely (the `.snap` is still built and
attached to the GitHub Release), so the workflow only starts publishing once this secret is
configured.

No `password-manager-service` auto-connect request is filed after publishing — see "Linux Snap
package" above for why (Snapcraft reviewers decline this interface's auto-connect on principle)
and for the `LibSecretTokenStorage`/Secret-portal path used instead, which needs no such request.

For Android release signing, set `ANDROID_RELEASE_KEYSTORE_BASE64`, `ANDROID_RELEASE_KEYSTORE_PASSWORD`,
`ANDROID_RELEASE_KEY_ALIAS`, `ANDROID_RELEASE_KEY_PASSWORD`, and (optionally, see "App signing key
vs. upload key" below) `ANDROID_UPLOAD_KEYSTORE_BASE64`, `ANDROID_UPLOAD_KEYSTORE_PASSWORD`,
`ANDROID_UPLOAD_KEY_ALIAS`, `ANDROID_UPLOAD_KEY_PASSWORD` as repository secrets. Each keystore is a
Base64-encoded PKCS12/JKS file; the workflow decodes both at build time.

**Enrolling the app signing key with Google Play (one-time).** Generate the keystore locally and,
when creating the app in Google Play Console, enroll it as the **existing app signing key**: Play
Console never accepts the raw JKS/PKCS12 file directly — first encrypt it with Google's PEPK (Play
Encrypt Private Key) tool
(`java -jar pepk.jar --keystore=<path> --alias=<alias> --output=<encrypted-file> --encryptionkey=<key-from-play-console>`,
downloaded from the Play App Signing enrollment page), then upload the resulting encrypted file.

**App signing key vs. upload key.** Google re-signs every APK with the **app signing key** just
enrolled before it ever reaches a device — that re-signed identity is what has to be consistent
everywhere, not the key a given artifact happened to be built with. This project takes advantage of
that: `githubRelease`'s APK is signed directly with the app signing key (so it already carries the
identity a device will see, matching what sideloading needs), while `playRelease`'s AAB is signed
with a **separate upload key** instead — the key Play's own signing-config UI shows as the "upload
key certificate" once one is registered, distinct from the "app signing key certificate" alongside
it. Google explicitly allows reusing the app signing key as its own upload key — for a *local*,
unpublished build, simply not setting the four `ANDROID_UPLOAD_*` values does that (see
`androidApp/build.gradle.kts`'s `signingConfigs`) — but registering a dedicated upload key is
Google's recommended hardening, and it is what this project actually does. Because a dedicated
upload key is registered with Play Console, that fallback is not an option once publishing is
actually involved: Play only recognizes an AAB signed with the registered upload key certificate
(or the app signing key certificate, if no upload key were ever registered) and rejects anything
else, so the two publishing workflows require the dedicated key below rather than allowing the
fallback.

**All eight signing secrets are required together for anything that publishes.** `release.yml` and
`publish-play.yml` both pass `-PandroidReleaseSigningRequired=true`, which turns a missing or
half-configured app-signing secret into an immediate build failure (as always), and — separately —
*any* incomplete upload secret, half-configured or fully unset, into the same failure: this project
has a dedicated upload key registered with Play, so a `playRelease` AAB signed with anything else
(the app-signing-key fallback included) is not a publishable artifact, only a locally useful one.
Either way, this workflow must never succeed with an unsigned artifact or a half-formed signing
identity. Outside that flag — a plain local `./gradlew build`/`bundlePlayRelease` — the four
`ANDROID_UPLOAD_*` values stay optional and the app-signing-key fallback above still applies.

**What has to match across channels is the identity Play re-signs to, not the build-time key.**
`androidApp/build.gradle.kts`'s `signingConfigs` block is not flavor-scoped by itself — `playRelease`
is repointed at the upload key through the `androidComponents` variant API instead (see that file),
leaving `githubRelease` on the app signing key unchanged. This is why the two channels stay
compatible for an in-place update (`INSTALL_FAILED_UPDATE_INCOMPATIBLE` otherwise): a device already
running the GitHub APK sees Play's own install as coming from that same app signing key, because
Play re-signed it that way — never mind that the AAB was uploaded signed with something else
entirely.

`ci.yml`'s ordinary build job never receives these secrets — deliberately, since it runs on every
branch push and never publishes anything. AGP wires `assembleRelease` into `:androidApp`'s default
`build` task regardless of whether the artifact is ever consumed (`bundlePlayRelease` is not part of any
aggregate lifecycle task, which is why `release.yml` above invokes it explicitly), but
`androidApp/build.gradle.kts`'s `signingConfigs` block treats a completely unconfigured signing
identity as the unsigned-release case (a build warning, not a failure — see "Android release
signing keystore" in [setup.md](setup.md)) rather than requiring `androidReleaseSigningRequired`.
So plain `./gradlew build` — in CI or locally — needs no keystore at all; only a workflow that
actually distributes the result (`release.yml`, and `publish-play.yml` below) opts into hard
failure instead.

### SwiftUI macOS app (Developer ID, notarization, Sparkle)

The macOS release is the native SwiftUI app (`appleApp/`), built by the `package-macos` job as
`Keryx-<version>-macos-arm64.{dmg,zip}`. It replaced the Compose macOS app, which is no longer
released; an installed Compose app's in-app updater picks up the same `.zip` and so replaces itself
with this app (its data is not carried over — see "Apple Native Apps (SwiftUI)" in
[app-architecture.md](app-architecture.md)).

**A missing secret fails the release.** Right after checking out, the job runs
`.github/scripts/check-release-config.sh` with the names of the repository secrets below, and the
script requires each one it is given to be set and non-empty (the App Store workflow calls it with
its own list — see "Publishing to the App Store"). If any is missing, it names the missing ones in
an error and the job fails before building anything, so `deploy-pages` (which waits for this job)
does not run either: a release never goes out without its macOS package, and never with an unsigned
one.

**One-time setup.** In developer.apple.com → Identifiers, register the share extension's App ID,
`works.merc.keryx.share`, next to the app's `works.merc.keryx`, and enable the App Group
`group.works.merc.keryx` on both. Then create, with the Developer ID Application certificate, a
**Developer ID** provisioning profile for each of the two App IDs (each includes the App Group), and
set the secrets below. A release from a commit that has the share extension needs all of this: without
the extension's App ID, profile and `APPLE_PROVISIONING_PROFILE_SHARE_EXTENSION`, the job fails before
building (the App Store's two extension profiles are set up under "Publishing to the App Store").

| Secret | Content |
| --- | --- |
| `APPLE_DEVELOPER_ID_CERT_P12` | The **Developer ID Application** certificate with its private key, exported as `.p12` and base64-encoded (`base64 -i certificate.p12`) |
| `APPLE_DEVELOPER_ID_CERT_PASSWORD` | The password the `.p12` was exported with |
| `APPLE_TEAM_ID` | The 10-character Team ID |
| `APPLE_PROVISIONING_PROFILE` | The **Developer ID provisioning profile** for `works.merc.keryx`, base64-encoded. The `keychain-access-groups` entitlement is restricted: without a profile that authorizes it the signed app is refused at launch |
| `APPLE_PROVISIONING_PROFILE_SHARE_EXTENSION` | The Developer ID provisioning profile for the share extension, `works.merc.keryx.share`, base64-encoded. Both App IDs must have the App Group `group.works.merc.keryx` enabled, and both profiles must include it |
| `APPLE_NOTARY_KEY` | The text of an App Store Connect API key (`AuthKey_<id>.p8`) used by `notarytool`. Lost line breaks (and stray spaces or CRLFs) are restored; a value that is not a private key fails the job at once (the log shows its shape, never its content) |
| `APPLE_NOTARY_KEY_ID` / `APPLE_NOTARY_ISSUER_ID` | That key's ID and its issuer ID |
| `SPARKLE_PRIVATE_KEY` | The release EdDSA private key, as exported by Sparkle's `generate_keys -x`. Its public half is `SPARKLE_PUBLIC_ED_KEY` in `appleApp/Config/Shared.xcconfig` |

`GOOGLE_DRIVE_APPLE_CLIENT_ID` is optional (without it the build hides Google Drive, and the job
warns — see "Apple (macOS / iOS)" above); `DROPBOX_APP_KEY` and `ONEDRIVE_CLIENT_ID` are the same
secrets the other builds use.

Once configured, the job (scripts under `.github/scripts/`, which can also be run by hand apart from
the credentials):

1. Imports the certificate into a throwaway keychain, and writes the app and share extension profiles
   and the notarization key into the runner's temp directory (all removed at the end). The script also
   installs each profile into Xcode's provisioning-profile directory (as `<uuid>.provisionprofile`) and
   removes it afterwards, unless the same profile was already there. The notarization key is rebuilt from its
   base64 body (`prepare-api-key.sh`) and checked to parse as a private key.
2. Runs `package-macos-swiftui.sh`. It first asks Apple's notary service for the submission history —
   a read-only call that fails within seconds if the key, its key id or the issuer id is wrong, rather
   than after the build. Then it archives and exports the app with Xcode (Release, arm64 only —
   the shared framework has no Intel slice), verifies the signatures (hardened runtime, Team ID,
   Sparkle's helper tools), notarizes and staples the app, and writes the `.zip` made from the stapled
   app — plus, for a stable tag, a signed, notarized and stapled `.dmg`. The notary log is printed
   even when notarization succeeds, since it lists warnings worth fixing early. The signing settings
   reach Xcode through a generated, gitignored `appleApp/Local.xcconfig` (so they do not leak onto
   Swift package targets), and the script refuses to run if a developer's own one exists.
   Xcode itself re-signs Sparkle's nested helpers on export, as Sparkle recommends; never add
   `codesign --deep` when signing. The job runs on the `xcode-27` runner with the newest release Xcode
   there, picked by `select-xcode.sh` (see "Which Xcode builds a release" under "CI" in "Building the
   SwiftUI app").
3. Runs `generate-appcast.sh`: Sparkle's `generate_appcast` signs the `.zip` with `SPARKLE_PRIVATE_KEY`
   and writes `appcast.xml`.
4. Attaches the `.zip`, the `.dmg` and `appcast.xml` — in a last step that only runs if everything
   above succeeded.

**Versions.** `CFBundleShortVersionString` is the tag's version (`0.1.0`, `0.1.0-beta.1`) and
`CFBundleVersion` is the workflow run number. Sparkle decides what is newer by the latter, so it only
has to keep increasing.

**The appcast** has a single item: this release's `.zip`, at its GitHub Release download URL. The app
reads it from `releases/latest/download/appcast.xml` (`SUFeedURL`); GitHub's "latest" never points at
a pre-release, so only stable releases reach users, but a pre-release gets the file too, to exercise
the pipeline. Earlier releases are not carried over, and no delta updates or channels are produced.
`generate_appcast` leaves the signature out (with a warning) when `SPARKLE_PRIVATE_KEY` does not
match the `SUPublicEDKey` embedded in the app — every client would reject such an update — and
`generate-appcast.sh` fails in that case. **Losing the private key means no installed copy can be
updated any more**, so keep a backup outside GitHub. `SPARKLE_PUBLIC_ED_KEY` is set for Release
builds only, so a developer's Debug run never polls the feed.

**Rehearse locally first.** Publishing a GitHub Release runs every platform's job (the Play upload,
the Snap Store, `deploy-pages`, …), so check signing and notarization on a Mac before the first run
on GitHub. The packaging script runs by hand with the same inputs:

- Run it from a fresh clone: the script refuses to run while a developer's own
  `appleApp/Local.xcconfig` exists. Copy `local.properties` into the clone so the build gets the OAuth
  client ids.
- Import the `.p12` into a throwaway keychain and add it to the search list (restore the list and
  delete the keychain afterwards).
- Pass the script's inputs as environment variables (listed at the top of
  `package-macos-swiftui.sh`). When the keychains hold more than one Developer ID Application
  certificate — an older one is often still in a developer's login keychain — set
  `SIGNING_IDENTITY` to the SHA-1 of the one to sign with, or the generic name is ambiguous.
- The app is really submitted to Apple's notary service, but nothing is published.

**A new Apple account's first notarization can be slow.** The first submission can stay
`In Progress` far longer than later ones, which usually finish in minutes, and can exceed the
30-minute default below. When running by hand, `NOTARY_TIMEOUT` (default `30m`) extends the wait; on a timeout the
script prints the submission id, so wait for it with `xcrun notarytool wait <id>` (same
credentials), then run again. The workflow does not set `NOTARY_TIMEOUT`, so each submission there
(the app, then the DMG for a stable tag) waits at most 30 minutes, and a slower first submission
fails the job — which is why it is best completed in a rehearsal first.

**Certificate pitfalls:**

- Issue the Developer ID Application certificate from the **G2 Sub-CA**. The previous certificate
  authority expires on 2027-02-01 and the certificates it issued expire with it (see Apple's
  "Replace Developer ID certificates" help page). To tell which one you got, open the certificate in
  Keychain Access and check its issuer; the expiry date alone does not settle it.
- The `.p12` must hold both the certificate and its **private key**. Imported into a throwaway
  keychain, it must show up in `security find-identity -v -p codesigning <keychain>` to be usable
  for signing.
- The certificate inside each provisioning profile (the app's and the share extension's) must be the
  one in the `.p12` (compare their SHA-1).
- Prefer a short ASCII alphanumeric `.p12` password (a few dozen characters at most): very long
  passwords have been seen to fail, for no identified reason. If the certificate will not import or
  sign, re-export it with a shorter password before suspecting anything else.

**First run on GitHub.** Finally, cut an `-alpha` pre-release tag: the whole workflow runs
(including the Play internal/alpha upload and the Snap `edge` channel), but no DMG is built for a pre-release and
GitHub's "latest" still points at the previous stable release. Read the `package-macos`
log, then check an update end to end: point a build's `SUFeedURL` at the produced `appcast.xml` and
update from an older build. (A `-beta` or `-rc` tag also publishes to Play's open testing track, so
set up open testing in Play Console first — see "Publishing to Google Play".)

### GitHub Release flags

A GitHub Release is marked **pre-release only when its tag carries a SemVer pre-release suffix**
(`v1.2.0-beta.1`, `v0.19.0-alpha.1`). A plain tag is a full release, **including while the major
version is `0`**: SemVer's `0.y.z` says the API is unstable, not that the build is unfinished, and
GitHub defines the flag as "not ready for production". Well-known 0.x projects (uv, Ruff, Hugo,
Neovim) publish plain 0.x releases the same way and reserve the flag for `-rc` / `-beta` / nightly
builds. The `release-notes` skill builds the "new release" URL that way.

The flag is not only a label — it decides:

- the **Snap Store channel** (`edge` for a pre-release, `stable` otherwise), as described above;
- whether the **Play tracks** include production: a release with no pre-release label goes to
  production only while the flag is off, as described below in "Publishing to Google Play";
- which release GitHub calls **"Latest"**: `releases/latest` (the API, and `…/releases/latest/download/…`)
  is the newest release that is neither a pre-release nor a draft. F-Droid's update check reads
  `fdroid-version.json` from there (see "Publishing to F-Droid"), so with only pre-releases it would
  get a 404;
- the in-app updater's candidates: a 0.x build lists the releases and treats a plain one as eligible
  whatever the flag says, while a 1.x build asks `releases/latest`.

When publishing a maintenance release of an older line after a newer one exists (a 0.x fix after
1.0, say), **untick "Set as the latest release"**; otherwise "Latest", and with it F-Droid, would
point at the older line and F-Droid's version would go backwards. On Google Play, each requested
track that already holds the newer line's build (or any equal or higher `versionCode`) is left as it
is, so once the newer line has reached every track the publish changes nothing and the job succeeds
with a warning. A track the newer line never reached does get the maintenance build: for example,
the newer release was cut while `PLAY_SERVICE_ACCOUNT_JSON` was unset, its publish failed, or it
was a pre-release and so skipped production (see the versionCode guard in "Publishing to Google
Play").

### Publishing to Google Play

**One-time Google Cloud / Play Console setup**, done once by whoever administers this project's
Play Console listing (`works.merc.keryx`):

1. Enable the Google Play Android Developer API for a Google Cloud project
   (`console.cloud.google.com` → APIs & Services → Library → "Google Play Android Developer API").
2. Create a service account in that same project (IAM & Admin → Service Accounts). It needs no GCP
   role at all — Play Console grants its own permissions separately in the next step. Generate a
   JSON key for it (Keys tab → Add key → JSON) and keep the file.
3. In Play Console → Users and permissions → Invite new users, add the service account's email,
   open the "App permissions" tab, add this one app, and grant it the
   **"Release apps to testing tracks"** and **"Release to production, exclude devices, and use
   Play App Signing"** permissions — nothing at the account level.
4. Set the JSON key's full file contents as the `PLAY_SERVICE_ACCOUNT_JSON` repository secret. Both
   `release.yml` and `publish-play.yml` read it; `release.yml`'s own publish step is skipped
   entirely for as long as this secret is unset, the same skip-if-unconfigured pattern
   `SNAPCRAFT_STORE_CREDENTIALS` above uses.
5. Upload one AAB **manually** through the Play Console UI before the first automated publish. The
   Play Developer API can refuse a publish to a package it has never seen a release for at all
   (a precondition failure, not the same thing as the per-track access above), so the very first
   release of the app has to be created by hand.

**Track constants.** `.github/scripts/play-tracks.sh resolve` picks one of three hardcoded,
comma-separated lists of Play Developer API track ids (`PLAY_TRACKS_ALPHA` / `_BETA` / `_STABLE`)
from the tag's pre-release label and the GitHub Release's pre-release flag, and `release.yml`'s
"Resolve Play track" step calls it (`alpha` is the API's id for Play Console's closed testing and
`beta` for open testing — "closed" itself is not a valid track id; see `publish-play.yml`'s own
`tracks` input). `test-play-tracks.sh` checks it with the same expectations as this table, written
into the test itself — change both together:

| Tag | Pre-release flag | Tracks |
| --- | --- | --- |
| `-alpha` / `-alpha.N` | either | `PLAY_TRACKS_ALPHA` = `internal,alpha` |
| `-beta` / `-beta.N`, `-rc` / `-rc.N` | either | `PLAY_TRACKS_BETA` = `internal,alpha,beta` |
| no label | on | `PLAY_TRACKS_ALPHA` = `internal,alpha` |
| no label | off | `PLAY_TRACKS_STABLE` = `internal,alpha,production` |
| any other label | — | the step fails (`versionCodeOf` already refuses such a tag) |

- `versionCodeOf` orders the labels alpha < beta < rc < no label, so each track only ever moves
  forward as the labels advance.
- A beta or release candidate still goes to internal and closed testing: closed testers do not
  receive the `beta` track unless they also opt in to the open test.
- A stable release is not sent to `beta`: open testers receive production releases anyway, and an
  open test that was never set up would fail the whole edit. **Set up open testing in Play Console
  (its countries / regions and how testers join) before the first `-beta` or `-rc` tag.**
- When the flag and the label disagree, the narrower set wins, as in `package-snap`'s channel
  selection: a production release can be halted but not recalled.
- A stable release goes to every user at once (`status: "completed"`), not as a staged rollout.
- Because every publish commits with `CANCEL_IN_REVIEW_AND_SUBMIT` (below), publishing anything
  while a production release is still in review cancels that review and resubmits it together
  with the new changes, so its review starts over. Hold back a GitHub Release while a production
  review you are waiting on is in progress.

Play refuses a second upload of a `versionCode` it has already seen, so publishing one build to
several tracks can't be done as one upload per track. `.github/scripts/publish-play.sh` instead
opens a single Play Developer API edit, uploads the AAB once, points every listed track's release
at the resulting `versionCode` (`edits.tracks.update`), and only then commits. If any step fails, the
edit is deleted rather than committed, so a failed publish never leaves one track updated and the
other not. The commit passes `changesInReviewBehavior=CANCEL_IN_REVIEW_AND_SUBMIT` explicitly: a
newer build superseding an older release still in review is the intended outcome, whereas
`ERROR_IF_IN_REVIEW` would fail the automatic publish until that review finished. The script
calls the API directly with `curl`/`jq`/`openssl` (signing the service account's OAuth JWT itself) rather than through a third-party action; it validates each track id
before making any request.

The script never moves a track back to an older build. Before assigning anything, it reads every
track inside the same edit (`edits.tracks.list`) and skips — with a warning — each listed track
that already holds this `versionCode` or a higher one, in any release status. An older build can
otherwise arrive after a newer one: two release runs finishing in the other order, a
`publish-play.yml` retry of an older tag that was never published, or a stable hotfix (say
`v0.31.1`) cut after a newer pre-release (`v0.32.0-beta.1`) already went to the testing tracks
they share. Reading inside the edit makes the check race-free: committing any other edit for the
app, or opening a new one as the same service account, invalidates this edit, so its commit fails
rather than acting on what it read. Both behaviours are documented in the Play Developer API's
[Concurrency considerations](https://developers.google.com/android-publisher/concurrency-considerations): the first edit committed for an app invalidates every other
edit for it, and creating a new edit invalidates the same user's earlier active edits for that app.
If every listed track is skipped, nothing is published and the job still succeeds with a warning.
That is the right outcome when the newer release is `completed`, so Play serves it to the whole
track. The guard counts releases in every status, though: a `draft` or `halted` newer release also
causes the skip while Play keeps serving an older build, and an `inProgress` staged rollout reaches
only its rollout percentage, so the other users get neither build until the rollout is widened or
completed. Before treating a skip as a deployment, check the track's release status in Play
Console, and for `inProgress` its rollout percentage. Either way the job summary lists
the tracks published to and the ones skipped, so a skipped production track shows without reading
the log. Re-running an already published tag fails earlier, at the upload, since Play refuses a
`versionCode` it has seen (above); that failure only means the build is already there.

**`publish-play.yml`** is a manual `workflow_dispatch` escape hatch for the same publish, given a
`tag` (an existing GitHub Release) and `tracks` to target (comma-separated, default `internal,alpha`)
— useful for publishing to a different set of tracks than the constants above, or for retrying a
failed publish without cutting a new GitHub Release (which would also bump the tag, and therefore
the `versionCode`). It runs the same `publish-play.sh`, taken from the workflow's own ref rather
than from `tag`, so it also works for a tag cut before the script existed. It rebuilds the AAB from that tag rather than reusing anything already
published — a tag deterministically reproduces the same `versionCode` and signing output either
way, and `release.yml` does not attach an AAB to the GitHub Release, so there is nothing to reuse. Neither
workflow *promotes* a `versionCode` Play has already seen to a different track: both only ever
upload a freshly built AAB. The Play Developer API itself can do it — `edits.tracks.update` accepts
an already-uploaded `versionCode` in another track's release — but neither workflow implements
that, so moving an existing release between tracks is a Play Console UI action (or an API call of
your own), not something either workflow does.

**Release notes ("recent changes") come from the GitHub Release body**, reformatted to Play's
plain-text, 500-characters-per-locale limit (headings and bolded bullet titles survive; links,
descriptions, and the generated header/footer lines are dropped). Written identically to both
`whatsnew-en-US` and `whatsnew-ja-JP` — this project's release notes are English-only, and leaving
`ja-JP` absent would make Play silently keep whichever text that locale last had, which is more
misleading than a same-language duplicate. Edit a release's notes for a specific locale afterward
directly in Play Console if a translated version is ever wanted; neither workflow touches an
existing release once published.

### Publishing to the App Store

The iOS app and the Mac App Store build go to App Store review through
`.github/workflows/publish-app-store.yml`, run by hand (Actions → "Publish to the App Store" → Run
workflow) for one platform or both: each selected platform is built and submitted by a job of its
own, in parallel. `release.yml` does nothing for the App Store.

**The GitHub Release comes first.** App Store review can take a week or more, so it holds back only
that store:

1. Publish the GitHub Release `v<version>` as usual; `release.yml` ships every other platform.
2. Run the workflow with `version` set to that version. With `ref` left empty it builds the tag
   `v<version>`. The tag must already exist; without it the run stops before anything is built.
3. Once approved, the version goes live on its own with `release` set to `automatic` (the default);
   with `manual`, release it in App Store Connect.

`version` is x.y.z: App Store versions take no pre-release suffix, so a pre-release is never
submitted. Both the branch the run is started from ("Use workflow from", which supplies the workflow
and its scripts) and `ref` must be on a version branch (`v0`, …): the build runs with the signing
certificate and the App Manager key, so a run started from, or building, a feature branch or a pull
request is refused before anything is built.

While a version is waiting for review, in review, or approved but not released, App Store Connect
takes no other version for that platform, so the next one waits until that version is released. The
other platform is not held back: in a run with both selected, the held-back platform's job fails
before it builds anything and the other one carries on. GitHub Releases go ahead meanwhile; the platform catches up with the
latest one once the current version is out.

Inputs:

| Input | Meaning |
| --- | --- |
| `version` | App Store version, x.y.z — also the name of the release tag built when `ref` is empty |
| `ios` | On (default): publish the iOS / iPadOS app |
| `macos` | On (default): publish the Mac App Store build. Turn it off to publish iOS alone, and for a tag from before the Mac App Store build (such a tag is refused before anything is built). At least one of `ios` and `macos` must be on; with both on, the two run in parallel and one failing does not stop the other |
| `submit` | On (default): submit for review. Off: upload and attach the build only, and leave the submission to App Store Connect |
| `release` | `automatic` (default): App Store Connect releases the version as soon as it is approved. `manual`: it waits for a release in App Store Connect |
| `ref` | Branch, tag or commit to build; must be on a version branch. Empty (the default) builds the tag `v<version>` |

The Actions run list names each run after its inputs — the version, the platforms, `ref` when set, and
"upload only" when `submit` is off (e.g. `App Store 1.2.0: iOS, macOS`).

Run the first one with `submit` off and `release` set to `manual`: nothing but a real run exercises
the build, the upload and the App Store Connect calls, so with `submit` off a mistake stops before
review, and with `manual` an approved build still waits for a release in App Store Connect. Check the
version and its build in App Store Connect, then submit it there. Setting `ref` to `v0` makes such a
rehearsal possible before the GitHub Release exists; never submit a build made that way, since it is not
built from the release tag. Once the GitHub Release is published, run again with `ref` empty, `submit`
off and `release` still `manual` (each run sets the version's release type), check that build,
and submit it.

**What a run does** (scripts under `.github/scripts/`, taken from the workflow's own ref rather than
from `ref`):

1. A first job, which runs none of `ref`'s code, checks that `ref` is on a version branch (and,
   with `ref` empty, that the tag `v<version>` exists) and generates GitHub's release notes for that
   commit (for "What's New" below). When `macos` is selected it also checks that `ref` has the `KeryxMacAppStore`
   target, so a tag from before the Mac App Store build is refused before anything is built. The
   build job then checks out exactly that commit.
2. Checks that every secret below is set (`check-release-config.sh`), imports the certificate into a
   throwaway keychain, and writes the app and share extension profiles and the API key into the
   runner's temp directory (all removed at the end).
3. `app-store-connect.sh next-build-number` picks the build number: one more than the highest build
   App Store Connect already has for that platform, across all its versions (a workflow run number
   would restart per workflow). Not just that version's: a macOS build must have a higher build
   number than every build uploaded before it, whatever its version (iOS only requires this within a
   version, but accepts it too). It also fails at once, before the build, if the API key is
   rejected or a version is already in review or approved but not released — App Store Connect takes no other version then.
4. `package-ios-app-store.sh` archives and exports the app with manual signing (Release,
   `generic/platform=iOS`, `MARKETING_VERSION`/`CURRENT_PROJECT_VERSION` set from the inputs),
   checks the exported app with `verify-store-requirements.sh` and its signature (Team ID, Apple
   Distribution), runs `altool --validate-app`, then uploads it. For the Mac App Store build,
   `package-mac-app-store.sh` does the same with the `KeryxMacAppStore` scheme and
   `generic/platform=macOS`: the export is a `.pkg` signed with the installer certificate, so it
   checks that signature, then the app inside the package with `--mac-app-store`, and also that the
   app is sandboxed and has no temporary-exception entitlement.
5. `app-store-connect.sh submit` waits (up to 45 minutes) for App Store Connect to finish processing
   the build, then points the platform's App Store version at it: the version named `version` if it is
   editable, otherwise the one editable version renamed to `version` (App Store Connect allows one),
   otherwise a new one. Whatever build was attached before is replaced. "What's New" is filled in
   only once some version has been released — App Store Connect has no such field for an app's
   first version — from the release notes the first job generated, formatted like the Play
   release notes and written to every localization in English. With `submit` on, it then adds the
   version to a review submission and submits it.
6. Writes the version, the build number and the commit it was built from to the job summary.

Running it again for the same version is safe: each run uploads a new build number and replaces the
attached build.

**After a rejection:**

- Metadata only (description, screenshots, review notes): fix it in App Store Connect and resubmit
  there; no new build is needed.
- A code change: fix it on `v0`, publish it as the next patch release for every platform (so a tag's
  contents are the same everywhere), and run the workflow with that version; it renames the rejected
  App Store version to match. If App Store Connect left the submission in "Unresolved Issues", the run
  resubmits it when it already holds this version, and otherwise stops and asks for its items to be
  resolved or removed in App Store Connect first (such a submission takes no new items).

**One-time setup:**

1. App Store Connect → Users and Access → Integrations → App Store Connect API: create a team key
   with the **App Manager** role (submitting for review needs it; Developer is not enough) and
   download its `.p8`. Keep it apart from the notarization key, so either can be revoked alone.
2. Xcode → Settings → Accounts → Manage Certificates → + → **Apple Distribution**, then export it
   (with its private key) as `.p12`. The cloud-managed certificate Xcode's automatic signing uses
   cannot be exported.
3. developer.apple.com → Profiles: create an iOS **App Store Connect** distribution profile for
   `works.merc.keryx` with that certificate (e.g. "Keryx iOS App Store"; the scripts accept letters,
   digits, spaces, `.`, `_` and `-` in its name) and download the `.mobileprovision`. Create one for the
   share extension's App ID, `works.merc.keryx.share`, the same way. Both App IDs must have the App Group
   `group.works.merc.keryx` enabled (see the Developer ID "One-time setup" above).
4. For the Mac App Store, also create a **Mac Installer Distribution** certificate the same way and
   export it as `.p12`, and create a **Mac App Store Connect** distribution profile for
   `works.merc.keryx` with the Apple Distribution certificate (the same naming rule applies; download
   the `.provisionprofile`), and one more for `works.merc.keryx.share`. The Apple Distribution certificate and the API key are shared with iOS.
   macOS must have been added to the app in App Store Connect first; once it has, it cannot be removed
   on its own, since the app becomes a universal purchase.
5. Set the repository secrets:

| Secret | Content |
| --- | --- |
| `APPLE_DISTRIBUTION_CERT_P12` | The Apple Distribution certificate with its private key, as `.p12`, base64-encoded (`base64 -i certificate.p12`) |
| `APPLE_DISTRIBUTION_CERT_PASSWORD` | The password the `.p12` was exported with |
| `APPLE_APP_STORE_PROVISIONING_PROFILE` | The iOS App Store Connect profile, base64-encoded |
| `APPLE_MAC_APP_STORE_PROVISIONING_PROFILE` | The Mac App Store Connect profile, base64-encoded (`macos` only) |
| `APPLE_APP_STORE_PROVISIONING_PROFILE_SHARE_EXTENSION` / `APPLE_MAC_APP_STORE_PROVISIONING_PROFILE_SHARE_EXTENSION` | The same two profiles for the share extension, `works.merc.keryx.share` (the latter `macos` only). As for the Developer ID build, both App IDs carry the App Group `group.works.merc.keryx` |
| `APPLE_MAC_INSTALLER_CERT_P12` | The Mac Installer Distribution certificate with its private key, as `.p12`, base64-encoded (`macos` only) |
| `APPLE_MAC_INSTALLER_CERT_PASSWORD` | The password that `.p12` was exported with (`macos` only) |
| `APP_STORE_CONNECT_KEY` | The text of the App Manager key's `AuthKey_<id>.p8` (line breaks are restored, as for `APPLE_NOTARY_KEY`) |
| `APP_STORE_CONNECT_KEY_ID` | That key's ID |

It also reads `APPLE_TEAM_ID`, `APPLE_NOTARY_ISSUER_ID` (the issuer ID is the same for every team key,
so the notarization key's serves this one too) and the Apple build's OAuth secrets
(`DROPBOX_APP_KEY`, `ONEDRIVE_CLIENT_ID`, `GOOGLE_DRIVE_APPLE_CLIENT_ID`). Unlike the macOS release,
all three OAuth secrets are required here: a build without one hides that provider, which would
contradict the listing and the review notes.

Only the first job gets `contents: write`, which GitHub's generate-notes API needs; the job that
builds the app and holds the Apple credentials can only read.

The branch checks keep unmerged code from being built and signed by mistake; they are not
enforcement. A run started from a branch whose copy of the workflow drops them skips them too, and
repository secrets can be read by any workflow someone with write access pushes. To actually limit
who reaches the signing material, move the secrets above into a GitHub environment whose deployment
branches are limited to the version branches, and name that environment in the `publish` job's
`environment:`.

It builds with the newest release Xcode on the `xcode-27` runner, as `release.yml` does (see "Which
Xcode builds a release" under "Building the SwiftUI app"). `submit` is on by default, so a run would
submit before anyone sees the SDK: run with `submit` off, check the Xcode and iOS SDK it reports in the
run's notice or the job summary (the iPhone Duo badge needs the iOS 27.1 SDK or later), then submit that
version, with the build you checked, in App Store Connect. Do not run again with `submit` on instead: a
new run uploads a new build, which may be built with a different Xcode.

### Publishing to F-Droid

F-Droid builds the `fdroid` flavor from source itself. It then compares its build with the
developer-signed `Keryx-<version>-android-fdroid.apk` that `release.yml` attaches to the release
and, only if the two are identical apart from the signature, publishes the developer-signed one
(the recipe's `Binaries` and `AllowedAPKSigningKeys`). That keeps F-Droid installs on the same
signature as the GitHub and Play ones, so users can move between channels without reinstalling. If
a release does not match, F-Droid publishes nothing for it rather than an F-Droid-signed build.
What this repository supplies:

- `fastlane/metadata/android/{en-US,ja-JP}/` — the store listing F-Droid reads from the tagged
  commit (see [`fastlane/README.md`](../fastlane/README.md)). Keep the two locales in step.
- `distribution/fdroid/works.merc.keryx.yml` — a draft of the `fdroiddata` recipe, submitted by hand
  as a merge request ([`distribution/fdroid/README.md`](../distribution/fdroid/README.md) explains
  each field).
- `fdroid-version.json`, attached to every release by `release.yml` (see "Release (CD)" above). The
  recipe's update check reads it from the latest stable release, so F-Droid picks up new releases
  on its own — its usual `Tags` check cannot, because `versionCodeOf` computes the versionCode at
  build time. Nothing has to be done per release: the release notes are the GitHub Release body,
  which the recipe's `Changelog` field links to. The first submission has to wait for a
  stable release that carries this file, because the merge request's CI runs the update check.

What a build on F-Droid's server needs to differ from a local one:

- **JDK 25 from Debian.** The Gradle build targets a JDK 25 toolchain, which `settings.gradle.kts`
  normally lets the `foojay` resolver download; F-Droid's scanner rejects that plugin. The recipe
  installs Debian's `openjdk-25-jdk-headless` and deletes the `foojay` line with `sed` before
  building, so Gradle finds the installed JDK.
- **OAuth client identifiers passed as properties.** F-Droid does not sign up for API keys, so the
  recipe carries the public Dropbox App Key and OneDrive Client ID (`-PdropboxAppKey`,
  `-PoneDriveClientId` — PKCE public clients with no secret). Google Drive needs none: the `fdroid`
  flavor has no Google Drive.
- **No Kotlin/Native download and no Apple tasks** on Linux for `:androidApp:assembleFdroidRelease`,
  so nothing besides Maven Central, Google Maven, JitPack and the Gradle plugin portal is fetched.

What must stay true for F-Droid's build to reproduce the release APK:

- **Same inputs.** The recipe's Dropbox App Key / OneDrive Client ID have to be exactly the values
  `release.yml` builds with (the `DROPBOX_APP_KEY` / `ONEDRIVE_CLIENT_ID` secrets) — they are
  compiled into `BuildConfig`, so any other value changes the APK. Being public PKCE client
  identifiers, they can appear in the recipe as they are. If the production app registration is
  ever recreated and the identifiers change, update the GitHub secrets, the recipe draft and the
  recipe in `fdroiddata` together.
- **Nothing environment-dependent in the APK.** `androidApp/build.gradle.kts` turns off the two AGP
  outputs that would differ: `dependenciesInfo.includeInApk` (Google's dependency report in the
  signing block, which F-Droid's scanner rejects anyway) and `vcsInfo` (the git state in
  `META-INF/version-control-info.textproto`). With those off, the `fdroid` APK built on macOS was
  byte-identical, signature aside, to the one built in F-Droid's buildserver image with the recipe's
  own edits (`rm androidGms`, the `sed` lines), across different JDK distributions (Debian OpenJDK
  vs Temurin) and checkout paths. That still holds with R8 enabled: R8's output (and its mapping)
  is deterministic for the same inputs, and the R8-minified `fdroid` APK built on macOS matched the
  buildserver image's build byte for byte, with `fdroid scanner` finding no problems in it. Re-check
  after adding a Gradle plugin or anything that writes build-time data into the APK, and after an
  AGP / R8 upgrade or a change to `proguard-rules.pro`.

`fdroid scanner` finding **zero** problems — in the source and in the built APK — is what a change
to the dependency graph must preserve. Run it in F-Droid's own `buildserver` image
(`registry.gitlab.com/fdroid/fdroidserver:buildserver`) after touching `androidApp`, `:androidGms`
or the Android dependencies; `ci.yml`'s "Verify the fdroid flavor has no Google Play services (Linux)"
step catches the most likely regression on every branch push, but not a new proprietary dependency
unrelated to Play services.

## Signing & Notarization (Compose macOS build)

> This section is about the Compose macOS build, which is no longer released. The macOS release is
> the SwiftUI app, Developer ID signed and notarized by `package-macos`; see "SwiftUI macOS app"
> under "Release (CD)".

The Compose build's packaged artifacts are **ad-hoc signed** (effectively unsigned). This is fine for local development, but the following requires **Developer ID Application** signing (requires paid Apple Developer Program enrollment):

- Distribution to other Macs (getting past Gatekeeper).
- Removing Keychain access permission dialogs on macOS (a stable signing identity fixes the ACL).

> [!CAUTION]
> **Signing while still on a 0.x version needs care.** jpackage signs the `.app`, so anything that edits
> `Info.plist` *afterwards* breaks the bundle seal. The custom URI scheme is not affected — it goes through
> `macOS { infoPlist { extraKeysRawXml } }` and is therefore already in the plist jpackage signs. What remains is
> `restoreMacOsShortVersion`, which only runs when the major version is `0`. Its write-back is already followed by
> `resealMacOsBundle` (see the version-handling section above), but that re-signs **ad-hoc**, with `-` hardcoded
> because this build configures no signing identity at all. Adopting Developer ID signing therefore means passing
> that identity to `resealMacOsBundle` instead: re-signing ad-hoc over a Developer ID signature would silently
> replace it and defeat notarization. At 1.0.0 and beyond there is no write-back and no re-sign — jpackage's own
> signature is left exactly as produced.

Overview:

1. Enroll in Apple Developer Program and import a **Developer ID Application** certificate into the login keychain (must appear in `security find-identity -v -p codesigning`).
2. Add signing to `macOS {}` in `composeApp/build.gradle.kts`:

   ```kotlin
   macOS {
       signing {
           sign.set(true)
           identity.set("Developer ID Application: <Name> (<TEAMID>)")
       }
   }
   ```

   If you don't want secrets in VCS, put it in `~/.gradle/gradle.properties` as
   `compose.desktop.mac.signing.identity`.
3. For distribution notarization only, prepare an app-specific password and set `macOS { notarization { appleID/password/teamId } }`, then run `./gradlew :composeApp:notarizeDmg`. Notarization is not required for local testing.

No special entitlements are required for Keychain access (just ensure `get-task-allow` is not added; jpackage's Developer ID signing uses hardened runtime, which satisfies the requirement). See [sync-architecture.md](sync-architecture.md) "Cloud Authentication (OAuth PKCE + Offline Access) > Token Storage" for token storage details, which covers every provider, not just Dropbox.

## Notes

- Configuration cache is disabled in `gradle.properties` (the `generateBuildConfig` task is not config-cache-safe). Do not re-enable without verifying safety.
- `-Xexpect-actual-classes` is passed to suppress the Beta warning for expect/actual classes.
- `nativeDistributions.modules` includes **`jdk.security.auth`** because dbus-java's SASL EXTERNAL
  authentication resolves the uid through `com.sun.security.auth.module.UnixSystem` on every
  non-Windows host. Leave it out and the jlink image still builds, but the packaged `.deb`/`.rpm`
  dies with `NoClassDefFoundError` while `./gradlew run` (full JDK) keeps working - so **verify Linux
  packaging with `createDistributable` and by launching the produced `bin/Keryx`, not with `run`**.
  This affects the java-keyring Secret Service path too, not just the tray.
- dbus-java (MIT) is shipped on every platform but only touched at runtime on Linux (tray +
  notifications). Its version is pinned to the one java-keyring already brings in transitively:
  `de.swiesend:secret-service` still references `org.freedesktop.dbus.errors.Error`, which dbus-java 5
  moved, so upgrading would break the Linux keyring.
