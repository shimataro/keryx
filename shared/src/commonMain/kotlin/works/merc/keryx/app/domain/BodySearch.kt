package works.merc.keryx.app.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import works.merc.keryx.app.core.Log

/**
 * `sync_state.ks_lost_bodies_searched` ([works.merc.keryx.app.core.SYNC_STATE_KS_LOST_BODIES_SEARCHED]): the deltas a fold that
 * wrote every segment anew looked through for the texts of lost body files. A base that goes on naming such a file is a reason to
 * delete a delta only when nothing in the delta was overlooked: a listing can miss one for a while, which then holds the only
 * good copy of a text.
 *
 * [at] is the server's time of that fold's listing: a delta written later was folded by a device that could see the file was
 * lost, and has its texts put elsewhere. [unread] are those whose format does not tell which texts they carry.
 */
@Serializable
internal data class BodySearch(val at: Long, val searched: Set<String>, val unread: Set<String> = emptySet()) {
    /** Whether the delta [name], last [modified] at that time by the server's clock, can still hold a text nothing else does. */
    fun mayHoldMore(name: String, modified: Long?): Boolean = name !in searched && (name in unread || modified == null || modified <= at)

    fun encode(): String = json.encodeToString(this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** `null` for none, or an unreadable one: the texts are then searched for anew. */
        fun decode(text: String?): BodySearch? = text?.let {
            try {
                json.decodeFromString<BodySearch>(it)
            } catch (e: IllegalArgumentException) {
                Log.warn("Sync", "The record of the deltas searched for lost texts is unreadable; dropping it", e)
                null
            }
        }
    }
}
