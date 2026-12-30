package works.merc.keryx.app.data.cloud

import works.merc.keryx.app.core.CloudStorageFullException
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.CLOUD_DB_PATH
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SyncConflictException
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [OneDriveStorage] is path-addressed (Graph app folder), so each operation is a single
 * request except [OneDriveStorage.download], which reads metadata then fetches the
 * pre-authenticated `@microsoft.graph.downloadUrl`. The client mirrors production DI
 * (`followRedirects=false`) so the manual single-redirect follow is exercised.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OneDriveStorageTest {

    private fun storage(
        token: String? = "tok",
        vararg responses: MockRequestHandler,
    ): Triple<OneDriveStorage, MutableList<HttpRequestData>, () -> Unit> {
        val history = mutableListOf<HttpRequestData>()
        val queue = ArrayDeque(responses.toList())
        val client = HttpClient(MockEngine { request ->
            history.add(request)
            queue.removeFirst().invoke(this, request)
        }) {
            expectSuccess = false
            followRedirects = false
        }
        val verify = { assertTrue(queue.isEmpty(), "Unconsumed mock response handlers remain") }
        return Triple(OneDriveStorage(client, accessTokenProvider = { Result.Ok(token) }), history, verify)
    }

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

    private fun meta(eTag: String = "etag1", downloadUrl: String = "https://dl.example/blob") =
        """{"eTag":"$eTag","@microsoft.graph.downloadUrl":"$downloadUrl"}"""

    @Test
    fun downloadReturnsBytesAndRev() = runTest {
        val bytes = byteArrayOf(1, 2, 3, 4)
        val (s, history, verify) = storage(
            "tok",
            { respond(meta(eTag = "etag42"), HttpStatusCode.OK, jsonHeaders) },
            { respond(bytes, HttpStatusCode.OK) },
        )
        val dest = downloadDestPath()
        val r = s.download(CLOUD_DB_PATH, dest)
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals("etag42", r.value.rev)
        assertContentEquals(bytes, bytesAt(dest))
        assertEquals(2, history.size)
        assertEquals("GET", history[0].method.value)
        assertTrue(history[0].url.toString().contains("approot"))
        assertTrue(history[0].url.toString().contains("keryx.db"))
        // The metadata request is authenticated; the pre-authenticated download URL is not.
        assertEquals("Bearer tok", history[0].headers["Authorization"])
        assertEquals("GET", history[1].method.value)
        assertEquals("https://dl.example/blob", history[1].url.toString())
        assertNull(history[1].headers["Authorization"])
        verify()
    }

    @Test
    fun aThrottledDownloadIsRetriedAfterItsRetryAfter() = runTest {
        val bytes = byteArrayOf(3)
        val (s, history, verify) = storage(
            "tok",
            { respond("", HttpStatusCode.ServiceUnavailable, headersOf(HttpHeaders.RetryAfter, "2")) },
            { respond(meta(eTag = "e9"), HttpStatusCode.OK, jsonHeaders) },
            { respond(bytes, HttpStatusCode.OK) },
        )
        val start = testScheduler.currentTime
        val r = s.download(CLOUD_DB_PATH, downloadDestPath())
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals("e9", r.value.rev)
        assertEquals(3, history.size, "the whole download is run again")
        assertEquals(2_000L, testScheduler.currentTime - start)
        verify()
    }

    @Test
    fun anUploadIntoAFullDriveIsAFullStorage() = runTest {
        val (s, _, verify) = storage(
            "tok",
            { respond("""{"error":{"code":"quotaLimitReached","message":"m"}}""", HttpStatusCode.InsufficientStorage, jsonHeaders) },
        )
        val r = s.upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Err>(r)
        assertIs<CloudStorageFullException>(r.exception)
        verify()
    }

    @Test
    fun aListingIsRetriedAfterADroppedConnection() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { throw IOException("connection reset") },
            { respond("""{"value":[]}""", HttpStatusCode.OK, jsonHeaders) },
        )
        val r = s.list("ks-")
        assertIs<Result.Ok<List<CloudFileEntry>>>(r)
        assertEquals(2, history.size)
        verify()
    }

    @Test
    fun downloadFollowsSingleRedirect() = runTest {
        val bytes = byteArrayOf(9, 8, 7)
        val (s, history, verify) = storage(
            "tok",
            { respond(meta(eTag = "etagR"), HttpStatusCode.OK, jsonHeaders) },
            { respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://cdn.example/x")) },
            { respond(bytes, HttpStatusCode.OK) },
        )
        val dest = downloadDestPath()
        val r = s.download(CLOUD_DB_PATH, dest)
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals("etagR", r.value.rev)
        assertContentEquals(bytes, bytesAt(dest))
        assertEquals(3, history.size)
        assertEquals("https://cdn.example/x", history[2].url.toString())
        verify()
    }

    @Test
    fun downloadFileNotFoundIsCloudStorageError() = runTest {
        val (s, history, verify) = storage("tok", { respondError(HttpStatusCode.NotFound) })
        val dest = downloadDestPath()
        val r = s.download(CLOUD_DB_PATH, dest)
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        assertEquals(1, history.size)
        verify()
    }

    @Test
    fun uploadSendsIfMatchAndSucceeds() = runTest {
        val (s, history, verify) = storage("tok", { respond("""{"eTag":"etag2"}""", HttpStatusCode.OK, jsonHeaders) })
        val r = s.upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)), expectedRev = "etag1")
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals("etag2", r.value.rev)
        assertEquals(1, history.size)
        assertEquals("PUT", history[0].method.value)
        assertTrue(history[0].url.toString().contains(":/content"))
        assertEquals("etag1", history[0].headers["If-Match"])
        verify()
    }

    @Test
    fun uploadConflictWhenIfMatchFails() = runTest {
        val (s, history, verify) = storage("tok", { respondError(HttpStatusCode.PreconditionFailed) })
        val r = s.upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)), expectedRev = "etag1")
        assertIs<Result.Err>(r)
        assertIs<SyncConflictException>(r.exception)
        assertEquals(1, history.size)
        verify()
    }

    @Test
    fun uploadWithNullExpectedRevSendsNoIfMatch() = runTest {
        val (s, history, verify) = storage("tok", { respond("""{"eTag":"etag2"}""", HttpStatusCode.OK, jsonHeaders) })
        val r = s.upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)), expectedRev = null)
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals(1, history.size)
        assertEquals("PUT", history[0].method.value)
        assertNull(history[0].headers["If-Match"])
        verify()
    }

    @Test
    fun createSucceedsWithConflictBehaviorFail() = runTest {
        val (s, history, verify) = storage("tok", { respond("""{"eTag":"etag1"}""", HttpStatusCode.Created, jsonHeaders) })
        val r = s.create(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals("etag1", r.value.rev)
        assertEquals(1, history.size)
        assertEquals("PUT", history[0].method.value)
        assertTrue(history[0].url.toString().contains("conflictBehavior"))
        verify()
    }

    @Test
    fun createConflictWhenAlreadyExists() = runTest {
        val (s, history, verify) = storage("tok", { respondError(HttpStatusCode.Conflict) })
        val r = s.create(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Err>(r)
        assertIs<SyncConflictException>(r.exception)
        assertEquals(1, history.size)
        verify()
    }

    @Test
    fun deleteRemovesFile() = runTest {
        val (s, history, verify) = storage("tok", { respond("", HttpStatusCode.NoContent) })
        assertIs<Result.Ok<Unit>>(s.delete(CLOUD_DB_PATH))
        assertEquals(1, history.size)
        assertEquals("DELETE", history[0].method.value)
        verify()
    }

    @Test
    fun deleteMissingFileIsSuccess() = runTest {
        val (s, history, verify) = storage("tok", { respondError(HttpStatusCode.NotFound) })
        assertIs<Result.Ok<Unit>>(s.delete(CLOUD_DB_PATH))
        assertEquals(1, history.size)
        verify()
    }

    @Test
    fun metadataReturnsETagOrNull() = runTest {
        val (yes, _, yesVerify) = storage("tok", { respond("""{"eTag":"e7"}""", HttpStatusCode.OK, jsonHeaders) })
        assertEquals("e7", (yes.metadata(CLOUD_DB_PATH) as Result.Ok<CloudFileMeta?>).value?.rev)
        yesVerify()

        val (no, _, noVerify) = storage("tok", { respondError(HttpStatusCode.NotFound) })
        assertNull((no.metadata(CLOUD_DB_PATH) as Result.Ok<CloudFileMeta?>).value)
        noVerify()
    }

    @Test
    fun authenticateOkOn200() = runTest {
        val (s, _, verify) = storage("tok", { respond("{}", HttpStatusCode.OK, jsonHeaders) })
        assertIs<Result.Ok<Unit>>(s.authenticate())
        verify()
    }

    @Test
    fun authenticateOkWhenAppFolderNotYetCreated() = runTest {
        // 404 on approot means a valid token whose app folder has not been provisioned — still connected.
        val (s, _, verify) = storage("tok", { respondError(HttpStatusCode.NotFound) })
        assertIs<Result.Ok<Unit>>(s.authenticate())
        verify()
    }

    @Test
    fun authenticateUnauthorizedIsAuthError() = runTest {
        val (s, _, verify) = storage("tok", { respondError(HttpStatusCode.Unauthorized) })
        val r = s.authenticate()
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
        verify()
    }

    @Test
    fun missingTokenIsAuthError() = runTest {
        val (s, history, verify) = storage(token = null)
        val dest = downloadDestPath()
        val r = s.download(CLOUD_DB_PATH, dest)
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
        assertEquals(0, history.size)
        verify()
    }

    @Test
    fun unauthorizedOnMetadataMapsToAuthError() = runTest {
        val (s, history, verify) = storage("tok", { respondError(HttpStatusCode.Unauthorized) })
        val dest = downloadDestPath()
        val r = s.download(CLOUD_DB_PATH, dest)
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
        assertEquals(1, history.size)
        verify()
    }

    @Test
    fun downloadNetworkExceptionIsCloudStorageError() = runTest {
        val (s, history, verify) = storage("tok", { throw IOException("boom") }, { throw IOException("boom") }, { throw IOException("boom") })
        val dest = downloadDestPath()
        val r = s.download(CLOUD_DB_PATH, dest)
        assertIs<Result.Err>(r)
        assertEquals(CloudStorageException::class, r.exception::class)
        assertEquals(3, history.size, "the first attempt and two retries")
        verify()
    }

    @Test
    fun cancellationPropagatesNotConvertedToError() = runTest {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val (s, _, _) = storage(
            "tok",
            {
                started.complete(Unit)
                gate.await()
                respond(meta(), HttpStatusCode.OK, jsonHeaders)
            },
        )
        var result: Result<CloudFileMeta>? = null
        val job = launch { result = s.download(CLOUD_DB_PATH, downloadDestPath()) }
        runCurrent()
        started.await()
        job.cancel()
        job.join()
        assertNull(result)
    }

    @Test
    fun renamePatchesTheItemName() = runTest {
        var capturedPath: String? = null
        var capturedBody: String? = null
        val (s, history, verify) = storage(
            "tok",
            { request ->
                capturedPath = request.url.encodedPath
                capturedBody = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                respond("{}", HttpStatusCode.OK, jsonHeaders)
            },
        )
        val r = s.rename(CLOUD_DB_PATH, "/keryx-20260811-103000.db.bak", "etag1")
        assertIs<Result.Ok<Unit>>(r)
        assertEquals(1, history.size)
        assertEquals("PATCH", history[0].method.value)
        assertEquals("/v1.0/me/drive/special/approot:/keryx.db", capturedPath)
        assertEquals("""{"name":"keryx-20260811-103000.db.bak"}""", capturedBody)
        assertEquals("etag1", history[0].headers["If-Match"])
        verify()
    }

    @Test
    fun renameOfAnItemWithAnotherETagIsAConflict() = runTest {
        val (s, _, verify) = storage("tok", { respondError(HttpStatusCode.PreconditionFailed) })
        val r = s.rename(CLOUD_DB_PATH, "/keryx-20260811-103000.db.bak", "etag1")
        assertIs<SyncConflictException>(assertIs<Result.Err>(r).exception)
        verify()
    }

    @Test
    fun renameTreatsAnAbsentItemAsSuccess() = runTest {
        val (s, _, verify) = storage("tok", { respondError(HttpStatusCode.NotFound) })
        val r = s.rename(CLOUD_DB_PATH, "/keryx-20260811-103000.db.bak", "etag1")
        assertIs<Result.Ok<Unit>>(r)
        verify()
    }

    @Test
    fun renameSurfacesANameConflict() = runTest {
        val (s, _, verify) = storage("tok", { respondError(HttpStatusCode.Conflict) })
        val r = s.rename(CLOUD_DB_PATH, "/keryx-20260811-103000.db.bak", "etag1")
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        verify()
    }

    private fun itemEntry(name: String, eTag: String, size: Long) =
        """{"name":"$name","eTag":"$eTag","size":$size,"file":{"mimeType":"application/octet-stream"}}"""

    @Test
    fun listFollowsNextLinkVerbatimFiltersByPrefixAndSkipsFolders() = runTest {
        val nextLink = "https://graph.microsoft.com/v1.0/me/drive/special/approot/children?\$skiptoken=abc&\$top=999"
        val (s, history, verify) = storage(
            "tok",
            {
                respond(
                    """{"@odata.nextLink":"$nextLink","value":[""" +
                        itemEntry("ks-g1-d-a-1-aaaaaaaaaaaa.db.gz", "\\\"{E1},1\\\"", 10) + "," +
                        itemEntry("keryx.db.gz", "e2", 20) + "," +
                        """{"name":"ks-dir","eTag":"e3","size":0,"folder":{"childCount":0}}""" +
                        "]}",
                    HttpStatusCode.OK,
                    jsonHeaders,
                )
            },
            {
                respond(
                    """{"value":[""" + itemEntry("ks-g1-d-a-2-bbbbbbbbbbbb.db.gz", "e4", 30) + "]}",
                    HttpStatusCode.OK,
                    jsonHeaders,
                )
            },
        )
        val r = s.list("ks-")
        assertIs<Result.Ok<List<CloudFileEntry>>>(r)
        assertEquals(
            listOf(
                CloudFileEntry("ks-g1-d-a-1-aaaaaaaaaaaa.db.gz", "\"{E1},1\"", 10),
                CloudFileEntry("ks-g1-d-a-2-bbbbbbbbbbbb.db.gz", "e4", 30),
            ),
            r.value,
        )
        val first = history[0].url
        assertEquals("/v1.0/me/drive/special/approot/children", first.encodedPath)
        assertEquals("name,eTag,size,file,folder,lastModifiedDateTime", first.parameters["\$select"])
        assertEquals("999", first.parameters["\$top"])
        assertEquals(nextLink, history[1].url.toString())
        verify()
    }

    private fun datedItemEntry(name: String, lastModified: String?) =
        """{"name":"$name","eTag":"e-$name","size":1,"file":{"mimeType":"application/octet-stream"}""" +
            (lastModified?.let { ""","lastModifiedDateTime":"$it"""" } ?: "") + "}"

    private fun jsonHeadersWithDate(date: String) =
        headersOf(HttpHeaders.ContentType to listOf("application/json"), HttpHeaders.Date to listOf(date))

    @Test
    fun listReportsEachFilesAgeByItsPagesDateAndLastModifiedDateTime() = runTest {
        val nextLink = "https://graph.microsoft.com/v1.0/me/drive/special/approot/children?\$skiptoken=abc"
        val (s, _, verify) = storage(
            "tok",
            {
                respond(
                    """{"@odata.nextLink":"$nextLink","value":[${datedItemEntry("ks-a", "2026-12-07T09:00:00Z")}]}""",
                    HttpStatusCode.OK,
                    jsonHeadersWithDate("Mon, 07 Dec 2026 10:00:00 GMT"),
                )
            },
            {
                respond(
                    """{"value":[${datedItemEntry("ks-b", "2026-12-07T09:00:00.5Z")}]}""",
                    HttpStatusCode.OK,
                    jsonHeadersWithDate("Mon, 07 Dec 2026 11:00:00 GMT"),
                )
            },
        )
        val r = s.list("")
        assertIs<Result.Ok<List<CloudFileEntry>>>(r)
        assertEquals(
            listOf(
                CloudFileEntry("ks-a", "e-ks-a", 1, 3_600_000L, 1_796_634_000_000L),
                CloudFileEntry("ks-b", "e-ks-b", 1, 7_199_500L, 1_796_634_000_500L),
            ),
            r.value,
        )
        verify()
    }

    @Test
    fun listReportsAnUnknownAgeWithoutADateOrLastModifiedDateTime() = runTest {
        val (s, _, verify) = storage(
            "tok",
            {
                respond(
                    """{"value":[${datedItemEntry("ks-none", null)},${datedItemEntry("ks-bad", "later")}]}""",
                    HttpStatusCode.OK,
                    jsonHeadersWithDate("Mon, 07 Dec 2026 10:00:00 GMT"),
                )
            },
            { respond("""{"value":[${datedItemEntry("ks-a", "2026-12-07T09:00:00Z")}]}""", HttpStatusCode.OK, jsonHeaders) },
            {
                respond(
                    """{"value":[${datedItemEntry("ks-a", "2026-12-07T09:00:00Z")}]}""",
                    HttpStatusCode.OK,
                    jsonHeadersWithDate("garbage"),
                )
            },
        )
        val r = s.list("")
        assertIs<Result.Ok<List<CloudFileEntry>>>(r)
        assertEquals(listOf(null, null), r.value.map { it.serverAgeMillis })
        assertEquals(listOf(null, null), r.value.map { it.serverModifiedMillis }, "no or an unreadable lastModifiedDateTime")
        val r2 = s.list("")
        assertIs<Result.Ok<List<CloudFileEntry>>>(r2)
        assertNull(r2.value.single().serverAgeMillis, "no Date header")
        assertEquals(1_796_634_000_000L, r2.value.single().serverModifiedMillis, "the modification time does not need a Date header")
        val r3 = s.list("")
        assertIs<Result.Ok<List<CloudFileEntry>>>(r3)
        assertNull(r3.value.single().serverAgeMillis, "an unreadable Date header")
        verify()
    }

    @Test
    fun listOfAnUnprovisionedAppFolderIsEmpty() = runTest {
        val (s, _, verify) = storage("tok", { respond("", HttpStatusCode.NotFound) })
        val r = s.list("")
        assertIs<Result.Ok<List<CloudFileEntry>>>(r)
        assertEquals(emptyList(), r.value)
        verify()
    }

    @Test
    fun listRefusesANextLinkOffGraph() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { respond("""{"@odata.nextLink":"https://evil.example/children","value":[]}""", HttpStatusCode.OK, jsonHeaders) },
        )
        val r = s.list("ks-")
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        assertEquals(1, history.size)
        verify()
    }

    @Test
    fun listRefusesANextLinkAlreadyFollowed() = runTest {
        val nextLink = "https://graph.microsoft.com/v1.0/me/drive/special/approot/children?\$skiptoken=abc"
        val page = """{"@odata.nextLink":"$nextLink","value":[""" + itemEntry("ks-a", "e1", 1) + "]}"
        val (s, history, verify) = storage(
            "tok",
            { respond(page, HttpStatusCode.OK, jsonHeaders) },
            { respond(page, HttpStatusCode.OK, jsonHeaders) },
        )
        val r = s.list("ks-")
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        // The repeated link is refused before it is requested a second time.
        assertEquals(2, history.size)
        verify()
    }

    @Test
    fun listFollowsDistinctNextLinksPastAnEmptyPage() = runTest {
        val link2 = "https://graph.microsoft.com/v1.0/me/drive/special/approot/children?\$skiptoken=p2"
        val link3 = "https://graph.microsoft.com/v1.0/me/drive/special/approot/children?\$skiptoken=p3"
        val (s, history, verify) = storage(
            "tok",
            { respond("""{"@odata.nextLink":"$link2","value":[]}""", HttpStatusCode.OK, jsonHeaders) },
            { respond("""{"@odata.nextLink":"$link3","value":[]}""", HttpStatusCode.OK, jsonHeaders) },
            { respond("""{"value":[""" + itemEntry("ks-a", "e1", 1) + "]}", HttpStatusCode.OK, jsonHeaders) },
        )
        val r = s.list("ks-")
        assertIs<Result.Ok<List<CloudFileEntry>>>(r)
        assertEquals(listOf(CloudFileEntry("ks-a", "e1", 1)), r.value)
        assertEquals(3, history.size)
        verify()
    }

    @Test
    fun list404OnALaterPageIsStorageError() = runTest {
        val nextLink = "https://graph.microsoft.com/v1.0/me/drive/special/approot/children?\$skiptoken=abc"
        val (s, _, verify) = storage(
            "tok",
            { respond("""{"@odata.nextLink":"$nextLink","value":[]}""", HttpStatusCode.OK, jsonHeaders) },
            { respond("", HttpStatusCode.NotFound) },
        )
        val r = s.list("ks-")
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        verify()
    }

    @Test
    fun listUnauthorizedIsAuthError() = runTest {
        val (s, _, verify) = storage("tok", { respondError(HttpStatusCode.Unauthorized) })
        val r = s.list("ks-")
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
        verify()
    }

    @Test
    fun listCancellationPropagates() = runTest {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val (s, _, _) = storage(
            "tok",
            {
                started.complete(Unit)
                gate.await()
                respond("""{"value":[]}""", HttpStatusCode.OK, jsonHeaders)
            },
        )
        var result: Result<List<CloudFileEntry>>? = null
        val job = launch { result = s.list("ks-") }
        runCurrent()
        started.await()
        job.cancel()
        job.join()
        assertNull(result)
    }

    @Test
    fun serverNowIsTheDateOfASmallListingAlsoWithoutAFolder() = runTest {
        val date = headersOf(HttpHeaders.Date, "Mon, 07 Dec 2026 10:00:00 GMT")
        val (s, history, verify) = storage("tok", { respond("""{"value":[]}""", HttpStatusCode.OK, date) })
        assertEquals(Result.Ok(1_796_637_600_000L), s.serverNow())
        assertTrue(history.single().url.encodedPath.endsWith("/children"))
        assertEquals("1", history.single().url.parameters["\$top"])
        verify()

        val (absent, _, verifyAbsent) = storage("tok", { respond("", HttpStatusCode.NotFound, date) })
        assertEquals(Result.Ok(1_796_637_600_000L), absent.serverNow())
        verifyAbsent()
    }

    @Test
    fun serverNowIsNullWithoutADateAndAFailureIsReported() = runTest {
        val (undated, _, verifyUndated) = storage("tok", { respond("""{"value":[]}""", HttpStatusCode.OK) })
        assertEquals(Result.Ok(null), undated.serverNow())
        verifyUndated()

        val (rejected, _, verifyRejected) = storage("tok", { respond("", HttpStatusCode.Unauthorized) })
        val r = rejected.serverNow()
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
        verifyRejected()
    }
}
