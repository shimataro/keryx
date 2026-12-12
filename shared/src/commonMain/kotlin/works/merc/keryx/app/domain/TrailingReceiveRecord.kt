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
 * transport schema and has not seen yet, each with the transport schema version it was met as and the revision of the listing entry it was last met through
 * ([Record.pending], [PendingFile]): such a file keeps the record — and with it the generation's files — until it is
 * seen or found gone (neither its recorded revision nor its name finds it), also while a lagging listing omits it, and
 * while it is newer than this build every sync asks the user to update the app ([DeltaSync]). A pending name is never a
 * seen one and always of a recorded generation: [decode] and [encode] drop any other, so recording a name as seen, or
 * removing a generation, drops it from pending too, with its version and revision.
 */
internal object TrailingReceiveRecord {
    private const val TAG = "Sync"
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * [pending], [pendingVersions] and [pendingRevs] are not encoded when empty (`encodeDefaults` is off), so a record
     * with nothing pending keeps the earlier format. [pendingVersions] (file name → the transport schema version it was
     * met as) and [pendingRevs] (file name → the revision of the listing entry it was last met through) sit beside
     * [pending] rather than in it, so a record written before either existed still decodes.
     */
    @Serializable
    private data class Stored(
        val generations: Map<String, List<String>>,
        val pending: Map<String, List<String>> = emptyMap(),
        val pendingVersions: Map<String, Long> = emptyMap(),
        val pendingRevs: Map<String, String> = emptyMap(),
    )

    /**
     * A file awaiting an update: the transport schema [version] it was met as, and the [rev] of the listing entry it was
     * last met through (`null` when recorded without one, by a build before revisions were recorded) — what tells
     * whether that copy is still there even while a lagging listing and name lookup miss it ([DeltaSync]).
     */
    data class PendingFile(val version: Long, val rev: String?)

    /** The decoded record: per generation, its seen names and the files awaiting an update, by name. */
    data class Record(val seen: Map<String, Set<String>>, val pending: Map<String, Map<String, PendingFile>>)

    /**
     * Decodes [text]: only well-formed generation ids and transport file names of that generation are kept. Anything
     * unreadable (never expected) is no record, which ends the trailing receives — logged.
     */
    fun decode(text: String?): Map<String, Set<String>> = decodeRecord(text).seen

    /**
     * [decode], with the names awaiting an update ([Record.pending]): only those of a recorded generation, of that
     * generation, and not among its seen names are kept. A name recorded with no version (by a build before versions
     * were recorded) is taken as newer than this build ([UNKNOWN_PENDING_VERSION]), as it was when it was met; one
     * recorded with no revision has a `null` [PendingFile.rev].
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
            names.associateWith { PendingFile(stored.pendingVersions[it] ?: UNKNOWN_PENDING_VERSION, stored.pendingRevs[it]) }
        }
        return Record(seen, pendingOf(seen, pending))
    }

    /**
     * Encodes [record] with the files awaiting an update, their versions and revisions ([pending], kept as [decodeRecord]
     * keeps them, and left out when none is), or `null` when [record] is empty. Every generation id must be one and every
     * name a transport file name; a revision is the server's string and may hold any character, quotes included, so a
     * caller writing the encoded text into SQL escapes it ([DeltaSync]'s trailing merge).
     */
    fun encode(record: Map<String, Set<String>>, pending: Map<String, Map<String, PendingFile>> = emptyMap()): String? {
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
        val files = kept.values.flatMap { it.entries }.sortedBy { it.key }
        val versions = files.associate { it.key to it.value.version }
        val revs = files.mapNotNull { (name, file) -> file.rev?.let { name to it } }.toMap()
        return json.encodeToString(Stored.serializer(), Stored(sorted(record), sorted(kept.mapValues { it.value.keys }), versions, revs))
    }

    /**
     * [pending] kept to the names of a generation in [seen], of that generation, and not seen there, with their versions
     * and revisions; empty maps dropped.
     */
    private fun pendingOf(
        seen: Map<String, Set<String>>,
        pending: Map<String, Map<String, PendingFile>>,
    ): Map<String, Map<String, PendingFile>> =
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
