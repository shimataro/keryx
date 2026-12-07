package works.merc.keryx.app.domain

import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.data.local.FtsSearch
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

    /** `search_text` is stored folded for search: full-width ASCII made half-width, then lower-cased. */
    @Test
    fun searchTextIsStoredNormalizedForSearch() {
        val (driver, db) = inMemoryDb()
        try {
            val repo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1L })
            db.insertFeed("f1")
            repo.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", content = "<p>ＡＩ Tool</p>")))
            val a = db.articlesQueries.getByFeedAndGuid("f1", "g1").executeAsOne()
            assertEquals("ai tool", a.search_text)
            // content itself stays as the feed wrote it, for rendering.
            assertEquals("<p>ＡＩ Tool</p>", a.content)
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
            assertEquals("kotlin multiplatform rocks", a.search_text)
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
}
