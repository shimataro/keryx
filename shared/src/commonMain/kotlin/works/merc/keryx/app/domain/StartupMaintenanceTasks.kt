package works.merc.keryx.app.domain

import kotlinx.coroutines.CancellationException
import org.koin.core.Koin
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.ErrorKind
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.MILLIS_PER_DAY
import works.merc.keryx.app.core.SystemClock
import works.merc.keryx.app.data.local.FtsManager
import works.merc.keryx.app.platform.SelfUpdateCheckSupport

private const val LOG_TAG = "StartupMaintenanceTasks"

/**
 * Runs one startup/background maintenance step, isolating its failure from the other steps in the
 * same sequence: an exception here is logged and swallowed so the caller can move on to the next
 * step regardless. [CancellationException] is rethrown rather than swallowed — catch order matters
 * here, since it is itself an [Exception] — because it signals the calling scope was cancelled
 * (e.g. the hosting Activity was destroyed), not that this particular step failed.
 *
 * Kept as a plain commonMain function rather than inlined at each call site — desktop's
 * `StartupTasks.kt` and Android's `AndroidStartupTasks.kt` both call this for every step of their
 * own maintenance sequence — partly so the two platforms share one isolation behavior instead of
 * two hand-written copies, and partly so it is unit-testable without an `androidUnitTest` source
 * set (this module has none) — the same reason [BackgroundRefreshSchedule] is a pure commonMain
 * mapping.
 */
suspend fun runMaintenanceStep(name: String, step: suspend () -> Unit) {
    try {
        step()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.error(LOG_TAG, "Startup task '$name' failed", e)
    }
}

/**
 * The maintenance sequence desktop's `StartupTasks.kt` and Android's `AndroidStartupTasks.kt` both
 * run at startup, sharing this one implementation rather than each hand-writing the same five
 * [runMaintenanceStep] calls: initial cloud sync, feed refresh (the two run as one
 * [RefreshCycleRunner] cycle), cache cleanup, update check, FTS heal. Each caller wraps this with whatever else its own platform needs before/after it (desktop's
 * macOS translocation warning and stale-self-replace-artifact cleanup run before this; Android's
 * [MaintenanceGate] wraps around the call instead).
 *
 * None of it is useful before Setup completes (no feeds to refresh, no sync configured), and what a step
 * records ("last ran at") is not persisted until then — hence the gate below, checked before anything
 * else runs. It is deliberately not itself a [runMaintenanceStep]: it is control flow for
 * the whole sequence, not a step that can independently fail.
 *
 * The cache cleanup comes after the cycle, and with a provider connected only if this cycle received what the cloud
 * holds ([cleanUpArticleCacheAfterCycle]): it judges an article by when it was last seen in its feed, which on a device
 * that was off for a month is a month ago although other devices still see it — and its deletion would reach them.
 */
suspend fun runStartupMaintenance(koin: Koin) {
    if (!koin.get<SettingsRepository>().isSetupComplete()) return
    // Read before the cycle. When it cannot be read, nothing tells whether the cleanup is safe, so it waits.
    var before: ConnectionBeforeCycle? = null
    runMaintenanceStep("connectionCheck") { before = connectionBeforeCycle(koin) }
    // Sync-then-refresh here (the reverse of the other callers), but still one cycle for
    // ActivityCenter's busy checks. Each stage keeps its own failure isolation through `step`; the
    // outer step only covers resolving the runner itself.
    runMaintenanceStep("refreshCycle") {
        koin.get<RefreshCycleRunner>().run(
            order = RefreshCycleRunner.CycleOrder.SYNC_THEN_REFRESH,
            trigger = SyncTrigger.AUTOMATIC,
            step = ::runMaintenanceStep,
        )
    }
    before?.let { runMaintenanceStep("cacheCleanup") { cleanUpArticleCacheAfterCycle(koin, it) } }
    runMaintenanceStep("updateCheck") { checkForUpdateAndNotify(koin) }
    runMaintenanceStep("ftsRebuild") { maybeRebuildFtsIndex(koin) }
}

/** What [cleanUpArticleCacheAfterCycle] compares with: the state before the startup cycle. */
internal class ConnectionBeforeCycle(val connected: Boolean, val completedReceives: CompletedReceives)

internal fun connectionBeforeCycle(koin: Koin): ConnectionBeforeCycle {
    val syncRepository = koin.get<SyncRepository>()
    return ConnectionBeforeCycle(syncRepository.isConnected(), syncRepository.completedReceives.value)
}

/**
 * [cleanUpArticleCacheIfDue], unless a provider is or was connected and no receive over the current connection has completed since [before]: this
 * device's articles may then look expired only because it has not heard from the others. A skipped cleanup records
 * nothing, so the next startup tries again.
 *
 * The connection is held until the articles are deleted: switched in between, a receive over the old one would allow
 * deletions the new one's devices get, before anything was received from them.
 */
internal suspend fun cleanUpArticleCacheAfterCycle(koin: Koin, before: ConnectionBeforeCycle) {
    val syncRepository = koin.get<SyncRepository>()
    syncRepository.withConnectionHeld { cleanUpArticleCacheIfReceived(koin, syncRepository, before) }
}

private fun cleanUpArticleCacheIfReceived(koin: Koin, syncRepository: SyncRepository, before: ConnectionBeforeCycle) {
    val received = syncRepository.completedReceives.value.anySince(before.completedReceives)
    if ((before.connected || syncRepository.isConnected()) && !received) {
        Log.info(LOG_TAG, "Cache cleanup skipped: no sync has received the cloud's changes since startup")
        return
    }
    // A cleanup is what gets a device out of this error, and its message asks for a restart to run one.
    cleanUpArticleCacheIfDue(koin, evenIfRecent = syncRepository.lastSyncError.value == ErrorKind.CLOUD_DATA_TOO_LARGE)
}

/**
 * Soft-deletes expired cached articles once per day (gated on [works.merc.keryx.app.data.local.db.LocalSettings.lastCacheCleanupAt],
 * mirroring [maybeRebuildFtsIndex]'s own 24h gate), or, with [evenIfRecent], however recent the last cleanup is.
 */
internal fun cleanUpArticleCacheIfDue(koin: Koin, evenIfRecent: Boolean = false) {
    val settingsRepository = koin.get<SettingsRepository>()
    val now = koin.get<Clock>().nowMillis()
    val last = settingsRepository.getLocalSettings().lastCacheCleanupAt
    if (!evenIfRecent && last != null && now - last < MILLIS_PER_DAY) return
    val days = settingsRepository.getCacheRetentionDays()
    koin.get<ArticleRepository>().deleteExpiredArticles(days)
    settingsRepository.mutateLocalSettings { it.copy(lastCacheCleanupAt = now) }
}

/**
 * Checks for an available application update on the automatic/background schedule.
 *
 * The check itself, and posting/replacing the update-related notification-center row, are entirely
 * [UpdateRepository]'s responsibility now — this only adds the one thing specific to the
 * *automatic* schedule: stamping [works.merc.keryx.app.data.local.db.LocalSettings.lastUpdateCheckAt]
 * (a manual "check for update" in Settings deliberately never touches it — see
 * [works.merc.keryx.app.ui.settings.SettingsViewModel.checkForUpdate]'s own KDoc).
 *
 * @param koin The dependency injection container used to resolve [SelfUpdateCheckSupport],
 *   [UpdateRepository], and [SettingsRepository].
 */
suspend fun checkForUpdateAndNotify(koin: Koin) {
    if (!koin.get<SelfUpdateCheckSupport>().isSupported()) return
    koin.get<UpdateRepository>().check()
    koin.get<SettingsRepository>().mutateLocalSettings { it.copy(lastUpdateCheckAt = SystemClock.nowMillis()) }
}

/**
 * Rebuilds the full FTS index when the application is idle and at least 24 hours have passed since the previous rebuild.
 *
 * "Idle" is [ActivitySnapshot.idle]: no sync, no feed refresh, and no refresh-then-sync cycle
 * ([ActivitySnapshot.refreshCycleRunning]) is in flight — the last covers the gap between a cycle's
 * refresh and its sync, where the other two flags are both down.
 */
suspend fun maybeRebuildFtsIndex(koin: Koin) {
    val activityCenter = koin.get<ActivityCenter>()
    if (!activityCenter.activity.value.idle) return
    val settingsRepository = koin.get<SettingsRepository>()
    val now = SystemClock.nowMillis()
    val last = settingsRepository.getLocalSettings().lastFtsRebuiltAt
    if (last != null && now - last < MILLIS_PER_DAY) return
    koin.get<FtsManager>().rebuildIndex()
    settingsRepository.mutateLocalSettings { it.copy(lastFtsRebuiltAt = now) }
}
