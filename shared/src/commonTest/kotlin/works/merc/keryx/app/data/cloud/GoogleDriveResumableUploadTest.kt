package works.merc.keryx.app.data.cloud

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import works.merc.keryx.app.core.CLOUD_RATE_LIMIT_MAX_RETRIES
import works.merc.keryx.app.core.CLOUD_TRANSFER_TIMEOUT_MS
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.CloudStorageFullException
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SyncConflictException
import works.merc.keryx.app.data.cloud.DriveEmulator.ResumableStep
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A [GoogleDriveStorage] create of a file larger than Drive documents for one request (5 MB), which goes through a resumable
 * upload session, against [DriveEmulator] (whose KDoc cites the pages it follows).
 */
class GoogleDriveResumableUploadTest {

    private val name = "ks-large.db.gz"
    private val path = "/$name"
    private val limit = 5_000_000

    /** One byte more than one request takes, no two parts of it alike. */
    private val large = ByteArray(limit + 1) { (it * 31 + it / 251).toByte() }

    private fun storage(drive: DriveEmulator) = GoogleDriveStorage(drive.client(), accessTokenProvider = { Result.Ok("tok") })

    private fun DriveEmulator.uploads() = requests.filter { it.url.encodedPath.startsWith("/upload/") }
    private fun DriveEmulator.starts() = uploads().filter { it.method == HttpMethod.Post }
    private fun DriveEmulator.puts() = uploads().filter { it.method == HttpMethod.Put }

    @Test
    fun aFileOfTheLimitGoesInOneRequest() = runTest {
        val drive = DriveEmulator()
        val content = large.copyOf(limit)
        assertIs<Result.Ok<CloudFileMeta>>(storage(drive).create(path, uploadSourceOf(content)))
        assertEquals("multipart", drive.uploads().single().url.parameters["uploadType"])
        assertContentEquals(content, drive.files.values.single().content)
    }

    @Test
    fun aLargerFileGoesThroughAResumableSession() = runTest {
        val drive = DriveEmulator()
        val created = storage(drive).create(path, uploadSourceOf(large))
        assertIs<Result.Ok<CloudFileMeta>>(created)
        val file = drive.files.values.single()
        assertEquals("${file.id}:1", created.value.rev)
        assertEquals(name, file.name)
        assertContentEquals(large, file.content)

        val start = drive.starts().single()
        assertEquals("resumable", start.url.parameters["uploadType"])
        assertEquals("id,version", start.url.parameters["fields"])
        assertEquals(large.size.toString(), start.headers["X-Upload-Content-Length"])
        assertEquals("application/octet-stream", start.headers["X-Upload-Content-Type"])
        assertEquals("application/json", start.body.contentType?.toString())
        val put = drive.puts().single()
        assertEquals(large.size.toLong(), put.body.contentLength)
        assertEquals("Bearer tok", put.headers[HttpHeaders.Authorization])
        assertEquals(CLOUD_TRANSFER_TIMEOUT_MS, put.getCapabilityOrNull(HttpTimeoutCapability)?.requestTimeoutMillis)
    }

    @Test
    fun anAnswerWithoutTheVersionHasTheFileRead() = runTest {
        val drive = DriveEmulator().apply { createOmitsVersion = true }
        val created = storage(drive).create(path, uploadSourceOf(large))
        assertIs<Result.Ok<CloudFileMeta>>(created)
        assertEquals("${drive.files.keys.single()}:1", created.value.rev)
    }

    @Test
    fun aFailureOfEitherRequestIsMappedLikeAnyOther() = runTest {
        for (step in ResumableStep.entries) {
            suspend fun failure(status: HttpStatusCode, reason: String): Pair<Throwable, DriveEmulator> {
                val drive = DriveEmulator().apply { refuseResumable = { if (it == step) status to reason else null } }
                val result = storage(drive).create(path, uploadSourceOf(large))
                assertTrue(drive.files.isEmpty(), "$step $status")
                return assertIs<Result.Err>(result, "$step $status").exception to drive
            }
            for ((refusal, expected) in listOf(
                (HttpStatusCode.Forbidden to "storageQuotaExceeded") to CloudStorageFullException::class,
                (HttpStatusCode.Forbidden to "insufficientFilePermissions") to CloudAuthException::class,
                (HttpStatusCode.InternalServerError to "other") to CloudStorageException::class,
                (HttpStatusCode.NotFound to "other") to CloudStorageException::class,
                (HttpStatusCode(308, "Resume Incomplete") to "other") to CloudStorageException::class,
            )) {
                val (status, reason) = refusal
                val (e, drive) = failure(status, reason)
                assertEquals(expected, e::class, "$step $status $reason")
                assertEquals(1, drive.starts().size, "a write is not retried: $step $status $reason")
                assertEquals(if (step == ResumableStep.CONTENT) 1 else 0, drive.puts().size, "$step $status $reason")
            }
            for (status in listOf(HttpStatusCode.Forbidden, HttpStatusCode.TooManyRequests)) {
                val (e, drive) = failure(status, "userRateLimitExceeded")
                assertEquals(CloudStorageException::class, e::class, "$step $status")
                assertEquals(CLOUD_RATE_LIMIT_MAX_RETRIES + 1, drive.starts().size, "$step $status")
            }
        }
    }

    @Test
    fun aRateLimitedUploadIsSentAgainInANewSession() = runTest {
        val drive = DriveEmulator()
        var refusals = 1
        drive.refuseResumable = { step ->
            if (step == ResumableStep.CONTENT && refusals-- > 0) HttpStatusCode.TooManyRequests to "rateLimitExceeded" else null
        }
        assertIs<Result.Ok<CloudFileMeta>>(storage(drive).create(path, uploadSourceOf(large)))
        assertEquals(2, drive.puts().map { it.url.parameters["upload_id"] }.toSet().size)
        assertContentEquals(large, drive.files.values.single().content)
    }

    /** The token and the user's data go to the session's URL, so only Drive's own is taken; the URL is a secret. */
    @Test
    fun aSessionAnywhereElseIsRefusedAndNotTold() = runTest {
        val locations = listOf<(String) -> String?>(
            { null },
            { it.replace("https://", "http://") },
            { it.replace("www.googleapis.com", "www.googleapis.com.example.com") },
            { it.replace("www.googleapis.com", "www.googleapis.com@example.com") },
            { it.replace("www.googleapis.com", "www.googleapis.com:8443") },
            { it.removePrefix("https://www.googleapis.com") },
        )
        locations.forEachIndexed { i, location ->
            val drive = DriveEmulator().apply { sessionLocation = location }
            val e = assertIs<CloudStorageException>(assertIs<Result.Err>(storage(drive).create(path, uploadSourceOf(large)), "$i").exception)
            assertFalse("upload_id" in e.messageText || "session1" in e.messageText, e.messageText)
            assertTrue(drive.puts().isEmpty(), "$i")
        }
    }

    /** The message of Ktor's timeouts holds the request's URL. */
    @Test
    fun aFailedConnectionDoesNotTellTheSession() = runTest {
        val client = HttpClient(
            MockEngine { request ->
                when (request.method) {
                    HttpMethod.Get -> respond("""{"files":[]}""")
                    HttpMethod.Post -> respond("", headers = headersOf(HttpHeaders.Location, "https://www.googleapis.com/upload/drive/v3/files?upload_id=secret"))
                    else -> throw IOException("Request timeout has expired [url=${request.url}]")
                }
            },
        ) { expectSuccess = false }
        val result = GoogleDriveStorage(client, accessTokenProvider = { Result.Ok("tok") }).create(path, uploadSourceOf(large))
        val e = assertIs<CloudStorageException>(assertIs<Result.Err>(result).exception)
        assertFalse("secret" in e.messageText, e.messageText)
    }

    @Test
    fun anUploadWhoseAnswerWasLostIsNotDoubled() = runTest {
        val drive = DriveEmulator()
        val s = storage(drive)
        drive.dropResponseOf = { it.kind == DriveEmulator.Kind.CREATE }
        assertIs<Result.Err>(s.create(path, uploadSourceOf(large)))
        drive.dropResponseOf = { false }
        assertIs<SyncConflictException>(assertIs<Result.Err>(s.create(path, uploadSourceOf(large))).exception)
        assertEquals(1, drive.files.size)
    }

    @Test
    fun aReservedIdIsSentWithTheStartAndAnswersOnceUsed() = runTest {
        val drive = DriveEmulator()
        val s = storage(drive)
        val reserved = (s.reserveCreate(path) as Result.Ok).value!!
        assertIs<ReservedCreate.Created>(assertIs<Result.Ok<ReservedCreate>>(s.createReserved(path, uploadSourceOf(large), reserved)).value)
        val metadata = Json.parseToJsonElement(drive.starts().single().body.toByteArray().decodeToString()) as JsonObject
        assertEquals(reserved.substringBefore(':'), metadata["id"]?.jsonPrimitive?.content)

        assertEquals(Result.Ok(ReservedCreate.ReservationUsed), s.createReserved(path, uploadSourceOf(large), reserved))
        // Which request answers it is not documented.
        drive.refuseResumable = { if (it == ResumableStep.START) HttpStatusCode.Conflict to "conflict" else null }
        assertEquals(Result.Ok(ReservedCreate.ReservationUsed), s.createReserved(path, uploadSourceOf(large), reserved))
        assertEquals(1, drive.files.size)
    }

    /** Another file of the name, of a lower id, that the first lookup missed stays. */
    @Test
    fun ofTwoFilesCreatedAtOnceTheLowerIdStays() = runTest {
        val drive = DriveEmulator()
        val other = drive.put(name, byteArrayOf(1))
        drive.hideFromListings(name, 1)
        val result = storage(drive).create(path, uploadSourceOf(large))
        assertIs<SyncConflictException>(assertIs<Result.Err>(result).exception)
        assertEquals(1, drive.puts().size)
        assertEquals(setOf(other), drive.files.keys.toSet())
    }
}
