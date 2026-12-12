package works.merc.keryx.app.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import works.merc.keryx.app.core.Log

/**
 * `sync_state.ks_trailing_receive` ([works.merc.keryx.app.core.SYNC_STATE_KS_TRAILING_RECEIVE]): per generation this
 * device left after receiving from it ("Never pointed at again" in `docs/sync-architecture.md`), the names of that
 * generation's transport files it has already seen — merged, covered by a base merged, found gone, or found unusable by
 * a trailing receive (left behind; when the merge itself found the data unusable, every file it fetched). Nothing else is
 * recorded: a file the receive before leaving listed but did not settle stays out, so a trailing receive ([DeltaSync])
 * — which merges every listed file of such a generation whose name is not here — takes it up. A transport file's name
 * carries its device and number, or its content's hash, and its content never changes, so the name alone tells whether
 * it was seen.
 *
 * Beside the seen names it holds, per recorded generation, the names of its files a trailing receive met as a newer
 * transport schema and has not seen yet, each with the transport schema version it was met as ([Record.pending]): such
 * a file keeps the record — and with it the generation's files — until it is seen or found gone, also while a lagging
 * listing omits it, and while it is newer than this build every sync asks the user to update the app ([DeltaSync]). A
 * pending name is never a seen one and always of a recorded generation: [decode] and [encode] drop any other, so
 * recording a name as seen, or removing a generation, drops it from pending too, with its version.
 */
internal object TrailingReceiveRecord {
    private const val TAG = "Sync"
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * [pending] and [pendingVersions] are not encoded when empty (`encodeDefaults` is off), so a record with nothing
     * pending keeps the earlier format. [pendingVersions] (file name → the transport schema version it was met as) sits
     * beside [pending] rather than in it, so a record written before it existed still decodes.
     */
    @Serializable
    private data class Stored(
        val generations: Map<String, List<String>>,
        val pending: Map<String, List<String>> = emptyMap(),
        val pendingVersions: Map<String, Long> = emptyMap(),
    )

    /**
     * The decoded record: per generation, its seen names and the names of its files awaiting an update, each with the
     * transport schema version it was met as.
     */
    data class Record(val seen: Map<String, Set<String>>, val pending: Map<String, Map<String, Long>>)

    /**
     * Decodes [text]: only well-formed generation ids and transport file names of that generation are kept. Anything
     * unreadable (never expected) is no record, which ends the trailing receives — logged.
     */
    fun decode(text: String?): Map<String, Set<String>> = decodeRecord(text).seen

    /**
     * [decode], with the names awaiting an update ([Record.pending]): only those of a recorded generation, of that
     * generation, and not among its seen names are kept. A name recorded with no version (by a build before versions
     * were recorded) is taken as newer than this build ([UNKNOWN_PENDING_VERSION]), as it was when it was met.
     */
    fun decodeRecord(text: String?): Record {
        if (text.isNullOrEmpty()) return Record(emptyMap(), emptyMap())
        val stored = try {
            json.decodeFromString(Stored.serializer(), text)
        } catch (e: Exception) {
            Log.warn(TAG, "Sync: the trailing-receive record is unreadable; dropping it: ${e.message}")
            return Record(emptyMap(), emptyMap())
        }
        val seen = stored.generations
            .filterKeys(TransportFileName::isSyncId)
            .mapValues { (generation, names) -> names.filterTo(mutableSetOf()) { it.isFileOf(generation) } }
        val pending = stored.pending.mapValues { (_, names) ->
            names.associateWith { stored.pendingVersions[it] ?: UNKNOWN_PENDING_VERSION }
        }
        return Record(seen, pendingOf(seen, pending))
    }

    /**
     * Encodes [record] with the names awaiting an update and their versions ([pending], kept as [decodeRecord] keeps them,
     * and left out when none is), or `null` when [record] is empty. Every generation id must be one and every name a transport file name,
     * which is what lets the encoded text be written as an SQL literal ([DeltaSync]'s trailing merge): neither holds a
     * quote.
     */
    fun encode(record: Map<String, Set<String>>, pending: Map<String, Map<String, Long>> = emptyMap()): String? {
        if (record.isEmpty()) return null
        for ((generation, names) in record) {
            require(TransportFileName.isSyncId(generation)) { "Not a generation id" }
            require(names.all { TransportFileName.parse(it) != null }) { "Not a transport file name" }
        }
        for (names in pending.values) {
            require(names.keys.all { TransportFileName.parse(it) != null }) { "Not a transport file name" }
        }
        fun sorted(map: Map<String, Collection<String>>) = map.entries.sortedBy { it.key }.associate { (generation, names) -> generation to names.sorted() }
        val kept = pendingOf(record, pending)
        val versions = kept.values.flatMap { it.entries }.sortedBy { it.key }.associate { it.key to it.value }
        return json.encodeToString(Stored.serializer(), Stored(sorted(record), sorted(kept.mapValues { it.value.keys }), versions))
    }

    /**
     * [pending] kept to the names of a generation in [seen], of that generation, and not seen there, with their versions;
     * empty maps dropped.
     */
    private fun pendingOf(seen: Map<String, Set<String>>, pending: Map<String, Map<String, Long>>): Map<String, Map<String, Long>> =
        pending.mapNotNull { (generation, names) ->
            val seenNames = seen[generation] ?: return@mapNotNull null
            val kept = names.filterKeys { it.isFileOf(generation) && it !in seenNames }
            if (kept.isEmpty()) null else generation to kept
        }.toMap()

    /**
     * The version a pending name recorded without one (by a build before versions were recorded) is taken as: newer than
     * this build, since all that is known is that it was met as a newer transport schema than the build that met it.
     */
    val UNKNOWN_PENDING_VERSION: Long = TransportSchema.VERSION + 1

    private fun String.isFileOf(generation: String): Boolean = TransportFileName.parse(this)?.generation == generation
}
