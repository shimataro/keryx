package works.merc.keryx.app.domain

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Keeps Android's two maintenance entry points — the Activity's startup sequence and the periodic
 * `FeedRefreshWorker` — from overlapping. The worker is skipped while maintenance runs; the startup
 * sequence waits for a running worker instead, since it alone runs the article cache cleanup, which a
 * skip would leave undone until the next process start. Also keeps the startup sequence to once per
 * process.
 */
class MaintenanceGate {
    private val mutex = Mutex()

    // Guarded by [mutex]. Checked only once the lock is held: several callers can be released at the
    // same moment (Activities recreated while the database was opening all wait for it), and one that
    // had looked before the first finished would run the sequence again.
    private var startupRan = false

    /**
     * Runs [block] unless it has already run to its end in this process, waiting first for maintenance
     * running now. A failed or cancelled run does not count, so a later call still gets its chance.
     */
    suspend fun runStartupOnce(block: suspend () -> Unit) {
        mutex.withLock {
            if (!startupRan) {
                block()
                startupRan = true
            }
        }
    }

    /** Runs [block] and returns its result, or returns `null` without running it while maintenance is running. */
    suspend fun <T : Any> runIfFree(block: suspend () -> T): T? {
        if (!mutex.tryLock()) return null
        try {
            return block()
        } finally {
            mutex.unlock()
        }
    }
}
