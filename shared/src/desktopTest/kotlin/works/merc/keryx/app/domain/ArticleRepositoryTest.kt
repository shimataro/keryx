package works.merc.keryx.app.domain

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.MILLIS_PER_DAY
import works.merc.keryx.app.data.local.FtsSearch
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.data.local.isVisible
import works.merc.keryx.app.ftsManager
import works.merc.keryx.app.ftsManagerIndexed
import works.merc.keryx.app.inMemoryDb
import works.merc.keryx.app.insert
import works.merc.keryx.app.insertFeed
import works.merc.keryx.app.insertFeedTag
import works.merc.keryx.app.insertFolder
import works.merc.keryx.app.insertTag
import works.merc.keryx.app.rekeyFolderForTest
import works.merc.keryx.app.rekeyTagForTest
import works.merc.keryx.app.stampArticleDeleted
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A [SyncScheduler] fake that counts deferred-sync requests. Every sync [ArticleRepository]
 * schedules is a reading-state change, which must use the long deferred window (each sync uploads
 * the whole database), so the short-window [scheduleSync] fails the test outright.
 */
private class CountingSyncScheduler : SyncScheduler {
    var callCount = 0
        private set

    override fun scheduleSync() {
        error("reading-state changes must call scheduleDeferredSync, not scheduleSync")
    }

    override fun scheduleDeferredSync() {
        callCount++
    }
}

/** Inserts an article directly (bypassing the repository) for repository query tests. */
private fun KeryxDatabase.insertArticle(
    id: String,
    feedId: String,
    title: String = "Title $id",
    content: String? = null,
    isRead: Long = 0L,
    isStarred: Long = 0L,
    publishedAt: Long? = null,
    cachedAt: Long = 0L,
) {
    articlesQueries.insert(
        id = id, feed_id = feedId, guid = id, url = "https://article/$id", title = title,
        summary = null, content = content, author = null, published_at = publishedAt,
        thumbnail_url = null, is_read = isRead, read_at = null, is_starred = isStarred, starred_at = null,
        cached_at = cachedAt, search_text = content ?: "", updated_at = 0L, created_at = 0L,
    )
}

class ArticleRepositoryTest {
    private fun newRepo(
        db: KeryxDatabase,
        driver: app.cash.sqldelight.db.SqlDriver,
        syncScheduler: SyncScheduler = SyncScheduler {},
        clock: Clock = Clock { 0L },
    ) = ArticleRepository(db, FtsSearch(driver), syncScheduler, clock, Dispatchers.Unconfined)

    /**
     * The five list queries are mapped positionally with `::ArticleListRow`, so a reordered SELECT
     * column list still compiles — `title` and `url` are both String, and so are `id`/`feed_id`.
     * Every projected column therefore gets a distinguishable value here, checked field by field.
     * This is the only guard against a silent column swap in `articles.sq`.
     */
    @Test
    fun articleListRowMapsEveryProjectedColumnToItsOwnField() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("feed-id-1")
            db.articlesQueries.insert(
                id = "article-id-1", feed_id = "feed-id-1", guid = "guid-1",
                url = "https://example.com/url-1", title = "Title 1",
                summary = "summary", content = "content", author = "author",
                published_at = 111L, thumbnail_url = null, is_read = 1L, read_at = 222L,
                is_starred = 0L, starred_at = 333L, cached_at = 444L, search_text = "search",
                updated_at = 555L, created_at = 666L,
            )

            val row = newRepo(db, driver).watchArticles(ArticleFilter.All).first().single()

            assertEquals("article-id-1", row.id)
            assertEquals("feed-id-1", row.feed_id)
            assertEquals("Title 1", row.title)
            assertEquals("https://example.com/url-1", row.url)
            assertEquals(111L, row.published_at)
            assertEquals(666L, row.created_at)
            // Deliberately different from is_read: both are Long and adjacent in the SELECT, so
            // seeding them alike would let a swap of the two columns compile *and* pass.
            assertEquals(1L, row.is_read)
            assertEquals(0L, row.is_starred)
        } finally {
            driver.close()
        }
    }

    /**
     * `aliveFlagsIn` is mapped positionally too (`id, is_read, is_starred`), the same load-bearing
     * order as the list queries above — seeded with different values so a column swap would fail
     * this test instead of silently compiling.
     */
    @Test
    fun aliveArticleFlagsMapsEachColumnToItsOwnField() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("feed-id-1")
            db.insertArticle("article-id-1", "feed-id-1", isRead = 1L, isStarred = 0L)

            val flags = newRepo(db, driver).aliveArticleFlags(listOf("article-id-1"))

            assertEquals(mapOf("article-id-1" to ArticleFlags(isRead = 1L, isStarred = 0L)), flags)
        } finally {
            driver.close()
        }
    }

    @Test
    fun aliveArticleFlagsOmitsSoftDeletedAndUnknownIds() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("feed-id-1")
            db.insertArticle("alive", "feed-id-1", isRead = 0L, isStarred = 0L)
            db.insertArticle("deleted", "feed-id-1", isRead = 0L, isStarred = 0L)
            driver.stampArticleDeleted("deleted", deletedAt = 100L)

            val flags = newRepo(db, driver).aliveArticleFlags(listOf("alive", "deleted", "missing"))

            assertEquals(setOf("alive"), flags.keys)
        } finally {
            driver.close()
        }
    }

    @Test
    fun aliveArticleFlagsOfAnEmptyCollectionIsEmptyWithNoQuery() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            assertEquals(emptyMap(), newRepo(db, driver).aliveArticleFlags(emptyList()))
        } finally {
            driver.close()
        }
    }

    @Test
    fun articleIdsByFeedsReturnsOnlyLiveArticlesOfTheRequestedFeeds() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertFeed("f2")
            db.insertFeed("f3")
            db.insertArticle("a1", "f1")
            db.insertArticle("a2", "f2")
            db.insertArticle("deleted", "f1")
            db.insertArticle("other", "f3")
            driver.stampArticleDeleted("deleted", deletedAt = 100L)

            val ids = newRepo(db, driver).articleIdsByFeeds(listOf("f1", "f2", "missing"))

            assertEquals(setOf("a1", "a2"), ids)
        } finally {
            driver.close()
        }
    }

    @Test
    fun articleIdsByFeedsOfAnEmptyCollectionIsEmptyWithNoQuery() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            assertEquals(emptySet(), newRepo(db, driver).articleIdsByFeeds(emptyList()))
        } finally {
            driver.close()
        }
    }

    @Test
    fun maxArticleRowIdIsZeroForAnEmptyTable() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            assertEquals(0L, newRepo(db, driver).maxArticleRowId())
        } finally {
            driver.close()
        }
    }

    @Test
    fun maxArticleRowIdGrowsOnInsertAndStaysPutWhenAnExistingArticleIsUpserted() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            val repo = newRepo(db, driver)
            db.insertArticle("a1", "f1")
            val afterFirst = repo.maxArticleRowId()
            db.insertArticle("a2", "f1")
            val afterSecond = repo.maxArticleRowId()
            assertTrue(afterSecond > afterFirst)

            // A refresh re-upserting an existing article (ON CONFLICT DO UPDATE) keeps its rowid,
            // so neither the watermark nor that article's "inserted after" status moves.
            db.insertArticle("a1", "f1", title = "Updated")
            assertEquals(afterSecond, repo.maxArticleRowId())
            assertEquals(emptySet(), repo.articleIdsInsertedAfter(afterSecond, listOf("a1", "a2")))
        } finally {
            driver.close()
        }
    }

    @Test
    fun articleIdsInsertedAfterReturnsOnlyRequestedIdsAboveTheWatermark() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            val repo = newRepo(db, driver)
            db.insertArticle("old", "f1")
            val watermark = repo.maxArticleRowId()
            db.insertArticle("new1", "f1")
            db.insertArticle("new2", "f1")

            val ids = repo.articleIdsInsertedAfter(watermark, listOf("old", "new1", "missing"))

            assertEquals(setOf("new1"), ids)
        } finally {
            driver.close()
        }
    }

    @Test
    fun articleIdsInsertedAfterSpansMultipleChunks() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            val repo = newRepo(db, driver)
            val watermark = repo.maxArticleRowId()
            db.insertArticle("new", "f1")
            // Well past one ID_FETCH_CHUNK (900), with the only match in the last chunk.
            val ids = List(2000) { "missing-$it" } + "new"

            assertEquals(setOf("new"), repo.articleIdsInsertedAfter(watermark, ids))
        } finally {
            driver.close()
        }
    }

    @Test
    fun articleIdsInsertedAfterOfAnEmptyCollectionIsEmpty() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            assertEquals(emptySet(), newRepo(db, driver).articleIdsInsertedAfter(0L, emptyList()))
        } finally {
            driver.close()
        }
    }

    /**
     * The list projection deliberately omits the body columns; the reader loads them per selected
     * article instead. Pins the split so neither side drifts back.
     */
    @Test
    fun theListRowCarriesNoBodyButGetArticleByIdStillDoes() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1", content = "<p>the whole article body</p>")
            val repo = newRepo(db, driver)

            val row = repo.watchArticles(ArticleFilter.All).first().single()
            val full = repo.getArticleById(row.id)

            assertEquals("<p>the whole article body</p>", full?.content)
            assertEquals("<p>the whole article body</p>", full?.search_text)
        } finally {
            driver.close()
        }
    }

    @Test
    fun watchArticlesAllReturnsArticlesFromNonDeletedFeedsOnly() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertFeed("f2", deletedAt = 5L)
            db.insertArticle("a1", "f1")
            db.insertArticle("a2", "f2")

            val repo = newRepo(db, driver)
            val result = repo.watchArticles(ArticleFilter.All).first()

            assertEquals(listOf("a1"), result.map { it.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun watchArticlesStarredReturnsOnlyStarred() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1", isStarred = 1L)
            db.insertArticle("a2", "f1", isStarred = 0L)

            val repo = newRepo(db, driver)
            val result = repo.watchArticles(ArticleFilter.Starred).first()

            assertEquals(listOf("a1"), result.map { it.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun watchArticlesFeedReturnsOnlyThatFeed() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertFeed("f2")
            db.insertArticle("a1", "f1")
            db.insertArticle("a2", "f2")

            val repo = newRepo(db, driver)
            val result = repo.watchArticles(ArticleFilter.Feed("f1")).first()

            assertEquals(listOf("a1"), result.map { it.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun watchArticlesTagReturnsOnlyArticlesFromTaggedFeeds() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertFeed("f2")
            db.insertTag("t1", "Tag1")
            db.insertFeedTag("f1", "t1")
            db.insertArticle("a1", "f1")
            db.insertArticle("a2", "f2")

            val repo = newRepo(db, driver)
            val result = repo.watchArticles(ArticleFilter.Tag("t1")).first()

            assertEquals(listOf("a1"), result.map { it.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun watchUnreadAndStarredCountsReflectStateChanges() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1")
            db.insertArticle("a2", "f1")

            val repo = newRepo(db, driver)
            assertEquals(2L, repo.watchUnreadCount().first())
            assertEquals(0L, repo.watchStarredUnreadCount().first())

            repo.markAsRead("a1")
            assertEquals(1L, repo.watchUnreadCount().first())
            assertEquals(0L, repo.watchStarredUnreadCount().first())

            repo.setStarred("a2", true)
            assertEquals(1L, repo.watchStarredUnreadCount().first())
        } finally {
            driver.close()
        }
    }

    @Test
    fun watchUnreadCountsByFeedGroupsAcrossFeeds() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertFeed("f2")
            db.insertArticle("a1", "f1", isRead = 0L)
            db.insertArticle("a2", "f1", isRead = 0L)
            db.insertArticle("a3", "f2", isRead = 0L)
            db.insertArticle("a4", "f2", isRead = 1L)

            val repo = newRepo(db, driver)
            val counts = repo.watchUnreadCountsByFeed().first()

            assertEquals(mapOf("f1" to 2L, "f2" to 1L), counts)
        } finally {
            driver.close()
        }
    }

    @Test
    fun watchUnreadCountsByTagGroupsAcrossTags() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertFeed("f2")
            db.insertTag("t1", "Tag1")
            db.insertTag("t2", "Tag2")
            db.insertFeedTag("f1", "t1")
            db.insertFeedTag("f2", "t2")
            db.insertArticle("a1", "f1", isRead = 0L)
            db.insertArticle("a2", "f1", isRead = 0L)
            db.insertArticle("a3", "f2", isRead = 0L)

            val repo = newRepo(db, driver)
            val counts = repo.watchUnreadCountsByTag().first()

            assertEquals(mapOf("t1" to 2L, "t2" to 1L), counts)
        } finally {
            driver.close()
        }
    }

    @Test
    fun watchUnreadCountsByFolderGroupsAcrossFolders() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFolder("d1", "Folder1")
            db.insertFolder("d2", "Folder2")
            db.insertFeed("f1", folderId = "d1")
            db.insertFeed("f2", folderId = "d2")
            db.insertArticle("a1", "f1", isRead = 0L)
            db.insertArticle("a2", "f1", isRead = 0L)
            db.insertArticle("a3", "f2", isRead = 0L)

            val repo = newRepo(db, driver)
            val counts = repo.watchUnreadCountsByFolder().first()

            assertEquals(mapOf("d1" to 2L, "d2" to 1L), counts)
        } finally {
            driver.close()
        }
    }

    @Test
    fun getArticleByIdFoundAndNotFound() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1")

            val repo = newRepo(db, driver)
            assertEquals("a1", repo.getArticleById("a1")?.id)
            assertNull(repo.getArticleById("missing"))
        } finally {
            driver.close()
        }
    }

    @Test
    fun markAsUnreadRoundTripsAndSchedulesSync() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1", isRead = 1L)
            val scheduler = CountingSyncScheduler()
            val repo = newRepo(db, driver, syncScheduler = scheduler)

            repo.markAsUnread("a1")

            assertEquals(0L, db.articlesQueries.getById("a1").executeAsOne().is_read)
            assertEquals(1, scheduler.callCount)
        } finally {
            driver.close()
        }
    }

    @Test
    fun setStarredRoundTripsAndSchedulesSync() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1")
            val scheduler = CountingSyncScheduler()
            val repo = newRepo(db, driver, syncScheduler = scheduler)

            repo.setStarred("a1", true)
            assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_starred)
            assertEquals(1, scheduler.callCount)

            repo.setStarred("a1", false)
            assertEquals(0L, db.articlesQueries.getById("a1").executeAsOne().is_starred)
            assertEquals(2, scheduler.callCount)
        } finally {
            driver.close()
        }
    }

    @Test
    fun markAsReadOnAnAlreadyReadArticleChangesNothingAndSchedulesNoSync() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1", isRead = 1L)
            val scheduler = CountingSyncScheduler()
            val repo = newRepo(db, driver, syncScheduler = scheduler)

            repo.markAsRead("a1")

            val row = db.articlesQueries.getById("a1").executeAsOne()
            assertNull(row.read_at)
            assertEquals(0L, row.updated_at)
            assertEquals(0, scheduler.callCount)
        } finally {
            driver.close()
        }
    }

    @Test
    fun markAsReadStampsAnUnreadArticleOnce() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1")
            val scheduler = CountingSyncScheduler()
            val repo = newRepo(db, driver, syncScheduler = scheduler)

            repo.markAsRead("a1")
            repo.markAsRead("a1")

            assertTrue(db.articlesQueries.getById("a1").executeAsOne().read_at != null)
            assertEquals(1, scheduler.callCount)
        } finally {
            driver.close()
        }
    }

    @Test
    fun markAsUnreadOnAnUnreadArticleChangesNothingAndSchedulesNoSync() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1")
            val scheduler = CountingSyncScheduler()
            val repo = newRepo(db, driver, syncScheduler = scheduler)

            repo.markAsUnread("a1")

            assertNull(db.articlesQueries.getById("a1").executeAsOne().read_at)
            assertEquals(0, scheduler.callCount)
        } finally {
            driver.close()
        }
    }

    @Test
    fun setStarredToTheCurrentStateChangesNothingAndSchedulesNoSync() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1", isStarred = 1L)
            db.insertArticle("a2", "f1")
            val scheduler = CountingSyncScheduler()
            val repo = newRepo(db, driver, syncScheduler = scheduler)

            repo.setStarred("a1", true)
            repo.setStarred("a2", false)

            assertNull(db.articlesQueries.getById("a1").executeAsOne().starred_at)
            assertNull(db.articlesQueries.getById("a2").executeAsOne().starred_at)
            assertEquals(0, scheduler.callCount)
        } finally {
            driver.close()
        }
    }

    @Test
    fun markAllAsReadAllMarksEveryUnreadArticle() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertFeed("f2")
            db.insertArticle("a1", "f1")
            db.insertArticle("a2", "f2")
            val scheduler = CountingSyncScheduler()
            val repo = newRepo(db, driver, syncScheduler = scheduler)

            repo.markAllAsRead(ArticleFilter.All)

            assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_read)
            assertEquals(1L, db.articlesQueries.getById("a2").executeAsOne().is_read)
            assertEquals(1, scheduler.callCount)
        } finally {
            driver.close()
        }
    }

    @Test
    fun markAllAsReadFeedOnlyMarksThatFeed() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertFeed("f2")
            db.insertArticle("a1", "f1")
            db.insertArticle("a2", "f2")
            val repo = newRepo(db, driver)

            repo.markAllAsRead(ArticleFilter.Feed("f1"))

            assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_read)
            assertEquals(0L, db.articlesQueries.getById("a2").executeAsOne().is_read)
        } finally {
            driver.close()
        }
    }

    @Test
    fun markAllAsReadTagOnlyMarksTaggedFeeds() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertFeed("f2")
            db.insertTag("t1", "Tag1")
            db.insertFeedTag("f1", "t1")
            db.insertArticle("a1", "f1")
            db.insertArticle("a2", "f2")
            val repo = newRepo(db, driver)

            repo.markAllAsRead(ArticleFilter.Tag("t1"))

            assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_read)
            assertEquals(0L, db.articlesQueries.getById("a2").executeAsOne().is_read)
        } finally {
            driver.close()
        }
    }

    @Test
    fun markAllAsReadAllSkipsArticlesOfAnUnsubscribedFeed() {
        // watchAll (the plain All Feeds list) INNER JOINs feeds and requires f.deleted_at IS NULL,
        // so an article whose feed was unsubscribed never appears there — markAllAsRead(All) must
        // act on the same row set, or it silently marks read an article the user never saw listed
        // (e.g. one still reachable from Starred, which doesn't join feeds).
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertFeed("f2", deletedAt = 5L)
            db.insertArticle("a1", "f1")
            db.insertArticle("a2", "f2", isStarred = 1L)
            val repo = newRepo(db, driver)

            repo.markAllAsRead(ArticleFilter.All)

            assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_read)
            assertEquals(0L, db.articlesQueries.getById("a2").executeAsOne().is_read)
        } finally {
            driver.close()
        }
    }

    @Test
    fun markAllAsReadTagSkipsArticlesOfAnUnsubscribedFeed() {
        // Mirrors watchByTag, which INNER JOINs feeds (f.deleted_at IS NULL) in addition to
        // feed_tags — an unsubscribed feed's article must stay untouched even if it still carries
        // the tag link.
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertFeed("f2", deletedAt = 5L)
            db.insertTag("t1", "Tag1")
            db.insertFeedTag("f1", "t1")
            db.insertFeedTag("f2", "t1")
            db.insertArticle("a1", "f1")
            db.insertArticle("a2", "f2", isStarred = 1L)
            val repo = newRepo(db, driver)

            repo.markAllAsRead(ArticleFilter.Tag("t1"))

            assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_read)
            assertEquals(0L, db.articlesQueries.getById("a2").executeAsOne().is_read)
        } finally {
            driver.close()
        }
    }

    @Test
    fun markAllAsReadStarredIsNoOp() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1", isRead = 0L)
            val scheduler = CountingSyncScheduler()
            val repo = newRepo(db, driver, syncScheduler = scheduler)

            repo.markAllAsRead(ArticleFilter.Starred)

            assertEquals(0L, db.articlesQueries.getById("a1").executeAsOne().is_read)
            assertEquals(0, scheduler.callCount)
        } finally {
            driver.close()
        }
    }

    @Test
    fun markArticlesAsReadMarksOnlyGivenIdsAndSchedulesSyncOnce() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1")
            db.insertArticle("a2", "f1")
            db.insertArticle("a3", "f1")
            val scheduler = CountingSyncScheduler()
            val repo = newRepo(db, driver, syncScheduler = scheduler)

            repo.markArticlesAsRead(listOf("a1", "a2"))

            assertEquals(1L, db.articlesQueries.getById("a1").executeAsOne().is_read)
            assertEquals(1L, db.articlesQueries.getById("a2").executeAsOne().is_read)
            assertEquals(0L, db.articlesQueries.getById("a3").executeAsOne().is_read)
            assertEquals(1, scheduler.callCount)
        } finally {
            driver.close()
        }
    }

    /**
     * `updateReadStatusByIds` binds its id list twice, so the repository chunks at 450 ids. Every id
     * must still be marked across the chunk boundary (450 fits one chunk, 451 needs two, 900+ needs
     * three).
     */
    @Test
    fun markArticlesAsReadMarksEveryIdAtEachChunkSizeBoundary() {
        for (count in listOf(449, 450, 451, 900, 901, 1351)) {
            val (driver, db) = inMemoryDb()
            try {
                db.insertFeed("f1")
                val ids = (1..count).map { "a$it" }
                db.transaction { ids.forEach { db.insertArticle(it, "f1") } }
                db.insertArticle("untouched", "f1")
                val repo = newRepo(db, driver)

                repo.markArticlesAsRead(ids)

                val unread = db.articlesQueries.getById("untouched").executeAsOne().is_read
                assertEquals(0L, unread)
                assertEquals(0, ids.count { db.articlesQueries.getById(it).executeAsOne().is_read != 1L }, "all $count ids marked read")
            } finally {
                driver.close()
            }
        }
    }

    /**
     * The statement-level bound the chunking exists for: no single `updateReadStatusByIds` statement
     * binds more parameters than SQLite's default limit (999) — the desktop test driver would accept
     * more, so the row states alone cannot tell a chunked write from an unchunked one — and the ids
     * are split into the documented chunks of 450 (each id is bound twice).
     */
    @Test
    fun markArticlesAsReadBindsNoMoreThanTheParameterLimitInAnySingleStatement() {
        for (count in listOf(449, 450, 451, 900, 901, 1351)) {
            val (rawDriver, _) = inMemoryDb()
            val driver = ParameterCountingDriver(rawDriver)
            val db = KeryxDatabase(driver)
            try {
                db.insertFeed("f1")
                val ids = (1..count).map { "a$it" }
                db.transaction { ids.forEach { db.insertArticle(it, "f1") } }
                driver.statements.clear()

                newRepo(db, driver).markArticlesAsRead(ids)

                val updates = driver.statements.filter { (sql, _) -> "UPDATE articles" in sql && "IN (" in sql }
                assertEquals((count + 449) / 450, updates.size, "one statement per 450 ids, count=$count")
                assertTrue(updates.all { (_, parameters) -> parameters <= 999 }, "parameters per statement: ${updates.map { it.second }}")
                assertEquals(0, ids.count { db.articlesQueries.getById(it).executeAsOne().is_read != 1L }, "all $count ids marked read")
            } finally {
                rawDriver.close()
            }
        }
    }

    /** Passes every statement through, recording each `execute`'s SQL and bound-parameter count. */
    private class ParameterCountingDriver(private val delegate: app.cash.sqldelight.db.SqlDriver) :
        app.cash.sqldelight.db.SqlDriver by delegate {
        val statements = java.util.concurrent.CopyOnWriteArrayList<Pair<String, Int>>()

        override fun execute(
            identifier: Int?,
            sql: String,
            parameters: Int,
            binders: (app.cash.sqldelight.db.SqlPreparedStatement.() -> Unit)?,
        ): app.cash.sqldelight.db.QueryResult<Long> {
            statements += sql to parameters
            return delegate.execute(identifier, sql, parameters, binders)
        }
    }

    /**
     * The ids can come from optimistic in-memory pins that outrun the DB, so the write itself must
     * leave a tombstoned or already-read row alone rather than stamp a read event the user never
     * made (its read_at/updated_at would ride the next sync).
     */
    @Test
    fun markArticlesAsReadLeavesTombstonedAndAlreadyReadRowsUntouched() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("unread", "f1")
            db.insertArticle("deleted", "f1")
            driver.stampArticleDeleted("deleted", deletedAt = 100L)
            db.insertArticle("read", "f1", isRead = 1L)
            val deletedBefore = db.articlesQueries.getById("deleted").executeAsOne()
            val readBefore = db.articlesQueries.getById("read").executeAsOne()
            val repo = newRepo(db, driver, clock = Clock { 500L })

            repo.markArticlesAsRead(listOf("unread", "deleted", "read"))

            val unread = db.articlesQueries.getById("unread").executeAsOne()
            assertEquals(1L, unread.is_read)
            assertEquals(500L, unread.read_at)
            val deleted = db.articlesQueries.getById("deleted").executeAsOne()
            assertEquals(deletedBefore.is_read, deleted.is_read)
            assertEquals(deletedBefore.read_at, deleted.read_at)
            assertEquals(deletedBefore.updated_at, deleted.updated_at)
            val read = db.articlesQueries.getById("read").executeAsOne()
            assertEquals(readBefore.read_at, read.read_at)
            assertEquals(readBefore.updated_at, read.updated_at)
        } finally {
            driver.close()
        }
    }

    @Test
    fun markArticlesAsReadEmptyListDoesNothing() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1")
            val scheduler = CountingSyncScheduler()
            val repo = newRepo(db, driver, syncScheduler = scheduler)

            repo.markArticlesAsRead(emptyList())

            assertEquals(0L, db.articlesQueries.getById("a1").executeAsOne().is_read)
            assertEquals(0, scheduler.callCount)
        } finally {
            driver.close()
        }
    }

    @Test
    fun markArticlesAsReadMarksEveryIdAcrossTheChunkBoundary() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            val n = 1000 // exceeds the 900 id-chunk size, so the batched update spans two chunks
            db.transaction { for (i in 0 until n) db.insertArticle("a$i", "f1") }
            db.insertArticle("keepUnread", "f1")
            val scheduler = CountingSyncScheduler()
            val repo = newRepo(db, driver, syncScheduler = scheduler)

            repo.markArticlesAsRead((0 until n).map { "a$it" })

            // Every requested id is read, including ids on both sides of the chunk boundary...
            assertEquals(1L, db.articlesQueries.getById("a0").executeAsOne().is_read)
            assertEquals(1L, db.articlesQueries.getById("a899").executeAsOne().is_read)
            assertEquals(1L, db.articlesQueries.getById("a900").executeAsOne().is_read)
            assertEquals(1L, db.articlesQueries.getById("a999").executeAsOne().is_read)
            // ...and only those: the unlisted article stays unread, sync scheduled once for the batch.
            assertEquals(0L, db.articlesQueries.getById("keepUnread").executeAsOne().is_read)
            assertEquals(1L, db.articlesQueries.watchUnreadCount().executeAsOne())
            assertEquals(1, scheduler.callCount)
        } finally {
            driver.close()
        }
    }

    /**
     * `articles_fts` is raw SQL outside the schema and can be absent (before the first startup
     * catch-up has created it): searching then returns no hits, rather than throwing out of the repository.
     */
    @Test
    fun searchReturnsNoHitsInsteadOfThrowingWhenTheIndexIsUnavailable() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1", title = "Kotlin Multiplatform", content = "cross platform apps")
            // No ftsManagerIndexed(driver): the articles_fts table does not exist.

            val results = newRepo(db, driver).search("Kotlin", ArticleFilter.All)

            assertEquals(emptyList(), results)
        } finally {
            driver.close()
        }
    }

    @Test
    fun searchReturnsMatchingArticlesAfterRebuild() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1", title = "Kotlin Multiplatform", content = "cross platform apps")
            db.insertArticle("a2", "f1", title = "Unrelated", content = "some other content")
            ftsManagerIndexed(driver)

            val repo = newRepo(db, driver)
            val results = repo.search("Kotlin", ArticleFilter.All)

            assertEquals(listOf("a1"), results.map { it.article.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun searchPassesTheScopeThroughToFtsSearch() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertFeed("f2")
            db.insertArticle("a1", "f1", title = "Kotlin in f1", content = "cross platform apps")
            db.insertArticle("a2", "f2", title = "Kotlin in f2", content = "cross platform apps")
            ftsManagerIndexed(driver)

            val repo = newRepo(db, driver)
            val results = repo.search("Kotlin", ArticleFilter.Feed("f1"))

            assertEquals(listOf("a1"), results.map { it.article.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun searchResultCarriesHighlightMarkupForTheMatchedArticle() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1", title = "Kotlin Multiplatform", content = "cross platform apps")
            ftsManagerIndexed(driver)

            val repo = newRepo(db, driver)
            val result = repo.search("Kotlin", ArticleFilter.All).single()

            assertEquals("a1", result.article.id)
            // Markup wraps the match; stripping the sentinels restores the article's real title.
            assertEquals(
                "Kotlin Multiplatform",
                result.titleMarked.filter { it != FtsSearch.MARK_START && it != FtsSearch.MARK_END },
            )
            val marked = result.titleMarked.substringAfter(FtsSearch.MARK_START).substringBefore(FtsSearch.MARK_END)
            assertTrue(marked.lowercase().contains("kotlin"), "titleMarked=${result.titleMarked}")
        } finally {
            driver.close()
        }
    }

    @Test
    fun searchPreservesFtsRankOrderAndMarkupFromFtsSearch() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1", title = "Kotlin basics", content = "kotlin kotlin kotlin coroutines")
            db.insertArticle("a2", "f1", title = "Kotlin advanced", content = "kotlin flows")
            db.insertArticle("a3", "f1", title = "Kotlin Multiplatform", content = "kotlin desktop and mobile kotlin")
            db.insertArticle("a4", "f1", title = "Unrelated", content = "nothing here")
            ftsManagerIndexed(driver)

            val repo = newRepo(db, driver)
            val fromFts = FtsSearch(driver).search("kotlin", ArticleFilter.All)
            val results = repo.search("kotlin", ArticleFilter.All)

            // The repository must return exactly FtsSearch's hits, in the same rank order, with the
            // same title markup — only the full row is additionally attached (batched fetch must not
            // change order or drop the markup).
            assertEquals(fromFts.map { it.id }, results.map { it.article.id })
            assertEquals(fromFts.map { it.titleMarked }, results.map { it.titleMarked })
        } finally {
            driver.close()
        }
    }

    @Test
    fun searchReturnsAllHitsAcrossTheIdChunkBoundary() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            // More hits than the id-fetch chunk size (900), so the batched by-id fetch spans several
            // chunks; every hit must still come back, in rank order.
            db.transaction {
                for (i in 0 until 1000) {
                    db.insertArticle("a$i", "f1", content = "kotlin document $i")
                }
            }
            ftsManagerIndexed(driver)

            val repo = newRepo(db, driver)
            val fromFts = FtsSearch(driver).search("kotlin", ArticleFilter.All)
            val results = repo.search("kotlin", ArticleFilter.All)

            assertEquals(1000, results.size)
            assertEquals(fromFts.map { it.id }, results.map { it.article.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun deleteExpiredArticlesNullRetentionKeepsEverything() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1", cachedAt = 0L)
            val repo = newRepo(db, driver, clock = Clock { 1_000_000_000L })

            repo.deleteExpiredArticles(null)

            assertEquals(1, db.articlesQueries.getById("a1").executeAsOneOrNull()?.let { 1 } ?: 0)
        } finally {
            driver.close()
        }
    }

    @Test
    fun deleteExpiredArticlesBoundaryIsStrictlyLessThanCutoff() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            val oneDayMs = 24 * 60 * 60 * 1000L
            val now = 10 * oneDayMs
            val cutoff = now - 1 * oneDayMs // retentionDays = 1

            // 10 "protected" recent articles (kept regardless of cached_at, since the query
            // always retains the latest 10 per feed by published/created/id order).
            for (i in 0 until 10) {
                db.insertArticle("recent$i", "f1", publishedAt = 1000L + i, cachedAt = now)
            }
            // Outside the protected top-10 window (older published_at).
            db.insertArticle("atCutoff", "f1", publishedAt = 1L, cachedAt = cutoff)
            db.insertArticle("beforeCutoff", "f1", publishedAt = 0L, cachedAt = cutoff - 1)

            val repo = newRepo(db, driver, clock = Clock { now })
            repo.deleteExpiredArticles(retentionDays = 1)

            // cached_at == cutoff survives (comparison is strictly `<`) and stays visible.
            assertNull(db.articlesQueries.getById("atCutoff").executeAsOne().deleted_at)
            // cached_at < cutoff is soft-deleted: still physically present (so the deletion can
            // propagate via sync) but tombstoned and hidden from the list. All three cleanup
            // timestamps are stamped to `now` — deleted_updated_at in particular drives deletion
            // last-write-wins ordering in the sync merge, so assert it, not just visibility.
            val deleted = db.articlesQueries.getById("beforeCutoff").executeAsOne()
            assertEquals(now, deleted.deleted_at)
            assertEquals(now, deleted.deleted_updated_at)
            assertEquals(now, deleted.updated_at)
            val visibleIds = db.articlesQueries.watchAll().executeAsList().map { it.id }
            assertTrue("beforeCutoff" !in visibleIds)
            assertTrue("atCutoff" in visibleIds)
            for (i in 0 until 10) {
                assertNull(db.articlesQueries.getById("recent$i").executeAsOne().deleted_at)
            }
        } finally {
            driver.close()
        }
    }

    @Test
    fun deleteExpiredArticlesJudgesByWholeDays() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            for (i in 0 until 10) db.insertArticle("recent$i", "f1", publishedAt = 1000L + i, cachedAt = 100 * MILLIS_PER_DAY)
            db.insertArticle("early", "f1", publishedAt = 1L, cachedAt = 10 * MILLIS_PER_DAY)
            db.insertArticle("late", "f1", publishedAt = 0L, cachedAt = 11 * MILLIS_PER_DAY - 1)
            var now = 41 * MILLIS_PER_DAY - 1
            val repo = newRepo(db, driver, clock = Clock { now })
            fun deleted() = listOf("early", "late").filter { db.articlesQueries.getById(it).executeAsOne().deleted_at != null }

            repo.deleteExpiredArticles(retentionDays = 30)
            assertEquals(emptyList(), deleted(), "up to the end of the 30th day after the one they were seen on")

            now = 41 * MILLIS_PER_DAY
            repo.deleteExpiredArticles(retentionDays = 30)
            assertEquals(listOf("early", "late"), deleted(), "seen on one day, so expired together")
        } finally {
            driver.close()
        }
    }

    @Test
    fun deleteExpiredArticlesNeverDeletesStarredArticles() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            val oneDayMs = 24 * 60 * 60 * 1000L
            val now = 10 * oneDayMs
            val cutoff = now - 1 * oneDayMs

            for (i in 0 until 10) {
                db.insertArticle("recent$i", "f1", publishedAt = 1000L + i, cachedAt = now)
            }
            db.insertArticle("starredOld", "f1", publishedAt = 0L, cachedAt = cutoff - 1, isStarred = 1L)

            val repo = newRepo(db, driver, clock = Clock { now })
            repo.deleteExpiredArticles(retentionDays = 1)

            // Starred articles are never soft-deleted (still present and not tombstoned).
            assertNull(db.articlesQueries.getById("starredOld").executeAsOne().deleted_at)
        } finally {
            driver.close()
        }
    }

    @Test
    fun deleteExpiredArticlesProtectsLatest10AliveNotTombstones() {
        // The "keep latest 10 per feed" protection must count only alive rows. Tombstones now
        // persist indefinitely (soft delete), so if the protection subquery ranked them too, a
        // tombstone with a recent published_at would occupy a protected slot and push a truly-alive
        // article below the top-10, dropping live retention under 10.
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            val oneDayMs = 24 * 60 * 60 * 1000L
            val now = 10 * oneDayMs
            val cutoff = now - 1 * oneDayMs // retentionDays = 1

            // 2 tombstoned articles with the newest published_at (e.g. deletions propagated via
            // sync from another device). They must NOT consume protected slots.
            for (i in 0 until 2) {
                db.insertArticle("dead$i", "f1", publishedAt = 2000L + i, cachedAt = now)
                driver.stampArticleDeleted("dead$i", deletedAt = 100L)
            }
            // 10 alive, expired-cached_at articles with older published_at — all should be protected.
            for (i in 0 until 10) {
                db.insertArticle("alive$i", "f1", publishedAt = 1000L + i, cachedAt = cutoff - 1)
            }

            val repo = newRepo(db, driver, clock = Clock { now })
            repo.deleteExpiredArticles(retentionDays = 1)

            // All 10 alive articles survive. With the old (tombstone-blind) subquery, the 2
            // tombstones would occupy top-10 slots and the 2 oldest alive rows would be deleted.
            for (i in 0 until 10) {
                assertNull(db.articlesQueries.getById("alive$i").executeAsOne().deleted_at)
            }
        } finally {
            driver.close()
        }
    }

    @Test
    fun deleteExpiredArticlesProtectsLatest10PerFeedIndependently() {
        // The "keep latest 10" protection is per feed, so it must be ranked PARTITION BY feed_id
        // rather than over the table as a whole. The two feeds' published_at ranges are kept
        // disjoint (f1 strictly older than f2) so a table-wide ranking is unambiguously
        // distinguishable: it would protect only f2's newest 10 and tombstone every f1 row.
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertFeed("f2")
            val oneDayMs = 24 * 60 * 60 * 1000L
            val now = 10 * oneDayMs
            val cutoff = now - 1 * oneDayMs // retentionDays = 1

            // 12 expired articles per feed: the newest 10 of *each* feed must survive.
            for (i in 0 until 12) {
                db.insertArticle("f1a$i", "f1", publishedAt = 1000L + i, cachedAt = cutoff - 1)
                db.insertArticle("f2a$i", "f2", publishedAt = 2000L + i, cachedAt = cutoff - 1)
            }

            val repo = newRepo(db, driver, clock = Clock { now })
            repo.deleteExpiredArticles(retentionDays = 1)

            for (feed in listOf("f1", "f2")) {
                // The 2 oldest of this feed fall outside its own top 10 and are tombstoned.
                for (i in 0 until 2) {
                    assertEquals(now, db.articlesQueries.getById("${feed}a$i").executeAsOne().deleted_at)
                }
                // The newest 10 of this feed are protected, independently of the other feed.
                for (i in 2 until 12) {
                    assertNull(db.articlesQueries.getById("${feed}a$i").executeAsOne().deleted_at)
                }
            }
        } finally {
            driver.close()
        }
    }

    @Test
    fun deleteExpiredArticlesRecordsWhatItJudgedByAndDeletesAnUndoneArticleAgainOnceExpired() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            var now = 40 * MILLIS_PER_DAY
            for (i in 0 until 10) db.insertArticle("recent$i", "f1", publishedAt = 1000L + i, cachedAt = 100 * MILLIS_PER_DAY)
            db.insertArticle("old", "f1", publishedAt = 1L, cachedAt = 5 * MILLIS_PER_DAY + 7)
            val repo = newRepo(db, driver, clock = Clock { now })
            fun old() = db.articlesQueries.getById("old").executeAsOne()

            repo.deleteExpiredArticles(retentionDays = 30)
            assertEquals(listOf(now, now, 5 * MILLIS_PER_DAY + 7), old().let { listOf(it.deleted_at, it.deleted_updated_at, it.deleted_cached_at) })

            // A deletion in effect is not made again.
            now += MILLIS_PER_DAY
            val deleted = old()
            repo.deleteExpiredArticles(retentionDays = 30)
            assertEquals(deleted, old())

            // Another device's later sighting arrives: undone, and kept until that has expired too.
            driver.execute(null, "UPDATE articles SET cached_at = ${20 * MILLIS_PER_DAY} WHERE id = 'old'", 0)
            assertTrue(old().isVisible)
            repo.deleteExpiredArticles(retentionDays = 30)
            assertTrue(old().isVisible)

            now = 60 * MILLIS_PER_DAY
            repo.deleteExpiredArticles(retentionDays = 30)
            assertEquals(listOf(now, now, 20 * MILLIS_PER_DAY), old().let { listOf(it.deleted_at, it.deleted_updated_at, it.deleted_cached_at) })
            assertFalse(old().isVisible)
        } finally {
            driver.close()
        }
    }

    @Test
    fun deleteExpiredArticlesNeverLowersTheRecordedBasis() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            for (i in 0 until 10) db.insertArticle("recent$i", "f1", publishedAt = 1000L + i, cachedAt = 100 * MILLIS_PER_DAY)
            db.insertArticle("old", "f1", publishedAt = 1L, cachedAt = 5 * MILLIS_PER_DAY)
            // Undeleted by an unstar, which leaves the basis another device's deletion brought.
            driver.stampArticleDeleted("old", deletedAt = null, deletedUpdatedAt = 1, deletedCachedAt = 8 * MILLIS_PER_DAY)

            newRepo(db, driver, clock = Clock { 40 * MILLIS_PER_DAY }).deleteExpiredArticles(retentionDays = 30)

            val old = db.articlesQueries.getById("old").executeAsOne()
            assertEquals(40 * MILLIS_PER_DAY, old.deleted_at)
            assertEquals(8 * MILLIS_PER_DAY, old.deleted_cached_at)
        } finally {
            driver.close()
        }
    }

    @Test
    fun anArticleWhoseDeletionIsUndoneTakesOneOfTheLatest10PlacesAndAHiddenOneDoesNot() {
        for ((basis, takesAPlace) in listOf(4 * MILLIS_PER_DAY to true, 5 * MILLIS_PER_DAY to false)) {
            val (driver, db) = inMemoryDb()
            try {
                db.insertFeed("f1")
                db.insertArticle("newest", "f1", publishedAt = 2000L, cachedAt = 5 * MILLIS_PER_DAY + 7)
                driver.stampArticleDeleted("newest", deletedAt = 100L, deletedCachedAt = basis)
                for (i in 0 until 10) db.insertArticle("alive$i", "f1", publishedAt = 1000L + i, cachedAt = 5 * MILLIS_PER_DAY)

                newRepo(db, driver, clock = Clock { 40 * MILLIS_PER_DAY }).deleteExpiredArticles(retentionDays = 30)

                val shown = db.articlesQueries.watchAll().executeAsList().map { it.id }
                val latest = (9 downTo 0).map { "alive$it" }
                assertEquals(if (takesAPlace) listOf("newest") + latest.dropLast(1) else latest, shown, "basis $basis")
            } finally {
                driver.close()
            }
        }
    }

    @Test
    fun upsertDoesNotReviveDeletedArticle() {
        // A feed refresh re-inserts the same (feed_id, guid) via `insert ... ON CONFLICT`. That path
        // must preserve an existing tombstone, otherwise refresh would resurrect a deleted article.
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1", content = "old")
            driver.stampArticleDeleted("a1", deletedAt = 100)

            // Re-fetch the same article (same feed_id + guid = "a1"), as a refresh would.
            db.articlesQueries.insert(
                id = "a1", feed_id = "f1", guid = "a1", url = "https://article/a1", title = "T",
                summary = null, content = "new", author = null, published_at = null, thumbnail_url = null,
                is_read = 0, read_at = null, is_starred = 0, starred_at = null, cached_at = 500,
                search_text = "new", updated_at = 500, created_at = 0,
            )

            val row = db.articlesQueries.getByFeedAndGuid("f1", "a1").executeAsOne()
            assertEquals(100L, row.deleted_at)
            assertEquals("new", row.content) // content did refresh...
            assertTrue(db.articlesQueries.watchAll().executeAsList().isEmpty()) // ...but it stays hidden
        } finally {
            driver.close()
        }
    }

    @Test
    fun watchArticleChangesReflectsArticleCount() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")

            val repo = newRepo(db, driver)
            assertEquals(0L, repo.watchArticleChanges().first())

            db.insertArticle("a1", "f1")
            assertEquals(1L, repo.watchArticleChanges().first())

            db.insertArticle("a2", "f1")
            assertEquals(2L, repo.watchArticleChanges().first())
        } finally {
            driver.close()
        }
    }

    /**
     * The by-tag / by-folder list queries depend on `ks_id_remap` but not on `tags` / `folders`:
     * renaming a folder or tag cannot change the articles listed, so it must not re-emit the list.
     */
    @Test
    fun renamingAFolderOrTagDoesNotReEmitItsArticleList() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFolder("d1", "Work")
            db.insertTag("t1", "News")
            db.insertFeed("f1", folderId = "d1")
            db.insertFeedTag("f1", "t1")
            db.insertArticle("a1", "f1")
            val repo = newRepo(db, driver)
            val folderEmissions = mutableListOf<List<String>>()
            val tagEmissions = mutableListOf<List<String>>()
            val jobs = listOf(
                launch(Dispatchers.Unconfined) { repo.watchArticles(ArticleFilter.Folder("d1")).collect { folderEmissions += it.map { r -> r.id } } },
                launch(Dispatchers.Unconfined) { repo.watchArticles(ArticleFilter.Tag("t1")).collect { tagEmissions += it.map { r -> r.id } } },
            )
            assertEquals(1, folderEmissions.size)
            assertEquals(1, tagEmissions.size)

            db.foldersQueries.updateName(name = "Renamed", now = 5L, id = "d1")
            db.tagsQueries.updateName(name = "Renamed", now = 5L, id = "t1")

            assertEquals(1, folderEmissions.size, "a rename re-emitted the folder's list")
            assertEquals(1, tagEmissions.size, "a rename re-emitted the tag's list")
            jobs.forEach { it.cancel() }
        } finally {
            driver.close()
        }
    }

    /**
     * After a re-key, the query asked with the old id lists the same articles, re-runs when the re-key's
     * notification arrives, and keeps following later changes.
     */
    @Test
    fun afterAReKeyTheOldIdStillListsTheSameArticles() = runTest {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFolder("d-old", "Work")
            db.insertTag("t-old", "News")
            db.insertFeed("f1", folderId = "d-old")
            db.insertFeedTag("f1", "t-old")
            db.insertArticle("a1", "f1")
            val repo = newRepo(db, driver)
            val folderEmissions = mutableListOf<List<String>>()
            val tagEmissions = mutableListOf<List<String>>()
            val jobs = listOf(
                launch(Dispatchers.Unconfined) { repo.watchArticles(ArticleFilter.Folder("d-old")).collect { folderEmissions += it.map { r -> r.id } } },
                launch(Dispatchers.Unconfined) { repo.watchArticles(ArticleFilter.Tag("t-old")).collect { tagEmissions += it.map { r -> r.id } } },
            )

            val folderEmissionsBefore = folderEmissions.size
            val tagEmissionsBefore = tagEmissions.size

            driver.rekeyFolderForTest("d-old", "d-new")
            driver.rekeyTagForTest("t-old", "t-new")
            // A merge writes through its own connection and then notifies these tables.
            driver.notifyListeners("folders", "feeds", "tags", "feed_tags", "articles", "global_settings")

            assertTrue(folderEmissions.size > folderEmissionsBefore, "the old folder id's query re-ran")
            assertTrue(tagEmissions.size > tagEmissionsBefore, "the old tag id's query re-ran")
            assertEquals(listOf("a1"), folderEmissions.last())
            assertEquals(listOf("a1"), tagEmissions.last())
            assertEquals(listOf("a1"), repo.watchArticles(ArticleFilter.Folder("d-new")).first().map { it.id })
            assertEquals(listOf("a1"), repo.watchArticles(ArticleFilter.Tag("t-new")).first().map { it.id })

            // The original subscriptions keep following the re-keyed rows: a new article of the feed
            // reaches both, in the list's own order (newest first).
            db.insertArticle("a2", "f1", publishedAt = 2L)

            assertEquals(listOf("a2", "a1"), folderEmissions.last())
            assertEquals(listOf("a2", "a1"), tagEmissions.last())
            assertEquals(folderEmissions.last(), repo.watchArticles(ArticleFilter.Folder("d-new")).first().map { it.id })
            assertEquals(tagEmissions.last(), repo.watchArticles(ArticleFilter.Tag("t-new")).first().map { it.id })
            jobs.forEach { it.cancel() }
        } finally {
            driver.close()
        }
    }

    // ---- Article ids a feed merge moved (ks_id_remap, kind 'article') ----

    /**
     * Two feeds holding the same article (one guid) are merged: the article moves onto the smaller id of
     * its (feed, guid) key. An id held from before resolves to the row it became, one id at a time, and
     * the batch reads tell a moved id from a live or unknown one in both directions.
     */
    @Test
    fun anArticleIdAFeedMergeMovedResolvesToTheRowItBecame() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("fa", url = "https://ex.com/a")
            db.insertFeed("fb", url = "https://ex.com/b")
            for ((id, feed) in listOf("a-1" to "fa", "b-1" to "fb", "b-2" to "fb")) {
                db.articlesQueries.insert(
                    id = id, feed_id = feed, guid = if (id == "b-2") "other" else "same", url = "https://article/$id",
                    title = "Title $id", summary = null, content = null, author = null, published_at = null,
                    thumbnail_url = null, is_read = 0L, read_at = null, is_starred = 0L, starred_at = null,
                    cached_at = 0L, search_text = "", updated_at = 0L, created_at = 0L,
                )
            }
            db.transaction { FeedIdentitySql.mergeLocally(driver, "fb", "fa") }
            val repo = newRepo(db, driver)

            assertNull(repo.getArticleById("b-1"), "precondition: b-1 was folded into a-1")
            assertEquals("a-1", repo.resolveArticleId("b-1"))
            assertEquals("a-1", repo.getArticleByIdResolved("b-1")?.id)
            assertEquals("b-2", repo.resolveArticleId("b-2"), "a live id resolves to itself")
            assertEquals("missing", repo.resolveArticleId("missing"))
            assertNull(repo.getArticleByIdResolved("missing"))

            assertEquals(mapOf("b-1" to "a-1"), repo.movedArticleIds(listOf("b-1", "b-2", "a-1", "missing")))
            assertEquals(mapOf("b-1" to "a-1"), repo.articleRekeysOnto(listOf("a-1", "b-2")))
            assertEquals(emptyMap(), repo.movedArticleIds(emptyList()))
            assertEquals(emptyMap(), repo.articleRekeysOnto(emptyList()))
        } finally {
            driver.close()
        }
    }
}
