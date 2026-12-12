package works.merc.keryx.app.domain

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.AppNotificationAction
import works.merc.keryx.app.core.CLOUD_DB_GZ_PATH
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_DEVICE_ID
import works.merc.keryx.app.core.SYNC_STATE_KS_LAST_SEQ
import works.merc.keryx.app.core.SYNC_STATE_KS_TRAILING_RECEIVE
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_LOST
import works.merc.keryx.app.insertFeed
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A downloaded cloud file that is sound but cannot be unpacked because of a local failure (the output cannot be
 * written — a full disk, say) is not unusable cloud data ("Validating Cloud Files", check 3, in
 * `docs/sync-architecture.md`): the sync fails transiently with a [CloudStorageException], no reset is offered, a
 * generation being left is not left over it, and the next sync, once the cause is gone, receives the file.
 *
 * The local failure is real: while [UnpackBlocker] is on, an empty directory occupies every path a download is
 * unpacked into (`ks-in-<n>.db` for a delta or base, `ks-legacy-<n>.db` for the pre-delta file), placed as each
 * download starts, so writing the unpacked file there fails as a full disk would.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class UnpackFailureSyncTest : StaleCloudFilesSyncTestBase() {

    private val pointerName = SYNC_POINTER_PATH.removePrefix("/")

    /** Occupies [device]'s unpack paths with directories while [on], so unpacking a download there fails locally. */
    private class UnpackBlocker(private val device: SyncDevice, private val cloud: FakeCloudStorage) {
        /** The names downloaded, in order. */
        val downloaded = mutableListOf<String>()
        var on = false

        private val candidates: List<File> =
            (0 until CANDIDATES).flatMap { n -> listOf(File(device.tempDir, "ks-in-$n.db"), File(device.tempDir, "ks-legacy-$n.db")) }

        init {
            cloud.downloadHook = { name ->
                downloaded += name
                if (on) candidates.forEach { it.mkdir() }
            }
        }

        /** Stops blocking and removes the directories the sync has not removed itself. */
        fun release() {
            on = false
            candidates.filter { it.isDirectory }.forEach { it.delete() }
        }

        private companion object {
            const val CANDIDATES = 20
        }
    }

    /** Whether [d] was offered the cloud-data reset, or had its automatic syncs suspended. */
    private fun offeredAReset(d: SyncDevice): Boolean =
        d.repo.autoSyncSuspended.value || d.notificationCenter.items.value.any { it.action == AppNotificationAction.ResetCloudData }

    private fun assertTransientFailure(result: Result<Unit>, d: SyncDevice) {
        assertIs<Result.Err>(result, "${d.label}: $result")
        assertIs<CloudStorageException>(result.exception, "a local failure, not unusable cloud data: ${result.exception}")
        assertFalse(offeredAReset(d), "no reset is offered for a local failure")
    }

    @Test
    fun aDeltaThatCannotBeUnpackedLocallyFailsTheSyncTransientlyAndIsReceivedOnceTheCauseIsGone() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.syncOk()
        b.db.insertFeed("fbLast", now = 2)
        b.syncOk()
        val blocker = UnpackBlocker(a, cloud)
        blocker.on = true

        now += 60_000
        assertTransientFailure(a.repo.sync(), a)
        assertFalse(a.db.hasFeed("fbLast"))
        val fetched = blocker.downloaded.toList()
        assertEquals(1, fetched.size, "downloaded once, not again as a corrupt file would be: $fetched")

        blocker.release()
        a.syncOk()
        assertTrue(a.db.hasFeed("fbLast"), "received once the cause is gone")
        assertEquals(1, blocker.downloaded.count { it == fetched.single() }, "the cached download was reused: ${blocker.downloaded}")
    }

    /**
     * Leaving its generation (no pointer in place), a's receive from it cannot unpack b's last delta. The sync fails
     * transiently and a does not leave the generation over it — no marker, nothing recorded as lost — and the next
     * sync receives the delta before leaving, so it reaches the new generation.
     */
    @Test
    fun aLocalUnpackFailureBeforeLeavingAGenerationDoesNotLeaveIt() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.syncOk()
        b.db.insertFeed("fbLast", now = 2)
        b.syncOk()
        val g1 = generationOf(cloud)
        cloud.files.remove(pointerName)
        val blocker = UnpackBlocker(a, cloud)
        blocker.on = true

        now += 60_000
        assertTransientFailure(a.repo.sync(), a)
        assertEquals(g1, a.generation(), "a has not left g1")
        assertTrue(markersIn(cloud).isEmpty(), "g1 is not marked: ${markersIn(cloud)}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))
        assertNull(cloud.bytesOf(SYNC_POINTER_PATH), "no new generation was created")

        blocker.release()
        a.syncOk()
        val g2 = generationOf(cloud)
        assertTrue(g2 != g1, "replaced by a new generation")
        assertTrue(a.db.hasFeed("fbLast"), "received from g1 before leaving it")
        val c = device("c", cloud)
        c.syncOk()
        assertEquals(setOf("fa", "fbLast"), feedIds(c), "the new generation carries b's last change")
    }

    /**
     * An older build overwrote the pre-delta file with its full database; the legacy watch cannot unpack it locally.
     * The sync fails transiently (not as a corrupt pre-delta file), and the next one merges it.
     */
    @Test
    fun aPreDeltaFileThatCannotBeUnpackedLocallyIsNotCorrupt() = runTest {
        val cloud = FakeCloudStorage()
        cloud.put(CLOUD_DB_GZ_PATH, PreDeltaFiles.database(PreDeltaFiles.feed("lf1")))
        val a = device("a", cloud)
        a.syncOk()
        cloud.put(CLOUD_DB_GZ_PATH, PreDeltaFiles.database(PreDeltaFiles.feed("lfOlder", updatedAt = 5)), rev = "older-build")
        val blocker = UnpackBlocker(a, cloud)
        blocker.on = true

        now += 60_000
        assertTransientFailure(a.repo.sync(), a)
        assertFalse(a.db.hasFeed("lfOlder"))

        blocker.release()
        a.syncOk()
        assertTrue(a.db.hasFeed("lfOlder"), "merged once the cause is gone")
        assertTrue(PreDeltaFiles.isStub(cloud.bytesOf(CLOUD_DB_GZ_PATH)), "and the stub put back")
    }

    /**
     * A reset finds a full pre-delta database it cannot unpack locally. That is not "not the stub": the reset fails
     * transiently and neither archives nor replaces the file; the next reset does both.
     */
    @Test
    fun aResetThatCannotUnpackThePreDeltaFileLocallyFailsWithoutReplacingIt() = runTest {
        val cloud = FakeCloudStorage()
        cloud.put(CLOUD_DB_GZ_PATH, PreDeltaFiles.database(PreDeltaFiles.feed("lf1")))
        val a = device("a", cloud)
        a.syncOk()
        val written = PreDeltaFiles.database(PreDeltaFiles.feed("lfOlder", updatedAt = 5))
        cloud.put(CLOUD_DB_GZ_PATH, written, rev = "older-build")
        val backups = PreDeltaFiles.backups(cloud)
        val blocker = UnpackBlocker(a, cloud)
        blocker.on = true

        now += 60_000
        val result = a.repo.resetCloudData()
        assertIs<Result.Err>(result, "$result")
        assertIs<CloudStorageException>(result.exception)
        assertContentEquals(written, cloud.bytesOf(CLOUD_DB_GZ_PATH), "the pre-delta file is left as it was")
        assertEquals(backups, PreDeltaFiles.backups(cloud), "nothing archived")

        blocker.release()
        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        assertTrue(PreDeltaFiles.isStub(cloud.bytesOf(CLOUD_DB_GZ_PATH)), "replaced by the stub")
        assertTrue(PreDeltaFiles.backups(cloud).any { cloud.bytesOf(it)!!.contentEquals(written) }, "after archiving it")
    }
    // ---- Reading the unpacked file back ----

    /**
     * Deletes every unpacked download in [device]'s temporary directory while [target] says so, at
     * [SyncHookPoint.AFTER_UNPACK] — between the unpack and the header and hash checks — so reading it back fails
     * locally, as an I/O error would.
     */
    private fun readBackFailure(device: () -> SyncDevice, target: (String) -> Boolean): suspend (SyncHookPoint, String) -> Unit = { point, name ->
        if (point == SyncHookPoint.AFTER_UNPACK && target(name)) {
            device().tempDir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".db") && "-in-" in it.name }.forEach { it.delete() }
        }
    }

    /**
     * The unpacked copy of b's delta cannot be read back for its header and hash check: a local failure, not a corrupt
     * file. The sync fails transiently with no reset offered, and once the cause is gone the next sync merges the delta.
     */
    @Test
    fun anUnpackedFileThatCannotBeReadBackFailsTheSyncTransiently() = runTest {
        val cloud = FakeCloudStorage()
        var failing = false
        lateinit var a: SyncDevice
        var target = ""
        a = device("a", cloud, hook = readBackFailure({ a }) { failing && it == target })
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.syncOk()
        b.db.insertFeed("fbLast", now = 2)
        b.syncOk()
        val bDevice = checkNotNull(b.state(SYNC_STATE_KS_DEVICE_ID))
        val bSeq = checkNotNull(b.state(SYNC_STATE_KS_LAST_SEQ)).toLong()
        target = cloud.transportNames().single { it.kind == TransportFileKind.DELTA && it.device == bDevice && it.number == bSeq }.fileName
        failing = true

        now += 60_000
        assertTransientFailure(a.repo.sync(), a)
        assertFalse(a.db.hasFeed("fbLast"))

        failing = false
        a.syncOk()
        assertTrue(a.db.hasFeed("fbLast"), "received once the cause is gone")
    }

    /**
     * The same local failure on a delta of a generation a has left: the trailing receive does not record it as seen
     * (nor offer a reset, nor fail the sync), and once the cause is gone the next sync merges it.
     */
    @Test
    fun anUnpackedFileOfALeftGenerationThatCannotBeReadBackIsNotRecordedAsSeen() = runTest {
        val cloud = FakeCloudStorage()
        var target: String? = null
        lateinit var a: SyncDevice
        a = device("a", cloud, hook = readBackFailure({ a }) { it == target })
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        val g1 = generationOf(cloud)
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()
        fun trailing() = TrailingReceiveRecord.decode(a.state(SYNC_STATE_KS_TRAILING_RECEIVE))
        assertTrue(g1 in trailing(), "a receives from g1 afterwards: ${trailing()}")

        val bDevice = checkNotNull(b.state(SYNC_STATE_KS_DEVICE_ID))
        val late = cloud.plantDelta(g1, bDevice, checkNotNull(b.state(SYNC_STATE_KS_LAST_SEQ)).toLong() + 1, feedRow("fbLate")).fileName
        target = late
        now += 60_000
        a.syncOk()
        assertFalse(a.db.hasFeed("fbLate"))
        assertFalse(late in trailing().getValue(g1), "not recorded as seen: ${trailing()}")
        assertFalse(offeredAReset(a))

        target = null
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fbLate"), "merged once the cause is gone")
        assertTrue(late in trailing().getValue(g1))
    }
}
