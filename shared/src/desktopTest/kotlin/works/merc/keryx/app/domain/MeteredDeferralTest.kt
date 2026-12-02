package works.merc.keryx.app.domain

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.KS_DELTA_GRACE_MS
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.insertFeed
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * How [SyncRepository] records and uses a sync's stop before a bulk transfer
 * ([SyncOutcome.DeferredForBulkTransfer]): a stop before the receive is done is not retried against
 * the cloud while the network still forbids the transfer, a stop after it is, and the record is
 * written inside the sync's mutex so no other sync or disconnect can be overtaken by it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MeteredDeferralTest {

    private val devices = mutableListOf<SyncDevice>()
    private var now = 1_700_000_000_000L
    private val clock = Clock { now }
    private val ids = idSource(Random(99))

    @AfterTest
    fun tearDown() {
        devices.forEach { it.close() }
    }

    private fun TestScope.gated(label: String, cloud: FakeCloudStorage, net: Net): SyncDevice =
        SyncDevice(
            label, cloud, clock, backgroundScope, ids,
            compactionAllowed = { false },
            automaticSyncScopeFlow = net.flow,
        ).also(devices::add)

    private fun TestScope.writer(label: String, cloud: FakeCloudStorage): SyncDevice =
        SyncDevice(label, cloud, clock, backgroundScope, ids, compactionAllowed = { false }).also(devices::add)

    /** A cloud with a base of `w` and `a` joined to it, both unrestricted. */
    private suspend fun TestScope.joined(cloud: FakeCloudStorage, net: Net): Pair<SyncDevice, SyncDevice> {
        val w = writer("w", cloud)
        w.db.insertFeed("fw", now = 1)
        assertIs<Result.Ok<Unit>>(w.repo.sync())
        val a = gated("a", cloud, net)
        assertIs<Result.Ok<Unit>>(a.repo.sync())
        assertTrue(a.db.hasFeed("fw"))
        return w to a
    }

    private suspend fun SyncDevice.automatic() {
        now += CLOCK_STEP_MS
        assertIs<Result.Ok<Unit>>(repo.sync(SyncTrigger.AUTOMATIC), label)
    }

    // ---- A stop before the receive is done ----

    /**
     * A device stale enough to need a base it has never seen stops before that base on a metered
     * network. While the network stays so, further automatic syncs (a debounced change, a background
     * cycle) must not list the cloud and check its pointer again just to stop at the same place.
     */
    @Test
    fun aStopBeforeTheReceiveIsNotRetriedAgainstTheCloudWhileTheNetworkForbidsIt() = slowTest {
        val cloud = FakeCloudStorage()
        val net = Net()
        val (_, a) = joined(cloud, net)
        cloud.plantBase(generationOf(cloud), ids(), emptyMap(), feedRow("unseen"))
        now += KS_DELTA_GRACE_MS
        net.set(METERED)
        a.automatic()
        assertTrue(a.repo.syncDeferredForNetwork.value)
        val listed = cloud.listCount
        val metadata = cloud.metadataCount
        val downloads = cloud.downloadCount

        repeat(3) { a.automatic() }

        assertEquals(listed, cloud.listCount, "the cloud is not listed again")
        assertEquals(metadata, cloud.metadataCount, "no pointer check or any other request")
        assertEquals(downloads, cloud.downloadCount)
        assertTrue(a.repo.syncDeferredForNetwork.value)
        assertFalse(a.db.hasFeed("unseen"))
    }

    /**
     * Once only the full send is left, the receive is done, so another automatic sync on the same
     * network still brings in another device's delta (and stops at the full send again).
     */
    @Test
    fun aStopBeforeTheFullSendStillLetsAnotherSyncReceiveDeltas() = slowTest {
        val cloud = FakeCloudStorage()
        val net = Net()
        val (w, a) = joined(cloud, net)
        a.db.insertFeed("fa", now = 7)
        a.driver.execute(null, "UPDATE sync_capture SET full_pending = 1", 0)
        net.set(METERED)
        a.automatic()
        assertTrue(a.repo.syncDeferredForNetwork.value, "stopped before the full send")
        w.db.insertFeed("fromW", now = 9)
        assertIs<Result.Ok<Unit>>(w.repo.sync())
        val listed = cloud.listCount

        a.automatic()

        assertTrue(cloud.listCount > listed, "the cloud is listed again")
        assertTrue(a.db.hasFeed("fromW"), "the other device's delta is received")
        assertTrue(a.repo.syncDeferredForNetwork.value, "still waiting for the full send")
    }

    // ---- The record is written inside the mutex ----

    /**
     * A sync that stops before a bulk transfer is held right where it decides to stop, while a manual
     * sync queues behind it. The manual sync then runs to its end, and what it settled must not be
     * undone by the stopped sync recording its deferral late.
     */
    @Test
    fun aManualSyncQueuedBehindAStoppedSyncSettlesItsDeferral() = slowTest {
        val cloud = FakeCloudStorage() // no pointer: creating a generation is a bulk transfer
        val gate = CompletableDeferred<Unit>()
        val a = heldAtTheBulkTransferCheck(cloud, gate)
        a.db.insertFeed("fa", now = 1)

        val stopped = launch { a.repo.sync(SyncTrigger.AUTOMATIC) }
        runCurrent()
        val manual = launch { assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.MANUAL)) }
        runCurrent()
        gate.complete(Unit)
        stopped.join()
        manual.join()
        runCurrent()

        assertFalse(a.repo.syncDeferredForNetwork.value, "the manual sync did everything the stopped one left")
        assertTrue(cloud.names().isNotEmpty())
    }

    /** The same ordering with a disconnect (or provider switch) queued behind the stopped sync. */
    @Test
    fun aDisconnectQueuedBehindAStoppedSyncLeavesNoDeferral() = slowTest {
        val cloud = FakeCloudStorage()
        val gate = CompletableDeferred<Unit>()
        val a = heldAtTheBulkTransferCheck(cloud, gate)
        a.db.insertFeed("fa", now = 1)

        val stopped = launch { a.repo.sync(SyncTrigger.AUTOMATIC) }
        runCurrent()
        val disconnect = launch { a.repo.clearSyncFailureState() }
        runCurrent()
        gate.complete(Unit)
        stopped.join()
        disconnect.join()
        runCurrent()

        assertFalse(a.repo.syncDeferredForNetwork.value, "nothing is left waiting for a connection that is gone")
    }

    /**
     * A device whose first read of the network scope (the entry check) allows deltas, and whose second
     * (right before the bulk transfer) waits on [gate] and then allows deltas only — so the sync is held
     * inside the mutex at the very point where it decides to stop.
     */
    private fun TestScope.heldAtTheBulkTransferCheck(cloud: FakeCloudStorage, gate: CompletableDeferred<Unit>): SyncDevice {
        var reads = 0
        val scopeFlow: () -> Flow<AutoSyncScope> = {
            val read = ++reads
            if (read == 1) {
                flowOf(AutoSyncScope.NO_BULK_TRANSFER)
            } else {
                flow {
                    if (read == 2) gate.await()
                    emit(AutoSyncScope.NO_BULK_TRANSFER)
                }
            }
        }
        return SyncDevice(label = "held", cloud, clock, backgroundScope, ids, compactionAllowed = { false }, automaticSyncScopeFlow = scopeFlow)
            .also(devices::add)
    }

    private companion object {
        const val CLOCK_STEP_MS = 1_000L
    }
}
