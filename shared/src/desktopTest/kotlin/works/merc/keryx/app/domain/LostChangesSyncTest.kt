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
}
