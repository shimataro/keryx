---
paths:
  - "**/PlatformModule.desktop.kt"    # where each provider's OAuthConnectFlow transport is wired
  - "**/PlatformModule.android.kt"    # same wiring on Android (Dropbox/OneDrive only)
  - "**/ApplePlatformModule.kt"       # same wiring on Apple (macOS/iOS)
  - "**/CloudPlatformModule.kt"       # the cloud-provider wiring the platform modules share
  - "**/OAuthRedirectTransport*.kt"   # CustomUri (keryx://) vs Loopback (127.0.0.1) transports
  - "**/OAuthConnectFlow*.kt"         # the shared, provider-agnostic PKCE orchestrator
  - "**/AuthorizationLauncher.kt"     # who opens the authorize URL (browser / Apple's web auth session)
  - "**/LoginPageLauncher.kt"         # Nextcloud's login page (not OAuth)
  - "**/KeryxSdk.kt"                  # openAuthorization / handleOAuthRedirect for the SwiftUI app
  - "**/CloudStorageAvailability*.kt" # CloudStorageType enum + per-provider availability
  - "**/AndroidOAuthCallback.kt"      # Android's keryx:// redirect dispatch into the callback flow
---

# Design policy: OAuth redirect transport — prefer the custom URI scheme

When adding (or reconsidering) the OAuth redirect transport for a cloud sync provider, and
**both the loopback (`http://localhost`) and the custom URI scheme (`keryx://`) are viable**,
**prefer the custom URI scheme** — wire `CustomUriRedirectTransport(callbackFlow)` rather than
`LoopbackRedirectTransport(...)` in the provider's `OAuthConnectFlow`.

Fall back to `LoopbackRedirectTransport` **only** when the provider's OAuth rejects custom
schemes (e.g. Google's "Desktop app" clients accept only `http://127.0.0.1` loopback).

## Why

- Reuses the shared `keryx://oauth2/callback` scheme, which is already registered on all three
  desktop platforms and routed by `main.kt`; concurrent flows are disambiguated by `state`, so
  **no new plist / registry / desktop-entry registration is needed**.
- Consistent with the Dropbox provider; avoids spinning up a loopback HTTP server.

How the scheme gets registered differs per platform: macOS declares it in Info.plist
(`CFBundleURLTypes`) at packaging time, while Windows and Linux register it at startup from
`registerFileAssociations()` — the registry on Windows, a user-level `.desktop` entry plus a
`mimeapps.list` association on Linux (`LinuxUriSchemeRegistrar`).

## Accepted tradeoff

A custom-URI provider cannot be linked from `./gradlew :composeApp:run` on **any** desktop OS —
use `./gradlew :composeApp:createDistributable` and launch the packaged app to verify. On macOS
LaunchServices routes `keryx://` to the packaged `Keryx.app`; on Windows and Linux the runtime
registration deliberately no-ops unless the process is a packaged launcher, since registering the
JDK's own `java` binary as the handler would outlive the Gradle run. This is the same known
constraint already documented for Dropbox and is accepted.

## Current wiring (as of the Android Dropbox/OneDrive addition)

- Dropbox — custom URI (`CustomUriRedirectTransport`) on both desktop and Android.
- OneDrive — custom URI (`CustomUriRedirectTransport`) on both desktop and Android; Microsoft
  Identity platform supports custom schemes.
- Google Drive — loopback (`LoopbackRedirectTransport`) on desktop only; Google's Desktop-app
  client requires it. **On Android it uses no `OAuthRedirectTransport` at all**: Google's own OAuth
  policy deprecates both the custom-URI-scheme and loopback redirects for its Android/Chrome-app
  client type (a Google-specific policy decision, not a general Android restriction —
  Dropbox/OneDrive's custom-URI redirects work identically on Android), so there is no redirect to
  capture. Android bypasses `OAuthConnectFlow` entirely and uses Play services'
  `AuthorizationClient` (`data/cloud/PlayServicesGoogleDriveAuth.kt`), which hands the app an access
  token directly. **This rule does not apply to it** — there is no transport choice to make. See
  `docs/sync-architecture.md`'s "Google Drive on Android".
- **Nextcloud** is not OAuth at all, so **this rule does not apply to it**: it signs in with Login
  Flow v2 (the browser shows the server's own login page, and the app polls the server until an app
  password is granted). There is no redirect to capture and no `OAuthRedirectTransport`; the login
  page is opened and closed through `domain/LoginPageLauncher` instead. See
  `docs/sync-architecture.md`'s "Nextcloud (Login Flow v2)".
- Android registers the shared `keryx://oauth2/callback` scheme declaratively via an
  `AndroidManifest.xml` `intent-filter` on `MainActivity` (no runtime registration step, unlike
  Windows/Linux), and forwards the redirect through `dispatchOAuthCallbackIfPresent` into the same
  `MutableSharedFlow<OAuthCallbackParams>` shape desktop uses — see `AndroidOAuthCallback.kt`
  and `di/PlatformModule.android.kt`.
- **Apple (macOS/iOS)** uses the same custom-URI transports as desktop (Dropbox/OneDrive on
  `keryx://`, Google Drive on its own reversed-client-id scheme), but never registers `keryx://` in
  Info.plist and never opens a browser directly. `OAuthConnectFlow` opens the authorize URL through
  an injected `domain/AuthorizationLauncher` (default: `DefaultAuthorizationLauncher`, which calls
  `BrowserOpener.open` — desktop and Android's behavior, unchanged). `KeryxSdk.start`'s
  `openAuthorization` closure lets Swift supply its own launcher instead, which hands the URL to an
  `ASWebAuthenticationSession` and returns the callback URL to `handleOAuthRedirect` directly —
  there is no OS-level URI scheme to register or route. `domain/schemeOf` derives the session's
  required `callbackURLScheme` from the connect flow's own redirect URI, so it never needs a second,
  hardcoded copy of each provider's scheme.
