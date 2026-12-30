# Development Environment Setup

[日本語](setup.ja.md)

## Prerequisites

### System Requirements

- **Supported OS**: Windows / macOS / Linux. Since the app runs on the JVM, any environment that
  can run JDK 25 or later can develop it.
- **If Android work is involved** (building `androidApp`, or verifying behavior on a device/
  emulator), follow Android Studio's official system requirements as a practical baseline
  (64-bit OS, 8GB+ RAM, 8GB+ free disk space as a rough guide — allow more headroom when also
  running an emulator). See
  [Android Studio's system requirements](https://developer.android.com/studio/install) for
  current, authoritative numbers.
- **Desktop-target-only work** needs only an environment that can run the JDK and the Gradle
  Wrapper — no extra headroom for the Android SDK or an emulator.
- **Work on the shared code's Apple targets** (the `KeryxShared` XCFramework the native Apple app
  links, and its macOS/iOS-simulator tests) needs a Mac on Apple Silicon with **Xcode** installed.
  Elsewhere Gradle simply skips those targets.

### Recommended IDE

- **[Android Studio](https://developer.android.com/studio)**: fully supports Android development as an
  IntelliJ-based IDE, and can also **run the Compose Multiplatform desktop target directly from a
  Run Configuration**. It covers both desktop and Android in one free IDE, making it the top
  choice for this project. Its bundled SDK Manager can also install the Android SDK described
  below.
- **[IntelliJ IDEA Community Edition](https://www.jetbrains.com/idea/download/)**: opens, builds, and runs this
  Gradle-based Kotlin Multiplatform project fine, and is sufficient for desktop-target work.
  JetBrains'
  [Kotlin Multiplatform plugin](https://plugins.jetbrains.com/plugin/14936-kotlin-multiplatform)
  is installable on Community Edition too, but it is mainly aimed at iOS preview/run/debug
  support — not needed here, since the iOS app is the SwiftUI app in `appleApp/`, built with Xcode
  (see [external-spec.md](external-spec.md) §2). Android-specific tooling (deploying to a
  device/emulator, layout preview, etc.) is weaker than in Android Studio, so prefer Android
  Studio when the work is mainly on the Android side.
- **[Visual Studio Code](https://code.visualstudio.com/)**: JetBrains' official "Kotlin by JetBrains"
  extension is not recommended for this project's development. Check the extension's current Kotlin
  Multiplatform support before relying on it.

### Software Required to Build

Split into what every target needs in common, and what's specific to the Android target.

#### Common

| Software | Purpose | How to install |
| --- | --- | --- |
| **JDK 25 or later** (`JAVA_HOME`) | The JVM that launches `./gradlew` | macOS: `brew install temurin@25`. Windows: `winget install EclipseAdoptium.Temurin.25.JDK`, or the [official installer](https://adoptium.net/installation/). Linux: your distro's package (e.g. `sudo apt install temurin-25-jdk` via Adoptium's apt repository) or [SDKMAN!](https://sdkman.io/) (`sdk install java 25-tem`), etc. |
| **Git** | Cloning the repository | Whatever your OS provides ([git-scm.com](https://git-scm.com/downloads), Xcode Command Line Tools on macOS, your distro's package, etc.) |
| Gradle | Running the build | Uses the bundled Wrapper (`./gradlew`, Gradle 9.7.1) — **no separate install needed** |

#### For the Android Target

- **Android SDK Platform 37** (`compileSdk` / `targetSdk`) and build-tools. Install via Android
  Studio's SDK Manager (recommended — it resolves the current package name for you), or the
  standalone command-line tools ([`cmdline-tools`](https://developer.android.com/tools/sdkmanager)).
  Since API level 37, Google publishes the platform per minor revision (`platforms;android-37.0`,
  `.1`, …) rather than a flat `platforms;android-37` — that literal package id no longer exists, so
  `sdkmanager platforms;android-37` fails with "Failed to find package". Run `sdkmanager --list |
  grep android-37` to find the current id, or just let AGP's own SDK auto-download resolve it on
  the first build. `build-tools;36.0.0` is unaffected and installs directly
  (`sdkmanager "build-tools;36.0.0"` — the version AGP 9.4.0 selects by default when none is
  specified).
- Setup: point `local.properties`' `sdk.dir` at the SDK location (AGP reads this key itself; it
  doesn't go through this project's own `-P`/env-var/`local.properties` resolution chain used for
  the OAuth keys below), or set the `ANDROID_HOME` environment variable instead — the commands
  below assume one of the two is already set. A target-scoped task like
  `:composeApp:compileKotlinDesktop` or `:composeApp:desktopTest` works fine without it, but the
  root `./gradlew build` aggregates every subproject including `:androidApp`, so it fails
  immediately at configuration time without a resolvable SDK — see Common Issues below.
- **SDK license agreement**: the standalone `cmdline-tools` route requires accepting the SDK
  licenses once before any package can be downloaded (Android Studio's SDK Manager already
  presents this as part of its own UI, so this step only matters on the `cmdline-tools`-only
  path — CI, a headless machine, or a manual install):

  ```bash
  "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --licenses
  ```

- **Emulator (AVD) setup**: only needed if you don't have a physical device — see "Software
  Required to Run the App" below for why an emulator should use a **Google Play** system image
  specifically. Install the `platform-tools` and `emulator` packages first — `adb` and the
  `emulator` binary (used by [testing.md](testing.md)'s device-test commands) come from these, not
  from `cmdline-tools`. The system image ID changes as Google ships new revisions, so list what's
  currently available rather than hardcoding one. Commands below use the same explicit
  `cmdline-tools` path as the license-acceptance command above, since it may not be on `PATH`:

  ```bash
  "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "platform-tools" "emulator"
  "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --list | grep google_apis_playstore
  "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "system-images;android-<N>;google_apis_playstore;<ABI>"
  "$ANDROID_HOME/cmdline-tools/latest/bin/avdmanager" create avd -n keryx -k "system-images;android-<N>;google_apis_playstore;<ABI>"
  ```

  For `<N>`, use API 29 to match what the CI instrumented-test job runs against, or any value in the
  `minSdk = 26`..`compileSdk`/`targetSdk = 37` range above. `<ABI>` should match your host CPU's own
  architecture for hardware-accelerated emulation — `x86_64` on an x86_64 host, `arm64-v8a` on an
  ARM64 host (e.g. an Apple Silicon Mac, or ARM64 Windows/Linux) — see the
  [emulator acceleration guide](https://developer.android.com/studio/run/emulator-acceleration).
  See the [official AVD guide](https://developer.android.com/studio/run/managing-avds) for details
  beyond this project's own constraints.
- **Android release signing keystore (optional)**: **Without a keystore, the root `./gradlew build`
  still succeeds**, but `:androidApp`'s release APK comes out **unsigned** (with a build warning) —
  it cannot be installed on a device or uploaded to Google Play. Set this up only if you actually
  want to install or distribute a release build; a throwaway keystore made with the JDK's own
  `keytool` is enough for local testing.

  Gradle's default `build` lifecycle includes `:androidApp`'s `assembleRelease` (the App Bundle is
  not part of it — `:androidApp:bundlePlayRelease` has to be invoked explicitly, as `release.yml`
  does). `androidApp/build.gradle.kts` is deliberately built to **not** fall back to debug signing
  when signing credentials are missing, since a debug-signed release artifact is installable and
  looks legitimate — the dangerous case a silent fallback would create.

  ```bash
  keytool -genkeypair -v -keystore "$PWD/keryx-dev.keystore" \
    -alias keryx-dev -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Dev, OU=Dev, O=Dev, L=Dev, S=Dev, C=US" \
    -storepass changeit -keypass changeit
  ```

  Set the generated file's **absolute path** in `local.properties` as
  `android.release.keystore.path` / `android.release.keystore.password` /
  `android.release.key.alias` / `android.release.key.password` (a relative path is resolved
  against the `androidApp` module directory, not the repo root). All four are required together —
  setting only some of them is always a configuration mistake and fails the build immediately,
  rather than silently building unsigned or with only part of the signing identity. `.gitignore`
  already excludes `*.keystore` / `*.jks`, so it's safe to keep the file at the repo root — it
  won't get committed by accident. See [build.md](build.md) for how to issue a production keystore
  for Google Play distribution. A separate, optional `android.upload.keystore.*` (plus
  `.key.alias`/`.key.password`) signs the `playRelease` variant submitted to Google Play with a
  dedicated upload key — leaving it unset simply signs `playRelease` with the same keystore as
  everything else, so the four keys above are enough to build and install everything locally; see
  build.md's "Publishing to Google Play" for why the two keys exist in the first place.
- **A connected Android device or running emulator**: only needed to run one of the three Android
  instrumented suites — `:shared`'s, `:composeApp`'s (not run on CI) and `:androidApp`'s; see
  "Execution" in [testing.md](testing.md) for what each covers. Building, `./gradlew build`, and every other
  test task work without one. Running the emulator at a usable speed on Linux needs **KVM**
  (hardware acceleration) — see the
  [official guide](https://developer.android.com/studio/run/emulator-acceleration) for setup.
  An AVD should use a **Google Play** system image rather than a plain "Google APIs" one, since
  Dropbox/OneDrive linking needs a real browser to complete and "Google APIs" images don't ship
  one (a real browser APK installed onto an existing AVD works too) — see Common Issues'
  "Dropbox/OneDrive linking opens a page but taps don't respond" below.
- **The NDK is not needed** (the project builds no native code of its own — don't install it by
  mistake).

#### For the Apple (macOS / iOS) Target

Building `:shared`'s Apple targets and the SwiftUI app (`appleApp/`) needs a Mac on Apple Silicon.

- **Xcode 26 or later**, installed from the App Store or [developer.apple.com](https://developer.apple.com/xcode/)
  (the app icon needs Xcode 26 to build). Releases build with the newest release Xcode on CI's `xcode-27`
  runner, picked by `.github/scripts/select-xcode.sh`; a CI job on macOS 15 keeps the code building with Xcode 26
  too. See "CI" in [build.md](build.md).
- **XcodeGen** (`brew install xcodegen`) — generates `appleApp/Keryx.xcodeproj` from
  `appleApp/project.yml`, which is the file actually kept in Git; the generated `.xcodeproj` is not.
- **An Apple ID with a team** (even a free "Personal Team") to build a *runnable* `appleApp/`
  locally — its sandbox entitlements cannot be ad-hoc signed at all (see
  [build.md](build.md)'s "Signing" under "Building the SwiftUI app"). Not needed to build/test
  `:shared`'s own Apple targets (`:shared:macosArm64Test`, `:shared:iosSimulatorArm64Test`,
  `:shared:assembleKeryxSharedReleaseXCFramework`), which carry no entitlements — only needed once
  you actually run `xcodegen generate`/`xcodebuild` against `appleApp/` and want more than a
  compile-and-link check.

#### Linux-Specific

- **Xvfb**: required to get `./gradlew build` through on a headless machine (an SSH session, a
  container, CI, etc.), since `runDesktopComposeUiTest` renders through real Skia/AWT and needs a
  display. Example: `sudo apt-get install -y xvfb`, then `xvfb-run -a --server-args="-screen 0
  1920x1080x24" ./gradlew build`.
- **`libegl1`**: Skia's own native library (`libskiko-*.so`) links against `libEGL.so.1` directly,
  separately from the display Xvfb provides. Its other native dependencies (`libGL.so.1` /
  `libX11.so.6` / `libfontconfig.so.1`) are typically already present on a Linux desktop or a
  full CI runner image, but `libEGL.so.1` is easy to miss, and its absence surfaces as
  `UnsatisfiedLinkError: ... libEGL.so.1: cannot open shared object file` deep inside
  `org.jetbrains.skiko.LibraryLoader` rather than as a missing-package error up front. Most
  x86_64 desktops and the `ubuntu-latest` GitHub runner image already have it; a minimal Ubuntu
  arm64 environment (a bare container, or the `ubuntu-24.04-arm` GitHub runner) does not, and
  needs it installed explicitly (`sudo apt-get install -y libegl1`).

### Software Required to Run the App

Runtime dependencies that aren't needed to build, but are needed to actually **launch** the
packaged app (or `:composeApp:run`).

- **Linux: WebKitGTK** (`libwebkit2gtk-4.1-0` on Debian/Ubuntu; `webkit2gtk4.1` on Fedora): used
  by the article reader's native WebView (see [app-architecture.md](app-architecture.md)). Not
  needed to build or test — `ArticleDetailPaneTest` substitutes a stub for the real WebView, so
  building and testing succeed without this dependency.
- **Windows: the WebView2 runtime**: already bundled via Microsoft Edge on Windows 11 and updated
  Windows 10. Only install the
  [Evergreen runtime](https://developer.microsoft.com/microsoft-edge/webview2/) separately if
  it's missing.
- **Linux: a D-Bus session bus** (optional): used by the tray (StatusNotifierItem) and desktop
  notifications. Not required — an environment without one falls back to the AWT-based tray
  automatically.
- **macOS**: no additional software needed (the WebView uses the OS's own WebKit).
- **Android**: a physical device (with Developer Options/USB debugging enabled) or a running
  emulator, plus `adb` (`platform-tools`) to install and launch the app. No extra WebView runtime
  to install — the article reader uses the OS's own bundled WebView. Android 13+'s notification
  permission (`POST_NOTIFICATIONS`) is requested by the app itself at runtime, not something to
  set up in advance — see [background-update.md](background-update.md).

### Software Required for Packaging

`:composeApp:run` needs the JDK plus the applicable platform runtime from "Software Required to
Run the App" above (aside from Xvfb on a headless Linux machine); the root `./gradlew build`
additionally needs the Android SDK, per above. The native packaging tasks
(`createDistributable`, `packageDmg`, `packageMsi`, `packageDeb`, `packageRpm` — see
[build.md](build.md)) additionally require the following, per OS:

- **Linux**
  - `fakeroot` — required for `packageDeb` (jpackage shells out to it to build the `.deb`)
  - `rpm` (provides `rpmbuild`) — required for `packageRpm`
- **macOS**
  - Xcode Command Line Tools (`xcode-select --install`), for `SetFile` — required for
    `packageDmg` (sets the DMG volume icon; `hdiutil` itself ships with the OS)
- **Windows**
  - WiX Toolset v3, v4, or v5, on `PATH` — required for `packageMsi` (jpackage's Windows
    installer step). GitHub-hosted `windows-latest` runners ship a compatible WiX Toolset
    version preinstalled (check the current one against `actions/runner-images`' Windows
    image README, since the bundled version can change with the runner image), so both
    `ci.yml` and `release.yml` build it with no separate install step — see
    [build.md](build.md).

`fakeroot`/`rpm` are not installed by default on `ubuntu-latest`; both `ci.yml` and `release.yml`
install them via `apt-get` right before packaging. Xcode Command Line
Tools and WiX Toolset already come preinstalled on the `macos-latest` and `windows-latest` runner
images respectively — a local dev machine still needs whichever of these three it's missing set up
manually.

**Android (APK/AAB)** needs none of the above — no jpackage-equivalent native tool. The only extra
requirement is a release signing keystore if you want a distributable (installable, non-`debug`)
build; see "Android release signing keystore" above. Unlike the native desktop packages, which can
only be built on the OS they target (no cross-compilation), an APK/AAB can be built on any OS —
see [build.md](build.md) for the commands.

## First-time Setup

```bash
git clone <repo>
cd keryx
cp local.properties.example local.properties   # Then add sdk.dir (see Prerequisites); the OAuth keys are optional

# Android release signing keystore (OPTIONAL — ./gradlew build succeeds without this too,
# producing an unsigned :androidApp release APK; see Prerequisites' "Software Required to Build".
# Only needed if you want to install or distribute a release build.)
keytool -genkeypair -v -keystore "$PWD/keryx-dev.keystore" \
  -alias keryx-dev -keyalg RSA -keysize 2048 -validity 10000 \
  -dname "CN=Dev, OU=Dev, O=Dev, L=Dev, S=Dev, C=US" \
  -storepass changeit -keypass changeit
# Add android.release.keystore.path (absolute path) / android.release.keystore.password /
# android.release.key.alias / android.release.key.password to local.properties

./gradlew build

# Android: with a device connected (or an emulator already running, see Prerequisites above).
# Per-variant task, not installDebug: :androidApp has github/play/fdroid product flavors and only
# githubDebug is enabled (see build.md).
./gradlew :androidApp:installGithubDebug
```

If `build` passes, code generation for SQLDelight / Compose Resources / BuildConfig, compilation,
and every test task `build` runs are all verified — for both the desktop and Android targets,
since `build` now also compiles and assembles `:androidApp`. This does not include the
separately-executed `androidDeviceTest` instrumented suite, which needs a real device/emulator
(see Prerequisites above).

For desktop-only work, a target-scoped task like `./gradlew :shared:desktopTest :composeApp:desktopTest` avoids
needing the Android SDK.

## Data Directory

The app's local data (`keryx.db`, `local_settings.json`) is created in the OS-standard location.

| OS | Path |
| --- | --- |
| macOS | `~/Library/Application Support/Keryx` |
| Windows | `%APPDATA%\Keryx` |
| Linux | `$XDG_DATA_HOME/Keryx` (default `~/.local/share/Keryx`) |

To reset data during development, quit the app, then delete `keryx.db` and `local_settings.json` in this directory.

## Common Issues

### `SDK location not found` (at Gradle configuration time)

`composeApp` itself configures an Android library target (`com.android.kotlin.multiplatform.library`),
so any task that touches its `build` lifecycle — the root `./gradlew build`, or even
`:composeApp:build` alone, not only a task under `:androidApp` — needs the Android SDK.

Set `sdk.dir` in `local.properties` (see Prerequisites above) or the `ANDROID_HOME` environment
variable. Desktop-only work can avoid this by scoping to a specific desktop task instead, e.g.
`:composeApp:compileKotlinDesktop` or `:composeApp:desktopTest`, neither of which resolves the
Android SDK.

### The Android release build comes out unsigned

Gradle's default `build` lifecycle includes `:androidApp`'s `assembleRelease`, so it produces the
release APK (the App Bundle does not come out of it — `:androidApp:bundlePlayRelease` has to be invoked
explicitly). Without an Android release signing keystore configured,
`androidApp/build.gradle.kts` prints a build warning and produces an **unsigned** release APK per
flavor (`androidApp/build/outputs/apk/github/release/androidApp-github-release-unsigned.apk` and
the `play` / `fdroid` equivalents) — `./gradlew build` still succeeds, since this only affects
distributability, not desktop work. The unsigned APK cannot be installed on a device or uploaded
to Google Play.

Generate a development keystore per Prerequisites' "Software Required to Build" and set the four
`local.properties` values (`android.release.keystore.path` / `android.release.keystore.password` /
`android.release.key.alias` / `android.release.key.password`) to get a real (installable) release
build. **Setting only some of the four is always a configuration mistake** — the build fails
immediately, naming which values are missing, rather than silently going unsigned or using a
half-formed signing identity.

### (Android) The install fails with `INSTALL_FAILED_UPDATE_INCOMPATIBLE` or `INSTALL_FAILED_VERSION_DOWNGRADE`

Both mean the APK already on the device cannot be replaced by the one being installed, and both are
fixed by removing the installed one first (this **wipes that app's data** — `keryx.db`,
`local_settings.json`, the stored cloud token):

```bash
./gradlew :androidApp:uninstallGithubDebug
./gradlew :androidApp:installGithubDebug
```

`INSTALL_FAILED_UPDATE_INCOMPATIBLE` (`... signatures do not match ...`) is the one that genuinely
needs the uninstall: a release build is signed with the release keystore and a debug build with the
local debug one, so **neither can ever overwrite the other** — including a release APK downloaded
from GitHub Releases and sideloaded to exercise the in-app update flow (see
[testing.md](testing.md)'s in-app-update manual QA). Both carry the same `applicationId`
(`works.merc.keryx`), which is why `uninstallGithubDebug` removes whichever of them is installed.
Use separate devices/AVDs if you need a sideloaded release build and a debug build at the same
time; a debug-only `applicationIdSuffix` is deliberately not used, since a second
`keryx://oauth2/callback` and `.opml` handler would make the OAuth redirect and the file
association ambiguous.

`INSTALL_FAILED_VERSION_DOWNGRADE` means the device already has a higher `versionCode` installed than
the one being pushed. Debug variants pin a fixed `versionCode` (see [build.md](build.md)'s
"Android (APK / AAB)"), so this error on a debug install means a non-debug APK — built with a higher
`versionCode` — is the one currently on the device.

### A `keryx.db` from a development build older than v0.30.0 is not migrated

This applies only to a database or sync data from a development build made before v0.30.0; if you have
only used released versions, there is nothing to do. A `keryx.db` from such a build that already reached
`user_version` 3 before `2.sqm` took its released form is not migrated: the v2→v3 upgrade, including
the tag/folder re-key, runs only when crossing version 2. Delete the local `keryx.db` (under the data
directory, see "Data Directory"), reset or disconnect the cloud sync data if one was connected, and let
the app recreate the database.

### `UnsupportedClassVersionError` (at runtime)

The JVM that launched `./gradlew` is older than 25. Set `JAVA_HOME` to JDK 25+.

### Toolchain download blocked

Add `-Dorg.gradle.java.installations.auto-download=true`.

### (Linux) `./gradlew build` hangs or fails in Compose UI tests on a headless machine

`runDesktopComposeUiTest` renders through real Skia/AWT and needs a display (see Prerequisites'
"Software Required to Build" too).

CI runs under a virtual X server (`sudo apt-get install -y xvfb`, then `xvfb-run -a
--server-args="-screen 0 1920x1080x24" ./gradlew build`); do the same locally if there's no
display server (SSH session, container, etc.).

### Dropbox integration not showing

`DROPBOX_APP_KEY` is not set (hidden by design as a feature). See [build.md](build.md).

### (Android emulator) Dropbox/OneDrive linking opens a page but taps don't respond

The AVD has no real browser installed, so the implicit `ACTION_VIEW` intent resolves to **WebView
Browser Tester** (a WebView diagnostics app, not a functional browser) instead of Chrome — it
renders the OAuth page but doesn't handle interaction correctly.

Recreate the AVD with a **Google Play** system image (not "Google APIs" only — that omits Play
Store and therefore Chrome), or install a real browser APK on the existing AVD.

### Testing Nextcloud locally

Nextcloud needs no API key and no redirect, so `./gradlew :composeApp:run` can complete its sign-in
(the app learns of it by polling the server). The server must be reached over **HTTPS with a
certificate the OS trusts**: a plain `http://` address is refused, and so is a self-signed
certificate. To test against the official `nextcloud` Docker image, put it behind a TLS proxy with
a certificate from a local CA the OS (and, for a device or emulator, the device) trusts — e.g. one
made with `mkcert`, after `mkcert -install`. On Android, the app (targetSdk 37, no Network Security
Config) trusts only the **system** CA store, not CAs the user added in Settings, so installing the
`mkcert` root as a user certificate on the device is not enough: install it as a system CA on the
device or emulator (e.g. a rooted emulator image). Use a test server only, never a real account's.

### `./gradlew :composeApp:run` does not complete Dropbox / OneDrive linking (all desktop OSes)

Their redirect URI uses the custom scheme `keryx://`, which never reaches the `gradlew run`
instance. While the app waits for the redirect, the provider row shows an **Abort** button with a
spinner. Pressing it asks for confirmation; confirming ends the wait and returns the row to
Connect. If nothing is pressed, the wait times out after 3 minutes (`OAUTH_CONNECT_TIMEOUT_MS`):
the row returns to Connect and shows "Authentication failed", and the log gets `OAuth
authorization timed out … callback never received`. The reason differs per OS:

- **macOS**: LaunchServices routes `keryx://` to the **packaged `Keryx.app`** (via
  `CFBundleURLTypes` in Info.plist), which the `gradlew run` instance is not.
- **Windows / Linux**: the scheme is registered at startup, but only when running from a packaged
  launcher — pointing the OS at the JDK's own `java` binary would leave a broken handler behind
  after the Gradle run ends.

**To test or perform linking, build the app with `./gradlew :composeApp:createDistributable` and
launch it** (under `composeApp/build/compose/binaries/main/app/`; terminate the gradle instance
first). Saved tokens are stored in the keychain or
`.dropbox_tokens.json` in the data directory. Google Drive uses loopback reception and links fine
under `gradlew run`.

### (Linux) The browser reports an unknown protocol for `keryx://`

The scheme is not registered with the desktop environment. A packaged build registers it on first
launch, writing `$XDG_DATA_HOME/applications/keryx-url-handler.desktop` (default
`~/.local/share/applications/keryx-url-handler.desktop`) and an association in
`$XDG_CONFIG_HOME/mimeapps.list` (default `~/.config/mimeapps.list`).

Verification steps:

1. Run `xdg-mime query default x-scheme-handler/keryx` and confirm it returns
   `keryx-url-handler.desktop`.
2. While Keryx is running, run `xdg-open 'keryx://oauth2/callback?code=test&state=test'` — the
   window should come to the front if it's working end to end.

Note that these two files live in the user's home and are **not removed when the deb/rpm package
is uninstalled**, and there is no uninstall hook to clean them up. This is not harmless: the
surviving `[Default Applications]` entry in `mimeapps.list` keeps pointing `keryx://` at a
launcher path that no longer exists, so `xdg-open` (or a browser resolving the scheme) can fail
until the two are removed manually.

Removal must be done manually: delete `keryx-url-handler.desktop` from the applications
directory, and drop the `x-scheme-handler/keryx` line(s) from `mimeapps.list`.
