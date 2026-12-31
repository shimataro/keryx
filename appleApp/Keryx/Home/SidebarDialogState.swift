import KeryxShared
import Observation

/// The sidebar's own dialog/sheet state (add feed, create/delete folder or tag, unsubscribe
/// confirmation) — lifted out of `FeedListView` into a shared object so `HomeView`'s keyboard
/// handler (Return/Delete — see `HomeShortcuts.kt`'s `renameFeedListItem`/`deleteFeedListItem`) can
/// trigger the same dialogs the sidebar's own context menus open.
@MainActor
@Observable
final class SidebarDialogState {
    var isAddingFeed = false
    /// The URL the Add feed sheet starts with — one handed in from outside the app (a shared link, a
    /// `feed:` link; `AddFeedRequestPresenter`), or empty.
    private(set) var addFeedInitialUrl = ""
    /// Bumped whenever the sheet opens while closed, and whenever a URL is handed in: the sheet is keyed
    /// on it, so a link arriving while it is already open replaces its input instead of being ignored
    /// by the sheet's own state — the rule of Compose's `HomeScreen.openAddFeed`. Each presentation thus
    /// has a token of its own, which `closeAddFeed(openedAs:)` checks.
    private(set) var addFeedOpenToken = 0
    var isAddingFolder = false
    var isAddingTag = false
    /// The `feedListRowSelectionKey` of the one row whose name is being edited in place — a key
    /// rather than a folder/tag/feed, since the same feed can be rendered under its folder and under
    /// an expanded tag and only the row that was asked for turns into an editor (Compose's own
    /// `InlineEditTarget.Feed(feedId, tagId)`). Not a sheet, so `isPresenting` ignores it; it is
    /// `isEditingInline` that stands the bare Return/Delete accelerators down.
    var renamingRowKey: String?
    /// What has been typed into the open inline editor, or `nil` while it has not been typed into.
    /// Held here rather than by the editor field, because a merge re-keying the renamed tag or folder
    /// gives its row another key and the field is then built afresh: it carries on from this instead
    /// of from the row's own name. Dropped whenever the edit starts or ends (`startRename`,
    /// `endRename`), so an edit never begins from a previous edit's text.
    var renamingDraft: String?
    /// What the iOS rename sheet edits (`SidebarRenameSheet`): the entity the edited row resolved to
    /// the last time the lists and the re-key map could resolve it. Held rather than recomputed from
    /// `renamingRowKey`, because the lists can show a re-keyed tag or folder ahead of the map that
    /// joins its old id to the new one: while they disagree the row resolves to nothing, and the
    /// sheet — with what has been typed into it — must stay open on the previous target instead of
    /// closing. Only `endRename` (the user closing the sheet, or the row confirmed gone) ends the edit.
    var renamingTarget: SidebarRenameTarget?
    var deletingFolder: Folders?
    var deletingTag: Tags?
    var unsubscribingFeed: Feeds?
    /// The feed a feed-row's "Move to Folder ▸ New folder…" menu item was chosen for — the created
    /// folder is assigned to this feed on confirm (`FeedListDialogs.kt`'s own
    /// `creatingFolderForFeedId`).
    var creatingFolderForFeed: Feeds?
    /// The feed a feed-row's "Assign tags ▸ New tag…" menu item was chosen for — the created tag is
    /// attached to this feed on confirm (`FeedListDialogs.kt`'s own `creatingTagForFeedId`).
    var creatingTagForFeed: Feeds?
    /// Whether the notification center's list is open (`NotificationCenterRow`: a popover, or a sheet
    /// at a compact width).
    var isShowingNotifications = false
    /// The explanation a notification's "show info" action opened in an alert, if one is up.
    var notificationInfoMessage: String?
    /// The reset-cloud-data notification whose confirmation alert is up, if one is.
    var confirmingCloudReset: AppNotification?
    /// The tag whose color picker popover is open, if any (`FeedListView+SourceList`).
    var colorPickerTagId: String?

    /// Closes the tag color picker when its tag is no longer among `tagIds` — the tags the sidebar
    /// shows — because it was deleted or a sync merge re-keyed it. Its popover is gone with its row,
    /// and a picker left recorded as open would hold back every link for the Add feed sheet
    /// (`isPresentingOtherThanAddFeed`). A re-keyed tag's popover already reads as closed (it
    /// compares the new id), so clearing rather than following the re-key matches what is on screen.
    func closeColorPickerIfTagGone(tagIds: Set<String>) {
        guard let tagId = colorPickerTagId, !tagIds.contains(tagId) else { return }
        colorPickerTagId = nil
    }

    /// Opens the Add feed sheet — every route goes through here. A plain open (`initialUrl` empty: the
    /// menu, a button, ⌘N) of a sheet already open keeps what has been typed; one with a URL starts the
    /// sheet afresh with it.
    func openAddFeed(initialUrl: String = "") {
        if isAddingFeed && initialUrl.isEmpty { return }
        addFeedInitialUrl = initialUrl
        if !initialUrl.isEmpty || !isAddingFeed { addFeedOpenToken += 1 }
        isAddingFeed = true
    }

    /// Closes the Add feed sheet once the presentation opened with `token` has subscribed — only while
    /// that presentation is still the one on screen. A submit that finishes after the sheet was
    /// replaced (a link handed in, or a new open after it was cancelled) leaves the newer one open.
    func closeAddFeed(openedAs token: Int) {
        guard addFeedOpenToken == token else { return }
        isAddingFeed = false
    }

    /// Whether a sheet or alert other than Add feed is on screen, in front of which the Add feed sheet
    /// could not be presented (`AddFeedRequestPresenter` waits for it to close). On iOS this includes
    /// the rename sheet; on macOS the in-place editor is no sheet.
    var isPresentingOtherThanAddFeed: Bool {
        var presenting = isAddingFolder || isAddingTag
            || deletingFolder != nil || deletingTag != nil || unsubscribingFeed != nil
            || creatingFolderForFeed != nil || creatingTagForFeed != nil
            || isShowingNotifications || notificationInfoMessage != nil || confirmingCloudReset != nil
            || colorPickerTagId != nil
        #if os(iOS)
        presenting = presenting || renamingRowKey != nil
        #endif
        return presenting
    }

    /// Starts editing `instance`'s name in place. All and Starred have no name to edit, so they do
    /// nothing.
    func startRename(_ instance: FeedListRowSelection) {
        switch onEnum(of: instance) {
        case .all, .starred: return
        case .folder, .tag, .feedInFolderGroup, .feedInTag:
            renamingRowKey = feedListRowSelectionKey(instance)
            renamingDraft = nil
            renamingTarget = nil
        }
    }

    /// Ends the in-place edit, whether it was committed, cancelled or lost its row.
    func endRename() {
        renamingRowKey = nil
        renamingDraft = nil
        renamingTarget = nil
    }

    /// Brings `renamingTarget` up to date with `resolved` — what the current lists and re-key map
    /// resolve the edited row to — so a re-key that has resolved moves the edit onto the new id. A
    /// row that does not resolve (`nil`: the lists are ahead of the map) keeps the previous target,
    /// and with no edit open nothing is recorded.
    func updateRenamingTarget(_ resolved: SidebarRenameTarget?) {
        guard renamingRowKey != nil, let resolved else { return }
        renamingTarget = resolved
    }

    /// Whether the row keyed `key` is the one being edited — a key taken before a re-key and the one
    /// the row has now name the same row (`SidebarIdRemap`).
    func isRenaming(_ key: String, remap: SidebarIdRemap) -> Bool {
        guard let renamingRowKey else { return false }
        return remap.sameRow(renamingRowKey, key)
    }

    /// Whether a row's name is being edited in place — the field holds keyboard focus, so bare
    /// Return/Delete must reach it instead of the Feed menu's rename/delete. Tracked here rather than
    /// read off `focusedPane`: on macOS the editor is an AppKit field that takes focus itself, and the
    /// sidebar's `.feedList` binding may keep reading `.feedList` while it is typed in.
    var isEditingInline: Bool { renamingRowKey != nil }

    /// Whether any of the above sheets/alerts is currently on screen — gates the Feed menu's bare
    /// Return/Delete accelerators (`HomeCommands.bareKeysActive`) so, say, Backspace inside
    /// `NamePromptSheet`'s text field edits the field instead of also triggering the sidebar's own
    /// unsubscribe confirmation underneath it.
    var isPresenting: Bool {
        isAddingFeed || isAddingFolder || isAddingTag
            || deletingFolder != nil || deletingTag != nil || unsubscribingFeed != nil
            || creatingFolderForFeed != nil || creatingTagForFeed != nil
    }
}
