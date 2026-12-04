package works.merc.keryx.app.ui.home

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.READER_HEADER_PAINT_TIMEOUT_MS
import works.merc.keryx.app.core.READER_LOADING_INDICATOR_DELAY_MS
import works.merc.keryx.app.presentation.article.READER_PAINTED_ATTRIBUTE
import works.merc.keryx.app.presentation.article.ReaderDocumentLoad
import works.merc.keryx.app.presentation.article.ReaderHeaderBeforeBody
import works.merc.keryx.app.presentation.article.ReaderLoadingIndicator
import works.merc.keryx.app.presentation.article.ReaderScrollRestoration
import works.merc.keryx.app.presentation.article.SavedReaderScroll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Compose reader's header-before-body sequencing: which documents [ReaderDocumentPusher] pushes,
 * in which order, under every interleaving of a header's end with a newer request; and
 * [awaitReaderHeaderPaint], driven with a fake page in virtual time.
 */
class ReaderHeaderPushTest {
    private class Harness(restored: SavedReaderScroll? = null) {
        val headerBeforeBody = ReaderHeaderBeforeBody()
        val scrollRestoration = ReaderScrollRestoration(restored)
        val documentLoad = ReaderDocumentLoad()
        /** Every document pushed into the web view, marked, in order. */
        val loads = mutableListOf<String>()
        val pusher = ReaderDocumentPusher(headerBeforeBody, scrollRestoration, documentLoad, load = { loads += it })

        fun lastLoad(): String = loads.last()
    }

    private val headerA = "<html><head></head><body>HEADER-A</body></html>"
    private val fullA = "<html><head></head><body>HEADER-A FULL-A</body></html>"
    private val headerB = "<html><head></head><body>HEADER-B</body></html>"
    private val fullB = "<html><head></head><body>HEADER-B FULL-B</body></html>"

    @Test
    fun anotherArticlePushesItsHeaderFirstThenTheDocument() {
        val h = Harness()
        h.pusher.request(fullA, articleId = "a", headerHtml = headerA, onScreen = true)

        assertEquals(1, h.pusher.generation)
        assertEquals(markReaderDocument(headerA, readerDocumentMarker(1)), h.lastLoad())
        val token = assertNotNull(h.pusher.headerToken(1))
        assertFalse(h.pusher.isDocument(1))
        // The document the reader was given is the article's own, even while its header is pushed.
        assertEquals(fullA, h.pusher.requestedHtml)

        h.pusher.headerFinished(token)

        assertEquals(2, h.pusher.generation)
        assertEquals(markReaderDocument(fullA, readerDocumentMarker(2)), h.lastLoad())
        assertNull(h.pusher.headerToken(2))
        assertTrue(h.pusher.isDocument(2))
        assertEquals(2, h.loads.size)
    }

    /** The parse signal and the timeout (or the load check giving up) can both end the stage. */
    @Test
    fun theDocumentIsPushedOnceWhicheverEndComesFirst() {
        val h = Harness()
        h.pusher.request(fullA, articleId = "a", headerHtml = headerA, onScreen = true)
        val token = assertNotNull(h.pusher.headerToken(1))

        h.pusher.headerFinished(token)
        h.pusher.headerFinished(token)

        assertEquals(2, h.loads.size)
        assertEquals(2, h.pusher.generation)
    }

    /** Another article selected while the first one's header is out: the first one's document never loads. */
    @Test
    fun aStaleHeaderEndNeverPushesThePreviousArticle() {
        val h = Harness()
        h.pusher.request(fullA, articleId = "a", headerHtml = headerA, onScreen = true)
        val tokenA = assertNotNull(h.pusher.headerToken(1))
        h.pusher.request(fullB, articleId = "b", headerHtml = headerB, onScreen = true)
        val tokenB = assertNotNull(h.pusher.headerToken(2))

        // "a"'s header reports after "b" was requested.
        h.pusher.headerFinished(tokenA)
        assertEquals(2, h.pusher.generation)
        assertFalse(h.loads.any { "FULL-A" in it })

        h.pusher.headerFinished(tokenB)
        assertEquals(markReaderDocument(fullB, readerDocumentMarker(3)), h.lastLoad())
    }

    /**
     * A view out of sight (a carousel neighbour) never paints its header, so it pushes the article's
     * document directly — and once on screen, the same article is no switch: nothing is pushed first.
     */
    @Test
    fun aViewOutOfSightPushesTheDocumentDirectly() {
        val h = Harness()
        h.pusher.request(fullA, articleId = "a", headerHtml = headerA, onScreen = false)
        assertTrue(h.pusher.isDocument(1))
        assertEquals(markReaderDocument(fullA, readerDocumentMarker(1)), h.lastLoad())

        h.pusher.request("$fullA<!-- dark -->", articleId = "a", headerHtml = headerA, onScreen = true)
        assertTrue(h.pusher.isDocument(2))
        assertEquals(2, h.loads.size)
    }

    /** A theme or font change of the same article while its header is out: pushed directly, and kept. */
    @Test
    fun aReRenderDuringTheHeaderStageIsPushedDirectlyAndNotReplaced() {
        val h = Harness()
        h.pusher.request(fullA, articleId = "a", headerHtml = headerA, onScreen = true)
        val token = assertNotNull(h.pusher.headerToken(1))
        val darkFullA = "$fullA<!-- dark -->"

        h.pusher.request(darkFullA, articleId = "a", headerHtml = "$headerA<!-- dark -->", onScreen = true)
        assertEquals(markReaderDocument(darkFullA, readerDocumentMarker(2)), h.lastLoad())
        assertTrue(h.pusher.isDocument(2))

        h.pusher.headerFinished(token)
        assertEquals(2, h.loads.size)
    }

    @Test
    fun theSameArticleAgainIsPushedDirectly() {
        val h = Harness()
        h.pusher.request(fullA, articleId = "a", headerHtml = headerA, onScreen = true)
        h.pusher.headerFinished(assertNotNull(h.pusher.headerToken(1)))

        h.pusher.request("$fullA<!-- larger -->", articleId = "a", headerHtml = headerA, onScreen = true)
        assertTrue(h.pusher.isDocument(3))
        assertEquals(3, h.loads.size)
    }

    @Test
    fun aDocumentWithoutABodyIsPushedDirectly() {
        val h = Harness()
        // The header shown while the body loads, then the placeholder.
        h.pusher.request(headerA, articleId = "a", headerHtml = null, onScreen = true)
        assertTrue(h.pusher.isDocument(1))
        h.pusher.request("<html><head></head><body>PLACEHOLDER</body></html>", articleId = null, headerHtml = null, onScreen = true)
        assertTrue(h.pusher.isDocument(2))
        // After the placeholder, the article is another article again: its header goes first.
        h.pusher.request(fullA, articleId = "a", headerHtml = headerA, onScreen = true)
        assertFalse(h.pusher.isDocument(3))
    }

    @Test
    fun theFullDocumentAfterItsOwnBodylessHeaderIsPushedDirectly() {
        val h = Harness()
        h.pusher.request(headerA, articleId = "a", headerHtml = null, onScreen = true)
        h.pusher.request(fullA, articleId = "a", headerHtml = headerA, onScreen = true)
        assertTrue(h.pusher.isDocument(2))
        assertEquals(2, h.loads.size)
    }

    /**
     * A position restored after the process was killed is for the article's own document: the header
     * pushed ahead of it neither spends nor withdraws the offer.
     */
    @Test
    fun aRestoredPositionWaitsForTheDocumentNotItsHeader() {
        val h = Harness(restored = SavedReaderScroll(readerDocumentKey(fullA), 0.5))
        h.pusher.request(fullA, articleId = "a", headerHtml = headerA, onScreen = true)
        // The header finished loading: nothing to restore on it.
        assertNull(h.scrollRestoration.documentFinished(nowMillis = 0, reapplyOnGrowth = true))

        h.pusher.headerFinished(assertNotNull(h.pusher.headerToken(1)))
        assertEquals(0.5, h.scrollRestoration.documentFinished(nowMillis = 0, reapplyOnGrowth = true))
    }

    @Test
    fun everyPushRestartsTheLoadCheck() {
        val h = Harness()
        h.pusher.request(fullA, articleId = "a", headerHtml = headerA, onScreen = true)
        assertTrue(h.documentLoad.isPending)
        h.documentLoad.documentConfirmed()
        h.pusher.headerFinished(assertNotNull(h.pusher.headerToken(1)))
        assertTrue(h.documentLoad.isPending)
    }

    @Test
    fun anOlderGenerationAnswersNothing() {
        val h = Harness()
        h.pusher.request(fullA, articleId = "a", headerHtml = headerA, onScreen = true)
        h.pusher.headerFinished(assertNotNull(h.pusher.headerToken(1)))
        assertNull(h.pusher.document(1))
        assertNull(h.pusher.headerToken(1))
        assertFalse(h.pusher.isDocument(1))
        assertEquals(fullA, h.pusher.document(2))
    }

    /** The page's answers, in order; the last one repeats. */
    private class FakePage(vararg answers: String) {
        private val answers = answers.toMutableList()
        var probes = 0
        fun probe(onResult: (String) -> Unit) {
            onResult(answers[minOf(probes, answers.lastIndex)])
            probes++
        }

        /** From probe [index] on, the page answers [answer]. */
        fun answerFrom(index: Int, answer: String) {
            while (answers.size > index) answers.removeAt(answers.lastIndex)
            while (answers.size < index) answers += answers.last()
            answers += answer
        }
    }

    private val headerMarker = readerDocumentMarker(1)

    private fun TestScope.awaitHeader(
        indicator: ReaderLoadingIndicator,
        page: FakePage,
        visibility: MutableList<Boolean>,
        onDone: () -> Unit,
    ) = launch {
        awaitReaderHeaderPaint(
            marker = headerMarker,
            indicator = indicator,
            probe = page::probe,
            nowMillis = { currentTime },
            onVisibilityChanged = { visibility += it },
        )
        onDone()
    }

    @Test
    fun theHeaderStageEndsOnceTheHeaderHasPainted() = runTest {
        val indicator = ReaderLoadingIndicator()
        indicator.documentRequested(currentTime)
        var done = false
        // The previous document answers first (painted, but not the header), then the header while it
        // has parsed but not painted yet, then painted.
        val page = FakePage("\"${readerDocumentMarker(0)}|painted\"", "\"$headerMarker|\"", "\"$headerMarker|painted\"")

        awaitHeader(indicator, page, mutableListOf()) { done = true }
        advanceTimeBy(READER_DOCUMENT_PARSE_POLL_MS + 1)
        runCurrent()
        assertFalse(done)
        advanceTimeBy(READER_DOCUMENT_PARSE_POLL_MS)
        runCurrent()

        assertTrue(done)
        assertEquals(3, page.probes)
        // The header is not the document: the indicator still waits for the document.
        assertTrue(indicator.isAwaitingParse)
    }

    /**
     * A header that has parsed but never paints — a view out of sight, where no animation frame runs —
     * ends at the timeout, not at its parse.
     */
    @Test
    fun aHeaderThatNeverPaintsEndsAtTheTimeout() = runTest {
        val indicator = ReaderLoadingIndicator()
        indicator.documentRequested(currentTime)
        var doneAt: Long? = null
        val page = FakePage("\"$headerMarker|\"")

        awaitHeader(indicator, page, mutableListOf()) { doneAt = currentTime }
        advanceTimeBy(READER_HEADER_PAINT_TIMEOUT_MS - 1)
        runCurrent()
        assertNull(doneAt)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(READER_HEADER_PAINT_TIMEOUT_MS, doneAt)
    }

    /** A web view that never answers the probe still ends the stage at the timeout. */
    @Test
    fun aSilentWebViewEndsAtTheTimeout() = runTest {
        val indicator = ReaderLoadingIndicator()
        indicator.documentRequested(currentTime)
        var done = false
        launch {
            awaitReaderHeaderPaint(
                marker = headerMarker,
                indicator = indicator,
                probe = { },
                nowMillis = { currentTime },
                onVisibilityChanged = { },
            )
            done = true
        }
        advanceTimeBy(READER_HEADER_PAINT_TIMEOUT_MS + 1)
        runCurrent()
        assertTrue(done)
    }

    /** The indicator's delay runs from the header push: a slow header shows it, and its paint never hides it. */
    @Test
    fun aSlowHeaderShowsTheIndicatorAndItsPaintLeavesItUp() = runTest {
        val indicator = ReaderLoadingIndicator()
        indicator.documentRequested(currentTime)
        val visibility = mutableListOf<Boolean>()
        val polls = ((READER_LOADING_INDICATOR_DELAY_MS / READER_DOCUMENT_PARSE_POLL_MS) + 2).toInt()
        val page = FakePage(*Array(polls) { "\"$headerMarker|\"" }, "\"$headerMarker|painted\"")
        var done = false

        awaitHeader(indicator, page, visibility) { done = true }
        advanceTimeBy(READER_LOADING_INDICATOR_DELAY_MS + 1)
        runCurrent()
        assertTrue(visibility.last())
        advanceTimeBy(READER_DOCUMENT_PARSE_POLL_MS * (polls + 1))
        runCurrent()

        assertTrue(done)
        assertTrue(visibility.last())
        assertTrue(indicator.isVisible(currentTime))
    }

    /**
     * The whole flow as the reader web view runs it: the header stage's end pushes the document, whose
     * own parse then hides the indicator — the indicator's delay counted from the header push.
     */
    @Test
    fun theDocumentsParseHidesTheIndicatorStartedAtTheHeader() = runTest {
        val h = Harness()
        val indicator = ReaderLoadingIndicator()
        val token = indicator.documentRequested(currentTime)
        h.pusher.request(fullA, articleId = "a", headerHtml = headerA, onScreen = true)
        val headerToken = assertNotNull(h.pusher.headerToken(1))
        val documentMarker = readerDocumentMarker(2)
        val visibility = mutableListOf<Boolean>()
        // The header paints at once; the document takes long enough for the indicator to show.
        val polls = ((READER_LOADING_INDICATOR_DELAY_MS / READER_DOCUMENT_PARSE_POLL_MS) + 2).toInt()
        val page = FakePage(
            "\"$headerMarker|painted\"",
            *Array(polls) { "\"$documentMarker|loading\"" },
            "\"$documentMarker|interactive\"",
        )

        launch {
            awaitReaderHeaderPaint(headerMarker, indicator, page::probe, { currentTime }, { visibility += it })
            h.pusher.headerFinished(headerToken)
            trackReaderDocumentParse(token, documentMarker, indicator, page::probe, { currentTime }, { visibility += it })
        }
        runCurrent()
        assertTrue(h.pusher.isDocument(2))
        assertTrue(indicator.isAwaitingParse)
        advanceTimeBy(READER_LOADING_INDICATOR_DELAY_MS + 1)
        runCurrent()
        assertTrue(visibility.last())
        advanceTimeBy(READER_DOCUMENT_PARSE_POLL_MS * (polls + 2))
        runCurrent()
        assertFalse(visibility.last())
        assertFalse(indicator.isAwaitingParse)
    }

    /**
     * A header's paint reported after another article was selected: the wait for it returns (its
     * effect raced the newer push), but the stale stage's end pushes nothing — the newer stage's token
     * decides.
     */
    @Test
    fun aStalePaintAfterAnArticleSwitchNeverPushesThePreviousArticle() = runTest {
        val h = Harness()
        val indicator = ReaderLoadingIndicator()
        indicator.documentRequested(currentTime)
        h.pusher.request(fullA, articleId = "a", headerHtml = headerA, onScreen = true)
        val tokenA = assertNotNull(h.pusher.headerToken(1))
        val page = FakePage("\"$headerMarker|\"")
        val waitA = launch {
            awaitReaderHeaderPaint(headerMarker, indicator, page::probe, { currentTime }, { })
            h.pusher.headerFinished(tokenA)
        }
        runCurrent()

        // "b" is selected while "a"'s header has parsed but not painted yet.
        h.pusher.request(fullB, articleId = "b", headerHtml = headerB, onScreen = true)
        val tokenB = assertNotNull(h.pusher.headerToken(2))
        // Now "a"'s header reports its paint.
        page.answerFrom(page.probes, "\"$headerMarker|painted\"")
        advanceTimeBy(READER_DOCUMENT_PARSE_POLL_MS + 1)
        runCurrent()
        assertTrue(waitA.isCompleted)

        assertEquals(2, h.pusher.generation)
        assertFalse(h.loads.any { "FULL-A" in it })
        assertNotNull(h.pusher.headerToken(2))

        h.pusher.headerFinished(tokenB)
        assertEquals(markReaderDocument(fullB, readerDocumentMarker(3)), h.lastLoad())
    }

    /** The paint mark of an older push left on screen never ends a newer header's stage. */
    @Test
    fun anOlderDocumentsPaintNeverEndsTheHeaderStage() = runTest {
        val indicator = ReaderLoadingIndicator()
        indicator.documentRequested(currentTime)
        var doneAt: Long? = null
        val page = FakePage("\"${readerDocumentMarker(0)}|painted\"")

        awaitHeader(indicator, page, mutableListOf()) { doneAt = currentTime }
        advanceTimeBy(READER_HEADER_PAINT_TIMEOUT_MS - 1)
        runCurrent()
        assertNull(doneAt)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(READER_HEADER_PAINT_TIMEOUT_MS, doneAt)
    }

    @Test
    fun thePaintProbeReadsTheMarkerAndTheMark() {
        assertEquals(
            "($READER_DOCUMENT_KEY_PROBE)+'|'+(document.documentElement.hasAttribute('$READER_PAINTED_ATTRIBUTE')?'painted':'')",
            READER_DOCUMENT_PAINT_PROBE,
        )
        assertTrue(isReaderDocumentPainted("\"$headerMarker|painted\"", headerMarker))
        assertTrue(isReaderDocumentPainted("$headerMarker|painted", headerMarker))
        // Parsed but not painted yet.
        assertFalse(isReaderDocumentPainted("\"$headerMarker|\"", headerMarker))
        // Another push's document.
        assertFalse(isReaderDocumentPainted("\"${readerDocumentMarker(2)}|painted\"", headerMarker))
        // A document with no marker, or no answer.
        assertFalse(isReaderDocumentPainted("\"|painted\"", headerMarker))
        assertFalse(isReaderDocumentPainted("", headerMarker))
    }

    @Test
    fun theDocumentShownCheckReadsTheMarker() = runTest {
        val marker = readerDocumentMarker(2)
        assertTrue(isReaderDocumentShown(marker) { it("\"$marker\"") })
        assertFalse(isReaderDocumentShown(marker) { it("\"${readerDocumentMarker(1)}\"") })
        // No answer in time: not known to be shown.
        assertFalse(isReaderDocumentShown(marker) { })
    }
}
