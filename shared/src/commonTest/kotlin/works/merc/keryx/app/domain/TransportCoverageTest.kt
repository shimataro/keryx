package works.merc.keryx.app.domain

import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.CloudDataIncompatibleException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KS_DELTA_GRACE_MS
import works.merc.keryx.app.core.NetworkCondition
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_DISCARDED_TRIM_BYTES
import works.merc.keryx.app.core.SYNC_POINTER_MAX_BYTES
import works.merc.keryx.app.core.SchemaVersionException
import works.merc.keryx.app.data.cloud.CloudFileEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [BaseCoverage], [SyncBaseCache], [SyncPointer] and [SendAttempt]: the pure rules of the delta sync. */
class TransportCoverageTest {
    private val gen = "0f1e2d3c-4b5a-4968-8778-695a4b3c2d1e"
    private val a = "a1b2c3d4-e5f6-4789-8abc-def012345678"
    private val b = "b1b2c3d4-e5f6-4789-8abc-def012345678"

    /** Deltas are created at 1 000 by default, long before [baseCreatedAt]'s vector cutoff. */
    private fun delta(device: String, seq: Long, hash: String = "0123456789ab", createdAt: Long = 1_000) =
        TransportFileName(gen, TransportFileKind.DELTA, device, seq, createdAt, hash)

    private val baseCreatedAt = KS_DELTA_GRACE_MS + 10_000

    /** The device-time rules alone: no delta below is in the listing in hand. */
    private val unlisted: (TransportFileName) -> ServerSeen = { ServerSeen.Unlisted }

    /**
     * A base as a fold builds it: per device of [vector], a chain over the copies it [folded] (by default [delta]'s
     * default copy of every `seq`), each of them a `ks_seen` copy — listed when the fold ran — and every prefix of the
     * chain a checkpoint, as if it had folded a base at each.
     */
    private fun base(
        n: Long,
        vector: Map<String, Long>,
        covered: Map<String, Long?> = emptyMap(),
        createdAt: Long = baseCreatedAt,
        device: String = a,
        folded: List<TransportFileName> = emptyList(),
    ): BaseCoverage {
        val chains = mutableMapOf<String, String>()
        val seen = mutableSetOf<SeenCopy>()
        val checkpoints = mutableSetOf<VectorHead>()
        for ((d, top) in vector) {
            var chain = TransportChain.origin(d)
            for (seq in 1..top) {
                val copy = folded.firstOrNull { it.device == d && it.number == seq } ?: delta(d, seq)
                chain = TransportChain.next(chain, copy.fileName)
                seen += SeenCopy(d, seq, copy.fileName, chain)
                checkpoints += VectorHead(d, seq, chain)
            }
            chains[d] = chain
        }
        return BaseCoverage(
            TransportFileName(gen, TransportFileKind.BASE, device, n, createdAt, "0123456789ab").fileName,
            vector, chains, covered, emptySet(), seen, checkpoints, createdAt,
        )
    }

    @Test
    fun aBaseCoversByItsVectorOrByName() {
        val coverage = base(1, mapOf(a to 3), mapOf(delta(b, 2).fileName to 10))
        assertTrue(coverage.covers(delta(a, 1), ServerSeen.Unlisted))
        assertTrue(coverage.covers(delta(a, 3), ServerSeen.Unlisted))
        assertFalse(coverage.covers(delta(a, 4), ServerSeen.Unlisted))
        assertTrue(coverage.covers(delta(b, 2), ServerSeen.Unlisted))
        assertFalse(coverage.covers(delta(b, 1), ServerSeen.Unlisted))
        assertTrue(coverage.coversSeq(b, 2))
        assertFalse(coverage.coversSeq(b, 1))
    }

    @Test
    fun aVectorDoesNotImplyADuplicateItListsNoneOf() {
        val listed = delta(a, 2)
        val coverage = base(1, mapOf(a to 3), mapOf(listed.fileName to 10))
        assertTrue(coverage.covers(listed, ServerSeen.Unlisted))
        assertFalse(coverage.covers(delta(a, 2, "ba9876543210"), ServerSeen.Unlisted), "a clone's duplicate the base never folded")
        assertTrue(coverage.covers(delta(a, 1), ServerSeen.Unlisted))
    }

    @Test
    fun aVectorImpliesOnlyDeltasCreatedByItsCutoff() {
        val coverage = base(1, mapOf(a to 3))
        assertEquals(baseCreatedAt - KS_DELTA_GRACE_MS, coverage.vectorCutoff)
        assertTrue(coverage.covers(delta(a, 2, createdAt = coverage.vectorCutoff), ServerSeen.Unlisted))
        val young = delta(a, 2, "ba9876543210", createdAt = coverage.vectorCutoff + 1)
        assertFalse(coverage.covers(young, ServerSeen.Unlisted), "a copy of an implied (device, seq) created after the cutoff was never folded")
        assertTrue(coverage.coversSeq(a, 2), "the seq itself stays covered, for the cursor and gaps")
        assertFalse(coverage.coveredBefore(young, ServerSeen.Unlisted, cutoff = Long.MAX_VALUE))

        val listed = base(2, mapOf(a to 3), mapOf(young.fileName to young.createdAt))
        assertTrue(listed.covers(young, ServerSeen.Unlisted), "a name the base lists is covered whatever its age")
    }

    @Test
    fun aDeltaIsCollectableOnceOldEnough() {
        val explicit = delta(a, 5)
        val coverage = base(1, mapOf(a to 3), mapOf(explicit.fileName to 1_000, delta(a, 6).fileName to null))
        assertTrue(coverage.coveredBefore(delta(a, 2), ServerSeen.Unlisted, cutoff = 1_000), "an implied delta by the creation time in its name")
        assertFalse(coverage.coveredBefore(delta(a, 2), ServerSeen.Unlisted, cutoff = 999))
        // A delta the base only names is never collectable through it, however old.
        assertTrue(coverage.covers(explicit, ServerSeen.Unlisted))
        assertFalse(coverage.coveredBefore(explicit, ServerSeen.Unlisted, cutoff = Long.MAX_VALUE), "named, not implied")
        assertFalse(coverage.coveredBefore(explicit, ServerSeen.Listed(0), cutoff = Long.MAX_VALUE), "named, listed old")
        assertFalse(coverage.coveredBefore(delta(a, 6), ServerSeen.Unlisted, cutoff = Long.MAX_VALUE), "named with an unknown time")
        assertFalse(coverage.coveredBefore(delta(a, 9), ServerSeen.Unlisted, cutoff = Long.MAX_VALUE), "not covered at all")
    }

    /** [BaseCoverage.impliesByVector] is [BaseCoverage.covers] without the names, judged by the same rules. */
    @Test
    fun aVectorImpliesWhatItCoversButNoNamedDelta() {
        val named = delta(b, 2)
        val coverage = base(1, mapOf(a to 3, b to 4), mapOf(named.fileName to 10))
        assertTrue(coverage.impliesByVector(delta(a, 2), ServerSeen.Unlisted))
        assertTrue(coverage.impliesByVector(delta(a, 2), ServerSeen.Listed(coverage.vectorCutoff)))
        assertFalse(coverage.impliesByVector(delta(a, 2), ServerSeen.Listed(coverage.vectorCutoff + 1)), "seen late by the server")
        assertFalse(coverage.impliesByVector(delta(a, 2), ServerSeen.Listed(null)), "unknown server time")
        assertFalse(coverage.impliesByVector(delta(a, 4), ServerSeen.Unlisted), "beyond the vector")
        assertFalse(coverage.impliesByVector(delta(a, 2, createdAt = coverage.vectorCutoff + 1), ServerSeen.Unlisted), "created after the cutoff")
        assertTrue(coverage.covers(named, ServerSeen.Unlisted))
        assertFalse(coverage.impliesByVector(named, ServerSeen.Unlisted), "a named delta")
        assertFalse(coverage.impliesByVector(delta(b, 2, "ba9876543210"), ServerSeen.Unlisted), "another copy of a named (device, seq)")
        assertTrue(coverage.impliesByVector(delta(b, 3), ServerSeen.Unlisted))
    }

    @Test
    fun dominationIsAStrictOrder() {
        val small = base(1, mapOf(a to 2), mapOf(delta(b, 4).fileName to 0))
        val large = base(2, mapOf(a to 3, b to 4))
        assertTrue(large.dominates(small, unlisted))
        assertFalse(small.dominates(large, unlisted))

        val equalLow = base(3, mapOf(a to 3, b to 4), device = a)
        val equalHigh = base(3, mapOf(a to 3, b to 4), device = b)
        assertTrue(equalHigh.dominates(equalLow, unlisted) != equalLow.dominates(equalHigh, unlisted), "equal coverage: exactly one dominates, by name")
        assertFalse(equalLow.dominates(equalLow, unlisted))

        val incomparable = base(4, mapOf(a to 5))
        assertFalse(incomparable.dominates(large, unlisted))
        assertFalse(large.dominates(incomparable, unlisted))
    }

    @Test
    fun anOlderBaseNeverDominatesANewerOne() {
        val newer = base(1, mapOf(a to 2))
        val olderButLarger = base(2, mapOf(a to 3), createdAt = baseCreatedAt - 1)
        assertFalse(olderButLarger.dominates(newer, unlisted), "its vector cutoff is earlier: it may not imply what the newer one does")
        assertFalse(newer.dominates(olderButLarger, unlisted))
    }

    @Test
    fun equalCoverageIsDecidedByCreationTimeThenByName() {
        val earlier = base(1, mapOf(a to 3), device = b)
        val later = base(1, mapOf(a to 3), createdAt = baseCreatedAt + 1, device = a)
        assertTrue(later.dominates(earlier, unlisted), "the later one wins although its name is smaller")
        assertFalse(earlier.dominates(later, unlisted))

        val sameTimeLow = base(2, mapOf(a to 3), device = a)
        val sameTimeHigh = base(2, mapOf(a to 3), device = b)
        assertTrue(sameTimeHigh.dominates(sameTimeLow, unlisted))
        assertFalse(sameTimeLow.dominates(sameTimeHigh, unlisted))
    }

    @Test
    fun aBaseDoesNotDominateOneListingADuplicateItLacks() {
        val withClone = base(1, mapOf(a to 1), mapOf(delta(a, 1).fileName to 0, delta(a, 1, "ba9876543210").fileName to 0))
        val implied = base(2, mapOf(a to 2))
        assertFalse(implied.dominates(withClone, unlisted), "a vector alone cannot vouch for both copies")
    }

    /**
     * Naming a young copy of a `(device, seq)` stops the vector implying the old one. In transport format 3 that kept
     * the naming base from dominating one whose vector implies the old copy, since deleting it could remove the old
     * copy's only cover; a base that knows the other's head folded that very copy, so it dominates — and one that does
     * not know the head (it never folded the other) still does not.
     */
    @Test
    fun aBaseDoesNotDominateOneWhoseImpliedSeqItListsByName() {
        val grace = KS_DELTA_GRACE_MS
        val young = delta(b, 1, "ba9876543210", createdAt = 3 * grace)
        val implying = base(1, mapOf(b to 1), createdAt = 2 * grace)
        val naming = base(2, mapOf(b to 1), mapOf(young.fileName to young.createdAt), createdAt = 3 * grace)
        val oldCopy = delta(b, 1)
        assertTrue(implying.covers(oldCopy, ServerSeen.Unlisted))
        assertFalse(naming.covers(oldCopy, ServerSeen.Unlisted), "naming the young copy stops the vector implying the old one")
        assertTrue(naming.dominates(implying, unlisted), "it knows the implying base's head: the old copy is on its chain")

        val otherLineage = base(2, mapOf(b to 1), mapOf(young.fileName to young.createdAt), createdAt = 3 * grace, folded = listOf(young))
        assertFalse(otherLineage.dominates(implying, unlisted), "a head it does not know: it never folded the old copy")

        val withoutName = base(2, mapOf(b to 1), createdAt = 3 * grace)
        assertTrue(withoutName.dominates(implying, unlisted))
    }

    /**
     * A listed delta is implied by the vector only if, on top of the device-time rules, its server-side
     * modification time is known and at or before the vector cutoff. Coverage by name ignores it.
     */
    @Test
    fun aListedDeltaIsImpliedOnlyWhenTheServerSawItByTheCutoff() {
        val coverage = base(1, mapOf(a to 3), mapOf(delta(b, 2).fileName to 10))
        val cutoff = coverage.vectorCutoff
        val implied = delta(a, 2)
        assertTrue(coverage.covers(implied, ServerSeen.Listed(cutoff)), "modified exactly at the cutoff")
        assertTrue(coverage.covers(implied, ServerSeen.Listed(0)))
        assertFalse(coverage.covers(implied, ServerSeen.Listed(cutoff + 1)), "written after the cutoff by the server's clock")
        assertFalse(coverage.covers(implied, ServerSeen.Listed(null)), "an unknown server time never implies")
        assertTrue(coverage.covers(implied, ServerSeen.Unlisted), "unlisted: the device-time rules alone")

        // The server's condition only narrows: a delta the device-time rules reject stays uncovered.
        assertFalse(coverage.covers(delta(a, 4), ServerSeen.Listed(0)), "beyond the vector")
        assertFalse(coverage.covers(delta(a, 2, "ba9876543210", createdAt = cutoff + 1), ServerSeen.Listed(0)), "young by the device's clock")

        // A name the base lists is covered whatever the server says.
        assertTrue(coverage.covers(delta(b, 2), ServerSeen.Listed(null)))
        assertTrue(coverage.covers(delta(b, 2), ServerSeen.Listed(Long.MAX_VALUE)))
    }

    /** A delta written days late by a clock days behind: old by its name, young by the server. */
    @Test
    fun aDeltaFromAClockDaysBehindIsNotImpliedWhileTheServerSawItLate() {
        val days = 3 * 24 * 60 * 60 * 1000L
        val lagging = delta(a, 2, createdAt = days)
        val coverage = base(1, mapOf(a to 3), createdAt = 10 * days, folded = listOf(lagging))
        assertTrue(coverage.covers(lagging, ServerSeen.Unlisted))
        assertFalse(coverage.covers(lagging, ServerSeen.Listed(coverage.vectorCutoff + 1)))
        assertFalse(coverage.coveredBefore(lagging, ServerSeen.Listed(coverage.vectorCutoff + 1), cutoff = Long.MAX_VALUE))
        assertTrue(coverage.coveredBefore(lagging, ServerSeen.Listed(coverage.vectorCutoff), cutoff = days))
        assertFalse(coverage.coveredBefore(lagging, ServerSeen.Listed(coverage.vectorCutoff), cutoff = days - 1), "the device-time cutoff still applies")
    }

    @Test
    fun copiesOfOneNameAreSeenByTheirLatestTimeOrAsUnknown() {
        val name = delta(a, 1).fileName
        fun entry(modified: Long?, rev: String = "r") = CloudFileEntry(name, rev, 10, serverAgeMillis = 5, serverModifiedMillis = modified)
        assertEquals(ServerSeen.Listed(7), ServerSeen.ofCopies(listOf(entry(7))))
        assertEquals(ServerSeen.Listed(9), ServerSeen.ofCopies(listOf(entry(7, "r1"), entry(9, "r2"), entry(8, "r3"))), "the latest copy")
        assertEquals(ServerSeen.Listed(null), ServerSeen.ofCopies(listOf(entry(7, "r1"), entry(null, "r2"))), "any unknown copy")
        assertEquals(ServerSeen.Listed(null), ServerSeen.ofCopies(listOf(entry(null))))
        assertFailsWith<IllegalArgumentException> { ServerSeen.ofCopies(emptyList()) }
    }

    @Test
    fun theListingsServerTimeIsTheEarliestModifiedPlusAge() {
        fun entry(age: Long?, modified: Long?) = CloudFileEntry("f", "r", 1, serverAgeMillis = age, serverModifiedMillis = modified)
        assertNull(listingServerNow(emptyList()))
        assertNull(listingServerNow(listOf(entry(null, 5), entry(5, null), entry(null, null))), "no entry carries both")
        assertEquals(105, listingServerNow(listOf(entry(5, 100))))
        assertEquals(
            100,
            listingServerNow(listOf(entry(10, 100), entry(0, 100), entry(null, 1), entry(1, null), entry(50, 60))),
            "of several pages, the earliest",
        )
    }

    @Test
    fun aDeltaIsOldEnoughOnlyWhenEveryListedCopyIsByTheServersClock() {
        fun entry(age: Long?) = CloudFileEntry("f", "r", 1, serverAgeMillis = age, serverModifiedMillis = 0)
        assertFalse(listedCopiesOldEnough(emptyList()), "not listed")
        assertTrue(listedCopiesOldEnough(listOf(entry(KS_DELTA_GRACE_MS))), "exactly the grace period")
        assertFalse(listedCopiesOldEnough(listOf(entry(KS_DELTA_GRACE_MS - 1))))
        assertFalse(listedCopiesOldEnough(listOf(entry(null))), "an unknown age")
        assertTrue(listedCopiesOldEnough(listOf(entry(KS_DELTA_GRACE_MS), entry(10 * KS_DELTA_GRACE_MS))))
        assertFalse(listedCopiesOldEnough(listOf(entry(10 * KS_DELTA_GRACE_MS), entry(KS_DELTA_GRACE_MS - 1))), "one young copy")
        assertFalse(listedCopiesOldEnough(listOf(entry(10 * KS_DELTA_GRACE_MS), entry(null))), "one unknown copy")
    }

    /**
     * [BaseCoverage.dominates] judges every vector implication by the lookup: a delta the other base names that this
     * one's vector implies only by the device's clock, but the server saw after the cutoff, is not covered here.
     */
    @Test
    fun dominationJudgesImplicationByTheListingsServerTimes() {
        val named = delta(b, 1)
        val small = base(1, mapOf(a to 1), mapOf(named.fileName to 1_000))
        val large = base(2, mapOf(a to 1, b to 1))
        assertTrue(large.dominates(small, unlisted))
        assertTrue(large.dominates(small) { ServerSeen.Listed(large.vectorCutoff) })
        assertFalse(large.dominates(small) { ServerSeen.Listed(large.vectorCutoff + 1) }, "the server saw it after the cutoff")
        assertFalse(large.dominates(small) { ServerSeen.Listed(null) }, "the server's time is unknown")
        val onlyNamed: (TransportFileName) -> ServerSeen = { if (it == named) ServerSeen.Listed(null) else ServerSeen.Unlisted }
        assertFalse(large.dominates(small, onlyNamed), "the lookup is consulted per name")
        val onlyOthers: (TransportFileName) -> ServerSeen = { if (it == named) ServerSeen.Listed(0) else ServerSeen.Listed(null) }
        assertTrue(large.dominates(small, onlyOthers))
    }

    @Test
    fun theBaseCacheRoundTripsAndDropsWhatIsNotABase() {
        val coverage = base(1, mapOf(a to 3), mapOf(delta(b, 2).fileName to 10, delta(b, 3).fileName to null), createdAt = 7)
        assertEquals(mapOf(coverage.name to coverage), SyncBaseCache.decode(SyncBaseCache.encode(listOf(coverage))))
        assertEquals(emptyMap(), SyncBaseCache.decode("{not json"))
        assertEquals(emptyMap(), SyncBaseCache.decode(null))
        val notABase = coverage.copy(name = delta(a, 1).fileName)
        assertEquals(emptyMap(), SyncBaseCache.decode(SyncBaseCache.encode(listOf(notABase))))
    }

    @Test
    fun theOwnListedRecordMergeKeepsTheLatestTimeAndAnUnknownOneForGood() {
        assertEquals(5L, OwnListedRecord.merge(present = false, recorded = null, seen = ServerSeen.Listed(5L)), "first sighting")
        assertEquals(null, OwnListedRecord.merge(present = false, recorded = null, seen = ServerSeen.Listed(null)), "first sighting, unknown")
        assertEquals(7L, OwnListedRecord.merge(present = true, recorded = 7L, seen = ServerSeen.Listed(5L)), "never lowered")
        assertEquals(9L, OwnListedRecord.merge(present = true, recorded = 7L, seen = ServerSeen.Listed(9L)), "raised")
        assertEquals(null, OwnListedRecord.merge(present = true, recorded = 7L, seen = ServerSeen.Listed(null)), "turns unknown")
        assertEquals(null, OwnListedRecord.merge(present = true, recorded = null, seen = ServerSeen.Listed(9L)), "stays unknown")
    }

    @Test
    fun theOwnListedRecordRoundTripsAndDecodesAnythingUnreadableAsEmpty() {
        val record = mapOf(
            delta(a, 2).fileName to 1_700_000_000_123L,
            delta(a, 1).fileName to 0L,
            delta(a, 3).fileName to Long.MAX_VALUE,
            delta(a, 4).fileName to null,
        )
        assertEquals(record, OwnListedRecord.decode(OwnListedRecord.encode(record)))
        assertEquals(OwnListedRecord.encode(record), OwnListedRecord.encode(record.entries.reversed().associate { it.key to it.value }), "order-independent")
        assertEquals(emptyMap(), OwnListedRecord.decode(OwnListedRecord.encode(emptyMap())))
        assertEquals(mapOf("x" to 1L), OwnListedRecord.decode("""{"listed":{"x":1},"extra":true}"""), "unknown keys are ignored")
        assertEquals(mapOf("x" to null, "y" to 2L), OwnListedRecord.decode("""{"listed":{"x":null,"y":2}}"""), "an unknown time decodes as null")
        assertTrue(""""${delta(a, 4).fileName}":null""" in OwnListedRecord.encode(record), "an unknown time is stored as null")
        for (bad in listOf(null, "", "{not json", "[]", "{}", """{"listed":[]}""", """{"listed":{"x":"y"}}""", """{"listed":null}""")) {
            assertEquals(emptyMap(), OwnListedRecord.decode(bad), "$bad")
        }
    }

    @Test
    fun thePointerRoundTripsAndRejectsWhatItCannotUse() {
        assertEquals(Result.Ok(SyncPointer.Parsed(gen, created = false)), SyncPointer.parse(SyncPointer.encode(gen)))
        assertEquals(Result.Ok(SyncPointer.Parsed(gen, created = false)), SyncPointer.parse("""{"format":4,"generation":"$gen","extra":1}"""))
        for (bad in listOf("", "[]", """{"generation":"$gen"}""", """{"format":"3","generation":"$gen"}""", """{"format":2,"generation":"$gen"}""",
            """{"format":3}""", """{"format":3,"generation":"NOT-A-UUID"}""", """{"format":3,"generation":3}""")) {
            val result = SyncPointer.parse(bad)
            assertIs<Result.Err>(result, bad)
            assertIs<CloudDataIncompatibleException>(result.exception, bad)
        }
        val newer = SyncPointer.parse("""{"format":5}""")
        assertIs<Result.Err>(newer)
        assertIs<SchemaVersionException>(newer.exception)
    }

    /**
     * `"created":true` — a pointer created where none was in place — round-trips; a pointer without it (an earlier
     * build's, a reset's) and any value other than the JSON boolean `true` read as not created, and unknown fields
     * are still ignored. A pointer not created is written without the field, as before it existed.
     */
    @Test
    fun thePointerCarriesCreatedOnlyAsTheBooleanTrue() {
        assertEquals(Result.Ok(SyncPointer.Parsed(gen, created = true)), SyncPointer.parse(SyncPointer.encode(gen, created = true)))
        assertTrue(""""created":true""" in SyncPointer.encode(gen, created = true))
        assertFalse("created" in SyncPointer.encode(gen))
        assertEquals(
            Result.Ok(SyncPointer.Parsed(gen, created = true)),
            SyncPointer.parse("""{"format":4,"generation":"$gen","created":true,"extra":"x"}"""),
        )
        for (notCreated in listOf("false", "\"true\"", "1", "null", "{}", "[true]")) {
            val text = """{"format":4,"generation":"$gen","created":$notCreated}"""
            assertEquals(Result.Ok(SyncPointer.Parsed(gen, created = false)), SyncPointer.parse(text), text)
        }
    }

    /**
     * `"replaced"` — the generation a reset's or self-repair's write replaced — round-trips as a generation id or JSON
     * `null`, and is left out when absent (an earlier build's pointer, or one created where none was). Read back, a
     * missing field is [SyncPointer.Replaced.Absent], a generation id [SyncPointer.Replaced.Generation], and `null`,
     * a number or a malformed id [SyncPointer.Replaced.Unknown].
     */
    @Test
    fun thePointerCarriesTheGenerationItReplaced() {
        val other = "0f1e2d3c-4b5a-6978-8796-a5b4c3d2e1f0"
        val named = SyncPointer.Replaced.Generation(other)
        assertTrue(""""replaced":"$other"""" in SyncPointer.encode(gen, replaced = named))
        assertEquals(Result.Ok(SyncPointer.Parsed(gen, created = false, replaced = named)), SyncPointer.parse(SyncPointer.encode(gen, replaced = named)))
        assertTrue(""""replaced":null""" in SyncPointer.encode(gen, replaced = SyncPointer.Replaced.Unknown))
        assertEquals(
            Result.Ok(SyncPointer.Parsed(gen, created = false, replaced = SyncPointer.Replaced.Unknown)),
            SyncPointer.parse(SyncPointer.encode(gen, replaced = SyncPointer.Replaced.Unknown)),
        )
        assertFalse("replaced" in SyncPointer.encode(gen))
        assertFalse("replaced" in SyncPointer.encode(gen, created = true))

        fun read(field: String?) = SyncPointer.parse(
            if (field == null) """{"format":4,"generation":"$gen"}""" else """{"format":4,"generation":"$gen","replaced":$field}""",
        )
        assertEquals(Result.Ok(SyncPointer.Parsed(gen, created = false, replaced = named)), read("\"$other\""))
        assertEquals(Result.Ok(SyncPointer.Parsed(gen, created = false, replaced = SyncPointer.Replaced.Absent)), read(null))
        for (unknown in listOf("null", "3", "\"NOT-A-UUID\"", "true", "{}")) {
            assertEquals(Result.Ok(SyncPointer.Parsed(gen, created = false, replaced = SyncPointer.Replaced.Unknown)), read(unknown), unknown)
        }
    }

    /**
     * `"discarded"` — every earlier reset's discard the pointer carries — round-trips in order, each pair once, and is
     * left out when empty; a reader skips an entry that is not an object of two different generation ids, and a field
     * that is not an array reads as empty. [SyncPointer.discardsToCarry] adds the pointer's own `"replaced"` pair.
     */
    @Test
    fun thePointerCarriesTheDiscardsOfEarlierResets() {
        val x = "0f1e2d3c-4b5a-6978-8796-a5b4c3d2e1f0"
        val y = "1f1e2d3c-4b5a-6978-8796-a5b4c3d2e1f0"
        val list = listOf(SyncPointer.Discard(x, y), SyncPointer.Discard(y, gen))
        val text = SyncPointer.encode(gen, replaced = SyncPointer.Replaced.Unknown, discarded = list + list.first())
        assertTrue(""""discarded":[{"generation":"$x","replacedBy":"$y"},{"generation":"$y","replacedBy":"$gen"}]""" in text, text)
        assertEquals(
            Result.Ok(SyncPointer.Parsed(gen, created = false, replaced = SyncPointer.Replaced.Unknown, discarded = list)),
            SyncPointer.parse(text),
        )
        assertFalse("discarded" in SyncPointer.encode(gen))
        fun read(field: String) = (SyncPointer.parse("""{"format":4,"generation":"$gen","discarded":$field}""") as Result.Ok).value.discarded
        assertEquals(
            listOf(SyncPointer.Discard(x, y)),
            read(
                """[{"generation":"$x","replacedBy":"$y"},{"generation":"$x"},{"generation":"$x","replacedBy":"$x"},"$x",3,""" +
                    """{"generation":"NOT","replacedBy":"$y"},{"generation":"$x","replacedBy":"$y","extra":1}]""",
            ),
        )
        for (notAList in listOf("null", "{}", "\"x\"", "3")) assertEquals(emptyList(), read(notAList), notAList)
        assertEquals(
            listOf(SyncPointer.Discard(x, y), SyncPointer.Discard(y, gen)),
            SyncPointer.discardsToCarry(gen, SyncPointer.Replaced.Generation(y), listOf(SyncPointer.Discard(x, y))),
        )
        assertEquals(listOf(SyncPointer.Discard(x, y)), SyncPointer.discardsToCarry(gen, SyncPointer.Replaced.Unknown, listOf(SyncPointer.Discard(x, y))))
        assertEquals(emptyList(), SyncPointer.discardsToCarry(gen, SyncPointer.Replaced.Generation(gen), emptyList()))
    }

    /**
     * [SyncPointer.trimDiscarded]: while what is kept passes the threshold, the oldest entries [confirmed] finds go, and an
     * unconfirmed one stays wherever it is; past the cap, the oldest left are retired and go, skipping one that may not
     * be; a failed lookup or retirement is returned, never taken as an absence; and while it fits nothing is looked up.
     */
    @Test
    fun theDiscardedListIsTrimmedOnlyOfConfirmedOrRetiredEntriesOldestFirst() = runTest {
        val ids = List(10) { "0f1e2d3c-4b5a-6978-8796-a5b4c3d2e1${it.toString().padStart(2, '0')}" }
        val list = ids.map { SyncPointer.Discard(it, gen) }
        val size: (List<SyncPointer.Discard>) -> Int = { it.size }
        val asked = mutableListOf<Int>()
        val retired = mutableListOf<Int>()
        suspend fun trim(
            limit: Long,
            cap: Long = 100,
            retirable: (Int) -> Boolean = { true },
            retire: (Int) -> Result<Unit> = { Result.Ok(Unit) },
            confirmed: (Int) -> Result<Boolean>,
        ) = SyncPointer.trimDiscarded(
            list, limit, cap, size,
            confirmed = { asked += list.indexOf(it); confirmed(list.indexOf(it)) },
            retire = { retired += list.indexOf(it); retire(list.indexOf(it)) },
            retirable = { retirable(list.indexOf(it)) },
        )
        fun ok(r: Result<List<SyncPointer.Discard>>) = (r as Result.Ok).value

        assertEquals(list, ok(trim(10) { Result.Ok(true) }), "fits: kept whole")
        assertEquals(emptyList(), asked, "nothing looked up while it fits")

        assertEquals(listOf(1, 4, 6, 7, 8, 9).map(list::get), ok(trim(6) { Result.Ok(it != 1 && it != 4) }), "0, 2, 3, 5 go; 1 and 4 stay")
        assertEquals(listOf(0, 1, 2, 3, 4, 5), asked, "oldest first, stopping once it fits")
        assertEquals(emptyList(), retired, "under the cap: nothing retired")

        asked.clear()
        assertEquals(list, ok(trim(3) { Result.Ok(false) }), "none confirmed, under the cap: kept whole, past the limit")
        assertEquals((0..9).toList(), asked)
        assertEquals((3..9).map(list::get), ok(trim(3) { Result.Ok(it < 3) }), "only the confirmed go while under the cap")

        retired.clear()
        assertEquals((4..9).map(list::get), ok(trim(3, cap = 6) { Result.Ok(false) }), "past the cap: the oldest are retired")
        assertEquals(listOf(0, 1, 2, 3), retired)
        retired.clear()
        assertEquals(listOf(list[0]) + (5..9).map(list::get), ok(trim(3, cap = 6, retirable = { it != 0 }) { Result.Ok(false) }))
        assertEquals(listOf(1, 2, 3, 4), retired, "one that may not be retired is skipped and kept")

        // 700 unconfirmed discards, at the real limits: retired oldest first until the pointer fits under the cap.
        val many = List(700) { i -> SyncPointer.Discard(gen.dropLast(4) + i.toString().padStart(4, '0'), gen) }
        val encoded: (List<SyncPointer.Discard>) -> Int = { SyncPointer.encode(gen, discarded = it).encodeToByteArray().size }
        assertTrue(encoded(many) > SYNC_POINTER_MAX_BYTES)
        val retiredMany = mutableListOf<SyncPointer.Discard>()
        val keptMany = ok(
            SyncPointer.trimDiscarded(
                many, SYNC_POINTER_DISCARDED_TRIM_BYTES, SYNC_POINTER_MAX_BYTES, encoded,
                confirmed = { Result.Ok(false) },
                retire = { retiredMany += it; Result.Ok(Unit) },
            ),
        )
        assertTrue(encoded(keptMany) <= SYNC_POINTER_MAX_BYTES, "${encoded(keptMany)}")
        assertEquals(many.take(retiredMany.size), retiredMany, "retired oldest first")
        assertEquals(many.drop(retiredMany.size), keptMany)
        assertTrue(encoded(keptMany.drop(0) + retiredMany.last()) > SYNC_POINTER_MAX_BYTES, "no more retired than needed")

        val failure = Result.Err(CloudStorageException("HTTP 500"))
        assertEquals(failure, trim(3) { if (it == 2) failure else Result.Ok(true) }, "a failed lookup fails the trim")
        assertEquals(failure, trim(3, cap = 6, retire = { if (it == 1) failure else Result.Ok(Unit) }) { Result.Ok(false) }, "so does a failed retirement")
    }

    @Test
    fun aSendAttemptRoundTripsAndRejectsMalformedRecords() {
        val name = delta(a, 7)
        for (attempt in listOf(SendAttempt(7, name, 42, false), SendAttempt(7, name, null, true), SendAttempt(7, name, 42, false, bodyFilesSeenAt = 5))) {
            assertEquals(attempt, SendAttempt.decode(attempt.encode()))
        }
        assertEquals(SendAttempt(7, name, 42, false, name.createdAt), SendAttempt.decode("7|${name.fileName}|42|0"), "one of an earlier version")
        assertNull(SendAttempt.decode(null))
        assertNull(SendAttempt.decode("7|${name.fileName}|42"))
        assertNull(SendAttempt.decode("8|${name.fileName}|42|0"), "the number must match the name")
        assertNull(SendAttempt.decode("7|not-a-name|42|0"))
        assertNull(SendAttempt.decode("7|${name.fileName}|x|0"))
        assertNull(SendAttempt.decode("7|${name.fileName}|42|2"))
        assertNull(SendAttempt.decode("7|${name.fileName}|42|0|x"))
    }

    @Test
    fun foldingIsAllowedOnlyOnAnUnrestrictedNetwork() {
        assertTrue(NetworkUsagePolicy.compactionAllowed(NetworkCondition(metered = false, dataSaver = false)))
        assertFalse(NetworkUsagePolicy.compactionAllowed(NetworkCondition(metered = true, dataSaver = false)))
        assertFalse(NetworkUsagePolicy.compactionAllowed(NetworkCondition(metered = false, dataSaver = true)))
    }
}
