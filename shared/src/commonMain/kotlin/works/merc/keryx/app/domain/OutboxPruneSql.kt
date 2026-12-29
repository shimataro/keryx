package works.merc.keryx.app.domain

/**
 * Drops the `sync_outbox` entries a receive's merge has made redundant — see "Receiving" in
 * `docs/sync-architecture.md`. Run by `DeltaSync.mergeFolded` right after [MergeSql.transport], inside the
 * merge's transaction (`sync_merging` still set).
 *
 * A local change stays in the outbox until it is sent, even when the merge has since overwritten it with a
 * newer version from another device, or has brought in exactly the version this device holds. Sending the
 * row then changes nothing at any receiver, yet an ordinary delta carries the current row of every key with
 * an entry (an article's body included). So, for every key with an entry, the merged local row R is compared
 * with the cloud row C the merge read for the same id:
 *
 * 1. **Delete** — R, in the form a send carries, equals C on every column (`IS`, so NULLs compare equal; a
 *    feed's folder columns taken from its raw assignment, as [DeltaExportSql] writes them; an article with
 *    no heavy entry compared as the light row it would go out as, see [articles]): every entry of the key
 *    goes.
 * 2. **Downgrade** (articles only) — an entry left with `heavy = 1` whose body group
 *    ([SyncLww.ARTICLE_BODY]) equals C's becomes `heavy = 0`, so the delta carries a light row.
 *
 * Only equality is tested; no winner is decided here. Bodies are compared by their names (`body_kind`, `body_hash`); an
 * entry that would send a body, or where it is, goes only when C carries as much ([bodyCarried]).
 *
 * **Why this is safe.** R equal to C means R carries nothing the cloud's versions do not already add up to: C
 * is what they add up to, folded onto canonical ids (or, for `feed_tags`, one of the versions). Merging and folding
 * are idempotent, commutative and associative — every field group's last-write-wins and every `RowFold`
 * rule (earliest `created_at`, latest `cached_at` / `updated_at`, greatest `v2_id` / `deleted_cached_at`) picks a least upper bound
 * — and every cloud version reaches every receiver ("No change is ever unreachable"), so a receiver ends in
 * the same state whether R is sent or not. A downgraded light row can never erase C's body: it names that
 * body, and the text itself arrives in C's file or the body file it names.
 *
 * **Ordering.** The statements run after the identity steps have moved the outbox entries onto canonical
 * ids, and within the merge's write transaction, so no local write interleaves; a write after the commit
 * is recorded under a new `seq` and goes into the next delta. A rollback undoes the pruning with the merge.
 * They only update or delete `sync_outbox` rows, which have no constraint beyond their primary key, so they
 * cannot fail a constraint when [MergeFailureClassifier] re-runs the remaining statements.
 *
 * **Left alone:** a key with no cloud row (or one the file holds only under an alias the merge did not map
 * onto it); an article whose id the file does not hold itself, only under larger ids folded onto it (the
 * canonical article id is the smallest id present, so it must reach the cloud — see [articles]); feed edge entries
 * (`feed_edges`), since the receive's fold adds the URL collisions it sees itself ([ReduceSql.feedUrlEdges]), so an edge in
 * it may be in no file of the cloud — while a tag or folder edge it carries is in one, or follows from a row in one; and the pre-delta merge (`MergeSql.all`) — `keryx.db.gz` never reaches a device that receives only
 * deltas, so a row equal to it must still be sent.
 *
 * The cloud sources are the ones the merge reads: [V2IdentitySql.cloudTable] for tags and folders,
 * [FeedIdentitySql.CLOUD_FEEDS], [FeedIdentitySql.cloudArticles], `cloud.feed_tags` mapped onto canonical
 * ids ([MergeSql.cloudFeedTagsMapped]), and `cloud.global_settings`. The temp tables are emptied only at the start of
 * their own step, so they still hold the merge's rows here.
 */
object OutboxPruneSql {

    private val tables: Map<String, TableSpec> = TransportSchema.SYNCED_TABLES.associateBy { it.name }

    private fun columnsOf(name: String): List<String> = tables.getValue(name).columnNames

    /** `<R's column> IS <C's column>` for every column but [keys], ANDed. */
    private fun equalOn(
        columns: List<String>,
        keys: Set<String>,
        local: (String) -> String = { "l.$it" },
        cloud: (String) -> String = { "c.$it" },
    ): String = columns.filterNot { it in keys }.joinToString(" AND ") { "${local(it)} IS ${cloud(it)}" }

    /** The keys of [tbl]'s outbox entries, optionally only the heavy ones. */
    private fun outboxKeys(tbl: String, heavyOnly: Boolean = false): String =
        "SELECT pk FROM main.sync_outbox WHERE tbl = '$tbl'" + if (heavyOnly) " AND heavy = 1" else ""

    /**
     * Deletes [tbl]'s entries whose key's row in [localSource] (aliased `l`, with [extraJoin] after it)
     * equals the cloud's in [cloudSource] (aliased `c`), matched on [key]. Driven from the cloud rows, joined to main by its
     * primary key and limited to keys with an entry.
     */
    private fun deleteMatching(
        tbl: String,
        cloudSource: String,
        localSource: String,
        key: String,
        condition: String,
        extraJoin: String = "",
    ): String =
        """
        DELETE FROM main.sync_outbox
        WHERE tbl = '$tbl' AND pk IN (
            SELECT c.$key
            FROM $cloudSource c
            JOIN $localSource ON l.$key = c.$key
            $extraJoin
            WHERE c.$key IN (${outboxKeys(tbl)})
              AND $condition
        )
        """.trimIndent()

    private val folders: String = deleteMatching(
        tbl = "folders",
        cloudSource = V2IdentitySql.cloudTable("folders"),
        localSource = "main.folders l",
        key = "id",
        condition = equalOn(columnsOf("folders"), setOf("id")),
    )

    private val tags: String = deleteMatching(
        tbl = "tags",
        cloudSource = V2IdentitySql.cloudTable("tags"),
        localSource = "main.tags l",
        key = "id",
        condition = equalOn(columnsOf("tags"), setOf("id")),
    )

    private val feeds: String = deleteMatching(
        tbl = "feeds",
        cloudSource = FeedIdentitySql.CLOUD_FEEDS,
        localSource = "main.feeds l",
        extraJoin = "LEFT JOIN main.ks_feed_folder_raw r ON r.feed_id = l.id",
        key = "id",
        condition = equalOn(columnsOf("feeds"), setOf("id"), local = { if (it in DeltaExportSql.FEED_FOLDER_COLUMNS) "r.$it" else "l.$it" }),
    )

    /** The keys of the heavy article entries. */
    private val heavyArticleKeys: String = outboxKeys("articles", heavyOnly = true)

    /** Every article column a light row carries, equal. */
    private val lightComparableEqual: String = equalOn(
        columnsOf("articles"),
        setOf("id") + DeltaExportSql.LIGHT_NULL_COLUMNS,
    )

    /**
     * The bodies C says the place of every piece of, in files other than [gone]: some pieces alone would not give another
     * device the body, nor would a file that is not in the cloud any more.
     */
    private fun placed(gone: Collection<BodyFileName>): String =
        "SELECT p.hash FROM cloud.body_locations p" +
            (if (gone.isEmpty()) "" else " WHERE p.pack NOT IN (${gone.joinToString { "'${it.fileName}'" }})") +
            " GROUP BY p.hash, p.count HAVING COUNT(DISTINCT p.seq) = p.count"

    /** A place this device knows for R's body and the file does not say. */
    private const val PLACE_NOT_THERE =
        "SELECT 1 FROM main.ks_body_location p WHERE p.hash = l.body_hash AND NOT EXISTS (SELECT 1 FROM cloud.body_locations x " +
            "WHERE x.hash = p.hash AND x.seq = p.seq AND x.count = p.count AND x.pack = p.pack)"

    /**
     * Given two rows that name the same body: whether a heavy row of this device would add nothing. It would carry the text,
     * so C must have that or say which body files do; or, where R does not hold the text, every place this device knows, any
     * of which can be the only one left — other devices may have learned of none, or only of a file that is gone.
     */
    private fun bodyCarried(gone: Collection<BodyFileName>): String =
        "(${RowFold.hasText("c")} OR CASE WHEN ${DeltaExportSql.holdsBody("l")} THEN c.body_hash IN (${placed(gone)}) " +
            "ELSE NOT EXISTS ($PLACE_NOT_THERE) END)"

    /**
     * Articles are compared in the form a send would carry: with no heavy entry the key goes out as a
     * light row, whose `content` and `summary` are NULL, so they are not compared: it names the same body as C.
     * With a heavy entry C must carry the body's text, or its places, too ([bodyCarried]).
     *
     * The entry also stays unless the file holds a row under this very id. An article's canonical id is
     * the smallest id present for its key, so a row folded onto an id the cloud never held (this device's
     * own row is the smaller one) equals the cloud's mapped row in every column; dropping its entry would
     * leave the id on this device alone, and no other device would ever re-key onto it.
     */
    private fun articles(gone: Collection<BodyFileName>): String = deleteMatching(
        tbl = "articles",
        cloudSource = FeedIdentitySql.cloudArticles,
        localSource = "main.articles l",
        key = "id",
        condition = """
            $lightComparableEqual
              AND (c.id NOT IN ($heavyArticleKeys) OR ${bodyCarried(gone)})
              AND c.id IN (SELECT r.id FROM cloud.articles r)
        """.trimIndent(),
    )

    /** Step 2 of the object KDoc: heavy article entries whose body the cloud already carries go light. */
    private fun downgradeArticles(gone: Collection<BodyFileName>): String =
        """
        UPDATE main.sync_outbox SET heavy = 0
        WHERE tbl = 'articles' AND heavy = 1 AND pk IN (
            SELECT c.id
            FROM ${FeedIdentitySql.cloudArticles} c
            JOIN main.articles l ON l.id = c.id
            WHERE c.id IN ($heavyArticleKeys)
              AND ${equalOn(SyncLww.ARTICLE_BODY.columns, emptySet())}
              AND ${bodyCarried(gone)}
        )
        """.trimIndent()

    /**
     * `feed_tags`: the cloud links mapped onto canonical feed and tag ids exactly as [MergeSql]'s link merge
     * maps them. Several cloud links can map onto one key; a key goes when any of them equals R, since that
     * version is in the cloud.
     */
    private val feedTags: String =
        """
        DELETE FROM main.sync_outbox
        WHERE tbl = 'feed_tags' AND (pk, pk2) IN (
            SELECT l.feed_id, l.tag_id
            FROM (
                ${MergeSql.cloudFeedTagsMapped.replace("\n", "\n                ")}
            ) c
            JOIN main.feed_tags l ON l.feed_id = c.feed_id AND l.tag_id = c.tag_id
            WHERE ${equalOn(columnsOf("feed_tags"), setOf("feed_id", "tag_id"))}
        )
        """.trimIndent()

    private val globalSettings: String = deleteMatching(
        tbl = "global_settings",
        cloudSource = "cloud.global_settings",
        localSource = "main.global_settings l",
        key = "key",
        condition = equalOn(columnsOf("global_settings"), setOf("key")),
    )

    /** The tag and folder identity edges the file carries too. */
    private val v2Edges: List<String> = listOf("folder_v2_edges", "tag_v2_edges").map { edges ->
        "DELETE FROM main.sync_outbox WHERE tbl = '$edges' AND (pk, pk2) IN (SELECT e.v2_id, e.id FROM cloud.$edges e)"
    }

    /**
     * The statements, deletions before the downgrade (a deleted key needs no downgrade). [gone] are the body files the file
     * names that the listing does not show: a send that stood still for weeks can leave a row naming one, and the device it
     * came from receives that row too. A file only missing from a lagging listing costs a text sent twice.
     */
    fun statements(gone: Collection<BodyFileName> = emptyList()): List<String> =
        listOf(folders, feeds, tags, articles(gone), downgradeArticles(gone), feedTags, globalSettings) + v2Edges
}
