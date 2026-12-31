package works.merc.keryx.app.presentation.home

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate

/**
 * Hands a feed URL that arrived from outside the app — a link shared to Keryx from another app
 * (Android's `ACTION_SEND`, the Apple share extension's inbox) or a `feed:` link the app was opened
 * with — to the Add feed dialog, pre-filled. Every UI and every such route goes through this one
 * holder.
 *
 * The dialog belongs to Home and must never open over first-run Setup, so a request made while
 * Setup is showing is **latched** and released only once Home is showing; the last request wins (a
 * later one replaces an unreleased earlier one). Each UI's Home is the one consumer: it watches
 * [pending], calls [release] and opens the dialog with the returned URL. Nothing is ever subscribed
 * from here — the user confirms in the dialog.
 *
 * App-scoped Koin singleton (`presentationModule`).
 */
class AddFeedRequests {
    private val _pending = MutableStateFlow<String?>(null)

    /** The URL waiting to be released, if any. */
    val pending: StateFlow<String?> = _pending.asStateFlow()

    /** Asks for the Add feed dialog pre-filled with [url], replacing any request still waiting. */
    fun request(url: String) {
        _pending.value = url
    }

    /**
     * Hands out (and clears) the pending URL when [homeShowing]; returns `null` and keeps the request
     * latched otherwise.
     */
    fun release(homeShowing: Boolean): String? {
        if (!homeShowing) return null
        return _pending.getAndUpdate { null }
    }
}
