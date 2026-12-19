package works.merc.keryx.app.core

/**
 * The exact shapes of the `ks-…` names Keryx writes to the sync folder — transport files and retirement
 * markers ("Cloud File Structure" in `docs/sync-architecture.md`). Kept in `core` so the storage layer can
 * tell its own files from a user's ([isKeryxSyncFileName]) without reaching into `domain`, which builds and
 * reads these names (`TransportFileName`, `StaleCloudFiles`) from the same patterns.
 */
internal object SyncFileNames {
    /**
     * A generation or device id, or an archive's id ([cloudBackupPath]): a lowercase UUID (8-4-4-4-12 hex digits).
     */
    const val UUID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"

    private val SYNC_ID = Regex("^$UUID$")

    /**
     * `ks-<gen>-<d|b>-<dev>-<number>-<createdAt>-<hash>.db.gz`, `<hash>` 32 hex digits ([TRANSPORT_HASH_HEX_DIGITS]) or,
     * in an earlier build's generation, 12 ([TRANSPORT_HASH_HEX_DIGITS_EARLIER]); groups: generation, kind token,
     * device, number, creation time, hash.
     */
    val TRANSPORT = Regex(
        "^ks-($UUID)-([db])-($UUID)-([1-9][0-9]{0,17})-(0|[1-9][0-9]{0,17})-" +
            "([0-9a-f]{$TRANSPORT_HASH_HEX_DIGITS}|[0-9a-f]{$TRANSPORT_HASH_HEX_DIGITS_EARLIER})\\.db\\.gz$",
    )

    /** `ks-<gen>-retired.json` or `ks-<gen>-<new>-retired.json`; group 1 is the retired generation. */
    private val RETIRED_MARKER = Regex("^ks-($UUID)(?:-$UUID)?${Regex.escape(KS_RETIRED_MARKER_SUFFIX)}$")

    /** Whether [value] is a well-formed generation or device id. */
    fun isSyncId(value: String): Boolean = SYNC_ID.matches(value)

    /** The generation a retirement marker named [name] retires (either form), or `null` for any other name. */
    fun markerGeneration(name: String): String? = RETIRED_MARKER.matchEntire(name)?.groupValues?.get(1)
}
