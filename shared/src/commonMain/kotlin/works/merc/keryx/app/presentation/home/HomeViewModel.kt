package works.merc.keryx.app.presentation.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.READER_HEADER_FIRST_GRACE_MS
import works.merc.keryx.app.core.runCatchingUnlessCancelled
import works.merc.keryx.app.core.SEARCH_DEBOUNCE_MS
import works.merc.keryx.app.core.SearchQueryKind
import works.merc.keryx.app.core.classifySearchQuery
import works.merc.keryx.app.core.decodeArticleFilter
import works.merc.keryx.app.core.encode
import works.merc.keryx.app.core.toDbFlag
import works.merc.keryx.app.data.local.db.Articles
import works.merc.keryx.app.data.local.db.Feeds
import works.merc.keryx.app.domain.FeedFetchProblem
import works.merc.keryx.app.data.local.db.Folders
import works.merc.keryx.app.data.local.db.Tags
import works.merc.keryx.app.data.local.isVisible
import works.merc.keryx.app.domain.ActivityCenter
import works.merc.keryx.app.domain.ActivitySnapshot
import works.merc.keryx.app.domain.AddFeedPreview
import works.merc.keryx.app.domain.AddFeedPreviewResolver
import works.merc.keryx.app.domain.ArticleListRow
import works.merc.keryx.app.domain.ArticleReaderRow
import works.merc.keryx.app.domain.ArticleRepository
import works.merc.keryx.app.domain.ArticleFlags
import works.merc.keryx.app.domain.LocalWriteFailureReporter
import works.merc.keryx.app.domain.PendingLocalWrites
import works.merc.keryx.app.domain.ArticleSearchResult
import works.merc.keryx.app.domain.displayTitle
import works.merc.keryx.app.domain.toListRow
import works.merc.keryx.app.domain.FeedRepository
import works.merc.keryx.app.domain.FolderRepository
import works.merc.keryx.app.domain.RefreshCycleRunner
import works.merc.keryx.app.domain.SettingsRepository
import works.merc.keryx.app.domain.SubscribeOutcome
import works.merc.keryx.app.domain.SyncRepository
import works.merc.keryx.app.domain.IdRemap
import works.merc.keryx.app.domain.IdRemaps
import works.merc.keryx.app.domain.TagRepository
import works.merc.keryx.app.presentation.DerivedStateFlow
import works.merc.keryx.app.presentation.ManualSync
import works.merc.keryx.app.presentation.derived
import works.merc.keryx.app.presentation.sameListOrBothEmpty

/**
 * How long the article-change signal must stay quiet before an active search re-runs — short
 * enough that a read/star toggle's re-searched row still updates promptly, long enough to coalesce
 * a refresh's per-feed commits.
 */
internal const val SEARCH_ARTICLE_CHANGE_DEBOUNCE_MS = 100L

private const val TAG = "HomeViewModel"

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class HomeViewModel(
    private val feedRepository: FeedRepository,
    private val articleRepository: ArticleRepository,
    private val tagRepository: TagRepository,
    private val folderRepository: FolderRepository,
    private val settingsRepository: SettingsRepository,
    private val syncRepository: SyncRepository,
    private val activityCenter: ActivityCenter,
    private val clock: Clock,
    private val refreshCycleRunner: RefreshCycleRunner,
    // The one "Sync now" every route shares (CloudSyncController in production) — see [sync].
    private val manualSync: ManualSync,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    // Imperative DB writes — read/star, and the feed list's unsubscribe/rename and tag/folder
    // structure actions — run here instead of the UI thread. Single-threaded so writes
    // stay serialized (one writer, as they were on the UI thread) — the JVM SQLite driver opens a
    // fresh connection per statement, so concurrent writes would contend for the write lock and
    // only avoid SQLITE_BUSY by burning the busy_timeout DatabaseDriverFactory sets. UI state is
    // updated optimistically before the write is dispatched. Feed-list writes additionally go
    // through [feedListWrites], which keeps them in order across their suspensions too. Every write
    // is counted in [pendingLocalWrites] until it has run, so a foreground-exit sync flush waits for it.
    private val dbWriteDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
    // Counts the feed-list writes queued but not yet run, so a foreground-exit sync flush waits for
    // them (see [PendingLocalWrites]). Shared with `SyncRepository` in production.
    private val pendingLocalWrites: PendingLocalWrites = PendingLocalWrites(),
    // Reports a read/star or feed-list write that failed off the UI thread (its optimistic state is
    // then undone here — see [revertFailedArticleWrite]). The app's one instance in production.
    private val localWriteFailureReporter: LocalWriteFailureReporter,
    // The tag/folder/feed id re-keys a merge publishes (see [IdRemapping]). The app's one instance in
    // production; by default the one [settingsRepository] observes, so both always agree.
    private val idRemaps: IdRemaps = settingsRepository.idRemaps,
) : ViewModel() {

    // Eagerly (not WhileSubscribed) so these start populating as soon as the ViewModel is
    // created — main.kt pre-warms it before the window is shown, so Home's first frame
    // already has real data instead of flashing empty lists.
    private val started = SharingStarted.Eagerly

    // What [articleListBody] is decided from: small flags, so deciding it never compares a list.
    // `null` / false until the first DB emission lands, which tells "not loaded yet" apart from
    // "no feeds".
    private val hasFeeds = MutableStateFlow<Boolean?>(null)
    private val articlesLoaded = MutableStateFlow(false)
    private val _articleListHasRows = MutableStateFlow(false)

    // null until the first DB emission lands; every public view of it reads that as an empty list.
    // flowOn directly upstream of stateIn, as for the article list: stateIn fuses it into its own
    // coroutine, so the StateFlow's equality check of each new list — every row, on every feed write
    // a refresh makes — runs on `dispatcher` rather than the main thread.
    private val feedsSnapshot: StateFlow<List<Feeds>?> =
        feedRepository.watchAllFeeds()
            .onEach { hasFeeds.value = it.isNotEmpty() }
            .flowOn(dispatcher)
            .stateIn(viewModelScope, started, null)

    val feeds: StateFlow<List<Feeds>> = feedsSnapshot.derived(::sameListOrBothEmpty) { it.orEmpty() }

    /**
     * [feeds], minus the emissions that change only `updated_at` ([feedsStructurallyEqual]) — what a
     * refresh rewrites without anything on screen reading it. What both UIs render the feed list, the article rows' feed info and every
     * feed lookup from (the Compose panes and menu bar, and the Apple app's sidebar), so a refresh
     * that only moves that field recomposes / rebuilds nothing; the comparison runs on
     * [dispatcher] instead of on the main thread. Its `Feeds` may therefore lag [feeds] in that
     * field — and [refreshFeed] takes an id and re-reads the row itself, so a refresh always starts
     * from the current row.
     */
    val structuralFeeds: StateFlow<List<Feeds>> =
        feeds.distinctUntilChanged(::feedsStructurallyEqual)
            .flowOn(dispatcher)
            .stateIn(viewModelScope, started, emptyList())

    /**
     * A one-shot check for whether any feed exists at all, read directly from
     * [FeedRepository.watchAllFeeds] rather than the already-collected [feeds] above: [feeds]'
     * `Eagerly`-shared `StateFlow` starts at `emptyList()` before its first real emission lands, so
     * reading `feeds.value` here couldn't tell "genuinely zero feeds" apart from "not loaded yet".
     * `watchAllFeeds()` is backed by a SQLDelight query, so its first emission is already the real
     * DB content — see `HomePaneLayout.kt`'s `shouldAutoOpenFeedDrawer`, the only caller.
     */
    suspend fun hasAnyFeed(): Boolean = feedRepository.watchAllFeeds().first().isNotEmpty()

    val tags: StateFlow<List<Tags>> =
        tagRepository.watchAllTags().stateIn(viewModelScope, started, emptyList())

    val feedTagMap: StateFlow<Map<String, Set<String>>> =
        tagRepository.watchFeedTagMap().stateIn(viewModelScope, started, emptyMap())

    /**
     * Why the feed list flags a feed, by feed id: its last fetch on this device failed, or it is
     * gone (410) — see [FeedRepository.watchFetchProblems]. A feed with no problem has no entry.
     * Kept apart from [feeds] because the fetch state is device-local (`feed_fetch_state`), not a
     * column of the feed row; both UIs read a feed row's error indicator from here.
     */
    val feedFetchProblems: StateFlow<Map<String, FeedFetchProblem>> =
        feedRepository.watchFetchProblems().stateIn(viewModelScope, started, emptyMap())

    val unreadByFeed: StateFlow<Map<String, Long>> =
        articleRepository.watchUnreadCountsByFeed().stateIn(viewModelScope, started, emptyMap())

    val unreadByTag: StateFlow<Map<String, Long>> =
        articleRepository.watchUnreadCountsByTag().stateIn(viewModelScope, started, emptyMap())

    val folders: StateFlow<List<Folders>> =
        folderRepository.watchAllFolders().stateIn(viewModelScope, started, emptyList())

    val unreadByFolder: StateFlow<Map<String, Long>> =
        articleRepository.watchUnreadCountsByFolder().stateIn(viewModelScope, started, emptyMap())

    /**
     * Every tag's and folder's display name with its ordinal among the rows sharing its name
     * ([tagFolderLabels] over [tags] and [folders]) — so both UIs render two same-named tags as
     * "X" and "X (2)". One flow, one value: a name and its ordinal always come from the same
     * snapshot of both lists, and the UIs subscribe to nothing else for labels.
     */
    val tagFolderLabels: StateFlow<TagFolderLabels> =
        combine(tags, folders) { t, f -> tagFolderLabels(t, f) }
            .stateIn(viewModelScope, started, TagFolderLabels.EMPTY)

    val totalUnread: StateFlow<Long> =
        articleRepository.watchUnreadCount().stateIn(viewModelScope, started, 0L)

    val starredUnreadCount: StateFlow<Long> =
        articleRepository.watchStarredUnreadCount().stateIn(viewModelScope, started, 0L)

    /**
     * What [restoreFilter] decided: the [filter] to start on, whether the saved one was actually
     * [reproduced], and whether its target was [validated] (read from the database) yet.
     */
    private data class RestoredFilter(val filter: ArticleFilter, val reproduced: Boolean, val validated: Boolean = true)

    /**
     * Restores the last-selected filter from local settings, falling back to
     * [ArticleFilter.All] if it's missing, undecodable, or points at a feed/tag/folder that
     * was deleted while the app was closed. A tag or folder id a merge or the v2->v3 migration has
     * re-keyed is brought up to date first ([IdRemaps]); [RestoredFilter.reproduced] says
     * whether the saved filter was actually reproduced (false for any of those fallbacks).
     *
     * The re-key map loads in the background ([IdRemaps.loaded]), and this runs on the UI
     * thread, which must not wait for it. A tag or folder filter restored before the map has loaded
     * is therefore taken as is, unvalidated ([RestoredFilter.validated] false): validating it now
     * would read a re-keyed id as a deleted row and fall back to All. [validateRestoredFilterOnceRemapLoaded]
     * finishes the job once the map is in.
     */
    private fun restoreFilter(): RestoredFilter {
        val encoded = settingsRepository.getLocalSettings().lastFilter ?: return RestoredFilter(ArticleFilter.All, reproduced = false)
        val decoded = decodeArticleFilter(encoded) ?: return RestoredFilter(ArticleFilter.All, reproduced = false)
        // `loaded` first: it is set after the map, so a true here means the map read next is the loaded one.
        val remapLoaded = idRemaps.loaded.value
        val remapped = idRemaps.current.value.filter(decoded)
        if (!remapLoaded && (remapped is ArticleFilter.Tag || remapped is ArticleFilter.Folder)) {
            return RestoredFilter(remapped, reproduced = true, validated = false)
        }
        val validated = validateFilterTarget(remapped)
        // A feed filter can come back under the id its feed has now (see validateFilterTarget).
        return RestoredFilter(validated, reproduced = validated != ArticleFilter.All || remapped == ArticleFilter.All)
    }

    /**
     * Finishes [restoreFilter] for a tag or folder filter restored before the re-key map had loaded:
     * waits for it (off the UI thread), brings the selection up to date, then validates its target as
     * [restoreFilter] would have, falling back to All Feeds when it is gone. Does nothing once the
     * user has selected anything else in the meantime — their choice stands.
     */
    private fun validateRestoredFilterOnceRemapLoaded() {
        val restored = _filterSelection.value
        viewModelScope.launch {
            idRemaps.awaitLoaded()
            catchUpIdRemap()
            val current = _filterSelection.value
            if (current.generation != restored.generation) return@launch
            val validated = withContext(dispatcher) { validateFilterTarget(current.filter) }
            if (validated != current.filter && _filterSelection.value == current) selectFilter(validated)
        }
    }

    /**
     * Falls back to [ArticleFilter.All] when [filter] references a feed/tag/folder that no longer
     * exists (soft-deleted locally, or since [restoreFilter] read it). Filters with no target of
     * their own pass through unchanged.
     *
     * A feed id is resolved from the database ([FeedRepository.getFeedByIdResolved], which resolves the id
     * and reads the row in one statement, so a merge committing in between cannot leave the resolved id
     * naming a row it has just deleted), so a feed a merge moved onto another id is restored under that id
     * even before the published re-key map has loaded: the merged-away row is gone, and checking the saved
     * id alone would fall back to All.
     */
    private fun validateFilterTarget(filter: ArticleFilter): ArticleFilter = when (filter) {
        is ArticleFilter.Feed -> {
            val feed = feedRepository.getFeedByIdResolved(filter.feedId)
            when {
                feed == null || feed.deleted_at != null -> ArticleFilter.All
                feed.id == filter.feedId -> filter
                else -> ArticleFilter.Feed(feed.id)
            }
        }
        is ArticleFilter.Tag -> {
            val tag = tagRepository.getTagById(filter.tagId)
            if (tag != null && tag.deleted_at == null) filter else ArticleFilter.All
        }
        is ArticleFilter.Folder -> {
            val folder = folderRepository.getFolderById(filter.folderId)
            if (folder != null && folder.deleted_at == null) filter else ArticleFilter.All
        }
        ArticleFilter.All, ArticleFilter.Starred -> filter
    }

    // One-time migration: the persisted "unread" filter (removed as a selectable option) is
    // folded into the unreadOnly toggle instead, so users who had it selected keep equivalent
    // behavior after upgrading.
    private val legacyUnreadFilter = settingsRepository.getLocalSettings().lastFilter == "unread"

    private val launchFilter = restoreFilter()

    /** Whether the previous session's filter was restored at launch — see [initialHomePane]. */
    val filterRestoredOnLaunch: Boolean = launchFilter.reproduced

    /**
     * Identifies this ViewModel instance: unique per instance, and never the same in two processes.
     * [FilterSelection.generation] restarts at 0 in every ViewModel, so a generation a UI saved
     * across process death is comparable only with this token — saved alongside it, a generation
     * whose token differs belongs to another ViewModel and says nothing about this one.
     */
    val instanceToken: String = works.merc.keryx.app.domain.IdGenerator.newId()

    private val _filterSelection = MutableStateFlow(FilterSelection(launchFilter.filter, generation = 0L))

    /**
     * The selected filter together with its selection's generation — see [FilterSelection]. One flow,
     * so a UI reads the two in step: what tells a user's switch to another list (scroll back to the
     * top, end a pull's wait) from a merge re-keying the selected tag or folder (keep both).
     */
    val filterSelection: StateFlow<FilterSelection> = _filterSelection.asStateFlow()

    private val _filter: StateFlow<ArticleFilter> = _filterSelection.derived { it.filter }
    val filter: StateFlow<ArticleFilter> = _filter

    // Which *rendered row* of the feed list the selection is on — a feed renders once under its
    // folder and again under every expanded tag it carries, and only this says which of those the
    // user is actually on (primary highlight, scroll-into-view target, keyboard-nav cursor).
    // Deliberately not persisted: only the filter is restored across launches, so the instance
    // starts at that filter's canonical (folder-group) row, matching pre-instance behavior.
    private val _selectedRowInstance = MutableStateFlow(FeedListRowSelection.canonicalFor(_filter.value))
    val selectedRowInstance: StateFlow<FeedListRowSelection> = _selectedRowInstance

    // Counts the user's selections of a row — a click, a key, a notification's "show feed" — and
    // nothing else. [selectedRowInstance] also changes when a merge re-keys the selected tag or
    // folder onto another id, which is the same row under a new id and not a selection: a UI that
    // scrolls the feed list to the selected row keys on this counter, so a re-key never moves a list
    // the user had scrolled away (external-spec §9, "Least surprise"). Each increment follows the
    // write of [selectedRowInstance], so reading the instance once this has changed gives the new row.
    private val _selectedRowGeneration = MutableStateFlow(0L)
    val selectedRowGeneration: StateFlow<Long> = _selectedRowGeneration.asStateFlow()

    /**
     * The tag/folder/feed id re-keys a merge has published ([IdRemaps.current]), for a UI that
     * holds such an id of its own — an inline rename's target — to bring up to date.
     * Published before the lists a merge changes are, so a UI that sees a list under a new id reads
     * a map that already holds the move.
     */
    val idRemap: StateFlow<IdRemap> get() = idRemaps.current

    // --- Search ---
    //
    // The search input state (query, bar visibility, focus latch) lives in its own class; see
    // HomeSearchState for why search is orthogonal to `_filter`.
    private val searchState = HomeSearchState()
    val searchQuery: StateFlow<String> = searchState.query

    /**
     * What the search field's text lets a search do: nothing usable ([SearchQueryKind.EMPTY]), only exclusions
     * ([SearchQueryKind.EXCLUDED_ONLY]) or a term to look for. Both UIs choose their hint from it.
     */
    val searchQueryKind: StateFlow<SearchQueryKind> = searchState.queryKind

    val searchBarVisible: StateFlow<Boolean> = searchState.barVisible

    /** @see HomeSearchState.setBarVisible */
    fun setSearchBarVisible(visible: Boolean) = searchState.setBarVisible(visible)

    // Whether the article list is currently showing search results rather than `_filter`'s own
    // list. Deliberately keyed on the query being non-empty (not on `parseSearchQuery` finding any usable
    // term) — a single short character still needs to show the "too short" hint instead of the
    // filter's own list; see ArticleListPane's own 4-state body.
    val searchActive: StateFlow<Boolean> =
        combine(searchState.barVisible, searchState.query) { visible, query -> visible && query.isNotEmpty() }
            .stateIn(viewModelScope, started, false)

    private val _unreadOnly = MutableStateFlow(
        legacyUnreadFilter ||
            (
                settingsRepository.getLocalSettings().lastUnreadOnly
                    ?: settingsRepository.getArticleListDefaultUnreadOnly()
                ),
    )

    // Starred is scoped independently from every other filter: a user who keeps "unread only" on
    // while browsing feeds would otherwise see an almost-empty Starred view the moment they switch,
    // since most starred articles are already read by the time they're starred. Deliberately not
    // seeded from getArticleListDefaultUnreadOnly() — that default is about the shared toggle, not
    // this dedicated one, so an unset Starred toggle always starts OFF.
    private val _unreadOnlyStarred = MutableStateFlow(
        settingsRepository.getLocalSettings().lastUnreadOnlyStarred ?: false,
    )

    // ArticleListMode.Starred — session-only by design (never persisted), so a list narrowed to a
    // handful of starred articles can't greet the next launch looking like the feeds stopped updating.
    // Kept across filter switches (browsing several feeds' starred articles in turn), except into the
    // Starred filter, where the mode can't apply and would otherwise linger out of sight.
    private val _starredMode = MutableStateFlow(false)

    /** [Starred] uses its own dedicated toggle ([_unreadOnlyStarred]); every other filter shares
     * [_unreadOnly]. Search narrows whichever filter is already selected rather than displacing
     * it (see "Search is orthogonal to ArticleFilter" in app-architecture.md), so it reads the
     * same key as the filter underneath it — there is no separate search-specific toggle. */
    private fun currentMode(): ArticleListMode =
        articleListModeFor(_filter.value, _unreadOnly.value, _unreadOnlyStarred.value, _starredMode.value)

    /** The article list's mode — see [ArticleListMode]. Changed through [setMode]. */
    val mode: StateFlow<ArticleListMode> =
        combine(_filter, _unreadOnly, _unreadOnlyStarred, _starredMode, ::articleListModeFor)
            .stateIn(viewModelScope, started, currentMode())

    /** Whether [ArticleListMode.Starred] can be chosen right now (not under [ArticleFilter.Starred]). */
    val starredModeEnabled: StateFlow<Boolean> =
        _filter.map(::starredModeAvailable).stateIn(viewModelScope, started, starredModeAvailable(_filter.value))

    /** Whether the list shows unread articles only — [mode] is [ArticleListMode.Unread]. */
    val unreadOnly: StateFlow<Boolean> =
        mode.map { it == ArticleListMode.Unread }
            .stateIn(viewModelScope, started, currentMode() == ArticleListMode.Unread)

    private val narrowing: StateFlow<ListNarrowing> =
        mode.map(::narrowingFor).stateIn(viewModelScope, started, narrowingFor(currentMode()))

    private val _newestFirst = MutableStateFlow(settingsRepository.getLocalSettings().lastNewestFirst ?: true)
    val newestFirst: StateFlow<Boolean> = _newestFirst

    // The last-selected article, restored at launch (not via selectArticle(), to avoid re-marking it as
    // read and clobbering another device's "mark as unread" sync via read_at last-write-wins). Looked
    // up here, before [_pinnedReadStates] and the eagerly collected article list, so its pin is in
    // place before that list first emits. A merged deletion can leave it no longer visible (deleted
    // and not starred) while the app is closed, so the restored row is filtered by isVisible the same
    // way selectArticle filters one a merge deleted concurrently — otherwise the next launch would
    // select and pin deleted content.
    //
    // Best effort (docs/error-design.md): a failing lookup restores nothing. A selection whose body
    // lookup failed is persisted too (see applyHydratedSelection), so a lookup that fails every time
    // would otherwise throw out of this constructor on every launch and Home would never open.
    private val restoredArticle: Articles? = settingsRepository.getLocalSettings().lastArticleId
        ?.let { id ->
            // Resolved: a feed merge made while the app was closed can have moved the saved article onto
            // another id (articles.getByIdResolved), and the saved id's row is then gone.
            runCatchingUnlessCancelled { articleRepository.getArticleByIdResolved(id) }.getOrElse { e ->
                Log.warn(TAG, "Restoring the last selected article failed", e)
                null
            }
        }
        ?.takeIf { it.isVisible }

    // Read state the user just set on an article while browsing the current filter: read (as a side
    // effect of selection, or an explicit "mark as read") or unread (an explicit "mark as unread"). The
    // pinned value outruns the DB write still in flight, and a read one also keeps the row visible (in
    // read styling) until the user reloads/syncs or switches filters, so the list doesn't shift under
    // the user while reading down an unread list. An unread pin is what keeps the row from dropping out
    // of an unread-only list in the window before its "mark as unread" write lands.
    //
    // Seeded with the restored article's pin rather than pinned in `init`: the article list below is
    // collected eagerly from construction, on [dispatcher], so a pin set later could miss its first
    // emission, and an unread-only list published then would lack the restored row.
    private val _pinnedReadStates = MutableStateFlow<Map<String, ArticleListRow>>(
        // Keep it visible in an unread-only list, mirroring selectArticle()'s pinning.
        restoredArticle?.takeIf { it.is_read == 1L }?.let { mapOf(it.id to it.toListRow()) } ?: emptyMap(),
    )

    // Articles unstarred while browsing the Starred filter. Kept visible (with the star cleared)
    // until the user switches filters, so the list doesn't shift under the user the instant they
    // unstar something. A separate map from _pinnedReadStates (rather than reusing it) because
    // the two have different reset rules: setUnreadOnly's retrimPinnedReadStates() only
    // re-seeds the read-state pins, and conflating the two would make an unstarred article's grace
    // period dependent on read-state bookkeeping it has nothing to do with.
    private val _pinnedUnstarredArticles = MutableStateFlow<Map<String, ArticleListRow>>(emptyMap())

    // Backs the "new articles" pill (ArticleListPane/NewArticlesPill). Declared before
    // filteredArticles below, which writes to it on every raw query emission: `articles`' own
    // stateIn is Eagerly, so under an immediate test dispatcher the collector can start during this
    // class's own construction, and a property declared later than its first writer would still be
    // null at that point (Kotlin initializes properties in declaration order).
    private val _newArticleTracking = MutableStateFlow(NewArticleTracking())

    // The filter-selection generation [_newArticleTracking] was last reset for; -1 so the first list
    // resets it. Read and written only in [filteredArticles]' onStart, which its one collector runs
    // sequentially.
    private var trackedGeneration = -1L

    // The article list's viewport as of its last markArticlesSeen report — what newArticleCount
    // measures "the fresh side" against. null until the list first reports. Declared before
    // filteredArticles, which carries it over a feed merge's article re-keys (see _newArticleTracking).
    private val _visibleRange = MutableStateFlow<VisibleRange?>(null)

    // Only the filter keys the DB query: switching filters must switch queries, but the unread-only,
    // sort and pinned inputs are pure display transforms over whatever that query returned. Keeping
    // them in the flatMapLatest key made every article selection (which pins the article it marks
    // read) cancel and re-execute the whole unbounded list query.
    private val filteredArticles: Flow<Pair<ArticleFilter, List<ArticleListRow>>> =
        _filterSelection.flatMapLatest { (filter, generation) ->
            articleRepository.watchArticles(filter)
                // A filter change re-keys flatMapLatest, so this runs before the new filter's first
                // emission. A user's switch to another list (a new generation) resets tracking to a
                // fresh, unseeded instance — otherwise the new filter's own existing articles would
                // look "new" against the old filter's id set. A merge re-keying the selected tag or
                // folder keeps the generation: the list is the same one under its new id, so its
                // tracking (and the pill) carries on; an article the re-key brings in is not new by
                // insertion, so it is not counted.
                .onStart {
                    if (generation != trackedGeneration) {
                        trackedGeneration = generation
                        resetNewArticleTracking()
                    }
                }
                .onEach { list ->
                    val ids = list.mapTo(HashSet(list.size)) { it.id }
                    // Only an id not seen before under this filter *and* inserted after the
                    // watermark is new — the rowid lookup is what rules out an existing article
                    // re-entering the query (re-starred, its feed moved into this folder/tag). It
                    // runs only when there is a candidate at all, so the common re-emission (a read
                    // or star toggle) issues no extra query. Runs on `dispatcher` (articles'
                    // flowOn), like the list query itself.
                    //
                    // A candidate can also be an article the list already showed under another id: a
                    // feed merge moved it onto its canonical id (whose row may be newly inserted). Read
                    // from the database here, with the list — the merge's commit re-runs this query
                    // before the re-keys are published — and carried over (withRemapped), so it is
                    // neither counted as new nor loses its unseen state; the viewport follows it too.
                    val tracking = _newArticleTracking.value
                    val unremapped = tracking.candidatesIn(ids)
                    val rekeys = if (unremapped.isEmpty()) emptyMap() else articleRepository.articleRekeysOnto(unremapped)
                    val candidates = if (rekeys.isEmpty()) unremapped else tracking.withRemapped(rekeys).candidatesIn(ids)
                    val inserted = if (candidates.isEmpty()) {
                        emptySet()
                    } else {
                        articleRepository.articleIdsInsertedAfter(tracking.insertedAfterRowId, candidates)
                    }
                    if (rekeys.isNotEmpty()) _visibleRange.update { it?.remappedBy(rekeys) }
                    _newArticleTracking.update { it.withRemapped(rekeys).withList(ids, inserted) }
                }
                .map { filter to it }
        }

    // null until the first list emission lands — see [feedsSnapshot].
    private val articlesSnapshot: StateFlow<ScopedRows<ArticleListRow>?> =
        combine(
            filteredArticles, narrowing, _newestFirst, _pinnedReadStates, _pinnedUnstarredArticles,
        ) { (filter, list), narrow, newest, pinnedReadStates, pinnedUnstarred ->
            val rows = resolvePinnedArticles(
                list, narrow.unreadOnly, newest, pinnedReadStates, pinnedUnstarred,
                starredOnly = narrow.starredOnly,
            )
            ScopedRows(rows, ListScope(filter, narrow))
        }
            // Before flowOn, not after: stateIn fuses a flowOn directly upstream of it into its own
            // coroutine, and any operator in between would put a channel hop back.
            .onEach {
                articlesLoaded.value = true
                _articleListHasRows.value = it.rows.isNotEmpty()
            }
            .flowOn(dispatcher)
            .stateIn(viewModelScope, started, null)

    val articles: StateFlow<List<ArticleListRow>> =
        articlesSnapshot.derived(::sameListOrBothEmpty) { it?.rows.orEmpty() }

    /** [articles] paired with the filter its rows belong to — see [FilteredArticleRows]. */
    val articlesWithFilter: StateFlow<FilteredArticleRows> = articlesSnapshot.derived(
        areEquivalent = { old, new -> old.filter == new.filter && sameListOrBothEmpty(old.rows, new.rows) },
    ) { it.toFilteredArticleRows() }

    private fun ScopedRows<ArticleListRow>?.toFilteredArticleRows() =
        FilteredArticleRows(this?.scope?.filter, this?.rows.orEmpty())

    /**
     * Whether the article list the ViewModel holds has any rows — a flag a UI collects alongside
     * [articles], so it can tell "still catching up" from "no articles" ([articleListCatchingUp]).
     * A flow rather than a call that reads the current value: a UI must recompose when this changes,
     * and a value read in passing never makes it — the last change (to `false`, after rows that
     * never reached the UI) would leave the UI blank with no later emission to wake it.
     */
    val articleListHasRows: StateFlow<Boolean> = _articleListHasRows.asStateFlow()

    /**
     * What the article list shows in place of its rows before and without them — see
     * [articleListBody]. [ArticleListBody.Pending] only until the feed list and the article list
     * have each loaded once at launch; a filter switch never returns to it.
     */
    val articleListBody: StateFlow<ArticleListBody> = DerivedStateFlow(
        { articleListBody(hasFeeds.value, articlesLoaded.value) },
        combine(hasFeeds, articlesLoaded, ::articleListBody),
    )

    /**
     * Count for the article list's "new articles" pill — ids tracked by [_newArticleTracking] that
     * are also in the currently displayed [articles] (so an unseen id hidden by unread-only doesn't
     * inflate the count; it reappears if the toggle is turned back off) *and* sit beyond the
     * viewport on the list's fresh side (see [freshSideUnseenCount]), so scrolling to the fresh end
     * always clears the pill. Always `0` while search is active, since search results aren't what
     * [_newArticleTracking] was seeded from.
     */
    val newArticleCount: StateFlow<Int> =
        combine(
            _newArticleTracking, articles, searchActive, _visibleRange, _newestFirst,
        ) { tracking, list, searching, viewport, newest ->
            // Short-circuits before touching the list: this re-runs on every visible-row change
            // while scrolling, and nothing is unseen almost all of the time.
            if (searching || tracking.unseenIds.isEmpty()) 0 else freshSideUnseenCount(list, tracking.unseenIds, viewport, newest)
        }.stateIn(viewModelScope, started, 0)

    /**
     * Reports the article ids currently visible in the list, in display order — clearing them from
     * [newArticleCount], and recording the viewport that count's fresh side is measured against.
     */
    fun markArticlesSeen(ids: List<String>) {
        _visibleRange.value = if (ids.isEmpty()) null else VisibleRange(ids.first(), ids.last())
        if (ids.isEmpty()) return
        _newArticleTracking.update { it.withVisible(ids.toSet()) }
    }

    /** The "new articles" pill's own tap action — jumps to the fresh end of the list. */
    fun markAllArticlesSeen() {
        _newArticleTracking.update { it.allSeen() }
    }

    /**
     * Re-seeds [_newArticleTracking]'s baseline from scratch — used by [filteredArticles]'s
     * `onStart` (a filter change): whatever the new filter's first raw query emission contains was
     * not "missed" by the user, so it must become the new baseline rather than being diffed against
     * the previous filter's id set. ([subscribeFeeds] deliberately does not reset — it acknowledges
     * just the subscribed feeds' articles via [withAcknowledged].)
     *
     * Also takes the insertion watermark. `onStart` runs before the new filter's query first
     * executes, so the watermark can never be later than the baseline snapshot: a row inserted
     * in between is above the watermark and, if it's missing from that snapshot, still counts once
     * a later emission picks it up.
     */
    private fun resetNewArticleTracking() {
        _newArticleTracking.value = NewArticleTracking(insertedAfterRowId = articleRepository.maxArticleRowId())
    }

    private val _selectedArticle = MutableStateFlow<Articles?>(null)

    /**
     * Every article re-key applied to the ids held here this session ([remapHeldArticleIds]): old id ->
     * the id it has now, folded so one lookup suffices. What an operation started before a move (a
     * hydration, a read/star write's completion or revert) translates the ids it captured through
     * ([currentArticleId]), since what it compares them with has moved meanwhile. Main thread only.
     */
    private val articleIdMoves = HashMap<String, String>()

    /**
     * [id] in the id space of the article moves applied so far ([articleIdMoves]) — including the move
     * of the saved article the launch-time restore resolved. For a UI that holds an article id of its
     * own across such a move (the SwiftUI reader's saved scroll position names its article) to compare
     * it with [selectedArticleId]. Main thread only.
     */
    fun currentArticleId(id: String): String = articleIdMoves[id] ?: id

    /**
     * The selected article, fully loaded (body included). It catches up with [selectedArticleId] only
     * once [selectArticle]'s body lookup returns, so it is still the previous article until then —
     * what the reader shows is [readerContent], and what the toolbar and every other per-selection
     * action act on is [selectedArticleRow].
     *
     * Not a source for any UI, so not part of the API the UIs see: reading it for the toolbar or a
     * shortcut is what made those act on the previous article while a selection's body loaded.
     * Kept `internal` for this module's tests of the hydration.
     */
    internal val selectedArticle: StateFlow<Articles?> = _selectedArticle

    /**
     * Explicit read-state intents made while a [selectArticle] hydration is still loading — see
     * [SelectionReadIntents]. Recorded by [setRead] and [markAllRead].
     */
    private val readIntents = SelectionReadIntents()

    /**
     * The star counterpart of [readIntents] (its Boolean means "starred"), recorded by [setStarred]: a
     * hydration's lookup runs on [dispatcher], outside [dbWriteDispatcher]'s FIFO, so it can read the
     * row from before a star toggled while it was waiting, and this is what it lays back over it.
     */
    private val starIntents = SelectionReadIntents()

    /** Backing state of [selectionCursorId], kept observable for [selectedArticleShownUnread]. */
    private val _selectionCursor = MutableStateFlow<String?>(null)

    /**
     * [SelectionReadIntents.currentSeq] as of the selection that put the cursor where it is, so only an intent
     * made on the cursor's article *after* that selection counts towards [selectedArticleShownUnread]
     * ([pendingReadIntent]). `Long.MAX_VALUE` — nothing counts — for a cursor not set by [selectArticle].
     */
    private val _cursorIntentSeq = MutableStateFlow(Long.MAX_VALUE)

    /**
     * The list row the newest [selectArticle] was called with (as read, since selecting reads it), with
     * the optimistic read/star writes made on it since — what [selectedArticleRow] and [readerContent]
     * show for the selection until its body has loaded. Cleared once it has, and by [selectFilter].
     */
    private val _pendingSelectedRow = MutableStateFlow<ArticleListRow?>(null)

    /**
     * The article whose header [readerContent] shows while its body is still loading: set by
     * [hydrateSelection]'s grace timer once [READER_HEADER_FIRST_GRACE_MS] has passed without the body,
     * cleared once it lands, by [selectFilter], and by a lookup that finds its row no longer visible
     * (deleted and not starred).
     */
    private val _headerArticleId = MutableStateFlow<String?>(null)

    /**
     * The article whose body lookup failed (best effort, see [applyHydratedSelection]), while its header
     * stands in for the body: [readerContent]'s [ReaderContent.Header] then no longer says the body is
     * pending, so the reader's loading indicator goes. Cleared by every [selectArticle] (choosing it again
     * retries the lookup), by [selectFilter], and when the selection's body lands or its row is found no
     * longer visible.
     */
    private val _bodyLookupFailedId = MutableStateFlow<String?>(null)

    /**
     * The id of the article the user selected, updated the instant [selectArticle] is called — before
     * its body has loaded, unlike [selectedArticle]. What the article list highlights and scrolls to,
     * what the pager follows, and what a URL copy's ✓ is matched against.
     */
    val selectedArticleId: StateFlow<String?> = _selectionCursor.asStateFlow()

    private val _selectionRevealRequests = MutableStateFlow(0)

    /**
     * Counts the user's selections that move to another article — one per such [selectArticle],
     * whatever route made it (a click, J/K, a notification); choosing the article that is already
     * selected is not counted — so the article list scrolls the selection into view when this changes, and
     * not whenever [selectedArticleId] does. That id also moves without the user acting: a selection
     * whose row a sync merge has left no longer visible (deleted and not starred) hands the cursor back
     * to the article before it, and the list must not scroll back to that article on its own
     * (external-spec §9, "Nothing happens unprompted").
     */
    val selectionRevealRequests: StateFlow<Int> = _selectionRevealRequests.asStateFlow()

    /**
     * The selected article's list row, current the instant [selectArticle] is called: the loaded
     * article once its body has landed, the row it was selected with until then (see
     * [resolveSelectedRow]), with every optimistic read/star write made on it either way. What the
     * reader's toolbar (star, open, copy, share), the menu bar and the keyboard shortcuts act on, so
     * none of them can act on — or show the feed of — the previous article while the body loads.
     * The read/unread button's own state is [selectedArticleShownUnread], never this row's `is_read`.
     */
    val selectedArticleRow: StateFlow<ArticleListRow?> = DerivedStateFlow(
        { resolveSelectedRow(_selectionCursor.value, _selectedArticle.value, _pendingSelectedRow.value) },
        combine(_selectionCursor, _selectedArticle, _pendingSelectedRow, ::resolveSelectedRow),
    )

    /**
     * What the single (non-pager) reader shows — see [resolveReaderContent]. Normally the previous
     * article stays until the new one's body has loaded and then the new one is shown in full, a
     * single document load; only a lookup that outlasts [READER_HEADER_FIRST_GRACE_MS] (one waiting
     * out a sync merge's or an FTS rebuild's write lock) shows the new article's header first.
     */
    val readerContent: StateFlow<ReaderContent> = DerivedStateFlow(
        {
            resolveReaderContent(
                _selectionCursor.value, _selectedArticle.value, _pendingSelectedRow.value, _headerArticleId.value,
                _bodyLookupFailedId.value,
            )
        },
        combine(
            combine(_selectionCursor, _selectedArticle, _pendingSelectedRow, ::Triple),
            _headerArticleId,
            _bodyLookupFailedId,
        ) { (cursor, hydrated, pending), headerId, failedId ->
            resolveReaderContent(cursor, hydrated, pending, headerId, failedId)
        },
    )

    /**
     * The feed [feedId] names among [feeds], if any — under the id it has now ([remap]): the selected
     * article's row is read once, so its `feed_id` can predate a merge that moved the feed.
     */
    private fun selectedFeed(feeds: List<Feeds>, feedId: String?, remap: IdRemap): Feeds? =
        feedId?.let { remap.feed(it) }?.let { id -> feeds.find { it.id == id } }

    /**
     * The feed of [selectedArticleRow] — not of [selectedArticle] — so the reader's toolbar never names
     * the previous article's feed while the new one's body loads.
     */
    private val selectedFeedId: Flow<String?> = selectedArticleRow.map { it?.feed_id }.distinctUntilChanged()

    /** The display title of the feed that owns the currently selected article, if any. */
    val selectedFeedName: StateFlow<String?> = selectedFeedField { it.displayTitle() }

    /** The favicon URL of the feed that owns the currently selected article, if any. */
    val selectedFeedFaviconUrl: StateFlow<String?> = selectedFeedField { it.favicon_url }

    /** One field of the feed that owns the currently selected article (see [selectedFeedId]). */
    private fun <T> selectedFeedField(pick: (Feeds) -> T?): StateFlow<T?> = DerivedStateFlow(
        { selectedFeed(structuralFeeds.value, selectedArticleRow.value?.feed_id, idRemaps.current.value)?.let(pick) },
        combine(structuralFeeds, selectedFeedId, idRemaps.current) { feeds, id, remap -> selectedFeed(feeds, id, remap)?.let(pick) },
    )

    /**
     * The list cursor for keyboard navigation — the backing of [selectedArticleId].
     *
     * [selectArticle] loads the article body asynchronously, so [_selectedArticle] lags the user's
     * intent; this is updated synchronously instead, which keeps a held arrow key advancing at
     * key-repeat speed and lets a hydration whose selection was cleared (a filter switch) or moved
     * elsewhere recognise it. Which of several selections is the newest is told by
     * [latestSelectionToken]. Only ever written on the ViewModel's (main) context, so it needs no
     * synchronization.
     */
    private var selectionCursorId: String?
        get() = _selectionCursor.value
        set(value) {
            // A cursor not set by selectArticle has no selection to count intents from; selectArticle
            // overrides this right after its own write.
            _cursorIntentSeq.value = Long.MAX_VALUE
            _selectionCursor.value = value
        }

    /**
     * Whether the reader's read/unread button should show the unread state (see [isShownUnread]).
     * An explicit unread made on the incoming article while its body loads (read back from [readIntents], the
     * same record the hydration applies, so every route that records one is covered), or a restored unread
     * article, is shown as soon as it applies. The button's one source — never [selectedArticleRow]'s
     * `is_read`.
     */
    val selectedArticleShownUnread: StateFlow<Boolean> =
        combine(_selectedArticle, _selectionCursor, _cursorIntentSeq, readIntents.state) { article, cursor, seq, intents ->
            isShownUnread(article, cursor, pendingReadIntent(intents, cursor, seq))
        }
        .stateIn(viewModelScope, started, false)

    /**
     * [selectedArticleShownUnread] right now, read synchronously.
     *
     * For a caller that cannot wait for the flow to deliver — the SwiftUI app copies the flow's values
     * asynchronously, so a screen pushed in the same turn as a selection would first draw the stale value
     * and then change it (and animate). Such a caller reads this just after the selection instead.
     */
    fun isSelectedArticleShownUnread(): Boolean = isShownUnread(
        _selectedArticle.value,
        selectionCursorId,
        pendingReadIntent(readIntents.state.value, selectionCursorId, _cursorIntentSeq.value),
    )

    /**
     * Identity of the current browsing context, bumped whenever the whole read-state pin set is dropped
     * for a fresh one ([selectFilter]; a query change in [setSearchQuery] deliberately does not).
     *
     * [selectionCursorId] cannot stand in for this: it carries no scope identity, so a selection
     * made under the new scope puts a non-null id back, and a hydration still in flight from the old
     * one would pass its null check and take back a pin made under the new one. Only ever touched on the
     * ViewModel's (main) context, so it needs no synchronization.
     */
    private var browsingEpoch = 0

    // markAllRead() marks search results as read after the fact, but search is a one-shot
    // snapshot rather than a DB-reactive flow like `articles` — this forces _rawSearchResults
    // to re-run against the same query text so the freshly-read state actually shows up.
    private val _searchRefreshTrigger = MutableStateFlow(0)

    private val articleChangeSignal: StateFlow<Int> =
        articleRepository.watchArticleChanges()
            .scan(0) { acc, _ -> acc + 1 }
            .flowOn(dispatcher)
            .stateIn(viewModelScope, started, 0)

    // The debounced FTS results tagged with the query/filter that produced them, so `searching` can
    // tell whether the current live query (against the current scope) has been searched yet (see
    // below). Only the query is debounced — a filter change is a discrete user action, not a run of
    // keystrokes, so it re-searches immediately.
    private val _rawSearchResults: StateFlow<SearchSnapshot> =
        combine(
            searchState.query.debounce(SEARCH_DEBOUNCE_MS),
            _filter,
            _searchRefreshTrigger,
            // Re-run search whenever the articles table changes (read/star toggles, refresh, sync
            // merge) so results stay in sync — search() reads a raw-SQL FTS index that SQLDelight
            // doesn't auto-notify. search() absorbs an unavailable index (absent before the first startup catch-up) itself.
            // Debounced: a refresh commits once per fetched feed, and each commit would otherwise
            // re-run the whole FTS query while a search is showing.
            articleChangeSignal.debounce(SEARCH_ARTICLE_CHANGE_DEBOUNCE_MS),
        ) { q, f, _, _ -> q to f }
            .map { (q, f) ->
                SearchSnapshot(q, f, if (classifySearchQuery(q) != SearchQueryKind.SEARCHABLE) emptyList() else articleRepository.search(q, f))
            }
            .flowOn(dispatcher)
            .stateIn(viewModelScope, started, SearchSnapshot("", _filter.value, emptyList()))

    // True while the live query has usable terms but its results haven't arrived yet — still
    // inside the SEARCH_DEBOUNCE_MS debounce, the FTS query is running, or the filter it should be scoped to has
    // moved on since the snapshot was taken. Lets the search pane hold instead of flashing "no
    // results" between keystrokes (or right after switching filters) before the real results land.
    val searching: StateFlow<Boolean> =
        combine(searchState.query, _filter, _rawSearchResults) { live, filter, snapshot ->
            classifySearchQuery(live) == SearchQueryKind.SEARCHABLE && (live != snapshot.query || filter != snapshot.filter)
        }.stateIn(viewModelScope, started, false)

    // _newestFirst is deliberately never consulted here (search order is FtsSearch's own: relevance rank, or
    // newest first for a query with no rankable term).
    // Unlike `articles`, this also never merges pinned-but-absent-from-raw articles back in —
    // a changed query text means a new search, so leaving a pinned article from the previous
    // query stuck in results that no longer match would be surprising.
    private val searchResultsSnapshot: StateFlow<ScopedSearchResults> =
        combine(
            _rawSearchResults, narrowing, _pinnedReadStates, _pinnedUnstarredArticles,
        ) { snapshot, narrow, pinnedReadStates, pinnedUnstarred ->
            val results = resolvePinnedSearchResults(
                snapshot.results, narrow.unreadOnly, pinnedReadStates, pinnedUnstarred,
                starredOnly = narrow.starredOnly,
            )
            ScopedSearchResults(results, ListScope(snapshot.filter, narrow))
        }.flowOn(dispatcher).stateIn(
            viewModelScope,
            started,
            ScopedSearchResults(emptyList(), ListScope(_rawSearchResults.value.filter, narrowing.value)),
        )

    /**
     * [searchResultsSnapshot] as the list may show it: as is while the query is
     * [SearchQueryKind.SEARCHABLE], otherwise the same scope with no rows. The debounced search empties
     * the snapshot only [SEARCH_DEBOUNCE_MS] after the query stops being searchable (an excluded-only or
     * too-short query), so without this gate the previous query's rows would stay on screen — and stay
     * reachable by the keyboard, the pager and "Mark all read" — until then. Every consumer of "what is
     * shown" reads this one gate; a [DerivedStateFlow], so a synchronous read right after
     * [setSearchQuery] already sees it. It reads only [HomeSearchState.queryKind], which is set before
     * the query itself, so it is right even while [searchQuery] still holds the old text.
     */
    private val shownSearchResults: StateFlow<ScopedSearchResults> = DerivedStateFlow(
        { gateSearchResults(searchResultsSnapshot.value, searchState.queryKind.value) },
        combine(searchResultsSnapshot, searchState.queryKind, ::gateSearchResults),
        areEquivalent = { old, new -> old.scope == new.scope && sameListOrBothEmpty(old.rows, new.rows) },
    )

    private fun gateSearchResults(results: ScopedSearchResults, kind: SearchQueryKind): ScopedSearchResults =
        if (kind == SearchQueryKind.SEARCHABLE || results.rows.isEmpty()) results else results.copy(rows = emptyList())

    val searchResults: StateFlow<List<ArticleSearchResult>> = shownSearchResults.derived { it.rows }

    /** [searchResults] paired with the filter the search was scoped to — see [FilteredSearchResults]. */
    val searchResultsWithFilter: StateFlow<FilteredSearchResults> = shownSearchResults.derived(
        areEquivalent = { old, new -> old.filter == new.filter && sameListOrBothEmpty(old.rows, new.rows) },
    ) { it.toFilteredSearchResults() }

    private fun ScopedSearchResults.toFilteredSearchResults() = FilteredSearchResults(scope.filter, rows)

    /**
     * The article rows of [searchResults] and their title highlights, from the same snapshot — one
     * flow, so the article list can never render rows from one search update with highlights from
     * another, and does not map the results a second time.
     */
    val searchListDisplay: StateFlow<SearchListDisplay> = shownSearchResults.derived { it.display }

    /** The scope of the rows on screen — see [ListScope]; null before the article list first loads. */
    private fun displayedScope(): ListScope? =
        if (searchActive.value) searchResultsSnapshot.value.scope else articlesSnapshot.value?.scope

    /** The Flow form of [displayedScope]. */
    private val displayedScopes: Flow<ListScope?> =
        combine(searchActive, articlesSnapshot, searchResultsSnapshot) { active, rows, results ->
            if (active) results.scope else rows?.scope
        }

    private fun currentScope() =
        scopeOf(_filter.value, _unreadOnly.value, _unreadOnlyStarred.value, _starredMode.value)

    /** The [ListScope] the given filter and mode inputs select — [currentScope] over explicit values. */
    private fun scopeOf(filter: ArticleFilter, unread: Boolean, unreadStarred: Boolean, starred: Boolean) =
        ListScope(filter, narrowingFor(articleListModeFor(filter, unread, unreadStarred, starred)))

    /**
     * The article rows the reader's pager pages through, in the order the list itself shows them.
     *
     * The Flow form of [currentArticles] — deliberately the same resolution, so the pager and
     * [selectNext]/[selectPrevious] can never disagree about what "the next article" is. The
     * imperative one stays for callers that need today's value synchronously ([moveSelection]
     * steps from where the user actually is, not from whatever a Flow last emitted).
     */
    val pagerArticles: StateFlow<List<ArticleListRow>> =
        combine(searchActive, articles, shownSearchResults) { active, rows, results ->
            displayedRows(active, rows, results)
        }
            .flowOn(dispatcher)
            // The one flow here that is not `started` (Eagerly): only the reader's pager collects
            // it, and only at a narrow layout, so on desktop — where the pager never exists — this
            // would otherwise re-run `articles`' own list comparison on the main thread for every
            // article write, for nobody.
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), emptyList())

    /**
     * Whether the View menu's "hide read" command currently has anything to do: unread
     * only is on, and the list currently on screen (search results while searching, the filter's
     * own list otherwise — the same resolution [pagerArticles] uses) has a read row other than the
     * selected one. Pressing the action re-runs the same re-trim [setUnreadOnly] already applies
     * when turning unread-only on ([retrimPinnedReadStates]), so this only decides
     * whether that re-trim currently has anything left to do.
     */
    val canHideRead: StateFlow<Boolean> =
        combine(unreadOnly, searchActive, articles, shownSearchResults, _selectionCursor) { unread, active, rows, results, selectedId ->
            unread && hasHideableRead(displayedRows(active, rows, results), selectedId)
        }.stateIn(viewModelScope, started, false)

    /** Runs the View menu's "Hide Read Articles" command — see [canHideRead]. */
    fun hideRead() {
        if (canHideRead.value) retrimPinnedReadStates()
    }

    /** @see HomeSearchState.pendingFocus */
    val pendingSearchFocus: StateFlow<Boolean> = searchState.pendingFocus

    /** @see HomeSearchState.requestFocus */
    fun requestSearchFocus() = searchState.requestFocus()

    /** @see HomeSearchState.consumeFocusRequest */
    fun consumeSearchFocusRequest() = searchState.consumeFocusRequest()

    private val expansion = FeedListExpansion(settingsRepository)

    /**
     * The feed list's writes — unsubscribe, rename, and [FeedListActions]' tag/folder/move actions —
     * each run to completion, in the order they were made, before the next starts (see
     * [SerialWriteQueue]); a move waiting on the feed placement lock holds back an unsubscribe made
     * after it instead of letting it land first.
     *
     * Read/star writes ([selectArticle], [toggleRead], [toggleStar], …) are not queued here: they go
     * straight to [dbWriteDispatcher], so one can run while a queued feed-list write is suspended on
     * that lock. They write only `articles`' read/star columns, which no feed-list write touches —
     * but marking a whole filter read (All Feeds, a tag or a folder, [markAllRead]) picks its articles
     * by `feeds`, `feed_tags` and `folder_id` as they stand when it runs, so it can land ahead of a
     * queued move, tag change or unsubscribe and act on the membership from before it. That is
     * deliberately left unordered: the queued write has not reached the list yet either, so what is
     * marked read is what the article list showed when the user asked.
     */
    private val feedListWrites = SerialWriteQueue(viewModelScope, dbWriteDispatcher, localWriteFailureReporter, pendingLocalWrites)

    // A delete's second selection fallback, run once the list the feed list renders from stops
    // showing the deleted item (see [DeletedItemFallback]) — the feed list renders feeds from
    // [structuralFeeds], which can lag [feeds]. Whether a still-shown item is live is read on
    // [dispatcher], off the main thread.
    private val deletedFeedFallback = DeletedItemFallback(
        viewModelScope,
        structuralFeeds,
        dispatcher,
        isLive = { id -> feedRepository.getFeedById(id).let { it != null && it.deleted_at == null } },
        currentRemap = { idRemaps.current.value::feed },
        catchUp = ::loadIdRemapFromDb,
    ) { it.id }
    private val deletedTagFallback = DeletedItemFallback(
        viewModelScope,
        tags,
        dispatcher,
        isLive = { id -> tagRepository.getTagById(id).let { it != null && it.deleted_at == null } },
        currentRemap = { idRemaps.current.value::tag },
        catchUp = ::loadIdRemapFromDb,
    ) { it.id }
    private val deletedFolderFallback = DeletedItemFallback(
        viewModelScope,
        folders,
        dispatcher,
        isLive = { id -> folderRepository.getFolderById(id).let { it != null && it.deleted_at == null } },
        currentRemap = { idRemaps.current.value::folder },
        catchUp = ::loadIdRemapFromDb,
    ) { it.id }

    /** Runs [fallback] once the feed list stops showing [target] — see [DeletedItemFallback]. */
    private fun fallBackOnceHidden(target: DeletedTarget, fallback: () -> Unit) = when (target) {
        is DeletedTarget.Feed -> deletedFeedFallback.fallBackOnceHidden(target.id, fallback)
        is DeletedTarget.Tag -> deletedTagFallback.fallBackOnceHidden(target.id, fallback)
        is DeletedTarget.Folder -> deletedFolderFallback.fallBackOnceHidden(target.id, fallback)
    }

    // Tag/folder structure actions live in their own class; this ViewModel only delegates to it.
    private val feedListActions = FeedListActions(
        feedRepository = feedRepository,
        tagRepository = tagRepository,
        folderRepository = folderRepository,
        expansion = expansion,
        selectedRowInstance = _selectedRowInstance,
        currentFilter = { _filter.value },
        selectFilter = { selectFilter(it) },
        launchWrite = { write, afterWrite -> feedListWrites.enqueue(write, afterWrite) },
        fallBackOnceHidden = ::fallBackOnceHidden,
        // Caught up, not just read: a fallback compares the selection and expansion with the id the
        // map gives, so they must already be in the same id space (see [catchUpAndGetIdRemap]).
        currentIdRemap = { catchUpAndGetIdRemap() },
    )

    /** The feed list's collapsed folders — see [FeedListExpansion.collapsedFolderIds]. */
    val collapsedFolderIds: StateFlow<Set<String>> get() = expansion.collapsedFolderIds

    /** The feed list's expanded tags — see [FeedListExpansion.expandedTagIds]. */
    val expandedTagIds: StateFlow<Set<String>> get() = expansion.expandedTagIds

    /**
     * Toggles whether a folder is collapsed and persists the updated state.
     *
     * @param folderId The identifier of the folder to toggle.
     */
    fun toggleFolderCollapsed(folderId: String) {
        // The expansion state is caught up on the current re-keys first, so a stale id and the state
        // holding it are toggled in the same id space (see [catchUpAndGetIdRemap]).
        expansion.toggleFolder(catchUpAndGetIdRemap().folder(folderId))
    }

    /**
     * Toggles whether a tag's attached-feed list is expanded and persists the updated state.
     *
     * @param tagId The identifier of the tag to toggle.
     */
    fun toggleTagExpanded(tagId: String) {
        // Caught up first, as for toggleFolderCollapsed: FeedListActions resolves [tagId] against the
        // same map the expansion state now holds.
        catchUpIdRemap()
        feedListActions.toggleTagExpanded(tagId)
    }

    /**
     * Expands whatever collapsed folder or tag hides the exact row [instance] (see
     * [FeedListExpansion.reveal]) — collapse state is device-local and never synced. Called before an
     * inline rename starts on the selection (F2/Return, the Feed menu), whose editor needs a
     * rendered row.
     */
    fun revealFeedListRow(instance: FeedListRowSelection) =
        expansion.reveal(instance.remappedBy(catchUpAndGetIdRemap()), feeds.value)

    /** Whether the previous session's selected article was restored at launch — see [initialHomePane]. */
    val articleRestoredOnLaunch: Boolean

    /**
     * The pane that should hold keyboard focus when the home screen first appears, fixed at
     * construction from what this launch managed to restore — see [resolveInitialHomePane]. Read by
     * the Apple app; desktop Compose keeps its own `HomeLayoutViewModel.getInitialFocusedPane`.
     */
    val initialHomePane: InitialHomePane

    init {
        // The restored article (see [restoredArticle]) is already pinned (see [_pinnedReadStates]).
        if (restoredArticle != null) {
            // The saved id resolved to another article (a feed merge moved it while the app was closed):
            // recorded as a move, so an id a UI saved alongside it (the reader's scroll position) still
            // matches, and saved under the id it has now.
            val savedId = settingsRepository.getLocalSettings().lastArticleId
            if (savedId != null && savedId != restoredArticle.id) {
                articleIdMoves[savedId] = restoredArticle.id
                settingsRepository.mutateLocalSettings { it.copy(lastArticleId = restoredArticle.id) }
            }
            _selectedArticle.value = restoredArticle
            // Seed the navigation cursor too, so the first arrow key steps from the restored
            // article instead of jumping back to the top of the list.
            selectionCursorId = restoredArticle.id
        }
        articleRestoredOnLaunch = restoredArticle != null
        initialHomePane = resolveInitialHomePane(
            savedPane = settingsRepository.getLocalSettings().lastFocusedPane,
            filterRestored = filterRestoredOnLaunch,
            articleRestored = articleRestoredOnLaunch,
        )

        // Any write to `articles` can be a sync merge leaving an article currently pinned here no longer
        // visible (deleted and not starred); revalidate the pins so such a one can't stay on screen.
        articleChangeSignal
            .onEach { reconcilePinnedArticlesAndSelection() }
            .flowOn(dispatcher)
            .launchIn(viewModelScope)
    }

    /**
     * Selects the active article filter and clears the current article selection and the read-state pins.
     *
     * Deliberately does not touch [searchQuery] or [searchBarVisible] — search is orthogonal to the
     * filter (see this class's own "Search" section), so switching feeds/folders/tags while
     * actively searching keeps the query and simply re-scopes the search to the new filter.
     *
     * A tag or folder id a merge has re-keyed is brought up to date first ([IdRemaps]).
     *
     * @param filter The article filter to select.
     * @param instance Which rendered feed-list row was selected — defaults to [filter]'s canonical
     *   (folder-group) row for callers with no specific row in mind (notification actions).
     *   Selecting a *different rendered instance of the already-selected filter* (e.g. the
     *   tag-nested copy of a feed already selected under its folder) only moves the highlight: the
     *   article/cursor/epoch side effects below stay gated on the filter itself changing.
     */
    fun selectFilter(
        filter: ArticleFilter,
        instance: FeedListRowSelection = FeedListRowSelection.canonicalFor(filter),
    ) {
        filterRequestSeq++
        // A row the feed list rendered before a merge re-keyed its tag or folder still carries the old
        // id; select the row it became (see [IdRemapping]). The selection itself is caught up first,
        // so both sides of the comparison below are in the same id space.
        val remap = catchUpAndGetIdRemap()
        val current = remap.filter(filter)
        val currentInstance = instance.remappedBy(remap)
        if (current == _filter.value) {
            if (_selectedRowInstance.value != currentInstance) {
                _selectedRowInstance.value = currentInstance
                _selectedRowGeneration.update { it + 1 }
            }
            return
        }
        _filterSelection.update { FilterSelection(current, it.generation + 1) }
        _selectedRowInstance.value = currentInstance
        _selectedRowGeneration.update { it + 1 }
        _selectedArticle.value = null
        _pendingSelectedRow.value = null
        _headerArticleId.value = null
        _bodyLookupFailedId.value = null
        _pinnedReadStates.value = emptyMap()
        _pinnedUnstarredArticles.value = emptyMap()
        // Cancels any selection whose body is still loading: without this, a hydration in flight
        // across the switch would restore the selection, or take back a pin made under the new
        // filter. The
        // cursor alone cannot carry that veto — a selection made under the new filter puts a
        // non-null id straight back — so the epoch records the switch itself.
        selectionCursorId = null
        browsingEpoch++
        settingsRepository.mutateLocalSettings { it.copy(lastFilter = current.encode(), lastArticleId = null) }
    }

    /**
     * A notification's "show feed" action ([works.merc.keryx.app.core.AppNotificationAction.ShowFeedDetail]):
     * selects the feed it names, the same as clicking it in the feed list, on its canonical row. The one
     * implementation both UIs call (each then focuses its own pane).
     *
     * The notification keeps the id the feed had when it was raised, and a merge may have moved the
     * feed onto another id since — possibly committed but not yet published, so the re-key map is first
     * caught up from the database ([catchUpIdRemapFromDb]); [selectFilter] then resolves the id through
     * it. A catch-up that fails is logged there and the published map is used as it stands.
     *
     * A selection the user makes while the catch-up is out — or a later "show feed" — is newer, and wins:
     * this one then selects nothing ([filterRequestSeq]), rather than taking the feed list back to the
     * notification's feed and dropping the article selection made under the newer one.
     */
    suspend fun showFeedDetail(feedId: String) {
        val request = ++filterRequestSeq
        catchUpIdRemapFromDb()
        if (request != filterRequestSeq) return
        selectFilter(ArticleFilter.Feed(feedId))
    }

    /**
     * Counts the filter selection requests: [selectFilter] calls, and [showFeedDetail]s before their
     * catch-up. A [showFeedDetail] whose number is no longer the latest once its catch-up returns was
     * overtaken by a newer request. Only ever touched on the ViewModel's (main) context.
     */
    private var filterRequestSeq = 0L

    private val articleContentCache = ArticleContentCache(
        scope = viewModelScope,
        dispatcher = dispatcher,
        load = { articleRepository.getArticleById(it) },
    )

    /**
     * Article bodies the reader's pager is holding ready, keyed by article id — see
     * [ArticleContentCache], which owns the loading, the bound and the eviction.
     *
     * Filled by [requestArticleContent]; never by [selectArticle], which is the one path that marks
     * an article read. The article currently in [selectedArticle] may also appear here: the reader
     * merges its own fully-loaded row in ahead of this map (see `ArticlePagerSync.readerContents`),
     * so the copy on screen is always the authoritative one, while the copy kept here is what lets
     * a page stay rendered after the selection has moved on to its neighbour.
     */
    val articleContents: StateFlow<Map<String, ArticleReaderRow>> = articleContentCache.rows

    /**
     * Articles whose [requestArticleContent] lookup ended without a body (it failed, or found the row
     * missing or no longer visible) — see [ArticleContentCache.unavailable]. What tells the pager a page
     * no longer waits for its body (`readerPageBodyPending`). An article leaves it as soon as a later
     * [requestArticleContent] starts a new lookup for it, so its page waits again while that runs.
     */
    val articleContentsUnavailable: StateFlow<Set<String>> = articleContentCache.unavailable

    /**
     * Loads [id]'s body into [articleContents], unless it is already there or already loading.
     *
     * Does **not** mark the article read and does not touch the selection — that is what lets the
     * pager render a neighbouring page without it counting as opened.
     *
     * @param id The article to hydrate.
     */
    fun requestArticleContent(id: String) = articleContentCache.request(id)

    /**
     * Forgets every hydrated body — called when the reader leaves the composition, so a long
     * reading session's article bodies do not stay resident for this ViewModel's whole life.
     */
    fun clearArticleContents() = articleContentCache.clear()

    /**
     * Identity of the newest [selectArticle] call: only the hydration holding the latest token may
     * update the reader. Unlike comparing [selectionCursorId] to the article id, this also tells two
     * selections of the *same* article apart, so an older one finishing later cannot overwrite the
     * newer one's result. Main thread only, like [selectionCursorId].
     */
    private var latestSelectionToken = 0L

    /**
     * Selects an existing article, loads its full content, and marks it as read.
     *
     * @param row The article row to select. Its ids are brought up to date first: a feed merge may have
     *   moved the article (and its feed) onto other ids since the row was read, and the cursor, the
     *   pending row, the read pin and the hydration must all name the article by the id it has now.
     */
    fun selectArticle(row: ArticleListRow) {
        val article = row.copy(id = currentArticleId(row.id), feed_id = idRemaps.current.value.feed(row.feed_id))
        // Marking read is unconditional (external-spec §7: read the instant it is selected), so an
        // article passed over by a fast key repeat is still marked read. Enqueued here, at call time,
        // rather than after the body lookup below: dbWriteDispatcher runs writes one at a time in
        // the order they were enqueued, so this keeps DB writes in the user's order — a "mark as
        // unread" on this article made while the lookup is still waiting lands after this write,
        // not before it. Also dispatched before the optimistic pin below — see
        // reconcilePinnedArticlesAndSelection's own KDoc for why that order is load-bearing. Should a
        // sync merge delete the row concurrently, marking it read only stamps read_at/updated_at;
        // deletion's last-write-wins runs on deleted_updated_at, which this write never touches, so
        // it cannot revive or otherwise disturb the deletion.
        val write = launchArticleWrite(ArticleWriteField.READ, listOf(article.id)) { articleRepository.markAsRead(article.id) }
        // Set before the cursor, so selectedArticleRow never resolves the new cursor against the
        // previous selection's row.
        _pendingSelectedRow.value = article.copy(is_read = 1L)
        // Synchronous, so keyboard navigation always steps from where the user actually is rather
        // than from whatever the last completed hydration left in _selectedArticle.
        val movedSelection = selectionCursorId != article.id
        selectionCursorId = article.id
        // After the cursor, so a collector that sees the new count already sees the new id. Only a
        // selection that moves to another article is a request: choosing the one already selected
        // (a second click, a right-click) leaves the list where it is, as it always has.
        if (movedSelection) _selectionRevealRequests.update { it + 1 }
        _cursorIntentSeq.value = readIntents.currentSeq
        // A header already standing in for a body still loading (a write lock is holding the
        // lookups) moves straight to this selection, rather than the reader going back to the
        // article before it for a new grace period. Otherwise this selection gets its own grace.
        _headerArticleId.value =
            article.id.takeIf { _headerArticleId.value != null && _selectedArticle.value?.id != it }
        // A new lookup starts below, so no body is known not to come — choosing an article whose lookup
        // failed is what tries it again.
        _bodyLookupFailedId.value = null
        // Selecting reads the article (its write is already enqueued above), so reselecting the one already
        // on screen shows it read at once rather than once its body has reloaded — otherwise the reader
        // toolbar's read/unread button would start out unread and then flip (which iOS animates).
        if (_selectedArticle.value?.let { it.id == article.id && it.is_read == 0L } == true) {
            _selectedArticle.update { it?.copy(is_read = 1L) }
        }
        val token = ++latestSelectionToken
        // Stamped here: the hydration below must only touch the pin within the browsing context the
        // user actually selected in, not whichever one is current when its DB lookup returns.
        val epoch = browsingEpoch
        // Pinned now, right after the write is enqueued, rather than once the body has loaded: the
        // write can commit while the lookup is still waiting (e.g. out a sync's busy_timeout), and an
        // unread-only list would then drop the selected row until the hydration caught up. Pinned
        // even if a newer selection supersedes this one, so an unread-only list cannot collapse
        // under a held key.
        val pinnedAtSelect = article.is_read == 0L
        val pin = article.copy(is_read = 1L).takeIf { pinnedAtSelect }
        if (pin != null) {
            _pinnedReadStates.update { it + (article.id to pin) }
        }
        // Read intents recorded after this point override this selection's implicit "read". Begun
        // synchronously and ended in the coroutine's `finally`; UNDISPATCHED runs the body up to its
        // first suspension even in an already-cancelled scope, so the `finally` — and with it end() —
        // always runs, keeping the two paired.
        val seqAtSelect = readIntents.begin()
        val starSeqAtSelect = starIntents.begin()
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                hydrateSelection(article, token, epoch, pinnedAtSelect, seqAtSelect, starSeqAtSelect)
            } finally {
                readIntents.end()
                starIntents.end()
            }
        }
        // Last, once everything above is in place — the hydration's read intents included, which is
        // what a failed write's revert lays the DB's value into for a hydration still loading.
        write.register(readPins = pin?.let { mapOf(article.id to it) }.orEmpty())
    }

    /** The asynchronous half of [selectArticle]: loads the body and applies the selection. */
    private suspend fun hydrateSelection(
        article: ArticleListRow,
        token: Long,
        epoch: Int,
        pinnedAtSelect: Boolean,
        seqAtSelect: Long,
        starSeqAtSelect: Long,
    ) {
        // Shows this article's header in the reader if its body has not landed within the grace
        // period. Cancelled in the `finally` below on every way out, and re-checks on firing that this
        // is still the newest selection, still on the cursor and still not loaded.
        val headerTimer = viewModelScope.launch {
            delay(READER_HEADER_FIRST_GRACE_MS)
            // In the id space of the moves applied since the selection (see [remapHeldArticleIds]).
            val id = currentArticleId(article.id)
            if (token == latestSelectionToken && selectionCursorId == id && _selectedArticle.value?.id != id) {
                _headerArticleId.value = id
            }
        }
        try {
            applyHydratedSelection(article, token, epoch, pinnedAtSelect, seqAtSelect, starSeqAtSelect)
        } finally {
            headerTimer.cancel()
        }
    }

    /** [hydrateSelection]'s body lookup, and the selection it applies once that returns. */
    private suspend fun applyHydratedSelection(
        selected: ArticleListRow,
        token: Long,
        epoch: Int,
        pinnedAtSelect: Boolean,
        seqAtSelect: Long,
        starSeqAtSelect: Long,
    ) {
        // The list row carries no body, so the detail pane's copy is loaded here — one PK lookup on
        // selection, in place of loading every article's body on every list emission. Off the UI
        // thread: this pulls the whole row including `content`, and the JVM driver opens a fresh
        // connection per statement, so under a sync merge's or refresh's write lock it can wait out
        // the whole busy_timeout. Held arrow keys would do that ~30 times a second.
        //
        // Best effort (docs/error-design.md): a lookup that fails — its connection waited out the whole
        // busy_timeout, say — shows this selection's header instead of the body, so the list, the toolbar
        // and the reader all stay on it and choosing it again tries again. Propagated, it would end the
        // app on Android and Apple, and leave the previous article in the reader on desktop.
        //
        // The lookup resolves the id (articles.getByIdResolved): a feed merge can have moved the article
        // onto another id since the list row was read — its old row is then gone, which must not be
        // taken for a deletion. A row that comes back under another id moves every id held for it
        // first ([remapHeldArticleIds]); everything below then works in the id it has now.
        //
        // The id asked for is the one held at the time of the lookup. A merge can move it on while the
        // lookup is out (the ViewModel carries every held id over such a move, [remapHeldArticleIds]), and
        // then the row that came back belongs to an id that is no longer current: carrying the held ids onto
        // it would move them back off the current one. So a lookup made for an id that has moved since is
        // made again for the current id; each repeat follows one more move, so this ends.
        var article = selected.copy(id = currentArticleId(selected.id))
        var full: Articles?
        while (true) {
            val asked = article.id
            full = runCatchingUnlessCancelled {
                withContext(dispatcher) { articleRepository.getArticleByIdResolved(asked) }
            }.getOrElse { e ->
                Log.warn(TAG, "Loading the selected article's body failed", e)
                val id = currentArticleId(asked)
                if (token == latestSelectionToken && selectionCursorId == id) {
                    _headerArticleId.value = id
                    _bodyLookupFailedId.value = id
                    // It is still the selection on screen, so it is the one the next launch restores. Whether
                    // it is still visible is unknown here, but the launch-time restore filters by visibility itself,
                    // and restores nothing if its own lookup of this article fails again.
                    settingsRepository.mutateLocalSettings { it.copy(lastArticleId = id) }
                }
                return
            }
            val current = currentArticleId(asked)
            if (current == asked) break
            article = article.copy(id = current)
        }
        // A null row, or one no longer visible (deleted and not starred, isVisible), means a sync merge
        // deleted it between the emission the user clicked and the click itself: leave the selection
        // and the persisted id entirely alone, and take back the pin selectArticle added, rather than
        // resurrecting deleted content into the list (the `articles` merge re-adds any pinned id
        // missing from the query result) or restoring it on the next launch. A pin dropped by a
        // browsing-context switch since is not this hydration's to touch.
        if (full != null && full.id != article.id) remapHeldArticleIds(mapOf(article.id to full.id))
        article = article.copy(id = currentArticleId(article.id))
        if (full == null || !full.isVisible) {
            if (pinnedAtSelect && epoch == browsingEpoch) _pinnedReadStates.update { it - article.id }
            // Resume navigating from what is actually on screen, not from the dead article — and stop
            // standing in for it in the reader and the toolbar.
            if (selectionCursorId == article.id) selectionCursorId = _selectedArticle.value?.id
            if (_headerArticleId.value == article.id) _headerArticleId.value = null
            if (_bodyLookupFailedId.value == article.id) _bodyLookupFailedId.value = null
            if (_pendingSelectedRow.value?.id == article.id) _pendingSelectedRow.value = null
            return
        }
        // Nothing is selected any more (a filter switch, or an earlier hydration finding its own
        // article no longer visible (deleted and not starred)), or a newer selection — possibly of this
        // same article — owns the reader: an older lookup that finished later must not put its result
        // back on screen.
        val cursor = selectionCursorId ?: return
        if (cursor != article.id || token != latestSelectionToken) return
        // An explicit read-state intent made on this article after it was selected (e.g. "Mark as
        // unread" from the context menu that selected it) wins over the selection's implicit read;
        // its own DB write was enqueued after selectArticle's markAsRead, so the DB agrees, and that
        // intent already updated the pin itself.
        val readNow = readIntents.since(article.id, seqAtSelect) ?: true
        // Likewise a star toggled since the selection, whose write the lookup may have read the row
        // ahead of.
        val starredNow = starIntents.since(article.id, starSeqAtSelect)
        // Optimistic: show the intended read/star state immediately; its persist already went out.
        _selectedArticle.value = full.copy(
            is_read = readNow.toDbFlag(),
            is_starred = starredNow?.toDbFlag() ?: full.is_starred,
        )
        // After the article itself, so the reader goes from the header (if one was showing) straight
        // to the full article, and selectedArticleRow never resolves to nothing in between.
        _headerArticleId.value = null
        _bodyLookupFailedId.value = null
        _pendingSelectedRow.value = null
        settingsRepository.mutateLocalSettings { it.copy(lastArticleId = article.id) }
    }

    fun selectNext() = moveSelection(1)
    fun selectPrevious() = moveSelection(-1)

    /**
     * Whether [selectNext] would actually land on a different article.
     *
     * Read by the article reader's swipe gesture (`ui/home/ArticleSwipeNav.kt`) to decide whether a
     * drag in that direction moves the content or only rubber-bands, and by its screen-reader
     * actions, so the two must agree with [moveSelection]: at the last article both do nothing
     * (J/↓ is a no-op there, exactly like a swipe), which is why both resolve the current row
     * through the same [selectionIndex] helper.
     *
     * @return `true` when there is a following article to move to.
     */
    fun canSelectNext(): Boolean {
        val list = currentArticles()
        val index = selectionIndex(list)
        // No cursor means nothing is selected: the keyboard's own `moveSelection` would jump to the
        // first row here, but a swipe on the reader has no article on screen to swipe away from, so
        // report neither direction as available rather than inventing a selection from a gesture.
        return index >= 0 && index < list.lastIndex
    }

    /**
     * Whether [selectPrevious] would actually land on a different article. Agrees with
     * [moveSelection], which leaves the first article selected as a no-op (K/↑ there does nothing,
     * like a swipe past the start).
     *
     * @return `true` when there is a preceding article to move to.
     */
    fun canSelectPrevious(): Boolean = selectionIndex(currentArticles()) > 0

    /**
     * Provides the article rows currently displayed in the center pane.
     *
     * @return Search-result rows while [searchActive] (none while the query is not searchable — see
     *   [shownSearchResults]), or the filtered article rows otherwise.
     */
    fun currentArticles(): List<ArticleListRow> =
        displayedRows(searchActive.value, articles.value, shownSearchResults.value)

    /**
     * [currentArticles] without [shownSearchResults]' gate: the last search's rows even while the query
     * is not searchable. For looking up a known article's row (the selection's), never for "what is
     * shown" — so typing an excluded-only query while a selection loads cannot turn a toggle into a
     * no-op or drop that selection's read pin.
     */
    private fun ungatedArticles(): List<ArticleListRow> =
        displayedRows(searchActive.value, articles.value, searchResultsSnapshot.value)

    /**
     * The rows the article list shows: the search results' articles while [searchActive], the
     * filter's own [rows] otherwise. The one resolution [currentArticles], [pagerArticles] and
     * [canHideRead] share (each over [shownSearchResults]), so they can never disagree.
     */
    private fun displayedRows(
        searchActive: Boolean,
        rows: List<ArticleListRow>,
        results: ScopedSearchResults,
    ): List<ArticleListRow> = if (searchActive) results.display.rows else rows

    /**
     * Moves the selection [delta] rows. With nothing selected it opens the first row; at either end
     * of the list it does nothing — re-selecting the same article would mark it read again (undoing
     * a "mark as unread"), and the swipe gesture and screen-reader actions already stop there
     * ([canSelectNext]/[canSelectPrevious]).
     */
    private fun moveSelection(delta: Int) {
        val list = currentArticles()
        if (list.isEmpty()) return
        val index = selectionIndex(list)
        val next = if (index < 0) 0 else index + delta
        if (next == index || next !in list.indices) return
        selectArticle(list[next])
    }

    /**
     * Locates the current selection within [list].
     *
     * Resolved from the cursor, not from `_selectedArticle`: the latter only catches up once the
     * body has loaded, so stepping from it would make a held arrow key re-read the same stale index
     * every repeat.
     *
     * @param list The rows currently displayed, as returned by [currentArticles].
     * @return The selected row's index, or `-1` when nothing in [list] is selected.
     */
    private fun selectionIndex(list: List<ArticleListRow>): Int {
        val currentId = selectionCursorId ?: return -1
        return list.indexOfFirst { it.id == currentId }
    }

    /**
     * Toggles the read state of an article and persists the change.
     *
     * @param article The article whose read state should be toggled.
     */
    fun toggleRead(article: ArticleListRow) = setRead(article, read = article.is_read == 0L)

    /**
     * Sets an article's read state to [read] and persists it — an explicit intent rather than a
     * toggle, so a caller that displayed "Mark as unread" (e.g. a context menu whose row became read
     * through its own `onOpen`) always gets exactly that, whatever [article]'s snapshot says.
     * Setting the state the article already has is a harmless no-op in effect.
     *
     * @param article The article whose read state should be set.
     * @param read Whether the article should end up read.
     */
    fun setRead(article: ArticleListRow, read: Boolean) {
        // Dispatched before the optimistic state below, not after — see reconcilePinnedArticlesAndSelection's
        // own KDoc for why this order is load-bearing: it is what guarantees a concurrent reconcile
        // pass can never observe (and revert) this optimistic pin/selection using DB flags from
        // before this write has landed.
        val write = launchArticleWrite(ArticleWriteField.READ, listOf(article.id)) {
            if (read) articleRepository.markAsRead(article.id) else articleRepository.markAsUnread(article.id)
        }
        readIntents.record(article.id, read)
        // Pinned with its confirmed value either way, never removed for "unread": until the write above
        // lands the raw query still says "read", and an unread-only list that had lost the pin would
        // drop the row for that window — the reader's pager then collapses to the selected article and
        // rebuilds every page it holds, so the open article visibly reloads. Same reasoning as setStarred.
        val pin = article.copy(is_read = read.toDbFlag())
        _pinnedReadStates.update { it + (article.id to pin) }
        applyToSelection(article.id, { it.copy(is_read = read.toDbFlag()) }, { it.copy(is_read = read.toDbFlag()) })
        write.register(readPins = mapOf(article.id to pin))
    }

    /**
     * Applies an optimistic write for article [id] to the selected article and to the pending selected
     * row, each only if it is that article — the shared tail of [setRead] and [setStarred].
     */
    private fun applyToSelection(
        id: String,
        onArticle: (Articles) -> Articles,
        onRow: (ArticleListRow) -> ArticleListRow,
    ) {
        if (_selectedArticle.value?.id == id) {
            _selectedArticle.update { it?.let(onArticle) }
        }
        _pendingSelectedRow.update { if (it?.id == id) onRow(it) else it }
    }

    /**
     * Toggles the read state of the selected article.
     *
     * The one implementation behind every route to "mark as read / unread" for the displayed article —
     * the Article menu's toggle item and the reader toolbar's read/unread button on both UIs — so the
     * effect is always the opposite of the state the toolbar is showing (see [selectedArticleShownUnread]).
     * That includes the moment a newly selected article's body is still loading: the target is the
     * article the selection cursor points at, not the previous one [selectedArticle] still holds, and the
     * state it is shown in includes an intent already made on it (see [readIntents]), so the tap
     * never lands on a different article than the one the button is drawn for and a second tap undoes the first.
     */
    fun toggleReadSelected() {
        val target = cursorArticle() ?: return
        setRead(target, read = isSelectedArticleShownUnread())
    }

    /**
     * The article the selection cursor points at, as the list currently shows it — or, once it has
     * left the list, as [selectedArticleRow] has it. The target of every "…selected" toggle, so none
     * can land on the previous article while a newly selected one's body is still loading.
     */
    private fun cursorArticle(): ArticleListRow? {
        val cursor = selectionCursorId ?: return null
        return ungatedArticles().firstOrNull { it.id == cursor } ?: selectedArticleRow.value?.takeIf { it.id == cursor }
    }

    /**
     * Toggles the starred state of an article.
     *
     * @param article The article whose starred state should be toggled.
     */
    fun toggleStar(article: ArticleListRow) = setStarred(article, starred = article.is_starred == 0L)

    /**
     * Sets an article's starred state to [starred] — the explicit-intent counterpart of
     * [toggleStar], for a caller that displayed a specific "Star"/"Unstar" label (see [setRead]).
     *
     * @param article The article whose starred state should be set.
     * @param starred Whether the article should end up starred.
     */
    fun setStarred(article: ArticleListRow, starred: Boolean) {
        // Only the Starred filter's query (and starred mode's narrowing) excludes an unstarred
        // article, so only pin there — switching into Starred later already starts from a fresh,
        // un-pinned query (selectFilter), and entering starred mode drops old pins (setMode).
        // Re-starring UPDATES the pin to the confirmed value rather than clearing it outright: the DB
        // write below is dispatched asynchronously, so clearing the pin immediately would leave a gap
        // — for at least one `articles` emission the article is in neither the raw query result (write
        // not committed yet) nor the pin map (just cleared) — and a LazyColumn keyed by article id
        // reacts to that gap by shifting its scroll anchor to the next row, so the re-starred article
        // jumps out of view once it reappears. Leaving the pin in place is harmless: the `articles`
        // combine resolves this exact confirmed value onto the row once the raw query catches up, so
        // nothing changes, and it's cleared for good on the next filter switch, exactly like the
        // unstarred-pin lifecycle.
        // Dispatched before the optimistic state below, not after — see reconcilePinnedArticlesAndSelection's
        // own KDoc for why this order is load-bearing: it is what guarantees a concurrent reconcile
        // pass can never observe (and revert) this optimistic pin/selection using DB flags from
        // before this write has landed.
        val write = launchArticleWrite(ArticleWriteField.STAR, listOf(article.id)) {
            articleRepository.setStarred(article.id, starred = starred)
        }
        var unstarredPin: ArticleListRow? = null
        if (_filter.value == ArticleFilter.Starred || currentMode() == ArticleListMode.Starred) {
            val pin = article.copy(is_starred = starred.toDbFlag())
            unstarredPin = pin
            _pinnedUnstarredArticles.update { it + (article.id to pin) }
        } else if (starred) {
            _pinnedUnstarredArticles.update { it - article.id }
        }
        // A row the raw query no longer returns is drawn from its read pin (the `articles` combine's
        // extra rows), so that pin carries the star too. A fresh instance, as for any user write.
        var readPin: ArticleListRow? = null
        _pinnedReadStates.update { pins ->
            val replaced = pins[article.id]?.copy(is_starred = starred.toDbFlag())
            readPin = replaced
            if (replaced != null) pins + (article.id to replaced) else pins
        }
        starIntents.record(article.id, starred)
        applyToSelection(
            article.id,
            { it.copy(is_starred = starred.toDbFlag()) },
            { it.copy(is_starred = starred.toDbFlag()) },
        )
        write.register(
            readPins = readPin?.let { mapOf(article.id to it) }.orEmpty(),
            unstarredPins = unstarredPin?.let { mapOf(article.id to it) }.orEmpty(),
        )
    }

    /**
     * Runs a swipe on an article row — the one implementation behind every UI's row swipe
     * (`ArticleSwipeActions.kt`). The action names the state it sets, so this only routes it to
     * [setRead] / [setStarred]; like the context menu, it leaves the selection where it was.
     *
     * @param article The swiped row's article.
     * @param action The action the swiped edge showed.
     */
    fun performSwipeAction(article: ArticleListRow, action: ArticleSwipeAction) {
        when (action) {
            ArticleSwipeAction.MarkRead -> setRead(article, read = true)
            ArticleSwipeAction.MarkUnread -> setRead(article, read = false)
            ArticleSwipeAction.Star -> setStarred(article, starred = true)
            ArticleSwipeAction.Unstar -> setStarred(article, starred = false)
        }
    }

    /**
     * Toggles the starred state of the selected article — every route to it (the reader toolbar, the
     * Article menu) on both UIs. Like [toggleReadSelected], the target is the article the cursor points
     * at, even while its body is still loading, and the result is the opposite of the star the toolbar
     * shows for it ([selectedArticleRow], which carries every optimistic star write), so a second tap
     * undoes the first.
     */
    fun toggleStarSelected() {
        val target = cursorArticle() ?: return
        val shownStarred = selectedArticleRow.value?.takeIf { it.id == target.id }?.is_starred ?: target.is_starred
        setStarred(target, starred = shownStarred == 0L)
    }

    /**
     * Marks unread articles in the current filter as read.
     *
     * Visible articles are retained optimistically until the updated data is refreshed. Under search,
     * [ArticleListMode.Starred] or the Starred filter, only the rows on screen are marked: the first two
     * narrow the filter to an explicit subset, and the Starred filter can still show an article just
     * unstarred (its pin) that no query over starred articles would reach.
     *
     * Acts once the rows on screen belong to the current filter and mode ([ListScope]): right after
     * a switch they can still be the previous list's, and marking (or pinning) those would reach
     * articles the current list does not show. If the selection moves on again before the list
     * catches up, nothing is marked — the list the action was made for is gone. A merge moving the
     * requested tag or folder onto another id meanwhile is not such a move: the scopes are compared
     * with the current re-keys applied to both.
     */
    fun markAllRead() {
        val requested = currentScope()
        if (displayedScope() == requested) return markShownRead()
        // Counted as a pending local write while it waits, too: the write it leads to is decided only
        // once the list shows the requested scope, and a foreground-exit flush must not miss it. The
        // wait ends without the UI — the displayed scope comes from the eagerly collected DB queries —
        // and the write markShownRead dispatches counts itself before this one ends.
        pendingLocalWrites.begin()
        viewModelScope.launch {
            // From the source flows, as currentScope() is: the derived mode/narrowing lag behind them.
            combine(
                displayedScopes, _filter, _unreadOnly, _unreadOnlyStarred, _starredMode,
            ) { shown, filter, unread, unreadStarred, starred ->
                shown == scopeOf(filter, unread, unreadStarred, starred)
            }.first { it }
            // A merge may have re-keyed the requested tag or folder while this waited: compare both
            // scopes in the current id space, so the selection following the re-key is not mistaken
            // for the user switching away (which still cancels the action).
            val remap = catchUpAndGetIdRemap()
            if (currentScope().remappedBy(remap) == requested.remappedBy(remap)) markShownRead()
        }.invokeOnCompletion { pendingLocalWrites.end() }
    }

    /**
     * Runs a read/star write on [dbWriteDispatcher], in call order, and returns at once. Counted in
     * [pendingLocalWrites] from the call until it has finished — run, failed, or cancelled before it
     * started — since the write schedules its deferred sync only once it runs, and a foreground-exit
     * flush made in between must still send it.
     *
     * A write that fails is reported ([LocalWriteFailureReporter]) rather than thrown, and the
     * optimistic state it stood behind is undone ([revertFailedArticleWrite]) once the caller has
     * [ArticleWrite.register]ed it — which every caller does last, after setting that state.
     *
     * @param field Which flag [write] sets.
     * @param ids The articles whose [field] the optimistic state shows ahead of [write] — the ones a
     *   failure is undone on.
     */
    private fun launchArticleWrite(field: ArticleWriteField, ids: Collection<String>, write: suspend () -> Unit): ArticleWrite {
        val generations = generationsOf(field)
        val pending = ArticleWrite(field, ids, generations.stamp(ids))
        pendingLocalWrites.begin()
        viewModelScope.launch(dbWriteDispatcher) {
            val landed = localWriteFailureReporter.runLocalWrite(write)
            // Back on the main thread, which owns the generations and every piece of optimistic state.
            viewModelScope.launch {
                if (landed) generations.release(ids.map(::currentArticleId), pending.generation) else revertFailedArticleWrite(pending)
            }
        }.invokeOnCompletion { pendingLocalWrites.end() }
        return pending
    }

    /** Which of an article's two flags a read/star write sets. */
    private enum class ArticleWriteField { READ, STAR }

    /** The latest read write per article — see [ArticleWriteGenerations]. */
    private val readWriteGenerations = ArticleWriteGenerations()

    /** The latest star write per article — see [ArticleWriteGenerations]. */
    private val starWriteGenerations = ArticleWriteGenerations()

    private fun generationsOf(field: ArticleWriteField) = when (field) {
        ArticleWriteField.READ -> readWriteGenerations
        ArticleWriteField.STAR -> starWriteGenerations
    }

    /**
     * A read/star write [launchArticleWrite] dispatched: what it writes, its generation, and the
     * optimistic pins its caller set for it ([register]ed once they are in place).
     */
    private class ArticleWrite(val field: ArticleWriteField, val ids: Collection<String>, val generation: Long) {
        private val registered = CompletableDeferred<Unit>()

        /** The read-state pins the caller set for this write, by article id. */
        var readPins: Map<String, ArticleListRow> = emptyMap()
            private set

        /** The unstarred pins the caller set for this write, by article id. */
        var unstarredPins: Map<String, ArticleListRow> = emptyMap()
            private set

        /** Records the pins the caller set, and lets a failed write's revert run. Call exactly once. */
        fun register(
            readPins: Map<String, ArticleListRow> = emptyMap(),
            unstarredPins: Map<String, ArticleListRow> = emptyMap(),
        ) {
            this.readPins = readPins
            this.unstarredPins = unstarredPins
            registered.complete(Unit)
        }

        /** Suspends until [register] has been called. */
        suspend fun awaitRegistered() = registered.await()
    }

    /**
     * Undoes the optimistic state a failed read/star [write] stood behind, so what is shown matches
     * the DB again — on each article only while [write] is still the latest write of its kind made
     * on it ([ArticleWriteGenerations]): on any other, a newer user action owns what is shown.
     *
     * The DB's current flags are read through [dbWriteDispatcher], behind every write queued before
     * this read, so they include whatever landed after [write] failed. Then, on each such article:
     * its pins ([_pinnedReadStates], and for a star write [_pinnedUnstarredArticles]) take the DB's
     * value, as fresh instances — kept rather than dropped, so the row does not vanish from a list
     * that shows it only through its pin; the selection ([_selectedArticle], [_pendingSelectedRow])
     * takes it too; and it is recorded as the article's latest intent ([readIntents] / [starIntents]),
     * so a selection still loading its body lays the DB's value over its row rather than the failed
     * one. An article the DB no longer shows (a sync merge deleted it, and it is not starred) loses its
     * pins instead, as in [reconcilePinnedArticlesAndSelection]. Search results showing are re-run.
     *
     * Should the read itself fail, only the pins [write] set — as long as they are still in place —
     * are dropped; the next change to `articles` reconciles the rest.
     */
    private suspend fun revertFailedArticleWrite(write: ArticleWrite) {
        write.awaitRegistered()
        val generations = generationsOf(write.field)
        try {
            // In the id space of the moves applied since the write was made: its pins, intents and generations
            // have moved with them ([remapHeldArticleIds]). A move can land while the read below is out (the
            // ViewModel carries every held id over it, and the row the read asked for is then gone), so a read
            // made for ids that have moved since is made again for the current ones — each repeat follows one
            // more move, so this ends — and the flags, the generation checks and the release below all name
            // the same ids.
            var writeIds: List<String>
            var flags: Map<String, ArticleFlags>
            while (true) {
                val asked = write.ids.map(::currentArticleId)
                flags = runCatchingUnlessCancelled {
                    withContext(dbWriteDispatcher) { articleRepository.aliveArticleFlags(asked) }
                }.getOrElse { e ->
                    Log.warn(TAG, "Re-reading the articles of a failed read/star write failed", e)
                    _pinnedReadStates.update { pins -> pins.withoutPinsOf(write.readPins) }
                    _pinnedUnstarredArticles.update { pins -> pins.withoutPinsOf(write.unstarredPins) }
                    return
                }
                writeIds = write.ids.map(::currentArticleId)
                if (writeIds == asked) break
            }
            val ids = writeIds.filterTo(HashSet()) { generations.isLatest(it, write.generation) }
            if (ids.isEmpty()) return
            when (write.field) {
                ArticleWriteField.READ -> revertReadState(ids, flags)
                ArticleWriteField.STAR -> revertStarState(ids, flags)
            }
            if (searchActive.value) _searchRefreshTrigger.update { it + 1 }
        } finally {
            generations.release(write.ids.map(::currentArticleId), write.generation)
        }
    }

    /** [revertFailedArticleWrite]'s read-state half, over the articles [ids] it reverts. */
    private fun revertReadState(ids: Set<String>, flags: Map<String, ArticleFlags>) {
        _pinnedReadStates.update { pins -> pins.revertedPins(ids, flags) { pin, f -> pin.copy(is_read = f.isRead) } }
        _selectedArticle.update { article ->
            val f = article?.takeIf { it.id in ids }?.let { flags[it.id] }
            if (f != null) article.copy(is_read = f.isRead) else article
        }
        _pendingSelectedRow.update { row ->
            val f = row?.takeIf { it.id in ids }?.let { flags[it.id] }
            if (f != null) row.copy(is_read = f.isRead) else row
        }
        ids.forEach { id -> flags[id]?.let { readIntents.record(id, read = it.isRead == 1L) } }
    }

    /** [revertFailedArticleWrite]'s star half, over the articles [ids] it reverts. */
    private fun revertStarState(ids: Set<String>, flags: Map<String, ArticleFlags>) {
        _pinnedUnstarredArticles.update { pins -> pins.revertedPins(ids, flags) { pin, f -> pin.copy(is_starred = f.isStarred) } }
        _pinnedReadStates.update { pins -> pins.revertedPins(ids, flags) { pin, f -> pin.copy(is_starred = f.isStarred) } }
        _selectedArticle.update { article ->
            val f = article?.takeIf { it.id in ids }?.let { flags[it.id] }
            if (f != null) article.copy(is_starred = f.isStarred) else article
        }
        _pendingSelectedRow.update { row ->
            val f = row?.takeIf { it.id in ids }?.let { flags[it.id] }
            if (f != null) row.copy(is_starred = f.isStarred) else row
        }
        ids.forEach { id -> flags[id]?.let { starIntents.record(id, read = it.isStarred == 1L) } }
    }

    /** [markAllRead] over the rows on screen, once they belong to the current [ListScope]. */
    private fun markShownRead() {
        val filter = _filter.value
        val active = searchActive.value
        // Search results and starred mode both show a subset of the filter, and the Starred filter
        // can show unstarred pins its own query no longer reaches, so all three mark exactly the rows
        // shown rather than the whole filter. Only search has a snapshot to re-run afterwards.
        val scoped = active || currentMode() == ArticleListMode.Starred || filter == ArticleFilter.Starred
        // Everything the optimistic update below needs is read here, *before* the write is
        // dispatched — not after. dbWriteDispatcher is Dispatchers.Unconfined in tests (and could
        // race a real write landing before this reads it in production), so reading `articles`
        // after the dispatch below could already observe the post-write, all-read snapshot and see
        // no unread articles left to pin at all.
        val selected = _selectedArticle.value
        val visibleUnread = currentArticles().filter { it.is_read == 0L }
        // When scoped, exactly the unread rows the update below pins: taken from the pin-resolved
        // results rather than the raw search snapshot, which can lag an optimistic "mark as unread"
        // (its re-run is debounced) and would leave such a row pinned read but never written. Pins
        // can outrun the DB, so the write itself skips any id whose row is already read or no longer
        // visible (deleted and not starred) (updateReadStatusByIds).
        val idsToMark = if (scoped) {
            visibleUnread.map { it.id }.distinct()
        } else {
            emptyList()
        }
        if (scoped && idsToMark.isEmpty()) {
            // Nothing on screen needs marking read; skip both the DB write and the dependent search
            // refresh.
            return
        }
        // Dispatched before the optimistic state below, not after — see reconcilePinnedArticlesAndSelection's
        // own KDoc for why this order is load-bearing: it is what guarantees a concurrent reconcile
        // pass can never observe (and revert) this optimistic pin/selection using DB flags from
        // before this write has landed.
        // An explicit "read" for everything this writes, so a selection still loading its body cannot
        // apply an earlier "mark as unread" over it (see SelectionReadIntents). When scoped that is
        // exactly idsToMark; otherwise markAllAsRead marks the whole filter, which holds every row
        // listed — the ones shown read included — as well as the selection (including one still
        // loading). Also the write's generation (see ArticleWriteGenerations): a row shown read only
        // because of an earlier write that failed is written read here too, so that failure's revert
        // must not put its older unread state back over this one. And what a failure of the write
        // below is undone on.
        val marked = if (scoped) {
            idsToMark
        } else {
            (currentArticles().map { it.id } + listOfNotNull(selected?.id, selectionCursorId)).distinct()
        }
        val write = launchArticleWrite(ArticleWriteField.READ, marked) {
            if (scoped) {
                articleRepository.markArticlesAsRead(idsToMark)
                // Re-run search only after the write lands so the freshly-read state shows up.
                if (active) _searchRefreshTrigger.update { it + 1 }
            } else {
                articleRepository.markAllAsRead(filter)
            }
        }
        marked.forEach { readIntents.record(it, read = true) }
        // Optimistic update: pin every currently-visible unread article in its read state so the list
        // doesn't collapse the instant the user presses "mark all read" under unread-only.
        // All pins are cleared on filter switch / refresh, so articles disappear naturally later.
        val nowRead = clock.nowMillis()
        val updatedSelected = selected
            ?.takeIf { !scoped || it.id in idsToMark }
            ?.copy(is_read = 1L, read_at = nowRead)
        val newPins = visibleUnread.associate { it.id to it.copy(is_read = 1L) } +
            listOfNotNull(updatedSelected).associate { it.id to it.toListRow() }
        if (updatedSelected != null) _selectedArticle.value = updatedSelected
        // A selection still loading its body is marked too: markAllAsRead covers it (it is in the
        // filter), and when scoped it is if it is among idsToMark.
        _pendingSelectedRow.update { row -> if (row != null && (!scoped || row.id in idsToMark)) row.copy(is_read = 1L) else row }
        // Applied in one update so it composes with a concurrent reconcile pass rather than writing
        // back a snapshot taken before that pass dropped a pin. The new pins stay fresh instances:
        // they are new writes, which that pass's identity check must not judge.
        _pinnedReadStates.update { it + newPins }
        write.register(readPins = newPins)
    }

    /**
     * Enables or disables filtering the article list to unread articles — [setMode] with
     * [ArticleListMode.Unread] or [ArticleListMode.All].
     *
     * @param value Whether to show only unread articles.
     */
    fun setUnreadOnly(value: Boolean) = setMode(if (value) ArticleListMode.Unread else ArticleListMode.All)

    /**
     * Switches the article list's [mode]. Every route (the toolbar selector, the View menu and its
     * ⌘/Ctrl+1–3 accelerators) calls this.
     *
     * [ArticleListMode.Starred] is ignored while [starredModeEnabled] is false. Choosing it drops the
     * unstarred pins left from earlier, so the list starts from exactly the starred rows. Under the
     * Starred filter, All/Unread choose among its starred articles and leave starred mode as it was:
     * Starred stays checked there, so leaving the filter returns to the mode it was entered with.
     *
     * @param target The mode to show.
     */
    fun setMode(target: ArticleListMode) {
        if (target == currentMode()) return
        if (target == ArticleListMode.Starred) {
            if (!starredModeAvailable(_filter.value)) return
            _pinnedUnstarredArticles.value = emptyMap()
            _starredMode.value = true
            return
        }
        val value = target == ArticleListMode.Unread
        if (value) {
            retrimPinnedReadStates()
        }
        when {
            _filter.value == ArticleFilter.Starred -> {
                if (_unreadOnlyStarred.value != value) {
                    _unreadOnlyStarred.value = value
                    settingsRepository.mutateLocalSettings { it.copy(lastUnreadOnlyStarred = value) }
                }
            }
            else -> {
                _starredMode.value = false
                if (_unreadOnly.value != value) {
                    _unreadOnly.value = value
                    settingsRepository.mutateLocalSettings { it.copy(lastUnreadOnly = value) }
                }
            }
        }
    }

    /**
     * Re-trims the read-state pins: keeps every unread pin and the selection's own read pin, drops
     * the rest.
     *
     * The selection's pin is decided against the map the [MutableStateFlow.update] applies to, not
     * the one read before it, so the re-trim composes with a concurrent reconcile pass: a pin that
     * pass dropped since stays dropped, and an existing pin is kept as it is — never re-created from
     * the selection, which that pass refreshes only after the pin, and whose copy its identity check
     * would also mistake for a fresh user write (see [retrimmedSelectionPin]).
     *
     * @param verifyAlive Whether to check the selection is still alive — a DB read, run afterwards on
     *   [dbWriteDispatcher] rather than on the caller's thread, which then drops the selection's pin
     *   if it is no longer visible. A deletion a sync merge wrote does not necessarily tick the
     *   reconcile, so the refresh/sync edges and the user's own re-trims check; mark-all-read under
     *   Starred, which never did, skips it.
     */
    private fun retrimPinnedReadStates(verifyAlive: Boolean = true) {
        val before = _pinnedReadStates.value
        val candidate = selectionReadPinCandidate(before)
        var keptPin: ArticleListRow? = null
        _pinnedReadStates.update { current ->
            val kept = current.unreadPins()
            if (candidate == null) return@update kept
            val pin = retrimmedSelectionPin(before[candidate.id], current[candidate.id], candidate)
            keptPin = pin
            if (pin == null) kept else kept + (candidate.id to pin)
        }
        val pin = keptPin
        if (!verifyAlive || candidate == null || pin == null) return
        // A selected row a sync merge left no longer visible (deleted and not starred) must not stay
        // read-pinned: the `articles` merge step re-adds any read-pinned id missing from the repository
        // result, which would put deleted content back into the visible list. Checked after the re-trim
        // rather than before it, so the caller's (main) thread never waits on the DB — a write lock
        // held by a merge would stall it for as long as the merge runs. Read through dbWriteDispatcher,
        // behind any write already queued there. Only the very pin kept above is dropped: one a later
        // selection or reconcile pass replaced since belongs to that newer state.
        viewModelScope.launch {
            val alive = withContext(dbWriteDispatcher) { candidate.id in articleRepository.aliveArticleFlags(listOf(candidate.id)) }
            if (alive) return@launch
            _pinnedReadStates.update { current -> if (current[candidate.id] === pin) current - candidate.id else current }
        }
    }

    /**
     * The article the user has selected: the cursor while a newer selection is still loading its body
     * (when [_selectedArticle] is still the one being replaced), the loaded selection otherwise. The one
     * definition the re-trim and the reconcile both use, so they never protect different articles.
     * Readable off the main thread, since [selectionCursorId] is backed by a StateFlow.
     */
    private fun currentSelectionId(): String? = selectionCursorId ?: _selectedArticle.value?.id

    /**
     * The read pin a re-trim keeps for the selection, before its alive check.
     *
     * @param pins The read-state pins the re-trim starts from.
     * @return The selected article's row — or, while a newer selection is still loading, that
     *   selection's own pin or listed row — if it is read; null otherwise.
     */
    private fun selectionReadPinCandidate(pins: Map<String, ArticleListRow>): ArticleListRow? {
        val selected = _selectedArticle.value
        val cursor = currentSelectionId()
        if (cursor != null && cursor != selected?.id) {
            // A newer selection is still loading its body, so [_selectedArticle] is the article
            // being replaced. That selection is the one to keep: its own pin (selectArticle pins a
            // row that was unread) or, for a row that was already read, its row as listed — or it
            // disappears from an unread-only list for good, since its hydration never pins.
            return pins[cursor] ?: ungatedArticles().firstOrNull { it.id == cursor && it.is_read == 1L }
        }
        if (selected == null || selected.is_read != 1L) return null
        return selected.toListRow()
    }

    /**
     * Revalidates every optimistic pin (and the current selection's cached flags) against the DB's
     * current state, so a pin can never hide an external change forever.
     *
     * [_pinnedReadStates]/[_pinnedUnstarredArticles] intentionally show a value that outruns the
     * DB while their own write is still in flight (see each of [selectArticle]/[toggleRead]/
     * [toggleStar]/[markAllRead]'s own comments) — but nothing here ever
     * re-checks that the DB actually caught up, so a pin that started as "optimistic" could
     * otherwise stay wrong forever once something *external* changes the same article: another
     * device's sync propagating a "mark unread" or a restar, or a deletion leaving it no longer visible
     * (deleted and not starred). This runs
     * on every write to `articles` (via the `articleChangeSignal` collector below) precisely so
     * such a change surfaces promptly rather than staying hidden until the next filter switch.
     *
     * The concurrency argument this relies on — that a pin observed here can never be checked
     * *before* the write that justified it has landed — is spelled out where the read happens,
     * below.
     */
    private suspend fun reconcilePinnedArticlesAndSelection() {
        val readStateSnapshot = _pinnedReadStates.value
        val unstarredSnapshot = _pinnedUnstarredArticles.value
        val selectedSnapshot = _selectedArticle.value
        if (readStateSnapshot.isEmpty() && unstarredSnapshot.isEmpty() && selectedSnapshot == null) return
        // Resolved with ONE query covering all three, outside the update lambdas below. Per-pin
        // getById was both an N+1 (each one a full row on its own connection) and inside a CAS retry
        // loop that can re-run it; "mark all read" sizes the read map to the whole visible list, and
        // this runs on every articles write.
        //
        // Read via dbWriteDispatcher, not the `dispatcher` this function itself runs on (see the
        // articleChangeSignal collector in init, below) — deliberately, and this is the ordering
        // argument every optimistic-update call site above points back to. _pinnedReadStates/
        // _pinnedUnstarredArticles/_selectedArticle are all MutableStateFlow, so if this function
        // observes a given pin/selection value, the Main-thread write that produced it has already
        // happened (StateFlow's memory-visibility guarantee) — and every call site that sets one of
        // these now dispatches its DB write to dbWriteDispatcher strictly *before* that state update,
        // so that write was necessarily enqueued on dbWriteDispatcher before this value became
        // observable. Reading here through the same dbWriteDispatcher — which runs everything
        // dispatched to it in FIFO order (limitedParallelism(1)) — therefore guarantees this read
        // executes *after* that write lands, never seeing a stale pre-write value that would
        // otherwise make this function incorrectly drop a still-valid optimistic pin/selection. This
        // is not "same thread, so it's safe" — the two sides run on different dispatchers.
        val ids = readStateSnapshot.keys + unstarredSnapshot.keys + listOfNotNull(selectedSnapshot?.id)
        val flags = withContext(dbWriteDispatcher) { articleRepository.aliveArticleFlags(ids) }
        // An id with no visible row is either gone or was moved onto another id by a feed merge — whose
        // commit re-runs this before its re-keys reach anything else. Asked of the database first (the
        // same queue, so after the same writes), and a moved one is carried over to the id it has now
        // ([remapHeldArticleIds], on the main thread, which owns the selection) instead of being dropped;
        // the pass then starts over on the moved state. A moved id resolves to a live row's id, which
        // is never itself moved, so the second pass finds nothing more to move.
        val missing = ids.filterNot { it in flags }
        if (missing.isNotEmpty()) {
            val moved = withContext(dbWriteDispatcher) { articleRepository.movedArticleIds(missing) }
            if (moved.isNotEmpty()) {
                viewModelScope.launch { remapHeldArticleIds(moved) }.join()
                return reconcilePinnedArticlesAndSelection()
            }
        }
        if (readStateSnapshot.isNotEmpty()) {
            _pinnedReadStates.update { pinned ->
                // Read inside the CAS loop, so a retry sees the selection as of that attempt.
                reconciledReadPins(pinned, readStateSnapshot, flags, currentSelectionId())
            }
        }
        if (unstarredSnapshot.isNotEmpty()) {
            _pinnedUnstarredArticles.update { pinned -> reconciledUnstarredPins(pinned, unstarredSnapshot, flags) }
        }
        // Keeps the detail pane's toolbar (read/star toggle state) from staying stale forever behind
        // an external change, the same way the two pins above do for the list. Body/title are left
        // alone — this only ever revalidates the two flags, never re-fetches content.
        selectedSnapshot?.let { selected ->
            val current = flags[selected.id] ?: return@let
            if (current.isRead != selected.is_read || current.isStarred != selected.is_starred) {
                _selectedArticle.update {
                    if (it?.id == selected.id) it.copy(is_read = current.isRead, is_starred = current.isStarred) else it
                }
            }
        }
    }

    /**
     * Carries every article id held here over a feed merge that moved those articles onto other ids
     * ([moved]: old id -> the id each has now, read from `ks_id_remap` by the caller): the read-state and
     * unstarred pins (their rows' ids, and their feed ids through the published feed re-keys), the
     * selection, its cursor, pending row and header, the read/star intents and write generations, the
     * new-articles tracking and its viewport, and the saved article. Article re-keys are not published
     * as a whole (see `IdRemap`), so each holder is moved here, the moment the database shows a held id
     * moved — before anything takes its row for deleted. The cursor moves without counting as a
     * selection: the list does not scroll to it ([selectionRevealRequests]).
     *
     * Main thread only, like the selection it moves. Idempotent: an id already moved is no longer held.
     */
    private fun remapHeldArticleIds(moved: Map<String, String>) {
        val applicable = moved.filter { (old, new) -> old != new }
        if (applicable.isEmpty()) return
        // Folded, so an id captured before an earlier move still reaches the latest one.
        for ((key, value) in articleIdMoves) applicable[value]?.let { articleIdMoves[key] = it }
        articleIdMoves.putAll(applicable)
        val feedRemap = idRemaps.current.value
        fun ArticleListRow.moved(): ArticleListRow =
            applicable[id]?.let { copy(id = it, feed_id = feedRemap.feed(feed_id)) } ?: this
        _pinnedReadStates.update { it.withMovedKeys(applicable) { row -> row.moved() } }
        _pinnedUnstarredArticles.update { it.withMovedKeys(applicable) { row -> row.moved() } }
        _selectedArticle.update { article ->
            article?.let { a -> applicable[a.id]?.let { a.copy(id = it, feed_id = feedRemap.feed(a.feed_id)) } } ?: article
        }
        _pendingSelectedRow.update { row -> row?.moved() }
        _headerArticleId.update { id -> id?.let { applicable[it] ?: it } }
        _bodyLookupFailedId.update { id -> id?.let { applicable[it] ?: it } }
        // The backing flow directly: the setter would forget the intents counted since the selection.
        _selectionCursor.update { id -> id?.let { applicable[it] ?: it } }
        readIntents.remap(applicable)
        starIntents.remap(applicable)
        readWriteGenerations.remap(applicable)
        starWriteGenerations.remap(applicable)
        _visibleRange.update { it?.remappedBy(applicable) }
        _newArticleTracking.update { it.withRemapped(applicable) }
        if (settingsRepository.getLocalSettings().lastArticleId in applicable) {
            settingsRepository.mutateLocalSettings { settings ->
                settings.lastArticleId?.let { applicable[it] }?.let { settings.copy(lastArticleId = it) } ?: settings
            }
        }
    }

    /**
     * Toggles between newest-first and oldest-first article ordering (the View menu's route).
     */
    fun toggleSort() {
        setNewestFirst(!_newestFirst.value)
    }

    /**
     * Sets the article ordering explicitly (the list mode menu's check items) and saves it for the
     * next launch. Choosing the order already in effect changes nothing and writes nothing.
     */
    fun setNewestFirst(newestFirst: Boolean) {
        if (_newestFirst.value == newestFirst) return
        _newestFirst.value = newestFirst
        settingsRepository.mutateLocalSettings { it.copy(lastNewestFirst = newestFirst) }
    }

    // --- Search controls ---

    /**
     * Updates the search query.
     *
     * Deliberately does not touch [_pinnedReadStates] or [browsingEpoch] — unlike a filter
     * switch, a query change doesn't start a fresh browsing context, it narrows the *same* one.
     * `_pinnedReadStates` is shared between the underlying filter's own list and search results
     * over it (see [searchResultsSnapshot]'s own combine), so clearing it here would drop a just-read
     * article from the filter's list the instant the user types a character into an
     * always-visible field ([PaneLayout.Triple]'s sidebar). [searchResultsSnapshot] never merges a
     * pinned id back in that the fresh query no longer matches (see its own comment), so nothing pinned
     * under a previous query can leak into results that don't match it.
     *
     * @param query The new search query.
     */
    fun setSearchQuery(query: String) = searchState.setQuery(query)

    private val addFeedPreviewResolver = AddFeedPreviewResolver(feedRepository, tagRepository)

    /** @see AddFeedPreviewResolver.resolvePreview */
    suspend fun resolvePreview(rawUrl: String): AddFeedPreview = addFeedPreviewResolver.resolvePreview(rawUrl)

    /** @see AddFeedPreviewResolver.subscribeFeeds */
    suspend fun subscribeFeeds(urls: List<String>): SubscribeOutcome {
        // The loaded feed list, not feeds.value: before the first DB emission that reads as empty,
        // which would file a feed subscribed under a selected feed into the unfiled group.
        val loadedFeeds = feedsSnapshot.filterNotNull().first()
        val placement = newFeedPlacement(_filter.value, _selectedRowInstance.value, loadedFeeds)
        val outcome = addFeedPreviewResolver.subscribeFeeds(
            urls,
            placement.folderId,
            placement.afterFeedId,
            placement.beforeFeedId,
            placement.tagId,
        )
        // Subscribing is the user's own action, and whatever it fetched is right there in front of
        // them — it was never "missed". Acknowledge exactly the subscribed feeds' articles instead
        // of resetting the whole baseline: a reset would drop any unseen ids the user genuinely
        // hasn't scrolled to yet, and — when the current filter isn't affected by the subscription
        // and so never re-emits — leave the baseline unseeded, so the next real arrival would only
        // re-seed it and be missed. withAcknowledged gives the same result whether the raw query's
        // own emission for the fetched articles lands before or after this point.
        if (outcome.feedIds.isNotEmpty()) {
            val ids = withContext(dbWriteDispatcher) { articleRepository.articleIdsByFeeds(outcome.feedIds) }
            _newArticleTracking.update { it.withAcknowledged(ids) }
        }
        return outcome
    }

    /**
     * Unsubscribes from a feed and switches to the all-articles filter if it is selected. The DB
     * write is queued behind the feed list's earlier writes ([feedListWrites]); the filter falls back
     * only once the write has landed and the feed list has stopped showing the feed
     * ([DeletedItemFallback]) — until then the feed is still shown, so the selection stays on it, and
     * selecting it again in between still falls back. A write that fails leaves the filter and the
     * open article as they were, since the feed is still subscribed.
     *
     * Only this action's own successful write moves the selection: a feed removed by a sync merge
     * leaves the selection alone (external-spec §9, "Least surprise").
     *
     * @param id The identifier of the feed to unsubscribe from.
     */
    fun unsubscribeFeed(id: String) {
        // Compared in the current re-key map's id space, as a tag's or folder's fallback is
        // (FeedListActions): a merge can have moved the feed — and the selection with it — onto
        // another id by the time the fallback runs.
        val fallBack = {
            val current = catchUpAndGetIdRemap().feed(id)
            if (_filter.value == ArticleFilter.Feed(current)) selectFilter(ArticleFilter.All)
        }
        feedListWrites.enqueue({ feedRepository.unsubscribeFeed(id) }) {
            fallBackOnceHidden(DeletedTarget.Feed(id), fallBack)
        }
    }

    /**
     * Sets (or, with `null`, clears) a feed's custom title. The DB write is queued behind the feed
     * list's earlier writes ([feedListWrites]).
     */
    fun renameFeed(id: String, title: String?) {
        feedListWrites.enqueue { feedRepository.renameFeed(id, title) }
    }

    /**
     * What's in flight right now — feed refreshes, syncs (manual, debounced, or background), and
     * whole refresh-then-sync sequences, including the gap between a sequence's two operations
     * where neither [ActivitySnapshot.feedRefreshing] nor [ActivitySnapshot.syncing] is up. One
     * consistent snapshot, current the instant any of them starts or ends — see
     * [ActivityCenter.activity].
     */
    val activity: StateFlow<ActivitySnapshot> = activityCenter.activity

    /**
     * The feeds whose row shows the refreshing indicator: those being refreshed by any route — see
     * [FeedRepository.refreshingFeedIds] —, each under the id its feed has now: a refresh is counted
     * under the id it started with, and a merge that moves the feed meanwhile (a sync merge, or the
     * refresh's own redirect merge) must not take the spinner off the row the feed became.
     */
    val refreshingFeedIds: StateFlow<Set<String>> =
        combine(feedRepository.refreshingFeedIds, idRemaps.current) { ids, remap -> remap.feeds(ids) }
            .distinctUntilChanged()
            .stateIn(viewModelScope, started, emptySet())

    /**
     * The collapsed folders whose row shows the refreshing indicator, since their feeds' own rows
     * are hidden — see [collapsedFoldersRefreshing].
     */
    val refreshingFolderIds: StateFlow<Set<String>> =
        combine(feeds, refreshingFeedIds, collapsedFolderIds, ::collapsedFoldersRefreshing)
            .distinctUntilChanged()
            .stateIn(viewModelScope, started, emptySet())

    // Refresh / sync actions live in their own class; this ViewModel only delegates to it.
    private val refreshController = HomeRefreshController(
        scope = viewModelScope,
        dispatcher = dispatcher,
        runner = refreshCycleRunner,
        activityCenter = activityCenter,
        currentFilter = { _filter.value },
        retrimPins = ::retrimPinnedReadStates,
    )

    /**
     * Refreshes the feed [feedId] names, from its current row. Takes the id rather than a row so no
     * caller can hand over a copy whose conditional-request fields lag behind (as
     * [structuralFeeds]' rows do). See [HomeRefreshController.refreshFeed].
     */
    fun refreshFeed(feedId: String) = refreshController.refreshFeed(feedId)

    /**
     * Refreshes all feeds, notifies about newly available articles when enabled, and synchronizes
     * data — unless anything is already in flight. See [HomeRefreshController.refreshAll].
     */
    fun refreshAll() = refreshController.refreshAll()

    /**
     * The selections whose pull-to-refresh is still running. See
     * [HomeRefreshController.pullRefreshingFilters].
     */
    val pullRefreshingFilters: StateFlow<Set<ArticleFilter>> get() = refreshController.pullRefreshingFilters

    /**
     * What the refreshes the user started (pull, Refresh All, a feed's Refresh) are doing — the iOS
     * toolbar status. See [ManualRefreshStatus].
     */
    val manualRefreshStatus: StateFlow<ManualRefreshStatus> get() = refreshController.manualRefreshStatus

    /** Pull-to-refresh on the current selection. See [HomeRefreshController.pullToRefresh]. */
    fun pullToRefresh() = refreshController.pullToRefresh()

    /**
     * Pull-to-refresh on every feed, whatever is selected — the iOS sidebar's pull. Tracked as
     * [ArticleFilter.All] in [pullRefreshingFilters]. See [HomeRefreshController.pullToRefresh].
     */
    fun pullToRefreshAll() = refreshController.pullToRefresh(ArticleFilter.All)

    /**
     * "Sync now" from Home (toolbar button, Feed menu). Delegates to the one [ManualSync] every
     * route shares, so it runs under the same guard as the cloud-sync settings tab's button and is
     * a no-op whenever [canSyncNow] is false. The pinned-row re-trim around it happens in the
     * [ManualSync.runs] collector below, not here, so it covers a sync started from Settings too.
     */
    fun sync() = manualSync.syncNow()

    /** See [ManualSync.canSyncNow]. */
    val canSyncNow: StateFlow<Boolean> get() = manualSync.canSyncNow

    /** See [ManualSync.disabledByAuth]. */
    val syncDisabledByAuth: StateFlow<Boolean> get() = manualSync.disabledByAuth

    init {
        // Re-trim on both edges of every manual sync, whichever route started it: before, so rows
        // read until now don't carry into the synced list; after, against the selection as it
        // stands then (it may have changed while the sync ran).
        viewModelScope.launch {
            manualSync.runs.collect { retrimPinnedReadStates() }
        }
    }

    /** Discards the cloud sync data and re-uploads local fresh (recovery for a corrupt/incompatible
     *  cloud DB). Errors surface via the notification center from [SyncRepository]. */
    fun resetCloudData() {
        viewModelScope.launch { withContext(dispatcher) { syncRepository.resetCloudData() } }
    }

    /** See [ManualSync.connected]. */
    val cloudConnected: StateFlow<Boolean> get() = manualSync.connected

    // --- Tag actions ---
    //
    // These and the folder actions below queue their write on [feedListWrites] and return at once
    // (see [FeedListActions]); the state they show catches up through the DB-backed flows.

    /**
     * Creates a tag and, when [attachToFeedId] is given, attaches it to that feed in the same write
     * (a feed row's "New tag…").
     *
     * Blank names are ignored.
     *
     * @param name The tag's name (trimmed).
     * @param color The tag's color, or `null` for none.
     * @param attachToFeedId The feed to attach the new tag to, or `null` to only create it.
     */
    fun createTag(name: String, color: String? = null, attachToFeedId: String? = null) =
        feedListActions.createTag(name, color, attachToFeedId)

    /**
     * Renames a tag, leaving its color alone. Every rename route (inline field, sheet, context menu)
     * calls this.
     *
     * Blank names are ignored.
     *
     * @param id The identifier of the tag to rename.
     * @param name The tag's new name.
     */
    fun renameTag(id: String, name: String) = feedListActions.renameTag(id, name)

    /**
     * Sets a tag's color, leaving its name alone. Every color-picking route calls this.
     *
     * @param id The identifier of the tag to recolor.
     * @param color The tag's new color, or `null` to remove the color.
     */
    fun setTagColor(id: String, color: String?) = feedListActions.setTagColor(id, color)

    /**
     * Deletes a tag and resets the active filter if it references the deleted tag — once the queued
     * write has landed and the feed list has stopped showing the tag, so a delete that fails changes
     * nothing (see [FeedListActions.deleteTag]).
     *
     * @param id The identifier of the tag to delete.
     */
    fun deleteTag(id: String) = feedListActions.deleteTag(id)

    /**
     * Updates whether a feed is associated with a tag.
     *
     * @param feedId The ID of the feed.
     * @param tagId The ID of the tag.
     * @param attached Whether the tag should be associated with the feed.
     */
    fun setFeedTag(feedId: String, tagId: String, attached: Boolean) =
        feedListActions.setFeedTag(feedId, tagId, attached)

    // --- Folder actions ---

    /**
     * Creates a folder and, when [moveFeedId] is given, moves that feed into it in the same write
     * (a feed row's "New folder…").
     *
     * Blank names are ignored.
     *
     * @param name The folder's name (trimmed).
     * @param moveFeedId The feed to move into the new folder, or `null` to only create it.
     */
    fun createFolder(name: String, moveFeedId: String? = null) = feedListActions.createFolder(name, moveFeedId)

    /** Renames a folder. Blank names are ignored. */
    fun updateFolder(id: String, name: String) = feedListActions.updateFolder(id, name)

    /**
     * Deletes a folder, removes it from the collapsed-folder state and resets the active filter if
     * it is the deleted folder — once the queued write has landed and the feed list has stopped
     * showing the folder, so a delete that fails changes nothing (see [FeedListActions.deleteFolder]).
     *
     * @param id The identifier of the folder to delete.
     */
    fun deleteFolder(id: String) = feedListActions.deleteFolder(id)

    /**
     * Moves a feed into a folder and optionally positions it relative to another feed.
     *
     * @param feedId The identifier of the feed to move.
     * @param folderId The destination folder identifier, or `null` to remove the feed from a folder.
     * @param targetFeedId The identifier of the feed to position the moved feed relative to, or `null` to use the default position.
     */
    fun moveFeed(feedId: String, folderId: String?, targetFeedId: String? = null) =
        feedListActions.moveFeed(feedId, folderId, targetFeedId)

    /**
     * Reorders a folder relative to the specified target folder.
     *
     * @param draggedFolderId The identifier of the folder being moved.
     * @param targetFolderId The identifier of the folder to move before, or `null` to move to the end.
     */
    fun reorderFolders(draggedFolderId: String, targetFolderId: String?) =
        feedListActions.reorderFolders(draggedFolderId, targetFolderId)

    // Applies the tag/folder/feed id re-keys a merge publishes to the state held here (see
    // [IdRemapping]). Declared after every property it touches.
    private val idRemapping = IdRemapping(
        idRemaps, _filterSelection, _selectedRowInstance, expansion, refreshController,
        deletedFeedFallback, deletedTagFallback, deletedFolderFallback,
    )

    /** See [IdRemapping.catchUp]: the ViewModel's state is in the current re-key map's id space. */
    private fun catchUpIdRemap() = idRemapping.catchUp()

    /** See [IdRemapping.catchUpAndGet]: [catchUpIdRemap], then the map an id is resolved by. */
    private fun catchUpAndGetIdRemap(): IdRemap = idRemapping.catchUpAndGet()

    /**
     * Re-reads the committed `ks_id_remap` and publishes it ([IdRemaps.publishFromDb], under its
     * lock), off the main thread. A merge publishes the map only after it commits, so a list that was
     * re-run by another write in between already shows a re-keyed row while the published map is stale;
     * a decision that an item "disappeared" must first catch the map up from here. Throws on a failed read.
     */
    private suspend fun loadIdRemapFromDb() = withContext(dispatcher) { idRemaps.publishFromDb() }

    /**
     * Catches the published re-key map up with the committed database, then applies it to the state held
     * here — the one implementation both UIs call before concluding that a row they hold (an inline
     * rename's) disappeared from the list, since the lists can reach them ahead of the map (see
     * [loadIdRemapFromDb]). Returns whether the read succeeded; a failure is logged (best effort,
     * docs/error-design.md), and the caller then leaves the row undecided rather than concluding it
     * disappeared — the next list value asks again.
     */
    suspend fun catchUpIdRemapFromDb(): Boolean {
        val caughtUp = runCatchingUnlessCancelled { loadIdRemapFromDb() }.onFailure { e ->
            Log.warn(TAG, "Catching up the id re-keys failed", e)
        }.isSuccess
        if (caughtUp) catchUpIdRemap()
        return caughtUp
    }

    // Last in the class body: every property the re-key collector touches is initialized by now.
    init {
        idRemapping.collectIn(viewModelScope)
        if (!launchFilter.validated) validateRestoredFilterOnceRemapLoaded()
    }
}
