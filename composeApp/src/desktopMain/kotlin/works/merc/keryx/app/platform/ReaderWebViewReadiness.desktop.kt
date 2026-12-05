package works.merc.keryx.app.platform

import io.github.kdroidfilter.webview.web.LoadingState

/** Ready once the library's poll has seen the native view report ready — see the `expect`'s KDoc. */
actual fun isReaderWebViewReady(loadingState: LoadingState, viewCreated: Boolean): Boolean =
    viewCreated && loadingState !is LoadingState.Initializing
