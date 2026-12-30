package works.merc.keryx.app.data.cloud

import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.datetime.format.DateTimeComponents
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import works.merc.keryx.app.core.CLOUD_ERROR_BODY_PREVIEW_LENGTH
import works.merc.keryx.app.core.CLOUD_RETRY_BACKOFF_MS
import works.merc.keryx.app.core.CLOUD_RETRY_JITTER_MS
import works.merc.keryx.app.core.CLOUD_RATE_LIMIT_MAX_RETRIES
import works.merc.keryx.app.core.CLOUD_RATE_LIMIT_MAX_WAIT_MS
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CLOUD_TRANSIENT_MAX_RETRIES
import works.merc.keryx.app.core.CLOUD_TRANSIENT_RETRY_BUDGET_MS
import works.merc.keryx.app.core.CloudDownloadNotSavedException
import works.merc.keryx.app.core.CloudDownloadTooLargeException
import works.merc.keryx.app.core.CloudRateLimitedException
import works.merc.keryx.app.core.CloudTransientException
import works.merc.keryx.app.core.CloudStorageFullException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SyncConflictException
import kotlin.random.Random
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import kotlin.time.TimeSource

/**
 * A cloud file's revision, without its contents.
 *
 * Every provider already returns this in the same metadata request that answers "does the file
 * exist" (Dropbox's `get_metadata`, Drive's name lookup, Graph's item GET), so carrying the rev
 * out of that call costs no extra round trip — and lets `SyncRepository` recognise a cloud file
 * it has already merged and skip downloading it again.
 */
class CloudFileMeta(val rev: String)

/** What [CloudStorage.createReserved] did. */
sealed interface ReservedCreate {
    /** The file is created under the reservation; [meta] is the revision this write produced. */
    class Created(val meta: CloudFileMeta) : ReservedCreate

    /**
     * The reservation is in use already: a create under it reached the server before — perhaps the very create whose
     * outcome the caller is settling — whether or not that file still exists. Nothing was created.
     */
    data object ReservationUsed : ReservedCreate
}

/**
 * One file in the app's sync folder, as [CloudStorage.list] reports it.
 *
 * @property name The file's basename, with no leading slash (`keryx-sync.json`, …).
 * @property rev The file's revision, in the same format [CloudStorage.metadata] and
 *   [CloudStorage.upload] report for it (Dropbox `rev`; Google Drive `<id>:<version>`; OneDrive
 *   DriveItem `eTag`; Nextcloud WebDAV `ETag`, quotes included).
 * @property size The file's size in bytes.
 * @property serverAgeMillis How long ago the server last modified the file, by the server's own clock:
 *   the listing page's HTTP `Date` (the server's current time) minus the file's server-side
 *   modification time (Dropbox `server_modified`, Google Drive `modifiedTime`, OneDrive
 *   `lastModifiedDateTime`, Nextcloud `getlastmodified`). No upload sends a client-side time, so both
 *   are the server's. `null` when either is missing or cannot be read — a caller must then treat the
 *   file's age as unknown (see [serverAgeMillis]).
 * @property serverModifiedMillis The file's server-side modification time itself (the same field
 *   [serverAgeMillis] is computed from), as Unix millis by the server's clock. `null` when missing or
 *   unreadable. Together with [serverAgeMillis] it gives the server's time of the listing
 *   (`serverModifiedMillis + serverAgeMillis`); how the sync uses that time (dating a base it folds, among
 *   others) is decided in the domain layer — see `works.merc.keryx.app.domain.listingServerNow`.
 */
data class CloudFileEntry(
    val name: String,
    val rev: String,
    val size: Long,
    val serverAgeMillis: Long? = null,
    val serverModifiedMillis: Long? = null,
)

/**
 * A server timestamp as Unix millis: an HTTP `Date` or a WebDAV `getlastmodified` (RFC 1123, always with a
 * comma), or an ISO 8601 instant (Dropbox, Google Drive, OneDrive). Strict — one parser per form, so a
 * listing of many files throws nothing per entry. `null` when [raw] is missing or unreadable.
 */
@OptIn(ExperimentalTime::class)
internal fun parseServerTime(raw: String?): Long? {
    val s = raw?.trim().orEmpty()
    if (s.isEmpty()) return null
    return try {
        if (',' in s) {
            DateTimeComponents.Formats.RFC_1123.parse(s).toInstantUsingOffset().toEpochMilliseconds()
        } else {
            Instant.parse(s).toEpochMilliseconds()
        }
    } catch (_: IllegalArgumentException) {
        null
    }
}

/**
 * A listed file's age by the server's clock ([CloudFileEntry.serverAgeMillis]): [serverNowMillis] (the listing
 * page's HTTP `Date`, parsed once per page with [parseServerTime]) minus [modified] (the file's server-side
 * modification time). `null` when either is missing or unreadable.
 */
internal fun ageByServerClock(serverNowMillis: Long?, modified: String?): Long? {
    val now = serverNowMillis ?: return null
    val then = parseServerTime(modified) ?: return null
    return now - then
}

/** This listing response's HTTP `Date` header (the server's current time), parsed once for the whole page. */
internal fun HttpResponse.serverNowMillis(): Long? = parseServerTime(headers[HttpHeaders.Date])

/**
 * Executes [block] with an access token and maps authentication or storage failures to [Result.Err].
 *
 * @param providerName The cloud provider name used in authentication and storage error messages.
 * @param block The operation to execute with the access token.
 * @return The result produced by [block], or an error when authentication or execution fails.
 * @throws CancellationException If the coroutine is cancelled while executing the operation.
 */
internal suspend fun <T> withCloudToken(
    accessTokenProvider: suspend () -> Result<String?>,
    providerName: String,
    retryTransient: Boolean = false,
    block: suspend (String) -> Result<T>,
): Result<T> = withCloudCredential(accessTokenProvider, providerName, retryTransient = retryTransient, block = block)

/**
 * Executes [block] with the credential [credentialProvider] supplies — an access token, or a
 * provider's own credentials type — and maps a missing credential to [CloudAuthException] and any
 * failure thrown by [block] to [CloudStorageException].
 *
 * When the provider rate-limits the operation ([CloudRateLimitedException]), [block] is run again
 * from the start, with a freshly supplied credential, after the provider's `Retry-After` or else an
 * exponential backoff ([CLOUD_RETRY_BACKOFF_MS], doubling, plus jitter) — at most
 * [CLOUD_RATE_LIMIT_MAX_RETRIES] times, and never for longer than [CLOUD_RATE_LIMIT_MAX_WAIT_MS] at
 * a time. A rate-limited request was not carried out, and every operation is written to be safe to
 * run again from its start (a `create` checks for the file first, an `upload` its revision, a delete
 * or rename succeeds on a missing file). Once it gives up, the failure is a plain
 * [CloudStorageException], so the rate-limit marker never leaves this layer.
 *
 * A transient failure ([CloudTransientException]: a dropped connection, a timeout, a 408 or a 5xx
 * without `Retry-After`) is retried the same way, with the same backoff but at most
 * [CLOUD_TRANSIENT_MAX_RETRIES] times, **only when [retryTransient] is set** — for a read. A write that
 * timed out or got a 5xx may already have been carried out on the server, and running it again could
 * mistake this device's own write for another device's (a revision-checked pointer write would then
 * see its own new revision), so a write leaves the retry to the next sync. Either way the marker is
 * reported as a plain [CloudStorageException]. A read stops retrying, too, once the time spent on its
 * transiently failed attempts and the waits after them would pass [CLOUD_TRANSIENT_RETRY_BUDGET_MS]:
 * retrying pays off only for a failure that comes quickly, and an attempt that ran into a timeout
 * would otherwise multiply the wait for a failing read (and the sync's mutex) by the number of
 * attempts. The budget limits which retries are started, not how long a started one runs: that is left
 * to the HTTP client's own timeouts. Rate-limit waits, which are meant to be waited out, do not count
 * towards it.
 *
 * @param credentialProvider Supplies the credential, `Ok(null)` when not connected, or `Err` when
 *   the credential could not be obtained (a token refresh or token-store read failed). An `Err` is
 *   returned to the caller unchanged — it is never turned into the "not connected" auth error.
 * @param providerName The cloud provider name used in authentication and storage error messages.
 * @param retryTransient Whether [block] is a read, which may be run again after a transient failure.
 * @param random The jitter source; replaced by tests only.
 * @param timeSource Measures the attempts for [CLOUD_TRANSIENT_RETRY_BUDGET_MS]; replaced by tests only.
 * @param block The operation to execute with the credential.
 * @return The result produced by [block], or an error when no credential is available or [block] throws.
 * @throws CancellationException If the coroutine is cancelled while executing the operation.
 */
internal suspend fun <C : Any, T> withCloudCredential(
    credentialProvider: suspend () -> Result<C?>,
    providerName: String,
    retryTransient: Boolean = false,
    random: Random = Random.Default,
    timeSource: TimeSource = TimeSource.Monotonic,
    block: suspend (C) -> Result<T>,
): Result<T> {
    var rateLimitRetry = 0
    var transientRetry = 0
    // Time spent on transiently failed attempts and the waits after them (not on rate-limit waits).
    var transientSpentMs = 0L
    fun backoff(retry: Int) = (CLOUD_RETRY_BACKOFF_MS shl retry) + random.nextLong(CLOUD_RETRY_JITTER_MS + 1)
    while (true) {
        val attemptStart = timeSource.markNow()
        val result = runWithCredential(credentialProvider, providerName, block)
        when (val e = (result as? Result.Err)?.exception) {
            is CloudRateLimitedException -> {
                val wait = e.retryAfterMs ?: backoff(rateLimitRetry)
                if (rateLimitRetry >= CLOUD_RATE_LIMIT_MAX_RETRIES || wait > CLOUD_RATE_LIMIT_MAX_WAIT_MS) {
                    Log.warn(CLOUD_LOG_TAG, "$providerName is rate-limiting requests; giving up (retry $rateLimitRetry, wait ${wait}ms)")
                    return Result.Err(CloudStorageException(e.messageText))
                }
                rateLimitRetry++
                Log.warn(CLOUD_LOG_TAG, "$providerName is rate-limiting requests; retry $rateLimitRetry in ${wait}ms")
                delay(wait)
            }
            is CloudTransientException -> {
                transientSpentMs += attemptStart.elapsedNow().inWholeMilliseconds
                val wait = backoff(transientRetry)
                if (!retryTransient || transientRetry >= CLOUD_TRANSIENT_MAX_RETRIES ||
                    transientSpentMs + wait > CLOUD_TRANSIENT_RETRY_BUDGET_MS
                ) {
                    if (retryTransient) {
                        Log.warn(
                            CLOUD_LOG_TAG,
                            "$providerName request failed transiently; giving up after retry $transientRetry " +
                                "(${transientSpentMs}ms spent, next wait ${wait}ms, budget ${CLOUD_TRANSIENT_RETRY_BUDGET_MS}ms): ${e.messageText}",
                        )
                    }
                    return Result.Err(CloudStorageException(e.messageText))
                }
                transientRetry++
                transientSpentMs += wait
                Log.warn(CLOUD_LOG_TAG, "$providerName request failed transiently (${e.messageText}); retry $transientRetry in ${wait}ms")
                delay(wait)
            }
            else -> return result
        }
    }
}

/** One attempt of [withCloudCredential]. */
private suspend fun <C : Any, T> runWithCredential(
    credentialProvider: suspend () -> Result<C?>,
    providerName: String,
    block: suspend (C) -> Result<T>,
): Result<T> {
    val credential = when (val supplied = credentialProvider()) {
        // A failure to obtain the credential is the operation's failure, not "not connected": the
        // caller must not ask the user to reconnect for a token refresh or token-store read that
        // may work on the next sync.
        is Result.Err -> return supplied
        is Result.Ok -> supplied.value ?: return Result.Err(CloudAuthException("Not connected to $providerName"))
    }
    return try {
        block(credential)
    } catch (e: CancellationException) {
        // Never swallow coroutine cancellation (e.g. a debounced sync superseded by a newer
        // one) — rethrow so it unwinds silently instead of being mis-logged as a sync error.
        throw e
    } catch (e: CloudDownloadTooLargeException) {
        Result.Err(e)
    } catch (e: CloudDownloadNotSavedException) {
        Result.Err(e)
    } catch (e: IOException) {
        // A dropped connection or a timeout (Ktor's request/connect timeouts and Darwin's request
        // errors are all IOExceptions): worth another try for a read.
        Result.Err(CloudTransientException(e.message ?: "$providerName request failed"))
    } catch (e: Throwable) {
        Result.Err(CloudStorageException(e.message ?: "$providerName request failed"))
    }
}

internal const val CLOUD_LOG_TAG = "CloudStorage"

/**
 * Statuses that may pass if the request is sent again shortly (a 503 is transient too when it names
 * no `Retry-After`; with one it is a rate limit).
 */
private val TRANSIENT_STATUSES = setOf(408, 500, 502, 504)

/**
 * Converts an HTTP error response into a cloud authentication, rate-limit or storage error.
 *
 * A 429, or a 503 that names a `Retry-After` (how OneDrive and Nextcloud throttle), is a rate limit
 * ([CloudRateLimitedException]), which [withCloudCredential] waits out and retries. A 507 (Insufficient
 * Storage — OneDrive's `quotaLimitReached`, WebDAV's full Nextcloud) is [CloudStorageFullException].
 * A 408, 500, 502, 504, or a 503 without `Retry-After`, is transient ([CloudTransientException]),
 * which [withCloudCredential] retries for a read.
 *
 * @param providerName The name of the cloud provider.
 * @param status The HTTP status code.
 * @param body The response body used to provide context for storage errors.
 * @param retryAfter The response's `Retry-After` header, if any.
 * @return An authentication error for status 401 or 403, a rate-limit error as above; otherwise, a storage error containing the provider, status, and truncated response body.
 */
internal fun cloudStorageError(providerName: String, status: Int, body: String, retryAfter: String? = null): Result.Err {
    val message = "$providerName error (HTTP $status): ${body.take(CLOUD_ERROR_BODY_PREVIEW_LENGTH)}"
    val retryAfterMs = retryAfterMillis(retryAfter)
    return when {
        status == 401 || status == 403 -> Result.Err(CloudAuthException("Authentication failed"))
        status == 429 -> Result.Err(CloudRateLimitedException(message, retryAfterMs))
        status == 503 && retryAfterMs != null -> Result.Err(CloudRateLimitedException(message, retryAfterMs))
        status == 507 -> Result.Err(CloudStorageFullException(message))
        status in TRANSIENT_STATUSES || status == 503 -> Result.Err(CloudTransientException(message))
        else -> Result.Err(CloudStorageException(message))
    }
}

/** [cloudStorageError] for [this] response: its status, body and `Retry-After`. */
internal suspend fun HttpResponse.cloudError(providerName: String): Result.Err =
    cloudStorageError(providerName, status.value, bodyAsText(), headers[HttpHeaders.RetryAfter])

/**
 * A `Retry-After` value in milliseconds. Only the delay-seconds form is read; the HTTP-date form,
 * which none of the providers send for throttling, or anything malformed counts as absent. A value
 * too large to express in milliseconds saturates at [Long.MAX_VALUE] rather than wrapping round to
 * a negative or small wait, so [withCloudCredential]'s maximum-wait check gives up instead of
 * retrying at once.
 */
internal fun retryAfterMillis(value: String?): Long? =
    value?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
        ?.let { if (it > Long.MAX_VALUE / 1_000) Long.MAX_VALUE else it * 1_000 }

/**
 * Maps a file-write response to the revision it produced, a sync conflict, or a storage error.
 *
 * Every provider's successful content write answers with the written item's metadata, so the new
 * revision is read straight from the write itself rather than from a follow-up metadata request,
 * which could otherwise observe another device's later write.
 *
 * @param json The JSON parser used to read the response body.
 * @param providerName The name of the cloud storage provider.
 * @param revKey The top-level response field holding the written revision.
 * @param conflictStatus The HTTP status the provider uses to report a lost write guard.
 * @return The written revision, a conflict, or a mapped storage error.
 */
internal suspend fun HttpResponse.writtenMetaOrConflictOr(
    json: Json,
    providerName: String,
    revKey: String,
    conflictStatus: Int,
): Result<CloudFileMeta> = when {
    status.isSuccess() -> {
        val rev = json.topLevelString(bodyAsText(), revKey)
            ?: return Result.Err(CloudStorageException("Missing $revKey in upload response"))
        Result.Ok(CloudFileMeta(rev))
    }
    status.value == conflictStatus -> Result.Err(SyncConflictException())
    else -> cloudError(providerName)
}

/**
 * Maps a file-write response whose revision travels in a response header (WebDAV's `ETag`) to that
 * revision, a sync conflict, or a storage error — the header-based sibling of
 * [writtenMetaOrConflictOr], for the same reason: the revision comes from the write itself, never
 * from a follow-up request that could observe another device's later write.
 *
 * @param providerName The name of the cloud storage provider.
 * @param revHeaders The response headers that may carry the written revision, read in order; the
 *   first one present wins.
 * @param conflictStatuses The HTTP statuses the provider uses to report a lost write guard.
 * @return The written revision, a conflict, or a mapped storage error.
 */
internal suspend fun HttpResponse.headerRevOrConflictOr(
    providerName: String,
    revHeaders: List<String>,
    conflictStatuses: Set<Int>,
): Result<CloudFileMeta> = when {
    status.isSuccess() -> {
        val rev = revHeaders.firstNotNullOfOrNull { name -> headers[name]?.takeIf { it.isNotBlank() } }
            ?: return Result.Err(CloudStorageException("Missing ETag in upload response"))
        Result.Ok(CloudFileMeta(rev))
    }
    status.value in conflictStatuses -> Result.Err(SyncConflictException())
    else -> cloudError(providerName)
}

/**
 * Maps an HTTP response to success for a 2xx, or a cloud storage error otherwise.
 *
 * @param providerName The name of the cloud storage provider.
 */
internal suspend fun HttpResponse.okOr(providerName: String): Result<Unit> = when {
    status.isSuccess() -> Result.Ok(Unit)
    else -> cloudError(providerName)
}

/**
 * Maps an HTTP response to success for a 2xx or a 404, or a cloud storage error otherwise — for an
 * idempotent delete/rename, where an already-absent item counts as done.
 *
 * @param providerName The name of the cloud storage provider.
 */
internal suspend fun HttpResponse.okOrAbsentOr(providerName: String): Result<Unit> = when {
    status.isSuccess() -> Result.Ok(Unit)
    status.value == 404 -> Result.Ok(Unit)
    else -> cloudError(providerName)
}

/**
 * The basename of a sync path — the name a provider that addresses files by name (Google Drive,
 * OneDrive's app folder) stores it under.
 */
internal fun cloudFileName(path: String): String = path.substringAfterLast('/')

/** The string value of the top-level [key] in the JSON object [body], or `null` if there is none. */
internal fun Json.topLevelString(body: String, key: String): String? =
    (parseToJsonElement(body) as? JsonObject)?.get(key)?.jsonPrimitive?.content

/**
 * Abstraction over a cloud storage backend used as the sync bus. Implemented by
 * [DropboxStorage], [GoogleDriveStorage], [OneDriveStorage], and
 * [works.merc.keryx.app.data.cloud.nextcloud.NextcloudStorage].
 */
interface CloudStorage {
    /** Verifies the current credentials are valid. */
    suspend fun authenticate(): Result<Unit>

    /**
     * Downloads [path] into the local file [destPath], replacing anything already there, and
     * returns the downloaded revision.
     *
     * Takes a destination path rather than returning the bytes because the sync DB is the largest
     * payload this app moves and always ends up on disk anyway — the merge attaches it as a file.
     * Streaming straight there keeps peak memory independent of how big the database has grown.
     */
    suspend fun download(path: String, destPath: String): Result<CloudFileMeta>

    /**
     * Uploads the local file [sourcePath] to [path]. When [expectedRev] is non-null, the write
     * fails with [works.merc.keryx.app.core.SyncConflictException] if the remote rev differs
     * (another device wrote first) — or if the file is not there at all: a revision-checked write
     * only ever replaces the file it expects, and never creates one. With a `null` [expectedRev] a
     * missing file is created.
     *
     * Each provider keeps that promise its own way: Dropbox through `strict_conflict` on its `update`
     * write mode ([DropboxStorage.upload]); Nextcloud's `If-Match`, which its WebDAV server (sabre/dav)
     * answers with 412 when the file is gone; Google Drive by reading the file by id before updating it
     * ([GoogleDriveStorage.upload]); OneDrive's `If-Match`, whose answer for a missing item Microsoft
     * Graph does not document — see "OneDrive: a revision-checked upload to a removed file is
     * undocumented" in `docs/known-issues.md`.
     *
     * Streams the file rather than taking its bytes, for the same reason as [download].
     *
     * Returns the revision **this write produced**. The caller records it as the revision it has
     * already merged, so its next sync recognises its own upload and does not download it back.
     * It must come from the write's own response rather than a follow-up [metadata] call: a
     * second request could observe another device's newer write instead, and storing that rev
     * would make the next sync skip a download whose contents were never merged.
     */
    suspend fun upload(path: String, sourcePath: String, expectedRev: String? = null): Result<CloudFileMeta>

    /**
     * Creates [path] from the local file [sourcePath] only if it does not already exist. If the
     * file is already present, fails with [works.merc.keryx.app.core.SyncConflictException]
     * rather than overwriting it — the safe primitive for the first-ever upload, so a
     * wrong "does not exist" reading can never destroy another device's data.
     *
     * Returns the created file's revision, for the same reason as [upload].
     *
     * [reserved], when given, is what [reserveCreate] returned for [path]: the file is created under the identity it
     * reserved, so [metadataListed] of an entry carrying [reserved] as its `rev` finds the file — or answers `null`
     * while this create has not been carried out — even before its name lookup shows it. `null` does not prove it never
     * will be (the request may still be on its way); [createReserved] settles that. Providers whose [reserveCreate]
     * returns `null` never receive one.
     */
    suspend fun create(path: String, sourcePath: String, reserved: String? = null): Result<CloudFileMeta>

    /**
     * Reserves, ahead of a [create] of [path], the identity the created file will have, so a caller that records it can
     * later tell whether that create reached the server even if its response was lost: [metadataListed] of an entry
     * named like [path] whose `rev` is the returned value answers from the file created under it, `null` while no such
     * file exists. Returns `null` — the default — when [metadata] by name is already consistent (Dropbox, OneDrive,
     * Nextcloud: a request by path), so no reservation is needed; Google Drive, whose name lookup can miss a file for a
     * while after its creation, reserves a file id (`files.generateIds`).
     */
    suspend fun reserveCreate(path: String): Result<String?> = Result.Ok(null)

    /**
     * Creates [path] from the local file [sourcePath] under [reserved], a [reserveCreate] result whose earlier [create]
     * has an unknown outcome — sent again to settle it, the way a provider that reserves an identity lets a create be
     * retried safely. Unlike [create], it does not look for an existing file of the name first: the request must reach
     * the server so that the server, not a name lookup, says whether the reservation was used.
     *
     * Answers [ReservedCreate.Created] when this request created the file, or [ReservedCreate.ReservationUsed] when a
     * create under [reserved] reached the server before (nothing is created then). A file of the same name created
     * concurrently under another identity is reconciled as concurrent creates are: losing that fails with
     * [works.merc.keryx.app.core.SyncConflictException], after a best-effort delete of this request's file. The listing
     * that decides may not show this request's file yet, so the file kept may have the lower identity; should the delete
     * fail, a lookup by name may later pick this request's file — a duplicate of the name, handled as any duplicate is
     * ([deleteDuplicates], the sync's duplicate-pointer handling and its self-repair). Any other failure is a storage
     * error, after which the outcome is still unknown.
     *
     * Only a provider whose [reserveCreate] returns a reservation is ever asked; the default refuses.
     */
    suspend fun createReserved(path: String, sourcePath: String, reserved: String): Result<ReservedCreate> =
        Result.Err(CloudStorageException("This storage makes no reservations to create under"))

    /**
     * Deletes [path]. Idempotent: succeeds with [Result.Ok] when the file is already absent.
     * Used to reset (discard) the cloud sync data so a fresh copy can be uploaded.
     */
    suspend fun delete(path: String): Result<Unit>

    /**
     * Deletes every file under the name of [path] except the one a lookup by name picks, on a storage that can hold
     * more than one file under one name (Google Drive, which keeps the lowest id); the default does nothing, since no
     * other storage can. A file the storage's own lookup does not show yet is left alone, so the one every device
     * reads is never deleted for a duplicate. It only restores what a duplicate holds up (the deletion of stale files);
     * no guarantee rests on it.
     */
    suspend fun deleteDuplicates(path: String): Result<Unit> = Result.Ok(Unit)

    /**
     * Renames (moves) [from] to [to] within the provider's app folder.
     *
     * Idempotent on a missing source: succeeds with [Result.Ok] when [from] does not exist, so a
     * caller archiving a file it may or may not have can treat the archive as done either way.
     *
     * Renames only the file read as [rev], and only while it still has that revision: when [from] holds another file or
     * other contents by now, nothing is renamed and the result is a [works.merc.keryx.app.core.SyncConflictException], so
     * the caller looks again. OneDrive and Nextcloud check it with the rename (`If-Match`); Dropbox and Google Drive have no
     * such check, so there the revision is read first and the file then renamed by its id, which never reaches another
     * file that has taken the name in between, only a change of the same file's contents. Dropbox's answer shows such a
     * change, and the file is moved back, with the same conflict.
     *
     * Never overwrites [to]: an existing destination is an error. The archive is the only copy of the data being replaced,
     * so clobbering it would be the data loss this call exists to prevent. (Google Drive permits duplicate names, so a
     * destination collision is not observable there; harmless, since the archive name carries a timestamp and a number.)
     *
     * Used to archive a pre-delta file too large to download (see `LegacyCloudFile.replaceOnReset`).
     */
    suspend fun rename(from: String, to: String, rev: String): Result<Unit>

    /**
     * Fetches [path]'s revision without its contents, or `null` when the file does not exist.
     *
     * Doubles as the existence check (`null` == absent). Every implementation already issued this
     * exact request to answer that question and discarded the rev; returning it lets a caller
     * compare against the last revision it merged, so an unchanged cloud file need not be
     * downloaded at all.
     */
    suspend fun metadata(path: String): Result<CloudFileMeta?>

    /**
     * Lists every file in the app's sync folder whose basename starts with [prefix] (an empty
     * [prefix] lists them all), following every page of the provider's listing. Folders are
     * excluded, and an app folder that does not exist yet (never provisioned, or nothing written
     * to it) yields an empty list rather than an error.
     *
     * The listing may be eventually consistent (Google Drive, OneDrive): a file written moments
     * ago can still be missing from it. Google Drive is name-addressed and permits duplicates, so
     * the same name can appear twice with different revisions. Callers must tolerate both.
     *
     * Each entry carries its age by the server's clock ([CloudFileEntry.serverAgeMillis]), taken from
     * the same responses, so it costs no extra request.
     */
    suspend fun list(prefix: String): Result<List<CloudFileEntry>>

    /**
     * The server's current time as Unix millis — the HTTP `Date` of a small listing request — or `null` when the answer
     * carries none that can be read. For when no listing entry can tell it ([CloudFileEntry.serverModifiedMillis]), as
     * in a sync folder that is empty or does not exist yet, which is not an error here.
     */
    suspend fun serverNow(): Result<Long?>

    /**
     * Downloads the file [entry] names, as [download] does, for an [entry] taken from [list].
     *
     * Only for files that are never replaced in place (the sync's content-named transport files), or whose later write is
     * checked against the returned revision (`keryx.db.gz` in a reset):
     * a provider may return [entry]'s revision rather than the one it downloaded, and may use what
     * the listing already told it to skip a lookup — Google Drive downloads by the id its listing
     * carries instead of resolving the name again. The default simply downloads by name.
     *
     * A provider that can find a copy of the name other than [entry]'s — Google Drive, whose fallback
     * by name can resolve to another file of the same name — calls [onFound] with that copy's revision
     * once it has resolved it and before requesting its contents, so a download that fails after that
     * still names the copy it reached. It may be called more than once (a retried attempt), never with
     * [entry]'s own revision for a download by it. It may suspend (a caller recording the copy durably
     * before its contents are requested) and may be cancelled — a [CancellationException] propagates as
     * the download's cancellation — but must not throw anything else: the download would report it as
     * a [CloudStorageException]. The default calls nothing: a path-addressed provider holds one file per
     * name.
     */
    suspend fun downloadListed(entry: CloudFileEntry, destPath: String, onFound: suspend (rev: String) -> Unit = {}): Result<CloudFileMeta> =
        download("/${entry.name}", destPath)

    /** Whether one name can hold several files: Google Drive only. */
    val permitsDuplicateNames: Boolean get() = false

    /**
     * Whether [rev] and [other], both reported for files of one name, are revisions of the same file. Always so where a
     * name holds one file; Google Drive, which permits several, compares the ids the revisions carry.
     */
    fun isSameFile(rev: String, other: String): Boolean = true

    /**
     * [metadata] of the file [entry] names, for an [entry] whose `rev` this storage reported before (a listing, or
     * an earlier write): its current revision, or `null` when it no longer exists.
     *
     * Unlike [metadata], whose answer a provider may derive from an eventually consistent name lookup (Google
     * Drive's `files.list`, where a file can be missing for a while after a write), a provider that can address the
     * file through what [entry]'s `rev` carries answers from the file itself — Google Drive by the id in the rev —
     * so `null` means the file is really gone rather than not listed yet. The default is [metadata] by name, which
     * is already consistent for Dropbox, OneDrive and Nextcloud (a request by path).
     */
    suspend fun metadataListed(entry: CloudFileEntry): Result<CloudFileMeta?> =
        metadata("/${entry.name}")
}
