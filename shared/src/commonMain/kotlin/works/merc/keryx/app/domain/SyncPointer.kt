package works.merc.keryx.app.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import works.merc.keryx.app.core.CloudDataIncompatibleException
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_FORMAT
import works.merc.keryx.app.core.SYNC_POINTER_FORMAT_EARLIER
import works.merc.keryx.app.core.SchemaVersionException

/**
 * The pointer file `keryx-sync.json`, `{"format":4,"generation":"<genId>"}` — the one file that names
 * the current generation (see "Cloud File Structure" and step 1 of "Sync Flow" in
 * `docs/sync-architecture.md`).
 *
 * The `format` tells the transport format of the generation it names: this build writes [SYNC_POINTER_FORMAT] (4,
 * chained vectors), and reads [SYNC_POINTER_FORMAT_EARLIER] (3) too — a generation of an earlier build, which this build
 * receives from and replaces before sending anything ("Moving from transport format 3"). An earlier build reads format
 * 4 as newer than it understands ([SchemaVersionException]) and stops before it lists, sends, folds or deletes anything.
 *
 * An optional `"created":true` says the pointer was created where none was in place (step 1's `SyncCloudPointer.Absent`
 * branch: a generation's first device, or a device replacing its own generation once no pointer names it — "Never
 * pointed at again"), not written over another pointer by a reset or a self-repair. A device leaving a generation of
 * its own for such a pointer's receives from it first, since no reset retired it. The field is optional and was added
 * without a format change (format 3 then): every build since delta sync (v0.30.0) ignores fields it does not know, so
 * an earlier build reads such a pointer as it always did.
 *
 * An optional `"replaced"` names the generation a reset replaced when it wrote this pointer — over another one, or
 * where it found none, naming then the resetting device's own generation if a pointer is known to have named it — or
 * is JSON `null` when that generation could not be told (the pointer it replaced was unreadable, or a reset finding none
 * had a generation no pointer is known to have named), and always for a self-repair, which receives from the generation it replaces before leaving it, so every device does the same. A
 * device leaving a generation of its own for such a pointer receives from it first unless `"replaced"` names that very
 * generation: a revision-checked write that created a pointer removed meanwhile, or (Google Drive) overwrote another
 * device's write, replaced a generation its writer never saw, and the devices in it must not leave it unreceived. It
 * is optional and was added without a format change for the same reason as `"created"`.
 *
 * An optional `"discarded"` lists every earlier reset's discard this pointer's lineage has carried, as
 * `[{"generation":"<X>","replacedBy":"<P>"}, …]`: each a generation `<X>` a reset discarded when it replaced it by `<P>`
 * — the pair the reset's marker `ks-<X>-<P>-v4-retired.json` names. Every pointer write of this build that reads the
 * pointer it replaces (a reset, a self-repair, a move from format 3) writes that pointer's list again, plus its
 * `"replaced"` pair when it names a generation ([Parsed.discardsToCarry]). The list is trimmed only once the pointer
 * would exceed [works.merc.keryx.app.core.SYNC_POINTER_DISCARDED_TRIM_BYTES], and then only of entries whose marker is
 * confirmed present, oldest first; past [works.merc.keryx.app.core.SYNC_POINTER_MAX_BYTES], the oldest left are retired
 * (their marker placed) and dropped until it fits ([trimDiscarded]). An entry is never dropped without its marker in
 * place. A `"replaced"` is
 * dropped by the next write over the pointer, so without the list a generation two resets back would no longer be told
 * apart from an orphaned one (`docs/sync-architecture.md`, "Orphaned generations"). A creation never carries it (it read
 * no pointer). It was added without a format change too, and an earlier build ignores it; an earlier build's reset, or a
 * reset over a pointer that cannot be parsed, drops it ("Delta sync: a reset's discard can be undone when its pointer is
 * replaced unread" in `docs/known-issues.md`).
 */
object SyncPointer {

    /** A generation a reset discarded ([generation]) and the one that reset replaced it by ([replacedBy]). */
    data class Discard(val generation: String, val replacedBy: String)

    /** What a pointer's `"replaced"` field says about the generation its writer replaced. */
    sealed interface Replaced {
        /** No field: an earlier build's pointer, or one a generation's first device created where none was in place. */
        data object Absent : Replaced

        /** The field names [generation], the one the writer replaced. */
        data class Generation(val generation: String) : Replaced

        /** The field is there but names no generation (`null`, or any value that is not a generation id). */
        data object Unknown : Replaced
    }

    /**
     * A parsed pointer: the [generation] it names, whether it was [created] where none was in place, what it says
     * of the generation it [replaced], and its [format] ([SYNC_POINTER_FORMAT] or [SYNC_POINTER_FORMAT_EARLIER]).
     */
    data class Parsed(
        val generation: String,
        val created: Boolean,
        val replaced: Replaced = Replaced.Absent,
        val format: Long = SYNC_POINTER_FORMAT,
        /** The earlier resets' discards the pointer carries (`"discarded"`), oldest first. */
        val discarded: List<Discard> = emptyList(),
    ) {
        /** Whether the generation is an earlier build's ([SYNC_POINTER_FORMAT_EARLIER]), to be moved from. */
        val earlierFormat: Boolean get() = format < SYNC_POINTER_FORMAT
    }

    /**
     * What a write replacing a pointer naming [generation], whose `"replaced"` is [replaced] and whose `"discarded"` is
     * [discarded], writes as its own `"discarded"`: that list, plus the pair of the generation [replaced] names (when it
     * names one other than [generation]) and [generation] — every discard the replaced pointer recorded, none dropped.
     */
    fun discardsToCarry(generation: String, replaced: Replaced, discarded: List<Discard>): List<Discard> {
        val named = (replaced as? Replaced.Generation)?.generation?.takeIf { it != generation }
        return (discarded + listOfNotNull(named?.let { Discard(it, generation) })).distinct()
    }

    /**
     * [discarded] (oldest first) trimmed for a pointer write, in two passes:
     *
     * 1. While [encodedSize] of what is kept exceeds [limitBytes], the oldest entry not yet looked at is dropped if
     *    [confirmed] finds its marker present (`Ok(true)`), and kept if it finds it absent (`Ok(false)`).
     * 2. Should what is kept still exceed [capBytes] — too few entries confirmed — the oldest entries left are retired
     *    one by one until it fits: [retire] places the pair's marker and confirms it, and only then is the entry
     *    dropped. An entry [retirable] refuses (the generation the pointer names) is kept and skipped.
     *
     * Nothing is looked up while the list fits [limitBytes]. A failure of [confirmed] or [retire] is never taken as an
     * absence: it is returned, for the write to fail without uploading anything and the next sync to try again. The
     * result can still exceed [capBytes] only when [retirable] refuses what is left; the caller checks the size.
     */
    suspend fun trimDiscarded(
        discarded: List<Discard>,
        limitBytes: Long,
        capBytes: Long,
        encodedSize: (List<Discard>) -> Int,
        confirmed: suspend (Discard) -> Result<Boolean>,
        retire: suspend (Discard) -> Result<Unit>,
        retirable: (Discard) -> Boolean = { true },
    ): Result<List<Discard>> {
        val kept = discarded.distinct().toMutableList()
        var next = 0
        while (next < kept.size && encodedSize(kept) > limitBytes) {
            when (val present = confirmed(kept[next])) {
                is Result.Err -> return present
                is Result.Ok -> if (present.value) kept.removeAt(next) else next++
            }
        }
        next = 0
        while (next < kept.size && encodedSize(kept) > capBytes) {
            val entry = kept[next]
            if (!retirable(entry)) {
                next++
                continue
            }
            when (val retired = retire(entry)) {
                is Result.Err -> return retired
                is Result.Ok -> kept.removeAt(next)
            }
        }
        return Result.Ok(kept)
    }

    /**
     * The pointer's content for [generation] (a lowercase UUID), carrying `"created":true` only when [created] — a
     * pointer created where none was in place — and `"replaced"` unless [replaced] is [Replaced.Absent]: the generation
     * id, or JSON `null` for [Replaced.Unknown]. [format] is [SYNC_POINTER_FORMAT] for every pointer this build writes
     * of its own; only settling a creation an earlier build began ([SYNC_POINTER_FORMAT_EARLIER]) writes the format that
     * creation had. [discarded] is written as `"discarded"` when not empty, each pair once.
     */
    fun encode(
        generation: String,
        created: Boolean = false,
        replaced: Replaced = Replaced.Absent,
        format: Long = SYNC_POINTER_FORMAT,
        discarded: List<Discard> = emptyList(),
    ): String {
        require(format == SYNC_POINTER_FORMAT || format == SYNC_POINTER_FORMAT_EARLIER) { "Not a pointer format this build writes" }
        require(TransportFileName.isSyncId(generation)) { "Not a generation id" }
        if (replaced is Replaced.Generation) require(TransportFileName.isSyncId(replaced.generation)) { "Not a generation id" }
        for (d in discarded) {
            require(TransportFileName.isSyncId(d.generation) && TransportFileName.isSyncId(d.replacedBy)) { "Not a generation id" }
        }
        return buildJsonObject {
            put("format", format)
            put("generation", generation)
            if (created) put("created", true)
            when (replaced) {
                Replaced.Absent -> Unit
                is Replaced.Generation -> put("replaced", replaced.generation)
                Replaced.Unknown -> put("replaced", JsonNull)
            }
            if (discarded.isNotEmpty()) {
                putJsonArray("discarded") {
                    for (d in discarded.distinct()) {
                        addJsonObject {
                            put("generation", d.generation)
                            put("replacedBy", d.replacedBy)
                        }
                    }
                }
            }
        }.toString()
    }

    /**
     * The generation [text] names, and whether it carries `"created":true` — the JSON boolean `true` only; a missing
     * field or any other value (a string, a number, `false`, `null`) is `false` — and what its `"replaced"` says: a
     * missing field is [Replaced.Absent], a string that is a generation id [Replaced.Generation], and anything else
     * (`null`, a number, a malformed id) [Replaced.Unknown]; `"discarded"` is read as its well-formed pairs — an entry
     * that is not an object of two different generation ids is skipped, and a field that is not an array is empty. A
     * `format` newer than
     * [SYNC_POINTER_FORMAT] is a [SchemaVersionException] ("update the app") whatever else the file holds; format
     * [SYNC_POINTER_FORMAT_EARLIER] is read as an earlier build's generation ([Parsed.earlierFormat]), which the caller
     * moves from rather than resets; anything that cannot be parsed, lacks a field, or carries an older format still or
     * a malformed generation is a [CloudDataIncompatibleException] (a reset rewrites it). Unknown extra fields are
     * ignored.
     */
    fun parse(text: String): Result<Parsed> {
        val root = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject
            ?: return incompatible("the pointer is not a JSON object")
        val format = (root["format"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
            ?: return incompatible("the pointer has no numeric format")
        if (format > SYNC_POINTER_FORMAT) {
            return Result.Err(SchemaVersionException(localVersion = SYNC_POINTER_FORMAT, cloudVersion = format))
        }
        if (format != SYNC_POINTER_FORMAT && format != SYNC_POINTER_FORMAT_EARLIER) {
            return incompatible("the pointer's format $format is not supported")
        }
        val generation = (root["generation"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        if (generation == null || !TransportFileName.isSyncId(generation)) {
            return incompatible("the pointer's generation is malformed")
        }
        val created = (root["created"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true
        val replaced = when (val field = root["replaced"]) {
            null -> Replaced.Absent
            else -> (field as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                ?.takeIf { TransportFileName.isSyncId(it) }
                ?.let { Replaced.Generation(it) }
                ?: Replaced.Unknown
        }
        return Result.Ok(Parsed(generation, created, replaced, format, discardedOf(root["discarded"])))
    }

    private fun discardedOf(field: JsonElement?): List<Discard> {
        val entries = field as? JsonArray ?: return emptyList()
        return entries.mapNotNull { entry ->
            val obj = entry as? JsonObject ?: return@mapNotNull null
            fun id(key: String) = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { TransportFileName.isSyncId(it) }
            val generation = id("generation") ?: return@mapNotNull null
            val replacedBy = id("replacedBy")?.takeIf { it != generation } ?: return@mapNotNull null
            Discard(generation, replacedBy)
        }.distinct()
    }

    private fun incompatible(reason: String): Result.Err =
        Result.Err(CloudDataIncompatibleException("Cloud sync pointer is unusable: $reason"))
}
