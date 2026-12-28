package works.merc.keryx.app.ui.home

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import works.merc.keryx.app.domain.SyncRepository
import works.merc.keryx.app.inMemoryDb
import works.merc.keryx.app.presentation.home.newHomeViewModel

/**
 * Pins the invariant [ComposeUiTest.useHomeViewModel] exists to guarantee: once its block returns
 * and teardown runs, [HomeViewModel.viewModelScope] is no longer active. A regression here means
 * the `SharingStarted.Eagerly` DB collectors it started can outlive the test and throw against the
 * driver a *later* test just closed — surfacing there, flakily, as
 * `kotlinx.coroutines.test.UncaughtExceptionsBeforeTest`. See [HomeViewModelFixture.close]'s KDoc
 * for the full mechanism.
 */
@OptIn(ExperimentalTestApi::class)
class HomeViewModelTestSupportTest {

    @Test
    fun useHomeViewModelLeavesNoLiveViewModelScopeBehind() = runDesktopComposeUiTest {
        val (driver, db) = inMemoryDb()
        val vm = useHomeViewModel(driver, db) { it.vm }
        assertFalse(vm.viewModelScope.isActive)
    }

    /**
     * Pins the failure-path counterpart of [useHomeViewModelLeavesNoLiveViewModelScopeBehind]:
     * [newHomeViewModel] never gets to return a [HomeViewModelFixture] here, so
     * [HomeViewModelFixture.close] is never reachable — the resources it would have released, such
     * as [SyncRepository]'s channel-consumer scope, must instead be released by
     * [newHomeViewModel]'s own failure cleanup. A regression here leaks one live coroutine scope
     * per construction that fails partway through.
     */
    @Test
    fun newHomeViewModelCancelsOwnedResourcesWhenLateConstructionFails() {
        val (driver, db) = inMemoryDb()
        val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            assertFailsWith<IllegalStateException> {
                newHomeViewModel(driver, db, syncScope = syncScope, injectFailureAfterActivityCenter = {
                    error("simulated late construction failure")
                })
            }
            assertFalse(syncScope.isActive)
        } finally {
            // newHomeViewModel never returns a HomeViewModelFixture here, so nothing else closes
            // the caller-owned driver (matching HomeViewModelFixture.close()'s ownership model).
            driver.close()
        }
    }

    /** Sets `Main` itself, not in a `@BeforeTest`: the Compose tests of this class run on the real one. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aStoppedFixtureLeavesNoSyncDirectoriesBehind() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val dir = createTempDirectory("home-vm-support-test").toFile()
            try {
                val (driver, db) = inMemoryDb()
                driver.use {
                    val fixture = newHomeViewModel(driver, db, settingsDir = dir.path)
                    val made = listOf("sync-temp", "sync-data").map { File(dir, it) }
                    try {
                        assertTrue(made.all { it.isDirectory })
                    } finally {
                        fixture.stop()
                    }
                    assertTrue(made.none { it.exists() })
                }
            } finally {
                dir.deleteRecursively()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }
}
