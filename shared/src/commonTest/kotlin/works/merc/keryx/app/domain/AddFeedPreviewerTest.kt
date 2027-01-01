package works.merc.keryx.app.domain

import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.DiscoveredFeedLink
import works.merc.keryx.app.core.FEED_GUESS_PATHS
import works.merc.keryx.app.core.FeedDiscoveryException
import works.merc.keryx.app.core.FeedFetchException
import works.merc.keryx.app.core.FeedParseException
import works.merc.keryx.app.core.NoFeedOnSiteException
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.data.remote.FetchedFeed
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * [AddFeedPreviewer] on its own, given only a fetch function — as the share extension runs it, with no
 * database. The resolver-level behavior (http fallback, redirects, the site search's details) is
 * covered against a real fetcher in `AddFeedPreviewResolverTest`.
 */
class AddFeedPreviewerTest {
    private val guessTimeout = 1_234L

    /** The URLs asked for, with the timeout each was given. */
    private val requests = mutableListOf<Pair<String, Long?>>()

    private fun previewer(answer: (String) -> Result<FetchedFeed>) =
        AddFeedPreviewer({ url, timeout ->
            requests += url to timeout
            answer(url)
        }, guessTimeout)

    @Test
    fun aFeedIsPreviewedAsTheOneFeed() = runTest {
        val preview = previewer { Result.Ok(FetchedFeed(title = "Feed")) }.resolvePreview("https://ex.com/rss")

        assertEquals(AddFeedPreview.Single("https://ex.com/rss", "Feed", 0), preview)
        assertEquals(listOf<Pair<String, Long?>>("https://ex.com/rss" to null), requests)
    }

    @Test
    fun aPageLinkingToFeedsOffersThemAsCandidates() = runTest {
        val links = listOf(DiscoveredFeedLink("https://ex.com/feed.xml", "RSS"))

        val preview = previewer { Result.Err(FeedDiscoveryException(links)) }.resolvePreview("https://ex.com/")

        assertEquals(AddFeedPreview.Multiple(links), preview)
    }

    @Test
    fun theSiteSearchGivesEachRequestTheGuessTimeout() = runTest {
        val page = "https://ex.com/post/1"
        val preview = previewer { url ->
            when (url) {
                page -> Result.Err(FeedParseException("page", notAFeed = true, pageUrl = page))
                "https://ex.com/feed" -> Result.Ok(FetchedFeed(title = "Guessed"))
                else -> Result.Err(FeedFetchException("404", statusCode = 404))
            }
        }.resolvePreview(page)

        assertEquals(AddFeedPreview.Multiple(listOf(DiscoveredFeedLink("https://ex.com/feed", "Guessed"))), preview)
        val searched = requests.drop(1)
        assertEquals(1 + FEED_GUESS_PATHS.size, searched.size)
        assertTrue(searched.all { it.second == guessTimeout }, "every site-search request gets the guess timeout: $searched")
    }

    @Test
    fun aPageWithNoFeedOnItsSiteSaysSo() = runTest {
        val page = "https://ex.com/post/1"
        val preview = previewer { url ->
            if (url == page) {
                Result.Err(FeedParseException("page", notAFeed = true, pageUrl = page))
            } else {
                Result.Err(FeedFetchException("404", statusCode = 404))
            }
        }.resolvePreview(page)

        assertIs<NoFeedOnSiteException>(assertIs<AddFeedPreview.Failed>(preview).exception)
    }

    @Test
    fun aFetchFailureIsShownAsItIs() = runTest {
        val failure = FeedFetchException("500", statusCode = 500)

        val preview = previewer { Result.Err(failure) }.resolvePreview("https://ex.com/rss")

        assertEquals(AddFeedPreview.Failed(failure), preview)
    }
}
