import Foundation
import Testing

@MainActor
@Suite
struct ReaderNavigationGateTests {
    private let articleUrl = URL(string: "https://example.com/posts/1")!
    private let embedUrl = URL(string: "https://platform.twitter.com/embed/Tweet.html")!
    private let otherSiteUrl = URL(string: "https://other.example.org/landing")!
    private let documentUrl = URL(string: "about:blank")!
    private let start = ContinuousClock.now

    // MARK: - Kind

    @Test
    func aNavigationInsideAnIframeIsASubframeWhateverStartedIt() {
        #expect(ReaderNavigationGate.Kind(targetIsMainFrame: false, isLinkActivated: true) == .subframe)
        #expect(ReaderNavigationGate.Kind(targetIsMainFrame: false, isLinkActivated: false) == .subframe)
    }

    @Test
    func aLinkClickTargetingTheMainFrameOrANewWindowIsAMainFrameClick() {
        #expect(ReaderNavigationGate.Kind(targetIsMainFrame: true, isLinkActivated: true) == .mainFrameClick)
        // `target="_blank"`: no target frame.
        #expect(ReaderNavigationGate.Kind(targetIsMainFrame: nil, isLinkActivated: true) == .mainFrameClick)
    }

    @Test
    func anyOtherMainFrameOrNewWindowNavigationIsMainFrameOther() {
        #expect(ReaderNavigationGate.Kind(targetIsMainFrame: true, isLinkActivated: false) == .mainFrameOther)
        #expect(ReaderNavigationGate.Kind(targetIsMainFrame: nil, isLinkActivated: false) == .mainFrameOther)
    }

    // MARK: - Top-level navigations

    @Test
    func aClickThatWouldReplaceThePageOpensExternallyRightAfterTheUsersClick() {
        let gate = ReaderNavigationGate()

        // One of the article's own links, or an iframe's `target="_top"` link.
        gate.userClicked(at: start)
        #expect(gate.decide(url: articleUrl, kind: .mainFrameClick, now: start + .milliseconds(50)) == .openInBrowser(articleUrl))
        gate.userClicked(at: start)
        #expect(gate.decide(url: otherSiteUrl, kind: .mainFrameClick, now: start + .seconds(1)) == .openInBrowser(otherSiteUrl))
    }

    @Test
    func aClickNoUserInputPrecededIsDropped() {
        // A script's non-cancelable synthetic click, or one inside a shadow root.
        #expect(ReaderNavigationGate().decide(url: articleUrl, kind: .mainFrameClick, now: start) == .cancel)
    }

    @Test
    func aClickLongAfterTheUsersInputIsDroppedAndTheStaleInputForgotten() {
        let gate = ReaderNavigationGate()
        gate.userClicked(at: start)

        #expect(gate.decide(url: articleUrl, kind: .mainFrameClick, now: start + .milliseconds(1_001)) == .cancel)
        #expect(gate.decide(url: articleUrl, kind: .mainFrameClick, now: start + .milliseconds(1_002)) == .cancel)
    }

    @Test
    func oneUserInputOpensAtMostOnePage() {
        let gate = ReaderNavigationGate()
        gate.userClicked(at: start)

        #expect(gate.decide(url: articleUrl, kind: .mainFrameClick, now: start) == .openInBrowser(articleUrl))
        #expect(gate.decide(url: otherSiteUrl, kind: .mainFrameClick, now: start) == .cancel)
    }

    @Test
    func theUsersClickOpensWhereThePagesClickHandlerSentIt() {
        // The page's click handler rewrote the clicked link's `href`, or the link sits in a closed shadow
        // root or carries the clicked point of a server-side image map: the click opens what WebKit follows.
        let gate = ReaderNavigationGate()
        gate.userClicked(at: start)
        let rewritten = URL(string: "https://example.com/map?10,20")!

        #expect(gate.decide(url: rewritten, kind: .mainFrameClick, now: start) == .openInBrowser(rewritten))
    }

    @Test
    func aLinksContextMenuLetsOnlyItsOpenLinkThroughForLonger() {
        let gate = ReaderNavigationGate()
        gate.userOpenedContextMenu(on: articleUrl, at: start)

        // Another link is refused without using the menu up.
        #expect(gate.decide(url: otherSiteUrl, kind: .mainFrameClick, now: start + .seconds(5)) == .cancel)
        #expect(gate.decide(url: articleUrl, kind: .mainFrameClick, now: start + .seconds(30)) == .openInBrowser(articleUrl))
        #expect(gate.decide(url: articleUrl, kind: .mainFrameClick, now: start + .seconds(30)) == .cancel)

        gate.userOpenedContextMenu(on: articleUrl, at: start)
        #expect(gate.decide(url: articleUrl, kind: .mainFrameClick, now: start + .milliseconds(30_001)) == .cancel)
    }

    @Test
    func aLaterInputReplacesTheEarlierOne() {
        let gate = ReaderNavigationGate()
        gate.userOpenedContextMenu(on: articleUrl, at: start)
        gate.userClicked(at: start + .seconds(10))

        #expect(gate.decide(url: articleUrl, kind: .mainFrameClick, now: start + .seconds(12)) == .cancel)
    }

    @Test
    func theNextDocumentNeverOpensAPageOnInputTheReplacedOneHad() {
        let gate = ReaderNavigationGate()
        gate.userClicked(at: start)
        gate.beginDocumentLoad()
        gate.endDocumentLoad()
        #expect(gate.decide(url: articleUrl, kind: .mainFrameClick, now: start + .milliseconds(100)) == .cancel)

        gate.userOpenedContextMenu(on: articleUrl, at: start)
        gate.beginDocumentLoad()
        gate.endDocumentLoad()
        #expect(gate.decide(url: articleUrl, kind: .mainFrameClick, now: start + .seconds(1)) == .cancel)
    }

    @Test
    func inputReportedWhileADocumentLoadIsInFlightIsNotTaken() {
        // The replaced document's late reports.
        let gate = ReaderNavigationGate()
        gate.beginDocumentLoad()
        gate.userClicked(at: start)
        gate.userOpenedContextMenu(on: articleUrl, at: start)
        gate.endDocumentLoad()
        #expect(gate.decide(url: articleUrl, kind: .mainFrameClick, now: start + .milliseconds(100)) == .cancel)

        // Once the new document is in, its own input counts again.
        gate.userClicked(at: start + .milliseconds(200))
        #expect(gate.decide(url: articleUrl, kind: .mainFrameClick, now: start + .milliseconds(300)) == .openInBrowser(articleUrl))
    }

    @Test
    func aClickWithNoUrlIsDroppedAndUsesTheUsersClickUp() {
        let gate = ReaderNavigationGate()
        gate.userClicked(at: start)

        #expect(gate.decide(url: nil, kind: .mainFrameClick, now: start) == .cancel)
        #expect(gate.decide(url: articleUrl, kind: .mainFrameClick, now: start) == .cancel)
    }

    @Test
    func aTopLevelNavigationNobodyClickedIsDroppedEvenToAnArticleLink() {
        let gate = ReaderNavigationGate()

        // `location = …` or a meta refresh: nobody asked for the browser, and the article stays.
        #expect(gate.decide(url: otherSiteUrl, kind: .mainFrameOther, now: start) == .cancel)
        #expect(gate.decide(url: articleUrl, kind: .mainFrameOther, now: start) == .cancel)
    }

    // MARK: - Iframes

    @Test
    func anEmbedsOwnNavigationInsideAnIframeStillLoads() {
        #expect(ReaderNavigationGate().decide(url: embedUrl, kind: .subframe, now: start) == .allow)
    }

    @Test
    func anIframeNavigatingToTheArticlesUrlLoadsInPlaceInsteadOfOpeningTheBrowser() {
        // An iframe pointed at an article link used to be mistaken for a click on it.
        #expect(ReaderNavigationGate().decide(url: articleUrl, kind: .subframe, now: start) == .allow)
    }

    // MARK: - The document's own load

    @Test
    func theDocumentsOwnLoadIsAllowedWhileItIsInFlight() {
        let gate = ReaderNavigationGate()
        gate.beginDocumentLoad()

        #expect(gate.decide(url: documentUrl, kind: .mainFrameOther, now: start) == .allow)
        #expect(gate.decide(url: nil, kind: .mainFrameOther, now: start) == .allow)
    }

    @Test
    func aLaterScriptNavigationToBlankIsDropped() {
        let gate = ReaderNavigationGate()
        gate.beginDocumentLoad()
        gate.endDocumentLoad()

        // `location = "about:blank"` after the document committed would blank the article.
        #expect(gate.decide(url: documentUrl, kind: .mainFrameOther, now: start) == .cancel)
    }

    @Test
    func blankIsDroppedWhenNoDocumentLoadWasAnnounced() {
        #expect(ReaderNavigationGate().decide(url: documentUrl, kind: .mainFrameOther, now: start) == .cancel)
    }

    @Test
    func aClickIsNeverTakenForTheDocumentLoadEvenWhileOneIsInFlight() {
        let gate = ReaderNavigationGate()
        gate.userClicked(at: start)
        gate.beginDocumentLoad()

        // Not allowed in place, nor opened: the input belonged to the document being replaced.
        #expect(gate.decide(url: documentUrl, kind: .mainFrameClick, now: start) == .cancel)
    }
}
