package works.merc.keryx.app.core

/**
 * Base type for all expected errors carried by [Result].
 */
sealed class KeryxException(message: String) : Exception(message) {
    // Guaranteed non-null message (Throwable.message is nullable).
    val messageText: String get() = message ?: this::class.simpleName.orEmpty()
}

// --- Network / feed ---

/**
 * A fetch that failed other than by a timeout or a 404/410. [noResponse] is true when the request
 * never got a response at all (unreachable host, refused connection, TLS failure) — unlike an HTTP
 * error status or a malformed redirect, the device itself may be offline.
 */
class FeedFetchException(
    message: String,
    val statusCode: Int? = null,
    val noResponse: Boolean = false,
) : KeryxException(message)

/**
 * The response could not be read as a feed. [notAFeed] is true when it is an HTML page — a web page
 * rather than a feed that is broken. [pageUrl] is the URL of that response once redirects were
 * followed (the page actually fetched), or `null` where it is not known.
 */
class FeedParseException(
    message: String,
    val notAFeed: Boolean = false,
    val pageUrl: String? = null,
) : KeryxException(message)

/**
 * The add-feed preview was given a page that is no feed and links to none, and found no feed on its
 * site either: neither its top page nor the usual feed addresses there (`AddFeedPreviewResolver`).
 */
class NoFeedOnSiteException : KeryxException("No feed found on the site")

/** The URL pointed at an HTML page that advertises one or more feeds. */
class FeedDiscoveryException(val candidates: List<DiscoveredFeedLink>) :
    KeryxException("Feed links found on page")

class FeedTimeoutException : KeryxException("Feed request timed out")

/** 404 (not found) or 410 (gone, when [isGone] is true). */
class FeedNotFoundException(message: String, val isGone: Boolean = false) : KeryxException(message)

// --- Sync / cloud ---

class CloudAuthException(message: String) : KeryxException(message)

open class CloudStorageException(message: String) : KeryxException(message)

/**
 * The cloud storage has no room left for the write (Google Drive's 403 `storageQuotaExceeded`,
 * Dropbox's 409 `insufficient_space`, a 507 from OneDrive or Nextcloud). A storage error of its own
 * because its next step differs — free up space, not "try again later" or "reconnect". Dropbox reports
 * it with the same status as a lost write guard (`path/conflict`), so it is told apart by its error tag
 * and never mistaken for a conflict.
 */
class CloudStorageFullException(message: String) : CloudStorageException(message)

/**
 * A cloud file is larger than this device downloads (`MAX_SYNC_DB_SIZE_BYTES`). To the user an ordinary storage error; told
 * apart so a reset can archive such a pre-delta file without downloading it (`domain/LegacyCloudFile`).
 *
 * @property rev The revision of the file being downloaded, where the provider can tell it from others of its name.
 */
class CloudDownloadTooLargeException(message: String, val rev: String? = null) : CloudStorageException(message)

/**
 * A download could not be written, unpacked or checked on this device (a full disk, say), however well the connection does. To the user of a sync
 * an ordinary storage error; told apart so that fetching an opened article's text does not blame the connection
 * (`domain/BodyFetcher`), and a sound file is never counted as one that cannot be had (`domain/FailedDownloads`).
 */
internal class CloudDownloadNotSavedException(message: String) : CloudStorageException(message)

/**
 * The provider asked the app to slow down (HTTP 429, a 503 with `Retry-After`, Google Drive's 403
 * rate-limit reasons). A marker used only inside `data/cloud`: `withCloudCredential` waits
 * [retryAfterMs] (or backs off when it is `null`) and runs the operation again, and once it gives
 * up it reports a plain [CloudStorageException] instead, so this type never leaves that layer.
 */
internal class CloudRateLimitedException(message: String, val retryAfterMs: Long?) : CloudStorageException(message)

/**
 * A failure that may pass if tried again shortly — a dropped connection, a timeout, a 408 or a 5xx
 * without `Retry-After`. A marker used only inside `data/cloud`: `withCloudCredential` runs a *read*
 * again a few times on it (a write may already have been carried out, so it is never retried), and
 * otherwise, or once it gives up, reports a plain [CloudStorageException], so this type never leaves
 * that layer.
 */
internal class CloudTransientException(message: String) : CloudStorageException(message)

/** Dropbox rev mismatch — another device wrote first. Retried internally. */
class SyncConflictException : KeryxException("Sync conflict detected")

class SchemaVersionException(val localVersion: Long, val cloudVersion: Long) :
    KeryxException("Schema version mismatch")

/**
 * The cloud sync DB cannot be used: it is corrupt (not a valid SQLite file / malformed), its
 * schema is incompatible with this app (foreign/legacy layout), or its data violates this app's
 * schema constraints (a UNIQUE/NOT NULL/FOREIGN KEY violation the cloud DB's own — laxer — schema
 * allowed). Permanent — retrying will not help; the user must reset (archive and recreate) the
 * cloud sync data.
 */
class CloudDataIncompatibleException(message: String) : KeryxException(message)

/** Why a Nextcloud server address the user entered cannot be connected to. */
enum class NextcloudServerProblem {
    /** The address names a scheme other than `https` (plain `http://` included). */
    HTTPS_REQUIRED,

    /** The address is malformed, or nothing at it answers as an installed Nextcloud server. */
    NOT_NEXTCLOUD,

    /** The request got no response at all (offline, DNS failure, refused or untrusted TLS, timeout). */
    UNREACHABLE,
}

/**
 * A Nextcloud server address was rejected before any sign-in started — see [problem]. Raised by the
 * address normalization and the `status.php` probe that the connect dialog runs.
 */
class NextcloudServerException(val problem: NextcloudServerProblem, message: String) : KeryxException(message)

// --- Update ---

/** Which step of an in-app update ([works.merc.keryx.app.domain.UpdateRepository]) failed. */
enum class UpdateStage { CHECK, DOWNLOAD, VERIFY, INSTALL }

/** An in-app update failed at [stage]. Never auto-retried and never sent to the notification
 * center — the Updates settings tab shows it inline (a "Retry" button), the same restrained
 * treatment [works.merc.keryx.app.domain.NotificationCenter] already gives [SyncConflictException]. */
class UpdateException(val stage: UpdateStage, message: String) : KeryxException(message)

enum class DiscoveredFeedType { Rss, Atom }

/** A feed link discovered on an HTML page during subscription. */
data class DiscoveredFeedLink(val url: String, val title: String? = null, val type: DiscoveredFeedType? = null)
