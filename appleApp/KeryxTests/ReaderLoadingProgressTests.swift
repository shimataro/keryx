import KeryxShared
import Testing

/// Which "document parsed" messages `ReaderLoadingProgress` takes as the current document's, and when
/// the indicator shows — the delay itself is `ReaderLoadingIndicator`'s (`:shared`).
@MainActor
@Suite
struct ReaderLoadingProgressTests {
    private let delay = ConstantsKt.READER_LOADING_INDICATOR_DELAY_MS

    @Test
    func aMessageAfterTheDocumentCommittedHidesTheBar() {
        let progress = ReaderLoadingProgress()
        progress.documentRequested(nowMillis: 0)
        #expect(progress.isVisible(nowMillis: delay))
        progress.documentCommitted()
        #expect(progress.documentParsed())
        #expect(!progress.isVisible(nowMillis: delay))
        #expect(progress.millisUntilVisible(nowMillis: delay) == nil)
    }

    @Test
    func theBarWaitsForTheDelay() {
        let progress = ReaderLoadingProgress()
        progress.documentRequested(nowMillis: 1_000)
        #expect(!progress.isVisible(nowMillis: 1_000 + delay - 1))
        #expect(progress.millisUntilVisible(nowMillis: 1_000) == delay)
        #expect(progress.isVisible(nowMillis: 1_000 + delay))
    }

    /// The previous document, still on screen while the next one loads, reports that it has parsed:
    /// until the new document's own navigation commits, that is not the new document's message.
    @Test
    func aMessageFromThePreviousDocumentBeforeTheNewOneCommitsIsIgnored() {
        let progress = ReaderLoadingProgress()
        progress.documentRequested(nowMillis: 0)
        progress.documentCommitted()
        progress.documentParsed()
        progress.documentRequested(nowMillis: 1_000)
        #expect(!progress.documentParsed())
        #expect(progress.isVisible(nowMillis: 1_000 + delay))
        progress.documentCommitted()
        #expect(progress.documentParsed())
        #expect(!progress.isVisible(nowMillis: 1_000 + delay))
    }

    /// A retry of a lost load closes the gate again until the retry commits.
    @Test
    func aMessageBeforeARetryCommitsIsIgnored() {
        let progress = ReaderLoadingProgress()
        progress.documentRequested(nowMillis: 0)
        progress.documentCommitted()
        progress.loadStarted()
        #expect(!progress.documentParsed())
        #expect(progress.isVisible(nowMillis: delay))
        progress.documentCommitted()
        #expect(progress.documentParsed())
    }

    @Test
    func nothingIsAcceptedBeforeAnyDocument() {
        let progress = ReaderLoadingProgress()
        progress.documentCommitted()
        #expect(!progress.documentParsed())
        #expect(!progress.isVisible(nowMillis: delay))
    }

    @Test
    func abandoningTheDocumentHidesTheBar() {
        let progress = ReaderLoadingProgress()
        progress.documentRequested(nowMillis: 0)
        progress.documentAbandoned()
        #expect(!progress.isVisible(nowMillis: delay))
        #expect(progress.millisUntilVisible(nowMillis: 0) == nil)
    }

    // MARK: - A body still on its way

    /// A header shown while its body is on its way keeps the bar coming after it has parsed.
    @Test
    func aDocumentWaitingForItsBodyShowsTheBarAfterItHasParsed() {
        let progress = ReaderLoadingProgress()
        progress.documentRequested(nowMillis: 0, articleId: "a", bodyPending: true)
        progress.documentCommitted()
        #expect(progress.documentParsed())
        #expect(!progress.isVisible(nowMillis: delay - 1))
        #expect(progress.millisUntilVisible(nowMillis: 0) == delay)
        #expect(progress.isVisible(nowMillis: delay))
    }

    /// The body's own document, of the same article, keeps the wait's start, so the bar does not wait
    /// its delay all over again.
    @Test
    func theBodysDocumentKeepsTheStartOfTheWait() {
        let progress = ReaderLoadingProgress()
        progress.documentRequested(nowMillis: 0, articleId: "a", bodyPending: true)
        progress.documentRequested(nowMillis: 1_000, articleId: "a", bodyPending: false)
        #expect(progress.isVisible(nowMillis: 1_000))
        progress.documentCommitted()
        #expect(progress.documentParsed())
        #expect(!progress.isVisible(nowMillis: 1_000))
    }

    @Test
    func anotherArticlesDocumentStartsTheDelayOver() {
        let progress = ReaderLoadingProgress()
        progress.documentRequested(nowMillis: 0, articleId: "a", bodyPending: true)
        progress.documentRequested(nowMillis: 1_000, articleId: "b", bodyPending: false)
        #expect(!progress.isVisible(nowMillis: 1_000))
        #expect(progress.isVisible(nowMillis: 1_000 + delay))
    }

    /// The body is known not to come (its lookup failed) while the header is on screen: once parsed,
    /// the bar goes; asking for it again starts the delay over.
    @Test
    func bodyPendingChangesFollowTheLookup() {
        let progress = ReaderLoadingProgress()
        progress.documentRequested(nowMillis: 0, articleId: "a", bodyPending: true)
        progress.documentCommitted()
        progress.documentParsed()
        #expect(progress.isVisible(nowMillis: delay))
        progress.bodyPendingChanged(false, nowMillis: delay)
        #expect(!progress.isVisible(nowMillis: delay))
        #expect(progress.millisUntilVisible(nowMillis: delay) == nil)
        progress.bodyPendingChanged(true, nowMillis: 2_000)
        #expect(!progress.isVisible(nowMillis: 2_000))
        #expect(progress.isVisible(nowMillis: 2_000 + delay))
    }

    /// An iOS pager page with no document yet waits for its body: the bar shows after its delay, and
    /// goes when the wait is abandoned (the body is not coming) — no document will ever be parsed.
    @Test
    func aPageWithNoDocumentShowsTheBarUntilTheWaitIsAbandoned() {
        let progress = ReaderLoadingProgress()
        progress.documentRequested(nowMillis: 0, articleId: "a", bodyPending: true)
        #expect(progress.isVisible(nowMillis: delay))
        progress.documentAbandoned()
        #expect(!progress.isVisible(nowMillis: delay))
    }

    /// An abandoned wait hands no start time over: the body's document, should it come after all,
    /// waits its own delay.
    @Test
    func anAbandonedWaitHandsNoStartOver() {
        let progress = ReaderLoadingProgress()
        progress.documentRequested(nowMillis: 0, articleId: "a", bodyPending: true)
        progress.documentAbandoned()
        progress.documentRequested(nowMillis: 1_000, articleId: "a", bodyPending: false)
        #expect(!progress.isVisible(nowMillis: 1_000))
    }
}
