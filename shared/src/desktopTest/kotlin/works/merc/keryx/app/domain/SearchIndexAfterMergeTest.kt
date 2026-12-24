package works.merc.keryx.app.domain

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import works.merc.keryx.app.core.ArticleBody
import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.data.local.FtsManager
import works.merc.keryx.app.data.local.FtsSearch
import works.merc.keryx.app.domain.TransportFixtures.DEV_A
import works.merc.keryx.app.domain.TransportFixtures.DEV_B
import works.merc.keryx.app.domain.TransportFixtures.article
import works.merc.keryx.app.domain.TransportFixtures.deltaName
import works.merc.keryx.app.domain.TransportFixtures.exec
import works.merc.keryx.app.domain.TransportFixtures.feed
import works.merc.keryx.app.domain.TransportFixtures.localDb
import works.merc.keryx.app.domain.TransportFixtures.merge
import works.merc.keryx.app.domain.TransportFixtures.transportFile
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The search index after a merge brings in an article without its body — a light row (a read or star
 * change) that arrives before the file carrying the body, as an eventually consistent listing allows.
 * Such an article must not be indexed with `''`: `indexMissing()` never revisits an indexed row, so
 * its body would stay unsearchable once it arrived.
 */
class SearchIndexAfterMergeTest {

    private fun lightStar(feedId: String = "f1") = transportFile(
        deltaName(DEV_B, 1),
        feed(feedId),
        article("a1", feedId, title = "Quokka title", isStarred = 1, starredAt = 200),
    )

    private fun body(feedId: String = "f1") = transportFile(
        deltaName(DEV_A, 1),
        feed(feedId),
        article("a1", feedId, title = "Quokka title", content = "<p>Body pangolin</p>"),
    )

    private fun withLocal(block: (File, SqlDriver, FtsManager) -> Unit) {
        val local = localDb(feed("f1"))
        val driver = JdbcSqliteDriver("jdbc:sqlite:${local.absolutePath}")
        try {
            val fts = FtsManager(driver).also { it.createTable() }
            block(local, driver, fts)
        } finally {
            driver.close()
            local.delete()
        }
    }

    @Test
    fun anArticleMergedWithoutItsBodyIsIndexedWithTheBodyOnceItArrives() = withLocal { local, driver, fts ->
        merge(local, lightStar())
        runBlocking { fts.indexMissing() }

        assertTrue(driver.isAwaitingBody("a1"))
        assertFalse(driver.isIndexed("a1"), "an article still waiting for its body must not be indexed with ''")

        merge(local, body())
        runBlocking { fts.indexMissing() }

        assertEquals(listOf("a1"), FtsSearch(driver).search("pangolin", ArticleFilter.All).map { it.id })
        assertEquals(listOf("a1"), FtsSearch(driver).search("Quokka", ArticleFilter.All).map { it.id })
        assertFalse(driver.isAwaitingBody("a1"))
        driver.execute(null, "INSERT INTO articles_fts(articles_fts, rank) VALUES('integrity-check', 1);", 0)
    }

    /** One whose feed item genuinely has no body is indexed by its title at the daily rebuild. */
    @Test
    fun theDailyRebuildIndexesAnArticleStillWaitingForItsBody() = withLocal { local, driver, fts ->
        merge(local, lightStar())
        runBlocking { fts.indexMissing() }

        runBlocking { fts.rebuildIndex() }

        assertEquals(listOf("a1"), FtsSearch(driver).search("Quokka", ArticleFilter.All).map { it.id })
        assertFalse(driver.isAwaitingBody("a1"))
        driver.execute(null, "INSERT INTO articles_fts(articles_fts, rank) VALUES('integrity-check', 1);", 0)
    }

    /**
     * One the daily rebuild indexed while the body it names was not here is indexed with it once it is, also when its
     * title changed meanwhile: taking it out of the index needs the title that was indexed.
     */
    @Test
    fun aBodyArrivingAfterTheDailyRebuildIsIndexed() = withLocal { local, driver, fts ->
        merge(local, lightStar())
        val text = "<p>Body pangolin</p>"
        driver.execute(null, "UPDATE articles SET body_kind = 2, body_hash = '${ArticleBody.hashOf(text, null)}' WHERE id = 'a1';", 0)
        runBlocking { fts.rebuildIndex() }
        assertEquals(listOf("a1"), FtsSearch(driver).search("Quokka", ArticleFilter.All).map { it.id })
        driver.execute(null, "UPDATE articles SET title = 'Numbat title' WHERE id = 'a1';", 0)
        runBlocking { fts.indexMissing() }
        assertEquals(1, driver.countOf("SELECT COUNT(*) FROM ks_search_title_only"), "still no body")

        driver.execute(null, "INSERT INTO ks_search_pending (rowid) SELECT rowid FROM articles WHERE id = 'a1';", 0)
        driver.execute(null, "UPDATE articles SET content = '$text', held_body_hash = body_hash WHERE id = 'a1';", 0)
        runBlocking { fts.indexMissing() }

        assertEquals(listOf("a1"), FtsSearch(driver).search("pangolin", ArticleFilter.All).map { it.id })
        assertEquals(listOf("a1"), FtsSearch(driver).search("Numbat", ArticleFilter.All).map { it.id })
        assertEquals(emptyList(), FtsSearch(driver).search("Quokka", ArticleFilter.All).map { it.id })
        assertEquals(0, driver.countOf("SELECT COUNT(*) FROM ks_search_title_only"))
        driver.execute(null, "INSERT INTO articles_fts(articles_fts, rank) VALUES('integrity-check', 1);", 0)
    }

    /** This device's own refresh can supply the body too (with its `search_text`), not only a merge. */
    @Test
    fun aBodyFromThisDevicesOwnRefreshAlsoReleasesTheArticle() = withLocal { local, driver, fts ->
        merge(local, lightStar())
        runBlocking { fts.indexMissing() }

        driver.execute(null, "UPDATE articles SET content = '<p>Body wombat</p>', search_text = 'Body wombat' WHERE id = 'a1';", 0)
        runBlocking { fts.indexMissing() }

        assertEquals(listOf("a1"), FtsSearch(driver).search("wombat", ArticleFilter.All).map { it.id })
        assertFalse(driver.isAwaitingBody("a1"))
    }

    /** A light row for an article this device already holds changes nothing about its indexing. */
    @Test
    fun aLightRowForAnArticleAlreadyHeldIsNotMarked() = withLocal { local, driver, fts ->
        merge(local, body())
        runBlocking { fts.indexMissing() }
        assertTrue(driver.isIndexed("a1"))

        merge(local, lightStar())

        assertFalse(driver.isAwaitingBody("a1"))
        assertEquals(listOf("a1"), FtsSearch(driver).search("pangolin", ArticleFilter.All).map { it.id })
    }

    // ---- a feed / article identity merge ----

    private val url = "https://shared/feed"

    private fun localWith(vararg rows: String, indexFirst: Boolean, block: (File, SqlDriver, FtsManager) -> Unit) {
        val local = localDb(*rows)
        // The rows were written raw: give them the search_text a refresh would have.
        exec(local, "UPDATE articles SET search_text = COALESCE(replace(replace(content, '<p>', ''), '</p>', ''), '')")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${local.absolutePath}")
        try {
            val fts = FtsManager(driver).also { it.createTable() }
            if (indexFirst) runBlocking { fts.indexMissing() }
            block(local, driver, fts)
        } finally {
            driver.close()
            local.delete()
        }
    }

    private fun SqlDriver.hits(query: String) = FtsSearch(this).search(query, ArticleFilter.All).map { it.id }

    /**
     * Main holds feed fq and its articles, indexed; the file carries the same feed under the smaller id fp
     * with a colliding article (newer body) and a new one. After the merge each article is found once.
     */
    @Test
    fun afterACollisionMergeEachArticleIsFoundOnceAndTheDailyRebuildDropsTheOldBody() = localWith(
        feed("fq", url = url),
        article("aq1", "fq", guid = "g1", title = "Quokka title", content = "<p>Body pangolin</p>", bodyAt = 100),
        article("aq2", "fq", guid = "g2", title = "Wombat title", content = "<p>Body echidna</p>"),
        indexFirst = true,
    ) { local, driver, fts ->
        merge(
            local,
            transportFile(
                deltaName(DEV_A, 1), feed("fp", url = url),
                article("ap1", "fp", guid = "g1", title = "Quokka title", content = "<p>Body ocelot</p>", updatedAt = 300, bodyAt = 300),
                article("ap3", "fp", guid = "g3", title = "Platypus title", content = "<p>Body numbat</p>"),
            ),
        )
        runBlocking { fts.indexMissing() }

        assertEquals(listOf("ap1"), driver.hits("Quokka"))
        assertEquals(listOf("aq2"), driver.hits("echidna"))
        assertEquals(listOf("ap3"), driver.hits("numbat"))
        // The merged body is recomputed for the survivor; the rebuild indexes it and drops the old one.
        runBlocking { fts.rebuildIndex() }
        assertEquals(listOf("ap1"), driver.hits("ocelot"))
        assertEquals(emptyList(), driver.hits("pangolin"))
        assertEquals(listOf("ap1"), driver.hits("Quokka"))
        driver.execute(null, "INSERT INTO articles_fts(articles_fts, rank) VALUES('integrity-check', 1);", 0)
    }

    private val edgeOnly get() = transportFile(deltaName(DEV_A, 2), "INSERT INTO feed_edges (a, b) VALUES ('fp', 'fq')")

    private fun bothFeedsRows() = arrayOf(
        feed("fp", url = "https://one/feed", updatedAt = 100),
        feed("fq", url = "https://two/feed", updatedAt = 100),
        article("ap1", "fp", guid = "g1", title = "Quokka title", content = "<p>Body pangolin</p>", updatedAt = 300, bodyAt = 300),
        article("aq1", "fq", guid = "g1", title = "Quokka title", content = "<p>Body ocelot</p>", updatedAt = 100, bodyAt = 100),
    )

    /** Both feeds' copies of one article were indexed; the merge keeps one row, and a deleted rowid must not surface. */
    @Test
    fun afterTheEdgeFoldsTwoIndexedRowsIntoOneNoStaleHitSurfacesAndNewRowsDoNotReuseTheRowid() = localWith(
        *bothFeedsRows(), indexFirst = true,
    ) { local, driver, fts ->
        assertEquals(setOf("ap1", "aq1"), driver.hits("Quokka").toSet())
        merge(local, edgeOnly)
        runBlocking { fts.indexMissing() }

        assertEquals(listOf("ap1"), driver.hits("Quokka"), "the vanished row's index entry is never seen")
        exec(local, article("ax", "fp", guid = "g9", title = "Dingo title", content = "<p>Body dingo</p>"))
        exec(local, "UPDATE articles SET search_text = 'Body dingo' WHERE id = 'ax'")
        runBlocking { fts.indexMissing() }
        assertEquals(listOf("ax"), driver.hits("dingo"))
        assertEquals(listOf("ap1"), driver.hits("Quokka"))
        runBlocking { fts.rebuildIndex() }
        assertEquals(listOf("ap1"), driver.hits("pangolin"))
        assertEquals(emptyList(), driver.hits("ocelot"))
        driver.execute(null, "INSERT INTO articles_fts(articles_fts, rank) VALUES('integrity-check', 1);", 0)
    }

    /** Neither copy was indexed yet: indexMissing after the merge indexes the survivor (with the folded body), once. */
    @Test
    fun indexMissingAfterTheMergeIndexesTheSurvivorOfAFoldedKey() = localWith(*bothFeedsRows(), indexFirst = false) { local, driver, fts ->
        merge(local, edgeOnly)
        assertTrue("ap1" in TransportFixtures.searchPendingIds(local), "the survivor's folded body is registered")

        runBlocking { fts.indexMissing() }

        assertTrue(driver.isIndexed("ap1"))
        assertEquals(listOf("ap1"), driver.hits("Quokka"))
        assertEquals(listOf("ap1"), driver.hits("pangolin"))
        assertEquals(emptyList(), driver.hits("ocelot"))
        assertEquals(1L, driver.countOf("SELECT COUNT(*) FROM articles_fts_docsize"))
        driver.execute(null, "INSERT INTO articles_fts(articles_fts, rank) VALUES('integrity-check', 1);", 0)
    }
}

private fun SqlDriver.countOf(sql: String): Long =
    executeQuery(null, sql, { c -> QueryResult.Value(if (c.next().value) c.getLong(0)!! else 0L) }, 0).value

private fun SqlDriver.isAwaitingBody(articleId: String): Boolean =
    countOf("SELECT COUNT(*) FROM ks_search_awaiting_body WHERE id = '$articleId'") > 0

private fun SqlDriver.isIndexed(articleId: String): Boolean =
    countOf("SELECT COUNT(*) FROM articles_fts_docsize d JOIN articles a ON a.rowid = d.id WHERE a.id = '$articleId'") > 0
