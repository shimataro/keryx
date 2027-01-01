import Foundation

/// Calls `onChange` on the main actor whenever the share extension has left a share in the inbox
/// (`SharedLinkInbox.postChanged`). Darwin notifications reach a process only while it runs: on iOS a
/// suspended app gets none, and picks up what was left when it next comes to the front.
final class SharedLinkInboxObserver: Sendable {
    private let onChange: @MainActor @Sendable () -> Void

    init(onChange: @escaping @MainActor @Sendable () -> Void) {
        self.onChange = onChange
        CFNotificationCenterAddObserver(
            CFNotificationCenterGetDarwinNotifyCenter(),
            Unmanaged.passUnretained(self).toOpaque(),
            { _, observer, _, _, _ in
                guard let observer else { return }
                let receiver = Unmanaged<SharedLinkInboxObserver>.fromOpaque(observer).takeUnretainedValue()
                Task { @MainActor in receiver.onChange() }
            },
            SharedLinkInbox.changedNotificationName as CFString,
            nil,
            .deliverImmediately
        )
    }

    deinit {
        CFNotificationCenterRemoveObserver(
            CFNotificationCenterGetDarwinNotifyCenter(),
            Unmanaged.passUnretained(self).toOpaque(),
            CFNotificationName(SharedLinkInbox.changedNotificationName as CFString),
            nil
        )
    }
}
