package works.merc.keryx.app.data.cloud

import works.merc.keryx.app.core.SyncConflictException
import io.ktor.client.request.prepareGet
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.MAX_SYNC_DB_SIZE_BYTES
import works.merc.keryx.app.core.ONEDRIVE_GRAPH_BASE
import works.merc.keryx.app.core.Result

private const val PROVIDER_NAME = "OneDrive"

/**
 * [CloudStorage] backed by the Microsoft Graph API, storing the sync DB in
 * OneDrive's hidden app folder (`/me/drive/special/approot`, scope
 * `Files.ReadWrite.AppFolder`) — the analog of Dropbox's dedicated app folder /
 * Google Drive's `appDataFolder`, invisible in the user's regular OneDrive.
 *
 * [accessTokenProvider] returns a currently-valid access token (refreshing it if
 * needed); `Ok(null)` means the user is not connected, and an `Err` that the credential could not
 * be obtained right now.
 *
 * Optimistic concurrency uses the DriveItem's `eTag` as the opaque `rev`, sent
 * back via `If-Match` on [upload]; Graph returns 412 (precondition failed) when it
 * no longer matches (another device wrote first). [create] uses the native
 * `@microsoft.graph.conflictBehavior=fail` so an existing file yields 409 instead
 * of being overwritten.
 */
class OneDriveStorage(
    private val client: HttpClient,
    private val accessTokenProvider: suspend () -> Result<String?>,
    private val json: Json = Json { ignoreUnknownKeys = true },
) : CloudStorage {

    /**
     * Verifies access to the OneDrive app folder.
     *
     * @return A successful result when access is authorized or the app folder has not been provisioned; otherwise, a mapped storage error.
     */
    override suspend fun authenticate(): Result<Unit> = withToken(retryTransient = true) { token ->
        // A 404 means the token is valid but the app folder has not been provisioned yet — still connected.
        client.get(appRootUrl) { bearerAuth(token) }.okOrAbsentOr(PROVIDER_NAME)
    }

    override suspend fun download(path: String, destPath: String): Result<CloudFileMeta> = withToken(retryTransient = true) { token ->
        val meta = client.get(itemUrl(path)) { bearerAuth(token) }
        if (meta.status.value == 404) {
            return@withToken Result.Err(CloudStorageException("File not found: ${cloudFileName(path)}"))
        }
        if (!meta.status.isSuccess()) {
            return@withToken mapError(meta)
        }
        val obj = json.parseToJsonElement(meta.bodyAsText()) as? JsonObject
            ?: return@withToken Result.Err(CloudStorageException("Malformed metadata response"))
        val eTag = obj["eTag"]?.jsonPrimitive?.content
            ?: return@withToken Result.Err(CloudStorageException("Missing eTag in metadata"))
        val downloadUrl = obj["@microsoft.graph.downloadUrl"]?.jsonPrimitive?.content
            ?: return@withToken Result.Err(CloudStorageException("Missing download URL in metadata"))

        // The download URL is pre-authenticated — do not attach the bearer token. The shared
        // client has followRedirects=false, so follow a single redirect (e.g. to a CDN) manually.
        var redirect: String? = null
        val result = getContent(downloadUrl, path) { content ->
            if (content.status.value in 300..399) {
                redirect = content.headers["Location"]
                Result.Err(CloudStorageException("Redirect without Location header"))
            } else {
                saveContent(content, destPath, eTag)
            }
        }
        redirect?.let { location -> getContent(location, path) { saveContent(it, destPath, eTag) } } ?: result
    }

    /**
     * Requests the contents of [path] at [url], and hands the response to [block] while its body is still arriving: a
     * plain `get` would read the whole file into memory first.
     */
    private suspend fun <T> getContent(url: String, path: String, block: suspend (HttpResponse) -> T): T =
        client.prepareGet(url) { fileDownload(path) }.execute(block)

    /**
     * Streams a successful contents [response] to [destPath], or maps a failed one. [eTag] came from the item metadata
     * the download is based on, so no extra request is needed to learn what was fetched.
     */
    private suspend fun saveContent(response: HttpResponse, destPath: String, eTag: String): Result<CloudFileMeta> {
        if (!response.status.isSuccess()) {
            return mapError(response)
        }
        response.writeBodyToFile(destPath, MAX_SYNC_DB_SIZE_BYTES)
        return Result.Ok(CloudFileMeta(eTag))
    }

    /**
     * Uploads file content to OneDrive, optionally requiring a matching revision.
     *
     * @param path The path of the file to upload.
     * @param sourcePath The path to the file to upload.
     * @param expectedRev The required current revision, or `null` to upload without revision checking.
     * @return A result indicating whether the upload succeeded or encountered a revision conflict.
     */
    override suspend fun upload(
        path: String,
        sourcePath: String,
        expectedRev: String?,
    ): Result<CloudFileMeta> = withToken { token ->
        val response = uploadFile(path, FileUploadContent(sourcePath)) { body ->
            client.put("${itemUrl(path)}:/content") {
                bearerAuth(token)
                if (expectedRev != null) header("If-Match", expectedRev)
                body()
            }
        }
        // If-Match no longer matches — another device wrote first.
        response.metaOrConflictOr(conflictStatus = 412)
    }

    /**
     * Creates a file at the specified path without overwriting an existing file.
     *
     * @param path The file path within the OneDrive app folder.
     * @param sourcePath The path to the file to upload.
     * @return A successful result when the file is created, or a conflict result when a file already exists.
     */
    override suspend fun create(path: String, sourcePath: String, reserved: String?): Result<CloudFileMeta> = withToken { token ->
        // conflictBehavior=fail is Graph's native create-only: an existing file yields 409
        // instead of being overwritten, which we surface as a conflict so the caller falls back
        // to the merge path. encodedParameters keeps the "@"/"." literal (already URL-safe).
        val response = uploadFile(path, FileUploadContent(sourcePath)) { body ->
            client.put("${itemUrl(path)}:/content") {
                bearerAuth(token)
                url { encodedParameters.append("@microsoft.graph.conflictBehavior", "fail") }
                body()
            }
        }
        response.metaOrConflictOr(conflictStatus = 409)
    }

    /**
     * Maps a content-write response to the revision it produced, a sync conflict, or a storage error.
     *
     * A successful content PUT answers with the resulting DriveItem, so the new `eTag` comes from
     * the write itself rather than a follow-up item GET, which could otherwise observe another
     * device's later write.
     *
     * @param conflictStatus The HTTP status Graph uses to report the lost write (412 for `If-Match`, 409 for create-only).
     * @return The written revision, a conflict, or a mapped storage error.
     */
    private suspend fun HttpResponse.metaOrConflictOr(conflictStatus: Int): Result<CloudFileMeta> =
        writtenMetaOrConflictOr(json, PROVIDER_NAME, "eTag", conflictStatus)

    /**
     * Deletes the file at the specified path.
     *
     * Treats an already absent file as a successful deletion.
     *
     * @param path The path of the file to delete.
     * @return A successful result when the file is deleted or already absent; otherwise, the mapped storage error.
     */
    override suspend fun delete(path: String): Result<Unit> = withToken { token ->
        val response = client.delete(itemUrl(path)) { bearerAuth(token) }
        // Already absent counts as deleted — delete is idempotent.
        response.okOrAbsentOr(PROVIDER_NAME)
    }

    /**
     * Renames the app-folder item at [from] to [to]'s basename via a Graph metadata PATCH.
     *
     * Treats an already-absent item as success; an occupied destination surfaces as 409
     * (`nameAlreadyExists`) — Graph's `@microsoft.graph.conflictBehavior` is a content-upload
     * parameter and does not apply to a metadata PATCH, so the default no-overwrite behavior
     * stands.
     *
     * @param from The current path of the item within the app folder.
     * @param to The path whose basename becomes the item's new name.
     * @param rev The `eTag` of the item to rename; a conflict when it has another one.
     * @return A successful result when the item is renamed or already absent; otherwise, the
     * mapped storage error (including an occupied destination).
     */
    override suspend fun rename(from: String, to: String, rev: String): Result<Unit> = withToken { token ->
        val response = client.patch(itemUrl(from)) {
            bearerAuth(token)
            header("If-Match", rev)
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("name", cloudFileName(to)) }.toString())
        }
        // Another file, or other contents, at the path by now.
        if (response.status.value == 412) return@withToken Result.Err(SyncConflictException())
        // Already absent counts as renamed — rename is idempotent.
        response.okOrAbsentOr(PROVIDER_NAME)
    }

    /**
     * Fetches an item's revision (its DriveItem `eTag`) without its contents.
     *
     * @param path The path of the item within the app folder.
     * @return The item's metadata, `null` if it is not found, or an error result for other failures.
     */
    override suspend fun metadata(path: String): Result<CloudFileMeta?> = withToken(retryTransient = true) { token ->
        val response = client.get(itemUrl(path)) { bearerAuth(token) }
        when {
            response.status.isSuccess() -> {
                // The DriveItem `eTag` is the rev this provider guards uploads with (`If-Match`).
                // It comes from the same item GET that used to be read only for its status code.
                val eTag = json.topLevelString(response.bodyAsText(), "eTag")
                    ?: return@withToken Result.Err(CloudStorageException("Missing eTag in metadata"))
                Result.Ok(CloudFileMeta(eTag))
            }
            response.status.value == 404 -> Result.Ok(null)
            else -> mapError(response)
        }
    }

    /**
     * Lists the app folder's files whose name starts with [prefix] through its `/children`,
     * following `@odata.nextLink` verbatim until the last page. Each entry's server-side age comes from
     * the page's `Date` header and the item's `lastModifiedDateTime` ([CloudFileEntry.serverAgeMillis]).
     *
     * A 404 (the app folder has not been provisioned yet) is an empty listing. A `nextLink` that
     * does not point back at Microsoft Graph over HTTPS is refused rather than followed, since the
     * bearer token goes with it, and one already followed is a storage error rather than a loop.
     *
     * @param prefix The basename prefix to keep.
     * @return The matching files, or a mapped storage error.
     */
    override suspend fun list(prefix: String): Result<List<CloudFileEntry>> = withToken(retryTransient = true) { token ->
        val entries = mutableListOf<CloudFileEntry>()
        var pageUrl: String? = "$appRootUrl/children"
        var first = true
        // A link already followed would answer the same page again, and the loop would never end.
        val requestedUrls = mutableSetOf<String>()
        while (pageUrl != null) {
            if (!requestedUrls.add(pageUrl)) {
                return@withToken Result.Err(CloudStorageException("Repeated nextLink in children response"))
            }
            val response = client.get(pageUrl) {
                bearerAuth(token)
                // The first page names the fields and page size; a nextLink already carries both.
                if (first) {
                    url {
                        encodedParameters.append("\$select", "name,eTag,size,file,folder,lastModifiedDateTime")
                        encodedParameters.append("\$top", LIST_PAGE_SIZE.toString())
                    }
                }
            }
            if (first && response.status.value == 404) return@withToken Result.Ok(emptyList())
            if (!response.status.isSuccess()) {
                return@withToken mapError(response)
            }
            first = false
            val serverNow = response.serverNowMillis()
            val page = json.parseToJsonElement(response.bodyAsText()) as? JsonObject
                ?: return@withToken Result.Err(CloudStorageException("Malformed children response"))
            val items = page["value"] as? JsonArray
                ?: return@withToken Result.Err(CloudStorageException("Missing value in children response"))
            for (item in items) {
                val obj = item as? JsonObject ?: continue
                // A DriveItem is a file only when it carries the `file` facet.
                if (obj["file"] == null || obj["folder"] != null) continue
                val name = obj["name"]?.jsonPrimitive?.content ?: continue
                if (!name.startsWith(prefix)) continue
                val eTag = obj["eTag"]?.jsonPrimitive?.content
                    ?: return@withToken Result.Err(CloudStorageException("Missing eTag in children entry"))
                val size = obj["size"]?.jsonPrimitive?.longOrNull
                    ?: return@withToken Result.Err(CloudStorageException("Missing size in children entry"))
                val modified = obj["lastModifiedDateTime"]?.jsonPrimitive?.contentOrNull
                val age = ageByServerClock(serverNow, modified)
                entries += CloudFileEntry(name, eTag, size, age, parseServerTime(modified))
            }
            pageUrl = page["@odata.nextLink"]?.jsonPrimitive?.content
            if (pageUrl != null && !pageUrl.startsWith("$ONEDRIVE_GRAPH_BASE/")) {
                return@withToken Result.Err(CloudStorageException("Unexpected nextLink host in children response"))
            }
        }
        Result.Ok(entries)
    }

    /** The `Date` of a one-entry `/children`; also of its 404 (the app folder has not been provisioned yet). */
    override suspend fun serverNow(): Result<Long?> = withToken(retryTransient = true) { token ->
        val response = client.get("$appRootUrl/children") {
            bearerAuth(token)
            url {
                encodedParameters.append("\$select", "name")
                encodedParameters.append("\$top", "1")
            }
        }
        if (response.status.isSuccess() || response.status.value == 404) Result.Ok(response.serverNowMillis()) else mapError(response)
    }

    /**
     * Executes an operation with an available OneDrive access token.
     *
     * @param block The operation to execute with the access token.
     * @return The result produced by the operation.
     */
    /** [withCloudToken] for this provider; [retryTransient] marks a read (see [withCloudCredential]). */
    private suspend fun <T> withToken(retryTransient: Boolean = false, block: suspend (String) -> Result<T>): Result<T> =
        withCloudToken(accessTokenProvider, PROVIDER_NAME, retryTransient, block)

    /**
     * Converts a OneDrive response error into a storage error result.
     *
     * @param status The HTTP response status code.
     * @param body The response body containing error details.
     * @return An error result describing the OneDrive failure.
     */
    private suspend fun mapError(response: HttpResponse): Result.Err = response.cloudError(PROVIDER_NAME)

    /** Metadata / delete URL for the app-folder item (append `:/content` for the content stream). */
    private fun itemUrl(path: String): String = "$appRootUrl:/${cloudFileName(path)}"

    private val appRootUrl: String get() = "$ONEDRIVE_GRAPH_BASE/me/drive/special/approot"

    private companion object {
        /** The largest `$top` Graph accepts for `/children`, so a listing takes as few round trips as possible. */
        const val LIST_PAGE_SIZE = 999
    }
}
