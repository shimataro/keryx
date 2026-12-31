package works.merc.keryx.app

import android.content.Intent
import org.koin.core.Koin
import works.merc.keryx.app.presentation.home.AddFeedRequests
import works.merc.keryx.app.presentation.home.IncomingLinkRoute
import works.merc.keryx.app.presentation.home.incomingLinkRoute

/**
 * Accepts a link sent to Keryx — text another app shared (`ACTION_SEND` of `text/plain`) or a
 * `feed:` / `feeds:` link opened with Keryx (`ACTION_VIEW`; see `AndroidManifest.xml`'s filters on
 * `MainActivity`) — which opens the Add feed dialog pre-filled, through [AddFeedRequests] (held until
 * Home is showing). Nothing is subscribed until the user confirms there. What to do with [intent] is
 * decided by the shared [incomingLinkRoute]: a request reopened from Recents
 * (`FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY`) is taken but not acted on again.
 *
 * Public rather than `internal` for the same reason as [handleOpmlOpenIfPresent]: `MainActivity`
 * lives in the separate `:androidApp` module.
 *
 * @return The route taken, for the caller to clear what it handled ([IncomingLinkRoute.OTHER]: not
 *   a link sent to Keryx, left to the other handlers).
 */
fun handleAddFeedLinkIfPresent(koin: Koin, intent: Intent): IncomingLinkRoute {
    val route = incomingLinkRoute(
        isShare = intent.action == Intent.ACTION_SEND,
        isView = intent.action == Intent.ACTION_VIEW,
        scheme = intent.data?.scheme,
        launchedFromHistory = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0,
    )
    when (route) {
        IncomingLinkRoute.SHARE ->
            koin.get<AddFeedRequests>().requestFromSharedText(intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString())
        IncomingLinkRoute.FEED_LINK -> koin.get<AddFeedRequests>().requestFromFeedLink(intent.dataString)
        IncomingLinkRoute.REPLAYED_SHARE, IncomingLinkRoute.REPLAYED_FEED_LINK, IncomingLinkRoute.OTHER -> Unit
    }
    return route
}
