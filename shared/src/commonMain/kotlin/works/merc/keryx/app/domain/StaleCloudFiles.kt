package works.merc.keryx.app.domain

import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import works.merc.keryx.app.core.KS_STALE_GENERATION_GRACE_MS
import works.merc.keryx.app.core.cloudBackupCreatedAt
import works.merc.keryx.app.data.cloud.CloudFileEntry

/**
 * A cloud file of no current use: a transport file of a generation other than the one the pointer
 * names, or a pre-delta `.bak` archive. [createdAt] is the creation time its name carries (the
 * writer's clock).
 */
data class StaleCloudFile(val name: String, val createdAt: Long)

/**
 * Which cloud files of no current use a sync deletes — "Stale generations and archives" in
 * `docs/sync-architecture.md`. A file goes only once it is [KS_STALE_GENERATION_GRACE_MS] old by both
 * clocks: by the creation time in its name, and by when this device first listed it as not current
 * (`sync_state.ks_stale_seen`). The second keeps a generation that is still being created (its base
 * uploaded, the pointer not yet written) or that a concurrent reset has just made current from being
 * taken for an old one when its writer's clock runs far behind.
 */
object StaleCloudFiles {
    private val json = Json
    private val sightingsSerializer = MapSerializer(String.serializer(), Long.serializer())

    /**
     * The files in [entries] (a listing of the whole folder) that are of no current use with
     * [currentGeneration] named by the pointer. Only names matching a strict pattern count, so the
     * pointer, the stub and anything that is not ours (a user's own file in Nextcloud's folder) are
     * never among them.
     */
    fun candidates(entries: List<CloudFileEntry>, currentGeneration: String): List<StaleCloudFile> =
        entries.mapNotNull { entry ->
            val transport = TransportFileName.parse(entry.name)
            when {
                transport != null ->
                    if (transport.generation == currentGeneration) null else StaleCloudFile(entry.name, transport.createdAt)
                else -> cloudBackupCreatedAt(entry.name)?.let { StaleCloudFile(entry.name, it) }
            }
        }.distinctBy { it.name }

    /**
     * The sightings to store after listing [candidates] at [now]: each candidate keeps when it was
     * first seen, a new one is seen [now], and anything no longer a candidate (gone, or of the
     * generation now current) is dropped — so a generation that becomes current starts its grace
     * period over should it ever stop being current again. A sighting dated after [now] (this
     * device's clock was set back) is moved to [now]: kept, it would hold the file until the clock
     * caught up with it.
     */
    fun updateSightings(previous: Map<String, Long>, candidates: List<StaleCloudFile>, now: Long): Map<String, Long> =
        candidates.associate { file -> file.name to (previous[file.name]?.coerceAtMost(now) ?: now) }

    /** The names among [candidates] to delete at [now], given the stored [sightings]. */
    fun deletable(candidates: List<StaleCloudFile>, sightings: Map<String, Long>, now: Long): List<String> {
        val cutoff = now - KS_STALE_GENERATION_GRACE_MS
        return candidates
            .filter { file -> file.createdAt <= cutoff && (sightings[file.name] ?: return@filter false) <= cutoff }
            .map { it.name }
            .sorted()
    }

    /** Decodes stored sightings; anything unreadable is none (which only restarts the grace period). */
    fun decode(text: String?): Map<String, Long> {
        if (text.isNullOrEmpty()) return emptyMap()
        return runCatching { json.decodeFromString(sightingsSerializer, text) }.getOrDefault(emptyMap())
    }

    fun encode(sightings: Map<String, Long>): String = json.encodeToString(sightingsSerializer, sightings.entries.sortedBy { it.key }.associate { it.key to it.value })
}
