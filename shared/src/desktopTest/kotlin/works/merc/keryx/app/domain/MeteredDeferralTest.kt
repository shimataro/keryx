package works.merc.keryx.app.domain

import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeoutOrNull
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.KS_DELTA_GRACE_MS
import works.merc.keryx.app.core.NetworkCondition
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_DEBOUNCE_MS
import works.merc.keryx.app.insertFeed
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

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
        val cloud = FakeCloudStorage().also { it.serverClock = { now } }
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

    // ---- A sync that leaves rows to send ----

    /**
     * A manual sync gets what a deferred one waits for, but leaves rows behind because a body keeps changing: it has not
     * completed, so the deferred one still comes once the network allows it. Its receive is done, though, so meanwhile
     * another automatic sync may exchange changes.
     */
    @Test
    fun aSyncThatLeavesRowsToSendKeepsTheDeferredOneWaiting() = slowTest {
        val cloud = FakeCloudStorage().also { it.serverClock = { now } }
        val net = Net()
        val (_, a) = joined(cloud, net)
        cloud.plantBase(generationOf(cloud), ids(), emptyMap(), feedRow("unseen"))
        now += KS_DELTA_GRACE_MS
        net.set(METERED)
        a.automatic()
        assertTrue(a.repo.syncDeferredForNetwork.value, "stopped before the base")

        val stop = a.keepChangingABody("fw")
        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.MANUAL))
        assertTrue(a.db.hasFeed("unseen") && a.outbox().isNotEmpty())
        assertTrue(a.repo.syncDeferredForNetwork.value, "still waiting")

        val listed = cloud.listCount
        a.automatic()
        assertTrue(cloud.listCount > listed, "another sync may exchange changes meanwhile")
        assertTrue(a.outbox().isNotEmpty() && a.repo.syncDeferredForNetwork.value)

        stop()
        net.set(NetworkCondition.UNRESTRICTED)
        advanceTimeBy(SYNC_DEBOUNCE_MS * 2)
        runCurrent()
        assertTrue(a.outbox().isEmpty(), "the deferred sync sent the rest")
        assertFalse(a.repo.syncDeferredForNetwork.value)
    }

    // ---- The record is written inside the mutex ----

    /**
     * A sync that stops before a bulk transfer is held right before it records its deferral, and a
     * manual sync is started there. The manual sync must not be able to finish first — it would settle
     * everything the stopped sync left, only for the stopped sync's late record to undo that.
     */
    @Test
    fun aManualSyncCannotRunBetweenAStoppedSyncAndItsDeferralRecord() = slowTest {
        val cloud = FakeCloudStorage() // no pointer: creating a generation is a bulk transfer
        val a = deltasOnly(cloud)
        a.db.insertFeed("fa", now = 1)
        val manual = interruptBeforeDeferralRecord(a) {
            async { assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.MANUAL)) }
        }

        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))
        manual.job.join()
        runCurrent()

        assertFalse(manual.finishedFirst, "the manual sync ran before the stopped one recorded its deferral")
        assertFalse(a.repo.syncDeferredForNetwork.value, "the manual sync did everything the stopped one left")
        assertTrue(cloud.names().isNotEmpty())
    }

    /** The same interruption with a disconnect (or provider switch) instead of a manual sync. */
    @Test
    fun aDisconnectCannotRunBetweenAStoppedSyncAndItsDeferralRecord() = slowTest {
        val cloud = FakeCloudStorage()
        val a = deltasOnly(cloud)
        a.db.insertFeed("fa", now = 1)
        val disconnect = interruptBeforeDeferralRecord(a) {
            launch { a.repo.clearSyncFailureState() }
        }

        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))
        disconnect.job.join()
        runCurrent()

        assertFalse(disconnect.finishedFirst, "the disconnect ran before the stopped sync recorded its deferral")
        assertFalse(a.repo.syncDeferredForNetwork.value, "nothing is left waiting for a connection that is gone")
    }

    /** A device on a network that allows deltas only. */
    private fun TestScope.deltasOnly(cloud: FakeCloudStorage): SyncDevice =
        SyncDevice(
            label = "a", cloud, clock, backgroundScope, ids,
            compactionAllowed = { false },
            automaticSyncScopeFlow = { flowOf(AutoSyncScope.NO_BULK_TRANSFER) },
        ).also(devices::add)

    /** What [interruptBeforeDeferralRecord] started, and whether it finished before the record. */
    private class Interruption {
        lateinit var job: Job
        var finishedFirst = false
    }

    /**
     * Holds [device]'s next stopped sync right before it records its deferral, starts [start] there,
     * and lets the stopped sync go on once that has finished — or once it can make no progress
     * (the scheduler idles, so the virtual-time timeout fires), which is what holding the sync's
     * mutex there must cause.
     */
    private fun interruptBeforeDeferralRecord(device: SyncDevice, start: () -> Job): Interruption {
        val interruption = Interruption()
        device.repo.beforeDeferralRecorded = {
            device.repo.beforeDeferralRecorded = null
            val job = start()
            interruption.job = job
            interruption.finishedFirst = withTimeoutOrNull(INTERRUPTION_TIMEOUT) { job.join() } != null
        }
        return interruption
    }

    private companion object {
        const val CLOCK_STEP_MS = 1_000L

        /** Virtual time; it passes only once nothing else can run. */
        val INTERRUPTION_TIMEOUT = 1.minutes
    }
}
