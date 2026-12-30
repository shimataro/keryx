package works.merc.keryx.app.ui.home

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.stringResource
import works.merc.keryx.app.presentation.article.ReaderLoadingIndicator
import works.merc.keryx.app.resources.Res
import works.merc.keryx.app.resources.article_loading

/**
 * Whether the reader on screen is showing its loading indicator, as the reader web view reports it
 * to the detail pane's toolbar, which draws the bar ([ReaderLoadingBar]). Each reader web view decides
 * its own visibility (`ReaderLoadingIndicator`, `:shared`); only the one on screen reports it, so in
 * the narrow layout's carousel a neighbour still loading off screen never shows the bar.
 *
 * Reports are owned: [release] clears only its own report, so a page that stops being the one on
 * screen cannot hide the bar after the page now on screen has reported, whichever runs first.
 */
@Stable
internal class ReaderLoadingReport {
    /** Whether the bar shows. */
    var visible: Boolean by mutableStateOf(false)
        private set

    private var owner: Any? = null

    /** [owner], the reader on screen, reports whether its bar shows. */
    fun report(owner: Any, visible: Boolean) {
        this.owner = owner
        this.visible = visible
    }

    /** [owner] is no longer on screen (or is gone): clears the bar if the last report was its own. */
    fun release(owner: Any) {
        if (this.owner !== owner) return
        this.owner = null
        visible = false
    }
}

/** The detail pane's [ReaderLoadingReport], for the reader web view inside it; null outside a pane. */
internal val LocalReaderLoadingReport = staticCompositionLocalOf<ReaderLoadingReport?> { null }

/**
 * The reader's loading indicator: an indeterminate [LinearProgressIndicator] the caller aligns to the
 * reader toolbar's bottom edge, inside the toolbar's own bounds, so showing or hiding it never moves
 * anything (`external-spec.md` §9, "Least surprise"). Drawn in the toolbar rather than over the
 * reader because the desktop reader is a heavyweight native view that Compose cannot draw over.
 * Labelled for screen readers, with no live-region announcement.
 */
@Composable
internal fun ReaderLoadingBar(visible: Boolean, modifier: Modifier = Modifier) {
    if (!visible) return
    val label = stringResource(Res.string.article_loading)
    LinearProgressIndicator(modifier.fillMaxWidth().semantics { contentDescription = label })
}

/**
 * Shows the bar once [indicator]'s delay has passed, whether or not a probe is still waiting for its
 * answer: launched beside the polling of [trackReaderDocumentParse] and [awaitReaderHeaderPaint], each
 * of which ends the returned job in its own way. Does nothing when the indicator is not due to show.
 */
internal fun CoroutineScope.launchLoadingReveal(
    indicator: ReaderLoadingIndicator,
    nowMillis: () -> Long,
    onVisibilityChanged: (Boolean) -> Unit,
): Job = launch {
    val wait = indicator.millisUntilVisible(nowMillis()) ?: return@launch
    delay(wait)
    onVisibilityChanged(indicator.isVisible(nowMillis()))
}

/** How often [trackReaderDocumentParse] asks the page whether its document has parsed. */
internal const val READER_DOCUMENT_PARSE_POLL_MS = 100L

/** How long one parse probe waits for the web view to answer before trying again. */
private const val READER_DOCUMENT_PARSE_PROBE_TIMEOUT_MS = 1_000L

/**
 * Follows the document of [token] (tagged with [marker], see `markReaderDocument`) until it has
 * parsed, telling [onVisibilityChanged] each time the loading indicator's visibility may have changed.
 *
 * Asks the page every [READER_DOCUMENT_PARSE_POLL_MS] with [READER_DOCUMENT_STATE_PROBE] and accepts
 * an answer only when its marker is [marker] and its `readyState` is past `"loading"`
 * ([isReaderDocumentParsed]) — the previous document, still on screen while this one loads, answers
 * with its own marker. The answer is then handed to [indicator] under [token], which accepts it only
 * while it is still the current document's. Stops asking once nothing is awaiting a parse any more
 * (parsed, abandoned, or a newer document requested); a parsed document that still waits for its body
 * (`ReaderLoadingIndicator.bodyPendingChanged`) keeps the bar's reveal scheduled, so it still shows once
 * the delay has passed. The caller's effect cancels it when a newer document is pushed.
 *
 * @param probe evaluates [READER_DOCUMENT_STATE_PROBE] in the page and hands its result to the
 *   callback (the web view's `evaluateJavaScript`).
 */
internal suspend fun trackReaderDocumentParse(
    token: Long,
    marker: String,
    indicator: ReaderLoadingIndicator,
    probe: (onResult: (String) -> Unit) -> Unit,
    nowMillis: () -> Long,
    onVisibilityChanged: (Boolean) -> Unit,
) = coroutineScope {
    onVisibilityChanged(indicator.isVisible(nowMillis()))
    val reveal = launchLoadingReveal(indicator, nowMillis, onVisibilityChanged)
    while (indicator.isAwaitingParse) {
        val probed = CompletableDeferred<String>()
        probe { probed.complete(it) }
        val result = withTimeoutOrNull(READER_DOCUMENT_PARSE_PROBE_TIMEOUT_MS) { probed.await() }
        if (result != null && isReaderDocumentParsed(result, marker)) {
            indicator.documentParsed(token)
            break
        }
        delay(READER_DOCUMENT_PARSE_POLL_MS)
    }
    // A document standing in for a body still on its way keeps the bar coming after it has parsed.
    if (indicator.millisUntilVisible(nowMillis()) == null) reveal.cancel() else reveal.join()
    onVisibilityChanged(indicator.isVisible(nowMillis()))
}
