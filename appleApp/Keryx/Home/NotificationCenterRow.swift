import KeryxShared
import SwiftUI

/// The notification center's entry point: a row pinned to the bottom of the sidebar (`FeedListView`),
/// always shown so it stays in one place, with the count only while the notification center holds
/// something — as Compose's own `NotificationCenterRow` (`NotificationCenterRow.kt`) — so it takes no
/// toolbar slot for a list that is empty most of the time (see `error-design.md`'s "Notification
/// Center"). An empty center opens to the popover's own empty state. Tapping it opens the
/// list in a popover (a sheet at a compact width). Only `ResetCloudData` is excluded from row-clicking
/// (destructive, own inline confirm); every other row's action runs on tap and closes the popover
/// afterward, matching Compose's own `onNavigated` (`NotificationCenterSheet.kt`).
struct NotificationCenterRow: View {
    let home: HomeObservable
    let notifications: NotificationCenterObservable
    let settingsNavigation: SettingsNavigation
    var focusedPane: FocusState<HomeFocusedPane?>.Binding
    /// Shows the article list after a "show feed" action selected a feed — the sidebar is what an
    /// iPhone has on screen while this row is tapped (`FeedListView.onOpenArticleList`).
    var onShowFeed: () -> Void = {}

    #if os(macOS)
    @Environment(\.openSettings) private var openSettings
    #endif
    /// Holds whether the popover and its alerts are up, so the Add feed sheet waits for them
    /// (`SidebarDialogState.isPresentingOtherThanAddFeed`).
    let dialogs: SidebarDialogState
    @State private var nowMillis = Date().timeIntervalSince1970 * 1000

    // The count capsule's metrics, scaled with the caption text it holds so it grows with Dynamic
    // Type instead of crowding the number at large sizes.
    @ScaledMetric(relativeTo: .caption) private var badgeHorizontalPadding: CGFloat = 6
    @ScaledMetric(relativeTo: .caption) private var badgeVerticalPadding: CGFloat = 1
    @ScaledMetric(relativeTo: .caption) private var badgeMinWidth: CGFloat = 18
    /// The least room between the row's name and its count capsule.
    private static let badgeLeadingGap: CGFloat = 8

    private var unreadCount: Int { notifications.items.count }

    /// The bell's style for the shared `notificationBellTone`: red for an alert, the accent color for
    /// notices alone, and the row's own style when the notification center is empty.
    private var bellStyle: AnyShapeStyle {
        switch NotificationSeverityKt.notificationBellTone(items: notifications.items) {
        case .alert: return AnyShapeStyle(Color.red)
        case .notice: return AnyShapeStyle(Color.accentColor)
        case .quiet: return AnyShapeStyle(.primary)
        }
    }

    /// An alert's level in words (`notification_level_warning`/`_error`), or `nil` for notices alone
    /// and an empty notification center. VoiceOver reads it as the bell's label, ahead of the row's
    /// name and count ("Warning, Notifications, 2"), so the tint is not the only sign of severity —
    /// as Compose's own bell content description does.
    private var alertLevelText: String? {
        switch NotificationSeverityKt.highestNotificationLevel(items: notifications.items) {
        case .error: return L("notification_level_error")
        case .warning: return L("notification_level_warning")
        case .info, nil: return nil
        }
    }

    var body: some View {
        Button {
            dialogs.isShowingNotifications = true
        } label: {
            // Laid out like a sidebar row: the bell, the name, and the count at the trailing edge
            // where the feed rows show their unread counts.
            HStack {
                Label {
                    Text(L("home_notifications"))
                } icon: {
                    // Tinted by the most severe notification, so a warning or an error reads
                    // differently from a new-version notice (Compose's own `bellTint`).
                    Image(systemName: "bell")
                        .foregroundStyle(bellStyle)
                        .accessibilityLabel(alertLevelText ?? "")
                        .accessibilityHidden(alertLevelText == nil)
                }
                Spacer(minLength: Self.badgeLeadingGap)
                // Only above zero. A red capsule rather than the feed rows' plain secondary count, so
                // it does not read as one more unread count (Compose's own `KeryxCountBadge`).
                // Drawn here because no standard component draws it: `.badge(_:)` on a row shows the
                // same plain count as the feed rows (`ui-guidelines`' exception 1, no standard
                // component). It can go once a standard row badge can be shown in red. Built from
                // standard pieces: system font, `@ScaledMetric`, and the system red with white text,
                // as `PillLabel`'s white on the accent color.
                if unreadCount > 0 {
                    Text("\(unreadCount)")
                        .font(.caption.weight(.semibold))
                        .monospacedDigit()
                        .foregroundStyle(.white)
                        .padding(.horizontal, badgeHorizontalPadding)
                        .padding(.vertical, badgeVerticalPadding)
                        .frame(minWidth: badgeMinWidth)
                        .background(Capsule().fill(.red))
                }
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 10)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .help(L("home_notifications"))
        // One element reading its parts in order: the alert level (when there is one), the name, and
        // the count.
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isButton)
        .popover(isPresented: Binding(get: { dialogs.isShowingNotifications }, set: { dialogs.isShowingNotifications = $0 })) {
            popoverContent
        }
        .alert(L("notification_detail_title"), isPresented: Binding(get: { dialogs.notificationInfoMessage != nil }, set: { if !$0 { dialogs.notificationInfoMessage = nil } })) {
            Button(L("common_ok")) {}
        } message: {
            Text(dialogs.notificationInfoMessage ?? "")
        }
        .alert(
            L("settings_cloud_reset_confirm_title"),
            isPresented: Binding(get: { dialogs.confirmingCloudReset != nil }, set: { if !$0 { dialogs.confirmingCloudReset = nil } })
        ) {
            Button(L("settings_cloud_reset_confirm_action"), role: .destructive) {
                if let notification = dialogs.confirmingCloudReset {
                    home.viewModel.resetCloudData()
                    notifications.dismiss(id: notification.id)
                }
            }
            Button(L("common_cancel"), role: .cancel) {}
        } message: {
            Text(L("settings_cloud_reset_confirm_body"))
        }
        // Refreshes every row's relative timestamp ("5 minutes ago" → "6 minutes ago") while the
        // popover is open, matching Compose's own 60-second tick (`NotificationCenterSheet.kt`).
        .task(id: dialogs.isShowingNotifications) {
            guard dialogs.isShowingNotifications else { return }
            while !Task.isCancelled {
                nowMillis = Date().timeIntervalSince1970 * 1000
                try? await Task.sleep(for: .seconds(60))
            }
        }
    }

    @ViewBuilder
    private var popoverContent: some View {
        let isEmpty = notifications.items.isEmpty
        VStack(alignment: .leading, spacing: 0) {
            // Icon-only, like Compose's own clear-all button; disabled (not hidden) when empty so the
            // header doesn't change shape as notifications come and go.
            HStack {
                Spacer()
                Button {
                    notifications.dismissAll()
                } label: {
                    Image(systemName: "xmark.bin")
                }
                .buttonStyle(.plain)
                .disabled(isEmpty)
                .help(L("notification_dismiss_all"))
                .accessibilityLabel(L("notification_dismiss_all"))
            }
            .padding([.horizontal, .top])
            .padding(.bottom, 8)

            if isEmpty {
                Text(L("notification_empty"))
                    .foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 24)
            } else {
                List(notifications.items, id: \.id) { notification in
                    row(notification)
                }
            }
        }
        .frame(minWidth: 320, minHeight: isEmpty ? nil : 200)
        .accessibilityLabel(L("home_notifications"))
    }

    @ViewBuilder
    private func row(_ notification: AppNotification) -> some View {
        // `ResetCloudData` is deliberately not a row-wide tap target — it opens its own inline
        // confirm button instead, matching Compose's own non-clickable row + destructive "Reset"
        // button (`NotificationCenterSheet.kt:205-210,280`).
        if isResetCloudData(notification) {
            resetCloudDataRow(notification)
        } else if let icon = actionIcon(notification) {
            actionableRow(notification, trailingIcon: icon)
        } else {
            // No action: nothing happens on tap, so it is not a `Button` and carries no link styling.
            HStack(alignment: .top) {
                rowContent(notification)
                Spacer()
                dismissButton(notification)
            }
        }
    }

    /// A row that runs its action on tap. The message reads as a link (accent color, underlined
    /// while hovered, pointing-hand cursor) and a trailing icon hints at where it leads, matching
    /// Compose's own clickable row (`NotificationCenterSheet.kt`). The dismiss button is a sibling
    /// of the row `Button`, not nested inside it, so dismissing never also runs the action.
    private func actionableRow(_ notification: AppNotification, trailingIcon: String) -> some View {
        HStack(alignment: .top) {
            HoverReader { isHovering in
                Button {
                    handleAction(notification)
                } label: {
                    HStack(alignment: .top) {
                        rowContent(notification, isLink: true, isHovering: isHovering)
                        Spacer(minLength: 0)
                        Image(systemName: trailingIcon)
                            .foregroundStyle(isHovering ? Color.accentColor : Color.secondary)
                            .accessibilityHidden(true)
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .linkPointer()
            }
            dismissButton(notification)
        }
    }

    private func isResetCloudData(_ notification: AppNotification) -> Bool {
        guard let action = notification.action else { return false }
        if case .resetCloudData = onEnum(of: action) { return true }
        return false
    }

    /// The trailing icon for a row-tappable action, or `nil` when the row is not tappable (no
    /// action, or `ResetCloudData`). The icons stay clear of the level icons (`info.circle.fill`).
    private func actionIcon(_ notification: AppNotification) -> String? {
        guard let action = notification.action else { return nil }
        switch onEnum(of: action) {
        case .openUrl: return "arrow.up.right"
        case .showFeedDetail, .showSettingsTab: return "chevron.right"
        case .showInfoDialog: return "doc.text"
        case .resetCloudData: return nil
        }
    }

    private func resetCloudDataRow(_ notification: AppNotification) -> some View {
        HStack(alignment: .top) {
            rowContent(notification)
            Spacer()
            Button(L("settings_cloud_reset_confirm_action"), role: .destructive) {
                dialogs.confirmingCloudReset = notification
            }
            .buttonStyle(.plain)
            .foregroundStyle(.red)
        }
    }

    private func rowContent(_ notification: AppNotification, isLink: Bool = false, isHovering: Bool = false) -> some View {
        HStack(alignment: .top) {
            Image(systemName: levelIcon(notification.level))
                .foregroundStyle(levelColor(notification.level))
                .accessibilityLabel(levelLabel(notification.level))
            VStack(alignment: .leading, spacing: 2) {
                Text(notificationText(notification.text))
                    .multilineTextAlignment(.leading)
                    .foregroundStyle(isLink ? Color.accentColor : Color.primary)
                    .underline(isLink && isHovering)
                Text(relativeTimeText(notification.timestampMillis))
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            }
        }
    }

    private func dismissButton(_ notification: AppNotification) -> some View {
        Button {
            notifications.dismiss(id: notification.id)
        } label: {
            Image(systemName: "xmark.circle.fill")
        }
        .buttonStyle(.plain)
        .help(L("notification_dismiss"))
        // `.help` is not read on iOS, so without this VoiceOver reads only the symbol's name.
        .accessibilityLabel(L("notification_dismiss"))
    }

    /// Mirrors Compose's own `formatRelativeTime` (`NotificationCenterSheet.kt`), bucketing through
    /// the shared `relativeTimeOf` so both apps choose the same label for the same age, and reusing
    /// Compose's own `<plurals>` resources (`time_minutes_ago`/`time_hours_ago`/`time_days_ago`)
    /// directly — `LF` resolves the right plural form itself (see its own doc).
    private func relativeTimeText(_ timestampMillis: Int64) -> String {
        switch onEnum(of: RelativeTimeKt.relativeTimeOf(diffMillis: Int64(nowMillis) - timestampMillis)) {
        case .now: return L("time_now")
        case .minutes(let m): return LF("time_minutes_ago", Int64(m.count))
        case .hours(let h): return LF("time_hours_ago", Int64(h.count))
        case .days(let d): return LF("time_days_ago", Int64(d.count))
        case .absolute:
            let date = Date(timeIntervalSince1970: Double(timestampMillis) / 1000)
            return date.formatted(date: .abbreviated, time: .shortened)
        }
    }

    private func levelIcon(_ level: AppNotificationLevel) -> String {
        level == .error ? "exclamationmark.circle.fill" : level == .warning ? "exclamationmark.triangle.fill" : "info.circle.fill"
    }

    /// The level as words, so it does not rest on the icon's shape and color alone.
    private func levelLabel(_ level: AppNotificationLevel) -> String {
        L(level == .error ? "notification_level_error" : level == .warning ? "notification_level_warning" : "notification_level_info")
    }

    private func levelColor(_ level: AppNotificationLevel) -> Color {
        level == .error ? .red : level == .warning ? .orange : .blue
    }

    private func handleAction(_ notification: AppNotification) {
        guard let action = notification.action else { return }
        switch onEnum(of: action) {
        case .openUrl(let a):
            openInBrowser(a.url)
            dialogs.isShowingNotifications = false
        case .showFeedDetail(let a):
            // Selects unconditionally, whether or not the feed is currently in `home.feeds` (a sync
            // merge could still be catching up), through the one shared implementation Compose calls
            // too (`HomeViewModel.showFeedDetail`, which follows a merge that moved the feed since the
            // notification was raised), and focuses the article-list pane so the keyboard immediately
            // lands where the selected feed's articles now show.
            Task { @MainActor in await home.showFeedDetail(feedId: a.feedId) }
            focusedPane.wrappedValue = .articleList
            dialogs.isShowingNotifications = false
            onShowFeed()
        case .showSettingsTab(let a):
            // Selected before opening, so a Settings window that isn't open yet still opens on it.
            settingsNavigation.show(tabId: a.tabId)
            #if os(macOS)
            openSettings()
            #else
            settingsNavigation.isSheetPresented = true
            #endif
            dialogs.isShowingNotifications = false
        case .showInfoDialog(let a):
            dialogs.notificationInfoMessage = infoDialogText(a.detail)
            dialogs.isShowingNotifications = false
        case .resetCloudData:
            dialogs.confirmingCloudReset = notification
        }
    }
}

/// Owns a hover flag and hands it to `content`, so a row can restyle itself while hovered without
/// the whole row being extracted into its own view.
private struct HoverReader<Content: View>: View {
    private let content: (Bool) -> Content
    @State private var isHovering = false

    init(@ViewBuilder content: @escaping (Bool) -> Content) {
        self.content = content
    }

    var body: some View {
        content(isHovering)
            .onHover { isHovering = $0 }
    }
}
