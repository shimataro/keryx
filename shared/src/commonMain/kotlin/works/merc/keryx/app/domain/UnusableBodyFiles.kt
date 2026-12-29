package works.merc.keryx.app.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.UNUSABLE_BODY_FILE_RETRY_MS
import works.merc.keryx.app.data.cloud.CloudFileEntry

/**
 * `sync_state.ks_unusable_body_files` ([works.merc.keryx.app.core.SYNC_STATE_KS_UNUSABLE_BODY_FILES]): the body files found
 * unusable by their contents, by name, so that a sync does not download the same bytes again. Only a file's contents get it
 * here: one not there, not reachable, or not written for a fault of this device is tried by the next sync.
 */
internal object UnusableBodyFiles {
    /**
     * The copy found unusable: its listed [rev] and [size], the version of body files the build that checked it reads
     * ([checkedBy]), and when ([at], by the device's clock).
     */
    @Serializable
    data class Copy(val rev: String, val size: Long, val checkedBy: Long, val at: Long) {
        /**
         * Whether downloading [entry] at [now] would find the same: the same copy, read by a build of the same format, and
         * not long ago. The last also covers a check that was itself at fault. A clock set back makes it try.
         */
        fun stillApplies(entry: CloudFileEntry?, now: Long): Boolean =
            entry != null && entry.rev == rev && entry.size == size && checkedBy == BodyFileSchema.VERSION &&
                now - at in 0 until UNUSABLE_BODY_FILE_RETRY_MS
    }

    private const val TAG = "UnusableBodyFiles"
    private val json = Json { ignoreUnknownKeys = true }

    /** An unreadable record is dropped: each file is then tried once more. */
    fun decode(value: String?): Map<BodyFileName, Copy> {
        if (value == null) return emptyMap()
        return try {
            json.decodeFromString<Map<String, Copy>>(value)
                .mapNotNull { (name, copy) -> BodyFileName.parse(name)?.let { it to copy } }.toMap()
        } catch (e: IllegalArgumentException) {
            Log.warn(TAG, "The record of unusable body files is unreadable; dropping it", e)
            emptyMap()
        }
    }

    fun encode(files: Map<BodyFileName, Copy>): String = json.encodeToString(files.mapKeys { it.key.fileName })
}
