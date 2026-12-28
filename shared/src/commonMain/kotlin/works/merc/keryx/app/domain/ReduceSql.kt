package works.merc.keryx.app.domain

/**
 * Folds one transport file, attached as `src`, into an accumulator transport file (`main`) — see
 * "Receiving" and "Bases and Garbage Collection" in `docs/sync-architecture.md`.
 *
 * Rows are matched **by primary key only**: there are no local guards and no name or URL
 * resolution here (those belong to each device's own merge, [MergeSql]), so two rows with the same
 * tag name but different ids simply both stay. Every field group is resolved with the same
 * last-write-wins order and value tie-break as [MergeSql] ([SyncLww]), which makes folding
 * idempotent, commutative and associative, and merging a fold equal to merging its inputs one by
 * one. Only whether the text of a body that lost is still there when a later row names it again without a text could depend
 * on the order, and no device writes such a row (`articles.insert`); the body's name never does.
 *
 * There are no special cases on top of the groups: an article's star ([SyncLww.ARTICLE_STAR]) and
 * deletion ([SyncLww.ARTICLE_DELETION]) are two independent groups, resolved like any other. The columns no group keys fold by the
 * rules [RowFold] shares with the identity steps: `created_at` takes the earliest value, an
 * article's `cached_at` and `updated_at` the latest and its `deleted_cached_at` the greatest non-NULL one, an article's
 * `summary` is dropped once it has `content`, and a body's text follows the row that names it.
 *
 * The identity edge tables (`folder_v2_edges`, `tag_v2_edges`) are a grow-only set and fold by
 * union ([edges]): every edge of `src`, plus the `(v2_id, id)` of every `src` tag or folder row that
 * carries a `v2_id`. The rows' own `v2_id` keeps only one value per id (the greatest), so without the
 * row-derived edges a fold of two files whose rows share an id but carry different `v2_id`s would
 * lose one of the two links; with them, a base built by folding keeps every input's edges.
 *
 * The feed identity edges (`feed_edges`, two feed ids that shared a `url`, `a < b`) fold by union as
 * well, plus every URL collision the fold sees ([feedUrlEdges]): two distinct feed ids sharing a `url`
 * between `src` and the accumulator, or within `src`. They are recorded before the feeds upsert can
 * change a `url`, since the fold still matches feeds by primary key only and keeps one `url` per id —
 * without that, an accumulator holding `a@X` folding a file that carries both `a@Y` and `b@X` would
 * have moved `a` away from `X` before the collision with `b@X` could be seen.
 *
 * A collision is seen only while both feeds still hold the url at the moment the fold (or a merge)
 * meets them: folding `a@X`, `a@Y` and `b@X` in that order records no edge, in the order `a@X`,
 * `b@X`, `a@Y` it does. This is the documented limit of feed identity discovery (see "Identities of
 * feeds and articles" in `docs/sync-architecture.md`), not something the fold can add: an edge comes
 * from two ids holding one url at the same time, never from a url's history. A fold and a merge of the
 * same files one by one in the same order agree either way.
 *
 * Columns are listed explicitly; both sides must be transport files of [TransportSchema.VERSION]. The coverage
 * tables (`ks_vector`, `ks_covered`, `ks_seen`, `ks_checkpoint`) are combined outside SQL, by [CoverageState.combine].
 */
object ReduceSql {

    private fun upsert(table: TableSpec, groups: List<LwwGroup>, extra: List<String> = emptyList()): String {
        val columns = table.columnNames.joinToString(", ")
        // An article's summary is dropped once it has content, as the merge does.
        val selected = table.columnNames.joinToString(", ") {
            if (table.name == "articles" && it == "summary") "${RowFold.articleSummary("")} AS summary" else it
        }
        val assignments = (groups.flatMap(SyncLww::upsertAssignments) + extra).joinToString(",\n    ")
        // `WHERE true` keeps SQLite from parsing ON CONFLICT as a join constraint of the SELECT.
        return """
            INSERT INTO main.${table.name} ($columns)
            SELECT $selected FROM src.${table.name} WHERE true
            ON CONFLICT(${table.primaryKey.joinToString(", ")}) DO UPDATE SET
                $assignments;
        """.trimIndent()
    }

    private fun table(name: String): TableSpec = TransportSchema.SYNCED_TABLES.first { it.name == name }

    private val folders = upsert(
        table("folders"),
        RowFold.FOLDER_GROUPS,
        listOf(RowFold.EARLIEST_CREATED_AT, RowFold.GREATEST_V2_ID),
    )

    // A transport file's feed row carries its folder assignment itself (no raw row).
    private val feeds = upsert(
        table("feeds"),
        RowFold.FEED_ROW_GROUPS + SyncLww.FEED_FOLDER,
        listOf(RowFold.EARLIEST_CREATED_AT),
    )

    private val tags = upsert(
        table("tags"),
        RowFold.TAG_GROUPS,
        listOf(RowFold.EARLIEST_CREATED_AT, RowFold.GREATEST_V2_ID),
    )

    private val articles = upsert(
        table("articles"),
        RowFold.ARTICLE_GROUPS,
        RowFold.TRANSPORT_TEXT_ASSIGNMENTS + RowFold.ARTICLE_EXTRA_ASSIGNMENTS,
    )

    private val feedTags = upsert(table("feed_tags"), listOf(SyncLww.FEED_TAG))

    private val globalSettings = upsert(table("global_settings"), listOf(SyncLww.GLOBAL_SETTING))

    /**
     * Unions `src`'s identity edges into `main`'s: its edge tables, and the `(v2_id, id)` of its
     * tag / folder rows that carry a `v2_id` (see the class comment). The edge tables' primary key is
     * the whole row, so `INSERT OR IGNORE` keeps one copy of each edge.
     */
    val edges: List<String> = listOf("folders" to "folder_v2_edges", "tags" to "tag_v2_edges").flatMap { (rows, edgeTable) ->
        listOf(
            "INSERT OR IGNORE INTO main.$edgeTable (v2_id, id) SELECT v2_id, id FROM src.$edgeTable",
            "INSERT OR IGNORE INTO main.$edgeTable (v2_id, id) SELECT v2_id, id FROM src.$rows WHERE v2_id IS NOT NULL",
        )
    }

    /**
     * Records into `main.feed_edges` every pair of distinct feed ids sharing a `url` — between `src`'s
     * feeds and the accumulator's, and within `src`'s — normalized `a < b` (see the class comment). Run
     * before [feeds], which may change the accumulator's `url`s. A collision within the accumulator was
     * recorded when its second feed was folded in (the accumulator starts empty).
     */
    val feedUrlEdges: List<String> = listOf(
        "INSERT OR IGNORE INTO main.feed_edges (a, b) SELECT MIN(s.id, m.id), MAX(s.id, m.id) " +
            "FROM src.feeds s JOIN main.feeds m ON m.url = s.url AND m.id <> s.id",
        "INSERT OR IGNORE INTO main.feed_edges (a, b) SELECT s1.id, s2.id " +
            "FROM src.feeds s1 JOIN src.feeds s2 ON s2.url = s1.url AND s1.id < s2.id",
    )

    /**
     * Unions `src`'s feed identity edges into `main`'s. Normalized `a < b` (and an edge of an id with
     * itself dropped), so a file's edge is kept once whichever way round it was written.
     */
    val feedEdges: String =
        "INSERT OR IGNORE INTO main.feed_edges (a, b) SELECT MIN(a, b), MAX(a, b) FROM src.feed_edges WHERE a <> b"

    /**
     * Unions the segments and body files `src` names and the places it knows bodies at into `main`'s: a segment holds rows of the base
     * naming it, so a fold of that base holds them by naming the segment too.
     */
    val parts: List<String> = TransportSchema.PART_TABLES.map { table ->
        val columns = table.columnNames.joinToString(", ")
        "INSERT OR IGNORE INTO main.${table.name} ($columns) SELECT $columns FROM src.${table.name}"
    }

    /** Folds `src`'s synced rows, identity edges and parts into `main`'s. */
    val all: List<String> =
        listOf(folders) + feedUrlEdges + listOf(feeds, tags, articles, feedTags, globalSettings) + edges + feedEdges + parts
}
