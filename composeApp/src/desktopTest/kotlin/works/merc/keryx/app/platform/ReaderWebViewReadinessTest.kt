package works.merc.keryx.app.platform

import io.github.kdroidfilter.webview.web.LoadingState
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Desktop's [isReaderWebViewReady]: a document pushed before the native view reports ready is lost,
 * so the reader waits for the library's poll to leave `Initializing` — and no longer, since the article
 * on screen can keep the view loading indefinitely (its script setting `location`).
 */
class ReaderWebViewReadinessTest {
    @Test
    fun notReadyWhileTheNativeViewIsInitializing() {
        assertFalse(isReaderWebViewReady(LoadingState.Initializing, viewCreated = true))
    }

    @Test
    fun notReadyBeforeTheLibraryHasCreatedItsView() {
        assertFalse(isReaderWebViewReady(LoadingState.Finished, viewCreated = false))
    }

    @Test
    fun readyWhileAnotherDocumentIsStillLoading() {
        assertTrue(isReaderWebViewReady(LoadingState.Loading(0.5f), viewCreated = true))
    }

    @Test
    fun readyOnceFinished() {
        assertTrue(isReaderWebViewReady(LoadingState.Finished, viewCreated = true))
    }
}
