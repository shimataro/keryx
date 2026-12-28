package works.merc.keryx.app.data.local

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver

/**
 * Reads the stored bytes of article bodies (`content` / `summary`) without ever exceeding a byte budget or
 * Android's `CursorWindow` — shared by whatever walks many articles' bodies ([FtsManager]'s `search_text`
 * recomputation, `ArticleBodyHashes`, sync's `BodyUploader`).
 *
 * @param inlineBodyMaxBytes Longest body column, in bytes, read inline by [read] ([INLINE_BODY_MAX_BYTES] in
 * production); a test seam so the chunked path can be reached with a small body.
 */
internal class ArticleBodyReader(
    private val driver: SqlDriver,
    val inlineBodyMaxBytes: Long = INLINE_BODY_MAX_BYTES,
) {
    /**
     * The statement behind [read]. Parameters: 1–2 the inline bound in bytes, 3 the
     * remaining budget in bytes, 4 the article's rowid. Columns: the byte length of `content`, the
     * byte length of `summary` (each `NULL` for a `NULL` column), then each column's bytes
     * (`CAST(... AS BLOB)`) — both only when the row *fits*: each column at most the inline bound and
     * their total (`NULL` counting as 0) at most the remaining budget; otherwise both are `NULL` — and
     * last whether it fits (1/0). No row comes back when the article is gone.
     *
     * The size check and the read are one statement, so a body grown by a concurrent write between
     * them cannot slip past the bounds. Sizes are measured in bytes (`length(CAST(... AS BLOB))`), not
     * with `length()` on the text: for TEXT that counts only the characters before the first NUL, so a
     * multi-MiB body with an early NUL would be read inline and overflow Android's `CursorWindow` on
     * every call.
     */
    val rowSql: String = """
        SELECT cl, sl,
            CASE WHEN fits THEN c END,
            CASE WHEN fits THEN s END,
            fits
        FROM (
            SELECT cl, sl, c, s,
                coalesce(cl, 0) <= ? AND coalesce(sl, 0) <= ? AND coalesce(cl, 0) + coalesce(sl, 0) <= ? AS fits
            FROM (
                SELECT length(CAST(content AS BLOB)) AS cl, length(CAST(summary AS BLOB)) AS sl,
                    CAST(content AS BLOB) AS c, CAST(summary AS BLOB) AS s
                FROM articles WHERE rowid = ?
            )
        );
    """.trimIndent()

    /** One article's body as read by [rowSql]; [content] and [summary] are `null` unless [fits]. */
    class Body(val contentBytes: Long?, val summaryBytes: Long?, val content: ByteArray?, val summary: ByteArray?, val fits: Boolean) {
        val totalBytes: Long get() = (contentBytes ?: 0L) + (summaryBytes ?: 0L)
    }

    /** Reads the article at [rowid] with [rowSql] against [remaining] bytes; `null` when it is gone. */
    fun read(rowid: Long, remaining: Long): Body? {
        var body: Body? = null
        driver.executeQuery(
            identifier = null,
            sql = rowSql,
            mapper = { cursor ->
                if (cursor.next().value) {
                    body = Body(
                        contentBytes = cursor.getLong(0),
                        summaryBytes = cursor.getLong(1),
                        content = cursor.getBytes(2),
                        summary = cursor.getBytes(3),
                        fits = cursor.getLong(4) == 1L,
                    )
                }
                QueryResult.Unit
            },
            parameters = 4,
        ) {
            bindLong(0, inlineBodyMaxBytes)
            bindLong(1, inlineBodyMaxBytes)
            bindLong(2, remaining)
            bindLong(3, rowid)
        }
        return body
    }

    /**
     * Reads the stored bytes of one body column — `content`, `summary`, or [BODY] — of the article at [rowid] (for a row too large for [read]), in chunks of
     * [inlineBodyMaxBytes] bytes (`substr` over `CAST(... AS BLOB)`, so offsets and lengths count
     * bytes), concatenated; `null` when the column is `NULL` or the row is gone.
     *
     * The column is read as a BLOB rather than as TEXT: TEXT `substr` stops at the first NUL, which
     * would truncate a body whose first NUL lies past the first chunk — the conditional update in
     * [FtsManager.recomputePendingSearchText] compares the stored bytes, so it would never match and the row
     * would stay pending (and unindexed) forever. Byte chunks also keep a multibyte character split
     * across a chunk boundary intact; the bytes are decoded once, after assembly.
     *
     * The chunks are separate statements, so a concurrent write can leave the result mixed from two
     * versions (or `null` when the row went away) — harmless as long as the caller writes conditionally on
     * these bytes (such an update matches nothing), checks them against their hash, or reads them in one transaction.
     */
    fun readBytesInChunks(rowid: Long, column: String): ByteArray? {
        val chunks = mutableListOf<ByteArray>()
        var start = 1L
        while (true) {
            var chunk: ByteArray? = null
            driver.executeQuery(
                identifier = null,
                // `column` is one of the fixed names or [BODY], chosen by the caller, never input.
                sql = "SELECT substr(CAST($column AS BLOB), ?, ?) FROM articles WHERE rowid = ?;",
                mapper = { cursor ->
                    if (cursor.next().value) chunk = cursor.getBytes(0)
                    QueryResult.Unit
                },
                parameters = 3,
            ) {
                bindLong(0, start)
                bindLong(1, inlineBodyMaxBytes)
                bindLong(2, rowid)
            }
            val read = chunk ?: return if (chunks.isEmpty()) null else concat(chunks)
            chunks += read
            if (read.size < inlineBodyMaxBytes) return concat(chunks)
            start += inlineBodyMaxBytes
        }
    }

    private fun concat(chunks: List<ByteArray>): ByteArray {
        val out = ByteArray(chunks.sumOf { it.size })
        var offset = 0
        for (c in chunks) {
            c.copyInto(out, offset)
            offset += c.size
        }
        return out
    }

    companion object {
        /**
         * Longest body column, in bytes, read inline; a longer one is read in chunks of this many bytes
         * ([readBytesInChunks]). A row with both columns at the limit is 1 MiB, well under Android's
         * 2 MiB `CursorWindow`.
         */
        const val INLINE_BODY_MAX_BYTES = 512L * 1024

        /** The body of an article ([works.merc.keryx.app.core.ArticleBody]): `content`, or else `summary`. */
        const val BODY = "COALESCE(content, summary)"
    }
}
