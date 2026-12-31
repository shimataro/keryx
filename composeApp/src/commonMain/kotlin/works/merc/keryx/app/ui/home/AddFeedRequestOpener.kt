package works.merc.keryx.app.ui.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import works.merc.keryx.app.presentation.home.AddFeedRequests

/**
 * Opens the Add feed dialog for a link sent to Keryx ([AddFeedRequests]) with [open]. Composed by Home
 * only, so a request made during first-run Setup waits until Home shows.
 *
 * Keyed on the request's id, not its URL: the same URL sent twice, or a request replacing another
 * before this collector saw the `null` between them, must still open the dialog.
 */
@Composable
internal fun AddFeedRequestOpener(requests: AddFeedRequests, open: (String) -> Unit) {
    val pendingId = requests.pending.collectAsState().value?.id
    LaunchedEffect(pendingId) {
        if (pendingId != null) requests.release()?.let(open)
    }
}
