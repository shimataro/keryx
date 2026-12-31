package works.merc.keryx.app.ui.home

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import works.merc.keryx.app.presentation.home.AddFeedRequests
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * [AddFeedRequestOpener] must open the dialog for every request: keyed on the URL, a request for the
 * same URL made before the `null` between the two was collected left the key unchanged, and the
 * second request was never taken.
 */
@OptIn(ExperimentalTestApi::class)
class AddFeedRequestOpenerTest {

    @Test
    fun aRequestWaitingWhenHomeShowsOpensTheDialog() = runDesktopComposeUiTest {
        val requests = AddFeedRequests()
        requests.request("https://example.com/feed")
        val opened = mutableListOf<String>()

        setContent { AddFeedRequestOpener(requests) { opened += it } }
        waitForIdle()

        assertEquals(listOf("https://example.com/feed"), opened)
        assertNull(requests.pending.value)
    }

    @Test
    fun theSameUrlRequestedAgainBeforeTheNullWasSeenStillOpensTheDialog() = runDesktopComposeUiTest {
        val requests = AddFeedRequests()
        val opened = mutableListOf<String>()
        setContent {
            AddFeedRequestOpener(requests) { url ->
                opened += url
                // Requested again the moment the first was released: the collector never sees the null.
                if (opened.size == 1) requests.request(url)
            }
        }
        waitForIdle()

        requests.request("https://example.com/feed")
        waitForIdle()

        assertEquals(listOf("https://example.com/feed", "https://example.com/feed"), opened)
        assertNull(requests.pending.value)
    }
}
