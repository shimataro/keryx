package works.merc.keryx.app.domain

/**
 * The SQL [works.merc.keryx.app.platform.BaseExporter] builds a new generation's first base with — see "Sending" in
 * `docs/sync-architecture.md`: a snapshot of every row this device holds, without the bodies' texts, taken from the live
 * database in one transaction, and from it the segments and the directory.
 *
 * Every statement runs on one connection whose `main` is the file being written, with what it is written from attached as
 * [DeltaExportSql.SOURCE].
 */
object BaseExportSql {
    private const val SOURCE = DeltaExportSql.SOURCE

    /** In a snapshot only: the texts of bodies that were in no usable body file when it was taken. */
    const val LEFTOVER = "ks_leftover"

    /** Temp: every body whose text this device holds. */
    private const val HELD = "ks_held"

    /** About how much one place of a body takes in a file, its index included. */
    private const val PLACE_BYTES = 300

    private fun columns(name: String): String = TransportSchema.SYNCED_TABLES.single { it.name == name }.columnNames.joinToString(", ")

    /** The snapshot's rows, from the live database; [usable] are the body files that may be named for a body held here. */
    fun snapshotStatements(usable: Collection<BodyFileName>): List<String> = buildList {
        addAll(DeltaExportSql.usableStatements(usable))
        add("CREATE TEMP TABLE $HELD (hash TEXT NOT NULL PRIMARY KEY) WITHOUT ROWID")
        add("INSERT OR IGNORE INTO $HELD (hash) SELECT a.body_hash FROM $SOURCE.articles a WHERE ${DeltaExportSql.holdsBody("a")}")
        add(DeltaExportSql.locatedStatement("SELECT hash FROM $HELD"))
        addAll(DeltaExportSql.allRowsWithoutTexts)
        addAll(DeltaExportSql.closureStatements)
        addAll(DeltaExportSql.edgeStatements)
    }

    /**
     * Run once the orphans are out: where the bodies the snapshot's articles name are — of one held here, the usable files;
     * of any other, every place known — and the texts of the held ones that are in none.
     */
    val snapshotBodyStatements: List<String> = listOf(
        "INSERT OR IGNORE INTO main.body_locations (hash, seq, count, pack) SELECT l.hash, l.seq, l.count, l.pack " +
            "FROM $SOURCE.ks_body_location l WHERE l.hash IN (SELECT body_hash FROM main.articles) " +
            "AND (l.hash NOT IN (SELECT hash FROM $HELD) OR l.pack IN (SELECT pack FROM ${DeltaExportSql.USABLE}))",
        "CREATE TABLE main.$LEFTOVER (hash TEXT NOT NULL PRIMARY KEY, kind INTEGER NOT NULL, data BLOB NOT NULL)",
        "INSERT OR IGNORE INTO main.$LEFTOVER (hash, kind, data) " +
            "SELECT a.body_hash, a.body_kind, CAST(COALESCE(a.content, a.summary) AS BLOB) FROM $SOURCE.articles a " +
            "WHERE ${DeltaExportSql.holdsBody("a")} AND a.body_hash NOT IN (SELECT hash FROM ${DeltaExportSql.LOCATED}) " +
            "AND a.id IN (SELECT id FROM main.articles)",
    )

    /** Adds to a snapshot where its leftover texts are now, [usable] being the files that may be named. */
    fun leftoverPlaceStatements(usable: Collection<BodyFileName>): List<String> = DeltaExportSql.usableStatements(usable) + listOf(
        "INSERT OR IGNORE INTO main.body_locations (hash, seq, count, pack) SELECT l.hash, l.seq, l.count, l.pack " +
            "FROM $SOURCE.ks_body_location l WHERE l.hash IN (SELECT hash FROM main.$LEFTOVER) " +
            "AND l.pack IN (SELECT pack FROM ${DeltaExportSql.USABLE})",
    )

    /** A row while a leftover text is not wholly in body files. */
    const val UNPLACED_LEFTOVER_QUERY: String =
        "SELECT hash FROM main.$LEFTOVER WHERE hash NOT IN " +
            "(SELECT hash FROM main.body_locations GROUP BY hash, count HAVING COUNT(DISTINCT seq) = count) LIMIT 1"

    private fun quoted(id: String): String = "'${id.replace("'", "''")}'"

    /** The next [limit] articles after the id [after], in id order: the id and about how much it takes in a segment. */
    fun segmentKeyQuery(after: String?, limit: Int): String =
        "SELECT a.id, ${DeltaExportSql.rowBytes("articles", "a")} + " +
            "$PLACE_BYTES * (SELECT COUNT(*) FROM $SOURCE.body_locations l WHERE l.hash = a.body_hash) " +
            "FROM $SOURCE.articles a${after?.let { " WHERE a.id > ${quoted(it)}" }.orEmpty()} ORDER BY a.id LIMIT $limit"

    /** A segment of the articles after the id [after] up to [last]. */
    fun segmentStatements(after: String?, last: String): List<String> = listOf(
        "INSERT INTO main.articles (${columns("articles")}) SELECT ${columns("articles")} FROM $SOURCE.articles " +
            "WHERE id <= ${quoted(last)}${after?.let { " AND id > ${quoted(it)}" }.orEmpty()}",
        "INSERT INTO main.body_locations (hash, seq, count, pack) SELECT hash, seq, count, pack FROM $SOURCE.body_locations " +
            "WHERE hash IN (SELECT body_hash FROM main.articles)",
    )

    /** The directory: every row of the snapshot but the articles, and its vector. */
    val directoryStatements: List<String> =
        (TransportSchema.SYNCED_TABLES + TransportSchema.EDGE_TABLES).map { it.name to it.columnNames }.filter { it.first != "articles" }
            .plus("ks_vector" to listOf("device", "seq", "chain"))
            .map { (table, names) -> names.joinToString(", ").let { "INSERT INTO main.$table ($it) SELECT $it FROM $SOURCE.$table" } }

    fun partStatement(part: BasePart): String =
        "INSERT INTO main.ks_part (name, size, rows) VALUES ('${part.name.fileName}', ${part.size}, ${part.rows})"
}

/** A segment of a base as its directory names it: [size] in the cloud, holding [rows] articles. */
data class BasePart(val name: TransportFileName, val size: Long, val rows: Long)
