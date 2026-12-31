import Foundation

/// Holds the latest value that arrived before the SDK could take it, and hands it over once the start
/// has finished: what an opened `.opml` file and a link for the Add feed sheet both need.
///
/// One slot and one waiting task: a value offered while the task waits replaces the one waiting, so only
/// the latest is delivered, and every value goes through the same task — two values can never be
/// delivered in the order their tasks happened to resume. A start that fails delivers nothing.
@MainActor
final class DeliveryAfterStart<Value> {
    /// Waits for the start; `false` when it failed.
    private let started: () async -> Bool
    private let deliver: (Value) -> Void
    /// The task waiting for the start, `nil` when none is. Readable so tests can await its end.
    private(set) var task: Task<Void, Never>?

    /// The value waiting for the start. Set to `nil` to drop it.
    var waiting: Value?

    init(started: @escaping () async -> Bool, deliver: @escaping (Value) -> Void) {
        self.started = started
        self.deliver = deliver
    }

    /// Waits `value` for the start, replacing any value still waiting.
    func offer(_ value: Value) {
        waiting = value
        guard task == nil else { return }
        task = Task {
            let ok = await started()
            task = nil
            guard ok, let value = waiting else { return }
            waiting = nil
            deliver(value)
        }
    }
}
