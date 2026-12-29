package works.merc.keryx.app.domain

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.AppNotificationAction
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudDownloadNotSavedException
import works.merc.keryx.app.core.CloudDownloadTooLargeException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.CloudStorageFullException
import works.merc.keryx.app.core.ErrorKind
import works.merc.keryx.app.core.KS_DELTA_GRACE_MS
import works.merc.keryx.app.core.KS_STALE_GENERATION_GRACE_MS
import works.merc.keryx.app.core.KeryxException
import works.merc.keryx.app.core.MeteredSyncMode
import works.merc.keryx.app.core.NetworkCondition
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_DEPARTURE_COPIES
import works.merc.keryx.app.core.SYNC_STATE_KS_DEVICE_ID
import works.merc.keryx.app.core.SYNC_STATE_KS_GENERATION
import works.merc.keryx.app.core.SYNC_STATE_KS_LAST_SEQ
import works.merc.keryx.app.core.SYNC_STATE_KS_RECEIVED_SERVER_AT
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_LOST
import works.merc.keryx.app.core.SYNC_STATE_KS_TRAILING_RECEIVE
import works.merc.keryx.app.core.SYNC_STATE_LAST_SYNCED_AT
import works.merc.keryx.app.core.SchemaVersionException
import works.merc.keryx.app.core.SyncFileNames
import works.merc.keryx.app.data.cloud.DriveEmulator
import works.merc.keryx.app.data.cloud.GoogleDriveStorage
import works.merc.keryx.app.insertFeed
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The trailing receive ("Never pointed at again" in `docs/sync-architecture.md`): a device that left its generation
 * after receiving from it goes on receiving, in later syncs, what that generation's listing shows and it has not seen
 * (`ks_trailing_receive`) — so a delta the listing it left by did not show, or one uploaded after that listing, still
 * reaches the new generation through this device's outbox, even when the device that sent it never syncs again.
 * Every interleaving is forced through a hook, the listing's lag through [DriveEmulator.hideFromListings] or
 * [FakeCloudStorage.listingDelay], never timing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class TrailingReceiveSyncTest : StaleCloudFilesSyncTestBase() {

    private val pointerName = SYNC_POINTER_PATH.removePrefix("/")

    /**
     * Thrown from a hook to stand for the process stopping there. An [Error], so the sync's `catch (e: Exception)`
     * handlers let it through to the test.
     */
    private class SimulatedStop : Error("simulated process stop")

    /** a and b share a generation, each with a feed of its own. Returns them and the generation. */
    private suspend fun TestScope.twoDevicesInOneGeneration(
        cloud: FakeCloudStorage,
        aHook: suspend (SyncHookPoint, String) -> Unit = { _, _ -> },
        net: Net = Net(),
    ): Triple<SyncDevice, SyncDevice, String> {
        val a = device("a", cloud, automaticSyncScopeFlow = net.flow, hook = aHook)
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        return Triple(a, b, generationOf(cloud))
    }

    /** [d]'s trailing-receive record. */
    private fun trailing(d: SyncDevice): Map<String, Set<String>> = TrailingReceiveRecord.decode(d.state(SYNC_STATE_KS_TRAILING_RECEIVE))

    /** A delta of [b]'s next number in [generation], as b's next send would name it, holding [statements]. */
    private fun FakeCloudStorage.plantNextDeltaOf(b: SyncDevice, generation: String, vararg statements: String): String {
        val device = checkNotNull(b.state(SYNC_STATE_KS_DEVICE_ID))
        val seq = checkNotNull(b.state(SYNC_STATE_KS_LAST_SEQ)).toLong() + 1
        return plantDelta(generation, device, seq, *statements).fileName
    }

    /** Whether [d] was offered the cloud-data reset, or had its automatic syncs suspended. */
    private fun offeredAReset(d: SyncDevice): Boolean =
        d.repo.autoSyncSuspended.value || d.notificationCenter.items.value.any { it.action == AppNotificationAction.ResetCloudData }

    // ---- A delta the receive before leaving did not see ----

    /**
     * On Google Drive, b's last delta into g1 is missing from `files.list` when a leaves g1 (the pointer removed) and
     * for a's next listing, and b never syncs again. a's next sync receives it from g1 all the same, and c, joining a's
     * new generation, gets b's change through a.
     */
    @Test
    fun aDeltaTheLeavingListingDidNotShowIsReceivedLaterAndReachesTheNewGeneration() = slowTest {
        val drive = DriveEmulator()
        fun driveDevice(label: String) =
            SyncDevice(label, GoogleDriveStorage(drive.client(), accessTokenProvider = { Result.Ok("tok") }), clock, backgroundScope, ids)
                .also { devices += it }
        val a = driveDevice("a")
        val b = driveDevice("b")
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        b.db.insertFeed("fbLast", now = 3)
        b.repo.testHook = { point, name ->
            // Once the upload has landed, the next two listings that would show it leave it out.
            if (point == SyncHookPoint.AFTER_SEND_UPLOAD) drive.hideFromListings(name, 2)
        }
        b.syncOk()
        val g1 = TransportFileName.parse(checkNotNull(drive.files.values.map { it.name }.firstOrNull { it.startsWith("ks-") && it.endsWith(".db.gz") }))!!.generation
        drive.files.remove(checkNotNull(drive.fileNamed(pointerName)).id)

        now += 60_000
        a.syncOk()
        assertFalse(a.db.hasFeed("fbLast"), "neither the leaving listing nor the new generation's showed b's last delta")
        assertTrue(g1 in trailing(a), "a goes on receiving from g1: ${trailing(a)}")

        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fbLast"), "received from g1 once the listing shows it")

        val c = driveDevice("c")
        c.syncOk()
        assertEquals(setOf("fa", "fb", "fbLast"), feedIds(c), "b's last change reached the new generation through a")
    }

    /**
     * b's delta lands in g1 after a's receive before leaving listed g1 (forced at [SyncHookPoint.BEFORE_LEAVING_JOIN],
     * between that receive and the join), and b never syncs again. The same sync of a, listing g1 again after the join,
     * receives it, and c gets it from a's new generation.
     */
    @Test
    fun aDeltaUploadedAfterTheLeavingListingIsReceivedInTheSameSync() = runTest {
        val cloud = FakeCloudStorage()
        lateinit var b: SyncDevice
        var g1 = ""
        var planted: String? = null
        val (a, bDevice, gen) = twoDevicesInOneGeneration(cloud, aHook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_LEAVING_JOIN && planted == null) {
                planted = cloud.plantNextDeltaOf(b, g1, feedRow("fbLate"))
            }
        })
        b = bDevice
        g1 = gen
        cloud.files.remove(pointerName)

        now += 60_000
        a.syncOk()
        assertNotEquals(g1, generationOf(cloud), "replaced by a new generation")
        assertTrue(planted != null, "the delta landed between the leaving receive and the join")
        assertTrue(a.db.hasFeed("fbLate"), "the same sync received it from g1")
        assertTrue(planted in trailing(a).getValue(g1), "and recorded it as seen")

        val c = device("c", cloud)
        c.syncOk()
        assertTrue(c.db.hasFeed("fbLate"), "it reached the new generation: ${feedIds(c)}")
    }

    /**
     * b's delta lands in g1 between a's receive before leaving and the join, as above, but its download in the same sync
     * fails, so a records it as unseen and places no receipt for g1, which it left. The delta is then deleted, and g1's
     * files may not go, since nothing retires g1 yet: a's next sync still looks it up, finds it gone and records it as
     * seen, so its receipt retires g1 — the lookup does not wait for g1's files to be allowed to go, which would wait for
     * that receipt in turn. The record stays until g1's files may go.
     */
    @Test
    fun anUnseenFileOfAGenerationLeftAwaitingItsReceiptIsLookedUpBeforeItsFilesMayGo() = runTest {
        val cloud = FakeCloudStorage()
        lateinit var b: SyncDevice
        var g1 = ""
        var planted: String? = null
        val (a, bDevice, gen) = twoDevicesInOneGeneration(cloud, aHook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_LEAVING_JOIN && planted == null) {
                val late = cloud.plantNextDeltaOf(b, g1, feedRow("fbLate"))
                planted = late
                cloud.downloadHook = { name -> if (name == late) cloud.queueDownload(Result.Err(CloudStorageException("HTTP 503"))) }
            }
        })
        b = bDevice
        g1 = gen
        cloud.files.remove(pointerName)

        now += 60_000
        a.syncOk()
        val late = checkNotNull(planted)
        val g2 = generationOf(cloud)
        assertNotEquals(g1, g2, "replaced by a new generation")
        assertFalse(a.db.hasFeed("fbLate"))
        assertNotNull(knownOf(a, g1, late), "recorded as unseen: ${trailingFull(a)}")
        assertTrue(receiptTargetsOf(cloud, g1).isEmpty(), "no receipt while a file of g1 is unseen: ${cloud.names()}")
        assertEquals(g1, a.state(SYNC_STATE_KS_RETIRE_LOST))

        cloud.downloadHook = null
        cloud.files.remove(late)
        now += 60_000
        a.syncOk()
        assertTrue(late in trailing(a).getValue(g1), "found gone and recorded as seen: ${trailingFull(a)}")
        assertEquals(setOf(g2), receiptTargetsOf(cloud, g1), "a's receipt retires g1: ${cloud.names()}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))
        assertTrue(g1 in trailing(a), "the record stays while g1's files may not go")

        now += KS_STALE_GENERATION_GRACE_MS + 60_000
        a.syncOk()
        assertNull(trailing(a)[g1], "the record ends once g1's files may go")
    }

    /**
     * The same, with the listing lagging ([FakeCloudStorage.listingDelay]) instead: the delta b sent before a left g1
     * is missing from a's next two listings, the receive before leaving's and the new generation's, and the sync after
     * receives it.
     */
    @Test
    fun aDeltaALaggingListingHidAtTheLeaveIsReceivedByTheNextSync() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        b.db.insertFeed("fbLast", now = 3)
        cloud.listingDelay = { 2L }
        b.syncOk()
        cloud.listingDelay = { 0L }
        cloud.files.remove(pointerName)

        now += 60_000
        a.syncOk()
        assertFalse(a.db.hasFeed("fbLast"))
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fbLast"))
        assertTrue(g1 in trailing(a))
    }

    /**
     * a, in g1, received recently, so its ordinary receive fetches no base it does not know. Device x's deltas 2 and 3
     * are folded into x's base B — named in its `ks_covered`, since they are as young as B — and delta 3 is then deleted,
     * still listed (a lagging listing). The pointer is removed and a leaves g1: its receive before leaving fetches B,
     * which alone holds x's third change, even though no gap shows (delta 3 is listed). B, received, is recorded as seen;
     * a carries the change into its new generation, where a device joining later finds it.
     */
    @Test
    fun aBaseCoveringADeltaListedButGoneWhenLeavingIsReceived() = runTest {
        val cloud = FakeCloudStorage()
        val (a, _, g1) = twoDevicesInOneGeneration(cloud)
        val x = "0fffffff-ffff-4fff-bfff-ffffffffffff"
        cloud.plantDelta(g1, x, 1, feedRow("fx1"))
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fx1"))
        assertTrue(a.state(SYNC_STATE_KS_RECEIVED_SERVER_AT) != null, "a received recently, so its receive is not stale")

        val d2 = cloud.plantDelta(g1, x, 2, feedRow("fx2"))
        val d3 = cloud.plantDelta(g1, x, 3, feedRow("fx3"))
        val base = cloud.plantBase(
            g1, x, mapOf(x to 1L),
            feedRow("fx1"), feedRow("fx2"), feedRow("fx3"),
            "INSERT INTO ks_covered (name, created_at) VALUES ('${d2.fileName}', ${d2.createdAt}), ('${d3.fileName}', ${d3.createdAt})",
        )
        cloud.ghostListings = { 1_000L }
        assertIs<Result.Ok<Unit>>(cloud.delete(d3.fileName))
        cloud.files.remove(pointerName)

        now += 60_000
        a.syncOk()
        assertNotEquals(g1, generationOf(cloud), "replaced by a new generation")
        assertTrue(a.db.hasFeed("fx2"))
        assertTrue(a.db.hasFeed("fx3"), "the base holding the gone delta's change was received before leaving")
        assertTrue(base.fileName in trailing(a).getValue(g1), "${trailing(a)}")

        val c = device("c", cloud)
        c.syncOk()
        assertTrue(c.db.hasFeed("fx3"), "it reached the new generation: ${feedIds(c)}")
    }

    // ---- Capture ----

    /**
     * The trailing merge runs with capture on: right before a's next send, the outbox holds the feed the merge added,
     * and nothing for a feed the merged file carries unchanged from a's own copy.
     */
    @Test
    fun theTrailingMergeRecordsWhatItChangesAndNothingElse() = runTest {
        val cloud = FakeCloudStorage()
        var captured: List<String>? = null
        var aRef: SyncDevice? = null
        val (a, b, g1) = twoDevicesInOneGeneration(cloud, aHook = { point, _ ->
            val armed = aRef
            if (point == SyncHookPoint.BEFORE_SEND_UPLOAD && armed != null && captured == null) {
                captured = armed.outbox().filter { it.tbl == "feeds" }.map { it.pk }
            }
        })
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()
        assertTrue(g1 in trailing(a))

        // "fb" with an older stamp than a's copy: the merge keeps a's row, which changes nothing.
        val held = a.db.feedsQueries.getById("fb").executeAsOne()
        cloud.plantNextDeltaOf(
            b, g1, feedRow("fbLate"),
            "INSERT INTO feeds (id, url, title, updated_at, created_at, sort_order) " +
                "VALUES ('fb', '${held.url}', 'Older', ${held.updated_at - 1}, ${held.created_at}, ${held.sort_order})",
        )
        aRef = a
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fbLate"))
        assertEquals(listOf("fbLate"), captured, "only the changed row is recorded for sending")
    }

    /**
     * A delta left in g1 holds a feed's content as every device has it, under a later stamp: a row the capture triggers see
     * no change in. a passes the stamp on all the same, so c, in the new generation only, ranks later content as a does;
     * then nothing more is sent back and forth.
     */
    @Test
    fun aStampAloneReceivedLaterReachesTheNewGeneration() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()
        val c = device("c", cloud)
        c.syncOk()

        val held = a.db.feedsQueries.getById("fa").executeAsOne()
        cloud.plantNextDeltaOf(
            b, g1,
            "INSERT INTO feeds (id, url, title, updated_at, created_at, sort_order) " +
                "VALUES ('fa', '${held.url}', '${held.title}', 5000, ${held.created_at}, ${held.sort_order})",
        )
        fun stamps() = listOf(a, c).map { it.db.feedsQueries.getById("fa").executeAsOne().updated_at }
        now += 60_000
        a.syncOk()
        c.syncOk()
        assertEquals(listOf(5000L, 5000L), stamps())

        val files = cloud.names()
        repeat(3) {
            now += 60_000
            a.syncOk()
            c.syncOk()
        }
        assertEquals(files, cloud.names(), "nothing is left to pass on")
    }

    // ---- Failures ----

    /**
     * The trailing receive's download fails: the sync still succeeds, the delta stays unseen, and the next sync
     * receives it.
     */
    @Test
    fun aTransientFailureDoesNotFailTheSyncAndIsRetried() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()

        val late = cloud.plantNextDeltaOf(b, g1, feedRow("fbLate"))
        cloud.downloadHook = { name -> if (name == late) cloud.queueDownload(Result.Err(CloudStorageException("HTTP 503"))) }
        a.db.insertFeed("faNew", now = 5)
        now += 60_000
        val receives = a.repo.completedReceives.value.count
        a.syncOk()
        assertEquals(receives, a.repo.completedReceives.value.count, "a sync with a left generation's file still to receive")
        assertTrue(a.outbox().isEmpty(), "the send does not wait for it")
        assertFalse(a.db.hasFeed("fbLate"))
        assertFalse(late in trailing(a).getValue(g1), "not recorded as seen")
        assertFalse(offeredAReset(a))

        cloud.downloadHook = null
        now += 60_000
        a.syncOk()
        assertEquals(receives + 1, a.repo.completedReceives.value.count, "received by now")
        assertTrue(a.db.hasFeed("fbLate"))
        assertTrue(late in trailing(a).getValue(g1))
    }

    /**
     * The trailing receive's download of a listed delta fails while a lookup by name misses it (Google Drive's lag), though
     * the file is still there by its listing entry: the fetch is a failure, not a file gone, so the delta is not recorded
     * as seen; once downloads recover, the next sync merges it.
     */
    @Test
    fun aFailedDownloadWhoseNameLookupMissesAListedFileIsNotTakenAsGone() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()

        val late = cloud.plantNextDeltaOf(b, g1, feedRow("fbLate"))
        cloud.downloadHook = { name -> if (name == late) cloud.queueDownload(Result.Err(CloudStorageException("HTTP 503"))) }
        cloud.metadataHook = { path -> if (path.removePrefix("/") == late) cloud.queueMetadata(Result.Ok(null)) }
        now += 60_000
        a.syncOk()
        assertFalse(a.db.hasFeed("fbLate"))
        assertFalse(late in trailing(a).getValue(g1), "a failed download is not a file gone: ${trailing(a)}")

        cloud.downloadHook = null
        cloud.metadataHook = null
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fbLate"), "merged once downloads recover")
        assertTrue(late in trailing(a).getValue(g1))
    }

    // ---- Google Drive: a listed copy gone while another of the same name stays ----

    /** A device on [drive]'s Google Drive. */
    private fun TestScope.driveDevice(drive: DriveEmulator, label: String) =
        SyncDevice(label, GoogleDriveStorage(drive.client(), accessTokenProvider = { Result.Ok("tok") }), clock, backgroundScope, ids)
            .also { devices += it }

    /** The generation [drive]'s pointer names. */
    private fun generationOf(drive: DriveEmulator): String =
        (SyncPointer.parse(checkNotNull(drive.fileNamed(pointerName)).content.decodeToString()) as Result.Ok).value.generation

    /**
     * Two copies of one delta into [generation] holding [feed], as Drive can hold two files of one name: the first one
     * stored is the one a listing entry names (equal sizes keep the first listed). Returns the name.
     */
    private fun DriveEmulator.plantTwoCopies(generation: String, feed: String): String {
        val (name, bytes) = SyncFiles.transportFile(
            TransportMeta(generation, TransportFileKind.DELTA, "77777777-7777-4777-8777-777777777777", 1, now),
            feedRow(feed),
        )
        for (id in listOf("idcopy0001", "idcopy0002")) files[id] = DriveEmulator.DriveFile(id, name.fileName, 1, bytes)
        return name.fileName
    }

    /**
     * Arms [drive] for the next sync: the next full listing still shows the copies of [name], and right after it the
     * copies in [remove] are deleted; while [failDownloads] says so, every download of a copy of [name] that is left
     * loses its response (a dropped connection, retried and then given up).
     */
    private fun DriveEmulator.afterTheListing(name: String, remove: List<String>, failDownloads: () -> Boolean) {
        var listed = false
        dropResponseOf = { request ->
            when {
                request.kind == DriveEmulator.Kind.LIST && request.name == null && !listed -> {
                    listed = true
                    remove.forEach { files.remove(it) }
                    false
                }
                request.kind == DriveEmulator.Kind.GET && request.name == name -> failDownloads()
                else -> false
            }
        }
    }

    /**
     * On Google Drive, a left generation holds two copies of one delta. Right after a's listing names the first, that
     * copy is deleted, and downloading the other — the fallback by name — fails. The listed copy's id being gone is not
     * the file being gone, since its name still finds the other: the delta is not recorded as seen, and the next sync,
     * downloading the other copy, merges it.
     */
    @Test
    fun aListedDriveCopyGoneWhileAnotherOfItsNameStaysIsNotTakenAsGone() = slowTest {
        val drive = DriveEmulator()
        val a = driveDevice(drive, "a")
        val b = driveDevice(drive, "b")
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        val g1 = generationOf(drive)
        drive.files.remove(checkNotNull(drive.fileNamed(pointerName)).id)
        now += 60_000
        a.syncOk()
        assertTrue(g1 in trailing(a))

        val late = drive.plantTwoCopies(g1, "fLate")
        drive.afterTheListing(late, remove = listOf("idcopy0001"), failDownloads = { true })
        now += 60_000
        a.syncOk()
        assertFalse(a.db.hasFeed("fLate"))
        assertFalse(late in trailing(a).getValue(g1), "not taken as gone while its name finds a copy: ${trailing(a)}")

        drive.dropResponseOf = { false }
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fLate"), "the other copy is merged")
        assertTrue(late in trailing(a).getValue(g1))
    }

    /** As above, but with both copies deleted after the listing: the delta is gone, and recorded as seen unmerged. */
    @Test
    fun aListedDriveDeltaWhoseEveryCopyIsGoneIsTakenAsGone() = slowTest {
        val drive = DriveEmulator()
        val a = driveDevice(drive, "a")
        val b = driveDevice(drive, "b")
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        val g1 = generationOf(drive)
        drive.files.remove(checkNotNull(drive.fileNamed(pointerName)).id)
        now += 60_000
        a.syncOk()

        val late = drive.plantTwoCopies(g1, "fLate")
        drive.afterTheListing(late, remove = listOf("idcopy0001", "idcopy0002"), failDownloads = { false })
        now += 60_000
        a.syncOk()
        assertFalse(a.db.hasFeed("fLate"))
        assertTrue(late in trailing(a).getValue(g1), "gone, so settled: ${trailing(a)}")
    }

    /**
     * The same in the current generation: the listed copy gone while the other's download fails is a failed download,
     * which fails the sync (not a file gone, which would let it complete without the delta), and the next sync merges
     * the other copy.
     */
    @Test
    fun aListedDriveCopyGoneInTheCurrentGenerationIsAFailedDownload() = slowTest {
        val drive = DriveEmulator()
        val a = driveDevice(drive, "a")
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val late = drive.plantTwoCopies(generationOf(drive), "fLate")
        drive.afterTheListing(late, remove = listOf("idcopy0001"), failDownloads = { true })

        now += 60_000
        val result = a.repo.sync()
        assertIs<Result.Err>(result, "$result")
        assertIs<CloudStorageException>(result.exception)
        assertFalse(a.db.hasFeed("fLate"))

        drive.dropResponseOf = { false }
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fLate"), "the other copy is merged")
    }

    // ---- Google Drive: every copy this device knows of decides whether a file is gone ----

    /** a and b on [drive] share g1, then a leaves g1 (its pointer removed) and receives from it. Returns a and g1. */
    private suspend fun TestScope.driveDeviceThatLeft(drive: DriveEmulator): Pair<SyncDevice, String> {
        val a = driveDevice(drive, "a")
        val b = driveDevice(drive, "b")
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        val g1 = generationOf(drive)
        drive.files.remove(checkNotNull(drive.fileNamed(pointerName)).id)
        now += 60_000
        a.syncOk()
        assertTrue(g1 in trailing(a))
        return a to g1
    }

    /**
     * Arms [drive] for the next sync: right after its next full listing, the copies in [remove] are deleted and, when
     * [hideName], every copy of [name] is hidden from listings and name lookups; while [failLookups] says so, every request
     * by id for a copy of [name] that is left loses its response (a dropped connection, retried and then given up).
     */
    private fun DriveEmulator.afterTheListingHide(name: String, remove: List<String>, hideName: Boolean, failLookups: () -> Boolean) {
        var listed = false
        dropResponseOf = { request ->
            when {
                request.kind == DriveEmulator.Kind.LIST && request.name == null && !listed -> {
                    listed = true
                    remove.forEach { files.remove(it) }
                    if (hideName) hideFromListings(name, 1_000)
                    false
                }
                request.kind == DriveEmulator.Kind.GET && request.name == name -> failLookups()
                else -> false
            }
        }
    }

    /**
     * On Google Drive, g1's listing shows copies A and B of one delta, and names A. Right after the listing, A is deleted
     * and the name hidden from listings and name lookups, so the download by A fails (a 404, and the fallback by name finds
     * nothing). B is still there by its id — or, with [bLookupFails], its lookup fails — so the delta is not taken as gone
     * and not recorded as seen; the sync completes, and the next one, with B visible, merges it.
     */
    private suspend fun TestScope.aListedDuplicateKeepsTheDeltaUnseen(bLookupFails: Boolean) {
        val drive = DriveEmulator()
        val (a, g1) = driveDeviceThatLeft(drive)
        val late = drive.plantTwoCopies(g1, "fLate")
        drive.afterTheListingHide(late, remove = listOf("idcopy0001"), hideName = true, failLookups = { bLookupFails })
        now += 60_000
        a.syncOk()
        assertFalse(a.db.hasFeed("fLate"))
        assertFalse(late in trailing(a).getValue(g1), "not gone while another listed copy is not known absent: ${trailing(a)}")

        drive.dropResponseOf = { false }
        drive.hideFromListings(late, 0)
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fLate"), "the other copy is merged")
        assertTrue(late in trailing(a).getValue(g1))
    }

    @Test
    fun aListedDuplicateStillThereKeepsAFailedDownloadUnseen() = slowTest {
        aListedDuplicateKeepsTheDeltaUnseen(bLookupFails = false)
    }

    @Test
    fun aListedDuplicateWhoseLookupFailsKeepsAFailedDownloadUnseen() = slowTest {
        aListedDuplicateKeepsTheDeltaUnseen(bLookupFails = true)
    }

    /** What happens to copy B of a pending newer-schema file in [aPendingCopyDecidesWhetherTheFileIsGone]. */
    private enum class CopyB { THERE, LOOKUP_FAILS, GONE }

    /**
     * On Google Drive, a left g1 holds copies A and B of a newer-schema delta, both listed, so sync 1 records both
     * revisions while it awaits an update. The OS then clears the cache, B is hidden from listings and name lookups, and
     * right after sync 2's listing (which shows A alone) A is deleted, so its download fails. With B still there by its
     * id, or its lookup failing, the file stays pending — not seen — and the sync asks for the update; with B gone too,
     * every known copy is absent and the name finds nothing, so it is settled as gone.
     */
    private suspend fun TestScope.aPendingCopyDecidesWhetherTheFileIsGone(b: CopyB) {
        val drive = DriveEmulator()
        val (a, g1) = driveDeviceThatLeft(drive)
        val (newerName, bytes) = SyncFiles.transportFile(
            TransportMeta(g1, TransportFileKind.DELTA, "55555555-5555-4555-8555-555555555555", 1, now),
            "PRAGMA user_version = ${TransportSchema.VERSION + 1}",
        )
        val newer = newerName.fileName
        for (id in listOf("idcopyA001", "idcopyB002")) drive.files[id] = DriveEmulator.DriveFile(id, newer, 1, bytes)
        now += 60_000
        a.syncAsksForUpdate("sync 1")
        assertEquals(setOf("idcopyA001:1", "idcopyB002:1"), revsOf(a, g1, newer), "${trailingFull(a)}")

        File(a.tempDir, "ks-cache").deleteRecursively()
        drive.hideIdFromListings("idcopyB002", 1_000)
        val remove = if (b == CopyB.GONE) listOf("idcopyA001", "idcopyB002") else listOf("idcopyA001")
        drive.afterTheListingHide(newer, remove, hideName = false, failLookups = { b == CopyB.LOOKUP_FAILS })
        now += 60_000
        if (b == CopyB.GONE) {
            a.syncOk()
            assertTrue(newer in trailing(a).getValue(g1), "every known copy absent: settled as gone: ${trailingFull(a)}")
            assertNull(revsOf(a, g1, newer), "${trailingFull(a)}")
        } else {
            a.syncAsksForUpdate("sync 2")
            assertFalse(newer in trailing(a).getValue(g1), "not seen while copy B is not known absent: ${trailingFull(a)}")
            assertTrue("idcopyB002:1" in revsOf(a, g1, newer).orEmpty(), "${trailingFull(a)}")
        }
    }

    @Test
    fun aPendingCopyStillThereKeepsAFailedDownloadPending() = slowTest {
        aPendingCopyDecidesWhetherTheFileIsGone(CopyB.THERE)
    }

    @Test
    fun aPendingCopyWhoseLookupFailsKeepsAFailedDownloadPending() = slowTest {
        aPendingCopyDecidesWhetherTheFileIsGone(CopyB.LOOKUP_FAILS)
    }

    @Test
    fun aPendingFileWhoseEveryKnownCopyIsGoneIsSettledAsGone() = slowTest {
        aPendingCopyDecidesWhetherTheFileIsGone(CopyB.GONE)
    }

    // ---- Google Drive: the copies an earlier listing showed of a file not seen yet ----

    /** The revisions [d] records for [name], an unseen file of [generation] not awaiting an update. */
    private fun knownOf(d: SyncDevice, generation: String, name: String): Set<String>? = trailingFull(d).known[generation]?.get(name)

    /** The ids of [drive]'s files of [generation]. */
    private fun g1FilesOf(drive: DriveEmulator, generation: String): Set<String> =
        drive.files.values.filter { TransportFileName.parse(it.name)?.generation == generation }.map { it.id }.toSet()

    /**
     * Arms [drive] so that every request by id for a copy of [name] loses its response (a dropped connection, retried
     * and then given up): its download fails transiently and its lookups by id fail, so the file stays unseen.
     */
    private fun DriveEmulator.failEveryRequestFor(name: String) {
        dropResponseOf = { request -> request.kind == DriveEmulator.Kind.GET && request.name == name }
    }

    /**
     * The review's interleaving: on Google Drive, sync 1 lists copies A and B of an ordinary delta of a left g1 and its
     * download fails transiently, so it stays unseen — with both copies recorded. Sync 2's listing shows A alone (B hidden
     * from listings and name lookups), and A is deleted right after it: the download by A's id gets a 404, the fallback by
     * name finds nothing, but B — recorded by sync 1 — is found by its id, so the delta is not taken as gone and not
     * recorded as seen unmerged. Once B is shown again, it is merged.
     */
    @Test
    fun aCopyAnEarlierListingShowedKeepsAFailedDownloadUnseen() = slowTest {
        val drive = DriveEmulator()
        val (a, g1) = driveDeviceThatLeft(drive)
        val late = drive.plantTwoCopies(g1, "fLate")
        drive.failEveryRequestFor(late)
        now += 60_000
        a.syncOk()
        assertFalse(late in trailing(a).getValue(g1), "${trailing(a)}")
        assertEquals(setOf("idcopy0001:1", "idcopy0002:1"), knownOf(a, g1, late), "every listed copy is recorded: ${trailingFull(a)}")

        drive.hideIdFromListings("idcopy0002", 1_000)
        drive.afterTheListingHide(late, remove = listOf("idcopy0001"), hideName = false, failLookups = { false })
        now += 60_000
        a.syncOk()
        assertFalse(a.db.hasFeed("fLate"))
        assertFalse(late in trailing(a).getValue(g1), "not gone while copy B, listed before, is found by its id: ${trailingFull(a)}")

        drive.dropResponseOf = { false }
        drive.hideIdFromListings("idcopy0002", 0)
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fLate"), "copy B is merged")
        assertTrue(late in trailing(a).getValue(g1))
        assertNull(knownOf(a, g1, late), "seen, so its copies go: ${trailingFull(a)}")
    }

    /**
     * Sync 1 lists copies A and B of a delta of g1 and its download fails, so it stays unseen. From then on every listing
     * omits the name, A is deleted, and g1's files may go by the server's clock: the record and g1's files stay while B is
     * found by its id (A, found absent, is dropped). Once B is deleted too, the delta is recorded as seen, unmerged, and
     * the record ends.
     */
    @Test
    fun anUnseenFileEveryLaterListingOmitsKeepsTheRecordWhileACopyIsFound() = slowTest {
        val drive = DriveEmulator()
        val (a, g1) = driveDeviceThatLeft(drive)
        val late = drive.plantTwoCopies(g1, "fLate")
        drive.failEveryRequestFor(late)
        now += 60_000
        a.syncOk()
        assertEquals(setOf("idcopy0001:1", "idcopy0002:1"), knownOf(a, g1, late), "${trailingFull(a)}")

        drive.dropResponseOf = { false }
        drive.hideFromListings(late, 1_000)
        drive.files.remove("idcopy0001")
        val g1Files = g1FilesOf(drive, g1)
        // Every file is long past its grace period by the server's clock.
        drive.listingDate = "Sat, 01 Jan 2028 00:00:00 GMT"
        for (round in 2..3) {
            now += 60_000
            a.syncOk()
            assertTrue(g1 in trailing(a), "sync $round: the record stays while copy B is found: ${trailingFull(a)}")
            assertFalse(late in trailing(a).getValue(g1), "sync $round: ${trailingFull(a)}")
            assertEquals(setOf("idcopy0002:1"), knownOf(a, g1, late), "sync $round: A, found absent, is dropped once B is found")
            assertTrue(drive.files.keys.containsAll(g1Files), "sync $round: nothing of g1 is deleted: ${drive.files.values.map { it.name }}")
        }

        drive.files.remove("idcopy0002")
        now += 60_000
        a.syncOk()
        assertFalse(a.db.hasFeed("fLate"))
        assertNull(trailing(a)[g1], "every copy gone: recorded as seen, and the record ends: ${trailingFull(a)}")
    }

    /**
     * On Google Drive, a's own g1 holds an unusable delta whose name sorts first and a valid one (copies A and B), when a,
     * finding no pointer, receives from g1 before leaving it: the unusable file stops that receive, which leaves the valid
     * delta listed and not settled — and its copies recorded. From right after that listing on, every listing omits the
     * valid delta; A is deleted, and g1's files may go by the server's clock: the record and g1's files stay while B is
     * found by its id, and the delta is not recorded as seen.
     */
    @Test
    fun aFileTheReceiveBeforeLeavingListedAndDidNotSettleKeepsTheRecord() = slowTest {
        val drive = DriveEmulator()
        val a = driveDevice(drive, "a")
        val b = driveDevice(drive, "b")
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        val g1 = generationOf(drive)
        val late = drive.plantTwoCopies(g1, "fLate")
        // Sorts before every other device's delta: it stops the receive before leaving.
        val corrupt = TransportFileName(g1, TransportFileKind.DELTA, "00000000-0000-4000-8000-000000000001", 1, now, "0123456789ab").fileName
        check(corrupt < late)
        drive.files["idcorrupt1"] = DriveEmulator.DriveFile("idcorrupt1", corrupt, 1, "not gzip".encodeToByteArray())
        drive.files.remove(checkNotNull(drive.fileNamed(pointerName)).id)
        a.repo.testHook = { point, _ ->
            // Between the receive before leaving and the join: every later listing omits the valid delta.
            if (point == SyncHookPoint.BEFORE_LEAVING_JOIN) drive.hideFromListings(late, 1_000)
        }
        now += 60_000
        a.syncOk()
        assertNotEquals(g1, a.state(SYNC_STATE_KS_GENERATION), "a left g1")
        assertFalse(a.db.hasFeed("fLate"))
        assertTrue(corrupt in trailing(a).getValue(g1), "the unusable file is recorded unmerged: ${trailingFull(a)}")
        assertFalse(late in trailing(a).getValue(g1), "${trailingFull(a)}")
        assertEquals(setOf("idcopy0001:1", "idcopy0002:1"), knownOf(a, g1, late), "the leaving listing's copies: ${trailingFull(a)}")

        a.repo.testHook = null
        drive.files.remove("idcopy0001")
        val g1Files = g1FilesOf(drive, g1)
        drive.listingDate = "Sat, 01 Jan 2028 00:00:00 GMT"
        now += 60_000
        a.syncOk()
        assertTrue(g1 in trailing(a), "the record stays while copy B is found: ${trailingFull(a)}")
        assertFalse(late in trailing(a).getValue(g1), "${trailingFull(a)}")
        assertTrue(drive.files.keys.containsAll(g1Files), "nothing of g1 is deleted: ${drive.files.values.map { it.name }}")
    }

    /**
     * On Google Drive, a's own g1 holds an unusable delta and a valid file of [kind] — a delta whose name sorts before the
     * unusable one's, so its download starts first, or a base, which the receive fetches before any delta — as copy A,
     * when a, finding no pointer, receives from g1 before leaving it. Right after that receive's listing names A, A is
     * deleted and copy B of the same name and content created: the download by A's id falls back by name to B and
     * succeeds, and then the unusable delta stops the receive, which leaves the valid file listed and not settled. The
     * join records B beside A. From then on every listing and name lookup omits the file and g1's files may go by the
     * server's clock: the record and g1's files stay while B is found by its id, and once B is shown again it is merged.
     */
    private suspend fun TestScope.aCopyTheReceiveBeforeLeavingFellBackToIsRecorded(kind: TransportFileKind) {
        val drive = DriveEmulator()
        val a = driveDevice(drive, "a")
        val b = driveDevice(drive, "b")
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        val g1 = generationOf(drive)
        val (lateName, bytes) = SyncFiles.transportFile(
            TransportMeta(g1, kind, "66666666-6666-4666-8666-666666666666", 1, now),
            feedRow("fLate"),
        )
        val late = lateName.fileName
        // Sorts after the valid delta: its failure stops new downloads only once that one has started.
        val corrupt = TransportFileName(g1, TransportFileKind.DELTA, "ffffffff-ffff-4fff-bfff-ffffffffffff", 1, now, "0123456789ab").fileName
        check(kind == TransportFileKind.BASE || late < corrupt)
        drive.files["idcorrupt1"] = DriveEmulator.DriveFile("idcorrupt1", corrupt, 1, "not gzip".encodeToByteArray())
        drive.files["idcopyA001"] = DriveEmulator.DriveFile("idcopyA001", late, 1, bytes)
        drive.files.remove(checkNotNull(drive.fileNamed(pointerName)).id)
        var listed = false
        drive.dropResponseOf = { request ->
            if (request.kind == DriveEmulator.Kind.LIST && request.name == null && !listed) {
                listed = true
                drive.files.remove("idcopyA001")
                drive.files["idcopyB002"] = DriveEmulator.DriveFile("idcopyB002", late, 1, bytes)
            }
            false
        }
        a.repo.testHook = { point, _ ->
            // Between the receive before leaving and the join: every later listing and name lookup omits the file.
            if (point == SyncHookPoint.BEFORE_LEAVING_JOIN) drive.hideFromListings(late, 1_000)
        }
        now += 60_000
        a.syncOk()
        assertNotEquals(g1, a.state(SYNC_STATE_KS_GENERATION), "a left g1")
        assertFalse(a.db.hasFeed("fLate"))
        assertTrue(corrupt in trailing(a).getValue(g1), "the unusable file is recorded unmerged: ${trailingFull(a)}")
        assertFalse(late in trailing(a).getValue(g1), "${trailingFull(a)}")
        assertEquals(setOf("idcopyA001:1", "idcopyB002:1"), knownOf(a, g1, late), "the listed copy and the one the fallback reached: ${trailingFull(a)}")

        a.repo.testHook = null
        drive.dropResponseOf = { false }
        val g1Files = g1FilesOf(drive, g1)
        // Every file is long past its grace period by the server's clock.
        drive.listingDate = "Sat, 01 Jan 2028 00:00:00 GMT"
        now += 60_000
        a.syncOk()
        assertTrue(g1 in trailing(a), "the record stays while copy B is found: ${trailingFull(a)}")
        assertFalse(late in trailing(a).getValue(g1), "${trailingFull(a)}")
        assertEquals(setOf("idcopyB002:1"), knownOf(a, g1, late), "A, found absent, is dropped once B is found: ${trailingFull(a)}")
        assertTrue(drive.files.keys.containsAll(g1Files), "nothing of g1 is deleted: ${drive.files.values.map { it.name }}")

        drive.hideFromListings(late, 0)
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fLate"), "copy B is merged once listed")
        assertTrue(g1 in trailing(a), "g1's files may not go before a's receipt retires it: ${trailingFull(a)}")
        assertTrue(drive.files.values.any { SyncFileNames.receiptMarker(it.name)?.generation == g1 }, "every file seen: a's receipt retires g1")

        now += 60_000
        a.syncOk()
        assertNull(trailing(a)[g1], "every file seen and g1's files may go: the record ends: ${trailingFull(a)}")
    }

    /** [aCopyTheReceiveBeforeLeavingFellBackToIsRecorded] for a delta, downloaded among several at once. */
    @Test
    fun aCopyADeltaDownloadBeforeLeavingFellBackToIsRecorded() = slowTest {
        aCopyTheReceiveBeforeLeavingFellBackToIsRecorded(TransportFileKind.DELTA)
    }

    /** [aCopyTheReceiveBeforeLeavingFellBackToIsRecorded] for a base, downloaded on its own. */
    @Test
    fun aCopyABaseDownloadBeforeLeavingFellBackToIsRecorded() = slowTest {
        aCopyTheReceiveBeforeLeavingFellBackToIsRecorded(TransportFileKind.BASE)
    }

    /**
     * On Google Drive, a's own generation g1 lists copies A and B of a delta when a, finding no pointer, receives from g1
     * before leaving it. Right after that listing A is deleted and the name hidden, so A's download fails while B is still
     * there by its id: the receive before leaving does not take the delta as gone, so the sync fails without leaving, and
     * the next one, with B visible, merges the delta and leaves — the delta is never recorded as seen unmerged.
     */
    @Test
    fun theReceiveBeforeLeavingDoesNotTakeAListedDuplicateAsGone() = slowTest {
        val drive = DriveEmulator()
        val a = driveDevice(drive, "a")
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val g1 = generationOf(drive)
        val late = drive.plantTwoCopies(g1, "fLate")
        drive.files.remove(checkNotNull(drive.fileNamed(pointerName)).id)
        drive.afterTheListingHide(late, remove = listOf("idcopy0001"), hideName = true, failLookups = { false })

        now += 60_000
        val result = a.repo.sync()
        assertIs<Result.Err>(result, "$result")
        assertIs<CloudStorageException>(result.exception)
        assertEquals(g1, a.state(SYNC_STATE_KS_GENERATION), "a has not left g1")
        assertNull(trailing(a)[g1], "${trailing(a)}")
        assertFalse(a.db.hasFeed("fLate"))

        drive.dropResponseOf = { false }
        drive.hideFromListings(late, 0)
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fLate"), "merged before leaving")
        assertNotEquals(g1, a.state(SYNC_STATE_KS_GENERATION), "a left g1")
    }

    /**
     * The review's interleaving: as [theReceiveBeforeLeavingDoesNotTakeAListedDuplicateAsGone], whose first attempt fails
     * while its listing shows copies A and B and its fallback by name finds nothing — so the copies are known from that
     * listing alone. The next attempt's listing shows only A, deleted right after it, while B is hidden from listings and
     * name lookups: B, recorded from the first attempt's listing before any download, is found by its id, so the delta is
     * not taken as gone, a does not leave g1 and nothing is recorded as seen. Once B is shown, it is merged and a leaves.
     */
    @Test
    fun aCopyAnEarlierAttemptBeforeLeavingListedIsAskedAfterByTheNextAttempt() = slowTest {
        val drive = DriveEmulator()
        val a = driveDevice(drive, "a")
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val g1 = generationOf(drive)
        val late = drive.plantTwoCopies(g1, "fLate")
        val bytes = checkNotNull(drive.files["idcopy0001"]).content
        drive.files.remove(checkNotNull(drive.fileNamed(pointerName)).id)
        drive.afterTheListingHide(late, remove = listOf("idcopy0001"), hideName = true, failLookups = { false })
        now += 60_000
        val first = a.repo.sync()
        assertIs<Result.Err>(first, "$first")
        assertIs<CloudStorageException>(first.exception)
        assertEquals(g1, a.state(SYNC_STATE_KS_GENERATION), "a has not left g1")
        assertEquals(setOf("idcopy0001:1", "idcopy0002:1"), departureCopiesOf(a, g1, late), "the listing's copies are recorded")

        // A is back in the listing, deleted right after it; B is hidden from listings and name lookups.
        drive.hideFromListings(late, 0)
        drive.files["idcopy0001"] = DriveEmulator.DriveFile("idcopy0001", late, 1, bytes)
        drive.hideIdFromListings("idcopy0002", 1_000)
        drive.afterTheListingHide(late, remove = listOf("idcopy0001"), hideName = false, failLookups = { false })
        now += 60_000
        val second = a.repo.sync()
        assertIs<Result.Err>(second, "not taken as gone while B, listed by the first attempt, is there: $second")
        assertIs<CloudStorageException>(second.exception)
        assertEquals(g1, a.state(SYNC_STATE_KS_GENERATION), "a has not left g1")
        assertNull(trailing(a)[g1], "${trailing(a)}")
        assertFalse(a.db.hasFeed("fLate"))

        drive.dropResponseOf = { false }
        drive.hideIdFromListings("idcopy0002", 0)
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fLate"), "merged before leaving")
        assertNotEquals(g1, a.state(SYNC_STATE_KS_GENERATION), "a left g1")
    }

    // ---- Google Drive: the copies a receive before leaving reached, kept across its attempts ----

    /** The revisions [d] records for [name] of [generation] as a copy a receive before leaving reached by name. */
    private fun departureCopiesOf(d: SyncDevice, generation: String, name: String): Set<String>? =
        TrailingReceiveRecord.decodeDepartureCopies(d.state(SYNC_STATE_KS_DEPARTURE_COPIES))
            ?.takeIf { it.generation == generation }?.copies?.get(name)

    /**
     * On Google Drive, a's own generation g1 holds copy A of a delta and no pointer, so a's next sync receives from g1
     * before leaving it. Right after that receive's listing names A, A is deleted and copy B of the same name created: the
     * download by A's id falls back by name to B, and B's contents fail ([failBContents]) — the sync then fails and a stays
     * in g1 (with [failBContents]). Returns a, g1, the delta's name, its contents, the pointer removed, and the copies
     * recorded for it while B's contents were first asked for — the state a process killed during that transfer would
     * leave.
     */
    private suspend fun TestScope.aReceiveBeforeLeavingWhoseFallbackReachedB(
        drive: DriveEmulator,
        failBContents: Boolean = true,
    ): ReceiveBeforeLeavingFellBack {
        val a = driveDevice(drive, "a")
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val g1 = generationOf(drive)
        val (lateName, bytes) = SyncFiles.transportFile(
            TransportMeta(g1, TransportFileKind.DELTA, "77777777-7777-4777-8777-777777777777", 1, now),
            feedRow("fLate"),
        )
        val late = lateName.fileName
        drive.files["idcopyA001"] = DriveEmulator.DriveFile("idcopyA001", late, 1, bytes)
        val pointer = checkNotNull(drive.files.remove(checkNotNull(drive.fileNamed(pointerName)).id))
        var listed = false
        drive.dropResponseOf = { request ->
            if (request.kind == DriveEmulator.Kind.LIST && request.name == null && !listed) {
                listed = true
                drive.files.remove("idcopyA001")
                drive.files["idcopyB002"] = DriveEmulator.DriveFile("idcopyB002", late, 1, bytes)
            }
            false
        }
        val setup = ReceiveBeforeLeavingFellBack(a, g1, late, bytes, pointer)
        drive.failMediaOf = { id ->
            if (id == "idcopyB002" && !setup.transferAsked) {
                setup.transferAsked = true
                setup.recordedAtTransfer = departureCopiesOf(a, g1, late)
            }
            failBContents && id == "idcopyB002"
        }
        now += 60_000
        return setup
    }

    /**
     * What [aReceiveBeforeLeavingWhoseFallbackReachedB] sets up, and — once B's contents were first asked for
     * ([transferAsked]) — the copies recorded for the delta then ([recordedAtTransfer]).
     */
    private class ReceiveBeforeLeavingFellBack(
        val a: SyncDevice,
        val g1: String,
        val late: String,
        val bytes: ByteArray,
        val pointer: DriveEmulator.DriveFile,
    ) {
        var transferAsked = false
        var recordedAtTransfer: Set<String>? = null
    }

    /**
     * The review's interleaving: a's receive before leaving its own g1 falls back by name from copy A to copy B, whose
     * contents fail, so the sync fails. B is recorded before its contents are asked for, so a process killed during the
     * transfer keeps it too. The next attempt's listing still shows A, deleted right after it, while listings and name
     * lookups miss B: A's download fails and its fallback finds nothing, but B — recorded by the earlier attempt — is
     * found by its id, so the delta is not taken as gone and a does not leave g1. Once B is shown, it is merged, a leaves
     * g1, and the join clears the record.
     */
    @Test
    fun aCopyAFailedReceiveBeforeLeavingReachedIsAskedAfterByTheNextAttempt() = slowTest {
        val drive = DriveEmulator()
        val setup = aReceiveBeforeLeavingWhoseFallbackReachedB(drive)
        val (a, g1, late) = Triple(setup.a, setup.g1, setup.late)
        val first = a.repo.sync()
        assertIs<Result.Err>(first, "$first")
        assertIs<CloudStorageException>(first.exception)
        assertEquals(setOf("idcopyA001:1", "idcopyB002:1"), setup.recordedAtTransfer, "the listed A, and B before its contents are asked for")
        assertEquals(g1, a.state(SYNC_STATE_KS_GENERATION), "a has not left g1")

        // A is back in the listing, deleted right after it; B is hidden from listings and name lookups.
        drive.failMediaOf = { false }
        drive.files["idcopyA001"] = DriveEmulator.DriveFile("idcopyA001", late, 1, setup.bytes)
        drive.afterTheListingHide(late, remove = listOf("idcopyA001"), hideName = false, failLookups = { false })
        drive.hideIdFromListings("idcopyB002", 1_000)
        now += 60_000
        val second = a.repo.sync()
        assertIs<Result.Err>(second, "not taken as gone while B, recorded before, is there: $second")
        assertIs<CloudStorageException>(second.exception)
        assertEquals(g1, a.state(SYNC_STATE_KS_GENERATION), "a has not left g1")
        assertNull(trailing(a)[g1], "${trailing(a)}")
        assertFalse(a.db.hasFeed("fLate"))
        assertEquals(setOf("idcopyA001:1", "idcopyB002:1"), departureCopiesOf(a, g1, late))

        drive.dropResponseOf = { false }
        drive.hideIdFromListings("idcopyB002", 0)
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fLate"), "merged before leaving")
        assertNotEquals(g1, a.state(SYNC_STATE_KS_GENERATION), "a left g1")
        assertNull(a.state(SYNC_STATE_KS_DEPARTURE_COPIES), "the join clears the record")
    }

    /**
     * As [aCopyAFailedReceiveBeforeLeavingReachedIsAskedAfterByTheNextAttempt], but the next attempt's listing omits every
     * copy of the delta, so its receive before leaving succeeds without it and a leaves g1: the join records B, which the
     * failed attempt reached, for the unseen delta. From then on g1's files may go by the server's clock: the record and
     * g1's files stay while B is found by its id, and once B is shown again it is merged.
     */
    @Test
    fun aCopyAFailedReceiveBeforeLeavingReachedIsRecordedWhenALaterListingOmitsTheFile() = slowTest {
        val drive = DriveEmulator()
        val setup = aReceiveBeforeLeavingWhoseFallbackReachedB(drive)
        val (a, g1, late) = Triple(setup.a, setup.g1, setup.late)
        val first = a.repo.sync()
        assertIs<Result.Err>(first, "$first")
        assertIs<CloudStorageException>(first.exception)
        assertEquals(g1, a.state(SYNC_STATE_KS_GENERATION))

        drive.dropResponseOf = { false }
        drive.failMediaOf = { false }
        drive.hideFromListings(late, 1_000)
        now += 60_000
        a.syncOk()
        assertNotEquals(g1, a.state(SYNC_STATE_KS_GENERATION), "a left g1")
        assertFalse(late in trailing(a).getValue(g1), "${trailingFull(a)}")
        // g1 awaits a's receipt, so the same sync already looks the unseen delta up: A, deleted, is found absent and
        // dropped, while B — which only the join can have recorded, since lookups by name miss it — is found.
        assertEquals(setOf("idcopyB002:1"), knownOf(a, g1, late), "B, which the failed attempt reached, recorded by the join: ${trailingFull(a)}")
        assertNull(a.state(SYNC_STATE_KS_DEPARTURE_COPIES), "the join clears the record")

        val g1Files = g1FilesOf(drive, g1)
        // Every file is long past its grace period by the server's clock.
        drive.listingDate = "Sat, 01 Jan 2028 00:00:00 GMT"
        now += 60_000
        a.syncOk()
        assertTrue(g1 in trailing(a), "the record stays while copy B is found: ${trailingFull(a)}")
        assertTrue(drive.files.keys.containsAll(g1Files), "nothing of g1 is deleted: ${drive.files.values.map { it.name }}")

        drive.hideFromListings(late, 0)
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fLate"), "copy B is merged once listed")
    }

    /**
     * Recording the copy a receive before leaving reached fails (a local DB failure; the listing's A, recorded before any
     * download, is written, and only a write holding B fails): the sync fails with that failure — not as a cloud storage
     * failure — even though B's download itself succeeds, and nothing is merged or recorded as seen.
     */
    @Test
    fun aFailureToRecordAReachedCopyIsALocalFailureNotACloudOne() = slowTest {
        val drive = DriveEmulator()
        val setup = aReceiveBeforeLeavingWhoseFallbackReachedB(drive, failBContents = false)
        val (a, g1) = setup.a to setup.g1
        for (event in listOf("INSERT", "UPDATE")) {
            a.driver.execute(
                null,
                "CREATE TRIGGER fail_departure_$event BEFORE $event ON sync_state WHEN NEW.key = '$SYNC_STATE_KS_DEPARTURE_COPIES' " +
                    "AND NEW.value LIKE '%idcopyB002%' " +
                    "BEGIN SELECT RAISE(ABORT, 'record failed'); END",
                0,
            )
        }
        val failure = assertFails { a.repo.sync() }
        assertFalse(failure is CloudStorageException, "$failure")
        assertTrue(failure.message.orEmpty().contains("record failed"), "$failure")
        assertEquals(g1, a.state(SYNC_STATE_KS_GENERATION), "a has not left g1")
        assertNull(trailing(a)[g1], "${trailing(a)}")
        assertFalse(a.db.hasFeed("fLate"))
    }

    /**
     * The review's interleaving: a's receive before leaving its own g1 falls back by name from copy A to copy B, whose
     * contents fail, so the sync fails with A and B recorded. The pointer naming g1 then comes back, and a delta written
     * under a's own device id above its last sequence number — another copy of a's database — makes a's next sync rejoin
     * g1 (that sync's listing omits the delta of A and B): a new device id in the same generation, which keeps the copies
     * recorded, since g1 is still the generation a leaves. Once the pointer is gone again, the next attempt's listing
     * shows only A, deleted right after it, while B is hidden from listings and name lookups: B, recorded before the
     * rejoin, is found by its id, so the delta is not taken as gone and a does not leave g1. Once B is shown, it is
     * merged and a leaves g1.
     */
    @Test
    fun aRejoinOfTheGenerationBeingLeftKeepsTheCopiesItsReceiveBeforeLeavingReached() = slowTest {
        val drive = DriveEmulator()
        val setup = aReceiveBeforeLeavingWhoseFallbackReachedB(drive)
        val (a, g1, late) = Triple(setup.a, setup.g1, setup.late)
        val first = a.repo.sync()
        assertIs<Result.Err>(first, "$first")
        assertIs<CloudStorageException>(first.exception)
        assertEquals(g1, a.state(SYNC_STATE_KS_GENERATION))
        assertEquals(setOf("idcopyA001:1", "idcopyB002:1"), departureCopiesOf(a, g1, late))

        // The pointer is back, and another copy of a's database has sent a delta as a: a's next sync rejoins g1.
        drive.failMediaOf = { false }
        drive.files[setup.pointer.id] = setup.pointer
        val device = checkNotNull(a.state(SYNC_STATE_KS_DEVICE_ID))
        val lastSeq = checkNotNull(a.state(SYNC_STATE_KS_LAST_SEQ)).toLong()
        val (cloneName, cloneBytes) = SyncFiles.transportFile(
            TransportMeta(g1, TransportFileKind.DELTA, device, lastSeq + 1, now),
            feedRow("fClone"),
        )
        drive.files["idclone001"] = DriveEmulator.DriveFile("idclone001", cloneName.fileName, 1, cloneBytes)
        drive.hideFromListings(late, 1_000)
        now += 60_000
        a.syncOk()
        assertEquals(g1, a.state(SYNC_STATE_KS_GENERATION), "a rejoined g1")
        assertNotEquals(device, a.state(SYNC_STATE_KS_DEVICE_ID), "as a new device")
        assertTrue(a.db.hasFeed("fClone"))
        assertFalse(a.db.hasFeed("fLate"))
        assertEquals(setOf("idcopyA001:1", "idcopyB002:1"), departureCopiesOf(a, g1, late), "kept across the rejoin")

        // No pointer again: A is back in the listing, deleted right after it; B is hidden from listings and name lookups.
        drive.files.remove(setup.pointer.id)
        drive.hideFromListings(late, 0)
        drive.files["idcopyA001"] = DriveEmulator.DriveFile("idcopyA001", late, 1, setup.bytes)
        drive.hideIdFromListings("idcopyB002", 1_000)
        drive.afterTheListingHide(late, remove = listOf("idcopyA001"), hideName = false, failLookups = { false })
        now += 60_000
        val leaving = a.repo.sync()
        assertIs<Result.Err>(leaving, "not taken as gone while B, recorded before the rejoin, is there: $leaving")
        assertIs<CloudStorageException>(leaving.exception)
        assertEquals(g1, a.state(SYNC_STATE_KS_GENERATION), "a has not left g1")
        assertNull(trailing(a)[g1], "${trailing(a)}")
        assertFalse(a.db.hasFeed("fLate"))

        drive.dropResponseOf = { false }
        drive.hideIdFromListings("idcopyB002", 0)
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fLate"), "merged before leaving")
        assertNotEquals(g1, a.state(SYNC_STATE_KS_GENERATION), "a left g1")
        assertNull(a.state(SYNC_STATE_KS_DEPARTURE_COPIES), "the join of a new generation clears the record")
    }

    /**
     * The review's interleaving: on Google Drive, a left g1, and a delta of g1 (copies A and B) stays unseen with both
     * copies recorded for it. The pointer then names g1 again, as an earlier build re-creating a removed pointer would:
     * a's next sync joins g1, finds it retired (a recorded it lost and marked it) and replaces it after receiving from it
     * before leaving. Every listing of that sync shows A alone (B hidden from listings), and right after the receive
     * before leaving's listing A is deleted and the name hidden from name lookups: A's download fails and its fallback
     * finds nothing, but B — moved by the join from the record of g1 to the departure copies — is found by its id, so
     * the delta is not taken as gone and the sync fails, a staying in g1. The next sync, whose listing shows neither copy, completes the repair, a records B again for the unseen delta, and once B is shown
     * the trailing receive merges it.
     */
    @Test
    fun aRejoinOfALeftGenerationKeepsTheCopiesRecordedForItsUnseenFiles() = slowTest {
        val drive = DriveEmulator()
        val (a, g1) = driveDeviceThatLeft(drive)
        val g2 = checkNotNull(a.state(SYNC_STATE_KS_GENERATION))
        val late = drive.plantTwoCopies(g1, "fLate")
        drive.failEveryRequestFor(late)
        now += 60_000
        a.syncOk()
        assertEquals(setOf("idcopy0001:1", "idcopy0002:1"), knownOf(a, g1, late), "${trailingFull(a)}")

        // The pointer names g1 again; B is hidden from listings, and A goes right after the receive before leaving g1
        // lists it — the second full listing made while a is in g1 (the first is the sync's own, which finds g1 retired).
        drive.files.remove(checkNotNull(drive.fileNamed(pointerName)).id)
        drive.files["idpointer9"] = DriveEmulator.DriveFile("idpointer9", pointerName, 1, SyncPointer.encode(g1).encodeToByteArray())
        drive.hideIdFromListings("idcopy0002", 1_000)
        var listingsInG1 = 0
        drive.dropResponseOf = { request ->
            if (request.kind == DriveEmulator.Kind.LIST && request.name == null && a.state(SYNC_STATE_KS_GENERATION) == g1) {
                listingsInG1++
                if (listingsInG1 == 2) {
                    drive.files.remove("idcopy0001")
                    drive.hideFromListings(late, 1_000)
                }
            }
            false
        }
        now += 60_000
        assertIs<Result.Err>(a.repo.sync(), "a listed file that could not be downloaded keeps a in g1 for now")
        assertEquals(2, listingsInG1, "the sync's listing and its receive before leaving's")
        assertEquals(g1, a.state(SYNC_STATE_KS_GENERATION))
        assertFalse(late in trailing(a)[g1].orEmpty(), "not taken as gone: ${trailingFull(a)}")
        // No listing shows the file any more.
        now += 60_000
        a.syncOk()
        val fresh = checkNotNull(a.state(SYNC_STATE_KS_GENERATION))
        assertTrue(fresh != g1 && fresh != g2, "a replaced g1: $fresh")
        assertFalse(a.db.hasFeed("fLate"))
        assertFalse(late in trailing(a).getValue(g1), "not gone while B, recorded before the rejoin, is found by its id: ${trailingFull(a)}")
        assertTrue("idcopy0002:1" in knownOf(a, g1, late).orEmpty(), "B is recorded again: ${trailingFull(a)}")

        drive.dropResponseOf = { false }
        drive.hideFromListings(late, 0)
        drive.hideIdFromListings("idcopy0002", 0)
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fLate"), "copy B is merged")
        assertTrue(late in trailing(a).getValue(g1))
    }

    /**
     * A device joining a generation its record names moves the copies recorded for that generation's unseen files — the
     * known ones, and the revisions of those awaiting an update — to the departure copies of that generation, so a later
     * receive before leaving it asks after them, and with them the version of every file awaiting an update, one
     * recorded without a revision included, so the join that leaves it again records them as awaiting an update. The
     * revisionless one is never taken as gone, so the sync in the rejoined generation asks for the update.
     */
    @Test
    fun joiningARecordedGenerationMovesItsRecordedCopiesToTheDepartureCopies() = runTest {
        val cloud = FakeCloudStorage()
        val (_, _, g1) = twoDevicesInOneGeneration(cloud)
        fun nameOf(seq: Long) =
            TransportFileName(g1, TransportFileKind.DELTA, "66666666-6666-4666-8666-666666666666", seq, now, "0123456789ab").fileName
        val (known, pending, pendingWithoutRev) = Triple(nameOf(1), nameOf(2), nameOf(3))
        val record = TrailingReceiveRecord.Record(
            seen = mapOf(g1 to emptySet()),
            pending = mapOf(
                g1 to mapOf(
                    pending to TrailingReceiveRecord.PendingFile(TransportSchema.VERSION + 1, setOf("revP1", "revP2")),
                    pendingWithoutRev to TrailingReceiveRecord.PendingFile(TransportSchema.VERSION + 1, emptySet()),
                ),
            ),
            known = mapOf(g1 to mapOf(known to setOf("revK1", "revK2"))),
        )
        val c = device("c", cloud)
        c.db.sync_stateQueries.upsert(SYNC_STATE_KS_TRAILING_RECEIVE, checkNotNull(TrailingReceiveRecord.encode(record)))
        c.syncAsksForUpdate("the revisionless file awaiting an update in the rejoined g1")
        assertEquals(g1, c.generation())
        assertNull(c.state(SYNC_STATE_KS_TRAILING_RECEIVE))
        assertEquals(
            TrailingReceiveRecord.DepartureCopies(
                g1,
                copies = mapOf(known to setOf("revK1", "revK2"), pending to setOf("revP1", "revP2")),
                pending = mapOf(pending to TransportSchema.VERSION + 1, pendingWithoutRev to TransportSchema.VERSION + 1),
            ),
            TrailingReceiveRecord.decodeDepartureCopies(c.state(SYNC_STATE_KS_DEPARTURE_COPIES)),
        )
    }

    /**
     * A delta (or, with [kind], a base) of [generation] by [device], of a newer transport schema, stored and kept out of
     * every listing.
     */
    private fun FakeCloudStorage.plantOmittedNewerDelta(
        generation: String,
        device: String,
        kind: TransportFileKind = TransportFileKind.DELTA,
    ): String {
        val (name, bytes) = SyncFiles.transportFile(
            TransportMeta(generation, kind, device, 1, now),
            "PRAGMA user_version = ${TransportSchema.VERSION + 1}",
        )
        put(name.fileName, bytes)
        omitFromListings(name.fileName)
        return name.fileName
    }

    /**
     * The review's setup: a and b share g1, and a resets the cloud data to g2, so g1's marker is listed; c joins g2. Two
     * deltas of g1 of a newer transport schema are in the cloud and kept out of every listing: [withRev], and — unless
     * [withRevisionless] is false — [revisionless]. c's trailing record holds g1 with both awaiting an update: [withRev]
     * with the revision of its copy, [revisionless] recorded without one (by a build before revisions were recorded) —
     * or, with [asKnown], [withRev] alone as a known copy (a file the trailing receive never met as newer). With
     * [withRevAsBase], [withRev] is a base rather than a delta. Then the pointer is re-created naming g1, as an earlier
     * build re-creating a removed pointer would.
     */
    private suspend fun TestScope.aRecordedRetiredGenerationPointedAtAgain(
        cloud: FakeCloudStorage,
        withRevisionless: Boolean = true,
        asKnown: Boolean = false,
        withRevAsBase: Boolean = false,
        automaticSyncScopeFlow: () -> Flow<AutoSyncScope> = { flowOf(AutoSyncScope.FULL) },
    ): RetiredGenerationWithPendingFiles {
        val (a, _, g1) = twoDevicesInOneGeneration(cloud)
        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g2 = generationOf(cloud)
        val c = device("c", cloud, automaticSyncScopeFlow = automaticSyncScopeFlow)
        c.syncOk()
        assertEquals(g2, c.generation())
        val withRev = cloud.plantOmittedNewerDelta(
            g1,
            "55555555-5555-4555-8555-555555555555",
            if (withRevAsBase) TransportFileKind.BASE else TransportFileKind.DELTA,
        )
        val revisionless = if (withRevisionless && !asKnown) cloud.plantOmittedNewerDelta(g1, "66666666-6666-4666-8666-666666666666") else null
        val newer = TransportSchema.VERSION + 1
        val rev = cloud.files.getValue(withRev).rev
        val pending = if (asKnown) {
            emptyMap()
        } else {
            buildMap {
                put(withRev, TrailingReceiveRecord.PendingFile(newer, setOf(rev)))
                if (revisionless != null) put(revisionless, TrailingReceiveRecord.PendingFile(newer, emptySet()))
            }
        }
        val record = TrailingReceiveRecord.Record(
            seen = mapOf(g1 to emptySet()),
            pending = if (pending.isEmpty()) emptyMap() else mapOf(g1 to pending),
            known = if (asKnown) mapOf(g1 to mapOf(withRev to setOf(rev))) else emptyMap(),
        )
        c.db.sync_stateQueries.upsert(SYNC_STATE_KS_TRAILING_RECEIVE, checkNotNull(TrailingReceiveRecord.encode(record)))
        cloud.files.remove(pointerName)
        cloud.put(SYNC_POINTER_PATH, SyncPointer.encode(g1).encodeToByteArray())
        now += 60_000
        return RetiredGenerationWithPendingFiles(c, g1, g2, withRev, revisionless, pending)
    }

    /** What [aRecordedRetiredGenerationPointedAtAgain] sets up; [pending] is c's record of g1's files awaiting an update. */
    private class RetiredGenerationWithPendingFiles(
        val c: SyncDevice,
        val g1: String,
        val g2: String,
        val withRev: String,
        val revisionless: String?,
        val pending: Map<String, TrailingReceiveRecord.PendingFile>,
    )

    /**
     * The review's interleaving: c's record holds g1 with two files awaiting an update — one with a revision, one
     * recorded without — that every listing omits. The pointer names g1 again: c joins g1 (moving both to the departure
     * copies with their versions), finds it retired and replaces it after receiving from it. The join that leaves g1
     * records both as awaiting an update again, with their versions and revisions — the revisionless one included, and
     * neither as a known copy.
     */
    @Test
    fun aRejoinedGenerationsFilesAwaitingAnUpdateAreAwaitingAnUpdateAgainOnceItIsLeft() = runTest {
        val cloud = FakeCloudStorage()
        val setup = aRecordedRetiredGenerationPointedAtAgain(cloud)
        val c = setup.c
        c.repo.sync()
        val fresh = generationOf(cloud)
        assertTrue(fresh != setup.g1 && fresh != setup.g2, "c replaced g1: $fresh")
        assertEquals(fresh, c.generation())
        val record = trailingFull(c)
        assertEquals(setup.pending, record.pending[setup.g1], "$record")
        assertTrue(record.known[setup.g1].orEmpty().keys.none { it in setup.pending }, "$record")
        assertNull(c.state(SYNC_STATE_KS_DEPARTURE_COPIES))
    }

    /**
     * A sync for all texts repairs the rejoined g1 and syncs again in the new generation, where the pointer cannot be
     * checked: a failure that tells only to try again must not hide the update the repair asked for, while one the user
     * has something else to do about is told. Either way the sync has failed: an automatic one waiting for the network goes on
     * waiting, to do then what this one could not.
     */
    @Test
    fun aSyncForAllTextsStillAsksForTheUpdateItsRepairFoundWhenItsSecondPartFails() = runTest {
        val retryOnly = listOf(
            CloudStorageException("HTTP 503"),
            CloudDownloadNotSavedException("No space left on device"),
            CloudDownloadTooLargeException("too large"),
        )
        val withNextStep = listOf(CloudAuthException("HTTP 401"), CloudStorageFullException("full"))
        for (failure in retryOnly + withNextStep) {
            val cloud = FakeCloudStorage()
            val network = MutableStateFlow(AutoSyncScope.FULL)
            val setup = aRecordedRetiredGenerationPointedAtAgain(cloud, withRevisionless = false, automaticSyncScopeFlow = { network })
            network.value = AutoSyncScope.NONE
            assertIs<Result.Ok<Unit>>(setup.c.repo.sync(SyncTrigger.AUTOMATIC))
            assertTrue(setup.c.repo.syncDeferredForNetwork.value)
            val lastSynced = checkNotNull(setup.c.repo.lastSyncedAt())
            var failed = 0
            cloud.metadataHook = { name ->
                if (name == SYNC_POINTER_PATH && generationOf(cloud) !in setOf(setup.g1, setup.g2)) {
                    failed++
                    cloud.queueMetadata(Result.Err(failure))
                }
            }
            val result = setup.c.repo.syncForAllTexts()
            assertEquals(1, failed, "the second part failed: $failure")
            assertIs<Result.Err>(result, "$result")
            assertEquals(if (failure in withNextStep) failure::class else SchemaVersionException::class, result.exception::class)
            assertTrue(setup.c.repo.syncDeferredForNetwork.value, "still waiting: $failure")
            assertEquals(lastSynced, setup.c.repo.lastSyncedAt(), "not told as completed: $failure")

            cloud.metadataHook = null
            setup.c.repo.syncForAllTexts()
            assertEquals(now, setup.c.repo.lastSyncedAt())
        }
    }

    /**
     * A sync for all texts repairs g1, whose listing omits a delta of b but shows a later one, and syncs again in the new
     * generation, where nothing tells of the delta: the sync as a whole has still missed it, so it must not count as a
     * completed receive, after which a cleanup may judge articles.
     */
    @Test
    fun aSyncForAllTextsWhoseRepairMissedADeltaIsNoCompletedReceive() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        val device = checkNotNull(b.state(SYNC_STATE_KS_DEVICE_ID))
        val seq = checkNotNull(b.state(SYNC_STATE_KS_LAST_SEQ)).toLong()
        val omitted = cloud.plantDelta(g1, device, seq + 1, feedRow("fbOmitted")).fileName
        cloud.files[omitted] = cloud.files.getValue(omitted).run { FakeCloudStorage.StoredFile(bytes, rev, Long.MAX_VALUE, modifiedAt, id) }
        cloud.plantDelta(g1, device, seq + 2, feedRow("fbLater"))
        cloud.plantMarker(g1)
        now += 60_000
        val receives = a.repo.completedReceives.value.count
        assertIs<Result.Ok<Unit>>(a.repo.syncForAllTexts())
        assertTrue(generationOf(cloud) != g1, "replaced")
        assertTrue(a.db.hasFeed("fbLater"))
        assertFalse(a.db.hasFeed("fbOmitted"))
        assertEquals(receives, a.repo.completedReceives.value.count)
    }

    /**
     * A sync for all texts repairs g1 and misses nothing, but while it syncs again another device's later delta shows in the
     * new generation before an earlier one: the sync has not received everything, and the repair must not have told so
     * already, since that cannot be taken back. The sync that gets the missing delta counts.
     */
    @Test
    fun aSyncForAllTextsWhoseSecondPartMissesADeltaIsNoCompletedReceive() = runTest {
        val cloud = FakeCloudStorage()
        val (a, _, g1) = twoDevicesInOneGeneration(cloud)
        cloud.plantMarker(g1)
        now += 60_000
        val receives = a.repo.completedReceives.value.count
        val newDevice = "ffffffff-ffff-4fff-bfff-ffffffffffff"
        var omitted: String? = null
        cloud.metadataHook = { name ->
            val generation = generationOf(cloud)
            if (name == SYNC_POINTER_PATH && generation != g1 && omitted == null) {
                assertEquals(receives, a.repo.completedReceives.value.count, "not before the second part is done")
                val file = cloud.plantDelta(generation, newDevice, 1, feedRow("fnOmitted")).fileName
                cloud.files[file] = cloud.files.getValue(file).run { FakeCloudStorage.StoredFile(bytes, rev, Long.MAX_VALUE, modifiedAt, id) }
                cloud.plantDelta(generation, newDevice, 2, feedRow("fnLater"))
                omitted = file
            }
        }
        assertIs<Result.Ok<Unit>>(a.repo.syncForAllTexts())
        val file = checkNotNull(omitted) { "the second part ran" }
        assertTrue(a.db.hasFeed("fnLater"))
        assertFalse(a.db.hasFeed("fnOmitted"))
        assertEquals(receives, a.repo.completedReceives.value.count)

        cloud.files[file] = cloud.files.getValue(file).run { FakeCloudStorage.StoredFile(bytes, rev, 0, modifiedAt, id) }
        assertIs<Result.Ok<Unit>>(a.repo.sync())
        assertTrue(a.db.hasFeed("fnOmitted"))
        assertEquals(receives + 1, a.repo.completedReceives.value.count)
    }

    /** With nothing missed in either part, the two are one completed receive. */
    @Test
    fun aSyncForAllTextsThatRepairsIsOneCompletedReceive() = runTest {
        val cloud = FakeCloudStorage()
        val (a, _, g1) = twoDevicesInOneGeneration(cloud)
        cloud.plantMarker(g1)
        now += 60_000
        val receives = a.repo.completedReceives.value.count
        assertIs<Result.Ok<Unit>>(a.repo.syncForAllTexts())
        assertTrue(generationOf(cloud) != g1, "replaced")
        assertEquals(receives + 1, a.repo.completedReceives.value.count)
    }

    /**
     * The review's case: the self-repair of the rejoined g1 does not meet its file awaiting an update — one recorded with
     * a revision, the only one, which every listing omits — yet its own completed sync asks for the update — returned
     * through [SyncRepository.sync] as the sync failing with it — rather than clearing the request, and points at a new
     * generation. The next sync, the listing still omitting the file, asks again.
     */
    @Test
    fun theSelfRepairOfARejoinedGenerationAsksForAnUpdateForItsFilesAwaitingOne() = runTest {
        val cloud = FakeCloudStorage()
        val setup = aRecordedRetiredGenerationPointedAtAgain(cloud, withRevisionless = false)
        val c = setup.c
        val receives = c.repo.completedReceives.value.count
        c.syncAsksForUpdate("the repair's sync")
        assertEquals(receives, c.repo.completedReceives.value.count, "a file awaiting an update is not received")
        assertEquals(ErrorKind.SCHEMA_VERSION, c.repo.lastSyncError.value)
        assertFalse(offeredAReset(c))
        val fresh = generationOf(cloud)
        assertTrue(fresh != setup.g1 && fresh != setup.g2, "c replaced g1: $fresh")
        assertEquals(fresh, c.generation())

        now += 60_000
        c.syncAsksForUpdate("the next sync")
        assertEquals(ErrorKind.SCHEMA_VERSION, c.repo.lastSyncError.value)
    }

    /**
     * As [theSelfRepairOfARejoinedGenerationAsksForAnUpdateForItsFilesAwaitingOne], but the file recorded with a revision is
     * gone before the repair, leaving the one recorded without a revision, which is never taken as gone: the repair's sync
     * and the next one ask for the update all the same.
     */
    @Test
    fun theSelfRepairOfARejoinedGenerationAsksForAnUpdateForItsRevisionlessFileAwaitingOne() = runTest {
        val cloud = FakeCloudStorage()
        val setup = aRecordedRetiredGenerationPointedAtAgain(cloud)
        val c = setup.c
        cloud.files.remove(setup.withRev)
        c.syncAsksForUpdate("the repair's sync")
        assertEquals(ErrorKind.SCHEMA_VERSION, c.repo.lastSyncError.value)
        assertFalse(offeredAReset(c))
        val fresh = generationOf(cloud)
        assertTrue(fresh != setup.g1 && fresh != setup.g2, "c replaced g1: $fresh")
        assertEquals(fresh, c.generation())

        now += 60_000
        c.syncAsksForUpdate("the next sync")
        assertEquals(ErrorKind.SCHEMA_VERSION, c.repo.lastSyncError.value)
    }

    /**
     * c, in g2, still receives from the retired g1, and its record holds a file of g1 that no listing shows. Once every
     * copy of it is gone there is nothing left to receive, though g1's files may not go for weeks.
     */
    @Test
    fun aKnownFileOfALeftGenerationHoldsBackTheReceiveOnlyWhileItIsThere() = runTest {
        val cloud = FakeCloudStorage()
        val setup = aRecordedRetiredGenerationPointedAtAgain(cloud, asKnown = true)
        val c = setup.c
        cloud.put(SYNC_POINTER_PATH, SyncPointer.encode(setup.g2).encodeToByteArray())
        val receives = c.repo.completedReceives.value.count
        c.syncOk()
        assertEquals(setup.g2, c.generation())
        assertEquals(receives, c.repo.completedReceives.value.count, "the file is still there")

        cloud.files.remove(setup.withRev)
        now += 60_000
        c.syncOk()
        assertTrue(setup.g1 in trailing(c), "g1's files may not go yet")
        assertEquals(receives + 1, c.repo.completedReceives.value.count)
    }

    /** A self-repair does not receive from the generations left earlier, so the next sync tells whether anything is missed. */
    @Test
    fun aSelfRepairDoesNotCountWhileAGenerationLeftEarlierIsNotLookedAt() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()
        val g2 = generationOf(cloud)
        cloud.plantNextDeltaOf(b, g1, feedRow("fbLate"))
        cloud.put(StaleCloudFiles.markerName(g2), "{}".encodeToByteArray())
        val receives = a.repo.completedReceives.value.count
        now += 60_000
        a.syncOk()
        assertNotEquals(g2, generationOf(cloud), "a repaired g2")
        assertFalse(a.db.hasFeed("fbLate"))
        assertEquals(receives, a.repo.completedReceives.value.count)

        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fbLate"))
        assertEquals(receives + 1, a.repo.completedReceives.value.count)
    }

    /**
     * A file of the rejoined g1 the record held as a known copy — never met as a newer transport schema — comes back as a
     * known copy, and the self-repair's sync completes without asking for an update.
     */
    @Test
    fun theSelfRepairOfARejoinedGenerationWithOnlyAKnownCopyCompletes() = runTest {
        val cloud = FakeCloudStorage()
        val setup = aRecordedRetiredGenerationPointedAtAgain(cloud, asKnown = true)
        val c = setup.c
        val result = c.repo.sync()
        assertIs<Result.Ok<Unit>>(result, "$result")
        assertNull(c.repo.lastSyncError.value)
        val fresh = generationOf(cloud)
        assertTrue(fresh != setup.g1 && fresh != setup.g2, "c replaced g1: $fresh")
        val record = trailingFull(c)
        assertEquals(setOf(cloud.files.getValue(setup.withRev).rev), record.known[setup.g1]?.get(setup.withRev), "$record")
        assertNull(record.pending[setup.g1], "$record")
    }

    /**
     * g1's marker is not listed yet either, so c rejoins g1 and syncs there as usual: g1 is current again and its file
     * awaiting an update, which every listing omits, sits in the departure copies — the sync still asks for the update.
     * Once the file is gone (its recorded revision absent and its name finding nothing), the next sync completes without
     * asking.
     */
    @Test
    fun aRejoinedGenerationThatIsCurrentAgainAsksForAnUpdateWhileItsFileAwaitingOneIsThere() = runTest {
        val cloud = FakeCloudStorage()
        val setup = aRecordedRetiredGenerationPointedAtAgain(cloud, withRevisionless = false)
        val c = setup.c
        cloud.omitFromListings(StaleCloudFiles.markerName(setup.g1, setup.g2))
        c.syncAsksForUpdate("the sync in the rejoined g1")
        assertEquals(setup.g1, c.generation(), "c is back in g1")
        assertEquals(setup.g1, generationOf(cloud), "no repair: the marker is not listed")
        assertEquals(ErrorKind.SCHEMA_VERSION, c.repo.lastSyncError.value)

        cloud.files.remove(setup.withRev)
        now += 60_000
        val result = c.repo.sync()
        assertIs<Result.Ok<Unit>>(result, "the file is gone: $result")
        assertNull(c.repo.lastSyncError.value)
        assertEquals(setup.g1, c.generation())
    }

    /**
     * c rejoins g1 (its marker not listed yet) and g1's base of a newer transport schema, awaiting an update, sits in the
     * departure copies with the revision of its copy A. Copy A is then deleted and copy B of the same name is listed. The
     * next sync received recently, so its ordinary receive does not fetch B — an unknown base, with no gap to fill — and
     * neither does compaction (no download of the base at all), while every lookup by revision finds nothing (B's included,
     * should it have been recorded) and the name lookup lags. Only the listing shows the file, so it alone accounts for the
     * sync still asking for the update.
     */
    @Test
    fun aRejoinedGenerationsListedBaseAwaitingAnUpdateKeepsTheRequestWhenItsRecordedCopyIsGone() = runTest {
        val cloud = FakeCloudStorage()
        val setup = aRecordedRetiredGenerationPointedAtAgain(cloud, withRevisionless = false, withRevAsBase = true)
        val c = setup.c
        cloud.omitFromListings(StaleCloudFiles.markerName(setup.g1, setup.g2))
        c.syncAsksForUpdate("the sync in the rejoined g1")
        assertEquals(setup.g1, c.generation(), "c is back in g1")

        val bytes = cloud.files.getValue(setup.withRev).bytes
        cloud.files.remove(setup.withRev)
        cloud.put(setup.withRev, bytes)
        cloud.metadataListedHook = { entry -> if (entry.name == setup.withRev) cloud.queueMetadataListed(Result.Ok(null)) }
        cloud.nameLookupLags(setup.withRev)
        var downloads = 0
        cloud.downloadHook = { name -> if (name == setup.withRev) downloads++ }
        now += 60_000
        c.syncAsksForUpdate("the base is listed")
        cloud.downloadHook = null
        cloud.metadataListedHook = null
        assertEquals(0, downloads, "neither the ordinary receive nor compaction fetched the base")
        assertEquals(ErrorKind.SCHEMA_VERSION, c.repo.lastSyncError.value)
        assertEquals(setup.g1, c.generation())
    }

    /**
     * c rejoins g1 (its marker not listed yet), whose delta of a newer transport schema awaits an update with the revision
     * of its copy A in the departure copies. Copy A is deleted and copy B of the same name is listed: the sync's ordinary
     * receive meets B and asks for the update, and B's revision is recorded in the departure copies too. The next sync's
     * listing and name lookup both miss B and the lookup through A's revision finds nothing (as Google Drive's lookup by
     * id answers for a deleted copy), yet the lookup through B's revision finds it, so that sync asks for the update too.
     */
    @Test
    fun aRejoinedGenerationsOrdinaryReceiveRecordsTheCopiesOfItsFilesAwaitingAnUpdate() = runTest {
        val cloud = FakeCloudStorage()
        val setup = aRecordedRetiredGenerationPointedAtAgain(cloud, withRevisionless = false)
        val c = setup.c
        cloud.omitFromListings(StaleCloudFiles.markerName(setup.g1, setup.g2))
        val revA = cloud.files.getValue(setup.withRev).rev
        val bytes = cloud.files.getValue(setup.withRev).bytes
        cloud.files.remove(setup.withRev)
        cloud.put(setup.withRev, bytes)
        val revB = cloud.files.getValue(setup.withRev).rev
        c.syncAsksForUpdate("the ordinary receive meets B")
        assertEquals(setup.g1, c.generation(), "c is back in g1")
        assertEquals(setOf(revA, revB), departureCopiesOf(c, setup.g1, setup.withRev))

        cloud.omitFromListings(setup.withRev)
        cloud.nameLookupLags(setup.withRev)
        cloud.answerOnlyTheCurrentCopy(setup.withRev)
        now += 60_000
        c.syncAsksForUpdate("B is found through its recorded revision")
        assertEquals(ErrorKind.SCHEMA_VERSION, c.repo.lastSyncError.value)
        assertEquals(setup.g1, c.generation())
    }

    /**
     * c rejoins g1 (its marker not listed yet), whose delta of a newer transport schema awaits an update with the revision
     * of its copy A in the departure copies; A has been replaced by copy B, which the listing shows. While the ordinary
     * receive downloads B, B is replaced by copy C and the download fails: the lookup through B's revision finds nothing
     * (as Google Drive's lookup by id answers for a deleted copy) and the lookup by name finds C, which is recorded in the
     * departure copies although the sync fails. The next sync's listing and name lookup both miss C, yet the lookup
     * through C's revision finds it, so that sync asks for the update.
     */
    @Test
    fun aRejoinedGenerationsOrdinaryReceiveRecordsACopyAFailedDownloadsLookupFound() = runTest {
        val cloud = FakeCloudStorage()
        val setup = aRecordedRetiredGenerationPointedAtAgain(cloud, withRevisionless = false)
        val c = setup.c
        cloud.omitFromListings(StaleCloudFiles.markerName(setup.g1, setup.g2))
        val bytes = cloud.files.getValue(setup.withRev).bytes
        cloud.files.remove(setup.withRev)
        cloud.put(setup.withRev, bytes)
        cloud.answerOnlyTheCurrentCopy(setup.withRev)
        var replaced = false
        cloud.downloadHook = { name ->
            if (name == setup.withRev && !replaced) {
                replaced = true
                cloud.files.remove(setup.withRev)
                cloud.put(setup.withRev, bytes)
                cloud.omitFromListings(setup.withRev)
                cloud.queueDownload(Result.Err(CloudStorageException("HTTP 500: forced")))
            }
        }
        val first = c.repo.sync()
        assertIs<Result.Err>(first, "$first")
        assertIs<CloudStorageException>(first.exception)
        assertTrue(replaced)
        assertEquals(setup.g1, c.generation(), "c is back in g1")
        val revC = cloud.files.getValue(setup.withRev).rev
        assertTrue(revC in departureCopiesOf(c, setup.g1, setup.withRev).orEmpty(), "C is recorded: ${c.state(SYNC_STATE_KS_DEPARTURE_COPIES)}")

        cloud.downloadHook = null
        cloud.nameLookupLags(setup.withRev)
        now += 60_000
        c.syncAsksForUpdate("C is found through its recorded revision")
        assertEquals(ErrorKind.SCHEMA_VERSION, c.repo.lastSyncError.value)
        assertEquals(setup.g1, c.generation())
    }

    /**
     * The review's interleaving, on Google Drive: a and b share g1, a resets the cloud data to g2 and c joins g2. A delta X
     * of g1, of the current transport schema and kept out of every listing, is in c's trailing record as a known copy A
     * (never met as newer). The pointer then names g1 again and g1's marker is not listed yet, so c rejoins g1 — the join
     * moving A to the departure copies as a known copy — and syncs there as usual. By then A has been replaced by copy B,
     * which the listing shows and whose contents fail, so that sync fails with X unmerged: B is recorded in the departure
     * copies all the same, as a known copy, never as awaiting an update. Once g1's marker is listed, the next sync finds
     * g1 retired and leaves it again after receiving from it: that receive's listing shows A again (B hidden from
     * listings), and right after it A is deleted and X's name hidden from name lookups, so A's download fails and its
     * fallback finds nothing — but B, recorded by the ordinary receive in the rejoined g1, is found by its id, so X is not
     * taken as gone: the sync fails, c staying in g1. The next one, whose listing no longer shows X, leaves g1, its join
     * recording B for the unseen X, and once B is shown the trailing receive merges it.
     */
    @Test
    fun aRejoinedGenerationsOrdinaryReceiveRecordsTheCopiesOfItsKnownFilesForTheSelfRepair() = slowTest {
        val drive = DriveEmulator()
        val a = driveDevice(drive, "a")
        val b = driveDevice(drive, "b")
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        val g1 = generationOf(drive)
        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g2 = generationOf(drive)
        assertNotEquals(g1, g2)
        val c = driveDevice(drive, "c")
        c.syncOk()
        assertEquals(g2, c.generation())

        // X of g1, of the current schema, held by c's record as the known copy A, which every listing omits.
        val (xName, bytes) = SyncFiles.transportFile(
            TransportMeta(g1, TransportFileKind.DELTA, "55555555-5555-4555-8555-555555555555", 1, now),
            feedRow("fX"),
        )
        val x = xName.fileName
        drive.files["idcopyA001"] = DriveEmulator.DriveFile("idcopyA001", x, 1, bytes)
        drive.hideFromListings(x, 1_000)
        val record = TrailingReceiveRecord.Record(
            seen = mapOf(g1 to emptySet()),
            pending = emptyMap(),
            known = mapOf(g1 to mapOf(x to setOf("idcopyA001:1"))),
        )
        c.db.sync_stateQueries.upsert(SYNC_STATE_KS_TRAILING_RECEIVE, checkNotNull(TrailingReceiveRecord.encode(record)))
        // The pointer names g1 again, and g1's marker is not listed yet.
        drive.files.remove(checkNotNull(drive.fileNamed(pointerName)).id)
        drive.files["idpointer9"] = DriveEmulator.DriveFile("idpointer9", pointerName, 1, SyncPointer.encode(g1).encodeToByteArray())
        val marker = StaleCloudFiles.markerName(g1, g2)
        assertTrue(drive.fileNamed(marker) != null, "the reset marked g1: ${drive.files.values.map { it.name }}")
        drive.hideFromListings(marker, 1_000)

        // A is replaced by copy B, listed, whose contents fail.
        drive.files.remove("idcopyA001")
        drive.files["idcopyB002"] = DriveEmulator.DriveFile("idcopyB002", x, 1, bytes)
        drive.hideFromListings(x, 0)
        drive.failMediaOf = { id -> id == "idcopyB002" }
        now += 60_000
        val rejoin = c.repo.sync()
        assertIs<Result.Err>(rejoin, "$rejoin")
        assertIs<CloudStorageException>(rejoin.exception)
        assertEquals(g1, c.generation(), "c is back in g1")
        assertFalse(c.db.hasFeed("fX"))
        assertTrue("idcopyB002:1" in departureCopiesOf(c, g1, x).orEmpty(), "B is recorded: ${c.state(SYNC_STATE_KS_DEPARTURE_COPIES)}")
        val departure = checkNotNull(TrailingReceiveRecord.decodeDepartureCopies(c.state(SYNC_STATE_KS_DEPARTURE_COPIES)))
        assertFalse(x in departure.pending, "recording never marks a file as awaiting an update: $departure")

        // g1's marker is listed; A is back, listed, and goes right after the receive before leaving g1 lists it — the
        // second full listing of the sync (the first is the sync's own, which finds g1 retired) — with X's name hidden
        // from listings and name lookups from then on; B is hidden from listings.
        drive.failMediaOf = { false }
        drive.hideFromListings(marker, 0)
        drive.files["idcopyA001"] = DriveEmulator.DriveFile("idcopyA001", x, 1, bytes)
        drive.hideIdFromListings("idcopyB002", 1_000)
        var listingsInG1 = 0
        drive.dropResponseOf = { request ->
            if (request.kind == DriveEmulator.Kind.LIST && request.name == null && c.state(SYNC_STATE_KS_GENERATION) == g1) {
                listingsInG1++
                if (listingsInG1 == 2) {
                    drive.files.remove("idcopyA001")
                    drive.hideFromListings(x, 1_000)
                }
            }
            false
        }
        now += 60_000
        assertIs<Result.Err>(c.repo.sync(), "a listed file that could not be downloaded keeps c in g1 for now")
        assertEquals(2, listingsInG1, "the sync's listing and its receive before leaving's")
        assertEquals(g1, c.generation())
        // No listing shows X any more.
        now += 60_000
        c.syncOk()
        val fresh = c.generation()
        assertTrue(fresh != g1 && fresh != g2, "c replaced g1: $fresh")
        assertFalse(c.db.hasFeed("fX"))
        val left = trailingFull(c)
        assertFalse(x in left.seen[g1].orEmpty(), "not gone while B, recorded in the rejoined g1, is found by its id: $left")
        assertTrue("idcopyB002:1" in left.known[g1]?.get(x).orEmpty(), "B is recorded for the unseen X: $left")

        drive.dropResponseOf = { false }
        drive.hideFromListings(x, 0)
        drive.hideIdFromListings("idcopyB002", 0)
        now += 60_000
        c.syncOk()
        assertTrue(c.db.hasFeed("fX"), "copy B is merged")
        assertTrue(x in trailing(c).getValue(g1))
    }

    /**
     * On Google Drive: a and b share g1, a resets the cloud data to g2 and c joins g2. A base P of g1 of a newer transport
     * schema, kept out of every listing, is in c's trailing record as awaiting an update with the revision of its copy A.
     * The pointer then names g1 again and g1's marker is not listed, so c rejoins g1 — the join moving P to the departure
     * copies — and that sync's receive, P not listed, completes and records its time. Then P is listed again, a large
     * delta of another device makes the uncovered deltas meet the compaction threshold, and c has a change to send; the
     * next sync's listing shows P as copy A, deleted right after it and replaced by copy B. That sync's ordinary receive
     * does not fetch P (an unknown base, a recent receive with no gap), so it is compaction's download of P that falls back
     * by name to B. Returns c, g1 and P's name.
     */
    private suspend fun TestScope.aRejoinedGenerationsListedBaseAwaitingAnUpdateThatOnlyCompactionFetches(
        drive: DriveEmulator,
    ): RejoinedBaseForCompaction {
        // Without a server time every receive would fetch the bases it does not know, P among them.
        drive.listingDate = "Thu, 01 Jan 2026 01:00:00 GMT"
        val a = driveDevice(drive, "a")
        val b = driveDevice(drive, "b")
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        val g1 = generationOf(drive)
        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g2 = generationOf(drive)
        assertNotEquals(g1, g2)
        val c = driveDevice(drive, "c")
        c.syncOk()
        assertEquals(g2, c.generation())

        // P, a base of g1 of a newer schema, held by c's record as awaiting an update through copy A; no listing shows it.
        val newer = TransportSchema.VERSION + 1
        val (pName, pBytes) = SyncFiles.transportFile(
            TransportMeta(g1, TransportFileKind.BASE, "55555555-5555-4555-8555-555555555555", 1, now),
            "PRAGMA user_version = $newer",
        )
        val p = pName.fileName
        drive.files["idcopyA001"] = DriveEmulator.DriveFile("idcopyA001", p, 1, pBytes)
        drive.hideFromListings(p, 1_000)
        val record = TrailingReceiveRecord.Record(
            seen = mapOf(g1 to emptySet()),
            pending = mapOf(g1 to mapOf(p to TrailingReceiveRecord.PendingFile(newer, setOf("idcopyA001:1")))),
            known = emptyMap(),
        )
        c.db.sync_stateQueries.upsert(SYNC_STATE_KS_TRAILING_RECEIVE, checkNotNull(TrailingReceiveRecord.encode(record)))
        // The pointer names g1 again, and g1's marker is not listed yet.
        drive.files.remove(checkNotNull(drive.fileNamed(pointerName)).id)
        drive.files["idpointer9"] = DriveEmulator.DriveFile("idpointer9", pointerName, 1, SyncPointer.encode(g1).encodeToByteArray())
        val marker = StaleCloudFiles.markerName(g1, g2)
        assertTrue(drive.fileNamed(marker) != null, "the reset marked g1: ${drive.files.values.map { it.name }}")
        drive.hideFromListings(marker, 1_000)
        now += 60_000
        c.syncAsksForUpdate("the sync in the rejoined g1")
        assertEquals(g1, c.generation(), "c is back in g1")
        assertNotNull(c.state(SYNC_STATE_KS_RECEIVED_SERVER_AT), "the rejoined g1's receive completed")
        val departure = checkNotNull(TrailingReceiveRecord.decodeDepartureCopies(c.state(SYNC_STATE_KS_DEPARTURE_COPIES)))
        assertEquals(newer, departure.pending[p], "the join moved P to the departure copies as awaiting an update: $departure")
        assertEquals(setOf("idcopyA001:1"), departure.copies[p], "$departure")

        // Another delta in g1, which no base c knows covers: a fold is due.
        val filler = buildString { val r = java.util.Random(1); repeat(200_000) { append("0123456789abcdef"[r.nextInt(16)]) } }
        val (deltaName, deltaBytes) = SyncFiles.transportFile(
            TransportMeta(g1, TransportFileKind.DELTA, "88888888-8888-4888-8888-888888888888", 1, now),
            "INSERT INTO feeds (id, url, title, updated_at, created_at, sort_order) VALUES ('fBig', 'https://fBig', '$filler', 1, 1, 0)",
        )
        drive.files["idbigdelta"] = DriveEmulator.DriveFile("idbigdelta", deltaName.fileName, 1, deltaBytes)
        c.db.insertFeed("fc", now = 3)

        // P is listed again, as copy A; right after the sync's listing, A is deleted and copy B created.
        drive.hideFromListings(p, 0)
        var listed = false
        drive.dropResponseOf = { request ->
            if (request.kind == DriveEmulator.Kind.LIST && request.name == null && !listed) {
                listed = true
                drive.files.remove("idcopyA001")
                drive.files["idcopyB002"] = DriveEmulator.DriveFile("idcopyB002", p, 1, pBytes)
            }
            false
        }
        now += 60_000
        return RejoinedBaseForCompaction(c, g1, p)
    }

    /** What [aRejoinedGenerationsListedBaseAwaitingAnUpdateThatOnlyCompactionFetches] sets up. */
    private class RejoinedBaseForCompaction(val c: SyncDevice, val g1: String, val p: String)

    /**
     * The review's interleaving ([aRejoinedGenerationsListedBaseAwaitingAnUpdateThatOnlyCompactionFetches]): the ordinary
     * receive does not fetch P, compaction does, and its download by A's id falls back by name to copy B, of the newer
     * schema, so the sync asks for the update. Compaction's download records B in the departure copies as the ordinary
     * receive's would: once A is gone and listings and name lookups miss B, the next sync finds P through B's recorded
     * revision and still asks for the update. The first sync fails with compaction's own update request rather than
     * completing (P, listed and awaiting an update, would make a completed sync ask for it too), so it records no sync
     * time; the second completes, needing the update.
     */
    @Test
    fun aRejoinedGenerationsCompactionRecordsTheCopyItsDownloadOfABaseAwaitingAnUpdateReached() = slowTest {
        val drive = DriveEmulator()
        val setup = aRejoinedGenerationsListedBaseAwaitingAnUpdateThatOnlyCompactionFetches(drive)
        val (c, g1, p) = Triple(setup.c, setup.g1, setup.p)
        var sent = false
        var recordedBeforeCompaction: Set<String>? = null
        c.repo.testHook = { point, _ ->
            if (point == SyncHookPoint.AFTER_SEND_UPLOAD && !sent) {
                sent = true
                recordedBeforeCompaction = departureCopiesOf(c, g1, p)
            }
        }
        var bAskedAfterSend: Boolean? = null
        drive.failMediaOf = { id ->
            if (id == "idcopyB002" && bAskedAfterSend == null) bAskedAfterSend = sent
            false
        }
        val syncedBefore = c.state(SYNC_STATE_LAST_SYNCED_AT)
        c.syncAsksForUpdate("compaction meets B")
        assertEquals(
            syncedBefore,
            c.state(SYNC_STATE_LAST_SYNCED_AT),
            "compaction's own update request failed the sync, not the pending base's completed-needing-update",
        )
        assertTrue(c.db.hasFeed("fBig"), "the ordinary receive merged the delta")
        assertEquals(setOf("idcopyA001:1"), recordedBeforeCompaction, "the ordinary receive recorded the listed A alone, never reaching B")
        assertEquals(true, bAskedAfterSend, "B's contents were first asked for after the send, by compaction")
        assertEquals(setOf("idcopyA001:1", "idcopyB002:1"), departureCopiesOf(c, g1, p), "compaction's fallback recorded B")
        assertEquals(g1, c.generation())

        // A is gone; listings and name lookups miss B, which only its recorded revision finds.
        drive.dropResponseOf = { false }
        drive.failMediaOf = { false }
        drive.hideIdFromListings("idcopyB002", 1_000)
        c.repo.testHook = null
        now += 60_000
        c.syncAsksForUpdate("B is found through the revision compaction recorded")
        assertEquals(now.toString(), c.state(SYNC_STATE_LAST_SYNCED_AT), "this sync completed, needing the update")
        assertEquals(ErrorKind.SCHEMA_VERSION, c.repo.lastSyncError.value)
        assertEquals(g1, c.generation())
    }

    /**
     * As [aRejoinedGenerationsCompactionRecordsTheCopyItsDownloadOfABaseAwaitingAnUpdateReached], but recording the copy
     * compaction's fallback reached fails (a local DB failure; only a write holding B fails, so the ordinary receive's
     * record of the listed A is written): the sync fails with that failure — not with the update request B's download,
     * which goes through, leads to, and not swallowed as a failed fold.
     */
    @Test
    fun aFailureToRecordACopyCompactionReachedFailsTheSync() = slowTest {
        val drive = DriveEmulator()
        val setup = aRejoinedGenerationsListedBaseAwaitingAnUpdateThatOnlyCompactionFetches(drive)
        val (c, g1, p) = Triple(setup.c, setup.g1, setup.p)
        for (event in listOf("INSERT", "UPDATE")) {
            c.driver.execute(
                null,
                "CREATE TRIGGER fail_departure_$event BEFORE $event ON sync_state WHEN NEW.key = '$SYNC_STATE_KS_DEPARTURE_COPIES' " +
                    "AND NEW.value LIKE '%idcopyB002%' " +
                    "BEGIN SELECT RAISE(ABORT, 'record failed'); END",
                0,
            )
        }
        var sent = false
        c.repo.testHook = { point, _ -> if (point == SyncHookPoint.AFTER_SEND_UPLOAD) sent = true }
        var bContentsAsked = false
        drive.failMediaOf = { id ->
            if (id == "idcopyB002") bContentsAsked = true
            false
        }
        val failure = assertFails { c.repo.sync() }
        assertFalse(failure is SchemaVersionException, "$failure")
        assertFalse(failure is CloudStorageException, "$failure")
        assertTrue(failure.message.orEmpty().contains("record failed"), "$failure")
        assertTrue(sent, "the failure came after the send, in compaction")
        assertTrue(bContentsAsked, "the failure wins over B's download, which went through to its newer schema")
        assertEquals(setOf("idcopyA001:1"), departureCopiesOf(c, g1, p), "the listed A, recorded before any download")
        assertEquals(g1, c.generation())
    }

    /** Makes [file] impossible to remove — a non-empty directory at its path — and returns it. */
    private fun blockRemoval(file: File): File {
        check(file.mkdir() && File(file, "occupied").createNewFile()) { "could not block $file" }
        return file
    }

    /** Makes every write of [d]'s departure copies that holds copy B fail, as a local DB failure. */
    private fun failRecordingCopyB(d: SyncDevice) {
        for (event in listOf("INSERT", "UPDATE")) {
            d.driver.execute(
                null,
                "CREATE TRIGGER fail_departure_$event BEFORE $event ON sync_state WHEN NEW.key = '$SYNC_STATE_KS_DEPARTURE_COPIES' " +
                    "AND NEW.value LIKE '%idcopyB002%' " +
                    "BEGIN SELECT RAISE(ABORT, 'record failed'); END",
                0,
            )
        }
    }

    /** The DB failure recording copy B, as it reached the caller: not replaced by anything thrown on its way out. */
    private fun assertTheRecordFailure(failure: Throwable) {
        assertFalse(failure is SchemaVersionException, "$failure")
        assertFalse(failure is CloudStorageException, "$failure")
        assertFalse(failure is java.io.IOException, "a temporary file's removal replaced the failure: $failure")
        assertTrue(failure.message.orEmpty().contains("record failed"), "$failure")
    }

    /**
     * As [aFailureToRecordACopyCompactionReachedFailsTheSync], but none of the attempt's downloads can be removed (the
     * journal path beside each is a non-empty directory, put there once the failure is held, as B's contents are asked
     * for): the failure still reaches the caller as itself, and every download is still tried — none is left.
     */
    @Test
    fun aFailureToRecordACopyCompactionReachedSurvivesTheAttemptsCleanup() = slowTest {
        val drive = DriveEmulator()
        val setup = aRejoinedGenerationsListedBaseAwaitingAnUpdateThatOnlyCompactionFetches(drive)
        val (c, g1) = setup.c to setup.g1
        failRecordingCopyB(c)
        val blockers = mutableListOf<File>()
        drive.failMediaOf = { id ->
            if (id == "idcopyB002" && blockers.isEmpty()) {
                for (i in 0 until 32) {
                    val journal = File(c.tempDir, "ks-in-$i.db-journal")
                    if (!journal.exists()) blockers += blockRemoval(journal)
                }
            }
            false
        }
        try {
            val failure = assertFails { c.repo.sync() }
            assertTheRecordFailure(failure)
            assertTrue(blockers.isNotEmpty() && blockers.all { it.isDirectory }, "the removals did fail")
            val left = c.tempDir.list().orEmpty().filter { Regex("ks-in-\\d+\\.db").matches(it) }
            assertTrue(left.isEmpty(), "every download is still removed: $left")
            assertEquals(g1, c.generation())
        } finally {
            blockers.forEach { it.deleteRecursively() }
        }
    }

    /**
     * As [aFailureToRecordAReachedCopyIsALocalFailureNotACloudOne], but the download's unpacked file cannot be removed
     * (the journal path beside it is a non-empty directory): the failure still reaches the caller as itself.
     */
    @Test
    fun aFailureToRecordAReachedCopySurvivesTheDownloadsCleanup() = slowTest {
        val drive = DriveEmulator()
        val setup = aReceiveBeforeLeavingWhoseFallbackReachedB(drive, failBContents = false)
        val (a, g1) = setup.a to setup.g1
        failRecordingCopyB(a)
        // The receive before leaving downloads the delta alone, so its path is the first one.
        val blocker = blockRemoval(File(a.tempDir, "ks-in-0.db-journal"))
        try {
            val failure = assertFails { a.repo.sync() }
            assertTheRecordFailure(failure)
            assertTrue(blocker.isDirectory, "the removal did fail")
            assertEquals(g1, a.state(SYNC_STATE_KS_GENERATION), "a has not left g1")
            assertNull(trailing(a)[g1], "${trailing(a)}")
            assertFalse(a.db.hasFeed("fLate"))
        } finally {
            blocker.deleteRecursively()
        }
    }

    /**
     * As [aFailureToRecordAReachedCopyIsALocalFailureNotACloudOne], with a base of another device in g1 that a has never
     * seen: the receive before leaving folds it first, then the delta's download reaches B and recording B fails. The
     * fold file cannot be removed (the journal path beside it is a non-empty directory, put there as B's contents are
     * asked for, once the base is folded): the failure still reaches the caller as itself, the fold file itself is
     * still removed, and nothing is merged.
     */
    @Test
    fun aFailureToRecordAReachedCopySurvivesTheReceivesCleanupAfterAFold() = slowTest {
        val drive = DriveEmulator()
        val setup = aReceiveBeforeLeavingWhoseFallbackReachedB(drive, failBContents = false)
        val (a, g1) = setup.a to setup.g1
        val (baseName, baseBytes) = SyncFiles.transportFile(
            TransportMeta(g1, TransportFileKind.BASE, "66666666-6666-4666-8666-666666666666", 1, now),
            feedRow("fBase"),
        )
        drive.files["idotherbase"] = DriveEmulator.DriveFile("idotherbase", baseName.fileName, 1, baseBytes)
        failRecordingCopyB(a)
        val blocker = File(a.tempDir, "ks-receive.db-journal")
        val setupFailMedia = drive.failMediaOf
        drive.failMediaOf = { id ->
            if (id == "idcopyB002" && !blocker.exists()) {
                assertTrue(File(a.tempDir, "ks-receive.db").exists(), "the base is folded before the delta is downloaded")
                blockRemoval(blocker)
            }
            setupFailMedia(id)
        }
        try {
            val failure = assertFails { a.repo.sync() }
            assertTheRecordFailure(failure)
            assertTrue(blocker.isDirectory, "the removal did fail")
            assertFalse(File(a.tempDir, "ks-receive.db").exists(), "the fold file itself is removed")
            assertEquals(g1, a.state(SYNC_STATE_KS_GENERATION), "a has not left g1")
            assertFalse(a.db.hasFeed("fLate"))
            assertFalse(a.db.hasFeed("fBase"))
        } finally {
            blocker.deleteRecursively()
        }
    }

    /** A disconnect drops the copies a receive before leaving reached, with every other `ks_` key. */
    @Test
    fun disconnectingDropsTheDepartureCopies() = slowTest {
        val drive = DriveEmulator()
        val setup = aReceiveBeforeLeavingWhoseFallbackReachedB(drive)
        val first = setup.a.repo.sync()
        assertIs<Result.Err>(first, "$first")
        assertIs<CloudStorageException>(first.exception)
        assertEquals(setOf("idcopyA001:1", "idcopyB002:1"), departureCopiesOf(setup.a, setup.g1, setup.late))
        setup.a.repo.clearSyncFailureState()
        assertNull(setup.a.state(SYNC_STATE_KS_DEPARTURE_COPIES))
    }

    /**
     * The left generation holds two valid deltas of b's and an unusable one whose name sorts last, and b never syncs
     * again. The trailing receive merges the two valid ones and records all three as seen, the unusable one merged not
     * at all; the sync succeeds, no reset is offered, and b's changes reach a device joining a's new generation.
     */
    @Test
    fun anUnusableFileInTheLeftGenerationLeavesOnlyItselfUnmerged() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()

        val device = checkNotNull(b.state(SYNC_STATE_KS_DEVICE_ID))
        val seq = checkNotNull(b.state(SYNC_STATE_KS_LAST_SEQ)).toLong()
        val first = cloud.plantDelta(g1, device, seq + 1, feedRow("fbFirst")).fileName
        val second = cloud.plantDelta(g1, device, seq + 2, feedRow("fbSecond")).fileName
        // Sorts after every other device's delta: fetched last.
        val corrupt = TransportFileName(g1, TransportFileKind.DELTA, "ffffffff-ffff-4fff-bfff-ffffffffffff", 1, now, "0123456789ab").fileName
        cloud.put(corrupt, "not gzip".encodeToByteArray())
        now += 60_000
        val result = a.repo.sync()
        assertIs<Result.Ok<Unit>>(result, "$result")
        assertFalse(offeredAReset(a))
        assertTrue(a.db.hasFeed("fbFirst"), "fetched before the unusable file, so merged")
        assertTrue(a.db.hasFeed("fbSecond"), "fetched before the unusable file, so merged")
        assertTrue(trailing(a).getValue(g1).containsAll(listOf(first, second, corrupt)), "${trailing(a)}")

        now += 60_000
        a.syncOk()
        val c = device("c", cloud)
        c.syncOk()
        assertEquals(setOf("fa", "fb", "fbFirst", "fbSecond"), feedIds(c), "b's changes reached the new generation through a")
    }

    /**
     * The left generation holds a valid delta of b's and an unusable one whose name sorts last, as in
     * [anUnusableFileInTheLeftGenerationLeavesOnlyItselfUnmerged], but merging what was fetched before the unusable file
     * finds that unusable too — forced by overwriting the trailing receive's fold file while the unusable file downloads,
     * since a fold of files that passed validation merges cleanly. The fold holds that one valid file alone, so the
     * failure names it: it is recorded as seen, merged not at all, with the unusable one; the sync succeeds and no reset
     * is offered.
     */
    @Test
    fun aMergeOfOneFoldedFileFoundUnusableRecordsItUnmerged() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()

        val valid = cloud.plantNextDeltaOf(b, g1, feedRow("fbValid"))
        // Sorts after every other device's delta: fetched last.
        val corrupt = TransportFileName(g1, TransportFileKind.DELTA, "ffffffff-ffff-4fff-bfff-ffffffffffff", 1, now, "0123456789ab").fileName
        cloud.put(corrupt, "not gzip".encodeToByteArray())
        val fold = java.io.File(a.tempDir, "ks-trailing.db")
        var foldOverwritten = false
        cloud.downloadHook = { name ->
            if (name == corrupt && fold.exists()) {
                fold.writeBytes("not a database".encodeToByteArray())
                foldOverwritten = true
            }
        }
        now += 60_000
        val result = a.repo.sync()
        cloud.downloadHook = null
        assertIs<Result.Ok<Unit>>(result, "$result")
        assertTrue(foldOverwritten, "the fold held the valid delta when the unusable file downloaded")
        assertFalse(offeredAReset(a))
        assertFalse(a.db.hasFeed("fbValid"), "nothing of this receive is merged")
        assertTrue(trailing(a).getValue(g1).containsAll(listOf(valid, corrupt)), "both are recorded as seen: ${trailing(a)}")

        now += 60_000
        a.syncOk()
        assertFalse(a.db.hasFeed("fbValid"), "a file recorded as seen is not fetched again")
    }

    /**
     * As [aMergeOfOneFoldedFileFoundUnusableRecordsItUnmerged], but with two valid deltas of b's folded before the
     * unusable one: the merge of the fold does not tell which file is unusable, so each is merged alone — both merge and
     * are recorded — and only the unusable file is recorded unmerged; no reset is offered.
     */
    @Test
    fun aMergeFindingTheFilesFetchedBeforeAnUnusableOneUnusableMergesThemOneByOne() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()

        val device = checkNotNull(b.state(SYNC_STATE_KS_DEVICE_ID))
        val seq = checkNotNull(b.state(SYNC_STATE_KS_LAST_SEQ)).toLong()
        val first = cloud.plantDelta(g1, device, seq + 1, feedRow("fbFirst")).fileName
        val second = cloud.plantDelta(g1, device, seq + 2, feedRow("fbSecond")).fileName
        // Sorts after every other device's delta: fetched last.
        val corrupt = TransportFileName(g1, TransportFileKind.DELTA, "ffffffff-ffff-4fff-bfff-ffffffffffff", 1, now, "0123456789ab").fileName
        cloud.put(corrupt, "not gzip".encodeToByteArray())
        val fold = java.io.File(a.tempDir, "ks-trailing.db")
        var foldOverwritten = false
        cloud.downloadHook = { name ->
            if (name == corrupt && fold.exists() && !foldOverwritten) {
                fold.writeBytes("not a database".encodeToByteArray())
                foldOverwritten = true
            }
        }
        now += 60_000
        val result = a.repo.sync()
        cloud.downloadHook = null
        assertIs<Result.Ok<Unit>>(result, "$result")
        assertTrue(foldOverwritten, "the fold held both valid deltas when the unusable file downloaded")
        assertFalse(offeredAReset(a))
        assertTrue(a.db.hasFeed("fbFirst") && a.db.hasFeed("fbSecond"), "each valid delta merged on its own")
        assertTrue(trailing(a).getValue(g1).containsAll(listOf(first, second, corrupt)), "${trailing(a)}")
    }

    /**
     * Two valid deltas of b's in the left generation are folded and the fold's merge finds the data unusable (the fold
     * file overwritten at [SyncHookPoint.BEFORE_TRAILING_MERGE]); merged alone, the second one's merge finds it unusable
     * too (its own fold file overwritten the same way). Only that one is recorded unmerged: the first is merged and
     * recorded, and no reset is offered.
     */
    @Test
    fun onlyAFileWhoseOwnMergeFindsItUnusableIsLeftUnmerged() = runTest {
        val cloud = FakeCloudStorage()
        lateinit var second: String
        var armed = false
        val merges = mutableListOf<String>()
        lateinit var aRef: SyncDevice
        val (a, b, g1) = twoDevicesInOneGeneration(cloud, aHook = { point, name ->
            if (point == SyncHookPoint.BEFORE_TRAILING_MERGE && armed) {
                merges += name
                if (name.isEmpty() || name == second) {
                    java.io.File(aRef.tempDir, "ks-trailing.db").writeBytes("not a database".encodeToByteArray())
                }
            }
        })
        aRef = a
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()

        val device = checkNotNull(b.state(SYNC_STATE_KS_DEVICE_ID))
        val seq = checkNotNull(b.state(SYNC_STATE_KS_LAST_SEQ)).toLong()
        val first = cloud.plantDelta(g1, device, seq + 1, feedRow("fbFirst")).fileName
        second = cloud.plantDelta(g1, device, seq + 2, feedRow("fbSecond")).fileName
        armed = true
        now += 60_000
        val result = a.repo.sync()
        armed = false
        assertIs<Result.Ok<Unit>>(result, "$result")
        assertEquals(listOf("", first, second), merges, "the fold, then each file alone in fetch order")
        assertFalse(offeredAReset(a))
        assertTrue(a.db.hasFeed("fbFirst"), "the first merged on its own")
        assertFalse(a.db.hasFeed("fbSecond"), "the second's own merge found it unusable")
        assertTrue(trailing(a).getValue(g1).containsAll(listOf(first, second)), "both recorded as seen: ${trailing(a)}")
    }

    /**
     * Three valid deltas of b's in the left generation are folded and the fold's merge finds the data unusable (the fold
     * file overwritten at [SyncHookPoint.BEFORE_TRAILING_MERGE]), so they are merged one by one; the process stops (a
     * [SimulatedStop] thrown from the hook) right before the second one's own merge. What committed stays — the first is
     * merged and recorded, the other two neither — and after a restart the next sync merges and records the rest, with no
     * reset offered.
     */
    @Test
    fun aStopDuringTheOneByOneMergeKeepsWhatCommittedAndTheNextSyncMergesTheRest() = runTest {
        val cloud = FakeCloudStorage()
        lateinit var second: String
        var armed = false
        var sawWholeFold = false
        var stopped = false
        lateinit var aRef: SyncDevice
        val (a, b, g1) = twoDevicesInOneGeneration(cloud, aHook = { point, name ->
            if (point == SyncHookPoint.BEFORE_TRAILING_MERGE && armed) {
                if (name.isEmpty()) {
                    sawWholeFold = true
                    java.io.File(aRef.tempDir, "ks-trailing.db").writeBytes("not a database".encodeToByteArray())
                } else if (name == second) {
                    stopped = true
                    throw SimulatedStop()
                }
            }
        })
        aRef = a
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()

        val device = checkNotNull(b.state(SYNC_STATE_KS_DEVICE_ID))
        val seq = checkNotNull(b.state(SYNC_STATE_KS_LAST_SEQ)).toLong()
        val first = cloud.plantDelta(g1, device, seq + 1, feedRow("fbFirst")).fileName
        second = cloud.plantDelta(g1, device, seq + 2, feedRow("fbSecond")).fileName
        val third = cloud.plantDelta(g1, device, seq + 3, feedRow("fbThird")).fileName
        armed = true
        now += 60_000
        assertFailsWith<SimulatedStop> { a.repo.sync() }
        armed = false
        assertTrue(sawWholeFold, "the fold of all three was merged first")
        assertTrue(stopped, "the process stopped before the second file's own merge")
        assertTrue(a.db.hasFeed("fbFirst"), "the first file's own merge committed")
        val seen = trailing(a).getValue(g1)
        assertTrue(first in seen, "the first file is recorded with its merge: $seen")
        assertFalse(second in seen || third in seen, "nothing after the stop is recorded: $seen")
        assertFalse(a.db.hasFeed("fbSecond") || a.db.hasFeed("fbThird"), "nothing after the stop is merged")

        a.restart()
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fbFirst") && a.db.hasFeed("fbSecond") && a.db.hasFeed("fbThird"), "${feedIds(a)}")
        assertTrue(trailing(a).getValue(g1).containsAll(listOf(first, second, third)), "${trailing(a)}")
        assertFalse(offeredAReset(a))
    }

    /**
     * A delta of b's in the left generation is downloaded and unpacked, and the process stops right then (a
     * [SimulatedStop] thrown at [SyncHookPoint.AFTER_UNPACK]): nothing of it is merged or recorded. After a restart the
     * next sync merges and records it.
     */
    @Test
    fun aStopRightAfterUnpackingALeftGenerationsDeltaMergesItInTheNextSync() = runTest {
        val cloud = FakeCloudStorage()
        var target: String? = null
        var stopped = false
        val (a, b, g1) = twoDevicesInOneGeneration(cloud, aHook = { point, name ->
            if (point == SyncHookPoint.AFTER_UNPACK && name == target) {
                stopped = true
                throw SimulatedStop()
            }
        })
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()

        val only = cloud.plantNextDeltaOf(b, g1, feedRow("fbOnly"))
        target = only
        now += 60_000
        assertFailsWith<SimulatedStop> { a.repo.sync() }
        target = null
        assertTrue(stopped, "the process stopped right after unpacking the delta")
        assertFalse(a.db.hasFeed("fbOnly"), "not merged before the stop")
        assertFalse(only in trailing(a).getValue(g1), "not recorded before the stop: ${trailing(a)}")

        a.restart()
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fbOnly"), "merged by the next sync")
        assertTrue(only in trailing(a).getValue(g1), "${trailing(a)}")
        assertFalse(offeredAReset(a))
    }

    /**
     * An unusable delta in the left generation whose name sorts first: the trailing receive records it alone as seen,
     * merged not at all, and the sync succeeds with no reset offered. The valid delta after it, not recorded, is received
     * by the next sync, and so is a delta listed afterwards.
     */
    @Test
    fun unusableDataInTheLeftGenerationIsRecordedAsSeenWithoutFailingTheSync() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()

        // Sorts before every other device's delta: fetched first.
        val corrupt = TransportFileName(g1, TransportFileKind.DELTA, "00000000-0000-4000-8000-000000000000", 1, now, "0123456789ab").fileName
        cloud.put(corrupt, "not gzip".encodeToByteArray())
        val valid = cloud.plantNextDeltaOf(b, g1, feedRow("fbAfterIt"))
        now += 60_000
        val receives = a.repo.completedReceives.value.count
        val result = a.repo.sync()
        assertIs<Result.Ok<Unit>>(result, "$result")
        assertFalse(offeredAReset(a))
        assertFalse(a.db.hasFeed("fbAfterIt"), "after the unusable file, so left to the next sync")
        assertTrue(corrupt in trailing(a).getValue(g1), "${trailing(a)}")
        assertFalse(valid in trailing(a).getValue(g1), "${trailing(a)}")
        assertEquals(receives, a.repo.completedReceives.value.count, "the valid file is still to receive")

        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fbAfterIt"), "received by the next sync")
        assertEquals(receives + 1, a.repo.completedReceives.value.count, "the unusable file does not hold it up")
        assertTrue(valid in trailing(a).getValue(g1))

        val later = TransportFileName(
            g1, TransportFileKind.DELTA, checkNotNull(b.state(SYNC_STATE_KS_DEVICE_ID)),
            checkNotNull(b.state(SYNC_STATE_KS_LAST_SEQ)).toLong() + 2, now, "0123456789ab",
        ).let { cloud.plantDelta(g1, it.device, it.number, feedRow("fbLater")).fileName }
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fbLater"), "files listed afterwards are still received")
        assertTrue(later in trailing(a).getValue(g1))
        assertFalse(offeredAReset(a))
    }

    /**
     * A local failure in the trailing receive's own work — its fold file's path occupied by a non-empty directory, so
     * creating the fold fails — does not fail the sync: the current generation's send goes on (b receives a's new
     * change), and the unseen delta of the left generation stays unseen. Once the path is free, the next sync merges and
     * records it.
     */
    @Test
    fun aLocalFailureOfTheTrailingReceiveDoesNotStopTheCurrentSend() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()
        b.syncOk()
        assertEquals(generationOf(cloud), b.generation(), "b followed a into the new generation")

        val late = cloud.plantNextDeltaOf(b, g1, feedRow("fbLate"))
        val blocker = java.io.File(a.tempDir, "ks-trailing.db")
        check(blocker.mkdir() && java.io.File(blocker, "occupied").createNewFile())
        a.db.insertFeed("faNew", now = 5)
        now += 60_000
        val result = a.repo.sync()
        assertIs<Result.Ok<Unit>>(result, "$result")
        assertFalse(a.db.hasFeed("fbLate"))
        assertFalse(late in trailing(a).getValue(g1), "not recorded as seen: ${trailing(a)}")
        assertFalse(offeredAReset(a))
        b.syncOk()
        assertTrue(b.db.hasFeed("faNew"), "a's send went on")

        check(blocker.deleteRecursively())
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fbLate"), "merged once the path is free")
        assertTrue(late in trailing(a).getValue(g1))
    }

    /**
     * Removing the trailing receive's temporary files fails — the journal path next to its first download is a non-empty
     * directory, put there once the download is folded ([SyncHookPoint.BEFORE_TRAILING_MERGE]) — and the sync completes
     * all the same: the delta is merged and recorded, a's own change is sent, and the fold file is still removed. Once the
     * directory is gone, the next sync completes as usual.
     */
    @Test
    fun aTemporaryFileTheTrailingReceiveCannotRemoveDoesNotFailTheSync() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()
        b.syncOk()
        assertEquals(generationOf(cloud), b.generation(), "b followed a into the new generation")

        val late = cloud.plantNextDeltaOf(b, g1, feedRow("fbLate"))
        val blocker = java.io.File(a.tempDir, "ks-trailing-in-0.db-journal")
        a.repo.testHook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_TRAILING_MERGE) check(blocker.mkdir() && java.io.File(blocker, "occupied").createNewFile())
        }
        a.db.insertFeed("faNew", now = 5)
        now += 60_000
        val result = a.repo.sync()
        a.repo.testHook = null
        assertIs<Result.Ok<Unit>>(result, "$result")
        assertTrue(blocker.isDirectory, "the removal did fail")
        assertTrue(a.db.hasFeed("fbLate"), "merged")
        assertTrue(late in trailing(a).getValue(g1), "recorded as seen: ${trailing(a)}")
        assertFalse(java.io.File(a.tempDir, "ks-trailing.db").exists(), "the fold file is removed all the same")
        b.syncOk()
        assertTrue(b.db.hasFeed("faNew"), "a's send went on")
        assertTrue(b.db.hasFeed("fbLate"), "with what the trailing receive merged")

        check(blocker.deleteRecursively())
        now += 60_000
        a.syncOk()
    }

    /**
     * Removing the sync attempt's downloads at its end fails — the journal path beside the download of b's delta is a
     * non-empty directory, put there once the receive is done and a's own change uploaded
     * ([SyncHookPoint.AFTER_SEND_UPLOAD]) — and the sync completes all the same: b's change is merged, a's is sent,
     * `last_synced_at` is recorded, and the download itself is still removed. Once the directory is gone, the next sync
     * completes as usual.
     */
    @Test
    fun aTemporaryFileTheAttemptCannotRemoveDoesNotFailTheSync() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, _) = twoDevicesInOneGeneration(cloud)
        b.db.insertFeed("fbNew", now = 5)
        b.syncOk()
        a.db.insertFeed("faNew", now = 6)
        val blocker = java.io.File(a.tempDir, "ks-in-0.db-journal")
        a.repo.testHook = { point, _ ->
            if (point == SyncHookPoint.AFTER_SEND_UPLOAD) check(blocker.mkdir() && java.io.File(blocker, "occupied").createNewFile())
        }
        now += 60_000
        val result = a.repo.sync()
        a.repo.testHook = null
        try {
            assertIs<Result.Ok<Unit>>(result, "$result")
            assertTrue(blocker.isDirectory, "the removal did fail")
            assertEquals(now.toString(), a.state(SYNC_STATE_LAST_SYNCED_AT), "the sync completed")
            assertTrue(a.db.hasFeed("fbNew"), "b's change is merged")
            assertFalse(java.io.File(a.tempDir, "ks-in-0.db").exists(), "the download itself is removed all the same")
            b.syncOk()
            assertTrue(b.db.hasFeed("faNew"), "a's change was sent")
        } finally {
            blocker.deleteRecursively()
        }
        now += 60_000
        a.syncOk()
    }

    /**
     * The left generation holds, in name order, a valid delta, a delta of a newer transport schema and another valid
     * delta. The trailing receive leaves the newer one unseen and merges and records both valid ones; the sync runs to its
     * end — a's own change is sent, `last_synced_at` is recorded — and reports [SchemaVersionException] so the user is
     * asked to update the app, with no reset offered.
     */
    @Test
    fun aNewerSchemaFileInTheLeftGenerationIsLeftUnseenWhileTheRestIsReceived() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()
        b.syncOk()
        assertEquals(generationOf(cloud), b.generation(), "b followed a into the new generation")

        val first = cloud.plantDelta(g1, "11111111-1111-4111-8111-111111111111", 1, feedRow("fFirst")).fileName
        val (newerName, newerBytes) = SyncFiles.transportFile(
            TransportMeta(g1, TransportFileKind.DELTA, "55555555-5555-4555-8555-555555555555", 1, now),
            "PRAGMA user_version = ${TransportSchema.VERSION + 1}",
        )
        cloud.put(newerName.fileName, newerBytes)
        val last = cloud.plantDelta(g1, "99999999-9999-4999-8999-999999999999", 1, feedRow("fLast")).fileName
        check(listOf(first, newerName.fileName, last).sorted() == listOf(first, newerName.fileName, last))
        a.db.insertFeed("faNew", now = 5)
        val syncedBefore = a.state(SYNC_STATE_LAST_SYNCED_AT)

        now += 60_000
        val receives = a.repo.completedReceives.value.count
        val result = a.repo.sync()
        assertIs<Result.Err>(result, "$result")
        assertIs<SchemaVersionException>(result.exception)
        assertEquals(ErrorKind.SCHEMA_VERSION, a.repo.lastSyncError.value)
        assertFalse(offeredAReset(a))
        assertNotEquals(syncedBefore, a.state(SYNC_STATE_LAST_SYNCED_AT), "the sync completed")
        assertTrue(a.db.hasFeed("fFirst"), "the file before the newer one is merged")
        assertTrue(a.db.hasFeed("fLast"), "the file after the newer one is merged")
        val seen = trailing(a).getValue(g1)
        assertTrue(first in seen && last in seen, "$seen")
        assertFalse(newerName.fileName in seen, "the newer file stays unseen: $seen")
        // c was never in g1, so it receives only the current generation: checked before b syncs, which would send what
        // its own trailing receive gets from g1, this shows that a sent its own change and what it received.
        val c = device("c", cloud)
        c.syncOk()
        assertTrue(c.db.hasFeed("faNew"), "a's own change was sent")
        assertTrue(c.db.hasFeed("fFirst") && c.db.hasFeed("fLast"), "and what a's trailing receive merged with it")
        // b left g1 too, so its own trailing receive meets the newer file as well.
        b.repo.sync()
        assertTrue(b.db.hasFeed("faNew"), "a's own change was sent")
        assertTrue(b.db.hasFeed("fFirst") && b.db.hasFeed("fLast"), "and what the trailing receive merged with it")

        now += 60_000
        val again = a.repo.sync()
        assertIs<Result.Err>(again, "the next completed sync still asks for the update: $again")
        assertIs<SchemaVersionException>(again.exception)
        assertTrue(g1 in trailing(a), "the record stays while a file is unseen")
        assertEquals(receives, a.repo.completedReceives.value.count, "neither sync received everything")
    }

    /**
     * A delta of a newer transport schema in the left generation is downloaded once: its copy stays cached while it is
     * left unseen, and the next sync's trailing receive asks for the update again from that copy.
     */
    @Test
    fun aNewerSchemaFileInTheLeftGenerationIsDownloadedOnceAcrossSyncs() = runTest {
        val cloud = FakeCloudStorage()
        val (a, _, g1) = twoDevicesInOneGeneration(cloud)
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()

        val (newerName, newerBytes) = SyncFiles.transportFile(
            TransportMeta(g1, TransportFileKind.DELTA, "55555555-5555-4555-8555-555555555555", 1, now),
            "PRAGMA user_version = ${TransportSchema.VERSION + 1}",
        )
        cloud.put(newerName.fileName, newerBytes)
        var downloads = 0
        cloud.downloadHook = { name -> if (name == newerName.fileName) downloads++ }

        repeat(2) { round ->
            now += 60_000
            val result = a.repo.sync()
            assertIs<Result.Err>(result, "sync ${round + 1}: $result")
            assertIs<SchemaVersionException>(result.exception, "sync ${round + 1}")
            assertFalse(newerName.fileName in trailing(a).getValue(g1), "left unseen")
        }

        assertEquals(1, downloads, "the second sync reused the cached copy")
    }

    // ---- A newer-schema file a lagging listing omits ----

    /**
     * a has left g1 (a joined a new generation), g1 is within its grace period (its files may not go yet), and a delta of
     * a newer transport schema is planted in g1. Returns a, g1 and the newer file's name.
     */
    private suspend fun TestScope.leftGenerationWithANewerFile(cloud: FakeCloudStorage): Triple<SyncDevice, String, String> {
        val (a, _, g1) = twoDevicesInOneGeneration(cloud)
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()
        assertTrue(g1 in trailing(a), "a receives from g1 after leaving it: ${trailing(a)}")
        val (newerName, newerBytes) = SyncFiles.transportFile(
            TransportMeta(g1, TransportFileKind.DELTA, "55555555-5555-4555-8555-555555555555", 1, now),
            "PRAGMA user_version = ${TransportSchema.VERSION + 1}",
        )
        cloud.put(newerName.fileName, newerBytes)
        return Triple(a, g1, newerName.fileName)
    }

    /** [leftGenerationWithANewerFile], with g1 past its grace period (its files may go). */
    private suspend fun TestScope.leftGenerationMayGoWithANewerFile(cloud: FakeCloudStorage): Triple<SyncDevice, String, String> {
        val left = leftGenerationWithANewerFile(cloud)
        now += KS_STALE_GENERATION_GRACE_MS + 60_000
        return left
    }

    /** Keeps [name] out of every listing from now on, while it stays found by name ([FakeCloudStorage.metadata]). */
    private fun FakeCloudStorage.omitFromListings(name: String) {
        val f = files.getValue(name)
        files[name] = FakeCloudStorage.StoredFile(f.bytes, f.rev, Long.MAX_VALUE, f.modifiedAt, f.id)
    }

    /** Lists [name] again from the next listing on. */
    private fun FakeCloudStorage.listAgain(name: String) {
        val f = files.getValue(name)
        files[name] = FakeCloudStorage.StoredFile(f.bytes, f.rev, 0L, f.modifiedAt, f.id)
    }

    /** A sync that reports the newer-schema file (the user is asked to update the app). */
    private suspend fun SyncDevice.syncAsksForUpdate(what: String) {
        val result = repo.sync()
        assertIs<Result.Err>(result, "$what: $result")
        assertIs<SchemaVersionException>(result.exception, what)
    }

    /** [d]'s full trailing-receive record, the names awaiting an update with their versions included. */
    private fun trailingFull(d: SyncDevice): TrailingReceiveRecord.Record =
        TrailingReceiveRecord.decodeRecord(d.state(SYNC_STATE_KS_TRAILING_RECEIVE))

    /**
     * Sync 1 meets the newer file and leaves it unseen. Sync 2's listing omits it (listing lag) while it is still there
     * by name: the record stays although g1's files may go, so that sync's own deletion leaves g1's files, and the sync
     * still asks for the update — the Cloud Sync tab keeps showing it rather than flickering off with the listing's lag.
     * Once the listing shows the file again, sync 3 still keeps them — the newer file is never deleted by a.
     */
    @Test
    fun aNewerSchemaFileALaggingListingOmitsKeepsTheRecordAndTheGenerationsFiles() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1, newer) = leftGenerationMayGoWithANewerFile(cloud)

        a.syncAsksForUpdate("sync 1")
        assertTrue(g1 in trailing(a), "${trailing(a)}")

        cloud.omitFromListings(newer)
        now += 60_000
        a.syncAsksForUpdate("sync 2")
        assertEquals(ErrorKind.SCHEMA_VERSION, a.repo.lastSyncError.value, "the update is still asked for")
        assertTrue(g1 in trailing(a), "the record stays while the omitted newer file is still found by name: ${trailing(a)}")
        assertTrue(newer in cloud.names(), "the newer file is still in the cloud")
        assertTrue(deletedBy("a").none { TransportFileName.parse(it)?.generation == g1 }, "${deletedBy("a")}")

        cloud.listAgain(newer)
        now += 60_000
        a.syncAsksForUpdate("sync 3")
        assertTrue(g1 in trailing(a), "${trailing(a)}")
        assertTrue(newer in cloud.names(), "the newer file is not deleted while a still awaits an update for it")
        assertTrue(deletedBy("a").none { TransportFileName.parse(it)?.generation == g1 }, "${deletedBy("a")}")
    }

    /**
     * As above, the record stays — and the update is asked for — while a lagging listing omits the newer file. Once the
     * file is gone from the cloud (not listed, and not found by name either), the next sync ends the record without
     * asking, and the sync after deletes g1's files.
     */
    @Test
    fun theRecordEndsOnceTheNewerSchemaFileIsGoneByName() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1, newer) = leftGenerationMayGoWithANewerFile(cloud)

        a.syncAsksForUpdate("sync 1")
        cloud.omitFromListings(newer)
        now += 60_000
        a.syncAsksForUpdate("sync 2")
        assertTrue(g1 in trailing(a), "kept while still found by name: ${trailing(a)}")

        cloud.files.remove(newer)
        now += 60_000
        a.syncOk()
        assertNull(trailing(a)[g1], "the record ends once the newer file is gone: ${trailing(a)}")

        now += 60_000
        a.syncOk()
        assertTrue(transportsOf(cloud, g1).isEmpty(), "g1's files go in the sync after: ${transportsOf(cloud, g1)}")
    }

    /**
     * With the newer file omitted from the listing and its recorded copy not found by its revision, a name lookup that
     * fails keeps the record and still asks for the update (the file was there when last seen); the next sync looks
     * again.
     */
    @Test
    fun aFailedLookupOfTheOmittedNewerSchemaFileKeepsTheRecord() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1, newer) = leftGenerationMayGoWithANewerFile(cloud)

        a.syncAsksForUpdate("sync 1")
        cloud.omitFromListings(newer)
        cloud.metadataListedHook = { entry -> if (entry.name == newer) cloud.queueMetadataListed(Result.Ok(null)) }
        var lookups = 0
        cloud.metadataHook = { path ->
            if (path.substringAfterLast('/') == newer) {
                lookups++
                // Answered from the queue before the file itself: this lookup fails.
                cloud.queueMetadata(Result.Err(CloudStorageException("HTTP 503")))
            }
        }
        now += 60_000
        a.syncAsksForUpdate("the sync whose lookup fails")
        assertTrue(lookups >= 1, "the newer file was looked up by name")
        assertTrue(g1 in trailing(a), "a failed lookup keeps the record: ${trailing(a)}")
        assertTrue(newer in cloud.names())
        assertTrue(deletedBy("a").none { TransportFileName.parse(it)?.generation == g1 }, "${deletedBy("a")}")

        cloud.metadataHook = null
        cloud.metadataListedHook = null
        cloud.files.remove(newer)
        now += 60_000
        a.syncOk()
        assertNull(trailing(a)[g1], "the next sync looked again and found it gone: ${trailing(a)}")
    }

    /**
     * Sync 1 meets the newer file, then the download of a later file of g1 fails transiently, so the receive returns
     * early: the newer file's name is recorded as pending all the same, and sync 1 still asks for an update. Sync 2's listing omits the newer file, receives
     * the later one — and the record stays, and the update is still asked for.
     */
    @Test
    fun theNewerSchemaFileIsRecordedPendingEvenWhenALaterDownloadFails() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1, newer) = leftGenerationMayGoWithANewerFile(cloud)
        val last = cloud.plantDelta(g1, "99999999-9999-4999-8999-999999999999", 1, feedRow("fLast")).fileName
        check(newer < last)
        cloud.downloadHook = { name -> if (name == last) cloud.queueDownload(Result.Err(CloudStorageException("HTTP 503"))) }

        a.syncAsksForUpdate("sync 1")
        cloud.downloadHook = null
        assertFalse(a.db.hasFeed("fLast"), "the later file's download failed")
        val record = TrailingReceiveRecord.decodeRecord(a.state(SYNC_STATE_KS_TRAILING_RECEIVE))
        assertEquals(setOf(newer), record.pending[g1]?.keys, "recorded pending at once: $record")
        assertFalse(newer in record.seen.getValue(g1))

        cloud.omitFromListings(newer)
        now += 60_000
        a.syncAsksForUpdate("sync 2")
        assertTrue(a.db.hasFeed("fLast"), "the later file is received")
        assertTrue(last in trailing(a).getValue(g1), "${trailing(a)}")
        assertTrue(g1 in trailing(a), "the record stays while the omitted newer file is still there: ${trailing(a)}")
        assertTrue(newer in cloud.names())
    }

    /**
     * Within g1's grace period (its files may not go, so no lookup ends the record), a listing that omits the pending
     * newer file still asks for the update: the file is found through the revision it was recorded with.
     */
    @Test
    fun aNewerSchemaFileALaggingListingOmitsWithinTheGracePeriodStillAsksForAnUpdate() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1, newer) = leftGenerationWithANewerFile(cloud)

        now += 60_000
        a.syncAsksForUpdate("sync 1")
        assertEquals(
            TrailingReceiveRecord.PendingFile(TransportSchema.VERSION + 1, setOf(cloud.files.getValue(newer).rev)),
            trailingFull(a).pending[g1]?.get(newer),
            "recorded with the version met and the listing entry's revision: ${trailingFull(a)}",
        )

        cloud.omitFromListings(newer)
        var lookups = 0
        cloud.metadataListedHook = { entry -> if (entry.name == newer) lookups++ }
        now += 60_000
        a.syncAsksForUpdate("sync 2")
        assertEquals(ErrorKind.SCHEMA_VERSION, a.repo.lastSyncError.value)
        assertTrue(lookups >= 1, "the omitted file was looked up through its recorded revision")
        assertTrue(g1 in trailing(a), "${trailing(a)}")
    }

    /**
     * Within g1's grace period, the pending newer file is gone (not listed, and not found by name): the sync does not ask
     * for an update — there is nothing an update would bring — and the record stays, since g1's files may not go yet.
     */
    @Test
    fun aNewerSchemaFileGoneWithinTheGracePeriodNoLongerAsksForAnUpdate() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1, newer) = leftGenerationWithANewerFile(cloud)

        now += 60_000
        a.syncAsksForUpdate("sync 1")

        cloud.files.remove(newer)
        now += 60_000
        a.syncOk()
        assertNull(a.repo.lastSyncError.value, "no update is asked for a file that is gone")
        assertTrue(g1 in trailing(a), "the record stays while g1's files may not go: ${trailing(a)}")
        assertEquals(setOf(newer), trailingFull(a).pending[g1]?.keys, "the record is not rewritten: ${trailingFull(a)}")
    }

    /**
     * A build updated since the newer file was met (stood for by rewriting its recorded version to this build's): while a
     * lagging listing omits the file, the sync does not ask for an update the app already has, and the record stays.
     */
    @Test
    fun aPendingFileNoNewerThanThisBuildDoesNotAskForAnUpdate() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1, newer) = leftGenerationWithANewerFile(cloud)

        now += 60_000
        a.syncAsksForUpdate("sync 1")
        val met = trailingFull(a)
        val updated = met.pending.mapValues { (_, names) -> names.mapValues { it.value.copy(version = TransportSchema.VERSION) } }
        a.db.sync_stateQueries.upsert(SYNC_STATE_KS_TRAILING_RECEIVE, checkNotNull(TrailingReceiveRecord.encode(met.copy(pending = updated))))

        cloud.omitFromListings(newer)
        now += 60_000
        a.syncOk()
        assertNull(a.repo.lastSyncError.value, "no update is asked for by a build as new as the file")
        assertTrue(g1 in trailing(a), "${trailing(a)}")
        assertEquals(
            mapOf(newer to TrailingReceiveRecord.PendingFile(TransportSchema.VERSION, setOf(cloud.files.getValue(newer).rev))),
            trailingFull(a).pending[g1],
            "${trailingFull(a)}",
        )
    }

    /**
     * The review's interleaving (Google Drive's `files.list` lag): sync 2's listing omits the pending newer file **and**
     * its name lookup misses it too, while the file is still there. Found through the revision it was recorded with
     * (Drive's lookup by id, unaffected by the lag), it keeps g1's record — although g1's files may go — so a deletes none
     * of them, and the sync still asks for the update.
     */
    @Test
    fun aNewerSchemaFileALaggingListingAndNameLookupBothMissKeepsTheRecord() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1, newer) = leftGenerationMayGoWithANewerFile(cloud)

        a.syncAsksForUpdate("sync 1")
        val recorded = cloud.files.getValue(newer).rev
        assertEquals(setOf(recorded), trailingFull(a).pending[g1]?.get(newer)?.revs, "${trailingFull(a)}")

        cloud.omitFromListings(newer)
        var nameLookups = 0
        cloud.metadataHook = { path ->
            if (path.substringAfterLast('/') == newer) {
                nameLookups++
                // The name lookup lags too: it answers before the file itself.
                cloud.queueMetadata(Result.Ok(null))
            }
        }
        var revLookups = 0
        // Only the recorded revision finds the file, as Drive's lookup by id does: a lookup through any other would find
        // nothing, leaving the lagging name lookup to end the record.
        cloud.metadataListedHook = { entry ->
            if (entry.name == newer) {
                if (entry.rev == recorded) revLookups++ else cloud.queueMetadataListed(Result.Ok(null))
            }
        }
        now += 60_000
        a.syncAsksForUpdate("sync 2")
        assertEquals(ErrorKind.SCHEMA_VERSION, a.repo.lastSyncError.value, "the update is still asked for")
        assertTrue(revLookups >= 1, "the file was looked up through its recorded revision")
        assertEquals(0, nameLookups, "found through its revision, it needs no name lookup")
        assertTrue(g1 in trailing(a), "the record stays while the newer file is still there: ${trailing(a)}")
        assertTrue(newer in cloud.names(), "the newer file is still in the cloud")
        assertTrue(deletedBy("a").none { TransportFileName.parse(it)?.generation == g1 }, "${deletedBy("a")}")

        // The next sync also keeps everything, and the file's own copy still waits for the update.
        now += 60_000
        a.syncAsksForUpdate("sync 3")
        assertTrue(g1 in trailing(a), "${trailing(a)}")
        assertTrue(deletedBy("a").none { TransportFileName.parse(it)?.generation == g1 }, "${deletedBy("a")}")
    }

    /**
     * Sync 2's listing omits the pending newer file and its lookup by revision fails (with the name lookup lagging too):
     * not taken as gone — the record stays and the update is asked for — and the next sync looks again.
     */
    @Test
    fun aFailedLookupByRevisionOfTheOmittedNewerSchemaFileKeepsTheRecord() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1, newer) = leftGenerationMayGoWithANewerFile(cloud)

        a.syncAsksForUpdate("sync 1")
        cloud.omitFromListings(newer)
        cloud.metadataHook = { path -> if (path.substringAfterLast('/') == newer) cloud.queueMetadata(Result.Ok(null)) }
        var revLookups = 0
        cloud.metadataListedHook = { entry ->
            if (entry.name == newer) {
                revLookups++
                cloud.queueMetadataListed(Result.Err(CloudStorageException("HTTP 503")))
            }
        }
        now += 60_000
        a.syncAsksForUpdate("the sync whose lookup by revision fails")
        assertTrue(revLookups >= 1, "the newer file was looked up through its revision")
        assertTrue(g1 in trailing(a), "a failed lookup keeps the record: ${trailing(a)}")
        assertTrue(newer in cloud.names())
        assertTrue(deletedBy("a").none { TransportFileName.parse(it)?.generation == g1 }, "${deletedBy("a")}")

        cloud.metadataHook = null
        cloud.metadataListedHook = null
        cloud.files.remove(newer)
        now += 60_000
        a.syncOk()
        assertNull(trailing(a)[g1], "the next sync looked again and found it gone: ${trailing(a)}")
    }

    /**
     * A pending file recorded without a revision (stood for by rewriting the record) is never taken as gone: the name
     * lookup alone could miss a file a lagging listing omits. With the file in fact removed, the record stays and the
     * update is still asked for — keeping data over storage.
     */
    @Test
    fun aPendingFileRecordedWithoutARevisionIsNeverTakenAsGone() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1, newer) = leftGenerationMayGoWithANewerFile(cloud)

        a.syncAsksForUpdate("sync 1")
        val met = trailingFull(a)
        val revless = met.pending.mapValues { (_, names) -> names.mapValues { it.value.copy(revs = emptySet()) } }
        a.db.sync_stateQueries.upsert(SYNC_STATE_KS_TRAILING_RECEIVE, checkNotNull(TrailingReceiveRecord.encode(met.copy(pending = revless))))

        cloud.files.remove(newer)
        now += 60_000
        a.syncAsksForUpdate("sync 2")
        assertTrue(g1 in trailing(a), "kept with no revision to look the file up by: ${trailing(a)}")
        assertEquals(TrailingReceiveRecord.PendingFile(TransportSchema.VERSION + 1, emptySet()), trailingFull(a).pending[g1]?.get(newer))
    }

    /**
     * A listing entry's revision is the server's string and may hold quotes (an ETag's `"`, and nothing rules out `'`):
     * recorded for the pending newer file, it rides along in the trailing merge's SQL literal, which escapes it, so the
     * merge of a later file of g1 succeeds and the revision round-trips.
     */
    @Test
    fun aPendingRevisionHoldingQuotesSurvivesTheTrailingMerge() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1, newer) = leftGenerationWithANewerFile(cloud)
        val rev = "\"etag-'1'\""
        val f = cloud.files.getValue(newer)
        cloud.files[newer] = FakeCloudStorage.StoredFile(f.bytes, rev, f.visibleFromListing, f.modifiedAt, f.id)

        now += 60_000
        a.syncAsksForUpdate("sync 1")
        assertEquals(setOf(rev), trailingFull(a).pending[g1]?.get(newer)?.revs, "${trailingFull(a)}")

        val last = cloud.plantDelta(g1, "99999999-9999-4999-8999-999999999999", 1, feedRow("fLast")).fileName
        now += 60_000
        a.syncAsksForUpdate("sync 2")
        assertTrue(a.db.hasFeed("fLast"), "the later file is merged")
        assertTrue(last in trailing(a).getValue(g1), "${trailing(a)}")
        assertEquals(TrailingReceiveRecord.PendingFile(TransportSchema.VERSION + 1, setOf(rev)), trailingFull(a).pending[g1]?.get(newer), "${trailingFull(a)}")
    }

    /**
     * A listing entry's revision may hold quotes: recorded for an unseen delta whose download failed, it rides along in a
     * later trailing merge's SQL literal (while a lagging listing omits that delta), which escapes it, so the merge of
     * another file of g1 succeeds and the revision round-trips.
     */
    @Test
    fun aKnownRevisionHoldingQuotesSurvivesTheTrailingMerge() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()
        val stuck = cloud.plantNextDeltaOf(b, g1, feedRow("fStuck"))
        val rev = "\"etag-'1'\""
        val f = cloud.files.getValue(stuck)
        cloud.files[stuck] = FakeCloudStorage.StoredFile(f.bytes, rev, f.visibleFromListing, f.modifiedAt, f.id)
        cloud.downloadHook = { name -> if (name == stuck) cloud.queueDownload(Result.Err(CloudStorageException("HTTP 503"))) }
        now += 60_000
        a.syncOk()
        assertEquals(setOf(rev), trailingFull(a).known[g1]?.get(stuck), "${trailingFull(a)}")

        cloud.downloadHook = null
        cloud.omitFromListings(stuck)
        val last = cloud.plantDelta(g1, "99999999-9999-4999-8999-999999999999", 1, feedRow("fLast")).fileName
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fLast"), "the later file is merged")
        assertTrue(last in trailing(a).getValue(g1), "${trailing(a)}")
        assertEquals(setOf(rev), trailingFull(a).known[g1]?.get(stuck), "${trailingFull(a)}")
    }

    // ---- Several copies of a newer-schema file ----

    /** The revisions [d] records for [name], a file of [generation] awaiting an update. */
    private fun revsOf(d: SyncDevice, generation: String, name: String): Set<String>? = trailingFull(d).pending[generation]?.get(name)?.revs

    /**
     * Makes a lookup of [name] through a revision that is not its current copy's find nothing, as Google Drive's lookup by
     * id answers for a copy deleted while another of the same name stays.
     */
    private fun FakeCloudStorage.answerOnlyTheCurrentCopy(name: String) {
        metadataListedHook = { entry -> if (entry.name == name && entry.rev != files[name]?.rev) queueMetadataListed(Result.Ok(null)) }
    }

    /** Makes every lookup of [name] by name miss it, as a lagging name lookup does. */
    private fun FakeCloudStorage.nameLookupLags(name: String) {
        metadataHook = { path -> if (path.substringAfterLast('/') == name) queueMetadata(Result.Ok(null)) }
    }

    /**
     * g1, past its grace period, holds a base of a newer transport schema, met as copy A. A is then replaced by copy B, and
     * an automatic sync on a metered network leaves the base to a later network while its listing shows B: B is learned of
     * all the same. Once the listing and the name lookup both miss B, the record stays — B is found through its own
     * revision, A found absent is dropped — so a deletes nothing of g1 and every sync still asks for the update.
     */
    @Test
    fun aCopyTheListingShowsWhileTheNetworkHoldsItsBaseBackIsRecorded() = runTest {
        val cloud = FakeCloudStorage()
        val net = Net(mode = MeteredSyncMode.DELTAS_ONLY)
        val (a, b, g1) = twoDevicesInOneGeneration(cloud, net = net)
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()
        val (baseName, baseBytes) = SyncFiles.transportFile(
            TransportMeta(g1, TransportFileKind.BASE, checkNotNull(b.state(SYNC_STATE_KS_DEVICE_ID)), 1, now),
            "PRAGMA user_version = ${TransportSchema.VERSION + 1}",
        )
        val base = baseName.fileName
        cloud.put(base, baseBytes, rev = "copyA")
        cloud.answerOnlyTheCurrentCopy(base)
        now += KS_STALE_GENERATION_GRACE_MS + 60_000
        a.syncAsksForUpdate("sync 1")
        assertEquals(setOf("copyA"), revsOf(a, g1, base), "${trailingFull(a)}")

        cloud.put(base, baseBytes, rev = "copyB")
        net.set(METERED)
        now += 60_000
        val gated = a.repo.sync(SyncTrigger.AUTOMATIC)
        assertIs<Result.Err>(gated, "$gated")
        assertIs<SchemaVersionException>(gated.exception)
        assertEquals(setOf("copyA", "copyB"), revsOf(a, g1, base), "the copy listed is learned of while the base waits: ${trailingFull(a)}")

        net.set(NetworkCondition.UNRESTRICTED)
        cloud.omitFromListings(base)
        cloud.nameLookupLags(base)
        for (round in 3..4) {
            now += 60_000
            a.syncAsksForUpdate("sync $round")
            assertTrue(g1 in trailing(a), "sync $round: the record stays while copy B is there: ${trailing(a)}")
            assertEquals(setOf("copyB"), revsOf(a, g1, base), "sync $round: A, found absent, is dropped once B is found")
            assertTrue(deletedBy("a").none { TransportFileName.parse(it)?.generation == g1 }, "${deletedBy("a")}")
        }
    }

    /**
     * The newer file, met as copy A, is replaced by copy B, which the listing omits but the name lookup finds: B is
     * recorded and A, found absent, dropped. The next sync's name lookup lags too, and B, found through its own revision,
     * keeps the record — so a deletes nothing of g1 and the sync still asks for the update.
     */
    @Test
    fun aCopyFoundByNameIsRecordedInPlaceOfOneFoundAbsent() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1, newer) = leftGenerationMayGoWithANewerFile(cloud)
        cloud.answerOnlyTheCurrentCopy(newer)
        a.syncAsksForUpdate("sync 1")
        val copyA = cloud.files.getValue(newer).rev
        assertEquals(setOf(copyA), revsOf(a, g1, newer), "${trailingFull(a)}")

        cloud.put(newer, cloud.files.getValue(newer).bytes, rev = "copyB")
        cloud.omitFromListings(newer)
        now += 60_000
        a.syncAsksForUpdate("sync 2")
        assertEquals(setOf("copyB"), revsOf(a, g1, newer), "the copy the name finds replaces the one found absent: ${trailingFull(a)}")

        cloud.nameLookupLags(newer)
        now += 60_000
        a.syncAsksForUpdate("sync 3")
        assertEquals(ErrorKind.SCHEMA_VERSION, a.repo.lastSyncError.value)
        assertTrue(g1 in trailing(a), "the record stays while copy B is there: ${trailing(a)}")
        assertTrue(deletedBy("a").none { TransportFileName.parse(it)?.generation == g1 }, "${deletedBy("a")}")
    }

    /** A listing showing the newer file twice (two copies, as Google Drive can hold): both copies are recorded. */
    @Test
    fun everyCopyOfANewerSchemaFileTheListingShowsIsRecorded() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1, newer) = leftGenerationMayGoWithANewerFile(cloud)
        cloud.duplicateNames = true
        a.syncAsksForUpdate("sync 1")
        val rev = cloud.files.getValue(newer).rev
        assertEquals(setOf(rev, "$rev-dup"), revsOf(a, g1, newer), "${trailingFull(a)}")
    }

    /**
     * Two copies recorded, the listing omitting the file and its name lookup lagging: a lookup of the first copy that
     * fails is not the file gone — the record stays with both revisions, nothing dropped, and the update is asked for.
     */
    @Test
    fun aFailedLookupOfOneRecordedCopyKeepsTheRecordAndEveryRevision() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1, newer) = leftGenerationMayGoWithANewerFile(cloud)
        a.syncAsksForUpdate("sync 1")
        val current = cloud.files.getValue(newer).rev
        val met = trailingFull(a)
        val two = met.pending.mapValues { (_, names) -> names.mapValues { it.value.copy(revs = setOf("a-copy", current)) } }
        a.db.sync_stateQueries.upsert(SYNC_STATE_KS_TRAILING_RECEIVE, checkNotNull(TrailingReceiveRecord.encode(met.copy(pending = two))))
        check("a-copy" < current)

        cloud.omitFromListings(newer)
        cloud.nameLookupLags(newer)
        var failed = 0
        cloud.metadataListedHook = { entry ->
            if (entry.name == newer && entry.rev == "a-copy") {
                failed++
                cloud.queueMetadataListed(Result.Err(CloudStorageException("HTTP 503")))
            }
        }
        now += 60_000
        a.syncAsksForUpdate("the sync whose lookup of one copy fails")
        assertTrue(failed >= 1, "the first copy was looked up")
        assertTrue(g1 in trailing(a), "${trailing(a)}")
        assertEquals(setOf("a-copy", current), revsOf(a, g1, newer), "nothing dropped: ${trailingFull(a)}")
        assertTrue(deletedBy("a").none { TransportFileName.parse(it)?.generation == g1 }, "${deletedBy("a")}")
    }

    /**
     * On Google Drive, a left g1 holds a delta of a newer transport schema as copy A. Right after a's listing names A, A is
     * deleted and copy B of the same name and content created, so no listing shows B: the download by A's id gets a 404
     * and falls back by name to B, and both copies are recorded. From then on B is hidden from listings and name lookups
     * alike: the next sync still asks for the update — B is found by its own id, and A, found absent, is dropped — and,
     * with g1's files past their grace period by the server's clock, the record stays and a deletes nothing of g1.
     */
    @Test
    fun theCopyADownloadFallsBackToIsRecordedAndKeepsTheRecord() = slowTest {
        val drive = DriveEmulator()
        val a = driveDevice(drive, "a")
        val b = driveDevice(drive, "b")
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        val g1 = generationOf(drive)
        drive.files.remove(checkNotNull(drive.fileNamed(pointerName)).id)
        now += 60_000
        a.syncOk()
        assertTrue(g1 in trailing(a))

        val (newerName, bytes) = SyncFiles.transportFile(
            TransportMeta(g1, TransportFileKind.DELTA, "55555555-5555-4555-8555-555555555555", 1, now),
            "PRAGMA user_version = ${TransportSchema.VERSION + 1}",
        )
        val newer = newerName.fileName
        drive.files["idcopyA001"] = DriveEmulator.DriveFile("idcopyA001", newer, 1, bytes)
        var listed = false
        drive.dropResponseOf = { request ->
            if (request.kind == DriveEmulator.Kind.LIST && request.name == null && !listed) {
                listed = true
                drive.files.remove("idcopyA001")
                drive.files["idcopyB002"] = DriveEmulator.DriveFile("idcopyB002", newer, 1, bytes)
            }
            false
        }
        now += 60_000
        a.syncAsksForUpdate("sync 1")
        assertEquals(setOf("idcopyA001:1", "idcopyB002:1"), revsOf(a, g1, newer), "the listed copy and the one downloaded: ${trailingFull(a)}")

        drive.dropResponseOf = { false }
        drive.hideFromListings(newer, 1_000)
        now += 60_000
        a.syncAsksForUpdate("sync 2")
        assertEquals(setOf("idcopyB002:1"), revsOf(a, g1, newer), "A, found absent, is dropped once B is found: ${trailingFull(a)}")

        val g1Files = drive.files.values.filter { TransportFileName.parse(it.name)?.generation == g1 }.map { it.id }.toSet()
        // Every file is long past its grace period by the server's clock.
        drive.listingDate = "Sat, 01 Jan 2028 00:00:00 GMT"
        for (round in 3..4) {
            now += 60_000
            a.syncAsksForUpdate("sync $round")
            assertTrue(g1 in trailing(a), "sync $round: the record stays while copy B is there: ${trailing(a)}")
            assertTrue(drive.files.keys.containsAll(g1Files), "sync $round: nothing of g1 is deleted: ${drive.files.values.map { it.name }}")
        }
    }

    /**
     * On Google Drive, a left g1 holds an ordinary delta as copy A. Right after a's listing names A, A is deleted and copy
     * B of the same name and content created, so no listing shows B: the download by A's id gets a 404 and falls back by
     * name to B, whose contents then fail, and from then on B is hidden from listings and name lookups alike. B, found by
     * the fallback, is recorded and asked after by its id, so the delta is not taken as gone. The next sync — g1's files
     * past their grace period by the server's clock, no copy listed — keeps the record and g1's files while B is found;
     * once B is listed and downloads, it is merged.
     */
    @Test
    fun theCopyAFailedFallbackDownloadFoundKeepsTheDeltaUnseen() = slowTest {
        val drive = DriveEmulator()
        val (a, g1) = driveDeviceThatLeft(drive)
        val (lateName, bytes) = SyncFiles.transportFile(
            TransportMeta(g1, TransportFileKind.DELTA, "77777777-7777-4777-8777-777777777777", 1, now),
            feedRow("fLate"),
        )
        val late = lateName.fileName
        drive.files["idcopyA001"] = DriveEmulator.DriveFile("idcopyA001", late, 1, bytes)
        var listed = false
        drive.dropResponseOf = { request ->
            if (request.kind == DriveEmulator.Kind.LIST && request.name == null && !listed) {
                listed = true
                drive.files.remove("idcopyA001")
                drive.files["idcopyB002"] = DriveEmulator.DriveFile("idcopyB002", late, 1, bytes)
            }
            false
        }
        drive.failMediaOf = { id ->
            // B's contents fail, and from then on no listing or name lookup shows B.
            if (id == "idcopyB002") drive.hideIdFromListings("idcopyB002", 1_000)
            id == "idcopyB002"
        }
        now += 60_000
        a.syncOk()
        assertFalse(a.db.hasFeed("fLate"))
        assertFalse(late in trailing(a).getValue(g1), "not gone while copy B, which the fallback found, is there: ${trailingFull(a)}")
        assertTrue("idcopyB002:1" in knownOf(a, g1, late).orEmpty(), "B is recorded: ${trailingFull(a)}")

        drive.dropResponseOf = { false }
        drive.failMediaOf = { false }
        val g1Files = g1FilesOf(drive, g1)
        // Every file is long past its grace period by the server's clock.
        drive.listingDate = "Sat, 01 Jan 2028 00:00:00 GMT"
        now += 60_000
        a.syncOk()
        assertTrue(g1 in trailing(a), "the record stays while copy B is found: ${trailingFull(a)}")
        assertFalse(late in trailing(a).getValue(g1), "${trailingFull(a)}")
        assertEquals(setOf("idcopyB002:1"), knownOf(a, g1, late), "A, found absent, is dropped once B is found: ${trailingFull(a)}")
        assertTrue(drive.files.keys.containsAll(g1Files), "nothing of g1 is deleted: ${drive.files.values.map { it.name }}")

        drive.hideIdFromListings("idcopyB002", 0)
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fLate"), "copy B is merged once listed")
    }

    /**
     * Arms [drive] for a's next sync: right after its next full listing names copy A of [late], A is deleted and copy B
     * of the same name and contents ([bytes]) created, and the next listing or name query that would show B — the
     * download's fallback by name — leaves it out. The download by A's id gets a 404 and its fallback finds nothing, while
     * the failed download's lookup by name (`metadata`) finds B.
     */
    private fun DriveEmulator.replaceAAfterTheListingHidingBFromTheFallback(late: String, bytes: ByteArray) {
        var listed = false
        dropResponseOf = { request ->
            if (request.kind == DriveEmulator.Kind.LIST && request.name == null && !listed) {
                listed = true
                files.remove("idcopyA001")
                files["idcopyB002"] = DriveEmulator.DriveFile("idcopyB002", late, 1, bytes)
                hideFromListings(late, 1)
            }
            false
        }
    }

    /**
     * The review's interleaving, in the trailing receive: on Google Drive, a left g1 holds an ordinary delta as copy A.
     * Right after a's listing names A, A is deleted and copy B created, and the download's fallback by name misses B,
     * while the failed download's lookup by name finds it: the trailing receive fails transiently, the sync succeeds, and
     * B is recorded for the delta. The next sync — g1's files past their grace period by the server's clock, the delta
     * omitted from listings and name lookups — keeps the record and g1's files while B is found by its id; once B is
     * shown, it is merged.
     */
    @Test
    fun theCopyAFailedDownloadsNameLookupFoundKeepsTheDeltaUnseen() = slowTest {
        val drive = DriveEmulator()
        val (a, g1) = driveDeviceThatLeft(drive)
        val (lateName, bytes) = SyncFiles.transportFile(
            TransportMeta(g1, TransportFileKind.DELTA, "77777777-7777-4777-8777-777777777777", 1, now),
            feedRow("fLate"),
        )
        val late = lateName.fileName
        drive.files["idcopyA001"] = DriveEmulator.DriveFile("idcopyA001", late, 1, bytes)
        drive.replaceAAfterTheListingHidingBFromTheFallback(late, bytes)
        now += 60_000
        a.syncOk()
        assertFalse(a.db.hasFeed("fLate"))
        assertFalse(late in trailing(a).getValue(g1), "not gone while copy B, which the lookup found, is there: ${trailingFull(a)}")
        assertTrue("idcopyB002:1" in knownOf(a, g1, late).orEmpty(), "B is recorded: ${trailingFull(a)}")

        drive.dropResponseOf = { false }
        drive.hideFromListings(late, 1_000)
        val g1Files = g1FilesOf(drive, g1)
        // Every file is long past its grace period by the server's clock.
        drive.listingDate = "Sat, 01 Jan 2028 00:00:00 GMT"
        now += 60_000
        a.syncOk()
        assertTrue(g1 in trailing(a), "the record stays while copy B is found: ${trailingFull(a)}")
        assertFalse(late in trailing(a).getValue(g1), "${trailingFull(a)}")
        assertEquals(setOf("idcopyB002:1"), knownOf(a, g1, late), "A, found absent, is dropped once B is found: ${trailingFull(a)}")
        assertTrue(drive.files.keys.containsAll(g1Files), "nothing of g1 is deleted: ${drive.files.values.map { it.name }}")

        drive.hideFromListings(late, 0)
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fLate"), "copy B is merged once listed")
    }

    /**
     * As [theCopyAFailedDownloadsNameLookupFoundKeepsTheDeltaUnseen], in a's receive before leaving its own g1 (no
     * pointer), with every `ks_departure_copies` write holding B's revision failing (a local DB failure; the listing's A,
     * recorded before any download, is written): the sync fails with that failure — not as a cloud storage failure — a
     * stays in g1, and nothing is merged or recorded as seen.
     */
    @Test
    fun aFailureToRecordTheCopyAFailedDownloadsNameLookupFoundIsALocalFailure() = slowTest {
        val drive = DriveEmulator()
        val a = driveDevice(drive, "a")
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val g1 = generationOf(drive)
        val (lateName, bytes) = SyncFiles.transportFile(
            TransportMeta(g1, TransportFileKind.DELTA, "77777777-7777-4777-8777-777777777777", 1, now),
            feedRow("fLate"),
        )
        val late = lateName.fileName
        drive.files["idcopyA001"] = DriveEmulator.DriveFile("idcopyA001", late, 1, bytes)
        drive.files.remove(checkNotNull(drive.fileNamed(pointerName)).id)
        drive.replaceAAfterTheListingHidingBFromTheFallback(late, bytes)
        for (event in listOf("INSERT", "UPDATE")) {
            a.driver.execute(
                null,
                "CREATE TRIGGER fail_departure_$event BEFORE $event ON sync_state WHEN NEW.key = '$SYNC_STATE_KS_DEPARTURE_COPIES' " +
                    "AND NEW.value LIKE '%idcopyB002%' " +
                    "BEGIN SELECT RAISE(ABORT, 'record failed'); END",
                0,
            )
        }
        now += 60_000
        val failure = assertFails { a.repo.sync() }
        assertFalse(failure is CloudStorageException, "$failure")
        assertTrue(failure.message.orEmpty().contains("record failed"), "$failure")
        assertEquals(g1, a.state(SYNC_STATE_KS_GENERATION), "a has not left g1")
        assertNull(trailing(a)[g1], "${trailing(a)}")
        assertEquals(setOf("idcopyA001:1"), departureCopiesOf(a, g1, late), "the listing's A alone is recorded")
        assertFalse(a.db.hasFeed("fLate"))
    }

    /**
     * On Google Drive, a left g1 holds an ordinary delta as copy A. Right after a's listing names A, A is deleted and copy
     * B of the same name and content created: the download by A's id gets a 404 and falls back by name to B, and the
     * request for B's contents cancels the sync and answers 500, so the transient retry's wait unwinds with the
     * cancellation after the fallback found B. B is recorded all the same. The next sync — B hidden from listings and name
     * lookups, g1's files past their grace period by the server's clock — keeps the record and g1's files while B is found
     * by its id; once B is shown again, it is merged.
     */
    @Test
    fun theCopyACancelledFallbackDownloadFoundKeepsTheDeltaUnseen() = slowTest {
        val drive = DriveEmulator()
        val (a, g1) = driveDeviceThatLeft(drive)
        val (lateName, bytes) = SyncFiles.transportFile(
            TransportMeta(g1, TransportFileKind.DELTA, "77777777-7777-4777-8777-777777777777", 1, now),
            feedRow("fLate"),
        )
        val late = lateName.fileName
        drive.files["idcopyA001"] = DriveEmulator.DriveFile("idcopyA001", late, 1, bytes)
        var listed = false
        drive.dropResponseOf = { request ->
            if (request.kind == DriveEmulator.Kind.LIST && request.name == null && !listed) {
                listed = true
                drive.files.remove("idcopyA001")
                drive.files["idcopyB002"] = DriveEmulator.DriveFile("idcopyB002", late, 1, bytes)
            }
            false
        }
        lateinit var sync: Job
        drive.failMediaOf = { id ->
            // B's contents are asked for: the sync is cancelled, and the 500 sends the download into its retry's wait.
            if (id == "idcopyB002") sync.cancel()
            id == "idcopyB002"
        }
        now += 60_000
        sync = launch { a.repo.sync() }
        sync.join()
        assertTrue(sync.isCancelled, "the sync was cancelled")
        assertFalse(a.db.hasFeed("fLate"))
        assertFalse(late in trailing(a).getValue(g1), "${trailingFull(a)}")
        assertTrue("idcopyB002:1" in knownOf(a, g1, late).orEmpty(), "B, which the fallback found before the cancellation, is recorded: ${trailingFull(a)}")

        drive.dropResponseOf = { false }
        drive.failMediaOf = { false }
        drive.hideIdFromListings("idcopyB002", 1_000)
        val g1Files = g1FilesOf(drive, g1)
        // Every file is long past its grace period by the server's clock.
        drive.listingDate = "Sat, 01 Jan 2028 00:00:00 GMT"
        now += 60_000
        a.syncOk()
        assertTrue(g1 in trailing(a), "the record stays while copy B is found: ${trailingFull(a)}")
        assertFalse(late in trailing(a).getValue(g1), "${trailingFull(a)}")
        assertEquals(setOf("idcopyB002:1"), knownOf(a, g1, late), "A, found absent, is dropped once B is found: ${trailingFull(a)}")
        assertTrue(drive.files.keys.containsAll(g1Files), "nothing of g1 is deleted: ${drive.files.values.map { it.name }}")

        drive.hideIdFromListings("idcopyB002", 0)
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fLate"), "copy B is merged once listed")
    }

    /**
     * On Google Drive, a left g1 holds an ordinary delta as copy A. Right after a's listing names A, A is deleted and copy
     * B of the same name and content created: the download by A's id falls back by name to B. When B's contents are asked
     * for, B is already in the trailing record — the state a process killed during the transfer leaves, with no unwind to
     * record anything. Past g1's grace period by the server's clock, with A gone and B hidden from listings and name
     * lookups, a sync keeps the record and g1's files while B is found by its id; once B is shown, it is merged.
     */
    @Test
    fun theCopyAFallbackFoundIsRecordedBeforeItsContentsAreRequested() = slowTest {
        val drive = DriveEmulator()
        val (a, g1) = driveDeviceThatLeft(drive)
        val (lateName, bytes) = SyncFiles.transportFile(
            TransportMeta(g1, TransportFileKind.DELTA, "77777777-7777-4777-8777-777777777777", 1, now),
            feedRow("fLate"),
        )
        val late = lateName.fileName
        drive.files["idcopyA001"] = DriveEmulator.DriveFile("idcopyA001", late, 1, bytes)
        var listed = false
        drive.dropResponseOf = { request ->
            if (request.kind == DriveEmulator.Kind.LIST && request.name == null && !listed) {
                listed = true
                drive.files.remove("idcopyA001")
                drive.files["idcopyB002"] = DriveEmulator.DriveFile("idcopyB002", late, 1, bytes)
            }
            false
        }
        var atTransfer: Set<String>? = null
        var asked = false
        drive.failMediaOf = { id ->
            if (id == "idcopyB002" && !asked) {
                asked = true
                atTransfer = knownOf(a, g1, late)
            }
            id == "idcopyB002"
        }
        now += 60_000
        a.syncOk()
        assertTrue(asked, "B's contents were asked for")
        assertTrue("idcopyB002:1" in atTransfer.orEmpty(), "B is in the trailing record before its contents are asked for: $atTransfer")

        drive.dropResponseOf = { false }
        drive.failMediaOf = { false }
        drive.hideIdFromListings("idcopyB002", 1_000)
        val g1Files = g1FilesOf(drive, g1)
        // Every file is long past its grace period by the server's clock.
        drive.listingDate = "Sat, 01 Jan 2028 00:00:00 GMT"
        now += 60_000
        a.syncOk()
        assertTrue(g1 in trailing(a), "the record stays while copy B is found: ${trailingFull(a)}")
        assertFalse(late in trailing(a).getValue(g1), "${trailingFull(a)}")
        assertTrue(drive.files.keys.containsAll(g1Files), "nothing of g1 is deleted: ${drive.files.values.map { it.name }}")

        drive.hideIdFromListings("idcopyB002", 0)
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fLate"), "copy B is merged once listed")
    }

    /**
     * A sync that meets the newer file through its cached copy (no download) while the listing entry names another
     * revision records that revision beside the one recorded before, rather than in its place; the file is downloaded
     * once.
     */
    @Test
    fun aCacheHitKeepsTheRevisionsRecordedBefore() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1, newer) = leftGenerationWithANewerFile(cloud)
        var downloads = 0
        cloud.downloadHook = { name -> if (name == newer) downloads++ }
        now += 60_000
        a.syncAsksForUpdate("sync 1")
        val copyA = cloud.files.getValue(newer).rev
        assertEquals(setOf(copyA), revsOf(a, g1, newer))

        val f = cloud.files.getValue(newer)
        cloud.files[newer] = FakeCloudStorage.StoredFile(f.bytes, "copyB", f.visibleFromListing, f.modifiedAt, f.id)
        now += 60_000
        a.syncAsksForUpdate("sync 2")
        assertEquals(setOf(copyA, "copyB"), revsOf(a, g1, newer), "${trailingFull(a)}")
        assertEquals(1, downloads, "the second sync used the cached copy")
    }

    /** The names in [d]'s download cache. */
    private fun cachedNames(d: SyncDevice): Set<String> = File(d.tempDir, "ks-cache").list().orEmpty().toSet()

    /** How many times [drive] served the contents of a file named [name]. */
    private fun DriveEmulator.contentDownloads(name: String): Int = requests.count { request ->
        request.url.parameters["alt"] == "media" && request.url.encodedPath.startsWith("/drive/v3/files/") &&
            files[request.url.encodedPath.removePrefix("/drive/v3/files/")]?.name.let { it == null || it == name }
    }

    /**
     * On Google Drive, a left g1 holds a delta of a newer transport schema as copy A. Right after a's listing names A, A is
     * deleted and copy B created, so the download by A's id falls back by name to B — and the process stops once B is
     * cached, before the file is recorded as awaiting an update (A, listed, is already recorded as a copy learned of).
     * Copy C is then created and B hidden from listings and name lookups alike: the next sync meets the file through its
     * cached copy (no download), whose revision, B, is recorded beside C's and A's. Once C is deleted and g1's files may go, B — found by its own id — keeps the record and g1's
     * files, and the cached copy and its revision go once no listing shows the name.
     */
    @Test
    fun aCachedNewerSchemaCopyRecordsTheCopyItWasDownloadedAs() = slowTest {
        val drive = DriveEmulator()
        val a = driveDevice(drive, "a")
        val b = driveDevice(drive, "b")
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        val g1 = generationOf(drive)
        drive.files.remove(checkNotNull(drive.fileNamed(pointerName)).id)
        now += 60_000
        a.syncOk()
        assertTrue(g1 in trailing(a))

        val (newerName, bytes) = SyncFiles.transportFile(
            TransportMeta(g1, TransportFileKind.DELTA, "55555555-5555-4555-8555-555555555555", 1, now),
            "PRAGMA user_version = ${TransportSchema.VERSION + 1}",
        )
        val newer = newerName.fileName
        drive.files["idcopyA001"] = DriveEmulator.DriveFile("idcopyA001", newer, 1, bytes)
        var listed = false
        drive.dropResponseOf = { request ->
            if (request.kind == DriveEmulator.Kind.LIST && request.name == null && !listed) {
                listed = true
                drive.files.remove("idcopyA001")
                drive.files["idcopyB002"] = DriveEmulator.DriveFile("idcopyB002", newer, 1, bytes)
            }
            false
        }
        var stopped = false
        a.repo.testHook = { point, name ->
            if (point == SyncHookPoint.BEFORE_TRAILING_PENDING && name == newer) {
                stopped = true
                throw SimulatedStop()
            }
        }
        now += 60_000
        assertFailsWith<SimulatedStop> { a.repo.sync() }
        assertTrue(stopped, "the process stopped before recording the file")
        assertNull(revsOf(a, g1, newer), "nothing recorded before the stop: ${trailingFull(a)}")
        assertEquals(setOf(newer, "$newer.rev"), cachedNames(a), "the copy is cached with the revision it was downloaded as")
        val downloads = drive.contentDownloads(newer)

        a.restart()
        drive.dropResponseOf = { false }
        drive.files["idcopyC003"] = DriveEmulator.DriveFile("idcopyC003", newer, 1, bytes)
        drive.hideIdFromListings("idcopyB002", 1_000)
        now += 60_000
        a.syncAsksForUpdate("sync 2")
        assertEquals(downloads, drive.contentDownloads(newer), "sync 2 used the cached copy")
        assertEquals(
            setOf("idcopyA001:1", "idcopyB002:1", "idcopyC003:1"),
            revsOf(a, g1, newer),
            "the cached copy's revision beside the listed ones: ${trailingFull(a)}",
        )

        drive.files.remove("idcopyC003")
        val g1Files = drive.files.values.filter { TransportFileName.parse(it.name)?.generation == g1 }.map { it.id }.toSet()
        // Every file is long past its grace period by the server's clock.
        drive.listingDate = "Sat, 01 Jan 2028 00:00:00 GMT"
        now += 60_000
        a.syncAsksForUpdate("sync 3")
        assertTrue(g1 in trailing(a), "the record stays while copy B is there: ${trailing(a)}")
        assertTrue(drive.files.keys.containsAll(g1Files), "nothing of g1 is deleted: ${drive.files.values.map { it.name }}")
        assertTrue(cachedNames(a).none { it.startsWith(newer) }, "the copy and its revision go once no listing shows the name: ${cachedNames(a)}")
    }

    /**
     * On Google Drive, a left g1 holds a delta of a newer transport schema as copy A. Right after a's listing names A, A is
     * deleted and copy B created, so the download by A's id falls back by name to B — and the process stops once B is
     * cached, before the file is recorded as awaiting an update. B's revision is in the trailing record all the same, from
     * the moment the download returned. The next sync, with g1's files past their grace period by the server's clock and
     * no listing showing the name (B hidden by id), prunes the cached copy, yet the record and g1's files stay while B is
     * found by its id; once B is listed again, it is recorded as awaiting an update with B's revision.
     */
    @Test
    fun aStopBeforeRecordingAFallbackCopyAsPendingLosesNothingWhenTheCacheIsPruned() = slowTest {
        val drive = DriveEmulator()
        val (a, g1) = driveDeviceThatLeft(drive)
        val (newerName, bytes) = SyncFiles.transportFile(
            TransportMeta(g1, TransportFileKind.DELTA, "55555555-5555-4555-8555-555555555555", 1, now),
            "PRAGMA user_version = ${TransportSchema.VERSION + 1}",
        )
        val newer = newerName.fileName
        drive.files["idcopyA001"] = DriveEmulator.DriveFile("idcopyA001", newer, 1, bytes)
        var listed = false
        drive.dropResponseOf = { request ->
            if (request.kind == DriveEmulator.Kind.LIST && request.name == null && !listed) {
                listed = true
                drive.files.remove("idcopyA001")
                drive.files["idcopyB002"] = DriveEmulator.DriveFile("idcopyB002", newer, 1, bytes)
            }
            false
        }
        a.repo.testHook = { point, name ->
            if (point == SyncHookPoint.BEFORE_TRAILING_PENDING && name == newer) throw SimulatedStop()
        }
        now += 60_000
        assertFailsWith<SimulatedStop> { a.repo.sync() }
        assertNull(revsOf(a, g1, newer), "not recorded as awaiting an update before the stop: ${trailingFull(a)}")
        assertTrue("idcopyB002:1" in knownOf(a, g1, newer).orEmpty(), "B, which the fallback reached, is recorded: ${trailingFull(a)}")
        assertEquals(setOf(newer, "$newer.rev"), cachedNames(a), "the copy is cached with the revision it was downloaded as")

        a.restart()
        drive.dropResponseOf = { false }
        drive.hideIdFromListings("idcopyB002", 1_000)
        val g1Files = g1FilesOf(drive, g1)
        // Every file is long past its grace period by the server's clock.
        drive.listingDate = "Sat, 01 Jan 2028 00:00:00 GMT"
        now += 60_000
        a.syncOk()
        assertTrue(cachedNames(a).none { it.startsWith(newer) }, "no listing shows the name, so the copy is pruned: ${cachedNames(a)}")
        assertTrue(g1 in trailing(a), "the record stays while copy B is found: ${trailingFull(a)}")
        assertEquals(setOf("idcopyB002:1"), knownOf(a, g1, newer), "A, found absent, is dropped: ${trailingFull(a)}")
        assertTrue(drive.files.keys.containsAll(g1Files), "nothing of g1 is deleted: ${drive.files.values.map { it.name }}")

        drive.hideIdFromListings("idcopyB002", 0)
        now += 60_000
        a.syncAsksForUpdate("once B is listed again")
        assertEquals(setOf("idcopyB002:1"), revsOf(a, g1, newer), "${trailingFull(a)}")
        assertNull(knownOf(a, g1, newer), "moved to the pending revisions: ${trailingFull(a)}")
    }

    /**
     * The process stops right after a newer-schema delta of the left generation is cached and unpacked, before the
     * revision it was downloaded as is kept beside it. The next sync does not take that copy from the cache: it downloads
     * the file again, records its revision and asks for the update — and the sync after reuses the copy.
     */
    @Test
    fun aCachedNewerSchemaCopyWithoutItsRevisionIsDownloadedAgain() = runTest {
        val cloud = FakeCloudStorage()
        val (a, g1, newer) = leftGenerationWithANewerFile(cloud)
        var downloads = 0
        cloud.downloadHook = { name -> if (name == newer) downloads++ }
        var stopped = false
        a.repo.testHook = { point, name ->
            if (point == SyncHookPoint.AFTER_UNPACK && name == newer && !stopped) {
                stopped = true
                throw SimulatedStop()
            }
        }
        now += 60_000
        assertFailsWith<SimulatedStop> { a.repo.sync() }
        assertTrue(stopped)
        assertNull(revsOf(a, g1, newer), "nothing recorded before the stop: ${trailingFull(a)}")
        assertEquals(setOf(newer), cachedNames(a), "the copy is cached, with no revision beside it")

        a.restart()
        now += 60_000
        a.syncAsksForUpdate("sync 2")
        assertEquals(2, downloads, "the copy with no revision beside it was downloaded again")
        assertEquals(setOf(cloud.files.getValue(newer).rev), revsOf(a, g1, newer), "${trailingFull(a)}")

        now += 60_000
        a.syncAsksForUpdate("sync 3")
        assertEquals(2, downloads, "sync 3 reused the cached copy")
    }

    // ---- Deletion and the end of the record ----

    /**
     * g1 is past its grace period while a still receives from it, and the download of an unseen delta fails: a's own
     * deletion leaves g1's files alone in that sync. The next sync receives the delta and places a receipt naming it —
     * the one a's leaving placed does not — which dates g1's retirement anew, so the record stays until that receipt is
     * past the grace period too; the sync that ends it keeps g1's files, and the one after deletes them.
     */
    @Test
    fun aLeftGenerationIsNotDeletedByThisDeviceWhileItStillReceivesFromIt() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()
        val late = cloud.plantNextDeltaOf(b, g1, feedRow("fbLate"))

        now += KS_STALE_GENERATION_GRACE_MS + 60_000
        cloud.downloadHook = { name -> if (name == late) cloud.queueDownload(Result.Err(CloudStorageException("HTTP 503"))) }
        a.syncOk()
        assertTrue(late in cloud.names(), "not deleted while unseen")
        assertTrue(deletedBy("a").none { TransportFileName.parse(it)?.generation == g1 }, "${deletedBy("a")}")
        assertTrue(g1 in trailing(a))

        cloud.downloadHook = null
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fbLate"))
        assertTrue(receiptsNaming(cloud, g1, late), "a's receipt names the late delta: ${cloud.names()}")
        assertTrue(g1 in trailing(a), "the receipt naming the late delta is new: g1's files may not go yet")

        now += KS_STALE_GENERATION_GRACE_MS + 60_000
        a.syncOk()
        assertNull(trailing(a)[g1], "the record ends once g1's files may go and nothing listed is unseen")
        assertTrue(transportsOf(cloud, g1).isNotEmpty(), "the sync that ended it still kept g1's files")

        now += 60_000
        a.syncOk()
        assertTrue(transportsOf(cloud, g1).isEmpty(), "deleted by the sync after: ${transportsOf(cloud, g1)}")
        val c = device("c", cloud)
        c.syncOk()
        assertTrue(c.db.hasFeed("fbLate"))
    }

    /**
     * The receipt lets a left generation's files go, so it waits until all that was received from there is sent on: not
     * after a send that left rows behind because a body kept changing under it.
     */
    @Test
    fun noReceiptIsPlacedWhileASendLeavesRowsUnsent() = runTest {
        val cloud = FakeCloudStorage()
        val (a, b, g1) = twoDevicesInOneGeneration(cloud)
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()
        val stop = a.keepChangingABody("fa")
        val late = cloud.plantNextDeltaOf(b, g1, feedRow("fbLate"))

        now += KS_STALE_GENERATION_GRACE_MS + 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fbLate") && a.outbox().isNotEmpty())
        assertFalse(receiptsNaming(cloud, g1, late), "what the late delta held is not sent on: ${cloud.names()}")

        stop()
        now += 60_000
        a.syncOk()
        assertTrue(a.outbox().isEmpty())
        assertTrue(receiptsNaming(cloud, g1, late), "sent on: ${cloud.names()}")
    }

    /** Within the grace period the record stays even with nothing left to receive. */
    @Test
    fun theRecordStaysWhileTheLeftGenerationsFilesMayNotGo() = runTest {
        val cloud = FakeCloudStorage()
        val (a, _, g1) = twoDevicesInOneGeneration(cloud)
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()
        now += KS_STALE_GENERATION_GRACE_MS / 2
        a.syncOk()
        assertTrue(g1 in trailing(a))
    }

    // ---- The network ----

    /**
     * On a metered network ("changes only"), a delta of the left generation is received, but a base is not downloaded:
     * nothing of that generation is merged or recorded in that sync, the sync still completes, and an unrestricted
     * network's sync receives both.
     */
    @Test
    fun aMeteredNetworkReceivesDeltasButLeavesABaseOfTheLeftGenerationForLater() = runTest {
        val cloud = FakeCloudStorage()
        val net = Net(mode = MeteredSyncMode.DELTAS_ONLY)
        val (a, b, g1) = twoDevicesInOneGeneration(cloud, net = net)
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()

        net.set(METERED)
        val delta = cloud.plantNextDeltaOf(b, g1, feedRow("fbDelta"))
        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))
        assertTrue(a.db.hasFeed("fbDelta"), "a delta is received on a metered network")
        assertTrue(delta in trailing(a).getValue(g1))

        val bDevice = checkNotNull(b.state(SYNC_STATE_KS_DEVICE_ID))
        val base = cloud.plantBase(g1, bDevice, mapOf(bDevice to 10L), feedRow("fbBase")).fileName
        val before = trailing(a)
        val receives = a.repo.completedReceives.value.count
        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))
        assertFalse(a.db.hasFeed("fbBase"), "the base waits for an unrestricted network")
        assertEquals(before, trailing(a), "nothing recorded")
        assertEquals(receives, a.repo.completedReceives.value.count, "the base is still to receive")

        net.set(NetworkCondition.UNRESTRICTED)
        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))
        assertTrue(a.db.hasFeed("fbBase"))
        assertTrue(base in trailing(a).getValue(g1))
        assertEquals(receives + 1, a.repo.completedReceives.value.count)
    }

    /**
     * On a metered network ("changes only"), with an unseen base and an unseen delta of the left generation listed
     * together — past the generation's grace period — the delta is merged and recorded while the base is neither
     * downloaded nor recorded, and the record stays. An unrestricted sync then merges the base and places a receipt
     * naming it, which dates g1's retirement anew; the record ends once that receipt is past the grace period.
     */
    @Test
    fun aMeteredNetworkReceivesTheDeltasListedWithAnUnseenBase() = runTest {
        val cloud = FakeCloudStorage()
        val net = Net(mode = MeteredSyncMode.DELTAS_ONLY)
        val (a, b, g1) = twoDevicesInOneGeneration(cloud, net = net)
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()

        val bDevice = checkNotNull(b.state(SYNC_STATE_KS_DEVICE_ID))
        val base = cloud.plantBase(g1, bDevice, mapOf(bDevice to 10L), feedRow("fbBase")).fileName
        val delta = cloud.plantNextDeltaOf(b, g1, feedRow("fbDelta"))
        val downloaded = mutableListOf<String>()
        cloud.downloadHook = { name -> downloaded += name }
        net.set(METERED)
        now += KS_STALE_GENERATION_GRACE_MS + 60_000
        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))
        assertTrue(a.db.hasFeed("fbDelta"), "the delta is received on a metered network")
        assertTrue(delta in trailing(a).getValue(g1), "${trailing(a)}")
        assertFalse(base in downloaded, "the base is not downloaded: $downloaded")
        assertFalse(a.db.hasFeed("fbBase"))
        assertFalse(base in trailing(a).getValue(g1), "the base stays unseen, and the record with it: ${trailing(a)}")

        net.set(NetworkCondition.UNRESTRICTED)
        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))
        assertTrue(a.db.hasFeed("fbBase"), "the base is merged on an unrestricted network")
        assertTrue(receiptsNaming(cloud, g1, base), "a's receipt names the base: ${cloud.names()}")
        assertTrue(g1 in trailing(a), "the receipt naming the base is new: g1's files may not go yet")

        now += KS_STALE_GENERATION_GRACE_MS + 60_000
        assertIs<Result.Ok<Unit>>(a.repo.sync(SyncTrigger.AUTOMATIC))
        assertNull(trailing(a)[g1], "the record ends once every listed file is seen and the files may go")
    }

    // ---- Joining and disconnecting ----

    /** A device joining a generation its record names stops receiving from it that way: the ordinary receive takes over. */
    @Test
    fun joiningARecordedGenerationEndsItsRecord() = runTest {
        val cloud = FakeCloudStorage()
        val (_, _, g1) = twoDevicesInOneGeneration(cloud)
        val c = device("c", cloud)
        c.db.sync_stateQueries.upsert(SYNC_STATE_KS_TRAILING_RECEIVE, checkNotNull(TrailingReceiveRecord.encode(TrailingReceiveRecord.Record(mapOf(g1 to emptySet()), emptyMap()))))
        c.syncOk()
        assertEquals(g1, c.generation())
        assertNull(c.state(SYNC_STATE_KS_TRAILING_RECEIVE))
    }

    @Test
    fun disconnectingDropsTheRecord() = runTest {
        val cloud = FakeCloudStorage()
        val (a, _, g1) = twoDevicesInOneGeneration(cloud)
        cloud.files.remove(pointerName)
        now += 60_000
        a.syncOk()
        assertTrue(g1 in trailing(a))
        a.repo.clearSyncFailureState()
        assertNull(a.state(SYNC_STATE_KS_TRAILING_RECEIVE))
    }

    // ---- The ordinary receive records the copies of every file of the current generation it has not merged ----

    /** [d]'s departure copies, of whichever generation they name. */
    private fun departureOf(d: SyncDevice): TrailingReceiveRecord.DepartureCopies? =
        TrailingReceiveRecord.decodeDepartureCopies(d.state(SYNC_STATE_KS_DEPARTURE_COPIES))

    /** The names in [d]'s `sync_applied`. */
    private fun appliedOf(d: SyncDevice): Set<String> = d.db.sync_bookkeepingQueries.appliedAll().executeAsList().toSet()

    /** The transport file names [cloud] holds that it did not hold as [before]. */
    private fun FakeCloudStorage.newSince(before: Set<String>): Set<String> = transportNames().map { it.fileName }.toSet() - before

    /** A transport name of a delta of [generation] that no cloud holds, for a record to name. */
    private fun absentDelta(generation: String, seq: Long): String =
        TransportFileName(generation, TransportFileKind.DELTA, "66666666-6666-4666-8666-666666666666", seq, now, "0123456789ab").fileName

    /**
     * The known issue's case (4), on Google Drive: a's own g1 holds a delta X of another device that a has never left, so
     * its departure copies hold nothing of X. a's ordinary receive lists X as copy B, and B's download fails, so that
     * sync fails with X unmerged — B is recorded all the same. Then g1's pointer is removed, and a leaves g1 after
     * receiving from it: that receive's listing shows only copy A, deleted right after it, while listings and name lookups
     * miss B. A's download fails and its fallback by name finds nothing — but B, recorded by the ordinary receive, is
     * found by its id, so X is not taken as gone: the sync fails and a stays in g1. Once B is shown, it is merged and a
     * leaves g1.
     */
    @Test
    fun aCopyAFailedOrdinaryDownloadListedIsAskedAfterByTheReceiveBeforeLeaving() = slowTest {
        val drive = DriveEmulator()
        val a = driveDevice(drive, "a")
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val g1 = generationOf(drive)
        assertNull(departureOf(a), "nothing recorded while every listed file is merged")

        val (xName, bytes) = SyncFiles.transportFile(
            TransportMeta(g1, TransportFileKind.DELTA, "77777777-7777-4777-8777-777777777777", 1, now),
            feedRow("fX"),
        )
        val x = xName.fileName
        drive.files["idcopyB002"] = DriveEmulator.DriveFile("idcopyB002", x, 1, bytes)
        drive.failMediaOf = { id -> id == "idcopyB002" }
        now += 60_000
        val failed = a.repo.sync()
        assertIs<Result.Err>(failed, "$failed")
        assertIs<CloudStorageException>(failed.exception)
        assertFalse(a.db.hasFeed("fX"))
        assertEquals(setOf("idcopyB002:1"), departureCopiesOf(a, g1, x), "the ordinary receive recorded B: ${departureOf(a)}")

        // The pointer is gone; the receive before leaving lists only A, deleted right after that listing, while B is
        // hidden from listings and, with X's name, from name lookups.
        drive.failMediaOf = { false }
        drive.files["idcopyA001"] = DriveEmulator.DriveFile("idcopyA001", x, 1, bytes)
        drive.hideIdFromListings("idcopyB002", 1_000)
        drive.files.remove(checkNotNull(drive.fileNamed(pointerName)).id)
        var listingsInG1 = 0
        drive.dropResponseOf = { request ->
            if (request.kind == DriveEmulator.Kind.LIST && request.name == null && a.state(SYNC_STATE_KS_GENERATION) == g1) {
                if (++listingsInG1 == 1) {
                    drive.files.remove("idcopyA001")
                    drive.hideFromListings(x, 1_000)
                }
            }
            false
        }
        now += 60_000
        val leaving = a.repo.sync()
        assertIs<Result.Err>(leaving, "not taken as gone while B, recorded by the ordinary receive, is there: $leaving")
        assertIs<CloudStorageException>(leaving.exception)
        assertEquals(1, listingsInG1, "the receive before leaving listed g1")
        assertEquals(g1, a.generation(), "a has not left g1")
        assertNull(trailing(a)[g1], "${trailing(a)}")
        assertFalse(a.db.hasFeed("fX"))

        drive.dropResponseOf = { false }
        drive.hideFromListings(x, 0)
        drive.hideIdFromListings("idcopyB002", 0)
        now += 60_000
        a.syncOk()
        assertTrue(a.db.hasFeed("fX"), "copy B is merged")
        assertNotEquals(g1, a.generation(), "a left g1")
    }

    /**
     * b sends a delta D into the generation a is in. a's next sync records D's listing entry before D is downloaded, and
     * once D is merged its receive's prune drops it from the record. In the same sync a sends a delta large enough to meet
     * the compaction threshold and compacts, folding D and the bases it downloads, all merged: none of them is recorded.
     * Returns a, the generation, D, a's large delta and the copies recorded for D at each download of it.
     */
    private suspend fun TestScope.aCompactionAfterReceivingADelta(cloud: FakeCloudStorage): CompactedAfterReceiving {
        val (a, b, g) = twoDevicesInOneGeneration(cloud)
        val before = cloud.transportNames().map { it.fileName }.toSet()
        b.db.insertFeed("fb2", now = 3)
        b.syncOk()
        val d = cloud.newSince(before).single()
        val filler = buildString { val r = java.util.Random(1); repeat(200_000) { append("0123456789abcdef"[r.nextInt(16)]) } }
        a.driver.execute(
            null,
            "INSERT INTO feeds (id, url, title, updated_at, created_at, sort_order) VALUES ('fBig', 'https://fBig', '$filler', 1, 1, 0)",
            0,
        )
        val recordedAtDownload = mutableListOf<Set<String>?>()
        cloud.downloadHook = { name -> if (name == d) recordedAtDownload += departureCopiesOf(a, g, d) }
        val beforeA = cloud.transportNames().map { it.fileName }.toSet()
        now += 60_000
        a.syncOk()
        cloud.downloadHook = null
        val sentByA = cloud.newSince(beforeA)
        val big = sentByA.single { TransportFileName.parse(it)?.kind == TransportFileKind.DELTA }
        assertTrue(sentByA.any { TransportFileName.parse(it)?.kind == TransportFileKind.BASE }, "a compacted: $sentByA")
        assertTrue(a.db.hasFeed("fb2"))
        return CompactedAfterReceiving(a, g, d, big, recordedAtDownload)
    }

    /** What [aCompactionAfterReceivingADelta] sets up. */
    private class CompactedAfterReceiving(
        val a: SyncDevice,
        val g: String,
        val d: String,
        val big: String,
        val recordedAtDownload: List<Set<String>?>,
    )

    @Test
    fun theOrdinaryReceiveRecordsAnUnmergedDeltaBeforeDownloadingItAndDropsItOnceMerged() = runTest {
        val cloud = FakeCloudStorage()
        val setup = aCompactionAfterReceivingADelta(cloud)
        val (a, g, d) = Triple(setup.a, setup.g, setup.d)
        assertEquals(listOf(setOf(cloud.files.getValue(d).rev)), setup.recordedAtDownload, "recorded before the receive's download")
        assertTrue(d in appliedOf(a))
        val departure = checkNotNull(departureOf(a))
        assertEquals(g, departure.generation)
        assertEquals(emptyMap(), departure.copies, "compaction records no merged file: $departure")
        assertEquals(emptyMap(), departure.pending)
    }

    /**
     * c joins a's generation after a's compaction ([aCompactionAfterReceivingADelta]): its joining receive records every
     * listed delta before any download — none is merged yet — and fetches the base, which covers D and a's large delta,
     * so it never downloads either. Their names are then dropped from the record: covered by the base c merged.
     */
    @Test
    fun aDeltaCoveredByAMergedBaseLeavesTheRecord() = runTest {
        val cloud = FakeCloudStorage()
        val setup = aCompactionAfterReceivingADelta(cloud)
        val (g, d, big) = Triple(setup.g, setup.d, setup.big)
        val c = device("c", cloud)
        val downloaded = mutableListOf<String>()
        var recordedAtFirstDownload: TrailingReceiveRecord.DepartureCopies? = null
        cloud.downloadHook = { name ->
            if (TransportFileName.parse(name) != null) {
                if (downloaded.isEmpty()) recordedAtFirstDownload = departureOf(c)
                downloaded += name
            }
        }
        now += 60_000
        c.syncOk()
        cloud.downloadHook = null
        assertEquals(g, c.generation())
        assertFalse(d in downloaded || big in downloaded, "the base covers both: $downloaded")
        val recorded = checkNotNull(recordedAtFirstDownload) { "recorded before any download" }
        assertTrue(d in recorded.copies && big in recorded.copies, "$recorded")
        assertTrue(c.db.hasFeed("fb2") && c.db.hasFeed("fBig"))
        val departure = checkNotNull(departureOf(c))
        assertFalse(d in departure.copies || big in departure.copies, "covered by the merged base: $departure")
        assertTrue(departure.copies.keys.none { it in appliedOf(c) }, "no merged name is left: $departure")
    }

    /**
     * The record as an earlier build writes it — the same format, its copies only — holds a merged name M and a name U
     * of the generation that no file has and nothing merged or covers. The next sync drops M and keeps U, with its
     * revisions; and a sync after it, with nothing new, writes nothing to the record (a trigger fails any write).
     */
    @Test
    fun theReceivesPruneKeepsAnUnmergedNameAndAnUnchangedSyncWritesNothing() = runTest {
        val cloud = FakeCloudStorage()
        val (a, _, g) = twoDevicesInOneGeneration(cloud)
        val merged = appliedOf(a).first()
        val unmerged = absentDelta(g, 9)
        a.db.sync_stateQueries.upsert(
            SYNC_STATE_KS_DEPARTURE_COPIES,
            """{"generation":"$g","copies":{"$merged":["r1"],"$unmerged":["r2","r3"]}}""",
        )
        assertEquals(setOf(merged, unmerged), departureOf(a)?.copies?.keys, "an earlier build's record decodes")
        now += 60_000
        a.syncOk()
        val pruned = checkNotNull(departureOf(a))
        assertEquals(mapOf(unmerged to setOf("r2", "r3")), pruned.copies, "the merged name leaves, the unmerged one stays")

        for (event in listOf("INSERT", "UPDATE")) {
            a.driver.execute(
                null,
                "CREATE TRIGGER no_departure_write_$event BEFORE $event ON sync_state WHEN NEW.key = '$SYNC_STATE_KS_DEPARTURE_COPIES' " +
                    "BEGIN SELECT RAISE(ABORT, 'departure copies written'); END",
                0,
            )
        }
        now += 60_000
        a.syncOk()
        assertEquals(pruned, departureOf(a))
    }

    /**
     * The receive's prune runs in the transaction that drops stale names from `sync_applied`: a base S of a's generation,
     * merged (in `sync_applied`) and no longer listed, leaves `sync_applied` in a's next sync — and the departure copies,
     * which hold it. A trigger fails that write of the record: the sync fails, and S is still in `sync_applied` and in the
     * record, so it never leaves the one without the other. Once the trigger is gone, both drop it.
     */
    @Test
    fun aFailedPruneKeepsTheStaleNamesInSyncApplied() = runTest {
        val cloud = FakeCloudStorage()
        val (a, _, g) = twoDevicesInOneGeneration(cloud)
        val stale = TransportFileName(g, TransportFileKind.BASE, "66666666-6666-4666-8666-666666666666", 1, now, "0123456789ab").fileName
        a.db.sync_bookkeepingQueries.insertApplied(stale)
        a.db.sync_stateQueries.upsert(
            SYNC_STATE_KS_DEPARTURE_COPIES,
            TrailingReceiveRecord.encodeDepartureCopies(TrailingReceiveRecord.DepartureCopies(g, mapOf(stale to setOf("r1")))),
        )
        for (event in listOf("INSERT", "UPDATE")) {
            a.driver.execute(
                null,
                "CREATE TRIGGER fail_prune_$event BEFORE $event ON sync_state WHEN NEW.key = '$SYNC_STATE_KS_DEPARTURE_COPIES' " +
                    "AND NEW.value NOT LIKE '%$stale%' BEGIN SELECT RAISE(ABORT, 'prune failed'); END",
                0,
            )
        }
        now += 60_000
        // A local DB failure, propagated as an exception (docs/error-design.md), not a cloud failure returned as a Result.
        val failure = assertFails { a.repo.sync() }
        assertFalse(failure is KeryxException, "$failure")
        assertTrue(failure.message.orEmpty().contains("prune failed"), "$failure")
        assertTrue(stale in appliedOf(a), "the stale name's deletion rolled back with the prune")
        assertEquals(setOf("r1"), departureCopiesOf(a, g, stale))

        for (event in listOf("INSERT", "UPDATE")) a.driver.execute(null, "DROP TRIGGER fail_prune_$event", 0)
        now += 60_000
        a.syncOk()
        assertFalse(stale in appliedOf(a), "S was stale")
        assertNull(departureCopiesOf(a, g, stale))
    }

    /** A delta of another device in [generation] large enough to meet the compaction threshold, planted in [cloud]. */
    private fun FakeCloudStorage.plantLargeDelta(generation: String): String {
        val filler = buildString { val r = java.util.Random(1); repeat(200_000) { append("0123456789abcdef"[r.nextInt(16)]) } }
        return plantDelta(
            generation, ids(), 1,
            "INSERT INTO feeds (id, url, title, updated_at, created_at, sort_order) VALUES ('fBig', 'https://fBig', '$filler', 1, 1, 0)",
        ).fileName
    }

    /**
     * A stale base of another device covers deltas of a's own identity it never wrote (a clone restored from a backup):
     * a's receive merges it, then rejoins the generation, which clears `sync_applied`. Every listed delta is unmerged
     * again, so they are all recorded in the departure copies before the rejoin's receive downloads anything.
     */
    @Test
    fun aRejoinAfterACloneSeenInABaseRecordsEveryListedDeltaBeforeItsReceiveDownloads() = runTest {
        val cloud = FakeCloudStorage()
        val (a, _, g) = twoDevicesInOneGeneration(cloud)
        val self = checkNotNull(a.state(SYNC_STATE_KS_DEVICE_ID))
        val last = checkNotNull(a.state(SYNC_STATE_KS_LAST_SEQ)).toLong()
        cloud.plantBase(g, ids(), mapOf(self to last + 3), feedRow("fromBase"))
        val listedDeltas = cloud.transportNames().filter { it.generation == g && it.kind == TransportFileKind.DELTA }.map { it.fileName }.toSet()
        assertTrue(listedDeltas.isNotEmpty(), "${cloud.names()}")
        assertTrue(listedDeltas.all { it in appliedOf(a) }, "a merged every listed delta before")
        var recordedAtRejoinsFirstDownload: TrailingReceiveRecord.DepartureCopies? = null
        var rejoinDownloads = 0
        cloud.downloadHook = { name ->
            if (TransportFileName.parse(name) != null && a.state(SYNC_STATE_KS_DEVICE_ID) != self) {
                if (rejoinDownloads++ == 0) recordedAtRejoinsFirstDownload = departureOf(a)
            }
        }
        now += KS_DELTA_GRACE_MS // stale: the unknown base is fetched
        a.syncOk()
        cloud.downloadHook = null
        assertNotEquals(self, a.state(SYNC_STATE_KS_DEVICE_ID), "rejoined")
        assertEquals(g, a.generation())
        assertTrue(rejoinDownloads > 0, "the rejoin's receive downloaded")
        val recorded = checkNotNull(recordedAtRejoinsFirstDownload) { "recorded before the rejoin's first download" }
        assertEquals(g, recorded.generation)
        assertTrue(recorded.copies.keys.containsAll(listedDeltas), "every listed delta, unmerged again: $recorded vs $listedDeltas")
    }

    /**
     * A fresh base U of another device, which covers nothing a lacks, is listed in a's generation; the ordinary receive
     * does not fetch it. A large delta of another device makes a compact, and compaction downloads U only to read its coverage: that
     * download fails, and its lookup by name finds U's copy — which is not recorded, since a never merges U.
     */
    @Test
    fun compactionDoesNotRecordAnUnmergedBaseItDownloadsOnlyForItsCoverage() = runTest {
        val cloud = FakeCloudStorage()
        val (a, _, g) = twoDevicesInOneGeneration(cloud)
        val u = cloud.plantBase(g, ids(), emptyMap(), feedRow("fU")).fileName
        cloud.plantLargeDelta(g)
        a.db.insertFeed("fa2", now = 3) // a sends before compacting
        var sent = false
        a.repo.testHook = { point, _ -> if (point == SyncHookPoint.AFTER_SEND_UPLOAD) sent = true }
        val uDownloadedAfterSend = mutableListOf<Boolean>()
        cloud.downloadHook = { name ->
            if (name == u) {
                uDownloadedAfterSend += sent
                // The download fails, and the lookup by U's listed revision misses it: the lookup by name finds it.
                cloud.queueDownload(Result.Err(CloudStorageException("download failed")))
                cloud.queueMetadataListed(Result.Ok(null))
            }
        }
        now += 60_000
        val result = a.repo.sync()
        cloud.downloadHook = null
        a.repo.testHook = null
        assertIs<Result.Ok<Unit>>(result, "compaction's failure is its own: $result")
        assertEquals(listOf(true), uDownloadedAfterSend, "only compaction downloads U")
        assertFalse(a.db.hasFeed("fU"))
        assertFalse(u in appliedOf(a))
        assertNull(departureCopiesOf(a, g, u), "${departureOf(a)}")
    }

    /**
     * a merges a stale base B whose vector covers deltas 1–5 of another device that no listing shows. The departure copies
     * hold X, that device's delta 2, unlisted: B's vector alone implies it, which, with no listing showing X, does not
     * settle it — it stays, while B, merged, leaves the record.
     */
    @Test
    fun aDeltaOnlyAMergedBasesVectorImpliesWhileUnlistedStaysInTheRecord() = runTest {
        val cloud = FakeCloudStorage()
        val (a, _, g) = twoDevicesInOneGeneration(cloud)
        val other = "66666666-6666-4666-8666-666666666666"
        val b = cloud.plantBase(g, ids(), mapOf(other to 5), feedRow("fromBase")).fileName
        val x = TransportFileName(g, TransportFileKind.DELTA, other, 2, PLANTED_FILE_TIME_MS - KS_DELTA_GRACE_MS - 1, "0123456789ab").fileName
        a.db.sync_stateQueries.upsert(
            SYNC_STATE_KS_DEPARTURE_COPIES,
            TrailingReceiveRecord.encodeDepartureCopies(TrailingReceiveRecord.DepartureCopies(g, mapOf(x to setOf("r1")))),
        )
        now += KS_DELTA_GRACE_MS // stale: the unknown base is fetched
        a.syncOk()
        assertTrue(a.db.hasFeed("fromBase") && b in appliedOf(a), "a merged B")
        assertNull(departureCopiesOf(a, g, b), "B, merged, left the record: ${departureOf(a)}")
        assertEquals(setOf("r1"), departureCopiesOf(a, g, x), "X, unlisted, stays: ${departureOf(a)}")
    }

    /** A fresh base U of another device that covers nothing a lacks is not fetched by the ordinary receive, nor recorded. */
    @Test
    fun anUnknownBaseTheOrdinaryReceiveDoesNotFetchIsNotRecorded() = runTest {
        val cloud = FakeCloudStorage()
        val (a, _, g) = twoDevicesInOneGeneration(cloud)
        val u = cloud.plantBase(g, ids(), emptyMap(), feedRow("fU")).fileName
        val downloaded = mutableListOf<String>()
        cloud.downloadHook = { downloaded += it }
        now += 60_000
        a.syncOk()
        cloud.downloadHook = null
        assertFalse(u in downloaded, "$downloaded")
        assertFalse(a.db.hasFeed("fU"))
        assertNull(departureCopiesOf(a, g, u), "${departureOf(a)}")
    }

    /**
     * A stale base B of another device is listed, so a's ordinary receive fetches it; its download fails. B's listing
     * entry was recorded right before the download, so the failed sync keeps it.
     */
    @Test
    fun aBaseWhoseOrdinaryDownloadFailsKeepsItsListingEntryRecorded() = runTest {
        val cloud = FakeCloudStorage()
        val (a, _, g) = twoDevicesInOneGeneration(cloud)
        val b = cloud.plantBase(g, ids(), mapOf("66666666-6666-4666-8666-666666666666" to 1), feedRow("fromBase")).fileName
        val listedRev = cloud.files.getValue(b).rev
        var bDownloads = 0
        cloud.downloadHook = { name ->
            if (name == b) {
                bDownloads++
                cloud.queueDownload(Result.Err(CloudStorageException("download failed")))
            }
        }
        now += KS_DELTA_GRACE_MS // stale: the unknown base is fetched
        val failed = a.repo.sync()
        cloud.downloadHook = null
        assertIs<Result.Err>(failed, "$failed")
        assertIs<CloudStorageException>(failed.exception)
        assertEquals(1, bDownloads)
        assertFalse(a.db.hasFeed("fromBase"))
        assertEquals(setOf(listedRev), departureCopiesOf(a, g, b), "${departureOf(a)}")
    }
}
