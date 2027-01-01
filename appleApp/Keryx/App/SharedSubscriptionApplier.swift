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
/// run subscribes it again, which changes nothing for a feed still subscribed (see
/// `docs/known-issues.md` for an unsubscribe synced in between).
///
/// Foundation only, with the SDK behind closures, so the tests drive it with no KeryxShared.
@MainActor
final class SharedSubscriptionApplier {
    private let claim: () -> [SharedLinkInbox.SubscriptionClaim]
    private let markApplied: (SharedLinkInbox.SubscriptionClaim) -> Void
    private let writeLink: (String) throws -> Void
    private let canApply: () async -> Bool
    private let subscribe: ([String]) async throws -> Bool
    /// The last run started, which the next one waits for.
    private var tail: Task<Bool, Never>?

    private static let logger = Logger(subsystem: "works.merc.keryx", category: "SharedSubscriptionApplier")

    /// - Parameters:
    ///   - canApply: Whether subscriptions may be applied now: the SDK has started and Setup is done.
    ///   - subscribe: Subscribes to the feeds; `true` when every one was subscribed. Throws when
    ///     cancelled (or the SDK failed), which leaves the subscription for the next run.
    init(
        claim: @escaping () -> [SharedLinkInbox.SubscriptionClaim],
        markApplied: @escaping (SharedLinkInbox.SubscriptionClaim) -> Void,
        writeLink: @escaping (String) throws -> Void,
        canApply: @escaping () async -> Bool,
        subscribe: @escaping ([String]) async throws -> Bool
    ) {
        self.claim = claim
        self.markApplied = markApplied
        self.writeLink = writeLink
        self.canApply = canApply
        self.subscribe = subscribe
    }

    convenience init(
        inbox: SharedLinkInbox,
        canApply: @escaping () async -> Bool,
        subscribe: @escaping ([String]) async throws -> Bool
    ) {
        self.init(
            claim: { inbox.claimSubscriptions() },
            markApplied: { inbox.markApplied($0) },
            writeLink: { try inbox.write(text: $0) },
            canApply: canApply,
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
        for subscription in claim() {
            guard !Task.isCancelled else { break }
            let subscribed: Bool
            do {
                subscribed = try await subscribe(subscription.urls)
            } catch {
                // Cancelled, say: left for the next run.
                break
            }
            if subscribed {
                markApplied(subscription)
                continue
            }
            guard fallbackOnFailure else { continue }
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
