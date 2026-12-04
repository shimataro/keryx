package works.merc.keryx.app.presentation.article

import works.merc.keryx.app.core.READER_LOADING_INDICATOR_DELAY_MS

/**
 * Whether the article reader shows its loading indicator: only while the current document has not
 * finished parsing ([parsed] — `document.readyState` past `"loading"`, i.e. `DOMContentLoaded`; images
 * still loading do not count) and its load started ([loadStartedAtMillis]) at least
 * [READER_LOADING_INDICATOR_DELAY_MS] ago, so a fast load never flashes the bar. `null` for
 * [loadStartedAtMillis] means no load is in flight.
 */
fun isReaderLoadingIndicatorVisible(loadStartedAtMillis: Long?, parsed: Boolean, nowMillis: Long): Boolean =
    loadStartedAtMillis != null && !parsed && nowMillis - loadStartedAtMillis >= READER_LOADING_INDICATOR_DELAY_MS

/**
 * Tracks the article reader's current document for its loading indicator — the one rule the Compose
 * reader (desktop / Android) and the SwiftUI reader (iOS / macOS) both follow (see
 * [isReaderLoadingIndicatorVisible] for when the bar shows).
 *
 * Latest wins: [documentRequested] hands out a token for each new document, and only a signal carrying
 * the current token is accepted ([documentParsed], [documentAbandoned]). A late "parsed" signal from a
 * previous document — its probe answered, or its message arrived, after the next document was
 * requested — can never hide the bar for the new one.
 *
 * Times are monotonic milliseconds from the caller's own clock. Not thread-safe: use one instance from
 * the main thread only.
 */
class ReaderLoadingIndicator {
    private var token = 0L
    private var loadStartedAtMillis: Long? = null
    private var parsed = false

    /** Whether a load is in flight whose document has not finished parsing yet. */
    val isAwaitingParse: Boolean
        get() = loadStartedAtMillis != null && !parsed

    /** A new document starts loading at [nowMillis]. Returns the token its signals must carry. */
    fun documentRequested(nowMillis: Long): Long {
        token++
        loadStartedAtMillis = nowMillis
        parsed = false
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

    /** Whether the loading indicator shows at [nowMillis]. */
    fun isVisible(nowMillis: Long): Boolean = isReaderLoadingIndicatorVisible(loadStartedAtMillis, parsed, nowMillis)

    /**
     * How long from [nowMillis] until the bar becomes visible, if the current document is still
     * unparsed then: 0 once it is already due, `null` when nothing is waiting to be parsed.
     */
    fun millisUntilVisible(nowMillis: Long): Long? {
        val startedAt = loadStartedAtMillis ?: return null
        if (parsed) return null
        return (startedAt + READER_LOADING_INDICATOR_DELAY_MS - nowMillis).coerceAtLeast(0)
    }
}
