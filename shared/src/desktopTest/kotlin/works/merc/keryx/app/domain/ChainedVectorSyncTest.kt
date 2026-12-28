package works.merc.keryx.app.domain

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import works.merc.keryx.app.core.CLOUD_DB_GZ_PATH
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KS_DELTA_GRACE_MS
import works.merc.keryx.app.core.KS_STALE_GENERATION_GRACE_MS
import works.merc.keryx.app.core.MILLIS_PER_DAY
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_FORMAT
import works.merc.keryx.app.core.SYNC_POINTER_FORMAT_EARLIER
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_ATTEMPT
import works.merc.keryx.app.core.SYNC_STATE_KS_BASES
import works.merc.keryx.app.core.SYNC_STATE_KS_DEPARTURE_COPIES
import works.merc.keryx.app.core.SYNC_STATE_KS_DEVICE_ID
import works.merc.keryx.app.core.SYNC_STATE_KS_GENERATION
import works.merc.keryx.app.core.SYNC_STATE_KS_LAST_SEQ
import works.merc.keryx.app.core.SYNC_STATE_KS_OWN_LISTED
import works.merc.keryx.app.core.SYNC_STATE_KS_POINTER
import works.merc.keryx.app.core.SYNC_STATE_KS_POINTER_REV_EARLIER
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_AFTER_RECEIVE
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_LOST
import works.merc.keryx.app.core.SYNC_STATE_KS_TRAILING_RECEIVE
import works.merc.keryx.app.core.SyncFileNames
import works.merc.keryx.app.data.cloud.CloudFileEntry
import works.merc.keryx.app.data.cloud.CloudFileMeta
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
import kotlin.test.assertNull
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
     * record of this build's — its pointer revision under the earlier builds' key — and no base cache. Returns the
 * generation.
     */
    private fun downgradeToFormatThree(cloud: FakeCloudStorage, devices: List<SyncDevice>): String {
        val generation = downgradeFiles(cloud, devices, TransportFixtures.DOWN_TO_VERSION_THREE, hashDigits = 12)
        cloud.put(SYNC_POINTER_PATH, """{"format":3,"generation":"$generation"}""".encodeToByteArray())
        for (d in devices) {
            // An earlier build holds the pointer's revision under its own key, and no record of this build's.
            d.pointerRev()?.let { d.db.sync_stateQueries.upsert(SYNC_STATE_KS_POINTER_REV_EARLIER, it) }
            d.db.sync_stateQueries.delete(SYNC_STATE_KS_POINTER)
            d.db.sync_stateQueries.delete(SYNC_STATE_KS_BASES)
        }
        return generation
    }

    /**
     * Rewrites every transport file of the current generation by [downgrade], named by its new contents' hash of
     * [hashDigits] digits, in [cloud] and in the [devices]' records of it. Returns the generation.
     */
    private fun downgradeFiles(cloud: FakeCloudStorage, devices: List<SyncDevice>, downgrade: Array<String>, hashDigits: Int): String {
        val generation = generationOf(cloud)
        val renames = mutableMapOf<String, String>()
        for (name in cloud.transportNames().filter { it.generation == generation }) {
            val plain = SyncFiles.gunzip(checkNotNull(cloud.bytesOf(name.fileName))).also(tempFiles::add)
            TransportFixtures.exec(plain, *downgrade)
            val renamed = name.copy(hash = SyncFiles.sha256Hex(plain).take(hashDigits))
            cloud.files.remove(name.fileName)
            cloud.put(renamed.fileName, SyncFiles.gzip(plain))
            renames[name.fileName] = renamed.fileName
        }
        for (d in devices) {
            assertEquals(null, d.state(SYNC_STATE_KS_ATTEMPT), "${d.label}: nothing pending before the downgrade")
            for ((old, new) in renames) {
                d.driver.execute(null, "UPDATE sync_applied SET name = '$new' WHERE name = '$old'", 0)
                d.state(SYNC_STATE_KS_OWN_LISTED)?.let { listed ->
                    d.db.sync_stateQueries.upsert(SYNC_STATE_KS_OWN_LISTED, listed.replace(old, new))
                }
            }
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
     * Version 5 of the transport files leaves the chained vectors as they are, so a generation holding version-4 files is
     * gone on with: they are received, unsent changes still go out, and a new device starts from the version-4 base.
     */
    @Test
    fun aGenerationOfVersionFourFilesIsGoneOnWith() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        val b = device("b", cloud)
        a.syncOk()
        b.syncOk()
        // What b sent and a has not received is of version 4 too.
        b.churn("b", 2)
        val generation = downgradeFiles(cloud, listOf(a, b), TransportFixtures.DOWN_TO_VERSION_FOUR, hashDigits = 32)

        now += 1_000
        a.db.insertFeed("a-late", now = now)
        a.syncOk()
        b.syncOk()
        val c = device("c", cloud)
        c.syncOk()

        for (d in listOf(a, b, c)) {
            assertTrue(listOf("a-late", "b0", "b1").all { d.db.hasFeed(it) }, d.label)
            assertEquals(generation, d.state(SYNC_STATE_KS_GENERATION), "${d.label}: the generation is not replaced")
        }
        val folded = a.foldWithBulk(cloud, "bulk")
        assertFalse(coverageOf(cloud, folded).earlierFormat)
        assertEquals(generation, generationOf(cloud))
    }

    /** Another device moves first while this one's full send for the same move is failing. */
    @Test
    fun aFailedMoveDoesNotCountAsReceivedOnceAnotherDeviceHasMoved() = slowTest {
        for (otherMoves in listOf(true, false)) {
            val cloud = FakeCloudStorage()
            val a = device("a", cloud)
            val b = device("b", cloud)
            a.db.insertFeed("fa", now = now)
            a.syncOk()
            b.syncOk()
            a.syncOk()
            downgradeToFormatThree(cloud, listOf(a, b))
            b.db.insertFeed("fromB", now = now)
            var moved = false
            a.cloudOverride = {
                object : CloudStorage by cloud {
                    override suspend fun create(path: String, sourcePath: String, reserved: String?): Result<CloudFileMeta> {
                        if (otherMoves && !moved) b.syncOk()
                        moved = true
                        return Result.Err(CloudStorageException("offline"))
                    }
                }
            }
            val receives = a.repo.completedReceives.value.count
            assertIs<CloudStorageException>(assertIs<Result.Err>(a.repo.sync()).exception)
            assertTrue(moved)
            assertEquals(receives + if (otherMoves) 0 else 1, a.repo.completedReceives.value.count, "other moves: $otherMoves")
            a.cloudOverride = null
            a.syncOk()
            assertEquals(otherMoves, a.db.hasFeed("fromB"))
        }
    }

    /** The move ends the sync before the legacy watch of every other sync, but counts as having received everything. */
    @Test
    fun aMoveCountsAsReceivedOnlyOnceAnOlderBuildsWriteIsTakenIn() = slowTest {
        for (downloadFails in listOf(true, false)) {
            val cloud = FakeCloudStorage()
            val a = device("a", cloud)
            a.db.insertFeed("fa", now = now)
            a.syncOk()
            downgradeToFormatThree(cloud, listOf(a))
            cloud.put(CLOUD_DB_GZ_PATH, PreDeltaFiles.database(PreDeltaFiles.feed("older")))
            a.cloudOverride = {
                object : CloudStorage by cloud {
                    override suspend fun download(path: String, destPath: String): Result<CloudFileMeta> =
                        if (downloadFails && path == CLOUD_DB_GZ_PATH) Result.Err(CloudStorageException("offline")) else cloud.download(path, destPath)
                }
            }
            val receives = a.repo.completedReceives.value.count

            a.syncOk()

            assertEquals(SYNC_POINTER_FORMAT, pointerFormat(cloud), "the move does not wait for it")
            assertEquals(!downloadFails, a.db.hasFeed("older"))
            assertEquals(receives + if (downloadFails) 0 else 1, a.repo.completedReceives.value.count)
            a.cloudOverride = null
            a.syncOk()
            assertTrue(a.db.hasFeed("older"))
        }
    }

    /** The replacement fails and the moving device never syncs again: another one must still find the older build's write. */
    @Test
    fun aFailedMoveLeavesAnOlderBuildsWriteInPlace() = slowTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = now)
        a.syncOk()
        downgradeToFormatThree(cloud, listOf(a))
        cloud.put(CLOUD_DB_GZ_PATH, PreDeltaFiles.database(PreDeltaFiles.feed("older")))
        a.cloudOverride = {
            object : CloudStorage by cloud {
                override suspend fun create(path: String, sourcePath: String, reserved: String?): Result<CloudFileMeta> =
                    Result.Err(CloudStorageException("offline"))
            }
        }
        assertIs<CloudStorageException>(assertIs<Result.Err>(a.repo.sync()).exception)
        assertTrue(a.db.hasFeed("older"))
        val b = device("b", cloud)
        repeat(2) { b.syncOk() }
        assertTrue(b.db.hasFeed("older"))
        assertTrue(PreDeltaFiles.isStub(cloud.bytesOf(CLOUD_DB_GZ_PATH)))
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

    /** The retirement markers of [generation] in [cloud], of any form. */
    private fun retiredMarkersOf(cloud: FakeCloudStorage, generation: String): Set<String> =
        cloud.names().filterTo(mutableSetOf()) { StaleCloudFiles.markerGeneration(it) == generation && "received" !in it }

    /** The name of the file [plant] adds to [cloud]. */
    private fun plantedName(cloud: FakeCloudStorage, plant: () -> Unit): String {
        val before = cloud.names()
        plant()
        return (cloud.names() - before).single()
    }

    /**
     * A [CloudStorage] that loses the response of the next revision-checked pointer write it lets through ([loseNext]):
     * the pointer is written, and the writer sees a transient failure.
     */
    private class PointerResponseLosing(private val inner: FakeCloudStorage) : CloudStorage by inner {
        var loseNext = false

        override suspend fun upload(path: String, sourcePath: String, expectedRev: String?): Result<CloudFileMeta> {
            val written = inner.upload(path, sourcePath, expectedRev)
            if (loseNext && expectedRev != null && path.substringAfterLast('/') == SYNC_POINTER_PATH.substringAfterLast('/')) {
                loseNext = false
                if (written is Result.Ok) return Result.Err(CloudStorageException("connection reset"))
            }
            return written
        }
    }

    /**
     * A move from format 3 whose receive fails transiently (a download of the format-3 generation's delta fails) fails
     * the sync, writing nothing — the pointer still names the format-3 generation, which gets no marker — and the next
     * sync starts the move again and receives the delta. A self-repair would have gone on, and its marker would have let
     * any device delete the unreceived delta 30 days later.
     */
    @Test
    fun aMoveWhoseReceiveFailsTransientlyFailsTheSyncAndMarksNothing() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        a.syncOk()
        val old = downgradeToFormatThree(cloud, listOf(a))
        val delta = plantedName(cloud) { plantEarlierDelta(cloud, old, ids(), 1, "old1") }
        val before = cloud.names()
        var failing = true
        cloud.downloadHook = { name -> if (failing && name == delta) cloud.queueDownload(Result.Err(CloudStorageException("HTTP 500"))) }

        now += 1_000
        val failed = assertIs<Result.Err>(a.repo.sync(), "a transient failure of the move's receive fails the sync")
        assertIs<CloudStorageException>(failed.exception, "a transient failure, not unusable data: ${failed.exception}")
        assertEquals(SYNC_POINTER_FORMAT_EARLIER, pointerFormat(cloud), "the pointer still names the format-3 generation")
        assertEquals(old, generationOf(cloud))
        assertTrue(retiredMarkersOf(cloud, old).isEmpty(), "the format-3 generation is not marked: ${cloud.names()}")
        assertEquals(before, cloud.names(), "nothing was written")

        failing = false
        cloud.downloadHook = null
        now += 1_000
        a.syncOk()
        assertEquals(SYNC_POINTER_FORMAT, pointerFormat(cloud), "the next sync moved")
        assertTrue(a.db.hasFeed("old1"), "and received the delta first")
    }

    /**
     * Unusable data in the format-3 generation does not stop the move, as for every receive before leaving: the corrupt
     * file is left to the trailing receive. Only the receipt waits, here until that receive has seen the file (recorded as
     * unusable, merged not at all).
     */
    @Test
    fun aMoveGoesOnPastUnusableDataInTheGenerationItLeaves() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        a.syncOk()
        val old = downgradeToFormatThree(cloud, listOf(a))
        val delta = plantedName(cloud) { plantEarlierDelta(cloud, old, ids(), 1, "old1") }
        val good = cloud.bytesOf(delta)!!
        cloud.put(delta, good.copyOf(good.size - 8))

        now += 1_000
        a.syncOk()
        assertEquals(SYNC_POINTER_FORMAT, pointerFormat(cloud), "the move went on past the unusable file")
        assertNotEquals(old, generationOf(cloud))
    }

    /**
     * A move whose receive did not see a delta of the format-3 generation (the listing lagged) wins its pointer write
     * without marking that generation: a retirement marker would let any device delete the delta 30 days later. Its
     * receipt waits — across a restart — while the trailing receive has not received the delta (its download failing
     * transiently), and is placed by the sync that receives it, after its send.
     */
    @Test
    fun aMoveMarksTheGenerationItLeftOnlyOnceEveryFileOfItIsReceived() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        a.syncOk()
        val old = downgradeToFormatThree(cloud, listOf(a))
        plantEarlierDelta(cloud, old, ids(), 1, "old1")
        val late = plantedName(cloud) { plantEarlierDelta(cloud, old, ids(), 1, "old2") }
        cloud.listingHides = { it == late }

        now += 1_000
        a.syncOk()
        val moved = generationOf(cloud)
        assertNotEquals(old, moved)
        assertTrue(a.db.hasFeed("old1"))
        assertTrue(retiredMarkersOf(cloud, old).isEmpty(), "not marked before every file is received: ${cloud.names()}")
        assertEquals("$old|$moved", a.state(SYNC_STATE_KS_RETIRE_AFTER_RECEIVE))

        a.restart()
        cloud.listingHides = { false }
        var failing = true
        cloud.downloadHook = { name -> if (failing && name == late) cloud.queueDownload(Result.Err(CloudStorageException("HTTP 500"))) }
        now += 1_000
        a.syncOk()
        assertFalse(a.db.hasFeed("old2"), "the trailing receive's download failed")
        assertTrue(retiredMarkersOf(cloud, old).isEmpty(), "still not marked: ${cloud.names()}")
        assertTrue(receiptsIn(cloud, old).isEmpty(), "and no receipt: ${cloud.names()}")

        failing = false
        cloud.downloadHook = null
        now += 1_000
        a.syncOk()
        assertTrue(a.db.hasFeed("old2"), "the trailing receive got the late delta")
        assertTrue(retiredMarkersOf(cloud, old).isEmpty(), "no retirement marker: ${cloud.names()}")
        assertEquals(setOf(moved), receiptTargetsOf(cloud, old), "retired by its receipt once every file is received")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_AFTER_RECEIVE))

        val b = device("b", cloud)
        b.syncOk()
        assertTrue(b.db.hasFeed("old1") && b.db.hasFeed("old2"), "the late delta reached the new generation")
    }

    /**
     * A move whose pointer write landed with its response lost: the next sync reads the pointer naming its generation and
     * takes the write as won, but the receipt still waits until every file of the generation moved from is received.
     */
    @Test
    fun aMoveWhosePointerResponseWasLostStillWaitsForTheReceiveBeforeMarking() = slowTest {
        val fake = FakeCloudStorage()
        fake.serverClock = { now }
        val cloud = PointerResponseLosing(fake)
        val a = device("a", cloud)
        a.syncOk()
        val old = downgradeToFormatThree(fake, listOf(a))
        val late = plantedName(fake) { plantEarlierDelta(fake, old, ids(), 1, "old1") }
        fake.listingHides = { it == late }
        cloud.loseNext = true

        now += 1_000
        val failed = assertIs<Result.Err>(a.repo.sync(), "the pointer write's response was lost")
        assertIs<CloudStorageException>(failed.exception, "a transient failure, not unusable data: ${failed.exception}")
        val moved = generationOf(fake)
        assertNotEquals(old, moved, "the write landed")
        assertTrue(retiredMarkersOf(fake, old).isEmpty())

        a.restart()
        fake.listingHides = { false }
        var failing = true
        fake.downloadHook = { name -> if (failing && name == late) fake.queueDownload(Result.Err(CloudStorageException("HTTP 500"))) }
        now += 1_000
        a.syncOk()
        assertEquals(moved, a.state(SYNC_STATE_KS_GENERATION))
        assertEquals("$old|$moved", a.state(SYNC_STATE_KS_RETIRE_AFTER_RECEIVE), "the write is known to have won; the receipt waits")
        assertTrue(retiredMarkersOf(fake, old).isEmpty(), "not marked while the late delta is unreceived: ${fake.names()}")
        assertTrue(receiptsIn(fake, old).isEmpty(), "no receipt while the late delta is unreceived: ${fake.names()}")

        failing = false
        fake.downloadHook = null
        now += 1_000
        a.syncOk()
        assertTrue(a.db.hasFeed("old1"))
        assertTrue(retiredMarkersOf(fake, old).isEmpty(), "retired by its receipt, never a retirement marker: ${fake.names()}")
        assertEquals(setOf(moved), receiptTargetsOf(fake, old), "the receipt names the generation moved to")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_AFTER_RECEIVE))
    }

    /**
     * A move's retirement waiting for its receive ends with a join of the generation moved from (a format-3 pointer
     * naming it again, as an earlier build's hand could leave it): that join drops it without a marker, and the move
     * that leaves the generation again records its own.
     */
    @Test
    fun aJoinOfTheGenerationMovedFromDropsItsWaitingRetirement() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        a.syncOk()
        val old = downgradeToFormatThree(cloud, listOf(a))
        val late = plantedName(cloud) { plantEarlierDelta(cloud, old, ids(), 1, "old1") }
        cloud.listingHides = { it == late }
        now += 1_000
        a.syncOk()
        val moved = generationOf(cloud)
        assertEquals("$old|$moved", a.state(SYNC_STATE_KS_RETIRE_AFTER_RECEIVE))

        cloud.put(SYNC_POINTER_PATH, """{"format":3,"generation":"$old"}""".encodeToByteArray())
        now += 1_000
        a.syncOk()
        val movedAgain = generationOf(cloud)
        assertNotEquals(moved, movedAgain)
        assertEquals("$old|$movedAgain", a.state(SYNC_STATE_KS_RETIRE_AFTER_RECEIVE), "only the latest move's retirement waits")
        assertTrue(retiredMarkersOf(cloud, old).isEmpty(), "${cloud.names()}")
    }

    /** A move's retirement waiting for its receive is part of the connection: a disconnect drops it, marking nothing. */
    @Test
    fun aDisconnectDropsAMovesRetirementWaitingForItsReceive() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        a.syncOk()
        val old = downgradeToFormatThree(cloud, listOf(a))
        val late = plantedName(cloud) { plantEarlierDelta(cloud, old, ids(), 1, "old1") }
        cloud.listingHides = { it == late }
        now += 1_000
        a.syncOk()
        assertTrue(a.state(SYNC_STATE_KS_RETIRE_AFTER_RECEIVE) != null)
        a.repo.clearSyncFailureState()
        assertNull(a.state(SYNC_STATE_KS_RETIRE_AFTER_RECEIVE))
        assertTrue(retiredMarkersOf(cloud, old).isEmpty())
    }

    /** The receipt markers of [generation] in [cloud]. */
    private fun receiptsIn(cloud: FakeCloudStorage, generation: String): Set<String> =
        cloud.names().filterTo(mutableSetOf()) { SyncFileNames.receiptMarker(it)?.generation == generation }

    /** The generations the receipt markers of [generation] in [cloud] name as the one what it held was sent into. */
    private fun receiptTargetsOf(cloud: FakeCloudStorage, generation: String): Set<String> =
        receiptsIn(cloud, generation).mapNotNullTo(mutableSetOf()) { SyncFileNames.receiptMarker(it)?.into }

    // ---- An earlier build run again, and what it sends ----

    private val pointerName = SYNC_POINTER_PATH.removePrefix("/")

    /**
     * Whether an earlier build's step 1, run on [d] now, would take [cloud]'s pointer as read without downloading it:
     * its own generation recorded and its key holding the revision the pointer is at. Taking it so, the build would
     * never meet the pointer's newer format.
     */
    private fun earlierBuildTakesPointerAsRead(d: SyncDevice, cloud: FakeCloudStorage): Boolean {
        val known = d.state(SYNC_STATE_KS_POINTER_REV_EARLIER) ?: return false
        return d.state(SYNC_STATE_KS_GENERATION) != null && cloud.files.getValue(pointerName).rev == known
    }

    /**
     * A device that moved to format 4 — and one that joined the new generation, and one that created a generation of
     * format 4 — never leaves the pointer's revision where an earlier build reads it, so an earlier build run on it
     * again downloads the pointer and stops at its format rather than sending into the format-4 generation. While the
     * device is still in the format-3 generation (stopped right after its receive there), that revision is mirrored
     * there, as an earlier build expects it.
     */
    @Test
    fun anEarlierBuildRunAgainAfterTheMoveNeverTakesThePointerAsRead() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        val b = device("b", cloud)
        a.syncOk()
        assertNull(a.state(SYNC_STATE_KS_POINTER_REV_EARLIER), "a created a format-4 generation")
        assertEquals(cloud.files.getValue(pointerName).rev, a.pointerRev())
        assertFalse(earlierBuildTakesPointerAsRead(a, cloud))
        b.syncOk()
        downgradeToFormatThree(cloud, listOf(a, b))

        var mirrored: String? = null
        var formatThen: Long? = null
        var revThen: String? = null
        a.repo.testHook = { p, _ ->
            if (p == SyncHookPoint.AFTER_RECEIVE && revThen == null) {
                revThen = cloud.files.getValue(pointerName).rev
                mirrored = a.state(SYNC_STATE_KS_POINTER_REV_EARLIER)
                formatThen = a.pointerRecordFormat()
            }
        }
        now += 1_000
        a.syncOk()
        a.repo.testHook = null
        assertEquals(revThen, mirrored, "in the format-3 generation, its pointer's revision is where an earlier build reads it")
        assertEquals(SYNC_POINTER_FORMAT_EARLIER, formatThen)
        assertEquals(SYNC_POINTER_FORMAT, pointerFormat(cloud), "a moved to format 4")

        now += 1_000
        b.syncOk()
        now += 1_000
        a.syncOk()
        for (d in listOf(a, b)) {
            assertEquals(generationOf(cloud), d.state(SYNC_STATE_KS_GENERATION), d.label)
            assertNull(d.state(SYNC_STATE_KS_POINTER_REV_EARLIER), "${d.label}: no revision where an earlier build reads it")
            assertEquals(cloud.files.getValue(pointerName).rev, d.pointerRev(), "${d.label}: the revision is known all the same")
            assertEquals(SYNC_POINTER_FORMAT, d.pointerRecordFormat(), d.label)
            assertFalse(earlierBuildTakesPointerAsRead(d, cloud), d.label)
        }
    }

    /**
     * An earlier build that sent into a generation of format 4 anyway (a device that ran one before this fix, say) left
     * a base of format 3 there, whose vector has no chain: no fold takes it in and no base dominates it, yet folding
     * and garbage collection go on around it, never deleting anything on its account, and every device receives it
     * by name — its rows and the format-3 delta beside it.
     */
    @Test
    fun aFormatThreeBaseInAFormatFourGenerationStopsNeitherFoldingNorCollection() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        val b = device("b", cloud)
        a.syncOk()
        b.syncOk()
        val generation = generationOf(cloud)
        val earlier = ids()
        plantEarlierDelta(cloud, generation, earlier, 1, "early-delta")
        val (earlierBase, bytes) = SyncFiles.transportFile(
            TransportMeta(generation, TransportFileKind.BASE, earlier, 1, now),
            feedRow("early-base"),
            *TransportFixtures.DOWN_TO_VERSION_THREE,
        )
        cloud.put(earlierBase.fileName, bytes)

        // The fold lists the format-3 base, never takes it in, and still folds.
        val first = b.foldWithBulk(cloud, "b")
        b.collectOnceBasesAreOld()
        val second = a.foldWithBulk(cloud, "a")
        a.collectOnceBasesAreOld()
        b.collectOnceBasesAreOld()
        val bases = basesOf(cloud).map { it.fileName }.toSet()
        assertTrue(second.fileName in bases)
        assertFalse(first.fileName in bases, "the later fold dominated the first, which collection deleted")
        assertTrue(earlierBase.fileName in bases, "the format-3 base is never deleted")
        assertTrue(deltasOf(cloud).none { it.device == earlier }, "its delta, folded into a format-4 base, was collected")

        val c = device("c", cloud)
        repeat(2) {
            now += 1_000
            for (d in listOf(a, b, c)) d.syncOk()
        }
        for (d in listOf(a, b, c)) {
            assertTrue(listOf("early-base", "early-delta", "b0", "a0").all { d.db.hasFeed(it) }, d.label)
        }
    }

    // ---- An earlier build that misses a format-4 pointer ----

    /**
     * Leaves [d] in [cloud] as an earlier build run on it again leaves it after its name lookup missed the pointer
     * (Google Drive) — this build keeps no pointer revision where such a build reads it, so that lookup is all it has:
     * its receive before leaving the format-4 generation lists none of that format's files (their 32-digit hashes are
     * not names it knows), so it merges nothing; it marks the generation with its own form of marker
     * (`ks-<gen>-retired.json`), creates a generation of format 3 whose base holds [feeds] (its full state), and the
     * pointer it creates (`"created":true`) is the one every lookup by name reads. It records the generation it left
     * in `ks_retire_lost` before its marker, as its `markLostGeneration` does, and its single sync since never forgets
     * it. Its join of the new generation leaves this build's pointer record alone, and its receive from the generation
     * it left ended once that generation's files might go — it saw nothing there to wait for. Returns the generation
     * left.
     */
    private fun leaveAsAnEarlierBuildThatMissedThePointer(cloud: FakeCloudStorage, d: SyncDevice, vararg feeds: String): String {
        val left = generationOf(cloud)
        val fresh = ids()
        val device = ids()
        cloud.put("ks-$left-retired.json", byteArrayOf())
        val (base, bytes) = SyncFiles.transportFile(
            TransportMeta(fresh, TransportFileKind.BASE, device, 1, now),
            *feeds.map(::feedRow).toTypedArray(),
            *TransportFixtures.DOWN_TO_VERSION_THREE,
        )
        cloud.put(base.fileName, bytes)
        cloud.put(SYNC_POINTER_PATH, SyncPointer.encode(fresh, created = true, format = SYNC_POINTER_FORMAT_EARLIER).encodeToByteArray())
        d.db.transaction {
            d.db.sync_stateQueries.upsert(SYNC_STATE_KS_GENERATION, fresh)
            d.db.sync_stateQueries.upsert(SYNC_STATE_KS_DEVICE_ID, device)
            d.db.sync_stateQueries.upsert(SYNC_STATE_KS_LAST_SEQ, "1")
            d.db.sync_stateQueries.upsert(SYNC_STATE_KS_POINTER_REV_EARLIER, cloud.files.getValue(pointerName).rev)
            d.db.sync_stateQueries.upsert(SYNC_STATE_KS_RETIRE_LOST, left)
            for (key in listOf(SYNC_STATE_KS_ATTEMPT, SYNC_STATE_KS_BASES, SYNC_STATE_KS_OWN_LISTED, SYNC_STATE_KS_DEPARTURE_COPIES, SYNC_STATE_KS_TRAILING_RECEIVE)) {
                d.db.sync_stateQueries.delete(key)
            }
            d.db.sync_bookkeepingQueries.clearCursors()
            d.db.sync_bookkeepingQueries.clearApplied()
            d.db.sync_bookkeepingQueries.clearOutbox()
            d.db.sync_bookkeepingQueries.setCapture(enabled = 1, fullPending = 0)
        }
        assertEquals(SYNC_POINTER_FORMAT.toString(), d.state(SYNC_STATE_KS_POINTER)?.substringBefore('|'), "${d.label}: this build's record names the left generation")
        return left
    }

    /**
     * The loss an earlier build's marker could cause: e sends a change into the format-4 generation and never syncs
     * again; a, run on an earlier build, misses the pointer, marks the generation having received nothing from it and
     * moves to a format-3 generation of its own; n, a new device of this build, moves everyone on to format 4 and, a
     * grace period later, collects stale files. The earlier build's marker never lets n delete the format-4 files, and a,
     * once updated, receives from the generation it left — so e's change reaches every device.
     */
    @Test
    fun aFormatFourGenerationAnEarlierBuildLeftUnreceivedKeepsItsFilesUntilReceived() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        val e = device("e", cloud)
        a.db.insertFeed("from-a", now = now)
        a.syncOk()
        e.syncOk()
        now += 1_000
        e.db.insertFeed("from-e", now = now)
        e.syncOk()
        val left = leaveAsAnEarlierBuildThatMissedThePointer(cloud, a, "from-a")
        val leftFiles = filesOf(cloud, left)
        assertTrue(leftFiles.any { it.contains("-d-") } && leftFiles.all { TransportFileName.parse(it)!!.hash.length == 32 }, "$leftFiles")

        now += 1_000
        val n = device("n", cloud)
        n.syncOk()
        assertEquals(SYNC_POINTER_FORMAT, pointerFormat(cloud), "n moved from the earlier build's generation")
        assertFalse(n.db.hasFeed("from-e"), "n never was in the format-4 generation")

        now += KS_STALE_GENERATION_GRACE_MS + 60_000
        repeat(2) {
            now += 1_000
            n.compactingSync()
        }
        assertEquals(leftFiles, filesOf(cloud, left), "an earlier build's marker alone lets no format-4 file go")

        repeat(2) {
            now += 1_000
            a.syncOk()
        }
        assertTrue(a.db.hasFeed("from-e"), "a took up receiving from the generation its earlier build left")
        now += 1_000
        n.syncOk()
        for (d in listOf(a, n)) assertTrue(listOf("from-a", "from-e").all { d.db.hasFeed(it) }, d.label)
    }

    /**
     * The earlier build's `ks_retire_lost` entry for the format-4 generation it left is dropped as the device, once
     * updated, takes the generation up: its first sync of this build (which moves from the earlier build's format-3
     * pointer and does not reach the trailing receive) places no marker of this build's form for the generation, so no
     * device deletes the generation's files while this device has yet to receive from them — even past the grace
     * period, while it stays offline and another device collects.
     */
    @Test
    fun anEarlierBuildsLostEntryNeverMarksTheGenerationItLeftBeforeItIsReceived() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        val e = device("e", cloud)
        a.syncOk()
        e.syncOk()
        now += 1_000
        e.db.insertFeed("from-e", now = now)
        e.syncOk()
        val left = leaveAsAnEarlierBuildThatMissedThePointer(cloud, a, "from-a")
        val leftFiles = filesOf(cloud, left)

        now += 1_000
        a.syncOk()
        assertEquals(SYNC_POINTER_FORMAT, pointerFormat(cloud), "a moved from its earlier build's generation")
        assertFalse(a.db.hasFeed("from-e"), "a has not received from the left generation yet")
        assertTrue(a.state(SYNC_STATE_KS_TRAILING_RECEIVE).orEmpty().contains(left), "the left generation is received from")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST), "the earlier build's lost entry is dropped")
        assertFalse("ks-$left-v4-retired.json" in cloud.names(), "no marker of this build's form before it is received")

        now += 1_000
        val n = device("n", cloud)
        n.syncOk()
        now += KS_STALE_GENERATION_GRACE_MS + 60_000
        repeat(2) {
            now += 1_000
            n.compactingSync()
        }
        assertEquals(leftFiles, filesOf(cloud, left), "no file of the unreceived generation goes")

        repeat(2) {
            now += 1_000
            a.syncOk()
        }
        assertTrue(a.db.hasFeed("from-e"), "a took up receiving from the generation its earlier build left")
        now += 1_000
        n.syncOk()
        for (d in listOf(a, n)) assertTrue(listOf("from-a", "from-e").all { d.db.hasFeed(it) }, d.label)
    }

    /**
     * Updated after an earlier build left a format-4 generation without receiving from it, a device takes that
     * generation up in its trailing receive — once: its record of the left generation's pointer is dropped as it does —
     * and receives what another device sent there.
     */
    @Test
    fun aDeviceUpdatedAfterAnEarlierBuildLeftAFormatFourGenerationReceivesFromIt() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        val e = device("e", cloud)
        a.syncOk()
        e.syncOk()
        now += 1_000
        e.db.insertFeed("from-e", now = now)
        e.syncOk()
        val left = leaveAsAnEarlierBuildThatMissedThePointer(cloud, a, "from-a")

        now += 1_000
        a.syncOk()
        assertEquals(SYNC_POINTER_FORMAT, pointerFormat(cloud), "a moved from its earlier build's generation")
        assertTrue(a.state(SYNC_STATE_KS_TRAILING_RECEIVE).orEmpty().contains(left), "the left generation is received from")
        assertNotEquals(left, a.state(SYNC_STATE_KS_POINTER)?.split('|')?.get(1), "its record is taken up once")
        now += 1_000
        a.syncOk()
        assertTrue(a.db.hasFeed("from-e"))

        now += 1_000
        e.syncOk()
        assertEquals(generationOf(cloud), e.state(SYNC_STATE_KS_GENERATION), "e followed")
        for (d in listOf(a, e)) assertTrue(listOf("from-a", "from-e").all { d.db.hasFeed(it) }, d.label)
    }

    /**
     * A reset made first after the update takes the left format-4 generation up too, before its join rewrites the
     * record: the reset replaces the generation the pointer names, not the one the earlier build left, so what another
     * device sent there is still received.
     */
    @Test
    fun aResetAfterTheUpdateStillTakesUpTheGenerationAnEarlierBuildLeft() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        val e = device("e", cloud)
        a.syncOk()
        e.syncOk()
        now += 1_000
        e.db.insertFeed("from-e", now = now)
        e.syncOk()
        val left = leaveAsAnEarlierBuildThatMissedThePointer(cloud, a, "from-a")

        now += 1_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        assertTrue(a.state(SYNC_STATE_KS_TRAILING_RECEIVE).orEmpty().contains(left), "the left generation is received from")
        now += 1_000
        a.syncOk()
        assertTrue(a.db.hasFeed("from-e"))
    }
}
