package works.merc.keryx.app.data.local

import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.core.SearchQuery
import works.merc.keryx.app.core.normalizeForSearch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pure-function tests for [escapeLikePattern], [markTerms], and [articleScopeSql]. The
 * driver-backed MATCH/LIKE behavior itself is covered by [FtsSearchTest] (desktopTest, needs a
 * real SQLite connection).
 */
private fun terms(vararg texts: String) = texts.map { SearchQuery.Term(it) }

class FtsSearchQueryHelpersTest {

    @Test
    fun articleScopeSqlProducesNoArgumentsForAllAndStarred() {
        assertTrue(articleScopeSql(ArticleFilter.All).args.isEmpty())
        assertTrue(articleScopeSql(ArticleFilter.Starred).args.isEmpty())
    }

    @Test
    fun articleScopeSqlProducesExactlyOneArgumentForFeedTagAndFolder() {
        assertEquals(listOf("f1"), articleScopeSql(ArticleFilter.Feed("f1")).args)
        assertEquals(listOf("t1"), articleScopeSql(ArticleFilter.Tag("t1")).args)
        assertEquals(listOf("d1"), articleScopeSql(ArticleFilter.Folder("d1")).args)
    }

    @Test
    fun articleScopeSqlClauseContent() {
        assertTrue(articleScopeSql(ArticleFilter.All).clause.contains("f.deleted_at IS NULL"))
        assertTrue(articleScopeSql(ArticleFilter.Starred).clause.contains("is_starred"))
        assertTrue(articleScopeSql(ArticleFilter.Feed("f1")).clause.contains("feed_id"))
        assertTrue(articleScopeSql(ArticleFilter.Tag("t1")).clause.contains("tag_id"))
        assertTrue(articleScopeSql(ArticleFilter.Folder("d1")).clause.contains("folder_id"))
    }

    @Test
    fun escapeLikePatternEscapesWildcardsAndTheEscapeCharItself() {
        assertEquals("100\\%", escapeLikePattern("100%"))
        assertEquals("a\\_b", escapeLikePattern("a_b"))
        assertEquals("a\\\\b", escapeLikePattern("a\\b"))
        assertEquals("plain", escapeLikePattern("plain"))
    }

    @Test
    fun escapeLikePatternEscapesBackslashBeforeWildcards() {
        // Escaping must happen backslash-first: a user-typed backslash immediately followed by a
        // percent must not be read as an already-escaped percent. The two-character raw input
        // (backslash, percent) becomes an escaped backslash (two backslashes) plus an escaped
        // percent (its own leading backslash), i.e. three backslashes then a percent — verified
        // against SQLite's own `LIKE ... ESCAPE '\'` semantics, not just this function's logic.
        assertEquals("a\\\\\\%b", escapeLikePattern("a\\%b"))
    }

    @Test
    fun markTermsReturnsOriginalTextWhenNoTermsGiven() {
        assertEquals("Hello World", markTerms("Hello World", terms()))
    }

    @Test
    fun markTermsReturnsOriginalTextWhenNothingMatches() {
        assertEquals("Hello World", markTerms("Hello World", terms("xyz")))
    }

    @Test
    fun markTermsWrapsACaseInsensitiveMatch() {
        val marked = markTerms("Hello World", terms("world"))
        assertEquals("Hello " + FtsSearch.MARK_START + "World" + FtsSearch.MARK_END, marked)
    }

    @Test
    fun markTermsWrapsEveryNonOverlappingOccurrence() {
        val marked = markTerms("cat cat cat", terms("cat"))
        val s = FtsSearch.MARK_START
        val e = FtsSearch.MARK_END
        assertEquals("${s}cat$e ${s}cat$e ${s}cat$e", marked)
    }

    @Test
    fun markTermsHandlesMultipleDistinctTerms() {
        val marked = markTerms("cats and dogs are friends", terms("cats", "dogs"))
        val s = FtsSearch.MARK_START
        val e = FtsSearch.MARK_END
        assertEquals("${s}cats$e and ${s}dogs$e are friends", marked)
    }

    @Test
    fun markTermsMergesOverlappingRangesFromDifferentTerms() {
        // "機械学習" (long term) and "学習" (short term) overlap. Naive START/END emission at raw
        // match boundaries would close the highlight after "学習" ends early; the merged range must
        // cover the whole of the longer match.
        val marked = markTerms("機械学習とは", terms("機械学習", "械学"))
        val s = FtsSearch.MARK_START
        val e = FtsSearch.MARK_END
        assertEquals("${s}機械学習${e}とは", marked)
    }

    @Test
    fun markTermsMergesOverlappingRangesFromSameTerm() {
        // "ああ" occurs at index 0 and index 1 inside "あああ". Advancing by term.length would skip
        // the second occurrence, leaving only the first two characters highlighted; advancing by
        // one discovers both and the merge logic unions them into the full range.
        val marked = markTerms("あああ", terms("ああ"))
        val s = FtsSearch.MARK_START
        val e = FtsSearch.MARK_END
        assertEquals("${s}あああ$e", marked)
    }

    @Test
    fun markTermsStrippedOfMarkersRestoresOriginalText() {
        val text = "Kotlin Multiplatform apps"
        val marked = markTerms(text, terms("Kotlin", "apps"))
        assertEquals(text, marked.filter { it != FtsSearch.MARK_START && it != FtsSearch.MARK_END })
    }

    @Test
    fun markTermsHonorsWordBoundariesAndWidth() {
        val s = FtsSearch.MARK_START
        val e = FtsSearch.MARK_END
        // "AI" is word-bounded: the "AI" inside "MAIL" is not marked, the full-width "ＡＩ" is.
        assertEquals("MAIL ${s}ＡＩ$e ${s}ai$e", markTerms("MAIL ＡＩ ai", terms("AI")))
    }

    @Test
    fun searchVariantsAddFullwidthFormsOnlyForTermsWithAscii() {
        assertEquals(listOf("機械学習"), searchVariants("機械学習"))
        assertEquals(listOf("Ai", "Ａｉ", "ａｉ", "ＡＩ"), searchVariants("Ai"))
        // A full-width term is asked in its half-width form too.
        assertEquals(listOf("AI", "ＡＩ", "ａｉ"), searchVariants("ＡＩ"))
        assertEquals(listOf("AI規制", "ＡＩ規制", "ａｉ規制"), searchVariants("AI規制"))
    }

    @Test
    fun shortTermBodyFormsCoverEveryCaseOfEachPosition() {
        val forms = shortTermBodyForms(SearchQuery.Term("Éx"))
        // The two forms asked before: the folded term, and the term with only its width folded.
        assertTrue("éx" in forms)
        assertTrue("Éx" in forms)
        assertEquals(setOf("éx", "éX", "Éx", "ÉX"), forms.toSet())
        assertEquals(forms.distinct(), forms)
        // Full-width input is asked in its half-width forms only; the folded form is among them.
        assertEquals(setOf("ab", "aB", "Ab", "AB"), shortTermBodyForms(SearchQuery.Term("Ａb")).toSet())
        // Nothing to vary: one form.
        assertEquals(listOf("日本"), shortTermBodyForms(SearchQuery.Term("日本")))
        assertTrue(shortTermBodyForms(SearchQuery.Term("ΣΣ")).size <= 16)
    }

    @Test
    fun termsAreRoutedByCodePointsNotUtf16Units() {
        assertFalse(SearchQuery.Term("😀😀").usesTrigramIndex)
        assertFalse(SearchQuery.Term("😀a").usesTrigramIndex)
        assertTrue(SearchQuery.Term("😀😀😀").usesTrigramIndex)
        assertTrue(SearchQuery.Term("abc").usesTrigramIndex)
        assertFalse(SearchQuery.Term("ab").usesTrigramIndex)
        assertEquals(2, codePointCount("😀😀"))
        // A lone surrogate still counts as one.
        assertEquals(2, codePointCount("\uDC00\uD83D"))
    }

    @Test
    fun titleAsciiFoldingCharsAreTheNonAsciiLettersThatFoldIntoAscii() {
        val chars = TITLE_ASCII_FOLDING_CHARS
        assertTrue('\u0130' in chars, "İ")
        assertTrue('\u212A' in chars, "the Kelvin sign")
        assertTrue('\u017F' in chars, "ſ")
        assertFalse('\u0131' in chars, "the dotless ı does not fold into i")
        assertTrue(chars.none { it.code < 0x80 || it in '\uFF01'..'\uFF5E' })
        // Nothing that would change the meaning of a GLOB character class.
        assertTrue(chars.none { it in "]^-[*?" })
    }

    /**
     * The fold never leaves a character the unfolded-row check looks for, so a folded `search_text` never matches
     * [FtsManager.UNNORMALIZED_SEARCH_TEXT_GLOB].
     */
    @Test
    fun noFoldedCharacterMatchesTheUnnormalizedCheck() {
        val chars = FtsManager.UNNORMALIZED_SEARCH_TEXT_CHARS.toSet()
        for (code in 0..0xFFFF) {
            val c = code.toChar()
            if (c.isSurrogate()) continue
            val folded = normalizeForSearch(c.toString()).single()
            assertFalse(folded in chars, "U+${code.toString(16)} folds into U+${folded.code.toString(16)}, which the check holds")
            assertFalse(folded in 'A'..'Z' || folded in '！'..'～', "U+${code.toString(16)} folds into an ASCII capital or full-width ASCII")
        }
    }

    /**
     * The unfolded-row check holds the characters a short term's case forms cannot reach, and none that they already do
     * (an ordinary capital) — those rows stay found through the `LIKE` forms instead of becoming candidates regardless.
     */
    @Test
    fun unnormalizedSearchTextCharsAreTheOnesTheCaseFormsCannotReach() {
        val chars = FtsManager.UNNORMALIZED_SEARCH_TEXT_CHARS
        assertTrue('K' in chars, "the Kelvin sign")
        assertTrue('ſ' in chars, "ſ")
        assertTrue('ς' in chars, "ς")
        assertTrue('µ' in chars, "µ")
        assertTrue('İ' in chars, "İ")
        assertFalse('É' in chars, "É")
        assertFalse('Ж' in chars, "Ж")
        assertFalse('ı' in chars, "the dotless ı is left as it is by the fold")
        assertTrue(chars.none { it in 'A'..'Z' || it in '！'..'～' })
        // Nothing ASCII, so nothing that would change the meaning of a GLOB character class or end the SQL literal.
        assertTrue(chars.none { it.code < 0x80 })
        assertTrue(FtsManager.UNNORMALIZED_SEARCH_TEXT_GLOB.endsWith("$chars]*"))
    }

    @Test
    fun ftsExpressionQuotesEveryFormAndAppliesTheTitleFilter() {
        assertEquals("\"機械学習\"", ftsExpression(SearchQuery.Term("機械学習")))
        assertEquals(
            "title : \"a\"\"b\" OR title : \"ａ＂ｂ\" OR title : \"Ａ＂Ｂ\"",
            ftsExpression(SearchQuery.Term("a\"b", titleOnly = true)),
        )
    }

    @Test
    fun ftsExpressionAlsoAsksForTheFoldedForm() {
        val forms = ftsExpression(SearchQuery.Term("İstanbul")).split(" OR ")
        assertEquals("\"İstanbul\"", forms.first())
        assertEquals("\"istanbul\"", forms.last())
        assertEquals(forms.distinct(), forms)
        // Already among the variants: asked once.
        assertEquals("\"機械学習\"", ftsExpression(SearchQuery.Term("機械学習")))
    }
}
