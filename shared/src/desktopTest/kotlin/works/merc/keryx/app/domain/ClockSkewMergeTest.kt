package works.merc.keryx.app.domain

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.InMemoryFaviconMissStore
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.data.local.FtsSearch
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.data.remote.FaviconResolver
import works.merc.keryx.app.data.remote.FeedFetcher
import works.merc.keryx.app.fileDb
import works.merc.keryx.app.ftsManagerIndexed
import works.merc.keryx.app.insert
import works.merc.keryx.app.insertFeed
import works.merc.keryx.app.insertFeedTag
import works.merc.keryx.app.insertFolder
import works.merc.keryx.app.insertGlobalSetting
import works.merc.keryx.app.insertTag
import works.merc.keryx.app.platform.DatabaseMerger
import works.merc.keryx.app.stampArticleDeleted
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * What the last-write-wins stamps do when device clocks disagree.
 *
 * Every last-write-wins stamp is written as `MAX(now, previous + 1)` (docs/db-schema.md), so a write
 * made on top of a value this device already holds is stamped above that value's stamp even when the
 * device's own clock is far behind the clock of the device that wrote it. That is what keeps the
 * *causal* order: an edit made after seeing another device's value always beats it.
 *
 * Part A: device A's clock is far ahead and it wrote a value stamped 10 000; device B has received
 * that value (the same state is set in both databases), and then — its clock reading only 500 —
 * writes the same field. B's stamp must be at least 10 001, and the merge must keep B's value in both
 * directions: B merging A's file, and A merging B's file.
 *
 * Part B: two edits that did *not* see each other (each device syncs only afterwards), made on
 * devices whose clocks are an hour apart, converge deterministically — both devices end up with the
 * value that carries the greater stamp. When the device with the clock that runs ahead edited
 * first in real time, the later-in-real-time edit made on the slow clock loses. That is the
 * specified behaviour, not a defect: last-write-wins orders concurrent edits by their stamps, not by
 * when they really happened (docs/sync-architecture.md "Design Philosophy" — the algorithm cannot
 * know real time across devices, and only requires every device to settle on the same value). The
 * result must not depend on which device syncs first.
 */
class ClockSkewMergeTest {

    // ---------------------------------------------------------------------------------------------
    // Part A: causal order under clock skew
    // ---------------------------------------------------------------------------------------------

    private fun insertArticle(
        db: KeryxDatabase,
        id: String, feed: String, guid: String,
        isRead: Long = 0, readAt: Long? = null, updatedAt: Long,
        content: String? = "c",
        isStarred: Long = 0, starredAt: Long? = null,
    ) {
        db.articlesQueries.insert(
            id = id, feed_id = feed, guid = guid, url = "u", title = "T",
            summary = null, content = content, author = null, published_at = null, thumbnail_url = null,
            is_read = isRead, read_at = readAt, is_starred = isStarred, starred_at = starredAt, cached_at = updatedAt,
            search_text = content ?: "", updated_at = updatedAt, created_at = 0,
        )
    }

    private fun scalarLong(driver: SqlDriver, sql: String): Long? =
        driver.executeQuery(
            null, sql,
            { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0) else null) },
            0,
        ).value

    private fun reopen(file: File): Pair<SqlDriver, KeryxDatabase> {
        val driver = JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}")
        return driver to KeryxDatabase(driver)
    }

    /**
     * Builds the same state on A's and B's file with [setup] (which includes A's far-ahead write),
     * performs [write] on B alone (its clock reads 500), asserts B's [stamp] moved to at least 10 001,
     * then merges in both directions — B's file into A's database and A's file into B's — and runs
     * [verify] on the merged database each time: both sides must end with B's value.
     */
    private fun skewed(
        setup: (KeryxDatabase, SqlDriver) -> Unit,
        write: (KeryxDatabase, SqlDriver) -> Unit,
        stamp: (KeryxDatabase, SqlDriver) -> Long?,
        verify: (KeryxDatabase, SqlDriver) -> Unit,
    ) {
        for (bIsLocal in listOf(true, false)) {
            val (aFile, aDriver, aDb) = fileDb()
            setup(aDb, aDriver)
            val (bFile, bDriver, bDb) = fileDb()
            setup(bDb, bDriver)

            write(bDb, bDriver)
            val written = assertNotNull(stamp(bDb, bDriver), "B's write left no stamp")
            assertTrue(written >= 10_001L, "B (clock 500) stamped $written, not above A's 10000")
            aDriver.close()
            bDriver.close()

            val (local, cloud) = if (bIsLocal) bFile to aFile else aFile to bFile
            DatabaseMerger.merge(local.absolutePath, cloud.absolutePath, 1L, MergeSql.all)

            val (verifyDriver, verifyDb) = reopen(local)
            try {
                verify(verifyDb, verifyDriver)
            } finally {
                verifyDriver.close()
            }
        }
    }

    // ---- articles: read ----

    private fun setupReadFixture(db: KeryxDatabase) {
        db.insertFeed("f1", now = 100)
        insertArticle(db, "a1", "f1", "g1", isRead = 0, readAt = 100, updatedAt = 100)
    }

    @Test
    fun aMarkReadOnASlowClockStaysAfterAFastClocksUnread() = skewed(
        setup = { db, _ ->
            setupReadFixture(db)
            db.articlesQueries.updateReadStatus(1L, 10_000L, 10_000L, "a1") // A: read
        },
        write = { db, _ -> db.articlesQueries.updateReadStatus(0L, 500L, 500L, "a1") }, // B: unread again
        stamp = { db, _ -> db.articlesQueries.getById("a1").executeAsOne().read_at },
        verify = { db, _ ->
            val article = db.articlesQueries.getById("a1").executeAsOne()
            assertEquals(0L, article.is_read)
            assertTrue(article.read_at!! >= 10_001L)
        },
    )

    private fun markAllReadAfterAUnread(markAllRead: (KeryxDatabase) -> Unit) = skewed(
        // A read the article and un-read it again (its stamp now 10 001); B marks all read at 500.
        setup = { db, _ ->
            db.insertFolder("d1", "One", now = 100)
            db.insertTag("t1", "tag", now = 100)
            db.insertFeed("f1", now = 100, folderId = "d1")
            db.insertFeedTag("f1", "t1", now = 100)
            insertArticle(db, "a1", "f1", "g1", isRead = 0, readAt = 100, updatedAt = 100)
            db.articlesQueries.updateReadStatus(1L, 10_000L, 10_000L, "a1")
            db.articlesQueries.updateReadStatus(0L, 10_000L, 10_000L, "a1")
        },
        write = { db, _ -> markAllRead(db) },
        stamp = { db, _ -> db.articlesQueries.getById("a1").executeAsOne().read_at },
        verify = { db, _ ->
            val article = db.articlesQueries.getById("a1").executeAsOne()
            assertEquals(1L, article.is_read)
            assertTrue(article.read_at!! >= 10_002L)
        },
    )

    @Test
    fun markAllReadAllOnASlowClockBeatsAFastClocksEarlierUnread() =
        markAllReadAfterAUnread { it.articlesQueries.markAllReadAll(500L, 500L) }

    @Test
    fun markAllReadByFeedOnASlowClockBeatsAFastClocksEarlierUnread() =
        markAllReadAfterAUnread { it.articlesQueries.markAllReadByFeed(500L, 500L, "f1") }

    @Test
    fun markAllReadByTagOnASlowClockBeatsAFastClocksEarlierUnread() =
        markAllReadAfterAUnread { it.articlesQueries.markAllReadByTag(500L, 500L, "t1") }

    @Test
    fun markAllReadByFolderOnASlowClockBeatsAFastClocksEarlierUnread() =
        markAllReadAfterAUnread { it.articlesQueries.markAllReadByFolder(500L, 500L, "d1") }

    // ---- articles: star ----

    @Test
    fun anUnstarOnASlowClockStaysAfterAFastClocksStar() = skewed(
        setup = { db, _ ->
            db.insertFeed("f1", now = 100)
            insertArticle(db, "a1", "f1", "g1", updatedAt = 100, isStarred = 0, starredAt = 100)
            db.articlesQueries.updateStarStatus(1L, 10_000L, 10_000L, "a1") // A: star
        },
        write = { db, _ -> db.articlesQueries.updateStarStatus(0L, 500L, 500L, "a1") }, // B: unstar
        stamp = { db, _ -> db.articlesQueries.getById("a1").executeAsOne().starred_at },
        verify = { db, _ ->
            val article = db.articlesQueries.getById("a1").executeAsOne()
            assertEquals(0L, article.is_starred)
            assertTrue(article.starred_at!! >= 10_001L)
        },
    )

    // ---- articles: deletion ----

    @Test
    fun aCacheCleanupOnASlowClockBeatsAFastClocksEarlierUndelete() = skewed(
        // 11 articles in one feed: cleanup expires a00. A undeleted it at 10 000 (both sides hold that).
        setup = { db, driver ->
            db.insertFeed("f1", now = 100)
            for (i in 0..10) insertArticle(db, "a%02d".format(i), "f1", "g$i", updatedAt = 100)
            driver.stampArticleDeleted("a00", deletedAt = null, deletedUpdatedAt = 10_000L)
        },
        write = { db, _ -> db.articlesQueries.softDeleteExpired(500L, 500L, 500L, 1000L) },
        stamp = { db, _ -> db.articlesQueries.getById("a00").executeAsOne().deleted_updated_at },
        verify = { db, _ ->
            val article = db.articlesQueries.getById("a00").executeAsOne()
            assertEquals(500L, article.deleted_at)
            assertTrue(article.deleted_updated_at!! >= 10_001L)
            assertTrue(db.articlesQueries.watchAll().executeAsList().none { it.id == "a00" })
        },
    )

    @Test
    fun anUnstarUndeleteOnASlowClockBeatsAFastClocksEarlierDeletion() = skewed(
        // A's cleanup deleted the starred article at 10 000 (both sides hold it); B unstars it at 500,
        // which stamps an undelete above the deletion so it stays visible.
        setup = { db, driver ->
            db.insertFeed("f1", now = 100)
            insertArticle(db, "a1", "f1", "g1", updatedAt = 100, isStarred = 1, starredAt = 100)
            driver.stampArticleDeleted("a1", deletedAt = 10_000L)
        },
        write = { db, _ -> db.articlesQueries.updateStarStatus(0L, 500L, 500L, "a1") },
        stamp = { db, _ -> db.articlesQueries.getById("a1").executeAsOne().deleted_updated_at },
        verify = { db, _ ->
            val article = db.articlesQueries.getById("a1").executeAsOne()
            assertEquals(0L, article.is_starred)
            assertNull(article.deleted_at)
            assertTrue(article.deleted_updated_at!! >= 10_001L)
            assertEquals(listOf("a1"), db.articlesQueries.watchAll().executeAsList().map { it.id })
        },
    )

    // ---- articles: body ----

    @Test
    fun aBodyChangeOnASlowClockBeatsAFastClocksEarlierBody() = skewed(
        setup = { db, _ ->
            db.insertFeed("f1", now = 100)
            insertArticle(db, "a1", "f1", "g1", updatedAt = 100, content = "v0")
            insertArticle(db, "a1", "f1", "g1", updatedAt = 10_000L, content = "from A")
        },
        write = { db, _ -> insertArticle(db, "a1", "f1", "g1", updatedAt = 500L, content = "from B") },
        stamp = { db, _ -> db.articlesQueries.getById("a1").executeAsOne().body_updated_at },
        verify = { db, _ ->
            val article = db.articlesQueries.getById("a1").executeAsOne()
            assertEquals("from B", article.content)
            assertTrue(article.body_updated_at!! >= 10_001L)
        },
    )

    // ---- feeds ----

    @Test
    fun aFolderMoveOnASlowClockBeatsAFastClocksEarlierMove() = skewed(
        setup = { db, _ ->
            db.insertFolder("d1", "One", now = 100)
            db.insertFolder("d2", "Two", now = 100)
            db.insertFolder("d3", "Three", now = 100)
            db.insertFeed("f1", now = 100, folderId = "d1")
            db.feedsQueries.updateFolder(folderId = "d2", updatedAt = 10_000L, folderUpdatedAt = 10_000L, id = "f1")
        },
        write = { db, _ -> db.feedsQueries.updateFolder(folderId = "d3", updatedAt = 500L, folderUpdatedAt = 500L, id = "f1") },
        stamp = { db, _ -> db.feedsQueries.getById("f1").executeAsOne().folder_updated_at },
        verify = { db, _ ->
            val feed = db.feedsQueries.getById("f1").executeAsOne()
            assertEquals("d3", feed.folder_id)
            assertTrue(feed.folder_updated_at!! >= 10_001L)
        },
    )

    @Test
    fun aSortOrderChangeOnASlowClockBeatsAFastClocksEarlierOne() = skewed(
        setup = { db, _ ->
            db.insertFeed("f1", now = 100)
            db.feedsQueries.updateSortOrder(5L, 10_000L, 10_000L, "f1")
        },
        write = { db, _ -> db.feedsQueries.updateSortOrder(9L, 500L, 500L, "f1") },
        stamp = { db, _ -> db.feedsQueries.getById("f1").executeAsOne().sort_order_updated_at },
        verify = { db, _ ->
            val feed = db.feedsQueries.getById("f1").executeAsOne()
            assertEquals(9L, feed.sort_order)
            assertTrue(feed.sort_order_updated_at!! >= 10_001L)
        },
    )

    @Test
    fun aRenameOnASlowClockBeatsAFastClocksEarlierRename() = skewed(
        setup = { db, _ ->
            db.insertFeed("f1", now = 100)
            db.feedsQueries.updateCustomTitle("From A", 10_000L, 10_000L, "f1")
        },
        write = { db, _ -> db.feedsQueries.updateCustomTitle("From B", 500L, 500L, "f1") },
        stamp = { db, _ -> db.feedsQueries.getById("f1").executeAsOne().custom_title_updated_at },
        verify = { db, _ ->
            val feed = db.feedsQueries.getById("f1").executeAsOne()
            assertEquals("From B", feed.custom_title)
            assertTrue(feed.custom_title_updated_at!! >= 10_001L)
        },
    )

    @Test
    fun anUnsubscribeOnASlowClockBeatsAFastClocksEarlierResubscribe() = skewed(
        setup = { db, _ ->
            db.insertFeed("f1", now = 100)
            db.feedsQueries.stampResubscribed(10_000L, "f1") // A re-subscribed at 10 000
        },
        write = { db, _ -> db.feedsQueries.softDelete(500L, 500L, 500L, "f1") },
        stamp = { db, _ -> db.feedsQueries.getById("f1").executeAsOne().deleted_updated_at },
        verify = { db, _ ->
            val feed = db.feedsQueries.getById("f1").executeAsOne()
            assertEquals(500L, feed.deleted_at)
            assertTrue(feed.deleted_updated_at!! >= 10_001L)
        },
    )

    @Test
    fun aResubscribeOnASlowClockBeatsAFastClocksEarlierUnsubscribe() = skewed(
        setup = { db, _ ->
            db.insertFeed("f1", now = 100)
            db.feedsQueries.softDelete(10_000L, 10_000L, 10_000L, "f1") // A unsubscribed at 10 000
        },
        write = { db, _ ->
            db.insertFeed("f1", now = 500L) // the subscribe path: upsert clears deleted_at, then the stamp
            db.feedsQueries.stampResubscribed(500L, "f1")
        },
        stamp = { db, _ -> db.feedsQueries.getById("f1").executeAsOne().deleted_updated_at },
        verify = { db, _ ->
            val feed = db.feedsQueries.getById("f1").executeAsOne()
            assertNull(feed.deleted_at)
            assertTrue(feed.deleted_updated_at!! >= 10_001L)
        },
    )

    @Test
    fun aContentUpdateOnASlowClockBeatsAFastClocksEarlierContent() = skewed(
        setup = { db, _ ->
            db.insertFeed("f1", now = 100)
            db.feedsQueries.updateContent(site_url = null, title = "From A", description = null, updated_at = 10_000L, id = "f1")
        },
        write = { db, _ ->
            db.feedsQueries.updateContent(site_url = null, title = "From B", description = null, updated_at = 500L, id = "f1")
        },
        stamp = { db, _ -> db.feedsQueries.getById("f1").executeAsOne().updated_at },
        verify = { db, _ ->
            val feed = db.feedsQueries.getById("f1").executeAsOne()
            assertEquals("From B", feed.title)
            assertTrue(feed.updated_at >= 10_001L)
        },
    )

    // ---- feed_tags ----

    private fun feedTagStamp(driver: SqlDriver) =
        scalarLong(driver, "SELECT updated_at FROM feed_tags WHERE feed_id = 'f1' AND tag_id = 't1'")

    private fun feedTagAlive(driver: SqlDriver) =
        scalarLong(driver, "SELECT COUNT(*) FROM feed_tags WHERE feed_id = 'f1' AND tag_id = 't1' AND deleted_at IS NULL")

    @Test
    fun anAttachOnASlowClockBeatsAFastClocksEarlierDetach() = skewed(
        setup = { db, _ ->
            db.insertFeed("f1", now = 100)
            db.insertTag("t1", "tag", now = 100)
            db.insertFeedTag("f1", "t1", now = 100)
            db.insertFeedTag("f1", "t1", now = 10_000L, deletedAt = 10_000L) // A detached
        },
        write = { db, _ -> db.insertFeedTag("f1", "t1", now = 500L) }, // B attaches again
        stamp = { _, driver -> feedTagStamp(driver) },
        verify = { _, driver ->
            assertEquals(1L, feedTagAlive(driver))
            assertTrue(feedTagStamp(driver)!! >= 10_001L)
        },
    )

    @Test
    fun aDetachOnASlowClockBeatsAFastClocksEarlierAttach() = skewed(
        setup = { db, _ ->
            db.insertFeed("f1", now = 100)
            db.insertTag("t1", "tag", now = 100)
            db.insertFeedTag("f1", "t1", now = 100, deletedAt = 100L)
            db.insertFeedTag("f1", "t1", now = 10_000L) // A attached
        },
        write = { db, _ -> db.insertFeedTag("f1", "t1", now = 500L, deletedAt = 500L) }, // B detaches
        stamp = { _, driver -> feedTagStamp(driver) },
        verify = { _, driver ->
            assertEquals(0L, feedTagAlive(driver))
            assertTrue(feedTagStamp(driver)!! >= 10_001L)
        },
    )

    // ---- global settings ----

    private fun settingValue(db: KeryxDatabase, key: String) = db.global_settingsQueries.get(key).executeAsOneOrNull()

    @Test
    fun aGlobalSettingOnASlowClockBeatsAFastClocksEarlierValue() = skewed(
        setup = { db, _ ->
            db.insertGlobalSetting("read_timeout_seconds", "30", now = 100)
            db.insertGlobalSetting("read_timeout_seconds", "60", now = 10_000L) // A
        },
        write = { db, _ -> db.insertGlobalSetting("read_timeout_seconds", "45", now = 500L) },
        stamp = { _, driver -> scalarLong(driver, "SELECT updated_at FROM global_settings WHERE key = 'read_timeout_seconds'") },
        verify = { db, driver ->
            assertEquals("45", settingValue(db, "read_timeout_seconds"))
            assertTrue(scalarLong(driver, "SELECT updated_at FROM global_settings WHERE key = 'read_timeout_seconds'")!! >= 10_001L)
        },
    )

    // ---- tags and folders recreated by name ----

    private fun newTagRepository(db: KeryxDatabase, clock: Clock) =
        TagRepository(db, SyncScheduler {}, clock, Dispatchers.Unconfined)

    private fun failingClient(): HttpClient = HttpClient(MockEngine { respond("", HttpStatusCode.NotFound) }) {
        followRedirects = false
        expectSuccess = false
        install(HttpTimeout)
    }

    private fun newFolderRepository(db: KeryxDatabase, driver: SqlDriver, clock: Clock): FolderRepository {
        val articles = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, clock, Dispatchers.Unconfined)
        val feeds = FeedRepository(
            db, FeedFetcher(failingClient()), FaviconResolver(failingClient()),
            articles, ftsManagerIndexed(driver), SyncScheduler {}, NotificationCenter(),
            clock, Dispatchers.Unconfined,
            faviconMisses = InMemoryFaviconMissStore(),
            driver = driver,
        )
        return FolderRepository(db, feeds, SyncScheduler {}, clock, Dispatchers.Unconfined)
    }

    @Test
    fun aTagRecreatedByNameOnASlowClockBeatsAFastClocksEarlierDelete() = skewed(
        setup = { db, _ ->
            db.insertTag("t1", "Work", now = 100)
            db.tagsQueries.softDelete(10_000L, 10_000L, "t1") // A deleted it
        },
        write = { db, _ -> newTagRepository(db, Clock { 500L }).createTag("Work") },
        stamp = { db, _ -> db.tagsQueries.getById("t1").executeAsOne().updated_at },
        verify = { db, _ ->
            val tag = db.tagsQueries.getById("t1").executeAsOne()
            assertNull(tag.deleted_at)
            assertTrue(tag.updated_at >= 10_001L)
            assertEquals(listOf("t1"), db.tagsQueries.watchAll().executeAsList().map { it.id })
        },
    )

    @Test
    fun aFolderRecreatedByNameOnASlowClockBeatsAFastClocksEarlierDelete() = skewed(
        setup = { db, _ ->
            db.insertFolder("d1", "Work", now = 100)
            db.foldersQueries.softDelete(10_000L, 10_000L, "d1") // A deleted it
        },
        write = { db, driver -> newFolderRepository(db, driver, Clock { 500L }).createFolder("Work") },
        stamp = { db, _ -> db.foldersQueries.getById("d1").executeAsOne().updated_at },
        verify = { db, _ ->
            val folder = db.foldersQueries.getById("d1").executeAsOne()
            assertNull(folder.deleted_at)
            assertTrue(folder.updated_at >= 10_001L)
            assertEquals(listOf("d1"), db.foldersQueries.watchAll().executeAsList().map { it.id })
        },
    )

    // ---------------------------------------------------------------------------------------------
    // Part B: concurrent edits under skew converge deterministically
    // ---------------------------------------------------------------------------------------------

    private companion object {
        const val BASE = 1_700_000_000_000L
        const val HOUR = 3_600_000L
    }

    /**
     * A concurrent edit on each of two devices (neither has received the other's), A's clock an hour
     * ahead of B's, B's edit later in real time. The devices then sync, in the order given, until a
     * whole round changes nothing; both must hold [expected] — A's value, which carries the greater
     * stamp. B's edit, though later in real time, loses: that is the specified last-write-wins rule.
     */
    private suspend fun TestScope.concurrentEdits(
        aSyncsFirst: Boolean,
        seed: (KeryxDatabase, SqlDriver, Long) -> Unit,
        editA: (KeryxDatabase, Long) -> Unit,
        editB: (KeryxDatabase, Long) -> Unit,
        read: (KeryxDatabase) -> String?,
        expected: String,
    ) {
        var real = BASE
        val clockA = Clock { real + HOUR }
        val clockB = Clock { real }
        val ids = idSource(Random(42))
        val cloud = FakeCloudStorage()
        SyncDevice("a", cloud, clockA, backgroundScope, ids).use { a ->
            SyncDevice("b", cloud, clockB, backgroundScope, ids).use { b ->
                suspend fun syncOk(device: SyncDevice) {
                    real += 1_000
                    val result = device.repo.sync()
                    if (result is Result.Err) fail("${device.label}: ${result.exception}")
                }

                seed(a.db, a.driver, clockA.nowMillis())
                // Both devices connect and hold the seeded state before either edits.
                syncOk(a)
                syncOk(b)
                syncOk(a)
                assertEquals(read(a.db), read(b.db), "the seeded state did not reach both devices")

                real += 10_000
                editA(a.db, clockA.nowMillis())
                real += 5_000 // B edits later in real time, but its stamp is an hour lower
                editB(b.db, clockB.nowMillis())
                assertTrue(clockB.nowMillis() < clockA.nowMillis())
                assertTrue(read(a.db) != read(b.db), "the edits must differ before syncing")

                val order = if (aSyncsFirst) listOf(a, b) else listOf(b, a)
                var quiet = 0
                var last = ""
                repeat(10) {
                    if (quiet >= 2) return@repeat
                    for (device in order) syncOk(device)
                    val state = "${read(a.db)}|${read(b.db)}"
                    quiet = if (state == last) quiet + 1 else 0
                    last = state
                }
                assertTrue(quiet >= 2, "the devices never settled: $last")
                assertEquals(expected, read(a.db), "device a")
                assertEquals(expected, read(b.db), "device b")
            }
        }
    }

    private fun bothOrders(run: suspend TestScope.(aSyncsFirst: Boolean) -> Unit) {
        runTest { run(true) }
        runTest { run(false) }
    }

    @Test
    fun concurrentReadStateEditsConvergeOnTheGreaterStamp() = bothOrders { aFirst ->
        concurrentEdits(
            aSyncsFirst = aFirst,
            seed = { db, _, now ->
                db.insertFeed("f1", now = now)
                insertArticle(db, "a1", "f1", "g1", isRead = 0, readAt = null, updatedAt = now)
            },
            editA = { db, now -> db.articlesQueries.updateReadStatus(1L, now, now, "a1") },
            editB = { db, now ->
                // B reads the article and then un-reads it: its final value (unread) differs from A's.
                db.articlesQueries.updateReadStatus(1L, now, now, "a1")
                db.articlesQueries.updateReadStatus(0L, now, now, "a1")
            },
            read = { db -> db.articlesQueries.getById("a1").executeAsOneOrNull()?.is_read?.toString() },
            expected = "1",
        )
    }

    @Test
    fun concurrentFeedRenamesConvergeOnTheGreaterStamp() = bothOrders { aFirst ->
        concurrentEdits(
            aSyncsFirst = aFirst,
            seed = { db, _, now -> db.insertFeed("f1", now = now) },
            editA = { db, now -> db.feedsQueries.updateCustomTitle("From A", now, now, "f1") },
            editB = { db, now -> db.feedsQueries.updateCustomTitle("From B", now, now, "f1") },
            read = { db -> db.feedsQueries.getById("f1").executeAsOneOrNull()?.custom_title },
            expected = "From A",
        )
    }

    @Test
    fun concurrentTagRenamesConvergeOnTheGreaterStamp() = bothOrders { aFirst ->
        concurrentEdits(
            aSyncsFirst = aFirst,
            seed = { db, _, now -> db.insertTag("t1", "Original", now = now) },
            editA = { db, now -> db.tagsQueries.updateName(name = "From A", now = now, id = "t1") },
            editB = { db, now -> db.tagsQueries.updateName(name = "From B", now = now, id = "t1") },
            read = { db -> db.tagsQueries.getById("t1").executeAsOneOrNull()?.name },
            expected = "From A",
        )
    }

    /**
     * An edit does not touch the deletion: a tag or folder deleted on B stays deleted on both devices although A,
     * not having seen the delete, edited it with a greater stamp. The edit itself is kept on the deleted row.
     */
    private fun anEditDoesNotUndoAConcurrentDelete(
        seed: (KeryxDatabase, Long) -> Unit,
        edit: (KeryxDatabase, Long) -> Unit,
        delete: (KeryxDatabase, Long) -> Unit,
        read: (KeryxDatabase) -> String?,
        expected: String,
    ) = bothOrders { aFirst ->
        concurrentEdits(aFirst, { db, _, now -> seed(db, now) }, editA = edit, editB = delete, read = read, expected = expected)
    }

    private fun tagState(db: KeryxDatabase) =
        db.tagsQueries.getById("t1").executeAsOneOrNull()?.let { "${it.name} ${it.color} deleted=${it.deleted_at != null}" }

    private fun folderState(db: KeryxDatabase) =
        db.foldersQueries.getById("d1").executeAsOneOrNull()?.let { "${it.name} ${it.sort_order} deleted=${it.deleted_at != null}" }

    @Test
    fun aTagRenameDoesNotUndoAConcurrentDelete() = anEditDoesNotUndoAConcurrentDelete(
        seed = { db, now -> db.insertTag("t1", "Work", now = now) },
        edit = { db, now -> db.tagsQueries.updateName(name = "Job", now = now, id = "t1") },
        delete = { db, now -> db.tagsQueries.softDelete(now, now, "t1") },
        read = ::tagState,
        expected = "Job null deleted=true",
    )

    @Test
    fun aTagRecolorDoesNotUndoAConcurrentDelete() = anEditDoesNotUndoAConcurrentDelete(
        seed = { db, now -> db.insertTag("t1", "Work", now = now) },
        edit = { db, now -> db.tagsQueries.updateColor(color = "#00ff00", now = now, id = "t1") },
        delete = { db, now -> db.tagsQueries.softDelete(now, now, "t1") },
        read = ::tagState,
        expected = "Work #00ff00 deleted=true",
    )

    @Test
    fun aFolderRenameDoesNotUndoAConcurrentDelete() = anEditDoesNotUndoAConcurrentDelete(
        seed = { db, now -> db.insertFolder("d1", "Work", now = now) },
        edit = { db, now -> db.foldersQueries.updateName(name = "Job", now = now, id = "d1") },
        delete = { db, now -> db.foldersQueries.softDelete(now, now, "d1") },
        read = ::folderState,
        expected = "Job 0 deleted=true",
    )

    @Test
    fun aFolderReorderDoesNotUndoAConcurrentDelete() = anEditDoesNotUndoAConcurrentDelete(
        seed = { db, now -> db.insertFolder("d1", "Work", now = now) },
        edit = { db, now -> db.foldersQueries.updateSortOrder(7L, now, "d1") },
        delete = { db, now -> db.foldersQueries.softDelete(now, now, "d1") },
        read = ::folderState,
        expected = "Work 7 deleted=true",
    )

    @Test
    fun concurrentGlobalSettingEditsConvergeOnTheGreaterStamp() = bothOrders { aFirst ->
        concurrentEdits(
            aSyncsFirst = aFirst,
            seed = { db, _, now -> db.insertGlobalSetting("read_timeout_seconds", "30", now = now) },
            editA = { db, now -> db.insertGlobalSetting("read_timeout_seconds", "60", now = now) },
            editB = { db, now -> db.insertGlobalSetting("read_timeout_seconds", "45", now = now) },
            read = { db -> db.global_settingsQueries.get("read_timeout_seconds").executeAsOneOrNull() },
            expected = "60",
        )
    }
}
