package works.merc.keryx.app.domain

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import works.merc.keryx.app.core.CloudDownloadNotSavedException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.CloudStorageFullException
import works.merc.keryx.app.core.KS_DOWNLOAD_CONCURRENCY
import works.merc.keryx.app.core.MILLIS_PER_DAY
import works.merc.keryx.app.core.SYNC_STATE_KS_BASES
import works.merc.keryx.app.core.SYNC_STATE_KS_CHANGES_LOST_SINCE
import works.merc.keryx.app.core.SYNC_STATE_KS_CHANGES_UNPROVEN_SINCE
import works.merc.keryx.app.core.SYNC_STATE_KS_DEVICE_ID
import works.merc.keryx.app.core.SYNC_STATE_KS_GENERATION
import works.merc.keryx.app.core.SYNC_STATE_KS_MERGED_EVIDENCE
import works.merc.keryx.app.core.SYNC_STATE_KS_REJOIN_PREPARING
import works.merc.keryx.app.core.SYNC_STATE_KS_REPLACING
import works.merc.keryx.app.core.SYNC_STATE_LAST_SYNCED_AT
import works.merc.keryx.app.data.cloud.CloudFileEntry
import works.merc.keryx.app.data.cloud.CloudStorage

/**
 * Changes a device has merged of which nothing says any more that a file holds them: a base's vector reaches their delta's
 * number, but it may have folded the other copy of it, a cloned database's. The device joins the generation anew, and what the
 * cloud lacks is sent.
 */
internal class UnprovenChangesSyncTest : StaleCloudFilesSyncTestBase() {
    private var folding = false
    private val scope = MutableStateFlow(AutoSyncScope.FULL)

    private fun TestScope.folder(label: String, cloud: FakeCloudStorage, hook: suspend (SyncHookPoint, String) -> Unit = { _, _ -> }) =
        device(label, cloud, compactionAllowed = { folding }, automaticSyncScopeFlow = { scope }, hook = hook)

    private val SyncDevice.cacheDir get() = File(tempDir, "ks-cache")
    private fun SyncDevice.cachedNames() = cacheDir.list().orEmpty().toList()
    private fun SyncDevice.id() = checkNotNull(state(SYNC_STATE_KS_DEVICE_ID))
    private fun FakeCloudStorage.of(kind: TransportFileKind) = transportNames().filter { it.kind == kind }

    /** Days of [this] syncing once [every] so many days, with a change each time and folds allowed. */
    private suspend fun List<SyncDevice>.useDaily(days: Int, every: Int = 1) {
        folding = true
        repeat(days / every) {
            now += every * MILLIS_PER_DAY
            for (d in this) {
                now += 60_000
                d.db.global_settingsQueries.upsert("k-${d.label}", "$now", now)
                d.syncOk()
            }
        }
        folding = false
    }

    private suspend fun SyncDevice.syncDaily(days: Int) = repeat(days) {
        now += MILLIS_PER_DAY
        syncOk()
    }

    /** What [awayWithTheLostCopy] leaves. */
    private class Scene(val a: SyncDevice, val holders: List<SyncDevice>, val generation: String)

    /**
     * Of the two copies of one delta, each of [holders] merged the one holding fx1, which then was lost. a, which never had it,
     * merged the other and used the sync data until neither that one nor a base naming it is left.
     */
    private suspend fun TestScope.awayWithTheLostCopy(cloud: FakeCloudStorage, vararg holders: SyncDevice): Scene {
        val a = folder("a", cloud)
        a.syncOk()
        val g = generationOf(cloud)
        holders.forEach { it.syncOk() }
        val x = ids()
        val lost = cloud.plantDelta(g, x, 1, feedRow("fx1"))
        holders.forEach { it.syncOk() }
        cloud.files.remove(lost.fileName)
        val other = cloud.plantDelta(g, x, 1, feedRow("fx2"))
        // Often enough for folds and deletions, and no more: nearly every test here begins with this.
        listOf(a).useDaily(40, every = 4)
        assertTrue(other !in cloud.transportNames(), "folded and deleted")
        assertEquals(g, generationOf(cloud))
        assertEquals(setOf("fx2"), feedIds(a))
        return Scene(a, holders.toList(), g)
    }

    private suspend fun TestScope.assertEveryoneHasBoth(cloud: FakeCloudStorage, scene: Scene) {
        scene.a.syncOk()
        val late = folder("late", cloud)
        late.syncOk()
        for (d in scene.holders + scene.a + late) {
            d.syncOk()
            assertEquals(setOf("fx1", "fx2"), feedIds(d), d.label)
        }
        assertEquals(scene.generation, generationOf(cloud), "nobody else has to send anything")
    }

    @Test
    fun aDeviceBackAfterTheOtherCopyWasFoldedAndForgottenSendsWhatWasLost() = slowTest {
        val cloud = FakeCloudStorage()
        val h = folder("h", cloud)
        val scene = awayWithTheLostCopy(cloud, h)
        val before = h.id()
        h.syncOk()
        h.syncDaily(6)
        assertEquals(before, h.id(), "not before a week has passed")
        assertNotNull(h.state(SYNC_STATE_KS_CHANGES_UNPROVEN_SINCE))
        h.syncDaily(1)
        val after = h.id()
        assertNotEquals(before, after)
        assertEveryoneHasBoth(cloud, scene)
        h.syncDaily(20)
        assertEquals(after, h.id(), "once is enough")
        assertNull(h.state(SYNC_STATE_KS_CHANGES_UNPROVEN_SINCE))
    }

    /** Two bases, each of one copy only: with one gone, the vector of the other says nothing about it. */
    @Test
    fun aLostBaseIsNotMadeUpForByOneThatFoldedTheOtherCopy() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.syncOk()
        val g = generationOf(cloud)
        val x = ids()
        fun baseOf(feed: String): String {
            val delta = cloud.plantDelta(g, x, 1, feedRow(feed))
            cloud.files.remove(delta.fileName)
            return cloud.plantBase(g, ids(), emptyMap(), feedRow(feed), *TransportFixtures.chainedRows(delta)).fileName
        }
        val lost = baseOf("fx1")
        baseOf("fx2")
        now += 8 * MILLIS_PER_DAY
        a.syncOk()
        assertEquals(setOf("fx1", "fx2"), feedIds(a))
        cloud.files.remove(lost)
        val before = a.id()
        a.syncDaily(7)
        assertEquals(before, a.id())
        a.syncDaily(1)
        assertNotEquals(before, a.id())
        assertEveryoneHasBoth(cloud, Scene(a, emptyList(), g))
    }

    /** Folds and deletions by whichever device leave every device that keeps syncing sure of all it merged. */
    @Test
    fun devicesInRegularUseNeverRejoin() = slowTest {
        val cloud = FakeCloudStorage()
        val daily = listOf(folder("a", cloud), folder("b", cloud))
        val weekly = folder("w", cloud)
        (daily + weekly).forEach { it.syncOk() }
        val before = (daily + weekly).map { it.id() }
        repeat(12) {
            daily.useDaily(5)
            weekly.db.global_settingsQueries.upsert("k-w", "$now", now)
            weekly.syncOk()
        }
        val gone = cloud.written.mapNotNull(TransportFileName::parse).filter { it.fileName !in cloud.names() }
        assertTrue(gone.count { it.kind == TransportFileKind.BASE } > 3 && gone.count { it.kind == TransportFileKind.DELTA } > 30, "$gone")
        assertEquals(before, (daily + weekly).map { it.id() })
        assertEquals(1, cloud.transportNames().map { it.generation }.distinct().size)
    }

    /** Away for up to two weeks at a time, a device can still tell from what it knew before that the bases it finds hold it all. */
    @Test
    fun devicesAwayForLessThanTwoWeeksDoNotRejoin() = slowTest {
        for (days in listOf(8, 9, 10, 13)) {
            val cloud = FakeCloudStorage()
            val daily = listOf(folder("a$days", cloud), folder("b$days", cloud))
            val away = folder("w$days", cloud)
            (daily + away).forEach { it.syncOk() }
            daily.useDaily(20)
            away.syncOk()
            val before = away.id()
            repeat(5) {
                daily.useDaily(days)
                away.db.global_settingsQueries.upsert("k-w", "$now", now)
                away.syncOk()
            }
            assertEquals(before, away.id(), "every $days days")
        }
    }

    /** A listing that lags behind a deletion shows the file lost once more: it has not come back, and is still looked for. */
    @Test
    fun aLostDeltaAnOutdatedListingShowsIsStillLookedFor() = slowTest {
        val cloud = FakeCloudStorage()
        val h = folder("h", cloud)
        h.syncOk()
        val g = generationOf(cloud)
        val x = ids()
        val lost = cloud.plantDelta(g, x, 1, feedRow("fx1"))
        val bytes = cloud.files.getValue(lost.fileName)
        h.syncOk()
        cloud.files.remove(lost.fileName)
        val other = cloud.plantDelta(g, x, 1, feedRow("fx2"))
        cloud.files.remove(other.fileName)
        cloud.plantBase(g, ids(), emptyMap(), feedRow("fx2"), *TransportFixtures.chainedRows(other).filter { "ks_vector" in it }.toTypedArray())
        h.syncOk()
        cloud.files[lost.fileName] = bytes
        var asked = false
        cloud.downloadHook = { if (it == lost.fileName) { asked = true; cloud.files.remove(it) } }
        h.syncOk()
        assertTrue(asked)
        val before = h.id()
        h.syncDaily(8)
        assertNotEquals(before, h.id())
        val late = folder("late", cloud)
        late.syncOk()
        assertEquals(setOf("fx1", "fx2"), feedIds(late))
    }

    /** The one base that would tell, seen before but never read, is missing from the listing when the week is over. */
    @Test
    fun aBaseTheListingMissesIsLookedUpBeforeARejoin() = slowTest {
        val cloud = FakeCloudStorage()
        val h = folder("h", cloud)
        h.syncOk()
        val g = generationOf(cloud)
        val delta = cloud.plantDelta(g, ids(), 1, feedRow("fx1"))
        h.syncOk()
        cloud.files.remove(delta.fileName)
        val other = cloud.plantDelta(g, delta.device, 1, feedRow("fx2"))
        cloud.files.remove(other.fileName)
        cloud.plantBase(g, ids(), emptyMap(), feedRow("fx2"), *TransportFixtures.chainedRows(other))
        val telling = cloud.plantBase(g, ids(), emptyMap(), feedRow("fx1"), *TransportFixtures.chainedRows(delta)).fileName
        scope.value = AutoSyncScope.NO_BULK_TRANSFER
        assertTrue(h.repo.sync(SyncTrigger.AUTOMATIC).isOkay())
        now += 6 * MILLIS_PER_DAY
        assertTrue(h.repo.sync(SyncTrigger.AUTOMATIC).isOkay())
        now += MILLIS_PER_DAY
        scope.value = AutoSyncScope.FULL
        val before = h.id()
        var hiding = true
        h.cloudOverride = { MissingListing(cloud) { hiding && it == telling } }
        assertTrue(h.repo.sync(SyncTrigger.AUTOMATIC).isOkay())
        assertEquals(before, h.id())
        hiding = false
        h.syncDaily(8)
        assertEquals(before, h.id())
    }

    /** A listing that misses files for however long is not taken at its word. */
    @Test
    fun filesOnlyTheListingMissesMakeNobodyRejoin() = slowTest {
        val cloud = FakeCloudStorage()
        val devices = listOf(folder("a", cloud), folder("b", cloud))
        devices.forEach { it.syncOk() }
        devices.useDaily(20)
        val a = devices.first()
        val before = a.id()
        val hidden = cloud.of(TransportFileKind.BASE).map { it.fileName } + cloud.of(TransportFileKind.DELTA).map { it.fileName }
        var hiding = true
        a.cloudOverride = { MissingListing(cloud) { hiding && it in hidden } }
        a.syncDaily(20)
        assertEquals(before, a.id())
        hiding = false
        a.syncDaily(1)
        assertNull(a.state(SYNC_STATE_KS_CHANGES_UNPROVEN_SINCE))
        assertEquals(before, a.id())
    }

    /** A loss found while something else has long been unproven waits its own week. */
    @Test
    fun aLossFoundLaterStillWaitsAWeek() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.syncOk()
        val g = generationOf(cloud)
        val delta = cloud.plantDelta(g, ids(), 1, feedRow("fx1"))
        a.syncOk()
        a.db.sync_stateQueries.upsert(SYNC_STATE_KS_CHANGES_UNPROVEN_SINCE, """{"${delta.fileName}":{"since":${now - 30 * MILLIS_PER_DAY}}}""")
        cloud.files.remove(delta.fileName)
        val before = a.id()
        a.syncOk()
        a.syncDaily(6)
        assertNotNull(a.state(SYNC_STATE_KS_CHANGES_LOST_SINCE))
        assertEquals(g to before, generationOf(cloud) to a.id())
        a.syncDaily(1)
        assertNotEquals(g, generationOf(cloud))
    }

    /** A base read only for what it tells is not taken as merged: what it holds of a copy this device never had is received later. */
    @Test
    fun aBaseReadAsEvidenceIsStillReceived() = slowTest {
        val cloud = FakeCloudStorage()
        val h = folder("h", cloud)
        h.syncOk()
        val g = generationOf(cloud)
        val x = ids()
        val mine = cloud.plantDelta(g, x, 1, feedRow("fx1"))
        h.syncOk()
        cloud.files.remove(mine.fileName)
        val other = cloud.plantDelta(g, x, 1, feedRow("fx2"))
        cloud.files.remove(other.fileName)
        val base = cloud.plantBase(g, ids(), emptyMap(), feedRow("fx2"), *TransportFixtures.chainedRows(other)).fileName
        var read = false
        cloud.downloadHook = { if (it == base) read = true }
        h.syncOk()
        assertTrue(read)
        assertTrue(base !in h.state(SYNC_STATE_KS_BASES).orEmpty())
        assertEquals(setOf("fx1"), feedIds(h))
        now += 6 * MILLIS_PER_DAY + 60_000
        h.syncOk()
        assertEquals(setOf("fx1", "fx2"), feedIds(h))
    }

    /** On a network that allows only changes nothing large is read, and changes go both ways; the rest waits. */
    @Test
    fun aMeteredNetworkPutsTheRejoinOffButNotTheChanges() = slowTest {
        val cloud = FakeCloudStorage()
        val h = folder("h", cloud)
        val scene = awayWithTheLostCopy(cloud, h)
        h.syncOk()
        val before = h.id()
        scope.value = AutoSyncScope.NO_BULK_TRANSFER
        val downloads = mutableListOf<String>()
        cloud.downloadHook = { downloads += it }
        repeat(5) { day ->
            now += 2 * MILLIS_PER_DAY
            h.db.global_settingsQueries.upsert("k-h", "$day", now)
            assertTrue(h.repo.sync(SyncTrigger.AUTOMATIC).isOkay(), "day $day")
            assertTrue(h.outbox().isEmpty(), "sent all the same")
        }
        assertEquals(before, h.id())
        assertEquals(emptyList(), downloads.filter { TransportFileName.parse(it)?.kind == TransportFileKind.BASE })
        scope.value = AutoSyncScope.FULL
        assertTrue(h.repo.sync(SyncTrigger.AUTOMATIC).isOkay())
        assertNotEquals(before, h.id())
        assertEveryoneHasBoth(cloud, scene)
    }

    /** The network turns metered while the files are looked up: the rejoin waits, and nothing else does. */
    @Test
    fun aNetworkThatTurnsMeteredDuringTheLookupsPutsTheRejoinOff() = slowTest {
        val cloud = FakeCloudStorage()
        val h = folder("h", cloud)
        val scene = awayWithTheLostCopy(cloud, h)
        h.syncOk()
        now += 7 * MILLIS_PER_DAY
        val before = h.id()
        h.db.global_settingsQueries.upsert("k-h", "v", now)
        var turned = false
        cloud.metadataHook = { path ->
            if (TransportFileName.parse(path.removePrefix("/")) != null && path.removePrefix("/") !in cloud.files) {
                turned = true
                scope.value = AutoSyncScope.NO_BULK_TRANSFER
            }
        }
        assertTrue(h.repo.sync(SyncTrigger.AUTOMATIC).isOkay())
        assertTrue(turned)
        assertEquals(before, h.id())
        assertTrue(h.outbox().isEmpty())
        scope.value = AutoSyncScope.FULL
        cloud.metadataHook = null
        assertTrue(h.repo.sync(SyncTrigger.AUTOMATIC).isOkay())
        assertNotEquals(before, h.id())
        assertEveryoneHasBoth(cloud, scene)
    }

    /**
     * A base that lost a segment can never be received whole: a device joining this generation anew would wait for it with every
     * sync, and on a metered network exchange nothing. So the generation is replaced.
     */
    @Test
    fun aBaseWithoutOneOfItsSegmentsEndsItsGeneration() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.syncOk()
        val g = generationOf(cloud)
        val x = ids()
        val segment = segmentFile(g, ids(), 1, TransportFixtures.article("s1", "fx1"))
        fun baseOf(feed: String, vararg more: String) {
            val delta = cloud.plantDelta(g, x, 1, feedRow(feed))
            cloud.files.remove(delta.fileName)
            cloud.plantBase(g, ids(), emptyMap(), feedRow(feed), *more, *TransportFixtures.chainedRows(delta))
        }
        cloud.put(segment.first.fileName, segment.second)
        baseOf("fx1", partRow(segment))
        baseOf("fx2")
        now += 8 * MILLIS_PER_DAY
        a.syncOk()
        assertEquals(setOf("fx1", "fx2"), feedIds(a))
        cloud.files.remove(segment.first.fileName)
        a.syncDaily(9)
        assertNotEquals(g, generationOf(cloud))
        scope.value = AutoSyncScope.NO_BULK_TRANSFER
        repeat(3) {
            now += MILLIS_PER_DAY
            a.db.global_settingsQueries.upsert("k-a", "$now", now)
            assertTrue(a.repo.sync(SyncTrigger.AUTOMATIC).isOkay())
        }
        assertTrue(a.outbox().isEmpty())
        val late = folder("late", cloud)
        late.syncOk()
        assertEquals(setOf("fx1", "fx2"), feedIds(late))
        assertNotNull(late.db.articlesQueries.getById("s1").executeAsOneOrNull())
    }

    /** A generation whose base has lost a segment, a having merged all of it. With [damaged], another segment has gone bad since. */
    private suspend fun TestScope.withABrokenBase(cloud: FakeCloudStorage, twin: Boolean, damaged: Boolean): SyncDevice {
        val a = folder("a", cloud)
        a.syncOk()
        val g = generationOf(cloud)
        val x = ids()
        val gone = segmentFile(g, ids(), 1, TransportFixtures.article("s1", "fx1"))
        val other = segmentFile(g, ids(), 2, TransportFixtures.article("s2", "fx1"))
        fun baseOf(feed: String, vararg more: String) {
            val delta = cloud.plantDelta(g, x, 1, feedRow(feed))
            cloud.files.remove(delta.fileName)
            cloud.plantBase(g, ids(), emptyMap(), feedRow(feed), *more, *TransportFixtures.chainedRows(delta))
        }
        for ((name, bytes) in listOf(gone, other)) cloud.put(name.fileName, bytes)
        baseOf("fx1", partRow(gone), partRow(other))
        // Without it, the numbers alone tell that changes are missing.
        if (twin) baseOf("fx2")
        now += 8 * MILLIS_PER_DAY
        a.syncOk()
        cloud.files.remove(gone.first.fileName)
        if (damaged) {
            cloud.files.remove(other.first.fileName)
            cloud.put(other.first.fileName, ByteArray(other.second.size))
        }
        return a
    }

    /** Syncs daily until [point] stops this device in the middle of replacing its generation. */
    private suspend fun SyncDevice.stopReplacingAt(point: SyncHookPoint) {
        val generation = state(SYNC_STATE_KS_GENERATION)
        var stopped = false
        repo.testHook = { at, _ -> if (at == point && state(SYNC_STATE_KS_GENERATION) != generation) throw SimulatedCrash().also { stopped = true } }
        repeat(9) {
            if (stopped) return@repeat
            now += MILLIS_PER_DAY
            try {
                syncOk()
            } catch (_: SimulatedCrash) {
            }
        }
        assertTrue(stopped, "$point")
        restart()
    }

    /**
     * Stopped after it left the generation, a device joins it again, and has to receive all of it anew: a damaged segment it had
     * merged would keep it from exchanging anything. It goes on replacing the generation instead.
     */
    @Test
    fun aReplacementStoppedHalfwayGoesOnWhereTheOldGenerationCannotBeReceived() = slowTest {
        for (twin in listOf(true, false)) {
            for (at in listOf(SyncHookPoint.BEFORE_SEGMENT_UPLOAD, SyncHookPoint.BEFORE_SEND_UPLOAD, SyncHookPoint.BEFORE_POINTER_REPLACE)) {
                val cloud = FakeCloudStorage()
                val a = withABrokenBase(cloud, twin, damaged = true)
                val g = generationOf(cloud)
                a.stopReplacingAt(at)
                assertEquals(g, generationOf(cloud))
                now += 60_000
                a.syncOk()
                assertNotEquals(g, generationOf(cloud), "$twin $at")
                a.syncOk()
                val late = folder("late", cloud)
                late.syncOk()
                assertTrue("fx1" in feedIds(late))
                for (id in listOf("s1", "s2")) assertNotNull(late.db.articlesQueries.getById(id).executeAsOneOrNull(), "$twin $at $id")
                assertNull(a.state(SYNC_STATE_KS_REPLACING))
            }
        }
    }

    /** Where the old generation can be received, a replacement that keeps failing, for want of room say, does not hold up the changes. */
    @Test
    fun aReplacementThatCannotBeFinishedDoesNotStopTheExchange() = slowTest {
        val cloud = FakeCloudStorage()
        val a = withABrokenBase(cloud, twin = true, damaged = false)
        val g = generationOf(cloud)
        val b = folder("b", cloud)
        var refused = 0
        cloud.createHook = { path, _ ->
            val file = TransportFileName.parseAny(path.removePrefix("/"))
            if (file != null && file.generation != g) {
                refused++
                cloud.queueCreate(works.merc.keryx.app.core.Result.Err(CloudStorageFullException("no space")))
            }
        }
        repeat(12) {
            now += MILLIS_PER_DAY
            a.repo.sync()
        }
        assertTrue(refused > 0)
        repeat(3) { day ->
            now += 60_000
            a.db.global_settingsQueries.upsert("k-a", "$day", now)
            a.syncOk()
            b.syncOk()
            assertEquals("$day", b.db.global_settingsQueries.get("k-a").executeAsOne())
        }
        assertEquals(g, generationOf(cloud))
    }

    /** Back in the generation, a device lacks the segment that is gone, for good: that keeps it from nothing on a metered network either. */
    @Test
    fun aDeviceBackInABrokenGenerationExchangesChangesOnAMeteredNetwork() = slowTest {
        val cloud = FakeCloudStorage()
        val a = withABrokenBase(cloud, twin = true, damaged = false)
        val g = generationOf(cloud)
        a.stopReplacingAt(SyncHookPoint.BEFORE_POINTER_REPLACE)
        now += 60_000
        a.syncOk()
        assertEquals(g, generationOf(cloud))
        scope.value = AutoSyncScope.NO_BULK_TRANSFER
        repeat(3) { day ->
            now += MILLIS_PER_DAY
            cloud.plantDelta(g, ids(), 1, feedRow("new$day"))
            a.db.global_settingsQueries.upsert("k-a", "$day", now)
            assertTrue(a.repo.sync(SyncTrigger.AUTOMATIC).isOkay())
            assertTrue("new$day" in feedIds(a))
            assertTrue(a.outbox().isEmpty())
        }
    }

    /** Another device was faster: the one that was stopped joins the generation that one made. */
    @Test
    fun aReplacementAnotherDeviceFinishedIsNotTakenUpAgain() = slowTest {
        val cloud = FakeCloudStorage()
        val a = withABrokenBase(cloud, twin = true, damaged = false)
        val g = generationOf(cloud)
        a.stopReplacingAt(SyncHookPoint.BEFORE_POINTER_REPLACE)
        val b = folder("b", cloud)
        b.syncOk()
        assertTrue(b.repo.resetCloudData().isOkay())
        val replaced = generationOf(cloud)
        assertNotEquals(g, replaced)
        repeat(3) {
            now += MILLIS_PER_DAY
            a.syncOk()
        }
        assertEquals(replaced, generationOf(cloud))
        assertNull(a.state(SYNC_STATE_KS_REPLACING))
        b.syncOk()
        for (id in listOf("s1", "s2")) assertNotNull(b.db.articlesQueries.getById(id).executeAsOneOrNull(), id)
    }

    /**
     * A file the storage does not deliver, or delivers damaged, is one a device that has merged it does without: rejoining would make
     * it wait for that file with every sync. It goes on exchanging changes, and rejoins once the file can be had.
     */
    @Test
    fun aRejoinWaitsUntilAllItReceivesCanBeHad() = slowTest {
        val cloud = FakeCloudStorage()
        val h = folder("h", cloud)
        val scene = awayWithTheLostCopy(cloud, h)
        val segment = segmentFile(scene.generation, ids(), 1, TransportFixtures.article("s1", "fx3"))
        cloud.put(segment.first.fileName, segment.second)
        cloud.plantBase(scene.generation, ids(), emptyMap(), feedRow("fx3"), partRow(segment))
        h.syncOk()
        assertNotNull(h.db.articlesQueries.getById("s1").executeAsOneOrNull())
        val before = h.id()
        cloud.files.remove(segment.first.fileName)
        cloud.put(segment.first.fileName, ByteArray(segment.second.size))
        var asked = 0
        cloud.downloadHook = { if (it == segment.first.fileName) asked++ }
        repeat(9) {
            now += MILLIS_PER_DAY
            h.db.global_settingsQueries.upsert("k-h", "$now", now)
            h.syncOk()
            assertEquals(before, h.id())
            assertTrue(h.outbox().isEmpty())
        }
        assertTrue(asked > 0, "it was tried")
        val tries = asked
        repeat(5) { h.syncOk() }
        assertEquals(tries, asked, "not with every sync")
        cloud.files.remove(segment.first.fileName)
        cloud.put(segment.first.fileName, segment.second)
        h.syncDaily(2)
        assertNotEquals(before, h.id())
        scene.a.syncOk()
        assertTrue(feedIds(scene.a).containsAll(setOf("fx1", "fx2")))
    }

    /** Plants a base of a delta no one lists any more, in [count] segments of an article each ([prefix] and its number), and returns both. */
    private fun plantSegmented(cloud: FakeCloudStorage, generation: String, prefix: String, count: Int): Pair<TransportFileName, List<TransportFileName>> {
        val delta = cloud.plantDelta(generation, ids(), 1, feedRow("f-$prefix"))
        cloud.files.remove(delta.fileName)
        val segments = List(count) { segmentFile(generation, ids(), 1L, TransportFixtures.article("$prefix$it", "f-$prefix")) }
        for ((name, bytes) in segments) cloud.put(name.fileName, bytes)
        val base = cloud.plantBase(
            generation, ids(), emptyMap(), feedRow("f-$prefix"), *segments.map(::partRow).toTypedArray(), *TransportFixtures.chainedRows(delta),
        )
        return base to segments.map { it.first }
    }

    /**
     * What a rejoin receives can take longer to download than a sync is given: each sync goes on from what those before it had, and
     * what is to be sent goes out first.
     */
    @Test
    fun aPreparationStoppedAgainAndAgainGetsThereAndHoldsNothingUp() = slowTest {
        val cloud = FakeCloudStorage()
        val h = folder("h", cloud)
        val scene = awayWithTheLostCopy(cloud, h)
        val (_, segments) = plantSegmented(cloud, scene.generation, "s", 3 * KS_DOWNLOAD_CONCURRENCY)
        h.syncOk()
        h.syncDaily(6)
        now += MILLIS_PER_DAY
        val before = h.id()
        val names = segments.map { it.fileName }.toSet()
        val had = mutableListOf<String>()
        var left = 0
        cloud.downloadHook = { if (it in names) if (left-- > 0) had += it else throw CancellationException("no time left") }
        var stops = 0
        while (h.id() == before) {
            assertTrue(stops < 6, "it never gets there")
            now += 60_000
            left = KS_DOWNLOAD_CONCURRENCY
            h.db.global_settingsQueries.upsert("k-h", "$stops", now)
            try {
                h.syncOk()
            } catch (_: CancellationException) {
                stops++
                assertTrue(h.outbox().isEmpty(), "sent all the same")
                assertEquals("$now", h.state(SYNC_STATE_LAST_SYNCED_AT), "all else is done first")
            }
        }
        assertEquals(2, stops)
        assertEquals(names.size, had.size, "nothing is downloaded twice")
        cloud.downloadHook = null
        scene.a.syncOk()
        assertTrue(feedIds(scene.a).containsAll(setOf("fx1", "fx2")))
    }

    /** Stopped between sending its changes and the rejoin, or anywhere after, it ends with what everyone else has. */
    @Test
    fun aStopAfterTheFirstSendLosesNothing() = slowTest {
        for (at in listOf(SyncHookPoint.AFTER_SEND_UPLOAD, SyncHookPoint.AFTER_SEND_COMMIT, SyncHookPoint.AFTER_RECEIVE)) {
            for (rejoined in listOf(false, true)) {
                val cloud = FakeCloudStorage()
                val h = folder("h-$at-$rejoined", cloud)
                val scene = awayWithTheLostCopy(cloud, h)
                h.syncOk()
                now += 7 * MILLIS_PER_DAY
                val before = h.id()
                h.db.global_settingsQueries.upsert("k-h", "v", now)
                h.repo.testHook = { point, _ -> if (point == at && (h.id() != before) == rejoined) throw SimulatedCrash() }
                assertFailsWith<SimulatedCrash>("$at $rejoined") { h.repo.sync() }
                h.restart()
                h.syncOk()
                h.syncOk()
                assertNotEquals(before, h.id())
                assertEveryoneHasBoth(cloud, scene)
                assertEquals("v", scene.a.db.global_settingsQueries.get("k-h").executeAsOne())
            }
        }
    }

    /** A device without room for what it would receive does not keep the part it had room for, nor try again with every sync. */
    @Test
    fun aPreparationWithoutRoomGivesTheRoomBack() = slowTest {
        val cloud = FakeCloudStorage()
        val h = folder("h", cloud)
        val scene = awayWithTheLostCopy(cloud, h)
        val (_, segments) = plantSegmented(cloud, scene.generation, "s", 2 * KS_DOWNLOAD_CONCURRENCY)
        h.syncOk()
        h.syncDaily(6)
        val before = h.id()
        val names = segments.map { it.fileName }.toSet()
        var asked = 0
        cloud.downloadHook = {
            if (it in names && ++asked > KS_DOWNLOAD_CONCURRENCY) {
                cloud.queueDownload(works.merc.keryx.app.core.Result.Err(CloudDownloadNotSavedException("no room")))
            }
        }
        h.syncDaily(1)
        assertTrue(asked > KS_DOWNLOAD_CONCURRENCY)
        assertEquals(before, h.id())
        assertEquals(emptyList(), h.cachedNames().filter { it in names })
        val tries = asked
        h.syncOk()
        assertEquals(tries, asked)
        cloud.downloadHook = null
        h.syncDaily(1)
        assertNotEquals(before, h.id())
    }

    /** The room is given back first: without any, a device cannot even write down that it had none. */
    @Test
    fun aPreparationWithoutRoomForItsRecordGivesTheRoomBack() = slowTest {
        for (merged in listOf(false, true)) {
            val cloud = FakeCloudStorage()
            val h = folder("h-$merged", cloud)
            val scene = awayWithTheLostCopy(cloud, h)
            fun plant() = plantSegmented(cloud, scene.generation, "s", 2 * KS_DOWNLOAD_CONCURRENCY).second.map { it.fileName }.toSet()
            // This device was away and receives what is there; once it is back, its ordinary receive fetches no base.
            val early = if (merged) plant() else null
            h.syncOk()
            h.syncDaily(6)
            val names = early ?: plant()
            fun applied() = h.db.sync_bookkeepingQueries.appliedAll().executeAsList().toSet()
            assertEquals(if (merged) names else emptySet(), applied() intersect names)
            var asked = 0
            cloud.downloadHook = {
                if (it in names && ++asked > KS_DOWNLOAD_CONCURRENCY) {
                    cloud.queueDownload(works.merc.keryx.app.core.Result.Err(CloudDownloadNotSavedException("no room")))
                }
            }
            for (event in listOf("INSERT", "UPDATE")) {
                h.driver.execute(
                    null,
                    "CREATE TRIGGER full_$event BEFORE $event ON sync_state WHEN NEW.key = '$SYNC_STATE_KS_REJOIN_PREPARING' AND NEW.value LIKE '%false%' " +
                        "BEGIN SELECT RAISE(ABORT, 'full'); END",
                    0,
                )
            }
            now += MILLIS_PER_DAY
            assertFailsWith<Exception> { h.syncOk() }
            assertTrue(asked > KS_DOWNLOAD_CONCURRENCY)
            assertEquals(emptySet(), h.cachedNames().toSet() intersect (names + applied()), "$merged")
        }
    }

    /** The rejoin comes after the same sync's fold, whose base is not in the listing, and whose deletions are. */
    @Test
    fun aRejoinRightAfterAFoldReceivesEverything() = slowTest {
        val cloud = FakeCloudStorage()
        val h = folder("h", cloud)
        val scene = awayWithTheLostCopy(cloud, h)
        h.syncOk()
        h.syncDaily(6)
        now += MILLIS_PER_DAY
        val before = h.id()
        var folded = false
        h.repo.testHook = { point, _ -> if (point == SyncHookPoint.BEFORE_BASE_UPLOAD && h.id() == before) folded = true }
        h.db.global_settingsQueries.upsert("k-h", "v", now)
        folding = true
        h.syncOk()
        folding = false
        assertTrue(folded)
        assertNotEquals(before, h.id())
        assertEveryoneHasBoth(cloud, scene)
        assertEquals("v", scene.a.db.global_settingsQueries.get("k-h").executeAsOne())
    }

    /** Nor does it keep those of a base another device folded, whose segments it has no use for but to rejoin. */
    @Test
    fun aPreparationWithoutRoomKeepsNoSegmentOfABaseNeverReceived() = slowTest {
        for (found in listOf(false, true)) {
            scope.value = AutoSyncScope.FULL
            val cloud = FakeCloudStorage()
            val h = folder("h-$found", cloud)
            val scene = awayWithTheLostCopy(cloud, h)
            h.syncOk()
            val delta = cloud.plantDelta(scene.generation, ids(), 1, feedRow("f-s"))
            h.syncDaily(1)
            val segments = List(2 * KS_DOWNLOAD_CONCURRENCY) { segmentFile(scene.generation, ids(), 1L, TransportFixtures.article("s$it", "f-s")) }
            for ((name, bytes) in segments) cloud.put(name.fileName, bytes)
            cloud.plantBase(
                scene.generation, ids(), emptyMap(), feedRow("f-s"), *segments.map(::partRow).toTypedArray(), *TransportFixtures.chainedRows(delta),
            )
            h.syncDaily(5)
            val names = segments.map { it.first.fileName }.toSet()
            var asked = 0
            cloud.downloadHook = {
                if (it in names && ++asked > KS_DOWNLOAD_CONCURRENCY) {
                    if (found) throw CancellationException("no time left")
                    cloud.queueDownload(works.merc.keryx.app.core.Result.Err(CloudDownloadNotSavedException("no room")))
                }
            }
            now += MILLIS_PER_DAY
            try {
                h.syncOk()
            } catch (_: CancellationException) {
            }
            assertTrue(asked > KS_DOWNLOAD_CONCURRENCY)
            if (found) {
                assertTrue(h.cachedNames().any { it in names })
                // The week starts anew, and with it nothing is to be prepared.
                h.db.sync_stateQueries.delete(SYNC_STATE_KS_CHANGES_UNPROVEN_SINCE)
                cloud.downloadHook = null
                h.syncOk()
            }
            assertEquals(emptyList(), h.cachedNames().filter { it in names }, "$found")
        }
    }

    /** A sync on a metered network does not read the bases, and so tells nothing of one found broken before: its week goes on. */
    @Test
    fun meteredSyncsInBetweenDoNotStartABrokenBasesWeekAnew() = slowTest {
        val cloud = FakeCloudStorage()
        val h = folder("h", cloud)
        val scene = awayWithTheLostCopy(cloud, h)
        h.syncOk()
        val (_, segments) = plantSegmented(cloud, scene.generation, "s", 1)
        cloud.files.remove(segments.single().fileName)
        repeat(16) {
            now += MILLIS_PER_DAY / 2
            scope.value = if (it % 2 == 0) AutoSyncScope.FULL else AutoSyncScope.NO_BULK_TRANSFER
            assertTrue(h.repo.sync(SyncTrigger.AUTOMATIC).isOkay())
            if (it < 13) assertEquals(scene.generation, generationOf(cloud))
        }
        assertNotEquals(scene.generation, generationOf(cloud))
    }

    /** A base restored from the trash without its segment: the segment may be on its way back too, so its own week begins. */
    @Test
    fun aBaseBackWithoutItsSegmentHasItsOwnWeek() = slowTest {
        val cloud = FakeCloudStorage()
        val a = withABrokenBase(cloud, twin = true, damaged = false)
        val g = generationOf(cloud)
        val base = MergedEvidence.decode(a.state(SYNC_STATE_KS_MERGED_EVIDENCE)).bases.single { it.parts.isNotEmpty() }.name
        val stored = checkNotNull(cloud.files.remove(base))
        a.syncDaily(7)
        cloud.files[base] = stored
        a.syncDaily(7)
        assertEquals(g, generationOf(cloud))
        a.syncDaily(1)
        assertNotEquals(g, generationOf(cloud))
    }

    /** What was downloaded before the rejoin is merged whatever the network has become; a copy that went bad waits for the network. */
    @Test
    fun aRejoinFinishesOnAMeteredNetworkWithWhatIsAtHand() = slowTest {
        for (damaged in listOf(false, true)) {
            scope.value = AutoSyncScope.FULL
            val cloud = FakeCloudStorage()
            val h = folder("h-$damaged", cloud)
            val scene = awayWithTheLostCopy(cloud, h)
            val (base, segments) = plantSegmented(cloud, scene.generation, "s", 2 * KS_DOWNLOAD_CONCURRENCY)
            h.syncOk()
            now += 7 * MILLIS_PER_DAY
            val before = h.id()
            val names = segments.map { it.fileName }.toSet()
            val downloads = mutableListOf<String>()
            h.repo.testHook = { point, name ->
                if (point == SyncHookPoint.BEFORE_SEGMENT_MERGE && h.id() != before && scope.value == AutoSyncScope.FULL) {
                    scope.value = AutoSyncScope.NO_BULK_TRANSFER
                    cloud.downloadHook = { downloads += it }
                    if (damaged) for (other in names - name) File(h.cacheDir, other).takeIf { it.exists() }?.writeBytes(ByteArray(3))
                }
            }
            h.repo.sync(SyncTrigger.AUTOMATIC)
            assertNotEquals(before, h.id())
            assertEquals(AutoSyncScope.NO_BULK_TRANSFER, scope.value)
            assertEquals(emptyList(), downloads.filter { it in names })
            assertEquals(!damaged, base.fileName in h.db.sync_bookkeepingQueries.appliedAll().executeAsList())
            scope.value = AutoSyncScope.FULL
            h.syncOk()
            assertEveryoneHasBothBut(cloud, scene, "f-s")
        }
    }

    private suspend fun TestScope.assertEveryoneHasBothBut(cloud: FakeCloudStorage, scene: Scene, more: String) {
        val late = folder("late", cloud)
        late.syncOk()
        for (d in scene.holders + scene.a + late) {
            d.syncOk()
            assertTrue(feedIds(d).containsAll(setOf("fx1", "fx2")), d.label)
        }
        assertTrue(more in feedIds(late))
    }

    /** With a delta gone longer than a base's segment, the device does not rejoin a generation whose base it could never receive whole. */
    @Test
    fun aSegmentGoneLaterThanADeltaStillEndsTheGeneration() = slowTest {
        val cloud = FakeCloudStorage()
        val h = folder("h", cloud)
        val scene = awayWithTheLostCopy(cloud, h)
        val segment = segmentFile(scene.generation, ids(), 1, TransportFixtures.article("s1", "fx3"))
        cloud.put(segment.first.fileName, segment.second)
        val delta = cloud.plantDelta(scene.generation, ids(), 1, feedRow("fx3"))
        cloud.files.remove(delta.fileName)
        cloud.plantBase(scene.generation, ids(), emptyMap(), feedRow("fx3"), partRow(segment), *TransportFixtures.chainedRows(delta))
        // Another copy of that number in a whole base: by the numbers alone, nothing is missing.
        val twin = cloud.plantDelta(scene.generation, delta.device, 1, feedRow("fx4"))
        cloud.files.remove(twin.fileName)
        cloud.plantBase(scene.generation, ids(), emptyMap(), feedRow("fx4"), *TransportFixtures.chainedRows(twin))
        h.syncOk()
        val before = h.id()
        h.syncDaily(3)
        cloud.files.remove(segment.first.fileName)
        h.syncDaily(7)
        assertEquals(before, h.id())
        assertEquals(scene.generation, generationOf(cloud))
        h.syncDaily(2)
        assertNotEquals(scene.generation, generationOf(cloud))
        val late = folder("late", cloud)
        late.syncOk()
        assertTrue(feedIds(late).containsAll(setOf("fx1", "fx2", "fx3", "fx4")))
        assertNotNull(late.db.articlesQueries.getById("s1").executeAsOneOrNull())
    }

    /** A lookup that fails on the day the week is over tells nothing, and does not start the week anew. */
    @Test
    fun aFailedLookupDoesNotStartTheWeekAnew() = slowTest {
        val cloud = FakeCloudStorage()
        val h = folder("h", cloud)
        awayWithTheLostCopy(cloud, h)
        h.syncOk()
        val since = h.state(SYNC_STATE_KS_CHANGES_UNPROVEN_SINCE)
        val before = h.id()
        now += 7 * MILLIS_PER_DAY
        var failed = false
        cloud.metadataHook = { path ->
            if (TransportFileName.parse(path.removePrefix("/")) != null) {
                failed = true
                cloud.queueMetadata(works.merc.keryx.app.core.Result.Err(CloudStorageException("offline")))
            }
        }
        h.syncOk()
        assertTrue(failed)
        assertEquals(since, h.state(SYNC_STATE_KS_CHANGES_UNPROVEN_SINCE))
        assertEquals(before, h.id())
        cloud.metadataHook = null
        h.syncOk()
        assertNotEquals(before, h.id())
    }

    /** Two files found gone in turn, the first made up for as the second goes, are not one that was gone all along. */
    @Test
    fun eachFileWaitsItsOwnWeek() = slowTest {
        val cloud = FakeCloudStorage()
        val h = folder("h", cloud)
        h.syncOk()
        val g = generationOf(cloud)
        suspend fun merged(feed: String, device: String) = cloud.plantDelta(g, device, 1, feedRow(feed)).also { h.syncOk() }
        /** A base whose vector alone reaches a copy of the number of [device]'s delta that nobody has merged. */
        fun baseOfAnother(device: String, feed: String) {
            val delta = cloud.plantDelta(g, device, 1, feedRow(feed))
            cloud.files.remove(delta.fileName)
            cloud.plantBase(g, ids(), emptyMap(), feedRow(feed), *TransportFixtures.chainedRows(delta).filter { "ks_vector" in it }.toTypedArray())
        }
        val (x, y) = ids() to ids()
        val first = merged("fx1", x)
        cloud.files.remove(first.fileName)
        baseOfAnother(x, "fx2")
        h.syncOk()
        assertTrue(first.fileName in h.state(SYNC_STATE_KS_CHANGES_UNPROVEN_SINCE).orEmpty())
        val before = h.id()
        val second = merged("fy1", y)
        now += 7 * MILLIS_PER_DAY
        cloud.plantBase(g, ids(), emptyMap(), feedRow("fx1"), *TransportFixtures.chainedRows(first))
        cloud.files.remove(second.fileName)
        baseOfAnother(y, "fy2")
        h.syncOk()
        assertEquals(before, h.id())
        val waiting = h.state(SYNC_STATE_KS_CHANGES_UNPROVEN_SINCE).orEmpty()
        assertTrue(second.fileName in waiting && first.fileName !in waiting, waiting)
    }

    /** A listing can show a base for a while after it was deleted, its segments before it: that is no lost segment. */
    @Test
    fun aDeletedBaseStillListedWithoutItsSegmentsDoesNotEndTheGeneration() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.syncOk()
        val g = generationOf(cloud)
        val segment = segmentFile(g, ids(), 1, TransportFixtures.article("s1", "fx1"))
        cloud.put(segment.first.fileName, segment.second)
        val delta = cloud.plantDelta(g, ids(), 1, feedRow("fx1"))
        cloud.files.remove(delta.fileName)
        val base = cloud.plantBase(g, ids(), emptyMap(), feedRow("fx1"), partRow(segment), *TransportFixtures.chainedRows(delta)).fileName
        val stored = cloud.files.getValue(base)
        now += 8 * MILLIS_PER_DAY
        a.syncOk()
        assertEquals(setOf("fx1"), feedIds(a))
        cloud.files.remove(segment.first.fileName)
        cloud.files.remove(base)
        val other = cloud.plantDelta(g, delta.device, 1, feedRow("fx1"), TransportFixtures.setting("other", "1"))
        cloud.files.remove(other.fileName)
        cloud.plantBase(g, ids(), emptyMap(), feedRow("fx1"), *TransportFixtures.chainedRows(other).filter { "ks_vector" in it }.toTypedArray())
        a.cloudOverride = {
            object : CloudStorage by cloud {
                override suspend fun list(prefix: String): works.merc.keryx.app.core.Result<List<CloudFileEntry>> {
                    cloud.files[base] = stored
                    return try {
                        cloud.list(prefix)
                    } finally {
                        cloud.files.remove(base)
                    }
                }
            }
        }
        val before = a.id()
        a.syncDaily(8)
        assertEquals(g, generationOf(cloud))
        assertNotEquals(before, a.id(), "what the base held is sent again")
    }

    /** Whatever its coverage shows, a base this device folded itself holds what went into it, however long ago that was. */
    @Test
    fun aDeviceKnowsWhatItFoldedItself() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.syncOk()
        val before = a.id()
        repeat(4) {
            listOf(a).useDaily(10)
            now += 40 * MILLIS_PER_DAY
        }
        listOf(a).useDaily(10)
        assertEquals(before, a.id())
    }

    /** What a base merged in part made needless to send is sent after all, once the base is gone before the rest of it was merged. */
    @Test
    fun whatABaseMergedInPartVouchedForIsSentOnceItIsGone() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.syncOk()
        val g = generationOf(cloud)
        val segments = (1..2).map { segmentFile(g, ids(), it.toLong(), TransportFixtures.article("s$it", "fx1")) }
        segments.forEach { (name, bytes) -> cloud.put(name.fileName, bytes) }
        val delta = cloud.plantDelta(g, ids(), 1, feedRow("fx1"))
        cloud.files.remove(delta.fileName)
        val base = cloud.plantBase(g, ids(), emptyMap(), feedRow("fx1"), *segments.map(::partRow).toTypedArray(), *TransportFixtures.chainedRows(delta))
        now += 8 * MILLIS_PER_DAY
        a.syncOk()
        a.db.sync_stateQueries.upsert(SYNC_STATE_KS_MERGED_EVIDENCE, "{")
        a.syncOk()
        now += 7 * MILLIS_PER_DAY
        var merged = 0
        a.repo.testHook = { point, _ -> if (point == SyncHookPoint.BEFORE_SEGMENT_MERGE && ++merged == 2) throw SimulatedCrash() }
        assertFailsWith<SimulatedCrash> { a.repo.sync() }
        a.restart()
        (segments.map { it.first } + base).forEach { cloud.files.remove(it.fileName) }
        a.syncDaily(20)
        val late = folder("late", cloud)
        late.syncOk()
        assertEquals(setOf("fx1"), feedIds(late))
        for (id in listOf("s1", "s2")) assertNotNull(late.db.articlesQueries.getById(id).executeAsOneOrNull(), id)
    }

    private fun works.merc.keryx.app.core.Result<Unit>.isOkay() = this is works.merc.keryx.app.core.Result.Ok

    /** Stopped anywhere in the rejoin's receive or send, the next sync goes on from there. */
    @Test
    fun aRejoinStoppedHalfwayIsFinishedByTheNextSync() = slowTest {
        for (at in listOf(SyncHookPoint.AFTER_RECEIVE, SyncHookPoint.BEFORE_SEND_UPLOAD, SyncHookPoint.AFTER_SEND_UPLOAD, SyncHookPoint.AFTER_SEND_COMMIT)) {
            val cloud = FakeCloudStorage()
            val h = folder("h-$at", cloud)
            val scene = awayWithTheLostCopy(cloud, h)
            h.syncOk()
            now += 7 * MILLIS_PER_DAY
            val before = h.id()
            h.repo.testHook = { point, _ -> if (point == at && h.id() != before) throw SimulatedCrash() }
            assertFailsWith<SimulatedCrash>("$at") { h.repo.sync() }
            h.restart()
            h.syncOk()
            assertEveryoneHasBoth(cloud, scene)
        }
    }

    /** What a base brought is recorded with its merge, so a stop right after it forgets nothing. */
    @Test
    fun aBaseMergedRightBeforeAStopIsRecorded() = slowTest {
        val cloud = FakeCloudStorage()
        folder("a", cloud).syncOk()
        val b = folder("b", cloud)
        b.repo.testHook = { point, _ -> if (point == SyncHookPoint.AFTER_RECEIVE) throw SimulatedCrash() }
        assertFailsWith<SimulatedCrash> { b.repo.sync() }
        val base = cloud.of(TransportFileKind.BASE).single().fileName
        assertEquals(listOf(base), MergedEvidence.decode(b.state(SYNC_STATE_KS_MERGED_EVIDENCE)).bases.map { it.name })
    }

    /** Two devices back at once: the second's whole sync runs inside the first's rejoin. */
    @Test
    fun twoDevicesRejoiningAtOnceEndWithTheSame() = slowTest {
        val cloud = FakeCloudStorage()
        val (h1, h2) = folder("h1", cloud) to folder("h2", cloud)
        val scene = awayWithTheLostCopy(cloud, h1, h2)
        h1.syncOk()
        h2.syncOk()
        now += 7 * MILLIS_PER_DAY
        val before = listOf(h1.id(), h2.id())
        var nested = false
        h1.repo.testHook = { point, _ ->
            if (point == SyncHookPoint.AFTER_RECEIVE && h1.id() != before[0] && !nested) {
                nested = true
                h2.syncOk()
            }
        }
        h1.syncOk()
        assertTrue(nested)
        assertTrue(h1.id() != before[0] && h2.id() != before[1])
        assertEveryoneHasBoth(cloud, scene)
    }

    /** A record that cannot be read vouches for nothing. */
    @Test
    fun anUnreadableRecordEndsInARejoin() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.syncOk()
        val before = a.id()
        a.db.sync_stateQueries.upsert(SYNC_STATE_KS_MERGED_EVIDENCE, "{")
        a.syncOk()
        a.syncDaily(7)
        assertNotEquals(before, a.id())
        val after = a.id()
        a.syncDaily(10)
        assertEquals(after, a.id())
    }
}
