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
data class NeededBody(val articleId: String, val hash: String)

/**
 * How much of the outbox one delta takes.
 *
 * @property maxBytes about how large the file may become; one key is always taken, however large.
 * @property inlineBodyBytes the largest body a delta carries itself.
 * @property usablePacks the body files a delta may name as the place of a body.
 */
data class DeltaScope(
    val maxBytes: Long = Long.MAX_VALUE,
    val inlineBodyBytes: Long = Long.MAX_VALUE,
    val usablePacks: Set<BodyFileName> = emptySet(),
)

/**
 * A full send written by [DeltaExporter.exportFull].
 *
 * @property highWaterSeq `S` of the copy it was built from, or `null` when the copy's outbox was empty.
 * @property rowCounts rows written per synced table and per identity edge table.
 * @property leftOut the rows left out as [DeltaExportSql.orphans].
 */
data class FullExport(val highWaterSeq: Long?, val rowCounts: Map<String, Long>, val leftOut: List<DeltaExportSql.LeftOut> = emptyList())

/**
 * Builds the transport files this device sends — see "Sending" in `docs/sync-architecture.md`.
 *
 * The SQL is [DeltaExportSql]'s; only the connection is per platform, through
 * [TransportConnections] (JDBC on desktop, requery on Android, [RawSqliteConnection] on Apple) — one
 * dedicated connection per export, outside the SQLDelight driver, like [DatabaseMerger]: the desktop
 * driver opens a connection per statement, so neither the `ATTACH` nor the single read transaction
 * that ties `S` to the rows would survive on it.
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
            val last = connection.highWaterMark() ?: return@writeTransportFile null
            afterHighWaterMark()
            DeltaExportSql.preparationStatements(scope.usablePacks).forEach(connection::exec)
            val part = connection.firstPart(last, scope, scope.maxBytes - (SystemFileSystem.metadataOrNull(Path(destPath))?.size ?: 0L))
            if (part.bodiesNeeded.isNotEmpty()) return@writeTransportFile part
            DeltaExportSql.deltaStatements(part.highWaterSeq).forEach(connection::exec)
            val leftOut = removeOrphans(connection)
            DeltaExport(part.highWaterSeq, finish(connection), leftOut, part.keys)
        }
    }

    /**
     * How far into the outbox, whose last entry is [last], a delta of about [maxBytes] of rows reaches: `S`, just before the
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
            val page = queryRows(DeltaExportSql.keyQuery(after, KEY_PAGE))
            for (row in page) {
                val first = row[0]!!.toLong()
                val body = row[2]!!.toLong()
                val large = body > scope.inlineBodyBytes
                val feed = row[3]
                bytes += row[1]!!.toLong() + (if (large) 0L else body) + (if (feed != null && feeds.add(feed)) row[4]!!.toLong() else 0L)
                if (keys > 0 && (bytes > maxBytes || neededBytes > NEEDED_MAX_BYTES)) return DeltaExport(first - 1, emptyMap(), keys = keys, bodiesNeeded = needed)
                if (large) {
                    needed += NeededBody(row[5]!!, row[6]!!)
                    neededBytes += body
                }
                keys++
                after = first
            }
            if (page.size < KEY_PAGE) return DeltaExport(last, emptyMap(), keys = keys, bodiesNeeded = needed)
        }
    }

    /**
     * Writes a consistent copy of the live database at [localDbPath] to [destPath] with `VACUUM
     * INTO` (replacing it), the input of [exportFull]. The copy keeps every table — [exportFull]
     * reads `S` from the copy's `sync_outbox` — and the live database's read lock is held only for
     * the copy.
     */
    fun copyForFullSend(localDbPath: String, destPath: String) {
        FileIO.delete(destPath)
        FileIO.delete("$destPath-journal")
        TransportConnections.open(localDbPath, TransportOpenMode.READ_WRITE).use { connection ->
            connection.setBusyTimeout()
            connection.exec(DeltaExportSql.vacuumInto(destPath))
        }
    }

    /**
     * Writes a full send to [destPath] (replacing it), carrying [meta], from [snapshotPath] — a
     * [copyForFullSend] copy, never the live database: every synced row with its body, plus the rows
     * they reference. When [exceptPath] (a validated transport file of the current version, e.g. the
     * base just merged) is given, a row identical on every transport column to that file's row is left
     * out ([DeltaExportSql.fullStatements]). It may also be a receive's fold of several files.
     *
     * @param vector the `ks_vector` rows to write in the same transaction — a full send uploaded as a
     * base (the first device's, a reset's) covers its own delta `1` this way, its chain entry made by
     * [works.merc.keryx.app.domain.TransportChain.ownEntry]. Device ids must be sync ids, chains well-formed.
     * @return the export, whose `S` is the copy's outbox high-water mark (`null` for an empty outbox:
     * a file is still written, since a full send covers every row, not only recorded changes).
     * @throws IllegalStateException when the result would hold a dangling reference; nothing is left
     * at [destPath].
     */
    fun exportFull(
        snapshotPath: String,
        destPath: String,
        meta: TransportMeta,
        exceptPath: String?,
        vector: List<VectorHead> = emptyList(),
    ): FullExport {
        require(vector.all { TransportFileName.isSyncId(it.device) && it.seq >= 1 && TransportChain.isChain(it.chain) }) { "Malformed vector" }
        val attachments = buildList {
            add(DeltaExportSql.SOURCE to snapshotPath)
            if (exceptPath != null) add(DeltaExportSql.EXCEPT to exceptPath)
        }
        return checkNotNull(
            writeTransportFile(destPath, meta, attachments) { connection ->
                val s = connection.highWaterMark()
                DeltaExportSql.fullStatements(withExcept = exceptPath != null).forEach(connection::exec)
                for (head in vector) {
                    connection.exec("INSERT INTO main.ks_vector (device, seq, chain) VALUES ('${head.device}', ${head.seq}, '${head.chain}')")
                }
                val leftOut = removeOrphans(connection)
                FullExport(s, finish(connection), leftOut)
            },
        )
    }

    /**
     * Creates the empty transport file, attaches [attachments] (alias to path) and runs [write] in one
     * transaction. The file is kept only when [write] returns a result; on `null` or a failure it is
     * deleted.
     */
    private fun <T : Any> writeTransportFile(
        destPath: String,
        meta: TransportMeta,
        attachments: List<Pair<String, String>>,
        write: (TransportConnection) -> T?,
    ): T? {
        var result: T? = null
        try {
            TransportFiles.createEmpty(destPath, meta)
            TransportConnections.open(destPath, TransportOpenMode.READ_WRITE).use { connection ->
                connection.setBusyTimeout()
                val attached = mutableListOf<String>()
                try {
                    // ATTACH must run outside a transaction.
                    for ((alias, path) in attachments) {
                        connection.exec(DeltaExportSql.attach(path, alias))
                        attached += alias
                    }
                    result = connection.transaction { write(connection) }
                } finally {
                    attached.asReversed().forEach { alias -> runCatching { connection.exec(DeltaExportSql.detach(alias)) } }
                }
            }
            return result
        } finally {
            if (result == null) {
                FileIO.delete(destPath)
                FileIO.delete("$destPath-journal")
            }
        }
    }

    /** Leaves out the [DeltaExportSql.orphans], and returns them. */
    private fun removeOrphans(connection: TransportConnection): List<DeltaExportSql.LeftOut> =
        DeltaExportSql.orphans.flatMap { orphan ->
            val rows = connection.queryRows(orphan.keyQuery)
            if (rows.isEmpty()) return@flatMap emptyList()
            Log.warn(TAG, "Left out of the export: ${rows.size} ${orphan.description}")
            connection.exec("DELETE FROM main.${orphan.table} WHERE ${orphan.where}")
            rows.map { DeltaExportSql.LeftOut(orphan.table, checkNotNull(it[0]), checkNotNull(it[1])) }
        }

    /** Closure check, platform cleanup and row counts — the last steps inside the transaction. */
    private fun finish(connection: TransportConnection): Map<String, Long> {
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

    private fun TransportConnection.highWaterMark(): Long? =
        queryRows(DeltaExportSql.HIGH_WATER_MARK_QUERY).firstOrNull()?.firstOrNull()?.toLong()

    /**
     * `PRAGMA busy_timeout` through [TransportConnection.queryRows]: the pragma returns a row, which
     * requery's `execSQL` rejects.
     */
    private fun TransportConnection.setBusyTimeout() {
        queryRows("PRAGMA busy_timeout = $SQLITE_BUSY_TIMEOUT_MS")
    }
}
