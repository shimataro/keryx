package works.merc.keryx.app.platform

import works.merc.keryx.app.core.ArticleBody
import works.merc.keryx.app.domain.BodyFileName
import works.merc.keryx.app.domain.BodyFileSchema
import works.merc.keryx.app.domain.SqliteFailureCategory
import works.merc.keryx.app.domain.SyncValidationSql
import works.merc.keryx.app.domain.TransportSchema

/** A body as stored: its name's [hash] and [kind], and its text's UTF-8 [bytes]. */
class StoredBody(val hash: String, val kind: Long, val bytes: ByteArray) {
    /** Whether [bytes] are the body [hash] names. */
    val matches: Boolean get() = kind in 1L..2L && ArticleBody.hashOf(kind, bytes) == hash
}

/** One piece of a body in a body file ([BodyFileSchema]), without its bytes. */
data class BodyPiece(val hash: String, val kind: Long, val size: Long, val seq: Long, val count: Long)

/** Creates, checks and reads body files ([BodyFileSchema]), each on a connection of its own. */
object BodyFiles {

    /** Creates an empty body file at [path], replacing whatever is there. */
    fun createEmpty(path: String, createdAt: Long) {
        FileIO.delete(path)
        FileIO.delete("$path-journal")
        TransportConnections.open(path, TransportOpenMode.CREATE).use { connection ->
            connection.transaction {
                BodyFileSchema.ddl.forEach(connection::exec)
                for ((key, value) in meta(createdAt)) connection.exec("INSERT INTO ks_meta (key, value) VALUES ('$key', '$value')")
                connection.exec("PRAGMA user_version = ${BodyFileSchema.VERSION}")
            }
        }
    }

    /** Adds the pieces of [body] from [fromSeq] until [untilSeq] to the file at [path]; a piece already there stays. */
    fun add(path: String, body: StoredBody, fromSeq: Long = 0, untilSeq: Long = pieceCount(body.bytes.size)) =
        addAll(path, (fromSeq until minOf(untilSeq, pieceCount(body.bytes.size))).map { body to it })

    /** Adds [pieces] — each a body and which piece of it — to the file at [path]; one already there stays. */
    fun addAll(path: String, pieces: List<Pair<StoredBody, Long>>) {
        require(pieces.all { (body, _) -> isHash(body.hash) }) { "Not a body's hash" }
        TransportConnections.open(path, TransportOpenMode.READ_WRITE).use { connection ->
            connection.transaction {
                for ((body, seq) in pieces) {
                    val from = seq.toInt() * BodyFileSchema.PIECE_BYTES
                    val data = body.bytes.copyOfRange(from, minOf(from + BodyFileSchema.PIECE_BYTES, body.bytes.size))
                    connection.exec(
                        "INSERT OR IGNORE INTO bodies (hash, kind, size, seq, count, data) VALUES " +
                            "('${body.hash}', ${body.kind}, ${body.bytes.size}, $seq, ${pieceCount(body.bytes.size)}, ?)",
                        blob = if (data.isEmpty()) byteArrayOf(0) else data,
                    )
                }
                // Android's own table (DeltaExportSql.platformCleanupStatements): it carries the device's locale.
                connection.exec("DROP TABLE IF EXISTS main.android_metadata")
            }
        }
    }

    /** How many pieces a body of [size] bytes is cut into. */
    fun pieceCount(size: Int): Long = maxOf(1, (size + BodyFileSchema.PIECE_BYTES - 1) / BodyFileSchema.PIECE_BYTES).toLong()

    /**
     * The checks on the unpacked body file at [path] downloaded as [name], whose header and hash have been checked: its
     * version, its tables, its values, its identity, and that every body held whole, in each cut it is whole in, is the one
     * its hash names. A body whose pieces are in several files can only be checked once they are together
     * ([StoredBody.matches]).
     */
    fun validate(path: String, name: BodyFileName): TransportValidation =
        try {
            TransportConnections.open(path, TransportOpenMode.READ_ONLY).use { validate(it, name) }
        } catch (e: Exception) {
            when (TransportConnections.failureCategory(e)) {
                SqliteFailureCategory.CORRUPT -> TransportValidation.Corrupt("SQLite reports the file corrupt: ${e.message}")
                else -> TransportValidation.Undetermined("validation failed: ${e.message}")
            }
        }

    private fun validate(connection: TransportConnection, name: BodyFileName): TransportValidation {
        val version = connection.queryRows("PRAGMA user_version").single().single()?.toLongOrNull() ?: 0L
        if (version > BodyFileSchema.VERSION) return TransportValidation.TooNew(version)
        if (version < BodyFileSchema.VERSION) return TransportValidation.Corrupt("a body file of version $version")
        val columns = BodyFileSchema.TABLES.associate { table ->
            table.name to connection.queryRows(SyncValidationSql.tableInfoQuery(table.name)).mapTo(mutableSetOf()) { it[1].orEmpty() }
        }
        SyncValidationSql.columnsProblem(BodyFileSchema.TABLES, columns, rejectExtra = true)?.let { return TransportValidation.Corrupt(it) }
        for (table in BodyFileSchema.TABLES) {
            val column = connection.queryRows(SyncValidationSql.typeViolationQuery(table)).firstOrNull()?.firstOrNull()
            if (column != null) return TransportValidation.Corrupt("${table.name}.$column holds a value of the wrong type or range")
        }
        val stored = connection.queryRows("SELECT key, value FROM ks_meta").associate { it[0].orEmpty() to it[1].orEmpty() }
        if (stored != meta(name.createdAt)) return TransportValidation.Corrupt("ks_meta does not match the file name")
        if (connection.queryRows(SyncValidationSql.pieceViolationQuery("bodies")).isNotEmpty()) {
            return TransportValidation.Corrupt("bodies holds a piece beyond its count")
        }
        val held = pieces(connection)
        if (held.size != name.pieces) return TransportValidation.Corrupt("bodies holds ${held.size} pieces, not the ${name.pieces} its name says")
        for ((hash, pieces) in held.groupBy { it.hash }) {
            // Also of a body held in part, whose bytes cannot be checked here.
            if (!HASH.matches(hash)) return TransportValidation.Corrupt("bodies holds a malformed hash")
            val problem = pieces.groupBy { it.count }.values.filter { it.size.toLong() == it.first().count }.any { whole ->
                whole.any { it.kind != whole.first().kind || it.size != whole.first().size } ||
                    read(connection, whole.sortedBy { it.seq })?.matches != true
            }
            if (problem) return TransportValidation.Corrupt("bodies holds a body that is not the one $hash names")
        }
        return TransportValidation.Valid
    }

    /** Every piece in the body file at [path]. */
    fun pieces(path: String): List<BodyPiece> = TransportConnections.open(path, TransportOpenMode.READ_ONLY).use { pieces(it) }

    private fun pieces(connection: TransportConnection, where: String = ""): List<BodyPiece> =
        connection.queryRows("SELECT hash, kind, size, seq, count FROM bodies $where ORDER BY hash, count, seq").map { row ->
            BodyPiece(row[0].orEmpty(), row[1]!!.toLong(), row[2]!!.toLong(), row[3]!!.toLong(), row[4]!!.toLong())
        }

    /** Piece [seq] of the body [hash] cut into [count], in the body file at [path]; `null` if it is not there. */
    fun piece(path: String, hash: String, seq: Long, count: Long): BodyPiece? {
        if (!HASH.matches(hash)) return null
        return TransportConnections.open(path, TransportOpenMode.READ_ONLY).use { connection ->
            pieces(connection, "WHERE hash = '$hash' AND seq = $seq AND count = $count").singleOrNull()
        }
    }

    /** The bytes of [piece] in the body file at [path], or `null` if it is not there. */
    fun readPiece(path: String, piece: BodyPiece): ByteArray? =
        TransportConnections.open(path, TransportOpenMode.READ_ONLY).use { readPiece(it, piece) }

    /** The body each of [bodies] — all of one body's pieces, in order — makes up in the file at [path], read one at a time. */
    fun forEachBody(path: String, bodies: Collection<List<BodyPiece>>, action: (StoredBody) -> Unit) =
        TransportConnections.open(path, TransportOpenMode.READ_ONLY).use { connection ->
            for (pieces in bodies) read(connection, pieces)?.let(action)
        }

    private fun readPiece(connection: TransportConnection, piece: BodyPiece): ByteArray? {
        check(HASH.matches(piece.hash)) { "Malformed hash" }
        val data = connection.queryRows(
            "SELECT hex(data) FROM bodies WHERE hash = '${piece.hash}' AND seq = ${piece.seq} AND count = ${piece.count}",
        ).singleOrNull()?.single() ?: return null
        return if (piece.size == 0L) ByteArray(0) else data.hexToByteArray()
    }

    /** The body [pieces] — all of one body, in order — make up, or `null` when they do not add up to its size. */
    private fun read(connection: TransportConnection, pieces: List<BodyPiece>): StoredBody? {
        if (!HASH.matches(pieces.first().hash)) return null
        return assemble(pieces) { readPiece(connection, it) }
    }

    /** Puts together the body whose every piece, in order, is in [pieces], [bytesOf] giving each one's bytes. */
    fun assemble(pieces: List<BodyPiece>, bytesOf: (BodyPiece) -> ByteArray?): StoredBody? {
        val first = pieces.first()
        val parts = pieces.map { bytesOf(it) ?: return null }
        if (parts.sumOf { it.size.toLong() } != first.size) return null
        val bytes = ByteArray(first.size.toInt())
        var at = 0
        for (part in parts) {
            part.copyInto(bytes, at)
            at += part.size
        }
        return StoredBody(first.hash, first.kind, bytes)
    }

    /** Whether [value] is well-formed as a body's hash, and so safe to embed in SQL. */
    internal fun isHash(value: String): Boolean = HASH.matches(value)

    private val HASH = Regex("^[0-9a-f]{${ArticleBody.HASH_HEX_DIGITS}}$")

    private fun meta(createdAt: Long): Map<String, String> = mapOf(
        TransportSchema.MetaKeys.FORMAT to BodyFileSchema.VERSION.toString(),
        TransportSchema.MetaKeys.KIND to BodyFileSchema.META_KIND,
        TransportSchema.MetaKeys.CREATED_AT to createdAt.toString(),
    )
}
