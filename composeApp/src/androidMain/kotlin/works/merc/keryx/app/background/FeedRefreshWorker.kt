package works.merc.keryx.app.background

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import org.koin.core.Koin
import org.koin.mp.KoinPlatform
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.SystemClock
import works.merc.keryx.app.core.errorOrNull
import works.merc.keryx.app.core.runCatchingUnlessCancelled
import works.merc.keryx.app.data.local.FtsManager
import works.merc.keryx.app.domain.SettingsRepository
import works.merc.keryx.app.domain.RefreshCycleRunner
import works.merc.keryx.app.domain.SyncTrigger
import works.merc.keryx.app.domain.checkForUpdateAndNotify
import works.merc.keryx.app.domain.maybeRebuildFtsIndex
import works.merc.keryx.app.domain.shouldCheckForUpdate
import works.merc.keryx.app.maintenanceGate
import works.merc.keryx.app.presentation.startup.AppStartup

private const val LOG_TAG = "FeedRefreshWorker"

/**
 * `WorkManager`'s periodic entry point for background feed refresh — the Android equivalent of
 * one iteration of desktop's `backgroundUpdateLoop` (a `RefreshCycleRunner` refresh-then-sync
 * cycle, then `checkForUpdateAndNotify` / `maybeRebuildFtsIndex` — the same commonMain
 * implementations desktop's `StartupTasks.kt` calls). `WorkManager`
 * instantiates this itself via its default `WorkerFactory` (reflection over the
 * `(Context, WorkerParameters)` constructor), so dependencies are resolved from
 * [KoinPlatform.getKoin] inside [doWork] instead of being constructor-injected — mirroring how
 * `KeryxApplication.onCreate` already resolves Koin.
 */
class FeedRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val koin = KoinPlatform.getKoin()
        val settingsRepository = koin.get<SettingsRepository>()
        // Nothing to do before Setup completes, as in runStartupMaintenance.
        if (!settingsRepository.isSetupComplete()) return Result.success()
        // runAndroidStartupTasks may already be running the same sequence (the Activity started
        // right as this periodic wakeup fired) — skip rather than duplicate the work; the next
        // periodic run picks it up.
        return maintenanceGate.runIfFree { refresh(koin, settingsRepository) } ?: Result.success()
    }

    private suspend fun refresh(koin: Koin, settingsRepository: SettingsRepository): Result =
        try {
            // Opened through AppStartup, so an open this job achieves also releases what waits for it —
            // KeryxApplication's search-index backfill — even after AppStartup's own open failed. A
            // failure is caught below and retried, as when the cycle's first statement failed to open it.
            koin.get<AppStartup>().openDatabaseAndAwait()
            // The refresh indexes what it stores, which needs the search table. KeryxApplication's
            // backfill creates it, but runs beside this job rather than before it, so this job may get
            // to its refresh first. It waits for the table alone: a single sqlite_master lookup once the
            // table exists. Best effort: a failure is logged and the cycle still runs, since a refresh
            // that indexes nothing and the sync do not need the table.
            runCatchingUnlessCancelled { createSearchTableIfAbsent(koin) }
                .onFailure { Log.warn(LOG_TAG, "Could not prepare the search index; refreshing anyway", it) }
            // One RefreshCycleRunner cycle (refresh, notify, then sync if connected), so the gap
            // between the refresh and the sync isn't mistaken for idle (e.g. by a pull-to-refresh
            // joining this run). No `step` wrapper: an exception here is caught below and retried.
            val syncResult = koin.get<RefreshCycleRunner>().run(trigger = SyncTrigger.AUTOMATIC)
            // Retry only the failure category error-design.md documents as auto-retryable
            // (CloudStorageException) — CloudAuthException/SchemaVersionException/
            // CloudDataIncompatibleException are permanent until the user acts, and retrying them
            // would just burn battery on a doomed repeat attempt (already recorded in the
            // notification center by SyncRepository itself). A `null` result means no provider is
            // connected, so there is nothing to retry.
            val retrySync = syncResult?.errorOrNull is CloudStorageException
            // Mirrors the shared backgroundUpdateLoop (domain/BackgroundRefreshLoop.kt), which only
            // rechecks for an update once the user's configured interval has elapsed — unlike this
            // worker's own refresh cadence, which WorkManager floors at 15 minutes regardless of
            // that setting.
            val settings = settingsRepository.getLocalSettings()
            if (shouldCheckForUpdate(SystemClock.nowMillis(), settings.lastUpdateCheckAt, settings.updateCheckIntervalHours)) {
                checkForUpdateAndNotify(koin)
            }
            maybeRebuildFtsIndex(koin)
            if (retrySync) Result.retry() else Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.error(LOG_TAG, "Background feed refresh failed", e)
            Result.retry()
        }
}

/**
 * Creates the search table if it does not exist yet, and starts backfilling it on the app scope without
 * waiting for that. Both run on the app scope: the table's existence is what tells every later call the
 * backfill is done, so stopping the worker must not stop the backfill once the table is there.
 */
private suspend fun createSearchTableIfAbsent(koin: Koin) {
    val scope = koin.get<CoroutineScope>()
    val fts = koin.get<FtsManager>()
    scope.async {
        if (fts.exists()) return@async
        fts.createTable()
        // Not a child of this async: the worker waits for the table, not for the backfill.
        scope.launch {
            runCatchingUnlessCancelled { fts.indexMissing() }
                .onFailure { Log.warn(LOG_TAG, "Backfilling the search index failed", it) }
        }
    }.await()
}
