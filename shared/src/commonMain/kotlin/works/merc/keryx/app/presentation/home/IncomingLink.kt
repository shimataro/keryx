package works.merc.keryx.app.presentation.home

private val FEED_LINK_SCHEMES = setOf("feed", "feeds")

/** Whether [scheme] is that of a `feed:` / `feeds:` link ("subscribe in your reader"), in any case. */
fun isFeedLinkScheme(scheme: String?): Boolean = scheme?.lowercase() in FEED_LINK_SCHEMES

/** What Keryx does with a request to open it that another app made — see [incomingLinkRoute]. */
enum class IncomingLinkRoute {
    /** Text shared to Keryx: the Add feed dialog opens with the URL in it ([AddFeedRequests.requestFromSharedText]). */
    SHARE,

    /** A `feed:` / `feeds:` link: the Add feed dialog opens with the feed it names ([AddFeedRequests.requestFromFeedLink]). */
    FEED_LINK,

    /** A share opened again from the list of recent apps: already handled, so taken and left alone. */
    REPLAYED_SHARE,

    /** A `feed:` link opened again from the list of recent apps: already handled, so taken and left alone. */
    REPLAYED_FEED_LINK,

    /** Anything else — a sign-in callback, an opened `.opml` file — for the handlers of those. */
    OTHER,
}

/**
 * Decides what Keryx does with a request to open it (Android's incoming `Intent`, described by plain
 * values so the decision is tested here).
 *
 * @param isShare Whether it is a share (`ACTION_SEND`).
 * @param isView Whether it opens a link or a file (`ACTION_VIEW`).
 * @param scheme The scheme of the link or file it opens, if any.
 * @param launchedFromHistory Whether the app was reopened from the list of recent apps, which hands
 *   the request that first opened it over again.
 */
fun incomingLinkRoute(isShare: Boolean, isView: Boolean, scheme: String?, launchedFromHistory: Boolean): IncomingLinkRoute =
    when {
        isShare -> if (launchedFromHistory) IncomingLinkRoute.REPLAYED_SHARE else IncomingLinkRoute.SHARE
        isView && isFeedLinkScheme(scheme) ->
            if (launchedFromHistory) IncomingLinkRoute.REPLAYED_FEED_LINK else IncomingLinkRoute.FEED_LINK
        else -> IncomingLinkRoute.OTHER
    }
