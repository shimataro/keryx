package works.merc.keryx.app.domain

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import works.merc.keryx.app.core.ArticleBody
import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.MILLIS_PER_DAY
import works.merc.keryx.app.data.local.FtsSearch
import works.merc.keryx.app.data.local.db.Articles
import works.merc.keryx.app.data.local.isVisible
import works.merc.keryx.app.data.remote.ParsedArticle
import works.merc.keryx.app.ftsManager
import works.merc.keryx.app.ftsManagerIndexed
import works.merc.keryx.app.inMemoryDb
import works.merc.keryx.app.insertFeed
import works.merc.keryx.app.stampArticleDeleted
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ArticleUpsertTest {
    @Test
    fun countsNewAndPreservesReadStateOnReupsert() {
        val (driver, db) = inMemoryDb()
        try {
            val repo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1000L })
            db.insertFeed("f1")

            val first = repo.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", title = "A", content = "body", url = "u")))
            assertEquals(1, first)

            val id = db.articlesQueries.getByFeedAndGuid("f1", "g1").executeAsOne().id
            repo.markAsRead(id)
            assertEquals(1L, db.articlesQueries.getById(id).executeAsOne().is_read)

            // Same guid again: not new, read state preserved, metadata refreshed.
            val second = repo.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", title = "A2", content = "body2")))
            assertEquals(0, second)

            val after = db.articlesQueries.getById(id).executeAsOne()
            assertEquals(1L, after.is_read)
            assertEquals("A2", after.title)
            assertEquals("body2", after.search_text)
        } finally {
            driver.close()
        }
    }

    @Test
    fun theStoredBodyIsNamedByItsKindAndHash() {
        val (driver, db) = inMemoryDb()
        try {
            val repo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1000L })
            db.insertFeed("f1")
            fun stored() = db.articlesQueries.getByFeedAndGuid("f1", "g1").executeAsOne()
            fun fetch(content: String? = null, summary: String? = null) =
                repo.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", title = "A", content = content, summary = summary)))
            fun assertNames(content: String?, summary: String?) {
                assertEquals(content to summary, stored().content to stored().summary)
                assertEquals(ArticleBody.kindOf(content, summary), stored().body_kind)
                assertEquals(ArticleBody.hashOf(content, summary), stored().body_hash)
            }

            fetch()
            assertNames(null, null)
            fetch(summary = "s")
            assertNames(null, "s")
            fetch(content = "c", summary = "s")
            assertNames("c", null)
            // A fetch with a lower body keeps the stored one, and its name.
            fetch(summary = "s2")
            assertNames("c", null)
            fetch()
            assertNames("c", null)
            fetch(content = "a\uD83Db")
            assertNames("a\uFFFDb", null)
        } finally {
            driver.close()
        }
    }

    @Test
    fun aFetchFillsInTheTextOfABodyNamedElsewhereAndRanksAnyOtherByTheName() {
        val (driver, db) = inMemoryDb()
        try {
            var now = 1000L
            val repo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { now })
            db.insertFeed("f1")
            fun stored() = db.articlesQueries.getByFeedAndGuid("f1", "g1").executeAsOne()
            fun fetch(content: String? = null, summary: String? = null) {
                now += 100
                repo.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", title = "A", content = content, summary = summary)))
            }
            fetch(summary = "old")
            val old = ArticleBody.hashOf(null, "old")
            val named = ArticleBody.hashOf("named", null)
            driver.execute(null, "UPDATE articles SET body_kind = 2, body_hash = '$named', body_updated_at = 5000", 0)

            // Below the named body, though it is of the kind held.
            fetch(summary = "newer excerpt")
            assertEquals(listOf("old", named, old, 5000L), stored().let { listOf(it.summary, it.body_hash, it.held_body_hash, it.body_updated_at) })

            fetch(content = "named")
            assertEquals(listOf("named", null, named, named, 5000L), stored().let { listOf(it.content, it.summary, it.body_hash, it.held_body_hash, it.body_updated_at) })

            fetch(content = "newest")
            val newest = ArticleBody.hashOf("newest", null)
            assertEquals(listOf("newest", newest, newest, 5001L), stored().let { listOf(it.content, it.body_hash, it.held_body_hash, it.body_updated_at) })
        } finally {
            driver.close()
        }
    }

    /**
     * A row whose body's text is not here must not win over newer bodies with a later stamp: the body it names may have been
     * replaced everywhere, and be gone, by then.
     */
    @Test
    fun whileTheNamedTextIsNotHereANewTitleWaitsForIt() {
        val (driver, db) = inMemoryDb()
        try {
            var now = 1000L
            val repo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { now })
            db.insertFeed("f1")
            fun stored() = db.articlesQueries.getByFeedAndGuid("f1", "g1").executeAsOne()
            fun header() = stored().let { listOf(it.title, it.url, it.author, it.published_at, it.thumbnail_url) }
            fun values(tag: String, at: Long) = listOf(tag, "u$tag", "author $tag", at, "thumbnail $tag")
            fun fetch(tag: String, at: Long, content: String? = null, summary: String? = null) {
                now += 100
                repo.upsertParsed(
                    "f1",
                    listOf(
                        ParsedArticle(
                            guid = "g1", title = tag, content = content, summary = summary, url = "u$tag", author = "author $tag",
                            publishedAtMillis = at, thumbnailUrl = "thumbnail $tag",
                        ),
                    ),
                )
            }
            fetch("A", 1, summary = "old")
            val named = ArticleBody.hashOf("named", null)
            driver.execute(null, "UPDATE articles SET body_kind = 2, body_hash = '$named', body_updated_at = 5000", 0)

            fetch("B", 2, summary = "excerpt")
            assertEquals(values("A", 1), header())
            assertEquals(listOf(named, 5000L), stored().let { listOf(it.body_hash, it.body_updated_at) })

            fetch("C", 3, content = "named")
            assertEquals(values("C", 3), header())
            assertEquals(listOf(named, named, 5001L), stored().let { listOf(it.body_hash, it.held_body_hash, it.body_updated_at) })
        } finally {
            driver.close()
        }
    }

    @Test
    fun fetchingAnUnchangedBodyThatHasNoHashYetRecordsNothing() {
        val (driver, db) = inMemoryDb()
        try {
            val repo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1000L })
            db.insertFeed("f1")
            fun fetch(content: String) = repo.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", title = "A", content = content)))
            fetch("body")
            driver.execute(null, "UPDATE articles SET body_kind = 0, body_hash = NULL, held_body_hash = NULL", 0)
            db.sync_bookkeepingQueries.setCaptureEnabled(1)

            fetch("body")
            assertEquals(emptyList(), db.sync_bookkeepingQueries.outboxAll().executeAsList())

            fetch("changed")
            assertEquals(listOf(1L), db.sync_bookkeepingQueries.outboxAll().executeAsList().map { it.heavy })
            assertEquals(ArticleBody.hashOf("changed", null), db.articlesQueries.getByFeedAndGuid("f1", "g1").executeAsOne().body_hash)
        } finally {
            driver.close()
        }
    }

    @Test
    fun upsertWithoutOverwritingLeavesStoredArticlesAloneAndAddsOnlyNewOnes() {
        val (driver, db) = inMemoryDb()
        try {
            val repo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1000L })
            db.insertFeed("f1")
            repo.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", title = "Stored", content = "stored body")))

            val added = repo.upsertParsed(
                "f1",
                listOf(
                    ParsedArticle(guid = "g1", title = "Older", content = "older body"),
                    ParsedArticle(guid = "g2", title = "New", content = "new body"),
                ),
                overwriteExisting = false,
            )

            assertEquals(1, added)
            val g1 = db.articlesQueries.getByFeedAndGuid("f1", "g1").executeAsOne()
            assertEquals("Stored", g1.title)
            assertEquals("stored body", g1.content)
            assertEquals("new body", db.articlesQueries.getByFeedAndGuid("f1", "g2").executeAsOne().content)
        } finally {
            driver.close()
        }
    }

    @Test
    fun sameArticleGetsSameIdAcrossIndependentDatabases() {
        // Reproduces the cross-device sync bug: two devices independently fetching the same article
        // (same feed_id + guid) must store it under the SAME id, otherwise the merge (matched by id)
        // skips it and read/star state never propagates. Before the deterministic-id fix these ids
        // were random and differed.
        fun storedIdForSameArticle(): String {
            val (driver, db) = inMemoryDb()
            try {
                val repo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1000L })
                db.insertFeed("f1")
                repo.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", title = "A", url = "u")))
                return db.articlesQueries.getByFeedAndGuid("f1", "g1").executeAsOne().id
            } finally {
                driver.close()
            }
        }

        assertEquals(storedIdForSameArticle(), storedIdForSameArticle())
    }

    @Test
    fun searchTextPrefersContentThenSummary() {
        val (driver, db) = inMemoryDb()
        try {
            val repo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1L })
            db.insertFeed("f1")
            repo.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", summary = "only summary")))
            val a = db.articlesQueries.getByFeedAndGuid("f1", "g1").executeAsOne()
            assertEquals("only summary", a.search_text)
        } finally {
            driver.close()
        }
    }

    @Test
    fun summaryIsDroppedWhenContentIsPresent() {
        val (driver, db) = inMemoryDb()
        try {
            val repo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1L })
            db.insertFeed("f1")
            repo.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", content = "body", summary = "summary")))
            val a = db.articlesQueries.getByFeedAndGuid("f1", "g1").executeAsOne()
            // The reader only ever falls back to summary when content is blank, so a summary
            // stored alongside real content would just be a dead duplicate of the article body.
            assertNull(a.summary)
            assertEquals("body", a.content)
        } finally {
            driver.close()
        }
    }

    @Test
    fun summaryIsKeptWhenContentIsBlank() {
        val (driver, db) = inMemoryDb()
        try {
            val repo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1L })
            db.insertFeed("f1")
            repo.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", content = "", summary = "summary")))
            val a = db.articlesQueries.getByFeedAndGuid("f1", "g1").executeAsOne()
            assertEquals("summary", a.summary)
            // Stored as NULL, not "": the merge ranks any content, "" included, above a summary.
            assertNull(a.content)
        } finally {
            driver.close()
        }
    }

    @Test
    fun searchTextStripsHtmlTagsSoTagNamesAreNotSearchable() {
        val (driver, db) = inMemoryDb()
        try {
            val repo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1L })
            db.insertFeed("f1")
            val html = "<div class=\"post\"><p>Kotlin Multiplatform rocks</p></div>"
            repo.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", content = html)))

            val a = db.articlesQueries.getByFeedAndGuid("f1", "g1").executeAsOne()
            // Visible text kept; markup removed. content itself stays raw HTML for rendering.
            assertEquals("Kotlin Multiplatform rocks", a.search_text)
            assertEquals(html, a.content)
            assertFalse(a.search_text.contains("div"))
            assertFalse(a.search_text.contains("class"))

            ftsManagerIndexed(driver)
            // The visible word is searchable; the HTML tag name / attribute is not.
            assertContains(FtsSearch(driver).search("Kotlin", ArticleFilter.All).map { it.id }, a.id)
            assertTrue(FtsSearch(driver).search("div", ArticleFilter.All).isEmpty())
            assertTrue(FtsSearch(driver).search("class", ArticleFilter.All).isEmpty())
        } finally {
            driver.close()
        }
    }

    @Test
    fun duplicateGuidWithinOneBatchIsCountedOnce() {
        val (driver, db) = inMemoryDb()
        try {
            val repo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1000L })
            db.insertFeed("f1")
            // Same guid twice in one batch: the second collides on UNIQUE(feed_id, guid), so only one
            // row exists and it must be counted new exactly once (matching the previous behavior, where
            // the in-transaction re-read saw the first insert before checking the second).
            val count = repo.upsertParsed(
                "f1",
                listOf(
                    ParsedArticle(guid = "g1", title = "A", content = "one"),
                    ParsedArticle(guid = "g1", title = "A again", content = "two"),
                ),
            )
            assertEquals(1, count)
            assertEquals(1L, db.articlesQueries.countArticles().executeAsOne())
        } finally {
            driver.close()
        }
    }

    @Test
    fun mixedBatchCountsOnlyPreviouslyUnseenGuids() {
        val (driver, db) = inMemoryDb()
        try {
            val repo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1000L })
            db.insertFeed("f1")
            assertEquals(1, repo.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", title = "A"))))
            // g1 already stored; g2 and g3 are new -> exactly 2 counted new.
            val count = repo.upsertParsed(
                "f1",
                listOf(
                    ParsedArticle(guid = "g1", title = "A2"),
                    ParsedArticle(guid = "g2", title = "B"),
                    ParsedArticle(guid = "g3", title = "C"),
                ),
            )
            assertEquals(2, count)
        } finally {
            driver.close()
        }
    }

    @Test
    fun reupsertOfSoftDeletedGuidIsNotCountedAsNew() {
        val (driver, db) = inMemoryDb()
        try {
            val repo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1000L })
            db.insertFeed("f1")
            repo.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", title = "A")))
            val id = db.articlesQueries.getByFeedAndGuid("f1", "g1").executeAsOne().id
            driver.stampArticleDeleted(id, deletedAt = 1000L)
            // The row still exists (tombstoned); its guid is already known, so a re-upsert is not
            // "new" — matching the pre-change getByFeedAndGuid existence check, which had no
            // deleted_at filter (getGuidsByFeed likewise includes tombstoned rows).
            assertEquals(0, repo.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", title = "A2"))))
        } finally {
            driver.close()
        }
    }

    @Test
    fun preparingRowsThenCountingThemMatchesPrepareParsed() {
        val (driver, db) = inMemoryDb()
        try {
            val repo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1000L })
            db.insertFeed("f1")
            repo.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", title = "A")))
            // An already-stored guid, a duplicate within the batch, HTML content and a summary-only
            // article: the refresh's split preparation must build exactly what prepareParsed does.
            val parsed = listOf(
                ParsedArticle(guid = "g1", title = "A2", content = "<p>one</p>"),
                ParsedArticle(guid = "g2", title = "B", summary = "<b>sum</b>"),
                ParsedArticle(guid = "g2", title = "B again", content = "two", summary = "dropped"),
            )
            assertEquals(repo.prepareParsed("f1", parsed), repo.countPrepared("f1", repo.prepareRows("f1", parsed)))
        } finally {
            driver.close()
        }
    }

    @Test
    fun preparedRowsAreCountedAgainstWhatIsStoredWhenCounted() {
        val (driver, db) = inMemoryDb()
        try {
            val repo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1000L })
            db.insertFeed("f1")
            // A refresh prepares its rows on the fetch's coroutine, then counts them on the writer. A
            // write landing in between (another refresh of the feed, a sync merge) must be seen by the
            // count, so the article it stored is not reported as new a second time.
            val rows = repo.prepareRows(
                "f1",
                listOf(ParsedArticle(guid = "g1", title = "A"), ParsedArticle(guid = "g2", title = "B")),
            )
            repo.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", title = "A")))
            assertEquals(1, repo.countPrepared("f1", rows).newCount)
        } finally {
            driver.close()
        }
    }

    /** Stores [first] at time 1000 and [second] at 2000 as the same article, then hands over both rows. */
    private fun refetch(
        first: ParsedArticle,
        second: ParsedArticle,
        between: (SqlDriver, String) -> Unit = { _, _ -> },
        check: (before: Articles, after: Articles) -> Unit,
    ) {
        val (driver, db) = inMemoryDb()
        try {
            var now = 1000L
            val repo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { now })
            db.insertFeed("f1")
            repo.upsertParsed("f1", listOf(first))
            val id = db.articlesQueries.getByFeedAndGuid("f1", "g1").executeAsOne().id
            between(driver, id)
            val before = db.articlesQueries.getById(id).executeAsOne()
            now = 2000L
            repo.upsertParsed("f1", listOf(second))
            check(before, db.articlesQueries.getById(id).executeAsOne())
        } finally {
            driver.close()
        }
    }

    @Test
    fun aFetchedSummaryDoesNotReplaceTheStoredContent() = refetch(
        ParsedArticle(guid = "g1", title = "A", content = "full text"),
        ParsedArticle(guid = "g1", title = "A", summary = "teaser"),
    ) { before, after ->
        assertEquals("full text", after.content)
        assertNull(after.summary)
        assertEquals("full text", after.search_text)
        // Nothing the body group holds changed, so its stamp stays where it was.
        assertEquals(before.body_updated_at, after.body_updated_at)
    }

    @Test
    fun aFetchWithoutAnyBodyKeepsTheStoredContent() = refetch(
        ParsedArticle(guid = "g1", title = "A", content = "full text"),
        ParsedArticle(guid = "g1", title = "A"),
    ) { before, after ->
        assertEquals("full text", after.content)
        assertEquals("full text", after.search_text)
        assertEquals(before.body_updated_at, after.body_updated_at)
    }

    @Test
    fun aFetchWithoutAnyBodyKeepsTheStoredSummary() = refetch(
        ParsedArticle(guid = "g1", title = "A", summary = "teaser"),
        ParsedArticle(guid = "g1", title = "A"),
    ) { before, after ->
        assertNull(after.content)
        assertEquals("teaser", after.summary)
        assertEquals("teaser", after.search_text)
        assertEquals(before.body_updated_at, after.body_updated_at)
    }

    @Test
    fun fetchedContentReplacesTheStoredSummary() = refetch(
        ParsedArticle(guid = "g1", title = "A", summary = "teaser"),
        ParsedArticle(guid = "g1", title = "A", content = "full text"),
    ) { _, after ->
        assertEquals("full text", after.content)
        assertNull(after.summary)
        assertEquals("full text", after.search_text)
        assertEquals(2000L, after.body_updated_at)
    }

    @Test
    fun fetchedContentReplacesTheStoredContent() = refetch(
        ParsedArticle(guid = "g1", title = "A", content = "first edition"),
        ParsedArticle(guid = "g1", title = "A", content = "second edition"),
    ) { _, after ->
        assertEquals("second edition", after.content)
        assertEquals("second edition", after.search_text)
        assertEquals(2000L, after.body_updated_at)
    }

    @Test
    fun aFetchedSummaryReplacesTheStoredSummary() = refetch(
        ParsedArticle(guid = "g1", title = "A", summary = "teaser"),
        ParsedArticle(guid = "g1", title = "A", summary = "new teaser"),
    ) { _, after ->
        assertEquals("new teaser", after.summary)
        assertEquals("new teaser", after.search_text)
        assertEquals(2000L, after.body_updated_at)
    }

    @Test
    fun aNewTitleIsTakenWhileTheStoredContentIsKept() = refetch(
        ParsedArticle(guid = "g1", title = "A", content = "full text", url = "u1"),
        ParsedArticle(guid = "g1", title = "A2", summary = "teaser", url = "u2"),
    ) { _, after ->
        assertEquals("A2", after.title)
        assertEquals("u2", after.url)
        assertEquals("full text", after.content)
        assertNull(after.summary)
        // The stamp moves, so the new title reaches the other devices.
        assertEquals(2000L, after.body_updated_at)
    }

    @Test
    fun theStoredContentOfADeletedArticleIsKeptToo() = refetch(
        ParsedArticle(guid = "g1", title = "A", content = "full text"),
        ParsedArticle(guid = "g1", title = "A", summary = "teaser"),
        between = { driver, id -> driver.stampArticleDeleted(id, 1500L) },
    ) { before, after ->
        assertEquals(before.deleted_at, after.deleted_at)
        assertEquals("full text", after.content)
        assertNull(after.summary)
    }

    @Test
    fun blankFetchedContentIsStoredAsNone() = refetch(
        ParsedArticle(guid = "g1", title = "A", content = "full text"),
        ParsedArticle(guid = "g1", title = "A", content = "  ", summary = "teaser"),
    ) { _, after -> assertEquals("full text", after.content) }

    @Test
    fun aRefetchThatKeepsTheStoredContentQueuesNothingToSend() {
        val (driver, db) = inMemoryDb()
        try {
            val repo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1000L })
            db.insertFeed("f1")
            repo.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", title = "A", content = "full text")))
            driver.execute(null, "UPDATE sync_capture SET enabled = 1", 0)
            driver.execute(null, "DELETE FROM sync_outbox", 0)

            repo.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", title = "A", summary = "teaser")))
            assertEquals(0L, outboxCount(driver))

            // The capture is on: a change of the body group is queued.
            repo.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", title = "A2", summary = "teaser")))
            assertEquals(1L, outboxCount(driver))
        } finally {
            driver.close()
        }
    }

    /** Fetches one article on day 5, prepares it with [between], fetches it again on [day], and returns the row. */
    private fun refetchedOn(day: Long, between: (SqlDriver, String) -> Unit = { _, _ -> }): Articles {
        val (driver, db) = inMemoryDb()
        try {
            var now = 5 * MILLIS_PER_DAY
            val repo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { now })
            db.insertFeed("f1")
            fun fetch() = repo.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", title = "A", content = "body")))
            fetch()
            val id = db.articlesQueries.getByFeedAndGuid("f1", "g1").executeAsOne().id
            between(driver, id)
            now = day * MILLIS_PER_DAY
            fetch()
            return db.articlesQueries.getById(id).executeAsOne()
        } finally {
            driver.close()
        }
    }

    @Test
    fun aRefetchMovesCachedAtForwardOnly() {
        assertEquals(6 * MILLIS_PER_DAY, refetchedOn(day = 6).cached_at)
        // The clock was set back: the other devices keep the later time, so this one must too.
        assertEquals(5 * MILLIS_PER_DAY, refetchedOn(day = 4).cached_at)
    }

    @Test
    fun aRefetchOfAHiddenArticleLeavesCachedAtAndTheDeletionInEffect() {
        for (basis in listOf(5 * MILLIS_PER_DAY, null)) {
            val after = refetchedOn(day = 9) { driver, id -> driver.stampArticleDeleted(id, 100, deletedCachedAt = basis) }
            assertEquals(5 * MILLIS_PER_DAY, after.cached_at, "basis $basis")
            assertFalse(after.isVisible, "basis $basis")
        }
    }

    @Test
    fun aRefetchOfADeletedArticleThatIsStillShownMovesCachedAt() {
        val starred = refetchedOn(day = 9) { driver, id ->
            driver.stampArticleDeleted(id, 100, deletedCachedAt = 5 * MILLIS_PER_DAY)
            driver.execute(null, "UPDATE articles SET is_starred = 1", 0)
        }
        assertEquals(9 * MILLIS_PER_DAY, starred.cached_at)
        val undone = refetchedOn(day = 9) { driver, id -> driver.stampArticleDeleted(id, 100, deletedCachedAt = 4 * MILLIS_PER_DAY) }
        assertEquals(9 * MILLIS_PER_DAY, undone.cached_at)
    }

    private fun outboxCount(driver: SqlDriver): Long = driver.executeQuery(
        null,
        "SELECT COUNT(*) FROM sync_outbox",
        { c -> c.next(); QueryResult.Value(c.getLong(0)!!) },
        0,
    ).value
}
