package works.merc.keryx.app.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_POINTER_PENDING
import works.merc.keryx.app.core.SYNC_STATE_KS_POINTER_REV
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_LOST
import works.merc.keryx.app.data.cloud.DriveEmulator
import works.merc.keryx.app.data.cloud.GoogleDriveStorage
import works.merc.keryx.app.insertFeed

/**
 * Step 1 of "Sync Flow" in `docs/sync-architecture.md` on Google Drive, end to end: two devices syncing through the real
 * [GoogleDriveStorage] against [DriveEmulator], a stateful emulation of the Drive API v3 endpoints it uses (its KDoc
 * cites the Google documentation each endpoint follows — `files.generateIds` with `space=appDataFolder`, a create with
 * a pre-generated id, `files.list`'s lag, `files.get`'s 404). The pointer's creation is made under a reserved file id
 * (`ks_pointer_pending`), so a creation that landed with its response lost is found by that id while `files.list` still
 * misses it, and the generation it names is not left; one that never reached Drive is absent by that id (404) too.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class GoogleDrivePointerCreationSyncTest : StaleCloudFilesSyncTestBase() {

    private val pointerName = SYNC_POINTER_PATH.removePrefix("/")

    private fun TestScope.driveDevice(label: String, drive: DriveEmulator): SyncDevice =
        SyncDevice(label, GoogleDriveStorage(drive.client(), accessTokenProvider = { "tok" }), clock, backgroundScope, ids)
            .also { devices += it }

    private fun generationOf(drive: DriveEmulator): String =
        (SyncPointer.parse(checkNotNull(drive.fileNamed(pointerName)).content.decodeToString()) as Result.Ok).value.generation

    private fun markersIn(drive: DriveEmulator): Set<String> =
        drive.files.values.map { it.name }.filter { it.endsWith(markerSuffix) }.toSet()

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
        assertIs<Result.Err>(a.repo.sync(), "the creation's response was lost")
        drive.dropResponseOf = { false }
        val g1 = generationOf(drive)
        assertEquals(g1, a.generation(), "Drive created the pointer")
        assertNull(a.state(SYNC_STATE_KS_POINTER_REV))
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
        assertNotNull(a.state(SYNC_STATE_KS_POINTER_REV))
        assertEquals(setOf("fa", "fb", "fbNew"), feedIds(a), "a received b's changes")

        b.syncOk()
        assertEquals(g1, b.generation(), "b goes on in g1")
        assertEquals(setOf("fa", "fb", "fbNew"), feedIds(b))
    }

    /**
     * The pointer's creation never reaches Drive (the connection drops first). The next sync finds no pointer by name
     * and none under the reserved id (404): the pointer is absent, and a replaces its generation as before.
     */
    @Test
    fun aPointerCreationThatNeverReachedDriveIsAbsentByItsReservedId() = slowTest {
        val drive = DriveEmulator()
        val a = driveDevice("a", drive)
        a.db.insertFeed("fa", now = 1)
        drive.dropCreateBeforeServer = { it == pointerName }
        assertIs<Result.Err>(a.repo.sync())
        drive.dropCreateBeforeServer = { false }
        val g1 = a.generation()
        assertNull(drive.fileNamed(pointerName), "no pointer on Drive")
        val pending = assertNotNull(a.state(SYNC_STATE_KS_POINTER_PENDING))

        now += 60_000
        a.syncOk()
        assertTrue(
            drive.requests.any { it.method.value == "GET" && it.url.encodedPath == "/drive/v3/files/${pending.substringBefore(':')}" },
            "the reserved id was asked",
        )
        val g2 = generationOf(drive)
        assertNotEquals(g1, g2, "replaced by a new generation")
        assertEquals(g2, a.generation())
        assertEquals(setOf(StaleCloudFiles.markerName(g1)), markersIn(drive))
        assertNull(a.state(SYNC_STATE_KS_POINTER_PENDING))
        assertEquals(setOf("fa"), feedIds(a))
    }
}
