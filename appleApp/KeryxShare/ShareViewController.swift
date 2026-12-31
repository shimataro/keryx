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

/// The "Keryx" entry in the system share sheet (iOS, iPadOS) and the Share menu (macOS). It only
/// leaves what was shared in the inbox the app reads (`SharedLinkInbox`) and says so: the app opens
/// it in the Add feed sheet the next time it comes to the front, where the user confirms. Nothing is
/// parsed, fetched or subscribed here — the app's `:shared` code picks the URL out, as it does for
/// Android's share route — and the extension links nothing of the app's but the inbox, keeping it
/// well inside an extension's memory limit.
@objc(ShareViewController)
final class ShareViewController: ShareBaseViewController {
    private let model = ShareModel()

    #if os(iOS)
    override func viewDidLoad() {
        super.viewDidLoad()
        let host = UIHostingController(rootView: ShareView(model: model, onDone: { [weak self] in self?.finish() }))
        addChild(host)
        host.view.frame = view.bounds
        host.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(host.view)
        host.didMove(toParent: self)
        send()
    }
    #else
    override func loadView() {
        view = NSHostingView(rootView: ShareView(model: model, onDone: { [weak self] in self?.finish() }))
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        send()
    }
    #endif

    private func send() {
        let providers = (extensionContext?.inputItems as? [NSExtensionItem] ?? [])
            .flatMap { $0.attachments ?? [] }
        Task { @MainActor in
            let text = await SharedItem.text(from: providers)
            model.outcome = Self.store(text)
        }
    }

    /// Leaves `text` in the inbox; `.noLink` when it holds no http(s) URL the app could open, `.failed`
    /// when there was nothing to leave or it could not be written.
    private static func store(_ text: String?) -> ShareModel.Outcome {
        guard let text, !text.isEmpty else { return .failed }
        guard SharedItem.mayHoldLink(text) else { return .noLink }
        guard let inbox = SharedLinkInbox.appGroup() else { return .failed }
        do {
            try inbox.write(text: text)
            return .sent
        } catch {
            logger.error("Could not leave the share in the inbox: \(error.localizedDescription, privacy: .public)")
            return .failed
        }
    }

    private static let logger = Logger(subsystem: "works.merc.keryx", category: "ShareExtension")

    private func finish() {
        extensionContext?.completeRequest(returningItems: nil, completionHandler: nil)
    }
}

/// What the share sheet handed over, as text: a URL's absolute string, or else the shared text (which
/// the app searches for a URL).
enum SharedItem {
    /// Whether `text` can hold a link the app opens: the app takes the first `http://` or `https://`
    /// URL in it (`:shared`'s `extractSharedFeedUrl`, the same first test), so text with neither is
    /// not sent at all. The app still drops a share in which it then finds no URL after all.
    static func mayHoldLink(_ text: String) -> Bool {
        text.range(of: "https://", options: .caseInsensitive) != nil
            || text.range(of: "http://", options: .caseInsensitive) != nil
    }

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
    enum Outcome { case sent, noLink, failed }
    /// `nil` while the shared item is still being read and stored.
    var outcome: Outcome?
}

struct ShareView: View {
    let model: ShareModel
    let onDone: () -> Void

    private static func message(for outcome: ShareModel.Outcome) -> String {
        switch outcome {
        case .sent: L("apple_share_sent")
        case .noLink: L("apple_share_no_link")
        case .failed: L("apple_share_failed")
        }
    }

    var body: some View {
        VStack(spacing: 16) {
            if let outcome = model.outcome {
                Label(Self.message(for: outcome), systemImage: outcome == .sent ? "checkmark.circle" : "exclamationmark.triangle")
            } else {
                ProgressView()
            }
            Button(L("apple_settings_done"), action: onDone)
                .keyboardShortcut(.defaultAction)
                .disabled(model.outcome == nil)
        }
        .multilineTextAlignment(.center)
        // The result appears on its own, away from where VoiceOver is: read it out, as Mail and
        // Notes' share sheets say what happened.
        .onChange(of: model.outcome) { _, outcome in
            guard let outcome else { return }
            AccessibilityNotification.Announcement(Self.message(for: outcome)).post()
        }
        .padding(24)
        #if os(macOS)
        .frame(width: 320)
        #endif
    }
}
