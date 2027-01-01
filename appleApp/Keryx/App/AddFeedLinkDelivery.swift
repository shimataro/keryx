import Foundation

/// Gets a link sent to Keryx to Home's Add feed sheet: a share the extension left in the inbox
/// (`SharedLinkInbox`) or a `feed:` link the app was opened with. Both go through this one slot
/// (`DeliveryAfterStart`), so the link handed to the SDK never depends on which of two tasks resumed
/// first once the start finished.
///
/// Which link wins, whatever order they arrive in:
/// - A `feed:` link wins over a share claimed while the app is in front the same time. Opening the link
///   is what brought the app to the front; every share claimed then was made before, in another app.
///   The order of `onOpenURL` and the activation that claims the inbox is not defined, so "the same
///   time" runs from one `leftFront` to the next, never from the activation.
/// - Otherwise the latest wins: a new share claimed after the app has been away again is newer than a
///   `feed:` link opened before.
/// - A `feed:` link that names no feed (`feedSchemeUrl` finds none, as the SDK would) changes nothing:
///   it neither takes priority over a share nor sets one aside, since it would hand Home nothing.
/// - A share claimed again with nothing new in it changes nothing. The inbox returns the same
///   undelivered share on every activation until it is marked delivered, so such a claim is neither
///   handed to the SDK again nor taken for newer than a `feed:` link.
/// - A share older than one already held (by sequence) changes nothing. The inbox can return an older
///   share whose read failed before, once it reads, after a newer one was claimed; it stays undelivered
///   in the inbox, and the delivered mark the newer one raises once the sheet takes it supersedes it.
///
/// A share is marked delivered in the inbox only once Home's sheet has taken a link (`linkTaken`) —
/// itself, or the link that replaced it — so a share still held back (behind Setup, say) when the app
/// ends is shown by the next launch instead of being lost. A share set aside for a `feed:` link the
/// sheet has already taken is marked delivered at once.
@MainActor
final class AddFeedLinkDelivery {
    enum Link: Equatable {
        case share(SharedLinkInbox.Claim)
        case feedLink(String)
    }

    private let markDelivered: (SharedLinkInbox.Claim) -> Void
    private let holdsFeedLink: (String) -> Bool
    /// Readable so tests can await a hand-over already under way (`slot.task`).
    private(set) var slot: DeliveryAfterStart<Link>!
    /// Counts the times the app has left the front.
    private var timesLeftFront = 0
    /// `timesLeftFront` when the latest `feed:` link arrived.
    private var feedLinkArrivedAt: Int?
    /// Shares handed over or set aside, to mark delivered once the sheet takes a link.
    private var sharesAwaitingSheet: [SharedLinkInbox.Claim] = []
    /// Whether a link has been handed to the SDK and the sheet has not taken it yet.
    private var handedOverUntaken = false

    /// - Parameters:
    ///   - started: Waits for the start; `false` when it failed.
    ///   - hand: Hands a link to the SDK (`AddFeedRequests`).
    ///   - markDelivered: Marks a share delivered in the inbox.
    ///   - holdsFeedLink: Whether a `feed:` link names a feed the SDK would open (the counterpart of
    ///     `SharedLinkInbox.claimLatest(holdsLink:)`).
    init(
        started: @escaping () async -> Bool,
        hand: @escaping (Link) -> Void,
        markDelivered: @escaping (SharedLinkInbox.Claim) -> Void,
        holdsFeedLink: @escaping (String) -> Bool
    ) {
        self.markDelivered = markDelivered
        self.holdsFeedLink = holdsFeedLink
        slot = DeliveryAfterStart(started: started) { [unowned self] link in
            if case .share(let claim) = link { sharesAwaitingSheet.append(claim) }
            handedOverUntaken = true
            hand(link)
        }
    }

    /// Whether a link is on its way to the sheet: waiting for the start, or handed to the SDK and not
    /// taken by the sheet yet. A link offered now would replace it.
    var holdsUntakenLink: Bool { slot.waiting != nil || handedOverUntaken }

    /// The app has left the front: what arrives from now on is newer than any `feed:` link so far.
    func leftFront() {
        timesLeftFront += 1
    }

    func offer(_ link: Link) {
        switch link {
        case .feedLink(let url):
            // Before anything changes: a link naming no feed must not hide a share.
            guard holdsFeedLink(url) else { return }
            feedLinkArrivedAt = timesLeftFront
            if case .share(let claim) = slot.waiting { setAside(claim) }
        case .share(let claim):
            if claim.fileNames.isSubset(of: knownShareFileNames) { return }
            // Skipped, not set aside: marking it delivered here would hide nothing, but holding it
            // would let it replace the newer share in the SDK.
            if let highest = highestHeldShareSequence, claim.sequence < highest { return }
            if feedLinkArrivedAt == timesLeftFront {
                setAside(claim)
                return
            }
        }
        slot.offer(link)
    }

    /// Home's sheet has taken the link handed to the SDK.
    func linkTaken() {
        handedOverUntaken = false
        let shares = sharesAwaitingSheet
        sharesAwaitingSheet = []
        shares.forEach(markDelivered)
    }

    /// The files of every share this delivery already holds: handed over or set aside and not yet
    /// delivered, or waiting for the start. A claim made of these alone holds no new share.
    private var knownShareFileNames: Set<String> {
        var names = Set(sharesAwaitingSheet.flatMap(\.fileNames))
        if case .share(let claim) = slot.waiting { names.formUnion(claim.fileNames) }
        return names
    }

    /// The highest sequence among the shares this delivery holds (`knownShareFileNames`' shares), or
    /// `nil` when it holds none.
    private var highestHeldShareSequence: UInt64? {
        var sequences = sharesAwaitingSheet.map(\.sequence)
        if case .share(let claim) = slot.waiting { sequences.append(claim.sequence) }
        return sequences.max()
    }

    /// A share a `feed:` link replaces: delivered along with it — now, if the sheet has taken that link
    /// already.
    private func setAside(_ claim: SharedLinkInbox.Claim) {
        if slot.waiting == nil && !handedOverUntaken {
            markDelivered(claim)
        } else {
            sharesAwaitingSheet.append(claim)
        }
    }
}
