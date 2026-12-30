package works.merc.keryx.app.data.cloud.nextcloud

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Element
import com.fleeksoft.ksoup.parser.Parser
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.basicAuth
import io.ktor.client.request.prepareGet
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.http.content.TextContent
import io.ktor.http.decodeURLPart
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import works.merc.keryx.app.core.APP_NAME
import works.merc.keryx.app.core.CONNECTION_TIMEOUT_MS
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.MAX_SYNC_DB_SIZE_BYTES
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.map
import works.merc.keryx.app.core.isKeryxSyncFileName
import works.merc.keryx.app.core.SyncConflictException
import works.merc.keryx.app.data.cloud.AppPasswordCredentials
import works.merc.keryx.app.data.cloud.CloudCredentials
import works.merc.keryx.app.data.cloud.CloudFileEntry
import works.merc.keryx.app.data.cloud.CloudFileMeta
import works.merc.keryx.app.data.cloud.CloudStorage
import works.merc.keryx.app.data.cloud.FileUploadContent
import works.merc.keryx.app.data.cloud.cloudFileName
import works.merc.keryx.app.data.cloud.cloudError
import works.merc.keryx.app.data.cloud.headerRevOrConflictOr
import works.merc.keryx.app.data.cloud.okOrAbsentOr
import works.merc.keryx.app.data.cloud.ageByServerClock
import works.merc.keryx.app.data.cloud.parseServerTime
import works.merc.keryx.app.data.cloud.serverNowMillis
import works.merc.keryx.app.data.cloud.withCloudCredential
import works.merc.keryx.app.data.cloud.fileDownload
import works.merc.keryx.app.data.cloud.uploadFile
import works.merc.keryx.app.data.cloud.writeBodyToFile
import kotlin.uuid.Uuid

private const val PROVIDER_NAME = "Nextcloud"

/** The folder under the user's files that holds every sync file — fixed, since WebDAV has no app folder. */
internal const val NEXTCLOUD_SYNC_FOLDER = "Keryx"

private val PROPFIND = HttpMethod("PROPFIND")
private val MKCOL = HttpMethod("MKCOL")
private val MOVE = HttpMethod("MOVE")

/** Asks a PROPFIND for the resource's ETag only. */
private const val PROPFIND_ETAG_BODY =
    """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:getetag/></d:prop></d:propfind>"""

/**
 * Asks a Depth-1 PROPFIND for what a listing needs of each member: its ETag, size, last modification
 * time (the server's) and whether it is a folder.
 */
private const val PROPFIND_LIST_BODY =
    """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop>""" +
        """<d:getetag/><d:getcontentlength/><d:getlastmodified/><d:resourcetype/></d:prop></d:propfind>"""

/** Response headers carrying a written file's ETag, in the order they are read. */
private val WRITE_REV_HEADERS = listOf("OC-ETag", HttpHeaders.ETag)

/**
 * [CloudStorage] backed by a Nextcloud server's WebDAV API, storing the sync files in
 * `/Keryx/` under the user's own files (`{server}/remote.php/dav/files/{userId}/Keryx`). WebDAV has
 * no hidden app folder like the other providers' (see `docs/sync-architecture.md`'s "Nextcloud").
 *
 * [credentialsProvider] supplies the stored credentials: `Ok(null)` (or a non-[AppPasswordCredentials]
 * value) is treated as not connected, and an `Err` is returned as that failure. A server URL that is
 * not HTTPS is refused — the app password travels on every request as HTTP Basic authentication.
 * Redirects are never followed (the shared client has `followRedirects = false`), so a 3xx is a
 * storage error rather than a hop to an address the user never confirmed.
 *
 * The revision is the file's ETag, compared byte for byte (quotes included) by the server:
 * [upload] sends it back as `If-Match`, and a mismatch (412) is a [SyncConflictException]. [create] cannot
 * rely on `If-None-Match: *`, which Nextcloud does not apply atomically, so it uploads to a temporary name and
 * moves it into place with `Overwrite: F` — an existing file then fails the move with 412 instead of being
 * overwritten. A 423 (Locked — another write holding a lock on `/Keryx` or the path) from any write is a plain
 * storage error, never a conflict: nothing was written, so neither "another device wrote first" nor "the file
 * is already there" holds, and the next sync tries again.
 */
class NextcloudStorage(
    private val client: HttpClient,
    private val credentialsProvider: suspend () -> Result<CloudCredentials?>,
    private val newTempName: () -> String = { ".upload-${Uuid.random()}.tmp" },
) : CloudStorage {

    /** Checks the credentials with a Depth-0 PROPFIND on the user's root folder. */
    override suspend fun authenticate(): Result<Unit> = withCredentials(retryTransient = true) { credentials ->
        val response = client.request(userRootUrl(credentials)) { propfind(credentials) }
        if (response.status.value == 207) Result.Ok(Unit) else mapError(response)
    }

    override suspend fun download(path: String, destPath: String): Result<CloudFileMeta> = withCredentials(retryTransient = true) { credentials ->
        // `prepareGet` + `execute` streams the body: a plain `get` would read the whole file into
        // memory before `writeBodyToFile` copies it to disk.
        client.prepareGet(fileUrl(credentials, path)) {
            fileDownload(path)
            authorize(credentials)
        }.execute { response ->
            when (response.status.value) {
                404 -> Result.Err(CloudStorageException("File not found: ${cloudFileName(path)}"))
                200 -> {
                    // The ETag of the very response being saved — the revision this download is based on.
                    val rev = response.headers[HttpHeaders.ETag]
                    if (rev == null) {
                        Result.Err(CloudStorageException("Missing ETag in download response"))
                    } else {
                        response.writeBodyToFile(destPath, MAX_SYNC_DB_SIZE_BYTES)
                        Result.Ok(CloudFileMeta(rev))
                    }
                }
                else -> mapError(response)
            }
        }
    }

    override suspend fun upload(path: String, sourcePath: String, expectedRev: String?): Result<CloudFileMeta> =
        withCredentials { credentials ->
            val response = uploadFile(path, FileUploadContent(sourcePath)) { body ->
                client.request(fileUrl(credentials, path)) {
                    method = HttpMethod.Put
                    authorize(credentials)
                    // Passed through untouched: the server compares it with the stored ETag byte for byte.
                    if (expectedRev != null) header(HttpHeaders.IfMatch, expectedRev)
                    body()
                }
            }
            // 412: the ETag no longer matches (another device wrote first). A 423 (another write holds
            // the file's lock right now) wrote nothing and is a storage error.
            response.headerRevOrConflictOr(PROVIDER_NAME, WRITE_REV_HEADERS, conflictStatuses = CONFLICT_STATUSES)
        }

    /**
     * Creates [path] without ever overwriting it: makes sure `/Keryx` exists, uploads to a temporary
     * name in it, then moves that onto [path] with `Overwrite: F`. The temporary file is deleted again
     * (best effort) whenever the move does not happen; one whose delete also fails stays in `/Keryx`
     * (its `.upload-` name matches no sync file's, so [list] callers ignore it). Only a 412 from the move (the
     * destination exists) is a [SyncConflictException]; a 423 from any step (a lock held on `/Keryx` or the path)
     * is a storage error, since nothing was created.
     */
    override suspend fun create(path: String, sourcePath: String, reserved: String?): Result<CloudFileMeta> = withCredentials { credentials ->
        val folder = client.request(folderUrl(credentials)) {
            method = MKCOL
            authorize(credentials)
        }
        // 405: the folder already exists.
        if (!folder.status.isSuccess() && folder.status.value != 405) return@withCredentials mapError(folder)

        val tempUrl = "${folderUrl(credentials)}/${newTempName().encodeURLParameter()}"
        // One cleanup guard over both the PUT and the MOVE: a failure or cancellation anywhere
        // between them deletes the temporary file (bounded, and even while cancelled) and rethrows.
        try {
            val put = uploadFile(path, FileUploadContent(sourcePath)) { body ->
                client.request(tempUrl) {
                    method = HttpMethod.Put
                    authorize(credentials)
                    body()
                }
            }
            if (!put.status.isSuccess()) {
                deleteQuietly(credentials, tempUrl)
                return@withCredentials mapError(put)
            }
            val moved = client.request(tempUrl) {
                method = MOVE
                authorize(credentials)
                header("Destination", fileUrl(credentials, path))
                header("Overwrite", "F")
            }
            if (!moved.status.isSuccess()) deleteQuietly(credentials, tempUrl)
            // 412: the destination already exists — another device created it first. A 423 (another
            // write holds the destination's lock right now) created nothing and is a storage error.
            moved.headerRevOrConflictOr(PROVIDER_NAME, WRITE_REV_HEADERS, conflictStatuses = CONFLICT_STATUSES)
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                withTimeoutOrNull(CONNECTION_TIMEOUT_MS) { deleteQuietly(credentials, tempUrl) }
            }
            throw e
        }
    }

    override suspend fun delete(path: String): Result<Unit> = withCredentials { credentials ->
        client.request(fileUrl(credentials, path)) {
            method = HttpMethod.Delete
            authorize(credentials)
        }.okOrAbsentOr(PROVIDER_NAME)
    }

    /**
     * Moves [from] onto [to] with `Overwrite: F`: a missing source counts as done. A source with another ETag than
     * [rev], or an occupied destination, is a conflict (412), never an overwrite; so that a missing source, which the
     * server answers with 412 to an `If-Match` too, is told apart, it is looked up then.
     */
    override suspend fun rename(from: String, to: String, rev: String): Result<Unit> = withCredentials { credentials ->
        val response = client.request(fileUrl(credentials, from)) {
            method = MOVE
            authorize(credentials)
            header(HttpHeaders.IfMatch, rev)
            header("Destination", fileUrl(credentials, to))
            header("Overwrite", "F")
        }
        if (response.status.value !in CONFLICT_STATUSES) return@withCredentials response.okOrAbsentOr(PROVIDER_NAME)
        val source = client.request(fileUrl(credentials, from)) { propfind(credentials) }
        when (source.status.value) {
            404 -> Result.Ok(Unit)
            207 -> Result.Err(SyncConflictException())
            else -> mapError(source)
        }
    }

    /** Reads [path]'s ETag with a Depth-0 PROPFIND; `null` when the file (or `/Keryx`) does not exist. */
    override suspend fun metadata(path: String): Result<CloudFileMeta?> = withCredentials(retryTransient = true) { credentials ->
        val response = client.request(fileUrl(credentials, path)) { propfind(credentials) }
        when (response.status.value) {
            207 -> {
                val rev = propfindEtag(response.bodyAsText())
                    ?: return@withCredentials Result.Err(CloudStorageException("Missing ETag in metadata"))
                Result.Ok(CloudFileMeta(rev))
            }
            404 -> Result.Ok(null)
            else -> mapError(response)
        }
    }

    /**
     * Lists `/Keryx`'s files whose name starts with [prefix] with a Depth-1 PROPFIND, which answers
     * every member in one multistatus (WebDAV has no pagination). The folder itself and any
     * sub-folder are skipped; a missing `/Keryx` (404) is an empty listing, and a failed status the
     * multistatus reports for `/Keryx` or a matching file is a storage error (see [propfindListing]).
     * Each entry's server-side age comes from the response's `Date` header and the member's
     * `getlastmodified` ([CloudFileEntry.serverAgeMillis]).
     */
    override suspend fun list(prefix: String): Result<List<CloudFileEntry>> = withCredentials(retryTransient = true) { credentials ->
        val response = client.request(folderUrl(credentials) + "/") {
            method = PROPFIND
            authorize(credentials)
            header("Depth", "1")
            setBody(TextContent(PROPFIND_LIST_BODY, ContentType.Application.Xml))
        }
        when (response.status.value) {
            207 -> propfindListing(
                response.bodyAsText(),
                prefix,
                folderUrl(credentials),
                responseDate = response.headers[HttpHeaders.Date],
            )
            404 -> Result.Ok(emptyList())
            else -> mapError(response)
        }
    }

    /** The `Date` of a PROPFIND of `/Keryx` itself; also of its 404 (the folder does not exist yet). */
    override suspend fun serverNow(): Result<Long?> = withCredentials(retryTransient = true) { credentials ->
        val response = client.request(folderUrl(credentials) + "/") { propfind(credentials) }
        when (response.status.value) {
            207, 404 -> Result.Ok(response.serverNowMillis())
            else -> mapError(response)
        }
    }

    /** Deletes the temporary upload at [url], ignoring any failure — a leftover is accepted. */
    private suspend fun deleteQuietly(credentials: AppPasswordCredentials, url: String) {
        try {
            client.request(url) {
                method = HttpMethod.Delete
                authorize(credentials)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Best effort: the leftover stays in /Keryx (see create()).
        }
    }

    /** [withCloudCredential] with this server's credentials; [retryTransient] marks a read. */
    private suspend fun <T> withCredentials(
        retryTransient: Boolean = false,
        block: suspend (AppPasswordCredentials) -> Result<T>,
    ): Result<T> =
        withCloudCredential(
            credentialProvider = { credentialsProvider().map { it as? AppPasswordCredentials } },
            providerName = PROVIDER_NAME,
            retryTransient = retryTransient,
        ) {
            // A second line of defense behind the connect flow's own check: never send the app
            // password anywhere but HTTPS.
            if (!isHttpsUrl(it.serverUrl)) Result.Err(CloudAuthException("$PROVIDER_NAME server is not HTTPS")) else block(it)
        }

    private suspend fun mapError(response: HttpResponse): Result.Err = response.cloudError(PROVIDER_NAME)

    private fun HttpRequestBuilder.authorize(credentials: AppPasswordCredentials) {
        basicAuth(credentials.loginName, credentials.appPassword)
        header(HttpHeaders.UserAgent, APP_NAME)
    }

    private fun HttpRequestBuilder.propfind(credentials: AppPasswordCredentials) {
        method = PROPFIND
        authorize(credentials)
        header("Depth", "0")
        setBody(TextContent(PROPFIND_ETAG_BODY, ContentType.Application.Xml))
    }

    private fun userRootUrl(credentials: AppPasswordCredentials): String =
        "${credentials.serverUrl}/remote.php/dav/files/${credentials.userId.encodeURLParameter()}/"

    private fun folderUrl(credentials: AppPasswordCredentials): String =
        userRootUrl(credentials) + NEXTCLOUD_SYNC_FOLDER

    /** The full URL of the sync path [path] (`/keryx.db.gz`, …) inside `/Keryx`, each segment encoded. */
    private fun fileUrl(credentials: AppPasswordCredentials, path: String): String =
        folderUrl(credentials) + path.split('/').filter { it.isNotEmpty() }.joinToString("") { "/" + it.encodeURLParameter() }

    private companion object {
        /** A lost write guard: a stale `If-Match`, or an occupied `MOVE` destination with `Overwrite: F`. */
        val CONFLICT_STATUSES = setOf(412)
    }
}

/**
 * The first non-blank `getetag` in a PROPFIND multistatus [body], matched by local name so the
 * namespace prefix the server chose (`d:`, `D:`, none) does not matter. `null` when there is none.
 */
internal fun propfindEtag(body: String): String? =
    Ksoup.parse(html = body, parser = Parser.xmlParser())
        .getAllElements()
        .firstOrNull { it.tagName().substringAfterLast(':').equals("getetag", ignoreCase = true) && it.text().isNotBlank() }
        ?.text()
        ?.trim()

/**
 * The files in a Depth-1 PROPFIND multistatus [body] whose basename starts with [prefix].
 *
 * Elements are matched by local name, as in [propfindEtag]. A multistatus reports each resource's
 * own outcome (RFC 4918 §14.24): a `response` may carry a `status` of its own instead of
 * properties, and each `propstat` has a `status` for the properties it holds. So:
 *
 * - A `response` whose own `status` is not 2xx (or cannot be read) fails the listing when it is the
 *   listed folder itself — its `href` names [folderPath] — or a member matching [prefix] that Keryx
 *   writes ([isKeryxSyncFileName]; a member removed while the listing ran, a 404, included). Any other
 *   member is ignored: `/Keryx` may also hold the user's own files, which a listing of the whole folder
 *   (`prefix` empty) matches too and which must not stop the sync.
 * - Properties are read only from a `propstat` whose `status` is 2xx (or absent).
 * - A `response` whose `resourcetype` holds a `collection` (the listed folder itself, or a
 *   sub-folder) is skipped. The basename is the last segment of the member's `href`,
 *   percent-decoded. A matching Keryx file without an ETag or a size is a storage error; any other
 *   matching or non-matching file lacking one is ignored, as is a non-matching one whatever it holds.
 *
 * - A matching file's [CloudFileEntry.serverAgeMillis] is [responseDate] minus its
 *   `getlastmodified` ([ageByServerClock]); `null` when either is missing or unreadable. Its
 *   [CloudFileEntry.serverModifiedMillis] is that `getlastmodified` itself, `null` when missing or unreadable.
 *
 * @param folderPath The listed folder's URL path (`/remote.php/dav/files/{userId}/Keryx`, under any
 *   path the server is installed at), percent-encoded or not.
 * @param responseDate The response's HTTP `Date` header (the server's current time), or `null`.
 */
internal fun propfindListing(
    body: String,
    prefix: String,
    folderPath: String,
    responseDate: String? = null,
): Result<List<CloudFileEntry>> {
    val serverNow = parseServerTime(responseDate)
    val document = Ksoup.parse(html = body, parser = Parser.xmlParser())
    val listedFolder = normalizedHrefPath(folderPath)
    val entries = mutableListOf<CloudFileEntry>()
    for (response in document.getAllElements().filter { it.hasLocalName("response") }) {
        val children = response.children()
        val href = children.firstOrNull { it.hasLocalName("href") }?.text()?.trim() ?: continue
        val isListedFolder = normalizedHrefPath(href) == listedFolder
        val name = href.substringBefore('?').trimEnd('/').substringAfterLast('/').decodeURLPart()
        val matches = !isListedFolder && name.isNotEmpty() && name.startsWith(prefix)
        val status = children.firstOrNull { it.hasLocalName("status") }
        if (status != null && !status.isSuccessStatus()) {
            if (isListedFolder) {
                return Result.Err(CloudStorageException("Listing reported ${status.text().trim()} for the folder"))
            }
            if (matches && isKeryxSyncFileName(name)) {
                return Result.Err(CloudStorageException("Listing reported ${status.text().trim()} for a file"))
            }
            continue
        }
        val properties = children
            .filter { propstat ->
                propstat.hasLocalName("propstat") &&
                    propstat.children().firstOrNull { it.hasLocalName("status") }?.isSuccessStatus() != false
            }
            .flatMap { it.getAllElements() }
        if (isListedFolder || properties.any { it.hasLocalName("collection") }) continue
        if (!matches) continue
        val etag = properties.firstOrNull { it.hasLocalName("getetag") && it.text().isNotBlank() }?.text()?.trim()
            ?: if (isKeryxSyncFileName(name)) return Result.Err(CloudStorageException("Missing ETag in listing")) else continue
        val size = properties.firstNotNullOfOrNull { element ->
            element.takeIf { it.hasLocalName("getcontentlength") }?.text()?.trim()?.toLongOrNull()
        }
            ?: if (isKeryxSyncFileName(name)) return Result.Err(CloudStorageException("Missing size in listing")) else continue
        val modified = properties.firstOrNull { it.hasLocalName("getlastmodified") }?.text()
        entries += CloudFileEntry(name, etag, size, ageByServerClock(serverNow, modified), parseServerTime(modified))
    }
    return Result.Ok(entries)
}

/** An `href` (an absolute URL or an absolute path) reduced to its percent-decoded path without a trailing `/`. */
private fun normalizedHrefPath(href: String): String {
    val path = if ("://" in href) Url(href).encodedPath else href.substringBefore('?')
    return path.decodeURLPart().trimEnd('/')
}

/** Whether this WebDAV `status` element (`HTTP/1.1 200 OK`) names a 2xx code; an unreadable one is not. */
private fun Element.isSuccessStatus(): Boolean {
    val code = STATUS_LINE.find(text().trim())?.groupValues?.get(1)?.toIntOrNull()
    return code != null && code in 200..299
}

private val STATUS_LINE = Regex("""^HTTP/\S+\s+(\d{3})""")

/** Whether this element's tag name, with any namespace prefix removed, is [localName]. */
private fun Element.hasLocalName(localName: String): Boolean =
    tagName().substringAfterLast(':').equals(localName, ignoreCase = true)
