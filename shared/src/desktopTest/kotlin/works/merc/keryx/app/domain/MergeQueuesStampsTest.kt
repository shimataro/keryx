package works.merc.keryx.app.domain

import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.platform.DatabaseMerger
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A merge run with capture on passes on what it changes. The capture triggers do not watch `feeds.updated_at`,
 * `feeds.created_at` and `articles.created_at`, so the merge queues a row of which only those change itself.
 */
class MergeQueuesStampsTest {
    private val f = TransportFixtures

    private fun localDb(capture: Boolean = true, merging: Boolean = false): File = f.localDb(
        f.feed("f1", updatedAt = 100, createdAt = 100),
        f.article("a1", "f1", createdAt = 100, content = "body"),
    ).also {
        if (capture) f.exec(it, "UPDATE sync_capture SET enabled = 1")
        // Not through [TransportFixtures.exec], which clears the marker again.
        if (merging) f.connect(it).use { conn -> conn.createStatement().use { st -> st.execute("INSERT INTO sync_merging (flag) VALUES (1)") } }
    }

    private fun file(feedUpdatedAt: Long = 100, feedCreatedAt: Long = 100, articleCreatedAt: Long = 100): File = f.transportFile(
        f.deltaName(f.DEV_B, 1),
        f.feed("f1", updatedAt = feedUpdatedAt, createdAt = feedCreatedAt),
        f.article("a1", "f1", createdAt = articleCreatedAt, content = "body"),
    )

    private fun outbox(local: File) = f.rows(local, "SELECT tbl, pk, heavy FROM sync_outbox ORDER BY seq")

    @Test
    fun aFeedOfWhichOnlyTheContentStampMovesIsQueued() {
        val local = localDb()
        f.merge(local, file(feedUpdatedAt = 500))
        assertEquals(listOf("500"), f.rows(local, "SELECT updated_at FROM feeds"))
        assertEquals(listOf("feeds|f1|0"), outbox(local))
    }

    @Test
    fun aFeedOfWhichOnlyTheCreationTimeMovesIsQueued() {
        val local = localDb()
        f.merge(local, file(feedCreatedAt = 50))
        assertEquals(listOf("50"), f.rows(local, "SELECT created_at FROM feeds"))
        assertEquals(listOf("feeds|f1|0"), outbox(local))
    }

    @Test
    fun anArticleOfWhichOnlyTheCreationTimeMovesIsQueuedWithoutItsBody() {
        val local = localDb()
        f.merge(local, file(articleCreatedAt = 50))
        assertEquals(listOf("50"), f.rows(local, "SELECT created_at FROM articles"))
        assertEquals(listOf("articles|a1|0"), outbox(local))
    }

    @Test
    fun whatTheMergeDoesNotTakeIsNotQueued() {
        val local = localDb()
        f.merge(local, file())
        f.merge(local, file(feedUpdatedAt = 50, feedCreatedAt = 200, articleCreatedAt = 200))
        assertEquals(emptyList(), outbox(local))
    }

    /** What two devices pass on to each other comes to rest: a file merged again queues nothing. */
    @Test
    fun aFileMergedAgainQueuesNothing() {
        val local = localDb()
        val newer = file(feedUpdatedAt = 500, feedCreatedAt = 50, articleCreatedAt = 50)
        f.merge(local, newer)
        f.exec(local, "DELETE FROM sync_outbox")
        f.merge(local, newer)
        assertEquals(emptyList(), outbox(local))
    }

    @Test
    fun anOrdinaryReceiveQueuesNothing() {
        val local = localDb(merging = true)
        f.merge(local, file(feedUpdatedAt = 500, feedCreatedAt = 50, articleCreatedAt = 50))
        assertEquals(emptyList(), outbox(local))
    }

    @Test
    fun nothingIsQueuedWhileCaptureIsOff() {
        val local = localDb(capture = false)
        f.merge(local, file(feedUpdatedAt = 500, feedCreatedAt = 50, articleCreatedAt = 50))
        assertEquals(emptyList(), outbox(local))
    }

    /** The database an earlier version synced is taken in with capture on, by [MergeSql.all]. */
    @Test
    fun theMergeOfAPreDeltaDatabaseQueuesThemToo() {
        val local = localDb()
        val earlier = f.localDb(
            f.feed("f1", updatedAt = 500, createdAt = 50),
            f.article("a1", "f1", createdAt = 50, content = "body"),
        )
        DatabaseMerger.merge(local.absolutePath, earlier.absolutePath, KeryxDatabase.Schema.version, MergeSql.all)
        assertEquals(listOf("feeds|f1|0", "articles|a1|0"), outbox(local))
    }
}
