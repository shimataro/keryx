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
/// right after the page reported the user's own (trusted) input for it (`userActivated`); a cancelable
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

    private struct Activation {
        /// The link the input was on, or nil for none found (a click on no link, or on one inside a
        /// closed shadow root).
        let href: URL?
        let isContextMenu: Bool
        /// A click on a server-side image map (`<a href><img ismap></a>`): WebKit navigates to `href`
        /// with the clicked point, `x,y`, appended, which `href` already ends in the `?` for.
        let isServerMap: Bool
        let at: ContinuousClock.Instant
    }

    /// Marks the start of the reader's own document load; call right before `loadHTMLString`.
    func beginDocumentLoad() {
        awaitingDocumentLoad = true
    }

    /// Marks the document load as committed or failed, so a later `about:blank` is no longer taken
    /// for it.
    func endDocumentLoad() {
        awaitingDocumentLoad = false
    }

    /// Records the user's own (trusted) input in the page, at `at`: a click (`isContextMenu` false) on
    /// the link `href`, or on no link (`href` nil), or a link's context menu being opened. Only the
    /// latest counts. `isServerMap` marks a click on a server-side image map, whose `href` is the
    /// link's URL up to the `?` WebKit appends the clicked point after.
    func userActivated(href: URL?, isContextMenu: Bool, isServerMap: Bool = false, at: ContinuousClock.Instant) {
        activation = Activation(href: href, isContextMenu: isContextMenu, isServerMap: isServerMap, at: at)
    }

    /// Decides a navigation to `url` (of `kind`), at `now`.
    func decide(url: URL?, kind: Kind, now: ContinuousClock.Instant) -> Decision {
        if isDocumentLoad(url, kind: kind) { return .allow }
        switch kind {
        case .subframe: return .allow
        case .mainFrameClick:
            guard let url, consumeActivation(for: url, now: now) else { return .cancel }
            return .openInBrowser(url)
        // Nobody clicked: never open anything, even a URL that is one of the article's own links.
        case .mainFrameOther: return .cancel
        }
    }

    /// Whether the user's own input allows a click navigation to `url` at `now` — fresh, and on that
    /// link (a click on no link allows any; a click on a server-side image map, that link with a clicked
    /// point appended). An input that allows it is used up, so one input opens at
    /// most one page; a stale one is dropped. One on another link is kept, so a script activating a
    /// different link first cannot use it up ahead of the user's own navigation.
    private func consumeActivation(for url: URL, now: ContinuousClock.Instant) -> Bool {
        guard let activation else { return false }
        let window = activation.isContextMenu ? Self.contextMenuActivationWindow : Self.clickActivationWindow
        guard now - activation.at <= window else {
            self.activation = nil
            return false
        }
        if let href = activation.href, !Self.isSameLink(url, as: href, serverMap: activation.isServerMap) { return false }
        self.activation = nil
        return true
    }

    /// Whether `url` is where the link `href` leads: `href` itself, or for a server-side image map,
    /// `href` (ending in its `?`) followed by the clicked point `x,y`.
    private static func isSameLink(_ url: URL, as href: URL, serverMap: Bool) -> Bool {
        let target = url.absoluteString
        let link = href.absoluteString
        guard serverMap else { return target == link }
        guard target.hasPrefix(link) else { return false }
        return target.dropFirst(link.count).wholeMatch(of: /-?[0-9]+,-?[0-9]+/) != nil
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
