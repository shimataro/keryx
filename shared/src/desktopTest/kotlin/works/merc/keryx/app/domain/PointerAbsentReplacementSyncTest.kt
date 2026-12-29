package works.merc.keryx.app.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.AppNotificationAction
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KS_STALE_GENERATION_GRACE_MS
import works.merc.keryx.app.core.NetworkCondition
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_FORMAT
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_ATTEMPT
import works.merc.keryx.app.core.SYNC_STATE_KS_DEVICE_ID
import works.merc.keryx.app.core.SYNC_STATE_KS_LAST_SEQ
import works.merc.keryx.app.core.SYNC_STATE_KS_POINTER_PENDING
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_LOST
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_PENDING
import works.merc.keryx.app.core.SYNC_STATE_KS_TRAILING_RECEIVE
import works.merc.keryx.app.core.SyncFileNames
import works.merc.keryx.app.data.cloud.CloudFileEntry
import works.merc.keryx.app.insertFeed

/**
 * Step 1 of "Sync Flow" in `docs/sync-architecture.md` when no pointer is in the cloud and this device has already
 * sent into its own generation: the device never points at that generation again but marks it as lost and creates a
 * new one as a first device does ("Never pointed at again" under "Stale Generations and Archives") — and a pointer that only Google Drive's name
 * lookup misses is read through its revision rather than taken as absent.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class PointerAbsentReplacementSyncTest : StaleCloudFilesSyncTestBase() {

    private val pointerName = SYNC_POINTER_PATH.removePrefix("/")

    /**
     * a and b share a generation, each with a feed of its own; a's automatic syncs follow [net] (unrestricted unless a
     * test changes it). Returns them and the generation.
     */
    private suspend fun TestScope.twoDevicesInOneGeneration(
        cloud: FakeCloudStorage,
        aHook: suspend (SyncHookPoint, String) -> Unit = { _, _ -> },
        net: Net = Net(),
    ): Triple<SyncDevice, SyncDevice, String> {
        val a = device("a", cloud, automaticSyncScopeFlow = net.flow, hook = aHook)
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        return Triple(a, b, generationOf(cloud))
    }

    /**
     * Only the pointer is removed from outside the app; the generation itself is sound. a replaces it all the same
     * (nothing tells the two cases apart), marking it as lost; b rejoins with a full send that carries a change it
     * had not sent yet, and both devices end with everything.
     */
    @Test
    fun aPointerRemovedFromASoundGenerationIsReplacedAndEveryDeviceConverges() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        b.db.insertFeed("fbUnsent", now = 3)
        cloud.files.remove(pointerName)

        now += 60_000
        a.syncOk()
        val g2 = generationOf(cloud)
        assertNotEquals(g1, g2, "replaced by a new generation")
        assertEquals(g2, a.generation())
        assertTrue(markersIn(cloud).isEmpty(), "no retirement marker: ${markersIn(cloud)}")
        assertTrue(retiredByReceipt(cloud, g1), "g1 is retired by a receipt: ${cloud.names()}")
        assertTrue(transportsOf(cloud, g2).any { TransportFileName.parse(it)?.kind == TransportFileKind.BASE })
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
        assertEquals(cloud.files.getValue(pointerName).rev, a.pointerRev())

        now += 60_000
        b.syncOk()
        assertEquals(g2, b.generation(), "b rejoined the new generation")
        a.syncOk()
        val expected = setOf("fa", "fb", "fbUnsent")
        assertEquals(expected, feedIds(a))
        assertEquals(expected, feedIds(b))

        val writes = cloud.written.size
        a.syncOk()
        b.syncOk()
        assertEquals(writes, cloud.written.size, "quiet afterwards")
        assertEquals(g2, generationOf(cloud))
    }

    /**
     * b sends a change into g1 and then never syncs again; the pointer is removed. a receives b's delta from g1 before
     * leaving it, so the change is in a and in the base of a's new generation — and stays there once g1's files are
     * deleted 30 days later, where a device joining the new generation finds it.
     */
    @Test
    fun aChangeOnlyTheLeftGenerationHoldsIsReceivedBeforeTheReplacementAndOutlivesIt() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        b.db.insertFeed("fbLast", now = 3)
        b.syncOk()
        cloud.files.remove(pointerName)

        now += 60_000
        a.syncOk()
        val g2 = generationOf(cloud)
        assertNotEquals(g1, g2, "replaced by a new generation")
        assertTrue(a.db.hasFeed("fbLast"), "a received b's last change from g1 before leaving it")
        assertEquals(setOf("fa", "fb", "fbLast"), feedIds(a))

        now += KS_STALE_GENERATION_GRACE_MS + 60_000
        // The sync in which g1's files may go ends a's receiving from g1 ("Receiving afterwards"); the next deletes them.
        a.syncOk()
        a.syncOk()
        assertTrue(transportsOf(cloud, g1).isEmpty(), "g1's files are gone: ${transportsOf(cloud, g1)}")
        assertTrue(a.db.hasFeed("fbLast"), "still in a after g1's files went")
        val c = device("c", cloud)
        c.syncOk()
        assertEquals(g2, c.generation())
        assertEquals(setOf("fa", "fb", "fbLast"), feedIds(c), "the new generation carries b's change")
    }

    /**
     * g1's files are partly gone when a leaves it: every base, and b's delta just before its last one. The receive does
     * not wait for them: it merges what is there (b's last change) and the replacement goes on.
     */
    @Test
    fun aLeftGenerationWhoseFilesArePartlyGoneIsStillReceivedFromAndReplaced() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        b.db.insertFeed("fbMissing", now = 3)
        b.syncOk()
        b.db.insertFeed("fbLast", now = 4)
        b.syncOk()
        val bDevice = checkNotNull(b.state(SYNC_STATE_KS_DEVICE_ID))
        val bDeltas = cloud.transportNames().filter { it.generation == g1 && it.device == bDevice && it.kind == TransportFileKind.DELTA }
        val missing = bDeltas.sortedBy { it.number }.dropLast(1).last()
        cloud.files.remove(missing.fileName)
        cloud.transportNames().filter { it.generation == g1 && it.kind == TransportFileKind.BASE }.forEach { cloud.files.remove(it.fileName) }
        cloud.files.remove(pointerName)

        now += 60_000
        a.syncOk()
        val g2 = generationOf(cloud)
        assertNotEquals(g1, g2, "replaced by a new generation")
        assertEquals(g2, a.generation())
        assertTrue(a.db.hasFeed("fbLast"), "b's last change was merged past the gap")
        assertFalse(a.db.hasFeed("fbMissing"), "the deleted delta's change is not there to merge")
        assertTrue(retiredByReceipt(cloud, g1), "g1 is retired by its receipt: ${cloud.names()}")
    }

    /**
     * The receive from g1 fails (a download error): the sync fails with it and nothing is replaced — no new
     * generation, no marker, no record — so no change only g1 holds is left behind. The next sync receives and replaces.
     */
    @Test
    fun aFailedReceiveFromTheLeftGenerationReplacesNothing() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        b.db.insertFeed("fbLast", now = 3)
        b.syncOk()
        cloud.files.remove(pointerName)
        val namesBefore = cloud.names()
        cloud.queueDownload(Result.Err(CloudStorageException("simulated download failure")))

        now += 60_000
        val failed = assertIs<Result.Err>(a.repo.sync(), "the receive failed")
        assertIs<CloudStorageException>(failed.exception, "the injected download failure")
        assertEquals(namesBefore, cloud.names(), "nothing written to the cloud")
        assertEquals(g1, a.generation(), "a stays in g1")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))
        assertFalse(a.db.hasFeed("fbLast"))

        now += 60_000
        a.syncOk()
        assertNotEquals(g1, generationOf(cloud))
        assertTrue(a.db.hasFeed("fbLast"))
    }

    /**
     * The replacement's full send fails after a has left g1 for a new generation. g1's marker waits for a send to carry
     * what a received from it, so none is placed, and g1 stays recorded as lost; a's next sync leaves the generation its
     * failed attempt created for another one, whose pointer it creates, and places g1's marker once its send has gone
     * out; b rejoins and both converge.
     */
    @Test
    fun aReplacementWhoseFullSendFailsStillGetsTheLeftGenerationMarked() = runTest {
        val cloud = FakeCloudStorage()
        var failUpload = false
        val (a, b, g1) = twoDevicesInOneGeneration(cloud, aHook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_SEND_UPLOAD && failUpload) {
                failUpload = false
                cloud.queueCreate(Result.Err(CloudStorageException("simulated upload failure")))
            }
        })
        cloud.files.remove(pointerName)
        failUpload = true

        now += 60_000
        val failed = assertIs<Result.Err>(a.repo.sync(), "the full send failed")
        assertIs<CloudStorageException>(failed.exception, "the injected upload failure, a storage failure")
        assertFalse(pointerName in cloud.names(), "no pointer was created")
        assertTrue(markersIn(cloud).isEmpty(), "g1's marker waits for a send: ${markersIn(cloud)}")
        val attempted = a.generation()
        assertNotEquals(g1, attempted, "a had joined a new generation")
        assertEquals(g1, a.state(SYNC_STATE_KS_RETIRE_LOST), "g1 stays recorded, so a later sync marks it")

        now += 60_000
        a.syncOk()
        val g2 = generationOf(cloud)
        assertTrue(g2 != g1 && g2 != attempted, "a new generation: $g2")
        assertEquals(g2, a.generation())
        assertTrue(retiredByReceipt(cloud, g1), "g1 is retired by its receipt: ${cloud.names()}")

        b.syncOk()
        assertEquals(g2, b.generation(), "b rejoined the new generation")
        a.syncOk()
        assertEquals(setOf("fa", "fb"), feedIds(a))
        assertEquals(setOf("fa", "fb"), feedIds(b))
        a.syncOk()
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST), "every lost generation is marked and forgotten")
    }

    /**
     * A first device stops after sending into its generation and before creating the pointer ([crashAt]: its base
     * uploaded but not committed, `ks_attempt` left; or committed, seq 1). Its next sync does not resume into that
     * generation but makes a new one, uploading its base again, and marks the one it left as lost.
     */
    private suspend fun TestScope.firstDeviceInterruptedBeforeItsPointer(crashAt: SyncHookPoint) {
        val cloud = FakeCloudStorage()
        var crash = true
        val a = device("a", cloud, hook = { point, _ ->
            if (point == crashAt && crash) {
                crash = false
                throw SimulatedCrash()
            }
        })
        a.db.insertFeed("fa", now = 1)
        assertFailsWith<SimulatedCrash> { a.repo.sync() }
        val own = a.generation()
        assertFalse(pointerName in cloud.names())
        assertTrue(a.state(SYNC_STATE_KS_ATTEMPT) != null || checkNotNull(a.state(SYNC_STATE_KS_LAST_SEQ)).toLong() >= 1, "a sent into $own")
        a.restart()

        now += 60_000
        a.syncOk()
        val fresh = generationOf(cloud)
        assertNotEquals(own, fresh, "a new generation, not the interrupted one")
        assertEquals(fresh, a.generation())
        assertTrue(markersIn(cloud).isEmpty(), "no retirement marker: ${markersIn(cloud)}")
        assertTrue(retiredByReceipt(cloud, own), "the interrupted one is retired by its receipt: ${cloud.names()}")
        assertTrue(transportsOf(cloud, fresh).any { TransportFileName.parse(it)?.kind == TransportFileKind.BASE })

        val b = device("b", cloud)
        b.syncOk()
        assertEquals(fresh, b.generation())
        assertTrue(b.db.hasFeed("fa"))
    }

    @Test
    fun aFirstDeviceStoppedAfterItsBaseUploadReplacesItsGeneration() = runTest {
        firstDeviceInterruptedBeforeItsPointer(SyncHookPoint.AFTER_SEND_UPLOAD)
    }

    @Test
    fun aFirstDeviceStoppedAfterItsBaseCommitReplacesItsGeneration() = runTest {
        firstDeviceInterruptedBeforeItsPointer(SyncHookPoint.AFTER_SEND_COMMIT)
    }

    /**
     * a and b both find no pointer and replace their shared generation at once: b's whole sync runs inside a's
     * [SyncHookPoint.BEFORE_POINTER_CREATE], so b creates the pointer first. a's create then conflicts: a marks the
     * generation it made as lost, keeps no pending retirement, and its next attempt joins b's.
     */
    @Test
    fun concurrentReplacementsSettleOnOneWinner() = runTest {
        val cloud = FakeCloudStorage()
        var inside: (suspend () -> Unit)? = null
        val (a, b, g1) = twoDevicesInOneGeneration(cloud, aHook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_POINTER_CREATE) inside?.let { inside = null; it() }
        })
        cloud.files.remove(pointerName)
        var lost: String? = null
        var winner: String? = null
        inside = {
            lost = a.generation()
            b.syncOk()
            winner = generationOf(cloud)
        }

        now += 60_000
        a.syncOk()
        assertNull(inside, "b synced inside a's replacement")
        val lostGeneration = checkNotNull(lost)
        val winning = checkNotNull(winner)
        assertTrue(winning != g1 && winning != lostGeneration, "b replaced g1 with its own generation")
        assertEquals(winning, generationOf(cloud))
        assertEquals(winning, a.generation(), "a joined the winner's generation")
        assertEquals(winning, b.generation())
        val markers = markersIn(cloud)
        assertEquals(setOf(StaleCloudFiles.markerName(lostGeneration)), markers, "only the lost write's marker")
        assertTrue(retiredByReceipt(cloud, g1), "g1, left after receiving from it, is retired by a receipt: ${cloud.names()}")
        assertTrue(retiredByReceipt(cloud, lostGeneration), "and so is the generation a left after losing: ${cloud.names()}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
        // Both were left after receiving from them, so both leave the record once their receipts are placed.
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST), "forgotten once the receipts are placed")

        b.syncOk()
        a.syncOk()
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))
        b.syncOk()
        assertEquals(winning, generationOf(cloud), "no ping-pong")
        assertEquals(setOf("fa", "fb"), feedIds(a))
        assertEquals(setOf("fa", "fb"), feedIds(b))
    }

    /**
     * The replacement is a full send, so an automatic sync on a metered network ("changes only") stops before it and
     * changes nothing in the cloud or in a's generation. Once the network allows it, the replacement runs.
     */
    @Test
    fun anAutomaticSyncThatMayNotMakeABulkTransferDefersTheReplacement() = runTest {
        val cloud = FakeCloudStorage()
        val net = Net()
        val (a, _, g1) = twoDevicesInOneGeneration(cloud, net = net)
        cloud.files.remove(pointerName)
        net.set(METERED)

        now += 60_000
        val namesBefore = cloud.names()
        val writtenBefore = cloud.written.size
        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))
        assertTrue(a.repo.syncDeferredForNetwork.value, "deferred")
        assertEquals(writtenBefore, cloud.written.size, "nothing written: ${cloud.written.drop(writtenBefore)}")
        assertEquals(namesBefore, cloud.names())
        assertEquals(g1, a.generation(), "a stays in its generation")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))

        net.set(NetworkCondition.UNRESTRICTED)
        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))
        val fresh = generationOf(cloud)
        assertNotEquals(g1, fresh, "replaced once the network allows it")
        assertTrue(retiredByReceipt(cloud, g1), "g1 is retired by its receipt: ${cloud.names()}")
        assertFalse(a.repo.syncDeferredForNetwork.value)
    }

    /**
     * Google Drive's name lookup misses the pointer once (its listing lag, forced through the metadata queue), but
     * the pointer is still there at the revision a knows: a reads it through that revision and syncs as usual,
     * replacing nothing.
     */
    @Test
    fun aPointerTheNameLookupMissesIsNotTakenAsAbsent() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        b.db.insertFeed("fbNew", now = 3)
        b.syncOk()
        hidePointerFromTheNextNameLookup(cloud)

        now += 60_000
        val listedBefore = cloud.metadataListedCount
        a.syncOk()
        assertEquals(listedBefore + 1, cloud.metadataListedCount, "the absence was checked through the revision")
        assertEquals(g1, generationOf(cloud), "the pointer is untouched")
        assertEquals(g1, a.generation())
        assertEquals(setOf(g1), cloud.transportNames().map { it.generation }.toSet(), "no new generation")
        assertTrue(markersIn(cloud).isEmpty())
        assertTrue(a.db.hasFeed("fbNew"), "a received as usual")
    }

    /**
     * The name lookup misses the pointer and confirming its absence through the known revision fails too: the sync
     * fails with that error rather than taking the pointer as absent, so nothing is replaced — no base uploaded, no
     * marker, a still in g1 — and the next sync, finding the pointer, goes on as usual.
     */
    @Test
    fun aFailedAbsenceCheckReplacesNothing() = runTest {
        val cloud = FakeCloudStorage()
        val (a, _, g1) = twoDevicesInOneGeneration(cloud)
        hidePointerFromTheNextNameLookup(cloud)
        cloud.queueMetadataListed(Result.Err(CloudStorageException("simulated lookup failure")))

        now += 60_000
        val writtenBefore = cloud.written.size
        val result = a.repo.sync()
        val failed = assertIs<Result.Err>(result, "the failed check is the sync's error")
        assertIs<CloudStorageException>(failed.exception, "the injected lookup failure")
        assertEquals(writtenBefore, cloud.written.size, "nothing uploaded: ${cloud.written.drop(writtenBefore)}")
        assertEquals(g1, generationOf(cloud), "the pointer is untouched")
        assertEquals(g1, a.generation(), "a stays in g1")
        assertTrue(markersIn(cloud).isEmpty())
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))

        now += 60_000
        a.syncOk()
        assertEquals(g1, generationOf(cloud))
        assertEquals(g1, a.generation())
    }

    /**
     * The same lag hiding a pointer that another device's reset has since rewritten: read through the revision a
     * knew, the pointer names the reset's generation, which a joins.
     */
    @Test
    fun aRewrittenPointerTheNameLookupMissesIsReadAndJoined() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        now += 60_000
        assertIs<Result.Ok<Unit>>(b.repo.resetCloudData())
        val g2 = generationOf(cloud)
        hidePointerFromTheNextNameLookup(cloud)

        now += 60_000
        a.syncOk()
        assertEquals(g2, generationOf(cloud), "the pointer is untouched")
        assertEquals(g2, a.generation(), "a joined the reset's generation")
        assertEquals(setOf(StaleCloudFiles.markerName(g1, g2)), markersIn(cloud), "only the reset's marker")
        b.syncOk()
        a.syncOk()
        assertEquals(setOf("fa", "fb"), feedIds(a))
        assertEquals(setOf("fa", "fb"), feedIds(b))
    }

    /** Whether [cloud]'s pointer carries `"created":true` (created where none was in place). */
    private fun pointerCreated(cloud: FakeCloudStorage): Boolean =
        (SyncPointer.parse(checkNotNull(cloud.bytesOf(SYNC_POINTER_PATH)).decodeToString()) as Result.Ok).value.created

    /** What [cloud]'s pointer says in `"replaced"`. */
    private fun pointerReplaced(cloud: FakeCloudStorage): SyncPointer.Replaced =
        (SyncPointer.parse(checkNotNull(cloud.bytesOf(SYNC_POINTER_PATH)).decodeToString()) as Result.Ok).value.replaced

    /**
     * a and d share g1, and p joins it with its full send deferred (the network turns metered during the join's base
     * download, under "Changes only"), so p has sent nothing there (`ks_last_seq = 0`). d sends a change and never
     * syncs again; the pointer is removed. p, the first to sync, still receives d's change from g1 before leaving it,
     * marks g1 as lost and creates the new generation, whose pointer says it was created; a rejoins and a device
     * joining later finds d's change.
     */
    @Test
    fun aDeviceThatHasNotSentIntoItsGenerationStillReceivesFromItBeforeReplacingIt() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        val d = device("d", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        d.db.insertFeed("fd", now = 2)
        d.syncOk()
        val g1 = generationOf(cloud)
        val net = Net()
        val p = device("p", cloud, automaticSyncScopeFlow = net.flow)
        cloud.downloadHook = { name -> if (name.startsWith("ks-$g1-")) net.set(METERED) }
        assertIs<Result.Ok<Unit>>(p.repo.sync(SyncTrigger.AUTOMATIC))
        cloud.downloadHook = null
        assertTrue(p.repo.syncDeferredForNetwork.value, "p's full send waits for the network")
        assertEquals(g1, p.generation())
        assertEquals("0", p.state(SYNC_STATE_KS_LAST_SEQ), "p has sent nothing into g1")
        assertNull(p.state(SYNC_STATE_KS_ATTEMPT))

        d.db.insertFeed("fdLast", now = 3)
        d.syncOk()
        cloud.files.remove(pointerName)

        now += 60_000
        p.syncOk()
        val g2 = generationOf(cloud)
        assertNotEquals(g1, g2, "replaced by a new generation")
        assertEquals(g2, p.generation())
        assertTrue(pointerCreated(cloud), "the replacement's pointer says it was created")
        assertTrue(p.db.hasFeed("fdLast"), "p received d's last change from g1 before leaving it")
        assertTrue(markersIn(cloud).isEmpty(), "no retirement marker: ${markersIn(cloud)}")
        assertTrue(retiredByReceipt(cloud, g1), "g1 is retired by its receipt: ${cloud.names()}")

        a.syncOk()
        assertEquals(g2, a.generation(), "a rejoined the new generation")
        val c = device("c", cloud)
        c.syncOk()
        assertEquals(g2, c.generation())
        assertEquals(setOf("fa", "fd", "fdLast"), feedIds(c), "the new generation carries d's change")
    }

    /** The devices and generations of [resetMissedThenPointerCreated]. */
    private class ResetMissed(val a: SyncDevice, val b: SyncDevice, val g1: String, val g2: String, val g3: String)

    /**
     * a and b share g1; while a is offline b resets the cloud data into g2. d joins g2, sends a change and never syncs
     * again. The pointer and the reset's marker (`ks-<g1>-<g2>-retired.json`) are removed from outside the app, and a —
     * still in g1 — finds no pointer and replaces g1 with g3, whose pointer says it was created. b, in g2, has not
     * synced since d's change; its syncs follow [bNet] and its hook is [bHook].
     */
    private suspend fun TestScope.resetMissedThenPointerCreated(
        cloud: FakeCloudStorage,
        bNet: Net = Net(),
        bHook: suspend (SyncHookPoint, String) -> Unit = { _, _ -> },
    ): ResetMissed {
        val a = device("a", cloud)
        val b = device("b", cloud, automaticSyncScopeFlow = bNet.flow, hook = bHook)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        val g1 = generationOf(cloud)

        now += 60_000
        assertIs<Result.Ok<Unit>>(b.repo.resetCloudData())
        val g2 = generationOf(cloud)
        assertFalse(pointerCreated(cloud), "a reset's pointer is not a created one")
        val d = device("d", cloud)
        d.db.insertFeed("fd", now = 3)
        d.syncOk()
        assertEquals(g2, d.generation())
        d.db.insertFeed("fdLast", now = 4)
        d.syncOk()
        cloud.files.remove(pointerName)
        cloud.files.remove(StaleCloudFiles.markerName(g1, g2))

        now += 60_000
        a.syncOk()
        val g3 = generationOf(cloud)
        assertTrue(g3 != g1 && g3 != g2, "a replaced g1 with a new generation")
        assertTrue(pointerCreated(cloud))
        assertFalse(a.db.hasFeed("fdLast"), "a never saw g2")
        assertFalse(b.db.hasFeed("fdLast"), "b has not synced since d's change")
        return ResetMissed(a, b, g1, g2, g3)
    }

    /**
     * The pointer naming g3 was created where none was in place, so no reset retired b's generation g2: b receives d's
     * change from g2 before leaving it, marks g2 as lost and rejoins g3, whose full send carries the change to a and to
     * a device joining later. 30 days later g2's files are deleted, and d's change outlives them.
     */
    @Test
    fun aDeviceLeavingItsGenerationForACreatedPointerReceivesFromItFirst() = runTest {
        val cloud = FakeCloudStorage()
        val r = resetMissedThenPointerCreated(cloud)
        val a = r.a
        val b = r.b
        val g2 = r.g2
        val g3 = r.g3

        now += 60_000
        b.syncOk()
        assertEquals(g3, b.generation(), "b rejoined g3")
        assertTrue(b.db.hasFeed("fdLast"), "b received d's last change from g2 before leaving it")
        assertTrue(retiredByReceipt(cloud, g2), "g2 is retired by its receipt: ${cloud.names()}")

        a.syncOk()
        val c = device("c", cloud)
        c.syncOk()
        val expected = setOf("fa", "fb", "fd", "fdLast")
        assertEquals(expected, feedIds(a))
        assertEquals(expected, feedIds(b))
        assertEquals(expected, feedIds(c))

        now += KS_STALE_GENERATION_GRACE_MS + 60_000
        a.syncOk()
        b.syncOk()
        assertTrue(transportsOf(cloud, g2).isEmpty(), "g2's files are gone: ${transportsOf(cloud, g2)}")
        assertEquals(g3, generationOf(cloud))
        val e = device("e", cloud)
        e.syncOk()
        assertEquals(expected, feedIds(e), "d's change outlives g2's files")
    }

    /**
     * A reset's pointer carries no `"created"`: a device that was in the replaced generation joins the reset's without
     * receiving from its own — a reset discards the cloud data — so a change only g1 held stays out, and g1 gets only
     * the reset's marker, none as lost.
     */
    @Test
    fun aResetsPointerIsJoinedWithoutReceivingFromTheReplacedGeneration() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        val d = device("d", cloud)
        d.syncOk()
        d.db.insertFeed("fdLast", now = 3)
        d.syncOk()

        now += 60_000
        assertIs<Result.Ok<Unit>>(b.repo.resetCloudData())
        val g2 = generationOf(cloud)
        assertFalse(pointerCreated(cloud))

        now += 60_000
        a.syncOk()
        assertEquals(g2, a.generation())
        assertFalse(a.db.hasFeed("fdLast"), "nothing was received from g1")
        assertEquals(setOf(StaleCloudFiles.markerName(g1, g2)), markersIn(cloud), "only the reset's marker")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))
    }

    /**
     * The pointer is removed from g1, and b replaces g1 with gC, a generation it creates ("created":true); x joins gC,
     * sends a change and never syncs again. The pointer is removed once more, and a — still in g1, which a pointer named —
     * resets: finding no pointer, it creates one naming g1 as the generation it replaced, never gC, which it never saw.
     * So b leaves gC for it after receiving x's change from gC, marking gC as lost, and the change reaches a device
     * joining later.
     */
    @Test
    fun aResetCreatingThePointerHasDevicesOfAGenerationItNeverSawReceiveFirst() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        cloud.files.remove(pointerName)
        now += 60_000
        b.syncOk()
        val gC = generationOf(cloud)
        assertNotEquals(g1, gC)
        assertTrue(pointerCreated(cloud))
        val x = device("x", cloud)
        x.syncOk()
        assertEquals(gC, x.generation())
        x.db.insertFeed("fxOnly", now = 3)
        x.syncOk()
        cloud.files.remove(pointerName)

        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val gR = generationOf(cloud)
        assertTrue(gR != g1 && gR != gC, "a new generation: $gR")
        assertFalse(pointerCreated(cloud), "a reset's pointer is not a created one")
        assertEquals(SyncPointer.Replaced.Generation(g1), pointerReplaced(cloud), "it names the generation a was in")

        now += 60_000
        b.syncOk()
        assertEquals(gR, b.generation(), "b rejoined the reset's generation")
        assertTrue(b.db.hasFeed("fxOnly"), "b received x's change from gC before leaving it")
        assertTrue(retiredByReceipt(cloud, gC), "gC is retired by its receipt: ${cloud.names()}")

        a.syncOk()
        val e = device("e", cloud)
        e.syncOk()
        assertTrue(e.db.hasFeed("fxOnly"), "x's change reached a device joining later: ${feedIds(e)}")
        assertEquals(feedIds(a), feedIds(e))
    }

    /**
     * a and b share g1, into which d sends a change b never receives; the pointer is removed and a resets. Its pointer,
     * created, names g1 as the generation it replaced, so b leaves g1 without receiving from it — the reset discards
     * g1 — and marks nothing as lost; g1 gets only the reset's marker.
     */
    @Test
    fun aResetCreatingThePointerStillHasItsOwnGenerationsDevicesLeaveWithoutReceiving() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        val d = device("d", cloud)
        d.syncOk()
        d.db.insertFeed("fdLast", now = 3)
        d.syncOk()
        cloud.files.remove(pointerName)

        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g2 = generationOf(cloud)
        assertEquals(SyncPointer.Replaced.Generation(g1), pointerReplaced(cloud))

        now += 60_000
        b.syncOk()
        assertEquals(g2, b.generation())
        assertFalse(b.db.hasFeed("fdLast"), "nothing was received from g1")
        assertNull(b.state(SYNC_STATE_KS_RETIRE_LOST))
        assertFalse(g1 in TrailingReceiveRecord.decode(b.state(SYNC_STATE_KS_TRAILING_RECEIVE)))
        a.syncOk()
        assertEquals(setOf(StaleCloudFiles.markerName(g1, g2)), markersIn(cloud), "only the reset's marker")
    }

    /**
     * b's receive from g2 fails (a download error on g2's first file): the sync fails with it and b does not leave g2 —
     * nothing written to the cloud, nothing recorded. The next sync receives and rejoins.
     */
    @Test
    fun aFailedReceiveBeforeLeavingForACreatedPointerLeavesNothing() = runTest {
        val cloud = FakeCloudStorage()
        val r = resetMissedThenPointerCreated(cloud)
        var failed = false
        cloud.downloadHook = { name ->
            if (!failed && name.startsWith("ks-${r.g2}-")) {
                failed = true
                cloud.queueDownload(Result.Err(CloudStorageException("simulated download failure")))
            }
        }
        val namesBefore = cloud.names()

        now += 60_000
        val result = assertIs<Result.Err>(r.b.repo.sync(), "the receive failed")
        assertIs<CloudStorageException>(result.exception, "the injected download failure")
        cloud.downloadHook = null
        assertTrue(failed)
        assertEquals(namesBefore, cloud.names(), "nothing written to the cloud")
        assertEquals(r.g2, r.b.generation(), "b stays in g2")
        assertNull(r.b.state(SYNC_STATE_KS_RETIRE_LOST))
        assertTrue(r.b.db.hasFeed("fdLast"), "the files that did arrive are merged all the same")

        now += 60_000
        r.b.syncOk()
        assertEquals(r.g3, r.b.generation())
        assertTrue(r.b.db.hasFeed("fdLast"))
        assertTrue(retiredByReceipt(cloud, r.g2), "r.g2 is retired by its receipt: ${cloud.names()}")
    }

    /**
     * Leaving g2 for the created pointer's g3 is a bulk transfer, so b's automatic sync under "Changes only" on a
     * metered network stops before it — before the receive — and changes nothing in the cloud or in b. Once the network
     * allows it, b receives and rejoins.
     */
    @Test
    fun anAutomaticSyncThatMayNotMakeABulkTransferDefersLeavingForACreatedPointer() = runTest {
        val cloud = FakeCloudStorage()
        val net = Net()
        val r = resetMissedThenPointerCreated(cloud, bNet = net)
        net.set(METERED)
        val downloaded = mutableListOf<String>()
        cloud.downloadHook = { downloaded += it }

        now += 60_000
        val namesBefore = cloud.names()
        val writtenBefore = cloud.written.size
        assertIs<Result.Ok<Unit>>(r.b.repo.sync(SyncTrigger.AUTOMATIC))
        assertTrue(r.b.repo.syncDeferredForNetwork.value, "deferred")
        assertTrue(downloaded.none { it.startsWith("ks-${r.g2}-") }, "nothing received from g2: $downloaded")
        assertEquals(writtenBefore, cloud.written.size, "nothing written: ${cloud.written.drop(writtenBefore)}")
        assertEquals(namesBefore, cloud.names())
        assertEquals(r.g2, r.b.generation(), "b stays in g2")
        assertNull(r.b.state(SYNC_STATE_KS_RETIRE_LOST))
        assertFalse(r.b.db.hasFeed("fdLast"))

        net.set(NetworkCondition.UNRESTRICTED)
        cloud.downloadHook = null
        now += 60_000
        assertIs<Result.Ok<Unit>>(r.b.repo.sync(SyncTrigger.AUTOMATIC))
        assertEquals(r.g3, r.b.generation())
        assertTrue(r.b.db.hasFeed("fdLast"))
        assertFalse(r.b.repo.syncDeferredForNetwork.value)
    }

    /**
     * b stops once g2 is recorded as lost and before the join ([SyncHookPoint.BEFORE_LEAVING_JOIN]). b is still in g2
     * with g2 recorded; its next sync receives from g2 again — the same merge, so harmless —, rejoins g3 and places the
     * marker after its send.
     */
    @Test
    fun aStopAfterRecordingTheLeftGenerationAndBeforeTheJoinIsTakenUpByTheNextSync() = runTest {
        val cloud = FakeCloudStorage()
        var crashOn: String? = null
        val r = resetMissedThenPointerCreated(cloud, bHook = { point, name ->
            if (point == SyncHookPoint.BEFORE_LEAVING_JOIN && name == crashOn) {
                crashOn = null
                throw SimulatedCrash()
            }
        })
        crashOn = r.g2

        now += 60_000
        assertFailsWith<SimulatedCrash> { r.b.repo.sync() }
        assertNull(crashOn, "b stopped before leaving g2")
        assertEquals(r.g2, r.b.generation(), "b has not joined g3")
        assertEquals(r.g2, r.b.state(SYNC_STATE_KS_RETIRE_LOST), "g2 is recorded as lost")
        assertFalse(StaleCloudFiles.markerName(r.g2) in markersIn(cloud))
        r.b.restart()

        now += 60_000
        r.b.syncOk()
        assertEquals(r.g3, r.b.generation())
        assertTrue(retiredByReceipt(cloud, r.g2), "r.g2 is retired by its receipt: ${cloud.names()}")
        r.a.syncOk()
        val expected = setOf("fa", "fb", "fd", "fdLast")
        assertEquals(expected, feedIds(r.a))
        assertEquals(expected, feedIds(r.b))
    }

    /**
     * b receives d's change from g2 before leaving it for g3, joins g3, and stops right before its full send's upload
     * ([SyncHookPoint.BEFORE_SEND_UPLOAD]): d's change is then only in b's database. g2 is recorded as lost, but no
     * marker of g2 is placed — no retirement marker at all, and no receipt before a send has carried the change. Neither
     * does the next sync's step 1, after a restart; g2 gets b's receipt naming g3 only once its send has carried the
     * change into g3, and the lost record goes with it.
     */
    @Test
    fun aLeftGenerationIsMarkedOnlyOnceASendHasCarriedWhatWasReceivedFromIt() = runTest {
        val cloud = FakeCloudStorage()
        var stop = false
        val r = resetMissedThenPointerCreated(cloud, bHook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_SEND_UPLOAD && stop) {
                stop = false
                throw SimulatedCrash()
            }
        })
        val g2 = r.g2
        // Every retirement or receipt marker of g2, of any form.
        fun markersOfG2() = cloud.names().filter {
            StaleCloudFiles.markerGeneration(it) == g2 || SyncFileNames.receiptMarker(it)?.generation == g2
        }
        stop = true

        now += 60_000
        assertFailsWith<SimulatedCrash> { r.b.repo.sync() }
        assertFalse(stop, "b stopped before its send's upload")
        assertEquals(r.g3, r.b.generation(), "b joined g3")
        assertTrue(r.b.db.hasFeed("fdLast"), "b received d's change from g2 before leaving it")
        assertEquals(g2, r.b.state(SYNC_STATE_KS_RETIRE_LOST), "g2 is recorded as lost")
        assertTrue(markersOfG2().isEmpty(), "no marker of g2 before the send: ${markersIn(cloud)}")
        r.b.restart()

        var unmarkedAtSend: Boolean? = null
        r.b.repo.testHook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_SEND_UPLOAD && unmarkedAtSend == null) unmarkedAtSend = markersOfG2().isEmpty()
        }
        now += 60_000
        r.b.syncOk()
        assertEquals(true, unmarkedAtSend, "the next sync sent, its step 1 having placed no marker of g2 before")
        assertEquals(setOf(r.g3), receiptTargetsOf(cloud, g2), "g2 gets b's receipt naming g3 after the send: ${cloud.names()}")
        assertTrue(markersIn(cloud).none { StaleCloudFiles.markerGeneration(it) == g2 }, "and no retirement marker: ${markersIn(cloud)}")
        assertNull(r.b.state(SYNC_STATE_KS_RETIRE_LOST), "the lost record goes once the receipt is placed")
        val c = device("c", cloud)
        c.syncOk()
        assertTrue(c.db.hasFeed("fdLast"), "the send carried d's change into g3: ${feedIds(c)}")
    }

    /**
     * b reads the pointer naming g3, receives d's change from g2 before leaving it, joins g3 — and before its full send's
     * upload ([SyncHookPoint.BEFORE_SEND_UPLOAD]) a resets the cloud data, replacing g3 with g4 and discarding g3. b's send
     * still goes into g3, so d's change reaches only a discarded generation. g2 is then never retired by b: no
     * retirement marker of it, and no receipt that counts, so its files may not go once the grace period has passed, and
     * a device joining g4 takes g2 up as an orphaned generation and receives d's change from it.
     */
    @Test
    fun aLeftGenerationWhoseSendWentIntoAGenerationAResetDiscardedIsTakenUpAgain() = runTest {
        val cloud = FakeCloudStorage()
        var resetBy: SyncDevice? = null
        val r = resetMissedThenPointerCreated(cloud, bHook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_SEND_UPLOAD) {
                resetBy?.let { a ->
                    resetBy = null
                    assertIs<Result.Ok<Unit>>(a.repo.resetCloudData(), "a resets while b's send is under way")
                }
            }
        })
        resetBy = r.a

        now += 60_000
        r.b.syncOk()
        assertNull(resetBy, "the reset ran inside b's sync")
        assertEquals(r.g3, r.b.generation(), "b sent into g3")
        assertTrue(r.b.db.hasFeed("fdLast"), "b received d's change from g2 before leaving it")
        val g4 = generationOf(cloud)
        assertTrue(g4 != r.g3 && g4 != r.g2, "the reset replaced g3")
        assertFalse(r.a.db.hasFeed("fdLast"), "the reset's generation does not hold d's change")
        assertTrue(cloud.names().none { StaleCloudFiles.markerGeneration(it) == r.g2 }, "g2 has no retirement marker: ${cloud.names()}")
        assertFalse(g4 in receiptTargetsOf(cloud, r.g2), "no receipt of g2 names the reset's generation: ${cloud.names()}")

        now += KS_STALE_GENERATION_GRACE_MS + 60_000
        val entries = assertIs<Result.Ok<List<CloudFileEntry>>>(cloud.list("")).value
        val pointerRev = entries.single { it.name == pointerName }.rev
        assertFalse(StaleCloudFiles.generationMayGo(entries, r.g2, g4, pointerRev), "g2's files may not go")

        val c = device("c", cloud)
        c.syncOk()
        assertEquals(g4, c.generation())
        assertTrue(c.db.hasFeed("fdLast"), "c took g2 up and received d's change from it: ${feedIds(c)}")
        assertTrue(transportsOf(cloud, r.g2).isNotEmpty(), "g2's files are still there")
    }

    // ---- A left generation whose cloud data is unusable ----

    /** The device of [plantCorruptDelta]'s file: its name sorts after every other device's. */
    private val corruptDevice = "ffffffff-ffff-4fff-bfff-ffffffffffff"

    /** Plants an unusable delta of [generation] (not even gzip), which a receive reports as incompatible cloud data. */
    private fun FakeCloudStorage.plantCorruptDelta(generation: String): String {
        val name = TransportFileName(generation, TransportFileKind.DELTA, corruptDevice, 1, now, "0123456789ab")
        put(name.fileName, "not gzip".encodeToByteArray())
        return name.fileName
    }

    /** Plants a valid delta of [generation] holding feed [feedId], whose name sorts right after [plantCorruptDelta]'s. */
    private fun FakeCloudStorage.plantDeltaAfterTheCorruptOne(generation: String, feedId: String): String =
        plantDelta(generation, corruptDevice, 2, feedRow(feedId)).fileName

    /** Whether [d] was offered the cloud-data reset, or had its automatic syncs suspended. */
    private fun offeredAReset(d: SyncDevice): Boolean =
        d.repo.autoSyncSuspended.value || d.notificationCenter.items.value.any { it.action == AppNotificationAction.ResetCloudData }

    /**
     * g1 holds an unusable delta when a leaves it with no pointer in place. The receive before leaving stops on it, and
     * a leaves g1 all the same — recorded as lost, then replaced by a new generation — with no reset offered
     * and automatic syncs not suspended: a reset would replace the sound generation the pointer names, never the one
     * left. What a merged from g1 in earlier syncs (b's "fb") reaches the new generation; b's later change, which the
     * stopped receive would have merged together with the unusable file, is merged by a's trailing receive in the same
     * sync, which merges what it fetched before the unusable file and stops there. b, leaving g1 for a's created
     * pointer, stops on the same file and leaves too, so every device converges. A valid delta whose name sorts after
     * the unusable one was never settled by the stopped receive, so it is not recorded as seen: a's trailing receive
     * takes it up in the next sync, and it reaches every device; only once every file of g1 has been received does a's
     * receipt retire g1.
     */
    @Test
    fun anUnusableFileInTheLeftGenerationStopsTheReceiveAndTheGenerationIsLeftAllTheSame() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        b.db.insertFeed("fbLast", now = 3)
        b.syncOk()
        cloud.plantCorruptDelta(g1)
        val after = cloud.plantDeltaAfterTheCorruptOne(g1, "fAfter")
        cloud.files.remove(pointerName)

        now += 60_000
        a.syncOk()
        val g2 = generationOf(cloud)
        assertNotEquals(g1, g2, "replaced by a new generation")
        assertEquals(g2, a.generation())
        assertTrue(pointerCreated(cloud))
        assertTrue(markersIn(cloud).isEmpty(), "no retirement marker: ${markersIn(cloud)}")
        assertTrue(receiptTargetsOf(cloud, g1).isEmpty(), "no receipt while a file of g1 is unreceived: ${cloud.names()}")
        assertEquals(g1, a.state(SYNC_STATE_KS_RETIRE_LOST), "g1 is recorded as lost")
        assertEquals(setOf("fa", "fb", "fbLast"), feedIds(a), "what earlier syncs merged from g1 is kept, and the trailing receive merged b's later change")
        assertFalse(a.db.hasFeed("fAfter"), "not reached yet: the trailing receive stopped on the unusable file")
        assertFalse(offeredAReset(a))

        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fAfter"), "the delta after the unusable file is received by a later trailing receive")
        assertTrue(after in TrailingReceiveRecord.decode(a.state(SYNC_STATE_KS_TRAILING_RECEIVE)).getValue(g1))
        assertTrue(retiredByReceipt(cloud, g1), "every file of g1 received: its receipt retires it: ${cloud.names()}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))

        now += 60_000
        b.syncOk()
        assertEquals(g2, b.generation(), "b left g1 for the created pointer despite the unusable file")
        assertFalse(offeredAReset(b))
        a.syncOk()
        val expected = setOf("fa", "fb", "fbLast", "fAfter")
        assertEquals(expected, feedIds(a))
        assertEquals(expected, feedIds(b))
    }

    /**
     * Leaving g2 for the created pointer's g3, b's receive from g2 stops on an unusable delta: b leaves g2 all the same
     * — recorded as lost and g3 joined — with no reset offered. d's changes ("fd", "fdLast"), which the stopped
     * receive would have merged together with that file, are merged by b's trailing receive in the same sync, fetched
     * before the unusable file, and reach g3 with b's send. A valid delta whose name sorts after the unusable one is not
     * recorded as seen, and b's trailing receive takes it up in the next sync, after which b's receipt retires g2.
     */
    @Test
    fun anUnusableFileStopsTheReceiveBeforeLeavingForACreatedPointerAndTheGenerationIsLeftAllTheSame() = runTest {
        val cloud = FakeCloudStorage()
        val r = resetMissedThenPointerCreated(cloud)
        cloud.plantCorruptDelta(r.g2)
        cloud.plantDeltaAfterTheCorruptOne(r.g2, "fAfter")

        now += 60_000
        r.b.syncOk()
        assertEquals(r.g3, r.b.generation(), "b rejoined g3")
        assertTrue(receiptTargetsOf(cloud, r.g2).isEmpty(), "no receipt while a file of g2 is unreceived: ${cloud.names()}")
        assertTrue(r.b.db.hasFeed("fdLast"), "merged by the trailing receive, fetched before the unusable file")
        assertFalse(r.b.db.hasFeed("fAfter"), "not reached yet: the trailing receive stopped on the unusable file")
        assertFalse(offeredAReset(r.b))

        now += 60_000
        r.b.syncOk()
        assertTrue(r.b.db.hasFeed("fAfter"), "the delta after the unusable file is received by a later trailing receive")
        assertTrue(retiredByReceipt(cloud, r.g2), "every file of g2 received: its receipt retires it: ${cloud.names()}")

        r.a.syncOk()
        val expected = setOf("fa", "fb", "fd", "fdLast", "fAfter")
        assertEquals(expected, feedIds(r.a))
        assertEquals(expected, feedIds(r.b))
        assertEquals(r.g3, generationOf(cloud), "the created pointer's generation stays current")
    }

    // ---- A pointer creation whose outcome is unknown (ks_pointer_pending) ----

    /**
     * a, the first device, creates the pointer under a reservation (as on Google Drive); the creation lands but its
     * response is lost, so a records no revision — only the reservation. b joins g1 from that pointer and sends into it.
     * The name lookup then misses the pointer once: a confirms it through the reservation, finds it, and stays in g1 —
     * no marker, no new generation, b's change received — and b goes on in g1.
     */
    @Test
    fun aPointerCreationWhoseResponseWasLostIsFoundThroughItsReservation() = runTest {
        val cloud = FakeCloudStorage().apply { reservesCreates = true }
        val (a, b, g1) = firstDeviceWhosePointerCreationLostItsResponse(cloud)
        b.db.insertFeed("fbNew", now = 3)
        b.syncOk()
        hidePointerFromTheNextNameLookup(cloud)

        now += 60_000
        val listedBefore = cloud.metadataListedCount
        a.syncOk()
        assertEquals(listedBefore + 1, cloud.metadataListedCount, "the absence was checked through the reservation")
        assertEquals(g1, generationOf(cloud), "the pointer is untouched")
        assertEquals(g1, a.generation(), "a stays in g1")
        assertTrue(markersIn(cloud).isEmpty(), "no marker: ${markersIn(cloud)}")
        assertEquals(setOf(g1), cloud.transportNames().map { it.generation }.toSet(), "no new generation")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))
        assertNull(a.state(SYNC_STATE_KS_POINTER_PENDING), "the outcome is known now")
        assertEquals(cloud.files.getValue(pointerName).rev, a.pointerRev())
        assertTrue(a.db.hasFeed("fbNew"), "a received b's change")

        b.syncOk()
        assertEquals(g1, b.generation(), "b goes on in g1")
        assertEquals(setOf("fa", "fb", "fbNew"), feedIds(b))
    }

    /**
     * The pointer creation under a reservation never reaches the cloud (it fails before the server sees it), so the
     * reservation stays recorded. The next sync finds no pointer by name, and none under the reservation either (404) —
     * which does not prove the request will never land — so it sends the creation again under the same reservation: the
     * pointer is created, naming g1 and saying it was created, and a stays in g1 with nothing replaced.
     */
    @Test
    fun aPointerCreationThatNeverReachedTheCloudIsSentAgainAndKeepsItsGeneration() = runTest {
        val cloud = FakeCloudStorage().apply { reservesCreates = true }
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        cloud.queueCreateOf(pointerName, Result.Err(CloudStorageException("simulated failure before the server")))
        val failed = assertIs<Result.Err>(a.repo.sync())
        assertIs<CloudStorageException>(failed.exception, "the simulated failure before the server, a storage failure")
        val g1 = a.generation()
        assertNull(cloud.bytesOf(SYNC_POINTER_PATH), "no pointer was created")
        val reserved = cloud.reservations.last()
        assertEquals("$reserved|1|-|$SYNC_POINTER_FORMAT", a.state(SYNC_STATE_KS_POINTER_PENDING), "the outcome is unknown")

        now += 60_000
        val listedBefore = cloud.metadataListedCount
        a.syncOk()
        assertEquals(listedBefore + 1, cloud.metadataListedCount, "the reservation was checked")
        assertEquals(1, cloud.createReservedCount, "the creation was sent again")
        assertEquals(g1, generationOf(cloud), "the pointer names g1")
        assertEquals(reserved, cloud.files.getValue(pointerName).id, "created under the same reservation")
        assertTrue(pointerCreated(cloud))
        assertEquals(g1, a.generation(), "a stays in g1")
        assertTrue(markersIn(cloud).isEmpty(), "no marker: ${markersIn(cloud)}")
        assertEquals(setOf(g1), cloud.transportNames().map { it.generation }.toSet(), "no new generation")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))
        assertNull(a.state(SYNC_STATE_KS_POINTER_PENDING))
        assertEquals(cloud.files.getValue(pointerName).rev, a.pointerRev())
    }

    /**
     * The creation reaches the server only after the next sync's check through its reservation found nothing (404) — a
     * request still in flight. Taken as absent, a would leave g1 and the late creation would then point at g1 again,
     * which a had marked as lost (and another device may have joined meanwhile). Sent again under the same reservation
     * instead, the creation is settled at once: a stays in g1, and the late request finds its reservation in use and
     * creates nothing. b then joins g1, and neither device replaces anything later.
     */
    @Test
    fun aPointerCreationThatLandsAfterItsReservationWasCheckedIsSettledBySendingItAgain() = runTest {
        val cloud = FakeCloudStorage().apply { reservesCreates = true }
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        cloud.queueCreateDelayed(pointerName)
        val failed = assertIs<Result.Err>(a.repo.sync(), "the creation's response was lost")
        assertIs<CloudStorageException>(failed.exception, "the lost response, a storage failure")
        val g1 = a.generation()
        assertNull(cloud.bytesOf(SYNC_POINTER_PATH), "the server has not carried it out yet")

        now += 60_000
        a.syncOk()
        assertEquals(g1, generationOf(cloud), "the pointer names g1")
        assertEquals(g1, a.generation(), "a stays in g1")
        assertTrue(markersIn(cloud).isEmpty(), "no marker: ${markersIn(cloud)}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST), "g1 is not recorded as lost")
        assertNull(a.state(SYNC_STATE_KS_POINTER_PENDING))
        assertEquals(cloud.files.getValue(pointerName).rev, a.pointerRev())
        val pointerRev = cloud.files.getValue(pointerName).rev

        assertEquals(emptyList(), cloud.landDelayedCreates(), "the late request finds its reservation in use")
        assertEquals(pointerRev, cloud.files.getValue(pointerName).rev, "the pointer is untouched")

        val b = device("b", cloud)
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        assertEquals(g1, b.generation(), "b joined g1")
        now += 60_000
        a.syncOk()
        b.syncOk()
        assertEquals(g1, generationOf(cloud), "nothing replaced g1 later")
        assertEquals(setOf(g1), cloud.transportNames().map { it.generation }.toSet(), "no other generation")
        assertEquals(setOf("fa", "fb"), feedIds(a))
        assertEquals(setOf("fa", "fb"), feedIds(b))
    }

    /**
     * The first request lands between the check through the reservation (404) and the creation sent again: the server
     * answers that the reservation is in use, and a looks it up again, finds the pointer and reads it — staying in g1.
     */
    @Test
    fun aPointerCreationThatLandsJustBeforeItIsSentAgainIsReadThroughItsReservation() = runTest {
        val cloud = FakeCloudStorage().apply { reservesCreates = true }
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        cloud.queueCreateDelayed(pointerName)
        val failed = assertIs<Result.Err>(a.repo.sync())
        assertIs<CloudStorageException>(failed.exception, "the lost response, a storage failure")
        val g1 = a.generation()
        var landed: List<String>? = null
        cloud.createReservedHook = { if (landed == null) landed = cloud.landDelayedCreates() }

        now += 60_000
        val listedBefore = cloud.metadataListedCount
        a.syncOk()
        assertEquals(listOf(pointerName), landed, "the first request landed just before the second")
        assertEquals(listedBefore + 2, cloud.metadataListedCount, "looked up through the reservation again")
        assertEquals(g1, generationOf(cloud))
        assertEquals(g1, a.generation(), "a stays in g1")
        assertTrue(markersIn(cloud).isEmpty(), "no marker: ${markersIn(cloud)}")
        assertNull(a.state(SYNC_STATE_KS_POINTER_PENDING))
        assertEquals(cloud.files.getValue(pointerName).rev, a.pointerRev())
    }

    /**
     * The creation landed (its response lost) and the pointer was then removed from outside the app. Sent again, the
     * creation finds its reservation in use; looked up again, nothing is there: the pointer is really absent, and a
     * replaces its generation as for any removed pointer.
     */
    @Test
    fun aPointerCreatedAndRemovedSinceIsTakenAsAbsentAfterSendingItAgain() = runTest {
        val cloud = FakeCloudStorage().apply { reservesCreates = true }
        val (a, _, g1) = firstDeviceWhosePointerCreationLostItsResponse(cloud)
        cloud.files.remove(pointerName)

        now += 60_000
        val listedBefore = cloud.metadataListedCount
        a.syncOk()
        assertEquals(1, cloud.createReservedCount, "sent again")
        assertEquals(listedBefore + 2, cloud.metadataListedCount, "looked up through the reservation again")
        val g2 = generationOf(cloud)
        assertNotEquals(g1, g2, "replaced by a new generation")
        assertEquals(g2, a.generation())
        assertTrue(markersIn(cloud).isEmpty(), "no retirement marker: ${markersIn(cloud)}")
        assertTrue(retiredByReceipt(cloud, g1), "g1 is retired by a receipt: ${cloud.names()}")
        assertNull(a.state(SYNC_STATE_KS_POINTER_PENDING))
        assertEquals(cloud.files.getValue(pointerName).rev, a.pointerRev())
    }

    /**
     * Sending the creation again fails: the outcome is still unknown, so the reservation stays recorded, the sync fails
     * and nothing is replaced or written. The next sync sends it again and a stays in g1.
     */
    @Test
    fun aFailedResendOfAPendingPointerCreationKeepsItPendingAndReplacesNothing() = runTest {
        val cloud = FakeCloudStorage().apply { reservesCreates = true }
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        cloud.queueCreateDelayed(pointerName)
        val firstFailure = assertIs<Result.Err>(a.repo.sync())
        assertIs<CloudStorageException>(firstFailure.exception, "the lost response, a storage failure")
        val g1 = a.generation()
        val pending = a.state(SYNC_STATE_KS_POINTER_PENDING)
        cloud.queueCreateReserved(Result.Err(CloudStorageException("simulated failure")))

        now += 60_000
        val writtenBefore = cloud.written.size
        val failed = assertIs<Result.Err>(a.repo.sync(), "the failed resend is the sync's error")
        assertIs<CloudStorageException>(failed.exception, "the injected resend failure")
        assertEquals(writtenBefore, cloud.written.size, "nothing uploaded: ${cloud.written.drop(writtenBefore)}")
        assertEquals(g1, a.generation())
        assertTrue(markersIn(cloud).isEmpty())
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))
        assertEquals(pending, a.state(SYNC_STATE_KS_POINTER_PENDING), "still unknown")

        now += 60_000
        a.syncOk()
        assertEquals(g1, generationOf(cloud))
        assertEquals(g1, a.generation())
        assertNull(a.state(SYNC_STATE_KS_POINTER_PENDING))
        assertEquals(emptyList(), cloud.landDelayedCreates())
    }

    /**
     * A reset finding no pointer creates one without `"created"` and with `"replaced"` naming g1, a's generation, which
     * a pointer named before; that creation's outcome is unknown when the next sync checks its reservation (the request
     * still in flight). Sent again from the record, the pointer carries no `"created"` either and the same `"replaced"`,
     * so another device in g1 joins it without receiving from g1, as from any reset's pointer that replaced it. g1 is
     * marked by a's sync that reads the reset's pointer, not by the reset itself.
     */
    @Test
    fun aResetsPendingPointerCreationIsSentAgainWithoutCreated() = runTest {
        val cloud = FakeCloudStorage().apply { reservesCreates = true }
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        cloud.files.remove(pointerName)
        cloud.queueCreateDelayed(pointerName)

        now += 60_000
        val failed = assertIs<Result.Err>(a.repo.resetCloudData(), "the reset's pointer write reported a failure")
        assertIs<CloudStorageException>(failed.exception, "the lost response, a storage failure")
        val g2 = a.generation()
        assertEquals("${cloud.reservations.last()}|0|$g1|$SYNC_POINTER_FORMAT", a.state(SYNC_STATE_KS_POINTER_PENDING))

        now += 60_000
        a.syncOk()
        assertEquals(g2, generationOf(cloud), "the reset's pointer is in place")
        assertFalse(pointerCreated(cloud), "sent again without \"created\"")
        assertEquals(SyncPointer.Replaced.Generation(g1), pointerReplaced(cloud), "sent again naming g1 as replaced")
        assertEquals(g2, a.generation())
        assertNull(a.state(SYNC_STATE_KS_POINTER_PENDING))
        assertTrue(StaleCloudFiles.markerName(g1, g2) in markersIn(cloud), "g1 is marked once the pointer names g2: ${markersIn(cloud)}")

        b.syncOk()
        assertEquals(g2, b.generation(), "b joined the reset's generation")
        assertFalse(StaleCloudFiles.markerName(g1) in markersIn(cloud), "g1 is not marked as lost: ${markersIn(cloud)}")
        assertNull(b.state(SYNC_STATE_KS_RETIRE_LOST))
    }

    /**
     * A device that has never been in a generation resets with no pointer in place: no pointer is known to have named a
     * generation of its own, so the pointer it creates carries `"replaced":null`. The creation's outcome is unknown (the
     * request still in flight), and the record keeps the JSON `null` as `null` (`<reserved>|0|null`); sent again from
     * the record, the pointer carries `"replaced":null` and no `"created"` once more, and a stays in the reset's
     * generation.
     */
    @Test
    fun aResetsPendingPointerCreationNamingNoReplacedGenerationKeepsNullWhenSentAgain() = runTest {
        val cloud = FakeCloudStorage().apply { reservesCreates = true }
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        cloud.queueCreateDelayed(pointerName)

        val failed = assertIs<Result.Err>(a.repo.resetCloudData(), "the reset's pointer write reported a failure")
        assertIs<CloudStorageException>(failed.exception, "the lost response, a storage failure")
        val g = assertNotNull(a.generation())
        assertNull(cloud.bytesOf(SYNC_POINTER_PATH), "the server has not carried it out yet")
        assertEquals("${cloud.reservations.last()}|0|null|$SYNC_POINTER_FORMAT", a.state(SYNC_STATE_KS_POINTER_PENDING))

        now += 60_000
        a.syncOk()
        assertEquals(1, cloud.createReservedCount, "sent again from the record")
        assertEquals(g, generationOf(cloud), "the reset's pointer is in place")
        assertEquals(SyncPointer.Replaced.Unknown, pointerReplaced(cloud), "sent again with \"replaced\":null")
        assertFalse(pointerCreated(cloud), "sent again without \"created\"")
        assertEquals(g, a.generation())
        assertNull(a.state(SYNC_STATE_KS_POINTER_PENDING))
        assertEquals(emptyList(), cloud.landDelayedCreates(), "the late request finds its reservation in use")
    }

    /**
     * A `ks_pointer_pending` record that cannot be read — an earlier build's two-field form, a `created` field other than
     * `0` or `1`, a `replaced` field that is neither `-`, `null` nor a generation id, no separator at all — is dropped
     * when the sync that finds no pointer reads it: nothing is sent again under it, the sync goes on as a first device's
     * and creates the pointer, and the record is gone.
     */
    @Test
    fun anUnreadablePendingPointerCreationRecordIsDropped() = runTest {
        for ((i, record) in listOf("res-x|1", "res-x|2|-", "res-x|1|not-a-sync-id", "nobars").withIndex()) {
            val cloud = FakeCloudStorage().apply { reservesCreates = true }
            val a = device("a$i", cloud)
            a.db.insertFeed("fa", now = 1)
            a.db.sync_stateQueries.upsert(SYNC_STATE_KS_POINTER_PENDING, record)

            val result = a.repo.sync()
            assertIs<Result.Ok<Unit>>(result, "$record: $result")
            assertNull(a.state(SYNC_STATE_KS_POINTER_PENDING), "$record is dropped")
            assertEquals(0, cloud.createReservedCount, "$record: nothing is sent again under it")
            assertEquals(a.generation(), generationOf(cloud), "$record: the pointer is created for a's generation")
            assertTrue(pointerCreated(cloud), "$record: created as a first device's")
        }
    }

    /**
     * While a's creation is pending (the request in flight), b, a new device, creates the pointer for a generation of
     * its own; the name lookup then misses it once. a sends its creation again, which loses to b's pointer: the record
     * is dropped, nothing can land under the reservation any more, and a's next attempt reads b's pointer and joins it —
     * receiving from g1 first, as for any created pointer.
     */
    @Test
    fun aResentPointerCreationThatLosesToAnotherDevicesPointerJoinsIt() = runTest {
        val cloud = FakeCloudStorage().apply { reservesCreates = true }
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        cloud.queueCreateDelayed(pointerName)
        val failed = assertIs<Result.Err>(a.repo.sync())
        assertIs<CloudStorageException>(failed.exception, "the lost response, a storage failure")
        val g1 = a.generation()
        val b = device("b", cloud)
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        val gb = generationOf(cloud)
        assertNotEquals(g1, gb)
        hidePointerFromTheNextNameLookup(cloud)

        now += 60_000
        a.syncOk()
        assertEquals(1, cloud.createReservedCount, "sent again")
        assertEquals(gb, generationOf(cloud), "b's pointer stays")
        assertEquals(gb, a.generation(), "a joined b's generation")
        assertNull(a.state(SYNC_STATE_KS_POINTER_PENDING))
        assertTrue(retiredByReceipt(cloud, g1), "g1 is retired by its receipt: ${cloud.names()}")
        assertEquals(emptyList(), cloud.landDelayedCreates(), "the first request finds its reservation in use")
        b.syncOk()
        assertEquals(setOf("fa", "fb"), feedIds(a))
        assertEquals(setOf("fa", "fb"), feedIds(b))
    }

    /**
     * The name lookup misses the pointer whose creation lost its response, and confirming it through the reservation
     * fails too: the sync fails with that error and nothing is replaced or written; the next sync goes on in g1.
     */
    @Test
    fun aFailedCheckOfAPendingPointerCreationReplacesNothing() = runTest {
        val cloud = FakeCloudStorage().apply { reservesCreates = true }
        val (a, _, g1) = firstDeviceWhosePointerCreationLostItsResponse(cloud)
        hidePointerFromTheNextNameLookup(cloud)
        cloud.queueMetadataListed(Result.Err(CloudStorageException("simulated lookup failure")))

        now += 60_000
        val writtenBefore = cloud.written.size
        val failed = assertIs<Result.Err>(a.repo.sync(), "the failed check is the sync's error")
        assertIs<CloudStorageException>(failed.exception, "the injected lookup failure")
        assertEquals(writtenBefore, cloud.written.size, "nothing uploaded: ${cloud.written.drop(writtenBefore)}")
        assertEquals(g1, generationOf(cloud))
        assertEquals(g1, a.generation(), "a stays in g1")
        assertTrue(markersIn(cloud).isEmpty())
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))
        assertEquals("${cloud.reservations.last()}|1|-|$SYNC_POINTER_FORMAT", a.state(SYNC_STATE_KS_POINTER_PENDING), "still unknown")

        now += 60_000
        a.syncOk()
        assertEquals(g1, a.generation())
        assertNull(a.state(SYNC_STATE_KS_POINTER_PENDING))
    }

    /**
     * A reset finding no pointer creates it, under a reservation; the creation lands with its response lost. b joins
     * the reset's generation and sends into it; the name lookup then misses the pointer once. a finds it through the
     * reservation and stays in the reset's generation rather than leaving it, and marks g1, the generation it replaced.
     */
    @Test
    fun aResetWithNoPointerWhoseCreationLostItsResponseKeepsItsGeneration() = runTest {
        val cloud = FakeCloudStorage().apply { reservesCreates = true }
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        cloud.files.remove(pointerName)
        cloud.queueCreateLostResponse(pointerName, Result.Err(CloudStorageException("simulated lost response")))

        now += 60_000
        val failed = assertIs<Result.Err>(a.repo.resetCloudData(), "the reset's pointer write reported a failure")
        assertIs<CloudStorageException>(failed.exception, "the simulated lost response, a storage failure")
        val g2 = generationOf(cloud)
        assertEquals(g2, a.generation(), "the creation landed")
        assertNull(a.pointerRev())
        assertEquals("${cloud.reservations.last()}|0|$g1|$SYNC_POINTER_FORMAT", a.state(SYNC_STATE_KS_POINTER_PENDING), "a reset's pointer is not created, and names g1 as replaced")
        assertFalse(pointerCreated(cloud), "a reset's pointer")

        b.db.insertFeed("fbNew", now = 3)
        b.syncOk()
        assertEquals(g2, b.generation(), "b joined the reset's generation")
        hidePointerFromTheNextNameLookup(cloud)

        now += 60_000
        a.syncOk()
        assertEquals(g2, generationOf(cloud), "the pointer is untouched")
        assertEquals(g2, a.generation(), "a stays in the reset's generation")
        assertFalse(StaleCloudFiles.markerName(g2) in markersIn(cloud), "g2 is not marked: ${markersIn(cloud)}")
        assertTrue(StaleCloudFiles.markerName(g1, g2) in markersIn(cloud), "g1 is marked: ${markersIn(cloud)}")
        assertNull(a.state(SYNC_STATE_KS_POINTER_PENDING))
        assertTrue(a.db.hasFeed("fbNew"))
        b.syncOk()
        assertEquals(g2, b.generation())
    }

    /**
     * Two devices replace at once under reservations (as [concurrentReplacementsSettleOnOneWinner]): a's creation
     * conflicts with b's pointer, so its reservation is dropped at once — the other device's pointer is in place — and
     * a's next attempt joins b's generation.
     */
    @Test
    fun aConflictedPointerCreationDropsItsReservation() = runTest {
        val cloud = FakeCloudStorage().apply { reservesCreates = true }
        var inside: (suspend () -> Unit)? = null
        val (a, b, _) = twoDevicesInOneGeneration(cloud, aHook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_POINTER_CREATE) inside?.let { inside = null; it() }
        })
        cloud.files.remove(pointerName)
        var pendingAfterConflict: String? = "unset"
        var winner: String? = null
        inside = {
            b.syncOk()
            winner = generationOf(cloud)
            // a's retry starts with the pointer's name lookup, right after its creation conflicted.
            cloud.metadataHook = { path ->
                if (path == SYNC_POINTER_PATH && pendingAfterConflict == "unset") {
                    pendingAfterConflict = a.state(SYNC_STATE_KS_POINTER_PENDING)
                }
            }
        }

        now += 60_000
        a.syncOk()
        assertNull(inside, "b synced inside a's replacement")
        assertNull(pendingAfterConflict, "the conflict dropped the reservation")
        assertEquals(checkNotNull(winner), a.generation(), "a joined the winner's generation")
        assertNull(a.state(SYNC_STATE_KS_POINTER_PENDING))
    }

    /**
     * Reserving the pointer's creation fails: the sync fails with it, and no creation is attempted without a
     * reservation; the next sync creates the pointer.
     */
    @Test
    fun aFailedReservationFailsTheSyncBeforeCreatingThePointer() = runTest {
        val cloud = FakeCloudStorage().apply { reservesCreates = true }
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        cloud.queueReserve(Result.Err(CloudStorageException("simulated reservation failure")))
        val createsBefore = cloud.createCount
        val failed = assertIs<Result.Err>(a.repo.sync())
        assertIs<CloudStorageException>(failed.exception, "the injected reservation failure")
        assertNull(cloud.bytesOf(SYNC_POINTER_PATH), "no pointer was created")
        val pointerCreates = cloud.written.count { it == pointerName }
        assertEquals(0, pointerCreates)
        assertNull(a.state(SYNC_STATE_KS_POINTER_PENDING))
        assertTrue(cloud.createCount > createsBefore, "the base was sent")

        now += 60_000
        a.syncOk()
        assertNotNull(cloud.bytesOf(SYNC_POINTER_PATH))
        assertNull(a.state(SYNC_STATE_KS_POINTER_PENDING))
    }

    /**
     * a, the first device, has its pointer creation land with the response lost (a records only the reservation); b
     * then joins g1 from that pointer. Returns them and g1.
     */
    private suspend fun TestScope.firstDeviceWhosePointerCreationLostItsResponse(
        cloud: FakeCloudStorage,
    ): Triple<SyncDevice, SyncDevice, String> {
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        cloud.queueCreateLostResponse(pointerName, Result.Err(CloudStorageException("simulated lost response")))
        val failed = assertIs<Result.Err>(a.repo.sync(), "the creation reported a failure")
        assertIs<CloudStorageException>(failed.exception, "the simulated lost response, a storage failure")
        val g1 = generationOf(cloud)
        assertEquals(g1, a.generation(), "the creation landed")
        assertNull(a.pointerRev(), "no revision known")
        assertEquals("${cloud.reservations.last()}|1|-|$SYNC_POINTER_FORMAT", a.state(SYNC_STATE_KS_POINTER_PENDING), "only the reservation")
        val b = device("b", cloud)
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        assertEquals(g1, b.generation(), "b joined g1")
        return Triple(a, b, g1)
    }

    /** The next `metadata` of the pointer answers "absent", as Google Drive's name lookup can while it lags. */
    private fun hidePointerFromTheNextNameLookup(cloud: FakeCloudStorage) {
        var hidden = false
        cloud.metadataHook = { path ->
            if (path == SYNC_POINTER_PATH && !hidden) {
                hidden = true
                cloud.queueMetadata(Result.Ok(null))
            }
        }
    }
}
