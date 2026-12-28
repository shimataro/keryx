package works.merc.keryx.app.domain

/**
 * Cuts one large article body into pieces of a temp table, so that it can be read piece by piece without ever being in the
 * app's memory whole. `substr` on the article's own column would read the body from the table again for every piece; here one
 * statement reads it once, and SQLite writes the pieces itself.
 *
 * SQLite still copies the body in memory once per piece, so the time grows faster than the size. That is kept on purpose:
 * on desktop, 64 MiB in pieces of 512 KiB took 0.15 s, and splitting the body in stages, which avoids the copies, was slower
 * at every size up to that.
 *
 * The table belongs to its connection: run [cut], the [read]s and [DROP] on one connection, and inside one transaction
 * where another writer could change the body meanwhile.
 */
internal object ArticleBodyPiecesSql {
    private const val TABLE = "temp.ks_body_piece"

    const val DROP = "DROP TABLE IF EXISTS $TABLE"

    /** The bytes of the body of a row of `articles`: `content`, or else `summary`. */
    const val BODY = "CAST(COALESCE(content, summary) AS BLOB)"

    /** Fills the table with the pieces of the body of the article at [rowid], [bytes] long, [pieceBytes] each. */
    fun cut(rowid: Long, bytes: Long, pieceBytes: Long): List<String> = listOf(
        DROP,
        "CREATE TABLE $TABLE (start INTEGER NOT NULL PRIMARY KEY, piece BLOB NOT NULL)",
        // The LIMIT keeps the inner query from being merged into the outer one, which would read the body once per piece.
        "INSERT INTO $TABLE (start, piece) " +
            "WITH RECURSIVE starts(start) AS (SELECT 1 UNION ALL SELECT start + $pieceBytes FROM starts WHERE start + $pieceBytes <= $bytes) " +
            "SELECT s.start, substr(b.body, s.start, $pieceBytes) " +
            "FROM (SELECT $BODY AS body FROM main.articles WHERE rowid = $rowid LIMIT 1) b CROSS JOIN starts s",
    )

    /** Where each piece starts, in order. */
    fun starts(bytes: Long, pieceBytes: Long): LongProgression = 1L..bytes step pieceBytes

    /** The piece that starts at [start], as [column] (`piece`, or an expression of it). */
    fun read(start: Long, column: String = "piece"): String = "SELECT $column FROM $TABLE WHERE start = $start"
}
