package works.merc.keryx.app.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Why this device takes what it has merged to be in the cloud still, persisted in `sync_state.ks_merged_evidence`. That a base's
 * vector reaches a delta's number is no evidence: of two copies of one number, which a cloned database writes, it may have
 * folded the other. See "Changes that may be in no file any more" in `docs/sync-architecture.md`.
 *
 * @property bases the bases this device has merged, and those that name a delta it has merged, each until one is known to
 *   have folded it.
 * @property settled the merged deltas one of [bases] named that are still in `sync_applied` or `ks_unlisted_deltas`: once a
 *   base is replaced, nothing names them any more, though the base replacing it holds them.
 * @property broken whether an earlier record could not be read, so that what it vouched for is not known.
 */
@Serializable
data class MergedEvidence(
    val bases: List<BaseCoverage> = emptyList(),
    val settled: Set<String> = emptySet(),
    val broken: Boolean = false,
) {
    /** This record with [added], bases merged (or sent) whole. */
    fun plus(added: Collection<BaseCoverage>): MergedEvidence =
        copy(bases = (bases + added.map { it.copy(bodyFiles = emptyMap()) }).distinctBy { it.name })

    /**
     * This record once a listing shows the bases [whole], each with all its segments and its coverage known: those naming one of
     * [merged] join it and settle that delta, and a base gives way to one that [replaces] it, given what the listing shows of
     * a delta, [seen]. One in the record does so too, gone or not: what it folded is as good as itself. So only the latest
     * bases stay, and one gone since is followed over others gone as well.
     */
    fun follow(whole: Collection<BaseCoverage>, merged: Set<String>, seen: (TransportFileName) -> ServerSeen): MergedEvidence {
        val open = merged.filterTo(mutableSetOf()) { name -> name !in settled && bases.none { it.names(name) } }
        val named = open.filterTo(mutableSetOf()) { name -> whole.any { it.names(name) } }
        val held = plus(whole.filter { base -> named.any(base::names) })
        val candidates = (whole + held.bases).distinctBy { it.name }
        // Ends: what replaces a base is greater in a strict order ([BaseCoverage.dominates]).
        fun latest(base: BaseCoverage): BaseCoverage = candidates.firstOrNull { it.replaces(base, seen) }?.let(::latest) ?: base
        return copy(bases = emptyList(), settled = settled + (merged - open) + named).plus(held.bases.map(::latest))
    }

    /**
     * This record once this device itself has folded the bases [inputs] into [base], which therefore holds them whatever its
     * coverage shows; what those named of [merged] is settled by it.
     */
    fun folded(base: BaseCoverage, inputs: Set<String>, merged: Set<String>): MergedEvidence {
        val (replaced, rest) = bases.partition { it.name in inputs }
        if (replaced.isEmpty()) return this
        return copy(bases = rest, settled = settled + merged.filter { name -> replaced.any { it.names(name) } }).plus(listOf(base))
    }

    /** This record with only what is of [generation]: an earlier version, which does not know it, leaves it behind as it joins another. */
    fun of(generation: String): MergedEvidence = copy(
        bases = bases.filter { it.fileName.generation == generation },
        settled = settled.filterTo(mutableSetOf()) { TransportFileName.parse(it)?.generation == generation },
    )

    /** The names of the [bases] that are gone, given the names of those [present] whole, with nothing known to have folded them. */
    fun gone(present: Set<String>): Set<String> = bases.mapTo(mutableSetOf()) { it.name } - present

    fun encode(): String = json.encodeToString(serializer(), copy(bases = bases.sortedBy { it.name }, settled = settled.sorted().toSet()))

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** Decodes [text]. One that cannot be read is [broken], never empty: that would vouch for everything. */
        fun decode(text: String?): MergedEvidence {
            if (text.isNullOrEmpty()) return MergedEvidence()
            return runCatching { json.decodeFromString(serializer(), text) }.getOrNull()
                ?.takeIf { record -> record.bases.all { TransportFileName.parse(it.name)?.kind == TransportFileKind.BASE } }
                ?: MergedEvidence(broken = true)
        }
    }
}

/**
 * Whether this base has folded [other]. [BaseCoverage.dominates] shows that of what is on [other]'s chains; a delta [other]
 * only names it takes for folded once the vector reaches its number, which proves nothing. So each must be named here too, be on
 * one of [other]'s chains itself, or be shown to be on one of this base's ([BaseCoverage.chainsThrough]).
 */
internal fun BaseCoverage.replaces(other: BaseCoverage, seen: (TransportFileName) -> ServerSeen): Boolean {
    if (!dominates(other, seen)) return false
    val onItsChains = other.seen.mapTo(mutableSetOf()) { it.name }
    val left = other.covered.keys.filterTo(mutableSetOf()) { it !in onItsChains && !names(it) }
    return left.isEmpty() || chainsThrough(other).containsAll(left)
}
