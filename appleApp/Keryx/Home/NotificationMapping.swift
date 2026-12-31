import KeryxShared

/// Localizes a `NotificationText` (a notification center row's own "what it says", as data — see
/// `error-design.md`'s "Shared code never holds localized prose"). The `updateAvailable`/
/// `updateReadyToInstall` cases are effectively unreachable in this app (no `updateModule` is
/// installed — the App Store/Sparkle update it instead, see `docs/app-architecture.md`'s "Apple
/// targets in `:shared`"), but are still handled for exhaustiveness.
func notificationText(_ text: NotificationText) -> String {
    switch onEnum(of: text) {
    case .feedGone(let t): return LF("feed_gone_message", t.feedTitle)
    case .feedUrlChanged(let t): return LF("feed_url_changed", t.feedTitle)
    case .syncFailed(let t): return errorKindMessage(t.reason)
    case .tokenStorageFallback: return L("notification_token_storage_fallback")
    case .tokenStorageNotPersisted: return L("notification_token_storage_not_persisted")
    case .appTranslocated: return L("notification_app_translocated")
    case .refreshFailed: return L("notification_refresh_failed")
    case .syncDeferredLong: return L("notification_sync_deferred_long")
    case .localWriteFailed(let t): return localWriteFailedMessage(t.kind)
    case .updateAvailable(let t): return LF("update_available_notification", t.version)
    case .updateReadyToInstall(let t): return LF("update_ready_notification", t.version)
    }
}

/// Localizes an `InfoDialogText` — the explanatory detail behind a `ShowInfoDialog` action. Not a
/// sealed-interface type (no `onEnum(of:)`) — it's a plain, argument-less Kotlin enum, which SKIE
/// bridges as a frozen Swift `enum`, so the `switch` is exhaustive and a new case fails to compile here.
func infoDialogText(_ text: InfoDialogText) -> String {
    switch text {
    case .appTranslocated: return L("notification_app_translocated_detail")
    case .tokenStorageFallback: return L("notification_token_storage_fallback_detail")
    case .tokenStorageNotPersisted: return L("notification_token_storage_not_persisted_detail")
    case .refreshFailed: return L("notification_refresh_failed_detail")
    case .localWriteFailedBusy: return L("notification_local_write_failed_busy_detail")
    case .localWriteFailedDiskFull: return L("notification_local_write_failed_disk_full_detail")
    case .localWriteFailedOther: return L("notification_local_write_failed_other_detail")
    }
}

/// The notification-center row text for a local write that failed for `kind` (a plain Kotlin enum,
/// so the `switch` is exhaustive like `infoDialogText`'s).
private func localWriteFailedMessage(_ kind: LocalWriteFailureKind) -> String {
    switch kind {
    case .busy: return L("notification_local_write_failed_busy")
    case .diskFull: return L("notification_local_write_failed_disk_full")
    case .other: return L("notification_local_write_failed_other")
    }
}

/// What the reader says in place of an article's text it could not fetch: why, and what to do.
func bodyProblemMessage(_ problem: BodyProblem) -> String {
    switch problem {
    case .notConnected: return L("article_body_not_connected")
    case .signInNeeded: return L("article_body_sign_in_needed")
    case .unreachable: return L("article_body_unreachable")
    case .notFound: return L("article_body_not_found")
    case .localFault: return L("article_body_local_fault")
    case .newerVersion: return L("article_body_newer_version")
    }
}

/// Localizes an `ErrorKind` — shared between the notification center and the Cloud Sync settings
/// tab (`CloudSyncSettingsTab`'s own `lastSyncError` display), so the mapping lives once here.
func errorKindMessage(_ kind: ErrorKind) -> String {
    switch kind {
    case .feedTimeout: return L("error_feed_timeout")
    case .feedFetch: return L("error_feed_fetch")
    case .feedParse: return L("error_feed_parse")
    case .noFeedOnSite: return L("error_no_feed_on_site")
    case .feedGone: return L("error_feed_gone")
    case .feedNotFound: return L("error_feed_not_found")
    case .cloudAuth: return L("error_cloud_auth")
    case .cloudDataIncompatible: return L("error_cloud_data_incompatible")
    case .cloudStorage: return L("error_cloud_storage")
    case .cloudStorageFull: return L("error_cloud_storage_full")
    case .syncConflict: return L("error_sync_conflict")
    case .schemaVersion: return L("error_schema_version")
    case .update: return L("error_update")
    case .nextcloudHttpsRequired: return L("error_nextcloud_https_required")
    case .nextcloudNotFound: return L("error_nextcloud_not_found")
    case .nextcloudUnreachable: return L("error_nextcloud_unreachable")
    case .generic: return L("error_generic")
    }
}
