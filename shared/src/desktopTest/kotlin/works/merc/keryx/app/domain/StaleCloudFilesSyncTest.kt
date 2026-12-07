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
import works.merc.keryx.app.core.KS_RETIRED_MARKER_SUFFIX
import works.merc.keryx.app.core.KS_STALE_DELETE_MAX_PER_SYNC
import works.merc.keryx.app.core.KS_STALE_GENERATION_GRACE_MS
import works.merc.keryx.app.core.MILLIS_PER_DAY
import works.merc.keryx.app.core.NetworkCondition
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.map
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_GENERATION
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_PENDING
import works.merc.keryx.app.core.SYNC_STATE_LAST_SYNCED_AT
import works.merc.keryx.app.core.cloudBackupPath
import works.merc.keryx.app.data.cloud.CloudFileEntry
import works.merc.keryx.app.data.cloud.CloudFileMeta
import works.merc.keryx.app.insertFeed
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
 * A sync deleting cloud files of no current use — a retired generation's transport files and `.bak`
 * archives of this version's form — once they are [KS_STALE_GENERATION_GRACE_MS] old by the server's
 * clock ("Stale Generations and Archives" in `docs/sync-architecture.md`), end to end against
 * [FakeCloudStorage]. Here the server's clock is the devices' ([now]).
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
    ): SyncDevice {
        cloud.serverClock = { now }
        return SyncDevice(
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
    }

    /** The names [label]'s syncs announced deleting. */
    private fun deletedBy(label: String) = staleDeletesBy.filter { it.first == label }.map { it.second }

    private fun feedIds(d: SyncDevice): Set<String> =
        d.db.feedsQueries.getAllIncludingDeleted().executeAsList().filter { it.deleted_at == null }.map { it.id }.toSet()

    private suspend fun SyncDevice.syncOk() {
        val result = repo.sync()
        assertIs<Result.Ok<Unit>>(result, "$label: $result")
    }

    private fun bakName(createdAt: Long) = cloudBackupPath(createdAt).removePrefix("/")

    private fun transportsOf(cloud: FakeCloudStorage, generation: String) =
        cloud.transportNames().filter { it.generation == generation }.map { it.fileName }.toSet()

    /** Plants [generation]'s retirement marker, written now by the server's clock. */
    private fun FakeCloudStorage.plantMarker(generation: String) = put(StaleCloudFiles.markerName(generation), byteArrayOf())

    /** Plants a file of [generation] whose name says it was created at [createdAt] (never downloaded). */
    private fun FakeCloudStorage.plantNamed(generation: String, createdAt: Long): String {
        val name = TransportFileName(generation, TransportFileKind.BASE, ids(), 1, createdAt, "0123456789ab").fileName
        put(name, byteArrayOf(1))
        return name
    }

    /**
     * Device a syncs, a `.bak` is planted, then a resets: the first generation is retired (marked) and
     * its files and the `.bak` are of no current use. Returns the device and those files.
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
    fun anOldGenerationAndABackupGoOnceThirtyDaysHavePassedSinceTheMarker() = runTest {
        val cloud = FakeCloudStorage()
        val (a, oldFiles) = afterReset(cloud)
        val markedAt = now
        val marker = StaleCloudFiles.markerName(checkNotNull(oldFiles.firstNotNullOfOrNull { TransportFileName.parse(it) }).generation)
        assertTrue(marker in cloud.names(), "the reset marks the replaced generation")

        // afterReset planted the .bak a minute before the reset.
        val bak = oldFiles.single { it.endsWith(".bak") }
        val bakWritten = markedAt - 60_000
        now += 60_000
        a.syncOk()
        assertTrue(cloud.names().containsAll(oldFiles), "kept right after the reset")

        now = bakWritten + KS_STALE_GENERATION_GRACE_MS - 1
        a.syncOk()
        assertTrue(cloud.names().containsAll(oldFiles), "kept one millisecond before the grace period ends")
        assertEquals(emptyList(), staleDeletes)

        now = bakWritten + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertEquals(listOf(bak), staleDeletes, "the .bak goes by its own age")

        now = markedAt + KS_STALE_GENERATION_GRACE_MS - 1
        a.syncOk()
        assertTrue(cloud.names().containsAll(oldFiles - bak), "the generation is kept until its marker is old enough")

        now = markedAt + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertEquals(oldFiles.sorted(), staleDeletes.sorted(), "every stale file")
        assertTrue(cloud.names().none { it in oldFiles }, "deleted: ${cloud.names()}")
        val current = generationOf(cloud)
        assertTrue(transportsOf(cloud, current).isNotEmpty(), "the current generation stays")
        assertTrue(marker in cloud.names(), "the marker stays")
    }

    @Test
    fun aBackupGoesByItsServerSideAgeHoweverOldItsNameSays() = runTest {
        // The writer's clock ran far behind: the name claims a year ago, but the server wrote it now.
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.syncOk()
        val bak = bakName(now - 365 * MILLIS_PER_DAY)
        cloud.put(bak, byteArrayOf(1))

        val written = now
        a.syncOk()
        assertTrue(bak in cloud.names())

        now = written + KS_STALE_GENERATION_GRACE_MS - 1
        a.syncOk()
        assertTrue(bak in cloud.names(), "only ${now - written} ms old by the server's clock")

        now = written + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertTrue(bak !in cloud.names())
        assertEquals(listOf(bak), staleDeletes)
    }

    @Test
    fun anUnmarkedGenerationAndAnOldFormBackupAreNeverDeleted() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.syncOk()
        val unmarked = cloud.plantNamed(ids(), createdAt = now - 365 * MILLIS_PER_DAY)
        val oldForm = "keryx-20230101-000000.db.gz.bak"
        cloud.put(oldForm, byteArrayOf(1))
        a.syncOk()

        now += 10 * KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertTrue(cloud.names().containsAll(listOf(unmarked, oldForm)), "${cloud.names()}")
        assertEquals(emptyList(), staleDeletes)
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
        val retired = ids()
        val stale = cloud.plantNamed(retired, createdAt = now - 365 * MILLIS_PER_DAY)
        cloud.plantMarker(retired)
        cloud.plantMarker(current)
        cloud.put(CLOUD_DB_GZ_NAME, PreDeltaFiles.stub())
        val foreign = listOf(
            "notes.txt",
            bakName(now - 365 * MILLIS_PER_DAY) + ".txt",
            "keryx-archive-20230231-000000.db.gz.bak",
            "keryx-archive-20230101-000000-0.db.gz.bak",
            "keryx-20230101-000000.db.gz.bak",
            StaleCloudFiles.markerName(retired),
            StaleCloudFiles.markerName(current),
        )
        foreign.forEach { cloud.put(it, byteArrayOf(9)) }
        a.syncOk()

        now += 2 * KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        a.syncOk()

        assertEquals(listOf(stale), staleDeletes, "only the retired generation's file")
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
        val written = now
        a.syncOk()
        assertTrue(suffixed in cloud.names())

        now = written + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertEquals(listOf(suffixed), staleDeletes)
        assertTrue(suffixed !in cloud.names())
    }

    @Test
    fun aBackupIsDeletedOnceFoldingIsAllowedAgain() = runTest {
        val cloud = FakeCloudStorage()
        var allowed = false
        val a = device("a", cloud, compactionAllowed = { allowed })
        a.syncOk()
        val bak = bakName(now - MILLIS_PER_DAY)
        cloud.put(bak, byteArrayOf(1))

        now += KS_STALE_GENERATION_GRACE_MS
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
     * b stays in the old generation, with a change it never sent, while a resets and — 30 days on —
     * deletes that generation. b's next sync rejoins the new one with a full send, and nothing is lost
     * on either side.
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
        b.syncOk() // rejoins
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

    // ---- The server's clock, markers and their recovery ----

    private val markerSuffix = KS_RETIRED_MARKER_SUFFIX

    private fun markersIn(cloud: FakeCloudStorage) = cloud.names().filter { it.endsWith(markerSuffix) }.toSet()

    private fun SyncDevice.generation() = checkNotNull(state(SYNC_STATE_KS_GENERATION))

    @Test
    fun theGracePeriodIsCountedOnTheServersClockAloneNotTheDevices() = runTest {
        val cloud = FakeCloudStorage()
        val (a, oldFiles) = afterReset(cloud)
        var serverNow = now
        cloud.serverClock = { serverNow }
        val markedAt = serverNow

        now += 10 * KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertEquals(emptyList(), staleDeletes, "the device's clock jumping ahead deletes nothing")

        serverNow = markedAt + KS_STALE_GENERATION_GRACE_MS - 1
        a.syncOk()
        assertTrue(cloud.names().containsAll(oldFiles - oldFiles.filter { it.endsWith(".bak") }.toSet()))

        serverNow = markedAt + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertTrue(cloud.names().none { it in oldFiles }, "${cloud.names()}")
    }

    /**
     * #1: a generation still being created has no marker, so it is never deleted however far a device's
     * clock jumps. Device b — not the device resetting — lists a's new generation while a's reset is
     * between uploading its base and writing the pointer (forced from a's [SyncHookPoint.AFTER_SEND_UPLOAD]),
     * with its own clock 60 days ahead; the reset then crashes there, so the generation stays half-made.
     */
    @Test
    fun aGenerationBeingCreatedIsNeverDeletedHoweverFarADevicesClockJumps() = runTest {
        val cloud = FakeCloudStorage()
        var duringReset: (suspend () -> Unit)? = null
        val a = device("a", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.AFTER_SEND_UPLOAD) duringReset?.let { duringReset = null; it() }
        })
        val b = device("b", cloud)
        val serverNow = now
        cloud.serverClock = { serverNow }
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.syncOk()
        val g1 = generationOf(cloud)

        duringReset = {
            now += 60 * MILLIS_PER_DAY
            b.syncOk()
            throw SimulatedCrash()
        }
        assertFailsWith<SimulatedCrash> { a.repo.resetCloudData() }
        assertEquals(g1, generationOf(cloud), "the pointer was never replaced")
        val halfMade = cloud.transportNames().map { it.generation }.toSet() - g1
        assertEquals(1, halfMade.size, "the base of the generation being created")
        val halfMadeFiles = transportsOf(cloud, halfMade.single())

        now += 60 * MILLIS_PER_DAY
        b.syncOk()
        b.syncOk()
        assertTrue(cloud.names().containsAll(halfMadeFiles), "${cloud.names()}")
        assertTrue(markersIn(cloud).isEmpty(), "nothing marks a generation being created")
        assertEquals(emptyList(), staleDeletes)
    }

    @Test
    fun aGenerationAnEarlierVersionsResetLeftUnmarkedAndAnOldFormBackupStayForYears() = runTest {
        val cloud = FakeCloudStorage()
        val (a, oldFiles) = afterReset(cloud)
        // An earlier version's reset placed no marker; its archives had the earlier form.
        markersIn(cloud).forEach { cloud.files.remove(it) }
        val oldForm = "keryx-20231114-221320.db.gz.bak"
        val oldFormSuffixed = "keryx-20231114-221320-1.db.gz.bak"
        cloud.put(oldForm, byteArrayOf(1))
        cloud.put(oldFormSuffixed, byteArrayOf(1))
        val bak = oldFiles.single { it.endsWith(".bak") }
        a.syncOk()

        now += 5 * 365 * MILLIS_PER_DAY // both clocks: the server's is the devices' here
        a.syncOk()
        a.syncOk()
        assertEquals(listOf(bak), staleDeletes, "only the new-form archive")
        assertTrue(cloud.names().containsAll(oldFiles - bak + oldForm + oldFormSuffixed), "${cloud.names()}")
    }

    /**
     * A retired generation is never pointed at again: with the pointer gone, a device whose own
     * generation carries a marker (and that already sent into it) starts a fresh generation instead of
     * recreating the pointer for it. [control] removes the marker, and the device then does point at it.
     */
    private suspend fun TestScope.pointerGoneWithOwnGeneration(control: Boolean): Triple<SyncDevice, String, String> {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.syncOk()
        val g1 = generationOf(cloud)
        assertTrue(checkNotNull(a.state(works.merc.keryx.app.core.SYNC_STATE_KS_LAST_SEQ)).toLong() >= 1)
        now += 60_000
        assertIs<Result.Ok<Unit>>(b.repo.resetCloudData())
        val g2 = generationOf(cloud)
        assertTrue(StaleCloudFiles.markerName(g1) in cloud.names())
        if (control) cloud.files.remove(StaleCloudFiles.markerName(g1))
        // The pointer removed by hand, before a ever saw the reset.
        cloud.files.remove(SYNC_POINTER_PATH.removePrefix("/"))

        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fa"))
        return Triple(a, g1, g2)
    }

    @Test
    fun aDeviceWhoseOwnGenerationIsRetiredStartsAFreshOneWhenThePointerIsGone() = runTest {
        val (a, g1, g2) = pointerGoneWithOwnGeneration(control = false)
        val cloud = a.cloud as FakeCloudStorage
        val g3 = generationOf(cloud)
        assertTrue(g3 != g1 && g3 != g2, "a fresh generation: $g3")
        assertEquals(g3, a.generation())
        assertTrue(transportsOf(cloud, g3).isNotEmpty(), "its full send is the base")
    }

    @Test
    fun withoutTheMarkerTheDeviceRecreatesThePointerForItsOwnGeneration() = runTest {
        val (a, g1, _) = pointerGoneWithOwnGeneration(control = true)
        assertEquals(g1, generationOf(a.cloud as FakeCloudStorage), "the control: an unmarked generation is pointed at again")
        assertEquals(g1, a.generation())
    }

    /**
     * Google Drive is name-addressed: a pointer create that does not see the existing pointer makes a
     * second one. Here a loses the creation race to b and marks its generation retired, but its retry
     * reads neither b's pointer nor the marker (listing lag), so it points at its own, retired generation
     * again — and Drive makes a second pointer. Thirty days later nothing is deleted while the listing
     * shows both pointers, since the retired generation is the one the second names; once only one is
     * listed the files go.
     */
    @Test
    fun nothingIsDeletedWhileTwoPointersAreListed() = runTest {
        val cloud = FakeCloudStorage()
        var inside: (suspend () -> Unit)? = null
        var lostMarker = false
        var pointerHidden = false
        var markerHidden = false
        val a = device("a", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.AFTER_SEND_UPLOAD) inside?.let { inside = null; it() }
            if (point == SyncHookPoint.BEFORE_RETIRED_MARKER) lostMarker = true
        })
        val b = device("b", cloud)
        cloud.metadataHook = { path ->
            // After a lost the creation: its next read of the pointer, and of the marker, miss once.
            if (path == SYNC_POINTER_PATH && lostMarker && !pointerHidden) {
                pointerHidden = true
                cloud.queueMetadata(Result.Ok(null))
            }
            if (path.endsWith(markerSuffix) && !markerHidden) {
                markerHidden = true
                cloud.queueMetadata(Result.Ok(null))
                cloud.queueCreate(Result.Ok(CloudFileMeta("duplicate-pointer")))
            }
        }
        a.db.insertFeed("fa", now = 1)
        b.db.insertFeed("fb", now = 2)
        inside = { b.syncOk() }
        a.syncOk()
        cloud.metadataHook = null
        val gb = generationOf(cloud)
        val lost = (cloud.transportNames().map { it.generation }.toSet() - gb).single()
        assertTrue(pointerHidden && markerHidden, "the listing lag was forced")
        assertEquals(lost, a.generation(), "a pointed at its own retired generation again")
        val lostFiles = transportsOf(cloud, lost)
        assertTrue(lostFiles.isNotEmpty())

        now += KS_STALE_GENERATION_GRACE_MS + 60_000
        val real = (cloud.list("") as Result.Ok).value
        val pointer = real.single { "/" + it.name == SYNC_POINTER_PATH }
        cloud.queueList(Result.Ok(real + CloudFileEntry(pointer.name, "duplicate-pointer", pointer.size, pointer.serverAgeMillis)))
        b.syncOk()
        assertEquals(emptyList(), staleDeletes, "two pointers are listed")
        assertTrue(cloud.names().containsAll(lostFiles))

        b.syncOk()
        assertEquals(lostFiles.sorted(), staleDeletes.sorted(), "one pointer is listed again")
    }

    @Test
    fun aMarkerTheResetFailedToPlaceIsPlacedByTheNextSync() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_RETIRED_MARKER) cloud.queueCreate(Result.Err(CloudStorageException("HTTP 500")))
        })
        a.syncOk()
        val g1 = generationOf(cloud)
        now += 60_000

        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData(), "the reset still succeeds")
        val g2 = generationOf(cloud)
        assertNotEquals(g1, g2)
        assertTrue(markersIn(cloud).isEmpty())
        assertEquals("$g1|$g2", a.state(SYNC_STATE_KS_RETIRE_PENDING), "kept for the next sync")

        // The next marker write fails as well: the record stays.
        a.syncOk()
        assertTrue(markersIn(cloud).isEmpty())
        assertEquals("$g1|$g2", a.state(SYNC_STATE_KS_RETIRE_PENDING))

        a.repo.testHook = null
        a.syncOk()
        assertEquals(setOf(StaleCloudFiles.markerName(g1)), markersIn(cloud))
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
    }

    @Test
    fun aPendingRetirementIsDroppedWhenThePointerNamesAnotherGenerationByThen() = runTest {
        val cloud = FakeCloudStorage()
        var failMarker = true
        val a = device("a", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_RETIRED_MARKER && failMarker) {
                cloud.queueCreate(Result.Err(CloudStorageException("HTTP 500")))
            }
        })
        val b = device("b", cloud)
        a.syncOk()
        b.syncOk()
        val g1 = generationOf(cloud)
        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g2 = generationOf(cloud)
        assertEquals("$g1|$g2", a.state(SYNC_STATE_KS_RETIRE_PENDING))

        // b resets before a syncs again: the pointer names b's generation.
        now += 60_000
        assertIs<Result.Ok<Unit>>(b.repo.resetCloudData())
        val g3 = generationOf(cloud)
        assertNotEquals(g2, g3)
        failMarker = false

        a.syncOk()
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING), "cleared")
        assertTrue(StaleCloudFiles.markerName(g1) !in cloud.names(), "a, not knowing who won, marks nothing")
        assertEquals(g3, a.generation())
    }

    @Test
    fun aCrashBetweenThePointerWriteAndTheMarkerIsRecoveredAfterARestart() = runTest {
        val cloud = FakeCloudStorage()
        var crash = true
        val a = device("a", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_RETIRED_MARKER && crash) {
                crash = false
                throw SimulatedCrash()
            }
        })
        a.syncOk()
        val g1 = generationOf(cloud)
        now += 60_000

        assertFailsWith<SimulatedCrash> { a.repo.resetCloudData() }
        val g2 = generationOf(cloud)
        assertNotEquals(g1, g2, "the pointer write went through")
        assertTrue(markersIn(cloud).isEmpty())
        assertEquals("$g1|$g2", a.state(SYNC_STATE_KS_RETIRE_PENDING))

        a.restart()
        a.syncOk()
        assertEquals(setOf(StaleCloudFiles.markerName(g1)), markersIn(cloud))
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
    }

    @Test
    fun aResetOverAnUnreadablePointerSucceedsAndMarksNothing() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val g1Files = transportsOf(cloud, generationOf(cloud))
        cloud.put(SYNC_POINTER_PATH, "not json".encodeToByteArray())
        now += 60_000

        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        assertTrue(markersIn(cloud).isEmpty(), "the replaced generation is unknown: ${cloud.names()}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
        a.syncOk()

        now += 2 * KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertTrue(cloud.names().containsAll(g1Files), "an unmarked generation only stays")
        assertEquals(emptyList(), staleDeletes)
    }

    /**
     * A reset that loses its pointer write to another device's reset (forced: b resets from inside a's
     * reset, between a's base upload and its pointer write) marks the generation it created, which nothing
     * will ever point at, and joins b's; the base goes 30 days after the marker by the server's clock.
     */
    @Test
    fun aResetLosingThePointerWriteMarksItsOwnGenerationAndJoinsTheWinners() = runTest {
        val cloud = FakeCloudStorage()
        var duringReset: (suspend () -> Unit)? = null
        val a = device("a", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.AFTER_SEND_UPLOAD) duringReset?.let { duringReset = null; it() }
        })
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        val g1 = generationOf(cloud)
        now += 60_000
        var winner: String? = null
        duringReset = {
            assertIs<Result.Ok<Unit>>(b.repo.resetCloudData())
            winner = generationOf(cloud)
        }

        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val gb = checkNotNull(winner)
        assertEquals(gb, generationOf(cloud), "b's reset won")
        assertEquals(gb, a.generation(), "a joined the winner's generation")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
        val lost = (cloud.transportNames().map { it.generation }.toSet() - g1 - gb).single()
        assertEquals(setOf(StaleCloudFiles.markerName(g1), StaleCloudFiles.markerName(lost)), markersIn(cloud))
        val lostFiles = transportsOf(cloud, lost)
        val markedAt = now

        now = markedAt + KS_STALE_GENERATION_GRACE_MS - 1
        a.syncOk()
        assertTrue(cloud.names().containsAll(lostFiles))

        now = markedAt + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertTrue(cloud.names().none { it in lostFiles }, "${cloud.names()}")
        assertTrue(transportsOf(cloud, gb).isNotEmpty())
        b.syncOk()
        assertEquals(setOf("fa", "fb"), feedIds(a))
        assertEquals(setOf("fa", "fb"), feedIds(b))
    }

    /**
     * Two first devices: b creates the pointer while a is between uploading its first base and creating
     * the pointer (forced from a's [SyncHookPoint.AFTER_SEND_UPLOAD]). a marks the generation it lost
     * with, joins b's, and its lost base goes after 30 days.
     */
    @Test
    fun aFirstDeviceLosingThePointersCreationMarksItsGenerationWhichGoesAfterThirtyDays() = runTest {
        val cloud = FakeCloudStorage()
        var inside: (suspend () -> Unit)? = null
        val a = device("a", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.AFTER_SEND_UPLOAD) inside?.let { inside = null; it() }
        })
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        b.db.insertFeed("fb", now = 2)
        inside = { b.syncOk() }

        a.syncOk()
        assertNull(inside)
        val gb = generationOf(cloud)
        assertEquals(gb, a.generation(), "a joined b's generation")
        val lost = (cloud.transportNames().map { it.generation }.toSet() - gb).single()
        assertEquals(setOf(StaleCloudFiles.markerName(lost)), markersIn(cloud))
        val lostFiles = transportsOf(cloud, lost)
        val markedAt = now

        now = markedAt + KS_STALE_GENERATION_GRACE_MS - 1
        a.syncOk()
        assertTrue(cloud.names().containsAll(lostFiles))
        now = markedAt + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertTrue(cloud.names().none { it in lostFiles })
        b.syncOk()
        assertEquals(setOf("fa", "fb"), feedIds(a))
        assertEquals(setOf("fa", "fb"), feedIds(b))
    }

    @Test
    fun aSyncDeletesAtMostTheCapAndTheNextSyncTheRest() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.syncOk()
        val retired = ids()
        val files = (1..60).map { cloud.plantNamed(retired, createdAt = now) }.toSet()
        cloud.plantMarker(retired)
        now += KS_STALE_GENERATION_GRACE_MS

        a.syncOk()
        assertEquals(KS_STALE_DELETE_MAX_PER_SYNC, staleDeletes.size)
        assertEquals(files.sorted().take(KS_STALE_DELETE_MAX_PER_SYNC), staleDeletes)
        assertEquals(60 - KS_STALE_DELETE_MAX_PER_SYNC, cloud.names().count { it in files })

        a.syncOk()
        assertEquals(files.sorted(), staleDeletes)
        assertTrue(cloud.names().none { it in files })
    }

    /** A cloud whose listing carries no server-side age, as when a provider's response has no `Date`. */
    private class NoAgeCloud(val inner: FakeCloudStorage) : works.merc.keryx.app.data.cloud.CloudStorage by inner {
        override suspend fun list(prefix: String) = inner.list(prefix).map { entries -> entries.map { it.copy(serverAgeMillis = null) } }
    }

    @Test
    fun filesWhoseServerSideAgeIsUnknownAreNeverDeleted() = runTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = SyncDevice("a", NoAgeCloud(cloud), clock, backgroundScope, ids).also { d ->
            d.repo.testHook = { point, name -> if (point == SyncHookPoint.BEFORE_STALE_DELETE) staleDeletes += name }
            devices += d
        }
        a.syncOk()
        val retired = ids()
        val retiredFile = cloud.plantNamed(retired, createdAt = now)
        cloud.plantMarker(retired)
        val bak = bakName(now)
        cloud.put(bak, byteArrayOf(1))
        a.syncOk()

        now += 10 * 365 * MILLIS_PER_DAY
        a.syncOk()
        assertEquals(emptyList(), staleDeletes)
        assertTrue(cloud.names().containsAll(listOf(retiredFile, bak)))
    }
}
