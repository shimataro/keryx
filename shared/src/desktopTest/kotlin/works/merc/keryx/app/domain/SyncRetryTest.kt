package works.merc.keryx.app.domain

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudDataIncompatibleException
import works.merc.keryx.app.core.CloudDownloadTooLargeException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.CloudStorageFullException
import works.merc.keryx.app.core.ErrorKind
import works.merc.keryx.app.core.KeryxException
import works.merc.keryx.app.core.MILLIS_PER_MINUTE
import works.merc.keryx.app.core.NotificationText
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_DEBOUNCE_MS
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_RETRY_FIRST_MS
import works.merc.keryx.app.core.SYNC_RETRY_MAX_MS
import works.merc.keryx.app.core.SchemaVersionException
import works.merc.keryx.app.core.SyncConflictException
import works.merc.keryx.app.insertFeed
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A failed sync is tried again by itself ("Retrying a Failed Sync" in `docs/sync-architecture.md`). */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncRetryTest {
    private val devices = mutableListOf<SyncDevice>()
    private val clock = Clock { 1_700_000_000_000L }
    private val ids = idSource(Random(11))
    private val cloud = FakeCloudStorage()

    /** What every look at the pointer fails with, while set. */
    private var failure: Result.Err? = null

    /** How many syncs reached the cloud: each looks at the pointer first. */
    private val tries get() = cloud.pointerChecks

    @AfterTest
    fun tearDown() = devices.forEach { it.close() }

    private fun TestScope.device(label: String, scope: () -> Flow<AutoSyncScope> = { flowOf(AutoSyncScope.FULL) }) =
        SyncDevice(label, cloud, clock, backgroundScope, ids, automaticSyncScopeFlow = scope)
            .also { it.retriesFailedSyncs = true }
            .also(devices::add)

    private suspend fun SyncDevice.syncOk() {
        val result = repo.sync()
        assertIs<Result.Ok<Unit>>(result, "$label: $result")
    }

    private fun failWith(e: KeryxException?) {
        failure = e?.let { Result.Err(it) }
        cloud.metadataHook = { path -> if (path == SYNC_POINTER_PATH) failure?.let { cloud.queueMetadata(it) } }
    }

    private fun offline() = failWith(CloudStorageException("offline"))

    private fun TestScope.pass(millis: Long) {
        advanceTimeBy(millis)
        runCurrent()
    }

    /** Whether nothing more is tried, however long one waits. */
    private fun TestScope.assertNoMoreTries() {
        val before = tries
        pass(SYNC_RETRY_MAX_MS * 3)
        assertEquals(before, tries)
    }

    @Test
    fun aFailedSyncIsTriedAgainAndBothSendsAndReceives() = slowTest {
        val a = device("a")
        val b = device("b")
        a.syncOk()
        b.syncOk()
        b.db.insertFeed("fromB", now = 5)
        b.syncOk()
        a.db.insertFeed("fromA", now = 6)
        offline()
        assertIs<Result.Err>(a.repo.sync())
        failWith(null)

        pass(SYNC_RETRY_FIRST_MS)

        assertTrue(a.db.hasFeed("fromB"))
        assertTrue(a.outbox().isEmpty())
        assertNull(a.repo.lastSyncError.value)
        b.syncOk()
        assertTrue(b.db.hasFeed("fromA"))
        assertNoMoreTries()
    }

    @Test
    fun theWaitDoublesUpToItsLimitAndStartsOverAfterASuccess() = slowTest {
        val a = device("a")
        a.syncOk()
        offline()
        assertIs<Result.Err>(a.repo.sync())

        for (wait in listOf(1L, 2, 4, 8, 16, 32, 60, 60).map { it * MILLIS_PER_MINUTE }) {
            val before = tries
            pass(wait - 1)
            assertEquals(before, tries, "too early for a wait of $wait")
            pass(1)
            assertEquals(before + 1, tries, "not tried after $wait")
        }

        failWith(null)
        pass(SYNC_RETRY_MAX_MS)
        assertNull(a.repo.lastSyncError.value)
        offline()
        assertIs<Result.Err>(a.repo.sync())
        val before = tries
        pass(SYNC_RETRY_FIRST_MS)
        assertEquals(before + 1, tries)
    }

    @Test
    fun otherFailuresMeanwhileDoNotMoveTheRetry() = slowTest {
        val a = device("a")
        a.syncOk()
        offline()
        assertIs<Result.Err>(a.repo.sync())
        pass(SYNC_RETRY_FIRST_MS / 2)
        assertIs<Result.Err>(a.repo.sync())
        val before = tries

        pass(SYNC_RETRY_FIRST_MS / 2)

        assertEquals(before + 1, tries)
    }

    @Test
    fun aFailureThatNeedsTheUserIsNotTriedAgain() = slowTest {
        for (e in listOf(CloudAuthException("expired"), SchemaVersionException(1, 2), CloudDataIncompatibleException("damaged"))) {
            val a = device("a")
            a.syncOk()
            offline()
            assertIs<Result.Err>(a.repo.sync())
            // Drops the retry the failure before it scheduled, too.
            failWith(e)
            assertIs<Result.Err>(a.repo.sync(), "$e")
            assertNoMoreTries()
            failWith(null)
        }
    }

    @Test
    fun aThrownFailureIsTriedAgainAndACancelledSyncIsNot() = slowTest {
        val a = device("a")
        a.syncOk()
        cloud.metadataHook = { awaitCancellation() }
        val sync = launch { a.repo.sync() }
        runCurrent()
        sync.cancelAndJoin()
        assertNoMoreTries()

        cloud.metadataHook = { error("a bug") }
        assertFails { a.repo.sync() }
        val before = tries
        pass(SYNC_RETRY_FIRST_MS)
        assertEquals(before + 1, tries)
        // The retry threw as well, and is followed by another.
        pass(SYNC_RETRY_FIRST_MS * 2)
        assertEquals(before + 2, tries)
    }

    @Test
    fun aSyncThatLeavesRowsToSendSendsThemLater() = slowTest {
        val a = device("a")
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val stop = a.keepChangingABody("fa")
        a.syncOk()
        assertTrue(a.outbox().isNotEmpty())
        stop()

        pass(SYNC_RETRY_FIRST_MS)

        assertTrue(a.outbox().isEmpty())
        assertNoMoreTries()
    }

    @Test
    fun aRetryThatThrowsBeforeItsSyncBeginsIsFollowedByAnother() = slowTest {
        var broken = false
        val a = device("a") { if (broken) error("the settings cannot be read") else flowOf(AutoSyncScope.FULL) }
        a.syncOk()
        offline()
        assertIs<Result.Err>(a.repo.sync())
        failWith(null)
        broken = true
        val before = tries
        pass(SYNC_RETRY_FIRST_MS)
        assertEquals(before, tries)

        broken = false
        pass(SYNC_RETRY_FIRST_MS * 2)

        assertEquals(before + 1, tries)
        assertNoMoreTries()
    }

    /** The other sync waits for the lock while the retry fails, so it completes before the retry can schedule another. */
    @Test
    fun aRetryThatThrowsWhileAnotherSyncWaitsLeavesNoneBehindOnceThatOneCompletes() = slowTest {
        val a = device("a")
        a.syncOk()
        offline()
        assertIs<Result.Err>(a.repo.sync())
        val gate = CompletableDeferred<Unit>()
        cloud.metadataHook = {
            cloud.metadataHook = {}
            gate.await()
            error("a bug")
        }
        pass(SYNC_RETRY_FIRST_MS)
        val other = async { a.repo.sync() }
        runCurrent()
        assertFalse(other.isCompleted)

        gate.complete(Unit)

        assertIs<Result.Ok<Unit>>(other.await())
        assertNoMoreTries()
    }

    @Test
    fun aSyncStoppedBeforeABulkTransferLeavesTheRestToTheNetworkGate() = slowTest {
        val network = MutableStateFlow(AutoSyncScope.NO_BULK_TRANSFER)
        val a = device("a") { network }
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        offline()
        assertIs<Result.Err>(a.repo.sync())
        failWith(null)
        a.driver.execute(null, "UPDATE sync_capture SET full_pending = 1", 0)

        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))

        assertTrue(a.repo.syncDeferredForNetwork.value)
        assertNoMoreTries()
    }

    @Test
    fun aFileTooLargeToSendIsNotBuiltAgainByItself() = slowTest {
        val a = device("a")
        a.db.insertFeed("fa", now = 1)
        a.repo.maxSendBytes = 10
        val result = a.repo.sync()
        assertIs<Result.Err>(result)
        assertIs<SendTooLargeException>(result.exception)
        assertNoMoreTries()
    }

    @Test
    fun aRetryDroppedBeforeItsTimeNeverRuns() = slowTest {
        val a = device("a")
        a.syncOk()
        offline()
        assertIs<Result.Err>(a.repo.sync())
        failWith(null)
        a.syncOk()
        assertNoMoreTries()

        offline()
        assertIs<Result.Err>(a.repo.sync())
        // Still connected as far as a sync can tell: only the dropped retry keeps it from running.
        a.repo.clearSyncFailureState()
        assertNoMoreTries()
    }

    @Test
    fun aRetryAlreadyTakenWhenTheConnectionGoesDoesNothingMore() = slowTest {
        val a = device("a")
        a.syncOk()
        offline()
        assertIs<Result.Err>(a.repo.sync())
        // Another sync holds the lock while the retry's time comes, so the retry is taken and waits behind it.
        cloud.metadataHook = { awaitCancellation() }
        val holding = launch { a.repo.sync() }
        runCurrent()
        val before = tries
        pass(SYNC_RETRY_FIRST_MS)
        assertEquals(before, tries)

        a.repo.clearSyncFailureState { a.connected = false }
        holding.join()

        assertNoMoreTries()
        assertEquals(before, tries)
        assertNull(a.repo.lastSyncError.value)
    }

    @Test
    fun aRetryFailingForTheSameReasonNotifiesOfNothingNew() = slowTest {
        val a = device("a")
        a.syncOk()
        offline()
        assertIs<Result.Err>(a.repo.sync())
        assertEquals(1, a.notificationCenter.items.value.size)
        a.notificationCenter.dismissAll()

        pass(SYNC_RETRY_FIRST_MS)
        assertTrue(a.notificationCenter.items.value.isEmpty())
        assertEquals(ErrorKind.CLOUD_STORAGE, a.repo.lastSyncError.value)

        failWith(CloudStorageFullException("full"))
        pass(SYNC_RETRY_FIRST_MS * 2)
        assertEquals(NotificationText.SyncFailed(ErrorKind.CLOUD_STORAGE_FULL), a.notificationCenter.items.value.single().text)

        // Another sync than a retry reports the same reason again, as before.
        a.notificationCenter.dismissAll()
        assertIs<Result.Err>(a.repo.sync())
        assertEquals(1, a.notificationCenter.items.value.size)
    }

    @Test
    fun aRetryOnARestrictedNetworkIsDeferredUntilItAllowsOne() = slowTest {
        val network = MutableStateFlow(AutoSyncScope.FULL)
        val a = device("a") { network }
        a.syncOk()
        offline()
        assertIs<Result.Err>(a.repo.sync())
        failWith(null)
        network.value = AutoSyncScope.NONE
        val before = tries

        pass(SYNC_RETRY_FIRST_MS)
        assertEquals(before, tries)
        assertTrue(a.repo.syncDeferredForNetwork.value)

        network.value = AutoSyncScope.FULL
        pass(SYNC_DEBOUNCE_MS * 2)
        assertEquals(before + 1, tries)
        assertNull(a.repo.lastSyncError.value)
    }

    @Test
    fun aFailedResetIsNotDoneAgainAndASuccessfulOneDropsTheRetry() = slowTest {
        val a = device("a")
        a.syncOk()
        val generation = generationOf(cloud)
        offline()
        assertIs<Result.Err>(a.repo.resetCloudData())
        failWith(null)
        pass(SYNC_RETRY_MAX_MS * 3)
        assertEquals(generation, generationOf(cloud))

        offline()
        assertIs<Result.Err>(a.repo.sync())
        failWith(null)
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        assertNoMoreTries()
    }

    @Test
    fun onlyAFailureThatMayPassIsRetryable() {
        assertTrue(CloudStorageException("x").isRetryableSyncFailure)
        assertTrue(CloudStorageFullException("x").isRetryableSyncFailure)
        assertTrue(SyncConflictException().isRetryableSyncFailure)
        assertFalse(SendTooLargeException("x").isRetryableSyncFailure)
        assertFalse(CloudDownloadTooLargeException("x").isRetryableSyncFailure)
        assertFalse(CloudAuthException("x").isRetryableSyncFailure)
        assertFalse(SchemaVersionException(1, 2).isRetryableSyncFailure)
        assertFalse(CloudDataIncompatibleException("x").isRetryableSyncFailure)
    }
}
