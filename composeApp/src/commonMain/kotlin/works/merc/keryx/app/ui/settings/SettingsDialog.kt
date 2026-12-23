package works.merc.keryx.app.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import works.merc.keryx.app.core.SETTINGS_TAB_CLOUD_SYNC
import works.merc.keryx.app.core.SETTINGS_TAB_DATA
import works.merc.keryx.app.core.SETTINGS_TAB_UPDATES
import works.merc.keryx.app.platform.selfUpdateCheckSupported
import works.merc.keryx.app.ui.common.KeryxDialogTab
import works.merc.keryx.app.ui.common.KeryxIcons
import works.merc.keryx.app.ui.common.KeryxTabDialog
import works.merc.keryx.app.resources.Res
import works.merc.keryx.app.resources.settings_cloud_sync
import works.merc.keryx.app.resources.settings_tab_data
import works.merc.keryx.app.resources.settings_tab_general
import works.merc.keryx.app.resources.settings_tab_notifications
import works.merc.keryx.app.resources.settings_title
import works.merc.keryx.app.resources.settings_updates

/**
 * Ids of the settings tabs only the Compose UI addresses. The tabs `:shared` also opens are
 * `SETTINGS_TAB_CLOUD_SYNC` / `SETTINGS_TAB_DATA` / `SETTINGS_TAB_UPDATES` in `core/Constants.kt`; all five match the
 * SwiftUI app's `SettingsNavigation.swift`.
 */
internal const val SETTINGS_TAB_GENERAL = "general"
internal const val SETTINGS_TAB_NOTIFICATIONS = "notifications"

/**
 * The settings screen (see [KeryxTabDialog]): a modeless, macOS-System-Settings-style tabbed
 * dialog window on desktop; on Android, a near-fullscreen, modal `Dialog` that lists the categories
 * and opens one as a detail screen, each with its own back arrow, since a near-fullscreen surface
 * otherwise leaves no other way out. Each tab's content lives in its own file (`GeneralTab` /
 * `NotificationsTab` / `CloudSyncTab` / `DataTab` / `UpdatesTab`), with shared building blocks in
 * `SettingsComponents`.
 *
 * @param onDismiss Called when the dialog should be dismissed.
 * @param permissionPrompt App's notification-permission prompt, handed to the Notifications tab.
 * @param initialTabId The tab shown when the dialog opens, or `null` for the default entry (Android's
 *   category list, desktop's first tab). A notification's `ShowSettingsTab` action opens the dialog
 *   directly on the tab where the problem is fixable.
 * @param tabRequestToken Bumped by the caller on every fresh explicit navigation request (a
 *   notification action or the "Open Settings" menu command), so the dialog jumps to [initialTabId]
 *   even if it's already open on that same tab id and the user has since switched tabs manually.
 */
@Composable
internal fun SettingsDialog(
    onDismiss: () -> Unit,
    permissionPrompt: NotificationPermissionPrompt,
    initialTabId: String? = null,
    tabRequestToken: Int = 0,
) {
    val vm = koinInject<SettingsViewModel>()

    // The cloud-sync tab exists only when at least one cloud provider was configured at build time.
    // availableCloudTypes is stable across the dialog's life.
    val tabs = buildList {
        add(KeryxDialogTab(SETTINGS_TAB_GENERAL, stringResource(Res.string.settings_tab_general), KeryxIcons.Tune))
        add(KeryxDialogTab(SETTINGS_TAB_NOTIFICATIONS, stringResource(Res.string.settings_tab_notifications), KeryxIcons.Notifications))
        if (vm.availableCloudTypes.isNotEmpty()) {
            add(KeryxDialogTab(SETTINGS_TAB_CLOUD_SYNC, stringResource(Res.string.settings_cloud_sync), KeryxIcons.Cloud))
        }
        add(KeryxDialogTab(SETTINGS_TAB_DATA, stringResource(Res.string.settings_tab_data), KeryxIcons.Storage))
        // Hidden where there's an app-store update mechanism to defer to instead (see
        // selfUpdateCheckSupported's KDoc) — checkForUpdateAndNotify is gated the same way, so this
        // tab would otherwise always show "up to date" without ever being able to find anything.
        if (selfUpdateCheckSupported) {
            add(KeryxDialogTab(SETTINGS_TAB_UPDATES, stringResource(Res.string.settings_updates), KeryxIcons.Update))
        }
    }

    var selectedTabId by rememberSelectedTabId(initialTabId, tabRequestToken, tabs)

    KeryxTabDialog(
        onDismissRequest = onDismiss,
        tabs = tabs,
        selectedTabId = selectedTabId,
        onSelectTab = { selectedTabId = it },
        title = stringResource(Res.string.settings_title),
    ) { tabId ->
        when (tabId) {
            SETTINGS_TAB_GENERAL -> GeneralTabContent(vm)
            SETTINGS_TAB_NOTIFICATIONS -> NotificationsTabContent(vm, permissionPrompt)
            SETTINGS_TAB_CLOUD_SYNC -> CloudSyncTabContent(vm)
            SETTINGS_TAB_DATA -> DataTabContent(vm)
            SETTINGS_TAB_UPDATES -> UpdatesTabContent(vm)
            else -> Unit
        }
    }
}

/** Re-initializes to [initialTabId] whenever [tabRequestToken] changes — a fresh explicit
 *  navigation request should always land on the requested tab, even if it's the same tab id
 *  the dialog is already showing (see App.kt's ShowSettingsTab / OpenSettings handling).
 *  `null` means no tab is selected: the dialog's default entry (see [resolveSettingsEntry]). */
@Composable
internal fun rememberSelectedTabId(
    initialTabId: String?,
    tabRequestToken: Int,
    tabs: List<KeryxDialogTab>,
): MutableState<String?> =
    // Saveable so the tab the user switched to survives an Android configuration change, along
    // with the dialog itself (App.kt); a new tabRequestToken still re-initializes it.
    rememberSaveable(tabRequestToken) {
        mutableStateOf(resolveSettingsEntry(initialTabId, tabs))
    }

/**
 * The tab the settings dialog opens on for a request of [requestedTabId]: that tab when [tabs]
 * renders it, otherwise `null` — the dialog's default entry (Android's category list, desktop's
 * first tab). An unknown id falls back the same way (e.g. a `ShowSettingsTab("cloud_sync")`
 * notification surviving into a build with no cloud provider configured), so the dialog never
 * opens on a tab id that isn't actually rendered.
 */
internal fun resolveSettingsEntry(requestedTabId: String?, tabs: List<KeryxDialogTab>): String? =
    requestedTabId?.takeIf { id -> tabs.any { it.id == id } }
