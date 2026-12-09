package works.merc.keryx.app.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KS_STALE_DELETE_MAX_PER_SYNC
import works.merc.keryx.app.core.KS_STALE_GENERATION_GRACE_MS
import works.merc.keryx.app.core.MILLIS_PER_DAY
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.map

/**
 * The per-sync deletion cap, files whose age is unknown, and what a deleting sync costs in requests.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class StaleCloudFilesCapSyncTest : StaleCloudFilesSyncTestBase() {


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

    /** A cloud on which deleting any of [failing] always fails, as a file the provider keeps refusing to remove. */
    private class FailingDeleteCloud(val inner: FakeCloudStorage, val failing: Set<String>) :
        works.merc.keryx.app.data.cloud.CloudStorage by inner {
        override suspend fun delete(path: String): Result<Unit> =
            if (path.substringAfterLast('/') in failing) {
                inner.deleteCount++
                Result.Err(CloudStorageException("HTTP 500: delete refused"))
            } else {
                inner.delete(path)
            }
    }

    @Test
    fun deletesThatKeepFailingAtTheStartOfTheOrderDoNotStarveTheRest() = runTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val retired = ids()
        val files = (1..KS_STALE_DELETE_MAX_PER_SYNC + 10).map { cloud.plantNamed(retired, createdAt = now) }.sorted()
        val failing = files.take(KS_STALE_DELETE_MAX_PER_SYNC).toSet()
        val a = SyncDevice("a", FailingDeleteCloud(cloud, failing), clock, backgroundScope, ids).also { d ->
            d.repo.testHook = { point, name -> if (point == SyncHookPoint.BEFORE_STALE_DELETE) staleDeletes += name }
            devices += d
        }
        a.syncOk()
        cloud.plantMarker(retired)
        now += KS_STALE_GENERATION_GRACE_MS

        a.syncOk()
        assertEquals(files.take(KS_STALE_DELETE_MAX_PER_SYNC), staleDeletes, "the first sync tries the first names, which fail")
        assertTrue(cloud.names().containsAll(files))

        staleDeletes.clear()
        a.syncOk()
        val rest = files.drop(KS_STALE_DELETE_MAX_PER_SYNC)
        assertEquals(rest, staleDeletes.take(rest.size), "the next sync goes on after the last name tried")
        assertTrue(cloud.names().none { it in rest }, "the names after the failing ones are deleted")
        assertEquals(KS_STALE_DELETE_MAX_PER_SYNC, staleDeletes.size, "then wraps around to the failing ones, up to the cap")
        assertEquals(failing.sorted().take(KS_STALE_DELETE_MAX_PER_SYNC - rest.size), staleDeletes.drop(rest.size))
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
