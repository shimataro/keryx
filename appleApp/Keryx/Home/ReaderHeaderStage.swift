import Foundation
import KeryxShared

/// The SwiftUI reader's side of loading an article's header alone before its full document: which
/// signals end the header stage. The decision itself — when the header goes first, and that only the
/// current stage's end loads the full document, once — is `ReaderHeaderBeforeBody` (`:shared`), the
/// rule the Compose reader follows too. Kept free of WebKit so the standalone `KeryxTests` bundle can
/// compile it directly.
///
/// The stage ends when the header has painted — not merely parsed: WebKit keeps the last painted page on
/// screen until the next document paints, so the full document, whose feed body can hold its first
/// paint back, loaded any earlier would leave the reader blank rather than showing the header. The
/// "painted" message comes from the same user script that reports every document's parse
/// (`ArticleWebView`'s `parseReporter`, after `DOMContentLoaded` and two animation frames —
/// `readerAfterPaintScript`, `:shared`), so — as for the full document's parse
/// (`ReaderLoadingProgress`) — a message counts only once the header's own navigation has committed:
/// one that arrives before then is the previous document's. Every load of the header (a retry
/// included) closes that gate again, and a new document (`documentRequested`) retires the stage's
/// token, so a paint reported for a header no longer current never loads its article's document.
@MainActor
final class ReaderHeaderStage {
    private let sequence = ReaderHeaderBeforeBody()
    /// The current header stage's token, or nil when no header is loading ahead of the document.
    private(set) var token: Int64?
    /// Whether the header's own navigation has committed, so the page on screen is the header.
    private var committed = false

    /// Whether the header is loading and the full document waits for it.
    var isLoadingHeader: Bool { token != nil }

    /// The view is given a new document of `articleId` (nil for none), with a body or not, while it is
    /// on screen or not (`onScreen`: a view out of the window never paints its header, so it loads the
    /// document directly — `readerShowsHeaderBeforeBody`). Returns whether to load the article's header
    /// alone first.
    func documentRequested(articleId: String?, hasBody: Bool, onScreen: Bool) -> Bool {
        token = sequence.documentRequested(articleId: articleId, hasBody: hasBody, onScreen: onScreen)?.int64Value
        committed = false
        return token != nil
    }

    /// The header starts loading (again, for a retry): until this load commits, the page on screen is
    /// not the header.
    func loadStarted() {
        committed = false
    }

    /// The header's own navigation committed.
    func headerCommitted() {
        guard token != nil else { return }
        committed = true
    }

    /// The page reports that its document has painted. Returns whether to load the full document now:
    /// only for the header's own message, after its commit, and once.
    func headerPainted() -> Bool {
        guard let token, committed else { return false }
        return end(token)
    }

    /// The reader stops waiting for the header of `token` (it did not paint in time, its load was given
    /// up on, its WebContent process died). Returns whether to load the full document now: false when
    /// that stage already ended or a newer document was requested since.
    func stopWaiting(token: Int64) -> Bool {
        end(token)
    }

    private func end(_ token: Int64) -> Bool {
        guard token == self.token, sequence.headerFinished(token: token) else { return false }
        self.token = nil
        committed = false
        return true
    }
}
