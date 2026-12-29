package works.merc.keryx.app

import works.merc.keryx.app.core.ArticleBody

/**
 * Platform-independent data for the outbox-prune smoke tests (`OutboxPruneSql`, run through
 * `DatabaseMerger.mergeTransport(main, transport, MergeSql.transport + OutboxPruneSql.statements)`), so that
 * desktop, Apple and Android each execute exactly the same scenario on their own SQLite.
 *
 * A test creates a local database of the current schema, runs [LOCAL_STATEMENTS] on it, creates a transport
 * file (which already has the transport schema) and runs [TRANSPORT_STATEMENTS] on that, merges, and then
 * compares `OUTBOX_QUERY` with [EXPECTED_OUTBOX].
 *
 * Every table's prune statement is covered: global settings, the feed links, a feed (its folder columns
 * compared through the raw-assignment join) and articles (a light entry, a heavy entry that is equal, a heavy
 * entry whose body is equal but whose row still differs — downgraded — and a heavy entry whose body differs).
 */
object OutboxPruneFixture {

    /** One line per remaining outbox entry: `tbl|pk|pk2|heavy` (`pk2` empty when NULL). */
    const val OUTBOX_QUERY: String =
        "SELECT tbl || '|' || pk || '|' || COALESCE(pk2, '') || '|' || heavy FROM sync_outbox ORDER BY 1"

    private const val FEED_F1_URL = "https://ex.com/f1"
    private const val FEED_F2_URL = "https://ex.com/f2"

    private fun article(id: String, content: String?, createdAt: Long, bodyAt: Long, named: String? = content, local: Boolean = true): String {
        val columns = listOf(
            "id", "feed_id", "guid", "url", "title", "summary", "content", "author", "published_at", "thumbnail_url",
            "is_read", "read_at", "is_starred", "starred_at", "cached_at", "updated_at", "created_at",
            "deleted_at", "deleted_updated_at", "body_updated_at", "body_kind", "body_hash", "deleted_cached_at",
        ) + if (local) listOf("held_body_hash") else emptyList()
        val hash = "'${ArticleBody.hashOf(named, null)}'"
        val values = listOf(
            "'$id'", "'f1'", "'g-$id'", "'https://ex.com/a/$id'", "'Article $id'", "NULL",
            content?.let { "'$it'" } ?: "NULL", "NULL", "50", "NULL",
            "0", "NULL", "0", "NULL", "10", "20", "$createdAt", "NULL", "NULL", "$bodyAt", "2", hash, "NULL",
        ) + if (local) listOf(hash) else emptyList()
        return "INSERT INTO articles (${columns.joinToString(", ")}) VALUES (${values.joinToString(", ")})"
    }

    private fun feed(id: String, url: String, title: String, updatedAt: Long, folderId: String?, folderAt: Long?): String =
        "INSERT INTO feeds (id, url, title, updated_at, created_at, sort_order, folder_id, folder_updated_at) VALUES " +
            "('$id', '$url', '$title', $updatedAt, 1, 0, ${folderId?.let { "'$it'" } ?: "NULL"}, ${folderAt ?: "NULL"})"

    /**
     * The local rows, then the outbox reset to exactly one entry per key (the capture triggers' own entries
     * are deleted first). Feed f1's raw folder assignment is set to d1 (stamp 7) after the insert, so the
     * triggers resolve `feeds.folder_id` / `folder_updated_at` from it; f2's raw row stays unassigned.
     */
    val LOCAL_STATEMENTS: List<String> = listOf(
        "INSERT INTO folders (id, name, sort_order, updated_at, created_at, name_updated_at, sort_order_updated_at) VALUES ('d1', 'D1', 0, 1, 1, 1, 1)",
        feed("f1", FEED_F1_URL, "Feed f1", 1, null, null),
        feed("f2", FEED_F2_URL, "Local f2", 9, null, null),
        "UPDATE ks_feed_folder_raw SET folder_id = 'd1', folder_updated_at = 7 WHERE feed_id = 'f1'",
        "INSERT INTO tags (id, name, sort_order, updated_at, created_at) VALUES ('t1', 't1', 0, 1, 1), ('t2', 't2', 0, 1, 1)",
        "INSERT INTO feed_tags (feed_id, tag_id, deleted_at, updated_at) VALUES ('f1', 't1', NULL, 5), ('f1', 't2', NULL, 5)",
        "INSERT INTO global_settings (key, value, updated_at) VALUES ('k1', 'same', 5), ('k2', 'local', 5)",
        article("a1", "body a1", createdAt = 1, bodyAt = 4),
        article("a2", "body a2", createdAt = 1, bodyAt = 4),
        article("a3", "body a3", createdAt = 1, bodyAt = 4),
        article("a4", "new body a4", createdAt = 1, bodyAt = 9),
        "DELETE FROM sync_outbox",
        "INSERT INTO sync_outbox (tbl, pk, pk2, heavy) VALUES " +
            "('global_settings', 'k1', NULL, 0), ('global_settings', 'k2', NULL, 0), " +
            "('feed_tags', 'f1', 't1', 0), ('feed_tags', 'f1', 't2', 0), " +
            "('feeds', 'f1', NULL, 0), ('feeds', 'f2', NULL, 0), " +
            "('articles', 'a1', NULL, 0), ('articles', 'a2', NULL, 1), ('articles', 'a3', NULL, 1), ('articles', 'a4', NULL, 1)",
    )

    /**
     * The transport file's rows. The cloud holds the same version of k1, the f1/t1 link, feed f1 (folder
     * columns included), and articles a1 (without a body: a light row), a2 (everything equal), and a3 (equal
     * body, later `created_at` — the merge keeps the earlier one, so the local row stays different); and
     * older versions of k2, the f1/t2 link, feed f2 and a4's body (the local rows win, so they differ from
     * the cloud's after the merge).
     */
    val TRANSPORT_STATEMENTS: List<String> = listOf(
        "INSERT INTO folders (id, name, sort_order, updated_at, created_at, name_updated_at, sort_order_updated_at) VALUES ('d1', 'D1', 0, 1, 1, 1, 1)",
        feed("f1", FEED_F1_URL, "Feed f1", 1, "d1", 7),
        feed("f2", FEED_F2_URL, "Cloud f2", 3, null, null),
        "INSERT INTO feed_tags (feed_id, tag_id, deleted_at, updated_at) VALUES ('f1', 't1', NULL, 5), ('f1', 't2', NULL, 3)",
        "INSERT INTO global_settings (key, value, updated_at) VALUES ('k1', 'same', 5), ('k2', 'cloud', 3)",
        article("a1", null, createdAt = 1, bodyAt = 4, named = "body a1", local = false),
        article("a2", "body a2", createdAt = 1, bodyAt = 4, local = false),
        article("a3", "body a3", createdAt = 5, bodyAt = 4, local = false),
        article("a4", "old body a4", createdAt = 1, bodyAt = 3, local = false),
    )

    /** What is left of the outbox after the merge, sorted as [OUTBOX_QUERY] sorts: the entries of rows that still differ. */
    val EXPECTED_OUTBOX: List<String> = listOf(
        "articles|a3||0",
        "articles|a4||1",
        "feed_tags|f1|t2|0",
        "feeds|f2||0",
        "global_settings|k2||0",
    )
}
