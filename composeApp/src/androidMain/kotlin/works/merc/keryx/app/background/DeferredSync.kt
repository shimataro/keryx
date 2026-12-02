package works.merc.keryx.app.background

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withContext
import org.koin.core.Koin
import org.koin.mp.KoinPlatform
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.errorOrNull
import works.merc.keryx.app.domain.NetworkUsagePolicy
import works.merc.keryx.app.domain.SettingsRepository
import works.merc.keryx.app.domain.SyncRepository
import works.merc.keryx.app.domain.SyncTrigger
import works.merc.keryx.app.platform.AndroidAppContext

private const val DEFERRED_SYNC_WORK_NAME = "deferred_sync"
private const val LOG_TAG = "DeferredSync"

/**
 * Hands a sync deferred for the network ([SyncRepository.syncDeferredForNetwork]) to `WorkManager`,
 * so it runs once the device reaches a network that allows it even if the app has been closed by
 * then — `SyncRepository`'s own in-process waiter only covers the time the process stays alive.
 *
 * Each time the flag goes up, a unique one-time [DeferredSyncWorker] is enqueued, constrained to
 * [NetworkType.UNMETERED] unless the user lets automatic sync do everything on a metered network
 * ([works.merc.keryx.app.core.MeteredSyncMode.ALWAYS]), in which case [NetworkType.CONNECTED]
 * ([NetworkUsagePolicy.deferredSyncNeedsUnmeteredNetwork]). Under the default "changes only" a
 * deferral that is left is one that needs a bulk transfer or was deferred outright, so it waits for
 * an unmetered network too. [ExistingWorkPolicy.KEEP] leaves one job for a burst of deferrals.
 *
 * At startup and whenever the setting changes, the constraint of the unfinished job — whichever
 * process enqueued it — is brought in line with the setting through [WorkManager.updateWork]
 * ([NetworkUsagePolicy.deferredSyncJobNeedsUpdate]), regardless of the deferral flag. The update keeps
 * the job, its enqueue time and its attempt count; an attempt already running is not interrupted and
 * keeps the old constraint, and the next attempt waits on the new one. When the flag drops in this
 * process (a sync succeeded, or the connection was removed), the job is cancelled; a job left by an
 * earlier process is never cancelled at startup, since its deferred changes have not been synced yet.
 *
 * Every `WorkManager` operation runs inside the one collector and is awaited before the next, so a
 * read and the update made from it are never interleaved with another operation of this process. A
 * failure of one emission is logged and the next emission tries again; it never ends the collector.
 *
 * Called once from `KeryxApplication.onCreate`, like [startBackgroundRefresh].
 */
fun startDeferredSyncHandoff(koin: Koin) {
    val workManager = WorkManager.getInstance(AndroidAppContext.application)
    var wasDeferred = false

    // One place builds the request, so a new job and an updated one carry the same worker and constraint.
    fun request(needsUnmetered: Boolean, id: UUID? = null): OneTimeWorkRequest {
        val networkType = if (needsUnmetered) NetworkType.UNMETERED else NetworkType.CONNECTED
        val builder = OneTimeWorkRequestBuilder<DeferredSyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(networkType).build())
        if (id != null) builder.setId(id)
        return builder.build()
    }

    // Brings every unfinished job's network constraint in line with the setting. A job that finishes
    // between the read and the update is reported as not applied (nothing left to align); one already
    // pruned fails the update, which the caller logs — either way the next emission reads afresh.
    suspend fun alignPendingJobs(needsUnmetered: Boolean) {
        val infos = workManager.getWorkInfosForUniqueWorkFlow(DEFERRED_SYNC_WORK_NAME).first()
        for (info in infos) {
            if (info.state.isFinished) continue
            val pendingNeedsUnmetered = info.constraints.requiredNetworkType == NetworkType.UNMETERED
            if (!NetworkUsagePolicy.deferredSyncJobNeedsUpdate(pendingNeedsUnmetered, needsUnmetered)) continue
            val future = workManager.updateWork(request(needsUnmetered, info.id))
            withContext(Dispatchers.IO) { future.get() }
        }
    }

    val meteredSyncMode = koin.get<SettingsRepository>().localSettings.map { it.effectiveMeteredSyncMode }
    combine(koin.get<SyncRepository>().syncDeferredForNetwork, meteredSyncMode) { deferred, mode ->
        deferred to mode
    }
        .distinctUntilChanged()
        .onEach { (deferred, mode) ->
            try {
                val needsUnmetered = NetworkUsagePolicy.deferredSyncNeedsUnmeteredNetwork(mode)
                if (deferred) {
                    // A job left by an earlier process is kept; alignPendingJobs below fixes its constraint.
                    workManager.enqueueUniqueWork(DEFERRED_SYNC_WORK_NAME, ExistingWorkPolicy.KEEP, request(needsUnmetered))
                        .await()
                    alignPendingJobs(needsUnmetered)
                } else if (wasDeferred) {
                    workManager.cancelUniqueWork(DEFERRED_SYNC_WORK_NAME).await()
                } else {
                    alignPendingJobs(needsUnmetered)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.warn(LOG_TAG, "Deferred sync handoff failed", e)
            } finally {
                wasDeferred = deferred
            }
        }
        .launchIn(koin.get())
}

/**
 * Runs the sync [startDeferredSyncHandoff] deferred, once `WorkManager` sees a network that allows it.
 * An ordinary [SyncTrigger.AUTOMATIC] sync: on such a network it passes the network gate, and
 * it stays subject to the unusable-cloud-DB gate like every other automatic sync. Dependencies come
 * from [KoinPlatform.getKoin], as in [FeedRefreshWorker].
 */
class DeferredSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val koin = KoinPlatform.getKoin()
        if (!koin.get<SettingsRepository>().isSetupComplete()) return Result.success()
        return try {
            val sync = koin.get<SyncRepository>()
            val syncResult = sync.sync(SyncTrigger.AUTOMATIC)
            when {
                // The network turned restrictive again before the gate was evaluated, or the sync
                // stopped before a bulk transfer: the sync was deferred (reported as Ok) and this job
                // is the one unique job, so finishing would leave the deferral with nothing to run it. The retry keeps the job's network constraint.
                sync.syncDeferredForNetwork.value -> Result.retry()
                // Same retry rule as FeedRefreshWorker: only a storage failure is worth repeating.
                syncResult.errorOrNull is CloudStorageException -> Result.retry()
                else -> Result.success()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.error(LOG_TAG, "Deferred sync failed", e)
            Result.retry()
        }
    }
}
