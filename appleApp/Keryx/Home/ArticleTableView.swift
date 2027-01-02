#if os(macOS)
import AppKit
import KeryxShared
import SwiftUI

/// The new-articles pill's jump to the fresh end of the list — the top when newest first, the bottom
/// otherwise — carried out by `ArticleTableView` once per `generation`.
struct ArticleTableScrollRequest: Equatable {
    var generation = 0
    var newestFirst = true
}

/// The macOS article list: an `NSTableView` with one fixed row height, rather than SwiftUI's `List`.
///
/// `List` sizes its rows automatically, and applying a change measures every row inserted above the
/// top visible one (`_doAutomaticRowHeightsForInsertedAndVisibleRows`) to keep that row in place.
/// Turning "unread only" off inserts thousands of read articles at once, which blocked the main
/// thread for minutes — see "Article list (macOS)" in `docs/app-architecture.md`. Every article row
/// has the same height (its title always reserves two lines), so the table measures one row once,
/// reloads on a change, and keeps the top visible row in place from its index alone
/// (`ArticleTableLayout`).
///
/// The rows are the same `ArticleRowView`s the iOS list shows, hosted one per visible cell. Clicks and
/// context menus stay the row's own, and the selection `HomeViewModel`'s: the table is only told
/// which row it is (`ArticleTableSelection`) and draws the highlight, as it does the swipe buttons,
/// so the two always match. The table takes the first responder for
/// the pane focus, as the `List`'s own table did, but passes every key on, so `HomeView`'s key
/// handling remains SwiftUI's (`ArticleNSTableView`).
struct ArticleTableView: NSViewRepresentable {
    let rows: ArticleRowList
    let selectedId: String?
    /// `HomeObservable.selectionRevealRequests`: a change scrolls the selection into view. The
    /// selection's id changing on its own (a selection found tombstoned) does not.
    let revealRequest: Int
    /// Bumped on every filter switch: the list goes back to the top, including for the new filter's
    /// rows once they arrive.
    let resetGeneration: Int
    let scrollRequest: ArticleTableScrollRequest
    /// Passed into each cell explicitly — a hosted cell does not inherit SwiftUI's environment.
    let contextMenuSelectionTracker: ContextMenuSelectionTracker
    let makeRow: (ArticleRowModel) -> ArticleRowView
    /// A click on the table outside any row.
    let onBackgroundClick: () -> Void
    /// The ids of the rows on screen, in display order, whenever they change (debounced).
    let onVisibleIdsChanged: ([String]) -> Void
    /// Runs the action a row's trackpad swipe revealed (`HomeViewModel.performSwipeAction`).
    let onSwipeAction: (ArticleRowModel, ArticleSwipeAction) -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(resetGeneration: resetGeneration, scrollGeneration: scrollRequest.generation, revealRequest: revealRequest)
    }

    func makeNSView(context: Context) -> NSScrollView {
        let table = ArticleNSTableView()
        let column = NSTableColumn(identifier: ArticleCellView.identifier)
        column.resizingMask = .autoresizingMask
        table.addTableColumn(column)
        table.headerView = nil
        table.style = .inset
        table.usesAutomaticRowHeights = false
        table.intercellSpacing = .zero
        table.gridStyleMask = []
        table.selectionHighlightStyle = .regular
        table.focusRingType = .none
        table.backgroundColor = .clear
        table.columnAutoresizingStyle = .uniformColumnAutoresizingStyle
        table.dataSource = context.coordinator
        table.delegate = context.coordinator

        let scrollView = NSScrollView()
        scrollView.documentView = table
        scrollView.hasVerticalScroller = true
        scrollView.autohidesScrollers = true
        scrollView.drawsBackground = false
        // The view extends under the toolbar (`ignoresSafeArea` at the call site); AppKit insets the
        // content by the toolbar's height, so rows scroll under it as they did in the `List`.
        scrollView.automaticallyAdjustsContentInsets = true
        context.coordinator.attach(scrollView: scrollView, table: table)
        return scrollView
    }

    func updateNSView(_ scrollView: NSScrollView, context: Context) {
        context.coordinator.update(with: self)
    }

    static func dismantleNSView(_ scrollView: NSScrollView, coordinator: Coordinator) {
        coordinator.detach()
    }

    @MainActor
    final class Coordinator: NSObject, NSTableViewDataSource, NSTableViewDelegate {
        private var parent: ArticleTableView?
        private weak var scrollView: NSScrollView?
        private weak var table: ArticleNSTableView?

        private var rows = ArticleRowList.empty
        private var rowHeightMeasured = false
        private var lastResetGeneration: Int
        private var lastScrollGeneration: Int
        private var revealTracker: ArticleTableRevealTracker
        /// Set by a filter switch until the new rows arrive (or the user scrolls): they are shown
        /// from the top instead of anchored to whatever row the previous filter had on screen.
        private var resetPending = false
        private var reportTask: Task<Void, Never>?
        private var lastReportedIds: [String]?

        init(resetGeneration: Int, scrollGeneration: Int, revealRequest: Int) {
            lastResetGeneration = resetGeneration
            lastScrollGeneration = scrollGeneration
            revealTracker = ArticleTableRevealTracker(revealRequest: revealRequest)
        }

        func attach(scrollView: NSScrollView, table: ArticleNSTableView) {
            self.scrollView = scrollView
            self.table = table
            table.onBackgroundClick = { [weak self] in self?.parent?.onBackgroundClick() }
            let clipView = scrollView.contentView
            clipView.postsBoundsChangedNotifications = true
            NotificationCenter.default.addObserver(
                self, selector: #selector(boundsDidChange), name: NSView.boundsDidChangeNotification, object: clipView
            )
            NotificationCenter.default.addObserver(
                self, selector: #selector(willStartLiveScroll), name: NSScrollView.willStartLiveScrollNotification, object: scrollView
            )
        }

        func detach() {
            NotificationCenter.default.removeObserver(self)
            reportTask?.cancel()
        }

        @objc private func boundsDidChange(_ notification: Notification) {
            scheduleReport()
        }

        @objc private func willStartLiveScroll(_ notification: Notification) {
            resetPending = false
        }

        // MARK: - Updates

        func update(with newParent: ArticleTableView) {
            parent = newParent
            guard let table else { return }
            if newParent.resetGeneration != lastResetGeneration {
                lastResetGeneration = newParent.resetGeneration
                resetPending = true
                scroll(toContentOffset: 0)
            }
            if !rowHeightMeasured {
                table.rowHeight = measureRowHeight()
                rowHeightMeasured = true
            }

            let old = rows
            rows = newParent.rows
            // The same generation is the same rows in the same order (`ArticleRowList.generation`),
            // so only a new one needs its ids compared.
            if old.generation != rows.generation,
               old.rows.count != rows.rows.count || !old.rows.elementsEqual(rows.rows, by: { $0.id == $1.id }) {
                applyStructureChange(from: old)
            } else {
                refreshVisibleCells()
            }

            ArticleTableSelection.show(newParent.selectedId, in: table, indexById: rows.indexById)

            switch revealTracker.update(selectedId: newParent.selectedId, revealRequest: newParent.revealRequest) {
            case .none:
                break
            case .now:
                revealSelection()
            case .afterLayout:
                // The first update runs before the table has a size, so the selection is brought into
                // view once it has been laid out.
                Task { [weak self] in
                    await Task.yield()
                    self?.revealSelection()
                }
            }
            if newParent.scrollRequest.generation != lastScrollGeneration {
                lastScrollGeneration = newParent.scrollRequest.generation
                scrollToFreshEnd(newestFirst: newParent.scrollRequest.newestFirst)
            }
            scheduleReport()
        }

        /// Reloads for a new set or order of rows, keeping the top visible row where it was on
        /// screen — or going to the top after a filter switch.
        private func applyStructureChange(from old: ArticleRowList) {
            guard let table, let scrollView else { return }
            let anchor = currentAnchor(in: old)
            ArticleTableReload.reload(table, in: scrollView) {
                ArticleTableLayout.scrollOffset(
                    oldIds: old.rows.map(\.id),
                    newIndexById: rows.indexById,
                    newCount: rows.rows.count,
                    anchor: anchor,
                    rowHeight: table.rowHeight,
                    viewportHeight: viewportHeight,
                    topInset: topInset,
                    resetToTop: resetPending
                )
            }
            resetPending = false
        }

        /// Re-renders only the rows on screen whose content changed (a read or star toggle, the
        /// selection moving) — nothing off screen has a cell to update.
        private func refreshVisibleCells() {
            guard let table, let parent else { return }
            let visible = table.rows(in: table.visibleRect)
            for index in visible.location..<(visible.location + visible.length) where index < rows.rows.count {
                guard let cell = table.view(atColumn: 0, row: index, makeIfNecessary: false) as? ArticleCellView else { continue }
                cell.show(parent.makeRow(rows.rows[index]), tracker: parent.contextMenuSelectionTracker)
            }
        }

        private func scrollToFreshEnd(newestFirst: Bool) {
            guard let table else { return }
            let end = max(0, topInset + CGFloat(rows.rows.count) * table.rowHeight - viewportHeight)
            scroll(toContentOffset: newestFirst ? 0 : end)
        }

        /// Scrolls the selected row fully into view, as little as possible — a row already on
        /// screen (e.g. one just clicked) does not move.
        private func revealSelection() {
            guard let table, let id = parent?.selectedId, let index = rows.indexById[id] else { return }
            let rowRect = table.rect(ofRow: index)
            guard !contentVisibleRect.contains(rowRect) else { return }
            table.scrollRowToVisible(index)
        }

        /// Sizes one row once: every row has this height, since the title always reserves two lines
        /// and the feed/timestamp line one.
        ///
        /// Measured on a sample row rather than a real one: a line of Japanese text or an emoji can
        /// be taller than a Latin one, so a row measured on Latin text could be too short for a
        /// Japanese title's two lines. The sample fills both title lines (and the feed line) with
        /// that mix, at the narrowest width the pane allows so they do wrap.
        private func measureRowHeight() -> CGFloat {
            guard let parent else { return 0 }
            let tallText = String(repeating: "Keryx 漢字かなカナ 😀 ", count: 12)
            let sample = ArticleRowModel(
                row: ArticleListRow(
                    id: "", feed_id: "", title: tallText, url: "", published_at: KotlinLong(value: 0),
                    created_at: 0, is_read: 0, is_starred: 1
                ),
                markedTitle: nil,
                feedTitle: tallText,
                faviconUrl: nil,
                zone: Kotlinx_datetimeTimeZone.Companion.shared.currentSystemDefault()
            )
            let host = NSHostingView(rootView: ArticleCellContent(row: parent.makeRow(sample), tracker: parent.contextMenuSelectionTracker))
            // Width pinned, height left to the content: an unbounded height proposal would let the
            // row's flexible star slot grow without limit.
            host.widthAnchor.constraint(equalToConstant: CGFloat(ConstantsKt.ARTICLE_LIST_PANE_MIN_WIDTH)).isActive = true
            return ceil(host.fittingSize.height)
        }

        // MARK: - Scroll geometry

        /// The part of the clip view not under the toolbar, in table coordinates.
        private var contentVisibleRect: CGRect {
            guard let scrollView else { return .zero }
            var rect = scrollView.contentView.bounds
            let insets = scrollView.contentInsets
            rect.origin.y += insets.top
            rect.size.height -= insets.top + insets.bottom
            return rect
        }

        private var viewportHeight: CGFloat { contentVisibleRect.height }

        /// The margin the table's style puts above the first row; `0` without rows.
        private var topInset: CGFloat { table?.rect(ofRow: 0).minY ?? 0 }

        /// The top visible row and how far past its top edge the list is scrolled — negative while
        /// the margin above the first row is showing.
        private func currentAnchor(in list: ArticleRowList) -> ScrollAnchor? {
            guard let table, !list.rows.isEmpty, table.rowHeight > 0 else { return nil }
            let top = max(0, contentVisibleRect.minY) - topInset
            let index = min(Int(max(0, top) / table.rowHeight), list.rows.count - 1)
            return ScrollAnchor(id: list.rows[index].id, offset: top - CGFloat(index) * table.rowHeight)
        }

        /// Scrolls so that `offset` (measured from the table's top edge) sits right under the
        /// toolbar.
        private func scroll(toContentOffset offset: CGFloat) {
            guard let scrollView else { return }
            ArticleTableReload.scroll(scrollView, toContentOffset: offset)
        }

        // MARK: - Visible rows

        /// Coalesces a scroll's worth of changes into one report, like the `List`'s own
        /// `onAppear`/`onDisappear` debounce on iOS.
        private func scheduleReport() {
            reportTask?.cancel()
            reportTask = Task { [weak self] in
                try? await Task.sleep(for: .milliseconds(50))
                guard !Task.isCancelled else { return }
                self?.reportVisibleIds()
            }
        }

        private func reportVisibleIds() {
            guard let table else { return }
            let visible = table.rows(in: contentVisibleRect)
            let ids = (visible.location..<(visible.location + visible.length))
                .filter { $0 < rows.rows.count }
                .map { rows.rows[$0].id }
            guard ids != lastReportedIds else { return }
            lastReportedIds = ids
            parent?.onVisibleIdsChanged(ids)
        }

        // MARK: - NSTableViewDataSource / NSTableViewDelegate

        func numberOfRows(in tableView: NSTableView) -> Int {
            rows.rows.count
        }

        func tableView(_ tableView: NSTableView, viewFor tableColumn: NSTableColumn?, row: Int) -> NSView? {
            guard let parent, let table, row < rows.rows.count else { return nil }
            let cell = tableView.makeView(withIdentifier: ArticleCellView.identifier, owner: self) as? ArticleCellView
                ?? ArticleCellView()
            cell.horizontalPadding = table.standardCellInset(ofRow: row)
            cell.show(parent.makeRow(rows.rows[row]), tracker: parent.contextMenuSelectionTracker)
            return cell
        }

        /// The table only displays the selection (`ArticleTableSelection`, which this does not affect):
        /// nothing else, an accessibility client included, may move its highlight off the open article.
        func tableView(_ tableView: NSTableView, shouldSelectRow row: Int) -> Bool {
            false
        }

        /// A trackpad swipe on a row reveals one action per edge, as Mail's message list does:
        /// read/unread from the leading edge, star from the trailing one — the same edges and actions
        /// as iOS and Android (`ArticleSwipeActionStyle`). AppKit draws the buttons, slides the row
        /// and runs a full swipe; the row is not selected, so a star never marks the article read.
        func tableView(_ tableView: NSTableView, rowActionsForRow row: Int, edge: NSTableView.RowActionEdge) -> [NSTableViewRowAction] {
            guard row < rows.rows.count else { return [] }
            let article = rows.rows[row]
            let action = edge == .leading ? ArticleSwipeActionStyle.leading(article) : ArticleSwipeActionStyle.trailing(article)
            // Icon only: AppKit widens the button to fit its title, and the context menu's labels
            // ("Mark as read", "既読にする") made it wider than other apps' swipe buttons. With an
            // empty title the button is the icon's own width, and VoiceOver reads the image's
            // accessibility description instead.
            let rowAction = NSTableViewRowAction(style: .regular, title: "") {
                [weak self] _, _ in
                self?.parent?.onSwipeAction(article, action)
                tableView.rowActionsVisible = false
            }
            rowAction.backgroundColor = ArticleSwipeActionStyle.nsColor(action)
            rowAction.image = NSImage(
                systemSymbolName: ArticleSwipeActionStyle.systemImage(action),
                accessibilityDescription: ArticleSwipeActionStyle.title(action)
            )
            return [rowAction]
        }
    }
}

/// The table itself. Like the `NSTableView` inside SwiftUI's own `List`, it is what takes the first
/// responder when the article list has the pane focus, but it handles no key itself: every key goes
/// on up the responder chain to the hosting view, whose SwiftUI key handling (`HomeView`'s
/// `onKeyPress`) runs as for any other pane — the table's own arrow-key selection and type-select
/// never see them. A click outside any row, which no hosted row sees, is reported so the pane can
/// still take focus.
///
/// While a row's swipe actions are showing, a click on any row only closes them, as in Mail: the
/// hosted rows' own buttons would otherwise take the click, open that row and leave the actions
/// out. The action buttons themselves, and the menu a right-click or Control-click opens, are left
/// alone.
final class ArticleNSTableView: NSTableView {
    var onBackgroundClick: (() -> Void)?

    /// The full width of the row. The inset style puts a cell inside the highlight it draws, which
    /// would leave the highlight's two ends outside the hosted row, where a click does nothing. The
    /// row's content keeps the style's own margin instead (`standardCellInset`).
    override func frameOfCell(atColumn column: Int, row: Int) -> NSRect {
        var frame = super.frameOfCell(atColumn: column, row: row)
        let rowRect = rect(ofRow: row)
        frame.origin.x = rowRect.minX
        frame.size.width = rowRect.width
        return frame
    }

    /// How far from the row's edge the table's style puts a cell.
    func standardCellInset(ofRow row: Int) -> CGFloat {
        super.frameOfCell(atColumn: 0, row: row).minX - rect(ofRow: row).minX
    }

    /// Sends a left click on a hosted row to the table itself while row actions are showing, so the
    /// row's own button never sees it; `mouseDown` then closes the actions and consumes the click.
    /// The two overrides are one behavior: change them together.
    override func hitTest(_ point: NSPoint) -> NSView? {
        let hit = super.hitTest(point)
        // A Control-click arrives as a left mouse-down too, but opens the row's menu like a right-click.
        guard rowActionsVisible, let event = NSApp.currentEvent, event.type == .leftMouseDown,
              !event.modifierFlags.contains(.control),
              let hit, Self.isInsideHostedRow(hit) else { return hit }
        return self
    }

    override func mouseDown(with event: NSEvent) {
        // A click `hitTest` redirected from a row, or one on the table's background: either way, open
        // row actions only close.
        if rowActionsVisible {
            rowActionsVisible = false
            return
        }
        onBackgroundClick?()
    }

    private static func isInsideHostedRow(_ view: NSView) -> Bool {
        var current: NSView? = view
        while let candidate = current {
            if candidate is ArticleRowHostingView { return true }
            current = candidate.superview
        }
        return false
    }

    override func keyDown(with event: NSEvent) {
        nextResponder?.keyDown(with: event)
    }

    override func keyUp(with event: NSEvent) {
        nextResponder?.keyUp(with: event)
    }
}

/// One reusable cell, hosting the row's SwiftUI view.
private final class ArticleCellView: NSTableCellView {
    static let identifier = NSUserInterfaceItemIdentifier("ArticleCell")

    private var host: ArticleRowHostingView?
    private var row: ArticleRowView?
    private var shown: ArticleRowView?
    private var tracker: ContextMenuSelectionTracker?

    /// The margin on either side of the row's content (`ArticleNSTableView.standardCellInset`).
    var horizontalPadding: CGFloat = 0

    /// Set by the table together with the highlight it draws behind the cell — `.emphasized` for the
    /// strong one — so the text's color always goes with it.
    override var backgroundStyle: NSView.BackgroundStyle {
        didSet { render() }
    }

    init() {
        super.init(frame: .zero)
        identifier = Self.identifier
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    /// Shows `row`, re-rendering only when it differs from what the cell already shows.
    func show(_ row: ArticleRowView, tracker: ContextMenuSelectionTracker) {
        self.row = row
        self.tracker = tracker
        render()
    }

    private func render() {
        guard var row, let tracker else { return }
        row.isOnEmphasizedSelection = backgroundStyle == .emphasized
        row.horizontalPadding = horizontalPadding
        if let shown, shown == row { return }
        shown = row
        let content = ArticleCellContent(row: row, tracker: tracker)
        if let host {
            host.rootView = content
        } else {
            let host = ArticleRowHostingView(rootView: content)
            host.sizingOptions = []
            host.frame = bounds
            host.autoresizingMask = [.width, .height]
            addSubview(host)
            self.host = host
        }
    }
}

/// A row's hosting view never takes the first responder: a click on a row must leave the key events
/// with `HomeView`, which the row's own action then focuses on the article list.
private final class ArticleRowHostingView: NSHostingView<ArticleCellContent> {
    override var acceptsFirstResponder: Bool { false }
}

/// A row as a cell shows it, with the context-menu tracker a hosted view cannot inherit.
private struct ArticleCellContent: View {
    let row: ArticleRowView
    let tracker: ContextMenuSelectionTracker

    var body: some View {
        row
            .equatable()
            // Laid out at its own ideal height, as the `List` laid it out: given the cell's fixed
            // height as a proposal instead, a title that fits in exactly two lines is set on one.
            .fixedSize(horizontal: false, vertical: true)
            .frame(maxHeight: .infinity, alignment: .top)
            .environment(\.contextMenuSelectionTracker, tracker)
            // A cell scrolled under the toolbar must not give up any of its fixed height to the
            // window's safe area.
            .ignoresSafeArea()
    }
}
#endif

#if os(macOS)
/// The soft scroll edge effect SwiftUI's own `List` gets under the toolbar on macOS 26 — a hosted
/// `NSScrollView` has none by default, so rows scrolled under the toolbar would stay sharp.
struct SoftTopScrollEdge: ViewModifier {
    func body(content: Content) -> some View {
        if #available(macOS 26, *) {
            content.scrollEdgeEffectStyle(.soft, for: .top)
        } else {
            content
        }
    }
}
#endif
