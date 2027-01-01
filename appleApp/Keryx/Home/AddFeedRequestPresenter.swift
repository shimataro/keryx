import KeryxShared
import SwiftUI

/// Hosts the Add feed sheet for the whole of Home, and opens it for a link handed in from outside the
/// app — shared to Keryx through the share extension, or a `feed:` link the app was opened with — once
/// `KeryxSdk.addFeedRequests` holds one (mirrored by `AppModel.pendingAddFeedRequestId`).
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
    /// The id of the link waiting, if any: new for every request, so each one is seen, also one that
    /// replaced another before the `nil` between them was.
    let pendingRequestId: Int64?
    /// Takes the waiting link (`AddFeedRequests.release()`).
    let release: () -> String?

    private var canPresent: Bool {
        #if os(iOS)
        if settingsNavigation.isSheetPresented { return false }
        #endif
        return !dialogs.isPresentingOtherThanAddFeed
    }

    func body(content: Content) -> some View {
        let isAddingFeed = Binding(get: { dialogs.isAddingFeed }, set: { dialogs.isAddingFeed = $0 })
        return content
            .sheet(isPresented: isAddingFeed) {
                // Captured per presentation: an older sheet's submit that succeeds late closes nothing.
                let token = dialogs.addFeedOpenToken
                AddFeedSheet(
                    makeController: home.makeAddFeedController,
                    isSubscribed: { [home] url in
                        AddFeedPreviewResolverKt.addFeedAlreadySubscribed(url: url, subscribedUrls: home.subscribedFeedUrls)
                    },
                    initialUrl: dialogs.addFeedInitialUrl,
                    isPresented: isAddingFeed,
                    onSubscribed: { dialogs.closeAddFeed(openedAs: token) }
                )
                .id(token)
            }
            .onChange(of: PresentationKey(pendingRequestId: pendingRequestId, canPresent: canPresent), initial: true) { _, key in
                guard key.pendingRequestId != nil, key.canPresent, let url = release() else { return }
                dialogs.openAddFeed(initialUrl: url)
            }
    }

    private struct PresentationKey: Equatable {
        let pendingRequestId: Int64?
        let canPresent: Bool
    }
}
