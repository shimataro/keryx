package works.merc.keryx.app.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import works.merc.keryx.app.core.Log

/**
 * `sync_state.ks_lost_bodies_searched` ([works.merc.keryx.app.core.SYNC_STATE_KS_LOST_BODIES_SEARCHED]): the deltas and bases a
 * fold that wrote every segment anew looked through for the texts of lost body files. A base that goes on naming such a file is a
 * reason to delete another file only when nothing in that was overlooked: a delta can carry the only good copy of a text, and an
 * older base can be the last to say in which sound file one is.
 *
 * [unread] are those that could not be looked through: a delta of a format that does not tell which texts it carries, and a
 * file that, or a body file it may be the only one to name, could not be had or read. They stay until another such fold can.
 */
@Serializable
internal data class BodySearch(val searched: Set<String>, val unread: Set<String> = emptySet()) {
    /**
     * Whether the delta or base [name], last [modified] by the server's clock, can still tell of a text nothing else does.
     * [settledAt] is when every device had to know that the file is lost, by the same clock (`null`: not known): whatever was
     * written later was written without relying on it.
     */
    fun mayHoldMore(name: String, modified: Long?, settledAt: Long?): Boolean =
        name !in searched && (name in unread || settledAt == null || modified == null || modified <= settledAt)

    fun encode(): String = json.encodeToString(this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** `null` for none, or an unreadable one: the texts are then searched for anew. */
        fun decode(text: String?): BodySearch? = text?.let {
            try {
                json.decodeFromString<BodySearch>(it)
            } catch (e: IllegalArgumentException) {
                Log.warn("Sync", "The record of the files searched for lost texts is unreadable; dropping it", e)
                null
            }
        }
    }
}
