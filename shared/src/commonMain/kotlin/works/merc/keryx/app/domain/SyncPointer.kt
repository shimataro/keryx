package works.merc.keryx.app.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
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
 * An optional `"created":true` says the pointer was created where none was in place (step 1's `Pointer.Absent`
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
 */
object SyncPointer {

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
    ) {
        /** Whether the generation is an earlier build's ([SYNC_POINTER_FORMAT_EARLIER]), to be moved from. */
        val earlierFormat: Boolean get() = format < SYNC_POINTER_FORMAT
    }

    /**
     * The pointer's content for [generation] (a lowercase UUID), carrying `"created":true` only when [created] — a
     * pointer created where none was in place — and `"replaced"` unless [replaced] is [Replaced.Absent]: the generation
     * id, or JSON `null` for [Replaced.Unknown]. [format] is [SYNC_POINTER_FORMAT] for every pointer this build writes
     * of its own; only settling a creation an earlier build began ([SYNC_POINTER_FORMAT_EARLIER]) writes the format that
     * creation had.
     */
    fun encode(
        generation: String,
        created: Boolean = false,
        replaced: Replaced = Replaced.Absent,
        format: Long = SYNC_POINTER_FORMAT,
    ): String {
        require(format == SYNC_POINTER_FORMAT || format == SYNC_POINTER_FORMAT_EARLIER) { "Not a pointer format this build writes" }
        require(TransportFileName.isSyncId(generation)) { "Not a generation id" }
        if (replaced is Replaced.Generation) require(TransportFileName.isSyncId(replaced.generation)) { "Not a generation id" }
        return buildJsonObject {
            put("format", format)
            put("generation", generation)
            if (created) put("created", true)
            when (replaced) {
                Replaced.Absent -> Unit
                is Replaced.Generation -> put("replaced", replaced.generation)
                Replaced.Unknown -> put("replaced", JsonNull)
            }
        }.toString()
    }

    /**
     * The generation [text] names, and whether it carries `"created":true` — the JSON boolean `true` only; a missing
     * field or any other value (a string, a number, `false`, `null`) is `false` — and what its `"replaced"` says: a
     * missing field is [Replaced.Absent], a string that is a generation id [Replaced.Generation], and anything else
     * (`null`, a number, a malformed id) [Replaced.Unknown]. A `format` newer than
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
        return Result.Ok(Parsed(generation, created, replaced, format))
    }

    private fun incompatible(reason: String): Result.Err =
        Result.Err(CloudDataIncompatibleException("Cloud sync pointer is unusable: $reason"))
}
