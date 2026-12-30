package works.merc.keryx.app.data.cloud

import io.ktor.client.request.preparePost
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.CloudStorageFullException
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.MAX_SYNC_DB_SIZE_BYTES
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SyncConflictException

private const val PROVIDER_NAME = "Dropbox"

/** The error tag Dropbox answers a write with when the account has no space left. */
private const val INSUFFICIENT_SPACE = "insufficient_space"

/** Dropbox's `WriteError.conflict` tag: the one upload error that is a lost write guard. */
private const val CONFLICT = "conflict"

/**
 * [CloudStorage] backed by the Dropbox v2 REST API. [accessTokenProvider]
 * returns a currently-valid access token (refreshing it if needed); `Ok(null)` means the user is
 * not connected, and an `Err` that the credential could not be obtained right now.
 */
class DropboxStorage(
    private val client: HttpClient,
    private val accessTokenProvider: suspend () -> Result<String?>,
    private val json: Json = Json { ignoreUnknownKeys = true },
) : CloudStorage {

    private val apiBase = "https://api.dropboxapi.com"
    private val contentBase = "https://content.dropboxapi.com"

    /**
     * Authenticates the configured Dropbox account.
     *
     * @return A successful result when authentication succeeds, or a mapped storage error otherwise.
     */
    override suspend fun authenticate(): Result<Unit> = withToken(retryTransient = true) { token ->
        client.post("$apiBase/2/users/get_current_account") {
            bearerAuth(token)
        }.okOr(PROVIDER_NAME)
    }

    /**
     * Streams a file to disk and returns its Dropbox revision.
     *
     * @param path The path of the file to download.
     * @param destPath The local file to write the contents to.
     * @return A result containing the downloaded revision, or a storage error.
     */
    override suspend fun download(path: String, destPath: String): Result<CloudFileMeta> = withToken(retryTransient = true) { token ->
        // `preparePost` + `execute` streams the body: a plain `post` would read the whole file into memory before
        // `writeBodyToFile` copies it to disk and checks its size.
        client.preparePost("$contentBase/2/files/download") {
            fileDownload(path)
            bearerAuth(token)
            header("Dropbox-API-Arg", buildJsonObject { put("path", path) }.toString())
        }.execute { response -> saveDownload(response, destPath) }
    }

    /** Streams a successful download [response] to [destPath], or maps a failed one. */
    private suspend fun saveDownload(response: HttpResponse, destPath: String): Result<CloudFileMeta> {
        if (!response.status.isSuccess()) {
            return mapError(response)
        }
        val resultHeader = response.headers["dropbox-api-result"]
            ?: return Result.Err(CloudStorageException("Missing Dropbox-API-Result header"))
        val rev = json.topLevelString(resultHeader, "rev")
            ?: return Result.Err(CloudStorageException("Missing rev in metadata"))
        // Read the rev before the body: the metadata rides in a header, so a failure to parse it
        // costs nothing, whereas streaming first would write a file we then throw away.
        response.writeBodyToFile(destPath, MAX_SYNC_DB_SIZE_BYTES)
        return Result.Ok(CloudFileMeta(rev))
    }

    /**
     * Uploads file data to Dropbox, optionally requiring a specific revision.
     *
     * @param path The Dropbox path for the file.
     * @param sourcePath The path to the file to upload.
     * A revision-checked write (non-null [expectedRev]) is sent with `strict_conflict: true`. Without it,
     * Dropbox's `update` write mode writes the file when the path no longer refers to anything ("If the
     * target path doesn't refer to anything, the file is always written; no conflict." — `WriteMode` in
     * Dropbox's `files.stone`), so a file removed between the caller's read and this write would be
     * created again, against [CloudStorage.upload]'s contract. `CommitInfo.strict_conflict` makes such a
     * write a conflict even if the existing file has been deleted.
     *
     * It also makes a write of contents identical to the existing file's a conflict. That never applies
     * here: every revision-checked caller writes contents that differ from what is there —
     * `DeltaSync.writePointer` writes a freshly minted generation, and `LegacyCloudFile` writes the stub
     * only over a file that is not already the stub.
     *
     * @param expectedRev The revision that must currently exist for the update to succeed, or `null` to overwrite.
     * @return A successful result, a conflict result when the expected revision is stale or the file is gone,
     * or a mapped failure.
     */
    override suspend fun upload(
        path: String,
        sourcePath: String,
        expectedRev: String?,
    ): Result<CloudFileMeta> = withToken { token ->
        val mode = if (expectedRev != null) {
            buildJsonObject { put(".tag", "update"); put("update", expectedRev) }
        } else {
            buildJsonObject { put(".tag", "overwrite") }
        }
        val response = postUpload(token, path, mode, sourcePath, strictConflict = expectedRev != null)
        // A rev-guarded update that loses the race, or finds the file gone, answers 409 path/conflict.
        response.metaOrConflictOr()
    }

    /**
     * Creates a new file at the specified path without overwriting an existing file.
     *
     * @param path The Dropbox path where the file will be created.
     * @param sourcePath The path to the file to upload.
     * @return A successful result when the file is created, or an error result for failures including an existing file conflict.
     */
    override suspend fun create(path: String, sourcePath: String, reserved: String?): Result<CloudFileMeta> = withToken { token ->
        // WriteMode "add" is create-only: if the file already exists Dropbox answers 409 path/conflict
        // (with autorename=false it does not silently create a copy), which we surface as a
        // conflict rather than overwriting.
        val response = postUpload(token, path, buildJsonObject { put(".tag", "add") }, sourcePath)
        response.metaOrConflictOr()
    }

    /**
     * Uploads [sourcePath] to [path] through `files/upload` with the given write [mode].
     *
     * `autorename` is always false, so a create-only or rev-guarded write that loses answers 409
     * `path/conflict` instead of silently writing a renamed copy.
     *
     * @param strictConflict Whether to send `strict_conflict: true`, so an `update` write to a path
     * that no longer refers to anything is a conflict instead of creating the file (see [upload]).
     * Left out of the request otherwise, which is Dropbox's default (`false`).
     * @return The raw upload response.
     */
    private suspend fun postUpload(
        token: String,
        path: String,
        mode: JsonObject,
        sourcePath: String,
        strictConflict: Boolean = false,
    ): HttpResponse {
        val arg = buildJsonObject {
            put("path", path)
            put("mode", mode)
            put("autorename", false)
            if (strictConflict) put("strict_conflict", true)
        }.toString()
        return uploadFile(path, FileUploadContent(sourcePath)) { body ->
            client.post("$contentBase/2/files/upload") {
                bearerAuth(token)
                header("Dropbox-API-Arg", arg)
                body()
            }
        }
    }

    /**
     * Maps a `files/upload` response to the `rev` it produced (read from the FileMetadata the
     * write answers with), a sync conflict, or a storage error.
     *
     * Dropbox answers every `UploadError` with 409, so the status alone says nothing. Only
     * `path/conflict` (`UploadError.path` → `WriteError.conflict`: a file is at the path, or a
     * rev-guarded `strict_conflict` update finds another revision or none) is a lost write guard,
     * [SyncConflictException]. `path/insufficient_space` is [CloudStorageFullException]. Every other
     * 409 (`path/too_many_write_operations`, `path/disallowed_name`, `path/no_write_permission`,
     * `payload_too_large`, …) wrote nothing and is a plain storage error: taken as a conflict, a send's
     * `create` would count a file as there that never reached the cloud, and a pointer write would be
     * taken as lost to another device's.
     */
    private suspend fun HttpResponse.metaOrConflictOr(): Result<CloudFileMeta> {
        if (status.value == 409) {
            val body = bodyAsText()
            return when (uploadErrorReason(body)) {
                CONFLICT -> Result.Err(SyncConflictException())
                INSUFFICIENT_SPACE -> Result.Err(CloudStorageFullException("$PROVIDER_NAME has no space left (HTTP 409)"))
                else -> mapError(409, body)
            }
        }
        return writtenMetaOrConflictOr(json, PROVIDER_NAME, "rev", conflictStatus = 409)
    }

    /**
     * The `WriteError` tag of a Dropbox `files/upload` error [body] (`{"error":{".tag":"path","reason":{".tag":…}}}`):
     * [CONFLICT], [INSUFFICIENT_SPACE], another tag, or `null` when the error is not a `path` one (or the body is not
     * one). Falls back to the `error_summary` (`path/<tag>/…`) when the structured error is missing.
     */
    private fun uploadErrorReason(body: String): String? {
        val obj = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonObject ?: return null
        val error = obj["error"] as? JsonObject
        if (error != null) {
            if ((error[".tag"] as? JsonPrimitive)?.content != "path") return null
            return ((error["reason"] as? JsonObject)?.get(".tag") as? JsonPrimitive)?.content
        }
        val summary = (obj["error_summary"] as? JsonPrimitive)?.content ?: return null
        return summary.split('/').takeIf { it.size >= 2 && it[0] == "path" }?.get(1)
    }

    /**
     * Fetches a file's revision without its contents.
     *
     * @param path The Dropbox path to check.
     * @return The file's metadata, `null` if the path is not found, or an error result for other failures.
     */
    override suspend fun metadata(path: String): Result<CloudFileMeta?> = withToken(retryTransient = true) { token ->
        val response = postJson(token, "$apiBase/2/files/get_metadata", buildJsonObject { put("path", path) })
        when {
            response.status.isSuccess() -> {
                // `rev` is what an update-mode upload is guarded on, and what the caller compares
                // against the last revision it merged. This is the same response that used to be
                // read only for its status code.
                val rev = json.topLevelString(response.bodyAsText(), "rev")
                    ?: return@withToken Result.Err(CloudStorageException("Missing rev in metadata"))
                Result.Ok(CloudFileMeta(rev))
            }
            response.status.value == 409 -> response.okIfConflictBodyContains("path/not_found", absent = null)
            else -> mapError(response)
        }
    }

    /**
     * Deletes a file or folder, treating an already-absent path as a successful deletion.
     *
     * @param path The Dropbox path to delete.
     * @return A result indicating whether the deletion succeeded.
     */
    override suspend fun delete(path: String): Result<Unit> = withToken { token ->
        val response = postJson(token, "$apiBase/2/files/delete_v2", buildJsonObject { put("path", path) })
        when {
            response.status.isSuccess() -> Result.Ok(Unit)
            // delete_v2 reports an already-absent path as 409 with a "not_found" error summary.
            // Treat that as success so delete is idempotent.
            response.status.value == 409 -> response.okIfConflictBodyContains("not_found", absent = Unit)
            else -> mapError(response)
        }
    }

    /**
     * Renames (moves) a file, without overwriting an existing destination.
     *
     * A move takes no revision, so contents written between the check of [rev] and the move are moved too. The move's own
     * answer tells (`content_hash`): the file is then moved back, and the result is a conflict like that of a revision
     * that did not match. Only if it cannot be moved back does it stay at [to].
     *
     * @param from The current Dropbox path.
     * @param to The destination Dropbox path.
     * @param rev The revision of the file to move; a conflict when the path holds another one.
     * @return A successful result when the file is moved or the source is already absent;
     * otherwise, a mapped storage error (including an occupied destination).
     */
    override suspend fun rename(from: String, to: String, rev: String): Result<Unit> = withToken { token ->
        // Moved by its id, so that another file at the path by then is left alone.
        val found = postJson(token, "$apiBase/2/files/get_metadata", buildJsonObject { put("path", from) })
        if (found.status.value == 409) return@withToken found.okIfConflictBodyContains("path/not_found", absent = Unit)
        if (!found.status.isSuccess()) return@withToken mapError(found)
        val body = found.bodyAsText()
        val id = json.topLevelString(body, "id") ?: return@withToken Result.Err(CloudStorageException("Missing id in metadata"))
        if (json.topLevelString(body, "rev") != rev) return@withToken Result.Err(SyncConflictException())
        // move_v2 with autorename=false is a plain rename: it never silently creates "(1)"
        // copies, so an occupied destination surfaces as a conflict instead of being papered over.
        val response = move(token, id, to)
        when {
            response.status.isSuccess() -> {
                val before = json.topLevelString(body, "content_hash")
                val moved = (json.parseToJsonElement(response.bodyAsText()) as? JsonObject)?.get("metadata") as? JsonObject
                val after = (moved?.get("content_hash") as? JsonPrimitive)?.contentOrNull
                if (before == null || after == null || before == after) return@withToken Result.Ok(Unit)
                Log.warn(CLOUD_LOG_TAG, "Dropbox moved contents written after the check; moving them back")
                val back = move(token, id, from)
                when {
                    back.status.isSuccess() -> Result.Err(SyncConflictException())
                    // Another file has the name by now, or the moved one is gone: the caller looks at what is there.
                    back.status.value == 409 -> {
                        Log.warn(CLOUD_LOG_TAG, "Dropbox could not move them back; they stay in the archive")
                        Result.Err(SyncConflictException())
                    }
                    else -> mapError(back)
                }
            }
            // "from_lookup/not_found" is the source being absent — idempotent success. Matching
            // the tagged path (rather than a bare "not_found") keeps a "to/conflict" or
            // "to/malformed_path" error from being swallowed as success.
            response.status.value == 409 -> response.okIfConflictBodyContains("from_lookup/not_found", absent = Unit)
            else -> mapError(response)
        }
    }

    /** Moves the file [id] to [to], never under another name than that. */
    private suspend fun move(token: String, id: String, to: String): HttpResponse = postJson(
        token,
        "$apiBase/2/files/move_v2",
        buildJsonObject {
            put("from_path", id)
            put("to_path", to)
            put("autorename", false)
        },
    )

    /**
     * Lists the app folder's files whose name starts with [prefix] through `files/list_folder`,
     * then `files/list_folder/continue` for as long as Dropbox reports `has_more`; a cursor already
     * used is a storage error rather than a loop. Each entry's server-side age comes from the page's
     * `Date` header and the entry's `server_modified` ([CloudFileEntry.serverAgeMillis]).
     *
     * Sync paths are flat (`/keryx.db.gz`), so the app folder's root (`""`) holds every one of them.
     * A 409 `path/not_found` (nothing ever written to the app folder) is an empty listing.
     *
     * @param prefix The basename prefix to keep.
     * @return The matching files, or a mapped storage error.
     */
    override suspend fun list(prefix: String): Result<List<CloudFileEntry>> = withToken(retryTransient = true) { token ->
        val entries = mutableListOf<CloudFileEntry>()
        var response = postJson(token, "$apiBase/2/files/list_folder", buildJsonObject { put("path", "") })
        // A cursor already used would answer the same page again, and the loop would never end.
        val seenCursors = mutableSetOf<String>()
        while (true) {
            if (!response.status.isSuccess()) {
                if (response.status.value == 409) {
                    return@withToken response.okIfConflictBodyContains("path/not_found", absent = emptyList())
                }
                return@withToken mapError(response)
            }
            val serverNow = response.serverNowMillis()
            val page = json.parseToJsonElement(response.bodyAsText()) as? JsonObject
                ?: return@withToken Result.Err(CloudStorageException("Malformed list_folder response"))
            val items = page["entries"] as? JsonArray
                ?: return@withToken Result.Err(CloudStorageException("Missing entries in list_folder response"))
            for (item in items) {
                val obj = item as? JsonObject ?: continue
                if (obj[".tag"]?.jsonPrimitive?.content != "file") continue
                val name = obj["name"]?.jsonPrimitive?.content ?: continue
                if (!name.startsWith(prefix)) continue
                val rev = obj["rev"]?.jsonPrimitive?.content
                    ?: return@withToken Result.Err(CloudStorageException("Missing rev in list_folder entry"))
                val size = obj["size"]?.jsonPrimitive?.longOrNull
                    ?: return@withToken Result.Err(CloudStorageException("Missing size in list_folder entry"))
                val modified = obj["server_modified"]?.jsonPrimitive?.contentOrNull
                val age = ageByServerClock(serverNow, modified)
                entries += CloudFileEntry(name, rev, size, age, parseServerTime(modified))
            }
            if (page["has_more"]?.jsonPrimitive?.booleanOrNull != true) break
            val cursor = page["cursor"]?.jsonPrimitive?.content
                ?: return@withToken Result.Err(CloudStorageException("Missing cursor in list_folder response"))
            if (!seenCursors.add(cursor)) {
                return@withToken Result.Err(CloudStorageException("Repeated cursor in list_folder response"))
            }
            response = postJson(token, "$apiBase/2/files/list_folder/continue", buildJsonObject { put("cursor", cursor) })
        }
        Result.Ok(entries)
    }

    /** The `Date` of a one-entry `files/list_folder`; also of its 409 `path/not_found` (nothing ever written to the app folder). */
    override suspend fun serverNow(): Result<Long?> = withToken(retryTransient = true) { token ->
        val response = postJson(
            token, "$apiBase/2/files/list_folder",
            buildJsonObject {
                put("path", "")
                put("limit", 1)
            },
        )
        when {
            response.status.isSuccess() -> Result.Ok(response.serverNowMillis())
            response.status.value == 409 -> response.okIfConflictBodyContains("path/not_found", absent = response.serverNowMillis())
            else -> mapError(response)
        }
    }

    /** POSTs [body] as JSON to the RPC endpoint [url], authorized with [token]. */
    private suspend fun postJson(token: String, url: String, body: JsonObject): HttpResponse =
        client.post(url) {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }

    /**
     * Maps a 409 response: [absent] when its error body contains [notFoundMarker] (the path is
     * already absent, which the caller treats as done), otherwise a mapped storage error.
     */
    private suspend fun <T> HttpResponse.okIfConflictBodyContains(notFoundMarker: String, absent: T): Result<T> {
        val body = bodyAsText()
        return if (body.contains(notFoundMarker)) Result.Ok(absent) else mapError(409, body)
    }

    /**
     * Executes an operation with a valid Dropbox access token.
     *
     * @param block The operation to execute with the access token.
     * @return The result produced by the operation.
     */
    /** [withCloudToken] for this provider; [retryTransient] marks a read (see [withCloudCredential]). */
    private suspend fun <T> withToken(retryTransient: Boolean = false, block: suspend (String) -> Result<T>): Result<T> =
        withCloudToken(accessTokenProvider, PROVIDER_NAME, retryTransient, block)

    /**
     * Converts a Dropbox API failure response into a storage error result.
     *
     * @param status The HTTP status code returned by Dropbox.
     * @param body The response body containing error details.
     * @return An error result representing the Dropbox failure.
     */
    private fun mapError(status: Int, body: String): Result.Err = cloudStorageError(PROVIDER_NAME, status, body)

    /** [mapError] for a whole [response], whose `Retry-After` it reads as well (see [cloudStorageError]). */
    private suspend fun mapError(response: HttpResponse): Result.Err = response.cloudError(PROVIDER_NAME)
}
