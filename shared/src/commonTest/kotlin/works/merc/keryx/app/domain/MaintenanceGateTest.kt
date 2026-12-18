package works.merc.keryx.app.domain

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class MaintenanceGateTest {
    private val gate = MaintenanceGate()
    private var runs = 0

    /** Two Activities (a rotation while the database was opening) released together run it once. */
    @Test
    fun callersReleasedTogetherRunTheStartupSequenceOnce() = runTest {
        val databaseOpen = CompletableDeferred<Unit>()
        repeat(3) {
            launch {
                databaseOpen.await()
                gate.runStartupOnce { runs++ }
            }
        }
        runCurrent()

        databaseOpen.complete(Unit)
        runCurrent()

        assertEquals(1, runs)
    }

    /**
     * The worker took the gate while the Activity waited for the database: the startup sequence runs once
     * the worker is done rather than being skipped, since only it cleans up the article cache.
     */
    @Test
    fun theStartupSequenceWaitsForARunningWorker() = runTest {
        val finish = CompletableDeferred<Unit>()
        val worker = launch { gate.runIfFree { finish.await() } }
        runCurrent()

        val startup = launch { gate.runStartupOnce { runs++ } }
        runCurrent()
        assertEquals(0, runs, "not alongside the worker")

        finish.complete(Unit)
        worker.join()
        startup.join()
        assertEquals(1, runs)
    }

    @Test
    fun theWorkerIsSkippedWhileTheStartupSequenceRuns() = runTest {
        val finish = CompletableDeferred<Unit>()
        val startup = launch { gate.runStartupOnce { finish.await() } }
        runCurrent()

        assertNull(gate.runIfFree { "never" })

        finish.complete(Unit)
        startup.join()
        assertEquals("free", gate.runIfFree { "free" })
    }

    @Test
    fun aFailedRunReleasesTheGateAndDoesNotCount() = runTest {
        assertFailsWith<IllegalStateException> { gate.runStartupOnce { error("failed") } }

        gate.runStartupOnce { runs++ }

        assertEquals(1, runs)
        assertEquals("free", gate.runIfFree { "free" })
    }
}
