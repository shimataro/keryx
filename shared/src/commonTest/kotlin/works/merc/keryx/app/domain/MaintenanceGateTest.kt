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

    @Test
    fun whoeverArrivesWhileTheOtherRunsIsSkipped() = runTest {
        val finish = CompletableDeferred<Unit>()
        val worker = launch { gate.runIfFree { finish.await() } }
        runCurrent()

        gate.runStartupOnce { runs++ }
        assertNull(gate.runIfFree { "never" })
        assertEquals(0, runs)

        // A skipped call does not use up the process's one run.
        finish.complete(Unit)
        worker.join()
        gate.runStartupOnce { runs++ }
        assertEquals(1, runs)
    }

    @Test
    fun aFailedRunReleasesTheGateAndDoesNotCount() = runTest {
        assertFailsWith<IllegalStateException> { gate.runStartupOnce { error("failed") } }

        gate.runStartupOnce { runs++ }

        assertEquals(1, runs)
        assertEquals("free", gate.runIfFree { "free" })
    }
}
