package works.merc.keryx.app.presentation.home

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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
     * Ids whose lookup is running, so a recomposition cannot queue a second one.
     *
     * A `MutableStateFlow` rather than a bare `MutableSet` so the check-and-add is a single atomic
     * update: this class's own mutations are all on [scope], but `requestArticleContent` is public
     * on the ViewModel and a future caller on another dispatcher would otherwise be able to slip
     * between the check and the add — losing a lookup, or worse, leaving an id in the set forever
     * and permanently refusing that article.
     */
    private val inFlight = MutableStateFlow<Set<String>>(emptySet())

    /**
     * Bumped by [clear], so a lookup that was already running when the cache was emptied can tell
     * that its result is no longer wanted.
     *
     * A `MutableStateFlow` for the same reason [inFlight] is one: [request] is reachable through
     * `HomeViewModel.requestArticleContent`, which a future caller could invoke off [scope].
     */
    private val generation = MutableStateFlow(0)

    /**
     * Holds [article], whose text a lookup of its page did not find here and which has been fetched since — or whose
     * lookup is still out, and may have read the row before. Nothing for an article no page asked for.
     */
    fun arrived(article: Articles) {
        if (article.id !in _unavailable.value && article.id !in inFlight.value) return
        _rows.update { trimmedToCacheLimit(it + (article.id to article.toReaderRow()), limit) }
        _unavailable.update { it - article.id }
    }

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
        val startedGeneration = generation.value
        var started = false
        inFlight.update { current ->
            if (id in current) current else { started = true; current + id }
        }
        if (!started) return
        // Synchronously, before the lookup runs: the page waits for this lookup from now on. inFlight
        // admits one lookup per id within a generation, so this removal is always followed by this
        // lookup's own result (which re-adds the id if it ends without a row), never by an older one's;
        // a lookup clear() disowned no longer matches the generation and re-adds nothing.
        _unavailable.update { it - id }
        scope.launch {
            // Best effort (docs/error-design.md): a failed lookup — its connection waited out the whole
            // busy_timeout, say — leaves the page without its body, and the next request for it (the page
            // shown again, the selection moving) retries. Let through, it would escape this launch and end
            // the app on Android and Apple. Cancellation still propagates.
            val full = try {
                runCatchingUnlessCancelled { withContext(dispatcher) { load(id) } }
                    .getOrElse { e ->
                        Log.warn(TAG, "Loading a reader page's article body failed", e)
                        // Not once the cache was cleared: the result belongs to a reader that is gone.
                        if (generation.value == startedGeneration) _unavailable.update { it + id }
                        return@launch
                    }
            } finally {
                // A clear() has already emptied the whole set; removing this id would take out a
                // lookup the returning reader has since started for the very same article.
                if (generation.value == startedGeneration) inFlight.update { it - id }
            }
            // The reader left the composition while this was reading: the body it asked for is not
            // wanted any more, and inserting it would leave behind exactly what clear() dropped.
            if (generation.value != startedGeneration) return@launch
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
     * to drop. [inFlight] is emptied in the same breath: those disowned lookups no longer clear
     * their own ids, and an id left behind there would refuse that article for good once the reader
     * comes back.
     */
    fun clear() {
        generation.update { it + 1 }
        inFlight.value = emptySet()
        _rows.value = emptyMap()
        _unavailable.value = emptySet()
    }
}
