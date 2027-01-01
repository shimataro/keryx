import Foundation
import os

/// The hand-off between the share extension (`KeryxShare`) and the app, in the App Group container
/// both can reach. It holds two kinds of share:
/// - A **link**: what was shared, as it was, waiting until the app next comes to the front and opens it
///   in the Add feed dialog. The app hands the text to `KeryxSdk.requestAddFeedFromSharedText`, which
///   picks the URL out (`:shared`'s `extractSharedFeedUrl`), so both platforms' share routes interpret
///   it the same way. The extension writes one when the user asks to check the link in Keryx.
/// - A **confirmed subscription** (`Entry.subscribe`): the feeds the user previewed and confirmed in
///   the extension, which the app subscribes to at its next chance (`SharedSubscriptionApplier`). Every
///   one is applied, in sequence order; none replaces another, and `claimLatest` leaves them alone.
///
/// One file per share in `Inbox/`, written whole (to a hidden temporary name, then renamed), so the
/// app never reads half of one. The app claims each file by renaming it into `Claimed/`: only the
/// rename that succeeds owns the file, so a share written while the app is reading is either claimed
/// now or left for the next time — never lost, never taken twice. Of what has been claimed, the
/// latest share is the one shown (the Add feed dialog shows one URL; a newer share replaces an older
/// one, as on Android). A claimed file stays until the app has delivered its share
/// (`markDelivered`), so a share claimed by a launch that ended before Home could show it is shown
/// by the next one. A delivered file whose deletion fails is remembered in `UserDefaults` and never
/// delivered again; its deletion is retried instead. A claimed file that cannot be read (an I/O error)
/// is left in `Claimed/` for the next claim to try again; only one that was read and is not a share
/// (it does not decode) is got rid of.
///
/// "Latest" is by a sequence number every share takes under a file lock (`write`), not by the
/// clock, so a clock set back between two shares still leaves the later one shown.
///
/// The highest sequence ever delivered is kept as a mark (`deliveredSequenceFile`, with the app's own
/// copy in `UserDefaults`). A share at or below it is older than one already delivered — one whose read
/// failed before, say, turning up once it reads — so it is got rid of rather than shown after the newer
/// one. Every delivered sequence stays covered by the container's mark or by a file still in
/// `Claimed/` (delivered files are deleted only once the container's mark covers them), so a new share,
/// whose number follows both, is never mistaken for an older one.
///
/// A confirmed subscription is never compared with the delivered mark, nor with another share's number
/// (its number only orders it among the others), so it is deleted as soon as it is applied. Its
/// number may then be taken again, should `sequenceFile` be lost, which harms nothing.
///
/// Foundation only: the share extension compiles this file too.
struct SharedLinkInbox {
    /// The App Group both the app and the share extension are entitled to.
    static let appGroupIdentifier = "group.works.merc.keryx"

    /// One share, as the extension wrote it.
    struct Entry: Codable, Equatable {
        /// What was shared: a URL's absolute string, or plain text holding one.
        let text: String
        /// Orders shares: each takes one more than the last, under `sequenceLock`.
        let sequence: UInt64
        /// When it was shared, for the log only; the clock can be set back, so it orders nothing.
        let sharedAt: Date
        /// The feeds confirmed in the extension, or `nil` for a link. Absent from the files written
        /// before confirmed subscriptions existed, which read as links.
        var subscribe: [String]? = nil
    }

    /// A confirmed subscription waiting to be applied.
    struct SubscriptionClaim: Equatable {
        let fileName: String
        /// What was shared, to open in the Add feed dialog should subscribing fail.
        let text: String
        let urls: [String]
        let sequence: UInt64
    }

    /// The latest share waiting, and every claimed file it stands for (itself and older ones it
    /// replaces), to pass to `markDelivered` once it has been handed over.
    struct Claim: Equatable {
        let text: String
        let fileNames: Set<String>
        /// The sequence of the share shown (the highest among `fileNames`).
        let sequence: UInt64
    }

    let inboxDirectory: URL
    let claimedDirectory: URL
    /// The last sequence number taken, written whole (atomically) under `sequenceLock`.
    let sequenceFile: URL
    /// The file whose `flock` serializes taking a sequence number across extension processes.
    let sequenceLock: URL
    /// The highest sequence delivered so far, written whole (atomically) under `sequenceLock`. In the
    /// container rather than only in the app's `UserDefaults`, because the extension's
    /// `lastSequence()` must follow it when `sequenceFile` is lost.
    let deliveredSequenceFile: URL
    let defaults: UserDefaults
    var now: () -> Date = Date.init
    /// Test hook: runs in `write` once the sequence number is taken, just before the file is renamed
    /// into `Inbox/`.
    var beforePublish: (() -> Void)?
    /// Test hook: runs just before a file is claimed, to force a share arriving at that moment.
    var beforeClaim: ((String) -> Void)?
    /// Test hook: deletes a claimed file (`FileManager.removeItem` unless replaced).
    var removeItem: (URL) throws -> Void = { try FileManager.default.removeItem(at: $0) }
    /// Test hook: reads a claimed file (`Data(contentsOf:)` unless replaced).
    var readItem: (URL) throws -> Data = { try Data(contentsOf: $0) }

    static let processedKey = "sharedLinkInbox.delivered"
    /// The app's copy of the delivered mark: raised even when writing `deliveredSequenceFile` fails,
    /// which the next claim then retries.
    static let deliveredSequenceKey = "sharedLinkInbox.deliveredSequence"
    private static let fileExtension = "json"
    private static let temporaryPrefix = "."
    /// How long a temporary file is left alone before it is taken for one an extension never finished.
    private static let abandonedTemporaryAge: TimeInterval = 24 * 60 * 60
    private static let logger = Logger(subsystem: "works.merc.keryx", category: "SharedLinkInbox")

    init(container: URL, defaults: UserDefaults) {
        inboxDirectory = container.appendingPathComponent("SharedLinks/Inbox", isDirectory: true)
        claimedDirectory = container.appendingPathComponent("SharedLinks/Claimed", isDirectory: true)
        sequenceFile = container.appendingPathComponent("SharedLinks/sequence")
        sequenceLock = container.appendingPathComponent("SharedLinks/sequence.lock")
        deliveredSequenceFile = container.appendingPathComponent("SharedLinks/delivered-sequence")
        self.defaults = defaults
    }

    /// The Darwin notification the extension posts once it has left a share, so a running app (macOS,
    /// where the app runs on while another has the front) applies it at once. Named after the App Group,
    /// as a sandboxed process may only post and observe such names.
    static let changedNotificationName = "\(appGroupIdentifier).sharedLinks"

    /// Tells a running app that a share was left (`changedNotificationName`).
    static func postChanged() {
        CFNotificationCenterPostNotification(
            CFNotificationCenterGetDarwinNotifyCenter(),
            CFNotificationName(changedNotificationName as CFString),
            nil, nil, true
        )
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

    /// Leaves `text` for the app: a link, or with `subscribe`, a confirmed subscription to those feeds.
    /// Written to a hidden temporary name and renamed into place, so the app only ever sees a whole
    /// file. The app also writes a link here, in place of a confirmed subscription that failed.
    ///
    /// Taking the sequence number and renaming the file into `Inbox/` both happen under the one
    /// exclusive `flock` (`withSequenceLock`). Released in between, a share taking its number later
    /// could be renamed — and claimed and delivered — before this one, which would then turn up as the
    /// latest with the older number. Held throughout, a share visible to the app always has a smaller
    /// number than any share taken after it.
    func write(text: String, subscribe: [String]? = nil) throws {
        try FileManager.default.createDirectory(at: inboxDirectory, withIntermediateDirectories: true)
        let name = UUID().uuidString
        let temporary = inboxDirectory.appendingPathComponent(Self.temporaryPrefix + name)
        try withSequenceLock {
            let sequence = lastSequence() + 1
            try Data(String(sequence).utf8).write(to: sequenceFile, options: .atomic)
            let data = try JSONEncoder().encode(Entry(text: text, sequence: sequence, sharedAt: now(), subscribe: subscribe))
            try data.write(to: temporary)
            beforePublish?()
            do {
                try FileManager.default.moveItem(
                    at: temporary, to: inboxDirectory.appendingPathComponent(name).appendingPathExtension(Self.fileExtension)
                )
            } catch {
                try? FileManager.default.removeItem(at: temporary)
                throw error
            }
        }
    }

    /// Runs `body` holding an exclusive `flock` on `sequenceLock`. Each share runs in an extension
    /// process of its own, so this is what serializes them; the system releases the lock should the
    /// process die holding it.
    private func withSequenceLock(_ body: () throws -> Void) throws {
        let descriptor = open(sequenceLock.path, O_RDWR | O_CREAT | O_CLOEXEC, 0o600)
        guard descriptor >= 0 else { throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) }
        defer { close(descriptor) }
        while flock(descriptor, LOCK_EX) != 0 {
            guard errno == EINTR else { throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) }
        }
        defer { flock(descriptor, LOCK_UN) }
        try body()
    }

    /// The last number taken. The file is only ever replaced whole, so it is missing (no share yet) or
    /// complete; should anything else have damaged it, the numbers of the shares still waiting and the
    /// delivered mark are the ones a new share must follow, so it is never taken for one already
    /// superseded.
    private func lastSequence() -> UInt64 {
        if let data = try? Data(contentsOf: sequenceFile) {
            if let value = UInt64(String(decoding: data, as: UTF8.self)) { return value }
            Self.logger.error("Shared link sequence file is unreadable; continuing after the waiting shares")
        }
        let waiting = [inboxDirectory, claimedDirectory].flatMap { directory in
            ((try? FileManager.default.contentsOfDirectory(atPath: directory.path)) ?? [])
                .filter(Self.isShareFile)
                .compactMap { try? Data(contentsOf: directory.appendingPathComponent($0)) }
                .compactMap { try? JSONDecoder().decode(Entry.self, from: $0).sequence }
        }
        return max(waiting.max() ?? 0, containerDeliveredSequence())
    }

    // MARK: App

    /// Claims every share waiting and returns the latest one not delivered yet that `holdsLink` accepts,
    /// or `nil` when there is none. Calling it again before `markDelivered` returns the same share (or a
    /// newer one, standing for the older too), so a caller may keep only the latest claim it has.
    ///
    /// A share `holdsLink` rejects (text with no URL in it) could never be shown, so it is got rid of at
    /// once rather than left in the container, and never replaces an older share that holds a link. A
    /// share at or below the delivered mark is superseded by one already delivered, and got rid of too.
    func claimLatest(holdsLink: (String) -> Bool) -> Claim? {
        claimWaitingFiles()
        removeAbandonedTemporaries()
        let markCovered = raiseContainerDeliveredSequence(to: recordedDeliveredSequence)
        let deliveredMark = max(recordedDeliveredSequence, containerDeliveredSequence())
        let delivered = deliveredNames
        var latest: (name: String, entry: Entry)?
        var names: Set<String> = []
        for name in claimedFileNames() {
            let url = claimedDirectory.appendingPathComponent(name)
            if delivered.contains(name) {
                // Deleted only once the container's mark covers it (see `markDelivered`).
                if markCovered { retryRemoval(of: name) }
                continue
            }
            let data: Data
            do {
                data = try readItem(url)
            } catch CocoaError.fileReadNoSuchFile, CocoaError.fileNoSuchFile {
                // Gone since it was listed: nothing to claim.
                continue
            } catch {
                // Left in `Claimed/` (neither discarded nor claimed), so the next claim reads it again.
                Self.logger.error("Could not read a shared link file: \(error.localizedDescription, privacy: .public)")
                continue
            }
            guard let entry = try? JSONDecoder().decode(Entry.self, from: data) else {
                Self.logger.error("Dropping an undecodable shared link file")
                discard(name)
                continue
            }
            // Before any check that drops a link: confirmed subscriptions are left for `claimSubscriptions`.
            if entry.subscribe != nil { continue }
            guard entry.sequence > deliveredMark else {
                Self.logger.info("Dropping a share superseded by one already delivered")
                discard(name)
                continue
            }
            guard holdsLink(entry.text) else {
                Self.logger.info("Dropping a share with no link in it")
                discard(name)
                continue
            }
            names.insert(name)
            if let current = latest, (current.entry.sequence, current.name) >= (entry.sequence, name) { continue }
            latest = (name, entry)
        }
        guard let latest else { return nil }
        return Claim(text: latest.entry.text, fileNames: names, sequence: latest.entry.sequence)
    }

    /// Claims every share waiting and returns the confirmed subscriptions not applied yet, in sequence
    /// order. Calling it again before `markApplied` returns them again. A file that cannot be read is
    /// left for the next claim, and one that does not decode is got rid of, as `claimLatest` does.
    func claimSubscriptions() -> [SubscriptionClaim] {
        claimWaitingFiles()
        removeAbandonedTemporaries()
        let applied = deliveredNames
        var claims: [SubscriptionClaim] = []
        for name in claimedFileNames() where !applied.contains(name) {
            guard let data = try? readItem(claimedDirectory.appendingPathComponent(name)) else { continue }
            guard let entry = try? JSONDecoder().decode(Entry.self, from: data) else {
                Self.logger.error("Dropping an undecodable shared link file")
                discard(name)
                continue
            }
            guard let urls = entry.subscribe else { continue }
            claims.append(SubscriptionClaim(fileName: name, text: entry.text, urls: urls, sequence: entry.sequence))
        }
        return claims.sorted { ($0.sequence, $0.fileName) < ($1.sequence, $1.fileName) }
    }

    /// Whether a link is waiting to be shown: one not delivered yet, above the delivered mark, whether
    /// claimed or not. A file that cannot be read counts as one, since it may be. Claims nothing.
    func hasWaitingLink() -> Bool {
        let deliveredMark = max(recordedDeliveredSequence, containerDeliveredSequence())
        let delivered = deliveredNames
        for directory in [inboxDirectory, claimedDirectory] {
            let names = (try? FileManager.default.contentsOfDirectory(atPath: directory.path)) ?? []
            for name in names where Self.isShareFile(name) && !delivered.contains(name) {
                let data: Data
                do {
                    data = try readItem(directory.appendingPathComponent(name))
                } catch CocoaError.fileReadNoSuchFile, CocoaError.fileNoSuchFile {
                    continue
                } catch {
                    return true
                }
                guard let entry = try? JSONDecoder().decode(Entry.self, from: data) else { continue }
                if entry.subscribe == nil && entry.sequence > deliveredMark { return true }
            }
        }
        return false
    }

    /// The names of every share claimed and not delivered or applied yet, readable or not: those that may
    /// still be applied. `nil` when `Claimed/` cannot be listed, since no name can then be ruled out.
    func pendingClaimedFileNames() -> [String]? {
        let names: [String]
        do {
            names = try FileManager.default.contentsOfDirectory(atPath: claimedDirectory.path)
        } catch {
            Self.logger.error("Could not list the claimed shared link files: \(error.localizedDescription, privacy: .public)")
            return nil
        }
        let done = deliveredNames
        return names.filter { Self.isShareFile($0) && !done.contains($0) }.sorted()
    }

    /// Records a confirmed subscription as applied, then deletes it; one whose deletion fails stays
    /// recorded, so it is never applied again, and its deletion is retried by the next claim. The
    /// delivered mark is left alone: raising it would drop an older link still waiting (behind Setup,
    /// say) as superseded.
    func markApplied(_ claim: SubscriptionClaim) {
        discard(claim.fileName)
    }

    /// Raises the delivered mark to the claim's sequence, records the claimed files as delivered, then
    /// deletes them: a file whose deletion fails stays recorded, so it is never delivered again and its
    /// deletion is retried by the next claim. The mark is raised first, so at every moment it or a file
    /// still there covers the delivered sequence; should the container's mark fail to be written, the
    /// files stay (recorded, never shown) until a later claim has written it.
    func markDelivered(_ claim: Claim) {
        let mark = max(recordedDeliveredSequence, claim.sequence)
        defaults.set(String(mark), forKey: Self.deliveredSequenceKey)
        let markCovered = raiseContainerDeliveredSequence(to: mark)
        saveDelivered(deliveredNames.union(claim.fileNames))
        guard markCovered else { return }
        for name in claim.fileNames { retryRemoval(of: name) }
    }

    /// The app's copy of the delivered mark; 0 when none is recorded.
    private var recordedDeliveredSequence: UInt64 {
        defaults.string(forKey: Self.deliveredSequenceKey).flatMap { UInt64($0) } ?? 0
    }

    /// The container's delivered mark; 0 when missing, or unreadable — the same on both the app's and
    /// the extension's side, so a new share still follows whatever the app compares it with.
    private func containerDeliveredSequence() -> UInt64 {
        guard let data = try? Data(contentsOf: deliveredSequenceFile) else { return 0 }
        guard let value = UInt64(String(decoding: data, as: UTF8.self)) else {
            Self.logger.error("Shared link delivered-sequence file is unreadable; counting it as none")
            return 0
        }
        return value
    }

    /// Raises the container's delivered mark to `sequence` and returns whether it now covers it. Written
    /// under `sequenceLock`, so an extension recovering its sequence (`lastSequence`) reads the mark and
    /// the remaining files as one: either the old mark with the delivered files still there, or the new
    /// mark.
    private func raiseContainerDeliveredSequence(to sequence: UInt64) -> Bool {
        // Only the app writes the mark, and only ever raises it, so a mark already high enough needs
        // no lock.
        if containerDeliveredSequence() >= sequence { return true }
        do {
            var covered = false
            try withSequenceLock {
                if containerDeliveredSequence() >= sequence {
                    covered = true
                    return
                }
                try FileManager.default.createDirectory(
                    at: deliveredSequenceFile.deletingLastPathComponent(), withIntermediateDirectories: true
                )
                try Data(String(sequence).utf8).write(to: deliveredSequenceFile, options: .atomic)
                covered = true
            }
            return covered
        } catch {
            Self.logger.error("Could not record the delivered shared link sequence: \(error.localizedDescription, privacy: .public)")
            return false
        }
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
        var delivered = deliveredNames
        if delivered.remove(name) != nil { saveDelivered(delivered) }
    }

    /// Gets rid of a file that cannot be delivered: recorded first, so that should its deletion fail it
    /// is skipped rather than read again on every claim.
    private func discard(_ name: String) {
        saveDelivered(deliveredNames.union([name]))
        retryRemoval(of: name)
    }

    /// The claimed files already delivered (or discarded) whose deletion has not succeeded yet.
    private var deliveredNames: Set<String> {
        Set(defaults.stringArray(forKey: Self.processedKey) ?? [])
    }

    private func saveDelivered(_ names: Set<String>) {
        defaults.set(Array(names).sorted(), forKey: Self.processedKey)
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
