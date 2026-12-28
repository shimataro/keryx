import KeryxShared
import SwiftUI

/// Cloud sync tab: provider connect/disconnect/switch, with the three confirmation dialogs, and a
/// standing "Sync Now" button — mirrors Compose's own `CloudSyncTabContent`/`CloudProviderRow`
/// (`CloudSyncTab.kt`). The providers share one `GroupBox`, the counterpart of Compose's own
/// `SettingsCard` around its provider rows.
struct CloudSyncSettingsTab: View {
    let oauthCoordinator: OAuthSessionCoordinator
    let cloudSync: CloudSyncObservable
    /// Writes the "automatic sync over mobile data" setting (its one setter is
    /// `PreferencesController.setMeteredSyncMode`); the picker reads `cloudSync`'s mirror of it.
    let preferences: PreferencesObservable

    @State private var confirmReset = false
    @State private var confirmAbort: CloudStorageType?
    /// The open server sheet of a provider that `requiresServerUrl` (Nextcloud), with what to do
    /// once the address passed — connect, switch or reconnect. Cancelling it does nothing.
    @State private var serverPrompt: NextcloudServerPrompt?
    /// Reconnect's read of the stored server, while it runs (see `reconnect(_:)`).
    @State private var reconnectLookup: Task<Void, Never>?

    /// Gates "reset"/"switch provider"/"reconnect" — each would race a connect/initial-sync/
    /// disconnect still in flight. See `CloudProviderRow`'s own KDoc (`CloudSyncTab.kt`).
    private var idleEnabled: Bool {
        cloudSync.connectingType == nil && cloudSync.initialSyncingType == nil && !cloudSync.disconnecting
    }

    /// Gates "disconnect" — looser than `idleEnabled`: leaving stays available through the initial
    /// sync a fresh connect starts, since it's always a safe exit.
    private var leaveEnabled: Bool {
        cloudSync.connectingType == nil && !cloudSync.disconnecting
    }

    var body: some View {
        Form {
            #if os(iOS)
            // The grouped form's own sections, not a `GroupBox` inside one: that nested a second
            // inset box in the section and squeezed the rows.
            Section {
                ForEach(cloudSync.availableCloudTypes, id: \.self) { type in
                    row(for: type)
                }
            } footer: {
                Text(L("settings_cloud_sync_hint"))
            }

            if showsMeteredSetting {
                Section {
                    meteredPicker
                } footer: {
                    // Both explanations stay whatever is selected, so the choice never changes
                    // the section's height. The network's scope comes first, then what "Changes only" does with it.
                    VStack(alignment: .leading, spacing: 4) {
                        Text(L("settings_cloud_sync_on_metered_hint"))
                        Text(L("settings_cloud_sync_metered_changes_only_hint"))
                    }
                }
            }

            Section {
                syncNowButton
            }
            #else
            GroupBox {
                VStack(alignment: .leading, spacing: 0) {
                    ForEach(Array(cloudSync.availableCloudTypes.enumerated()), id: \.element) { index, type in
                        if index > 0 { Divider() }
                        row(for: type)
                    }
                }
            }

            // Explains the rows above, so it sits right under them in the control column.
            Text(L("settings_cloud_sync_hint"))
                .font(.caption)
                .foregroundStyle(.secondary)

            if showsMeteredSetting {
                meteredPicker
                Text(L("settings_cloud_sync_on_metered_hint"))
                    .font(.caption)
                    .foregroundStyle(.secondary)
                Text(L("settings_cloud_sync_metered_changes_only_hint"))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }

            syncNowButton
            #endif
        }
        .settingsFormPadding()
        .alert(
            cloudSync.leaveConfirmation.map(leaveTitle) ?? "",
            isPresented: Binding(get: { cloudSync.leaveConfirmation != nil }, set: { if !$0 { cloudSync.closeLeaveConfirmation() } })
        ) {
            if let leaving = cloudSync.leaveConfirmation {
                if leaving.advice != nil {
                    Button(L("settings_cloud_missing_texts_download")) { downloadFirst(leaving) }
                        .disabled(!leaving.canDownload)
                }
                if leaving.to != nil {
                    Button(L("settings_cloud_switch_confirm_action")) { leave(leaving) }
                } else {
                    Button(L(disconnectKey(leaving.from)), role: .destructive) { leave(leaving) }
                }
            }
            Button(L("common_cancel"), role: .cancel) {}
        } message: {
            Text(cloudSync.leaveConfirmation.map(leaveConfirmationMessage) ?? "")
        }
        .onDisappear { cloudSync.closeLeaveConfirmation() }
        .alert(
            L("settings_cloud_reset_confirm_title"),
            isPresented: $confirmReset
        ) {
            Button(L("settings_cloud_reset_confirm_action"), role: .destructive) { cloudSync.controller.resetCloudData() }
            Button(L("common_cancel"), role: .cancel) {}
        } message: {
            Text(L("settings_cloud_reset_confirm_body"))
        }
        .alert(
            confirmAbort.map { LF("settings_cloud_abort_connect_confirm_title", $0.brandLabel) } ?? "",
            isPresented: Binding(get: { confirmAbort != nil }, set: { if !$0 { confirmAbort = nil } })
        ) {
            Button(L("common_abort"), role: .destructive) {
                cloudSync.controller.cancelConnect()
                oauthCoordinator.cancelActiveSession()
            }
            Button(L("common_cancel"), role: .cancel) {}
        } message: {
            Text(L("settings_cloud_abort_connect_confirm_body"))
        }
        .sheet(item: $serverPrompt) { prompt in
            NextcloudServerSheet(prompt: prompt, makeController: cloudSync.makeServerController) { serverPrompt = nil }
        }
    }

    private func leaveTitle(_ leaving: LeaveConfirmation) -> String {
        if let to = leaving.to { return LF("settings_cloud_switch_confirm_title", to.brandLabel) }
        return LF("settings_cloud_disconnect_confirm_title", leaving.from.brandLabel)
    }

    /// The server is asked for only once the switch is confirmed; cancelling the sheet leaves the current
    /// connection alone. Run after the alert's own dismissal, which closes the question: the controller asks
    /// anew when the connection has changed since, and that question must stay open.
    private func leave(_ leaving: LeaveConfirmation) {
        Task { @MainActor in
            guard cloudSync.controller.confirmLeaving(leaving: leaving), let type = leaving.to else { return }
            serverPrompt = NextcloudServerPrompt(initialUrl: "") { request in
                cloudSync.controller.switchAsAgreed(to: type, request: request)
            }
        }
    }

    /// Run after the alert's own dismissal, for the same reason as ``leave(_:)``.
    private func downloadFirst(_ leaving: LeaveConfirmation) {
        Task { @MainActor in cloudSync.controller.downloadMissingTexts(leaving: leaving) }
    }

    /// Only where the platform reports metered networks (iOS — never macOS). Shown whether or not a
    /// provider is connected: it is a device-local setting that can be chosen before connecting, and
    /// connecting or disconnecting then never moves the "Sync now" button below it. Matches Compose's
    /// own `CloudSyncTabContent`.
    private var showsMeteredSetting: Bool {
        cloudSync.meteredSettingSupported
    }

    private var meteredPicker: some View {
        Picker(
            L("settings_cloud_sync_metered_mode"),
            selection: Binding(
                get: { cloudSync.meteredSyncMode },
                set: { preferences.controller.setMeteredSyncMode(mode: $0) }
            )
        ) {
            Text(L("settings_cloud_sync_metered_never")).tag(MeteredSyncMode.never)
            Text(L("settings_cloud_sync_metered_changes_only")).tag(MeteredSyncMode.deltasOnly)
            Text(L("settings_cloud_sync_metered_always")).tag(MeteredSyncMode.always)
        }
    }

    /// The provider's name leading, actions trailing, with the status and error lines stacked
    /// beneath. The name truncates to one line so the buttons always keep their intrinsic width —
    /// the same split as Compose's own `CloudProviderRow`.
    private func row(for type: CloudStorageType) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: CloudSyncRowMetrics.rowSpacing) {
                Text(type.brandLabel)
                    .lineLimit(1)
                    .truncationMode(.tail)
                Spacer(minLength: 8)
                actionButtons(for: type)
            }
            statusLine(for: type)
            errorLine(for: type)
        }
        .padding(.vertical, CloudSyncRowMetrics.verticalPadding)
    }

    /// One provider action. On iOS an icon-only button — the same as Android's own touch-primary
    /// `ProviderActionButton` (`CloudSyncTab.kt`) — with the label kept for VoiceOver, a 44pt hit
    /// area, and the borderless style a form row needs so a tap on the row does not fire every
    /// button in it. macOS keeps a labelled push button, as Compose does with a mouse.
    private func actionButton(
        _ title: String,
        systemImage: String,
        destructive: Bool = false,
        action: @escaping () -> Void
    ) -> some View {
        #if os(iOS)
        Button(action: action) {
            Label(title, systemImage: systemImage)
                .labelStyle(.iconOnly)
                .font(.title3)
                .frame(width: 44, height: 44)
                .contentShape(Rectangle())
        }
        .buttonStyle(.borderless)
        .tint(destructive ? .red : nil)
        #else
        Button(title, action: action)
        #endif
    }

    @ViewBuilder
    private func actionButtons(for type: CloudStorageType) -> some View {
        if cloudSync.connectedType == type {
            // One recovery action, never both — mutually exclusive, since resetting the cloud data
            // needs a working authorization of its own, exactly what an auth failure broke. See
            // `CloudProviderRow`'s own KDoc (`CloudSyncTab.kt`).
            let recoveryEnabled = idleEnabled && !cloudSync.resetting
            let disconnectEnabled = leaveEnabled && !cloudSync.resetting
            HStack(spacing: CloudSyncRowMetrics.actionSpacing) {
                if cloudSync.lastSyncAuthFailed {
                    actionButton(L("settings_cloud_reconnect"), systemImage: "arrow.clockwise") {
                        reconnect(type)
                    }
                    .disabled(!recoveryEnabled)
                } else {
                    actionButton(L("settings_cloud_reset"), systemImage: "trash", destructive: true) {
                        confirmReset = true
                    }
                    .disabled(!recoveryEnabled)
                }
                actionButton(L(disconnectKey(type)), systemImage: "rectangle.portrait.and.arrow.right") {
                    cloudSync.controller.askToLeave(to: nil)
                }
                .disabled(!disconnectEnabled)
            }
        } else if cloudSync.connectingType == type && cloudSync.canCancelConnect {
            // Still waiting on the OAuth browser redirect — offer an explicit abort.
            actionButton(L("common_abort"), systemImage: "xmark") { confirmAbort = type }
        } else {
            // Idle, or past the cancellable window (finishing up: saving tokens/settings/syncing) —
            // the connect/switch button itself shows a spinner rather than swapping to a separate
            // abort button, matching Compose's own `busy = connecting` on this same button.
            Button {
                if cloudSync.controller.connectionReplacedBy(type: type) != nil {
                    cloudSync.controller.askToLeave(to: type)
                } else if type.requiresServerUrl {
                    serverPrompt = NextcloudServerPrompt(initialUrl: "") { request in
                        cloudSync.controller.connect(type: type, request: request)
                    }
                } else {
                    cloudSync.controller.connect(type: type, request: CloudConnectRequest.companion.NONE)
                }
            } label: {
                #if os(iOS)
                // Icon-only, like `actionButton`; the spinner takes the icon's place.
                Label {
                    Text(L(connectKey(type)))
                } icon: {
                    if cloudSync.connectingType == type {
                        ProgressView()
                    } else {
                        Image(systemName: "link")
                    }
                }
                .labelStyle(.iconOnly)
                .font(.title3)
                .frame(width: 44, height: 44)
                .contentShape(Rectangle())
                #else
                HStack(spacing: 6) {
                    if cloudSync.connectingType == type {
                        ProgressView().controlSize(.small)
                    }
                    Text(L(connectKey(type)))
                }
                #endif
            }
            #if os(iOS)
            .buttonStyle(.borderless)
            #endif
            .disabled(!idleEnabled || cloudSync.resetting)
        }
    }

    /// Priority order: live progress (disconnecting, or the running sync's own phase) — only ever
    /// non-null for the connected row — then a sync deferred for the network, then the last-synced
    /// subtitle, then nothing. Mirrors
    /// Compose's own `cloudProviderRowStatusText` (`CloudSyncTab.kt`).
    @ViewBuilder
    private func statusLine(for type: CloudStorageType) -> some View {
        if cloudSync.connectingType == type && type.requiresServerUrl {
            // A browser sign-in the app only learns of by polling (up to 20 minutes) — say what the
            // connect waits for, as Compose's own `cloudProviderRowStatusText` does.
            HStack(spacing: 6) {
                ProgressView().controlSize(.small)
                Text(L("nextcloud_login_waiting")).font(.caption).foregroundStyle(.secondary)
            }
        } else if cloudSync.connectedType == type {
            if cloudSync.disconnecting {
                Text(L("settings_cloud_disconnecting")).font(.caption).foregroundStyle(.secondary)
            } else if cloudSync.syncing {
                HStack(spacing: 6) {
                    ProgressView().controlSize(.small)
                    Text(syncPhaseText).font(.caption).foregroundStyle(.secondary)
                }
            } else if cloudSync.syncDeferredForNetwork {
                // An automatic sync is waiting for a network that allows it; "Sync Now" still runs
                // at once. Compose shows the same notice (`deferredForNetwork`) as its own wrapping line.
                Text(L("settings_cloud_sync_deferred_network")).font(.caption).foregroundStyle(.secondary)
            } else if let lastSynced = cloudSync.lastSyncedAtText {
                Text(LF("settings_last_synced", lastSynced)).font(.caption).foregroundStyle(.secondary)
            }
        } else if cloudSync.initialSyncingType == type {
            HStack(spacing: 6) {
                ProgressView().controlSize(.small)
                Text(L("settings_cloud_syncing")).font(.caption).foregroundStyle(.secondary)
            }
        }
    }

    /// An in-progress sync failure takes precedence over a stale "last connect attempt failed"
    /// message — it describes the live state of a working connection, matching Compose's own
    /// `lastSyncErrorText ?: (setup_auth_failed if failed)` (`CloudProviderRow`).
    @ViewBuilder
    private func errorLine(for type: CloudStorageType) -> some View {
        if cloudSync.connectedType == type, let error = cloudSync.lastSyncError {
            Text(errorKindMessage(error)).font(.caption).foregroundStyle(.red)
        } else if cloudSync.connectFailedType == type {
            Text(L("setup_auth_failed")).font(.caption).foregroundStyle(.red)
        }
    }

    /// The same manual sync as Home's toolbar button, placed where a sync failure is reported (a
    /// sync-error notification opens this tab), so retrying needs no trip back to Home. Always
    /// present, only disabled when unavailable — matches Compose's own `SyncNowButton`
    /// (`CloudSyncTab.kt`).
    private var syncNowButton: some View {
        Button {
            cloudSync.controller.syncNow()
        } label: {
            HStack(spacing: 6) {
                if cloudSync.syncing && cloudSync.connectedType != nil {
                    ProgressView().controlSize(.small)
                } else {
                    Image(systemName: "cloud")
                }
                Text(L("menu_feed_sync_now"))
            }
        }
        .disabled(!cloudSync.canSyncNow)
    }

    private var syncPhaseText: String {
        switch cloudSync.syncPhase {
        case .idle: return L("settings_cloud_syncing")
        case .checking: return L("settings_cloud_phase_checking")
        case .downloading: return L("settings_cloud_phase_downloading")
        case .merging: return L("settings_cloud_phase_merging")
        case .fetchingBodies: return L("settings_cloud_phase_fetching_bodies")
        case .indexing: return L("settings_cloud_phase_indexing")
        case .preparing: return L("settings_cloud_phase_preparing")
        case .uploading: return L("settings_cloud_phase_uploading")
        case .archiving: return L("settings_cloud_phase_archiving")
        }
    }

    /// Reconnects the connected provider — for one that `requiresServerUrl`, after asking for the
    /// server again, starting from the stored one (read before the reconnect clears it).
    private func reconnect(_ type: CloudStorageType) {
        guard type.requiresServerUrl else {
            cloudSync.controller.reconnect(request: CloudConnectRequest.companion.NONE)
            return
        }
        // A second tap while the stored server is still being read is ignored, so a lookup can never
        // open the sheet again after the user cancelled it.
        guard reconnectLookup == nil else { return }
        let controller = cloudSync.controller
        reconnectLookup = Task { @MainActor in
            defer { reconnectLookup = nil }
            let stored = try? await controller.reconnectServerUrl()
            serverPrompt = NextcloudServerPrompt(initialUrl: stored ?? "") { request in
                controller.reconnect(request: request)
            }
        }
    }

    private func connectKey(_ type: CloudStorageType) -> String {
        switch type {
        case .dropbox: return "settings_dropbox_connect"
        case .googleDrive: return "settings_google_drive_connect"
        case .onedrive: return "settings_onedrive_connect"
        case .nextcloud: return "settings_nextcloud_connect"
        }
    }

    private func disconnectKey(_ type: CloudStorageType) -> String {
        switch type {
        case .dropbox: return "settings_dropbox_disconnect"
        case .googleDrive: return "settings_google_drive_disconnect"
        case .onedrive: return "settings_onedrive_disconnect"
        case .nextcloud: return "settings_nextcloud_disconnect"
        }
    }
}

/// The body of the question whether to leave the connected provider: what leaving does, and, when some
/// articles' texts are only in its cloud storage, how many and what to do. Names the provider being left —
/// a switch's title already names the new one. Matches Compose's own `LeaveConfirmationText` (`CloudSyncTab.kt`).
func leaveConfirmationMessage(_ leaving: LeaveConfirmation) -> String {
    let effect = leaving.to == nil
        ? L("settings_cloud_disconnect_confirm_body")
        : LF("settings_cloud_switch_confirm_body", leaving.from.brandLabel)
    guard let advice = leaving.advice else { return effect }
    let next = switch advice {
    case .downloadFirst: L("settings_cloud_missing_texts_download_first")
    case .notNow: L("settings_cloud_missing_texts_not_now")
    case .someLeft: L("settings_cloud_missing_texts_some_left")
    }
    return [effect, LF("settings_cloud_missing_texts", leaving.missingTexts), next].joined(separator: "\n\n")
}

/// A provider row's spacing: roomier on iOS, where each row is a touch target in a grouped form
/// (Android's own `CloudProviderRow` has the same breathing room), than in the macOS `GroupBox`.
private enum CloudSyncRowMetrics {
    #if os(iOS)
    static let rowSpacing: CGFloat = 12
    static let actionSpacing: CGFloat = 4
    static let verticalPadding: CGFloat = 8
    #else
    static let rowSpacing: CGFloat = 8
    static let actionSpacing: CGFloat = 8
    static let verticalPadding: CGFloat = 6
    #endif
}
