package works.merc.keryx.app.core

/**
 * A parsed search query (see [parseSearchQuery]): an article matches when every group in [groups] has at least one
 * term it contains and it contains none of [excluded]. A query with no group matches nothing, whatever [excluded]
 * holds.
 *
 * Matching is evaluated on text folded by [normalizeForSearch] (case- and width-insensitive), so it is exact here;
 * `FtsSearch` only uses SQL to narrow the candidates down before calling [matches].
 */
data class SearchQuery(
    val groups: List<OrGroup>,
    val excluded: List<Term>,
) {
    /**
     * One search term.
     *
     * @property text The term as typed: a bare word, or a phrase's content without its quotes.
     * @property phrase Whether it was written as a `"quoted phrase"`.
     * @property titleOnly Whether it was written with the `title:` prefix, so only the title is searched.
     */
    data class Term(
        val text: String,
        val phrase: Boolean = false,
        val titleOnly: Boolean = false,
    ) {
        /** [text] folded by [normalizeForSearch], what [matchesIn] and [occurrencesIn] look for. */
        val normalized: String = normalizeForSearch(text)

        /**
         * Whether this term matches only on ASCII word boundaries — true when its folded form is ASCII letters and
         * digits only (with single spaces between words, for a phrase); see [isWordBoundedTerm].
         */
        val wordBounded: Boolean = isWordBoundedTerm(normalized)

        /**
         * Whether this term occurs in an article whose title and body, already folded by [normalizeForSearch],
         * are [normalizedTitle] and [normalizedBody]. Title and body are searched separately, so a phrase never
         * matches across the two.
         */
        fun matchesIn(normalizedTitle: String, normalizedBody: String): Boolean =
            matchesIn(normalizedTitle) { normalizedBody }

        /**
         * Like [matchesIn] with the body given lazily: [normalizedBody] is called only when the title does not
         * decide it and the term is not [titleOnly], so a title-only query never folds the body at all.
         */
        fun matchesIn(normalizedTitle: String, normalizedBody: () -> String): Boolean =
            occursIn(normalizedTitle) || (!titleOnly && occursIn(normalizedBody()))

        /** Whether this term occurs in [normalizedText] (already folded by [normalizeForSearch]) at all; stops at the first occurrence. */
        fun occursIn(normalizedText: String): Boolean {
            var found = false
            forEachOccurrence(normalizedText) {
                found = true
                false
            }
            return found
        }

        /**
         * Every occurrence of this term in [normalizedText] (already folded by [normalizeForSearch]), overlapping
         * ones included, honoring [wordBounded]. Since [normalizeForSearch] keeps the length, the ranges index the
         * unfolded text too.
         */
        fun occurrencesIn(normalizedText: String): List<IntRange> {
            val ranges = mutableListOf<IntRange>()
            forEachOccurrence(normalizedText) {
                ranges.add(it)
                true
            }
            return ranges
        }

        /** Calls [visit] with each occurrence in order until it returns false. */
        private inline fun forEachOccurrence(normalizedText: String, visit: (IntRange) -> Boolean) {
            if (normalized.isEmpty()) return
            var from = 0
            while (from <= normalizedText.length - normalized.length) {
                val index = normalizedText.indexOf(normalized, from)
                if (index < 0) break
                val end = index + normalized.length
                if (!wordBounded || (!isAsciiAlnumAt(normalizedText, index - 1) && !isAsciiAlnumAt(normalizedText, end))) {
                    if (!visit(index until end)) return
                }
                from = index + 1
            }
        }
    }

    /** Terms joined by `OR`: the group is satisfied when any one of them occurs. Never empty. */
    data class OrGroup(val terms: List<Term>)

    /** The terms that must (or may, within an `OR` group) occur — what highlighting marks. */
    val positiveTerms: List<Term> get() = groups.flatMap { it.terms }

    /**
     * Whether the query has any usable term, positive or excluded. False for a blank query or one whose every word
     * is shorter than [SEARCH_MIN_TERM_LENGTH] — the UI's "too short" state. A query with only excluded terms is
     * usable but matches nothing.
     */
    val hasTerms: Boolean get() = kind != SearchQueryKind.EMPTY

    /** Whether the query has a term to look for, not just exclusions: what a search needs to find anything. */
    val hasPositiveTerms: Boolean get() = groups.isNotEmpty()

    /** What this query lets the search do; see [SearchQueryKind]. */
    val kind: SearchQueryKind
        get() = when {
            hasPositiveTerms -> SearchQueryKind.SEARCHABLE
            excluded.isNotEmpty() -> SearchQueryKind.EXCLUDED_ONLY
            else -> SearchQueryKind.EMPTY
        }

    /**
     * Whether an article whose title and body, folded by [normalizeForSearch], are [normalizedTitle] and
     * [normalizedBody] matches this query.
     */
    fun matches(normalizedTitle: String, normalizedBody: String): Boolean = matches(normalizedTitle) { normalizedBody }

    /** Like [matches] with the body given lazily: it is folded only if a term that is not `title:` needs it. */
    fun matches(normalizedTitle: String, normalizedBody: () -> String): Boolean {
        if (groups.isEmpty()) return false
        val body by lazy(normalizedBody)
        return groups.all { group -> group.terms.any { it.matchesIn(normalizedTitle) { body } } } &&
            excluded.none { it.matchesIn(normalizedTitle) { body } }
    }
}

/** What the text in the search field lets a search do; each UI shows its own hint for the first two. */
enum class SearchQueryKind {
    /** No usable term: blank, or every word shorter than [SEARCH_MIN_TERM_LENGTH]. */
    EMPTY,

    /** Only excluded terms (`-ads`): there is nothing to look for, so nothing is searched. */
    EXCLUDED_ONLY,

    /** At least one term to look for. */
    SEARCHABLE,
}

/** The [SearchQueryKind] of the search field's text [raw] (parsed with [parseSearchQuery]). */
fun classifySearchQuery(raw: String): SearchQueryKind = parseSearchQuery(raw).kind

/** The prefix restricting a term to the title. Case-sensitive, so `Title:` stays an ordinary word. */
private const val SEARCH_TITLE_PREFIX = "title:"

/** The operator joining adjacent terms into an [SearchQuery.OrGroup]. Only this exact, upper-case spelling. */
private const val SEARCH_OR_OPERATOR = "OR"

/**
 * Parses the search field's text into a [SearchQuery]. Never fails: text that does not form valid syntax is searched
 * as typed.
 *
 * - Words separated by whitespace are ANDed.
 * - `OR` (upper case only) between two terms joins them into one group: `a b OR c` is a AND (b OR c). There are no
 *   parentheses. An `OR` that is not between two non-excluded terms — leading, trailing, doubled, or next to an
 *   excluded term — is an ordinary word.
 * - `-term` excludes articles containing the term. An excluded term never joins an `OR` group. A lone `-` is an
 *   ordinary word (and, being one character, dropped).
 * - `"a phrase"` matches its words in that order. A quote with no closing quote, or a closing quote followed by
 *   something other than whitespace, is an ordinary character of the word it is in.
 * - `title:term` / `title:"a phrase"` searches the title only. `title:` with nothing after it is an ordinary word.
 *   The prefixes combine as `-title:term`.
 * - A term (or phrase) shorter than [SEARCH_MIN_TERM_LENGTH] is dropped, as is an `OR` group left empty.
 *
 * Terms are separated by whitespace: space, tab, the ASCII line/form breaks and the ideographic space (U+3000).
 */
fun parseSearchQuery(raw: String): SearchQuery {
    val tokens = tokenize(raw)
    val groups = mutableListOf<MutableList<SearchQuery.Term>>()
    val excluded = mutableListOf<SearchQuery.Term>()
    var joinNext = false
    tokens.forEachIndexed { index, token ->
        when (token) {
            QueryToken.Or -> {
                val between = tokens.getOrNull(index - 1).isPositiveTerm() && tokens.getOrNull(index + 1).isPositiveTerm()
                if (between) {
                    joinNext = true
                } else {
                    groups.add(mutableListOf(SearchQuery.Term(SEARCH_OR_OPERATOR)))
                }
            }
            is QueryToken.TermToken -> when {
                token.negated -> excluded.add(token.term)
                joinNext -> {
                    groups.last().add(token.term)
                    joinNext = false
                }
                else -> groups.add(mutableListOf(token.term))
            }
        }
    }
    return SearchQuery(
        groups = groups
            .map { group -> group.filter { it.text.length >= SEARCH_MIN_TERM_LENGTH } }
            .filter { it.isNotEmpty() }
            .map { SearchQuery.OrGroup(it) },
        excluded = excluded.filter { it.text.length >= SEARCH_MIN_TERM_LENGTH },
    )
}

/**
 * Folds [text] for search matching: full-width ASCII (U+FF01–U+FF5E) becomes its half-width form, then every
 * character is case-folded on its own — upper-cased, then lower-cased — so the letters with more than one lower-case
 * form fold together, as the simple case folding SQLite's FTS5 uses does (`ς` and `σ`, `ſ` and `s`, `ϐ` and `β`),
 * where lower-casing alone would keep them apart. The one exception is the dotless `ı` (U+0131), which keeps its own
 * lower case: simple case folding does not make it `i`, and neither does FTS5. Character by character, so the result
 * is exactly as long as [text] and an index into it is an index into [text] — what highlighting relies on.
 */
fun normalizeForSearch(text: String): String = buildString(text.length) {
    for (c in text) append(foldCaseForSearch(toHalfwidthAscii(c)))
}

/** The dotless `ı` (U+0131), which [foldCaseForSearch] leaves as it is. */
private const val DOTLESS_I = '\u0131'

/** [c] case-folded on its own, as [normalizeForSearch] describes. */
private fun foldCaseForSearch(c: Char): Char =
    if (c == DOTLESS_I) c else c.uppercaseChar().lowercaseChar()

/**
 * Whether a term whose [normalizeForSearch] form is [normalized] matches only on word boundaries: it is ASCII
 * letters and digits, optionally several such words separated by single spaces (a phrase), with no other character.
 * Anything else — Japanese, punctuation, a leading or trailing space — matches as a substring.
 */
private fun isWordBoundedTerm(normalized: String): Boolean {
    if (normalized.isEmpty() || !normalized.first().isAsciiAlnum() || !normalized.last().isAsciiAlnum()) return false
    return normalized.indices.all { i ->
        val c = normalized[i]
        c.isAsciiAlnum() || (c == ' ' && normalized[i - 1] != ' ')
    }
}

/** [c]'s half-width form when it is full-width ASCII (U+FF01–U+FF5E), else [c] itself. */
internal fun toHalfwidthAscii(c: Char): Char =
    if (c in FULLWIDTH_ASCII_FIRST..FULLWIDTH_ASCII_LAST) (c.code - FULLWIDTH_ASCII_OFFSET).toChar() else c

/** [c]'s full-width form when it is printable ASCII other than space (U+0021–U+007E), else [c] itself. */
internal fun toFullwidthAscii(c: Char): Char =
    if (c in PRINTABLE_ASCII_NO_SPACE) (c.code + FULLWIDTH_ASCII_OFFSET).toChar() else c

/** Printable ASCII other than space (U+0021–U+007E): the characters that have a full-width form. */
internal val PRINTABLE_ASCII_NO_SPACE = '!'..'~'

private const val FULLWIDTH_ASCII_FIRST = '！'
private const val FULLWIDTH_ASCII_LAST = '～'

/** The distance from a printable ASCII character to its full-width form (`'Ａ' - 'A'`). */
private const val FULLWIDTH_ASCII_OFFSET = 0xFEE0

private fun Char.isAsciiAlnum(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

private fun isAsciiAlnumAt(text: String, index: Int): Boolean = index in text.indices && text[index].isAsciiAlnum()

private sealed interface QueryToken {
    data object Or : QueryToken

    data class TermToken(val term: SearchQuery.Term, val negated: Boolean) : QueryToken
}

private fun QueryToken?.isPositiveTerm(): Boolean = this is QueryToken.TermToken && !negated

/**
 * Space, tab, LF, VT, FF and CR — the set `\s` matched when the search split on it — plus the
 * ideographic space (U+3000), which Japanese input methods type between words.
 */
private fun Char.isQuerySeparator(): Boolean = this == ' ' || this in '\t'..'\r' || this == '\u3000'

private fun tokenize(raw: String): List<QueryToken> {
    val tokens = mutableListOf<QueryToken>()
    var i = 0
    while (i < raw.length) {
        if (raw[i].isQuerySeparator()) {
            i++
            continue
        }
        var negated = false
        if (raw[i] == '-' && i + 1 < raw.length && !raw[i + 1].isQuerySeparator()) {
            negated = true
            i++
        }
        var titleOnly = false
        val afterPrefix = i + SEARCH_TITLE_PREFIX.length
        if (raw.startsWith(SEARCH_TITLE_PREFIX, i) && afterPrefix < raw.length && !raw[afterPrefix].isQuerySeparator()) {
            titleOnly = true
            i = afterPrefix
        }
        val close = if (raw[i] == '"') raw.indexOf('"', i + 1) else -1
        val closesPhrase = close > i && (close + 1 == raw.length || raw[close + 1].isQuerySeparator())
        if (closesPhrase) {
            tokens.add(QueryToken.TermToken(SearchQuery.Term(raw.substring(i + 1, close), phrase = true, titleOnly = titleOnly), negated))
            i = close + 1
        } else {
            var end = i
            while (end < raw.length && !raw[end].isQuerySeparator()) end++
            val text = raw.substring(i, end)
            tokens.add(
                if (!negated && !titleOnly && text == SEARCH_OR_OPERATOR) {
                    QueryToken.Or
                } else {
                    QueryToken.TermToken(SearchQuery.Term(text, titleOnly = titleOnly), negated)
                },
            )
            i = end
        }
    }
    return tokens
}
