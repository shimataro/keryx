package works.merc.keryx.app.di

import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.db.SqlDriver
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.data.cloud.DropboxAuthManager
import works.merc.keryx.app.data.local.LocalSettings
import works.merc.keryx.app.data.local.LocalSettingsStore
import works.merc.keryx.app.domain.CloudSession
import works.merc.keryx.app.fileDb
import works.merc.keryx.app.insertFeed
import works.merc.keryx.app.platform.AppDirs
import works.merc.keryx.app.platform.FileIO
import works.merc.keryx.app.presentation.home.HomeViewModel
import works.merc.keryx.app.presentation.home.HomeViewModelFixtureTokenStorage
import works.merc.keryx.app.presentation.settings.CloudSyncController
import works.merc.keryx.app.presentation.startup.AppStartup
import works.merc.keryx.app.presentation.startup.StartupState
import works.merc.keryx.app.singleProviderCloudSession
import works.merc.keryx.app.testThreadDispatcher
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertSame

/**
 * The app's real Koin definitions, with the database, the settings file and the cloud session — the
 * parts that would reach the user's own data — replaced: what `main.kt` and `App` rely on.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppStartupWiringTest {
    @Test
    fun homeCanBeResolvedOnlyOnceTheStartupHasPreparedIt() = runBlocking<Unit> {
        val main = testThreadDispatcher("wiring-main")
        Dispatchers.setMain(main)
        val (_, driver, db) = fileDb(foreignKeys = true)
        db.insertFeed("f1")
        val store = LocalSettingsStore(dirOverride = FileIO.join(AppDirs.tempDir(), "startup-wiring-${Random.nextInt()}"))
        store.save(LocalSettings(lastFilter = "feed:f1"))
        val client = HttpClient(MockEngine { respond("", HttpStatusCode.NotFound) })
        val app = koinApplication {
            modules(
                appModule,
                platformModule,
                module {
                    single<SqlDriver> { driver }
                    single { store }
                    single { client }
                    single<CloudSession> {
                        singleProviderCloudSession(
                            client, HomeViewModelFixtureTokenStorage(), DropboxAuthManager(client), selectedType = { null },
                        )
                    }
                },
            )
        }
        val koin = app.koin
        try {
            // Too early: it would have to read the database itself.
            assertFails { koin.get<HomeViewModel>() }

            val startup = koin.get<AppStartup>()
            withTimeout(10_000) { startup.prepareHomeAndAwait() }

            assertEquals(StartupState.HomeReady, startup.state.value)
            val vm = koin.get<HomeViewModel>()
            assertEquals(ArticleFilter.Feed("f1"), vm.filter.value)
            assertSame(vm, koin.get<HomeViewModel>())
        } finally {
            koin.getOrNull<CloudSyncController>()?.viewModelScope?.coroutineContext?.job?.cancelAndJoin()
            runCatching { koin.get<HomeViewModel>() }.getOrNull()?.viewModelScope?.coroutineContext?.job?.cancelAndJoin()
            koin.get<CoroutineScope>().coroutineContext.job.cancelAndJoin()
            app.close()
            client.close()
            driver.close()
            Dispatchers.resetMain()
            main.close()
        }
    }
}
