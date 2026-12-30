package works.merc.keryx.app.data.cloud.nextcloud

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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.CLOUD_DB_GZ_PATH
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SyncConflictException
import works.merc.keryx.app.data.cloud.AppPasswordCredentials
import works.merc.keryx.app.data.cloud.CloudCredentials
import works.merc.keryx.app.data.cloud.CloudFileEntry
import works.merc.keryx.app.data.cloud.CloudFileMeta
import works.merc.keryx.app.data.cloud.OAuthTokens
import works.merc.keryx.app.data.cloud.bytesAt
import works.merc.keryx.app.data.cloud.downloadDestPath
import works.merc.keryx.app.data.cloud.uploadSourceOf
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NextcloudStorageTest {

    private val credentials = AppPasswordCredentials(
        serverUrl = "https://cloud.example.com/nc",
        userId = "alice smith",
        loginName = "alice@example.com",
        appPassword = "app-pass",
    )

    private val base = "https://cloud.example.com/nc/remote.php/dav/files/alice%20smith"
    private val dbUrl = "$base/Keryx/keryx.db.gz"

    private fun storage(
        creds: CloudCredentials? = credentials,
        vararg responses: MockRequestHandler,
    ): Triple<NextcloudStorage, MutableList<HttpRequestData>, () -> Unit> {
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
        return Triple(NextcloudStorage(client, credentialsProvider = { Result.Ok(creds) }, newTempName = { ".upload-1.tmp" }), history, verify)
    }

    private fun multistatus(prefix: String, etag: String) = """
        <?xml version="1.0"?>
        <$prefix:multistatus xmlns:$prefix="DAV:" xmlns:oc="http://owncloud.org/ns">
          <$prefix:response>
            <$prefix:href>/nc/remote.php/dav/files/alice%20smith/Keryx/keryx.db.gz</$prefix:href>
            <$prefix:propstat>
              <$prefix:prop><$prefix:getetag>&quot;$etag&quot;</$prefix:getetag></$prefix:prop>
              <$prefix:status>HTTP/1.1 200 OK</$prefix:status>
            </$prefix:propstat>
          </$prefix:response>
        </$prefix:multistatus>
    """.trimIndent()

    private val multiStatus = HttpStatusCode(207, "Multi-Status")

    private fun HttpRequestData.header(name: String): String? = headers[name]

    @Test
    fun everyRequestCarriesBasicAuthAndAUserAgent() = runTest {
        val (s, history, verify) = storage(credentials, { respond("", multiStatus) })
        assertIs<Result.Ok<Unit>>(s.authenticate())
        val request = history.single()
        assertEquals("PROPFIND", request.method.value)
        assertEquals("$base/", request.url.toString())
        assertEquals("0", request.header("Depth"))
        // Basic base64("alice@example.com:app-pass")
        assertEquals("Basic YWxpY2VAZXhhbXBsZS5jb206YXBwLXBhc3M=", request.header(HttpHeaders.Authorization))
        assertTrue(request.header(HttpHeaders.UserAgent).orEmpty().isNotEmpty())
        verify()
    }

    @Test
    fun authenticate401IsAuthError() = runTest {
        val (s, _, verify) = storage(credentials, { respond("", HttpStatusCode.Unauthorized) })
        val r = s.authenticate()
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
        verify()
    }

    @Test
    fun metadataReadsTheEtagWhateverTheNamespacePrefix() = runTest {
        for (prefix in listOf("d", "D")) {
            val (s, history, verify) = storage(credentials, { respond(multistatus(prefix, "abc123"), multiStatus) })
            val r = s.metadata(CLOUD_DB_GZ_PATH)
            assertIs<Result.Ok<CloudFileMeta?>>(r)
            assertEquals("\"abc123\"", r.value?.rev, "prefix $prefix")
            assertEquals(dbUrl, history.single().url.toString())
            assertEquals("PROPFIND", history.single().method.value)
            verify()
        }
    }

    @Test
    fun metadata404IsAbsent() = runTest {
        val (s, _, verify) = storage(credentials, { respond("", HttpStatusCode.NotFound) })
        val r = s.metadata(CLOUD_DB_GZ_PATH)
        assertIs<Result.Ok<CloudFileMeta?>>(r)
        assertNull(r.value)
        verify()
    }

    @Test
    fun metadataWithoutAnEtagIsStorageError() = runTest {
        val (s, _, verify) = storage(credentials, { respond("<d:multistatus xmlns:d=\"DAV:\"/>", multiStatus) })
        val r = s.metadata(CLOUD_DB_GZ_PATH)
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        verify()
    }

    @Test
    fun aRedirectIsAStorageErrorAndIsNotFollowed() = runTest {
        val (s, history, verify) = storage(
            credentials,
            { respond("", HttpStatusCode.MovedPermanently, headersOf(HttpHeaders.Location, "http://elsewhere/")) },
        )
        val r = s.metadata(CLOUD_DB_GZ_PATH)
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        assertEquals(1, history.size)
        verify()
    }

    @Test
    fun downloadStreamsTheBodyAndReturnsItsEtag() = runTest {
        val bytes = byteArrayOf(1, 2, 3)
        val (s, history, verify) = storage(
            credentials,
            { respond(bytes, HttpStatusCode.OK, headersOf(HttpHeaders.ETag, "\"e1\"")) },
        )
        val dest = downloadDestPath()
        val r = s.download(CLOUD_DB_GZ_PATH, dest)
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals("\"e1\"", r.value.rev)
        assertContentEquals(bytes, bytesAt(dest))
        assertEquals("GET", history.single().method.value)
        assertEquals(dbUrl, history.single().url.toString())
        verify()
    }

    @Test
    fun aRateLimitedDownloadIsRetriedAfterItsRetryAfter() = runTest {
        val bytes = byteArrayOf(4, 5)
        val (s, history, verify) = storage(
            credentials,
            { respond("", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "1")) },
            { respond(bytes, HttpStatusCode.OK, headersOf(HttpHeaders.ETag, "\"e2\"")) },
        )
        val r = s.download(CLOUD_DB_GZ_PATH, downloadDestPath())
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals(2, history.size)
        verify()
    }

    @Test
    fun aMetadataRequestIsRetriedAfterATransient504() = runTest {
        val (s, history, verify) = storage(
            credentials,
            { respondError(HttpStatusCode.GatewayTimeout) },
            { respond("", HttpStatusCode.NotFound) },
        )
        val r = s.metadata(CLOUD_DB_GZ_PATH)
        assertIs<Result.Ok<CloudFileMeta?>>(r)
        assertNull(r.value, "the file is absent")
        assertEquals(2, history.size)
        verify()
    }

    @Test
    fun download404IsStorageError() = runTest {
        val (s, _, verify) = storage(credentials, { respond("", HttpStatusCode.NotFound) })
        val r = s.download(CLOUD_DB_GZ_PATH, downloadDestPath())
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        verify()
    }

    @Test
    fun downloadWithoutAnEtagIsStorageError() = runTest {
        val (s, _, verify) = storage(credentials, { respond(byteArrayOf(1), HttpStatusCode.OK) })
        val r = s.download(CLOUD_DB_GZ_PATH, downloadDestPath())
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        verify()
    }

    @Test
    fun uploadPassesTheExpectedRevThroughAsIfMatchAndPrefersOcEtag() = runTest {
        val (s, history, verify) = storage(
            credentials,
            { respond("", HttpStatusCode.NoContent, headersOf("OC-ETag" to listOf("\"oc2\""), HttpHeaders.ETag to listOf("\"e2\""))) },
        )
        val r = s.upload(CLOUD_DB_GZ_PATH, uploadSourceOf(byteArrayOf(5)), expectedRev = "\"e1\"")
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals("\"oc2\"", r.value.rev)
        val request = history.single()
        assertEquals("PUT", request.method.value)
        assertEquals(dbUrl, request.url.toString())
        assertEquals("\"e1\"", request.header(HttpHeaders.IfMatch))
        verify()
    }

    @Test
    fun uploadFallsBackToEtagAndOmitsIfMatchWithoutAnExpectedRev() = runTest {
        val (s, history, verify) = storage(credentials, { respond("", HttpStatusCode.Created, headersOf(HttpHeaders.ETag, "\"e3\"")) })
        val r = s.upload(CLOUD_DB_GZ_PATH, uploadSourceOf(byteArrayOf(5)))
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals("\"e3\"", r.value.rev)
        assertNull(history.single().header(HttpHeaders.IfMatch))
        verify()
    }

    @Test
    fun anUploadIntoAFullServerIsAFullStorage() = runTest {
        val (s, _, verify) = storage(credentials, { respond("", HttpStatusCode.InsufficientStorage) })
        val r = s.upload(CLOUD_DB_GZ_PATH, uploadSourceOf(byteArrayOf(5)))
        assertIs<Result.Err>(r)
        assertIs<CloudStorageFullException>(r.exception)
        verify()
    }

    @Test
    fun uploadWithoutAnEtagIsStorageError() = runTest {
        val (s, _, verify) = storage(credentials, { respond("", HttpStatusCode.NoContent) })
        val r = s.upload(CLOUD_DB_GZ_PATH, uploadSourceOf(byteArrayOf(5)), expectedRev = "\"e1\"")
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        verify()
    }

    @Test
    fun uploadPreconditionFailedIsAConflict() = runTest {
        val (s, _, verify) = storage(credentials, { respond("", HttpStatusCode.PreconditionFailed) })
        val r = s.upload(CLOUD_DB_GZ_PATH, uploadSourceOf(byteArrayOf(5)), expectedRev = "\"e1\"")
        assertIs<Result.Err>(r)
        assertIs<SyncConflictException>(r.exception)
        verify()
    }

    /** A 423 wrote nothing: not "another device wrote first", so a storage error for the next sync to retry. */
    @Test
    fun uploadLockedIsAStorageErrorNotAConflict() = runTest {
        val (s, _, verify) = storage(credentials, { respond("", HttpStatusCode.Locked) })
        val r = s.upload(CLOUD_DB_GZ_PATH, uploadSourceOf(byteArrayOf(5)), expectedRev = "\"e1\"")
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception, "a lock wrote nothing: not a conflict")
        verify()
    }

    @Test
    fun uploadInsufficientStorageIsStorageError() = runTest {
        val (s, _, verify) = storage(credentials, { respond("", HttpStatusCode.InsufficientStorage) })
        val r = s.upload(CLOUD_DB_GZ_PATH, uploadSourceOf(byteArrayOf(5)), expectedRev = "\"e1\"")
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        verify()
    }

    @Test
    fun createMakesTheFolderUploadsToATempNameAndMovesItIntoPlace() = runTest {
        val (s, history, verify) = storage(
            credentials,
            { respond("", HttpStatusCode.MethodNotAllowed) }, // MKCOL: folder exists
            { respond("", HttpStatusCode.Created, headersOf(HttpHeaders.ETag, "\"tmp\"")) }, // PUT temp
            { respond("", HttpStatusCode.Created, headersOf("OC-ETag", "\"final\"")) }, // MOVE
        )
        val r = s.create(CLOUD_DB_GZ_PATH, uploadSourceOf(byteArrayOf(7)))
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals("\"final\"", r.value.rev)
        assertEquals(listOf("MKCOL", "PUT", "MOVE"), history.map { it.method.value })
        assertEquals("$base/Keryx", history[0].url.toString())
        assertEquals("$base/Keryx/.upload-1.tmp", history[1].url.toString())
        assertNull(history[1].header(HttpHeaders.IfMatch))
        assertEquals("$base/Keryx/.upload-1.tmp", history[2].url.toString())
        assertEquals(dbUrl, history[2].header("Destination"))
        assertEquals("F", history[2].header("Overwrite"))
        verify()
    }

    @Test
    fun createOnAnExistingFileIsAConflictAndRemovesTheTempFile() = runTest {
        val (s, history, verify) = storage(
            credentials,
            { respond("", HttpStatusCode.Created) }, // MKCOL: folder created
            { respond("", HttpStatusCode.Created, headersOf(HttpHeaders.ETag, "\"tmp\"")) },
            { respond("", HttpStatusCode.PreconditionFailed) }, // MOVE: destination exists
            { respond("", HttpStatusCode.NoContent) }, // DELETE temp
        )
        val r = s.create(CLOUD_DB_GZ_PATH, uploadSourceOf(byteArrayOf(7)))
        assertIs<Result.Err>(r)
        assertIs<SyncConflictException>(r.exception)
        assertEquals(listOf("MKCOL", "PUT", "MOVE", "DELETE"), history.map { it.method.value })
        assertEquals("$base/Keryx/.upload-1.tmp", history[3].url.toString())
        verify()
    }

    @Test
    fun createOntoALockedDestinationIsAStorageErrorAndRemovesTheTempFile() = runTest {
        val (s, history, verify) = storage(
            credentials,
            { respond("", HttpStatusCode.Created) },
            { respond("", HttpStatusCode.Created, headersOf(HttpHeaders.ETag, "\"tmp\"")) },
            { respond("", HttpStatusCode.Locked) }, // MOVE: destination locked
            { respond("", HttpStatusCode.NoContent) }, // DELETE temp
        )
        val r = s.create(CLOUD_DB_GZ_PATH, uploadSourceOf(byteArrayOf(7)))
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception, "a lock created nothing: not a conflict")
        assertEquals(listOf("MKCOL", "PUT", "MOVE", "DELETE"), history.map { it.method.value })
        verify()
    }

    @Test
    fun createWhenTheFolderIsLockedIsAStorageError() = runTest {
        val (s, history, verify) = storage(credentials, { respond("", HttpStatusCode.Locked) }) // MKCOL
        val r = s.create(CLOUD_DB_GZ_PATH, uploadSourceOf(byteArrayOf(7)))
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception, "a lock created nothing: not a conflict")
        assertEquals(listOf("MKCOL"), history.map { it.method.value })
        verify()
    }

    @Test
    fun createWhenTheTempUploadIsLockedIsAStorageErrorAndRemovesTheTempFile() = runTest {
        val (s, history, verify) = storage(
            credentials,
            { respond("", HttpStatusCode.Created) },
            { respond("", HttpStatusCode.Locked) }, // PUT temp: locked
            { respond("", HttpStatusCode.NoContent) }, // DELETE temp
        )
        val r = s.create(CLOUD_DB_GZ_PATH, uploadSourceOf(byteArrayOf(7)))
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception, "a lock created nothing: not a conflict")
        assertEquals(listOf("MKCOL", "PUT", "DELETE"), history.map { it.method.value })
        assertEquals("$base/Keryx/.upload-1.tmp", history[2].url.toString())
        verify()
    }

    @Test
    fun createRemovesTheTempFileWhenTheUploadFails() = runTest {
        val (s, history, verify) = storage(
            credentials,
            { respond("", HttpStatusCode.Created) },
            { respond("", HttpStatusCode.InsufficientStorage) },
            { respond("", HttpStatusCode.NotFound) }, // DELETE temp: nothing was written
        )
        val r = s.create(CLOUD_DB_GZ_PATH, uploadSourceOf(byteArrayOf(7)))
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        assertEquals(listOf("MKCOL", "PUT", "DELETE"), history.map { it.method.value })
        verify()
    }

    @Test
    fun createRemovesTheTempFileWhenTheUploadThrows() = runBlocking {
        val (s, history, verify) = storage(
            credentials,
            { respond("", HttpStatusCode.Created) },
            { throw kotlinx.io.IOException("connection reset") }, // PUT
            { respond("", HttpStatusCode.NoContent) }, // DELETE temp
        )
        // In real time: the cleanup's withTimeoutOrNull would otherwise run on runTest's virtual
        // clock, which skips straight past the timeout while the engine answers on another thread.
        runCatching { s.create(CLOUD_DB_GZ_PATH, uploadSourceOf(byteArrayOf(7))) }
        assertEquals(listOf("MKCOL", "PUT", "DELETE"), history.map { it.method.value })
        assertEquals("$base/Keryx/.upload-1.tmp", history[2].url.toString())
        verify()
    }

    @Test
    fun createStopsWhenTheFolderCannotBeMade() = runTest {
        val (s, history, verify) = storage(credentials, { respond("", HttpStatusCode.Forbidden) })
        val r = s.create(CLOUD_DB_GZ_PATH, uploadSourceOf(byteArrayOf(7)))
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
        assertEquals(1, history.size)
        verify()
    }

    @Test
    fun deleteIsIdempotent() = runTest {
        val (s, history, verify) = storage(credentials, { respond("", HttpStatusCode.NotFound) })
        assertIs<Result.Ok<Unit>>(s.delete(CLOUD_DB_GZ_PATH))
        assertEquals("DELETE", history.single().method.value)
        assertEquals(dbUrl, history.single().url.toString())
        verify()
    }

    @Test
    fun renameMovesWithoutOverwritingAndAMissingSourceIsDone() = runTest {
        val (s, history, verify) = storage(
            credentials,
            { respond("", HttpStatusCode.Created) },
            // A missing source fails the If-Match first.
            { respond("", HttpStatusCode.PreconditionFailed) },
            { respond("", HttpStatusCode.NotFound) },
        )
        assertIs<Result.Ok<Unit>>(s.rename(CLOUD_DB_GZ_PATH, "/keryx-20260811-103000.db.gz.bak", "\"e1\""))
        val request = history[0]
        assertEquals("MOVE", request.method.value)
        assertEquals(dbUrl, request.url.toString())
        assertEquals("$base/Keryx/keryx-20260811-103000.db.gz.bak", request.header("Destination"))
        assertEquals("F", request.header("Overwrite"))
        assertEquals("\"e1\"", request.header("If-Match"))
        assertIs<Result.Ok<Unit>>(s.rename(CLOUD_DB_GZ_PATH, "/keryx-20260811-103000.db.gz.bak", "\"e1\""))
        verify()
    }

    @Test
    fun renameOfAChangedFileOrOntoAnExistingOneIsAConflict() = runTest {
        val (s, _, verify) = storage(
            credentials,
            { respond("", HttpStatusCode.PreconditionFailed) },
            { respond(multistatus("d", "\"e2\""), HttpStatusCode.MultiStatus) },
        )
        val r = s.rename(CLOUD_DB_GZ_PATH, "/keryx-20260811-103000.db.gz.bak", "\"e1\"")
        assertIs<SyncConflictException>(assertIs<Result.Err>(r).exception)
        verify()
    }

    /** The lookup that tells a missing source from a changed one fails as itself. */
    @Test
    fun aFailedLookupAfterARefusedRenameKeepsItsOwnError() = runTest {
        val (s, _, verify) = storage(
            credentials,
            { respond("", HttpStatusCode.PreconditionFailed) },
            { respond("", HttpStatusCode.Unauthorized) },
        )
        assertIs<CloudAuthException>(assertIs<Result.Err>(s.rename(CLOUD_DB_GZ_PATH, "/keryx-20260811-103000.db.gz.bak", "\"e1\"")).exception)
        verify()
    }

    @Test
    fun missingOrNonAppPasswordCredentialsAreAuthErrorsWithoutARequest() = runTest {
        for (creds in listOf(null, OAuthTokens(accessToken = "tok"))) {
            val (s, history, _) = storage(creds)
            val r = s.metadata(CLOUD_DB_GZ_PATH)
            assertIs<Result.Err>(r)
            assertIs<CloudAuthException>(r.exception)
            assertTrue(history.isEmpty())
        }
    }

    @Test
    fun aNonHttpsServerIsAnAuthErrorWithoutARequest() = runTest {
        val (s, history, _) = storage(credentials.copy(serverUrl = "http://cloud.example.com"))
        val r = s.upload(CLOUD_DB_GZ_PATH, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
        assertTrue(history.isEmpty())
    }

    @Test
    fun cancellationPropagates() = runTest {
        val started = CompletableDeferred<Unit>()
        val never = CompletableDeferred<Unit>()
        val (s, _, _) = storage(credentials, {
            started.complete(Unit)
            never.await()
            respond("", HttpStatusCode.OK)
        })
        var result: Result<CloudFileMeta?>? = null
        val job = launch { result = s.metadata(CLOUD_DB_GZ_PATH) }
        runCurrent()
        started.await()
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertNull(result)
    }

    @Test
    fun uploadStreamsTheFile() = runTest {
        val (s, history, verify) = storage(credentials, { respond("", HttpStatusCode.NoContent, headersOf(HttpHeaders.ETag, "\"e\"")) })
        s.upload(CLOUD_DB_GZ_PATH, uploadSourceOf(byteArrayOf(1, 2)), expectedRev = "\"x\"")
        assertIs<OutgoingContent.WriteChannelContent>(history.single().body)
        verify()
    }

    private val folderHref = "/nc/remote.php/dav/files/alice%20smith/Keryx/"

    /** A transport file name exactly as Keryx writes it, so the listing treats it as a sync file. */
    private val syncFile = "ks-0123abcd-0000-4000-8000-0123456789ab-d-fedcba98-1111-4111-8111-ba9876543210-1-0-0123456789ab.db.gz"

    private fun listResponse(href: String, props: String, prefix: String = "d") = """
          <$prefix:response>
            <$prefix:href>$href</$prefix:href>
            <$prefix:propstat><$prefix:prop>$props</$prefix:prop><$prefix:status>HTTP/1.1 200 OK</$prefix:status></$prefix:propstat>
          </$prefix:response>
    """

    private fun fileProps(etag: String, size: Long, prefix: String = "d") =
        "<$prefix:getetag>&quot;$etag&quot;</$prefix:getetag><$prefix:getcontentlength>$size</$prefix:getcontentlength><$prefix:resourcetype/>"

    private fun listMultistatus(vararg responses: String, prefix: String = "d") =
        """<?xml version="1.0"?><$prefix:multistatus xmlns:$prefix="DAV:">${responses.joinToString("")}</$prefix:multistatus>"""

    @Test
    fun listPropfindsTheFolderAtDepthOneAndKeepsMatchingFiles() = runTest {
        for (prefix in listOf("d", "D")) {
            val body = listMultistatus(
                listResponse(
                    folderHref,
                    "<$prefix:getetag>&quot;folder&quot;</$prefix:getetag><$prefix:resourcetype><$prefix:collection/></$prefix:resourcetype>",
                    prefix,
                ),
                listResponse("${folderHref}ks-g1-d-a-1-aaaaaaaaaaaa.db.gz", fileProps("e1", 10, prefix), prefix),
                listResponse("${folderHref}keryx.db.gz", fileProps("e2", 20, prefix), prefix),
                listResponse(
                    "${folderHref}ks-sub/",
                    "<$prefix:getetag>&quot;sub&quot;</$prefix:getetag><$prefix:resourcetype><$prefix:collection/></$prefix:resourcetype>",
                    prefix,
                ),
                // A user's own file in /Keryx: ignored even without the properties a sync file has.
                listResponse("${folderHref}my%20notes.txt", "<$prefix:resourcetype/>", prefix),
                listResponse("${folderHref}ks-name%20with%20space", fileProps("e3", 0, prefix), prefix),
                prefix = prefix,
            )
            val (s, history, verify) = storage(credentials, { respond(body, multiStatus) })
            val r = s.list("ks-")
            assertIs<Result.Ok<List<CloudFileEntry>>>(r)
            assertEquals(
                listOf(
                    CloudFileEntry("ks-g1-d-a-1-aaaaaaaaaaaa.db.gz", "\"e1\"", 10),
                    CloudFileEntry("ks-name with space", "\"e3\"", 0),
                ),
                r.value,
                "prefix $prefix",
            )
            val request = history.single()
            assertEquals("PROPFIND", request.method.value)
            assertEquals("$base/Keryx/", request.url.toString())
            assertEquals("1", request.header("Depth"))
            verify()
        }
    }

    private fun datedFileProps(etag: String, lastModified: String?) =
        "<d:getetag>&quot;$etag&quot;</d:getetag><d:getcontentlength>1</d:getcontentlength>" +
            (lastModified?.let { "<d:getlastmodified>$it</d:getlastmodified>" } ?: "") + "<d:resourcetype/>"

    @Test
    fun listAsksForGetLastModifiedAndReportsEachFilesAgeByTheResponsesDate() = runTest {
        val body = listMultistatus(
            listResponse("${folderHref}ks-a", datedFileProps("e1", "Mon, 07 Dec 2026 09:00:00 GMT")),
            listResponse("${folderHref}ks-b", datedFileProps("e2", "Mon, 07 Dec 2026 09:30:00 GMT")),
        )
        val (s, history, verify) = storage(
            credentials,
            { respond(body, multiStatus, headersOf(HttpHeaders.Date, "Mon, 07 Dec 2026 10:00:00 GMT")) },
        )
        val r = s.list("")
        assertIs<Result.Ok<List<CloudFileEntry>>>(r)
        assertEquals(
            listOf(
                CloudFileEntry("ks-a", "\"e1\"", 1, 3_600_000L, 1_796_634_000_000L),
                CloudFileEntry("ks-b", "\"e2\"", 1, 1_800_000L, 1_796_635_800_000L),
            ),
            r.value,
        )
        val sent = (history.single().body as io.ktor.http.content.TextContent).text
        assertTrue("getlastmodified" in sent, "the PROPFIND body asks for the modification time: $sent")
        verify()
    }

    @Test
    fun listReportsAnUnknownAgeWithoutADateHeader() = runTest {
        val body = listMultistatus(listResponse("${folderHref}ks-a", datedFileProps("e1", "Mon, 07 Dec 2026 09:00:00 GMT")))
        val (s, _, verify) = storage(credentials, { respond(body, multiStatus) })
        val r = s.list("")
        assertIs<Result.Ok<List<CloudFileEntry>>>(r)
        assertNull(r.value.single().serverAgeMillis)
        assertEquals(1_796_634_000_000L, r.value.single().serverModifiedMillis, "the modification time does not need a Date header")
        verify()
    }

    @Test
    fun propfindListingReportsTheAgeFromTheResponseDate() {
        val body = listMultistatus(
            listResponse("${folderHref}ks-a", datedFileProps("e1", "Mon, 07 Dec 2026 09:00:00 GMT")),
            listResponse("${folderHref}ks-none", datedFileProps("e2", null)),
            listResponse("${folderHref}ks-bad", datedFileProps("e3", "not a date")),
        )
        val dated = propfindListing(body, "", folderHref, responseDate = "Mon, 07 Dec 2026 10:00:00 GMT")
        assertIs<Result.Ok<List<CloudFileEntry>>>(dated)
        assertEquals(listOf(3_600_000L, null, null), dated.value.map { it.serverAgeMillis })
        assertEquals(listOf(1_796_634_000_000L, null, null), dated.value.map { it.serverModifiedMillis }, "no or an unreadable getlastmodified")

        val undated = propfindListing(body, "", folderHref)
        assertIs<Result.Ok<List<CloudFileEntry>>>(undated)
        assertEquals(listOf(null, null, null), undated.value.map { it.serverAgeMillis }, "no Date")

        val unreadable = propfindListing(body, "", folderHref, responseDate = "garbage")
        assertIs<Result.Ok<List<CloudFileEntry>>>(unreadable)
        assertEquals(listOf(null, null, null), unreadable.value.map { it.serverAgeMillis }, "an unreadable Date")
    }

    @Test
    fun listOfAMissingFolderIsEmpty() = runTest {
        val (s, _, verify) = storage(credentials, { respond("", HttpStatusCode.NotFound) })
        val r = s.list("")
        assertIs<Result.Ok<List<CloudFileEntry>>>(r)
        assertEquals(emptyList(), r.value)
        verify()
    }

    @Test
    fun listMatchingFileWithoutAnEtagIsStorageError() = runTest {
        val body = listMultistatus(
            listResponse("$folderHref$syncFile", "<d:getcontentlength>1</d:getcontentlength><d:resourcetype/>"),
        )
        val (s, _, verify) = storage(credentials, { respond(body, multiStatus) })
        val r = s.list("ks-")
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        verify()
    }

    /** A `response` that carries a status of its own instead of properties (RFC 4918 §14.24). */
    private fun failedResponse(href: String, status: String) =
        "<d:response><d:href>$href</d:href><d:status>$status</d:status></d:response>"

    private suspend fun listing(body: String, prefix: String = "ks-"): Result<List<CloudFileEntry>> {
        val (s, _, verify) = storage(credentials, { respond(body, multiStatus) })
        val r = s.list(prefix)
        verify()
        return r
    }

    @Test
    fun listFailedStatusForTheFolderItselfIsStorageError() = runTest {
        // Without a status check this folder response would pass as a non-matching file "Keryx",
        // and the listing would come back empty.
        val alone = listing(listMultistatus(failedResponse(folderHref, "HTTP/1.1 403 Forbidden")))
        assertIs<Result.Err>(alone)
        assertIs<CloudStorageException>(alone.exception)

        val withMembers = listing(
            listMultistatus(
                failedResponse(folderHref, "HTTP/1.1 403 Forbidden"),
                listResponse("${folderHref}ks-a", fileProps("e1", 1)),
            ),
        )
        assertIs<Result.Err>(withMembers)
        assertIs<CloudStorageException>(withMembers.exception)
    }

    @Test
    fun listFolderNamedByAnAbsoluteUrlHrefIsRecognized() = runTest {
        val r = listing(listMultistatus(failedResponse("https://cloud.example.com$folderHref", "HTTP/1.1 500 Internal Server Error")))
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
    }

    @Test
    fun listUnreadableStatusForTheFolderIsStorageError() = runTest {
        val r = listing(listMultistatus(failedResponse(folderHref, "garbage")))
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
    }

    @Test
    fun listFailedStatusForAMatchingFileIsStorageError() = runTest {
        val r = listing(listMultistatus(failedResponse("$folderHref$syncFile", "HTTP/1.1 404 Not Found")))
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
    }

    @Test
    fun aUsersOwnFileStartingWithKsDoesNotFailTheListingButARealSyncFileDoes() = runTest {
        val usersOwn = listing(
            listMultistatus(
                listResponse(folderHref, "<d:resourcetype><d:collection/></d:resourcetype>"),
                failedResponse("${folderHref}ks-notes.txt", "HTTP/1.1 403 Forbidden"),
                listResponse("$folderHref$syncFile", fileProps("e1", 1)),
            ),
        )
        assertIs<Result.Ok<List<CloudFileEntry>>>(usersOwn)
        assertEquals(listOf(CloudFileEntry(syncFile, "\"e1\"", 1)), usersOwn.value)

        val syncFileForbidden = listing(listMultistatus(failedResponse("$folderHref$syncFile", "HTTP/1.1 403 Forbidden")))
        assertIs<Result.Err>(syncFileForbidden)
        assertIs<CloudStorageException>(syncFileForbidden.exception)
    }

    @Test
    fun listFailedStatusForANonMatchingFileIsIgnored() = runTest {
        val r = listing(
            listMultistatus(
                listResponse(folderHref, "<d:resourcetype><d:collection/></d:resourcetype>"),
                failedResponse("${folderHref}my%20notes.txt", "HTTP/1.1 403 Forbidden"),
                listResponse("${folderHref}ks-a", fileProps("e1", 1)),
            ),
        )
        assertIs<Result.Ok<List<CloudFileEntry>>>(r)
        assertEquals(listOf(CloudFileEntry("ks-a", "\"e1\"", 1)), r.value)
    }

    @Test
    fun aListingOfTheWholeFolderIgnoresTheUsersOwnUnreadableFiles() = runTest {
        // The user's files in /Keryx: one the account cannot read, one with no ETag, one with no size, and
        // one whose name only starts with "keryx". None of them may fail a sync's listing of the folder.
        val r = listing(
            listMultistatus(
                listResponse(folderHref, "<d:resourcetype><d:collection/></d:resourcetype>"),
                failedResponse("${folderHref}my%20notes.txt", "HTTP/1.1 403 Forbidden"),
                failedResponse("${folderHref}keryx-notes.txt", "HTTP/1.1 403 Forbidden"),
                listResponse("${folderHref}no-etag.txt", "<d:getcontentlength>1</d:getcontentlength><d:resourcetype/>"),
                listResponse("${folderHref}no-size.txt", "<d:getetag>&quot;e9&quot;</d:getetag><d:resourcetype/>"),
                listResponse("${folderHref}ks-a", fileProps("e1", 1)),
            ),
            prefix = "",
        )
        assertIs<Result.Ok<List<CloudFileEntry>>>(r)
        assertEquals(listOf(CloudFileEntry("ks-a", "\"e1\"", 1)), r.value)
    }

    @Test
    fun aListingOfTheWholeFolderStillFailsForAnUnreadableFileKeryxWrites() = runTest {
        for (name in listOf("keryx-sync.json", "keryx.db.gz", "keryx-archive-20260811-103000-0123abcd-0000-4000-8000-0123456789ab.db.gz.bak", "keryx-20260811-103000.db.gz.bak")) {
            val r = listing(listMultistatus(failedResponse("$folderHref$name", "HTTP/1.1 403 Forbidden")), prefix = "")
            assertIs<Result.Err>(r, name)
            assertIs<CloudStorageException>(r.exception, name)
        }
    }

    @Test
    fun listReadsPropertiesOnlyFromSuccessfulPropstats() = runTest {
        // The ETag sits only in a failed propstat, so the file has none.
        val response = """
          <d:response>
            <d:href>$folderHref$syncFile</d:href>
            <d:propstat><d:prop><d:getcontentlength>1</d:getcontentlength><d:resourcetype/></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
            <d:propstat><d:prop><d:getetag>&quot;stale&quot;</d:getetag></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
          </d:response>
        """
        val r = listing(listMultistatus(response))
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
    }

    @Test
    fun list401IsAuthError() = runTest {
        val (s, _, verify) = storage(credentials, { respond("", HttpStatusCode.Unauthorized) })
        val r = s.list("ks-")
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
        verify()
    }

    @Test
    fun listRedirectIsAStorageErrorAndIsNotFollowed() = runTest {
        val (s, history, verify) = storage(
            credentials,
            { respond("", HttpStatusCode.MovedPermanently, headersOf(HttpHeaders.Location, "https://elsewhere.example/")) },
        )
        val r = s.list("ks-")
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        assertEquals(1, history.size)
        verify()
    }

    @Test
    fun listOnANonHttpsServerIsAnAuthErrorWithoutARequest() = runTest {
        val (s, history, _) = storage(credentials.copy(serverUrl = "http://cloud.example.com"))
        val r = s.list("ks-")
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
        assertTrue(history.isEmpty())
    }

    @Test
    fun listCancellationPropagates() = runTest {
        val started = CompletableDeferred<Unit>()
        val never = CompletableDeferred<Unit>()
        val (s, _, _) = storage(credentials, {
            started.complete(Unit)
            never.await()
            respond("", multiStatus)
        })
        var result: Result<List<CloudFileEntry>>? = null
        val job = launch { result = s.list("ks-") }
        runCurrent()
        started.await()
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertNull(result)
    }

    @Test
    fun serverNowIsTheDateOfASmallListingAlsoWithoutAFolder() = runTest {
        val date = headersOf(HttpHeaders.Date, "Mon, 07 Dec 2026 10:00:00 GMT")
        val (s, history, verify) = storage(credentials, { respond("<d:multistatus xmlns:d=\"DAV:\"/>", HttpStatusCode.MultiStatus, date) })
        assertEquals(Result.Ok(1_796_637_600_000L), s.serverNow())
        assertEquals("PROPFIND", history.single().method.value)
        assertEquals("0", history.single().headers["Depth"])
        verify()

        val (absent, _, verifyAbsent) = storage(credentials, { respond("", HttpStatusCode.NotFound, date) })
        assertEquals(Result.Ok(1_796_637_600_000L), absent.serverNow())
        verifyAbsent()
    }

    @Test
    fun serverNowIsNullWithoutADateAndAFailureIsReported() = runTest {
        val (undated, _, verifyUndated) = storage(credentials, { respond("<d:multistatus xmlns:d=\"DAV:\"/>", HttpStatusCode.MultiStatus) })
        assertEquals(Result.Ok(null), undated.serverNow())
        verifyUndated()

        val (rejected, _, verifyRejected) = storage(credentials, { respond("", HttpStatusCode.Unauthorized) })
        val r = rejected.serverNow()
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
        verifyRejected()
    }
}
