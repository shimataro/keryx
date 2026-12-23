package works.merc.keryx.app.platform

import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.SQLITE_BUSY_TIMEOUT_MS
import works.merc.keryx.app.domain.DeltaExportSql
import works.merc.keryx.app.domain.HiddenArticleSql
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
 */
data class DeltaExport(val highWaterSeq: Long, val rowCounts: Map<String, Long>, val leftOut: List<DeltaExportSql.LeftOut> = emptyList())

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

    /**
     * Writes an ordinary delta of the live database at [localDbPath] to [destPath] (replacing it),
     * carrying [meta] (a [TransportFileKind.DELTA]).
     *
     * In **one** transaction on one connection: `S = MAX(sync_outbox.seq)`, then the current row of
     * every key with an outbox entry `<= S`, the rows they reference, and light rows for articles
     * without a heavy entry ([DeltaExportSql.deltaStatements]). `S` and the rows come from the same
     * snapshot of the live database, so a write committed after `S` was read is not in the file and
     * carries a `seq > S` — it goes into the next delta. (In rollback-journal mode a writer instead
     * waits on `busy_timeout` until the export's read transaction ends.)
     *
     * @param withoutHiddenBodies leaves out the body of every hidden article, however lately it was deleted, for a file
     * that would be too large otherwise ([HiddenArticleSql.ALL]).
     * @return the delta, or `null` when the outbox is empty — then no file is left at [destPath].
     * @throws IllegalStateException when the result would hold a dangling reference (the local
     * database references a row it does not have) other than [DeltaExportSql.orphans], which are left out; nothing is
     * left at [destPath].
     */
    fun exportDelta(localDbPath: String, destPath: String, meta: TransportMeta, withoutHiddenBodies: Boolean = false): DeltaExport? =
        exportDelta(localDbPath, destPath, meta, withoutHiddenBodies, afterHighWaterMark = {})

    private fun bodyCutoff(meta: TransportMeta, withoutHiddenBodies: Boolean): Long =
        if (withoutHiddenBodies) HiddenArticleSql.ALL else HiddenArticleSql.cutoff(meta.createdAt)

    /** [exportDelta], with a hook run inside the transaction right after `S` is read — for tests. */
    internal fun exportDelta(
        localDbPath: String,
        destPath: String,
        meta: TransportMeta,
        withoutHiddenBodies: Boolean = false,
        afterHighWaterMark: () -> Unit,
    ): DeltaExport? {
        require(meta.kind == TransportFileKind.DELTA) { "An ordinary delta must be a delta" }
        return writeTransportFile(destPath, meta, listOf(DeltaExportSql.SOURCE to localDbPath)) { connection ->
            val s = connection.highWaterMark() ?: return@writeTransportFile null
            afterHighWaterMark()
            DeltaExportSql.deltaStatements(s, bodyCutoff(meta, withoutHiddenBodies)).forEach(connection::exec)
            val leftOut = removeOrphans(connection)
            DeltaExport(s, finish(connection), leftOut)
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
     * out ([DeltaExportSql.fullStatements]). It may also be a receive's fold of several files ([TransportFiles.recordHeld]).
     *
     * @param vector the `ks_vector` rows to write in the same transaction — a full send uploaded as a
     * base (the first device's, a reset's) covers its own delta `1` this way, its chain entry made by
     * [works.merc.keryx.app.domain.TransportChain.ownEntry]. Device ids must be sync ids, chains well-formed.
     * @param withoutHiddenBodies as for [exportDelta].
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
        withoutHiddenBodies: Boolean = false,
    ): FullExport {
        require(vector.all { TransportFileName.isSyncId(it.device) && it.seq >= 1 && TransportChain.isChain(it.chain) }) { "Malformed vector" }
        val attachments = buildList {
            add(DeltaExportSql.SOURCE to snapshotPath)
            if (exceptPath != null) add(DeltaExportSql.EXCEPT to exceptPath)
        }
        return checkNotNull(
            writeTransportFile(destPath, meta, attachments) { connection ->
                val s = connection.highWaterMark()
                val exceptFolded = exceptPath != null && connection.queryRows(
                    "SELECT 1 FROM ${DeltaExportSql.EXCEPT}.sqlite_master WHERE type = 'table' AND name = '${HiddenArticleSql.HELD}'",
                ).isNotEmpty()
                DeltaExportSql.fullStatements(withExcept = exceptPath != null, bodyCutoff(meta, withoutHiddenBodies), exceptFolded)
                    .forEach(connection::exec)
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
