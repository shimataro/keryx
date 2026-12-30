package works.merc.keryx.app.presentation.home

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import works.merc.keryx.app.domain.ArticleListRow
import works.merc.keryx.app.domain.ArticleRepository

/**
 * Holds the state behind the article list's "new articles" pill for [HomeViewModel] — which newly
 * inserted articles the user has not scrolled to yet, and the list's viewport — and makes every
 * update to it. The state transitions themselves are the pure functions beside [NewArticleTracking].
 *
 * An update that builds on the current state applies to its latest value, never to one read earlier:
 * a list, a re-key, an acknowledgement and a visibility report can come from different threads.
 */
internal class NewArticleTracker(private val articleRepository: ArticleRepository) {
    private val _tracking = MutableStateFlow(NewArticleTracking())
    val tracking: StateFlow<NewArticleTracking> = _tracking.asStateFlow()

    // The filter-selection generation [_tracking] was last reset for; -1 so the first list resets it.
    // Read and written only in [onListStart], which the list flow's one collector runs sequentially.
    private var trackedGeneration = -1L

    // The article list's viewport as of its last markVisible report — what newArticleCount measures
    // "the fresh side" against. null until the list first reports.
    private val _visibleRange = MutableStateFlow<VisibleRange?>(null)
    val visibleRange: StateFlow<VisibleRange?> = _visibleRange.asStateFlow()

    /**
     * The list flow of the filter selection [generation] is starting; call it before the filter's
     * query first runs (see [resetNewArticleTracking]).
     *
     * A user's switch to another list (a new generation) resets tracking to a fresh, unseeded
     * instance — otherwise the new filter's own existing articles would look "new" against the old
     * filter's id set. A merge re-keying the selected tag or folder keeps the generation: the list is
     * the same one under its new id, so its tracking (and the pill) carries on; an article the re-key
     * brings in is not new by insertion, so it is not counted.
     */
    fun onListStart(generation: Long) {
        if (generation != trackedGeneration) {
            trackedGeneration = generation
            resetNewArticleTracking()
        }
    }

    /**
     * Folds in a fresh raw query result [list]. Reads the database, so call it on the list query's own
     * dispatcher.
     */
    fun onList(list: List<ArticleListRow>) {
        val ids = list.mapTo(HashSet(list.size)) { it.id }
        // Only an id not seen before under this filter *and* inserted after the watermark is new —
        // the rowid lookup is what rules out an existing article re-entering the query (re-starred,
        // its feed moved into this folder/tag). It runs only when there is a candidate at all, so the
        // common re-emission (a read or star toggle) issues no extra query.
        //
        // A candidate can also be an article the list already showed under another id: a feed merge
        // moved it onto its canonical id (whose row may be newly inserted). Read from the database
        // here, with the list — the merge's commit re-runs this query before the re-keys are
        // published — and carried over (withRemapped), so it is neither counted as new nor loses its
        // unseen state; the viewport follows it too.
        val tracking = _tracking.value
        val unremapped = tracking.candidatesIn(ids)
        val rekeys = if (unremapped.isEmpty()) emptyMap() else articleRepository.articleRekeysOnto(unremapped)
        val candidates = if (rekeys.isEmpty()) unremapped else tracking.withRemapped(rekeys).candidatesIn(ids)
        val inserted = if (candidates.isEmpty()) {
            emptySet()
        } else {
            articleRepository.articleIdsInsertedAfter(tracking.insertedAfterRowId, candidates)
        }
        if (rekeys.isNotEmpty()) _visibleRange.update { it?.remappedBy(rekeys) }
        _tracking.update { it.withRemapped(rekeys).withList(ids, inserted) }
    }

    /** Carries the viewport and the tracking over a feed merge's article re-keys ([moved]: old id -> id it has now). */
    fun remap(moved: Map<String, String>) {
        _visibleRange.update { it?.remappedBy(moved) }
        _tracking.update { it.withRemapped(moved) }
    }

    /** Marks the articles [ids], which the user just brought in themselves, as known — see [withAcknowledged]. */
    fun acknowledge(ids: Set<String>) {
        _tracking.update { it.withAcknowledged(ids) }
    }

    /** Records the viewport from the [ids] on screen, in display order, and drops them from the unseen ids. */
    fun markVisible(ids: List<String>) {
        _visibleRange.value = if (ids.isEmpty()) null else VisibleRange(ids.first(), ids.last())
        if (ids.isEmpty()) return
        _tracking.update { it.withVisible(ids.toSet()) }
    }

    /** Clears every unseen id. */
    fun markAllSeen() {
        _tracking.update { it.allSeen() }
    }

    /**
     * Re-seeds [_tracking]'s baseline from scratch — used by [onListStart] (a filter change):
     * whatever the new filter's first raw query emission contains was not "missed" by the user, so it
     * must become the new baseline rather than being diffed against the previous filter's id set.
     * ([HomeViewModel.subscribeFeeds] deliberately does not reset — it acknowledges just the
     * subscribed feeds' articles via [acknowledge].)
     *
     * Also takes the insertion watermark. [onListStart] runs before the new filter's query first
     * executes, so the watermark can never be later than the baseline snapshot: a row inserted
     * in between is above the watermark and, if it's missing from that snapshot, still counts once
     * a later emission picks it up.
     */
    private fun resetNewArticleTracking() {
        _tracking.value = NewArticleTracking(insertedAfterRowId = articleRepository.maxArticleRowId())
    }
}
