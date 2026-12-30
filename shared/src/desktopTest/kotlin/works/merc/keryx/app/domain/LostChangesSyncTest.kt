package works.merc.keryx.app.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.TestScope
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KS_DELTA_GRACE_MS
import works.merc.keryx.app.core.MILLIS_PER_DAY
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_STATE_KS_CHANGES_LOST_SINCE
import works.merc.keryx.app.core.SYNC_STATE_KS_FAILED_DOWNLOADS
import works.merc.keryx.app.core.SYNC_STATE_KS_TRAILING_RECEIVE
import works.merc.keryx.app.core.SYNC_STATE_KS_UNLISTED_DELTAS
import works.merc.keryx.app.domain.TransportFixtures.article
import works.merc.keryx.app.insertFeed

/**
 * Bases and segments gone from the cloud by something other than Keryx: the devices that merged them hold what they held, and
 * replace the generation, so that a device joining later gets all of it.
 */
internal class LostChangesSyncTest : StaleCloudFilesSyncTestBase() {
    private var folding = false

    private fun TestScope.folder(label: String, cloud: FakeCloudStorage, hook: suspend (SyncHookPoint, String) -> Unit = { _, _ -> }) =
        device(label, cloud, compactionAllowed = { folding }, hook = hook)

    private fun SyncDevice.exec(sql: String) = driver.execute(null, sql, 0)
    private fun FakeCloudStorage.bases() = transportNames().filter { it.kind == TransportFileKind.BASE }.map { it.fileName }
    private fun FakeCloudStorage.segments() = names().filter { TransportFileName.parseSegment(it) != null }
    private fun SyncDevice.articles(): Set<String> = TransportFixtures.rows(file, "SELECT id FROM articles").toSet()

    private suspend fun SyncDevice.fold() {
        folding = true
        now += 60_000
        syncOk()
        folding = false
    }

    /** a has sent articles whose deltas are folded and gone; what holds them is a base with its segments. */
    private suspend fun TestScope.folded(cloud: FakeCloudStorage, hook: suspend (SyncHookPoint, String) -> Unit = { _, _ -> }): SyncDevice {
        val a = folder("a", cloud, hook)
        a.db.insertFeed("f", now = 1)
        repeat(3) { a.exec(article("a$it", "f", content = "text $it")) }
        a.syncOk()
        now += 60_000
        repeat(3) { a.exec(article("b$it", "f", content = "more $it")) }
        a.syncOk()
        a.fold()
        repeat(3) {
            now += 2 * KS_DELTA_GRACE_MS
            a.exec("INSERT INTO global_settings (key, value, updated_at) VALUES ('k$now', 'v', $now)")
            a.syncOk()
            a.fold()
        }
        return a
    }

    private val all = (0 until 3).flatMap { listOf("a$it", "b$it") }.toSet()

    private suspend fun SyncDevice.syncDaily(days: Int) = repeat(days) {
        now += MILLIS_PER_DAY
        syncOk()
    }

    @Test
    fun aGenerationThatLostAFileIsReplacedByADeviceThatMergedIt() = slowTest {
        for (lost in listOf("segments", "bases", "both")) {
            val cloud = FakeCloudStorage()
            val a = folded(cloud)
            val g1 = generationOf(cloud)
            assertTrue(cloud.segments().isNotEmpty())
            if (lost != "bases") cloud.segments().forEach(cloud.files::remove)
            if (lost != "segments") cloud.bases().forEach(cloud.files::remove)

            a.syncDaily(7)
            assertEquals(g1, generationOf(cloud), "$lost: not before a week has passed")
            assertNotNull(a.state(SYNC_STATE_KS_CHANGES_LOST_SINCE))
            a.syncDaily(2)
            assertNotEquals(g1, generationOf(cloud), lost)
            assertNull(a.state(SYNC_STATE_KS_CHANGES_LOST_SINCE))
            val c = folder("c-$lost", cloud)
            c.syncOk()
            assertEquals(all, c.articles(), lost)
            val g2 = generationOf(cloud)
            a.syncDaily(20)
            assertEquals(g2, generationOf(cloud), "$lost: once is enough")
            // Deletions run only while a fold would be allowed.
            folding = true
            a.syncDaily(20)
            folding = false
            assertEquals(emptyList(), cloud.names().filter { TransportFileName.parse(it)?.generation == g1 }, "$lost: what is left of the old generation goes")
        }
    }

    /** A listing that misses the files for however long is not taken at its word. */
    @Test
    fun filesOnlyTheListingMissesReplaceNothing() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folded(cloud)
        val g1 = generationOf(cloud)
        var hiding = true
        val hidden = cloud.segments() + cloud.bases()
        a.cloudOverride = { MissingListing(cloud) { hiding && it in hidden } }
        a.syncDaily(20)
        assertEquals(g1, generationOf(cloud))
        hiding = false
        a.syncDaily(1)
        assertNull(a.state(SYNC_STATE_KS_CHANGES_LOST_SINCE))
        assertEquals(g1, generationOf(cloud))
    }

    /** Nor is it for another device's delta that no base holds yet. */
    @Test
    fun aDeltaOnlyTheListingMissesReplacesNothing() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.db.insertFeed("f", now = 1)
        a.syncOk()
        val g1 = generationOf(cloud)
        val x = ids()
        val hidden = cloud.plantDelta(g1, x, 1, feedRow("fx")).fileName
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fx"))
        var hiding = true
        a.cloudOverride = { MissingListing(cloud) { hiding && it == hidden } }
        a.syncDaily(20)
        assertEquals(g1, generationOf(cloud))
        assertEquals(hidden, a.state(SYNC_STATE_KS_UNLISTED_DELTAS))
        hiding = false
        a.syncDaily(1)
        assertNull(a.state(SYNC_STATE_KS_UNLISTED_DELTAS))
        assertNull(a.state(SYNC_STATE_KS_CHANGES_LOST_SINCE))

        cloud.files.remove(hidden)
        a.syncDaily(9)
        assertNotEquals(g1, generationOf(cloud), "gone for good, it is made up for")
        val c = folder("c", cloud)
        c.syncOk()
        assertTrue(c.db.hasFeed("fx"))
    }

    /** A device that never merged the base whose segment is gone ends receiving from the generation left all the same. */
    @Test
    fun aBaseWithoutItsSegmentHoldsTheReceiveFromTheGenerationLeftForADay() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folded(cloud)
        val g1 = generationOf(cloud)
        val base = cloud.transportNames().filter { it.kind == TransportFileKind.BASE }.maxBy { it.createdAt }.fileName
        cloud.segments().forEach(cloud.files::remove)
        val e = folder("e", cloud)
        e.syncOk()
        assertEquals(emptySet(), e.articles())
        a.syncDaily(9)
        assertNotEquals(g1, generationOf(cloud))
        fun seen() = base in TrailingReceiveRecord.decode(e.state(SYNC_STATE_KS_TRAILING_RECEIVE)).getValue(g1)
        e.syncOk()
        assertTrue(!seen(), "it may only be missing for a while")
        e.syncDaily(3)
        assertTrue(seen())
        assertEquals(all, e.articles())
        assertNull(e.state(SYNC_STATE_KS_FAILED_DOWNLOADS))
    }

    /** With a base whose coverage could not be read, nothing is known to be lost. */
    @Test
    fun aBaseOfUnknownCoverageReplacesNothing() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folded(cloud)
        val g1 = generationOf(cloud)
        cloud.segments().forEach(cloud.files::remove)
        val x = ids()
        val unknown = cloud.plantBase(g1, x, mapOf(x to 1L), feedRow("fx")).fileName
        cloud.downloadHook = { if (it == unknown) cloud.queueDownload(Result.Err(CloudStorageException("HTTP 503"))) }
        repeat(12) {
            now += MILLIS_PER_DAY
            a.repo.sync()
        }
        assertEquals(g1, generationOf(cloud))
    }

    /** Two devices find the loss at once: b's whole sync runs just before a's pointer write, and both end in b's generation. */
    @Test
    fun twoDevicesReplacingAtOnceEndInOneGeneration() = slowTest {
        val cloud = FakeCloudStorage()
        var inside: (suspend () -> Unit)? = null
        val a = folded(cloud) { point, _ -> if (point == SyncHookPoint.BEFORE_POINTER_REPLACE) inside?.let { inside = null; it() } }
        val b = folder("b", cloud)
        b.syncOk()
        b.db.insertFeed("fb", now = now)
        b.syncOk()
        a.syncOk()
        cloud.segments().forEach(cloud.files::remove)
        repeat(7) {
            now += MILLIS_PER_DAY
            a.syncOk()
            b.syncOk()
        }
        inside = { b.syncOk() }
        now += MILLIS_PER_DAY
        a.syncOk()
        assertNull(inside, "a set out to replace the generation")
        repeat(2) {
            now += 60_000
            a.syncOk()
            b.syncOk()
        }
        assertEquals(generationOf(cloud), a.generation())
        assertEquals(generationOf(cloud), b.generation())
        val c = folder("c", cloud)
        c.syncOk()
        for (d in listOf(a, b, c)) {
            assertEquals(all, d.articles(), d.label)
            assertEquals(setOf("f", "fb"), feedIds(d), d.label)
        }
    }

    /** A file of the generation being replaced that is refused holds the replacement for a day, then is left for later. */
    @Test
    fun aRefusedFileDelaysTheReplacementByADayAtMost() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folded(cloud)
        val g1 = generationOf(cloud)
        cloud.segments().forEach(cloud.files::remove)
        a.syncDaily(7)
        var refused: String? = null
        var listings = 0
        // Appears with the replacement's own listing, so the ordinary receive never sees it.
        cloud.listHook = {
            if (++listings == 2 && refused == null) refused = cloud.plantDelta(g1, ids(), 1, feedRow("fLate")).fileName
        }
        cloud.downloadHook = { if (it == refused) cloud.queueDownload(Result.Err(CloudStorageException("HTTP 403"))) }
        now += MILLIS_PER_DAY
        assertIs<Result.Err>(a.repo.sync())
        assertEquals(g1, generationOf(cloud))
        cloud.listHook = null
        cloud.downloadHook = null
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fLate"))
        assertNotEquals(g1, generationOf(cloud))
    }

    /** x and its clone each sent a first delta, and [lost] of the two is gone. Returns a, which merged both, and the names of the lost and the other. */
    private suspend fun TestScope.oneOfTwoClonesDeltasLost(cloud: FakeCloudStorage, lost: Int): Triple<SyncDevice, TransportFileName, TransportFileName> {
        val a = folder("a$lost", cloud)
        a.syncOk()
        val g1 = generationOf(cloud)
        val x = ids()
        val deltas = listOf("fx1", "fx2").map { cloud.plantDelta(g1, x, 1, feedRow(it)) }
        now += 60_000
        a.syncOk()
        assertEquals(setOf("fx1", "fx2"), feedIds(a))
        cloud.files.remove(deltas[lost].fileName)
        return Triple(a, deltas[lost], deltas[1 - lost])
    }

    /** A listed delta of the same device and number is another file, and makes up for nothing. */
    @Test
    fun aClonesDeltaDoesNotStandInForTheLostOneOfItsNumber() = slowTest {
        for (lost in 0..1) {
            val cloud = FakeCloudStorage()
            val (a, _, _) = oneOfTwoClonesDeltasLost(cloud, lost)
            val g1 = generationOf(cloud)
            a.syncDaily(7)
            assertEquals(g1, generationOf(cloud))
            a.syncDaily(2)
            assertNotEquals(g1, generationOf(cloud))
            val c = folder("c$lost", cloud)
            c.syncOk()
            assertEquals(setOf("fx1", "fx2"), feedIds(c))
        }
    }

    /** Nor does a base that folded the other one only, even once that is deleted and no base names it any more. */
    @Test
    fun aBaseThatFoldedTheOtherClonesDeltaDoesNotStandInForTheLostOne() = slowTest {
        val cloud = FakeCloudStorage()
        val (a, lost, other) = oneOfTwoClonesDeltasLost(cloud, 0)
        val g1 = generationOf(cloud)
        a.syncDaily(1)
        cloud.plantBase(g1, other.device, emptyMap(), feedRow("fx2"), *TransportFixtures.chainedRows(other))
        a.syncDaily(1)
        assertTrue(lost.fileName in a.state(SYNC_STATE_KS_UNLISTED_DELTAS).orEmpty())
        cloud.files.keys.filter { TransportFileName.parse(it)?.device == other.device }.forEach(cloud.files::remove)
        cloud.plantBase(g1, other.device, mapOf(other.device to 1L), feedRow("fx2"))
        a.syncDaily(8)
        assertNotEquals(g1, generationOf(cloud))
        val c = folder("c", cloud)
        c.syncOk()
        assertEquals(setOf("fx1", "fx2"), feedIds(c))
    }

    /** Nor does one that folded the other from a base, its own listing missing that delta, which is listed again since. */
    @Test
    fun aVectorThatMayStandForAListedClonesDeltaDoesNotStandInForTheLostOne() = slowTest {
        val cloud = FakeCloudStorage()
        val (a, lost, other) = oneOfTwoClonesDeltasLost(cloud, 0)
        val g1 = generationOf(cloud)
        cloud.plantBase(g1, other.device, mapOf(other.device to 1L), feedRow("fx2"))
        a.syncDaily(2)
        assertEquals(lost.fileName, a.state(SYNC_STATE_KS_UNLISTED_DELTAS))
        a.syncDaily(7)
        assertNotEquals(g1, generationOf(cloud))
        val c = folder("c", cloud)
        c.syncOk()
        assertEquals(setOf("fx1", "fx2"), feedIds(c))
    }

    /** A clone's delta only the listing misses replaces nothing. */
    @Test
    fun aClonesDeltaOnlyTheListingMissesReplacesNothing() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.syncOk()
        val g1 = generationOf(cloud)
        val x = ids()
        val hidden = listOf("fx1", "fx2").map { cloud.plantDelta(g1, x, 1, feedRow(it)).fileName }.first()
        now += 60_000
        a.syncOk()
        a.cloudOverride = { MissingListing(cloud) { it == hidden } }
        a.syncDaily(20)
        assertEquals(g1, generationOf(cloud))
    }

    /** A delta merged past a gap is past the cursor, and made up for all the same. */
    @Test
    fun aLostDeltaMergedPastAGapIsMadeUpFor() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.syncOk()
        val g1 = generationOf(cloud)
        val second = cloud.plantDelta(g1, ids(), 2, feedRow("fx"))
        a.syncDaily(20)
        assertTrue(a.db.hasFeed("fx"))
        assertEquals(0L, a.db.sync_bookkeepingQueries.cursorAll().executeAsList().singleOrNull { it.device == second.device }?.seq ?: 0L)
        assertEquals(g1, generationOf(cloud), "the first, never merged here, is not this device's to make up for")
        assertNull(a.state(SYNC_STATE_KS_CHANGES_LOST_SINCE))

        cloud.files.remove(second.fileName)
        a.syncDaily(7)
        assertEquals(g1, generationOf(cloud))
        a.syncDaily(2)
        assertNotEquals(g1, generationOf(cloud))
        val c = folder("c", cloud)
        c.syncOk()
        assertTrue(c.db.hasFeed("fx"))
    }

    /** Which bases hold a delta no listing shows: by name, or by a vector that stands for no other copy of its number. */
    @Test
    fun aVectorHoldsADeltaUnlessItStandsForAnotherCopy() {
        val g = ids()
        val x = ids()
        fun delta(number: Long, hash: Char) = TransportFileName(g, TransportFileKind.DELTA, x, number, 1, hash.toString().repeat(12))
        val (mine, other) = delta(1, 'a') to delta(1, 'b')
        fun base(vector: Long, covered: Set<String> = emptySet(), forks: Set<String> = emptySet(), seen: Set<String> = emptySet()) = BaseCoverage(
            name = TransportFileName(g, TransportFileKind.BASE, x, 1, 1, "c".repeat(12)).fileName, vector = mapOf(x to vector), chains = emptyMap(),
            covered = (covered + forks).associateWith { 1L }, forks = forks, seen = seen.mapTo(mutableSetOf()) { SeenCopy(x, 1, it, "") },
            checkpoints = emptySet(), createdAt = 1,
        )
        fun BaseCoverage.holdsMine(vararg others: TransportFileName) = holds(mine, others.mapTo(mutableSetOf()) { it.fileName })
        assertTrue(base(1).holdsMine())
        assertTrue(!base(0).holdsMine())
        assertTrue(!base(1).holdsMine(other), "the vector may stand for the other")
        assertTrue(base(2).holdsMine(delta(2, 'b')), "another number")
        assertTrue(!base(1, seen = setOf(other.fileName)).holdsMine())
        assertTrue(!base(1, covered = setOf(other.fileName)).holdsMine())
        assertTrue(base(1, forks = setOf(other.fileName)).holdsMine(other), "the other is not the one on the chain")
        for (named in listOf(base(0, covered = setOf(mine.fileName)), base(1, forks = setOf(mine.fileName)), base(1, seen = setOf(mine.fileName)))) {
            assertTrue(named.holdsMine(other))
        }
    }
}
