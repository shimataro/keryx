package works.merc.keryx.app.presentation.home

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import works.merc.keryx.app.core.ARTICLE_CONTENT_CACHE_LIMIT
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.runCatchingUnlessCancelled
import works.merc.keryx.app.data.local.db.Articles
import works.merc.keryx.app.data.local.isVisible
import works.merc.keryx.app.domain.ArticleReaderRow
import works.merc.keryx.app.domain.isBodyMissing
import works.merc.keryx.app.domain.toReaderRow

private const val TAG = "ArticleContentCache"

/**
 * Drops the oldest entries until [rows] is back within [limit], keeping insertion order.
 *
 * Insertion order alone is enough and a true LRU's move-to-end is deliberately left out:
 * re-ordering on every hit would emit a new map — recomposing every reader page — each time a page
 * composes, to protect a working set (three pages) that already sits far below the cap.
 */
internal fun trimmedToCacheLimit(
    rows: Map<String, ArticleReaderRow>,
    limit: Int,
): Map<String, ArticleReaderRow> =
    if (rows.size <= limit) rows
    else rows.entries.drop(rows.size - limit).associate { it.key to it.value }

/**
 * The article bodies the reader's pager is holding ready, keyed by article id.
 *
 * The pager composes the pages either side of the one on screen
 * (`beyondViewportPageCount = 1`), and those need a body the list row does not carry. Split out of
 * `HomeViewModel` because it is a self-contained piece of state with its own lifecycle, and
 * because it can then be tested without standing up the whole ViewModel.
 *
 * **Loading a body is not selecting it.** [load] must be a plain read; `HomeViewModel.selectArticle`
 * remains the only path that marks an article read, so a page the user has not swiped to stays
 * unread.
 *
 * @param scope The scope lookups run on. Every mutation of this class's state happens on it, which
 *   is what lets [inFlight] and [rows] be read and written without further synchronization.
 * @param dispatcher Where the (blocking) DB read itself runs — never [scope]'s own dispatcher.
 * @param limit How many bodies to keep; see [trimmedToCacheLimit].
 * @param load Reads one article by id, or returns `null` when it no longer exists. A failure is
 *   logged and leaves no row, so the next [request] for the id retries; see [request].
 */
class ArticleContentCache(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val limit: Int = ARTICLE_CONTENT_CACHE_LIMIT,
    private val load: suspend (String) -> Articles?,
) {
    private val _rows = MutableStateFlow<Map<String, ArticleReaderRow>>(emptyMap())
    val rows: StateFlow<Map<String, ArticleReaderRow>> = _rows.asStateFlow()

    private val _unavailable = MutableStateFlow<Set<String>>(emptySet())

    /**
     * Ids whose latest lookup ended without a row — it failed, found nothing, or found the row no
     * longer visible (deleted and not starred) or without its text ([isBodyMissing]) — and for which no new lookup has started since, so the
     * page showing one no longer waits for a body that is not coming (`readerPageBodyPending`). An id
     * leaves it when a [request] starts a new lookup for it (the page waits again while that runs),
     * once its row lands ([rows]), and on [clear]; it is added back if that new lookup also ends
     * without a row.
     */
    val unavailable: StateFlow<Set<String>> = _unavailable.asStateFlow()

    /**
     * The lookups running, by article id, so a recomposition cannot queue a second one. A lookup whose own token is no
     * longer here was disowned — [clear] dropped everything, [arrived] or [forget] settled the article meanwhile, or a
     * later lookup took its place — and whatever it ends with is dropped.
     *
     * A `MutableStateFlow` rather than a bare map so the check-and-add is a single atomic update: this
     * class's own mutations are all on [scope], but `requestArticleContent` is public on the ViewModel
     * and a future caller on another dispatcher would otherwise be able to slip between the check and
     * the add — losing a lookup, or worse, leaving an id behind forever and permanently refusing that
     * article.
     */
    private val inFlight = MutableStateFlow<Map<String, Any>>(emptyMap())

    /**
     * Holds [article], whose text has been fetched since a page asked for it: in place of a copy held from before, of a
     * lookup that did not find it, or of one still out, which may have read the row before. Nothing for an article no page
     * asked for.
     */
    fun arrived(article: Articles) {
        val id = article.id
        if (!isKnown(id)) return
        inFlight.update { it - id }
        _rows.update { trimmedToCacheLimit(it + (id to article.toReaderRow()), limit) }
        _unavailable.update { it - id }
    }

    /**
     * Drops what is held of [id], whose text turned out not to be on this device: a copy from before the article named one
     * would be shown as an article without content. Its page is [unavailable] until the text has [arrived].
     */
    fun forget(id: String) {
        if (!isKnown(id)) return
        inFlight.update { it - id }
        _unavailable.update { it + id }
        _rows.update { it - id }
    }

    /** Whether a page asked for [id] since the last [clear], as far as is still known. */
    private fun isKnown(id: String): Boolean = id in _rows.value || id in _unavailable.value || id in inFlight.value

    /**
     * Loads [id]'s body, unless it is already held or already loading.
     *
     * Starting a new lookup takes [id] out of [unavailable] before it runs, so a page whose earlier
     * lookup ended without a row waits for this one; a call that starts nothing (the body already
     * held or already loading) leaves [unavailable] alone. A lookup that fails is logged and adds no
     * row, and puts [id] back into [unavailable]; its id leaves [inFlight] all the same, so the next
     * call for it tries again.
     *
     * @param id The article to hydrate.
     */
    fun request(id: String) {
        if (id in _rows.value) return
        val lookup = Any()
        if (inFlight.updateAndGet { if (id in it) it else it + (id to lookup) }[id] !== lookup) return
        // Synchronously, before the lookup runs: the page waits for this lookup from now on. inFlight
        // admits one lookup per id, so this removal is always followed by this lookup's own result (which
        // re-adds the id if it ends without a row), never by an older one's; a disowned lookup re-adds nothing.
        _unavailable.update { it - id }
        scope.launch {
            // Best effort (docs/error-design.md): a failed lookup — its connection waited out the whole
            // busy_timeout, say — leaves the page without its body, and the next request for it (the page
            // shown again, the selection moving) retries. Let through, it would escape this launch and end
            // the app on Android and Apple. Cancellation still propagates.
            var owned = false
            val full = try {
                runCatchingUnlessCancelled { withContext(dispatcher) { load(id) } }
                    .getOrElse { e ->
                        Log.warn(TAG, "Loading a reader page's article body failed", e)
                        null
                    }
            } finally {
                // Only its own entry: once disowned, the id's may be that of a lookup started since.
                owned = inFlight.getAndUpdate { if (it[id] === lookup) it - id else it }[id] === lookup
            }
            // The reader left the composition while this was reading: the body it asked for is not
            // wanted any more, and inserting it would leave behind exactly what clear() dropped. Or the
            // article's text arrived or turned out to be missing, which this may have read the row before.
            if (!owned) return@launch
            // A sync merge can leave the row no longer visible (deleted and not starred) between the
            // page composing and this returning; rendering it would put deleted content back on screen,
            // the same thing HomeViewModel.selectArticle's own guard prevents for the selection.
            // One whose text is not on this device has nothing to hold ready either: it is fetched once the
            // article is selected, and [arrived] then adds it.
            if (full == null || !full.isVisible || full.isBodyMissing) {
                _unavailable.update { it + id }
                return@launch
            }
            _rows.update { trimmedToCacheLimit(it + (id to full.toReaderRow()), limit) }
            _unavailable.update { it - id }
        }
    }

    /**
     * Forgets every held body and every [unavailable] id, and disowns every lookup still running.
     *
     * Called when the reader leaves the composition: nothing is holding these pages open any more,
     * and without this the bodies of every article paged past would stay resident for the
     * ViewModel's whole life. A lookup in flight has to be disowned along with them, or it would
     * insert its row *after* the map was emptied — leaving resident precisely the body this exists
     * to drop. Emptying [inFlight] is what disowns it, and lets the article be asked for again once
     * the reader comes back.
     */
    fun clear() {
        inFlight.value = emptyMap()
        _rows.value = emptyMap()
        _unavailable.value = emptySet()
    }
}
