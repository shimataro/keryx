# Keryx External Spec

[日本語](external-spec.ja.md)

External specification.

## 1. Product Overview

A lightweight, simple RSS reader that provides the same feed subscription experience across multiple devices.

- Simple, stylish, high-speed UI/UX
- Local-first (no account required, data stays on the device)
- Cross-device sync via cloud storage (Dropbox / OneDrive / Google Drive) or the user's own Nextcloud server

## 2. Supported Platforms

| Platform | Support |
| --- | --- |
| Windows / Linux | ✅ Compose Multiplatform (current) |
| Android | ✅ Compose Multiplatform (current; cloud sync supports Dropbox / OneDrive / Nextcloud, plus Google Drive where Google Play services works — see §4; the F-Droid build has no Google Drive and no in-app update — see §4 and §7) |
| iOS / iPadOS | ✅ Native SwiftUI app (current; iOS / iPadOS 17 or later, distributed through the App Store), sharing its logic via `:shared`; see "Apple Native Apps (SwiftUI)" in [app-architecture.md](app-architecture.md) |
| macOS | ✅ Native SwiftUI app (current; Apple Silicon, macOS 14 or later, distributed through the Mac App Store and as a Developer ID build on GitHub Releases), sharing its logic via `:shared`. It replaced the Compose macOS build, now kept for internal verification only; see "Apple Native Apps (SwiftUI)" in [app-architecture.md](app-architecture.md) |

## 3. Supported Formats

RSS 2.0 / Atom 1.0 (RSS 1.0/RDF parsed loosely). JSON Feed will come after α.

## 4. Sync Method

- No account registration in Keryx. The user's own cloud storage (Dropbox / OneDrive / Google Drive,
  or a Nextcloud server the user runs or has an account on) is used as the sync bus. Only one active connection is allowed at a time; the user selects and
  switches providers (no simultaneous connections).
- **OneDrive supports personal Microsoft accounts only** — work/school accounts cannot be connected.
  See "Cloud Authentication" in [sync-architecture.md](sync-architecture.md).
- **Google Drive on Android** is offered only where Google Play services is installed, enabled and
  up to date; elsewhere, and in the F-Droid build, it is not offered. The same account and sync file are
  shared with desktop. See "Google Drive on Android" in [sync-architecture.md](sync-architecture.md).
- **Nextcloud** is reached at a server address the user enters, over **HTTPS only** (a `http://`
  address is refused) with a certificate the operating system trusts. The address is checked before
  sign-in; the user then signs in on the server's own page in the browser (two-factor authentication and
  single sign-on included), which issues Keryx an app
  password. That app password can reach the **whole Nextcloud account**, unlike the other providers'
  app-only folders — the connect dialog says so and how to revoke or limit it — though Keryx only reads
  and writes the `Keryx` folder. Disconnecting asks the server to revoke the app password, best-effort:
  if the server cannot be reached, or the stored app password cannot be read, the user revokes it on the server. Nextcloud is offered on every
  platform and in every build, F-Droid included. See "Nextcloud (Login Flow v2)" in
  [sync-architecture.md](sync-architecture.md).
- Each device uploads only the changes it made, as small delta files that the other devices merge; the
  deltas are periodically folded into a full copy, which a newly connected device starts from. A sync with
  nothing to send or receive transfers no data. The file layout, OAuth details, token storage, and merge behavior
  are described in [sync-architecture.md](sync-architecture.md).
- Resetting the cloud sync data, migrating an earlier-format sync file, or a sync replacing sync data that should no
  longer be in use (which an earlier version can leave current), keeps the previous data in the cloud
  storage for about 30 days, recoverable by hand, and then deletes it automatically in a later sync of a device with
  that storage (not necessarily the first one: the deletion can be held over, on a mobile data connection for example). Article text kept in
  files of its own, most of the size, is deleted separately: usually later than the rest, but it can go earlier, so it is not guaranteed to stay recoverable for the whole
  30 days. Each file goes once, as far as a device can see, no full copy of the sync data there has used it for at least about 30 days and no
  change still there does either when it is due to go, so it stays while the new data is seen to use other text in it; data in an earlier format holds its text itself and goes as a whole. The previous data can also stay, to be removed by hand, in some cases, such as when no device syncs there any more (every device
  disconnected, say), a reset could not tell which earlier data it replaced (its sync pointer was unreadable), or the
  cloud storage does not report how long ago its files were last changed in a form Keryx can read (so Keryx cannot
  tell how old the data is), or an earlier-format sync file was too large for Keryx to download (a reset then only renames it); what a reset or migration made
  by an earlier version left is never deleted. See "Stale
  Generations and Archives" in [sync-architecture.md](sync-architecture.md).
- When sync files disappear from the cloud storage (deleted by hand, say) and no file left there holds some of the changes they held, Keryx starts the sync data
  there anew by itself, in a sync about a week after one first found those changes missing, if they still are; every device then sends all it holds, so that a device connected later gets everything too. This can upload a lot;
  automatic sync keeps to the mobile-data setting below. The previous data stays for about 30 days, as after a reset. It does the same when only part of a full copy has disappeared and
  a device cannot tell whether the changes it has are all there still. When a device cannot tell that though no full copy lacks a part, it downloads the sync data once more and sends only what is missing there.
- How much is synced is limited by the space in the cloud storage, not by the size of the library, except that two things have to fit into one
  file each: the title and link of one article, and the list of feeds, folders and tags with the settings and the index of the files holding
  the articles and their text, which grows slowly with the library (see [known-issues.md](known-issues.md)). Article text stays there with no time limit, a deleted
  article's too, since the article can be seen again (another device's star, say); text no article uses any more is removed
  automatically, but at no set time. First a sync has to write all the articles there anew, which happens mainly when enough of them have changed
  since the last time; that leaves the text where it is for as long as most of the other text in its file, or part of one very long text there, is
  still used. Then the file goes once, as far as a device can see, no full copy of the sync data there has used it for at least about 30 days and
  no change still there does either when it is due to go (see "Bases and Garbage
  Collection" in [sync-architecture.md](sync-architecture.md)). When the storage is full, sync says so and what to do; unsent changes stay on the device meanwhile.
- A device downloads the text of the articles it shows. That of deleted ones it does not show is not asked for, though it can come along in a file with other
  text, and Keryx tries to fetch it where it could otherwise be lost. If the text of an article the user opens is not on the
  device yet, it is fetched at once, over mobile data too; if it cannot be had, the reader says why and what to do.
- Text that is not on this device does not move along when the user disconnects or switches provider: what the old storage has of it stays there. The
  confirmation says how many articles that concerns, deleted ones included, and offers to download their text first; it never does so,
  nor leaves the provider afterwards, by itself.
- Sync targets: subscription list, folders, read state, stars, tag structure, article body, global
  settings.
- Non-sync targets: device-local settings, cloud authentication info, each feed's fetch state (errors, the 410
  mark, cache validators), the search index.
- Import / export is OPML.
- Read/unread and star changes reach other devices in batches rather than one sync per article — once
  reading pauses for a few minutes, when the app leaves the foreground, or with the next refresh or
  manual sync. Subscription, folder, tag and settings changes still sync within seconds. See
  [sync-architecture.md](sync-architecture.md).
- A sync that failed for a reason that may pass, such as a lost connection, is tried again by itself while the app runs, at growing
  intervals of up to an hour. It is an automatic sync, so the mobile-data setting below applies, and it does not repeat the error notification
  while the reason stays the same.
- While a sync is running, the connected provider's row in the Cloud Sync settings tab shows its
  current progress instead of just a plain spinner, so a long first sync doesn't look stalled.
- **On Android and iOS, automatic sync over mobile data sends and receives changes only, by default.**
  On a metered network (mobile data, tethering, a Wi-Fi marked as metered) an automatic sync exchanges
  changes only and waits for an unrestricted network when it needs a large transfer; under the OS's Data
  Saver / Low Data Mode it waits altogether. The Cloud Sync settings tab's "Automatic sync over mobile
  data" (device-local) chooses "Never", "Changes only" (the default) or "Always"; Data Saver / Low Data
  Mode always defers. "Sync now" and "Refresh All" always sync immediately; pull-to-refresh does too when
  the selected scope has feeds and a provider is connected. When automatic sync is put on hold and the
  last completed sync was a day or more ago (even on the first hold), a warning in the notification center says so and leads to
  the Cloud Sync settings tab; it goes away once a sync (or a reset of the cloud sync data) completes.
  Desktop and macOS are never restricted. See "Network Gate" in [sync-architecture.md](sync-architecture.md).

## 5. Conflict Resolution Policy

| Data | Policy |
| --- | --- |
| Read / unread, star | Last-write-wins (`read_at` / `starred_at`) |
| Cache-cleanup deletion of an article | Last-write-wins, separately from the star; a starred article stays visible even if another device's cleanup deleted it, and so does an article another device saw in its feed on a later day than the cleanup went by |
| Article body | OR merge (keep if present on either side) |
| Subscription list (add) | OR merge |
| Subscription list (remove), tags / folders, global settings | Last-write-wins (propagated via logical deletion). A tag or folder deleted on one device stays deleted even if another renames, recolors or reorders it at the same time; creating the name again brings it back. A subscription made after an unsubscribe wins over it, also when the feed is new to that device (importing an OPML file subscribes, so it brings back feeds unsubscribed earlier) |
| Device-local settings | Not synced |

When two devices change the same item before syncing, every device keeps the same one, decided by the
time recorded with each change — its device's own clock, but never earlier than the last change to that item the
device had already seen; when the two times are equal, a fixed rule on the changed values decides. So on a device whose clock runs behind, a change
really made later can lose; a change made after receiving the other's always wins. Each setting is its
own item (a feed's name and its position are decided separately). See "Clock differences between
devices" in [sync-architecture.md](sync-architecture.md).

Sync does not lose data: apart from the last-write-wins and deletion rules above, an article's `content` taking
precedence over its `summary`, and internal bookkeeping values (for example, a row keeps its earliest creation time, and an article
its latest fetch and update times), nothing is dropped. Once every device has synced the same changes and none holds a
change it has not yet sent, every device holds and shows the same subscriptions, folders, tags, read/star state and
settings (device-local settings, fetch errors and the search index excepted); a device that has not synced yet, an
offline one say, catches up when it does. Where keeping data and saving cloud storage, transfers or time cannot all
be had, sync keeps the data: old sync data can stay in the cloud storage longer, and devices can take longer to match,
but they always match in the end (eventual consistency; see "Design Philosophy" in
[sync-architecture.md](sync-architecture.md#design-philosophy)). There are known exceptions, in which a change is not carried over to
every device; they are recorded in [known-issues.md](known-issues.md). Among them: a change sent into sync data the
other devices have already moved on from, when it reaches that old data only once that data may be deleted and the
device that sent it never syncs again, or when every device still receiving from it is an older version that cannot
take it in and the old data is deleted before those devices update — see
[known-issues.md](known-issues.md#delta-sync-a-delta-reaching-a-left-generation-after-its-grace-period-is-not-carried-over).

Details are in [sync-architecture.md](sync-architecture.md).

## 6. Setup Flow

On first launch, choose local-only / cloud sync (Dropbox / OneDrive / Google Drive / Nextcloud — on
Android, Google Drive only under §4's condition). Choosing Nextcloud first asks for the server address
(§4). When cloud is selected, after authentication, if existing data exists in the cloud it is
automatically merged (imported) during the initial sync. Until Setup is done it is the only place to
connect: the settings, which macOS can open beside it, show no Cloud Sync tab.

## 7. Basic Features

- Subscribe to feeds by URL, categorize with tags, OPML import/export. An `.opml` file can also be
  imported by opening it with Keryx from another app (file association, file manager, mail attachment).
  However it is started, an import or export runs in Settings ▸ Data, which shows its progress and
  result inline; an `.opml` opened during first-run Setup is imported once Setup is done
- Tags and folders that share a name are numbered on screen — "Work", "Work (2)" — so they stay
  tellable apart; the numbers follow each row's creation order and are the same on every device.
  A rename field's initial value and an OPML export keep the row's own name
- With no feeds subscribed yet, the article list shows an empty-state message with an "Add feed"
  button rather than the ordinary "no articles" message (see also §9's "Narrower widths")
- Feed health management: 301/308 auto-updates the subscription URL (notification), 410 Gone shows a warning in the notification center, consecutive errors show an indicator in the feed list. Errors and the 410 mark are per device: they show that fetching the feed failed on this device, and are not synced
- In-app update on Windows, Linux, and Android (download and install, not just a link to the release
  page), and through Sparkle in the macOS build from GitHub Releases; the Mac App Store build has no
  update controls, since the App Store updates it. Updates are surfaced via the notification center, desktop
  task tray, and application menu; clicking any of those routes opens Settings ▸ Updates. Every
  download and install is an explicit user action; downloaded files are verified against the GitHub
  release's SHA-256 digest (EdDSA signature on macOS) before installation. Install forms the app
  cannot update in-place (deb/rpm/Snap on Linux, Google Play or F-Droid builds on Android) open the
  release page instead, and the in-app "check for update" is hidden when an app store (Google Play or an
  F-Droid client Keryx recognizes) installed the app. The
  F-Droid build omits the feature altogether. See [background-update.md](background-update.md) and
  [SECURITY.md](../SECURITY.md).
- Article list / article view (reader view). **Articles are marked as read the instant they are selected**. Marking unread is available; the reader toolbar's button is a read/unread toggle showing the article's state (a filled dot while unread), so a tap is visibly acknowledged even with the list out of sight. Where the reader is swiped between articles (§9), "selected" means the swipe comes to rest on an article; the neighbours the reader keeps ready stay unread until swiped to.
- **The article list shows one of three modes: All, Unread, or Starred.** They are mutually exclusive
  rather than two independent filters, since almost every starred article is already read. The
  current mode names a pop-up button that leads the article list's toolbar actions — ahead of Mark All
  as Read, wherever the platform's toolbar places that group — and the View menu
  lists the three as check items chosen with ⌘/Ctrl+1, 2 and 3. **Starred** narrows whatever is
  selected (a feed, folder, tag or All Feeds, including search results) to its starred articles and
  lasts for the session only; while the subscription list's own Starred item is selected it is shown
  checked and disabled. **All / Unread** are saved and restored at the next launch. See
  [app-architecture.md](app-architecture.md) for the details.
- **The sort order (newest first / oldest first) is chosen in the same pop-up button's menu**, below the
  three modes, rather than with a toolbar button of its own. The button wears a filter icon (filled while a mode narrows
  the list) and keeps naming the current mode where it shows text; it does not show the order. The order
  is saved and restored at the next launch, the View menu (desktop and macOS) keeps its own "Toggle Sort
  Order", and while search results are showing the order items are disabled, since results keep their
  own ranking.
- **Unread mode deliberately does not hide an article the instant it becomes read** (so the list doesn't shift under the reader while reading down it). The read articles kept on screen — all but the one currently selected — go when the user next refreshes (Refresh All or a pull) or syncs by hand, switches to another feed, folder or tag, or chooses Unread from another mode; none of these leaves Unread mode. The View menu's "Hide Read Articles" (desktop and macOS, and on iPad the menu bar of iPadOS 26 and later) does the same on demand, without refreshing; it is disabled whenever there's nothing to hide — no read article other than the one currently selected, or a mode other than Unread. Neither it nor the sort order is a toolbar button: both are rarely needed, and the toolbar's room goes to the actions used more often.
- **New articles that arrive beyond the current scroll position, toward the list's fresh end (per the
  sort direction), surface as a floating pill** (e.g. "12 new articles"); tapping it jumps to them, and
  scrolling there clears it. It appears for any arrival while the list is open (refresh, pull, sync), on
  every platform; articles landing mid-list or past the stale end, the first articles of an empty list,
  and an existing article re-entering a list (re-starred, feed moved) are not counted.
- Stars (persistent), open in external browser. "Open in browser" (and a feed's "Open site") applies to
  `http`/`https` links only: a link of any other scheme, or a relative one, is never handed to the OS — the
  action stays visible but disabled on every route (toolbar, menu bar, shortcut, context menu), while "Copy URL"
  still works for any non-empty link. An article's link comes from the feed unvalidated, so this keeps a
  `file:`, `javascript:` or custom-scheme link from launching another application.
  On Android, such a link opens in a Custom Tab — the default browser's in-app tab, themed to the app's
  light/dark setting and offering the browser's share action; Back returns straight to the app — or in the
  default browser where none supports Custom Tabs.
- **Sharing links.** On Android, an article's link can be sent through the system share sheet from the
  reader's toolbar or the row's long-press menu, enabled like "Copy URL", with the article's title as the
  subject; desktop has no share action.
- **Links sent to Keryx.** A page or link shared to Keryx — Android's share sheet, and "Keryx" in the share
  sheet of iOS / iPadOS and the Share menu of macOS — and a `feed:` / `feeds:` link opened on Android, iOS,
  iPadOS or macOS, opens the "Add feed" dialog with the URL filled in: the first `http`/`https` URL in
  shared text (the rest is ignored; text that is only a URL, as a browser shares, is taken whole, while
  punctuation right after a URL within other text, such as a sentence's closing period, is left out), or the address a `feed:` link carries (`feed://example.com/rss` is
  tried as `example.com/rss` would be when typed; one wrapping an address of any other kind opens nothing). Shared
  text with no such URL opens nothing. Nothing is subscribed until the user confirms. A link that arrives during
  first-run Setup waits until Setup is done, and one that arrives while the "Add feed" dialog is open replaces what
  was typed there.

  On iOS, iPadOS and macOS the share shows the "Add feed" dialog in the share sheet itself and previews the link at
  once: choosing Keryx to share to counts as asking for the preview. Subscribing there confirms the subscription, and
  Keryx adds the feeds — at the end of the feeds in no folder, with no tag — the next time it comes to the front, at once
  on macOS while it runs, during an iOS background refresh, or once first-run Setup is done. Should adding them fail
  (offline, say), Keryx opens "Add feed" instead, with the address the share sheet
  previewed the feeds from (the user's edits included), once it is in front — one at a time: while a link waits to be
  shown, another failure is tried again later rather than replacing it; a failure during a background
  refresh is tried again later. When the preview fails in the share sheet, it says why and offers "Send to Keryx",
  which only hands the link over: the dialog appears when Keryx is next opened or brought to the front. Of several
  links handed over before then, the latest is shown, but a `feed:` link that brings Keryx to the front wins over them.
  Shared text with no link: the share sheet says so and sends nothing. A link that arrives while another dialog, sheet,
  popover or alert is open waits until it closes.
- **Finding a site's feed.** When the URL entered in the "Add feed" dialog is neither a feed nor a page that
  links to one (an article's page, say), Keryx looks at the same site's top page and, if that links to no feed,
  at the usual feed addresses there (`/feed`, `/rss`, `/feed.xml`, `/rss.xml`, `/atom.xml`, `/index.xml`), and
  offers what it finds as candidates to choose from, even when there is only one. Each of these requests waits
  at most 10 seconds. When it finds none, the dialog says the site has no feed and to enter the feed's URL if it
  is known. This happens in that dialog's preview only, never in a refresh.
- Local full-text search with SQLite FTS5, scoped to the currently selected subscription-list item
  (all feeds, starred, a feed, folder, or tag). Search terms and ranking details are in
  [db-schema.md](db-schema.md).
- Desktop notifications, task tray residence (close minimizes to tray), notification center, and
  unread badge. Background refresh is followed by a cloud sync when connected. On a metered network or under
  Data Saver / Low Data Mode, background sync and refresh follow §4's rule. Android and iOS refresh in the
  background and post notifications through the OS. Platform-level details (D-Bus protocols on Linux,
  WorkManager on Android, BGAppRefreshTask on iOS, badge counts, notification permissions) are in
  [background-update.md](background-update.md).

### Behavior on Feed URL Change / Disappearance

| HTTP | Behavior |
| --- | --- |
| 301 / 308 (Permanent) | Auto-updates subscription URL (notification) |
| 302 / 303 / 307 (Temporary) | Follows but does not change subscription URL |
| 410 Gone | Warning in notification center (not auto-deleted) |
| Timeout | Error notification after a fixed number of retries |

## 8. Accessibility & Internationalization

- All UI strings are localized in English (the default, and the fallback for any other system locale)
  and Japanese, chosen by the system locale; both UIs follow the same rule from the same strings.
- Font size setting, applied on top of the OS's own font size (it multiplies the system font scale), so
  text enlarged system-wide stays enlarged (Android 14+'s nonlinear scaling still applies). In the SwiftUI app, iOS / iPadOS has no such setting — the
  reader follows the system text size (Dynamic Type) like the rest of the app — and on macOS the setting
  sizes the article reader's text.
- On Android, the status and navigation bar icons follow the in-app light/dark setting (including in
  the settings screen), not the OS's.

## 9. UI Direction

**Each platform follows its own native UI idiom rather than one shared design system.** macOS gets
a flat, SF-leaning look; Android uses Material 3's components, shapes, and ripple feedback; the
native iOS / iPadOS app is built in SwiftUI (see §2). **Windows and Linux are the deliberate exception**:
Java/Swing's platform integration is too limited for a comparably native treatment, so both share
macOS's flat look. Android 12+ uses Material You dynamic color, falling back to the fixed teal
palette on older versions. Light / dark / system support. The layout is a 3-pane arrangement
(feed list / article list / article detail) with keyboard navigation, adapting to fewer panes on
narrower widths (see below).

**Standard components first.** Each UI uses its platform's standard components and lets them draw
themselves — selection, highlights, drop indicators, focus rings, cursors, colors, spacing and
materials — rather than drawing a look-alike, so it follows the OS's design changes and the user's
system settings (contrast, transparency, text size) with no work in the app. Where a standard component
misbehaves, fix its behavior (what it is told), not its drawing. The exceptions — Windows and Linux among
them, where Compose has no native components — are listed in the `ui-guidelines` skill ("Standard
components over custom drawing").

### Least surprise

**The app does what the user expects, and nothing the user did not ask for.**

- **Nothing happens unprompted.** Without the user's action, the app does not navigate, open drawers
  or dialogs, move scroll position, reorder or remove items, or change selection, filters or settings.
  Background work arrives without disturbing the user (new articles surface as a pill rather than
  shifting the list, §7).
- **An action does what its label or icon says**, with no hidden side effect.
- **An action that loses data or settings asks first** — unsubscribing, deleting a folder/tag,
  resetting cloud sync data, overwriting a file. Actions that only change reading state do not ask.
- **Platform conventions win.** Shortcuts, back, menu placement, and gestures follow the OS's
  standard; deliberate departures are recorded in this document.
- **The same action behaves the same from every route** — see "Actions with more than one route" below.
- **At a boundary, nothing happens.**

Examples already decided on this principle: Unread mode does not hide an article the instant it
becomes read; "Open in browser" stays visible but disabled for a link it cannot open; the
keyboard-focus outline appears only once a hardware key has been pressed; a swipe is ignored for a
moment after scrolling; J/K at the first or last article do nothing; a notification's "show feed"
action does not open the narrow layout's drawer (`ShowFeedDetail` in [error-design.md](error-design.md)).

### Refresh feedback

**Progress is shown for every refresh; a result is shown only for one the user started.** An
automatic refresh is the one at launch, the periodic one while the app is open, and a background
one; a user-started refresh is Refresh All, a pull, or a feed's own Refresh.

| Feedback | Automatic refresh | User-started refresh |
| --- | --- | --- |
| In progress: the feed-list rows' spinners, the toolbar's Refresh spinner | Shown | Shown |
| In progress: the pull indicator, iOS's "Checking for new articles…" | Not shown | Shown |
| Result: iOS's status ("N new articles", "No new articles", or the failure) | Not shown | Shown — also when the action joined an automatic refresh already running |
| Result: the new-article OS notification | Only while the app is not in front | Shown (Refresh All and a pull; a feed's own Refresh posts none) — also when the action joined an automatic refresh already running |
| Failure: no feed could be reached | A notification-center entry | A notification-center entry |

Why:

- **Progress, always** — so the user does not start another refresh for nothing, and sees why unread
  counts change; each indicator has a slot of its own, so nothing moves.
- **A result, only when asked for** — an automatic refresh's result already shows (unread counts, new
  articles, the pill), and an unrequested status would move things (on iOS before 26 it is the bottom
  bar's only item).
- **The user's own action always gets its result**, even when it joined an automatic refresh already running.
- **The OS notification is for when the app is not in front** — in front, the counts and the pill say
  the same; a user-started refresh still posts it, since on desktop and Android it is that action's only
  result. What "in front" means per platform is in [background-update.md](background-update.md).

### Actions with more than one route

**An action reachable by more than one route — toolbar button, application menu, context menu,
keyboard shortcut, gesture — behaves identically whichever route invokes it**: the same effect,
enabled/disabled state, and feedback. Routes may differ only in *which item* they act on, never in
what happens to it. The implementation is shared so every route calls the same handler; feedback
tied to a particular control appears when that control is showing the acted-on item. See
[error-design.md](error-design.md) "Notification Center" for how copy confirmation is handled per
platform.

A key that works only in one pane is shown beside a menu item only while it would work:
Feed ▸ Rename and Delete stay clickable whenever a feed-list item is selected, but the list
shortcuts F2 (Return on macOS) and Delete respond only while the feed list has keyboard focus and
no text field is being typed into.

### Adaptive layout (width) and touch input

**3-pane width.** The window never narrows below the width all three panes need, so the feed list
stays a permanent sidebar and the article list and reader are shown beside it.

**Narrower widths.** The feed list becomes a navigation drawer, opened via a hamburger button; it
opens automatically the first time the app has no feeds and no cloud account, so a new user sees
the "Add feed" button. A phone-width screen shows one of the two remaining panes (article list,
reader) at a time with its own back control; a tablet-width screen shows both together. Only the
number of simultaneous panes changes—their content stays the same. On Android, going back from the
reader to the article list uses predictive back where the system supports it. A clearly horizontal drag
that starts on an article row swipes that row (see "Swipe on article rows" below) rather than opening
the drawer; one that starts elsewhere, or a diagonal one that starts on a row, may still open it.

**Search field placement.** At the 3-pane width the search field lives in the feed-list sidebar and
filters the article list beside it. At narrower widths the drawer has no search field; search is
reached through the article list header, the pane that is always on screen. Tapping it expands the
field above the results, where it stays across rotation. The iOS app follows the same principle:
search always belongs to the article list, using the system search field. Clearing the query returns
to the selected subscription-list item's unfiltered list. See
[app-architecture.md](app-architecture.md) for the full layout rules.

**Mouse and touch affordances.** Where a mouse and touchscreen need different gestures, both are
supported without changing the underlying action: click-and-drag with a mouse, drag from a handle
with touch; right-click context menu on desktop, long-press menu on Android. The same keyboard
shortcuts work on Android tablets with hardware keyboards. Scroll indicators follow each platform's own
idiom, and the article reader uses a native web view (on Linux arm64, which has none, a simpler fallback
view). See [app-architecture.md](app-architecture.md) and [known-issues.md](known-issues.md).

**Startup.** Home appears complete, with the list and article it restores already chosen. When the data takes a
moment to open — typically the first launch after an update — the app shows "Preparing your data…" with a progress
indicator instead of freezing; a short wait shows nothing. When the data cannot be opened, the app says why and what
to do, with a "Try again" button unless only updating Keryx would help. On Windows and Linux the data is opened before
the window appears, so neither the waiting screen nor the button is shown there.

**Reader loading feedback.** When an article's page is slow to arrive, the reader shows an
indeterminate progress indicator — a thin bar, or a spinner on iOS — until the text can be shown. It
appears only once the page has taken a moment (a fast load never flashes it), images still loading do
not keep it up, and only the article on screen shows or hides it, never a neighbouring one the reader
keeps ready. It is drawn over what is already there, so nothing moves (Least surprise), and screen
readers hear it as "Loading article". The Linux arm64 fallback reader shows none. Placement per
platform: "Reader loading indicator" in [app-architecture.md](app-architecture.md).

**The title shows first.** When the reader switches to another article, it shows that article's title,
feed name and date first and fills in the body once it arrives, so an article whose content is slow to
arrive or to start does not leave the reader blank or still showing the previous article. Changing the
theme or text size of the article on screen redraws it in place, with no such step. The loading
indicator above stays up until the body itself can be shown. See "The article's header is shown before
its body" in [app-architecture.md](app-architecture.md).

**Swipe between articles.** At narrow layouts, a horizontal swipe on the reader moves to the
next/previous article, following the finger and settling once released. A swipe is treated as a
scroll when its vertical travel is not clearly smaller than its horizontal travel, and ignored for
a moment after scrolling so a flick meant to scroll does not change the article. This applies
whenever the reader is on screen at a narrower-than-desktop width. At the 3-pane desktop width the
reader is keyboard-driven (J/K) and the swipe does not apply. See "Home's adaptive pane layout" in
[app-architecture.md](app-architecture.md).

**Swipe on article rows.** An article row swipes on iOS / iPadOS, on macOS (a two-finger trackpad
swipe, as in Mail), and on Android where touch is the primary input: from the leading edge it marks the
article read or unread, from the trailing edge it stars or unstars it — the same edges and actions
everywhere, named by the context menu's own labels. iOS and macOS reveal the action as a button that a
full swipe also runs, and while it shows, a tap on any row only closes it, as in Mail; Android runs it
once the row is dragged past a threshold and released, and a diagonal drag, or one started just after a
vertical scroll, is not a row swipe. A swipe never selects the row (starring an unread article leaves it
unread), never asks first, and leaves the row where it is (§7's Unread mode). Screen readers get both
actions as accessibility actions. Desktop Compose (Windows, Linux) has no row swipe. Folders, feeds and
tags swipe only on iOS (Delete/Unsubscribe and Rename), where a full swipe is off and each action asks
first. Presentation per platform: "Article row swipe" in [app-architecture.md](app-architecture.md).

**Pull-to-refresh.** On Android and the native iOS / iPadOS app, pulling the article list down
refreshes only the feeds behind the current list (unlike Refresh All). On iOS, pulling the sidebar
refreshes every feed. The gesture is disabled while search results are showing or there are no
feeds. See "Refresh indicators and pull-to-refresh" in [app-architecture.md](app-architecture.md) for
the full table and platform differences.

**iOS refresh status.** With no Refresh All button to spin, iOS shows the progress and result of
"Refresh feedback" above in the centre of the bottom bar; the result stays about two and a half seconds
and does not wait for the cloud sync that follows (the sync button's spinner shows that).

**Per-feed refresh spinner.** While feeds refresh, whatever started it, every feed the refresh
covers shows a small spinner in place of its icon in the feed list, on every platform, until its
own new articles have landed. A collapsed folder shows it while any of its feeds does. Nothing on
the row moves, and screen readers hear the row's state as "Refreshing".

**Native menus, tray, file dialogs, and font.** The desktop app (Windows, Linux) uses Swing/AWT
widgets for the menu bar, context menus, tray menu, and file dialogs — context menus and the Windows tray menu are
Swing's `JPopupMenu`, not the OS's own; see [app-architecture.md](app-architecture.md).

## 10. Privacy & Security

- No server operated by the developer, no account registration required. Keryx contacts only
  servers directly relevant to the feature in use (each subscribed feed and its favicon, GitHub
  for update checks/downloads except in the builds a store updates — App Store, Mac App Store,
  Google Play, F-Droid — and, only if connected, Dropbox/OneDrive/Google Drive or the user's own
  Nextcloud server), always straight from the device; see [PRIVACY.md](../PRIVACY.md)'s "Network
  requests this app makes". Keryx's own communication always uses HTTPS; a feed is fetched over plain
  HTTP only if its URL explicitly says `http://` (or redirects there) — a URL with no scheme is upgraded
  to HTTPS. The reader keeps the articles either side of the one on screen ready (§9), so their content,
  images and embeds included, is fetched before they are opened, without marking them read.
- Each cloud provider's token (for Nextcloud, its app password) is stored separately in the platform's
  secure storage. Where that is unavailable — on Windows/Linux, or an Android device with no usable Keystore — it
  falls back to a plaintext file in the app's data directory, and the app warns about it (macOS and iOS have no file
  fallback); see "Token Storage" in [sync-architecture.md](sync-architecture.md).

## 11. Technology Choices

| Layer | Technology |
| --- | --- |
| UI | Compose Multiplatform (Windows/Linux/Android, Material 3 on Android); SwiftUI (iOS/macOS) — see §9 |
| State management | androidx.lifecycle ViewModel + Koin |
| DB | SQLDelight (SQLite) + FTS5 (raw SQL) |
| HTTP | Ktor client (CIO on desktop, OkHttp on Android, Darwin on Apple) |
| RSS/HTML/XML parsing | ksoup |
| Serialization / datetime | kotlinx-serialization / kotlinx-datetime |
| Cloud sync | Ktor + Dropbox / OneDrive (Microsoft Graph) / Google Drive REST API (OAuth PKCE + refresh token); Nextcloud WebDAV (Login Flow v2 app password, HTTP Basic) |
| i18n | Compose Resources |
| Testing | kotlin-test + kotlinx-coroutines-test + Ktor MockEngine |
| Build | Gradle 9.7.1 (Kotlin 2.4.10 / Compose Multiplatform 1.11.1 / JDK 25 toolchain) |
| Image loading | Coil3 in the Compose app (favicon display. SVG decode support, shared existing HttpClient, disk cache) |

The feed list and article list show each feed's favicon, falling back to a letter (initial) avatar or a generic icon when none has been fetched or it fails to load.
