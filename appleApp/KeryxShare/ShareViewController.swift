import KeryxShared
import os
import SwiftUI
import UniformTypeIdentifiers
#if os(iOS)
import UIKit
typealias ShareBaseViewController = UIViewController
#else
import AppKit
typealias ShareBaseViewController = NSViewController
#endif

/// The "Keryx" entry in the system share sheet (iOS, iPadOS) and the Share menu (macOS). It shows the
/// Add feed sheet for the shared link and previews it at once, as the app would (`ShareExtensionSdk`,
/// the same `:shared` preview). The feeds the user confirms are left in the App Group inbox
/// (`SharedLinkInbox`) for the app to subscribe to — the extension has no database — and a running app
/// is told at once. A link the preview cannot make out can instead be handed to the app as it is, to
/// check in its own Add feed sheet.
@objc(ShareViewController)
final class ShareViewController: ShareBaseViewController {
    private let model = ShareModel()

    #if os(iOS)
    override func viewDidLoad() {
        super.viewDidLoad()
        let host = UIHostingController(rootView: rootView)
        addChild(host)
        host.view.frame = view.bounds
        host.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(host.view)
        host.didMove(toParent: self)
        read()
    }
    #else
    override func loadView() {
        view = NSHostingView(rootView: rootView)
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        read()
    }
    #endif

    private var rootView: ShareView {
        ShareView(
            model: model,
            onDone: { [weak self] in self?.finish() },
            onCancel: { [weak self] in self?.cancel() }
        )
    }

    private func read() {
        let providers = (extensionContext?.inputItems as? [NSExtensionItem] ?? [])
            .flatMap { $0.attachments ?? [] }
        Task { @MainActor in
            model.begin(with: await SharedItem.text(from: providers))
        }
    }

    private func finish() {
        model.close()
        extensionContext?.completeRequest(returningItems: nil, completionHandler: nil)
    }

    private func cancel() {
        model.close()
        extensionContext?.cancelRequest(withError: NSError(domain: NSCocoaErrorDomain, code: NSUserCancelledError))
    }
}

/// What the share sheet handed over, as text: a URL's absolute string, or else the shared text, in which
/// the first http(s) URL is the link (`:shared`'s `extractSharedFeedUrl`, as in the app and on Android).
enum SharedItem {
    @MainActor
    static func text(from providers: [NSItemProvider]) async -> String? {
        if let provider = providers.first(where: { $0.hasItemConformingToTypeIdentifier(UTType.url.identifier) }),
           let url = await load(provider, UTType.url.identifier) {
            return url
        }
        if let provider = providers.first(where: { $0.hasItemConformingToTypeIdentifier(UTType.plainText.identifier) }),
           let text = await load(provider, UTType.plainText.identifier) {
            return text
        }
        return nil
    }

    @MainActor
    private static func load(_ provider: NSItemProvider, _ type: String) async -> String? {
        await withCheckedContinuation { continuation in
            provider.loadItem(forTypeIdentifier: type, options: nil) { item, _ in
                let text: String? = switch item {
                case let url as URL: url.absoluteString
                case let string as String: string
                case let data as Data: String(data: data, encoding: .utf8)
                default: nil
                }
                continuation.resume(returning: text)
            }
        }
    }
}

@MainActor
@Observable
final class ShareModel {
    /// How the share ended, once it has.
    enum Outcome {
        /// The confirmed feeds are in the inbox.
        case confirmed
        /// The link was handed to the app as it is ("Send to Keryx").
        case sentToApp
        case noLink
        case failed
    }

    enum Stage {
        /// Reading what was shared.
        case reading
        /// The Add feed sheet, for `url`, picked out of what was shared.
        case addFeed(url: String)
        case done(Outcome)
    }

    private(set) var stage: Stage = .reading
    /// Made on first use: a share with no link never starts an HTTP client.
    @ObservationIgnored private lazy var sdk = ShareExtensionSdk()
    @ObservationIgnored private var sdkMade = false
    @ObservationIgnored private let confirmedFeeds = ConfirmedFeeds()

    private static let logger = Logger(subsystem: "works.merc.keryx", category: "ShareExtension")

    func begin(with text: String?) {
        guard let text, !text.isEmpty else {
            stage = .done(.failed)
            return
        }
        guard let url = SharedFeedUrlKt.extractSharedFeedUrl(text: text) else {
            stage = .done(.noLink)
            return
        }
        stage = .addFeed(url: url)
    }

    func makeController(initialUrl: String) -> AddFeedController {
        sdkMade = true
        return Self.newController(sdk, initialUrl: initialUrl, handingOverTo: confirmedFeeds)
    }

    /// Kotlin calls the hand-over from its coroutine's thread, so it must be formed outside the main
    /// actor: a closure formed in a main-actor method inherits the main actor, and Swift traps when it
    /// is then called from another thread.
    nonisolated private static func newController(
        _ sdk: ShareExtensionSdk, initialUrl: String, handingOverTo feeds: ConfirmedFeeds
    ) -> AddFeedController {
        sdk.doNewAddFeedController(initialUrl: initialUrl) { feeds.set(address: $0, urls: $1) }
    }

    /// The Add feed sheet closed on a confirm: leaves the confirmed feeds for the app, with the address
    /// they were previewed from, which the app opens in its Add feed sheet should subscribing fail.
    func storeConfirmed() {
        let (address, urls) = confirmedFeeds.get()
        guard !urls.isEmpty else {
            stage = .done(.failed)
            return
        }
        stage = .done(store(address, subscribe: urls) ? .confirmed : .failed)
    }

    /// "Send to Keryx": hands `url` to the app as a link, for its own Add feed sheet.
    func sendToApp(_ url: String) {
        stage = .done(store(url, subscribe: nil) ? .sentToApp : .failed)
    }

    func close() {
        if sdkMade { sdk.close() }
    }

    private func store(_ text: String, subscribe: [String]?) -> Bool {
        guard let inbox = SharedLinkInbox.appGroup() else { return false }
        do {
            try inbox.write(text: text, subscribe: subscribe)
        } catch {
            Self.logger.error("Could not leave the share in the inbox: \(error.localizedDescription, privacy: .public)")
            return false
        }
        SharedLinkInbox.postChanged()
        return true
    }
}

/// The feeds `ShareExtensionSdk` hands over on a confirm, and the address they were previewed from. Kotlin calls the hand-over from the
/// controller's coroutine, whichever thread that resumed on, before `submit()` returns to the sheet,
/// so it is kept under a lock rather than hopped onto the main actor, where it might land after the
/// sheet has already asked for it.
private final class ConfirmedFeeds: @unchecked Sendable {
    private let lock = NSLock()
    private var address = ""
    private var urls: [String] = []

    func set(address: String, urls: [String]) {
        lock.withLock {
            self.address = address
            self.urls = urls
        }
    }

    func get() -> (address: String, urls: [String]) { lock.withLock { (address, urls) } }
}

struct ShareView: View {
    let model: ShareModel
    let onDone: () -> Void
    let onCancel: () -> Void

    private static func message(for outcome: ShareModel.Outcome) -> String {
        switch outcome {
        #if os(iOS)
        case .confirmed: L("apple_share_confirmed_ios")
        #else
        case .confirmed: L("apple_share_confirmed_mac")
        #endif
        case .sentToApp: L("apple_share_sent")
        case .noLink: L("apple_share_no_link")
        case .failed: L("apple_share_failed")
        }
    }

    var body: some View {
        switch model.stage {
        case .reading:
            ProgressView()
                .padding(24)
        case .addFeed(let url):
            AddFeedSheet(
                makeController: { model.makeController(initialUrl: $0) },
                // No database here to tell.
                isSubscribed: { _ in false },
                initialUrl: url,
                isPresented: Binding(get: { true }, set: { if !$0 { onCancel() } }),
                onSubscribed: { model.storeConfirmed() },
                previewOnAppear: true,
                fallback: AddFeedSheet.Fallback(label: L("apple_share_send_to_keryx")) { model.sendToApp($0) }
            )
        case .done(let outcome):
            result(outcome)
        }
    }

    private func result(_ outcome: ShareModel.Outcome) -> some View {
        VStack(spacing: 16) {
            Label(
                Self.message(for: outcome),
                systemImage: outcome == .confirmed || outcome == .sentToApp ? "checkmark.circle" : "exclamationmark.triangle"
            )
            Button(L("apple_settings_done"), action: onDone)
                .keyboardShortcut(.defaultAction)
        }
        .multilineTextAlignment(.center)
        // The result appears on its own, away from where VoiceOver is: read it out, as Mail and
        // Notes' share sheets say what happened.
        .onAppear {
            AccessibilityNotification.Announcement(Self.message(for: outcome)).post()
        }
        .padding(24)
        #if os(macOS)
        .frame(width: 320)
        #endif
    }
}
