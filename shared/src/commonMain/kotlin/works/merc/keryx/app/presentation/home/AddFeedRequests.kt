package works.merc.keryx.app.presentation.home

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.updateAndGet

/**
 * Hands a feed URL that arrived from outside the app — a link shared to Keryx from another app
 * (Android's `ACTION_SEND`, the Apple share extension's inbox) or a `feed:` link the app was opened
 * with — to the Add feed dialog, pre-filled. Every UI and every such route goes through this one
 * holder.
 *
 * The dialog belongs to Home and must never open over first-run Setup, so a request made while
 * Setup is showing is **latched** until Home is showing; the last request wins (a later one replaces
 * an unreleased earlier one). Each UI's Home is the one consumer, and only watches while it is
 * showing: keyed on [pending]'s [AddFeedRequest.id], it calls [release] and opens the dialog with the
 * returned URL. Nothing is ever subscribed from here — the user confirms in the dialog.
 *
 * App-scoped Koin singleton (`presentationModule`).
 */
class AddFeedRequests {
    private val _pending = MutableStateFlow<AddFeedRequest?>(null)
    private val lastId = MutableStateFlow(0L)

    /** The request waiting to be released, if any. */
    val pending: StateFlow<AddFeedRequest?> = _pending.asStateFlow()

    /** Asks for the Add feed dialog pre-filled with [url], replacing any request still waiting. */
    fun request(url: String) {
        _pending.value = AddFeedRequest(url, lastId.updateAndGet { it + 1 })
    }

    /**
     * Asks for the Add feed dialog pre-filled with the first http(s) URL in [text], shared to Keryx from
     * another app ([extractSharedFeedUrl]); text holding none is ignored.
     */
    fun requestFromSharedText(text: String?) {
        extractSharedFeedUrl(text)?.let(::request)
    }

    /**
     * Asks for the Add feed dialog pre-filled with the feed a `feed:` / `feeds:` [link] names
     * ([feedSchemeUrl]); a link naming none is ignored.
     */
    fun requestFromFeedLink(link: String?) {
        feedSchemeUrl(link)?.let(::request)
    }

    /** Hands out (and clears) the pending URL; `null` when there is none. */
    fun release(): String? = _pending.getAndUpdate { null }?.url
}

/**
 * A request waiting in [AddFeedRequests]. [id] is new for every request, so a consumer keyed on it
 * sees each one — also two in a row with the same URL, and a request replacing another with no
 * moment in between: a [StateFlow] collector can miss the `null` between them, which would leave a
 * key built on the URL, or on whether a request is pending, unchanged.
 */
data class AddFeedRequest(val url: String, val id: Long)
