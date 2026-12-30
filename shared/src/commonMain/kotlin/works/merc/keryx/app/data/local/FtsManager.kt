package works.merc.keryx.app.data.local

import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import works.merc.keryx.app.core.HtmlText
import works.merc.keryx.app.core.Log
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
 * @param beforePendingWrite Test seam: runs after a batch of `ks_search_pending` rows has been read
 * and converted, before that batch's write transaction — so a test can force a concurrent write
 * into exactly that gap.
 * @param toPlainText The HTML → plain-text conversion behind `search_text`; a test seam so a
 * conversion failure can be forced.
 * @param inlineBodyMaxBytes Longest body column, in bytes, read inline with its pending batch
 * ([ArticleBodyReader.INLINE_BODY_MAX_BYTES] in production); a test seam so the chunked path can be reached with a
 * small body.
 * @param pendingBatchMaxBytes Most body bytes read into one pending batch ([PENDING_BATCH_MAX_BYTES] in
 * production); a test seam so a batch can be cut short by the budget with small bodies.
 * @param indexBatchMaxBytes Most text indexed in one transaction ([INDEX_BATCH_MAX_BYTES] in production); a test seam.
 * @param betweenIndexBatches Test seam: runs between two of [indexMissing]'s transactions.
 */
class FtsManager internal constructor(
    private val driver: SqlDriver,
    private val beforePendingWrite: suspend () -> Unit,
    private val toPlainText: (String) -> String,
    inlineBodyMaxBytes: Long = ArticleBodyReader.INLINE_BODY_MAX_BYTES,
    private val pendingBatchMaxBytes: Long = PENDING_BATCH_MAX_BYTES,
    private val indexBatchMaxBytes: Long = INDEX_BATCH_MAX_BYTES,
    private val betweenIndexBatches: suspend () -> Unit = {},
) {
    constructor(driver: SqlDriver) : this(driver, beforePendingWrite = {}, toPlainText = HtmlText::toPlainText)

    private val bodies = ArticleBodyReader(driver, inlineBodyMaxBytes)

    /**
     * Opens SQLDelight transactions on [driver]. A raw `BEGIN` would not do: the
     * desktop driver may run the next statement on another connection outside a transaction.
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
     * The rows are indexed in transactions of at most [INDEX_BATCH_ROWS] rows and [INDEX_BATCH_MAX_BYTES] of text (one row of
     * more goes alone), with a pause between two ([INDEX_BATCH_PAUSE_MS]): after a first sync there can be tens of thousands, and one transaction
     * would lock out every other writer, and searches, for longer than they wait (`busy_timeout`). An interruption leaves
     * whole batches indexed, and the next call goes on with the rest.
     *
     * An article [rebuildIndex] indexed by its title alone, its body not being here yet
     * (`ks_search_title_only`), is taken out of the index once the body is and indexed anew with its text.
     *
     * Other content edits to *existing* rows (e.g. a feed re-publishing edited text, or a sync merge
     * changing a body — whose `search_text` is recomputed here) are not re-indexed — that row keeps
     * its old tokens until the next full [rebuildIndex] (the daily healing pass). This is the
     * accepted "temporarily stale" trade-off; the row still matches its previous tokens, so search
     * never regresses to zero hits.
     *
     * A search on screen is told once the rows are in ([FtsSearch.indexChanges]).
     */
    suspend fun indexMissing(): Unit = indexWriteMutex.withLock {
        recomputePendingSearchText()
        var first = true
        try {
            // Rows only: they are listed once, not once a batch, and what is indexed is read in the batch's own transaction.
            for (rowids in rowsToIndex().chunked(INDEX_BATCH_ROWS)) {
                var left = rowids
                while (left.isNotEmpty()) {
                    if (!first) {
                        delay(INDEX_BATCH_PAUSE_MS)
                        betweenIndexBatches()
                    }
                    first = false
                    left = indexBatch(left)
                }
            }
        } finally {
            // What an interrupted call has indexed is searchable too.
            if (!first) driver.notifyListeners(FtsSearch.TABLE)
        }
        dropArrivedBodies()
    }

    /** The rows [indexMissing] has to index, in rowid order. */
    private fun rowsToIndex(): List<Long> = rows(
        """
            SELECT a.rowid FROM articles a WHERE $TO_INDEX
            UNION SELECT t.rowid FROM ks_search_title_only t WHERE $TITLE_ONLY_BODY_HERE
            ORDER BY 1;
        """.trimIndent(),
    ) { it.getLong(0)!! }

    /**
     * The first of [rowids] with at most [indexBatchMaxBytes] of text together, or the first alone when it is larger.
     *
     * Measuring a row reads its whole text, so they are measured a few at a time, twice as many each time, and no further than
     * the group the limit is reached in: about twice the rows that fit at most, however many are left. (Stopping within one
     * query would not do: Android's driver runs a query to its end before the first row is read.)
     */
    private fun fitting(rowids: List<Long>): List<Long> {
        var bytes = 0L
        var end = 0
        while (end < rowids.size) {
            val group = rowids.subList(end, minOf(rowids.size, 2 * end + 1))
            val sizes = rows("SELECT rowid, LENGTH(CAST(title AS BLOB)) + LENGTH(CAST(search_text AS BLOB)) FROM articles WHERE rowid IN (${group.joinToString(",")});") {
                it.getLong(0)!! to it.getLong(1)!!
            }.toMap()
            for (rowid in group) {
                bytes += sizes[rowid] ?: 0L
                if (bytes > indexBatchMaxBytes) return rowids.take(maxOf(1, end))
                end++
            }
        }
        return rowids
    }

    /**
     * Indexes the first of [rowids], as many as [fitting] says and those of them that still need it, in one
     * transaction, and returns the rest. One transaction, so that a search never misses a row that is being indexed anew and
     * each row is either wholly done or found again by the next call. Other writers may have run since the rows were listed,
     * so the sizes are measured and every condition is checked again here, and the text is the row's current one.
     *
     * The rows of `ks_search_title_only` are taken out of the index first: an external-content `'delete'` has to give exactly
     * what was indexed, which is what that table keeps. A row still pending waits.
     */
    private fun indexBatch(rowids: List<Long>): List<Long> = transacter.transactionWithResult {
        val fitting = fitting(rowids)
        val batch = fitting.joinToString(",")
        driver.execute(
            null,
            """
                INSERT INTO articles_fts(articles_fts, rowid, title, search_text)
                SELECT 'delete', t.rowid, t.title, '' FROM ks_search_title_only t
                WHERE t.rowid IN ($batch) AND $TITLE_ONLY_BODY_HERE;
            """.trimIndent(),
            0,
        )
        driver.execute(null, "DELETE FROM ks_search_title_only AS t WHERE t.rowid IN ($batch) AND $TITLE_ONLY_BODY_HERE;", 0)
        driver.execute(
            null,
            """
                INSERT INTO articles_fts(rowid, title, search_text)
                SELECT a.rowid, a.title, a.search_text FROM articles a
                WHERE a.rowid IN ($batch) AND $TO_INDEX;
            """.trimIndent(),
            0,
        )
        rowids.drop(fitting.size)
    }

    private fun <T> rows(sql: String, map: (SqlCursor) -> T): List<T> = driver.executeQuery(
        identifier = null,
        sql = sql,
        mapper = { cursor -> QueryResult.Value(buildList { while (cursor.next().value) add(map(cursor)) }) },
        parameters = 0,
    ).value

    /**
     * Drops the `ks_search_awaiting_body` rows whose body has arrived (a merge, or this device's own refresh). Such a row no
     * longer waits whether or not its marker is there ([TO_INDEX]): one that was not indexed by this call is by a later one.
     */
    private fun dropArrivedBodies() {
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
     * Recomputes `articles.search_text` (`HtmlText.toPlainText` of `content`, else `summary`, else
     * `''`) for every row in `ks_search_pending`, in batches ([readPendingBatch]: at most
     * [PENDING_BATCH_SIZE] rows and [PENDING_BATCH_MAX_BYTES] body bytes, or one larger row alone), in
     * one pass in rowid order. The pass ends only when no pending row is left after the last one read —
     * a batch cut short by the byte budget does not end it — and a row left pending is not revisited by
     * the same call; every batch holds at least one row, so this always ends.
     *
     * Each batch is read outside any transaction, converted, then written in one transaction, so the
     * write lock is not held while the batch is converted. A row's update is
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
            val batch = readPendingBatch(after)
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

    private fun plainTextOf(row: PendingRow): String {
        val html = (row.content ?: row.summary ?: return "").decodeToString()
        return runCatchingUnlessCancelled { toPlainText(html) }.getOrElse { e ->
            Log.warn(TAG, "search_text conversion failed for article rowid ${row.rowid}; indexing it without body text", e)
            ""
        }
    }

    /**
     * Reads the next batch of pending rows after rowid [after]: at most [PENDING_BATCH_SIZE] rows whose
     * bodies total at most [pendingBatchMaxBytes] bytes, so a run of large bodies cannot exhaust the heap.
     * Empty only when no pending row is left after [after].
     *
     * The candidates are listed first without their bodies; each existing article's body is then read
     * with [ArticleBodyReader.read] against the budget still left. A row that does not fit — its total over the
     * remaining budget, or a column over the reader's inline bound — ends the batch before it, so it heads the
     * next one; heading a batch, it is read alone, each column in chunks ([ArticleBodyReader.readBytesInChunks]) so no
     * single cursor row outgrows Android's `CursorWindow`. Every non-empty batch therefore holds at least
     * one row, and the caller's `after` strictly increases. A pending row whose article does not exist
     * costs nothing and is included as such.
     */
    private fun readPendingBatch(after: Long): List<PendingRow> {
        val candidates = mutableListOf<Pair<Long, Boolean>>()
        driver.executeQuery(
            identifier = null,
            sql = """
                SELECT p.rowid, a.rowid IS NOT NULL
                FROM ks_search_pending p LEFT JOIN articles a ON a.rowid = p.rowid
                WHERE p.rowid > ?
                ORDER BY p.rowid
                LIMIT ?;
            """.trimIndent(),
            mapper = { cursor ->
                while (cursor.next().value) candidates += cursor.getLong(0)!! to (cursor.getLong(1) == 1L)
                QueryResult.Unit
            },
            parameters = 2,
        ) {
            bindLong(0, after)
            bindLong(1, PENDING_BATCH_SIZE.toLong())
        }
        val batch = mutableListOf<PendingRow>()
        var remaining = pendingBatchMaxBytes
        for ((rowid, exists) in candidates) {
            val read = if (exists) bodies.read(rowid, remaining) else null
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
                    content = bodies.readBytesInChunks(rowid, "content"),
                    summary = bodies.readBytesInChunks(rowid, "summary"),
                )
            }
            break
        }
        return batch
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
     * requires. The next [indexMissing] recomputes and indexes it. To a concurrent search the whole
     * transaction is one atomic change.
     *
     * Articles waiting for a body (`ks_search_awaiting_body`, see [indexMissing]) are indexed with
     * their title and `''`, and the table is cleared in the same transaction, so an article whose feed
     * item genuinely has no body becomes searchable by its title within a day. Those naming a body that is
     * not here (`articles.body_hash`) are kept in `ks_search_title_only`, from which [indexMissing] indexes them
     * anew once it is.
     */
    suspend fun rebuildIndex(): Unit = indexWriteMutex.withLock {
        recomputePendingSearchText()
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
            driver.execute(null, "DELETE FROM ks_search_title_only;", 0)
            driver.execute(
                null,
                """
                    INSERT INTO ks_search_title_only (rowid, title)
                    SELECT a.rowid, a.title FROM articles a
                    WHERE a.body_hash IS NOT NULL AND a.held_body_hash IS NOT a.body_hash
                      AND a.content IS NULL AND a.summary IS NULL AND a.search_text = ''
                      AND a.rowid NOT IN (SELECT rowid FROM ks_search_pending);
                """.trimIndent(),
                0,
            )
        }
        driver.notifyListeners(FtsSearch.TABLE)
    }

    internal companion object {
        private const val TAG = "FtsManager"

        /** For a row `t` of `ks_search_title_only`: its article has a body, with its `search_text` computed. */
        private const val TITLE_ONLY_BODY_HERE =
            "t.rowid IN (SELECT a.rowid FROM articles a WHERE a.rowid = t.rowid AND (a.content IS NOT NULL OR a.summary IS NOT NULL)) " +
                "AND t.rowid NOT IN (SELECT rowid FROM ks_search_pending)"

        /** For a row `a` of `articles`: it is not indexed, and nothing it waits for is missing. */
        private const val TO_INDEX =
            "a.rowid NOT IN (SELECT id FROM articles_fts_docsize) " +
                "AND a.rowid NOT IN (SELECT rowid FROM ks_search_pending) " +
                "AND (a.content IS NOT NULL OR a.summary IS NOT NULL OR a.id NOT IN (SELECT id FROM ks_search_awaiting_body))"

        /** Most rows [indexMissing] indexes in one transaction, whatever their size. */
        private const val INDEX_BATCH_ROWS = 500

        /**
         * Most text [indexMissing] indexes in one transaction; a larger article is indexed alone. Small, since indexing is slow:
         * 1 MiB takes a desktop about half a second, and up to 2 when FTS5 merges its segments along the way.
         */
        const val INDEX_BATCH_MAX_BYTES = 1024L * 1024

        /**
         * How long the database is left alone between two batches. A connection waiting for a lock does not queue for it but
         * tries again at most every 100 ms (SQLite's busy handler), so without a pause longer than that it could miss every gap.
         */
        const val INDEX_BATCH_PAUSE_MS = 120L

        /** Most pending rows read, converted and written per transaction by [recomputePendingSearchText]. */
        private const val PENDING_BATCH_SIZE = 200

        /**
         * Most body bytes (`content` + `summary`) read into one pending batch ([readPendingBatch]). Bodies
         * have no size cap, so [PENDING_BATCH_SIZE] rows of multi-MiB bodies held at once — read, then
         * converted — could exhaust a small heap; a row larger than this is read and written alone.
         */
        const val PENDING_BATCH_MAX_BYTES = 4L * 1024 * 1024
    }
}
