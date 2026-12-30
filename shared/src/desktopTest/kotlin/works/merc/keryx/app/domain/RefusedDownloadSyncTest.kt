package works.merc.keryx.app.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KS_UNOBTAINABLE_AFTER_MS
import works.merc.keryx.app.core.KeryxException
import works.merc.keryx.app.core.MILLIS_PER_DAY
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_FAILED_DOWNLOADS
import works.merc.keryx.app.core.SYNC_STATE_KS_TRAILING_RECEIVE
import works.merc.keryx.app.insertFeed

/**
 * A file of a generation being left, or already left, that cannot be downloaded: for a day it holds the generation, so a
 * passing failure leaves no change behind; after that the generation is left without it, and it is asked for afterwards.
 */
internal class RefusedDownloadSyncTest : StaleCloudFilesSyncTestBase() {
    private val pointerName = SYNC_POINTER_PATH.removePrefix("/")
    private val gone = "0fffffff-ffff-4fff-bfff-ffffffffffff"

    /** Every download of a file [refused] holds for fails with [failure], until set to `null`. */
    private fun FakeCloudStorage.refuse(failure: KeryxException = CloudStorageException("HTTP 403"), refused: ((String) -> Boolean)?) {
        downloadHook = refused?.let { matches -> { name -> if (matches(name)) queueDownload(Result.Err(failure)) } }
    }

    private suspend fun TestScope.deviceIn(cloud: FakeCloudStorage): Pair<SyncDevice, String> {
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        return a to generationOf(cloud)
    }

    private fun trailing(d: SyncDevice) = TrailingReceiveRecord.decode(d.state(SYNC_STATE_KS_TRAILING_RECEIVE))
    private fun failures(d: SyncDevice) = FailedDownloads.decode(d.state(SYNC_STATE_KS_FAILED_DOWNLOADS))

    /** The pointer is gone and one delta of a's generation is refused for good. */
    @Test
    fun aRefusedFileHoldsTheGenerationForADayThenIsAskedForAfterwards() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1) = deviceIn(cloud)
        val refused = cloud.plantDelta(g1, gone, 1, feedRow("fRefused")).fileName
        cloud.plantDelta(g1, ids(), 1, feedRow("fGood"))
        cloud.files.remove(pointerName)
        cloud.refuse { it == refused }
        a.db.insertFeed("fMine", now = 5)

        val start = now
        for (hour in listOf(0L, 8L, 16L, 23L)) {
            now = start + hour * 3_600_000
            assertIs<Result.Err>(a.repo.sync(), "hour $hour")
            assertEquals(g1, a.generation())
            assertTrue(a.db.hasFeed("fGood"), "the refused file does not hold up the others")
        }
        assertEquals(setOf(refused), failures(a).keys)

        now = start + KS_UNOBTAINABLE_AFTER_MS
        a.syncOk()
        assertNotEquals(g1, a.generation())
        assertFalse(refused in trailing(a).getValue(g1), "still to be received")
        val c = device("c", cloud)
        c.syncOk()
        assertEquals(setOf("fa", "fGood", "fMine"), feedIds(c))
        now += 10 * MILLIS_PER_DAY
        a.syncOk()
        assertFalse(retiredByReceipt(cloud, g1), "a file of it is still to come")

        cloud.refuse(refused = null)
        now += 60_000
        a.syncOk()
        c.syncOk()
        assertTrue(a.db.hasFeed("fRefused") && c.db.hasFeed("fRefused"), "received once it can be had")
        assertNull(a.state(SYNC_STATE_KS_FAILED_DOWNLOADS))
        assertTrue(retiredByReceipt(cloud, g1))
    }

    /** Two failures a day apart are not enough, nor are any number within a day; one success starts over. */
    @Test
    fun aSuccessForgetsTheFailures() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1) = deviceIn(cloud)
        val refused = cloud.plantDelta(g1, gone, 1, feedRow("fRefused")).fileName
        cloud.files.remove(pointerName)
        cloud.refuse { it == refused }
        assertIs<Result.Err>(a.repo.sync())
        now += 3 * MILLIS_PER_DAY
        assertIs<Result.Err>(a.repo.sync(), "two syncs only")

        cloud.refuse(refused = null)
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fRefused"))
        assertNull(a.state(SYNC_STATE_KS_FAILED_DOWNLOADS))
    }

    @Test
    fun rejectedCredentialsNeverMakeAFileUnobtainable() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1) = deviceIn(cloud)
        val refused = cloud.plantDelta(g1, gone, 1, feedRow("fRefused")).fileName
        cloud.files.remove(pointerName)
        cloud.refuse(CloudAuthException("expired")) { it == refused }
        repeat(5) {
            assertIs<CloudAuthException>(assertIs<Result.Err>(a.repo.sync()).exception)
            now += MILLIS_PER_DAY
        }
        assertEquals(g1, a.generation())
        assertNull(a.state(SYNC_STATE_KS_FAILED_DOWNLOADS))
    }

    /**
     * Many files refused for good, more than fail in a row before a receive stops, and one good file that sorts after them:
     * it is reached, and the generation is left in the end.
     */
    @Test
    fun manyRefusedFilesDoNotKeepAGoodOneFromBeingReceived() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1) = deviceIn(cloud)
        val refused = (1L..9L).map { cloud.plantDelta(g1, "00000000-0000-4000-8000-00000000000$it", 1, feedRow("fRefused$it")).fileName }.toSet()
        cloud.plantDelta(g1, gone, 1, feedRow("fGood"))
        cloud.files.remove(pointerName)
        cloud.refuse { it in refused }
        var syncs = 0
        while (a.generation() == g1) {
            a.repo.sync()
            now += 6 * 3_600_000
            assertTrue(++syncs < 40, "never left: ${failures(a)}")
        }
        assertTrue(a.db.hasFeed("fGood"))
        cloud.refuse(refused = null)
        now += 60_000
        a.syncOk()
        assertEquals(setOf("fa", "fGood") + (1..9).map { "fRefused$it" }, feedIds(a))
    }

    /** The generation the pointer names is retired, and one of its files is refused: never left by a passing failure. */
    @Test
    fun aRepairOfARetiredGenerationWaitsForARefusedFileAndThenGoesOn() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1) = deviceIn(cloud)
        val refused = cloud.plantDelta(g1, gone, 1, feedRow("fRefused")).fileName
        cloud.plantMarker(g1)
        cloud.refuse { it == refused }
        repeat(3) {
            now += 60_000
            assertIs<Result.Err>(a.repo.sync())
            assertEquals(g1, generationOf(cloud), "not replaced without the file")
        }
        now += KS_UNOBTAINABLE_AFTER_MS
        a.syncOk()
        assertNotEquals(g1, generationOf(cloud))
        assertFalse(retiredByReceipt(cloud, g1))

        cloud.refuse(refused = null)
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fRefused"))
        assertTrue(retiredByReceipt(cloud, g1))
    }

    /** The reset leaves a's own generation, which the pointer does not name, after receiving from it. */
    @Test
    fun aResetGoesOnWithoutARefusedFileAfterADay() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1) = deviceIn(cloud)
        val refused = cloud.plantDelta(g1, gone, 1, feedRow("fRefused")).fileName
        cloud.pointTo(ids())
        cloud.refuse { it == refused }
        repeat(3) {
            assertIs<Result.Err>(a.repo.resetCloudData())
            now += 60_000
        }
        now += KS_UNOBTAINABLE_AFTER_MS
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        assertNotEquals(g1, a.generation())
        assertFalse(refused in trailing(a).getValue(g1))
    }

    /** The trailing receive merges what it can have in the same sync, and tries what failed last. */
    @Test
    fun theTrailingReceiveGoesOnWithoutARefusedFile() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1) = deviceIn(cloud)
        cloud.files.remove(pointerName)
        a.syncOk()
        assertTrue(g1 in trailing(a))
        val refused = (1L..5L).map { cloud.plantDelta(g1, "00000000-0000-4000-8000-00000000000$it", 1, feedRow("fRefused$it")).fileName }.toSet()
        cloud.plantDelta(g1, gone, 1, feedRow("fGood"))
        val tried = mutableListOf<String>()
        cloud.refuse { name -> (name in refused).also { if (it) tried += name } }

        now += 60_000
        a.syncOk()
        assertEquals(3, tried.size, "stopped after three in a row")
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fGood"), "reached before those that failed")
        assertTrue(trailing(a).getValue(g1).none { it in refused })

        cloud.refuse(refused = null)
        now += 60_000
        a.syncOk()
        assertEquals(setOf("fa", "fGood") + (1..5).map { "fRefused$it" }, feedIds(a))
        assertNull(a.state(SYNC_STATE_KS_FAILED_DOWNLOADS))
    }

    /** A segment that failed once is no longer held against once it is received. */
    @Test
    fun aReceivedSegmentForgetsItsFailures() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1) = deviceIn(cloud)
        val segment = segmentFile(g1, gone, 1, TransportFixtures.article("a1", "fx", content = "text"))
        cloud.put(segment.first.fileName, segment.second)
        // A delta past a gap, for which the base is asked.
        cloud.plantDelta(g1, gone, 2, feedRow("fy"))
        cloud.plantBase(g1, gone, mapOf(gone to 1L), feedRow("fx"), partRow(segment))
        cloud.files.remove(pointerName)
        cloud.refuse { it == segment.first.fileName }
        assertIs<Result.Err>(a.repo.sync())
        assertEquals(setOf(segment.first.fileName), failures(a).keys)

        cloud.refuse(refused = null)
        now += 60_000
        a.syncOk()
        assertNotEquals(g1, a.generation())
        assertEquals("text", a.db.articlesQueries.getById("a1").executeAsOne().content)
        assertNull(a.state(SYNC_STATE_KS_FAILED_DOWNLOADS))
    }

    /** Nor is it when another segment of the same batch then ends the receive. */
    @Test
    fun aDownloadedSegmentForgetsItsFailuresThoughAnotherEndsTheReceive() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1) = deviceIn(cloud)
        val segments = (1L..2L).map { segmentFile(g1, gone, it, TransportFixtures.article("a$it", "fx", content = "text")) }
        segments.forEach { (name, bytes) -> cloud.put(name.fileName, bytes) }
        val (first, second) = segments.map { it.first.fileName }
        cloud.plantDelta(g1, gone, 2, feedRow("fy"))
        cloud.plantBase(g1, gone, mapOf(gone to 1L), feedRow("fx"), *segments.map(::partRow).toTypedArray())
        cloud.files.remove(pointerName)
        cloud.refuse { it == first }
        assertIs<Result.Err>(a.repo.sync())
        assertEquals(setOf(first), failures(a).keys)

        // Fails only once the first is under way: a failure keeps others from starting.
        val started = CompletableDeferred<Unit>()
        cloud.downloadHook = {
            if (it == first) started.complete(Unit)
            if (it == second) {
                started.await()
                cloud.queueDownload(Result.Err(CloudAuthException("expired")))
            }
        }
        a.db.sync_bookkeepingQueries.appliedAll().executeAsList().filter { it == second }.forEach { a.db.sync_bookkeepingQueries.deleteApplied(it) }
        now += 60_000
        assertIs<CloudAuthException>(assertIs<Result.Err>(a.repo.sync()).exception)
        assertEquals(emptySet(), failures(a).keys)
    }

    /** A segment merged before and asked again where a text is, refused each time: its failures add up over the syncs. */
    @Test
    fun aMergedSegmentRefusedForItsPlacesHoldsTheGenerationForADayOnly() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1) = deviceIn(cloud)
        cloud.plantBodies(1, storedBody("other") to null)
        val segment = segmentFile(g1, gone, 1, TransportFixtures.article("a1", "fx", namesContent = "text"))
        cloud.put(segment.first.fileName, segment.second)
        cloud.plantDelta(g1, gone, 2, feedRow("fy"))
        cloud.plantBase(g1, gone, mapOf(gone to 1L), feedRow("fx"), partRow(segment))
        cloud.refuse { name -> name == segment.first.fileName && a.db.articlesQueries.getById("a1").executeAsOneOrNull() != null }
        a.syncOk()
        assertTrue(segment.first.fileName in a.db.sync_bookkeepingQueries.appliedAll().executeAsList())

        cloud.files.remove(pointerName)
        repeat(3) {
            now += 60_000
            assertIs<Result.Err>(a.repo.sync())
            assertEquals(it + 1, failures(a).getValue(segment.first.fileName).syncs)
        }
        now += KS_UNOBTAINABLE_AFTER_MS
        a.syncOk()
        assertNotEquals(g1, a.generation())
    }
}
