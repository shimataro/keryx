package works.merc.keryx.app.domain

import works.merc.keryx.app.core.CLOUD_DB_GZ_PATH
import works.merc.keryx.app.core.CLOUD_DB_PATH
import works.merc.keryx.app.core.KS_STALE_GENERATION_GRACE_MS
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.cloudBackupPath
import works.merc.keryx.app.data.cloud.CloudFileEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The pure rules behind deleting cloud files of no current use ("Stale Generations and Archives"). */
class StaleCloudFilesTest {

    private val current = "11111111-1111-1111-1111-111111111111"
    private val old = "22222222-2222-2222-2222-222222222222"
    private val older = "33333333-3333-3333-3333-333333333333"
    private val device = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"

    private val grace = KS_STALE_GENERATION_GRACE_MS

    private fun transport(generation: String, kind: TransportFileKind, createdAt: Long, number: Long = 1) =
        TransportFileName(generation, kind, device, number, createdAt, "0123456789ab").fileName

    private fun bak(createdAt: Long) = cloudBackupPath(createdAt).removePrefix("/")

    /** Entries listed with the server-side age [age] (unknown when `null`). */
    private fun entries(vararg names: String, age: Long? = grace) = names.map { CloudFileEntry(it, "rev-$it", 1, age) }

    private fun marker(generation: String, age: Long? = grace) = CloudFileEntry(StaleCloudFiles.markerName(generation), "m", 0, age)

    // ---- marker names ----

    @Test
    fun aMarkerNameRoundTripsItsGeneration() {
        assertEquals("ks-$old-retired.json", StaleCloudFiles.markerName(old))
        assertEquals(old, StaleCloudFiles.markerGeneration(StaleCloudFiles.markerName(old)))
    }

    @Test
    fun aMarkerIsNotATransportFileName() {
        assertNull(TransportFileName.parse(StaleCloudFiles.markerName(old)))
    }

    @Test
    fun otherNamesAreNotMarkers() {
        assertNull(StaleCloudFiles.markerGeneration("ks-retired.json"))
        assertNull(StaleCloudFiles.markerGeneration("ks--retired.json"))
        assertNull(StaleCloudFiles.markerGeneration("ks-not-a-generation-retired.json"))
        assertNull(StaleCloudFiles.markerGeneration("/ks-$old-retired.json"))
        assertNull(StaleCloudFiles.markerGeneration("ks-$old-retired.json.tmp"))
        assertNull(StaleCloudFiles.markerGeneration(transport(old, TransportFileKind.BASE, 100)))
    }

    // ---- deletable ----

    @Test
    fun aRetiredGenerationsTransportFilesAndANewFormBackupAreDeletable() {
        val oldBase = transport(old, TransportFileKind.BASE, 100)
        val oldDelta = transport(old, TransportFileKind.DELTA, 200, number = 3)
        val backup = bak(1_786_444_200_000L)

        val result = StaleCloudFiles.deletable(entries(oldBase, oldDelta, backup) + marker(old), current)

        assertEquals(listOf(backup, oldBase, oldDelta).sorted(), result)
    }

    @Test
    fun aBackupWithATakenNameSuffixIsDeletable() {
        val suffixed = "keryx-archive-20260811-103000-1.db.gz.bak"
        assertEquals(listOf(suffixed), StaleCloudFiles.deletable(entries(suffixed), current))
    }

    @Test
    fun anOldFormBackupIsNeverDeletable() {
        val names = arrayOf("keryx-20260811-103000.db.gz.bak", "keryx-20260811-103000-1.db.gz.bak")
        assertEquals(emptyList(), StaleCloudFiles.deletable(entries(*names, age = Long.MAX_VALUE), current))
    }

    @Test
    fun anUnmarkedGenerationIsNeverDeletable() {
        val names = arrayOf(transport(older, TransportFileKind.BASE, 0), transport(older, TransportFileKind.DELTA, 0))
        assertEquals(emptyList(), StaleCloudFiles.deletable(entries(*names, age = Long.MAX_VALUE), current))
    }

    @Test
    fun theCurrentGenerationIsNeverDeletableEvenWithAMarker() {
        val names = arrayOf(
            transport(current, TransportFileKind.BASE, 100),
            transport(current, TransportFileKind.DELTA, 100, number = 7),
        )
        assertEquals(emptyList(), StaleCloudFiles.deletable(entries(*names) + marker(current, Long.MAX_VALUE), current))
    }

    @Test
    fun thePointerTheStubTheMarkerAndForeignNamesAreNeverDeletable() {
        val names = arrayOf(
            SYNC_POINTER_PATH.removePrefix("/"),
            CLOUD_DB_GZ_PATH.removePrefix("/"),
            CLOUD_DB_PATH.removePrefix("/"),
            "notes.txt",
            "keryx-archive-20260811-103000.db.gz.bak.txt",
            "keryx-archive-20260231-103000.db.gz.bak",
            "/" + transport(old, TransportFileKind.BASE, 100),
            transport(old, TransportFileKind.BASE, 100) + ".tmp",
            "ks-not-a-generation-b-x-1-1-0123456789ab.db.gz",
        )
        assertEquals(emptyList(), StaleCloudFiles.deletable(entries(*names, age = Long.MAX_VALUE) + marker(old), current))
    }

    @Test
    fun aNameListedTwiceIsDeletedOnce() {
        val name = transport(old, TransportFileKind.BASE, 100)
        val listed = listOf(CloudFileEntry(name, "r1", 1, grace), CloudFileEntry(name, "r1-dup", 2, grace), marker(old))
        assertEquals(listOf(name), StaleCloudFiles.deletable(listed, current))
    }

    @Test
    fun nothingIsDeletableWhileTwoPointersOfDifferentRevisionsAreListed() {
        val base = transport(old, TransportFileKind.BASE, 100)
        val pointer = SYNC_POINTER_PATH.removePrefix("/")
        val listed = entries(base, age = grace) + marker(old)
        assertEquals(listOf(base), StaleCloudFiles.deletable(listed + CloudFileEntry(pointer, "p1", 1, 0), current), "one pointer")
        assertEquals(
            listOf(base),
            StaleCloudFiles.deletable(listed + CloudFileEntry(pointer, "p1", 1, 0) + CloudFileEntry(pointer, "p1", 1, 0), current),
            "the same pointer listed twice",
        )
        assertEquals(
            emptyList(),
            StaleCloudFiles.deletable(listed + CloudFileEntry(pointer, "p1", 1, 0) + CloudFileEntry(pointer, "p2", 1, 0), current),
            "two pointers",
        )
    }

    @Test
    fun theGracePeriodIsCountedByTheServerClock() {
        val base = transport(old, TransportFileKind.BASE, 100)
        assertEquals(listOf(base), StaleCloudFiles.deletable(entries(base, age = null) + marker(old, grace), current), "exactly the grace period")
        assertEquals(emptyList(), StaleCloudFiles.deletable(entries(base) + marker(old, grace - 1), current), "a millisecond short")
        val backup = bak(0)
        assertEquals(listOf(backup), StaleCloudFiles.deletable(entries(backup, age = grace), current))
        assertEquals(emptyList(), StaleCloudFiles.deletable(entries(backup, age = grace - 1), current))
    }

    @Test
    fun anUnknownServerAgeIsNotOldEnough() {
        val base = transport(old, TransportFileKind.BASE, 100)
        assertEquals(emptyList(), StaleCloudFiles.deletable(entries(base) + marker(old, null), current))
        assertEquals(emptyList(), StaleCloudFiles.deletable(entries(bak(0), age = null), current))
    }

    @Test
    fun theOlderOfTwoMarkersDatesTheRetirement() {
        val base = transport(old, TransportFileKind.BASE, 100)
        val listed = entries(base) + marker(old, 1) + marker(old, grace) + marker(old, null)
        assertEquals(listOf(base), StaleCloudFiles.deletable(listed, current))
    }

    @Test
    fun deletableIsSortedAndCapped() {
        val names = (1..5).map { transport(old, TransportFileKind.DELTA, 100, number = it.toLong()) }
        val result = StaleCloudFiles.deletable(entries(*names.reversed().toTypedArray()) + marker(old), current, limit = 3)
        assertEquals(names.sorted().take(3), result)
    }
}
