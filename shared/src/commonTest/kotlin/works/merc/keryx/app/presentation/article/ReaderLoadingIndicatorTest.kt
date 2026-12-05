package works.merc.keryx.app.presentation.article

import works.merc.keryx.app.core.READER_LOADING_INDICATOR_DELAY_MS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReaderLoadingIndicatorTest {
    private val delay = READER_LOADING_INDICATOR_DELAY_MS

    @Test
    fun nothingLoadingShowsNoBar() {
        val indicator = ReaderLoadingIndicator()
        assertFalse(indicator.isVisible(nowMillis = 10_000))
        assertFalse(indicator.isAwaitingParse)
        assertNull(indicator.millisUntilVisible(nowMillis = 10_000))
    }

    @Test
    fun theBarWaitsForTheDelayBeforeShowing() {
        val indicator = ReaderLoadingIndicator()
        indicator.documentRequested(nowMillis = 1_000)
        assertFalse(indicator.isVisible(nowMillis = 1_000))
        assertFalse(indicator.isVisible(nowMillis = 1_000 + delay - 1))
        assertEquals(1L, indicator.millisUntilVisible(nowMillis = 1_000 + delay - 1))
        assertTrue(indicator.isVisible(nowMillis = 1_000 + delay))
        assertEquals(0L, indicator.millisUntilVisible(nowMillis = 1_000 + delay + 50))
    }

    @Test
    fun aDocumentParsedBeforeTheDelayNeverShowsTheBar() {
        val indicator = ReaderLoadingIndicator()
        val token = indicator.documentRequested(nowMillis = 0)
        assertTrue(indicator.documentParsed(token))
        assertFalse(indicator.isVisible(nowMillis = delay * 10))
        assertNull(indicator.millisUntilVisible(nowMillis = delay * 10))
        assertFalse(indicator.isAwaitingParse)
    }

    @Test
    fun parsingHidesABarAlreadyShowing() {
        val indicator = ReaderLoadingIndicator()
        val token = indicator.documentRequested(nowMillis = 0)
        assertTrue(indicator.isVisible(nowMillis = delay + 100))
        assertTrue(indicator.documentParsed(token))
        assertFalse(indicator.isVisible(nowMillis = delay + 100))
    }

    @Test
    fun aLateParsedSignalFromThePreviousDocumentIsIgnored() {
        val indicator = ReaderLoadingIndicator()
        val first = indicator.documentRequested(nowMillis = 0)
        val second = indicator.documentRequested(nowMillis = 50)
        // The first document's signal lands only after the second was requested.
        assertFalse(indicator.documentParsed(first))
        assertTrue(indicator.isAwaitingParse)
        assertTrue(indicator.isVisible(nowMillis = 50 + delay))
        assertTrue(indicator.documentParsed(second))
        assertFalse(indicator.isVisible(nowMillis = 50 + delay))
    }

    @Test
    fun aNewDocumentRestartsTheDelayAndTheParsedState() {
        val indicator = ReaderLoadingIndicator()
        val first = indicator.documentRequested(nowMillis = 0)
        indicator.documentParsed(first)
        indicator.documentRequested(nowMillis = 1_000)
        assertTrue(indicator.isAwaitingParse)
        assertFalse(indicator.isVisible(nowMillis = 1_000 + delay - 1))
        assertTrue(indicator.isVisible(nowMillis = 1_000 + delay))
    }

    @Test
    fun abandoningTheCurrentDocumentHidesTheBar() {
        val indicator = ReaderLoadingIndicator()
        val token = indicator.documentRequested(nowMillis = 0)
        indicator.documentAbandoned(token)
        assertFalse(indicator.isVisible(nowMillis = delay * 2))
        assertFalse(indicator.isAwaitingParse)
        assertFalse(indicator.documentParsed(token))
    }

    @Test
    fun abandoningAPreviousDocumentLeavesTheCurrentOneLoading() {
        val indicator = ReaderLoadingIndicator()
        val first = indicator.documentRequested(nowMillis = 0)
        indicator.documentRequested(nowMillis = 10)
        indicator.documentAbandoned(first)
        assertTrue(indicator.isVisible(nowMillis = 10 + delay))
    }

    @Test
    fun thePureRuleNeedsALoadInFlightUnparsedAndPastTheDelay() {
        assertFalse(isReaderLoadingIndicatorVisible(loadStartedAtMillis = null, parsed = false, nowMillis = 10_000))
        assertFalse(isReaderLoadingIndicatorVisible(loadStartedAtMillis = 0, parsed = true, nowMillis = 10_000))
        assertFalse(isReaderLoadingIndicatorVisible(loadStartedAtMillis = 0, parsed = false, nowMillis = delay - 1))
        assertTrue(isReaderLoadingIndicatorVisible(loadStartedAtMillis = 0, parsed = false, nowMillis = delay))
    }

    // A document standing in for its article's body still on its way.

    @Test
    fun aDocumentWaitingForItsBodyKeepsTheBarComingAfterItHasParsed() {
        val indicator = ReaderLoadingIndicator()
        val token = indicator.documentRequested(nowMillis = 0, articleId = "a", bodyPending = true)
        assertTrue(indicator.documentParsed(token))
        assertFalse(indicator.isAwaitingParse, "parsed still means parsed")
        assertFalse(indicator.isVisible(nowMillis = delay - 1))
        assertEquals(delay, indicator.millisUntilVisible(nowMillis = 0))
        assertTrue(indicator.isVisible(nowMillis = delay))
    }

    @Test
    fun theBodysDocumentOfTheSameArticleKeepsTheStartTime() {
        val indicator = ReaderLoadingIndicator()
        indicator.documentRequested(nowMillis = 0, articleId = "a", bodyPending = true)
        val body = indicator.documentRequested(nowMillis = 1_000, articleId = "a", bodyPending = false)
        assertTrue(indicator.isVisible(nowMillis = 1_000), "the delay is not started over")
        indicator.documentParsed(body)
        assertFalse(indicator.isVisible(nowMillis = 1_000))
        assertNull(indicator.millisUntilVisible(nowMillis = 1_000))
    }

    @Test
    fun anotherArticlesDocumentStartsTheDelayOver() {
        val indicator = ReaderLoadingIndicator()
        indicator.documentRequested(nowMillis = 0, articleId = "a", bodyPending = true)
        indicator.documentRequested(nowMillis = 1_000, articleId = "b", bodyPending = false)
        assertFalse(indicator.isVisible(nowMillis = 1_000))
        assertTrue(indicator.isVisible(nowMillis = 1_000 + delay))
    }

    @Test
    fun aDocumentNotWaitingForItsBodyHandsNoStartTimeOver() {
        val indicator = ReaderLoadingIndicator()
        indicator.documentRequested(nowMillis = 0, articleId = "a", bodyPending = false)
        indicator.documentRequested(nowMillis = 1_000, articleId = "a", bodyPending = false)
        assertFalse(indicator.isVisible(nowMillis = 1_000))
    }

    @Test
    fun anAbandonedWaitHandsNoStartTimeOver() {
        val indicator = ReaderLoadingIndicator()
        val token = indicator.documentRequested(nowMillis = 0, articleId = "a", bodyPending = true)
        indicator.documentAbandoned(token)
        assertFalse(indicator.isVisible(nowMillis = delay), "abandoned: nothing is loading")
        indicator.documentRequested(nowMillis = 1_000, articleId = "a", bodyPending = false)
        assertFalse(indicator.isVisible(nowMillis = 1_000))
        assertTrue(indicator.isVisible(nowMillis = 1_000 + delay))
    }

    @Test
    fun aBodyKnownNotToComeHidesTheBarOnceParsed() {
        val indicator = ReaderLoadingIndicator()
        val token = indicator.documentRequested(nowMillis = 0, articleId = "a", bodyPending = true)
        indicator.documentParsed(token)
        assertTrue(indicator.isVisible(nowMillis = delay))
        indicator.bodyPendingChanged(token, bodyPending = false, nowMillis = delay)
        assertFalse(indicator.isVisible(nowMillis = delay))
        assertNull(indicator.millisUntilVisible(nowMillis = delay))
    }

    @Test
    fun aBodyKnownNotToComeStillWaitsForTheParse() {
        val indicator = ReaderLoadingIndicator()
        val token = indicator.documentRequested(nowMillis = 0, articleId = "a", bodyPending = true)
        indicator.bodyPendingChanged(token, bodyPending = false, nowMillis = 10)
        assertTrue(indicator.isVisible(nowMillis = delay), "the document itself has not parsed")
    }

    @Test
    fun aBodyAskedForAgainStartsTheDelayOver() {
        val indicator = ReaderLoadingIndicator()
        val token = indicator.documentRequested(nowMillis = 0, articleId = "a", bodyPending = false)
        indicator.documentParsed(token)
        indicator.bodyPendingChanged(token, bodyPending = true, nowMillis = 2_000)
        assertFalse(indicator.isVisible(nowMillis = 2_000 + delay - 1))
        assertTrue(indicator.isVisible(nowMillis = 2_000 + delay))
        // Unchanged: the start stays where it is.
        indicator.bodyPendingChanged(token, bodyPending = true, nowMillis = 5_000)
        assertTrue(indicator.isVisible(nowMillis = 2_000 + delay))
    }

    @Test
    fun aBodyPendingChangeForAPreviousDocumentIsIgnored() {
        val indicator = ReaderLoadingIndicator()
        val first = indicator.documentRequested(nowMillis = 0, articleId = "a", bodyPending = true)
        val second = indicator.documentRequested(nowMillis = 10, articleId = "b", bodyPending = true)
        indicator.documentParsed(second)
        indicator.bodyPendingChanged(first, bodyPending = false, nowMillis = 20)
        assertTrue(indicator.isVisible(nowMillis = 10 + delay))
    }

    @Test
    fun aBodyAskedForAgainAfterTheDocumentWasAbandonedShowsNothing() {
        val indicator = ReaderLoadingIndicator()
        val token = indicator.documentRequested(nowMillis = 0, articleId = "a", bodyPending = false)
        indicator.documentAbandoned(token)
        indicator.bodyPendingChanged(token, bodyPending = true, nowMillis = 10)
        assertFalse(indicator.isVisible(nowMillis = 10 + delay))
    }

    @Test
    fun thePureRuleKeepsAParsedDocumentWaitingForItsBodyVisible() {
        assertTrue(isReaderLoadingIndicatorVisible(loadStartedAtMillis = 0, parsed = true, nowMillis = delay, bodyPending = true))
        assertFalse(isReaderLoadingIndicatorVisible(loadStartedAtMillis = 0, parsed = true, nowMillis = delay - 1, bodyPending = true))
        assertFalse(isReaderLoadingIndicatorVisible(loadStartedAtMillis = null, parsed = true, nowMillis = delay, bodyPending = true))
    }
}
