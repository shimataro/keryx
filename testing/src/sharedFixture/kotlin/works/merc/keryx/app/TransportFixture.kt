package works.merc.keryx.app

import works.merc.keryx.app.core.ArticleBody
import works.merc.keryx.app.domain.BodyFileName
import works.merc.keryx.app.domain.TransportFileKind
import works.merc.keryx.app.domain.TransportMeta
import works.merc.keryx.app.domain.TransportSchema
import works.merc.keryx.app.platform.BaseExporter
import works.merc.keryx.app.platform.BodyFiles
import works.merc.keryx.app.platform.DeltaExporter
import works.merc.keryx.app.platform.StoredBody
import works.merc.keryx.app.platform.TransportConnection
import works.merc.keryx.app.platform.TransportConnections
import works.merc.keryx.app.platform.TransportOpenMode
import works.merc.keryx.app.platform.TransportValidation
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Scenarios for the files sync sends, run by desktop, Apple and Android alike on their own SQLite: `TransportConnections`
 * is a different implementation on each. Every function takes `newPath`, which gives a path nothing is at yet.
 */
object TransportFixture {
    private const val DEVICE = "a1b2c3d4-e5f6-4789-8abc-def012345678"

    fun meta(kind: TransportFileKind): TransportMeta = TransportMeta("0f1e2d3c-4b5a-4968-8778-695a4b3c2d1e", kind, DEVICE, 1, 1_000)

    /** The synced tables and those an export reads beside them, in place of a device's own database; [rows] are run on it. */
    fun createLiveDb(path: String, rows: List<String>) = TransportConnections.open(path, TransportOpenMode.CREATE).use { c ->
        TransportSchema.ddl.forEach(c::exec)
        c.exec("ALTER TABLE articles ADD COLUMN held_body_hash TEXT")
        c.exec("CREATE TABLE sync_outbox (seq INTEGER PRIMARY KEY AUTOINCREMENT, tbl TEXT NOT NULL, pk TEXT NOT NULL, pk2 TEXT, heavy INTEGER NOT NULL DEFAULT 0)")
        c.exec("CREATE TABLE ks_feed_folder_raw (feed_id TEXT NOT NULL PRIMARY KEY, folder_updated_at INTEGER, folder_id TEXT)")
        c.exec("CREATE TABLE ks_v2_edge (kind TEXT NOT NULL, v2_id TEXT NOT NULL, id TEXT NOT NULL, PRIMARY KEY (kind, v2_id, id))")
        c.exec("CREATE TABLE ks_feed_edge (a TEXT NOT NULL, b TEXT NOT NULL, PRIMARY KEY (a, b)) WITHOUT ROWID")
        c.exec("CREATE TABLE ks_body_location (hash TEXT NOT NULL, seq INTEGER NOT NULL, count INTEGER NOT NULL, pack TEXT NOT NULL, PRIMARY KEY (hash, seq, pack))")
        rows.forEach(c::exec)
    }

    const val FEED_ROW: String = "INSERT INTO feeds (id, url, title, updated_at, created_at, sort_order) VALUES ('f1', 'https://f', 'F', 1, 1, 0)"

    /**
     * Bodies on both sides of every size that matters: the piece of a body file, what is read at once, and Android's
     * `CursorWindow` (2 MiB), which the 1.5 MiB one fits as it is but not as hexadecimal text.
     */
    val bodies: List<StoredBody> by lazy {
        listOf(20, 300_000, 1_572_864, 3 * 1024 * 1024 + 7).mapIndexed { i, size ->
            val bytes = Random(i).let { r -> ByteArray(size) { ('a'.code + r.nextInt(26)).toByte() } }
            StoredBody(ArticleBody.hashOf(ArticleBody.KIND_CONTENT, bytes), ArticleBody.KIND_CONTENT, bytes)
        }
    }

    /** The statements that give article [id] the text [body]: several, since the length of one is limited. */
    fun articleRows(id: String, body: StoredBody): List<String> = listOf(
        "INSERT INTO articles (id, feed_id, guid, url, title, content, is_read, is_starred, cached_at, updated_at, created_at, body_updated_at, " +
            "body_kind, body_hash, held_body_hash) VALUES ('$id', 'f1', 'g$id', 'https://a', 'A', '', 0, 0, 1, 1, 1, 1, ${body.kind}, '${body.hash}', '${body.hash}')",
    ) + body.bytes.decodeToString().chunked(400_000).map { "UPDATE articles SET content = content || '$it' WHERE id = '$id'" }

    private fun assertBodies(found: List<StoredBody>) {
        assertEquals(bodies.map { it.hash }.sorted(), found.map { it.hash }.sorted())
        for (body in found) assertContentEquals(bodies.single { it.hash == body.hash }.bytes, body.bytes)
    }

    /** Bodies of one and of many pieces come out of a body file byte for byte, and the file passes its checks. */
    fun bodiesSurviveABodyFile(newPath: () -> String) {
        val path = newPath()
        BodyFiles.createEmpty(path, 5)
        BodyFiles.addAll(path, bodies.flatMap { body -> (0 until BodyFiles.pieceCount(body.bytes.size)).map { body to it } })
        val pieces = BodyFiles.pieces(path)
        assertTrue(pieces.size > bodies.size + 1)
        assertEquals(TransportValidation.Valid, BodyFiles.validate(path, BodyFileName(5, pieces.size, "0".repeat(32))))
        val read = buildList { BodyFiles.forEachBody(path, pieces.groupBy { it.hash }.values.map { of -> of.sortedBy { it.seq } }) { add(it) } }
        assertBodies(read)
        val large = pieces.filter { it.hash == bodies.last().hash }.sortedBy { it.seq }
        assertTrue(assertNotNull(BodyFiles.assemble(large) { BodyFiles.readPiece(path, it) }).matches)
    }

    /** The texts a first base keeps beside, those a delta carries and those a fold takes out of it are read whole. */
    fun bodiesAreReadFromASnapshotAndAFold(newPath: () -> String) {
        val live = newPath()
        createLiveDb(live, listOf(FEED_ROW) + bodies.flatMapIndexed { i, body -> articleRows("a$i", body) + "INSERT INTO sync_outbox (tbl, pk, heavy) VALUES ('articles', 'a$i', 1)" })
        val hashes = bodies.map { it.hash }

        val snapshot = newPath()
        BaseExporter.snapshot(live, snapshot, meta(TransportFileKind.BASE), emptyList(), emptySet(), emptySet())
        assertEquals(bodies.associate { it.hash to it.bytes.size.toLong() }, BaseExporter.leftovers(snapshot).toMap())
        assertBodies(BaseExporter.readLeftovers(snapshot, hashes))

        val delta = newPath()
        assertNotNull(DeltaExporter.exportDelta(live, delta, meta(TransportFileKind.DELTA)))
        assertBodies(BaseExporter.carriedBodies(delta, hashes))
        BaseExporter.snapshotOfFold(delta, emptyList())
        assertBodies(BaseExporter.readLeftovers(delta, hashes))
    }

    /**
     * What an export does to the app's own database: while its transaction reads it, attached, others read it too without
     * waiting; and all the transaction reads is of one moment, since nobody can write to it until the end.
     */
    fun aReaderIsNotLockedOutByATransactionReadingAnAttachedDatabase(newPath: () -> String) {
        val live = newPath()
        createLiveDb(live, listOf(FEED_ROW))
        val own = newPath()
        TransportConnections.open(own, TransportOpenMode.CREATE).use { it.exec("CREATE TABLE copy (id TEXT)") }
        val change = "INSERT INTO sync_outbox (tbl, pk) VALUES ('feeds', 'f1')"
        fun other(use: (TransportConnection) -> Unit) = TransportConnections.open(live, TransportOpenMode.READ_WRITE).use {
            it.queryRows("PRAGMA busy_timeout = 0")
            use(it)
        }
        TransportConnections.open(own, TransportOpenMode.READ_WRITE).use { c ->
            c.exec("ATTACH DATABASE '$live' AS src")
            c.transaction {
                assertEquals("0", c.queryRows("SELECT COUNT(*) FROM src.sync_outbox").single().single())
                c.exec("INSERT INTO copy SELECT id FROM src.feeds")
                other { assertEquals("f1", it.queryRows("SELECT id FROM feeds").single().single()) }
                other { assertFails { it.exec(change) } }
                assertEquals("0", c.queryRows("SELECT COUNT(*) FROM src.sync_outbox").single().single())
            }
            c.exec("DETACH DATABASE src")
            other { it.exec(change) }
            assertEquals("f1", c.queryRows("SELECT id FROM copy").single().single())
        }
    }
}
