import Testing

@MainActor
struct StartupGateTests {
    private typealias Gate = StartupGate<String, Int>

    /// Runs `body` as a task and returns once it is registered as a waiter — every step happens on the
    /// main actor, so after enough yields the task has run up to its suspension.
    private func waiting(_ body: @escaping @MainActor () async -> String?) async -> Task<String?, Never> {
        let task = Task { await body() }
        for _ in 0..<10 { await Task.yield() }
        return task
    }

    @Test func aRequestMadeBeforeTheStartIsDeliveredOnceStarted() async {
        let gate = Gate()
        let first = await waiting { await gate.value() }
        let second = await waiting { await gate.valueUnlessFailed() }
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

    @Test func requestsAreDeliveredInTheOrderTheyArrived() async {
        let gate = Gate()
        var order: [Int] = []
        var tasks: [Task<String?, Never>] = []
        for index in 0..<5 {
            tasks.append(await waiting {
                let value = await gate.value()
                order.append(index)
                return value
            })
        }
        gate.started("sdk")
        for task in tasks { _ = await task.value }
        #expect(order == [0, 1, 2, 3, 4])
    }

    @Test func aFailureEndsOnlyTheWaitThatDoesNotOutlastIt() async {
        let gate = Gate()
        let opened = await waiting { await gate.value() }
        let background = await waiting { await gate.valueUnlessFailed() }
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
        let opened = await waiting { await gate.value() }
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
        let cancelled = await waiting { await gate.value() }
        let other = await waiting { await gate.value() }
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

    /// Cancelled in the same turn as the start: each waiter is resumed exactly once.
    @Test func aCancellationRacingTheStartResumesTheWaitOnce() async {
        let gate = Gate()
        let task = await waiting { await gate.value() }
        task.cancel()
        gate.started("sdk")
        #expect(await task.value == "sdk")
        for _ in 0..<10 { await Task.yield() }
    }
}
