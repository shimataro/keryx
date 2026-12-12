package works.merc.keryx.app.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [TrailingReceiveRecord]'s encoding: the seen names per generation, and the names awaiting an update (`pending`). */
class TrailingReceiveRecordTest {

    private val g1 = "11111111-1111-4111-8111-111111111111"
    private val g2 = "22222222-2222-4222-8222-222222222222"
    private val device = "33333333-3333-4333-8333-333333333333"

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
        val encoded = TrailingReceiveRecord.encode(seen, mapOf(g1 to emptySet()))
        assertEquals(expected, encoded, "an empty pending set is left out")
        assertFalse("pending" in encoded!!)
    }

    @Test
    fun anEmptyRecordEncodesToNull() {
        assertNull(TrailingReceiveRecord.encode(emptyMap()))
        assertNull(TrailingReceiveRecord.encode(emptyMap(), mapOf(g1 to setOf(delta(g1, 2)))))
    }

    @Test
    fun pendingRoundTrips() {
        val seen = mapOf(g1 to setOf(delta(g1, 1)))
        val pending = mapOf(g1 to setOf(delta(g1, 2), delta(g1, 3)))
        val encoded = TrailingReceiveRecord.encode(seen, pending)!!
        assertTrue("\"pending\"" in encoded, encoded)
        assertEquals(TrailingReceiveRecord.Record(seen, pending), TrailingReceiveRecord.decodeRecord(encoded))
        assertEquals(seen, TrailingReceiveRecord.decode(encoded), "decode returns the seen names only")
    }

    @Test
    fun decodeDropsPendingNamesThatAreSeenOfAnotherGenerationOrUnderAnUnrecordedGeneration() {
        val seenName = delta(g1, 1)
        val waiting = delta(g1, 2)
        val text = """{"generations":{"$g1":["$seenName"]},"pending":{""" +
            """"$g1":["$seenName","$waiting","${delta(g2, 5)}","not-a-transport-name"],""" +
            """"$g2":["${delta(g2, 6)}"]}}"""
        val record = TrailingReceiveRecord.decodeRecord(text)
        assertEquals(mapOf(g1 to setOf(seenName)), record.seen)
        assertEquals(mapOf(g1 to setOf(waiting)), record.pending)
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
            g1 to setOf(delta(g1, 1), delta(g1, 2), delta(g2, 3)),
            g2 to setOf(delta(g2, 4)),
        )
        val encoded = TrailingReceiveRecord.encode(seen, pending)!!
        assertEquals(
            """{"generations":{"$g1":["${delta(g1, 1)}"]},"pending":{"$g1":["${delta(g1, 2)}"]}}""",
            encoded,
        )
        // Only pending of generations not in the seen map: nothing pending is left, so the earlier format.
        assertEquals(
            TrailingReceiveRecord.encode(seen),
            TrailingReceiveRecord.encode(seen, mapOf(g2 to setOf(delta(g2, 4)))),
        )
    }
}
