package works.merc.keryx.app.domain

import app.cash.sqldelight.Transacter
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import works.merc.keryx.app.InMemoryFaviconMissStore
import works.merc.keryx.app.awaitConditionBlocking
import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.NotificationText
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.data.local.FtsSearch
import works.merc.keryx.app.data.local.ImmediateTransactionSqliteDriver
import works.merc.keryx.app.data.local.LocalSettingsStore
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.data.local.sqliteConnectionProperties
import works.merc.keryx.app.data.remote.FaviconResolver
import works.merc.keryx.app.data.remote.FeedFetcher
import works.merc.keryx.app.data.remote.ParsedArticle
import works.merc.keryx.app.insertFeed
import works.merc.keryx.app.insertFolder
import works.merc.keryx.app.platform.DatabaseMerger
import works.merc.keryx.app.core.LocalWriteFailureKind
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The app's own writes, searches and refreshes run against a real sync merge that holds the write lock:
 * device B's receive merge is held right after it has taken the lock ([DatabaseMerger.afterMergeLockTaken]),
 * and each operation is started while it is held. Only the cloud is a fake ([FakeCloudStorage]); the
 * databases, the driver, [SyncRepository] and [DatabaseMerger] are the app's own.
 *
 * A write waits for the lock (`busy_timeout`) and lands once the merge commits; one that would wait past
 * its `busy_timeout` is reported as [LocalWriteFailureKind.BUSY] and changes nothing.
 */
class WritesDuringSyncMergeTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val devices = mutableListOf<SyncDevice>()
    private val closeables = mutableListOf<AutoCloseable>()
    private val clock = Clock { System.currentTimeMillis() }
    private val ids = idSource(Random(ID_SEED))
    private val cloud = FakeCloudStorage()

    @AfterTest
    fun tearDown() {
        DatabaseMerger.afterMergeLockTaken = null
        closeables.forEach { it.close() }
        devices.forEach { it.close() }
        scope.cancel()
    }

    private fun device(label: String) = SyncDevice(label, cloud, clock, scope, ids).also(devices::add)

    private fun SyncDevice.syncOk() {
        val result = runBlocking { repo.sync(SyncTrigger.MANUAL) }
        assertIs<Result.Ok<Unit>>(result, "$label: $result")
    }

    /**
     * A, with four feeds (f3 in folder d1), two folders, and two articles per feed, synced; then B,
     * synced from it; then one more change on A, synced, so B's next sync has a delta to merge.
     */
    private fun twoDevicesWithAPendingReceive(): Pair<SyncDevice, SyncDevice> {
        val a = device("A")
        a.db.insertFolder("d1", "Alpha", sortOrder = 0L)
        a.db.insertFolder("d2", "Beta", sortOrder = 1L)
        for ((index, feed) in FEEDS.withIndex()) {
            a.db.insertFeed(feed, sortOrder = index.toLong(), folderId = "d1".takeIf { feed == "f3" })
        }
        val articles = ArticleRepository(a.db, FtsSearch(a.driver), SyncScheduler {}, clock, Dispatchers.Unconfined)
        for (feed in FEEDS) {
            articles.upsertParsed(feed, (1..2).map { ParsedArticle(guid = "$feed-g$it", title = "Kotlin $feed $it", content = "body") })
        }
        a.syncOk()
        val b = device("B")
        b.syncOk()
        a.db.insertFeed("f5", url = "https://feed/f5", sortOrder = FEEDS.size.toLong())
        a.syncOk()
        return a to b
    }

    /**
     * Holds B's next merge right after it has taken the write lock: [lockHeld] opens once it is held, and
     * the merge goes on once [release] is called (or after [HOLD_LIMIT_SECONDS], so a failing test never
     * leaves it held). Only the first merge after arming is held.
     */
    private class MergeHold {
        private val lockHeld = CountDownLatch(1)
        private val released = CountDownLatch(1)
        private val armed = AtomicBoolean(true)

        /** Set, before the merge goes on, once the hold has run out; never cleared. */
        private val expired = AtomicBoolean(false)

        fun arm() {
            DatabaseMerger.afterMergeLockTaken = {
                if (armed.compareAndSet(true, false)) {
                    lockHeld.countDown()
                    if (!released.await(HOLD_LIMIT_SECONDS, TimeUnit.SECONDS)) expired.set(true)
                }
            }
        }

        fun awaitHeld() = assertTrue(lockHeld.await(HOLD_LIMIT_SECONDS, TimeUnit.SECONDS), "the merge never took the lock")

        /**
         * Fails if the hold has run out. [expired] is set before the merge goes on and never cleared, so a
         * pass means the merge has held the lock from [awaitHeld] until this call.
         */
        fun assertStillHeld() = assertFalse(expired.get(), "the merge's hold ran out before the test released it")

        /** Lets the merge go on, after checking it was still held up to now. */
        fun release() {
            assertStillHeld()
            released.countDown()
        }
    }

    /** Starts B's sync on its own thread; the returned reference holds its result once [Thread.join] returns. */
    private fun SyncDevice.syncInBackground(): Pair<Thread, AtomicReference<Result<Unit>>> {
        val result = AtomicReference<Result<Unit>>()
        val thread = Thread { result.set(runBlocking { repo.sync(SyncTrigger.MANUAL) }) }.apply { start() }
        return thread to result
    }

    /**
     * Records each thread that has sent its first write ([SqlDriver.execute]) or begun its first transaction,
     * just before handing it to [delegate] — where a write held behind another connection's lock will wait.
     *
     * A recorded write is not yet known to be waiting: a thread paused between the record and the call
     * lets the test release the merge, and its write then lands after the commit without waiting. A test
     * still passes then, so a regression can go unnoticed in that run; it never fails spuriously. Closing
     * this needs to see the write actually waiting: an `org.sqlite.BusyHandler` registered on each
     * connection the driver opens. That needs a hook in [ImmediateTransactionSqliteDriver]: it is final, and
     * its statements open their connections through its own `getConnection()`, which a wrapping [SqlDriver]
     * never sees. The handler also has to do the waiting itself, since it replaces `busy_timeout`.
     */
    private class WriteReachedDriver(private val delegate: SqlDriver) : SqlDriver by delegate {
        val threads: MutableSet<Thread> = Collections.synchronizedSet(mutableSetOf())

        override fun newTransaction(): QueryResult<Transacter.Transaction> {
            threads += Thread.currentThread()
            return delegate.newTransaction()
        }

        override fun execute(
            identifier: Int?,
            sql: String,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<Long> {
            threads += Thread.currentThread()
            return delegate.execute(identifier, sql, parameters, binders)
        }
    }

    /** The app's repositories over [driver], as one device builds them, reporting failed writes to [notifications]. */
    private inner class Repos(driver: SqlDriver, ftsDevice: SyncDevice, fetcherClient: HttpClient = failingClient()) {
        val notifications = NotificationCenter()
        val reporter = LocalWriteFailureReporter(notifications, clock)
        val db = KeryxDatabase(driver)
        val articles = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, clock, Dispatchers.Unconfined)
        val feeds = FeedRepository(
            db, FeedFetcher(fetcherClient), FaviconResolver(failingClient()), articles, ftsDevice.fts, SyncScheduler {},
            notifications, clock, Dispatchers.Unconfined, faviconMisses = InMemoryFaviconMissStore(), driver = driver,
        )
        val folders = FolderRepository(db, feeds, SyncScheduler {}, clock, Dispatchers.Unconfined, newId = ids)
        val tags = TagRepository(db, SyncScheduler {}, clock, Dispatchers.Unconfined, newId = ids)
        val settings = SettingsRepository(
            db, LocalSettingsStore(dirOverride = tempDir().absolutePath), SyncScheduler {}, clock,
            localWriteFailureReporter = reporter,
        )

        fun localWriteFailures() = notifications.items.value.filter { it.text is NotificationText.LocalWriteFailed }
    }

    private fun tempDir(): File = kotlin.io.path.createTempDirectory("keryx-settings-").toFile().apply { deleteOnExit() }

    private fun failingClient(): HttpClient = HttpClient(MockEngine { respond("", HttpStatusCode.NotFound) }) {
        followRedirects = false
        expectSuccess = false
        install(HttpTimeout)
    }

    private fun article(feed: String, n: Int) = IdGenerator.articleId(feed, "$feed-g$n")

    @Test
    fun writesMadeWhileAMergeHoldsTheLockLandAfterIt() {
        val (_, b) = twoDevicesWithAPendingReceive()
        val driver = WriteReachedDriver(b.driver)
        val repos = Repos(driver, b)
        repos.articles.markAsRead(article("f1", 2))
        // Only the writes below count as having reached the database, not the setup write above.
        driver.threads.clear()
        val hold = MergeHold().apply { arm() }
        val (syncThread, syncResult) = b.syncInBackground()
        hold.awaitHeld()

        val outcomes = Collections.synchronizedMap(mutableMapOf<String, Boolean>())
        val writes: Map<String, suspend () -> Unit> = mapOf(
            "markAsRead" to { repos.articles.markAsRead(article("f1", 1)) },
            "markAsUnread" to { repos.articles.markAsUnread(article("f1", 2)) },
            "setStarred" to { repos.articles.setStarred(article("f2", 1), starred = true) },
            "markAllAsRead" to { repos.articles.markAllAsRead(ArticleFilter.Feed("f4")) },
            "moveFeed" to { repos.feeds.moveFeed("f2", folderId = "d1", targetFeedId = "f3") },
            "reorderFolders" to { repos.folders.reorderFolders("d2", "d1") },
            "updateFolder" to { repos.folders.updateFolder("d1", "Alpha renamed") },
            "createTag" to { repos.tags.createTag("Fresh tag") },
            "unsubscribeFeed" to { repos.feeds.unsubscribeFeed("f4") },
        )
        val writers = writes.map { (name, write) ->
            Thread { outcomes[name] = runBlocking { repos.reporter.runLocalWrite(write) } }.apply { start() }
        }
        val settingFailed = AtomicBoolean(false)
        repos.settings.setArticleListDefaultUnreadOnly(true) { settingFailed.set(true) }

        // Every write has reached the driver (the settings writer is one more thread) before the merge goes on.
        awaitConditionBlocking { driver.threads.size >= writes.size + 1 }
        assertTrue(outcomes.isEmpty(), "a write completed while the merge held the lock: $outcomes")
        hold.release()

        writers.forEach { it.join(JOIN_LIMIT_MS) }
        syncThread.join(JOIN_LIMIT_MS)
        assertIs<Result.Ok<Unit>>(syncResult.get(), "B's sync: ${syncResult.get()}")
        assertEquals(writes.keys.associateWith { true }, outcomes.toMap())
        awaitConditionBlocking { repos.settings.getArticleListDefaultUnreadOnly() || settingFailed.get() }
        assertFalse(settingFailed.get(), "the global setting's write failed")
        assertEquals(emptyList(), repos.localWriteFailures())

        val db = b.db
        assertEquals(1L, db.articlesQueries.getById(article("f1", 1)).executeAsOne().is_read)
        assertEquals(0L, db.articlesQueries.getById(article("f1", 2)).executeAsOne().is_read)
        assertEquals(1L, db.articlesQueries.getById(article("f2", 1)).executeAsOne().is_starred)
        assertEquals(1L, db.articlesQueries.getById(article("f4", 2)).executeAsOne().is_read)
        assertEquals(listOf("f2", "f3"), db.feedsQueries.getByFolder("d1").executeAsList().map { it.id })
        assertEquals(listOf("d2", "d1"), db.foldersQueries.watchAll().executeAsList().map { it.id })
        assertEquals("Alpha renamed", db.foldersQueries.getById("d1").executeAsOne().name)
        assertTrue(db.tagsQueries.watchAll().executeAsList().any { it.name == "Fresh tag" })
        assertTrue(db.feedsQueries.getById("f4").executeAsOne().deleted_at != null)
        assertTrue(db.feedsQueries.getById("f5").executeAsOneOrNull() != null, "the merged change from A is missing")
    }

    @Test
    fun aSearchAndARefreshDuringAMergeSucceed() {
        val (_, b) = twoDevicesWithAPendingReceive()
        val rss = """<?xml version="1.0"?><rss version="2.0"><channel><title>Feed</title><link>https://ex.com</link>
            <item><title>Fresh</title><link>https://ex.com/fresh</link><guid>fresh-1</guid></item>
            </channel></rss>"""
        val driver = WriteReachedDriver(b.driver)
        val repos = Repos(driver, b, HttpClient(MockEngine { respond(rss, HttpStatusCode.OK) }) {
            followRedirects = false
            expectSuccess = false
            install(HttpTimeout)
        })
        val feed = b.db.feedsQueries.getById("f1").executeAsOne()
        val hold = MergeHold().apply { arm() }
        val (syncThread, syncResult) = b.syncInBackground()
        hold.awaitHeld()

        // A read does not wait for the merge's lock: the search answers while the merge is still held.
        val hits = repos.articles.search("Kotlin", ArticleFilter.All)
        hold.assertStillHeld()
        assertTrue(hits.isNotEmpty(), "the search found nothing while a merge held the lock")

        // The refresh's write may run on a thread other than the refresher (the fetch resumes it on the
        // engine's), so any write reaching the database counts, whichever thread sends it.
        driver.threads.clear()
        val refreshResult = AtomicReference<Map<String, Result<Int>>>()
        val refresher = Thread { refreshResult.set(runBlocking { repos.feeds.refreshFeeds(listOf(feed)) }) }.apply { start() }
        awaitConditionBlocking { driver.threads.isNotEmpty() }
        assertNull(refreshResult.get(), "the refresh completed while the merge held the lock")
        hold.release()

        refresher.join(JOIN_LIMIT_MS)
        syncThread.join(JOIN_LIMIT_MS)
        assertIs<Result.Ok<Unit>>(syncResult.get(), "B's sync: ${syncResult.get()}")
        assertEquals(Result.Ok(1), refreshResult.get()?.get("f1"))
        assertTrue(b.db.articlesQueries.getById(IdGenerator.articleId("f1", "fresh-1")).executeAsOneOrNull() != null)
        assertEquals(emptyList(), repos.notifications.items.value)
    }

    @Test
    fun aWriteHeldPastTheBusyTimeoutIsReportedAsBusyAndChangesNothing() {
        val (_, b) = twoDevicesWithAPendingReceive()
        val shortWait = ImmediateTransactionSqliteDriver(
            "jdbc:sqlite:${b.file.absolutePath}",
            sqliteConnectionProperties().apply {
                remove("foreign_keys")
                setProperty("busy_timeout", SHORT_BUSY_TIMEOUT_MS.toString())
            },
        ).also(closeables::add)
        val repos = Repos(shortWait, b)
        val target = article("f1", 1)
        val hold = MergeHold().apply { arm() }
        val (syncThread, syncResult) = b.syncInBackground()
        hold.awaitHeld()

        val landed = runBlocking { repos.reporter.runLocalWrite { repos.articles.markAsRead(target) } }
        assertFalse(landed, "a write waiting past its busy_timeout landed")
        assertEquals(
            listOf<NotificationText>(NotificationText.LocalWriteFailed(LocalWriteFailureKind.BUSY)),
            repos.localWriteFailures().map { it.text },
        )
        assertEquals(0L, b.db.articlesQueries.getById(target).executeAsOne().is_read)
        hold.release()

        syncThread.join(JOIN_LIMIT_MS)
        assertIs<Result.Ok<Unit>>(syncResult.get(), "B's sync: ${syncResult.get()}")
        assertTrue(runBlocking { repos.reporter.runLocalWrite { repos.articles.markAsRead(target) } })
        assertEquals(1L, b.db.articlesQueries.getById(target).executeAsOne().is_read)
        assertNull(repos.localWriteFailures().getOrNull(1), "the retry reported another failure")
    }

    private companion object {
        const val ID_SEED = 7
        val FEEDS = listOf("f1", "f2", "f3", "f4")
        const val HOLD_LIMIT_SECONDS = 30L
        const val JOIN_LIMIT_MS = 30_000L
        const val SHORT_BUSY_TIMEOUT_MS = 200
    }
}
