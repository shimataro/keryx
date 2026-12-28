package works.merc.keryx.app.platform

import works.merc.keryx.app.domain.TransportFileKind
import works.merc.keryx.app.domain.TransportFileName
import works.merc.keryx.app.domain.TransportFixtures.DEV_A
import works.merc.keryx.app.domain.TransportFixtures.DEV_B
import works.merc.keryx.app.domain.TransportFixtures.GEN
import works.merc.keryx.app.domain.TransportFixtures.article
import works.merc.keryx.app.domain.TransportFixtures.baseName
import works.merc.keryx.app.domain.TransportFixtures.deltaName
import works.merc.keryx.app.domain.TransportFixtures.feed
import works.merc.keryx.app.domain.TransportFixtures.fold
import works.merc.keryx.app.domain.TransportFixtures.localDb
import works.merc.keryx.app.domain.TransportFixtures.merge
import works.merc.keryx.app.domain.TransportFixtures.rows
import works.merc.keryx.app.domain.TransportFixtures.transportFile
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The parts of a base in other files: its segments (`ks_part`) and the places of its articles' bodies (`body_locations`). */
class SegmentFilesTest {

    private val hash = "0123456789abcdef".repeat(2)
    private val pack = "ks-p-5-1-$hash.db.gz"
    private val segment = TransportFileName(GEN, TransportFileKind.SEGMENT, DEV_A, 1, 1_000, hash)

    private fun part(name: String) = "INSERT INTO ks_part (name, size, rows) VALUES ('$name', 10, 1)"

    private fun location(seq: Int = 0, count: Int = 1, pack: String = this.pack) =
        "INSERT INTO body_locations (hash, seq, count, pack) VALUES ('$hash', $seq, $count, '$pack')"

    private fun validate(file: File, name: TransportFileName) = TransportFiles.validate(file.absolutePath, ValidationTarget.Transport(name))

    @Test
    fun aSegmentHoldsArticlesWithoutTheirFeedsAndNothingElse() {
        val file = transportFile(segment, article("a1", "f1", namesContent = "c"), location())
        assertEquals(TransportValidation.Valid, validate(file, segment))
        assertIs<TransportValidation.Corrupt>(validate(file, segment.copy(number = 2)))
        assertIs<TransportValidation.Corrupt>(validate(transportFile(segment, feed("f1"), article("a1", "f1")), segment))
        assertIs<TransportValidation.Corrupt>(validate(transportFile(segment, part(segment.fileName)), segment))
    }

    @Test
    fun onlyABaseNamesSegmentsAndOnlyItsOwnGenerations() {
        val base = baseName(DEV_A, 1)
        assertEquals(TransportValidation.Valid, validate(transportFile(base, part(segment.fileName)), base))
        val elsewhere = segment.copy(generation = DEV_B)
        for (name in listOf(elsewhere.fileName, base.fileName, "nonsense")) {
            assertIs<TransportValidation.Corrupt>(validate(transportFile(base, part(name)), base), name)
        }
        val delta = deltaName(DEV_A, 1)
        assertIs<TransportValidation.Corrupt>(validate(transportFile(delta, part(segment.fileName)), delta))
    }

    @Test
    fun aBodyIsKeptInABodyFileAndNoPieceIsBeyondItsCount() {
        val delta = deltaName(DEV_A, 1)
        assertEquals(TransportValidation.Valid, validate(transportFile(delta, location(seq = 1, count = 2)), delta))
        assertIs<TransportValidation.Corrupt>(validate(transportFile(delta, location(seq = 1, count = 1)), delta))
        assertIs<TransportValidation.Corrupt>(validate(transportFile(delta, location(pack = segment.fileName)), delta))
    }

    @Test
    fun aFoldNamesEverySegmentAndBodyPlaceItsInputsDid() {
        val other = segment.copy(number = 2)
        val a = transportFile(baseName(DEV_A, 1), part(segment.fileName), location()) to baseName(DEV_A, 1)
        val b = transportFile(baseName(DEV_B, 1), part(segment.fileName), part(other.fileName), location(seq = 1, count = 2)) to baseName(DEV_B, 1)
        for (folded in listOf(fold(a, b), fold(b, a), fold(a, b, a))) {
            assertEquals(listOf(segment.fileName, other.fileName), rows(folded, "SELECT name FROM ks_part ORDER BY name"))
            assertEquals(listOf("0|1|$pack", "1|2|$pack"), rows(folded, "SELECT seq, count, pack FROM body_locations ORDER BY seq"))
        }
    }

    @Test
    fun aMergeKeepsWhereTheBodiesAre() {
        val local = localDb()
        val file = transportFile(deltaName(DEV_A, 1), location())
        repeat(2) { merge(local, file) }
        assertEquals(listOf("$hash|0|1|$pack"), rows(local, "SELECT hash, seq, count, pack FROM ks_body_location"))
    }
}
