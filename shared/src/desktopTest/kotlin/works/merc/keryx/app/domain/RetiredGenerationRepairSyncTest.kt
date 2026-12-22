package works.merc.keryx.app.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.ErrorKind
import works.merc.keryx.app.core.KS_STALE_GENERATION_GRACE_MS
import works.merc.keryx.app.core.MILLIS_PER_DAY
import works.merc.keryx.app.core.NetworkCondition
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SchemaVersionException
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_AFTER_RECEIVE
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_LOST
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_LOST_AFTER_SEND
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_PENDING
import works.merc.keryx.app.core.SyncFileNames
import works.merc.keryx.app.core.SYNC_STATE_KS_TRAILING_RECEIVE
import works.merc.keryx.app.core.AppNotificationAction
import works.merc.keryx.app.insertFeed

/**
 * The self-repair of a pointer that names a retired generation ("Stale Generations and Archives" in
 * `docs/sync-architecture.md`): a sync whose listing shows the marker of the generation the pointer names — or
 * whose device lost the pointer write for it — replaces that generation as a reset does, and every device rejoins
 * the new one with a full send.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class RetiredGenerationRepairSyncTest : StaleCloudFilesSyncTestBase() {

    /** Replaces the pointer by one naming [generation], as an earlier build re-creating a removed pointer would. */
    private fun FakeCloudStorage.pointTo(generation: String) {
        files.remove(SYNC_POINTER_PATH.removePrefix("/"))
        put(SYNC_POINTER_PATH, SyncPointer.encode(generation).encodeToByteArray())
    }

    /**
     * Whether [name] is a marker that retires a generation this device lost the pointer write for: the fixed form, or —
     * once this device has left it after receiving from it — its receipt marker.
     */
    private fun isLostMarker(name: String): Boolean =
        StaleCloudFiles.markerGeneration(name)?.let { name == StaleCloudFiles.markerName(it) } == true ||
            SyncFileNames.receiptMarker(name) != null

    /**
     * The reported case: b holds a change only it sent into g1, a resets to g2 without having received it, and b
     * never syncs again. Thirty days on g1's files are deleted, then the pointer is removed and re-created naming g1
     * (what an earlier build left in g1 does). a's next sync sees g1's marker and replaces g1; b — still in g1 —
     * rejoins the new generation with a full send, so its change reaches a. The pointer then stays put.
     */
    @Test
    fun aPointerReCreatedForADeletedRetiredGenerationIsReplacedAndNothingIsLost() = runTest {
        val cloud = FakeCloudStorage()
        val b = device("b", cloud)
        val a = device("a", cloud)
        b.db.insertFeed("fb", now = 1)
        b.syncOk()
        val g1 = generationOf(cloud)
        a.db.insertFeed("fa", now = 2)
        a.syncOk()
        b.db.insertFeed("fbOnly", now = 3)
        b.syncOk()
        assertFalse(a.db.hasFeed("fbOnly"), "a never received b's change")

        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g2 = generationOf(cloud)
        assertEquals(setOf(StaleCloudFiles.markerName(g1, g2)), markersIn(cloud))

        // Thirty days on, g1's files go; then the pointer is re-created naming g1.
        now += KS_STALE_GENERATION_GRACE_MS + 60_000
        transportsOf(cloud, g1).forEach { cloud.files.remove(it) }
        cloud.pointTo(g1)

        now += 60_000
        val receives = a.repo.completedReceives.value.count
        a.syncOk()
        assertTrue(a.repo.completedReceives.value.count > receives, "a repair counts as a completed receive")
        val fresh = generationOf(cloud)
        assertTrue(fresh != g1 && fresh != g2, "a new generation: $fresh")
        assertEquals(fresh, a.generation())
        assertTrue(StaleCloudFiles.markerName(g1, fresh) in markersIn(cloud), "the replaced generation is marked: ${cloud.names()}")
        assertTrue(transportsOf(cloud, fresh).any { TransportFileName.parse(it)?.kind == TransportFileKind.BASE }, "its base")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))

        now += 60_000
        b.syncOk()
        assertEquals(fresh, b.generation(), "b rejoined the new generation")
        a.syncOk()
        val expected = setOf("fa", "fb", "fbOnly")
        assertEquals(expected, feedIds(a), "b's change reached a")
        assertEquals(expected, feedIds(b))

        a.syncOk()
        b.syncOk()
        assertEquals(fresh, generationOf(cloud), "no further replacement")
    }

    /**
     * A generation without a marker whose base the listing does not show yet (Drive's and OneDrive's lag) is
     * joined as usual: a missing base is never taken as a sign of retirement.
     */
    @Test
    fun aBaseHiddenByListingLagDoesNotTriggerARepair() = runTest {
        val cloud = FakeCloudStorage()
        val b = device("b", cloud)
        val a = device("a", cloud)
        b.db.insertFeed("fb", now = 1)
        // b's base and pointer are missed by the next two listings: b's own and a's first.
        cloud.listingDelay = { 2L }
        b.syncOk()
        cloud.listingDelay = { 0L }
        val g1 = generationOf(cloud)
        val base = transportsOf(cloud, g1).single()

        val listingsBefore = cloud.listings
        a.syncOk()
        assertEquals(listingsBefore + 1, cloud.listings, "a listed once")
        assertFalse(a.db.hasFeed("fb"), "the base was not listed yet")
        assertEquals(g1, generationOf(cloud), "the pointer is untouched")
        assertEquals(g1, a.generation())
        assertTrue(markersIn(cloud).isEmpty())
        assertEquals(setOf(g1), cloud.transportNames().map { it.generation }.toSet(), "no new generation")
        assertTrue(base in cloud.names())

        a.syncOk()
        assertTrue(a.db.hasFeed("fb"), "received once the base is listed")
        assertEquals(g1, generationOf(cloud))
    }

    /**
     * Two devices of this build detect the same retired generation at once: b's whole sync — and so its repair —
     * runs inside a's [SyncHookPoint.BEFORE_POINTER_REPLACE]. a's revision-checked write then conflicts: a marks the
     * generation it created as lost, keeps no pending retirement, and joins b's. Later syncs leave the pointer alone.
     */
    @Test
    fun concurrentRepairsSettleOnOneWinner() = runTest {
        val cloud = FakeCloudStorage()
        var inside: (suspend () -> Unit)? = null
        val a = device("a", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_POINTER_REPLACE) inside?.let { inside = null; it() }
        })
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        val g1 = generationOf(cloud)
        cloud.plantMarker(g1)

        var freshA: String? = null
        var freshB: String? = null
        inside = {
            freshA = a.generation()
            b.syncOk()
            freshB = generationOf(cloud)
        }
        now += 60_000
        a.syncOk()
        assertNull(inside, "b synced inside a's repair")
        val lost = checkNotNull(freshA)
        val winner = checkNotNull(freshB)
        assertTrue(winner != g1 && winner != lost, "b replaced g1 with its own generation")
        assertEquals(winner, generationOf(cloud))
        assertEquals(winner, a.generation(), "a joined the winner's generation")
        assertEquals(winner, b.generation())
        val markers = markersIn(cloud)
        assertTrue(StaleCloudFiles.markerName(lost) in markers, "a's lost generation is marked: $markers")
        assertTrue(StaleCloudFiles.markerName(g1, winner) in markers)
        assertFalse(StaleCloudFiles.markerName(g1, lost) in markers, "a's replacement never happened")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
        // a left its lost generation after receiving from it, so its receipt retires it and settles the record.
        assertTrue(retiredByReceipt(cloud, lost), "a's lost generation is retired by its receipt: ${cloud.names()}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST), "forgotten once its receipt is placed")

        b.syncOk()
        a.syncOk()
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST), "forgotten by a's next sync, in the winner's generation")
        b.syncOk()
        assertEquals(winner, generationOf(cloud), "no ping-pong")
        assertEquals(setOf("fa", "fb"), feedIds(a))
        assertEquals(setOf("fa", "fb"), feedIds(b))
    }

    /**
     * Two devices repair the same retired generation at once and, on Google Drive, both revision-checked pointer writes
     * pass: b's whole sync — its repair making g3 — runs inside a's [SyncHookPoint.BEFORE_POINTER_REPLACE], z joins g3
     * and sends a change, then a's write overwrites b's pointer unnoticed (g2). A repair's pointer names no replaced
     * generation (`"replaced":null`), so b — which believes its repair won — receives z's change from g3, marks g3 and
     * moves to g2; a device joining later gets the change although z never synced since.
     */
    @Test
    fun concurrentRepairsBothWrittenHaveTheOverwrittenGenerationReceivedFromAndMarked() = runTest {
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
            z.db.insertFeed("fz", now = 3)
            z.syncOk()
            assertEquals(g3, z.generation(), "z joined b's generation")
            z.db.insertFeed("fzLast", now = 4)
            z.syncOk()
            cloud.skipNextRevisionCheck = true
        }
        now += 60_000
        a.syncOk()
        assertNull(inside, "b repaired inside a's repair")
        val g2 = generationOf(cloud)
        val gb = checkNotNull(g3)
        assertTrue(g2 != g1 && g2 != gb && gb != g1, "a's write overwrote b's pointer: g1=$g1 g2=$g2 g3=$gb")
        assertEquals(g2, a.generation())
        assertEquals(gb, b.generation(), "b still believes its repair won")
        assertFalse(b.db.hasFeed("fzLast"), "b has not synced since z's change")

        now += 60_000
        b.syncOk()
        assertEquals(g2, b.generation(), "b moved to a's generation")
        assertTrue(b.db.hasFeed("fzLast"), "b received z's last change from g3 before leaving it")
        assertTrue(b.db.hasFeed("fz"))
        assertTrue(retiredByReceipt(cloud, gb), "g3 is retired by its receipt: ${cloud.names()}")

        a.syncOk()
        val c = device("c", cloud)
        c.syncOk()
        assertEquals(g2, c.generation())
        val expected = setOf("fa", "fb", "fz", "fzLast")
        assertEquals(expected, feedIds(c), "z's change reached a device joining later")
        assertEquals(expected, feedIds(a))
        assertEquals(g2, generationOf(cloud), "no further replacement")
        val pointer = Json.parseToJsonElement(cloud.bytesOf(SYNC_POINTER_PATH)!!.decodeToString()).jsonObject
        assertEquals(JsonNull, pointer["replaced"], "a repair's pointer names no replaced generation")
    }

    /** The pointer re-created naming the retired generation once more, after a repair, is repaired again. */
    @Test
    fun aPointerReCreatedAgainAfterARepairIsRepairedAgain() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val g1 = generationOf(cloud)
        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g2 = generationOf(cloud)

        now += 60_000
        cloud.pointTo(g1)
        a.syncOk()
        val f1 = generationOf(cloud)
        assertTrue(f1 != g1 && f1 != g2)

        now += 60_000
        cloud.pointTo(g1)
        a.syncOk()
        val f2 = generationOf(cloud)
        assertTrue(f2 != g1 && f2 != g2 && f2 != f1, "replaced again: $f2")
        assertEquals(f2, a.generation())
        assertTrue(markersIn(cloud).containsAll(setOf(StaleCloudFiles.markerName(g1, f1), StaleCloudFiles.markerName(g1, f2))))
        assertTrue(a.db.hasFeed("fa"))
    }

    /**
     * A repair is a full send, so an automatic sync on a metered network ("changes only") stops before it and
     * changes nothing in the cloud; the stop counts as one before the receive, so the next automatic sync there does
     * not even list the cloud. Once the network is unrestricted, the repair runs.
     */
    @Test
    fun aRepairWaitsForANetworkThatAllowsBulkTransfers() = runTest {
        val cloud = FakeCloudStorage()
        val net = Net()
        val a = device("a", cloud, automaticSyncScopeFlow = net.flow)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val g1 = generationOf(cloud)
        cloud.plantMarker(g1)
        net.set(METERED)

        now += 60_000
        val namesBefore = cloud.names()
        val writtenBefore = cloud.written.size
        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))
        assertTrue(a.repo.syncDeferredForNetwork.value, "deferred")
        assertEquals(g1, generationOf(cloud), "the pointer is untouched")
        assertEquals(writtenBefore, cloud.written.size, "nothing written: ${cloud.written.drop(writtenBefore)}")
        assertEquals(namesBefore, cloud.names())
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))

        val listingsBefore = cloud.listCount
        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))
        assertEquals(listingsBefore, cloud.listCount, "a deferral before the receive is not retried on the same network")

        net.set(NetworkCondition.UNRESTRICTED)
        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))
        val fresh = generationOf(cloud)
        assertNotEquals(g1, fresh, "repaired once the network allows it")
        assertTrue(StaleCloudFiles.markerName(g1, fresh) in markersIn(cloud))
        assertFalse(a.repo.syncDeferredForNetwork.value)
    }

    /**
     * A generation this device lost the pointer write for, whose marker could not be placed (so only
     * `ks_retire_lost` knows), is repaired when the pointer comes to name it — here rewritten in the fake cloud, as
     * Google Drive's duplicate pointer could leave it. a left it after receiving from it, so the repair places no
     * retirement marker for it: a's receipt naming the repair's generation retires it once that can be placed.
     */
    @Test
    fun aGenerationRecordedAsLostIsRepairedWithoutItsMarker() = runTest {
        val cloud = FakeCloudStorage()
        var inside: (suspend () -> Unit)? = null
        var failLostMarker = true
        val a = device("a", cloud, hook = { point, name ->
            if (point == SyncHookPoint.AFTER_SEND_UPLOAD) inside?.let { inside = null; it() }
            if (point == SyncHookPoint.BEFORE_RETIRED_MARKER && isLostMarker(name) && failLostMarker) {
                cloud.queueCreate(Result.Err(CloudStorageException("HTTP 500")))
            }
        })
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        b.db.insertFeed("fb", now = 2)
        val created = mutableListOf<String>()
        inside = { created += a.generation(); b.syncOk() }
        a.syncOk()
        val lost = created.single()
        val gb = generationOf(cloud)
        assertEquals(lost, a.state(SYNC_STATE_KS_RETIRE_LOST))
        assertTrue(markersIn(cloud).isEmpty())

        now += 60_000
        cloud.pointTo(lost)
        a.syncOk()
        val fresh = generationOf(cloud)
        assertTrue(fresh != lost && fresh != gb, "replaced: $fresh")
        assertEquals(fresh, a.generation())
        assertTrue(markersIn(cloud).isEmpty(), "no retirement marker for a generation retired by its receipt: ${markersIn(cloud)}")

        failLostMarker = false
        a.syncOk()
        assertEquals(setOf(fresh), receiptTargetsOf(cloud, lost), "the receipt names the replacement: ${cloud.names()}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))
        b.syncOk()
        a.syncOk()
        assertEquals(fresh, generationOf(cloud))
        assertEquals(setOf("fa", "fb"), feedIds(a))
        assertEquals(setOf("fa", "fb"), feedIds(b))
    }

    /**
     * A generation recorded as lost whose markers failed, and that this device left after receiving from it, is kept
     * recorded while the pointer names it, even once nothing fails any more: its step 1 places no marker for a generation
     * retired by its receipt, and no receipt is placed while the pointer names the generation, so the record alone makes
     * the sync repair the generation rather than rejoin it — placing no retirement marker for it. The next sync, whose
     * pointer names the replacement, places the receipt naming it and forgets the record.
     */
    @Test
    fun aLostGenerationIsKeptRecordedWhileThePointerNamesItEvenOnceItsMarkerIsPlaced() = runTest {
        val cloud = FakeCloudStorage()
        var inside: (suspend () -> Unit)? = null
        var failLostMarker = true
        val a = device("a", cloud, hook = { point, name ->
            if (point == SyncHookPoint.AFTER_SEND_UPLOAD) inside?.let { inside = null; it() }
            if (point == SyncHookPoint.BEFORE_RETIRED_MARKER && isLostMarker(name) && failLostMarker) {
                cloud.queueCreate(Result.Err(CloudStorageException("HTTP 500")))
            }
        })
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        b.db.insertFeed("fb", now = 2)
        val created = mutableListOf<String>()
        inside = { created += a.generation(); b.syncOk() }
        a.syncOk()
        val lost = created.single()
        val gb = generationOf(cloud)
        assertEquals(gb, a.generation(), "a joined b's generation")
        assertEquals(lost, a.state(SYNC_STATE_KS_RETIRE_LOST))
        assertTrue(markersIn(cloud).isEmpty())

        // The pointer comes to name the lost generation; nothing fails any more.
        now += 60_000
        cloud.pointTo(lost)
        failLostMarker = false
        a.syncOk()
        assertFalse(StaleCloudFiles.markerName(lost) in cloud.names(), "no fixed marker for a generation retired by its receipt")
        assertTrue(receiptTargetsOf(cloud, lost).isEmpty(), "no receipt while the pointer named it: ${cloud.names()}")
        val fresh = generationOf(cloud)
        assertTrue(fresh != lost && fresh != gb, "repaired rather than rejoined: $fresh")
        assertEquals(fresh, a.generation())
        assertFalse(StaleCloudFiles.markerName(lost, fresh) in markersIn(cloud), "no repair marker for it either: ${markersIn(cloud)}")
        assertEquals(lost, a.state(SYNC_STATE_KS_RETIRE_LOST), "still recorded")

        a.syncOk()
        assertEquals(setOf(fresh), receiptTargetsOf(cloud, lost), "the receipt names the replacement: ${cloud.names()}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST), "forgotten once the receipt is placed")
        b.syncOk()
        a.syncOk()
        assertEquals(fresh, generationOf(cloud))
        assertEquals(setOf("fa", "fb"), feedIds(a))
        assertEquals(setOf("fa", "fb"), feedIds(b))
    }

    /**
     * The replaced generation's files stay 30 days from the repair's pointer write, even when its only listed marker
     * is the earlier reset's, long past the grace period — the repair's own marker is removed here, as one that never
     * arrived. The repair left g1 after receiving from it, so a goes on receiving from it until its files may go: the
     * sync in which they may ends that, and the one after deletes them.
     */
    @Test
    fun theReplacedGenerationStaysThirtyDaysFromTheRepairsPointerWrite() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val g1 = generationOf(cloud)
        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g2 = generationOf(cloud)
        val g1Files = transportsOf(cloud, g1)
        val g2Files = transportsOf(cloud, g2)
        assertTrue(g1Files.isNotEmpty())

        now += 40 * MILLIS_PER_DAY
        cloud.pointTo(g1)
        a.syncOk()
        val fresh = generationOf(cloud)
        assertNotEquals(g1, fresh)
        val repairedAt = now
        cloud.files.remove(StaleCloudFiles.markerName(g1, fresh))
        assertEquals(setOf(StaleCloudFiles.markerName(g1, g2)), markersIn(cloud), "only the old marker, 40 days old")

        now = repairedAt + KS_STALE_GENERATION_GRACE_MS - 1
        a.syncOk()
        assertTrue(cloud.names().containsAll(g1Files), "kept until 30 days from the repair: ${cloud.names()}")
        assertTrue(staleDeletes.none { it in g1Files })

        now = repairedAt + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertTrue(cloud.names().containsAll(g1Files), "a's receiving from g1 ends in this sync, which keeps them: ${cloud.names()}")
        a.syncOk()
        assertTrue(cloud.names().none { it in g1Files }, "gone 30 days from the repair: ${cloud.names()}")
        assertTrue(cloud.names().containsAll(g2Files), "the unmarked generation stays")
        assertTrue(a.db.hasFeed("fa"))
    }

    /**
     * A repair whose pointer write fails without a conflict fails the sync. The pending retirement it recorded is
     * dropped by the next sync (the pointer does not name the generation it created), which repairs again.
     */
    @Test
    fun aRepairsFailedPointerWriteFailsTheSyncAndTheNextSyncRepairsAgain() = runTest {
        val cloud = FakeCloudStorage()
        var failWrite = true
        val a = device("a", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_POINTER_REPLACE && failWrite) {
                failWrite = false
                cloud.queueUpload(Result.Err(CloudStorageException("HTTP 500")))
            }
        })
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val g1 = generationOf(cloud)
        cloud.plantMarker(g1)

        now += 60_000
        assertIs<Result.Err>(a.repo.sync())
        assertFalse(failWrite)
        assertEquals(g1, generationOf(cloud), "the pointer was not replaced")
        val firstTry = a.generation()
        assertNotEquals(g1, firstTry)
        assertEquals("$g1|$firstTry", a.state(SYNC_STATE_KS_RETIRE_PENDING))

        now += 60_000
        a.syncOk()
        val fresh = generationOf(cloud)
        assertTrue(fresh != g1 && fresh != firstTry, "repaired again: $fresh")
        assertEquals(fresh, a.generation())
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
        assertTrue(StaleCloudFiles.markerName(g1, fresh) in markersIn(cloud))
        assertFalse(StaleCloudFiles.markerName(g1, firstTry) in markersIn(cloud), "the failed try retired nothing")
        assertTrue(a.db.hasFeed("fa"))
    }

    // ---- Receiving from the retired generation first ----

    /** [d]'s trailing-receive record. */
    private fun trailing(d: SyncDevice): Map<String, Set<String>> = TrailingReceiveRecord.decode(d.state(SYNC_STATE_KS_TRAILING_RECEIVE))

    /** Whether [d] was offered the cloud-data reset, or had its automatic syncs suspended. */
    private fun offeredAReset(d: SyncDevice): Boolean =
        d.repo.autoSyncSuspended.value || d.notificationCenter.items.value.any { it.action == AppNotificationAction.ResetCloudData }

    /** The `"replaced"` field of [cloud]'s pointer. */
    private fun pointerReplaced(cloud: FakeCloudStorage) =
        Json.parseToJsonElement(cloud.bytesOf(SYNC_POINTER_PATH)!!.decodeToString()).jsonObject["replaced"]

    /**
     * z sends a change into g1 and never syncs again; g1 is then marked retired. a's repair receives z's change from
     * g1 before replacing it, writes a pointer naming no replaced generation, marks g1 with its own marker, keeps no
     * pending retirement, and goes on receiving from g1 afterwards; a device joining the new generation gets z's change.
     */
    @Test
    fun aRepairReceivesFromTheRetiredGenerationFirst() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        val z = device("z", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        z.db.insertFeed("fz", now = 2)
        z.syncOk()
        a.syncOk()
        z.db.insertFeed("fzLast", now = 3)
        z.syncOk()
        val g1 = generationOf(cloud)
        cloud.plantMarker(g1)

        now += 60_000
        a.syncOk()
        val fresh = generationOf(cloud)
        assertNotEquals(g1, fresh, "repaired")
        assertEquals(fresh, a.generation())
        assertTrue(a.db.hasFeed("fzLast"), "z's last change was received from g1 before the repair")
        assertEquals(JsonNull, pointerReplaced(cloud), "a repair's pointer names no replaced generation")
        assertTrue(StaleCloudFiles.markerName(g1, fresh) in markersIn(cloud), "g1 is marked by the repair: ${markersIn(cloud)}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
        assertTrue(g1 in trailing(a), "a goes on receiving from g1: ${trailing(a)}")

        val c = device("c", cloud)
        c.syncOk()
        assertEquals(fresh, c.generation())
        assertEquals(setOf("fa", "fz", "fzLast"), feedIds(c), "z's change reached the new generation")
    }

    /**
     * The name lookup misses the pointer twice in one sync of a (its revision lookup too): a takes the pointer as absent,
     * receives from g1, records it as lost and creates g2 — whose pointer creation conflicts with the pointer still there —
     * then, absent once more, leaves g2 for g3 the same way; its last attempt reads the pointer, naming g1, joins it and
     * repairs it, since g1 is recorded as lost. c sends a change into g1 right after a's first receive from it (inside
     * a's [SyncHookPoint.BEFORE_LEAVING_JOIN] for g1) and never syncs again. The repair receives from g1 first, so the
     * change is in a and reaches a device joining later.
     */
    @Test
    fun twoSpuriousPointerAbsencesInOneSyncLoseNoChange() = runTest {
        val cloud = FakeCloudStorage()
        var inside: (suspend () -> Unit)? = null
        var g1 = ""
        val a = device("a", cloud, hook = { point, name ->
            if (point == SyncHookPoint.BEFORE_LEAVING_JOIN && name == g1) inside?.let { inside = null; it() }
        })
        val c = device("c", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        c.db.insertFeed("fc", now = 2)
        c.syncOk()
        a.syncOk()
        g1 = generationOf(cloud)

        var spurious = 2
        var cSyncing = false
        cloud.metadataHook = { path ->
            if (path == SYNC_POINTER_PATH && spurious > 0 && !cSyncing) {
                spurious--
                cloud.queueMetadata(Result.Ok(null))
                if (a.pointerRev() != null) cloud.queueMetadataListed(Result.Ok(null))
            }
        }
        inside = {
            cSyncing = true
            c.db.insertFeed("fcLate", now = 3)
            c.syncOk()
            cSyncing = false
        }

        now += 60_000
        a.syncOk()
        assertNull(inside, "c sent its change inside a's leaving of g1")
        assertEquals(0, spurious, "the pointer looked absent twice")
        val fresh = generationOf(cloud)
        assertNotEquals(g1, fresh, "g1 was repaired")
        assertEquals(fresh, a.generation())
        assertTrue(a.db.hasFeed("fcLate"), "the repair received c's change from g1")

        cloud.metadataHook = null
        val d = device("d", cloud)
        d.syncOk()
        assertEquals(setOf("fa", "fc", "fcLate"), feedIds(d), "c's change reached a device joining later")
    }

    /**
     * As [twoSpuriousPointerAbsencesInOneSyncLoseNoChange]: a left g1 after receiving from it, recording it to be retired by
     * its receipt, and its last attempt repairs g1, which the pointer names again. The repair places no retirement marker
     * for g1 — which would let g1's files go 30 days later whatever became of the send carrying what a received there — but
     * records g1 to wait for a's receipt naming the repair's generation. a's next sync, its send gone out and every listed
     * file of g1 received, places that receipt and forgets every record that kept g1 waiting.
     */
    @Test
    fun aRepairOfAGenerationAwaitingThisDevicesReceiptRetiresItByThatReceipt() = runTest {
        val cloud = FakeCloudStorage()
        var inside: (suspend () -> Unit)? = null
        var g1 = ""
        val a = device("a", cloud, hook = { point, name ->
            if (point == SyncHookPoint.BEFORE_LEAVING_JOIN && name == g1) inside?.let { inside = null; it() }
        })
        val c = device("c", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        c.db.insertFeed("fc", now = 2)
        c.syncOk()
        a.syncOk()
        g1 = generationOf(cloud)

        var spurious = 2
        var cSyncing = false
        cloud.metadataHook = { path ->
            if (path == SYNC_POINTER_PATH && spurious > 0 && !cSyncing) {
                spurious--
                cloud.queueMetadata(Result.Ok(null))
                if (a.pointerRev() != null) cloud.queueMetadataListed(Result.Ok(null))
            }
        }
        inside = {
            cSyncing = true
            c.db.insertFeed("fcLate", now = 3)
            c.syncOk()
            cSyncing = false
        }

        now += 60_000
        a.syncOk()
        cloud.metadataHook = null
        assertNull(inside, "c sent its change inside a's leaving of g1")
        assertEquals(0, spurious, "the pointer looked absent twice")
        val fresh = generationOf(cloud)
        assertNotEquals(g1, fresh, "g1 was repaired")
        assertEquals(fresh, a.generation())
        assertTrue(markersIn(cloud).none { StaleCloudFiles.markerGeneration(it) == g1 }, "no retirement marker for g1: ${markersIn(cloud)}")
        val waiting = a.state(SYNC_STATE_KS_RETIRE_AFTER_RECEIVE).orEmpty()
        assertTrue(g1 in waiting && fresh in waiting, "g1 waits for a's receipt naming $fresh: $waiting")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))

        now += 60_000
        a.syncOk()
        assertTrue(
            cloud.names().any { SyncFileNames.receiptMarker(it)?.let { r -> r.generation == g1 && r.into == fresh } == true },
            "a's receipt retires g1: ${cloud.names()}",
        )
        assertTrue(markersIn(cloud).none { StaleCloudFiles.markerGeneration(it) == g1 }, "still no retirement marker for g1")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_AFTER_RECEIVE), "settled by the receipt")
        assertFalse(g1 in a.state(SYNC_STATE_KS_RETIRE_LOST_AFTER_SEND).orEmpty(), "settled by the receipt")
        assertFalse(g1 in a.state(SYNC_STATE_KS_RETIRE_LOST).orEmpty(), "settled by the receipt")

        val d = device("d", cloud)
        d.syncOk()
        assertEquals(setOf("fa", "fc", "fcLate"), feedIds(d), "c's change reached a device joining later")
    }

    /**
     * g1 holds an unusable delta when it is repaired: the repair's receive stops on it, and g1 is replaced all the same,
     * with no reset offered. b's later change, fetched together with the unusable file, is not merged; a valid delta
     * whose name sorts after the unusable one is received by a's trailing receive in a later sync.
     */
    @Test
    fun aRepairOverUnusableDataReplacesAllTheSame() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        val g1 = generationOf(cloud)
        val unusableDevice = "ffffffff-ffff-4fff-bfff-ffffffffffff"
        cloud.put(TransportFileName(g1, TransportFileKind.DELTA, unusableDevice, 1, now, "0123456789ab").fileName, "not gzip".encodeToByteArray())
        cloud.plantDelta(g1, unusableDevice, 2, feedRow("fAfter"))
        cloud.plantMarker(g1)

        now += 60_000
        a.syncOk()
        val fresh = generationOf(cloud)
        assertNotEquals(g1, fresh, "repaired despite the unusable file")
        assertEquals(fresh, a.generation())
        assertFalse(offeredAReset(a))
        assertTrue(StaleCloudFiles.markerName(g1, fresh) in markersIn(cloud))

        now += 60_000
        a.syncOk()
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fAfter"), "the delta after the unusable file is received later")
        assertFalse(offeredAReset(a))
        val c = device("c", cloud)
        c.syncOk()
        assertTrue(c.db.hasFeed("fAfter"), "${feedIds(c)}")
    }

    /**
     * g1 holds a delta of a newer transport schema when it is marked: the repair's receive stops on it, and unlike
     * unusable data or a failed download it fails the sync with [SchemaVersionException] — the "update the app" case —
     * rather than repairing past a file this build could never merge. Nothing is written to the cloud, a stays in g1, no
     * reset is offered, and nothing is recorded for receiving afterwards.
     */
    @Test
    fun aRepairOverANewerTransportFileAsksForAnUpdate() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        val g1 = generationOf(cloud)
        val (newer, newerBytes) = SyncFiles.transportFile(
            TransportMeta(g1, TransportFileKind.DELTA, ids(), 1, now),
            "PRAGMA user_version = ${TransportSchema.VERSION + 1}",
        )
        cloud.put(newer.fileName, newerBytes)
        cloud.plantMarker(g1)

        now += 60_000
        val writtenBefore = cloud.written.size
        val result = a.repo.sync()
        assertIs<Result.Err>(result, "$result")
        assertIs<SchemaVersionException>(result.exception)
        assertEquals(g1, generationOf(cloud), "the pointer is untouched")
        assertEquals(g1, a.generation())
        assertEquals(writtenBefore, cloud.written.size, "nothing written: ${cloud.written.drop(writtenBefore)}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
        assertTrue(trailing(a).isEmpty(), "${trailing(a)}")
        assertFalse(offeredAReset(a))
    }

    /**
     * g1 holds a corrupt base and a delta of a newer transport schema when it is marked. The repair's receive, bases
     * first, stops on the corrupt base without reaching the newer delta, and replaces g1 all the same. The next sync's
     * trailing receive records the corrupt base as seen, merged not at all; the one after meets the newer delta, leaves it
     * unseen and asks for an update — [SchemaVersionException], no reset offered.
     */
    @Test
    fun aNewerFileARepairDidNotReachAsksForAnUpdateLaterWithoutAReset() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val g1 = generationOf(cloud)
        val corruptBase = TransportFileName(g1, TransportFileKind.BASE, "00000000-0000-4000-8000-000000000000", 1, now, "0123456789ab").fileName
        cloud.put(corruptBase, "not gzip".encodeToByteArray())
        val (newer, newerBytes) = SyncFiles.transportFile(
            TransportMeta(g1, TransportFileKind.DELTA, ids(), 1, now),
            "PRAGMA user_version = ${TransportSchema.VERSION + 1}",
        )
        cloud.put(newer.fileName, newerBytes)
        cloud.plantMarker(g1)

        now += 60_000
        a.syncOk()
        val fresh = generationOf(cloud)
        assertNotEquals(g1, fresh, "repaired despite the corrupt base")
        assertFalse(offeredAReset(a))
        assertFalse(newer.fileName in trailing(a).getValue(g1), "${trailing(a)}")

        now += 60_000
        a.syncOk()
        assertTrue(corruptBase in trailing(a).getValue(g1), "the corrupt base is recorded as seen: ${trailing(a)}")
        assertFalse(offeredAReset(a))

        now += 60_000
        val result = a.repo.sync()
        assertIs<Result.Err>(result, "$result")
        assertIs<SchemaVersionException>(result.exception)
        assertEquals(ErrorKind.SCHEMA_VERSION, a.repo.lastSyncError.value)
        assertFalse(offeredAReset(a))
        assertFalse(newer.fileName in trailing(a).getValue(g1), "the newer delta stays unseen: ${trailing(a)}")
        assertEquals(fresh, generationOf(cloud))
    }

    /**
     * The repair's receive from g1 fails on a download (a queued 503): the repair goes on all the same, and the delta it
     * could not download — z's last change, z never syncing again — is received from g1 by a's next sync and reaches
     * a device joining later.
     */
    @Test
    fun aRepairWhoseReceiveFailsStillRepairsAndReceivesTheRestLater() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        val z = device("z", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        z.db.insertFeed("fz", now = 2)
        z.syncOk()
        a.syncOk()
        z.db.insertFeed("fzLast", now = 3)
        z.syncOk()
        val g1 = generationOf(cloud)
        cloud.plantMarker(g1)
        var failed = false
        cloud.downloadHook = { name ->
            if (!failed && name.startsWith("ks-$g1-d-")) {
                failed = true
                cloud.queueDownload(Result.Err(CloudStorageException("HTTP 503")))
            }
        }

        now += 60_000
        a.syncOk()
        assertTrue(failed, "the receive's download failed")
        val fresh = generationOf(cloud)
        assertNotEquals(g1, fresh, "repaired all the same")
        assertEquals(fresh, a.generation())
        assertFalse(a.db.hasFeed("fzLast"))
        assertTrue(StaleCloudFiles.markerName(g1, fresh) in markersIn(cloud))

        cloud.downloadHook = null
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fzLast"), "received from g1 by the next sync")
        val c = device("c", cloud)
        c.syncOk()
        assertEquals(setOf("fa", "fz", "fzLast"), feedIds(c))
    }

    /**
     * The network turns metered ("changes only") during the repair's receive — after its listing, with only a delta to
     * receive, which a metered network allows. The automatic sync stops before the replacement's full send: the pointer
     * and a's generation are left as they were and no base is uploaded, while the delta the receive merged stays. Once
     * unrestricted, the repair runs.
     */
    @Test
    fun aRepairStopsBeforeItsReplacementWhenTheNetworkTurnsMeteredDuringItsReceive() = runTest {
        val cloud = FakeCloudStorage()
        val net = Net()
        val a = device("a", cloud, automaticSyncScopeFlow = net.flow)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val g1 = generationOf(cloud)
        cloud.plantDelta(g1, ids(), 1, feedRow("fx"))
        cloud.plantMarker(g1)
        var listings = 0
        cloud.listHook = { if (++listings == 2) net.set(METERED) }

        now += 60_000
        val writtenBefore = cloud.written.size
        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))
        assertEquals(2, listings, "the repair listed g1 for its receive")
        assertTrue(a.repo.syncDeferredForNetwork.value, "deferred")
        assertEquals(g1, generationOf(cloud), "the pointer is untouched")
        assertEquals(g1, a.generation())
        assertEquals(writtenBefore, cloud.written.size, "nothing written, no base uploaded: ${cloud.written.drop(writtenBefore)}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
        assertTrue(a.db.hasFeed("fx"), "the delta the receive merged stays")

        cloud.listHook = null
        net.set(NetworkCondition.UNRESTRICTED)
        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))
        val fresh = generationOf(cloud)
        assertNotEquals(g1, fresh, "repaired once the network allows it")
        assertTrue(StaleCloudFiles.markerName(g1, fresh) in markersIn(cloud))
        assertFalse(a.repo.syncDeferredForNetwork.value)
    }

    /**
     * The network turns metered ("changes only") between the repair's own gate and its receive's base download (at
     * the receive's listing): the automatic sync stops before the download, having written nothing and left the
     * pointer and a's generation as they were. Once unrestricted, the repair receives the base and replaces g1.
     */
    @Test
    fun aRepairStopsBeforeTheBaseDownloadOnAMeteredNetwork() = runTest {
        val cloud = FakeCloudStorage()
        val net = Net()
        val a = device("a", cloud, automaticSyncScopeFlow = net.flow)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val g1 = generationOf(cloud)
        val x = ids()
        val base = cloud.plantBase(g1, x, mapOf(x to 1L), feedRow("fx")).fileName
        cloud.plantMarker(g1)
        var listings = 0
        cloud.listHook = { if (++listings == 2) net.set(METERED) }
        val downloaded = mutableListOf<String>()
        cloud.downloadHook = { name -> downloaded += name }

        now += 60_000
        val namesBefore = cloud.names()
        val writtenBefore = cloud.written.size
        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))
        assertEquals(2, listings, "the repair listed g1 for its receive")
        assertTrue(a.repo.syncDeferredForNetwork.value, "deferred")
        assertEquals(g1, generationOf(cloud), "the pointer is untouched")
        assertEquals(g1, a.generation())
        assertEquals(writtenBefore, cloud.written.size, "nothing written: ${cloud.written.drop(writtenBefore)}")
        assertEquals(namesBefore, cloud.names())
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
        assertFalse(a.db.hasFeed("fx"))
        assertFalse(base in downloaded, "the metered attempt never requested the base: $downloaded")

        cloud.listHook = null
        net.set(NetworkCondition.UNRESTRICTED)
        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))
        val fresh = generationOf(cloud)
        assertNotEquals(g1, fresh, "repaired once the network allows it")
        assertTrue(a.db.hasFeed("fx"), "the base was received before the repair")
        assertTrue(base in downloaded, "the unrestricted retry downloaded the base: $downloaded")
        assertFalse(a.repo.syncDeferredForNetwork.value)
    }
}
