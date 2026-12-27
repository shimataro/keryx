package works.merc.keryx.app.domain

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KS_BODY_FILE_NAMED_WITHIN_MS
import works.merc.keryx.app.core.MILLIS_PER_HOUR
import works.merc.keryx.app.core.MILLIS_PER_MINUTE
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.errorOrNull
import works.merc.keryx.app.domain.TransportFixtures.article
import works.merc.keryx.app.insertFeed
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Whoever knows where a body is tells the others, and nobody names a body file that may be gone by then ("Bodies" in `docs/sync-architecture.md`). */
@OptIn(ExperimentalCoroutinesApi::class)
internal class BodyPlaceDeliverySyncTest : StaleCloudFilesSyncTestBase() {

    private fun TestScope.plainDevice(label: String, cloud: FakeCloudStorage, hook: suspend (SyncHookPoint, String) -> Unit = { _, _ -> }) =
        device(label, cloud, compactionAllowed = { false }, hook = hook).also { it.sendLimits = LIMITS }

    private val body = Random(5).let { r -> String(CharArray(200_000) { 'a' + r.nextInt(26) }) }

    private fun SyncDevice.exec(sql: String) = driver.execute(null, sql, 0)
    private fun SyncDevice.content(id: String = "x") = db.articlesQueries.getById(id).executeAsOneOrNull()?.content
    private fun FakeCloudStorage.packs() = names().filter { BodyFileName.parse(it) != null }
    private fun later() { now += MILLIS_PER_MINUTE }

    /**
     * b sends an article whose text is in a body file, then its star, which only names the body; a's listing shows the star's
     * delta alone, and a makes a new generation of what it has: nothing there says where the text is.
     */
    private suspend fun TestScope.generationWithoutThePlace(cloud: FakeCloudStorage, others: suspend () -> Unit = {}): SyncDevice {
        val b = plainDevice("b", cloud)
        b.db.insertFeed("f", now = 1)
        b.syncOk()
        val a = plainDevice("a", cloud)
        a.syncOk()
        later()
        val before = cloud.names()
        b.exec(article("x", "f", content = body))
        b.syncOk()
        val withPlace = (cloud.names() - before.toSet()).single { TransportFileName.parse(it) != null }
        later()
        b.exec("UPDATE articles SET is_starred = 1, starred_at = $now WHERE id = 'x'")
        b.syncOk()
        others()
        a.cloudOverride = { MissingListing(cloud) { it == withPlace } }
        later()
        a.syncOk()
        assertNull(a.content())
        // The pointer is gone: a leaves the generation for a new one, and goes on receiving from the one it left.
        cloud.files.remove(SYNC_POINTER_PATH.removePrefix("/"))
        a.syncOk()
        assertNull(a.content())
        a.cloudOverride = null
        later()
        return a
    }

    private suspend fun TestScope.assertANewDeviceGetsTheText(cloud: FakeCloudStorage) {
        later()
        val n = plainDevice("n", cloud)
        n.syncOk()
        assertEquals(body, n.content())
    }

    @Test
    fun aPlaceReceivedFromALeftGenerationIsPassedOn() = slowTest {
        val cloud = FakeCloudStorage()
        val a = generationWithoutThePlace(cloud)
        a.syncOk()
        assertEquals(body, a.content(), "received afterwards")
        assertANewDeviceGetsTheText(cloud)
    }

    @Test
    fun aJoiningDeviceSaysWhereABodyItDoesNotHoldIs() = slowTest {
        val cloud = FakeCloudStorage()
        var fetching = false
        val c = plainDevice("c", cloud) { point, _ -> if (point == SyncHookPoint.BEFORE_BODY_STORE && !fetching) throw SimulatedCrash() }
        c.syncOkOrCrash()
        generationWithoutThePlace(cloud) { c.syncOkOrCrash() }
        assertNull(c.content())
        fetching = true
        c.syncOk()
        assertANewDeviceGetsTheText(cloud)
    }

    private suspend fun SyncDevice.syncOkOrCrash() {
        try {
            syncOk()
        } catch (_: SimulatedCrash) {
        }
    }

    /** a stands still for weeks after its body file went up, and by then the file is deleted: what names it is not taken for sent. */
    @Test
    fun aBodyFileGoneWhileTheSendStoodStillIsMadeAnew() = slowTest {
        for (first in listOf(false, true)) for (point in listOf(SyncHookPoint.BEFORE_SEND_RECORD, SyncHookPoint.BEFORE_SEND_UPLOAD)) {
            val cloud = FakeCloudStorage()
            var still = false
            val a = plainDevice("a", cloud) { at, _ ->
                if (at == point && still && cloud.packs().isNotEmpty()) {
                    still = false
                    now += KS_BODY_FILE_NAMED_WITHIN_MS + 1
                    cloud.packs().forEach { cloud.files.remove(it) }
                }
            }
            a.db.insertFeed("f", now = 1)
            if (!first) a.syncOk()
            a.exec(article("x", "f", content = body))
            still = true
            assertIs<CloudStorageException>(a.repo.sync().errorOrNull, "first=$first $point")
            assertTrue(!still)
            later()
            a.syncOk()
            assertANewDeviceGetsTheText(cloud)
        }
    }

    /** The time counts from the listing that showed the body files, over all the deltas of a send, not from each delta's creation. */
    @Test
    fun theDeltasOfOneSendShareTheTimeSinceTheirListing() = slowTest {
        val cloud = FakeCloudStorage()
        val stops = mutableListOf<SyncHookPoint>()
        var late = ""
        val a = plainDevice("a", cloud) { at, name ->
            if (at == stops.firstOrNull()) {
                stops.removeAt(0)
                late = name
                now += KS_BODY_FILE_NAMED_WITHIN_MS / 4 * 3
            }
        }
        a.db.insertFeed("f", now = 1)
        a.syncOk()
        val r = Random(6)
        repeat(80) { i -> a.exec(article("s$i", "f", content = String(CharArray(4_500) { 'a' + r.nextInt(26) }))) }
        a.exec(article("x", "f", content = body))
        stops += listOf(SyncHookPoint.AFTER_SEND_COMMIT, SyncHookPoint.BEFORE_SEND_UPLOAD)
        assertIs<CloudStorageException>(a.repo.sync().errorOrNull)
        assertTrue(stops.isEmpty())
        assertTrue(cloud.names().none { it == late.removePrefix("/") }, "a delta went up too long after the listing")
        later()
        a.syncOk()
        assertANewDeviceGetsTheText(cloud)
    }

    /** One refused so is not sent as it is by the next sync either, however soon after its creation that one comes. */
    @Test
    fun aDeltaRefusedForTheAgeOfItsListingIsNotSentAgain() = slowTest {
        val cloud = FakeCloudStorage()
        val stops = mutableListOf<Pair<SyncHookPoint, Long>>()
        var late = ""
        val a = plainDevice("a", cloud) { at, name ->
            if (at == stops.firstOrNull()?.first) {
                late = name
                now += stops.removeAt(0).second
            }
        }
        a.db.insertFeed("f", now = 1)
        a.syncOk()
        val r = Random(6)
        repeat(80) { i -> a.exec(article("s$i", "f", content = String(CharArray(4_500) { 'a' + r.nextInt(26) }))) }
        a.exec(article("x", "f", content = body))
        stops += SyncHookPoint.AFTER_SEND_COMMIT to KS_BODY_FILE_NAMED_WITHIN_MS - MILLIS_PER_HOUR
        stops += SyncHookPoint.BEFORE_SEND_UPLOAD to 2 * MILLIS_PER_HOUR
        assertIs<CloudStorageException>(a.repo.sync().errorOrNull)
        assertTrue(stops.isEmpty())
        a.syncOk()
        assertTrue(cloud.names().none { it == late.removePrefix("/") }, "a delta refused for the age of its listing went up later")
        later()
        a.syncOk()
        assertANewDeviceGetsTheText(cloud)
    }

    /** The same while the upload itself stands still: what went up names a file that is gone, and is not taken for sent. */
    @Test
    fun aBodyFileGoneWhileTheUploadStoodStillIsMadeAnew() = slowTest {
        for (first in listOf(false, true)) {
            val cloud = FakeCloudStorage()
            val a = plainDevice("a", cloud)
            a.db.insertFeed("f", now = 1)
            if (!first) a.syncOk()
            a.exec(article("x", "f", content = body))
            var still = true
            cloud.createHook = { path, _ ->
                val kind = TransportFileName.parse(path.removePrefix("/"))?.kind
                if (still && kind == (if (first) TransportFileKind.BASE else TransportFileKind.DELTA)) {
                    still = false
                    now += KS_BODY_FILE_NAMED_WITHIN_MS + 1
                    cloud.packs().forEach { cloud.files.remove(it) }
                }
            }
            assertIs<CloudStorageException>(a.repo.sync().errorOrNull, "first=$first")
            assertTrue(!still)
            later()
            a.syncOk()
            assertANewDeviceGetsTheText(cloud)
        }
    }

    /** A device connects again and still holds a text whose file is gone, while the cloud goes on saying that it is there. */
    @Test
    fun aBodyFileGoneWhileADeviceWasDisconnectedIsMadeAnewByIt() = slowTest {
        for (starred in listOf(false, true)) {
            val cloud = FakeCloudStorage()
            val a = plainDevice("a", cloud)
            a.db.insertFeed("f", now = 1)
            a.syncOk()
            a.exec(article("x", "f", content = body))
            later()
            a.syncOk()
            a.repo.clearSyncFailureState()
            cloud.packs().also { assertTrue(it.isNotEmpty()) }.forEach { cloud.files.remove(it) }
            if (starred) a.exec("UPDATE articles SET is_starred = 1, starred_at = $now WHERE id = 'x'")
            later()
            a.syncOk()
            assertANewDeviceGetsTheText(cloud)
        }
    }

    /** Between two deltas of one send: the second names no file the listing showed before the stop. */
    @Test
    fun aBodyFileGoneBetweenTwoDeltasIsMadeAnew() = slowTest {
        val cloud = FakeCloudStorage()
        var still = false
        val a = plainDevice("a", cloud) { at, _ ->
            if (at == SyncHookPoint.AFTER_SEND_COMMIT && still) {
                still = false
                now += KS_BODY_FILE_NAMED_WITHIN_MS + 1
                cloud.packs().forEach { cloud.files.remove(it) }
            }
        }
        a.db.insertFeed("f", now = 1)
        a.exec(article("x", "f", content = body))
        a.syncOk()
        later()
        // More than one delta takes, and then the body, whose file the listing shows.
        repeat(80) { a.exec(article("n$it", "f", content = body.substring(it, it + 4_000))) }
        a.exec("UPDATE articles SET body_updated_at = body_updated_at + 1 WHERE id = 'x'")
        still = true
        assertIs<CloudStorageException>(a.repo.sync().errorOrNull)
        assertTrue(!still)
        later()
        a.syncOk()
        assertANewDeviceGetsTheText(cloud)
    }

    private companion object {
        val LIMITS = SendLimits(packed = 150_000, unpacked = 240_000, inlineBody = 5_000)
    }
}
