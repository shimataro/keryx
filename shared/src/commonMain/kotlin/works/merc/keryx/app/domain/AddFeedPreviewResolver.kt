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
import works.merc.keryx.app.core.KeryxException
import works.merc.keryx.app.core.NextcloudServerException
import works.merc.keryx.app.core.NoFeedOnSiteException
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SchemaVersionException
import works.merc.keryx.app.core.SyncConflictException
import works.merc.keryx.app.core.UpdateException
import works.merc.keryx.app.core.valueOrNull
import works.merc.keryx.app.data.local.db.Feeds
import works.merc.keryx.app.data.remote.FetchedFeed
import works.merc.keryx.app.data.remote.UrlResolver

/** Outcome of [AddFeedPreviewResolver.resolvePreview] for the add-feed dialog. */
sealed interface AddFeedPreview {
    /** A single feed resolved directly. [title] falls back to [resolvedUrl] when the feed is untitled. */
    data class Single(val resolvedUrl: String, val title: String, val articleCount: Int) : AddFeedPreview

    /** The URL pointed at an HTML page advertising multiple feeds; the user picks which to subscribe. */
    data class Multiple(val candidates: List<DiscoveredFeedLink>) : AddFeedPreview

    /** Preview failed for a non-discovery reason. */
    data class Failed(val exception: KeryxException) : AddFeedPreview
}

/**
 * Tally returned by [AddFeedPreviewResolver.subscribeFeeds].
 *
 * @param feedIds The ids of every successfully subscribed feed, in request order (including an
 *   already-subscribed URL that resolved to its existing feed).
 */
data class SubscribeOutcome(
    val successCount: Int,
    val failCount: Int,
    val firstError: KeryxException?,
    val feedIds: List<String>,
)

/**
 * Determines whether the add-feed dialog can enable the subscribe action.
 *
 * @param preview The current feed preview state.
 * @param selectedCandidates The feed URLs selected from a multiple-feed preview.
 * @return `true` if subscription is available for the preview, `false` otherwise.
 */
fun addFeedCanSubscribe(preview: AddFeedPreview?, selectedCandidates: Set<String>): Boolean =
    when (preview) {
        is AddFeedPreview.Single -> true
        is AddFeedPreview.Multiple -> selectedCandidates.isNotEmpty()
        is AddFeedPreview.Failed, null -> false
    }

/**
 * Determines whether the entered URL (after scheme normalization) already appears in [feeds].
 *
 * @param url The feed URL entered by the user.
 * @param feeds The current subscriptions to check against.
 * @return `true` if [url] matches an existing subscription, `false` otherwise.
 */
fun addFeedAlreadySubscribed(url: String, feeds: List<Feeds>): Boolean =
    addFeedAlreadySubscribed(url, feeds.mapTo(HashSet()) { it.url })

/**
 * Determines whether the entered URL (after scheme normalization) is one of [subscribedUrls] — the
 * same check as the `List<Feeds>` overload, for a caller that already holds the subscribed URLs as a
 * set (the Apple app keeps one, rebuilt only when the feed list's structure changes, rather than
 * scanning every bridged `Feeds` per keystroke).
 *
 * @param url The feed URL entered by the user.
 * @param subscribedUrls The `url` of every current subscription.
 * @return `true` if [url] matches an existing subscription, `false` otherwise.
 */
fun addFeedAlreadySubscribed(url: String, subscribedUrls: Set<String>): Boolean =
    url.isNotBlank() && UrlResolver.withDefaultScheme(url) in subscribedUrls

/**
 * Preview/subscribe orchestration for the add-feed dialog, split out of `HomeViewModel` to keep
 * its surface smaller.
 */
class AddFeedPreviewResolver(
    private val feedRepository: FeedRepository,
    private val tagRepository: TagRepository,
    /** How long each request of the site search may take ([FEED_GUESS_TIMEOUT_MS]; shorter in tests). */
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
        var result = feedRepository.previewFeed(attemptUrl)
        if (!hadScheme && result is Result.Err && result.exception !is FeedDiscoveryException) {
            val httpUrl = "http://$trimmed"
            val httpResult = feedRepository.previewFeed(httpUrl)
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
                async { url to feedRepository.previewFeed(url, guessTimeoutMillis).valueOrNull }
            }.awaitAll()
        }
        return distinctCandidates(guessed).ifEmpty { null }
    }

    /**
     * The feeds the site's top page [root] is or links to, or `null` when it is neither (or could not
     * be fetched), in which case the usual feed addresses are tried next.
     */
    private suspend fun topPageFeeds(root: String): List<DiscoveredFeedLink>? =
        when (val top = feedRepository.previewFeed(root, guessTimeoutMillis)) {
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

    /**
     * Subscribes to every URL in [urls], returning the success/failure tally and the first error.
     *
     * @param folderId The folder brand-new feeds should be filed into, or `null` for no folder.
     * @param afterFeedId The feed the first brand-new subscription should be inserted directly
     *   after, or `null` to append it at the end of its group. Each subsequent URL in [urls] then
     *   chains off the feed just subscribed before it, so a multi-URL batch lands in input order
     *   right after [afterFeedId] rather than being reversed or piling up at the group's end. A URL
     *   that resolves to an already-active feed does not advance this chain (see below).
     * @param beforeFeedId The feed the first brand-new subscription should be inserted directly
     *   *before*, or `null`. Used when a folder — rather than a specific feed — is selected, so the
     *   new feed lands at the start of that folder; falls back to appending at the end of the group
     *   when the named feed isn't in it. Subsequent URLs chain off [afterFeedId] as above, so a
     *   multi-URL batch still lands in input order rather than reversed.
     * @param tagId The tag to attach to brand-new subscriptions, or `null` to attach none. Unlike
     *   the position anchors above — which only apply to the first URL and then chain — this
     *   applies to *every* newly created feed in the batch, since a tag is a classification rather
     *   than a position.
     *
     * A URL that resolves to a feed the user is already actively subscribed to (or that a prior
     * entry in this same batch just resubscribed) is left untouched: its own position and tags are
     * preserved, it does not consume [afterFeedId]/[beforeFeedId] for the next URL, and it is not
     * tagged with [tagId]. Otherwise a repeated or already-subscribed URL in the batch would bump
     * later brand-new feeds off the selected insertion point and tag a feed the user never asked to
     * classify.
     */
    suspend fun subscribeFeeds(
        urls: List<String>,
        folderId: String? = null,
        afterFeedId: String? = null,
        beforeFeedId: String? = null,
        tagId: String? = null,
    ): SubscribeOutcome {
        var insertAfter = afterFeedId
        var insertBefore = beforeFeedId
        val results = urls.map { url ->
            val subscription = feedRepository.subscribeFeedTracked(url, folderId, insertAfter, insertBefore)
            val feed = subscription.result.valueOrNull
            if (subscription.wasNewlyCreated && feed != null) {
                insertAfter = feed.id
                insertBefore = null
                if (tagId != null) tagRepository.setFeedTag(feed.id, tagId, attached = true)
            }
            subscription.result
        }
        val feedIds = results.mapNotNull { it.valueOrNull?.id }
        return SubscribeOutcome(
            successCount = feedIds.size,
            failCount = results.size - feedIds.size,
            firstError = results.filterIsInstance<Result.Err>().firstOrNull()?.exception,
            feedIds = feedIds,
        )
    }
}
