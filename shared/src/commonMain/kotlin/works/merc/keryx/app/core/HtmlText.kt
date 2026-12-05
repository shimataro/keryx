package works.merc.keryx.app.core

import com.fleeksoft.ksoup.Ksoup

/** HTML → plain-text extraction for search indexing. */
object HtmlText {
    /**
     * Converts HTML content to visible plain text.
     *
     * @param html The HTML content to convert.
     * @return The visible text with tags and attributes removed and whitespace normalized.
     */
    fun toPlainText(html: String): String = Ksoup.parse(html).text()

    /**
     * The value stored in `articles.search_text` for an article body: its visible plain text ([toPlainText]) folded
     * by [normalizeForSearch], so the search can narrow the body down in SQL with the folded term alone. Every writer
     * of `search_text` goes through this, so a refresh and a recompute after a merge store the same value.
     *
     * @param html The article's `content` (else `summary`), as stored.
     * @return The folded plain text: no ASCII upper-case letter and no full-width ASCII character remains.
     */
    fun toSearchText(html: String): String = normalizeForSearch(toPlainText(html))
}
