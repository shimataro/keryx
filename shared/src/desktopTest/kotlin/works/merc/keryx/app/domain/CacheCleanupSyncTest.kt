package works.merc.keryx.app.domain

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import works.merc.keryx.app.FakeTokenStorage
import works.merc.keryx.app.InMemoryFaviconMissStore
import works.merc.keryx.app.core.CLOUD_DB_GZ_PATH
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.ErrorKind
import works.merc.keryx.app.core.MILLIS_PER_DAY
import works.merc.keryx.app.core.MILLIS_PER_HOUR
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_GENERATION
import works.merc.keryx.app.data.cloud.CloudStorage
import works.merc.keryx.app.data.cloud.DropboxAuthManager
import works.merc.keryx.app.data.cloud.OAuthTokens
import works.merc.keryx.app.data.cloud.cloudFileName
import works.merc.keryx.app.data.local.FtsSearch
import works.merc.keryx.app.data.local.LocalSettingsStore
import works.merc.keryx.app.data.remote.FaviconResolver
import works.merc.keryx.app.data.remote.FeedFetcher
import works.merc.keryx.app.insert
import works.merc.keryx.app.insertFeed
import works.merc.keryx.app.singleProviderCloudSession
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The startup cache cleanup of a device that syncs ([runStartupMaintenance]): it judges articles only by a state that
 * includes what the other devices saw, so a device that was off for longer than the retention period does not delete
 * articles everywhere. `runBlocking` rather than `runTest`: MockEngine plus `HttpTimeout` (see testing.md).
 */
class CacheCleanupSyncTest {
    private var now = 1_700_000_000_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ids = idSource(Random(5))
    private val cloud = FakeCloudStorage().also { it.serverClock = { now } }
    private val devices = mutableListOf<Device>()
    private val clients = mutableListOf<HttpClient>()

    @AfterTest
    fun cleanup() {
        devices.forEach { it.close() }
        clients.forEach { it.close() }
        scope.cancel()
    }

    private inner class Device(label: String, private val network: () -> AutoSyncScope = { AutoSyncScope.FULL }) : AutoCloseable {
        private val clock = Clock { now }
        val sync = SyncDevice(label, cloud, clock, scope, ids, automaticSyncScopeFlow = { flowOf(network()) })
        private val settingsDir: File = Files.createTempDirectory("keryx-cleanup-$label").toFile()
        val settings = SettingsRepository(
            sync.db, LocalSettingsStore(dirOverride = settingsDir.absolutePath), SyncScheduler {}, clock,
            writeDispatcher = Dispatchers.Unconfined,
        )

        /** The deferred syncs the cleanup asked for. */
        var scheduled = 0

        /** What the feed's server answers; also a hook into the refresh stage. */
        var feedResponse: () -> Pair<String, HttpStatusCode> = { "" to HttpStatusCode.InternalServerError }

        private fun client(handler: () -> Pair<String, HttpStatusCode>) = HttpClient(
            MockEngine { handler().let { (body, status) -> respond(body, status) } },
        ) {
            followRedirects = false
            expectSuccess = false
            install(HttpTimeout)
        }.also { clients += it }

        init {
            devices += this
        }

        /** Runs once when the cleanup, already found to be allowed, reads the time it goes by. */
        var atCleanup: (() -> Unit)? = null

        /**
         * One launch of the app: a new process over the same database, or, without [newProcess], one in the process still
         * there (on Android, one that a background refresh, which syncs too, had started).
         */
        suspend fun start(newProcess: Boolean = true) {
            if (newProcess) sync.restart()
            val articles = ArticleRepository(sync.db, FtsSearch(sync.driver), SyncScheduler { scheduled++ }, clock, Dispatchers.Unconfined)
            val feeds = FeedRepository(
                sync.db, FeedFetcher(client { feedResponse() }), FaviconResolver(client { "" to HttpStatusCode.NotFound }), articles, sync.fts,
                SyncScheduler {}, NotificationCenter(), clock, Dispatchers.Unconfined,
                faviconMisses = InMemoryFaviconMissStore(), driver = sync.driver,
            )
            val authClient = client { "{}" to HttpStatusCode.OK }
            val session = singleProviderCloudSession(
                client = authClient, tokenStorage = FakeTokenStorage(OAuthTokens(accessToken = "token")),
                authManager = DropboxAuthManager(authClient, clock = clock), clock = clock,
            )
            val runner = RefreshCycleRunner(
                sync.activityCenter, feeds, sync.repo, session, NewArticleNotifier(OsNotificationSink { _, _ -> }),
                settings, FakeNotificationMessages(), NotificationCenter(), clock,
            )
            settings.completeSetup()
            // The update check and the index rebuild find nothing here and fail on their own, as the steps may.
            val koin = koinApplication {
                modules(
                    module {
                        single<Clock> { Clock { atCleanup?.also { atCleanup = null }?.invoke(); now } }
                        single { settings }
                        single { articles }
                        single { sync.repo }
                        single { runner }
                        single { sync.activityCenter }
                    },
                )
            }.koin
            runStartupMaintenance(koin)
        }

        suspend fun syncNow() {
            assertIs<Result.Ok<Unit>>(sync.repo.sync())
        }

        fun alive(): Int = count("deleted_at IS NULL")

        fun count(where: String): Int = TransportFixtures.rows(sync.file, "SELECT COUNT(*) FROM articles WHERE $where").single().toInt()

        /** The articles the lists show, whatever the deletion columns of a row hold. */
        fun visibleIds(): Set<String> = sync.db.articlesQueries.watchAll().executeAsList().map { it.id }.toSet()

        /** What [CloudConnectionService] does to the sync state when the user disconnects or connects. */
        suspend fun changeConnection(connected: Boolean) = sync.repo.clearSyncFailureState { sync.connected = connected }

        fun lastCleanup(): Long? = settings.getLocalSettings().lastCacheCleanupAt

        /** As a refresh that still finds every article in the feed. */
        fun seeAllArticlesAgain() = sync.driver.execute(null, "UPDATE articles SET cached_at = $now, updated_at = $now", 0)

        override fun close() {
            sync.close()
            settingsDir.deleteRecursively()
        }
    }

    /** Two devices holding the same feed with [ARTICLES] articles, all last seen now. */
    private suspend fun twoSyncedDevices(network: () -> AutoSyncScope = { AutoSyncScope.FULL }): Pair<Device, Device> {
        val a = Device("a")
        val b = Device("b", network)
        insertArticles(a)
        a.syncNow()
        b.syncNow()
        a.syncNow()
        assertEquals(ARTICLES, b.alive())
        return a to b
    }

    /** The feed with [ARTICLES] articles, `a1` the oldest, all last seen now. */
    private fun insertArticles(device: Device) {
        device.sync.db.insertFeed("f1", now = now, url = FEED_URL)
        for (i in 1..ARTICLES) {
            device.sync.db.articlesQueries.insert(
                id = "a$i", feed_id = "f1", guid = "g$i", url = "u$i", title = "T$i", summary = null, content = "body $i",
                author = null, published_at = i.toLong(), thumbnail_url = null, is_read = 0, read_at = null,
                is_starred = 0, starred_at = null, cached_at = now, search_text = "body $i", updated_at = now, created_at = now,
            )
        }
    }

    private fun failTheNextListings() = repeat(20) { cloud.queueList(Result.Err(CloudStorageException("offline"))) }

    @Test
    fun aDeviceOffForLongerThanTheRetentionPeriodDeletesNothingTheOthersStillSee(): Unit = runBlocking {
        val (a, b) = twoSyncedDevices()
        now += 35 * MILLIS_PER_DAY
        a.seeAllArticlesAgain()
        a.syncNow()

        b.start()

        assertEquals(ARTICLES, b.alive())
        assertEquals(now, b.lastCleanup(), "the cleanup ran, on the received state")
        b.syncNow()
        a.syncNow()
        assertEquals(ARTICLES, a.alive())
    }

    @Test
    fun anUnlimitedRetentionSetElsewhereIsReceivedBeforeTheCleanup(): Unit = runBlocking {
        val (a, b) = twoSyncedDevices()
        now += 35 * MILLIS_PER_DAY
        a.settings.setCacheRetentionDays(null)
        a.syncNow()

        b.start()

        assertEquals(ARTICLES, b.alive())
    }

    @Test
    fun articlesExpiredEverywhereAreDeletedAndTheDeletionIsSent(): Unit = runBlocking {
        val (a, b) = twoSyncedDevices()
        now += 35 * MILLIS_PER_DAY

        b.start()

        assertEquals(PROTECTED, b.alive())
        assertEquals(1, b.scheduled, "nothing syncs after the cleanup by itself")
        b.syncNow()
        a.syncNow()
        assertEquals(PROTECTED, a.alive())
    }

    @Test
    fun articlesTheRefreshStillFindsAreNotDeleted(): Unit = runBlocking {
        val (_, b) = twoSyncedDevices()
        now += 35 * MILLIS_PER_DAY
        val items = (1..ARTICLES).joinToString("") { "<item><guid>g$it</guid><title>T$it</title><description>body $it</description></item>" }
        b.feedResponse = { "<rss version=\"2.0\"><channel><title>F</title>$items</channel></rss>" to HttpStatusCode.OK }

        b.start()

        assertEquals(ARTICLES, b.alive())
        assertEquals(now, b.lastCleanup())
    }

    @Test
    fun aFailedReceiveSkipsTheCleanupUntilAStartupWhoseSyncWorks(): Unit = runBlocking {
        val (_, b) = twoSyncedDevices()
        now += 35 * MILLIS_PER_DAY
        failTheNextListings()

        b.start()

        assertEquals(ARTICLES, b.alive())
        assertNull(b.lastCleanup())

        cloud.clearQueues()
        b.start()
        assertEquals(PROTECTED, b.alive())
        assertNotNull(b.lastCleanup())
    }

    /** A listing that lags shows a later delta but not the one that says the articles are still in the feed. */
    @Test
    fun aReceiveThatMissesAFileSkipsTheCleanup(): Unit = runBlocking {
        val (a, b) = twoSyncedDevices()
        val before = cloud.names()
        now += 35 * MILLIS_PER_DAY
        a.seeAllArticlesAgain()
        a.syncNow()
        a.sync.db.insertFeed("f2", now = now)
        a.syncNow()
        val last = cloud.transportNames().filter { it.kind == TransportFileKind.DELTA && it.fileName !in before }.maxBy { it.number }.fileName
        cloud.listingHides = { it !in before && it != last }

        b.start()

        assertEquals(2, TransportFixtures.rows(b.sync.file, "SELECT id FROM feeds").size, "the later delta was meant to arrive")
        assertEquals(ARTICLES, b.alive())
        assertNull(b.lastCleanup())

        cloud.listingHides = { false }
        b.start()
        assertEquals(ARTICLES, b.alive())
        assertEquals(now, b.lastCleanup())
    }

    /**
     * No pointer names b's generation, so b receives from it before leaving it for a new one, and that receive misses a
     * file (a gap in a's deltas): neither a sync that then finishes nor one whose send fails ([sendFails]) counts as a full
     * receive.
     */
    private suspend fun assertAReceiveBeforeLeavingThatMissesAFileSkipsTheCleanup(sendFails: Boolean) {
        val (a, b) = twoSyncedDevices()
        val before = cloud.names()
        now += 35 * MILLIS_PER_DAY
        a.seeAllArticlesAgain()
        a.syncNow()
        a.sync.db.insertFeed("f2", now = now)
        a.syncNow()
        val last = cloud.transportNames().filter { it.kind == TransportFileKind.DELTA && it.fileName !in before }.maxBy { it.number }.fileName
        val missed = cloud.names().filter { it !in before && it != last }.toSet()
        assertTrue(missed.isNotEmpty())
        cloud.listingHides = { it in missed }
        cloud.files.remove(SYNC_POINTER_PATH.removePrefix("/"))
        if (sendFails) repeat(20) { cloud.queueCreate(Result.Err(CloudStorageException("too large"))) }

        b.start()

        assertEquals(sendFails, b.sync.repo.lastSyncError.value != null)
        assertEquals(ARTICLES, b.alive())
        assertNull(b.lastCleanup())
    }

    // Two tests rather than a loop: a device schedules a sync for a few seconds after its start, which on a slow machine
    // would run against the cloud the next round uses.
    @Test
    fun aReceiveBeforeLeavingAGenerationThatMissesAFileSkipsTheCleanup(): Unit = runBlocking {
        assertAReceiveBeforeLeavingThatMissesAFileSkipsTheCleanup(sendFails = false)
    }

    @Test
    fun aReceiveBeforeLeavingThatMissesAFileSkipsTheCleanupWhenTheSendFailsToo(): Unit = runBlocking {
        assertAReceiveBeforeLeavingThatMissesAFileSkipsTheCleanup(sendFails = true)
    }

    /** A star may be in another file of the pre-delta name only, and nothing tells while those cannot be listed. */
    @Test
    fun preDeltaFilesThatCannotBeListedSkipTheCleanup(): Unit = runBlocking {
        val (_, b) = twoSyncedDevices()
        now += 35 * MILLIS_PER_DAY
        cloud.put(CLOUD_DB_GZ_PATH, PreDeltaFiles.database(PreDeltaFiles.feed("older")))
        var listingFails = true
        b.sync.cloudOverride = {
            object : CloudStorage by cloud {
                override val permitsDuplicateNames = true
                override suspend fun list(prefix: String) =
                    if (listingFails && prefix == cloudFileName(CLOUD_DB_GZ_PATH)) Result.Err(CloudStorageException("offline")) else cloud.list(prefix)
            }
        }

        b.start()

        assertNull(b.sync.repo.lastSyncError.value, "the sync itself goes on")
        assertEquals(ARTICLES, b.alive())
        assertNull(b.lastCleanup())

        listingFails = false
        b.start()
        assertEquals(PROTECTED, b.alive())
        assertEquals(now, b.lastCleanup())
    }

    /** What a sent last is in a generation b has left, and b's download of it fails: b's sync succeeds all the same. */
    @Test
    fun aLeftGenerationsFileStillToReceiveSkipsTheCleanup(): Unit = runBlocking {
        val (a, b) = twoSyncedDevices()
        val before = cloud.names()
        now += 35 * MILLIS_PER_DAY
        a.seeAllArticlesAgain()
        a.syncNow()
        val late = (cloud.names() - before).single { TransportFileName.parse(it)?.kind == TransportFileKind.DELTA }
        cloud.listingHides = { it == late }
        cloud.files.remove(SYNC_POINTER_PATH.removePrefix("/"))
        b.syncNow()
        cloud.listingHides = { false }
        cloud.downloadHook = { if (it == late) cloud.queueDownload(Result.Err(CloudStorageException("offline"))) }

        b.start()

        assertNull(b.sync.repo.lastSyncError.value)
        assertEquals(ARTICLES, b.alive())
        assertNull(b.lastCleanup())

        cloud.downloadHook = null
        b.start()
        assertEquals(ARTICLES, b.alive(), "what a sent has arrived by now")
        assertEquals(now, b.lastCleanup())
    }

    /**
     * b leaves a generation without having received one of a's deltas, and its full send into the new one fails, startup
     * after startup. The delta is received all the same, after the failed send, and nothing is cleaned up before.
     */
    @Test
    fun aDeviceThatCannotSendReceivesFromAGenerationItLeftBeforeCleaningUp(): Unit = runBlocking {
        val (a, b) = twoSyncedDevices()
        val before = cloud.names()
        now += 35 * MILLIS_PER_DAY
        a.seeAllArticlesAgain()
        a.syncNow()
        val late = (cloud.names() - before).single { TransportFileName.parse(it)?.kind == TransportFileKind.DELTA }
        // The one after it is listed all along, so b knows that something is missing; a base holding both is not.
        a.sync.db.insertFeed("f2", now = now)
        a.syncNow()
        val bases = cloud.names().filter { it !in before && TransportFileName.parse(it)?.kind == TransportFileKind.BASE }
        cloud.files.remove(SYNC_POINTER_PATH.removePrefix("/"))
        repeat(100) { cloud.queueCreate(Result.Err(CloudStorageException("too large"))) }
        val failing: suspend (String) -> Unit = { if (it == late || it in bases) cloud.queueDownload(Result.Err(CloudStorageException("offline"))) }
        // The first startup's listings do not show the delta; the second one's do, but its download fails.
        cloud.listingHides = { it == late || it in bases }
        b.start()
        assertEquals(ARTICLES, b.alive(), "first startup")
        assertNull(b.lastCleanup(), "first startup")
        cloud.listingHides = { false }
        cloud.downloadHook = failing
        now += 2 * MILLIS_PER_DAY

        b.start()

        assertEquals(ErrorKind.CLOUD_STORAGE, b.sync.repo.lastSyncError.value, "the send was meant to fail")
        assertEquals(ARTICLES, b.alive(), "second startup")
        assertNull(b.lastCleanup())

        cloud.downloadHook = null
        b.start()

        assertEquals(ErrorKind.CLOUD_STORAGE, b.sync.repo.lastSyncError.value, "the send was meant to fail")
        assertEquals(ARTICLES, b.alive(), "what a sent has arrived by now")
        assertEquals(now, b.lastCleanup())
    }

    /** The pointer names a retired generation, and the listing the self-repair receives from it by fails. */
    @Test
    fun aRepairThatCannotListTheGenerationItReplacesSkipsTheCleanup(): Unit = runBlocking {
        val (a, b) = twoSyncedDevices()
        now += 35 * MILLIS_PER_DAY
        a.seeAllArticlesAgain()
        a.syncNow()
        val generation = checkNotNull(b.sync.state(SYNC_STATE_KS_GENERATION))
        cloud.put(StaleCloudFiles.markerName(generation), "{}".encodeToByteArray())
        cloud.queueList(cloud.list(""))
        cloud.queueList(Result.Err(CloudStorageException("offline")))

        b.start()

        assertEquals(ErrorKind.CLOUD_STORAGE, b.sync.repo.lastSyncError.value, "the repair waits for its receive")
        assertEquals(generation, b.sync.state(SYNC_STATE_KS_GENERATION))
        assertEquals(ARTICLES, b.alive())
        assertNull(b.lastCleanup())

        b.start()
        assertTrue(b.sync.state(SYNC_STATE_KS_GENERATION) != generation, "b was meant to replace the generation")
        assertEquals(ARTICLES, b.alive(), "what a sent has arrived by now")
        assertEquals(now, b.lastCleanup())
    }

    @Test
    fun aSyncHeldBackForTheNetworkSkipsTheCleanup(): Unit = runBlocking {
        var network = AutoSyncScope.FULL
        val (_, b) = twoSyncedDevices { network }
        now += 35 * MILLIS_PER_DAY
        network = AutoSyncScope.NONE

        b.start() // the sync is deferred, which returns Ok

        assertEquals(ARTICLES, b.alive())
        assertNull(b.lastCleanup())
    }

    @Test
    fun aSendThatFailsAfterTheReceiveDoesNotSkipTheCleanup(): Unit = runBlocking {
        val (_, b) = twoSyncedDevices()
        now += 35 * MILLIS_PER_DAY
        b.sync.db.insertFeed("f2", now = now) // something to send
        repeat(20) { cloud.queueCreate(Result.Err(CloudStorageException("too large"))) }

        b.start()

        assertNotNull(b.sync.repo.lastSyncError.value, "the sync was meant to fail")
        assertEquals(PROTECTED, b.alive())
    }

    /** The very first device: there is nothing to receive, so a send that can never succeed must not block cleanups. */
    @Test
    fun aFirstDeviceWhoseFullSendFailsStillCleansUp(): Unit = runBlocking {
        val a = Device("a")
        a.sync.db.insertFeed("f1", now = now, url = FEED_URL)
        repeat(20) { cloud.queueCreate(Result.Err(CloudStorageException("too large"))) }

        a.start()

        assertNotNull(a.sync.repo.lastSyncError.value, "the sync was meant to fail")
        assertEquals(now, a.lastCleanup())

        // From the second time on it leaves a generation of its own that no pointer ever named and that holds no base.
        now += 2 * MILLIS_PER_DAY
        a.start()

        assertNotNull(a.sync.repo.lastSyncError.value, "the sync was meant to fail again")
        assertEquals(now, a.lastCleanup())
    }

    @Test
    fun anotherFailedSendDoesNotRepeatTheDaysCleanup(): Unit = runBlocking {
        val (_, b) = twoSyncedDevices()
        b.start()
        val first = assertNotNull(b.lastCleanup())
        b.settings.setCacheRetentionDays(0)
        now += 60_000
        repeat(20) { cloud.queueCreate(Result.Err(CloudStorageException("offline"))) }

        b.start()

        assertEquals(ErrorKind.CLOUD_STORAGE, b.sync.repo.lastSyncError.value)
        assertEquals(first, b.lastCleanup())
        assertEquals(ARTICLES, b.alive())
    }

    @Test
    fun aProviderConnectedOrDisconnectedDuringTheCycleSkipsTheCleanup(): Unit = runBlocking {
        val (_, b) = twoSyncedDevices()
        now += 35 * MILLIS_PER_DAY
        for (connectedAtStart in listOf(true, false)) {
            cloud.clearQueues()
            failTheNextListings()
            b.sync.connected = connectedAtStart
            b.feedResponse = { b.sync.connected = !connectedAtStart; "" to HttpStatusCode.InternalServerError }

            b.start()

            assertEquals(!connectedAtStart, b.sync.connected, "the connection was meant to change during the refresh")
            assertEquals(ARTICLES, b.alive(), "connected at start: $connectedAtStart")
            assertNull(b.lastCleanup())
        }
    }

    /**
     * The connection is switched right after the cleanup was found to be allowed by what was received over the old one:
     * the switch waits until the cleanup is done, so no article is deleted under a connection nothing was received over.
     */
    @Test
    fun aConnectionCannotChangeWhileTheCleanupItAllowedIsRunning(): Unit = runBlocking {
        val (_, b) = twoSyncedDevices()
        now += 35 * MILLIS_PER_DAY
        var aliveAtTheSwitch: Int? = null
        var switch: Job? = null
        b.atCleanup = {
            // Undispatched: once this returns, the switch has either gone through or waits for the connection.
            switch = scope.launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                b.sync.repo.clearSyncFailureState { aliveAtTheSwitch = b.alive() }
            }
        }

        b.start()
        assertNotNull(switch, "the cleanup was meant to run").join()

        assertEquals(PROTECTED, b.alive())
        assertEquals(PROTECTED, aliveAtTheSwitch, "the switch went ahead of the cleanup")
    }

    @Test
    fun aReceiveFromAnEarlierConnectionDoesNotCount(): Unit = runBlocking {
        val (_, b) = twoSyncedDevices()
        assertEquals(1, b.sync.repo.completedReceives.value.count)
        b.sync.repo.clearSyncFailureState()
        assertEquals(0, b.sync.repo.completedReceives.value.count)
    }

    /** The one receive over the new connection is no more than the old one had made before the cycle. */
    @Test
    fun aReceiveOverAConnectionMadeDuringTheCycleAllowsTheCleanup(): Unit = runBlocking {
        val (_, b) = twoSyncedDevices()
        now += 35 * MILLIS_PER_DAY
        assertEquals(1, b.sync.repo.completedReceives.value.count, "precondition: received before this startup")
        failTheNextListings()
        var switched = false
        b.feedResponse = {
            if (!switched) {
                switched = true
                cloud.clearQueues()
                runBlocking {
                    b.sync.repo.clearSyncFailureState()
                    b.syncNow()
                }
            }
            "" to HttpStatusCode.InternalServerError
        }

        b.start(newProcess = false)

        assertTrue(switched)
        assertEquals(1, b.sync.repo.completedReceives.value.count)
        assertNotNull(b.lastCleanup())
        assertEquals(PROTECTED, b.alive())
    }

    @Test
    fun withNoProviderConnectedTheCleanupRunsAsBefore(): Unit = runBlocking {
        val (_, b) = twoSyncedDevices()
        now += 35 * MILLIS_PER_DAY
        b.sync.connected = false

        b.start()

        assertEquals(PROTECTED, b.alive())
        assertEquals(now, b.lastCleanup())
    }

    /** Sync carries a sighting only when its day changes, so b never learns that a saw the articles later that day. */
    @Test
    fun articlesSeenAtDifferentTimesOfOneDayExpireTogether(): Unit = runBlocking {
        val day = now / MILLIS_PER_DAY * MILLIS_PER_DAY
        val seenByB = day + 2 * MILLIS_PER_HOUR
        now = seenByB
        val (a, b) = twoSyncedDevices()
        now = day + 20 * MILLIS_PER_HOUR
        a.seeAllArticlesAgain()
        a.syncNow()

        now = day + 30 * MILLIS_PER_DAY + 10 * MILLIS_PER_HOUR
        b.start()
        assertEquals(now, b.lastCleanup(), "precondition: the cleanup ran")
        assertEquals(ARTICLES, b.count("cached_at = $seenByB"), "precondition: b does not know of the later sighting")
        assertBothShow(ALL_IDS, a, b)

        now += MILLIS_PER_DAY
        b.start()
        assertBothShow(PROTECTED_IDS, a, b)
    }

    /** b, disconnected, has cleaned up by what it saw 35 days ago; [beforeCleanup] runs once that time has passed. */
    private suspend fun cleanedUpWhileDisconnected(beforeCleanup: (Device) -> Unit = {}): Pair<Device, Device> {
        val (a, b) = twoSyncedDevices()
        b.changeConnection(connected = false)
        now += 35 * MILLIS_PER_DAY
        beforeCleanup(a)

        b.start()

        assertEquals(now, b.lastCleanup(), "precondition: the cleanup ran")
        assertEquals(PROTECTED, b.alive(), "precondition: the cleanup deleted the expired articles")
        return a to b
    }

    private suspend fun assertBothShow(expected: Set<String>, a: Device, b: Device) {
        a.syncNow()
        b.syncNow()
        a.syncNow()
        assertEquals(expected, a.visibleIds(), "visible on a")
        assertEquals(expected, b.visibleIds(), "visible on b")
    }

    @Test
    fun aCleanupMadeWhileDisconnectedHidesNothingAnotherDeviceHadAlreadySentAsSeenLater(): Unit = runBlocking {
        val (a, b) = cleanedUpWhileDisconnected()
        a.seeAllArticlesAgain()
        a.syncNow()

        b.changeConnection(connected = true)
        b.syncNow()

        assertBothShow(ALL_IDS, a, b)
    }

    @Test
    fun aCleanupMadeWhileDisconnectedHidesNothingAnotherDeviceSawLaterButSendsAfterReceivingTheDeletion(): Unit = runBlocking {
        val (a, b) = cleanedUpWhileDisconnected(beforeCleanup = { it.seeAllArticlesAgain() })
        b.changeConnection(connected = true)
        b.syncNow()
        // a's send fails, so a holds the deletion while its own sighting is still unsent.
        repeat(20) { cloud.queueCreate(Result.Err(CloudStorageException("offline"))) }
        assertIs<CloudStorageException>(assertIs<Result.Err>(a.sync.repo.sync()).exception)
        cloud.clearQueues()
        assertEquals(PROTECTED, a.alive(), "precondition: a received the deletion")
        assertTrue(a.sync.outbox().isNotEmpty(), "precondition: a has not sent its sighting")

        assertBothShow(ALL_IDS, a, b)
    }

    @Test
    fun articlesNoDeviceSawAfterADisconnectedCleanupsBasisStayDeletedEverywhere(): Unit = runBlocking {
        val (a, b) = cleanedUpWhileDisconnected()

        b.changeConnection(connected = true)
        b.syncNow()

        assertBothShow(PROTECTED_IDS, a, b)
    }

    /**
     * Google Drive: a creates the sync data while b's first full send is running, that send fails, and the lookup by name
     * does not show a's pointer yet, so b takes the cloud for empty and cleans up.
     */
    @Test
    fun aCleanupAfterAFailedFirstSendThatMissedAnotherDevicesPointerHidesNothingThatDeviceSawLater(): Unit = runBlocking {
        val a = Device("a")
        val b = Device("b")
        // The same rows on both, as after syncing over another provider.
        insertArticles(a)
        insertArticles(b)
        now += 35 * MILLIS_PER_DAY
        a.seeAllArticlesAgain()
        val pointer = cloudFileName(SYNC_POINTER_PATH)
        var pointerLags = true
        b.sync.cloudOverride = {
            object : CloudStorage by cloud {
                override suspend fun metadata(path: String) =
                    if (pointerLags && path == SYNC_POINTER_PATH) Result.Ok(null) else cloud.metadata(path)
            }
        }
        cloud.createHook = { _, _ ->
            cloud.createHook = null // a's own creates pass
            assertTrue(pointer !in cloud.names(), "precondition: b's send began with no pointer in place")
            a.syncNow()
            cloud.queueCreate(Result.Err(CloudStorageException("offline")))
        }

        b.start()

        assertTrue(pointer in cloud.names(), "precondition: a created the sync data during b's send")
        assertEquals(ErrorKind.CLOUD_STORAGE, b.sync.repo.lastSyncError.value, "precondition: b's send failed")
        assertEquals(now, b.lastCleanup(), "precondition: the cleanup ran")
        assertEquals(PROTECTED, b.alive(), "precondition: the cleanup deleted the expired articles")

        pointerLags = false
        b.syncNow()

        assertBothShow(ALL_IDS, a, b)
    }

    private companion object {
        const val FEED_URL = "https://ex.com/feed"
        const val ARTICLES = 15

        /** The latest articles of a feed, which a cleanup always keeps. */
        const val PROTECTED = 10

        val ALL_IDS = (1..ARTICLES).map { "a$it" }.toSet()
        val PROTECTED_IDS = (ARTICLES - PROTECTED + 1..ARTICLES).map { "a$it" }.toSet()
    }
}
