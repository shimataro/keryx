/// Where the one startup of the shared code stands, and who is waiting for it. The database is
/// opened (and migrated) in the background, so anything that arrives meanwhile — an opened `.opml`,
/// a background refresh — waits here instead of being dropped.
///
/// Knows nothing about what is started (`Started` is the SDK in the app), so it can be tested without it.
@MainActor
final class StartupGate<Started, Failure> {
    enum State {
        case starting
        case started(Started)
        case failed(Failure)
    }

    private struct Waiter {
        /// Whether the waiter keeps waiting for a retry when a start fails.
        let outlastsFailure: Bool
        /// Resumed with whether the start succeeded; the waiter then reads the value from `state`.
        let continuation: CheckedContinuation<Bool, Never>
    }

    private(set) var state: State = .starting
    private var waiters: [(id: Int, waiter: Waiter)] = []
    private var nextId = 0

    /// How many waits are registered and not yet resumed — for tests, to know a wait has been queued
    /// before they start, fail or cancel it.
    var waiterCount: Int { waiters.count }

    func started(_ value: Started) {
        state = .started(value)
        resume { _ in true }
    }

    func failed(_ failure: Failure) {
        state = .failed(failure)
        resume { !$0.outlastsFailure }
    }

    /// Returns to waiting for another attempt. `false`, changing nothing, unless the last one failed.
    func retry() -> Bool {
        guard case .failed = state else { return false }
        state = .starting
        return true
    }

    /// The started value, waiting for it however many failed attempts come first — `nil` only when the
    /// calling task is cancelled, which ends the wait and leaves the startup itself alone.
    func value() async -> Started? { await wait(outlastsFailure: true) }

    /// Like `value()`, but also `nil` as soon as the startup has failed: for work that nobody is there
    /// to press "Try again" for.
    func valueUnlessFailed() async -> Started? { await wait(outlastsFailure: false) }

    private func wait(outlastsFailure: Bool) async -> Started? {
        // A cancelled caller gets nothing, whatever the state: it has stopped waiting.
        guard !Task.isCancelled else { return nil }
        switch state {
        case .started(let value): return value
        case .failed where !outlastsFailure: return nil
        case .starting, .failed: break
        }
        let id = nextId
        nextId += 1
        let isStarted = await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                // Cancelled already: the handler below may have run before this waiter was registered,
                // and would then never find it.
                guard !Task.isCancelled else { return continuation.resume(returning: false) }
                waiters.append((id, Waiter(outlastsFailure: outlastsFailure, continuation: continuation)))
            }
        } onCancel: {
            Task { @MainActor in self.cancel(id) }
        }
        // `started` is final, so it still holds however much later this runs. A start that resumed the
        // wait in the same turn as its cancellation (whose handler had not run yet) is not delivered
        // either: the caller has given up on it.
        guard isStarted, !Task.isCancelled, case .started(let value) = state else { return nil }
        return value
    }

    private var isStarted: Bool {
        if case .started = state { true } else { false }
    }

    private func cancel(_ id: Int) {
        guard let index = waiters.firstIndex(where: { $0.id == id }) else { return }
        waiters.remove(at: index).waiter.continuation.resume(returning: false)
    }

    /// Resumes every waiter `isDone` selects. Which of them runs first is not guaranteed: a resumed task
    /// goes through the global executor before it is back on the main actor, whatever the order here.
    private func resume(where isDone: (Waiter) -> Bool) {
        let done = waiters.filter { isDone($0.waiter) }
        waiters.removeAll { isDone($0.waiter) }
        for entry in done { entry.waiter.continuation.resume(returning: isStarted) }
    }
}
