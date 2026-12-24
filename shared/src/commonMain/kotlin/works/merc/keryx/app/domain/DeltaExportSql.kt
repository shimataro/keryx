package works.merc.keryx.app.domain

import kotlinx.serialization.Serializable

/**
 * The SQL [works.merc.keryx.app.platform.DeltaExporter] runs to build a delta or a full send — see
 * "Sending" in `docs/sync-architecture.md`.
 *
 * Every statement runs on one connection whose `main` is the new, empty transport file
 * ([works.merc.keryx.app.platform.TransportFiles.createEmpty]) with the source database — the live
 * database for a delta, a `VACUUM INTO` copy of it for a full send — attached as [SOURCE] and, for a
 * full send, the file to leave out attached as [EXCEPT]. Only the transport columns
 * ([TransportSchema.SYNCED_TABLES]) are copied, listed explicitly, so `search_text`, the fetch
 * state and the bookkeeping never leave the device. A feed's `folder_id` / `folder_updated_at` are
 * the one exception to "as stored": they are taken from its raw assignment (see [source]).
 *
 * Both kinds end with [closureStatements]: every row a written row references (a feed's folder, an
 * article's feed, a `feed_tags` row's feed and tag) is written too, so the file passes "Validating
 * Cloud Files" check 9 and the receiving merge never finds a referenced row missing. An article or `feed_tags`
 * row whose feed or tag the source itself lacks is left out ([orphans]).
 *
 * Pure data, so both the statements and their order are the same on every platform.
 */
object DeltaExportSql {

    /** The alias the source database is attached under. */
    const val SOURCE = "src"

    /** The alias a full send's except-file is attached under. */
    const val EXCEPT = "ex"

    private val tables: Map<String, TableSpec> = TransportSchema.SYNCED_TABLES.associateBy { it.name }

    private fun table(name: String): TableSpec = tables.getValue(name)

    /** `ATTACH` of [path] as [alias]. SQLite has no bind parameter for it, so quotes are escaped. */
    fun attach(path: String, alias: String): String = "ATTACH DATABASE '${path.replace("'", "''")}' AS $alias"

    fun detach(alias: String): String = "DETACH DATABASE $alias"

    /**
     * `VACUUM INTO` of the connection's `main` into [destPath] — the full send's copy of the live
     * database. It refuses to write to an existing file, so the caller deletes [destPath] first; SQLite
     * has no bind parameter for the target either, so quotes are escaped.
     */
    fun vacuumInto(destPath: String): String = "VACUUM INTO '${destPath.replace("'", "''")}'"

    /**
     * The outbox high-water mark `S` of the source: `MAX(sync_outbox.seq)`, NULL (no row) when the
     * outbox is empty. Read inside the export's transaction, so it and the rows come from one snapshot.
     */
    const val HIGH_WATER_MARK_QUERY: String = "SELECT MAX(seq) FROM $SOURCE.sync_outbox"

    /**
     * The tables whose rows count towards a file's row counts: the synced tables, then the identity
     * edge tables — so a full send that carries only edges is not taken for an empty one (and left
     * unsent) while its synced rows are all identical to the except file's.
     */
    private val countedTables: List<String> = (TransportSchema.SYNCED_TABLES + TransportSchema.EDGE_TABLES).map { it.name }

    /** The row count of [table] in the transport file. */
    fun countQuery(table: String): String {
        require(table in countedTables) { "Not a synced or edge table: $table" }
        return "SELECT COUNT(*) FROM main.$table"
    }

    /** The synced tables, then the identity edge tables, in the order [countQuery] is reported. */
    val tableNames: List<String> = countedTables

    private fun columns(table: TableSpec, alias: String? = null): String =
        table.columnNames.joinToString(", ") { if (alias == null) it else "$alias.$it" }

    /** A feed's folder columns, which a file carries from the feed's raw assignment. */
    internal val FEED_FOLDER_COLUMNS = setOf("folder_id", "folder_updated_at")

    /** The article columns a light row leaves NULL. */
    internal val LIGHT_NULL_COLUMNS = setOf("content", "summary")

    /** Whether the row in [alias] of a full database holds the text of the body it names. */
    internal fun holdsBody(alias: String): String =
        "($alias.held_body_hash IS $alias.body_hash AND ${RowFold.hasText(alias)})"

    /** The transport table of feed identity edges (and the `sync_outbox.tbl` of a captured one). */
    private const val FEED_EDGES = "feed_edges"

    /** `(ks_v2_edge.kind, transport edge table)` of the two kinds of tag / folder identity edge. */
    private val EDGE_KIND_TABLES = listOf(
        ID_REMAP_KIND_FOLDER to "folder_v2_edges",
        ID_REMAP_KIND_TAG to "tag_v2_edges",
    )

    /**
     * Where [name]'s rows are read from in the source, as a `FROM` item named [name]. For `feeds`, the
     * folder assignment comes from the raw row (`ks_feed_folder_raw`) exactly as stored — the source of
     * truth, possibly naming a folder that is soft-deleted here, or an alias of a folder identity this
     * device holds no row for ([closureStatements]) — not from the resolved `feeds.folder_id`, which is
     * NULL whenever that folder is not alive: a receiver ranks the version it gets against its own
     * raw one ([MergeSql]), and [ReduceSql] folds raw versions, so a file must carry the raw value.
     * Every other table is read as it is stored.
     */
    private fun source(name: String): String {
        if (name == "articles") {
            // The text held may be an older body than the row names (held_body_hash): it then never leaves the device.
            val selected = table(name).columnNames.joinToString(", ") {
                if (it in LIGHT_NULL_COLUMNS) "CASE WHEN ${holdsBody("h")} THEN h.$it END AS $it" else "h.$it AS $it"
            }
            return "(SELECT $selected FROM $SOURCE.articles h) AS articles"
        }
        if (name != "feeds") return "$SOURCE.$name"
        val selected = table(name).columnNames.joinToString(", ") {
            if (it in FEED_FOLDER_COLUMNS) "r.$it AS $it" else "f.$it AS $it"
        }
        return "(SELECT $selected FROM $SOURCE.feeds f LEFT JOIN $SOURCE.ks_feed_folder_raw r ON r.feed_id = f.id) AS feeds"
    }

    /** The keys of [tbl]'s outbox entries up to [s] (`pk`; [column] picks `pk2` for `feed_tags`' tag). */
    private fun outboxKeys(tbl: String, s: Long, column: String = "pk"): String =
        "SELECT $column FROM $SOURCE.sync_outbox WHERE tbl = '$tbl' AND seq <= $s"

    /**
     * An ordinary delta up to the high-water mark [s]: the **current** row of every key with an
     * outbox entry `seq <= s`, then [closureStatements]. An article with no `heavy = 1` entry up to
     * [s] or after is written as a light row — `content` and `summary` NULL, every other column as stored, the body's name included:
     * the cloud has that body, since the change that made it was sent with it, and the receiver keeps the text it holds
     * until the one named arrives. An entry after [s] counts, since the row written is the current one: were it to name a
     * body only a later delta carries, the cloud would have a row whose body is nowhere should that delta never come. A body
     * in the cloud's body files already ([LOCATED]) is not written either, but its place ([bodyLocationStatement]).
     *
     * [preparationStatements] must have run. A key whose row does not exist (never expected: synced rows are never physically deleted) is
     * simply not written.
     */
    fun deltaStatements(s: Long): List<String> {
        require(s >= 0) { "Negative high-water mark" }
        return buildList {
            for (name in listOf("folders", "feeds", "tags")) {
                val spec = table(name)
                add(
                    "INSERT INTO main.$name (${columns(spec)}) " +
                        "SELECT ${columns(spec)} FROM ${source(name)} WHERE id IN (${outboxKeys(name, s)})",
                )
            }
            add(deltaArticles(s))
            val feedTags = table("feed_tags")
            add(
                "INSERT INTO main.feed_tags (${columns(feedTags)}) " +
                    "SELECT ${columns(feedTags, "ft")} FROM $SOURCE.feed_tags ft " +
                    "JOIN (SELECT DISTINCT pk, pk2 FROM $SOURCE.sync_outbox WHERE tbl = 'feed_tags' AND seq <= $s) k " +
                    "ON ft.feed_id = k.pk AND ft.tag_id = k.pk2",
            )
            val settings = table("global_settings")
            add(
                "INSERT INTO main.global_settings (${columns(settings)}) " +
                    "SELECT ${columns(settings)} FROM $SOURCE.global_settings WHERE key IN (${outboxKeys("global_settings", s)})",
            )
            addAll(closureStatements)
            addAll(capturedEdgeStatements(s))
            add(bodyLocationStatement)
        }
    }

    /**
     * The identity edges recorded in the outbox up to [s], written into the edge tables of an ordinary
     * delta: tag / folder edges (`tbl` `folder_v2_edges` / `tag_v2_edges`, `pk` the pre-upgrade id and
     * `pk2` the row id — see `ks_capture_v2_edge_insert`) and feed edges (`tbl` `feed_edges`, `pk` `a` and
     * `pk2` `b` — see `ks_capture_feed_edge_insert`, which records inside a merge too). `OR IGNORE`:
     * [closureStatements] may already have written the same tag / folder edge, and the outbox can hold
     * one edge more than once.
     */
    private fun capturedEdgeStatements(s: Long): List<String> = EDGE_KIND_TABLES.map { (_, edgeTable) ->
        "INSERT OR IGNORE INTO main.$edgeTable (v2_id, id) " +
            "SELECT pk, pk2 FROM $SOURCE.sync_outbox WHERE tbl = '$edgeTable' AND seq <= $s"
    } + ("INSERT OR IGNORE INTO main.$FEED_EDGES (a, b) " +
        "SELECT pk, pk2 FROM $SOURCE.sync_outbox WHERE tbl = '$FEED_EDGES' AND seq <= $s")

    /** Temp: the body files a delta may name as the place of a body ([preparationStatements]). */
    private const val USABLE = "ks_usable_pack"

    /** Temp: the bodies of heavy outbox entries whose every piece is in a file of [USABLE]. */
    private const val LOCATED = "ks_located"

    /** Temp: every outbox key once, by its first entry's `seq`, `heavy` if any entry is. */
    private const val SEND_KEY = "ks_send_key"

    /** Run before [deltaStatements] and [keyQuery], in the same transaction; [usable] are the body files that may be named. */
    fun preparationStatements(usable: Collection<BodyFileName>): List<String> = buildList {
        add("CREATE TEMP TABLE $USABLE (pack TEXT NOT NULL PRIMARY KEY) WITHOUT ROWID")
        for (names in usable.chunked(200)) add("INSERT INTO $USABLE (pack) VALUES " + names.joinToString { "('${it.fileName}')" })
        add("CREATE TEMP TABLE $LOCATED (hash TEXT NOT NULL PRIMARY KEY) WITHOUT ROWID")
        add(
            "INSERT OR IGNORE INTO $LOCATED (hash) SELECT l.hash FROM $SOURCE.ks_body_location l JOIN $USABLE u ON u.pack = l.pack " +
                "WHERE l.hash IN (SELECT a.body_hash FROM $SOURCE.articles a WHERE a.id IN " +
                "(SELECT pk FROM $SOURCE.sync_outbox WHERE tbl = 'articles' AND heavy = 1)) " +
                "GROUP BY l.hash, l.count HAVING COUNT(DISTINCT l.seq) = l.count",
        )
        add("CREATE TEMP TABLE $SEND_KEY (first INTEGER PRIMARY KEY, tbl TEXT, pk TEXT, pk2 TEXT, heavy INTEGER)")
        add("INSERT INTO $SEND_KEY SELECT MIN(seq), tbl, pk, pk2, MAX(heavy) FROM $SOURCE.sync_outbox GROUP BY tbl, pk, pk2")
    }

    /** The bytes the columns of the row of [table] in [alias] take, about. */
    private fun rowBytes(table: String, alias: String, except: Set<String> = emptySet()): String =
        table(table).columnNames.filterNot { it in except }.joinToString(" + ", "200 + ") { "COALESCE(LENGTH(CAST($alias.$it AS BLOB)), 0)" }

    /**
     * The next [limit] keys whose first entry is after [after], in that order: `first`, the bytes of its row about, those of
     * the text a delta would carry with it, and — for a row of a feed — that feed and the bytes of its row; for an article,
     * last, the body it names.
     */
    fun keyQuery(after: Long, limit: Int): String {
        val sizes = TransportSchema.SYNCED_TABLES.joinToString(" ") { spec ->
            val key = when (spec.name) {
                "feed_tags" -> "t.feed_id = k.pk AND t.tag_id = k.pk2"
                "global_settings" -> "t.key = k.pk"
                else -> "t.id = k.pk"
            }
            "WHEN '${spec.name}' THEN (SELECT ${rowBytes(spec.name, "t", LIGHT_NULL_COLUMNS)} FROM $SOURCE.${spec.name} t WHERE $key)"
        }
        return "SELECT k.first, COALESCE(CASE k.tbl $sizes END, 200), " +
            "CASE WHEN k.heavy = 1 AND ${holdsBody("a")} AND a.body_hash NOT IN (SELECT hash FROM $LOCATED) " +
            "THEN LENGTH(CAST(COALESCE(a.content, a.summary) AS BLOB)) ELSE 0 END, " +
            "f.id, ${rowBytes("feeds", "f")}, a.id, a.body_hash " +
            "FROM (SELECT * FROM $SEND_KEY WHERE first > $after ORDER BY first LIMIT $limit) k " +
            "LEFT JOIN $SOURCE.articles a ON k.tbl = 'articles' AND a.id = k.pk " +
            "LEFT JOIN $SOURCE.feeds f ON f.id = CASE k.tbl WHEN 'articles' THEN a.feed_id WHEN 'feed_tags' THEN k.pk END " +
            "ORDER BY k.first"
    }

    /**
     * Where the bodies are that the written articles name without carrying their text: of those left out for being in a body
     * file, the files a delta may name; of those this device was to send but does not hold, every place it knows.
     */
    private val bodyLocationStatement: String =
        "INSERT OR IGNORE INTO main.body_locations (hash, seq, count, pack) SELECT l.hash, l.seq, l.count, l.pack " +
            "FROM $SOURCE.ks_body_location l WHERE l.hash IN (SELECT m.body_hash FROM main.articles m " +
            "WHERE m.body_hash IS NOT NULL AND m.content IS NULL AND m.summary IS NULL AND m.id IN " +
            "(SELECT pk FROM $SEND_KEY WHERE tbl = 'articles' AND heavy = 1)) " +
            "AND (l.hash NOT IN (SELECT hash FROM $LOCATED) OR l.pack IN (SELECT pack FROM $USABLE))"

    /** In a full send: every place this device knows of the bodies the written articles name without carrying their text. */
    private const val FULL_BODY_LOCATIONS: String =
        "INSERT OR IGNORE INTO main.body_locations (hash, seq, count, pack) SELECT l.hash, l.seq, l.count, l.pack " +
            "FROM $SOURCE.ks_body_location l WHERE l.hash IN (SELECT m.body_hash FROM main.articles m " +
            "WHERE m.body_hash IS NOT NULL AND m.content IS NULL AND m.summary IS NULL)"

    private fun deltaArticles(s: Long): String {
        val spec = table("articles")
        val selected = spec.columnNames.joinToString(", ") {
            when (it) {
                in LIGHT_NULL_COLUMNS ->
                    "CASE WHEN k.heavy = 1 AND NOT COALESCE(a.body_hash IN (SELECT hash FROM $LOCATED), 0) THEN a.$it ELSE NULL END AS $it"
                else -> "a.$it"
            }
        }
        // One aggregate over the outbox rather than an EXISTS per article: the outbox has no index on
        // (tbl, pk).
        return "INSERT INTO main.articles (${columns(spec)}) " +
            "SELECT $selected FROM " +
            "(SELECT pk, MAX(heavy) AS heavy FROM $SOURCE.sync_outbox WHERE tbl = 'articles' AND pk IN (${outboxKeys("articles", s)}) GROUP BY pk) k " +
            "JOIN ${source("articles").removeSuffix("articles")}a ON a.id = k.pk"
    }

    /**
     * A full send: every synced row of the source, with bodies or, for those not held, their places
     * ([FULL_BODY_LOCATIONS]), then [closureStatements], then the identity edges ([edgeStatements]). With [withExcept], a
     * synced row identical on every transport column to the [EXCEPT] file's, and a tag / folder edge that file already carries, is left out (`EXCEPT`
     * compares NULLs as equal) — the receivers already get it from that file.
     */
    fun fullStatements(withExcept: Boolean): List<String> = buildList {
        for (spec in TransportSchema.SYNCED_TABLES) {
            val except = if (withExcept) " EXCEPT SELECT ${columns(spec)} FROM $EXCEPT.${spec.name}" else ""
            add("INSERT INTO main.${spec.name} (${columns(spec)}) SELECT ${columns(spec)} FROM ${source(spec.name)}$except")
        }
        add(FULL_BODY_LOCATIONS)
        addAll(closureStatements)
        addAll(edgeStatements(withExcept))
    }

    /**
     * Every identity edge of the source's `ks_v2_edge`, split by kind into `folder_v2_edges` /
     * `tag_v2_edges`, and of its `ks_feed_edge`, into `feed_edges` — the former less, with
     * [withExcept], those the [EXCEPT] file carries. Never the feed edges: that file is this device's own fold, which adds
     * the URL collisions it sees itself ([ReduceSql.feedUrlEdges]), so an edge in it may be in no file of the cloud. Written in full by full
     * sends (and so by the bases uploaded from one). The v2→v3 re-key creates its edges while capture is
     * still off, and every device makes a full send when it joins, so those reach the cloud that way. An
     * edge a pre-delta merge adds to a device that has already joined is recorded in the outbox
     * (`ks_capture_v2_edge_insert`) and rides in the next ordinary delta ([capturedEdgeStatements]); a
     * transport merge's edges come from a file the other devices receive too. An ordinary delta otherwise
     * carries only the edges its folder references need ([closureStatements]), and the feed edges in
     * its outbox. A feed edge is recorded in the outbox whenever it is added while capture is on, a
     * merge's included, so the full send carries the edges added before this device joined.
     */
    fun edgeStatements(withExcept: Boolean): List<String> = EDGE_KIND_TABLES.map { (kind, edgeTable) ->
        val except = if (withExcept) " EXCEPT SELECT v2_id, id FROM $EXCEPT.$edgeTable" else ""
        // OR IGNORE: the closure may already have written some of them (a folder reference's identity).
        "INSERT OR IGNORE INTO main.$edgeTable (v2_id, id) SELECT v2_id, id FROM $SOURCE.ks_v2_edge WHERE kind = '$kind'$except"
    } + "INSERT INTO main.$FEED_EDGES (a, b) SELECT a, b FROM $SOURCE.ks_feed_edge"

    /**
     * Writes every row the written rows reference and the file does not hold yet: feeds (of the
     * articles and `feed_tags` rows), tags (of the `feed_tags` rows), then folders (of the feeds,
     * including those just added) — in that order, since a feed added here can bring its folder. A
     * feed's folder is its raw one ([source]), so a folder soft-deleted here that a feed is still
     * assigned to is carried too.
     *
     * A raw assignment is kept as the file it came from wrote it, so it can name an id this device holds
     * no row for: an alias of a folder identity that a merge moved onto its canonical id
     * ([V2IdentitySql]), or one only another device's file used. For such a reference the file also
     * carries the reference's identity — every folder edge of `ks_v2_edge` in its connected component —
     * and the folder rows this device holds in that component, so the receiver can resolve it (check 9
     * accepts a reference that reaches a folder row of the file through the file's edges). The edges
     * first: the rows written after them would otherwise hide which references needed them. None of
     * this is subject to a full send's except file, as no closure row is.
     */
    val closureStatements: List<String> = run {
        val feeds = table("feeds")
        val tags = table("tags")
        val folders = table("folders")
        listOf(
            "INSERT INTO main.feeds (${columns(feeds)}) SELECT ${columns(feeds)} FROM ${source("feeds")} " +
                "WHERE id IN (SELECT feed_id FROM main.articles UNION SELECT feed_id FROM main.feed_tags) " +
                "AND id NOT IN (SELECT id FROM main.feeds)",
            "INSERT INTO main.tags (${columns(tags)}) SELECT ${columns(tags)} FROM $SOURCE.tags " +
                "WHERE id IN (SELECT tag_id FROM main.feed_tags) AND id NOT IN (SELECT id FROM main.tags)",
            "INSERT INTO main.folders (${columns(folders)}) SELECT ${columns(folders)} FROM $SOURCE.folders " +
                "WHERE id IN (SELECT folder_id FROM main.feeds WHERE folder_id IS NOT NULL) " +
                "AND id NOT IN (SELECT id FROM main.folders)",
            "$UNRESOLVED_FOLDER_IDENTITY INSERT OR IGNORE INTO main.folder_v2_edges (v2_id, id) " +
                "SELECT v2_id, id FROM $SOURCE.ks_v2_edge " +
                "WHERE kind = '$ID_REMAP_KIND_FOLDER' AND (id IN (SELECT node FROM ks_component) OR v2_id IN (SELECT node FROM ks_component))",
            "$UNRESOLVED_FOLDER_IDENTITY INSERT INTO main.folders (${columns(folders)}) SELECT ${columns(folders)} FROM $SOURCE.folders " +
                "WHERE id IN (SELECT node FROM ks_component) AND id NOT IN (SELECT id FROM main.folders)",
        )
    }

    /**
     * The connected component (`ks_component(node)`), over the source's folder edges, of every folder
     * id a written feed references and the file holds no row for — see [closureStatements].
     */
    // A getter, not an initialized property: closureStatements, initialized above, reads it.
    private val UNRESOLVED_FOLDER_IDENTITY: String get() =
        "WITH RECURSIVE ks_adj(a, b) AS (" +
            "SELECT v2_id, id FROM $SOURCE.ks_v2_edge WHERE kind = '$ID_REMAP_KIND_FOLDER' " +
            "UNION SELECT id, v2_id FROM $SOURCE.ks_v2_edge WHERE kind = '$ID_REMAP_KIND_FOLDER'), " +
            "ks_component(node) AS (" +
            "SELECT folder_id FROM main.feeds WHERE folder_id IS NOT NULL AND folder_id NOT IN (SELECT id FROM main.folders) " +
            "UNION SELECT j.b FROM ks_component c JOIN ks_adj j ON j.a = c.node)"

    /**
     * Rows of the transport file (as a `DELETE` or `SELECT` tail) that reference a feed or tag neither it nor the source
     * holds, once [closureStatements] have run: [description] for the log, [key] the two columns a [LeftOut] names it by.
     */
    data class Orphans(val table: String, val where: String, val description: String, val key: String) {
        /** The [LeftOut] keys of these rows in `main`. */
        val keyQuery: String get() = "SELECT $key FROM main.$table WHERE $where"
    }

    /**
     * A row left out as one of the [orphans]: an article by its id and guid (the id changes should its feed turn out to be
     * another one), a `feed_tags` row by its feed and tag.
     */
    @Serializable
    data class LeftOut(val table: String, val first: String, val second: String) {
        /**
         * Queues the row, now that it is an orphan no more: under whatever id it has now, so every tag assignment is queued,
         * which one run does for all of them.
         */
        val queueStatement: String
            get() = when (table) {
                "articles" -> "INSERT INTO sync_outbox (tbl, pk, heavy) SELECT 'articles', id, 1 FROM articles WHERE id = ? OR guid = ?"
                else -> "INSERT INTO sync_outbox (tbl, pk, pk2) SELECT 'feed_tags', feed_id, tag_id FROM feed_tags WHERE ? IS NOT NULL AND ? IS NOT NULL"
            }
    }

    /**
     * What is left out of every file rather than failing its export. Such a row can only have been written while foreign
     * keys were not enforced, shows nowhere in the app, and would be refused by every receiver — but failing the export
     * for it would stop this device's sends for good. It stays in the local database, and is sent once its feed or tag is
     * here (`DeltaSync.queueLeftOut`). Any other dangling reference still fails the export ([closureChecks]).
     */
    val orphans: List<Orphans> = listOf(
        Orphans("articles", "feed_id NOT IN (SELECT id FROM main.feeds)", "articles without their feed", "id, guid"),
        Orphans(
            "feed_tags",
            "feed_id NOT IN (SELECT id FROM main.feeds) OR tag_id NOT IN (SELECT id FROM main.tags)",
            "tag assignments without their feed or tag",
            "feed_id, tag_id",
        ),
    )

    /**
     * Run last: tables a platform's connection adds to every file it opens for writing — requery's
     * `android_metadata`, which would carry the device's locale into the cloud — are dropped from the
     * transport file. A no-op elsewhere.
     */
    val platformCleanupStatements: List<String> = listOf("DROP TABLE IF EXISTS main.android_metadata")

    /**
     * Check 9 on the transport file itself ([SyncValidationSql.closureChecks], qualified to `main`):
     * a dangling reference left after [closureStatements] means the source holds a reference to a
     * row it does not have, and receivers would reject the file as corrupt.
     */
    val closureChecks: List<SyncValidationSql.ClosureCheck> = SyncValidationSql.transportClosureChecks.map { check ->
        check.copy(query = qualifyMain(check.query))
    }

    private fun qualifyMain(query: String): String =
        listOf("feeds", "folders", "articles", "feed_tags", "tags", "folder_v2_edges").fold(query) { sql, name ->
            sql.replace(Regex("\\bFROM $name\\b"), "FROM main.$name")
        }
}
