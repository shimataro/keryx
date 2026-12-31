package works.merc.keryx.app.presentation.home

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [incomingLinkRoute] decides what Android does with an incoming `Intent`: a share or a `feed:` link
 * opens the Add feed dialog once, never again when Recents hands the same request back, and a `feed:`
 * link is never taken for an opened `.opml` file.
 */
class IncomingLinkTest {

    @Test
    fun aShareOpensTheAddFeedDialog() {
        assertEquals(IncomingLinkRoute.SHARE, incomingLinkRoute(isShare = true, isView = false, scheme = null, launchedFromHistory = false))
    }

    @Test
    fun aFeedLinkOpensTheAddFeedDialogInAnyCase() {
        for (scheme in listOf("feed", "feeds", "FEED", "Feeds")) {
            assertEquals(
                IncomingLinkRoute.FEED_LINK,
                incomingLinkRoute(isShare = false, isView = true, scheme = scheme, launchedFromHistory = false),
                scheme,
            )
        }
    }

    @Test
    fun aRequestReopenedFromRecentsIsTakenButNotActedOnAgain() {
        assertEquals(
            IncomingLinkRoute.REPLAYED_SHARE,
            incomingLinkRoute(isShare = true, isView = false, scheme = null, launchedFromHistory = true),
        )
        assertEquals(
            IncomingLinkRoute.REPLAYED_FEED_LINK,
            incomingLinkRoute(isShare = false, isView = true, scheme = "feed", launchedFromHistory = true),
        )
    }

    @Test
    fun anythingElseIsLeftToTheOtherHandlers() {
        for (scheme in listOf("content", "file", "keryx", "https", null)) {
            assertEquals(
                IncomingLinkRoute.OTHER,
                incomingLinkRoute(isShare = false, isView = true, scheme = scheme, launchedFromHistory = false),
                "an opened file or a sign-in callback: $scheme",
            )
        }
        assertEquals(
            IncomingLinkRoute.OTHER,
            incomingLinkRoute(isShare = false, isView = false, scheme = "feed", launchedFromHistory = false),
            "a feed: scheme on anything but a link being opened",
        )
    }

    @Test
    fun onlyFeedAndFeedsAreFeedLinkSchemes() {
        assertTrue(isFeedLinkScheme("feed"))
        assertTrue(isFeedLinkScheme("FEEDS"))
        assertFalse(isFeedLinkScheme("feedx"))
        assertFalse(isFeedLinkScheme("https"))
        assertFalse(isFeedLinkScheme(null))
    }
}
