package works.merc.keryx.app.domain

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeoutOrNull
import works.merc.keryx.app.core.AppNotification
import works.merc.keryx.app.core.AppNotificationAction
import works.merc.keryx.app.core.AppNotificationLevel
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.CloudDataIncompatibleException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.MeteredSyncMode
import works.merc.keryx.app.core.NetworkCondition
import works.merc.keryx.app.core.NotificationText
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SETTINGS_TAB_CLOUD_SYNC
import works.merc.keryx.app.core.SYNC_DEBOUNCE_MS
import works.merc.keryx.app.core.SYNC_DEFERRAL_WARNING_MS
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.insertFeed
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * The [NotificationText.SyncDeferredLong] warning [SyncRepository] raises when a sync is deferred for
 * the network and no sync has completed for [SYNC_DEFERRAL_WARNING_MS]: posted once, kept while the
 * deferral lasts, and withdrawn by a completed sync or a cleared deferral — never posted after the
 * sync that made its judgement stale has withdrawn it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncDeferralWarningTest {

    private val devices = mutableListOf<SyncDevice>()
    private var now = START_MILLIS
    private val clock = Clock { now }
    private val ids = idSource(Random(ID_SEED))

    @AfterTest
    fun tearDown() {
        devices.forEach { it.close() }
    }

    /** A device whose automatic sync follows [net]; "Automatic sync over mobile data" is [Net]'s own. */
    private fun TestScope.gated(net: Net, cloud: FakeCloudStorage = FakeCloudStorage()): SyncDevice =
        SyncDevice(
            "a", cloud, clock, backgroundScope, ids,
            compactionAllowed = { false },
            automaticSyncScopeFlow = net.flow,
        ).also(devices::add)

    /** A device that completed a sync at the current time, on an unrestricted network. */
    private suspend fun TestScope.synced(net: Net, cloud: FakeCloudStorage = FakeCloudStorage()): SyncDevice {
        val a = gated(net, cloud)
        a.db.insertFeed("fa", now = 1)
        assertIs<Result.Ok<Unit>>(a.repo.sync())
        assertEquals(now, a.repo.lastSyncedAt())
        return a
    }

    private suspend fun SyncDevice.automatic() {
        now += CLOCK_STEP_MS
        assertIs<Result.Ok<Unit>>(repo.sync(SyncTrigger.AUTOMATIC), label)
    }

    private fun SyncDevice.deferralWarnings(): List<AppNotification> =
        notificationCenter.items.value.filter { it.text == NotificationText.SyncDeferredLong }

    private fun SyncDevice.assertOneWarning() {
        val warning = deferralWarnings().singleOrNull()
        assertNotNull(warning, "exactly one deferral warning: ${deferralWarnings()}")
        assertEquals(AppNotificationLevel.WARNING, warning.level)
        assertEquals(AppNotificationAction.ShowSettingsTab(SETTINGS_TAB_CLOUD_SYNC), warning.action)
    }

    private fun SyncDevice.assertNoWarning() {
        assertEquals(emptyList(), deferralWarnings())
    }

    /** A network on which "Never" holds back every automatic sync at its entry. */
    private fun neverOnMetered() = Net(mode = MeteredSyncMode.NEVER)

    // ---- When it is posted ----

    @Test
    fun aDeferralADayAfterTheLastCompletedSyncWarnsOnce() = slowTest {
        val net = neverOnMetered()
        val a = synced(net)
        now += SYNC_DEFERRAL_WARNING_MS
        net.set(METERED)

        a.automatic()

        assertTrue(a.repo.syncDeferredForNetwork.value)
        a.assertOneWarning()
    }

    @Test
    fun aDeferralWithinADayOfTheLastCompletedSyncDoesNotWarn() = slowTest {
        val net = neverOnMetered()
        val a = synced(net)
        net.set(METERED)
        val syncedAt = a.repo.lastSyncedAt()!!

        // automatic() steps the clock first, so this deferral lands 1 ms short of the threshold.
        now = syncedAt + SYNC_DEFERRAL_WARNING_MS - 1 - CLOCK_STEP_MS
        a.automatic()
        assertTrue(a.repo.syncDeferredForNetwork.value)
        a.assertNoWarning()

        // Exactly at the threshold, the next deferral warns.
        now = syncedAt + SYNC_DEFERRAL_WARNING_MS - CLOCK_STEP_MS
        a.automatic()
        a.assertOneWarning()
    }

    @Test
    fun aDeviceThatNeverCompletedASyncDoesNotWarn() = slowTest {
        val net = neverOnMetered()
        net.set(METERED)
        val a = gated(net)
        a.db.insertFeed("fa", now = 1)

        a.automatic()
        now += AWAY_FOR_A_WEEK_MS
        a.automatic()

        assertNull(a.repo.lastSyncedAt())
        assertTrue(a.repo.syncDeferredForNetwork.value)
        a.assertNoWarning()
    }

    @Test
    fun repeatedDeferralsKeepOneWarning() = slowTest {
        val net = neverOnMetered()
        val a = synced(net)
        now += SYNC_DEFERRAL_WARNING_MS
        net.set(METERED)

        repeat(4) {
            a.automatic()
            now += SYNC_DEFERRAL_WARNING_MS
        }

        a.assertOneWarning()
    }

    /** A sync that stops before a bulk transfer (here the full send) records its deferral the same way. */
    @Test
    fun aStopBeforeABulkTransferADayAfterTheLastCompletedSyncWarns() = slowTest {
        val net = Net() // "Changes only"
        val a = synced(net)
        a.db.insertFeed("fb", now = 2)
        a.driver.execute(null, "UPDATE sync_capture SET full_pending = 1", 0)
        now += SYNC_DEFERRAL_WARNING_MS
        net.set(METERED)

        a.automatic()

        assertTrue(a.repo.syncDeferredForNetwork.value, "stopped before the full send")
        a.assertOneWarning()
    }

    // ---- When it is withdrawn ----

    @Test
    fun aCompletedSyncOnAnUnrestrictedNetworkWithdrawsTheWarning() = slowTest {
        val net = neverOnMetered()
        val a = synced(net)
        now += SYNC_DEFERRAL_WARNING_MS
        net.set(METERED)
        a.automatic()
        a.assertOneWarning()

        net.set(NetworkCondition.UNRESTRICTED)
        a.automatic()

        assertEquals(now, a.repo.lastSyncedAt())
        a.assertNoWarning()
    }

    @Test
    fun aCompletedManualSyncOnTheMeteredNetworkWithdrawsTheWarning() = slowTest {
        val net = neverOnMetered()
        val a = synced(net)
        now += SYNC_DEFERRAL_WARNING_MS
        net.set(METERED)
        a.automatic()
        a.assertOneWarning()

        now += CLOCK_STEP_MS
        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.MANUAL))

        assertEquals(now, a.repo.lastSyncedAt())
        a.assertNoWarning()
    }

    @Test
    fun aDisconnectWithdrawsTheWarning() = slowTest {
        val net = neverOnMetered()
        val a = synced(net)
        now += SYNC_DEFERRAL_WARNING_MS
        net.set(METERED)
        a.automatic()
        a.assertOneWarning()

        a.repo.clearSyncFailureState()

        assertFalse(a.repo.syncDeferredForNetwork.value)
        a.assertNoWarning()
    }

    /** Also when the bookkeeping cannot be cleared; but a connect that fails there leaves the connection, and its warning. */
    @Test
    fun aDisconnectThatFailsToClearTheBookkeepingWithdrawsTheWarning() = slowTest {
        val net = neverOnMetered()
        val a = synced(net)
        now += SYNC_DEFERRAL_WARNING_MS
        net.set(METERED)
        a.automatic()
        a.assertOneWarning()
        a.driver.execute(null, "CREATE TRIGGER fail_clear BEFORE DELETE ON sync_state BEGIN SELECT RAISE(ABORT, 'disk full'); END", 0)

        assertFails { a.repo.clearSyncFailureState { error("not reached") } }
        a.assertOneWarning()
        assertTrue(a.repo.syncDeferredForNetwork.value)

        assertTrue(assertFails { a.repo.clearSyncFailureState(changeEvenIfNotCleared = true) }.message.orEmpty().contains("disk full"))
        assertFalse(a.repo.syncDeferredForNetwork.value)
        a.assertNoWarning()
    }

    /** A sync of the new connection that is deferred while the connection changes keeps its deferral. */
    @Test
    fun aDeferralRaisedWhileTheConnectionChangesIsNotDroppedWithTheOldOne() = slowTest {
        val net = neverOnMetered()
        val a = synced(net)
        net.set(METERED)
        coroutineScope {
            a.repo.clearSyncFailureState {
                // Runs on the spot until it is deferred, or until it waits for the change to end.
                launch(Dispatchers.Unconfined) { a.automatic() }
            }
        }
        assertTrue(a.repo.syncDeferredForNetwork.value)
    }

    /** A successful reset records `last_synced_at` as a completed sync does, so the warning goes. */
    @Test
    fun aSuccessfulResetWithdrawsTheWarning() = slowTest {
        val net = neverOnMetered()
        val a = synced(net)
        now += SYNC_DEFERRAL_WARNING_MS
        net.set(METERED)
        a.automatic()
        a.assertOneWarning()

        now += CLOCK_STEP_MS
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())

        assertEquals(now, a.repo.lastSyncedAt())
        a.assertNoWarning()
    }

    /** A failed reset recorded no sync, so "no sync for a day" still holds and the warning stays. */
    @Test
    fun aFailedResetKeepsTheWarning() = slowTest {
        val net = neverOnMetered()
        val cloud = FakeCloudStorage()
        val a = synced(net, cloud)
        now += SYNC_DEFERRAL_WARNING_MS
        net.set(METERED)
        a.automatic()
        a.assertOneWarning()
        val syncedAt = a.repo.lastSyncedAt()

        // The reset's first cloud call is the pointer's metadata read.
        val pathsRead = mutableListOf<String>()
        cloud.metadataHook = { path -> pathsRead += path }
        cloud.queueMetadata(Result.Err(CloudStorageException("pointer metadata failed")))
        now += CLOCK_STEP_MS
        val result = a.repo.resetCloudData()

        assertIs<Result.Err>(result)
        assertIs<CloudStorageException>(result.exception)
        assertEquals(listOf(SYNC_POINTER_PATH), pathsRead, "the failure hit the pointer read, and nothing after it")
        assertEquals(syncedAt, a.repo.lastSyncedAt(), "the failed reset recorded no sync")
        a.assertOneWarning()
    }

    /**
     * A reset that succeeds withdraws the warning even when it is cancelled while it waits for the
     * deferral lock to do so. Forced order: reset R is held at its first cloud call (the pointer's
     * metadata), holding the sync lock; an automatic sync D is deferred at its entry — which takes
     * only the deferral lock, not the sync lock — and held after it judged the warning due (R has not
     * recorded `last_synced_at` yet) and before it posts it, holding the deferral lock; R is let go
     * and runs to the point where it waits for that lock to withdraw the warning; R is cancelled
     * there; D posts. Only R's withdrawal can then remove the warning, and the cancellation must not
     * skip it.
     */
    @Test
    fun aSuccessfulResetCancelledWhileWaitingToWithdrawStillWithdrawsTheWarning() = slowTest {
        val net = Net()
        val cloud = FakeCloudStorage()
        val a = synced(net, cloud)
        now += SYNC_DEFERRAL_WARNING_MS
        val release = CompletableDeferred<Unit>()
        var heldAtPointer = false
        cloud.metadataHook = { path ->
            if (path == SYNC_POINTER_PATH) {
                cloud.metadataHook = null
                heldAtPointer = true
                release.await()
            }
        }
        val reset = async { a.repo.resetCloudData() }
        runCurrent()
        assertTrue(heldAtPointer, "the reset is held at its pointer read, inside the sync lock")
        net.set(METERED_DATA_SAVER)

        var resetFinishedFirst = true
        var resetReachedItsEnd = false
        a.repo.beforeDeferralWarningPosted = {
            a.repo.beforeDeferralWarningPosted = null
            release.complete(Unit)
            // Virtual time passes only once nothing else can run: the reset has then gone as far as
            // it can, which is waiting for the deferral lock this hook holds.
            resetFinishedFirst = withTimeoutOrNull(INTERRUPTION_TIMEOUT) { reset.join() } != null
            resetReachedItsEnd = a.repo.lastSyncedAt() == now
            reset.cancel()
        }

        a.automatic()
        reset.join()
        runCurrent()

        assertFalse(resetFinishedFirst, "the reset is waiting for the deferral lock")
        assertTrue(resetReachedItsEnd, "the reset completed its work and recorded last_synced_at")
        assertTrue(reset.isCancelled, "the reset was cancelled")
        assertTrue(a.repo.syncDeferredForNetwork.value, "the automatic sync was deferred")
        a.assertNoWarning()
    }

    /**
     * The network turning unrestricted only lets the waiter drop the deferral and schedule a sync; no
     * sync has completed yet, so the warning stays until the scheduled one does. The scheduled sync
     * waits out [SYNC_DEBOUNCE_MS] of virtual time, which `runCurrent` never advances, so the state in
     * between is held deterministically.
     */
    @Test
    fun theWarningStaysWhenTheNetworkRecoversUntilTheScheduledSyncCompletes() = slowTest {
        val net = neverOnMetered()
        val a = synced(net)
        now += SYNC_DEFERRAL_WARNING_MS
        net.set(METERED)
        a.automatic()
        a.assertOneWarning()
        val syncedAt = a.repo.lastSyncedAt()

        net.set(NetworkCondition.UNRESTRICTED)
        runCurrent()

        assertFalse(a.repo.syncDeferredForNetwork.value, "the waiter dropped the deferral")
        assertEquals(syncedAt, a.repo.lastSyncedAt(), "no sync has completed yet")
        a.assertOneWarning()

        now += CLOCK_STEP_MS
        advanceTimeBy(SYNC_DEBOUNCE_MS + 1)
        runCurrent()

        assertEquals(now, a.repo.lastSyncedAt(), "the scheduled sync completed")
        a.assertNoWarning()
    }

    // ---- The judgement and the post are one step ----

    /**
     * An automatic sync deferred at its entry with an old `last_synced_at` is held after it judged the
     * warning due and before it posts it, and a manual sync is started there. The manual sync must not
     * be able to complete (and withdraw) first: the post landing after it would leave a warning that
     * a completed sync contradicts, with nothing left to withdraw it.
     */
    @Test
    fun aCompletingSyncCannotRunBetweenTheWarningJudgementAndItsPost() = slowTest {
        val net = Net()
        val a = synced(net)
        now += SYNC_DEFERRAL_WARNING_MS
        net.set(METERED_DATA_SAVER)
        val manual = interruptBeforeWarningPosted(a) {
            async { assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.MANUAL)) }
        }

        a.automatic()
        manual.job.join()
        runCurrent()

        assertTrue(manual.started, "the hook ran")
        assertFalse(manual.finishedFirst, "the manual sync completed before the warning was posted")
        assertEquals(now, a.repo.lastSyncedAt(), "the manual sync completed")
        a.assertNoWarning()
    }

    /**
     * The `last_synced_at` read the warning's judgement makes is best-effort: when it fails, the
     * deferral is still recorded and its waiter still started, so the sync is scheduled once the
     * network allows it. (Judging before the waiter was started, or letting the failure out, left the
     * deferral flagged with nothing to resume it.)
     */
    @Test
    fun aFailingLastSyncedReadDoesNotBreakTheDeferralItsWaiterOrTheWarningCheck() = slowTest {
        val net = neverOnMetered()
        val a = synced(net)
        now += SYNC_DEFERRAL_WARNING_MS
        net.set(METERED)

        // The table is renamed (not dropped) so that nothing is lost and its name can be restored.
        a.driver.execute(null, "ALTER TABLE sync_state RENAME TO sync_state_hidden", 0)
        try {
            a.automatic()
        } finally {
            a.driver.execute(null, "ALTER TABLE sync_state_hidden RENAME TO sync_state", 0)
        }
        assertTrue(a.repo.syncDeferredForNetwork.value, "the deferral is recorded")
        a.assertNoWarning()

        net.set(NetworkCondition.UNRESTRICTED)
        runCurrent()
        assertFalse(a.repo.syncDeferredForNetwork.value, "the waiter dropped the deferral")
        now += CLOCK_STEP_MS
        advanceTimeBy(SYNC_DEBOUNCE_MS + 1)
        runCurrent()

        assertEquals(now, a.repo.lastSyncedAt(), "the scheduled sync completed")
        a.assertNoWarning()
    }

    /**
     * A failure that suspends automatic syncing leaves nothing to resume the deferral, so the warning
     * about it goes with it.
     */
    @Test
    fun aFailureThatSuspendsAutomaticSyncWithdrawsTheWarning() = slowTest {
        val net = neverOnMetered()
        val cloud = FakeCloudStorage()
        val a = synced(net, cloud)
        now += SYNC_DEFERRAL_WARNING_MS
        net.set(METERED)
        a.automatic()
        a.assertOneWarning()

        net.set(NetworkCondition.UNRESTRICTED)
        val corrupt = TransportFileName(generationOf(cloud), TransportFileKind.DELTA, ids(), 1, now, "0123456789ab")
        cloud.put(corrupt.fileName, "not gzip".encodeToByteArray())
        now += CLOCK_STEP_MS
        val result = a.repo.sync(SyncTrigger.AUTOMATIC)

        assertIs<Result.Err>(result)
        assertIs<CloudDataIncompatibleException>(result.exception)
        assertTrue(a.repo.autoSyncSuspended.value)
        a.assertNoWarning()
    }

    /**
     * A sync that completes withdraws the warning even when it is cancelled while it waits for the
     * deferral lock to do so. Forced order: manual sync S is held after it started (it read the
     * deferral generation) and before its send; an automatic sync D is deferred at its entry and
     * held after it judged the warning due and before it posts it, holding the lock; S is let go and
     * runs to the point where it waits for that lock to settle; S is cancelled there; D posts. S's
     * settle then finds the deferral newer than the one it started with and leaves it, so only its
     * withdrawal after a completed sync can remove the warning — which must not be skipped by the
     * cancellation.
     */
    @Test
    fun aCompletedSyncCancelledWhileWaitingToSettleStillWithdrawsTheWarning() = slowTest {
        val net = Net()
        val a = synced(net)
        a.db.insertFeed("fb", now = 2)
        now += SYNC_DEFERRAL_WARNING_MS
        val release = CompletableDeferred<Unit>()
        var heldAtSend = false
        a.repo.testHook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_SEND_UPLOAD) {
                a.repo.testHook = null
                heldAtSend = true
                release.await()
            }
        }
        val manual = async { a.repo.sync(SyncTrigger.MANUAL) }
        runCurrent()
        assertTrue(heldAtSend, "the manual sync is held before its send, after reading the deferral generation")
        net.set(METERED_DATA_SAVER)

        var manualFinishedFirst = true
        var manualReachedItsEnd = false
        a.repo.beforeDeferralWarningPosted = {
            a.repo.beforeDeferralWarningPosted = null
            release.complete(Unit)
            // Virtual time passes only once nothing else can run: the manual sync has then gone as
            // far as it can, which is waiting for the deferral lock this hook holds.
            manualFinishedFirst = withTimeoutOrNull(INTERRUPTION_TIMEOUT) { manual.join() } != null
            manualReachedItsEnd = a.repo.lastSyncedAt() == now
            manual.cancel()
        }

        a.automatic()
        manual.join()
        runCurrent()

        assertFalse(manualFinishedFirst, "the manual sync is waiting for the deferral lock")
        assertTrue(manualReachedItsEnd, "the manual sync completed its work and recorded last_synced_at")
        a.assertNoWarning()
    }

    /** What [interruptBeforeWarningPosted] started, and whether it finished before the post. */
    private class Interruption {
        lateinit var job: Job
        var started = false
        var finishedFirst = false
    }

    /**
     * Holds [device]'s next deferral right before it posts the warning, starts [start] there, and lets
     * the deferral go on once that has finished — or once it can make no progress (the scheduler
     * idles, so the virtual-time timeout fires), which is what holding the deferral lock there must
     * cause. One-shot.
     */
    private fun interruptBeforeWarningPosted(device: SyncDevice, start: () -> Job): Interruption {
        val interruption = Interruption()
        device.repo.beforeDeferralWarningPosted = {
            device.repo.beforeDeferralWarningPosted = null
            interruption.started = true
            val job = start()
            interruption.job = job
            interruption.finishedFirst = withTimeoutOrNull(INTERRUPTION_TIMEOUT) { job.join() } != null
        }
        return interruption
    }

    private companion object {
        const val CLOCK_STEP_MS = 1_000L
        const val START_MILLIS = 1_700_000_000_000L
        const val ID_SEED = 7

        /** Away for a week: far past the threshold, however many deferrals it takes to get there. */
        const val AWAY_FOR_A_WEEK_MS = 7 * SYNC_DEFERRAL_WARNING_MS

        /** Virtual time; it passes only once nothing else can run. */
        val INTERRUPTION_TIMEOUT = 1.minutes
    }
}
