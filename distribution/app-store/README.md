# App Store submission materials

Draft copy and answers for **App Store Connect** (iOS / iPadOS and the Mac App Store). Nothing here
is read by any build or workflow — every value is copy-pasted into App Store Connect by hand. The
structure mirrors [`../play/`](../play/README.md).

## Layout

```text
listing/
├── en-US/
│   ├── name.txt              # ≤ 30 characters
│   ├── subtitle.txt          # ≤ 30 characters
│   ├── promotional-text.txt  # ≤ 170 characters
│   ├── description.txt       # ≤ 4000 characters
│   └── keywords.txt          # ≤ 100 bytes (UTF-8), comma-separated
└── ja/
    └── (same five files)
screenshots/
└── <en-US|ja>/<iphone|iphone-duo|ipad|mac>/{1,2,3}.png   # see "Screenshots" below
```

Content derives from [`README.md`](../../README.md) and [`PRIVACY.md`](../../PRIVACY.md) (and their
`.ja.md` twins); keep `en-US` and `ja` in step with them and with each other.

Two metadata rules (App Review Guidelines 2.3.7 and 2.3.10) shape the text:

- **Describe the Apple app only.** No other platform, store or download source is named — the Play
  listing's "Android" / "Google Play services" lines are deliberately absent.
- **No third-party brand in the keywords.** Dropbox / OneDrive / Google Drive / Nextcloud appear in the
  description only to name the services a user may connect, with a non-affiliation line.

## URLs

| Field | Value |
| --- | --- |
| App Store listing | <https://apps.apple.com/app/keryx-rss-reader/id6821582850> (Japan: <https://apps.apple.com/jp/app/keryx-rss-reader/id6821582850>) |
| Support URL | <https://github.com/shimataro/keryx/issues> |
| Marketing URL | <https://keryx.merc.works/> (Japanese: <https://keryx.merc.works/ja/>) |
| Privacy Policy URL | <https://keryx.merc.works/privacy> (Japanese: <https://keryx.merc.works/ja/privacy>) |

## App record (App Store Connect ▸ Apps ▸ New App)

One record covers iOS and macOS: all platforms in a record share the bundle ID, and each platform gets its
own page of metadata ([Add a new app](https://developer.apple.com/help/app-store-connect/create-an-app-record/add-a-new-app)).
The Account Holder must have signed the latest agreement, and the person adding the app needs the Account
Holder, App Manager or Admin role.

| Field | Value | Notes (from Apple's [App information](https://developer.apple.com/help/app-store-connect/reference/app-information/app-information) reference) |
| --- | --- | --- |
| Platforms | iOS, macOS | |
| Name | `Keryx: RSS Reader` (Japanese: `Keryx: RSSリーダー`) | 2–30 characters; editable until the app is submitted for review and, after that, while the version's status allows it. `Keryx` alone was refused ("the name is already in use" — no public app has it, so it is a private or reserved record); the home-screen name stays `Keryx` (`CFBundleDisplayName`), which is a separate setting |
| Primary language | English (U.S.) | The fallback for metadata a locale doesn't provide; changeable at any time. Japanese is added as a localization |
| Bundle ID | `works.merc.keryx` | Must match the Xcode project; can't be changed after a build is uploaded |
| SKU | `keryx` | An internal tracking ID, not shown to customers; letters, numbers, hyphens, periods and underscores, not starting with a hyphen, period or underscore; **can't be changed once the app is added** |
| User access | Full Access | Every user on the team can see the app (Limited Access would restrict it to chosen users) |

## Answers to App Store Connect questions

- **App Privacy ("nutrition label"): Data Not Collected.** There is no developer server, no
  analytics and no tracking; the sync file goes to the user's own cloud account and the developer
  never receives it. Tracking: No.
- **Export compliance:** the Info.plist sets `ITSAppUsesNonExemptEncryption = NO` (only HTTPS and
  hashing), so the per-upload question is skipped.
- **Age rating:** answer for what the app can show. Keryx has no user-generated content, messaging,
  social features, ads, purchases or gambling, and **Unrestricted Web Access is "No"** — the
  reader opens only the article's own HTML and sends every page-replacing navigation to the
  external browser (see "The SwiftUI reader never navigates the page itself" in
  [`docs/app-architecture.md`](../../docs/app-architecture.md)). The content-theme questions
  (mature themes, violence, …) cover third-party feed content a user may subscribe to; answer them
  honestly for that and accept whatever rating App Store Connect computes.
- **Content rights:** the app shows third-party content (feeds the user chose); confirm the rights
  statement accordingly.
- **Category:** News (matches `LSApplicationCategoryType`). **Price:** free, no in-app purchases,
  no donation links anywhere in the app (guideline 3.1.1).
- **Sign-in required:** No.

## Review notes (paste into "App Review Information")

```text
Keryx is a local-first RSS reader. It has no accounts and no server of its own, so there is nothing
to sign in to. Everything can be reviewed without any account:

1. On first launch choose "Local only" in Setup.
2. Add a feed with the "+" button, e.g. https://www.apple.com/newsroom/rss-feed.rss
3. Select an article to read it; use the toolbar to star it or open it in the browser.

Cloud sync (Dropbox / OneDrive / Google Drive / Nextcloud) is optional and needs the reviewer's own account at
that provider. Sign-in happens in the system web authentication sheet (ASWebAuthenticationSession);
Keryx never sees the password, and tokens are kept in the Keychain. Nextcloud additionally needs an
HTTPS address of a Nextcloud server the reviewer can sign in to; signing in there issues Keryx an app
password, also kept in the Keychain.

App Transport Security: Info.plist sets NSAllowsArbitraryLoads. Feed URLs are entered by the user
and the app fetches content from servers the developer does not control; some feeds are still
served only over plain http:// and cannot be upgraded by us. An explicit http:// feed URL is honored
(a URL without a scheme is upgraded to HTTPS). Keryx's own traffic (cloud sync, sign-in) is HTTPS only.

The article reader shows the article's own HTML in a WKWebView. It is not a browser: any navigation
that would replace the page is opened in the external browser (http/https only) when the user clicked
it, or dropped otherwise.

iOS: background refresh (BGAppRefreshTask) only fetches the user's subscribed feeds; new-article
notifications are local, and the permission is requested after Setup.
macOS: the app is sandboxed. Closing the window keeps Keryx running in the menu bar so refresh and
notifications continue; "Quit" in the menu bar item or Cmd+Q quits it. There is no login item and
no auto-launch.
```

## Screenshots

Three per device class and locale, uploaded under App Store Connect's 6.9-inch iPhone, iPhone Duo and
13-inch iPad slots (smaller sizes are scaled from these; iPhone Duo has a slot of its own, which becomes
required in April 2027 for builds made with the iOS 27.1 SDK or later and earns the listing the "optimized
for iPhone Duo" badge). Taken in the iOS Simulator with the app's own data, in the same order as the
Android set (`fastlane/README.md`):

| File | iPhone 17 Pro Max (1320×2868) | iPhone Duo (outer display 1398×2034, inner display 2853×2007 landscape) | iPad Pro 13-inch (M5) (2752×2064 landscape, 2064×2752 portrait) |
| --- | --- | --- | --- |
| `1.png` | Article list | Article list, outer display (closed) | Three panes, landscape, with the picture of the day open |
| `2.png` | Reader (an English featured article) | Article list and reader, inner display (open, landscape), with an English featured article open | Three panes, landscape, with a featured article open |
| `3.png` | Feed list with folders and tags | Feed list with folders and tags, outer display (closed) | Three panes, portrait |

The iPhone Duo shots still show toolbar buttons the app no longer has (the notification
bell, for one); retake them with an Xcode that has the iPhone Duo simulator (Xcode 26.3 does not).

To retake them:

- Build the app for the simulator, create one simulator per device class, `simctl erase` it, install the
  app, and write `{"notificationEnabled":false}` to `Library/Application Support/Keryx/local_settings.json`
  in its data container (the file's presence marks Setup as done and nothing asks for notification
  permission). Set the language and region with `-AppleLanguages "(ja)" -AppleLocale ja_JP` when launching. The iPad's
  status bar shows a date, which follows the simulator's own language: set `AppleLanguages` and `AppleLocale` in its
  `.GlobalPreferences` (`simctl spawn <device> defaults write`) and restart it.
- Import an OPML with `simctl openurl <device> file://<path>.opml`. Use only feeds whose content is safe in a
  store listing and avoid commercial news sites, as for Android. The current set — en-US: NASA Image of
  the Day (`https://www.nasa.gov/feeds/iotd-feed/`; the main NASA feed also carries political news) and English
  Wikipedia (featured articles, picture of the day); ja: JAXA press releases, NAOJ news and Japanese
  Wikipedia (featured articles), plus the two English Wikipedia feeds for the reader shots, because the
  simulator's web view draws Japanese text as empty boxes (Safari does too; the app is unaffected). Put
  the feeds in folders and give them tags so the feed list shows both. Open articles by their title rather
  than by position, and check every headline and every opened article (text and picture) in the shots:
  Wikipedia's daily picks change every day and can be unsuitable (violence, third-party products).
- Freeze the status bar with `simctl status_bar <device> override --time 9:41 --batteryState charged
  --batteryLevel 100 --wifiBars 3 --cellularBars 4 --cellularMode active`, drive the app with a throwaway
  XCUITest target that calls `XCUIScreen.main.screenshot()` (not committed — add it to `project.yml` with
  `platform: auto` and `supportedDestinations: [iOS]`, then restore `project.yml`), and wait about 40 s after
  launch so the feeds and their favicons have loaded.
- Check each raw landscape iPad capture with `sips -g pixelWidth -g pixelHeight -g orientation`. So far the
  simulator has stored it in portrait pixels (2064×2752) with an EXIF orientation tag, which viewers show
  upright but App Store Connect may not; only then turn the pixels with `sips -r 270` (the next step strips
  the tag) and check the result is upright. Leave a capture already in landscape pixels as it is, and never
  rotate the files in `screenshots/` — they are already turned and stripped.
- iPhone Duo: capture each display with `simctl io <device> screenshot --display=<UUID>` (the UUIDs come from
  `simctl io <device> enumerate`: the outer display is the 1398×2034 one, the inner the 2007×2853 one); the
  result is already the accepted size, in landscape pixels for a landscape pose. Switch poses with Device Hub's
  closed / open buttons. For `2.png`, open the article on the outer display first and then open the device: the
  inner display keeps the selection and shows the list and the reader side by side. Pick the list so the
  selected row is on screen there (the `Wikipedia` folder, rather than All Feeds, where a featured article from
  a day or two ago is far down). On the outer display the feed list has room for fewer rows, so collapse a
  folder if the tags would otherwise fall off the bottom.
- Shrink every file losslessly with `optipng -o7 -strip all` before committing.

### Mac

Three per locale in `screenshots/<en-US|ja>/mac/`. App Store Connect takes 16:10 images only: 2880×1800, 2560×1600,
1440×900 or 1280×800. These are 2880×1800: the main window alone, sized to 1440×900 points on a Retina display.

| File | en-US | ja |
| --- | --- | --- |
| `1.png` | All Feeds, light, a Wikipedia picture of the day open | All Feeds, light, a NAOJ news article with its photo open |
| `2.png` | All Feeds, light, the Wikipedia featured article open | All Feeds, light, the Japanese Wikipedia featured article open |
| `3.png` | All Feeds, dark, another Wikipedia picture of the day open | All Feeds, dark, another Japanese Wikipedia featured article open |

To retake them:

- Use the same feeds and the same content checks as above. NASA's Image of the Day posts carry no picture of their own,
  so open a Wikipedia article for the shots that show one. The Mac's web view draws Japanese correctly, so the ja shots use
  Japanese articles throughout. Check the article list as well as the opened article: JAXA's and NAOJ's lists carry
  third-party brands now and then (a fashion label, a game), so pick a list that shows none.
- Build the `KeryxMacAppStore` scheme in Release, so the shots show the Mac App Store build, with
  `PRODUCT_BUNDLE_IDENTIFIER=works.merc.keryx.shots CODE_SIGNING_ALLOWED=NO`, then sign it ad hoc
  (`codesign -f -s - --deep <Keryx.app>`). The separate ID gives it preferences of its own, so your own Keryx can keep
  running. Signed this way the app is not sandboxed and can use a data directory anywhere.
- Never point it at your own data. Launch it with a scratch data directory, plus the language:
  `open -n --env "KERYX_DATA_DIR=<scratch directory>" <Keryx.app> --args -AppleLanguages "(ja)" -AppleLocale ja_JP`.
  Put two files there first: `keryx.db`, copied from the data container of a simulator that has imported the OPML (quit
  the app there first, copy `keryx.db-wal` along with it, since recent articles may be only there, and run `PRAGMA wal_checkpoint(TRUNCATE)` on the copy), and a `local_settings.json` such as
  `{"notificationEnabled":false,"themeMode":"light","lastArticleId":"<id from the articles table>"}`, which opens that
  article at launch. Use the theme setting (`"dark"`) rather than the system appearance.
- Wait about 10 s for the article's pictures and the favicons, and check that no picture is missing.
- Set the window to 1440×900 points with System Events, and capture it without its shadow with
  `screencapture -o -l <window id>` (the window id from `CGWindowListCopyWindowInfo`).
  Address the process by its PID, since your own Keryx has the same name.
- Take each shot from a fresh copy of the data, so rows read for an earlier shot don't show up dimmed. When done, delete
  the scratch directory and the `works.merc.keryx.shots` entries under `~/Library` (`Caches`, `HTTPStorages`,
  `Preferences`, `WebKit`).
- The capture keeps the window's transparent rounded corners. Flatten them before `optipng`:
  `magick in.png -background white -alpha remove -alpha off PNG24:out.png`, with `black` for the dark shot.

## Before submitting

- [ ] Publish the updated privacy policy and terms on <https://keryx.merc.works/privacy> and
  `/terms` (and the `/ja/` pages) — the repo's [`PRIVACY.md`](../../PRIVACY.md) /
  [`TERMS.md`](../../TERMS.md) now cover iOS / iPadOS and the Mac App Store build, the website copies
  live outside this repo.
- [ ] Check that <https://keryx.merc.works/> does not push other platforms' downloads in a way that
  would make the App Store listing look like it promotes them (guideline 2.3.10).
- [x] Brand names (guideline 5.2.1): checked against each company's terms on 2026-10-11. The app shows no
  provider logo or icon anywhere — Dropbox, OneDrive and Google Drive are named in text only, which all three
  allow without a license. Microsoft requires a trademark license for its Microsoft 365 app icons, OneDrive's
  included, and asks third-party marketing to put "Microsoft" before the app name on first mention
  ([Microsoft 365 Trademark Guidelines, June 2026](https://cdn-dynmedia-1.microsoft.com/is/content/microsoftcorp/microsoft/mscle/documents/presentations/FY27_Microsoft_365_trademark_guidelines.pdf)),
  so every store listing says "Microsoft OneDrive" the first time. Google asks for the full name "Google Drive"
  and a trademark attribution in the description, which both descriptions carry
  (<https://developers.google.com/drive/branding>).
- [x] Brand names, Nextcloud (guideline 5.2.1): checked against
  [Nextcloud's trademark guidelines](https://nextcloud.com/trademarks/) (last updated 2024-06-26) and
  [brand guidelines](https://nextcloud.com/brand/) on 2026-12-05. A factual, non-promotional mention of compatibility
  is allowed for non-commercial use, which a free app with no paid tier is; the name must not appear in the app's
  name (nor in paid search ads), the logo must not be used, and nothing may imply endorsement. Keryx names
  "Nextcloud" (that spelling) in text only, keeps it out of the app name and keywords, and both descriptions carry
  the non-affiliation line. No attribution wording is required; the owner is Nextcloud GmbH.
- [x] Marketing version: the same number as the GitHub release (0.26.0 for the first App Store build) — not the
  `0.1.0` left in `appleApp/project.yml`, which no release uses. Each platform's build is uploaded and submitted by the
  `publish-app-store.yml` workflow, given that number as its `version` input: it sets `MARKETING_VERSION`, picks
  an unused `CURRENT_PROJECT_VERSION`, and creates or renames the App Store Connect version to match (see
  "Publishing to the App Store" in [`docs/build.md`](../../docs/build.md)). The GitHub release is published
  first, and the workflow builds its tag. Archiving by hand in Xcode remains the fallback when the
  workflow cannot be used; then pass the same two settings yourself and set the App Store Connect version first.
- [ ] Verify the example feed in the review notes still resolves.
- [ ] If [`PRIVACY.md`](../../PRIVACY.md)'s effective date has changed since the last submission,
  re-check the App Privacy answer, the age-rating answers and the review notes above against it —
  App Store Connect keeps the old answers and will not notice the policy moved.
- [ ] Build with the Dropbox, OneDrive and Google Drive (Apple) keys set. A provider whose key is empty is hidden,
  which would contradict the listing and the review notes. The workflow refuses to run unless the
  `DROPBOX_APP_KEY`, `ONEDRIVE_CLIENT_ID` and `GOOGLE_DRIVE_APPLE_CLIENT_ID` secrets are all set; a hand-made
  archive needs `dropbox.app.key`, `onedrive.client.id` and `googledrive.apple.client.id` in `local.properties`,
  or the matching environment variables (see [`docs/build.md`](../../docs/build.md)). Either way, check in the
  TestFlight build that Settings ▸ Cloud sync offers all three. Nextcloud needs no key and is offered in every
  build.
- [ ] Screenshots: iPhone, iPhone Duo, iPad and Mac are in `screenshots/` (see above). Upload the Mac ones under the
  version's App Previews and Screenshots ▸ macOS in App Store Connect.
- [ ] Build with the Xcode version App Store Connect currently requires — Xcode 26 or later since
  2026-04-28; Apple raises it periodically, so check its "Upcoming requirements" news first. The workflow builds
  with the newest release Xcode on the `xcode-27` runner (`.github/scripts/select-xcode.sh`) and reports the Xcode
  and SDK versions in the run's notice and the job summary; check them there. The iPhone Duo badge needs the iOS
  27.1 SDK or later. The workflow validates every build with `altool --validate-app` before uploading it;
  for a hand-made archive, run **Validate App** in Organizer instead. Either must report no ITMS-90474
  (orientations) and no ITMS-91053 (privacy manifest) problems.
- [x] Mac App Store build only: no self-updater (guideline 2.4.5(vii)). The `KeryxMacAppStore` target leaves out
  Sparkle, its `SU*` Info.plist keys, the "Check for Updates…" menu item, the automatic-check toggle and the
  `mach-lookup` temporary exception; [`PRIVACY.md`](../../PRIVACY.md) notes that this build makes no update requests to GitHub.
- [x] Mac App Store build only: `springLoadingDelay` (`appleApp/Keryx/Home/FeedListDropPresentation.swift`)
  does not read the system's spring-loading preference from the global defaults domain, which the privacy
  manifest's UserDefaults reason `CA92.1` (the app's own data) does not cover; like iOS, it uses the 0.5 s
  default. Only the macOS build from GitHub Releases reads it.
- [x] Mac App Store build only: [`TERMS.md`](../../TERMS.md) / `TERMS.ja.md` cover macOS.
