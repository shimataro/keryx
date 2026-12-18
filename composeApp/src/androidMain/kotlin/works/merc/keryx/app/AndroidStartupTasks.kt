package works.merc.keryx.app

import org.koin.core.Koin
import works.merc.keryx.app.domain.MaintenanceGate
import works.merc.keryx.app.domain.SettingsRepository
import works.merc.keryx.app.domain.runStartupMaintenance
import works.merc.keryx.app.presentation.startup.AppStartup

/**
 * Keeps Android's two independent maintenance entry points — [runAndroidStartupTasks] (Activity) and
 * `FeedRefreshWorker` (`WorkManager`) — from duplicating each other's work, and the former to once per
 * process: `MainActivity.onCreate` runs again whenever a configuration change (rotation) recreates the
 * Activity. One instance per process, since both must contend on the same one; `internal` so
 * `background/FeedRefreshWorker.kt` can share it.
 */
internal val maintenanceGate = MaintenanceGate()

/**
 * Runs the same maintenance sequence as desktop's `runStartupTasks` — `domain/
 * StartupMaintenanceTasks.kt`'s shared [runStartupMaintenance] (cache cleanup, initial cloud sync,
 * feed refresh, update check, FTS repair) — everything except the macOS-specific translocation
 * warning, which has no Android equivalent.
 *
 * Called from `MainActivity.onCreate`, not `KeryxApplication.onCreate`: the latter also runs when
 * `WorkManager` wakes the process to run `FeedRefreshWorker`, and running the full startup
 * sequence on every background wakeup would duplicate the refresh/sync cycle/etc. on top of what
 * the worker itself just did.
 *
 * Public rather than `internal`: `MainActivity` lives in the separate `:androidApp` Gradle module,
 * which `internal`'s module-scoped visibility would put out of reach.
 */
suspend fun runAndroidStartupTasks(koin: Koin) {
    // Checked here too (runStartupMaintenance re-checks it, and owns the full reason why): a pre-setup
    // call must neither take the gate, which would cost FeedRefreshWorker its periodic run for nothing,
    // nor count as this process's one run.
    if (!koin.get<SettingsRepository>().isSetupComplete()) return
    // Nothing below can work without the database, and a run that failed for that reason would still
    // count as this process's one run. Waits across a failed open and its retry.
    koin.get<AppStartup>().awaitDatabase()
    // A step that fails is logged and left for FeedRefreshWorker's own periodic run, except
    // cleanUpArticleCacheIfDue, which only runs here and waits for the next process start. A worker that
    // took the gate while the database was opening is waited for, not raced: skipping here would leave
    // the cache cleanup undone in this process.
    maintenanceGate.runStartupOnce { runStartupMaintenance(koin) }
}
