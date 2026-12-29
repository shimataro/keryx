package works.merc.keryx.app.core

/**
 * The exact shapes of the `ks-…` names Keryx writes to the sync folder — transport files, retirement markers and
 * receipt markers ("Cloud File Structure" in `docs/sync-architecture.md`). Kept in `core` so the storage layer can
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

    /**
     * `ks-<gen>-s-<dev>-<number>-<createdAt>-<hash>.db.gz`, `<hash>` 32 hex digits: a segment, the articles a base names
     * instead of carrying; the groups are [TRANSPORT]'s. A pattern of its own, so nothing takes a segment for a delta or base.
     */
    val SEGMENT = Regex(
        "^ks-($UUID)-(s)-($UUID)-([1-9][0-9]{0,17})-(0|[1-9][0-9]{0,17})-([0-9a-f]{$TRANSPORT_HASH_HEX_DIGITS})\\.db\\.gz$",
    )

    /**
     * `ks-p-<createdAt>-<pieces>-<hash>.db.gz`, `<hash>` 32 hex digits: a body file, which belongs to no generation;
     * groups: creation time, number of pieces, hash.
     */
    val BODY_FILE = Regex("^ks-p-(0|[1-9][0-9]{0,17})-(0|[1-9][0-9]{0,8})-([0-9a-f]{$TRANSPORT_HASH_HEX_DIGITS})\\.db\\.gz$")

    /**
     * `ks-p-<createdAt>-<pieces>-<hash>-unusable.json`: says that the body file of that name does not hold what its name tells,
     * so that whoever has its texts puts them into another; groups as [BODY_FILE]'s.
     */
    val UNUSABLE_BODY_FILE_MARKER =
        Regex("^ks-p-(0|[1-9][0-9]{0,17})-(0|[1-9][0-9]{0,8})-([0-9a-f]{$TRANSPORT_HASH_HEX_DIGITS})-unusable\\.json$")

    /**
     * `ks-<gen>-retired.json` or `ks-<gen>-<new>-retired.json` — an earlier build's form, or with
     * [KS_RETIRED_MARKER_CURRENT_TAG] before the suffix (`ks-<gen>-v4-retired.json`, `ks-<gen>-<new>-v4-retired.json`),
     * the form this build places; group 1 is the retired generation, group 2 `-<new>` (empty in the fixed form), group 3
     * the tag (empty in the earlier form).
     */
    private val RETIRED_MARKER = Regex(
        "^ks-($UUID)(-$UUID)?(${Regex.escape(KS_RETIRED_MARKER_CURRENT_TAG)})?${Regex.escape(KS_RETIRED_MARKER_SUFFIX)}$",
    )

    /**
     * `ks-<gen>-<into>-<hash>-v4-received.json` ([KS_RECEIPT_MARKER_SUFFIX]): the receipt marker a device places for a
     * generation it received in full as an orphaned one, `<into>` the generation it sent what it received into, `<hash>`
     * the first [RECEIPT_HASH_HEX_DIGITS] hex digits of the SHA-256 of its body — the names of the files it received —
     * so markers with different bodies never share a name; groups: generation, into, hash. An earlier build matches only
     * `-retired.json` names, so it leaves this one alone.
     */
    private val RECEIPT_MARKER = Regex(
        "^ks-($UUID)-($UUID)-([0-9a-f]{$RECEIPT_HASH_HEX_DIGITS})" +
            "${Regex.escape(KS_RETIRED_MARKER_CURRENT_TAG)}${Regex.escape(KS_RECEIPT_MARKER_SUFFIX)}$",
    )

    /** How many hex digits of its body's SHA-256 a receipt marker's name carries ([RECEIPT_MARKER]). */
    const val RECEIPT_HASH_HEX_DIGITS = 16

    /** A receipt marker's name, parsed ([receiptMarker]). */
    data class ReceiptMarkerName(val generation: String, val into: String, val hash: String)

    /** Whether [value] is a well-formed generation or device id. */
    fun isSyncId(value: String): Boolean = SYNC_ID.matches(value)

    /** The generation a retirement marker named [name] retires (any form), or `null` for any other name. */
    fun markerGeneration(name: String): String? = RETIRED_MARKER.matchEntire(name)?.groupValues?.get(1)

    /**
     * Whether [name] is a retirement marker of this build's form that names the generation which replaced the retired
     * one (`ks-<gen>-<new>-v4-retired.json`, placed for a generation a reset or a self-repair replaced), as opposed to the
     * fixed form `ks-<gen>-v4-retired.json`, an earlier build's form, or no marker at all.
     */
    fun isReplacedFormMarker(name: String): Boolean =
        RETIRED_MARKER.matchEntire(name)?.groupValues?.let { it[2].isNotEmpty() && it[3].isNotEmpty() } == true

    /**
     * The generation a receipt marker named [name] retires, the generation it names as the one what it held was sent
     * into, and its body's hash ([RECEIPT_MARKER]), or `null` for any other name.
     */
    fun receiptMarker(name: String): ReceiptMarkerName? =
        RECEIPT_MARKER.matchEntire(name)?.groupValues?.let { ReceiptMarkerName(it[1], it[2], it[3]) }

    /**
     * Whether [name] is a retirement marker of the form this build places ([KS_RETIRED_MARKER_CURRENT_TAG]), as opposed
     * to an earlier build's, or no marker at all.
     */
    fun isCurrentFormMarker(name: String): Boolean = RETIRED_MARKER.matchEntire(name)?.groupValues?.get(3)?.isNotEmpty() == true
}
