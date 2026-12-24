package works.merc.keryx.app.platform

import works.merc.keryx.app.domain.BaseExportSql
import works.merc.keryx.app.domain.BasePart
import works.merc.keryx.app.domain.BodyFileName
import works.merc.keryx.app.domain.DeltaExportSql
import works.merc.keryx.app.domain.TransportChain
import works.merc.keryx.app.domain.TransportFileKind
import works.merc.keryx.app.domain.TransportFileName
import works.merc.keryx.app.domain.TransportMeta
import works.merc.keryx.app.domain.VectorHead

/**
 * A snapshot written by [BaseExporter.snapshot].
 *
 * @property highWaterSeq `S` of the database it was taken from, or `null` when its outbox was empty.
 * @property leftOut the rows left out as [DeltaExportSql.orphans].
 */
data class BaseSnapshot(val highWaterSeq: Long?, val leftOut: List<DeltaExportSql.LeftOut>)

/** A segment written by [BaseExporter.segment]: its number of articles and the id of the last. */
data class SegmentExport(val rows: Long, val lastId: String)

/**
 * Builds the files of a base ([BaseExportSql]). Those of a new generation's first one are cut from one snapshot, so together
 * they are the database as it was at one moment however long the uploads take; a fold's from the files folded into one.
 *
 * Blocking; call off the main thread.
 */
object BaseExporter {
    /** How many articles are looked at at once. */
    private const val KEY_PAGE = 1_000

    /**
     * Writes every row of the live database at [localDbPath] but the bodies' texts to [destPath] (replacing it), with
     * [vector], and the places of the bodies: for one held here, only files of [usable]. The texts held that are in none of
     * them are kept beside ([leftovers]).
     *
     * @throws IllegalStateException when the result would hold a dangling reference; nothing is left at [destPath].
     */
    fun snapshot(localDbPath: String, destPath: String, meta: TransportMeta, vector: List<VectorHead>, usable: Collection<BodyFileName>): BaseSnapshot {
        require(vector.all { TransportFileName.isSyncId(it.device) && it.seq >= 1 && TransportChain.isChain(it.chain) }) { "Malformed vector" }
        return checkNotNull(
            DeltaExporter.writeTransportFile(destPath, meta, listOf(DeltaExportSql.SOURCE to localDbPath)) { connection ->
                val s = with(DeltaExporter) { connection.highWaterMark() }
                BaseExportSql.snapshotStatements(usable).forEach(connection::exec)
                for (head in vector) {
                    connection.exec("INSERT INTO main.ks_vector (device, seq, chain) VALUES ('${head.device}', ${head.seq}, '${head.chain}')")
                }
                val leftOut = DeltaExporter.removeOrphans(connection)
                BaseExportSql.snapshotBodyStatements.forEach(connection::exec)
                DeltaExporter.finish(connection)
                BaseSnapshot(s, leftOut)
            },
        )
    }

    /**
     * Makes a snapshot of the file at [path] a fold folded its inputs into, the segments [merged] among them: it can then be
     * cut as [snapshot]'s, every text its articles carried being a leftover. With [whole], [merged] are all segments there
     * are, and the body files nothing names any more are dropped.
     */
    fun snapshotOfFold(path: String, merged: Collection<TransportFileName>, whole: Boolean = false) =
        DeltaExporter.writeAttached(path, emptyList()) { connection ->
            BaseExportSql.foldStatements(merged).forEach(connection::exec)
            if (whole) connection.exec(BaseExportSql.UNUSED_BODY_FILES_STATEMENT)
        }

    /** How many rows the segments the base (or what a fold has made one of) at [path] names hold together. */
    fun partRows(path: String): Long =
        TransportConnections.open(path, TransportOpenMode.READ_ONLY).use { connection ->
            connection.queryRows(BaseExportSql.PART_ROWS_QUERY).single().single()!!.toLong()
        }

    /** The hashes of the texts [snapshot] kept beside, each with its size. */
    fun leftovers(snapshotPath: String): List<Pair<String, Long>> =
        TransportConnections.open(snapshotPath, TransportOpenMode.READ_ONLY).use { connection ->
            connection.queryRows("SELECT hash, LENGTH(data) FROM ${BaseExportSql.LEFTOVER} ORDER BY hash").map { it[0]!! to it[1]!!.toLong() }
        }

    /** The texts of [hashes] kept in the snapshot at [snapshotPath]. */
    fun readLeftovers(snapshotPath: String, hashes: Collection<String>): List<StoredBody> =
        TransportConnections.open(snapshotPath, TransportOpenMode.READ_ONLY).use { connection ->
            hashes.flatMap { hash ->
                check(BodyFiles.isHash(hash)) { "Malformed hash" }
                connection.queryRows("SELECT kind, hex(data) FROM ${BaseExportSql.LEFTOVER} WHERE hash = '$hash'")
                    .map { StoredBody(hash, it[0]!!.toLong(), it[1].orEmpty().hexToByteArray()) }
            }
        }

    /**
     * Records in the snapshot at [snapshotPath] where the texts it kept beside are by now, from the live database at
     * [localDbPath]; only files of [usable] count.
     *
     * @throws IllegalStateException when one of them is still not wholly in body files.
     */
    fun placeLeftovers(snapshotPath: String, localDbPath: String, usable: Collection<BodyFileName>) =
        DeltaExporter.writeAttached(snapshotPath, listOf(DeltaExportSql.SOURCE to localDbPath)) { connection ->
            BaseExportSql.leftoverPlaceStatements(usable).forEach(connection::exec)
            check(connection.queryRows(BaseExportSql.UNPLACED_LEFTOVER_QUERY).isEmpty()) { "A body the base names is in no body file" }
        }

    /**
     * Writes the articles of the snapshot at [snapshotPath] after the id [after], as many as take about [maxBytes] and at
     * least one, to the segment at [destPath] (replacing it); `null` when there are none left, and no file.
     */
    fun segment(snapshotPath: String, destPath: String, meta: TransportMeta, after: String?, maxBytes: Long): SegmentExport? {
        require(meta.kind == TransportFileKind.SEGMENT) { "Not a segment" }
        return DeltaExporter.writeTransportFile(destPath, meta, listOf(DeltaExportSql.SOURCE to snapshotPath)) { connection ->
            var last: String? = null
            var rows = 0L
            var bytes = 0L
            var full = false
            while (!full) {
                val page = connection.queryRows(BaseExportSql.segmentKeyQuery(last ?: after, KEY_PAGE))
                for (row in page) {
                    bytes += row[1]!!.toLong()
                    if (rows > 0 && bytes > maxBytes) {
                        full = true
                        break
                    }
                    last = row[0]
                    rows++
                }
                if (page.size < KEY_PAGE) break
            }
            last?.let { id ->
                BaseExportSql.segmentStatements(after, id).forEach(connection::exec)
                DeltaExportSql.platformCleanupStatements.forEach(connection::exec)
                SegmentExport(rows, id)
            }
        }
    }

    /**
     * Writes the base itself to [destPath] (replacing it): what the snapshot at [snapshotPath] holds beside the articles, the
     * segments [parts], and the body files its articles have their texts in, with their sizes as far as [sizes] knows them.
     */
    fun directory(snapshotPath: String, destPath: String, meta: TransportMeta, parts: List<BasePart>, sizes: Map<BodyFileName, Long>) {
        require(meta.kind == TransportFileKind.BASE) { "Not a base" }
        DeltaExporter.writeTransportFile(destPath, meta, listOf(DeltaExportSql.SOURCE to snapshotPath)) { connection ->
            BaseExportSql.directoryStatements.forEach(connection::exec)
            parts.forEach { connection.exec(BaseExportSql.partStatement(it)) }
            for (row in connection.queryRows(BaseExportSql.UNKNOWN_SIZE_QUERY)) {
                val file = checkNotNull(BodyFileName.parse(row[0].orEmpty())) { "Malformed body file name" }
                sizes[file]?.let { connection.exec(BaseExportSql.sizeStatement(file, it)) }
            }
            DeltaExporter.finish(connection)
        }
    }
}
