package works.merc.keryx.app.data.local

import app.cash.sqldelight.db.SqlDriver
import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.core.SEARCH_FALLBACK_RESULT_LIMIT
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.ftsManagerIndexed
import works.merc.keryx.app.inMemoryDb
import works.merc.keryx.app.insertFeed
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import works.merc.keryx.app.core.parseSearchQuery

/** Inserts an article directly (bypassing the repository); `search_text` is [body] as given. */
private fun KeryxDatabase.insertArticle(
    id: String,
    feedId: String,
    title: String,
    body: String = "",
    publishedAt: Long? = null,
) {
    articlesQueries.insert(
        id = id, feed_id = feedId, guid = id, url = "https://article/$id", title = title,
        summary = null, content = body, author = null, published_at = publishedAt,
        thumbnail_url = null, is_read = 0, read_at = null, is_starred = 0L, starred_at = null,
        cached_at = 0L, search_text = body, updated_at = 0L, created_at = 0L,
    )
}

/**
 * The search syntax ([works.merc.keryx.app.core.parseSearchQuery]) run against a real SQLite: SQL narrows the
 * candidates, Kotlin decides them, and the two together must give exactly the syntax's matches, on the trigram path
 * and the `LIKE` path alike.
 */
class FtsSearchSyntaxTest {
    private fun withDb(block: (SqlDriver, KeryxDatabase) -> Unit) {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1")
            block(driver, db)
        } finally {
            driver.close()
        }
    }

    private fun SqlDriver.ids(query: String, scope: ArticleFilter = ArticleFilter.All): List<String> =
        FtsSearch(this).search(query, scope).map { it.id }

    @Test
    fun titlePrefixSearchesTheTitleOnly() = withDb { driver, db ->
        db.insertArticle("a1", "f1", "AI and Kotlin news", "plain body")
        db.insertArticle("a2", "f1", "Other news", "AI and Kotlin in the body")
        ftsManagerIndexed(driver)

        assertEquals(listOf("a1"), driver.ids("title:AI"))
        assertEquals(listOf("a1"), driver.ids("title:Kotlin"))
        assertEquals(listOf("a1", "a2").sorted(), driver.ids("Kotlin").sorted())
    }

    @Test
    fun excludedTermDropsTheArticlesContainingIt() = withDb { driver, db ->
        db.insertArticle("a1", "f1", "Kotlin release", "広告 included")
        db.insertArticle("a2", "f1", "Kotlin news", "clean body")
        db.insertArticle("a3", "f1", "Kotlin 広告 in title", "clean body")
        ftsManagerIndexed(driver)

        assertEquals(listOf("a2"), driver.ids("Kotlin -広告"))
        // -title: excludes on the title only, so the body's 広告 stays.
        assertEquals(listOf("a1", "a2"), driver.ids("Kotlin -title:広告").sorted())
        // Excluded phrase of 3+ characters.
        assertEquals(listOf("a1"), driver.ids("Kotlin -\"clean body\""))
    }

    @Test
    fun excludedTermIsJudgedOnTheLiveTextNotAStaleIndex() = withDb { driver, db ->
        db.insertArticle("a1", "f1", "Kotlin release", "広告 included")
        ftsManagerIndexed(driver)
        // The body changes after indexing; the index still holds the old text until the daily rebuild.
        driver.execute(null, "UPDATE articles SET search_text = 'clean body' WHERE id = 'a1'", 0)

        assertEquals(listOf("a1"), driver.ids("Kotlin -広告"))
    }

    @Test
    fun queryWithNoPositiveTermFindsNothing() = withDb { driver, db ->
        db.insertArticle("a1", "f1", "Kotlin release")
        ftsManagerIndexed(driver)

        assertEquals(emptyList(), driver.ids("-広告"))
        assertEquals(emptyList(), driver.ids("-Swift"))
    }

    @Test
    fun orGroupMatchesEitherTerm() = withDb { driver, db ->
        db.insertArticle("a1", "f1", "Kotlin news")
        db.insertArticle("a2", "f1", "Swift news")
        db.insertArticle("a3", "f1", "Rust news")
        db.insertArticle("a4", "f1", "Kotlin release")
        ftsManagerIndexed(driver)

        assertEquals(listOf("a1", "a2", "a4"), driver.ids("Kotlin OR Swift").sorted())
        assertEquals(listOf("a1", "a2"), driver.ids("news Kotlin OR Swift").sorted())
        // Lower-case "or" is a word that must occur, which none of them has.
        assertEquals(emptyList(), driver.ids("Kotlin or Swift"))
    }

    @Test
    fun phraseMatchesItsWordsInOrder() = withDb { driver, db ->
        db.insertArticle("a1", "f1", "A large language model")
        db.insertArticle("a2", "f1", "The language is large")
        ftsManagerIndexed(driver)

        assertEquals(listOf("a1"), driver.ids("\"large language\""))
        assertEquals(listOf("a1", "a2"), driver.ids("large language").sorted())
    }

    @Test
    fun asciiAlphanumericTermMatchesWholeWordsOnly() = withDb { driver, db ->
        db.insertArticle("a1", "f1", "MAIL server")
        db.insertArticle("a2", "f1", "AI server")
        db.insertArticle("a3", "f1", "生成AIの規制")
        db.insertArticle("a4", "f1", "Kotlin MAIL")
        db.insertArticle("a5", "f1", "Kotlin AI")
        ftsManagerIndexed(driver)

        assertEquals(listOf("a2", "a3", "a5"), driver.ids("AI").sorted())
        // Mixed 2- and 3-character terms: the 2-character one is still word-bounded.
        assertEquals(listOf("a5"), driver.ids("Kotlin AI"))
        // A 3+-character word-bounded term too.
        assertEquals(emptyList(), driver.ids("serve"))
    }

    @Test
    fun excludedWordBoundedTermDoesNotExcludeAWordContainingIt() = withDb { driver, db ->
        db.insertArticle("a1", "f1", "MAIL server")
        db.insertArticle("a2", "f1", "AI server")
        ftsManagerIndexed(driver)

        assertEquals(listOf("a1"), driver.ids("server -AI"))
        assertEquals(listOf("a1"), driver.ids("title:server -title:AI"))
    }

    @Test
    fun fullwidthAndHalfwidthMatchEachOther() = withDb { driver, db ->
        db.insertArticle("a1", "f1", "ＡＩ news")
        db.insertArticle("a2", "f1", "AI news")
        db.insertArticle("a3", "f1", "ａｉ news")
        db.insertArticle("a4", "f1", "ＡＰＩ design")
        db.insertArticle("a5", "f1", "api design")
        db.insertArticle("a6", "f1", "ＭＡＩＬ box")
        // Mixed-case full-width text of 3+ characters: the trigram index folds its case itself.
        db.insertArticle("a7", "f1", "Ａｐｉ guide")
        ftsManagerIndexed(driver)

        assertEquals(listOf("a1", "a2", "a3"), driver.ids("AI").sorted())
        assertEquals(listOf("a1", "a2", "a3"), driver.ids("ＡＩ").sorted())
        assertEquals(listOf("a1", "a2", "a3"), driver.ids("ai").sorted())
        assertEquals(listOf("a4", "a5", "a7"), driver.ids("API").sorted())
        assertEquals(listOf("a4", "a5", "a7"), driver.ids("ａｐｉ").sorted())
        assertEquals(listOf("a4", "a5", "a7"), driver.ids("title:Api").sorted())
        assertEquals(emptyList(), driver.ids("ＡＩ box"))
    }

    @Test
    fun matchingIgnoresCase() = withDb { driver, db ->
        db.insertArticle("a1", "f1", "KOTLIN Weekly", "")
        db.insertArticle("a2", "f1", "Other", "kotlin in the body")
        ftsManagerIndexed(driver)

        assertEquals(listOf("a1", "a2"), driver.ids("Kotlin").sorted())
        assertEquals(listOf("a1"), driver.ids("title:kotlin"))
    }

    @Test
    fun highlightsPositiveTermsOnly() = withDb { driver, db ->
        db.insertArticle("a1", "f1", "Kotlin and Swift and MAIL ai")
        ftsManagerIndexed(driver)

        val s = FtsSearch.MARK_START
        val e = FtsSearch.MARK_END
        val hit = FtsSearch(driver).search("Kotlin AI OR Rust -Java", ArticleFilter.All).single()
        assertEquals("${s}Kotlin$e and Swift and MAIL ${s}ai$e", hit.titleMarked)
    }

    @Test
    fun syntaxCombinesWithTheScope() = withDb { driver, db ->
        db.insertFeed("f2")
        db.insertArticle("a1", "f1", "Kotlin news")
        db.insertArticle("a2", "f1", "Kotlin 広告")
        db.insertArticle("a3", "f2", "Kotlin news")
        db.insertArticle("a4", "f1", "AI news")
        db.insertArticle("a5", "f2", "AI news")
        ftsManagerIndexed(driver)

        assertEquals(listOf("a1"), driver.ids("title:Kotlin -広告", ArticleFilter.Feed("f1")))
        assertEquals(listOf("a1", "a4"), driver.ids("Kotlin OR AI -広告", ArticleFilter.Feed("f1")).sorted())
        assertEquals(listOf("a4"), driver.ids("AI news", ArticleFilter.Feed("f1")))
    }

    @Test
    fun shortTermCapIsAppliedAfterTheExactCheck() = withDb { driver, db ->
        // The newest articles only contain "ai" inside "MAIL": SQL's LIKE finds them, Kotlin drops them. Were the
        // cap applied to SQL's candidates, they would fill it and leave the real matches out.
        val total = SEARCH_FALLBACK_RESULT_LIMIT + 5
        for (i in 1..total) db.insertArticle("ai$i", "f1", "AI article $i", publishedAt = i.toLong())
        for (i in 1..SEARCH_FALLBACK_RESULT_LIMIT) db.insertArticle("mail$i", "f1", "MAIL $i", publishedAt = 1_000L + i)
        ftsManagerIndexed(driver)

        val ids = driver.ids("AI")
        assertEquals((total downTo 6).map { "ai$it" }, ids)
    }

    @Test
    fun andTermsForTheIndexKeepRankOrderOtherwiseNewestFirst() = withDb { driver, db ->
        db.insertArticle("old", "f1", "Kotlin Kotlin Kotlin", "Kotlin", publishedAt = 100L)
        db.insertArticle(
            "new", "f1", "Something about Kotlin", "filler text ".repeat(50) + "Swift", publishedAt = 200L,
        )
        ftsManagerIndexed(driver)

        // A plain AND term ranks: the article saying "Kotlin" four times in a short text comes first.
        assertEquals(listOf("old", "new"), driver.ids("Kotlin"))
        // Only an OR group: no term to rank by, so newest first.
        assertEquals(listOf("new", "old"), driver.ids("Kotlin OR Swift"))
        // Only a 2-character term: newest first too.
        db.insertArticle("x", "f1", "AI", publishedAt = 150L)
        db.insertArticle("y", "f1", "AI later", publishedAt = 250L)
        assertEquals(listOf("y", "x"), driver.ids("AI"))
    }

    @Test
    fun fts5SyntaxInTheQueryIsSearchedLiterally() = withDb { driver, db ->
        db.insertArticle("a1", "f1", "NEAR(foo bar) and title:x* stuff")
        ftsManagerIndexed(driver)

        // None of these may reach FTS5 as syntax (no MATCH error); each is a literal term.
        assertEquals(listOf("a1"), driver.ids("NEAR(foo"))
        assertEquals(listOf("a1"), driver.ids("title:title:x*"))
        assertEquals(emptyList(), driver.ids("foo* AND"))
        assertEquals(emptyList(), driver.ids("\"unclosed phrase -"))
    }

    @Test
    fun aQueryTooLargeForTheBoundParameterBudgetStillMatchesExactly() = withDb { driver, db ->
        db.insertArticle("a1", "f1", "zz top")
        db.insertArticle("a2", "f1", "nothing here")
        ftsManagerIndexed(driver)

        // 26 * 26 two-letter ASCII words in one OR group: far more bound values than the SQL takes, so the group is
        // left to the Kotlin check alone.
        val letters = 'a'..'z'
        val group = letters.flatMap { x -> letters.map { y -> "$x$y" } }.joinToString(" OR ")
        assertEquals(listOf("a1"), driver.ids(group))
        // Many AND terms long enough for the index: more than the ranking MATCH takes.
        val words = (1..100).map { "w${it.toString().padStart(3, '0')}" }
        db.insertArticle("a3", "f1", words.joinToString(" "))
        ftsManagerIndexed(driver)
        assertEquals(listOf("a3"), driver.ids(words.joinToString(" ")))
    }

    @Test
    fun wordBoundedTermIsFoundAtEveryPositionAndNotInsideWords() = withDb { driver, db ->
        db.insertArticle("whole", "f1", "AI")
        db.insertArticle("start", "f1", "AI news today")
        db.insertArticle("end", "f1", "Today news AI")
        db.insertArticle("middle", "f1", "Today AI news")
        db.insertArticle("punct", "f1", "Rules (AI), again")
        db.insertArticle("body", "f1", "Other", "nothing but ai.")
        db.insertArticle("fullwidth", "f1", "Today ＡＩ news")
        db.insertArticle("fullwidthAround", "f1", "生成ＡＩの規制")
        db.insertArticle("inside1", "f1", "He said so")
        db.insertArticle("inside2", "f1", "An email", "plain body")
        db.insertArticle("inside3", "f1", "MAIL box")
        ftsManagerIndexed(driver)

        assertEquals(
            listOf("body", "end", "fullwidth", "fullwidthAround", "middle", "punct", "start", "whole"),
            driver.ids("AI").sorted(),
        )
    }

    @Test
    fun wordBoundedPhraseMatchesWholeWords() = withDb { driver, db ->
        db.insertArticle("a1", "f1", "About open source today")
        db.insertArticle("a2", "f1", "An open sourced thing")
        db.insertArticle("a3", "f1", "Reopen source")
        db.insertArticle("a4", "f1", "Other", "we love open source.")
        ftsManagerIndexed(driver)

        assertEquals(listOf("a1", "a4"), driver.ids("\"open source\"").sorted())
    }

    @Test
    fun titleOnlyQueryNeverNeedsTheBodyColumn() = withDb { driver, db ->
        db.insertArticle("a1", "f1", "Kotlin news", "ignored body")
        db.insertArticle("a2", "f1", "Swift news", "Kotlin in the body")
        ftsManagerIndexed(driver)

        val onlyTitle = parseSearchQuery("title:Kotlin -title:Swift")
        assertFalse(searchSql(onlyTitle, articleScopeSql(ArticleFilter.All)).sql.contains("a.search_text\nFROM"))
        assertTrue(searchSql(parseSearchQuery("title:Kotlin Swift"), articleScopeSql(ArticleFilter.All)).sql.contains("a.search_text\nFROM"))
        assertEquals(listOf("a1"), driver.ids("title:Kotlin -title:Swift"))
        assertEquals(listOf("a1"), driver.ids("title:Kotlin news"))
        assertEquals(listOf("a1", "a2"), driver.ids("title:news Kotlin").sorted())
    }
}
