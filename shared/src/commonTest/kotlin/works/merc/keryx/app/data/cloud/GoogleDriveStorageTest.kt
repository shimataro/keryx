package works.merc.keryx.app.data.cloud

import works.merc.keryx.app.core.CloudDownloadTooLargeException
import io.ktor.http.HttpMethod
import works.merc.keryx.app.core.CloudStorageFullException
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.content.OutgoingContent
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
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Every [GoogleDriveStorage] operation starts with a `findFile` lookup request, so
 * multi-request flows (e.g. [GoogleDriveStorage.download]) are mocked with a queue
 * of canned responses served in call order.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GoogleDriveStorageTest {

    private fun storage(
        token: String? = "tok",
        vararg responses: MockRequestHandler,
    ): Triple<GoogleDriveStorage, MutableList<HttpRequestData>, () -> Unit> {
        val history = mutableListOf<HttpRequestData>()
        val queue = ArrayDeque(responses.toList())
        val client = HttpClient(MockEngine { request ->
            history.add(request)
            queue.removeFirst().invoke(this, request)
        }) {
            expectSuccess = false
        }
        val verify = { assertTrue(queue.isEmpty(), "Unconsumed mock response handlers remain") }
        return Triple(GoogleDriveStorage(client, accessTokenProvider = { Result.Ok(token) }), history, verify)
    }

    private fun foundFile(id: String = "F1", version: String = "r1") =
        """{"files":[{"id":"$id","version":"$version"}]}"""

    private val notFound = """{"files":[]}"""

    @Test
    fun downloadReturnsBytesAndRev() = runTest {
        val bytes = byteArrayOf(1, 2, 3, 4)
        val (s, history, verify) = storage(
            "tok",
            { respond(foundFile(version = "r42"), HttpStatusCode.OK) },
            { respond(bytes, HttpStatusCode.OK) },
        )
        val dest = downloadDestPath()
        val r = s.download(CLOUD_DB_PATH, dest)
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals("F1:r42", r.value.rev)
        assertContentEquals(bytes, bytesAt(dest))
        assertEquals(2, history.size)
        assertEquals("GET", history[0].method.value)
        assertEquals("/drive/v3/files", history[0].url.encodedPath)
        assertEquals("GET", history[1].method.value)
        assertEquals("/drive/v3/files/F1", history[1].url.encodedPath)
        verify()
    }

    @Test
    fun downloadListedFetchesByTheListedIdWithoutALookup() = runTest {
        val bytes = byteArrayOf(5, 6, 7)
        val (s, history, verify) = storage("tok", { respond(bytes, HttpStatusCode.OK) })
        val dest = downloadDestPath()
        val r = s.downloadListed(CloudFileEntry("ks-file.db.gz", "F9:r7", bytes.size.toLong()), dest)
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals("F9:r7", r.value.rev)
        assertContentEquals(bytes, bytesAt(dest))
        assertEquals(1, history.size, "no files.list name lookup")
        assertEquals("/drive/v3/files/F9", history[0].url.encodedPath)
        assertEquals("media", history[0].url.parameters["alt"])
        verify()
    }

    @Test
    fun downloadListedFallsBackToTheNameLookupWhenTheListedIdIsGone() = runTest {
        val bytes = byteArrayOf(8, 9)
        val (s, history, verify) = storage(
            "tok",
            { respondError(HttpStatusCode.NotFound) },
            { respond(foundFile(id = "F2", version = "r1"), HttpStatusCode.OK) },
            { respond(bytes, HttpStatusCode.OK) },
        )
        val dest = downloadDestPath()
        val r = s.downloadListed(CloudFileEntry("ks-file.db.gz", "F9:r7", bytes.size.toLong()), dest)
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals("F2:r1", r.value.rev)
        assertContentEquals(bytes, bytesAt(dest))
        assertEquals(listOf("/drive/v3/files/F9", "/drive/v3/files", "/drive/v3/files/F2"), history.map { it.url.encodedPath })
        verify()
    }

    @Test
    fun downloadListedReportsTheCopyItsFallbackFoundEvenWhenItsContentsFail() = runTest {
        val server500: MockRequestHandler = { respondError(HttpStatusCode.InternalServerError) }
        val nameFindsF2: MockRequestHandler = { respond(foundFile(id = "F2", version = "r1"), HttpStatusCode.OK) }
        // The listed id is gone; the name finds F2, whose contents fail — the whole by-name attempt retried, then given up.
        val (s, history, verify) = storage(
            "tok",
            { respondError(HttpStatusCode.NotFound) },
            nameFindsF2, server500, nameFindsF2, server500, nameFindsF2, server500,
        )
        val found = mutableListOf<String>()
        val r = s.downloadListed(CloudFileEntry("ks-file.db.gz", "F9:r7", 1), downloadDestPath(), onFound = { found += it })
        assertIs<Result.Err>(r)
        assertEquals(CloudStorageException::class, r.exception::class, "the failure is returned as without onFound")
        assertEquals(setOf("F2:r1"), found.toSet(), "the copy the fallback reached is reported")
        assertEquals("/drive/v3/files/F9", history[0].url.encodedPath)
        verify()
    }

    @Test
    fun downloadListedByTheListedIdReportsNoOtherCopy() = runTest {
        val bytes = byteArrayOf(5, 6, 7)
        val (s, _, verify) = storage("tok", { respond(bytes, HttpStatusCode.OK) })
        val found = mutableListOf<String>()
        val r = s.downloadListed(CloudFileEntry("ks-file.db.gz", "F9:r7", bytes.size.toLong()), downloadDestPath(), onFound = { found += it })
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals(emptyList(), found)
        verify()
    }

    @Test
    fun downloadListedFallsBackToTheNameLookupWhenTheRevHoldsNoId() = runTest {
        val bytes = byteArrayOf(1)
        val (s, history, verify) = storage(
            "tok",
            { respond(foundFile(id = "F3", version = "r2"), HttpStatusCode.OK) },
            { respond(bytes, HttpStatusCode.OK) },
        )
        val dest = downloadDestPath()
        val r = s.downloadListed(CloudFileEntry("ks-file.db.gz", "", bytes.size.toLong()), dest)
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals("F3:r2", r.value.rev)
        assertEquals(listOf("/drive/v3/files", "/drive/v3/files/F3"), history.map { it.url.encodedPath })
        verify()
    }

    @Test
    fun downloadListedMapsAFailureOtherThanNotFound() = runTest {
        val server500: MockRequestHandler = { respondError(HttpStatusCode.InternalServerError) }
        val (s, history, verify) = storage("tok", server500, server500, server500)
        val r = s.downloadListed(CloudFileEntry("ks-file.db.gz", "F9:r7", 1), downloadDestPath())
        assertIs<Result.Err>(r)
        assertEquals(CloudStorageException::class, r.exception::class)
        assertEquals(List(3) { "/drive/v3/files/F9" }, history.map { it.url.encodedPath }, "retried by id, never by a name lookup")
        verify()
    }

    @Test
    fun metadataListedReadsTheFileByItsIdWithoutALookup() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { respond("""{"id":"F9","name":"keryx-sync.json","version":"r8","trashed":false}""", HttpStatusCode.OK) },
        )
        val r = s.metadataListed(CloudFileEntry("keryx-sync.json", "F9:r7", 0))
        assertIs<Result.Ok<CloudFileMeta?>>(r)
        assertEquals("F9:r8", r.value?.rev, "the file's current version, not the one passed in")
        assertEquals(1, history.size, "no files.list name lookup")
        assertEquals("/drive/v3/files/F9", history[0].url.encodedPath)
        assertNull(history[0].url.parameters["alt"], "metadata only, never the contents")
        verify()
    }

    @Test
    fun metadataListedIsNullWhenTheIdIsGone() = runTest {
        val (s, history, verify) = storage("tok", { respondError(HttpStatusCode.NotFound) })
        val r = s.metadataListed(CloudFileEntry("keryx-sync.json", "F9:r7", 0))
        assertIs<Result.Ok<CloudFileMeta?>>(r)
        assertNull(r.value)
        assertEquals(listOf("/drive/v3/files/F9"), history.map { it.url.encodedPath }, "no fallback to the name lookup")
        verify()
    }

    @Test
    fun metadataListedIsNullForATrashedFile() = runTest {
        val (s, _, verify) = storage(
            "tok",
            { respond("""{"id":"F9","name":"keryx-sync.json","version":"r8","trashed":true}""", HttpStatusCode.OK) },
        )
        val r = s.metadataListed(CloudFileEntry("keryx-sync.json", "F9:r7", 0))
        assertIs<Result.Ok<CloudFileMeta?>>(r)
        assertNull(r.value)
        verify()
    }

    @Test
    fun metadataListedIsNullWhenTheIdNoLongerCarriesTheName() = runTest {
        val (s, _, verify) = storage(
            "tok",
            { respond("""{"id":"F9","name":"keryx-archive.db.gz.bak","version":"r8","trashed":false}""", HttpStatusCode.OK) },
        )
        val r = s.metadataListed(CloudFileEntry("keryx-sync.json", "F9:r7", 0))
        assertIs<Result.Ok<CloudFileMeta?>>(r)
        assertNull(r.value)
        verify()
    }

    @Test
    fun metadataListedFallsBackToTheNameLookupWhenTheRevHoldsNoId() = runTest {
        val (s, history, verify) = storage("tok", { respond(foundFile(id = "F3", version = "r2"), HttpStatusCode.OK) })
        val r = s.metadataListed(CloudFileEntry("keryx-sync.json", "", 0))
        assertIs<Result.Ok<CloudFileMeta?>>(r)
        assertEquals("F3:r2", r.value?.rev)
        assertEquals(listOf("/drive/v3/files"), history.map { it.url.encodedPath })
        assertEquals("name = 'keryx-sync.json' and trashed = false", history[0].url.parameters["q"])
        verify()
    }

    @Test
    fun metadataListedMapsAFailureOtherThanNotFound() = runTest {
        val (s, _, verify) = storage("tok", { respondError(HttpStatusCode.Unauthorized) })
        val r = s.metadataListed(CloudFileEntry("keryx-sync.json", "F9:r7", 0))
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
        verify()
    }

    private fun driveError(reason: String) =
        """{"error":{"errors":[{"domain":"usageLimits","reason":"$reason","message":"m"}],"code":403,"message":"m"}}"""

    @Test
    fun aDriveRateLimit403IsBackedOffFromAndRetriedNotReportedAsAuth() = runTest {
        val bytes = byteArrayOf(2)
        val (s, history, verify) = storage(
            "tok",
            { respond(driveError("userRateLimitExceeded"), HttpStatusCode.Forbidden) },
            { respond(bytes, HttpStatusCode.OK) },
        )
        val start = testScheduler.currentTime
        val r = s.downloadListed(CloudFileEntry("ks-file.db.gz", "F9:r7", 1), downloadDestPath())
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals(2, history.size)
        assertTrue(testScheduler.currentTime - start >= 1_000L, "backed off before retrying")
        verify()
    }

    @Test
    fun aFullDriveIsAFullStorageNotAnAuthFailure() = runTest {
        val (s, history, verify) = storage("tok", { respond(driveError("storageQuotaExceeded"), HttpStatusCode.Forbidden) })
        val r = s.downloadListed(CloudFileEntry("ks-file.db.gz", "F9:r7", 1), downloadDestPath())
        assertIs<Result.Err>(r)
        assertIs<CloudStorageFullException>(r.exception)
        assertEquals(1, history.size, "not retried")
        verify()
    }

    @Test
    fun authenticateBacksOffFromARateLimit403InsteadOfReportingAnAuthFailure() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { respond(driveError("userRateLimitExceeded"), HttpStatusCode.Forbidden) },
            { respond(notFound, HttpStatusCode.OK) },
        )
        assertIs<Result.Ok<Unit>>(s.authenticate())
        assertEquals(2, history.size)
        verify()
    }

    @Test
    fun aDeleteThatIsRateLimitedIsRunAgainFromItsLookup() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { respond(foundFile(), HttpStatusCode.OK) },
            { respond(driveError("rateLimitExceeded"), HttpStatusCode.Forbidden) },
            { respond(foundFile(), HttpStatusCode.OK) },
            { respond("", HttpStatusCode.NoContent) },
        )
        assertIs<Result.Ok<Unit>>(s.delete(CLOUD_DB_PATH))
        assertEquals(listOf("GET", "DELETE", "GET", "DELETE"), history.map { it.method.value })
        verify()
    }

    @Test
    fun aRenameRefusedForAnyOtherReasonIsStillAnAuthFailure() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { respond(fileNamed(cloudFileName(CLOUD_DB_PATH)), HttpStatusCode.OK) },
            { respond(driveError("insufficientPermissions"), HttpStatusCode.Forbidden) },
        )
        val r = s.rename(CLOUD_DB_PATH, "/keryx-20260811-103000.db.bak", rev = "F1:r1")
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
        assertEquals(2, history.size, "not retried")
        verify()
    }

    @Test
    fun aListedDownloadIsRetriedAfterATransient503() = runTest {
        val bytes = byteArrayOf(7)
        val (s, history, verify) = storage(
            "tok",
            { respondError(HttpStatusCode.ServiceUnavailable) },
            { respond(bytes, HttpStatusCode.OK) },
        )
        val r = s.downloadListed(CloudFileEntry("ks-file.db.gz", "F9:r7", 1), downloadDestPath())
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals(2, history.size)
        verify()
    }

    @Test
    fun aDrive403ForAnyOtherReasonIsStillAnAuthFailure() = runTest {
        val (s, history, verify) = storage("tok", { respond(driveError("insufficientPermissions"), HttpStatusCode.Forbidden) })
        val r = s.downloadListed(CloudFileEntry("ks-file.db.gz", "F9:r7", 1), downloadDestPath())
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
        assertEquals(1, history.size, "not retried")
        verify()
    }

    @Test
    fun downloadFileNotFoundIsCloudStorageError() = runTest {
        val (s, history, verify) = storage("tok", { respond(notFound, HttpStatusCode.OK) })
        val dest = downloadDestPath()
        val r = s.download(CLOUD_DB_PATH, dest)
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        assertEquals(1, history.size)
        assertEquals("GET", history[0].method.value)
        assertEquals("/drive/v3/files", history[0].url.encodedPath)
        verify()
    }

    @Test
    fun deleteRemovesExistingFile() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { respond(foundFile(), HttpStatusCode.OK) },
            { respond("", HttpStatusCode.NoContent) },
        )
        assertIs<Result.Ok<Unit>>(s.delete(CLOUD_DB_PATH))
        assertEquals(2, history.size)
        assertEquals("GET", history[0].method.value)
        assertEquals("/drive/v3/files", history[0].url.encodedPath)
        assertEquals("DELETE", history[1].method.value)
        assertEquals("/drive/v3/files/F1", history[1].url.encodedPath)
        verify()
    }

    @Test
    fun deleteReturning404AfterListIsSuccess() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { respond(foundFile(), HttpStatusCode.OK) },
            { respondError(HttpStatusCode.NotFound) },
        )
        assertIs<Result.Ok<Unit>>(s.delete(CLOUD_DB_PATH))
        assertEquals(2, history.size)
        assertEquals("GET", history[0].method.value)
        assertEquals("/drive/v3/files", history[0].url.encodedPath)
        assertEquals("DELETE", history[1].method.value)
        assertEquals("/drive/v3/files/F1", history[1].url.encodedPath)
        verify()
    }

    @Test
    fun deleteMissingFileIsSuccessWithNoSecondRequest() = runTest {
        val (s, history, verify) = storage("tok", { respond(notFound, HttpStatusCode.OK) })
        assertIs<Result.Ok<Unit>>(s.delete(CLOUD_DB_PATH))
        assertEquals(1, history.size)
        assertEquals("GET", history[0].method.value)
        assertEquals("/drive/v3/files", history[0].url.encodedPath)
        verify()
    }

    @Test
    fun deleteRemovesAllMatchingFiles() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { respond("""{"files":[{"id":"F1","version":"r1"},{"id":"F2","version":"r2"}]}""", HttpStatusCode.OK) },
            { respond("", HttpStatusCode.NoContent) },
            { respond("", HttpStatusCode.NoContent) },
        )
        assertIs<Result.Ok<Unit>>(s.delete(CLOUD_DB_PATH))
        assertEquals(3, history.size)
        assertEquals("GET", history[0].method.value)
        assertEquals("/drive/v3/files", history[0].url.encodedPath)
        assertEquals("DELETE", history[1].method.value)
        assertEquals("/drive/v3/files/F1", history[1].url.encodedPath)
        assertEquals("DELETE", history[2].method.value)
        assertEquals("/drive/v3/files/F2", history[2].url.encodedPath)
        verify()
    }

    @Test
    fun deleteOneOfManyReturning404IsSuccess() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { respond("""{"files":[{"id":"F1","version":"r1"},{"id":"F2","version":"r2"}]}""", HttpStatusCode.OK) },
            { respondError(HttpStatusCode.NotFound) },
            { respond("", HttpStatusCode.NoContent) },
        )
        assertIs<Result.Ok<Unit>>(s.delete(CLOUD_DB_PATH))
        assertEquals(3, history.size)
        assertEquals("GET", history[0].method.value)
        assertEquals("/drive/v3/files", history[0].url.encodedPath)
        assertEquals("DELETE", history[1].method.value)
        assertEquals("/drive/v3/files/F1", history[1].url.encodedPath)
        assertEquals("DELETE", history[2].method.value)
        assertEquals("/drive/v3/files/F2", history[2].url.encodedPath)
        verify()
    }

    @Test
    fun uploadCreatesNewFileWhenNoneExists() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { respond(notFound, HttpStatusCode.OK) },
            { respond("""{"id":"F1","version":"r1"}""", HttpStatusCode.OK) },
        )
        val r = s.upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Ok<Unit>>(r)
        assertEquals(2, history.size)
        assertEquals("GET", history[0].method.value)
        assertEquals("/drive/v3/files", history[0].url.encodedPath)
        assertEquals("POST", history[1].method.value)
        assertEquals("/upload/drive/v3/files", history[1].url.encodedPath)
        verify()
    }

    @Test
    fun uploadUpdatesExistingFileWhenRevMatches() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { respond(foundFile(version = "r1"), HttpStatusCode.OK) },
            { respond(fileById(), HttpStatusCode.OK) },
            { respond("""{"id":"F1","version":"r2"}""", HttpStatusCode.OK) },
        )
        val r = s.upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)), expectedRev = "F1:r1")
        assertIs<Result.Ok<Unit>>(r)
        assertEquals(
            listOf("GET /drive/v3/files", "GET /drive/v3/files/F1", "PATCH /upload/drive/v3/files/F1"),
            history.map { "${it.method.value} ${it.url.encodedPath}" },
        )
        verify()
    }

    @Test
    fun uploadConflictWhenRevMismatch() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { respond(foundFile(version = "r1"), HttpStatusCode.OK) }, // the listing lags behind the other device's write
            { respond(fileById(version = "r2"), HttpStatusCode.OK) },
        )
        val r = s.upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)), expectedRev = "F1:r1")
        assertIs<Result.Err>(r)
        assertIs<SyncConflictException>(r.exception)
        assertEquals(listOf("GET /drive/v3/files", "GET /drive/v3/files/F1"), history.map { "${it.method.value} ${it.url.encodedPath}" })
        verify()
    }

    // ---- A revision-checked upload the name query misses ----

    private fun fileById(name: String = "keryx.db", version: String = "r1", trashed: Boolean = false) =
        """{"id":"F1","name":"$name","version":"$version","trashed":$trashed}"""

    @Test
    fun uploadMissedByTheNameQueryUpdatesTheExpectedFileByItsId() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { respond(notFound, HttpStatusCode.OK) },
            { respond(fileById(), HttpStatusCode.OK) },
            { respond("""{"id":"F1","version":"r2"}""", HttpStatusCode.OK) },
        )
        val r = s.upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)), expectedRev = "F1:r1")
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals("F1:r2", r.value.rev)
        assertEquals(
            listOf("GET /drive/v3/files", "GET /drive/v3/files/F1", "PATCH /upload/drive/v3/files/F1"),
            history.map { "${it.method.value} ${it.url.encodedPath}" },
            "updated by id, never created",
        )
        verify()
    }

    /** The name query misses the file, and the file the expected rev names is not the one expected: a conflict, no write. */
    private fun assertConflictWithoutWriteAfterTheIdRead(byId: MockRequestHandler) = runTest {
        val (s, history, verify) = storage("tok", { respond(notFound, HttpStatusCode.OK) }, byId)
        val r = s.upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)), expectedRev = "F1:r1")
        assertIs<Result.Err>(r)
        assertIs<SyncConflictException>(r.exception)
        assertEquals(listOf("GET /drive/v3/files", "GET /drive/v3/files/F1"), history.map { "${it.method.value} ${it.url.encodedPath}" })
        verify()
    }

    @Test
    fun uploadMissedByTheNameQueryConflictsWhenTheFileHasAnotherVersion() =
        assertConflictWithoutWriteAfterTheIdRead { respond(fileById(version = "r2"), HttpStatusCode.OK) }

    @Test
    fun uploadMissedByTheNameQueryConflictsWhenTheFileIsGone() =
        assertConflictWithoutWriteAfterTheIdRead { respondError(HttpStatusCode.NotFound) }

    @Test
    fun uploadMissedByTheNameQueryConflictsWhenTheFileCarriesAnotherName() =
        assertConflictWithoutWriteAfterTheIdRead { respond(fileById(name = "keryx-archive.db.gz.bak"), HttpStatusCode.OK) }

    @Test
    fun uploadMissedByTheNameQueryConflictsWhenTheFileIsTrashed() =
        assertConflictWithoutWriteAfterTheIdRead { respond(fileById(trashed = true), HttpStatusCode.OK) }

    @Test
    fun uploadMissedByTheNameQueryConflictsWithoutARequestWhenTheExpectedRevHoldsNoId() = runTest {
        val (s, history, verify) = storage("tok", { respond(notFound, HttpStatusCode.OK) })
        val r = s.upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)), expectedRev = "1")
        assertIs<Result.Err>(r)
        assertIs<SyncConflictException>(r.exception)
        assertEquals(listOf("GET /drive/v3/files"), history.map { "${it.method.value} ${it.url.encodedPath}" })
        verify()
    }

    @Test
    fun uploadMissedByTheNameQueryFailsWithTheIdReadsError() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { respond(notFound, HttpStatusCode.OK) },
            { respondError(HttpStatusCode.Unauthorized) },
        )
        val r = s.upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)), expectedRev = "F1:r1")
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
        assertEquals(2, history.size, "no write")
        verify()
    }

    @Test
    fun uploadWithNullExpectedRevOverwritesRegardlessOfExisting() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { respond(foundFile(version = "r-whatever"), HttpStatusCode.OK) },
            { respond("""{"id":"F1","version":"r-new"}""", HttpStatusCode.OK) },
        )
        val r = s.upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)), expectedRev = null)
        assertIs<Result.Ok<Unit>>(r)
        assertEquals(2, history.size)
        assertEquals("GET", history[0].method.value)
        assertEquals("/drive/v3/files", history[0].url.encodedPath)
        assertEquals("PATCH", history[1].method.value)
        assertEquals("/upload/drive/v3/files/F1", history[1].url.encodedPath)
        verify()
    }

    @Test
    fun metadataReturnsVersionOrNullWhenAbsent() = runTest {
        val (yes, yesHistory, yesVerify) = storage("tok", { respond(foundFile(), HttpStatusCode.OK) })
        // The rev, not merely its presence: LegacyCloudFile compares it against
        // sync_state.ks_legacy_stub_rev to tell whether the pre-delta file changed.
        val meta = assertNotNull((yes.metadata(CLOUD_DB_PATH) as Result.Ok<CloudFileMeta?>).value)
        assertEquals("F1:r1", meta.rev)
        assertEquals(1, yesHistory.size)
        assertEquals("GET", yesHistory[0].method.value)
        assertEquals("/drive/v3/files", yesHistory[0].url.encodedPath)
        yesVerify()

        val (no, noHistory, noVerify) = storage("tok", { respond(notFound, HttpStatusCode.OK) })
        assertNull((no.metadata(CLOUD_DB_PATH) as Result.Ok<CloudFileMeta?>).value)
        assertEquals(1, noHistory.size)
        assertEquals("GET", noHistory[0].method.value)
        assertEquals("/drive/v3/files", noHistory[0].url.encodedPath)
        noVerify()
    }

    @Test
    fun createNewFileSucceeds() = runTest {
        // A solitary post-create listing is re-checked once more before being trusted, so a
        // successful create sees the "no duplicates" listing twice.
        val (s, history, verify) = storage(
            "tok",
            { respond(notFound, HttpStatusCode.OK) },
            { respond("""{"id":"F1","version":"r1"}""", HttpStatusCode.OK) },
            { respond("""{"files":[{"id":"F1","version":"r1"}]}""", HttpStatusCode.OK) },
            { respond("""{"files":[{"id":"F1","version":"r1"}]}""", HttpStatusCode.OK) },
        )
        val r = s.create(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Ok<Unit>>(r)
        assertEquals(4, history.size)
        assertEquals("GET", history[0].method.value)
        assertEquals("/drive/v3/files", history[0].url.encodedPath)
        assertEquals("POST", history[1].method.value)
        assertEquals("/upload/drive/v3/files", history[1].url.encodedPath)
        assertEquals("GET", history[2].method.value)
        assertEquals("/drive/v3/files", history[2].url.encodedPath)
        assertEquals("GET", history[3].method.value)
        assertEquals("/drive/v3/files", history[3].url.encodedPath)
        verify()
    }

    @Test
    fun createReturnsTheVersionFromItsOwnWriteNotALaterListing() = runTest {
        // The race-resolving listings run up to RACE_RECHECK_DELAY_MS after our create, so a racing
        // device's upload() can bump our file's version in between. Reporting that bumped version
        // would tell SyncRepository we had already merged a revision we never downloaded, and the
        // next sync would skip fetching it.
        val (s, _, verify) = storage(
            "tok",
            { respond(notFound, HttpStatusCode.OK) },
            { respond("""{"id":"F1","version":"r-created"}""", HttpStatusCode.OK) },
            { respond("""{"files":[{"id":"F1","version":"r-bumped"}]}""", HttpStatusCode.OK) },
            { respond("""{"files":[{"id":"F1","version":"r-bumped"}]}""", HttpStatusCode.OK) },
        )
        val r = s.create(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Ok<CloudFileMeta>>(r)
        assertEquals("F1:r-created", r.value.rev)
        verify()
    }

    @Test
    fun createRecheckConfirmsSoleWinner() = runTest {
        // Same shape as createNewFileSucceeds, but asserting explicitly that exactly one recheck
        // happens (no third listing) once the recheck also comes back solitary.
        val (s, history, verify) = storage(
            "tok",
            { respond(notFound, HttpStatusCode.OK) },
            { respond("""{"id":"F1","version":"r1"}""", HttpStatusCode.OK) },
            { respond("""{"files":[{"id":"F1","version":"r1"}]}""", HttpStatusCode.OK) },
            { respond("""{"files":[{"id":"F1","version":"r1"}]}""", HttpStatusCode.OK) },
        )
        val r = s.create(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Ok<Unit>>(r)
        // 1 findFile (create-only check) + 1 create + exactly 2 post-create listings.
        assertEquals(4, history.size)
        verify()
    }

    @Test
    fun createRecheckDetectsLateArrivingDuplicate() = runTest {
        // The first post-create listing is solitary (Drive's index hasn't caught up with a
        // concurrently racing device yet); the recheck reveals a lower-id duplicate, so this
        // device must recognize it lost the race and clean up its own file.
        val (s, history, verify) = storage(
            "tok",
            { respond(notFound, HttpStatusCode.OK) },
            { respond("""{"id":"F2","version":"r2"}""", HttpStatusCode.OK) },
            { respond("""{"files":[{"id":"F2","version":"r2"}]}""", HttpStatusCode.OK) },
            { respond("""{"files":[{"id":"F1","version":"r1"},{"id":"F2","version":"r2"}]}""", HttpStatusCode.OK) },
            { respond("", HttpStatusCode.NoContent) },
        )
        val r = s.create(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Err>(r)
        assertIs<SyncConflictException>(r.exception)
        assertEquals(5, history.size)
        assertEquals("DELETE", history[4].method.value)
        assertEquals("/drive/v3/files/F2", history[4].url.encodedPath)
        verify()
    }

    @Test
    fun createReturnsConflictWhenAlreadyExists() = runTest {
        val (s, history, verify) = storage("tok", { respond(foundFile(), HttpStatusCode.OK) })
        val r = s.create(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Err>(r)
        assertIs<SyncConflictException>(r.exception)
        assertEquals(1, history.size)
        assertEquals("GET", history[0].method.value)
        assertEquals("/drive/v3/files", history[0].url.encodedPath)
        verify()
    }

    @Test
    fun createReconcilesRacingDuplicates() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { respond(notFound, HttpStatusCode.OK) },
            { respond("""{"id":"F1","version":"r1"}""", HttpStatusCode.OK) },
            { respond("""{"files":[{"id":"F1","version":"r1"},{"id":"F2","version":"r2"}]}""", HttpStatusCode.OK) },
            { respond("", HttpStatusCode.NoContent) },
        )
        val r = s.create(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Ok<Unit>>(r)
        assertEquals(4, history.size)
        assertEquals("GET", history[0].method.value)
        assertEquals("/drive/v3/files", history[0].url.encodedPath)
        assertEquals("POST", history[1].method.value)
        assertEquals("/upload/drive/v3/files", history[1].url.encodedPath)
        assertEquals("GET", history[2].method.value)
        assertEquals("/drive/v3/files", history[2].url.encodedPath)
        assertEquals("DELETE", history[3].method.value)
        assertEquals("/drive/v3/files/F2", history[3].url.encodedPath)
        verify()
    }

    @Test
    fun createReturnsConflictWhenNotTheDeterministicWinner() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { respond(notFound, HttpStatusCode.OK) },
            { respond("""{"id":"F2","version":"r2"}""", HttpStatusCode.OK) },
            { respond("""{"files":[{"id":"F1","version":"r1"},{"id":"F2","version":"r2"}]}""", HttpStatusCode.OK) },
            { respond("", HttpStatusCode.NoContent) },
        )
        val r = s.create(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Err>(r)
        assertIs<SyncConflictException>(r.exception)
        // The loser deletes its own just-created file (F2) so it does not linger as an orphan,
        // then reports the conflict.
        assertEquals(4, history.size)
        assertEquals("GET", history[0].method.value)
        assertEquals("/drive/v3/files", history[0].url.encodedPath)
        assertEquals("POST", history[1].method.value)
        assertEquals("/upload/drive/v3/files", history[1].url.encodedPath)
        assertEquals("GET", history[2].method.value)
        assertEquals("/drive/v3/files", history[2].url.encodedPath)
        assertEquals("DELETE", history[3].method.value)
        assertEquals("/drive/v3/files/F2", history[3].url.encodedPath)
        verify()
    }

    @Test
    fun createLoserStillReportsConflictWhenOwnCleanupFails() = runTest {
        // Even if deleting our own orphan fails, the conflict signal must survive so the sync flow
        // reconverges (a failed best-effort cleanup must not mask the race outcome).
        val (s, history, verify) = storage(
            "tok",
            { respond(notFound, HttpStatusCode.OK) },
            { respond("""{"id":"F2","version":"r2"}""", HttpStatusCode.OK) },
            { respond("""{"files":[{"id":"F1","version":"r1"},{"id":"F2","version":"r2"}]}""", HttpStatusCode.OK) },
            { respondError(HttpStatusCode.InternalServerError) },
        )
        val r = s.create(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Err>(r)
        assertIs<SyncConflictException>(r.exception)
        assertEquals(4, history.size)
        assertEquals("DELETE", history[3].method.value)
        assertEquals("/drive/v3/files/F2", history[3].url.encodedPath)
        verify()
    }

    @Test
    fun createPropagatesPostCreateListError() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { respond(notFound, HttpStatusCode.OK) },
            { respond("""{"id":"F1","version":"r1"}""", HttpStatusCode.OK) },
            { respondError(HttpStatusCode.InternalServerError) },
        )
        val r = s.create(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        assertEquals(3, history.size)
        assertEquals("GET", history[0].method.value)
        assertEquals("/drive/v3/files", history[0].url.encodedPath)
        assertEquals("POST", history[1].method.value)
        assertEquals("/upload/drive/v3/files", history[1].url.encodedPath)
        assertEquals("GET", history[2].method.value)
        assertEquals("/drive/v3/files", history[2].url.encodedPath)
        verify()
    }

    @Test
    fun createPropagatesPostCreateDeleteError() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { respond(notFound, HttpStatusCode.OK) },
            { respond("""{"id":"F1","version":"r1"}""", HttpStatusCode.OK) },
            { respond("""{"files":[{"id":"F1","version":"r1"},{"id":"F2","version":"r2"}]}""", HttpStatusCode.OK) },
            { respondError(HttpStatusCode.InternalServerError) },
        )
        val r = s.create(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        assertEquals(4, history.size)
        assertEquals("GET", history[0].method.value)
        assertEquals("/drive/v3/files", history[0].url.encodedPath)
        assertEquals("POST", history[1].method.value)
        assertEquals("/upload/drive/v3/files", history[1].url.encodedPath)
        assertEquals("GET", history[2].method.value)
        assertEquals("/drive/v3/files", history[2].url.encodedPath)
        assertEquals("DELETE", history[3].method.value)
        assertEquals("/drive/v3/files/F2", history[3].url.encodedPath)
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
    fun findFileUnauthorizedMapsToAuthError() = runTest {
        val (s, history, verify) = storage("tok", { respondError(HttpStatusCode.Unauthorized) })
        val dest = downloadDestPath()
        val r = s.download(CLOUD_DB_PATH, dest)
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
        assertEquals(1, history.size)
        assertEquals("GET", history[0].method.value)
        assertEquals("/drive/v3/files", history[0].url.encodedPath)
        verify()
    }

    @Test
    fun findFileMissingFilesArrayIsCloudStorageError() = runTest {
        val (s, history, verify) = storage("tok", { respond("{}", HttpStatusCode.OK) })
        val r = s.metadata(CLOUD_DB_PATH)
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        assertEquals("Missing files array in response", r.exception.message)
        assertEquals(1, history.size)
        assertEquals("GET", history[0].method.value)
        assertEquals("/drive/v3/files", history[0].url.encodedPath)
        verify()
    }

    @Test
    fun findFileMissingIdIsCloudStorageError() = runTest {
        val (s, history, verify) = storage("tok", { respond("""{"files":[{"version":"r1"}]}""", HttpStatusCode.OK) })
        val r = s.metadata(CLOUD_DB_PATH)
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        assertEquals("File metadata missing id", r.exception.message)
        assertEquals(1, history.size)
        assertEquals("GET", history[0].method.value)
        assertEquals("/drive/v3/files", history[0].url.encodedPath)
        verify()
    }

    @Test
    fun findFileMissingVersionIsCloudStorageError() = runTest {
        val (s, history, verify) = storage("tok", { respond("""{"files":[{"id":"F1"}]}""", HttpStatusCode.OK) })
        val r = s.metadata(CLOUD_DB_PATH)
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        assertEquals("File metadata missing version", r.exception.message)
        assertEquals(1, history.size)
        assertEquals("GET", history[0].method.value)
        assertEquals("/drive/v3/files", history[0].url.encodedPath)
        verify()
    }

    @Test
    fun downloadContentFetchServerErrorMapsToCloudStorageError() = runTest {
        // The whole download (lookup, then contents) is run again after a 5xx: three attempts.
        val attempt = arrayOf<MockRequestHandler>(
            { respond(foundFile(), HttpStatusCode.OK) },
            { respondError(HttpStatusCode.InternalServerError) },
        )
        val (s, history, verify) = storage("tok", *attempt, *attempt, *attempt)
        val dest = downloadDestPath()
        val r = s.download(CLOUD_DB_PATH, dest)
        assertIs<Result.Err>(r)
        assertEquals(CloudStorageException::class, r.exception::class)
        assertEquals(
            List(3) { listOf("/drive/v3/files", "/drive/v3/files/F1") }.flatten(),
            history.map { it.url.encodedPath },
        )
        assertTrue(history.all { it.method.value == "GET" })
        verify()
    }

    @Test
    fun uploadServerErrorOnCreateMapsToCloudStorageError() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { respond(notFound, HttpStatusCode.OK) },
            { respondError(HttpStatusCode.InternalServerError) },
        )
        val r = s.upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        assertEquals(2, history.size)
        assertEquals("GET", history[0].method.value)
        assertEquals("/drive/v3/files", history[0].url.encodedPath)
        assertEquals("POST", history[1].method.value)
        assertEquals("/upload/drive/v3/files", history[1].url.encodedPath)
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
                respond(foundFile(version = "r42"), HttpStatusCode.OK)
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
    fun downloadNetworkExceptionIsCaughtAsCloudStorageError() = runTest {
        // A read is tried again after a dropped connection: the first attempt and two retries.
        val (s, history, verify) = storage("tok", { throw IOException("boom") }, { throw IOException("boom") }, { throw IOException("boom") })
        val dest = downloadDestPath()
        val r = s.download(CLOUD_DB_PATH, dest)
        assertIs<Result.Err>(r)
        assertEquals(CloudStorageException::class, r.exception::class)
        assertEquals(3, history.size)
        assertTrue(history.all { it.method.value == "GET" && it.url.encodedPath == "/drive/v3/files" })
        verify()
    }

    @Test
    fun uploadNetworkExceptionIsCaughtAsCloudStorageError() = runTest {
        val (s, history, verify) = storage("tok", { throw IOException("boom") })
        val r = s.upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        assertEquals(1, history.size)
        assertEquals("GET", history[0].method.value)
        assertEquals("/drive/v3/files", history[0].url.encodedPath)
        verify()
    }

    @Test
    fun metadataNetworkExceptionIsCaughtAsCloudStorageError() = runTest {
        val (s, history, verify) = storage("tok", { throw IOException("boom") }, { throw IOException("boom") }, { throw IOException("boom") })
        val r = s.metadata(CLOUD_DB_PATH)
        assertIs<Result.Err>(r)
        assertEquals(CloudStorageException::class, r.exception::class)
        assertEquals(3, history.size)
        assertTrue(history.all { it.method.value == "GET" && it.url.encodedPath == "/drive/v3/files" })
        verify()
    }

    /** With several files of a name, the caller must learn which one the download met. */
    @Test
    fun aDownloadTooLargeTellsTheRevisionOfTheFileItMet() = runTest {
        val client = HttpClient(
            MockEngine { if (it.url.parameters["alt"] == "media") respond(ByteArray(10), HttpStatusCode.OK) else respond(foundFile(id = "F2", version = "7"), HttpStatusCode.OK) },
        ) { expectSuccess = false }
        val s = GoogleDriveStorage(client, accessTokenProvider = { Result.Ok("tok") }, maxDownloadBytes = 5)
        val r = s.download(CLOUD_DB_PATH, downloadDestPath())
        assertEquals("F2:7", assertIs<CloudDownloadTooLargeException>(assertIs<Result.Err>(r).exception).rev)
    }

    private fun fileNamed(name: String, version: String = "r1") =
        """{"id":"F1","name":"$name","version":"$version"}"""

    @Test
    fun renamePatchesTheMetadataOfTheFileReadByItsId() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { respond(fileNamed(cloudFileName(CLOUD_DB_PATH)), HttpStatusCode.OK) },
            { respond("""{"id":"F1","version":"r2"}""", HttpStatusCode.OK) },
        )
        assertIs<Result.Ok<Unit>>(s.rename(CLOUD_DB_PATH, "/keryx-20260811-103000.db.bak", rev = "F1:r1"))
        // The metadata endpoint ($apiBase), not the upload endpoint ($uploadBase) that updateFile() uses to replace content.
        assertEquals(listOf("GET /drive/v3/files/F1", "PATCH /drive/v3/files/F1"), history.map { "${it.method.value} ${it.url.encodedPath}" })
        val body = (history[1].body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
        assertEquals("""{"name":"keryx-20260811-103000.db.bak"}""", body)
        verify()
    }

    /** Gone, or archived by another device: nothing is left to rename, and an archive keeps its name. */
    @Test
    fun renameOfAFileGoneOrArchivedByNowSucceedsWithoutAPatch() = runTest {
        val answers = listOf<MockRequestHandler>(
            { respondError(HttpStatusCode.NotFound) },
            { respond(fileNamed("keryx-20260811-102900-1.db.gz.bak"), HttpStatusCode.OK) },
        )
        for (answer in answers) {
            val (s, history, verify) = storage("tok", answer)
            assertIs<Result.Ok<Unit>>(s.rename(CLOUD_DB_PATH, "/keryx-20260811-103000.db.bak", rev = "F1:r1"))
            assertEquals(1, history.size)
            verify()
        }
    }

    @Test
    fun renameOfAFileChangedByNowIsAConflictWithoutAPatch() = runTest {
        val (s, history, verify) = storage("tok", { respond(fileNamed(cloudFileName(CLOUD_DB_PATH), version = "r2"), HttpStatusCode.OK) })
        val r = s.rename(CLOUD_DB_PATH, "/keryx-20260811-103000.db.bak", rev = "F1:r1")
        assertIs<SyncConflictException>(assertIs<Result.Err>(r).exception)
        assertEquals(1, history.size)
        verify()
    }

    @Test
    fun revDiffersForTwoFilesWithTheSameVersion() = runTest {
        // Drive's version is per file: two files can carry the same one. A device whose lookup
        // moves from its own file (B) to the lowest-id winner (A) must see a different rev, or it
        // would skip downloading the winner's file.
        val (s, _, verify) = storage(
            "tok",
            { respond(foundFile(id = "B", version = "1"), HttpStatusCode.OK) },
            { respond(foundFile(id = "A", version = "1"), HttpStatusCode.OK) },
            { respond(foundFile(id = "A", version = "1"), HttpStatusCode.OK) },
            { respond(byteArrayOf(1), HttpStatusCode.OK) },
        )
        val first = assertNotNull((s.metadata(CLOUD_DB_PATH) as Result.Ok<CloudFileMeta?>).value)
        val second = assertNotNull((s.metadata(CLOUD_DB_PATH) as Result.Ok<CloudFileMeta?>).value)
        assertEquals("B:1", first.rev)
        assertEquals("A:1", second.rev)
        assertNotEquals(first.rev, second.rev)

        val downloaded = s.download(CLOUD_DB_PATH, downloadDestPath())
        assertIs<Result.Ok<CloudFileMeta>>(downloaded)
        assertEquals(second.rev, downloaded.value.rev)
        verify()
    }

    @Test
    fun uploadConflictsWhenExpectedRevIsAnotherFilesWithTheSameVersion() = runTest {
        // The device recorded the rev of its own file (B); by the time it uploads, the lookup has
        // moved to the lowest-id winner (A), whose version happens to be the same. The upload must
        // not pass the rev check and overwrite the winner's file unmerged.
        val (s, history, verify) = storage(
            "tok",
            { respond(foundFile(id = "B", version = "1"), HttpStatusCode.OK) },
            { respond(foundFile(id = "A", version = "1"), HttpStatusCode.OK) },
            // It really has the name: not a file the listing shows under its old one.
            { respond("""{"id":"A","name":"${cloudFileName(CLOUD_DB_PATH)}","version":"1"}""", HttpStatusCode.OK) },
        )
        val recorded = assertNotNull((s.metadata(CLOUD_DB_PATH) as Result.Ok<CloudFileMeta?>).value)
        val r = s.upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)), expectedRev = recorded.rev)
        assertIs<Result.Err>(r)
        assertIs<SyncConflictException>(r.exception)
        // Only lookups: nothing was written to the winner's file.
        assertEquals(listOf("GET", "GET", "GET"), history.map { it.method.value })
        verify()
    }

    @Test
    fun uploadConflictsWhenExpectedRevIsTheOldBareVersionFormat() = runTest {
        // A rev recorded by an older build (the version alone) matches nothing: the cost is one
        // conflict retry, never an overwrite.
        val (s, history, verify) = storage("tok", { respond(foundFile(id = "A", version = "1"), HttpStatusCode.OK) })
        val r = s.upload(CLOUD_DB_PATH, uploadSourceOf(byteArrayOf(1)), expectedRev = "1")
        assertIs<Result.Err>(r)
        assertIs<SyncConflictException>(r.exception)
        assertEquals(1, history.size)
        assertEquals("GET", history[0].method.value)
        verify()
    }

    private fun driveEntry(id: String, name: String, version: String, size: Long) =
        """{"id":"$id","name":"$name","version":"$version","size":"$size","mimeType":"application/octet-stream"}"""

    @Test
    fun listFollowsEveryPageFiltersByPrefixAndSkipsFolders() = runTest {
        val (s, history, verify) = storage(
            "tok",
            {
                respond(
                    """{"nextPageToken":"p2","files":[""" +
                        driveEntry("F1", "ks-g1-d-a-1-aaaaaaaaaaaa.db.gz", "3", 10) + "," +
                        driveEntry("F2", "keryx.db.gz", "4", 20) + "," +
                        """{"id":"D1","name":"ks-dir","version":"1","mimeType":"application/vnd.google-apps.folder"}""" +
                        "]}",
                    HttpStatusCode.OK,
                )
            },
            {
                respond(
                    """{"files":[""" +
                        driveEntry("F3", "ks-g1-d-a-1-aaaaaaaaaaaa.db.gz", "1", 10) + "," +
                        driveEntry("F4", "ks-g1-d-a-2-bbbbbbbbbbbb.db.gz", "7", 30) +
                        "]}",
                    HttpStatusCode.OK,
                )
            },
        )
        val r = s.list("ks-")
        assertIs<Result.Ok<List<CloudFileEntry>>>(r)
        // A duplicate name is reported as Drive lists it, each with its own `<id>:<version>` rev.
        assertEquals(
            listOf(
                CloudFileEntry("ks-g1-d-a-1-aaaaaaaaaaaa.db.gz", "F1:3", 10),
                CloudFileEntry("ks-g1-d-a-1-aaaaaaaaaaaa.db.gz", "F3:1", 10),
                CloudFileEntry("ks-g1-d-a-2-bbbbbbbbbbbb.db.gz", "F4:7", 30),
            ),
            r.value,
        )
        val first = history[0].url.parameters
        assertEquals("appDataFolder", first["spaces"])
        assertEquals("trashed = false", first["q"])
        assertEquals("1000", first["pageSize"])
        assertNull(first["pageToken"])
        assertEquals("p2", history[1].url.parameters["pageToken"])
        verify()
    }

    private fun datedDriveEntry(id: String, name: String, modifiedTime: String?) =
        """{"id":"$id","name":"$name","version":"1","size":"1","mimeType":"application/octet-stream"""" +
            (modifiedTime?.let { ""","modifiedTime":"$it"""" } ?: "") + "}"

    @Test
    fun listAsksForModifiedTimeAndReportsEachFilesAgeByItsPagesDate() = runTest {
        val (s, history, verify) = storage(
            "tok",
            {
                respond(
                    """{"nextPageToken":"p2","files":[${datedDriveEntry("F1", "ks-a", "2026-12-07T09:00:00.000Z")}]}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.Date, "Mon, 07 Dec 2026 10:00:00 GMT"),
                )
            },
            {
                respond(
                    """{"files":[${datedDriveEntry("F2", "ks-b", "2026-12-07T09:00:00.000Z")}]}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.Date, "Mon, 07 Dec 2026 11:00:00 GMT"),
                )
            },
        )
        val r = s.list("")
        assertIs<Result.Ok<List<CloudFileEntry>>>(r)
        assertEquals(
            listOf(
                CloudFileEntry("ks-a", "F1:1", 1, 3_600_000L, 1_796_634_000_000L),
                CloudFileEntry("ks-b", "F2:1", 1, 7_200_000L, 1_796_634_000_000L),
            ),
            r.value,
        )
        val fields = checkNotNull(history[0].url.parameters["fields"])
        assertTrue("modifiedTime" in fields.substringAfter("files("), "fields: $fields")
        verify()
    }

    @Test
    fun listReportsAnUnknownAgeWithoutADateOrModifiedTime() = runTest {
        val (s, _, verify) = storage(
            "tok",
            {
                respond(
                    """{"files":[${datedDriveEntry("F1", "ks-none", null)},${datedDriveEntry("F2", "ks-bad", "soon")}]}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.Date, "Mon, 07 Dec 2026 10:00:00 GMT"),
                )
            },
            { respond("""{"files":[${datedDriveEntry("F3", "ks-a", "2026-12-07T09:00:00.000Z")}]}""", HttpStatusCode.OK) },
            {
                respond(
                    """{"files":[${datedDriveEntry("F4", "ks-a", "2026-12-07T09:00:00.000Z")}]}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.Date, "garbage"),
                )
            },
        )
        val r = s.list("")
        assertIs<Result.Ok<List<CloudFileEntry>>>(r)
        assertEquals(listOf(null, null), r.value.map { it.serverAgeMillis }, "no or an unreadable modifiedTime")
        assertEquals(listOf(null, null), r.value.map { it.serverModifiedMillis }, "no or an unreadable modifiedTime")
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
    fun listRefusesAPageTokenAlreadyUsed() = runTest {
        val (s, history, verify) = storage(
            "tok",
            { respond("""{"nextPageToken":"p2","files":[]}""", HttpStatusCode.OK) },
            { respond("""{"nextPageToken":"p2","files":[]}""", HttpStatusCode.OK) },
        )
        val r = s.list("ks-")
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        // The repeated token is refused before it is sent a second time.
        assertEquals(2, history.size)
        verify()
    }

    @Test
    fun listOfAnEmptyAppFolderIsEmpty() = runTest {
        val (s, history, verify) = storage("tok", { respond(notFound, HttpStatusCode.OK) })
        val r = s.list("")
        assertIs<Result.Ok<List<CloudFileEntry>>>(r)
        assertEquals(emptyList(), r.value)
        assertEquals(1, history.size)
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
    fun listMatchingFileWithoutASizeIsStorageError() = runTest {
        val (s, _, verify) = storage(
            "tok",
            { respond("""{"files":[{"id":"F1","name":"ks-a","version":"1"}]}""", HttpStatusCode.OK) },
        )
        val r = s.list("ks-")
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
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
                respond(notFound, HttpStatusCode.OK)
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
    fun serverNowIsTheDateOfASmallListing() = runTest {
        val date = headersOf(HttpHeaders.Date, "Mon, 07 Dec 2026 10:00:00 GMT")
        val (s, history, verify) = storage("tok", { respond("""{"files":[]}""", HttpStatusCode.OK, date) })
        assertEquals(Result.Ok(1_796_637_600_000L), s.serverNow())
        assertEquals("1", history.single().url.parameters["pageSize"])
        assertEquals("appDataFolder", history.single().url.parameters["spaces"])
        verify()
    }

    @Test
    fun serverNowIsNullWithoutADateAndAFailureIsReported() = runTest {
        val (undated, _, verifyUndated) = storage("tok", { respond("""{"files":[]}""", HttpStatusCode.OK) })
        assertEquals(Result.Ok(null), undated.serverNow())
        verifyUndated()

        val (rejected, _, verifyRejected) = storage("tok", { respond("", HttpStatusCode.Unauthorized) })
        val r = rejected.serverNow()
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
        verifyRejected()
    }
}
