import KeryxShared
import Testing

/// Which signals end the SwiftUI reader's header stage and load the full document — the decision
/// itself is `ReaderHeaderBeforeBody`'s (`:shared`).
@MainActor
@Suite
struct ReaderHeaderStageTests {
    @Test
    func anotherArticleWithABodyLoadsItsHeaderFirst() {
        let stage = ReaderHeaderStage()
        #expect(stage.documentRequested(articleId: "a", hasBody: true))
        #expect(stage.isLoadingHeader)
        #expect(stage.documentRequested(articleId: "b", hasBody: true))
    }

    @Test
    func theSameArticleOrABodylessDocumentLoadsDirectly() {
        let stage = ReaderHeaderStage()
        // The macOS reader's header shown while the body loads, then that article's full document.
        #expect(!stage.documentRequested(articleId: "a", hasBody: false))
        #expect(!stage.documentRequested(articleId: "a", hasBody: true))
        // A theme change of the same article.
        #expect(!stage.documentRequested(articleId: "a", hasBody: true))
        // The placeholder.
        #expect(!stage.documentRequested(articleId: nil, hasBody: false))
        #expect(!stage.isLoadingHeader)
    }

    @Test
    func theHeadersOwnParseAfterItsCommitLoadsTheDocumentOnce() {
        let stage = ReaderHeaderStage()
        _ = stage.documentRequested(articleId: "a", hasBody: true)
        let token = stage.token
        stage.loadStarted()
        stage.headerCommitted()
        #expect(stage.headerParsed())
        #expect(!stage.isLoadingHeader)
        // The timeout firing afterwards, or a second message, loads nothing more.
        #expect(!stage.headerParsed())
        #expect(token.map { !stage.stopWaiting(token: $0) } ?? false)
    }

    /// The previous article, still on screen while the header loads, reports its own parse.
    @Test
    func aMessageBeforeTheHeaderCommitsIsThePreviousDocuments() {
        let stage = ReaderHeaderStage()
        _ = stage.documentRequested(articleId: "a", hasBody: true)
        stage.loadStarted()
        #expect(!stage.headerParsed())
        #expect(stage.isLoadingHeader)
    }

    /// A retry of the header after its load was lost closes the gate again until the retry commits.
    @Test
    func aRetryClosesTheGateAgain() {
        let stage = ReaderHeaderStage()
        _ = stage.documentRequested(articleId: "a", hasBody: true)
        stage.loadStarted()
        stage.headerCommitted()
        stage.loadStarted()
        #expect(!stage.headerParsed())
        stage.headerCommitted()
        #expect(stage.headerParsed())
    }

    @Test
    func theTimeoutLoadsTheDocumentWhenTheHeaderNeverReports() {
        let stage = ReaderHeaderStage()
        _ = stage.documentRequested(articleId: "a", hasBody: true)
        guard let token = stage.token else { Issue.record("no header stage"); return }
        #expect(stage.stopWaiting(token: token))
        #expect(!stage.isLoadingHeader)
        #expect(!stage.stopWaiting(token: token))
    }

    /// Another article selected while the first one's header is out: neither the first header's
    /// message nor its timeout loads the first article's document.
    @Test
    func aStaleHeaderNeverLoadsThePreviousArticle() {
        let stage = ReaderHeaderStage()
        _ = stage.documentRequested(articleId: "a", hasBody: true)
        guard let first = stage.token else { Issue.record("no header stage"); return }
        stage.loadStarted()
        stage.headerCommitted()
        _ = stage.documentRequested(articleId: "b", hasBody: true)
        #expect(!stage.stopWaiting(token: first))
        // "a"'s header message arriving now is from before "b"'s header committed.
        #expect(!stage.headerParsed())
        #expect(stage.isLoadingHeader)
    }

    /// A re-render of the same article while its header is out is loaded directly, and the header's
    /// late end must not load the superseded document over it.
    @Test
    func aReRenderDuringTheHeaderStageEndsIt() {
        let stage = ReaderHeaderStage()
        _ = stage.documentRequested(articleId: "a", hasBody: true)
        guard let token = stage.token else { Issue.record("no header stage"); return }
        #expect(!stage.documentRequested(articleId: "a", hasBody: true))
        #expect(!stage.stopWaiting(token: token))
        #expect(!stage.headerParsed())
    }
}
