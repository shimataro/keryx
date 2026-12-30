package works.merc.keryx.app.data.cloud

import works.merc.keryx.app.core.CloudStorageFullException
import io.ktor.http.HttpHeaders
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.CLOUD_DB_PATH
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudDownloadNotSavedException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SyncConflictException
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import works.merc.keryx.app.tempFilePath
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class DropboxStorageTest {

    /** The destination cannot be opened, as on a full disk: not the connection's fault, so not tried again either. */
    @Test
    fun aDownloadThisDeviceCannotSaveIsReportedAsSuch() = runTest {
        var requests = 0
        val client = HttpClient(
            MockEngine {
                requests++
                respond("data", HttpStatusCode.OK, headersOf("dropbox-api-result", """{"rev":"r1"}"""))
            },
        ) { expectSuccess = false }
        val result = DropboxStorage(client, accessTokenProvider = { Result.Ok("tok") }).download("/x", tempFilePath("keryx-no-dir-") + "/x")
        assertIs<CloudDownloadNotSavedException>(assertIs<Result.Err>(result).exception)
        assertEquals(1, requests)
    }

    private fun storage(token: String? = "tok", handler: MockRequestHandler): DropboxStorage {
        val client = HttpClient(MockEngine(handler)) { expectSuccess = false }
        return DropboxStorage(client, accessTokenProvider = { Result.Ok(token) })
    }

    @Test
    fun downloadReturnsBytesAndRev() = runTest {
        val bytes = byteArrayOf(1, 2, 3, 4)
        val s = storage { respond(bytes, HttpStatusCode.OK, headersOf("dropbox-api-result", """{"rev":"r42"}""")) }
        val dest = downloadDestPath()
        val r = s.download(CLOUD_DB_PATH, dest)
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals("r42", r.value.rev)
        assertContentEquals(bytes, bytesAt(dest))
    }

    @Test
    fun aRateLimitedDownloadIsRetriedAfterItsRetryAfter() = runTest {
        val bytes = byteArrayOf(1, 2)
        var calls = 0
        val s = storage {
            calls++
            if (calls == 1) {
                respond("""{"error_summary":"too_many_requests/"}""", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "1"))
            } else {
                respond(bytes, HttpStatusCode.OK, headersOf("dropbox-api-result", """{"rev":"r1"}"""))
            }
        }
        val start = testScheduler.currentTime
        val r = s.download(CLOUD_DB_PATH, downloadDestPath())
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals(2, calls)
        assertEquals(1_000L, testScheduler.currentTime - start)
    }

    @Test
    fun aCreateIntoAFullAccountIsAFullStorageNotAConflict() = runTest {
        val s = storage {
            respond(
                """{"error_summary":"path/insufficient_space/..","error":{".tag":"path","reason":{".tag":"insufficient_space"}}}""",
                HttpStatusCode.Conflict,
            )
        }
        val r = s.create("/ks-file.db.gz", uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Err>(r)
        assertIs<CloudStorageFullException>(r.exception, "a send must never take this for an existing file")
    }

    @Test
    fun aCreateOfAnExistingFileIsStillAConflict() = runTest {
        val s = storage {
            respond(
                """{"error_summary":"path/conflict/file/..","error":{".tag":"path","reason":{".tag":"conflict","conflict":{".tag":"file"}}}}""",
                HttpStatusCode.Conflict,
            )
        }
        val r = s.create("/ks-file.db.gz", uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Err>(r)
        assertIs<SyncConflictException>(r.exception)
    }

    @Test
    fun aDownloadIsRetriedAfterATransient502() = runTest {
        var calls = 0
        val s = storage {
            calls++
            if (calls == 1) respondError(HttpStatusCode.BadGateway)
            else respond(byteArrayOf(1), HttpStatusCode.OK, headersOf("dropbox-api-result", """{"rev":"r1"}"""))
        }
        assertIs<Result.Ok<CloudFileMeta>>(s.download(CLOUD_DB_PATH, downloadDestPath()))
        assertEquals(2, calls)
    }

    @Test
    fun aWriteIsNotRetriedAfterATransient502() = runTest {
        var calls = 0
        val s = storage { calls++; respondError(HttpStatusCode.BadGateway) }
        val r = s.create("/ks-file.db.gz", uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Err>(r)
        assertEquals(1, calls, "a write that got a 502 may already have been carried out")
    }

    @Test
    fun aRevisionCheckedUploadThatLosesItsGuardIsAConflict() = runTest {
        // strict_conflict: another revision is there, or none at all — both are WriteError.conflict.
        val s = storage {
            respond(
                """{"error_summary":"path/conflict/file/..","error":{".tag":"path","reason":{".tag":"conflict","conflict":{".tag":"file"}}}}""",
                HttpStatusCode.Conflict,
            )
        }
        val r = s.upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)), expectedRev = "r1")
        assertIs<Result.Err>(r)
        assertIs<SyncConflictException>(r.exception)
    }

    @Test
    fun aConflictKnownOnlyFromTheErrorSummaryIsStillAConflict() = runTest {
        val s = storage { respond("""{"error_summary":"path/conflict/file/.."}""", HttpStatusCode.Conflict) }
        val r = s.create("/ks-file.db.gz", uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Err>(r)
        assertIs<SyncConflictException>(r.exception)
    }

    /**
     * Upload errors that wrote nothing answer the same 409 as a lost write guard. Taken as a conflict, a send's
     * `create` would count a file as there that never reached the cloud; they are plain storage errors.
     */
    @Test
    fun anUploadErrorOtherThanAConflictIsAStorageErrorNotAConflict() = runTest {
        val bodies = listOf(
            """{"error_summary":"path/too_many_write_operations/..","error":{".tag":"path","reason":{".tag":"too_many_write_operations"}}}""",
            """{"error_summary":"path/disallowed_name/..","error":{".tag":"path","reason":{".tag":"disallowed_name"}}}""",
            """{"error_summary":"path/no_write_permission/..","error":{".tag":"path","reason":{".tag":"no_write_permission"}}}""",
            """{"error_summary":"payload_too_large/..","error":{".tag":"payload_too_large"}}""",
            "",
        )
        for (body in bodies) {
            val s = storage { respond(body, HttpStatusCode.Conflict) }
            val results = listOf(
                s.create("/ks-file.db.gz", uploadSourceOf(byteArrayOf(1))),
                s.upload(SYNC_POINTER_PATH, uploadSourceOf(byteArrayOf(1)), expectedRev = "r1"),
            )
            for (r in results) {
                assertIs<Result.Err>(r, body)
                assertIs<CloudStorageException>(r.exception, body)
                assertFalse(r.exception is CloudStorageFullException, body)
            }
        }
    }

    @Test
    fun aRevisionCheckedUploadIntoAFullAccountIsAFullStorage() = runTest {
        val s = storage {
            respond(
                """{"error_summary":"path/insufficient_space/..","error":{".tag":"path","reason":{".tag":"insufficient_space"}}}""",
                HttpStatusCode.Conflict,
            )
        }
        val r = s.upload(SYNC_POINTER_PATH, uploadSourceOf(byteArrayOf(1)), expectedRev = "r1")
        assertIs<Result.Err>(r)
        assertIs<CloudStorageFullException>(r.exception)
    }

    @Test
    fun uploadSuccessReturnsTheWrittenRev() = runTest {
        val s = storage { respond("""{"rev":"r9"}""", HttpStatusCode.OK) }
        val r = s.upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals("r9", r.value.rev)
    }

    /** Runs [write] against a storage that answers success, and returns the `Dropbox-API-Arg` JSON it sent. */
    private suspend fun uploadArgOf(write: suspend DropboxStorage.() -> Result<CloudFileMeta>): JsonObject {
        var arg: String? = null
        val s = storage { request ->
            arg = request.headers["Dropbox-API-Arg"]
            respond("""{"rev":"r9"}""", HttpStatusCode.OK)
        }
        assertIs<Result.Ok<CloudFileMeta>>(s.write())
        return Json.parseToJsonElement(checkNotNull(arg)).jsonObject
    }

    @Test
    fun aRevisionCheckedUploadIsAStrictConflictSoAMissingFileIsNotCreated() = runTest {
        val arg = uploadArgOf { upload(SYNC_POINTER_PATH, uploadSourceOf(byteArrayOf(1)), expectedRev = "r1") }
        assertEquals("update", arg["mode"]?.jsonObject?.get(".tag")?.jsonPrimitive?.content)
        assertEquals("r1", arg["mode"]?.jsonObject?.get("update")?.jsonPrimitive?.content)
        assertEquals(
            true,
            arg["strict_conflict"]?.jsonPrimitive?.booleanOrNull,
            "without strict_conflict Dropbox writes an update to a path that no longer refers to anything",
        )
    }

    @Test
    fun anOverwriteUploadIsNotAStrictConflict() = runTest {
        val arg = uploadArgOf { upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1))) }
        assertEquals("overwrite", arg["mode"]?.jsonObject?.get(".tag")?.jsonPrimitive?.content)
        assertNull(arg["strict_conflict"])
    }

    @Test
    fun aCreateIsNotAStrictConflict() = runTest {
        val arg = uploadArgOf { create("/ks-file.db.gz", uploadSourceOf(byteArrayOf(1))) }
        assertEquals("add", arg["mode"]?.jsonObject?.get(".tag")?.jsonPrimitive?.content)
        assertNull(arg["strict_conflict"])
    }

    @Test
    fun metadataReturnsRevOrNullWhenAbsent() = runTest {
        val yes = storage { respond("""{".tag":"file","rev":"r7"}""", HttpStatusCode.OK) }
        assertEquals("r7", (yes.metadata(CLOUD_DB_PATH) as Result.Ok<CloudFileMeta?>).value?.rev)

        val no = storage { respond("""{"error_summary":"path/not_found/..."}""", HttpStatusCode.Conflict) }
        assertNull((no.metadata(CLOUD_DB_PATH) as Result.Ok<CloudFileMeta?>).value)
    }

    @Test
    fun deleteSuccess() = runTest {
        val s = storage { respond("""{"metadata":{".tag":"file"}}""", HttpStatusCode.OK) }
        assertIs<Result.Ok<Unit>>(s.delete(CLOUD_DB_PATH))
    }

    @Test
    fun deleteAlreadyGoneIsSuccess() = runTest {
        val s = storage { respond("""{"error_summary":"path_lookup/not_found/..."}""", HttpStatusCode.Conflict) }
        assertIs<Result.Ok<Unit>>(s.delete(CLOUD_DB_PATH))
    }

    @Test
    fun deleteOtherErrorIsFailure() = runTest {
        val s = storage { respondError(HttpStatusCode.InternalServerError) }
        val r = s.delete(CLOUD_DB_PATH)
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
    }

    /** Answers the revision check of a rename, then the move with [move]. */
    private fun renameStorage(rev: String = "r1", bodies: MutableList<String> = mutableListOf(), move: MockRequestHandler) = storage { request ->
        bodies += request.url.encodedPath + " " + (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
        if (request.url.encodedPath.endsWith("/get_metadata")) respond("""{"id":"id:F1","rev":"$rev"}""", HttpStatusCode.OK) else move(request)
    }

    @Test
    fun renameMovesTheFileReadByItsId() = runTest {
        val bodies = mutableListOf<String>()
        val s = renameStorage(bodies = bodies) { respond("{}", HttpStatusCode.OK) }
        assertIs<Result.Ok<Unit>>(s.rename(CLOUD_DB_PATH, "/keryx-20260811-103000.db.bak", "r1"))
        assertEquals(
            listOf(
                """/2/files/get_metadata {"path":"$CLOUD_DB_PATH"}""",
                """/2/files/move_v2 {"from_path":"id:F1","to_path":"/keryx-20260811-103000.db.bak","autorename":false}""",
            ),
            bodies,
        )
    }

    @Test
    fun renameOfAFileWithAnotherRevisionIsAConflictAndMovesNothing() = runTest {
        val bodies = mutableListOf<String>()
        val s = renameStorage(rev = "r2", bodies = bodies) { respond("{}", HttpStatusCode.OK) }
        assertIs<SyncConflictException>(assertIs<Result.Err>(s.rename(CLOUD_DB_PATH, "/keryx-20260811-103000.db.bak", "r1")).exception)
        assertEquals(1, bodies.size)
    }

    @Test
    fun renameTreatsAnAbsentSourceAsSuccess() = runTest {
        val absent = storage { respond("""{"error_summary":"path/not_found/..."}""", HttpStatusCode.Conflict) }
        assertIs<Result.Ok<Unit>>(absent.rename(CLOUD_DB_PATH, "/keryx-20260811-103000.db.bak", "r1"))
        val goneMeanwhile = renameStorage { respond("""{"error_summary":"from_lookup/not_found/..."}""", HttpStatusCode.Conflict) }
        assertIs<Result.Ok<Unit>>(goneMeanwhile.rename(CLOUD_DB_PATH, "/keryx-20260811-103000.db.bak", "r1"))
    }

    /** An older build writes the file between the check and the move: moved back, for the next sync to merge. */
    @Test
    fun renameMovesBackContentsWrittenAfterTheCheck() = runTest {
        for (backAnswer in listOf(HttpStatusCode.OK, HttpStatusCode.Conflict, HttpStatusCode.BadRequest)) {
            val moves = mutableListOf<String>()
            val s = storage { request ->
                val body = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                if (request.url.encodedPath.endsWith("/get_metadata")) {
                    return@storage respond("""{"id":"id:F1","rev":"r1","content_hash":"checked"}""", HttpStatusCode.OK)
                }
                moves += body
                when {
                    moves.size == 1 -> respond("""{"metadata":{".tag":"file","id":"id:F1","rev":"r3","content_hash":"newer"}}""", HttpStatusCode.OK)
                    backAnswer == HttpStatusCode.Conflict -> respond("""{"error_summary":"to/conflict/file/..."}""", backAnswer)
                    else -> respond("{}", backAnswer)
                }
            }
            val failure = assertIs<Result.Err>(s.rename(CLOUD_DB_PATH, "/keryx-20260811-103000.db.bak", "r1")).exception
            if (backAnswer == HttpStatusCode.BadRequest) assertIs<CloudStorageException>(failure) else assertIs<SyncConflictException>(failure)
            assertEquals(
                listOf(
                    """{"from_path":"id:F1","to_path":"/keryx-20260811-103000.db.bak","autorename":false}""",
                    """{"from_path":"id:F1","to_path":"$CLOUD_DB_PATH","autorename":false}""",
                ),
                moves,
            )
        }
    }

    /** The move gives the file a new revision, which says nothing about its contents. */
    @Test
    fun renameLeavesUnchangedContentsWhereTheyWereMoved() = runTest {
        var moves = 0
        val s = storage { request ->
            if (request.url.encodedPath.endsWith("/get_metadata")) {
                respond("""{"id":"id:F1","rev":"r1","content_hash":"checked"}""", HttpStatusCode.OK)
            } else {
                moves++
                respond("""{"metadata":{".tag":"file","id":"id:F1","rev":"r2","content_hash":"checked"}}""", HttpStatusCode.OK)
            }
        }
        assertIs<Result.Ok<Unit>>(s.rename(CLOUD_DB_PATH, "/keryx-20260811-103000.db.bak", "r1"))
        assertEquals(1, moves)
    }

    @Test
    fun renameSurfacesADestinationConflict() = runTest {
        val s = renameStorage { respond("""{"error_summary":"to/conflict/file/..."}""", HttpStatusCode.Conflict) }
        assertIs<CloudStorageException>(assertIs<Result.Err>(s.rename(CLOUD_DB_PATH, "/keryx-20260811-103000.db.bak", "r1")).exception)
    }

    @Test
    fun renameMapsAuthFailure() = runTest {
        for (s in listOf(storage { respondError(HttpStatusCode.Unauthorized) }, renameStorage { respondError(HttpStatusCode.Unauthorized) })) {
            assertIs<CloudAuthException>(assertIs<Result.Err>(s.rename(CLOUD_DB_PATH, "/keryx-20260811-103000.db.bak", "r1")).exception)
        }
    }

    @Test
    fun missingTokenIsAuthError() = runTest {
        val s = storage(token = null) { respond("{}", HttpStatusCode.OK) }
        val dest = downloadDestPath()
        val r = s.download(CLOUD_DB_PATH, dest)
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
    }

    @Test
    fun unauthorizedMapsToAuthError() = runTest {
        val s = storage { respondError(HttpStatusCode.Unauthorized) }
        val dest = downloadDestPath()
        val r = s.download(CLOUD_DB_PATH, dest)
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
    }

    @Test
    fun downloadMissingResultHeaderIsCloudStorageError() = runTest {
        val s = storage { respond(byteArrayOf(1, 2, 3), HttpStatusCode.OK) }
        val dest = downloadDestPath()
        val r = s.download(CLOUD_DB_PATH, dest)
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        assertEquals("Missing Dropbox-API-Result header", r.exception.message)
    }

    @Test
    fun downloadResultHeaderMissingRevIsCloudStorageError() = runTest {
        val s = storage {
            respond(byteArrayOf(1, 2, 3), HttpStatusCode.OK, headersOf("dropbox-api-result", """{"name":"keryx.db"}"""))
        }
        val dest = downloadDestPath()
        val r = s.download(CLOUD_DB_PATH, dest)
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        assertEquals("Missing rev in metadata", r.exception.message)
    }

    @Test
    fun uploadUnauthorizedMapsToAuthError() = runTest {
        val s = storage { respondError(HttpStatusCode.Unauthorized) }
        val r = s.upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
    }

    @Test
    fun uploadForbiddenMapsToAuthError() = runTest {
        val s = storage { respondError(HttpStatusCode.Forbidden) }
        val r = s.upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
    }

    @Test
    fun uploadServerErrorMapsToCloudStorageError() = runTest {
        val s = storage { respondError(HttpStatusCode.InternalServerError) }
        val r = s.upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
    }

    @Test
    fun metadataConflictWithOtherErrorTagSurfacesAsError() = runTest {
        val s = storage { respond("""{"error_summary":"some_other_error/..."}""", HttpStatusCode.Conflict) }
        val r = s.metadata(CLOUD_DB_PATH)
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
    }

    @Test
    fun cancellationPropagatesNotConvertedToError() = runTest {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val bytes = byteArrayOf(1, 2, 3, 4)
        val s = storage {
            started.complete(Unit)
            gate.await()
            respond(bytes, HttpStatusCode.OK, headersOf("dropbox-api-result", """{"rev":"r42"}"""))
        }
        var result: Result<CloudFileMeta>? = null
        val job = launch { result = s.download(CLOUD_DB_PATH, downloadDestPath()) }
        runCurrent()
        started.await()
        job.cancel()
        job.join()
        assertNull(result)
    }

    @Test
    fun downloadNetworkExceptionIsCaughtAsCloudStorageError() = runTest {
        val s = storage { throw IOException("boom") }
        val dest = downloadDestPath()
        val r = s.download(CLOUD_DB_PATH, dest)
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
    }

    @Test
    fun uploadNetworkExceptionIsCaughtAsCloudStorageError() = runTest {
        val s = storage { throw IOException("boom") }
        val r = s.upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
    }

    @Test
    fun metadataNetworkExceptionIsCaughtAsCloudStorageError() = runTest {
        val s = storage { throw IOException("boom") }
        val r = s.metadata(CLOUD_DB_PATH)
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
    }

    private fun listPage(entries: String, hasMore: Boolean, cursor: String = "c1") =
        """{"entries":[$entries],"cursor":"$cursor","has_more":$hasMore}"""

    private fun fileEntry(name: String, rev: String, size: Long) =
        """{".tag":"file","name":"$name","path_display":"/$name","rev":"$rev","size":$size}"""

    @Test
    fun listFollowsEveryPageFiltersByPrefixAndSkipsFolders() = runTest {
        val paths = mutableListOf<String>()
        val bodies = mutableListOf<String>()
        val pages = ArrayDeque(
            listOf(
                listPage(
                    fileEntry("ks-g1-d-a-1-aaaaaaaaaaaa.db.gz", "r1", 10) + "," +
                        """{".tag":"folder","name":"ks-folder","path_display":"/ks-folder"}""" + "," +
                        fileEntry("keryx.db.gz", "r2", 20),
                    hasMore = true,
                    cursor = "cur-1",
                ),
                listPage(fileEntry("ks-g1-d-a-2-bbbbbbbbbbbb.db.gz", "r3", 30), hasMore = false),
            ),
        )
        val s = storage { request ->
            paths += request.url.encodedPath
            bodies += (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            respond(pages.removeFirst(), HttpStatusCode.OK)
        }
        val r = s.list("ks-")
        assertIs<Result.Ok<List<CloudFileEntry>>>(r)
        assertEquals(
            listOf(
                CloudFileEntry("ks-g1-d-a-1-aaaaaaaaaaaa.db.gz", "r1", 10),
                CloudFileEntry("ks-g1-d-a-2-bbbbbbbbbbbb.db.gz", "r3", 30),
            ),
            r.value,
        )
        assertEquals(listOf("/2/files/list_folder", "/2/files/list_folder/continue"), paths)
        assertEquals(listOf("""{"path":""}""", """{"cursor":"cur-1"}"""), bodies)
    }

    private fun datedFileEntry(name: String, rev: String, serverModified: String?) =
        """{".tag":"file","name":"$name","path_display":"/$name","rev":"$rev","size":1""" +
            (serverModified?.let { ""","server_modified":"$it"""" } ?: "") + "}"

    @Test
    fun listReportsEachFilesAgeByItsPagesDateAndServerModified() = runTest {
        val pages = ArrayDeque(
            listOf(
                listPage(datedFileEntry("ks-a", "r1", "2026-12-07T09:00:00Z"), hasMore = true, cursor = "cur-1") to
                    "Mon, 07 Dec 2026 10:00:00 GMT",
                listPage(datedFileEntry("ks-b", "r2", "2026-12-07T09:00:00Z"), hasMore = false) to
                    "Mon, 07 Dec 2026 11:00:00 GMT",
            ),
        )
        val s = storage {
            val (body, date) = pages.removeFirst()
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.Date, date))
        }
        val r = s.list("")
        assertIs<Result.Ok<List<CloudFileEntry>>>(r)
        assertEquals(
            listOf(
                CloudFileEntry("ks-a", "r1", 1, 3_600_000L, 1_796_634_000_000L),
                CloudFileEntry("ks-b", "r2", 1, 7_200_000L, 1_796_634_000_000L),
            ),
            r.value,
            "each page's own Date",
        )
    }

    @Test
    fun listReportsAnUnknownAgeWithoutADateOrServerModified() = runTest {
        val s = storage {
            respond(
                listPage(
                    datedFileEntry("ks-no-modified", "r1", null) + "," +
                        datedFileEntry("ks-bad-modified", "r2", "not a time"),
                    hasMore = false,
                ),
                HttpStatusCode.OK,
                headersOf(HttpHeaders.Date, "Mon, 07 Dec 2026 10:00:00 GMT"),
            )
        }
        val r = s.list("")
        assertIs<Result.Ok<List<CloudFileEntry>>>(r)
        assertEquals(listOf(null, null), r.value.map { it.serverAgeMillis })
        assertEquals(listOf(null, null), r.value.map { it.serverModifiedMillis }, "no or an unreadable server_modified")

        val noDate = storage { respond(listPage(datedFileEntry("ks-a", "r1", "2026-12-07T09:00:00Z"), hasMore = false), HttpStatusCode.OK) }
        val r2 = noDate.list("")
        assertIs<Result.Ok<List<CloudFileEntry>>>(r2)
        assertNull(r2.value.single().serverAgeMillis, "no Date header")
        assertEquals(1_796_634_000_000L, r2.value.single().serverModifiedMillis, "the modification time does not need a Date header")

        val badDate = storage {
            respond(
                listPage(datedFileEntry("ks-a", "r1", "2026-12-07T09:00:00Z"), hasMore = false),
                HttpStatusCode.OK,
                headersOf(HttpHeaders.Date, "garbage"),
            )
        }
        val r3 = badDate.list("")
        assertIs<Result.Ok<List<CloudFileEntry>>>(r3)
        assertNull(r3.value.single().serverAgeMillis, "an unreadable Date header")
    }

    @Test
    fun listRefusesACursorAlreadyUsed() = runTest {
        var calls = 0
        val s = storage {
            calls++
            respond(listPage(fileEntry("ks-a", "r1", 1), hasMore = true, cursor = "cur-1"), HttpStatusCode.OK)
        }
        val r = s.list("ks-")
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        // The repeated cursor is refused before it is sent a second time.
        assertEquals(2, calls)
    }

    @Test
    fun listOfANeverWrittenAppFolderIsEmpty() = runTest {
        val s = storage { respond("""{"error_summary":"path/not_found/.."}""", HttpStatusCode.Conflict) }
        val r = s.list("")
        assertIs<Result.Ok<List<CloudFileEntry>>>(r)
        assertEquals(emptyList(), r.value)
    }

    @Test
    fun listConflictWithAnotherErrorIsStorageError() = runTest {
        val s = storage { respond("""{"error_summary":"path/malformed_path/.."}""", HttpStatusCode.Conflict) }
        val r = s.list("")
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
    }

    @Test
    fun listUnauthorizedIsAuthError() = runTest {
        val s = storage { respondError(HttpStatusCode.Unauthorized) }
        val r = s.list("ks-")
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
    }

    @Test
    fun listFailureOnALaterPageIsAnError() = runTest {
        var calls = 0
        val s = storage {
            calls++
            if (calls == 1) respond(listPage(fileEntry("ks-a", "r1", 1), hasMore = true), HttpStatusCode.OK)
            else respondError(HttpStatusCode.InternalServerError)
        }
        val r = s.list("ks-")
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
    }

    @Test
    fun listCancellationPropagates() = runTest {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val s = storage {
            started.complete(Unit)
            gate.await()
            respond(listPage("", hasMore = false), HttpStatusCode.OK)
        }
        var result: Result<List<CloudFileEntry>>? = null
        val job = launch { result = s.list("ks-") }
        runCurrent()
        started.await()
        job.cancel()
        job.join()
        assertNull(result)
    }

    @Test
    fun serverNowIsTheDateOfASmallListingAlsoWithoutAnAppFolder() = runTest {
        val date = headersOf(HttpHeaders.Date, "Mon, 07 Dec 2026 10:00:00 GMT")
        val bodies = mutableListOf<String>()
        val listed = storage { request ->
            bodies += request.url.encodedPath + " " + (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            respond("""{"entries":[],"cursor":"c","has_more":false}""", HttpStatusCode.OK, date)
        }
        assertEquals(Result.Ok(1_796_637_600_000L), listed.serverNow())
        assertEquals(listOf("""/2/files/list_folder {"path":"","limit":1}"""), bodies)

        val noFolder = storage { respond("""{"error_summary":"path/not_found/."}""", HttpStatusCode.Conflict, date) }
        assertEquals(Result.Ok(1_796_637_600_000L), noFolder.serverNow())
    }

    @Test
    fun serverNowIsNullWithoutADateAndAFailureIsReported() = runTest {
        assertEquals(Result.Ok(null), storage { respond("{}", HttpStatusCode.OK) }.serverNow())
        assertIs<Result.Err>(storage { respond("""{"error_summary":"other/."}""", HttpStatusCode.Conflict) }.serverNow())
        val r = storage { respond("", HttpStatusCode.Unauthorized) }.serverNow()
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
    }
}
