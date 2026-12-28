package works.merc.keryx.app.presentation.home

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.data.local.db.Articles

/**
 * [ArticleContentCache] is deliberately self-contained (no `HomeViewModel`), so its
 * clear-while-loading race is verified directly here rather than through
 * `HomeViewModelTest`'s DB-backed suite.
 */
class ArticleContentCacheTest {

    private fun articleRow(
        id: String,
        content: String,
        isStarred: Long = 0L,
        deletedAt: Long? = null,
    ) = Articles(
        id = id,
        feed_id = "f1",
        guid = id,
        url = "https://example.com/$id",
        title = id,
        summary = null,
        content = content,
        author = null,
        published_at = null,
        thumbnail_url = null,
        is_read = 0L,
        read_at = null,
        is_starred = isStarred,
        starred_at = null,
        cached_at = 0L,
        search_text = "",
        updated_at = 0L,
        created_at = 0L,
        deleted_at = deletedAt,
        deleted_updated_at = deletedAt,
        body_updated_at = null, body_kind = 0L, body_hash = null, held_body_hash = null, deleted_cached_at = null,
    )

    // UnconfinedTestDispatcher for the same reason ArticleReturnRippleTest uses it: request()'s
    // scope.launch must run eagerly up to its first real suspension point (the CompletableDeferred
    // await below) so the test can clear() while it is still pending, rather than merely queuing it.
    @Test
    fun clearDiscardsARowThatFinishesLoadingAfterwards() = runTest(UnconfinedTestDispatcher()) {
        val pending = CompletableDeferred<Articles?>()
        val cache = ArticleContentCache(
            scope = this,
            dispatcher = UnconfinedTestDispatcher(),
            load = { pending.await() },
        )

        cache.request("a1")
        cache.clear()
        pending.complete(articleRow("a1", "<p>stale</p>"))
        testScheduler.advanceUntilIdle()

        // clear() must actually win: inserting the stale row here is exactly the bug this test
        // guards — the reader has already been told to forget everything.
        assertTrue(cache.rows.value.isEmpty())
    }

    /** Nothing is held of an article whose text is not on this device, until it has been fetched. */
    @Test
    fun anArticleWithoutItsTextIsHeldOnceTheTextArrives() = runTest(UnconfinedTestDispatcher()) {
        val missing = articleRow("a1", "").copy(content = null, body_hash = "h")
        val cache = ArticleContentCache(scope = this, dispatcher = UnconfinedTestDispatcher(), load = { missing })
        cache.request("a1")
        assertTrue(cache.rows.value.isEmpty())
        assertEquals(setOf("a1"), cache.unavailable.value)

        cache.arrived(articleRow("a1", "text"))
        cache.arrived(articleRow("a2", "nobody asked for it"))

        assertEquals("text", cache.rows.value.getValue("a1").content)
        assertEquals(setOf("a1"), cache.rows.value.keys)
        assertTrue(cache.unavailable.value.isEmpty())
    }

    /** A copy held from before the article got its text gives way to it. */
    @Test
    fun anArrivingTextReplacesAHeldCopyWithoutIt() = runTest(UnconfinedTestDispatcher()) {
        val cache = cacheReturning(articleRow("a1", "").copy(content = null))
        cache.request("a1")
        assertEquals(null, cache.rows.value.getValue("a1").content)

        cache.arrived(articleRow("a1", "text"))

        assertEquals("text", cache.rows.value.getValue("a1").content)
    }

    /** A lookup may have read the row before its text arrived: whatever it ends with, the text stays, and nothing waits for it. */
    @Test
    fun aLookupEndingAfterTheTextArrivedChangesNothing() = runTest(UnconfinedTestDispatcher()) {
        val textless = articleRow("a1", "").copy(content = null)
        for (read in listOf(textless, textless.copy(body_hash = "h"), null)) {
            val pending = CompletableDeferred<Articles?>()
            val cache = ArticleContentCache(scope = this, dispatcher = UnconfinedTestDispatcher(), load = { pending.await() })
            cache.request("a1")
            cache.arrived(articleRow("a1", "text"))
            pending.complete(read)
            testScheduler.advanceUntilIdle()

            assertEquals("text", cache.rows.value.getValue("a1").content)
            assertTrue(cache.unavailable.value.isEmpty())
        }
    }

    @Test
    fun aRequestAfterClearIsNotBlockedByTheDisownedLookupItReplaced() = runTest(UnconfinedTestDispatcher()) {
        val firstLoad = CompletableDeferred<Articles?>()
        val secondLoad = CompletableDeferred<Articles?>()
        val pendingLoads = mutableListOf(firstLoad, secondLoad)
        val cache = ArticleContentCache(
            scope = this,
            dispatcher = UnconfinedTestDispatcher(),
            load = { pendingLoads.removeAt(0).await() },
        )

        cache.request("a1")
        cache.clear()
        // The reader remounted and asked for the same article again. If clear() had left "a1" in
        // `inFlight` (rather than resetting it), this would be silently dropped and the article
        // would never load.
        cache.request("a1")
        firstLoad.complete(articleRow("a1", "<p>stale</p>"))
        testScheduler.advanceUntilIdle()

        assertFalse("a1" in cache.rows.value)

        secondLoad.complete(articleRow("a1", "<p>fresh</p>"))
        testScheduler.advanceUntilIdle()

        assertEquals("<p>fresh</p>", cache.rows.value["a1"]?.content)
    }

    /** A cache whose lookups return [row], with the load run eagerly so the result lands at once. */
    private fun TestScope.cacheReturning(row: Articles) = ArticleContentCache(
        scope = this,
        dispatcher = UnconfinedTestDispatcher(),
        load = { row },
    )

    // A starred article another device's cache cleanup deleted is still visible (deleted_at set,
    // is_starred = 1), so its body is cached for the reader like any other.
    @Test
    fun aDeletedButStarredRowIsCached() = runTest(UnconfinedTestDispatcher()) {
        val cache = cacheReturning(articleRow("a1", "<p>kept</p>", isStarred = 1L, deletedAt = 500L))

        cache.request("a1")
        testScheduler.advanceUntilIdle()

        assertEquals("<p>kept</p>", cache.rows.value["a1"]?.content)
    }

    // A row deleted and not starred is no longer visible: a merge that deleted it while the lookup
    // ran must not put its body back on screen.
    @Test
    fun aDeletedUnstarredRowIsDropped() = runTest(UnconfinedTestDispatcher()) {
        val cache = cacheReturning(articleRow("a1", "<p>gone</p>", isStarred = 0L, deletedAt = 500L))

        cache.request("a1")
        testScheduler.advanceUntilIdle()

        assertFalse("a1" in cache.rows.value)
    }

    // A failed lookup is best effort (docs/error-design.md): the exception must not escape the
    // lookup's coroutine — runTest would fail on it here, as viewModelScope would end the app on
    // Android and Apple — and it must leave no row and no stale inFlight entry, so the next request
    // for the same article runs the lookup again.
    @Test
    fun aFailedLookupAddsNoRowAndTheNextRequestRetries() = runTest(UnconfinedTestDispatcher()) {
        var calls = 0
        val cache = ArticleContentCache(
            scope = this,
            dispatcher = UnconfinedTestDispatcher(),
            load = { id ->
                calls++
                if (calls == 1) throw IllegalStateException("database is locked")
                articleRow(id, "<p>retried</p>")
            },
        )

        cache.request("a1")
        testScheduler.advanceUntilIdle()

        assertEquals(1, calls)
        assertFalse("a1" in cache.rows.value)

        cache.request("a1")
        testScheduler.advanceUntilIdle()

        assertEquals(2, calls)
        assertEquals("<p>retried</p>", cache.rows.value["a1"]?.content)
    }

    // A CancellationException from the lookup is cancellation, not a failure to log and carry on
    // from: the lookup's coroutine must end cancelled. Its id is still released, so a later request
    // for the same article is not refused.
    @Test
    fun aCancelledLookupPropagatesCancellation() = runTest(UnconfinedTestDispatcher()) {
        // A parent of its own, so the lookup's coroutine can be inspected and its cancellation does
        // not reach the test's own job.
        val parent = Job(coroutineContext[Job])
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val cache = ArticleContentCache(
            scope = CoroutineScope(coroutineContext + parent),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            load = { id ->
                calls++
                if (calls == 1) {
                    gate.await()
                    throw CancellationException("lookup cancelled")
                }
                articleRow(id, "<p>after cancel</p>")
            },
        )

        cache.request("a1")
        val lookup = parent.children.single()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()

        // Swallowed as a failure, the coroutine would have completed normally instead.
        assertTrue(lookup.isCancelled)
        assertFalse("a1" in cache.rows.value)

        cache.request("a1")
        testScheduler.advanceUntilIdle()

        assertEquals(2, calls)
        assertEquals("<p>after cancel</p>", cache.rows.value["a1"]?.content)
        parent.cancel()
    }

    // unavailable: ids whose lookup ended without a row, so their page stops waiting for a body.

    @Test
    fun aMissingRowIsUnavailable() = runTest(UnconfinedTestDispatcher()) {
        val cache = ArticleContentCache(scope = this, dispatcher = UnconfinedTestDispatcher(), load = { null })

        cache.request("a1")
        testScheduler.advanceUntilIdle()

        assertEquals(setOf("a1"), cache.unavailable.value)
    }

    @Test
    fun aRowNoLongerVisibleIsUnavailable() = runTest(UnconfinedTestDispatcher()) {
        val cache = cacheReturning(articleRow("a1", "<p>gone</p>", isStarred = 0L, deletedAt = 500L))

        cache.request("a1")
        testScheduler.advanceUntilIdle()

        assertEquals(setOf("a1"), cache.unavailable.value)
    }

    @Test
    fun aFailedLookupIsUnavailableUntilItsRowLands() = runTest(UnconfinedTestDispatcher()) {
        var calls = 0
        val cache = ArticleContentCache(
            scope = this,
            dispatcher = UnconfinedTestDispatcher(),
            load = { id ->
                calls++
                if (calls == 1) throw IllegalStateException("database is locked")
                articleRow(id, "<p>retried</p>")
            },
        )

        cache.request("a1")
        testScheduler.advanceUntilIdle()
        assertEquals(setOf("a1"), cache.unavailable.value)

        cache.request("a1")
        testScheduler.advanceUntilIdle()
        assertTrue(cache.unavailable.value.isEmpty())
        assertTrue("a1" in cache.rows.value)
    }

    // A retried lookup takes the id out of unavailable as it starts, so the page waits again for the
    // lookup now running instead of staying stopped on the earlier failure; a duplicate request while
    // it runs starts nothing; and the retry ending without a row puts the id back.
    @Test
    fun aRetriedLookupClearsUnavailableWhileItRuns() = runTest(UnconfinedTestDispatcher()) {
        var calls = 0
        val gate = CompletableDeferred<Unit>()
        val cache = ArticleContentCache(
            scope = this,
            dispatcher = UnconfinedTestDispatcher(),
            load = {
                calls++
                if (calls == 2) gate.await()
                throw IllegalStateException("database is locked")
            },
        )

        cache.request("a1")
        testScheduler.advanceUntilIdle()
        assertEquals(setOf("a1"), cache.unavailable.value)

        cache.request("a1")
        assertTrue(cache.unavailable.value.isEmpty())
        assertTrue(
            readerPageBodyPending(
                id = "a1",
                hasBody = false,
                unavailable = cache.unavailable.value,
                readerContent = ReaderContent.None,
                selectedId = null,
            ),
        )

        cache.request("a1")
        assertEquals(2, calls)

        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(setOf("a1"), cache.unavailable.value)
        assertEquals(2, calls)
    }

    @Test
    fun aLoadedRowIsNotUnavailable() = runTest(UnconfinedTestDispatcher()) {
        val cache = cacheReturning(articleRow("a1", "<p>here</p>"))

        cache.request("a1")
        testScheduler.advanceUntilIdle()

        assertTrue(cache.unavailable.value.isEmpty())
    }

    @Test
    fun clearForgetsUnavailableIds() = runTest(UnconfinedTestDispatcher()) {
        val cache = ArticleContentCache(scope = this, dispatcher = UnconfinedTestDispatcher(), load = { null })

        cache.request("a1")
        testScheduler.advanceUntilIdle()
        cache.clear()

        assertTrue(cache.unavailable.value.isEmpty())
    }

    // A lookup disowned by clear() that then ends without a row belongs to a reader that is gone: it
    // must not mark the article unavailable for the reader that comes back.
    @Test
    fun aLookupEndingWithoutARowAfterClearMarksNothing() = runTest(UnconfinedTestDispatcher()) {
        val missing = CompletableDeferred<Articles?>()
        val failing = CompletableDeferred<Unit>()
        val cache = ArticleContentCache(
            scope = this,
            dispatcher = UnconfinedTestDispatcher(),
            load = { id ->
                if (id == "a1") missing.await() else { failing.await(); throw IllegalStateException("database is locked") }
            },
        )

        cache.request("a1")
        cache.request("a2")
        cache.clear()
        missing.complete(null)
        failing.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertTrue(cache.unavailable.value.isEmpty())
    }
}
