package works.merc.keryx.app.presentation.home

import works.merc.keryx.app.data.local.db.Articles
import works.merc.keryx.app.domain.ArticleListRow
import works.merc.keryx.app.domain.ArticleReaderRow
import works.merc.keryx.app.domain.BodyProblem
import works.merc.keryx.app.domain.toReaderRow

/**
 * The pages the pager actually shows.
 *
 * Normally just [pages]. The exception is the frame — or the few frames — where the selection is
 * not in the list yet or no longer in it: the article list flow is `WhileSubscribed`, so it starts
 * empty, and a tombstone can drop the selected row. Falling back to a one-page list built from the
 * selection keeps the reader on *the same composition slot* throughout: swapping between a pager
 * and a plain reader, or between an empty pager and a full one, would tear down and rebuild the
 * page's `WebView` and visibly reload the article. Once the real list arrives, the pager's `key`
 * (the article id) keeps that page's WebView alive across the swap.
 *
 * @param pages The list rows to page through.
 * @param selected The selected article's row (`HomeViewModel.selectedArticleRow` — current the
 *   moment it is selected, before its body has loaded), or `null` when nothing is selected.
 */
fun readerPages(pages: List<ArticleListRow>, selected: ArticleListRow?): List<ArticleListRow> {
    if (selected == null) return pages
    return if (pages.any { it.id == selected.id }) pages else listOf(selected)
}

/**
 * Whether the page the pager has settled on should now become the selected article.
 *
 * [isSwipeTarget] is what confines this to a page turn the user actually asked for. `settledPage`
 * moves on its own in cases that have nothing to do with a swipe — most importantly `PagerState`
 * clamps it when the backing list shrinks below the current page, which happens whenever a search
 * narrows the list, a sync merge tombstones rows, or "unread only" hides the article just read.
 * Without this gate that clamp would select — and therefore **mark read** — whatever article
 * happened to land at the clamped index, an article the user has never seen.
 *
 * Compared by article id rather than page index for the same reason: the same index can mean a
 * different article from one emission to the next.
 *
 * A `null` [selectedId] deliberately selects nothing. A narrow tablet layout keeps the reader on
 * screen beside the list with nothing selected yet, and a pager resting on page 0 in that state
 * would otherwise open the first article without the user ever touching it.
 *
 * @param settledId The id of the page the pager has come to rest on, or `null` when there is none.
 * @param selectedId The currently selected article's id, or `null` when nothing is selected.
 * @param isSwipeTarget Whether that page is the one a committed swipe was turning to
 *   ([ArticleSwipeController.pendingSelectionPage]).
 */
fun settledPageSelects(settledId: String?, selectedId: String?, isSwipeTarget: Boolean): Boolean =
    isSwipeTarget && selectedId != null && settledId != null && settledId != selectedId

/**
 * Which page the pager should be moved to so that it shows the selected article, or `null` to
 * leave it where it is.
 *
 * This is the other direction of the same synchronization: it follows a selection made somewhere
 * else (the article list, J/K, the reader's own accessibility actions) and, because it resolves the
 * index afresh from [pages] every time they change, it is also what re-anchors the pager when the
 * backing list shifts underneath it.
 *
 * @param pages The rows the pager is showing ([ArticleReaderPaging.pages]).
 * @param selectedId The currently selected article's id, or `null` when nothing is selected.
 * @param currentPage The pager's current page index.
 * @param gestureInProgress Whether a swipe owns the pager right now
 *   ([ArticleSwipeController.gestureInProgress]) — a drag in flight is the user's own and must
 *   never be yanked elsewhere mid-gesture. Deliberately *not* `PagerState.isScrollInProgress`,
 *   which also goes false in the gap between the finger lifting and the settle animation starting.
 * @return The index to scroll to, or `null` when the pager already shows the selection, the
 *   selection is not in [pages] at all (a tombstoned row; `HomeViewModel` resolves that itself),
 *   or a gesture is in flight.
 */
fun pageIndexToRestore(
    pages: List<ArticleListRow>,
    selectedId: String?,
    currentPage: Int,
    gestureInProgress: Boolean,
): Int? {
    if (gestureInProgress || selectedId == null) return null
    val index = pages.indexOfFirst { it.id == selectedId }
    return index.takeIf { it >= 0 && it != currentPage }
}

/**
 * The bodies the reader renders, with the selected article's own fully-loaded row laid over the
 * held copies.
 *
 * The selected article is in [cached] too (the cache does not skip it), which is what keeps its
 * page rendered after a swipe moves the selection to a neighbour — without that, the page the user
 * just swiped away from would blank out and reload, losing exactly the reading position the pager
 * exists to preserve. [selected] still wins where both have it, so the page on screen shows the
 * authoritative row rather than whatever the cache read earlier.
 *
 * @param cached `HomeViewModel.articleContents`.
 * @param selected The currently selected article, or `null` when nothing is selected.
 */
fun readerContents(
    cached: Map<String, ArticleReaderRow>,
    selected: Articles?,
): Map<String, ArticleReaderRow> =
    if (selected == null) cached else cached + (selected.id to selected.toReaderRow())

/**
 * Whether the pager's page of article [id] still waits for its body — what keeps the reader's loading
 * indicator up over a page shown without one (`ReaderLoadingIndicator`). The one rule both UIs' pagers
 * follow.
 *
 * Pending from the page's first frame, before any lookup has started, until the body is there
 * ([hasBody]) or the lookup that page follows has ended without one:
 * - The selected page ([id] == [selectedId]) follows the selection's own lookup alone: it stops waiting
 *   once that lookup fails ([readerContent] the page's [ReaderContent.Header] with its body no longer
 *   pending — the iOS pager asks the held copies for the neighbours only, so the selected page's
 *   failure shows there alone). [unavailable] is ignored for it: an earlier held-copy failure of the
 *   same article says nothing about the lookup the selection is running now. Should that lookup find no
 *   visible row, `HomeViewModel.applyHydratedSelection` moves the cursor back, so the page is no longer
 *   the selected one and the rule below applies.
 * - Any other page follows its held-copy lookup ([unavailable], `HomeViewModel.articleContentsUnavailable`
 *   — failed, or found no visible row). [readerContent] does not concern it: a [ReaderContent.Header]
 *   is only ever the selected article's.
 *
 * @param id The page's article.
 * @param hasBody Whether the page has its article's body to show.
 * @param unavailable Articles whose held-copy lookup ended without a row; stops only pages that are
 *   not selected.
 * @param readerContent `HomeViewModel.readerContent`.
 * @param selectedId The currently selected article, or `null` when nothing is selected.
 */
fun readerPageBodyPending(
    id: String,
    hasBody: Boolean,
    unavailable: Set<String>,
    readerContent: ReaderContent,
    selectedId: String?,
): Boolean = when {
    hasBody -> false
    id == selectedId ->
        !(readerContent is ReaderContent.Header && readerContent.row.id == id && !readerContent.bodyPending)
    else -> id !in unavailable
}

/**
 * Why the pager's page of article [id] shows no text, or `null` when it does or still waits for it: known of the selected
 * article alone, whose text is fetched when it is not on this device ([ReaderContent.Header.problem]).
 */
fun readerPageProblem(id: String, readerContent: ReaderContent): BodyProblem? =
    (readerContent as? ReaderContent.Header)?.takeIf { it.row.id == id }?.problem
