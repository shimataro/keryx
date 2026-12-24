package works.merc.keryx.app.domain

import works.merc.keryx.app.core.ArticleBody
import works.merc.keryx.app.domain.TransportFixtures.DEV_A
import works.merc.keryx.app.domain.TransportFixtures.article
import works.merc.keryx.app.domain.TransportFixtures.deltaName
import works.merc.keryx.app.domain.TransportFixtures.feed
import works.merc.keryx.app.domain.TransportFixtures.localDb
import works.merc.keryx.app.domain.TransportFixtures.merge
import works.merc.keryx.app.domain.TransportFixtures.rows
import works.merc.keryx.app.domain.TransportFixtures.transportFile
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A merge never leaves a body under the name (`body_hash`) of the one it replaced. */
class ArticleBodyNameMergeTest {

    private val url = "https://feed/shared"

    private fun named(id: String, content: String) =
        "UPDATE articles SET body_kind = 2, body_hash = '${ArticleBody.hashOf(content, null)}' WHERE id = '$id'"

    /** The only article is [id] holding [content], unnamed or under its own name. */
    private fun assertNotMisnamed(local: File, id: String, content: String) {
        val own = "$id|$content|2|${ArticleBody.hashOf(content, null)}"
        val row = rows(local, "SELECT id, content, body_kind, body_hash FROM articles").single()
        assertTrue(row == own || row == "$id|$content|2|null", row)
    }

    @Test
    fun aBodyTheMergeReplacesLosesTheOldName() {
        val local = localDb(feed("f1"), article("a1", "f1", content = "old"), named("a1", "old"))
        merge(local, transportFile(deltaName(DEV_A, 1), feed("f1"), article("a1", "f1", updatedAt = 500, content = "new")))
        assertNotMisnamed(local, "a1", "new")
    }

    @Test
    fun aBodyThatReplacesASummaryHasTheContentsKind() {
        val local = localDb(
            feed("f1"), article("a1", "f1", summary = "s"),
            "UPDATE articles SET body_kind = 1, body_hash = '${ArticleBody.hashOf(null, "s")}'",
        )
        merge(local, transportFile(deltaName(DEV_A, 1), feed("f1"), article("a1", "f1", content = "new")))
        assertNotMisnamed(local, "a1", "new")
    }

    @Test
    fun aMergeThatKeepsTheBodyKeepsItsName() {
        val local = localDb(feed("f1"), article("a1", "f1", content = "old"), named("a1", "old"))
        merge(local, transportFile(deltaName(DEV_A, 1), feed("f1"), article("a1", "f1", updatedAt = 500, bodyAt = 100, isRead = 1, readAt = 500)))
        assertEquals(listOf("1|old|2|${ArticleBody.hashOf("old", null)}"), rows(local, "SELECT is_read, content, body_kind, body_hash FROM articles"))
    }

    @Test
    fun twoLocalArticlesFoldedIntoOneKeepNoForeignName() {
        val local = localDb(
            // The row stored last survives the fold, here the one with the older body.
            feed("fq", url = "https://feed/other"), article("aq1", "fq", guid = "g1", updatedAt = 500, content = "new"), named("aq1", "new"),
            feed("fp", url = url), article("ap1", "fp", guid = "g1", content = "old"), named("ap1", "old"),
        )
        merge(local, transportFile(deltaName(DEV_A, 1), "INSERT INTO feed_edges (a, b) VALUES ('fp', 'fq')"))
        assertNotMisnamed(local, "ap1", "new")
    }
}
