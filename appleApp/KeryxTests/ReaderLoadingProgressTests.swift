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
}
