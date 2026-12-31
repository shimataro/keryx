package works.merc.keryx.app.presentation.home

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/**
 * [AddFeedRequests] carries a link sent to Keryx to the Add feed dialog: each UI's Home takes it once
 * it shows, keyed on the request's id, so every request must be told apart — also one replacing
 * another before the `null` between them was seen.
 */
class AddFeedRequestsTest {

    @Test
    fun aRequestWaitsUntilReleased() {
        val requests = AddFeedRequests()
        requests.request("https://example.com/feed")

        assertEquals("https://example.com/feed", requests.pending.value?.url, "latched until Home takes it")
        assertEquals("https://example.com/feed", requests.release())
    }

    @Test
    fun releasingClearsTheRequestSoTheDialogOpensOnlyOnce() {
        val requests = AddFeedRequests()
        requests.request("https://example.com/feed")

        assertEquals("https://example.com/feed", requests.release())
        assertNull(requests.pending.value)
        assertNull(requests.release())
    }

    @Test
    fun theLastRequestWins() {
        val requests = AddFeedRequests()
        requests.request("https://first.example/feed")
        requests.request("https://second.example/feed")

        assertEquals("https://second.example/feed", requests.release())
        assertNull(requests.release())
    }

    @Test
    fun theSameUrlSharedAgainAfterReleaseIsDeliveredAgain() {
        val requests = AddFeedRequests()
        requests.request("https://example.com/feed")
        requests.release()

        requests.request("https://example.com/feed")

        assertEquals("https://example.com/feed", requests.release())
    }

    @Test
    fun everyRequestHasADifferentIdEvenForTheSameUrl() {
        val requests = AddFeedRequests()
        requests.request("https://example.com/feed")
        val first = requests.pending.value
        // Released and requested again before a collector saw the null in between: a key built on the
        // URL alone would not change, and the dialog would not open for the second request.
        requests.release()
        requests.request("https://example.com/feed")

        assertEquals(first?.url, requests.pending.value?.url)
        assertNotEquals(first?.id, requests.pending.value?.id)
    }

    @Test
    fun aRequestReplacingAnotherHasADifferentId() {
        val requests = AddFeedRequests()
        requests.request("https://first.example/feed")
        val first = requests.pending.value
        requests.request("https://second.example/feed")

        assertNotEquals(first?.id, requests.pending.value?.id)
    }

    @Test
    fun sharedTextRequestsTheUrlInItAndTextWithoutOneIsIgnored() {
        val requests = AddFeedRequests()
        requests.requestFromSharedText("Read this: https://example.com/feed.")
        assertEquals("https://example.com/feed", requests.release())

        requests.requestFromSharedText("no link here")
        requests.requestFromSharedText(null)
        assertNull(requests.pending.value)
    }

    @Test
    fun aFeedLinkRequestsTheFeedItNamesAndOneNamingNoneIsIgnored() {
        val requests = AddFeedRequests()
        requests.requestFromFeedLink("feed://example.com/rss")
        assertEquals("example.com/rss", requests.release())

        requests.requestFromFeedLink("feed://file:///etc/passwd")
        requests.requestFromFeedLink(null)
        assertNull(requests.pending.value)
    }

    @Test
    fun nothingIsReleasedWithoutARequest() {
        assertNull(AddFeedRequests().release())
    }
}
