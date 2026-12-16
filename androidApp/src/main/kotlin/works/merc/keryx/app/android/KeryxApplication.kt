package works.merc.keryx.app.android

import android.app.Application
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.core.context.startKoin
import org.koin.mp.KoinPlatform
import works.merc.keryx.app.background.startBackgroundRefresh
import works.merc.keryx.app.background.startDeferredSyncHandoff
import works.merc.keryx.app.core.AndroidGoogleDriveSupport
import works.merc.keryx.app.data.local.FtsManager
import works.merc.keryx.app.di.appModule
import works.merc.keryx.app.di.configureImageLoader
import works.merc.keryx.app.di.platformModule
import works.merc.keryx.app.platform.AndroidAppContext
import works.merc.keryx.app.platform.AppDirs
import works.merc.keryx.app.presentation.startup.AppStartup

/**
 * Android's entry point, equivalent to desktop's `main.kt` — but only the parts that don't belong
 * to a single [android.app.Activity]: process-wide setup that must run exactly once, before any
 * `Activity` or Koin-resolved dependency is touched.
 *
 * [AndroidAppContext.init] runs first and unconditionally: it is what lets every `expect object`
 * needing a `Context` (`AppDirs`, `BrowserOpener`, `ClipboardEntries`) and `DatabaseDriverFactory`
 * resolve one without changing their commonMain signature (see `AndroidAppContext`'s own KDoc).
 */
class KeryxApplication : Application() {
    override fun onCreate() {
        super.onCreate()

        AndroidAppContext.init(this)
        // Before Koin: the platform module reads it while wiring the cloud providers. Absent in the
        // fdroid flavor, which ships no Play services — Google Drive is then simply never offered.
        googleDriveBackend?.let(AndroidGoogleDriveSupport::install)

        startKoin { modules(appModule, platformModule) }
        val koin = KoinPlatform.getKoin()

        configureImageLoader(koin.get<HttpClient>(), AppDirs.cacheDir())

        // Opens the database off the main thread — a schema migration after an update can take a while —
        // and first, so the screen waiting for it is ready as early as possible. Only opened here:
        // what the UI restores from it is read when the UI asks (App), since this process may have
        // been started for a background job and show no UI until much later.
        val startup = koin.get<AppStartup>()
        startup.openDatabase()

        // Desktop's main.kt does this with runBlocking before application {} — acceptable there
        // since it only delays showing the first window by a trivial amount, and only ever runs
        // once per process. Blocking Application.onCreate the same way would delay every cold
        // start instead, so this runs as fire-and-forget on the shared app-scope CoroutineScope
        // (registered in appModule). ensureIndexedIfTableAbsent() — not ensureIndexed() — because
        // this onCreate also runs on every WorkManager wakeup that starts the process to run
        // FeedRefreshWorker (up to ~96 times/day), and ensureIndexed()'s indexMissing() call is an
        // O(articles) scan; ensureIndexedIfTableAbsent() skips straight to a no-op via a single
        // sqlite_master lookup once the table has been created and backfilled the first time. A
        // search performed in the brief window before either completes just returns fewer/no hits
        // rather than failing outright.
        koin.get<CoroutineScope>().launch {
            startup.awaitDatabase()
            koin.get<FtsManager>().ensureIndexedIfTableAbsent()
        }

        // Keeps WorkManager's periodic feed-refresh job in sync with the refresh-interval
        // setting for the rest of the process's life — see that function's own KDoc for why this
        // belongs in Application.onCreate rather than MainActivity.
        startBackgroundRefresh(koin)

        // Hands an automatic sync deferred on a metered network to a WorkManager job that waits
        // for an unmetered one, so it still happens after the app is closed.
        startDeferredSyncHandoff(koin)
    }
}
