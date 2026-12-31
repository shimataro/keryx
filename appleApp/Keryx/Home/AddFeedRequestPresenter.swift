import SwiftUI

/// Hosts the Add feed sheet for the whole of Home, and opens it for a link handed in from outside the
/// app — shared to Keryx through the share extension, or a `feed:` link the app was opened with — once
/// `KeryxSdk.addFeedRequests` holds one (mirrored by `AppModel.pendingAddFeedUrl`).
///
/// The sheet lives here rather than in the sidebar: at a compact width the sidebar is not on screen
/// while the article list or reader is, and a sheet attached to it could not be presented then. Every
/// route opens it through `SidebarDialogState.openAddFeed`.
///
/// Applied to Home only, so a link handed in during Setup waits until Setup is done (Compose's
/// `HomeScreen` does the same). It also waits while another sheet or alert is up — the iOS Settings
/// sheet, or a sidebar dialog — since a second sheet could not be presented over it and the released
/// link would be lost; it is released once that closes.
struct AddFeedRequestPresenter: ViewModifier {
    let home: HomeObservable
    let dialogs: SidebarDialogState
    let settingsNavigation: SettingsNavigation
    /// The link waiting, if any.
    let pendingUrl: String?
    /// Takes the waiting link (`AddFeedRequests.release(homeShowing: true)`).
    let release: () -> String?

    private var canPresent: Bool {
        #if os(iOS)
        if settingsNavigation.isSheetPresented { return false }
        #endif
        return !dialogs.isPresentingOtherThanAddFeed
    }

    func body(content: Content) -> some View {
        content
            .sheet(isPresented: Binding(get: { dialogs.isAddingFeed }, set: { dialogs.isAddingFeed = $0 })) {
                AddFeedSheet(
                    home: home,
                    initialUrl: dialogs.addFeedInitialUrl,
                    isPresented: Binding(get: { dialogs.isAddingFeed }, set: { dialogs.isAddingFeed = $0 })
                )
                .id(dialogs.addFeedOpenToken)
            }
            .onChange(of: PresentationKey(hasPending: pendingUrl != nil, canPresent: canPresent), initial: true) { _, key in
                guard key.hasPending, key.canPresent, let url = release() else { return }
                dialogs.openAddFeed(initialUrl: url)
            }
    }

    private struct PresentationKey: Equatable {
        let hasPending: Bool
        let canPresent: Bool
    }
}
