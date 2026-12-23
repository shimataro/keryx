package works.merc.keryx.app.domain

import works.merc.keryx.app.core.CLOUD_DB_GZ_PATH
import works.merc.keryx.app.core.CLOUD_DB_PATH
import works.merc.keryx.app.core.KS_STALE_GENERATION_GRACE_MS
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SyncFileNames
import works.merc.keryx.app.core.cloudBackupPath
import works.merc.keryx.app.data.cloud.CloudFileEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The pure rules behind deleting cloud files of no current use ("Stale Generations and Archives"). */
class StaleCloudFilesTest {

    private val current = "11111111-1111-1111-1111-111111111111"
    private val old = "22222222-2222-2222-2222-222222222222"
    private val older = "33333333-3333-3333-3333-333333333333"
    private val device = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"

    private val grace = KS_STALE_GENERATION_GRACE_MS

    private fun transport(generation: String, kind: TransportFileKind, createdAt: Long, number: Long = 1) =
        TransportFileName(generation, kind, device, number, createdAt, "0123456789ab").fileName

    private val archiveId = "44444444-4444-4444-4444-444444444444"

    private fun bak(createdAt: Long, id: String = archiveId) = cloudBackupPath(createdAt, id).removePrefix("/")

    /** Entries listed with the server-side age [age] (unknown when `null`). */
    private fun entries(vararg names: String, age: Long? = grace) = names.map { CloudFileEntry(it, "rev-$it", 1, age) }

    private fun marker(generation: String, age: Long? = grace) = CloudFileEntry(StaleCloudFiles.markerName(generation), "m", 0, age)

    /** A transport file of this build's form: a 32-digit hash. */
    private fun transport4(generation: String, kind: TransportFileKind, createdAt: Long, number: Long = 1) =
        TransportFileName(generation, kind, device, number, createdAt, "0123456789abcdef0123456789abcdef").fileName

    /** The name of the marker an earlier build places: the fixed form, or a reset's naming [replacedBy]. */
    private fun earlierMarkerName(generation: String, replacedBy: String? = null) =
        if (replacedBy == null) "ks-$generation-retired.json" else "ks-$generation-$replacedBy-retired.json"

    private fun earlierMarker(generation: String, replacedBy: String? = null, age: Long? = grace) =
        CloudFileEntry(earlierMarkerName(generation, replacedBy), "e-${replacedBy ?: "m"}", 0, age)

    /** The revision of the pointer this sync holds, and the name the pointer is listed under. */
    private val pointerRev = "p1"
    private val pointerName = SYNC_POINTER_PATH.removePrefix("/")

    /** The pointer listed at [rev], [age] old by the server's clock (unknown when `null`). */
    private fun pointer(rev: String = pointerRev, age: Long? = grace) = CloudFileEntry(pointerName, rev, 1, age)

    /**
     * [StaleCloudFiles.deletable] on [listed] plus a pointer at [pointerRev] that has stood the grace period, so a
     * case about the markers or the archives is not decided by the pointer's age.
     */
    private fun deletableSettled(listed: List<CloudFileEntry>, limit: Int? = null): List<String> =
        if (limit == null) {
            StaleCloudFiles.deletable(listed + pointer(), current, pointerRev)
        } else {
            StaleCloudFiles.deletable(listed + pointer(), current, pointerRev, limit)
        }

    /** The marker a reset that replaced [generation] by [replacedBy] places. */
    private fun resetMarker(generation: String, replacedBy: String, age: Long? = grace) =
        CloudFileEntry(StaleCloudFiles.markerName(generation, replacedBy), "m-$replacedBy", 0, age)

    // ---- isRetiredIn ----

    @Test
    fun aGenerationIsRetiredInAListingThatShowsItsMarkerOfEitherForm() {
        assertTrue(StaleCloudFiles.isRetiredIn(listOf(marker(old)), old), "the fixed form")
        assertTrue(StaleCloudFiles.isRetiredIn(listOf(resetMarker(old, current)), old), "a reset's form")
        assertTrue(StaleCloudFiles.isRetiredIn(entries(transport(old, TransportFileKind.BASE, 1)) + resetMarker(old, current, age = null), old), "whatever its age")
    }

    @Test
    fun aGenerationIsNotRetiredByAnotherGenerationsMarkerOrWithoutOne() {
        assertFalse(StaleCloudFiles.isRetiredIn(listOf(marker(older), resetMarker(older, old)), old), "markers of another generation, one naming it as the replacement")
        assertFalse(StaleCloudFiles.isRetiredIn(entries(transport(old, TransportFileKind.BASE, 1), bak(0)) + pointer(), old), "no marker")
        assertFalse(StaleCloudFiles.isRetiredIn(emptyList(), old), "an empty listing")
    }

    // ---- marker names ----

    @Test
    fun aMarkerNameRoundTripsItsGeneration() {
        assertEquals("ks-$old-v4-retired.json", StaleCloudFiles.markerName(old))
        assertEquals(old, StaleCloudFiles.markerGeneration(StaleCloudFiles.markerName(old)))
    }

    @Test
    fun aResetMarkerNameRoundTripsTheGenerationItRetires() {
        assertEquals("ks-$old-$current-v4-retired.json", StaleCloudFiles.markerName(old, current))
        assertEquals(old, StaleCloudFiles.markerGeneration(StaleCloudFiles.markerName(old, current)))
    }

    @Test
    fun anEarlierBuildsMarkerNamesItsGenerationButIsNotOfThisBuildsForm() {
        for (name in listOf(earlierMarkerName(old), earlierMarkerName(old, current))) {
            assertEquals(old, StaleCloudFiles.markerGeneration(name), name)
            assertFalse(SyncFileNames.isCurrentFormMarker(name), name)
        }
        assertTrue(SyncFileNames.isCurrentFormMarker(StaleCloudFiles.markerName(old)))
        assertTrue(SyncFileNames.isCurrentFormMarker(StaleCloudFiles.markerName(old, current)))
        assertFalse(SyncFileNames.isCurrentFormMarker(transport(old, TransportFileKind.BASE, 100)))
    }

    @Test
    fun aMarkerIsNotATransportFileName() {
        assertNull(TransportFileName.parse(StaleCloudFiles.markerName(old)))
        assertNull(TransportFileName.parse(StaleCloudFiles.markerName(old, current)))
    }

    @Test
    fun aMarkerNameRejectsIdsThatAreNotUuids() {
        assertFailsWith<IllegalArgumentException> { StaleCloudFiles.markerName("not-a-generation") }
        assertFailsWith<IllegalArgumentException> { StaleCloudFiles.markerName(old, "not-a-generation") }
        assertFailsWith<IllegalArgumentException> { StaleCloudFiles.markerName(device.uppercase(), current) }
    }

    @Test
    fun otherNamesAreNotMarkers() {
        assertNull(StaleCloudFiles.markerGeneration("ks-retired.json"))
        assertNull(StaleCloudFiles.markerGeneration("ks--retired.json"))
        assertNull(StaleCloudFiles.markerGeneration("ks-not-a-generation-retired.json"))
        assertNull(StaleCloudFiles.markerGeneration("/ks-$old-retired.json"))
        assertNull(StaleCloudFiles.markerGeneration("ks-$old-retired.json.tmp"))
        assertNull(StaleCloudFiles.markerGeneration(transport(old, TransportFileKind.BASE, 100)))
        assertNull(StaleCloudFiles.markerGeneration("ks-$old-x-retired.json"))
        assertNull(StaleCloudFiles.markerGeneration("ks-$old-${device.uppercase()}-retired.json"))
        assertNull(StaleCloudFiles.markerGeneration("ks-$old$current-retired.json"))
        assertNull(StaleCloudFiles.markerGeneration("ks-$old-$current-$older-retired.json"))
        assertNull(StaleCloudFiles.markerGeneration("ks-$old--$current-retired.json"))
        assertNull(StaleCloudFiles.markerGeneration("ks-$old-v4-$current-retired.json"))
        assertNull(StaleCloudFiles.markerGeneration("ks-$old-v4-v4-retired.json"))
        assertNull(StaleCloudFiles.markerGeneration("ks-$old-v5-retired.json"))
    }

    // ---- deletable ----

    @Test
    fun aRetiredGenerationsTransportFilesAndANewFormBackupAreDeletable() {
        val oldBase = transport(old, TransportFileKind.BASE, 100)
        val oldDelta = transport(old, TransportFileKind.DELTA, 200, number = 3)
        val backup = bak(1_786_444_200_000L)

        val result = deletableSettled(entries(oldBase, oldDelta, backup) + marker(old))

        assertEquals(listOf(backup, oldBase, oldDelta).sorted(), result)
    }

    @Test
    fun anEarlierBuildsMarkerLetsOnlyItsFormatsFilesGo() {
        val earlierBase = transport(old, TransportFileKind.BASE, 100)
        val base = transport4(old, TransportFileKind.BASE, 100)
        val delta = transport4(old, TransportFileKind.DELTA, 200, number = 3)
        val listed = entries(earlierBase, base, delta)

        for (marker in listOf(earlierMarker(old), earlierMarker(old, current))) {
            assertEquals(listOf(earlierBase), deletableSettled(listed + marker), "${marker.name}: no format-4 file goes")
            assertFalse(StaleCloudFiles.generationMayGo(listed + marker + pointer(), old, current, pointerRev), marker.name)
            assertTrue(StaleCloudFiles.isRetiredIn(listed + marker, old), "${marker.name} still sets off a self-repair")
        }
        assertEquals(listOf(earlierBase, base, delta).sorted(), deletableSettled(listed + earlierMarker(old) + marker(old)), "with this build's marker too")
        assertTrue(StaleCloudFiles.generationMayGo(listed + earlierMarker(old) + marker(old) + pointer(), old, current, pointerRev))
        assertTrue(StaleCloudFiles.generationMayGo(listed + resetMarker(old, current) + pointer(), old, current, pointerRev), "a reset's of this build's form")
    }

    @Test
    fun aYoungerEarlierMarkerStillHoldsAGenerationThisBuildMarked() {
        val base = transport4(old, TransportFileKind.BASE, 100)
        val listed = entries(base) + marker(old) + earlierMarker(old, age = grace - 1)
        assertEquals(emptyList(), deletableSettled(listed), "the newest marker of any form dates the retirement")
        assertFalse(StaleCloudFiles.generationMayGo(listed + pointer(), old, current, pointerRev))
    }

    @Test
    fun aNewFormBackupWithoutAnIdIsNeverDeletable() {
        val names = arrayOf("keryx-archive-20260811-103000.db.gz.bak", "keryx-archive-20260811-103000-1.db.gz.bak")
        assertEquals(emptyList(), deletableSettled(entries(*names, age = Long.MAX_VALUE)))
    }

    @Test
    fun anOldFormBackupIsNeverDeletable() {
        val names = arrayOf("keryx-20260811-103000.db.gz.bak", "keryx-20260811-103000-1.db.gz.bak")
        assertEquals(emptyList(), deletableSettled(entries(*names, age = Long.MAX_VALUE)))
    }

    @Test
    fun anUnmarkedGenerationIsNeverDeletable() {
        val names = arrayOf(transport(older, TransportFileKind.BASE, 0), transport(older, TransportFileKind.DELTA, 0))
        assertEquals(emptyList(), deletableSettled(entries(*names, age = Long.MAX_VALUE)))
    }

    @Test
    fun theCurrentGenerationIsNeverDeletableEvenWithAMarker() {
        val names = arrayOf(
            transport(current, TransportFileKind.BASE, 100),
            transport(current, TransportFileKind.DELTA, 100, number = 7),
        )
        assertEquals(emptyList(), deletableSettled(entries(*names) + marker(current, Long.MAX_VALUE)))
    }

    @Test
    fun thePointerTheStubTheMarkerAndForeignNamesAreNeverDeletable() {
        // The pointer itself comes from deletableSettled, listed at the revision this sync holds.
        val names = arrayOf(
            CLOUD_DB_GZ_PATH.removePrefix("/"),
            CLOUD_DB_PATH.removePrefix("/"),
            "notes.txt",
            "keryx-archive-20260811-103000.db.gz.bak.txt",
            "/" + transport(old, TransportFileKind.BASE, 100),
            transport(old, TransportFileKind.BASE, 100) + ".tmp",
            "ks-not-a-generation-b-x-1-1-0123456789ab.db.gz",
        )
        assertEquals(emptyList(), deletableSettled(entries(*names, age = Long.MAX_VALUE) + marker(old)))
    }

    @Test
    fun aNameListedTwiceIsDeletedOnce() {
        val name = transport(old, TransportFileKind.BASE, 100)
        val listed = listOf(CloudFileEntry(name, "r1", 1, grace), CloudFileEntry(name, "r1-dup", 2, grace), marker(old))
        assertEquals(listOf(name), deletableSettled(listed))
    }

    @Test
    fun anArchiveSharingItsNameWithAYoungerOneIsKept() {
        val name = bak(0)
        val listed = listOf(CloudFileEntry(name, "old", 1, grace), CloudFileEntry(name, "young", 1, grace - 1))
        assertEquals(emptyList(), deletableSettled(listed), "deleting by path would take the young one too")
        assertEquals(emptyList(), deletableSettled(listed.reversed()), "whichever is listed first")
    }

    @Test
    fun twoOldArchivesOfOneNameAreDeletedOnce() {
        val name = bak(0)
        val listed = listOf(CloudFileEntry(name, "a", 1, grace), CloudFileEntry(name, "b", 1, grace + 1))
        assertEquals(listOf(name), deletableSettled(listed))
    }

    @Test
    fun anArchiveSharingItsNameWithOneOfUnknownAgeIsKept() {
        val name = bak(0)
        val listed = listOf(CloudFileEntry(name, "a", 1, grace), CloudFileEntry(name, "b", 1, null))
        assertEquals(emptyList(), deletableSettled(listed))
    }

    @Test
    fun nothingIsDeletableWhileTwoPointersOfDifferentRevisionsAreListed() {
        val base = transport(old, TransportFileKind.BASE, 100)
        val backup = bak(0)
        val listed = entries(base, backup, age = grace) + marker(old)
        assertEquals(
            listOf(backup, base).sorted(),
            StaleCloudFiles.deletable(listed + pointer(), current, pointerRev),
            "one pointer",
        )
        assertEquals(
            listOf(backup, base).sorted(),
            StaleCloudFiles.deletable(listed + pointer() + pointer(), current, pointerRev),
            "the same pointer listed twice",
        )
        assertEquals(
            emptyList(),
            StaleCloudFiles.deletable(listed + pointer() + pointer(rev = "p2"), current, pointerRev),
            "two pointers",
        )
    }

    @Test
    fun theGracePeriodIsCountedByTheServerClock() {
        val base = transport(old, TransportFileKind.BASE, 100)
        assertEquals(listOf(base), deletableSettled(entries(base, age = null) + marker(old, grace)), "exactly the grace period")
        assertEquals(emptyList(), deletableSettled(entries(base) + marker(old, grace - 1)), "a millisecond short")
        val backup = bak(0)
        assertEquals(listOf(backup), deletableSettled(entries(backup, age = grace)))
        assertEquals(emptyList(), deletableSettled(entries(backup, age = grace - 1)))
    }

    @Test
    fun anUnknownServerAgeIsNotOldEnough() {
        val base = transport(old, TransportFileKind.BASE, 100)
        assertEquals(emptyList(), deletableSettled(entries(base) + marker(old, null)))
        assertEquals(emptyList(), deletableSettled(entries(bak(0), age = null)))
    }

    @Test
    fun theNewestMarkerDatesTheRetirement() {
        val base = transport(old, TransportFileKind.BASE, 100)
        assertEquals(
            emptyList(),
            deletableSettled(entries(base) + marker(old, 2 * grace) + resetMarker(old, current, grace - 1)),
            "an old marker and a reset's newer one: the newer one decides",
        )
        assertEquals(
            listOf(base),
            deletableSettled(entries(base) + marker(old, 2 * grace) + resetMarker(old, current, grace)),
        )
        assertEquals(
            emptyList(),
            deletableSettled(entries(base) + resetMarker(old, older, 3 * grace) + resetMarker(old, current, 1)),
            "two resets: the later one decides",
        )
    }

    @Test
    fun aMarkerOfUnknownAgeKeepsItsGeneration() {
        val base = transport(old, TransportFileKind.BASE, 100)
        assertEquals(emptyList(), deletableSettled(entries(base) + marker(old, 2 * grace) + resetMarker(old, current, null)))
        assertEquals(emptyList(), deletableSettled(entries(base) + resetMarker(old, current, null) + marker(old, 2 * grace)))
        assertEquals(emptyList(), deletableSettled(entries(base) + marker(old, grace) + marker(old, null)), "Drive listing one name twice")
    }

    @Test
    fun aGenerationWithOnlyAResetsMarkerIsDeletable() {
        val base = transport(old, TransportFileKind.BASE, 100)
        assertEquals(listOf(base), deletableSettled(entries(base) + resetMarker(old, current)))
    }

    // ---- the pointer's age ----

    @Test
    fun anOldMarkerDoesNotDateARetirementTheYoungPointerPostdates() {
        // A generation made current again with its old marker in place, then replaced by a reset whose own marker
        // has not arrived: the listing shows only the old marker, and the pointer the reset just wrote.
        val base = transport(old, TransportFileKind.BASE, 100)
        val listed = entries(base) + marker(old, 2 * grace)
        assertEquals(emptyList(), StaleCloudFiles.deletable(listed + pointer(age = 0), current, pointerRev))
        assertEquals(listOf(base), StaleCloudFiles.deletable(listed + pointer(age = grace), current, pointerRev))
    }

    @Test
    fun thePointersGracePeriodIsCountedByTheServerClock() {
        val base = transport(old, TransportFileKind.BASE, 100)
        val listed = entries(base, age = null) + marker(old, 2 * grace)
        assertEquals(listOf(base), StaleCloudFiles.deletable(listed + pointer(age = grace), current, pointerRev), "exactly the grace period")
        assertEquals(emptyList(), StaleCloudFiles.deletable(listed + pointer(age = grace - 1), current, pointerRev), "a millisecond short")
    }

    @Test
    fun aPointerOfUnknownAgeKeepsEveryGeneration() {
        val base = transport(old, TransportFileKind.BASE, 100)
        val listed = entries(base) + marker(old, 2 * grace)
        assertEquals(emptyList(), StaleCloudFiles.deletable(listed + pointer(age = null), current, pointerRev))
        assertEquals(
            emptyList(),
            StaleCloudFiles.deletable(listed + pointer(age = 2 * grace) + pointer(age = null), current, pointerRev),
            "Drive listing the pointer twice, one entry of unknown age",
        )
        assertEquals(
            emptyList(),
            StaleCloudFiles.deletable(listed + pointer(age = 2 * grace) + pointer(age = grace - 1), current, pointerRev),
            "Drive listing the pointer twice, one entry too young",
        )
    }

    @Test
    fun aPointerListedAtAnotherRevisionKeepsEveryGeneration() {
        // A lagging listing can still show the pointer as it was before the write this sync read, with that
        // older write's age.
        val base = transport(old, TransportFileKind.BASE, 100)
        val listed = entries(base) + marker(old, 2 * grace)
        assertEquals(emptyList(), StaleCloudFiles.deletable(listed + pointer(rev = "p0", age = 2 * grace), current, pointerRev))
    }

    @Test
    fun aPointerMissingFromTheListingKeepsEveryGeneration() {
        val base = transport(old, TransportFileKind.BASE, 100)
        assertEquals(emptyList(), StaleCloudFiles.deletable(entries(base) + marker(old, 2 * grace), current, pointerRev))
    }

    @Test
    fun noPointerRevisionKeepsEveryGeneration() {
        val base = transport(old, TransportFileKind.BASE, 100)
        val listed = entries(base) + marker(old, 2 * grace) + pointer(age = 2 * grace)
        assertEquals(emptyList(), StaleCloudFiles.deletable(listed, current, pointerRev = null))
    }

    @Test
    fun anArchiveGoesByItsOwnAgeWhateverThePointer() {
        val backup = bak(0)
        val listed = entries(backup, age = grace)
        assertEquals(listOf(backup), StaleCloudFiles.deletable(listed + pointer(age = 0), current, pointerRev), "a young pointer")
        assertEquals(listOf(backup), StaleCloudFiles.deletable(listed + pointer(age = null), current, pointerRev), "a pointer of unknown age")
        assertEquals(listOf(backup), StaleCloudFiles.deletable(listed + pointer(rev = "p0"), current, pointerRev), "another revision")
        assertEquals(listOf(backup), StaleCloudFiles.deletable(listed, current, pointerRev), "no pointer listed")
        assertEquals(listOf(backup), StaleCloudFiles.deletable(listed, current, pointerRev = null), "no pointer revision")
    }

    @Test
    fun deletableIsSortedAndCapped() {
        val names = (1..5).map { transport(old, TransportFileKind.DELTA, 100, number = it.toLong()) }
        val result = deletableSettled(entries(*names.reversed().toTypedArray()) + marker(old), limit = 3)
        assertEquals(names.sorted().take(3), result)
    }

    /** [StaleCloudFiles.deletable] on five settled names of a retired generation, going on after [after]. */
    /** The newest marker decides, one of unknown age could be it, and the current generation is judged like any other. */
    @Test
    fun aGenerationIsRetiredForTheGracePeriodOnceItsNewestMarkerIs() {
        assertFalse(StaleCloudFiles.retiredForGracePeriod(emptyList(), old))
        assertTrue(StaleCloudFiles.retiredForGracePeriod(listOf(marker(old)), old))
        assertFalse(StaleCloudFiles.retiredForGracePeriod(listOf(marker(old)), current))
        assertFalse(StaleCloudFiles.retiredForGracePeriod(listOf(marker(old, age = grace - 1)), old))
        assertFalse(StaleCloudFiles.retiredForGracePeriod(listOf(marker(old), resetMarker(old, current, age = grace - 1)), old))
        assertFalse(StaleCloudFiles.retiredForGracePeriod(listOf(marker(old), resetMarker(old, current, age = null)), old))
        assertTrue(StaleCloudFiles.retiredForGracePeriod(listOf(receipt(old, current)), old))
    }

    private fun deletableAfter(names: List<String>, after: String?, limit: Int = 3): List<String> =
        StaleCloudFiles.deletable(entries(*names.toTypedArray()) + marker(old) + pointer(), current, pointerRev, limit, after)

    private val fiveNames = (1..5).map { transport(old, TransportFileKind.DELTA, 100, number = it.toLong()) }.sorted()

    @Test
    fun deletableStartsAtTheStartWithNoNameToGoOnFrom() {
        assertEquals(fiveNames.take(3), deletableAfter(fiveNames, after = null))
    }

    @Test
    fun deletableGoesOnAfterTheNameLastTriedAndWrapsAround() {
        assertEquals(listOf(fiveNames[2], fiveNames[3], fiveNames[4]), deletableAfter(fiveNames, after = fiveNames[1]), "the middle")
        assertEquals(listOf(fiveNames[4], fiveNames[0], fiveNames[1]), deletableAfter(fiveNames, after = fiveNames[3]), "wrapping")
        assertEquals(
            listOf(fiveNames[4], fiveNames[0], fiveNames[1], fiveNames[2], fiveNames[3]),
            deletableAfter(fiveNames, after = fiveNames[3], limit = 10),
            "every name once, under a cap that does not bind",
        )
    }

    @Test
    fun deletableGoesOnFromANameNoLongerAmongThem() {
        val between = fiveNames[2] + "~" // sorts after fiveNames[2] and before fiveNames[3]
        assertEquals(listOf(fiveNames[3], fiveNames[4], fiveNames[0]), deletableAfter(fiveNames, after = between), "between two")
        assertEquals(fiveNames.take(3), deletableAfter(fiveNames, after = ""), "before every name")
        assertEquals(fiveNames.take(3), deletableAfter(fiveNames, after = "\uFFFF"), "after every name")
        assertEquals(
            listOf(fiveNames[3], fiveNames[4], fiveNames[0]),
            deletableAfter(fiveNames - fiveNames[2], after = fiveNames[2]),
            "the name tried was deleted",
        )
    }

    // ---- generationMayGo and keep ----

    @Test
    fun aGenerationMayGoOnlyOnceItsMarkerAndThePointerAreOldEnough() {
        val listed = entries(transport(old, TransportFileKind.BASE, 100)) + marker(old)
        assertTrue(StaleCloudFiles.generationMayGo(listed + pointer(), old, current, pointerRev))
        assertFalse(StaleCloudFiles.generationMayGo(entries(transport(old, TransportFileKind.BASE, 100)) + marker(old, age = grace - 1) + pointer(), old, current, pointerRev), "a young marker")
        assertFalse(StaleCloudFiles.generationMayGo(listed + pointer(age = grace - 1), old, current, pointerRev), "a young pointer")
        assertFalse(StaleCloudFiles.generationMayGo(entries(transport(old, TransportFileKind.BASE, 100)) + pointer(), old, current, pointerRev), "no marker listed (yet)")
        assertFalse(StaleCloudFiles.generationMayGo(listed + pointer() + pointer(rev = "p2"), old, current, pointerRev), "two pointers")
        assertFalse(StaleCloudFiles.generationMayGo(listed + marker(current) + pointer(), current, current, pointerRev), "the current generation")
    }

    @Test
    fun aKeptGenerationKeepsItsTransportFilesWhileOthersAndArchivesGo() {
        val oldBase = transport(old, TransportFileKind.BASE, 100)
        val olderBase = transport(older, TransportFileKind.BASE, 100)
        val backup = bak(1_786_444_200_000L)
        val listed = entries(oldBase, olderBase, backup) + marker(old) + marker(older) + pointer()

        val result = StaleCloudFiles.deletable(listed, current, pointerRev, keep = setOf(old))

        assertEquals(listOf(backup, olderBase).sorted(), result)
        assertTrue(StaleCloudFiles.generationMayGo(listed, old, current, pointerRev), "keep does not change whether it may go")
    }

    // ---- receipt markers ----

    private val other = "55555555-5555-5555-5555-555555555555"

    private fun receipt(generation: String, into: String, files: Set<String> = emptySet(), age: Long? = grace) =
        CloudFileEntry(StaleCloudFiles.receiptMarkerName(generation, into, files), "r-$into-${files.size}", 0, age)

    @Test
    fun aReceiptMarkerNameRoundTripsAndIsOursButNoRetirementMarker() {
        val files = setOf("b", "a")
        val name = StaleCloudFiles.receiptMarkerName(old, current, files)
        assertTrue(name.startsWith("ks-$old-$current-") && name.endsWith("-v4-received.json"), name)
        val parsed = SyncFileNames.receiptMarker(name)
        assertEquals(old, parsed?.generation)
        assertEquals(current, parsed?.into)
        assertEquals(name, StaleCloudFiles.receiptMarkerName(old, current, listOf("a", "b", "a")), "the same set, the same name")
        assertTrue(name != StaleCloudFiles.receiptMarkerName(old, current, setOf("a")), "another set, another name")
        assertNull(StaleCloudFiles.markerGeneration(name), "an earlier build's pattern, and this build's retirement one, miss it")
        assertNull(TransportFileName.parse(name))
        assertTrue(works.merc.keryx.app.core.isKeryxSyncFileName(name))
        assertNull(SyncFileNames.receiptMarker(StaleCloudFiles.markerName(old, current)))
        assertTrue(StaleCloudFiles.isRetiredIn(listOf(receipt(old, older)), old), "any receipt sets off a self-repair")
    }

    @Test
    fun aReceiptBodyIsTrustedOnlyWhenItsHashIsTheNames() {
        val files = setOf("x", "y")
        val name = StaleCloudFiles.receiptMarkerName(old, current, files)
        assertEquals(files, StaleCloudFiles.receiptFiles(name, StaleCloudFiles.receiptBody(files)))
        assertNull(StaleCloudFiles.receiptFiles(name, StaleCloudFiles.receiptBody(setOf("x"))), "another body")
        assertNull(StaleCloudFiles.receiptFiles(name, ""), "an empty one")
        assertNull(StaleCloudFiles.receiptFiles(StaleCloudFiles.markerName(old), StaleCloudFiles.receiptBody(files)), "no receipt")
    }

    @Test
    fun aReceiptCountsOnlyWhileTheGenerationItNamesIsThePointers() {
        fun counted(entries: List<CloudFileEntry>) = StaleCloudFiles.countedReceipts(entries, current).keys
        assertEquals(setOf(old), counted(listOf(receipt(old, current))), "naming the pointer's generation")
        assertEquals(emptySet(), counted(listOf(receipt(old, other))), "naming a generation with no marker")
        assertEquals(emptySet(), counted(listOf(receipt(old, other), marker(other))), "nor one with a fixed-form marker")
        assertEquals(emptySet(), counted(listOf(receipt(old, other), resetMarker(other, current))), "nor one a reset replaced")
    }

    @Test
    fun aGenerationIsCoveredOnlyOnceTheCountedReceiptsNameEveryListedFile() {
        val base = transport4(old, TransportFileKind.BASE, 1)
        val delta = transport4(old, TransportFileKind.DELTA, 2)
        val partial = receipt(old, current, setOf(base))
        val rest = receipt(old, current, setOf(delta))
        val listed = entries(base, delta)
        fun coverage(receipts: List<CloudFileEntry>, bodies: Map<String, Set<String>?>) = StaleCloudFiles.receiptCoverage(
            listed + receipts,
            StaleCloudFiles.countedReceipts(listed + receipts, current),
            bodies,
        )
        val one = coverage(listOf(partial), mapOf(partial.name to setOf(base)))
        assertTrue(old !in one.covered && old !in one.unknown, "a listed file no receipt names")
        val both = coverage(listOf(partial, rest), mapOf(partial.name to setOf(base), rest.name to setOf(delta)))
        assertTrue(old in both.covered, "two receipts together")
        val unread = coverage(listOf(partial, rest), mapOf(partial.name to setOf(base), rest.name to null))
        assertTrue(old in unread.unknown && old !in unread.covered, "one could not be read")
        val untrusted = coverage(listOf(partial, rest), mapOf(partial.name to setOf(base), rest.name to emptySet()))
        assertTrue(old !in untrusted.covered && old !in untrusted.unknown, "one that cannot be trusted names nothing")
    }

    @Test
    fun aGenerationOnlyAReceiptRetiresGoesOnlyWhileCovered() {
        val files = entries(transport4(old, TransportFileKind.BASE, 1), transport4(old, TransportFileKind.DELTA, 2))
        val listed = files + receipt(old, current) + pointer()
        assertEquals(files.map { it.name }.sorted(), StaleCloudFiles.deletable(listed, current, pointerRev, covered = setOf(old)), "covered and old enough")
        assertTrue(StaleCloudFiles.deletable(listed, current, pointerRev).isEmpty(), "not covered")
        val young = files + receipt(old, current, age = grace - 1) + pointer()
        assertTrue(StaleCloudFiles.deletable(young, current, pointerRev, covered = setOf(old)).isEmpty(), "the receipt is young yet")
        val unknownAge = listed + receipt(old, other, setOf("z"), age = null)
        assertTrue(StaleCloudFiles.deletable(unknownAge, current, pointerRev, covered = setOf(old)).isEmpty(), "a receipt of unknown age could be the newest")
    }

    /**
     * A receipt that does not count — naming a generation the pointer no longer names, which a reset may have discarded
     * with what was sent into it — lets no file go, an earlier format's included: a move from transport format 3
     * retires the generation it left with a receipt, not a marker. A counted receipt covering every file, or a
     * retirement marker of any form, lets those files go as before.
     */
    @Test
    fun aReceiptThatDoesNotCountLetsNoEarlierFormatFileGo() {
        val files = entries(transport(old, TransportFileKind.BASE, 1), transport(old, TransportFileKind.DELTA, 2))
        val names = files.map { it.name }.sorted()
        val uncounted = files + receipt(old, other, files.mapTo(mutableSetOf()) { it.name }) + pointer()
        assertTrue(StaleCloudFiles.deletable(uncounted, current, pointerRev).isEmpty(), "only a receipt that does not count")
        assertFalse(StaleCloudFiles.generationMayGo(uncounted, old, current, pointerRev))
        val counted = files + receipt(old, current, files.mapTo(mutableSetOf()) { it.name }) + pointer()
        assertEquals(names, StaleCloudFiles.deletable(counted, current, pointerRev, covered = setOf(old)), "a counted receipt covering them")
        assertEquals(names, StaleCloudFiles.deletable(uncounted + earlierMarker(old), current, pointerRev), "an earlier build's marker")
    }

    // ---- receiptParts ----

    /** The UTF-8 size of [part]'s receipt body. */
    private fun bodyBytes(part: Set<String>): Long = StaleCloudFiles.receiptBody(part).encodeToByteArray().size.toLong()

    @Test
    fun receiptPartsKeepEveryBodyWithinTheLimitAndTogetherNameEveryFile() {
        val files = (1L..40L).map { transport4(old, TransportFileKind.DELTA, it, number = it) }.toSet()
        val limit = bodyBytes(files) / 4
        val parts = StaleCloudFiles.receiptParts(files, limit)
        assertTrue(parts.size > 1, "split: ${parts.size}")
        parts.forEach { assertTrue(bodyBytes(it) <= limit, "a body of ${bodyBytes(it)} over $limit") }
        parts.forEach { assertTrue(it.isNotEmpty(), "no empty part") }
        assertEquals(files, parts.flatMapTo(mutableSetOf()) { it }, "together every file")
        assertEquals(files.size, parts.sumOf { it.size }, "each file once")
        val shuffled = files.toList().reversed() + files.first()
        assertEquals(parts, StaleCloudFiles.receiptParts(shuffled, limit), "the same set in any order, the same parts")
        val names = parts.map { StaleCloudFiles.receiptMarkerName(old, current, it) }
        assertEquals(parts.size, names.toSet().size, "each part its own marker")
    }

    @Test
    fun receiptPartsCutExactlyAtTheLimit() {
        val files = setOf("a", "b", "c")
        assertEquals(listOf(files), StaleCloudFiles.receiptParts(files, bodyBytes(files)), "a body exactly at the limit is one part")
        assertEquals(listOf(setOf("a", "b"), setOf("c")), StaleCloudFiles.receiptParts(files, bodyBytes(files) - 1))
        assertEquals(listOf(setOf("a"), setOf("b"), setOf("c")), StaleCloudFiles.receiptParts(files, bodyBytes(setOf("a"))))
        assertFailsWith<IllegalArgumentException>("a name no body can hold") {
            StaleCloudFiles.receiptParts(files, bodyBytes(setOf("a")) - 1)
        }
    }

    @Test
    fun aReceiptThatFitsIsOnePartTheSetItself() {
        val files = setOf(transport4(old, TransportFileKind.BASE, 1), transport4(old, TransportFileKind.DELTA, 2))
        assertEquals(listOf(files), StaleCloudFiles.receiptParts(files))
        assertEquals(listOf(emptySet()), StaleCloudFiles.receiptParts(emptySet()), "nothing received, one empty part")
    }

    @Test
    fun theReceiptsOfEveryPartTogetherCoverTheGenerationAndOneMissingDoesNot() {
        val files = (1L..20L).map { transport4(old, TransportFileKind.DELTA, it, number = it) }.toSet()
        val parts = StaleCloudFiles.receiptParts(files, bodyBytes(files) / 3)
        assertTrue(parts.size > 1)
        val listed = entries(*files.toTypedArray())
        fun coverage(placed: List<Set<String>>): StaleCloudFiles.ReceiptCoverage {
            val receipts = placed.map { receipt(old, current, it) }
            val all = listed + receipts
            val bodies = receipts.zip(placed).associate { (entry, part) ->
                entry.name to StaleCloudFiles.receiptFiles(entry.name, StaleCloudFiles.receiptBody(part))
            }
            return StaleCloudFiles.receiptCoverage(all, StaleCloudFiles.countedReceipts(all, current), bodies)
        }
        assertTrue(old in coverage(parts).covered, "every part placed")
        val missing = coverage(parts.drop(1))
        assertTrue(old !in missing.covered && old !in missing.unknown, "one part missing: a listed file no receipt names")
    }
}
