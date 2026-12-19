package works.merc.keryx.app.domain

import works.merc.keryx.app.core.CloudDataIncompatibleException
import works.merc.keryx.app.core.KS_DELTA_GRACE_MS
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_FORMAT
import works.merc.keryx.app.core.SYNC_POINTER_FORMAT_EARLIER
import works.merc.keryx.app.core.SchemaVersionException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Chained vectors (transport format 4): [TransportChain], how [CoverageState] combines and completes a base's coverage,
 * the rules [BaseCoverage] draws from it, and the pointer's format.
 */
class TransportChainTest {
    private val gen = "0f1e2d3c-4b5a-4968-8778-695a4b3c2d1e"
    private val a = "a1b2c3d4-e5f6-4789-8abc-def012345678"
    private val b = "b1b2c3d4-e5f6-4789-8abc-def012345678"
    private val grace = KS_DELTA_GRACE_MS

    private fun delta(device: String, seq: Long, hash: String = "0123456789ab", createdAt: Long = 1_000) =
        TransportFileName(gen, TransportFileKind.DELTA, device, seq, createdAt, hash)

    /** The chain after folding [names], in order, onto [device]'s origin. */
    private fun chainOf(device: String, vararg names: TransportFileName): String =
        names.fold(TransportChain.origin(device)) { chain, name -> TransportChain.next(chain, name.fileName) }

    /** A state that folded [names] (one device, contiguous from 1) onto its chain, every copy a `ks_seen` row. */
    private fun folded(vararg names: TransportFileName): CoverageState {
        var chain = TransportChain.origin(names.first().device)
        val seen = names.mapTo(mutableSetOf()) { name ->
            chain = TransportChain.next(chain, name.fileName)
            SeenCopy(name.device, name.number, name.fileName, chain)
        }
        val device = names.first().device
        return CoverageState(mapOf(device to VectorHead(device, names.size.toLong(), chain)), emptyMap(), seen, emptySet())
    }

    private fun CoverageState.withDeltas(vararg names: TransportFileName): CoverageState =
        copy(covered = covered + names.associate { it.fileName to CoveredName(it.createdAt, fork = false) })

    private fun CoverageState.forks(): Set<String> = covered.filterValues { it.fork }.keys

    @Test
    fun aChainNamesTheExactCopiesAndAnUnknownOneNeverMatches() {
        val original = delta(a, 1)
        val clone = delta(a, 1, "ba9876543210")
        assertEquals(chainOf(a, original), chainOf(a, original))
        assertNotEquals(chainOf(a, original), chainOf(a, clone), "two copies of one (device, seq) give two chains")
        assertNotEquals(chainOf(a, original), chainOf(b, delta(b, 1)))
        assertTrue(TransportChain.isChain(chainOf(a, original)))
        assertFalse(TransportChain.isChain(TransportChain.UNKNOWN))
        assertFalse(TransportChain.same(TransportChain.UNKNOWN, TransportChain.UNKNOWN), "unknown never matches, itself included")
        val prefix = TransportMeta(gen, TransportFileKind.BASE, a, 1, 5_000).namePrefix
        assertNotEquals(
            TransportChain.ownEntry(TransportChain.origin(a), prefix, "n1"),
            TransportChain.ownEntry(TransportChain.origin(a), prefix, "n2"),
            "a full send's own entry is unique to its file",
        )
    }

    @Test
    fun aStateKnowsItsHeadItsCheckpointsAndEveryValueItsChainPassedThrough() {
        val d1 = delta(a, 1)
        val d2 = delta(a, 2)
        val state = folded(d1, d2).copy(checkpoints = setOf(VectorHead(b, 3, chainOf(b, delta(b, 1), delta(b, 2), delta(b, 3)))))
        assertTrue(state.knows(VectorHead(a, 2, chainOf(a, d1, d2))), "its head")
        assertTrue(state.knows(VectorHead(a, 1, chainOf(a, d1))), "a ks_seen value")
        assertTrue(state.knows(VectorHead(b, 3, chainOf(b, delta(b, 1), delta(b, 2), delta(b, 3)))), "a checkpoint")
        assertFalse(state.knows(VectorHead(a, 1, chainOf(a, delta(a, 1, "ba9876543210")))), "another copy at seq 1")
        assertFalse(state.knows(VectorHead(a, 2, TransportChain.UNKNOWN)))
    }

    /** Test 2a's rule: two folds of one lineage combine without a fork, whichever is longer. */
    @Test
    fun twoBasesOfOneLineageCombineWithoutAFork() {
        val names = (1L..4L).map { delta(a, it) }
        val shorter = folded(*names.take(3).toTypedArray())
        val longer = folded(*names.toTypedArray())
        for ((main, src) in listOf(shorter to longer, longer to shorter, longer to longer)) {
            val combined = main.combine(src)
            assertEquals(VectorHead(a, 4, chainOf(a, *names.toTypedArray())), combined.heads[a])
            assertEquals(emptySet(), combined.forks(), "no fork")
        }
    }

    /**
     * Two lineages that forked at seq 2 (a clone's duplicate): the higher seq heads, the other head is kept as a
     * checkpoint, and the losing side's copies the winner does not know become forks — its shared prefix does not.
     */
    @Test
    fun forkedLineagesKeepTheLongerHeadAndNameTheOthersCopiesAsForks() {
        val d1 = delta(a, 1)
        val original = delta(a, 2)
        val clone = delta(a, 2, "ba9876543210")
        val longer = folded(d1, original, delta(a, 3))
        val other = folded(d1, clone)
        for ((main, src) in listOf(longer to other, other to longer)) {
            val combined = main.combine(src)
            assertEquals(longer.heads[a], combined.heads[a], "the higher seq")
            assertTrue(other.heads.getValue(a) in combined.checkpoints, "the losing head")
            assertEquals(setOf(clone.fileName), combined.forks(), "only the copy off the winning chain")
            assertTrue(combined.knows(VectorHead(a, 1, chainOf(a, d1))), "the shared prefix stays seen")
            assertTrue(combined.knows(other.heads.getValue(a)), "the losing head is known afterwards")
        }

        // An equal seq: the greater chain wins, whichever side it is on.
        val one = folded(d1, original)
        val two = folded(d1, clone)
        assertEquals(one.combine(two).heads[a], two.combine(one).heads[a])
        assertEquals(1, one.combine(two).forks().size)
    }

    /** Test 3: a fork stays named however the next fold's listing looks, the fork's name unlisted included. */
    @Test
    fun aForkIsNeverDroppedByAFold() {
        val d1 = delta(a, 1)
        val clone = delta(a, 2, "ba9876543210")
        val forked = folded(d1, delta(a, 2), delta(a, 3)).combine(folded(d1, clone))
        assertEquals(setOf(clone.fileName), forked.forks())
        val createdAt = 10 * grace
        for (listing in listOf(emptyMap(), mapOf(clone.fileName to 0L), mapOf(d1.fileName to 0L))) {
            val done = forked.finalize(createdAt, listing, listedHeads = emptySet())
            assertEquals(setOf(clone.fileName), done.forks(), "listing $listing")
            assertEquals(forked.heads, done.heads)
            // Folded again into a later base, still a fork.
            val again = CoverageState.EMPTY.combine(done).finalize(createdAt + 1, listing, listedHeads = emptySet())
            assertEquals(setOf(clone.fileName), again.forks(), "folded again, listing $listing")
        }
    }

    @Test
    fun finalizingExtendsOverOldCopiesRecordsThemAsSeenAndDropsOnlyASoleCopy() {
        val createdAt = 10 * grace
        val old = (1L..3L).map { delta(a, it) }
        val young = delta(a, 4, createdAt = createdAt)
        val state = CoverageState.EMPTY.withDeltas(*old.toTypedArray(), young)
        val listing = (old + young).associate { it.fileName to 0L }
        val done = state.finalize(createdAt, listing, listedHeads = null)
        assertEquals(VectorHead(a, 3, chainOf(a, *old.toTypedArray())), done.heads[a])
        assertEquals(setOf(young.fileName), done.covered.keys, "the young copy stays named")
        assertEquals(old.map { it.fileName }.toSet(), done.seen.map { it.name }.toSet(), "the copies on the chain")

        // ks_seen keeps only what the listing showed.
        val unlisted = state.finalize(createdAt, mapOf(young.fileName to 0L), listedHeads = null)
        assertEquals(VectorHead(a, 3, chainOf(a, *old.toTypedArray())), unlisted.heads[a], "unlisted: by the creation time alone")
        assertEquals(emptySet(), unlisted.seen)

        // A copy the server saw late does not extend the head.
        val late = state.finalize(createdAt, listing + (old[1].fileName to createdAt), listedHeads = null)
        assertEquals(1L, late.heads[a]?.seq)
    }

    /** Two copies of one seq: the smaller name goes on the chain, and both stay named — the other as a fork. */
    @Test
    fun aDuplicatedSeqKeepsBothCopiesNamed() {
        val createdAt = 10 * grace
        val first = delta(a, 1)
        val duplicate = delta(a, 1, "ba9876543210")
        val listing = mapOf(first.fileName to 0L, duplicate.fileName to 0L)
        val done = CoverageState.EMPTY.withDeltas(first, duplicate).finalize(createdAt, listing, listedHeads = null)
        val chosen = listOf(first, duplicate).minBy { it.fileName }
        val other = listOf(first, duplicate).single { it != chosen }
        assertEquals(VectorHead(a, 1, chainOf(a, chosen)), done.heads[a])
        assertEquals(setOf(first.fileName, duplicate.fileName), done.covered.keys)
        assertEquals(setOf(other.fileName), done.forks())
    }

    /** A copy at a seq the head already passes that is not on the chain is a fork, not dropped. */
    @Test
    fun aCopyBelowTheHeadOffTheChainIsAFork() {
        val createdAt = 10 * grace
        val chainCopies = (1L..3L).map { delta(a, it) }
        val stray = delta(a, 2, "ba9876543210")
        val state = folded(*chainCopies.toTypedArray()).withDeltas(stray)
        val done = state.finalize(createdAt, mapOf(stray.fileName to 0L), listedHeads = null)
        assertEquals(setOf(stray.fileName), done.forks())
        assertEquals(state.heads, done.heads)
    }

    @Test
    fun checkpointsAreKeptOnlyForListedBases() {
        val listedHead = VectorHead(b, 2, chainOf(b, delta(b, 1), delta(b, 2)))
        val goneHead = VectorHead(b, 1, chainOf(b, delta(b, 1)))
        val state = CoverageState.EMPTY.copy(checkpoints = setOf(listedHead, goneHead))
        assertEquals(setOf(listedHead), state.finalize(10 * grace, emptyMap(), setOf(listedHead)).checkpoints)
        assertEquals(setOf(listedHead, goneHead), state.finalize(10 * grace, emptyMap(), null).checkpoints)
    }

    @Test
    fun anUnknownHeadNeverExtendsNorMatches() {
        val unknown = CoverageState(mapOf(a to VectorHead(a, 2, TransportChain.UNKNOWN)), emptyMap(), emptySet(), emptySet())
        val done = unknown.withDeltas(delta(a, 3)).finalize(10 * grace, emptyMap(), null)
        assertEquals(VectorHead(a, 2, TransportChain.UNKNOWN), done.heads[a])
        assertFalse(unknown.knows(VectorHead(a, 2, TransportChain.UNKNOWN)))
    }

    /** Beside a fork, the listed copy on the chain at its seq is named too: a named seq is implied for no copy. */
    @Test
    fun theChainsCopyBesideAForkIsNamedWhileListed() {
        val d1 = delta(a, 1)
        val original = delta(a, 2)
        val clone = delta(a, 2, "ba9876543210")
        val forked = folded(d1, original, delta(a, 3)).combine(folded(d1, clone))
        val listed = forked.finalize(10 * grace, mapOf(original.fileName to 0L, clone.fileName to 0L), listedHeads = null)
        assertEquals(setOf(original.fileName, clone.fileName), listed.covered.keys)
        assertEquals(setOf(clone.fileName), listed.forks())
        val gone = forked.finalize(10 * grace, mapOf(clone.fileName to 0L), listedHeads = null)
        assertEquals(setOf(clone.fileName), gone.covered.keys, "a copy no longer listed is not named")
    }

    // ---- BaseCoverage ----

    private fun base(state: CoverageState, n: Long, createdAt: Long, device: String = a) = BaseCoverage(
        name = TransportFileName(gen, TransportFileKind.BASE, device, n, createdAt, "0123456789ab").fileName,
        vector = state.heads.mapValues { it.value.seq },
        chains = state.heads.mapValues { it.value.chain },
        covered = state.covered.mapValues { it.value.createdAt },
        forks = state.forks(),
        seen = state.seen,
        checkpoints = state.checkpoints,
        createdAt = createdAt,
    )

    /** Test 4: a listed copy the base did not fold — not one of its `ks_seen` names — is never implied nor collectable. */
    @Test
    fun aListedCopyNotSeenIsNeitherImpliedNorCollectable() {
        val createdAt = 10 * grace
        val chainCopies = (1L..3L).map { delta(a, it) }
        val coverage = base(folded(*chainCopies.toTypedArray()), 1, createdAt)
        val seenCopy = chainCopies[1]
        val stray = delta(a, 2, "ba9876543210")
        assertTrue(coverage.impliesByVector(seenCopy, ServerSeen.Listed(0)))
        assertTrue(coverage.coveredBefore(seenCopy, ServerSeen.Listed(0), cutoff = Long.MAX_VALUE))
        assertFalse(coverage.covers(stray, ServerSeen.Listed(0)), "a copy it did not fold")
        assertFalse(coverage.coveredBefore(stray, ServerSeen.Listed(0), cutoff = Long.MAX_VALUE))
        assertTrue(coverage.covers(stray, ServerSeen.Unlisted), "unlisted, the device-time rule alone")
    }

    /** A fork beside the chain's copy at one seq: neither copy is implied, so neither is ever collected. */
    @Test
    fun neitherCopyOfAForkedSeqIsCollectable() {
        val createdAt = 10 * grace
        val d1 = delta(a, 1)
        val original = delta(a, 2)
        val clone = delta(a, 2, "ba9876543210")
        val state = folded(d1, original, delta(a, 3)).withDeltas(original).combine(folded(d1, clone))
        val coverage = base(state, 1, createdAt)
        for (copy in listOf(original, clone)) {
            assertTrue(coverage.covers(copy, ServerSeen.Listed(0)), "named: ${copy.hash}")
            assertFalse(coverage.coveredBefore(copy, ServerSeen.Listed(0), cutoff = Long.MAX_VALUE), "never collectable: ${copy.hash}")
        }
    }

    @Test
    fun aBaseDominatesOnlyOneWhoseHeadsItKnowsAndWhoseForksAndListedCopiesItHolds() {
        val d1 = delta(a, 1)
        val original = delta(a, 2)
        val clone = delta(a, 2, "ba9876543210")
        val old = base(folded(d1, original), 1, 3 * grace)
        val newer = base(folded(d1, original, delta(a, 3)), 2, 4 * grace)
        assertTrue(newer.dominates(old) { ServerSeen.Listed(0) }, "one lineage")
        val elsewhere = base(folded(d1, clone, delta(a, 3)), 3, 4 * grace)
        assertFalse(elsewhere.dominates(old) { ServerSeen.Unlisted }, "it never folded old's head")

        val withFork = base(folded(d1, original, delta(a, 3)).combine(folded(d1, clone)), 4, 5 * grace)
        assertTrue(withFork.dominates(old) { ServerSeen.Listed(0) })
        val withoutFork = base(folded(d1, original, delta(a, 3), delta(a, 4)), 5, 6 * grace)
        assertFalse(withoutFork.dominates(withFork) { ServerSeen.Unlisted }, "the fork withFork names is not held")

        // A listed ks_seen copy of the other's that this base neither saw nor names as a fork.
        val seenOnly = base(folded(d1, original), 6, 3 * grace)
        val forgetful = base(
            folded(d1, original).copy(seen = emptySet()).let { it.copy(checkpoints = it.heads.values.toSet()) },
            7,
            4 * grace,
        )
        assertTrue(forgetful.dominates(seenOnly) { ServerSeen.Unlisted }, "its copies unlisted")
        assertFalse(forgetful.dominates(seenOnly) { if (it == original) ServerSeen.Listed(0) else ServerSeen.Unlisted }, "a listed copy it lacks")
    }

    /**
     * Test 6: over random sets of bases — forks, clones, unknown chains, checkpoints and listings drawn at random —
     * domination is irreflexive, asymmetric and acyclic, so two devices can never delete each other's bases.
     */
    @Test
    fun dominationIsAStrictOrderOverRandomBases() {
        val random = Random(20261219)
        val devices = listOf(a, b)
        val hashes = listOf("0123456789ab", "ba9876543210", "aaaaaaaaaaaa")
        repeat(200) { round ->
            val bases = (1..8).map { n ->
                var state = CoverageState.EMPTY
                repeat(random.nextInt(1, 4)) {
                    val device = devices.random(random)
                    val length = random.nextInt(1, 5)
                    val names = (1L..length).map { seq -> delta(device, seq, hashes[random.nextInt(if (seq == 2L) 3 else 1)]) }
                    var part = folded(*names.toTypedArray())
                    if (random.nextInt(4) == 0) part = part.copy(seen = part.seen.filter { random.nextBoolean() }.toSet())
                    if (random.nextInt(6) == 0) part = part.copy(heads = part.heads.mapValues { it.value.copy(chain = TransportChain.UNKNOWN) })
                    state = state.combine(part).let { s -> s.copy(checkpoints = s.checkpoints + part.heads.values.filter { it.chain.isNotEmpty() }) }
                }
                if (random.nextBoolean()) state = state.withDeltas(delta(devices.random(random), random.nextLong(1, 6), createdAt = random.nextLong(0, 10 * grace)))
                base(state, n.toLong(), createdAt = random.nextLong(2, 6) * grace, device = devices.random(random))
            }
            val listed = bases.flatMap { it.seen.map { s -> s.name } + it.covered.keys }.filter { random.nextBoolean() }.toSet()
            val lookup: (TransportFileName) -> ServerSeen = { if (it.fileName in listed) ServerSeen.Listed(random.nextLong(0, 4) * grace) else ServerSeen.Unlisted }
            // One fixed lookup per round, so every pair is judged against the same listing.
            val fixed = bases.flatMap { it.covered.keys + it.seen.map { s -> s.name } }.toSet()
                .mapNotNull(TransportFileName::parse).associateWith(lookup)
            val seen: (TransportFileName) -> ServerSeen = { fixed[it] ?: ServerSeen.Unlisted }
            val edges = bases.associateWith { x -> bases.filter { y -> x.dominates(y, seen) } }
            for (x in bases) {
                assertFalse(x in edges.getValue(x), "round $round: irreflexive")
                for (y in edges.getValue(x)) assertFalse(x in edges.getValue(y), "round $round: asymmetric")
            }
            // Acyclic: a topological order exists.
            val remaining = bases.toMutableSet()
            while (remaining.isNotEmpty()) {
                val source = remaining.firstOrNull { y -> remaining.none { x -> y in edges.getValue(x) } }
                assertTrue(source != null, "round $round: a cycle among ${remaining.map { it.name }}")
                remaining -= source
            }
        }
    }

    // ---- The pointer's format ----

    /**
     * Test 7, the earlier build's side: a pointer of format 4 is newer than format 3, which every earlier build reads
     * as "update the app" before it lists, sends, folds or deletes anything (`SyncPointer.parse` in the earlier build
     * rejects any format above its own exactly as this one rejects format 5).
     */
    @Test
    fun aPointerOfAFormatNewerThanTheReadersAsksForAnUpdate() {
        val newer = SyncPointer.parse("""{"format":${SYNC_POINTER_FORMAT + 1},"generation":"$gen"}""")
        assertIs<Result.Err>(newer)
        assertIs<SchemaVersionException>(newer.exception)
        assertTrue(""""format":4""" in SyncPointer.encode(gen), "this build writes format 4")
    }

    /** Test 8's parse: a format-3 pointer is an earlier build's generation to move from, not incompatible data. */
    @Test
    fun aFormatThreePointerIsReadAsAnEarlierBuildsGeneration() {
        val parsed = SyncPointer.parse("""{"format":3,"generation":"$gen","replaced":null}""")
        assertIs<Result.Ok<SyncPointer.Parsed>>(parsed)
        assertEquals(SYNC_POINTER_FORMAT_EARLIER, parsed.value.format)
        assertTrue(parsed.value.earlierFormat)
        assertEquals(SyncPointer.Replaced.Unknown, parsed.value.replaced)
        val current = SyncPointer.parse(SyncPointer.encode(gen))
        assertIs<Result.Ok<SyncPointer.Parsed>>(current)
        assertFalse(current.value.earlierFormat)

        // Settling an earlier build's pending creation writes format 3 again.
        val resent = SyncPointer.parse(SyncPointer.encode(gen, created = true, format = SYNC_POINTER_FORMAT_EARLIER))
        assertEquals(Result.Ok(SyncPointer.Parsed(gen, created = true, format = SYNC_POINTER_FORMAT_EARLIER)), resent)

        val older = SyncPointer.parse("""{"format":2,"generation":"$gen"}""")
        assertIs<Result.Err>(older)
        assertIs<CloudDataIncompatibleException>(older.exception)
    }

    /** Test 13's names: written with 32 hex digits, and a 12-digit name of format 3 still parses. */
    @Test
    fun namesCarryThirtyTwoHexDigitsAndTwelveStillParse() {
        val digest = "0123456789abcdef".repeat(4)
        val name = TransportMeta(gen, TransportFileKind.DELTA, a, 3, 5_000).fileName(digest)
        assertEquals(32, name.hash.length)
        assertTrue(digest.startsWith(name.hash))
        assertEquals(name, TransportFileName.parse(name.fileName))
        val earlier = delta(a, 3)
        assertEquals(12, earlier.hash.length)
        assertEquals(earlier, TransportFileName.parse(earlier.fileName))
        assertEquals(null, TransportFileName.parse(earlier.fileName.replace("0123456789ab", "0123456789abc")), "neither length")
    }
}
