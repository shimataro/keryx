import Testing

@MainActor
struct StartupGateTests {
    private typealias Gate = StartupGate<String, Int>

    /// Runs `body` as a task and returns once its wait is registered on `gate` — so what the test does
    /// next meets a queued waiter, never the shortcut for a start that already happened.
    private func waiting(
        on gate: Gate,
        _ body: @escaping @MainActor () async -> String?
    ) async -> Task<String?, Never> {
        let registered = gate.waiterCount
        let task = Task { await body() }
        while gate.waiterCount == registered { await Task.yield() }
        return task
    }

    @Test func aRequestMadeBeforeTheStartIsDeliveredOnceStarted() async {
        let gate = Gate()
        let first = await waiting(on: gate) { await gate.value() }
        let second = await waiting(on: gate) { await gate.valueUnlessFailed() }
        gate.started("sdk")
        #expect(await first.value == "sdk")
        #expect(await second.value == "sdk")
    }

    @Test func aRequestMadeAfterTheStartIsDeliveredAtOnce() async {
        let gate = Gate()
        gate.started("sdk")
        #expect(await gate.value() == "sdk")
        #expect(await gate.valueUnlessFailed() == "sdk")
    }

    /// Not in which order: a resumed task goes through the global executor before it is back on the main
    /// actor, so tasks resumed in turn can get there in another order.
    @Test func everyWaitingRequestIsDeliveredExactlyOnce() async {
        let gate = Gate()
        var delivered: [Int] = []
        var tasks: [Task<String?, Never>] = []
        for index in 0..<5 {
            tasks.append(await waiting(on: gate) {
                let value = await gate.value()
                delivered.append(index)
                return value
            })
        }
        gate.started("sdk")
        for task in tasks { #expect(await task.value == "sdk") }
        #expect(delivered.sorted() == [0, 1, 2, 3, 4])
    }

    @Test func aFailureEndsOnlyTheWaitThatDoesNotOutlastIt() async {
        let gate = Gate()
        let opened = await waiting(on: gate) { await gate.value() }
        let background = await waiting(on: gate) { await gate.valueUnlessFailed() }
        gate.failed(1)
        #expect(await background.value == nil)
        #expect(await gate.valueUnlessFailed() == nil)

        #expect(gate.retry())
        gate.started("sdk")
        #expect(await opened.value == "sdk")
    }

    @Test func aRequestMadeAfterAFailureWaitsForTheRetry() async {
        let gate = Gate()
        gate.failed(1)
        let opened = await waiting(on: gate) { await gate.value() }
        #expect(gate.retry())
        gate.started("sdk")
        #expect(await opened.value == "sdk")
    }

    @Test func onlyAFailedStartIsRetried() {
        let gate = Gate()
        #expect(!gate.retry())
        gate.failed(1)
        #expect(gate.retry())
        #expect(!gate.retry())
        gate.started("sdk")
        #expect(!gate.retry())
    }

    @Test func cancellingAWaitEndsItAndLeavesTheOthers() async {
        let gate = Gate()
        let cancelled = await waiting(on: gate) { await gate.value() }
        let other = await waiting(on: gate) { await gate.value() }
        cancelled.cancel()
        #expect(await cancelled.value == nil)
        gate.started("sdk")
        #expect(await other.value == "sdk")
    }

    /// The cancellation handler runs before there is anything to cancel: the wait must still end.
    @Test func aWaitStartedByACancelledTaskEnds() async {
        let gate = Gate()
        let task = Task {
            while !Task.isCancelled { await Task.yield() }
            return await gate.value()
        }
        task.cancel()
        #expect(await task.value == nil)
    }

    /// Cancelled in the same turn as the start: the wait is resumed exactly once, and with nothing — its
    /// caller has given up.
    @Test func aCancellationRacingTheStartResumesTheWaitOnceWithNothing() async {
        let gate = Gate()
        let task = await waiting(on: gate) { await gate.value() }
        task.cancel()
        gate.started("sdk")
        #expect(await task.value == nil)
        for _ in 0..<10 { await Task.yield() }
    }

    /// A cancelled task asking after the start gets nothing either, rather than the started value.
    @Test func aCancelledTaskGetsNothingFromAStartedGate() async {
        let gate = Gate()
        gate.started("sdk")
        let task = Task {
            while !Task.isCancelled { await Task.yield() }
            return await gate.value()
        }
        task.cancel()
        #expect(await task.value == nil)
    }
}
