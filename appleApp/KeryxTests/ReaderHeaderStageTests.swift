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
        #expect(stage.documentRequested(articleId: "a", hasBody: true, onScreen: true))
        #expect(stage.isLoadingHeader)
        #expect(stage.documentRequested(articleId: "b", hasBody: true, onScreen: true))
    }

    @Test
    func theSameArticleOrABodylessDocumentLoadsDirectly() {
        let stage = ReaderHeaderStage()
        // The macOS reader's header shown while the body loads, then that article's full document.
        #expect(!stage.documentRequested(articleId: "a", hasBody: false, onScreen: true))
        #expect(!stage.documentRequested(articleId: "a", hasBody: true, onScreen: true))
        // A theme change of the same article.
        #expect(!stage.documentRequested(articleId: "a", hasBody: true, onScreen: true))
        // The placeholder.
        #expect(!stage.documentRequested(articleId: nil, hasBody: false, onScreen: true))
        #expect(!stage.isLoadingHeader)
    }

    @Test
    func theHeadersOwnPaintAfterItsCommitLoadsTheDocumentOnce() {
        let stage = ReaderHeaderStage()
        _ = stage.documentRequested(articleId: "a", hasBody: true, onScreen: true)
        let token = stage.token
        stage.loadStarted()
        stage.headerCommitted()
        #expect(stage.headerPainted())
        #expect(!stage.isLoadingHeader)
        // The timeout firing afterwards, or a second message, loads nothing more.
        #expect(!stage.headerPainted())
        #expect(token.map { !stage.stopWaiting(token: $0) } ?? false)
    }

    /// The previous article, still on screen while the header loads, reports its own paint.
    @Test
    func aMessageBeforeTheHeaderCommitsIsThePreviousDocuments() {
        let stage = ReaderHeaderStage()
        _ = stage.documentRequested(articleId: "a", hasBody: true, onScreen: true)
        stage.loadStarted()
        #expect(!stage.headerPainted())
        #expect(stage.isLoadingHeader)
    }

    /// A retry of the header after its load was lost closes the gate again until the retry commits.
    @Test
    func aRetryClosesTheGateAgain() {
        let stage = ReaderHeaderStage()
        _ = stage.documentRequested(articleId: "a", hasBody: true, onScreen: true)
        stage.loadStarted()
        stage.headerCommitted()
        stage.loadStarted()
        #expect(!stage.headerPainted())
        stage.headerCommitted()
        #expect(stage.headerPainted())
    }

    /// A view out of the window (an iOS pager neighbour) would never paint its header: it loads the
    /// document directly, and the same article once on screen is no switch.
    @Test
    func aViewOutOfTheWindowLoadsTheDocumentDirectly() {
        let stage = ReaderHeaderStage()
        #expect(!stage.documentRequested(articleId: "a", hasBody: true, onScreen: false))
        #expect(!stage.isLoadingHeader)
        #expect(!stage.documentRequested(articleId: "a", hasBody: true, onScreen: true))
        #expect(stage.documentRequested(articleId: "b", hasBody: true, onScreen: true))
    }

    /// The header parsed and committed but never painted (its view left the window): only the timeout
    /// loads the document.
    @Test
    func theTimeoutLoadsTheDocumentWhenTheHeaderNeverReports() {
        let stage = ReaderHeaderStage()
        _ = stage.documentRequested(articleId: "a", hasBody: true, onScreen: true)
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
        _ = stage.documentRequested(articleId: "a", hasBody: true, onScreen: true)
        guard let first = stage.token else { Issue.record("no header stage"); return }
        stage.loadStarted()
        stage.headerCommitted()
        _ = stage.documentRequested(articleId: "b", hasBody: true, onScreen: true)
        #expect(!stage.stopWaiting(token: first))
        // "a"'s paint arriving now is from before "b"'s header committed.
        #expect(!stage.headerPainted())
        #expect(stage.isLoadingHeader)
    }

    /// After a switch from "a" to "b", a paint counts only once "b"'s header has committed, and ends
    /// only "b"'s stage: "a"'s token is retired, so "a"'s document is never loaded.
    @Test
    func aPaintAfterAnArticleSwitchEndsOnlyTheCurrentStage() {
        let stage = ReaderHeaderStage()
        _ = stage.documentRequested(articleId: "a", hasBody: true, onScreen: true)
        guard let first = stage.token else { Issue.record("no header stage"); return }
        stage.loadStarted()
        stage.headerCommitted()
        _ = stage.documentRequested(articleId: "b", hasBody: true, onScreen: true)
        guard let second = stage.token else { Issue.record("no header stage"); return }
        #expect(first != second)
        stage.loadStarted()
        #expect(!stage.headerPainted())
        stage.headerCommitted()
        #expect(stage.headerPainted())
        // Neither stage can end again: "a"'s document is never loaded.
        #expect(!stage.stopWaiting(token: first))
        #expect(!stage.stopWaiting(token: second))
    }

    /// A re-render of the same article while its header is out is loaded directly, and the header's
    /// late end must not load the superseded document over it.
    @Test
    func aReRenderDuringTheHeaderStageEndsIt() {
        let stage = ReaderHeaderStage()
        _ = stage.documentRequested(articleId: "a", hasBody: true, onScreen: true)
        guard let token = stage.token else { Issue.record("no header stage"); return }
        #expect(!stage.documentRequested(articleId: "a", hasBody: true, onScreen: true))
        #expect(!stage.stopWaiting(token: token))
        #expect(!stage.headerPainted())
    }
}
