package works.merc.keryx.app.domain

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KS_BODY_FILE_REUSE_MS
import works.merc.keryx.app.core.KS_SEND_MAX_BYTES
import works.merc.keryx.app.core.KS_SEND_MAX_GZ_BYTES
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_STATE_KS_DEVICE_ID
import works.merc.keryx.app.core.SyncConflictException
import works.merc.keryx.app.domain.TransportFixtures.article
import works.merc.keryx.app.domain.TransportFixtures.feed
import works.merc.keryx.app.insertFeed
import works.merc.keryx.app.platform.TransportConnections
import works.merc.keryx.app.platform.TransportOpenMode
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Sending the outbox in several deltas of limited size, and bodies too large for one in body files ([SendLimits]). */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SplitSendSyncTest : StaleCloudFilesSyncTestBase() {

    private fun TestScope.plainDevice(label: String, cloud: FakeCloudStorage, limits: SendLimits = LIMITS, hook: suspend (SyncHookPoint, String) -> Unit = { _, _ -> }) =
        device(label, cloud, compactionAllowed = { false }, hook = hook).also { it.sendLimits = limits }

    /** Text that does not pack small, so that both limits count. */
    private fun text(seed: Int, bytes: Int): String = Random(seed).let { r -> String(CharArray(bytes) { 'a' + r.nextInt(26) }) }

    private fun SyncDevice.exec(sql: String) = driver.execute(null, sql, 0)
    private fun SyncDevice.content(id: String) = db.articlesQueries.getById(id).executeAsOne().content
    private fun SyncDevice.places() = TransportConnections.open(file.absolutePath, TransportOpenMode.READ_ONLY).use { it.queryRows("SELECT pack FROM ks_body_location") }
    private fun FakeCloudStorage.deltas(after: Set<String> = emptySet()) =
        transportNames().filter { it.kind == TransportFileKind.DELTA && it.fileName !in after }.sortedBy { it.number }
    private fun FakeCloudStorage.packs() = names().mapNotNull(BodyFileName::parse)
    private fun FakeCloudStorage.articles(name: TransportFileName, columns: String = "id") =
        SyncFiles.query(checkNotNull(bytesOf(name.fileName)), "SELECT $columns FROM articles ORDER BY id").map { it.joinToString("|") }

    private suspend fun TestScope.started(label: String, cloud: FakeCloudStorage, hook: suspend (SyncHookPoint, String) -> Unit = { _, _ -> }) =
        plainDevice(label, cloud, hook = hook).also { it.db.insertFeed("f", now = 1); it.syncOk() }

    private fun later() { now += 60_000 }

    @Test
    fun theLimitsAreWellWithinWhatReceiversAndStoragesTake() {
        val limits = SendLimits()
        assertEquals(KS_SEND_MAX_GZ_BYTES to KS_SEND_MAX_BYTES, limits.packed to limits.unpacked)
        assertTrue(limits.packed * 2 <= works.merc.keryx.app.core.KS_RECEIVE_MAX_GZ_BYTES && limits.unpacked * 2 <= works.merc.keryx.app.core.KS_RECEIVE_MAX_BYTES)
        // Every device downloads what a delta carries, so a large text stays out of it.
        assertEquals(4L * 1024 * 1024, limits.inlineBody)
    }

    @Test
    fun aSmallSendIsOneDelta() = runTest {
        val cloud = FakeCloudStorage()
        val a = started("a", cloud)
        repeat(20) { a.exec(article("a$it", "f", content = text(it, 100))) }
        a.syncOk()
        assertEquals(1, cloud.deltas().size)
        assertEquals(emptyList(), cloud.packs())
    }

    @Test
    fun aLargeOutboxGoesOutInSeveralDeltasWithinTheLimits() = runTest {
        val cloud = FakeCloudStorage()
        val a = started("a", cloud)
        repeat(60) { a.exec(article("a${it + 10}", "f", content = text(it, 8_000))) }
        a.exec("UPDATE articles SET is_read = 1, read_at = 5 WHERE id = 'a10'")
        a.syncOk()
        assertTrue(a.outbox().isEmpty())
        val deltas = cloud.deltas()
        assertTrue(deltas.size in 3..12, "${deltas.size} deltas")
        assertEquals((1L..deltas.size).map { it + 1 }, deltas.map { it.number }, "one after another")
        for (name in deltas) {
            val packed = checkNotNull(cloud.bytesOf(name.fileName))
            val plain = SyncFiles.gunzip(packed)
            try {
                assertTrue(packed.size <= LIMITS.packed && plain.length() <= LIMITS.unpacked, "$name: ${packed.size}")
            } finally {
                plain.delete()
            }
        }
        // The read change came last, but its row goes out with its body all the same: the body's own change is not sent yet.
        assertEquals(listOf("1|1"), deltas.take(1).flatMap { cloud.articles(it, "is_read, content IS NOT NULL") }.take(1))
        val b = plainDevice("b", cloud)
        b.syncOk()
        assertEquals((0 until 60).map { text(it, 8_000) }, (0 until 60).map { b.content("a${it + 10}") })
    }

    /** Rows that hardly pack make the deltas smaller; those after them go out in as few files as if they had come alone. */
    @Test
    fun theDeltasGrowAgainOnceTheRowsPackWellAgain() = slowTest {
        suspend fun deltas(first: Int): Int {
            val cloud = FakeCloudStorage()
            val a = started("a", cloud).also { it.sendLimits = SendLimits(packed = 100_000, unpacked = 1_000_000, inlineBody = 50_000) }
            repeat(first) { a.exec(article("r${it + 100}", "f", content = text(it, 8_000))) }
            repeat(300) { a.exec(article("s${it + 100}", "f", content = "$it".padEnd(5_000))) }
            a.syncOk()
            return cloud.deltas().count { name -> cloud.articles(name).any { it.startsWith("s") } }
        }
        val alone = deltas(0)
        val behind = deltas(60)
        assertTrue(alone > 1 && behind <= alone + 4, "$behind deltas instead of $alone")
    }

    /** An article changed again behind the part a delta takes: what the first delta writes names a body it carries. */
    @Test
    fun aRowIsNeverSentBeforeTheBodyItNames() = runTest {
        val cloud = FakeCloudStorage()
        val a = started("a", cloud)
        a.exec(article("x", "f", content = "old"))
        a.syncOk()
        later()
        val known = cloud.names().toSet()
        a.exec("UPDATE articles SET is_read = 1, read_at = 5 WHERE id = 'x'") // light, and first
        repeat(40) { a.exec(article("a${it + 10}", "f", content = text(it, 8_000))) }
        val new = storedBody("new")
        a.exec("UPDATE articles SET content = 'new', body_hash = '${new.hash}', held_body_hash = '${new.hash}', body_updated_at = 999 WHERE id = 'x'")
        a.syncOk()
        val deltas = cloud.deltas(known)
        assertTrue(deltas.size > 1)
        assertEquals(listOf("new"), SyncFiles.query(checkNotNull(cloud.bytesOf(deltas.first().fileName)), "SELECT content FROM articles WHERE id = 'x'").map { it.single() })
    }

    @Test
    fun aBodyTooLargeForADeltaGoesIntoBodyFilesFirst() = runTest {
        val cloud = FakeCloudStorage()
        val a = started("a", cloud)
        val large = text(1, 700_000)
        a.exec(article("small", "f", content = "small"))
        a.exec(article("large", "f", content = large))
        a.exec(article("last", "f", content = "last"))
        a.syncOk()
        val delta = cloud.deltas().single()
        assertEquals(listOf("large|0", "last|1", "small|1"), cloud.articles(delta, "id, content IS NOT NULL"))
        assertTrue(cloud.packs().size >= 2, "it takes more than one file")
        cloud.packs().forEach { assertTrue(checkNotNull(cloud.bytesOf(it.fileName)).size <= LIMITS.packed + BodyFileSchema.PIECE_BYTES) }
        assertTrue(cloud.written.indexOf(delta.fileName) > cloud.written.indexOfLast { BodyFileName.parse(it) != null }, "the row last")
        val b = plainDevice("b", cloud)
        b.syncOk()
        assertEquals(large, b.content("large"))
        assertTrue(b.outbox().isEmpty())

        // Reading it moves the row alone.
        later()
        val written = cloud.written.size
        b.exec("UPDATE articles SET is_read = 1, read_at = 5 WHERE id = 'large'")
        b.syncOk()
        assertEquals(1, cloud.written.size - written)
    }

    @Test
    fun aSendStoppedBetweenFilesGoesOnWithoutSendingAnyAgain() = runTest {
        for (stopAt in listOf(SyncHookPoint.AFTER_SEND_COMMIT, SyncHookPoint.AFTER_SEND_UPLOAD, SyncHookPoint.BEFORE_BODY_UPLOAD, SyncHookPoint.BEFORE_SEND_UPLOAD)) {
            val cloud = FakeCloudStorage()
            var stop = false
            val a = started("a", cloud) { point, _ -> if (stop && point == stopAt) { stop = false; throw SimulatedCrash() } }
            repeat(40) { a.exec(article("a${it + 10}", "f", content = text(it, 8_000))) }
            a.exec(article("large", "f", content = text(99, 300_000)))
            stop = true
            assertFailsWith<SimulatedCrash> { a.repo.sync() }
            a.restart()
            later()
            a.syncOk()
            assertTrue(a.outbox().isEmpty())
            val ids = cloud.deltas().flatMap { cloud.articles(it) }
            assertEquals(ids.distinct().size, ids.size, "$stopAt: $ids")
            assertEquals(41, ids.size)
            assertEquals(cloud.written.size, cloud.written.distinct().size)
            val b = plainDevice("b", cloud)
            b.syncOk()
            assertEquals(text(99, 300_000), b.content("large"))
        }
    }

    /** What the body file holds is on record once it is there, so only a stop before that uploads it again. */
    @Test
    fun aBodyFileUploadedBeforeAStopIsUsedByTheNextSync() = runTest {
        val cloud = FakeCloudStorage()
        var stop = false
        val a = started("a", cloud) { point, _ -> if (stop && point == SyncHookPoint.BEFORE_SEND_RECORD) { stop = false; throw SimulatedCrash() } }
        a.exec(article("large", "f", content = text(1, 200_000)))
        stop = true
        assertFailsWith<SimulatedCrash> { a.repo.sync() }
        val packs = cloud.packs()
        assertEquals(1, packs.size)
        a.restart()
        later()
        a.syncOk()
        assertEquals(packs, cloud.packs())
        assertTrue(a.outbox().isEmpty())
    }

    /** A body of several files: a stop between two of them leaves it named nowhere, and only the rest is uploaded next. */
    @Test
    fun aBodyStoppedHalfwayGoesOnWithItsRemainingPieces() = runTest {
        val cloud = FakeCloudStorage()
        var uploads = 0
        val a = started("a", cloud) { point, _ -> if (point == SyncHookPoint.BEFORE_BODY_UPLOAD && ++uploads == 3) throw SimulatedCrash() }
        val large = text(1, 900_000)
        a.exec(article("large", "f", content = large))
        a.sendLimits = PIECE_LIMITS
        assertFailsWith<SimulatedCrash> { a.repo.sync() }
        val first = cloud.packs().toSet()
        assertEquals(2, first.size)
        assertEquals(emptyList(), cloud.deltas())
        a.restart()
        later()
        a.syncOk()
        val pieces = cloud.packs().flatMap { SyncFiles.query(checkNotNull(cloud.bytesOf(it.fileName)), "SELECT seq FROM bodies").map { row -> row.single() } }
        assertEquals(listOf("0", "1", "2", "3"), pieces.sortedBy { it?.toLong() })
        val b = plainDevice("b", cloud)
        b.syncOk()
        assertEquals(large, b.content("large"))
    }

    /** What the rows take is only an estimate: a delta that comes out too large is made of fewer. */
    @Test
    fun aDeltaThatPacksWorseThanExpectedIsMadeSmaller() = runTest {
        val cloud = FakeCloudStorage()
        val a = started("a", cloud)
        repeat(40) { a.exec(article("a${it + 10}", "f", content = text(it, 8_000))) }
        a.sendLimits = LIMITS.copy(packed = 40_000)
        a.syncOk()
        assertEquals((10 until 50).map { "a$it" }, cloud.deltas().flatMap { cloud.articles(it) }.sorted())
        cloud.deltas().forEach { assertTrue(checkNotNull(cloud.bytesOf(it.fileName)).size <= 40_000, it.fileName) }
    }

    /** A body file that is not listed any more, or is old enough to be deleted soon, is not named again. */
    @Test
    fun aBodyIsUploadedAgainWhenItsFileMayNotStay() = runTest {
        for (gone in listOf(true, false)) {
            val cloud = FakeCloudStorage().also { it.serverClock = { now } }
            val a = started("a", cloud)
            a.exec(article("large", "f", content = text(1, 200_000)))
            a.syncOk()
            val first = cloud.packs().single()
            if (gone) cloud.files.remove(first.fileName) else now += KS_BODY_FILE_REUSE_MS + 1
            a.exec("INSERT INTO sync_outbox (tbl, pk, heavy) VALUES ('articles', 'large', 1)")
            later()
            a.syncOk()
            val second = (cloud.packs() - first).single()
            assertEquals(
                listOf(second.fileName),
                SyncFiles.query(checkNotNull(cloud.bytesOf(cloud.deltas().last().fileName)), "SELECT pack FROM body_locations").map { it.single() },
            )
            // Still young: named again, not uploaded again.
            a.exec("INSERT INTO sync_outbox (tbl, pk, heavy) VALUES ('articles', 'large', 1)")
            later()
            a.syncOk()
            assertEquals(second, (cloud.packs() - first).single())
        }
    }

    @Test
    fun aBodyChangedWhileItIsUploadedIsUploadedAnew() = runTest {
        val cloud = FakeCloudStorage()
        lateinit var a: SyncDevice
        var edits = 0
        fun edit(n: Int) {
            val body = storedBody(text(n, 200_000))
            a.exec("UPDATE articles SET content = '${text(n, 200_000)}', body_hash = '${body.hash}', held_body_hash = '${body.hash}', body_updated_at = ${900 + n} WHERE id = 'large'")
        }
        var limit = 1
        a = started("a", cloud) { point, _ -> if (point == SyncHookPoint.AFTER_BODY_UPLOAD && edits < limit) edit(++edits) }
        a.exec(article("large", "f", content = text(0, 200_000)))
        a.syncOk()
        val b = plainDevice("b", cloud)
        b.syncOk()
        assertEquals(text(1, 200_000), b.content("large"))

        // One that never stops changing is left to a later sync, which the sync itself does not fail for.
        limit = 1_000
        edit(++edits)
        val syncedAt = a.repo.lastSyncedAt()
        later()
        a.syncOk()
        assertTrue(a.outbox().isNotEmpty() && edits < 20)
        assertEquals(syncedAt, a.repo.lastSyncedAt(), "a sync with something left to send is not a completed one")
        limit = 0
        later()
        a.syncOk()
        assertEquals(now, a.repo.lastSyncedAt())
        later()
        b.syncOk()
        assertEquals(a.content("large"), b.content("large"))
    }

    @Test
    fun aFailedUploadOfABodyFileFailsTheSendAndLosesNothing() = runTest {
        val cloud = FakeCloudStorage()
        val a = started("a", cloud)
        a.exec(article("large", "f", content = text(1, 200_000)))
        cloud.queueCreate(Result.Err(CloudStorageException("offline")))
        assertIs<CloudStorageException>(assertIs<Result.Err>(a.repo.sync()).exception)
        assertEquals(emptyList(), cloud.deltas())
        assertTrue(a.outbox().isNotEmpty())
        assertTrue(a.tempDir.list().orEmpty().none { "bodies" in it })
        later()
        a.syncOk()
        assertEquals(1, cloud.deltas().size)
    }

    /** A storage may answer a conflict having written nothing: the file is then not in the cloud, whatever its name says. */
    @Test
    fun aBodyFileThatConflictedButIsNotThereIsNotTakenForSent() = runTest {
        val cloud = FakeCloudStorage()
        val a = started("a", cloud)
        a.exec(article("large", "f", content = text(1, 200_000)))
        var refused: String? = null
        cloud.createHook = { path, _ ->
            val name = path.substringAfterLast('/')
            if (refused == null && BodyFileName.parse(name) != null) {
                refused = name
                cloud.queueCreateOf(name, Result.Err(SyncConflictException()))
            }
        }
        assertIs<CloudStorageException>(assertIs<Result.Err>(a.repo.sync()).exception)
        assertNotNull(refused)
        assertEquals(emptyList(), cloud.packs())
        assertEquals(emptyList(), cloud.deltas(), "no row names the body")
        assertEquals(emptyList(), a.places(), "nor does this device believe it is there")
        assertTrue(a.outbox().isNotEmpty())
        later()
        a.syncOk()
        assertEquals(1, cloud.packs().size)
        val b = plainDevice("b", cloud)
        b.syncOk()
        assertEquals(text(1, 200_000), b.content("large"))
    }

    /** A text that is not the one its name says goes out under its own name, and holds up nothing. */
    @Test
    fun aBodyThatIsNotWhatItsNameSaysIsRenamedAndSent() = runTest {
        val cloud = FakeCloudStorage()
        val a = started("a", cloud)
        val wrong = storedBody("something else").hash
        a.exec(article("large", "f", content = text(1, 200_000)))
        a.exec(article("last", "f", content = "last"))
        a.exec("UPDATE articles SET body_hash = '$wrong', held_body_hash = '$wrong' WHERE id = 'large'")
        a.syncOk()
        later()
        a.syncOk()
        assertTrue(a.outbox().isEmpty())
        assertEquals(storedBody(text(1, 200_000)).hash, a.db.articlesQueries.getById("large").executeAsOne().body_hash)
        val b = plainDevice("b", cloud)
        b.syncOk()
        assertEquals(text(1, 200_000) to "last", b.content("large") to b.content("last"))
    }

    /** One row that is too large by itself goes out alone: nothing could make it smaller. */
    /** The new name wins on a device that has merged the wrong one, whichever of the two sorts higher. */
    @Test
    fun aRenamedBodyReachesADeviceThatKnowsTheWrongName() = runTest {
        for (wrong in listOf("0".repeat(64), "f".repeat(64))) {
            val cloud = FakeCloudStorage()
            val a = started("a", cloud)
            val b = plainDevice("b", cloud)
            a.exec(article("x", "f", content = "short"))
            a.syncOk()
            b.syncOk()
            val large = text(9, 200_000)
            for (device in listOf(a, b)) device.exec("UPDATE articles SET content = '$large', body_hash = '$wrong', held_body_hash = '$wrong', body_updated_at = $now WHERE id = 'x'")
            b.exec("DELETE FROM sync_outbox")
            later()
            a.syncOk()
            later()
            b.syncOk()
            fun name(device: SyncDevice) = device.db.articlesQueries.getById("x").executeAsOne().body_hash
            assertEquals(storedBody(large).hash, name(a))
            assertEquals(name(a), name(b), wrong)
        }
    }

    @Test
    fun aSingleRowBeyondTheLimitsIsSentAlone() = runTest {
        val cloud = FakeCloudStorage()
        val a = started("a", cloud)
        a.exec(article("a1", "f", content = "one"))
        a.exec(feed("wide", title = text(1, 400_000)))
        a.exec(article("a2", "f", content = "two"))
        a.syncOk()
        assertTrue(a.outbox().isEmpty())
        val b = plainDevice("b", cloud)
        b.syncOk()
        assertEquals(400_000, assertNotNull(b.db.feedsQueries.getById("wide").executeAsOne().title).length)
        assertEquals("one" to "two", b.content("a1") to b.content("a2"))
    }

    /** b names a body it was told of but could not fetch; it passes on where that body is. */
    @Test
    fun aBodyNotHeldIsSentAsItsPlace() = runTest {
        val cloud = FakeCloudStorage()
        val a = started("a", cloud)
        a.exec(article("large", "f", content = text(1, 200_000)))
        a.syncOk()
        val pack = cloud.packs().single()
        val bytes = checkNotNull(cloud.files.remove(pack.fileName))
        val b = plainDevice("b", cloud)
        b.syncOk()
        assertEquals(null, b.content("large"))
        b.exec("INSERT INTO sync_outbox (tbl, pk, heavy) VALUES ('articles', 'large', 1)")
        later()
        b.syncOk()
        val sent = cloud.deltas().last { it.device == b.state(SYNC_STATE_KS_DEVICE_ID) }
        assertEquals(listOf(pack.fileName), SyncFiles.query(checkNotNull(cloud.bytesOf(sent.fileName)), "SELECT pack FROM body_locations").map { it.single() })
        cloud.files[pack.fileName] = bytes
        later()
        b.syncOk()
        assertEquals(text(1, 200_000), b.content("large"))
    }

    // ---- Joining ----

    /** What a joining device holds goes out as any change does, in deltas of limited size, without what the cloud has. */
    @Test
    fun aJoiningDeviceSendsWhatTheCloudLacksInSeveralDeltas() = runTest {
        val cloud = FakeCloudStorage()
        val a = started("a", cloud)
        repeat(20) { a.exec(article("shared${it + 10}", "f", content = text(it, 8_000))) }
        a.syncOk()
        later()
        val b = plainDevice("b", cloud)
        b.exec(feed("f"))
        repeat(20) { b.exec(article("shared${it + 10}", "f", content = text(it, 8_000))) }
        repeat(40) { b.exec(article("own${it + 10}", "f", content = text(100 + it, 8_000))) }
        val known = cloud.names().toSet()
        b.syncOk()
        val deltas = cloud.deltas(known)
        assertTrue(deltas.size > 1)
        assertEquals((10 until 50).map { "own$it" }, deltas.flatMap { cloud.articles(it) }.sorted())
        assertEquals(0L, b.capture().full_pending)
        assertTrue(b.outbox().isEmpty())
        later()
        a.syncOk()
        assertEquals(text(139, 8_000), a.content("own49"))
    }

    @Test
    fun aDeviceThatJoinsWithNothingNewSendsNothing() = runTest {
        val cloud = FakeCloudStorage()
        val a = started("a", cloud)
        a.exec(article("a1", "f", content = "one"))
        a.exec("INSERT INTO ks_v2_edge (kind, v2_id, id) VALUES ('tag', 'q', 't1')")
        a.syncOk()
        later()
        val b = plainDevice("b", cloud)
        b.exec("INSERT INTO ks_v2_edge (kind, v2_id, id) VALUES ('tag', 'q', 't1')")
        val known = cloud.written.size
        b.syncOk()
        assertEquals(known, cloud.written.size)
        assertEquals(0L, b.capture().full_pending)
    }

    /** Until all of it is sent, the rest waits for a network that allows large transfers, however the send was stopped. */
    @Test
    fun theRestOfAnInterruptedJoinIsStillALargeTransfer() = runTest {
        val cloud = FakeCloudStorage()
        started("a", cloud)
        later()
        var commits = 0
        var metered = false
        val b = device(
            "b", cloud, compactionAllowed = { false },
            hook = { point, _ -> if (point == SyncHookPoint.AFTER_SEND_COMMIT && ++commits == 2) throw SimulatedCrash() },
            automaticSyncScopeFlow = { kotlinx.coroutines.flow.flowOf(if (metered) AutoSyncScope.NO_BULK_TRANSFER else AutoSyncScope.FULL) },
        ).also { it.sendLimits = LIMITS }
        repeat(60) { b.exec(article("own${it + 10}", "f", content = text(it, 8_000))) }
        b.exec(feed("f"))
        assertFailsWith<SimulatedCrash> { b.repo.sync() }
        assertEquals(1L, b.capture().full_pending)
        val sent = cloud.written.size
        b.restart()
        metered = true
        later()
        b.repo.sync(SyncTrigger.AUTOMATIC)
        assertEquals(sent, cloud.written.size, "it waits")
        metered = false
        later()
        b.syncOk()
        assertEquals(0L, b.capture().full_pending)
        val ids = cloud.deltas().filter { it.device == b.state(SYNC_STATE_KS_DEVICE_ID) }.flatMap { cloud.articles(it) }
        assertEquals((10 until 70).map { "own$it" }, ids.sorted())
    }

    /** A device that has not fetched a body yet, and resets the cloud data, passes on where the body is. */
    @Test
    fun aFullSendSaysWhereTheBodiesNotHeldAre() = runTest {
        val cloud = FakeCloudStorage()
        val a = started("a", cloud)
        a.exec(article("large", "f", content = text(1, 200_000)))
        a.syncOk()
        val pack = cloud.packs().single()
        val file = checkNotNull(cloud.files.remove(pack.fileName))
        val b = plainDevice("b", cloud)
        b.syncOk()
        assertEquals(null, b.content("large"))
        later()
        assertIs<Result.Ok<*>>(b.repo.resetCloudData())
        cloud.files[pack.fileName] = file
        val c = plainDevice("c", cloud)
        later()
        c.syncOk()
        assertEquals(text(1, 200_000), c.content("large"))
    }

    private companion object {
        /** One piece of a body a file. */
        val PIECE_LIMITS = SendLimits(packed = 400_000, unpacked = 400_000, inlineBody = 50_000)
        val LIMITS = SendLimits(packed = 120_000, unpacked = 300_000, inlineBody = 50_000)
    }
}
