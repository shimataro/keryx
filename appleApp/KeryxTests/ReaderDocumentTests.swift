import KeryxShared
import Testing

/// What the reader shows for an article whose text is not on this device.
@Suite
struct ReaderDocumentTests {
    private func build(bodyPending: Bool, problemMessage: String?) async -> ReaderDocument {
        let header = ReaderDocumentInputs.Header(
            articleId: "a1", title: "The title", meta: "The feed", metaIconUrl: nil,
            url: "https://example.com/a1", openInBrowserTooltip: "Open in browser"
        )
        let theme = ReaderThemeColors(surface: -1, onSurface: 0, linkColor: 0, mutedColor: 0, fontScale: 1)
        return await ReaderDocument.build(ReaderDocumentInputs(
            theme: theme, content: .header(header, bodyPending: bodyPending, problemMessage: problemMessage)
        ))
    }

    @Test
    func theReasonATextCannotBeHadIsShownUnderTheHeader() async {
        let document = await build(bodyPending: false, problemMessage: "Update Keryx & try again")
        #expect(document.html.contains("The title"))
        #expect(document.html.contains("Update Keryx &amp; try again"))
        #expect(document.standsIn)
        #expect(!document.bodyPending)
        #expect(document.articleId == "a1")
        #expect(document.headerHtml == nil)
    }

    @Test(arguments: [true, false])
    func aHeaderWithoutAReasonSaysWhetherItsTextIsOnItsWay(bodyPending: Bool) async {
        let document = await build(bodyPending: bodyPending, problemMessage: nil)
        #expect(document.html.contains("The title"))
        #expect(document.bodyPending == bodyPending)
    }

    private func hasContent(article: Bool = false, header: Bool = true, problem: Bool = false, over shown: ReaderDocument = .empty) -> Bool {
        ReaderDocument.pagerPageHasContent(hasArticle: article, hasHeader: header, hasProblem: problem, shown: shown)
    }

    @Test
    func aPagerPageWaitsForItsTextUnlessThereIsAReasonToShow() {
        #expect(!hasContent(header: false))
        #expect(!hasContent())
        #expect(!hasContent(header: false, problem: true))
        #expect(hasContent(problem: true))
        #expect(hasContent(article: true, header: false))
    }

    /// Choosing the article again takes the reason away while the text is tried again; the title may change meanwhile.
    @Test
    func aPagerPageShowingAReasonIsRedrawnOnceTheReasonIsGone() async {
        let shown = await build(bodyPending: false, problemMessage: "Not found")
        #expect(hasContent(over: shown))
        #expect(!hasContent(header: false, over: shown))
        let triedAgain = await build(bodyPending: true, problemMessage: nil)
        #expect(hasContent(over: triedAgain))
    }
}
