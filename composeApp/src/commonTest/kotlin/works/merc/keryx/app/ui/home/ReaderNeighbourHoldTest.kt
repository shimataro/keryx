package works.merc.keryx.app.ui.home

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.READER_HEADER_PAINT_TIMEOUT_MS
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
 * The narrow-layout carousel's hold: a neighbour preloaded out of sight pushes its full document only
 * after the page on screen has pushed its own ([ReaderOnScreenSettlement]), so the page on screen's
 * requests start first. Two pages push into one shared log, and the test decides the order in which
 * each side's steps run.
 */
class ReaderNeighbourHoldTest {
    /** Every document pushed by any page, in order, as `"<page>:<document>"`. */
    private val log = mutableListOf<String>()

    /** One reader web view's pusher, with the state [ArticleWebView] keeps around it. */
    private inner class Page(val name: String, scrollRestoration: ReaderScrollRestoration = ReaderScrollRestoration()) {
        val pusher = ReaderDocumentPusher(
            ReaderHeaderBeforeBody(),
            scrollRestoration,
            ReaderDocumentLoad(),
            load = { log += "$name:${it.substringAfter("</head>").substringBefore("</html>")}" },
        )
        val onScreen = mutableStateOf(false)

        /** As the push effect: holds while [settlement] has not settled. */
        fun request(html: String, articleId: String?, headerHtml: String?, settlement: ReaderOnScreenSettlement?) =
            pusher.request(
                html, articleId, headerHtml,
                onScreen = onScreen.value,
                holdUntilOnScreenSettled = settlement != null && !settlement.settled,
            )

        /** As the push-generation effect for a held push: waits for its release and releases the hold. */
        fun TestScope.awaitRelease(
            settled: (() -> Boolean)? = null,
            indicator: ReaderLoadingIndicator = ReaderLoadingIndicator(),
            settlement: () -> ReaderOnScreenSettlement?,
        ): Job {
            val token = assertNotNull(pusher.holdToken(pusher.generation), "$name holds")
            return launch {
                awaitReaderNeighbourRelease(
                    settled = settled ?: { settlement()?.settled != false },
                    isOnScreen = { onScreen.value },
                    indicator = indicator,
                    nowMillis = { currentTime },
                    onVisibilityChanged = { },
                    release = { pusher.release(token) },
                )
            }
        }

        /** As the settlement effect of the page on screen. */
        fun settleIfDone(settlement: ReaderOnScreenSettlement, html: String, bodyPending: Boolean = false) {
            if (readerOnScreenSettled(pusher.pushedDocument, html, bodyPending)) settlement.settle()
        }
    }

    private fun doc(article: String) = "<html><head></head><body>FULL-$article</body></html>"
    private fun header(article: String) = "<html><head></head><body>HEADER-$article</body></html>"

    /**
     * Makes [change] to snapshot state, lets it reach the waits' snapshotFlow, then runs what it resumes.
     *
     * The change is made in a snapshot of its own, which notifies on this thread before it returns. A plain write followed
     * by `Snapshot.sendApplyNotifications()` does not: once a Compose UI test has run in this JVM, the UI thread sends the
     * notifications of every write as well, and when it takes this one first, that call returns before it is delivered.
     */
    private fun TestScope.applyState(change: () -> Unit = {}) {
        Snapshot.withMutableSnapshot(change)
        runCurrent()
    }

    /**
     * A new selection, with the neighbour's effect running first: it pushes only its header, and its full
     * document follows the full document of the page on screen. Fails without the hold, where the
     * neighbour's full document comes first.
     */
    @Test
    fun aNeighbourRequestedFirstPushesItsDocumentAfterThePageOnScreen() = runTest {
        val settlement = ReaderOnScreenSettlement()
        val onScreen = Page("on").apply { this.onScreen.value = true }
        val neighbour = Page("next")

        neighbour.request(doc("b"), "b", header("b"), settlement)
        val wait = with(neighbour) { awaitRelease { settlement } }
        onScreen.request(doc("a"), "a", header("a"), settlement)
        applyState()
        assertEquals(listOf("next:<body>HEADER-b</body>", "on:<body>HEADER-a</body>"), log)

        // The header of the page on screen paints: its full document goes, then it settles.
        onScreen.pusher.headerFinished(assertNotNull(onScreen.pusher.headerToken(onScreen.pusher.generation)))
        applyState { onScreen.settleIfDone(settlement, doc("a")) }

        assertTrue(wait.isCompleted)
        assertEquals(
            listOf("next:<body>HEADER-b</body>", "on:<body>HEADER-a</body>", "on:<body>FULL-a</body>", "next:<body>FULL-b</body>"),
            log,
        )
        assertTrue(neighbour.pusher.isDocument(neighbour.pusher.generation))
    }

    /** A page on screen whose article has no body (the "no content" notice) settles at once. */
    @Test
    fun aPageOnScreenWithoutABodySettlesAtOnce() = runTest {
        val settlement = ReaderOnScreenSettlement()
        val onScreen = Page("on").apply { this.onScreen.value = true }
        val neighbour = Page("next")
        neighbour.request(doc("b"), "b", header("b"), settlement)
        val wait = with(neighbour) { awaitRelease { settlement } }

        val notice = "<html><head></head><body>NO-CONTENT</body></html>"
        onScreen.request(notice, "a", headerHtml = null, settlement)
        applyState { onScreen.settleIfDone(settlement, notice) }

        assertTrue(settlement.settled)
        assertTrue(wait.isCompleted)
        assertEquals("next:<body>FULL-b</body>", log.last())
    }

    /** A page on screen still waiting for its body never settles: the neighbour goes at the timeout only. */
    @Test
    fun aPageOnScreenWaitingForItsBodyReleasesTheNeighbourAtTheTimeoutOnly() = runTest {
        val settlement = ReaderOnScreenSettlement()
        val onScreen = Page("on").apply { this.onScreen.value = true }
        val neighbour = Page("next")
        neighbour.request(doc("b"), "b", header("b"), settlement)
        val wait = with(neighbour) { awaitRelease { settlement } }

        // The header shown while the body loads is pushed directly, but it is not the document.
        onScreen.request(header("a"), "a", headerHtml = null, settlement)
        applyState { onScreen.settleIfDone(settlement, header("a"), bodyPending = true) }
        assertFalse(settlement.settled)

        advanceTimeBy(READER_NEIGHBOUR_HOLD_TIMEOUT_MS - 1)
        runCurrent()
        assertFalse(wait.isCompleted)
        advanceTimeBy(2)
        runCurrent()
        assertTrue(wait.isCompleted)
        assertEquals("next:<body>FULL-b</body>", log.last())
    }

    /** A held neighbour swiped to stops waiting at once and pushes its document directly. */
    @Test
    fun aHeldNeighbourComingOnScreenPushesItsDocumentAtOnce() = runTest {
        val settlement = ReaderOnScreenSettlement()
        val neighbour = Page("next")
        neighbour.request(doc("b"), "b", header("b"), settlement)
        val wait = with(neighbour) { awaitRelease { settlement } }
        applyState()
        assertFalse(wait.isCompleted)

        applyState { neighbour.onScreen.value = true }

        assertTrue(wait.isCompleted)
        assertEquals(listOf("next:<body>HEADER-b</body>", "next:<body>FULL-b</body>"), log)
        // Now on screen, it settles the selection for its own neighbours.
        neighbour.settleIfDone(settlement, doc("b"))
        assertTrue(settlement.settled)
    }

    /**
     * A theme change while held: the re-render holds again, and the first hold's release (its effect
     * cancelled too late, say) pushes nothing.
     */
    @Test
    fun aReRenderWhileHeldHoldsAgainAndTheOldReleasePushesNothing() = runTest {
        val settlement = ReaderOnScreenSettlement()
        val neighbour = Page("next")
        neighbour.request(doc("b"), "b", header("b"), settlement)
        val oldToken = assertNotNull(neighbour.pusher.holdToken(neighbour.pusher.generation))

        neighbour.request("${doc("b")}<!-- dark -->", "b", "${header("b")}<!-- dark -->", settlement)
        val newToken = assertNotNull(neighbour.pusher.holdToken(neighbour.pusher.generation))
        neighbour.pusher.release(oldToken)

        assertFalse(log.any { "FULL-b" in it })
        neighbour.pusher.release(newToken)
        assertEquals("next:<body>FULL-b</body>", log.last())
        assertEquals("${doc("b")}<!-- dark -->", neighbour.pusher.pushedDocument)
    }

    /** The selection changes while a neighbour waits: the earlier selection settling releases nothing. */
    @Test
    fun anEarlierSelectionsSettlementNeverReleasesAWaitForTheCurrentOne() = runTest {
        var current = ReaderOnScreenSettlement()
        val earlier = current
        val neighbour = Page("next")
        neighbour.request(doc("b"), "b", header("b"), current)
        val wait = with(neighbour) { awaitRelease { current } }

        current = ReaderOnScreenSettlement()
        applyState { earlier.settle() }
        assertFalse(wait.isCompleted)

        applyState { current.settle() }
        assertTrue(wait.isCompleted)
        assertEquals("next:<body>FULL-b</body>", log.last())
    }

    /**
     * The selection changes in the first dispatch after the wait sees the page on screen settled: the
     * neighbour has already pushed by then, so its push belongs to the selection it was released for.
     * The loading indicator's reveal is still pending, so ending the wait means waiting for that child to
     * finish cancelling, a dispatch. Fails when the release waits for the caller to resume, which runs
     * after that change.
     */
    @Test
    fun aHoldIsReleasedBeforeAnySelectionChangeQueuedAfterItsConditionHeld() = runTest {
        var current = ReaderOnScreenSettlement()
        val neighbour = Page("next")
        neighbour.request(doc("b"), "b", header("b"), current)
        var changeQueued = false
        // Requested just now, so its loading bar is still to be revealed for the whole wait.
        val indicator = ReaderLoadingIndicator().apply { documentRequested(currentTime, "b") }
        val wait = with(neighbour) {
            awaitRelease(
                indicator = indicator,
                settlement = { current },
                settled = {
                    val settled = current.settled
                    if (settled && !changeQueued) {
                        changeQueued = true
                        // Runs at the next dispatch, as a new selection's composition would.
                        launch {
                            current = ReaderOnScreenSettlement()
                            log += "selection changed"
                        }
                    }
                    settled
                },
            )
        }
        applyState()

        applyState { current.settle() }

        assertTrue(wait.isCompleted)
        assertEquals(listOf("next:<body>HEADER-b</body>", "next:<body>FULL-b</body>", "selection changed"), log)
    }

    /**
     * A neighbour whose document goes back to a reading position (restored after the process died, or
     * reloaded after its renderer died) is not held: held, it could still be loading when swiped to,
     * and a touch there would end the restore.
     */
    @Test
    fun aNeighbourGoingBackToAReadingPositionIsNotHeld() = runTest {
        val settlement = ReaderOnScreenSettlement()
        val restored = Page(
            "restored",
            ReaderScrollRestoration(SavedReaderScroll(readerDocumentKey(doc("b")), 0.5)),
        )
        restored.request(doc("b"), "b", header("b"), settlement)
        assertNull(restored.pusher.holdToken(restored.pusher.generation))

        val reloadRestoration = ReaderScrollRestoration()
        val first = Page("first", reloadRestoration)
        first.request(doc("c"), "c", header("c"), settlement = null)
        reloadRestoration.scrolled(0.5, 0L)
        reloadRestoration.reloadStarted()
        val rebuilt = Page("rebuilt", reloadRestoration)
        rebuilt.request(doc("c"), "c", header("c"), settlement)
        assertNull(rebuilt.pusher.holdToken(rebuilt.pusher.generation))

        assertEquals(
            listOf("restored:<body>FULL-b</body>", "first:<body>FULL-c</body>", "rebuilt:<body>FULL-c</body>"),
            log,
        )
    }

    /**
     * The neighbour's web view is rebuilt while it waits (its renderer died): the old wait goes with its
     * composition, and the new view's pusher holds afresh until the page on screen settles.
     */
    @Test
    fun aRebuiltNeighbourHoldsAfresh() = runTest {
        val settlement = ReaderOnScreenSettlement()
        val old = Page("old")
        old.request(doc("b"), "b", header("b"), settlement)
        val oldWait = with(old) { awaitRelease { settlement } }
        oldWait.cancel()

        val rebuilt = Page("new")
        rebuilt.request(doc("b"), "b", header("b"), settlement)
        val newWait = with(rebuilt) { awaitRelease { settlement } }
        applyState()
        assertEquals("new:<body>HEADER-b</body>", log.last())

        applyState { settlement.settle() }
        assertTrue(newWait.isCompleted)
        assertEquals("new:<body>FULL-b</body>", log.last())
        assertFalse(log.any { it == "old:<body>FULL-b</body>" })
    }

    /** A document pushed before and requested again is not taken as pushed until it is pushed again. */
    @Test
    fun aDocumentRequestedAgainIsNotPushedUntilItIsPushed() {
        val settlement = ReaderOnScreenSettlement()
        val page = Page("on").apply { onScreen.value = true }
        page.request(doc("a"), "a", headerHtml = null, settlement)
        assertEquals(doc("a"), page.pusher.pushedDocument)
        page.request(doc("b"), "b", header("b"), settlement)
        // "a" again, after "b": another article, so its header goes first.
        page.request(doc("a"), "a", header("a"), settlement)

        assertNull(page.pusher.pushedDocument)
        page.settleIfDone(settlement, doc("a"))
        assertFalse(settlement.settled)
    }

    /** Outside the carousel (the desktop reader) nothing holds: a view out of sight pushes its document directly. */
    @Test
    fun withoutACarouselNothingHolds() {
        val page = Page("single")
        page.request(doc("a"), "a", header("a"), settlement = null)
        assertTrue(page.pusher.isDocument(page.pusher.generation))
        assertNull(page.pusher.holdToken(page.pusher.generation))
        assertEquals(listOf("single:<body>FULL-a</body>"), log)
    }

    /** Once the selection has settled, a neighbour given a new article pushes it directly. */
    @Test
    fun aNeighbourAfterTheSelectionSettledPushesDirectly() {
        val settlement = ReaderOnScreenSettlement().apply { settle() }
        val neighbour = Page("next")
        neighbour.request(doc("c"), "c", header("c"), settlement)
        assertTrue(neighbour.pusher.isDocument(neighbour.pusher.generation))
    }

    /** A neighbour's document with no body holds nothing: it has no header to stand in for it. */
    @Test
    fun aNeighbourWithoutABodyIsNotHeld() {
        val neighbour = Page("next")
        neighbour.request(header("b"), "b", headerHtml = null, ReaderOnScreenSettlement())
        assertTrue(neighbour.pusher.isDocument(neighbour.pusher.generation))
    }

    @Test
    fun aHoldIsReleasedOnceOnly() {
        val neighbour = Page("next")
        neighbour.request(doc("b"), "b", header("b"), ReaderOnScreenSettlement())
        val token = assertNotNull(neighbour.pusher.holdToken(neighbour.pusher.generation))
        // The load check giving up on the held header, and the wait ending, both release it.
        neighbour.pusher.release(token)
        neighbour.pusher.release(token)
        assertEquals(2, log.size)
    }

    @Test
    fun settlementNeedsTheDocumentItselfAndNoPendingBody() {
        assertTrue(readerOnScreenSettled("A", "A", bodyPending = false))
        assertFalse(readerOnScreenSettled("A", "A", bodyPending = true))
        assertFalse(readerOnScreenSettled(null, "A", bodyPending = false))
        assertFalse(readerOnScreenSettled("A", "B", bodyPending = false))
    }

    /** The hold outlasts the header stage of the page on screen, so a header that never paints still goes first. */
    @Test
    fun theHoldOutlastsTheHeaderStage() {
        assertTrue(READER_NEIGHBOUR_HOLD_TIMEOUT_MS > READER_HEADER_PAINT_TIMEOUT_MS)
    }
}
