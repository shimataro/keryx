import Foundation
import os

/// Subscribes to the feeds the user confirmed in the share extension (`SharedLinkInbox`'s confirmed
/// subscriptions), at the app's next chance: when it comes to the front, when the extension tells a
/// running app (a Darwin notification), when Setup is done, and in the iOS background refresh.
///
/// Runs are serial: a call made while one runs waits for it, then claims again from the start, so no
/// confirmed subscription is applied twice at once, and none left by the extension meanwhile is missed.
/// Nothing is applied while `canApply` says no (Setup not done, or the SDK failed to start): what waits
/// stays in the inbox.
///
/// A confirmed subscription is marked applied only once subscribing it has finished. One that fails is
/// either left for the next chance, or (`fallbackOnFailure`) written back as a link, with a new sequence
/// so that it is the latest share rather than one a delivered link supersedes, and the Add feed dialog
/// shows it and why it fails. Should the app end between subscribing and marking it applied, the next
/// run applies it again, but the SDK skips every feed that entry has already subscribed: each one it
/// subscribes leaves a marker in the same database transaction (`SharedSubscriptions`), so a feed
/// unsubscribed in between, here or on another device, stays unsubscribed. The markers of entries no
/// longer in the inbox are forgotten at the start of each run.
///
/// Foundation only, with the SDK behind closures, so the tests drive it with no KeryxShared.
@MainActor
final class SharedSubscriptionApplier {
    private let claim: () -> [SharedLinkInbox.SubscriptionClaim]
    private let markApplied: (SharedLinkInbox.SubscriptionClaim) -> Void
    private let writeLink: (String) throws -> Void
    private let canApply: () async -> Bool
    private let pendingEntries: () -> [String]?
    private let linkWaiting: () -> Bool
    private let forgetAppliedExcept: ([String]) async throws -> Void
    private let subscribe: (SharedLinkInbox.SubscriptionClaim) async throws -> Bool
    /// The last run started, which the next one waits for.
    private var tail: Task<Bool, Never>?

    /// Called by each run's task as it starts, before it waits for the run ahead of it: lets a test
    /// force a second call to be queued behind one under way.
    var onRunQueued: (() -> Void)?

    private static let logger = Logger(subsystem: "works.merc.keryx", category: "SharedSubscriptionApplier")

    /// - Parameters:
    ///   - canApply: Whether subscriptions may be applied now: the SDK has started and Setup is done.
    ///   - pendingEntries: The names of every entry that may still be applied, including one whose file
    ///     cannot be read now; `nil` when they cannot be listed, which keeps every marker for this run.
    ///   - linkWaiting: Whether a link is waiting to be shown, which a failed subscription written back
    ///     as a link would replace (only the latest link is shown): it is then left for a later run.
    ///   - forgetAppliedExcept: Forgets which feeds the entries other than those named subscribed: they
    ///     are gone from the inbox. A failure is logged and the run goes on; the next run tries again.
    ///   - subscribe: Subscribes to the entry's feeds, skipping those it has already subscribed; `true`
    ///     when every one is subscribed. Throws when cancelled (or the SDK failed), which leaves the
    ///     subscription for the next run; a `false` answered while the run is cancelled does the same.
    init(
        claim: @escaping () -> [SharedLinkInbox.SubscriptionClaim],
        markApplied: @escaping (SharedLinkInbox.SubscriptionClaim) -> Void,
        writeLink: @escaping (String) throws -> Void,
        canApply: @escaping () async -> Bool,
        pendingEntries: @escaping () -> [String]?,
        linkWaiting: @escaping () -> Bool,
        forgetAppliedExcept: @escaping ([String]) async throws -> Void,
        subscribe: @escaping (SharedLinkInbox.SubscriptionClaim) async throws -> Bool
    ) {
        self.claim = claim
        self.pendingEntries = pendingEntries
        self.linkWaiting = linkWaiting
        self.markApplied = markApplied
        self.writeLink = writeLink
        self.canApply = canApply
        self.forgetAppliedExcept = forgetAppliedExcept
        self.subscribe = subscribe
    }

    convenience init(
        inbox: SharedLinkInbox,
        canApply: @escaping () async -> Bool,
        linkOnItsWay: @escaping () -> Bool,
        forgetAppliedExcept: @escaping ([String]) async throws -> Void,
        subscribe: @escaping (SharedLinkInbox.SubscriptionClaim) async throws -> Bool
    ) {
        self.init(
            claim: { inbox.claimSubscriptions() },
            markApplied: { inbox.markApplied($0) },
            writeLink: { try inbox.write(text: $0) },
            canApply: canApply,
            pendingEntries: { inbox.pendingClaimedFileNames() },
            linkWaiting: { linkOnItsWay() || inbox.hasWaitingLink() },
            forgetAppliedExcept: forgetAppliedExcept,
            subscribe: subscribe
        )
    }

    /// Applies every confirmed subscription waiting, after any run already under way.
    ///
    /// - Parameter fallbackOnFailure: Whether one that fails is written back as a link for the Add feed
    ///   dialog, rather than left for the next run.
    /// - Returns: Whether a link was written back, which the Add feed dialog can now be opened with.
    @discardableResult
    func apply(fallbackOnFailure: Bool) async -> Bool {
        let previous = tail
        let run = Task { @MainActor [weak self] in
            self?.onRunQueued?()
            _ = await previous?.value
            guard let self, !Task.isCancelled else { return false }
            return await self.runOnce(fallbackOnFailure: fallbackOnFailure)
        }
        tail = run
        return await withTaskCancellationHandler {
            await run.value
        } onCancel: {
            run.cancel()
        }
    }

    private func runOnce(fallbackOnFailure: Bool) async -> Bool {
        guard await canApply() else { return false }
        var wroteLink = false
        let subscriptions = claim()
        // Listed after the claim, so the files it claimed are in; an entry that could not be read keeps
        // its markers, since it may yet be applied.
        if let pending = pendingEntries() {
            do {
                try await forgetAppliedExcept(pending)
            } catch {
                // Best effort: the markers stay until the next run, and subscribing goes on regardless.
                Self.logger.warning("Could not forget the feeds of applied shares: \(error.localizedDescription, privacy: .public)")
            }
        }
        for subscription in subscriptions {
            guard !Task.isCancelled else { break }
            let subscribed: Bool
            do {
                subscribed = try await subscribe(subscription)
            } catch {
                // Cancelled, say: left for the next run.
                break
            }
            if subscribed {
                markApplied(subscription)
                continue
            }
            // A subscriber may answer `false` rather than throw when cancelled (the SDK it waits for
            // gives no answer to a cancelled caller): that is no failure, and is left for the next run.
            guard !Task.isCancelled else { break }
            // Written back only with no link waiting, which it would replace: of several failures,
            // one shows now and the others wait for a later run, where they are tried again.
            guard fallbackOnFailure, !linkWaiting() else { continue }
            do {
                try writeLink(subscription.text)
            } catch {
                Self.logger.error("Could not leave a failed subscription as a link: \(error.localizedDescription, privacy: .public)")
                continue
            }
            markApplied(subscription)
            wroteLink = true
        }
        return wroteLink
    }
}
