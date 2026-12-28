package works.merc.keryx.app.domain

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.CloudDataIncompatibleException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KS_RECEIVE_MAX_BYTES
import works.merc.keryx.app.core.NetworkCondition
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_TRAILING_RECEIVE
import works.merc.keryx.app.domain.TransportFixtures.article
import works.merc.keryx.app.domain.TransportFixtures.feed
import works.merc.keryx.app.insertFeed
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Receiving a base whose articles are in segments (`ks_part`): each segment is merged on its own, and the base counts as
 * received only once every one of them is. No build writes such a base yet, so each is planted.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SegmentReceiveSyncTest : StaleCloudFilesSyncTestBase() {

    private val x = "0fffffff-ffff-4fff-bfff-ffffffffffff"

    /** A device that folds nothing: a fold would add files of its own to what these tests count. */
    private fun TestScope.plainDevice(
        label: String,
        cloud: FakeCloudStorage,
        automaticSyncScopeFlow: () -> Flow<AutoSyncScope> = { flowOf(AutoSyncScope.FULL) },
        hook: suspend (SyncHookPoint, String) -> Unit = { _, _ -> },
    ) = device(label, cloud, compactionAllowed = { false }, automaticSyncScopeFlow = automaticSyncScopeFlow, hook = hook)

    private class Planted(val base: TransportFileName, val segments: List<Pair<TransportFileName, ByteArray>>)

    /** A cloud whose generation a made, and in it x's base of feed "fx" with [count] segments of one article, all planted. */
    private suspend fun TestScope.cloudWithSegments(count: Int, vararg baseRows: String = arrayOf(feed("fx"))): Pair<FakeCloudStorage, Planted> {
        val cloud = FakeCloudStorage()
        plainDevice("a", cloud).syncOk()
        return cloud to cloud.plantSegmented(generationOf(cloud), (1..count).map { article("x$it", "fx", content = "body $it") }, *baseRows)
    }

    private fun FakeCloudStorage.plantSegmented(generation: String, articles: List<String>, vararg baseRows: String): Planted {
        val segments = articles.mapIndexed { i, row -> segmentFile(generation, x, i + 1L, row) }
        segments.forEach { (name, bytes) -> put(name.fileName, bytes) }
        val base = plantBase(generation, x, mapOf(x to 1L), *(baseRows.toList() + segments.map(::partRow)).toTypedArray())
        return Planted(base, segments)
    }

    private fun SyncDevice.applied() = db.sync_bookkeepingQueries.appliedAll().executeAsList().toSet()
    private fun SyncDevice.cursorOf(device: String) = db.sync_bookkeepingQueries.cursorAll().executeAsList().singleOrNull { it.device == device }?.seq
    private fun SyncDevice.articles() = (1..20).filter { db.articlesQueries.getById("x$it").executeAsOneOrNull() != null }
    /** The names of the downloads kept for the next sync (`SyncRepository`'s default `syncCacheDir`). */
    private fun SyncDevice.cached() = File(tempDir, "ks-cache").walk().filter(File::isFile).map { it.name }.toSet()
    private fun trailing(d: SyncDevice) = TrailingReceiveRecord.decode(d.state(SYNC_STATE_KS_TRAILING_RECEIVE))

    private fun assertNotReceived(d: SyncDevice, planted: Planted) {
        assertFalse(planted.base.fileName in d.applied(), "the base is not recorded as received")
        assertEquals(null, d.cursorOf(x), "nor what it covers")
    }

    private fun assertReceived(d: SyncDevice, planted: Planted) {
        assertEquals(planted.segments.indices.map { it + 1 }, d.articles())
        assertTrue(planted.base.fileName in d.applied())
        assertEquals(1L, d.cursorOf(x))
    }

    @Test
    fun aBaseIsReceivedWithHoweverManySegmentsItHas() = runTest {
        for (count in listOf(1, 2, 11)) {
            val (cloud, planted) = cloudWithSegments(count)
            val c = plainDevice("c$count", cloud)
            c.syncOk()
            assertReceived(c, planted)
            assertEquals("body 1", c.db.articlesQueries.getById("x1").executeAsOne().content)
            assertTrue(planted.segments.none { it.first.fileName in c.cached() }, "no copy is kept once merged")
            assertEquals(emptyList(), c.tempDir.list().orEmpty().filter { it.endsWith(".db") })
            val downloads = cloud.downloadCount
            now += 60_000
            c.syncOk()
            assertEquals(downloads, cloud.downloadCount, "nothing is received twice")
        }
    }

    @Test
    fun aBaseMissingASegmentIsNotReceivedUntilTheSegmentIsThere() = runTest {
        val (cloud, planted) = cloudWithSegments(3)
        val delta = cloud.plantDelta(generationOf(cloud), x, 1, feed("fDelta"))
        val (late, bytes) = planted.segments[1]
        cloud.files.remove(late.fileName)
        val c = plainDevice("c", cloud)
        c.syncOk()
        assertFalse(planted.base.fileName in c.applied(), "the base is not recorded as received")
        assertTrue(delta.fileName in c.applied() && c.db.hasFeed("fDelta"), "a delta the base covers is received itself")

        now += 60_000
        c.syncOk()
        assertFalse(planted.base.fileName in c.applied())

        cloud.put(late.fileName, bytes)
        val downloads = cloud.downloadCount
        now += 60_000
        c.syncOk()
        assertReceived(c, planted)
        assertTrue(cloud.downloadCount - downloads <= 2, "what was merged is not downloaded again: ${cloud.downloadCount - downloads}")
    }

    @Test
    fun aSegmentTheListingHidesIsStillDownloaded() = runTest {
        val (cloud, planted) = cloudWithSegments(2)
        cloud.listingHides = { it == planted.segments[0].first.fileName }
        val c = plainDevice("c", cloud)
        c.syncOk()
        assertReceived(c, planted)
    }

    @Test
    fun aReceiveStoppedBetweenSegmentsGoesOnFromThere() = runTest {
        val (cloud, planted) = cloudWithSegments(3)
        var merges = 0
        val c = plainDevice("c", cloud)
        c.repo.testHook = { point, _ -> if (point == SyncHookPoint.BEFORE_SEGMENT_MERGE && ++merges == 3) throw SimulatedCrash() }
        assertFailsWith<SimulatedCrash> { c.repo.sync() }
        assertNotReceived(c, planted)
        assertEquals(2, c.articles().size, "each segment is merged on its own")
        assertEquals(2, planted.segments.count { it.first.fileName in c.applied() })

        c.restart()
        val merged = mutableListOf<String>()
        c.repo.testHook = { point, name -> if (point == SyncHookPoint.BEFORE_SEGMENT_MERGE) merged += name }
        now += 60_000
        c.syncOk()
        assertReceived(c, planted)
        assertEquals(1, merged.size, "only the segment left: $merged")
    }

    @Test
    fun aNetworkThatStopsAllowingBulkTransfersDefersTheRest() = runTest {
        val (cloud, planted) = cloudWithSegments(6)
        val net = Net()
        val c = plainDevice("c", cloud, automaticSyncScopeFlow = net.flow, hook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_SEGMENT_MERGE) net.set(NetworkCondition(metered = true, dataSaver = false))
        })
        c.repo.sync(SyncTrigger.AUTOMATIC)
        assertNotReceived(c, planted)
        assertEquals(4, c.articles().size, "the segments being downloaded are merged, no further one is")

        net.set(NetworkCondition.UNRESTRICTED)
        c.repo.testHook = null
        now += 60_000
        c.syncOk()
        assertReceived(c, planted)
    }

    @Test
    fun aFailedSegmentDownloadFailsTheSyncAndIsRetried() = runTest {
        val (cloud, planted) = cloudWithSegments(2)
        val failing = planted.segments[1].first.fileName
        cloud.downloadHook = { if (it == failing) cloud.queueDownload(Result.Err(CloudStorageException("HTTP 503"))) }
        val c = plainDevice("c", cloud)
        assertIs<CloudStorageException>(assertIs<Result.Err>(c.repo.sync()).exception)
        assertNotReceived(c, planted)
        cloud.downloadHook = null
        now += 60_000
        c.syncOk()
        assertReceived(c, planted)
    }

    @Test
    fun aDamagedSegmentOrOneOfAnUnknownFeedIsUnusableData() = runTest {
        val (damaged, planted) = cloudWithSegments(1)
        damaged.put(planted.segments[0].first.fileName, "not gzip".encodeToByteArray())
        val (dangling, _) = cloudWithSegments(1, feed("another"))
        for ((label, cloud) in listOf("damaged" to damaged, "dangling" to dangling)) {
            val c = plainDevice(label, cloud)
            assertIs<CloudDataIncompatibleException>(assertIs<Result.Err>(c.repo.sync(), label).exception, label)
            assertEquals(null, c.cursorOf(x), label)
            assertEquals(emptyList(), c.articles(), label)
        }
    }

    /** A sender never cuts a row, so a segment is as large as its largest article needs: it is no damaged one. */
    @Test
    fun aSegmentOfOneHugeArticleIsReceived() = slowTest {
        val (cloud, _) = cloudWithSegments(0)
        val huge = segmentFile(
            generationOf(cloud), x, 9, article("x1", "fx"), "UPDATE articles SET title = hex(zeroblob(${KS_RECEIVE_MAX_BYTES / 2}))",
        )
        cloud.put(huge.first.fileName, huge.second)
        cloud.plantBase(generationOf(cloud), x, mapOf(x to 1L), feed("fx"), partRow(huge))
        val c = plainDevice("c", cloud)
        c.syncOk()
        assertEquals(listOf(1), c.articles())
    }

    /** c knows the base's feed under a smaller id of the same address: the segment's article goes under c's. */
    @Test
    fun aSegmentsArticleFollowsItsFeedToTheIdThisDeviceHasItUnder() = runTest {
        val (cloud, _) = cloudWithSegments(1, feed("fx", url = "https://same/"))
        val c = plainDevice("c", cloud)
        c.db.insertFeed("ea", now = 1, url = "https://same/")
        c.syncOk()
        val feeds = c.db.feedsQueries.getAllIncludingDeleted().executeAsList().map { it.id }
        assertEquals(1, feeds.count { it == "ea" || it == "fx" }, "one feed: $feeds")
        val owners = TransportFixtures.rows(c.file, "SELECT feed_id FROM articles")
        assertEquals(listOf(feeds.single { it == "ea" || it == "fx" }), owners)
    }

    @Test
    fun aGenerationsBaseMissingASegmentIsReceivedAfterTheGenerationWasLeft() = runTest {
        val cloud = FakeCloudStorage()
        val a = plainDevice("a", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val g1 = generationOf(cloud)
        val planted = cloud.plantSegmented(g1, listOf(article("x1", "fx"), article("x2", "fx")), feed("fx"))
        val (late, bytes) = planted.segments[1]
        cloud.files.remove(late.fileName)
        cloud.files.remove(SYNC_POINTER_PATH.removePrefix("/"))
        repeat(2) {
            now += 60_000
            a.syncOk()
            assertTrue(g1 in trailing(a) && planted.base.fileName !in trailing(a).getValue(g1), "left unseen: ${trailing(a)}")
        }
        assertFalse(2 in a.articles())
        val delta = cloud.plantDelta(g1, "1fffffff-ffff-4fff-bfff-ffffffffffff", 1, feed("fDelta"))
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fDelta") && delta.fileName in trailing(a).getValue(g1), "the other files do not wait for the segment")
        assertFalse(planted.base.fileName in trailing(a).getValue(g1))

        cloud.put(late.fileName, bytes)
        now += 60_000
        a.syncOk()
        assertEquals(listOf(1, 2), a.articles())
        assertTrue(planted.base.fileName in trailing(a).getValue(g1))
        val c = plainDevice("c", cloud)
        c.syncOk()
        assertEquals(listOf(1, 2), c.articles(), "the new generation has them through a")
    }

    /** a, which left generation g1 for one of its own. */
    private suspend fun TestScope.leftGeneration(hook: suspend (SyncHookPoint, String) -> Unit = { _, _ -> }): Triple<FakeCloudStorage, SyncDevice, String> {
        val cloud = FakeCloudStorage()
        val a = plainDevice("a", cloud, hook = hook)
        a.syncOk()
        val g1 = generationOf(cloud)
        cloud.files.remove(SYNC_POINTER_PATH.removePrefix("/"))
        now += 60_000
        a.syncOk()
        return Triple(cloud, a, g1)
    }

    @Test
    fun anUnusableSegmentOfALeftGenerationLeavesOnlyItselfUnmerged() = runTest {
        val (cloud, a, g1) = leftGeneration()
        // The first by name, so it is folded before the damaged one is met.
        cloud.plantBase(g1, "00000000-ffff-4fff-bfff-ffffffffffff", emptyMap(), feed("fGood"))
        val rows = listOf(article("x1", "fx"), article("x2", "fUnknown"), article("x3", "fx"))
        val planted = cloud.plantSegmented(g1, rows, feed("fx"))
        cloud.put(planted.segments[0].first.fileName, "not gzip".encodeToByteArray())
        // The last by name.
        cloud.plantDelta(g1, "ffffffff-ffff-4fff-bfff-ffffffffffff", 1, feed("fDelta"))
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fGood"), "what was fetched before is merged")
        assertTrue(a.db.hasFeed("fx"), "the base's own rows are merged")
        assertEquals(listOf(3), a.articles(), "and the segment that is sound")
        assertTrue(a.db.hasFeed("fDelta"), "and what comes after")
        assertTrue(planted.base.fileName in trailing(a).getValue(g1), "seen: ${trailing(a)}")
        val c = plainDevice("c", cloud)
        c.syncOk()
        assertEquals(listOf(3), c.articles(), "the new generation has it through a")
    }

    /**
     * An unusable segment does not make its base count as received while another segment is still missing: what the missing one
     * holds would never be merged.
     */
    @Test
    fun aBaseOfALeftGenerationWithAnUnusableSegmentStillWaitsForAMissingOne() = runTest {
        val (cloud, a, g1) = leftGeneration()
        val planted = cloud.plantSegmented(g1, listOf(article("x1", "fx"), article("x2", "fx")), feed("fx"))
        cloud.put(planted.segments[0].first.fileName, "not gzip".encodeToByteArray())
        val (late, bytes) = planted.segments[1]
        cloud.files.remove(late.fileName)
        now += 60_000
        a.syncOk()
        assertFalse(planted.base.fileName in trailing(a).getValue(g1))
        cloud.put(late.fileName, bytes)
        now += 60_000
        a.syncOk()
        assertEquals(listOf(2), a.articles())
        assertTrue(planted.base.fileName in trailing(a).getValue(g1))
    }

    /** Forced by overwriting the fold file: a fold of files that passed validation merges cleanly. */
    @Test
    fun aSegmentWhoseOwnMergeFindsItUnusableLeavesOnlyItselfUnmerged() = runTest {
        lateinit var device: SyncDevice
        var unusable: Set<String>? = null
        val (cloud, a, g1) = leftGeneration { point, name ->
            if (point == SyncHookPoint.BEFORE_TRAILING_MERGE && unusable?.contains(name) == true) {
                File(device.tempDir, "ks-trailing.db").writeBytes("not a database".encodeToByteArray())
            }
        }
        device = a
        val planted = cloud.plantSegmented(g1, listOf(article("x1", "fx"), article("x2", "fx")), feed("fx"))
        // The merge of everything, then the one of the first segment.
        unusable = setOf("", planted.segments[0].first.fileName)
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fx"))
        assertEquals(listOf(2), a.articles())
        assertTrue(planted.base.fileName in trailing(a).getValue(g1), "seen: ${trailing(a)}")
    }

    /** Whatever a device that folds makes of such a base, none of the articles in its segments may be missing from the result. */
    @Test
    fun aFoldNeverLosesTheArticlesOfABasesSegments() = runTest {
        val cloud = FakeCloudStorage()
        // In the generation before the base is: it sends none of the articles itself.
        val folding = device("folding", cloud, compactionAllowed = { true })
        folding.syncOk()
        val generation = generationOf(cloud)
        val planted = cloud.plantSegmented(generation, (1..3).map { article("x$it", "fx", content = "body $it") }, feed("fx"))
        // More than the base's own size: enough to fold.
        val text = Random(1).let { r -> String(CharArray(60_000) { 'a' + r.nextInt(26) }) }
        cloud.plantDelta(generation, x, 2, feed("fx"), article("x4", "fx", content = text))
        val before = cloud.names()
        repeat(2) {
            now += 60_000
            folding.syncOk()
        }
        // A base made of it, if there is one, says it holds all this one does.
        if ((cloud.names() - before).mapNotNull(TransportFileName::parse).any { it.kind == TransportFileKind.BASE }) {
            cloud.files.remove(planted.base.fileName)
        }
        val c = plainDevice("c", cloud)
        c.syncOk()
        assertEquals((1..4).toList(), c.articles())
    }
}
