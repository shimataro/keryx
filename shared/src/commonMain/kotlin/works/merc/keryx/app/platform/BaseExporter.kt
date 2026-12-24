package works.merc.keryx.app.platform

import works.merc.keryx.app.core.KS_REPACK_FRACTION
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
 * What a fold writing every segment anew does about the body files ([BaseExporter.chooseBodies]).
 *
 * @property sparse the files of which so little is in use that it goes into others, emptiest first, each with the bodies.
 * @property lost the bodies whose text was in a file that is gone.
 */
data class BodyMoves(val sparse: Map<BodyFileName, List<String>>, val lost: List<String>)

/**
 * Builds the files of a base ([BaseExportSql]). Those of a new generation's first one are cut from one snapshot, so together
 * they are the database as it was at one moment however long the uploads take; a fold's from the files folded into one.
 *
 * Blocking; call off the main thread.
 */
object BaseExporter {
    /** How many articles are looked at at once. */
    private const val KEY_PAGE = 1_000

    /** How many hashes one statement names. */
    private const val KEYS_AT_ONCE = 200

    /**
     * Writes every row of the live database at [localDbPath] but the bodies' texts to [destPath] (replacing it), with
     * [vector], and the places of the bodies: for one held here, only files of [usable]; for any other, those of [staying] if
     * it is wholly in them, else every place known. The texts held that are in none of [usable] are kept beside ([leftovers]).
     *
     * @throws IllegalStateException when the result would hold a dangling reference; nothing is left at [destPath].
     */
    fun snapshot(
        localDbPath: String,
        destPath: String,
        meta: TransportMeta,
        vector: List<VectorHead>,
        usable: Collection<BodyFileName>,
        staying: Collection<BodyFileName>,
    ): BaseSnapshot {
        require(vector.all { TransportFileName.isSyncId(it.device) && it.seq >= 1 && TransportChain.isChain(it.chain) }) { "Malformed vector" }
        return checkNotNull(
            DeltaExporter.writeTransportFile(destPath, meta, listOf(DeltaExportSql.SOURCE to localDbPath)) { connection ->
                val s = with(DeltaExporter) { connection.highWaterMark() }
                BaseExportSql.snapshotStatements(usable).forEach(connection::exec)
                for (head in vector) {
                    connection.exec("INSERT INTO main.ks_vector (device, seq, chain) VALUES ('${head.device}', ${head.seq}, '${head.chain}')")
                }
                val leftOut = DeltaExporter.removeOrphans(connection)
                BaseExportSql.snapshotBodyStatements(staying).forEach(connection::exec)
                DeltaExporter.finish(connection)
                BaseSnapshot(s, leftOut)
            },
        )
    }

    /**
     * Makes a snapshot of the file at [path] a fold folded its inputs into, the segments [merged] among them: it can then be
     * cut as [snapshot]'s, every text its articles carried being a leftover.
     */
    fun snapshotOfFold(path: String, merged: Collection<TransportFileName>) =
        DeltaExporter.writeAttached(path, emptyList()) { connection -> BaseExportSql.foldStatements(merged).forEach(connection::exec) }

    /**
     * Keeps, in a snapshot every segment was folded into, one place of each body, in the body files of [present], and returns
     * what is to be put into other files: what is left of those hardly in use, and the bodies whose file, one of [lost], is
     * gone.
     */
    fun chooseBodies(path: String, present: Collection<BodyFileName>, lost: Collection<BodyFileName>): BodyMoves =
        DeltaExporter.writeAttached(path, emptyList()) { connection ->
            BaseExportSql.chooseStatements(present).forEach(connection::exec)
            fun hashes(query: String) = connection.queryRows(query).map { it.single()!! }
            val there = present.toSet()
            val sparse = connection.queryRows(BaseExportSql.PIECES_IN_USE_QUERY)
                .mapNotNull { row -> BodyFileName.parse(row[0].orEmpty())?.let { it to row[1]!!.toLong() } }
                .filter { (file, inUse) -> file in there && inUse * KS_REPACK_FRACTION < file.pieces }
                .sortedWith(compareBy({ (file, inUse) -> inUse.toDouble() / file.pieces }, { it.first.fileName }))
                .associate { (file, _) -> file to hashes(BaseExportSql.bodiesInQuery(listOf(file))) }
            BodyMoves(sparse, if (lost.isEmpty()) emptyList() else hashes(BaseExportSql.lostBodiesQuery(lost)))
        }

    /**
     * Makes the snapshot at [path] name, for each of [hashes] that is wholly in files of [usable] by the live database at
     * [localDbPath], those files alone.
     */
    fun moveBodies(path: String, localDbPath: String, hashes: Collection<String>, usable: Collection<BodyFileName>) =
        DeltaExporter.writeAttached(path, listOf(DeltaExportSql.SOURCE to localDbPath)) { connection ->
            for (some in hashes.filter(BodyFiles::isHash).chunked(KEYS_AT_ONCE)) connection.exec(BaseExportSql.movedStatement(some))
            BaseExportSql.moveStatements(usable).forEach(connection::exec)
        }

    /** Drops the body files no article of the snapshot at [path], every segment folded in, has its text in. */
    fun dropUnusedBodyFiles(path: String) =
        DeltaExporter.writeAttached(path, emptyList()) { it.exec(BaseExportSql.UNUSED_BODY_FILES_STATEMENT) }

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

    /** Those of the bodies [hashes] whose text the articles of the delta at [path] carry. */
    fun carriedBodies(path: String, hashes: Collection<String>): List<StoredBody> =
        TransportConnections.open(path, TransportOpenMode.READ_ONLY).use { carriedBodies(it, hashes) }

    /** [carriedBodies] over an open [connection]. */
    internal fun carriedBodies(connection: TransportConnection, hashes: Collection<String>): List<StoredBody> =
        connection.bodies("articles", BaseExportSql.CARRIED_BODY, hashes, BaseExportSql::carriedBodiesQuery)

    /**
     * The bodies [query] finds for [hashes], some hashes at a time — per row its rowid, the body's hash and kind, and the size
     * of its text, the BLOB [blob] of [table] —, each body once.
     */
    private fun TransportConnection.bodies(table: String, blob: String, hashes: Collection<String>, query: (List<String>) -> String): List<StoredBody> =
        buildList {
            for (some in hashes.filter(BodyFiles::isHash).distinct().chunked(KEYS_AT_ONCE)) {
                val rows = queryRows(query(some)).map { BodyRow(it[0]!!.toLong(), it[1]!!, it[2]!!.toLong(), it[3]!!.toLong()) }.distinctBy { it.hash }
                forEachBlob(table, blob, rows, BodyRow::rowid, BodyRow::size) { row, bytes -> add(StoredBody(row.hash, row.kind, bytes)) }
            }
        }

    private class BodyRow(val rowid: Long, val hash: String, val kind: Long, val size: Long)

    /** The body files the transport file at [path] names as places of its articles' bodies. */
    fun namedBodyFiles(path: String): Set<String> =
        TransportConnections.open(path, TransportOpenMode.READ_ONLY).use { connection ->
            connection.queryRows(BaseExportSql.NAMED_BODY_FILES_QUERY).mapTo(mutableSetOf()) { it.single().orEmpty() }
        }

    /** The texts of [hashes] kept in the snapshot at [snapshotPath]. */
    fun readLeftovers(snapshotPath: String, hashes: Collection<String>): List<StoredBody> =
        TransportConnections.open(snapshotPath, TransportOpenMode.READ_ONLY).use { readLeftovers(it, hashes) }

    /** [readLeftovers] over an open [connection]. */
    internal fun readLeftovers(connection: TransportConnection, hashes: Collection<String>): List<StoredBody> {
        check(hashes.all(BodyFiles::isHash)) { "Malformed hash" }
        return connection.bodies(BaseExportSql.LEFTOVER, "data", hashes, BaseExportSql::leftoversQuery)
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
