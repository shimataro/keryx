import KeryxShared
import SwiftUI

/// The sidebar pane: All / Starred, folders (collapsible, with unread badges), unfoldered feeds,
/// and tags (expandable, with color + attached feeds) — see `external-spec.md` §9's "3-pane width"
/// and `docs/app-architecture.md`. On macOS — unconditionally the 3-pane steady state — this pane
/// also carries the permanent search field; iOS puts that field on the article list instead (see
/// `ArticleListView`), so the sidebar there holds no search of its own.
///
/// M3 adds feed/folder/tag management here: add-feed sheet, folder/tag create+rename+delete
/// (`NamePromptSheet`, shared with duplicate-name validation via `NameValidation.kt`), context
/// menus, and drag-and-drop (feed reorder/move-to-folder/tag-attach, folder reorder).
struct FeedListView: View {
    let home: HomeObservable
    /// The notification center, whose entry point (`NotificationCenterRow`) is always pinned to the
    /// bottom of this sidebar, with its count only while it holds something.
    let notifications: NotificationCenterObservable
    @Bindable var dialogs: SidebarDialogState
    /// Opens the iOS Settings sheet from the toolbar's gear button (macOS reaches Settings from the
    /// app menu instead).
    let settingsNavigation: SettingsNavigation
    var focusedPane: FocusState<HomeFocusedPane?>.Binding
    /// Whether the split view is collapsed with this sidebar as its topmost column — see
    /// `CompactSidebarSelection`. Always false on macOS.
    let sidebarIsTopmost: Bool
    /// Pushes the article list when the split view is collapsed (iPhone); a no-op otherwise.
    let onOpenArticleList: () -> Void

    /// Whether the Folders / Tags section headers are expanded. Native-only view state (Compose has
    /// no equivalent), kept apart from the per-folder / per-tag disclosure state in `home`.
    @AppStorage("sidebar.foldersExpanded") var foldersExpanded = true
    @AppStorage("sidebar.tagsExpanded") var tagsExpanded = true

    #if os(macOS)
    /// Rows currently on screen, keyed by `feedListRowSelectionKey` — read by the scroll-to-
    /// selection effect below so an already-visible row (e.g. one just clicked) never jumps.
    /// Only ever read inside `.onChange` actions, never during `body`, so the insertions and
    /// removals scrolling makes do not re-evaluate this view (checked against an `NSHostingView`:
    /// writes to a `@State` that `body` does not read invalidate nothing).
    @State var appearedRowKeys: Set<String> = []

    // Drag-and-drop state: the item being dragged — mirrors Compose's own `draggedFeedIdState`
    // (`FeedListDragController.kt`). Where a drop lands, its insertion line or row highlight, and
    // spring-loaded folders are the outline's own, driven by `SidebarDropGuard`; see
    // `FeedListDropPresentation.swift` for the rules behind it. The iOS sidebar keeps its drag state
    // in its collection view instead.
    @State var draggingItem: FeedListDragPayload?
    #endif

    var selectedRowKey: String { feedListRowSelectionKey(home.selectedRowInstance) }

    /// The sidebar's structure (sort orders, groupings, drop index, row order), derived once per
    /// change by `HomeObservable` — see `SidebarModel`.
    var sidebar: SidebarModel { home.sidebar }
    var dropIndex: FeedListDropIndex { sidebar.dropIndex }

    var body: some View {
        rows
        // The notification center's entry point, pinned below the rows and always there, so it
        // stays in one place; its count is what says something has arrived.
        .safeAreaInset(edge: .bottom, spacing: 0) {
            VStack(spacing: 0) {
                Divider()
                NotificationCenterRow(
                    home: home,
                    notifications: notifications,
                    settingsNavigation: settingsNavigation,
                    focusedPane: focusedPane,
                    onShowFeed: onOpenArticleList,
                    dialogs: dialogs
                )
            }
            .background(.bar)
        }
        .toolbar { toolbarContent }
        #if os(iOS)
        .navigationTitle(L("app_name"))
        .navigationBarTitleDisplayMode(.inline)
        #endif
        #if os(macOS)
        // The system search field — macOS only: iOS puts it on the article list instead, the
        // column whose contents it narrows (see `ArticleListView`'s own `.searchable`). Its focus is
        // reported into `focusedPane` (for ⌘F, the `textInputFocused` guard and the ↓/↑ hand-off
        // into the results — see `HomeScreen.kt`'s own `focusSearch`/
        // `moveArticleSelectionFromSearchField`) only from macOS 15, where
        // `.searchFocused(_:equals:)` exists; earlier systems get the field without them.
        .searchable(text: searchQueryBinding, placement: .sidebar, prompt: L("home_search_placeholder"))
        .modifier(SearchFocusModifier(focusedPane: focusedPane))
        #endif
        .modifier(SidebarCreateSheets(home: home, dialogs: dialogs))
        // Ends an in-place rename whose row stopped being rendered — deleted, removed by a sync
        // merge, or a tag/folder collapsed over it — otherwise confirming would write to a row that
        // is no longer there. Mirrors Compose's own auto-cancel (`FeedListPane.kt:402-413`).
        // The row is matched through the re-key map (`SidebarIdRemap`): a merge moving the renamed tag or
        // folder onto another id gives its row another key, and that is the same row, not a vanished one.
        .onChange(of: sidebar.orderedRowKeys) { _, keys in endRenameIfRowGone(keys: keys) }
        .onChange(of: home.idRemap) { _, _ in endRenameIfRowGone(keys: sidebar.orderedRowKeys) }
        // Forgets a tag color picker whose tag is gone (deleted, or re-keyed by a merge), which
        // would otherwise hold back every link for the Add feed sheet. Judged from the tag list
        // itself, not the row's own disappearance, which scrolling would trigger too.
        .onChange(of: sidebar.sortedTags.map(\.id)) { _, ids in
            dialogs.closeColorPickerIfTagGone(tagIds: Set(ids))
        }
        .modifier(SidebarDeleteAlerts(home: home, dialogs: dialogs))
        #if os(iOS)
        .modifier(SidebarRenameSheet(home: home, dialogs: dialogs))
        #endif
        #if os(macOS)
        // The 3-pane macOS layout keeps this field permanently visible (mirrors Compose's own
        // `FeedListPane`, whose `onSelectionAdvance == null` branch is this same steady state —
        // there is no narrower layout here to ever hide it again), so this only needs setting once.
        .task { home.setSearchBarVisible(true) }
        .onChange(of: home.pendingSearchFocus) { _, pending in
            guard pending else { return }
            focusedPane.wrappedValue = .search
            home.viewModel.consumeSearchFocusRequest()
        }
        #endif
    }

    /// The rows themselves: the native source list on macOS (`FeedListView+SourceList.swift`), a
    /// UIKit collection view on iOS (`SidebarCollectionView`) — see "Sidebar" in
    /// `docs/app-architecture.md` for why the two differ.
    @ViewBuilder
    private var rows: some View {
        #if os(macOS)
        ScrollViewReader { proxy in
            listContent
                .listStyle(.sidebar)
                .focused(focusedPane, equals: .feedList)
                // Only when the selection actually moved off-screen (arrow-key navigation, a
                // restored selection) — mirrors the article list's own scroll-to-selection
                // effect (`ArticleListView.body`) and Compose's `FeedListPane.kt:370-373`.
                //
                // Keyed on the selection's generation, not on the row's key: a merge re-keying the
                // selected tag or folder changes the key without the user selecting anything, and must
                // not scroll a list they had moved away from the row. The key is read from the
                // ViewModel's own current value, which the generation's change follows.
                .onChange(of: home.selectedRowGeneration, initial: false) { _, _ in
                    let key = feedListRowSelectionKey(home.viewModel.selectedRowInstance.value)
                    guard !appearedRowKeys.contains(key) else { return }
                    proxy.scrollTo(key)
                }
                // Starting an in-place rename scrolls its row into view, like Compose's
                // `LaunchedEffect(inlineEdit)` (`FeedListPane.kt`).
                .onChange(of: dialogs.renamingRowKey) { _, key in
                    guard let key, !appearedRowKeys.contains(key) else { return }
                    proxy.scrollTo(key)
                }
        }
        #else
        SidebarCollectionView(home: home, state: collectionState, actions: collectionActions)
            // Under the navigation bar (and the side insets) as a UIKit list is, but not under the
            // notification-center footer: that footer is a SwiftUI safe-area inset (see `body`),
            // which UIKit never sees, so a list extending under it could not scroll its last row
            // clear of it.
            .ignoresSafeArea(edges: [.top, .horizontal])
            .focusable()
            .focusEffectDisabled()
            .focused(focusedPane, equals: .feedList)
        #endif
    }

    var orderedRows: [FeedListRowSelection] { sidebar.orderedRows }

    private func endRenameIfRowGone(keys: [String]) {
        guard let key = dialogs.renamingRowKey, !home.idRemap.contains(keys, row: key) else { return }
        // The lists can reach here ahead of the re-key map (a merge publishes it only after it
        // commits, and another write in between re-runs the tag/folder queries over the re-keyed
        // rows), so the row is not declared gone while the map might be stale: it is first caught up
        // from the committed database — the ViewModel's one shared implementation, as in Compose's
        // `FeedListPane` — and only an absence that survives that ends the edit. The absence is
        // judged on `keys`, the keys this catch-up was started for, which the map it read is newer
        // than; keys delivered during the catch-up can show a later re-key that map missed, so they
        // are not judged here — their own `onChange` (in `body`) runs its own catch-up and decides.
        // A catch-up that failed decides nothing: the edit stays open, and the next change of the
        // lists or of the map asks again.
        Task { @MainActor in
            let caughtUp = (try? await home.viewModel.catchUpIdRemapFromDb())?.boolValue ?? false
            guard caughtUp, dialogs.renamingRowKey == key else { return }
            let remap = SidebarIdRemap(home.viewModel.idRemap.value)
            let decision = remap.renameRowDecision(
                key: key, keysAtCatchUp: keys, currentKeys: sidebar.orderedRowKeys)
            if decision == .end { dialogs.endRename() }
        }
    }

    @ToolbarContentBuilder
    private var toolbarContent: some ToolbarContent {
        #if os(iOS)
        // The title names this column in the article list's back button and its long-press menu;
        // the bar's own centered title stays empty, as on macOS.
        ToolbarItem(placement: .principal) { Color.clear }
        // iOS has no app menu to hold "Settings…", so the sidebar carries it — the same role as
        // Android's own settings row at the bottom of its feed list (`external-spec.md` §9).
        ToolbarItem(placement: .topBarLeading) {
            Button {
                settingsNavigation.isSheetPresented = true
            } label: {
                Label(L("settings_title"), systemImage: "gearshape")
            }
        }
        // With no Refresh All button here, the status area is what shows the result of a refresh
        // the user started — the pull, ⌘R, a feed's Refresh.
        RefreshStatusToolbarItem(home: home)
        #endif
        #if os(macOS)
        // macOS 26 right-aligns the sidebar's items by itself; earlier versions pack them against
        // the sidebar toggle unless something pushes them over.
        FlexibleToolbarSpacer(legacyOnly: true)
        #endif
        ToolbarItem {
            Menu {
                Button(L("menu_file_add_feed")) { dialogs.openAddFeed() }
                    #if os(macOS)
                    // Displays the ⌘N that `HomeCommands` binds in the File menu; both open the sheet through
                    // `SidebarDialogState.openAddFeed`.
                    .keyboardShortcut("n", modifiers: .command)
                    #endif
                Button(L("menu_file_add_folder")) { dialogs.isAddingFolder = true }
                Button(L("menu_file_add_tag")) { dialogs.isAddingTag = true }
            } label: {
                Label(L("home_add"), systemImage: "plus")
            }
        }
        // Mirrors Compose's own `FeedListToolbarRow` (`FeedListChrome.kt`): Refresh All is
        // always present, Sync only while a cloud provider is connected, and both disable while
        // either operation (or the refresh-then-sync cycle covering the gap between them) is
        // already in flight — `activity.refreshIndicatorShown`/`.syncing` pick which one's own
        // spinner shows, never both for the same phase.
        #if os(macOS)
        // On iOS, pulling the sidebar down refreshes everything instead (`SidebarCollectionView`), as
        // Mail's list does — and the navigation bar has room for fewer buttons.
        ToolbarItem {
            ToolbarActivityButton(
                titleKey: "home_refresh",
                busyTitleKey: "home_refreshing",
                systemImage: "arrow.clockwise",
                busy: home.activity.refreshIndicatorShown,
                enabled: home.activity.idle,
                action: { home.viewModel.refreshAll() }
            )
        }
        #endif
        if home.cloudConnected {
            ToolbarItem {
                ToolbarActivityButton(
                    titleKey: "home_sync",
                    busyTitleKey: "home_syncing",
                    systemImage: "arrow.triangle.2.circlepath",
                    busy: home.activity.syncing,
                    // The predicate every "Sync now" route shares (ManualSync.canSyncNow); an
                    // expired sign-in, the one disabled state the user must act on, says so —
                    // the shared ManualSync.disabledByAuth decides that, not this view.
                    enabled: home.canSyncNow,
                    disabledHelpKey: home.syncDisabledByAuth ? "home_sync_auth_failed" : nil,
                    action: { home.viewModel.sync() }
                )
            }
        }
    }

    #if os(macOS)
    private var searchQueryBinding: Binding<String> {
        // `setSearchBarVisible` is set once in `body`'s own `.task` (the 3-pane layout keeps this
        // field permanently visible), not on every keystroke here.
        Binding(
            get: { home.searchQuery },
            set: { home.setSearchQuery($0) }
        )
    }
    #endif

    // MARK: - In-place rename

    #if os(macOS)
    /// The name editor for the row `instance`, or `nil` when that row isn't being renamed.
    private func renameEditor(
        for instance: FeedListRowSelection,
        initialName: String,
        placeholder: String = "",
        allowBlank: Bool = false,
        blockingError: @escaping (String) -> String? = { _ in nil },
        commit: @escaping (String) -> Void
    ) -> InlineRenameField? {
        // Checked for every row on every evaluation, so the common case — nothing being renamed —
        // skips deriving the row's key.
        guard dialogs.renamingRowKey != nil, dialogs.isRenaming(feedListRowSelectionKey(instance), remap: home.idRemap) else { return nil }
        return InlineRenameField(
            initialName: initialName,
            draft: dialogs.renamingDraft,
            onDraftChange: { dialogs.renamingDraft = $0 },
            placeholder: placeholder,
            allowBlank: allowBlank,
            blockingError: blockingError,
            onCommit: { name in
                dialogs.endRename()
                commit(name)
            },
            onCancel: { dialogs.endRename() },
            focusedPane: focusedPane
        )
    }

    /// The editor for renaming `folder` in place, while it is being renamed.
    func folderRenameEditor(_ folder: Folders) -> InlineRenameField? {
        renameEditor(
            for: FeedListRowSelectionFolder(folderId: folder.id),
            initialName: folder.name,
            blockingError: { NameValidationKt.isDuplicateFolderName(name: $0, folders: home.folders, excludeId: folder.id) ? L("home_folder_name_duplicate") : nil },
            commit: { home.viewModel.updateFolder(id: folder.id, name: $0) }
        )
    }

    /// The editor for renaming `tag` in place, while it is being renamed.
    func tagRenameEditor(_ tag: Tags) -> InlineRenameField? {
        renameEditor(
            for: FeedListRowSelectionTag(tagId: tag.id),
            initialName: tag.name,
            blockingError: { NameValidationKt.isDuplicateTagName(name: $0, tags: home.tags, excludeId: tag.id) ? L("home_tag_name_duplicate") : nil },
            // Only the name is written — the color has its own menu item and dot popover.
            commit: { home.viewModel.renameTag(id: tag.id, name: $0) }
        )
    }

    /// The editor for renaming the feed row `instance` in place, while it is being renamed.
    func feedRenameEditor(_ feed: Feeds, instance: FeedListRowSelection) -> InlineRenameField? {
        renameEditor(
            for: instance,
            initialName: feed.displayTitle(),
            // What clearing the name falls back to: the feed's own parsed title.
            placeholder: feed.title,
            // Blank clears `custom_title` (`FeedRepository.renameFeed`); there is no duplicate check.
            allowBlank: true,
            commit: { home.viewModel.renameFeed(id: feed.id, title: $0) }
        )
    }
    #endif

    // MARK: - Sidebar structure

    var sortedFolders: [Folders] { sidebar.sortedFolders }

    var unassignedFeeds: [Feeds] { sidebar.unassignedFeeds }

    func feedsIn(folder: Folders) -> [Feeds] { sidebar.feeds(inFolder: folder.id) }

    var sortedTags: [Tags] { sidebar.sortedTags }

    func feeds(taggedWith tag: Tags) -> [Feeds] { sidebar.feeds(taggedWith: tag.id) }

    /// `.echo` — the role of the SECONDARY tone of the Compose app's `RowSelectionTone`
    /// (`FeedListPane.kt`'s `toneFor`) — for every *other* rendered copy of the selected filter: a feed shown under both
    /// its folder group and an expanded tag. The selected row itself is the native list selection,
    /// which already dims while the sidebar lacks focus, as Compose's PRIMARY tone does.
    func highlight(for instance: FeedListRowSelection) -> SidebarRowHighlight {
        SidebarRowContent.highlight(for: instance, selectedRow: home.selectedRowInstance, filter: home.filter)
    }
}

/// Favicon with a letter-avatar fallback while loading or on failure — the SwiftUI equivalent of
/// the Compose app's Coil3 `AsyncImage` usage (`external-spec.md` §11: "The feed list and article
/// list show each feed's favicon"). Decoded images are shared through `FaviconCache`, so a row
/// scrolled back into view shows its favicon at once instead of reloading it.
struct FaviconView: View {
    let url: String?
    let letter: Character?
    /// Leaves the slot empty when there is no favicon URL, as Compose's article row does (the
    /// feed list keeps the letter avatar).
    var blankWithoutUrl = false

    /// The image this view loaded, tagged with the URL it was loaded for so a reused view never
    /// shows the previous URL's image.
    @State private var loaded: (url: String, image: PlatformImage)?

    var body: some View {
        if let url, let parsed = URL(string: url) {
            Group {
                if let image = currentImage(for: url) {
                    Image(platformImage: image).resizable().scaledToFit()
                } else {
                    fallback
                }
            }
            .task(id: url) {
                guard currentImage(for: url) == nil, let image = await FaviconCache.shared.image(for: parsed) else { return }
                loaded = (url, image)
            }
        } else if blankWithoutUrl {
            Color.clear
        } else {
            fallback
        }
    }

    private func currentImage(for url: String) -> PlatformImage? {
        if let loaded, loaded.url == url { return loaded.image }
        return FaviconCache.shared.cachedImage(for: url)
    }

    private var fallback: some View {
        Circle()
            .fill(Color.secondary.opacity(0.3))
            .overlay(
                Text(letter.map(String.init)?.uppercased() ?? "?")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            )
    }
}

extension View {
    /// Sizes a favicon to a `size`-point square with corners rounded at
    /// `FAVICON_CORNER_RADIUS_RATIO` (`:shared`) of it, so every favicon has the same roundness.
    func faviconFrame(_ size: CGFloat) -> some View {
        frame(width: size, height: size)
            .clipShape(RoundedRectangle(cornerRadius: size * CGFloat(FaviconStyleKt.FAVICON_CORNER_RADIUS_RATIO)))
    }
}

/// The two sidebar `ViewModifier`s below exist only to keep `FeedListView.body`'s own modifier
/// chain short — chaining all of M3's sheets/alerts directly onto `body` made a single expression
/// too complex for the type checker ("unable to type-check this expression in reasonable time").

private struct SidebarCreateSheets: ViewModifier {
    let home: HomeObservable
    @Bindable var dialogs: SidebarDialogState

    func body(content: Content) -> some View {
        content
            .sheet(isPresented: $dialogs.isAddingFolder) {
                NamePromptSheet(
                    titleKey: "home_add_folder",
                    placeholderKey: "home_new_folder_hint",
                    duplicateMessageKey: "home_folder_name_duplicate",
                    isDuplicate: { NameValidationKt.isDuplicateFolderName(name: $0, folders: home.folders, excludeId: nil) },
                    onConfirm: { name, _ in home.viewModel.createFolder(name: name, moveFeedId: nil) },
                    isPresented: $dialogs.isAddingFolder
                )
            }
            .sheet(isPresented: $dialogs.isAddingTag) {
                NamePromptSheet(
                    titleKey: "home_add_tag",
                    placeholderKey: "home_new_tag_hint",
                    duplicateMessageKey: "home_tag_name_duplicate",
                    // No color by default, matching Compose's own add-tag dialog
                    // (`FeedListDialogs.kt`'s `var color by remember { mutableStateOf<String?>(null) }`).
                    showColorPicker: true,
                    isDuplicate: { NameValidationKt.isDuplicateTagName(name: $0, tags: home.tags, excludeId: nil) },
                    onConfirm: { name, color in home.viewModel.createTag(name: name, color: color, attachToFeedId: nil) },
                    isPresented: $dialogs.isAddingTag
                )
            }
            // A feed row's "Move to Folder ▸ New folder…" / "Assign tags ▸ New tag…" — mirrors
            // Compose's own `creatingFolderForFeedId`/`creatingTagForFeedId` (`FeedListDialogs.kt`):
            // the created folder/tag is applied to that feed on confirm.
            .sheet(item: $dialogs.creatingFolderForFeed) { feed in
                NamePromptSheet(
                    titleKey: "home_new_folder",
                    placeholderKey: "home_new_folder_hint",
                    duplicateMessageKey: "home_folder_name_duplicate",
                    isDuplicate: { NameValidationKt.isDuplicateFolderName(name: $0, folders: home.folders, excludeId: nil) },
                    onConfirm: { name, _ in
                        home.viewModel.createFolder(name: name, moveFeedId: feed.id)
                    },
                    isPresented: Binding(get: { dialogs.creatingFolderForFeed != nil }, set: { if !$0 { dialogs.creatingFolderForFeed = nil } })
                )
            }
            .sheet(item: $dialogs.creatingTagForFeed) { feed in
                NamePromptSheet(
                    titleKey: "home_new_tag",
                    placeholderKey: "home_new_tag_hint",
                    duplicateMessageKey: "home_tag_name_duplicate",
                    showColorPicker: true,
                    isDuplicate: { NameValidationKt.isDuplicateTagName(name: $0, tags: home.tags, excludeId: nil) },
                    onConfirm: { name, color in
                        home.viewModel.createTag(name: name, color: color, attachToFeedId: feed.id)
                    },
                    isPresented: Binding(get: { dialogs.creatingTagForFeed != nil }, set: { if !$0 { dialogs.creatingTagForFeed = nil } })
                )
            }
    }
}

private struct SidebarDeleteAlerts: ViewModifier {
    let home: HomeObservable
    @Bindable var dialogs: SidebarDialogState

    func body(content: Content) -> some View {
        #if os(iOS)
        // A confirmation dialog (an action sheet on iPhone), not an alert: the HIG asks for one when
        // someone confirms an action they just chose, and it keeps the destructive choice apart from
        // Cancel.
        content
            .confirmationDialog(
                dialogs.deletingFolder.map { LF("home_delete_folder_confirm", home.labels.name(of: $0)) } ?? "",
                isPresented: isPresentedBinding($dialogs.deletingFolder),
                titleVisibility: .visible,
                presenting: dialogs.deletingFolder
            ) { folder in
                Button(L("common_delete"), role: .destructive) { home.viewModel.deleteFolder(id: folder.id) }
                Button(L("common_cancel"), role: .cancel) {}
            }
            .confirmationDialog(
                dialogs.deletingTag.map { LF("home_delete_tag_confirm", home.labels.name(of: $0)) } ?? "",
                isPresented: isPresentedBinding($dialogs.deletingTag),
                titleVisibility: .visible,
                presenting: dialogs.deletingTag
            ) { tag in
                Button(L("common_delete"), role: .destructive) { home.viewModel.deleteTag(id: tag.id) }
                Button(L("common_cancel"), role: .cancel) {}
            }
            .confirmationDialog(
                dialogs.unsubscribingFeed.map { LF("home_unsubscribe_title", $0.custom_title ?? $0.title) } ?? "",
                isPresented: isPresentedBinding($dialogs.unsubscribingFeed),
                titleVisibility: .visible,
                presenting: dialogs.unsubscribingFeed
            ) { feed in
                Button(L("home_unsubscribe_menu"), role: .destructive) { home.viewModel.unsubscribeFeed(id: feed.id) }
                Button(L("common_cancel"), role: .cancel) {}
            } message: { _ in
                Text(L("home_unsubscribe_body"))
            }
        #else
        content
            .alert(
                dialogs.deletingFolder.map { LF("home_delete_folder_confirm", home.labels.name(of: $0)) } ?? "",
                isPresented: isPresentedBinding($dialogs.deletingFolder),
                presenting: dialogs.deletingFolder
            ) { folder in
                Button(L("common_delete"), role: .destructive) { home.viewModel.deleteFolder(id: folder.id) }
                Button(L("common_cancel"), role: .cancel) {}
            }
            .alert(
                dialogs.deletingTag.map { LF("home_delete_tag_confirm", home.labels.name(of: $0)) } ?? "",
                isPresented: isPresentedBinding($dialogs.deletingTag),
                presenting: dialogs.deletingTag
            ) { tag in
                Button(L("common_delete"), role: .destructive) { home.viewModel.deleteTag(id: tag.id) }
                Button(L("common_cancel"), role: .cancel) {}
            }
            .alert(
                dialogs.unsubscribingFeed.map { LF("home_unsubscribe_title", $0.custom_title ?? $0.title) } ?? "",
                isPresented: isPresentedBinding($dialogs.unsubscribingFeed),
                presenting: dialogs.unsubscribingFeed
            ) { feed in
                Button(L("home_unsubscribe_menu"), role: .destructive) { home.viewModel.unsubscribeFeed(id: feed.id) }
                Button(L("common_cancel"), role: .cancel) {}
            } message: { _ in
                Text(L("home_unsubscribe_body"))
            }
        #endif
    }

    private func isPresentedBinding<T>(_ source: Binding<T?>) -> Binding<Bool> {
        Binding(get: { source.wrappedValue != nil }, set: { if !$0 { source.wrappedValue = nil } })
    }
}

#if os(iOS)
/// iOS renames a folder, tag or feed in the form sheet that creates one (`NamePromptSheet`), not in
/// the row itself — a row-sized keyboard editor with an Escape key does not suit touch. It is shown
/// for as long as `dialogs.renamingRowKey` is set: only the user closing it or a row confirmed gone
/// (the auto-cancel in `FeedListView.body`) ends the edit. While a re-key has reached the lists ahead
/// of its map the row resolves to nothing, and the sheet keeps editing the target it last resolved
/// (`SidebarDialogState.renamingTarget`) — with what has been typed into it — instead of closing.
private struct SidebarRenameSheet: ViewModifier {
    let home: HomeObservable
    @Bindable var dialogs: SidebarDialogState

    /// What the edited row resolves to in the current lists and re-key map, or `nil` while it cannot
    /// be resolved.
    private func resolvedTarget() -> SidebarRenameTarget? {
        guard let key = dialogs.renamingRowKey,
              let current = home.idRemap.match(in: home.sidebar.orderedRowKeys, for: key),
              let instance = home.sidebar.orderedRowsByKey[current] else { return nil }
        return SidebarRenameTarget.resolve(
            SidebarItemID(instance), folders: home.folders, tags: home.tags, feedsById: home.feedsById
        )
    }

    private func updateTarget() { dialogs.updateRenamingTarget(resolvedTarget()) }

    func body(content: Content) -> some View {
        content
            .onChange(of: dialogs.renamingRowKey, initial: true) { _, _ in updateTarget() }
            .onChange(of: home.sidebar.orderedRowKeys) { _, _ in updateTarget() }
            .onChange(of: home.idRemap) { _, _ in updateTarget() }
            .sheet(isPresented: Binding(
                get: { dialogs.renamingRowKey != nil },
                set: { if !$0 { dialogs.endRename() } }
            )) {
                // Before the first `updateTarget` has run for a new edit, the row is resolved here
                // (a read only), so the sheet never opens empty.
                if let target = dialogs.renamingTarget ?? resolvedTarget() {
                    NamePromptSheet(
                        titleKey: "home_rename_feed",
                        placeholderKey: placeholderKey(for: target),
                        placeholderText: target.placeholder,
                        duplicateMessageKey: target.duplicateMessageKey ?? "",
                        confirmTitleKey: "common_save",
                        allowBlank: target.allowBlank,
                        initialName: target.initialName,
                        isDuplicate: { isDuplicate($0, for: target) },
                        // Committed under the id the target last resolved to: a stale one is resolved
                        // by the write statement itself (`docs/db-schema.md`, "tags / feed_tags").
                        onConfirm: { name, _ in commit(name, for: target) },
                        isPresented: Binding(get: { dialogs.renamingRowKey != nil }, set: { if !$0 { dialogs.endRename() } })
                    )
                }
            }
    }

    /// The hint shown in an empty folder or tag field; a feed shows its own title instead.
    private func placeholderKey(for target: SidebarRenameTarget) -> String {
        switch target.kind {
        case .folder: return "home_new_folder_hint"
        case .tag: return "home_new_tag_hint"
        case .feed: return "home_rename_feed"
        }
    }

    private func isDuplicate(_ name: String, for target: SidebarRenameTarget) -> Bool {
        switch target.kind {
        case .folder(let id): return NameValidationKt.isDuplicateFolderName(name: name, folders: home.folders, excludeId: id)
        case .tag(let id): return NameValidationKt.isDuplicateTagName(name: name, tags: home.tags, excludeId: id)
        case .feed: return false
        }
    }

    private func commit(_ name: String, for target: SidebarRenameTarget) {
        switch target.kind {
        case .folder(let id):
            home.viewModel.updateFolder(id: id, name: name)
        case .tag(let id):
            // Only the name is written — the color has its own menu palette.
            home.viewModel.renameTag(id: id, name: name)
        case .feed(let id):
            home.viewModel.renameFeed(id: id, title: name)
        }
    }
}
#endif

/// A sidebar toolbar action (Refresh All / Sync) that shows progress while its operation runs.
///
/// On macOS a spinner replaces the icon inside the button's `Label`: `NSToolbar` hosts the view
/// as-is, and the title stays fixed so VoiceOver and the collapsed-sidebar overflow menu still name
/// the action. iOS's navigation bar renders a button's label as a static image — a `ProgressView`
/// icon falls back to the title text, and a `.symbolEffect` never animates — so there the spinner
/// takes the button's place, carrying the in-progress title for VoiceOver. Either way nothing
/// tappable is offered while busy.
private struct ToolbarActivityButton: View {
    let titleKey: String
    let busyTitleKey: String
    let systemImage: String
    let busy: Bool
    let enabled: Bool
    /// Replaces the hover help while the button is disabled (and not busy), to say why.
    var disabledHelpKey: String?
    let action: () -> Void

    private var helpKey: String {
        if busy { return busyTitleKey }
        if !enabled, let disabledHelpKey { return disabledHelpKey }
        return titleKey
    }

    var body: some View {
        #if os(iOS)
        // The spinner is a custom view, which the bar lays out narrower than an icon button; the
        // fixed width (measured against the button on iOS 26) keeps the item and its glass group
        // the same size as the button it replaces, so the bar doesn't shift each time an
        // operation starts or ends.
        if busy {
            ProgressView()
                .frame(width: 40)
                .accessibilityLabel(L(busyTitleKey))
        } else {
            Button(action: action) {
                Label(L(titleKey), systemImage: systemImage)
            }
            .disabled(!enabled)
        }
        #else
        Button(action: action) {
            // A `Label` rather than a bare icon so the toolbar's overflow menu (shown when the
            // sidebar is collapsed) gets a title; the toolbar itself still renders icon-only.
            Label {
                Text(L(titleKey))
            } icon: {
                if busy {
                    ProgressView().controlSize(.small)
                } else {
                    Image(systemName: systemImage)
                }
            }
        }
        .disabled(!enabled)
        .help(L(helpKey))
        #endif
    }
}
