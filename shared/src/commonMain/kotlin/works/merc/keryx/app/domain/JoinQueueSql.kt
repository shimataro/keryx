package works.merc.keryx.app.domain

/**
 * Queues everything a device holds in the outbox, in the transaction that joins a generation (`DeltaSync.join`), so that it is
 * sent as any change is: in deltas of limited size, one after another, less what the cloud turns out to have already
 * ([OutboxPruneSql]).
 *
 * The order is that of sending, so what others need first goes first: the identity edges, then the rows other rows refer to,
 * then the articles, the newest first. An article is queued as heavy: whether the cloud has its body is not known yet.
 */
object JoinQueueSql {
    val statements: List<String> = listOf(
        "INSERT INTO sync_outbox (tbl, pk, pk2) SELECT kind || '_v2_edges', v2_id, id FROM ks_v2_edge WHERE kind IN ('folder', 'tag')",
        "INSERT INTO sync_outbox (tbl, pk, pk2) SELECT 'feed_edges', a, b FROM ks_feed_edge",
        "INSERT INTO sync_outbox (tbl, pk) SELECT 'folders', id FROM folders",
        "INSERT INTO sync_outbox (tbl, pk) SELECT 'tags', id FROM tags",
        "INSERT INTO sync_outbox (tbl, pk) SELECT 'feeds', id FROM feeds",
        "INSERT INTO sync_outbox (tbl, pk, pk2) SELECT 'feed_tags', feed_id, tag_id FROM feed_tags",
        "INSERT INTO sync_outbox (tbl, pk) SELECT 'global_settings', key FROM global_settings",
        "INSERT INTO sync_outbox (tbl, pk, heavy) SELECT 'articles', id, 1 FROM articles ORDER BY COALESCE(published_at, created_at) DESC, id",
    )
}
