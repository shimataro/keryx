package works.merc.keryx.app.data.local

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.runBlocking
import works.merc.keryx.app.core.ArticleBody
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.inMemoryDb
import works.merc.keryx.app.insert
import works.merc.keryx.app.insertFeed
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ArticleBodyHashesTest {

    private lateinit var driver: SqlDriver
    private lateinit var db: KeryxDatabase

    @BeforeTest
    fun setUp() {
        val (d, database) = inMemoryDb()
        driver = d
        db = database
        db.insertFeed("f1")
    }

    @AfterTest
    fun tearDown() = driver.close()

    /** An article as version 3 stored it: its body unnamed. */
    private fun insertUnhashed(id: String, content: String?, summary: String? = null) {
        db.articlesQueries.insert(
            id = id, feed_id = "f1", guid = id, url = "u", title = "T", summary = summary, content = content, author = null,
            published_at = null, thumbnail_url = null, is_read = 0, read_at = null, is_starred = 0, starred_at = null,
            cached_at = 0, search_text = "", updated_at = 7, created_at = 0,
        )
        driver.execute(null, "UPDATE articles SET body_kind = 0, body_hash = NULL, held_body_hash = NULL WHERE id = '$id'", 0)
    }

    private fun article(id: String) = db.articlesQueries.getById(id).executeAsOne()

    private fun assertNamed(id: String, kind: Long, hash: String?) =
        assertEquals(listOf(kind, hash, hash), article(id).let { listOf(it.body_kind, it.body_hash, it.held_body_hash) }, id)

    @Test
    fun everyBodyIsNamedAndNothingIsRecorded() = runBlocking {
        insertUnhashed("content", content = "<p>\u672c\u6587</p>")
        insertUnhashed("both", content = "c", summary = "s")
        insertUnhashed("summary", content = null, summary = "s")
        insertUnhashed("none", content = null)
        insertUnhashed("nul", content = "a\u0000b")
        db.sync_bookkeepingQueries.setCaptureEnabled(1)

        ArticleBodyHashes(driver).fillMissing()

        assertNamed("content", ArticleBody.KIND_CONTENT, ArticleBody.hashOf("<p>\u672c\u6587</p>", null))
        assertNamed("both", ArticleBody.KIND_CONTENT, ArticleBody.hashOf("c", null))
        assertNamed("summary", ArticleBody.KIND_SUMMARY, ArticleBody.hashOf(null, "s"))
        assertNamed("none", ArticleBody.KIND_NONE, null)
        assertNamed("nul", ArticleBody.KIND_CONTENT, ArticleBody.hashOf("a\u0000b", null))
        assertEquals(7L, article("content").body_updated_at, "naming a body is no change of it")
        assertEquals(emptyList(), db.sync_bookkeepingQueries.outboxAll().executeAsList())
    }

    @Test
    fun aBatchIsCutByBytesAndABodyLargerThanTheBudgetIsReadAlone() = runBlocking {
        val large = "\u65e5\u672c".repeat(40)
        listOf("a" to "x".repeat(15), "b" to "y".repeat(15), "c" to large, "d" to "z").forEach { (id, body) -> insertUnhashed(id, body) }
        var batches = 0

        ArticleBodyHashes(driver, beforeWrite = { batches++ }, batchMaxBytes = 20, inlineBodyMaxBytes = 16).fillMissing()

        assertEquals(4, batches)
        assertNamed("c", ArticleBody.KIND_CONTENT, ArticleBody.hashOf(large, null))
        for (id in listOf("a", "b", "d")) assertEquals(ArticleBody.hashOf(article(id).content, null), article(id).body_hash)
    }

    @Test
    fun aLargeBodyIsHashedInPiecesOfAnyLengthAndLeavesNothingBehind() = runBlocking {
        val lengths = listOf(17, 31, 32, 33, 100)
        lengths.forEach { insertUnhashed("c$it", content = "\u65e5\u0000".repeat(it).take(it), summary = "s") }
        insertUnhashed("s", content = null, summary = "s".repeat(40))
        db.sync_bookkeepingQueries.setCaptureEnabled(1)

        ArticleBodyHashes(driver, inlineBodyMaxBytes = 16).fillMissing()

        for (length in lengths) assertNamed("c$length", ArticleBody.KIND_CONTENT, ArticleBody.hashOf("\u65e5\u0000".repeat(length).take(length), null))
        assertNamed("s", ArticleBody.KIND_SUMMARY, ArticleBody.hashOf(null, "s".repeat(40)))
        assertEquals(emptyList(), db.sync_bookkeepingQueries.outboxAll().executeAsList())
        val left = driver.executeQuery(null, "SELECT (SELECT COUNT(*) FROM sqlite_temp_master) + (SELECT COUNT(*) FROM sync_merging)", { c ->
            c.next(); QueryResult.Value(c.getLong(0))
        }, 0).value
        assertEquals(0L, left)
    }

    @Test
    fun aLargeBodyReplacedBeforeItIsHashedKeepsItsOwnHash() = runBlocking {
        val new = "n".repeat(50)
        for (id in listOf("fetched", "merged", "gone")) insertUnhashed(id, content = "o".repeat(40))
        var first = true
        ArticleBodyHashes(driver, inlineBodyMaxBytes = 16, beforeWrite = {
            if (first) {
                first = false
                driver.execute(null, "UPDATE articles SET content = '$new', body_kind = 2, body_hash = 'fetched', held_body_hash = 'fetched' WHERE id = 'fetched'", 0)
                driver.execute(null, "UPDATE articles SET content = '$new' WHERE id = 'merged'", 0)
                driver.execute(null, "UPDATE articles SET content = NULL WHERE id = 'gone'", 0)
            }
        }).fillMissing()

        assertNamed("fetched", ArticleBody.KIND_CONTENT, "fetched")
        assertNamed("merged", ArticleBody.KIND_CONTENT, ArticleBody.hashOf(new, null))
        assertNull(article("gone").body_hash)
    }

    @Test
    fun aBodyReplacedBetweenTheReadAndTheWriteKeepsItsOwnHash() = runBlocking {
        insertUnhashed("fetched", content = "old")
        insertUnhashed("merged", content = "old")
        var first = true

        ArticleBodyHashes(driver, beforeWrite = {
            if (first) {
                first = false
                // A refresh stores the new body with its hash; a write without one leaves it to the next round.
                driver.execute(null, "UPDATE articles SET content = 'new', body_kind = 2, body_hash = 'fetched', held_body_hash = 'fetched' WHERE id = 'fetched'", 0)
                driver.execute(null, "UPDATE articles SET content = 'new' WHERE id = 'merged'", 0)
            }
        }).fillMissing()

        assertNamed("fetched", ArticleBody.KIND_CONTENT, "fetched")
        assertNamed("merged", ArticleBody.KIND_CONTENT, ArticleBody.hashOf("new", null))
    }

    @Test
    fun aTextFoundUnderAnotherBodysNameLeavesThatNameAlone() = runBlocking {
        insertUnhashed("a", content = "old")
        driver.execute(null, "UPDATE articles SET body_kind = 2, body_hash = 'newer' WHERE id = 'a'", 0)
        ArticleBodyHashes(driver).fillMissing()
        assertEquals("newer" to ArticleBody.hashOf("old", null), article("a").let { it.body_hash to it.held_body_hash })
    }

    @Test
    fun aRowWithoutABodyIsNotUnhashed() = runBlocking {
        insertUnhashed("none", content = null)
        ArticleBodyHashes(driver, beforeWrite = { error("nothing to write") }).fillMissing()
        assertNull(article("none").body_hash)
    }
}
