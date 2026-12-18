package works.merc.keryx.app.ui.startup

import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import works.merc.keryx.app.presentation.startup.STARTUP_INDICATOR_DELAY_MS
import works.merc.keryx.app.presentation.startup.StartupFailureKind
import works.merc.keryx.app.presentation.startup.StartupState
import works.merc.keryx.app.resources.Res
import works.merc.keryx.app.resources.database_too_new_message
import works.merc.keryx.app.resources.startup_failed_disk_full
import works.merc.keryx.app.resources.startup_failed_other
import works.merc.keryx.app.resources.startup_preparing
import works.merc.keryx.app.resources.startup_retry
import kotlin.test.Test
import kotlin.test.assertEquals

private const val CONTENT = "content"

@OptIn(ExperimentalTestApi::class)
class StartupGateTest {
    private var state by mutableStateOf<StartupState>(StartupState.Opening)
    private var needsHome by mutableStateOf(true)
    private var retries = 0
    private var contentShown = 0

    private fun text(resource: StringResource) = runBlocking { getString(resource) }

    private fun failed(kind: StartupFailureKind) = StartupState.Failed(kind, IllegalStateException())

    private fun ComposeUiTest.showGate() = setContent {
        StartupGate(state, needsHome, onRetry = { retries++ }, onContentShown = { contentShown++ }) { Text(CONTENT) }
    }

    @Test
    fun homeIsComposedOnlyOnceItsSavedStateIsRead() = runDesktopComposeUiTest {
        showGate()
        onNodeWithText(CONTENT).assertDoesNotExist()

        state = StartupState.UiReady
        waitForIdle()
        onNodeWithText(CONTENT).assertDoesNotExist()
        assertEquals(0, contentShown, "the first frame is still held back")

        state = StartupState.HomeReady
        waitForIdle()
        onNodeWithText(CONTENT).assertExists()
        assertEquals(true, contentShown > 0)
    }

    @Test
    fun setupNeedsOnlyTheDatabaseAndFinishingItWaitsForHome() = runDesktopComposeUiTest {
        needsHome = false
        state = StartupState.UiReady
        showGate()
        onNodeWithText(CONTENT).assertExists()

        needsHome = true
        waitForIdle()
        onNodeWithText(CONTENT).assertDoesNotExist()
    }

    @Test
    fun aShortWaitShowsNothingAndALongOneSaysSo() = runDesktopComposeUiTest {
        mainClock.autoAdvance = false
        showGate()
        mainClock.advanceTimeBy(STARTUP_INDICATOR_DELAY_MS - 100)
        onNodeWithText(text(Res.string.startup_preparing)).assertDoesNotExist()

        mainClock.advanceTimeBy(200)
        onNodeWithText(text(Res.string.startup_preparing)).assertExists()
    }

    @Test
    fun aFailureSaysWhyAndCanBeRetried() = runDesktopComposeUiTest {
        state = failed(StartupFailureKind.DISK_FULL)
        showGate()
        onNodeWithText(text(Res.string.startup_failed_disk_full)).assertExists()
        assertEquals(true, contentShown > 0, "a failure is not held back")

        onNodeWithText(text(Res.string.startup_retry)).performClick()
        assertEquals(1, retries)

        state = failed(StartupFailureKind.OTHER)
        waitForIdle()
        onNodeWithText(text(Res.string.startup_failed_other)).assertExists()
    }

    @Test
    fun aDatabaseFromANewerBuildOffersNoRetry() = runDesktopComposeUiTest {
        state = failed(StartupFailureKind.DATABASE_TOO_NEW)
        showGate()

        onNodeWithText(text(Res.string.database_too_new_message)).assertExists()
        onNodeWithText(text(Res.string.startup_retry)).assertDoesNotExist()
    }
}
