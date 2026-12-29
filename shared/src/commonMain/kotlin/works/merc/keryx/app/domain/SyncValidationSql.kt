package works.merc.keryx.app.domain

/**
 * The SQL and the pure checks behind "Validating Cloud Files" checks 5, 7, 8 and 9
 * (`docs/sync-architecture.md`). Pure — executed by
 * [works.merc.keryx.app.platform.TransportFiles.validate] on a read-only connection.
 */
object SyncValidationSql {

    private fun quote(identifier: String): String = "\"${identifier.replace("\"", "\"\"")}\""

    /**
     * The condition that is true for a value of [column] it must not hold: ids are non-empty text,
     * text is text, stamps and integers are integers, booleans are 0 or 1, counts are non-negative
     * integers, and a NOT NULL column holds no NULL (a nullable one may).
     */
    fun violation(column: ColumnSpec): String {
        val c = quote(column.name)
        val notNullViolation = when (column.kind) {
            ColumnKind.ID -> "typeof($c) <> 'text' OR $c = ''"
            ColumnKind.TEXT -> "typeof($c) <> 'text'"
            ColumnKind.INTEGER, ColumnKind.STAMP -> "typeof($c) <> 'integer'"
            ColumnKind.BOOLEAN -> "typeof($c) <> 'integer' OR $c NOT IN (0, 1)"
            ColumnKind.COUNT -> "typeof($c) <> 'integer' OR $c < 0"
            ColumnKind.BLOB -> "typeof($c) <> 'blob' OR length($c) = 0"
        }
        return if (column.notNull) "($notNullViolation)" else "($c IS NOT NULL AND ($notNullViolation))"
    }

    /**
     * A query returning the name of the first column of [table] holding a value it must not
     * ([violation]), or no row when every value is acceptable. One scan of the table.
     */
    fun typeViolationQuery(table: TableSpec): String {
        val cases = table.columns.joinToString(" ") { "WHEN ${violation(it)} THEN '${it.name}'" }
        val any = table.columns.joinToString(" OR ") { violation(it) }
        return "SELECT CASE $cases END FROM ${quote(table.name)} WHERE $any LIMIT 1"
    }

    /**
     * `PRAGMA table_xinfo` of [table]; its second column (index 1) is the column name. `table_xinfo`
     * rather than `table_info`, which leaves out generated columns — an extra column must not pass
     * check 5 by being generated.
     */
    fun tableInfoQuery(table: String): String = "PRAGMA table_xinfo(${quote(table)})"

    /**
     * Check 5: the first problem with [actualColumns] (table name to its columns, an empty set for a
     * table the file lacks) against [expected], or `null` when the file matches. Every expected table
     * and column must be present. With [rejectExtra], an expected table must also carry no column
     * beyond its spec: a correct writer bumps the transport version whenever it adds a column, so an
     * extra column at the same version means a broken file — and folding would silently drop it.
     * A pre-delta database passes `false`, since it legitimately has device-local columns (e.g.
     * `search_text`). Tables the expectation does not name are allowed either way. Names compare
     * case-insensitively, like SQLite's.
     */
    fun columnsProblem(expected: List<TableSpec>, actualColumns: Map<String, Set<String>>, rejectExtra: Boolean): String? {
        for (table in expected) {
            val actualNames = actualColumns[table.name].orEmpty()
            val actual = actualNames.map { it.lowercase() }.toSet()
            if (actual.isEmpty()) return "missing table ${table.name}"
            val missing = table.columnNames.firstOrNull { it.lowercase() !in actual }
            if (missing != null) return "missing column ${table.name}.$missing"
            if (rejectExtra) {
                val known = table.columnNames.map { it.lowercase() }.toSet()
                val extra = actualNames.firstOrNull { it.lowercase() !in known }
                if (extra != null) return "unexpected column ${table.name}.$extra"
            }
        }
        return null
    }

    /** One reference-closure check (check 9): [query] returns a row when a reference is dangling. */
    data class ClosureCheck(val description: String, val query: String)

    /**
     * Check 9: every feed's folder, every article's feed and every `feed_tags` row's feed and tag
     * is in the same file. A delta carries the rows its rows reference, so the merge never finds one
     * missing; a gap means the writer was broken.
     */
    val closureChecks: List<ClosureCheck> = listOf(
        ClosureCheck(
            "feeds.folder_id",
            "SELECT 1 FROM feeds f WHERE f.folder_id IS NOT NULL " +
                "AND NOT EXISTS (SELECT 1 FROM folders d WHERE d.id = f.folder_id) LIMIT 1",
        ),
        ClosureCheck(
            "articles.feed_id",
            "SELECT 1 FROM articles a WHERE NOT EXISTS (SELECT 1 FROM feeds f WHERE f.id = a.feed_id) LIMIT 1",
        ),
        ClosureCheck(
            "feed_tags.feed_id",
            "SELECT 1 FROM feed_tags ft WHERE NOT EXISTS (SELECT 1 FROM feeds f WHERE f.id = ft.feed_id) LIMIT 1",
        ),
        ClosureCheck(
            "feed_tags.tag_id",
            "SELECT 1 FROM feed_tags ft WHERE NOT EXISTS (SELECT 1 FROM tags t WHERE t.id = ft.tag_id) LIMIT 1",
        ),
    )

    /**
     * Check 9 on a transport file (version 2 on, which has the identity edge tables): as
     * [closureChecks], except that a feed's folder reference is also satisfied by reaching a folder row
     * of the file through the file's folder edges (`folder_v2_edges`, either direction, transitively)
     * — a raw assignment can name an alias of a folder identity whose row the sender no longer holds
     * (`DeltaExportSql.closureStatements` then carries the identity's edges and rows).
     */
    val transportClosureChecks: List<ClosureCheck> = listOf(
        ClosureCheck(
            "feeds.folder_id",
            "WITH RECURSIVE ks_adj(a, b) AS (SELECT v2_id, id FROM folder_v2_edges UNION SELECT id, v2_id FROM folder_v2_edges), " +
                "ks_reach(node) AS (SELECT id FROM folders UNION SELECT j.b FROM ks_reach r JOIN ks_adj j ON j.a = r.node) " +
                "SELECT 1 FROM feeds f WHERE f.folder_id IS NOT NULL " +
                "AND NOT EXISTS (SELECT 1 FROM ks_reach r WHERE r.node = f.folder_id) LIMIT 1",
        ),
    ) + closureChecks.filter { it.description != "feeds.folder_id" }

    /**
     * Check 7 for a transport file's bodies: returns a row when an article names no body and yet has a hash or a text, names
     * one without a hash, or carries the text of the other kind.
     */
    val bodyNameViolationQuery: String =
        "SELECT 1 FROM articles WHERE body_kind > 2 OR (body_kind = 0) <> (body_hash IS NULL) " +
            "OR (content IS NOT NULL AND body_kind <> 2) OR (content IS NULL AND summary IS NOT NULL AND body_kind <> 1) LIMIT 1"

    /**
     * The check of a file's [parts] (`ks_part` names), [bodyFiles] (`ks_body_file` names) and [packs] (the distinct
     * `body_locations.pack`): only a base names segments, those of its own generation, and body files, and every body is in
     * a body file.
     */
    fun partsProblem(name: TransportFileName, parts: List<String>, bodyFiles: List<String>, packs: List<String>): String? {
        if (name.kind != TransportFileKind.BASE && parts.isNotEmpty()) return "a ${name.kind.metaValue} carries ks_part rows"
        if (name.kind != TransportFileKind.BASE && bodyFiles.isNotEmpty()) return "a ${name.kind.metaValue} carries ks_body_file rows"
        if (bodyFiles.any { BodyFileName.parse(it) == null }) return "ks_body_file holds a malformed name"
        for (part in parts) {
            val segment = TransportFileName.parseSegment(part) ?: return "ks_part holds a malformed name"
            if (segment.generation != name.generation) return "ks_part names another generation"
        }
        if (packs.any { BodyFileName.parse(it) == null }) return "body_locations holds a malformed name"
        return null
    }

    /** Returns a row when a piece of a body in [table] (`body_locations`, or a body file's `bodies`) lies beyond its count. */
    fun pieceViolationQuery(table: String): String = "SELECT 1 FROM $table WHERE seq >= count LIMIT 1"

    /** The tables a segment may hold rows in; every other one is empty ([TransportFileKind.SEGMENT]). */
    private val SEGMENT_TABLES = setOf("articles", "body_locations", "ks_meta")

    /** Per table a segment must leave empty: a query returning a row when it does not. */
    val segmentRowChecks: List<Pair<String, String>> =
        TransportSchema.EXPECTED_TABLES.getValue(TransportSchema.VERSION).map { it.name }.filter { it !in SEGMENT_TABLES }
            .map { it to "SELECT 1 FROM $it LIMIT 1" }

    private val DECIMAL = Regex("^(0|[1-9][0-9]{0,17})$")

    /**
     * Check 8, `ks_meta` against the file name: every key is present, generation / device / kind /
     * number / created_at match [name], and format / created_at are decimal (format at least 1). Returns the first
     * problem, or `null`.
     */
    fun metaProblem(meta: Map<String, String>, name: TransportFileName): String? {
        val keys = TransportSchema.MetaKeys
        keys.ALL.firstOrNull { it !in meta }?.let { return "ks_meta lacks $it" }
        val format = meta.getValue(keys.FORMAT)
        if (!DECIMAL.matches(format) || format == "0") return "ks_meta.format is not a version"
        if (!DECIMAL.matches(meta.getValue(keys.CREATED_AT))) return "ks_meta.created_at is not a time"
        if (meta[keys.CREATED_AT] != name.createdAt.toString()) return "ks_meta.created_at does not match the file name"
        if (meta[keys.GENERATION] != name.generation) return "ks_meta.generation does not match the file name"
        if (meta[keys.DEVICE] != name.device) return "ks_meta.device does not match the file name"
        if (meta[keys.KIND] != name.kind.metaValue) return "ks_meta.kind does not match the file name"
        if (meta[keys.NUMBER] != name.number.toString()) return "ks_meta.number does not match the file name"
        return null
    }

    /**
     * Check 8, a file's coverage ([state], read from the file of `ks_meta.format` [format]): a delta's coverage tables
     * are empty; a base's vector names well-formed devices and its covered names are deltas of its own generation.
     * A base written in transport format 4 or later carries chains of 64 hex digits (an unknown, empty one allowed in
     * `ks_vector` only), a `ks_vector` head with a known chain at `seq` 1 or above (no writer records a known chain for
     * a device it has folded nothing of, and a fold would turn such a head into a checkpoint every reader rejects), and
     * `ks_seen` copies that are deltas of its own generation at their own `(device, seq)`, at or
     * below that device's head, and `ks_checkpoint` heads at or below their device's head (a losing fork is never above
     * the winner, and a fold's [CoverageState.combine] would otherwise move a head backward); one migrated from an earlier format knows no chain — every `ks_vector` chain empty, no
     * fork, no `ks_seen` or `ks_checkpoint` row. Values are already type-checked (check 7). Returns the first problem,
     * or `null`.
     */
    fun coverageProblem(name: TransportFileName, format: Long, state: CoverageState): String? {
        if (name.kind != TransportFileKind.BASE) {
            val kind = name.kind.metaValue
            if (state.heads.isNotEmpty()) return "a $kind carries ks_vector rows"
            if (state.covered.isNotEmpty()) return "a $kind carries ks_covered rows"
            if (state.seen.isNotEmpty()) return "a $kind carries ks_seen rows"
            if (state.checkpoints.isNotEmpty()) return "a $kind carries ks_checkpoint rows"
            return null
        }
        if (state.heads.keys.any { !TransportFileName.isSyncId(it) }) return "ks_vector names a malformed device"
        for (covered in state.covered.keys) {
            val parsed = TransportFileName.parse(covered) ?: return "ks_covered holds a malformed name"
            if (parsed.kind != TransportFileKind.DELTA) return "ks_covered names a base"
            if (parsed.generation != name.generation) return "ks_covered names another generation"
        }
        if (format < TransportSchema.FIRST_CHAINED_VERSION) {
            if (state.heads.values.any { it.chain != TransportChain.UNKNOWN }) return "an earlier-format base carries a chain"
            if (state.covered.values.any { it.fork }) return "an earlier-format base carries a fork"
            if (state.seen.isNotEmpty() || state.checkpoints.isNotEmpty()) return "an earlier-format base carries ks_seen or ks_checkpoint rows"
            return null
        }
        if (state.heads.values.any { it.chain != TransportChain.UNKNOWN && !TransportChain.isChain(it.chain) }) {
            return "ks_vector holds a malformed chain"
        }
        if (state.heads.values.any { it.chain != TransportChain.UNKNOWN && it.seq < 1 }) return "ks_vector holds a malformed head"
        for (copy in state.seen) {
            val parsed = TransportFileName.parse(copy.name) ?: return "ks_seen holds a malformed name"
            if (parsed.kind != TransportFileKind.DELTA) return "ks_seen names a base"
            if (parsed.generation != name.generation) return "ks_seen names another generation"
            if (parsed.device != copy.device || parsed.number != copy.seq) return "ks_seen disagrees with its name"
            if (!TransportChain.isChain(copy.chain)) return "ks_seen holds a malformed chain"
            if (copy.seq > (state.heads[copy.device]?.seq ?: 0L)) return "ks_seen lies beyond the vector"
        }
        for (head in state.checkpoints) {
            if (!TransportFileName.isSyncId(head.device)) return "ks_checkpoint names a malformed device"
            if (head.seq < 1 || !TransportChain.isChain(head.chain)) return "ks_checkpoint holds a malformed head"
            if (head.seq > (state.heads[head.device]?.seq ?: 0L)) return "ks_checkpoint lies beyond the vector"
        }
        return null
    }
}
