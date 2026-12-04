package works.merc.keryx.app.presentation.article

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReaderHeaderBeforeBodyTest {
    @Test
    fun anotherArticleWithABodyShowsItsHeaderFirst() {
        assertTrue(readerShowsHeaderBeforeBody(loadedArticleId = "a", nextArticleId = "b", nextHasBody = true))
    }

    @Test
    fun aViewWithNothingLoadedShowsTheHeaderFirst() {
        assertTrue(readerShowsHeaderBeforeBody(loadedArticleId = null, nextArticleId = "b", nextHasBody = true))
    }

    @Test
    fun theSameArticleAgainLoadsDirectly() {
        // A theme or font change, or the full document replacing its own header.
        assertFalse(readerShowsHeaderBeforeBody(loadedArticleId = "a", nextArticleId = "a", nextHasBody = true))
    }

    @Test
    fun aDocumentWithoutABodyLoadsDirectly() {
        // The header shown while the body loads, or the "no content" notice.
        assertFalse(readerShowsHeaderBeforeBody(loadedArticleId = "a", nextArticleId = "b", nextHasBody = false))
    }

    @Test
    fun thePlaceholderLoadsDirectly() {
        assertFalse(readerShowsHeaderBeforeBody(loadedArticleId = "a", nextArticleId = null, nextHasBody = false))
        assertFalse(readerShowsHeaderBeforeBody(loadedArticleId = null, nextArticleId = null, nextHasBody = true))
    }

    @Test
    fun theFullDocumentFollowsTheHeaderOnce() {
        val sequence = ReaderHeaderBeforeBody()
        val token = assertNotNull(sequence.documentRequested("a", hasBody = true))
        assertTrue(sequence.isAwaitingHeader)
        assertEquals("a", sequence.loadedArticleId)
        // The parse signal and the timeout (or a give-up) can both fire: only the first loads it.
        assertTrue(sequence.headerFinished(token))
        assertFalse(sequence.isAwaitingHeader)
        assertFalse(sequence.headerFinished(token))
    }

    @Test
    fun aStaleHeaderNeverLoadsThePreviousArticle() {
        val sequence = ReaderHeaderBeforeBody()
        val first = assertNotNull(sequence.documentRequested("a", hasBody = true))
        val second = assertNotNull(sequence.documentRequested("b", hasBody = true))
        // "a"'s header parses after "b" was requested: refused.
        assertFalse(sequence.headerFinished(first))
        assertTrue(sequence.isAwaitingHeader)
        assertTrue(sequence.headerFinished(second))
    }

    @Test
    fun aReRenderDuringTheHeaderStageEndsIt() {
        val sequence = ReaderHeaderBeforeBody()
        val token = assertNotNull(sequence.documentRequested("a", hasBody = true))
        // A theme change for the same article while its header is loading: loaded directly, and the
        // header's late signal must not load the superseded full document over it.
        assertNull(sequence.documentRequested("a", hasBody = true))
        assertFalse(sequence.isAwaitingHeader)
        assertFalse(sequence.headerFinished(token))
    }

    @Test
    fun theFullDocumentOfTheSameArticleAfterItsHeaderLoadsDirectly() {
        val sequence = ReaderHeaderBeforeBody()
        // The body is still loading: its header document, which has no body, loads directly.
        assertNull(sequence.documentRequested("a", hasBody = false))
        assertNull(sequence.documentRequested("a", hasBody = true))
    }

    @Test
    fun thePlaceholderInBetweenMakesTheNextArticleShowItsHeaderFirst() {
        val sequence = ReaderHeaderBeforeBody()
        assertNull(sequence.documentRequested("a", hasBody = false))
        assertNull(sequence.documentRequested(null, hasBody = false))
        assertNull(sequence.loadedArticleId)
        assertNotNull(sequence.documentRequested("a", hasBody = true))
    }
}
