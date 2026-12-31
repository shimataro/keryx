import Foundation
import Testing

/// Drives an `AddFeedLinkDelivery` with a start the test holds back and releases, so every
/// interleaving is forced rather than left to which task resumes first.
@MainActor
private final class Harness {
    /// A `feed:` link naming no feed: the only one the harness's `holdsFeedLink` rejects.
    static let linkNamingNoFeed = "feed:file:///tmp/x"

    private(set) var handed: [AddFeedLinkDelivery.Link] = []
    private(set) var delivered: [SharedLinkInbox.Claim] = []
    private var startResult: Bool?
    private var startWaiters: [CheckedContinuation<Bool, Never>] = []
    private var handWaiter: CheckedContinuation<Void, Never>?

    lazy var delivery = AddFeedLinkDelivery(
        started: { [unowned self] in await waitForStart() },
        hand: { [unowned self] link in
            handed.append(link)
            handWaiter?.resume()
            handWaiter = nil
        },
        markDelivered: { [unowned self] claim in delivered.append(claim) },
        holdsFeedLink: { $0 != Harness.linkNamingNoFeed }
    )

    private func waitForStart() async -> Bool {
        if let startResult { return startResult }
        return await withCheckedContinuation { startWaiters.append($0) }
    }

    /// Finishes the start and waits until the delivery has handed `count` links in all.
    func start(thenWaitForHandedCount count: Int) async {
        startResult = true
        let waiters = startWaiters
        startWaiters = []
        waiters.forEach { $0.resume(returning: true) }
        await waitForHanded(count: count)
    }

    /// Waits for any delivery task already started to finish, so a link that should not be handed
    /// would have been by the time the test looks. Returns at once when none is running.
    func waitUntilIdle() async {
        await delivery.slot.task?.value
    }

    func waitForHanded(count: Int) async {
        while handed.count < count {
            await withCheckedContinuation { handWaiter = $0 }
        }
    }
}

@MainActor
struct AddFeedLinkDeliveryTests {
    private let share = SharedLinkInbox.Claim(text: "https://example.com/post", fileNames: ["1.json"], sequence: 1)
    private let feedLink = "feed://example.com/rss"

    @Test
    func aFeedLinkWinsOverAShareClaimedTheSameTimeWhicheverArrivesFirst() async {
        for shareFirst in [true, false] {
            let harness = Harness()
            if shareFirst {
                harness.delivery.offer(.share(share))
                harness.delivery.offer(.feedLink(feedLink))
            } else {
                harness.delivery.offer(.feedLink(feedLink))
                harness.delivery.offer(.share(share))
            }

            await harness.start(thenWaitForHandedCount: 1)

            #expect(harness.handed == [.feedLink(feedLink)], "share first: \(shareFirst)")
            #expect(harness.delivered.isEmpty, "not before the sheet has taken the link")
            harness.delivery.linkTaken()
            #expect(harness.delivered == [share], "the share the link replaced is delivered with it")
        }
    }

    @Test
    func aShareClaimedOnceTheAppHasBeenAwayReplacesAnEarlierFeedLink() async {
        let harness = Harness()
        harness.delivery.offer(.feedLink(feedLink))
        await harness.start(thenWaitForHandedCount: 1)

        harness.delivery.leftFront()
        harness.delivery.offer(.share(share))
        await harness.waitForHanded(count: 2)

        #expect(harness.handed == [.feedLink(feedLink), .share(share)])
    }

    @Test
    func aShareIsMarkedDeliveredOnlyOnceTheSheetHasTakenIt() async {
        let harness = Harness()
        harness.delivery.offer(.share(share))
        await harness.start(thenWaitForHandedCount: 1)

        // Held back (behind Setup, say): the next launch claims it again.
        #expect(harness.handed == [.share(share)])
        #expect(harness.delivered.isEmpty)

        harness.delivery.linkTaken()
        #expect(harness.delivered == [share])
        harness.delivery.linkTaken()
        #expect(harness.delivered == [share], "delivered once")
    }

    @Test
    func aShareSetAsideForAFeedLinkTheSheetHasTakenIsDeliveredAtOnce() async {
        let harness = Harness()
        harness.delivery.offer(.feedLink(feedLink))
        await harness.start(thenWaitForHandedCount: 1)
        harness.delivery.linkTaken()

        harness.delivery.offer(.share(share))

        #expect(harness.handed == [.feedLink(feedLink)], "the feed link opened this time still wins")
        #expect(harness.delivered == [share], "nothing else will take it")
    }

    @Test
    func aShareSetAsideForAFeedLinkStillWaitingIsDeliveredWithIt() async {
        let harness = Harness()
        harness.delivery.offer(.feedLink(feedLink))
        await harness.start(thenWaitForHandedCount: 1)

        harness.delivery.offer(.share(share))
        #expect(harness.delivered.isEmpty, "the feed link has not been taken yet")

        harness.delivery.linkTaken()
        #expect(harness.delivered == [share])
    }

    @Test
    func onlyTheLatestLinkWaitingForTheStartIsHanded() async {
        let harness = Harness()
        let newer = SharedLinkInbox.Claim(text: "https://example.com/newer", fileNames: ["1.json", "2.json"], sequence: 2)
        harness.delivery.offer(.share(share))
        harness.delivery.leftFront()
        harness.delivery.offer(.share(newer))

        await harness.start(thenWaitForHandedCount: 1)

        #expect(harness.handed == [.share(newer)])
    }

    @Test
    func aShareClaimedAgainWithNothingNewDoesNotReplaceANewerFeedLink() async {
        let harness = Harness()
        harness.delivery.offer(.share(share))
        await harness.start(thenWaitForHandedCount: 1)

        harness.delivery.leftFront()
        harness.delivery.offer(.feedLink(feedLink))
        await harness.waitForHanded(count: 2)

        // The next activation claims the same undelivered share again.
        harness.delivery.leftFront()
        harness.delivery.offer(.share(share))
        await harness.waitUntilIdle()

        #expect(harness.handed == [.share(share), .feedLink(feedLink)], "the feed link stays the latest")
        harness.delivery.linkTaken()
        #expect(harness.delivered == [share], "delivered once, with the link the sheet took")
    }

    @Test
    func aShareClaimedAgainWithANewShareInItIsHanded() async {
        let harness = Harness()
        harness.delivery.offer(.share(share))
        await harness.start(thenWaitForHandedCount: 1)
        harness.delivery.leftFront()
        harness.delivery.offer(.feedLink(feedLink))
        await harness.waitForHanded(count: 2)
        harness.delivery.leftFront()
        harness.delivery.offer(.share(share))

        let newer = SharedLinkInbox.Claim(text: "https://example.com/newer", fileNames: ["1.json", "2.json"], sequence: 2)
        harness.delivery.leftFront()
        harness.delivery.offer(.share(newer))
        await harness.waitForHanded(count: 3)

        #expect(harness.handed == [.share(share), .feedLink(feedLink), .share(newer)])
    }

    @Test
    func aFeedLinkNamingNoFeedDoesNotSetAsideAShareWaitingForTheStart() async {
        let harness = Harness()
        harness.delivery.offer(.share(share))
        harness.delivery.offer(.feedLink(Harness.linkNamingNoFeed))

        await harness.start(thenWaitForHandedCount: 1)
        await harness.waitUntilIdle()

        #expect(harness.handed == [.share(share)])
        #expect(harness.delivered.isEmpty, "nothing set aside")
        harness.delivery.linkTaken()
        #expect(harness.delivered == [share])
    }

    @Test
    func aFeedLinkNamingNoFeedDoesNotTakePriorityOverAShareClaimedTheSameTime() async {
        let harness = Harness()
        await harness.start(thenWaitForHandedCount: 0)

        harness.delivery.offer(.feedLink(Harness.linkNamingNoFeed))
        harness.delivery.offer(.share(share))
        await harness.waitForHanded(count: 1)
        await harness.waitUntilIdle()

        #expect(harness.handed == [.share(share)], "the share is handed, not set aside")
        #expect(harness.delivered.isEmpty)
    }

    @Test
    func aFeedLinkNamingNoFeedIsNeverHandedNorCountedAsHanded() async {
        let harness = Harness()
        await harness.start(thenWaitForHandedCount: 0)

        harness.delivery.offer(.feedLink(Harness.linkNamingNoFeed))
        await harness.waitUntilIdle()
        #expect(harness.handed.isEmpty)

        harness.delivery.offer(.feedLink(feedLink))
        await harness.waitForHanded(count: 1)
        // A share in the same front period is set aside for the valid link, still untaken.
        harness.delivery.offer(.share(share))
        #expect(harness.delivered.isEmpty, "the valid link has not been taken yet")
        harness.delivery.linkTaken()
        #expect(harness.handed == [.feedLink(feedLink)])
        #expect(harness.delivered == [share])
    }

    @Test
    func anOlderShareClaimedAfterANewerOneWasHandedChangesNothing() async {
        let harness = Harness()
        let older = SharedLinkInbox.Claim(text: "https://example.com/a", fileNames: ["a.json"], sequence: 1)
        let newer = SharedLinkInbox.Claim(text: "https://example.com/b", fileNames: ["b.json"], sequence: 2)
        harness.delivery.offer(.share(newer))
        await harness.start(thenWaitForHandedCount: 1)

        // The older share's read failed before; it reads now.
        harness.delivery.offer(.share(older))
        await harness.waitUntilIdle()

        #expect(harness.handed == [.share(newer)], "the newer share stays in the SDK")
        #expect(harness.delivered.isEmpty)
        harness.delivery.linkTaken()
        #expect(harness.delivered == [newer], "the older one is left for the delivered mark to supersede")
    }

    @Test
    func anOlderShareClaimedAfterANewerOneWaitingForTheStartChangesNothing() async {
        let harness = Harness()
        let older = SharedLinkInbox.Claim(text: "https://example.com/a", fileNames: ["a.json"], sequence: 1)
        let newer = SharedLinkInbox.Claim(text: "https://example.com/b", fileNames: ["b.json"], sequence: 2)
        harness.delivery.offer(.share(newer))
        harness.delivery.offer(.share(older))

        await harness.start(thenWaitForHandedCount: 1)
        await harness.waitUntilIdle()

        #expect(harness.handed == [.share(newer)])
        harness.delivery.linkTaken()
        #expect(harness.delivered == [newer])
    }
}
