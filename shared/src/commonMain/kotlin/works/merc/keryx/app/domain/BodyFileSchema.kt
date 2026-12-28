package works.merc.keryx.app.domain

import works.merc.keryx.app.domain.ColumnKind.BLOB
import works.merc.keryx.app.domain.ColumnKind.COUNT
import works.merc.keryx.app.domain.ColumnKind.ID
import works.merc.keryx.app.domain.ColumnKind.TEXT

/**
 * The schema of a body file ([BodyFileName]): the text of article bodies, each under its name (`articles.body_hash`) and
 * nothing about the articles — which article a body belongs to is what the rows say, so a body stays right whatever id or
 * feed its article moves to.
 */
object BodyFileSchema {
    /**
     * The version of a body file (its `user_version` and `ks_meta.format`). Its own, not [TransportSchema.VERSION]: a body
     * file is never migrated, so one stays readable when only the other files' schema changes. It starts at 4, the transport
     * version body files came with.
     */
    const val VERSION: Long = 4L

    /** The value of `ks_meta.kind` in a body file. */
    const val META_KIND = "bodies"

    /** The most bytes of a body one row holds; a longer body is cut into several, which can be in different files. */
    const val PIECE_BYTES = 256 * 1024

    private val META = TableSpec("ks_meta", listOf(req("key", ID), req("value", TEXT)), primaryKey = listOf("key"))

    /**
     * Piece `seq` of the `count` that make up the body `hash` of `kind` ([works.merc.keryx.app.core.ArticleBody]): `data`,
     * the bytes of its UTF-8 text. An empty body has one piece, whose `data` is `X'00'` and `size` 0: `size` is the length
     * of the whole body in bytes.
     */
    private val BODIES = TableSpec(
        "bodies",
        listOf(req("hash", ID), req("kind", COUNT), req("size", COUNT), req("seq", COUNT), req("count", COUNT), req("data", BLOB)),
        primaryKey = listOf("hash", "seq", "count"),
    )

    /** Every table of a body file. */
    val TABLES: List<TableSpec> = listOf(META, BODIES)

    /** The `CREATE TABLE` statements of an empty body file. */
    val ddl: List<String> = TABLES.map(TransportSchema::createTable)
}
