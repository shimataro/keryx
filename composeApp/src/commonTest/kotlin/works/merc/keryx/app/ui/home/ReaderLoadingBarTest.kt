package works.merc.keryx.app.ui.home

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.READER_LOADING_INDICATOR_DELAY_MS
import works.merc.keryx.app.presentation.article.ReaderLoadingIndicator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The Compose reader's loading indicator plumbing: the probe answer it reads, the parse-tracking loop
 * (driven with a fake page in virtual time), and the owned report the carousel's pages share.
 */
class ReaderLoadingBarTest {
    private val marker = readerDocumentMarker(3)

    @Test
    fun onlyTheCurrentMarkerPastLoadingCountsAsParsed() {
        assertTrue(isReaderDocumentParsed("\"$marker|interactive\"", marker))
        assertTrue(isReaderDocumentParsed("\"$marker|complete\"", marker))
        assertFalse(isReaderDocumentParsed("\"$marker|loading\"", marker))
        // The previous document, still on screen while this one loads.
        assertFalse(isReaderDocumentParsed("\"${readerDocumentMarker(2)}|complete\"", marker))
        assertFalse(isReaderDocumentParsed("\"|complete\"", marker))
        assertFalse(isReaderDocumentParsed("\"$marker\"", marker))
        assertFalse(isReaderDocumentParsed("\"$marker|\"", marker))
    }

    /**
     * The key probe ends in `||''`, and `+` binds tighter than `||`: unparenthesized, a tagged document
     * answers its marker alone and is never seen as parsed, so the bar never goes (seen on Android).
     * No JavaScript engine runs in these tests, so the expression's shape is checked instead.
     */
    @Test
    fun theStateProbeAppendsTheReadyStateToTheWholeKeyProbe() {
        assertEquals("($READER_DOCUMENT_KEY_PROBE)+'|'+document.readyState", READER_DOCUMENT_STATE_PROBE)
    }

    /** The page's answers, in order; the last one repeats. */
    private class FakePage(vararg answers: String) {
        private val answers = answers.toList()
        var probes = 0
        fun probe(onResult: (String) -> Unit) {
            onResult(answers[minOf(probes, answers.lastIndex)])
            probes++
        }
    }

    private fun TestScope.track(
        indicator: ReaderLoadingIndicator,
        token: Long,
        page: FakePage,
        visibility: MutableList<Boolean>,
    ) = launch {
        trackReaderDocumentParse(
            token = token,
            marker = marker,
            indicator = indicator,
            probe = page::probe,
            nowMillis = { currentTime },
            onVisibilityChanged = { visibility += it },
        )
    }

    @Test
    fun aDocumentParsedBeforeTheDelayNeverShowsTheBar() = runTest {
        val indicator = ReaderLoadingIndicator()
        val token = indicator.documentRequested(currentTime)
        val visibility = mutableListOf<Boolean>()
        val page = FakePage("\"${readerDocumentMarker(2)}|complete\"", "\"$marker|interactive\"")

        track(indicator, token, page, visibility)
        advanceTimeBy(READER_LOADING_INDICATOR_DELAY_MS * 10)

        assertFalse(visibility.any { it })
        assertFalse(indicator.isAwaitingParse)
        // Polling stopped once the document had parsed.
        assertEquals(2, page.probes)
    }

    @Test
    fun aSlowDocumentShowsTheBarAfterTheDelayAndHidesItOnceParsed() = runTest {
        val indicator = ReaderLoadingIndicator()
        val token = indicator.documentRequested(currentTime)
        val visibility = mutableListOf<Boolean>()
        // Still loading for 10 probes, then parsed.
        val page = FakePage(*Array(10) { "\"$marker|loading\"" }, "\"$marker|interactive\"")

        val job = track(indicator, token, page, visibility)
        advanceTimeBy(READER_LOADING_INDICATOR_DELAY_MS - 1)
        runCurrent()
        assertFalse(visibility.last())
        advanceTimeBy(2)
        runCurrent()
        assertTrue(visibility.last())

        job.join()
        assertFalse(visibility.last())
        assertFalse(indicator.isAwaitingParse)
    }

    /**
     * A newer document was requested while the older one's probe was out: the older one's tracking
     * reads a "parsed" answer, but the indicator refuses it for the old token, so the bar for the new
     * document is not hidden.
     */
    @Test
    fun aStaleParsedAnswerDoesNotHideTheBarForANewerDocument() = runTest {
        val indicator = ReaderLoadingIndicator()
        val oldToken = indicator.documentRequested(currentTime)
        val visibility = mutableListOf<Boolean>()
        val page = object {
            fun probe(onResult: (String) -> Unit) {
                // The newer document is requested before the older one's answer lands.
                indicator.documentRequested(currentTime)
                onResult("\"$marker|complete\"")
            }
        }

        trackReaderDocumentParse(
            token = oldToken,
            marker = marker,
            indicator = indicator,
            probe = page::probe,
            nowMillis = { currentTime },
            onVisibilityChanged = { visibility += it },
        )

        assertTrue(indicator.isAwaitingParse)
        assertTrue(indicator.isVisible(currentTime + READER_LOADING_INDICATOR_DELAY_MS))
    }

    @Test
    fun abandoningTheDocumentStopsPollingAndHidesTheBar() = runTest {
        val indicator = ReaderLoadingIndicator()
        val token = indicator.documentRequested(currentTime)
        val visibility = mutableListOf<Boolean>()
        val page = FakePage("\"$marker|loading\"")

        val job = track(indicator, token, page, visibility)
        advanceTimeBy(READER_LOADING_INDICATOR_DELAY_MS + 1)
        runCurrent()
        assertTrue(visibility.last())
        indicator.documentAbandoned(token)
        job.join()

        assertFalse(visibility.last())
        val probes = page.probes
        advanceTimeBy(READER_DOCUMENT_PARSE_POLL_MS * 10)
        assertEquals(probes, page.probes)
    }

    /**
     * A header standing in for a body still on its way parses at once, but the bar must still come
     * once the delay has passed — the body is what the user is waiting for. Polling still stops at the
     * parse.
     */
    @Test
    fun aDocumentWaitingForItsBodyShowsTheBarAfterTheDelayEvenOnceParsed() = runTest {
        val indicator = ReaderLoadingIndicator()
        val token = indicator.documentRequested(currentTime, articleId = "a1", bodyPending = true)
        val visibility = mutableListOf<Boolean>()
        val page = FakePage("\"$marker|complete\"")

        val job = track(indicator, token, page, visibility)
        runCurrent()
        assertFalse(indicator.isAwaitingParse)
        assertFalse(visibility.last())
        advanceTimeBy(READER_LOADING_INDICATOR_DELAY_MS + 1)
        runCurrent()
        assertTrue(visibility.last())
        job.join()
        assertTrue(visibility.last())
        assertEquals(1, page.probes)
    }

    @Test
    fun aPageThatStopsBeingOnScreenCannotClearTheNewPagesReport() {
        val report = ReaderLoadingReport()
        val previous = Any()
        val current = Any()
        report.report(previous, false)
        // The new page reports first; the previous page's release lands after it.
        report.report(current, true)
        report.release(previous)
        assertTrue(report.visible)
        report.release(current)
        assertFalse(report.visible)
    }

    @Test
    fun aReleasedPageClearsItsOwnReport() {
        val report = ReaderLoadingReport()
        val page = Any()
        report.report(page, true)
        report.release(page)
        assertFalse(report.visible)
    }
}
