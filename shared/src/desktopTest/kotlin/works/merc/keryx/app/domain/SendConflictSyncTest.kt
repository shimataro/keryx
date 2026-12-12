package works.merc.keryx.app.domain

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_STATE_KS_ATTEMPT
import works.merc.keryx.app.core.SYNC_STATE_KS_LAST_SEQ
import works.merc.keryx.app.core.SyncConflictException
import works.merc.keryx.app.insertFeed
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A send's `create` that answers a conflict ("Sending", step 3, in `docs/sync-architecture.md`). A storage can answer
 * a conflict having written nothing — Nextcloud's lock, a refused Dropbox write — so the send counts as done only once
 * `metadata` finds a file of its name; otherwise the sync fails, nothing is committed, and the next sync sends it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SendConflictSyncTest : StaleCloudFilesSyncTestBase() {

    /** Runs [action] at the next [SyncHookPoint.BEFORE_SEND_UPLOAD] (with the file's name), once armed. */
    private class SendHook {
        var action: (suspend (String) -> Unit)? = null

        suspend fun fire(point: SyncHookPoint, name: String) {
            if (point != SyncHookPoint.BEFORE_SEND_UPLOAD) return
            val run = action ?: return
            action = null
            run(name)
        }
    }

    /** Devices a and b in one generation, a holding the feed "fNew" not yet sent; a's sends run [hook]. */
    private suspend fun TestScope.twoDevicesWithAnUnsentChange(cloud: FakeCloudStorage, hook: SendHook): Pair<SyncDevice, SyncDevice> {
        val a = device("a", cloud, hook = { point, name -> hook.fire(point, name) })
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.syncOk()
        now += 60_000
        a.db.insertFeed("fNew", now = 2)
        return a to b
    }

    private fun SyncDevice.lastSeq(): Long = state(SYNC_STATE_KS_LAST_SEQ)?.toLong() ?: 0L

    @Test
    fun aConflictWithNoFileOfTheNameCommitsNothingAndTheNextSyncSendsTheChange() = runTest {
        val cloud = FakeCloudStorage()
        val hook = SendHook()
        val (a, b) = twoDevicesWithAnUnsentChange(cloud, hook)
        val lastSeq = a.lastSeq()
        val outbox = a.outbox()
        assertTrue(outbox.isNotEmpty(), "the change waits in the outbox")
        var sent: String? = null
        // The storage answers a conflict having written nothing (a lock, a refused write).
        hook.action = { name ->
            sent = name
            cloud.queueCreate(Result.Err(SyncConflictException()))
        }

        val failed = a.repo.sync()
        assertIs<Result.Err>(failed, "the send did not reach the cloud: $failed")
        assertIs<CloudStorageException>(failed.exception)
        val name = assertNotNull(sent)
        assertFalse(name in cloud.names(), "nothing was written")
        assertEquals(outbox, a.outbox(), "the outbox is kept")
        assertEquals(lastSeq, a.lastSeq(), "ks_last_seq is not advanced")
        assertNotNull(a.state(SYNC_STATE_KS_ATTEMPT), "the send is still recorded, to be sent again")

        a.syncOk()
        assertTrue(name in cloud.names(), "the next sync sends the same file")
        assertTrue(a.outbox().isEmpty(), "committed once sent")
        assertNull(a.state(SYNC_STATE_KS_ATTEMPT))
        b.syncOk()
        assertTrue(b.db.hasFeed("fNew"), "the change reaches the other device")
    }

    @Test
    fun aConflictWhoseLookupFailsReturnsTheLookupsFailureAndCommitsNothing() = runTest {
        val cloud = FakeCloudStorage()
        val hook = SendHook()
        val (a, b) = twoDevicesWithAnUnsentChange(cloud, hook)
        val lastSeq = a.lastSeq()
        val outbox = a.outbox()
        val lookupFailure = CloudStorageException("lookup failed")
        hook.action = {
            cloud.queueCreate(Result.Err(SyncConflictException()))
            cloud.queueMetadata(Result.Err(lookupFailure))
        }

        val failed = a.repo.sync()
        assertIs<Result.Err>(failed, "$failed")
        assertSame(lookupFailure, failed.exception, "the lookup's own failure")
        assertEquals(outbox, a.outbox())
        assertEquals(lastSeq, a.lastSeq())

        a.syncOk()
        b.syncOk()
        assertTrue(b.db.hasFeed("fNew"))
    }

    @Test
    fun aConflictWithTheFileAlreadyThereCommitsTheSend() = runTest {
        val cloud = FakeCloudStorage()
        val hook = SendHook()
        val (a, b) = twoDevicesWithAnUnsentChange(cloud, hook)
        val lastSeq = a.lastSeq()
        // The same file is already in the cloud (an earlier create whose response was lost): `create` conflicts.
        hook.action = { name ->
            val pending = assertNotNull(a.dataDir.listFiles { f: File -> f.name.startsWith("pending-") }?.singleOrNull())
            cloud.put(name, pending.readBytes())
        }

        a.syncOk()
        assertTrue(a.outbox().isEmpty(), "committed")
        assertEquals(lastSeq + 1, a.lastSeq())
        assertNull(a.state(SYNC_STATE_KS_ATTEMPT))
        b.syncOk()
        assertTrue(b.db.hasFeed("fNew"), "the file already there carries the change")
    }
}
