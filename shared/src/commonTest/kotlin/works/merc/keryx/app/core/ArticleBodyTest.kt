package works.merc.keryx.app.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class ArticleBodyTest {

    @Test
    fun theKindIsContentThenSummaryThenNone() {
        assertEquals(ArticleBody.KIND_CONTENT, ArticleBody.kindOf(content = "c", summary = "s"))
        assertEquals(ArticleBody.KIND_SUMMARY, ArticleBody.kindOf(content = null, summary = "s"))
        assertEquals(ArticleBody.KIND_NONE, ArticleBody.kindOf(content = null, summary = null))
    }

    /** Pinned: every device and every build must name one body alike, or bodies would never be found again. */
    @Test
    fun theHashIsTheSha256OfTheKindDigitAndTheUtf8Text() {
        // printf '2<p>\u672c\u6587</p>' | shasum -a 256 | cut -c1-32
        assertEquals("ea47eaeafc8a37fb90f0fe0048767380", ArticleBody.hashOf(content = "<p>\u672c\u6587</p>", summary = null))
        assertEquals("4d9c06e7699924a5203945da555ef430", ArticleBody.hashOf(content = null, summary = "<p>\u672c\u6587</p>"))
    }

    @Test
    fun aSummaryBesideContentDoesNotChangeTheHashAndNoBodyHasNone() {
        assertEquals(ArticleBody.hashOf("c", null), ArticleBody.hashOf("c", "s"))
        assertNotEquals(ArticleBody.hashOf("same", null), ArticleBody.hashOf(null, "same"))
        assertNull(ArticleBody.hashOf(null, null))
    }

    @Test
    fun aBodyReadInPiecesHasTheHashOfTheWhole() {
        val body = ByteArray(1_000) { (it * 7).toByte() }
        for (kind in listOf(ArticleBody.KIND_SUMMARY, ArticleBody.KIND_CONTENT)) {
            for (size in listOf(1, 63, 64, 65, 999, 1_000, 2_000)) {
                val pieces = body.toList().chunked(size) { it.toByteArray() }
                val hash = ArticleBody.hashOfPieces(kind) { update -> pieces.forEach { update(it); update(ByteArray(0)) } }
                assertEquals(ArticleBody.hashOf(kind, body), hash, "$size")
            }
            assertEquals(ArticleBody.hashOf(kind, ByteArray(0)), ArticleBody.hashOfPieces(kind) {})
        }
        // Computed once, outside this code: a name must never change.
        assertEquals("c7a177dc59c50ec0fd32b6c229b1512d", ArticleBody.hashOf("body", null))
    }

    @Test
    fun anUnpairedSurrogateIsReplacedAndValidTextIsLeftAlone() {
        val valid = "emoji \uD83D\uDE00 and \u672c\u6587"
        assertSame(valid, ArticleBody.wellFormed(valid))
        assertEquals("a\uFFFDb", ArticleBody.wellFormed("a\uD83Db"))
        assertEquals("a\uFFFD", ArticleBody.wellFormed("a\uD83D"))
        assertEquals("a\uFFFDb", ArticleBody.wellFormed("a\u0000b"))
        assertEquals("\uFFFD\uD83D\uDE00", ArticleBody.wellFormed("\uDE00\uD83D\uDE00"))
    }
}
