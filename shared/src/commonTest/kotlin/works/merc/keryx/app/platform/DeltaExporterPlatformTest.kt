package works.merc.keryx.app.platform

import works.merc.keryx.app.core.ArticleBody
import works.merc.keryx.app.domain.VectorHead
import works.merc.keryx.app.domain.BodyFileName
import works.merc.keryx.app.domain.BasePart
import works.merc.keryx.app.domain.TransportFileKind
import works.merc.keryx.app.domain.TransportFileName
import works.merc.keryx.app.domain.TransportMeta
import works.merc.keryx.app.domain.TransportSchema
import works.merc.keryx.app.tempFilePath
import kotlin.test.assertFailsWith
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * [DeltaExporter] and [BaseExporter] through each platform's [TransportConnections] actual (JDBC on desktop, the system
 * sqlite3 on Apple): the `ATTACH`, the busy timeout pragma and the transaction. The export rules themselves are covered in depth by desktopTest's `DeltaExporterTest`.
 *
 * The "live" database here is a stand-in with the synced tables, `sync_outbox`,
 * `ks_feed_folder_raw` (a feed's folder is exported from its raw assignment), `ks_v2_edge` and `ks_feed_edge` only.
 */
class DeltaExporterPlatformTest {
    private val gen = "0f1e2d3c-4b5a-4968-8778-695a4b3c2d1e"
    private val dev = "a1b2c3d4-e5f6-4789-8abc-def012345678"
    private val paths = mutableListOf<String>()

    @AfterTest
    fun tearDown() {
        paths.forEach { FileIO.delete(it); FileIO.delete("$it-journal") }
    }

    private fun newPath(prefix: String) = tempFilePath(prefix, ".db").also { paths += it }

    private fun liveDb(vararg rows: String): String {
        val path = newPath("ks-live-")
        TransportConnections.open(path, TransportOpenMode.CREATE).use { c ->
            TransportSchema.ddl.forEach(c::exec)
            c.exec("ALTER TABLE articles ADD COLUMN held_body_hash TEXT")
            c.exec("CREATE TABLE sync_outbox (seq INTEGER PRIMARY KEY AUTOINCREMENT, tbl TEXT NOT NULL, pk TEXT NOT NULL, pk2 TEXT, heavy INTEGER NOT NULL DEFAULT 0)")
            c.exec("CREATE TABLE ks_feed_folder_raw (feed_id TEXT NOT NULL PRIMARY KEY, folder_updated_at INTEGER, folder_id TEXT)")
            c.exec("CREATE TABLE ks_v2_edge (kind TEXT NOT NULL, v2_id TEXT NOT NULL, id TEXT NOT NULL, PRIMARY KEY (kind, v2_id, id))")
            c.exec("CREATE TABLE ks_feed_edge (a TEXT NOT NULL, b TEXT NOT NULL, PRIMARY KEY (a, b)) WITHOUT ROWID")
            c.exec("CREATE TABLE ks_body_location (hash TEXT NOT NULL, seq INTEGER NOT NULL, count INTEGER NOT NULL, pack TEXT NOT NULL, PRIMARY KEY (hash, seq, pack))")
            rows.forEach(c::exec)
        }
        return path
    }

    private val bodyHash = ArticleBody.hashOf("body", null)

    private val rows = arrayOf(
        "INSERT INTO feeds (id, url, title, updated_at, created_at, sort_order) VALUES ('f1', 'https://f', 'F', 1, 1, 0)",
        "INSERT INTO articles (id, feed_id, guid, url, title, content, is_read, is_starred, cached_at, updated_at, created_at, body_updated_at, " +
            "body_kind, body_hash, held_body_hash) VALUES ('a1', 'f1', 'g', 'https://a', 'A', 'body', 1, 0, 1, 1, 1, 1, 2, '$bodyHash', '$bodyHash')",
        "INSERT INTO sync_outbox (tbl, pk, heavy) VALUES ('articles', 'a1', 0)",
    )

    private fun meta(kind: TransportFileKind) = TransportMeta(gen, kind, dev, 1, 1_000)

    private fun query(path: String, sql: String) =
        TransportConnections.open(path, TransportOpenMode.READ_ONLY).use { it.queryRows(sql) }

    @Test
    fun exportsALightDeltaWithItsClosure() {
        val live = liveDb(*rows)
        val dest = newPath("ks-delta-")
        val export = assertNotNull(DeltaExporter.exportDelta(live, dest, meta(TransportFileKind.DELTA)))
        assertEquals(1L, export.highWaterSeq)
        assertEquals(1L, export.rowCounts["feeds"])
        val name = TransportFileName(gen, TransportFileKind.DELTA, dev, 1, 1_000, "0123456789ab")
        assertEquals(TransportValidation.Valid, TransportFiles.validate(dest, ValidationTarget.Transport(name)))
        assertEquals(listOf(listOf("a1", null, "1")), query(dest, "SELECT id, content, is_read FROM articles"))
    }

    @Test
    fun aDeltaTakesNoKeyBeyondWhatFits() {
        val second = "INSERT INTO sync_outbox (tbl, pk, heavy) VALUES ('feeds', 'f1', 1)"
        val dest = newPath("ks-delta-")
        val part = assertNotNull(DeltaExporter.exportDelta(liveDb(*rows, second), dest, meta(TransportFileKind.DELTA), DeltaScope(maxBytes = 1)))
        assertEquals(1L to 1, part.highWaterSeq to part.keys)
        val whole = assertNotNull(DeltaExporter.exportDelta(liveDb(*rows, second), dest, meta(TransportFileKind.DELTA)))
        assertEquals(2L to 2, whole.highWaterSeq to whole.keys)
    }

    /** Only the first entries are looked at, but a later heavy one of the same article counts. */
    @Test
    fun aDeltaLooksAtNoMoreEntriesThanAskedFor() {
        val live = liveDb(
            *rows,
            "INSERT INTO sync_outbox (tbl, pk) VALUES ('feeds', 'f1')",
            "INSERT INTO sync_outbox (tbl, pk, heavy) VALUES ('articles', 'a1', 1)",
        )
        val dest = newPath("ks-delta-")
        val first = assertNotNull(DeltaExporter.exportDelta(live, dest, meta(TransportFileKind.DELTA), DeltaScope(maxEntries = 1)))
        assertEquals(1L to 1, first.highWaterSeq to first.keys)
        assertEquals(listOf(listOf<String?>("a1", "1")), query(dest, "SELECT id, content IS NOT NULL FROM articles"))
        assertEquals(3L, assertNotNull(DeltaExporter.exportDelta(live, dest, meta(TransportFileKind.DELTA), DeltaScope(maxEntries = 3))).highWaterSeq)
    }

    @Test
    fun aBodyTooLargeForTheDeltaIsNamedInsteadOfWriting() {
        val heavy = "INSERT INTO sync_outbox (tbl, pk, heavy) VALUES ('articles', 'a1', 1)"
        val export = assertNotNull(DeltaExporter.exportDelta(liveDb(*rows, heavy), newPath("ks-delta-"), meta(TransportFileKind.DELTA), DeltaScope(inlineBodyBytes = 3)))
        assertEquals(listOf(NeededBody("a1", bodyHash!!, 4)), export.bodiesNeeded)
    }

    @Test
    fun anEmptyOutboxLeavesNoFile() {
        val live = liveDb(*rows.copyOfRange(0, 2))
        val dest = newPath("ks-delta-")
        assertNull(DeltaExporter.exportDelta(live, dest, meta(TransportFileKind.DELTA)))
        assertFalse(FileIO.exists(dest))
    }

    /** The files of a first base: the rows in segments, the texts in no body file kept beside until they are, the rest in the base. */
    @Test
    fun aFirstBaseIsCutFromOneSnapshot() {
        val more = "INSERT INTO articles (id, feed_id, guid, url, title, is_read, is_starred, cached_at, updated_at, created_at) VALUES ('a2', 'f1', 'g2', 'u2', 'T2', 0, 0, 1, 1, 1)"
        val hash = "0123456789abcdef0123456789abcdef"
        val live = liveDb(*rows, more, "UPDATE articles SET body_hash = '$hash', held_body_hash = '$hash' WHERE id = 'a1'")
        val snapshot = newPath("ks-snapshot-")
        val taken = BaseExporter.snapshot(live, snapshot, meta(TransportFileKind.BASE), listOf(VectorHead(dev, 1, "ab".repeat(32))), emptySet(), emptySet())
        assertNotNull(taken.highWaterSeq)
        assertEquals(listOf(hash to 4L), BaseExporter.leftovers(snapshot))
        assertEquals("body", BaseExporter.readLeftovers(snapshot, listOf(hash)).single().bytes.decodeToString())
        assertFailsWith<IllegalStateException> { BaseExporter.placeLeftovers(snapshot, live, emptySet()) }
        val pack = BodyFileName(1, 1, hash)
        TransportConnections.open(live, TransportOpenMode.READ_WRITE).use {
            it.exec("INSERT INTO ks_body_location (hash, seq, count, pack) VALUES ('$hash', 0, 1, '${pack.fileName}')")
        }
        assertFailsWith<IllegalStateException> { BaseExporter.placeLeftovers(snapshot, live, emptySet()) }
        BaseExporter.placeLeftovers(snapshot, live, setOf(pack))

        val segment = newPath("ks-segment-")
        val first = assertNotNull(BaseExporter.segment(snapshot, segment, meta(TransportFileKind.SEGMENT), after = null, maxBytes = 1))
        assertEquals(1L to "a1", first.rows to first.lastId)
        assertEquals(listOf(listOf("a1", null, hash)), query(segment, "SELECT id, content, body_hash FROM articles"))
        assertEquals(listOf(listOf(hash, pack.fileName)), query(segment, "SELECT hash, pack FROM body_locations"))
        val segmentName = meta(TransportFileKind.SEGMENT).fileName("ab".repeat(32))
        assertEquals(TransportValidation.Valid, TransportFiles.validate(segment, ValidationTarget.Transport(segmentName)))
        assertEquals("a2", BaseExporter.segment(snapshot, segment, meta(TransportFileKind.SEGMENT), after = "a1", maxBytes = 1)?.lastId)
        assertNull(BaseExporter.segment(snapshot, segment, meta(TransportFileKind.SEGMENT), after = "a2", maxBytes = 1))
        assertFalse(FileIO.exists(segment))

        val base = newPath("ks-base-")
        BaseExporter.directory(snapshot, base, meta(TransportFileKind.BASE), listOf(BasePart(segmentName, 9, 2)), emptyMap())
        val name = meta(TransportFileKind.BASE).fileName("cd".repeat(32))
        assertEquals(TransportValidation.Valid, TransportFiles.validate(base, ValidationTarget.Transport(name)))
        assertEquals(emptyList(), query(base, "SELECT id FROM articles"))
        assertEquals(mapOf(segmentName.fileName to 9L), TransportFiles.readCoverage(base, name).parts)
        assertEquals(mapOf(dev to 1L), TransportFiles.readCoverage(base, name).vector)
    }
}
