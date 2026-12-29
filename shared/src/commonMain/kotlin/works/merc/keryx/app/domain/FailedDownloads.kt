package works.merc.keryx.app.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import works.merc.keryx.app.core.CloudDownloadNotSavedException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KS_UNOBTAINABLE_AFTER_MS
import works.merc.keryx.app.core.KS_UNOBTAINABLE_MIN_FAILURES
import works.merc.keryx.app.core.KeryxException
import works.merc.keryx.app.core.Log

/**
 * `sync_state.ks_failed_downloads` ([works.merc.keryx.app.core.SYNC_STATE_KS_FAILED_DOWNLOADS]): the files of a generation
 * being left, or already left, whose download failed and has not succeeded since, by file name (which carries the
 * generation, but for a body file's); also the segments a base of a generation left names that were not there. It tells a file that merely failed now, which a generation is not left without, from one that cannot be
 * had ([isUnobtainable]), which must not keep this device in that generation for good ("Never pointed at again" in
 * `docs/sync-architecture.md`).
 *
 * Times are the server's, from the listing the download followed: this device's clock may be set forward, and would then
 * call a file unobtainable after a moment's failure.
 */
internal object FailedDownloads {
    private const val TAG = "Sync"
    private val json = Json { ignoreUnknownKeys = true }

    /** The first failure's time ([since]), and in how many syncs the download failed ([syncs]). */
    @Serializable
    data class Failure(val since: Long, val syncs: Int) {
        fun isUnobtainable(serverNow: Long): Boolean =
            syncs >= KS_UNOBTAINABLE_MIN_FAILURES && serverNow - since >= KS_UNOBTAINABLE_AFTER_MS
    }

    /**
     * Whether [failure] says something about the file asked for. Rejected credentials and a download this device could not
     * save do not; nor does unusable data or a newer format, which are dealt with on their own.
     */
    fun counts(failure: KeryxException): Boolean = failure is CloudStorageException && failure !is CloudDownloadNotSavedException

    /** The generation the delta, base or segment [name] is of; `null` for any other name, a body file's among them. */
    fun generationOf(name: String): String? = (TransportFileName.parse(name) ?: TransportFileName.parseSegment(name))?.generation

    /** Decodes [text]; anything unreadable (never expected) is no record, which only makes a file count anew. */
    fun decode(text: String?): Map<String, Failure> {
        if (text.isNullOrEmpty()) return emptyMap()
        return try {
            json.decodeFromString<Map<String, Failure>>(text).filterKeys { BodyFileName.parse(it) != null || generationOf(it) != null }
        } catch (e: Exception) {
            Log.warn(TAG, "Sync: the record of failed downloads is unreadable; dropping it: ${e.message}")
            emptyMap()
        }
    }

    fun encode(record: Map<String, Failure>): String? =
        if (record.isEmpty()) null else json.encodeToString(record.entries.sortedBy { it.key }.associate { it.key to it.value })

    /** [record] with one more sync in which each of [names] failed, at [serverNow]. */
    fun withFailures(record: Map<String, Failure>, names: Collection<String>, serverNow: Long): Map<String, Failure> =
        record + names.associateWith { name ->
            val before = record[name]
            // A server's clock set back must not leave a time in the future, from which no wait would ever pass.
            if (before == null) Failure(serverNow, 1) else Failure(minOf(before.since, serverNow), before.syncs + 1)
        }
}
