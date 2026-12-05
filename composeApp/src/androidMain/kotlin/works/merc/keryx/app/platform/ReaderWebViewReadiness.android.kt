package works.merc.keryx.app.platform

import io.github.kdroidfilter.webview.web.LoadingState

/**
 * Ready as soon as the view exists: [loadingState] stays `Initializing` until a page starts loading,
 * which only the reader's own push starts — see the `expect`'s KDoc.
 */
actual fun isReaderWebViewReady(loadingState: LoadingState, viewCreated: Boolean): Boolean = viewCreated
