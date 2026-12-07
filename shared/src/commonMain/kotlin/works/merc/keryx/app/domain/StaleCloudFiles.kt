package works.merc.keryx.app.domain

import works.merc.keryx.app.core.CloudBackupForm
import works.merc.keryx.app.core.KS_RETIRED_MARKER_SUFFIX
import works.merc.keryx.app.core.KS_STALE_DELETE_MAX_PER_SYNC
import works.merc.keryx.app.core.KS_STALE_GENERATION_GRACE_MS
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.cloudBackupForm
import works.merc.keryx.app.data.cloud.CloudFileEntry

/**
 * Which cloud files of no current use a sync deletes — "Stale Generations and Archives" in
 * `docs/sync-architecture.md`. Pure: the cloud side (placing markers, deleting) is
 * [StaleGenerationCollector]'s.
 *
 * Only two kinds of file ever go:
 * - the transport files of a **retired** generation — one with a retirement marker
 *   (`ks-<gen>-retired.json` or `ks-<gen>-<new>-retired.json`, [markerName]) that is not the generation the
 *   pointer names — once its newest marker is [KS_STALE_GENERATION_GRACE_MS] old by the server's clock;
 * - an archive of this version's form (`keryx-archive-…`, [CloudBackupForm.CURRENT]) once it is itself
 *   that old by the server's clock.
 *
 * Nothing is deleted while the listing shows two pointers of different revisions ([hasDuplicatePointer]):
 * Google Drive, being name-addressed, can create a second `keryx-sync.json` when a create does not see the
 * first, and which of them a device reads is not defined — so a generation a retired marker names may still
 * be the one the other pointer names. The files stay until a later sync lists one pointer.
 *
 * Nothing else is touched: an unmarked generation (one still being created, or left by an earlier
 * version, which promised to keep it), an archive of the earlier form, the marker itself, the pointer,
 * the stub, the current generation and anything that is not ours. A file whose server-side age is
 * unknown ([CloudFileEntry.serverAgeMillis] `null`) is not old enough.
 */
object StaleCloudFiles {
    private const val MARKER_PREFIX = "ks-"

    /** The length of a generation id, a lowercase UUID (8-4-4-4-12 hex digits). */
    private const val SYNC_ID_LENGTH = 36
    private val POINTER_NAME = SYNC_POINTER_PATH.removePrefix("/")

    /**
     * The listed name of [generation]'s retirement marker `ks-<gen>-retired.json`, placed for a generation
     * nothing ever pointed at (a first device's or a reset's that lost the pointer write).
     */
    fun markerName(generation: String): String {
        require(TransportFileName.isSyncId(generation)) { "Not a generation id" }
        return "$MARKER_PREFIX$generation$KS_RETIRED_MARKER_SUFFIX"
    }

    /**
     * The listed name of the marker `ks-<gen>-<new>-retired.json` a reset places for [generation], the one it
     * replaced by [replacedBy]. Naming the replacement gives every reset of a generation a marker of its own,
     * dated by that reset — a generation made current again with its marker left in place and then replaced
     * once more is kept for the full grace period from the later reset ([deletable] goes by the newest marker).
     */
    fun markerName(generation: String, replacedBy: String): String {
        require(TransportFileName.isSyncId(generation)) { "Not a generation id" }
        require(TransportFileName.isSyncId(replacedBy)) { "Not a generation id" }
        return "$MARKER_PREFIX$generation-$replacedBy$KS_RETIRED_MARKER_SUFFIX"
    }

    /**
     * The generation whose retirement marker — of either form ([markerName]) — is named [name], or `null` for any
     * other name. Ids are fixed-length UUIDs, so the separating `-` is never confused with one inside an id.
     */
    fun markerGeneration(name: String): String? {
        // The length check keeps the prefix and the suffix from overlapping (`ks-retired.json`).
        if (name.length <= MARKER_PREFIX.length + KS_RETIRED_MARKER_SUFFIX.length) return null
        if (!name.startsWith(MARKER_PREFIX) || !name.endsWith(KS_RETIRED_MARKER_SUFFIX)) return null
        val ids = name.substring(MARKER_PREFIX.length, name.length - KS_RETIRED_MARKER_SUFFIX.length)
        if (TransportFileName.isSyncId(ids)) return ids
        if (ids.length != 2 * SYNC_ID_LENGTH + 1 || ids[SYNC_ID_LENGTH] != '-') return null
        val generation = ids.substring(0, SYNC_ID_LENGTH)
        val replacedBy = ids.substring(SYNC_ID_LENGTH + 1)
        return generation.takeIf { TransportFileName.isSyncId(it) && TransportFileName.isSyncId(replacedBy) }
    }

    /**
     * The names in [entries] (a listing of the whole folder) to delete, with [currentGeneration] named
     * by the pointer: sorted, without duplicates (Drive can list a name twice), and at most [limit] of
     * them — the rest are left to later syncs.
     */
    fun deletable(
        entries: List<CloudFileEntry>,
        currentGeneration: String,
        limit: Int = KS_STALE_DELETE_MAX_PER_SYNC,
    ): List<String> {
        if (hasDuplicatePointer(entries)) return emptyList()
        // A generation can carry several markers — one per reset that replaced it, and Drive may list a name
        // twice: the newest (the smallest age) dates the retirement. One of unknown age could be the newest, so
        // the generation waits for a listing that shows every age.
        val markerAges = mutableMapOf<String, Long?>()
        for (entry in entries) {
            val generation = markerGeneration(entry.name) ?: continue
            val age = entry.serverAgeMillis
            markerAges[generation] = if (generation in markerAges) {
                val known = markerAges[generation]
                if (known == null || age == null) null else minOf(known, age)
            } else {
                age
            }
        }
        val retired = markerAges.filter { (generation, age) -> generation != currentGeneration && isOld(age) }.keys
        return entries.asSequence()
            .filter { entry ->
                val transport = TransportFileName.parse(entry.name)
                if (transport != null) {
                    transport.generation in retired
                } else {
                    cloudBackupForm(entry.name) == CloudBackupForm.CURRENT && isOld(entry.serverAgeMillis)
                }
            }
            .map { it.name }
            .distinct()
            .sorted()
            .take(limit)
            .toList()
    }

    /** Whether [entries] lists the pointer with more than one revision (the same file listed twice has one). */
    private fun hasDuplicatePointer(entries: List<CloudFileEntry>): Boolean =
        entries.filter { it.name == POINTER_NAME }.mapTo(mutableSetOf()) { it.rev }.size > 1

    private fun isOld(serverAgeMillis: Long?): Boolean = serverAgeMillis != null && serverAgeMillis >= KS_STALE_GENERATION_GRACE_MS
}
