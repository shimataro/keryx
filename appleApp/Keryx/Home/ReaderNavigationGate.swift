import Foundation

/// Decides what the reader does with each of its `WKWebView` navigations — kept free of WebKit so the
/// standalone `KeryxTests` bundle can compile it directly.
///
/// The reader is not a browser: a navigation that would replace the whole page is never shown in it.
/// Only an embed's own navigation inside an iframe loads in place, so script-based SNS embeds keep
/// working; anything that would swap the top-level page opens externally (a click) or is dropped (no
/// click — even to one of the article's own links). Navigating freely inside the app would also make
/// it an "unrestricted web access" browser for App Store age-rating purposes. WebKit reports a "click"
/// a script synthesizes as `.linkActivated` exactly like a person's, so a click opens externally only
/// right after the page reported the user's own (trusted) input (`userClicked`); a cancelable
/// synthetic click is also cancelled in the page by `ArticleWebView`. See "A feed body's own JavaScript
/// runs inside the article reader" in `docs/known-issues.md` for what remains.
@MainActor
final class ReaderNavigationGate {
    /// How long after the user's own click a top-level click navigation may follow it.
    static let clickActivationWindow: Duration = .seconds(1)

    /// The base URL the reader passes to `loadHTMLString`. Deliberately `nil` (the document is
    /// `about:blank`), so that WebKit's report of the programmatic load itself is recognizable as such
    /// rather than looking like a navigation to the article's own URL. Relative URLs still resolve
    /// through the `<base href>` `wrapArticleHtml` emits, matching the Compose desktop reader.
    static let documentBaseURL: URL? = nil

    enum Decision: Equatable {
        /// A click that would replace the top-level page: open `url` in the external browser, and
        /// cancel the navigation.
        case openInBrowser(URL)
        /// The document's own load, or an embed's navigation inside an iframe: let it load in the reader.
        case allow
        /// A navigation nobody asked for.
        case cancel
    }

    /// What kind of navigation WebKit reported, reduced to what the policy needs (and free of WebKit
    /// so the test bundle can build one).
    enum Kind: Equatable {
        /// Inside an iframe — an embed doing its own thing.
        case subframe
        /// A user click that would replace the top-level page. Includes a navigation with no target
        /// frame (`target="_blank"`, `window.open`), which would otherwise open a new page.
        case mainFrameClick
        /// A top-level navigation nobody clicked: a script setting `location`, a meta refresh, a
        /// form submission, a reload.
        case mainFrameOther

        /// Reduces a `WKNavigationAction`: `targetIsMainFrame` is its `targetFrame?.isMainFrame`
        /// (`nil` for no target frame — `target="_blank"`, `window.open` — which counts as the main
        /// frame, since it would open a new top-level page), `isLinkActivated` whether its
        /// `navigationType` is `.linkActivated`.
        init(targetIsMainFrame: Bool?, isLinkActivated: Bool) {
            if targetIsMainFrame == false {
                self = .subframe
            } else {
                self = isLinkActivated ? .mainFrameClick : .mainFrameOther
            }
        }
    }

    /// Whether the reader's own `loadHTMLString` navigation is in flight. Only then is a top-level
    /// `about:blank` (the blank document `loadHTMLString` produces with a `nil` base URL) the document
    /// itself; at any other time it is a script replacing the page.
    private var awaitingDocumentLoad = false

    /// When the user's latest own click came, until a click navigation uses it or a newer one replaces
    /// it. Not tied to a link: the page's own click handler may set where the click leads (rewriting
    /// the link's `href`), which a script could equally use to send it elsewhere, so matching the link
    /// would only refuse working links. A link's context menu grants nothing: neither WebKit nor the page
    /// can tell the app on every platform that "Open Link" was chosen rather than the menu dismissed, so
    /// the menu's "Open Link" opens nothing.
    private var lastClick: ContinuousClock.Instant?

    /// Marks the start of the reader's own document load; call right before `loadHTMLString`. The
    /// user's input on the document being replaced is dropped, and none is taken until this load ends
    /// (`endDocumentLoad`): the old document's reports, posted before it went, arrive before WebKit
    /// reports the new one committed, so the new document never opens a page on input it never had.
    func beginDocumentLoad() {
        awaitingDocumentLoad = true
        lastClick = nil
    }

    /// Marks the document load as committed or failed, so a later `about:blank` is no longer taken
    /// for it.
    func endDocumentLoad() {
        awaitingDocumentLoad = false
    }

    /// Records the user's own (trusted) click in the page, at `at`. Only the latest counts, and none
    /// while a document load is in flight.
    func userClicked(at: ContinuousClock.Instant) {
        guard !awaitingDocumentLoad else { return }
        lastClick = at
    }

    /// Decides a navigation to `url` (of `kind`), at `now`.
    func decide(url: URL?, kind: Kind, now: ContinuousClock.Instant) -> Decision {
        if isDocumentLoad(url, kind: kind) { return .allow }
        switch kind {
        case .subframe: return .allow
        case .mainFrameClick:
            guard let url, consumeClick(now: now) else { return .cancel }
            return .openInBrowser(url)
        // Nobody clicked: never open anything, even a URL that is one of the article's own links.
        case .mainFrameOther: return .cancel
        }
    }

    /// Whether the user's own click allows a click navigation at `now`: within `clickActivationWindow`.
    /// The click is used up either way, so one click opens at most one page and a stale one is dropped.
    private func consumeClick(now: ContinuousClock.Instant) -> Bool {
        guard let lastClick else { return false }
        self.lastClick = nil
        return now - lastClick <= Self.clickActivationWindow
    }

    /// The reader's own load: a nobody-clicked top-level navigation to the blank base URL while
    /// `loadHTMLString` is in flight. A script setting `location = "about:blank"` later, or a click on
    /// such a link, is not it.
    private func isDocumentLoad(_ url: URL?, kind: Kind) -> Bool {
        guard awaitingDocumentLoad, kind == .mainFrameOther else { return false }
        guard let url else { return true }
        return url.absoluteString == "about:blank"
    }
}
