package works.merc.keryx.app.sdk

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import works.merc.keryx.app.data.remote.FeedFetcher
import works.merc.keryx.app.di.keryxHttpClient
import works.merc.keryx.app.domain.AddFeedPreviewer
import works.merc.keryx.app.domain.SubscribeOutcome
import works.merc.keryx.app.presentation.home.AddFeedController

/**
 * The Swift entry point of the share extension (`KeryxShare`): the Add feed dialog's preview, with no
 * database, no sync and no Koin graph — only an HTTP client and the same [AddFeedPreviewer] the app
 * runs, so a link previews in the share sheet exactly as it would in the app.
 *
 * Subscribing is not done here: the extension has no database. The feeds the user confirms are handed
 * to `onConfirmed`, for the extension to leave in the App Group inbox; the app subscribes to them at
 * its next chance (`SharedSubscriptionApplier`, through [KeryxSdk.subscribeSharedFeeds]).
 *
 * One instance per share; [close] it when the extension finishes.
 */
class ShareExtensionSdk internal constructor(private val client: HttpClient) {
    constructor() : this(keryxHttpClient(Darwin))

    private val previewer = AddFeedPreviewer(FeedFetcher(client)::fetchForPreview)

    /**
     * An Add feed controller that previews [initialUrl] (once submitted) as the app would, and whose
     * subscribe step hands the chosen feed URLs to [onConfirmed] and reports them all as subscribed, so
     * the sheet closes. Swift sees it as `doNewAddFeedController` (Kotlin/Native renames a `new`-prefixed
     * method, as for [KeryxSdk.newAddFeedController]).
     */
    fun newAddFeedController(initialUrl: String, onConfirmed: (List<String>) -> Unit): AddFeedController =
        AddFeedController(
            resolvePreview = previewer::resolvePreview,
            subscribeFeeds = { urls ->
                onConfirmed(urls)
                SubscribeOutcome(successCount = urls.size, failCount = 0, firstError = null, feedIds = emptyList())
            },
            initialUrl = initialUrl,
        )

    /** Closes the HTTP client; a preview still running then fails. */
    fun close() {
        client.close()
    }
}
