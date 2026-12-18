import KeryxShared
import SwiftUI

/// Shown in place of the normal UI when `KeryxSdk.start` failed: why, what to do, and "Try again"
/// where that can help — the SwiftUI counterpart of Compose's `StartupGate.kt`, with the same texts
/// and the same shared `StartupFailureKind`.
struct StartupErrorView: View {
    let failure: StartupFailureKind
    let onRetry: () -> Void

    var body: some View {
        VStack(spacing: 12) {
            Image(systemName: "exclamationmark.triangle")
                .font(.largeTitle)
                .accessibilityHidden(true)
            Text(L("database_too_new_title"))
                .font(.headline)
                .accessibilityAddTraits(.isHeader)
            Text(L(messageKey))
                .font(.callout)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
            if failure.canRetry {
                Button(L("startup_retry"), action: onRetry)
                    .buttonStyle(.bordered)
            }
        }
        .padding()
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    private var messageKey: String {
        switch failure {
        case .databaseTooNew: "database_too_new_message"
        case .diskFull: "startup_failed_disk_full"
        case .other: "startup_failed_other"
        }
    }
}

/// Shown while the shared code starts. Blank at first, so an ordinary start — a few milliseconds —
/// never flashes an indicator; a migration that takes longer shows one.
struct StartupWaitingView: View {
    @State private var indicatorVisible = false

    var body: some View {
        ZStack {
            if indicatorVisible {
                ProgressView(L("startup_preparing"))
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .task {
            try? await Task.sleep(for: .milliseconds(AppStartupKt.STARTUP_INDICATOR_DELAY_MS))
            indicatorVisible = !Task.isCancelled
        }
    }
}
