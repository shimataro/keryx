package works.merc.keryx.app.domain

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeoutOrNull
import works.merc.keryx.app.core.AppNotification
import works.merc.keryx.app.core.AppNotificationAction
import works.merc.keryx.app.core.AppNotificationLevel
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.MeteredSyncMode
import works.merc.keryx.app.core.NetworkCondition
import works.merc.keryx.app.core.NotificationText
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SETTINGS_TAB_CLOUD_SYNC
import works.merc.keryx.app.core.SYNC_DEBOUNCE_MS
import works.merc.keryx.app.core.SYNC_DEFERRAL_WARNING_MS
import works.merc.keryx.app.insertFeed
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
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
    private var now = 1_700_000_000_000L
    private val clock = Clock { now }
    private val ids = idSource(Random(7))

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
    private suspend fun TestScope.synced(net: Net): SyncDevice {
        val a = gated(net)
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
        now += 7 * SYNC_DEFERRAL_WARNING_MS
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

        /** Virtual time; it passes only once nothing else can run. */
        val INTERRUPTION_TIMEOUT = 1.minutes
    }
}
