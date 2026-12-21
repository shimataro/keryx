package works.merc.keryx.app.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import works.merc.keryx.app.core.Log

/**
 * `sync_state.ks_trailing_receive` ([works.merc.keryx.app.core.SYNC_STATE_KS_TRAILING_RECEIVE]): per generation this
 * device left after receiving from it ("Never pointed at again" in `docs/sync-architecture.md`), or took up as an orphaned
 * one ("Orphaned generations" there), the names of that
 * generation's transport files it has already seen — merged, covered by a base merged, found gone, or found unusable by
 * a trailing receive (left behind; only a file shown unusable on its own — a merge of several files that found the data
 * unusable is retried one file at a time). Nothing else is
 * recorded as seen: a file the receive before leaving listed but did not settle is not (only its copies are, below), so a trailing receive ([DeltaSync])
 * — which merges every listed file of such a generation whose name is not here — takes it up. A transport file's name
 * carries its device and number, or its content's hash, and its content never changes, so the name alone tells whether
 * it was seen.
 *
 * Beside the seen names it holds, per recorded generation, the names of its files a trailing receive met as a newer
 * transport schema and has not seen yet, each with the transport schema version it was met as and the revisions of every
 * copy of it this device has learned of, since one name can have several copies on Google Drive ([Record.pending],
 * [PendingFile]): such a file keeps the record — and with it the generation's files — until it is seen or found gone (every
 * recorded revision absent and its name finding nothing), also while a lagging listing omits it, and while it is newer
 * than this build every sync asks the user to update the app ([DeltaSync]). And for every other file of a recorded
 * generation that a listing showed this device — in a trailing receive, or in the receive before leaving — and that it
 * has not seen, the revisions of every copy of it learned of ([Record.known]): such a file keeps the record too, until it
 * is seen or found gone by the same rule, so a delta whose surviving copy a lagging listing and name lookup miss is never
 * recorded as seen unmerged. A pending or known name is never a seen one and always of a recorded generation, and a
 * known name is never a pending one: [decodeRecord] and [encode] drop any other, so recording a name as seen, moving it
 * to pending, or removing a generation drops it from known too (and from pending, with its version and revisions). The
 * join that removes a generation this device joins ([DeltaSync]) first moves the revisions of its known and pending files,
 * and the version of each pending one (those recorded without a revision included), to [DepartureCopies], so a receive
 * before leaving that generation asks after them, and the join that leaves it again records the pending ones as awaiting
 * an update once more.
 */
internal object TrailingReceiveRecord {
    private const val TAG = "Sync"
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * [pending], [pendingVersions], [pendingRevSets] and [knownRevSets] are not encoded when empty (`encodeDefaults` is
     * off), so a record with nothing pending or known keeps the earlier format. [pendingVersions] (file name → the
     * transport schema version it was met as) and [pendingRevSets] (file name → the revisions of every copy of it this
     * device has learned of, sorted; a name with none has no entry) sit beside [pending] rather than in it, so a record
     * written before either existed still decodes. [pendingRevs] (file name → one revision) is what an earlier build of
     * this format wrote: it is decoded as a one-revision set, joined with [pendingRevSets], and never encoded again.
     * [knownRevSets] (file name → the revisions of every copy learned of, sorted) holds the unseen files not awaiting an
     * update ([Record.known]); a file name carries its generation, so it needs no generation key. An earlier build of this
     * format ignores it (`ignoreUnknownKeys`) and drops it on its next write.
     */
    @Serializable
    private data class Stored(
        val generations: Map<String, List<String>>,
        val pending: Map<String, List<String>> = emptyMap(),
        val pendingVersions: Map<String, Long> = emptyMap(),
        val pendingRevs: Map<String, String> = emptyMap(),
        val pendingRevSets: Map<String, List<String>> = emptyMap(),
        val knownRevSets: Map<String, List<String>> = emptyMap(),
    )

    /**
     * A file awaiting an update: the transport schema [version] it was met as, and the [revs] of every copy of it this
     * device has learned of (empty when recorded without one, by a build before revisions were recorded) — what tells
     * whether a copy is still there even while a lagging listing and name lookup miss it ([DeltaSync]).
     */
    data class PendingFile(val version: Long, val revs: Set<String>)

    /**
     * The decoded record: per generation, its seen names, the files awaiting an update by name, and the revisions of
     * every copy learned of of each other unseen file a listing showed ([known], by name; never empty).
     */
    data class Record(
        val seen: Map<String, Set<String>>,
        val pending: Map<String, Map<String, PendingFile>>,
        val known: Map<String, Map<String, Set<String>>> = emptyMap(),
    )

    /**
     * Decodes [text]: only well-formed generation ids and transport file names of that generation are kept. Anything
     * unreadable (never expected) is no record, which ends the trailing receives — logged.
     */
    fun decode(text: String?): Map<String, Set<String>> = decodeRecord(text).seen

    /**
     * [decode], with the names awaiting an update ([Record.pending]) and the other unseen names' revisions
     * ([Record.known]): only those of a recorded generation, of that generation, and not among its seen names are kept —
     * and for [Record.known], not pending either and with a revision. A name recorded with no version (by a build before
     * versions were recorded) is taken as newer than this build ([UNKNOWN_PENDING_VERSION]), as it was when it was met;
     * its [PendingFile.revs] are those recorded for it in either stored form — empty when there are none.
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
            names.associateWith { name ->
                val revs = stored.pendingRevSets[name].orEmpty().toSet() + listOfNotNull(stored.pendingRevs[name])
                PendingFile(stored.pendingVersions[name] ?: UNKNOWN_PENDING_VERSION, revs)
            }
        }
        val known = mutableMapOf<String, MutableMap<String, Set<String>>>()
        for ((name, revs) in stored.knownRevSets) {
            val generation = TransportFileName.parse(name)?.generation ?: continue
            known.getOrPut(generation) { mutableMapOf() }[name] = revs.toSet()
        }
        val keptPending = pendingOf(seen, pending)
        return Record(seen, keptPending, knownOf(seen, keptPending, known))
    }

    /**
     * Encodes [record] with the files awaiting an update, their versions and the revisions of every copy learned of
     * ([Record.pending]), and the other unseen files' revisions ([Record.known]) — each kept as [decodeRecord] keeps them,
     * and left out when none is; revisions sorted — or `null` when [record] has no generation. Every generation id must
     * be one and every name a transport file name; a revision is the server's string and may hold any character, quotes
     * included, so a caller writing the encoded text into SQL escapes it ([DeltaSync]'s trailing merge). It takes the
     * whole record, so no writer can drop the pending or known part by encoding the seen names alone.
     */
    fun encode(record: Record): String? {
        val seen = record.seen
        if (seen.isEmpty()) return null
        for ((generation, names) in seen) {
            require(TransportFileName.isSyncId(generation)) { "Not a generation id" }
            require(names.all { TransportFileName.parse(it) != null }) { "Not a transport file name" }
        }
        for (names in record.pending.values) {
            require(names.keys.all { TransportFileName.parse(it) != null }) { "Not a transport file name" }
        }
        for (names in record.known.values) {
            require(names.keys.all { TransportFileName.parse(it) != null }) { "Not a transport file name" }
        }
        fun sorted(map: Map<String, Collection<String>>) = map.entries.sortedBy { it.key }.associate { (generation, names) -> generation to names.sorted() }
        val kept = pendingOf(seen, record.pending)
        val files = kept.values.flatMap { it.entries }.sortedBy { it.key }
        val versions = files.associate { it.key to it.value.version }
        val revs = files.filter { it.value.revs.isNotEmpty() }.associate { (name, file) -> name to file.revs.sorted() }
        val known = knownOf(seen, kept, record.known).values.flatMap { it.entries }.sortedBy { it.key }
            .associate { (name, copies) -> name to copies.sorted() }
        return json.encodeToString(
            Stored.serializer(),
            Stored(sorted(seen), sorted(kept.mapValues { it.value.keys }), versions, pendingRevSets = revs, knownRevSets = known),
        )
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
     * [known] kept to the names of a generation in [seen], of that generation, neither seen there nor in [pending], and
     * with at least one revision; empty maps dropped.
     */
    private fun knownOf(
        seen: Map<String, Set<String>>,
        pending: Map<String, Map<String, PendingFile>>,
        known: Map<String, Map<String, Set<String>>>,
    ): Map<String, Map<String, Set<String>>> =
        known.mapNotNull { (generation, names) ->
            val seenNames = seen[generation] ?: return@mapNotNull null
            val pendingNames = pending[generation].orEmpty()
            val kept = names.filter { (name, revs) ->
                name.isFileOf(generation) && name !in seenNames && name !in pendingNames && revs.isNotEmpty()
            }
            if (kept.isEmpty()) null else generation to kept
        }.toMap()

    /**
     * The version a pending name recorded without one (by a build before versions were recorded) is taken as: newer than
     * this build, since all that is known is that it was met as a newer transport schema than the build that met it.
     */
    val UNKNOWN_PENDING_VERSION: Long = TransportSchema.VERSION + 1

    private fun String.isFileOf(generation: String): Boolean = TransportFileName.parse(this)?.generation == generation

    /**
     * `sync_state.ks_departure_copies` ([works.merc.keryx.app.core.SYNC_STATE_KS_DEPARTURE_COPIES]): this device's own
     * [generation] — the one it is in, or is about to leave — and per file name of it the revisions of the copies the
     * ordinary receive and the receive before leaving learned of for each of its files not yet merged ([copies]; never
     * empty): every listing entry of each such listed file (recorded before any download; the ordinary receive's for a
     * base right before it downloads it), and every copy their downloads reached by name or a failed download's lookup
     * by name found — and, when this device
     * joined [generation] while [Record] held it, the revisions that record held for its unseen files ([Record.known],
     * and [Record.pending]'s with a revision), moved here by that join. That join also moves, per file name, the transport
     * schema version of every file [Record] held as awaiting an update ([pending]; those recorded without a revision
     * included, which have no [copies] entry), so the join that leaves [generation] again records them as awaiting an
     * update once more, with their revisions, rather than as known copies. While this device is in [generation] — back
     * in it, or in it all along — its ordinary receive (and compaction's downloads) add to [copies] the same way for
     * every file of it not merged (not in `sync_applied`): every listing entry of each such delta, and of each file named
     * here (in [copies] or [pending]), before any download, of a base right before the receive downloads it, and every
     * copy their downloads reach by name or a failed download's lookup by name finds; they never add to [pending]. So the
     * receive before leaving asks after the copies of a file an ordinary download failed to get, even when its own
     * listing and lookup by name miss them. A name leaves both maps once it is merged or covered by a base this device
     * has merged (`DeltaSync.dropUnlisted`, in the transaction that drops stale names from `sync_applied`). An earlier
     * build reading a record that holds such names takes them as files its own receives recorded, which they are.
     */
    data class DepartureCopies(
        val generation: String,
        val copies: Map<String, Set<String>>,
        val pending: Map<String, Long> = emptyMap(),
    )

    /**
     * [copies] and [pendingVersions] ([DepartureCopies.pending]) are each not encoded when empty (`encodeDefaults` is
     * off), so a value with no file awaiting an update keeps the earlier format; [copies] is empty when every file
     * recorded awaits an update without a revision.
     */
    @Serializable
    private data class StoredDepartureCopies(
        val generation: String,
        val copies: Map<String, List<String>> = emptyMap(),
        val pendingVersions: Map<String, Long> = emptyMap(),
    )

    /**
     * Decodes [text]: only a well-formed generation id and transport file names of that generation are kept — in
     * [DepartureCopies.copies] each with a revision, in [DepartureCopies.pending] with or without one. `null` when there
     * is no value or it is unreadable (never expected; logged) — no copy recorded.
     */
    fun decodeDepartureCopies(text: String?): DepartureCopies? {
        if (text.isNullOrEmpty()) return null
        val stored = try {
            json.decodeFromString(StoredDepartureCopies.serializer(), text)
        } catch (e: Exception) {
            Log.warn(TAG, "Sync: the departure copies record is unreadable; dropping it: ${e.message}")
            return null
        }
        if (!TransportFileName.isSyncId(stored.generation)) {
            Log.warn(TAG, "Sync: the departure copies record names no generation; dropping it")
            return null
        }
        val copies = stored.copies
            .filter { (name, revs) -> name.isFileOf(stored.generation) && revs.isNotEmpty() }
            .mapValues { it.value.toSet() }
        val pending = stored.pendingVersions.filterKeys { it.isFileOf(stored.generation) }
        return DepartureCopies(stored.generation, copies, pending)
    }

    /**
     * Encodes [record], names and revisions sorted. Its generation must be one and every name a transport file name.
     */
    fun encodeDepartureCopies(record: DepartureCopies): String {
        require(TransportFileName.isSyncId(record.generation)) { "Not a generation id" }
        require(record.copies.keys.all { TransportFileName.parse(it) != null }) { "Not a transport file name" }
        require(record.pending.keys.all { TransportFileName.parse(it) != null }) { "Not a transport file name" }
        val copies = record.copies.filterValues { it.isNotEmpty() }.entries.sortedBy { it.key }.associate { (name, revs) -> name to revs.sorted() }
        val pending = record.pending.entries.sortedBy { it.key }.associate { it.key to it.value }
        return json.encodeToString(StoredDepartureCopies.serializer(), StoredDepartureCopies(record.generation, copies, pending))
    }
}
