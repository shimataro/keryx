package works.merc.keryx.app.domain

import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.KS_RETIRED_MARKER_SUFFIX
import works.merc.keryx.app.core.MILLIS_PER_DAY
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_GENERATION
import works.merc.keryx.app.core.SyncFileNames
import works.merc.keryx.app.core.cloudBackupPath
import works.merc.keryx.app.core.map
import works.merc.keryx.app.insertFeed

/**
 * The devices, clocks and cloud helpers the stale-file sync tests (`Stale*SyncTest`) share: a sync deleting cloud
 * files of no current use ("Stale Generations and Archives" in `docs/sync-architecture.md`) end to end against
 * [FakeCloudStorage], where the server's clock is the devices' ([now]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal abstract class StaleCloudFilesSyncTestBase {

    protected val devices = mutableListOf<SyncDevice>()

    protected var now = 1_700_000_000_000L
    protected val clock = Clock { now }
    protected val ids = idSource(Random(7))

    /** The names [SyncHookPoint.BEFORE_STALE_DELETE] announced, in order. */
    protected val staleDeletes = mutableListOf<String>()

    @AfterTest
    fun tearDown() {
        devices.forEach { it.close() }
    }

    /** The same as [staleDeletes], each with the label of the device that announced it. */
    protected val staleDeletesBy = mutableListOf<Pair<String, String>>()

    protected fun TestScope.device(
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
    protected fun deletedBy(label: String) = staleDeletesBy.filter { it.first == label }.map { it.second }

    protected fun feedIds(d: SyncDevice): Set<String> =
        d.db.feedsQueries.getAllIncludingDeleted().executeAsList().filter { it.deleted_at == null }.map { it.id }.toSet()

    protected suspend fun SyncDevice.syncOk() {
        val result = repo.sync()
        assertIs<Result.Ok<Unit>>(result, "$label: $result")
    }

    /** Ids for planted archives, apart from [ids] so planting one does not shift the generations and devices. */
    private val archiveIds = idSource(Random(11))

    /** Where an archive name's `keryx-archive-YYYYMMDD-HHMMSS` stamp ends and its `-<id>` begins. */
    protected val archiveStampEnd = "keryx-archive-YYYYMMDD-HHMMSS".length

    /** A new archive name of this version's form, stamped with [createdAt]. */
    protected fun bakName(createdAt: Long) = cloudBackupPath(createdAt, archiveIds()).removePrefix("/")

    protected fun transportsOf(cloud: FakeCloudStorage, generation: String) =
        cloud.transportNames().filter { it.generation == generation }.map { it.fileName }.toSet()

    /** Plants [generation]'s retirement marker, written now by the server's clock. */
    protected fun FakeCloudStorage.plantMarker(generation: String) = put(StaleCloudFiles.markerName(generation), byteArrayOf())

    /** Replaces the pointer by one naming [generation], as an earlier build re-creating a removed pointer would. */
    protected fun FakeCloudStorage.pointTo(generation: String) {
        files.remove(SYNC_POINTER_PATH.removePrefix("/"))
        put(SYNC_POINTER_PATH, SyncPointer.encode(generation).encodeToByteArray())
    }

    /** Plants a file of [generation] whose name says it was created at [createdAt] (never downloaded). */
    protected fun FakeCloudStorage.plantNamed(generation: String, createdAt: Long): String {
        val name = TransportFileName(generation, TransportFileKind.BASE, ids(), 1, createdAt, "0123456789ab").fileName
        put(name, byteArrayOf(1))
        return name
    }

    /**
     * Device a syncs, a `.bak` is planted, then a resets: the first generation is retired (marked) and
     * its files and the `.bak` are of no current use. Returns the device and those files.
     */
    protected suspend fun TestScope.afterReset(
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

    protected val markerSuffix = KS_RETIRED_MARKER_SUFFIX

    protected fun markersIn(cloud: FakeCloudStorage) = cloud.names().filter { it.endsWith(markerSuffix) }.toSet()

    protected fun SyncDevice.generation() = checkNotNull(state(SYNC_STATE_KS_GENERATION))

    /** The generations the receipt markers of [generation] in [cloud] name as the one what it held was sent into. */
    protected fun receiptTargetsOf(cloud: FakeCloudStorage, generation: String): Set<String> =
        cloud.names().mapNotNullTo(mutableSetOf()) { name ->
            SyncFileNames.receiptMarker(name)?.takeIf { it.generation == generation }?.into
        }

    /**
     * Whether [generation] is retired by a receipt marker that counts: one naming the generation the pointer in [cloud]
     * names, as a device places for a generation it left after receiving from it.
     */
    protected fun retiredByReceipt(cloud: FakeCloudStorage, generation: String): Boolean =
        generationOf(cloud) in receiptTargetsOf(cloud, generation)

    /** Whether a receipt marker of [generation] in [cloud], read through its body, names the file [file]. */
    protected fun receiptsNaming(cloud: FakeCloudStorage, generation: String, file: String): Boolean =
        cloud.names().any { name ->
            SyncFileNames.receiptMarker(name)?.generation == generation &&
                file in StaleCloudFiles.receiptFiles(name, cloud.files.getValue(name).bytes.decodeToString()).orEmpty()
        }
}
