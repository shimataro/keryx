import Foundation
import KeryxShared
import Observation
import SwiftUI

/// Mirrors `HomeViewModel`'s `StateFlow`s as plain `@Observable` properties, so SwiftUI views read
/// them like any other observable state instead of collecting a `SkieSwiftStateFlow` themselves.
///
/// `@MainActor`: every property write below must land on the actor SwiftUI observes from. Each
/// `for await` loop resumes wherever `HomeViewModel`'s own coroutine scope dispatches it; pinning
/// both this class and every `observe*` method to `@MainActor` is what makes each resumption hop
/// back here automatically, and what lets `startObserving()` fan every loop out as a `@MainActor`
/// child task (see its own comment).
///
/// One `observe*` loop per `StateFlow` exposed. This class only carries what the app screens have
/// needed so far; add a property + loop pair here as more of `HomeViewModel`'s state is read. Not
/// `pagerArticles`: that flow is `WhileSubscribed`, and observing it here would keep it running for
/// the app's whole life — the iOS pager collects it itself, while on screen (`ReaderPagerObservable`).
@MainActor
@Observable
final class HomeObservable: ObservableAssignment {
    let viewModel: HomeViewModel
    /// Builds a fresh `AddFeedController` for one presentation of the add-feed sheet — never
    /// cached, since `KeryxSdk.newAddFeedController()` itself returns a new instance every call.
    let makeAddFeedController: () -> AddFeedController

    /// The latest `feeds` emission, always — the rows action-time lookups (`requestDelete`'s
    /// selection target) resolve through. Not observed: a refresh re-emits it once per fetched feed, so views read
    /// `hasFeeds` / `feedsById` / `sidebar` / `subscribedFeedUrls` instead, which only change with
    /// `HomeViewModel.structuralFeeds`.
    @ObservationIgnored private(set) var feeds: [Feeds] = []
    private(set) var hasFeeds = false
    /// `HomeViewModel.articleListBody` — whether the article list has loaded at all yet, and
    /// whether there are no feeds; what the list's empty states are decided from.
    private(set) var listBody: ArticleListBody = .pending
    /// `HomeViewModel.articleListHasRows` — whether the view model's article list has any rows, which
    /// `articleListCatchingUp` compares with the rows this observable has built.
    private(set) var listHasRows = false
    /// The latest `structuralFeeds` emission — what `sidebar`, `feedsById` and the selection target
    /// are built from. Its `Feeds` may lag behind `feeds` in `updated_at`
    /// (`feedsStructurallyEqual`). Not observed: views read what is derived from it.
    @ObservationIgnored private var structuralFeeds: [Feeds] = []
    /// Built from `structuralFeeds`, so its `Feeds` lag behind `feeds` the same way.
    private(set) var feedsById: [String: Feeds] = [:]
    /// Every subscribed feed's `url`, for the add-feed sheet's already-subscribed check
    /// (`addFeedAlreadySubscribed(url:subscribedUrls:)`); assigned only when it changes.
    private(set) var subscribedFeedUrls: Set<String> = []
    private(set) var tags: [Tags] = []
    private(set) var folders: [Folders] = []
    /// Every tag's and folder's display name with its ordinal among the rows sharing its name
    /// (`HomeViewModel.tagFolderLabels` — `NameOrdinals.kt` in `:shared` decides it), what
    /// `NameLabel.text` renders as "X (2)". One snapshot, so a name and its ordinal always agree. Drives
    /// `sidebar` (the rows' titles), the context menus, the delete alerts and the menu bar.
    private(set) var labels: TagFolderLabelSet = .empty
    /// The same snapshot as the Kotlin value the shared functions take (`articleListOrdinalName`).
    @ObservationIgnored private var kotlinLabels: TagFolderLabels = TagFolderLabels.companion.EMPTY
    /// The tag/folder/feed id re-keys a merge has published (`HomeViewModel.idRemap`): what an
    /// id or row key held from before a re-key — an inline rename's — is compared through.
    private(set) var idRemap: SidebarIdRemap = .empty
    private(set) var feedTagMap: [String: Set<String>] = [:]
    /// `HomeViewModel.feedFetchProblems` — why a feed row is flagged, by feed id; part of `sidebar`.
    @ObservationIgnored private var feedFetchProblems: [String: FeedFetchProblem] = [:]
    private(set) var unreadByFeed: [String: Int64] = [:]
    private(set) var unreadByTag: [String: Int64] = [:]
    private(set) var unreadByFolder: [String: Int64] = [:]
    private(set) var totalUnread: Int64 = 0
    private(set) var starredUnreadCount: Int64 = 0

    private(set) var filter: ArticleFilter = ArticleFilterAll()
    /// The generation of the user's selection that put `filter` there (`FilterSelection`): it moves on
    /// a switch to another filter, and not when a merge re-keys the selected tag or folder (which
    /// changes `filter` alone). What the article list keys its scroll-to-top on.
    var filterGeneration: Int64 { filterTracker.generation }
    @ObservationIgnored private var filterTracker = FilterSelectionTracker()
    /// How many times the user has selected a row (`HomeViewModel.selectedRowGeneration`). The sidebar
    /// scrolls to the selected row when it moves — not when `selectedRowInstance` changes, which a merge
    /// re-keying the selected tag or folder does too.
    private(set) var selectedRowGeneration: Int64 = 0
    /// The article list's pull in flight — see `pullToRefresh()`.
    @ObservationIgnored private let articleListPull = AbandonableRefresh()
    private(set) var selectedRowInstance: FeedListRowSelection = FeedListRowSelectionAll()
    private(set) var collapsedFolderIds: Set<String> = []
    private(set) var expandedTagIds: Set<String> = []
    /// The sidebar's structure derived from the fields above — see `SidebarModel`. Rebuilt at most
    /// once per MainActor turn however many of its inputs changed in it (`sidebarRebuild`).
    private(set) var sidebar = SidebarModel.empty
    /// `sidebar.sortedFolders` / `sortedTags`, assigned only when they change, for the menu bar
    /// (`HomeCommands`): reading them through `sidebar` rebuilt it on every sidebar rebuild.
    private(set) var sortedFolders: [Folders] = []
    private(set) var sortedTags: [Tags] = []

    private(set) var searchQuery: String = ""
    /// What `searchQuery` lets a search do (`HomeViewModel.searchQueryKind`: no usable term, only excluded terms, or
    /// searchable), assigned only when that changes — the article list reads this rather than `searchQuery`, which
    /// changes with every keystroke.
    private(set) var searchQueryKind: SearchQueryKind = .empty
    private(set) var searchBarVisible: Bool = false
    private(set) var searchActive: Bool = false
    private(set) var searching: Bool = false
    /// The latest `searchResults` emission, which `searchRows` is built from. Not observed: views
    /// read `searchRows` / `hasSearchResults`.
    @ObservationIgnored private var searchResults: [ArticleSearchResult] = []
    /// Whether `searchRows` has any row — assigned together with it, so the two never disagree.
    private(set) var hasSearchResults = false
    private(set) var pendingSearchFocus: Bool = false

    private(set) var listMode: ArticleListMode = .all
    private(set) var starredModeEnabled: Bool = true
    private(set) var newestFirst: Bool = true
    private(set) var canHideRead: Bool = false

    /// The latest `articles` emission, which `articleRows` is built from. Not observed: views read
    /// `articleRows`.
    @ObservationIgnored private var articles: [ArticleListRow] = []
    /// `articles` / `searchResults` resolved into display rows — see `ArticleRowModel`. Rebuilt
    /// once per emission of either (or of `feeds`, whose titles and favicons the rows show), never
    /// per body evaluation, off the main actor (`ArticleRowList.buildInBackground`); assigned only
    /// when some row actually changed.
    private(set) var articleRows = ArticleRowList.empty
    /// Whether an `articleRows` build is in flight. While it is, an empty `articleRows` may only
    /// be the previous emission's, so the list shows no "no articles" message until it lands.
    private(set) var articleRowsBuilding = false
    private(set) var searchRows = ArticleRowList.empty
    /// The filter the latest `articles` / `searchResults` emission belongs to (`FilteredArticleRows`):
    /// `filter` and the rows arrive on separate flows, in either order.
    @ObservationIgnored private var articlesFilter: ArticleFilter?
    @ObservationIgnored private var searchResultsFilter: ArticleFilter?
    /// The filter `articleRows` / `searchRows` were built for — assigned together with them.
    @ObservationIgnored private var articleRowsFilter: ArticleFilter?
    @ObservationIgnored private var searchRowsFilter: ArticleFilter?
    /// Whether `articleRows` / `searchRows` belong to the current `filter` rather than still to the
    /// previous one. The iOS list scrolls back to the top after a filter switch only once this holds
    /// (`ArticleListTopReset`): a scroll aimed at the previous filter's rows is out of range once the
    /// new rows land in the same update, which UIKit answers by raising an exception.
    private(set) var articleRowsMatchFilter = false
    private(set) var searchRowsMatchFilter = false
    /// The in-flight background build of each list. A newer request cancels the older one, and a
    /// result is applied only if it is still the latest request's (`rowListGeneration`), so an
    /// older emission's rows can never land over a newer one's.
    @ObservationIgnored private var articleRowsBuild: (task: Task<Void, Never>, generation: Int)?
    @ObservationIgnored private var searchRowsBuild: (task: Task<Void, Never>, generation: Int)?
    /// The last `ArticleRowList.generation` handed out — shared by both lists, so a table switched
    /// from one to the other never mistakes them for the same rows.
    @ObservationIgnored private var rowListGeneration = 0
    /// Each feed's title and favicon as the article rows show them; a `feeds` emission that leaves
    /// this unchanged (a refresh moving only `updated_at`) does not touch the rows.
    private var feedRowInfo: [String: FeedRowInfo] = [:]
    @ObservationIgnored private var sidebarRebuild: CoalescedAction?
    private(set) var newArticleCount: Int = 0

    /// `HomeViewModel.selectedArticleRow` — the selection's row, current the moment an article is
    /// selected (before its body has loaded). What the reader's toolbar and the menu bar act on.
    private(set) var selectedArticleRow: ArticleListRow?
    /// `HomeViewModel.readerContent` — what the macOS reader shows: nothing, the selection's header
    /// while its body is held up past the grace period, or the loaded article. The iOS pager reads
    /// its loaded article (`loadedArticle`), and whether the selection's body lookup failed
    /// (`readerPageBodyPending`).
    private(set) var readerContent: ReaderContent = ReaderContentNone.shared
    // Narrow facts about the selection for the menu bar (`HomeCommands`) and the article list,
    // assigned only when they change: reading `selectedArticleRow` / `filter` / the feed list there directly
    // made every article selection, star/read toggle and feed refresh re-evaluate them all.
    private(set) var hasSelectedArticle = false
    private(set) var selectedArticleId: String?
    /// `HomeViewModel.selectionRevealRequests` — one more per selection the user makes. The article
    /// list scrolls the selection into view when this changes, not when `selectedArticleId` does: that
    /// also moves back without the user acting (a selection found tombstoned).
    private(set) var selectionRevealRequests = 0
    private(set) var selectedArticleHasUsableUrl = false
    /// `canOpenInBrowser` for the selected article's URL — Open in Browser's own (http(s)) rule.
    private(set) var selectedArticleCanOpenInBrowser = false
    /// `HomeViewModel.selectedArticleShownUnread` — whether the reader's read/unread button shows "unread".
    private(set) var selectedArticleShownUnread = false
    /// The sidebar item the selected filter resolves to (`resolveFeedListSelectionTarget`).
    private(set) var feedListSelectionTarget: FeedListSelectionTarget?
    /// The selected filter's display name (`articleListTitle`), the iOS article list's navigation
    /// title — the same name Android's narrow-layout header shows.
    private(set) var articleListTitle: String = L("home_all_feeds")
    private(set) var selectedFeedName: String?
    private(set) var selectedFeedFaviconUrl: String?
    private(set) var articleContents: [String: ArticleReaderRow] = [:]
    /// `HomeViewModel.articleContentsUnavailable` — pager pages whose body lookup ended without one.
    private(set) var articleContentsUnavailable: Set<String> = []
    private(set) var cloudConnected: Bool = false
    /// `HomeViewModel.canSyncNow` — the "Sync now" predicate every route shares.
    private(set) var canSyncNow: Bool = false
    /// `HomeViewModel.syncDisabledByAuth` — the shared decision that the sync button is disabled
    /// because of the sign-in (true implies `canSyncNow` is false).
    private(set) var syncDisabledByAuth: Bool = false
    private(set) var activity = ActivitySnapshot(feedRefreshCount: 0, syncCount: 0, refreshCycleCount: 0)
    /// `HomeViewModel.refreshingFeedIds` — the feeds whose sidebar row shows the refreshing indicator.
    private(set) var refreshingFeedIds: Set<String> = []
    /// `HomeViewModel.refreshingFolderIds` — the collapsed folders whose row shows it.
    private(set) var refreshingFolderIds: Set<String> = []

    /// Bumped by every copy of the displayed article's URL (`copyArticleUrl`, shared by the reader's
    /// own button, the menu bar's / keyboard's Copy URL command and the article row's context menu)
    /// so the reader can flash a "copied" confirmation, matching Compose's own copy pulse
    /// (`ArticleUrlCopier.kt`). Copying a feed or site URL never bumps it. Not itself a
    /// `HomeViewModel` `StateFlow` — this is UI-only feedback state, kept here alongside it for the
    /// same reason Compose's own pulse lives in the screen's `ArticleUrlCopier`, not the ViewModel.
    private(set) var copyPulse: Int = 0

    #if os(iOS)
    /// The iOS toast that confirms an article URL copy (`copyConfirmation`). Whether a copy is
    /// confirmed at all is the shared plan's decision (`ArticleUrlCopy`); on iOS — no OS confirmation,
    /// and the reader's ✓ is often off screen (a long-pressed row is not selected, and at iPhone width
    /// the reader is not shown) — that is every copy, as Android below API 33 does with its snackbar.
    let copyToast: TransientToastState
    /// The iOS toast that announces a newly raised warning/error (`AlertToastAnnouncement`), drawn
    /// by `HomeView` alongside `copyToast` so neither replaces the other.
    let alertToast = TransientToastState(duration: AlertToastAnnouncement.duration)
    /// The toolbar status area's refresh status — "checking", then the result — for the refreshes the
    /// user started, fed from `manualRefreshStatus` (`HeldRefreshStatus`). iOS only — macOS keeps its
    /// spinning Refresh button.
    let refreshStatus = HeldRefreshStatus()
    #endif

    /// How an in-app copy confirmation is delivered — see `ArticleUrlCopyConfirmation`.
    @ObservationIgnored private let copyConfirmation: ArticleUrlCopyConfirmation

    /// Whether the article list's new-articles pill is actually on screen (debounced against
    /// `newArticleCount` — see `ArticleListView.updatePillShown`). Written only by `ArticleListView`;
    /// kept here so the copy toast, drawn by `HomeView` over every column, can keep clear of it.
    var newArticlesPillVisible = false

    /// Whether the new-articles pill is on screen at the bottom of the list (oldest-first order puts
    /// it there), where the copy toast would otherwise cover it.
    var newArticlesPillAtBottom: Bool { newArticlesPillVisible && !newestFirst }

    /// - Parameter copyConfirmation: how an in-app copy confirmation is delivered; `nil` for the
    ///   platform's own (iOS: `copyToast` plus a VoiceOver announcement; macOS: the announcement
    ///   only).
    init(
        viewModel: HomeViewModel,
        makeAddFeedController: @escaping () -> AddFeedController,
        copyConfirmation: ArticleUrlCopyConfirmation? = nil
    ) {
        self.viewModel = viewModel
        self.makeAddFeedController = makeAddFeedController
        #if os(iOS)
        let toast = TransientToastState()
        copyToast = toast
        let showToast: ((String) -> Void)? = { toast.show($0) }
        #else
        let showToast: ((String) -> Void)? = nil
        #endif
        self.copyConfirmation = copyConfirmation
            ?? ArticleUrlCopyConfirmation(announce: VoiceOverAnnouncement.post, showToast: showToast)
        sidebarRebuild = CoalescedAction { [weak self] in self?.rebuildSidebar() }
        // `HomeViewModel` restores the selection synchronously in its own init, so it is already
        // there: mirror it now rather than on the observers' first delivery, so the first frame
        // already shows the restored article — the iOS relaunch restoration checks the restored
        // column and reader position against it (`HomeRestoration`).
        syncSelectedArticleRow()
        syncReaderContent()
        // The filter is restored synchronously in that init too. Waiting for the first delivery would
        // start the list on `All` and then switch it to the restored filter, which `ArticleListTopReset`
        // takes for the user's switch and answers with a scroll to the top, over the restored selection.
        assignFilterSelection(viewModel.filterSelection.value)
        // The sidebar's selected row is restored with it; mirroring only the filter would leave the
        // two disagreeing (the highlight follows both) until the first delivery.
        assignSelectedRowInstance(viewModel.selectedRowInstance.value)
        assignSelectedRowGeneration(viewModel.selectedRowGeneration.value.int64Value)
        // The first delivery then finds the filter unchanged and would not set the header from it.
        updateFeedListSelectionTarget()
    }

    /// Selects a filter and mirrors the result into the observed state at once. The `for await`
    /// observers only deliver the new value a MainActor hop later, and a view that re-renders in
    /// between (a pane-focus change, say) would read the stale selection and flash it back.
    func selectFilter(_ filter: ArticleFilter, instance: FeedListRowSelection) {
        viewModel.selectFilter(filter: filter, instance: instance)
        assignFilterSelection(viewModel.filterSelection.value)
        assignSelectedRowInstance(viewModel.selectedRowInstance.value)
        assignSelectedRowGeneration(viewModel.selectedRowGeneration.value.int64Value)
        updateFeedListSelectionTarget()
    }

    /// A notification's "show feed" action (`HomeViewModel.showFeedDetail`, the one implementation both
    /// UIs call): selects the feed — under the id a merge moved it to since the notification was raised,
    /// once the re-key map has caught up from the database — then mirrors the selection like
    /// `selectFilter`.
    func showFeedDetail(feedId: String) async {
        try? await viewModel.showFeedDetail(feedId: feedId)
        assignFilterSelection(viewModel.filterSelection.value)
        assignSelectedRowInstance(viewModel.selectedRowInstance.value)
        assignSelectedRowGeneration(viewModel.selectedRowGeneration.value.int64Value)
        updateFeedListSelectionTarget()
    }

    /// Refreshes `feed`. Only its id is passed on: `HomeViewModel.refreshFeed` re-reads the row,
    /// so the refresh always starts from the feed's current row rather than the copy the sidebar
    /// and `feedsById` hold (see `structuralFeeds`).
    func refreshFeed(_ feed: Feeds) {
        viewModel.refreshFeed(feedId: feed.id)
    }

    /// The one handler every route that selects an article goes through: it selects, then brings
    /// `selectedArticleShownUnread` up to date at once. That value otherwise arrives from the shared
    /// flow a moment later, and a screen pushed in the same turn (the iOS reader) would first draw the
    /// previous article's state and then change it — see `HomeViewModel.isSelectedArticleShownUnread`.
    func selectArticle(_ article: ArticleListRow) {
        selecting { viewModel.selectArticle(row: article) }
    }

    func selectNextArticle() {
        selecting { viewModel.selectNext() }
    }

    func selectPreviousArticle() {
        selecting { viewModel.selectPrevious() }
    }

    /// Runs a selection and brings every selection-derived value up to date in the same turn.
    ///
    /// Not unit-tested here: it needs a live `HomeViewModel`, which `KeryxTests` has no seam for. What
    /// it syncs from is covered where it is decided — `HomeViewModelTest` and `ReaderContentTest`
    /// (`selectedArticleRow` / `readerContent` / `selectedArticleShownUnread`), and the pure rules
    /// that turn those into what the views show by `ReaderPageSourceTests` and `KotlinValuesEqualTests`.
    private func selecting(_ select: () -> Void) {
        select()
        syncSelectedArticleShownUnread()
        // The highlight, the toolbar and the reader follow the selection at once rather than a turn later.
        syncSelectedArticleRow()
        syncReaderContent()
    }

    /// The fully loaded article the reader holds (`ReaderContent.Full`), or nil — which, while a newly
    /// selected article's body is still loading, is still the previous article.
    var loadedArticle: Articles? { (readerContent as? ReaderContentFull)?.article }

    private func syncSelectedArticleShownUnread() {
        assignIfChanged(\.selectedArticleShownUnread, viewModel.isSelectedArticleShownUnread())
    }

    /// The one handler every "Copy URL" route for an article goes through — see `ArticleUrlCopy`.
    func copyArticleUrl(url: String?, articleId: String) {
        ArticleUrlCopy.perform(
            url: url,
            articleId: articleId,
            selectedId: selectedArticleId,
            copy: copyToPasteboard,
            pulse: { copyPulse += 1 },
            // The one in-app copy confirmation, run whenever the shared plan's `confirmInApp` says
            // so — `copyConfirmation` only decides how. iOS: the toast plus a VoiceOver
            // announcement, since the reader (which announces its own ✓) may not even be on screen.
            // macOS: the announcement only — the plan asks for it only when the reader's ✓ does not
            // flash, e.g. a context menu opened from the keyboard or VoiceOver on a row it did not
            // select, which would otherwise get no feedback at all.
            confirm: { copyConfirmation.confirm() }
        )
    }

    /// Starts a pull-to-refresh of the current selection's feeds and returns once its refresh — or
    /// a refresh already in flight — has finished, without waiting for the sync that follows (the
    /// sync button shows that), so a
    /// `.refreshable` indicator stays up as long as Compose's own `pullRefreshing` does
    /// (`ArticleListPane.kt`): while this filter is in `HomeViewModel.pullRefreshingFilters`, and
    /// for at least `PullRefreshHold.defaultMinimum`.
    ///
    /// Selecting another filter meanwhile ends the wait (`assignFilterSelection`): the list on screen
    /// is then that filter's, which this refresh is not for. A merge re-keying the selected tag or
    /// folder is no such switch: the pull is tracked under the new id from then on
    /// (`HomeRefreshController.remapPulls`), so the wait follows `filter` as it is at each delivery.
    func pullToRefresh() async {
        await articleListPull.run {
            await self.awaitPull(of: { self.viewModel.filterSelection.value.filter }) { self.viewModel.pullToRefresh() }
        }
    }

    /// The iOS sidebar's pull: every feed, whatever the article list shows. Held up like
    /// `pullToRefresh()`, under the `All` filter it is tracked as.
    func pullToRefreshAll() async {
        await awaitPull(of: { ArticleFilterAll() }) { viewModel.pullToRefreshAll() }
    }

    /// `filter` is read at each delivery from the ViewModel's own current value, not from the mirrored
    /// `self.filter`: that one is written by another task (`observeFilter`), and nothing orders its
    /// delivery against this loop's — a pull moved onto a re-keyed filter could be seen here before the
    /// mirror caught up, and the wait would end early.
    private func awaitPull(of filter: () -> ArticleFilter, start: () -> Void) async {
        await PullRefreshHold.run {
            start()
            for await pending in viewModel.pullRefreshingFilters {
                if !PullMembership.isPending(filter() as AnyObject, in: pending) { return }
            }
        }
    }

    /// Starts every field's observation loop concurrently. Call once from a `.task` on the view
    /// that owns this object; the task's cancellation (the view disappearing) cancels every loop
    /// below with it, since each `async let` is a structured child task of this function.
    ///
    /// Uses `async let` rather than `withTaskGroup` — a `group.addTask { @MainActor in ... }`
    /// closure per flow trips Swift 6's region-based isolation checker here ("pattern that the
    /// region based isolation checker does not understand how to check"), while `async let` on a
    /// call to one of this actor-isolated class's own `observe*` methods type-checks cleanly and
    /// preserves the same actor isolation for each child task.
    func startObserving() async {
        async let t1: () = observeFeeds()
        async let t1b: () = observeStructuralFeeds()
        async let t2: () = observeTags()
        async let t3: () = observeFolders()
        async let t3b: () = observeTagFolderLabels()
        async let t3c: () = observeIdRemap()
        async let t4: () = observeFeedTagMap()
        async let t4b: () = observeFeedFetchProblems()
        async let t5: () = observeUnreadByFeed()
        async let t6: () = observeUnreadByTag()
        async let t7: () = observeUnreadByFolder()
        async let t8: () = observeTotalUnread()
        async let t9: () = observeStarredUnreadCount()
        async let t10: () = observeFilter()
        async let t11: () = observeSelectedRowInstance()
        async let t11b: () = observeSelectedRowGeneration()
        async let t12: () = observeCollapsedFolderIds()
        async let t13: () = observeExpandedTagIds()
        async let t14: () = observeSearchQuery()
        async let t15: () = observeSearchBarVisible()
        async let t16: () = observeSearchActive()
        async let t17: () = observeSearching()
        async let t18: () = observeSearchResults()
        async let t19: () = observePendingSearchFocus()
        async let t20: () = observeListMode()
        async let t21: () = observeNewestFirst()
        async let t22: () = observeCanHideRead()
        async let t23: () = observeArticles()
        async let t24: () = observeNewArticleCount()
        async let t25: () = observeSelectedArticleRow()
        async let t25b: () = observeReaderContent()
        async let t25c: () = observeSelectionRevealRequests()
        async let t26: () = observeSelectedFeedName()
        async let t27: () = observeSelectedFeedFaviconUrl()
        async let t28: () = observeArticleContents()
        async let t28b: () = observeArticleContentsUnavailable()
        async let t29: () = observeCloudConnected()
        async let t30: () = observeActivity()
        async let t31: () = observeCanSyncNow()
        async let t32: () = observeSyncDisabledByAuth()
        async let t33: () = observeSelectedArticleShownUnread()
        async let t34: () = observeArticleListBody()
        async let t35: () = observeArticleListHasRows()
        async let t37: () = observeRefreshingFeedIds()
        async let t38: () = observeRefreshingFolderIds()
        async let t39: () = observeStarredModeEnabled()
        async let t40: () = observeSearchQueryKind()
        #if os(iOS)
        async let t36: () = observeManualRefreshStatus()
        #endif
        _ = await (
            t1, t1b, t2, t3, t3b, t3c, t4, t5, t6, t7, t8, t9, t10,
            t11, t12, t13, t14, t15, t16, t17, t18, t19, t20,
            t21, t22, t23, t24, t25, t25b, t25c, t26, t27, t28, t28b, t29, t30,
            t31, t32, t33, t34, t35, t37, t38, t39, t40, t4b
        )
        #if os(iOS)
        await t36
        #endif
    }

    private func observeFeeds() async {
        for await v in viewModel.feeds {
            feeds = v
            assignIfChanged(\.hasFeeds, !v.isEmpty)
        }
    }

    /// Everything derived from the feed list's structure. `HomeViewModel` already drops the
    /// emissions that change only fields no view reads (a refresh re-emits `feeds` once per fetched
    /// feed), so each one arriving here is worth rebuilding for.
    private func observeStructuralFeeds() async {
        for await v in viewModel.structuralFeeds {
            structuralFeeds = v
            assignIfChanged(\.subscribedFeedUrls, Set(v.map(\.url)))
            feedsById = Dictionary(uniqueKeysWithValues: v.map { ($0.id, $0) })
            let info = feedsById.mapValues { FeedRowInfo(title: $0.displayTitle(), faviconUrl: $0.favicon_url) }
            if info != feedRowInfo {
                feedRowInfo = info
                rebuildArticleRows()
                rebuildSearchRows()
            }
            sidebarRebuild?.markDirty()
        }
    }

    private func observeTags() async {
        for await v in viewModel.tags {
            if assignIfChanged(\.tags, v) { sidebarRebuild?.markDirty() }
        }
    }

    private func observeFolders() async {
        for await v in viewModel.folders {
            if assignIfChanged(\.folders, v) { sidebarRebuild?.markDirty() }
        }
    }

    private func observeTagFolderLabels() async {
        for await v in viewModel.tagFolderLabels {
            kotlinLabels = v
            if assignIfChanged(\.labels, TagFolderLabelSet(v)) {
                sidebarRebuild?.markDirty()
                updateFeedListSelectionTarget()
            }
        }
    }

    private func observeIdRemap() async {
        for await v in viewModel.idRemap { assignIfChanged(\.idRemap, SidebarIdRemap(v)) }
    }

    private func observeFeedTagMap() async {
        for await v in viewModel.feedTagMap {
            if assignIfChanged(\.feedTagMap, v) { sidebarRebuild?.markDirty() }
        }
    }

    private func observeFeedFetchProblems() async {
        for await v in viewModel.feedFetchProblems where v != feedFetchProblems {
            feedFetchProblems = v
            sidebarRebuild?.markDirty()
        }
    }

    private func observeUnreadByFeed() async {
        for await v in viewModel.unreadByFeed { assignIfChanged(\.unreadByFeed, v.mapValues(\.int64Value)) }
    }

    private func observeUnreadByTag() async {
        for await v in viewModel.unreadByTag { assignIfChanged(\.unreadByTag, v.mapValues(\.int64Value)) }
    }

    private func observeUnreadByFolder() async {
        for await v in viewModel.unreadByFolder { assignIfChanged(\.unreadByFolder, v.mapValues(\.int64Value)) }
    }

    private func observeTotalUnread() async {
        for await v in viewModel.totalUnread { assignIfChanged(\.totalUnread, v.int64Value) }
    }

    private func observeStarredUnreadCount() async {
        for await v in viewModel.starredUnreadCount { assignIfChanged(\.starredUnreadCount, v.int64Value) }
    }

    private func observeFilter() async {
        for await v in viewModel.filterSelection {
            if assignFilterSelection(v) { updateFeedListSelectionTarget() }
        }
    }

    // `assignIfChanged` needs `Equatable`, which a Kotlin sealed type's bridged protocol is not —
    // see `FeedListSelectionEquality`.
    /// Mirrors `HomeViewModel.filterSelection`. Only a new generation — the user's switch to another
    /// filter — ends the article list's pull; a re-keyed filter under the same generation keeps it.
    @discardableResult
    private func assignFilterSelection(_ v: FilterSelection) -> Bool {
        let change = filterTracker.apply(generation: v.generation, filterChanged: !articleFiltersEqual(filter, v.filter))
        guard change != .unchanged else { return false }
        filter = v.filter
        updateRowsMatchFilter()
        if change.abandonsPull { articleListPull.abandon() }
        return true
    }

    private func assignSelectedRowInstance(_ v: FeedListRowSelection) {
        if !feedListRowSelectionsEqual(selectedRowInstance, v) { selectedRowInstance = v }
    }

    private func observeSelectedRowInstance() async {
        for await v in viewModel.selectedRowInstance { assignSelectedRowInstance(v) }
    }

    private func assignSelectedRowGeneration(_ v: Int64) {
        assignIfChanged(\.selectedRowGeneration, v)
    }

    private func observeSelectedRowGeneration() async {
        for await v in viewModel.selectedRowGeneration { assignSelectedRowGeneration(v.int64Value) }
    }

    private func observeCollapsedFolderIds() async {
        for await v in viewModel.collapsedFolderIds {
            if assignIfChanged(\.collapsedFolderIds, v) { sidebarRebuild?.markDirty() }
        }
    }

    private func observeExpandedTagIds() async {
        for await v in viewModel.expandedTagIds {
            if assignIfChanged(\.expandedTagIds, v) { sidebarRebuild?.markDirty() }
        }
    }

    /// The search field's write path. Assigns `searchQuery` at once rather than waiting for the
    /// flow's emission to come back: a binding reading only the emitted value is re-rendered with the
    /// previous query when keystrokes outrun that round trip, and the field then drops characters.
    func setSearchQuery(_ query: String) {
        viewModel.setSearchQuery(query: query)
        assignSearchQuery(query)
    }

    private func observeSearchQuery() async {
        // Reads the flow's current value rather than the emitted one, which may already be stale by
        // the time it is delivered (a later keystroke landed in between) and would otherwise revert
        // the field to it.
        for await _ in viewModel.searchQuery {
            assignSearchQuery(viewModel.searchQuery.value)
        }
    }

    private func assignSearchQuery(_ query: String) {
        assignIfChanged(\.searchQuery, query)
    }

    /// The search field's presentation write path. Assigns at once, as `setSearchQuery` does: when
    /// the field is dismissed, `.searchable(isPresented:)` re-reads the binding before the flow's
    /// emission comes back, and a stale `true` makes it present the field again.
    func setSearchBarVisible(_ visible: Bool) {
        viewModel.setSearchBarVisible(visible: visible)
        assignIfChanged(\.searchBarVisible, visible)
    }

    private func observeSearchBarVisible() async {
        // The flow's current value, not the emitted one — see `observeSearchQuery`.
        for await _ in viewModel.searchBarVisible {
            assignIfChanged(\.searchBarVisible, viewModel.searchBarVisible.value.boolValue)
        }
    }

    private func observeSearchActive() async {
        for await v in viewModel.searchActive { assignIfChanged(\.searchActive, v.boolValue) }
    }

    private func observeSearchQueryKind() async {
        for await v in viewModel.searchQueryKind { assignIfChanged(\.searchQueryKind, v) }
    }

    private func observeSearching() async {
        for await v in viewModel.searching { assignIfChanged(\.searching, v.boolValue) }
    }

    private func observeSearchResults() async {
        for await v in viewModel.searchResultsWithFilter {
            searchResults = v.rows
            searchResultsFilter = v.filter
            rebuildSearchRows()
        }
    }

    private func observePendingSearchFocus() async {
        for await v in viewModel.pendingSearchFocus { assignIfChanged(\.pendingSearchFocus, v.boolValue) }
    }

    private func observeListMode() async {
        for await v in viewModel.mode { assignIfChanged(\.listMode, v) }
    }

    private func observeStarredModeEnabled() async {
        for await v in viewModel.starredModeEnabled { assignIfChanged(\.starredModeEnabled, v.boolValue) }
    }

    private func observeNewestFirst() async {
        for await v in viewModel.newestFirst { assignIfChanged(\.newestFirst, v.boolValue) }
    }

    private func observeCanHideRead() async {
        for await v in viewModel.canHideRead { assignIfChanged(\.canHideRead, v.boolValue) }
    }

    private func observeArticleListHasRows() async {
        for await v in viewModel.articleListHasRows { assignIfChanged(\.listHasRows, v.boolValue) }
    }

    private func observeArticleListBody() async {
        for await v in viewModel.articleListBody { assignIfChanged(\.listBody, v) }
    }

    private func observeArticles() async {
        for await v in viewModel.articlesWithFilter {
            articles = v.rows
            articlesFilter = v.filter
            rebuildArticleRows()
        }
    }

    private func updateFeedListSelectionTarget() {
        let target = FeedListModelKt.resolveFeedListSelectionTarget(filter: filter, feeds: structuralFeeds, folders: folders, tags: tags)
        if !kotlinValuesEqual(feedListSelectionTarget as AnyObject?, target as AnyObject?) { feedListSelectionTarget = target }
        // `articleListOrdinalName` resolves the selected filter's display name together with its ordinal
        // (`NameOrdinals.kt` decides it) from the same labels snapshot every other name is shown from.
        let resolved = FeedListModelKt.articleListOrdinalName(
            filter: filter, feeds: structuralFeeds, labels: kotlinLabels,
            allLabel: L("home_all_feeds"), starredLabel: L("home_starred")
        )
        assignIfChanged(\.articleListTitle, NameLabel(resolved).text)
    }

    /// Runs through `sidebarRebuild` only, once per MainActor turn in which any of its inputs changed.
    private func rebuildSidebar() {
        let model = SidebarModel(
            feeds: structuralFeeds,
            folders: folders,
            tags: tags,
            feedTagMap: feedTagMap,
            collapsedFolderIds: collapsedFolderIds,
            expandedTagIds: expandedTagIds,
            fetchProblems: feedFetchProblems,
            labels: labels
        )
        sidebar = model
        assignIfChanged(\.sortedFolders, model.sortedFolders)
        assignIfChanged(\.sortedTags, model.sortedTags)
        updateFeedListSelectionTarget()
    }

    private func updateRowsMatchFilter() {
        assignIfChanged(\.articleRowsMatchFilter, articleRowsFilter.map { articleFiltersEqual($0, filter) } ?? false)
        assignIfChanged(\.searchRowsMatchFilter, searchRowsFilter.map { articleFiltersEqual($0, filter) } ?? false)
    }

    private func rebuildArticleRows() {
        articleRowsBuild?.task.cancel()
        let generation = nextRowListGeneration()
        let (entries, feedInfo, previous, rowsFilter) = (articles, feedRowInfo, articleRows, articlesFilter)
        let zoneId = TimeZone.current.identifier
        let task = Task { [weak self] in
            let list = await ArticleRowList.buildInBackground(
                entries, feedInfo: feedInfo, reusing: previous, zoneId: zoneId, generation: generation
            )
            guard let self, !Task.isCancelled, articleRowsBuild?.generation == generation else { return }
            articleRowsBuild = nil
            if list.generation != articleRows.generation { articleRows = list }
            articleRowsFilter = rowsFilter
            updateRowsMatchFilter()
            assignIfChanged(\.articleRowsBuilding, false)
        }
        articleRowsBuild = (task, generation)
        assignIfChanged(\.articleRowsBuilding, true)
    }

    private func rebuildSearchRows() {
        searchRowsBuild?.task.cancel()
        let generation = nextRowListGeneration()
        let (entries, feedInfo, previous, rowsFilter) = (searchResults, feedRowInfo, searchRows, searchResultsFilter)
        let zoneId = TimeZone.current.identifier
        let task = Task { [weak self] in
            let list = await ArticleRowList.buildInBackground(
                entries, feedInfo: feedInfo, reusing: previous, zoneId: zoneId, generation: generation
            )
            guard let self, !Task.isCancelled, searchRowsBuild?.generation == generation else { return }
            searchRowsBuild = nil
            if list.generation != searchRows.generation { searchRows = list }
            searchRowsFilter = rowsFilter
            updateRowsMatchFilter()
            assignIfChanged(\.hasSearchResults, !list.rows.isEmpty)
        }
        searchRowsBuild = (task, generation)
    }

    private func nextRowListGeneration() -> Int {
        rowListGeneration += 1
        return rowListGeneration
    }

    private func observeNewArticleCount() async {
        for await v in viewModel.newArticleCount { assignIfChanged(\.newArticleCount, Int(v.int32Value)) }
    }

    /// Re-reads the value on each delivery, like `observeSelectedArticleShownUnread`: `selecting` has
    /// already synced it, and an older queued emission must not put the previous selection back.
    private func observeSelectedArticleRow() async {
        for await _ in viewModel.selectedArticleRow { syncSelectedArticleRow() }
    }

    private func observeSelectionRevealRequests() async {
        for await v in viewModel.selectionRevealRequests { assignIfChanged(\.selectionRevealRequests, Int(v.int32Value)) }
    }

    private func syncSelectedArticleRow() {
        let v = viewModel.selectedArticleRow.value
        assignIfChanged(\.selectedArticleRow, v)
        assignIfChanged(\.hasSelectedArticle, v != nil)
        assignIfChanged(\.selectedArticleId, v?.id)
        assignIfChanged(\.selectedArticleHasUsableUrl, ArticleListModelKt.hasUsableUrl(url: v?.url))
        assignIfChanged(\.selectedArticleCanOpenInBrowser, ArticleListModelKt.canOpenInBrowser(url: v?.url))
    }

    /// Re-reads the value on each delivery, for the same reason as `observeSelectedArticleRow`.
    private func observeReaderContent() async {
        for await _ in viewModel.readerContent { syncReaderContent() }
    }

    /// Assigned only when it changes by value: a star/read toggle publishes a new article instance
    /// (which the reader keys its revision on), an unchanged re-read does not.
    private func syncReaderContent() {
        let v = viewModel.readerContent.value
        if !kotlinValuesEqual(v as AnyObject, readerContent as AnyObject) { readerContent = v }
    }

    private func observeSelectedFeedName() async {
        for await v in viewModel.selectedFeedName { assignIfChanged(\.selectedFeedName, v) }
    }

    private func observeSelectedFeedFaviconUrl() async {
        for await v in viewModel.selectedFeedFaviconUrl { assignIfChanged(\.selectedFeedFaviconUrl, v) }
    }

    private func observeArticleContents() async {
        for await v in viewModel.articleContents { articleContents = v }
    }

    private func observeArticleContentsUnavailable() async {
        for await v in viewModel.articleContentsUnavailable { assignIfChanged(\.articleContentsUnavailable, v) }
    }

    private func observeCloudConnected() async {
        for await v in viewModel.cloudConnected { assignIfChanged(\.cloudConnected, v.boolValue) }
    }

    private func observeActivity() async {
        for await v in viewModel.activity { assignIfChanged(\.activity, v) }
    }

    #if os(iOS)
    /// The refreshes the user started, for the toolbar status (`HeldRefreshStatus`).
    private func observeManualRefreshStatus() async {
        for await status in viewModel.manualRefreshStatus {
            switch onEnum(of: status) {
            case .idle:
                refreshStatus.update(nil)
            case .checking:
                refreshStatus.update(.checking)
            case .finished(let finished):
                let outcome = finished.outcome
                refreshStatus.update(
                    RefreshStatus.result(newArticleCount: Int(outcome.newArticleCount), unreachable: outcome.unreachable)
                )
            }
        }
    }
    #endif

    private func observeRefreshingFeedIds() async {
        for await v in viewModel.refreshingFeedIds { assignIfChanged(\.refreshingFeedIds, v) }
    }

    private func observeRefreshingFolderIds() async {
        for await v in viewModel.refreshingFolderIds { assignIfChanged(\.refreshingFolderIds, v) }
    }

    /// Re-reads the value on each delivery instead of assigning the delivered one: a value emitted before a
    /// selection can still be queued on the main actor after `selecting` has synced the new one, and would
    /// otherwise put the previous article's state back for a moment.
    private func observeSelectedArticleShownUnread() async {
        for await _ in viewModel.selectedArticleShownUnread { syncSelectedArticleShownUnread() }
    }

    private func observeCanSyncNow() async {
        for await v in viewModel.canSyncNow { assignIfChanged(\.canSyncNow, v.boolValue) }
    }

    private func observeSyncDisabledByAuth() async {
        for await v in viewModel.syncDisabledByAuth { assignIfChanged(\.syncDisabledByAuth, v.boolValue) }
    }
}
