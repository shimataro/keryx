package works.merc.keryx.app.domain

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.test.TestScope
import works.merc.keryx.app.core.CLOUD_DB_GZ_PATH
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.OutboxPruneFixture
import works.merc.keryx.app.insert
import works.merc.keryx.app.insertFeed
import works.merc.keryx.app.insertFeedTag
import works.merc.keryx.app.insertFolder
import works.merc.keryx.app.insertGlobalSetting
import works.merc.keryx.app.insertTag
import works.merc.keryx.app.platform.DatabaseMerger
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
 *
 * The feed identity test covers the canonical-id mapping path (a feed and its `feed_tags` link moved onto the
 * smaller id); the tag / folder v2 identity path is not repeated here, since it reads its cloud rows through the
 * same canonical maps ([V2IdentitySql.cloudTable]) and [V2IdentityMergeTest] covers those maps themselves.
 */
class OutboxPruneTest {

    private val devices = mutableListOf<SyncDevice>()
    private var now = START_MS
    private val clock = Clock { now }
    private val ids = idSource(Random(ID_SEED))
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
        now += TICK_MS
    }

    private fun SyncDevice.column(sql: String): List<String> = driver.executeQuery(null, sql, { c ->
        QueryResult.Value(buildList { while (c.next().value) add(c.getString(0)!!) })
    }, 0).value

    private fun SyncDevice.exec(sql: String) {
        driver.execute(null, sql, 0)
    }

    private fun KeryxDatabase.insertArticle(
        id: String,
        feed: String,
        at: Long,
        content: String = DEFAULT_CONTENT,
        summary: String? = DEFAULT_SUMMARY,
        guid: String = "g-$id",
    ) {
        articlesQueries.insert(
            id = id, feed_id = feed, guid = guid, url = "https://site/$guid", title = "T $guid",
            summary = summary, content = content, author = null, published_at = 1, thumbnail_url = null,
            is_read = 0, read_at = null, is_starred = 0, starred_at = null, cached_at = at,
            search_text = "body", updated_at = at, created_at = at,
        )
    }

    private fun KeryxDatabase.markRead(id: String, at: Long) {
        articlesQueries.updateReadStatus(1, at, at, id)
    }

    /** A and B joined, holding feed `f1`, unread article `a1`, tag `t1` attached to `f1`, folder `d1`, setting `k`. */
    private suspend fun TestScope.joined(): Pair<SyncDevice, SyncDevice> {
        val a = device("a")
        a.db.insertFeed("f1", now = now)
        a.db.insertArticle("a1", "f1", at = now)
        a.db.insertTag("t1", "Tag", now = now)
        a.db.insertFeedTag("f1", "t1", now = now)
        a.db.insertFolder("d1", "Dir", now = now)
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
        assertEquals(DEFAULT_CONTENT, onB.content, "the light row never erases the body")
    }

    @Test
    fun aNewArticleBothDevicesCreatedIdenticallyWithContentAndSummaryIsNotSent() = slowTest {
        val (a, b) = joined()
        // Same id, same stamps, content AND summary on both: a tie, so the merge leaves A's row (summary raw) alone
        // while the cloud row's summary is already NULL (content exists).
        a.db.insertArticle("a2", "f1", at = now)
        b.db.insertArticle("a2", "f1", at = now)
        b.syncOk()
        tick()

        val (outbox, creates) = syncObserving(a)

        assertEquals(emptyList(), outbox, "a row equal to the cloud's needs no entry")
        assertEquals(0, creates)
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
    fun aNewArticleWhoseBodyDiffersAndStampWinsIsSentHeavyWithItsContent() = slowTest {
        val (a, b) = joined()
        b.db.insertArticle("a2", "f1", at = now, content = "<p>from b</p>")
        b.syncOk()
        tick()
        a.db.insertArticle("a2", "f1", at = now, content = "<p>from a</p>", summary = null)

        val (outbox, creates) = syncObserving(a)

        assertTrue(outbox.isNotEmpty() && outbox.all { it == "articles|a2||1" }, "a's body must travel: $outbox")
        assertEquals(1, creates)
        val sent = assertNotNull(cloud.bytesOf(cloud.written.last()))
        assertEquals(listOf(listOf<String?>("<p>from a</p>")), SyncFiles.query(sent, "SELECT content FROM articles WHERE id = 'a2'"))
        b.syncOk()
        assertEquals("<p>from a</p>", b.db.articlesQueries.getById("a2").executeAsOne().content)
    }

    @Test
    fun aTagRenameANewerOneOverwroteIsNotSent() = slowTest {
        val (a, b) = joined()
        a.db.tagsQueries.updateName(name = "A name", now = now, id = "t1")
        tick()
        b.db.tagsQueries.updateName(name = "B name", now = now, id = "t1")
        b.syncOk()
        tick()

        val (outbox, creates) = syncObserving(a)

        assertEquals(emptyList(), outbox)
        assertEquals(0, creates)
        assertEquals("B name", a.db.tagsQueries.getById("t1").executeAsOne().name)
    }

    @Test
    fun aTagRenameThatWinsIsStillSent() = slowTest {
        val (a, b) = joined()
        b.db.tagsQueries.updateName(name = "B name", now = now, id = "t1")
        b.syncOk()
        tick()
        a.db.tagsQueries.updateName(name = "A name", now = now, id = "t1")

        val (outbox, creates) = syncObserving(a)

        assertEquals(listOf("tags|t1||0"), outbox)
        assertEquals(1, creates)
        b.syncOk()
        assertEquals("A name", b.db.tagsQueries.getById("t1").executeAsOne().name)
    }

    @Test
    fun aTagColorChangeANewerOneOverwroteIsNotSent() = slowTest {
        val (a, b) = joined()
        a.db.tagsQueries.updateColor(color = "#aaaaaa", now = now, id = "t1")
        tick()
        b.db.tagsQueries.updateColor(color = "#bbbbbb", now = now, id = "t1")
        b.syncOk()
        tick()

        val (outbox, creates) = syncObserving(a)

        assertEquals(emptyList(), outbox)
        assertEquals(0, creates)
    }

    @Test
    fun aTagColorChangeThatWinsIsStillSent() = slowTest {
        val (a, b) = joined()
        b.db.tagsQueries.updateColor(color = "#bbbbbb", now = now, id = "t1")
        b.syncOk()
        tick()
        a.db.tagsQueries.updateColor(color = "#aaaaaa", now = now, id = "t1")

        val (outbox, _) = syncObserving(a)

        assertEquals(listOf("tags|t1||0"), outbox)
        b.syncOk()
        assertEquals("#aaaaaa", b.db.tagsQueries.getById("t1").executeAsOne().color)
    }

    @Test
    fun aFolderRenameANewerOneOverwroteIsNotSent() = slowTest {
        val (a, b) = joined()
        a.db.foldersQueries.updateName(name = "A dir", now = now, id = "d1")
        tick()
        b.db.foldersQueries.updateName(name = "B dir", now = now, id = "d1")
        b.syncOk()
        tick()

        val (outbox, creates) = syncObserving(a)

        assertEquals(emptyList(), outbox)
        assertEquals(0, creates)
    }

    @Test
    fun aFolderRenameThatWinsIsStillSent() = slowTest {
        val (a, b) = joined()
        b.db.foldersQueries.updateName(name = "B dir", now = now, id = "d1")
        b.syncOk()
        tick()
        a.db.foldersQueries.updateName(name = "A dir", now = now, id = "d1")

        val (outbox, _) = syncObserving(a)

        assertEquals(listOf("folders|d1||0"), outbox)
        b.syncOk()
        assertEquals("A dir", b.db.foldersQueries.getById("d1").executeAsOne().name)
    }

    @Test
    fun aFeedMoveANewerOneOverwroteIsNotSent() = slowTest {
        val (a, b) = joined()
        a.db.feedsQueries.updateFolder(folderId = "d1", updatedAt = now, folderUpdatedAt = now, id = "f1")
        tick()
        b.db.feedsQueries.updateFolder(folderId = "d1", updatedAt = now, folderUpdatedAt = now, id = "f1")
        b.syncOk()
        tick()

        val (outbox, creates) = syncObserving(a)

        // The raw folder assignment (ks_feed_folder_raw) is what the comparison reads for the folder columns.
        assertEquals(emptyList(), outbox)
        assertEquals(0, creates)
    }

    @Test
    fun aFeedMoveThatWinsIsStillSent() = slowTest {
        val (a, b) = joined()
        b.db.feedsQueries.updateFolder(folderId = "d1", updatedAt = now, folderUpdatedAt = now, id = "f1")
        b.syncOk()
        tick()
        a.db.feedsQueries.updateFolder(folderId = "d1", updatedAt = now, folderUpdatedAt = now, id = "f1")

        val (outbox, creates) = syncObserving(a)

        assertEquals(listOf("feeds|f1||0"), outbox)
        assertEquals(1, creates)
    }

    @Test
    fun feedsOfOneUrlFoldedOntoTheCanonicalIdDropTheirEntriesButNotTheEdge() = slowTest {
        val (a, b) = joined()
        val url = "https://same/feed"
        // The smaller id is canonical: A's feed moves onto B's id.
        a.db.insertFeed("fb", now = now, url = url)
        b.db.insertFeed("fa", now = now, url = url)
        // Same row in every column but its id, so that after the fold it equals the cloud's.
        a.exec("UPDATE feeds SET title = 'Same title' WHERE id = 'fb'")
        b.exec("UPDATE feeds SET title = 'Same title' WHERE id = 'fa'")
        a.db.insertFeedTag("fb", "t1", now = now)
        b.db.insertFeedTag("fa", "t1", now = now)
        b.syncOk()
        tick()

        val (outbox, _) = syncObserving(a)

        assertEquals(listOf("fa"), a.column("SELECT id FROM feeds WHERE url = '$url' AND deleted_at IS NULL"), "A's feed moved onto the canonical id")
        assertTrue(outbox.none { it.startsWith("feeds|") }, "the feed rows equal the cloud's: $outbox")
        assertTrue(outbox.none { it.startsWith("feed_tags|") }, "the link, mapped onto the canonical feed, equals the cloud's: $outbox")
        assertEquals(listOf("feed_edges|fa|fb|0"), outbox.filter { it.startsWith("feed_edges|") }, "the identity edge is sent by design")

        b.syncOk()
        for (d in listOf(a, b)) {
            assertEquals(listOf("fa"), d.column("SELECT id FROM feeds WHERE url = '$url' AND deleted_at IS NULL"), "${d.label} holds one live feed for the url")
        }
    }

    /**
     * An article's canonical id is the smallest id present for its key, so a row the cloud holds only under
     * a larger id must still be sent: pruning it (the cloud row, folded onto the smaller id, equals it)
     * would leave this device on an id no other device ever receives.
     */
    @Test
    fun anArticleWhoseCanonicalIdTheCloudNeverHeldIsStillSent() = slowTest {
        val (a, b) = joined()
        val url = "https://same/feed"
        // The feeds fold onto "fa" (B's). The same article (one guid) is held as "x1" by A and "y1" by B:
        // "x1" is the smaller, so it is the canonical id, yet the cloud only ever holds "y1".
        a.db.insertFeed("fb", now = now, url = url)
        b.db.insertFeed("fa", now = now, url = url)
        a.db.insertArticle("x1", "fb", at = now, guid = "shared")
        b.db.insertArticle("y1", "fa", at = now, guid = "shared")
        b.syncOk()
        tick()

        val (outbox, _) = syncObserving(a)

        assertEquals(listOf("x1"), a.column("SELECT id FROM articles WHERE guid = 'shared'"), "A's article keeps the smaller id")
        assertEquals(listOf("articles|x1||0"), outbox.filter { it.startsWith("articles|") }, "the id the cloud never held is sent, light as the cloud carries its body: $outbox")

        b.syncOk()
        for (d in listOf(a, b)) {
            assertEquals(listOf("x1"), d.column("SELECT id FROM articles WHERE guid = 'shared'"), "${d.label} holds the article under the canonical id")
        }
    }

    @Test
    fun aPreDeltaFileAbsorbedByTheLegacyWatchDoesNotPruneTheOutbox() = slowTest {
        val (a, _) = joined()
        a.db.insertGlobalSetting("k", "a", now = now)
        // An older build writes a full file holding exactly the row a changed locally.
        cloud.put(
            CLOUD_DB_GZ_PATH,
            PreDeltaFiles.database("INSERT INTO global_settings (key, value, updated_at) VALUES ('k', 'a', $now)"),
            rev = "older-build-1",
        )
        tick()

        val writtenBefore = cloud.written.size
        val (outbox, _) = syncObserving(a)

        // keryx.db.gz never reaches a device that receives only deltas, so a row equal to it must still be sent.
        assertEquals(listOf("global_settings|k||0"), outbox)
        // The same sync also writes the legacy watch's own files, so count the deltas among what it wrote.
        val deltas = cloud.written.drop(writtenBefore).filter { TransportFileName.parse(it)?.kind == TransportFileKind.DELTA }
        assertEquals(1, deltas.size, "written: ${cloud.written.drop(writtenBefore)}")
        val delta = deltas.single()
        val sent = assertNotNull(cloud.bytesOf(delta))
        assertEquals(listOf(listOf<String?>("a")), SyncFiles.query(sent, "SELECT value FROM global_settings WHERE key = 'k'"))
    }

    /**
     * The scenario shared with the Apple and Android platform smoke tests ([OutboxPruneFixture]), run through
     * [DatabaseMerger.mergeTransport] on a plain local file and a transport file: every table's statement,
     * the article downgrade and the feed's raw-folder join included.
     */
    @Test
    fun theSharedFixtureLeavesOnlyTheEntriesOfRowsThatStillDiffer() {
        val local = TransportFixtures.localDb(*OutboxPruneFixture.LOCAL_STATEMENTS.toTypedArray())
        val transport = TransportFixtures.transportFile(
            TransportFixtures.deltaName(TransportFixtures.DEV_A, 1),
            *OutboxPruneFixture.TRANSPORT_STATEMENTS.toTypedArray(),
        )

        DatabaseMerger.mergeTransport(local.absolutePath, transport.absolutePath, MergeSql.transport + OutboxPruneSql.statements())

        assertEquals(OutboxPruneFixture.EXPECTED_OUTBOX, TransportFixtures.rows(local, OutboxPruneFixture.OUTBOX_QUERY))
    }

    @Test
    fun aRowWhoseDeletionBasisTheCloudDoesNotHaveKeepsItsEntry() {
        fun outboxAfter(local: Long?, cloud: Long?): List<String> {
            fun row(basis: Long?) = TransportFixtures.article("a1", "f1", content = "c", deletedAt = 50, deletedUpdatedAt = 50, deletedCachedAt = basis)
            val main = TransportFixtures.localDb(TransportFixtures.feed("f1"), row(local))
            TransportFixtures.exec(main, "DELETE FROM sync_outbox", "INSERT INTO sync_outbox (tbl, pk, heavy) VALUES ('articles', 'a1', 0)")
            val file = TransportFixtures.transportFile(TransportFixtures.deltaName(TransportFixtures.DEV_A, 1), TransportFixtures.feed("f1"), row(cloud))
            DatabaseMerger.mergeTransport(main.absolutePath, file.absolutePath, MergeSql.transport + OutboxPruneSql.statements())
            return TransportFixtures.rows(main, OutboxPruneFixture.OUTBOX_QUERY)
        }
        assertEquals(listOf("articles|a1||0"), outboxAfter(local = 20, cloud = 10))
        assertEquals(listOf("articles|a1||0"), outboxAfter(local = 20, cloud = null))
        // The merge takes the cloud's: nothing is left to send.
        assertEquals(emptyList(), outboxAfter(local = 10, cloud = 20))
        assertEquals(emptyList(), outboxAfter(local = null, cloud = 20))
        assertEquals(emptyList(), outboxAfter(local = 20, cloud = 20))
    }

    @Test
    fun aBodyIsStillSentUntilTheCloudHasItsTextAndNotJustItsName() {
        fun outboxAfter(
            vararg localRows: String,
            cloudHasText: Boolean,
            cloud: List<String> = emptyList(),
            gone: List<BodyFileName> = emptyList(),
        ): List<String> {
            val local = TransportFixtures.localDb(TransportFixtures.feed("f1"), *localRows)
            TransportFixtures.exec(local, "DELETE FROM sync_outbox", "INSERT INTO sync_outbox (tbl, pk, heavy) VALUES ('articles', 'a1', 1)")
            val transport = TransportFixtures.transportFile(
                TransportFixtures.deltaName(TransportFixtures.DEV_A, 1),
                TransportFixtures.feed("f1"),
                if (cloudHasText) TransportFixtures.article("a1", "f1", content = "c") else TransportFixtures.article("a1", "f1", namesContent = "c"),
                *cloud.toTypedArray(),
            )
            DatabaseMerger.mergeTransport(local.absolutePath, transport.absolutePath, MergeSql.transport + OutboxPruneSql.statements(gone))
            return TransportFixtures.rows(local, OutboxPruneFixture.OUTBOX_QUERY)
        }
        val held = TransportFixtures.article("a1", "f1", content = "c")
        assertEquals(listOf("articles|a1||1"), outboxAfter(held, cloudHasText = false))
        assertEquals(emptyList(), outboxAfter(held, cloudHasText = true))
        // Where the text is will do, but only if that is where all of it is.
        val pack = BodyFileName(1, 1, "ab".repeat(16))
        val piece = placeRow(storedBody("c"), pack, seq = 0, count = 2)
        assertEquals(listOf("articles|a1||1"), outboxAfter(held, cloudHasText = false, cloud = listOf(piece)))
        val whole = listOf(piece, placeRow(storedBody("c"), pack, seq = 1, count = 2))
        assertEquals(emptyList(), outboxAfter(held, cloudHasText = false, cloud = whole))
        // Not if that file is gone: a send that stood still for weeks leaves such a row, which its device receives itself.
        assertEquals(listOf("articles|a1||1"), outboxAfter(held, cloudHasText = false, cloud = whole, gone = listOf(pack)))
        // A device without the named text has nothing the cloud lacks, unless it knows of a place the cloud does not name:
        // another one there may be of a file that is gone.
        val named = TransportFixtures.article("a1", "f1", namesContent = "c")
        assertEquals(emptyList(), outboxAfter(named, cloudHasText = false))
        val other = BodyFileName(2, 1, "cd".repeat(16))
        val known = "INSERT INTO ks_body_location (hash, seq, count, pack) VALUES ('${storedBody("c").hash}', 0, 1, '${other.fileName}')"
        val first = placeRow(storedBody("c"), pack, seq = 0, count = 1)
        assertEquals(listOf("articles|a1||1"), outboxAfter(named, known, cloudHasText = false, cloud = listOf(first)))
        assertEquals(emptyList(), outboxAfter(named, known, cloudHasText = false, cloud = listOf(first, placeRow(storedBody("c"), other, seq = 0, count = 1))))
    }

    private companion object {
        const val START_MS = 1_700_000_000_000L
        const val ID_SEED = 4321
        const val TICK_MS = 1_000L
        const val DEFAULT_CONTENT = "<p>body</p>"
        const val DEFAULT_SUMMARY = "sum"
    }
}
