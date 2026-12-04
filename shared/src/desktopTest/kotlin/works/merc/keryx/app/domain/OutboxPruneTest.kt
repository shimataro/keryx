package works.merc.keryx.app.domain

import kotlinx.coroutines.test.TestScope
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.insertFeed
import works.merc.keryx.app.insertFeedTag
import works.merc.keryx.app.insertGlobalSetting
import works.merc.keryx.app.insertTag
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [OutboxPruneSql]: a receive's merge drops the outbox entries whose row it has made equal to the cloud's
 * (another device's newer change won, or the same version arrived), and turns a heavy article entry light
 * once the cloud carries the same body — so a sync sends nothing a receiver does not already get.
 *
 * Device A always has the local change and receives device B's file; the outbox is read from
 * [SyncDevice]'s `publishIdRemaps` hook, which runs after the merge has committed and before the send.
 */
class OutboxPruneTest {

    private val devices = mutableListOf<SyncDevice>()
    private var now = 1_700_000_000_000L
    private val clock = Clock { now }
    private val ids = idSource(Random(4321))
    private val cloud = FakeCloudStorage()

    /** Run on a device after each merge has committed, before it sends. */
    private var afterMerge: (SyncDevice) -> Unit = {}

    @AfterTest
    fun tearDown() {
        devices.forEach { it.close() }
    }

    private fun TestScope.device(label: String): SyncDevice {
        lateinit var d: SyncDevice
        d = SyncDevice(
            label, cloud, clock, backgroundScope, ids,
            compactionAllowed = { false },
            publishIdRemaps = { afterMerge(d) },
        ).also(devices::add)
        return d
    }

    private suspend fun SyncDevice.syncOk() {
        val result = repo.sync(SyncTrigger.MANUAL)
        assertIs<Result.Ok<Unit>>(result, "$label: $result")
    }

    private fun tick() {
        now += 1_000
    }

    private fun KeryxDatabase.insertArticle(id: String, feed: String, at: Long, content: String = "<p>body</p>", summary: String? = "sum") {
        articlesQueries.insert(
            id = id, feed_id = feed, guid = "g-$id", url = "https://site/$id", title = "T $id",
            summary = summary, content = content, author = null, published_at = 1, thumbnail_url = null,
            is_read = 0, read_at = null, is_starred = 0, starred_at = null, cached_at = at,
            search_text = "body", updated_at = at, created_at = at,
        )
    }

    private fun KeryxDatabase.markRead(id: String, at: Long) {
        articlesQueries.updateReadStatus(1, at, at, id)
    }

    /** A and B joined, holding feed `f1`, unread article `a1`, tag `t1` attached to `f1`, setting `k`. */
    private suspend fun TestScope.joined(): Pair<SyncDevice, SyncDevice> {
        val a = device("a")
        a.db.insertFeed("f1", now = now)
        a.db.insertArticle("a1", "f1", at = now)
        a.db.insertTag("t1", "Tag", now = now)
        a.db.insertFeedTag("f1", "t1", now = now)
        a.db.insertGlobalSetting("k", "0", now = now)
        a.syncOk()
        tick()
        val b = device("b")
        b.syncOk()
        tick()
        a.syncOk()
        tick()
        assertEquals(emptyList(), a.outbox(), "a starts with nothing to send")
        assertEquals(emptyList(), b.outbox(), "b starts with nothing to send")
        return a to b
    }

    /** Syncs [d], returning its outbox as the merge left it (`tbl|pk|pk2|heavy`) and how many files it created. */
    private suspend fun syncObserving(d: SyncDevice): Pair<List<String>, Int> {
        var seen: List<String>? = null
        afterMerge = { if (it === d) seen = it.outbox().map { e -> "${e.tbl}|${e.pk}|${e.pk2 ?: ""}|${e.heavy}" } }
        val creates = cloud.createCount
        d.syncOk()
        afterMerge = {}
        return assertNotNull(seen, "${d.label} merged nothing") to cloud.createCount - creates
    }

    @Test
    fun aReadChangeANewerOneOverwroteIsNotSent() = slowTest {
        val (a, b) = joined()
        a.db.markRead("a1", now)
        tick()
        b.db.markRead("a1", now)
        b.syncOk()
        tick()

        val (outbox, creates) = syncObserving(a)

        // B's file carries a1 as a light row (a read change); a's would be one too.
        assertEquals(emptyList(), outbox, "the merge made a's read change redundant")
        assertEquals(0, creates, "a sync with nothing left to send uploads nothing")
    }

    @Test
    fun aReadChangeThatWinsIsStillSent() = slowTest {
        val (a, b) = joined()
        b.db.markRead("a1", now)
        b.syncOk()
        tick()
        a.db.markRead("a1", now)

        val (outbox, creates) = syncObserving(a)

        assertEquals(listOf("articles|a1||0"), outbox, "a's newer read stamp still has to reach b")
        assertEquals(1, creates)
        b.syncOk()
        assertEquals(
            a.db.articlesQueries.getById("a1").executeAsOne().read_at,
            b.db.articlesQueries.getById("a1").executeAsOne().read_at,
        )
    }

    @Test
    fun aNewArticleTheCloudCarriesWithANewerBodyIsSentLight() = slowTest {
        val (a, b) = joined()
        val createdOnA = now
        a.db.insertArticle("a2", "f1", at = createdOnA)
        tick()
        b.db.insertArticle("a2", "f1", at = now)
        b.syncOk()
        tick()

        val (outbox, creates) = syncObserving(a)

        // created_at is the earlier one, A's, so the row still differs from the cloud's — but not its body.
        assertTrue(outbox.isNotEmpty() && outbox.all { it == "articles|a2||0" }, "light entry only: $outbox")
        assertEquals(1, creates)
        val sent = assertNotNull(cloud.bytesOf(cloud.written.last()))
        assertEquals(listOf(listOf<String?>(null, null)), SyncFiles.query(sent, "SELECT content, summary FROM articles WHERE id = 'a2'"))

        b.syncOk()
        val onB = b.db.articlesQueries.getById("a2").executeAsOne()
        assertEquals(createdOnA, onB.created_at, "the earlier creation still reaches b")
        assertEquals("<p>body</p>", onB.content, "the light row never erases the body")
    }

    @Test
    fun aNewArticleWhoseBodyStampWinsIsSentHeavy() = slowTest {
        val (a, b) = joined()
        b.db.insertArticle("a2", "f1", at = now)
        b.syncOk()
        tick()
        a.db.insertArticle("a2", "f1", at = now)

        val (outbox, _) = syncObserving(a)

        assertTrue(outbox.isNotEmpty() && outbox.all { it == "articles|a2||1" }, "a's newer body stamp must travel: $outbox")
    }

    @Test
    fun overwrittenSettingTitleAndLinkChangesAreNotSent() = slowTest {
        val (a, b) = joined()
        a.db.insertGlobalSetting("k", "a", now = now)
        a.db.feedsQueries.updateCustomTitle("A", now, now, "f1")
        a.db.insertFeedTag("f1", "t1", now = now, deletedAt = now)
        tick()
        b.db.insertGlobalSetting("k", "b", now = now)
        b.db.feedsQueries.updateCustomTitle("B", now, now, "f1")
        b.db.insertFeedTag("f1", "t1", now = now, deletedAt = now)
        b.syncOk()
        tick()

        val (outbox, creates) = syncObserving(a)

        assertEquals(emptyList(), outbox)
        assertEquals(0, creates)
    }

    @Test
    fun aLocalWriteRightAfterTheMergeIsSent() = slowTest {
        val (a, b) = joined()
        a.db.markRead("a1", now)
        tick()
        b.db.markRead("a1", now)
        b.syncOk()
        tick()

        // Between the merge's commit and the send: the pruned key is written again.
        afterMerge = { if (it === a) a.db.articlesQueries.updateStarStatus(1, now, now, "a1") }
        val creates = cloud.createCount
        a.syncOk()
        afterMerge = {}

        assertEquals(1, cloud.createCount - creates, "the write after the merge is sent")
        b.syncOk()
        assertEquals(1L, b.db.articlesQueries.getById("a1").executeAsOne().is_starred)
    }

    @Test
    fun thePreDeltaMergeDoesNotPrune() {
        assertTrue(OutboxPruneSql.statements.none { it in MergeSql.all })
    }
}
