package works.merc.keryx.app.domain

import kotlinx.serialization.json.Json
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
import works.merc.keryx.app.core.SchemaVersionException

/**
 * The pointer file `keryx-sync.json`, `{"format":3,"generation":"<genId>"}` — the one file that names
 * the current generation (see "Cloud File Structure" and step 1 of "Sync Flow" in
 * `docs/sync-architecture.md`).
 *
 * An optional `"created":true` says the pointer was created where none was in place (step 1's `Pointer.Absent`
 * branch: a generation's first device, or a device replacing its own generation once no pointer names it — "Never
 * pointed at again"), not written over another pointer by a reset or a self-repair. A device leaving a generation of
 * its own for such a pointer's receives from it first, since no reset retired it. The field is optional and leaves
 * [SYNC_POINTER_FORMAT] unchanged: every build since delta sync (v0.30.0) ignores fields it does not know, so an
 * earlier build reads such a pointer as it always did.
 */
object SyncPointer {

    /** A parsed pointer: the [generation] it names, and whether it was [created] where none was in place. */
    data class Parsed(val generation: String, val created: Boolean)

    /**
     * The pointer's content for [generation] (a lowercase UUID), carrying `"created":true` only when [created] — a
     * pointer created where none was in place.
     */
    fun encode(generation: String, created: Boolean = false): String {
        require(TransportFileName.isSyncId(generation)) { "Not a generation id" }
        return buildJsonObject {
            put("format", SYNC_POINTER_FORMAT)
            put("generation", generation)
            if (created) put("created", true)
        }.toString()
    }

    /**
     * The generation [text] names, and whether it carries `"created":true` — the JSON boolean `true` only; a missing
     * field or any other value (a string, a number, `false`, `null`) is `false`. A `format` newer than
     * [SYNC_POINTER_FORMAT] is a [SchemaVersionException] ("update the app") whatever else the file holds; anything
     * that cannot be parsed, lacks a field, or carries an older format or a malformed generation is a
     * [CloudDataIncompatibleException] (a reset rewrites it). Unknown extra fields are ignored.
     */
    fun parse(text: String): Result<Parsed> {
        val root = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject
            ?: return incompatible("the pointer is not a JSON object")
        val format = (root["format"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
            ?: return incompatible("the pointer has no numeric format")
        if (format > SYNC_POINTER_FORMAT) {
            return Result.Err(SchemaVersionException(localVersion = SYNC_POINTER_FORMAT, cloudVersion = format))
        }
        if (format != SYNC_POINTER_FORMAT) return incompatible("the pointer's format $format is not supported")
        val generation = (root["generation"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        if (generation == null || !TransportFileName.isSyncId(generation)) {
            return incompatible("the pointer's generation is malformed")
        }
        val created = (root["created"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true
        return Result.Ok(Parsed(generation, created))
    }

    private fun incompatible(reason: String): Result.Err =
        Result.Err(CloudDataIncompatibleException("Cloud sync pointer is unusable: $reason"))
}
