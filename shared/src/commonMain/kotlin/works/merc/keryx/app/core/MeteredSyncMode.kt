package works.merc.keryx.app.core

/**
 * How much automatic cloud sync may do on a metered network (mobile data, a metered Wi-Fi,
 * tethering) — the device-local setting behind "Automatic sync over mobile data"
 * (`LocalSettings.meteredSyncMode`). Never overrides the OS's data-saving mode, and never restricts
 * a sync the user started; see [works.merc.keryx.app.domain.NetworkUsagePolicy].
 *
 * Stored by its [id], not by the enum's name, so a value a later build adds is read back by an older
 * one as unknown (falling back to the default) instead of failing the whole settings file's decode.
 */
enum class MeteredSyncMode(val id: String) {
    /** No automatic sync on a metered network; it waits for an unrestricted one. */
    NEVER("never"),

    /**
     * Automatic sync exchanges only deltas on a metered network, and waits for an unrestricted one
     * as soon as it needs a bulk transfer (a base, a full send, the pre-delta file). The default for a
     * new install.
     */
    DELTAS_ONLY("deltas_only"),

    /** Automatic sync runs fully on a metered network (folding still waits; see `compactionAllowed`). */
    ALWAYS("always"),
    ;

    companion object {
        val DEFAULT: MeteredSyncMode = DELTAS_ONLY

        /** The mode stored as [id], or `null` for none or an id this build does not know. */
        fun fromId(id: String?): MeteredSyncMode? = entries.firstOrNull { it.id == id }

        /**
         * The effective mode from what `local_settings.json` holds: a known [storedId] as it is;
         * otherwise (none, or an id a later build added) the legacy boolean `syncOnMeteredNetwork` —
         * on means [ALWAYS], off [NEVER], which is what a switched-off "sync over mobile data" meant.
         */
        fun resolve(storedId: String?, legacySyncOnMetered: Boolean): MeteredSyncMode =
            fromId(storedId) ?: if (legacySyncOnMetered) ALWAYS else NEVER
    }
}
