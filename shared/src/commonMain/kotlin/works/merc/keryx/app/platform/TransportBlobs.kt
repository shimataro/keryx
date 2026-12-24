package works.merc.keryx.app.platform

/**
 * Most bytes read in one cursor row, and most of several rows' read by one query. They arrive as hexadecimal text, twice as
 * long, and Android's `CursorWindow` holds 2 MiB.
 */
internal const val BLOB_CHUNK_BYTES = 256 * 1024

/**
 * Reads the BLOB expression [blob] of [rows] of [table], and hands each row with its bytes to [action], in order: small ones
 * several at a time, a large one in pieces of [chunkBytes]. [rowid] and [size] give a row's `rowid` and the BLOB's length,
 * read before; nothing may change it meanwhile, which holds for the files these connections are opened on, each only this
 * process's own.
 *
 * The bytes are read as hexadecimal text, the one form in which [TransportConnection] returns them exactly (a TEXT value may
 * hold a NUL or invalid UTF-8).
 */
internal fun <R> TransportConnection.forEachBlob(
    table: String,
    blob: String,
    rows: List<R>,
    rowid: (R) -> Long,
    size: (R) -> Long,
    chunkBytes: Int = BLOB_CHUNK_BYTES,
    action: (R, ByteArray) -> Unit,
) {
    var next = 0
    while (next < rows.size) {
        val group = mutableListOf(rows[next++])
        var bytes = size(group.single())
        while (next < rows.size && bytes + size(rows[next]) <= chunkBytes) {
            bytes += size(rows[next])
            group += rows[next++]
        }
        if (bytes > chunkBytes) {
            val row = group.single()
            val whole = ByteArray(bytes.toInt())
            for (start in whole.indices step chunkBytes) {
                queryRows("SELECT hex(substr($blob, ${start + 1}, $chunkBytes)) FROM $table WHERE rowid = ${rowid(row)}")
                    .single().single().orEmpty().hexToByteArray().copyInto(whole, start)
            }
            action(row, whole)
        } else {
            val read = queryRows("SELECT rowid, hex($blob) FROM $table WHERE rowid IN (${group.joinToString(",") { "${rowid(it)}" }})")
                .associate { it[0]!!.toLong() to it[1].orEmpty() }
            for (row in group) action(row, read.getValue(rowid(row)).hexToByteArray())
        }
    }
}
