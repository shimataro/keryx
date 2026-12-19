package works.merc.keryx.app.domain

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.KS_DELTA_GRACE_MS
import works.merc.keryx.app.core.MILLIS_PER_DAY
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_FORMAT
import works.merc.keryx.app.core.SYNC_POINTER_FORMAT_EARLIER
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_ATTEMPT
import works.merc.keryx.app.core.SYNC_STATE_KS_BASES
import works.merc.keryx.app.core.SYNC_STATE_KS_DEVICE_ID
import works.merc.keryx.app.core.SYNC_STATE_KS_GENERATION
import works.merc.keryx.app.core.SYNC_STATE_KS_LAST_SEQ
import works.merc.keryx.app.core.SYNC_STATE_KS_OWN_LISTED
import works.merc.keryx.app.core.SYNC_STATE_KS_POINTER_FORMAT
import works.merc.keryx.app.data.cloud.CloudFileEntry
import works.merc.keryx.app.data.cloud.CloudStorage
import works.merc.keryx.app.insertFeed
import works.merc.keryx.app.platform.TransportFiles
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Chained vectors (transport format 4) end to end: forked lineages a clone or a listing gap makes are folded without
 * losing either side and replaced in a strict order, and a cloud of transport format 3 is moved from without losing a
 * change (`docs/sync-architecture.md` "Bases and Garbage Collection" and "Moving from transport format 3").
 * Every interleaving is forced: listings are hidden per name, and interruptions run at a [SyncHookPoint].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChainedVectorSyncTest {
    private val devices = mutableListOf<SyncDevice>()
    private val tempFiles = mutableListOf<File>()
    private var now = 1_700_000_000_000L
    private val clock = Clock { now }
    private val ids = idSource(Random(41))

    /** The labels of the devices allowed to fold and collect now: only inside [foldWithBulk] and [collectOnceBasesAreOld]. */
    private val compacting = mutableSetOf<String>()

    @AfterTest
    fun tearDown() {
        devices.forEach { it.close() }
        tempFiles.forEach { it.delete() }
    }

    private fun TestScope.device(
        label: String,
        cloud: CloudStorage,
        compactionAllowed: () -> Boolean = { label in compacting },
        existingDbFile: File? = null,
    ): SyncDevice =
        SyncDevice(label, cloud, clock, backgroundScope, ids, compactionAllowed = compactionAllowed, existingDbFile = existingDbFile)
            .also(devices::add)

    private fun deltasOf(cloud: FakeCloudStorage, device: String? = null) =
        cloud.transportNames().filter { it.kind == TransportFileKind.DELTA && (device == null || it.device == device) }

    private fun basesOf(cloud: FakeCloudStorage) = cloud.transportNames().filter { it.kind == TransportFileKind.BASE }

    private fun SyncDevice.deviceId() = checkNotNull(state(SYNC_STATE_KS_DEVICE_ID))

    private suspend fun SyncDevice.syncOk() {
        val result = repo.sync()
        assertIs<Result.Ok<Unit>>(result, "$label: $result")
    }

    private suspend fun SyncDevice.churn(prefix: String, count: Int) {
        repeat(count) { i ->
            now += 1_000
            db.insertFeed("$prefix$i", now = now)
            syncOk()
        }
    }

    /** Syncs with folding and garbage collection allowed. */
    private suspend fun SyncDevice.compactingSync() {
        compacting += label
        try {
            syncOk()
        } finally {
            compacting -= label
        }
    }

    /** Sends a change big enough to fold, then syncs again allowed to fold; returns the one base folded. */
    private suspend fun SyncDevice.foldWithBulk(cloud: FakeCloudStorage, prefix: String, count: Int = 40): TransportFileName {
        val before = basesOf(cloud).toSet()
        now += 1_000
        repeat(count) { i -> db.insertFeed("$prefix$i", now = now) }
        syncOk()
        now += 1_000
        compactingSync()
        return basesOf(cloud).filterNot { it in before }.singleOrNull() ?: error("$label folded no base: ${basesOf(cloud)}")
    }

    private suspend fun SyncDevice.collectOnceBasesAreOld() {
        now += KS_DELTA_GRACE_MS
        compactingSync()
    }

    /** What [cloud]'s listing shows of a delta now: listed (long before any cutoff) or not. */
    private fun listedIn(cloud: FakeCloudStorage): (TransportFileName) -> ServerSeen =
        { if (it.fileName in cloud.names()) ServerSeen.Listed(0) else ServerSeen.Unlisted }

    private fun coverageOf(cloud: FakeCloudStorage, name: TransportFileName): BaseCoverage {
        val plain = SyncFiles.gunzip(checkNotNull(cloud.bytesOf(name.fileName)) { "no ${name.fileName}" })
        try {
            return TransportFiles.readCoverage(plain.absolutePath, name)
        } finally {
            plain.delete()
        }
    }

    /** A [CloudStorage] whose listing leaves out the names [hidden] accepts. */
    private class LaggingListing(private val inner: FakeCloudStorage, private val hidden: (String) -> Boolean) : CloudStorage by inner {
        override suspend fun list(prefix: String): Result<List<CloudFileEntry>> = when (val r = inner.list(prefix)) {
            is Result.Ok -> Result.Ok(r.value.filterNot { hidden(it.name) })
            is Result.Err -> r
        }
    }

    // ---- Forks and their replacement ----

    /**
     * Test 2: two folds that never saw each other's lineage — one folded the shared identity's original deltas, the
     * other only a clone's duplicate of delta 2 — build two bases neither of which replaces the other. A fold that
     * lists both keeps both sides' changes, names the losing side's copy as a fork, and replaces both.
     */
    @Test
    fun twoForkedBasesAreBothKeptUntilAFoldOfBothReplacesThem() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        a.syncOk()
        val shared = a.deviceId()
        val copyFile = File.createTempFile("keryx-clone-", ".db").also(tempFiles::add)
        Files.copy(a.file.toPath(), copyFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        a.churn("x", 3) // deltas 2..4 of the shared identity
        val originals = deltasOf(cloud, shared).filter { it.number >= 2L }.toSet()

        val unseen = cloud.names()
        val copy = device("copy", LaggingListing(cloud) { it in unseen }, compactionAllowed = { false }, existingDbFile = copyFile)
        now += 1_000
        copy.db.insertFeed("fc", now = now)
        copy.syncOk()
        val x = deltasOf(cloud, shared).single { it.number == 2L && it !in originals }

        // Past the grace period, one fold sees only the originals and another only X.
        now += KS_DELTA_GRACE_MS + MILLIS_PER_DAY
        var hiddenFromF: (String) -> Boolean = { it == x.fileName }
        val f = device("f", LaggingListing(cloud) { hiddenFromF(it) })
        f.syncOk()
        val bF = f.foldWithBulk(cloud, "f")
        var hiddenFromG: (String) -> Boolean = { name -> name in originals.map { it.fileName } || name == bF.fileName }
        val g = device("g", LaggingListing(cloud) { hiddenFromG(it) })
        g.syncOk()
        val bG = g.foldWithBulk(cloud, "g")
        val cF = coverageOf(cloud, bF)
        val cG = coverageOf(cloud, bG)
        assertNotEquals(cF.chains[shared], cG.chains[shared], "two lineages of the shared identity: $cF / $cG")
        val listedNow = listedIn(cloud)
        assertFalse(cF.dominates(cG, listedNow), "F does not replace G")
        assertFalse(cG.dominates(cF, listedNow), "G does not replace F")

        // Every base becomes old; a collection by f, still missing G's side, deletes neither.
        now += KS_DELTA_GRACE_MS + MILLIS_PER_DAY
        hiddenFromF = { name -> name == x.fileName || name == bG.fileName }
        f.compactingSync()
        assertTrue(bF in basesOf(cloud) && bG in basesOf(cloud), "both forked bases stay: ${basesOf(cloud)}")
        hiddenFromF = { false }
        hiddenFromG = { false }

        // A fold listing both: the losing side's copy is a fork, and the result replaces both once old.
        val both = a.foldWithBulk(cloud, "a")
        val cBoth = coverageOf(cloud, both)
        assertTrue(cBoth.dominates(cF, listedNow) && cBoth.dominates(cG, listedNow), "the fold of both replaces both: $cBoth")
        val forks = cBoth.forks
        assertEquals(1, forks.mapNotNull(TransportFileName::parse).count { it.device == shared && it.number == 2L }, "one copy of seq 2 is a fork: $cBoth")
        a.collectOnceBasesAreOld()
        assertEquals(listOf(both), basesOf(cloud), "F, G and the bases before them are replaced")

        val fresh = device("fresh", cloud)
        fresh.syncOk()
        assertTrue(fresh.db.hasFeed("fc"), "the clone's change")
        assertTrue((0 until 3).all { fresh.db.hasFeed("x$it") }, "the originals' changes")
        assertTrue(fresh.db.hasFeed("f0") && fresh.db.hasFeed("g0") && fresh.db.hasFeed("a0"))
    }

    /**
     * Test 2a: two devices fold at once from one lineage, neither listing the other's new base. The next fold folds
     * both without a fork and replaces both.
     */
    @Test
    fun concurrentFoldsOfOneLineageMakeNoFork() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        a.syncOk()
        a.churn("x", 3)
        now += KS_DELTA_GRACE_MS + MILLIS_PER_DAY
        var hidden: Set<String> = emptySet()
        val p = device("p", LaggingListing(cloud) { it in hidden })
        val q = device("q", LaggingListing(cloud) { it in hidden })
        p.syncOk()
        q.syncOk()
        // p's fold first; q's listing does not show it.
        val bP = p.foldWithBulk(cloud, "p")
        hidden = setOf(bP.fileName)
        val bQ = q.foldWithBulk(cloud, "q")
        hidden = emptySet()
        val cP = coverageOf(cloud, bP)
        val cQ = coverageOf(cloud, bQ)
        assertEquals(emptySet(), cP.forks)
        assertEquals(emptySet(), cQ.forks)

        now += KS_DELTA_GRACE_MS + MILLIS_PER_DAY
        val next = a.foldWithBulk(cloud, "a")
        val cNext = coverageOf(cloud, next)
        assertEquals(emptySet(), cNext.forks, "one lineage: no fork: $cNext")
        assertTrue(cNext.dominates(cP, listedIn(cloud)) && cNext.dominates(cQ, listedIn(cloud)), "the next fold replaces both: $cNext")
        a.collectOnceBasesAreOld()
        assertEquals(listOf(next), basesOf(cloud), "both replaced once the next fold is old")
        val fresh = device("fresh", cloud)
        fresh.syncOk()
        assertTrue(fresh.db.hasFeed("p0") && fresh.db.hasFeed("q0") && fresh.db.hasFeed("x2"))
    }

    /**
     * Test 5: a base a fold did not list leaves no checkpoint there, so that fold does not replace it; the next fold
     * that lists it folds it, records its head, and replaces it.
     */
    @Test
    fun aBaseLeftOutOfOneFoldIsReplacedByTheNextFoldListingIt() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        a.syncOk()
        a.churn("x", 2)
        now += KS_DELTA_GRACE_MS + MILLIS_PER_DAY
        var hidden: Set<String> = emptySet()
        val p = device("p", cloud)
        val q = device("q", LaggingListing(cloud) { it in hidden })
        p.syncOk()
        q.syncOk()
        val bP = p.foldWithBulk(cloud, "p")
        hidden = setOf(bP.fileName) + deltasOf(cloud, p.deviceId()).map { it.fileName }
        now += KS_DELTA_GRACE_MS + MILLIS_PER_DAY
        val bQ = q.foldWithBulk(cloud, "q")
        val cQ = coverageOf(cloud, bQ)
        val cP = coverageOf(cloud, bP)
        assertTrue(cP.heads.none { it in cQ.checkpoints }, "no checkpoint of P in Q: $cQ")
        assertFalse(cQ.dominates(cP, listedIn(cloud)), "Q does not replace P")
        hidden = emptySet()
        q.collectOnceBasesAreOld()
        assertTrue(bP in basesOf(cloud), "P stays: ${basesOf(cloud)}")

        val next = q.foldWithBulk(cloud, "n")
        val cNext = coverageOf(cloud, next)
        assertTrue(cNext.dominates(cP, listedIn(cloud)), "the fold listing P replaces it: $cNext")
        q.collectOnceBasesAreOld()
        assertEquals(listOf(next), basesOf(cloud))
        val fresh = device("fresh", cloud)
        fresh.syncOk()
        assertTrue(fresh.db.hasFeed("p0") && fresh.db.hasFeed("q0") && fresh.db.hasFeed("n0") && fresh.db.hasFeed("x1"))
    }

    /** Test 13: a generation of this build names its files with 32 hex digits, and a download is checked against them. */
    @Test
    fun filesAreNamedAndCheckedWithThirtyTwoHexDigits() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        a.syncOk()
        a.churn("x", 2)
        assertTrue(cloud.transportNames().all { it.hash.length == 32 }, "${cloud.transportNames()}")

        // A file whose content does not match its 32-digit name is never merged.
        val (planted, bytes) = SyncFiles.transportFile(
            TransportMeta(generationOf(cloud), TransportFileKind.DELTA, ids(), 1, now),
            feedRow("tampered"),
        )
        val digest = SyncFiles.sha256Hex(SyncFiles.gunzip(bytes).also(tempFiles::add))
        val right = planted.copy(hash = digest.take(32))
        val wrong = right.copy(hash = (if (digest[31] == '0') "1" else "0").let { digest.take(31) + it })
        cloud.put(wrong.fileName, bytes)
        val b = device("b", cloud)
        assertIs<Result.Err>(b.repo.sync(), "a hash mismatch is corrupt")
        assertFalse(b.db.hasFeed("tampered"))
        cloud.files.remove(wrong.fileName)
        cloud.put(right.fileName, bytes)
        b.syncOk()
        assertTrue(b.db.hasFeed("tampered"), "the 32-digit name that matches")
    }

    // ---- Moving from transport format 3 ----

    /**
     * Turns [cloud]'s current generation into one an earlier build wrote (transport format 3): every transport file
     * loses its chained columns and v4 tables, says format 3, and is renamed with a 12-digit hash; the pointer says
     * format 3. Each of [devices] is left as an earlier build left it: its records follow the renames, and it holds no
     * pointer format and no base cache. Returns the generation.
     */
    private fun downgradeToFormatThree(cloud: FakeCloudStorage, devices: List<SyncDevice>): String {
        val generation = generationOf(cloud)
        val renames = mutableMapOf<String, String>()
        for (name in cloud.transportNames().filter { it.generation == generation }) {
            val plain = SyncFiles.gunzip(checkNotNull(cloud.bytesOf(name.fileName))).also(tempFiles::add)
            TransportFixtures.exec(plain, *TransportFixtures.DOWN_TO_VERSION_THREE)
            val renamed = name.copy(hash = SyncFiles.sha256Hex(plain).take(12))
            cloud.files.remove(name.fileName)
            cloud.put(renamed.fileName, SyncFiles.gzip(plain))
            renames[name.fileName] = renamed.fileName
        }
        cloud.put(SYNC_POINTER_PATH, """{"format":3,"generation":"$generation"}""".encodeToByteArray())
        for (d in devices) {
            assertEquals(null, d.state(SYNC_STATE_KS_ATTEMPT), "${d.label}: nothing pending before the downgrade")
            for ((old, new) in renames) {
                d.driver.execute(null, "UPDATE sync_applied SET name = '$new' WHERE name = '$old'", 0)
                d.state(SYNC_STATE_KS_OWN_LISTED)?.let { listed ->
                    d.db.sync_stateQueries.upsert(SYNC_STATE_KS_OWN_LISTED, listed.replace(old, new))
                }
            }
            d.db.sync_stateQueries.delete(SYNC_STATE_KS_POINTER_FORMAT)
            d.db.sync_stateQueries.delete(SYNC_STATE_KS_BASES)
        }
        return generation
    }

    private fun pointerFormat(cloud: FakeCloudStorage): Long =
        (SyncPointer.parse(cloud.bytesOf(SYNC_POINTER_PATH)!!.decodeToString()) as Result.Ok).value.format

    /** The transport files of [generation] in [cloud], by name. */
    private fun filesOf(cloud: FakeCloudStorage, generation: String): Set<String> =
        cloud.transportNames().filter { it.generation == generation }.mapTo(mutableSetOf()) { it.fileName }

    /**
     * A delta an earlier build sends into [generation] as [device] (its next number [seq]): format 3, a 12-digit hash.
     */
    private fun plantEarlierDelta(cloud: FakeCloudStorage, generation: String, device: String, seq: Long, vararg feeds: String) {
        val (name, bytes) = SyncFiles.transportFile(
            TransportMeta(generation, TransportFileKind.DELTA, device, seq, now),
            *feeds.map(::feedRow).toTypedArray(),
            *TransportFixtures.DOWN_TO_VERSION_THREE,
        )
        cloud.put(name.fileName, bytes)
    }

    /**
     * Test 8 (and 10): a device of this build that reads a format-3 pointer receives the generation — its format-3
     * deltas and base validate and merge — and replaces it by a new generation of format 4, without sending into or
     * deleting from the earlier one. The other devices of this build follow and receive what they missed.
     */
    @Test
    fun aFormatThreeGenerationIsReceivedAndReplacedWithoutWritingIntoIt() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        val b = device("b", cloud)
        a.syncOk()
        b.syncOk()
        b.churn("b", 2)
        a.syncOk()
        val old = downgradeToFormatThree(cloud, listOf(a, b))
        val before = filesOf(cloud, old)
        // An earlier build's delta a has not received yet.
        plantEarlierDelta(cloud, old, ids(), 1, "old1")
        val withEarlier = filesOf(cloud, old)

        now += 1_000
        a.db.insertFeed("a-late", now = now)
        a.syncOk()
        assertEquals(SYNC_POINTER_FORMAT, pointerFormat(cloud), "a moved to format 4")
        val current = generationOf(cloud)
        assertNotEquals(old, current)
        assertEquals(current, a.state(SYNC_STATE_KS_GENERATION))
        assertEquals(withEarlier, filesOf(cloud, old), "nothing sent into or deleted from the format-3 generation")
        assertTrue(before.all { it in withEarlier })
        assertTrue(a.db.hasFeed("old1"), "the format-3 delta was received")

        now += 1_000
        b.db.insertFeed("b-late", now = now)
        b.syncOk()
        assertEquals(current, b.state(SYNC_STATE_KS_GENERATION), "b joined the new generation")
        assertEquals(withEarlier, filesOf(cloud, old))
        a.syncOk()
        for (d in listOf(a, b)) {
            assertTrue(listOf("a-late", "b-late", "old1", "b0", "b1").all { d.db.hasFeed(it) }, d.label)
        }
        assertTrue(cloud.transportNames().filter { it.generation == current }.all { it.hash.length == 32 })
    }

    /**
     * Test 9: the move with two devices of this build and one earlier build, each holding unsent changes, interrupted
     * at each step of the move (after the receive, around the new base's upload, before the pointer write). The earlier
     * build sends once more into the old generation after the move (it had not read the new pointer yet), then is
     * updated. Every change reaches every device.
     */
    @Test
    fun theMoveConvergesWhereverItIsInterrupted() = slowTest {
        val points = listOf(
            SyncHookPoint.AFTER_RECEIVE,
            SyncHookPoint.BEFORE_SEND_UPLOAD,
            SyncHookPoint.AFTER_SEND_UPLOAD,
            SyncHookPoint.AFTER_SEND_COMMIT,
            SyncHookPoint.BEFORE_POINTER_REPLACE,
        )
        for (point in points) {
            devices.forEach { it.close() }
            devices.clear()
            val cloud = FakeCloudStorage()
            cloud.serverClock = { now }
            val a = device("a-$point", cloud)
            val b = device("b-$point", cloud)
            val earlier = device("earlier-$point", cloud)
            a.syncOk()
            b.syncOk()
            earlier.syncOk()
            val old = downgradeToFormatThree(cloud, listOf(a, b, earlier))
            now += 1_000
            a.db.insertFeed("a1", now = now)
            b.db.insertFeed("b1", now = now)
            earlier.db.insertFeed("e1", now = now)

            var crashed = false
            a.repo.testHook = { p, _ ->
                if (p == point && !crashed) {
                    crashed = true
                    throw SimulatedCrash()
                }
            }
            assertFailsWith<SimulatedCrash> { a.repo.sync() }
            a.repo.testHook = null
            // The earlier build, not yet aware of any move, sends its change into the old generation.
            val earlierSeq = (earlier.state(SYNC_STATE_KS_LAST_SEQ)?.toLong() ?: 0L) + 1
            plantEarlierDelta(cloud, old, earlier.deviceId(), earlierSeq, "e-old")
            now += 1_000
            a.syncOk()
            assertEquals(SYNC_POINTER_FORMAT, pointerFormat(cloud), "$point: moved")
            now += 1_000
            b.syncOk()
            // The earlier build is updated: it reads the format-4 pointer and leaves the old generation after receiving.
            now += 1_000
            earlier.syncOk()
            repeat(2) {
                now += 1_000
                for (d in listOf(a, b, earlier)) d.syncOk()
            }
            for (d in listOf(a, b, earlier)) {
                assertTrue(listOf("a1", "b1", "e1", "e-old").all { d.db.hasFeed(it) }, "$point: ${d.label}")
            }
        }
    }

    /**
     * Test 9, both at once: two devices of this build move at the same time. The one whose revision-checked pointer
     * write loses joins the winner's generation, and both changes reach both devices.
     */
    @Test
    fun twoDevicesMovingAtOnceConverge() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        val b = device("b", cloud)
        a.syncOk()
        b.syncOk()
        val old = downgradeToFormatThree(cloud, listOf(a, b))
        now += 1_000
        a.db.insertFeed("a1", now = now)
        b.db.insertFeed("b1", now = now)
        var nested = false
        b.repo.testHook = { p, _ ->
            if (p == SyncHookPoint.BEFORE_POINTER_REPLACE && !nested) {
                nested = true
                a.syncOk() // a moves completely while b is about to write its pointer
            }
        }
        b.syncOk()
        b.repo.testHook = null
        val current = generationOf(cloud)
        assertNotEquals(old, current)
        assertEquals(current, a.state(SYNC_STATE_KS_GENERATION))
        assertEquals(current, b.state(SYNC_STATE_KS_GENERATION), "b joined a's generation")
        now += 1_000
        a.syncOk()
        for (d in listOf(a, b)) assertTrue(d.db.hasFeed("a1") && d.db.hasFeed("b1"), d.label)
    }

    /**
     * After the move, an earlier build's manual reset writes a format-3 pointer again: the devices of this build move
     * once more, and nothing is lost.
     */
    @Test
    fun anEarlierBuildsResetIsMovedFromAgain() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        a.syncOk()
        downgradeToFormatThree(cloud, listOf(a))
        a.syncOk()
        assertEquals(SYNC_POINTER_FORMAT, pointerFormat(cloud))
        now += 1_000
        a.db.insertFeed("a1", now = now)
        a.syncOk()

        // The earlier build resets: a new generation of its own, a base of what it holds, a format-3 pointer.
        val reset = ids()
        val (base, bytes) = SyncFiles.transportFile(
            TransportMeta(reset, TransportFileKind.BASE, ids(), 1, now),
            feedRow("from-reset"),
            *TransportFixtures.DOWN_TO_VERSION_THREE,
        )
        cloud.put(base.fileName, bytes)
        cloud.put(SYNC_POINTER_PATH, """{"format":3,"generation":"$reset","replaced":"${generationOf(cloud)}"}""".encodeToByteArray())
        assertEquals(SYNC_POINTER_FORMAT_EARLIER, pointerFormat(cloud))
        now += 1_000
        a.db.insertFeed("a2", now = now)
        a.syncOk()
        assertEquals(SYNC_POINTER_FORMAT, pointerFormat(cloud), "moved again")
        assertNotEquals(reset, generationOf(cloud))
        assertTrue(listOf("a1", "a2", "from-reset").all { a.db.hasFeed(it) })
        val fresh = device("fresh", cloud)
        fresh.syncOk()
        assertTrue(listOf("a1", "a2", "from-reset").all { fresh.db.hasFeed(it) })
    }
}
