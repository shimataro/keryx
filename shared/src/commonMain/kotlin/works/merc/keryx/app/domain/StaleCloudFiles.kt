package works.merc.keryx.app.domain

import works.merc.keryx.app.core.CloudBackupForm
import works.merc.keryx.app.core.KS_RECEIPT_MARKER_SUFFIX
import works.merc.keryx.app.core.KS_RETIRED_MARKER_CURRENT_TAG
import works.merc.keryx.app.core.KS_RETIRED_MARKER_SUFFIX
import works.merc.keryx.app.core.KS_STALE_DELETE_MAX_PER_SYNC
import works.merc.keryx.app.core.KS_STALE_GENERATION_GRACE_MS
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SyncFileNames
import works.merc.keryx.app.core.TRANSPORT_HASH_HEX_DIGITS
import works.merc.keryx.app.core.TRANSPORT_HASH_HEX_DIGITS_EARLIER
import works.merc.keryx.app.core.cloudBackupForm
import works.merc.keryx.app.data.cloud.CloudFileEntry

/**
 * Which cloud files of no current use a sync deletes — "Stale Generations and Archives" in
 * `docs/sync-architecture.md`. Pure: the cloud side (placing markers, deleting) is
 * [StaleGenerationCollector]'s.
 *
 * Only two kinds of file ever go:
 * - the transport files of a **retired** generation — one with a retirement marker
 *   (`ks-<gen>-v4-retired.json` or `ks-<gen>-<new>-v4-retired.json`, [markerName], or an earlier build's
 *   `ks-<gen>-retired.json` / `ks-<gen>-<new>-retired.json`) that is not the generation the pointer names — once its
 *   newest marker **and** the pointer this sync read are both [KS_STALE_GENERATION_GRACE_MS] old by the server's
 *   clock. A file of transport format 4 or later (its name's hash has [TRANSPORT_HASH_HEX_DIGITS] digits) goes only
 *   while one of those markers is of this build's form ([KS_RETIRED_MARKER_CURRENT_TAG]): an earlier build cannot
 *   read such a file, yet marks a format-4 generation it leaves when its name lookup misses the pointer, having
 *   received nothing from it, so its marker alone does not show that anything there reached the current generation.
 *   A **receipt marker** (`ks-<gen>-<into>-v4-received.json`, [receiptMarkerName]) — placed for an orphaned generation
 *   by a device that received it in full and sent what it holds into `<into>` — counts as one of this build's markers
 *   only while it is [counted]: `<into>` is the generation the pointer names, or was left by a device that received
 *   from it. A reset discards the generation it replaces, and what was sent into it with it, so a receipt naming such a
 *   generation no longer shows that anything reached a generation the devices receive from; the orphaned generation is
 *   then neither deleted nor taken for received, and every device takes it up again;
 * - an archive of this version's form (`keryx-archive-…`, [CloudBackupForm.CURRENT]) once it is itself
 *   that old by the server's clock.
 *
 * Why the pointer's own age counts too: the pointer is written only when a generation becomes current (a
 * first device's creation, a reset's or a self-repair's replacement, a re-creation where none exists), so every generation it
 * does not name stopped being current at the latest when the pointer was last written. A reset places its
 * marker only after its pointer write, best effort, and the record that finishes a failed one is on the
 * resetting device alone — so for a while, possibly for good, every other device lists the new pointer with
 * only the replaced generation's **older** markers. If that generation had been made current again after an
 * earlier retirement (an earlier build, Google Drive's duplicate pointer, the gap after checking for the marker and
 * before creating the pointer — and then replaced by a reset, or by a sync's self-repair of a pointer naming a retired
 * generation, see [DeltaSync]), such a marker can already be past the grace period, and
 * dating the retirement by it would delete the files at once, breaking the reset's promise of 30 days. The
 * pointer's age bounds the retirement from below whether or not the reset's own marker has arrived.
 *
 * Nothing is deleted while the listing shows two pointers of different revisions ([hasDuplicatePointer]):
 * Google Drive, being name-addressed, can create a second `keryx-sync.json` when a create does not see the
 * first, and which of them a device reads is not defined — so a generation a retired marker names may still
 * be the one the other pointer names. The files stay until a later sync lists one pointer.
 *
 * Nothing else is touched: an unmarked generation (one still being created, or left by an earlier
 * version, which promised to keep it), an archive of the earlier form, the marker itself, the pointer,
 * the stub, the current generation and anything that is not ours. Only a marker's, the pointer's or an
 * archive's own server-side age counts ([CloudFileEntry.serverAgeMillis]): a retired generation's transport
 * files go by its markers' and the pointer's age even when their own is unknown, while a marker, a pointer or
 * an archive of unknown age (`null`) is not old enough.
 */
object StaleCloudFiles {
    private const val MARKER_PREFIX = "ks-"
    private val POINTER_NAME = SYNC_POINTER_PATH.removePrefix("/")

    /**
     * The listed name of [generation]'s retirement marker `ks-<gen>-v4-retired.json`, placed for a generation
     * no pointer is known to have named (a first device's or a reset's that lost the pointer write), or one this device
     * leaves after receiving from it.
     */
    fun markerName(generation: String): String {
        require(TransportFileName.isSyncId(generation)) { "Not a generation id" }
        return "$MARKER_PREFIX$generation$KS_RETIRED_MARKER_CURRENT_TAG$KS_RETIRED_MARKER_SUFFIX"
    }

    /**
     * The listed name of the marker `ks-<gen>-<new>-v4-retired.json` a reset or self-repair places for [generation],
     * the one it replaced by [replacedBy]. Naming the replacement gives every reset of a generation a marker of its own,
     * dated by that reset — a generation made current again with its marker left in place and then replaced
     * once more is kept for the full grace period from the later reset ([deletable] goes by the newest marker).
     */
    fun markerName(generation: String, replacedBy: String): String {
        require(TransportFileName.isSyncId(generation)) { "Not a generation id" }
        require(TransportFileName.isSyncId(replacedBy)) { "Not a generation id" }
        return "$MARKER_PREFIX$generation-$replacedBy$KS_RETIRED_MARKER_CURRENT_TAG$KS_RETIRED_MARKER_SUFFIX"
    }

    /**
     * The listed name of the receipt marker `ks-<gen>-<into>-v4-received.json` a device places for [generation], an
     * orphaned generation it received in full, once what it held went out with a send into [into], the generation the
     * pointer named ("Orphaned generations" in `docs/sync-architecture.md`). Naming [into] lets every device tell whether
     * that send still counts ([counted]).
     */
    fun receiptMarkerName(generation: String, into: String): String {
        require(TransportFileName.isSyncId(generation)) { "Not a generation id" }
        require(TransportFileName.isSyncId(into)) { "Not a generation id" }
        return "$MARKER_PREFIX$generation-$into$KS_RETIRED_MARKER_CURRENT_TAG$KS_RECEIPT_MARKER_SUFFIX"
    }

    /**
     * What a sync knows of the generation the pointer it read names in `"replaced"` — the one a reset discarded:
     * [generation] when [known] (`null` for none named), nothing when the pointer's fields were not read. A receipt marker
     * naming a generation other than the pointer's counts only when that is known not to be the discarded one ([counted]).
     */
    class PointerReplaced private constructor(val known: Boolean, val generation: String?) {
        companion object {
            /** The pointer's `"replaced"` was not read: no receipt naming another generation than the pointer's counts. */
            val NOT_KNOWN = PointerReplaced(known = false, generation = null)

            /** The pointer's `"replaced"` names [generation] (`null`: none). */
            fun of(generation: String?) = PointerReplaced(known = true, generation = generation)
        }
    }

    /**
     * The generations [entries] (a listing of the whole folder) shows a **counted** receipt marker for
     * ([receiptMarkerName]): one whose `<into>` is [currentGeneration], the generation the pointer this sync read names,
     * or a generation that was left by a device that received from it — it has a marker of this build's fixed form
     * (`ks-<into>-v4-retired.json`, placed by a device that left it after receiving from it), no marker of this build's
     * replaced form (`ks-<into>-<new>-v4-retired.json`, placed for a generation a reset or a self-repair replaced — a
     * self-repair receives first, but the marker does not tell the two apart, so it is taken as a reset), and is not the
     * generation [replaced] names as discarded (which must be known: [PointerReplaced.NOT_KNOWN] counts only receipts
     * naming [currentGeneration]). A receipt naming any other generation — one a reset discarded, with what was sent
     * into it — does not show that what the orphaned generation held reached a generation the devices receive from, so
     * it neither retires the orphaned generation nor keeps it from being taken up again.
     */
    fun counted(entries: List<CloudFileEntry>, currentGeneration: String, replaced: PointerReplaced): Set<String> {
        val fixed = mutableSetOf<String>()
        val replacedForm = mutableSetOf<String>()
        for (entry in entries) {
            val generation = markerGeneration(entry.name) ?: continue
            if (!SyncFileNames.isCurrentFormMarker(entry.name)) continue
            if (SyncFileNames.isReplacedFormMarker(entry.name)) replacedForm += generation else fixed += generation
        }
        fun carried(into: String): Boolean =
            into == currentGeneration ||
                (replaced.known && into != replaced.generation && into in fixed && into !in replacedForm)
        return entries.mapNotNullTo(mutableSetOf()) { entry ->
            SyncFileNames.receiptMarker(entry.name)?.takeIf { (_, into) -> carried(into) }?.first
        }
    }

    /**
     * Whether [counted] could depend on what the pointer's `"replaced"` names: [entries] shows a receipt marker naming a
     * generation other than [currentGeneration] that has a marker of this build's fixed form and none of its replaced
     * form. Only then is the pointer downloaded for that field when it was not read.
     */
    fun countingNeedsReplaced(entries: List<CloudFileEntry>, currentGeneration: String): Boolean {
        val intos = entries.mapNotNullTo(mutableSetOf()) { SyncFileNames.receiptMarker(it.name)?.second } - currentGeneration
        if (intos.isEmpty()) return false
        return intos.any { into ->
            entries.any { markerGeneration(it.name) == into && SyncFileNames.isCurrentFormMarker(it.name) && !SyncFileNames.isReplacedFormMarker(it.name) } &&
                entries.none { markerGeneration(it.name) == into && SyncFileNames.isReplacedFormMarker(it.name) }
        }
    }

    /**
     * The generation whose retirement marker — of any form: this build's ([markerName]) or an earlier build's — is
     * named [name], or `null` for any other name. Ids are fixed-length UUIDs, so the separating `-` is never confused
     * with one inside an id.
     */
    fun markerGeneration(name: String): String? = SyncFileNames.markerGeneration(name)

    /**
     * Whether [entries] (a listing) shows a retirement marker of any form ([markerGeneration]) for [generation] — an
     * earlier build's too, which sets off a self-repair though it never lets a file of transport format 4 go — or a
     * receipt marker ([receiptMarkerName]), counted or not: a device took the generation for an orphaned one, so a
     * pointer naming it is repaired, after receiving from it, as for any retired generation. A
     * marker is positive evidence: a listing that lags can miss one (the answer is then `false` until a later
     * listing shows it) but never shows one that is not there, so a `true` is never a listing artefact.
     */
    fun isRetiredIn(entries: List<CloudFileEntry>, generation: String): Boolean =
        entries.any { markerGeneration(it.name) == generation || SyncFileNames.receiptMarker(it.name)?.first == generation }

    /**
     * The names in [entries] (a listing of the whole folder) to delete, with [currentGeneration] named
     * by the pointer whose revision this sync holds, [pointerRev]: without duplicates (Drive can list a name twice),
     * in sorted order starting at the first name after [after] — the name the previous sync last tried to delete
     * ([works.merc.keryx.app.core.SYNC_STATE_KS_STALE_DELETE_AFTER]), `null` for the start — and wrapping around to
     * the start, and at most [limit] of them; the rest are left to later syncs, each going on from where the last
     * stopped, so names at the start of the order whose delete keeps failing never starve the ones after them.
     * [after] need not be among the names: it only says where to start. A name listed more than once goes
     * only when every one of its entries would: on Google Drive the entries can be different files, and
     * [StaleGenerationCollector.collect]'s delete by path removes every file of that name.
     *
     * A retired generation's transport files are chosen only while the listing shows the pointer at
     * [pointerRev] and [KS_STALE_GENERATION_GRACE_MS] old ([pointerSettled]; see the class KDoc for why). The
     * revision must match because Drive's and OneDrive's listings lag and can still show the pointer as it was
     * before its last write, with that older write's age; with the revisions equal, and
     * [StaleGenerationCollector.collect] checking right before deleting that the pointer is still at
     * [pointerRev], the age measured is that of the pointer still in place when the files go. A `null`
     * [pointerRev], a pointer missing from the listing, another revision, or an age not known keeps every
     * generation. Archives do not depend on the pointer.
     *
     * The generations in [keep] — those this device still receives from ([works.merc.keryx.app.core.SYNC_STATE_KS_TRAILING_RECEIVE])
     * — keep their transport files whatever their age: this device does not delete a file it has yet to receive. A file
     * of transport format 4 or later goes only from a generation with a marker of this build's form, or a receipt marker
     * [counted] by [replaced] ([generationMayGo]); an earlier build's file goes from one with a marker of any form, as it
     * always has.
     */
    fun deletable(
        entries: List<CloudFileEntry>,
        currentGeneration: String,
        pointerRev: String?,
        limit: Int = KS_STALE_DELETE_MAX_PER_SYNC,
        after: String? = null,
        keep: Set<String> = emptySet(),
        replaced: PointerReplaced = PointerReplaced.NOT_KNOWN,
    ): List<String> {
        if (hasDuplicatePointer(entries)) return emptyList()
        val retired = retiredGenerations(entries, currentGeneration, pointerRev, replaced).filterKeys { it !in keep }
        fun goes(entry: CloudFileEntry): Boolean {
            val transport = TransportFileName.parse(entry.name)
            return if (transport != null) {
                val markedByThisBuild = retired[transport.generation] ?: return false
                markedByThisBuild || transport.hash.length == TRANSPORT_HASH_HEX_DIGITS_EARLIER
            } else {
                cloudBackupForm(entry.name) == CloudBackupForm.CURRENT && isOld(entry.serverAgeMillis)
            }
        }
        // A name goes only when every entry listed under it does: Google Drive can hold two files of one name, and
        // deleting by path removes them all, so a young archive sharing an old one's name must keep both. (A transport
        // file's verdict depends on its name alone, so this changes nothing for one.)
        val doomed = entries.groupBy { it.name }
            .filterValues { sameName -> sameName.all(::goes) }
            .keys
            .sorted()
        val start = if (after == null) 0 else doomed.indexOfFirst { it > after }.coerceAtLeast(0)
        return (doomed.drop(start) + doomed.take(start)).take(limit)
    }

    /**
     * Whether [deletable] may delete every transport file of [generation] by [entries] (a listing of the whole folder),
     * with [currentGeneration] named by the pointer whose revision this sync holds, [pointerRev]: the generation has a
     * retirement marker of this build's form ([markerName]) or a receipt marker [counted] by [replaced], and is not
     * [currentGeneration], its newest marker (of any form, receipt markers included, counted or not) and the pointer at [pointerRev] are both [KS_STALE_GENERATION_GRACE_MS] old by the server's clock, and the
     * listing shows one pointer revision. Judged by the cloud storage's clock alone, so no device's clock moves it. A
     * generation whose marker is not listed (yet), or that only an earlier build's marker retires — which never lets a
     * file of transport format 4 go, and a lagging listing may not show such a file — may not go.
     */
    fun generationMayGo(
        entries: List<CloudFileEntry>,
        generation: String,
        currentGeneration: String,
        pointerRev: String?,
        replaced: PointerReplaced = PointerReplaced.NOT_KNOWN,
    ): Boolean = retiredGenerations(entries, currentGeneration, pointerRev, replaced)[generation] == true

    /**
     * The generations whose files may go by their markers' and the pointer's age ([generationMayGo]'s rule, with a
     * marker of any form, receipt markers included), each with whether one of its markers is of this build's form or a
     * receipt marker [counted] by [replaced].
     */
    private fun retiredGenerations(
        entries: List<CloudFileEntry>,
        currentGeneration: String,
        pointerRev: String?,
        replaced: PointerReplaced,
    ): Map<String, Boolean> {
        if (hasDuplicatePointer(entries) || !pointerSettled(entries, pointerRev)) return emptyMap()
        // A generation can carry several markers — one per reset that replaced it, and Drive may list a name
        // twice: the newest (the smallest age) dates the retirement. One of unknown age could be the newest, so
        // the generation waits for a listing that shows every age.
        val markerAges = mutableMapOf<String, Long?>()
        val markedByThisBuild = counted(entries, currentGeneration, replaced).toMutableSet()
        for (entry in entries) {
            val generation = markerGeneration(entry.name) ?: SyncFileNames.receiptMarker(entry.name)?.first ?: continue
            if (SyncFileNames.isCurrentFormMarker(entry.name)) markedByThisBuild += generation
            val age = entry.serverAgeMillis
            markerAges[generation] = if (generation in markerAges) {
                val known = markerAges[generation]
                if (known == null || age == null) null else minOf(known, age)
            } else {
                age
            }
        }
        return markerAges.filter { (generation, age) -> generation != currentGeneration && isOld(age) }
            .mapValues { (generation, _) -> generation in markedByThisBuild }
    }

    /** Whether [entries] lists the pointer with more than one revision (the same file listed twice has one). */
    fun hasDuplicatePointer(entries: List<CloudFileEntry>): Boolean =
        entries.filter { it.name == POINTER_NAME }.mapTo(mutableSetOf()) { it.rev }.size > 1

    /**
     * Whether [entries] lists the pointer at [pointerRev], [KS_STALE_GENERATION_GRACE_MS] old by the server's
     * clock. Called after [hasDuplicatePointer], so every listed pointer has one revision; Drive listing the same
     * file twice counts only when every entry's age is known and old enough.
     */
    private fun pointerSettled(entries: List<CloudFileEntry>, pointerRev: String?): Boolean {
        if (pointerRev == null) return false
        val pointers = entries.filter { it.name == POINTER_NAME }
        return pointers.isNotEmpty() && pointers.all { it.rev == pointerRev && isOld(it.serverAgeMillis) }
    }

    private fun isOld(serverAgeMillis: Long?): Boolean = serverAgeMillis != null && serverAgeMillis >= KS_STALE_GENERATION_GRACE_MS
}
