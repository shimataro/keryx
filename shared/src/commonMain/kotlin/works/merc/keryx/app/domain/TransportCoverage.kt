package works.merc.keryx.app.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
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
fun listedCopiesOldEnough(copies: Collection<CloudFileEntry>, grace: Long = KS_DELTA_GRACE_MS): Boolean =
    copies.isNotEmpty() && copies.all { (it.serverAgeMillis ?: return false) >= grace }

/**
 * What a base covers — its `ks_vector` with each device's chain, its explicit `ks_covered` names (forks marked), its
 * `ks_seen` copies, its checkpoints and its creation time — as read from a validated base file. See "Transport schema"
 * and "Bases and Garbage Collection" in `docs/sync-architecture.md`.
 *
 * A base covers a delta `(device, seq)` either **explicitly** (its name is in [covered]) or **by its vector**
 * (`seq <= vector[device]`). The vector vouches only for the copies on its chain ([TransportChain]), so:
 *
 * - a delta the listing in hand shows ([ServerSeen.Listed]) is implied only if this base folded that very copy — its
 *   name is one of [seen]'s — and, as before, only if it was created at or before [vectorCutoff] and its server-side
 *   modification time is known and at or before that cutoff too;
 * - a delta the listing does not show ([ServerSeen.Unlisted]) — gone, or one a base names — is judged by the
 *   device-time rule alone, and is implied only while [covered] names no copy of its `(device, seq)` (a fork among
 *   them): a `(device, seq)` with a copy off the chain is vouched for by name only.
 *
 * A base this build folds is dated by the earlier of the server's time of the listing it folded from
 * ([listingServerNow]) and the folding device's clock. Coverage by name is unaffected.
 */
@Serializable
data class BaseCoverage(
    val name: String,
    val vector: Map<String, Long>,
    /** Per device of [vector], its head's chain ([TransportChain.UNKNOWN] for a base migrated from version 3). */
    val chains: Map<String, String>,
    /** Explicitly covered delta names, each with its creation time (`null` when unknown); [forks] among them. */
    val covered: Map<String, Long?>,
    /** The names of [covered] that are forks: copies at a `seq` the vector reaches that are not on its chain. */
    val forks: Set<String>,
    /** The copies on the chains that the fold's listing showed, with the chain after each. */
    val seen: Set<SeenCopy>,
    /** The heads of the listed bases this base folded (and the losing heads of lineages it met). */
    val checkpoints: Set<VectorHead>,
    val createdAt: Long,
    /**
     * The transport format its `ks_meta` names, as read from the file; `null` for a coverage recorded before it was
     * kept (it is then not known, and a sync in a generation of the current format reads the file again).
     */
    val format: Long? = null,
    /** The segments it names (`ks_part`), each with its size in the cloud: part of the base as if it held their rows. */
    val parts: Map<String, Long> = emptyMap(),
    /** The body files its articles have their texts in (`ks_body_file`), each with its size in the cloud, 0 when unknown. */
    val bodyFiles: Map<String, Long> = emptyMap(),
    /**
     * Whether this base vouches only by its name and its [covered] names, its vector dropped ([byNameOnly]): a base of
     * an earlier transport format met in a generation of the current one. Never stored: set again as it is loaded.
     */
    @Transient val nameOnly: Boolean = false,
) {
    /** Whether the file is of a transport format before [TransportSchema.FIRST_CHAINED_VERSION] (its vector has no chain). */
    val earlierFormat: Boolean get() = format != null && format < TransportSchema.FIRST_CHAINED_VERSION

    /**
     * This base as one met in a generation of the current transport format while being of an earlier one ([nameOnly]):
     * an earlier build sent it there (see "Moving from transport format 3" in `docs/sync-architecture.md`). Its rows are
     * received whole by its name, but its vector — which no chain ties to the copies it folded — vouches for nothing:
     * no delta is taken as received, no cursor moves, and no fold or garbage collection counts it.
     */
    fun byNameOnly(): BaseCoverage = copy(vector = emptyMap(), chains = emptyMap(), nameOnly = true)


    /** The parsed [name] (bases are only ever recorded under a name that parsed). */
    val fileName: TransportFileName get() = checkNotNull(TransportFileName.parse(name)) { "Malformed base name" }

    /**
     * The latest creation time of a delta the vector may imply: [KS_DELTA_GRACE_MS] before this base
     * was created, the same cutoff [works.merc.keryx.app.platform.TransportFiles.finalizeBase] extends
     * the vector by.
     */
    val vectorCutoff: Long get() = createdAt - KS_DELTA_GRACE_MS

    /** The `(device, seq)` pairs named explicitly by [covered] (forks included). */
    private val explicitSeqs: Set<Pair<String, Long>> by lazy {
        covered.keys.mapNotNullTo(mutableSetOf()) { TransportFileName.parse(it)?.let { n -> n.device to n.number } }
    }

    /** The names of [seen]. */
    private val seenNames: Set<String> by lazy { seen.mapTo(mutableSetOf()) { it.name } }

    /** Each device's head: its [vector] component with its chain. */
    val heads: Set<VectorHead> by lazy {
        vector.mapTo(mutableSetOf()) { (device, seq) -> VectorHead(device, seq, chains[device] ?: TransportChain.UNKNOWN) }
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
     * coverage by name (see the class KDoc): never while [covered] names a copy of its `(device, seq)` (a fork beside
     * it, or a copy the vector could not imply), and then a listed delta only by its name in [BaseCoverage.seen].
     */
    fun impliesByVector(delta: TransportFileName, seen: ServerSeen): Boolean {
        if (delta.kind != TransportFileKind.DELTA) return false
        if (delta.number > (vector[delta.device] ?: 0L) || delta.createdAt > vectorCutoff) return false
        if ((delta.device to delta.number) in explicitSeqs) return false
        return when (seen) {
            ServerSeen.Unlisted -> true
            is ServerSeen.Listed -> delta.fileName in seenNames && seen.modified != null && seen.modified <= vectorCutoff
        }
    }

    /**
     * Whether this base lets garbage collection delete [delta], which the listing in hand shows as [seen]: its vector
     * implies it ([impliesByVector]) — for a listed delta, so this base folded that very copy ([BaseCoverage.seen]) —
     * and it was created, by the time in its name, at or before [cutoff].
     *
     * A delta this base only names ([covered], forks included) is never collectable through it. It goes once a later
     * fold, listing it, puts it on its chain and the delta is old: that same garbage collection, the delta still listed,
     * lets the later base dominate the one naming it first. Both copies of a clone's duplicate `(device, seq)` stay
     * named — the one on the chain beside its fork — and are never deleted.
     */
    fun coveredBefore(delta: TransportFileName, seen: ServerSeen, cutoff: Long): Boolean =
        impliesByVector(delta, seen) && delta.createdAt <= cutoff

    /**
     * Whether this base holds the changes of [delta], a file the listing in hand does not show; [others] are the other copies
     * of its `(device, seq)` this device knows of, listed or not (a cloned database writes such copies, each with changes of its own).
     * A base naming the file does. One whose vector alone reaches it does, unless the copy the vector stands for is known to
     * be, or may be, another: one it names on its chain, or one of [others] it does not name as a fork. A
     * listed one too: a base names it on its chain only if the fold's own listing showed it, and that can have missed it.
     */
    fun holds(delta: TransportFileName, others: Set<String>): Boolean {
        if (names(delta.fileName)) return true
        if (delta.number > (vector[delta.device] ?: 0L)) return false
        fun isOther(name: String) = name != delta.fileName &&
            TransportFileName.parse(name)?.let { it.device == delta.device && it.number == delta.number } == true
        return (covered.keys + seenNames - forks).none(::isOther) && (others - forks).none(::isOther)
    }

    /** Whether this base names the delta file [name] as one it folded, which alone proves that it did. */
    fun names(name: String): Boolean = name in covered || name in seenNames

    /** Whether this base covers `(device, seq)` by any delta — for the receiving cursor and gaps. */
    fun coversSeq(device: String, seq: Long): Boolean =
        seq <= (vector[device] ?: 0L) || (device to seq) in explicitSeqs

    /**
     * Whether this base strictly dominates [other]: created no earlier (so its [vectorCutoff] is no
     * earlier either), every component of its vector at least as high, every delta [other] names explicitly covered
     * here too, and then either more coverage, or — for equal coverage — a later creation, or — for an equal creation
     * time too — a greater name. The tie-breaks make domination a strict order, so two devices can
     * never delete each other's bases.
     *
     * On top of that, the chains must show that this base folded every copy [other] did:
     *
     * - each of [other]'s heads is this base's head for that device, one of its [checkpoints] (a base it folded) or a
     *   chain value one of its [seen] copies records;
     * - every fork [other] names is a fork or a `ks_seen` copy here;
     * - every `ks_seen` copy of [other]'s that the listing in hand shows is a `ks_seen` copy or a fork here.
     *
     * These only narrow the relation, so it stays irreflexive, asymmetric and acyclic. A head whose chain is
     * [TransportChain.UNKNOWN] (a migrated version-3 base) is never matched, so such a base is never dominated.
     *
     * [seen] tells what the listing in hand shows of a delta, for every [covers] check made here.
     */
    fun dominates(other: BaseCoverage, seen: (TransportFileName) -> ServerSeen): Boolean {
        if (other.name == name) return false
        if (createdAt < other.createdAt) return false
        if (other.vector.any { (device, seq) -> (vector[device] ?: 0L) < seq }) return false
        if (other.heads.any { !knowsHead(it) }) return false
        if (other.forks.any { it !in forks && it !in seenNames }) return false
        if (other.seen.any { copy ->
                val parsed = TransportFileName.parse(copy.name)
                parsed != null && seen(parsed) is ServerSeen.Listed && copy.name !in seenNames && copy.name !in forks
            }
        ) {
            return false
        }
        val otherNames = other.covered.keys.mapNotNull(TransportFileName::parse)
        // Clone duplicates [other] lists must be listed here too: a vector cannot vouch for which copy
        // of a (device, seq) it folded.
        val duplicated = otherNames.groupBy { it.device to it.number }.filterValues { it.size > 1 }.values.flatten().toSet()
        if (otherNames.any { if (it in duplicated) it.fileName !in covered else !covers(it, seen(it)) }) return false
        // No check that a (device, seq) this base names leaves the copy [other]'s vector implies there without a
        // cover, as transport format 3 needed: this base knows [other]'s head for that device, so the copy is on its
        // own chain and its change in this base. Without a cover it is downloaded once more, never lost.
        val strictlyMore = vector.any { (device, seq) -> seq > (other.vector[device] ?: 0L) } ||
            covered.keys.mapNotNull(TransportFileName::parse).any { !other.covers(it, seen(it)) }
        return strictlyMore || createdAt > other.createdAt || name > other.name
    }

    /**
     * The deltas shown to be on this base's chains, following on from the heads of [other], which it has folded: a chain value
     * names every copy before it, so where the names both bases know, put on [other]'s chain one after the other, give a
     * value this base knows ([knowsHead]), it folded those very copies.
     */
    fun chainsThrough(other: BaseCoverage): Set<String> {
        val next = (other.covered.keys + covered.keys + seenNames).mapNotNull(TransportFileName::parse)
            .filter { it.kind == TransportFileKind.DELTA }.groupBy { it.device to it.number }
        val shown = mutableSetOf<String>()
        for (device in next.keys.mapTo(mutableSetOf()) { it.first }) {
            var ends = listOf((other.heads.find { it.device == device } ?: VectorHead(device, 0, TransportChain.origin(device))) to emptyList<String>())
            // Several copies of a number, a cloned database's, are each tried: all but one on this base's chain lead nowhere.
            while (ends.isNotEmpty() && ends.size <= MAX_CHAINS_TRIED) {
                ends = ends.flatMap { (head, path) ->
                    next[device to head.seq + 1].orEmpty().map { copy ->
                        VectorHead(device, head.seq + 1, TransportChain.next(head.chain, copy.fileName)) to path + copy.fileName
                    }
                }
                ends.filter { (head, _) -> knowsHead(head) }.forEach { (_, path) -> shown += path }
            }
        }
        return shown
    }

    /**
     * Whether this base folded every copy on the chain up to [head], its chain known: [head] is its head for its device,
     * one of its [checkpoints] (a base it folded), or a value one of its [seen] copies records (its chain passed
     * through it) — [CoverageState.knows].
     */
    private fun knowsHead(head: VectorHead): Boolean =
        head.chain != TransportChain.UNKNOWN &&
            (head in heads || head in checkpoints || seen.any { it.device == head.device && it.seq == head.seq && it.chain == head.chain })
}

/** The most chains [BaseCoverage.chainsThrough] follows at once; past it, what they would show is left unshown. */
private const val MAX_CHAINS_TRIED = 16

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
 * @property full whether it carries what this device held when it joined (`sync_capture.full_pending`), and so may wait for a network
 * that allows bulk transfers.
 * @property bodyFilesSeenAt when the listing was made that showed the body files the file names, by this device's clock; the
 * file's creation where the record does not say (one an earlier version left, which names none).
 */
data class SendAttempt(
    val number: Long,
    val name: TransportFileName,
    val highWaterSeq: Long?,
    val full: Boolean,
    val bodyFilesSeenAt: Long = name.createdAt,
) {
    fun encode(): String = "$number|${name.fileName}|${highWaterSeq ?: ""}|${if (full) 1 else 0}|$bodyFilesSeenAt"

    companion object {
        /** Parses [text], or `null` for anything malformed (treated as no attempt). */
        fun decode(text: String?): SendAttempt? {
            val parts = text?.split('|') ?: return null
            if (parts.size !in 4..5) return null
            val number = parts[0].toLongOrNull() ?: return null
            val name = TransportFileName.parse(parts[1]) ?: return null
            if (name.number != number) return null
            val s = if (parts[2].isEmpty()) null else parts[2].toLongOrNull() ?: return null
            val full = when (parts[3]) {
                "1" -> true
                "0" -> false
                else -> return null
            }
            if (parts.size == 4) return SendAttempt(number, name, s, full)
            return SendAttempt(number, name, s, full, parts[4].toLongOrNull() ?: return null)
        }
    }
}
