package works.merc.keryx.app.domain

import works.merc.keryx.app.core.CloudDataIncompatibleException
import works.merc.keryx.app.core.KS_DELTA_GRACE_MS
import works.merc.keryx.app.core.NetworkCondition
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SchemaVersionException
import kotlin.test.Test
import kotlin.test.assertEquals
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

    private fun base(n: Long, vector: Map<String, Long>, covered: Map<String, Long?> = emptyMap(), createdAt: Long = baseCreatedAt, device: String = a) =
        BaseCoverage(TransportFileName(gen, TransportFileKind.BASE, device, n, createdAt, "0123456789ab").fileName, vector, covered, createdAt)

    @Test
    fun aBaseCoversByItsVectorOrByName() {
        val coverage = base(1, mapOf(a to 3), mapOf(delta(b, 2).fileName to 10))
        assertTrue(coverage.covers(delta(a, 1)))
        assertTrue(coverage.covers(delta(a, 3)))
        assertFalse(coverage.covers(delta(a, 4)))
        assertTrue(coverage.covers(delta(b, 2)))
        assertFalse(coverage.covers(delta(b, 1)))
        assertTrue(coverage.coversSeq(b, 2))
        assertFalse(coverage.coversSeq(b, 1))
    }

    @Test
    fun aVectorDoesNotImplyADuplicateItListsNoneOf() {
        val listed = delta(a, 2)
        val coverage = base(1, mapOf(a to 3), mapOf(listed.fileName to 10))
        assertTrue(coverage.covers(listed))
        assertFalse(coverage.covers(delta(a, 2, "ba9876543210")), "a clone's duplicate the base never folded")
        assertTrue(coverage.covers(delta(a, 1)))
    }

    @Test
    fun aVectorImpliesOnlyDeltasCreatedByItsCutoff() {
        val coverage = base(1, mapOf(a to 3))
        assertEquals(baseCreatedAt - KS_DELTA_GRACE_MS, coverage.vectorCutoff)
        assertTrue(coverage.covers(delta(a, 2, createdAt = coverage.vectorCutoff)))
        val young = delta(a, 2, "ba9876543210", createdAt = coverage.vectorCutoff + 1)
        assertFalse(coverage.covers(young), "a copy of an implied (device, seq) created after the cutoff was never folded")
        assertTrue(coverage.coversSeq(a, 2), "the seq itself stays covered, for the cursor and gaps")
        assertFalse(coverage.coveredBefore(young, cutoff = Long.MAX_VALUE))

        val listed = base(2, mapOf(a to 3), mapOf(young.fileName to young.createdAt))
        assertTrue(listed.covers(young), "a name the base lists is covered whatever its age")
    }

    @Test
    fun aDeltaIsCollectableOnceOldEnough() {
        val explicit = delta(a, 5)
        val coverage = base(1, mapOf(a to 3), mapOf(explicit.fileName to 1_000, delta(a, 6).fileName to null))
        assertTrue(coverage.coveredBefore(delta(a, 2), cutoff = 1_000), "an implied delta by the creation time in its name")
        assertFalse(coverage.coveredBefore(delta(a, 2), cutoff = 999))
        assertTrue(coverage.coveredBefore(explicit, cutoff = 1_000))
        assertFalse(coverage.coveredBefore(explicit, cutoff = 999))
        assertFalse(coverage.coveredBefore(delta(a, 6), cutoff = baseCreatedAt - 1), "unknown time: the base's own")
        assertTrue(coverage.coveredBefore(delta(a, 6), cutoff = baseCreatedAt))
        assertFalse(coverage.coveredBefore(delta(a, 9), cutoff = Long.MAX_VALUE), "not covered at all")
    }

    @Test
    fun dominationIsAStrictOrder() {
        val small = base(1, mapOf(a to 2), mapOf(delta(b, 4).fileName to 0))
        val large = base(2, mapOf(a to 3, b to 4))
        assertTrue(large.dominates(small))
        assertFalse(small.dominates(large))

        val equalLow = base(3, mapOf(a to 3, b to 4), device = a)
        val equalHigh = base(3, mapOf(a to 3, b to 4), device = b)
        assertTrue(equalHigh.dominates(equalLow) != equalLow.dominates(equalHigh), "equal coverage: exactly one dominates, by name")
        assertFalse(equalLow.dominates(equalLow))

        val incomparable = base(4, mapOf(a to 5))
        assertFalse(incomparable.dominates(large))
        assertFalse(large.dominates(incomparable))
    }

    @Test
    fun anOlderBaseNeverDominatesANewerOne() {
        val newer = base(1, mapOf(a to 2))
        val olderButLarger = base(2, mapOf(a to 3), createdAt = baseCreatedAt - 1)
        assertFalse(olderButLarger.dominates(newer), "its vector cutoff is earlier: it may not imply what the newer one does")
        assertFalse(newer.dominates(olderButLarger))
    }

    @Test
    fun equalCoverageIsDecidedByCreationTimeThenByName() {
        val earlier = base(1, mapOf(a to 3), device = b)
        val later = base(1, mapOf(a to 3), createdAt = baseCreatedAt + 1, device = a)
        assertTrue(later.dominates(earlier), "the later one wins although its name is smaller")
        assertFalse(earlier.dominates(later))

        val sameTimeLow = base(2, mapOf(a to 3), device = a)
        val sameTimeHigh = base(2, mapOf(a to 3), device = b)
        assertTrue(sameTimeHigh.dominates(sameTimeLow))
        assertFalse(sameTimeLow.dominates(sameTimeHigh))
    }

    @Test
    fun aBaseDoesNotDominateOneListingADuplicateItLacks() {
        val withClone = base(1, mapOf(a to 1), mapOf(delta(a, 1).fileName to 0, delta(a, 1, "ba9876543210").fileName to 0))
        val implied = base(2, mapOf(a to 2))
        assertFalse(implied.dominates(withClone), "a vector alone cannot vouch for both copies")
    }

    @Test
    fun aBaseDoesNotDominateOneWhoseImpliedSeqItListsByName() {
        val grace = KS_DELTA_GRACE_MS
        val young = delta(b, 1, "ba9876543210", createdAt = 3 * grace)
        val implying = base(1, mapOf(b to 1), createdAt = 2 * grace)
        val naming = base(2, mapOf(b to 1), mapOf(young.fileName to young.createdAt), createdAt = 3 * grace)
        val oldCopy = delta(b, 1)
        assertTrue(implying.covers(oldCopy))
        assertFalse(naming.covers(oldCopy), "naming the young copy stops the vector implying the old one")
        assertFalse(naming.dominates(implying), "deleting it could remove the old copy's only cover")

        val withoutName = base(2, mapOf(b to 1), createdAt = 3 * grace)
        assertTrue(withoutName.dominates(implying))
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
    fun thePointerRoundTripsAndRejectsWhatItCannotUse() {
        assertEquals(Result.Ok(SyncPointer.Parsed(gen, created = false)), SyncPointer.parse(SyncPointer.encode(gen)))
        assertEquals(Result.Ok(SyncPointer.Parsed(gen, created = false)), SyncPointer.parse("""{"format":3,"generation":"$gen","extra":1}"""))
        for (bad in listOf("", "[]", """{"generation":"$gen"}""", """{"format":"3","generation":"$gen"}""", """{"format":2,"generation":"$gen"}""",
            """{"format":3}""", """{"format":3,"generation":"NOT-A-UUID"}""", """{"format":3,"generation":3}""")) {
            val result = SyncPointer.parse(bad)
            assertIs<Result.Err>(result, bad)
            assertIs<CloudDataIncompatibleException>(result.exception, bad)
        }
        val newer = SyncPointer.parse("""{"format":4}""")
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
            SyncPointer.parse("""{"format":3,"generation":"$gen","created":true,"extra":"x"}"""),
        )
        for (notCreated in listOf("false", "\"true\"", "1", "null", "{}", "[true]")) {
            val text = """{"format":3,"generation":"$gen","created":$notCreated}"""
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
            if (field == null) """{"format":3,"generation":"$gen"}""" else """{"format":3,"generation":"$gen","replaced":$field}""",
        )
        assertEquals(Result.Ok(SyncPointer.Parsed(gen, created = false, replaced = named)), read("\"$other\""))
        assertEquals(Result.Ok(SyncPointer.Parsed(gen, created = false, replaced = SyncPointer.Replaced.Absent)), read(null))
        for (unknown in listOf("null", "3", "\"NOT-A-UUID\"", "true", "{}")) {
            assertEquals(Result.Ok(SyncPointer.Parsed(gen, created = false, replaced = SyncPointer.Replaced.Unknown)), read(unknown), unknown)
        }
    }

    @Test
    fun aSendAttemptRoundTripsAndRejectsMalformedRecords() {
        val name = delta(a, 7)
        for (attempt in listOf(SendAttempt(7, name, 42, false), SendAttempt(7, name, null, true))) {
            assertEquals(attempt, SendAttempt.decode(attempt.encode()))
        }
        assertNull(SendAttempt.decode(null))
        assertNull(SendAttempt.decode("7|${name.fileName}|42"))
        assertNull(SendAttempt.decode("8|${name.fileName}|42|0"), "the number must match the name")
        assertNull(SendAttempt.decode("7|not-a-name|42|0"))
        assertNull(SendAttempt.decode("7|${name.fileName}|x|0"))
        assertNull(SendAttempt.decode("7|${name.fileName}|42|2"))
    }

    @Test
    fun foldingIsAllowedOnlyOnAnUnrestrictedNetwork() {
        assertTrue(NetworkUsagePolicy.compactionAllowed(NetworkCondition(metered = false, dataSaver = false)))
        assertFalse(NetworkUsagePolicy.compactionAllowed(NetworkCondition(metered = true, dataSaver = false)))
        assertFalse(NetworkUsagePolicy.compactionAllowed(NetworkCondition(metered = false, dataSaver = true)))
    }
}
