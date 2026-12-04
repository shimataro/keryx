import Foundation
import KeryxShared

/// The SwiftUI reader's side of the loading indicator: which document's "parsed" signals count. The
/// decision itself — when the bar shows, and that only the current document's signal is accepted —
/// is `ReaderLoadingIndicator` (`:shared`), the rule the Compose reader follows too. Kept free of
/// WebKit so the standalone `KeryxTests` bundle can compile it directly.
///
/// The page reports that its document has parsed through a user script (`ArticleWebView`'s
/// `parseReporter`) that runs in *every* document the view shows — including the previous article's,
/// still on screen while the next one loads, and a page a script slipped in. So a message is accepted
/// only once the current document's own navigation has committed (`documentCommitted`), and every
/// load (a retry included) closes that gate again until its own commit: a message that arrives
/// before then is the replaced document's.
@MainActor
final class ReaderLoadingProgress {
    private let indicator = ReaderLoadingIndicator()
    /// The current document's token, from `ReaderLoadingIndicator.documentRequested`.
    private var token: Int64?
    /// Whether the current load's own navigation has committed, so the page on screen is its document.
    private var committed = false

    /// A new document starts loading at `nowMillis` (a new article, theme or size, or the same one
    /// loaded again into a blank view after WebContent died) — or, in the iOS pager, a page without a
    /// document starts waiting for its body. `articleId` is the article it shows (nil for none), and
    /// `bodyPending` whether it stands in for that article's body still on its way: the bar then stays
    /// up after it has parsed, and the body's own document, of the same article, keeps its start time
    /// (`ReaderLoadingIndicator.documentRequested`).
    func documentRequested(nowMillis: Int64, articleId: String? = nil, bodyPending: Bool = false) {
        token = indicator.documentRequested(nowMillis: nowMillis, articleId: articleId, bodyPending: bodyPending)
        committed = false
    }

    /// Whether the current document still waits for its article's body changed, the document itself
    /// unchanged: false once the body is known not to come, true when it is asked for again
    /// (`ReaderLoadingIndicator.bodyPendingChanged`).
    func bodyPendingChanged(_ bodyPending: Bool, nowMillis: Int64) {
        guard let token else { return }
        indicator.bodyPendingChanged(token: token, bodyPending: bodyPending, nowMillis: nowMillis)
    }

    /// The current document starts loading again (a retry after its load was lost): until this
    /// load commits, the page on screen is not it.
    func loadStarted() {
        committed = false
    }

    /// The current load's own navigation committed: the page on screen is now its document.
    func documentCommitted() {
        committed = true
    }

    /// The page reports that its document has parsed (or finished loading). Returns whether the
    /// signal was taken as the current document's.
    @discardableResult
    func documentParsed() -> Bool {
        guard let token, committed else { return false }
        return indicator.documentParsed(token: token)
    }

    /// The reader stopped waiting for the current document (its load was lost and will not be
    /// retried, or WebContent died and it is not reloaded): nothing is loading any more.
    func documentAbandoned() {
        guard let token else { return }
        indicator.documentAbandoned(token: token)
    }

    /// Whether the bar shows at `nowMillis`.
    func isVisible(nowMillis: Int64) -> Bool {
        indicator.isVisible(nowMillis: nowMillis)
    }

    /// How long from `nowMillis` until the bar becomes visible, while the current document is still
    /// unparsed or still waits for its body; nil when nothing is waiting.
    func millisUntilVisible(nowMillis: Int64) -> Int64? {
        indicator.millisUntilVisible(nowMillis: nowMillis)?.int64Value
    }
}
