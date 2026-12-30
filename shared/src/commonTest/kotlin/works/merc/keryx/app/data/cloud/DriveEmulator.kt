package works.merc.keryx.app.data.cloud

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * A stateful stand-in for the part of the Google Drive API v3 that [GoogleDriveStorage] uses, served through Ktor's
 * [MockEngine], so the real [GoogleDriveStorage] can be driven against something that keeps files between requests —
 * including the behaviours sync has to survive: `files.list`'s lag, and a request the server carried out whose
 * response never arrived.
 *
 * What each endpoint does follows Google's documentation:
 *
 * - `files.generateIds` — https://developers.google.com/workspace/drive/api/reference/rest/v3/files/generateIds:
 *   `GET /drive/v3/files/generateIds`; `count` ("The number of IDs to return"), `space` ("Supported values are
 *   `drive` and `appDataFolder`", default `drive`), `type` ("Supported values are `files` and `shortcuts`", default
 *   `files`; "`shortcuts` are only supported in the `drive` `space`"); the response carries `kind`
 *   (`drive#generatedIds`), `space` and `ids[]`. This emulation holds only the app-data space, so it answers anything
 *   but `space=appDataFolder` with `type=files` with a 400 `badRequest` (the error shape of
 *   https://developers.google.com/workspace/drive/api/guides/handle-errors).
 * - `files.create` with a pre-generated id — https://developers.google.com/workspace/drive/api/reference/rest/v3/files
 *   ("generateIds: Generates a set of file IDs which can be provided in create or copy requests") and
 *   https://developers.google.com/workspace/drive/api/guides/manage-uploads ("Use a pre-generated ID to upload
 *   files": uploads with pre-generated IDs can be retried safely after an indeterminate error or timeout; once the
 *   create succeeded, a retry gets `409 Conflict` and no duplicate file is created). An id a file was created under
 *   gets the 409 also once that file is deleted ([usedIds]): the documentation does not say what a deleted file's id
 *   gets, and sync assumes this (see "Google Drive: an upload can overwrite another device's upload unnoticed" in
 *   docs/known-issues.md). An id the server never generated is answered with a 400 `badRequest`: the documentation does
 *   not say which error that gets, and the emulation only needs it refused. The upload itself is `POST /upload/drive/v3/files?uploadType=multipart` ("Upload both the media
 *   and its metadata, in a single request" — https://developers.google.com/workspace/drive/api/reference/rest/v3/files/create),
 *   placed in the app-data folder by `parents: ["appDataFolder"]`
 *   (https://developers.google.com/workspace/drive/api/guides/appdata).
 * - The same create as a resumable upload ("Perform a resumable upload" in the manage-uploads guide):
 *   `POST /upload/drive/v3/files?uploadType=resumable` with the metadata answers `200 OK` with an empty body and the session's
 *   URL in `Location`; a `PUT` of the whole file to that URL creates it. Which of the two requests answers an id in use with
 *   the 409 is not documented; here it is the second. A `PUT` to an unknown session is a 404.
 * - `files.list` with `spaces=appDataFolder` (the same appdata guide), and a `q` of `trashed = false`, optionally
 *   with `name = '<name>' and`. Its lag is emulated by [hideFromListings] (every copy of a name) and
 *   [hideIdFromListings] (one copy).
 * - `files.get` of an id: metadata, or the contents with `alt=media`; an unknown id is a 404 `notFound` ("File not found:
 *   {fileId}", the handle-errors guide).
 * - `files.update` (`PATCH /upload/drive/v3/files/{id}?uploadType=media` for contents, `PATCH /drive/v3/files/{id}` for
 *   the name) and `files.delete` (`DELETE /drive/v3/files/{id}`), each a 404 for an unknown id. `version` is "a
 *   monotonically increasing version number for the file" (the File resource), bumped by every change.
 *
 * A request [dropResponseOf] matches is carried out and then fails with an [IOException], as a connection dropped
 * before the response arrived would; a create [dropCreateBeforeServer] matches fails the same way without being carried
 * out; and a create [delayCreate] matches fails the same way too, but the server carries it out later, when the test
 * calls [landDelayedCreates] — a request still in flight on the server's side after the client gave up on it.
 */
internal class DriveEmulator {
    class DriveFile(val id: String, var name: String, var version: Long, var content: ByteArray)

    /** The app-data folder's files, by id, in creation order. */
    val files = linkedMapOf<String, DriveFile>()

    /** Ids `files.generateIds` handed out that no file uses yet. */
    val generatedIds = mutableSetOf<String>()

    /** Every id a file was created under, including the files deleted since: a create under one gets a 409. */
    val usedIds = mutableSetOf<String>()

    /** Every request served, in order. */
    val requests = mutableListOf<HttpRequestData>()

    /** A create the server decided on: the name it creates, the id it asked for (`null`: none), and the answer. */
    data class CreateAttempt(val name: String, val requestedId: String?, val status: HttpStatusCode)

    /**
     * Every create the server decided on, in order: a `409 Conflict` (its id is in [usedIds]), a `400` (its id was never
     * generated) and a `200 OK` (stored — recorded also when [dropResponseOf] then loses the response, since the server
     * carried it out). Not recorded: a request rejected as malformed before its name is read, a [dropCreateBeforeServer]
     * create (the server never saw it) and a [delayCreate] create (decided only at [landDelayedCreates]).
     */
    val createAttempts = mutableListOf<CreateAttempt>()

    private var nextId = 1
    private val hiddenListings = mutableMapOf<String, Int>()
    private val hiddenIdListings = mutableMapOf<String, Int>()

    /** When it returns true for a request, that request is carried out and its response is lost (an [IOException]). */
    var dropResponseOf: (DriveRequest) -> Boolean = { false }

    /**
     * When it returns true for the file id it is given, a request for that file's contents (`alt=media`) is answered with
     * a `500 backendError` and serves nothing, while its metadata stays readable by id — unlike [dropResponseOf], which
     * matches every request of a kind and name.
     */
    var failMediaOf: (id: String) -> Boolean = { false }

    /** When it returns true for a create, the connection drops before the server carries it out (an [IOException]). */
    var dropCreateBeforeServer: (name: String) -> Boolean = { false }

    /**
     * When it returns true for a create, the client's connection drops (an [IOException]) while the server still holds
     * the request: it is carried out only at [landDelayedCreates].
     */
    var delayCreate: (name: String) -> Boolean = { false }

    /** The two requests of a resumable create. */
    enum class ResumableStep { START, CONTENT }

    /**
     * When it returns an answer for a request of a resumable create, that request is answered with it and not carried out:
     * a status, and the error's `reason`.
     */
    var refuseResumable: (ResumableStep) -> Pair<HttpStatusCode, String>? = { null }

    /** What a resumable create's first request answers as `Location`, given the session's own URL; `null` leaves it out. */
    var sessionLocation: (url: String) -> String? = { it }

    /** When true, a create's answer leaves out the file's `version`. */
    var createOmitsVersion = false

    /** The metadata of the resumable creates started and not completed, by session id. */
    private val sessions = mutableMapOf<String, JsonObject>()
    private var nextSession = 1

    /** The creates [delayCreate] held back, each carrying itself out and answering the name it created, or `null`. */
    private val delayedCreates = mutableListOf<() -> String?>()

    /**
     * Carries out every create [delayCreate] held back, in order, as the server would once it got to them: each under the
     * id it asked for, unless that id is in use by then (the create would get a 409, so nothing is created). Returns the
     * names created.
     */
    fun landDelayedCreates(): List<String> {
        val pending = delayedCreates.toList()
        delayedCreates.clear()
        return pending.mapNotNull { it() }
    }

    /** What a request was, for [dropResponseOf]: its kind and, for a create, the name it creates. */
    data class DriveRequest(val kind: Kind, val name: String?)

    enum class Kind { GENERATE_IDS, LIST, GET, CREATE, UPDATE_CONTENT, UPDATE_METADATA, DELETE }

    /**
     * The HTTP `Date` a `files.list` response carries, or none when `null` (the default): with it, a listing reports
     * every file's age as this date minus the fixed `modifiedTime` every file has (2026-01-01).
     */
    var listingDate: String? = null

    /**
     * The next [count] `files.list` responses that would show a file named [name] — a full listing or a query by the name —
     * leave out every copy of it, as Drive's listing can for a while after a write. The count goes down once per such
     * response, however many copies of the name it holds. `files.get` by id still finds them.
     */
    fun hideFromListings(name: String, count: Int) {
        hiddenListings[name] = count
    }

    /**
     * The next [count] `files.list` responses that would show the file [id] — a full listing or a query by its name —
     * leave it out, while they still show the other copies of its name. `files.get` by id still finds it.
     */
    fun hideIdFromListings(id: String, count: Int) {
        hiddenIdListings[id] = count
    }

    /**
     * While true, `files.list` goes on showing a file renamed since as it was before (its name and version), as Drive's
     * listing can for a while; `files.get` by id shows the new name. Setting it back to false makes the listing catch up.
     */
    var renamesLag = false
        set(value) {
            field = value
            if (!value) beforeRename.clear()
        }
    private val beforeRename = mutableMapOf<String, DriveFile>()

    /** Stores a file under a new id, whether or not the name is taken; returns the id. */
    fun put(name: String, content: ByteArray): String = store(newId(), name, content).id

    fun fileNamed(name: String): DriveFile? = files.values.filter { it.name == name }.minByOrNull { it.id }

    fun client(): HttpClient = HttpClient(MockEngine { request -> serve(request) }) { expectSuccess = false }

    private val json = Json { ignoreUnknownKeys = true }

    private fun newId(): String = "id" + (nextId++).toString().padStart(6, '0')

    private suspend fun MockRequestHandleScope.serve(request: HttpRequestData): HttpResponseData {
        requests += request
        val path = request.url.encodedPath
        val params = request.url.parameters
        return when {
            request.method == HttpMethod.Get && path == "/drive/v3/files/generateIds" -> {
                if (params["space"] != APP_DATA || (params["type"] ?: "files") != "files") {
                    return error(HttpStatusCode.BadRequest, "badRequest", "Invalid value for space or type")
                }
                val count = params["count"]?.toIntOrNull() ?: 10
                val ids = List(count) { newId() }
                generatedIds += ids
                done(DriveRequest(Kind.GENERATE_IDS, null)) {
                    okJson(buildJsonObject {
                        put("kind", "drive#generatedIds")
                        put("space", APP_DATA)
                        putJsonArray("ids") { ids.forEach { add(it) } }
                    })
                }
            }
            request.method == HttpMethod.Get && path == "/drive/v3/files" -> {
                if (params["spaces"] != APP_DATA) return error(HttpStatusCode.BadRequest, "badRequest", "spaces")
                val q = params["q"].orEmpty()
                val nameFilter = Regex("^name = '(.*)' and trashed = false$").find(q)?.groupValues?.get(1)
                    ?.replace("\\'", "'")
                if (nameFilter == null && q.isNotEmpty() && q != "trashed = false") {
                    return error(HttpStatusCode.BadRequest, "badRequest", "Unsupported q: $q")
                }
                val matching = files.values.map { beforeRename[it.id] ?: it }.filter { nameFilter == null || it.name == nameFilter }
                // A listing that asks for no names (the server's time, a sign-in check) shows its caller no file, so it is not
                // one of the listings a file is hidden from.
                val showsFiles = nameFilter != null || "name" in params["fields"].orEmpty()
                // Decided once per response: a hidden name leaves out every copy of it, and its count goes down once.
                val hiddenNames = matching.mapTo(mutableSetOf()) { it.name }.filterTo(mutableSetOf()) { (hiddenListings[it] ?: 0) > 0 }
                if (showsFiles) for (name in hiddenNames) hiddenListings[name] = hiddenListings.getValue(name) - 1
                val shown = matching.filter { file ->
                    val hiddenId = hiddenIdListings[file.id] ?: 0
                    if (showsFiles && hiddenId > 0) hiddenIdListings[file.id] = hiddenId - 1
                    file.name !in hiddenNames && hiddenId <= 0
                }
                done(DriveRequest(Kind.LIST, nameFilter)) {
                    val body = buildJsonObject {
                        putJsonArray("files") { shown.forEach { add(metadataOf(it)) } }
                    }
                    val date = listingDate
                    if (date == null) {
                        okJson(body)
                    } else {
                        respond(
                            body.toString(),
                            HttpStatusCode.OK,
                            headersOf(HttpHeaders.ContentType to listOf(ContentType.Application.Json.toString()), HttpHeaders.Date to listOf(date)),
                        )
                    }
                }
            }
            request.method == HttpMethod.Get && path.startsWith("/drive/v3/files/") -> {
                val file = files[path.removePrefix("/drive/v3/files/")] ?: return notFound(path)
                if (params["alt"] == "media" && failMediaOf(file.id)) {
                    return error(HttpStatusCode.InternalServerError, "backendError", "Backend Error")
                }
                done(DriveRequest(Kind.GET, file.name)) {
                    if (params["alt"] == "media") {
                        respond(file.content, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/octet-stream"))
                    } else {
                        okJson(metadataOf(file))
                    }
                }
            }
            request.method == HttpMethod.Post && path == "/upload/drive/v3/files" ->
                if (params["uploadType"] == "resumable") startResumable(request) else create(request)
            request.method == HttpMethod.Put && path == "/upload/drive/v3/files" -> completeResumable(request)
            request.method == HttpMethod.Patch && path.startsWith("/upload/drive/v3/files/") -> {
                val file = files[path.removePrefix("/upload/drive/v3/files/")] ?: return notFound(path)
                if (params["uploadType"] != "media") return error(HttpStatusCode.BadRequest, "badRequest", "uploadType")
                file.content = request.body.toByteArray()
                file.version++
                done(DriveRequest(Kind.UPDATE_CONTENT, file.name)) { okJson(metadataOf(file)) }
            }
            request.method == HttpMethod.Patch && path.startsWith("/drive/v3/files/") -> {
                val file = files[path.removePrefix("/drive/v3/files/")] ?: return notFound(path)
                val body = json.parseToJsonElement(request.body.toByteArray().decodeToString()) as JsonObject
                body["name"]?.jsonPrimitive?.content?.let {
                    if (renamesLag) beforeRename.getOrPut(file.id) { DriveFile(file.id, file.name, file.version, file.content) }
                    file.name = it
                }
                file.version++
                done(DriveRequest(Kind.UPDATE_METADATA, file.name)) { okJson(metadataOf(file)) }
            }
            request.method == HttpMethod.Delete && path.startsWith("/drive/v3/files/") -> {
                val file = files.remove(path.removePrefix("/drive/v3/files/")) ?: return notFound(path)
                done(DriveRequest(Kind.DELETE, file.name)) { respond(ByteArray(0), HttpStatusCode.NoContent) }
            }
            else -> error(HttpStatusCode.BadRequest, "badRequest", "Not emulated: ${request.method.value} $path")
        }
    }

    /** `files.create` as a multipart upload: the metadata part, then the media part. */
    private suspend fun MockRequestHandleScope.create(request: HttpRequestData): HttpResponseData {
        if (request.url.parameters["uploadType"] != "multipart") return error(HttpStatusCode.BadRequest, "badRequest", "uploadType")
        val boundary = request.body.contentType?.parameter("boundary")
            ?: return error(HttpStatusCode.BadRequest, "badRequest", "No multipart boundary")
        val (metadataPart, media) = multipartParts(request.body.toByteArray(), boundary)
        return createFrom(json.parseToJsonElement(metadataPart.decodeToString()) as JsonObject, media)
    }

    /** The first request of a resumable create: keeps the metadata and answers with the session's URL. */
    private suspend fun MockRequestHandleScope.startResumable(request: HttpRequestData): HttpResponseData {
        refuseResumable(ResumableStep.START)?.let { (status, reason) -> return error(status, reason, reason) }
        val session = "session${nextSession++}"
        sessions[session] = json.parseToJsonElement(request.body.toByteArray().decodeToString()) as JsonObject
        val location = sessionLocation("https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&upload_id=$session")
        return respond(ByteArray(0), HttpStatusCode.OK, if (location == null) headersOf() else headersOf(HttpHeaders.Location, location))
    }

    /** The second: the whole file, which creates it. */
    private suspend fun MockRequestHandleScope.completeResumable(request: HttpRequestData): HttpResponseData {
        refuseResumable(ResumableStep.CONTENT)?.let { (status, reason) -> return error(status, reason, reason) }
        val metadata = sessions.remove(request.url.parameters["upload_id"]) ?: return error(HttpStatusCode.NotFound, "notFound", "No such session")
        return createFrom(metadata, request.body.toByteArray())
    }

    /** What every kind of create does once the server has its [metadata] and [media]. */
    private fun MockRequestHandleScope.createFrom(metadata: JsonObject, media: ByteArray): HttpResponseData {
        val parents = (metadata["parents"] as? JsonArray)?.map { it.jsonPrimitive.content }
        if (parents != listOf(APP_DATA)) return error(HttpStatusCode.BadRequest, "badRequest", "parents")
        val name = metadata["name"]?.jsonPrimitive?.content ?: return error(HttpStatusCode.BadRequest, "badRequest", "name")
        if (dropCreateBeforeServer(name)) throw IOException("Emulated connection drop before the server saw the create of $name")
        val requestedId = metadata["id"]?.jsonPrimitive?.content
        if (delayCreate(name)) {
            delayedCreates += {
                if (requestedId == null || (requestedId !in usedIds && requestedId in generatedIds)) {
                    store(requestedId ?: newId(), name, media).name
                } else {
                    null
                }
            }
            throw IOException("Emulated connection drop while the server still holds the create of $name")
        }
        val id = when {
            requestedId == null -> newId()
            requestedId in usedIds -> {
                createAttempts += CreateAttempt(name, requestedId, HttpStatusCode.Conflict)
                return error(HttpStatusCode.Conflict, "conflict", "A file already exists with the provided ID.")
            }
            requestedId !in generatedIds -> {
                createAttempts += CreateAttempt(name, requestedId, HttpStatusCode.BadRequest)
                return error(HttpStatusCode.BadRequest, "badRequest", "The provided file ID is not usable.")
            }
            else -> requestedId
        }
        val file = store(id, name, media)
        createAttempts += CreateAttempt(name, requestedId, HttpStatusCode.OK)
        return done(DriveRequest(Kind.CREATE, name)) {
            okJson(if (createOmitsVersion) JsonObject(metadataOf(file) - "version") else metadataOf(file))
        }
    }

    private fun store(id: String, name: String, content: ByteArray): DriveFile {
        generatedIds -= id
        usedIds += id
        val file = DriveFile(id, name, version = 1, content = content)
        files[id] = file
        return file
    }

    /** Splits a two-part multipart/related [body] into its parts' contents (the bytes after each part's headers). */
    private fun multipartParts(body: ByteArray, boundary: String): Pair<ByteArray, ByteArray> {
        val delimiter = "--$boundary".encodeToByteArray()
        val starts = mutableListOf<Int>()
        var i = 0
        while (i <= body.size - delimiter.size) {
            if ((delimiter.indices).all { body[i + it] == delimiter[it] }) {
                starts += i
                i += delimiter.size
            } else {
                i++
            }
        }
        check(starts.size == 3) { "Expected two parts and a closing delimiter, found ${starts.size} delimiters" }
        fun part(from: Int, to: Int): ByteArray {
            val headerEnd = indexOf(body, "\r\n\r\n".encodeToByteArray(), from) + 4
            // The part ends with the CRLF that precedes the next delimiter.
            return body.copyOfRange(headerEnd, to - 2)
        }
        return part(starts[0], starts[1]) to part(starts[1], starts[2])
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray, from: Int): Int {
        for (i in from..haystack.size - needle.size) {
            if (needle.indices.all { haystack[i + it] == needle[it] }) return i
        }
        error("Malformed multipart body")
    }

    private fun metadataOf(file: DriveFile) = buildJsonObject {
        put("id", file.id)
        put("name", file.name)
        put("version", file.version.toString())
        put("size", file.content.size.toString())
        put("mimeType", "application/octet-stream")
        put("modifiedTime", "2026-01-01T00:00:00.000Z")
        put("trashed", false)
    }

    /** The response to a request carried out, unless [dropResponseOf] loses it. */
    private inline fun done(request: DriveRequest, respond: () -> HttpResponseData): HttpResponseData {
        if (dropResponseOf(request)) throw IOException("Emulated connection drop after the server carried out $request")
        return respond()
    }

    private fun MockRequestHandleScope.okJson(body: JsonObject) =
        respond(body.toString(), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))

    private fun MockRequestHandleScope.notFound(path: String) =
        error(HttpStatusCode.NotFound, "notFound", "File not found: ${path.substringAfterLast('/')}")

    /** An error in the shape of the handle-errors guide's examples. */
    private fun MockRequestHandleScope.error(status: HttpStatusCode, reason: String, message: String): HttpResponseData {
        val body = buildJsonObject {
            put("error", buildJsonObject {
                putJsonArray("errors") {
                    add(buildJsonObject {
                        put("domain", "global")
                        put("reason", reason)
                        put("message", message)
                    })
                }
                put("code", status.value)
                put("message", message)
            })
        }
        return respond(body.toString(), status, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
    }

    private companion object {
        const val APP_DATA = "appDataFolder"
    }
}
