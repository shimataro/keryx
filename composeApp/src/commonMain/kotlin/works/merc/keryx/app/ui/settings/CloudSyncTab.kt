package works.merc.keryx.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import works.merc.keryx.app.core.CloudStorageType
import works.merc.keryx.app.core.MeteredSyncMode
import works.merc.keryx.app.domain.SyncPhase
import works.merc.keryx.app.platform.isTouchPrimary
import works.merc.keryx.app.presentation.settings.LeaveConfirmation
import works.merc.keryx.app.presentation.settings.MissingTextsAdvice
import works.merc.keryx.app.ui.common.FlatButton
import works.merc.keryx.app.ui.common.FlatTonalButton
import works.merc.keryx.app.ui.common.IconButtonKind
import works.merc.keryx.app.ui.common.KeryxAlertDialog
import works.merc.keryx.app.ui.common.KeryxConfirmDialog
import works.merc.keryx.app.ui.common.KeryxIcons
import works.merc.keryx.app.ui.common.SegmentedControl
import works.merc.keryx.app.ui.common.SmallSpinner
import works.merc.keryx.app.ui.common.TooltipIconButton
import works.merc.keryx.app.resources.Res
import works.merc.keryx.app.resources.common_abort
import works.merc.keryx.app.resources.common_cancel
import works.merc.keryx.app.resources.menu_feed_sync_now
import works.merc.keryx.app.resources.nextcloud_login_waiting
import works.merc.keryx.app.resources.settings_cloud_abort_connect_confirm_body
import works.merc.keryx.app.resources.settings_cloud_abort_connect_confirm_title
import works.merc.keryx.app.resources.settings_cloud_disconnect_confirm_body
import works.merc.keryx.app.resources.settings_cloud_disconnect_confirm_title
import works.merc.keryx.app.resources.settings_cloud_disconnecting
import works.merc.keryx.app.resources.settings_cloud_missing_texts
import works.merc.keryx.app.resources.settings_cloud_missing_texts_download
import works.merc.keryx.app.resources.settings_cloud_missing_texts_download_first
import works.merc.keryx.app.resources.settings_cloud_missing_texts_not_now
import works.merc.keryx.app.resources.settings_cloud_missing_texts_some_left
import works.merc.keryx.app.resources.settings_cloud_phase_archiving
import works.merc.keryx.app.resources.settings_cloud_phase_checking
import works.merc.keryx.app.resources.settings_cloud_phase_downloading
import works.merc.keryx.app.resources.settings_cloud_phase_fetching_bodies
import works.merc.keryx.app.resources.settings_cloud_phase_indexing
import works.merc.keryx.app.resources.settings_cloud_phase_merging
import works.merc.keryx.app.resources.settings_cloud_phase_preparing
import works.merc.keryx.app.resources.settings_cloud_phase_uploading
import works.merc.keryx.app.resources.settings_cloud_syncing
import works.merc.keryx.app.resources.settings_cloud_reconnect
import works.merc.keryx.app.resources.settings_cloud_reset
import works.merc.keryx.app.resources.settings_cloud_reset_confirm_action
import works.merc.keryx.app.resources.settings_cloud_reset_confirm_body
import works.merc.keryx.app.resources.settings_cloud_reset_confirm_title
import works.merc.keryx.app.resources.settings_cloud_switch_confirm_action
import works.merc.keryx.app.resources.settings_cloud_switch_confirm_body
import works.merc.keryx.app.resources.settings_cloud_switch_confirm_title
import works.merc.keryx.app.resources.settings_cloud_sync_deferred_network
import works.merc.keryx.app.resources.settings_cloud_sync_hint
import works.merc.keryx.app.resources.settings_cloud_sync_metered_always
import works.merc.keryx.app.resources.settings_cloud_sync_metered_changes_only
import works.merc.keryx.app.resources.settings_cloud_sync_metered_changes_only_hint
import works.merc.keryx.app.resources.settings_cloud_sync_metered_mode
import works.merc.keryx.app.resources.settings_cloud_sync_metered_never
import works.merc.keryx.app.resources.settings_cloud_sync_on_metered_hint
import works.merc.keryx.app.resources.settings_dropbox_connect
import works.merc.keryx.app.resources.settings_dropbox_disconnect
import works.merc.keryx.app.resources.settings_google_drive_connect
import works.merc.keryx.app.resources.settings_google_drive_disconnect
import works.merc.keryx.app.resources.settings_nextcloud_connect
import works.merc.keryx.app.resources.settings_nextcloud_disconnect
import works.merc.keryx.app.resources.settings_onedrive_connect
import works.merc.keryx.app.resources.settings_onedrive_disconnect
import works.merc.keryx.app.resources.settings_last_synced
import works.merc.keryx.app.resources.setup_auth_failed
import works.merc.keryx.app.ui.i18n.errorMessage

/**
 * Cloud sync tab: provider connect/disconnect/switch, with the three confirmation dialogs.
 *
 * @param vm The view model supplying cloud provider state and handling user actions.
 */
@Composable
internal fun CloudSyncTabContent(vm: SettingsViewModel) {
    val connectedType by vm.connectedType.collectAsState()
    val connectingType by vm.connectingType.collectAsState()
    val initialSyncingType by vm.initialSyncingType.collectAsState()
    val connectFailedType by vm.connectFailedType.collectAsState()
    val canCancelConnect by vm.canCancelConnect.collectAsState()
    val resetting by vm.resetting.collectAsState()
    val lastSyncedAtText by vm.lastSyncedAtText.collectAsState()
    val lastSyncError by vm.lastSyncError.collectAsState()
    val lastSyncAuthFailed by vm.lastSyncAuthFailed.collectAsState()
    val syncing by vm.syncing.collectAsState()
    val syncPhase by vm.syncPhase.collectAsState()
    val disconnecting by vm.disconnecting.collectAsState()
    val canSyncNow by vm.canSyncNow.collectAsState()
    val meteredSyncMode by vm.meteredSyncMode.collectAsState()
    val syncDeferredForNetwork by vm.syncDeferredForNetwork.collectAsState()
    // Confirmation-dialog triggers for the disruptive cloud-storage actions. Starting a fresh connect
    // stays immediate — it's low-risk (just opens a browser).
    // Leaving a provider — disconnecting it, or switching to another — is asked by the view model, which also
    // tells what this device would be without.
    val leaveConfirmation by vm.leaveConfirmation.collectAsState()
    DisposableEffect(vm) { onDispose { vm.closeLeaveConfirmation() } }
    var confirmingAbortConnect by remember { mutableStateOf<CloudStorageType?>(null) }
    // Confirms the destructive "reset cloud data" (delete the cloud DB, re-upload local fresh).
    // Unlike the other confirm-triggers, the dialog's title/body/action carry no provider name, so
    // there's nothing to hold onto beyond "is it showing".
    var confirmingResetCloudData by remember { mutableStateOf(false) }
    // The open server-address dialog of a provider that requiresServerUrl (Nextcloud), with what
    // to do once the address passed — connect, switch or reconnect. Cancelling it does nothing.
    // Saveable, so the dialog survives an activity recreation (rotation) on Android.
    var askingServer by rememberSaveable(stateSaver = ServerDialogRequestSaver) {
        mutableStateOf<ServerDialogRequest?>(null)
    }
    val scope = rememberCoroutineScope()
    // The Reconnect action's read of the stored server, while it runs. A second click meanwhile is
    // ignored, so a lookup can never open the dialog again after the user cancelled it.
    var reconnectLookup by remember { mutableStateOf<Job?>(null) }

    Column(Modifier.fillMaxWidth().padding(16.dp)) {
        val connected = connectedType
        // Only one provider can be connected at a time. Reinforce that in words.
        Text(
            stringResource(Res.string.settings_cloud_sync_hint),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        SettingsCard {
            // Always show every available provider, in a fixed order (never collapse to just the
            // connected one).
            vm.availableCloudTypes.forEachIndexed { index, type ->
                if (index > 0) Spacer(Modifier.height(4.dp))
                val isConnected = connected == type
                CloudProviderRow(
                    type = type,
                    connected = isConnected,
                    connecting = connectingType == type,
                    canCancel = canCancelConnect,
                    // "Reset"/"switch provider" stay blocked through the OAuth wait, the initial
                    // sync that follows a fresh connect, and a disconnect tearing this row down —
                    // each would race state the other is still writing. "Disconnect" is looser
                    // (leaveEnabled below): it stays available through the initial sync, since
                    // leaving is always a safe exit regardless of what a sync is doing.
                    idleEnabled = connectingType == null && initialSyncingType == null && !disconnecting,
                    leaveEnabled = connectingType == null && !disconnecting,
                    failed = connectFailedType == type,
                    lastSyncedAtText = if (isConnected) lastSyncedAtText else null,
                    // Only meaningful for the connected provider: it's why its background syncs
                    // are currently failing (an expired token, a transient outage, bad cloud data).
                    lastSyncErrorText = if (isConnected) lastSyncError?.let { errorMessage(it) } else null,
                    // Swaps this row's recovery action from "reset sync data" to "reconnect" — see
                    // CloudProviderRow's own comment for why the two are mutually exclusive.
                    authFailed = isConnected && lastSyncAuthFailed,
                    // An automatic sync is waiting for a network that allows it (see
                    // SyncRepository.syncDeferredForNetwork); "Sync now" below still runs at once.
                    deferredForNetwork = isConnected && syncDeferredForNetwork,
                    resetting = resetting,
                    // Live progress for the connected row, in priority order: an in-flight
                    // disconnect (waiting out a sync it must let finish first — see
                    // SettingsViewModel.disconnect's KDoc), then a running sync's current phase.
                    // Neither applies to any other row, nor once both have settled (falls back to
                    // lastSyncedAtText inside CloudProviderRow).
                    statusText = cloudProviderRowStatusText(
                        type = type,
                        connectedType = connected,
                        disconnecting = disconnecting,
                        syncing = syncing,
                        syncPhase = syncPhase,
                        connectingType = connectingType,
                    ),
                    // No connection to replace: a fresh connect is low-risk, so do it directly
                    // (after asking for the server, for a self-hosted provider). Otherwise
                    // confirm the switch first.
                    onSelect = {
                        when {
                            vm.connectionReplacedBy(type) != null -> vm.askToLeave(type)
                            type.requiresServerUrl -> askingServer = ServerDialogRequest(type, ServerDialogKind.CONNECT, "")
                            else -> vm.connect(type)
                        }
                    },
                    onCancel = { confirmingAbortConnect = type },
                    onDisconnect = { vm.askToLeave() },
                    onResetCloudData = { confirmingResetCloudData = true },
                    onReconnect = {
                        when {
                            !type.requiresServerUrl -> vm.reconnect()
                            reconnectLookup?.isActive == true -> Unit
                            // Read the stored server before the reconnect clears it, to start from it.
                            else -> reconnectLookup = scope.launch {
                                askingServer = ServerDialogRequest(
                                    type,
                                    ServerDialogKind.RECONNECT,
                                    vm.reconnectServerUrl().orEmpty(),
                                )
                            }
                        }
                    },
                )
            }
        }
        // Only where the platform reports metered networks (Android, iOS). Shown whether or not a
        // provider is connected: it is a device-local setting that can be chosen before connecting,
        // and connecting or disconnecting then never moves the "Sync now" button below it.
        if (vm.meteredSettingSupported) {
            Spacer(Modifier.height(8.dp))
            SettingsCard {
                val meteredModeLabel = stringResource(Res.string.settings_cloud_sync_metered_mode)
                Text(meteredModeLabel, style = MaterialTheme.typography.bodyLarge)
                SegmentedControl(
                    options = listOf(
                        MeteredSyncMode.NEVER to stringResource(Res.string.settings_cloud_sync_metered_never),
                        MeteredSyncMode.DELTAS_ONLY to stringResource(Res.string.settings_cloud_sync_metered_changes_only),
                        MeteredSyncMode.ALWAYS to stringResource(Res.string.settings_cloud_sync_metered_always),
                    ),
                    selected = meteredSyncMode,
                    onSelect = vm::setMeteredSyncMode,
                    label = meteredModeLabel,
                )
                // Both explanations stay on screen whatever is selected, so changing the choice never
                // changes the card's height (layout stability).
                // The network's scope first (what "mobile data" covers), then what "Changes only" does with it.
                Text(
                    stringResource(Res.string.settings_cloud_sync_on_metered_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    stringResource(Res.string.settings_cloud_sync_metered_changes_only_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        // The same manual sync as Home's cloud button, placed where a sync failure is reported
        // (a sync-error notification opens this tab), so retrying needs no trip back to Home.
        // Always present and only disabled when unavailable (no provider, something else running,
        // an auth failure the row's own "reconnect" must fix first), per the layout-stability rule.
        // Kept out of CloudProviderRow: a third labelled action would overrun that row's width.
        // Labelled on every platform (unlike the row's own actions): it stands alone on its line.
        ProviderActionButton(
            label = stringResource(Res.string.menu_feed_sync_now),
            icon = KeryxIcons.Cloud,
            onClick = { vm.syncNow() },
            kind = IconButtonKind.Standard,
            enabled = canSyncNow,
            busy = syncing && connected != null,
            iconOnly = false,
        )
    }

    CloudSyncDialogs(
        vm = vm,
        connectedType = connectedType,
        askingServer = askingServer,
        setAskingServer = { askingServer = it },
        leaveConfirmation = leaveConfirmation,
        confirmingAbortConnect = confirmingAbortConnect,
        setConfirmingAbortConnect = { confirmingAbortConnect = it },
        confirmingResetCloudData = confirmingResetCloudData,
        setConfirmingResetCloudData = { confirmingResetCloudData = it },
    )
}

/**
 * [CloudSyncTabContent]'s dialogs: the server-address dialog and the confirmations for disconnect,
 * abort-connect, reset and switch. Each shows while its value is set; the state stays owned by
 * [CloudSyncTabContent] and is written back through the setters, except the question whether to leave the
 * connected provider, which is the view model's.
 */
@Composable
private fun CloudSyncDialogs(
    vm: SettingsViewModel,
    connectedType: CloudStorageType?,
    askingServer: ServerDialogRequest?,
    setAskingServer: (ServerDialogRequest?) -> Unit,
    leaveConfirmation: LeaveConfirmation?,
    confirmingAbortConnect: CloudStorageType?,
    setConfirmingAbortConnect: (CloudStorageType?) -> Unit,
    confirmingResetCloudData: Boolean,
    setConfirmingResetCloudData: (Boolean) -> Unit,
) {
    askingServer?.let { request ->
        NextcloudServerDialog(
            initialUrl = request.initialUrl,
            onDismiss = { setAskingServer(null) },
            onConfirmed = { connectRequest ->
                setAskingServer(null)
                when (request.kind) {
                    ServerDialogKind.CONNECT -> vm.connect(request.type, connectRequest)
                    ServerDialogKind.RECONNECT -> vm.reconnect(connectRequest)
                    ServerDialogKind.SWITCH -> vm.switchTo(request.type, connectRequest)
                }
            },
        )
    }
    leaveConfirmation?.let { leaving ->
        val to = leaving.to
        KeryxAlertDialog(
            title = if (to == null) {
                stringResource(Res.string.settings_cloud_disconnect_confirm_title, leaving.from.brandLabel())
            } else {
                stringResource(Res.string.settings_cloud_switch_confirm_title, to.brandLabel())
            },
            text = { LeaveConfirmationText(leaving, onDownload = vm::downloadMissingTexts) },
            confirmText = stringResource(
                if (to == null) leaving.from.disconnectLabel() else Res.string.settings_cloud_switch_confirm_action,
            ),
            dismissText = stringResource(Res.string.common_cancel),
            onConfirm = {
                vm.closeLeaveConfirmation()
                when {
                    to == null -> vm.disconnect()
                    // The server is asked for only once the switch is confirmed; cancelling that dialog
                    // leaves the current connection alone.
                    to.requiresServerUrl -> setAskingServer(ServerDialogRequest(to, ServerDialogKind.SWITCH, ""))
                    else -> vm.switchTo(to)
                }
            },
            onDismissRequest = { vm.closeLeaveConfirmation() },
        )
    }
    confirmingAbortConnect?.let { type ->
        KeryxConfirmDialog(
            title = stringResource(Res.string.settings_cloud_abort_connect_confirm_title, type.brandLabel()),
            body = stringResource(Res.string.settings_cloud_abort_connect_confirm_body),
            confirmText = stringResource(Res.string.common_abort),
            onConfirm = { vm.cancelConnect(); setConfirmingAbortConnect(null) },
            onDismiss = { setConfirmingAbortConnect(null) },
        )
    }
    if (confirmingResetCloudData) {
        ResetCloudDataConfirmDialog(
            onConfirm = { vm.resetCloudData(); setConfirmingResetCloudData(false) },
            onDismiss = { setConfirmingResetCloudData(false) },
        )
    }
}

/**
 * The body of the question whether to leave the connected provider: what leaving does, and, when some articles' texts are only
 * in its cloud storage, how many and a button that downloads them first.
 */
@Composable
internal fun LeaveConfirmationText(leaving: LeaveConfirmation, onDownload: () -> Unit) {
    Column {
        Text(
            if (leaving.to == null) {
                stringResource(Res.string.settings_cloud_disconnect_confirm_body)
            } else {
                stringResource(Res.string.settings_cloud_switch_confirm_body, leaving.from.brandLabel())
            },
        )
        val advice = leaving.advice ?: return@Column
        // A plural takes an Int; past its range the exact number says nothing more.
        val count = leaving.missingTexts.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        Spacer(Modifier.height(12.dp))
        Text(pluralStringResource(Res.plurals.settings_cloud_missing_texts, count, count))
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(
                when (advice) {
                    MissingTextsAdvice.DOWNLOAD_FIRST -> Res.string.settings_cloud_missing_texts_download_first
                    MissingTextsAdvice.NOT_NOW -> Res.string.settings_cloud_missing_texts_not_now
                    MissingTextsAdvice.SOME_LEFT -> Res.string.settings_cloud_missing_texts_some_left
                },
            ),
        )
        Spacer(Modifier.height(8.dp))
        FlatTonalButton(onClick = onDownload, enabled = leaving.canDownload) {
            Text(stringResource(Res.string.settings_cloud_missing_texts_download))
        }
    }
}

/** Which action a checked server address runs. */
internal enum class ServerDialogKind { CONNECT, RECONNECT, SWITCH }

/**
 * An open server-address dialog: the provider, the action a checked address runs, and the address it
 * starts from. Plain data (no lambda) so [ServerDialogRequestSaver] can keep it across an activity
 * recreation; the action is rebuilt from [kind] when the address is confirmed.
 */
internal data class ServerDialogRequest(
    val type: CloudStorageType,
    val kind: ServerDialogKind,
    val initialUrl: String,
)

/** Saves a [ServerDialogRequest] as `[type id, kind name, initial URL]`. */
internal val ServerDialogRequestSaver: Saver<ServerDialogRequest?, Any> = listSaver(
    save = { request -> if (request == null) emptyList() else listOf(request.type.id, request.kind.name, request.initialUrl) },
    restore = { values ->
        val type = CloudStorageType.fromId(values.getOrNull(0))
        val kind = ServerDialogKind.entries.firstOrNull { it.name == values.getOrNull(1) }
        val url = values.getOrNull(2)
        if (type == null || kind == null || url == null) null else ServerDialogRequest(type, kind, url)
    },
)

/**
 * The destructive "reset cloud sync data" confirmation, shared by this tab's own reset button and
 * the notification center's `ResetCloudData` action so both routes ask the same question.
 */
@Composable
internal fun ResetCloudDataConfirmDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    KeryxConfirmDialog(
        title = stringResource(Res.string.settings_cloud_reset_confirm_title),
        body = stringResource(Res.string.settings_cloud_reset_confirm_body),
        confirmText = stringResource(Res.string.settings_cloud_reset_confirm_action),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        destructive = true,
    )
}

/**
 * Brand name for a cloud provider's connection row. Deliberately a hardcoded literal, not a
 * string resource — these are untranslated product names.
 */
private fun CloudStorageType.brandLabel(): String = when (this) {
    CloudStorageType.DROPBOX -> "Dropbox"
    CloudStorageType.GOOGLE_DRIVE -> "Google Drive"
    CloudStorageType.ONEDRIVE -> "OneDrive"
    CloudStorageType.NEXTCLOUD -> "Nextcloud"
}

/**
 * Provides the localized label for connecting to the cloud storage provider.
 *
 * @return The provider-specific connect button label resource.
 */
private fun CloudStorageType.connectLabel(): StringResource = when (this) {
    CloudStorageType.DROPBOX -> Res.string.settings_dropbox_connect
    CloudStorageType.GOOGLE_DRIVE -> Res.string.settings_google_drive_connect
    CloudStorageType.ONEDRIVE -> Res.string.settings_onedrive_connect
    CloudStorageType.NEXTCLOUD -> Res.string.settings_nextcloud_connect
}

/**
 * Gets the localized label for disconnecting from the cloud provider.
 *
 * @return The provider-specific disconnect label resource.
 */
private fun CloudStorageType.disconnectLabel(): StringResource = when (this) {
    CloudStorageType.DROPBOX -> Res.string.settings_dropbox_disconnect
    CloudStorageType.GOOGLE_DRIVE -> Res.string.settings_google_drive_disconnect
    CloudStorageType.ONEDRIVE -> Res.string.settings_onedrive_disconnect
    CloudStorageType.NEXTCLOUD -> Res.string.settings_nextcloud_disconnect
}

/**
 * One trailing action on a provider row: a labelled button on desktop, an icon-only
 * [TooltipIconButton] on a touch-primary platform. Two labelled buttons plus the provider name
 * cannot fit a phone-width settings dialog in any locale — they need ~340-366dp of ~288dp.
 *
 * [kind] is the one emphasis axis, rendered by each platform's own means: the icon-only button
 * takes it as its container, while labelled it selects the button component (`Primary` -> the
 * filled `FlatButton`, `Destructive` -> `FlatTonalButton(destructive = true)`, anything else -> a
 * plain `FlatTonalButton`). The glyph therefore never needs its own tint — it inherits the
 * container's content color (`onPrimary` / `onErrorContainer`) on both platforms.
 *
 * @param busy Swaps the glyph for a spinner in the same fixed slot, so the swap can't reflow.
 * @param iconOnly Overridable for tests only (mirrors `listRowMinHeight`'s own parameter).
 */
@Composable
private fun ProviderActionButton(
    label: String,
    icon: DrawableResource,
    onClick: () -> Unit,
    kind: IconButtonKind,
    enabled: Boolean = true,
    busy: Boolean = false,
    iconOnly: Boolean = isTouchPrimary,
) {
    // 18dp for desktop's labelled buttons; CLOUD_ROW_ICON_SIZE for icon-only buttons.
    val glyphSize = if (iconOnly) CLOUD_ROW_ICON_SIZE else 18.dp
    val glyph: @Composable () -> Unit = {
        BusyGlyph(
            busy = busy,
            icon = icon,
            size = glyphSize,
            // Follow the container's content color: a primary-filled container would otherwise
            // hide SmallSpinner's own `primary` default entirely.
            spinnerColor = LocalContentColor.current,
            // Icon-only: the glyph is the sole carrier of the label (as at every other
            // TooltipIconButton call site — neither actual sets an onClickLabel). Labelled: the
            // Text beside it announces the action, so the glyph is decorative.
            contentDescription = label.takeIf { iconOnly },
        )
    }
    if (iconOnly) {
        TooltipIconButton(tooltip = label, onClick = onClick, enabled = enabled, kind = kind, content = glyph)
        return
    }
    val labelled: @Composable () -> Unit = { GlyphLabel(label, glyph) }
    when (kind) {
        IconButtonKind.Primary -> FlatButton(onClick = onClick, enabled = enabled, content = labelled)
        IconButtonKind.Destructive ->
            FlatTonalButton(onClick = onClick, enabled = enabled, destructive = true, content = labelled)
        IconButtonKind.Standard, IconButtonKind.Secondary ->
            FlatTonalButton(onClick = onClick, enabled = enabled, content = labelled)
    }
}

/** Fixed size for the action glyphs (and their busy spinner) in icon-only mode. */
private val CLOUD_ROW_ICON_SIZE = 20.dp

/** Top padding above the connected row's status slot content (spinner+phase, "disconnecting…",
 * or the last-synced subtitle) — shared with the slot's own reserved-height calculation inside
 * [CloudProviderRow] so the box is always tall enough for its own content. */
private val CLOUD_STATUS_SLOT_TOP_PADDING = 2.dp

/** Opacity of the provider row's secondary status text (sync phase, last synced, network deferral). */
private const val CLOUD_STATUS_TEXT_ALPHA = 0.8f

/** Localized progress text for a running sync's current phase, for the connected row's status slot. */
@Composable
private fun SyncPhase.statusText(): String = when (this) {
    // IDLE is reached between phase transitions inside a single sync (never observable as its own
    // steady state while `syncing` is true, but the read and the write are two different threads'
    // worth of StateFlow updates, so a caller can still catch it mid-transition) — falls back to
    // the generic "syncing" text rather than showing nothing for that instant.
    SyncPhase.IDLE -> stringResource(Res.string.settings_cloud_syncing)
    SyncPhase.CHECKING -> stringResource(Res.string.settings_cloud_phase_checking)
    SyncPhase.DOWNLOADING -> stringResource(Res.string.settings_cloud_phase_downloading)
    SyncPhase.MERGING -> stringResource(Res.string.settings_cloud_phase_merging)
    SyncPhase.FETCHING_BODIES -> stringResource(Res.string.settings_cloud_phase_fetching_bodies)
    SyncPhase.INDEXING -> stringResource(Res.string.settings_cloud_phase_indexing)
    SyncPhase.PREPARING -> stringResource(Res.string.settings_cloud_phase_preparing)
    SyncPhase.UPLOADING -> stringResource(Res.string.settings_cloud_phase_uploading)
    SyncPhase.ARCHIVING -> stringResource(Res.string.settings_cloud_phase_archiving)
}

/**
 * Resolves the live status text for a single cloud-provider row from ViewModel state. Besides the
 * connected row's progress, a provider whose connect waits on a browser sign-in it only learns of by
 * polling (Nextcloud — up to 20 minutes) says so while it connects.
 */
@Composable
internal fun cloudProviderRowStatusText(
    type: CloudStorageType,
    connectedType: CloudStorageType?,
    disconnecting: Boolean,
    syncing: Boolean,
    syncPhase: SyncPhase,
    connectingType: CloudStorageType? = null,
): String? = when {
    connectingType == type && type.requiresServerUrl -> stringResource(Res.string.nextcloud_login_waiting)
    connectedType != type -> null
    disconnecting -> stringResource(Res.string.settings_cloud_disconnecting)
    syncing -> syncPhase.statusText()
    else -> null
}

/**
 * Displays a cloud provider's connection state, available actions, and synchronization details.
 *
 * @param leaveEnabled Enables the disconnect action. Looser than [idleEnabled] — a running initial
 *   sync (see `SettingsViewModel.connect`'s KDoc) leaves this true so leaving stays available, while
 *   [idleEnabled] (gating "reset"/"switch provider", both of which would race that same sync) stays
 *   false. Defaults to [idleEnabled] so every other call site (including existing tests) keeps its
 *   original single-condition behavior.
 * @param lastSyncedAtText Formatted time of the provider's most recent synchronization, or null.
 * @param lastSyncErrorText Localized explanation of the provider's current synchronization failure, or null.
 * @param statusText Live progress text (a sync phase, or "disconnecting…") shown in the same slot
 *   [lastSyncedAtText] otherwise occupies, taking priority over it — see the status slot below.
 *   Only ever non-null for the connected row.
 * @param deferredForNetwork An automatic sync is waiting for a network that allows it; a wrapping
 *   notice below the status slot says so, whatever the slot itself shows.
 * @param iconOnly Whether the trailing actions drop their labels — see [ProviderActionButton]. Only
 *   overridden by tests; production always takes the platform's own answer.
 * @param onSelect Invoked to select or connect the provider.
 * @param onCancel Invoked to abort an in-progress connection.
 * @param onDisconnect Invoked to disconnect the provider.
 * @param onResetCloudData Invoked to reset the provider's cloud data.
 */
@Composable
internal fun CloudProviderRow(
    type: CloudStorageType,
    connected: Boolean,
    connecting: Boolean,
    canCancel: Boolean,
    idleEnabled: Boolean,
    failed: Boolean,
    leaveEnabled: Boolean = idleEnabled,
    lastSyncedAtText: String? = null,
    lastSyncErrorText: String? = null,
    statusText: String? = null,
    authFailed: Boolean = false,
    resetting: Boolean = false,
    deferredForNetwork: Boolean = false,
    iconOnly: Boolean = isTouchPrimary,
    onSelect: () -> Unit,
    onCancel: () -> Unit,
    onDisconnect: () -> Unit,
    onResetCloudData: () -> Unit,
    /** No default: a call site that forgets this would render a button that silently does nothing. */
    onReconnect: () -> Unit,
) {
    // The connected row gets a step-up accent (same secondaryContainer/onSecondaryContainer
    // tokens desktop's settings-dialog tab bar, SecondaryScrollableTabRow, uses for its selected
    // tab) so it still stands out once nested inside the outer SettingsCard's surfaceContainerLow
    // background; unconnected rows stay
    // transparent (no extra tint over the card).
    val contentColor = if (connected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface
    // Derived from scaled typography (not a hardcoded dp constant) so the box stays tall enough
    // for its content at the theme's largest supported fontScale (KeryxTheme clamps to 1.6) — see
    // rememberArticleRowMetrics() in ArticleRowComponents.kt for the same pattern.
    val density = LocalDensity.current
    val statusLabelLineHeight = MaterialTheme.typography.labelSmall.lineHeight
    val statusSlotHeight = remember(density, statusLabelLineHeight) {
        with(density) { statusLabelLineHeight.toDp() } + CLOUD_STATUS_SLOT_TOP_PADDING
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .background(if (connected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    type.brandLabel(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = contentColor,
                    // A `Row` measures its non-weighted children first, so the trailing actions
                    // always take their intrinsic width and only the remainder reaches the name.
                    // Truncating here is what keeps that remainder from becoming four wrapped lines.
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (connected) {
                // Disabled during a switch (old provider's revoke in flight, connectingType != null)
                // or a reset in progress, so neither destructive action can be re-triggered mid-op.
                val enabled = idleEnabled && !resetting
                // Looser than `enabled`: stays true through the initial sync a fresh connect starts
                // (see SettingsViewModel.connect's KDoc) and through a switch's teardown, since
                // leaving is always a safe exit — only a reset actually in flight blocks it (the
                // disconnect that would follow must not race that reset's own writes).
                val leaveOk = leaveEnabled && !resetting
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    // One recovery slot, never two: a third button would both change this row's
                    // child count with state (see the ui-guidelines skill's layout-stability rule)
                    // and overrun the width desktop's labelled buttons have to share with the
                    // provider name. The two are mutually exclusive anyway — resetting the cloud
                    // data needs a working authorization of its own, so it is exactly the wrong
                    // thing to offer while authorization is what broke. Disconnect stays beside it
                    // either way, so leaving is never gated on repairing first.
                    if (authFailed) {
                        ProviderActionButton(
                            label = stringResource(Res.string.settings_cloud_reconnect),
                            icon = KeryxIcons.Refresh,
                            onClick = onReconnect,
                            kind = IconButtonKind.Primary,
                            enabled = enabled,
                            iconOnly = iconOnly,
                        )
                    } else {
                        ProviderActionButton(
                            label = stringResource(Res.string.settings_cloud_reset),
                            icon = KeryxIcons.Delete,
                            onClick = onResetCloudData,
                            kind = IconButtonKind.Destructive,
                            enabled = enabled,
                            busy = resetting,
                            iconOnly = iconOnly,
                        )
                    }
                    ProviderActionButton(
                        label = stringResource(type.disconnectLabel()),
                        icon = KeryxIcons.LinkOff,
                        onClick = onDisconnect,
                        kind = IconButtonKind.Secondary,
                        enabled = leaveOk,
                        iconOnly = iconOnly,
                    )
                }
            } else if (connecting && canCancel) {
                // Still waiting on the OAuth browser redirect — offer an explicit abort. Labelled,
                // the spinner rides inside the button (as it always has); icon-only it needs its own
                // slot, so the button can keep showing the abort glyph instead of progress.
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (iconOnly) {
                        SmallSpinner(
                            size = CLOUD_ROW_ICON_SIZE, // matches the icon-only glyph size beside it
                            color = LocalContentColor.current,
                        )
                    }
                    ProviderActionButton(
                        label = stringResource(Res.string.common_abort),
                        icon = KeryxIcons.CloseOutlined,
                        onClick = onCancel,
                        kind = IconButtonKind.Secondary,
                        busy = !iconOnly,
                        iconOnly = iconOnly,
                    )
                }
            } else {
                // Idle, or past the cancellable window (finishing up: saving tokens/settings/syncing).
                ProviderActionButton(
                    label = stringResource(type.connectLabel()),
                    icon = KeryxIcons.Link,
                    onClick = onSelect,
                    kind = IconButtonKind.Primary,
                    // idleEnabled means "not busy connecting"; !resetting is combined here too so a
                    // reset in progress on the connected provider also blocks switching providers.
                    enabled = idleEnabled && !resetting,
                    busy = connecting,
                    iconOnly = iconOnly,
                )
            }
        }
        // Fixed-height status slot under the provider name (only the connected row ever has
        // content here) — reserved unconditionally so a sync starting or finishing never changes
        // this row's height (the ui-guidelines skill's layout-stability rule). In priority order:
        // live progress (statusText — a sync phase or "disconnecting…"), then the last-synced
        // subtitle, then nothing. Its own full-width line so it never wraps against the trailing
        // action buttons.
        Box(Modifier.height(statusSlotHeight)) {
            when {
                statusText != null -> Row(
                    modifier = Modifier.padding(top = CLOUD_STATUS_SLOT_TOP_PADDING),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SmallSpinner(size = 12.dp, color = contentColor)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        statusText,
                        style = MaterialTheme.typography.labelSmall,
                        color = contentColor.copy(alpha = CLOUD_STATUS_TEXT_ALPHA),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                lastSyncedAtText != null -> Text(
                    stringResource(Res.string.settings_last_synced, lastSyncedAtText),
                    style = MaterialTheme.typography.labelSmall,
                    color = contentColor.copy(alpha = CLOUD_STATUS_TEXT_ALPHA),
                    modifier = Modifier.padding(top = CLOUD_STATUS_SLOT_TOP_PADDING),
                )
            }
        }
        // A sync waiting for a network that allows it. Outside the fixed-height slot above because
        // the message is a full sentence that must wrap at phone width, and it stays up while a
        // manual sync's progress shows, so it appears and disappears only with the deferral itself.
        if (deferredForNetwork) {
            Text(
                stringResource(Res.string.settings_cloud_sync_deferred_network),
                style = MaterialTheme.typography.labelSmall,
                color = contentColor.copy(alpha = CLOUD_STATUS_TEXT_ALPHA),
                modifier = Modifier.padding(bottom = 4.dp),
            )
        }
        // An in-progress sync failure (localized per ErrorKind by the caller) takes precedence: it
        // describes the live state of a working connection, whereas `failed` only reports that the
        // last connect attempt didn't complete.
        val errorText = lastSyncErrorText ?: stringResource(Res.string.setup_auth_failed).takeIf { failed }
        errorText?.let {
            Text(
                it,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(bottom = 4.dp),
            )
        }
    }
}
