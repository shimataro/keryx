#if os(macOS)
import AppKit
import Testing

/// Covers `ArticleTableSelection`: the macOS article table highlights the selected article's row
/// whatever happens to the rows, though it never lets a row be selected on its own.
@Suite
@MainActor
struct ArticleTableSelectionTests {
    @MainActor
    private final class Fixture: NSObject, NSTableViewDataSource, NSTableViewDelegate {
        let table = NSTableView()
        private var ids: [String]

        init(ids: [String]) {
            self.ids = ids
            super.init()
            table.addTableColumn(NSTableColumn(identifier: NSUserInterfaceItemIdentifier("c")))
            table.dataSource = self
            table.delegate = self
            table.reloadData()
        }

        func show(_ selectedId: String?) {
            let indexById = Dictionary(uniqueKeysWithValues: ids.enumerated().map { ($1, $0) })
            ArticleTableSelection.show(selectedId, in: table, indexById: indexById)
        }

        func reload(_ newIds: [String]) {
            ids = newIds
            table.reloadData()
        }

        /// The ids of the rows the table highlights.
        var highlighted: [String] { table.selectedRowIndexes.map { ids[$0] } }

        func numberOfRows(in tableView: NSTableView) -> Int { ids.count }

        func tableView(_ tableView: NSTableView, viewFor tableColumn: NSTableColumn?, row: Int) -> NSView? {
            NSView()
        }

        func tableView(_ tableView: NSTableView, shouldSelectRow row: Int) -> Bool { false }
    }

    @Test
    func theHighlightFollowsTheSelection() {
        let fixture = Fixture(ids: ["a", "b", "c"])
        fixture.show("b")
        #expect(fixture.highlighted == ["b"])
        fixture.show("c")
        #expect(fixture.highlighted == ["c"])
    }

    @Test
    func noSelectionHighlightsNothing() {
        let fixture = Fixture(ids: ["a", "b", "c"])
        fixture.show("b")
        fixture.show(nil)
        #expect(fixture.highlighted.isEmpty)
    }

    @Test
    func theHighlightReturnsAfterAReloadOfTheSameRows() {
        let fixture = Fixture(ids: ["a", "b", "c"])
        fixture.show("b")
        fixture.reload(["a", "b", "c"])
        fixture.show("b")
        #expect(fixture.highlighted == ["b"])
    }

    @Test
    func theHighlightStaysOnTheArticleWhenTheRowsAreReordered() {
        let fixture = Fixture(ids: ["a", "b", "c"])
        fixture.show("a")
        fixture.reload(["d", "c", "b", "a"])
        fixture.show("a")
        #expect(fixture.highlighted == ["a"])
    }

    @Test
    func aSelectedArticleThatLeftTheListHighlightsNothing() {
        let fixture = Fixture(ids: ["a", "b", "c"])
        fixture.show("b")
        fixture.reload(["a", "c"])
        fixture.show("b")
        #expect(fixture.highlighted.isEmpty)
    }
}
#endif
