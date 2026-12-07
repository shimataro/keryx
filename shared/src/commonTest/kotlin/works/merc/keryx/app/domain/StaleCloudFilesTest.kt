package works.merc.keryx.app.domain

import works.merc.keryx.app.core.CLOUD_DB_GZ_PATH
import works.merc.keryx.app.core.CLOUD_DB_PATH
import works.merc.keryx.app.core.KS_STALE_GENERATION_GRACE_MS
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.cloudBackupPath
import works.merc.keryx.app.data.cloud.CloudFileEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The pure rules behind deleting cloud files of no current use ("Stale generations and archives"). */
class StaleCloudFilesTest {

    private val current = "11111111-1111-1111-1111-111111111111"
    private val old = "22222222-2222-2222-2222-222222222222"
    private val older = "33333333-3333-3333-3333-333333333333"
    private val device = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"

    private val now = 1_800_000_000_000L
    private val cutoff = now - KS_STALE_GENERATION_GRACE_MS

    private fun transport(generation: String, kind: TransportFileKind, createdAt: Long, number: Long = 1) =
        TransportFileName(generation, kind, device, number, createdAt, "0123456789ab").fileName

    private fun bak(createdAt: Long) = cloudBackupPath(createdAt).removePrefix("/")

    private fun entries(vararg names: String) = names.map { CloudFileEntry(it, "rev-$it", 1) }

    // ---- candidates ----

    @Test
    fun candidatesAreOtherGenerationsTransportFilesAndBackups() {
        val oldBase = transport(old, TransportFileKind.BASE, 100)
        val oldDelta = transport(old, TransportFileKind.DELTA, 200, number = 3)
        val olderDelta = transport(older, TransportFileKind.DELTA, 300)
        val backup = bak(1_786_444_200_000L)

        val result = StaleCloudFiles.candidates(entries(oldBase, oldDelta, olderDelta, backup), current)

        assertEquals(
            listOf(
                StaleCloudFile(oldBase, 100),
                StaleCloudFile(oldDelta, 200),
                StaleCloudFile(olderDelta, 300),
                StaleCloudFile(backup, 1_786_444_200_000L),
            ),
            result,
        )
    }

    @Test
    fun aBackupWithATakenNameSuffixIsACandidate() {
        // 2026-08-11T10:30:00Z, the second name taken that second (`LegacyCloudFile.backup`).
        val suffixed = "keryx-20260811-103000-1.db.gz.bak"
        val result = StaleCloudFiles.candidates(entries(suffixed, bak(1_786_444_200_000L)), current)
        assertEquals(
            listOf(StaleCloudFile(suffixed, 1_786_444_200_000L), StaleCloudFile(bak(1_786_444_200_000L), 1_786_444_200_000L)),
            result,
        )
    }

    @Test
    fun theCurrentGenerationIsNeverACandidate() {
        val names = arrayOf(
            transport(current, TransportFileKind.BASE, 100),
            transport(current, TransportFileKind.DELTA, 100, number = 7),
        )
        assertEquals(emptyList(), StaleCloudFiles.candidates(entries(*names), current))
    }

    @Test
    fun thePointerTheStubAndForeignNamesAreNeverCandidates() {
        val names = arrayOf(
            SYNC_POINTER_PATH.removePrefix("/"),
            CLOUD_DB_GZ_PATH.removePrefix("/"),
            CLOUD_DB_PATH.removePrefix("/"),
            "notes.txt",
            "keryx-20260811-103000.db.gz.bak.txt",
            "keryx-20260231-103000.db.gz.bak",
            "/" + transport(old, TransportFileKind.BASE, 100),
            transport(old, TransportFileKind.BASE, 100) + ".tmp",
            "ks-not-a-generation-b-x-1-1-0123456789ab.db.gz",
        )
        assertEquals(emptyList(), StaleCloudFiles.candidates(entries(*names), current))
    }

    @Test
    fun aNameListedTwiceIsOneCandidate() {
        val name = transport(old, TransportFileKind.BASE, 100)
        val listed = listOf(CloudFileEntry(name, "r1", 1), CloudFileEntry(name, "r1-dup", 2))
        assertEquals(listOf(StaleCloudFile(name, 100)), StaleCloudFiles.candidates(listed, current))
    }

    // ---- updateSightings ----

    @Test
    fun aNewCandidateIsFirstSeenNow() {
        val file = StaleCloudFile("a", 1)
        assertEquals(mapOf("a" to now), StaleCloudFiles.updateSightings(emptyMap(), listOf(file), now))
    }

    @Test
    fun aKnownCandidateKeepsItsFirstSighting() {
        val file = StaleCloudFile("a", 1)
        assertEquals(mapOf("a" to now - 5), StaleCloudFiles.updateSightings(mapOf("a" to now - 5), listOf(file), now))
    }

    @Test
    fun aSightingNoLongerACandidateIsDropped() {
        val result = StaleCloudFiles.updateSightings(
            mapOf("gone" to now - 10, "kept" to now - 20),
            listOf(StaleCloudFile("kept", 1), StaleCloudFile("new", 2)),
            now,
        )
        assertEquals(mapOf("kept" to now - 20, "new" to now), result)
    }

    @Test
    fun noCandidatesLeavesNoSightings() {
        assertEquals(emptyMap(), StaleCloudFiles.updateSightings(mapOf("a" to now - 1), emptyList(), now))
    }

    @Test
    fun aSightingInTheFutureIsClampedToNow() {
        val result = StaleCloudFiles.updateSightings(mapOf("a" to now + 1_000_000), listOf(StaleCloudFile("a", 1)), now)
        assertEquals(mapOf("a" to now), result)
    }

    // ---- deletable ----

    @Test
    fun aFileOldByBothClocksIsDeletable() {
        val file = StaleCloudFile("a", cutoff)
        assertEquals(listOf("a"), StaleCloudFiles.deletable(listOf(file), mapOf("a" to cutoff), now), "exactly the grace period")
        val older = StaleCloudFile("b", cutoff - 1)
        assertEquals(listOf("b"), StaleCloudFiles.deletable(listOf(older), mapOf("b" to cutoff - 1), now))
    }

    @Test
    fun aFileFirstSeenRecentlyIsNotDeletableHoweverOldItsName() {
        // The writer's clock ran far behind: the name says ancient, this device only just saw it.
        val file = StaleCloudFile("a", 0)
        assertEquals(emptyList(), StaleCloudFiles.deletable(listOf(file), mapOf("a" to cutoff + 1), now))
    }

    @Test
    fun aFileWhoseNameIsRecentIsNotDeletableHoweverLongAgoItWasSeen() {
        val file = StaleCloudFile("a", cutoff + 1)
        assertEquals(emptyList(), StaleCloudFiles.deletable(listOf(file), mapOf("a" to 0), now))
    }

    @Test
    fun aFileWithNoSightingIsNotDeletable() {
        val file = StaleCloudFile("a", 0)
        assertEquals(emptyList(), StaleCloudFiles.deletable(listOf(file), emptyMap(), now))
        assertEquals(emptyList(), StaleCloudFiles.deletable(listOf(file), mapOf("other" to 0), now))
    }

    @Test
    fun deletableIsSortedAndOnlyTheOldEnough() {
        val files = listOf(StaleCloudFile("c", 0), StaleCloudFile("a", 0), StaleCloudFile("b", now))
        val sightings = mapOf("a" to 0L, "b" to 0L, "c" to 0L)
        assertEquals(listOf("a", "c"), StaleCloudFiles.deletable(files, sightings, now))
    }

    // ---- decode / encode ----

    @Test
    fun encodeAndDecodeRoundTrip() {
        val sightings = mapOf("b" to 2L, "a" to 1_800_000_000_000L)
        val text = StaleCloudFiles.encode(sightings)
        assertEquals(sightings, StaleCloudFiles.decode(text))
        assertTrue(text.indexOf("\"a\"") < text.indexOf("\"b\""), "encoded in name order: $text")
    }

    @Test
    fun nothingStoredDecodesToNoSightings() {
        assertEquals(emptyMap(), StaleCloudFiles.decode(null))
        assertEquals(emptyMap(), StaleCloudFiles.decode(""))
    }

    @Test
    fun unreadableTextDecodesToNoSightings() {
        assertEquals(emptyMap(), StaleCloudFiles.decode("not json"))
        assertEquals(emptyMap(), StaleCloudFiles.decode("{\"a\":"))
        assertEquals(emptyMap(), StaleCloudFiles.decode("[1,2]"))
        assertEquals(emptyMap(), StaleCloudFiles.decode("{\"a\":\"x\"}"))
    }
}
