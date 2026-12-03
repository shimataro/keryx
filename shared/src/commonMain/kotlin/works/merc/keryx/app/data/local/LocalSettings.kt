package works.merc.keryx.app.data.local

import kotlinx.serialization.Serializable
import works.merc.keryx.app.core.ARTICLE_LIST_PANE_WIDTH_DEFAULT
import works.merc.keryx.app.core.FEED_LIST_PANE_WIDTH_DEFAULT
import works.merc.keryx.app.core.MeteredSyncMode

/**
 * Device-local settings, stored as JSON in `local_settings.json`. NOT synced to
 * the cloud.
 */
@Serializable
data class LocalSettings(
    val themeMode: String = "system", // "light" | "dark" | "system"
    val fontSizeScale: Double = 1.0,
    val refreshIntervalMinutes: Int = 30,
    val startMinimized: Boolean = false,
    val cloudStorageType: String? = null, // CloudStorageType.id: "dropbox" | "google_drive" | "onedrive" | null (local only)
    val notificationEnabled: Boolean = true,
    val lastCacheCleanupAt: Long? = null,
    /** Size/position while floating (neither maximized nor fullscreen); the restore target once
     * [windowPlacement] leaves that state. `null` = never recorded (first run). */
    val windowWidth: Double? = null,
    val windowHeight: Double? = null,
    val windowX: Double? = null,
    val windowY: Double? = null,
    /** "floating" | "maximized" | "fullscreen" (an unrecognized value restores as floating).
     * Minimized is deliberately not a value here: minimizing hides the window without changing
     * where it restores to, so the placement from before the minimize is what gets kept. */
    val windowPlacement: String = "floating",
    val feedListPaneWidth: Double = FEED_LIST_PANE_WIDTH_DEFAULT.toDouble(),
    val articleListPaneWidth: Double = ARTICLE_LIST_PANE_WIDTH_DEFAULT.toDouble(),
    val collapsedFolderIds: Set<String> = emptySet(),
    /**
     * Tags whose attached-feed list is expanded in the sidebar. Tags default to *collapsed*
     * (the opposite of folders, which default to expanded and track the collapsed ones instead),
     * so the sidebar stays as short as it was before this list existed.
     */
    val expandedTagIds: Set<String> = emptySet(),
    val lastFilter: String? = null,
    val lastArticleId: String? = null,
    val lastFocusedPane: String? = null,
    val lastUnreadOnly: Boolean? = null,
    /** "Unread only" state scoped to the Starred filter alone, independent of [lastUnreadOnly]. */
    val lastUnreadOnlyStarred: Boolean? = null,
    val lastNewestFirst: Boolean? = null,
    /** 0 = startup checks only, no periodic recheck (see [works.merc.keryx.app.domain.shouldCheckForUpdate]). */
    val updateCheckIntervalHours: Int = 24,
    val lastUpdateCheckAt: Long? = null,
    /** Last time the full FTS index was rebuilt (healing pass); gates the once-per-24h auto rebuild. */
    val lastFtsRebuiltAt: Long? = null,
    /**
     * In-window application menu bar visibility (Linux KDE Global Menu). `null` = auto-decide
     * (shown until this app's `RegisterWindow` succeeds, then hidden); `true`/`false` = explicit
     * user override set via Ctrl+M or the exported "Show Menu Bar" checkbox. Has no effect where no
     * `com.canonical.AppMenu.Registrar` is present (macOS/Windows/non-KDE Linux), where the bar always shows.
     */
    val appMenuBarVisible: Boolean? = null,
    /**
     * The legacy form of [meteredSyncMode], from when the setting was a switch ("sync automatically
     * over mobile data"). Read only when [meteredSyncMode] holds nothing this build knows — a file
     * written before it existed, or one an older build rewrote without it
     * ([LocalSettingsStore.load] migrates those): on means [MeteredSyncMode.ALWAYS], off
     * [MeteredSyncMode.NEVER]. Still written ([withMeteredSyncMode]) as `mode == ALWAYS`, so a
     * downgraded build that reads only this key keeps to the safe side.
     */
    val syncOnMeteredNetwork: Boolean = false,
    /**
     * How much automatic cloud sync may do on a metered network, as a [MeteredSyncMode.id]. A
     * string, not the enum, so a mode a later build adds does not fail this whole file's decode (which
     * would reset every setting) in an older one. Read it through [effectiveMeteredSyncMode] and write
     * it through [withMeteredSyncMode]. Only offered where the platform reports metered networks
     * (Android, iOS). A new install starts at [MeteredSyncMode.DEFAULT].
     */
    val meteredSyncMode: String? = MeteredSyncMode.DEFAULT.id,
    /**
     * When a refresh's favicon lookup last found nothing, per feed id (Unix ms): a feed listed here
     * is not looked up again for `FAVICON_RETRY_INTERVAL_MS`. Pruned of expired entries whenever one
     * is added, so it stays as small as the number of feeds that missed recently. Device-local, like
     * the rest — a miss on one device says nothing about another's network.
     */
    val faviconMissedAt: Map<String, Long> = emptyMap(),
) {
    /** The [MeteredSyncMode] in effect — [MeteredSyncMode.resolve] over the two stored keys. */
    val effectiveMeteredSyncMode: MeteredSyncMode
        get() = MeteredSyncMode.resolve(meteredSyncMode, syncOnMeteredNetwork)

    /** A copy with [mode] stored, and the legacy [syncOnMeteredNetwork] written to match. */
    fun withMeteredSyncMode(mode: MeteredSyncMode): LocalSettings =
        copy(meteredSyncMode = mode.id, syncOnMeteredNetwork = mode == MeteredSyncMode.ALWAYS)
}
