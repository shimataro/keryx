package works.merc.keryx.app.domain

import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_STATE_SHARED_SUBSCRIBED_PREFIX
import works.merc.keryx.app.core.valueOrNull
import works.merc.keryx.app.data.local.db.KeryxDatabase

/**
 * Subscribes to the feeds the user confirmed in the Apple share extension, one inbox entry at a time,
 * so that an entry applied again never subscribes a feed it has already subscribed.
 *
 * The app discards an entry only after subscribing it, and the two cannot be one write: an app that
 * ends in between applies the entry again. Subscribing it again would then beat an unsubscribe another
 * device made meanwhile (a later subscription wins), and bring the feed back. So each URL's
 * subscription writes a marker in its own transaction (`sync_state`, device-local), and a URL whose
 * marker is there is skipped: the marker is there exactly when the subscription committed.
 *
 * Whether a marker is there is read outside the transaction that writes it: only this class writes
 * markers, and the app applies entries one at a time.
 */
class SharedSubscriptions(
    private val feedRepository: FeedRepository,
    private val db: KeryxDatabase,
) {
    /**
     * Subscribes to [urls], confirmed in the inbox entry named [entry], skipping those already subscribed
     * for it. New feeds go at the end of the unfiled group, in order, with no tag.
     *
     * @return The outcome, a skipped URL counting as a success; [SubscribeOutcome.feedIds] holds only
     *   the feeds subscribed by this call.
     */
    suspend fun subscribe(entry: String, urls: List<String>): SubscribeOutcome {
        var skipped = 0
        val results = mutableListOf<Result<*>>()
        val feedIds = mutableListOf<String>()
        for (url in urls) {
            val marker = markerKey(entry, url)
            if (db.sync_stateQueries.get(marker).executeAsOneOrNull() != null) {
                skipped++
                continue
            }
            val result = feedRepository.subscribeFeedTracked(url, appliedMarker = marker).result
            results += result
            result.valueOrNull?.let { feedIds += it.id }
        }
        return SubscribeOutcome(
            successCount = skipped + feedIds.size,
            failCount = results.size - feedIds.size,
            firstError = results.filterIsInstance<Result.Err>().firstOrNull()?.exception,
            feedIds = feedIds,
        )
    }

    /** Deletes the markers of every entry but [entries], the ones still in the inbox. */
    fun forgetAllExcept(entries: Collection<String>) {
        val keep = entries.toSet()
        db.transaction {
            db.sync_stateQueries.keysWithPrefix(SYNC_STATE_SHARED_SUBSCRIBED_PREFIX).executeAsList()
                .filter { it.removePrefix(SYNC_STATE_SHARED_SUBSCRIBED_PREFIX).substringBefore('|') !in keep }
                .forEach { db.sync_stateQueries.delete(it) }
        }
    }

    internal companion object {
        /** The marker of [url] in [entry] (an entry's file name holds no `|`). */
        fun markerKey(entry: String, url: String) = "$SYNC_STATE_SHARED_SUBSCRIBED_PREFIX$entry|$url"
    }
}
