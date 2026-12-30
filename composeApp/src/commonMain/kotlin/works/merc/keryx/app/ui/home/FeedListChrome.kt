package works.merc.keryx.app.ui.home

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import works.merc.keryx.app.presentation.home.HomeViewModel
import works.merc.keryx.app.platform.WindowChrome
import works.merc.keryx.app.platform.WindowDragArea
import works.merc.keryx.app.resources.Res
import works.merc.keryx.app.resources.app_icon
import works.merc.keryx.app.resources.app_name
import works.merc.keryx.app.resources.home_add_feed
import works.merc.keryx.app.resources.home_refresh
import works.merc.keryx.app.resources.home_refreshing
import works.merc.keryx.app.resources.home_search_clear
import works.merc.keryx.app.resources.home_search_placeholder
import works.merc.keryx.app.resources.home_sync
import works.merc.keryx.app.resources.home_sync_auth_failed
import works.merc.keryx.app.resources.home_syncing
import works.merc.keryx.app.resources.menu_settings
import works.merc.keryx.app.ui.common.KeryxIcon
import works.merc.keryx.app.ui.common.KeryxIcons
import works.merc.keryx.app.ui.common.KeryxPaneTopBar
import works.merc.keryx.app.ui.common.KeryxTextField
import works.merc.keryx.app.ui.common.SmallSpinner
import works.merc.keryx.app.ui.common.ToolbarIconGroup
import works.merc.keryx.app.ui.common.TooltipIconButton

/**
 * [FeedListPane]'s top toolbar row: an `app_name` title on a platform with no native application
 * menu bar (see [hasNativeAppMenu] below — desktop's own window title bar already names the app,
 * so this stays untitled there), then add feed / refresh all / cloud sync (shown when
 * [cloudConnected], enabled by `HomeViewModel.canSyncNow` — the predicate every "Sync now" route
 * shares).
 * Reads [vm]'s refreshing/syncing state itself (rather than taking it as a parameter) so a
 * refresh/sync toggle only invalidates this row's own restart scope, not the whole pane.
 *
 * The notification center's entry point is *not* rendered here either: it is [NotificationCenterRow]
 * in [FeedListPane]'s fixed footer, as is Settings, this pane's other in-pane entry point on such a
 * platform — both below its drag-host `Box`.
 *
 * @param hasNativeAppMenu See [FeedListPane]'s own KDoc.
 */
@Composable
internal fun FeedListToolbarRow(
    vm: HomeViewModel,
    cloudConnected: Boolean,
    onAddFeedClick: () -> Unit,
    hasNativeAppMenu: Boolean,
) {
    val activity by vm.activity.collectAsState()
    // The whole refresh-then-sync cycle keeps the refresh spinner up, not just its fetch phase —
    // otherwise it flickers off in the gap before the sync while the button is still disabled
    // (activity.idle is false for the whole cycle). The sync phase hands over to the sync button's
    // own spinner instead; see ActivitySnapshot.refreshIndicatorShown.
    val refreshing = activity.refreshIndicatorShown
    val syncing = activity.syncing
    WindowDragArea(Modifier.fillMaxWidth()) {
        KeryxPaneTopBar(
            modifier = Modifier.padding(top = WindowChrome.titleBarInsetDp.dp, start = 4.dp, end = 4.dp),
            titleContent = if (hasNativeAppMenu) null else {
                {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Image(
                            painter = painterResource(Res.drawable.app_icon),
                            contentDescription = null,
                            modifier = Modifier.size(28.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(Res.string.app_name))
                    }
                }
            },
        ) {
            ToolbarIconGroup {
                val addFeedTooltip = stringResource(Res.string.home_add_feed)
                TooltipIconButton(tooltip = addFeedTooltip, onClick = onAddFeedClick) {
                    KeryxIcon(KeryxIcons.Add, addFeedTooltip)
                }
                val refreshTooltip = stringResource(
                    if (refreshing) Res.string.home_refreshing else Res.string.home_refresh,
                )
                TooltipIconButton(tooltip = refreshTooltip, onClick = { vm.refreshAll() }, enabled = activity.idle) {
                    if (refreshing) {
                        SmallSpinner()
                    } else {
                        KeryxIcon(KeryxIcons.Refresh, refreshTooltip)
                    }
                }
                if (cloudConnected) {
                    // Enabled exactly when every other "Sync now" route is (ManualSync.canSyncNow).
                    // The one disabled state the user must act on — an expired sign-in — says so;
                    // that decision is the shared ManualSync.disabledByAuth, not combined here.
                    val canSyncNow by vm.canSyncNow.collectAsState()
                    val syncDisabledByAuth by vm.syncDisabledByAuth.collectAsState()
                    val syncTooltip = stringResource(
                        when {
                            syncing -> Res.string.home_syncing
                            syncDisabledByAuth -> Res.string.home_sync_auth_failed
                            else -> Res.string.home_sync
                        },
                    )
                    TooltipIconButton(tooltip = syncTooltip, onClick = { vm.sync() }, enabled = canSyncNow) {
                        if (syncing) {
                            SmallSpinner()
                        } else {
                            KeryxIcon(KeryxIcons.Cloud, syncTooltip)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Renders a clickable sidebar row with an icon, label, optional count badge, and selection styling.
 *
 * @param icon The icon displayed in the row.
 * @param label The row label.
 * @param count The optional count shown when greater than zero.
 * @param selected Whether the row is selected.
 * @param focused Whether the sidebar is focused.
 * @param onClick The action invoked when the row is clicked.
 * @param clickModifier Replaces the row's default click handling ([listRowClickable]: a selectable
 *   tab, kept out of focus traversal because its pane moves through its rows by keyboard) — for a
 *   row that is a button rather than a destination, such as [NotificationCenterRow]. Given the
 *   row's own interaction source, so hover and press still reach [listRowSurface]. [onClick] is
 *   then unused.
 * @param isTouchPrimary Overridable for tests only — see `feedListReorderDrag`'s own KDoc.
 * @param trailing Drawn at the trailing edge in place of [count]'s plain number, for a row whose
 *   count must not look like the feeds' unread counts ([NotificationCenterRow]'s badge).
 */
@Composable
internal fun SidebarRow(
    icon: @Composable () -> Unit,
    label: String,
    count: Long?,
    selected: Boolean,
    focused: Boolean,
    onClick: () -> Unit,
    clickModifier: ((MutableInteractionSource) -> Modifier)? = null,
    isTouchPrimary: Boolean = works.merc.keryx.app.platform.isTouchPrimary,
    trailing: (@Composable () -> Unit)? = null,
) {
    val rowInteraction = remember { MutableInteractionSource() }
    Row(
        Modifier.fillMaxWidth()
            .then(clickModifier?.invoke(rowInteraction) ?: Modifier.listRowClickable(rowInteraction, selected, onClick))
            .listRowSurface(
                selectionBackground(selected, focused),
                ListRowKind.NavItem,
                rowInteraction,
                decoration = listRowOutline(ListRowKind.NavItem, selected, focused),
            )
            .heightIn(min = listRowMinHeight(isTouchPrimary))
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompositionLocalProvider(LocalContentColor provides (selectionContentColorOrNull(selected, focused) ?: LocalContentColor.current)) {
            icon()
            Spacer(Modifier.width(12.dp))
            Text(
                label,
                Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                // Android follows M3's NavigationDrawerItem, whose label is labelLarge; desktop keeps
                // the ambient text style it has always used.
                style = if (isTouchPrimary) MaterialTheme.typography.labelLarge else LocalTextStyle.current,
            )
        }
        if (trailing != null) {
            trailing()
        } else if (count != null && count > 0) {
            CountBadge(count, selected, focused)
        }
    }
}

/**
 * The feed list's own search field (shown only at `PaneLayout.Triple` — see [FeedListPane]'s call
 * site). Stateless: [focusRequester] and the focus flag reported through [onFocusedChange] are owned
 * by [FeedListPane], which consumes the search-focus latch and reports text-entry focus upward.
 */
@Composable
internal fun FeedListSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    focusRequester: FocusRequester,
    onFocusedChange: (Boolean) -> Unit,
) {
    KeryxTextField(
        value = query,
        onValueChange = onQueryChange,
        singleLine = true,
        placeholder = stringResource(Res.string.home_search_placeholder),
        leadingIcon = { KeryxIcon(KeryxIcons.Search, contentDescription = null) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                val clearLabel = stringResource(Res.string.home_search_clear)
                TooltipIconButton(tooltip = clearLabel, size = 32.dp, onClick = { onQueryChange("") }) {
                    KeryxIcon(KeryxIcons.CloseFilled, contentDescription = clearLabel)
                }
            }
        },
        modifier = Modifier.fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .focusRequester(focusRequester)
            .onFocusChanged { onFocusedChange(it.isFocused) },
    )
}

/**
 * The feed list's fixed footer, below its scrolling drag-host `Box`: the notification center's entry
 * point ([NotificationCenterRow], left out when [notifVm] is `null` — tests only) and, when
 * [hasNativeAppMenu] is `false`, the in-pane settings row that sends [onSettingsClick]. Renders
 * nothing when neither row applies.
 */
@Composable
internal fun FeedListFooter(
    notifVm: NotificationCenterViewModel?,
    notificationCount: Int,
    onNotificationNavigated: () -> Unit,
    hasNativeAppMenu: Boolean,
    onSettingsClick: () -> Unit,
    isTouchPrimary: Boolean,
) {
    // The fixed footer: the notification center's entry point and, on a platform with no
    // native application menu bar (Android — see hasNativeAppMenu's own KDoc), the in-pane entry
    // point to Settings; this pane's header carries the app's title instead
    // (FeedListToolbarRow). No HorizontalDivider above it: the ui-guidelines skill's divider
    // policy reserves that for semantic section breaks within the scrolling list, not for a
    // fixed-row/scroll-area boundary, which the shared surfaceContainerLow tone already reads
    // clearly enough on its own (see FeedListToolbarRow, which gets the same treatment at the
    // opposite edge). The notification row is always there, empty or not, so the footer never
    // changes height under the list; its count (SidebarRow draws it only when > 0) is what says
    // something has arrived.
    val showNotificationRow = notifVm != null
    if (showNotificationRow || !hasNativeAppMenu) {
        // The bottom inset clears the navigation bar on Android's edge-to-edge layout (see
        // HomeScreen's Scaffold) — this footer, not the scrolling list above it, is the pane's
        // last element, so the inset lives here instead of the list's contentPadding. Zero on
        // desktop (WindowInsets.safeDrawing).
        Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))) {
            if (notifVm != null) {
                NotificationCenterRow(
                    notifVm = notifVm,
                    count = notificationCount,
                    onNavigated = onNotificationNavigated,
                    isTouchPrimary = isTouchPrimary,
                )
            }
            if (!hasNativeAppMenu) {
                SidebarRow(
                    icon = { KeryxIcon(KeryxIcons.Tune, null) },
                    label = stringResource(Res.string.menu_settings),
                    count = null,
                    selected = false,
                    focused = false,
                    onClick = onSettingsClick,
                    isTouchPrimary = isTouchPrimary,
                )
            }
        }
    }
}

/**
 * A sticky section header in the feed list ("Folders", "Tags"): the section [title] and its trailing
 * "add" button. Painted with the pane's own tone so rows scrolling beneath a pinned header never show
 * through it (see the ui-guidelines skill's "Sticky section headers").
 */
@Composable
internal fun FeedListSectionHeader(
    title: String,
    addTooltip: String,
    addIcon: DrawableResource,
    onAdd: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(start = listRowHorizontalMargin() + FEED_LIST_ROW_START_PADDING, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.weight(1f),
        )
        TooltipIconButton(tooltip = addTooltip, onClick = onAdd, size = 32.dp) {
            KeryxIcon(addIcon, addTooltip, modifier = Modifier.size(20.dp))
        }
    }
}
