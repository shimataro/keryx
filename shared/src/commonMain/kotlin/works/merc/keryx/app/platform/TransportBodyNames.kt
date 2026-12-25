package works.merc.keryx.app.platform

import works.merc.keryx.app.core.ArticleBody
import works.merc.keryx.app.domain.ArticleBodyPiecesSql

/**
 * Names the bodies ([ArticleBody]) of a downloaded file that does not name them itself: a transport file before version 4,
 * or a pre-delta database. The merge ranks and places bodies by name only, so this runs right after the file's schema
 * has been brought up to date, before it is merged.
 *
 * The file is this device's own copy, open on one connection, so nothing changes a body between its read and its name.
 * Bodies are read as hexadecimal text, the one form in which [TransportConnection] returns bytes exactly (a TEXT value may
 * hold a NUL or invalid UTF-8), and in bounded pieces, since Android's `CursorWindow` holds 2 MiB.
 */
internal object TransportBodyNames {
    private const val PAGE_SIZE = 500

    /** Most body bytes read in one row, and in one query of several rows. */
    private const val CHUNK_BYTES = 256 * 1024

    private const val BODY = ArticleBodyPiecesSql.BODY

    /** [nameMissing] for the database at [path], if its articles have the columns; otherwise nothing is done. */
    fun nameMissing(path: String) {
        TransportConnections.open(path, TransportOpenMode.READ_WRITE).use { connection ->
            val columns = connection.queryRows("PRAGMA table_info(articles)").map { it[1] }
            if ("body_hash" in columns) connection.transaction { nameMissing(connection) }
        }
    }

    /** Names every body of [connection]'s `articles` that has no name. Run it inside a transaction. */
    fun nameMissing(connection: TransportConnection, pageSize: Int = PAGE_SIZE, chunkBytes: Int = CHUNK_BYTES) {
        var after = Long.MIN_VALUE
        while (true) {
            val page = connection.queryRows(
                "SELECT rowid, CASE WHEN content IS NOT NULL THEN ${ArticleBody.KIND_CONTENT} ELSE ${ArticleBody.KIND_SUMMARY} END, " +
                    "length($BODY) FROM articles WHERE rowid > $after AND body_hash IS NULL " +
                    "AND (content IS NOT NULL OR summary IS NOT NULL) ORDER BY rowid LIMIT $pageSize",
            ).map { Row(it[0]!!.toLong(), it[1]!!.toLong(), it[2]!!.toLong()) }
            if (page.isEmpty()) return
            after = page.last().rowid
            var next = 0
            while (next < page.size) {
                val group = mutableListOf(page[next++])
                var bytes = group.single().bytes
                while (next < page.size && bytes + page[next].bytes <= chunkBytes) {
                    bytes += page[next].bytes
                    group += page[next++]
                }
                if (bytes > chunkBytes) nameLarge(connection, group.single(), chunkBytes)
                else nameGroup(connection, group)
            }
        }
    }

    private class Row(val rowid: Long, val kind: Long, val bytes: Long)

    private fun nameGroup(connection: TransportConnection, group: List<Row>) {
        val bodies = connection.queryRows("SELECT rowid, hex($BODY) FROM articles WHERE rowid IN (${group.joinToString(",") { "${it.rowid}" }})")
            .associate { it[0]!!.toLong() to it[1].orEmpty() }
        group.forEach { store(connection, it, ArticleBody.hashOf(it.kind, bodies.getValue(it.rowid).hexToByteArray())) }
    }

    /** Hashes the body as its chunks are read, so memory holds one chunk of it, whatever its size. */
    private fun nameLarge(connection: TransportConnection, row: Row, chunkBytes: Int) {
        ArticleBodyPiecesSql.cut(row.rowid, row.bytes, chunkBytes.toLong()).forEach(connection::exec)
        val hash = ArticleBody.hashOfPieces(row.kind) { update ->
            for (start in ArticleBodyPiecesSql.starts(row.bytes, chunkBytes.toLong())) {
                update(connection.queryRows(ArticleBodyPiecesSql.read(start, "hex(piece)")).single().single().orEmpty().hexToByteArray())
            }
        }
        connection.exec(ArticleBodyPiecesSql.DROP)
        store(connection, row, hash)
    }

    private fun store(connection: TransportConnection, row: Row, hash: String) {
        // The hash is lowercase hexadecimal, so it needs no quoting.
        connection.exec("UPDATE articles SET body_kind = ${row.kind}, body_hash = '$hash' WHERE rowid = ${row.rowid}")
    }
}
