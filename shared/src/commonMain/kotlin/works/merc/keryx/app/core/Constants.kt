package works.merc.keryx.app.core

/** App-wide constants. */

const val APP_NAME = "Keryx"

const val DB_FILE_NAME = "keryx.db"
const val LOCAL_SETTINGS_FILE_NAME = "local_settings.json"

/**
 * Settings tab ids that `:shared` addresses through `AppNotificationAction.ShowSettingsTab` — the same
 * ids `composeApp`'s `ui/settings/SettingsDialog.kt` declares its tabs under, and that the SwiftUI app's
 * `SettingsNavigation.swift` maps from.
 */
const val SETTINGS_TAB_CLOUD_SYNC = "cloud_sync"
const val SETTINGS_TAB_DATA = "data"
const val SETTINGS_TAB_UPDATES = "updates"

/**
 * SQLite `busy_timeout`, applied everywhere the DB is opened (main driver, `DatabaseMerger`'s ATTACH
 * connection, `DeltaExporter`'s and `BaseExporter`'s export connection). Lets a reader/writer wait out — rather than error
 * on `SQLITE_BUSY` against — the brief write lock held by an incremental FTS insert, a full index
 * rebuild, or a sync merge on another connection.
 */
const val SQLITE_BUSY_TIMEOUT_MS = 5_000L

/**
 * The longest `SyncRepository.flushPendingSync` waits for local writes still queued
 * (`PendingLocalWrites`) before going ahead without them. Each queued write can wait out the whole
 * [SQLITE_BUSY_TIMEOUT_MS] behind another connection's write lock, so this allows two; the bound
 * keeps a write that never finishes from holding the foreground-exit flush — and the OS's background
 * grace period on iOS — indefinitely.
 */
const val LOCAL_WRITES_FLUSH_WAIT_MS = 2 * SQLITE_BUSY_TIMEOUT_MS

/**
 * How long `SettingsRepository.retryOnWriter` first waits before reading a setting again, when the
 * read that should show a failed setting write's stored value has failed too; it doubles after each
 * failed attempt up to [LOCAL_WRITE_REREAD_RETRY_MAX_MS], so the shown value catches up with the
 * database once it can be read again without polling a database that stays unreadable.
 */
const val LOCAL_WRITE_REREAD_RETRY_INITIAL_MS = 1_000L

/** The longest wait between attempts in `SettingsRepository.retryOnWriter`. */
const val LOCAL_WRITE_REREAD_RETRY_MAX_MS = 30_000L

// --- Time ---
const val MILLIS_PER_HOUR = 60 * 60 * 1000L
const val MILLIS_PER_DAY = 24 * MILLIS_PER_HOUR
const val MILLIS_PER_MINUTE = 60_000L
const val MILLIS_PER_SECOND = 1_000L

// --- IO ---
/**
 * Bytes moved per read wherever a file or an HTTP body is streamed in chunks (cloud transfers, update
 * downloads, zip extraction, gzip, hashing), so peak memory stays a small multiple of this rather than
 * the size of the data.
 */
const val IO_CHUNK_BYTES = 64 * 1024

/**
 * The pre-compression cloud file of the pre-delta format. This version neither reads nor writes it:
 * builds that old keep the one-way divergence documented for them in "Migration from the
 * Pre-Delta Format" (sync-architecture.md). Kept for the provider tests that address a plain path.
 */
const val CLOUD_DB_PATH = "/keryx.db"

/**
 * The pre-delta format's single full database (gzip-compressed). Read only to migrate from it and
 * by the legacy watch; after the migration it holds a stub whose `user_version` is
 * [LEGACY_STUB_USER_VERSION], replaced only with a revision check — see "Migration from the
 * Pre-Delta Format" in sync-architecture.md.
 */
const val CLOUD_DB_GZ_PATH = "/keryx.db.gz"

/**
 * The `user_version` of the stub that replaces [CLOUD_DB_GZ_PATH] after the migration: an empty
 * SQLite file an older build rejects with `SchemaVersionException` before writing anything. A file
 * at that path with this version and no tables is a stub; any other newer version is a database
 * this build cannot read.
 */
const val LEGACY_STUB_USER_VERSION = 1000L

/**
 * Prefix/suffix of the archive this version makes of [CLOUD_DB_GZ_PATH] (by the migration or a
 * reset), e.g. `/keryx-archive-20260811-103000-0123abcd-0000-4000-8000-0123456789ab.db.gz.bak` (see
 * `cloudBackupPath`). A sync deletes an
 * archive of this form once it is [KS_STALE_GENERATION_GRACE_MS] old by the server's clock
 * (`domain/StaleCloudFiles`). Deliberately *not* derived from [CLOUD_DB_GZ_PATH]: the archive name
 * must not match Google Drive's `name = 'keryx.db.gz'` lookup or OneDrive's basename addressing, or
 * `CloudStorage.metadata(CLOUD_DB_GZ_PATH)` would end up seeing the archive too.
 */
const val CLOUD_DB_BACKUP_PREFIX = "/keryx-archive-"
const val CLOUD_DB_BACKUP_SUFFIX = ".db.gz.bak"

/**
 * Prefix of the archives earlier versions made (`/keryx-20260811-103000.db.gz.bak`, the same
 * [CLOUD_DB_BACKUP_SUFFIX]). Those versions promised to keep them, so they are recognized only to be
 * told apart from this version's, and never deleted. This version writes the form for a file it renames
 * (`keptCloudBackupPath`), whose age cannot be relied on.
 */
const val CLOUD_DB_LEGACY_BACKUP_PREFIX = "/keryx-"

// --- Sync / network ---
/**
 * Upper bound on the size of the sync database, both the raw download (CloudFileTransfer)
 * and the decompressed gzip output (Gzip.decompressFile). A real 3,671-article snapshot
 * measures 21.4 MB uncompressed (see sync-architecture.md); this leaves generous headroom for
 * legitimate growth while still capping how much disk a corrupt or hostile cloud file — via a
 * small gzip payload with a very high expansion ratio, or simply an oversized raw file — can
 * consume before the SQLite-header check or the merge ever inspects it.
 */
const val MAX_SYNC_DB_SIZE_BYTES = 1024L * 1024 * 1024 // 1 GiB

const val SYNC_MAX_RETRY = 3

/** The pointer file naming the current generation (see "Cloud File Structure" in sync-architecture.md). */
const val SYNC_POINTER_PATH = "/keryx-sync.json"

/**
 * The pointer `format` this build writes and reads; a newer one is a `SchemaVersionException`. Format 4 names a
 * generation of transport version 4 or later (chained vectors, "Transport schema" in sync-architecture.md); this build also
 * reads [SYNC_POINTER_FORMAT_EARLIER], a generation it only receives from and then replaces ("Moving from transport
 * format 3").
 */
const val SYNC_POINTER_FORMAT = 4L

/**
 * The pointer format of the generations an earlier build (transport version 3) writes in: read by this build, which
 * receives from such a generation and replaces it by one of [SYNC_POINTER_FORMAT], never sending into it.
 */
const val SYNC_POINTER_FORMAT_EARLIER = 3L

/**
 * How many hex digits of the SHA-256 of its uncompressed content a transport file name this build writes carries
 * (128 bits). A name of an earlier build's generation carries [TRANSPORT_HASH_HEX_DIGITS_EARLIER]; both parse.
 */
const val TRANSPORT_HASH_HEX_DIGITS = 32

/** The hash length of a transport file name an earlier build (transport version 3) wrote. */
const val TRANSPORT_HASH_HEX_DIGITS_EARLIER = 12

/** Largest pointer file read (a few short fields and the `"discarded"` list); a larger one is malformed. */
const val SYNC_POINTER_MAX_BYTES = 64L * 1024

/**
 * The size a pointer write keeps its `"discarded"` list under where it can: past it, the write drops the oldest entries
 * whose marker a lookup by name confirms is present, never one found absent (`domain/SyncPointer.trimDiscarded`). Half
 * of [SYNC_POINTER_MAX_BYTES], so unconfirmed entries have room to grow; should they reach that cap, the oldest are
 * retired (their marker placed) and dropped instead, and no pointer past it is ever written.
 */
const val SYNC_POINTER_DISCARDED_TRIM_BYTES = SYNC_POINTER_MAX_BYTES / 2

/**
 * The size this device splits what it sends at, packed and unpacked (`domain/SendLimits`). Every storage takes far more; what
 * bounds it is the device: a body file is held in memory while it is built and downloaded whole for one article opened, and a
 * segment is merged in one transaction. The one place to change it; never above [KS_RECEIVE_MAX_GZ_BYTES] and
 * [KS_RECEIVE_MAX_BYTES].
 */
const val KS_SEND_MAX_GZ_BYTES = 8L * 1024 * 1024
const val KS_SEND_MAX_BYTES = 32L * 1024 * 1024

/**
 * How long after the server last modified it a body file may still be named as the place of a body this device sends:
 * well before the file may be deleted for not being named by anything.
 */
const val KS_BODY_FILE_REUSE_MS = 15 * MILLIS_PER_DAY

/**
 * How long each of the two steps of naming a body file may take, since a process can stand still in between (a device asleep):
 * from the listing that showed it to the creation of the file naming it, and from there to the end of that one's upload. Both
 * together with [KS_BODY_FILE_REUSE_MS] (25 days) stay well under [KS_BODY_FILE_GRACE_MS], the age a body file is deleted at.
 */
const val KS_BODY_FILE_NAMED_WITHIN_MS = 5 * MILLIS_PER_DAY

/** How long a body file must have been seen named by nothing, and how old it must be, before it is deleted. */
const val KS_BODY_FILE_GRACE_MS = 30 * MILLIS_PER_DAY

/**
 * The largest body file a device accepts, as downloaded and unpacked. Twice what this build writes per
 * file ([KS_SEND_MAX_GZ_BYTES], [KS_SEND_MAX_BYTES]), so that a later build can write larger files without older ones taking them for damaged.
 */
const val KS_RECEIVE_MAX_GZ_BYTES = 16L * 1024 * 1024
const val KS_RECEIVE_MAX_BYTES = 64L * 1024 * 1024

/** Fold once this many deltas are not covered by any base ("Bases and Garbage Collection"). */
const val KS_COMPACT_MIN_DELTAS = 100

/** Fold once the uncovered deltas take this many bytes in the cloud, however few they are. */
const val KS_COMPACT_DELTA_BYTES = 8L * 1024 * 1024

/** About how many bytes of deltas one fold takes in, as downloaded; the rest is left to the next one. */
const val KS_COMPACT_MAX_INPUT_BYTES = 32L * 1024 * 1024

/**
 * A fold makes one segment of at least [KS_SMALL_SEGMENTS] and at most [KS_SMALL_SEGMENTS_AT_ONCE] small ones, small
 * being below [KS_SEND_MAX_GZ_BYTES] divided by [KS_SMALL_SEGMENTS].
 */
const val KS_SMALL_SEGMENTS = 4
const val KS_SMALL_SEGMENTS_AT_ONCE = 16

/**
 * A fold writes every segment anew, each article once, when they hold more than this many times as many rows as there are
 * articles: an article changed since it was put in one is in another as well.
 */
const val KS_REWRITE_ROWS_FACTOR = 2

/** A fold writing every segment anew puts what is left of a body file into new ones once less than 1/this of it is in use. */
const val KS_REPACK_FRACTION = 2

/** How many times a cloud operation is run again after the provider rate-limited it. */
const val CLOUD_RATE_LIMIT_MAX_RETRIES = 3

/**
 * How many times a cloud *read* is run again after a transient failure (a dropped connection, a
 * timeout, a 5xx), within [CLOUD_TRANSIENT_RETRY_BUDGET_MS].
 */
const val CLOUD_TRANSIENT_MAX_RETRIES = 2

/**
 * The most time a cloud read spends on transiently failed attempts and the waits after them before
 * it stops retrying. Retrying only pays off for a failure that happens, and passes, quickly (a dropped
 * connection, a one-off 5xx); an attempt that ran into a timeout is unlikely to fare better at once.
 * Kept equal to [CONNECTION_TIMEOUT_MS] (a literal, since that constant is declared further down), so
 * an attempt that timed out is never retried.
 *
 * The budget decides whether another attempt is started, not how long that attempt may run: an
 * admitted retry runs under the HTTP client's ordinary timeouts, since a large download that failed
 * quickly needs its full time to succeed on the retry. So the retries make a failing read report —
 * and release the sync's mutex — at most about this long later than a single attempt could
 * (`REQUEST_TIMEOUT_MS`, or `CLOUD_TRANSFER_TIMEOUT_MS` for a sync data file), and no read waits out a timeout more than once.
 */
const val CLOUD_TRANSIENT_RETRY_BUDGET_MS = 10_000L

/**
 * The longest a rate-limited cloud operation waits before running again. A longer `Retry-After` is
 * not waited out: the operation fails as a storage error and the next sync tries again, rather than
 * holding the sync's mutex for that long.
 */
const val CLOUD_RATE_LIMIT_MAX_WAIT_MS = 30_000L

/**
 * The first wait after a rate limit that names no `Retry-After`; each later one doubles, plus up to
 * [CLOUD_RETRY_JITTER_MS] of jitter so parallel downloads do not retry in lockstep.
 */
const val CLOUD_RETRY_BACKOFF_MS = 1_000L

/** The largest random jitter added to a [CLOUD_RETRY_BACKOFF_MS]-based wait. */
const val CLOUD_RETRY_JITTER_MS = 500L

/**
 * How many delta files a receive or a fold downloads and validates at once ("Receiving"). Each
 * download is one or two short requests, so their round trips dominate; overlapping them hides most
 * of that. Below OkHttp's default of five requests per host on Android, and far within every
 * provider's rate limits. Bases are still downloaded one at a time.
 */
const val KS_DOWNLOAD_CONCURRENCY = 4

/**
 * How many downloads in a row may fail while a generation being left, or already left, is received from, before the rest are
 * left to the next sync. One file that cannot be had must not hold up the others; a connection that is gone must not cost a
 * wait per file.
 */
const val KS_DOWNLOAD_FAILURES_IN_ROW = 3

/**
 * In how many syncs the download of a file must have failed, and how long ago the first of them must be, before the file
 * counts as one that cannot be had, which its generation is left without (`domain/FailedDownloads`).
 */
const val KS_UNOBTAINABLE_MIN_FAILURES = 3
const val KS_UNOBTAINABLE_AFTER_MS = MILLIS_PER_DAY

/**
 * How long a delta stays after it was created once a base covers it; also how old a delta must be
 * before a base's `ks_vector` (rather than its `ks_covered`) may imply it — measured from the base's
 * own creation time, so a duplicate of an implied `(device, seq)` written after that is never implied.
 */
const val KS_DELTA_GRACE_MS = 7 * MILLIS_PER_DAY

/**
 * How long a device that has to rejoin its generation, but could not download all a rejoin receives, waits before it tries again
 * (`DeltaSync.prepareRejoin`).
 */
const val KS_REJOIN_RETRY_MS = MILLIS_PER_DAY

/**
 * A device whose last receive is older than [KS_DELTA_GRACE_MS] minus this margin fetches the bases
 * of its generation, since a delta it never saw may have been garbage-collected meanwhile. The
 * margin covers listing delay. Both ages are the server's, whatever the device's clock says.
 */
const val KS_RECEIVE_STALE_MARGIN_MS = MILLIS_PER_DAY

/**
 * The oldest an interrupted send may be and still be uploaded under its recorded name (step 0 of
 * "Sync Flow"). An older one is resent under a new sync identity instead, with a fresh creation time:
 * uploaded late under its old time, it could look old enough to garbage-collect before a device that
 * syncs occasionally ever listed it. Smaller than [KS_RECEIVE_STALE_MARGIN_MS].
 */
const val KS_RESUME_MAX_AGE_MS = 12 * MILLIS_PER_HOUR

/**
 * How long a retired generation's transport files, and an archive of this version's form
 * ([CLOUD_DB_BACKUP_PREFIX]), stay in the cloud before a sync deletes them ("Stale Generations and
 * Archives" in `docs/sync-architecture.md`). Counted by the server's clock
 * (`CloudFileEntry.serverAgeMillis`): for a generation from the later of when its newest retirement marker
 * ([KS_RETIRED_MARKER_SUFFIX]) was written and when the pointer the sync read ([SYNC_POINTER_PATH]) was last
 * written, for an archive from when it was. This only decides how long
 * the files stay recoverable by hand; which files may go at all is decided by the marker and the name,
 * never by a clock.
 */
const val KS_STALE_GENERATION_GRACE_MS = 30 * MILLIS_PER_DAY

/**
 * How old the pointer a sync read must be, by the server's clock, before that sync takes up an orphaned generation — one
 * pointed at by nothing and unmarked, a file of which is older than the pointer ("Orphaned generations" under "Stale
 * Generations and Archives" in `docs/sync-architecture.md`). A generation still being created has its pointer write
 * revision-checked right after its check, within one request's time; this wait, far longer than a pointer write may
 * take ([REQUEST_TIMEOUT_MS]: the pointer never gets [CLOUD_TRANSFER_TIMEOUT_MS]), lets such a write land first, so a sync never receives from or marks a generation that is
 * about to become current. Only delays when an orphan's changes reach the other devices: its files stay until a device
 * that received them marks it.
 */
const val KS_ORPHAN_SETTLE_MS = 60 * 60 * 1000L

/**
 * The most files of retired generations and archives one sync deletes; the rest go in later syncs, each taking up
 * where the last one left off ([SYNC_STATE_KS_STALE_DELETE_AFTER]), so a large backlog never holds the sync's mutex
 * for long and files whose delete keeps failing never starve the ones after them.
 */
const val KS_STALE_DELETE_MAX_PER_SYNC = 50

/**
 * The name suffix of a generation's retirement marker, `ks-<gen>-v4-retired.json` or — placed by a reset that
 * replaced `<gen>` by `<new>` — `ks-<gen>-<new>-v4-retired.json` (an earlier build's without the
 * [KS_RETIRED_MARKER_CURRENT_TAG]): an empty file placed once the generation is
 * known never to be pointed at again (replaced by a reset, or a first device's generation that lost the race
 * to create the pointer). It does not match a transport file name, so older versions ignore it, and it is
 * never deleted. See `domain/StaleGenerationCollector`.
 */
const val KS_RETIRED_MARKER_SUFFIX = "-retired.json"

/**
 * The tag before [KS_RETIRED_MARKER_SUFFIX] in the retirement markers this build places, `ks-<gen>-v4-retired.json` and
 * `ks-<gen>-<new>-v4-retired.json`. A build of transport format 4 or later places a marker only where the cloud data may
 * go — after receiving what the generation holds, for a generation it leaves without a reset, or for one a reset
 * discards — so only this form lets a generation's files of that format go. An earlier build cannot read such files
 * (their names carry [TRANSPORT_HASH_HEX_DIGITS]), yet may mark their generation having received nothing from it (it
 * found no pointer, see "Stale Generations and Archives" in `docs/sync-architecture.md`); its form, which it still reads
 * as the only one, may set off a self-repair but never lets those files go. An earlier build does not take this form
 * for a marker, and leaves it alone.
 */
const val KS_RETIRED_MARKER_CURRENT_TAG = "-v4"

/**
 * The name suffix of a **receipt marker**, `ks-<gen>-<into>-<hash>-v4-received.json` (with
 * [KS_RETIRED_MARKER_CURRENT_TAG] before it): placed by a device that received every listed file of `<gen>`, an
 * orphaned generation, and sent what they hold into `<into>`, its current generation ("Orphaned generations" under "Stale
 * Generations and Archives" in `docs/sync-architecture.md`). Its body names the files it received (`<hash>` is its
 * hash) — or a part of them, the device placing one receipt per part so each body stays within
 * [KS_RECEIPT_MARKER_MAX_BYTES] — and it accounts for those alone. It retires `<gen>` only while `<into>` is the generation the pointer names,
 * and only once the receipt markers that count name every listed file of `<gen>` (`domain/StaleCloudFiles`). It does not end in
 * [KS_RETIRED_MARKER_SUFFIX], so an earlier build ignores it; it is never deleted.
 */
const val KS_RECEIPT_MARKER_SUFFIX = "-received.json"

/**
 * The largest receipt marker body ([KS_RECEIPT_MARKER_SUFFIX]) a sync reads; a larger one is taken as naming no file,
 * so it lets nothing go and keeps no generation from being taken up. A device splits the files it received over as
 * many receipt markers as it takes to keep each body within it (`domain/StaleCloudFiles.receiptParts`), so a larger
 * body is only a damaged or foreign one.
 */
const val KS_RECEIPT_MARKER_MAX_BYTES = 16L * 1024 * 1024
const val FEED_TIMEOUT_RETRY_COUNT = 1
const val SYNC_DEBOUNCE_MS = 5_000L

/**
 * Debounce window for a reading-state change (read / unread / star) — see
 * [works.merc.keryx.app.domain.SyncScheduler.scheduleDeferredSync]. Every sync that has something to
 * send uploads a file of its own, so syncing after each article read would leave one file per article.
 */
const val DEFERRED_SYNC_DEBOUNCE_MS = 5 * MILLIS_PER_MINUTE

/** How long after a failed sync it is first tried again by itself; doubled with each retry, up to [SYNC_RETRY_MAX_MS]. */
const val SYNC_RETRY_FIRST_MS = MILLIS_PER_MINUTE

/** The longest wait between two tries of a sync that keeps failing. */
const val SYNC_RETRY_MAX_MS = MILLIS_PER_HOUR

/**
 * How long after the last completed sync (`last_synced_at`) a sync deferred for the network
 * ("Network Gate" in sync-architecture.md) raises a warning in the notification center
 * ([works.merc.keryx.app.core.NotificationText.SyncDeferredLong]). An ordinary deferral clears by
 * itself once the device is back on an unrestricted network; one that lasts this long may mean the
 * device is never on one, and nothing reaches other devices until it is.
 */
const val SYNC_DEFERRAL_WARNING_MS = MILLIS_PER_DAY
const val CONNECTION_TIMEOUT_MS = 10_000L
const val READ_TIMEOUT_SECONDS_DEFAULT = 30
const val MAX_REDIRECTS = 5 // redirect loop guard

/**
 * Max feeds fetched concurrently when many are fetched at once — a refresh's network phase
 * (`FeedRepository.refreshFeeds`) and an OPML import's prefetch (`OpmlImporter`). Bounded so a large
 * subscription list doesn't open an unbounded number of sockets at once; DB writes stay serial.
 */
const val FEED_FETCH_CONCURRENCY = 6

/**
 * How long a refresh leaves a feed's favicon alone after a lookup found none, before looking again.
 * The miss is recorded per feed by `FaviconMissStore` in the device-local settings, so it outlives the
 * process: a site without any favicon isn't re-probed on every refresh or launch, while one that adds
 * a favicon later still gets it.
 */
const val FAVICON_RETRY_INTERVAL_MS = MILLIS_PER_DAY

/** HTTP request timeout for the shared client (distinct from [CONNECTION_TIMEOUT_MS], the connect phase). */
const val REQUEST_TIMEOUT_MS = 60_000L

/**
 * The most time one transfer of a sync data file (a delta, a base, the pre-delta database) may take, instead of
 * [REQUEST_TIMEOUT_MS]: such a file can be hundreds of megabytes, and a transfer cut off on a slow line would be cut off
 * again by every later sync. Bounded all the same, so that a server trickling bytes cannot hold the sync for good.
 */
const val CLOUD_TRANSFER_TIMEOUT_MS = 60 * 60 * 1000L

/**
 * How long a download under [CLOUD_TRANSFER_TIMEOUT_MS] may receive no data at all before it counts as stuck.
 */
const val CLOUD_TRANSFER_STALL_TIMEOUT_MS = 60_000L

/**
 * How long an upload under [CLOUD_TRANSFER_TIMEOUT_MS] may hand no data to the connection — the wait for the answer after
 * its last byte included — before it counts as stuck. Longer than a download's, because the connection takes data in
 * bursts: the HTTP client and the system hold a few megabytes that are still on their way out while nothing more is taken,
 * which on a slow uplink alone takes minutes (4 MB at 14 KB/s in this time).
 */
const val CLOUD_UPLOAD_STALL_TIMEOUT_MS = 5 * 60 * 1000L

/**
 * Per-chunk socket timeout for an in-app update download
 * ([works.merc.keryx.app.data.remote.UpdateDownloader]), which overrides [REQUEST_TIMEOUT_MS] to
 * effectively unlimited for the *whole* request — a 100+ MB asset takes far longer than 60 seconds
 * end to end, but a socket that stops delivering bytes entirely for this long is genuinely stuck.
 */
const val UPDATE_DOWNLOAD_SOCKET_TIMEOUT_MS = 60_000L

/**
 * How often [works.merc.keryx.app.domain.UpdateRepository] re-checks GitHub while it is watching for
 * a release it cannot act on yet — see [UPDATE_RELEASE_WATCH_MAX_ATTEMPTS]. Short because the gap
 * being waited out is itself short: the release workflow publishes the GitHub release first and
 * attaches the built packages a few minutes later, so a check landing in that gap sees a release
 * with no asset for this install form at all.
 *
 * Cheap to poll this often: `ReleaseFeedSource` sends `If-None-Match`, so an unchanged release list
 * costs a bodyless 304, which GitHub does not count against the unauthenticated rate limit. Only
 * the handful of responses that actually carry newly attached assets are full 200s.
 */
const val UPDATE_RELEASE_WATCH_INTERVAL_MS = 30_000L

/**
 * How many [UPDATE_RELEASE_WATCH_INTERVAL_MS] polls that watch lasts before giving up and falling
 * back to the ordinary `updateCheckIntervalHours` schedule — roughly three hours, which covers a CI
 * re-run and a hand-driven release rebuild (unpublish, delete the tag, recreate it).
 *
 * A budget is needed at all because some combinations never get their asset: the release workflow
 * skips `packageMsi` for a pre-release tag, so an MSI install offered a pre-release would otherwise
 * watch forever.
 */
const val UPDATE_RELEASE_WATCH_MAX_ATTEMPTS = 360

/** Clock-skew tolerance for [works.merc.keryx.app.data.cloud.OAuthTokens.isExpired]'s default. */
const val TOKEN_EXPIRY_SKEW_MS = 60_000L

/** How much of a cloud-storage HTTP error body to keep in a log/exception message. */
const val CLOUD_ERROR_BODY_PREVIEW_LENGTH = 200

// --- global_settings keys ---
const val SETTING_READ_TIMEOUT_SECONDS = "read_timeout_seconds"
const val SETTING_CACHE_RETENTION_DAYS = "cache_retention_days"
const val SETTING_ARTICLE_LIST_DEFAULT_UNREAD_ONLY = "article_list_default_unread_only"

const val CACHE_RETENTION_DAYS_DEFAULT = 30

/**
 * Where the Add feed dialog's preview looks for a site's feed on its own when the page the user gave
 * neither is one nor links to one, and the site's top page links to none either
 * (`AddFeedPreviewResolver`). Paths on the same site only, tried at once; the user still picks what to
 * subscribe from what they turn up. Never used by a refresh.
 */
val FEED_GUESS_PATHS = listOf("/feed", "/rss", "/feed.xml", "/rss.xml", "/atom.xml", "/index.xml")

/**
 * How long each request of the Add feed preview's site search ([FEED_GUESS_PATHS], and the site's top
 * page before them) may take, tried once. Shorter than a feed's own read timeout: these addresses are
 * guesses, often answered by nothing at all, and the preview waits for the slowest of them.
 */
const val FEED_GUESS_TIMEOUT_MS = 10_000L

// --- Feed health ---
/**
 * Internal marker written to `feed_fetch_state.last_error` when a feed responds 410 Gone. A fixed sentinel (not
 * a user-facing message and not a raw exception text) so the UI can recognize the state and render
 * its own localized wording. 410 deliberately does not bump `error_count` (it is permanent, not a
 * retry candidate), so this column is the only signal a feed is gone.
 */
const val FEED_ERROR_REASON_GONE = "gone"

// --- Full-text search ---
/**
 * Minimum search term length. Terms at or above [TRIGRAM_MIN_TERM_LENGTH] use the `articles_fts`
 * trigram index; shorter terms (down to this length) fall back to a `LIKE` scan over `articles`
 * (see `FtsSearch`), since the trigram tokenizer indexes no tokens at all below 3 characters.
 */
const val SEARCH_MIN_TERM_LENGTH = 2

/** Minimum term length the `articles_fts` trigram index can match. Shorter terms (down to [SEARCH_MIN_TERM_LENGTH]) use a `LIKE` fallback instead. */
const val TRIGRAM_MIN_TERM_LENGTH = 3

/** Result cap for a search whose terms are all below [TRIGRAM_MIN_TERM_LENGTH] (no FTS rank available, so results are ordered by `published_at` instead). */
const val SEARCH_FALLBACK_RESULT_LIMIT = 200

/**
 * How many article bodies the reader's pager keeps hydrated at once (`HomeViewModel`'s
 * `articleContents`).
 *
 * The pager itself only ever needs three — the page on screen plus the two it keeps composed
 * either side (`beyondViewportPageCount = 1`) — so this is deliberately a few more than that,
 * enough that swiping back and forth over a short run re-uses what is already in hand instead of
 * re-reading it, while still bounding what a long reading session can accumulate.
 */
const val ARTICLE_CONTENT_CACHE_LIMIT = 8

// --- sync_state keys ---
const val SYNC_STATE_LAST_SYNCED_AT = "last_synced_at"

/**
 * Prefix of the keys recording that a feed confirmed in the Apple share extension is subscribed:
 * `shared_subscribed:<inbox entry file name>|<url>` ([works.merc.keryx.app.domain.SharedSubscriptions]).
 * Device-local, and kept across a disconnect (not a `ks_` key).
 */
const val SYNC_STATE_SHARED_SUBSCRIBED_PREFIX = "shared_subscribed:"

/** This device's sync identity in the current generation (a lowercase UUID). */
const val SYNC_STATE_KS_DEVICE_ID = "ks_device_id"

/** The generation this device has joined (a lowercase UUID, named by the pointer). */
const val SYNC_STATE_KS_GENERATION = "ks_generation"

/** The number of the last delta this device committed under [SYNC_STATE_KS_DEVICE_ID]. */
const val SYNC_STATE_KS_LAST_SEQ = "ks_last_seq"

/** The file being sent but not yet committed: `<n>|<name>|<S or empty>|<1 if a full send else 0>`. */
const val SYNC_STATE_KS_ATTEMPT = "ks_attempt"

/**
 * What this build knows of the pointer naming this device's generation: `<format>|<generation>|<rev>` — the transport
 * format of [SYNC_STATE_KS_GENERATION] (the pointer's `format`), that generation, and the revision of the pointer naming
 * it (empty while none is known). Only this build writes it; a record whose generation is not [SYNC_STATE_KS_GENERATION]
 * was left behind by a join an earlier build made, and says nothing. Read through `DeltaSync`, never on its own: see
 * [SYNC_STATE_KS_POINTER_REV_EARLIER].
 */
const val SYNC_STATE_KS_POINTER = "ks_pointer_record"

/**
 * The key an earlier build (transport format 3) records the pointer's revision under, and takes as known without
 * downloading the pointer. This build writes it only for a format-3 pointer, mirroring [SYNC_STATE_KS_POINTER], and
 * removes it otherwise: were a format-4 pointer's revision there, an earlier build run on this device again would take
 * the pointer as read, never meet its newer format, and send into the format-4 generation. Found here without its
 * mirror, it is an earlier build's record: its revision is used, its format unknown.
 */
const val SYNC_STATE_KS_POINTER_REV_EARLIER = "ks_pointer_rev"

/**
 * The reservation (`CloudStorage.reserveCreate`) a create-only pointer write is made under, recorded before the write
 * and kept until its outcome is known: so a write that reached the cloud with its response lost is still found by it
 * when a name lookup misses the pointer. Unlike [SYNC_STATE_KS_POINTER]'s revision, it says nothing about the pointer having
 * named this device's generation.
 */
const val SYNC_STATE_KS_POINTER_PENDING = "ks_pointer_pending"

/**
 * The server's time of the listing this device last completed a receive from, as `<generation>|<device id>|<Unix millis>`:
 * it counts only for that generation and identity, since an earlier build's join does not remove it.
 */
const val SYNC_STATE_KS_RECEIVED_SERVER_AT = "ks_received_server_at"

/**
 * The generation and identity (`<generation>|<device id>`) under which this device has queued once the feed identity edges an
 * earlier build may have left unsent (`DeltaExportSql.edgeStatements`).
 */
const val SYNC_STATE_KS_CATCH_UP_QUEUED = "ks_catch_up_queued"

/**
 * The rows this device's sends left out because their feed or tag was not here (JSON; `DeltaExportSql.LeftOut`), to be sent
 * once it is.
 */
const val SYNC_STATE_KS_LEFT_OUT = "ks_left_out"

/**
 * When the first try of the reset under way was made (Unix millis, this device's clock), until one succeeds: a reset sends
 * the bodies held here anew, and a later try takes over the body files made since.
 */
const val SYNC_STATE_KS_RESET_SINCE = "ks_reset_since"

/**
 * The key an earlier build records the end of its last receive under, by the device's own clock — which proves nothing
 * once that clock was set. Never read here, and removed when [SYNC_STATE_KS_RECEIVED_SERVER_AT] is written.
 */
const val SYNC_STATE_KS_RECEIVED_AT_EARLIER = "ks_received_at"

/**
 * How many body files a sync may fail to download, save or check before it takes the next ones to fail as well and downloads
 * no more of them.
 * Looking for places, it may be refused as many bases and segments, counted on their own: body files refused at every sync
 * must not keep the places of other bodies from being found.
 */
const val KS_BODY_FETCH_MAX_REFUSED = 3

/**
 * The names (comma-separated) of the bases and segments whose body places this device has read again for a body it had no place
 * for (`domain/DeltaSync.rereadBodyLocations`), so each is read for that at most once: every listed one, and the last
 * [KS_BODY_PLACES_READ_UNLISTED_MAX] the listing did not show.
 */
const val SYNC_STATE_KS_BODY_PLACES_READ = "ks_body_places_read"

/**
 * The generations (comma-separated) this device has left for new ones of its own that no pointer is known to name yet
 * (`domain/DeltaSync.join`): a try to replace the cloud's data that stopped halfway leaves it in one nobody else is in, and the
 * others go on moving bodies between files in those left (`domain/DeltaSync.refreshBodyLocations`).
 */
const val SYNC_STATE_KS_BODY_PLACES_IN = "ks_body_places_in"

/** How many names no listing shows any more [SYNC_STATE_KS_BODY_PLACES_READ] keeps; one dropped is only read once more. */
const val KS_BODY_PLACES_READ_UNLISTED_MAX = 100

/**
 * The listed body files that failed their check, or are of a format only a newer version reads (JSON; see
 * `domain/UnusableBodyFiles`): a sync does not download them again for [UNUSABLE_BODY_FILE_RETRY_MS]. Decides nothing else;
 * above all it does not make a body lost.
 */
const val SYNC_STATE_KS_UNUSABLE_BODY_FILES = "ks_unusable_body_files"

/** How long [SYNC_STATE_KS_UNUSABLE_BODY_FILES] keeps a sync from trying the same copy of a body file again. */
const val UNUSABLE_BODY_FILE_RETRY_MS = 24L * 60 * 60 * 1000

/** What this device knows of the bases of its generation (JSON; see `domain/SyncBaseCache`). */
const val SYNC_STATE_KS_BASES = "ks_bases"

/** The files of its generation this device has seen named by no base, and the bases it has seen (JSON; see `domain/UnreferencedFiles`). */
const val SYNC_STATE_KS_UNREFERENCED = "ks_unreferenced"

/** How many articles the segments held when this device last wrote all of them anew ([KS_REWRITE_ROWS_FACTOR]). */
const val SYNC_STATE_KS_REWRITTEN_ROWS = "ks_rewritten_rows"

/**
 * The body files (comma-separated) that bases name and that are gone, whose bodies this device has put into others as far
 * as they could be had, so that it does that once for each.
 */
const val SYNC_STATE_KS_LOST_BODY_FILES = "ks_lost_body_files"

/** The files of a generation being left, or already left, whose download failed (JSON; see `domain/FailedDownloads`). */
const val SYNC_STATE_KS_FAILED_DOWNLOADS = "ks_failed_downloads"

/**
 * The server's time of the listing since which changes this device has merged are in no file of its generation any more
 * (`DeltaSync.changesAreLost`). Dropped as soon as a listing shows them all again.
 */
const val SYNC_STATE_KS_CHANGES_LOST_SINCE = "ks_changes_lost_since"

/**
 * The deltas this device has merged that a listing showed no more while no base was known to have folded them: comma-separated file
 * names. `DeltaSync.changesAreLost` looks them up before it takes their changes for lost.
 */
const val SYNC_STATE_KS_UNLISTED_DELTAS = "ks_unlisted_deltas"

/** What tells this device that the changes it has merged are in the cloud still (JSON; see `domain/MergedEvidence`). */
const val SYNC_STATE_KS_MERGED_EVIDENCE = "ks_merged_evidence"

/**
 * The files with changes this device has merged that were found gone, nothing telling it that the changes are in another still, each
 * with the server's time of that, and whether it is a base that is there without a segment (JSON; `DeltaSync.changesAreUnproven`). Apart from [SYNC_STATE_KS_CHANGES_LOST_SINCE]: a loss found later must wait its own time.
 */
const val SYNC_STATE_KS_CHANGES_UNPROVEN_SINCE = "ks_changes_unproven_since"

/**
 * That this device downloads what it will receive once it rejoins its generation, and from when on it tries again after a failure
 * (JSON; `DeltaSync.prepareRejoin`). The downloads stay in the cache meanwhile.
 */
const val SYNC_STATE_KS_REJOIN_PREPARING = "ks_rejoin_preparing"

/**
 * The generation this device set out to replace since it no longer holds everything (`DeltaSync.repairRetiredGeneration`), until the
 * pointer names another or this device has received from it again. Should it be stopped in between, it joins that generation again,
 * and nothing there tells it to go on, unlike a retirement marker.
 */
const val SYNC_STATE_KS_REPLACING = "ks_replacing"

/**
 * What the fold that recorded [SYNC_STATE_KS_LOST_BODY_FILES] searched for their texts (JSON; see `domain/BodySearch`): only of a
 * delta or base among those is it known that it tells of no text still missing.
 */
const val SYNC_STATE_KS_LOST_BODIES_SEARCHED = "ks_lost_bodies_searched"

/**
 * For each of this device's own delta names in `sync_applied`, the latest server-side modification time a listing
 * showed it with, or `null` once one showed it without a time (JSON; see `domain/OwnListedRecord`): what decides when the name may leave `sync_applied`, by the same
 * server-time rule step 2's clone detection judges a listed file by.
 */
const val SYNC_STATE_KS_OWN_LISTED = "ks_own_listed"

/**
 * The exact name (hash included) of every file this device has uploaded in its current generation, one per line: step
 * 2's clone detection never takes a listed file of one of these names for a clone's, whatever `sync_applied` still
 * holds. A join clears it, and its `ks_` prefix clears it on a disconnect; it grows by one name per send until then.
 */
const val SYNC_STATE_KS_OWN_WRITTEN = "ks_own_written"

/**
 * A reset's retirement whose pointer write has not been seen to win yet, `"<old>|<new>"`: recorded before the
 * reset replaces the pointer, and moved to [SYNC_STATE_KS_RETIRE_CONFIRMED] once the write is known to have won —
 * it succeeded, a later sync reads the pointer naming `<new>`, or this device's next reset replaces `<new>` itself.
 * Otherwise a later sync clears it, marking nothing (see `domain/StaleGenerationCollector`). A move from transport
 * format 3, and a self-repair, record `"<old>|<new>|received"`: once its write is known to have won it moves to
 * [SYNC_STATE_KS_RETIRE_AFTER_RECEIVE] instead, the old generation waiting for this device's receipt marker. Its `ks_` prefix
 * clears it on a disconnect, which only leaves the old generation unmarked — never deletes anything.
 */
const val SYNC_STATE_KS_RETIRE_PENDING = "ks_retire_pending"

/**
 * Retirements whose pointer write is known to have won and whose marker is not placed yet: comma-separated
 * `"<old>|<new>"` pairs, each removed once `ks-<old>-<new>-v4-retired.json` is placed. Every sync retries each one, with
 * no winner to check, so a later reset overwriting [SYNC_STATE_KS_RETIRE_PENDING] never loses one (see
 * `domain/StaleGenerationCollector`). Its `ks_` prefix clears it on a disconnect, which only leaves those
 * generations unmarked — never deletes anything.
 */
const val SYNC_STATE_KS_RETIRE_CONFIRMED = "ks_retire_confirmed"

/**
 * A move from transport format 3, or a self-repair, whose pointer write is known to have won, but whose old generation is retired by this
 * device's receipt marker (`ks-<old>-<into>-<hash>-v4-received.json`) rather than a retirement marker: comma-separated
 * `"<old>|<new>"` pairs. The receipt is placed — and the pair removed once every part of it is — after a sync's send into
 * `<into>`, once this device's trailing-receive record ([SYNC_STATE_KS_TRAILING_RECEIVE]) shows every file the listing
 * shows of `<old>` seen, none awaiting an update and no other unseen copy recorded; it counts only while the pointer
 * names `<into>`. While the pair is kept, this device does not take `<old>` up as an orphaned generation. A join of
 * `<old>`, and the end of receiving from it, drop the pair without a receipt (see `domain/StaleGenerationCollector`). [SYNC_STATE_KS_RETIRE_PENDING] carries a third field,
 * `received`, for such a move or repair until its write is known to have won. Its `ks_` prefix clears it on a disconnect, which
 * only leaves the generation unmarked — never deletes anything.
 */
const val SYNC_STATE_KS_RETIRE_AFTER_RECEIVE = "ks_retire_after_receive"

/**
 * Generations this device created and then lost the pointer write for — a first device's creation, or a
 * reset's replacement — or left with no pointer ever having named them: comma-separated ids, added before the
 * marker is tried and removed only once it is placed, this device has left the generation and the pointer a sync
 * read does not name it. Every sync retries the marker for each one, this device never points at a generation listed
 * here again, and a sync whose pointer names one repairs it (see `domain/StaleGenerationCollector`). Its `ks_` prefix
 * clears it on a disconnect, which only leaves those generations unmarked — never deletes anything.
 */
const val SYNC_STATE_KS_RETIRE_LOST = "ks_retire_lost"

/**
 * The generations of [SYNC_STATE_KS_RETIRE_LOST] this device left after receiving from them, retired by this device's
 * receipt marker (`ks-<gen>-<into>-<hash>-v4-received.json`) rather than a retirement marker: comma-separated ids.
 * Recorded together with [SYNC_STATE_KS_RETIRE_LOST], before the join that leaves the generation; every sync's retry of
 * the lost generations' markers skips them. The receipt is placed after a sync's send into `<into>`, the generation the
 * pointer names, once every file the listing shows of the generation has been received; it counts only while the
 * pointer names `<into>`, so a send into a generation a reset discarded never lets the generation go. Once every part of
 * it is placed the generation is removed here and from [SYNC_STATE_KS_RETIRE_LOST] in one transaction; until then the
 * pointer naming it is repaired and this device does not take it up as an orphaned generation. Kept while this device is
 * in the generation again (a pointer naming it once more); removed without a receipt once this device no longer
 * receives from it (see `domain/StaleGenerationCollector`). Its `ks_` prefix clears it on a disconnect, which only leaves
 * those generations unmarked — never deletes anything.
 */
const val SYNC_STATE_KS_RETIRE_LOST_AFTER_SEND = "ks_retire_lost_after_send"

/**
 * The name of the stale cloud file a sync last tried to delete, successfully or not: the next sync's deletions start
 * at the first name that sorts after it and wrap around to the start, so with more files to delete than
 * [KS_STALE_DELETE_MAX_PER_SYNC] the ones at the start of the order — deletes that keep failing, say — never keep
 * the rest from their turn (see `domain/StaleCloudFiles.deletable`). A name no longer among the files to delete still
 * orders the rest. Its `ks_` prefix clears it on a disconnect, which only restarts the order — never deletes anything.
 */
const val SYNC_STATE_KS_STALE_DELETE_AFTER = "ks_stale_delete_after"

/**
 * The generations this device left after receiving from them ("Never pointed at again"), each with the names of its
 * transport files this device has already seen (JSON, `domain/TrailingReceiveRecord`). Every later sync goes on
 * receiving what is listed there and not yet seen (the trailing receive, `domain/DeltaSync`), so a delta that reached
 * the generation after this device left it — or that the listing it left by did not show — still reaches the new
 * generation, and keeps that generation's files from its own deletion. Started by the join that leaves the generation
 * — or, for an orphaned generation (pointed at by nothing and unmarked, "Orphaned generations" under "Stale Generations
 * and Archives"), by the sync whose listing shows it — ended once the generation's files may be deleted and nothing
 * listed is left to receive, or when the device joins that generation. Its `ks_` prefix clears it on a disconnect.
 */
const val SYNC_STATE_KS_TRAILING_RECEIVE = "ks_trailing_receive"

/**
 * The copies of this device's own generation's files that the receive before leaving it learned of (JSON,
 * `domain/TrailingReceiveRecord`: the generation and, per file name, the copies' revisions, with the transport schema
 * version of each file awaiting an update): every listing entry of each listed file it had not merged, before any
 * download, and every copy a download's fallback by name reached — before its contents are requested — or a failed
 * download's lookup by name found, so an attempt that fails or stops keeps them: the next attempt asks after them before
 * taking a file as gone, and the join that leaves the generation moves those of every file not settled into
 * [SYNC_STATE_KS_TRAILING_RECEIVE]. A join of a generation [SYNC_STATE_KS_TRAILING_RECEIVE] records fills it with what
 * that record held for the generation's unseen files, and while this device is back in that generation its ordinary
 * receive, and compaction's downloads, add the copies of every file named here the same way. Cleared by a join of another
 * generation (a rejoin of the same generation after a clone was detected keeps it); one naming another generation than
 * the own is ignored. Its `ks_` prefix clears it on a disconnect.
 */
const val SYNC_STATE_KS_DEPARTURE_COPIES = "ks_departure_copies"

/**
 * Present from the commit of a merge or of stored bodies — written in that transaction, which counts its value up
 * (`MARK_INDEX_PENDING_SQL`) — until the search
 * index has caught up with it (`FtsManager.indexMissing()`), so an indexing failure after the commit is
 * retried by the next sync even when it has nothing to merge. No `ks_` prefix: the work belongs to the
 * local search index and survives a disconnect.
 */
const val SYNC_STATE_INDEX_PENDING = "sync_index_pending"

/**
 * The revision of the stub at [CLOUD_DB_GZ_PATH] this device placed or last saw; any other revision
 * there means an older build wrote a full database, which the legacy watch absorbs.
 */
const val SYNC_STATE_KS_LEGACY_STUB_REV = "ks_legacy_stub_rev"

// --- Window / pane sizing (desktop) ---
const val WINDOW_DEFAULT_WIDTH = 1280
const val WINDOW_DEFAULT_HEIGHT = 800
const val WINDOW_MIN_HEIGHT = 400
const val FEED_LIST_PANE_WIDTH_DEFAULT = 260
const val ARTICLE_LIST_PANE_WIDTH_DEFAULT = 360
const val FEED_LIST_PANE_MIN_WIDTH = 180
const val FEED_LIST_PANE_MAX_WIDTH = 480
const val ARTICLE_LIST_PANE_MIN_WIDTH = 240
const val ARTICLE_LIST_PANE_MAX_WIDTH = 600
const val DETAIL_PANE_MIN_WIDTH = 280

/** End inset (Dp) reserved on the right side of a [ModalDrawerSheet] so the scrim remains visible. */
const val DRAWER_SHEET_END_INSET = 56

/** Width of a [works.merc.keryx.app.ui.home.ResizableDivider] between two panes. */
const val PANE_DIVIDER_WIDTH = 8

/**
 * Minimum width at which all three home panes (feed list / article list / article detail) belong
 * side by side — the two resizable panes at their **default** widths, plus the article reader's
 * own minimum, plus one divider between each pair.
 * [works.merc.keryx.app.ui.home.paneLayoutFor] resolves to
 * [works.merc.keryx.app.ui.home.PaneLayout.Triple] at or above this width, [DUAL_PANE_MIN_WIDTH]
 * up to it, and [works.merc.keryx.app.ui.home.PaneLayout.Single] below that.
 *
 * Deliberately the sum of the *default* widths rather than of [FEED_LIST_PANE_MIN_WIDTH] /
 * [ARTICLE_LIST_PANE_MIN_WIDTH], which is what this used to be: the minimums answer "do three
 * panes fit", not "is the result worth reading". At the pane-minimum sum, an Android tablet held
 * in portrait (800dp on a 2560x1600 panel) put all three panes on their floors at once — 214 /
 * 290 / 280 — wrapping a headline over six lines in the reader. The minimums still govern how far
 * a drag may shrink a pane and [works.merc.keryx.app.ui.home.triplePaneWidths]' own floor; they
 * just no longer decide how many panes a width is worth.
 *
 * The distinction matters most where the user cannot resolve it themselves: on a touch-primary
 * platform `ResizableDivider` renders as a static line with no drag affordance at all (see its own
 * KDoc), so the default widths *are* the widths the panes get, with no way to widen them.
 *
 * [WINDOW_MIN_WIDTH] is deliberately `>=` this value: the article reader's WebView must stay
 * composed for the pane's whole lifetime (see `ArticleDetailPane`'s KDoc and "Article Reader
 * (native WebView)" in `docs/app-architecture.md`), so the desktop window — which can never narrow below [WINDOW_MIN_WIDTH] — must never resolve to
 * anything but [works.merc.keryx.app.ui.home.PaneLayout.Triple]. `HomePaneLayoutTest`
 * pins this at [WINDOW_MIN_WIDTH].
 */
const val TRIPLE_PANE_MIN_WIDTH =
    FEED_LIST_PANE_WIDTH_DEFAULT + ARTICLE_LIST_PANE_WIDTH_DEFAULT + DETAIL_PANE_MIN_WIDTH + PANE_DIVIDER_WIDTH * 2

/** Minimum width at which the article list and article detail panes fit side by side (see
 * [TRIPLE_PANE_MIN_WIDTH]). */
const val DUAL_PANE_MIN_WIDTH = ARTICLE_LIST_PANE_MIN_WIDTH + DETAIL_PANE_MIN_WIDTH + PANE_DIVIDER_WIDTH

/** Must be `>= TRIPLE_PANE_MIN_WIDTH` — see [TRIPLE_PANE_MIN_WIDTH]'s KDoc. */
const val WINDOW_MIN_WIDTH = 920

/**
 * How long a newly selected article's body lookup may take before the reader shows the article's
 * header (from its list row) in place of the previous article. Long enough that an ordinary
 * millisecond-scale lookup goes straight to the full article — one document load, never a header
 * followed by a second load — and short enough that a lookup stuck behind a write lock (a sync
 * merge, an FTS rebuild) shows the new article at once rather than after the busy_timeout.
 */
const val READER_HEADER_FIRST_GRACE_MS = 50L

/**
 * How long an article whose text is not on this device stays selected before the text is fetched, so moving through the
 * list with a held key does not start a download for each article passed.
 */
const val OPENED_BODY_FETCH_DELAY_MS = 200L

/**
 * How long to wait before reading the row of an article whose text is awaited again, once reading it failed (a merge holding
 * the database, say); doubled after each further failure up to [OPENED_BODY_REREAD_MAX_MS].
 */
const val OPENED_BODY_REREAD_INITIAL_MS = 1_000L

/** The longest wait of [OPENED_BODY_REREAD_INITIAL_MS]. */
const val OPENED_BODY_REREAD_MAX_MS = 30_000L

/**
 * How long the article reader's document may take to parse before the reader shows its loading
 * indicator — see `presentation/article/ReaderLoadingIndicator`. Short enough that a slow network
 * gets visible feedback, long enough that an ordinary load never flashes the bar.
 */
const val READER_LOADING_INDICATOR_DELAY_MS = 300L

/**
 * How long the article reader waits for an article's header-only document to paint before it loads
 * the full document anyway — see `presentation/article/ReaderHeaderBeforeBody`. The header has no
 * feed content, so it normally paints within a few frames; this only bounds a header that never
 * reports (a lost load, a stalled web view, a view that went out of sight, where no animation frame
 * runs), so the article itself is never held back for long.
 */
const val READER_HEADER_PAINT_TIMEOUT_MS = 2_000L

/** Debounce for re-running search as the user types, so every keystroke doesn't trigger an FTS query. */
const val SEARCH_DEBOUNCE_MS = 250L

/** Debounce for persisting a pane's width to disk while it's being dragged. */
const val PANE_WIDTH_PERSIST_DEBOUNCE_MS = 500L

/** Debounce for persisting window size/position/placement while resized/moved/(un)maximized, so a
 * transient mid-transition value (e.g. while animating into fullscreen) isn't the one saved. */
const val WINDOW_STATE_PERSIST_DEBOUNCE_MS = 500L

// How long after a new-article notification is sent onTrayAction still treats a click as an
// activation rather than a deliberate hide - see tray/TrayActionPolicy.kt.
const val TRAY_ACTION_NOTIFICATION_RECENCY_MS = 5_000L


// --- Dropbox OAuth endpoints ---
const val DROPBOX_AUTHORIZE_ENDPOINT = "https://www.dropbox.com/oauth2/authorize"
const val DROPBOX_TOKEN_ENDPOINT = "https://api.dropboxapi.com/oauth2/token"
const val DROPBOX_REVOKE_ENDPOINT = "https://api.dropboxapi.com/2/auth/token/revoke"

// --- Google (Drive) OAuth endpoints ---
const val GOOGLE_AUTHORIZE_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth"
const val GOOGLE_TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
const val GOOGLE_REVOKE_ENDPOINT = "https://oauth2.googleapis.com/revoke"

/** Google Drive "application data" hidden folder scope — the closest analog to Dropbox's app folder. */
const val GOOGLE_DRIVE_APPDATA_SCOPE = "https://www.googleapis.com/auth/drive.appdata"

// --- OneDrive (Microsoft Identity platform / Graph) endpoints ---
// The tenant segment MUST stay `consumers`, not `common`. The Azure app registration is a
// "Personal Microsoft accounts only" one (see docs/build.md), i.e. signInAudience = Consumer, and
// Microsoft rejects that audience on `/common` outright: "The request is not valid for the
// application's 'userAudience' configuration. In order to use /common/ endpoint, the application
// must not be configured with 'Consumer' as the user audience." That rejection arrives only after
// the user has entered their address (the authorize page itself still renders), so it surfaces as
// a generic "authentication failed" rather than an obvious misconfiguration.
//
// Widening the registration to work/school accounts is not the fix: `Files.ReadWrite.AppFolder`
// (ONEDRIVE_SCOPES below) is a personal-account-only Graph permission, so an organizational
// account would force a far broader scope such as Files.ReadWrite(.All) over the user's whole
// drive — against the privacy stance in docs/external-spec.md. OneDrive sync is therefore
// personal-Microsoft-account-only by design; see docs/sync-architecture.md.
const val ONEDRIVE_AUTHORIZE_ENDPOINT = "https://login.microsoftonline.com/consumers/oauth2/v2.0/authorize"
const val ONEDRIVE_TOKEN_ENDPOINT = "https://login.microsoftonline.com/consumers/oauth2/v2.0/token"
const val ONEDRIVE_GRAPH_BASE = "https://graph.microsoft.com/v1.0"

/**
 * OneDrive scopes. `Files.ReadWrite.AppFolder` grants access only to the app's hidden special
 * folder (`/me/drive/special/approot`) — the analog of Dropbox's app folder / Drive's appDataFolder.
 * `offline_access` is required to receive a refresh token. Microsoft has no standard OAuth token
 * revocation endpoint, so there is no revoke constant.
 */
const val ONEDRIVE_SCOPES = "Files.ReadWrite.AppFolder offline_access"

// --- OAuth connect flow ---
/** Custom URI redirect for providers that accept an arbitrary scheme (Dropbox). Google uses loopback. */
const val OAUTH_CUSTOM_URI_REDIRECT = "keryx://oauth2/callback"

/** How long the interactive connect flow waits for the browser redirect before timing out. */
const val OAUTH_CONNECT_TIMEOUT_MS = 3 * MILLIS_PER_MINUTE

/**
 * How long Nextcloud's Login Flow v2 waits for the user to finish signing in — the lifetime the
 * server gives a login request, after which polling it can no longer succeed.
 */
const val NEXTCLOUD_LOGIN_TIMEOUT_MS = 20 * MILLIS_PER_MINUTE

/** How often Login Flow v2 asks the server whether the user has signed in yet. */
const val NEXTCLOUD_LOGIN_POLL_INTERVAL_MS = MILLIS_PER_SECOND
