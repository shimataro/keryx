package works.merc.keryx.app.domain

import kotlinx.serialization.Serializable
import works.merc.keryx.app.core.KS_DELTA_GRACE_MS
import works.merc.keryx.app.platform.Sha256

/**
 * The head of one device's chain in a base (a `ks_vector` row of transport version 4, or a `ks_checkpoint` row): the
 * highest [seq] the base folded a copy of, and [chain], the hash naming the exact copies it folded at `1..seq`
 * ([TransportChain]).
 */
@Serializable
data class VectorHead(val device: String, val seq: Long, val chain: String)

/**
 * A `ks_seen` row: a copy [name] at [seq] of [device] on a chain a base folded, with [chain] the chain's value right
 * after it.
 */
@Serializable
data class SeenCopy(val device: String, val seq: Long, val name: String, val chain: String)

/** A `ks_covered` row's values: the delta's creation time (`null` when unknown) and whether it is a fork. */
data class CoveredName(val createdAt: Long?, val fork: Boolean)

/**
 * Chained vectors (transport version 4, "Transport schema" in `docs/sync-architecture.md`).
 *
 * A base's vector says, per device, not "every file of `1..seq` is folded" — two files can share a `(device, seq)`
 * when a database was cloned, and a vector cannot tell which of them a fold saw — but "the copies on this chain are
 * folded", the chain naming each copy by its file name: `chain_0 = H(device)`, `chain_s = H(chain_{s-1} ‖ name_s)`,
 * H being SHA-256 (hex). A base whose own number is that device's (the full send uploaded as a base,
 * `b-<dev>-1`) cannot put its own name in, since that name carries the hash of the file, chain included; its entry is
 * `H(chain_{n-1} ‖ <its name without the hash> ‖ <a random UUID>)` instead, unique to that file.
 *
 * [UNKNOWN] (the empty string) is the chain of a base migrated from version 3: it never equals another chain, itself
 * included, so such a base is never taken to share a lineage with another, and is never folded into a current base.
 */
object TransportChain {
    /** The chain of a head nothing is known of (a migrated version-3 base). Never matches. */
    const val UNKNOWN: String = ""

    private val HEX64 = Regex("^[0-9a-f]{64}$")

    /** Whether [value] is a well-formed chain value (64 lowercase hex digits). */
    fun isChain(value: String): Boolean = HEX64.matches(value)

    /** `chain_0` of [device]. */
    fun origin(device: String): String = hash(device)

    /** The chain after [previous] once the copy [name] is folded at the next `seq`. */
    fun next(previous: String, name: String): String = hash(previous + name)

    /**
     * The chain entry of a base at its own device's number: [previous] (`chain_{n-1}`), its name without the hash
     * ([TransportMeta.namePrefix]) and [nonce], a random UUID its writer makes.
     */
    fun ownEntry(previous: String, namePrefix: String, nonce: String): String = hash(previous + namePrefix + nonce)

    /** Whether two chain values name the same sequence of copies: equal and known. */
    fun same(a: String, b: String): Boolean = a != UNKNOWN && a == b

    private fun hash(text: String): String =
        Sha256.digest(text.encodeToByteArray()).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}

/**
 * The coverage tables of a base being folded (`ks_vector`, `ks_covered`, `ks_seen`, `ks_checkpoint`), in memory —
 * what [works.merc.keryx.app.platform.TransportFiles.fold] combines input by input ([combine]) and
 * [works.merc.keryx.app.platform.TransportFiles.finalizeBase] completes ([finalize]).
 */
data class CoverageState(
    val heads: Map<String, VectorHead>,
    val covered: Map<String, CoveredName>,
    val seen: Set<SeenCopy>,
    val checkpoints: Set<VectorHead>,
) {
    /**
     * Whether this base has folded every copy on the chain up to [head]: [head] is its own head, one of its checkpoints
     * (a base it folded), or a value one of its `ks_seen` rows records (its chain passed through it). An [UNKNOWN] chain
     * is never known.
     */
    fun knows(head: VectorHead): Boolean {
        if (head.chain == TransportChain.UNKNOWN) return false
        if (heads[head.device] == head) return true
        if (head in checkpoints) return true
        return seen.any { it.device == head.device && it.seq == head.seq && it.chain == head.chain }
    }

    /**
     * This state with [src] — another input base's coverage — folded in (design step 5 of the transport v4 change; see
     * "Bases and Garbage Collection"). Per device:
     *
     * - when either head is known to the other side ([knows]: its head, a checkpoint or a `ks_seen` value), the two
     *   are one lineage, and the longer is the head;
     * - otherwise they forked (two copies of one `(device, seq)` a cloned database wrote, or a fold that met only one of
     *   them): the higher `seq` is the head, for an equal one the greater chain, so every device decides alike. The
     *   other head becomes a checkpoint, and the other side's `ks_seen` rows of that device that the winning side does
     *   not know ([knows]: the same `(device, seq, chain)`) become forks in `ks_covered` — named for good, so no copy
     *   off the winning chain is ever taken as implied.
     *
     * `ks_covered` is a union (the earliest known creation time, a fork if either side says so), and so are `ks_seen`
     * (less the rows turned into forks) and the checkpoints.
     */
    fun combine(src: CoverageState): CoverageState {
        val heads = heads.toMutableMap()
        val seen = (seen + src.seen).toMutableSet()
        val covered = covered.toMutableMap()
        for ((name, value) in src.covered) covered[name] = covered[name]?.let { unionOf(it, value) } ?: value
        val checkpoints = (checkpoints + src.checkpoints).toMutableSet()
        for ((device, theirs) in src.heads) {
            val ours = this.heads[device]
            when {
                ours == null -> heads[device] = theirs
                knows(theirs) -> Unit
                src.knows(ours) -> heads[device] = theirs
                else -> {
                    val theyWin = theirs.seq > ours.seq || (theirs.seq == ours.seq && theirs.chain > ours.chain)
                    val (winner, loser) = if (theyWin) src to this else this to src
                    val losingHead = if (theyWin) ours else theirs
                    heads[device] = if (theyWin) theirs else ours
                    if (losingHead.chain != TransportChain.UNKNOWN) checkpoints += losingHead
                    for (row in loser.seen.filter { it.device == device }) {
                        if (winner.knows(VectorHead(device, row.seq, row.chain))) continue
                        seen -= row
                        val fork = CoveredName(TransportFileName.parse(row.name)?.createdAt, fork = true)
                        covered[row.name] = covered[row.name]?.let { unionOf(it, fork) } ?: fork
                    }
                }
            }
        }
        return CoverageState(heads, covered, seen, checkpoints)
    }

    /**
     * Completes a base created at [createdAt] once every input is folded:
     *
     * - per device, the head moves over the covered names (not forks) that continue it, each copy only if created at
     *   or before the impliable cutoff ([KS_DELTA_GRACE_MS] before [createdAt]) by its known creation time and — for a
     *   delta the fold's listing showed — by its known server-side modification time ([serverModified]; a name absent
     *   from it is not listed, and judged by the creation time alone); of several such copies of one `seq`, the
     *   smallest name. Each copy taken goes to `ks_seen` with the chain after it, and leaves `ks_covered` unless another
     *   copy of its `(device, seq)` is named there too. A head whose chain is [UNKNOWN] does not move;
     * - every other covered name at a `seq` its device's head reaches is a fork unless `ks_seen` holds it (then it is
     *   dropped once old enough, as above, and no other copy of its `(device, seq)` is named);
     * - beside every fork, the listed `ks_seen` copy at its `(device, seq)` is named too, since a named seq is implied
     *   for no copy;
     * - `ks_seen` keeps only the names the fold's listing showed, so it stays as large as the listing at most;
     * - the checkpoints keep only the heads of the bases the fold's listing showed ([listedHeads]; `null` keeps every
     *   one), since only a listed base needs replacing.
     */
    fun finalize(createdAt: Long, serverModified: Map<String, Long?>, listedHeads: Set<VectorHead>?): CoverageState {
        val cutoff = createdAt - KS_DELTA_GRACE_MS
        fun oldByServer(name: String): Boolean = name !in serverModified || serverModified[name]?.let { it <= cutoff } == true
        fun impliable(name: String, value: CoveredName): Boolean =
            !value.fork && (value.createdAt ?: Long.MAX_VALUE) <= cutoff && oldByServer(name)

        val heads = heads.toMutableMap()
        val covered = covered.toMutableMap()
        val seen = seen.toMutableSet()
        val parsed = covered.keys.mapNotNull { name -> TransportFileName.parse(name)?.takeIf { it.kind == TransportFileKind.DELTA } }
        val copies = parsed.groupBy { it.device to it.number }
        for (device in (heads.keys + parsed.map { it.device }).sorted()) {
            var head = heads[device] ?: VectorHead(device, 0L, TransportChain.origin(device))
            if (head.chain == TransportChain.UNKNOWN) continue
            while (true) {
                val group = copies[device to head.seq + 1].orEmpty()
                val chosen = group.filter { name -> covered[name.fileName]?.let { impliable(name.fileName, it) } == true }
                    .minByOrNull { it.fileName } ?: break
                head = VectorHead(device, head.seq + 1, TransportChain.next(head.chain, chosen.fileName))
                seen += SeenCopy(device, head.seq, chosen.fileName, head.chain)
                if (group.size == 1) covered.remove(chosen.fileName)
            }
            if (head.seq > 0) heads[device] = head
        }
        val seenNames = seen.mapTo(mutableSetOf()) { it.name }
        for (name in parsed) {
            val value = covered[name.fileName] ?: continue
            if (value.fork || name.number > (heads[name.device]?.seq ?: 0L)) continue
            if (name.fileName in seenNames) {
                if (copies.getValue(name.device to name.number).size == 1 && impliable(name.fileName, value)) covered.remove(name.fileName)
            } else {
                covered[name.fileName] = value.copy(fork = true)
            }
        }
        // Beside a fork, the copy on the chain at that (device, seq) is named too while it is listed: naming the seq stops
        // the vector implying any copy of it, and without its name the listed copy would be covered by neither rule.
        val forkSeqs = covered.filterValues { it.fork }.keys.mapNotNullTo(mutableSetOf()) { name ->
            TransportFileName.parse(name)?.let { it.device to it.number }
        }
        for (copy in seen) {
            if (copy.name in covered || copy.name !in serverModified || (copy.device to copy.seq) !in forkSeqs) continue
            covered[copy.name] = CoveredName(TransportFileName.parse(copy.name)?.createdAt, fork = false)
        }
        return CoverageState(
            heads = heads,
            covered = covered,
            seen = seen.filterTo(mutableSetOf()) { it.name in serverModified },
            checkpoints = if (listedHeads == null) checkpoints else checkpoints.filterTo(mutableSetOf()) { it in listedHeads },
        )
    }

    /**
     * Moves every head over the covered names (not forks) that continue it, whatever their age, keeping the names in
     * `ks_covered` — the immediate extension of [works.merc.keryx.app.platform.TransportFiles.fold]'s `extendVector`.
     * Of several copies of one `seq`, the smallest name; a head whose chain is [UNKNOWN] does not move.
     */
    fun extendImmediately(): CoverageState {
        val heads = heads.toMutableMap()
        val seen = seen.toMutableSet()
        val parsed = covered.filterValues { !it.fork }.keys
            .mapNotNull { name -> TransportFileName.parse(name)?.takeIf { it.kind == TransportFileKind.DELTA } }
        val copies = parsed.groupBy { it.device to it.number }
        for (device in parsed.map { it.device }.distinct().sorted()) {
            var head = heads[device] ?: VectorHead(device, 0L, TransportChain.origin(device))
            if (head.chain == TransportChain.UNKNOWN) continue
            while (true) {
                val chosen = copies[device to head.seq + 1]?.minByOrNull { it.fileName } ?: break
                head = VectorHead(device, head.seq + 1, TransportChain.next(head.chain, chosen.fileName))
                seen += SeenCopy(device, head.seq, chosen.fileName, head.chain)
            }
            if (head.seq > 0) heads[device] = head
        }
        return copy(heads = heads, seen = seen)
    }

    companion object {
        val EMPTY = CoverageState(emptyMap(), emptyMap(), emptySet(), emptySet())

        /** Two `ks_covered` values of one name: the earliest known creation time, a fork if either is one. */
        fun unionOf(a: CoveredName, b: CoveredName): CoveredName = CoveredName(
            createdAt = when {
                a.createdAt == null -> b.createdAt
                b.createdAt == null -> a.createdAt
                else -> minOf(a.createdAt, b.createdAt)
            },
            fork = a.fork || b.fork,
        )
    }
}
