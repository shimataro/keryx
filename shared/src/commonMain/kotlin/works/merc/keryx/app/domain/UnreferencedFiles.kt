package works.merc.keryx.app.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * What this device has seen of the bases of its generation and of the files none of them names, persisted in
 * `sync_state.ks_unreferenced` — see "Bases and Garbage Collection" in `docs/sync-architecture.md`.
 *
 * That a file is named by no base is only known from the bases a listing shows, and a listing can miss one. So a file goes
 * only once it has been seen unnamed for a while ([since]), with no base in between that this device has ever been shown
 * ([bases]) missing from a listing without having been looked up and found gone.
 *
 * @property bases every base a listing has shown and that is not known to be gone, each with every revision it was listed or found with:
 *   a lookup by name can miss a file as a listing can, one through its revision cannot.
 * @property since the files named by no base, each with the server's time of the listing that first showed it so.
 */
@Serializable
data class UnreferencedFiles(val bases: Map<String, Set<String>> = emptyMap(), val since: Map<String, Long> = emptyMap()) {

    /** This record once a listing has shown [listed], bases with their revisions. */
    fun shown(listed: Map<String, Set<String>>): UnreferencedFiles =
        copy(bases = bases + listed.mapValues { (name, revs) -> bases[name].orEmpty() + revs })

    /** This record once a listing of [serverNow] has shown [unreferenced], and nothing else, as named by no base. */
    fun seen(unreferenced: Collection<String>, serverNow: Long): UnreferencedFiles =
        copy(since = unreferenced.associateWith { since[it] ?: serverNow })

    /** This record with only those of its files that are still [unreferenced]: a base has been seen to name the others since. */
    fun retaining(unreferenced: Collection<String>): UnreferencedFiles = copy(since = since.filterKeys(unreferenced.toSet()::contains))

    /** The files unnamed for at least [grace] at [serverNow]. */
    fun due(serverNow: Long, grace: Long): Set<String> = since.filterValues { serverNow - it >= grace }.keys

    fun encode(): String = json.encodeToString(serializer(), this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** Decodes [text]; anything unreadable is an empty record: every file then waits anew. */
        fun decode(text: String?): UnreferencedFiles =
            text?.let { runCatching { json.decodeFromString(serializer(), it) }.getOrNull() } ?: UnreferencedFiles()
    }
}
