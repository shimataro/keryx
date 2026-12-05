package works.merc.keryx.app.core

import works.merc.keryx.app.core.SearchQuery.OrGroup
import works.merc.keryx.app.core.SearchQuery.Term
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private fun and(vararg terms: Term) = SearchQuery(terms.map { OrGroup(listOf(it)) }, emptyList())

class ParseSearchQueryTest {
    @Test
    fun blankQueryHasNoTerms() {
        assertFalse(parseSearchQuery("").hasTerms)
        assertFalse(parseSearchQuery("  \t ").hasTerms)
    }

    @Test
    fun wordsAreAnded() {
        assertEquals(and(Term("AI"), Term("規制")), parseSearchQuery("AI 規制"))
    }

    @Test
    fun splitsOnRunsOfAsciiWhitespaceAndTrims() {
        assertEquals(and(Term("foo"), Term("bar")), parseSearchQuery("  foo \t\n bar  "))
    }

    @Test
    fun ideographicSpaceSeparatesTermsAndOperators() {
        assertEquals(and(Term("AI"), Term("規制")), parseSearchQuery("AI\u3000規制"))
        assertEquals(
            SearchQuery(listOf(OrGroup(listOf(Term("AI"), Term("機械学習")))), listOf(Term("広告"))),
            parseSearchQuery("AI\u3000OR\u3000機械学習\u3000-広告"),
        )
    }

    @Test
    fun subMinimumTermsAreDropped() {
        assertEquals(and(Term("abc"), Term("de")), parseSearchQuery("abc de f"))
        assertFalse(parseSearchQuery("a b").hasTerms)
    }

    @Test
    fun upperCaseOrJoinsAdjacentTerms() {
        assertEquals(
            SearchQuery(listOf(OrGroup(listOf(Term("AI"), Term("機械学習")))), emptyList()),
            parseSearchQuery("AI OR 機械学習"),
        )
    }

    @Test
    fun orBindsTighterThanAnd() {
        // a b OR c = a AND (b OR c); a OR b c OR d = (a OR b) AND (c OR d).
        assertEquals(
            SearchQuery(listOf(OrGroup(listOf(Term("aa"))), OrGroup(listOf(Term("bb"), Term("cc")))), emptyList()),
            parseSearchQuery("aa bb OR cc"),
        )
        assertEquals(
            SearchQuery(
                listOf(OrGroup(listOf(Term("aa"), Term("bb"))), OrGroup(listOf(Term("cc"), Term("dd")))),
                emptyList(),
            ),
            parseSearchQuery("aa OR bb cc OR dd"),
        )
    }

    @Test
    fun chainedOrFormsOneGroup() {
        assertEquals(
            SearchQuery(listOf(OrGroup(listOf(Term("aa"), Term("bb"), Term("cc")))), emptyList()),
            parseSearchQuery("aa OR bb OR cc"),
        )
    }

    @Test
    fun lowerCaseOrIsAnOrdinaryWord() {
        assertEquals(and(Term("aa"), Term("or"), Term("bb")), parseSearchQuery("aa or bb"))
        assertEquals(and(Term("aa"), Term("Or"), Term("bb")), parseSearchQuery("aa Or bb"))
    }

    @Test
    fun leadingTrailingAndDoubledOrAreOrdinaryWords() {
        assertEquals(and(Term("OR"), Term("aa")), parseSearchQuery("OR aa"))
        assertEquals(and(Term("aa"), Term("OR")), parseSearchQuery("aa OR"))
        assertEquals(and(Term("aa"), Term("OR"), Term("OR"), Term("bb")), parseSearchQuery("aa OR OR bb"))
        assertEquals(and(Term("OR")), parseSearchQuery("OR"))
    }

    @Test
    fun orNextToAnExcludedTermIsAnOrdinaryWord() {
        assertEquals(
            SearchQuery(listOf(OrGroup(listOf(Term("aa"))), OrGroup(listOf(Term("OR")))), listOf(Term("bb"))),
            parseSearchQuery("aa OR -bb"),
        )
        assertEquals(
            SearchQuery(listOf(OrGroup(listOf(Term("OR"))), OrGroup(listOf(Term("bb")))), listOf(Term("aa"))),
            parseSearchQuery("-aa OR bb"),
        )
    }

    @Test
    fun orGroupLosesItsShortTermsAndAnEmptyGroupDisappears() {
        assertEquals(and(Term("bb")), parseSearchQuery("a OR bb"))
        assertEquals(and(Term("cc")), parseSearchQuery("a OR b cc"))
    }

    @Test
    fun quotedOrIsATerm() {
        assertEquals(and(Term("aa"), Term("OR", phrase = true), Term("bb")), parseSearchQuery("aa \"OR\" bb"))
    }

    @Test
    fun minusExcludes() {
        assertEquals(SearchQuery(listOf(OrGroup(listOf(Term("AI")))), listOf(Term("広告"))), parseSearchQuery("AI -広告"))
    }

    @Test
    fun queryWithOnlyExcludedTermsHasTermsButNoGroups() {
        val query = parseSearchQuery("-広告")
        assertTrue(query.hasTerms)
        assertTrue(query.groups.isEmpty())
        assertFalse(query.matches("anything", "at all"))
    }

    @Test
    fun loneMinusIsAnOrdinaryShortWord() {
        assertEquals(and(Term("aa")), parseSearchQuery("aa -"))
        assertEquals(and(Term("aa"), Term("bb")), parseSearchQuery("aa - bb"))
    }

    @Test
    fun hyphenInsideAWordIsLiteral() {
        assertEquals(and(Term("a-b")), parseSearchQuery("a-b"))
    }

    @Test
    fun quotesFormAPhrase() {
        assertEquals(and(Term("large language", phrase = true)), parseSearchQuery("\"large language\""))
    }

    @Test
    fun unclosedQuoteIsLiteral() {
        assertEquals(and(Term("\"large"), Term("language")), parseSearchQuery("\"large language"))
    }

    @Test
    fun closingQuoteFollowedByMoreTextIsLiteral() {
        assertEquals(and(Term("\"ab\"cd")), parseSearchQuery("\"ab\"cd"))
    }

    @Test
    fun emptyOrShortPhraseIsDropped() {
        assertFalse(parseSearchQuery("\"\"").hasTerms)
        assertFalse(parseSearchQuery("\"a\"").hasTerms)
    }

    @Test
    fun titlePrefixRestrictsToTitle() {
        assertEquals(and(Term("AI", titleOnly = true)), parseSearchQuery("title:AI"))
        assertEquals(
            and(Term("open source", phrase = true, titleOnly = true)),
            parseSearchQuery("title:\"open source\""),
        )
    }

    @Test
    fun emptyTitlePrefixIsLiteral() {
        assertEquals(and(Term("title:"), Term("aa")), parseSearchQuery("title: aa"))
        assertEquals(and(Term("title:")), parseSearchQuery("title:"))
    }

    @Test
    fun titlePrefixIsCaseSensitive() {
        assertEquals(and(Term("Title:AI")), parseSearchQuery("Title:AI"))
    }

    @Test
    fun prefixesCombine() {
        assertEquals(
            SearchQuery(listOf(OrGroup(listOf(Term("AI", titleOnly = true)))), listOf(Term("広告", titleOnly = true))),
            parseSearchQuery("title:AI -title:広告"),
        )
        assertEquals(
            SearchQuery(emptyList(), listOf(Term("ad copy", phrase = true))),
            parseSearchQuery("-\"ad copy\""),
        )
    }

    @Test
    fun orJoinsPhrasesAndTitleTerms() {
        assertEquals(
            SearchQuery(
                listOf(OrGroup(listOf(Term("open source", phrase = true), Term("OSS", titleOnly = true)))),
                emptyList(),
            ),
            parseSearchQuery("\"open source\" OR title:OSS"),
        )
    }

    @Test
    fun positiveTermsFlattenTheGroups() {
        assertEquals(
            listOf(Term("aa"), Term("bb"), Term("cc")),
            parseSearchQuery("aa bb OR cc -dd").positiveTerms,
        )
    }
}

class SearchNormalizationTest {
    @Test
    fun foldsFullwidthAsciiAndCase() {
        assertEquals("ai ml!", normalizeForSearch("ＡＩ ＭＬ！"))
        assertEquals("kotlin", normalizeForSearch("KoTLiN"))
    }

    @Test
    fun keepsLengthAndLeavesOtherCharactersAlone() {
        val text = "日本語ｶﾅ　ＡＢ"
        val normalized = normalizeForSearch(text)
        assertEquals(text.length, normalized.length)
        // Half-width katakana and the ideographic space are outside U+FF01–U+FF5E and stay as they are.
        assertEquals("日本語ｶﾅ　ab", normalized)
    }

    @Test
    fun foldsLettersWithSeveralLowerCaseFormsTogether() {
        // Final sigma, long s and curly beta fold with their ordinary lower-case forms, as FTS5's case folding does.
        assertEquals(normalizeForSearch("κοσμος"), normalizeForSearch("ΚΟΣΜΟΣ"))
        assertEquals(normalizeForSearch("κοσμοσ"), normalizeForSearch("κοσμος"))
        assertEquals("star", normalizeForSearch("ſtar"))
        assertEquals(normalizeForSearch("β"), normalizeForSearch("ϐ"))
    }

    @Test
    fun keepsTheDotlessIApartFromI() {
        assertEquals("\u0131", normalizeForSearch("\u0131"))
        assertEquals("i", normalizeForSearch("I"))
    }

    @Test
    fun caseFoldingKeepsTheLength() {
        val text = "ΚΟΣΜΟΣ ſ ϐ \u0131 İ \u212A ß ＡＢ"
        assertEquals(text.length, normalizeForSearch(text).length)
    }

    @Test
    fun wordBoundedOnlyForAsciiAlphanumericTerms() {
        assertTrue(Term("AI").wordBounded)
        assertTrue(Term("ＡＩ").wordBounded)
        assertTrue(Term("gpt4").wordBounded)
        assertTrue(Term("large language", phrase = true).wordBounded)
        assertFalse(Term("機械学習").wordBounded)
        assertFalse(Term("node.js").wordBounded)
        assertFalse(Term("AI規制").wordBounded)
        assertFalse(Term(" ai", phrase = true).wordBounded)
        assertFalse(Term("large  language", phrase = true).wordBounded)
    }
}

class SearchQueryKindTest {
    @Test
    fun kindDistinguishesEmptyExcludedOnlyAndSearchable() {
        assertEquals(SearchQueryKind.EMPTY, classifySearchQuery(""))
        assertEquals(SearchQueryKind.EMPTY, classifySearchQuery("a b"))
        assertEquals(SearchQueryKind.EXCLUDED_ONLY, classifySearchQuery("-ads"))
        assertEquals(SearchQueryKind.EXCLUDED_ONLY, classifySearchQuery("-ads -spam"))
        assertEquals(SearchQueryKind.SEARCHABLE, classifySearchQuery("ai -ads"))
        assertFalse(parseSearchQuery("-ads").hasPositiveTerms)
        assertTrue(parseSearchQuery("-ads").hasTerms)
        assertTrue(parseSearchQuery("ai").hasPositiveTerms)
    }
}

class SearchQueryMatchTest {
    private fun matches(query: String, title: String, body: String = "") =
        parseSearchQuery(query).matches(normalizeForSearch(title), normalizeForSearch(body))

    @Test
    fun greekFinalSigmaMatchesEitherWay() {
        assertTrue(matches("κοσμος", "ΚΟΣΜΟΣ"))
        assertTrue(matches("ΚΟΣΜΟΣ", "κοσμος"))
        assertTrue(matches("κοσμος", "news", "ΚΟΣΜΟΣ"))
        assertTrue(matches("ΚΟΣΜΟΣ", "news", "κοσμος"))
        assertTrue(matches("star", "ſtar"))
        assertFalse(matches("ib", "\u0131b"))
    }

    @Test
    fun wordBoundedTermDoesNotMatchInsideAWord() {
        assertTrue(matches("AI", "AI news"))
        assertTrue(matches("AI", "New (AI) rules"))
        assertTrue(matches("AI", "生成AIの規制"))
        assertFalse(matches("AI", "MAIL server"))
        assertFalse(matches("AI", "AIM"))
    }

    @Test
    fun substringTermMatchesInsideText() {
        assertTrue(matches("機械学習", "最新の機械学習手法"))
        assertTrue(matches("node.js", "Using node.jsx"))
    }

    @Test
    fun matchingIgnoresCaseAndWidth() {
        assertTrue(matches("ai", "AI news"))
        assertTrue(matches("ＡＩ", "AI news"))
        assertTrue(matches("AI", "ａｉ news"))
        assertFalse(matches("ＡＩ", "ＭＡＩＬ"))
    }

    @Test
    fun excludedWordBoundedTermDoesNotExcludeAWordContainingIt() {
        assertTrue(matches("mail -AI", "MAIL server"))
        assertFalse(matches("mail -AI", "MAIL and AI"))
    }

    @Test
    fun orGroupNeedsOneTerm() {
        assertTrue(matches("news AI OR ML", "ML news"))
        assertFalse(matches("news AI OR ML", "Sports news"))
    }

    @Test
    fun titleOnlyIgnoresTheBody() {
        assertTrue(matches("title:AI", "AI news", "body"))
        assertFalse(matches("title:AI", "news", "AI body"))
        assertTrue(matches("title:AI -title:広告", "AI news", "広告"))
        assertFalse(matches("title:AI -広告", "AI news", "広告"))
    }

    @Test
    fun phraseMatchesWordsInOrderAndNotAcrossTitleAndBody() {
        assertTrue(matches("\"large language\"", "A large language model"))
        assertFalse(matches("\"large language\"", "language is large"))
        assertFalse(matches("\"large language\"", "large", "language"))
    }

    @Test
    fun occurrencesIncludeOverlapsAndHonorBoundaries() {
        assertEquals(listOf(0..1, 1..2), Term("ああ").occurrencesIn("あああ"))
        assertEquals(listOf(4..5), Term("ai").occurrencesIn("mai ai"))
    }

    @Test
    fun occursInAgreesWithOccurrencesIn() {
        for ((term, text) in listOf(
            "ai" to "mail ai",
            "ai" to "mail",
            "ai" to "ai",
            "ああ" to "あああ",
            "open source" to "reopen source open source",
            "open source" to "open sourced",
        )) {
            val t = Term(term)
            assertEquals(t.occurrencesIn(text).isNotEmpty(), t.occursIn(text), "$term in $text")
        }
    }

    @Test
    fun lazyBodyIsFoldedOnlyWhenNeeded() {
        var folded = 0
        val body = { folded++; "ai body" }
        assertTrue(parseSearchQuery("ai").matches("ai news", body))
        assertEquals(0, folded)
        assertTrue(parseSearchQuery("title:ai -title:xx").matches("ai news", body))
        assertEquals(0, folded)
        assertTrue(parseSearchQuery("body").matches("ai news", body))
        assertEquals(1, folded)
    }
}
