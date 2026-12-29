package works.merc.keryx.app.platform

import works.merc.keryx.app.core.ArticleBody
import works.merc.keryx.app.core.isKeryxSyncFileName
import works.merc.keryx.app.domain.BodyFileName
import works.merc.keryx.app.domain.BodyFileSchema
import works.merc.keryx.app.domain.TransportFileName
import works.merc.keryx.app.domain.TransportFixtures.connect
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BodyFilesTest {

    private val name = BodyFileName(5, 1, "0123456789abcdef".repeat(2))

    private fun body(text: String, kind: Long = ArticleBody.KIND_CONTENT) =
        text.encodeToByteArray().let { StoredBody(ArticleBody.hashOf(kind, it), kind, it) }

    private fun file(vararg bodies: StoredBody): File = File.createTempFile("ks-bodies-", ".db").apply { deleteOnExit() }.also { file ->
        BodyFiles.createEmpty(file.absolutePath, name.createdAt)
        bodies.forEach { BodyFiles.add(file.absolutePath, it) }
    }

    @Test
    fun aBodyFilesNameIsNoTransportFilesName() {
        assertEquals(name, BodyFileName.parse(name.fileName))
        assertNull(TransportFileName.parse(name.fileName))
        assertTrue(isKeryxSyncFileName(name.fileName))
        for (other in listOf("ks-p-05-1-${name.hash}.db.gz", "ks-p-5-1-${name.hash.take(12)}.db.gz", "ks-p-5-1-${name.hash}.db", "ks-p-5-01-${name.hash}.db.gz", "ks-p-5-${name.hash}.db.gz", "x${name.fileName}")) {
            assertNull(BodyFileName.parse(other), other)
        }
    }

    @Test
    fun bodiesOfAnySizeComeBackByteForByte() {
        val piece = BodyFileSchema.PIECE_BYTES
        val bodies = listOf(body(""), body("a\u0000b", ArticleBody.KIND_SUMMARY)) +
            listOf(piece - 1, piece, piece + 1, 3 * piece).map { body("x".repeat(it - 2) + "é") }
        val file = file(*bodies.toTypedArray())
        assertEquals(TransportValidation.Valid, BodyFiles.validate(file.absolutePath, name.copy(pieces = 9)))
        assertIs<TransportValidation.Corrupt>(BodyFiles.validate(file.absolutePath, name.copy(pieces = 8)), "not as many as the name says")
        val byHash = BodyFiles.pieces(file.absolutePath).groupBy { it.hash }
        assertEquals(listOf(1, 1, 1, 1, 2, 3), bodies.map { byHash.getValue(it.hash).size })
        for (body in bodies) {
            val read = BodyFiles.assemble(byHash.getValue(body.hash)) { BodyFiles.readPiece(file.absolutePath, it) }
            assertTrue(read!!.matches)
            assertContentEquals(body.bytes, read.bytes)
        }
    }

    @Test
    fun onePieceIsFoundByItsBodyItsNumberAndTheCut() {
        val split = body("x".repeat(2 * BodyFileSchema.PIECE_BYTES))
        val path = file(split, body("other")).absolutePath
        assertEquals(BodyPiece(split.hash, split.kind, split.bytes.size.toLong(), 1, 2), BodyFiles.piece(path, split.hash, 1, 2))
        assertNull(BodyFiles.piece(path, split.hash, 2, 2), "beyond the last")
        assertNull(BodyFiles.piece(path, split.hash, 0, 3), "another cut")
        assertNull(BodyFiles.piece(path, body("absent").hash, 0, 1))
        assertNull(BodyFiles.piece(path, "' OR 1 = 1 --", 0, 1), "no hash at all")
    }

    @Test
    fun everyByteValueIsStoredAsItIs() {
        val bytes = ByteArray(2 * 256) { it.toByte() }
        val body = StoredBody(ArticleBody.hashOf(ArticleBody.KIND_CONTENT, bytes), ArticleBody.KIND_CONTENT, bytes)
        val file = file(body)
        assertContentEquals(bytes, BodyFiles.readPiece(file.absolutePath, BodyFiles.pieces(file.absolutePath).single()))
    }

    @Test
    fun aBodySplitOverTwoFilesIsValidInEach() {
        val body = body("x".repeat(2 * BodyFileSchema.PIECE_BYTES))
        val first = file().also { BodyFiles.add(it.absolutePath, body, untilSeq = 1) }
        val second = file().also { BodyFiles.add(it.absolutePath, body, fromSeq = 1) }
        for (file in listOf(first, second)) {
            assertEquals(TransportValidation.Valid, BodyFiles.validate(file.absolutePath, name))
            assertEquals(1, BodyFiles.pieces(file.absolutePath).size)
        }
    }

    /** What a single piece belongs to cannot be checked by its bytes, but a hash that names nothing can. */
    @Test
    fun aPieceOfABodyWithAMalformedHashIsCorrupt() {
        val body = body("x".repeat(2 * BodyFileSchema.PIECE_BYTES))
        val file = file().also { BodyFiles.add(it.absolutePath, body, untilSeq = 1) }
        connect(file).use { c -> c.createStatement().use { it.execute("UPDATE bodies SET hash = 'not a hash'") } }
        assertIs<TransportValidation.Corrupt>(BodyFiles.validate(file.absolutePath, name))
    }

    /** One body cut in two ways is whole twice, and each time has to be the one its hash names. */
    @Test
    fun aSecondCutThatDoesNotMakeTheBodyUpIsCorrupt() {
        for ((end, valid) in listOf("7874" to true, "5858" to false)) {
            val file = file(body("text"))
            connect(file).use { c ->
                c.createStatement().use {
                    it.execute("INSERT INTO bodies (hash, kind, size, seq, count, data) SELECT hash, kind, size, 0, 2, X'7465' FROM bodies WHERE count = 1")
                    it.execute("INSERT INTO bodies (hash, kind, size, seq, count, data) SELECT hash, kind, size, 1, 2, X'$end' FROM bodies WHERE count = 1")
                }
            }
            assertEquals(valid, BodyFiles.validate(file.absolutePath, name.copy(pieces = 3)) == TransportValidation.Valid)
        }
    }

    @Test
    fun aDamagedOrForeignFileIsCorruptAndANewerOneTooNew() {
        for (broken in listOf(
            "UPDATE bodies SET data = X'00'", "UPDATE bodies SET size = 1", "UPDATE bodies SET kind = 1", "UPDATE bodies SET seq = 1",
            "UPDATE bodies SET data = 'text'", "UPDATE bodies SET hash = 'not a hash'", "UPDATE ks_meta SET value = '6' WHERE key = 'created_at'",
            "ALTER TABLE bodies ADD COLUMN extra TEXT", "DROP TABLE bodies", "PRAGMA user_version = 3",
        )) {
            val file = file(body("text"))
            connect(file).use { c -> c.createStatement().use { it.execute(broken) } }
            assertIs<TransportValidation.Corrupt>(BodyFiles.validate(file.absolutePath, name), broken)
        }
        val newer = file().also { f -> connect(f).use { c -> c.createStatement().use { it.execute("PRAGMA user_version = 99") } } }
        assertEquals(TransportValidation.TooNew(99), BodyFiles.validate(newer.absolutePath, name))
    }
}
