package works.merc.keryx.app.domain

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KS_STALE_GENERATION_GRACE_MS
import works.merc.keryx.app.core.MILLIS_PER_DAY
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

    private fun TestScope.device(
        label: String,
        cloud: FakeCloudStorage,
        compactionAllowed: () -> Boolean = { true },
        onStaleDelete: suspend (String) -> Unit = {},
    ): SyncDevice =
        SyncDevice(label, cloud, clock, backgroundScope, ids, compactionAllowed = compactionAllowed).also { d ->
            d.repo.testHook = { point, name ->
                if (point == SyncHookPoint.BEFORE_STALE_DELETE) {
                    staleDeletes += name
                    onStaleDelete(name)
                }
            }
            devices += d
        }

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
    ): Pair<SyncDevice, Set<String>> {
        val a = device("a", cloud, compactionAllowed, onStaleDelete)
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
}
