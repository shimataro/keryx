package works.merc.keryx.app.domain

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Which feeds a refresh or a subscription of this process has stored a response for, so a subscription that fetched ahead of
 * its write can tell that one did meanwhile. The stored values do not always show it: a feed may have no validators, or they
 * may have been withheld.
 *
 * Both write within [writing], and name the feed inside its transaction. From then until that is over its rows may or may not be
 * visible to others, so [Snapshot.of] tells nothing about the feed then, and whoever asks has to take it as changed.
 */
internal class ContentWrites {
    private data class Feed(val begun: Int = 0, val running: Int = 0)

    private val feeds = MutableStateFlow<Map<String, Feed>>(emptyMap())

    /**
     * Runs [block], the write's transaction, which passes the feed it writes to its parameter before it commits. A feed whose
     * transaction is rolled back counts as written too, which is only ever too careful.
     */
    inline fun <T> writing(block: (written: (String) -> Unit) -> T): T {
        val written = mutableListOf<String>()
        try {
            return block { feedId ->
                begin(feedId)
                written += feedId
            }
        } finally {
            written.forEach(::end)
        }
    }

    fun begin(feedId: String) = change(feedId) { Feed(it.begun + 1, it.running + 1) }

    fun end(feedId: String) = change(feedId) { it.copy(running = it.running - 1) }

    private fun change(feedId: String, change: (Feed) -> Feed) = feeds.update { it + (feedId to change(it[feedId] ?: Feed())) }

    /** Take it before reading the rows it is to be compared with later. */
    fun snapshot(): Snapshot {
        val now = feeds.value
        return Snapshot { id -> (now[id] ?: Feed()).takeIf { it.running == 0 }?.begun }
    }

    /** How many of them have written [feedId]. Exact within a write transaction, which none of them can overlap. */
    fun count(feedId: String): Int = feeds.value[feedId]?.begun ?: 0

    class Snapshot internal constructor(private val counts: (String) -> Int?) {
        /** How many of them had written [feedId], or `null` when one was just writing it. */
        fun of(feedId: String): Int? = counts(feedId)
    }
}
