package works.merc.keryx.app.domain

/**
 * The SQL [works.merc.keryx.app.platform.BaseExporter] builds a base with — see "Sending" and "Bases and Garbage
 * Collection" in `docs/sync-architecture.md`. A new generation's first one starts from a snapshot of every row this device
 * holds, without the bodies' texts, taken from the live database in one transaction; a fold's from the files folded into
 * one ([foldStatements]). From that the segments and the directory are written.
 *
 * Every statement runs on one connection whose `main` is the file being written, with what it is written from attached as
 * [DeltaExportSql.SOURCE].
 */
object BaseExportSql {
    private const val SOURCE = DeltaExportSql.SOURCE

    /** In a snapshot only (or what a fold has made one of, [foldStatements]): the texts of bodies that were in no usable body file when it was taken. */
    const val LEFTOVER = "ks_leftover"

    /**
     * Temp: every body whose text this device holds, with the rowid of each article that does. `body_hash` lies behind the
     * text in its row, so finding them reads every text; with the rowids that is done once.
     */
    private const val HELD = "ks_held"

    /** Temp: the body files sure to stay for now, and the bodies known to be wholly in them. */
    private const val STAYING = "ks_staying_pack"
    private const val FOUND = "ks_found"

    /** About how much one place of a body takes in a file, its index included. */
    private const val PLACE_BYTES = 300

    private fun columns(name: String): String = TransportSchema.SYNCED_TABLES.single { it.name == name }.columnNames.joinToString(", ")

    /** The snapshot's rows, from the live database; [usable] are the body files that may be named for a body held here. */
    fun snapshotStatements(usable: Collection<BodyFileName>): List<String> = buildList {
        addAll(DeltaExportSql.usableStatements(usable))
        add("CREATE TEMP TABLE $HELD (hash TEXT NOT NULL, article INTEGER NOT NULL, PRIMARY KEY (hash, article)) WITHOUT ROWID")
        add("INSERT OR IGNORE INTO $HELD (hash, article) SELECT a.body_hash, a.rowid FROM $SOURCE.articles a WHERE ${DeltaExportSql.holdsBody("a")}")
        add(DeltaExportSql.locatedStatement("SELECT hash FROM $HELD"))
        addAll(DeltaExportSql.allRowsWithoutTexts)
        addAll(DeltaExportSql.closureStatements)
        addAll(DeltaExportSql.edgeStatements)
    }

    /**
     * Run once the orphans are out: where the bodies the snapshot's articles name are — of one held here, the usable files;
     * of any other, those of [staying], or every place known when it is not wholly in them — and the texts of the held ones
     * that are in none.
     */
    fun snapshotBodyStatements(staying: Collection<BodyFileName>): List<String> = buildList {
        add("CREATE TEMP TABLE $STAYING (pack TEXT NOT NULL PRIMARY KEY) WITHOUT ROWID")
        for (some in staying.chunked(200)) add("INSERT INTO $STAYING (pack) VALUES " + some.joinToString { "('${it.fileName}')" })
        add("CREATE TEMP TABLE $FOUND (hash TEXT NOT NULL PRIMARY KEY) WITHOUT ROWID")
        add(
            "INSERT OR IGNORE INTO $FOUND (hash) SELECT hash FROM $SOURCE.ks_body_location WHERE pack IN (SELECT pack FROM $STAYING) " +
                "GROUP BY hash, count HAVING COUNT(DISTINCT seq) = count",
        )
        addAll(snapshotPlaceStatements)
    }

    private val snapshotPlaceStatements: List<String> = listOf(
        "INSERT OR IGNORE INTO main.body_locations (hash, seq, count, pack) SELECT l.hash, l.seq, l.count, l.pack " +
            "FROM $SOURCE.ks_body_location l WHERE l.hash IN (SELECT body_hash FROM main.articles) " +
            "AND CASE WHEN l.hash IN (SELECT hash FROM $HELD) THEN l.pack IN (SELECT pack FROM ${DeltaExportSql.USABLE}) " +
            "ELSE l.hash NOT IN (SELECT hash FROM $FOUND) OR l.pack IN (SELECT pack FROM $STAYING) END",
        "CREATE TABLE main.$LEFTOVER (hash TEXT NOT NULL PRIMARY KEY, kind INTEGER NOT NULL, data BLOB NOT NULL)",
        "INSERT OR IGNORE INTO main.$LEFTOVER (hash, kind, data) " +
            "SELECT a.body_hash, a.body_kind, CAST(COALESCE(a.content, a.summary) AS BLOB) FROM $HELD h CROSS JOIN $SOURCE.articles a " +
            "WHERE a.rowid = h.article AND h.hash NOT IN (SELECT hash FROM ${DeltaExportSql.LOCATED}) " +
            "AND a.id IN (SELECT id FROM main.articles)",
    )

    /**
     * Makes a snapshot of the file a fold folded its inputs into: the texts the articles carry are put beside, all of them,
     * and the segments [merged], folded in too, are named no more.
     */
    fun foldStatements(merged: Collection<TransportFileName>): List<String> = listOf(
        "CREATE TABLE main.$LEFTOVER (hash TEXT NOT NULL PRIMARY KEY, kind INTEGER NOT NULL, data BLOB NOT NULL)",
        "INSERT OR IGNORE INTO main.$LEFTOVER (hash, kind, data) SELECT body_hash, body_kind, CAST(COALESCE(content, summary) AS BLOB) " +
            "FROM main.articles WHERE body_hash IS NOT NULL AND (content IS NOT NULL OR summary IS NOT NULL)",
        "UPDATE main.articles SET content = NULL, summary = NULL WHERE content IS NOT NULL OR summary IS NOT NULL",
    ) + merged.map { "DELETE FROM main.ks_part WHERE name = '${it.fileName}'" }

    /** In what a fold that writes every segment anew has made one of: the bodies put into other body files. */
    private const val MOVED = "ks_moved"

    /** Temp: for each body wholly in body files that are there, into how many pieces the one copy kept is cut. */
    private const val CUT = "ks_cut"

    private fun names(files: Collection<BodyFileName>) = files.joinToString { "'${it.fileName}'" }

    /**
     * Run after [foldStatements] when every segment was folded in, so that the articles are all there are: of each body they
     * name only one place per piece is kept, in the files of [present], and no place of any other body. A body not wholly
     * in those keeps all its places.
     */
    fun chooseStatements(present: Collection<BodyFileName>): List<String> = DeltaExportSql.usableStatements(present) + listOf(
        "CREATE TABLE main.$MOVED (hash TEXT NOT NULL PRIMARY KEY)",
        "DELETE FROM main.body_locations WHERE hash NOT IN (SELECT body_hash FROM main.articles WHERE body_hash IS NOT NULL)",
        "CREATE TEMP TABLE $CUT (hash TEXT NOT NULL PRIMARY KEY, count INTEGER NOT NULL) WITHOUT ROWID",
        "INSERT INTO $CUT (hash, count) SELECT hash, MIN(count) FROM (SELECT hash, count FROM main.body_locations " +
            "WHERE pack IN (SELECT pack FROM ${DeltaExportSql.USABLE}) GROUP BY hash, count HAVING COUNT(DISTINCT seq) = count) GROUP BY hash",
        "DELETE FROM main.body_locations WHERE hash IN (SELECT hash FROM $CUT) AND (hash, seq, count, pack) NOT IN " +
            "(SELECT l.hash, l.seq, l.count, MIN(l.pack) FROM main.body_locations l JOIN $CUT c ON c.hash = l.hash AND c.count = l.count " +
            "WHERE l.pack IN (SELECT pack FROM ${DeltaExportSql.USABLE}) GROUP BY l.hash, l.seq, l.count)",
    )

    /**
     * After [chooseStatements], per body file, how many of its pieces are in use, without those a body has only a part of
     * its pieces in: such a body cannot be moved on this file's account alone.
     */
    const val PIECES_IN_USE_QUERY: String =
        "SELECT pack, COUNT(*) FROM main.body_locations GROUP BY pack HAVING pack NOT IN (SELECT pack FROM main.body_locations " +
            "WHERE hash IN (SELECT hash FROM main.body_locations GROUP BY hash HAVING COUNT(DISTINCT pack) > 1 OR COUNT(*) <> MAX(count)))"

    /** The bodies with a place in one of [files]. */
    fun bodiesInQuery(files: Collection<BodyFileName>): String =
        "SELECT DISTINCT hash FROM main.body_locations WHERE pack IN (${names(files)}) ORDER BY hash"

    /** After [chooseStatements], the bodies not wholly in files that are there and with a place in one of [lost]. */
    fun lostBodiesQuery(lost: Collection<BodyFileName>): String =
        "SELECT DISTINCT hash FROM main.body_locations WHERE pack IN (${names(lost)}) AND hash NOT IN (SELECT hash FROM $CUT) ORDER BY hash"

    /** The text an article carries, as a BLOB. */
    const val CARRIED_BODY = "CAST(COALESCE(content, summary) AS BLOB)"

    /** The articles carrying one of the bodies [hashes]: rowid, the body's hash and kind, and the size of [CARRIED_BODY]. */
    fun carriedBodiesQuery(hashes: List<String>): String =
        "SELECT rowid, body_hash, body_kind, LENGTH($CARRIED_BODY) FROM articles " +
            "WHERE body_hash IN (${hashes.joinToString { "'$it'" }}) AND (content IS NOT NULL OR summary IS NOT NULL)"

    /** Those of [hashes] whose text the snapshot keeps beside: rowid, hash, kind and size. */
    fun leftoversQuery(hashes: List<String>): String =
        "SELECT rowid, hash, kind, LENGTH(data) FROM $LEFTOVER WHERE hash IN (${hashes.joinToString { "'$it'" }})"

    const val NAMED_BODY_FILES_QUERY: String = "SELECT DISTINCT pack FROM body_locations"

    fun movedStatement(hashes: List<String>): String =
        "INSERT OR IGNORE INTO main.$MOVED (hash) VALUES " + hashes.joinToString { "('$it')" }

    /**
     * Replaces the places of the bodies recorded by [movedStatement] by those in [usable]; one not wholly in those keeps the
     * places it has.
     */
    fun moveStatements(usable: Collection<BodyFileName>): List<String> = DeltaExportSql.usableStatements(usable) + listOf(
        "DELETE FROM main.$MOVED WHERE hash NOT IN (SELECT l.hash FROM $SOURCE.ks_body_location l " +
            "WHERE l.hash IN (SELECT hash FROM main.$MOVED) AND l.pack IN (SELECT pack FROM ${DeltaExportSql.USABLE}) " +
            "GROUP BY l.hash, l.count HAVING COUNT(DISTINCT l.seq) = l.count)",
        "DELETE FROM main.body_locations WHERE hash IN (SELECT hash FROM main.$MOVED)",
        "INSERT OR IGNORE INTO main.body_locations (hash, seq, count, pack) SELECT l.hash, l.seq, l.count, l.pack " +
            "FROM $SOURCE.ks_body_location l WHERE l.hash IN (SELECT hash FROM main.$MOVED) " +
            "AND l.pack IN (SELECT pack FROM ${DeltaExportSql.USABLE})",
    )

    /** Run last when every segment was folded in: a body file none of the articles has a text in is named no more. */
    const val UNUSED_BODY_FILES_STATEMENT: String =
        "DELETE FROM main.ks_body_file WHERE name NOT IN " +
            "(SELECT pack FROM main.body_locations WHERE hash IN (SELECT body_hash FROM main.articles))"

    /** How many rows the segments named hold together. */
    const val PART_ROWS_QUERY: String = "SELECT COALESCE(SUM(rows), 0) FROM ks_part"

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

    /**
     * The directory: every row of the snapshot but the articles, what it covers, and the segments and body files it names
     * already, those the articles' texts are in added.
     */
    val directoryStatements: List<String> =
        (TransportSchema.SYNCED_TABLES + TransportSchema.EDGE_TABLES).map { it.name to it.columnNames }.filter { it.first != "articles" }
            .plus(TransportSchema.META_TABLES.filter { it.name != "ks_meta" }.map { it.name to it.columnNames })
            .plus(listOf(TransportSchema.KS_PART, TransportSchema.KS_BODY_FILE).map { it.name to it.columnNames })
            .map { (table, names) -> names.joinToString(", ").let { "INSERT INTO main.$table ($it) SELECT $it FROM $SOURCE.$table" } } +
            (
                "INSERT OR IGNORE INTO main.ks_body_file (name, size) SELECT DISTINCT pack, 0 FROM $SOURCE.body_locations " +
                    "WHERE hash IN (SELECT body_hash FROM $SOURCE.articles)"
                )

    /** The body files a directory names whose size it does not know. */
    const val UNKNOWN_SIZE_QUERY: String = "SELECT name FROM main.ks_body_file WHERE size = 0"

    fun sizeStatement(file: BodyFileName, size: Long): String =
        "UPDATE main.ks_body_file SET size = $size WHERE name = '${file.fileName}' AND size = 0"

    fun partStatement(part: BasePart): String =
        "INSERT INTO main.ks_part (name, size, rows) VALUES ('${part.name.fileName}', ${part.size}, ${part.rows})"
}

/** A segment of a base as its directory names it: [size] in the cloud, holding [rows] articles. */
data class BasePart(val name: TransportFileName, val size: Long, val rows: Long)
