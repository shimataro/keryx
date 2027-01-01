import Foundation
import Testing

/// `SharedLinkInbox` is how a link shared to Keryx gets from the share extension to the app. A share
/// must never be lost — not when the extension writes while the app is claiming, nor when the app
/// ends before Home has shown it — and never shown twice, even when deleting a delivered file fails.
@MainActor
struct SharedLinkInboxTests {
    private let container: URL
    private let defaults: UserDefaults
    private let suiteName: String

    init() throws {
        container = FileManager.default.temporaryDirectory
            .appendingPathComponent("SharedLinkInboxTests-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: container, withIntermediateDirectories: true)
        suiteName = "SharedLinkInboxTests-\(UUID().uuidString)"
        defaults = try #require(UserDefaults(suiteName: suiteName))
    }

    private func inbox(at time: TimeInterval = 1_000) -> SharedLinkInbox {
        var inbox = SharedLinkInbox(container: container, defaults: defaults)
        inbox.now = { Date(timeIntervalSince1970: time) }
        return inbox
    }

    /// Stands in for the app's `extractSharedFeedUrl`, which the inbox is handed: here every share
    /// holds a link but the ones written as `noLink`.
    private static let noLink = "no link, just some words"
    private static func holdsLink(_ text: String) -> Bool { text != noLink }

    private func claimedFiles() -> [String] {
        let dir = inbox().claimedDirectory
        return ((try? FileManager.default.contentsOfDirectory(atPath: dir.path)) ?? []).sorted()
    }

    private func cleanUp() {
        try? FileManager.default.removeItem(at: container)
        defaults.removePersistentDomain(forName: suiteName)
    }

    @Test
    func nothingSharedClaimsNothing() {
        defer { cleanUp() }
        #expect(inbox().claimLatest(holdsLink: Self.holdsLink) == nil)
    }

    @Test
    func aShareIsClaimedAndThenGoneOnceDelivered() throws {
        defer { cleanUp() }
        try inbox().write(text: "https://example.com/post")

        let claim = try #require(inbox().claimLatest(holdsLink: Self.holdsLink))
        #expect(claim.text == "https://example.com/post")
        #expect(claim.fileNames.count == 1)

        inbox().markDelivered(claim)
        #expect(inbox().claimLatest(holdsLink: Self.holdsLink) == nil)
        #expect(claimedFiles().isEmpty)
        #expect(defaults.stringArray(forKey: SharedLinkInbox.processedKey) ?? [] == [])
    }

    @Test
    func theLatestShareWinsAndStandsForTheOlderOnes() throws {
        defer { cleanUp() }
        try inbox(at: 1_000).write(text: "older")
        try inbox(at: 2_000).write(text: "newer")

        let claim = try #require(inbox().claimLatest(holdsLink: Self.holdsLink))
        #expect(claim.text == "newer")
        #expect(claim.fileNames.count == 2)

        inbox().markDelivered(claim)
        #expect(inbox().claimLatest(holdsLink: Self.holdsLink) == nil, "the older share is not shown after the newer one")
    }

    @Test
    func theLaterShareWinsWhenTheClockWasSetBackBetweenThem() throws {
        defer { cleanUp() }
        try inbox(at: 2_000).write(text: "first")
        try inbox(at: 1_000).write(text: "second")

        let claim = try #require(inbox().claimLatest(holdsLink: Self.holdsLink))
        #expect(claim.text == "second")
    }

    @Test
    func sharesAtTheSameTimeAreDecidedTheSameWayEveryTime() throws {
        defer { cleanUp() }
        try inbox(at: 1_000).write(text: "a")
        try inbox(at: 1_000).write(text: "b")

        let first = try #require(inbox().claimLatest(holdsLink: Self.holdsLink))
        let second = try #require(inbox().claimLatest(holdsLink: Self.holdsLink))
        #expect(first == second, "the same share is picked whichever claim asks")
        #expect(first.text == "b")
    }

    @Test
    func aDamagedSequenceFileStillOrdersANewShareAfterTheWaitingOnes() throws {
        defer { cleanUp() }
        let box = inbox()
        try box.write(text: "first")
        try box.write(text: "second")
        try Data("garbage".utf8).write(to: box.sequenceFile)

        try box.write(text: "third")

        #expect(try #require(box.claimLatest(holdsLink: Self.holdsLink)).text == "third")
    }

    @Test
    func theSequenceCarriesOnOnceEverythingWasDelivered() throws {
        defer { cleanUp() }
        try inbox(at: 2_000).write(text: "first")
        inbox().markDelivered(try #require(inbox().claimLatest(holdsLink: Self.holdsLink)))

        try inbox(at: 1_000).write(text: "second")
        try inbox(at: 1_000).write(text: "third")

        #expect(try #require(inbox().claimLatest(holdsLink: Self.holdsLink)).text == "third")
    }

    @Test
    func aClaimNotDeliveredIsClaimedAgainByTheNextLaunch() throws {
        defer { cleanUp() }
        try inbox().write(text: "https://example.com/post")
        _ = try #require(inbox().claimLatest(holdsLink: Self.holdsLink))

        // The app ended before Home took the share: a new process claims it again from Claimed/.
        let again = try #require(inbox().claimLatest(holdsLink: Self.holdsLink))
        #expect(again.text == "https://example.com/post")
    }

    @Test
    func aShareWrittenWhileTheAppClaimsIsNeitherLostNorTakenTwice() throws {
        defer { cleanUp() }
        try inbox(at: 1_000).write(text: "first")
        var claimer = inbox()
        var wroteDuringClaim = false
        // A share lands in Inbox/ just as the app is about to claim the first one.
        claimer.beforeClaim = { _ in
            guard !wroteDuringClaim else { return }
            wroteDuringClaim = true
            try? inbox(at: 2_000).write(text: "second")
        }

        let claim = try #require(claimer.claimLatest(holdsLink: Self.holdsLink))
        claimer.beforeClaim = nil
        inbox().markDelivered(claim)

        #expect(wroteDuringClaim)
        #expect(claim.text == "first", "written after Inbox/ was listed, the second waits for the next claim")
        #expect(claim.fileNames.count == 1)

        let next = try #require(inbox().claimLatest(holdsLink: Self.holdsLink), "the share written meanwhile is not lost")
        #expect(next.text == "second")
        inbox().markDelivered(next)
        #expect(inbox().claimLatest(holdsLink: Self.holdsLink) == nil, "each share is delivered once")
    }

    @Test
    func theSequenceLockIsHeldUntilTheShareIsInTheInbox() throws {
        defer { cleanUp() }
        var writer = inbox()
        let lockPath = writer.sequenceLock.path
        var lockedWhilePublishing: Bool?
        // Another extension process taking its number now must wait until this share is in Inbox/;
        // otherwise it could be renamed, claimed and delivered first with the later number.
        writer.beforePublish = {
            let descriptor = open(lockPath, O_RDWR | O_CLOEXEC)
            defer { close(descriptor) }
            let acquired = flock(descriptor, LOCK_EX | LOCK_NB) == 0
            if acquired { flock(descriptor, LOCK_UN) }
            lockedWhilePublishing = !acquired
        }

        try writer.write(text: "https://example.com/post")

        #expect(lockedWhilePublishing == true)
        let descriptor = open(lockPath, O_RDWR | O_CLOEXEC)
        defer { close(descriptor) }
        #expect(flock(descriptor, LOCK_EX | LOCK_NB) == 0, "released once the share is in place")
    }

    @Test
    func anUnreadableFileIsDroppedAndTheRestStillDelivered() throws {
        defer { cleanUp() }
        let box = inbox()
        try box.write(text: "https://example.com/post")
        try Data("not json".utf8).write(to: box.inboxDirectory.appendingPathComponent("broken.json"))

        let claim = try #require(box.claimLatest(holdsLink: Self.holdsLink))
        #expect(claim.text == "https://example.com/post")
        #expect(!claimedFiles().contains("broken.json"))
    }

    @Test
    func aFileThatFailsToBeReadIsLeftForTheNextClaim() throws {
        defer { cleanUp() }
        try inbox().write(text: "https://example.com/older")
        try inbox().write(text: "https://example.com/newer")
        let newerName = try #require(
            (try FileManager.default.contentsOfDirectory(atPath: inbox().inboxDirectory.path)).first { name in
                let data = try? Data(contentsOf: inbox().inboxDirectory.appendingPathComponent(name))
                return data.map { String(decoding: $0, as: UTF8.self).contains("newer") } ?? false
            }
        )
        var failing = inbox()
        failing.readItem = { url in
            if url.lastPathComponent == newerName { throw CocoaError(.fileReadNoPermission) }
            return try Data(contentsOf: url)
        }

        let claim = try #require(failing.claimLatest(holdsLink: Self.holdsLink))
        #expect(claim.text == "https://example.com/older")
        #expect(!claim.fileNames.contains(newerName))
        #expect(claimedFiles().contains(newerName), "not discarded")
        #expect(!(defaults.stringArray(forKey: SharedLinkInbox.processedKey) ?? []).contains(newerName))

        let next = try #require(inbox().claimLatest(holdsLink: Self.holdsLink))
        #expect(next.text == "https://example.com/newer", "read again by the next claim")
        #expect(next.fileNames.contains(newerName))
    }

    @Test
    func aDeliveredFileThatCannotBeDeletedIsNeverDeliveredAgain() throws {
        defer { cleanUp() }
        try inbox().write(text: "https://example.com/post")
        var failing = inbox()
        failing.removeItem = { _ in throw CocoaError(.fileWriteNoPermission) }

        let claim = try #require(failing.claimLatest(holdsLink: Self.holdsLink))
        failing.markDelivered(claim)
        #expect(claimedFiles().count == 1, "the deletion failed")

        #expect(failing.claimLatest(holdsLink: Self.holdsLink) == nil, "a delivered share is not shown again")
        #expect(inbox().claimLatest(holdsLink: Self.holdsLink) == nil, "the next claim deletes it instead")
        #expect(claimedFiles().isEmpty)
        #expect(defaults.stringArray(forKey: SharedLinkInbox.processedKey) ?? [] == [])
    }

    @Test
    func aShareWithNoLinkIsGotRidOfAtOnce() throws {
        defer { cleanUp() }
        try inbox().write(text: Self.noLink)

        #expect(inbox().claimLatest(holdsLink: Self.holdsLink) == nil)
        #expect(claimedFiles().isEmpty, "nothing is left in the container")
        #expect(defaults.stringArray(forKey: SharedLinkInbox.processedKey) ?? [] == [])
    }

    @Test
    func aLaterShareWithNoLinkDoesNotReplaceOneWithALink() throws {
        defer { cleanUp() }
        try inbox(at: 1_000).write(text: "https://example.com/post")
        try inbox(at: 2_000).write(text: Self.noLink)

        let claim = try #require(inbox().claimLatest(holdsLink: Self.holdsLink))
        #expect(claim.text == "https://example.com/post")
        #expect(claim.fileNames.count == 1)
        inbox().markDelivered(claim)
        #expect(claimedFiles().isEmpty)
    }

    @Test
    func aTemporaryFileIsNeverClaimed() throws {
        defer { cleanUp() }
        let box = inbox()
        try FileManager.default.createDirectory(at: box.inboxDirectory, withIntermediateDirectories: true)
        try Data("{}".utf8).write(to: box.inboxDirectory.appendingPathComponent(".half-written"))

        #expect(box.claimLatest(holdsLink: Self.holdsLink) == nil)
    }

    /// The name of the waiting file in `Inbox/` whose text contains `marker`.
    private func inboxFileName(containing marker: String) throws -> String {
        let dir = inbox().inboxDirectory
        return try #require(
            (try FileManager.default.contentsOfDirectory(atPath: dir.path)).first { name in
                let data = try? Data(contentsOf: dir.appendingPathComponent(name))
                return data.map { String(decoding: $0, as: UTF8.self).contains(marker) } ?? false
            }
        )
    }

    @Test
    func anOlderShareThatFailedToBeReadIsDroppedOnceANewerOneWasDelivered() throws {
        defer { cleanUp() }
        try inbox().write(text: "https://example.com/older")
        try inbox().write(text: "https://example.com/newer")
        let olderName = try inboxFileName(containing: "older")
        var failing = inbox()
        failing.readItem = { url in
            if url.lastPathComponent == olderName { throw CocoaError(.fileReadNoPermission) }
            return try Data(contentsOf: url)
        }

        let claim = try #require(failing.claimLatest(holdsLink: Self.holdsLink))
        #expect(claim.text == "https://example.com/newer")
        failing.markDelivered(claim)
        #expect(claimedFiles() == [olderName], "left for the next claim, as any read failure")

        #expect(inbox().claimLatest(holdsLink: Self.holdsLink) == nil, "not shown after the newer share")
        #expect(claimedFiles().isEmpty, "got rid of")
        #expect(defaults.stringArray(forKey: SharedLinkInbox.processedKey) ?? [] == [])
    }

    @Test
    func aNewShareAfterTheSequenceFileWasLostFollowsTheDeliveredOnes() throws {
        defer { cleanUp() }
        let box = inbox()
        try box.write(text: "https://example.com/first")
        try box.write(text: "https://example.com/second")
        box.markDelivered(try #require(box.claimLatest(holdsLink: Self.holdsLink)))
        #expect(claimedFiles().isEmpty, "nothing waiting holds the delivered numbers")

        for damage in [true, false] {
            if damage {
                try Data("garbage".utf8).write(to: box.sequenceFile)
            } else {
                try FileManager.default.removeItem(at: box.sequenceFile)
            }
            try box.write(text: "https://example.com/new")

            let claim = try #require(box.claimLatest(holdsLink: Self.holdsLink), "damaged: \(damage)")
            #expect(claim.text == "https://example.com/new", "damaged: \(damage)")
            box.markDelivered(claim)
        }
    }

    @Test
    func aDeliveredShareStaysUntilTheContainerMarkCanBeWritten() throws {
        defer { cleanUp() }
        try inbox().write(text: "https://example.com/older")
        try inbox().write(text: "https://example.com/newer")
        let olderName = try inboxFileName(containing: "older")
        let newerName = try inboxFileName(containing: "newer")
        var failing = inbox()
        failing.readItem = { url in
            if url.lastPathComponent == olderName { throw CocoaError(.fileReadNoPermission) }
            return try Data(contentsOf: url)
        }
        // A directory in its place makes writing the container's mark fail.
        let markFile = inbox().deliveredSequenceFile
        try FileManager.default.createDirectory(at: markFile, withIntermediateDirectories: true)

        failing.markDelivered(try #require(failing.claimLatest(holdsLink: Self.holdsLink)))
        #expect(claimedFiles().contains(newerName), "kept: it still holds the delivered number")

        // The sequence file lost too: the kept file is what a new share's number follows.
        try FileManager.default.removeItem(at: inbox().sequenceFile)
        try inbox().write(text: "https://example.com/new")
        let claim = try #require(inbox().claimLatest(holdsLink: Self.holdsLink))
        #expect(claim.text == "https://example.com/new", "the older share is superseded, the new one is not")
        #expect(!claim.fileNames.contains(newerName), "the delivered share is never shown again")
        #expect(!claimedFiles().contains(olderName))
        #expect(claimedFiles().contains(newerName), "still kept while the mark cannot be written")

        try FileManager.default.removeItem(at: markFile)
        inbox().markDelivered(claim)
        #expect(inbox().claimLatest(holdsLink: Self.holdsLink) == nil)
        #expect(claimedFiles().isEmpty, "deleted once the mark covers them")
        #expect(defaults.stringArray(forKey: SharedLinkInbox.processedKey) ?? [] == [])
    }

    // MARK: Confirmed subscriptions

    @Test
    func confirmedSubscriptionsAreClaimedInSequenceOrderAndNeverAsALink() throws {
        defer { cleanUp() }
        try inbox(at: 2_000).write(text: "https://a.example/post", subscribe: ["https://a.example/feed"])
        try inbox(at: 1_000).write(text: "https://b.example/", subscribe: ["https://b.example/rss", "https://b.example/atom"])

        #expect(inbox().claimLatest(holdsLink: Self.holdsLink) == nil, "a confirmed subscription is no link to show")
        let claims = inbox().claimSubscriptions()
        #expect(claims.map(\.urls) == [["https://a.example/feed"], ["https://b.example/rss", "https://b.example/atom"]])
        #expect(claims.map(\.text) == ["https://a.example/post", "https://b.example/"])
        #expect(claims[0].sequence < claims[1].sequence)
        #expect(inbox().claimSubscriptions() == claims, "claimed again until applied")
        #expect(claimedFiles().count == 2)
    }

    @Test
    func aLinkAndAConfirmedSubscriptionEachGoTheirOwnWay() throws {
        defer { cleanUp() }
        try inbox().write(text: "https://example.com/link")
        try inbox().write(text: "https://example.com/post", subscribe: ["https://example.com/feed"])

        let link = try #require(inbox().claimLatest(holdsLink: Self.holdsLink))
        #expect(link.text == "https://example.com/link", "the newer confirmed subscription replaces no link")
        #expect(link.fileNames.count == 1)
        #expect(inbox().claimSubscriptions().map(\.urls) == [["https://example.com/feed"]])
    }

    @Test
    func aConfirmedSubscriptionOlderThanADeliveredLinkIsStillApplied() throws {
        defer { cleanUp() }
        try inbox().write(text: "https://example.com/post", subscribe: ["https://example.com/feed"])
        try inbox().write(text: "https://example.com/link")
        inbox().markDelivered(try #require(inbox().claimLatest(holdsLink: Self.holdsLink)))

        // The claim after the mark went up: a link this old would be dropped as superseded.
        #expect(inbox().claimLatest(holdsLink: Self.holdsLink) == nil)
        #expect(inbox().claimSubscriptions().map(\.urls) == [["https://example.com/feed"]])
    }

    @Test
    func aFileWrittenBeforeConfirmedSubscriptionsExistedReadsAsALink() throws {
        defer { cleanUp() }
        let directory = inbox().inboxDirectory
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let json = #"{"text":"https:\/\/example.com\/old","sequence":1,"sharedAt":0}"#
        try Data(json.utf8).write(to: directory.appendingPathComponent("old.json"))

        #expect(inbox().claimSubscriptions().isEmpty)
        #expect(inbox().claimLatest(holdsLink: Self.holdsLink)?.text == "https://example.com/old")
    }

    @Test
    func theSharesThatMayStillBeAppliedIncludeAnUnreadableOneButNotAnAppliedOne() throws {
        defer { cleanUp() }
        try inbox().write(text: "https://example.com/a", subscribe: ["https://example.com/a.xml"])
        try inbox().write(text: "https://example.com/b", subscribe: ["https://example.com/b.xml"])
        let claims = inbox().claimSubscriptions()
        inbox().markApplied(try #require(claims.first))

        var failing = inbox()
        failing.readItem = { _ in throw CocoaError(.fileReadUnknown) }
        #expect(failing.claimSubscriptions().isEmpty, "nothing can be read")
        #expect(failing.pendingClaimedFileNames() == [claims[1].fileName])
    }

    @Test
    func aLinkIsWaitingUntilItIsDeliveredButASubscriptionNeverIs() throws {
        defer { cleanUp() }
        #expect(!inbox().hasWaitingLink())
        try inbox().write(text: "https://example.com/post", subscribe: ["https://example.com/feed"])
        #expect(!inbox().hasWaitingLink(), "a confirmed subscription is no link")

        try inbox().write(text: "https://example.com/link")
        #expect(inbox().hasWaitingLink(), "before it is claimed")
        let claim = try #require(inbox().claimLatest(holdsLink: Self.holdsLink))
        #expect(inbox().hasWaitingLink(), "claimed, not delivered")

        inbox().markDelivered(claim)
        #expect(!inbox().hasWaitingLink())
    }

    @Test
    func theSharesThatMayStillBeAppliedCannotBeToldWhenTheyCannotBeListed() throws {
        defer { cleanUp() }
        let claimed = inbox().claimedDirectory
        try FileManager.default.createDirectory(at: claimed.deletingLastPathComponent(), withIntermediateDirectories: true)
        try Data().write(to: claimed) // a file where the directory should be

        #expect(inbox().pendingClaimedFileNames() == nil)
    }

    @Test
    func anAppliedSubscriptionIsGoneAndLeavesTheDeliveredMarkAlone() throws {
        defer { cleanUp() }
        try inbox().write(text: "https://example.com/link")
        try inbox().write(text: "https://example.com/post", subscribe: ["https://example.com/feed"])

        inbox().markApplied(try #require(inbox().claimSubscriptions().first))

        #expect(inbox().claimSubscriptions().isEmpty)
        #expect(defaults.string(forKey: SharedLinkInbox.deliveredSequenceKey) == nil, "the mark is not raised")
        #expect(inbox().claimLatest(holdsLink: Self.holdsLink)?.text == "https://example.com/link", "the older link still shows")
    }

    @Test
    func anAppliedSubscriptionThatCannotBeDeletedIsNeverAppliedAgain() throws {
        defer { cleanUp() }
        try inbox().write(text: "https://example.com/post", subscribe: ["https://example.com/feed"])
        var failing = inbox()
        failing.removeItem = { _ in throw CocoaError(.fileWriteNoPermission) }

        failing.markApplied(try #require(failing.claimSubscriptions().first))
        #expect(claimedFiles().count == 1, "the deletion failed")

        #expect(failing.claimSubscriptions().isEmpty, "an applied subscription is not applied again")
        _ = inbox().claimLatest(holdsLink: Self.holdsLink)
        #expect(claimedFiles().isEmpty, "the next claim deletes it instead")
        #expect(defaults.stringArray(forKey: SharedLinkInbox.processedKey) ?? [] == [])
    }
}
