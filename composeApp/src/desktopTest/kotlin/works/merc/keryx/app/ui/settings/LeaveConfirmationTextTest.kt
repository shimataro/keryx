package works.merc.keryx.app.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals
import works.merc.keryx.app.core.CloudStorageType
import works.merc.keryx.app.presentation.settings.LeaveConfirmation

/** The body of the disconnect / switch confirmation, outside its native dialog (see [CloudSyncTabTest]). */
@OptIn(ExperimentalTestApi::class)
class LeaveConfirmationTextTest {

    private val download = "先にダウンロード"

    private fun leaving(to: CloudStorageType? = null, missing: Long = 0, canDownload: Boolean = true, someLeft: Boolean = false) =
        LeaveConfirmation(CloudStorageType.DROPBOX, to, missing, canDownload, someLeft, connection = 0)

    @Test
    fun withEveryTextHereOnlyTheEffectIsTold() = runDesktopComposeUiTest {
        setContent { MaterialTheme { LeaveConfirmationText(leaving(), onDownload = {}) } }
        onNodeWithText("ローカルのデータはそのまま残ります。").assertExists()
        onAllNodesWithText(download).assertCountEquals(0)
    }

    @Test
    fun missingTextsAreCountedAndCanBeDownloadedFirst() = runDesktopComposeUiTest {
        var clicks = 0
        setContent { MaterialTheme { LeaveConfirmationText(leaving(to = CloudStorageType.ONEDRIVE, missing = 12), onDownload = { clicks++ }) } }
        onNodeWithText("Dropbox との連携は解除されます。").assertExists()
        onNodeWithText("12 件の記事", substring = true).assertExists()
        onNodeWithText("この端末に残すには", substring = true).assertExists()
        onNodeWithText(download).performClick()
        assertEquals(1, clicks)
    }

    @Test
    fun whileNoSyncCanStartTheDownloadIsDisabledAndSaysWhy() = runDesktopComposeUiTest {
        setContent { MaterialTheme { LeaveConfirmationText(leaving(missing = 1, canDownload = false, someLeft = true), onDownload = {}) } }
        onNodeWithText("いまはダウンロードできません", substring = true).assertExists()
        onNodeWithText(download).assertIsNotEnabled()
    }

    @Test
    fun aDownloadThatLeftSomeSaysWhatToDo() = runDesktopComposeUiTest {
        setContent { MaterialTheme { LeaveConfirmationText(leaving(missing = 1, someLeft = true), onDownload = {}) } }
        onNodeWithText("前回のダウンロードでは", substring = true).assertExists()
    }
}
