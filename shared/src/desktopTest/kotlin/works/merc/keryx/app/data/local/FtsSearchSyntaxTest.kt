package works.merc.keryx.app.data.local

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.runBlocking
import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.core.HtmlText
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
 * Inserts an article the way this build stores it: `search_text` is [body] folded for search
 * ([HtmlText.toSearchText]), where [insertArticle] stores it as given, like an earlier build did.
 */
private fun KeryxDatabase.insertFoldedArticle(id: String, feedId: String, title: String, body: String) {
    articlesQueries.insert(
        id = id, feed_id = feedId, guid = id, url = "https://article/$id", title = title,
        summary = null, content = body, author = null, published_at = null,
        thumbnail_url = null, is_read = 0, read_at = null, is_starred = 0L, starred_at = null,
        cached_at = 0L, search_text = HtmlText.toSearchText(body), updated_at = 0L, created_at = 0L,
    )
}

/** The ids SQL alone returns for [query] over every feed — the candidates Kotlin then decides — sorted. */
private fun SqlDriver.candidates(query: String): List<String> {
    val sql = searchSql(parseSearchQuery(query), articleScopeSql(ArticleFilter.All))
    val ids = mutableListOf<String>()
    executeQuery(null, sql.sql, { cursor ->
        while (cursor.next().value) ids += cursor.getString(0)!!
        QueryResult.Unit
    }, sql.args.size) { sql.args.forEachIndexed { index, arg -> bindString(index, arg) } }
    return ids.sorted()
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
    fun positiveTermIsJudgedOnTheLiveTextNotAStaleIndex() = withDb { driver, db ->
        db.insertArticle("a1", "f1", "Kotlin release", "pangolin shared text")
        val manager = ftsManagerIndexed(driver)
        // The body changes after indexing; the index still holds the old text until the daily rebuild.
        driver.execute(null, "UPDATE articles SET search_text = 'narwhal shared text' WHERE id = 'a1'", 0)

        // Only in the old text: the stale index has it, but the live text does not.
        assertEquals(emptyList(), driver.ids("pangolin"))
        // In both texts: still found.
        assertEquals(listOf("a1"), driver.ids("shared"))
        // Only in the new text: not in the index until the rebuild.
        assertEquals(emptyList(), driver.ids("narwhal"))

        runBlocking { manager.rebuildIndex() }

        assertEquals(listOf("a1"), driver.ids("narwhal"))
        assertEquals(emptyList(), driver.ids("pangolin"))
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
    fun greekFinalSigmaFoldsWithSigma() = withDb { driver, db ->
        db.insertArticle("a1", "f1", "ΚΟΣΜΟΣ today", "")
        db.insertFoldedArticle("a2", "f1", "Other", "<p>ΚΟΣΜΟΣ in the body</p>")
        ftsManagerIndexed(driver)

        assertEquals(listOf("a1", "a2"), driver.ids("κοσμος").sorted())
        assertEquals(listOf("a1", "a2"), driver.ids("ΚΟΣΜΟΣ").sorted())
    }

    /**
     * A row an earlier build stored unfolded with a non-ASCII capital only (`Éx`) is not recognized as unfolded, so a
     * 2-character term must find it through its `LIKE` forms whatever case it is typed in.
     */
    @Test
    fun aShortTermFindsAnUnrecognizedUnfoldedBodyInAnyCase() = withDb { driver, db ->
        db.insertArticle("a1", "f1", "Other", "Éx")
        ftsManagerIndexed(driver)

        assertEquals(listOf("a1"), driver.ids("éx"))
        assertEquals(listOf("a1"), driver.ids("Éx"))
        assertEquals(listOf("a1"), driver.ids("ÉX"))
    }

    /**
     * A row an earlier build stored unfolded whose only unfolded character folds into a letter the term's case forms
     * never ask for — the Kelvin sign (into `k`), `ſ` (into `s`), the final sigma `ς` (into `σ`) — and that holds no
     * ASCII capital is recognized as unfolded, so a 2-character term finds it before the daily rebuild folds it.
     */
    @Test
    fun aShortTermFindsAnUnfoldedBodyWhoseLetterTheCaseFormsCannotReach() = withDb { driver, db ->
        db.insertArticle("kelvin", "f1", "見出し", "Ka")
        db.insertArticle("longs", "f1", "見出し", "x ſa y")
        db.insertArticle("sigma", "f1", "見出し", "x ςς y")
        ftsManagerIndexed(driver)

        assertEquals(listOf("kelvin"), driver.ids("ka"))
        assertEquals(listOf("kelvin"), driver.ids("KA"))
        assertEquals(listOf("longs"), driver.ids("sa"))
        assertEquals(listOf("sigma"), driver.ids("σσ"))
        assertEquals(listOf("sigma"), driver.ids("ΣΣ"))
    }

    @Test
    fun aTwoCharacterTermOutsideTheBmpIsFound() = withDb { driver, db ->
        db.insertFoldedArticle("a1", "f1", "Other", "<p>x😀😀y</p>")
        db.insertArticle("a2", "f1", "😀😀😀 party", "")
        ftsManagerIndexed(driver)

        assertEquals(listOf("a1", "a2"), driver.ids("😀😀").sorted())
        assertEquals(listOf("a2"), driver.ids("😀😀😀"))
    }

    /**
     * A title holding a letter Kotlin folds into ASCII but SQLite's `lower()` leaves (`İ`, `ſ`) stays a candidate of a
     * word-bounded term, while a Japanese title without one is still narrowed away.
     */
    @Test
    fun aTitleWithALetterThatFoldsIntoAsciiIsNotNarrowedAway() = withDb { driver, db ->
        db.insertArticle("a1", "f1", "İT news")
        db.insertArticle("a2", "f1", "ſtar news")
        db.insertArticle("a3", "f1", "日本語のタイトル")
        ftsManagerIndexed(driver)

        assertEquals(listOf("a1"), driver.ids("IT"))
        assertEquals(listOf("a1"), driver.ids("it"))
        assertEquals(listOf("a2"), driver.ids("star"))
        // a2's `ſ` keeps it a candidate too (Kotlin rejects it); the Japanese title is not one.
        assertEquals(listOf("a1", "a2"), driver.candidates("IT"))
    }

    /** A body stored folded (`İ` → `i`) is found through the index by the term as typed, which the tokenizer does not fold so. */
    @Test
    fun aBodyFoldedDifferentlyFromTheTokenizerIsFoundThroughTheIndex() = withDb { driver, db ->
        db.insertFoldedArticle("a1", "f1", "Other", "<p>İstanbul travel notes</p>")
        ftsManagerIndexed(driver)

        assertEquals(listOf("a1"), driver.ids("İstanbul"))
        assertEquals(listOf("a1"), driver.ids("istanbul"))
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
        // The newest articles only contain "ai" inside a full-width "ＭＡＩＬ": the title fallback for full-width letters
        // makes them SQL candidates, and Kotlin drops them (`ai` inside `mail` is no whole word). Were the cap applied
        // to SQL's candidates, they would fill it and leave the real matches out.
        val total = SEARCH_FALLBACK_RESULT_LIMIT + 5
        for (i in 1..total) db.insertArticle("ai$i", "f1", "AI article $i", publishedAt = i.toLong())
        for (i in 1..SEARCH_FALLBACK_RESULT_LIMIT) db.insertArticle("mail$i", "f1", "ＭＡＩＬ $i", publishedAt = 1_000L + i)
        ftsManagerIndexed(driver)
        assertTrue("mail1" in driver.candidates("AI"), "the full-width titles are SQL candidates")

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

    /**
     * `search_text` is stored folded, so a body that mixes widths within one term — which no width form of the term
     * spells — is found, by a short term and through the trigram index alike.
     */
    @Test
    fun aBodyMixingWidthsWithinATermIsFound() = withDb { driver, db ->
        db.insertFoldedArticle("a1", "f1", "生成の話題", "<p>生成ＡIの話題です。</p>")
        db.insertFoldedArticle("a2", "f1", "設計の話題", "<p>ＡPIの設計について。</p>")
        db.insertFoldedArticle("a3", "f1", "メールの話題", "<p>ＭＡIＬの話題です。</p>")
        ftsManagerIndexed(driver)

        assertEquals(listOf("a1"), driver.ids("AI"))
        assertEquals(listOf("a1"), driver.ids("ＡＩ"))
        assertEquals(listOf("a2"), driver.ids("API"))
        assertEquals(listOf("a2"), driver.ids("ａｐｉ"))
        assertEquals(listOf("a3"), driver.ids("mail"))
    }

    /**
     * Full-width punctuation no longer keeps an article a candidate: folded into ASCII punctuation in the body, and
     * not a letter or digit in the title. Only a title with a full-width letter or digit still is.
     */
    @Test
    fun fullwidthPunctuationAloneDoesNotMakeACandidate() = withDb { driver, db ->
        db.insertFoldedArticle("a1", "f1", "経済ニュース：今日の動き（速報）！", "<p>本日の市場は小幅に動きました。（詳細は後日）「注目」は？</p>")
        db.insertFoldedArticle("a2", "f1", "第１回 経済ニュース（速報）", "<p>本日の市場は小幅に動きました。（詳細は後日）</p>")
        db.insertFoldedArticle("a3", "f1", "ニュース", "<p>生成AIの話題（続報）。</p>")
        ftsManagerIndexed(driver)

        // A short word-bounded term, a short substring term, and a word-bounded term through the index.
        assertEquals(listOf("a2", "a3"), driver.candidates("AI"))
        assertEquals(listOf("a3"), driver.ids("AI"))
        assertEquals(emptyList(), driver.candidates("ai!"))
        assertEquals(emptyList(), driver.candidates("API"))
    }

    /** The title is stored as the feed wrote it: mixed-case full-width text there is still found. */
    @Test
    fun aMixedCaseFullwidthTitleIsStillFound() = withDb { driver, db ->
        db.insertFoldedArticle("a1", "f1", "Ａｐｉ guide", "<p>本文</p>")
        db.insertFoldedArticle("a2", "f1", "ＡＩ news", "<p>本文</p>")
        ftsManagerIndexed(driver)

        assertEquals(listOf("a1"), driver.ids("API"))
        assertEquals(listOf("a1"), driver.ids("title:api"))
        assertEquals(listOf("a2"), driver.ids("ai"))
    }

    /**
     * A row whose `search_text` an earlier build stored unfolded is not missed before the daily rebuild folds it: one
     * with an ASCII capital or full-width ASCII stays a candidate, and one whose only unfolded characters are other
     * capitals (Cyrillic) still matches the case typed, as it did before.
     */
    @Test
    fun aBodyStoredUnfoldedByAnEarlierBuildIsNotMissed() = withDb { driver, db ->
        db.insertArticle("a1", "f1", "見出し", "Big news about AI today")
        db.insertArticle("a2", "f1", "見出し", "生成ＡIの話題です")
        db.insertArticle("a3", "f1", "見出し", "Ｐ設計の話")
        db.insertArticle("a4", "f1", "Заголовок", "Москва сегодня")
        ftsManagerIndexed(driver)

        assertEquals(listOf("a1", "a2"), driver.ids("AI").sorted())
        assertEquals(listOf("a1", "a2"), driver.ids("ai").sorted())
        assertEquals(listOf("a3"), driver.ids("p設"))
        assertEquals(listOf("a4"), driver.ids("Мо"))
        assertEquals(listOf("a1"), driver.ids("news"))
    }
}
