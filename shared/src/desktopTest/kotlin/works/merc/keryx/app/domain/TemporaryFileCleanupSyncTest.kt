package works.merc.keryx.app.domain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import works.merc.keryx.app.core.CloudDataIncompatibleException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KS_DELTA_GRACE_MS
import works.merc.keryx.app.core.NetworkCondition
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_ATTEMPT
import works.merc.keryx.app.core.SYNC_STATE_KS_BASES
import works.merc.keryx.app.core.SYNC_STATE_KS_DEVICE_ID
import works.merc.keryx.app.core.SYNC_STATE_KS_LAST_SEQ
import works.merc.keryx.app.core.SYNC_STATE_KS_POINTER_REV
import works.merc.keryx.app.core.SYNC_STATE_LAST_SYNCED_AT
import works.merc.keryx.app.insertFeed
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Removing a sync's temporary files is best effort (the "Removing a sync's other temporary files" entry of
 * `docs/error-design.md`): a file that cannot be removed never replaces the outcome of what it was left by — a failure
 * stays that failure, a success stays a success. A removal is made to fail by a non-empty directory at the path (or at
 * the `-journal` path beside it), put there by a hook at a fixed point, never by timing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class TemporaryFileCleanupSyncTest : StaleCloudFilesSyncTestBase() {

    private val pointerName = SYNC_POINTER_PATH.removePrefix("/")

    /** Thrown from a hook to stand for the process stopping there; an [Error], so no `catch (e: Exception)` takes it. */
    private class SimulatedStop : Error("simulated process stop")

    /** Directories made by [blockRemoval], removed after each test. */
    private val blockers = mutableListOf<File>()

    @kotlin.test.AfterTest
    fun removeBlockers() {
        blockers.forEach { it.deleteRecursively() }
    }

    /** Makes [file] impossible to remove — a non-empty directory at its path — and returns it. */
    private fun blockRemoval(file: File): File {
        check(file.mkdir() && File(file, "occupied").createNewFile()) { "could not block $file" }
        blockers += file
        return file
    }

    private fun unblock(file: File) {
        check(file.deleteRecursively())
        blockers -= file
    }

    /** Blocks the removal of the `-journal` beside every unpacked download not made yet, and returns the blockers. */
    private fun blockUnpackedJournals(tempDir: File): List<File> =
        (0 until 32).map { File(tempDir, "ks-in-$it.db-journal") }.filter { !it.exists() }.map(::blockRemoval)

    /** A failed sync whose failure is [message]'s storage error — not an exception a removal threw in its place. */
    private fun assertStorageFailure(result: Result<Unit>, message: String) {
        assertIs<Result.Err>(result, "$result")
        assertIs<CloudStorageException>(result.exception, "${result.exception}")
        assertTrue(result.exception.message.orEmpty().contains(message), "${result.exception}")
    }

    /** a, the generation's first device, has synced; b, a second device, has not. */
    private suspend fun TestScope.firstDeviceSynced(cloud: FakeCloudStorage): Pair<SyncDevice, SyncDevice> {
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        return a to device("b", cloud)
    }

    /**
     * b's first sync downloads the pointer, and the download fails having left something at the pointer's local path
     * that cannot be removed: the sync fails with the download's failure.
     */
    @Test
    fun aFailedPointerDownloadKeepsItsFailureWhenItsFileCannotBeRemoved() = runTest {
        val cloud = FakeCloudStorage()
        val (_, b) = firstDeviceSynced(cloud)
        val local = File(b.tempDir, "ks-pointer.json")
        cloud.downloadHook = { name ->
            if (name == pointerName && !local.exists()) {
                blockRemoval(local)
                cloud.queueDownload(Result.Err(CloudStorageException("simulated: the pointer's download failed")))
            }
        }
        assertStorageFailure(b.repo.sync(), "the pointer's download failed")
        assertTrue(local.isDirectory, "the removal did fail")
    }

    /**
     * The first device creates the pointer, and the local file it was written from cannot be removed afterwards: the
     * sync completes, the pointer's revision recorded.
     */
    @Test
    fun aWrittenPointerIsRecordedWhenItsLocalFileCannotBeRemoved() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        var source: File? = null
        cloud.createHook = { path, sourcePath ->
            if (path == SYNC_POINTER_PATH && source == null) {
                source = File(sourcePath)
                check(File(sourcePath).delete())
                blockRemoval(File(sourcePath))
            }
        }
        a.syncOk()
        assertTrue(checkNotNull(source).isDirectory, "the removal did fail")
        assertEquals(checkNotNull(cloud.files[pointerName]).rev, a.state(SYNC_STATE_KS_POINTER_REV), "the pointer's revision is recorded")
        val b = device("b", cloud)
        b.syncOk()
        assertTrue(b.db.hasFeed("fa"))
    }

    /**
     * A send stopped before its upload is resumed by the next sync, whose check of the saved file leaves a file it cannot
     * remove: the send is resumed all the same.
     */
    @Test
    fun aSendIsResumedWhenTheCheckOfItsSavedFileCannotRemoveItsUnpackedCopy() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b) = firstDeviceSynced(cloud)
        a.db.insertFeed("f2", now = 5)
        a.repo.testHook = { point, _ -> if (point == SyncHookPoint.BEFORE_SEND_UPLOAD) throw SimulatedStop() }
        assertFailsWith<SimulatedStop> { a.repo.sync() }
        a.restart()
        assertNotNull(a.state(SYNC_STATE_KS_ATTEMPT), "a send to resume")
        val blocker = blockRemoval(File(a.tempDir, "ks-verify.db-journal"))
        a.syncOk()
        assertTrue(blocker.isDirectory, "the removal did fail")
        assertNull(a.state(SYNC_STATE_KS_ATTEMPT), "the resumed send is committed")
        b.syncOk()
        assertTrue(b.db.hasFeed("f2"))
    }

    /**
     * The first device's full send fails building its copy of the database, which then cannot be removed either: the
     * sync fails with the full send's failure.
     */
    @Test
    fun aFailedFullSendKeepsItsFailureWhenItsCopyCannotBeRemoved() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        val blocker = blockRemoval(File(a.tempDir, "ks-full-copy.db-journal"))
        assertStorageFailure(a.repo.sync(), "Building the full send failed")
        assertTrue(blocker.isDirectory, "the removal did fail")
        unblock(blocker)
        a.syncOk()
    }

    /**
     * The first device's full send fails exporting its file, which then cannot be removed either: the sync fails with the
     * full send's failure.
     */
    @Test
    fun aFailedFullSendKeepsItsFailureWhenItsFileCannotBeRemoved() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        val blocker = blockRemoval(File(a.tempDir, "ks-send.db-journal"))
        assertStorageFailure(a.repo.sync(), "Building the full send failed")
        assertTrue(blocker.isDirectory, "the removal did fail")
        unblock(blocker)
        a.syncOk()
    }

    /**
     * An ordinary delta fails exporting its file, which then cannot be removed either: the sync fails with the delta's
     * failure.
     */
    @Test
    fun aFailedDeltaKeepsItsFailureWhenItsFileCannotBeRemoved() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b) = firstDeviceSynced(cloud)
        a.db.insertFeed("f2", now = 5)
        val blocker = blockRemoval(File(a.tempDir, "ks-send.db-journal"))
        assertStorageFailure(a.repo.sync(), "Building the delta failed")
        assertTrue(blocker.isDirectory, "the removal did fail")
        unblock(blocker)
        a.syncOk()
        b.syncOk()
        assertTrue(b.db.hasFeed("f2"))
    }

    /**
     * The download of b's delta fails having left a partial file that cannot be removed: the sync fails with the
     * download's failure, and the next sync, the path free again, merges the delta.
     */
    @Test
    fun aFailedDownloadKeepsItsFailureWhenItsPartialFileCannotBeRemoved() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b) = firstDeviceSynced(cloud)
        b.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        val delta = cloud.written.last { TransportFileName.parse(it)?.kind == TransportFileKind.DELTA }
        val part = File(a.tempDir, "ks-cache/$delta.part")
        cloud.downloadHook = { name ->
            if (name == delta && !part.exists()) {
                blockRemoval(part)
                cloud.queueDownload(Result.Err(CloudStorageException("simulated: the delta's download failed")))
            }
        }
        now += 60_000
        assertStorageFailure(a.repo.sync(), "the delta's download failed")
        assertTrue(part.isDirectory, "the removal did fail")
        assertFalse(a.db.hasFeed("fb"))
        cloud.downloadHook = null
        unblock(part)
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fb"))
    }

    /**
     * A delta's saved file cannot be written, nor removed: the sync fails with the failure to prepare the send.
     */
    @Test
    fun aFailedSendPreparationKeepsItsFailureWhenItsSavedFileCannotBeRemoved() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b) = firstDeviceSynced(cloud)
        a.db.insertFeed("f2", now = 5)
        val next = checkNotNull(a.state(SYNC_STATE_KS_LAST_SEQ)).toLong() + 1
        val blocker = blockRemoval(File(a.dataDir, "pending-$next.db.gz"))
        assertStorageFailure(a.repo.sync(), "Preparing the send failed")
        assertTrue(blocker.isDirectory, "the removal did fail")
        assertNull(a.state(SYNC_STATE_KS_ATTEMPT), "nothing is recorded to resume")
        unblock(blocker)
        a.syncOk()
        b.syncOk()
        assertTrue(b.db.hasFeed("f2"))
    }

    /**
     * A fold builds and uploads a new base, whose local file cannot be removed afterwards: the fold still counts — the
     * new base is recorded among the bases this device knows — and both local files are still tried.
     */
    @Test
    fun aFoldIsRecordedWhenItsLocalFileCannotBeRemoved() = runTest {
        val cloud = FakeCloudStorage()
        val (a, _) = firstDeviceSynced(cloud)
        val blocker = File(a.tempDir, "ks-base.db-journal")
        var built: String? = null
        a.repo.testHook = { point, name ->
            if (point == SyncHookPoint.BEFORE_BASE_UPLOAD && built == null) {
                built = name
                blockRemoval(blocker)
            }
        }
        var i = 0
        while (built == null) {
            check(i < 10) { "no fold happened" }
            now += 1_000
            a.db.insertFeed("x$i", now = now)
            a.syncOk()
            i++
        }
        assertTrue(blocker.isDirectory, "the removal did fail")
        val known = SyncBaseCache.decode(a.state(SYNC_STATE_KS_BASES)).keys
        assertTrue(checkNotNull(built) in known, "the new base is recorded: $known")
        assertFalse(File(a.tempDir, "ks-base.db").exists(), "the fold file itself is removed")
        assertFalse(File(a.tempDir, "ks-base.db.gz").exists(), "its compressed copy is still removed")
    }

    /**
     * A sync is cancelled while it downloads a delta, and the download's path cannot be removed: the sync ends with the
     * cancellation, not with the removal's failure.
     */
    @Test
    fun aCancelledDownloadOfDeltasStaysACancellationWhenItsFileCannotBeRemoved() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b) = firstDeviceSynced(cloud)
        b.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        val delta = cloud.written.last { TransportFileName.parse(it)?.kind == TransportFileKind.DELTA }
        lateinit var sync: Job
        var thrown: Throwable? = null
        val made = mutableListOf<File>()
        cloud.downloadHook = { name ->
            if (name == delta && made.isEmpty()) {
                for (n in 0 until 32) {
                    val journal = File(a.tempDir, "ks-in-$n.db-journal")
                    if (!journal.exists()) made += blockRemoval(journal)
                }
                sync.cancel()
                yield()
            }
        }
        now += 60_000
        sync = launch {
            try {
                a.repo.sync()
            } catch (e: Throwable) {
                thrown = e
            }
        }
        sync.join()
        assertTrue(made.isNotEmpty(), "the delta's download started")
        assertIs<CancellationException>(thrown, "$thrown")
        assertFalse(a.db.hasFeed("fb"))
    }

    /**
     * a's sync receives b's delta, and the fold file the receive leaves (kept as the send's except-file) cannot be
     * removed once the send is done: the sync completes — compaction, collection and `last_synced_at` included — and
     * what a sent reaches b.
     */
    @Test
    fun aSyncCompletesWhenItsReceiveFoldFileCannotBeRemovedAfterTheSend() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b) = firstDeviceSynced(cloud)
        b.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.db.insertFeed("f2", now = 5)
        val blocker = File(a.tempDir, "ks-receive.db-journal")
        a.repo.testHook = { point, path ->
            if (point == SyncHookPoint.AFTER_RECEIVE && path.isNotEmpty() && !blocker.exists()) blockRemoval(blocker)
        }
        now += 60_000
        a.syncOk()
        assertTrue(blocker.isDirectory, "the removal did fail")
        assertEquals(now.toString(), a.state(SYNC_STATE_LAST_SYNCED_AT), "the sync ran to its end")
        assertTrue(a.db.hasFeed("fb"))
        now += 60_000
        b.syncOk()
        assertTrue(b.db.hasFeed("f2"), "a's send went out")
    }

    /**
     * A base shows another copy of this database writing as a, and the fold file of the receive that read it cannot be
     * removed before the rejoin; the network then allows no bulk transfer: the sync is deferred, as it would be with the
     * file removed, and the next sync rejoins.
     */
    @Test
    fun aCloneSeenInABaseIsDeferredWhenTheReceiveFoldFileCannotBeRemoved() = runTest {
        val cloud = FakeCloudStorage()
        val net = Net()
        val w = device("w", cloud)
        w.db.insertFeed("fw", now = 1)
        w.syncOk()
        val a = device("a", cloud, automaticSyncScopeFlow = net.flow)
        a.syncOk()
        val blocker = File(a.tempDir, "ks-receive.db-journal")
        val self = checkNotNull(a.state(SYNC_STATE_KS_DEVICE_ID))
        val last = checkNotNull(a.state(SYNC_STATE_KS_LAST_SEQ)).toLong()
        // A base covering deltas of a's own identity it never wrote: a copy restored from a backup.
        val base = cloud.plantBase(generationOf(cloud), ids(), mapOf(self to last + 3), feedRow("fromBase"))
        now += KS_DELTA_GRACE_MS // stale: the unknown base is fetched
        cloud.downloadHook = { if (it == base.fileName) net.set(METERED) }
        a.repo.testHook = { point, path ->
            if (point == SyncHookPoint.AFTER_RECEIVE && path.isNotEmpty() && !blocker.exists()) blockRemoval(blocker)
        }

        val result = a.repo.sync(SyncTrigger.AUTOMATIC)

        cloud.downloadHook = null
        a.repo.testHook = null
        assertIs<Result.Ok<Unit>>(result, "$result")
        assertTrue(blocker.isDirectory, "the removal did fail")
        assertTrue(a.repo.syncDeferredForNetwork.value, "deferred before the rejoin")
        assertEquals(self, a.state(SYNC_STATE_KS_DEVICE_ID), "not rejoined")
        assertTrue(a.db.hasFeed("fromBase"), "the receive committed before the stop stays merged")

        unblock(blocker)
        net.set(NetworkCondition.UNRESTRICTED)
        now += 60_000
        a.syncOk()
        assertNotEquals(self, a.state(SYNC_STATE_KS_DEVICE_ID), "rejoined")
    }

    /**
     * The pointer is gone, so a receives b's delta from its own generation before leaving it, and that receive's fold
     * file cannot be removed afterwards: a still replaces the generation, and the new one's base carries b's change.
     */
    @Test
    fun aGenerationIsLeftWhenTheDepartureReceiveFoldFileCannotBeRemoved() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b) = firstDeviceSynced(cloud)
        b.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        val g1 = generationOf(cloud)
        cloud.files.remove(pointerName)
        val blocker = File(a.tempDir, "ks-receive.db-journal")
        var blockedSeen = false
        a.repo.testHook = { point, path ->
            when {
                point == SyncHookPoint.AFTER_RECEIVE && path.isNotEmpty() && !blockedSeen && !blocker.exists() ->
                    blockRemoval(blocker)
                // After the departure receive's cleanup and before this sync's own receive, whose fold needs the path.
                point == SyncHookPoint.BEFORE_POINTER_CREATE && blocker.exists() -> {
                    assertTrue(blocker.isDirectory, "the removal did fail")
                    blockedSeen = true
                    unblock(blocker)
                }
            }
        }
        now += 60_000
        a.syncOk()
        assertTrue(blockedSeen, "the departure receive's fold file was left")
        assertNotEquals(g1, generationOf(cloud), "replaced by a new generation")
        assertTrue(a.db.hasFeed("fb"), "a received b's change before leaving")
        val c = device("c", cloud)
        c.syncOk()
        assertTrue(c.db.hasFeed("fb"), "the new generation's base carries b's change")
    }

    /**
     * a's cached copy of b's delta is a sound transport file of other content, so it fails its hash, and its unpacked file
     * cannot be removed before the delta is downloaded afresh: the fresh download is merged all the same.
     */
    @Test
    fun aFreshDownloadIsMergedWhenAFailedCachedCopyCannotBeRemoved() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b) = firstDeviceSynced(cloud)
        b.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        val delta = cloud.written.last { TransportFileName.parse(it)?.kind == TransportFileKind.DELTA }
        val other = SyncFiles.transportFile(
            TransportMeta(generationOf(cloud), TransportFileKind.DELTA, ids(), 1, PLANTED_FILE_TIME_MS),
            feedRow("fOther"),
        ).second
        File(a.tempDir, "ks-cache/$delta").apply { parentFile.mkdirs() }.writeBytes(other)
        val made = mutableListOf<File>()
        a.repo.testHook = { point, name ->
            if (point == SyncHookPoint.AFTER_UNPACK && name == delta && made.isEmpty()) made += blockUnpackedJournals(a.tempDir)
        }
        var downloadedAfresh = false
        cloud.downloadHook = { name ->
            if (name == delta) {
                downloadedAfresh = true
                made.filter { it.isDirectory }.forEach(::unblock)
            }
        }
        now += 60_000
        a.syncOk()
        assertTrue(made.isNotEmpty(), "the cached copy was unpacked")
        assertTrue(downloadedAfresh, "the delta was downloaded afresh")
        assertTrue(a.db.hasFeed("fb"))
        assertFalse(a.db.hasFeed("fOther"), "the cached copy's content is not merged")
    }

    /**
     * A delta whose name's hash does not match its content fails its check, and its unpacked file cannot be removed
     * before the second download: the sync still ends with the file found corrupt.
     */
    @Test
    fun aCorruptDownloadIsReportedWhenItsUnpackedFileCannotBeRemoved() = runTest {
        val cloud = FakeCloudStorage()
        val (a, _) = firstDeviceSynced(cloud)
        val generation = generationOf(cloud)
        val device = ids()
        val bytes = SyncFiles.transportFile(
            TransportMeta(generation, TransportFileKind.DELTA, device, 1, PLANTED_FILE_TIME_MS),
            feedRow("fe"),
        ).second
        val misnamed = TransportFileName(generation, TransportFileKind.DELTA, device, 1, PLANTED_FILE_TIME_MS, "0123456789ab").fileName
        cloud.put(misnamed, bytes)
        val made = mutableListOf<File>()
        a.repo.testHook = { point, name ->
            if (point == SyncHookPoint.AFTER_UNPACK && name == misnamed && made.isEmpty()) made += blockUnpackedJournals(a.tempDir)
        }
        now += 60_000
        val result = a.repo.sync()
        assertIs<Result.Err>(result, "$result")
        assertIs<CloudDataIncompatibleException>(result.exception, "${result.exception}")
        assertTrue(made.isNotEmpty() && made.all { it.isDirectory }, "the removal did fail")
        assertFalse(a.db.hasFeed("fe"))
    }

    /**
     * b's first sync makes the full send, which leaves out every row it has just received and so has none, and its
     * exported file cannot be removed: the empty send is committed all the same, with nothing uploaded.
     */
    @Test
    fun anEmptySendIsCommittedWhenItsFileCannotBeRemoved() = runTest {
        val cloud = FakeCloudStorage()
        val (_, b) = firstDeviceSynced(cloud)
        val blocker = File(b.tempDir, "ks-send.db-journal")
        b.repo.testHook = { point, _ -> if (point == SyncHookPoint.BEFORE_SEND_RECORD && !blocker.exists()) blockRemoval(blocker) }
        b.syncOk()
        assertTrue(blocker.isDirectory, "the removal did fail")
        assertEquals(0L, b.capture().full_pending, "the full send is committed")
        val self = checkNotNull(b.state(SYNC_STATE_KS_DEVICE_ID))
        assertTrue(cloud.written.mapNotNull(TransportFileName::parse).none { it.device == self }, "nothing of b's uploaded: ${cloud.written}")
        assertTrue(b.db.hasFeed("fa"))
    }
}
