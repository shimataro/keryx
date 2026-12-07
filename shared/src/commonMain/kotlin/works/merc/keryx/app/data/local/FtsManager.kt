package works.merc.keryx.app.data.local

import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import works.merc.keryx.app.core.HtmlText
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.normalizeForSearch
import works.merc.keryx.app.core.runCatchingUnlessCancelled

/**
 * Manages the `articles_fts` FTS5 virtual table with raw SQL, deliberately
 * *outside* the SQLDelight-managed schema, so it is never part of a `.sq` file.
 * The live table is never dropped, and the index never leaves the device: sync's
 * transport files are built from the synced tables only (`DeltaExporter`).
 *
 * External-content FTS5 (`content='articles'`) keeps only the index; the text is
 * read from `articles.search_text` via rowid. New rows are indexed incrementally
 * ([indexMissing], after feed refresh / sync merge); the whole index is only
 * rebuilt in the rare healing passes ([rebuildIndex], daily idle).
 *
 * `articles.search_text` is device-local and never synced: an article whose body a sync merge
 * filled in or changed is listed in `ks_search_pending` (a newly merged one starts with `''`), and
 * [indexMissing] recomputes those rows' `search_text` before it indexes anything.
 *
 * `search_text` is stored folded for search ([HtmlText.toSearchText]). A row an earlier build wrote
 * unfolded is recognized by [UNNORMALIZED_SEARCH_TEXT_GLOB] and folded by the next [rebuildIndex], in a
 * pass of its own that never takes a row out of the index ([foldUnnormalizedSearchText]).
 *
 * @param beforePendingWrite Test seam: runs after a batch of rows — `ks_search_pending` rows, or rows
 * [foldUnnormalizedSearchText] folds — has been read and converted, before that batch's write
 * transaction — so a test can force a concurrent write into exactly that gap.
 * @param toSearchText The HTML → `search_text` conversion ([HtmlText.toSearchText] in production); a
 * test seam so a conversion failure can be forced.
 * @param inlineBodyMaxBytes Longest body column, in bytes, read inline with its pending batch
 * ([INLINE_BODY_MAX_BYTES] in production); a test seam so the chunked path can be reached with a
 * small body.
 * @param pendingBatchMaxBytes Most body bytes read into one pending batch ([PENDING_BATCH_MAX_BYTES] in
 * production); a test seam so a batch can be cut short by the budget with small bodies.
 */
class FtsManager internal constructor(
    private val driver: SqlDriver,
    private val beforePendingWrite: suspend () -> Unit,
    private val toSearchText: (String) -> String,
    private val inlineBodyMaxBytes: Long = INLINE_BODY_MAX_BYTES,
    private val pendingBatchMaxBytes: Long = PENDING_BATCH_MAX_BYTES,
) {
    constructor(driver: SqlDriver) : this(driver, beforePendingWrite = {}, toSearchText = HtmlText::toSearchText)

    /**
     * Opens SQLDelight transactions on [driver]. A raw `BEGIN` would not do: the JVM
     * `JdbcSqliteDriver` uses a fresh connection per statement outside a transaction.
     */
    private val transacter = object : TransacterImpl(driver) {}

    /**
     * Serializes the two index writers against each other. Without it, the daily idle
     * [rebuildIndex] can start moments before a user-triggered refresh's [indexMissing] — the idle
     * gate in `main.kt` is a lock-free check of `ActivityCenter`, so a refresh beginning just after
     * it passes is not seen. That overlap is always wasted work (a rebuild subsumes an incremental
     * insert) and, on a corpus whose rebuild holds the write lock longer than `busy_timeout`, the
     * loser throws a raw `SQLiteException` that no caller catches.
     *
     * This is mutual exclusion between *writers only*. Searches are deliberately not serialized
     * here: they rely on the rebuild being one atomic transaction plus `busy_timeout`, so a
     * reader waits rather than erroring and never observes a half-built index — as long as the
     * rebuild releases the write lock within `busy_timeout`. The database is in rollback-journal
     * mode, so a search that waits longer fails with `SQLITE_BUSY`, which `ArticleRepository.search`
     * turns into no results (its best-effort fallback).
     */
    private val indexWriteMutex = Mutex()

    /**
     * Startup: create the table on first run, then index any articles not yet in the index. This
     * backfills rows that were never indexed — e.g. articles fetched before the FTS feature existed,
     * or feeds whose refresh returned no new articles. Idempotent and cheap when nothing is missing
     * — [indexMissing]'s scan still runs every call, though, which is fine for a call site that runs
     * once per app launch (desktop's `main.kt`). For a call site that instead runs on every process
     * start — including a background wakeup with no new articles to backfill — see
     * [ensureIndexedIfTableAbsent].
     */
    suspend fun ensureIndexed() {
        createTable() // create on first run (IF NOT EXISTS otherwise)
        indexMissing()
    }

    /**
     * Cheaper counterpart to [ensureIndexed] for a call site that runs on **every process start**
     * rather than once per app launch — Android's `KeryxApplication.onCreate`, which also runs when
     * `WorkManager` wakes the process to run `FeedRefreshWorker` (up to ~96 times/day at the
     * platform's 15-minute minimum interval). [exists] is a single `sqlite_master` lookup, so once
     * the table has been created (the very first launch after install, or after a sync reset), every
     * later call is a cheap no-op instead of [indexMissing]'s `O(articles)` scan.
     *
     * This does not weaken indexing: backfill of new articles keeps happening through the normal
     * hot-path calls to [indexMissing] (feed refresh, sync merge) and the daily [rebuildIndex] heal —
     * this function's only job is guaranteeing the table exists and is backfilled *once* per
     * install, not re-scanning it on every wakeup that finds it already does.
     */
    suspend fun ensureIndexedIfTableAbsent() {
        if (exists()) return
        createTable()
        indexMissing()
    }

    /**
     * Incrementally indexes any articles not yet in the index, without touching already-indexed rows
     * and without ever wiping the index. Used after feed refresh / sync merge (in place of a full
     * [rebuildIndex]) so a concurrent search never observes an empty/absent index — new articles
     * simply become searchable once inserted. Requires the table to already exist (it always does
     * after startup [ensureIndexed]).
     *
     * First, still under the writer mutex, it recomputes `search_text` for the rows listed in
     * `ks_search_pending` ([recomputePendingSearchText]); a row still listed afterwards (its body
     * changed while it was being converted) is not indexed by this call, so an article is never
     * indexed with the `''` a merge gave it. The pending list is committed state, so work an earlier
     * call left undone — interrupted, or skipped for a concurrent change — is picked up by the next.
     *
     * An article a merge inserted without a body (`ks_search_awaiting_body`: a light row, whose body
     * travels in another file) is skipped while it is still bodiless: indexed now with `''`, it would
     * stay unsearchable by its body once that body arrived, since an indexed row is never revisited.
     * Once it has a body its marker is dropped and it is indexed like any new row. One that never
     * gets a body (the feed item has none) is indexed by the next [rebuildIndex].
     *
     * Content edits to *existing* rows (e.g. a feed re-publishing edited text, or a sync merge
     * changing a body — whose `search_text` is recomputed here) are not re-indexed — that row keeps
     * its old tokens until the next full [rebuildIndex] (the daily healing pass). Search judges every
     * candidate on the live text — the current title and `search_text` ([FtsSearch] /
     * `SearchQuery.matches`). A refresh writes `search_text` with the body, but after a merge changes a
     * body it holds the old text until this call recomputes it (or the next one, if this one fails), so
     * until then the row's body is judged on its old text. Once it is recomputed, until the rebuild a
     * term of 3 or more characters found only in the row's new text does not find it (the index does not hold it
     * yet), and one found only in its old text no longer does (the live-text check rejects it); text
     * the old and new versions share, and 2-character terms (matched on the live text with `LIKE`),
     * still find it. See "Delta sync: a row's search tokens are not replaced when its text changes"
     * in `docs/known-issues.md`.
     */
    suspend fun indexMissing(): Unit = indexWriteMutex.withLock {
        recomputePendingSearchText()
        driver.execute(
            null,
            """
                INSERT INTO articles_fts(rowid, title, search_text)
                SELECT a.rowid, a.title, a.search_text FROM articles a
                WHERE a.rowid NOT IN (SELECT id FROM articles_fts_docsize)
                  AND a.rowid NOT IN (SELECT rowid FROM ks_search_pending)
                  AND (a.content IS NOT NULL OR a.summary IS NOT NULL
                       OR a.id NOT IN (SELECT id FROM ks_search_awaiting_body));
            """.trimIndent(),
            0,
        )
        // A body has arrived (a merge, or this device's own refresh): the row no longer waits, and the
        // statement above already indexed it unless it is pending, in which case a later call does.
        driver.execute(
            null,
            """
                DELETE FROM ks_search_awaiting_body
                WHERE NOT EXISTS (
                    SELECT 1 FROM articles a
                    WHERE a.id = ks_search_awaiting_body.id AND a.content IS NULL AND a.summary IS NULL
                );
            """.trimIndent(),
            0,
        )
    }

    /**
     * One `ks_search_pending` row as read, with its article's body (`null` columns when it has none).
     * [content] and [summary] are the columns' stored bytes (`CAST(... AS BLOB)`), kept as read so the
     * conditional update compares exactly what was converted — whatever the text holds (a NUL, invalid
     * UTF-8) and however the driver would decode it.
     */
    private class PendingRow(val rowid: Long, val articleExists: Boolean, val content: ByteArray?, val summary: ByteArray?)

    /**
     * Recomputes `articles.search_text` ([HtmlText.toSearchText] of `content`, else `summary`, else
     * `''`) for every row in `ks_search_pending`, in batches ([readPendingBatch]: at most
     * [PENDING_BATCH_SIZE] rows and [PENDING_BATCH_MAX_BYTES] body bytes, or one larger row alone), in
     * one pass in rowid order. The pass ends only when no pending row is left after the last one read —
     * a batch cut short by the byte budget does not end it — and a row left pending is not revisited by
     * the same call; every batch holds at least one row, so this always ends.
     *
     * Each batch is read outside any transaction, converted, then written in one transaction whose
     * statements are all writes (no read inside it has to upgrade to a write lock — see "A concurrent
     * write can fail a read-then-write transaction" in `docs/known-issues.md`). A row's update is
     * conditional on `content` and `summary` still holding the bytes that were read (compared as
     * `CAST(... AS BLOB)`, so a NUL or invalid UTF-8 in the body compares exactly), and the row leaves
     * `ks_search_pending` only when that update matched: a body another writer (a refresh, a merge)
     * changed after the read stays pending, so neither a newer body nor a merge's re-registration is
     * ever discarded. A row whose conversion throws gets `''` (logged) rather than holding up the rest.
     * A pending row whose article no longer exists is just removed from the list.
     *
     * `search_text` is not one of the columns the capture trigger watches, so this records nothing
     * in `sync_outbox`.
     */
    private suspend fun recomputePendingSearchText() {
        var after = Long.MIN_VALUE
        while (true) {
            val batch = readPendingBatch(after, ::listPendingCandidates)
            if (batch.isEmpty()) return
            after = batch.last().rowid
            val texts = batch.map { row -> if (row.articleExists) plainTextOf(row) else null }
            beforePendingWrite()
            transacter.transaction {
                batch.forEachIndexed { index, row ->
                    val text = texts[index]
                    if (text == null) {
                        driver.execute(
                            null,
                            "DELETE FROM ks_search_pending WHERE rowid = ? AND NOT EXISTS (SELECT 1 FROM articles WHERE rowid = ?);",
                            2,
                        ) {
                            bindLong(0, row.rowid)
                            bindLong(1, row.rowid)
                        }
                        return@forEachIndexed
                    }
                    val updated = driver.execute(
                        null,
                        "UPDATE articles SET search_text = ? WHERE rowid = ? " +
                            "AND CAST(content AS BLOB) IS ? AND CAST(summary AS BLOB) IS ?;",
                        4,
                    ) {
                        bindString(0, text)
                        bindLong(1, row.rowid)
                        bindBytes(2, row.content)
                        bindBytes(3, row.summary)
                    }.value
                    if (updated > 0L) {
                        driver.execute(null, "DELETE FROM ks_search_pending WHERE rowid = ?;", 1) {
                            bindLong(0, row.rowid)
                        }
                    }
                }
            }
        }
    }

    private fun plainTextOf(row: PendingRow): String =
        convertedTextOf(row) ?: "".also {
            Log.warn(TAG, "indexing article rowid ${row.rowid} without body text")
        }

    /**
     * [toSearchText] of [row]'s body (`content`, else `summary`, else `''`), or `null` when the conversion
     * throws (logged) — so each caller decides what a failure means.
     */
    private fun convertedTextOf(row: PendingRow): String? {
        val html = (row.content ?: row.summary ?: return "").decodeToString()
        return runCatchingUnlessCancelled { toSearchText(html) }.getOrElse { e ->
            Log.warn(TAG, "search_text conversion failed for article rowid ${row.rowid}", e)
            null
        }
    }

    /**
     * Folds `search_text` of every article an earlier build stored it unfolded for
     * ([UNNORMALIZED_SEARCH_TEXT_GLOB]) and that is not in `ks_search_pending`, in rowid batches read like
     * the pending ones ([readPendingBatch], over [listUnnormalizedCandidates]), in one pass. Which rows
     * need it is read from the rows themselves, so no marker can fall out of step with them: the rows
     * written before the upgrade, and any written while an older build was in use again.
     *
     * Unlike the pending recompute this never touches `ks_search_pending`, so it never makes
     * [rebuildIndex] take a row out of the index: a row it leaves as it is stays indexed (from its
     * unfolded text) and a search candidate (`FtsSearch` keeps unfolded rows), and the next rebuild tries
     * it again. That is what happens when its body changed after the read — the update is conditional on
     * `content` and `summary` still holding the bytes read, as in [recomputePendingSearchText] — and when
     * its conversion throws: it is never given `''`. Each batch's write is one transaction of writes only,
     * after [beforePendingWrite].
     */
    private suspend fun foldUnnormalizedSearchText() {
        var after = Long.MIN_VALUE
        while (true) {
            val batch = readPendingBatch(after, ::listUnnormalizedCandidates)
            if (batch.isEmpty()) return
            after = batch.last().rowid
            val texts = batch.map { row -> if (row.articleExists) convertedTextOf(row) else null }
            if (texts.all { it == null }) continue
            beforePendingWrite()
            transacter.transaction {
                batch.forEachIndexed { index, row ->
                    val text = texts[index] ?: return@forEachIndexed
                    driver.execute(
                        null,
                        "UPDATE articles SET search_text = ? WHERE rowid = ? " +
                            "AND CAST(content AS BLOB) IS ? AND CAST(summary AS BLOB) IS ?;",
                        4,
                    ) {
                        bindString(0, text)
                        bindLong(1, row.rowid)
                        bindBytes(2, row.content)
                        bindBytes(3, row.summary)
                    }
                }
            }
        }
    }

    /**
     * The per-row read behind [readPendingBatch]. Parameters: 1–2 the inline bound in bytes, 3 the
     * remaining batch budget in bytes, 4 the article's rowid. Columns: the byte length of `content`, the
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
    internal fun pendingRowSql(): String = """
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

    /**
     * The next [PENDING_BATCH_SIZE] `ks_search_pending` rowids after [after], in rowid order, each with
     * whether its article exists — [recomputePendingSearchText]'s candidates for [readPendingBatch].
     */
    private fun listPendingCandidates(after: Long): List<Pair<Long, Boolean>> = queryCandidates(
        """
            SELECT p.rowid, a.rowid IS NOT NULL
            FROM ks_search_pending p LEFT JOIN articles a ON a.rowid = p.rowid
            WHERE p.rowid > ?
            ORDER BY p.rowid
            LIMIT ?;
        """.trimIndent(),
        after,
    )

    /**
     * The next [PENDING_BATCH_SIZE] rowids after [after], in rowid order, of articles whose `search_text`
     * is unfolded ([UNNORMALIZED_SEARCH_TEXT_GLOB]) and that are not in `ks_search_pending` —
     * [foldUnnormalizedSearchText]'s candidates for [readPendingBatch]. A rowid-range scan, so the whole
     * pass reads each article once.
     */
    private fun listUnnormalizedCandidates(after: Long): List<Pair<Long, Boolean>> = queryCandidates(
        """
            SELECT a.rowid, 1
            FROM articles a
            WHERE a.rowid > ?
              AND a.search_text GLOB '$UNNORMALIZED_SEARCH_TEXT_GLOB'
              AND a.rowid NOT IN (SELECT rowid FROM ks_search_pending)
            ORDER BY a.rowid
            LIMIT ?;
        """.trimIndent(),
        after,
    )

    /** Runs a candidate listing [sql] (parameters: the rowid to start after, the limit) for [after]. */
    private fun queryCandidates(sql: String, after: Long): List<Pair<Long, Boolean>> {
        val candidates = mutableListOf<Pair<Long, Boolean>>()
        driver.executeQuery(
            identifier = null,
            sql = sql,
            mapper = { cursor ->
                while (cursor.next().value) candidates += cursor.getLong(0)!! to (cursor.getLong(1) == 1L)
                QueryResult.Unit
            },
            parameters = 2,
        ) {
            bindLong(0, after)
            bindLong(1, PENDING_BATCH_SIZE.toLong())
        }
        return candidates
    }

    /**
     * Reads the next batch of rows after rowid [after] that [listCandidates] names: at most
     * [PENDING_BATCH_SIZE] rows whose bodies total at most [pendingBatchMaxBytes] bytes, so a run of large
     * bodies cannot exhaust the heap. Empty only when no candidate is left after [after].
     *
     * The candidates are listed first without their bodies; each existing article's body is then read
     * with [pendingRowSql] against the budget still left. A row that does not fit — its total over the
     * remaining budget, or a column over [inlineBodyMaxBytes] — ends the batch before it, so it heads the
     * next one; heading a batch, it is read alone, each column in chunks ([readBytesInChunks]) so no
     * single cursor row outgrows Android's `CursorWindow`. Every non-empty batch therefore holds at least
     * one row, and the caller's `after` strictly increases. A pending row whose article does not exist
     * costs nothing and is included as such.
     */
    private fun readPendingBatch(after: Long, listCandidates: (Long) -> List<Pair<Long, Boolean>>): List<PendingRow> {
        val candidates = listCandidates(after)
        val batch = mutableListOf<PendingRow>()
        var remaining = pendingBatchMaxBytes
        for ((rowid, exists) in candidates) {
            val read = if (exists) readPendingRow(rowid, remaining) else null
            if (read == null) {
                // No article (or it went away since the listing): the write step only drops the entry,
                // and only if the article is still absent then.
                batch += PendingRow(rowid, articleExists = false, content = null, summary = null)
                continue
            }
            if (read.fits) {
                batch += PendingRow(rowid, articleExists = true, content = read.content, summary = read.summary)
                remaining -= read.totalBytes
                continue
            }
            if (batch.isEmpty()) {
                batch += PendingRow(
                    rowid,
                    articleExists = true,
                    content = readBytesInChunks(rowid, "content"),
                    summary = readBytesInChunks(rowid, "summary"),
                )
            }
            break
        }
        return batch
    }

    /** One article's body as read by [pendingRowSql]; [content] and [summary] are `null` unless [fits]. */
    private class PendingBody(val contentBytes: Long?, val summaryBytes: Long?, val content: ByteArray?, val summary: ByteArray?, val fits: Boolean) {
        val totalBytes: Long get() = (contentBytes ?: 0L) + (summaryBytes ?: 0L)
    }

    /** Reads the article at [rowid] with [pendingRowSql] against [remaining] bytes; `null` when it is gone. */
    private fun readPendingRow(rowid: Long, remaining: Long): PendingBody? {
        var body: PendingBody? = null
        driver.executeQuery(
            identifier = null,
            sql = pendingRowSql(),
            mapper = { cursor ->
                if (cursor.next().value) {
                    body = PendingBody(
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
     * Reads the stored bytes of one body column of the article at [rowid] (for a row too large to read
     * inline with its batch — see [readPendingBatch]), in chunks of
     * [inlineBodyMaxBytes] bytes (`substr` over `CAST(... AS BLOB)`, so offsets and lengths count
     * bytes), concatenated; `null` when the column is `NULL` or the row is gone.
     *
     * The column is read as a BLOB rather than as TEXT: TEXT `substr` stops at the first NUL, which
     * would truncate a body whose first NUL lies past the first chunk — the conditional update in
     * [recomputePendingSearchText] compares the stored bytes, so it would never match and the row
     * would stay pending (and unindexed) forever. Byte chunks also keep a multibyte character split
     * across a chunk boundary intact; the bytes are decoded once, after assembly ([plainTextOf]).
     *
     * The chunks are separate statements, so a concurrent write can leave the result mixed from two
     * versions (or `null` when the row went away) — harmless, since the conditional update then
     * matches nothing and the row stays pending.
     */
    private fun readBytesInChunks(rowid: Long, column: String): ByteArray? {
        val chunks = mutableListOf<ByteArray>()
        var start = 1L
        while (true) {
            var chunk: ByteArray? = null
            driver.executeQuery(
                identifier = null,
                // `column` is one of two fixed names chosen by this class, never input.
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

    fun exists(): Boolean {
        var found = false
        driver.executeQuery(
            identifier = null,
            sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name='articles_fts';",
            mapper = { cursor ->
                found = cursor.next().value
                QueryResult.Unit
            },
            parameters = 0,
        )
        return found
    }

    fun createTable() {
        driver.execute(
            identifier = null,
            sql = """
                CREATE VIRTUAL TABLE IF NOT EXISTS articles_fts USING fts5(
                    title, search_text,
                    content='articles', content_rowid='rowid',
                    tokenize='trigram'
                );
            """.trimIndent(),
            parameters = 0,
        )
    }

    /**
     * Rebuilds the full-text index from the current articles, including removing entries for deleted articles.
     *
     * `'rebuild'` indexes every article's current `search_text`, so it first recomputes the rows
     * listed in `ks_search_pending` ([recomputePendingSearchText]) — otherwise a merged article whose
     * recompute an earlier call left undone would be indexed with its `''`, and the next
     * [indexMissing] would recompute it but never index it (it is already in the index), leaving its
     * body unsearchable until the next day's rebuild.
     *
     * A row still pending after the recompute (its body changed while it was being converted) is
     * then taken back out of the index, in the same transaction as `'rebuild'`: there its `title` and
     * `search_text` are exactly what `'rebuild'` just indexed, as an external-content `'delete'`
     * requires. The next [indexMissing] recomputes and indexes it. The transaction's first statement
     * is a write, so it takes the write lock from the start (see "A concurrent write can fail a
     * read-then-write transaction" in `docs/known-issues.md`); to a concurrent search the whole
     * transaction is still one atomic change.
     *
     * Between the recompute and the transaction, every other row whose `search_text` an earlier build
     * wrote unfolded ([UNNORMALIZED_SEARCH_TEXT_GLOB]) is folded ([foldUnnormalizedSearchText]), so the
     * first rebuild after the upgrade recomputes every article once. That pass never registers a row in
     * `ks_search_pending`, so the `'delete'` above never takes such a row out of the index: one it could
     * not fold (its body changed meanwhile, or its conversion failed) is indexed from its unfolded text and
     * tried again by the next rebuild.
     *
     * Articles waiting for a body (`ks_search_awaiting_body`, see [indexMissing]) are indexed with
     * their title and `''`, and the table is cleared in the same transaction, so an article whose feed
     * item genuinely has no body becomes searchable by its title within a day. If a body still arrives
     * after that, the row keeps its earlier tokens until the next rebuild — see "Delta sync: a row's
     * search tokens are not replaced when its text changes" in `docs/known-issues.md`.
     *
     * Once the transaction has committed, listeners of `articles` are notified, so a search on screen
     * re-runs against the rebuilt index.
     */
    suspend fun rebuildIndex(): Unit = indexWriteMutex.withLock {
        recomputePendingSearchText()
        foldUnnormalizedSearchText()
        transacter.transaction {
            driver.execute(null, "INSERT INTO articles_fts(articles_fts) VALUES('rebuild');", 0)
            driver.execute(
                null,
                """
                    INSERT INTO articles_fts(articles_fts, rowid, title, search_text)
                    SELECT 'delete', a.rowid, a.title, a.search_text FROM articles a
                    WHERE a.rowid IN (SELECT rowid FROM ks_search_pending);
                """.trimIndent(),
                0,
            )
            // 'rebuild' indexed every article, the bodiless ones a merge inserted included, so none is
            // waiting any more.
            driver.execute(null, "DELETE FROM ks_search_awaiting_body;", 0)
        }
        // The writes above went straight to the driver, past SQLDelight's listeners: a search on screen
        // re-runs on an `articles` change, and now finds the rebuilt index (as DeltaSync announces its
        // indexing). After the commit, so the re-run never reads the index from before it.
        driver.notifyListeners("articles")
    }

    internal companion object {
        private const val TAG = "FtsManager"

        /**
         * The characters of the Basic Multilingual Plane, other than A–Z and full-width ASCII, that
         * [works.merc.keryx.app.core.normalizeForSearch] changes into a character whose upper case is not the
         * original — the Kelvin sign (U+212A, folds to `k`), `ſ` (U+017F, to `s`), `ς` (U+03C2), `µ` (U+00B5),
         * `İ` (U+0130, to `i`), …. Neither a short term's body `LIKE` forms (`FtsSearch.shortTermBodyForms`: the
         * term as typed, lower, upper and folded, while `LIKE` folds ASCII case only) nor FTS5's case folding
         * (which leaves `İ`) reach such a character from what the user types, so a row an earlier build stored
         * holding one must be recognized as unfolded ([UNNORMALIZED_SEARCH_TEXT_GLOB]). An ordinary capital
         * (`É`, `Ж`) is not one: its folded form upper-cases back to it, so the case forms already reach it.
         * Derived from the fold itself, once, so it can never fall out of step with it or with the platform's
         * case mapping. None of them is ASCII, so none is a `GLOB` metacharacter or a quote.
         */
        val UNNORMALIZED_SEARCH_TEXT_CHARS: String by lazy {
            buildString {
                for (code in 0..0xFFFF) {
                    val c = code.toChar()
                    if (c.isSurrogate() || c in 'A'..'Z' || c in '\uFF01'..'\uFF5E') continue
                    val folded = normalizeForSearch(c.toString()).single()
                    if (folded != c && folded.uppercaseChar() != c) append(c)
                }
            }
        }

        /**
         * A `GLOB` pattern (no characters to escape, so it is spliced into SQL as a literal) that holds for a
         * `search_text` not folded by [HtmlText.toSearchText]: one with an ASCII upper-case letter, a full-width
         * ASCII character (U+FF01–U+FF5E), or one of [UNNORMALIZED_SEARCH_TEXT_CHARS] — a character
         * [works.merc.keryx.app.core.normalizeForSearch] changes into a letter whose case forms do not give it
         * back (the Kelvin sign, `ſ`, `ς`, `µ`, `İ`, …), which neither the 2-character body `LIKE` forms nor
         * FTS5's folding reach. [works.merc.keryx.app.core.normalizeForSearch] is idempotent and leaves none of
         * them, so a folded value never matches; only an earlier build writes such a value. The search keeps such
         * a row a candidate whatever its body says (`FtsSearch`), and [rebuildIndex] folds it
         * ([foldUnnormalizedSearchText]).
         */
        val UNNORMALIZED_SEARCH_TEXT_GLOB: String by lazy {
            "*[A-Z\uFF01-\uFF5E$UNNORMALIZED_SEARCH_TEXT_CHARS]*"
        }

        /** Most pending rows read, converted and written per transaction by [recomputePendingSearchText]. */
        private const val PENDING_BATCH_SIZE = 200

        /**
         * Most body bytes (`content` + `summary`) read into one pending batch ([readPendingBatch]). Bodies
         * have no size cap, so [PENDING_BATCH_SIZE] rows of multi-MiB bodies held at once — read, then
         * converted — could exhaust a small heap; a row larger than this is read and written alone.
         */
        const val PENDING_BATCH_MAX_BYTES = 4L * 1024 * 1024

        /**
         * Longest body column, in bytes, read inline with its batch; a longer one is read in chunks of
         * this many bytes ([readBytesInChunks]). A row with both columns at the limit is 1 MiB, well
         * under Android's 2 MiB `CursorWindow`.
         */
        const val INLINE_BODY_MAX_BYTES = 512L * 1024
    }
}
