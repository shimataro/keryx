package works.merc.keryx.app.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import works.merc.keryx.app.core.KS_DELTA_GRACE_MS
import works.merc.keryx.app.data.cloud.CloudFileEntry

/**
 * What the listing in hand shows of a delta file, by the server's clock — what [BaseCoverage.covers] needs on
 * top of the file's name to decide whether a base's vector implies it.
 */
sealed interface ServerSeen {
    /**
     * The listing shows the file. [modified] is its server-side modification time
     * ([CloudFileEntry.serverModifiedMillis]); for a name listed more than once (Google Drive can hold two copies
     * of one name) the latest of the copies', and `null` when any copy's is unknown.
     */
    data class Listed(val modified: Long?) : ServerSeen

    /**
     * The listing does not show the file (gone, or not listed yet): only the device-time rules apply, as before
     * server times were taken into account. A name a base still names that has been deleted, or a delta of this
     * device's own already deleted, must stay decidable, or a base would never be dominated and `sync_applied`
     * would never be pruned.
     */
    data object Unlisted : ServerSeen

    companion object {
        /** What [copies] — every listing entry of one name, at least one — show ([Listed]). */
        fun ofCopies(copies: Collection<CloudFileEntry>): Listed {
            require(copies.isNotEmpty()) { "No listed copy" }
            val times = copies.map { it.serverModifiedMillis }
            return Listed(if (times.any { it == null }) null else times.maxOf { checkNotNull(it) })
        }
    }
}

/**
 * The server's time of a listing, from its [entries]: the earliest `serverModifiedMillis + serverAgeMillis` over
 * the entries that carry both (each is its page's HTTP `Date`; of several pages the earliest, which makes a base
 * dated by it imply less, never more). `null` when no entry carries both — the server's time is then unknown.
 */
fun listingServerNow(entries: Collection<CloudFileEntry>): Long? =
    entries.mapNotNull { entry ->
        val modified = entry.serverModifiedMillis ?: return@mapNotNull null
        val age = entry.serverAgeMillis ?: return@mapNotNull null
        modified + age
    }.minOrNull()

/**
 * Whether every listing entry of one name in [copies] is known, by the server's clock, to have been last modified at
 * least [KS_DELTA_GRACE_MS] ago — what garbage collection requires of a delta on top of
 * [BaseCoverage.coveredBefore], and of the base it deletes that delta on the account of. `false` when there is no
 * entry or any entry's age is unknown.
 */
fun listedCopiesOldEnough(copies: Collection<CloudFileEntry>): Boolean =
    copies.isNotEmpty() && copies.all { (it.serverAgeMillis ?: return false) >= KS_DELTA_GRACE_MS }

/**
 * What a base covers — its `ks_vector`, its explicit `ks_covered` names and its creation time — as
 * read from a validated base file. See "Transport schema" and "Bases and Garbage Collection" in
 * `docs/sync-architecture.md`.
 *
 * A base covers a delta `(device, seq)` either **explicitly** (its name is in [covered]) or **by its
 * vector** (`seq <= vector[device]`). The vector implies a delta only if the delta was created at or
 * before [vectorCutoff] — the base folded every delta it implies before that time, so a file of an
 * implied `(device, seq)` created later (a cloned database's duplicate, a send uploaded late) is one
 * it never saw — and only while [covered] names no delta of the same `(device, seq)`: when two files
 * share a `(device, seq)` the base lists every one it folded, so a duplicate it never saw is not implied.
 *
 * On top of those device-time rules, a delta the listing in hand shows ([ServerSeen.Listed]) is implied only if
 * its server-side modification time is known and at or before [vectorCutoff] too. A base this build folds is
 * dated by the earlier of the server's time of the listing it folded from ([listingServerNow]) and the folding
 * device's clock — never later than that clock, so an earlier build, which reads the cutoff by the device-time
 * rules alone, implies no more through it than through a base dated by the clock. With the folding device's clock
 * not behind, that compares two server times and does not depend on the writing device's clock; for a base dated
 * by a device's clock (an older one, or one folded under a clock running behind), it can only make the vector
 * imply less. A delta the listing does not show ([ServerSeen.Unlisted]) is judged by
 * the device-time rules alone. Coverage by name is unaffected.
 */
@Serializable
data class BaseCoverage(
    val name: String,
    val vector: Map<String, Long>,
    /** Explicitly covered delta names, each with its creation time (`null` when unknown). */
    val covered: Map<String, Long?>,
    val createdAt: Long,
) {
    /** The parsed [name] (bases are only ever recorded under a name that parsed). */
    val fileName: TransportFileName get() = checkNotNull(TransportFileName.parse(name)) { "Malformed base name" }

    /**
     * The latest creation time of a delta the vector may imply: [KS_DELTA_GRACE_MS] before this base
     * was created, the same cutoff [works.merc.keryx.app.platform.TransportFiles.finalizeBase] extends
     * the vector by.
     */
    val vectorCutoff: Long get() = createdAt - KS_DELTA_GRACE_MS

    /** The `(device, seq)` pairs named explicitly by [covered]. */
    private val explicitSeqs: Set<Pair<String, Long>> by lazy {
        covered.keys.mapNotNullTo(mutableSetOf()) { TransportFileName.parse(it)?.let { n -> n.device to n.number } }
    }

    /**
     * Whether this base folded [delta], which the listing in hand shows as [seen] (see the class KDoc).
     */
    fun covers(delta: TransportFileName, seen: ServerSeen): Boolean {
        if (delta.kind != TransportFileKind.DELTA) return false
        return delta.fileName in covered || impliesByVector(delta, seen)
    }

    /**
     * Whether this base's vector implies [delta], which the listing in hand shows as [seen] — [covers] without
     * coverage by name (see the class KDoc). Never true for a delta this base names: [covered] naming it, or any
     * copy of its `(device, seq)`, stops the vector implying that `(device, seq)`.
     */
    fun impliesByVector(delta: TransportFileName, seen: ServerSeen): Boolean {
        if (delta.kind != TransportFileKind.DELTA) return false
        val impliedByDeviceTime = delta.number <= (vector[delta.device] ?: 0L) && delta.createdAt <= vectorCutoff &&
            (delta.device to delta.number) !in explicitSeqs
        if (!impliedByDeviceTime) return false
        return when (seen) {
            ServerSeen.Unlisted -> true
            is ServerSeen.Listed -> seen.modified != null && seen.modified <= vectorCutoff
        }
    }

    /**
     * Whether this base lets garbage collection delete [delta], which the listing in hand shows as [seen]: its vector
     * implies it ([impliesByVector]) and it was created, by the time in its name, at or before [cutoff].
     *
     * A delta this base only names ([covered]) is never collectable through it. Once such a delta is deleted, a
     * name no listing shows is judged by the device-time rules ([ServerSeen.Unlisted]) when one base is weighed
     * against another ([dominates]), so an older base whose vector implies it by device time alone — never by the
     * server's — could dominate the one that names it, and the delta's change would be in neither. Left in place, it
     * is deleted once a later fold, listing it, drops its name and extends its vector over it: that same garbage
     * collection, the delta still listed, lets the later base dominate the one naming it by the server-time rule
     * first. The naming base can still stay — its deletion failed, or the later base, dated earlier (folded on a clock
     * running behind), does not dominate it — but the delta goes only on the account of a base whose vector implies it
     * by the server-time rule, which holds its change. Both copies of a clone's duplicate `(device, seq)`, whose names no fold drops, are never deleted.
     */
    fun coveredBefore(delta: TransportFileName, seen: ServerSeen, cutoff: Long): Boolean =
        impliesByVector(delta, seen) && delta.createdAt <= cutoff

    /** Whether this base covers `(device, seq)` by any delta — for the receiving cursor and gaps. */
    fun coversSeq(device: String, seq: Long): Boolean =
        seq <= (vector[device] ?: 0L) || (device to seq) in explicitSeqs

    /**
     * Whether this base strictly dominates [other]: created no earlier (so its [vectorCutoff] is no
     * earlier either, and its vector implies every delta [other]'s does), every component of its vector
     * at least as high, every delta [other] names explicitly covered here too, no `(device, seq)` this
     * base names explicitly that [other]'s vector implies without [other] naming it too, and then
     * either more coverage, or — for equal coverage — a later creation, or — for an equal creation
     * time too — a greater name. The tie-breaks make domination a strict order, so two devices can
     * never delete each other's bases.
     *
     * The named-seq condition exists because [covers] stops letting the vector imply any copy of a
     * `(device, seq)` this base names: the copy [other]'s vector implies there is then not covered
     * here, and deleting [other] could remove that copy's only cover.
     *
     * [seen] tells what the listing in hand shows of a delta, for every [covers] check made here — whether
     * this base covers a delta [other] names, and whether [other] covers one this base names. Both bases'
     * vectors are judged by the same server times, so the server-time condition implies here everything it
     * implies in [other] (whose cutoff is no later).
     */
    fun dominates(other: BaseCoverage, seen: (TransportFileName) -> ServerSeen): Boolean {
        if (other.name == name) return false
        if (createdAt < other.createdAt) return false
        if (other.vector.any { (device, seq) -> (vector[device] ?: 0L) < seq }) return false
        val otherNames = other.covered.keys.mapNotNull(TransportFileName::parse)
        // Clone duplicates [other] lists must be listed here too: a vector cannot vouch for which copy
        // of a (device, seq) it folded.
        val duplicated = otherNames.groupBy { it.device to it.number }.filterValues { it.size > 1 }.values.flatten().toSet()
        if (otherNames.any { if (it in duplicated) it.fileName !in covered else !covers(it, seen(it)) }) return false
        // A (device, seq) this base names is no longer implied here by any other copy (see [covers]),
        // so the copy [other]'s vector implies at that seq would lose its cover.
        if (explicitSeqs.any { (device, seq) ->
                seq <= (other.vector[device] ?: 0L) && (device to seq) !in other.explicitSeqs
            }
        ) {
            return false
        }
        val strictlyMore = vector.any { (device, seq) -> seq > (other.vector[device] ?: 0L) } ||
            covered.keys.mapNotNull(TransportFileName::parse).any { !other.covers(it, seen(it)) }
        return strictlyMore || createdAt > other.createdAt || name > other.name
    }
}

/** The bases this device knows of in its generation, persisted in `sync_state.ks_bases`. */
object SyncBaseCache {
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class Stored(val bases: List<BaseCoverage>)

    /** Decodes [text]; anything unreadable is an empty cache (it is only ever a shortcut). */
    fun decode(text: String?): Map<String, BaseCoverage> {
        if (text.isNullOrEmpty()) return emptyMap()
        return runCatching { json.decodeFromString(Stored.serializer(), text).bases }
            .getOrDefault(emptyList())
            .filter { TransportFileName.parse(it.name)?.kind == TransportFileKind.BASE }
            .associateBy { it.name }
    }

    fun encode(bases: Collection<BaseCoverage>): String =
        json.encodeToString(Stored.serializer(), Stored(bases.sortedBy { it.name }))
}

/**
 * For each of this device's own delta names in `sync_applied` that a listing has shown, what server-side modification
 * time it showed it with, persisted in `sync_state.ks_own_listed`: the latest of the times seen, or `null` once any
 * listing showed a copy of it whose time is unknown — sticky, since step 2's clone detection takes such a name, listed
 * again, as [ServerSeen.Listed] with an unknown time ([ServerSeen.ofCopies]), which a base's vector never implies.
 * Step 6 ([DeltaSync]'s `dropUnlisted`) lets a recorded name leave `sync_applied` only once a known base's vector
 * implies it as [ServerSeen.Listed] at the recorded time, so a copy of the same file listed again later is covered by
 * step 2's clone rule too. A name recorded as `null` is never implied by a vector, and step 6 keeps any name a known
 * base names, so it stays until `sync_applied` is cleared (joining another generation, or disconnecting).
 */
object OwnListedRecord {
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class Stored(val listed: Map<String, Long?>)

    /** Decodes [text]; anything unreadable is an empty record (as [SyncBaseCache.decode]). */
    fun decode(text: String?): Map<String, Long?> {
        if (text.isNullOrEmpty()) return emptyMap()
        return runCatching { json.decodeFromString(Stored.serializer(), text).listed }.getOrDefault(emptyMap())
    }

    fun encode(listed: Map<String, Long?>): String =
        json.encodeToString(Stored.serializer(), Stored(listed.entries.sortedBy { it.key }.associate { it.key to it.value }))

    /**
     * What a record holding [recorded] for a name (`present`: whether it holds the name at all) holds once a listing
     * shows the name's copies as [seen]: `null` if either is unknown, otherwise the later of the two.
     */
    fun merge(present: Boolean, recorded: Long?, seen: ServerSeen.Listed): Long? = when {
        !present -> seen.modified
        recorded == null || seen.modified == null -> null
        else -> maxOf(recorded, seen.modified)
    }
}

/**
 * The send this device recorded before uploading (`sync_state.ks_attempt`) — see step 2 of "Sending".
 *
 * @property highWaterSeq `S`, or `null` when the send covered no outbox entry (a full send from an
 * empty outbox).
 * @property full whether it is the full send that clears `sync_capture.full_pending`.
 */
data class SendAttempt(val number: Long, val name: TransportFileName, val highWaterSeq: Long?, val full: Boolean) {
    fun encode(): String = "$number|${name.fileName}|${highWaterSeq ?: ""}|${if (full) 1 else 0}"

    companion object {
        /** Parses [text], or `null` for anything malformed (treated as no attempt). */
        fun decode(text: String?): SendAttempt? {
            val parts = text?.split('|') ?: return null
            if (parts.size != 4) return null
            val number = parts[0].toLongOrNull() ?: return null
            val name = TransportFileName.parse(parts[1]) ?: return null
            if (name.number != number) return null
            val s = if (parts[2].isEmpty()) null else parts[2].toLongOrNull() ?: return null
            val full = when (parts[3]) {
                "1" -> true
                "0" -> false
                else -> return null
            }
            return SendAttempt(number, name, s, full)
        }
    }
}
