package works.merc.keryx.app.domain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import works.merc.keryx.app.core.CloudDownloadTooLargeException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KeryxException
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.SYNC_RETRY_FIRST_MS
import works.merc.keryx.app.core.SYNC_RETRY_MAX_MS
import works.merc.keryx.app.core.SyncConflictException
import works.merc.keryx.app.core.runCatchingUnlessCancelled

private const val TAG = "SyncRetry"

/**
 * Whether a sync that failed with this may succeed when simply tried again later, so that it is — by [SyncRepository]
 * while the app runs, and by Android's background jobs. A storage failure or lost races against other devices may; an
 * expired sign-in, a newer schema and unusable cloud data need the user, and a file larger than a device accepts
 * (`MAX_SYNC_DB_SIZE_BYTES`), to send or to download, fails the same way each time, after transferring a lot.
 */
val KeryxException.isRetryableSyncFailure: Boolean
    get() = when (this) {
        is SendTooLargeException, is CloudDownloadTooLargeException -> false
        is CloudStorageException, is SyncConflictException -> true
        else -> false
    }

/** How long to wait before a sync is tried again that has been scheduled for that [earlier] times since one last succeeded. */
internal fun syncRetryDelayMs(earlier: Int): Long {
    var wait = SYNC_RETRY_FIRST_MS
    repeat(earlier) {
        if (wait >= SYNC_RETRY_MAX_MS) return SYNC_RETRY_MAX_MS
        wait *= 2
    }
    return minOf(wait, SYNC_RETRY_MAX_MS)
}

/**
 * The one waiting retry of a sync that failed, or left something to send. [schedule] and [cancel] must be called while
 * holding [mutex], the one syncs run under.
 *
 * @param sync the retry itself; it takes [mutex] on its own.
 */
internal class SyncRetries(
    private val scope: CoroutineScope,
    private val mutex: Mutex,
    private val sync: suspend () -> Unit,
) {
    /** How long a retry waits, by how many were scheduled before it; replaced by tests only. */
    var delayMs: (earlier: Int) -> Long = ::syncRetryDelayMs

    /**
     * The waiting retry, as a token of its own, or `null` for none. The waiting job takes it with a `compareAndSet`, so one
     * cancelled meanwhile never runs, and one that has begun is not cancelled by the outcome of its own sync.
     */
    private val pending = MutableStateFlow<Any?>(null)

    /** How many were scheduled since the last [cancel]. */
    private var scheduled = 0

    /** How often [cancel] was called: a retry that threw schedules no other once something has cancelled it. */
    private var cancels = 0

    /** Schedules a retry, after a wait that grows with every one — unless one is waiting already, whose time does not move. */
    fun schedule() {
        if (pending.value != null) return
        val retry = Any()
        val wait = delayMs(scheduled++)
        val cancelsBefore = cancels
        pending.value = retry
        scope.launch {
            delay(wait)
            if (!pending.compareAndSet(retry, null)) return@launch
            Log.info(TAG, "Trying the failed sync again")
            runCatchingUnlessCancelled { sync() }.onFailure { e ->
                Log.error(TAG, "Retried sync failed", e)
                // It may have failed before it got as far as scheduling the next one itself.
                mutex.withLock { if (cancels == cancelsBefore) schedule() }
            }
        }
    }

    /** Drops the waiting retry, if any; the next one starts from the shortest wait. */
    fun cancel() {
        pending.value = null
        scheduled = 0
        cancels++
    }
}
