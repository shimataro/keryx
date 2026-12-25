package works.merc.keryx.app.data.local

import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import works.merc.keryx.app.core.ArticleBody
import works.merc.keryx.app.domain.ArticleBodyPiecesSql

/**
 * Computes `articles.held_body_hash` for the rows that have a text but no hash, those stored before version 4 (a migration
 * cannot compute a SHA-256), and names their body after it (`body_kind` / `body_hash`). Every later write stores the hash
 * with the text: a fetch computes it (`articles.insert`) and a merge takes it from the file.
 *
 * @param beforeWrite Test seam: runs after a batch has been read and hashed, before its write transaction.
 * @param batchMaxBytes Most body bytes read into one batch; a test seam so a batch can be cut short with small bodies.
 */
internal class ArticleBodyHashes(
    private val driver: SqlDriver,
    private val beforeWrite: suspend () -> Unit = {},
    private val batchMaxBytes: Long = BATCH_MAX_BYTES,
    inlineBodyMaxBytes: Long = ArticleBodyReader.INLINE_BODY_MAX_BYTES,
) {
    private val pieceBytes = inlineBodyMaxBytes
    private val bodies = ArticleBodyReader(driver, inlineBodyMaxBytes)
    private val transacter = object : TransacterImpl(driver) {}

    /** What one transaction stores: [rows] already read and hashed, or the one body too large for that, at [largeRowid]. */
    private class Batch(val rows: List<Hashed>, val largeRowid: Long? = null)

    private class Hashed(val rowid: Long, val content: ByteArray?, val summary: ByteArray?) {
        val kind: Long = ArticleBody.kindOf(content, summary)
        val hash: String? = ArticleBody.hashOfBytes(content, summary)
    }

    /**
     * Hashes every row that lacks one, in batches, and returns once none is left. Each batch is read and hashed outside
     * a transaction, so the write lock is held only to store the results, and a row is written only while it
     * still holds the bytes that were hashed. It always ends: a row whose write did not match was changed by another
     * writer, which stored that body's own hash, or is read again. A body too large to be held in memory is the exception: it is
     * hashed piece by piece inside its transaction, which is what keeps it from changing between the pieces and the write.
     *
     * The writes are wrapped in `sync_merging`, so nothing is recorded in the outbox: naming a body changes nothing
     * another device needs. They also notify no query listener, since no list or reader shows these columns.
     */
    suspend fun fillMissing() {
        while (true) {
            currentCoroutineContext().ensureActive()
            val batch = readBatch()
            if (batch.rows.isEmpty() && batch.largeRowid == null) return
            beforeWrite()
            transacter.transaction {
                driver.execute(null, "INSERT INTO sync_merging (flag) VALUES (1);", 0)
                batch.rows.forEach(::store)
                batch.largeRowid?.let(::hashAndStoreLarge)
                driver.execute(null, "DELETE FROM sync_merging;", 0)
            }
        }
    }

    private fun store(row: Hashed) {
        driver.execute(
            null,
            "UPDATE articles SET $NAME_ASSIGNMENTS WHERE rowid = ? AND held_body_hash IS NULL " +
                "AND CAST(content AS BLOB) IS ? AND CAST(summary AS BLOB) IS ?;",
            6,
        ) {
            bindLong(0, row.kind)
            bindString(1, row.hash)
            bindString(2, row.hash)
            bindLong(3, row.rowid)
            bindBytes(4, row.content)
            bindBytes(5, row.summary)
        }
    }

    /** Hashes and names the body of the row at [rowid], holding one piece of it at a time; nothing if it has a hash by now. */
    private fun hashAndStoreLarge(rowid: Long) {
        val (kind, bytes) = driver.executeQuery(
            identifier = null,
            sql = "SELECT CASE WHEN content IS NOT NULL THEN ${ArticleBody.KIND_CONTENT} ELSE ${ArticleBody.KIND_SUMMARY} END, " +
                "length(${ArticleBodyPiecesSql.BODY}) FROM articles " +
                "WHERE rowid = ? AND held_body_hash IS NULL AND (content IS NOT NULL OR summary IS NOT NULL);",
            mapper = { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0)!! to cursor.getLong(1)!! else null) },
            parameters = 1,
        ) { bindLong(0, rowid) }.value ?: return
        ArticleBodyPiecesSql.cut(rowid, bytes, pieceBytes).forEach { driver.execute(null, it, 0) }
        val hash = ArticleBody.hashOfPieces(kind) { update ->
            for (start in ArticleBodyPiecesSql.starts(bytes, pieceBytes)) {
                driver.executeQuery(
                    identifier = null,
                    sql = ArticleBodyPiecesSql.read(start),
                    mapper = { cursor ->
                        check(cursor.next().value) { "No piece of the body at $start" }
                        update(cursor.getBytes(0)!!)
                        QueryResult.Unit
                    },
                    parameters = 0,
                )
            }
        }
        driver.execute(null, ArticleBodyPiecesSql.DROP, 0)
        driver.execute(null, "UPDATE articles SET $NAME_ASSIGNMENTS WHERE rowid = ?;", 4) {
            bindLong(0, kind)
            bindString(1, hash)
            bindString(2, hash)
            bindLong(3, rowid)
        }
    }

    /** The next rows without a hash: at most [BATCH_SIZE], their bodies at most [batchMaxBytes]; or one larger body alone. */
    private fun readBatch(): Batch {
        var rowids = missing()
        while (rowids.isNotEmpty()) {
            val batch = mutableListOf<Hashed>()
            var remaining = batchMaxBytes
            for (rowid in rowids) {
                val body = bodies.read(rowid, remaining) ?: continue
                if (body.fits) {
                    batch += Hashed(rowid, body.content, body.summary)
                    remaining -= body.totalBytes
                    continue
                }
                if (batch.isEmpty()) return Batch(emptyList(), rowid)
                break
            }
            if (batch.isNotEmpty()) return Batch(batch)
            // Every listed row is gone (a feed merge deleted it): look again.
            rowids = missing()
        }
        return Batch(emptyList())
    }

    private fun missing(): List<Long> {
        val rowids = mutableListOf<Long>()
        driver.executeQuery(
            identifier = null,
            sql = "SELECT rowid FROM articles WHERE held_body_hash IS NULL AND (content IS NOT NULL OR summary IS NOT NULL) ORDER BY rowid LIMIT ?;",
            mapper = { cursor ->
                while (cursor.next().value) rowids += cursor.getLong(0)!!
                QueryResult.Unit
            },
            parameters = 1,
        ) { bindLong(0, BATCH_SIZE) }
        return rowids
    }

    private companion object {
        /** Names a row's body after its text (kind, hash) unless it has a name already, and records the text's hash. */
        const val NAME_ASSIGNMENTS = "body_kind = CASE WHEN body_hash IS NULL THEN ? ELSE body_kind END, body_hash = COALESCE(body_hash, ?), held_body_hash = ?"

        const val BATCH_SIZE = 200L
        const val BATCH_MAX_BYTES = 4L * 1024 * 1024
    }
}
