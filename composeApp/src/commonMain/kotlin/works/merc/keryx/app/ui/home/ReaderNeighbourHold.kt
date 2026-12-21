package works.merc.keryx.app.ui.home

import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import works.merc.keryx.app.core.READER_HEADER_PAINT_TIMEOUT_MS
import works.merc.keryx.app.presentation.article.ReaderLoadingIndicator

/**
 * Whether the page on screen in the narrow layout's reader carousel has pushed the document it will
 * show for the current selection — its article's full document, or a document with no body to wait
 * for (the "no content" notice). One instance per selection ([ArticleWebViewCarousel] makes a new one
 * whenever the selected article changes); [settled] only ever goes from false to true.
 *
 * A neighbour the carousel preloads out of sight holds its own full document until this settles
 * ([ReaderDocumentPusher.request]'s `holdUntilOnScreenSettled`): the page on screen pushes its full
 * document only after its header has painted ([works.merc.keryx.app.presentation.article.ReaderHeaderBeforeBody]),
 * and a neighbour pushing at once would start its requests first. When both load the same script URL,
 * the engine makes the later request wait for the earlier one, so the article the user opened would
 * wait for a script its neighbour asked for.
 *
 * Because each selection gets its own instance, handed down through the same composition that changes
 * the selection, a neighbour deciding whether to hold never sees an earlier selection's settlement,
 * whichever page's effect runs first, and a late [settle] of an earlier selection reaches no wait of
 * the current one.
 */
@Stable
internal class ReaderOnScreenSettlement {
    /** Whether the page on screen has pushed its document for this selection. */
    var settled: Boolean by mutableStateOf(false)
        private set

    /** The page on screen has pushed its document for this selection. */
    fun settle() {
        settled = true
    }
}

/**
 * The carousel's [ReaderOnScreenSettlement] for the current selection, for the reader web views inside
 * it; `null` outside the carousel (the desktop reader, a reader with no neighbours), where nothing holds.
 */
internal val LocalReaderOnScreenSettlement = compositionLocalOf<ReaderOnScreenSettlement?> { null }

/**
 * The longest a neighbour holds its full document for the page on screen. Longer than
 * [READER_HEADER_PAINT_TIMEOUT_MS], the longest the page on screen itself waits before pushing its full
 * document, so a header that never paints still has the page on screen push first; the extra second
 * covers its probe answering late.
 */
internal const val READER_NEIGHBOUR_HOLD_TIMEOUT_MS = READER_HEADER_PAINT_TIMEOUT_MS + 1_000L

/**
 * Whether a page on screen has settled: the document it last pushed ([pushedDocument], `null` while a
 * header or a held document stands in for it) is the one it is given now ([html]), and that document is
 * not a header waiting for its article's body ([bodyPending]) — the body's own document follows it.
 */
internal fun readerOnScreenSettled(pushedDocument: String?, html: String, bodyPending: Boolean): Boolean =
    !bodyPending && pushedDocument == html

/**
 * Waits, for a neighbour holding its full document, until it may push it: the page on screen has
 * settled ([settled] — read afresh each time, so it follows the current selection's settlement), this
 * page has itself come on screen ([isOnScreen]), or [READER_NEIGHBOUR_HOLD_TIMEOUT_MS] has passed; then
 * calls [release].
 *
 * [release] runs right where the condition was seen to hold, with no suspension in between: resuming the
 * caller first would take a dispatch, in which the selection could change — a page kept as a neighbour of
 * the new selection is given nothing new, so its hold token would still be current, and it would push
 * ahead of a page on screen that has not settled.
 *
 * Meanwhile the loading indicator, whose delay started when the held request was made, is revealed
 * through [onVisibilityChanged] once that delay has passed, as for a header stage: the page may come on
 * screen during the wait, and its bar must then be up.
 */
internal suspend fun awaitReaderNeighbourRelease(
    settled: () -> Boolean,
    isOnScreen: () -> Boolean,
    indicator: ReaderLoadingIndicator,
    nowMillis: () -> Long,
    onVisibilityChanged: (Boolean) -> Unit,
    release: () -> Unit,
) = coroutineScope {
    onVisibilityChanged(indicator.isVisible(nowMillis()))
    val reveal = launch {
        val wait = indicator.millisUntilVisible(nowMillis()) ?: return@launch
        delay(wait)
        onVisibilityChanged(indicator.isVisible(nowMillis()))
    }
    val releasedOnSettle = withTimeoutOrNull(READER_NEIGHBOUR_HOLD_TIMEOUT_MS) {
        snapshotFlow { settled() || isOnScreen() }.first { it }
        release()
    }
    // At the timeout the hold is released whatever the selection is, so the dispatch before this changes nothing.
    if (releasedOnSettle == null) release()
    reveal.cancel()
}
