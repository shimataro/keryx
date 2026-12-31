import Foundation
import os

/// The hand-off between the share extension (`KeryxShare`) and the app: what was shared to Keryx
/// waits here, in the App Group container both can reach, until the app next comes to the front and
/// opens it in the Add feed dialog. The extension never parses what it received — the app hands the
/// text to `KeryxSdk.requestAddFeedFromSharedText`, which picks the URL out (`:shared`'s
/// `extractSharedFeedUrl`), so both platforms' share routes interpret it the same way.
///
/// One file per share in `Inbox/`, written whole (to a hidden temporary name, then renamed), so the
/// app never reads half of one. The app claims each file by renaming it into `Claimed/`: only the
/// rename that succeeds owns the file, so a share written while the app is reading is either claimed
/// now or left for the next time — never lost, never taken twice. Of what has been claimed, the
/// latest share is the one shown (the Add feed dialog shows one URL; a newer share replaces an older
/// one, as on Android). A claimed file stays until the app has delivered its share
/// (`markDelivered`), so a share claimed by a launch that ended before Home could show it is shown
/// by the next one. A delivered file whose deletion fails is remembered in `UserDefaults` and never
/// delivered again; its deletion is retried instead.
///
/// "Latest" is the share time the extension recorded, by the device's clock: with the clock set back
/// between two shares, the older one can be shown (see `docs/known-issues.md`).
///
/// Foundation only: the share extension compiles this file too and links nothing else of the app's.
struct SharedLinkInbox {
    /// The App Group both the app and the share extension are entitled to.
    static let appGroupIdentifier = "group.works.merc.keryx"

    /// One share, as the extension wrote it.
    struct Entry: Codable, Equatable {
        /// What was shared: a URL's absolute string, or plain text holding one.
        let text: String
        let sharedAt: Date
    }

    /// The latest share waiting, and every claimed file it stands for (itself and older ones it
    /// replaces), to pass to `markDelivered` once it has been handed over.
    struct Claim: Equatable {
        let text: String
        let fileNames: Set<String>
    }

    let inboxDirectory: URL
    let claimedDirectory: URL
    let defaults: UserDefaults
    var now: () -> Date = Date.init
    /// Test hook: runs just before a file is claimed, to force a share arriving at that moment.
    var beforeClaim: ((String) -> Void)?
    /// Test hook: deletes a claimed file (`FileManager.removeItem` unless replaced).
    var removeItem: (URL) throws -> Void = { try FileManager.default.removeItem(at: $0) }

    static let processedKey = "sharedLinkInbox.delivered"
    private static let fileExtension = "json"
    private static let temporaryPrefix = "."
    /// How long a temporary file is left alone before it is taken for one an extension never finished.
    private static let abandonedTemporaryAge: TimeInterval = 24 * 60 * 60
    private static let logger = Logger(subsystem: "works.merc.keryx", category: "SharedLinkInbox")

    init(container: URL, defaults: UserDefaults) {
        inboxDirectory = container.appendingPathComponent("SharedLinks/Inbox", isDirectory: true)
        claimedDirectory = container.appendingPathComponent("SharedLinks/Claimed", isDirectory: true)
        self.defaults = defaults
    }

    /// The inbox in the App Group container, or `nil` where the process is not entitled to the group.
    static func appGroup(defaults: UserDefaults = .standard) -> SharedLinkInbox? {
        guard let container = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: appGroupIdentifier) else {
            logger.error("App Group container \(appGroupIdentifier, privacy: .public) is unavailable")
            return nil
        }
        return SharedLinkInbox(container: container, defaults: defaults)
    }

    // MARK: Share extension

    /// Leaves `text` for the app (the share extension's one job). Written to a hidden temporary name
    /// and renamed into place, so the app only ever sees a whole file.
    func write(text: String) throws {
        try FileManager.default.createDirectory(at: inboxDirectory, withIntermediateDirectories: true)
        let name = UUID().uuidString
        let data = try JSONEncoder().encode(Entry(text: text, sharedAt: now()))
        let temporary = inboxDirectory.appendingPathComponent(Self.temporaryPrefix + name)
        try data.write(to: temporary)
        do {
            try FileManager.default.moveItem(
                at: temporary, to: inboxDirectory.appendingPathComponent(name).appendingPathExtension(Self.fileExtension)
            )
        } catch {
            try? FileManager.default.removeItem(at: temporary)
            throw error
        }
    }

    // MARK: App

    /// Claims every share waiting and returns the latest one not delivered yet, or `nil` when there is
    /// none. Calling it again before `markDelivered` returns the same share (or a newer one, standing
    /// for the older too), so a caller may keep only the latest claim it has.
    func claimLatest() -> Claim? {
        claimWaitingFiles()
        removeAbandonedTemporaries()
        let delivered = Set(defaults.stringArray(forKey: Self.processedKey) ?? [])
        var latest: (name: String, entry: Entry)?
        var names: Set<String> = []
        for name in claimedFileNames() {
            let url = claimedDirectory.appendingPathComponent(name)
            if delivered.contains(name) {
                retryRemoval(of: name)
                continue
            }
            guard let data = try? Data(contentsOf: url),
                  let entry = try? JSONDecoder().decode(Entry.self, from: data) else {
                Self.logger.error("Dropping an unreadable shared link file")
                discard(name)
                continue
            }
            names.insert(name)
            if let current = latest, (current.entry.sharedAt, current.name) >= (entry.sharedAt, name) { continue }
            latest = (name, entry)
        }
        guard let latest else { return nil }
        return Claim(text: latest.entry.text, fileNames: names)
    }

    /// Records the claimed files as delivered, then deletes them: a file whose deletion fails stays
    /// recorded, so it is never delivered again and its deletion is retried by the next claim.
    func markDelivered(_ claim: Claim) {
        var delivered = Set(defaults.stringArray(forKey: Self.processedKey) ?? [])
        delivered.formUnion(claim.fileNames)
        defaults.set(Array(delivered).sorted(), forKey: Self.processedKey)
        for name in claim.fileNames { retryRemoval(of: name) }
    }

    /// Moves every finished file from `Inbox/` into `Claimed/`. A rename that fails (the file is gone,
    /// or the move was refused) leaves the file where it is for the next claim.
    private func claimWaitingFiles() {
        let fileManager = FileManager.default
        try? fileManager.createDirectory(at: claimedDirectory, withIntermediateDirectories: true)
        let waiting = (try? fileManager.contentsOfDirectory(atPath: inboxDirectory.path)) ?? []
        for name in waiting.sorted() where Self.isShareFile(name) {
            beforeClaim?(name)
            do {
                try fileManager.moveItem(
                    at: inboxDirectory.appendingPathComponent(name), to: claimedDirectory.appendingPathComponent(name)
                )
            } catch {
                Self.logger.error("Could not claim a shared link file: \(error.localizedDescription, privacy: .public)")
            }
        }
    }

    private func claimedFileNames() -> [String] {
        let names = (try? FileManager.default.contentsOfDirectory(atPath: claimedDirectory.path)) ?? []
        return names.filter(Self.isShareFile).sorted()
    }

    /// Deletes a delivered file, forgetting it once it is gone.
    private func retryRemoval(of name: String) {
        do {
            try removeItem(claimedDirectory.appendingPathComponent(name))
        } catch CocoaError.fileNoSuchFile {
            // Already gone: nothing left to retry.
        } catch {
            Self.logger.error("Could not delete a delivered shared link file: \(error.localizedDescription, privacy: .public)")
            return
        }
        var delivered = Set(defaults.stringArray(forKey: Self.processedKey) ?? [])
        if delivered.remove(name) != nil { defaults.set(Array(delivered).sorted(), forKey: Self.processedKey) }
    }

    /// Gets rid of a file that cannot be delivered: recorded first, so that should its deletion fail it
    /// is skipped rather than read again on every claim.
    private func discard(_ name: String) {
        var delivered = Set(defaults.stringArray(forKey: Self.processedKey) ?? [])
        delivered.insert(name)
        defaults.set(Array(delivered).sorted(), forKey: Self.processedKey)
        retryRemoval(of: name)
    }

    /// Deletes temporary files an extension never renamed into place (it was killed mid-write). Only
    /// old ones: a recent one may still be in the middle of being written.
    private func removeAbandonedTemporaries() {
        let fileManager = FileManager.default
        let names = (try? fileManager.contentsOfDirectory(atPath: inboxDirectory.path)) ?? []
        for name in names where name.hasPrefix(Self.temporaryPrefix) {
            let url = inboxDirectory.appendingPathComponent(name)
            guard let modified = (try? fileManager.attributesOfItem(atPath: url.path))?[.modificationDate] as? Date,
                  now().timeIntervalSince(modified) > Self.abandonedTemporaryAge else { continue }
            try? fileManager.removeItem(at: url)
        }
    }

    private static func isShareFile(_ name: String) -> Bool {
        !name.hasPrefix(temporaryPrefix) && (name as NSString).pathExtension == fileExtension
    }
}
