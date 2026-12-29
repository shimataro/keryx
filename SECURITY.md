# Security Policy

[日本語](SECURITY.ja.md)

Keryx is a local-first, open-source RSS reader. Because it handles your feed data
and — if you opt in — cloud-storage credentials, we take security reports
seriously and appreciate the effort of anyone who helps keep Keryx safe.

The technical claims in this document — how Keryx handles your data and
credentials — can be verified directly against the source code at
<https://github.com/shimataro/keryx>; the process and disclosure commitments below
are policy, not code. See also [PRIVACY.md](PRIVACY.md) for what data the app
handles and where it goes.

## Supported Versions

Keryx is still pre-1.0 and under active development. Only the **latest released
version** receives security fixes; there are no long-term support branches, and
older releases are not patched. If you are affected by a security issue, first
update to the newest release: through the store you installed Keryx from (such as the App Store,
the Mac App Store, Google Play or F-Droid), otherwise from the
[Releases page](https://github.com/shimataro/keryx/releases). A store can offer a new release
later than the Releases page, while it is reviewed or built there.

| Version | Supported |
| --- | --- |
| Latest release | ✅ |
| Any older release | ❌ |

## Reporting a Vulnerability

**Please do not report security vulnerabilities through public GitHub issues, pull requests, or any public channel.**
Public disclosure before a fix is
available puts users at risk.

Instead, report privately through **GitHub's private vulnerability reporting**:

1. Go to the repository's [Security tab](https://github.com/shimataro/keryx/security)
2. Click **Report a vulnerability** to open a private advisory visible only to the maintainer and you.

### What to include

To help us triage and fix the issue quickly, please include as much of the
following as you can:

- A clear description of the vulnerability and its potential impact.
- The affected version, platform (Windows / macOS / Linux / Android / iOS / iPadOS), and
  configuration (e.g. whether cloud sync was enabled and with which provider).
- Step-by-step reproduction instructions, and a proof of concept if possible.
- Any relevant logs, stack traces, or screenshots.
- Suggested remediation, if you have one.

## What to Expect

- **Acknowledgement:** we aim to acknowledge your report within a few days.
- **Assessment:** we will investigate, confirm the issue, and keep you informed
  of progress.
- **Fix & disclosure:** once a fix is ready, we will release it and, with your
  consent, credit you in the advisory. We follow a **coordinated disclosure**
  model — please give us a reasonable window to release a fix before any public
  disclosure.

As this is a volunteer-maintained open-source project, timelines are best-effort.
Thank you for your patience and for reporting responsibly.

## Scope

Security issues in Keryx itself are in scope, for example:

- Mishandling or leakage of OAuth tokens or other cloud-storage credentials (including a Nextcloud
  app password).
- Flaws in the sync / merge logic that could corrupt or expose a user's data.
- Parsing vulnerabilities in feed (RSS / Atom), OPML, or HTML handling.
- Unsafe handling of feed content, URLs, or redirects.
- Any way for a malicious feed, sync file, or crafted input to compromise the
  user's device or data.

The following are **out of scope**:

- Vulnerabilities in third-party dependencies — please report those upstream to
  the respective project (see [THIRD-PARTY-LICENSES.md](THIRD-PARTY-LICENSES.md)).
  You may still let us know so we can bump the dependency.
- Vulnerabilities in Dropbox, OneDrive, Google Drive, Nextcloud server software, or the operating system's own
  credential storage (including the Android Keystore) — report those to the respective vendor.
- Issues that require a device already compromised by an attacker with local
  access or elevated privileges.
- Missing hardening that has no demonstrable security impact.

## Security Model (for reference)

Keryx is designed to minimize its attack surface:

- **No accounts and no developer-operated server.** The app itself contacts only
  the feeds you subscribe to (and their sites, for favicons), an allowlisted GitHub host for
  update checks/downloads (see below), and, if you opt in, Dropbox, OneDrive, Google Drive, or the
  Nextcloud server you name, directly.
  An article you open, and the ones before and after it that the reader loads ahead of a swipe, may
  additionally load images and other embedded content from the hosts their own HTML references, as any
  web page would — see [PRIVACY.md](PRIVACY.md#network-requests-this-app-makes).
- **Cloud credentials** (OAuth access / refresh tokens, or a Nextcloud app password, one per connected provider) are stored in the
  platform's secure credential storage: on macOS, the app's own data-protection Keychain, with no
  fallback to a file (if a token cannot be saved there, the app tells you, and the account has to be
  connected again after a restart); on Windows, Credential Manager, and on Linux, Secret Service
  (inside the Snap package, an encrypted local store keyed by a per-app master secret from your
  desktop's Secret portal), falling back to a local file only when the OS store is unavailable — on
  Linux this fallback file's permissions are restricted to your own account (`0600`); on Windows no
  such permission bit is set, and Windows' own per-user ACL inheritance on
  `%APPDATA%`/`%LOCALAPPDATA%` is what keeps other accounts out instead; on Android, an AES-256/GCM
  key held in the Android Keystore, per provider.
- **OAuth** uses the authorization-code flow with PKCE, performed directly between
  your device and the provider — no credentials pass through any developer server.
- **Nextcloud** is reached over HTTPS only, with a certificate the OS trusts: a `http://` server address is
  refused, redirects are not followed, and the app password is never sent to a server URL that is not HTTPS.
  Sign-in uses Nextcloud's Login Flow v2 on the server's own page, so the app never sees the account password.
  The app password it issues can reach the whole account (Nextcloud has no app-only folder scope); the app
  itself only uses its `Keryx` folder. Disconnecting asks the server to revoke the app password, on a
  best-effort basis: if the server cannot be reached at that moment, the app password stays valid there
  until you revoke it under the server's Settings ▸ Security ▸ Devices & sessions.
- **Local data** (subscriptions, cached articles, settings) stays on your device
  unless you explicitly enable cloud sync.
- **The macOS app from GitHub Releases is signed with a Developer ID certificate and notarized by
  Apple**, and runs in the App Sandbox with the Hardened Runtime. Its updates come from an update
  feed attached to each GitHub release (the Sparkle framework): before installing one, the app checks the archive's EdDSA
  signature against the public key built into the app, so an update is accepted only if it was
  signed with the release signing key — a compromised GitHub account alone cannot substitute one.
  The Mac App Store build also runs in the App Sandbox, but contains no updater: the App Store
  delivers its updates. The bullets below describe the in-app updater of the other builds (Windows, Linux, Android, and
  the earlier non-native macOS app, which last uses it to replace itself with the native one).
- **In-app update downloads are verified, but not authenticated to a publisher
  identity.** When Keryx offers to download and install an update in-app (see
  `docs/background-update.md`'s "In-App Update" for which platforms/install forms
  this applies to), the downloaded file is checked against the SHA-256 digest the
  GitHub Releases API itself reports for that asset before anything is installed,
  over an HTTPS connection to an allowlisted GitHub host only. This detects
  transport corruption and a tampered-in-transit download, but **it does not
  verify who published the release** — the digest is computed and served by the
  same GitHub Releases API the asset itself comes from, so if the GitHub
  account/token used to publish Keryx releases were ever compromised, a
  substituted asset and its digest would still match each other. Trust in a
  release's authenticity currently rests on GitHub account security (2FA, token
  scoping) and HTTPS/TLS to GitHub, the same as any other software distributed
  without a separate, independently-verifiable release signature. A stronger
  guarantee (e.g. a detached minisign/cosign signature published alongside each
  release, with the verifying public key embedded in the app) is a considered
  future improvement, not yet implemented.
- **In the earlier non-native macOS app, an extracted update also passes a code-signature
  self-consistency check** (`codesign --verify --strict --deep`) before it is swapped into place —
  this catches an extracted bundle whose signed contents were altered or
  corrupted after signing, independent of the digest check above. It is **not** a
  publisher-identity check: that app was signed ad-hoc, and its updater was written to accept
  ad-hoc-signed releases, so it does not require a certificate chain to verify the signer against
  (`codesign --verify -R "anchor apple generic and certificate leaf[subject.OU] = <team id>"` would
  have rejected every ad-hoc-signed release unconditionally, including legitimate ones). The
  release it installs now is the Developer ID signed, notarized native app, which then updates
  itself as described above. For the same ad-hoc-signing reason, the self-replace
  script also strips any `com.apple.quarantine` flag from the new bundle before
  relaunching it — an ad-hoc signature gives Gatekeeper nothing to clear a
  quarantine flag against, so leaving one in place could block the relaunch.
- **That macOS updater unpacks the bundle with `ditto`, not in process.** A signed bundle's
  `CodeResources` seals the symbolic links in its bundled JDK *as links*, and
  `java.util.zip` cannot tell a stored link from a regular file — so an in-process
  extraction flattens them and the check above rejects the result. Extraction
  therefore hands off to `ditto -x -k`, with `ZipExtractor.validate` run first so the
  zip-slip, entry-count and uncompressed-size limits still apply to an extraction
  `ditto` performs with no limits of its own.
  - **What `ditto` alone does *not* guard against**: a stored link's *target* cannot be pre-checked
    (the same blind spot `ZipExtractor.validate` has) — `ditto` declines to *traverse* links, which
    is a different property from declining to *create* one that points outside; it creates such a
    link and exits 0.
  - **What actually closes that gap**: the extracted tree is walked afterwards
    (`verifyExtractedTree`): every symlink is resolved **through the filesystem** and rejected
    unless it stays inside the destination, and entry count and byte total are re-checked against
    what actually landed. Resolving through the filesystem rather than textually is what makes it
    sound — a `..` that follows another symlink collapses against the link, not against what the
    link points at, so two entries would otherwise be enough to look contained while pointing
    outside.
  - **What `ditto` does still contribute**: normalizing a `..` entry **name** into the destination,
    which is the only defense against something written *outside* the destination, since a walk
    that starts there cannot see it.
  - **The code-signature check is *not* a line of defense against an escape at all**: it inspects
    the bundle directory only, so an entry written *beside* the bundle is never looked at, and it
    is a self-consistency check, so an attacker able to produce the whole archive could ad-hoc sign
    their own bundle. It detects modification *inside* the bundle, which is what it is there for.

For the complete data-handling description, see [PRIVACY.md](PRIVACY.md).
