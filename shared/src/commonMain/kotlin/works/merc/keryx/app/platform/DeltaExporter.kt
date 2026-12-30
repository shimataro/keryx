package works.merc.keryx.app.platform

import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.SQLITE_BUSY_TIMEOUT_MS
import works.merc.keryx.app.domain.BodyFileName
import works.merc.keryx.app.domain.DeltaExportSql
import works.merc.keryx.app.domain.TransportChain
import works.merc.keryx.app.domain.TransportFileKind
import works.merc.keryx.app.domain.TransportFileName
import works.merc.keryx.app.domain.TransportMeta
import works.merc.keryx.app.domain.VectorHead

/**
 * A delta written by [DeltaExporter.exportDelta].
 *
 * @property highWaterSeq `S`: every outbox entry `seq <= S` is covered by the file (and may be
 * deleted once it is committed); every later write carries a greater `seq`.
 * @property rowCounts rows written per synced table (and per identity edge table, filled in a delta only with the edges recorded in the outbox).
 * @property leftOut the rows left out as [DeltaExportSql.orphans].
 * @property keys how many outbox keys it covers.
 * @property bodiesNeeded when not empty, nothing was written: the articles whose bodies are too large to go into a delta and
 * are in no body file the delta could name, to be put into one first.
 */
data class DeltaExport(
    val highWaterSeq: Long,
    val rowCounts: Map<String, Long>,
    val leftOut: List<DeltaExportSql.LeftOut> = emptyList(),
    val keys: Int = 0,
    val bodiesNeeded: List<NeededBody> = emptyList(),
)

/** The body [hash] of the article [articleId]. */
data class NeededBody(val articleId: String, val hash: String, val size: Long)

/**
 * How much of the outbox one delta takes.
 *
 * @property maxBytes about how large the file may become; one key is always taken, however large.
 * @property inlineBodyBytes the largest body a delta carries itself.
 * @property usablePacks the body files a delta may name as the place of a body.
 * @property maxEntries how many outbox entries are looked at, so that a delta costs by what it takes and not by what waits.
 */
data class DeltaScope(
    val maxBytes: Long = Long.MAX_VALUE,
    val inlineBodyBytes: Long = Long.MAX_VALUE,
    val usablePacks: Set<BodyFileName> = emptySet(),
    val maxEntries: Int = 20_000,
)

/**
 * Builds the transport files this device sends — see "Sending" in `docs/sync-architecture.md`.
 *
 * The SQL is [DeltaExportSql]'s; only the connection is per platform, through
 * [TransportConnections] (JDBC on desktop, requery on Android, [RawSqliteConnection] on Apple) — one
 * dedicated connection per export, outside the SQLDelight driver, like [DatabaseMerger]: the desktop
 * driver runs each statement on any of several connections, so neither the `ATTACH` nor the single read
 * transaction that ties `S` to the rows could be relied on there.
 *
 * Blocking; call off the main thread.
 */
object DeltaExporter {
    private const val TAG = "DeltaExporter"

    /** How many outbox keys are looked at at once. */
    private const val KEY_PAGE = 200

    /** About how much of the bodies that go into body files is asked for at once. */
    private const val NEEDED_MAX_BYTES = 32L * 1024 * 1024

    /**
     * Writes an ordinary delta of the live database at [localDbPath] to [destPath] (replacing it),
     * carrying [meta] (a [TransportFileKind.DELTA]).
     *
     * In **one** transaction on one connection: `S` — `MAX(sync_outbox.seq)`, or less when [scope] takes only the first
     * part of the outbox ([highWaterMark]) — then the current row of
     * every key with an outbox entry `<= S`, the rows they reference, and light rows for articles
     * without a heavy entry ([DeltaExportSql.deltaStatements]). `S` and the rows come from the same
     * snapshot of the live database, so a write committed after `S` was read is not in the file and
     * carries a `seq > S` — it goes into the next delta. (In rollback-journal mode a writer instead
     * waits on `busy_timeout` until the export's read transaction ends.)
     *
     * @return the delta, or `null` when the outbox is empty — then no file is left at [destPath].
     * @throws IllegalStateException when the result would hold a dangling reference (the local
     * database references a row it does not have) other than [DeltaExportSql.orphans], which are left out; nothing is
     * left at [destPath].
     */
    fun exportDelta(localDbPath: String, destPath: String, meta: TransportMeta, scope: DeltaScope = DeltaScope()): DeltaExport? =
        exportDelta(localDbPath, destPath, meta, scope, afterHighWaterMark = {})

    /** [exportDelta], with a hook run inside the transaction right after `S` is read — for tests. */
    internal fun exportDelta(
        localDbPath: String,
        destPath: String,
        meta: TransportMeta,
        scope: DeltaScope = DeltaScope(),
        afterHighWaterMark: () -> Unit,
    ): DeltaExport? {
        require(meta.kind == TransportFileKind.DELTA) { "An ordinary delta must be a delta" }
        return writeTransportFile(destPath, meta, listOf(DeltaExportSql.SOURCE to localDbPath)) { connection ->
            val last = connection.highWaterMark(scope.maxEntries) ?: return@writeTransportFile null
            afterHighWaterMark()
            DeltaExportSql.preparationStatements(last, scope.usablePacks).forEach(connection::exec)
            val part = connection.firstPart(last, scope, scope.maxBytes - (SystemFileSystem.metadataOrNull(Path(destPath))?.size ?: 0L))
            if (part.bodiesNeeded.isNotEmpty()) return@writeTransportFile part
            DeltaExportSql.deltaStatements(part.highWaterSeq).forEach(connection::exec)
            val leftOut = removeOrphans(connection)
            DeltaExport(part.highWaterSeq, finish(connection), leftOut, part.keys)
        }
    }

    /**
     * How far into the outbox, looked at up to the entry [last], a delta of about [maxBytes] of rows reaches: `S`, just before the
     * first entry of the first key that no longer fits, and the keys before it. Or, if any of them needs its body in a body
     * file first, those bodies.
     */
    private fun TransportConnection.firstPart(last: Long, scope: DeltaScope, maxBytes: Long): DeltaExport {
        val feeds = mutableSetOf<String>()
        val needed = mutableListOf<NeededBody>()
        var bytes = 0L
        var neededBytes = 0L
        var keys = 0
        var after = 0L
        while (true) {
            exec(DeltaExportSql.locatePage(after, KEY_PAGE))
            val page = queryRows(DeltaExportSql.keyQuery(after, KEY_PAGE))
            for (row in page) {
                val first = row[0]!!.toLong()
                val body = row[2]!!.toLong()
                val large = body > scope.inlineBodyBytes
                val feed = row[3]
                bytes += row[1]!!.toLong() + (if (large) 0L else body) + (if (feed != null && feeds.add(feed)) row[4]!!.toLong() else 0L)
                if (keys > 0 && (bytes > maxBytes || neededBytes > NEEDED_MAX_BYTES)) return DeltaExport(first - 1, emptyMap(), keys = keys, bodiesNeeded = needed)
                if (large) {
                    needed += NeededBody(row[5]!!, row[6]!!, body)
                    neededBytes += body
                }
                keys++
                after = first
            }
            if (page.size < KEY_PAGE) return DeltaExport(last, emptyMap(), keys = keys, bodiesNeeded = needed)
        }
    }

    /**
     * Creates the empty transport file, attaches [attachments] (alias to path) and runs [write] in one
     * transaction. The file is kept only when [write] returns a result; on `null` or a failure it is
     * deleted.
     */
    internal fun <T : Any> writeTransportFile(
        destPath: String,
        meta: TransportMeta,
        attachments: List<Pair<String, String>>,
        write: (TransportConnection) -> T?,
    ): T? {
        var result: T? = null
        try {
            TransportFiles.createEmpty(destPath, meta)
            result = writeAttached(destPath, attachments, write)
            return result
        } finally {
            if (result == null) {
                FileIO.delete(destPath)
                FileIO.delete("$destPath-journal")
            }
        }
    }

    /** Runs [write] in one transaction on the file at [path], with [attachments] (alias to path) attached. */
    internal fun <T> writeAttached(path: String, attachments: List<Pair<String, String>>, write: (TransportConnection) -> T): T =
        TransportConnections.open(path, TransportOpenMode.READ_WRITE).use { connection ->
            connection.setBusyTimeout()
            val attached = mutableListOf<String>()
            try {
                // ATTACH must run outside a transaction.
                for ((alias, source) in attachments) {
                    connection.exec(DeltaExportSql.attach(source, alias))
                    attached += alias
                }
                connection.transaction { write(connection) }
            } finally {
                attached.asReversed().forEach { alias -> runCatching { connection.exec(DeltaExportSql.detach(alias)) } }
            }
        }

    /** Leaves out the [DeltaExportSql.orphans], and returns them. */
    internal fun removeOrphans(connection: TransportConnection): List<DeltaExportSql.LeftOut> =
        DeltaExportSql.orphans.flatMap { orphan ->
            val rows = connection.queryRows(orphan.keyQuery)
            if (rows.isEmpty()) return@flatMap emptyList()
            Log.warn(TAG, "Left out of the export: ${rows.size} ${orphan.description}")
            connection.exec("DELETE FROM main.${orphan.table} WHERE ${orphan.where}")
            rows.map { DeltaExportSql.LeftOut(orphan.table, checkNotNull(it[0]), checkNotNull(it[1])) }
        }

    /** Closure check, platform cleanup and row counts — the last steps inside the transaction. */
    internal fun finish(connection: TransportConnection): Map<String, Long> {
        for (check in DeltaExportSql.closureChecks) {
            check(connection.queryRows(check.query).isEmpty()) {
                "The exported file would hold a dangling reference (${check.description})"
            }
        }
        DeltaExportSql.platformCleanupStatements.forEach(connection::exec)
        return DeltaExportSql.tableNames.associateWith { table ->
            connection.queryRows(DeltaExportSql.countQuery(table)).firstOrNull()?.firstOrNull()?.toLongOrNull() ?: 0L
        }
    }

    /** The `seq` of the last outbox entry, or of the [maxEntries]th; `null` for an empty outbox. */
    internal fun TransportConnection.highWaterMark(maxEntries: Int = Int.MAX_VALUE): Long? =
        queryRows(DeltaExportSql.highWaterMarkQuery(maxEntries)).firstOrNull()?.firstOrNull()?.toLong()

    /**
     * `PRAGMA busy_timeout` through [TransportConnection.queryRows]: the pragma returns a row, which
     * requery's `execSQL` rejects.
     */
    private fun TransportConnection.setBusyTimeout() {
        queryRows("PRAGMA busy_timeout = $SQLITE_BUSY_TIMEOUT_MS")
    }
}
