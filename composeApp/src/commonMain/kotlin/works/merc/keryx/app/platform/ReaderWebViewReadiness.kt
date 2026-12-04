package works.merc.keryx.app.platform

import io.github.kdroidfilter.webview.web.LoadingState

/**
 * Whether the article reader's native web view can take a document now, given the library's
 * [loadingState] and whether the library has created its view yet ([viewCreated], its
 * `WebViewState.webView` being set).
 *
 * The reader hands the library no content of its own (`WebContent.NavigatorOnly`), so the library
 * starts no load, and its loading state means something different per platform:
 * - Desktop polls the native view and leaves `Initializing` once it reports ready, load or no load;
 *   a document pushed before that is lost, so readiness waits for it.
 * - Android leaves `Initializing` only when a page starts loading, which with no content of its own
 *   never happens before the reader's first push; an `android.webkit.WebView` takes a document as soon
 *   as it exists, so readiness is the view having been created.
 */
expect fun isReaderWebViewReady(loadingState: LoadingState, viewCreated: Boolean): Boolean
