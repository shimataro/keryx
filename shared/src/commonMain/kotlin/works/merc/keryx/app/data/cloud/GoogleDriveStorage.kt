package works.merc.keryx.app.data.cloud

import works.merc.keryx.app.core.CloudDownloadTooLargeException
import io.ktor.client.request.prepareGet
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.delay
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.random.Random
import works.merc.keryx.app.core.CloudRateLimitedException
import works.merc.keryx.app.core.CloudStorageFullException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.MAX_SYNC_DB_SIZE_BYTES
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SyncConflictException
import works.merc.keryx.app.core.map
import works.merc.keryx.app.core.valueOrElse

private const val PROVIDER_NAME = "Google Drive"

/**
 * [CloudStorage] backed by the Google Drive API v3, storing the sync DB in the
 * hidden `appDataFolder` special space (scope `drive.appdata`) — the closest
 * analog to Dropbox's dedicated app folder, invisible in the user's regular Drive.
 *
 * [accessTokenProvider] returns a currently-valid access token (refreshing it if
 * needed); `Ok(null)` means the user is not connected, and an `Err` that the credential could not
 * be obtained right now.
 *
 * Optimistic concurrency uses the opaque `rev` `<file id>:<version>`. `version` is a
 * monotonically increasing counter, but only per file: two files can carry the same one,
 * so the id goes into the `rev` as well. Racing first uploads can leave two files of the
 * same name (see [resolveCreateRace]), and a device whose lookup later moves from its own
 * file to the winner's must see a different `rev` — otherwise a matching `version` would
 * make it skip downloading the winner's file and let its next upload overwrite that file
 * unmerged. A `rev` recorded by an older build (the `version` alone) matches nothing, which
 * costs one extra download and merge, or one conflict retry, and nothing else.
 *
 * Drive has no native compare-and-set for content updates, so an [upload] with a
 * non-null `expectedRev` re-reads the current `rev` and fails with
 * [SyncConflictException] if it changed since the caller's [download]. The file the expected `rev`
 * names is read by its id (`files.get`), since the name query can lag behind a write (`files.list`'s
 * listing lag); a file of a lower id the name query shows comes first, if a read by its id confirms it
 * still carries the name (see [fileToReplace]). A revision-checked upload never creates a file: one that
 * is gone or renamed is a conflict, as it is for every provider. An overwrite landing between that check
 * and the write is not detected. Only the sync pointer and the pre-delta stub are ever replaced this way:
 * a lost pointer write costs no data, since the generation it named is taken up later, but an older
 * build's write of the stub can be lost. Closing the window needs a server-side precondition Drive does not
 * offer — see "Google Drive: an upload can overwrite another device's upload unnoticed" in
 * docs/known-issues.md.
 */
class GoogleDriveStorage(
    private val client: HttpClient,
    private val accessTokenProvider: suspend () -> Result<String?>,
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val maxDownloadBytes: Long = MAX_SYNC_DB_SIZE_BYTES,
) : CloudStorage {

    private val apiBase = "https://www.googleapis.com/drive/v3"
    private val uploadBase = "https://www.googleapis.com/upload/drive/v3"

    /**
     * Verifies access to the Google Drive app-data folder.
     *
     * @return A successful result when access is available; otherwise, a mapped storage error.
     */
    override suspend fun authenticate(): Result<Unit> = withToken(retryTransient = true) { token ->
        val response = client.get("$apiBase/files") {
            bearerAuth(token)
            url {
                parameters.append("spaces", APP_DATA_FOLDER)
                parameters.append("pageSize", "1")
                parameters.append("fields", "files(id)")
            }
        }
        if (response.status.isSuccess()) Result.Ok(Unit) else mapError(response)
    }

    /**
     * Streams the file identified by the basename of the specified path to disk.
     *
     * @param path The path whose basename identifies the file.
     * @param destPath The local file to write the contents to.
     * @return The downloaded file's Google Drive revision.
     */
    override suspend fun download(path: String, destPath: String): Result<CloudFileMeta> = downloadByName(path, destPath, onFound = {})

    /**
     * [download], calling [onFound] with the revision of the file the name lookup resolved, before its contents are
     * requested ([downloadListed]'s fallback) — again for every attempt [withToken] runs. [onFound] may suspend; see
     * [CloudStorage.downloadListed].
     */
    private suspend fun downloadByName(path: String, destPath: String, onFound: suspend (rev: String) -> Unit): Result<CloudFileMeta> =
        withToken(retryTransient = true) { token ->
            val file = findFile(token, cloudFileName(path)).valueOrElse { return@withToken it }
                ?: return@withToken Result.Err(CloudStorageException("File not found: ${cloudFileName(path)}"))
            onFound(file.rev)
            // The rev came from the name lookup above, which is the same read this download is
            // already based on — no extra request to learn what was just fetched.
            getMedia(token, file.id, path) { response -> saveMedia(response, destPath, file) }
        }

    /**
     * Downloads [entry] by the file id its listing `rev` carries, skipping [download]'s name lookup
     * (one request per file instead of two).
     *
     * Falls back to [download] when the rev holds no id (one this storage did not list) or the id
     * is gone (404) — a file of the same name created after the listing has the same content, since
     * the callers' file names are content hashes. A fallback reports the file its name lookup resolved to [onFound]
     * before requesting its contents, so a caller learns of that copy even when its download then fails.
     */
    override suspend fun downloadListed(entry: CloudFileEntry, destPath: String, onFound: suspend (rev: String) -> Unit): Result<CloudFileMeta> {
        val file = DriveFile.fromRev(entry.rev) ?: return downloadByName("/${entry.name}", destPath, onFound)
        var missing = false
        val result = withToken(retryTransient = true) { token ->
            getMedia(token, file.id, "/${entry.name}") { response ->
                if (response.status.value == 404) {
                    missing = true
                    Result.Err(CloudStorageException("File not found: ${entry.name}"))
                } else {
                    saveMedia(response, destPath, file)
                }
            }
        }
        return if (missing) downloadByName("/${entry.name}", destPath, onFound) else result
    }

    override val permitsDuplicateNames: Boolean get() = true

    override fun isSameFile(rev: String, other: String): Boolean {
        val id = DriveFile.fromRev(rev)?.id
        return id != null && id == DriveFile.fromRev(other)?.id
    }

    /**
     * The current revision of the file [entry] names, read from the file itself by the id its `rev` carries
     * (`files.get`) rather than through [metadata]'s name lookup, which `files.list`'s listing lag can leave
     * without the file for a while after a write. `null` when that file is gone (404), trashed, or no longer
     * carries [entry]'s name. Falls back to [metadata] when the rev holds no id (one this storage did not report).
     */
    override suspend fun metadataListed(entry: CloudFileEntry): Result<CloudFileMeta?> {
        val file = DriveFile.fromRev(entry.rev) ?: return metadata("/${entry.name}")
        return withToken(retryTransient = true) { token ->
            getFileById(token, file.id, entry.name).map { found -> found?.let { CloudFileMeta(it.rev) } }
        }
    }

    /**
     * The file [id] read by its id (`files.get`), which — unlike [findFile]'s name query — `files.list`'s listing lag
     * does not affect. `null` when that file is gone (404), trashed, or no longer carries [name].
     */
    private suspend fun getFileById(token: String, id: String, name: String): Result<DriveFile?> {
        val response = client.get("$apiBase/files/$id") {
            bearerAuth(token)
            url { parameters.append("fields", "id,name,version,trashed") }
        }
        if (response.status.value == 404) return Result.Ok(null)
        if (!response.status.isSuccess()) return mapError(response)
        val obj = json.parseToJsonElement(response.bodyAsText()) as? JsonObject
            ?: return Result.Err(CloudStorageException("Malformed file metadata response"))
        if (obj["trashed"]?.jsonPrimitive?.content == "true") return Result.Ok(null)
        if (obj["name"]?.jsonPrimitive?.content != name) return Result.Ok(null)
        return parseDriveFile(obj)
    }

    /**
     * Requests the contents of the file [id], a copy of [path], and hands the response to [block] while its body is still
     * arriving: a plain `get` would read the whole file into memory first.
     */
    private suspend fun <T> getMedia(token: String, id: String, path: String, block: suspend (HttpResponse) -> T): T =
        client.prepareGet("$apiBase/files/$id") {
            fileDownload(path)
            bearerAuth(token)
            url { parameters.append("alt", "media") }
        }.execute(block)

    /** Streams a successful contents [response] of [file] to [destPath], or maps a failed one. */
    private suspend fun saveMedia(response: HttpResponse, destPath: String, file: DriveFile): Result<CloudFileMeta> {
        if (!response.status.isSuccess()) {
            return mapError(response)
        }
        try {
            response.writeBodyToFile(destPath, maxDownloadBytes)
        } catch (e: CloudDownloadTooLargeException) {
            throw CloudDownloadTooLargeException(e.messageText, file.rev)
        }
        return Result.Ok(CloudFileMeta(file.rev))
    }

    override suspend fun upload(
        path: String,
        sourcePath: String,
        expectedRev: String?,
    ): Result<CloudFileMeta> = withToken { token ->
        val name = cloudFileName(path)
        val existing = fileToReplace(token, name, expectedRev).valueOrElse { return@withToken it }
        // A revision-checked write never creates the file: one gone, trashed or renamed is a conflict, as a missing file is
        // for every provider.
        if (existing == null && expectedRev != null) return@withToken Result.Err(SyncConflictException())
        if (existing == null) {
            createFile(token, name, sourcePath).map { CloudFileMeta(it.rev) }
        } else {
            // Client-side optimistic concurrency: bail if the remote changed since download(). Drive
            // cannot make this check part of the write — see the class KDoc for the window it leaves.
            if (expectedRev != null && existing.rev != expectedRev) {
                return@withToken Result.Err(SyncConflictException())
            }
            updateFile(token, existing.id, name, sourcePath)
        }
    }

    /**
     * The file [upload] is to check [expectedRev] against and replace: the one [findFile] picks, or without [expectedRev]
     * just that. The name query can go on showing a file renamed a moment ago as it was, so with [expectedRev] no file is
     * taken from it as shown: one of a lower id counts only if it still has [name], and the expected file itself is read by
     * its id — renamed, it is an archive, which must not be written to. `null` when that file is gone or renamed.
     */
    private suspend fun fileToReplace(token: String, name: String, expectedRev: String?): Result<DriveFile?> {
        val shown = listFilesByName(token, name).valueOrElse { return it }.sortedBy { it.id }
        val expectedId = expectedRev?.let(DriveFile::fromRev)?.id ?: return Result.Ok(shown.firstOrNull())
        for (file in shown.filter { it.id < expectedId }) {
            getFileById(token, file.id, name).valueOrElse { return it }?.let { return Result.Ok(it) }
        }
        return getFileById(token, expectedId, name)
    }

    /**
     * Creates a new file without overwriting an existing file.
     *
     * With [reserved] (a [reserveCreate] result), the file is created under the id it reserved, so [metadataListed]
     * of that id answers whether this create reached Drive even if its response was lost.
     *
     * @param path The sync path identifying the file.
     * @param sourcePath The path to the file to upload.
     * @param reserved The rev [reserveCreate] returned, whose id the file is created under; `null` lets Drive pick one.
     * @return `Ok` when the file is created successfully, or an error if the file already exists or creation fails.
     */
    override suspend fun create(path: String, sourcePath: String, reserved: String?): Result<CloudFileMeta> {
        val reservedId = reserved?.let {
            DriveFile.fromRev(it)?.id ?: return Result.Err(CloudStorageException("Not a reserved Google Drive file id: $it"))
        }
        return createAs(path, sourcePath, reservedId)
    }

    /** [create], under the file id [reservedId] when given. */
    private suspend fun createAs(path: String, sourcePath: String, reservedId: String?): Result<CloudFileMeta> = withToken { token ->
        val name = cloudFileName(path)
        // Drive has no atomic create-if-absent, so check first and fail with a conflict when the
        // file already exists rather than overwriting it. Two creates racing past this check each
        // produce a file of their own; resolveCreateRace reconciles them afterwards, but only as far
        // as Drive's listing shows the other file (see its KDoc and docs/known-issues.md).
        val existing = findFile(token, name).valueOrElse { return@withToken it }
        if (existing != null) {
            Result.Err(SyncConflictException())
        } else {
            when (val created = createFile(token, name, sourcePath, reservedId)) {
                is Result.Err -> created
                is Result.Ok -> resolveCreateRace(token, name, created.value)
            }
        }
    }

    /**
     * Reserves a file id for a later [create] through `files.generateIds` (`count=1`, `space=appDataFolder`,
     * `type=files`), returned as a rev of that id ([DriveFile.rev], version `0`) — the form [metadataListed] reads, so
     * a caller holding it can ask the file by its id: 404 (absent) until a create under it lands. A read: it creates
     * nothing, so it is retried like one.
     *
     * @param path Unused: an id generated for the app-data space serves any name.
     * @return The reservation, or a mapped storage error.
     */
    override suspend fun reserveCreate(path: String): Result<String?> = withToken(retryTransient = true) { token ->
        val response = client.get("$apiBase/files/generateIds") {
            bearerAuth(token)
            url {
                parameters.append("count", "1")
                parameters.append("space", APP_DATA_FOLDER)
                parameters.append("type", "files")
            }
        }
        if (!response.status.isSuccess()) return@withToken mapError(response)
        val id = (json.parseToJsonElement(response.bodyAsText()) as? JsonObject)
            ?.get("ids")?.let { it as? JsonArray }?.firstOrNull()?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotEmpty() }
            ?: return@withToken Result.Err(CloudStorageException("Missing ids in files.generateIds response"))
        Result.Ok(DriveFile(id, RESERVED_VERSION).rev)
    }

    /**
     * [CloudStorage.createReserved]: the create sent again under the id [reserved] carries, with no name lookup first, so
     * Drive itself answers whether the id was used — "Use a pre-generated ID to upload files" in
     * https://developers.google.com/workspace/drive/api/guides/manage-uploads: uploads with pre-generated ids can be
     * retried safely after an indeterminate error or timeout, and once the create succeeded a retry gets `409 Conflict`
     * and no duplicate is created. `files.create` documents no other 409, so a 409 here is
     * [ReservedCreate.ReservationUsed]. Whether an id whose file was since deleted also gets a 409 is not documented; it
     * is taken to (see "Google Drive: an upload can overwrite another device's upload unnoticed" in
     * docs/known-issues.md). A create that went through is reconciled with any file of the same name created meanwhile
     * ([resolveCreateRace]): losing fails with [SyncConflictException] after a best-effort delete of this one. The
     * listing that decides may not show this request's file yet, so the file kept may have the lower id; should the
     * delete fail, [findFile]'s lowest-id rule may later pick this one — a duplicate of the name, handled as any Google
     * Drive duplicate is ([deleteDuplicates], the sync's duplicate-pointer handling and its self-repair). Taking this
     * request's own file into the minimum would not help: this device would then delete the file another device, seeing
     * only its own, believes won.
     */
    override suspend fun createReserved(path: String, sourcePath: String, reserved: String): Result<ReservedCreate> {
        val reservedId = DriveFile.fromRev(reserved)?.id
            ?: return Result.Err(CloudStorageException("Not a reserved Google Drive file id: $reserved"))
        return withToken { token ->
            val name = cloudFileName(path)
            val response = postCreate(token, name, sourcePath, reservedId)
            if (response.status == HttpStatusCode.Conflict) return@withToken Result.Ok(ReservedCreate.ReservationUsed)
            if (!response.status.isSuccess()) return@withToken mapError(response)
            val created = createdFile(token, name, response).valueOrElse { return@withToken it }
            resolveCreateRace(token, name, created).map { ReservedCreate.Created(it) }
        }
    }

    /**
     * Reconciles duplicate files created concurrently by retaining the file with the lowest ID.
     *
     * A listing that shows only the file we just created is not proof no one else is racing —
     * Drive's list index is not guaranteed to already reflect a just-completed create from a
     * concurrently racing device — so a solitary result is re-checked once more before being
     * trusted. That narrows the false-winner window but cannot close it: with no atomic
     * create-if-absent and no consistent listing, Drive offers nothing to close it with. A
     * device that wrongly believes it won keeps writing to its own file until the listing
     * catches up and [findFile]'s lowest-id rule moves it to the winner's. That move changes the
     * `rev` it sees (the id is part of it), so its next sync downloads and merges the winner's
     * file before uploading; its own file is left behind unused — see "Google Drive: an upload
     * can overwrite another device's upload unnoticed" in docs/known-issues.md.
     *
     * @param token The Google Drive access token.
     * @param name The file name shared by the concurrent creations.
     * @param created The file created by the current operation, as returned by its own write.
     * @return `Result.Ok` if the current file is retained and duplicates are deleted; a conflict error if another file wins.
     */
    private suspend fun resolveCreateRace(token: String, name: String, created: DriveFile): Result<CloudFileMeta> {
        var rechecked = false
        while (true) {
            val files = listFilesByName(token, name).valueOrElse { return it }
            val winner = files.minByOrNull { it.id }
            if (winner == null) {
                return Result.Err(CloudStorageException("Created file disappeared immediately"))
            }
            if (winner.id != created.id) {
                // Lost the race — delete the file we just created so it does not linger as an orphan
                // (the winner may have listed before ours became visible and so never sees it to clean
                // up). Best-effort: a failed cleanup must not mask the conflict signal, and a
                // double-delete with the winner is safe (404 == Ok). This listing may not show ours yet,
                // so ours may have the lower id: a failed cleanup then leaves a duplicate findFile's
                // lowest-id rule may later pick, handled as any duplicate is (deleteDuplicates, the sync's
                // duplicate-pointer handling and self-repair). The sync flow will then download the
                // winner's file and retry.
                deleteById(token, created.id)
                return Result.Err(SyncConflictException())
            }
            if (files.size == 1 && !rechecked) {
                rechecked = true
                delay(RACE_RECHECK_DELAY_MS)
                continue
            }
            // We are the winner — safely delete every duplicate.
            deleteAll(token, files, keepId = winner.id).valueOrElse { return it }
            // We won, so the retained file is the one we created — report the rev its *own*
            // write returned, not the one this listing just read. The listing happens up to
            // RACE_RECHECK_DELAY_MS after that write, and a racing device's upload() landing in
            // between bumps our file's version; returning that would tell SyncRepository we had
            // merged a revision we never saw, and the next sync would skip downloading it.
            // Reporting a *stale* version is safe by comparison: it only costs one extra
            // download+merge next cycle.
            return Result.Ok(CloudFileMeta(created.rev))
        }
    }

    /**
     * Deletes all matching files for the specified path.
     *
     * @param path The sync path identifying the files to delete.
     * @return `Result.Ok` when all matching files are deleted or none exist; otherwise, the first deletion or lookup error.
     */
    override suspend fun delete(path: String): Result<Unit> = withToken { token ->
        val files = listFilesByName(token, cloudFileName(path)).valueOrElse { return@withToken it }
        deleteAll(token, files)
    }

    /**
     * Keeps the file [findFile] picks for [path] — the lowest id, which every device reads — and deletes the other files
     * of that name.
     */
    override suspend fun deleteDuplicates(path: String): Result<Unit> = withToken { token ->
        val files = listFilesByName(token, cloudFileName(path)).valueOrElse { return@withToken it }
        val keep = files.minByOrNull { it.id } ?: return@withToken Result.Ok(Unit)
        deleteAll(token, files, keepId = keep.id)
    }

    /**
     * Deletes every file in [files] except the one whose id is [keepId], in list order.
     *
     * @return `Result.Ok` once all are deleted (or there was nothing to delete); otherwise, the first
     * deletion error, leaving the remaining files untouched.
     */
    private suspend fun deleteAll(token: String, files: List<DriveFile>, keepId: String? = null): Result<Unit> {
        for (file in files) {
            if (file.id == keepId) continue
            deleteById(token, file.id).valueOrElse { return it }
        }
        return Result.Ok(Unit)
    }

    /** Deletes a file by its Drive ID. 404 is treated as success (idempotent). */
    private suspend fun deleteById(token: String, fileId: String): Result<Unit> {
        val response = client.delete("$apiBase/files/$fileId") {
            bearerAuth(token)
        }
        return okOrAbsentOrDriveError(response)
    }

    /**
     * Renames the app-data file read as [rev] to [to]'s basename, by its id, so neither the lag of the lookup by name nor
     * another file of the name matters. Others of the name stay, for the caller to find.
     *
     * @param from The sync path whose basename the file must still have; otherwise it is archived already, which is success.
     * @param to The sync path whose basename becomes the new name.
     * @param rev The revision read; a conflict when the file has another one by now.
     */
    override suspend fun rename(from: String, to: String, rev: String): Result<Unit> = withToken { token ->
        val read = DriveFile.fromRev(rev) ?: return@withToken Result.Err(CloudStorageException("Not a Google Drive revision"))
        val file = getFileById(token, read.id, cloudFileName(from)).valueOrElse { return@withToken it }
            ?: return@withToken Result.Ok(Unit) // absent = done
        if (file.rev != rev) return@withToken Result.Err(SyncConflictException())
        renameById(token, file.id, cloudFileName(to))
    }

    /** Renames a file by its Drive ID via a metadata PATCH. 404 is treated as success (idempotent). */
    private suspend fun renameById(token: String, fileId: String, name: String): Result<Unit> {
        // The *metadata* endpoint ($apiBase), not $uploadBase: updateFile()'s uploadType=media PATCH
        // replaces content, this one only changes the name.
        val response = client.patch("$apiBase/files/$fileId") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("name", name) }.toString())
        }
        return okOrAbsentOrDriveError(response)
    }

    /**
     * Success for a 2xx or a 404 (an idempotent delete or rename whose file is already gone), or a
     * failure classified by [mapError] — so a rate-limit or quota 403 reads as such here too, never
     * as an authentication failure.
     */
    private suspend fun okOrAbsentOrDriveError(response: HttpResponse): Result<Unit> = when {
        response.status.isSuccess() || response.status.value == 404 -> Result.Ok(Unit)
        else -> mapError(response)
    }

    override suspend fun metadata(path: String): Result<CloudFileMeta?> = withToken(retryTransient = true) { token ->
        // `id` and `version` are already fetched by the same name lookup this call has always
        // made (they are what upload() compares as the rev), so returning it costs no extra request.
        findFile(token, cloudFileName(path)).map { file -> file?.let { CloudFileMeta(it.rev) } }
    }

    /**
     * Lists the app-data files whose name starts with [prefix] through `files.list`, following
     * `nextPageToken` until the last page; a token already used is a storage error rather than a loop.
     * Each entry's server-side age comes from the page's `Date` header and the file's `modifiedTime`
     * ([CloudFileEntry.serverAgeMillis]).
     *
     * The prefix is applied here rather than in the query: Drive's `contains` operator matches
     * word prefixes, not string prefixes, so it would both miss and over-match sync file names.
     * `appDataFolder` holds no folders this app creates, but a folder is skipped all the same.
     *
     * @param prefix The basename prefix to keep.
     * @return The matching files (possibly with a name listed twice — see [CloudStorage.list]), or a mapped storage error.
     */
    override suspend fun list(prefix: String): Result<List<CloudFileEntry>> = withToken(retryTransient = true) { token ->
        val entries = mutableListOf<CloudFileEntry>()
        var pageToken: String? = null
        // A token already used would answer the same page again, and the loop would never end.
        val seenTokens = mutableSetOf<String>()
        do {
            val response = client.get("$apiBase/files") {
                bearerAuth(token)
                url {
                    parameters.append("spaces", APP_DATA_FOLDER)
                    parameters.append("q", "trashed = false")
                    parameters.append("fields", "nextPageToken,files(id,name,version,size,mimeType,modifiedTime)")
                    parameters.append("pageSize", LIST_PAGE_SIZE.toString())
                    pageToken?.let { parameters.append("pageToken", it) }
                }
            }
            if (!response.status.isSuccess()) {
                return@withToken mapError(response)
            }
            val serverNow = response.serverNowMillis()
            val page = json.parseToJsonElement(response.bodyAsText()) as? JsonObject
                ?: return@withToken Result.Err(CloudStorageException("Malformed files.list response"))
            val files = page["files"] as? JsonArray
                ?: return@withToken Result.Err(CloudStorageException("Missing files array in response"))
            for (element in files) {
                val obj = element as? JsonObject ?: continue
                if (obj["mimeType"]?.jsonPrimitive?.content == FOLDER_MIME_TYPE) continue
                val name = obj["name"]?.jsonPrimitive?.content ?: continue
                if (!name.startsWith(prefix)) continue
                val file = parseDriveFile(obj).valueOrElse { return@withToken it }
                val size = obj["size"]?.jsonPrimitive?.longOrNull
                    ?: return@withToken Result.Err(CloudStorageException("File metadata missing size"))
                val modified = obj["modifiedTime"]?.jsonPrimitive?.contentOrNull
                val age = ageByServerClock(serverNow, modified)
                entries += CloudFileEntry(name, file.rev, size, age, parseServerTime(modified))
            }
            pageToken = page["nextPageToken"]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }
            if (pageToken != null && !seenTokens.add(pageToken)) {
                return@withToken Result.Err(CloudStorageException("Repeated nextPageToken in files.list response"))
            }
        } while (pageToken != null)
        Result.Ok(entries)
    }

    /** The `Date` of a one-entry `files.list`. */
    override suspend fun serverNow(): Result<Long?> = withToken(retryTransient = true) { token ->
        val response = client.get("$apiBase/files") {
            bearerAuth(token)
            url {
                parameters.append("spaces", APP_DATA_FOLDER)
                parameters.append("fields", "files(id)")
                parameters.append("pageSize", "1")
            }
        }
        if (response.status.isSuccess()) Result.Ok(response.serverNowMillis()) else mapError(response)
    }

    /** Lists all app-data files matching [name] (there should be at most one). */
    private suspend fun listFilesByName(token: String, name: String): Result<List<DriveFile>> {
        val response = client.get("$apiBase/files") {
            bearerAuth(token)
            url {
                parameters.append("spaces", APP_DATA_FOLDER)
                parameters.append("q", "name = '${name.replace("'", "\\'")}' and trashed = false")
                parameters.append("fields", "files(id,version)")
            }
        }
        if (!response.status.isSuccess()) {
            return mapError(response)
        }
        val files = (json.parseToJsonElement(response.bodyAsText()) as? JsonObject)
            ?.get("files")?.jsonArray
            ?: return Result.Err(CloudStorageException("Missing files array in response"))
        val result = files.map { fileObj ->
            parseDriveFile(fileObj.jsonObject).valueOrElse { return it }
        }
        return Result.Ok(result)
    }

    /** Looks up the single app-data file by name; returns null when absent.
     *  When transient duplicates exist (e.g. from a racing create), the
     *  deterministic winner (lowest id) is returned so all callers converge. */
    private suspend fun findFile(token: String, name: String): Result<DriveFile?> =
        listFilesByName(token, name).map { files -> files.minByOrNull { it.id } }

    /**
     * Creates the file in appDataFolder ([postCreate]), under the pre-generated id [reservedId] when given. Returns the
     * created file's id and version.
     */
    private suspend fun createFile(token: String, name: String, sourcePath: String, reservedId: String? = null): Result<DriveFile> {
        val response = postCreate(token, name, sourcePath, reservedId)
        if (!response.status.isSuccess()) {
            return mapError(response)
        }
        return createdFile(token, name, response)
    }

    /**
     * The file a successful [postCreate] [response] names. That a resumable upload's last response honours the `fields` its
     * session was started with is not documented, so a response without the version has the file read by its id instead.
     */
    private suspend fun createdFile(token: String, name: String, response: HttpResponse): Result<DriveFile> {
        val obj = json.parseToJsonElement(response.bodyAsText()) as? JsonObject
            ?: return Result.Err(CloudStorageException("Malformed file metadata response"))
        val id = obj["id"]?.jsonPrimitive?.content
        if (id == null || obj["version"] != null) return parseDriveFile(obj)
        val read = getFileById(token, id, name).valueOrElse { return it }
        return read?.let { Result.Ok(it) } ?: Result.Err(CloudStorageException("Created file disappeared immediately"))
    }

    /**
     * [createFile]'s request — `files.create` — answered as it came: a multipart upload, or a resumable one for a file larger
     * than Drive documents for a multipart upload ([MULTIPART_MAX_BYTES]).
     */
    private suspend fun postCreate(token: String, name: String, sourcePath: String, reservedId: String?): HttpResponse {
        val metadata = buildJsonObject {
            reservedId?.let { put("id", it) }
            put("name", name)
            putJsonArray("parents") { add(APP_DATA_FOLDER) }
        }.toString()
        val size = SystemFileSystem.metadataOrNull(Path(sourcePath))?.size ?: 0L
        return if (size > MULTIPART_MAX_BYTES) {
            postResumable(token, name, sourcePath, metadata, size)
        } else {
            postMultipart(token, name, sourcePath, metadata)
        }
    }

    /**
     * Creates the file through a resumable upload session ("Perform a resumable upload" in
     * https://developers.google.com/workspace/drive/api/guides/manage-uploads): one request starts the session with the
     * [metadata], a second sends the whole file of [size] bytes to it. An interrupted upload is not resumed: the file is sent
     * again from its start, by the next sync like any failed write. Answers with whichever request failed, or the last one.
     */
    private suspend fun postResumable(token: String, name: String, sourcePath: String, metadata: String, size: Long): HttpResponse {
        val content = FileUploadContent(sourcePath)
        val started = client.post("$uploadBase/files") {
            bearerAuth(token)
            url {
                parameters.append("uploadType", "resumable")
                parameters.append("fields", "id,version")
            }
            header("X-Upload-Content-Type", content.contentType.toString())
            header("X-Upload-Content-Length", size)
            contentType(ContentType.Application.Json)
            setBody(metadata)
        }
        if (!started.status.isSuccess()) return started
        val session = sessionUrl(started)
        return uploadFile(name, content) { body ->
            try {
                client.put(session) {
                    bearerAuth(token)
                    body()
                }
            } catch (e: IOException) {
                // Not passed on as it is: the message of a timeout holds the URL ([sessionUrl]).
                throw IOException("Sending the file to its upload session failed (${e::class.simpleName})")
            }
        }
    }

    /**
     * The session URL [started] answered with, which the access token and the user's data go to: refused unless it is Drive's
     * own. The URL alone lets whoever has it write to the session, so it is neither logged nor put into a message.
     */
    private fun sessionUrl(started: HttpResponse): Url {
        val url = started.headers[HttpHeaders.Location]?.let { runCatching { Url(it) }.getOrNull() }
        if (url == null || url.protocol != URLProtocol.HTTPS || url.host != UPLOAD_HOST || url.port != URLProtocol.HTTPS.defaultPort) {
            throw CloudStorageException("$PROVIDER_NAME answered with no usable upload session")
        }
        return url
    }

    /** Creates the file with its [metadata] and contents in one multipart/related request. */
    private suspend fun postMultipart(token: String, name: String, sourcePath: String, metadata: String): HttpResponse {
        val boundary = "keryx-${Random.nextLong().toULong()}"
        val opening = buildString {
            append("--").append(boundary).append("\r\n")
            append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
            append(metadata).append("\r\n")
            append("--").append(boundary).append("\r\n")
            append("Content-Type: application/octet-stream\r\n\r\n")
        }.encodeToByteArray()
        val closing = "\r\n--$boundary--\r\n".encodeToByteArray()

        // The envelope is streamed around the file rather than concatenated with it: building
        // `opening + data + closing` would hold the whole database on the heap twice over.
        val content = FileUploadContent(
            sourcePath = sourcePath,
            contentType = ContentType("multipart", "related").withParameter("boundary", boundary),
            prefix = opening,
            suffix = closing,
        )
        return uploadFile(name, content) { body ->
            client.post("$uploadBase/files") {
                bearerAuth(token)
                url {
                    parameters.append("uploadType", "multipart")
                    parameters.append("fields", "id,version")
                }
                body()
            }
        }
    }

    /** Overwrites the file's content with a simple media upload. Returns the resulting rev. */
    private suspend fun updateFile(token: String, fileId: String, name: String, sourcePath: String): Result<CloudFileMeta> {
        val response = uploadFile(name, FileUploadContent(sourcePath)) { body ->
            client.patch("$uploadBase/files/$fileId") {
                bearerAuth(token)
                url {
                    parameters.append("uploadType", "media")
                    parameters.append("fields", "id,version")
                }
                body()
            }
        }
        if (!response.status.isSuccess()) {
            return mapError(response)
        }
        // `fields=id,version` is already requested, so the write's own response carries the new
        // version — no follow-up lookup, which could otherwise pick up a racing device's write.
        return parseDriveFile(response.bodyAsText()).map { CloudFileMeta(it.rev) }
    }

    /**
     * Parses a Drive file resource fetched with `fields=id,version`.
     *
     * @param body The JSON response body.
     * @return The file's id and version, or an error when either field is absent.
     */
    private fun parseDriveFile(body: String): Result<DriveFile> {
        val obj = json.parseToJsonElement(body) as? JsonObject
            ?: return Result.Err(CloudStorageException("Malformed file metadata response"))
        return parseDriveFile(obj)
    }

    /**
     * Reads a Drive file resource's `id` and `version` fields.
     *
     * @param obj The file resource object.
     * @return The file's id and version, or an error when either field is absent.
     */
    private fun parseDriveFile(obj: JsonObject): Result<DriveFile> {
        val id = obj["id"]?.jsonPrimitive?.content
            ?: return Result.Err(CloudStorageException("File metadata missing id"))
        val version = obj["version"]?.jsonPrimitive?.content
            ?: return Result.Err(CloudStorageException("File metadata missing version"))
        return Result.Ok(DriveFile(id, version))
    }

    /** [withCloudToken] for this provider; [retryTransient] marks a read (see [withCloudCredential]). */
    private suspend fun <T> withToken(retryTransient: Boolean = false, block: suspend (String) -> Result<T>): Result<T> =
        withCloudToken(accessTokenProvider, PROVIDER_NAME, retryTransient, block)

    /**
     * Maps a failed Google Drive [response] to a cloud storage error.
     *
     * Drive reports some rate limits as a 403 rather than a 429 — with `userRateLimitExceeded` or
     * `rateLimitExceeded` among the body's `error.errors[].reason` — and those must be backed off
     * from and retried, not reported as an authentication failure (which would tell the user to
     * reconnect). A full Drive is a 403 too (`storageQuotaExceeded`), whose next step is freeing up
     * space. Every other 403 stays an authentication failure.
     *
     * @param response The failed response.
     * @return The corresponding cloud storage error result.
     */
    private suspend fun mapError(response: HttpResponse): Result.Err {
        val body = response.bodyAsText()
        if (response.status.value == 403) {
            val reasons = errorReasons(body)
            if (reasons.any { it in RATE_LIMIT_REASONS }) {
                return Result.Err(CloudRateLimitedException("$PROVIDER_NAME rate limit (HTTP 403)", retryAfterMs = null))
            }
            if (STORAGE_FULL_REASON in reasons) {
                return Result.Err(CloudStorageFullException("$PROVIDER_NAME storage quota exceeded (HTTP 403)"))
            }
        }
        return cloudStorageError(PROVIDER_NAME, response.status.value, body, response.headers[HttpHeaders.RetryAfter])
    }

    /** The `error.errors[].reason` values of a Drive error [body]; empty when it is not one. */
    private fun errorReasons(body: String): List<String> {
        val error = runCatching { json.parseToJsonElement(body) }.getOrNull()
            ?.let { it as? JsonObject }?.get("error") as? JsonObject ?: return emptyList()
        return (error["errors"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.get("reason")?.jsonPrimitive?.content }
    }

    private class DriveFile(val id: String, val version: String) {
        /** The `rev` this storage reports and compares; see the class KDoc for why it holds the id. */
        val rev: String get() = "$id:$version"

        companion object {
            /** Reads back a [rev] this storage produced, or `null` for any other string. */
            fun fromRev(rev: String): DriveFile? {
                val separator = rev.lastIndexOf(':')
                if (separator <= 0 || separator == rev.length - 1) return null
                return DriveFile(rev.substring(0, separator), rev.substring(separator + 1))
            }
        }
    }

    private companion object {
        /** The largest file created in one request: "5 MB or less" is what Drive documents for a multipart upload. */
        const val MULTIPART_MAX_BYTES = 5_000_000L

        /** The host of [uploadBase], the only one an upload session may be on. */
        const val UPLOAD_HOST = "www.googleapis.com"

        const val APP_DATA_FOLDER = "appDataFolder"

        /** The version [reserveCreate]'s rev carries: no file exists under the id yet, so it has none of its own. */
        const val RESERVED_VERSION = "0"

        /** The `error.errors[].reason` values Drive answers a rate limit with (on a 403 or a 429). */
        val RATE_LIMIT_REASONS = setOf("userRateLimitExceeded", "rateLimitExceeded")

        /** The `error.errors[].reason` of a 403 that means the Drive is full. */
        const val STORAGE_FULL_REASON = "storageQuotaExceeded"

        /** `files.list`'s largest page size, so a listing takes as few round trips as possible. */
        const val LIST_PAGE_SIZE = 1000

        const val FOLDER_MIME_TYPE = "application/vnd.google-apps.folder"

        /** Grace period before trusting a post-create listing that shows no duplicates — Drive's
         *  list index is not guaranteed to already reflect a just-completed create from a
         *  concurrently racing device. */
        const val RACE_RECHECK_DELAY_MS = 1_000L
    }
}
