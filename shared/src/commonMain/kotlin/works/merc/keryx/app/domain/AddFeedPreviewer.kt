package works.merc.keryx.app.domain

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudDataIncompatibleException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.DiscoveredFeedLink
import works.merc.keryx.app.core.FEED_GUESS_PATHS
import works.merc.keryx.app.core.FEED_GUESS_TIMEOUT_MS
import works.merc.keryx.app.core.FeedDiscoveryException
import works.merc.keryx.app.core.FeedFetchException
import works.merc.keryx.app.core.FeedNotFoundException
import works.merc.keryx.app.core.FeedParseException
import works.merc.keryx.app.core.FeedTimeoutException
import works.merc.keryx.app.core.NextcloudServerException
import works.merc.keryx.app.core.NoFeedOnSiteException
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SchemaVersionException
import works.merc.keryx.app.core.SyncConflictException
import works.merc.keryx.app.core.UpdateException
import works.merc.keryx.app.core.valueOrNull
import works.merc.keryx.app.data.remote.FetchedFeed
import works.merc.keryx.app.data.remote.UrlResolver

/**
 * The add-feed dialog's preview: what a typed URL is — a feed, a page linking to feeds, or neither,
 * in which case the page's site is searched. It reads nothing from the database and writes nothing,
 * so the app ([AddFeedPreviewResolver]) and the Apple share extension (`ShareExtensionSdk`, which has
 * no database) run the same code.
 *
 * @param previewFeed Fetches a URL as a feed, each request taking at most the given time, tried once
 *   (`null`: the read timeout setting, with its usual retry) — `FeedFetcher.fetchForPreview`.
 * @param guessTimeoutMillis How long each request of the site search may take
 *   ([FEED_GUESS_TIMEOUT_MS]; shorter in tests).
 */
class AddFeedPreviewer(
    private val previewFeed: suspend (url: String, requestTimeoutMillis: Long?) -> Result<FetchedFeed>,
    private val guessTimeoutMillis: Long = FEED_GUESS_TIMEOUT_MS,
) {
    /**
     * Previews [rawUrl] and maps the outcome for the add-feed dialog. Handles scheme resolution
     * (prepending `https://`, then retrying with `http://` when the user typed no scheme and the
     * https attempt failed for a non-discovery reason) and turns a [FeedDiscoveryException] into a
     * list of candidate feed links. The returned [AddFeedPreview.Single.resolvedUrl] is the actual
     * URL that resolved, so the dialog can both display it and subscribe with it.
     */
    suspend fun resolvePreview(rawUrl: String): AddFeedPreview {
        val trimmed = rawUrl.trim()
        val hadScheme = UrlResolver.hasScheme(trimmed)
        var attemptUrl = UrlResolver.withDefaultScheme(trimmed)
        var result = previewFeed(attemptUrl, null)
        if (!hadScheme && result is Result.Err && result.exception !is FeedDiscoveryException) {
            val httpUrl = "http://$trimmed"
            val httpResult = previewFeed(httpUrl, null)
            // A page that answered over https keeps its https site for the site search below unless http
            // served a feed or a page linking to one — also when http served a page too, or failed.
            val httpFoundFeed = httpResult is Result.Ok ||
                (httpResult is Result.Err && httpResult.exception is FeedDiscoveryException)
            if (result.exception !is FeedParseException || httpFoundFeed) result = httpResult
            if (httpResult is Result.Ok) attemptUrl = httpUrl
        }
        return when (val r = result) {
            is Result.Ok -> AddFeedPreview.Single(
                resolvedUrl = attemptUrl,
                title = r.value.title ?: attemptUrl,
                articleCount = r.value.articles.size,
            )
            is Result.Err -> when (val ex = r.exception) {
                is FeedDiscoveryException -> AddFeedPreview.Multiple(ex.candidates)
                is FeedParseException ->
                    // The site of the page actually fetched: http when only http answered, the target's
                    // after a redirect to another site.
                    guessSiteFeeds(ex.pageUrl ?: UrlResolver.withDefaultScheme(trimmed))
                        ?.let { AddFeedPreview.Multiple(it) }
                        // A web page with no feed on its site says so; a broken feed keeps its own error.
                        ?: AddFeedPreview.Failed(if (ex.notAFeed) NoFeedOnSiteException() else ex)
                is FeedFetchException, is NoFeedOnSiteException, is FeedTimeoutException, is FeedNotFoundException,
                is CloudAuthException, is CloudStorageException, is SyncConflictException,
                is SchemaVersionException, is CloudDataIncompatibleException, is UpdateException,
                is NextcloudServerException,
                -> AddFeedPreview.Failed(ex)
            }
        }
    }

    /**
     * Looks for the feed of the site [pageUrl] belongs to, once [pageUrl] turned out to be neither a
     * feed nor a page linking to one (typically an article shared from a browser). [pageUrl] is the page
     * actually fetched ([FeedParseException.pageUrl]) — after any redirect, and with the scheme that
     * answered — so the search covers that page's site, not the one typed: first the links the
     * site's top page advertises, then [FEED_GUESS_PATHS] on the same site, fetched at once. Only the
     * add-feed preview does this — a refresh never guesses. Each of these requests is tried once, for at
     * most [guessTimeoutMillis]: a guess nothing answers must not hold the preview for a feed's full
     * timeout.
     *
     * Every guess is returned as a candidate, never subscribed or shown as the one feed, so the user
     * sees the URL it came from and picks. Candidates that are one feed — the same URL once a permanent
     * redirect is followed, or the same title and first article link (a site serving one feed at both
     * `/feed` and `/rss`) — are listed once, the first in [FEED_GUESS_PATHS] order.
     *
     * Cancelling the preview cancels the requests still running: they run in this call's own scope.
     *
     * @return The candidates, or `null` when none turned up.
     */
    private suspend fun guessSiteFeeds(pageUrl: String): List<DiscoveredFeedLink>? {
        val origin = UrlResolver.origin(pageUrl) ?: return null
        if (!UrlResolver.isTopPage(pageUrl)) {
            topPageFeeds("$origin/")?.let { return it }
        }
        val guessed: List<Pair<String, FetchedFeed?>> = coroutineScope {
            FEED_GUESS_PATHS.map { path ->
                val url = origin + path
                async { url to previewFeed(url, guessTimeoutMillis).valueOrNull }
            }.awaitAll()
        }
        return distinctCandidates(guessed).ifEmpty { null }
    }

    /**
     * The feeds the site's top page [root] is or links to, or `null` when it is neither (or could not
     * be fetched), in which case the usual feed addresses are tried next.
     */
    private suspend fun topPageFeeds(root: String): List<DiscoveredFeedLink>? =
        when (val top = previewFeed(root, guessTimeoutMillis)) {
            is Result.Ok -> listOf(DiscoveredFeedLink(url = root, title = top.value.title))
            is Result.Err -> when (val ex = top.exception) {
                is FeedDiscoveryException -> ex.candidates
                else -> null
            }
        }

    /**
     * The guesses that turned up a feed, in [FEED_GUESS_PATHS] order, each feed once: the same URL once a
     * permanent redirect is followed, or the same title and first article link, counts as one feed.
     */
    private fun distinctCandidates(guessed: List<Pair<String, FetchedFeed?>>): List<DiscoveredFeedLink> {
        val seenUrls = mutableSetOf<String>()
        val seenFeeds = mutableSetOf<Pair<String, String>>()
        return guessed.mapNotNull { (requested, feed) ->
            if (feed == null) return@mapNotNull null
            val url = feed.redirectUrl ?: requested
            val title = feed.title
            val firstLink = feed.articles.firstOrNull()?.url
            val sameFeed = if (title != null && firstLink != null) title to firstLink else null
            if (!seenUrls.add(url) || (sameFeed != null && !seenFeeds.add(sameFeed))) return@mapNotNull null
            DiscoveredFeedLink(url = url, title = title)
        }
    }
}
