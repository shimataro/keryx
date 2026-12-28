import KeryxShared
import SwiftUI
#if os(macOS)
import AppKit
#else
import UIKit
#endif

/// One reader page: an `ArticleWebView` showing `row`, or — while `row` is `nil` — `header`'s title
/// and date alone (macOS, a selection whose body is held up past the grace period — see
/// `HomeViewModel.readerContent`), else a blank themed document on macOS (nothing selected) and just
/// the reader's background on iOS (a pager page whose body is still loading — with the loading
/// indicator over it while that body is on its way, see `bodyPending`). Used once by the macOS reader and once per page by the iOS swipe pager
/// (`ArticlePagerView`).
struct ReaderPageView: View {
    /// The article to render, or `nil` for the blank state.
    let row: ArticleReaderRow?
    /// The article whose header alone to show while `row` is `nil`. iOS shows it only with a `problem`
    /// (`rebuildDocument`), and for the retry after one.
    var header: ArticleListRow?
    /// The article this page is for (the iOS pager's page id), named to the web view while the page has
    /// no document yet, so the loading indicator knows whose body it waits for.
    var pageId: String?
    /// Whether the page's body is still on its way: the macOS reader's `header`
    /// (`ReaderContent.Header.bodyPending`), or an iOS pager page without its body
    /// (`readerPageBodyPending`). Keeps the loading indicator up over a document shown without the body
    /// — or, in the iOS pager, over the page's background while it has no document at all.
    var bodyPending = false
    /// Why `header`'s text could not be fetched, shown under it with what to do
    /// (`ReaderContent.Header.problem`).
    var problem: BodyProblem?
    /// Identifies the instance `row` came from, so the document is rebuilt only when a new one is
    /// actually published — see `rebuildDocument()`.
    let revision: ObjectIdentifier?
    /// The owning feed's name for the byline, where the toolbar has no room to show it (iOS); nil on macOS.
    var feedName: String?
    /// The owning feed's favicon URL, shown before the byline; nil on macOS.
    var feedFaviconUrl: String?
    let preferences: PreferencesObservable
    /// Where to scroll this page's first document once loaded (iOS, a restored position — see
    /// `ReaderScrollPosition`); nil for the top.
    var initialScrollFraction: Double?
    /// Told each position the user scrolls this page's document to.
    var onScroll: ((Double) -> Void)?

    @Environment(\.colorScheme) private var colorScheme
    #if os(iOS)
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    #endif
    /// The page's current document, built by `rebuildDocument()` off the main thread. Held here
    /// rather than recomputed in `body`: building it means wrapping the whole article body, far too
    /// heavy to repeat on every body evaluation — and
    /// a single selection re-evaluates `body` several times (`selectedFeedName`/`selectedFeedFaviconUrl`
    /// arrive as flows of their own). Mirrors Compose's own `remember`/`LaunchedEffect` memoization
    /// (`ArticleDetailPane.kt`).
    @State private var document = ReaderDocument.empty
    /// Makes a rebuild wait only inside a burst of article switches (J/K held down, rapid clicks),
    /// so the burst builds only the article it stops on while a single click builds at once.
    @State private var rebuildThrottle = ReaderRebuildThrottle()
    /// Whether this page's document is still parsing after a moment (`ArticleWebView.onLoadingChange`).
    @State private var isLoading = false

    var body: some View {
        ArticleWebView(
            html: document.html,
            articleId: document.articleId ?? pageId ?? row?.id ?? header?.id,
            headerHtml: document.headerHtml,
            // A page without a document yet waits for the body as the page does — and still does while
            // the body it now has is being built into its first document, so that document keeps the
            // wait's start. A document says itself whether it stands in for one (an iOS page keeps its
            // built article when its held copy is dropped, and must not then show the indicator over it).
            bodyPending: document.html.isEmpty ? (bodyPending || row != nil) : document.bodyPending,
            isDarkTheme: colorScheme == .dark,
            initialScrollFraction: initialScrollFraction,
            onScroll: onScroll,
            onLoadingChange: { isLoading = $0 }
        )
            #if os(iOS)
            // Shows through the WebView until its first document paints (see `ArticleWebView`).
            .background(.background)
            #endif
            // The loading indicator, laid over the page so nothing moves when it comes and goes. Each
            // page has its own, so in the iOS pager only the page on screen shows its state.
            .overlay(alignment: .top) {
                if isLoading {
                    loadingIndicator
                        .accessibilityLabel(L("article_loading"))
                }
            }
            .task(id: documentKey) {
                await rebuildDocument()
            }
    }

    /// The platform's own loading indicator. macOS: a linear bar along the reader's top edge. iOS: a
    /// spinner near the top centre, just below the toolbar — iOS's indeterminate linear
    /// `ProgressView` does not animate (it draws a static track nobody reads as loading).
    @ViewBuilder
    private var loadingIndicator: some View {
        #if os(iOS)
        ProgressView()
            .padding(.top, Self.loadingSpinnerTopPadding)
        #else
        ProgressView()
            .progressViewStyle(.linear)
        #endif
    }

    #if os(iOS)
    /// The spinner's gap below the reader's top edge (the toolbar's bottom).
    private static let loadingSpinnerTopPadding: CGFloat = 16
    #endif

    /// What the document depends on. The article is keyed by instance identity rather than by
    /// content: a new instance only arrives when `HomeViewModel` actually publishes one, and an
    /// unchanged rebuilt document never reloads the WebView (see `ArticleWebView.configure`).
    private var documentKey: ReaderDocumentKey {
        ReaderDocumentKey(
            article: revision,
            feedName: feedName,
            feedFaviconUrl: feedFaviconUrl,
            colorScheme: colorScheme,
            fontScale: readerFontScale,
            bodyPending: bodyPending,
            problem: problem
        )
    }

    /// The inputs are flattened to plain values here, on the main actor, and the document itself is
    /// built by `ReaderDocument.build` off it. Until that finishes the previous document stays on
    /// screen; a rebuild superseded by a newer key is cancelled by `.task(id:)` and discarded.
    private func rebuildDocument() async {
        #if os(iOS)
        // A pager page whose body is still loading shows only the reader's background rather than
        // loading a blank document first: the WebView then loads once, when the body arrives. (Each
        // iOS page is one article, so there is never a previous article's media to stop.)
        // Its header is shown only with why the text cannot be, and over that while it is tried again.
        if row == nil && (header == nil || (problem == nil && !document.showsProblem)) { return }
        #endif
        // Keyed by article, so the full article replacing its own header rebuilds at once.
        if let wait = rebuildThrottle.delay(for: row?.id ?? header?.id, now: .now) {
            do { try await Task.sleep(for: wait) } catch { return }
        }
        let inputs = readerDocumentInputs()
        let built = await ReaderDocument.build(inputs)
        guard !Task.isCancelled else { return }
        document = built
    }

    /// The reader's font scale: the system text size (Dynamic Type) on iOS, which has no font-size
    /// setting of its own, and the app's font-size setting on macOS, which has no Dynamic Type.
    private var readerFontScale: Float {
        #if os(iOS)
        ReaderFontScale.scale(for: dynamicTypeSize)
        #else
        Float(preferences.fontSizeScale)
        #endif
    }

    private func readerDocumentInputs() -> ReaderDocumentInputs {
        let theme = themeColors(colorScheme: colorScheme, fontScale: readerFontScale)
        // A blank themed document rather than none, so a previous article's embedded media stops
        // playing.
        guard let row else {
            guard let header else { return ReaderDocumentInputs(theme: theme, content: .placeholder) }
            return ReaderDocumentInputs(theme: theme, content: .header(documentHeader(
                articleId: header.id, title: header.title, author: nil, publishedAt: header.published_at, url: header.url
            ), bodyPending: bodyPending, problemMessage: problem.map(bodyProblemMessage)))
        }
        let header = documentHeader(
            articleId: row.id, title: row.title, author: row.author, publishedAt: row.published_at, url: row.url
        )
        return ReaderDocumentInputs(
            theme: theme,
            content: .article(header, row: row, noContentMessage: L("article_no_content"))
        )
    }

    private func documentHeader(
        articleId: String, title: String, author: String?, publishedAt: KotlinLong?, url: String
    ) -> ReaderDocumentInputs.Header {
        ReaderDocumentInputs.Header(
            articleId: articleId,
            title: title.isEmpty ? L("article_no_title") : title,
            meta: FormattingKt.articleMetaText(author: author, publishedAt: publishedAt, feedName: feedName),
            metaIconUrl: feedFaviconUrl,
            url: url,
            openInBrowserTooltip: L("article_open_in_browser")
        )
    }

    /// Resolves the reader's colors under `colorScheme` explicitly — via
    /// `NSAppearance.performAsCurrentDrawingAppearance` on macOS, and a `UITraitCollection` on iOS —
    /// rather than reading whatever the OS's own current appearance happens to be, so the reader
    /// follows `colorScheme` (which already reflects the in-app theme override) even for a frame
    /// where the system appearance has not caught up yet.
    #if os(macOS)
    private func themeColors(colorScheme: ColorScheme, fontScale: Float) -> ReaderThemeColors {
        let appearance = NSAppearance(named: colorScheme == .dark ? .darkAqua : .aqua) ?? NSAppearance.currentDrawing()
        var theme: ReaderThemeColors?
        appearance.performAsCurrentDrawingAppearance {
            theme = ReaderThemeColors(
                surface: argb(.windowBackgroundColor),
                onSurface: argb(.labelColor),
                linkColor: argb(.linkColor),
                mutedColor: argb(.secondaryLabelColor),
                fontScale: fontScale
            )
        }
        return theme ?? ReaderThemeColors(surface: 0, onSurface: 0, linkColor: 0, mutedColor: 0, fontScale: fontScale)
    }

    private func argb(_ color: NSColor) -> Int32 {
        guard let rgb = color.usingColorSpace(.deviceRGB) else { return 0 }
        let r = Int32(rgb.redComponent * 255)
        let g = Int32(rgb.greenComponent * 255)
        let b = Int32(rgb.blueComponent * 255)
        return (Int32(0xFF) << 24) | (r << 16) | (g << 8) | b
    }
    #else
    private func themeColors(colorScheme: ColorScheme, fontScale: Float) -> ReaderThemeColors {
        let trait = UITraitCollection(userInterfaceStyle: colorScheme == .dark ? .dark : .light)
        func resolved(_ color: UIColor) -> UIColor { color.resolvedColor(with: trait) }
        return ReaderThemeColors(
            surface: argb(resolved(.systemBackground)),
            onSurface: argb(resolved(.label)),
            linkColor: argb(resolved(.link)),
            mutedColor: argb(resolved(.secondaryLabel)),
            fontScale: fontScale
        )
    }

    private func argb(_ color: UIColor) -> Int32 {
        var red: CGFloat = 0, green: CGFloat = 0, blue: CGFloat = 0, alpha: CGFloat = 0
        color.getRed(&red, green: &green, blue: &blue, alpha: &alpha)
        let r = Int32(red * 255)
        let g = Int32(green * 255)
        let b = Int32(blue * 255)
        return (Int32(0xFF) << 24) | (r << 16) | (g << 8) | b
    }
    #endif
}
