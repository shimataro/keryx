package works.merc.keryx.app.data.local

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.core.HtmlText
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.fileDb
import works.merc.keryx.app.ftsManager
import works.merc.keryx.app.ftsManagerIndexed
import works.merc.keryx.app.awaitConditionBlocking
import works.merc.keryx.app.inMemoryDb
import works.merc.keryx.app.insertFeed
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Inserts an article directly (bypassing the repository) for FTS tests. */
private fun KeryxDatabase.insertArticle(id: String, feedId: String, title: String, content: String?) {
    articlesQueries.insert(
        id = id, feed_id = feedId, guid = id, url = "https://article/$id", title = title,
        summary = null, content = content, author = null, published_at = null,
        thumbnail_url = null, is_read = 0, read_at = null, is_starred = 0, starred_at = null,
        cached_at = 0L, search_text = content ?: "", updated_at = 0L, created_at = 0L,
    )
}

/**
 * Inserts an article the way a sync merge leaves a new one: `search_text = ''` and the row listed in
 * `ks_search_pending`.
 */
private fun KeryxDatabase.insertMergedArticle(id: String, feedId: String, title: String, content: String?, summary: String? = null) {
    articlesQueries.insert(
        id = id, feed_id = feedId, guid = id, url = "https://article/$id", title = title,
        summary = summary, content = content, author = null, published_at = null,
        thumbnail_url = null, is_read = 0, read_at = null, is_starred = 0, starred_at = null,
        cached_at = 0L, search_text = "", updated_at = 0L, created_at = 0L,
    )
}

/**
 * Inserts an article whose `search_text` is [searchText] as given — e.g. the unfolded value an earlier build stored —
 * rather than derived from [content].
 */
private fun KeryxDatabase.insertArticleWithSearchText(id: String, feedId: String, content: String, searchText: String) {
    articlesQueries.insert(
        id = id, feed_id = feedId, guid = id, url = "https://article/$id", title = "Title $id",
        summary = null, content = content, author = null, published_at = null,
        thumbnail_url = null, is_read = 0, read_at = null, is_starred = 0, starred_at = null,
        cached_at = 0L, search_text = searchText, updated_at = 0L, created_at = 0L,
    )
}

/** Whether `articles_fts` holds [articleId] under the FTS5 query [match]. */
private fun SqlDriver.indexMatches(articleId: String, match: String): Boolean {
    var found = false
    executeQuery(
        null,
        "SELECT 1 FROM articles_fts JOIN articles a ON a.rowid = articles_fts.rowid WHERE articles_fts MATCH ? AND a.id = ?;",
        { cursor ->
            found = cursor.next().value
            QueryResult.Unit
        },
        2,
    ) {
        bindString(0, match)
        bindString(1, articleId)
    }
    return found
}

private fun SqlDriver.registerPending(articleId: String) {
    execute(null, "INSERT INTO ks_search_pending (rowid) SELECT rowid FROM articles WHERE id = ?;", 1) {
        bindString(0, articleId)
    }
}

private fun SqlDriver.searchTextOf(articleId: String): String? {
    var text: String? = null
    executeQuery(null, "SELECT search_text FROM articles WHERE id = ?;", { cursor ->
        if (cursor.next().value) text = cursor.getString(0)
        QueryResult.Unit
    }, 1) { bindString(0, articleId) }
    return text
}

private fun SqlDriver.isPending(articleId: String): Boolean =
    countOf("SELECT COUNT(*) FROM ks_search_pending p JOIN articles a ON a.rowid = p.rowid WHERE a.id = '$articleId'") > 0

private fun SqlDriver.isIndexed(articleId: String): Boolean =
    countOf("SELECT COUNT(*) FROM articles_fts_docsize d JOIN articles a ON a.rowid = d.id WHERE a.id = '$articleId'") > 0

/**
 * Holds `indexMissing`'s statement open on a latch and records whether the `'rebuild'` statement is
 * reached while it is still in flight, so the writers' mutual exclusion can be checked without
 * depending on timing.
 */
private class GatedFtsDriver(private val delegate: SqlDriver) : SqlDriver {
    val indexMissingEntered = CountDownLatch(1)
    val releaseIndexMissing = CountDownLatch(1)
    private val indexMissingInFlight = AtomicBoolean(false)
    val rebuildOverlappedIndexMissing = AtomicBoolean(false)

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (app.cash.sqldelight.db.SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> {
        if (sql.contains("INSERT INTO articles_fts(rowid")) {
            indexMissingInFlight.set(true)
            indexMissingEntered.countDown()
            releaseIndexMissing.await()
            return delegate.execute(identifier, sql, parameters, binders)
                .also { indexMissingInFlight.set(false) }
        }
        if (sql.contains("VALUES('rebuild')") && indexMissingInFlight.get()) {
            rebuildOverlappedIndexMissing.set(true)
        }
        return delegate.execute(identifier, sql, parameters, binders)
    }

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (app.cash.sqldelight.db.SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (app.cash.sqldelight.db.SqlPreparedStatement.() -> Unit)?,
    ) = delegate.executeQuery(identifier, sql, mapper, parameters, binders)

    override fun newTransaction() = delegate.newTransaction()
    override fun currentTransaction() = delegate.currentTransaction()
    override fun addListener(vararg queryKeys: String, listener: app.cash.sqldelight.Query.Listener) =
        delegate.addListener(queryKeys = queryKeys, listener = listener)
    override fun removeListener(vararg queryKeys: String, listener: app.cash.sqldelight.Query.Listener) =
        delegate.removeListener(queryKeys = queryKeys, listener = listener)
    override fun notifyListeners(vararg queryKeys: String) = delegate.notifyListeners(queryKeys = queryKeys)
    override fun close() = delegate.close()
}

class FtsManagerTest {

    /**
     * The daily idle `rebuildIndex` and a refresh's `indexMissing` must never run at once: the idle
     * gate in `main.kt` is a lock-free `ActivityCenter` check, so a refresh starting just after it
     * passes is not seen. Overlapping is always wasted work (a rebuild subsumes an incremental
     * insert), and on a corpus whose rebuild outlasts `busy_timeout` the loser throws a raw
     * SQLiteException that no caller catches.
     */
    @Test
    fun indexMissingAndRebuildIndexDoNotOverlap() {
        val (raw, db) = inMemoryDb()
        val driver = GatedFtsDriver(raw)
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1", "Hello World", "some body text")
            val manager = FtsManager(driver)
            manager.createTable()

            val indexer = Thread { runBlocking { manager.indexMissing() } }.apply { start() }
            assertTrue(driver.indexMissingEntered.await(5, TimeUnit.SECONDS), "indexMissing never started")

            // Start the rebuild while indexMissing is provably mid-statement, and wait until it has
            // either parked on the write mutex (WAITING / TIMED_WAITING, since runBlocking parks with
            // parkNanos: the lock is doing its job) or run its statement to completion
            // (TERMINATED: it got past the lock). rebuildIndex takes the mutex with no suspension
            // before it, so it reaches one of the two without further help.
            val rebuilder = Thread { runBlocking { manager.rebuildIndex() } }.apply { start() }
            awaitConditionBlocking {
                rebuilder.state in setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING, Thread.State.TERMINATED)
            }
            driver.releaseIndexMissing.countDown()
            indexer.join(5_000)
            rebuilder.join(5_000)

            assertFalse(
                driver.rebuildOverlappedIndexMissing.get(),
                "rebuildIndex ran its statement while indexMissing was still in flight",
            )
        } finally {
            driver.releaseIndexMissing.countDown()
            raw.close()
        }
    }

    @Test
    fun existsIsFalseBeforeTableIsCreated() {
        val (driver, _) = inMemoryDb()
        try {
            assertFalse(ftsManager(driver).exists())
        } finally {
            driver.close()
        }
    }

    @Test
    fun createTableMakesExistsTrue() {
        val (driver, _) = inMemoryDb()
        try {
            val manager = ftsManager(driver)
            manager.createTable()
            assertTrue(manager.exists())
        } finally {
            driver.close()
        }
    }

    @Test
    fun ensureIndexedIsIdempotentAndKeepsDataSearchable() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1", "Hello World", "some body text")

            val manager = ftsManager(driver)
            runBlocking { manager.ensureIndexed() } // table absent -> creates + backfills
            assertTrue(manager.exists())

            val search = FtsSearch(driver)
            assertEquals(listOf("a1"), search.search("Hello", ArticleFilter.All).map { it.id })

            // Calling again backfills nothing (already indexed) and must not wipe or duplicate data.
            runBlocking { manager.ensureIndexed() }
            assertTrue(manager.exists())
            assertEquals(listOf("a1"), search.search("Hello", ArticleFilter.All).map { it.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun rebuildIndexMakesInsertedArticlesSearchable() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1", "Kotlin Multiplatform", "cross platform apps")
            db.insertArticle("a2", "f1", "Unrelated", "nothing to do with it")

            val manager = ftsManager(driver)
            // rebuildIndex() no longer creates the table (the live table is never dropped, so it
            // always exists after startup ensureIndexed()); create it first, as startup would.
            manager.createTable()
            runBlocking { manager.rebuildIndex() }

            val ids = FtsSearch(driver).search("Kotlin", ArticleFilter.All).map { it.id }
            assertEquals(listOf("a1"), ids)
        } finally {
            driver.close()
        }
    }

    /**
     * A merged article whose recompute an earlier call left undone is still pending with `''`. The
     * daily rebuild must recompute it before `'rebuild'` indexes it: indexed with `''`, the next
     * `indexMissing` would recompute it but skip it as already indexed, leaving its body unsearchable.
     */
    @Test
    fun rebuildIndexRecomputesPendingSearchTextBeforeIndexing() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertMergedArticle("a1", "f1", "Merged", "<p>pending pangolin</p>")
            driver.registerPending("a1")
            val manager = ftsManager(driver)
            manager.createTable()

            runBlocking { manager.rebuildIndex() }

            assertEquals("pending pangolin", driver.searchTextOf("a1"))
            assertFalse(driver.isPending("a1"))
            assertEquals(listOf("a1"), FtsSearch(driver).search("pangolin", ArticleFilter.All).map { it.id })
        } finally {
            driver.close()
        }
    }

    /**
     * A row whose body changes during the rebuild's recompute stays pending; `'rebuild'` would index
     * it with its `''`, so the rebuild takes it back out of the index, and the next `indexMissing`
     * recomputes and indexes it. Runs on a file DB, so the concurrent write goes through a connection
     * of its own.
     */
    @Test
    fun rebuildIndexLeavesARowStillPendingOutOfTheIndexForTheNextIndexMissing() {
        val (file, driver, db) = fileDb()
        try {
            db.insertFeed("f1")
            db.insertMergedArticle("a1", "f1", "Changing", "<p>older ocelot</p>")
            db.insertMergedArticle("a2", "f1", "Steady", "<p>steady stoat</p>")
            listOf("a1", "a2").forEach(driver::registerPending)
            var interleaved = false
            val manager = FtsManager(
                driver,
                beforePendingWrite = {
                    if (!interleaved) {
                        interleaved = true
                        driver.execute(null, "UPDATE articles SET content = '<p>newer narwhal</p>' WHERE id = 'a1';", 0)
                    }
                },
                toSearchText = HtmlText::toSearchText,
            )
            manager.createTable()

            runBlocking { manager.rebuildIndex() }

            assertTrue(interleaved)
            assertTrue(driver.isPending("a1"))
            assertFalse(driver.isIndexed("a1"), "a row still pending must not stay indexed with ''")
            assertTrue(driver.isIndexed("a2"))
            // The index is still internally consistent after the external-content 'delete'.
            driver.execute(null, "INSERT INTO articles_fts(articles_fts, rank) VALUES('integrity-check', 0);", 0)
            assertEquals(listOf("a2"), FtsSearch(driver).search("stoat", ArticleFilter.All).map { it.id })

            runBlocking { manager.indexMissing() }

            assertEquals("newer narwhal", driver.searchTextOf("a1"))
            assertFalse(driver.isPending("a1"))
            assertEquals(listOf("a1"), FtsSearch(driver).search("narwhal", ArticleFilter.All).map { it.id })
            assertEquals(listOf("a1"), FtsSearch(driver).search("Changing", ArticleFilter.All).map { it.id })
            assertTrue(FtsSearch(driver).search("ocelot", ArticleFilter.All).isEmpty())
            // Back in step with the content table: the full check (rank = 1) compares against it too.
            driver.execute(null, "INSERT INTO articles_fts(articles_fts, rank) VALUES('integrity-check', 1);", 0)
        } finally {
            driver.close()
            file.delete()
        }
    }

    /**
     * A starred article another device's cache cleanup deleted is still visible, so both index writers
     * must index it: the hot path's `indexMissing` and the daily `rebuildIndex`. Pins that neither
     * filters articles on `deleted_at` alone (see docs/testing.md, "Article visibility").
     */
    @Test
    fun indexMissingAndTheDailyRebuildIndexAStarredDeletedArticle() {
        fun starredDeletedDb(): Pair<SqlDriver, KeryxDatabase> {
            val (driver, db) = inMemoryDb()
            db.insertFeed("f1")
            db.insertArticle("a1", "f1", "Kotlin Starred", "kept by its star")
            driver.execute(
                null,
                "UPDATE articles SET is_starred = 1, starred_at = 100, deleted_at = 200, deleted_updated_at = 200 WHERE id = 'a1'",
                0,
            )
            return driver to db
        }

        val (incrementalDriver, _) = starredDeletedDb()
        try {
            val manager = ftsManager(incrementalDriver)
            manager.createTable()
            runBlocking { manager.indexMissing() }
            assertTrue(incrementalDriver.isIndexed("a1"))
            assertEquals(listOf("a1"), FtsSearch(incrementalDriver).search("Kotlin", ArticleFilter.All).map { it.id })
        } finally {
            incrementalDriver.close()
        }

        val (rebuildDriver, _) = starredDeletedDb()
        try {
            val manager = ftsManager(rebuildDriver)
            manager.createTable()
            runBlocking { manager.rebuildIndex() }
            assertTrue(rebuildDriver.isIndexed("a1"))
            assertEquals(listOf("a1"), FtsSearch(rebuildDriver).search("Kotlin", ArticleFilter.All).map { it.id })
        } finally {
            rebuildDriver.close()
        }
    }

    @Test
    fun indexMissingAddsNewRowsWithoutWipingExisting() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1", "Kotlin One", "first body")
            val manager = ftsManager(driver)
            runBlocking { manager.ensureIndexed() } // indexes a1
            assertEquals(listOf("a1"), FtsSearch(driver).search("Kotlin", ArticleFilter.All).map { it.id })

            // A newly-arrived article is picked up incrementally, and the already-indexed row is not
            // wiped (a concurrent search would never regress to zero hits).
            db.insertArticle("a2", "f1", "Kotlin Two", "second body")
            runBlocking { manager.indexMissing() }

            assertEquals(setOf("a1", "a2"), FtsSearch(driver).search("Kotlin", ArticleFilter.All).map { it.id }.toSet())
            assertEquals(2L, driver.countOf("SELECT COUNT(*) FROM articles_fts_docsize"))
        } finally {
            driver.close()
        }
    }

    @Test
    fun ensureIndexedBackfillsAndPersistsOnFileDb() {
        val (file, driver, db) = fileDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1", "Kotlin Multiplatform", "cross platform apps")

            // The articles were inserted with no FTS index yet. ensureIndexed() must create the
            // table and index the existing rows — and it must PERSIST on a real file-backed DB
            // (JdbcSqliteDriver opens a fresh connection per statement for file DBs), not only for
            // the in-memory driver every other FTS test uses. This is the gap that hid the bug.
            ftsManagerIndexed(driver)

            assertEquals(listOf("a1"), FtsSearch(driver).search("Kotlin", ArticleFilter.All).map { it.id })
        } finally {
            driver.close()
            file.delete()
        }
    }

    @Test
    fun ensureIndexedRepopulatesEmptyButPresentTable() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            val manager = ftsManager(driver)
            // Reproduce the reported bug: the FTS table exists but the article was inserted after
            // it (external-content FTS5 has no triggers, so the row is never auto-indexed), leaving
            // the index empty. The old ensureExists() no-opped here because the table was present.
            manager.createTable()
            db.insertArticle("a1", "f1", "Kotlin Multiplatform", "cross platform apps")
            assertTrue(FtsSearch(driver).search("Kotlin", ArticleFilter.All).isEmpty())

            runBlocking { manager.ensureIndexed() }

            assertEquals(listOf("a1"), FtsSearch(driver).search("Kotlin", ArticleFilter.All).map { it.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun ensureIndexedIfTableAbsentCreatesAndBackfillsOnFirstCall() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1", "Kotlin Multiplatform", "cross platform apps")

            val manager = ftsManager(driver)
            assertFalse(manager.exists())

            runBlocking { manager.ensureIndexedIfTableAbsent() }

            assertTrue(manager.exists())
            assertEquals(listOf("a1"), FtsSearch(driver).search("Kotlin", ArticleFilter.All).map { it.id })
        } finally {
            driver.close()
        }
    }

    /**
     * The whole point of [FtsManager.ensureIndexedIfTableAbsent] over [FtsManager.ensureIndexed] —
     * it must skip [FtsManager.indexMissing]'s scan once the table already exists, even if that
     * means an article inserted after table creation stays unindexed until the next hot-path
     * [FtsManager.indexMissing] call (feed refresh / sync) or the daily [FtsManager.rebuildIndex]
     * heal. This is the accepted trade-off documented on the function's own KDoc — a call site that
     * runs on every process start must not pay indexMissing's O(articles) scan every time.
     */
    @Test
    fun ensureIndexedIfTableAbsentSkipsTheBackfillWhenTheTableAlreadyExists() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            val manager = ftsManager(driver)
            manager.createTable()
            db.insertArticle("a1", "f1", "Kotlin Multiplatform", "cross platform apps")
            assertTrue(FtsSearch(driver).search("Kotlin", ArticleFilter.All).isEmpty())

            runBlocking { manager.ensureIndexedIfTableAbsent() }

            assertTrue(FtsSearch(driver).search("Kotlin", ArticleFilter.All).isEmpty(), "must not have backfilled once the table already existed")
        } finally {
            driver.close()
        }
    }

    @Test
    fun ensureIndexedTwiceDoesNotDuplicateIndexedRows() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticle("a1", "f1", "Kotlin", "body one")
            db.insertArticle("a2", "f1", "Serialization", "body two")

            val manager = ftsManager(driver)
            runBlocking { manager.ensureIndexed() }
            runBlocking { manager.ensureIndexed() }

            // Exactly one index document per article — the second call backfills nothing.
            assertEquals(2L, driver.countOf("SELECT COUNT(*) FROM articles_fts_docsize"))
            assertEquals(listOf("a1"), FtsSearch(driver).search("Kotlin", ArticleFilter.All).map { it.id })
            assertEquals(listOf("a2"), FtsSearch(driver).search("Serialization", ArticleFilter.All).map { it.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun indexMissingRecomputesPendingSearchTextBeforeIndexing() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertMergedArticle("a1", "f1", "First", "<p>Hello <b>zephyrine</b></p>")
            db.insertMergedArticle("a2", "f1", "Second", content = null, summary = "<i>quokkasaurus</i>")
            db.insertMergedArticle("a3", "f1", "Third", content = null)
            listOf("a1", "a2", "a3").forEach(driver::registerPending)
            val manager = ftsManager(driver)
            manager.createTable()

            runBlocking { manager.indexMissing() }

            assertEquals("hello zephyrine", driver.searchTextOf("a1"))
            assertEquals("quokkasaurus", driver.searchTextOf("a2"))
            assertEquals("", driver.searchTextOf("a3"))
            assertEquals(0L, driver.countOf("SELECT COUNT(*) FROM ks_search_pending"))
            assertEquals(3L, driver.countOf("SELECT COUNT(*) FROM articles_fts_docsize"))
            val search = FtsSearch(driver)
            assertEquals(listOf("a1"), search.search("zephyrine", ArticleFilter.All).map { it.id })
            assertEquals(listOf("a2"), search.search("quokkasaurus", ArticleFilter.All).map { it.id })
        } finally {
            driver.close()
        }
    }

    /** A pending row's recomputed `search_text` is folded for search, like the one a refresh stores. */
    @Test
    fun recomputedSearchTextIsNormalized() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertMergedArticle("a1", "f1", "Merged", "<p>ＡＩ Tool</p>")
            driver.registerPending("a1")
            val manager = ftsManager(driver)
            manager.createTable()

            runBlocking { manager.indexMissing() }

            assertEquals("ai tool", driver.searchTextOf("a1"))
        } finally {
            driver.close()
        }
    }

    /**
     * The daily rebuild registers exactly the rows whose `search_text` an earlier build stored unfolded (an ASCII
     * capital or a full-width ASCII character), recomputes them, and indexes their folded text; a row already folded
     * is neither registered nor converted, so a second rebuild converts nothing.
     */
    @Test
    fun rebuildIndexRecomputesOnlyRowsStoredUnnormalized() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticleWithSearchText("upper", "f1", "<p>Old Capital text</p>", "Old Capital text")
            db.insertArticleWithSearchText("wide", "f1", "<p>wide ｓｐａｒｋ text</p>", "wide ｓｐａｒｋ text")
            db.insertArticleWithSearchText("folded", "f1", "<p>Already Folded</p>", "already folded")
            db.insertArticleWithSearchText("japanese", "f1", "<p>日本語の本文です。</p>", "日本語の本文です。")
            val converted = mutableListOf<String>()
            val manager = FtsManager(
                driver,
                beforePendingWrite = {},
                toSearchText = { html -> converted += html; HtmlText.toSearchText(html) },
            )
            manager.createTable()
            runBlocking { manager.indexMissing() }
            assertTrue(converted.isEmpty(), "nothing is pending before the rebuild")
            assertFalse(driver.indexMatches("wide", "\"spark\""), "the unfolded text is what the index holds at first")

            runBlocking { manager.rebuildIndex() }

            assertEquals(listOf("<p>Old Capital text</p>", "<p>wide ｓｐａｒｋ text</p>"), converted)
            assertEquals("old capital text", driver.searchTextOf("upper"))
            assertEquals("wide spark text", driver.searchTextOf("wide"))
            assertEquals("already folded", driver.searchTextOf("folded"))
            assertEquals("日本語の本文です。", driver.searchTextOf("japanese"))
            assertEquals(0L, driver.countOf("SELECT COUNT(*) FROM ks_search_pending"))
            assertTrue(driver.indexMatches("wide", "\"spark\""), "the folded text is indexed")
            driver.execute(null, "INSERT INTO articles_fts(articles_fts, rank) VALUES('integrity-check', 1);", 0)

            converted.clear()
            runBlocking { manager.rebuildIndex() }

            assertTrue(converted.isEmpty(), "a folded row is never converted again: $converted")
        } finally {
            driver.close()
        }
    }

    /**
     * The daily rebuild also folds a row whose only unfolded characters fold into a letter whose case forms do not
     * give them back (the Kelvin sign, `ſ`, `İ`) and that holds no ASCII capital, and the search finds it before and
     * after: a 2-character term through the unfolded-row check, then through its folded text; a 3+-character term
     * through the index, which holds the folded text once the rebuild has run.
     */
    @Test
    fun rebuildIndexFoldsRowsWhoseLettersTheCaseFormsCannotReach() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticleWithSearchText("kelvin", "f1", "<p>Ka note</p>", "Ka note")
            db.insertArticleWithSearchText("longs", "f1", "<p>ſa note</p>", "ſa note")
            db.insertArticleWithSearchText("dotted", "f1", "<p>İstanbul trip</p>", "İstanbul trip")
            val manager = ftsManager(driver)
            manager.createTable()
            runBlocking { manager.indexMissing() }
            val search = FtsSearch(driver)
            assertEquals(listOf("kelvin"), search.search("ka", ArticleFilter.All).map { it.id })
            assertEquals(listOf("longs"), search.search("sa", ArticleFilter.All).map { it.id })

            runBlocking { manager.rebuildIndex() }

            assertEquals("ka note", driver.searchTextOf("kelvin"))
            assertEquals("sa note", driver.searchTextOf("longs"))
            assertEquals("istanbul trip", driver.searchTextOf("dotted"))
            assertEquals(listOf("kelvin"), search.search("ka", ArticleFilter.All).map { it.id })
            assertEquals(listOf("longs"), search.search("sa", ArticleFilter.All).map { it.id })
            assertEquals(listOf("dotted"), search.search("istanbul", ArticleFilter.All).map { it.id })
            assertEquals(0L, driver.countOf("SELECT COUNT(*) FROM ks_search_pending"))
        } finally {
            driver.close()
        }
    }

    /**
     * A row stored unfolded whose body changes between the fold pass's read and its write keeps its
     * unfolded text — and stays in the index: the pass never registers it in `ks_search_pending`, so the
     * rebuild's `'delete'` of rows still pending cannot take it out. Runs on a file DB, so the concurrent
     * write goes through a connection of its own.
     */
    @Test
    fun aRowStoredUnfoldedWhoseBodyChangesDuringTheFoldStaysIndexed() {
        val (file, driver, db) = fileDb()
        try {
            db.insertFeed("f1")
            db.insertArticleWithSearchText("legacy", "f1", "<p>Legacy Lynx text</p>", "Legacy Lynx text")
            var interleaved = false
            val manager = FtsManager(
                driver,
                beforePendingWrite = {
                    if (!interleaved) {
                        interleaved = true
                        driver.execute(null, "UPDATE articles SET content = '<p>Changed Content</p>' WHERE id = 'legacy';", 0)
                    }
                },
                toSearchText = HtmlText::toSearchText,
            )
            manager.createTable()
            runBlocking { manager.indexMissing() }
            assertTrue(driver.isIndexed("legacy"))

            runBlocking { manager.rebuildIndex() }

            assertTrue(interleaved)
            assertEquals("Legacy Lynx text", driver.searchTextOf("legacy"), "the update missed, so the text is as it was")
            assertFalse(driver.isPending("legacy"))
            assertTrue(driver.isIndexed("legacy"), "a row the fold could not write stays in the index")
            assertEquals(listOf("legacy"), FtsSearch(driver).search("title:legacy", ArticleFilter.All).map { it.id })
            driver.execute(null, "INSERT INTO articles_fts(articles_fts, rank) VALUES('integrity-check', 1);", 0)
        } finally {
            driver.close()
            file.delete()
        }
    }

    /**
     * The rebuild writes past SQLDelight's listeners, so it announces an `articles` change itself — once, after its
     * commit, so a search re-run from the listener already sees the rebuilt index.
     */
    @Test
    fun rebuildIndexNotifiesArticlesListenersAfterItCommits() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            val manager = ftsManagerIndexed(driver)
            // Not indexed until the rebuild: inserted after the index caught up, with no indexMissing() since.
            db.insertArticle("a1", "f1", "Plain title", "<p>wombat sighting</p>")
            assertTrue(FtsSearch(driver).search("wombat", ArticleFilter.All).isEmpty())
            val seen = mutableListOf<List<String>>()
            driver.addListener("articles") {
                seen += FtsSearch(driver).search("wombat", ArticleFilter.All).map { it.id }
            }

            runBlocking { manager.rebuildIndex() }

            assertEquals(listOf(listOf("a1")), seen, "notified exactly once, after the rebuilt index was committed")
        } finally {
            driver.close()
        }
    }

    /** A row stored unfolded whose conversion throws keeps its unfolded text rather than getting `''`, and stays indexed. */
    @Test
    fun aRowStoredUnfoldedWhoseConversionFailsKeepsItsText() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertArticleWithSearchText("broken", "f1", "<p>Boom Text</p>", "Boom Text")
            db.insertArticleWithSearchText("fine", "f1", "<p>Fine Text</p>", "Fine Text")
            val manager = FtsManager(
                driver,
                beforePendingWrite = {},
                toSearchText = { html -> if ("Boom" in html) error("conversion failed") else HtmlText.toSearchText(html) },
            )
            manager.createTable()
            runBlocking { manager.indexMissing() }

            runBlocking { manager.rebuildIndex() }

            assertEquals("Boom Text", driver.searchTextOf("broken"))
            assertEquals("fine text", driver.searchTextOf("fine"))
            assertFalse(driver.isPending("broken"))
            assertTrue(driver.isIndexed("broken"))
            assertEquals(listOf("broken"), FtsSearch(driver).search("boom", ArticleFilter.All).map { it.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun aRowWhoseConversionFailsGetsEmptyTextAndTheOthersStillProceed() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertMergedArticle("a1", "f1", "Broken article", "<p>boom</p>")
            db.insertMergedArticle("a2", "f1", "Fine article", "<p>fine wombatish</p>")
            listOf("a1", "a2").forEach(driver::registerPending)
            val manager = FtsManager(
                driver,
                beforePendingWrite = {},
                toSearchText = { html -> if ("boom" in html) error("conversion failure") else HtmlText.toSearchText(html) },
            )
            manager.createTable()

            runBlocking { manager.indexMissing() }

            assertEquals("", driver.searchTextOf("a1"))
            assertFalse(driver.isPending("a1"))
            assertTrue(driver.isIndexed("a1"), "a row whose conversion failed is still indexed (by its title)")
            assertEquals("fine wombatish", driver.searchTextOf("a2"))
            assertFalse(driver.isPending("a2"))
            assertEquals(listOf("a2"), FtsSearch(driver).search("wombatish", ArticleFilter.All).map { it.id })
        } finally {
            driver.close()
        }
    }

    /**
     * A body changed by another writer between the batch's read and its write must not be
     * overwritten with text computed from the old body, nor leave the pending list: the row stays
     * pending, is not indexed (it would be indexed with its `''`), and the next call processes it.
     * Runs on a file DB, so the concurrent write goes through a connection of its own.
     */
    @Test
    fun aBodyChangedBetweenReadAndWriteStaysPendingAndIsNotIndexedUntilTheNextCall() {
        val (file, driver, db) = fileDb()
        try {
            db.insertFeed("f1")
            db.insertMergedArticle("a1", "f1", "Changing", "<p>older ocelot</p>")
            db.insertMergedArticle("a2", "f1", "Steady", "<p>steady stoat</p>")
            listOf("a1", "a2").forEach(driver::registerPending)
            var interleaved = false
            val manager = FtsManager(
                driver,
                beforePendingWrite = {
                    if (!interleaved) {
                        interleaved = true
                        driver.execute(null, "UPDATE articles SET content = '<p>newer narwhal</p>' WHERE id = 'a1';", 0)
                    }
                },
                toSearchText = HtmlText::toSearchText,
            )
            manager.createTable()

            runBlocking { manager.indexMissing() }

            assertTrue(interleaved)
            assertEquals("", driver.searchTextOf("a1"), "stale text must not be written over a newer body")
            assertTrue(driver.isPending("a1"))
            assertFalse(driver.isIndexed("a1"), "a row still pending must not be indexed with ''")
            assertEquals("steady stoat", driver.searchTextOf("a2"))
            assertTrue(driver.isIndexed("a2"))

            runBlocking { manager.indexMissing() }

            assertEquals("newer narwhal", driver.searchTextOf("a1"))
            assertFalse(driver.isPending("a1"))
            assertEquals(listOf("a1"), FtsSearch(driver).search("narwhal", ArticleFilter.All).map { it.id })
            assertTrue(FtsSearch(driver).search("ocelot", ArticleFilter.All).isEmpty())
        } finally {
            driver.close()
            file.delete()
        }
    }

    @Test
    fun recomputingSearchTextRecordsNothingInTheOutbox() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertMergedArticle("a1", "f1", "Captured", "<p>outbox octopus</p>")
            driver.registerPending("a1")
            db.sync_bookkeepingQueries.setCaptureEnabled(1L)
            val manager = ftsManager(driver)
            manager.createTable()

            runBlocking { manager.indexMissing() }

            assertEquals("outbox octopus", driver.searchTextOf("a1"))
            assertTrue(db.sync_bookkeepingQueries.outboxAll().executeAsList().isEmpty())
        } finally {
            driver.close()
        }
    }

    @Test
    fun aPendingRowWithNoArticleIsDropped() {
        val (driver, _) = inMemoryDb()
        try {
            driver.execute(null, "INSERT INTO ks_search_pending (rowid) VALUES (9999);", 0)
            val manager = ftsManager(driver)
            manager.createTable()

            runBlocking { manager.indexMissing() }

            assertEquals(0L, driver.countOf("SELECT COUNT(*) FROM ks_search_pending"))
        } finally {
            driver.close()
        }
    }

    /** A body longer than one inline read is read in chunks, and the chunks join back exactly. */
    @Test
    fun aLongBodyIsReadInChunksAndRecomputedExactly() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            // Over 300K characters, with supplementary-plane characters across the chunk boundaries.
            val content = "<p>" + "ab \uD83D\uDE00 ".repeat(60_000) + "xylophonics</p>"
            db.insertMergedArticle("a1", "f1", "Long", content)
            driver.registerPending("a1")
            val manager = ftsManager(driver)
            manager.createTable()

            runBlocking { manager.indexMissing() }

            assertFalse(driver.isPending("a1"))
            assertEquals(HtmlText.toSearchText(content), driver.searchTextOf("a1"))
            assertEquals(listOf("a1"), FtsSearch(driver).search("xylophonics", ArticleFilter.All).map { it.id })
        } finally {
            driver.close()
        }
    }

    /**
     * The inline-vs-chunked decision measures a body in bytes. `length()` on TEXT stops at the first
     * NUL, so a long body with an early NUL used to be read inline — on Android, overflowing the
     * `CursorWindow` on every call and leaving the row pending for good.
     */
    @Test
    fun theBatchReadMeasuresABodyWithAnEarlyNulInBytes() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            db.insertMergedArticle("a1", "f1", "Nul", "a" + "\u0000" + "x".repeat(SMALL_INLINE_BOUND.toInt() * 2))
            driver.registerPending("a1")
            assertEquals(1L, driver.countOf("SELECT COUNT(*) FROM articles WHERE length(content) = 1"), "length() on the text stops at the NUL")
            val manager = smallBoundManager(driver)

            var contentBytes: Long? = null
            var inlineContent: ByteArray? = ByteArray(0)
            var fits: Long? = null
            driver.executeQuery(null, manager.pendingRowSql(), { cursor ->
                assertTrue(cursor.next().value)
                contentBytes = cursor.getLong(0)
                inlineContent = cursor.getBytes(2)
                fits = cursor.getLong(4)
                QueryResult.Unit
            }, 4) {
                bindLong(0, SMALL_INLINE_BOUND)
                bindLong(1, SMALL_INLINE_BOUND)
                bindLong(2, Long.MAX_VALUE)
                bindLong(3, driver.rowidOf("a1"))
            }

            assertTrue((contentBytes ?: 0L) > SMALL_INLINE_BOUND, "the body must be measured in bytes, got $contentBytes")
            assertEquals(null, inlineContent, "a body over the bound in bytes must not be read inline")
            assertEquals(0L, fits)
        } finally {
            driver.close()
        }
    }

    /** A body over the inline bound in bytes goes through the chunked read and leaves the pending list. */
    @Test
    fun aBodyOverTheInlineBoundInBytesIsRecomputedAndLeavesPending() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            val content = "<p>" + "ab \uD83D\uDE00 ".repeat(40) + "marmosetic</p>"
            db.insertMergedArticle("a1", "f1", "Long", content)
            driver.registerPending("a1")
            val manager = smallBoundManager(driver)
            manager.createTable()

            runBlocking { manager.indexMissing() }

            assertFalse(driver.isPending("a1"))
            assertEquals(HtmlText.toSearchText(content), driver.searchTextOf("a1"))
            assertEquals(listOf("a1"), FtsSearch(driver).search("marmosetic", ArticleFilter.All).map { it.id })
        } finally {
            driver.close()
        }
    }

    /**
     * A short body containing a NUL is read inline as bytes, and the conditional update compares
     * those bytes, so the row is recomputed and leaves the pending list.
     */
    @Test
    fun aShortBodyWithANulIsRecomputedAndLeavesPending() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            val content = "<p>before\u0000after gecko</p>"
            db.insertMergedArticle("a1", "f1", "Nul", content, summary = "s\u0000ummary")
            driver.registerPending("a1")
            assertEquals(
                1L,
                driver.countOf("SELECT COUNT(*) FROM articles WHERE length(CAST(content AS BLOB)) > length(content) AND length(CAST(summary AS BLOB)) > length(summary)"),
                "the NULs must be stored, so the byte comparison is what is exercised",
            )
            val manager = ftsManager(driver)
            manager.createTable()

            runBlocking { manager.indexMissing() }

            assertFalse(driver.isPending("a1"))
            assertEquals(HtmlText.toSearchText(content), driver.searchTextOf("a1"))
            assertTrue(driver.isIndexed("a1"))
        } finally {
            driver.close()
        }
    }

    /**
     * A long body whose first NUL lies past the first chunk is reassembled whole: the chunks are read
     * as bytes, since TEXT `substr` stops at the first NUL and would leave the body truncated, the
     * byte comparison unmatched and the row pending forever.
     */
    @Test
    fun aLongBodyWithANulPastTheFirstChunkIsReassembledWhole() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            val content = "a".repeat(17) + "\u0000zephyrine" + "<p>body-term</p>"
            db.insertMergedArticle("a1", "f1", "Nul", content)
            driver.registerPending("a1")
            assertEquals(
                1L,
                driver.countOf("SELECT COUNT(*) FROM articles WHERE length(CAST(content AS BLOB)) > length(content)"),
                "the NUL must be stored, so the chunked byte read is what is exercised",
            )
            val manager = smallBoundManager(driver, TINY_INLINE_BOUND)
            manager.createTable()

            runBlocking { manager.indexMissing() }

            assertFalse(driver.isPending("a1"))
            val searchText = driver.searchTextOf("a1").orEmpty()
            assertEquals(HtmlText.toSearchText(content), searchText)
            assertTrue("zephyrine" in searchText, searchText)
            assertTrue("body-term" in searchText, searchText)
            assertTrue(driver.isIndexed("a1"))
        } finally {
            driver.close()
        }
    }

    /** Multibyte characters split across byte-chunk boundaries survive, since bytes are decoded once after assembly. */
    @Test
    fun aMultibyteBodySplitAcrossChunksIsRestoredExactly() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            // An odd ASCII prefix keeps the 4-byte emoji off the 16-byte chunk boundaries.
            val content = "<p>x" + "\uD83D\uDE00\uD83C\uDF89\u3042".repeat(20) + " quokkaish</p>"
            db.insertMergedArticle("a1", "f1", "Emoji", content)
            driver.registerPending("a1")
            val manager = smallBoundManager(driver, TINY_INLINE_BOUND)
            manager.createTable()

            runBlocking { manager.indexMissing() }

            assertFalse(driver.isPending("a1"))
            assertEquals(HtmlText.toSearchText(content), driver.searchTextOf("a1"))
            assertEquals(listOf("a1"), FtsSearch(driver).search("quokkaish", ArticleFilter.All).map { it.id })
        } finally {
            driver.close()
        }
    }

    /**
     * A batch holds at most the byte budget of bodies: three bodies each just over half the budget go
     * in three batches, and none is left pending — a batch cut short by the budget does not end the
     * pass. (With only the row-count limit, all three were read into one batch.)
     */
    @Test
    fun aBatchIsCutShortByTheByteBudgetAndThePassContinues() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            val contents = (1..3).map { i -> "<p>budgetling$i " + "x".repeat(580) + "</p>" }
            contents.forEachIndexed { i, content ->
                db.insertMergedArticle("a${i + 1}", "f1", "Title", content)
                driver.registerPending("a${i + 1}")
            }
            var batches = 0
            val manager = budgetManager(driver, maxBytes = 1000L, inlineBound = 1000L) { batches++ }
            manager.createTable()

            runBlocking { manager.indexMissing() }

            assertEquals(3, batches)
            assertEquals(0L, driver.countOf("SELECT COUNT(*) FROM ks_search_pending"))
            contents.forEachIndexed { i, content ->
                assertEquals(HtmlText.toSearchText(content), driver.searchTextOf("a${i + 1}"))
                assertTrue(driver.isIndexed("a${i + 1}"))
            }
        } finally {
            driver.close()
        }
    }

    /**
     * A body larger than the whole budget (but within the inline bound) is read alone, in a batch of
     * its own, and the small rows around it still share batches.
     */
    @Test
    fun aRowLargerThanTheBudgetIsProcessedInABatchOfItsOwn() {
        assertOversizedRowIsProcessedAlone(inlineBound = 4096L)
    }

    /** The same, when the oversized body also exceeds the inline bound and takes the chunked read. */
    @Test
    fun aRowLargerThanTheBudgetAndTheInlineBoundIsProcessedAloneInChunks() {
        assertOversizedRowIsProcessedAlone(inlineBound = SMALL_INLINE_BOUND)
    }

    private fun assertOversizedRowIsProcessedAlone(inlineBound: Long) {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            val small1 = "<p>smallish one</p>"
            val large = "<p>hugeling " + "\uD83D\uDE00 y".repeat(400) + "</p>"
            val small2 = "<p>smallish two</p>"
            db.insertMergedArticle("a1", "f1", "S1", small1)
            db.insertMergedArticle("a2", "f1", "L", large)
            db.insertMergedArticle("a3", "f1", "S2", small2)
            listOf("a1", "a2", "a3").forEach(driver::registerPending)
            // What is still pending as each batch is about to be written: each batch then removes
            // exactly the rows it held.
            val pendingBeforeEachBatch = mutableListOf<List<String>>()
            val manager = budgetManager(driver, maxBytes = 1000L, inlineBound = inlineBound) {
                pendingBeforeEachBatch += driver.pendingIds()
            }
            manager.createTable()

            runBlocking { manager.indexMissing() }

            // Batches: [a1] (cut short before a2), [a2] alone, [a3].
            assertEquals(listOf(listOf("a1", "a2", "a3"), listOf("a2", "a3"), listOf("a3")), pendingBeforeEachBatch)
            assertEquals(0L, driver.countOf("SELECT COUNT(*) FROM ks_search_pending"))
            assertEquals(HtmlText.toSearchText(small1), driver.searchTextOf("a1"))
            assertEquals(HtmlText.toSearchText(large), driver.searchTextOf("a2"))
            assertEquals(HtmlText.toSearchText(small2), driver.searchTextOf("a3"))
            assertEquals(listOf("a2"), FtsSearch(driver).search("hugeling", ArticleFilter.All).map { it.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun morePendingRowsThanOneBatchAreAllProcessedInOneCall() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            val ids = (1..450).map { "a$it" }
            ids.forEach { id ->
                db.insertMergedArticle(id, "f1", "Title $id", "<p>body batchling $id</p>")
                driver.registerPending(id)
            }
            val manager = ftsManager(driver)
            manager.createTable()

            runBlocking { manager.indexMissing() }

            assertEquals(0L, driver.countOf("SELECT COUNT(*) FROM ks_search_pending"))
            assertEquals(450L, driver.countOf("SELECT COUNT(*) FROM articles_fts_docsize"))
            assertEquals(450, FtsSearch(driver).search("batchling", ArticleFilter.All).size)
        } finally {
            driver.close()
        }
    }
}

/** An inline bound small enough for a test body to take the chunked path. */
private const val SMALL_INLINE_BOUND = 64L

/** An inline bound (and byte-chunk size) small enough to split a test body across several chunks. */
private const val TINY_INLINE_BOUND = 16L

private fun smallBoundManager(driver: SqlDriver, bound: Long = SMALL_INLINE_BOUND) = FtsManager(
    driver,
    beforePendingWrite = {},
    toSearchText = HtmlText::toSearchText,
    inlineBodyMaxBytes = bound,
)

private fun budgetManager(driver: SqlDriver, maxBytes: Long, inlineBound: Long, beforeWrite: suspend () -> Unit) = FtsManager(
    driver,
    beforePendingWrite = beforeWrite,
    toSearchText = HtmlText::toSearchText,
    inlineBodyMaxBytes = inlineBound,
    pendingBatchMaxBytes = maxBytes,
)

private fun SqlDriver.rowidOf(articleId: String): Long {
    var rowid = 0L
    executeQuery(null, "SELECT rowid FROM articles WHERE id = ?;", { cursor ->
        if (cursor.next().value) rowid = cursor.getLong(0)!!
        QueryResult.Unit
    }, 1) { bindString(0, articleId) }
    return rowid
}

/** Ids of the articles still pending, in rowid order. */
private fun SqlDriver.pendingIds(): List<String> {
    val ids = mutableListOf<String>()
    executeQuery(null, "SELECT a.id FROM ks_search_pending p JOIN articles a ON a.rowid = p.rowid ORDER BY p.rowid;", { cursor ->
        while (cursor.next().value) ids += cursor.getString(0)!!
        QueryResult.Unit
    }, 0)
    return ids
}

/** Reads a single-row COUNT(*) query straight off the driver. */
private fun SqlDriver.countOf(sql: String): Long {
    var count = 0L
    executeQuery(
        identifier = null,
        sql = sql,
        mapper = { cursor ->
            count = if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L
            QueryResult.Value(count)
        },
        parameters = 0,
    )
    return count
}
