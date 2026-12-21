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
/// right after the page reported the user's own (trusted) input (`userClicked`, `userOpenedContextMenu`); a cancelable
/// synthetic click is also cancelled in the page by `ArticleWebView`. See "A feed body's own JavaScript
/// runs inside the article reader" in `docs/known-issues.md` for what remains.
@MainActor
final class ReaderNavigationGate {
    /// How long after the user's own click a top-level click navigation may follow it.
    static let clickActivationWindow: Duration = .seconds(1)

    /// How long after the user opened a link's context menu its "Open Link" may follow — long enough
    /// to pick the item from the menu.
    static let contextMenuActivationWindow: Duration = .seconds(30)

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

    /// The user's latest own input that may open a page, until a click navigation uses it or a newer
    /// one replaces it.
    private var activation: Activation?

    private enum Activation {
        /// A click anywhere in the page. Not tied to a link: the page's own click handler may set
        /// where it leads (rewriting the link's `href`), which a script could equally use to send the
        /// click elsewhere, so matching the link would only refuse working links.
        case click(at: ContinuousClock.Instant)
        /// A link's context menu being opened, for its "Open Link": only that link's URL.
        case contextMenu(href: URL, at: ContinuousClock.Instant)
    }

    /// Marks the start of the reader's own document load; call right before `loadHTMLString`. The
    /// user's input on the document being replaced is dropped, and none is taken until this load ends
    /// (`endDocumentLoad`): the old document's reports, posted before it went, arrive before WebKit
    /// reports the new one committed, so the new document never opens a page on input it never had.
    func beginDocumentLoad() {
        awaitingDocumentLoad = true
        activation = nil
    }

    /// Marks the document load as committed or failed, so a later `about:blank` is no longer taken
    /// for it.
    func endDocumentLoad() {
        awaitingDocumentLoad = false
    }

    /// Records the user's own (trusted) click in the page, at `at`. Only the latest input counts, and
    /// none while a document load is in flight.
    func userClicked(at: ContinuousClock.Instant) {
        guard !awaitingDocumentLoad else { return }
        activation = .click(at: at)
    }

    /// Records the user opening the context menu of the link `href` in the page, at `at`. Only the
    /// latest input counts, and none while a document load is in flight.
    func userOpenedContextMenu(on href: URL, at: ContinuousClock.Instant) {
        guard !awaitingDocumentLoad else { return }
        activation = .contextMenu(href: href, at: at)
    }

    /// Decides a navigation to `url` (of `kind`), at `now`.
    func decide(url: URL?, kind: Kind, now: ContinuousClock.Instant) -> Decision {
        if isDocumentLoad(url, kind: kind) { return .allow }
        switch kind {
        case .subframe: return .allow
        case .mainFrameClick:
            guard consumeActivation(for: url, now: now), let url else { return .cancel }
            return .openInBrowser(url)
        // Nobody clicked: never open anything, even a URL that is one of the article's own links.
        case .mainFrameOther: return .cancel
        }
    }

    /// Whether the user's own input allows a click navigation to `url` at `now`: a click within
    /// `clickActivationWindow`, or that link's context menu within `contextMenuActivationWindow`. An
    /// input that allows it is used up, so one input opens at most one page; a stale one is dropped. A
    /// context menu on another link (or a navigation with no URL) is kept, so a script activating a
    /// different link first cannot use it up ahead of the user's "Open Link"; a click is used up even by
    /// a navigation with no URL.
    private func consumeActivation(for url: URL?, now: ContinuousClock.Instant) -> Bool {
        switch activation {
        case nil:
            return false
        case let .click(at):
            activation = nil
            return now - at <= Self.clickActivationWindow
        case let .contextMenu(href, at):
            guard now - at <= Self.contextMenuActivationWindow else {
                activation = nil
                return false
            }
            guard href.absoluteString == url?.absoluteString else { return false }
            activation = nil
            return true
        }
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
