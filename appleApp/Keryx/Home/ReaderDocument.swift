import KeryxShared
import SwiftUI

/// The reader theme's colors (opaque `0xAARRGGBB`) and font scale, resolved on the main actor and
/// carried as plain values so the document can be built off it — `ArticleHtmlTheme` itself is a
/// Kotlin class and cannot cross actors.
struct ReaderThemeColors: Sendable {
    let surface: Int32
    let onSurface: Int32
    let linkColor: Int32
    let mutedColor: Int32
    let fontScale: Float
}

/// Everything `ReaderDocument.build` needs, already localized and flattened to Swift values — except
/// the article row itself, whose body is picked and bridged to Swift inside `build`, off the main
/// actor (a whole article body is the one large string here).
struct ReaderDocumentInputs: Sendable {
    struct Header: Sendable {
        /// The article the document shows.
        let articleId: String
        let title: String
        let meta: String
        /// The feed's favicon URL, shown before `meta` (nil where the toolbar names the feed).
        let metaIconUrl: String?
        let url: String
        let openInBrowserTooltip: String
    }

    enum Content: Sendable {
        /// No article selected.
        case placeholder
        /// An article whose body is still loading: its header alone, over an empty body. `bodyPending` is
        /// whether that body is still on its way (`ReaderContent.Header.bodyPending`); `problemMessage`
        /// says why it cannot be shown, if so, and is shown in its place.
        case header(Header, bodyPending: Bool, problemMessage: String?)
        /// An article; `build` renders `noContentMessage` in place of the body when the feed
        /// supplied neither `content` nor `summary` (or only whitespace — whose links still count,
        /// as they always have).
        case article(Header, row: ArticleReaderRow, noContentMessage: String)
    }

    let theme: ReaderThemeColors
    let content: Content
}

/// `ArticleReaderRow` is an immutable Kotlin data class (every property a `val` of an immutable
/// type), so handing one to `ReaderDocument.build` off the main actor cannot race.
extension ArticleReaderRow: @retroactive @unchecked Sendable {}

/// What `ArticleDetailView.rebuildDocument` keys its rebuild on.
struct ReaderDocumentKey: Hashable {
    let article: ObjectIdentifier?
    let feedName: String?
    let feedFaviconUrl: String?
    let colorScheme: ColorScheme
    /// The resolved reader font scale (`ReaderPageView.readerFontScale`), so a change to either
    /// source — the app setting on macOS, the system text size on iOS — rebuilds the document.
    let fontScale: Float
    /// Whether the header's body is still on its way: `article` is the header's row instance, which
    /// stays the same when only this changes (its lookup failed, or it is chosen again).
    let bodyPending: Bool
    /// Why the header's text could not be fetched; `article` stays the same when this changes, too.
    let problem: BodyProblem?
}

/// A reader document ready to load.
struct ReaderDocument: Sendable {
    let html: String
    /// The article the document shows, or nil for the placeholder — what `ReaderHeaderBeforeBody`
    /// (`:shared`) compares to tell another article from a re-render of the same one.
    var articleId: String?
    /// The same article's header alone (title, byline, date) over an empty body, given only when `html`
    /// has a body: what `ArticleWebView` loads first when it switches to this article. Nil for a
    /// document that paints at once by itself (the placeholder, a header shown while the body loads,
    /// the "no content" notice).
    var headerHtml: String?
    /// Whether this is a header shown while its article's body is still on its way, so the loading
    /// indicator stays up after it has parsed (`ReaderLoadingIndicator`, `:shared`). False for every
    /// other document.
    var bodyPending = false
    /// Whether this is the article's header standing in for the article, with or without why its text could not be fetched.
    var standsIn = false

    /// Held only until the first build lands (a few milliseconds after the reader appears);
    /// `ArticleWebView` loads nothing for it.
    static let empty = ReaderDocument(html: "")

    /// Whether a pager page has anything to build a document of, with `shown` on it now. The header of an article whose text is not
    /// here is shown first with why it cannot be had; from then on the page follows it, while the text is tried again too. An
    /// article once built stays when its held copy is dropped.
    static func pagerPageHasContent(hasArticle: Bool, hasHeader: Bool, hasProblem: Bool, shown: ReaderDocument) -> Bool {
        hasArticle || (hasHeader && (hasProblem || shown.standsIn))
    }

    /// Renders the document off the main actor — wrapping a whole article body is expensive.
    @concurrent
    static func build(_ inputs: ReaderDocumentInputs) async -> ReaderDocument {
        let colors = inputs.theme
        let theme = ArticleHtmlTheme(
            surface: colors.surface,
            onSurface: colors.onSurface,
            linkColor: colors.linkColor,
            mutedColor: colors.mutedColor,
            fontScale: colors.fontScale
        )
        func wrap(_ header: ReaderDocumentInputs.Header, body: String) -> String {
            ArticleWebViewHtmlKt.wrapArticleHtml(
                theme: theme,
                title: header.title,
                meta: header.meta,
                body: body,
                baseUrl: header.url,
                titleUrl: header.url,
                titleTooltip: header.openInBrowserTooltip,
                metaIconUrl: header.metaIconUrl
            )
        }
        func notice(_ header: ReaderDocumentInputs.Header, message: String) -> String {
            ArticleWebViewHtmlKt.articleNoContentHtml(
                theme: theme,
                title: header.title,
                meta: header.meta,
                message: message,
                titleUrl: header.url,
                titleTooltip: header.openInBrowserTooltip,
                metaIconUrl: header.metaIconUrl
            )
        }
        switch inputs.content {
        case .placeholder:
            return ReaderDocument(html: ArticleWebViewHtmlKt.articlePlaceholderHtml(theme: theme, message: ""))
        case let .header(header, _, problemMessage?):
            return ReaderDocument(html: notice(header, message: problemMessage), articleId: header.articleId, standsIn: true)
        case let .header(header, bodyPending, nil):
            return ReaderDocument(html: wrap(header, body: ""), articleId: header.articleId, bodyPending: bodyPending, standsIn: true)
        case let .article(header, row, noContentMessage):
            let body = row.readerBody()
            if let body, !body.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                return ReaderDocument(
                    html: wrap(header, body: body),
                    articleId: header.articleId,
                    headerHtml: wrap(header, body: "")
                )
            }
            return ReaderDocument(html: notice(header, message: noContentMessage), articleId: header.articleId)
        }
    }
}
