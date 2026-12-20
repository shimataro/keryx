package works.merc.keryx.app.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.CloudDataIncompatibleException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KS_STALE_GENERATION_GRACE_MS
import works.merc.keryx.app.core.MILLIS_PER_DAY
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_ATTEMPT
import works.merc.keryx.app.core.SYNC_STATE_KS_DEVICE_ID
import works.merc.keryx.app.core.SYNC_STATE_KS_GENERATION
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_CONFIRMED
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_LOST
import works.merc.keryx.app.core.SYNC_STATE_KS_RETIRE_PENDING
import works.merc.keryx.app.core.SYNC_STATE_KS_TRAILING_RECEIVE
import works.merc.keryx.app.core.SyncConflictException
import works.merc.keryx.app.core.SyncFileNames
import works.merc.keryx.app.core.map
import works.merc.keryx.app.data.cloud.CloudFileMeta
import works.merc.keryx.app.insertFeed

/**
 * Resets, retirement markers and the grace period, counted on the server's clock: when a retired generation and its
 * archives go, and which generations are never marked or deleted.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class StaleGenerationRetirementSyncTest : StaleCloudFilesSyncTestBase() {
    @Test
    fun anOldGenerationAndABackupGoOnceThirtyDaysHavePassedSinceTheMarker() = runTest {
        val cloud = FakeCloudStorage()
        val (a, oldFiles) = afterReset(cloud)
        val markedAt = now
        val replaced = checkNotNull(oldFiles.firstNotNullOfOrNull { TransportFileName.parse(it) }).generation
        val marker = StaleCloudFiles.markerName(replaced, replacedBy = generationOf(cloud))
        assertEquals(setOf(marker), markersIn(cloud), "the reset marks the replaced generation, naming its replacement")

        // afterReset planted the .bak a minute before the reset.
        val bak = oldFiles.single { it.endsWith(".bak") }
        val bakWritten = markedAt - 60_000
        now += 60_000
        a.syncOk()
        assertTrue(cloud.names().containsAll(oldFiles), "kept right after the reset")

        now = bakWritten + KS_STALE_GENERATION_GRACE_MS - 1
        a.syncOk()
        assertTrue(cloud.names().containsAll(oldFiles), "kept one millisecond before the grace period ends")
        assertEquals(emptyList(), staleDeletes)

        now = bakWritten + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertEquals(listOf(bak), staleDeletes, "the .bak goes by its own age")

        now = markedAt + KS_STALE_GENERATION_GRACE_MS - 1
        a.syncOk()
        assertTrue(cloud.names().containsAll(oldFiles - bak), "the generation is kept until its marker is old enough")

        now = markedAt + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertEquals(oldFiles.sorted(), staleDeletes.sorted(), "every stale file")
        assertTrue(cloud.names().none { it in oldFiles }, "deleted: ${cloud.names()}")
        val current = generationOf(cloud)
        assertTrue(transportsOf(cloud, current).isNotEmpty(), "the current generation stays")
        assertTrue(marker in cloud.names(), "the marker stays")
    }


    /**
     * A retired generation made current again with its marker left in place (here the pointer is rewritten in the
     * fake cloud, as an earlier build or a hand edit could) and then replaced by a later reset stays for 30 days
     * from that later reset — its own marker dates it, not the first reset's. The reset comes before a syncs: a
     * sync would itself replace the retired generation (see [RetiredGenerationRepairSyncTest]). The pointer names g1,
     * not a's g2, so the reset also leaves g2 the way a sync would — received from, recorded as lost, and retired by
     * a's receipt after its next sync's send.
     */
    @Test
    fun aGenerationRetiredAgainByALaterResetStaysThirtyDaysFromThatReset() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val g1 = generationOf(cloud)
        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g2 = generationOf(cloud)
        val firstReset = now
        assertEquals(setOf(StaleCloudFiles.markerName(g1, g2)), markersIn(cloud))

        // g1 made current again, its marker left in place.
        now = firstReset + 20 * MILLIS_PER_DAY
        cloud.put(SYNC_POINTER_PATH, SyncPointer.encode(g1).encodeToByteArray())

        now = firstReset + 25 * MILLIS_PER_DAY
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g3 = generationOf(cloud)
        val secondReset = now
        assertEquals(setOf(StaleCloudFiles.markerName(g1, g2), StaleCloudFiles.markerName(g1, g3)), markersIn(cloud))
        assertTrue(receiptTargetsOf(cloud, g2).isEmpty(), "g2's receipt waits for a sync's send: ${cloud.names()}")
        val g1Files = transportsOf(cloud, g1)
        assertTrue(g1Files.isNotEmpty())

        now = firstReset + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertTrue(retiredByReceipt(cloud, g2), "g2 is retired by a's receipt: ${cloud.names()}")
        now = secondReset + KS_STALE_GENERATION_GRACE_MS - 1
        a.syncOk()
        assertTrue(cloud.names().containsAll(g1Files), "kept 30 days from the later reset: ${cloud.names()}")
        assertTrue(staleDeletes.none { it in g1Files })

        now = secondReset + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertTrue(cloud.names().none { it in g1Files }, "${cloud.names()}")
        assertTrue(a.db.hasFeed("fa"))
    }


    /**
     * Retires g1 by a reset to g2, makes g1 current again with that marker left in place (the pointer rewritten in
     * the fake cloud, as an earlier build or Google Drive's duplicate pointer could) until the marker is past the
     * grace period, and returns g1 and its files. [a] is the device the caller resets next, before any sync — a sync
     * would itself replace the retired generation (see [RetiredGenerationRepairSyncTest]).
     */
    private suspend fun TestScope.generationMadeCurrentAgainPastItsMarkersGrace(
        cloud: FakeCloudStorage,
        a: SyncDevice,
    ): Pair<String, Set<String>> {
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val g1 = generationOf(cloud)
        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g2 = generationOf(cloud)
        val firstReset = now
        assertEquals(setOf(StaleCloudFiles.markerName(g1, g2)), markersIn(cloud))

        now = firstReset + 40 * MILLIS_PER_DAY
        cloud.put(SYNC_POINTER_PATH, SyncPointer.encode(g1).encodeToByteArray())
        val g1Files = transportsOf(cloud, g1)
        assertTrue(g1Files.isNotEmpty())
        now += MILLIS_PER_DAY
        return g1 to g1Files
    }

    /**
     * A reset whose own marker never reaches the cloud (its write keeps failing — so does every other device's attempt
     * at it from the pointer it reads —, and the resetting device does not sync again, so only it holds the record
     * that would finish it) leaves every other device listing the new pointer and only the replaced generation's older
     * marker — here past the grace period, since that generation had been made current again. The replaced generation
     * still stays 30 days from the reset, dated by the pointer's age, and goes once that has passed.
     */
    @Test
    fun aGenerationMadeCurrentAgainStaysThirtyDaysFromALaterResetWhoseMarkerNeverArrives() = runTest {
        val cloud = FakeCloudStorage()
        var failMarkerOf: String? = null
        val a = device("a", cloud)
        cloud.createHook = { path, _ ->
            val name = path.substringAfterLast('/')
            if (failMarkerOf != null && StaleCloudFiles.markerGeneration(name) == failMarkerOf && name !in cloud.names()) {
                cloud.queueCreateOf(name, Result.Err(CloudStorageException("HTTP 500")))
            }
        }
        val b = device("b", cloud)
        val (g1, g1Files) = generationMadeCurrentAgainPastItsMarkersGrace(cloud, a)

        failMarkerOf = g1
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g3 = generationOf(cloud)
        val secondReset = now
        assertTrue(markersIn(cloud).none { it == StaleCloudFiles.markerName(g1, g3) }, "the reset's marker is missing")
        assertTrue(a.state(SYNC_STATE_KS_RETIRE_CONFIRMED) != null, "only a holds the record")

        now += 60_000
        b.syncOk()
        assertEquals(g3, b.generation())
        assertTrue(cloud.names().containsAll(g1Files), "kept right after the reset: ${cloud.names()}")

        now = secondReset + KS_STALE_GENERATION_GRACE_MS - 1
        b.syncOk()
        assertTrue(cloud.names().containsAll(g1Files), "kept one millisecond before 30 days from the reset")
        assertTrue(staleDeletes.none { it in g1Files })

        now = secondReset + KS_STALE_GENERATION_GRACE_MS
        b.syncOk()
        assertTrue(cloud.names().none { it in g1Files }, "gone 30 days from the reset: ${cloud.names()}")
        assertTrue(b.db.hasFeed("fa"))
    }

    /**
     * The same, with another device syncing between the reset's pointer write and its marker — forced by syncing
     * [b] inside the resetting device's [SyncHookPoint.BEFORE_RETIRED_MARKER]. That sync lists the new pointer and
     * only the replaced generation's old marker, and keeps the generation; so does the next, once the marker lands.
     */
    @Test
    fun aSyncBetweenAResetsPointerWriteAndItsMarkerKeepsAGenerationMadeCurrentAgain() = runTest {
        val cloud = FakeCloudStorage()
        var syncBetween: (suspend () -> Unit)? = null
        // The reset's marker for g1, not the lost marker of a's own generation, which the reset places before its write.
        var replacedMarkerPrefix: String? = null
        val a = device("a", cloud, hook = { point, name ->
            if (point == SyncHookPoint.BEFORE_RETIRED_MARKER && replacedMarkerPrefix?.let(name::startsWith) == true) {
                syncBetween?.also { syncBetween = null }?.invoke()
            }
        })
        val b = device("b", cloud)
        val (g1, g1Files) = generationMadeCurrentAgainPastItsMarkersGrace(cloud, a)
        replacedMarkerPrefix = "ks-$g1-"

        var syncedBetween = false
        syncBetween = {
            val g3 = generationOf(cloud)
            assertNotEquals(g1, g3, "the pointer write went through")
            assertTrue(markersIn(cloud).none { it == StaleCloudFiles.markerName(g1, g3) }, "the marker is not there yet")
            b.syncOk()
            assertEquals(g3, b.generation())
            assertTrue(cloud.names().containsAll(g1Files), "kept by the sync in between: ${cloud.names()}")
            syncedBetween = true
        }
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        assertTrue(syncedBetween)
        val g3 = generationOf(cloud)
        assertTrue(StaleCloudFiles.markerName(g1, g3) in markersIn(cloud), "the marker landed")

        now += 60_000
        b.syncOk()
        assertTrue(cloud.names().containsAll(g1Files), "kept once the marker is there: ${cloud.names()}")
        assertTrue(staleDeletes.none { it in g1Files })
    }


    @Test
    fun aBackupGoesByItsServerSideAgeHoweverOldItsNameSays() = runTest {
        // The writer's clock ran far behind: the name claims a year ago, but the server wrote it now.
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.syncOk()
        val bak = bakName(now - 365 * MILLIS_PER_DAY)
        cloud.put(bak, byteArrayOf(1))

        val written = now
        a.syncOk()
        assertTrue(bak in cloud.names())

        now = written + KS_STALE_GENERATION_GRACE_MS - 1
        a.syncOk()
        assertTrue(bak in cloud.names(), "only ${now - written} ms old by the server's clock")

        now = written + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertTrue(bak !in cloud.names())
        assertEquals(listOf(bak), staleDeletes)
    }


    @Test
    fun anUnmarkedGenerationAndAnOldFormBackupAreNeverDeleted() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.syncOk()
        val unmarked = cloud.plantNamed(ids(), createdAt = now - 365 * MILLIS_PER_DAY)
        val oldForm = "keryx-20230101-000000.db.gz.bak"
        cloud.put(oldForm, byteArrayOf(1))
        a.syncOk()

        now += 10 * KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertTrue(cloud.names().containsAll(listOf(unmarked, oldForm)), "${cloud.names()}")
        assertEquals(emptyList(), staleDeletes)
    }


    /**
     * b stays in the old generation, with a change it never sent, while a resets and — 30 days on —
     * deletes that generation. b's next sync rejoins the new one with a full send, and nothing is lost
     * on either side.
     */
    @Test
    fun aDeviceLeftInADeletedGenerationRejoinsWithItsUnsentChangeAndNothingIsLost() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        val g1 = generationOf(cloud)
        b.db.insertFeed("fbUnsent", now = 3)
        assertTrue(b.outbox().isNotEmpty(), "b holds a change it has not sent")

        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        a.db.insertFeed("faAfterReset", now = 4)
        val firstSeen = now
        a.syncOk()
        now = firstSeen + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertTrue(transportsOf(cloud, g1).isEmpty(), "the old generation is gone: ${cloud.names()}")

        now += 60_000
        b.syncOk() // rejoins the new generation with a full send
        assertEquals(generationOf(cloud), b.state(works.merc.keryx.app.core.SYNC_STATE_KS_GENERATION))
        a.syncOk()

        val expected = setOf("fa", "fb", "fbUnsent", "faAfterReset")
        assertEquals(expected, feedIds(a))
        assertEquals(expected, feedIds(b))
        assertTrue(b.outbox().isEmpty())
    }


    @Test
    fun aNonResettingDeviceDeletesTooAndTwoDevicesDeletingTheSameFilesBothSucceed() = runTest {
        val cloud = FakeCloudStorage()
        val b = device("b", cloud)
        var inside: (suspend () -> Unit)? = null
        val a = device("a", cloud, onStaleDelete = { inside?.let { inside = null; it() } })
        a.syncOk()
        b.syncOk()
        val g1Files = transportsOf(cloud, generationOf(cloud))

        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        b.syncOk() // rejoins
        a.syncOk()
        now += KS_STALE_GENERATION_GRACE_MS

        // b deletes everything while a is about to delete its first file; a then deletes files already gone.
        inside = { b.syncOk() }
        a.syncOk()
        assertNull(inside)
        assertEquals(g1Files.sorted(), deletedBy("b"), "the device that did not reset deletes them")
        assertEquals(g1Files.sorted(), deletedBy("a"))
        assertTrue(cloud.names().none { it in g1Files })
        a.syncOk()
        b.syncOk()
    }



    @Test
    fun theGracePeriodIsCountedOnTheServersClockAloneNotTheDevices() = runTest {
        val cloud = FakeCloudStorage()
        val (a, oldFiles) = afterReset(cloud)
        var serverNow = now
        cloud.serverClock = { serverNow }
        val markedAt = serverNow

        now += 10 * KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertEquals(emptyList(), staleDeletes, "the device's clock jumping ahead deletes nothing")

        serverNow = markedAt + KS_STALE_GENERATION_GRACE_MS - 1
        a.syncOk()
        assertTrue(cloud.names().containsAll(oldFiles - oldFiles.filter { it.endsWith(".bak") }.toSet()))

        serverNow = markedAt + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        assertTrue(cloud.names().none { it in oldFiles }, "${cloud.names()}")
    }


    /**
     * #1: a generation still being created has no marker, so it is never deleted however far a device's
     * clock jumps. Device b — not the device resetting — lists a's new generation while a's reset is
     * between uploading its base and writing the pointer (forced from a's [SyncHookPoint.AFTER_SEND_UPLOAD]),
     * with its own clock 60 days ahead; the reset then crashes there, so the generation stays half-made.
     */
    @Test
    fun aGenerationBeingCreatedIsNeverDeletedHoweverFarADevicesClockJumps() = runTest {
        val cloud = FakeCloudStorage()
        var duringReset: (suspend () -> Unit)? = null
        val a = device("a", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.AFTER_SEND_UPLOAD) duringReset?.let { duringReset = null; it() }
        })
        val b = device("b", cloud)
        val serverNow = now
        cloud.serverClock = { serverNow }
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.syncOk()
        val g1 = generationOf(cloud)

        duringReset = {
            now += 60 * MILLIS_PER_DAY
            b.syncOk()
            throw SimulatedCrash()
        }
        assertFailsWith<SimulatedCrash> { a.repo.resetCloudData() }
        assertEquals(g1, generationOf(cloud), "the pointer was never replaced")
        val halfMade = cloud.transportNames().map { it.generation }.toSet() - g1
        assertEquals(1, halfMade.size, "the base of the generation being created")
        val halfMadeFiles = transportsOf(cloud, halfMade.single())

        now += 60 * MILLIS_PER_DAY
        b.syncOk()
        b.syncOk()
        assertTrue(cloud.names().containsAll(halfMadeFiles), "${cloud.names()}")
        assertTrue(markersIn(cloud).isEmpty(), "nothing marks a generation being created")
        assertEquals(emptyList(), staleDeletes)
    }


    @Test
    fun aGenerationAnEarlierVersionsResetLeftUnmarkedAndAnOldFormBackupStayForYears() = runTest {
        val cloud = FakeCloudStorage()
        val (a, oldFiles) = afterReset(cloud)
        // An earlier version's reset placed no marker; its archives had the earlier form.
        markersIn(cloud).forEach { cloud.files.remove(it) }
        val oldForm = "keryx-20231114-221320.db.gz.bak"
        val oldFormSuffixed = "keryx-20231114-221320-1.db.gz.bak"
        cloud.put(oldForm, byteArrayOf(1))
        cloud.put(oldFormSuffixed, byteArrayOf(1))
        val bak = oldFiles.single { it.endsWith(".bak") }
        a.syncOk()

        now += 5 * 365 * MILLIS_PER_DAY // both clocks: the server's is the devices' here
        a.syncOk()
        a.syncOk()
        assertEquals(listOf(bak), staleDeletes, "only the new-form archive")
        assertTrue(cloud.names().containsAll(oldFiles - bak + oldForm + oldFormSuffixed), "${cloud.names()}")
    }

    /**
     * A retired generation is never pointed at again: a and b share g1, b resets to g2 (and then adds a change only g2
     * holds), a does not sync meanwhile, and the pointer is removed from outside the app — with g1's marker too when
     * [removeMarker]. a's next sync finds no pointer while its own generation g1, which it has sent into, is retired;
     * it leaves g1 for a new generation g3 rather than pointing at it, retiring g1 with its receipt. Returns a, b, g1,
     * g2 and g3.
     */
    private suspend fun TestScope.pointerGoneWithOwnRetiredGeneration(removeMarker: Boolean): PointerGone {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        val g1 = generationOf(cloud)
        assertTrue(checkNotNull(a.state(works.merc.keryx.app.core.SYNC_STATE_KS_LAST_SEQ)).toLong() >= 1)
        now += 60_000
        assertIs<Result.Ok<Unit>>(b.repo.resetCloudData())
        val g2 = generationOf(cloud)
        b.db.insertFeed("fbAfterReset", now = 3)
        b.syncOk()
        assertEquals(setOf(StaleCloudFiles.markerName(g1, g2)), markersIn(cloud))
        if (removeMarker) cloud.files.remove(StaleCloudFiles.markerName(g1, g2))
        // The pointer removed from outside the app, before a ever saw the reset.
        cloud.files.remove(SYNC_POINTER_PATH.removePrefix("/"))

        now += 60_000
        a.syncOk()
        val g3 = generationOf(cloud)
        assertTrue(g3 != g1 && g3 != g2, "a new generation, never g1 again: $g3")
        assertEquals(g3, a.generation())
        assertTrue(transportsOf(cloud, g3).any { TransportFileName.parse(it)?.kind == TransportFileKind.BASE }, "a's full send is its base")
        assertTrue(retiredByReceipt(cloud, g1), "g1 is retired by its receipt: ${cloud.names()}: ${cloud.names()}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
        assertTrue(a.db.hasFeed("fa") && a.db.hasFeed("fb"))
        return PointerGone(a, b, g1, g2, g3)
    }

    private data class PointerGone(val a: SyncDevice, val b: SyncDevice, val g1: String, val g2: String, val g3: String)

    @Test
    fun aDeviceWhoseOwnGenerationIsRetiredReplacesItWhenThePointerIsGone() = runTest {
        val (a, b, _, _, g3) = pointerGoneWithOwnRetiredGeneration(removeMarker = false)
        now += 60_000
        b.syncOk()
        assertEquals(g3, b.generation(), "b rejoined the new generation")
        a.syncOk()
        val expected = setOf("fa", "fb", "fbAfterReset")
        assertEquals(expected, feedIds(a), "b's change made after the reset reached a")
        assertEquals(expected, feedIds(b))
    }

    /**
     * The pointer and g1's marker are both gone, so nothing in the cloud says g1 is retired ("Never pointed at again"
     * under "Stale Generations and Archives" in `docs/sync-architecture.md`). a still does not point at g1 — whose
     * files go 30 days after b's reset — but replaces it, b rejoins a's new generation with a full send, and the data
     * of both devices comes together there. Later syncs leave the pointer alone.
     */
    @Test
    fun withoutThePointerAndTheMarkerTheDeviceStillNeverPointsAtItsRetiredGenerationAgain() = runTest {
        val (a, b, g1, _, g3) = pointerGoneWithOwnRetiredGeneration(removeMarker = true)
        val cloud = a.cloud as FakeCloudStorage
        assertTrue(markersIn(cloud).isEmpty(), "no retirement marker: ${markersIn(cloud)}")
        assertTrue(retiredByReceipt(cloud, g1), "g1 is retired anew, by a's receipt: ${cloud.names()}")

        now += 60_000
        b.syncOk()
        assertEquals(g3, b.generation(), "b rejoined the new generation")
        a.syncOk()
        val expected = setOf("fa", "fb", "fbAfterReset")
        assertEquals(expected, feedIds(a), "b's change only g2 held reached a")
        assertEquals(expected, feedIds(b))

        a.syncOk()
        b.syncOk()
        assertEquals(g3, generationOf(a.cloud as FakeCloudStorage), "no further replacement")
    }


    @Test
    fun aMarkerTheResetFailedToPlaceIsPlacedByTheNextSync() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_RETIRED_MARKER) cloud.queueCreate(Result.Err(CloudStorageException("HTTP 500")))
        })
        a.syncOk()
        val g1 = generationOf(cloud)
        now += 60_000

        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData(), "the reset still succeeds")
        val g2 = generationOf(cloud)
        assertNotEquals(g1, g2)
        assertTrue(markersIn(cloud).isEmpty())
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING), "the write won, so the retirement is confirmed")
        assertEquals("$g1|$g2", a.state(SYNC_STATE_KS_RETIRE_CONFIRMED), "kept for the next sync")

        // The next marker write fails as well: the record stays.
        a.syncOk()
        assertTrue(markersIn(cloud).isEmpty())
        assertEquals("$g1|$g2", a.state(SYNC_STATE_KS_RETIRE_CONFIRMED))

        a.repo.testHook = null
        a.syncOk()
        assertEquals(setOf(StaleCloudFiles.markerName(g1, g2)), markersIn(cloud))
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
        assertNull(a.state(SYNC_STATE_KS_RETIRE_CONFIRMED))
    }


    /**
     * a's reset sends its pointer write but never sees the outcome (it fails without a conflict, and here it did not
     * land), so its retirement stays pending. b resets before a syncs again: a's next sync finds the pointer naming
     * neither, so it cannot tell whether its write ever won and drops the record without placing its marker.
     */
    @Test
    fun aPendingRetirementIsDroppedWhenThePointerNamesAnotherGenerationByThen() = runTest {
        val cloud = FakeCloudStorage()
        var failPointerWrite = true
        val a = device("a", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_POINTER_REPLACE && failPointerWrite) {
                failPointerWrite = false
                cloud.queueUpload(Result.Err(CloudStorageException("HTTP 500")))
            }
        })
        val b = device("b", cloud)
        a.syncOk()
        b.syncOk()
        val g1 = generationOf(cloud)
        now += 60_000
        assertIs<Result.Err>(a.repo.resetCloudData())
        val g2 = a.generation()
        assertEquals(g1, generationOf(cloud), "the write did not land")
        assertEquals("$g1|$g2", a.state(SYNC_STATE_KS_RETIRE_PENDING))

        // b resets before a syncs again: the pointer names b's generation.
        now += 60_000
        assertIs<Result.Ok<Unit>>(b.repo.resetCloudData())
        val g3 = generationOf(cloud)
        assertNotEquals(g2, g3)

        a.syncOk()
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING), "cleared")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_CONFIRMED), "never confirmed")
        assertTrue(StaleCloudFiles.markerName(g1, g2) !in markersIn(cloud), "a, not knowing who won, places no marker of its own: ${markersIn(cloud)}")
        assertEquals(g3, a.generation())
    }

    /**
     * a's reset g1 → g2 wins but its marker write fails, and a resets again (g2 → g3) before any sync. While g1's marker
     * still cannot be placed, the second reset, which places it before replacing the pointer that names g1 as replaced
     * ([DeltaSync]'s `keepDiscardBeforeReplacing`), fails having written nothing; once it can, the reset places it and
     * goes on. Its record does not overwrite the first's retirement, which was confirmed by then: the next sync finishes
     * it, finding the marker already there.
     */
    @Test
    fun aConfirmedRetirementSurvivesALaterResetBeforeAnySync() = runTest {
        val cloud = FakeCloudStorage()
        var failMarker = true
        var g1: String? = null
        val a = device("a", cloud)
        cloud.createHook = { path, _ ->
            val name = path.substringAfterLast('/')
            if (failMarker && g1 != null && StaleCloudFiles.markerGeneration(name) == g1) cloud.queueCreateOf(name, Result.Err(CloudStorageException("HTTP 500")))
        }
        a.syncOk()
        val first = generationOf(cloud)
        g1 = first
        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g2 = generationOf(cloud)
        assertTrue(markersIn(cloud).isEmpty())
        assertEquals("$first|$g2", a.state(SYNC_STATE_KS_RETIRE_CONFIRMED))

        now += 60_000
        assertIs<Result.Err>(a.repo.resetCloudData())
        assertEquals(g2, generationOf(cloud), "the pointer still names g2")
        assertTrue(markersIn(cloud).isEmpty())
        assertEquals("$first|$g2", a.state(SYNC_STATE_KS_RETIRE_CONFIRMED))
        failMarker = false
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g3 = generationOf(cloud)
        assertEquals(setOf(StaleCloudFiles.markerName(first, g2), StaleCloudFiles.markerName(g2, g3)), markersIn(cloud))
        assertEquals("$first|$g2", a.state(SYNC_STATE_KS_RETIRE_CONFIRMED), "still there for the next sync")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))

        a.syncOk()
        assertEquals(setOf(StaleCloudFiles.markerName(first, g2), StaleCloudFiles.markerName(g2, g3)), markersIn(cloud))
        assertNull(a.state(SYNC_STATE_KS_RETIRE_CONFIRMED))
    }

    /**
     * a's reset g1 → g2 lands its pointer write, but the response is lost (an error other than a conflict), so a
     * never sees it win and its record stays pending. a's next reset finds the pointer naming g2 and replaces it: that
     * proves the first write won, so its retirement is confirmed rather than overwritten, and the next sync places both
     * markers.
     */
    @Test
    fun aResetWhoseLostResponseHidThatItWonIsConfirmedByTheNextReset() = runTest {
        val cloud = FakeCloudStorage()
        var loseResponse = true
        lateinit var a: SyncDevice
        a = device("a", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_POINTER_REPLACE && loseResponse) {
                loseResponse = false
                cloud.put(SYNC_POINTER_PATH, SyncPointer.encode(a.generation()).encodeToByteArray())
                cloud.queueUpload(Result.Err(CloudStorageException("HTTP 500")))
            }
        })
        a.syncOk()
        val g1 = generationOf(cloud)
        now += 60_000
        assertIs<Result.Err>(a.repo.resetCloudData())
        val g2 = a.generation()
        assertEquals(g2, generationOf(cloud), "the write landed")
        assertEquals("$g1|$g2", a.state(SYNC_STATE_KS_RETIRE_PENDING), "a never saw it win")

        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g3 = generationOf(cloud)
        assertEquals(setOf(StaleCloudFiles.markerName(g2, g3)), markersIn(cloud))
        assertEquals("$g1|$g2", a.state(SYNC_STATE_KS_RETIRE_CONFIRMED), "confirmed, not overwritten")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))

        a.syncOk()
        assertEquals(setOf(StaleCloudFiles.markerName(g1, g2), StaleCloudFiles.markerName(g2, g3)), markersIn(cloud))
        assertNull(a.state(SYNC_STATE_KS_RETIRE_CONFIRMED))
    }

    /**
     * The marker's `create` reports a conflict while no marker is there (as Nextcloud does for a locked folder): the
     * retirement is not taken as marked, stays recorded, and the next sync places the marker.
     */
    @Test
    fun aConflictCreatingAMarkerThatIsNotThereKeepsTheRecord() = runTest {
        val cloud = FakeCloudStorage()
        var conflict = true
        val a = device("a", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_RETIRED_MARKER && conflict) {
                conflict = false
                cloud.queueCreate(Result.Err(SyncConflictException()))
            }
        })
        a.syncOk()
        val g1 = generationOf(cloud)
        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g2 = generationOf(cloud)
        assertTrue(markersIn(cloud).isEmpty())
        assertEquals("$g1|$g2", a.state(SYNC_STATE_KS_RETIRE_CONFIRMED), "not taken as marked")

        a.syncOk()
        assertEquals(setOf(StaleCloudFiles.markerName(g1, g2)), markersIn(cloud))
        assertNull(a.state(SYNC_STATE_KS_RETIRE_CONFIRMED))
    }

    /** The same for a first device's lost generation: a conflict with no marker there keeps it in `ks_retire_lost`. */
    @Test
    fun aConflictCreatingALostGenerationsMarkerThatIsNotThereKeepsTheRecord() = runTest {
        val cloud = FakeCloudStorage()
        var inside: (suspend () -> Unit)? = null
        var conflict = true
        val a = device("a", cloud, hook = { point, name ->
            if (point == SyncHookPoint.AFTER_SEND_UPLOAD) inside?.let { inside = null; it() }
            // Every marker attempt of the first sync — its retry attempt's included — meets the conflict.
            if (point == SyncHookPoint.BEFORE_RETIRED_MARKER && isLostMarker(name) && conflict) {
                cloud.queueCreate(Result.Err(SyncConflictException()))
            }
        })
        val b = device("b", cloud)
        val created = mutableListOf<String>()
        inside = { created += a.generation(); b.syncOk() }
        a.syncOk()
        conflict = false
        val lost = created.single()
        assertTrue(markersIn(cloud).isEmpty(), "${cloud.names()}")
        assertEquals(lost, a.state(SYNC_STATE_KS_RETIRE_LOST), "not taken as marked")

        a.syncOk()
        // a left the lost generation after receiving from it, so its receipt retires it rather than the fixed marker.
        assertTrue(markersIn(cloud).isEmpty(), "${markersIn(cloud)}")
        assertTrue(retiredByReceipt(cloud, lost), "${cloud.names()}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))
    }

    /** A conflict because the marker is already there (placed from the hook, so `create` finds it) is success. */
    @Test
    fun aConflictCreatingAMarkerAlreadyThereCountsAsPlaced() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud, hook = { point, name ->
            if (point == SyncHookPoint.BEFORE_RETIRED_MARKER) cloud.put(name, byteArrayOf())
        })
        a.syncOk()
        val g1 = generationOf(cloud)
        now += 60_000
        val creates = cloud.createCount
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g2 = generationOf(cloud)
        assertTrue(cloud.createCount > creates)
        assertEquals(setOf(StaleCloudFiles.markerName(g1, g2)), markersIn(cloud))
        assertNull(a.state(SYNC_STATE_KS_RETIRE_CONFIRMED), "taken as marked")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
    }

    @Test
    fun aDisconnectForgetsTheConfirmedRetirements() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_RETIRED_MARKER) cloud.queueCreate(Result.Err(CloudStorageException("HTTP 500")))
        })
        a.syncOk()
        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        assertTrue(a.state(SYNC_STATE_KS_RETIRE_CONFIRMED) != null)

        a.repo.clearSyncFailureState()
        assertNull(a.state(SYNC_STATE_KS_RETIRE_CONFIRMED))
    }

    @Test
    fun aMalformedConfirmedRetirementsRecordIsDropped() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.syncOk()
        a.db.sync_stateQueries.upsert(SYNC_STATE_KS_RETIRE_CONFIRMED, "not-a-pair,x|y")
        a.syncOk()
        assertNull(a.state(SYNC_STATE_KS_RETIRE_CONFIRMED))
        assertTrue(markersIn(cloud).isEmpty())
    }


    @Test
    fun aCrashBetweenThePointerWriteAndTheMarkerIsRecoveredAfterARestart() = runTest {
        val cloud = FakeCloudStorage()
        var crash = true
        val a = device("a", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_RETIRED_MARKER && crash) {
                crash = false
                throw SimulatedCrash()
            }
        })
        a.syncOk()
        val g1 = generationOf(cloud)
        now += 60_000

        assertFailsWith<SimulatedCrash> { a.repo.resetCloudData() }
        val g2 = generationOf(cloud)
        assertNotEquals(g1, g2, "the pointer write went through")
        assertTrue(markersIn(cloud).isEmpty())
        assertEquals("$g1|$g2", a.state(SYNC_STATE_KS_RETIRE_CONFIRMED))

        a.restart()
        a.syncOk()
        assertEquals(setOf(StaleCloudFiles.markerName(g1, g2)), markersIn(cloud))
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
        assertNull(a.state(SYNC_STATE_KS_RETIRE_CONFIRMED))
    }


    /**
     * The pointer a's reset replaces cannot be read (rewritten as "not json"), so the generation it named is unknown. The
     * reset marks a's own generation g1, which it leaves either way, once its write has won — though a pointer named g1
     * (`ks_pointer_rev` is set) — and g1's files go 30 days later.
     */
    @Test
    fun aResetOverAnUnreadablePointerMarksItsOwnGenerationWhichGoesAfterThirtyDays() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val g1 = generationOf(cloud)
        val g1Files = transportsOf(cloud, g1)
        cloud.put(SYNC_POINTER_PATH, "not json".encodeToByteArray())
        now += 60_000

        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g2 = generationOf(cloud)
        assertEquals(setOf(StaleCloudFiles.markerName(g1, g2)), markersIn(cloud), "a's own generation is marked")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
        assertNull(a.state(SYNC_STATE_KS_RETIRE_CONFIRMED))
        a.syncOk()

        now += 2 * KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        a.syncOk()
        assertTrue(cloud.names().none { it in g1Files }, "${cloud.names()}")
    }

    /**
     * d, a first device, created the pointer for G with the response lost, so no revision of it is known (and d has sent
     * its base); b joins G. d then resets while the pointer reads as unusable, so the generation it names is unknown, and
     * the reset's base upload fails without a conflict. The reset fails having marked nothing: G, still the pointer's
     * generation, carries no marker and is not recorded as lost, so b's next sync goes on in G rather than repairing it,
     * and d rejoins G.
     */
    @Test
    fun aResetOverAnUnreadablePointerWhoseWriteFailsMarksNothing() = runTest {
        val cloud = FakeCloudStorage()
        var failBaseUpload = false
        val d = device("d", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_SEND_UPLOAD && failBaseUpload) {
                failBaseUpload = false
                cloud.queueCreate(Result.Err(CloudStorageException("simulated upload failure")))
            }
        })
        val b = device("b", cloud)
        d.db.insertFeed("fd", now = 1)
        cloud.queueCreateLostResponse(SYNC_POINTER_PATH, Result.Err(CloudStorageException("simulated lost response")))
        assertIs<Result.Err>(d.repo.sync())
        val g = generationOf(cloud)
        assertEquals(g, d.generation())
        assertNull(d.pointerRev())
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        assertEquals(g, b.generation())

        now += 60_000
        cloud.queueDownload(Result.Err(CloudDataIncompatibleException("Cloud sync pointer is unusable: simulated")))
        failBaseUpload = true
        assertIs<Result.Err>(d.repo.resetCloudData())
        assertFalse(failBaseUpload, "the reset's base upload failed")
        assertEquals(g, generationOf(cloud), "the pointer still names G")
        assertTrue(markersIn(cloud).isEmpty(), "nothing is marked: ${markersIn(cloud)}")
        assertNull(d.state(SYNC_STATE_KS_RETIRE_LOST))
        assertNull(d.state(SYNC_STATE_KS_RETIRE_PENDING))

        now += 60_000
        b.syncOk()
        assertEquals(g, generationOf(cloud), "no repair of G")
        assertEquals(g, b.generation())
        d.syncOk()
        assertEquals(g, d.generation(), "d rejoined G")
        b.syncOk()
        assertEquals(setOf("fd", "fb"), feedIds(d))
        assertEquals(setOf("fd", "fb"), feedIds(b))
        assertTrue(markersIn(cloud).none { it.startsWith("ks-$g-") }, "G is never marked: ${markersIn(cloud)}")
    }

    /**
     * The same d, whose pointer creation for G lost its response, resets while the pointer reads as unusable, and the
     * reset wins. Its own generation G, which it leaves, is marked by the reset's own marker once the write has won —
     * not as a lost generation before the write. b, leaving G for a pointer naming no replaced generation, receives
     * from it first and keeps its change.
     */
    @Test
    fun aResetOverAnUnreadablePointerMarksItsOwnGenerationOnceItWins() = runTest {
        val cloud = FakeCloudStorage()
        val d = device("d", cloud)
        val b = device("b", cloud)
        d.db.insertFeed("fd", now = 1)
        cloud.queueCreateLostResponse(SYNC_POINTER_PATH, Result.Err(CloudStorageException("simulated lost response")))
        assertIs<Result.Err>(d.repo.sync())
        val g = generationOf(cloud)
        b.db.insertFeed("fb", now = 2)
        b.syncOk()

        now += 60_000
        cloud.queueDownload(Result.Err(CloudDataIncompatibleException("Cloud sync pointer is unusable: simulated")))
        assertIs<Result.Ok<Unit>>(d.repo.resetCloudData())
        val fresh = generationOf(cloud)
        assertNotEquals(g, fresh)
        assertEquals(setOf(StaleCloudFiles.markerName(g, fresh)), markersIn(cloud), "G carries the reset's marker only")
        assertNull(d.state(SYNC_STATE_KS_RETIRE_LOST))
        assertNull(d.state(SYNC_STATE_KS_RETIRE_PENDING))
        assertNull(d.state(SYNC_STATE_KS_RETIRE_CONFIRMED))

        now += 60_000
        b.syncOk()
        assertEquals(fresh, b.generation())
        d.syncOk()
        assertEquals(setOf("fd", "fb"), feedIds(d))
        assertEquals(setOf("fd", "fb"), feedIds(b))
    }

    /**
     * a and x share g1, and the pointer is then rewritten to name gPrime, a generation neither of them is in (no fields,
     * as an earlier build's reset writes it). x sends a change into g1 and never syncs again; a resets. The reset
     * replaces gPrime, not g1, so a first receives x's change from g1, records g1 as lost, and goes on receiving from g1
     * afterwards; a's next sync retires g1 with its receipt naming the reset's generation. x's change is in the reset's
     * base and reaches a device joining later. Thirty days on, a's receiving from g1 ends.
     */
    @Test
    fun aResetOverAPointerNamingAnotherGenerationReceivesFromItsOwnFirst() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        val x = device("x", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        x.db.insertFeed("fx", now = 2)
        x.syncOk()
        a.syncOk()
        val g1 = generationOf(cloud)
        x.db.insertFeed("fxOnly", now = 3)
        x.syncOk()
        val gPrime = ids()
        cloud.put(SYNC_POINTER_PATH, SyncPointer.encode(gPrime).encodeToByteArray())

        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val fresh = generationOf(cloud)
        assertTrue(fresh != g1 && fresh != gPrime, "a new generation: $fresh")
        assertTrue(a.db.hasFeed("fxOnly"), "x's change was received from g1 before leaving it")
        assertTrue(markersIn(cloud).none { StaleCloudFiles.markerGeneration(it) == g1 }, "g1 gets no retirement marker: ${markersIn(cloud)}")
        assertEquals(g1, a.state(SYNC_STATE_KS_RETIRE_LOST), "g1 is recorded as lost")
        val trailing = TrailingReceiveRecord.decode(a.state(SYNC_STATE_KS_TRAILING_RECEIVE))
        assertTrue(g1 in trailing, "a goes on receiving from g1: $trailing")
        a.syncOk()
        assertTrue(retiredByReceipt(cloud, g1), "a's next sync retires g1 with its receipt: ${cloud.names()}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))

        val c = device("c", cloud)
        c.syncOk()
        assertEquals(setOf("fa", "fx", "fxOnly"), feedIds(c), "x's change reached the new generation")

        now += KS_STALE_GENERATION_GRACE_MS + 60_000
        a.syncOk()
        assertFalse(g1 in TrailingReceiveRecord.decode(a.state(SYNC_STATE_KS_TRAILING_RECEIVE)), "receiving from g1 ends once its files may go")
        a.syncOk()
        assertTrue(transportsOf(cloud, g1).isEmpty(), "g1's files go: ${cloud.names()}")
    }

    /**
     * As in [aResetOverAPointerNamingAnotherGenerationReceivesFromItsOwnFirst], but the download of x's last delta into
     * g1 fails (HTTP 503) during the receive before leaving. The reset fails with that error before anything else: a
     * stays in g1, the pointer still names gPrime, nothing is marked or recorded as lost, and nothing is recorded for the
     * trailing receive. The next reset receives x's change from g1 and goes through.
     */
    @Test
    fun aResetWhoseReceiveFromItsOwnGenerationFailsChangesNothing() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        val x = device("x", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        x.db.insertFeed("fx", now = 2)
        x.syncOk()
        a.syncOk()
        val g1 = generationOf(cloud)
        x.db.insertFeed("fxOnly", now = 3)
        x.syncOk()
        val xDevice = checkNotNull(x.state(SYNC_STATE_KS_DEVICE_ID))
        val xLast = cloud.transportNames()
            .filter { it.generation == g1 && it.device == xDevice && it.kind == TransportFileKind.DELTA }
            .maxBy { it.number }.fileName
        val gPrime = ids()
        cloud.put(SYNC_POINTER_PATH, SyncPointer.encode(gPrime).encodeToByteArray())
        val pointerRev = cloud.files.getValue(SYNC_POINTER_PATH.removePrefix("/")).rev

        now += 60_000
        var failed = false
        cloud.downloadHook = { name ->
            if (name == xLast && !failed) {
                failed = true
                cloud.queueDownload(Result.Err(CloudStorageException("HTTP 503")))
            }
        }
        val result = assertIs<Result.Err>(a.repo.resetCloudData())
        cloud.downloadHook = null
        assertTrue(failed, "x's last delta was downloaded before leaving g1")
        assertIs<CloudStorageException>(result.exception, "the injected download failure")
        assertEquals(g1, a.generation(), "a stays in g1")
        assertEquals(gPrime, generationOf(cloud), "the pointer still names gPrime")
        assertEquals(pointerRev, cloud.files.getValue(SYNC_POINTER_PATH.removePrefix("/")).rev, "the pointer is untouched")
        assertTrue(markersIn(cloud).isEmpty(), "nothing is marked: ${markersIn(cloud)}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
        assertNull(a.state(SYNC_STATE_KS_TRAILING_RECEIVE), "nothing is recorded for the trailing receive")
        assertFalse(a.db.hasFeed("fxOnly"), "nothing of the failed receive is merged")

        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val fresh = generationOf(cloud)
        assertTrue(fresh != g1 && fresh != gPrime, "a new generation: $fresh")
        assertTrue(a.db.hasFeed("fxOnly"), "x's change was received from g1 this time")
        val c = device("c", cloud)
        c.syncOk()
        assertEquals(setOf("fa", "fx", "fxOnly"), feedIds(c), "x's change reached a device joining later")
    }

    /**
     * A reset that loses its pointer write to another device's reset (forced: b resets from inside a's
     * reset, between a's base upload and its pointer write) marks the generation it created, which nothing
     * will ever point at, and joins b's; the base goes 30 days after the marker by the server's clock. b's pointer
     * replaced g1, not a's lost generation, so a leaves that one after receiving from it, and goes on receiving from it
     * until its files may go: the sync in which they may ends that, and the next deletes them.
     */
    @Test
    fun aResetLosingThePointerWriteMarksItsOwnGenerationAndJoinsTheWinners() = runTest {
        val cloud = FakeCloudStorage()
        var duringReset: (suspend () -> Unit)? = null
        val a = device("a", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.AFTER_SEND_UPLOAD) duringReset?.let { duringReset = null; it() }
        })
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.db.insertFeed("fb", now = 2)
        b.syncOk()
        a.syncOk()
        val g1 = generationOf(cloud)
        now += 60_000
        var winner: String? = null
        duringReset = {
            assertIs<Result.Ok<Unit>>(b.repo.resetCloudData())
            winner = generationOf(cloud)
        }

        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val gb = checkNotNull(winner)
        assertEquals(gb, generationOf(cloud), "b's reset won")
        assertEquals(gb, a.generation(), "a joined the winner's generation")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
        val lost = (cloud.transportNames().map { it.generation }.toSet() - g1 - gb).single()
        assertEquals(setOf(StaleCloudFiles.markerName(g1, gb), StaleCloudFiles.markerName(lost)), markersIn(cloud))
        val lostFiles = transportsOf(cloud, lost)
        val markedAt = now

        now = markedAt + KS_STALE_GENERATION_GRACE_MS - 1
        a.syncOk()
        assertTrue(cloud.names().containsAll(lostFiles))

        now = markedAt + KS_STALE_GENERATION_GRACE_MS
        a.syncOk()
        a.syncOk()
        assertTrue(cloud.names().none { it in lostFiles }, "${cloud.names()}")
        assertTrue(transportsOf(cloud, gb).isNotEmpty())
        b.syncOk()
        assertEquals(setOf("fa", "fb"), feedIds(a))
        assertEquals(setOf("fa", "fb"), feedIds(b))
    }


    /**
     * Two first devices: b creates the pointer while a is between uploading its first base and creating
     * the pointer (forced from a's [SyncHookPoint.AFTER_SEND_UPLOAD]). a marks the generation it lost
     * with, joins b's, and its lost base goes after 30 days.
     */
    @Test
    fun aFirstDeviceLosingThePointersCreationMarksItsGenerationWhichGoesAfterThirtyDays() = runTest {
        val cloud = FakeCloudStorage()
        var inside: (suspend () -> Unit)? = null
        val a = device("a", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.AFTER_SEND_UPLOAD) inside?.let { inside = null; it() }
        })
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        b.db.insertFeed("fb", now = 2)
        inside = { b.syncOk() }

        a.syncOk()
        assertNull(inside)
        val gb = generationOf(cloud)
        assertEquals(gb, a.generation(), "a joined b's generation")
        val lost = (cloud.transportNames().map { it.generation }.toSet() - gb).single()
        assertEquals(setOf(StaleCloudFiles.markerName(lost)), markersIn(cloud))
        val lostFiles = transportsOf(cloud, lost)
        val markedAt = now

        now = markedAt + KS_STALE_GENERATION_GRACE_MS - 1
        a.syncOk()
        assertTrue(cloud.names().containsAll(lostFiles))
        now = markedAt + KS_STALE_GENERATION_GRACE_MS
        // a left its lost generation after receiving from it (the winner's pointer is a created one), so the sync in
        // which its files may go ends a's receiving from it ("Receiving afterwards"); the next deletes them.
        a.syncOk()
        assertTrue(cloud.names().containsAll(lostFiles))
        a.syncOk()
        assertTrue(cloud.names().none { it in lostFiles })
        b.syncOk()
        assertEquals(setOf("fa", "fb"), feedIds(a))
        assertEquals(setOf("fa", "fb"), feedIds(b))
    }


    /**
     * Whether [name] is a marker that retires a generation this device lost the pointer write for: the fixed form, or —
     * once this device has left it after receiving from it — its receipt marker.
     */
    private fun isLostMarker(name: String): Boolean =
        StaleCloudFiles.markerGeneration(name)?.let { name == StaleCloudFiles.markerName(it) } == true ||
            SyncFileNames.receiptMarker(name) != null

    /**
     * A first device loses the pointer's creation to b (forced from a's [SyncHookPoint.AFTER_SEND_UPLOAD]) and
     * its marker write fails. The lost generation stays recorded, so when the pointer then looks absent (removed
     * here, as Drive's lag could hide it) a does not point at that generation again but starts a fresh one; the
     * next sync whose marker write works places the marker and drops the record.
     */
    @Test
    fun aFirstDevicesFailedLostMarkerIsRetriedAndItsGenerationNeverPointedAt() = runTest {
        val cloud = FakeCloudStorage()
        var inside: (suspend () -> Unit)? = null
        var failLostMarker = true
        var hidePointer = true
        val a = device("a", cloud, hook = { point, name ->
            if (point == SyncHookPoint.AFTER_SEND_UPLOAD) inside?.let { inside = null; it() }
            if (point == SyncHookPoint.BEFORE_RETIRED_MARKER && isLostMarker(name) && failLostMarker) {
                cloud.queueCreate(Result.Err(CloudStorageException("HTTP 500")))
                if (hidePointer) {
                    hidePointer = false
                    cloud.files.remove(SYNC_POINTER_PATH.removePrefix("/"))
                }
            }
        })
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        b.db.insertFeed("fb", now = 2)
        val created = mutableListOf<String>()
        inside = { created += a.generation(); b.syncOk() }

        a.syncOk()
        val lost = created.single()
        assertTrue(markersIn(cloud).isEmpty(), "every marker write failed: ${cloud.names()}")
        assertEquals(lost, a.state(SYNC_STATE_KS_RETIRE_LOST), "the lost generation is recorded")
        assertNotEquals(lost, a.generation(), "a did not point at the generation it lost again")
        assertNotEquals(lost, generationOf(cloud))

        failLostMarker = false
        a.syncOk()
        assertTrue(markersIn(cloud).isEmpty(), "${markersIn(cloud)}")
        assertTrue(retiredByReceipt(cloud, lost), "a left it after receiving from it: its receipt retires it: ${cloud.names()}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST), "forgotten once the receipt is placed")
        b.syncOk()
        a.syncOk()
        assertEquals(setOf("fa", "fb"), feedIds(a))
        assertEquals(setOf("fa", "fb"), feedIds(b))
    }

    /**
     * A first device loses the pointer's creation to b (forced from a's [SyncHookPoint.AFTER_SEND_UPLOAD]) and its
     * marker is placed — but listed only after a lag, and a's retry does not see b's pointer either. a still holds the
     * lost generation in `ks_retire_lost` (it has not left it), so it does not point at it again — a pointer create
     * there would pass, as Drive's duplicate does — but starts a fresh generation. The first sync after a has left the
     * lost generation forgets it, and a then joins b's: b's pointer was created where none was in place, so a leaves
     * the fresh generation as lost too (received from and marked), and forgets it by the sync after.
     */
    @Test
    fun aLostGenerationWhoseMarkerIsPlacedButNotListedYetIsNotPointedAtAgain() = runTest {
        val cloud = FakeCloudStorage()
        var inside: (suspend () -> Unit)? = null
        var lagMarker = true
        var pointerHidden = false
        var duplicateQueued = false
        val a = device("a", cloud, hook = { point, name ->
            if (point == SyncHookPoint.AFTER_SEND_UPLOAD) {
                inside?.let { inside = null; it() }
                // A base sent after the missed pointer read: the pointer create that follows passes (Drive's duplicate).
                if (pointerHidden && !duplicateQueued) {
                    duplicateQueued = true
                    cloud.queueCreate(Result.Ok(CloudFileMeta("duplicate-pointer")))
                }
            }
            if (point == SyncHookPoint.BEFORE_RETIRED_MARKER && isLostMarker(name) && lagMarker) {
                lagMarker = false
                // The marker is placed, but the next listings do not show it yet.
                cloud.listingDelay = { 10 }
            }
        })
        val b = device("b", cloud)
        cloud.metadataHook = { path ->
            if (path == SYNC_POINTER_PATH && !lagMarker && !pointerHidden) {
                pointerHidden = true
                cloud.listingDelay = { 0 }
                // The retry misses b's pointer.
                cloud.queueMetadata(Result.Ok(null))
            }
        }
        a.db.insertFeed("fa", now = 1)
        b.db.insertFeed("fb", now = 2)
        val created = mutableListOf<String>()
        inside = { created += a.generation(); b.syncOk() }

        a.syncOk()
        cloud.metadataHook = null
        val lost = created.single()
        val gb = generationOf(cloud)
        assertTrue(pointerHidden, "the lag was forced")
        assertEquals(setOf(StaleCloudFiles.markerName(lost)), markersIn(cloud), "the marker is placed")
        assertNotEquals(lost, a.generation(), "a did not point at the generation it lost again")
        assertNotEquals(gb, a.generation(), "but started a fresh one")
        assertEquals(lost, a.state(SYNC_STATE_KS_RETIRE_LOST), "kept until a leaves the generation")

        val fresh = a.generation()
        a.syncOk()
        assertEquals(gb, a.generation(), "a joined b's generation")
        // a left both after receiving from them, so their receipts retire them and settle the record.
        assertTrue(retiredByReceipt(cloud, lost), "${cloud.names()}")
        assertTrue(retiredByReceipt(cloud, fresh), "${cloud.names()}")
        assertFalse(StaleCloudFiles.markerName(fresh) in markersIn(cloud), "no retirement marker for the fresh one: ${markersIn(cloud)}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST), "both forgotten once their receipts are placed")
        a.syncOk()
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))
        b.syncOk()
        a.syncOk()
        assertEquals(setOf("fa", "fb"), feedIds(a))
        assertEquals(setOf("fa", "fb"), feedIds(b))
    }

    /**
     * A first device stops after its base is committed and before it creates the pointer (a crash forced from
     * [SyncHookPoint.AFTER_SEND_COMMIT]); b then creates the pointer for its own generation. a's next sync leaves the
     * generation it sent into, which no pointer ever named, after receiving from it, and retires it with its receipt
     * once its send into b's generation has gone out.
     */
    @Test
    fun aFirstDeviceInterruptedBeforeItsPointerMarksItsGenerationWhenItJoinsAnother() = runTest {
        val (a, own, gb) = firstDeviceInterruptedThenAnotherCreatesThePointer(SyncHookPoint.AFTER_SEND_COMMIT)
        val cloud = a.cloud as FakeCloudStorage
        assertTrue(transportsOf(cloud, own).isNotEmpty(), "a's base is in the cloud")
        assertTrue(markersIn(cloud).isEmpty(), "no retirement marker: ${markersIn(cloud)}")
        assertTrue(retiredByReceipt(cloud, own), "retired by a's receipt naming b's generation: ${cloud.names()}")
        assertEquals(gb, a.generation(), "a joined b's generation")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST), "forgotten once the receipt is placed")
        a.syncOk()
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))
        assertEquals(setOf("fa", "fb"), feedIds(a))
    }

    /** The same when a stopped in the middle of its base send (uploaded, not committed: `ks_attempt` left, seq 0). */
    @Test
    fun aFirstDeviceInterruptedMidBaseMarksItsGenerationWhenItJoinsAnother() = runTest {
        val (a, own, gb) = firstDeviceInterruptedThenAnotherCreatesThePointer(SyncHookPoint.AFTER_SEND_UPLOAD)
        val cloud = a.cloud as FakeCloudStorage
        assertTrue(markersIn(cloud).isEmpty(), "no retirement marker: ${markersIn(cloud)}")
        assertTrue(retiredByReceipt(cloud, own), "${cloud.names()}")
        assertEquals(gb, a.generation())
    }

    /**
     * A first device that joined its generation and sent nothing into it (the crash came before its base's send was
     * recorded: `ks_attempt` is removed to model that, and seq is 0). b's pointer was created where none was in place,
     * so a leaves its own generation as lost all the same — received from (nothing is there) and retired by a receipt
     * naming no file, for a generation with no files, which is harmless.
     */
    @Test
    fun aGenerationNothingWasSentIntoIsMarkedWhenLeftForACreatedPointer() = runTest {
        val (a, own, gb) = firstDeviceInterruptedThenAnotherCreatesThePointer(SyncHookPoint.BEFORE_SEND_UPLOAD, afterCrash = { d ->
            d.db.sync_stateQueries.delete(SYNC_STATE_KS_ATTEMPT)
        })
        val cloud = a.cloud as FakeCloudStorage
        assertTrue(transportsOf(cloud, own).isEmpty())
        assertTrue(markersIn(cloud).isEmpty(), "${cloud.names()}")
        assertTrue(retiredByReceipt(cloud, own), "${cloud.names()}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))
        assertEquals(gb, a.generation())
    }

    /**
     * The same, but b resets before a syncs again, so the pointer a finds is a reset's, whose `"replaced"` names b's
     * generation, not a's: no reset retired a's, so a leaves it as for a created pointer — received from (nothing is
     * there) and retired by its receipt, beside the reset's marker.
     */
    @Test
    fun aGenerationNothingWasSentIntoIsMarkedWhenLeftForAResetsPointerThatReplacedAnother() = runTest {
        val (a, own, gReset) = firstDeviceInterruptedThenAnotherCreatesThePointer(
            SyncHookPoint.BEFORE_SEND_UPLOAD,
            afterCrash = { d -> d.db.sync_stateQueries.delete(SYNC_STATE_KS_ATTEMPT) },
            beforeRejoin = { b ->
                now += 60_000
                assertIs<Result.Ok<Unit>>(b.repo.resetCloudData())
            },
        )
        val cloud = a.cloud as FakeCloudStorage
        assertTrue(transportsOf(cloud, own).isEmpty())
        assertTrue(retiredByReceipt(cloud, own), "${cloud.names()}")
        assertEquals(1, markersIn(cloud).size, "the reset's marker alone: ${markersIn(cloud)}")
        assertEquals(gReset, a.generation())
    }

    /**
     * A generation a pointer named (a created it, so `ks_pointer_rev` is known) and b's reset replaced: a joins the new
     * one with only the reset's marker, never the fixed form for a generation no pointer is known to have named.
     */
    @Test
    fun aGenerationAPointerNamedGetsNoFixedMarkerWhenLeft() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        b.syncOk()
        val g1 = generationOf(cloud)
        now += 60_000
        assertIs<Result.Ok<Unit>>(b.repo.resetCloudData())
        val g2 = generationOf(cloud)

        a.syncOk()
        assertEquals(g2, a.generation())
        assertEquals(setOf(StaleCloudFiles.markerName(g1, g2)), markersIn(cloud))
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))
    }

    /**
     * A first device a crashes at [crashAt] in its base send, [afterCrash] adjusts its state, b syncs and creates
     * the pointer for its own generation, then a restarts and syncs. Returns a, the generation a had created, and b's.
     */
    private suspend fun TestScope.firstDeviceInterruptedThenAnotherCreatesThePointer(
        crashAt: SyncHookPoint,
        afterCrash: (SyncDevice) -> Unit = {},
        beforeRejoin: suspend (SyncDevice) -> Unit = {},
    ): Triple<SyncDevice, String, String> {
        val cloud = FakeCloudStorage()
        var crash = true
        val a = device("a", cloud, hook = { point, _ ->
            if (point == crashAt && crash) {
                crash = false
                throw SimulatedCrash()
            }
        })
        val b = device("b", cloud)
        a.db.insertFeed("fa", now = 1)
        b.db.insertFeed("fb", now = 2)
        assertFailsWith<SimulatedCrash> { a.repo.sync() }
        val own = a.generation()
        assertNull(a.pointerRev())
        afterCrash(a)
        b.syncOk()
        beforeRejoin(b)
        val gb = generationOf(cloud)
        assertNotEquals(own, gb)
        a.restart()
        a.syncOk()
        return Triple(a, own, gb)
    }

    /**
     * A reset loses its pointer write to b's reset (forced inside it) and the marker for the generation it
     * created fails, during the reset and its follow-up sync. The record stays; the next sync places the marker.
     */
    @Test
    fun aResetsFailedLostMarkerIsRetriedByTheNextSync() = runTest {
        val cloud = FakeCloudStorage()
        var duringReset: (suspend () -> Unit)? = null
        var failLostMarker = true
        val a = device("a", cloud, hook = { point, name ->
            if (point == SyncHookPoint.AFTER_SEND_UPLOAD) duringReset?.let { duringReset = null; it() }
            if (point == SyncHookPoint.BEFORE_RETIRED_MARKER && isLostMarker(name) && failLostMarker) {
                cloud.queueCreate(Result.Err(CloudStorageException("HTTP 500")))
            }
        })
        val b = device("b", cloud)
        a.syncOk()
        b.syncOk()
        val g1 = generationOf(cloud)
        now += 60_000
        var lost: String? = null
        duringReset = {
            lost = a.generation()
            assertIs<Result.Ok<Unit>>(b.repo.resetCloudData())
        }

        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val gb = generationOf(cloud)
        assertEquals(gb, a.generation())
        assertEquals(checkNotNull(lost), a.state(SYNC_STATE_KS_RETIRE_LOST))
        assertEquals(setOf(StaleCloudFiles.markerName(g1, gb)), markersIn(cloud), "only b's marker")

        failLostMarker = false
        a.syncOk()
        assertEquals(setOf(StaleCloudFiles.markerName(g1, gb)), markersIn(cloud))
        assertTrue(retiredByReceipt(cloud, lost!!), "a left it after receiving from it: its receipt retires it: ${cloud.names()}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))
    }

    @Test
    fun aDisconnectForgetsTheLostGenerationsRecord() = runTest {
        val cloud = FakeCloudStorage()
        var inside: (suspend () -> Unit)? = null
        val a = device("a", cloud, hook = { point, name ->
            if (point == SyncHookPoint.AFTER_SEND_UPLOAD) inside?.let { inside = null; it() }
            if (point == SyncHookPoint.BEFORE_RETIRED_MARKER && isLostMarker(name)) {
                cloud.queueCreate(Result.Err(CloudStorageException("HTTP 500")))
            }
        })
        val b = device("b", cloud)
        inside = { b.syncOk() }
        a.syncOk()
        assertTrue(a.state(SYNC_STATE_KS_RETIRE_LOST) != null)

        a.repo.clearSyncFailureState()
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))
    }

    @Test
    fun aMalformedLostGenerationsRecordIsDropped() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.syncOk()
        a.db.sync_stateQueries.upsert(SYNC_STATE_KS_RETIRE_LOST, "not-a-generation,")
        a.syncOk()
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))
        assertTrue(markersIn(cloud).isEmpty())
    }

    /**
     * The local file the marker upload reads cannot be written or removed (a non-empty directory sits at its
     * path). The reset still succeeds and goes on to replace an unusable pre-delta `keryx.db.gz` with the stub;
     * the retirement stays recorded, and the next sync — once the path is free — places the marker.
     */
    @Test
    fun aLocalIoFailureWritingTheMarkerDoesNotStopTheReset() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.syncOk()
        val g1 = generationOf(cloud)
        val blocker = java.io.File(a.tempDir, "ks-retired-marker.json")
        check(blocker.mkdirs())
        java.io.File(blocker, "inside").writeText("x")
        cloud.put(CLOUD_DB_GZ_NAME, byteArrayOf(1, 2, 3))
        now += 60_000

        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g2 = generationOf(cloud)
        assertNotEquals(g1, g2)
        assertTrue(markersIn(cloud).isEmpty())
        assertEquals("$g1|$g2", a.state(SYNC_STATE_KS_RETIRE_CONFIRMED), "kept for the next sync")
        assertTrue(PreDeltaFiles.isStub(cloud.bytesOf(CLOUD_DB_GZ_NAME)), "the pre-delta file was still replaced")
        assertTrue(cloud.names().any { it.startsWith("keryx-archive-") }, "and archived: ${cloud.names()}")

        blocker.deleteRecursively()
        a.syncOk()
        assertEquals(setOf(StaleCloudFiles.markerName(g1, g2)), markersIn(cloud))
        assertNull(a.state(SYNC_STATE_KS_RETIRE_CONFIRMED))
    }

    /**
     * The pointer is gone (removed from outside the app) when a resets: the reset creates it, and the generation a
     * pointer named, g1, is recorded to be retired but not marked yet — a creation can seem to win next to a pointer a
     * lookup missed. a's next sync reads the pointer naming the reset's generation and marks g1 then.
     */
    @Test
    fun aResetFindingNoPointerMarksItsGenerationOnceThePointerNamesTheReset() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val g1 = generationOf(cloud)
        cloud.files.remove(SYNC_POINTER_PATH.removePrefix("/"))

        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g2 = generationOf(cloud)
        assertNotEquals(g1, g2)
        assertEquals(g2, a.generation())
        assertTrue(markersIn(cloud).isEmpty(), "nothing marked on the creation's success: ${markersIn(cloud)}")
        assertEquals("$g1|$g2", a.state(SYNC_STATE_KS_RETIRE_PENDING))

        now += 60_000
        a.syncOk()
        assertEquals(setOf(StaleCloudFiles.markerName(g1, g2)), markersIn(cloud), "g1 is marked once the pointer names g2")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
        assertNull(a.state(SYNC_STATE_KS_RETIRE_CONFIRMED))
    }

    /**
     * Both lookups miss the pointer during a's reset, whose creation then seems to win (Google Drive creating a second
     * pointer next to the one in place) while the pointer goes on naming g1. Nothing is marked: a's next sync reads the
     * pointer naming g1, drops the pending retirement and goes back to g1, whose files stay unmarked.
     */
    @Test
    fun aResetWhoseCreateOnlySeemedToWinMarksNothingWhileThePointerNamesTheOldGeneration() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        a.syncOk()
        val g1 = generationOf(cloud)
        cloud.queueMetadata(Result.Ok(null))
        cloud.queueMetadataListed(Result.Ok(null))
        cloud.queueCreateOf(SYNC_POINTER_PATH, Result.Ok(CloudFileMeta("seemingly-created")))

        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        assertEquals(g1, generationOf(cloud), "the pointer still names g1")
        assertNotEquals(g1, a.generation())
        assertTrue(markersIn(cloud).none { it.startsWith("ks-$g1-") }, "g1 is not marked: ${markersIn(cloud)}")

        now += 60_000
        a.syncOk()
        assertEquals(g1, a.generation(), "a went back to the pointer's generation")
        assertTrue(markersIn(cloud).none { it.startsWith("ks-$g1-") }, "g1 is still not marked: ${markersIn(cloud)}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_PENDING))
        assertNull(a.state(SYNC_STATE_KS_RETIRE_CONFIRMED))
        assertEquals(setOf("fa"), feedIds(a))
    }

    /**
     * a, a first device, stops after its base and before creating the pointer, so no pointer ever named g1; it then
     * resets. The reset records g1 as lost before leaving it, as a sync leaving it would, and a's next sync retires it
     * with its receipt, so its files can go.
     */
    @Test
    fun aResetMarksItsOwnNeverPointedAtGeneration() = runTest {
        val cloud = FakeCloudStorage()
        val a = device("a", cloud)
        a.db.insertFeed("fa", now = 1)
        cloud.queueCreateOf(SYNC_POINTER_PATH, Result.Err(CloudStorageException("simulated failure")))
        assertIs<Result.Err>(a.repo.sync())
        val g1 = checkNotNull(a.generation())
        assertNull(a.pointerRev())
        assertTrue(transportsOf(cloud, g1).isNotEmpty(), "a sent its base into g1")

        now += 60_000
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        val g2 = generationOf(cloud)
        assertNotEquals(g1, g2)
        assertEquals(g2, a.generation())
        assertEquals(g1, a.state(SYNC_STATE_KS_RETIRE_LOST), "g1 is recorded as lost")
        a.syncOk()
        assertTrue(retiredByReceipt(cloud, g1), "g1 is retired by a's receipt: ${cloud.names()}")
        assertNull(a.state(SYNC_STATE_KS_RETIRE_LOST))
    }
}
