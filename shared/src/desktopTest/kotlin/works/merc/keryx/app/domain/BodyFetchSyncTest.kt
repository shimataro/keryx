package works.merc.keryx.app.domain

import app.cash.sqldelight.Query
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import works.merc.keryx.app.core.ArticleBody
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudDownloadNotSavedException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.NetworkCondition
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_STATE_INDEX_PENDING
import works.merc.keryx.app.core.SYNC_STATE_KS_UNUSABLE_BODY_FILES
import works.merc.keryx.app.core.TRANSPORT_HASH_HEX_DIGITS
import works.merc.keryx.app.core.UNUSABLE_BODY_FILE_RETRY_MS
import works.merc.keryx.app.domain.TransportFixtures.article
import works.merc.keryx.app.domain.TransportFixtures.feed
import works.merc.keryx.app.insert
import works.merc.keryx.app.insertFeed
import works.merc.keryx.app.platform.StoredBody
import works.merc.keryx.app.platform.TransportConnections
import works.merc.keryx.app.platform.TransportOpenMode
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Fetching article bodies from body files ([BodyFetcher]). No build writes such files yet, so each is planted, with a base
 * whose articles name bodies they do not carry.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class BodyFetchSyncTest : StaleCloudFilesSyncTestBase() {

    private val x = "0fffffff-ffff-4fff-bfff-ffffffffffff"

    private fun TestScope.plainDevice(
        label: String,
        cloud: FakeCloudStorage,
        automaticSyncScopeFlow: () -> Flow<AutoSyncScope> = { flowOf(AutoSyncScope.FULL) },
        hook: suspend (SyncHookPoint, String) -> Unit = { _, _ -> },
    ) = device(label, cloud, compactionAllowed = { false }, automaticSyncScopeFlow = automaticSyncScopeFlow, hook = hook)

    private suspend fun TestScope.newCloud() = FakeCloudStorage().also { plainDevice("a", it).syncOk() }

    private fun SyncDevice.content(id: String) = db.articlesQueries.getById(id).executeAsOne().content
    private fun SyncDevice.wanting() =
        TransportFixtures.rows(file, "SELECT id FROM articles WHERE body_hash IS NOT NULL AND held_body_hash IS NOT body_hash ORDER BY id")

    private fun FakeCloudStorage.base(vararg rows: String) = plantBase(generationOf(this), x, mapOf(x to 1L), feed("fx"), *rows)

    private fun FakeCloudStorage.countDownloads(name: BodyFileName): () -> Int {
        var count = 0
        val before = downloadHook
        downloadHook = { before?.invoke(it); if (it == name.fileName) count++ }
        return { count }
    }

    @Test
    fun aJoiningDeviceFetchesTheBodiesOfVisibleArticlesOnly() = runTest {
        val cloud = newCloud()
        val shown = storedBody("<p>shown needle</p>")
        val starred = storedBody("starred")
        val hidden = storedBody("hidden")
        val first = cloud.plantBodies(1, shown to null, starred to null)
        val second = cloud.plantBodies(2, hidden to null)
        cloud.base(
            article("shown", "fx", namesContent = "<p>shown needle</p>"),
            article("starred", "fx", namesContent = "starred", isStarred = 1, starredAt = 5, deletedAt = 9, deletedUpdatedAt = 9),
            article("hidden", "fx", namesContent = "hidden", deletedAt = 9, deletedUpdatedAt = 9),
            placeRow(shown, first), placeRow(starred, first), placeRow(hidden, second),
        )
        val ofFirst = cloud.countDownloads(first)
        val ofSecond = cloud.countDownloads(second)
        val c = plainDevice("c", cloud)
        c.syncOk()
        assertEquals("<p>shown needle</p>", c.content("shown"))
        assertEquals("starred", c.content("starred"))
        assertEquals(listOf("hidden"), c.wanting())
        assertEquals(1 to 0, ofFirst() to ofSecond())
        assertTrue(c.outbox().isEmpty(), "a fetched body is nothing to send")
        assertEquals(listOf("shown"), c.searchIds("needle"), "found by its body")
        assertTrue(c.tempDir.list().orEmpty().none { it.startsWith("ks-bodies") })

        // Issue #413: a device that did not know of the deletion stars the article, and every holder of its body is gone.
        cloud.plantDelta(
            generationOf(cloud), x, 2, feed("fx"),
            article("hidden", "fx", namesContent = "hidden", isStarred = 1, starredAt = 20, deletedAt = 9, deletedUpdatedAt = 9),
        )
        now += 60_000
        c.syncOk()
        assertEquals("hidden", c.content("hidden"), "visible again, its body is fetched")
        assertEquals(1, ofSecond())
        val downloads = cloud.downloadCount
        now += 60_000
        c.syncOk()
        assertEquals(downloads, cloud.downloadCount)
    }

    private fun SyncDevice.searchIds(word: String): List<String> =
        TransportFixtures.rows(file, "SELECT id FROM articles WHERE rowid IN (SELECT rowid FROM articles_fts WHERE articles_fts MATCH '\"$word\"')")

    @Test
    fun aHiddenArticlesBodyInAFileAtHandIsStoredToo() = runTest {
        val cloud = newCloud()
        val both = cloud.plantBodies(1, storedBody("one") to null, storedBody("two") to null)
        cloud.base(
            article("one", "fx", namesContent = "one"), article("two", "fx", namesContent = "two", deletedAt = 9, deletedUpdatedAt = 9),
            placeRow(storedBody("one"), both), placeRow(storedBody("two"), both),
        )
        val c = plainDevice("c", cloud)
        c.syncOk()
        assertEquals("one" to "two", c.content("one") to c.content("two"))
    }

    /** For a user about to leave the storage: from then on this device can hand on every text to the next one. */
    @Test
    fun aSyncForAllTextsFetchesThoseOfHiddenArticlesAndTheyReachTheNextStorage() = runTest {
        val cloud = newCloud()
        val hidden = storedBody("hidden")
        val gone = storedBody("gone")
        val file = cloud.plantBodies(1, hidden to null)
        cloud.base(
            article("hidden", "fx", namesContent = "hidden", deletedAt = 9, deletedUpdatedAt = 9),
            article("gone", "fx", namesContent = "gone", deletedAt = 9, deletedUpdatedAt = 9),
            placeRow(hidden, file), placeRow(gone, BodyFileName(1, 1, "0".repeat(TRANSPORT_HASH_HEX_DIGITS))),
        )
        val c = plainDevice("c", cloud)
        c.syncOk()
        assertEquals(2L, c.repo.countMissingTexts())

        assertIs<Result.Ok<Unit>>(c.repo.sync(hiddenBodiesToo = true))
        assertEquals("hidden", c.content("hidden"))
        assertEquals(1L, c.repo.countMissingTexts(), "the one the storage does not have either")
        assertTrue(c.outbox().isEmpty())

        val next = FakeCloudStorage()
        c.repo.clearSyncFailureState()
        c.cloudOverride = { next }
        c.syncOk()
        val d = plainDevice("d", next)
        d.syncOk()
        assertIs<Result.Ok<Unit>>(d.repo.sync(hiddenBodiesToo = true))
        assertEquals("hidden", d.content("hidden"))
    }

    @Test
    fun aBodyInPiecesOverSeveralFilesIsPutTogether() = runTest {
        val cloud = newCloud()
        val text = "é".repeat(BodyFileSchema.PIECE_BYTES)
        val large = storedBody(text)
        val summary = storedBody("a \u0000 summary", ArticleBody.KIND_SUMMARY)
        val first = cloud.plantBodies(1, large to 0L..0L)
        val second = cloud.plantBodies(2, large to 1L..1L, summary to null)
        cloud.base(
            article("large", "fx", namesContent = text), article("summary", "fx", namesContent = "x"),
            "UPDATE articles SET body_kind = 1, body_hash = '${summary.hash}' WHERE id = 'summary'",
            placeRow(large, first, 0, 2), placeRow(large, second, 1, 2), placeRow(summary, second),
        )
        val downloads = listOf(cloud.countDownloads(first), cloud.countDownloads(second))
        val c = plainDevice("c", cloud)
        c.syncOk()
        assertEquals(text, c.content("large"))
        assertEquals(listOf(1, 1), downloads.map { it() })
        assertEquals(
            summary.bytes.toHexString().uppercase(), TransportFixtures.rows(c.file, "SELECT hex(CAST(summary AS BLOB)) FROM articles WHERE id = 'summary'").single(),
        )
        assertEquals(emptyList(), c.wanting())
    }

    @Test
    fun aFileThatIsGoneOrDamagedLeavesItsArticlesWantingUntilItIsThere() = runTest {
        val cloud = newCloud()
        val lost = cloud.plantBodies(1, storedBody("lost") to null)
        val damaged = cloud.plantBodies(2, storedBody("damaged") to null)
        val good = cloud.plantBodies(3, storedBody("good") to null)
        cloud.base(
            article("lost", "fx", namesContent = "lost"), article("damaged", "fx", namesContent = "damaged"), article("good", "fx", namesContent = "good"),
            placeRow(storedBody("lost"), lost), placeRow(storedBody("damaged"), damaged), placeRow(storedBody("good"), good),
        )
        val lostBytes = checkNotNull(cloud.bytesOf(lost.fileName))
        val damagedBytes = checkNotNull(cloud.bytesOf(damaged.fileName))
        cloud.files.remove(lost.fileName)
        cloud.put(damaged.fileName, checkNotNull(cloud.bytesOf(good.fileName)))
        val c = plainDevice("c", cloud)
        c.syncOk()
        assertEquals("good", c.content("good"), "the other files are fetched all the same")
        assertEquals(listOf("damaged", "lost"), c.wanting())
        cloud.put(lost.fileName, lostBytes)
        cloud.put(damaged.fileName, damagedBytes)
        now += 60_000
        c.syncOk()
        assertEquals("lost" to "damaged", c.content("lost") to c.content("damaged"))
    }

    /** A new device of the group syncs, its one article's text being in one file, of schema [version]. */
    private suspend fun TestScope.withUnusableFile(cloud: FakeCloudStorage, version: Long = TransportSchema.VERSION): Triple<SyncDevice, BodyFileName, () -> Int> {
        val pack = cloud.plantBodies(1, storedBody("text") to null, version = version)
        cloud.base(article("a1", "fx", namesContent = "text"), placeRow(storedBody("text"), pack))
        val downloads = cloud.countDownloads(pack)
        return Triple(plainDevice("c", cloud), pack, downloads)
    }

    private suspend fun SyncDevice.syncLater(by: Long = 60_000) {
        now += by
        syncOk()
    }

    /** Downloading it again finds the same, so only another copy of it, or a long wait, is worth it. */
    @Test
    fun aDamagedBodyFileIsNotDownloadedByEverySync() = runTest {
        val cloud = newCloud()
        val (c, pack, downloads) = withUnusableFile(cloud)
        val sound = checkNotNull(cloud.bytesOf(pack.fileName))
        cloud.put(pack.fileName, byteArrayOf(1, 2, 3))
        c.syncOk()
        val first = downloads()
        assertTrue(first > 0)
        c.syncLater()
        c.syncLater()
        assertEquals(first, downloads())
        c.syncLater(by = UNUSABLE_BODY_FILE_RETRY_MS)
        assertEquals(first * 2, downloads(), "tried again in the end")
        c.syncLater()
        assertEquals(first * 2, downloads())
        assertEquals(BodyProblem.NOT_FOUND, c.repo.fetchBody(storedBody("text").hash))
        assertTrue(downloads() > first * 2, "the user's own request always tries")

        cloud.put(pack.fileName, sound)
        c.syncLater()
        assertEquals("text", c.content("a1"), "another copy is another chance")
    }

    @Test
    fun aBodyFileOfANewerFormatIsDownloadedAgainOnlyByAnotherBuild() = runTest {
        val cloud = newCloud()
        val (c, _, downloads) = withUnusableFile(cloud, version = TransportSchema.VERSION + 1)
        c.syncOk()
        c.syncLater()
        assertEquals(1, downloads())
        // As the record a build of another format left.
        val key = SYNC_STATE_KS_UNUSABLE_BODY_FILES
        val record = checkNotNull(c.db.sync_stateQueries.get(key).executeAsOneOrNull())
        val other = record.replace("\"checkedBy\":${TransportSchema.VERSION}", "\"checkedBy\":${TransportSchema.VERSION - 1}")
        assertNotEquals(record, other)
        c.db.sync_stateQueries.upsert(key, other)
        c.syncLater()
        assertEquals(2, downloads())
    }

    /** What failed for the connection's sake, or for this device's, says nothing about the file. */
    @Test
    fun aBodyFileThatCouldNotBeHadIsTriedByTheNextSync() = runTest {
        for (failure in listOf(CloudStorageException("HTTP 503"), CloudDownloadNotSavedException("No space left on device"))) {
            val cloud = newCloud()
            val (c, pack, _) = withUnusableFile(cloud)
            cloud.downloadHook = { if (it == pack.fileName) cloud.queueDownload(Result.Err(failure)) }
            c.syncOk()
            assertEquals(listOf("a1"), c.wanting())
            cloud.downloadHook = null
            c.syncLater()
            assertEquals("text", c.content("a1"))
        }
    }

    /** A new base names the segments of the one before it but for those that changed; their places are known already. */
    @Test
    fun onlySegmentsNotReadBeforeAreReadForTheirPlaces() = runTest {
        val cloud = newCloud()
        val generation = generationOf(cloud)
        val c = plainDevice("c", cloud)
        cloud.plantDelta(generation, x, 1, feed("fx"), article("a1", "fx", namesContent = "text"), article("a2", "fx", namesContent = "nowhere"))
        c.syncOk()
        val pack = cloud.plantBodies(1, storedBody("text") to null)
        val old = segmentFile(generation, x, 1, article("b1", "fx"))
        cloud.put(old.first.fileName, old.second)
        cloud.base(partRow(old))
        val asked = mutableListOf<String>()
        cloud.downloadHook = { asked += it }
        c.syncLater()
        assertTrue(old.first.fileName in asked)
        assertEquals(listOf("a1", "a2"), c.wanting())

        val new = segmentFile(generation, x, 2, article("a1", "fx", namesContent = "text"), placeRow(storedBody("text"), pack))
        cloud.put(new.first.fileName, new.second)
        cloud.base(partRow(old), partRow(new))
        asked.clear()
        // The copies downloaded are kept where the system may delete them.
        File(c.tempDir, "ks-cache").deleteRecursively()
        c.syncLater()
        assertTrue(new.first.fileName in asked)
        assertFalse(old.first.fileName in asked)
        assertEquals("text", c.content("a1"))
    }

    @Test
    fun anotherPlaceOfABodyIsUsedWhenOneIsGone() = runTest {
        val cloud = newCloud()
        val body = storedBody("text")
        val gone = cloud.plantBodies(1, body to null)
        val there = cloud.plantBodies(2, body to null, storedBody("other") to null)
        cloud.base(article("a1", "fx", namesContent = "text"), placeRow(body, gone), placeRow(body, there))
        // Still listed, so it is the first tried.
        cloud.ghostListings = { 100 }
        cloud.delete("/${gone.fileName}")
        val c = plainDevice("c", cloud)
        c.syncOk()
        assertEquals("text", c.content("a1"))
    }

    @Test
    fun aFailedDownloadStopsTheFetchWithoutFailingTheSync() = runTest {
        val cloud = newCloud()
        val packs = (1..3).map { cloud.plantBodies(it.toLong(), storedBody("t$it") to null) }
        cloud.base(*(1..3).flatMap { listOf(article("a$it", "fx", namesContent = "t$it"), placeRow(storedBody("t$it"), packs[it - 1])) }.toTypedArray())
        val requested = mutableListOf<String>()
        cloud.downloadHook = { name ->
            if (BodyFileName.parse(name) != null) {
                requested += name
                cloud.queueDownload(Result.Err(CloudStorageException("HTTP 503")))
            }
        }
        val c = plainDevice("c", cloud)
        c.syncOk()
        assertEquals(1, requested.size, "the next one would fail too")
        assertEquals(3, c.wanting().size)
        cloud.downloadHook = null
        now += 60_000
        c.syncOk()
        assertEquals(emptyList(), c.wanting())
    }

    @Test
    fun aNetworkThatAllowsChangesOnlyKeepsTheBodiesForLater() = runTest {
        val cloud = newCloud()
        val c = run {
            val net = Net()
            val device = plainDevice("c", cloud, automaticSyncScopeFlow = net.flow)
            device.syncOk()
            val pack = cloud.plantBodies(1, storedBody("text") to null)
            cloud.plantDelta(generationOf(cloud), x, 1, feed("fx"), article("a1", "fx", namesContent = "text"), placeRow(storedBody("text"), pack))
            net.set(NetworkCondition(metered = true, dataSaver = false))
            now += 60_000
            device.repo.sync(SyncTrigger.AUTOMATIC)
            assertEquals(listOf("a1"), device.wanting(), "the row is there, its body waits")
            net.set(NetworkCondition.UNRESTRICTED)
            now += 60_000
            device.repo.sync(SyncTrigger.AUTOMATIC)
            device
        }
        assertEquals("text", c.content("a1"))
    }

    /** A device that has merged an article whose text it did not fetch, as on a network that allows changes only. */
    private suspend fun TestScope.withoutText(cloud: FakeCloudStorage, net: Net, hook: suspend (SyncHookPoint, String) -> Unit = { _, _ -> }): Pair<SyncDevice, BodyFileName> {
        val device = plainDevice("c", cloud, automaticSyncScopeFlow = net.flow, hook = hook)
        device.syncOk()
        val pack = cloud.plantBodies(1, storedBody("needle") to null)
        cloud.plantDelta(generationOf(cloud), x, 1, feed("fx"), article("a1", "fx", namesContent = "needle"), placeRow(storedBody("needle"), pack))
        net.set(NetworkCondition(metered = true, dataSaver = false))
        now += 60_000
        device.repo.sync(SyncTrigger.AUTOMATIC)
        assertEquals(listOf("a1"), device.wanting())
        return device to pack
    }

    @Test
    fun theTextOfAnOpenedArticleIsFetchedAtOnceOnAnyNetwork() = runTest {
        val cloud = newCloud()
        val (c, _) = withoutText(cloud, Net())
        assertNull(c.repo.fetchBody(storedBody("needle").hash))
        testScheduler.runCurrent()
        assertEquals("needle", c.content("a1"))
        assertEquals(listOf("a1"), c.searchIds("needle"))
        assertTrue(c.outbox().isEmpty(), "a fetched body is nothing to send")
        assertTrue(c.tempDir.list().orEmpty().none { it.startsWith("ks-opened-body") })
    }

    /** The reader that asked is told of the text by the list it watches, and drops its call at that moment. */
    @Test
    fun theTextOfAnOpenedArticleIsIndexedThoughItsReaderHasMovedOnAsItWasStored() = runTest {
        val cloud = newCloud()
        lateinit var fetch: Deferred<BodyProblem?>
        val (c, _) = withoutText(cloud, Net()) { point, _ -> if (point == SyncHookPoint.BEFORE_BODY_STORE) fetch.cancel() }
        fetch = async(start = CoroutineStart.LAZY) { c.repo.fetchBody(storedBody("needle").hash) }
        assertFailsWith<CancellationException> { fetch.await() }
        testScheduler.runCurrent()
        assertEquals("needle", c.content("a1"))
        assertEquals(listOf("a1"), c.searchIds("needle"))
    }

    /** The mark is set while a sync is between its indexing and clearing it, and must outlive that sync, whatever is indexed by then. */
    @Test
    fun aTextStoredWhileASyncEndsItsIndexingStaysMarkedForTheNextSync() = runTest {
        val cloud = newCloud()
        lateinit var c: SyncDevice
        var armed = false
        c = withoutText(cloud, Net()) { point, _ ->
            if (point == SyncHookPoint.BEFORE_INDEX_MARK_CLEARED && armed) {
                armed = false
                assertNull(c.repo.fetchBody(storedBody("needle").hash))
                // As an indexing stopped between converting the text and adding the row to the index.
                c.driver.execute(null, "UPDATE articles SET search_text = 'needle' WHERE id = 'a1'", 0)
                c.driver.execute(null, "DELETE FROM ks_search_pending", 0)
            }
        }.first
        cloud.plantDelta(generationOf(cloud), x, 2, feed("fx"), article("a2", "fx", namesContent = null))
        armed = true
        now += 60_000
        c.repo.sync(SyncTrigger.AUTOMATIC)
        assertFalse(armed)
        assertNotNull(c.state(SYNC_STATE_INDEX_PENDING))
        now += 60_000
        c.syncOk()
        assertNull(c.state(SYNC_STATE_INDEX_PENDING))
        assertEquals(listOf("a1"), c.searchIds("needle"))
    }

    @Test
    fun theIndexingMarkStaysWhileAnArticleIsStillPending() = runTest {
        val cloud = newCloud()
        lateinit var c: SyncDevice
        var armed = false
        c = withoutText(cloud, Net()) { point, _ ->
            // An article whose text changed while it was being converted is left pending by that indexing.
            if (point == SyncHookPoint.BEFORE_INDEX_MARK_CLEARED && armed) c.driver.execute(null, "INSERT INTO ks_search_pending SELECT rowid FROM articles", 0)
        }.first
        cloud.plantDelta(generationOf(cloud), x, 2, feed("fx"), article("a2", "fx", namesContent = null))
        armed = true
        now += 60_000
        c.repo.sync(SyncTrigger.AUTOMATIC)
        assertNotNull(c.state(SYNC_STATE_INDEX_PENDING))
        armed = false
        now += 60_000
        c.syncOk()
        assertNull(c.state(SYNC_STATE_INDEX_PENDING))
    }

    /** Held until a sync is in the middle of its receive, so waiting for that sync would never end. */
    @Test
    fun theTextOfAnOpenedArticleDoesNotWaitForARunningSync() = runTest {
        val cloud = newCloud()
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var hold = false
        val (c, _) = withoutText(cloud, Net()) { _, _ -> }
        cloud.plantDelta(generationOf(cloud), x, 2, feed("fx"), article("a2", "fx", namesContent = null))
        cloud.downloadHook = { name -> if (hold && BodyFileName.parse(name) == null) { reached.complete(Unit); release.await() } }
        hold = true
        now += 60_000
        val sync = async { c.repo.sync(SyncTrigger.AUTOMATIC) }
        reached.await()
        assertNull(c.repo.fetchBody(storedBody("needle").hash))
        assertEquals("needle", c.content("a1"))
        assertTrue(sync.isActive)
        release.complete(Unit)
        assertTrue(sync.await() is Result.Ok)
        assertEquals(emptyList(), c.wanting())
    }

    @Test
    fun whyAnOpenedArticlesTextCannotBeHadIsTold() = runTest {
        val cloud = newCloud()
        val (c, pack) = withoutText(cloud, Net())
        val hash = storedBody("needle").hash
        cloud.queueDownload(Result.Err(CloudStorageException("offline")))
        cloud.queueMetadata(Result.Err(CloudStorageException("offline")))
        assertEquals(BodyProblem.UNREACHABLE, c.repo.fetchBody(hash))
        cloud.queueDownload(Result.Err(CloudAuthException("expired")))
        cloud.queueMetadata(Result.Err(CloudAuthException("expired")))
        assertEquals(BodyProblem.SIGN_IN_NEEDED, c.repo.fetchBody(hash))
        cloud.delete("/${pack.fileName}")
        assertEquals(BodyProblem.NOT_FOUND, c.repo.fetchBody(hash))
        assertEquals(listOf("a1"), c.wanting(), "the next sync goes on trying")
        c.connected = false
        assertEquals(BodyProblem.NOT_CONNECTED, c.repo.fetchBody(hash))
    }

    @Test
    fun aFaultOfThisDeviceIsNotTakenForAMissingText() = runTest {
        val cloud = newCloud()
        val (c, _) = withoutText(cloud, Net())
        val hash = storedBody("needle").hash
        cloud.queueDownload(Result.Err(CloudDownloadNotSavedException("No space left on device")))
        assertEquals(BodyProblem.LOCAL_FAULT, c.repo.fetchBody(hash), "the download cannot be written")

        File(c.tempDir, "ks-opened-body-2-0.db/x").mkdirs()
        assertEquals(BodyProblem.LOCAL_FAULT, c.repo.fetchBody(hash), "the file cannot be unpacked")

        c.driver.execute(null, "CREATE TRIGGER refuse BEFORE UPDATE OF held_body_hash ON articles BEGIN SELECT RAISE(ABORT, 'locked'); END", 0)
        assertEquals(BodyProblem.LOCAL_FAULT, c.repo.fetchBody(hash), "the text cannot be stored")
        c.driver.execute(null, "DROP TRIGGER refuse", 0)
        assertNull(c.repo.fetchBody(hash))
    }

    @Test
    fun aTextInAFileOfANewerFormatAsksForAnUpdate() = runTest {
        val cloud = newCloud()
        val (c, pack) = withoutText(cloud, Net())
        cloud.files.remove(pack.fileName)
        c.learnPlace(cloud.plantBodies(2, storedBody("needle") to null, version = TransportSchema.VERSION + 1))
        assertEquals(BodyProblem.NEWER_VERSION, c.repo.fetchBody(storedBody("needle").hash))
    }

    /** A disconnect does not wait for the download, and the download does not outlive it. */
    @Test
    fun aDisconnectStopsTheFetchOfAnOpenedArticlesText() = runTest {
        val cloud = newCloud()
        val (c, pack) = withoutText(cloud, Net())
        val reached = CompletableDeferred<Unit>()
        cloud.downloadHook = { name -> if (name == pack.fileName) { reached.complete(Unit); awaitCancellation() } }
        val fetch = async { c.repo.fetchBody(storedBody("needle").hash) }
        reached.await()
        c.repo.clearSyncFailureState { c.connected = false }
        assertEquals(BodyProblem.NOT_CONNECTED, fetch.await())
    }

    private fun SyncDevice.learnPlace(pack: BodyFileName) =
        driver.execute(null, "INSERT INTO ks_body_location (hash, seq, count, pack) VALUES ('${storedBody("needle").hash}', 0, 1, '${pack.fileName}')", 0)

    /** The request is answered while the credentials are being revoked, before the fetch has heard that the connection goes. */
    @Test
    fun aDisconnectIsNotTakenForAnExpiredSignIn() = runTest {
        val cloud = newCloud()
        val (c, pack) = withoutText(cloud, Net())
        val revoked = CompletableDeferred<Unit>()
        cloud.downloadHook = { name ->
            if (name == pack.fileName) {
                cloud.queueDownload(Result.Err(CloudAuthException("revoked")))
                cloud.queueMetadata(Result.Err(CloudAuthException("revoked")))
                backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    c.repo.clearSyncFailureState { revoked.await(); c.connected = false }
                }
            }
        }
        val fetch = async { c.repo.fetchBody(storedBody("needle").hash) }
        testScheduler.runCurrent()
        assertTrue(fetch.isActive, "what the reader shows waits for what the connection becomes")
        revoked.complete(Unit)
        assertEquals(BodyProblem.NOT_CONNECTED, fetch.await())
    }

    /** The article is opened when the new credentials are in place but the connect has not ended yet. */
    @Test
    fun anArticleOpenedWhileAConnectIsEndingIsFetchedOverTheNewConnection() = runTest {
        val cloud = newCloud()
        val (c, pack) = withoutText(cloud, Net())
        c.connected = false
        val selected = CompletableDeferred<Unit>()
        val written = CompletableDeferred<Unit>()
        val downloaded = CompletableDeferred<Unit>()
        cloud.downloadHook = { name -> if (name == pack.fileName) downloaded.await() }
        val connect = async {
            c.repo.clearSyncFailureState {
                c.connected = true
                c.learnPlace(pack)
                selected.complete(Unit)
                written.await()
            }
        }
        selected.await()
        val fetch = async { c.repo.fetchBody(storedBody("needle").hash) }
        testScheduler.runCurrent()
        written.complete(Unit)
        connect.await()
        testScheduler.runCurrent()
        downloaded.complete(Unit)
        assertNull(fetch.await())
        assertEquals("needle", c.content("a1"))
    }

    @Test
    fun aFetchStoppedByASwitchIsMadeAgainOverTheNewConnection() = runTest {
        val cloud = newCloud()
        val (c, pack) = withoutText(cloud, Net())
        val reached = CompletableDeferred<Unit>()
        cloud.downloadHook = { name -> if (name == pack.fileName && reached.complete(Unit)) awaitCancellation() }
        val fetch = async { c.repo.fetchBody(storedBody("needle").hash) }
        reached.await()
        c.repo.clearSyncFailureState { c.learnPlace(pack) }
        assertNull(fetch.await())
        assertEquals("needle", c.content("a1"))
    }

    /** The text shows as soon as it is stored; the others its file holds, no further transfer, are stored behind it. */
    @Test
    fun theTextOfAnOpenedArticleIsStoredBeforeTheOthersOfItsFile() = runTest {
        val cloud = newCloud()
        val rest = CompletableDeferred<Unit>()
        var stores = 0
        val c = plainDevice("c", cloud, hook = { point, _ -> if (point == SyncHookPoint.BEFORE_BODY_STORE && ++stores == 2) rest.await() })
        c.syncOk()
        // The last in the order the file is read in.
        val bodies = (1..4).map { storedBody("needle$it") }.sortedBy { it.hash }
        val opened = bodies.last()
        val pack = cloud.plantBodies(1, *bodies.map { it to null }.toTypedArray())
        c.wantBodies(bodies, pack)

        assertNull(c.repo.fetchBody(opened.hash))
        testScheduler.runCurrent()
        assertEquals(listOf(opened.bytes.decodeToString()), bodies.mapNotNull { c.content(it.hash) }, "nothing else was waited for")

        rest.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(emptyList(), c.wanting())
        assertEquals(4, (1..4).sumOf { c.searchIds("needle$it").size })
        assertTrue(c.tempDir.list().orEmpty().none { it.startsWith("ks-opened-body") })
    }

    /** The reader sees the text as soon as it is committed, by a read of its own, and may move on before the fetch gets to say so. */
    @Test
    fun theOthersOfAFileAreStoredThoughTheReaderMovedOnRightAfterTheCommitOfItsText() = runTest {
        val cloud = newCloud()
        lateinit var fetch: Deferred<BodyProblem?>
        val c = plainDevice("c", cloud, hook = { point, _ -> if (point == SyncHookPoint.AFTER_BODY_STORE) fetch.cancel().also { yield() } })
        c.syncOk()
        val bodies = (1..4).map { storedBody("needle$it") }
        c.wantBodies(bodies, cloud.plantBodies(1, *bodies.map { it to null }.toTypedArray()))
        fetch = async(start = CoroutineStart.LAZY) { c.repo.fetchBody(bodies.first().hash) }
        assertFailsWith<CancellationException> { fetch.await() }
        testScheduler.runCurrent()
        assertEquals(emptyList(), c.wanting())
        assertEquals(4, (1..4).sumOf { c.searchIds("needle$it").size })
    }

    @Test
    fun movingOnToAnotherArticleStopsTheDownload() = runTest {
        val cloud = newCloud()
        val (c, pack) = withoutText(cloud, Net())
        val reached = CompletableDeferred<Unit>()
        var stopped = false
        cloud.downloadHook = { name ->
            if (name == pack.fileName) {
                reached.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    stopped = true
                }
            }
        }
        val fetch = async { c.repo.fetchBody(storedBody("needle").hash) }
        reached.await()
        fetch.cancel()
        testScheduler.runCurrent()
        assertTrue(stopped)
        assertNull(c.content("a1"))
        assertTrue(c.tempDir.list().orEmpty().none { it.startsWith("ks-opened-body") })
    }

    /** Articles (each called by its body's hash) that name [bodies], kept in [pack], without holding them. */
    private fun SyncDevice.wantBodies(bodies: List<StoredBody>, pack: BodyFileName) = db.transaction {
        db.insertFeed("wanting")
        for (body in bodies) {
            db.articlesQueries.insert(
                id = body.hash, feed_id = "wanting", guid = body.hash, url = "https://article/${body.hash}", title = "Title",
                summary = null, content = null, author = null, published_at = 1, thumbnail_url = null, is_read = 0, read_at = null,
                is_starred = 0, starred_at = null, cached_at = 0, search_text = "", updated_at = 0, created_at = 0,
            )
            driver.execute(null, "UPDATE articles SET body_kind = 1, body_hash = '${body.hash}' WHERE id = '${body.hash}'", 0)
            driver.execute(null, "INSERT INTO ks_body_location (hash, seq, count, pack) VALUES ('${body.hash}', 0, 1, '${pack.fileName}')", 0)
        }
    }

    /** Fetching for one article, or for none, must not cost what the whole database holds. */
    @Test
    fun neitherWhatIsWantedNorAnOpenedArticleNeedsAWalkOverTheArticles() = runTest {
        val cloud = newCloud()
        val c = plainDevice("c", cloud)
        c.syncOk()
        val opened = storedBody("opened")
        c.wantBodies(listOf(opened), cloud.plantBodies(1, opened to null))
        c.wantBodies((1..300).map { storedBody("t$it") }, BodyFileName(2, 300, "0".repeat(TRANSPORT_HASH_HEX_DIGITS)))
        val reads = CountingSqlDriver(c.driver)
        val fetcher = BodyFetcher(reads, c.tempDir.absolutePath, clock = { now })

        assertNull(fetcher.fetchOne(cloud, opened.hash, {}, {}))
        assertTrue(reads.rows < 20, "${reads.rows} rows read")
        fetcher.fetchWanted(cloud, emptyMap(), mayTransfer = { false })
        fetcher.lacksPlace(emptySet())

        val scans = reads.statements.filter { "articles" in it }.associateWith { sql ->
            TransportConnections.open(c.file.absolutePath, TransportOpenMode.READ_ONLY).use { db ->
                db.queryRows("EXPLAIN QUERY PLAN $sql").map { it[3].orEmpty() }
            }
        }.filterValues { plan -> plan.any { it.startsWith("SCAN articles") && "idx_articles_body_wanted" !in it || "idx_articles_published" in it } }
        assertEquals(emptyMap(), scans)
        assertTrue(reads.statements.any { "ORDER BY published_at" in it })
    }

    @Test
    fun aBodyReplacedWhileItsFileIsReadIsLeftAlone() = runTest {
        val cloud = newCloud()
        val pack = cloud.plantBodies(1, storedBody("old") to null)
        cloud.base(article("a1", "fx", namesContent = "old"), placeRow(storedBody("old"), pack))
        lateinit var c: SyncDevice
        val newer = storedBody("newer")
        c = plainDevice("c", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_BODY_STORE) {
                c.driver.execute(
                    null,
                    "UPDATE articles SET content = 'newer', body_hash = '${newer.hash}', held_body_hash = '${newer.hash}', body_updated_at = 999 WHERE id = 'a1'",
                    0,
                )
            }
        })
        c.syncOk()
        assertEquals("newer", c.content("a1"))
        assertEquals(emptyList(), c.wanting())
        assertTrue(c.outbox().any { it.pk == "a1" }, "the edit is still to be sent")
    }

    /** What the lists show does not change with a text: they are read again once, when the texts are searchable, not per file. */
    @Test
    fun theListsAreToldOfFetchedTextsOnceAndTheReaderOfEach() = runTest {
        val cloud = newCloud()
        val packs = (1..3).map { cloud.plantBodies(it.toLong(), storedBody("text$it") to null) }
        cloud.base(*(1..3).flatMap { listOf(article("a$it", "fx", namesContent = "text$it"), placeRow(storedBody("text$it"), packs[it - 1])) }.toTypedArray())
        var told = 0
        val toldAtStores = mutableListOf<Int>()
        val storedAtStores = mutableListOf<Int>()
        lateinit var c: SyncDevice
        c = plainDevice("c", cloud, hook = { point, _ ->
            if (point == SyncHookPoint.BEFORE_BODY_STORE) {
                toldAtStores += told
                storedAtStores += c.repo.storedBodies.value
            }
        })
        val listener = Query.Listener { told++ }
        c.driver.addListener("articles", listener = listener)
        c.syncOk()
        c.driver.removeListener("articles", listener = listener)
        assertEquals(1, toldAtStores.distinct().size)
        assertEquals(toldAtStores.first() + 1, told)
        assertEquals(listOf(0, 1, 2), storedAtStores.map { it - storedAtStores.first() })
        assertEquals(3, (1..3).sumOf { c.searchIds("text$it").size })
    }

    @Test
    fun aFetchStoppedBetweenFilesGoesOnFromThere() = runTest {
        val cloud = newCloud()
        val packs = (1..2).map { cloud.plantBodies(it.toLong(), storedBody("text$it") to null) }
        cloud.base(*(1..2).flatMap { listOf(article("a$it", "fx", namesContent = "text$it"), placeRow(storedBody("text$it"), packs[it - 1])) }.toTypedArray())
        val counts = packs.map { cloud.countDownloads(it) }
        var stores = 0
        val c = plainDevice("c", cloud, hook = { point, _ -> if (point == SyncHookPoint.BEFORE_BODY_STORE && ++stores == 2) throw SimulatedCrash() })
        assertFailsWith<SimulatedCrash> { c.repo.sync() }
        assertEquals(1, c.wanting().size)
        c.restart()
        now += 60_000
        c.syncOk()
        assertEquals(emptyList(), c.wanting())
        assertEquals(3, counts.sumOf { it() }, "the body stored is not fetched again")
        assertEquals(listOf("a1", "a2"), (1..2).flatMap { c.searchIds("text$it") }.sorted(), "both are indexed")
    }

    @Test
    fun aBodyStoredBeforeAStopIsIndexedByTheNextSyncThoughItFetchesNothing() = runTest {
        val cloud = newCloud()
        val packs = (1..2).map { cloud.plantBodies(it.toLong(), storedBody("text$it") to null) }
        cloud.base(*(1..2).flatMap { listOf(article("a$it", "fx", namesContent = "text$it"), placeRow(storedBody("text$it"), packs[it - 1])) }.toTypedArray())
        var stores = 0
        val c = plainDevice("c", cloud, hook = { point, _ -> if (point == SyncHookPoint.BEFORE_BODY_STORE && ++stores == 2) throw SimulatedCrash() })
        assertFailsWith<SimulatedCrash> { c.repo.sync() }
        c.restart()
        packs.forEach { cloud.files.remove(it.fileName) }
        now += 60_000
        c.syncOk()
        assertEquals(1, c.wanting().size)
        assertEquals(1, (1..2).sumOf { c.searchIds("text$it").size }, "the one stored is found by its body")
    }

    @Test
    fun aFileWithPiecesOfTwoBodiesIsDownloadedOnce() = runTest {
        val cloud = newCloud()
        val texts = listOf("a", "b").map { it.repeat(BodyFileSchema.PIECE_BYTES + 1) }
        val (a, b) = texts.map { storedBody(it) }
        val packs = listOf(cloud.plantBodies(1, a to 0L..0L), cloud.plantBodies(2, a to 1L..1L, b to 0L..0L), cloud.plantBodies(3, b to 1L..1L))
        cloud.base(
            article("a1", "fx", namesContent = texts[0]), article("b1", "fx", namesContent = texts[1]),
            placeRow(a, packs[0], 0, 2), placeRow(a, packs[1], 1, 2), placeRow(b, packs[1], 0, 2), placeRow(b, packs[2], 1, 2),
        )
        val counts = packs.map { cloud.countDownloads(it) }
        val c = plainDevice("c", cloud)
        c.syncOk()
        assertEquals(texts, listOf("a1", "b1").map { c.content(it) })
        assertEquals(listOf(1, 1, 1), counts.map { it() })
    }

    /** c merged every change through deltas, so it never read the base whose segment says where a body was moved to. */
    @Test
    fun aBodyWithoutAKnownPlaceIsLookedForInTheNewestBaseOnce() = runTest {
        val cloud = newCloud()
        val generation = generationOf(cloud)
        val c = plainDevice("c", cloud)
        cloud.plantDelta(generation, x, 1, feed("fx"), article("a1", "fx", namesContent = "text"), article("a2", "fx", namesContent = "nowhere"))
        c.syncOk()
        assertEquals(listOf("a1", "a2"), c.wanting())
        val downloads = cloud.downloadCount
        now += 60_000
        c.syncOk()
        assertEquals(downloads, cloud.downloadCount, "without a body file there is nothing to look for")

        val pack = cloud.plantBodies(1, storedBody("text") to null)
        val segment = segmentFile(generation, x, 1, article("a1", "fx", namesContent = "text"), placeRow(storedBody("text"), pack))
        cloud.put(segment.first.fileName, segment.second)
        cloud.base(partRow(segment))
        now += 60_000
        c.syncOk()
        assertEquals("text", c.content("a1"))
        assertEquals(listOf("a2"), c.wanting())
        val afterwards = cloud.downloadCount
        now += 60_000
        c.syncOk()
        assertEquals(afterwards, cloud.downloadCount, "the base is not read again")
    }
}

/** [delegate], keeping every statement run and counting the rows read. */
private class CountingSqlDriver(private val delegate: SqlDriver) : SqlDriver by delegate {
    val statements = mutableSetOf<String>()
    var rows = 0

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> {
        statements += sql
        return delegate.executeQuery(identifier, sql, { cursor ->
            mapper(object : SqlCursor by cursor {
                override fun next() = cursor.next().also { if (it.value) rows++ }
            })
        }, parameters, binders)
    }

    override fun execute(identifier: Int?, sql: String, parameters: Int, binders: (SqlPreparedStatement.() -> Unit)?): QueryResult<Long> {
        statements += sql
        return delegate.execute(identifier, sql, parameters, binders)
    }
}
