package works.merc.keryx.app.domain

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.CLOUD_DB_GZ_PATH
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.KS_DELTA_GRACE_MS
import works.merc.keryx.app.core.MeteredSyncMode
import works.merc.keryx.app.core.NetworkCondition
import works.merc.keryx.app.core.NotificationText
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_DEBOUNCE_MS
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_ATTEMPT
import works.merc.keryx.app.core.SYNC_STATE_KS_BASES
import works.merc.keryx.app.core.SYNC_STATE_KS_RECEIVED_AT_EARLIER
import works.merc.keryx.app.core.SYNC_STATE_KS_RECEIVED_SERVER_AT
import works.merc.keryx.app.core.SYNC_STATE_KS_DEVICE_ID
import works.merc.keryx.app.core.SYNC_STATE_KS_GENERATION
import works.merc.keryx.app.core.SYNC_STATE_LAST_SYNCED_AT
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.insertFeed
import works.merc.keryx.app.platform.FakeNetworkConditionMonitor
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** How far a test moves its clock between steps. */
private const val CLOCK_STEP_MS = 1_000L

/**
 * Automatic sync under [MeteredSyncMode.DELTAS_ONLY] on a metered network ("Network Gate" in
 * `docs/sync-architecture.md`): ordinary deltas are exchanged, but the sync stops before every bulk
 * transfer — a base download, a full send, the pre-delta `keryx.db.gz`, a join leading to them — with
 * nothing left half done, and waits for a network that allows it ([AutoSyncScope.FULL]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MeteredDeltaSyncTest {

    private val devices = mutableListOf<SyncDevice>()
    private var now = 1_700_000_000_000L
    private val clock = Clock { now }
    private val ids = idSource(Random(1234))

    @AfterTest
    fun tearDown() {
        devices.forEach { it.close() }
    }

    /** A device whose automatic syncs go through [net] (folding off: not what these tests are about). */
    private fun TestScope.gated(label: String, cloud: FakeCloudStorage, net: Net, existingDbFile: File? = null): SyncDevice =
        SyncDevice(
            label, cloud, clock, backgroundScope, ids,
            compactionAllowed = { false },
            automaticSyncScopeFlow = net.flow,
            existingDbFile = existingDbFile,
        ).also(devices::add)

    /** A device that is never gated (the other devices of the account). */
    private fun TestScope.writer(label: String, cloud: FakeCloudStorage): SyncDevice =
        SyncDevice(label, cloud, clock, backgroundScope, ids, compactionAllowed = { false }).also(devices::add)

    private fun TestScope.cloneOf(a: SyncDevice, label: String, net: Net): SyncDevice {
        val copy = File.createTempFile("keryx-clone-", ".db")
        Files.copy(a.file.toPath(), copy.toPath(), StandardCopyOption.REPLACE_EXISTING)
        return gated(label, a.cloud as FakeCloudStorage, net, existingDbFile = copy)
    }

    private suspend fun SyncDevice.syncOk(trigger: SyncTrigger = SyncTrigger.MANUAL) {
        val result = repo.sync(trigger)
        assertIs<Result.Ok<Unit>>(result, "$label: $result")
    }

    private fun SyncDevice.deviceId() = checkNotNull(state(SYNC_STATE_KS_DEVICE_ID))

    /** Every name [cloud] is asked to download from now on. */
    private fun recordDownloads(cloud: FakeCloudStorage): MutableList<String> {
        val names = mutableListOf<String>()
        cloud.downloadHook = { names += it }
        return names
    }

    private fun isBase(name: String) = TransportFileName.parse(name)?.kind == TransportFileKind.BASE

    /** What a sync that stopped before a bulk transfer must leave behind. */
    private class Before(val lastSyncedAt: String?, val written: Int, val creates: Int, val uploads: Int)

    private fun SyncDevice.snapshot(cloud: FakeCloudStorage) =
        Before(state(SYNC_STATE_LAST_SYNCED_AT), cloud.written.size, cloud.createCount, cloud.uploadCount)

    /**
     * Runs an automatic sync on [d] (its clock moved on, so a recorded `last_synced_at` would differ)
     * and checks it stopped before a bulk transfer: Ok, no error, no notification but the
     * long-deferral warning (which a last completed sync a day old or more brings), no write to the
     * cloud, no base or pre-delta download, `last_synced_at` untouched, and the deferral raised.
     */
    private suspend fun assertStopsBeforeBulkTransfer(d: SyncDevice, cloud: FakeCloudStorage) {
        now += CLOCK_STEP_MS
        val before = d.snapshot(cloud)
        val downloads = recordDownloads(cloud)

        val result = d.repo.sync(SyncTrigger.AUTOMATIC)

        cloud.downloadHook = null
        assertIs<Result.Ok<Unit>>(result, "${d.label}: $result")
        assertNull(d.repo.lastSyncError.value)
        assertFalse(d.repo.autoSyncSuspended.value)
        assertTrue(
            d.notificationCenter.items.value.all { it.text == NotificationText.SyncDeferredLong },
            "${d.notificationCenter.items.value}",
        )
        assertTrue(d.repo.syncDeferredForNetwork.value, "the rest waits for a network that allows it")
        assertEquals(before.lastSyncedAt, d.state(SYNC_STATE_LAST_SYNCED_AT), "a stopped sync records no last_synced_at")
        assertEquals(before.written, cloud.written.size, "nothing written: ${cloud.written.drop(before.written)}")
        assertEquals(before.creates, cloud.createCount)
        assertEquals(before.uploads, cloud.uploadCount)
        assertTrue(downloads.none { isBase(it) || it == CLOUD_DB_GZ_NAME }, "no bulk download: $downloads")
    }

    /** Switches [net] to an unrestricted network and lets the waiter's debounced sync run. */
    private fun TestScope.goUnmeteredAndLetTheWaiterSync(net: Net) {
        now += CLOCK_STEP_MS
        net.set(NetworkCondition.UNRESTRICTED)
        advanceTimeBy(SYNC_DEBOUNCE_MS * 2)
        runCurrent()
    }

    private fun assertCompletedByTheWaiter(d: SyncDevice) {
        assertFalse(d.repo.syncDeferredForNetwork.value)
        assertNull(d.repo.lastSyncError.value)
        assertEquals(now.toString(), d.state(SYNC_STATE_LAST_SYNCED_AT), "the waiter's sync ran to its end")
    }

    /** A cloud with [w]'s base and [a] joined to it (both manual, unrestricted). */
    private suspend fun TestScope.joined(cloud: FakeCloudStorage, net: Net): Pair<SyncDevice, SyncDevice> {
        val w = writer("w", cloud)
        w.db.insertFeed("fw", now = 1)
        w.syncOk()
        val a = gated("a", cloud, net)
        a.syncOk()
        assertTrue(a.db.hasFeed("fw"))
        return w to a
    }

    // ---- Ordinary deltas ----

    @Test
    fun deltasAreReceivedAndSentOnAMeteredNetworkUnderDeltasOnly() = slowTest {
        val cloud = FakeCloudStorage()
        val net = Net()
        val (w, a) = joined(cloud, net)
        w.db.insertFeed("fromW", now = 5)
        w.syncOk()
        a.db.insertFeed("fromA", now = 6)
        net.set(METERED)
        now += CLOCK_STEP_MS
        val downloads = recordDownloads(cloud)
        val createsBefore = cloud.createCount

        a.syncOk(SyncTrigger.AUTOMATIC)

        cloud.downloadHook = null
        assertTrue(a.db.hasFeed("fromW"), "another device's delta is merged")
        assertTrue(downloads.isNotEmpty() && downloads.none(::isBase), "only deltas downloaded: $downloads")
        assertEquals(createsBefore + 1, cloud.createCount, "the local change goes up as one delta")
        val sent = assertNotNull(TransportFileName.parse(cloud.written.last()))
        assertEquals(TransportFileKind.DELTA, sent.kind)
        assertEquals(a.deviceId(), sent.device)
        assertEquals(listOf(listOf("fromA")), SyncFiles.query(cloud.bytesOf(sent.fileName)!!, "SELECT id FROM feeds WHERE id = 'fromA'"))
        assertTrue(a.outbox().isEmpty())
        assertFalse(a.repo.syncDeferredForNetwork.value)
        assertEquals(now.toString(), a.state(SYNC_STATE_LAST_SYNCED_AT))
    }

    // ---- Each bulk transfer stops the sync ----

    @Test
    fun aGapNeedingAnUnknownBaseStopsBeforeTheBaseAndMergesNothing() = slowTest {
        val cloud = FakeCloudStorage()
        val net = Net()
        val (_, a) = joined(cloud, net)
        val gen = generationOf(cloud)
        val x = ids()
        // x's delta 1 was collected into a base a has never looked at; only its delta 2 is listed.
        cloud.plantBase(gen, x, mapOf(x to 1L), feedRow("fromBase"))
        val delta2 = cloud.plantDelta(gen, x, 2, feedRow("fromDelta2"))
        val appliedBefore = a.db.sync_bookkeepingQueries.appliedAll().executeAsList()
        val cursorsBefore = a.db.sync_bookkeepingQueries.cursorAll().executeAsList()
        net.set(METERED)

        assertStopsBeforeBulkTransfer(a, cloud)

        assertFalse(a.db.hasFeed("fromBase"))
        assertFalse(a.db.hasFeed("fromDelta2"), "no partial receive past a skipped base")
        assertEquals(appliedBefore, a.db.sync_bookkeepingQueries.appliedAll().executeAsList())
        assertEquals(cursorsBefore, a.db.sync_bookkeepingQueries.cursorAll().executeAsList())

        goUnmeteredAndLetTheWaiterSync(net)

        assertCompletedByTheWaiter(a)
        assertTrue(a.db.hasFeed("fromBase"))
        assertTrue(a.db.hasFeed("fromDelta2"))
        assertTrue(delta2.fileName in a.db.sync_bookkeepingQueries.appliedAll().executeAsList())
    }

    @Test
    fun aStaleReceiveStopsBeforeFetchingTheBasesItDoesNotKnow() = slowTest {
        val cloud = FakeCloudStorage().also { it.serverClock = { now } }
        val net = Net()
        val (_, a) = joined(cloud, net)
        cloud.plantBase(generationOf(cloud), ids(), emptyMap(), feedRow("unseen"))
        now += KS_DELTA_GRACE_MS // away longer than the grace period minus the margin
        val basesBefore = a.state(SYNC_STATE_KS_BASES)
        net.set(METERED)

        assertStopsBeforeBulkTransfer(a, cloud)

        assertFalse(a.db.hasFeed("unseen"))
        assertEquals(basesBefore, a.state(SYNC_STATE_KS_BASES))
        // Away for a week: the stop is also reported, since the last completed sync is over a day old.
        assertTrue(a.notificationCenter.items.value.any { it.text == NotificationText.SyncDeferredLong })

        goUnmeteredAndLetTheWaiterSync(net)

        assertCompletedByTheWaiter(a)
        assertTrue(a.db.hasFeed("unseen"))
    }

    /** The first sync after updating from a build that recorded no server time fetches the unknown bases, on Wi-Fi only. */
    @Test
    fun theFirstReceiveAfterAnEarlierBuildStopsBeforeFetchingTheBasesItDoesNotKnow() = slowTest {
        val cloud = FakeCloudStorage().also { it.serverClock = { now } }
        val net = Net()
        val (_, a) = joined(cloud, net)
        cloud.plantBase(generationOf(cloud), ids(), emptyMap(), feedRow("unseen"))
        a.db.sync_stateQueries.delete(SYNC_STATE_KS_RECEIVED_SERVER_AT)
        a.db.sync_stateQueries.upsert(SYNC_STATE_KS_RECEIVED_AT_EARLIER, now.toString())
        net.set(METERED)

        assertStopsBeforeBulkTransfer(a, cloud)
        assertFalse(a.db.hasFeed("unseen"))

        goUnmeteredAndLetTheWaiterSync(net)
        assertCompletedByTheWaiter(a)
        assertTrue(a.db.hasFeed("unseen"))
    }

    @Test
    fun aDueFullSendStopsBeforeItIsBuiltOrUploaded() = slowTest {
        val cloud = FakeCloudStorage()
        val net = Net()
        val (_, a) = joined(cloud, net)
        a.db.insertFeed("fa", now = 7)
        // A join whose full send never got as far as recording its attempt (a crash while exporting).
        a.driver.execute(null, "UPDATE sync_capture SET full_pending = 1", 0)
        net.set(METERED)

        assertStopsBeforeBulkTransfer(a, cloud)

        assertEquals(1L, a.capture().full_pending)
        assertNull(a.state(SYNC_STATE_KS_ATTEMPT), "no send was even prepared")
        assertTrue(a.outbox().isNotEmpty())

        goUnmeteredAndLetTheWaiterSync(net)

        assertCompletedByTheWaiter(a)
        assertEquals(0L, a.capture().full_pending)
        assertTrue(a.outbox().isEmpty())
    }

    @Test
    fun resumingAFullSendStopsBeforeItsUpload() = slowTest {
        val cloud = FakeCloudStorage()
        val net = Net()
        val w = writer("w", cloud)
        w.syncOk()
        val a = gated("a", cloud, net)
        a.db.insertFeed("fa", now = 1) // something the cloud lacks, so the join's full send has rows
        a.repo.testHook = { point, _ -> if (point == SyncHookPoint.BEFORE_SEND_UPLOAD) throw SimulatedCrash() }
        assertFailsWith<SimulatedCrash> { a.repo.sync() }
        a.restart()
        val attempt = assertNotNull(SendAttempt.decode(a.state(SYNC_STATE_KS_ATTEMPT)))
        assertTrue(attempt.full, "the interrupted send is the join's full send")
        net.set(METERED)

        assertStopsBeforeBulkTransfer(a, cloud)

        assertEquals(attempt, SendAttempt.decode(a.state(SYNC_STATE_KS_ATTEMPT)), "the attempt is kept for later")
        assertFalse(attempt.name.fileName in cloud.names())

        goUnmeteredAndLetTheWaiterSync(net)

        assertCompletedByTheWaiter(a)
        assertTrue(attempt.name.fileName in cloud.names(), "resumed under the same name")
        assertNull(a.state(SYNC_STATE_KS_ATTEMPT))
    }

    @Test
    fun aGenerationChangeStopsBeforeRejoining() = slowTest {
        val cloud = FakeCloudStorage()
        val net = Net()
        val (_, a) = joined(cloud, net)
        val oldGeneration = a.state(SYNC_STATE_KS_GENERATION)
        val oldId = a.deviceId()
        val newGeneration = ids()
        cloud.plantBase(newGeneration, ids(), emptyMap(), feedRow("fx"))
        cloud.put(SYNC_POINTER_PATH, SyncPointer.encode(newGeneration).encodeToByteArray())
        net.set(METERED)

        assertStopsBeforeBulkTransfer(a, cloud)

        assertEquals(oldGeneration, a.state(SYNC_STATE_KS_GENERATION), "not joined")
        assertEquals(oldId, a.deviceId())
        assertEquals(0L, a.capture().full_pending)
        assertFalse(a.db.hasFeed("fx"))

        goUnmeteredAndLetTheWaiterSync(net)

        assertCompletedByTheWaiter(a)
        assertEquals(newGeneration, a.state(SYNC_STATE_KS_GENERATION))
        assertNotEquals(oldId, a.deviceId())
        assertTrue(a.db.hasFeed("fx"))
    }

    @Test
    fun aCloneSeenInTheListingStopsBeforeRejoining() = slowTest {
        val cloud = FakeCloudStorage()
        val a = writer("a", cloud)
        a.syncOk()
        val net = Net()
        val copy = cloneOf(a, "copy", net)
        val shared = a.deviceId()
        a.db.insertFeed("fa", now = 5)
        a.syncOk() // a delta of the shared identity the copy never wrote
        copy.db.insertFeed("fc", now = 6)
        net.set(METERED)

        assertStopsBeforeBulkTransfer(copy, cloud)

        assertEquals(shared, copy.deviceId(), "not rejoined")
        assertFalse(copy.db.hasFeed("fa"))
        assertTrue(copy.outbox().isNotEmpty(), "nothing sent under the shared identity")

        goUnmeteredAndLetTheWaiterSync(net)

        assertCompletedByTheWaiter(copy)
        assertNotEquals(shared, copy.deviceId())
        assertTrue(copy.db.hasFeed("fa"))
        val b = writer("b", cloud)
        b.syncOk()
        assertTrue(b.db.hasFeed("fc"))
    }

    /**
     * A clone found only through a base (read in this very sync) stops the sync before the rejoin once
     * the network allows only deltas: the base's download already finished, so the network is switched
     * from inside it.
     */
    @Test
    fun aCloneSeenInABaseStopsBeforeRejoiningOnceTheNetworkTurnsMetered() = slowTest {
        val cloud = FakeCloudStorage().also { it.serverClock = { now } }
        val net = Net()
        val (_, a) = joined(cloud, net)
        val self = a.deviceId()
        val last = checkNotNull(a.state("ks_last_seq")).toLong()
        // A base covering deltas of a's own identity it never wrote: a copy restored from a backup.
        val base = cloud.plantBase(generationOf(cloud), ids(), mapOf(self to last + 3), feedRow("fromBase"))
        now += KS_DELTA_GRACE_MS // stale: the unknown base is fetched
        cloud.downloadHook = { if (it == base.fileName) net.set(METERED) }
        val createsBefore = cloud.createCount
        val lastSyncedBefore = a.state(SYNC_STATE_LAST_SYNCED_AT)

        val result = a.repo.sync(SyncTrigger.AUTOMATIC)

        cloud.downloadHook = null
        assertIs<Result.Ok<Unit>>(result)
        assertNull(a.repo.lastSyncError.value)
        assertEquals(self, a.deviceId(), "not rejoined")
        assertEquals(createsBefore, cloud.createCount, "nothing sent under the shared identity")
        assertTrue(a.repo.syncDeferredForNetwork.value)
        assertEquals(lastSyncedBefore, a.state(SYNC_STATE_LAST_SYNCED_AT))
        assertTrue(a.db.hasFeed("fromBase"), "the receive committed before the stop stays merged")

        goUnmeteredAndLetTheWaiterSync(net)

        assertCompletedByTheWaiter(a)
        assertNotEquals(self, a.deviceId())
    }

    @Test
    fun theFirstDeviceStopsBeforeCreatingAGeneration() = slowTest {
        val cloud = FakeCloudStorage()
        val net = Net(METERED)
        val a = gated("a", cloud, net)
        a.db.insertFeed("fa", now = 1)

        assertStopsBeforeBulkTransfer(a, cloud)

        assertTrue(cloud.names().isEmpty(), "no base, no pointer: ${cloud.names()}")
        assertNull(a.state(SYNC_STATE_KS_GENERATION))
        assertEquals(0L, a.capture().enabled, "not joined")

        goUnmeteredAndLetTheWaiterSync(net)

        assertCompletedByTheWaiter(a)
        assertNotNull(cloud.bytesOf(SYNC_POINTER_PATH))
        assertEquals(a.state(SYNC_STATE_KS_GENERATION), generationOf(cloud))
    }

    @Test
    fun aPreDeltaCloudStopsBeforeItsFileIsDownloaded() = slowTest {
        val cloud = FakeCloudStorage()
        val original = PreDeltaFiles.database(PreDeltaFiles.feed("lf1"))
        cloud.put(CLOUD_DB_GZ_PATH, original)
        val net = Net(METERED)
        val a = gated("a", cloud, net)

        assertStopsBeforeBulkTransfer(a, cloud)

        assertEquals(0, cloud.downloadCount)
        assertEquals(setOf(CLOUD_DB_GZ_NAME), cloud.names())
        assertFalse(a.db.hasFeed("lf1"))
        assertEquals(0L, a.capture().enabled)

        goUnmeteredAndLetTheWaiterSync(net)

        assertCompletedByTheWaiter(a)
        assertTrue(a.db.hasFeed("lf1"))
        assertTrue(PreDeltaFiles.isStub(cloud.bytesOf(CLOUD_DB_GZ_PATH)))
    }

    @Test
    fun theLegacyWatchStopsBeforeAbsorbingAFullDatabase() = slowTest {
        val cloud = FakeCloudStorage()
        val net = Net()
        val (_, a) = joined(cloud, net)
        // An older build wrote a full database where only the stub (or nothing) should be.
        cloud.put(CLOUD_DB_GZ_PATH, PreDeltaFiles.database(PreDeltaFiles.feed("late")))
        val legacyRev = cloud.files.getValue(CLOUD_DB_GZ_NAME).rev
        net.set(METERED)

        assertStopsBeforeBulkTransfer(a, cloud)

        assertFalse(a.db.hasFeed("late"))
        assertEquals(legacyRev, cloud.files.getValue(CLOUD_DB_GZ_NAME).rev, "left as it is")
        assertTrue(PreDeltaFiles.backups(cloud).isEmpty())

        goUnmeteredAndLetTheWaiterSync(net)

        assertCompletedByTheWaiter(a)
        assertTrue(a.db.hasFeed("late"))
        assertTrue(PreDeltaFiles.isStub(cloud.bytesOf(CLOUD_DB_GZ_PATH)))
        assertEquals(1, PreDeltaFiles.backups(cloud).size)
    }

    // ---- Manual syncs ----

    @Test
    fun aManualSyncOnAMeteredNetworkDownloadsTheBaseWhateverTheMode() = slowTest {
        for (mode in listOf(MeteredSyncMode.DELTAS_ONLY, MeteredSyncMode.NEVER)) {
            val cloud = FakeCloudStorage()
            val net = Net(mode = mode)
            val w = writer("w-$mode", cloud)
            w.db.insertFeed("fw", now = 1)
            w.syncOk()
            net.set(METERED)
            val a = gated("a-$mode", cloud, net)
            now += CLOCK_STEP_MS
            val downloads = recordDownloads(cloud)

            a.syncOk(SyncTrigger.MANUAL)

            cloud.downloadHook = null
            assertTrue(downloads.any(::isBase), "$mode: the base is downloaded: $downloads")
            assertTrue(a.db.hasFeed("fw"), "$mode")
            assertEquals(generationOf(cloud), a.state(SYNC_STATE_KS_GENERATION), "$mode")
            assertEquals(now.toString(), a.state(SYNC_STATE_LAST_SYNCED_AT), "$mode")
            assertFalse(a.repo.syncDeferredForNetwork.value, "$mode")
        }
    }

    // ---- Races, forced ----

    /**
     * A sync stopped before a bulk transfer raises what the deferral needs to [AutoSyncScope.FULL]
     * while the waiter of an earlier, outright deferral still waits for [AutoSyncScope.NO_BULK_TRANSFER]:
     * a network that then allows only deltas must not end the deferral or schedule a sync — only an
     * unrestricted one does.
     */
    @Test
    fun aFullDeferralRaisedWhileTheWaiterWaitsIsNotClearedByADeltasOnlyNetwork() = slowTest {
        val cloud = FakeCloudStorage() // no pointer: the sync would create a generation
        val net = Net(METERED)
        val a = gated("a", cloud, net)
        val gate = CompletableDeferred<Unit>()
        cloud.metadataHook = { if (it == SYNC_POINTER_PATH) gate.await() }

        // A sync that started while deltas were allowed, held before its first bulk-transfer check.
        val running = launch { a.repo.sync(SyncTrigger.AUTOMATIC) }
        runCurrent()
        assertEquals(1, cloud.pointerChecks)

        // Data Saver turns on: the next automatic sync is deferred outright, and its waiter starts.
        net.set(METERED_DATA_SAVER)
        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))
        runCurrent()
        assertTrue(a.repo.syncDeferredForNetwork.value)

        // The held sync goes on; the network (Data Saver) allows no bulk transfer, so it stops.
        gate.complete(Unit)
        running.join()
        cloud.metadataHook = null
        runCurrent()
        assertTrue(cloud.names().isEmpty())
        assertTrue(a.repo.syncDeferredForNetwork.value)

        // Data Saver off again: deltas only. Enough for the first deferral, not for the second.
        val checks = cloud.pointerChecks
        net.set(METERED)
        advanceTimeBy(SYNC_DEBOUNCE_MS * 2)
        runCurrent()
        assertTrue(a.repo.syncDeferredForNetwork.value, "a network allowing only deltas does not end a deferral that needs more")
        assertEquals(checks, cloud.pointerChecks, "no sync is scheduled")

        goUnmeteredAndLetTheWaiterSync(net)

        assertTrue(cloud.pointerChecks > checks)
        assertCompletedByTheWaiter(a)
        assertNotNull(cloud.bytesOf(SYNC_POINTER_PATH))
    }

    /**
     * The network turns metered (deltas only) while a base is downloading: that download finishes,
     * the next base is not started, and nothing of the receive is merged or recorded.
     */
    @Test
    fun aNetworkTurningMeteredDuringABaseDownloadStopsBeforeTheNextBase() = slowTest {
        val cloud = FakeCloudStorage().also { it.serverClock = { now } }
        val net = Net()
        val (_, a) = joined(cloud, net)
        val gen = generationOf(cloud)
        val b1 = cloud.plantBase(gen, ids(), emptyMap(), feedRow("one"))
        val b2 = cloud.plantBase(gen, ids(), emptyMap(), feedRow("two"))
        val (first, second) = listOf(b1, b2).sortedBy { it.fileName }
        now += KS_DELTA_GRACE_MS // stale: every unknown base is fetched
        val appliedBefore = a.db.sync_bookkeepingQueries.appliedAll().executeAsList()
        val cursorsBefore = a.db.sync_bookkeepingQueries.cursorAll().executeAsList()
        val basesBefore = a.state(SYNC_STATE_KS_BASES)
        val lastSyncedBefore = a.state(SYNC_STATE_LAST_SYNCED_AT)
        val release = CompletableDeferred<Unit>()
        val downloads = mutableListOf<String>()
        cloud.downloadHook = { name ->
            downloads += name
            if (name == first.fileName) release.await()
        }

        val syncing = launch { assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC)) }
        runCurrent()
        assertEquals(listOf(first.fileName), downloads.filter(::isBase), "the first base is downloading")
        net.set(METERED)
        release.complete(Unit)
        syncing.join()
        cloud.downloadHook = null

        assertEquals(listOf(first.fileName), downloads.filter(::isBase), "${second.fileName} is not started")
        assertFalse(a.db.hasFeed("one"), "the base already downloaded is not merged on its own")
        assertFalse(a.db.hasFeed("two"))
        assertEquals(appliedBefore, a.db.sync_bookkeepingQueries.appliedAll().executeAsList())
        assertEquals(cursorsBefore, a.db.sync_bookkeepingQueries.cursorAll().executeAsList())
        assertEquals(basesBefore, a.state(SYNC_STATE_KS_BASES))
        assertEquals(lastSyncedBefore, a.state(SYNC_STATE_LAST_SYNCED_AT))
        assertTrue(a.repo.syncDeferredForNetwork.value)
        assertTrue(
            a.tempDir.listFiles().orEmpty().none { it.name.startsWith("ks-") && it.name != SYNC_CACHE_DIR_NAME },
            "no download left behind outside the cache: ${a.tempDir.list()?.toList()}",
        )
        assertEquals(listOf(first.fileName), a.cachedNames(), "the base already downloaded is kept for the next sync")

        val retryDownloads = mutableListOf<String>()
        cloud.downloadHook = { retryDownloads += it }
        goUnmeteredAndLetTheWaiterSync(net)
        cloud.downloadHook = null

        assertCompletedByTheWaiter(a)
        assertTrue(a.db.hasFeed("one"))
        assertTrue(a.db.hasFeed("two"))
        assertEquals(listOf(second.fileName), retryDownloads.filter(::isBase), "the cached base is not downloaded again")
    }

    // ---- A send of many files, the network turning metered in the middle of it ----

    private val smallFiles = SendLimits(packed = 120_000, unpacked = 300_000, inlineBody = 50_000)

    private fun SyncDevice.library(articles: Int) {
        db.insertFeed("fl", now = 1)
        repeat(articles) {
            val text = Random(it).let { r -> String(CharArray(8_000) { 'a' + r.nextInt(26) }) }
            driver.execute(null, TransportFixtures.article("a${it + 100}", "fl", content = text), 0)
        }
    }

    private fun FakeCloudStorage.bodiesSent() = names().filter { BodyFileName.parse(it) != null }
        .flatMap { SyncFiles.query(checkNotNull(bytesOf(it)), "SELECT hash, seq FROM bodies") }.map { it.joinToString("|") }

    /** A first base stops before its next file, naming nothing in the pointer, and goes on from the body files it sent. */
    @Test
    fun aFirstBaseStopsBetweenItsFilesOnceTheNetworkTurnsMetered() = slowTest {
        for (stopAfter in listOf(SyncHookPoint.AFTER_BODY_UPLOAD, SyncHookPoint.AFTER_SEGMENT_UPLOAD)) {
            val cloud = FakeCloudStorage()
            val net = Net()
            val a = gated("a-$stopAfter", cloud, net).also { it.sendLimits = smallFiles }
            a.library(60)
            var sent = 0
            a.repo.testHook = { point, _ ->
                if (point == stopAfter) net.set(METERED)
                if (point == SyncHookPoint.AFTER_BODY_UPLOAD || point == SyncHookPoint.AFTER_SEGMENT_UPLOAD) sent++
            }

            val result = a.repo.sync(SyncTrigger.AUTOMATIC)
            a.repo.testHook = null

            assertIs<Result.Ok<Unit>>(result, "$stopAfter: $result")
            assertNull(a.repo.lastSyncError.value)
            assertTrue(a.repo.syncDeferredForNetwork.value)
            assertEquals(sent, cloud.names().size, "$stopAfter: nothing after the file being sent: ${cloud.names()}")
            assertNull(cloud.bytesOf(SYNC_POINTER_PATH))
            assertNull(a.state(SYNC_STATE_LAST_SYNCED_AT))

            goUnmeteredAndLetTheWaiterSync(net)

            assertCompletedByTheWaiter(a)
            val bodies = cloud.bodiesSent()
            assertEquals(60, bodies.toSet().size, "$stopAfter")
            assertEquals(bodies.toSet().size, bodies.size, "$stopAfter: no body is sent twice")
        }
    }

    /** What a join queued stops between two deltas; those sent stay sent, and the rest follows. */
    @Test
    fun aFullSendStopsBetweenItsDeltasOnceTheNetworkTurnsMetered() = slowTest {
        val cloud = FakeCloudStorage()
        val net = Net()
        writer("w", cloud).syncOk()
        val a = gated("a", cloud, net).also { it.sendLimits = smallFiles }
        a.library(60)
        a.repo.testHook = { point, _ -> if (point == SyncHookPoint.AFTER_SEND_COMMIT) net.set(METERED) }

        val result = a.repo.sync(SyncTrigger.AUTOMATIC)
        a.repo.testHook = null

        assertIs<Result.Ok<Unit>>(result, "$result")
        assertNull(a.repo.lastSyncError.value)
        assertTrue(a.repo.syncDeferredForNetwork.value)
        fun deltas() = cloud.names().mapNotNull(TransportFileName::parse).filter { it.kind == TransportFileKind.DELTA && it.device == a.deviceId() }
        assertEquals(1, deltas().size)
        assertEquals(1L, a.capture().full_pending)
        val left = a.outbox().size
        assertTrue(left in 1..60, "$left")

        goUnmeteredAndLetTheWaiterSync(net)

        assertCompletedByTheWaiter(a)
        assertTrue(deltas().size > 1)
        assertEquals(0L, a.capture().full_pending)
        val b = writer("b", cloud)
        b.syncOk()
        assertEquals(60, TransportFixtures.rows(b.file, "SELECT id FROM articles WHERE content IS NOT NULL").size)
    }

    /** The files in this device's download cache (`syncCacheDir`'s default, under its temp dir). */
    private fun SyncDevice.cachedNames(): List<String> =
        File(tempDir, SYNC_CACHE_DIR_NAME).list().orEmpty().sorted()

    private companion object {
        /** `SyncRepository`'s default `syncCacheDir`, relative to its temp dir. */
        const val SYNC_CACHE_DIR_NAME = "ks-cache"
    }
}
