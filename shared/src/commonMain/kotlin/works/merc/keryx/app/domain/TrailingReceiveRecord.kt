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
 */
internal object TrailingReceiveRecord {
    private const val TAG = "Sync"
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class Stored(val generations: Map<String, List<String>>)

    /**
     * Decodes [text]: only well-formed generation ids and transport file names of that generation are kept. Anything
     * unreadable (never expected) is no record, which ends the trailing receives — logged.
     */
    fun decode(text: String?): Map<String, Set<String>> {
        if (text.isNullOrEmpty()) return emptyMap()
        val stored = try {
            json.decodeFromString(Stored.serializer(), text)
        } catch (e: Exception) {
            Log.warn(TAG, "Sync: the trailing-receive record is unreadable; dropping it: ${e.message}")
            return emptyMap()
        }
        return stored.generations
            .filterKeys(TransportFileName::isSyncId)
            .mapValues { (generation, names) ->
                names.filterTo(mutableSetOf()) { TransportFileName.parse(it)?.generation == generation }
            }
    }

    /**
     * Encodes [record], or `null` when it is empty. Every generation id must be one and every name a transport file
     * name, which is what lets the encoded text be written as an SQL literal ([DeltaSync]'s trailing merge): neither
     * holds a quote.
     */
    fun encode(record: Map<String, Set<String>>): String? {
        if (record.isEmpty()) return null
        for ((generation, names) in record) {
            require(TransportFileName.isSyncId(generation)) { "Not a generation id" }
            require(names.all { TransportFileName.parse(it) != null }) { "Not a transport file name" }
        }
        return json.encodeToString(
            Stored.serializer(),
            Stored(record.entries.sortedBy { it.key }.associate { (generation, names) -> generation to names.sorted() }),
        )
    }
}
