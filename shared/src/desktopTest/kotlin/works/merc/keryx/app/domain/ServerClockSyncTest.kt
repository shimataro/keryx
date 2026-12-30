package works.merc.keryx.app.domain

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KS_DELTA_GRACE_MS
import works.merc.keryx.app.core.KS_RECEIVE_STALE_MARGIN_MS
import works.merc.keryx.app.core.MILLIS_PER_DAY
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_BASES
import works.merc.keryx.app.core.SYNC_STATE_KS_DEVICE_ID
import works.merc.keryx.app.core.SYNC_STATE_KS_GENERATION
import works.merc.keryx.app.core.SYNC_STATE_KS_LAST_SEQ
import works.merc.keryx.app.core.SYNC_STATE_KS_OWN_LISTED
import works.merc.keryx.app.core.SYNC_STATE_KS_OWN_WRITTEN
import works.merc.keryx.app.core.SYNC_STATE_KS_RECEIVED_AT_EARLIER
import works.merc.keryx.app.core.SYNC_STATE_KS_RECEIVED_SERVER_AT
import works.merc.keryx.app.core.errorOrNull
import works.merc.keryx.app.data.cloud.CloudFileEntry
import works.merc.keryx.app.data.cloud.CloudStorage
import works.merc.keryx.app.insertFeed
import works.merc.keryx.app.platform.TransportFiles
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Delta age and vector implication judged by the server's clock on top of the writing device's
 * (`docs/sync-architecture.md` "Bases and Garbage Collection"): a device whose clock runs days behind, a cloned
 * database's duplicate written under such a clock, listings without server times, and bases an earlier version built
 * by the device-time rules alone. The server's clock ([FakeCloudStorage.serverClock]) is the true time, [now].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ServerClockSyncTest {
    private val devices = mutableListOf<SyncDevice>()

    /** Database files a test creates outside a device; deleted after the devices are closed. */
    private val tempFiles = mutableListOf<File>()

    /** The true time, which the server keeps. */
    private var now = 1_700_000_000_000L
    private val clock = Clock { now }
    private val ids = idSource(Random(7))

    @AfterTest
    fun tearDown() {
        devices.forEach { it.close() }
        // A device deletes its own file on close; this covers a file created before a device took it.
        tempFiles.forEach { it.delete() }
    }

    private fun TestScope.device(
        label: String,
        cloud: CloudStorage,
        clock: Clock = this@ServerClockSyncTest.clock,
        compactionAllowed: () -> Boolean = { true },
        existingDbFile: File? = null,
    ): SyncDevice =
        SyncDevice(label, cloud, clock, backgroundScope, ids, compactionAllowed = compactionAllowed, existingDbFile = existingDbFile)
            .also(devices::add)

    private fun deltasOf(cloud: FakeCloudStorage, device: String? = null) =
        cloud.transportNames().filter { it.kind == TransportFileKind.DELTA && (device == null || it.device == device) }

    private fun basesOf(cloud: FakeCloudStorage) = cloud.transportNames().filter { it.kind == TransportFileKind.BASE }

    private fun SyncDevice.deviceId() = checkNotNull(state(SYNC_STATE_KS_DEVICE_ID))

    private suspend fun SyncDevice.syncOk() {
        val result = repo.sync()
        assertIs<Result.Ok<Unit>>(result, "$label: $result")
    }

    /** Sends one small change per sync, [count] times, a second apart by the true time. */
    private suspend fun SyncDevice.churn(prefix: String, count: Int) {
        repeat(count) { i ->
            now += 1_000
            db.insertFeed("$prefix$i", now = now)
            syncOk()
        }
    }

    /**
     * Sends [count] new feeds in one change, a second after the last by the true time — enough for the fold
     * threshold — and syncs again a second later, which folds it (a sync folds what its listing showed before it
     * sent); returns the base folded (asserting there is exactly one).
     */
    private suspend fun SyncDevice.foldWithBulk(cloud: FakeCloudStorage, prefix: String, count: Int = 40): TransportFileName {
        val before = basesOf(cloud).toSet()
        now += 1_000
        repeat(count) { i -> db.insertFeed("$prefix$i", now = now) }
        syncOk()
        now += 1_000
        syncOk()
        return basesOf(cloud).filterNot { it in before }.singleOrNull() ?: error("$label folded no base: ${basesOf(cloud)}")
    }

    /**
     * Lets the bases folded so far become [KS_DELTA_GRACE_MS] old by the server's clock, which garbage collection
     * requires of a base it deletes a delta on the account of, and syncs: a collection with nothing new to fold.
     */
    private suspend fun SyncDevice.collectOnceBasesAreOld() {
        now += KS_DELTA_GRACE_MS
        syncOk()
    }

    /** A [CloudStorage] whose listing leaves out the names [hidden] accepts, as a lagging listing would. */
    private class LaggingListing(private val inner: FakeCloudStorage, private val hidden: (String) -> Boolean) : CloudStorage by inner {
        override suspend fun list(prefix: String): Result<List<CloudFileEntry>> = when (val r = inner.list(prefix)) {
            is Result.Ok -> Result.Ok(r.value.filterNot { hidden(it.name) })
            is Result.Err -> r
        }
    }

    /** A [CloudStorage] whose listing reports no server time (age or modification) for the names [unknown] accepts. */
    private class NoServerTimes(private val inner: FakeCloudStorage, private val unknown: (String) -> Boolean) : CloudStorage by inner {
        override suspend fun list(prefix: String): Result<List<CloudFileEntry>> = when (val r = inner.list(prefix)) {
            is Result.Ok -> Result.Ok(r.value.map { if (unknown(it.name)) it.copy(serverAgeMillis = null, serverModifiedMillis = null) else it })
            is Result.Err -> r
        }
    }

    // ---- How long a device has been away ----

    /** A device that has completed a receive, and a base it does not know, planted in its generation since. */
    private suspend fun TestScope.awayFromABase(cloud: FakeCloudStorage, clock: Clock = this@ServerClockSyncTest.clock): SyncDevice {
        cloud.serverClock = { now }
        val a = device("a", cloud, clock)
        a.db.insertFeed("own", now = now)
        a.syncOk()
        now += 1_000
        a.syncOk() // its own base is listed now, so this receive completes
        assertNotNull(a.state(SYNC_STATE_KS_RECEIVED_SERVER_AT))
        cloud.plantBase(generationOf(cloud), ids(), emptyMap(), feedRow("unseen"))
        return a
    }

    private fun generationOf(cloud: FakeCloudStorage) = basesOf(cloud).first().generation

    /** Away for longer than the bases' deltas are sure to stay, though its own clock, set meanwhile, says less. */
    @Test
    fun aLongAbsenceIsSeenWhateverTheDevicesClockWasSetToMeanwhile() = slowTest {
        for ((before, after) in listOf(2 to 0, 0 to -2)) {
            val cloud = FakeCloudStorage()
            var skewDays = before
            val a = awayFromABase(cloud, clock = { now + skewDays * MILLIS_PER_DAY })
            now += 6 * MILLIS_PER_DAY + MILLIS_PER_DAY / 2
            skewDays = after

            a.syncOk()

            assertTrue(a.db.hasFeed("unseen"), "its clock went from $before to $after days off")
        }
    }

    /** The other way round, a clock set forward does not make a short absence a long one. */
    @Test
    fun aShortAbsenceFetchesNoUnknownBaseEvenAfterTheClockWasSetForward() = slowTest {
        val cloud = FakeCloudStorage()
        var skew = 0L
        val a = awayFromABase(cloud, clock = { now + skew })
        now += MILLIS_PER_DAY
        skew = 30 * MILLIS_PER_DAY

        a.syncOk()

        assertFalse(a.db.hasFeed("unseen"))
    }

    @Test
    fun aDeviceIsAwayTooLongJustPastTheGracePeriodMinusTheMargin() = slowTest {
        for ((extra, fetched) in listOf(0L to false, 1L to true)) {
            val cloud = FakeCloudStorage()
            val a = awayFromABase(cloud)
            now += KS_DELTA_GRACE_MS - KS_RECEIVE_STALE_MARGIN_MS + extra

            a.syncOk()

            assertEquals(fetched, a.db.hasFeed("unseen"), "$extra ms past")
        }
    }

    @Test
    fun aListingWithNoServerTimeCountsAsAwayTooLongAndRecordsNothing() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        var unknown = false
        val a = device("a", NoServerTimes(cloud) { unknown })
        a.db.insertFeed("own", now = now)
        a.syncOk()
        now += 1_000
        a.syncOk()
        val recorded = assertNotNull(a.state(SYNC_STATE_KS_RECEIVED_SERVER_AT))
        cloud.plantBase(generationOf(cloud), ids(), emptyMap(), feedRow("unseen"))
        now += 1_000
        unknown = true

        a.syncOk()

        assertTrue(a.db.hasFeed("unseen"))
        assertEquals(recorded, a.state(SYNC_STATE_KS_RECEIVED_SERVER_AT))
    }

    /** A server time before the recorded one proves nothing either. */
    @Test
    fun aServerTimeBeforeTheLastReceivesCountsAsAwayTooLong() = slowTest {
        val cloud = FakeCloudStorage()
        val a = awayFromABase(cloud)
        now -= MILLIS_PER_DAY

        a.syncOk()

        assertTrue(a.db.hasFeed("unseen"))
    }

    @Test
    fun aRecordOfAnEarlierBuildIsNotTrustedAndIsReplacedOnce() = slowTest {
        val cloud = FakeCloudStorage()
        val a = awayFromABase(cloud)
        a.db.sync_stateQueries.delete(SYNC_STATE_KS_RECEIVED_SERVER_AT)
        a.db.sync_stateQueries.upsert(SYNC_STATE_KS_RECEIVED_AT_EARLIER, now.toString())
        now += 1_000

        a.syncOk()

        assertTrue(a.db.hasFeed("unseen"))
        assertNull(a.state(SYNC_STATE_KS_RECEIVED_AT_EARLIER))
        // From then on nothing is fetched beyond what an ordinary sync needs.
        cloud.plantBase(generationOf(cloud), ids(), emptyMap(), feedRow("later"))
        val downloads = cloud.downloadCount
        repeat(3) {
            now += 60_000
            a.syncOk()
        }
        assertEquals(downloads, cloud.downloadCount)
        assertFalse(a.db.hasFeed("later"))
    }

    /** An earlier build's join leaves the record of the generation or identity it left behind. */
    @Test
    fun aRecordOfAnotherGenerationOrIdentityDoesNotCount() = slowTest {
        for (field in 0..1) {
            val cloud = FakeCloudStorage()
            val a = awayFromABase(cloud)
            val parts = checkNotNull(a.state(SYNC_STATE_KS_RECEIVED_SERVER_AT)).split('|').toMutableList()
            parts[field] = ids()
            a.db.sync_stateQueries.upsert(SYNC_STATE_KS_RECEIVED_SERVER_AT, parts.joinToString("|"))
            now += 1_000

            a.syncOk()

            assertTrue(a.db.hasFeed("unseen"), "field $field")
        }
    }

    // ---- A device whose clock runs days behind ----

    /**
     * A delta written by a device whose clock is five days behind carries a creation time five days old. By that time
     * alone, a fold three days later would let its vector imply the delta and garbage collection would delete it at a
     * true age of three days; by the server's clock it is neither implied nor collected before the grace period.
     */
    @Test
    fun aDeltaFromAClockDaysBehindIsNotCollectedBeforeTheGracePeriodAndReachesEveryDevice() = slowTest {
        val lag = 5 * MILLIS_PER_DAY
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        a.syncOk()
        val slow = device("slow", cloud, clock = Clock { now - lag })
        now += 1_000
        slow.syncOk()
        now += 1_000
        slow.db.insertFeed("fs", now = now - lag)
        slow.syncOk()
        val sent = deltasOf(cloud, slow.deviceId())
        assertTrue(sent.isNotEmpty())
        assertTrue(sent.all { it.createdAt <= now - lag }, "named by the device's lagging clock: $sent")

        now += 3 * MILLIS_PER_DAY
        val basesBefore = basesOf(cloud).toSet()
        a.churn("x", 1)

        val folded = basesOf(cloud).filterNot { it in basesBefore }
        assertTrue(folded.isNotEmpty(), "a folds the pending deltas: ${basesOf(cloud)}")
        val coverage = coverageOf(cloud, folded.single())
        assertTrue(sent.all { it.fileName in coverage.covered }, "listed by name, not implied by the vector: $coverage")
        assertTrue(deltasOf(cloud).containsAll(sent), "three days old by the server's clock: not collected: ${deltasOf(cloud)}")
        val b = device("b", cloud)
        b.syncOk()
        assertTrue(b.db.hasFeed("fs"))

        now += 5 * MILLIS_PER_DAY // eight days by the server's clock
        // Only named, they stay until a fold drops their names and implies them by its vector.
        val f = a.foldWithBulk(cloud, "y")

        assertTrue(sent.none { it.fileName in coverageOf(cloud, f).covered }, "the later fold implies them by its vector")
        assertTrue(folded.single() in basesOf(cloud), "the later fold is new: the base that named them stays: ${basesOf(cloud)}")
        assertTrue(deltasOf(cloud).containsAll(sent), "the base implying them is new: not collected yet: ${deltasOf(cloud)}")
        a.collectOnceBasesAreOld()
        assertEquals(listOf(f), basesOf(cloud), "the base that named them went once the later fold was old")
        assertTrue(sent.none { it in deltasOf(cloud) }, "collected in the same collection: ${deltasOf(cloud)}")
        val c = device("c", cloud)
        c.syncOk()
        assertTrue(c.db.hasFeed("fs"))
        assertTrue(c.db.hasFeed("x0"))
        assertTrue(c.db.hasFeed("y0"))
    }

    /**
     * A device whose clock runs [lag] behind the server folds a base: it is dated no later than the device's clock,
     * not by the listing's later server time, so an earlier version — which reads the vector's cutoff against the
     * deltas' creation times alone ([ServerSeen.Unlisted]) — does not imply through it a duplicate the fold never saw
     * created between the device's cutoff and the server's (which it would then collect, losing its change).
     */
    @Test
    fun aBaseFoldedUnderAClockBehindTheServerIsDatedNoLaterThanTheDevicesClock() = slowTest {
        val lag = 2 * MILLIS_PER_DAY
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val deviceClock = Clock { now - lag }
        val a = device("a", cloud, clock = deviceClock)
        a.syncOk()
        a.churn("x", 3) // deltas 2..4
        now += KS_DELTA_GRACE_MS + 3 * MILLIS_PER_DAY
        val basesBefore = basesOf(cloud).toSet()
        a.churn("y", 1)
        val foldedAt = deviceClock.nowMillis()

        val folded = basesOf(cloud).filterNot { it in basesBefore }.single()
        val coverage = coverageOf(cloud, folded)
        assertTrue(coverage.createdAt <= foldedAt, "dated no later than the device's clock: ${coverage.createdAt} > $foldedAt")
        assertEquals(coverage.createdAt, folded.createdAt)
        val self = a.deviceId()
        assertTrue((coverage.vector[self] ?: 0L) >= 2L, "the vector implies delta 2: ${coverage.vector}")

        // A clone's duplicate delta 2 the fold never saw, created between the device's cutoff and the server's.
        val original = TransportFileName(generationOf(cloud), TransportFileKind.DELTA, self, 2, 0L, "0".repeat(12))
        val duplicate = original.copy(createdAt = now - KS_DELTA_GRACE_MS - lag / 2)
        assertTrue(duplicate.createdAt > foldedAt - KS_DELTA_GRACE_MS)
        assertFalse(coverage.covers(duplicate, ServerSeen.Unlisted), "an earlier version's rules do not imply it: $coverage")
    }

    // ---- A generation's first base ----

    /**
     * A first base from a device whose clock runs a year ahead is dated by the server's time, so a later fold takes its place
     * and it is collected — and the sync succeeds, though that date is far in the past by the device's own clock.
     */
    @Test
    fun aFirstBaseFromAClockAheadIsDatedByTheServerAndReplacedByALaterFold() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud, clock = Clock { now + 365 * MILLIS_PER_DAY })
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val first = basesOf(cloud).single()
        assertEquals(now, first.createdAt)
        assertEquals(now, coverageOf(cloud, first).createdAt)

        val b = device("b", cloud)
        b.syncOk()
        b.foldWithBulk(cloud, "x")
        b.collectOnceBasesAreOld()

        assertFalse(first in basesOf(cloud), "${basesOf(cloud)}")
        val c = device("c", cloud)
        c.syncOk()
        assertTrue(c.db.hasFeed("fa") && c.db.hasFeed("x0"))
    }

    @Test
    fun aResetFromAClockAheadDatesItsBaseByTheServer() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud, clock = Clock { now + 365 * MILLIS_PER_DAY })
        a.syncOk()
        val before = basesOf(cloud).toSet()
        now += 1_000

        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())

        assertEquals(now, basesOf(cloud).single { it !in before }.createdAt)
    }

    /** The device's clock where it runs behind — an earlier build judges the date against it — and where no server time is known. */
    @Test
    fun aFirstBaseIsDatedByTheDevicesClockWhenThatIsEarlierOrTheOnlyOne() = slowTest {
        val behind = FakeCloudStorage()
        behind.serverClock = { now }
        device("a", behind, clock = Clock { now - MILLIS_PER_DAY }).syncOk()
        assertEquals(now - MILLIS_PER_DAY, basesOf(behind).single().createdAt)

        val unknown = FakeCloudStorage()
        unknown.serverNowAnswer = { Result.Ok(null) }
        device("b", unknown).syncOk()
        assertEquals(now, basesOf(unknown).single().createdAt)
    }

    @Test
    fun aFailedLookupOfTheServersTimeSendsNothingAndTheNextSyncBeginsAgain() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        cloud.serverNowAnswer = { Result.Err(CloudStorageException("offline")) }
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        assertIs<CloudStorageException>(a.repo.sync().errorOrNull)
        assertTrue(cloud.names().isEmpty())

        cloud.serverNowAnswer = null
        a.syncOk()
        assertEquals(now, basesOf(cloud).single().createdAt)
    }

    // ---- A cloned database's duplicate (device, seq) ----

    /**
     * A copy of [a]'s database, whose listing does not show [a]'s newest base yet, writes its own delta 2 under the
     * shared identity after a fold whose vector implies the original delta 2 — with its clock [lag] behind. The
     * duplicate is not implied, is folded, and a device joining after it would have been collected still receives
     * its change.
     */
    private suspend fun TestScope.aCloneDuplicateReachesALaterDevice(lag: Long) {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        a.syncOk()
        val shared = a.deviceId()
        val copyFile = File.createTempFile("keryx-clone-", ".db").also(tempFiles::add)
        Files.copy(a.file.toPath(), copyFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        a.churn("x", 3) // deltas 2..4 of the shared identity
        now += KS_DELTA_GRACE_MS + MILLIS_PER_DAY
        a.churn("y", 1) // a fold whose vector implies 2..4
        a.collectOnceBasesAreOld() // the old deltas are collected
        val implying = coverageOf(cloud, basesOf(cloud).single())
        assertTrue((implying.vector[shared] ?: 0L) >= 2, "the vector implies the shared identity's delta 2: ${implying.vector}")
        assertTrue(deltasOf(cloud, shared).none { it.number == 2L }, "the original delta 2 was collected")

        val unseen = cloud.names()
        val copy = device(
            "copy", LaggingListing(cloud) { it in unseen }, clock = Clock { now - lag },
            compactionAllowed = { false }, existingDbFile = copyFile,
        )
        copy.db.insertFeed("fc", now = now - lag)
        copy.syncOk()
        val duplicate = deltasOf(cloud, shared).single { it.number == 2L }
        assertEquals(now - lag, duplicate.createdAt)
        // The implying base is older than the grace period by now: a lag beyond twice that dates X before its cutoff.
        if (lag > 2 * KS_DELTA_GRACE_MS) {
            assertTrue(implying.covers(duplicate, ServerSeen.Unlisted), "by the device-time rules alone the vector would imply it")
        }

        a.syncOk()
        assertTrue(duplicate in deltasOf(cloud), "the server saw the duplicate after the vector's cutoff: not covered, not collected")
        val coveringNow = basesOf(cloud).map { coverageOf(cloud, it) }
        assertTrue(coveringNow.any { duplicate.fileName in it.covered }, "a fold lists the duplicate by name: $coveringNow")
        now += KS_DELTA_GRACE_MS + MILLIS_PER_DAY
        a.syncOk()
        a.syncOk()

        val c = device("c", cloud)
        c.syncOk()
        assertTrue(c.db.hasFeed("x0"), "the original delta 2's change")
        assertTrue(c.db.hasFeed("fc"), "the copy's delta 2's change was folded before its file was collected")
    }

    @Test
    fun aCloneDuplicateWrittenUnderACorrectClockReachesALaterDevice() = slowTest {
        aCloneDuplicateReachesALaterDevice(lag = 0)
    }

    @Test
    fun aCloneDuplicateWrittenUnderAClockDaysBehindIsNotImpliedAndReachesALaterDevice() = slowTest {
        aCloneDuplicateReachesALaterDevice(lag = 2 * KS_DELTA_GRACE_MS + 3 * MILLIS_PER_DAY)
    }

    /**
     * A copy [b] of [a]'s database (same device identity), its clock several days behind, sends a duplicate of a `seq`
     * at or below [a]'s `ks_last_seq` after another device's fold — made once the grace period had passed — implies
     * the original by its vector. The duplicate's creation time, written by [b]'s lagging clock, lies before that
     * base's cutoff, so the device-time rules alone ([ServerSeen.Unlisted]) would count it covered; by the server's
     * time it is new, so no base covers it, it is not in [a]'s `sync_applied`, and [a]'s next sync detects the clone
     * and rejoins under a new identity.
     */
    @Test
    fun aCloneDuplicateFromAClockDaysBehindThatABaseImpliesByDeviceTimeMakesTheOriginalRejoin() = slowTest {
        val lag = KS_DELTA_GRACE_MS + 3 * MILLIS_PER_DAY
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val folder = device("folder", cloud)
        folder.syncOk()
        val a = device("a", cloud, compactionAllowed = { false })
        a.syncOk()
        val shared = a.deviceId()
        val copyFile = File.createTempFile("keryx-clone-", ".db").also(tempFiles::add)
        Files.copy(a.file.toPath(), copyFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        a.churn("x", 3)
        val lastSeq = checkNotNull(a.state(SYNC_STATE_KS_LAST_SEQ)).toLong()

        // Another device folds once the grace period has passed: its vector implies a's deltas.
        now += KS_DELTA_GRACE_MS + MILLIS_PER_DAY
        val basesBefore = basesOf(cloud).toSet()
        folder.churn("f", 1)
        val implying = coverageOf(cloud, basesOf(cloud).filterNot { it in basesBefore }.single())
        assertTrue((implying.vector[shared] ?: 0L) >= lastSeq, "the folder's vector implies a's deltas: ${implying.vector}")
        // a learns the base before the duplicate appears (its last receive is stale, so it fetches every base).
        a.syncOk()
        assertTrue(implying.name in SyncBaseCache.decode(a.state(SYNC_STATE_KS_BASES)), "a knows the implying base")
        assertEquals(shared, a.deviceId())

        // The copy, whose listing does not show anything written so far, sends its own delta 2 under the shared identity.
        val unseen = cloud.names()
        val b = device(
            "b", LaggingListing(cloud) { it in unseen }, clock = Clock { now - lag },
            compactionAllowed = { false }, existingDbFile = copyFile,
        )
        now += 1_000
        b.db.insertFeed("fb", now = now - lag)
        b.syncOk()
        val duplicate = deltasOf(cloud, shared).single { it.createdAt == now - lag }
        assertTrue(duplicate.number <= lastSeq, "a seq a already committed: $duplicate, last $lastSeq")
        assertTrue(implying.covers(duplicate, ServerSeen.Unlisted), "by the device-time rules alone the vector implies it")
        assertFalse(implying.covers(duplicate, ServerSeen.Listed(now)), "by the server's time it is new: not implied")
        assertFalse(duplicate.fileName in a.db.sync_bookkeepingQueries.appliedAll().executeAsList(), "a never applied it")

        now += 1_000
        a.syncOk()
        assertNotEquals(shared, a.deviceId(), "the duplicate is a clone's: a rejoins under a new identity")
    }

    // ---- Deltas a base only names ----

    /**
     * A clone's duplicate X of a `(device, seq)` an older base O implies — by the device-time rules only, X's clock
     * days behind — is folded and named by a base E whose folding device's clock is behind, so E is dated before O.
     * Were X collected on E's name alone, the next collection would judge the unlisted name by the device-time rules,
     * let O dominate E and delete it, and a device joining afterwards would get neither X nor E. X stays while only E
     * names it, and goes only once a later fold implies it by its vector and is itself old — which supersedes both O
     * and E in that same collection, before X goes.
     */
    @Test
    fun aCloneDuplicateOnlyABaseDatedEarlierNamesIsNotCollectedAndReachesALaterDevice() = slowTest {
        val lag = 2 * KS_DELTA_GRACE_MS + 3 * MILLIS_PER_DAY
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        a.syncOk()
        val shared = a.deviceId()
        val copyFile = File.createTempFile("keryx-clone-", ".db").also(tempFiles::add)
        Files.copy(a.file.toPath(), copyFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        a.churn("x", 3) // deltas 2..4 of the shared identity
        now += KS_DELTA_GRACE_MS + MILLIS_PER_DAY
        a.churn("y", 1) // O: its vector implies 2..4
        a.collectOnceBasesAreOld() // the originals are collected
        val o = coverageOf(cloud, basesOf(cloud).single())
        assertTrue((o.vector[shared] ?: 0L) >= 2L, "O implies the shared identity's delta 2: ${o.vector}")
        assertTrue(deltasOf(cloud, shared).none { it.number == 2L }, "the original delta 2 was collected")
        val collector = device("collector", cloud)
        collector.syncOk()

        // The copy, whose listing shows nothing written so far, sends X: its own delta 2, created by a clock days behind.
        val unseen = cloud.names()
        val copy = device(
            "copy", LaggingListing(cloud) { it in unseen }, clock = Clock { now - lag },
            compactionAllowed = { false }, existingDbFile = copyFile,
        )
        now += 1_000
        repeat(10) { copy.db.insertFeed("fc$it", now = now - lag) }
        copy.syncOk()
        val x = deltasOf(cloud, shared).single { it.number == 2L }
        assertTrue(o.covers(x, ServerSeen.Unlisted), "by the device-time rules alone O implies X")
        assertFalse(o.covers(x, ServerSeen.Listed(now)), "by the server's time it does not")

        // E: a device whose clock is behind by more than O's age folds O and X, naming X; E is dated before O.
        now += 1_000
        val behind = device("behind", cloud, clock = Clock { now - KS_DELTA_GRACE_MS - MILLIS_PER_DAY })
        behind.syncOk()
        val eName = basesOf(cloud).single { it != TransportFileName.parse(o.name) }
        val e = coverageOf(cloud, eName)
        assertTrue(e.createdAt < o.createdAt, "E is dated before O: ${e.createdAt} >= ${o.createdAt}")
        assertTrue(x.fileName in e.covered, "E names X: $e")
        // In transport format 3, with X unlisted O would dominate E. X is not the copy of (shared, 2) O's chain went
        // through, so E names it as a fork, and O, which does not know it, never dominates E.
        assertTrue(x.fileName in e.forks, "E names X as a fork: $e")
        assertFalse(o.dominates(e) { ServerSeen.Unlisted }, "with X unlisted, O does not dominate E")

        // Past the grace period, garbage collection with nothing to fold, twice.
        now += KS_DELTA_GRACE_MS + MILLIS_PER_DAY
        collector.syncOk()
        collector.syncOk()
        val late = device("late", cloud)
        late.syncOk()
        assertTrue((0 until 10).all { late.db.hasFeed("fc$it") }, "a device joining now receives X's change")
        assertTrue(x in deltasOf(cloud), "X, only named, is not collected: ${deltasOf(cloud)}")
        assertTrue(eName in basesOf(cloud), "E stays: ${basesOf(cloud)}")

        // A later fold keeps naming X as a fork (in transport format 3 it dropped X's name, implied X by its vector, and
        // X was collected once F was old): a clone's duplicate is never implied, so it stays. Once F is old, E and O go
        // in one collection.
        val f = collector.foldWithBulk(cloud, "z")
        val fCoverage = coverageOf(cloud, f)
        assertTrue(x.fileName in fCoverage.forks, "F still names X as a fork: $fCoverage")
        assertFalse(fCoverage.impliesByVector(x, ServerSeen.Listed(x.createdAt + lag)), "F never implies X: $fCoverage")
        assertTrue(eName in basesOf(cloud), "F is new: E stays: ${basesOf(cloud)}")
        assertTrue(x in deltasOf(cloud), "F is new: X is not collected: ${deltasOf(cloud)}")
        collector.collectOnceBasesAreOld()
        assertEquals(listOf(f), basesOf(cloud), "O and E went once F was old")
        assertTrue(x in deltasOf(cloud), "X, a fork, is never collected: ${deltasOf(cloud)}")
        val fresh = device("fresh", cloud)
        fresh.syncOk()
        assertTrue((0 until 10).all { fresh.db.hasFeed("fc$it") }, "X's change")
        assertTrue(fresh.db.hasFeed("x0"), "the original delta 2's change")
    }

    /**
     * The ordinary course: a fold names deltas still within the grace period; past it they stay while only named, and
     * go once a later fold drops their names and implies them by its vector and is itself old. The base that named them
     * goes in that same collection first, while they are still listed, so no base is left naming a deleted delta.
     */
    @Test
    fun aNamedDeltaIsCollectedOnceALaterFoldImpliesItAlongWithTheBaseThatNamedIt() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        var folding = false
        val a = device("a", cloud, compactionAllowed = { folding })
        a.syncOk()
        a.churn("x", 3) // deltas 2..4, not folded yet
        val sent = deltasOf(cloud, a.deviceId())
        assertEquals(3, sent.size, "$sent")
        folding = true
        val e = a.foldWithBulk(cloud, "b")
        assertTrue(sent.all { it.fileName in coverageOf(cloud, e).covered }, "young: named, not implied")

        now += KS_DELTA_GRACE_MS + MILLIS_PER_DAY
        a.syncOk() // garbage collection, with nothing to fold
        assertTrue(deltasOf(cloud).containsAll(sent), "past the grace period but only named: not collected: ${deltasOf(cloud)}")
        assertEquals(listOf(e), basesOf(cloud))

        val f = a.foldWithBulk(cloud, "c")
        val fCoverage = coverageOf(cloud, f)
        assertTrue(sent.none { it.fileName in fCoverage.covered }, "F implies them by its vector instead: $fCoverage")
        assertEquals(listOf(e, f), basesOf(cloud).sortedBy { it.number }, "F is new: the base that named them stays")
        assertTrue(deltasOf(cloud).containsAll(sent), "F is new: not collected yet: ${deltasOf(cloud)}")
        a.collectOnceBasesAreOld()
        assertEquals(listOf(f), basesOf(cloud), "the base that named them went once F was old")
        assertTrue(sent.none { it in deltasOf(cloud) }, "collected in the same collection: ${deltasOf(cloud)}")
        val fresh = device("fresh", cloud)
        fresh.syncOk()
        assertTrue((0 until 3).all { fresh.db.hasFeed("x$it") })
        assertTrue(fresh.db.hasFeed("b0"))
        assertTrue(fresh.db.hasFeed("c0"))
    }

    /**
     * Two copies of one `(device, seq)` — the original and a clone's duplicate — stay named by every later fold, so
     * neither is ever collected, however old; a device joining afterwards finds both named and downloads neither.
     */
    @Test
    fun bothCopiesOfACloneDuplicateStayNamedAndAreNeverCollectedNorDownloadedByALaterDevice() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        var folding = false
        val a = device("a", cloud, compactionAllowed = { folding })
        a.syncOk()
        val shared = a.deviceId()
        val copyFile = File.createTempFile("keryx-clone-", ".db").also(tempFiles::add)
        Files.copy(a.file.toPath(), copyFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        a.churn("x", 3) // deltas 2..4 of the shared identity, not folded yet
        val unseen = cloud.names()
        val copy = device("copy", LaggingListing(cloud) { it in unseen }, compactionAllowed = { false }, existingDbFile = copyFile)
        now += 1_000
        copy.db.insertFeed("fc", now = now)
        copy.syncOk()
        val copies = deltasOf(cloud, shared).filter { it.number == 2L }
        assertEquals(2, copies.size, "the original delta 2 and the copy's: ${deltasOf(cloud)}")

        val collector = device("collector", cloud)
        collector.syncOk()
        val e = collector.foldWithBulk(cloud, "b")
        assertTrue(copies.all { it.fileName in coverageOf(cloud, e).covered }, "both copies named")

        repeat(2) { round ->
            now += KS_DELTA_GRACE_MS + MILLIS_PER_DAY
            val later = coverageOf(cloud, collector.foldWithBulk(cloud, "c$round-"))
            assertTrue(copies.all { it.fileName in later.covered }, "round $round: both copies still named: $later")
            assertTrue(copies.all { it in deltasOf(cloud) }, "round $round: neither copy collected: ${deltasOf(cloud)}")
            collector.collectOnceBasesAreOld()
            assertTrue(copies.all { it in deltasOf(cloud) }, "round $round: neither copy collected once the fold is old: ${deltasOf(cloud)}")
            assertEquals(listOf(TransportFileName.parse(later.name)), basesOf(cloud), "round $round: no base left behind")
        }
        assertTrue(deltasOf(cloud, shared).none { it.number in 3L..4L }, "the deltas after them are implied and collected")

        val downloaded = mutableListOf<String>()
        cloud.downloadHook = { downloaded += it }
        val fresh = device("fresh", cloud)
        fresh.syncOk()
        cloud.downloadHook = null
        assertTrue(copies.none { it.fileName in downloaded }, "neither copy is downloaded: $downloaded")
        assertTrue(fresh.db.hasFeed("fc"), "the duplicate's change, from the base")
        assertTrue((0 until 3).all { fresh.db.hasFeed("x$it") }, "the original's change, from the base")
    }

    // ---- Listings without server times ----

    @Test
    fun withNoServerTimeAtAllNothingIsFoldedOrCollected() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val blind = NoServerTimes(cloud) { true }
        val a = device("a", blind)
        a.syncOk()
        val firstBase = basesOf(cloud).single()

        a.churn("x", 3)
        now += KS_DELTA_GRACE_MS + MILLIS_PER_DAY
        a.churn("y", 1)

        assertEquals(listOf(firstBase), basesOf(cloud), "no server time for the listing: folding is skipped")
        assertEquals(4, deltasOf(cloud).size, "no delta is collected: ${deltasOf(cloud)}")
        val c = device("c", blind)
        c.syncOk()
        assertTrue((0 until 3).all { c.db.hasFeed("x$it") })
        assertTrue(c.db.hasFeed("y0"))
    }

    @Test
    fun aDeltaWhoseServerTimeIsUnknownStaysNamedAndIsNotCollected() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        // Delta 2 of every device is listed without a server time.
        val partial = NoServerTimes(cloud) { name ->
            TransportFileName.parse(name)?.let { it.kind == TransportFileKind.DELTA && it.number == 2L } == true
        }
        val a = device("a", partial)
        a.syncOk()
        a.churn("x", 3) // deltas 2..4
        val unknown = deltasOf(cloud).single { it.number == 2L }
        now += KS_DELTA_GRACE_MS + MILLIS_PER_DAY
        a.churn("y", 1)

        // The vector cannot extend over the delta of unknown age, so neither over the deltas after it: all three stay
        // named, and a delta only named is not collected.
        val kept = deltasOf(cloud).filter { it.number <= 4L }
        assertEquals(listOf(2L, 3L, 4L), kept.map { it.number }.sorted(), "the delta of unknown age and those after it stay: ${deltasOf(cloud)}")
        // The latest fold (the bases it supersedes stay while it is new).
        val base = coverageOf(cloud, basesOf(cloud).maxBy { it.number })
        assertTrue(kept.all { it.fileName in base.covered }, "their names stay listed: $base")
        assertTrue((base.vector[a.deviceId()] ?: 0L) < 2L, "the vector does not extend over it: ${base.vector}")
        val c = device("c", partial)
        c.syncOk()
        assertTrue((0 until 3).all { c.db.hasFeed("x$it") })
        assertTrue(c.db.hasFeed("y0"))
    }

    // ---- Bases an earlier version built ----

    /**
     * Builds, as an earlier version would, a base of every base and delta now in [cloud] — dated by that device's
     * clock ([createdAt]) and finalized by the device-time rules alone (no listed server time) — and stores it.
     */
    private fun plantOldRuleBase(cloud: FakeCloudStorage, device: String, createdAt: Long): TransportFileName {
        val meta = TransportMeta(generationOf(cloud), TransportFileKind.BASE, device, 1, createdAt)
        val acc = File.createTempFile("keryx-old-base-", ".db")
        try {
            TransportFiles.createEmpty(acc.absolutePath, meta)
            val inputs = cloud.transportNames().sortedBy { it.kind != TransportFileKind.BASE }
            for (input in inputs) {
                val plain = SyncFiles.gunzip(checkNotNull(cloud.bytesOf(input.fileName)))
                try {
                    TransportFiles.fold(acc.absolutePath, plain.absolutePath, input, extendVector = false)
                } finally {
                    plain.delete()
                }
            }
            // The device-time rules alone: every folded delta listed as seen by the server long before any cutoff, so
            // its server time never stops the vector (and the copies it went through are kept as seen, as a fold
            // with a listing keeps them).
            val listed = inputs.filter { it.kind == TransportFileKind.DELTA }.associate { it.fileName to 0L }
            TransportFiles.finalizeBase(acc.absolutePath, serverModified = listed)
            val name = meta.fileName(SyncFiles.sha256Hex(acc).take(12))
            cloud.put(name.fileName, SyncFiles.gzip(acc))
            return name
        } finally {
            acc.delete()
        }
    }

    /**
     * Garbage collection as an earlier version runs it, at its device's time [deviceNow]: a base another dominates
     * and a delta a base covers and created at least the grace period ago, all by the device-time rules alone.
     */
    private fun collectByOldRules(cloud: FakeCloudStorage, deviceNow: Long) {
        val unlisted: (TransportFileName) -> ServerSeen = { ServerSeen.Unlisted }
        val bases = basesOf(cloud).map { coverageOf(cloud, it) }
        val deleted = mutableSetOf<String>()
        for (base in bases.sortedBy { it.name }) {
            if (bases.any { it.name !in deleted && it.dominates(base, unlisted) }) {
                cloud.files.remove(base.name)
                deleted += base.name
            }
        }
        val alive = bases.filter { it.name !in deleted }
        for (delta in deltasOf(cloud)) {
            if (alive.any { coveredBeforeByOldRules(it, delta, deviceNow - KS_DELTA_GRACE_MS) }) cloud.files.remove(delta.fileName)
        }
    }

    /**
     * Whether an earlier version lets [base] collect [delta] at [cutoff]: covered by the device-time rules, by name or
     * by vector, and created at or before [cutoff] — by the time in its name when implied, by the recorded time (or
     * the base's own when unknown) when named.
     */
    private fun coveredBeforeByOldRules(base: BaseCoverage, delta: TransportFileName, cutoff: Long): Boolean {
        if (!base.covers(delta, ServerSeen.Unlisted)) return false
        if (delta.fileName !in base.covered) return delta.createdAt <= cutoff
        return (base.covered[delta.fileName] ?: base.createdAt) <= cutoff
    }

    /**
     * A device's own delta, which a base an earlier version built implies by the device-time rules but not by the
     * server's (its folding device's clock behind), is hidden for a while by a lagging listing. Not yet old by the
     * device's own clock, its name stays in `sync_applied` meanwhile, so listed again it is still this device's own —
     * not a clone's, even though the strict rule does not count it covered — and the device keeps its identity rather
     * than rejoining.
     */
    @Test
    fun anOwnDeltaPrunedWhileUnlistedIsNotTakenForACloneOnceListedAgain() = slowTest {
        val lag = MILLIS_PER_DAY
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        a.syncOk()
        var hidden = emptySet<String>()
        val slow = device("slow", LaggingListing(cloud) { it in hidden }, clock = Clock { now - lag }, compactionAllowed = { false })
        now += 1_000
        slow.syncOk()
        now += 1_000
        val sentAt = now
        slow.db.insertFeed("fs", now = now - lag)
        slow.syncOk()
        val self = slow.deviceId()
        val own = deltasOf(cloud, self).single()

        // An earlier version, its clock behind, folds it at the true time sentAt + grace but dated
        // sentAt + grace - 1 s: its cutoff lies between the delta's creation time and its server time. By the
        // sending device's clock the delta is then only `grace` old, short of grace + the stale margin.
        now = sentAt + KS_DELTA_GRACE_MS
        val old = coverageOf(cloud, plantOldRuleBase(cloud, ids(), createdAt = sentAt + KS_DELTA_GRACE_MS - 1_000))
        assertTrue(old.covers(own, ServerSeen.Unlisted), "implied by the device-time rules: $old")
        assertFalse(old.covers(own, ServerSeen.Listed(sentAt)), "not implied by the server's time: $old")

        hidden = setOf(own.fileName)
        slow.syncOk()
        assertTrue(slow.db.sync_bookkeepingQueries.appliedAll().executeAsList().contains(own.fileName), "kept in sync_applied while unlisted")

        hidden = emptySet()
        slow.syncOk()
        assertEquals(self, slow.deviceId(), "the device's own delta listed again is not a clone's: no rejoin")
    }

    /**
     * An unlisted delta of this device's own, which a known base covers, stays in `sync_applied` until it is
     * [KS_DELTA_GRACE_MS] + [KS_RECEIVE_STALE_MARGIN_MS] old by this device's own clock — 1 ms short of that it stays,
     * with the clock set back (a negative age) it stays, and at that age it leaves.
     */
    @Test
    fun anOwnUnlistedDeltaStaysInSyncAppliedUntilOldByTheDevicesOwnClock() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val folder = device("folder", cloud)
        folder.syncOk()
        var ownNow = now
        var hidden = emptySet<String>()
        val a = device("a", LaggingListing(cloud) { it in hidden }, clock = Clock { ownNow }, compactionAllowed = { false })
        now += 1_000
        ownNow = now
        a.syncOk()
        now += 1_000
        ownNow = now
        a.db.insertFeed("a0", now = now)
        a.syncOk()
        val self = a.deviceId()
        val own = deltasOf(cloud, self).single()
        fun applied() = a.db.sync_bookkeepingQueries.appliedAll().executeAsList()
        assertTrue(own.fileName in applied())

        // Another device folds once the grace period has passed by the true time; its vector implies the delta
        // without naming it (a name a known base names explicitly would stay for that reason instead).
        now = own.createdAt + KS_DELTA_GRACE_MS + MILLIS_PER_DAY
        val basesBefore = basesOf(cloud).toSet()
        folder.churn("f", 1)
        val base = coverageOf(cloud, basesOf(cloud).filterNot { it in basesBefore }.single())
        assertTrue(base.covers(own, ServerSeen.Unlisted), "the vector implies it: $base")
        assertFalse(own.fileName in base.covered, "not named explicitly: $base")
        hidden = setOf(own.fileName)

        val prunableAt = own.createdAt + KS_DELTA_GRACE_MS + KS_RECEIVE_STALE_MARGIN_MS

        ownNow = prunableAt - 1
        a.syncOk()
        assertTrue(
            SyncBaseCache.decode(a.state(SYNC_STATE_KS_BASES))[base.name]?.covers(own, ServerSeen.Unlisted) == true,
            "a knows a base that covers its delta",
        )
        assertTrue(own.fileName in applied(), "1 ms short of the age: kept")

        ownNow = own.createdAt - MILLIS_PER_DAY // the device's clock set back: a negative age
        a.syncOk()
        assertTrue(own.fileName in applied(), "a negative age: kept")

        ownNow = prunableAt
        a.syncOk()
        assertFalse(own.fileName in applied(), "old by the device's own clock and covered by a known base: dropped")
        assertEquals(self, a.deviceId())
    }

    // ---- The listed server time of this device's own deltas (`ks_own_listed`) ----

    /** [SYNC_STATE_KS_OWN_LISTED], decoded. */
    private fun SyncDevice.ownListed(): Map<String, Long?> = OwnListedRecord.decode(state(SYNC_STATE_KS_OWN_LISTED))

    private fun SyncDevice.applied(): List<String> = db.sync_bookkeepingQueries.appliedAll().executeAsList()

    /** A [CloudStorage] whose listing passes through [rewrite] (a test changes it between syncs). */
    private class RewrittenListing(private val inner: FakeCloudStorage, var rewrite: (List<CloudFileEntry>) -> List<CloudFileEntry> = { it }) :
        CloudStorage by inner {
        override suspend fun list(prefix: String): Result<List<CloudFileEntry>> = when (val r = inner.list(prefix)) {
            is Result.Ok -> Result.Ok(rewrite(r.value))
            is Result.Err -> r
        }
    }

    /** A device whose clock runs [lag] behind the server, with one delta of its own sent at the true time it returns. */
    private class SentBehind(val slow: SyncDevice, val own: TransportFileName, val sentAt: Long)

    private suspend fun TestScope.sendBehind(lag: Long, cloud: FakeCloudStorage, hidden: (String) -> Boolean): SentBehind {
        val slow = device("slow", LaggingListing(cloud, hidden), clock = Clock { now - lag }, compactionAllowed = { false })
        now += 1_000
        slow.syncOk()
        now += 1_000
        val sentAt = now
        slow.db.insertFeed("fs", now = now - lag)
        slow.syncOk()
        val own = deltasOf(cloud, slow.deviceId()).single()
        assertEquals(sentAt - lag, own.createdAt, "named by the device's lagging clock")
        return SentBehind(slow, own, sentAt)
    }

    /**
     * This device's clock runs a day behind the server. A base an earlier version built covers its own delta by the
     * device-time rules but not by the server time a listing showed the delta with. Once the delta is
     * [KS_DELTA_GRACE_MS] + [KS_RECEIVE_STALE_MARGIN_MS] old by the device's own clock, a passing listing lag hides it:
     * its name stays in `sync_applied` (that base does not cover it at its recorded server time), so listed again it
     * is still this device's own, not a clone's, and the device keeps its identity.
     */
    @Test
    fun anOwnDeltaOldByTheDevicesClockThatABaseCoversOnlyByDeviceTimeIsNotTakenForACloneAfterAListingLag() = slowTest {
        val lag = MILLIS_PER_DAY
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        device("a", cloud).syncOk()
        var hidden = emptySet<String>()
        val sent = sendBehind(lag, cloud) { it in hidden }
        val slow = sent.slow
        val own = sent.own
        val sentAt = sent.sentAt
        val self = slow.deviceId()

        // The earlier version's base: its cutoff (sentAt - 1 s) lies between the delta's creation time and its server time.
        now = sentAt + KS_DELTA_GRACE_MS
        val old = coverageOf(cloud, plantOldRuleBase(cloud, ids(), createdAt = sentAt + KS_DELTA_GRACE_MS - 1_000))
        assertTrue(old.covers(own, ServerSeen.Unlisted), "implied by the device-time rules: $old")
        assertFalse(old.covers(own, ServerSeen.Listed(sentAt)), "not implied at its server time: $old")
        assertFalse(own.fileName in old.covered, "implied by the vector, not named: $old")
        slow.syncOk()
        assertTrue(old.name in SyncBaseCache.decode(slow.state(SYNC_STATE_KS_BASES)), "slow knows the base")
        assertEquals(sentAt, slow.ownListed()[own.fileName], "the listing showed the delta at its server time")

        // Old enough by the device's own clock; a lagging listing hides the delta.
        now = sentAt + KS_DELTA_GRACE_MS + KS_RECEIVE_STALE_MARGIN_MS
        assertEquals(KS_DELTA_GRACE_MS + KS_RECEIVE_STALE_MARGIN_MS, (now - lag) - own.createdAt)
        hidden = setOf(own.fileName)
        slow.syncOk()
        assertTrue(own.fileName in slow.applied(), "not covered at its recorded server time: kept in sync_applied")
        assertEquals(sentAt, slow.ownListed()[own.fileName], "its record stays with it")

        hidden = emptySet()
        slow.syncOk()
        assertEquals(self, slow.deviceId(), "the device's own delta listed again is not a clone's: no rejoin")
        assertTrue(own.fileName in slow.applied())
    }

    /**
     * The same delta, once a base covers it at the server time a listing showed it with: it stays in `sync_applied`
     * until it is [KS_DELTA_GRACE_MS] + [KS_RECEIVE_STALE_MARGIN_MS] old by the device's own clock — 1 ms short, kept —
     * and at that age its name and its record leave together.
     */
    @Test
    fun anOwnDeltaAndItsRecordLeaveOnceABaseCoversItAtItsListedServerTimeAndItIsOld() = slowTest {
        val lag = MILLIS_PER_DAY
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val folder = device("folder", cloud)
        folder.syncOk()
        var hidden = emptySet<String>()
        val sent = sendBehind(lag, cloud) { it in hidden }
        val slow = sent.slow
        val own = sent.own
        val self = slow.deviceId()
        now += 1_000
        slow.syncOk()
        assertEquals(sent.sentAt, slow.ownListed()[own.fileName])

        now = sent.sentAt + KS_DELTA_GRACE_MS + 1_000
        val basesBefore = basesOf(cloud).toSet()
        folder.churn("f", 1)
        val base = coverageOf(cloud, basesOf(cloud).filterNot { it in basesBefore }.single())
        assertTrue(base.covers(own, ServerSeen.Listed(sent.sentAt)), "covered at its listed server time: $base")
        assertFalse(own.fileName in base.covered, "implied by the vector, not named: $base")
        hidden = setOf(own.fileName)

        val prunableAt = sent.sentAt + KS_DELTA_GRACE_MS + KS_RECEIVE_STALE_MARGIN_MS // own age = grace + margin
        now = prunableAt - 1
        slow.syncOk()
        assertTrue(base.name in SyncBaseCache.decode(slow.state(SYNC_STATE_KS_BASES)), "slow knows the base")
        assertTrue(own.fileName in slow.applied(), "1 ms short of the age by the device's clock: kept")
        assertEquals(sent.sentAt, slow.ownListed()[own.fileName])

        now = prunableAt
        slow.syncOk()
        assertFalse(own.fileName in slow.applied(), "covered at its recorded server time and old: dropped")
        assertFalse(own.fileName in slow.ownListed(), "its record leaves with it")
        assertEquals(null, slow.state(SYNC_STATE_KS_OWN_LISTED), "an empty record is not stored")
        assertEquals(self, slow.deviceId())
    }

    /**
     * An own delta no listing ever showed with a server time (hidden from the moment it was sent) has no record: it is
     * judged by the device-time rules alone, so a base that covers it only by device time lets it leave once it is
     * old by the device's own clock, rather than keeping it in `sync_applied` for good.
     */
    @Test
    fun anOwnDeltaNeverListedWithAServerTimeFallsBackToTheDeviceTimeRules() = slowTest {
        val lag = MILLIS_PER_DAY
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        device("a", cloud).syncOk()
        var hideOwn = false
        lateinit var ownName: String
        val sent = sendBehind(lag, cloud) { hideOwn && it == ownName }
        val slow = sent.slow
        val own = sent.own
        ownName = own.fileName
        hideOwn = true

        now = sent.sentAt + KS_DELTA_GRACE_MS
        val old = coverageOf(cloud, plantOldRuleBase(cloud, ids(), createdAt = sent.sentAt + KS_DELTA_GRACE_MS - 1_000))
        assertTrue(old.covers(own, ServerSeen.Unlisted))
        assertFalse(old.covers(own, ServerSeen.Listed(sent.sentAt)))
        slow.syncOk()
        assertTrue(own.fileName in slow.applied(), "not old enough by the device's clock: kept")
        assertTrue(slow.ownListed().isEmpty(), "never listed: no record")

        now = sent.sentAt + KS_DELTA_GRACE_MS + KS_RECEIVE_STALE_MARGIN_MS
        slow.syncOk()
        assertFalse(own.fileName in slow.applied(), "no record: the device-time rules let it leave")
        assertEquals(sent.slow.deviceId(), slow.deviceId())
    }

    /**
     * The delta of [anOwnDeltaNeverListedWithAServerTimeFallsBackToTheDeviceTimeRules], once it has left `sync_applied`,
     * listed again — with its server time, which the base covering it by device time alone does not reach, or with
     * none: it is still the file this device wrote (`ks_own_written`, the exact name), not a clone's, and the device
     * keeps its identity rather than rejoining.
     */
    @Test
    fun anOwnDeltaThatLeftSyncAppliedIsNotTakenForACloneWhenListedAgain() = slowTest {
        for (withTime in listOf(true, false)) {
            ownDeltaListedAgainAfterLeavingSyncApplied(withTime)
        }
    }

    private suspend fun TestScope.ownDeltaListedAgainAfterLeavingSyncApplied(withTime: Boolean) {
        val lag = MILLIS_PER_DAY
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        device("a", cloud).syncOk()
        var hideOwn = false
        var dropTime = false
        lateinit var ownName: String
        val slow = device("slow", object : CloudStorage by cloud {
            override suspend fun list(prefix: String): Result<List<CloudFileEntry>> = when (val r = cloud.list(prefix)) {
                is Result.Ok -> Result.Ok(
                    r.value.filterNot { hideOwn && it.name == ownName }
                        .map { if (dropTime && it.name == ownName) it.copy(serverAgeMillis = null, serverModifiedMillis = null) else it },
                )
                is Result.Err -> r
            }
        }, clock = Clock { now - lag }, compactionAllowed = { false })
        now += 1_000
        slow.syncOk()
        now += 1_000
        val sentAt = now
        slow.db.insertFeed("fs", now = now - lag)
        slow.syncOk()
        val own = deltasOf(cloud, slow.deviceId()).single()
        val sent = SentBehind(slow, own, sentAt)
        ownName = own.fileName
        val self = slow.deviceId()
        hideOwn = true

        now = sent.sentAt + KS_DELTA_GRACE_MS
        val old = coverageOf(cloud, plantOldRuleBase(cloud, ids(), createdAt = sent.sentAt + KS_DELTA_GRACE_MS - 1_000))
        assertFalse(old.covers(own, ServerSeen.Listed(sent.sentAt)))
        assertFalse(old.covers(own, ServerSeen.Listed(null)))
        slow.syncOk()
        now = sent.sentAt + KS_DELTA_GRACE_MS + KS_RECEIVE_STALE_MARGIN_MS
        slow.syncOk()
        assertFalse(own.fileName in slow.applied(), "withTime=$withTime: left sync_applied by the device-time rules")

        hideOwn = false
        dropTime = !withTime
        now += 1_000
        slow.syncOk()
        assertEquals(self, slow.deviceId(), "withTime=$withTime: its own file listed again is not a clone's: no rejoin")
        assertTrue(cloud.names().contains(own.fileName))
    }

    /**
     * A known listed base naming as a fork a delta this device wrote, whose name has left `sync_applied` (old, and covered
     * by a base at its listed server time) and is listed again, then found gone by the receive's downloads together with
     * that base (both collected in between), so it is still out of `sync_applied` when the fork check runs: that copy is
     * this device's own, so the fork does not make it rejoin.
     */
    @Test
    fun aForkNamingAnOwnDeltaThatLeftSyncAppliedDoesNotMakeTheDeviceRejoin() = slowTest {
        val lag = MILLIS_PER_DAY
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val folder = device("folder", cloud)
        folder.syncOk()
        var hidden = emptySet<String>()
        val sent = sendBehind(lag, cloud) { it in hidden }
        val slow = sent.slow
        val own = sent.own
        val self = slow.deviceId()
        now += 1_000
        slow.syncOk()

        now = sent.sentAt + KS_DELTA_GRACE_MS + 1_000
        folder.churn("f", 1)
        hidden = setOf(own.fileName)
        now = sent.sentAt + KS_DELTA_GRACE_MS + KS_RECEIVE_STALE_MARGIN_MS
        slow.syncOk()
        assertFalse(own.fileName in slow.applied(), "covered at its recorded server time and old: dropped")

        // A listed base, known to the device, naming the own delta as a fork.
        val fork = plantBaseWithFork(cloud, ids(), createdAt = now, fork = own.fileName)
        val forkCoverage = coverageOf(cloud, fork)
        assertTrue(own.fileName in forkCoverage.forks, "$forkCoverage")
        val bases = SyncBaseCache.decode(slow.state(SYNC_STATE_KS_BASES)).values + forkCoverage
        slow.db.sync_stateQueries.upsert(SYNC_STATE_KS_BASES, SyncBaseCache.encode(bases))

        hidden = emptySet()
        assertTrue(own.fileName in cloud.names(), "the own delta is still there")
        // Listed again, then — with the base naming it — collected by another device before the receive downloads them:
        // both found gone, the delta stays out of `sync_applied` when the fork check runs, the base still known.
        cloud.downloadHook = { name ->
            if (name == own.fileName || name == fork.fileName) {
                cloud.files.remove(own.fileName)
                cloud.files.remove(fork.fileName)
            }
        }
        now += 1_000
        slow.syncOk()
        cloud.downloadHook = null
        assertEquals(self, slow.deviceId(), "its own copy named as a fork is not a clone's: no rejoin")
    }

    /** [plantOldRuleBase], with [fork] named in it as a fork. */
    private fun plantBaseWithFork(cloud: FakeCloudStorage, device: String, createdAt: Long, fork: String): TransportFileName {
        val planted = plantOldRuleBase(cloud, device, createdAt)
        val plain = SyncFiles.gunzip(checkNotNull(cloud.bytesOf(planted.fileName)))
        try {
            java.sql.DriverManager.getConnection("jdbc:sqlite:${plain.absolutePath}").use { c ->
                c.createStatement().use { st ->
                    st.executeUpdate("INSERT OR REPLACE INTO ks_covered (name, created_at, fork) VALUES ('$fork', NULL, 1)")
                }
            }
            cloud.files.remove(planted.fileName)
            val name = TransportMeta(planted.generation, TransportFileKind.BASE, planted.device, planted.number, planted.createdAt)
                .fileName(SyncFiles.sha256Hex(plain).take(12))
            cloud.put(name.fileName, SyncFiles.gzip(plain))
            return name
        } finally {
            plain.delete()
        }
    }

    /**
     * The record holds the latest server time any listing showed a delta with: a second copy listed later raises it,
     * and a later listing showing only the earlier copy does not lower it.
     */
    @Test
    fun theRecordKeepsTheLatestServerTimeAcrossListingsAndCopies() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val listing = RewrittenListing(cloud)
        val a = device("a", listing, compactionAllowed = { false })
        a.syncOk()
        now += 1_000
        val sentAt = now
        a.db.insertFeed("a0", now = now)
        a.syncOk()
        val own = deltasOf(cloud, a.deviceId()).single()
        assertTrue(a.ownListed().isEmpty(), "not listed yet when sent")

        now += 1_000
        a.syncOk()
        assertEquals(mapOf(own.fileName to sentAt), a.ownListed())

        // A second copy of the same name, modified 5 s later by the server's clock (as Google Drive can hold).
        val later = sentAt + 5_000
        listing.rewrite = { entries ->
            entries.flatMap { e ->
                if (e.name != own.fileName) {
                    listOf(e)
                } else {
                    listOf(e, e.copy(rev = e.rev + "-dup", serverModifiedMillis = later, serverAgeMillis = now - later))
                }
            }
        }
        now += 1_000
        a.syncOk()
        assertEquals(mapOf(own.fileName to later), a.ownListed(), "the latest of the copies")

        listing.rewrite = { it }
        now += 1_000
        a.syncOk()
        assertEquals(mapOf(own.fileName to later), a.ownListed(), "an earlier server time does not lower it")
        assertTrue(own.fileName in a.applied())
    }

    /**
     * A device with one delta of its own, sent at the returned time, whose listing passes through the returned
     * [RewrittenListing]. The device folds nothing, and no other device does either.
     */
    private suspend fun TestScope.sendRewritten(cloud: FakeCloudStorage): Triple<SyncDevice, RewrittenListing, Pair<TransportFileName, Long>> {
        device("a", cloud).syncOk()
        val listing = RewrittenListing(cloud)
        val own = device("own", listing, compactionAllowed = { false })
        now += 1_000
        own.syncOk()
        now += 1_000
        val sentAt = now
        own.db.insertFeed("fo", now = now)
        own.syncOk()
        return Triple(own, listing, deltasOf(cloud, own.deviceId()).single() to sentAt)
    }

    /**
     * Every listed copy of an own delta shows no server time. Step 2 takes such a name, listed again, as one no vector
     * implies ([ServerSeen.ofCopies]), so the record keeps it as unknown: a base covering it only by its vector does not
     * let it leave `sync_applied` once it is old and a listing lag hides it, and listed again it is still this device's
     * own — no rejoin.
     */
    @Test
    fun anOwnDeltaListedWithoutAServerTimeStaysInSyncAppliedAndIsNotTakenForACloneWhenListedAgain() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val (own, listing, sent) = sendRewritten(cloud)
        val (delta, sentAt) = sent
        val self = own.deviceId()
        var hidden = false
        listing.rewrite = { entries ->
            entries.filterNot { hidden && it.name == delta.fileName }
                .map { if (it.name == delta.fileName) it.copy(serverModifiedMillis = null, serverAgeMillis = null) else it }
        }

        now = sentAt + KS_DELTA_GRACE_MS
        val base = coverageOf(cloud, plantOldRuleBase(cloud, ids(), createdAt = sentAt + KS_DELTA_GRACE_MS))
        assertTrue(base.covers(delta, ServerSeen.Unlisted), "implied by its vector: $base")
        assertFalse(base.covers(delta, ServerSeen.Listed(null)), "not with an unknown server time: $base")
        assertFalse(delta.fileName in base.covered, "not named: $base")
        own.syncOk()
        assertTrue(base.name in SyncBaseCache.decode(own.state(SYNC_STATE_KS_BASES)), "the device knows the base")
        assertEquals(mapOf<String, Long?>(delta.fileName to null), own.ownListed(), "recorded as listed with an unknown time")

        now = sentAt + KS_DELTA_GRACE_MS + KS_RECEIVE_STALE_MARGIN_MS
        hidden = true
        own.syncOk()
        assertTrue(delta.fileName in own.applied(), "no vector implies an unknown time: kept")
        assertEquals(mapOf<String, Long?>(delta.fileName to null), own.ownListed(), "its record stays with it")

        hidden = false
        now += 1_000
        own.syncOk()
        assertEquals(self, own.deviceId(), "listed again with no server time, it is still its own: no rejoin")
        assertTrue(delta.fileName in own.applied())
    }

    /**
     * Two copies of an own delta's name, one with a server time a base's vector reaches and one without: the record
     * turns unknown and stays so when a later listing shows only the timed copy, so the name is not dropped through
     * the timed copy's time, and listed again with both copies it is not taken for a clone's.
     */
    @Test
    fun anOwnDeltaWithOneCopyOfUnknownServerTimeIsRecordedAsUnknownForGood() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val (own, listing, sent) = sendRewritten(cloud)
        val (delta, sentAt) = sent
        val self = own.deviceId()
        now += 1_000
        own.syncOk()
        assertEquals(mapOf<String, Long?>(delta.fileName to sentAt), own.ownListed(), "one copy, at its server time")

        val untimedCopy: (List<CloudFileEntry>) -> List<CloudFileEntry> = { entries ->
            entries.flatMap { e ->
                if (e.name != delta.fileName) {
                    listOf(e)
                } else {
                    listOf(e, e.copy(rev = e.rev + "-dup", serverModifiedMillis = null, serverAgeMillis = null))
                }
            }
        }
        listing.rewrite = untimedCopy
        now += 1_000
        own.syncOk()
        assertEquals(mapOf<String, Long?>(delta.fileName to null), own.ownListed(), "a copy of unknown time: unknown")

        listing.rewrite = { it }
        now += 1_000
        own.syncOk()
        assertEquals(mapOf<String, Long?>(delta.fileName to null), own.ownListed(), "sticky: the timed copy alone does not restore a time")

        now = sentAt + KS_DELTA_GRACE_MS
        val base = coverageOf(cloud, plantOldRuleBase(cloud, ids(), createdAt = sentAt + KS_DELTA_GRACE_MS))
        assertTrue(base.covers(delta, ServerSeen.Listed(sentAt)), "the timed copy alone is implied: $base")
        assertFalse(base.covers(delta, ServerSeen.Listed(null)), "both copies are not: $base")
        own.syncOk()
        assertTrue(base.name in SyncBaseCache.decode(own.state(SYNC_STATE_KS_BASES)), "the device knows the base")

        now = sentAt + KS_DELTA_GRACE_MS + KS_RECEIVE_STALE_MARGIN_MS
        listing.rewrite = { entries -> entries.filterNot { it.name == delta.fileName } }
        own.syncOk()
        assertTrue(delta.fileName in own.applied(), "no vector implies an unknown time: kept")

        listing.rewrite = untimedCopy
        now += 1_000
        own.syncOk()
        assertEquals(self, own.deviceId(), "listed again with both copies, it is still its own: no rejoin")
        assertTrue(delta.fileName in own.applied())
    }

    /** Joining another generation clears the records of own names (listed times, names written) together with `sync_applied`. */
    @Test
    fun joiningAGenerationClearsTheRecords() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        a.syncOk()
        now += 1_000
        a.db.insertFeed("a0", now = now)
        a.syncOk()
        now += 1_000
        a.syncOk()
        assertTrue(a.ownListed().isNotEmpty(), "recorded before the join")
        val writtenBefore = a.ownWritten()
        assertTrue(deltasOf(cloud, a.deviceId()).all { it.fileName in writtenBefore }, "every own delta is recorded as written")

        val newGeneration = ids()
        now += 1_000
        val (base, bytes) = SyncFiles.transportFile(TransportMeta(newGeneration, TransportFileKind.BASE, ids(), 1, now), feedRow("fx"))
        cloud.put(base.fileName, bytes)
        cloud.put(SYNC_POINTER_PATH, SyncPointer.encode(newGeneration).encodeToByteArray())
        a.syncOk()

        assertEquals(newGeneration, a.state(SYNC_STATE_KS_GENERATION))
        assertEquals(null, a.state(SYNC_STATE_KS_OWN_LISTED), "cleared by the join")
        assertTrue(a.ownWritten().none { it in writtenBefore }, "the names written in the old generation are cleared by the join")
        assertTrue(a.ownWritten().all { TransportFileName.parse(it)?.generation == newGeneration }, "${a.ownWritten()}")
    }

    /** [SYNC_STATE_KS_OWN_WRITTEN], decoded. */
    private fun SyncDevice.ownWritten(): Set<String> =
        state(SYNC_STATE_KS_OWN_WRITTEN)?.split('\n')?.filterTo(mutableSetOf()) { it.isNotEmpty() } ?: emptySet()

    /**
     * An earlier version's device, its clock two days ahead, folds everything into a base dated by its clock and
     * collects by the device-time rules, while this version folds and collects by the server's. A device that was away
     * and one joining afterwards still receive every change, and once this version's base is dated no earlier than
     * the old one, it dominates and replaces it.
     */
    @Test
    fun aBaseAnEarlierVersionBuiltByItsDeviceClockLosesNoChange() = slowTest {
        val ahead = 2 * MILLIS_PER_DAY
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        a.syncOk()
        val away = device("away", cloud)
        away.syncOk()
        a.churn("x", 3)

        val old = plantOldRuleBase(cloud, ids(), createdAt = now + ahead)
        now += 1_000
        a.churn("y", 1)
        assertTrue(old in basesOf(cloud), "this version's base, dated earlier, does not dominate the old one: ${basesOf(cloud)}")

        // The old device, a day before the grace period passes by the true time, collects by its clock.
        now += KS_DELTA_GRACE_MS - MILLIS_PER_DAY
        collectByOldRules(cloud, deviceNow = now + ahead)
        assertTrue(deltasOf(cloud).none { it.number in 2L..4L }, "the old device collected the x deltas: ${deltasOf(cloud)}")

        now += 3 * MILLIS_PER_DAY
        a.churn("z", 1)
        a.syncOk()
        assertTrue(old in basesOf(cloud), "the base dated after the old one is new: the old one stays: ${basesOf(cloud)}")
        a.collectOnceBasesAreOld()
        assertFalse(old in basesOf(cloud), "a base dated after the old one dominates it once it is old: ${basesOf(cloud)}")

        away.syncOk()
        val c = device("c", cloud)
        c.syncOk()
        for (d in listOf(away, c)) {
            assertTrue((0 until 3).all { d.db.hasFeed("x$it") }, d.label)
            assertTrue(d.db.hasFeed("y0"), d.label)
            assertTrue(d.db.hasFeed("z0"), d.label)
        }
    }

    // ---- A base's creation shown late in another device's listing ----

    /** A [CloudStorage] whose deletes of the names [failing] accepts fail, as a transient error would. */
    private class FailingDelete(private val inner: FakeCloudStorage, private val failing: (String) -> Boolean) : CloudStorage by inner {
        override suspend fun delete(path: String): Result<Unit> =
            if (failing(path.substringAfterLast('/'))) Result.Err(CloudStorageException("delete failed: $path")) else inner.delete(path)
    }

    /**
     * A base B whose vector implies a clone's duplicate X — folded once X was old by the server's clock — is the only
     * file holding X's change once X is deleted. B's collection fails to delete the base O it supersedes, whose vector
     * implies X's original copy but not X. Another device's listing shows X gone but not B yet: it folds C from O, so
     * C lacks X's change while dated after B with a vector no lower, and a later collection lets C dominate B. Were X
     * deleted on B's account while B was new, no file would hold X's change any more: X stays until B's own listing
     * entry is [KS_DELTA_GRACE_MS] old by the server's clock, so C folds X. (A new base deletes no other either: B would
     * not delete O without the failure, nor C delete B while new; the failure keeps O for the rule that once did.)
     */
    @Test
    fun aDeltaIsNotCollectedOnTheAccountOfABaseAnotherDevicesListingDoesNotShowYet() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        a.syncOk()
        val shared = a.deviceId()
        val copyFile = File.createTempFile("keryx-clone-", ".db").also(tempFiles::add)
        Files.copy(a.file.toPath(), copyFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        a.churn("x", 3) // deltas 2..4 of the shared identity
        now += KS_DELTA_GRACE_MS + MILLIS_PER_DAY
        a.churn("y", 1) // O: its vector implies 2..4
        a.collectOnceBasesAreOld() // the originals are collected
        val oName = basesOf(cloud).single()
        val o = coverageOf(cloud, oName)
        assertTrue((o.vector[shared] ?: 0L) >= 4L, "O implies the shared identity's deltas 2..4: ${o.vector}")
        assertTrue(deltasOf(cloud, shared).none { it.number == 2L }, "the original delta 2 was collected")

        // The copy, whose listing shows nothing written so far, sends X: its own delta 2.
        val unseen = cloud.names()
        val copy = device(
            "copy", LaggingListing(cloud) { it in unseen },
            compactionAllowed = { false }, existingDbFile = copyFile,
        )
        now += 1_000
        repeat(10) { copy.db.insertFeed("fc$it", now = now) }
        copy.syncOk()
        val x = deltasOf(cloud, shared).single { it.number == 2L }
        assertFalse(o.covers(x, ServerSeen.Listed(now)), "O does not imply X by the server's time")

        var eFolds = false
        var hiddenFromE: String? = null
        val e = device("e", LaggingListing(cloud) { it == hiddenFromE }, compactionAllowed = { eFolds })
        now += 1_000
        e.syncOk()
        var folderFolds = false
        val folder = device("folder", FailingDelete(cloud) { it == oName.fileName }, compactionAllowed = { folderFolds })
        now += 1_000
        folder.syncOk()
        assertEquals(listOf(oName), basesOf(cloud), "nothing folded yet: ${basesOf(cloud)}")

        // Past the grace period by the server's clock, the folder folds B. X is old, and in transport format 3 B implied
        // it by its vector; X is not the copy of (shared, 2) O's chain went through, so B names it as a fork instead and
        // never implies it. Deleting O fails.
        now += KS_DELTA_GRACE_MS + MILLIS_PER_DAY
        folderFolds = true
        val bName = folder.foldWithBulk(cloud, "b")
        val b = coverageOf(cloud, bName)
        assertTrue(x.fileName in b.forks, "B names X as a fork: $b")
        assertFalse(b.impliesByVector(x, ServerSeen.Listed(x.createdAt)), "B never implies X: $b")
        assertTrue(oName in basesOf(cloud), "deleting O failed: ${basesOf(cloud)}")

        // e's listing does not show B yet: it folds C from O.
        hiddenFromE = bName.fileName
        eFolds = true
        now += 1_000
        val cName = e.foldWithBulk(cloud, "e")
        val c = coverageOf(cloud, cName)
        assertTrue(c.createdAt >= b.createdAt, "C is dated no earlier than B: $c, $b")
        assertTrue((c.vector[shared] ?: 0L) >= (b.vector[shared] ?: 0L), "C's vector is no lower than B's: $c, $b")

        // e's listing catches up; later collections weigh C against B.
        hiddenFromE = null
        now += 1_000
        e.syncOk()
        now += 1_000
        folder.syncOk()
        now += 1_000
        e.syncOk()

        val fresh = device("fresh", cloud)
        fresh.syncOk()
        assertTrue(
            (0 until 10).all { fresh.db.hasFeed("fc$it") },
            "X's change reaches a device joining now: ${basesOf(cloud)} ${deltasOf(cloud)}",
        )
        assertTrue((0 until 3).all { fresh.db.hasFeed("x$it") }, "the original delta 2's change")
        assertTrue(fresh.db.hasFeed("b0"))
        assertTrue(fresh.db.hasFeed("e0"))
    }

    // ---- A base deletes another only once it is old ----

    /**
     * A base dominated by a newer one stays until the newer one is [KS_DELTA_GRACE_MS] old by the server's clock: a
     * day before that it is kept, a device whose listing shows no server age for the dominating base keeps it even
     * past that, and the next sync once it is old deletes it.
     */
    @Test
    fun aSupersededBaseStaysUntilTheBaseDominatingItIsOldByTheServersClock() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        a.syncOk()
        val first = basesOf(cloud).single()
        val e = a.foldWithBulk(cloud, "x")
        assertTrue(coverageOf(cloud, e).dominates(coverageOf(cloud, first)) { ServerSeen.Listed(now) }, "E dominates the first base")
        assertEquals(setOf(first, e), basesOf(cloud).toSet(), "E is new: the first base stays")

        now += KS_DELTA_GRACE_MS - MILLIS_PER_DAY
        a.syncOk()
        assertEquals(setOf(first, e), basesOf(cloud).toSet(), "a day before E is old: the first base stays")

        now += 2 * MILLIS_PER_DAY
        val blind = device("blind", NoServerTimes(cloud) { it == e.fileName })
        blind.syncOk()
        assertEquals(setOf(first, e), basesOf(cloud).toSet(), "E's age unknown to this listing: the first base stays")

        a.syncOk()
        assertEquals(listOf(e), basesOf(cloud), "E is old: the first base goes")
        val fresh = device("fresh", cloud)
        fresh.syncOk()
        assertTrue((0 until 40).all { fresh.db.hasFeed("x$it") })
    }

    /**
     * Folds coming more often than the grace period never let a base become old before the next replaces it; since a
     * base deletes another only once it is old itself, an old base always stays, and deltas keep being collected on
     * its account. The bases kept are those folded within the last grace period plus that old one.
     */
    @Test
    fun foldsMoreOftenThanTheGracePeriodStillCollectDeltasAndKeepTheBasesBounded() = slowTest {
        val interval = 2 * MILLIS_PER_DAY
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        a.syncOk()
        val feeds = (0 until 40).map { "f$it" }
        now += 1_000
        feeds.forEach { a.db.insertFeed(it, now = now) }
        a.syncOk()
        val sent = mutableSetOf<TransportFileName>()
        sent += deltasOf(cloud, a.deviceId())

        repeat(12) { round ->
            now += interval
            // A change to every feed: a delta about the size of the base, enough for a fold on the next sync.
            feeds.forEach { a.db.feedsQueries.updateCustomTitle("r$round", now, it) }
            val before = basesOf(cloud).toSet()
            a.syncOk()
            sent += deltasOf(cloud, a.deviceId())
            now += 1_000
            a.syncOk()
            assertTrue(basesOf(cloud).any { it !in before }, "round $round: a fold every ${interval / MILLIS_PER_DAY} days")
            assertTrue(
                basesOf(cloud).size <= (KS_DELTA_GRACE_MS / interval).toInt() + 2,
                "round $round: the bases folded within the grace period plus one old base: ${basesOf(cloud)}",
            )
            // A delta is implied by a fold at most one interval after it is old, which is old an interval after that.
            val due = sent.filter { it.createdAt <= now - 2 * KS_DELTA_GRACE_MS - 2 * interval }
            assertTrue(due.none { it in deltasOf(cloud) }, "round $round: deltas due for collection are collected: ${deltasOf(cloud)}")
        }
        assertTrue(sent.any { it !in deltasOf(cloud) }, "deltas were collected: ${deltasOf(cloud)}")

        val fresh = device("fresh", cloud)
        fresh.syncOk()
        assertTrue(feeds.all { fresh.db.feedsQueries.getById(it).executeAsOne().custom_title == "r11" }, "the latest change of every feed")
    }

    /**
     * The loss path transport format 3 had (a clone's duplicate that one listing misses implied without being folded):
     * a clone writes X, a duplicate of a `(device, seq)` the old base O already implies; B folds O and X, and in format 3
     * implied X by its vector alone. A single fold whose listing misses both X and B builds C from O, which implied X by
     * its vector too without having folded it. With chained vectors B names X as a fork and C, which never folded X,
     * cannot replace B: neither B nor X is deleted on C's account, X's change reaches a device joining afterwards, and
     * the next fold names X.
     */
    @Test
    fun aCloneDuplicateThatOneFoldsListingMissesTogetherWithTheBaseHoldingItIsNotLost() = slowTest {
        val cloud = FakeCloudStorage()
        cloud.serverClock = { now }
        val a = device("a", cloud)
        a.syncOk()
        val shared = a.deviceId()
        val copyFile = File.createTempFile("keryx-clone-", ".db").also(tempFiles::add)
        Files.copy(a.file.toPath(), copyFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        a.churn("x", 3) // deltas 2..4 of the shared identity
        now += KS_DELTA_GRACE_MS + MILLIS_PER_DAY
        a.churn("y", 1) // O: its vector implies 2..4
        a.collectOnceBasesAreOld() // the originals are collected
        val oName = basesOf(cloud).single()
        assertTrue((coverageOf(cloud, oName).vector[shared] ?: 0L) >= 4L)

        // The clone, whose listing shows nothing written so far, sends X: its own delta 2. It never syncs again.
        val unseen = cloud.names()
        val copy = device("copy", LaggingListing(cloud) { it in unseen }, compactionAllowed = { false }, existingDbFile = copyFile)
        now += 1_000
        repeat(10) { copy.db.insertFeed("fc$it", now = now) }
        copy.syncOk()
        val x = deltasOf(cloud, shared).single { it.number == 2L }

        var dFolds = false
        var hiddenFromD: (String) -> Boolean = { false }
        val d = device("d", LaggingListing(cloud) { hiddenFromD(it) }, compactionAllowed = { dFolds })
        now += 1_000
        d.syncOk()
        var folderFolds = false
        val folder = device("folder", cloud, compactionAllowed = { folderFolds })
        now += 1_000
        folder.syncOk()

        // Past the grace period, the folder folds B from O and X. In transport format 3 B implied X by its vector alone;
        // X is not the copy of (shared, 2) O's chain went through, so B names it as a fork and never implies it.
        now += KS_DELTA_GRACE_MS + MILLIS_PER_DAY
        folderFolds = true
        val bName = folder.foldWithBulk(cloud, "b")
        val b = coverageOf(cloud, bName)
        assertTrue(x.fileName in b.forks, "B names X as a fork: $b")
        assertFalse(b.impliesByVector(x, ServerSeen.Listed(x.createdAt)), "B never implies X: $b")
        folderFolds = false

        // One fold of d's lists neither X nor B: it builds C from O.
        hiddenFromD = { it == x.fileName || it == bName.fileName }
        dFolds = true
        now += 1_000
        val cName = d.foldWithBulk(cloud, "e")
        hiddenFromD = { false }
        dFolds = false

        // Every base becomes old; every device collects.
        now += KS_DELTA_GRACE_MS + MILLIS_PER_DAY
        d.syncOk()
        now += 1_000
        folder.syncOk()
        now += 1_000
        a.syncOk()

        assertTrue(
            bName in basesOf(cloud) || x in deltasOf(cloud),
            "B or X, which alone hold X's change, stays: bases ${basesOf(cloud)}, C $cName, deltas ${deltasOf(cloud)}",
        )
        val fresh = device("fresh", cloud)
        fresh.syncOk()
        assertTrue((0 until 10).all { fresh.db.hasFeed("fc$it") }, "X's change reaches a device joining now")
        assertTrue(fresh.db.hasFeed("b0"))
        assertTrue(fresh.db.hasFeed("e0"))

        // The next fold names X, a copy off the chain the other bases went through, as a fork.
        folderFolds = true
        val next = coverageOf(cloud, folder.foldWithBulk(cloud, "n"))
        assertTrue(x.fileName in next.forks, "the next fold names X as a fork: $next")
        val later = device("later", cloud)
        later.syncOk()
        assertTrue((0 until 10).all { later.db.hasFeed("fc$it") }, "X's change after the next fold")
    }
}
