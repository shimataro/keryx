import KeryxShared
import SwiftUI
import WebKit

/// Wraps `WKWebView` for the article reader — see "Article Reader (native WebView)" in
/// `docs/app-architecture.md`. Loads pre-wrapped HTML (never raw article `content` — see
/// `ArticleWebViewHtml.kt`) and gates navigation: a click that would replace the top-level page is
/// opened in the external browser, while a top-level navigation nobody clicked is dropped. Only an SNS
/// embed's own navigation inside an iframe loads in place (see `ReaderNavigationGate`). A click opens
/// externally only right after the page reported the user's own input (`activationReporter`),
/// and a cancelable click a script synthesizes is also cancelled in the page (`syntheticClickGuard`).
/// The page reports its scroll
/// position (`scrollReporter`), so a document loaded again after WebContent died returns to where the
/// user was (`ReaderScrollRestoration`, the rule `:shared` holds for both UIs). The page also reports
/// when its document has parsed (`parseReporter`), which drives the reader's loading indicator
/// (`ReaderLoadingProgress`), and when it has painted, which, when the view switches to another
/// article, ends the load of that article's header alone ahead of its full document
/// (`ReaderHeaderStage`).
struct ArticleWebView {
    let html: String
    /// The article `html` shows, or nil for none.
    var articleId: String?
    /// That article's header alone, given only when `html` has a body: switching to another article
    /// loads it first and `html` once it has painted (`ReaderHeaderBeforeBody`, `:shared`), so the
    /// title shows even while the feed body holds WebKit's first paint back.
    var headerHtml: String?
    /// Whether `html` stands in for its article's body still on its way (a header alone) — or, while
    /// `html` is empty (an iOS pager page with no document yet), whether `articleId`'s body is still on
    /// its way. The loading indicator then stays up (`ReaderLoadingIndicator`, `:shared`) until the
    /// body's document, of the same article, takes over its start time, or this turns false.
    var bodyPending = false
    /// The in-app theme, which picks the iOS scroll indicator (see `ReaderScrollIndicator`).
    let isDarkTheme: Bool
    /// Where to scroll the first document this view loads once it has finished loading (a position
    /// restored from before the app was terminated — `ReaderScrollPosition`), or nil for the top.
    var initialScrollFraction: Double?
    /// Told each position the user scrolls the document to, as a fraction of its scrollable height.
    var onScroll: ((Double) -> Void)?
    /// Told whenever the loading indicator should appear or go (`ReaderLoadingIndicator`, `:shared`):
    /// the document has not parsed yet and has been loading for a moment.
    var onLoadingChange: ((Bool) -> Void)?

    @MainActor
    func makeCoordinator() -> Coordinator {
        Coordinator()
    }

    @MainActor
    private func configure(_ webView: WKWebView, coordinator: Coordinator) {
        webView.navigationDelegate = coordinator
        coordinator.onScroll = onScroll
        coordinator.onLoadingChange = onLoadingChange
        // An empty document is `ReaderDocument.empty`, held until the first real one is built — for an
        // iOS pager page, until its body arrives, which the indicator meanwhile waits for.
        guard !html.isEmpty else {
            coordinator.awaitBody(of: articleId, bodyPending: bodyPending)
            return
        }
        // SwiftUI calls update on every re-evaluation; reloading an unchanged document would reset
        // the scroll position. Only whether it waits for its body may have changed.
        guard html != coordinator.loadedHtml else {
            coordinator.documentBodyPendingChanged(bodyPending)
            return
        }
        coordinator.reloadedHtml = nil
        coordinator.recovery.documentReplaced()
        let key = Self.documentKey(html)
        if coordinator.loadedHtml == nil {
            // The first document is the one a restored position is for: offer it to that document.
            coordinator.scrollRestoration = ReaderScrollRestoration(
                restored: initialScrollFraction.map { SavedReaderScroll(documentKey: key, fraction: $0) }
            )
        }
        coordinator.show(html, key: key, articleId: articleId, bodyPending: bodyPending, header: headerHtml, in: webView)
    }

    /// The key `ReaderScrollRestoration` tells documents apart by — compared only within this process.
    private static func documentKey(_ html: String) -> String {
        String(html.hashValue)
    }

    /// Cancels a link activation no person caused — a feed body's or an embed's script calling
    /// `a.click()` or dispatching a synthetic click — in every frame. WebKit reports such a click as
    /// `.linkActivated` just like a real one, so without this a script could open any page in the
    /// external browser (or another app) the moment an article is shown, or merely preloaded for a
    /// swipe. A link is what WebKit follows on a click (`navigableLinkSource`): HTML's `<a>` / `<area>`,
    /// SVG's `<a>` and MathML's `href`. It runs in its own content world, before any
    /// page script, so the page can neither remove the listener nor replace the `preventDefault` it
    /// calls. `preventDefault` is a no-op on a non-cancelable event, and a click inside a shadow root
    /// may never reach this listener; `activationReporter` keeps those from opening anything unless
    /// the user's own input has just come before.
    @MainActor
    private static let syntheticClickGuard = WKUserScript(
        source: """
            (() => {
              \(navigableLinkSource)
              const preventDefault = Event.prototype.preventDefault;
              window.addEventListener('click', (event) => {
                if (event.isTrusted) return;
                for (const node of event.composedPath()) {
                  if (keryxNavigableHref(node) !== null) {
                    preventDefault.call(event);
                    return;
                  }
                }
              }, true);
            })();
            """,
        injectionTime: .atDocumentStart,
        forMainFrameOnly: false,
        in: .defaultClient
    )

    /// Declares `keryxNavigableHref(node)`, shared by the click scripts: a node's raw `href` when it
    /// is a link WebKit follows on a click — HTML's `<a>` / `<area>`, SVG's `<a>` (`href`, else
    /// `xlink:href`), any MathML element with `href` — and `null` otherwise, so a resource reference
    /// such as SVG's `<image href>` or `<use href>` inside a link is skipped for the link around it.
    private static let navigableLinkSource = """
        const keryxNavigableHref = (node) => {
          if (!(node instanceof Element)) return null;
          const ns = node.namespaceURI;
          if (ns === 'http://www.w3.org/1999/xhtml') {
            return node.localName === 'a' || node.localName === 'area' ? node.getAttribute('href') : null;
          }
          if (ns === 'http://www.w3.org/2000/svg') {
            return node.localName === 'a'
              ? node.getAttribute('href') ?? node.getAttributeNS('http://www.w3.org/1999/xlink', 'href')
              : null;
          }
          if (ns === 'http://www.w3.org/1998/Math/MathML') return node.getAttribute('href');
          return null;
        };
        """

    /// The name the page posts the user's own activations under (`activationReporter`).
    private static let activationMessageName = "keryxReaderActivation"

    /// Reports, from every frame, the user's own (trusted) input that may open a page: a click —
    /// mouse, touch or keyboard — and a link's context menu being opened (iOS's long press, macOS's
    /// secondary click), with the absolute URL of the link in its path (the same link rule as
    /// `syntheticClickGuard`); a context menu on no link is not reported. A click carries no URL: the
    /// page's own click handler may still set where it leads. `ReaderNavigationGate` opens a click
    /// navigation only after such a report, so a click a script synthesizes with no user input just
    /// before it — non-cancelable, or inside a shadow root — opens nothing. Its handler is in the same
    /// content world, so the page's own scripts cannot post to it.
    @MainActor
    private static let activationReporter = WKUserScript(
        source: """
            (() => {
              const post = (message) => window.webkit.messageHandlers.\(activationMessageName).postMessage(message);
              \(navigableLinkSource)
              const linkOf = (event) => {
                for (const node of event.composedPath()) {
                  const href = keryxNavigableHref(node);
                  if (href === null) continue;
                  try { return new URL(href, node.baseURI).href; } catch (e) { return null; }
                }
                return null;
              };
              window.addEventListener('click', (event) => {
                if (event.isTrusted) post({ contextMenu: false });
              }, { capture: true, passive: true });
              window.addEventListener('contextmenu', (event) => {
                if (!event.isTrusted) return;
                const href = linkOf(event);
                if (href !== null) post({ href, contextMenu: true });
              }, { capture: true, passive: true });
            })();
            """,
        injectionTime: .atDocumentStart,
        forMainFrameOnly: false,
        in: .defaultClient
    )

    /// The name the page posts scroll messages under (`scrollReporter`).
    private static let scrollMessageName = "keryxReaderScroll"

    /// The kinds of message `scrollReporter` posts — the one definition its script and
    /// `Coordinator.didReceiveScrollMessage` both use.
    fileprivate enum ScrollMessageKind: String {
        /// The page scrolled; carries the position as `fraction`.
        case scroll
        /// The user's own (trusted) scroll, tap or key input.
        case user
        /// The content's height changed.
        case resize
    }

    /// How long `scrollReporter` waits after a scroll before reporting the position, so a fling posts
    /// a few messages rather than one per frame.
    private static let scrollReportThrottleMilliseconds = 200

    /// Reports the main frame's vertical scroll position to `Coordinator` as a fraction of its
    /// scrollable height (throttled), the user's own scroll/tap/key input, and the content's height
    /// changing, and defines the function the restore scrolls with. Its handler is registered in the
    /// same content world, so the page's own scripts can neither post to it nor call that function;
    /// only trusted (person-caused) input counts as the user's.
    @MainActor
    private static let scrollReporter = WKUserScript(
        source: """
            (() => {
              const post = (message) => window.webkit.messageHandlers.\(scrollMessageName).postMessage(message);
              const root = () => document.scrollingElement || document.documentElement;
              const range = () => root().scrollHeight - window.innerHeight;
              let timer = null;
              window.addEventListener('scroll', () => {
                if (timer !== null) return;
                timer = setTimeout(() => {
                  timer = null;
                  const scrollable = range();
                  post({ kind: '\(ScrollMessageKind.scroll.rawValue)', fraction: scrollable > 0 ? window.scrollY / scrollable : 0 });
                }, \(scrollReportThrottleMilliseconds));
              }, { passive: true });
              for (const type of ['touchstart', 'wheel', 'keydown', 'mousedown']) {
                window.addEventListener(type, (event) => {
                  if (event.isTrusted) post({ kind: '\(ScrollMessageKind.user.rawValue)' });
                }, { capture: true, passive: true });
              }
              let height = root().scrollHeight;
              new ResizeObserver(() => {
                const current = root().scrollHeight;
                if (current === height) return;
                height = current;
                post({ kind: '\(ScrollMessageKind.resize.rawValue)' });
              }).observe(document.body || document.documentElement);
              window.keryxScrollToFraction = (fraction) => {
                const scrollable = range();
                if (scrollable > 0) window.scrollTo(0, fraction * scrollable);
              };
            })();
            """,
        injectionTime: .atDocumentEnd,
        forMainFrameOnly: true,
        in: .defaultClient
    )

    /// The name the page posts its "document parsed" and "document painted" messages under
    /// (`parseReporter`).
    private static let parseMessageName = "keryxReaderParsed"

    /// The kinds of message `parseReporter` posts — the one definition its script and
    /// `Coordinator.didReceiveParseMessage` both use.
    fileprivate enum ParseMessageKind: String {
        /// The document has parsed (`DOMContentLoaded`): what the loading indicator waits for.
        case parsed
        /// The document has painted (parsed, then two animation frames): what ends a header stage.
        case painted
    }

    /// `parseReporter`'s "painted" half: the one definition of "painted" (`readerAfterPaintScript`,
    /// `:shared`), which the Compose reader's header-only document runs too.
    private static let paintReporterSource = ArticleWebViewHtmlKt.readerAfterPaintScript(
        callback: "window.webkit.messageHandlers.\(parseMessageName).postMessage('\(ParseMessageKind.painted.rawValue)')"
    )

    /// Tells `Coordinator` once the main frame's document has parsed (`DOMContentLoaded`, or at once
    /// if it is already past `loading`) — images may still be loading, which the loading indicator
    /// deliberately does not wait for — and once it has painted (`readerAfterPaintScript`, `:shared`:
    /// two animation frames after that), which a header loaded ahead of its article's document waits
    /// for, since WebKit keeps the last painted page on screen until the next document paints. No
    /// animation frame runs while the view is out of sight, so a page that is not seen reports no
    /// paint until it is. It runs in every document the view shows, the previous one included, so
    /// `ReaderLoadingProgress` and `ReaderHeaderStage` decide which message is the current document's.
    /// Its handler is in the same content world, so the page's own scripts cannot post to it; the
    /// document's CSP does not apply to a user script.
    @MainActor
    private static let parseReporter = WKUserScript(
        source: """
            (() => {
              const post = () => window.webkit.messageHandlers.\(parseMessageName).postMessage('\(ParseMessageKind.parsed.rawValue)');
              if (document.readyState !== 'loading') {
                post();
              } else {
                document.addEventListener('DOMContentLoaded', post, { once: true });
              }
            })();
            \(paintReporterSource)
            """,
        injectionTime: .atDocumentStart,
        forMainFrameOnly: true,
        in: .defaultClient
    )

    @MainActor
    private static func installUserScripts(on webView: WKWebView, coordinator: Coordinator) {
        let controller = webView.configuration.userContentController
        controller.addUserScript(syntheticClickGuard)
        controller.addUserScript(activationReporter)
        controller.addUserScript(scrollReporter)
        controller.addUserScript(parseReporter)
        // The controller retains its handlers for as long as the view lives; the weak proxies keep it
        // from also keeping the coordinator alive.
        controller.add(ScrollMessageProxy(coordinator), contentWorld: .defaultClient, name: scrollMessageName)
        controller.add(ParseMessageProxy(coordinator), contentWorld: .defaultClient, name: parseMessageName)
        controller.add(ActivationMessageProxy(coordinator), contentWorld: .defaultClient, name: activationMessageName)
    }

    /// Removes the handlers `installUserScripts` added, and stops the coordinator's pending work, when
    /// SwiftUI tears the view down.
    @MainActor
    private static func uninstall(from webView: WKWebView, coordinator: Coordinator) {
        let controller = webView.configuration.userContentController
        controller.removeScriptMessageHandler(forName: scrollMessageName, contentWorld: .defaultClient)
        controller.removeScriptMessageHandler(forName: parseMessageName, contentWorld: .defaultClient)
        controller.removeScriptMessageHandler(forName: activationMessageName, contentWorld: .defaultClient)
        coordinator.tearDown()
    }

    /// Forwards the page's "document parsed" / "document painted" messages to the coordinator without
    /// retaining it.
    @MainActor
    private final class ParseMessageProxy: NSObject, WKScriptMessageHandler {
        private weak var coordinator: Coordinator?

        init(_ coordinator: Coordinator) {
            self.coordinator = coordinator
        }

        func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
            guard message.frameInfo.isMainFrame,
                  let kind = (message.body as? String).flatMap(ParseMessageKind.init(rawValue:)) else { return }
            coordinator?.didReceiveParseMessage(kind)
        }
    }

    /// Forwards the user's activations to the coordinator without retaining it — from every frame,
    /// since a link in an embed's iframe (`target="_top"` / `"_blank"`) navigates the main frame.
    @MainActor
    private final class ActivationMessageProxy: NSObject, WKScriptMessageHandler {
        private weak var coordinator: Coordinator?

        init(_ coordinator: Coordinator) {
            self.coordinator = coordinator
        }

        func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
            coordinator?.didReceiveActivationMessage(message.body)
        }
    }

    /// Forwards the page's scroll messages to the coordinator without retaining it.
    @MainActor
    private final class ScrollMessageProxy: NSObject, WKScriptMessageHandler {
        private weak var coordinator: Coordinator?

        init(_ coordinator: Coordinator) {
            self.coordinator = coordinator
        }

        func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
            guard message.frameInfo.isMainFrame else { return }
            coordinator?.didReceiveScrollMessage(message.body)
        }
    }

    @MainActor
    final class Coordinator: NSObject, WKNavigationDelegate {
        let gate = ReaderNavigationGate()
        let recovery = ReaderProcessRecovery()
        /// Tracks the document's own load until it commits, and decides when a load lost to another
        /// top-level navigation is loaded again — see `ReaderDocumentLoad` (`:shared`).
        let documentLoad = ReaderDocumentLoad()
        /// Which document's "parsed" messages count, and when the loading indicator shows — see
        /// `ReaderLoadingProgress`.
        let loadingProgress = ReaderLoadingProgress()
        /// Whether the article's header is loading ahead of its full document, and which signals end
        /// that — see `ReaderHeaderStage`.
        let headerStage = ReaderHeaderStage()
        /// Ends a header stage whose header has not painted within `READER_HEADER_PAINT_TIMEOUT_MS`.
        private var headerTimer: Task<Void, Never>?
        var onLoadingChange: ((Bool) -> Void)?
        /// The visibility last told to `onLoadingChange`.
        private var publishedLoading = false
        /// Shows the indicator once its delay has passed; replaced on every change.
        private var loadingTimer: Task<Void, Never>?
        /// The current document's own navigation once it has committed, so its `didFinish` / `didFail`
        /// can end the indicator too (a page that keeps `DOMContentLoaded` from reaching the
        /// listener still finishes loading).
        private var committedNavigation: WKNavigation?
        /// The reload of a lost document load already on its way (`reloadIfDocumentLoadLost`), if any.
        /// Any `load` cancels it: whatever that load starts replaces the document it would have reloaded.
        private var pendingReload: Task<Void, Never>?
        var scrollRestoration = ReaderScrollRestoration(restored: nil)
        /// The document the view was last given — the article's own, even while its header loads first.
        private(set) var loadedHtml: String?
        /// `loadedHtml`'s `ReaderScrollRestoration` key.
        private var loadedKey: String?
        /// The article `loadedHtml` shows, and whether it stands in for that article's body still on its
        /// way — what a reload of it tells the loading indicator again.
        private var loadedArticleId: String?
        private var loadedBodyPending = false
        /// The article whose body the view waits for with no document loaded yet (`awaitBody`), if any.
        private var awaitingBodyOf: String?
        /// The document actually loading or on screen: the header during a header stage, else
        /// `loadedHtml`. What a lost load or a foreign commit loads again.
        private var loadingHtml: String?
        var onScroll: ((Double) -> Void)?
        /// The document `load` last retried after a foreign commit replaced it, so a page that keeps
        /// replacing itself is retried once rather than forever.
        var reloadedHtml: String?
        /// The navigation `loadHTMLString` started for the current document, so only its commit or
        /// failure ends the gate's wait (another WebView load, or a superseded one, must not).
        var documentNavigation: WKNavigation?
        /// The view `load` last loaded into, so a document given up on can be loaded again when the
        /// app becomes active.
        private weak var webView: WKWebView?

        override init() {
            super.init()
            #if os(macOS)
            let didBecomeActive = NSApplication.didBecomeActiveNotification
            #else
            let didBecomeActive = UIApplication.didBecomeActiveNotification
            #endif
            NotificationCenter.default.addObserver(
                self, selector: #selector(appDidBecomeActive), name: didBecomeActive, object: nil
            )
        }

        /// Shows `html`, the document of `articleId` (nil for none), as a new document (a new article,
        /// theme or size). For a switch to another article, `header` — the same article's header
        /// alone, given only when `html` has a body — is loaded first, and `html` once that header has
        /// painted or the reader stops waiting for it (`ReaderHeaderStage`); otherwise `html` loads
        /// directly. The loading indicator covers `html` from here, through the header.
        func show(
            _ html: String, key: String, articleId: String?, bodyPending: Bool, header: String?, in webView: WKWebView
        ) {
            loadedHtml = html
            loadedKey = key
            loadedArticleId = articleId
            loadedBodyPending = bodyPending
            awaitingBodyOf = nil
            headerTimer?.cancel()
            headerTimer = nil
            // A wait for this same article's body (a header, or no document at all) hands over its start.
            loadingProgress.documentRequested(nowMillis: Self.nowMillis(), articleId: articleId, bodyPending: bodyPending)
            // A view out of the window (an iOS pager neighbour kept or built off screen) runs no
            // animation frame, so its header would never paint: it loads the document directly.
            if headerStage.documentRequested(articleId: articleId, hasBody: header != nil, onScreen: webView.window != nil),
               let header, let token = headerStage.token {
                load(header, in: webView, isNewDocument: true)
                startHeaderTimer(token: token)
            } else {
                loadDocument(in: webView)
            }
        }

        /// Loads `loadedHtml` itself, as a new document: its scroll position (`ReaderScrollRestoration`)
        /// starts here, never at a header loaded ahead of it.
        private func loadDocument(in webView: WKWebView) {
            headerTimer?.cancel()
            headerTimer = nil
            guard let html = loadedHtml, let key = loadedKey else { return }
            scrollRestoration.documentReplaced(key: key)
            load(html, in: webView, isNewDocument: true)
        }

        /// Gives the header of `token` `READER_HEADER_PAINT_TIMEOUT_MS` to report that it has painted —
        /// what ends the stage for a header that never does (a lost load, a view that left the window).
        private func startHeaderTimer(token: Int64) {
            headerTimer = Task { @MainActor [weak self] in
                try? await Task.sleep(for: .milliseconds(ConstantsKt.READER_HEADER_PAINT_TIMEOUT_MS))
                guard let self, !Task.isCancelled else { return }
                headerTimer = nil
                stopWaitingForHeader(token: token)
            }
        }

        /// The reader stops waiting for the header of `token` (it did not paint in time, or its load
        /// was given up on): the document follows, unless that stage already ended or a newer document
        /// was given since.
        private func stopWaitingForHeader(token: Int64) {
            guard headerStage.stopWaiting(token: token), let webView else { return }
            loadDocument(in: webView)
        }

        /// Loads `html` into the view: the header of a header stage, or the reader's document. The gate
        /// cannot tell a previous article's script navigating to `about:blank` from this load while it
        /// is in flight, so `didCommit` reloads the document if such a navigation replaced it.
        ///
        /// - Parameter isNewDocument: Whether `html` is a document not loaded before (a header, or the
        ///   document after it, a new article, theme or size), rather than the same one loaded again
        ///   (a retry or a recovery).
        func load(_ html: String, in webView: WKWebView, isNewDocument: Bool = false) {
            // A reload scheduled for the previous document must not hold back this one's own recovery.
            pendingReload?.cancel()
            pendingReload = nil
            if isNewDocument {
                documentLoad.documentRequested()
            } else {
                documentLoad.retryStarted()
            }
            // Until this load commits, the page on screen is not its document.
            loadingProgress.loadStarted()
            if headerStage.isLoadingHeader {
                headerStage.loadStarted()
            }
            committedNavigation = nil
            loadingHtml = html
            self.webView = webView
            gate.beginDocumentLoad()
            documentNavigation = webView.loadHTMLString(html, baseURL: ReaderNavigationGate.documentBaseURL)
            // No navigation was started, so nothing will ever end the wait.
            if documentNavigation == nil {
                gate.endDocumentLoad()
                if let token = headerStage.token {
                    // The header will not come: the document must not wait for it.
                    stopWaitingForHeader(token: token)
                    return
                }
                loadingProgress.documentAbandoned()
            }
            updateLoadingIndicator()
        }

        /// Loads the held document again into a view WebContent left blank: the indicator starts
        /// over, since nothing of the document is on screen.
        ///
        /// - Parameter isNewDocument: Whether the document never started loading before (a header was
        ///   loading ahead of it when WebContent died), so it gets a load budget of its own.
        private func reloadBlankView(_ html: String, in webView: WKWebView, isNewDocument: Bool = false) {
            loadingProgress.documentRequested(
                nowMillis: Self.nowMillis(), articleId: loadedArticleId, bodyPending: loadedBodyPending
            )
            load(html, in: webView, isNewDocument: isNewDocument)
        }

        /// The view has no document yet (an iOS pager page whose body has not arrived): while
        /// `articleId`'s body is on its way the loading indicator counts it as loading, so it shows after
        /// its delay over the page's background, and the body's document, of the same article, keeps that
        /// start. Once the body is known not to come, no document will be parsed, so the wait is
        /// abandoned and the indicator goes.
        func awaitBody(of articleId: String?, bodyPending: Bool) {
            // Only before any document: one already loaded stays on screen and says itself what it waits for.
            guard loadedHtml == nil else { return }
            if bodyPending, let articleId {
                guard awaitingBodyOf != articleId else { return }
                awaitingBodyOf = articleId
                loadingProgress.documentRequested(nowMillis: Self.nowMillis(), articleId: articleId, bodyPending: true)
                updateLoadingIndicator()
            } else if awaitingBodyOf != nil {
                awaitingBodyOf = nil
                loadingProgress.documentAbandoned()
                updateLoadingIndicator()
            }
        }

        /// Whether the loaded document still waits for its article's body changed, the document itself
        /// unchanged (its lookup failed, or the article was chosen again): the indicator is told.
        func documentBodyPendingChanged(_ bodyPending: Bool) {
            guard loadedHtml != nil, bodyPending != loadedBodyPending else { return }
            loadedBodyPending = bodyPending
            loadingProgress.bodyPendingChanged(bodyPending, nowMillis: Self.nowMillis())
            updateLoadingIndicator()
        }

        func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
            if navigation !== documentNavigation, let html = loadingHtml, reloadedHtml != html {
                // Something other than our document committed (a script's `about:blank` slipped
                // through while the load was in flight), so the article is gone: put it back.
                reloadedHtml = html
                load(html, in: webView)
                return
            }
            if navigation === documentNavigation {
                documentLoad.documentConfirmed()
                // From here on the page on screen is this load's document, so its messages count — a
                // header's "painted" for its stage, never anything of the header's for the indicator.
                if headerStage.isLoadingHeader {
                    headerStage.headerCommitted()
                } else {
                    loadingProgress.documentCommitted()
                }
                committedNavigation = navigation
            }
            endDocumentLoad(of: navigation)
        }

        /// A committed document that stopped loading will not report anything more.
        func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
            guard let navigation, navigation === committedNavigation else { return }
            if let token = headerStage.token {
                // A header that stopped loading reports nothing more: the document must not wait for it.
                stopWaitingForHeader(token: token)
                return
            }
            loadingProgress.documentAbandoned()
            updateLoadingIndicator()
        }

        func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
            guard let navigation, navigation === documentNavigation else { return }
            // Not superseded by a load of ours (that one would be the current navigation instead):
            // something else stopped the document's load, so it is not on screen.
            abandonDocumentLoad()
            reloadIfDocumentLoadLost(in: webView)
        }

        /// WebKit drops a document load still in flight when another top-level navigation starts —
        /// typically the previous article's own script setting `location` or a meta refresh, which the
        /// gate then refuses — and often reports nothing about the dropped load. Loads the document
        /// again (outside the navigation callback) while `documentLoad` allows it.
        /// Refusals arrive in bursts (a page retrying its navigation); one reload answers them all.
        private func reloadIfDocumentLoadLost(in webView: WKWebView) {
            guard pendingReload == nil else { return }
            let wasPending = documentLoad.isPending
            guard documentLoad.documentMayBeLost() else {
                guard wasPending else { return }
                // The reload budget is spent: no load of the document will end the gate's wait any more,
                // and the page on screen takes the user's input again.
                abandonDocumentLoad()
                if let token = headerStage.token {
                    // The header's reload budget is spent: the document must not wait for it. Loaded
                    // outside the navigation callback, like a reload.
                    pendingReload = Task { @MainActor [weak self] in
                        guard let self, !Task.isCancelled else { return }
                        pendingReload = nil
                        stopWaitingForHeader(token: token)
                    }
                    return
                }
                // The reader stops waiting, and so does the indicator.
                loadingProgress.documentAbandoned()
                updateLoadingIndicator()
                return
            }
            guard let html = loadingHtml else { return }
            pendingReload = Task { @MainActor [weak self, weak webView] in
                // Cancelled by a later `load`, which may already have scheduled a reload of its own.
                guard let self, !Task.isCancelled else { return }
                pendingReload = nil
                // The load may have committed after all since this was scheduled: leave it alone.
                guard let webView, documentLoad.isPending, loadingHtml == html else { return }
                load(html, in: webView)
            }
        }

        private func endDocumentLoad(of navigation: WKNavigation?) {
            guard let navigation, navigation === documentNavigation else { return }
            abandonDocumentLoad()
        }

        /// Ends the gate's wait for the document load in flight, if any.
        private func abandonDocumentLoad() {
            gate.endDocumentLoad()
            documentNavigation = nil
        }

        /// iOS may kill WebKit's WebContent process while the app is in the background (the
        /// external browser a link opened is in front, say), leaving the view blank. `reload()` would
        /// not bring the document back (its URL is `about:blank`, and the gate cancels it anyway), so
        /// the held HTML is loaded again.
        func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
            abandonDocumentLoad()
            reloadedHtml = nil
            // A header loading ahead of the document went with the page: what comes back is the
            // document itself, which therefore starts its scroll position here.
            var headerEnded = false
            if let token = headerStage.token, headerStage.stopWaiting(token: token) {
                headerEnded = true
                headerTimer?.cancel()
                headerTimer = nil
                if let loadedKey { scrollRestoration.documentReplaced(key: loadedKey) }
            }
            guard let html = loadedHtml else { return }
            switch recovery.processTerminated() {
            case .reload:
                scrollRestoration.reloadStarted()
                reloadBlankView(html, in: webView, isNewDocument: headerEnded)
            case .giveUp:
                // It went down again after its one reload: stop here. `loadedHtml` is kept, so an
                // update with the same document still skips it; `appDidBecomeActive` tries once more.
                loadingProgress.documentAbandoned()
                updateLoadingIndicator()
            }
        }

        /// The usual termination happens while the app is in the background, and the one reload may
        /// have died with it: coming back loads a document given up on once more.
        @objc private func appDidBecomeActive() {
            guard recovery.appBecameActive(), let html = loadedHtml, let webView else { return }
            scrollRestoration.reloadStarted()
            reloadBlankView(html, in: webView)
        }

        /// Handles a message from `parseReporter`.
        fileprivate func didReceiveParseMessage(_ kind: ParseMessageKind) {
            if headerStage.isLoadingHeader {
                // Only the header's paint ends its stage (its parse alone would load the document before
                // WebKit ever painted the header), and nothing of the header's is the indicator's signal.
                // The stage accepts it only from the current header, after its commit: a paint of a
                // header no longer current (another article was selected since) loads nothing.
                guard kind == .painted, headerStage.headerPainted(), let webView else { return }
                loadDocument(in: webView)
                return
            }
            guard kind == .parsed, loadingProgress.documentParsed() else { return }
            updateLoadingIndicator()
        }

        /// Tells `onLoadingChange` the indicator's visibility now, and schedules the check that shows
        /// it once its delay has passed. Told on the next main-actor turn: a load starts inside
        /// SwiftUI's view update, which must not change view state.
        private func updateLoadingIndicator() {
            loadingTimer?.cancel()
            loadingTimer = nil
            Task { @MainActor [weak self] in self?.publishLoading() }
            guard let wait = loadingProgress.millisUntilVisible(nowMillis: Self.nowMillis()), wait > 0 else { return }
            loadingTimer = Task { @MainActor [weak self] in
                try? await Task.sleep(for: .milliseconds(wait))
                guard !Task.isCancelled else { return }
                // Checks again rather than assuming it is due: a sleep may end a little early.
                self?.updateLoadingIndicator()
            }
        }

        private func publishLoading() {
            let visible = loadingProgress.isVisible(nowMillis: Self.nowMillis())
            guard visible != publishedLoading else { return }
            publishedLoading = visible
            onLoadingChange?(visible)
        }

        /// Stops the work still scheduled for a view SwiftUI has torn down.
        func tearDown() {
            loadingTimer?.cancel()
            loadingTimer = nil
            headerTimer?.cancel()
            headerTimer = nil
            pendingReload?.cancel()
            pendingReload = nil
            onLoadingChange = nil
        }

        /// A document loaded to restore a position (`ReaderScrollRestoration`) is scrolled there once
        /// it has finished loading.
        /// While VoiceOver runs it is applied once only: its scrolling inside the page cannot be told
        /// apart from the reader's own, so re-applying on growth could pull the page back from it.
        func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
            guard let navigation, navigation === committedNavigation else {
                // Not the current load's own document — a header whose document has started loading
                // since, say: nothing to report, and no position to restore on it.
                return
            }
            if headerStage.isLoadingHeader {
                // A header that has loaded has not necessarily painted (no animation frame runs while
                // the view is out of sight): its stage ends on its paint or the timeout, not here.
                return
            }
            // The document has loaded, so it has certainly parsed — a fallback for a `DOMContentLoaded`
            // the page kept from reaching `parseReporter`.
            if loadingProgress.documentParsed() {
                updateLoadingIndicator()
            }
            guard let fraction = scrollRestoration.documentFinished(
                nowMillis: Self.nowMillis(), reapplyOnGrowth: !Self.isVoiceOverRunning
            ) else { return }
            scroll(webView, to: fraction.doubleValue)
        }

        /// The monotonic milliseconds `ReaderScrollRestoration` measures its settle window in.
        private static func nowMillis() -> Int64 {
            Int64(ProcessInfo.processInfo.systemUptime * 1000)
        }

        private static var isVoiceOverRunning: Bool {
            #if os(macOS)
            NSWorkspace.shared.isVoiceOverEnabled
            #else
            UIAccessibility.isVoiceOverRunning
            #endif
        }

        /// Handles a message from `activationReporter`.
        fileprivate func didReceiveActivationMessage(_ body: Any) {
            guard let message = body as? [String: Any],
                  let isContextMenu = (message["contextMenu"] as? NSNumber)?.boolValue else { return }
            guard isContextMenu else {
                gate.userClicked(at: .now)
                return
            }
            guard let href = (message["href"] as? String).flatMap(URL.init(string:)) else { return }
            gate.userOpenedContextMenu(on: href, at: .now)
        }

        /// Handles a message from `scrollReporter`.
        fileprivate func didReceiveScrollMessage(_ body: Any) {
            guard let message = body as? [String: Any],
                  let kind = (message["kind"] as? String).flatMap(ScrollMessageKind.init(rawValue:)) else { return }
            switch kind {
            case .scroll:
                guard let fraction = (message["fraction"] as? NSNumber)?.doubleValue else { return }
                guard let recorded = scrollRestoration.scrolled(fraction: fraction, nowMillis: Self.nowMillis()) else { return }
                onScroll?(recorded.doubleValue)
            case .user:
                scrollRestoration.userInteracted()
            case .resize:
                guard let fraction = scrollRestoration.contentResized(nowMillis: Self.nowMillis()), let webView else { return }
                scroll(webView, to: fraction.doubleValue)
            }
        }

        private func scroll(_ webView: WKWebView, to fraction: Double) {
            webView.evaluateJavaScript(
                "window.keryxScrollToFraction?.(\(fraction))", in: nil, in: .defaultClient, completionHandler: nil
            )
        }

        func webView(
            _ webView: WKWebView,
            decidePolicyFor navigationAction: WKNavigationAction,
            decisionHandler: @escaping @MainActor @Sendable (WKNavigationActionPolicy) -> Void
        ) {
            let kind = ReaderNavigationGate.Kind(
                targetIsMainFrame: navigationAction.targetFrame?.isMainFrame,
                isLinkActivated: navigationAction.navigationType == .linkActivated
            )
            let decision = gate.decide(url: navigationAction.request.url, kind: kind, now: .now)
            switch decision {
            case let .openInBrowser(url):
                // The URL comes from the feed: only http(s) is ever handed to the OS.
                openInBrowserIfAllowed(url.absoluteString)
                decisionHandler(.cancel)
            case .allow:
                decisionHandler(.allow)
            case .cancel:
                decisionHandler(.cancel)
            }
            // A refused top-level navigation has already stopped a document load still in flight.
            if decision != .allow, kind != .subframe {
                reloadIfDocumentLoadLost(in: webView)
            }
        }
    }
}

#if os(macOS)
extension ArticleWebView: NSViewRepresentable {
    func makeNSView(context: Context) -> WKWebView {
        let webView = WKWebView()
        Self.installUserScripts(on: webView, coordinator: context.coordinator)
        return webView
    }

    func updateNSView(_ webView: WKWebView, context: Context) {
        configure(webView, coordinator: context.coordinator)
    }

    static func dismantleNSView(_ webView: WKWebView, coordinator: Coordinator) {
        uninstall(from: webView, coordinator: coordinator)
    }
}
#else
extension ArticleWebView: UIViewRepresentable {
    func makeUIView(context: Context) -> WKWebView {
        let webView = ReaderWebViewWarmUp.takeWarmedWebView() ?? WKWebView()
        Self.installUserScripts(on: webView, coordinator: context.coordinator)
        // For the link a long press opens the menu on (`contextMenuConfigurationForElement`).
        webView.uiDelegate = context.coordinator
        // Transparent until the first document paints, so a page whose body is still loading shows
        // the reader's own background (`ReaderPageView`) rather than WebKit's default white — the
        // document itself paints the same background once loaded.
        webView.isOpaque = false
        webView.backgroundColor = .clear
        webView.scrollView.backgroundColor = .clear
        return webView
    }

    func updateUIView(_ webView: WKWebView, context: Context) {
        webView.scrollView.indicatorStyle = switch ReaderScrollIndicator(isDarkTheme: isDarkTheme) {
        case .dark: .black
        case .light: .white
        }
        configure(webView, coordinator: context.coordinator)
    }

    static func dismantleUIView(_ webView: WKWebView, coordinator: Coordinator) {
        uninstall(from: webView, coordinator: coordinator)
    }
}

/// Starts WebKit's out-of-process machinery (its WebContent/networking processes) once the app is
/// idle after launch, so the first article opened on iOS does not also pay for that cold start. The
/// warmed view is handed to the first reader page that asks for one rather than thrown away, so the
/// process it launched is the one that page actually uses.
@MainActor
enum ReaderWebViewWarmUp {
    /// Long enough after the reader first appears for launch-time work to have settled.
    private static let idleDelay: Duration = .seconds(1)

    private static var started = false
    /// Set once a reader page has created its WebView: WebKit is warm from then on.
    private static var webViewCreated = false
    private static var warmed: WKWebView?

    /// Warms up once per process, after `idleDelay`. A caller cancelled during the delay leaves the
    /// warm-up to the next one.
    static func scheduleOnce() async {
        guard !started, !webViewCreated else { return }
        started = true
        do {
            try await Task.sleep(for: idleDelay)
        } catch {
            started = false
            return
        }
        guard !webViewCreated else { return }
        let webView = WKWebView()
        webView.loadHTMLString("", baseURL: nil)
        warmed = webView
    }

    /// The warmed view, if one is waiting — at most once.
    static func takeWarmedWebView() -> WKWebView? {
        webViewCreated = true
        defer { warmed = nil }
        return warmed
    }
}
#endif

#if os(iOS)
extension ArticleWebView.Coordinator: WKUIDelegate {
    /// A long press opening a link's menu: WebKit names the link itself, so its "Open Link" is let
    /// through even when the page cannot see the link (inside a closed shadow root), as
    /// `activationReporter`'s `contextmenu` report does for the rest. The default menu is kept (`nil`).
    func webView(
        _ webView: WKWebView,
        contextMenuConfigurationForElement elementInfo: WKContextMenuElementInfo,
        completionHandler: @escaping @MainActor @Sendable (UIContextMenuConfiguration?) -> Void
    ) {
        if let link = elementInfo.linkURL { gate.userOpenedContextMenu(on: link, at: .now) }
        completionHandler(nil)
    }
}
#endif
