import Foundation
import Testing

/// `SharedSubscriptionApplier` subscribes to what the user confirmed in the share extension. Each
/// confirmed subscription must be applied once — never twice when two chances to apply come together,
/// never lost when subscribing fails or is cut short — and a failure either waits for the next chance
/// or opens the Add feed sheet as the newest link.
@MainActor
struct SharedSubscriptionApplierTests {
    private let container: URL
    private let defaults: UserDefaults
    private let suiteName: String

    init() throws {
        container = FileManager.default.temporaryDirectory
            .appendingPathComponent("SharedSubscriptionApplierTests-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: container, withIntermediateDirectories: true)
        suiteName = "SharedSubscriptionApplierTests-\(UUID().uuidString)"
        defaults = try #require(UserDefaults(suiteName: suiteName))
    }

    private var inbox: SharedLinkInbox { SharedLinkInbox(container: container, defaults: defaults) }

    private func cleanUp() {
        try? FileManager.default.removeItem(at: container)
        defaults.removePersistentDomain(forName: suiteName)
    }

    private func confirm(_ urls: [String], sharedText: String = "https://example.com/post") throws {
        try inbox.write(text: sharedText, subscribe: urls)
    }

    /// Records every subscribe call and answers each with `result`, or holds it until released.
    @MainActor
    final class Subscriber {
        var calls: [[String]] = []
        /// The inbox entry each call was for.
        var entries: [String] = []
        /// Each `forgetAppliedExcept` call: the entries kept, and how many subscribe calls came before it.
        var forgets: [(kept: [String], afterCalls: Int)] = []
        var forgetFails = false
        var result = true
        /// Set to hold the next call until `release()`.
        var holdNext = false
        /// Set to answer `false` rather than throw when the held call was cancelled.
        var answersFalseWhenCancelled = false
        private var held: CheckedContinuation<Void, Never>?
        private var heldWaiters: [CheckedContinuation<Void, Never>] = []

        func forget(keeping entries: [String]) throws {
            forgets.append((entries, calls.count))
            if forgetFails { throw CocoaError(.fileReadUnknown) }
        }

        func subscribe(_ claim: SharedLinkInbox.SubscriptionClaim) async throws -> Bool {
            calls.append(claim.urls)
            entries.append(claim.fileName)
            if holdNext {
                holdNext = false
                await withCheckedContinuation { continuation in
                    held = continuation
                    heldWaiters.forEach { $0.resume() }
                    heldWaiters = []
                }
                if answersFalseWhenCancelled && Task.isCancelled { return false }
                try Task.checkCancellation()
            }
            return result
        }

        /// Returns once a call is being held.
        func waitUntilHeld() async {
            if held != nil { return }
            await withCheckedContinuation { heldWaiters.append($0) }
        }

        func release() {
            held?.resume()
            held = nil
        }
    }

    private func applier(
        _ subscriber: Subscriber,
        canApply: Bool = true,
        writeLink: ((String) throws -> Void)? = nil,
        readItem: ((URL) throws -> Data)? = nil,
        pendingEntries: (() -> [String]?)? = nil,
        linkOnItsWay: Bool = false
    ) -> SharedSubscriptionApplier {
        var configured = inbox
        if let readItem { configured.readItem = readItem }
        let inbox = configured
        return SharedSubscriptionApplier(
            claim: { inbox.claimSubscriptions() },
            markApplied: { inbox.markApplied($0) },
            writeLink: writeLink ?? { try inbox.write(text: $0) },
            canApply: { canApply },
            pendingEntries: pendingEntries ?? { inbox.pendingClaimedFileNames() },
            linkWaiting: { linkOnItsWay || inbox.hasWaitingLink() },
            forgetAppliedExcept: { try subscriber.forget(keeping: $0) },
            subscribe: { try await subscriber.subscribe($0) }
        )
    }

    @Test
    func everyConfirmedSubscriptionIsAppliedOnceInOrder() async throws {
        defer { cleanUp() }
        try confirm(["https://a.example/feed"])
        try confirm(["https://b.example/rss", "https://b.example/atom"])
        let subscriber = Subscriber()
        let applier = applier(subscriber)

        #expect(await applier.apply(fallbackOnFailure: true) == false)
        #expect(await applier.apply(fallbackOnFailure: true) == false)

        #expect(subscriber.calls == [["https://a.example/feed"], ["https://b.example/rss", "https://b.example/atom"]])
        #expect(inbox.claimSubscriptions().isEmpty)
    }

    @Test
    func theMarkersOfEntriesGoneFromTheInboxAreForgottenBeforeSubscribing() async throws {
        defer { cleanUp() }
        try confirm(["https://a.example/feed"])
        try confirm(["https://b.example/feed"])
        let waiting = inbox.claimSubscriptions().map(\.fileName)
        let subscriber = Subscriber()

        _ = await applier(subscriber).apply(fallbackOnFailure: true)

        #expect(subscriber.forgets.count == 1)
        #expect(subscriber.forgets.first.map { Set($0.kept) } == Set(waiting), "only the entries still in the inbox keep theirs")
        #expect(subscriber.forgets.first?.afterCalls == 0, "forgotten before any subscribe")
        #expect(subscriber.entries == waiting, "each subscribe names its entry")
    }

    @Test
    func anEntryThatCannotBeReadNowKeepsItsMarkers() async throws {
        defer { cleanUp() }
        try confirm(["https://a.example/feed"])
        try confirm(["https://b.example/feed"])
        let names = inbox.claimSubscriptions().map(\.fileName)
        let unreadable = try #require(names.last)
        let subscriber = Subscriber()
        let applier = applier(subscriber, readItem: { url in
            if url.lastPathComponent == unreadable { throw CocoaError(.fileReadUnknown) }
            return try Data(contentsOf: url)
        })

        _ = await applier.apply(fallbackOnFailure: true)

        #expect(subscriber.calls == [["https://a.example/feed"]], "only the readable entry is applied")
        #expect(subscriber.forgets.first.map { Set($0.kept) } == Set(names), "the unreadable entry keeps its markers")
    }

    @Test
    func noMarkerIsForgottenWhenTheInboxCannotBeListed() async throws {
        defer { cleanUp() }
        try confirm(["https://a.example/feed"])
        let subscriber = Subscriber()

        _ = await applier(subscriber, pendingEntries: { nil }).apply(fallbackOnFailure: true)

        #expect(subscriber.forgets.isEmpty)
        #expect(subscriber.calls == [["https://a.example/feed"]], "subscribing goes on")
    }

    @Test
    func aFailureToForgetDoesNotStopSubscribing() async throws {
        defer { cleanUp() }
        try confirm(["https://a.example/feed"])
        let subscriber = Subscriber()
        subscriber.forgetFails = true

        _ = await applier(subscriber).apply(fallbackOnFailure: true)

        #expect(subscriber.calls == [["https://a.example/feed"]])
        #expect(inbox.claimSubscriptions().isEmpty)
    }

    @Test
    func aCallDuringARunWaitsForItThenLooksAgainWithoutApplyingTwice() async throws {
        defer { cleanUp() }
        try confirm(["https://a.example/feed"])
        let subscriber = Subscriber()
        subscriber.holdNext = true
        let applier = applier(subscriber)

        let first = Task { await applier.apply(fallbackOnFailure: false) }
        await subscriber.waitUntilHeld()
        // Left by the extension while the first run is subscribing, and a second chance to apply.
        try confirm(["https://b.example/feed"])
        let (queued, queuedContinuation) = AsyncStream<Void>.makeStream()
        applier.onRunQueued = { queuedContinuation.yield() }
        let second = Task { await applier.apply(fallbackOnFailure: true) }
        // The second run's task has started and run up to its wait for the first without yielding.
        for await _ in queued { break }
        #expect(subscriber.calls == [["https://a.example/feed"]], "the second run waits for the first")

        subscriber.release()
        _ = await first.value
        _ = await second.value

        #expect(subscriber.calls == [["https://a.example/feed"], ["https://b.example/feed"]])
        #expect(inbox.claimSubscriptions().isEmpty)
    }

    @Test
    func aFailureWaitsForTheNextChanceWithoutAFallback() async throws {
        defer { cleanUp() }
        try confirm(["https://a.example/feed"])
        let subscriber = Subscriber()
        subscriber.result = false

        #expect(await applier(subscriber).apply(fallbackOnFailure: false) == false)

        #expect(inbox.claimSubscriptions().map(\.urls) == [["https://a.example/feed"]])
        #expect(inbox.claimLatest(holdsLink: { _ in true }) == nil, "no link is written")
    }

    @Test
    func aFailureWithAFallbackBecomesTheNewestLink() async throws {
        defer { cleanUp() }
        try confirm(["https://a.example/feed"], sharedText: "https://a.example/post")
        // A newer link, already shown in the Add feed sheet.
        try inbox.write(text: "https://example.com/newer")
        inbox.markDelivered(try #require(inbox.claimLatest(holdsLink: { _ in true })))
        let subscriber = Subscriber()
        subscriber.result = false

        #expect(await applier(subscriber).apply(fallbackOnFailure: true) == true)

        #expect(inbox.claimSubscriptions().isEmpty)
        let link = try #require(inbox.claimLatest(holdsLink: { _ in true }), "not dropped as older than the delivered link")
        #expect(link.text == "https://a.example/post")
    }

    @Test
    func ofSeveralFailuresOneBecomesALinkAndTheOthersWaitForALaterRun() async throws {
        defer { cleanUp() }
        try confirm(["https://a.example/feed"], sharedText: "https://a.example/post")
        try confirm(["https://b.example/feed"], sharedText: "https://b.example/post")
        let subscriber = Subscriber()
        subscriber.result = false
        let applier = applier(subscriber)

        #expect(await applier.apply(fallbackOnFailure: true) == true)
        #expect(inbox.claimSubscriptions().map(\.urls) == [["https://b.example/feed"]], "the second waits")
        let first = try #require(inbox.claimLatest(holdsLink: { _ in true }))
        #expect(first.text == "https://a.example/post")

        // While the first link has not been taken, the second is still not written back.
        #expect(await applier.apply(fallbackOnFailure: true) == false)
        #expect(inbox.claimSubscriptions().map(\.urls) == [["https://b.example/feed"]])

        inbox.markDelivered(first)
        #expect(await applier.apply(fallbackOnFailure: true) == true)
        #expect(inbox.claimSubscriptions().isEmpty)
        #expect(inbox.claimLatest(holdsLink: { _ in true })?.text == "https://b.example/post")
        #expect(subscriber.calls.count == 4, "the second is tried again on each run")
    }

    @Test
    func aFailureDoesNotReplaceALinkWaitingToBeShown() async throws {
        defer { cleanUp() }
        try inbox.write(text: "https://example.com/sent")
        try confirm(["https://a.example/feed"])
        let subscriber = Subscriber()
        subscriber.result = false

        #expect(await applier(subscriber).apply(fallbackOnFailure: true) == false)

        #expect(inbox.claimSubscriptions().map(\.urls) == [["https://a.example/feed"]])
        #expect(inbox.claimLatest(holdsLink: { _ in true })?.text == "https://example.com/sent")
    }

    @Test
    func aFailureDoesNotReplaceALinkOnItsWayToTheSheet() async throws {
        defer { cleanUp() }
        try confirm(["https://a.example/feed"])
        let subscriber = Subscriber()
        subscriber.result = false

        #expect(await applier(subscriber, linkOnItsWay: true).apply(fallbackOnFailure: true) == false)

        #expect(inbox.claimSubscriptions().map(\.urls) == [["https://a.example/feed"]])
        #expect(inbox.claimLatest(holdsLink: { _ in true }) == nil)
    }

    @Test
    func aFallbackThatCannotBeWrittenLeavesTheSubscriptionWaiting() async throws {
        defer { cleanUp() }
        try confirm(["https://a.example/feed"])
        let subscriber = Subscriber()
        subscriber.result = false
        let applier = applier(subscriber, writeLink: { _ in throw CocoaError(.fileWriteOutOfSpace) })

        #expect(await applier.apply(fallbackOnFailure: true) == false)

        #expect(inbox.claimSubscriptions().map(\.urls) == [["https://a.example/feed"]])
    }

    @Test
    func aRunCancelledWhileSubscribingLeavesTheSubscriptionWaiting() async throws {
        defer { cleanUp() }
        try confirm(["https://a.example/feed"])
        let subscriber = Subscriber()
        subscriber.holdNext = true
        let applier = applier(subscriber)

        let run = Task { await applier.apply(fallbackOnFailure: true) }
        await subscriber.waitUntilHeld()
        run.cancel()
        subscriber.release()
        #expect(await run.value == false)

        #expect(inbox.claimSubscriptions().map(\.urls) == [["https://a.example/feed"]])
        #expect(inbox.claimLatest(holdsLink: { _ in true }) == nil, "a cancelled run writes no fallback")
    }

    @Test
    func aCancelledRunWhoseSubscriberAnswersFalseLeavesTheSubscriptionWaiting() async throws {
        defer { cleanUp() }
        try confirm(["https://a.example/feed"])
        let subscriber = Subscriber()
        subscriber.holdNext = true
        subscriber.answersFalseWhenCancelled = true
        let applier = applier(subscriber)

        let run = Task { await applier.apply(fallbackOnFailure: true) }
        await subscriber.waitUntilHeld()
        run.cancel()
        subscriber.release()
        #expect(await run.value == false)

        #expect(inbox.claimSubscriptions().map(\.urls) == [["https://a.example/feed"]])
        #expect(inbox.claimLatest(holdsLink: { _ in true }) == nil, "a cancelled run writes no fallback")
    }

    @Test
    func nothingIsAppliedBeforeItMayBe() async throws {
        defer { cleanUp() }
        try confirm(["https://a.example/feed"])
        let subscriber = Subscriber()

        #expect(await applier(subscriber, canApply: false).apply(fallbackOnFailure: true) == false)

        #expect(subscriber.calls.isEmpty)
        #expect(subscriber.forgets.isEmpty, "nothing is forgotten either")
        #expect(inbox.claimSubscriptions().map(\.urls) == [["https://a.example/feed"]])
    }
}
