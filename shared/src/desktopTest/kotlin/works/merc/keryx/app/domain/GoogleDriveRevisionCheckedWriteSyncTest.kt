package works.merc.keryx.app.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.data.cloud.DriveEmulator
import works.merc.keryx.app.data.cloud.GoogleDriveStorage
import works.merc.keryx.app.insertFeed

/**
 * A revision-checked pointer write on Google Drive while `files.list` misses the pointer, end to end through the real
 * [GoogleDriveStorage] against [DriveEmulator]: the write reads the file its expected revision names by id and updates
 * it, rather than creating a second pointer next to it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class GoogleDriveRevisionCheckedWriteSyncTest : StaleCloudFilesSyncTestBase() {

    private val pointerName = SYNC_POINTER_PATH.removePrefix("/")

    private fun TestScope.driveDevice(label: String, drive: DriveEmulator): SyncDevice =
        SyncDevice(label, GoogleDriveStorage(drive.client(), accessTokenProvider = { Result.Ok("tok") }), clock, backgroundScope, ids)
            .also { devices += it }

    private fun generationOf(drive: DriveEmulator): String =
        (SyncPointer.parse(checkNotNull(drive.fileNamed(pointerName)).content.decodeToString()) as Result.Ok).value.generation

    /**
     * The pointer names g1, which a retirement marker marks, and `files.list` misses the pointer throughout a's sync. a
     * finds the pointer by its known revision, sees the marker, and self-repairs: its pointer write updates the one
     * pointer file in place, so Drive still holds exactly one, naming a's new generation, which b then joins.
     */
    @Test
    fun aSelfRepairWhileTheListingMissesThePointerUpdatesTheOnePointerFile() = slowTest {
        val drive = DriveEmulator()
        val a = driveDevice("a", drive)
        val b = driveDevice("b", drive)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        val g1 = generationOf(drive)
        val pointerId = checkNotNull(drive.fileNamed(pointerName)).id
        drive.files["marker-g1"] = DriveEmulator.DriveFile("marker-g1", StaleCloudFiles.markerName(g1), 1, "{}".encodeToByteArray())
        drive.hideFromListings(pointerName, Int.MAX_VALUE)

        now += 60_000
        a.syncOk()

        val pointers = drive.files.values.filter { it.name == pointerName }
        assertEquals(listOf(pointerId), pointers.map { it.id }, "one pointer file, updated in place")
        val g2 = generationOf(drive)
        assertNotEquals(g1, g2, "the self-repair replaced g1")
        assertEquals(g2, a.generation())

        drive.hideFromListings(pointerName, 0)
        b.syncOk()
        assertEquals(g2, b.generation())
        assertEquals(setOf("fa", "fb"), feedIds(b))
    }

    /**
     * `files.list` misses the pointer throughout a's reset. The reset looks the pointer up by the revision a knows, as a
     * sync does, and replaces it in place — Drive still holds exactly one pointer file, naming the reset's generation —
     * and marks g1, the generation it replaced, which b then leaves for the reset's.
     */
    @Test
    fun aResetWhileTheListingMissesThePointerReplacesItInPlaceAndMarks() = slowTest {
        val drive = DriveEmulator()
        val a = driveDevice("a", drive)
        val b = driveDevice("b", drive)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        val g1 = generationOf(drive)
        val pointerId = checkNotNull(drive.fileNamed(pointerName)).id
        drive.hideFromListings(pointerName, Int.MAX_VALUE)

        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())

        val pointers = drive.files.values.filter { it.name == pointerName }
        assertEquals(listOf(pointerId), pointers.map { it.id }, "one pointer file, replaced in place")
        val g2 = generationOf(drive)
        assertNotEquals(g1, g2, "the reset replaced g1")
        assertEquals(g2, a.generation())
        val names = drive.files.values.map { it.name }
        assertTrue(StaleCloudFiles.markerName(g1, g2) in names, "g1 is marked by the reset: $names")

        drive.hideFromListings(pointerName, 0)
        b.syncOk()
        assertEquals(g2, b.generation())
        assertEquals(setOf("fa", "fb"), feedIds(b))
    }

    /**
     * Drive holds a second pointer file with a larger id (a creation that lost the race and whose cleanup failed), and
     * g1, retired by a's reset, is long past its 30 days. While the listing shows both pointers no stale file is deleted;
     * a's sync deletes the duplicate — keeping the pointer every device reads — so its next sync deletes g1's files.
     */
    @Test
    fun aDuplicatePointerWithTheLargerIdIsDeletedAndStaleDeletionResumes() = slowTest {
        val drive = DriveEmulator()
        val a = driveDevice("a", drive)
        val b = driveDevice("b", drive)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        val g1 = generationOf(drive)
        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g2 = generationOf(drive)
        assertNotEquals(g1, g2)
        b.syncOk()
        assertEquals(g2, b.generation())
        val pointerId = checkNotNull(drive.fileNamed(pointerName)).id
        val duplicateId = "id999999"
        drive.files[duplicateId] = DriveEmulator.DriveFile(duplicateId, pointerName, 1, SyncPointer.encode(g2).encodeToByteArray())
        val g1Files = drive.files.values.filter { it.name.startsWith("ks-$g1-") && !it.name.endsWith("-retired.json") }.map { it.name }
        assertTrue(g1Files.isNotEmpty())
        // Every file is long past 30 days by the server's clock.
        drive.listingDate = "Sat, 01 Jan 2028 00:00:00 GMT"

        now += 60_000
        a.syncOk()
        assertEquals(listOf(pointerId), drive.files.values.filter { it.name == pointerName }.map { it.id }, "the duplicate is deleted")
        val names = drive.files.values.map { it.name }
        assertTrue(names.containsAll(g1Files), "nothing stale is deleted while the listing shows two pointers: $names")

        now += 60_000
        a.syncOk()
        val after = drive.files.values.map { it.name }
        assertTrue(after.none { it in g1Files }, "stale deletion resumes once one pointer is listed: $after")
        assertEquals(g2, generationOf(drive))
        b.syncOk()
        assertEquals(g2, b.generation())
        assertEquals(setOf("fa", "fb"), feedIds(b))
    }
}
