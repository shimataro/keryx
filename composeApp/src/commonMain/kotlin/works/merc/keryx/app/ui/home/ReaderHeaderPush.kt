package works.merc.keryx.app.ui.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import works.merc.keryx.app.core.READER_HEADER_PAINT_TIMEOUT_MS
import works.merc.keryx.app.presentation.article.ReaderDocumentLoad
import works.merc.keryx.app.presentation.article.ReaderHeaderBeforeBody
import works.merc.keryx.app.presentation.article.ReaderLoadingIndicator
import works.merc.keryx.app.presentation.article.ReaderScrollRestoration

/**
 * Pushes the reader web view's documents, in order: for a switch to another article, its header-only
 * document first and the article's own document once that header stage is over
 * ([ReaderHeaderBeforeBody], `:shared`); for a neighbour held for the page on screen, its header-only
 * document first and the article's own document once [release]d (see [ReaderOnScreenSettlement]);
 * otherwise the document directly.
 *
 * Every push gets a generation of its own ([generation], snapshot state, so effects keyed on it
 * restart for each push and a newer push cancels the older one's checks), and its marker
 * ([readerDocumentMarker]) is unique to it. Only the latest push is remembered: asked about an older
 * generation, [document], [headerToken] and [holdToken] answer `null` and [isDocument] false.
 *
 * The article's own document is the one [scrollRestoration] is told about ([ReaderScrollRestoration.documentReplaced])
 * — when it is pushed, never at a header pushed ahead of it — so a restored position is offered to
 * that document only. [documentLoad] restarts with every push.
 *
 * @param load pushes the marked document into the web view (the navigator's `loadHtml`).
 */
internal class ReaderDocumentPusher(
    private val headerBeforeBody: ReaderHeaderBeforeBody,
    private val scrollRestoration: ReaderScrollRestoration,
    private val documentLoad: ReaderDocumentLoad,
    private val load: (markedHtml: String) -> Unit,
) {
    /** The latest push's generation; 0 before the first. */
    var generation: Int by mutableIntStateOf(0)
        private set

    /** The document the reader was last given — the article's own, even while its header is pushed. */
    var requestedHtml: String? by mutableStateOf(null)
        private set

    /**
     * The document the reader was last given, once it has itself been pushed — `null` while a header (or
     * a held neighbour's header) stands in for it. Snapshot state, read by the page on screen to tell
     * the carousel it has settled ([readerOnScreenSettled]).
     */
    var pushedDocument: String? by mutableStateOf(null)
        private set

    private var pushedHtml: String? = null
    private var pushedHeaderToken: Long? = null
    private var pushedHoldToken: Long? = null

    /** The latest hold's token; every [request] retires it, so a hold is released once at most. */
    private var holdToken = 0L
    private var isHolding = false

    /**
     * The reader is given [html], the document of [articleId] (`null` for none); [headerHtml] is the
     * same article's header-only document, given only when [html] has a body. [onScreen] is whether
     * the web view is the one on screen rather than a neighbour loaded out of sight.
     *
     * [holdUntilOnScreenSettled] is whether, out of sight, the document is to wait for the page on
     * screen ([ReaderOnScreenSettlement]): a neighbour then pushes [headerHtml] — no feed content, so
     * nothing it loads can get ahead of the page on screen — and [html] only once [release]d.
     */
    fun request(
        html: String,
        articleId: String?,
        headerHtml: String?,
        onScreen: Boolean,
        holdUntilOnScreenSettled: Boolean = false,
    ) {
        requestedHtml = html
        pushedDocument = null
        holdToken++
        isHolding = false
        val headerToken = headerBeforeBody.documentRequested(articleId, hasBody = headerHtml != null, onScreen = onScreen)
        when {
            headerToken != null && headerHtml != null -> push(headerHtml, headerToken = headerToken)
            // A document going back to a reading position (a reload after the renderer died, a restore
            // after the process died) is not held: loading late, it would still be loading when a swipe
            // brings it on screen, and the first touch there would end the restore.
            !onScreen && holdUntilOnScreenSettled && headerHtml != null &&
                !scrollRestoration.hasPositionFor(readerDocumentKey(html)) -> {
                isHolding = true
                push(headerHtml, holdToken = holdToken)
            }
            else -> pushRequested()
        }
    }

    /**
     * The hold of [holdToken] is over — the page on screen has settled, this page came on screen, or it
     * waited long enough: the requested document follows, once, and only while that hold is still the
     * current one.
     */
    fun release(holdToken: Long) {
        if (!isHolding || holdToken != this.holdToken) return
        isHolding = false
        pushRequested()
    }

    /**
     * The header stage of [headerToken] is over — its header painted, or the reader stopped waiting
     * for it (it did not paint in time, its load was given up on): the requested document follows,
     * once, and only while that stage is still the current one.
     */
    fun headerFinished(headerToken: Long) {
        if (headerBeforeBody.headerFinished(headerToken)) pushRequested()
    }

    /** The document push [generation] pushed, or `null` when it is not the latest push. */
    fun document(generation: Int): String? = pushedHtml.takeIf { generation == this.generation }

    /** The header stage token of push [generation], or `null` when it pushed the requested document itself or is not the latest. */
    fun headerToken(generation: Int): Long? = pushedHeaderToken.takeIf { generation == this.generation }

    /** The hold token of push [generation], or `null` when it was not a held neighbour's header or is not the latest. */
    fun holdToken(generation: Int): Long? = pushedHoldToken.takeIf { generation == this.generation }

    /** Whether push [generation] is the latest and pushed the requested document itself rather than a header. */
    fun isDocument(generation: Int): Boolean =
        generation == this.generation && pushedHtml != null && pushedHeaderToken == null && pushedHoldToken == null

    private fun pushRequested() {
        val html = requestedHtml ?: return
        scrollRestoration.documentReplaced(readerDocumentKey(html))
        push(html)
        pushedDocument = html
    }

    private fun push(html: String, headerToken: Long? = null, holdToken: Long? = null) {
        documentLoad.documentRequested()
        pushedHtml = html
        pushedHeaderToken = headerToken
        pushedHoldToken = holdToken
        generation++
        load(markReaderDocument(html, readerDocumentMarker(generation)))
    }
}

/**
 * Waits until the header-only document tagged [marker] has painted — at most
 * [READER_HEADER_PAINT_TIMEOUT_MS], so the article's own document is never left waiting on a header
 * that does not report (a lost load, a stalled web view, a view that went out of sight, where no
 * animation frame runs) — and returns; the caller then pushes the document itself.
 *
 * Painted, not merely parsed: the engine keeps the last painted page on screen until the next
 * document paints, so the article's own document — whose feed body can hold its first paint back —
 * pushed before the header has painted would leave the reader blank instead of showing the header.
 * The header's own script marks it painted (`wrapArticleHeaderHtml`, `:shared`); this asks the page
 * every [READER_DOCUMENT_PARSE_POLL_MS] with [READER_DOCUMENT_PAINT_PROBE], accepting only an answer
 * carrying [marker] ([isReaderDocumentPainted]), so a mark left by an older document never counts.
 *
 * The header is not the document: it never tells [indicator] anything. Meanwhile, though, the
 * indicator — whose delay started when the header was pushed — is revealed through
 * [onVisibilityChanged] once that delay has passed, so a slow header still shows it.
 *
 * @param probe evaluates [READER_DOCUMENT_PAINT_PROBE] in the page and hands its result to the
 *   callback (the web view's `evaluateJavaScript`).
 */
internal suspend fun awaitReaderHeaderPaint(
    marker: String,
    indicator: ReaderLoadingIndicator,
    probe: (onResult: (String) -> Unit) -> Unit,
    nowMillis: () -> Long,
    onVisibilityChanged: (Boolean) -> Unit,
) = coroutineScope {
    onVisibilityChanged(indicator.isVisible(nowMillis()))
    val reveal = launch {
        val wait = indicator.millisUntilVisible(nowMillis()) ?: return@launch
        delay(wait)
        onVisibilityChanged(indicator.isVisible(nowMillis()))
    }
    withTimeoutOrNull(READER_HEADER_PAINT_TIMEOUT_MS) {
        while (true) {
            val probed = CompletableDeferred<String>()
            probe { probed.complete(it) }
            if (isReaderDocumentPainted(probed.await(), marker)) break
            delay(READER_DOCUMENT_PARSE_POLL_MS)
        }
    }
    reveal.cancel()
}

/** How long [isReaderDocumentShown] waits for the web view to answer. */
private const val READER_DOCUMENT_SHOWN_PROBE_TIMEOUT_MS = 1_000L

/**
 * Whether the page on screen is the document tagged [marker], asked once with
 * [READER_DOCUMENT_KEY_PROBE] — false when the web view does not answer in time. The scroll restore
 * asks before applying a position: a header-only document pushed ahead of the article's own can
 * report having finished loading after the article's document was pushed, and its finish must not
 * spend the position meant for the article.
 *
 * @param probe evaluates [READER_DOCUMENT_KEY_PROBE] in the page and hands its result to the callback.
 */
internal suspend fun isReaderDocumentShown(marker: String, probe: (onResult: (String) -> Unit) -> Unit): Boolean {
    val probed = CompletableDeferred<String>()
    probe { probed.complete(it) }
    val result = withTimeoutOrNull(READER_DOCUMENT_SHOWN_PROBE_TIMEOUT_MS) { probed.await() } ?: return false
    return isReaderDocumentOnScreen(result, marker)
}
