package works.merc.keryx.app.data.cloud

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.get
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.data.cloud.nextcloud.NextcloudStorage
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [CloudStorage.reserveCreate] and a create under its reservation, against [DriveEmulator] (whose KDoc cites the
 * Google Drive API v3 pages each emulated endpoint follows — `files.generateIds`, a create with a pre-generated id in
 * `appDataFolder`): the reservation's request, the id in the create's metadata, and [CloudStorage.metadataListed]
 * answering through the reservation — `null` before the create lands, the file once it has, even while `files.list`
 * still misses it and when the create's response was lost. The other providers make no reservation.
 */
class GoogleDriveReservedCreateTest {

    private val name = "ks-pointer.json"
    private val path = "/$name"

    private fun storage(drive: DriveEmulator) = GoogleDriveStorage(drive.client(), accessTokenProvider = { "tok" })

    @Test
    fun reserveCreateGeneratesOneAppDataFileIdAndReturnsItAsARev() = runTest {
        val drive = DriveEmulator()
        val reserved = storage(drive).reserveCreate(path)
        assertIs<Result.Ok<String?>>(reserved)
        val request = drive.requests.single()
        assertEquals("GET", request.method.value)
        assertEquals("/drive/v3/files/generateIds", request.url.encodedPath)
        assertEquals("1", request.url.parameters["count"])
        assertEquals("appDataFolder", request.url.parameters["space"])
        assertEquals("files", request.url.parameters["type"])
        val id = drive.generatedIds.single()
        assertEquals("$id:0", reserved.value, "a rev of the id, readable by metadataListed")
    }

    @Test
    fun createUnderAReservationSendsTheIdAndCreatesTheFileUnderIt() = runTest {
        val drive = DriveEmulator()
        val s = storage(drive)
        val reserved = (s.reserveCreate(path) as Result.Ok).value!!
        val id = reserved.substringBefore(':')
        val created = s.create(path, uploadSourceOf(byteArrayOf(1, 2, 3)), reserved)
        assertIs<Result.Ok<CloudFileMeta>>(created)
        assertEquals("$id:1", created.value.rev)
        val upload = drive.requests.single { it.url.encodedPath == "/upload/drive/v3/files" }
        assertEquals("multipart", upload.url.parameters["uploadType"])
        val body = upload.body.toByteArray().decodeToString()
        val metadata = Json.parseToJsonElement(body.lines().first { it.startsWith("{") }) as JsonObject
        assertEquals(id, metadata["id"]?.jsonPrimitive?.content)
        assertEquals(name, metadata["name"]?.jsonPrimitive?.content)
        assertContentEquals(byteArrayOf(1, 2, 3), drive.files.getValue(id).content)
    }

    @Test
    fun createWithoutAReservationSendsNoId() = runTest {
        val drive = DriveEmulator()
        val created = storage(drive).create(path, uploadSourceOf(byteArrayOf(1)))
        assertIs<Result.Ok<CloudFileMeta>>(created)
        val body = drive.requests.single { it.url.encodedPath == "/upload/drive/v3/files" }.body.toByteArray().decodeToString()
        val metadata = Json.parseToJsonElement(body.lines().first { it.startsWith("{") }) as JsonObject
        assertNull(metadata["id"])
    }

    @Test
    fun metadataListedOfAReservationIsAbsentUntilTheCreateLands() = runTest {
        val drive = DriveEmulator()
        val s = storage(drive)
        val reserved = (s.reserveCreate(path) as Result.Ok).value!!
        assertEquals(Result.Ok(null), s.metadataListed(CloudFileEntry(name, reserved, 0)), "404 before the create")
        s.create(path, uploadSourceOf(byteArrayOf(1)), reserved)
        val found = s.metadataListed(CloudFileEntry(name, reserved, 0))
        assertIs<Result.Ok<CloudFileMeta?>>(found)
        assertEquals("${reserved.substringBefore(':')}:1", found.value?.rev)
    }

    /**
     * The create lands but its response is lost, and `files.list` then misses the file: the name lookup says absent,
     * while the reservation still finds the file, and reads it.
     */
    @Test
    fun aCreateWhoseResponseWasLostIsFoundThroughItsReservationWhileTheListingMissesIt() = runTest {
        val drive = DriveEmulator()
        val s = storage(drive)
        val reserved = (s.reserveCreate(path) as Result.Ok).value!!
        drive.dropResponseOf = { it.kind == DriveEmulator.Kind.CREATE && it.name == name }
        assertIs<Result.Err>(s.create(path, uploadSourceOf(byteArrayOf(7)), reserved), "the response was lost")
        drive.dropResponseOf = { false }
        assertNotNull(drive.fileNamed(name), "the server created it")
        drive.hideFromListings(name, 1)

        assertEquals(Result.Ok(null), s.metadata(path), "the lagging name lookup misses it")
        val found = s.metadataListed(CloudFileEntry(name, reserved, 0))
        assertIs<Result.Ok<CloudFileMeta?>>(found)
        val rev = assertNotNull(found.value).rev
        val dest = downloadDestPath()
        assertIs<Result.Ok<CloudFileMeta>>(s.downloadListed(CloudFileEntry(name, rev, 0), dest))
        assertContentEquals(byteArrayOf(7), bytesAt(dest))
    }

    /** The emulator itself: `files.generateIds` refuses a space other than the app data folder's, as a 400. */
    @Test
    fun theEmulatorRefusesGeneratingIdsOutsideTheAppDataSpace() = runTest {
        val drive = DriveEmulator()
        val response = drive.client().get("https://www.googleapis.com/drive/v3/files/generateIds?count=1&space=drive&type=shortcuts")
        assertEquals(400, response.status.value)
        assertTrue(drive.generatedIds.isEmpty())
    }

    @Test
    fun theOtherProvidersMakeNoReservation() = runTest {
        val client = HttpClient(MockEngine { error("no request expected: ${it.url}") }) { expectSuccess = false }
        val storages: List<CloudStorage> = listOf(
            DropboxStorage(client, accessTokenProvider = { "tok" }),
            OneDriveStorage(client, accessTokenProvider = { "tok" }),
            NextcloudStorage(client, credentialsProvider = { AppPasswordCredentials("https://cloud.example.com", "alice", "alice", "pw") }),
        )
        for (storage in storages) {
            assertEquals(Result.Ok(null), storage.reserveCreate(path), storage::class.simpleName)
        }
    }
}
