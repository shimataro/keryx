package works.merc.keryx.app.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [TrailingReceiveRecord]'s encoding: the seen names per generation, and the names awaiting an update (`pending`) with the
 * transport schema version each was met as (`pendingVersions`) and the revisions of every copy of it learned of
 * (`pendingRevSets`; an earlier build's one revision, `pendingRevs`, decoded only).
 */
class TrailingReceiveRecordTest {

    private val g1 = "11111111-1111-4111-8111-111111111111"
    private val g2 = "22222222-2222-4222-8222-222222222222"
    private val device = "33333333-3333-4333-8333-333333333333"

    /** A version newer than this build, as a pending file is met as. */
    private val newer = TransportSchema.VERSION + 1

    /** A pending file met as [version], with the copies of [revs] learned of. */
    private fun pendingFile(version: Long = newer, vararg revs: String) = TrailingReceiveRecord.PendingFile(version, revs.toSet())

    private fun delta(generation: String, number: Long) =
        TransportFileName(generation, TransportFileKind.DELTA, device, number, 1_700_000_000_000L, "0123456789ab").fileName

    @Test
    fun aValueWithoutPendingDecodesWithNonePending() {
        val text = """{"generations":{"$g1":["${delta(g1, 1)}"]}}"""
        val record = TrailingReceiveRecord.decodeRecord(text)
        assertEquals(mapOf(g1 to setOf(delta(g1, 1))), record.seen)
        assertEquals(emptyMap(), record.pending)
        assertEquals(record.seen, TrailingReceiveRecord.decode(text))
    }

    @Test
    fun noRecordDecodesEmpty() {
        assertEquals(TrailingReceiveRecord.Record(emptyMap(), emptyMap()), TrailingReceiveRecord.decodeRecord(null))
        assertEquals(TrailingReceiveRecord.Record(emptyMap(), emptyMap()), TrailingReceiveRecord.decodeRecord(""))
        assertEquals(TrailingReceiveRecord.Record(emptyMap(), emptyMap()), TrailingReceiveRecord.decodeRecord("not json"))
    }

    @Test
    fun encodingWithNonePendingKeepsTheEarlierFormat() {
        val seen = mapOf(g2 to setOf(delta(g2, 2), delta(g2, 1)), g1 to setOf(delta(g1, 1)))
        val expected = """{"generations":{"$g1":["${delta(g1, 1)}"],"$g2":["${delta(g2, 1)}","${delta(g2, 2)}"]}}"""
        assertEquals(expected, TrailingReceiveRecord.encode(seen))
        assertEquals(expected, TrailingReceiveRecord.encode(seen, emptyMap()))
        val encoded = TrailingReceiveRecord.encode(seen, mapOf(g1 to emptyMap()))
        assertEquals(expected, encoded, "an empty pending set is left out")
        assertFalse("pending" in encoded!!)
    }

    @Test
    fun anEmptyRecordEncodesToNull() {
        assertNull(TrailingReceiveRecord.encode(emptyMap()))
        assertNull(TrailingReceiveRecord.encode(emptyMap(), mapOf(g1 to mapOf(delta(g1, 2) to pendingFile()))))
    }

    @Test
    fun pendingRoundTrips() {
        val seen = mapOf(g1 to setOf(delta(g1, 1)))
        val pending = mapOf(g1 to mapOf(delta(g1, 2) to pendingFile(), delta(g1, 3) to pendingFile(newer + 1)))
        val encoded = TrailingReceiveRecord.encode(seen, pending)!!
        assertTrue("\"pending\"" in encoded, encoded)
        assertTrue("\"pendingVersions\"" in encoded, encoded)
        assertEquals(TrailingReceiveRecord.Record(seen, pending), TrailingReceiveRecord.decodeRecord(encoded))
        assertEquals(seen, TrailingReceiveRecord.decode(encoded), "decode returns the seen names only")
    }

    @Test
    fun decodeDropsPendingNamesThatAreSeenOfAnotherGenerationOrUnderAnUnrecordedGeneration() {
        val seenName = delta(g1, 1)
        val waiting = delta(g1, 2)
        val text = """{"generations":{"$g1":["$seenName"]},"pending":{""" +
            """"$g1":["$seenName","$waiting","${delta(g2, 5)}","not-a-transport-name"],""" +
            """"$g2":["${delta(g2, 6)}"]},""" +
            """"pendingVersions":{"$waiting":$newer,"$seenName":$newer,"${delta(g2, 6)}":$newer}}"""
        val record = TrailingReceiveRecord.decodeRecord(text)
        assertEquals(mapOf(g1 to setOf(seenName)), record.seen)
        assertEquals(mapOf(g1 to mapOf(waiting to pendingFile())), record.pending)
        // Re-encoded, the dropped names' versions are dropped with them.
        assertEquals(
            """{"generations":{"$g1":["$seenName"]},"pending":{"$g1":["$waiting"]},"pendingVersions":{"$waiting":$newer}}""",
            TrailingReceiveRecord.encode(record.seen, record.pending),
        )
    }

    @Test
    fun decodeDropsAGenerationWhosePendingNamesAreAllDropped() {
        val seenName = delta(g1, 1)
        val text = """{"generations":{"$g1":["$seenName"]},"pending":{"$g1":["$seenName"]}}"""
        assertEquals(emptyMap(), TrailingReceiveRecord.decodeRecord(text).pending)
    }

    @Test
    fun encodeDropsPendingOfGenerationsNotRecordedAndNamesSeenOrOfAnotherGeneration() {
        val seen = mapOf(g1 to setOf(delta(g1, 1)))
        val pending = mapOf(
            g1 to mapOf(delta(g1, 1) to pendingFile(newer, "r1"), delta(g1, 2) to pendingFile(), delta(g2, 3) to pendingFile(newer, "r3")),
            g2 to mapOf(delta(g2, 4) to pendingFile(newer, "r4")),
        )
        val encoded = TrailingReceiveRecord.encode(seen, pending)!!
        assertEquals(
            """{"generations":{"$g1":["${delta(g1, 1)}"]},"pending":{"$g1":["${delta(g1, 2)}"]},""" +
                """"pendingVersions":{"${delta(g1, 2)}":$newer}}""",
            encoded,
        )
        // Only pending of generations not in the seen map: nothing pending is left, so the earlier format.
        assertEquals(
            TrailingReceiveRecord.encode(seen),
            TrailingReceiveRecord.encode(seen, mapOf(g2 to mapOf(delta(g2, 4) to pendingFile(newer, "r4")))),
        )
    }

    @Test
    fun aPendingNameWithNoVersionDecodesAsNewerThanThisBuild() {
        val seenName = delta(g1, 1)
        val unversioned = delta(g1, 2)
        val versioned = delta(g1, 3)
        // As a build that recorded no versions wrote it, and with one name versioned.
        val text = """{"generations":{"$g1":["$seenName"]},"pending":{"$g1":["$unversioned","$versioned"]},""" +
            """"pendingVersions":{"$versioned":${TransportSchema.VERSION}}}"""
        val record = TrailingReceiveRecord.decodeRecord(text)
        assertEquals(
            mapOf(g1 to mapOf(unversioned to pendingFile(TransportSchema.VERSION + 1), versioned to pendingFile(TransportSchema.VERSION))),
            record.pending,
        )
        assertEquals(TransportSchema.VERSION + 1, TrailingReceiveRecord.UNKNOWN_PENDING_VERSION)
        val legacy = """{"generations":{"$g1":["$seenName"]},"pending":{"$g1":["$unversioned"]}}"""
        assertEquals(mapOf(g1 to mapOf(unversioned to pendingFile(TransportSchema.VERSION + 1))), TrailingReceiveRecord.decodeRecord(legacy).pending)
    }

    @Test
    fun pendingRevSetsRoundTripWhateverTheyHold() {
        val seen = mapOf(g1 to setOf(delta(g1, 1)))
        // Server strings: an ETag holds `"`, and nothing rules out `'` or `\`.
        val pending = mapOf(
            g1 to mapOf(
                delta(g1, 2) to pendingFile(newer, "\"etag-'1'\"", "id:7\\x", "a"),
                delta(g1, 3) to pendingFile(newer + 1, "id:7\\x"),
                delta(g1, 4) to pendingFile(),
            ),
        )
        val encoded = TrailingReceiveRecord.encode(seen, pending)!!
        assertTrue("\"pendingRevSets\"" in encoded, encoded)
        assertFalse("\"pendingRevs\"" in encoded, "the earlier one-revision form is never written: $encoded")
        assertFalse(delta(g1, 4) in encoded.substringAfter("\"pendingRevSets\""), "a file with no revision has no entry: $encoded")
        // Sorted, and escaped as JSON escapes them.
        assertTrue(""""${delta(g1, 2)}":["\"etag-'1'\"","a","id:7\\x"]""" in encoded, encoded)
        assertEquals(TrailingReceiveRecord.Record(seen, pending), TrailingReceiveRecord.decodeRecord(encoded))
        // Stable: the same set in another order encodes the same, sorted.
        val reordered = mapOf(
            g1 to mapOf(
                delta(g1, 4) to pendingFile(),
                delta(g1, 3) to pendingFile(newer + 1, "id:7\\x"),
                delta(g1, 2) to TrailingReceiveRecord.PendingFile(newer, linkedSetOf("a", "id:7\\x", "\"etag-'1'\"")),
            ),
        )
        assertEquals(encoded, TrailingReceiveRecord.encode(seen, reordered))
        assertEquals(encoded, TrailingReceiveRecord.encode(seen, TrailingReceiveRecord.decodeRecord(encoded).pending), "re-encoded unchanged")
    }

    @Test
    fun aRecordWithoutRevisionsDecodesWithNone() {
        val seenName = delta(g1, 1)
        val pendingName = delta(g1, 2)
        // As a build that recorded versions but no revisions wrote it.
        val text = """{"generations":{"$g1":["$seenName"]},"pending":{"$g1":["$pendingName"]},"pendingVersions":{"$pendingName":$newer}}"""
        assertEquals(mapOf(g1 to mapOf(pendingName to pendingFile(newer))), TrailingReceiveRecord.decodeRecord(text).pending)
        assertEquals(text, TrailingReceiveRecord.encode(mapOf(g1 to setOf(seenName)), TrailingReceiveRecord.decodeRecord(text).pending), "nothing to encode as revisions")
    }

    @Test
    fun anEarlierOneRevisionRecordDecodesAsASetAndReEncodesWithoutIt() {
        val seenName = delta(g1, 1)
        val one = delta(g1, 2)
        val both = delta(g1, 3)
        // As the build that recorded one revision per name wrote it, with one name also in the set form.
        val text = """{"generations":{"$g1":["$seenName"]},"pending":{"$g1":["$one","$both"]},""" +
            """"pendingVersions":{"$one":$newer,"$both":$newer},"pendingRevs":{"$one":"r1","$both":"rb"},""" +
            """"pendingRevSets":{"$both":["ra"]}}"""
        val record = TrailingReceiveRecord.decodeRecord(text)
        assertEquals(mapOf(g1 to mapOf(one to pendingFile(newer, "r1"), both to pendingFile(newer, "ra", "rb"))), record.pending)
        assertEquals(
            """{"generations":{"$g1":["$seenName"]},"pending":{"$g1":["$one","$both"]},""" +
                """"pendingVersions":{"$one":$newer,"$both":$newer},"pendingRevSets":{"$one":["r1"],"$both":["ra","rb"]}}""",
            TrailingReceiveRecord.encode(record.seen, record.pending),
        )
    }

    @Test
    fun revsArePrunedWithTheirNames() {
        val seenName = delta(g1, 1)
        val kept = delta(g1, 2)
        val text = """{"generations":{"$g1":["$seenName"]},"pending":{""" +
            """"$g1":["$seenName","$kept","${delta(g2, 5)}"],"$g2":["${delta(g2, 6)}"]},""" +
            """"pendingVersions":{"$kept":$newer,"$seenName":$newer,"${delta(g2, 5)}":$newer,"${delta(g2, 6)}":$newer},""" +
            """"pendingRevSets":{"$kept":["rk","rk2"],"$seenName":["rs"],"${delta(g2, 5)}":["r5"],"${delta(g2, 6)}":["r6"]}}"""
        val record = TrailingReceiveRecord.decodeRecord(text)
        assertEquals(mapOf(g1 to mapOf(kept to pendingFile(newer, "rk", "rk2"))), record.pending)
        assertEquals(
            """{"generations":{"$g1":["$seenName"]},"pending":{"$g1":["$kept"]},"pendingVersions":{"$kept":$newer},""" +
                """"pendingRevSets":{"$kept":["rk","rk2"]}}""",
            TrailingReceiveRecord.encode(record.seen, record.pending),
        )
        // Recording the name as seen drops its revisions with it.
        assertEquals(
            TrailingReceiveRecord.encode(mapOf(g1 to setOf(seenName, kept))),
            TrailingReceiveRecord.encode(mapOf(g1 to setOf(seenName, kept)), record.pending),
        )
        // And so does removing its generation: nothing is recorded, so nothing is encoded.
        assertNull(TrailingReceiveRecord.encode(emptyMap(), record.pending))
    }
}
