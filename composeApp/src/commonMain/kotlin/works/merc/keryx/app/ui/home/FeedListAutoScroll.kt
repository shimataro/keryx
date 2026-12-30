package works.merc.keryx.app.ui.home

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** How close to the feed list's top/bottom edge a drag must come before the list auto-scrolls, so a
 * drop target outside the current viewport can still be reached without letting go of the drag. */
private const val AUTO_SCROLL_EDGE_ZONE_DP = 56

/** Auto-scroll speed reached when a drag sits exactly on the feed list's top/bottom edge, ramping
 * down to zero at the inner boundary of [AUTO_SCROLL_EDGE_ZONE_DP]. */
private const val AUTO_SCROLL_MAX_SPEED_DP_PER_SEC = 900

/** Auto-scroll tick length (~60fps). */
private const val AUTO_SCROLL_FRAME_MS = 16L

/**
 * Drives feed-list auto-scroll while a drag's pointer sits in an edge zone: while
 * [dragPointerYState] is non-null, scrolls [listState] toward whichever edge of [hostBoundsState]
 * the pointer is near, faster the closer it is, and refreshes [dragController]'s hover state each
 * frame so the insertion line tracks the rows sliding underneath a motionless pointer.
 */
@Composable
internal fun FeedListAutoScrollEffect(
    dragPointerYState: State<Float?>,
    hostBoundsState: State<Rect>,
    listState: LazyListState,
    dragController: FeedListDragController,
) {
    val autoScrollEdgeZonePx = with(LocalDensity.current) { AUTO_SCROLL_EDGE_ZONE_DP.dp.toPx() }
    val autoScrollMaxSpeedPxPerSec = with(LocalDensity.current) { AUTO_SCROLL_MAX_SPEED_DP_PER_SEC.dp.toPx() }
    LaunchedEffect(autoScrollEdgeZonePx, autoScrollMaxSpeedPxPerSec) {
        snapshotFlow { dragPointerYState.value != null }.collectLatest { dragging ->
            if (!dragging) return@collectLatest
            while (true) {
                delay(AUTO_SCROLL_FRAME_MS)
                val pointerY = dragPointerYState.value ?: continue
                val bounds = hostBoundsState.value
                val velocity = autoScrollVelocityPxPerSec(
                    pointerY = pointerY,
                    viewportTop = bounds.top,
                    viewportBottom = bounds.bottom,
                    edgeZonePx = autoScrollEdgeZonePx,
                    maxSpeedPxPerSec = autoScrollMaxSpeedPxPerSec,
                )
                if (velocity == 0f) continue
                listState.scrollBy(velocity * AUTO_SCROLL_FRAME_MS / 1000f)
                // The pointer hasn't moved, but the rows underneath it have — without this the
                // insertion line and drop highlight would stay pinned to the row that was there
                // when the last pointer event arrived.
                dragController.refreshHover()
            }
        }
    }
}
