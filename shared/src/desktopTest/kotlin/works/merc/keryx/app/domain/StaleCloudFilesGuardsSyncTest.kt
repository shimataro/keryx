package works.merc.keryx.app.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KS_STALE_GENERATION_GRACE_MS
import works.merc.keryx.app.core.MILLIS_PER_DAY
import works.merc.keryx.app.core.NetworkCondition
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_LAST_SYNCED_AT
import works.merc.keryx.app.core.map
import works.merc.keryx.app.data.cloud.CloudFileEntry
import works.merc.keryx.app.data.cloud.CloudFileMeta
import works.merc.keryx.app.insertFeed

/**
 * What a deleting sync must never touch, and the cases where it deletes nothing or fails part-way: a changed
 * pointer, compaction not allowed, a duplicate pointer, a failed or cancelled deletion, deferred syncs.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class StaleCloudFilesGuardsSyncTest : StaleCloudFilesSyncTestBase() {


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
        cloud.put(CLOUD_DB_GZ_NAME, PreDeltaFiles.stub())
        val foreign = listOf(
            "notes.txt",
            bakName(now - 365 * MILLIS_PER_DAY) + ".txt",
            "keryx-archive-20230101-000000-0.db.gz.bak",
            "keryx-20230101-000000.db.gz.bak",
            StaleCloudFiles.markerName(retired),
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
        val rewrittenAt = now
        a.syncOk()
        val bak = oldFiles.single { it.endsWith(".bak") }
        assertEquals(listOf(bak), staleDeletes, "the next sync, reading the new revision, deletes the archive")
        assertTrue(cloud.names().containsAll(oldFiles - bak), "the generation waits for the rewritten pointer to age")

        now = rewrittenAt + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertEquals(oldFiles.sorted(), staleDeletes.sorted(), "and goes once the rewritten pointer is 30 days old")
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


    /**
     * Google Drive is name-addressed: a pointer create that does not see the existing pointer makes a
     * second one. Here a loses the creation race to b and marks its generation retired, but its retry
     * reads neither b's pointer nor the marker (listing lag), so it points at its own, retired generation
     * again — and Drive makes a second pointer. The same lag hides the marker from that sync's own listing too, so
     * it does not replace the generation (a later sync of a would). Thirty days later nothing is deleted while the
     * listing shows both pointers, since the retired generation is the one the second names; once only one is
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
            // After a lost the creation: its next read of the pointer, and its listing of the generation's
            // markers, miss once.
            if (path == SYNC_POINTER_PATH && lostMarker && !pointerHidden) {
                pointerHidden = true
                cloud.queueMetadata(Result.Ok(null))
                markerHidden = true
                cloud.queueList(Result.Ok(emptyList()))
                cloud.queueCreate(Result.Ok(CloudFileMeta("duplicate-pointer")))
                // Step 2's listing, made right after: every file but the markers.
                val serverNow = cloud.serverClock()
                cloud.queueList(
                    Result.Ok(
                        cloud.files.filterKeys { StaleCloudFiles.markerGeneration(it) == null }
                            .map { (name, f) -> CloudFileEntry(name, f.rev, f.bytes.size.toLong(), serverNow - f.modifiedAt) },
                    ),
                )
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
}
