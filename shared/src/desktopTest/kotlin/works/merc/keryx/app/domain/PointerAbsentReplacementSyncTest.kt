package works.merc.keryx.app.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KS_STALE_GENERATION_GRACE_MS
import works.merc.keryx.app.core.NetworkCondition
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_ATTEMPT
import works.merc.keryx.app.core.SYNC_STATE_KS_DEVICE_ID
import works.merc.keryx.app.core.SYNC_STATE_KS_LAST_SEQ
import works.merc.keryx.app.core.SYNC_STATE_KS_POINTER_REV
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_LOST
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_PENDING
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

    /** a and b share a generation, each with a feed of its own. Returns them and the generation. */
    private suspend fun TestScope.twoDevicesInOneGeneration(
        cloud: FakeCloudStorage,
        aHook: suspend (SyncHookPoint, String) -> Unit = { _, _ -> },
        automaticSyncScopeFlow: Net? = null,
    ): Triple<SyncDevice, SyncDevice, String> {
        val a = if (automaticSyncScopeFlow == null) {
            device("a", cloud, hook = aHook)
        } else {
            device("a", cloud, automaticSyncScopeFlow = automaticSyncScopeFlow.flow, hook = aHook)
        }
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
        assertEquals(setOf(StaleCloudFiles.markerName(g1)), markersIn(cloud))
        assertTrue(transportsOf(cloud, g2).any { TransportFileName.parse(it)?.kind == TransportFileKind.BASE })
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
        assertEquals(cloud.files.getValue(pointerName).rev, a.state(SYNC_STATE_KS_POINTER_REV))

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
        assertTrue(StaleCloudFiles.markerName(g1) in markersIn(cloud))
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
        assertIs<Result.Err>(a.repo.sync(), "the receive failed")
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
     * The replacement's full send fails after a has left g1 for a new generation — and so does g1's marker, tried
     * before the join. g1 stays recorded as lost, so a's next sync places its marker (from step 1), then leaves the
     * generation its failed attempt created for another one, whose pointer it creates; b rejoins and both converge.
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
        // The first create of a's next sync is g1's marker; the second, the full send's upload, fails from the hook.
        cloud.queueCreate(Result.Err(CloudStorageException("simulated marker failure")))
        failUpload = true

        now += 60_000
        assertIs<Result.Err>(a.repo.sync(), "the full send failed")
        assertFalse(pointerName in cloud.names(), "no pointer was created")
        assertTrue(markersIn(cloud).isEmpty(), "the marker failed too: ${markersIn(cloud)}")
        val attempted = a.generation()
        assertNotEquals(g1, attempted, "a had joined a new generation")
        assertEquals(g1, a.state(SYNC_STATE_KS_RETIRE_LOST), "g1 stays recorded, so a later sync marks it")

        now += 60_000
        a.syncOk()
        val g2 = generationOf(cloud)
        assertTrue(g2 != g1 && g2 != attempted, "a new generation: $g2")
        assertEquals(g2, a.generation())
        assertTrue(StaleCloudFiles.markerName(g1) in markersIn(cloud), "g1 is marked: ${markersIn(cloud)}")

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
        assertEquals(setOf(StaleCloudFiles.markerName(own)), markersIn(cloud), "the interrupted one is marked")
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
        assertEquals(setOf(StaleCloudFiles.markerName(g1), StaleCloudFiles.markerName(lostGeneration)), markers)
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
        assertEquals(lostGeneration, a.state(SYNC_STATE_KS_RETIRE_LOST))

        b.syncOk()
        a.syncOk()
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST), "forgotten once a has left the lost generation")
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
        val (a, _, g1) = twoDevicesInOneGeneration(cloud, automaticSyncScopeFlow = net)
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
        assertTrue(StaleCloudFiles.markerName(g1) in markersIn(cloud))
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
        assertIs<Result.Err>(result, "the failed check is the sync's error")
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
