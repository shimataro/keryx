package works.merc.keryx.app.presentation.article

/**
 * Whether the article reader loads [nextArticleId]'s header-only document (title, feed name, date)
 * before its full document — the one decision the Compose reader (desktop / Android) and the SwiftUI
 * reader (iOS / macOS) both follow.
 *
 * A feed body can hold the engine's first paint back (a blocking `<script src>` at its top keeps
 * WebKit from painting anything, the header included, until it has run), so a web view switching to
 * another article would show nothing new until then. The header-only document has no feed content
 * and paints at once; the full document follows it.
 *
 * Only for a document of a different article than [loadedArticleId], the article whose document the
 * web view was last given (`null` for none — a view with nothing loaded is blank, so it counts as a
 * different article), and only when the next document has a body ([nextHasBody]). Never for a
 * re-render of the same article (a theme or font change, its full document replacing its own header
 * while its body loads, the same document reloaded after the web view's content process died), and
 * never for a document of no article ([nextArticleId] `null`: the "no article selected" placeholder)
 * or one without a body (the header shown while the body loads, the "no content" notice), which paint
 * at once by themselves.
 */
fun readerShowsHeaderBeforeBody(loadedArticleId: String?, nextArticleId: String?, nextHasBody: Boolean): Boolean =
    nextArticleId != null && nextHasBody && nextArticleId != loadedArticleId

/**
 * Sequences one reader web view's header-only document before its full document — see
 * [readerShowsHeaderBeforeBody] for when that applies.
 *
 * The reader tells [documentRequested] about every new document it is given; when that returns a
 * token, it loads the header-only document first and the full document once [headerFinished] accepts
 * that token — when the header has parsed, or when the reader stops waiting for it (it did not parse
 * within `READER_HEADER_PARSE_TIMEOUT_MS`, its load was given up on, its content process died), so the
 * full document is never left unloaded. Latest wins: every [documentRequested] retires the previous
 * token, so a header that finishes after another document was requested never loads the previous
 * article's full document, and a token is accepted once only, so the full document is loaded once
 * whichever signal comes first.
 *
 * Not thread-safe: use one instance from the main thread only.
 */
class ReaderHeaderBeforeBody {
    /** The article whose document the web view was last given, or `null` for none. */
    var loadedArticleId: String? = null
        private set

    private var token = 0L

    /** Whether the header-only document is loading and the full document waits for it. */
    var isAwaitingHeader: Boolean = false
        private set

    /**
     * The web view is given a new document, of [articleId] (`null` for no article), with a body or not
     * ([hasBody]). Returns the token of its header stage when the header-only document is to be loaded
     * first, or `null` to load the document directly.
     */
    fun documentRequested(articleId: String?, hasBody: Boolean): Long? {
        val headerFirst = readerShowsHeaderBeforeBody(loadedArticleId, articleId, hasBody)
        loadedArticleId = articleId
        token++
        isAwaitingHeader = headerFirst
        return if (headerFirst) token else null
    }

    /**
     * The header-only document of [token] has parsed, or the reader stopped waiting for it. Returns
     * whether to load the full document now: true once, for the current header stage only.
     */
    fun headerFinished(token: Long): Boolean {
        if (!isAwaitingHeader || token != this.token) return false
        isAwaitingHeader = false
        return true
    }
}
