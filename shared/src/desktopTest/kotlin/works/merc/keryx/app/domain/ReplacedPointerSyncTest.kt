package works.merc.keryx.app.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_DEVICE_ID
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_LOST
import works.merc.keryx.app.core.SYNC_STATE_KS_TRAILING_RECEIVE
import works.merc.keryx.app.insertFeed

/**
 * A reset's pointer names the generation it replaced in `"replaced"` (a self-repair's names none) (step 1 of "Sync Flow" and
 * "Cloud File Structure" in `docs/sync-architecture.md`): a device whose own generation is that one leaves it without a
 * receive, as a reset discards the cloud data; a device in any other generation — one the writer never saw, because its
 * revision-checked write created a pointer removed meanwhile or overwrote another device's write unnoticed — or after a
 * pointer whose `"replaced"` is `null` receives from its own before leaving it, as for a created pointer.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class ReplacedPointerSyncTest : StaleCloudFilesSyncTestBase() {

    private val pointerName = SYNC_POINTER_PATH.removePrefix("/")

    /** The pointer's `"replaced"` field as JSON, `null` when it has none. */
    private fun replacedField(cloud: FakeCloudStorage): JsonElement? =
        Json.parseToJsonElement(cloud.bytesOf(SYNC_POINTER_PATH)!!.decodeToString()).jsonObject["replaced"]

    /** x and y share a generation, each with a feed of its own; [xHook] is x's test hook. */
    private suspend fun TestScope.twoDevicesInOneGeneration(
        cloud: FakeCloudStorage,
        xHook: suspend (SyncHookPoint, String) -> Unit = { _, _ -> },
    ): Triple<SyncDevice, SyncDevice, String> {
        val x = device("x", cloud, hook = xHook)
        val y = device("y", cloud)
        x.db.insertFeed("fx", now = 1)
        x.syncOk()
        y.db.insertFeed("fy", now = 2)
        y.syncOk()
        x.syncOk()
        return Triple(x, y, generationOf(cloud))
    }

    /**
     * x resets g1. Between reading the pointer and writing it, the pointer is removed; y finds none and replaces g1 with
     * g3 (a created pointer); z joins g3, sends a change and never syncs again; the pointer is removed once more, and
     * x's revision-checked write creates it (a storage that does not refuse that — OneDrive does not document doing
     * so). The pointer names g1 as replaced, so y — in g3 — receives z's change from g3 before leaving it, and a device
     * joining later gets it.
     */
    @Test
    fun aRevisionCheckedWriteThatCreatesThePointerStillHasTheOtherGenerationReceivedFrom() = runTest {
        val cloud = FakeCloudStorage()
        var duringWrite: (suspend () -> Unit)? = null
        val (x, y, g1) = twoDevicesInOneGeneration(cloud, xHook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_POINTER_REPLACE) duringWrite?.let { duringWrite = null; it() }
        })
        val z = device("z", cloud)
        var g3: String? = null
        duringWrite = {
            cloud.files.remove(pointerName)
            now += 60_000
            y.syncOk()
            g3 = generationOf(cloud)
            z.db.insertFeed("fz", now = 3)
            z.syncOk()
            assertEquals(g3, z.generation())
            z.db.insertFeed("fzLast", now = 4)
            z.syncOk()
            cloud.files.remove(pointerName)
            cloud.revisionCheckedUploadCreatesMissing = true
        }

        now += 60_000
        assertIs<Result.Ok<Unit>>(x.repo.resetCloudData())
        val g2 = generationOf(cloud)
        val gy = checkNotNull(g3)
        assertTrue(g2 != g1 && g2 != gy, "x's write created the pointer for its own generation")
        assertFalse(y.db.hasFeed("fzLast"), "y has not synced since z's change")

        now += 60_000
        y.syncOk()
        assertEquals(g2, y.generation(), "y rejoined x's generation")
        assertTrue(y.db.hasFeed("fzLast"), "y received z's last change from g3 before leaving it")
        assertTrue(StaleCloudFiles.markerName(gy) in markersIn(cloud), "g3 is marked as lost: ${markersIn(cloud)}")

        x.syncOk()
        val c = device("c", cloud)
        c.syncOk()
        assertEquals(g2, c.generation())
        val expected = setOf("fx", "fy", "fz", "fzLast")
        assertEquals(expected, feedIds(c), "z's change reached a device joining later")
        assertEquals(expected, feedIds(x))
        assertEquals(JsonPrimitive(g1), replacedField(cloud))
    }

    /**
     * x and y reset g1 at once: y's write (g3) lands between x's revision check and x's write, which overwrites it
     * unnoticed (Google Drive's check is not atomic). z joins g3 in between and sends a change. The pointer names g1 as
     * replaced, so y — which believes its reset won — receives z's change from g3, marks g3 and moves to x's g2; a
     * device joining later gets it although z never synced since, and z, syncing at last, does the same and converges.
     */
    @Test
    fun aResetOverwrittenUnnoticedHasItsGenerationReceivedFromAndMarked() = runTest {
        val cloud = FakeCloudStorage()
        var duringWrite: (suspend () -> Unit)? = null
        val (x, y, g1) = twoDevicesInOneGeneration(cloud, xHook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_POINTER_REPLACE) duringWrite?.let { duringWrite = null; it() }
        })
        val z = device("z", cloud)
        var g3: String? = null
        duringWrite = {
            now += 60_000
            assertIs<Result.Ok<Unit>>(y.repo.resetCloudData())
            g3 = generationOf(cloud)
            z.db.insertFeed("fz", now = 3)
            z.syncOk()
            assertEquals(g3, z.generation())
            z.db.insertFeed("fzLast", now = 4)
            z.syncOk()
            cloud.skipNextRevisionCheck = true
        }

        now += 60_000
        assertIs<Result.Ok<Unit>>(x.repo.resetCloudData())
        val g2 = generationOf(cloud)
        val gy = checkNotNull(g3)
        assertTrue(g2 != g1 && g2 != gy, "x's write overwrote y's pointer")
        assertEquals(gy, y.generation(), "y still believes its reset won")

        now += 60_000
        y.syncOk()
        assertEquals(g2, y.generation(), "y moved to x's generation")
        assertTrue(y.db.hasFeed("fzLast"), "y received z's last change from g3 before leaving it")
        assertTrue(StaleCloudFiles.markerName(gy) in markersIn(cloud), "g3 is marked as lost: ${markersIn(cloud)}")

        x.syncOk()
        val c = device("c", cloud)
        c.syncOk()
        val expected = setOf("fx", "fy", "fz", "fzLast")
        assertEquals(expected, feedIds(c), "z's change reached a device joining later")

        z.syncOk()
        assertEquals(g2, z.generation(), "z moved to x's generation")
        x.syncOk()
        y.syncOk()
        assertEquals(expected, feedIds(x))
        assertEquals(expected, feedIds(y))
        assertEquals(expected, feedIds(z))
        assertEquals(JsonPrimitive(g1), replacedField(cloud))
    }

    /**
     * A reset's pointer names the generation it replaced, and a device in that generation joins the new one without
     * receiving from its own — a reset discards the cloud data — with only the reset's marker: the reset's meaning is
     * unchanged.
     */
    @Test
    fun aDeviceInTheReplacedGenerationJoinsWithoutReceiving() = runTest {
        val cloud = FakeCloudStorage()
        val (x, y, g1) = twoDevicesInOneGeneration(cloud)
        val d = device("d", cloud)
        d.syncOk()
        d.db.insertFeed("fdLast", now = 3)
        d.syncOk()

        now += 60_000
        assertIs<Result.Ok<Unit>>(y.repo.resetCloudData())
        val g2 = generationOf(cloud)
        assertEquals(JsonPrimitive(g1), replacedField(cloud))

        now += 60_000
        x.syncOk()
        assertEquals(g2, x.generation())
        assertFalse(x.db.hasFeed("fdLast"), "nothing was received from g1")
        assertEquals(setOf(StaleCloudFiles.markerName(g1, g2)), markersIn(cloud), "only the reset's marker")
        assertNull(x.state(SYNC_STATE_KS_RETIRE_LOST))
    }

    /**
     * An earlier build's reset pointer carries neither `"created"` nor `"replaced"`: it is read as before, the device
     * joining without receiving from its own generation.
     */
    @Test
    fun anEarlierBuildsResetPointerIsJoinedWithoutReceiving() = runTest {
        val cloud = FakeCloudStorage()
        val (x, y, g1) = twoDevicesInOneGeneration(cloud)
        val d = device("d", cloud)
        d.syncOk()
        d.db.insertFeed("fdLast", now = 3)
        d.syncOk()

        now += 60_000
        assertIs<Result.Ok<Unit>>(y.repo.resetCloudData())
        val g2 = generationOf(cloud)
        cloud.put(SYNC_POINTER_PATH, SyncPointer.encode(g2).encodeToByteArray())
        assertNull(replacedField(cloud))

        now += 60_000
        x.syncOk()
        assertEquals(g2, x.generation())
        assertFalse(x.db.hasFeed("fdLast"), "nothing was received from g1")
        assertEquals(setOf(StaleCloudFiles.markerName(g1, g2)), markersIn(cloud), "only the reset's marker")
    }

    /**
     * A reset over an unreadable pointer cannot tell which generation it replaced, so its pointer carries
     * `"replaced":null`: x, in g1, receives d's last change from g1 before leaving it, marks g1 and rejoins, and a device
     * joining later gets the change although d never synced since.
     */
    @Test
    fun aResetOfAnUnreadablePointerHasEveryDeviceReceiveFromItsOwnGeneration() = runTest {
        val cloud = FakeCloudStorage()
        val (x, y, g1) = twoDevicesInOneGeneration(cloud)
        val d = device("d", cloud)
        d.syncOk()
        d.db.insertFeed("fdLast", now = 3)
        d.syncOk()
        cloud.put(SYNC_POINTER_PATH, "not json".encodeToByteArray())

        now += 60_000
        assertIs<Result.Ok<Unit>>(y.repo.resetCloudData())
        val g2 = generationOf(cloud)
        assertNotEquals(g1, g2)

        now += 60_000
        x.syncOk()
        assertEquals(g2, x.generation())
        assertTrue(x.db.hasFeed("fdLast"), "x received d's last change from g1 before leaving it")
        assertTrue(StaleCloudFiles.markerName(g1) in markersIn(cloud), "g1 is marked as lost: ${markersIn(cloud)}")

        val c = device("c", cloud)
        c.syncOk()
        assertEquals(setOf("fx", "fy", "fdLast"), feedIds(c), "d's change reached a device joining later")
        assertEquals(JsonNull, replacedField(cloud))
    }

    /**
     * a and d share g1; d sends a last change and never syncs again, and no other device of g1 syncs after it. The
     * pointer is then rewritten as unreadable, so a's reset cannot tell which generation it replaces: it receives d's
     * last change from g1 before leaving it — as every other device does after a pointer whose `"replaced"` is `null` —
     * records g1 for the trailing receive, and marks g1 only with its own marker once its write has won. d's change is
     * in the reset's base and reaches a device joining later.
     */
    @Test
    fun aResetOverAnUnreadablePointerReceivesFromItsOwnGenerationFirst() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        val d = device("d", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        d.syncOk()
        d.db.insertFeed("fdLast", now = 2)
        d.syncOk()
        val g1 = generationOf(cloud)
        assertEquals(g1, a.generation())
        assertFalse(a.db.hasFeed("fdLast"))
        cloud.put(SYNC_POINTER_PATH, "not json".encodeToByteArray())

        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g2 = generationOf(cloud)
        assertNotEquals(g1, g2)
        assertEquals(g2, a.generation())
        assertEquals(JsonNull, replacedField(cloud))
        assertTrue(a.db.hasFeed("fdLast"), "a received d's last change from g1 before leaving it")
        assertEquals(setOf(StaleCloudFiles.markerName(g1, g2)), markersIn(cloud), "g1 carries the reset's marker only")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST), "g1 is not recorded as lost before the write")
        val trailing = TrailingReceiveRecord.decode(a.state(SYNC_STATE_KS_TRAILING_RECEIVE))
        assertTrue(g1 in trailing, "a goes on receiving from g1: $trailing")

        val c = device("c", cloud)
        c.syncOk()
        assertEquals(setOf("fa", "fdLast"), feedIds(c), "d's change reached a device joining later")
    }

    /**
     * x misses two resets while offline: g0 → g1 → g2, the pointer naming g1 as replaced. x receives from g0 before
     * leaving it — another marker on g0 beside the first reset's — and does not stop for g0's files that are gone
     * (every base, and d's delta before its last one): d's last change is merged past the gap.
     */
    @Test
    fun aDeviceThatMissedTwoResetsReceivesFromItsGenerationPastAGap() = runTest {
        val cloud = FakeCloudStorage()
        val (x, y, g0) = twoDevicesInOneGeneration(cloud)
        val d = device("d", cloud)
        d.syncOk()
        d.db.insertFeed("fdMissing", now = 3)
        d.syncOk()
        d.db.insertFeed("fdLast", now = 4)
        d.syncOk()

        now += 60_000
        assertIs<Result.Ok<Unit>>(y.repo.resetCloudData())
        val g1 = generationOf(cloud)
        now += 60_000
        assertIs<Result.Ok<Unit>>(y.repo.resetCloudData())
        val g2 = generationOf(cloud)
        assertEquals(JsonPrimitive(g1), replacedField(cloud))
        assertFalse(y.db.hasFeed("fdLast"), "y never received d's changes")

        val dDevice = checkNotNull(d.state(SYNC_STATE_KS_DEVICE_ID))
        val dDeltas = cloud.transportNames().filter { it.generation == g0 && it.device == dDevice && it.kind == TransportFileKind.DELTA }
        cloud.files.remove(dDeltas.sortedBy { it.number }.dropLast(1).last().fileName)
        cloud.transportNames().filter { it.generation == g0 && it.kind == TransportFileKind.BASE }.forEach { cloud.files.remove(it.fileName) }

        now += 60_000
        x.syncOk()
        assertEquals(g2, x.generation())
        assertTrue(x.db.hasFeed("fdLast"), "d's last change was merged past the gap")
        assertFalse(x.db.hasFeed("fdMissing"), "the deleted delta's change is not there to merge")
        assertTrue(StaleCloudFiles.markerName(g0) in markersIn(cloud), "g0 is marked again: ${markersIn(cloud)}")
        assertTrue(StaleCloudFiles.markerName(g0, g1) in markersIn(cloud), "the first reset's marker stays")

        y.syncOk()
        assertEquals(feedIds(x), feedIds(y))
        assertTrue(y.db.hasFeed("fdLast"))
    }
}
