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
 * Only equality is tested; no winner is decided here. The one normalization is an article's `summary`,
 * compared against [SyncLww.normalizedSummary] of C, since the merge writes `summary` NULL once the article
 * has `content`.
 *
 * **Why this is safe.** R equal to C means R carries nothing the cloud's versions do not already add up to: C
 * is what they add up to, folded onto canonical ids (or, for `feed_tags`, one of the versions). Merging and folding
 * are idempotent, commutative and associative — every field group's last-write-wins and every `RowFold`
 * rule (earliest `created_at`, latest `cached_at` / `updated_at`, greatest `v2_id`) picks a least upper bound
 * — and every cloud version reaches every receiver ("No change is ever unreachable"), so a receiver ends in
 * the same state whether R is sent or not. A downgraded light row can never erase C's body: the body rank
 * puts any body above none before the stamp ([SyncLww.ARTICLE_BODY]), and the body itself arrives in C's
 * file.
 *
 * **Ordering.** The statements run after the identity steps have moved the outbox entries onto canonical
 * ids, and within the merge's write transaction, so no local write interleaves; a write after the commit
 * is recorded under a new `seq` and goes into the next delta. A rollback undoes the pruning with the merge.
 * They only update or delete `sync_outbox` rows, which have no constraint beyond their primary key, so they
 * cannot fail a constraint when [MergeFailureClassifier] re-runs the remaining statements.
 *
 * **Left alone:** a key with no cloud row (or one the file holds only under an alias the merge did not map
 * onto it); an article whose id the file does not hold itself, only under larger ids folded onto it (the
 * canonical article id is the smallest id present, so it must reach the cloud — see [articles]); identity edge entries (`folder_v2_edges`, `tag_v2_edges`, `feed_edges`), which are sent by
 * design; and the pre-delta merge (`MergeSql.all`) — `keryx.db.gz` never reaches a device that receives only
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

    /** An article column of C as compared with R: `summary` normalized as the merge writes it. */
    private fun cloudArticleColumn(column: String): String =
        if (column == "summary") "(${SyncLww.normalizedSummary("c")})" else "c.$column"

    /** The keys of [tbl]'s outbox entries, optionally only the heavy ones. */
    private fun outboxKeys(tbl: String, heavyOnly: Boolean = false): String =
        "SELECT pk FROM main.sync_outbox WHERE tbl = '$tbl'" + if (heavyOnly) " AND heavy = 1" else ""

    /**
     * Deletes [tbl]'s entries whose key's row in [localSource] (aliased `l`, with [extraJoin] after it)
     * equals the cloud's in [cloudSource] (aliased `c`), matched on [key]. Driven from the cloud rows, joined to main by its
     * primary key and limited to keys with an entry; the outbox has no index on `(tbl, pk)`, so the keys
     * are computed once and matched with `IN`.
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

    /** Every article column a light row carries, equal; `summary` of the cloud side as the merge writes it. */
    private val lightComparableEqual: String = equalOn(
        columnsOf("articles"),
        setOf("id") + DeltaExportSql.LIGHT_NULL_COLUMNS,
        cloud = ::cloudArticleColumn,
    )

    /** The body columns a heavy row adds, equal. */
    private val bodyEqual: String = equalOn(DeltaExportSql.LIGHT_NULL_COLUMNS.toList(), emptySet(), cloud = ::cloudArticleColumn)

    /**
     * Articles are compared in the form a send would carry: with no heavy entry the key goes out as a
     * light row, whose `content` and `summary` are NULL, so they are not compared — a light row equals a
     * light C, and against a C with a body it ranks lower in the body group (no body below any body), so
     * it changes nothing either way. With a heavy entry the body is compared too.
     *
     * The entry also stays unless the file holds a row under this very id. An article's canonical id is
     * the smallest id present for its key, so a row folded onto an id the cloud never held (this device's
     * own row is the smaller one) equals the cloud's mapped row in every column; dropping its entry would
     * leave the id on this device alone, and no other device would ever re-key onto it. For an exposed article that row
     * must hold the body itself ([HiddenArticleSql.keptByCloud], [folded] as there).
     */
    private fun articles(folded: Boolean): String = deleteMatching(
        tbl = "articles",
        cloudSource = FeedIdentitySql.cloudArticles,
        localSource = "main.articles l",
        key = "id",
        condition = """
            $lightComparableEqual
              AND (c.id NOT IN ($heavyArticleKeys) OR $bodyEqual)
              AND c.id IN (SELECT r.id FROM cloud.articles r)
              AND ${HiddenArticleSql.keptByCloud("l", folded)}
        """.trimIndent(),
    )

    /** Step 2 of the object KDoc: heavy article entries whose body the cloud already carries go light. */
    private val downgradeArticles: String =
        """
        UPDATE main.sync_outbox SET heavy = 0
        WHERE tbl = 'articles' AND heavy = 1 AND pk IN (
            SELECT c.id
            FROM ${FeedIdentitySql.cloudArticles} c
            JOIN main.articles l ON l.id = c.id
            WHERE c.id IN ($heavyArticleKeys)
              AND ${equalOn(SyncLww.ARTICLE_BODY.columns, emptySet(), cloud = ::cloudArticleColumn)}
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

    /** The statements, deletions before the downgrade (a deleted key needs no downgrade). */
    val statements: List<String> = statements(folded = false)

    /** [statements] after [MergeSql.transportFolded]. */
    val foldedStatements: List<String> = statements(folded = true)

    private fun statements(folded: Boolean): List<String> =
        listOf(folders, feeds, tags, articles(folded), downgradeArticles, feedTags, globalSettings)
}
