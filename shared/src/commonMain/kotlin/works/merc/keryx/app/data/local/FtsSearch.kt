package works.merc.keryx.app.data.local

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.core.SEARCH_FALLBACK_RESULT_LIMIT
import works.merc.keryx.app.core.PRINTABLE_ASCII_NO_SPACE
import works.merc.keryx.app.core.SearchQuery
import works.merc.keryx.app.core.TRIGRAM_MIN_TERM_LENGTH
import works.merc.keryx.app.core.normalizeForSearch
import works.merc.keryx.app.core.parseSearchQuery
import works.merc.keryx.app.core.toFullwidthAscii
import works.merc.keryx.app.core.toHalfwidthAscii

/**
 * A single full-text search hit: the matching article id plus its title with the matched terms
 * wrapped in [MARK_START]/[MARK_END] sentinels (see [FtsSearch]). The UI turns those sentinels into
 * highlighted spans (bold + marker background); they never reach the screen as literal characters.
 */
data class FtsHit(
    val id: String,
    val titleMarked: String,
)

/**
 * A `WHERE`-clause fragment (referencing the `a` alias from [FtsSearch]'s own queries) plus the
 * values it binds, restricting search to the same row set an [ArticleFilter] would show in the
 * ordinary (non-search) article list. See [articleScopeSql].
 */
internal data class ArticleScopeSql(val clause: String, val args: List<String>)

/**
 * The scope predicate matching [scope] exactly as `ArticleRepository.watchArticles` would resolve
 * it for the same filter (`composeApp/src/commonMain/sqldelight/.../db/articles.sq`'s `watchAll` /
 * `watchStarred` / `watchByFeed` / `watchByTag` / `watchByFolder`) — including that non-JOIN
 * asymmetry: `Starred` and `Feed` do **not** check `feeds.deleted_at`, matching their own `.sq`
 * queries exactly, while `All`/`Tag`/`Folder` do. Do not "fix" that asymmetry here — it would
 * diverge search results from the plain article list for the same filter.
 *
 * Expressed as `EXISTS` (not `feed_id IN (...)`) so a folder/tag scope never binds more than one
 * parameter regardless of how many feeds it contains — relevant because this is combined with the
 * short-term `LIKE` bindings in the same query, and SQLite's bound-parameter limit is shared.
 */
// The scope's feed, tag or folder id, resolved through ks_id_remap as articles.sq's watchByFeed /
// watchByTag / watchByFolder resolve it — so a search re-run when a merge moved the selected tag or folder onto
// another id still finds the same rows. The bound value is read once into `r.v`, so the clause still
// binds exactly the one argument `args` holds.
private const val RESOLVED_TAG_ID =
    "(SELECT COALESCE((SELECT id FROM tags WHERE id = r.v), (SELECT new_id FROM ks_id_remap WHERE kind = 'tag' AND old_id = r.v), r.v) FROM (SELECT ? AS v) r)"
private const val RESOLVED_FEED_ID =
    "(SELECT COALESCE((SELECT id FROM feeds WHERE id = r.v), (SELECT new_id FROM ks_id_remap WHERE kind = 'feed' AND old_id = r.v), r.v) FROM (SELECT ? AS v) r)"
private const val RESOLVED_FOLDER_ID =
    "(SELECT COALESCE((SELECT id FROM folders WHERE id = r.v), (SELECT new_id FROM ks_id_remap WHERE kind = 'folder' AND old_id = r.v), r.v) FROM (SELECT ? AS v) r)"

internal fun articleScopeSql(scope: ArticleFilter): ArticleScopeSql = when (scope) {
    ArticleFilter.All -> ArticleScopeSql(
        clause = "EXISTS (SELECT 1 FROM feeds f WHERE f.id = a.feed_id AND f.deleted_at IS NULL)",
        args = emptyList(),
    )
    ArticleFilter.Starred -> ArticleScopeSql(clause = "a.is_starred = 1", args = emptyList())
    is ArticleFilter.Feed -> ArticleScopeSql(clause = "a.feed_id = $RESOLVED_FEED_ID", args = listOf(scope.feedId))
    is ArticleFilter.Tag -> ArticleScopeSql(
        clause = """
            EXISTS (
                SELECT 1 FROM feed_tags ft
                INNER JOIN feeds f ON f.id = ft.feed_id
                WHERE ft.feed_id = a.feed_id AND ft.tag_id = $RESOLVED_TAG_ID AND ft.deleted_at IS NULL AND f.deleted_at IS NULL
            )
        """.trimIndent(),
        args = listOf(scope.tagId),
    )
    is ArticleFilter.Folder -> ArticleScopeSql(
        clause = "EXISTS (SELECT 1 FROM feeds f WHERE f.id = a.feed_id AND f.folder_id = $RESOLVED_FOLDER_ID AND f.deleted_at IS NULL)",
        args = listOf(scope.folderId),
    )
}

/**
 * Runs a search written in the search syntax ([parseSearchQuery]) and returns the matching visible articles, with
 * the query's positive terms marked in their titles for highlighting.
 *
 * SQL only narrows the articles down to a superset of the matches; Kotlin then decides each candidate exactly with
 * [SearchQuery.matches] on its title and `search_text` folded by [normalizeForSearch]. Each term is asked of SQL as a
 * substring:
 *
 * - a term at or above [TRIGRAM_MIN_TERM_LENGTH] through the `articles_fts` trigram index, in every width form a match
 *   could take ([searchVariants]), each form quoted as an FTS5 string (a `title:` term behind the `title` column
 *   filter), so nothing the user typed is ever read as FTS5 syntax;
 * - a shorter one (the parser already dropped anything below [works.merc.keryx.app.core.SEARCH_MIN_TERM_LENGTH]), which the trigram tokenizer
 *   cannot index at all, through an escaped `LIKE`: on `title` in every width form, and on `search_text` in the
 *   folded form ([shortTermPredicate]).
 *
 * `search_text` is stored folded ([works.merc.keryx.app.core.HtmlText.toSearchText]) while the title is stored as the
 * feed wrote it, so the predicates on the body ask for the folded term alone; a row an earlier build stored unfolded
 * stays a candidate until the daily rebuild folds it ([FtsManager.UNNORMALIZED_SEARCH_TEXT_GLOB]).
 *
 * A word-bounded term (`AI`) is narrowed to word boundaries ([boundaryPredicate]), so `MAIL` alone does not make an article a candidate. An excluded
 * term is excluded in SQL only when it is not word-bounded — excluding `AI` as a substring would also drop an
 * article that only says `MAIL` — and only through `LIKE` on the live columns, never through the index: the index
 * can still hold a row's earlier text until the daily rebuild, so excluding through it could drop an article that
 * no longer contains the term. A match through `LIKE` always survives Kotlin's check, so SQL never excludes too much.
 *
 * Ordering: when the query has AND terms long enough for the index (a group of one positive term), results follow
 * the FTS5 relevance rank of those terms, joined on their `MATCH`. Otherwise they are newest first. A query whose
 * positive terms are all shorter than [TRIGRAM_MIN_TERM_LENGTH] scans `articles` without the index, so it stops at
 * [SEARCH_FALLBACK_RESULT_LIMIT] matches — counted after Kotlin's check, and within the scope, so a narrow scope (a
 * single feed) is not starved by another feed's hits. The cursor is read only that far.
 *
 * Highlighting is done in Kotlin (not via FTS5's `highlight()`), with the same folding and word boundaries as the
 * match itself.
 */
class FtsSearch(private val driver: SqlDriver) {

    /**
     * Searches articles with [rawQuery] and returns the matching visible articles, with the query's positive terms
     * marked in their titles.
     *
     * @param rawQuery The user-entered search query, in the search syntax ([parseSearchQuery]).
     * @param scope Restricts results to the same row set [scope] would show as an ordinary
     *   (non-search) article-list filter — see [articleScopeSql].
     * @return The matching article identifiers and marked titles; empty for a query with no positive term.
     */
    fun search(rawQuery: String, scope: ArticleFilter): List<FtsHit> {
        val query = parseSearchQuery(rawQuery)
        if (query.groups.isEmpty()) return emptyList()
        val sql = searchSql(query, articleScopeSql(scope))
        val positiveTerms = query.positiveTerms
        val limit = if (positiveTerms.all { !it.usesTrigramIndex }) SEARCH_FALLBACK_RESULT_LIMIT else Int.MAX_VALUE
        val hits = mutableListOf<FtsHit>()
        driver.executeQuery(
            identifier = null,
            sql = sql.sql,
            mapper = { cursor ->
                while (hits.size < limit && cursor.next().value) {
                    val id = cursor.getString(0) ?: continue
                    val title = cursor.getString(1).orEmpty()
                    // The body is read and folded only when a term that is not `title:` needs it.
                    if (query.matches(normalizeForSearch(title)) { normalizeForSearch(cursor.getString(2).orEmpty()) }) {
                        hits.add(FtsHit(id = id, titleMarked = markTerms(title, positiveTerms)))
                    }
                }
                QueryResult.Unit
            },
            parameters = sql.args.size,
            binders = { sql.args.forEachIndexed { index, arg -> bindString(index, arg) } },
        )
        return hits
    }

    companion object {
        /** Sentinel wrapping the start of a matched span in [FtsHit] markup (ASCII STX, `char(2)`). */
        const val MARK_START: Char = '\u0002'

        /** Sentinel wrapping the end of a matched span in [FtsHit] markup (ASCII ETX, `char(3)`). */
        const val MARK_END: Char = '\u0003'
    }
}

/** SQL text (a query from [searchSql], or a predicate fragment) and the values its `?` placeholders bind, in order. */
internal data class SearchSql(val sql: String, val args: List<String>)

/**
 * The most values [searchSql] binds. Well under 999, the lowest bound-parameter limit an SQLite build has had, and
 * low enough that the `OR` chains the predicates form stay far from SQLite's expression depth limit (1000). A group or
 * exclusion that would go over it is left out of the SQL — the candidates stay a superset — and Kotlin still checks
 * it.
 */
internal const val SEARCH_MAX_BOUND_PARAMETERS = 500

/**
 * The most terms [searchSql] puts into the ranking `MATCH`, keeping it far from FTS5's own expression depth limit
 * (256). Further AND terms are asked as predicates of their own instead, which ranks by the first ones only.
 */
internal const val SEARCH_MAX_RANK_TERMS = 64

/**
 * Whether [this] term is long enough for the trigram index, rather than the `LIKE` fallback: at least
 * [TRIGRAM_MIN_TERM_LENGTH] code points, as FTS5's trigram tokenizer counts — not UTF-16 units, or a 2-character term
 * outside the BMP (`😀😀`, four units) would be asked of an index that holds no token for it and find nothing.
 */
internal val SearchQuery.Term.usesTrigramIndex: Boolean get() = codePointCount(text) >= TRIGRAM_MIN_TERM_LENGTH

/** The number of Unicode code points in [text]: a low surrogate counts only when it does not follow a high one. */
internal fun codePointCount(text: String): Int =
    text.indices.count { i -> !(text[i].isLowSurrogate() && i > 0 && text[i - 1].isHighSurrogate()) }

/**
 * Builds the SQL that selects `id`, `title` and `search_text` of every visible article in [scope] that could match
 * [query] — a superset of the matches, which [FtsSearch] then checks in Kotlin — in result order. See [FtsSearch] for
 * how each term is asked.
 */
internal fun searchSql(query: SearchQuery, scope: ArticleScopeSql): SearchSql {
    val rankGroups = query.groups.indices
        .filter { query.groups[it].terms.singleOrNull()?.usesTrigramIndex == true }
        .take(SEARCH_MAX_RANK_TERMS)
        .toSet()
    val ranked = rankGroups.isNotEmpty()
    val args = mutableListOf<String>()
    val predicates = mutableListOf<String>()
    if (ranked) {
        args.add(rankGroups.joinToString(" AND ") { "(" + ftsExpression(query.groups[it].terms.single()) + ")" })
    }
    args.addAll(scope.args)
    fun addIfRoom(predicate: String, predicateArgs: List<String>) {
        if (args.size + predicateArgs.size > SEARCH_MAX_BOUND_PARAMETERS) return
        predicates.add(predicate)
        args.addAll(predicateArgs)
    }
    query.groups.forEachIndexed { index, group ->
        if (index in rankGroups) {
            // The index only says the term occurs somewhere in the article; a word-bounded one must also stand alone.
            val term = group.terms.single()
            if (term.wordBounded) {
                val boundary = boundaryPredicate(term)
                addIfRoom(boundary.sql, boundary.args)
            }
            return@forEachIndexed
        }
        val parts = group.terms.map { termPredicate(it) }
        addIfRoom(parts.joinToString(" OR ", "(", ")") { it.sql }, parts.flatMap { it.args })
    }
    for (term in query.excluded) {
        if (term.wordBounded) continue
        val like = likePredicate(term)
        addIfRoom("NOT ${like.sql}", like.args)
    }
    // Kotlin reads the body only for a term that is not `title:`, so a query of `title:` terms alone does not select it.
    val needsBody = (query.positiveTerms + query.excluded).any { !it.titleOnly }
    val sql = buildString {
        append(if (needsBody) "SELECT a.id, a.title, a.search_text\nFROM articles a\n" else "SELECT a.id, a.title, '' AS search_text\nFROM articles a\n")
        if (ranked) append("INNER JOIN articles_fts ON articles_fts.rowid = a.rowid\n")
        append("WHERE ")
        if (ranked) append("articles_fts MATCH ?\n  AND ")
        append(articleVisibleSql("a"))
        append("\n  AND ").append(scope.clause)
        for (predicate in predicates) append("\n  AND ").append(predicate)
        append(if (ranked) "\nORDER BY articles_fts.rank;" else "\nORDER BY a.published_at DESC, a.created_at DESC, a.id DESC;")
    }
    return SearchSql(sql, args)
}

/**
 * One term as a predicate on `a` and the values it binds: through the trigram index when long enough, else `LIKE`. A
 * word-bounded term is narrowed further by [boundaryPredicate], so `AI` does not pull in every `said` and `MAIL`.
 */
private fun termPredicate(term: SearchQuery.Term): SearchSql = when {
    !term.usesTrigramIndex -> if (term.wordBounded) boundaryPredicate(term) else shortTermPredicate(term)
    !term.wordBounded -> SearchSql("a.rowid IN (SELECT rowid FROM articles_fts WHERE articles_fts MATCH ?)", listOf(ftsExpression(term)))
    else -> {
        val boundary = boundaryPredicate(term)
        SearchSql(
            "(a.rowid IN (SELECT rowid FROM articles_fts WHERE articles_fts MATCH ?) AND ${boundary.sql})",
            listOf(ftsExpression(term)) + boundary.args,
        )
    }
}

/**
 * The predicate that keeps a row whose `search_text` an earlier build stored unfolded
 * ([FtsManager.UNNORMALIZED_SEARCH_TEXT_GLOB]) a candidate whatever its body says: the predicates on the body ask for
 * the folded term alone, which such a row may not spell. The daily rebuild folds it.
 */
private val UNNORMALIZED_BODY_SQL: String by lazy { "a.search_text GLOB '${FtsManager.UNNORMALIZED_SEARCH_TEXT_GLOB}'" }

/**
 * For a word-bounded [term] (ASCII letters, digits and single spaces only), a predicate that holds for every article
 * Kotlin could accept it in: the column is the term, starts with it, ends with it or holds it, each time with a
 * character that is not an ASCII letter or digit next to it (`GLOB`, whose patterns the term's metacharacter-free text
 * keeps literal).
 *
 * - The title is stored as the feed wrote it, so it is lower-cased first, and a title holding a character that folds
 *   to an ASCII letter or digit ([TITLE_ASCII_FOLDING_GLOB]: full-width ASCII letters and digits, and the few others
 *   such as `İ`, the Kelvin sign and `ſ`) stays a candidate: it may spell the term in a form — full-width in any case
 *   mix, or with such a letter — that the half-width patterns on SQLite's `lower()`, which folds ASCII letters only,
 *   cannot see. Such a neighbour counts as a boundary here though Kotlin folds it into a letter; that only keeps more
 *   candidates, never fewer. Full-width punctuation alone needs no such fallback, since it folds into ASCII
 *   punctuation, which the patterns already take as a boundary.
 * - `search_text` is stored folded ([works.merc.keryx.app.core.HtmlText.toSearchText]), so the patterns are exact on
 *   it as it is; only a row an earlier build stored unfolded is kept regardless ([UNNORMALIZED_BODY_SQL]).
 */
private fun boundaryPredicate(term: SearchQuery.Term): SearchSql {
    val t = term.normalized
    fun patterns(column: String) =
        "$column = ? OR $column GLOB ? OR $column GLOB ? OR $column GLOB ?" to listOf(t, "$t[^a-z0-9]*", "*[^a-z0-9]$t", "*[^a-z0-9]$t[^a-z0-9]*")
    val (titleSql, titleArgs) = patterns("lower(a.title)")
    val clauses = mutableListOf(titleSql, "a.title GLOB '$TITLE_ASCII_FOLDING_GLOB'")
    val args = titleArgs.toMutableList()
    if (!term.titleOnly) {
        val (bodySql, bodyArgs) = patterns("a.search_text")
        clauses += bodySql
        clauses += UNNORMALIZED_BODY_SQL
        args += bodyArgs
    }
    return SearchSql(clauses.joinToString(" OR ", "(", ")"), args)
}

/**
 * The characters of the Basic Multilingual Plane, other than ASCII and full-width ASCII, that
 * [works.merc.keryx.app.core.normalizeForSearch] folds into an ASCII letter or digit — `İ` (U+0130), the Kelvin sign
 * (U+212A) and `ſ` (U+017F). Derived from the fold itself, once, so it can never fall out of step with it. None of them
 * is a `GLOB` metacharacter (they are not ASCII), so they go into a character class as they are.
 */
internal val TITLE_ASCII_FOLDING_CHARS: String by lazy {
    buildString {
        for (code in 0x80..0xFFFF) {
            val c = code.toChar()
            if (c.isSurrogate() || c in '\uFF01'..'\uFF5E') continue
            val folded = normalizeForSearch(c.toString()).single()
            if (folded in 'a'..'z' || folded in '0'..'9') append(c)
        }
    }
}

/**
 * A `GLOB` pattern holding for text with a character that folds into an ASCII letter or digit: a full-width ASCII
 * letter or digit (Ａ–Ｚ, ａ–ｚ, ０–９), or one of [TITLE_ASCII_FOLDING_CHARS].
 */
private val TITLE_ASCII_FOLDING_GLOB: String by lazy {
    "*[\uFF21-\uFF3A\uFF41-\uFF5A\uFF10-\uFF19$TITLE_ASCII_FOLDING_CHARS]*"
}

/**
 * A short (below [TRIGRAM_MIN_TERM_LENGTH]) positive [term] that is not word-bounded, as escaped `LIKE`s: on `a.title`
 * in every [searchVariants] form, since the title is stored as the feed wrote it; and, unless it is a `title:` term, on
 * `a.search_text` in every [shortTermBodyForms] form. A row an earlier build stored unfolded stays a candidate
 * ([UNNORMALIZED_BODY_SQL]).
 */
private fun shortTermPredicate(term: SearchQuery.Term): SearchSql {
    val title = likeOn(listOf("a.title"), searchVariants(term.text))
    if (term.titleOnly) return title
    val body = likeOn(listOf("a.search_text"), shortTermBodyForms(term))
    return SearchSql("(${title.sql} OR ${body.sql} OR $UNNORMALIZED_BODY_SQL)", title.args + body.args)
}

/**
 * The forms a short [term] is asked of `a.search_text` in: every combination, position by position over the term with
 * its width folded, of the character as typed, its lower case, its upper case and its folded form
 * ([works.merc.keryx.app.core.normalizeForSearch]) — distinct. The folded term (how the body is stored,
 * [works.merc.keryx.app.core.HtmlText.toSearchText]) is one of them. The others are for a row an earlier build stored
 * unfolded that [UNNORMALIZED_BODY_SQL] does not recognize: that check sees ASCII capitals, full-width ASCII and the
 * characters these case forms cannot reach ([FtsManager.UNNORMALIZED_SEARCH_TEXT_CHARS]: the Kelvin sign, `ſ`, `İ`, …),
 * so the rows it leaves are those whose only unfolded characters are capitals the case forms do reach (Cyrillic, `É`),
 * which keep their earlier value, and `LIKE` folds the case of ASCII letters only. Asking every case of each position
 * finds such a row whatever case the term is typed in. A short term has at most two code points, so this stays at most
 * 16 forms.
 */
internal fun shortTermBodyForms(term: SearchQuery.Term): List<String> {
    val half = term.text.map(::toHalfwidthAscii)
    val folded = term.normalized
    var forms = listOf("")
    half.forEachIndexed { index, c ->
        val choices = listOf(c, c.lowercaseChar(), c.uppercaseChar(), folded[index]).distinct()
        forms = forms.flatMap { prefix -> choices.map { prefix + it } }
    }
    return forms.distinct()
}

/**
 * [term] as an FTS5 query: each of its [searchVariants], and its folded form ([SearchQuery.Term.normalized]), as a
 * quoted FTS5 string (embedded quotes doubled), ORed, each behind the `title` column filter for a `title:` term.
 * Quoting keeps every character literal — `OR`, `-`, `*`, `:` and quotes the user typed are never FTS5 syntax — and
 * the trigram tokenizer matches a quoted string as a case-insensitive substring. The folded form is there because the
 * body is indexed folded ([works.merc.keryx.app.core.HtmlText.toSearchText]) and the tokenizer's case folding differs
 * from Kotlin's for a few letters: `İstanbul` is stored as `istanbul`, which the tokenizer never derives from `İ`.
 */
internal fun ftsExpression(term: SearchQuery.Term): String =
    (searchVariants(term.text) + term.normalized).distinct().joinToString(" OR ") { variant ->
        val quoted = "\"" + variant.replace("\"", "\"\"") + "\""
        if (term.titleOnly) "title : $quoted" else quoted
    }

/**
 * [term] as escaped `LIKE` patterns on `a.title` (and `a.search_text`, unless it is a `title:` term), one per column
 * and [searchVariants] form, ORed and parenthesized, plus the values they bind in placeholder order. Used to exclude a
 * term: a row matching any form contains the term to Kotlin too, folded `search_text` or not, so excluding it in SQL
 * never drops a row Kotlin would keep.
 */
private fun likePredicate(term: SearchQuery.Term): SearchSql =
    likeOn(if (term.titleOnly) listOf("a.title") else listOf("a.title", "a.search_text"), searchVariants(term.text))

/** Escaped `LIKE` patterns for each of [forms] on each of [columns], ORed and parenthesized, plus the values they bind. */
private fun likeOn(columns: List<String>, forms: List<String>): SearchSql {
    val clause = forms.flatMap { columns.map { column -> "$column LIKE ? ESCAPE '\\'" } }.joinToString(" OR ", "(", ")")
    val args = forms.flatMap { form -> columns.map { "%" + escapeLikePattern(form) + "%" } }
    return SearchSql(clause, args)
}

/**
 * The forms of [text] SQL is asked for, so that its full-width counterpart is found as well: [text] with full-width
 * ASCII made half-width, and — when it holds any printable ASCII — that form made full-width as typed, in lower case
 * and in upper case (only ASCII letters change case). `LIKE` folds the case of ASCII letters only, so a 2-character
 * term finds full-width text written all in one case. In a title — `search_text` is stored folded, so its predicates
 * need only the folded form — text that mixes widths within one term, or mixed-case full-width text under `LIKE`, is
 * not found; that is a documented limitation.
 */
internal fun searchVariants(text: String): List<String> {
    val half = text.map(::toHalfwidthAscii).joinToString("")
    if (half.none { it in PRINTABLE_ASCII_NO_SPACE }) return listOf(half)
    fun fullwidth(caseOf: (Char) -> Char) = half.map { toFullwidthAscii(if (it in PRINTABLE_ASCII_NO_SPACE) caseOf(it) else it) }.joinToString("")
    return listOf(half, fullwidth { it }, fullwidth { it.lowercaseChar() }, fullwidth { it.uppercaseChar() }).distinct()
}

/** Escapes `\`, `%`, and `_` with a leading `\` so [term] is safe inside a `LIKE ... ESCAPE '\\'` pattern. */
internal fun escapeLikePattern(term: String): String =
    term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

/**
 * Wraps every occurrence of any of [terms] in [text] with [FtsSearch.MARK_START]/[FtsSearch.MARK_END], found the way
 * the search matches them ([SearchQuery.Term.occurrencesIn]: case- and width-insensitive, word-bounded where the term
 * is). Callers pass the query's positive terms only, so an excluded term is never highlighted. Overlapping matches
 * (e.g. a long term and a short term that occurs inside it) are merged into their union before markers are inserted —
 * the consumer ([works.merc.keryx.app.ui.home.markedToAnnotatedString]) is a flat toggle, not a stack, so emitting
 * raw overlapping START/END pairs would close the highlight early partway through a longer match. Adjacent
 * (non-overlapping) matches are left as separate marked spans, same as FTS5's own `highlight()` did.
 */
internal fun markTerms(text: String, terms: List<SearchQuery.Term>): String {
    val normalized = normalizeForSearch(text)
    val ranges = terms.flatMapTo(mutableListOf()) { it.occurrencesIn(normalized) }
    if (ranges.isEmpty()) return text
    ranges.sortBy { it.first }
    val merged = mutableListOf<IntRange>()
    for (range in ranges) {
        val last = merged.lastOrNull()
        if (last != null && range.first <= last.last) {
            if (range.last > last.last) merged[merged.lastIndex] = last.first..range.last
        } else {
            merged.add(range)
        }
    }

    return buildString {
        var cursor = 0
        for (range in merged) {
            append(text, cursor, range.first)
            append(FtsSearch.MARK_START)
            append(text, range.first, range.last + 1)
            append(FtsSearch.MARK_END)
            cursor = range.last + 1
        }
        append(text, cursor, text.length)
    }
}
