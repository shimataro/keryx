package works.merc.keryx.app.domain

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KS_STALE_GENERATION_GRACE_MS
import works.merc.keryx.app.core.MILLIS_PER_DAY
import works.merc.keryx.app.core.NetworkCondition
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_STALE_SEEN
import works.merc.keryx.app.core.SYNC_STATE_LAST_SYNCED_AT
import works.merc.keryx.app.core.cloudBackupPath
import works.merc.keryx.app.insertFeed
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A sync deleting cloud files of no current use — another generation's transport files and `.bak`
 * archives — once they are [KS_STALE_GENERATION_GRACE_MS] old by both clocks ("Stale generations and
 * archives" in `docs/sync-architecture.md`), end to end against [FakeCloudStorage].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StaleCloudFilesSyncTest {

    private val devices = mutableListOf<SyncDevice>()

    private var now = 1_700_000_000_000L
    private val clock = Clock { now }
    private val ids = idSource(Random(7))

    /** The names [SyncHookPoint.BEFORE_STALE_DELETE] announced, in order. */
    private val staleDeletes = mutableListOf<String>()

    @AfterTest
    fun tearDown() {
        devices.forEach { it.close() }
    }

    /** The same as [staleDeletes], each with the label of the device that announced it. */
    private val staleDeletesBy = mutableListOf<Pair<String, String>>()

    private fun TestScope.device(
        label: String,
        cloud: FakeCloudStorage,
        compactionAllowed: () -> Boolean = { true },
        onStaleDelete: suspend (String) -> Unit = {},
        automaticSyncScopeFlow: () -> Flow<AutoSyncScope> = { flowOf(AutoSyncScope.FULL) },
        hook: suspend (SyncHookPoint, String) -> Unit = { _, _ -> },
    ): SyncDevice =
        SyncDevice(
            label, cloud, clock, backgroundScope, ids,
            compactionAllowed = compactionAllowed,
            automaticSyncScopeFlow = automaticSyncScopeFlow,
        ).also { d ->
            d.repo.testHook = { point, name ->
                if (point == SyncHookPoint.BEFORE_STALE_DELETE) {
                    staleDeletes += name
                    staleDeletesBy += label to name
                    onStaleDelete(name)
                }
                hook(point, name)
            }
            devices += d
        }

    /** The names [label]'s syncs announced deleting. */
    private fun deletedBy(label: String) = staleDeletesBy.filter { it.first == label }.map { it.second }

    /** [d]'s stored sightings (`ks_stale_seen`). */
    private fun seen(d: SyncDevice): Map<String, Long> = StaleCloudFiles.decode(d.state(SYNC_STATE_KS_STALE_SEEN))

    private fun feedIds(d: SyncDevice): Set<String> =
        d.db.feedsQueries.getAllIncludingDeleted().executeAsList().filter { it.deleted_at == null }.map { it.id }.toSet()

    private suspend fun SyncDevice.syncOk() {
        val result = repo.sync()
        assertIs<Result.Ok<Unit>>(result, "$label: $result")
    }

    private fun bakName(createdAt: Long) = cloudBackupPath(createdAt).removePrefix("/")

    private fun transportsOf(cloud: FakeCloudStorage, generation: String) =
        cloud.transportNames().filter { it.generation == generation }.map { it.fileName }.toSet()

    /** Plants a file of [generation] whose name says it was created at [createdAt] (never downloaded). */
    private fun FakeCloudStorage.plantNamed(generation: String, createdAt: Long): String {
        val name = TransportFileName(generation, TransportFileKind.BASE, ids(), 1, createdAt, "0123456789ab").fileName
        put(name, byteArrayOf(1))
        return name
    }

    /**
     * Device a syncs, a `.bak` is planted, then a resets: the first generation's files and the `.bak`
     * are of no current use. Returns the device and those files.
     */
    private suspend fun TestScope.afterReset(
        cloud: FakeCloudStorage,
        compactionAllowed: () -> Boolean = { true },
        onStaleDelete: suspend (String) -> Unit = {},
        automaticSyncScopeFlow: () -> Flow<AutoSyncScope> = { flowOf(AutoSyncScope.FULL) },
    ): Pair<SyncDevice, Set<String>> {
        val a = device("a", cloud, compactionAllowed, onStaleDelete, automaticSyncScopeFlow)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val oldGeneration = generationOf(cloud)
        a.db.insertFeed("fb", now = 2)
        a.syncOk()
        val bak = bakName(now - MILLIS_PER_DAY)
        cloud.put(bak, byteArrayOf(2))
        val oldFiles = transportsOf(cloud, oldGeneration) + bak
        assertTrue(oldFiles.size >= 3, "a base, a delta and the .bak: $oldFiles")

        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        assertNotEquals(oldGeneration, generationOf(cloud))
        return a to oldFiles
    }

    // ---- The grace period ----

    @Test
    fun anOldGenerationAndABackupGoOnceThirtyDaysHavePassedSinceFirstSeen() = runTest {
        val cloud = FakeCloudStorage()
        val (a, oldFiles) = afterReset(cloud)

        now += 60_000
        val firstSeen = now
        a.syncOk()
        assertTrue(cloud.names().containsAll(oldFiles), "kept right after the reset")
        assertTrue(a.state(SYNC_STATE_KS_STALE_SEEN)!!.isNotEmpty())

        now = firstSeen + KS_STALE_GENERATION_GRACE_MS - 1
        a.syncOk()
        assertTrue(cloud.names().containsAll(oldFiles), "kept one millisecond before the grace period ends")
        assertEquals(emptyList(), staleDeletes)

        now = firstSeen + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertEquals(oldFiles.sorted(), staleDeletes, "every stale file, in name order")
        assertTrue(cloud.names().none { it in oldFiles }, "deleted: ${cloud.names()}")
        val current = generationOf(cloud)
        assertTrue(transportsOf(cloud, current).isNotEmpty(), "the current generation stays")

        a.syncOk()
        assertNull(a.state(SYNC_STATE_KS_STALE_SEEN), "sightings of deleted files are dropped")
    }

    @Test
    fun aFileFirstSeenRecentlySurvivesHoweverOldItsNameSays() = runTest {
        // The writer's clock ran far behind: the name claims a year ago, but this device first saw it now.
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.syncOk()
        val bak = bakName(now - 365 * MILLIS_PER_DAY)
        cloud.put(bak, byteArrayOf(1))

        val firstSeen = now
        a.syncOk()
        assertTrue(bak in cloud.names())

        now = firstSeen + KS_STALE_GENERATION_GRACE_MS - 1
        a.syncOk()
        assertTrue(bak in cloud.names(), "only $now - $firstSeen since this device first saw it")

        now = firstSeen + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertTrue(bak !in cloud.names())
        assertEquals(listOf(bak), staleDeletes)
    }

    @Test
    fun aFileSeenLongAgoSurvivesWhileItsNameIsRecent() = runTest {
        // The writer's clock ran ahead: this device has known the file for 30 days, but its name says 10.
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.syncOk()
        val firstSeen = now
        val other = ids()
        val named = cloud.plantNamed(other, createdAt = firstSeen + 20 * MILLIS_PER_DAY)
        a.syncOk()

        now = firstSeen + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertTrue(named in cloud.names(), "its name says it is only 10 days old")

        now = firstSeen + 20 * MILLIS_PER_DAY + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertTrue(named !in cloud.names())
        assertEquals(listOf(named), staleDeletes)
    }

    // ---- What is never deleted ----

    @Test
    fun theCurrentGenerationThePointerTheStubAndForeignFilesAreNeverDeleted() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        a.db.insertFeed("fb", now = 2)
        a.syncOk()
        val current = generationOf(cloud)
        val currentFiles = transportsOf(cloud, current)
        val stale = cloud.plantNamed(ids(), createdAt = now - 365 * MILLIS_PER_DAY)
        cloud.put(CLOUD_DB_GZ_NAME, PreDeltaFiles.stub())
        val foreign = listOf(
            "notes.txt",
            bakName(now - 365 * MILLIS_PER_DAY) + ".txt",
            "keryx-20230231-000000.db.gz.bak",
            "keryx-20230101-000000-0.db.gz.bak",
        )
        foreign.forEach { cloud.put(it, byteArrayOf(9)) }
        a.syncOk()

        now += 2 * KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        a.syncOk()

        assertEquals(listOf(stale), staleDeletes, "only the other generation's file")
        assertEquals(current, generationOf(cloud))
        assertTrue(SYNC_POINTER_PATH.removePrefix("/") in cloud.names())
        assertTrue(PreDeltaFiles.isStub(cloud.bytesOf(CLOUD_DB_GZ_NAME)), "the stub stays")
        assertTrue(cloud.names().containsAll(foreign), "${cloud.names()}")
        assertTrue(transportsOf(cloud, current).isNotEmpty())
        assertTrue(staleDeletes.none { it in currentFiles })
    }

    // ---- Guards ----

    @Test
    fun aPointerChangedDuringTheSyncDeletesNothing() = runTest {
        val cloud = FakeCloudStorage()
        val (a, oldFiles) = afterReset(cloud)
        now += 60_000
        a.syncOk()
        now += KS_STALE_GENERATION_GRACE_MS

        // Another device rewrites the pointer once this sync has listed: the re-read before deleting
        // sees a revision other than the one this sync read.
        val listingsBefore = cloud.listings
        var rewritten = false
        cloud.metadataHook = { path ->
            if (path == SYNC_POINTER_PATH && !rewritten && cloud.listings > listingsBefore) {
                rewritten = true
                cloud.put(SYNC_POINTER_PATH, cloud.bytesOf(SYNC_POINTER_PATH)!!, rev = "another-device")
            }
        }
        a.syncOk()
        assertTrue(rewritten, "the pointer is read again after the listing")
        assertEquals(emptyList(), staleDeletes)
        assertTrue(cloud.names().containsAll(oldFiles))

        cloud.metadataHook = null
        a.syncOk()
        assertEquals(oldFiles.sorted(), staleDeletes, "the next sync, reading the new revision, deletes them")
    }

    @Test
    fun nothingIsDeletedWhileCompactionIsNotAllowed() = runTest {
        val cloud = FakeCloudStorage()
        var allowed = true
        val (a, oldFiles) = afterReset(cloud, compactionAllowed = { allowed })
        now += 60_000
        a.syncOk()
        now += KS_STALE_GENERATION_GRACE_MS

        allowed = false
        val metadataBefore = cloud.metadataCount
        a.syncOk()
        assertEquals(emptyList(), staleDeletes)
        assertTrue(cloud.names().containsAll(oldFiles))
        assertEquals(2, cloud.metadataCount - metadataBefore, "the pointer is not read again either")

        allowed = true
        a.syncOk()
        assertEquals(oldFiles.sorted(), staleDeletes)
    }

    @Test
    fun aFailedDeletionDoesNotFailTheSync() = runTest {
        val cloud = FakeCloudStorage()
        var failed: String? = null
        val (a, oldFiles) = afterReset(cloud, onStaleDelete = { name ->
            if (failed == null) {
                failed = name
                cloud.queueDelete(Result.Err(CloudStorageException("HTTP 500")))
            }
        })
        now += 60_000
        a.syncOk()
        now += KS_STALE_GENERATION_GRACE_MS

        a.syncOk()
        assertEquals(now.toString(), a.state(SYNC_STATE_LAST_SYNCED_AT), "the sync completed")
        val first = failed!!
        assertTrue(first in cloud.names(), "the failed one stays")
        assertTrue(cloud.names().none { it in oldFiles - first }, "the others are still deleted")

        a.syncOk()
        assertTrue(first !in cloud.names(), "a later sync tries again")
    }

    @Test
    fun aSyncThatFailsBeforeTheEndDeletesNothing() = runTest {
        val cloud = FakeCloudStorage()
        val (a, oldFiles) = afterReset(cloud)
        now += 60_000
        a.syncOk()
        now += KS_STALE_GENERATION_GRACE_MS

        // The listing succeeds; sending the local change then fails.
        a.db.insertFeed("fc", now = 3)
        cloud.queueCreate(Result.Err(CloudStorageException("HTTP 500")))
        assertIs<Result.Err>(a.repo.sync())
        assertEquals(emptyList(), staleDeletes)
        assertTrue(cloud.names().containsAll(oldFiles))

        a.syncOk()
        assertEquals(oldFiles.sorted(), staleDeletes)
    }

    // ---- Cost ----

    @Test
    fun aSyncWithNothingToDeleteIssuesNoExtraRequests() = runTest {
        val cloud = FakeCloudStorage()
        val (a, oldFiles) = afterReset(cloud)
        now += 60_000
        a.syncOk()

        val before = listOf(cloud.metadataCount, cloud.listCount, cloud.downloadCount, cloud.createCount + cloud.uploadCount, cloud.deleteCount)
        a.syncOk()
        val after = listOf(cloud.metadataCount, cloud.listCount, cloud.downloadCount, cloud.createCount + cloud.uploadCount, cloud.deleteCount)
        assertEquals(
            listOf(2, 1, 0, 0, 0),
            after.zip(before) { x, y -> x - y },
            "the pointer's and keryx.db.gz's metadata and one listing (metadata, list, download, write, delete)",
        )
        assertTrue(cloud.names().containsAll(oldFiles))
    }

    @Test
    fun aSyncThatDeletesReadsThePointerOnceMore() = runTest {
        val cloud = FakeCloudStorage()
        val (a, oldFiles) = afterReset(cloud)
        now += 60_000
        a.syncOk()
        now += KS_STALE_GENERATION_GRACE_MS

        val metadataBefore = cloud.metadataCount
        val pointerChecksBefore = cloud.pointerChecks
        val listBefore = cloud.listCount
        a.syncOk()
        assertEquals(oldFiles.sorted(), staleDeletes)
        assertEquals(3, cloud.metadataCount - metadataBefore)
        assertEquals(2, cloud.pointerChecks - pointerChecksBefore)
        assertEquals(1, cloud.listCount - listBefore)
    }

    // ---- Follow-up cases ----

    @Test
    fun aBackupWithATakenNameSuffixIsDeleted() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.syncOk()
        val suffixed = bakName(now - MILLIS_PER_DAY).removeSuffix(".db.gz.bak") + "-1.db.gz.bak"
        cloud.put(suffixed, byteArrayOf(1))
        val firstSeen = now
        a.syncOk()
        assertEquals(firstSeen, seen(a)[suffixed], "a `-N` archive is a candidate")

        now = firstSeen + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertEquals(listOf(suffixed), staleDeletes)
        assertTrue(suffixed !in cloud.names())
    }

    /**
     * A reset only ever points at a fresh generation, so the pointer cannot move back to an earlier one.
     * What can happen is a generation listed as a candidate becoming current: device b lists a's new
     * base while a's reset is between uploading it and writing the pointer (forced from a's
     * [SyncHookPoint.AFTER_SEND_UPLOAD]). Once b joins it, its sightings go; once another reset moves
     * the pointer away from it, its wait starts over from b's next listing, not from the earlier sighting.
     */
    @Test
    fun aCandidateThatBecomesCurrentLosesItsSightingsAndWaitsAfreshOnceNoLongerCurrent() = runTest {
        val cloud = FakeCloudStorage()
        var duringReset: (suspend () -> Unit)? = null
        val a = device("a", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.AFTER_SEND_UPLOAD) duringReset?.let { duringReset = null; it() }
        })
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.syncOk()
        val g1 = generationOf(cloud)

        now += 60_000
        val t1 = now
        duringReset = { b.syncOk() }
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        assertNull(duringReset, "b synced while a's reset was between its base and the pointer")
        val g2 = generationOf(cloud)
        assertNotEquals(g1, g2)
        val g2Base = transportsOf(cloud, g2).single()
        assertEquals(t1, seen(b)[g2Base], "b listed the generation being created as a candidate")

        now += 60_000
        b.syncOk() // joins g2
        assertTrue(seen(b).keys.none { TransportFileName.parse(it)?.generation == g2 }, "current: no sightings ${seen(b)}")
        assertTrue(transportsOf(cloud, g1).all { seen(b)[it] == now }, "the old generation is now the candidate")

        now = t1 + 20 * MILLIS_PER_DAY
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g3 = generationOf(cloud)
        assertTrue(g3 != g1 && g3 != g2, "a reset names a fresh generation")
        b.syncOk() // joins g3; g2 is a candidate again
        val g2Files = transportsOf(cloud, g2)
        assertTrue(g2Base in g2Files)
        assertTrue(g2Files.all { seen(b)[it] == now }, "the wait starts over: ${seen(b)}")

        // Past 30 days from b's first sighting of g2's base (t1): kept, since that sighting was dropped.
        now = t1 + KS_STALE_GENERATION_GRACE_MS + 60_000
        b.syncOk()
        assertTrue(transportsOf(cloud, g1).isEmpty(), "g1 went: ${cloud.names()}")
        assertTrue(deletedBy("b").none { TransportFileName.parse(it)?.generation == g2 }, "${deletedBy("b")}")
        assertTrue(cloud.names().containsAll(g2Files))

        now = t1 + 20 * MILLIS_PER_DAY + KS_STALE_GENERATION_GRACE_MS
        b.syncOk()
        assertTrue(cloud.names().none { it in g2Files }, "30 days after the new sighting: ${cloud.names()}")
    }

    @Test
    fun aDisconnectClearsTheSightingsAndTheWaitStartsOverAfterReconnecting() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.syncOk()
        val bak = bakName(now - 365 * MILLIS_PER_DAY)
        cloud.put(bak, byteArrayOf(1))
        val firstSeen = now
        a.syncOk()
        now = firstSeen + 29 * MILLIS_PER_DAY
        a.syncOk()
        assertEquals(firstSeen, seen(a)[bak])

        a.repo.clearSyncFailureState()
        assertNull(a.state(SYNC_STATE_KS_STALE_SEEN), "a disconnect clears the sightings")

        now = firstSeen + 30 * MILLIS_PER_DAY
        a.syncOk() // reconnected
        assertTrue(bak in cloud.names(), "seen 29 days before the disconnect, 1 day after: kept")
        assertEquals(now, seen(a)[bak], "a new first sighting")
        val reseen = now

        now = reseen + KS_STALE_GENERATION_GRACE_MS - 1
        a.syncOk()
        assertTrue(bak in cloud.names())

        now = reseen + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertTrue(bak !in cloud.names())
    }

    @Test
    fun rejoiningAfterAnotherDevicesResetKeepsTheSightingsAlreadyRecorded() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        val b = device("b", cloud)
        a.syncOk()
        b.syncOk()
        val g1 = generationOf(cloud)
        val bak = bakName(now - MILLIS_PER_DAY)
        cloud.put(bak, byteArrayOf(1))
        val tb = now
        b.syncOk()
        assertEquals(mapOf(bak to tb), seen(b))

        now += 10 * MILLIS_PER_DAY
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        now += 60_000
        val rejoinedAt = now
        b.syncOk() // rejoins
        assertEquals(tb, seen(b)[bak], "unchanged by the rejoin")
        val g1Files = transportsOf(cloud, g1)
        assertTrue(g1Files.all { seen(b)[it] == rejoinedAt })

        now = tb + KS_STALE_GENERATION_GRACE_MS
        b.syncOk()
        assertEquals(listOf(bak), deletedBy("b"), "the .bak keeps its earlier sighting; g1 is not yet due")
        assertTrue(cloud.names().containsAll(g1Files))
    }

    @Test
    fun aSightingIsRecordedWhileFoldingIsNotAllowedAndDeletedOnceItIs() = runTest {
        val cloud = FakeCloudStorage()
        var allowed = false
        val a = device("a", cloud, compactionAllowed = { allowed })
        a.syncOk()
        val bak = bakName(now - MILLIS_PER_DAY)
        cloud.put(bak, byteArrayOf(1))
        val firstSeen = now
        a.syncOk()
        assertEquals(firstSeen, seen(a)[bak], "recorded though folding is not allowed")

        now = firstSeen + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertTrue(bak in cloud.names())

        now += 60_000
        allowed = true
        a.syncOk()
        assertTrue(bak !in cloud.names())
        assertEquals(listOf(bak), staleDeletes)
    }

    @Test
    fun aSyncDeferredBeforeABaseDownloadDeletesNothing() = runTest {
        val cloud = FakeCloudStorage()
        val net = Net()
        val (a, oldFiles) = afterReset(cloud, automaticSyncScopeFlow = net.flow)
        now += 60_000
        a.syncOk()
        now += KS_STALE_GENERATION_GRACE_MS
        val gen = generationOf(cloud)
        val x = ids()
        // x's delta 1 is folded into a base a has never seen; only its delta 2 is listed beside it.
        cloud.plantBase(gen, x, mapOf(x to 1L), feedRow("fromBase"))
        cloud.plantDelta(gen, x, 2, feedRow("fromDelta2"))
        net.set(METERED)

        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))
        assertTrue(a.repo.syncDeferredForNetwork.value, "stopped before the base download")
        assertFalse(a.db.hasFeed("fromBase"))
        assertEquals(emptyList(), staleDeletes)
        assertTrue(cloud.names().containsAll(oldFiles))

        net.set(NetworkCondition.UNRESTRICTED)
        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))
        assertTrue(a.db.hasFeed("fromBase"))
        assertEquals(oldFiles.sorted(), staleDeletes)
    }

    @Test
    fun aSyncDeferredBeforeAFullSendDeletesNothing() = runTest {
        val cloud = FakeCloudStorage()
        val net = Net()
        val (a, oldFiles) = afterReset(cloud, automaticSyncScopeFlow = net.flow)
        now += 60_000
        a.syncOk()
        now += KS_STALE_GENERATION_GRACE_MS
        a.db.insertFeed("fc", now = 3)
        a.driver.execute(null, "UPDATE sync_capture SET full_pending = 1", 0)
        net.set(METERED)

        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))
        assertTrue(a.repo.syncDeferredForNetwork.value, "stopped before the full send")
        assertEquals(1L, a.capture().full_pending)
        assertEquals(emptyList(), staleDeletes)
        assertTrue(cloud.names().containsAll(oldFiles))

        net.set(NetworkCondition.UNRESTRICTED)
        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))
        assertEquals(0L, a.capture().full_pending)
        assertEquals(oldFiles.sorted(), staleDeletes)
    }

    @Test
    fun aFailedPointerReReadDeletesNothingAndTheSyncSucceeds() = runTest {
        val cloud = FakeCloudStorage()
        val (a, oldFiles) = afterReset(cloud)
        now += 60_000
        a.syncOk()
        now += KS_STALE_GENERATION_GRACE_MS

        val listingsBefore = cloud.listings
        var failed = false
        cloud.metadataHook = { path ->
            if (path == SYNC_POINTER_PATH && !failed && cloud.listings > listingsBefore) {
                failed = true
                cloud.queueMetadata(Result.Err(CloudStorageException("HTTP 500")))
            }
        }
        a.syncOk()
        assertTrue(failed, "the re-read was made, and failed")
        assertEquals(emptyList(), staleDeletes)
        assertTrue(cloud.names().containsAll(oldFiles))

        cloud.metadataHook = null
        a.syncOk()
        assertEquals(oldFiles.sorted(), staleDeletes)
    }

    @Test
    fun aPointerGoneAtTheReReadDeletesNothingAndTheSyncSucceeds() = runTest {
        val cloud = FakeCloudStorage()
        val (a, oldFiles) = afterReset(cloud)
        now += 60_000
        a.syncOk()
        now += KS_STALE_GENERATION_GRACE_MS

        val listingsBefore = cloud.listings
        var removed = false
        cloud.metadataHook = { path ->
            if (path == SYNC_POINTER_PATH && !removed && cloud.listings > listingsBefore) {
                removed = true
                cloud.files.remove(SYNC_POINTER_PATH.removePrefix("/"))
            }
        }
        a.syncOk()
        assertTrue(removed)
        assertEquals(emptyList(), staleDeletes)
        assertTrue(cloud.names().containsAll(oldFiles))
    }

    /**
     * The case the "both clocks" rule exists for: b stays in the old generation, with a change it never
     * sent, while a resets and — 30 days on — deletes that generation. b's next sync rejoins the new one
     * with a full send, and nothing is lost on either side.
     */
    @Test
    fun aDeviceLeftInADeletedGenerationRejoinsWithItsUnsentChangeAndNothingIsLost() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        val g1 = generationOf(cloud)
        b.db.insertFeed("fbUnsent", now = 3)
        assertTrue(b.outbox().isNotEmpty(), "b holds a change it has not sent")

        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        a.db.insertFeed("faAfterReset", now = 4)
        val firstSeen = now
        a.syncOk()
        now = firstSeen + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertTrue(transportsOf(cloud, g1).isEmpty(), "the old generation is gone: ${cloud.names()}")

        now += 60_000
        b.syncOk() // rejoins the new generation with a full send
        assertEquals(generationOf(cloud), b.state(works.merc.keryx.app.core.SYNC_STATE_KS_GENERATION))
        a.syncOk()

        val expected = setOf("fa", "fb", "fbUnsent", "faAfterReset")
        assertEquals(expected, feedIds(a))
        assertEquals(expected, feedIds(b))
        assertTrue(b.outbox().isEmpty())
    }

    @Test
    fun aNonResettingDeviceDeletesTooAndTwoDevicesDeletingTheSameFilesBothSucceed() = runTest {
        val cloud = FakeCloudStorage()
        val b = device("b", cloud)
        var inside: (suspend () -> Unit)? = null
        val a = device("a", cloud, onStaleDelete = { inside?.let { inside = null; it() } })
        a.syncOk()
        b.syncOk()
        val g1Files = transportsOf(cloud, generationOf(cloud))

        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        b.syncOk() // rejoins; sees g1 as a candidate
        a.syncOk()
        now += KS_STALE_GENERATION_GRACE_MS

        // b deletes everything while a is about to delete its first file; a then deletes files already gone.
        inside = { b.syncOk() }
        a.syncOk()
        assertNull(inside)
        assertEquals(g1Files.sorted(), deletedBy("b"), "the device that did not reset deletes them")
        assertEquals(g1Files.sorted(), deletedBy("a"))
        assertTrue(cloud.names().none { it in g1Files })
        a.syncOk()
        b.syncOk()
    }

    @Test
    fun aDeletedFileStillListedIsDeletedAgain() = runTest {
        val cloud = FakeCloudStorage()
        val (a, oldFiles) = afterReset(cloud)
        now += 60_000
        a.syncOk()
        now += KS_STALE_GENERATION_GRACE_MS

        cloud.ghostListings = { 1L }
        a.syncOk()
        cloud.ghostListings = { 0L }
        assertEquals(oldFiles.sorted(), staleDeletes)

        a.syncOk() // still listed once more: deleted again
        assertEquals(oldFiles.sorted() + oldFiles.sorted(), staleDeletes)
        assertTrue(cloud.names().none { it in oldFiles })

        a.syncOk()
        assertEquals(2 * oldFiles.size, staleDeletes.size, "no longer listed")
        assertNull(a.state(SYNC_STATE_KS_STALE_SEEN))
    }

    @Test
    fun aSyncCancelledBetweenDeletionsLeavesTheRestForTheNextSync() = runTest {
        val cloud = FakeCloudStorage()
        val reached = CompletableDeferred<Unit>()
        var calls = 0
        var hang = true
        val (a, oldFiles) = afterReset(cloud, onStaleDelete = {
            if (hang && ++calls == 2) {
                reached.complete(Unit)
                awaitCancellation()
            }
        })
        now += 60_000
        a.syncOk()
        now += KS_STALE_GENERATION_GRACE_MS
        val sorted = oldFiles.sorted()

        val syncing = launch { a.repo.sync() }
        reached.await()
        syncing.cancelAndJoin()
        assertTrue(sorted[0] !in cloud.names(), "the first was deleted")
        assertTrue(cloud.names().containsAll(sorted.drop(1)), "the rest stay")

        hang = false
        staleDeletes.clear()
        a.syncOk()
        assertEquals(sorted.drop(1), staleDeletes)
        assertTrue(cloud.names().none { it in oldFiles })
    }
}
