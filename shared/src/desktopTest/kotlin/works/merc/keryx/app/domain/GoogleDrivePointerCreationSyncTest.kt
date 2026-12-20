package works.merc.keryx.app.domain

import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_POINTER_PENDING
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_LOST
import works.merc.keryx.app.core.SyncFileNames
import works.merc.keryx.app.data.cloud.DriveEmulator
import works.merc.keryx.app.data.cloud.GoogleDriveStorage
import works.merc.keryx.app.insertFeed

/**
 * Step 1 of "Sync Flow" in `docs/sync-architecture.md` on Google Drive, end to end: two devices syncing through the real
 * [GoogleDriveStorage] against [DriveEmulator], a stateful emulation of the Drive API v3 endpoints it uses (its KDoc
 * cites the Google documentation each endpoint follows — `files.generateIds` with `space=appDataFolder`, a create with
 * a pre-generated id, `files.list`'s lag, `files.get`'s 404). The pointer's creation is made under a reserved file id
 * (`ks_pointer_pending`), so a creation that landed with its response lost is found by that id while `files.list` still
 * misses it, and the generation it names is not left. One that the id does not find (404) is sent again under the same
 * id, so Drive settles it — "Use a pre-generated ID to upload files" in
 * https://developers.google.com/workspace/drive/api/guides/manage-uploads: a retry under the id is safe, and gets
 * `409 Conflict` once a create under it has succeeded.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class GoogleDrivePointerCreationSyncTest : StaleCloudFilesSyncTestBase() {

    private val pointerName = SYNC_POINTER_PATH.removePrefix("/")

    private fun TestScope.driveDevice(label: String, drive: DriveEmulator): SyncDevice =
        SyncDevice(label, GoogleDriveStorage(drive.client(), accessTokenProvider = { Result.Ok("tok") }), clock, backgroundScope, ids)
            .also { devices += it }

    private fun generationOf(drive: DriveEmulator): String =
        (SyncPointer.parse(checkNotNull(drive.fileNamed(pointerName)).content.decodeToString()) as Result.Ok).value.generation

    private fun markersIn(drive: DriveEmulator): Set<String> =
        drive.files.values.map { it.name }.filter { it.endsWith(markerSuffix) }.toSet()

    /** The generations the receipt markers of [generation] on [drive] name as the one what it held was sent into. */
    private fun receiptTargetsOf(drive: DriveEmulator, generation: String): Set<String> =
        drive.files.values.mapNotNullTo(mutableSetOf()) { file ->
            SyncFileNames.receiptMarker(file.name)?.takeIf { it.generation == generation }?.into
        }

    /**
     * a creates g1's pointer; Drive creates it but the response is lost, so a records only the reserved id. b joins g1
     * from the pointer and sends a change. Then `files.list` misses the pointer for a's next lookup: a finds it by the
     * reserved id, stays in g1 with no marker, and receives b's change; b goes on in g1.
     */
    @Test
    fun aPointerCreationWhoseResponseWasLostIsFoundByItsReservedIdWhileTheListingMissesIt() = slowTest {
        val drive = DriveEmulator()
        val a = driveDevice("a", drive)
        a.db.insertFeed("fa", now = 1)
        drive.dropResponseOf = { it.kind == DriveEmulator.Kind.CREATE && it.name == pointerName }
        val lost = assertIs<Result.Err>(a.repo.sync(), "the creation's response was lost")
        assertIs<CloudStorageException>(lost.exception, "the dropped connection, a storage failure")
        drive.dropResponseOf = { false }
        val g1 = generationOf(drive)
        assertEquals(g1, a.generation(), "Drive created the pointer")
        assertNull(a.pointerRev())
        val pending = assertNotNull(a.state(SYNC_STATE_KS_POINTER_PENDING))
        assertEquals(drive.fileNamed(pointerName)?.id, pending.substringBefore(':'), "created under the reserved id")

        val b = driveDevice("b", drive)
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        assertEquals(g1, b.generation())
        b.db.insertFeed("fbNew", now = 3)
        b.syncOk()

        drive.hideFromListings(pointerName, 1)
        now += 60_000
        a.syncOk()
        assertEquals(g1, generationOf(drive), "the pointer is untouched")
        assertEquals(g1, a.generation(), "a stays in g1")
        assertTrue(markersIn(drive).isEmpty(), "no marker: ${markersIn(drive)}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))
        assertNull(a.state(SYNC_STATE_KS_POINTER_PENDING))
        assertNotNull(a.pointerRev())
        assertEquals(setOf("fa", "fb", "fbNew"), feedIds(a), "a received b's changes")

        b.syncOk()
        assertEquals(g1, b.generation(), "b goes on in g1")
        assertEquals(setOf("fa", "fb", "fbNew"), feedIds(b))
    }

    /**
     * The pointer's creation never reaches Drive (the connection drops first). The next sync finds no pointer by name and
     * none under the reserved id (404), and sends the creation again under that id: Drive creates the pointer for g1, and
     * a stays there.
     */
    @Test
    fun aPointerCreationThatNeverReachedDriveIsSentAgainUnderItsReservedId() = slowTest {
        val drive = DriveEmulator()
        val a = driveDevice("a", drive)
        a.db.insertFeed("fa", now = 1)
        drive.dropCreateBeforeServer = { it == pointerName }
        val failed = assertIs<Result.Err>(a.repo.sync())
        assertIs<CloudStorageException>(failed.exception, "the dropped connection, a storage failure")
        drive.dropCreateBeforeServer = { false }
        val g1 = a.generation()
        assertNull(drive.fileNamed(pointerName), "no pointer on Drive")
        val reservedId = assertNotNull(a.state(SYNC_STATE_KS_POINTER_PENDING)).substringBefore(':')

        now += 60_000
        a.syncOk()
        assertTrue(
            drive.requests.any { it.method.value == "GET" && it.url.encodedPath == "/drive/v3/files/$reservedId" },
            "the reserved id was asked",
        )
        assertEquals(g1, generationOf(drive), "the pointer names g1")
        assertEquals(reservedId, drive.fileNamed(pointerName)?.id, "created under the reserved id")
        assertEquals(g1, a.generation())
        assertTrue(markersIn(drive).isEmpty(), "no marker: ${markersIn(drive)}")
        assertNull(a.state(SYNC_STATE_KS_POINTER_PENDING))
        assertNotNull(a.pointerRev())
        assertEquals(setOf("fa"), feedIds(a))
    }

    /**
     * Drive carries out the pointer's creation only after the next sync's lookup by the reserved id answered 404 (the
     * request still in flight). The sync sends the creation again under that id, which Drive carries out: a stays in g1.
     * The late request then gets a 409 and creates nothing, so no second pointer appears; b joins g1, and later syncs
     * replace nothing.
     */
    @Test
    fun aPointerCreationDriveCarriesOutLateIsSettledBySendingItAgain() = slowTest {
        val drive = DriveEmulator()
        val a = driveDevice("a", drive)
        a.db.insertFeed("fa", now = 1)
        drive.delayCreate = { it == pointerName }
        val lost = assertIs<Result.Err>(a.repo.sync(), "the creation's response was lost")
        assertIs<CloudStorageException>(lost.exception, "the dropped connection, a storage failure")
        drive.delayCreate = { false }
        val g1 = a.generation()
        assertNull(drive.fileNamed(pointerName), "Drive has not carried it out yet")

        now += 60_000
        a.syncOk()
        assertEquals(g1, generationOf(drive), "the pointer names g1")
        assertEquals(g1, a.generation(), "a stays in g1")
        assertTrue(markersIn(drive).isEmpty(), "no marker: ${markersIn(drive)}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))
        assertNull(a.state(SYNC_STATE_KS_POINTER_PENDING))

        assertEquals(emptyList(), drive.landDelayedCreates(), "the late request gets a 409")
        assertEquals(1, drive.files.values.count { it.name == pointerName }, "one pointer")

        val b = driveDevice("b", drive)
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        assertEquals(g1, b.generation(), "b joined g1")
        now += 60_000
        a.syncOk()
        b.syncOk()
        assertEquals(g1, generationOf(drive), "nothing replaced g1")
        assertTrue(markersIn(drive).isEmpty(), "no marker: ${markersIn(drive)}")
        assertEquals(setOf("fa", "fb"), feedIds(a))
        assertEquals(setOf("fa", "fb"), feedIds(b))
    }

    /**
     * The pointer's creation landed with its response lost, and the pointer was then deleted from outside the app. Sent
     * again under its reserved id, the creation gets a 409; the id finds nothing (404), so the pointer is really absent
     * and a replaces its generation.
     */
    @Test
    fun aPointerCreatedAndDeletedSinceIsAbsentAfterSendingItAgain() = slowTest {
        val drive = DriveEmulator()
        val a = driveDevice("a", drive)
        a.db.insertFeed("fa", now = 1)
        drive.dropResponseOf = { it.kind == DriveEmulator.Kind.CREATE && it.name == pointerName }
        val failed = assertIs<Result.Err>(a.repo.sync())
        assertIs<CloudStorageException>(failed.exception, "the dropped connection, a storage failure")
        drive.dropResponseOf = { false }
        val g1 = a.generation()
        drive.files.remove(checkNotNull(drive.fileNamed(pointerName)).id)

        val reserved = assertNotNull(a.state(SYNC_STATE_KS_POINTER_PENDING)).substringBefore(':')
        val requestsBefore = drive.requests.size
        val attemptsBefore = drive.createAttempts.size

        now += 60_000
        a.syncOk()
        assertEquals(
            DriveEmulator.CreateAttempt(pointerName, reserved, HttpStatusCode.Conflict),
            drive.createAttempts.drop(attemptsBefore).first(),
            "the creation sent again carries the pointer's name and its reserved id, and gets the 409",
        )
        val g2 = generationOf(drive)
        assertNotEquals(g1, g2, "replaced by a new generation")
        assertEquals(g2, a.generation())
        assertTrue(markersIn(drive).isEmpty(), "no retirement marker: ${markersIn(drive)}")
        assertEquals(setOf(g2), receiptTargetsOf(drive, g1), "g1, left after receiving from it, is retired by a's receipt")
        assertNull(a.state(SYNC_STATE_KS_POINTER_PENDING))

        // The sync's lookups of the reserved id and its creates, in order: the lookup by the reservation, the creation
        // sent again (409: the reservation is used), the lookup again (404: created and deleted since), then the
        // replacement's creates — g2's pointer among them, since the only create before them created nothing.
        val byReservation = "GET /drive/v3/files/$reserved"
        val create = "POST /upload/drive/v3/files"
        val trace = drive.requests.drop(requestsBefore)
            .filter { it.url.parameters["alt"] == null }
            .map { "${it.method.value} ${it.url.encodedPath}" }
            .filter { it == byReservation || it == create }
        assertEquals(listOf(byReservation, create, byReservation), trace.take(3), "looked up, sent again, looked up again: $trace")
        assertTrue(trace.drop(3).isNotEmpty() && trace.drop(3).all { it == create }, "then the replacement's creates: $trace")
        assertNotEquals(reserved, drive.fileNamed(pointerName)?.id, "g2's pointer is a new file")
    }
}
