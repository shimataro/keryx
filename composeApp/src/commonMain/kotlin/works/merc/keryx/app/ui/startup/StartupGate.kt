package works.merc.keryx.app.ui.startup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import works.merc.keryx.app.presentation.startup.StartupFailureKind
import works.merc.keryx.app.presentation.startup.StartupState
import works.merc.keryx.app.presentation.startup.isPending
import works.merc.keryx.app.resources.Res
import works.merc.keryx.app.resources.database_too_new_message
import works.merc.keryx.app.resources.database_too_new_title
import works.merc.keryx.app.resources.startup_failed_disk_full
import works.merc.keryx.app.resources.startup_failed_other
import works.merc.keryx.app.resources.startup_preparing
import works.merc.keryx.app.resources.startup_retry
import works.merc.keryx.app.ui.common.FlatButton

/**
 * How long the database may take before the wait is shown: a wait shorter than this shows nothing
 * (on Android the system's launch screen stays up meanwhile), so an ordinary start never flashes it.
 */
const val STARTUP_INDICATOR_DELAY_MS = 500L

/**
 * Composes [content] once [state] allows it; until then a waiting screen, or [state]'s failure.
 *
 * @param needsHome Whether [content] shows Home, which waits for its saved state as well.
 * @param onRetry Tries the failed step again.
 * @param onContentShown Called each time something other than the waiting screen is composed, before it is drawn.
 */
@Composable
internal fun StartupGate(
    state: StartupState,
    needsHome: Boolean,
    onRetry: () -> Unit,
    onContentShown: () -> Unit,
    content: @Composable () -> Unit,
) {
    when {
        state is StartupState.Failed -> StartupFailureScreen(state.kind, onRetry)
        state.isPending(needsHome) -> StartupWaitingScreen()
        else -> content()
    }
    if (!state.isPending(needsHome)) SideEffect(onContentShown)
}

@Composable
private fun StartupWaitingScreen() {
    var indicatorVisible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(STARTUP_INDICATOR_DELAY_MS)
        indicatorVisible = true
    }
    StartupScreenLayout {
        if (indicatorVisible) {
            CircularProgressIndicator()
            Text(
                stringResource(Res.string.startup_preparing),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

@Composable
private fun StartupFailureScreen(kind: StartupFailureKind, onRetry: () -> Unit) {
    StartupScreenLayout {
        Text(
            stringResource(Res.string.database_too_new_title),
            style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            stringResource(kind.message),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 480.dp).semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (kind.canRetry) FlatButton(onClick = onRetry) { Text(stringResource(Res.string.startup_retry)) }
    }
}

@Composable
private fun StartupScreenLayout(content: @Composable () -> Unit) {
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        ) { content() }
    }
}

private val StartupFailureKind.message: StringResource
    get() = when (this) {
        StartupFailureKind.DATABASE_TOO_NEW -> Res.string.database_too_new_message
        StartupFailureKind.DISK_FULL -> Res.string.startup_failed_disk_full
        StartupFailureKind.OTHER -> Res.string.startup_failed_other
    }
