package works.merc.keryx.app.domain

import works.merc.keryx.app.core.CloudBackupForm
import works.merc.keryx.app.core.KS_RECEIPT_MARKER_MAX_BYTES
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
import works.merc.keryx.app.platform.Sha256
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.putJsonArray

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
 *   A **receipt marker** (`ks-<gen>-<into>-<hash>-v4-received.json`, [receiptMarkerName]) — placed for an orphaned
 *   generation by a device that received it and sent what it holds into `<into>` — counts as one of this build's markers
 *   only while it is counted ([countedReceipts]): `<into>` is the generation the pointer names. It accounts only for
 *   the files its body names — the device places as many as it takes to keep each body within the read limit
 *   ([receiptParts]) — so the generation goes only once the counted receipts together name every file listed of it
 *   ([receiptCoverage]). Once the pointer names another generation, a receipt naming the earlier one no longer shows
 *   that anything reached a generation the devices receive from (a reset may have discarded it); the orphaned
 *   generation is then neither deleted nor taken for received, and every device takes it up again;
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
     * The listed name of the receipt marker `ks-<gen>-<into>-<hash>-v4-received.json` a device places for [generation],
     * an orphaned generation it received in full, once what it held went out with a send into [into], the generation the
     * pointer named ("Orphaned generations" in `docs/sync-architecture.md`); its body ([receiptBody]) names [files], the
     * files of [generation] it accounts for — one part ([receiptParts]) of those the device received, so the body stays
     * within what a reader reads — and `<hash>` is that body's hash, so two receipts with different bodies
     * never share a name — a `create` that finds the name taken finds the same body. Naming [into] lets every device tell
     * whether that send still counts ([countedReceipts]).
     */
    fun receiptMarkerName(generation: String, into: String, files: Collection<String>): String {
        require(TransportFileName.isSyncId(generation)) { "Not a generation id" }
        require(TransportFileName.isSyncId(into)) { "Not a generation id" }
        return "$MARKER_PREFIX$generation-$into-${receiptHash(receiptBody(files))}$KS_RETIRED_MARKER_CURRENT_TAG$KS_RECEIPT_MARKER_SUFFIX"
    }

    /**
     * A receipt marker's body: `{"files":[…]}`, [files] sorted and without duplicates, so equal sets give equal bodies.
     * The device writes one body per part of [receiptParts], so each stays within what a reader reads.
     */
    fun receiptBody(files: Collection<String>): String =
        buildJsonObject { putJsonArray("files") { files.distinct().sorted().forEach { add(JsonPrimitive(it)) } } }.toString()

    /**
     * [files] split into the parts a device places one receipt marker for each ([receiptMarkerName]), so that every
     * part's [receiptBody] encodes (UTF-8) to at most [maxBodyBytes] — the largest body a reader takes
     * ([KS_RECEIPT_MARKER_MAX_BYTES]); a larger one would be read by every other device as naming no file, while its
     * writer took it for placed. The files, deduplicated and sorted, are cut greedily in that order, so the same set
     * always gives the same parts — a retry places the same names, finding the parts already placed "already there" —
     * and a set whose body fits is one part, the set itself. An empty set is one empty part. A single name whose own
     * body is over [maxBodyBytes] cannot be a transport file's; it is refused rather than written unreadable.
     */
    fun receiptParts(files: Collection<String>, maxBodyBytes: Long = KS_RECEIPT_MARKER_MAX_BYTES): List<Set<String>> {
        val sorted = files.distinct().sorted()
        val emptyBodyBytes = receiptBody(emptyList()).encodeToByteArray().size.toLong()
        val parts = mutableListOf<Set<String>>()
        var part = mutableListOf<String>()
        var partBytes = emptyBodyBytes
        for (name in sorted) {
            val nameBytes = JsonPrimitive(name).toString().encodeToByteArray().size.toLong()
            require(emptyBodyBytes + nameBytes <= maxBodyBytes) { "A receipt marker body cannot hold this file name" }
            // A name after the first in a part is preceded by a `,`.
            val added = if (part.isEmpty()) nameBytes else nameBytes + 1
            if (partBytes + added > maxBodyBytes) {
                parts += part.toSet()
                part = mutableListOf()
                partBytes = emptyBodyBytes + nameBytes
            } else {
                partBytes += added
            }
            part += name
        }
        parts += part.toSet()
        return parts
    }

    private fun receiptHash(body: String): String =
        Sha256.digest(body.encodeToByteArray()).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
            .take(SyncFileNames.RECEIPT_HASH_HEX_DIGITS)

    /**
     * The file names the receipt marker [name] accounts for, read from its [body]: `null` when [name] is no receipt
     * marker, the body's hash is not the one its name carries, or it is not a `{"files":[…]}` of strings — a body that
     * cannot be trusted accounts for nothing.
     */
    fun receiptFiles(name: String, body: String): Set<String>? {
        val parsed = SyncFileNames.receiptMarker(name) ?: return null
        if (receiptHash(body) != parsed.hash) return null
        return try {
            val files = Json.parseToJsonElement(body).jsonObject["files"]?.jsonArray ?: return null
            files.mapTo(mutableSetOf()) { element -> (element as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null }
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /**
     * What a sync knows of the generation the pointer it read names in `"replaced"` — the one a reset discarded — and
     * of the earlier resets' discards its `"discarded"` lists ([SyncPointer]): [generation] and [discarded] when [known]
     * (`null` and empty for none named), nothing when the pointer's fields were not read. A generation a reset discarded
     * is neither taken up as an orphaned generation nor left without that reset's marker.
     */
    class PointerReplaced private constructor(
        val known: Boolean,
        val generation: String?,
        val discarded: List<SyncPointer.Discard>,
    ) {
        companion object {
            /** The pointer's fields were not read. */
            val NOT_KNOWN = PointerReplaced(known = false, generation = null, discarded = emptyList())

            /** The pointer's `"replaced"` names [generation] (`null`: none), and its `"discarded"` lists [discarded]. */
            fun of(generation: String?, discarded: List<SyncPointer.Discard> = emptyList()) =
                PointerReplaced(known = true, generation = generation, discarded = discarded)
        }
    }

    /**
     * The **counted** receipt markers [entries] (a listing of the whole folder) shows ([receiptMarkerName]), by the
     * generation each retires: those whose `<into>` is [currentGeneration], the generation the pointer this sync read
     * names. Only that shows that what the orphaned generation held reached a generation the devices receive from. A
     * receipt naming any other generation does not: that generation may have been discarded by a reset, with what was
     * sent into it, and no marker reliably tells that apart from a generation left after a receive — a reset's marker
     * can fail, and a device rejoining with its pointer revision unknown places the fixed form on a generation it leaves
     * without receiving. So such a receipt neither retires the orphaned generation nor keeps it from being taken up
     * again: once the pointer names another generation, the devices take the orphaned generation up again and place
     * receipts naming the new one. A counted receipt accounts only for the files its body names ([receiptCoverage]).
     */
    fun countedReceipts(entries: List<CloudFileEntry>, currentGeneration: String): Map<String, Set<String>> {
        val counted = mutableMapOf<String, MutableSet<String>>()
        for (entry in entries) {
            val receipt = SyncFileNames.receiptMarker(entry.name) ?: continue
            if (receipt.into == currentGeneration) counted.getOrPut(receipt.generation) { mutableSetOf() } += entry.name
        }
        return counted
    }

    /** What the counted receipt markers of a listing account for ([receiptCoverage]). */
    class ReceiptCoverage(
        /** The generations whose every listed transport file a counted receipt names. */
        val covered: Set<String>,
        /** The generations not covered as far as known, a counted receipt of which could not be read this time. */
        val unknown: Set<String>,
    ) {
        companion object {
            val NONE = ReceiptCoverage(emptySet(), emptySet())
        }
    }

    /**
     * Which generations [counted] ([countedReceipts]) accounts for by [entries]: a generation is **covered** when every
     * transport file the listing shows of it is named by the body of one of its counted receipts ([bodies], by marker
     * name: the files its body names, an empty set for a body that cannot be trusted, `null` — or no entry — for one that
     * could not be read this time). A receipt accounts only for the files its writer received: one a listing did not
     * show it yet — Google Drive's or OneDrive's listing lagging — is in no receipt, so a device that lists it takes the
     * generation up and receives it. A generation not covered by the bodies read, with a counted receipt not read, is
     * **unknown**: neither covered nor taken up this time.
     */
    fun receiptCoverage(
        entries: List<CloudFileEntry>,
        counted: Map<String, Set<String>>,
        bodies: Map<String, Set<String>?>,
    ): ReceiptCoverage {
        if (counted.isEmpty()) return ReceiptCoverage.NONE
        val listed = mutableMapOf<String, MutableSet<String>>()
        for (entry in entries) {
            val name = TransportFileName.parse(entry.name) ?: continue
            if (name.generation in counted) listed.getOrPut(name.generation) { mutableSetOf() } += entry.name
        }
        val covered = mutableSetOf<String>()
        val unknown = mutableSetOf<String>()
        for ((generation, receipts) in counted) {
            val named = receipts.flatMapTo(mutableSetOf()) { bodies[it].orEmpty() }
            when {
                listed[generation].orEmpty().all { it in named } -> covered += generation
                receipts.any { bodies[it] == null } -> unknown += generation
            }
        }
        return ReceiptCoverage(covered, unknown)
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
        entries.any { markerGeneration(it.name) == generation || SyncFileNames.receiptMarker(it.name)?.generation == generation }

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
     * of transport format 4 or later goes only from a generation with a marker of this build's form, or one in [covered]
     * — the counted receipt markers name every listed file of it ([receiptCoverage]) — ([generationMayGo]); an earlier
     * build's file goes from one with a retirement marker of any form, as it always has, or one in [covered]. A receipt
     * marker that does not count (naming a generation the pointer no longer names, which a reset may have discarded with
     * what was sent into it) lets no file go, of any format.
     */
    fun deletable(
        entries: List<CloudFileEntry>,
        currentGeneration: String,
        pointerRev: String?,
        limit: Int = KS_STALE_DELETE_MAX_PER_SYNC,
        after: String? = null,
        keep: Set<String> = emptySet(),
        covered: Set<String> = emptySet(),
    ): List<String> {
        if (hasDuplicatePointer(entries)) return emptyList()
        val retired = retiredGenerations(entries, currentGeneration, pointerRev, covered).filterKeys { it !in keep }
        // A receipt marker that does not count is no retirement, whatever the format of the files it names.
        val retiredByMarker = entries.mapNotNullTo(mutableSetOf()) { markerGeneration(it.name) }
        fun goes(entry: CloudFileEntry): Boolean {
            val transport = TransportFileName.parseAny(entry.name)
            return if (transport != null) {
                val markedByThisBuild = retired[transport.generation] ?: return false
                markedByThisBuild ||
                    (transport.hash.length == TRANSPORT_HASH_HEX_DIGITS_EARLIER && transport.generation in retiredByMarker)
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
     * retirement marker of this build's form ([markerName]) or is in [covered] ([receiptCoverage]), and is not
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
        covered: Set<String> = emptySet(),
    ): Boolean = retiredGenerations(entries, currentGeneration, pointerRev, covered)[generation] == true

    /**
     * The generations whose files may go by their markers' and the pointer's age ([generationMayGo]'s rule, with a
     * marker of any form, receipt markers included), each with whether one of its markers is of this build's form or it
     * is in [covered] ([receiptCoverage]).
     */
    private fun retiredGenerations(
        entries: List<CloudFileEntry>,
        currentGeneration: String,
        pointerRev: String?,
        covered: Set<String>,
    ): Map<String, Boolean> {
        if (hasDuplicatePointer(entries) || !pointerSettled(entries, pointerRev)) return emptyMap()
        val markedByThisBuild = covered.toMutableSet()
        entries.filter { SyncFileNames.isCurrentFormMarker(it.name) }.mapNotNullTo(markedByThisBuild) { markedGeneration(it.name) }
        return newestMarkerAges(entries).filter { (generation, age) -> generation != currentGeneration && isOld(age) }
            .mapValues { (generation, _) -> generation in markedByThisBuild }
    }

    /**
     * Whether [entries] shows [generation] retired, by its newest marker of any form (receipt markers included), at least
     * [KS_STALE_GENERATION_GRACE_MS] ago by the server's clock — so that its files may have been deleted already, even if
     * the pointer names it again. Unlike [generationMayGo] it says nothing about deleting them now.
     */
    fun retiredForGracePeriod(entries: List<CloudFileEntry>, generation: String): Boolean = isOld(newestMarkerAges(entries)[generation])

    /** The generation the marker [name], of any form (receipt markers included), is for. */
    private fun markedGeneration(name: String): String? = markerGeneration(name) ?: SyncFileNames.receiptMarker(name)?.generation

    /** Per generation with a marker, the age of its newest one by the server's clock; `null` when any one's is unknown. */
    private fun newestMarkerAges(entries: List<CloudFileEntry>): Map<String, Long?> {
        // A generation can carry several markers — one per reset that replaced it, and Drive may list a name
        // twice: the newest (the smallest age) dates the retirement. One of unknown age could be the newest, so
        // the generation waits for a listing that shows every age.
        val markerAges = mutableMapOf<String, Long?>()
        for (entry in entries) {
            val generation = markedGeneration(entry.name) ?: continue
            val age = entry.serverAgeMillis
            markerAges[generation] = if (generation in markerAges) {
                val known = markerAges[generation]
                if (known == null || age == null) null else minOf(known, age)
            } else {
                age
            }
        }
        return markerAges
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
