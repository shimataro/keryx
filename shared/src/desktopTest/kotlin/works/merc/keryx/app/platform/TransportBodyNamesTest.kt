package works.merc.keryx.app.platform

import works.merc.keryx.app.core.ArticleBody
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.domain.ArticleBodyPiecesSql
import works.merc.keryx.app.domain.MergeSql
import works.merc.keryx.app.domain.PreDeltaFiles
import works.merc.keryx.app.domain.SyncFiles
import works.merc.keryx.app.domain.TransportFixtures
import works.merc.keryx.app.domain.TransportFixtures.DEV_A
import works.merc.keryx.app.domain.TransportFixtures.DOWN_TO_VERSION_THREE
import works.merc.keryx.app.domain.TransportFixtures.article
import works.merc.keryx.app.domain.TransportFixtures.connect
import works.merc.keryx.app.domain.TransportFixtures.deltaName
import works.merc.keryx.app.domain.TransportFixtures.feed
import works.merc.keryx.app.domain.TransportFixtures.rows
import works.merc.keryx.app.domain.TransportFixtures.transportFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class TransportBodyNamesTest {

    private val name = deltaName(DEV_A, 1)

    @Test
    fun aVersionThreeFileIsNamedWhenItIsBroughtUpToDate() {
        val file = transportFile(
            name, feed("f1"),
            article("content", "f1", content = "本文", summary = "s"), article("summary", "f1", summary = "s"), article("none", "f1"),
            *DOWN_TO_VERSION_THREE,
        )
        assertEquals(TransportValidation.Valid, TransportFiles.validate(file.absolutePath, ValidationTarget.Transport(name)))
        assertEquals(
            listOf("content|2|${ArticleBody.hashOf("本文", null)}", "none|0|null", "summary|1|${ArticleBody.hashOf(null, "s")}"),
            rows(file, "SELECT id, body_kind, body_hash FROM articles ORDER BY id"),
        )
    }

    @Test
    fun bodiesAreHashedByteForByteWhateverPiecesTheyAreReadIn() {
        val bodies = listOf("", "a", "a\u0000b", "日本語".repeat(9), "x".repeat(16), "y".repeat(17), "z".repeat(64), "end")
        val file = transportFile(name, feed("f1"))
        connect(file).use { c ->
            c.prepareStatement(
                "INSERT INTO articles (id, feed_id, guid, url, title, content, is_read, is_starred, cached_at, updated_at, created_at) " +
                    "VALUES (?, 'f1', ?, 'u', 'T', ?, 0, 0, 1, 1, 1)",
            ).use { st ->
                bodies.forEachIndexed { i, body ->
                    st.setString(1, "a$i"); st.setString(2, "g$i"); st.setString(3, body); st.execute()
                }
            }
        }
        TransportConnections.open(file.absolutePath, TransportOpenMode.READ_WRITE).use {
            TransportBodyNames.nameMissing(it, pageSize = 3, chunkBytes = 16)
        }
        assertEquals(bodies.map { ArticleBody.hashOf(it, null) }, rows(file, "SELECT body_hash FROM articles ORDER BY id"))
    }

    /** A `substr` on the article's own column reads the whole body for every piece, which takes time quadratic in its size. */
    @Test
    fun aLargeBodyIsReadOnceToCutIt() {
        val file = transportFile(name, feed("f1"), article("a1", "f1", content = "x".repeat(40)))
        val insert = connect(file).use { c ->
            c.createStatement().use { st ->
                val cut = ArticleBodyPiecesSql.cut(rowid = 1, bytes = 40, pieceBytes = 16)
                cut.dropLast(1).forEach(st::execute)
                st.executeQuery("EXPLAIN QUERY PLAN " + cut.last()).use { rs -> buildList { while (rs.next()) add(rs.getString("detail")) } }
            }
        }
        // The article is the outer loop, run once into registers; only the starts and those registers are read per piece.
        assertEquals("CO-ROUTINE b", insert.first(), "$insert")
        assertEquals(listOf(1), insert.indices.filter { "articles" in insert[it] }, "$insert")
        assertEquals(listOf("SCAN b", "SCAN s"), insert.takeLast(2), "$insert")
    }

    @Test
    fun theBodiesOfAPreDeltaDatabaseAreNamedBeforeItIsMerged() {
        val cloud = SyncFiles.gunzip(PreDeltaFiles.database(PreDeltaFiles.feed("lf1"), PreDeltaFiles.article("la1", "lf1", body = "legacy")))
        try {
            val local = TransportFixtures.localDb()
            DatabaseMerger.merge(local.absolutePath, cloud.absolutePath, KeryxDatabase.Schema.version, MergeSql.all)
            val hash = ArticleBody.hashOf("<p>legacy</p>", null)
            assertEquals(listOf("<p>legacy</p>|2|$hash|$hash"), rows(local, "SELECT content, body_kind, body_hash, held_body_hash FROM articles"))
        } finally {
            cloud.delete()
        }
    }

    @Test
    fun aRowWhoseTextContradictsItsNameIsCorrupt() {
        val hash = ArticleBody.hashOf("c", null)
        for (broken in listOf(
            "body_kind = 0, body_hash = NULL", "body_hash = NULL", "body_kind = 1", "body_kind = 3", "content = NULL, summary = 's'",
            "content = NULL, body_kind = 0",
        )) {
            val file = transportFile(name, feed("f1"), article("a1", "f1", content = "c"))
            connect(file).use { c -> c.createStatement().use { it.execute("UPDATE articles SET $broken") } }
            assertIs<TransportValidation.Corrupt>(TransportFiles.validate(file.absolutePath, ValidationTarget.Transport(name)), broken)
        }
        val light = transportFile(name, feed("f1"), article("a1", "f1", namesContent = "c"))
        assertEquals(TransportValidation.Valid, TransportFiles.validate(light.absolutePath, ValidationTarget.Transport(name)))
        assertEquals(listOf(hash), rows(light, "SELECT body_hash FROM articles"))
    }
}
