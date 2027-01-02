#if os(macOS)
import AppKit

/// Shows the selected article as the macOS article table's own selected row (`ArticleTableView`), so
/// AppKit draws the highlight. The selection itself stays `HomeViewModel`'s: the table only displays
/// it, and never selects a row on its own.
@MainActor
enum ArticleTableSelection {
    /// Selects the row of `selectedId`, or none when it is `nil` or not in the list.
    ///
    /// Needed on every update, not only when the selection changes: `reloadData()` drops the table's
    /// selection, and a change of rows moves the article to another index.
    ///
    /// - Parameter indexById: Each row's position (`ArticleRowList.indexById`), for the rows `table` shows.
    static func show(_ selectedId: String?, in table: NSTableView, indexById: [String: Int]) {
        let index = selectedId.flatMap { indexById[$0] }
        let indexes = index.map { IndexSet(integer: $0) } ?? IndexSet()
        guard table.selectedRowIndexes != indexes else { return }
        table.selectRowIndexes(indexes, byExtendingSelection: false)
    }
}
#endif
