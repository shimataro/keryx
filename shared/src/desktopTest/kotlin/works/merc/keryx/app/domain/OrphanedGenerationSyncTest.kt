package works.merc.keryx.app.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import works.merc.keryx.app.core.CloudDataIncompatibleException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KS_ORPHAN_SETTLE_MS
import works.merc.keryx.app.core.KS_STALE_GENERATION_GRACE_MS
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_DISCARDED_TRIM_BYTES
import works.merc.keryx.app.core.SYNC_POINTER_FORMAT
import works.merc.keryx.app.core.SYNC_POINTER_MAX_BYTES
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_ATTEMPT
import works.merc.keryx.app.core.SYNC_STATE_KS_BASES
import works.merc.keryx.app.core.SYNC_STATE_KS_OWN_LISTED
import works.merc.keryx.app.core.SYNC_STATE_KS_POINTER
import works.merc.keryx.app.core.SYNC_STATE_KS_POINTER_REV_EARLIER
import works.merc.keryx.app.core.SYNC_STATE_KS_TRAILING_RECEIVE
import works.merc.keryx.app.core.SyncFileNames
import works.merc.keryx.app.insertFeed

/**
 * Orphaned generations ("Orphaned generations" under "Stale Generations and Archives" in `docs/sync-architecture.md`):
 * Google Drive's revision check is not atomic, so two devices replacing the pointer at once — a move from transport
 * format 3, a self-repair, a reset — can both succeed, and the overwritten generation is then pointed at by nothing.
 * What only it holds — its writer's full state, a delta a device that read the pointer while it named it sent there —
 * reaches every device although neither of those devices ever syncs again: every other device receives from it, and
 * only once one has received every file of it does its marker let its files go. Each race is forced
 * ([FakeCloudStorage.skipNextRevisionCheck], from inside the winner's sync at [SyncHookPoint.BEFORE_POINTER_REPLACE]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class OrphanedGenerationSyncTest : StaleCloudFilesSyncTestBase() {

    /**
     * Rewrites [cloud]'s current generation as an earlier build (transport format 3) would hold it — its files migrated
     * down and named with 12-digit hashes, a format-3 pointer — and each of [devices] as an earlier build leaves it: the
     * pointer revision under the earlier builds' key, no record of this build's and no base cache.
     */
    private fun downgradeToFormatThree(cloud: FakeCloudStorage, devices: List<SyncDevice>): String {
        val generation = generationOf(cloud)
        val renames = mutableMapOf<String, String>()
        for (name in cloud.transportNames().filter { it.generation == generation }) {
            val plain = SyncFiles.gunzip(checkNotNull(cloud.bytesOf(name.fileName)))
            try {
                TransportFixtures.exec(plain, *TransportFixtures.DOWN_TO_VERSION_THREE)
                val renamed = name.copy(hash = SyncFiles.sha256Hex(plain).take(12))
                cloud.files.remove(name.fileName)
                cloud.put(renamed.fileName, SyncFiles.gzip(plain))
                renames[name.fileName] = renamed.fileName
            } finally {
                plain.delete()
            }
        }
        cloud.put(SYNC_POINTER_PATH, """{"format":3,"generation":"$generation"}""".encodeToByteArray())
        for (d in devices) {
            assertNull(d.state(SYNC_STATE_KS_ATTEMPT), "${d.label}: nothing pending before the downgrade")
            for ((old, new) in renames) {
                d.driver.execute(null, "UPDATE sync_applied SET name = '$new' WHERE name = '$old'", 0)
                d.state(SYNC_STATE_KS_OWN_LISTED)?.let { d.db.sync_stateQueries.upsert(SYNC_STATE_KS_OWN_LISTED, it.replace(old, new)) }
            }
            d.pointerRev()?.let { d.db.sync_stateQueries.upsert(SYNC_STATE_KS_POINTER_REV_EARLIER, it) }
            d.db.sync_stateQueries.delete(SYNC_STATE_KS_POINTER)
            d.db.sync_stateQueries.delete(SYNC_STATE_KS_BASES)
        }
        return generation
    }

    private fun pointerFormat(cloud: FakeCloudStorage): Long =
        (SyncPointer.parse(cloud.bytesOf(SYNC_POINTER_PATH)!!.decodeToString()) as Result.Ok).value.format

    /**
     * a and b move from format 3 at once: a moves completely (its unsent change folded into its new generation's base) while
     * b is about to write its pointer; c, still in the format-3 generation, follows a into a's generation and sends a delta
     * there; then b's write overwrites a's pointer unnoticed. Neither a nor c ever syncs again. b, and a device joining
     * later, receive every change a's generation holds; no device deletes that generation's files, even past the grace
     * period, before one has received them, and once marked they go 30 days later.
     */
    @Test
    fun anOverwrittenMoveFromFormatThreeIsReceivedByTheRemainingDevices() = slowTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        val b = device("b", cloud)
        val c = device("c", cloud)
        a.db.insertFeed("f0", now = 1)
        for (d in listOf(a, b, c)) d.syncOk()
        val old = downgradeToFormatThree(cloud, listOf(a, b, c))
        now += 1_000
        a.db.insertFeed("a1", now = now)
        b.db.insertFeed("b1", now = now)
        c.db.insertFeed("c1", now = now)

        var ga: String? = null
        var inside: (suspend () -> Unit)? = {
            now += 1_000
            a.syncOk()
            ga = generationOf(cloud)
            assertEquals(ga, a.generation(), "a moved")
            now += 1_000
            c.syncOk()
            assertEquals(ga, c.generation(), "c followed a")
            now += 1_000
            c.db.insertFeed("c2", now = now)
            c.syncOk()
            now += 1_000
            cloud.skipNextRevisionCheck = true
        }
        b.repo.testHook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_POINTER_REPLACE) inside?.let { inside = null; it() }
        }
        b.syncOk()
        b.repo.testHook = null
        val orphan = checkNotNull(ga)
        val gb = generationOf(cloud)
        assertNotEquals(orphan, gb, "b's write overwrote a's pointer")
        assertNotEquals(old, gb)
        assertEquals(gb, b.generation())
        assertEquals(SYNC_POINTER_FORMAT, pointerFormat(cloud))
        val orphanFiles = transportsOf(cloud, orphan)
        assertTrue(orphanFiles.size >= 3, "a's base, c's base and c's delta: $orphanFiles")
        assertFalse(b.db.hasFeed("a1") || b.db.hasFeed("c2"), "only the overwritten generation holds them")
        // a and c never sync again.

        // Long past the grace period, a device that never was in either generation joins and collects: nothing of the
        // orphaned generation goes before it is received.
        now += KS_STALE_GENERATION_GRACE_MS + 60_000
        val d = device("d", cloud)
        d.syncOk()
        assertEquals(gb, d.generation())
        assertEquals(orphanFiles, transportsOf(cloud, orphan), "nothing of the orphaned generation is deleted before it is received")
        val expected = setOf("f0", "a1", "b1", "c1", "c2")
        assertEquals(expected, feedIds(d), "d received what only the overwritten generation held")
        assertTrue(hasReceipt(cloud, orphan, gb), "d marks it once received: ${cloud.names()}")

        now += 1_000
        b.syncOk()
        assertEquals(expected, feedIds(b), "b received it too")
        val downloaded = mutableListOf<String>()
        cloud.downloadHook = { downloaded += it }
        now += 1_000
        d.syncOk()
        b.syncOk()
        cloud.downloadHook = null
        assertTrue(downloaded.none { it in orphanFiles }, "nothing of the orphaned generation is received twice: $downloaded")
        assertEquals(orphanFiles, transportsOf(cloud, orphan), "the marker is young yet")

        // Once the marker is past the grace period, the files go and the receive from the generation ends.
        now += KS_STALE_GENERATION_GRACE_MS + 60_000
        repeat(2) {
            now += 1_000
            d.syncOk()
            b.syncOk()
        }
        assertTrue(transportsOf(cloud, orphan).isEmpty(), "the received generation's files go: ${transportsOf(cloud, orphan)}")
        for (x in listOf(b, d)) {
            assertFalse(x.state(SYNC_STATE_KS_TRAILING_RECEIVE).orEmpty().contains(orphan), "${x.label}: receiving from it ended")
            assertEquals(expected, feedIds(x), x.label)
        }
    }

    /**
     * x and y reset g1 at once: y's reset (g3) lands between x's revision check and x's write, which overwrites it
     * unnoticed. z joins g3 and sends there. Neither y nor z ever syncs again: x receives from g3 all the same — the pointer
     * names g1 as replaced, which x's reset discards and nobody receives from — and a device joining later gets z's change.
     */
    @Test
    fun anOverwrittenResetIsReceivedByTheRemainingDevices() = slowTest {
        val cloud = FakeCloudStorage()
        var duringWrite: (suspend () -> Unit)? = null
        val x = device("x", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_POINTER_REPLACE) duringWrite?.let { duringWrite = null; it() }
        })
        val y = device("y", cloud)
        val z = device("z", cloud)
        x.db.insertFeed("fx", now = 1)
        x.syncOk()
        y.db.insertFeed("fy", now = 2)
        y.syncOk()
        x.syncOk()
        val g1 = generationOf(cloud)
        var g3: String? = null
        duringWrite = {
            now += 60_000
            assertIs<Result.Ok<Unit>>(y.repo.resetCloudData())
            g3 = generationOf(cloud)
            now += 1_000
            z.db.insertFeed("fz", now = 3)
            z.syncOk()
            assertEquals(g3, z.generation())
            now += 1_000
            z.db.insertFeed("fzLast", now = 4)
            z.syncOk()
            now += 1_000
            cloud.skipNextRevisionCheck = true
        }

        now += 60_000
        assertIs<Result.Ok<Unit>>(x.repo.resetCloudData())
        val g2 = generationOf(cloud)
        val orphan = checkNotNull(g3)
        assertTrue(g2 != g1 && g2 != orphan, "x's write overwrote y's pointer")
        val orphanFiles = transportsOf(cloud, orphan)
        // y and z never sync again. Within the hour, x takes the overwritten generation for one still being created.
        now += 60_000
        x.syncOk()
        assertFalse(x.db.hasFeed("fzLast"), "not taken up while the pointer is younger than an hour")

        now += KS_ORPHAN_SETTLE_MS
        x.syncOk()
        val expected = setOf("fx", "fy", "fz", "fzLast")
        assertEquals(expected, feedIds(x), "x received the overwritten reset's generation")
        assertTrue(hasReceipt(cloud, orphan, g2), "and marked it once received: ${cloud.names()}")
        assertFalse(x.state(SYNC_STATE_KS_TRAILING_RECEIVE).orEmpty().contains(g1), "the generation the reset discarded is not received from")
        assertEquals(orphanFiles, transportsOf(cloud, orphan))

        val c = device("c", cloud)
        c.syncOk()
        assertEquals(g2, c.generation())
        assertEquals(expected, feedIds(c), "z's change reached a device joining later")
        assertEquals(g2, generationOf(cloud), "no further replacement")
    }

    /**
     * a and b self-repair g1 at once: b's repair (g3) lands inside a's, whose write overwrites it unnoticed; z joins g3 and
     * sends there. Neither b nor z ever syncs again: a receives from g3, and a device joining later gets z's change.
     */
    @Test
    fun anOverwrittenSelfRepairIsReceivedByTheRemainingDevices() = slowTest {
        val cloud = FakeCloudStorage()
        var inside: (suspend () -> Unit)? = null
        val a = device("a", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_POINTER_REPLACE) inside?.let { inside = null; it() }
        })
        val b = device("b", cloud)
        val z = device("z", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        val g1 = generationOf(cloud)
        cloud.plantMarker(g1)

        var g3: String? = null
        inside = {
            now += 60_000
            b.syncOk()
            g3 = generationOf(cloud)
            assertEquals(g3, b.generation(), "b repaired g1")
            now += 1_000
            z.db.insertFeed("fz", now = 3)
            z.syncOk()
            assertEquals(g3, z.generation(), "z joined b's generation")
            now += 1_000
            z.db.insertFeed("fzLast", now = 4)
            z.syncOk()
            now += 1_000
            cloud.skipNextRevisionCheck = true
        }
        now += 60_000
        a.syncOk()
        assertNull(inside, "b repaired inside a's repair")
        val g2 = generationOf(cloud)
        val orphan = checkNotNull(g3)
        assertTrue(g2 != g1 && g2 != orphan, "a's write overwrote b's pointer")
        // b and z never sync again.

        now += KS_ORPHAN_SETTLE_MS + 60_000
        a.syncOk()
        val expected = setOf("fa", "fb", "fz", "fzLast")
        assertEquals(expected, feedIds(a), "a received the overwritten repair's generation")
        assertTrue(hasReceipt(cloud, orphan, g2), "and marked it once received: ${cloud.names()}")

        val c = device("c", cloud)
        c.syncOk()
        assertEquals(g2, c.generation())
        assertEquals(expected, feedIds(c), "z's change reached a device joining later")
        assertEquals(g2, generationOf(cloud), "no further replacement")
    }

    /**
     * A generation still being created — a reset's, its base uploaded and its pointer write still to come — is newer than
     * the pointer in place, so another device syncing meanwhile, even with that pointer long settled, neither takes it up
     * nor marks it: the reset's write then makes it current, and no device repairs it as retired.
     */
    @Test
    fun aGenerationStillBeingCreatedIsNotTakenForAnOrphan() = slowTest {
        val cloud = FakeCloudStorage()
        var duringWrite: (suspend () -> Unit)? = null
        val x = device("x", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_POINTER_REPLACE) duringWrite?.let { duringWrite = null; it() }
        })
        val y = device("y", cloud)
        x.db.insertFeed("fx", now = 1)
        x.syncOk()
        y.db.insertFeed("fy", now = 2)
        y.syncOk()
        x.syncOk()
        val g1 = generationOf(cloud)
        duringWrite = {
            // The pointer in place is well past the settling time; only the base of x's generation is newer than it.
            now += KS_ORPHAN_SETTLE_MS + 60_000
            y.syncOk()
            assertEquals(g1, y.generation())
            now += 1_000
        }

        now += 60_000
        assertIs<Result.Ok<Unit>>(x.repo.resetCloudData())
        val g2 = generationOf(cloud)
        assertNotEquals(g1, g2)
        assertFalse(StaleCloudFiles.markerName(g2) in markersIn(cloud), "the generation being created is not marked: ${markersIn(cloud)}")
        assertTrue(receiptsOf(cloud, g2).isEmpty(), "nor given a receipt: ${cloud.names()}")
        assertFalse(y.state(SYNC_STATE_KS_TRAILING_RECEIVE).orEmpty().contains(g2), "nor received from")

        now += 60_000
        y.syncOk()
        assertEquals(g2, y.generation(), "y joined the reset's generation")
        x.syncOk()
        assertEquals(g2, generationOf(cloud), "nothing was repaired")
        assertEquals(setOf("fx", "fy"), feedIds(y))
    }

    /** The receipt markers [cloud] holds for [generation] ([StaleCloudFiles.receiptMarkerName]). */
    private fun receiptsOf(cloud: FakeCloudStorage, generation: String): Set<String> =
        cloud.names().filterTo(mutableSetOf()) { SyncFileNames.receiptMarker(it)?.generation == generation }

    /** Whether [cloud] holds a receipt marker for [generation] naming [into] as the generation its changes went into. */
    private fun hasReceipt(cloud: FakeCloudStorage, generation: String, into: String): Boolean =
        receiptsOf(cloud, generation).any { SyncFileNames.receiptMarker(it)?.into == into }

    /** What [overwrittenReset] leaves: the devices, the pointer's generation, the orphaned one and what only it holds. */
    private class OverwrittenReset(val x: SyncDevice, val w: SyncDevice, val g2: String, val orphan: String)

    /**
     * x and y reset g1 at once and x's write overwrites y's (g3) unnoticed, after z joined g3 and sent `fz` and `fzLast`
     * there (as [anOverwrittenResetIsReceivedByTheRemainingDevices]); y and z never sync again. w joins x's generation, g2,
     * within the hour, so it does not take g3 up yet. [hooks] runs, once, the action registered for a hook point of x's.
     */
    private suspend fun TestScope.overwrittenReset(
        cloud: FakeCloudStorage,
        hooks: MutableMap<SyncHookPoint, suspend (String) -> Unit>,
    ): OverwrittenReset {
        var duringWrite: (suspend () -> Unit)? = null
        val x = device("x", cloud, hook = { point, name ->
            if (point == SyncHookPoint.BEFORE_POINTER_REPLACE) duringWrite?.let { duringWrite = null; it() }
            hooks.remove(point)?.invoke(name)
        })
        val y = device("y", cloud)
        val z = device("z", cloud)
        val w = device("w", cloud)
        x.db.insertFeed("fx", now = 1)
        x.syncOk()
        y.db.insertFeed("fy", now = 2)
        y.syncOk()
        x.syncOk()
        var g3: String? = null
        duringWrite = {
            now += 60_000
            assertIs<Result.Ok<Unit>>(y.repo.resetCloudData())
            g3 = generationOf(cloud)
            now += 1_000
            z.db.insertFeed("fz", now = 3)
            z.syncOk()
            now += 1_000
            z.db.insertFeed("fzLast", now = 4)
            z.syncOk()
            now += 1_000
            cloud.skipNextRevisionCheck = true
        }
        now += 60_000
        assertIs<Result.Ok<Unit>>(x.repo.resetCloudData())
        val g2 = generationOf(cloud)
        val orphan = checkNotNull(g3)
        assertTrue(g2 != orphan, "x's write overwrote y's pointer")
        now += 60_000
        w.syncOk()
        assertEquals(g2, w.generation())
        assertFalse(w.db.hasFeed("fz"), "w joined within the hour, before taking the orphaned generation up")
        return OverwrittenReset(x, w, g2, orphan)
    }

    /**
     * x takes the orphaned generation up and receives it in full, but before its send goes out, w resets x's generation
     * (g2, which does not hold `fz`) to g4. x's send still lands in g2, which the reset discarded: x places no receipt
     * marker for the orphaned generation (the pointer it re-reads first is no longer the one it worked with), and x never
     * syncs again. A device joining g4 later still takes the orphaned generation up and gets `fz`.
     */
    @Test
    fun noReceiptIsPlacedOnceAResetReplacedTheGenerationTheSendWentInto() = slowTest {
        val cloud = FakeCloudStorage()
        val hooks = mutableMapOf<SyncHookPoint, suspend (String) -> Unit>()
        val s = overwrittenReset(cloud, hooks)
        now += KS_ORPHAN_SETTLE_MS
        var g4: String? = null
        hooks[SyncHookPoint.BEFORE_SEND_UPLOAD] = {
            now += 1_000
            assertIs<Result.Ok<Unit>>(s.w.repo.resetCloudData())
            g4 = generationOf(cloud)
            now += 1_000
        }
        s.x.syncOk()
        assertTrue(s.x.db.hasFeed("fz"), "x received the orphaned generation")
        val reset = checkNotNull(g4) { "w reset inside x's send" }
        assertTrue(reset != s.g2)
        assertTrue(receiptsOf(cloud, s.orphan).isEmpty(), "no receipt once the pointer changed: ${cloud.names()}")
        assertFalse(StaleCloudFiles.markerName(s.orphan) in cloud.names(), "nor any other marker of this build's")
        // x never syncs again.

        now += KS_ORPHAN_SETTLE_MS + 60_000
        val d = device("d", cloud)
        d.syncOk()
        assertEquals(reset, d.generation())
        assertEquals(setOf("fx", "fy", "fz", "fzLast"), feedIds(d), "d took the orphaned generation up")
    }

    /**
     * x takes the orphaned generation up, receives it in full and sends it into g2; right before its receipt marker naming
     * g2 is placed — after the pointer was read again — w resets g2 (which does not hold `fz`) to g4, discarding what x
     * sent there. x never syncs again. The receipt names a generation a reset replaced, so it counts for nothing: long
     * past the grace period, a device of g4 neither deletes the orphaned generation's files nor takes it for received — it
     * takes it up, gets `fz`, and marks it naming g4.
     */
    @Test
    fun aReceiptNamingAGenerationAResetReplacedDoesNotCount() = slowTest {
        val cloud = FakeCloudStorage()
        val hooks = mutableMapOf<SyncHookPoint, suspend (String) -> Unit>()
        val s = overwrittenReset(cloud, hooks)
        now += KS_ORPHAN_SETTLE_MS
        var g4: String? = null
        hooks[SyncHookPoint.BEFORE_RETIRED_MARKER] = { name ->
            assertEquals(s.orphan, SyncFileNames.receiptMarker(name)?.generation, "the receipt marker is next: $name")
            now += 1_000
            assertIs<Result.Ok<Unit>>(s.w.repo.resetCloudData())
            g4 = generationOf(cloud)
            now += 1_000
        }
        s.x.syncOk()
        val reset = checkNotNull(g4) { "w reset right before x's receipt marker" }
        assertTrue(hasReceipt(cloud, s.orphan, s.g2), "x's receipt names g2: ${cloud.names()}")
        val orphanFiles = transportsOf(cloud, s.orphan)
        // x never syncs again; w, in g4, syncs long past the grace period.

        now += KS_STALE_GENERATION_GRACE_MS + 60_000
        s.w.syncOk()
        s.w.syncOk()
        assertEquals(orphanFiles, transportsOf(cloud, s.orphan), "nothing of the orphaned generation went")
        assertEquals(setOf("fx", "fy", "fz", "fzLast"), feedIds(s.w), "w took the orphaned generation up")
        assertTrue(hasReceipt(cloud, s.orphan, reset), "and marked it naming g4: ${cloud.names()}")

        val d = device("d", cloud)
        d.syncOk()
        assertEquals(setOf("fx", "fy", "fz", "fzLast"), feedIds(d), "a device joining later gets fz")
    }

    /**
     * x takes the orphaned generation up, receives it and sends it into g2, and places its receipt naming g2; x never
     * syncs again. w then resets g2 (which does not hold `fz`) to g4, discarding what x sent there, and its marker for g2
     * fails — w never syncs again either. g2 then gets a marker of this build's fixed form, as a device rejoining with its
     * pointer revision unknown places on a generation it leaves without receiving (its pointer write's response lost;
     * "Retirement marker" in `docs/sync-architecture.md`), and v resets g4 to g5 over a pointer it reads as unusable —
     * where this build's reset replaces a pointer without keeping its discard ("Delta sync: a reset's discard can be
     * undone when its pointer is replaced unread" in `docs/known-issues.md`) —, so nothing names g2 as discarded any
     * more. The receipt naming g2 is not the pointer's generation, so it does not count: long past the grace period, a device joining g5 takes the orphaned generation up and gets `fz`,
     * and nothing of the orphaned generation goes before that.
     */
    @Test
    fun aReceiptNamingAGenerationNoLongerThePointersDoesNotCount() = slowTest {
        val cloud = FakeCloudStorage()
        val s = overwrittenReset(cloud, mutableMapOf())
        now += KS_ORPHAN_SETTLE_MS
        s.x.syncOk()
        assertTrue(s.x.db.hasFeed("fz"))
        assertTrue(hasReceipt(cloud, s.orphan, s.g2), "x's receipt names g2: ${cloud.names()}")
        val orphanFiles = transportsOf(cloud, s.orphan)
        // x never syncs again.

        cloud.createHook = { path, _ ->
            val name = path.substringAfterLast('/')
            if (StaleCloudFiles.markerGeneration(name) == s.g2 && SyncFileNames.isReplacedFormMarker(name)) {
                cloud.queueCreateOf(name, Result.Err(CloudStorageException("HTTP 500")))
            }
        }
        now += 60_000
        assertIs<Result.Ok<Unit>>(s.w.repo.resetCloudData())
        val g4 = generationOf(cloud)
        assertNotEquals(s.g2, g4)
        assertFalse(s.w.db.hasFeed("fz"), "w reset without fz")
        // w never syncs again.
        cloud.put(StaleCloudFiles.markerName(s.g2), ByteArray(0))

        now += 60_000
        val v = device("v", cloud)
        cloud.downloadHook = { name ->
            if (name == SYNC_POINTER_PATH.substringAfterLast('/')) {
                cloud.queueDownload(Result.Err(CloudDataIncompatibleException("Cloud sync pointer is unusable: simulated")))
            }
        }
        assertIs<Result.Ok<Unit>>(v.repo.resetCloudData())
        cloud.downloadHook = null
        val g5 = generationOf(cloud)
        assertNotEquals(g4, g5)
        assertTrue(markersIn(cloud).none { StaleCloudFiles.markerGeneration(it) == s.g2 && SyncFileNames.isReplacedFormMarker(it) },
            "nothing marks g2 as discarded: ${markersIn(cloud)}")
        cloud.createHook = null

        now += KS_STALE_GENERATION_GRACE_MS + 60_000
        val d = device("d", cloud)
        d.syncOk()
        d.syncOk()
        assertEquals(orphanFiles, transportsOf(cloud, s.orphan), "nothing of the orphaned generation went")
        assertEquals(g5, d.generation())
        assertTrue(d.db.hasFeed("fz"), "d took the orphaned generation up")
        assertTrue(hasReceipt(cloud, s.orphan, g5), "and marked it naming g5: ${cloud.names()}")
    }

    /**
     * x takes the orphaned generation up while its listing does not show z's last delta there (`fzLast`), nor the base z
     * folded it into, yet: x receives the rest, sends it into g2 and places a receipt naming only what it received; x
     * never syncs again. w's listing shows them, which no receipt names, so — long past the grace period — w takes the
     * generation up and gets `fzLast`, and no device deletes anything of it before; once w's receipt names every file,
     * they go 30 days later.
     */
    @Test
    fun aFileNoReceiptNamesHasTheGenerationTakenUpAgain() = slowTest {
        val cloud = FakeCloudStorage()
        val s = overwrittenReset(cloud, mutableMapOf())
        // z's delta carrying `fzLast`, and the base z folded it into: the files z wrote last.
        val late = transportsOf(cloud, s.orphan).filterTo(mutableSetOf()) { name ->
            SyncFiles.query(checkNotNull(cloud.bytesOf(name)), "SELECT id FROM feeds WHERE id = 'fzLast'").isNotEmpty()
        }
        assertTrue(late.any { TransportFileName.parse(it)?.kind == TransportFileKind.DELTA }, "z's last delta: $late")
        now += KS_ORPHAN_SETTLE_MS
        cloud.listingHides = { it in late }
        s.x.syncOk()
        cloud.listingHides = { false }
        assertTrue(s.x.db.hasFeed("fz"), "x received what its listing showed")
        assertFalse(s.x.db.hasFeed("fzLast"), "but not the delta it did not show")
        assertTrue(hasReceipt(cloud, s.orphan, s.g2), "x placed its receipt: ${cloud.names()}")
        val orphanFiles = transportsOf(cloud, s.orphan)
        assertTrue(orphanFiles.containsAll(late))
        // x never syncs again.

        now += KS_STALE_GENERATION_GRACE_MS + 60_000
        s.w.syncOk()
        assertEquals(orphanFiles, transportsOf(cloud, s.orphan), "nothing of the orphaned generation went before w received it")
        assertEquals(setOf("fx", "fy", "fz", "fzLast"), feedIds(s.w), "w took the generation up again and got the delta")
        assertEquals(2, receiptsOf(cloud, s.orphan).size, "w's receipt names the delta too: ${cloud.names()}")

        now += KS_STALE_GENERATION_GRACE_MS + 60_000
        repeat(2) {
            now += 1_000
            s.w.syncOk()
        }
        assertTrue(transportsOf(cloud, s.orphan).isEmpty(), "once every file is named, they go: ${transportsOf(cloud, s.orphan)}")
        val d = device("d", cloud)
        d.syncOk()
        assertEquals(setOf("fx", "fy", "fz", "fzLast"), feedIds(d))
    }

    /**
     * x takes the orphaned generation up, but the first download of its trailing receive fails transiently while the file
     * is still there, so x records it as unseen and places no receipt. The file is then deleted, and nothing lets the
     * orphan's files go — no marker, and only x would place a receipt. x's next sync still looks the file up although the
     * files may not go, finds it gone and records it as seen, so its receipt is placed; the record stays until the files
     * may go. Without the lookup each would wait for the other, and the orphan would stay for good.
     */
    @Test
    fun aGoneFileOfAnOrphanTakenUpIsLookedUpBeforeItsFilesMayGo() = slowTest {
        val cloud = FakeCloudStorage()
        val s = overwrittenReset(cloud, mutableMapOf())
        val orphanFiles = transportsOf(cloud, s.orphan)
        var failed: String? = null
        cloud.downloadHook = { name ->
            if (failed == null && name in orphanFiles) {
                failed = name
                cloud.queueDownload(Result.Err(CloudStorageException("HTTP 503")))
            }
        }
        now += KS_ORPHAN_SETTLE_MS
        s.x.syncOk()
        cloud.downloadHook = null
        val gone = checkNotNull(failed) { "x downloaded a file of the orphaned generation" }
        val record = TrailingReceiveRecord.decodeRecord(s.x.state(SYNC_STATE_KS_TRAILING_RECEIVE))
        assertTrue(record.known[s.orphan].orEmpty().containsKey(gone), "recorded as unseen: $record")
        assertTrue(receiptsOf(cloud, s.orphan).isEmpty(), "no receipt while a file is unseen: ${cloud.names()}")

        cloud.files.remove(gone)
        now += 60_000
        s.x.syncOk()
        val after = TrailingReceiveRecord.decodeRecord(s.x.state(SYNC_STATE_KS_TRAILING_RECEIVE))
        assertTrue(gone in after.seen[s.orphan].orEmpty(), "found gone and recorded as seen: $after")
        assertTrue(hasReceipt(cloud, s.orphan, s.g2), "x's receipt is placed: ${cloud.names()}")
        assertTrue(s.orphan in after.seen, "the record stays while the orphan's files may not go")
    }

    /** What [resetWithFailedMarker] leaves: the generation the reset discarded (holding `fe` alone) and the reset's. */
    private class FailedMarkerReset(val g1: String, val g2: String)

    /**
     * a and e sync into g1; e then sends `fe` there, and a — never having received it — resets g1 to g2, whose marker for
     * g1 fails to be placed (as does every attempt at it while [failMarker] says so). Neither a nor e ever syncs again, so
     * the reset discarded `fe` for good: a confirmed reset, not a loss.
     */
    private suspend fun TestScope.resetWithFailedMarker(cloud: FakeCloudStorage, failMarker: (String) -> Boolean): FailedMarkerReset {
        val a = device("a", cloud)
        val e = device("e", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        e.syncOk()
        val g1 = generationOf(cloud)
        now += 1_000
        e.db.insertFeed("fe", now = 2)
        e.syncOk()
        cloud.createHook = { path, _ ->
            val name = path.substringAfterLast('/')
            if (StaleCloudFiles.markerGeneration(name) == g1 && failMarker(name)) cloud.queueCreateOf(name, Result.Err(CloudStorageException("HTTP 500")))
        }
        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g2 = generationOf(cloud)
        assertNotEquals(g1, g2)
        assertFalse(a.db.hasFeed("fe"), "a reset without having received fe")
        assertTrue(markersIn(cloud).none { StaleCloudFiles.markerGeneration(it) == g1 }, "a's marker for g1 failed: ${markersIn(cloud)}")
        return FailedMarkerReset(g1, g2)
    }

    /**
     * After a reset of g1 to g2 whose marker failed (its device never syncs again), c joins g2 — reading the pointer, which
     * names g1 as replaced — and places that reset's marker for g1. c then resets g2 to g3, its own attempt at g1's marker
     * failing. Past the settling hour, a device joining g3 does not take g1 up: the first reset's discard stands.
     */
    @Test
    fun aDeviceReadingAResetsPointerPlacesTheMarkerItsResetFailedToPlace() = slowTest {
        val cloud = FakeCloudStorage()
        var failing = true
        val r = resetWithFailedMarker(cloud) { failing }
        failing = false
        now += 60_000
        val c = device("c", cloud)
        c.syncOk()
        assertEquals(r.g2, c.generation())
        assertTrue(StaleCloudFiles.markerName(r.g1, r.g2) in cloud.names(), "c placed the reset's marker for g1: ${markersIn(cloud)}")

        // c's reset, which places the marker too before writing, fails to: the reset fails having written nothing.
        failing = true
        now += 60_000
        assertIs<Result.Err>(c.repo.resetCloudData())
        assertEquals(r.g2, generationOf(cloud), "the pointer still names g2")
        failing = false
        assertIs<Result.Ok<Unit>>(c.repo.resetCloudData())
        val g3 = generationOf(cloud)
        assertNotEquals(r.g2, g3)

        now += KS_ORPHAN_SETTLE_MS + 60_000
        val d = device("d", cloud)
        d.syncOk()
        assertEquals(g3, d.generation())
        assertFalse(d.db.hasFeed("fe"), "the generation the first reset discarded is not taken up")
        assertFalse(d.state(SYNC_STATE_KS_TRAILING_RECEIVE).orEmpty().contains(r.g1), "nor received from")
    }

    /**
     * After a reset of g1 to g2 whose marker failed (its device never syncs again), b — which has never read that pointer —
     * resets g2 to g3. Its reset reads the pointer it replaces, which names g1 as replaced, and places that reset's marker
     * first. Past the settling hour, a device joining g3 does not take g1 up.
     */
    @Test
    fun aResetPlacesTheMarkerThePointerItReplacesWasMissing() = slowTest {
        val cloud = FakeCloudStorage()
        var failing = true
        val r = resetWithFailedMarker(cloud) { failing }
        failing = false
        now += 60_000
        val b = device("b", cloud)
        assertIs<Result.Ok<Unit>>(b.repo.resetCloudData())
        val g3 = generationOf(cloud)
        assertNotEquals(r.g2, g3)
        assertTrue(StaleCloudFiles.markerName(r.g1, r.g2) in cloud.names(), "b's reset placed the marker for g1: ${markersIn(cloud)}")

        now += KS_ORPHAN_SETTLE_MS + 60_000
        val d = device("d", cloud)
        d.syncOk()
        assertEquals(g3, d.generation())
        assertFalse(d.db.hasFeed("fe"), "the generation the first reset discarded is not taken up")
        assertFalse(d.state(SYNC_STATE_KS_TRAILING_RECEIVE).orEmpty().contains(r.g1), "nor received from")
    }

    /**
     * After a reset of g1 to g2 whose marker failed (its device never syncs again), b resets g2 to g3: its reset places
     * g1's marker first and its pointer carries the discard on (`"discarded"`), though its `"replaced"` names only g2. A
     * device that never was in g1, whose listing lags behind that marker, does not take g1 up past the settling hour —
     * the pointer still records the discard — and the marker is not placed twice.
     */
    @Test
    fun aDiscardTwoResetsBackIsNotTakenUpWhileTheListingLagsBehindItsMarker() = slowTest {
        val cloud = FakeCloudStorage()
        var failing = true
        val r = resetWithFailedMarker(cloud) { failing }
        failing = false
        now += 60_000
        val b = device("b", cloud)
        assertIs<Result.Ok<Unit>>(b.repo.resetCloudData())
        val g3 = generationOf(cloud)
        assertNotEquals(r.g2, g3)
        val marker = StaleCloudFiles.markerName(r.g1, r.g2)
        assertTrue(marker in cloud.names(), "b's reset placed the marker for g1: ${markersIn(cloud)}")
        val pointer = (SyncPointer.parse(cloud.bytesOf(SYNC_POINTER_PATH)!!.decodeToString()) as Result.Ok).value
        assertEquals(SyncPointer.Replaced.Generation(r.g2), pointer.replaced)
        assertEquals(listOf(SyncPointer.Discard(r.g1, r.g2)), pointer.discarded, "the pointer carries the first reset's discard")

        cloud.listingHides = { it == marker }
        now += KS_ORPHAN_SETTLE_MS + 60_000
        val d = device("d", cloud)
        d.syncOk()
        now += 1_000
        d.syncOk()
        assertEquals(g3, d.generation())
        assertFalse(d.db.hasFeed("fe"), "the generation the first reset discarded is not taken up")
        assertFalse(d.state(SYNC_STATE_KS_TRAILING_RECEIVE).orEmpty().contains(r.g1), "nor received from")
        assertTrue(transportGenerations(cloud).contains(r.g1), "its files stay until their marker lets them go")
    }

    /**
     * Each reset carries every discard the pointer it replaces records: after resets g1→g2 (its marker failed), g2→g3 and
     * g3→g4, the pointer names g3 as replaced and lists both earlier discards; and a device that sees g1 unmarked — its
     * marker lost, as a storage may lose a write — places it again from that list, rather than taking g1 up.
     */
    @Test
    fun everyResetCarriesTheDiscardsOfThePointerItReplaces() = slowTest {
        val cloud = FakeCloudStorage()
        var failing = true
        val r = resetWithFailedMarker(cloud) { failing }
        failing = false
        val b = device("b", cloud)
        now += 60_000
        assertIs<Result.Ok<Unit>>(b.repo.resetCloudData())
        val g3 = generationOf(cloud)
        now += 60_000
        assertIs<Result.Ok<Unit>>(b.repo.resetCloudData())
        val g4 = generationOf(cloud)
        val pointer = (SyncPointer.parse(cloud.bytesOf(SYNC_POINTER_PATH)!!.decodeToString()) as Result.Ok).value
        assertEquals(g4, pointer.generation)
        assertEquals(SyncPointer.Replaced.Generation(g3), pointer.replaced)
        assertEquals(listOf(SyncPointer.Discard(r.g1, r.g2), SyncPointer.Discard(r.g2, g3)), pointer.discarded)

        val marker = StaleCloudFiles.markerName(r.g1, r.g2)
        cloud.files.remove(marker)
        now += KS_ORPHAN_SETTLE_MS + 60_000
        val d = device("d", cloud)
        d.syncOk()
        now += 1_000
        d.syncOk()
        assertEquals(g4, d.generation())
        assertTrue(marker in cloud.names(), "d placed the first reset's marker again from the pointer's list: ${markersIn(cloud)}")
        assertFalse(d.db.hasFeed("fe"), "the generation the first reset discarded is not taken up")
        assertFalse(d.state(SYNC_STATE_KS_TRAILING_RECEIVE).orEmpty().contains(r.g1), "nor received from")
    }

    /**
     * A pointer whose `"discarded"` list would pass [SYNC_POINTER_DISCARDED_TRIM_BYTES]: the next reset drops the oldest
     * entries whose marker a lookup by name finds, and only those, until the pointer fits — an entry whose marker is not
     * there survives, wherever it is in the list — and the pointer stays well under [SYNC_POINTER_MAX_BYTES].
     */
    @Test
    fun aResetTrimsOnlyConfirmedDiscardsOldestFirstOncePastTheThreshold() = slowTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.syncOk()
        val g = generationOf(cloud)
        val list = List(400) { SyncPointer.Discard(ids(), ids()) }
        val unconfirmed = setOf(3, 120)
        list.forEachIndexed { i, d ->
            if (i !in unconfirmed && i < 300) cloud.put(StaleCloudFiles.markerName(d.generation, d.replacedBy), ByteArray(0))
        }
        cloud.put(SYNC_POINTER_PATH, SyncPointer.encode(g, replaced = SyncPointer.Replaced.Unknown, discarded = list).encodeToByteArray())
        assertTrue(cloud.bytesOf(SYNC_POINTER_PATH)!!.size > SYNC_POINTER_DISCARDED_TRIM_BYTES, "past the threshold")

        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val bytes = cloud.bytesOf(SYNC_POINTER_PATH)!!
        val pointer = (SyncPointer.parse(bytes.decodeToString()) as Result.Ok).value
        assertNotEquals(g, pointer.generation)
        assertTrue(bytes.size <= SYNC_POINTER_DISCARDED_TRIM_BYTES, "trimmed to the threshold: ${bytes.size}")
        assertTrue(bytes.size < SYNC_POINTER_MAX_BYTES)
        val kept = pointer.discarded
        assertTrue(unconfirmed.all { list[it] in kept }, "every unconfirmed entry survives")
        val dropped = list.filterNot { it in kept }
        assertTrue(dropped.isNotEmpty())
        assertTrue(dropped.all { list.indexOf(it) !in unconfirmed && list.indexOf(it) < 300 }, "only confirmed entries are dropped")
        val confirmedInOrder = list.filterIndexed { i, _ -> i !in unconfirmed && i < 300 }
        assertEquals(confirmedInOrder.take(dropped.size), dropped, "the oldest confirmed entries go first")
        assertEquals(list.filter { it in kept }, kept, "the rest keep their order")
        assertTrue(list.takeLast(100).all { it in kept }, "nothing unconfirmed (no marker) is dropped")
    }

    /**
     * With no entry's marker confirmed, nothing is dropped while the pointer stays under [SYNC_POINTER_MAX_BYTES]: the
     * list is kept whole, past the threshold, and no marker is placed for it.
     */
    @Test
    fun aResetKeepsEveryUnconfirmedDiscardEvenPastTheThreshold() = slowTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.syncOk()
        val g = generationOf(cloud)
        val list = List(400) { SyncPointer.Discard(ids(), ids()) }
        cloud.put(SYNC_POINTER_PATH, SyncPointer.encode(g, replaced = SyncPointer.Replaced.Unknown, discarded = list).encodeToByteArray())

        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val bytes = cloud.bytesOf(SYNC_POINTER_PATH)!!
        val pointer = (SyncPointer.parse(bytes.decodeToString()) as Result.Ok).value
        assertEquals(list, pointer.discarded, "kept whole")
        assertTrue(list.none { StaleCloudFiles.markerName(it.generation, it.replacedBy) in cloud.names() }, "no marker placed")
        assertTrue(bytes.size > SYNC_POINTER_DISCARDED_TRIM_BYTES)
        assertTrue(bytes.size < SYNC_POINTER_MAX_BYTES)
        val b = device("b", cloud)
        b.syncOk()
        assertEquals(pointer.generation, b.generation(), "the pointer still reads")
    }

    /**
     * Seeds [cloud]'s pointer (naming its current generation, with `"replaced"` naming a fresh generation) with as many
     * discards as fit under [SYNC_POINTER_MAX_BYTES], none with a marker — so a reset carrying them on, plus the replaced
     * pair, passes the cap. That pair's marker, which the reset places before writing, is hidden from lookups by name (a
     * lagging lookup answering "absent"), so no entry is confirmed and the cap is passed with every entry unconfirmed.
     * Returns the seeded list, [first] (when given) its oldest entry.
     */
    private fun seedPointerAtTheCap(cloud: FakeCloudStorage, first: SyncPointer.Discard? = null): List<SyncPointer.Discard> {
        val g = generationOf(cloud)
        val x = ids()
        val list = mutableListOf<SyncPointer.Discard>().apply { first?.let(::add) }
        fun encoded(l: List<SyncPointer.Discard>) = SyncPointer.encode(g, replaced = SyncPointer.Replaced.Generation(x), discarded = l)
        while (true) {
            val next = list + SyncPointer.Discard(ids(), ids())
            if (encoded(next).encodeToByteArray().size > SYNC_POINTER_MAX_BYTES) break
            list += next.last()
        }
        cloud.put(SYNC_POINTER_PATH, encoded(list).encodeToByteArray())
        val hidden = StaleCloudFiles.markerName(x, g)
        cloud.metadataHook = { path -> if (path.endsWith(hidden)) cloud.queueMetadata(Result.Ok(null)) }
        val carried = SyncPointer.discardsToCarry(g, SyncPointer.Replaced.Generation(x), list)
        assertTrue(SyncPointer.encode(ids(), replaced = SyncPointer.Replaced.Generation(g), discarded = carried).encodeToByteArray().size > SYNC_POINTER_MAX_BYTES)
        return list
    }

    /**
     * A reset whose pointer, carrying every discard on, would pass [SYNC_POINTER_MAX_BYTES] with no entry's marker in
     * place: after the confirmed pass finds none, the oldest entries are retired — each pair's marker placed — and
     * dropped, oldest first, until the pointer fits under the cap. No pointer past the cap is ever written.
     */
    @Test
    fun aResetPastTheCapRetiresTheOldestUnconfirmedDiscardsUntilThePointerFits() = slowTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.syncOk()
        val list = seedPointerAtTheCap(cloud)
        assertTrue(list.size > 500, "${list.size}")
        assertTrue(list.none { StaleCloudFiles.markerName(it.generation, it.replacedBy) in cloud.names() })

        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val bytes = cloud.bytesOf(SYNC_POINTER_PATH)!!
        assertTrue(bytes.size <= SYNC_POINTER_MAX_BYTES, "at or under the cap: ${bytes.size}")
        val kept = (SyncPointer.parse(bytes.decodeToString()) as Result.Ok).value.discarded
        val dropped = list.filterNot { it in kept }
        assertTrue(dropped.isNotEmpty(), "entries were dropped")
        assertEquals(list.take(dropped.size), dropped, "oldest first")
        assertEquals(list.drop(dropped.size), kept.take(list.size - dropped.size), "the rest kept, in order")
        for (d in dropped) {
            assertTrue(StaleCloudFiles.markerName(d.generation, d.replacedBy) in cloud.names(), "a dropped entry's marker is placed: $d")
        }
        for (d in list.drop(dropped.size)) {
            assertFalse(StaleCloudFiles.markerName(d.generation, d.replacedBy) in cloud.names(), "a kept entry is left unmarked: $d")
        }
        val b = device("b", cloud)
        b.syncOk()
        assertEquals((SyncPointer.parse(bytes.decodeToString()) as Result.Ok).value.generation, b.generation(), "the pointer reads")
    }

    /**
     * A failure while trimming — a marker that cannot be placed, or a lookup by name that fails — is never taken as an
     * absence: the reset fails without writing the pointer, which keeps every entry, and the next reset succeeds.
     */
    @Test
    fun aFailureWhileTrimmingFailsThePointerWriteAndKeepsEveryEntry() = slowTest {
        for (failure in listOf("placement", "lookup")) {
            val cloud = FakeCloudStorage()
            val a = device("a-$failure", cloud)
            a.syncOk()
            val list = seedPointerAtTheCap(cloud)
            val oldest = StaleCloudFiles.markerName(list[0].generation, list[0].replacedBy)
            if (failure == "placement") {
                cloud.queueCreateOf(oldest, Result.Err(CloudStorageException("HTTP 500")))
            } else {
                val hideNewest = checkNotNull(cloud.metadataHook)
                var failed = false
                cloud.metadataHook = { path ->
                    hideNewest(path)
                    if (!failed && path.endsWith(oldest)) {
                        failed = true
                        cloud.queueMetadata(Result.Err(CloudStorageException("HTTP 500")))
                    }
                }
            }
            val before = cloud.bytesOf(SYNC_POINTER_PATH)!!.copyOf()

            now += 60_000
            val err = assertIs<Result.Err>(a.repo.resetCloudData(), "$failure: the reset fails")
            assertIs<CloudStorageException>(err.exception, "$failure: a transient failure, not unusable data: ${err.exception}")
            assertTrue(before.contentEquals(cloud.bytesOf(SYNC_POINTER_PATH)!!), "$failure: the pointer is not written")
            assertEquals(list, (SyncPointer.parse(before.decodeToString()) as Result.Ok).value.discarded)
            assertFalse(oldest in cloud.names(), "$failure: no marker of the oldest entry")

            // The lookup has caught up meanwhile.
            cloud.metadataHook = null
            now += 60_000
            val again = a.repo.resetCloudData()
            assertIs<Result.Ok<Unit>>(again, "$failure: the next reset succeeds: $again")
            val bytes = cloud.bytesOf(SYNC_POINTER_PATH)!!
            assertTrue(bytes.size <= SYNC_POINTER_MAX_BYTES)
            val kept = (SyncPointer.parse(bytes.decodeToString()) as Result.Ok).value.discarded
            for (d in list.filterNot { it in kept }) {
                assertTrue(StaleCloudFiles.markerName(d.generation, d.replacedBy) in cloud.names(), "$failure: a dropped entry has its marker: $d")
            }
        }
    }

    /**
     * The carried list names the pointer's own generation P as discarded (`Discard(P, Y)`, unmarked — an earlier build's
     * or a hand's doing) as its oldest entry, and the reset's pointer would pass the cap. The retire pass skips P — the
     * generation the pointer being replaced names — and retires the next entry instead; so when the pointer write then
     * fails, the live pointer still names an unmarked P, and no device takes the self-repair path for it.
     */
    @Test
    fun theRetirePassNeverMarksTheGenerationThePointerBeingReplacedNames() = slowTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.syncOk()
        val p = generationOf(cloud)
        val list = seedPointerAtTheCap(cloud, first = SyncPointer.Discard(p, ids()))
        assertEquals(p, list[0].generation)
        cloud.queueUpload(Result.Err(CloudStorageException("HTTP 503")))

        now += 60_000
        val err = assertIs<Result.Err>(a.repo.resetCloudData(), "the pointer write fails")
        assertIs<CloudStorageException>(err.exception, "a transient failure, not unusable data: ${err.exception}")
        assertEquals(p, generationOf(cloud), "the live pointer still names P")
        assertTrue(cloud.names().none { StaleCloudFiles.markerGeneration(it) == p }, "no marker of P: ${markersIn(cloud)}")
        assertTrue(StaleCloudFiles.markerName(list[1].generation, list[1].replacedBy) in cloud.names(), "the next entry was retired instead")

        cloud.metadataHook = null
        val b = device("b", cloud)
        now += 1_000
        b.syncOk()
        now += 1_000
        a.syncOk()
        assertEquals(p, generationOf(cloud), "no device repaired P")
        assertEquals(p, b.generation())
        assertTrue(cloud.names().none { StaleCloudFiles.markerGeneration(it) == p }, "${markersIn(cloud)}")
    }

    /** The generations [cloud] holds transport files of. */
    private fun transportGenerations(cloud: FakeCloudStorage): Set<String> = cloud.transportNames().mapTo(mutableSetOf()) { it.generation }

    /**
     * Past the settling hour, a device joining [current] does not take [discarded] up: the reset that discarded it stands.
     */
    private suspend fun TestScope.assertDiscardStands(cloud: FakeCloudStorage, discarded: String, current: String) {
        now += KS_ORPHAN_SETTLE_MS + 60_000
        val d = device("d", cloud)
        d.syncOk()
        assertEquals(current, d.generation())
        assertFalse(d.db.hasFeed("fe"), "the generation the first reset discarded is not taken up")
        assertFalse(d.state(SYNC_STATE_KS_TRAILING_RECEIVE).orEmpty().contains(discarded), "nor received from")
    }

    /**
     * After a reset of g1 to g2 whose marker failed (its device never syncs again), b resets g2 while g1's marker still
     * cannot be placed. The pointer it replaces is the only record of the first reset's discard, so b's reset fails before
     * writing anything — no new generation, the pointer still naming g2 — rather than dropping it; once the marker can be
     * placed, b's reset places it and goes on, and the first reset's discard stands.
     */
    @Test
    fun aResetWhoseMarkerForTheDiscardOfThePointerItReplacesFailsWritesNothing() = slowTest {
        val cloud = FakeCloudStorage()
        var failing = true
        val r = resetWithFailedMarker(cloud) { failing }
        now += 60_000
        val b = device("b", cloud)
        val before = transportGenerations(cloud)
        assertIs<Result.Err>(b.repo.resetCloudData())
        assertEquals(r.g2, generationOf(cloud), "the pointer still names g2")
        assertEquals(before, transportGenerations(cloud), "no new generation was uploaded")
        assertTrue(markersIn(cloud).none { StaleCloudFiles.markerGeneration(it) == r.g1 }, "${markersIn(cloud)}")

        failing = false
        now += 60_000
        assertIs<Result.Ok<Unit>>(b.repo.resetCloudData())
        val g3 = generationOf(cloud)
        assertNotEquals(r.g2, g3)
        assertTrue(StaleCloudFiles.markerName(r.g1, r.g2) in cloud.names(), "b's reset placed the marker for g1: ${markersIn(cloud)}")
        assertDiscardStands(cloud, r.g1, g3)
    }

    /**
     * After a reset of g1 to g2 whose marker failed (its device never syncs again), b resets g2 while the pointer's
     * download fails (a transient failure, not an unusable pointer). b cannot tell whether that pointer records a discard,
     * so its reset fails before writing anything rather than replacing it unread; the next attempt reads it, places g1's
     * marker and goes on, and the first reset's discard stands.
     */
    @Test
    fun aResetThatCannotReadThePointerItReplacesWritesNothing() = slowTest {
        val cloud = FakeCloudStorage()
        var failing = true
        val r = resetWithFailedMarker(cloud) { failing }
        failing = false
        now += 60_000
        val b = device("b", cloud)
        val before = transportGenerations(cloud)
        cloud.downloadHook = { name ->
            if (name == SYNC_POINTER_PATH.substringAfterLast('/')) cloud.queueDownload(Result.Err(CloudStorageException("HTTP 500")))
        }
        assertIs<Result.Err>(b.repo.resetCloudData())
        cloud.downloadHook = null
        assertEquals(r.g2, generationOf(cloud), "the pointer still names g2")
        assertEquals(before, transportGenerations(cloud), "no new generation was uploaded")

        now += 60_000
        assertIs<Result.Ok<Unit>>(b.repo.resetCloudData())
        val g3 = generationOf(cloud)
        assertNotEquals(r.g2, g3)
        assertTrue(StaleCloudFiles.markerName(r.g1, r.g2) in cloud.names(), "b's reset placed the marker for g1: ${markersIn(cloud)}")
        assertDiscardStands(cloud, r.g1, g3)
    }

    /**
     * After a reset of g1 to g2 whose marker failed (its device never syncs again), c joins g2 while g1's marker still
     * cannot be placed; g2 is then marked retired, so c's next sync self-repairs it, writing a pointer that names no
     * replaced generation. While g1's marker cannot be placed that sync fails before replacing the pointer; once it can,
     * the self-repair places it and goes on, and the first reset's discard stands.
     */
    @Test
    fun aSelfRepairKeepsTheDiscardOfThePointerItReplaces() = slowTest {
        val cloud = FakeCloudStorage()
        var failing = true
        val r = resetWithFailedMarker(cloud) { failing }
        now += 60_000
        val c = device("c", cloud)
        c.syncOk()
        assertEquals(r.g2, c.generation())
        assertTrue(markersIn(cloud).none { StaleCloudFiles.markerGeneration(it) == r.g1 }, "${markersIn(cloud)}")

        cloud.put(StaleCloudFiles.markerName(r.g2), ByteArray(0))
        now += 60_000
        val before = transportGenerations(cloud)
        assertIs<Result.Err>(c.repo.sync())
        assertEquals(r.g2, generationOf(cloud), "the pointer still names g2")
        assertEquals(before, transportGenerations(cloud), "no new generation was uploaded")

        failing = false
        now += 60_000
        c.syncOk()
        val g3 = generationOf(cloud)
        assertNotEquals(r.g2, g3)
        assertEquals(g3, c.generation())
        assertTrue(StaleCloudFiles.markerName(r.g1, r.g2) in cloud.names(), "the self-repair placed the marker for g1: ${markersIn(cloud)}")
        val pointer = (SyncPointer.parse(cloud.bytesOf(SYNC_POINTER_PATH)!!.decodeToString()) as Result.Ok).value
        assertEquals(SyncPointer.Replaced.Unknown, pointer.replaced)
        assertEquals(listOf(SyncPointer.Discard(r.g1, r.g2)), pointer.discarded, "the self-repair's pointer carries the discard on")
        assertDiscardStands(cloud, r.g1, g3)
    }
}
