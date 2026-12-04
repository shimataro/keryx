package works.merc.keryx.app.presentation.article

import works.merc.keryx.app.core.READER_LOADING_INDICATOR_DELAY_MS

/**
 * Whether the article reader shows its loading indicator: only while a load is in flight
 * ([loadStartedAtMillis] non-null) whose document either has not finished parsing ([parsed] —
 * `document.readyState` past `"loading"`, i.e. `DOMContentLoaded`; images still loading do not count) or
 * still waits for its article's body ([bodyPending] — a header-only document, or no document at all,
 * standing in for a body whose lookup has not ended), and only once that load started at least
 * [READER_LOADING_INDICATOR_DELAY_MS] ago, so a fast load never flashes the bar. `null` for
 * [loadStartedAtMillis] means no load is in flight.
 */
fun isReaderLoadingIndicatorVisible(
    loadStartedAtMillis: Long?,
    parsed: Boolean,
    nowMillis: Long,
    bodyPending: Boolean = false,
): Boolean =
    loadStartedAtMillis != null && (!parsed || bodyPending) &&
        nowMillis - loadStartedAtMillis >= READER_LOADING_INDICATOR_DELAY_MS

/**
 * Tracks the article reader's current document for its loading indicator — the one rule the Compose
 * reader (desktop / Android) and the SwiftUI reader (iOS / macOS) both follow (see
 * [isReaderLoadingIndicatorVisible] for when the bar shows).
 *
 * Latest wins: [documentRequested] hands out a token for each new document, and only a signal carrying
 * the current token is accepted ([documentParsed], [documentAbandoned], [bodyPendingChanged]). A late
 * "parsed" signal from a previous document — its probe answered, or its message arrived, after the next
 * document was requested — can never hide the bar for the new one.
 *
 * Whether the document has parsed and whether it still waits for its body are tracked separately: a
 * document shown while its article's body is still on its way (the header alone, or — in the iOS pager
 * — no document at all) keeps the bar up after it has parsed, until the body's own document replaces it
 * or the body is known not to come ([bodyPendingChanged] to false). The body's document, requested for
 * the same article, takes over the load's start time, so the bar's delay is not started over.
 *
 * Times are monotonic milliseconds from the caller's own clock. Not thread-safe: use one instance from
 * the main thread only.
 */
class ReaderLoadingIndicator {
    private var token = 0L
    private var loadStartedAtMillis: Long? = null
    private var parsed = false
    private var articleId: String? = null
    private var bodyPending = false

    /** Whether a load is in flight whose document has not finished parsing yet. */
    val isAwaitingParse: Boolean
        get() = loadStartedAtMillis != null && !parsed

    /**
     * A new document starts loading at [nowMillis]. Returns the token its signals must carry.
     *
     * @param articleId The article the document shows, or `null` for none (the placeholder).
     * @param bodyPending Whether the document stands in for a body still on its way. When the previous
     *   document did so for the same (non-null) [articleId] and its load is still in flight, this
     *   document keeps that load's start time rather than starting the delay over.
     */
    fun documentRequested(nowMillis: Long, articleId: String? = null, bodyPending: Boolean = false): Long {
        val startedAt = loadStartedAtMillis
        val carriesOver = articleId != null && articleId == this.articleId && this.bodyPending && startedAt != null
        token++
        loadStartedAtMillis = if (carriesOver) startedAt else nowMillis
        parsed = false
        this.articleId = articleId
        this.bodyPending = bodyPending
        return token
    }

    /**
     * The document of [token] has finished parsing. Returns whether the signal was accepted — false
     * when [token] is not the current document's (a newer one was requested since) or nothing is
     * loading.
     */
    fun documentParsed(token: Long): Boolean {
        if (token != this.token || loadStartedAtMillis == null) return false
        parsed = true
        return true
    }

    /**
     * The reader stopped waiting for the document of [token] (its load was lost and will not be
     * retried): nothing is loading any more, so the bar goes. Ignored for any other token.
     */
    fun documentAbandoned(token: Long) {
        if (token != this.token) return
        loadStartedAtMillis = null
    }

    /**
     * Whether the document of [token] still waits for its article's body changed at [nowMillis], with
     * the document itself unchanged: to false once the body is known not to come (its lookup failed or
     * found no visible row) — the bar then goes as soon as the document has parsed; to true when the
     * body is asked for again (the article selected again after a failed lookup) — the bar's delay then
     * starts over from [nowMillis]. Ignored for any other token, when nothing is loading, and when the
     * value does not change.
     */
    fun bodyPendingChanged(token: Long, bodyPending: Boolean, nowMillis: Long) {
        if (token != this.token || loadStartedAtMillis == null || bodyPending == this.bodyPending) return
        this.bodyPending = bodyPending
        if (bodyPending) loadStartedAtMillis = nowMillis
    }

    /** Whether the loading indicator shows at [nowMillis]. */
    fun isVisible(nowMillis: Long): Boolean =
        isReaderLoadingIndicatorVisible(loadStartedAtMillis, parsed, nowMillis, bodyPending)

    /**
     * How long from [nowMillis] until the bar becomes visible, while the current document is still
     * unparsed or still waits for its body: 0 once it is already due, `null` when nothing is waiting.
     */
    fun millisUntilVisible(nowMillis: Long): Long? {
        val startedAt = loadStartedAtMillis ?: return null
        if (parsed && !bodyPending) return null
        return (startedAt + READER_LOADING_INDICATOR_DELAY_MS - nowMillis).coerceAtLeast(0)
    }
}
