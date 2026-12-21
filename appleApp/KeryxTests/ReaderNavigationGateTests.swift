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
    func aClickThatWouldReplaceThePageOpensExternallyRightAfterTheUsersClickOnIt() {
        let gate = ReaderNavigationGate()

        // One of the article's own links, or an iframe's `target="_top"` link.
        gate.userActivated(href: articleUrl, isContextMenu: false, at: start)
        #expect(gate.decide(url: articleUrl, kind: .mainFrameClick, now: start + .milliseconds(50)) == .openInBrowser(articleUrl))
        gate.userActivated(href: otherSiteUrl, isContextMenu: false, at: start)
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
        gate.userActivated(href: articleUrl, isContextMenu: false, at: start)

        #expect(gate.decide(url: articleUrl, kind: .mainFrameClick, now: start + .milliseconds(1_001)) == .cancel)
        #expect(gate.decide(url: articleUrl, kind: .mainFrameClick, now: start + .milliseconds(1_002)) == .cancel)
    }

    @Test
    func oneUserInputOpensAtMostOnePage() {
        let gate = ReaderNavigationGate()
        gate.userActivated(href: nil, isContextMenu: false, at: start)

        #expect(gate.decide(url: articleUrl, kind: .mainFrameClick, now: start) == .openInBrowser(articleUrl))
        #expect(gate.decide(url: otherSiteUrl, kind: .mainFrameClick, now: start) == .cancel)
    }

    @Test
    func aClickOnAnotherLinkThanTheUsersIsDroppedWithoutUsingTheUsersInputUp() {
        let gate = ReaderNavigationGate()
        gate.userActivated(href: articleUrl, isContextMenu: false, at: start)

        // A script activating another link in reaction to the user's click.
        #expect(gate.decide(url: otherSiteUrl, kind: .mainFrameClick, now: start) == .cancel)
        #expect(gate.decide(url: articleUrl, kind: .mainFrameClick, now: start) == .openInBrowser(articleUrl))
    }

    @Test
    func aClickOnNoLinkFoundAllowsTheNavigationItLeadsTo() {
        // A link inside a closed shadow root: the page sees no link in the click's path.
        let gate = ReaderNavigationGate()
        gate.userActivated(href: nil, isContextMenu: false, at: start)

        #expect(gate.decide(url: otherSiteUrl, kind: .mainFrameClick, now: start) == .openInBrowser(otherSiteUrl))
    }

    @Test
    func aLinksContextMenuLetsItsOpenLinkThroughForLonger() {
        let gate = ReaderNavigationGate()
        gate.userActivated(href: articleUrl, isContextMenu: true, at: start)

        #expect(gate.decide(url: otherSiteUrl, kind: .mainFrameClick, now: start + .seconds(5)) == .cancel)
        #expect(gate.decide(url: articleUrl, kind: .mainFrameClick, now: start + .seconds(30)) == .openInBrowser(articleUrl))

        gate.userActivated(href: articleUrl, isContextMenu: true, at: start)
        #expect(gate.decide(url: articleUrl, kind: .mainFrameClick, now: start + .milliseconds(30_001)) == .cancel)
    }

    @Test
    func aClickOnAServerSideImageMapOpensTheLinkWithTheClickedPoint() {
        let map = URL(string: "https://example.com/map?")!
        for opened in ["https://example.com/map?10,20", "https://example.com/map?-3,0"] {
            let gate = ReaderNavigationGate()
            gate.userActivated(href: map, isContextMenu: false, isServerMap: true, at: start)
            #expect(gate.decide(url: URL(string: opened)!, kind: .mainFrameClick, now: start) == .openInBrowser(URL(string: opened)!))
        }
    }

    @Test
    func aServerSideImageMapClickOpensNothingButItsLinkWithAPoint() {
        let gate = ReaderNavigationGate()
        gate.userActivated(href: URL(string: "https://example.com/map?")!, isContextMenu: false, isServerMap: true, at: start)

        for other in ["https://example.com/map?", "https://example.com/map?10,20x", "https://example.com/map?10", "https://example.com/other?10,20"] {
            #expect(gate.decide(url: URL(string: other)!, kind: .mainFrameClick, now: start) == .cancel)
        }
        let fragment = ReaderNavigationGate()
        fragment.userActivated(href: URL(string: "https://example.com/map#a?")!, isContextMenu: false, isServerMap: true, at: start)
        let pointInFragment = URL(string: "https://example.com/map#a?3,4")!
        #expect(fragment.decide(url: pointInFragment, kind: .mainFrameClick, now: start) == .openInBrowser(pointInFragment))
    }

    @Test
    func anOrdinaryLinkClickDoesNotOpenItsUrlWithAPointAppended() {
        let gate = ReaderNavigationGate()
        gate.userActivated(href: URL(string: "https://example.com/map")!, isContextMenu: false, at: start)

        #expect(gate.decide(url: URL(string: "https://example.com/map?10,20")!, kind: .mainFrameClick, now: start) == .cancel)
    }

    @Test
    func aClickWithNoUrlIsDropped() {
        let gate = ReaderNavigationGate()
        gate.userActivated(href: nil, isContextMenu: false, at: start)

        #expect(gate.decide(url: nil, kind: .mainFrameClick, now: start) == .cancel)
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
        gate.beginDocumentLoad()
        gate.userActivated(href: documentUrl, isContextMenu: false, at: start)

        // Not allowed in place; the click is handed to the external-browser path, which refuses a
        // non-http(s) URL.
        #expect(gate.decide(url: documentUrl, kind: .mainFrameClick, now: start) == .openInBrowser(documentUrl))
    }
}
