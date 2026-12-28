package works.merc.keryx.app.domain

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import works.merc.keryx.app.InMemoryFaviconMissStore
import works.merc.keryx.app.core.AppNotificationAction
import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.FEED_ERROR_REASON_GONE
import works.merc.keryx.app.core.FeedTimeoutException
import works.merc.keryx.app.core.NotificationText
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.data.local.FtsManager
import works.merc.keryx.app.data.local.FtsSearch
import works.merc.keryx.app.data.remote.ParsedArticle
import works.merc.keryx.app.data.local.db.Feed_fetch_state
import works.merc.keryx.app.data.local.db.Feeds
import works.merc.keryx.app.data.remote.FaviconResolver
import works.merc.keryx.app.data.remote.FeedFetcher
import works.merc.keryx.app.CountingSqlDriver
import works.merc.keryx.app.awaitConditionBlocking
import works.merc.keryx.app.fileDb
import works.merc.keryx.app.inMemoryDb
import works.merc.keryx.app.insert
import works.merc.keryx.app.insertFeed
import works.merc.keryx.app.insertIfAbsent
import works.merc.keryx.app.putValidators
import works.merc.keryx.app.insertFeedTag
import works.merc.keryx.app.platform.DatabaseMerger
import works.merc.keryx.app.setFeedFetchState
import works.merc.keryx.app.insertFolder
import works.merc.keryx.app.insertTag
import works.merc.keryx.app.ftsManagerIndexed
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

private const val RSS = """<?xml version="1.0"?><rss version="2.0"><channel>
<title>Feed</title><link>https://ex.com</link>
<item><title>Post</title><link>https://ex.com/1</link><guid>g1</guid></item>
</channel></rss>"""

/** How long the race test's move waits for its concurrent subscribe — see its own comment. */
private const val MOVE_WAIT_FOR_SUBSCRIBE_MS = 500L

/** A feed with no items. */
private const val RSS_NO_ITEMS = """<?xml version="1.0"?><rss version="2.0"><channel>
<title>Feed</title><link>https://ex.com</link>
</channel></rss>"""

/** A single distinctively-titled article, for FTS search regression tests. */
private const val RSS_WITH_SEARCHABLE_ARTICLE = """<?xml version="1.0"?><rss version="2.0"><channel>
<title>Feed</title><link>https://ex.com</link>
<item><title>Kotlin Multiplatform News</title><link>https://ex.com/1</link><guid>g1</guid></item>
</channel></rss>"""

/** The original article plus a second, distinctively-titled new one (different guid). */
private const val RSS_WITH_NEW_SEARCHABLE_ARTICLE = """<?xml version="1.0"?><rss version="2.0"><channel>
<title>Feed</title><link>https://ex.com</link>
<item><title>Post</title><link>https://ex.com/1</link><guid>g1</guid></item>
<item><title>Serialization Deep Dive</title><link>https://ex.com/2</link><guid>g2</guid></item>
</channel></rss>"""

/**
 * Pauses the first `nextSortOrderInGroup` SELECT on a latch and records whether a second,
 * overlapping call reaches the same statement while the first is still gated, so
 * [FeedRepository]'s `feedPlacementMutex` can be checked without depending on timing.
 */
private class GatedSortOrderDriver(private val delegate: SqlDriver) : SqlDriver {
    val firstReadEntered = CountDownLatch(1)
    val releaseFirstRead = CountDownLatch(1)
    private val firstReadStarted = AtomicBoolean(false)
    private val firstReadInFlight = AtomicBoolean(false)
    val secondReadOverlappedFirst = AtomicBoolean(false)

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (app.cash.sqldelight.db.SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> = delegate.execute(identifier, sql, parameters, binders)

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (app.cash.sqldelight.db.SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (app.cash.sqldelight.db.SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> {
        if (sql.contains("SELECT COALESCE(MAX(sort_order)")) {
            if (firstReadStarted.compareAndSet(false, true)) {
                firstReadInFlight.set(true)
                firstReadEntered.countDown()
                // Bounded: a failing assertion before releaseFirstRead.countDown() must not leave this
                // non-daemon thread parked and hang the test worker.
                releaseFirstRead.await(10, TimeUnit.SECONDS)
                return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
                    .also { firstReadInFlight.set(false) }
            } else if (firstReadInFlight.get()) {
                secondReadOverlappedFirst.set(true)
            }
        }
        return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
    }

    override fun newTransaction() = delegate.newTransaction()
    override fun currentTransaction() = delegate.currentTransaction()
    override fun addListener(vararg queryKeys: String, listener: app.cash.sqldelight.Query.Listener) =
        delegate.addListener(queryKeys = queryKeys, listener = listener)
    override fun removeListener(vararg queryKeys: String, listener: app.cash.sqldelight.Query.Listener) =
        delegate.removeListener(queryKeys = queryKeys, listener = listener)
    override fun notifyListeners(vararg queryKeys: String) = delegate.notifyListeners(queryKeys = queryKeys)
    override fun close() = delegate.close()
}

/**
 * Runs [beforeFeedByUrlRead] once, right before the next read of a feed's stored values by URL
 * (`feed_fetch_state.storedValuesByUrl`, what a prefetch reads) it is asked to run, and passes everything through — for a test that has to put other writers' commits
 * between a prefetch's read of the batch count and its read of the row.
 */
private class BeforeFeedByUrlReadDriver(private val delegate: app.cash.sqldelight.db.SqlDriver) :
    app.cash.sqldelight.db.SqlDriver by delegate {
    @Volatile var beforeFeedByUrlRead: (() -> Unit)? = null

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (app.cash.sqldelight.db.SqlCursor) -> app.cash.sqldelight.db.QueryResult<R>,
        parameters: Int,
        binders: (app.cash.sqldelight.db.SqlPreparedStatement.() -> Unit)?,
    ): app.cash.sqldelight.db.QueryResult<R> {
        if (sql.endsWith("WHERE f.url = ?")) {
            val hook = beforeFeedByUrlRead
            beforeFeedByUrlRead = null
            hook?.invoke()
        }
        return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
    }
}

/**
 * Runs [beforeFirstArticleInsert] once, right before the first `INSERT INTO articles` it is asked to
 * run, and passes everything through — for a test that has to put another writer's commit at that
 * exact point.
 */
private class BeforeFirstArticleInsertDriver(private val delegate: app.cash.sqldelight.db.SqlDriver) :
    app.cash.sqldelight.db.SqlDriver by delegate {
    @Volatile var beforeFirstArticleInsert: (() -> Unit)? = null

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (app.cash.sqldelight.db.SqlPreparedStatement.() -> Unit)?,
    ): app.cash.sqldelight.db.QueryResult<Long> {
        if (sql.startsWith("INSERT INTO articles")) {
            val hook = beforeFirstArticleInsert
            beforeFirstArticleInsert = null
            hook?.invoke()
        }
        return delegate.execute(identifier, sql, parameters, binders)
    }
}

/**
 * Fails the first `UPDATE feeds SET favicon_url` it is asked to run — the write a refresh makes
 * once its favicon lookup succeeds — and passes everything else through.
 */
private class FailFirstFaviconWriteDriver(private val delegate: app.cash.sqldelight.db.SqlDriver) :
    app.cash.sqldelight.db.SqlDriver by delegate {
    var failed = false
        private set

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (app.cash.sqldelight.db.SqlPreparedStatement.() -> Unit)?,
    ): app.cash.sqldelight.db.QueryResult<Long> {
        if (!failed && sql.startsWith("UPDATE feeds SET favicon_url")) {
            failed = true
            error("simulated favicon write failure")
        }
        return delegate.execute(identifier, sql, parameters, binders)
    }
}

/**
 * Fails chosen statements while armed: the [failingInsert]th `INSERT INTO articles` (counted from
 * arming), and/or every `INSERT INTO articles_fts` (the search-index catch-up). Everything else
 * passes through, so a refresh can be made to fail part-way and the aftermath inspected.
 */
private class FaultInjectingDriver(private val delegate: app.cash.sqldelight.db.SqlDriver) :
    app.cash.sqldelight.db.SqlDriver by delegate {
    @Volatile var failingInsert: Int? = null
    @Volatile var failIndexing = false
    private var inserts = 0

    /** How many search-index catch-ups (`INSERT INTO articles_fts`) have been run, whether or not they failed. */
    @Volatile var ftsInserts = 0
        private set

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (app.cash.sqldelight.db.SqlPreparedStatement.() -> Unit)?,
    ): app.cash.sqldelight.db.QueryResult<Long> {
        if (sql.startsWith("INSERT INTO articles (") && failingInsert != null && ++inserts == failingInsert) {
            error("simulated article write failure")
        }
        if (sql.contains("INSERT INTO articles_fts")) {
            ftsInserts++
            if (failIndexing) error("simulated index failure")
        }
        return delegate.execute(identifier, sql, parameters, binders)
    }
}

/**
 * Passes every statement through to [delegate], running test hooks around it: [before] (throw from it
 * to fail the statement), [after], and [afterFirstStatementOfNextTransaction] — once, right after the
 * first statement of the next outermost transaction opened, with that statement's SQL — so a test can
 * act at an exact point of a transaction without timing.
 */
private class StatementHookDriver(private val delegate: SqlDriver) : SqlDriver by delegate {
    @Volatile var before: (String) -> Unit = {}
    @Volatile var after: (String) -> Unit = {}
    @Volatile var afterFirstStatementOfNextTransaction: ((String) -> Unit)? = null
    private var awaitingFirstStatement = false

    override fun newTransaction(): QueryResult<app.cash.sqldelight.Transacter.Transaction> {
        if (afterFirstStatementOfNextTransaction != null && delegate.currentTransaction() == null) {
            awaitingFirstStatement = true
        }
        return delegate.newTransaction()
    }

    private fun ran(sql: String) {
        after(sql)
        if (awaitingFirstStatement) {
            awaitingFirstStatement = false
            val hook = afterFirstStatementOfNextTransaction
            afterFirstStatementOfNextTransaction = null
            hook?.invoke(sql)
        }
    }

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (app.cash.sqldelight.db.SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> {
        before(sql)
        return delegate.execute(identifier, sql, parameters, binders).also { ran(sql) }
    }

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (app.cash.sqldelight.db.SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (app.cash.sqldelight.db.SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> {
        before(sql)
        return delegate.executeQuery(identifier, sql, mapper, parameters, binders).also { ran(sql) }
    }
}

/**
 * A [Mutex] that counts how many times a caller asked for it ([lock] or [tryLock]), whether or not
 * the request had to wait. `withLock` goes through [lock], so [attempts] rises as soon as a caller is
 * queued behind the current holder — the observable point a test can wait for instead of sleeping.
 */
private class CountingMutex(private val inner: Mutex = Mutex()) : Mutex by inner {
    val attempts = java.util.concurrent.atomic.AtomicInteger()

    override suspend fun lock(owner: Any?) {
        attempts.incrementAndGet()
        inner.lock(owner)
    }

    override fun tryLock(owner: Any?): Boolean {
        attempts.incrementAndGet()
        return inner.tryLock(owner)
    }
}

/**
 * Delegates to [inner], and counts down [contendedLockRequested] when [lock] is asked for while
 * someone else already holds it — so a test can tell a lock request that had to wait from one that
 * never came.
 */
private class ContentionSignallingMutex(private val inner: Mutex = Mutex()) : Mutex by inner {
    val contendedLockRequested = CountDownLatch(1)

    override suspend fun lock(owner: Any?) {
        if (inner.isLocked) contendedLockRequested.countDown()
        inner.lock(owner)
    }
}

class FeedRepositoryTest {

    /** Thrown by a test hook, so a test can tell it from any other failure of the code under test. */
    private class SimulatedMergeFailure : RuntimeException("simulated merge failure")

    /** SQLite's primary result code `SQLITE_BUSY`. */
    private val SQLITE_BUSY_CODE = 5

    private fun fetcherWith(handler: MockRequestHandler): FeedFetcher {
        val client = HttpClient(MockEngine(handler)) {
            followRedirects = false
            expectSuccess = false
            install(HttpTimeout)
        }
        return FeedFetcher(client)
    }

    /** A [FaviconResolver] whose HTTP calls always fail, so resolve()/isReachable() are cheap no-ops. */
    private fun missingFaviconResolver(): FaviconResolver {
        val client = HttpClient(MockEngine { respond("", HttpStatusCode.NotFound) }) {
            followRedirects = false
            expectSuccess = false
            install(HttpTimeout)
        }
        return FaviconResolver(client)
    }

    private fun newRepo(
        db: works.merc.keryx.app.data.local.db.KeryxDatabase,
        driver: app.cash.sqldelight.db.SqlDriver,
        feedFetcher: FeedFetcher,
        faviconResolver: FaviconResolver = missingFaviconResolver(),
        syncScheduler: SyncScheduler = SyncScheduler {},
        notificationCenter: NotificationCenter = NotificationCenter(),
        messages: NotificationMessages = FakeNotificationMessages(),
        clock: Clock = Clock { 1000L },
        feedPlacementMutex: Mutex = Mutex(),
        publishIdRemaps: suspend () -> Unit = {},
    ): FeedRepository {
        val articleRepository = ArticleRepository(db, FtsSearch(driver), syncScheduler, clock, Dispatchers.Unconfined)
        // Mirror startup: ensureIndexed() creates articles_fts so the refresh path's indexMissing() works.
        val ftsManager = ftsManagerIndexed(driver)
        return FeedRepository(
            db, feedFetcher, faviconResolver, articleRepository, ftsManager, syncScheduler,
            notificationCenter, clock, Dispatchers.Unconfined,
            faviconMisses = InMemoryFaviconMissStore(),
            feedPlacementMutex = feedPlacementMutex,
            driver = driver,
            publishIdRemaps = publishIdRemaps,
        )
    }

    /**
     * The search-index catch-up after a subscription is best effort: the feed and its articles are
     * already stored, so an index failure must not turn the subscription into an error — or, for a
     * caller that does not catch it, into a crash.
     */
    @Test
    fun subscribeFeedStillSucceedsWhenTheSearchIndexUpdateFails(): Unit = runBlocking {
        val (rawDriver, _) = inMemoryDb()
        val driver = FaultInjectingDriver(rawDriver)
        try {
            val db = works.merc.keryx.app.data.local.db.KeryxDatabase(driver)
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })
            driver.failIndexing = true
            val indexAttemptsBefore = driver.ftsInserts

            val subscription = repo.subscribeFeedTracked("https://ex.com/feed")

            assertIs<Result.Ok<Feeds>>(subscription.result)
            assertTrue(subscription.wasNewlyCreated)
            assertEquals(indexAttemptsBefore + 1, driver.ftsInserts, "the index update was attempted, and failed")
            assertTrue(db.articlesQueries.watchByFeed(subscription.result.value.id).executeAsList().isNotEmpty())
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedHappyPathInsertsFeedAndArticlesAndSchedulesSync(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK, headersOf(HttpHeaders.ETag, "etag-1")) }
            var syncCount = 0
            val repo = newRepo(db, driver, fetcher, syncScheduler = { syncCount++ })

            val result = repo.subscribeFeed("https://ex.com/feed")

            assertIs<Result.Ok<Feeds>>(result)
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
            assertEquals(feed, result.value)
            assertEquals("Feed", feed.title)
            assertEquals("etag-1", db.fetchStateOf(feed.id)?.etag)
            assertEquals(1, db.articlesQueries.watchAll().executeAsList().size)
            assertEquals(1, syncCount)
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedWithFolderIdFilesNewFeedIntoThatFolder(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFolder("folder-1", "Folder 1")
            // An existing feed already occupying slot 0 of folder-1, so the new feed's sort_order
            // must be computed within that folder's group, not the "no folder" group.
            db.insertFeed("existing", folderId = "folder-1", sortOrder = 0L)
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)

            val result = repo.subscribeFeed("https://ex.com/feed", folderId = "folder-1")

            assertIs<Result.Ok<Feeds>>(result)
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
            assertEquals("folder-1", feed.folder_id)
            assertEquals(1L, feed.sort_order)
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedWithFolderIdDoesNotRefileAnExistingFeed(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFolder("folder-1", "Folder 1")
            db.insertFolder("folder-2", "Folder 2")
            val feedId = IdGenerator.feedId("https://ex.com/feed")
            db.insertFeed(feedId, url = "https://ex.com/feed", folderId = "folder-1")
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)

            // Re-subscribing with a different target folder must not move the already-subscribed feed.
            val result = repo.subscribeFeed("https://ex.com/feed", folderId = "folder-2")

            assertIs<Result.Ok<Feeds>>(result)
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
            assertEquals("folder-1", feed.folder_id)
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedNeverExposesTheNewFeedWithoutItsChosenFolder(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFolder("folder-1", "Folder 1")
            val listQuery = db.feedsQueries.watchAll()
            val observedFolderIds = mutableListOf<String?>()
            val listener = app.cash.sqldelight.Query.Listener {
                listQuery.executeAsList().forEach { observedFolderIds += it.folder_id }
            }
            listQuery.addListener(listener)

            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            newRepo(db, driver, fetcher).subscribeFeed("https://ex.com/feed", folderId = "folder-1")

            listQuery.removeListener(listener)
            assertTrue(
                observedFolderIds.isNotEmpty(),
                "the feed-list listener observed nothing, so this test proved nothing",
            )
            assertTrue(
                observedFolderIds.none { it == null },
                "the new feed must never be observed without its chosen folder: $observedFolderIds",
            )
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedSerializesSortOrderAllocationAcrossConcurrentCalls(): Unit = runBlocking {
        // A file-backed DB, not inMemoryDb(): SQLDelight's JdbcSqliteDriver pins ALL callers of an
        // IN_MEMORY driver to one shared physical JDBC connection (there's no other way to keep the
        // in-memory data visible across statements), so once this test's two real Threads are both
        // mid-transaction on it, a second BEGIN issued while the first hasn't committed yet throws
        // "cannot start a transaction within a transaction" — a single-connection JDBC artifact, not
        // a real race. A file-backed driver gives each transaction its own connection, exactly like
        // production, so genuinely overlapping transactions are resolved by SQLite's own locking
        // instead of colliding on one Connection object.
        //
        // The feeds carry an item, so each subscribe also writes an article and catches the search
        // index up after releasing the placement lock — writes that overlap the other call's
        // transaction, which reads before it writes. That transaction holds the write lock from its
        // start (ImmediateTransactionSqliteDriver), so the overlap waits on busy_timeout rather than
        // failing a lock upgrade with SQLITE_BUSY.
        val (_, rawDriver, _) = fileDb()
        val driver = GatedSortOrderDriver(rawDriver)
        val db = works.merc.keryx.app.data.local.db.KeryxDatabase(driver)
        try {
            db.insertFolder("folder-1", "Folder 1")
            val secondFetchStarted = CountDownLatch(1)
            val fetcher = fetcherWith { request ->
                if (request.url.toString().endsWith("/second")) secondFetchStarted.countDown()
                respond(RSS, HttpStatusCode.OK)
            }
            val placementMutex = CountingMutex()
            val repo = newRepo(db, driver, fetcher, feedPlacementMutex = placementMutex)

            val firstResult = java.util.concurrent.atomic.AtomicReference<Result<Feeds>>()
            val secondResult = java.util.concurrent.atomic.AtomicReference<Result<Feeds>>()
            val first = Thread {
                runBlocking { firstResult.set(repo.subscribeFeed("https://ex.com/first", folderId = "folder-1")) }
            }.apply { start() }
            assertTrue(driver.firstReadEntered.await(5, TimeUnit.SECONDS), "first subscribeFeed never started")

            // Start the second call while the first is provably mid-read, and wait until it has asked
            // for the placement lock (the first call's own request is attempt 1). It can only be
            // parked there, since the first still holds the lock; an implementation that bypassed the
            // lock would never request it a second time, so this wait times out and the test fails.
            val second = Thread {
                runBlocking { secondResult.set(repo.subscribeFeed("https://ex.com/second", folderId = "folder-1")) }
            }.apply { start() }
            assertTrue(secondFetchStarted.await(5, TimeUnit.SECONDS), "second subscribeFeed never started its fetch")
            awaitConditionBlocking { placementMutex.attempts.get() >= 2 }
            driver.releaseFirstRead.countDown()
            first.join(5_000)
            second.join(5_000)
            assertFalse(first.isAlive, "first subscribeFeed did not finish within 5s")
            assertFalse(second.isAlive, "second subscribeFeed did not finish within 5s")
            assertIs<Result.Ok<Feeds>>(firstResult.get())
            assertIs<Result.Ok<Feeds>>(secondResult.get())

            assertTrue(
                !driver.secondReadOverlappedFirst.get(),
                "the second call's sort-order read ran while the first was still in flight",
            )
            val firstFeed = db.feedsQueries.getByUrl("https://ex.com/first").executeAsOne()
            val secondFeed = db.feedsQueries.getByUrl("https://ex.com/second").executeAsOne()
            assertTrue(
                firstFeed.sort_order != secondFeed.sort_order,
                "both feeds got the same sort_order: ${firstFeed.sort_order}",
            )
            assertEquals(1, db.articlesQueries.watchByFeed(firstFeed.id).executeAsList().size)
            assertEquals(1, db.articlesQueries.watchByFeed(secondFeed.id).executeAsList().size)
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedConcurrentSubscribesOfTheSameUrlDoNotRefileAnAlreadyPlacedFeed(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFolder("folder-1", "Folder 1")
            db.insertFolder("folder-2", "Folder 2")
            val firstEntered = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val firstClaimed = AtomicBoolean(false)
            val faviconResolver = FaviconResolver(
                HttpClient(MockEngine {
                    if (firstClaimed.compareAndSet(false, true)) {
                        firstEntered.countDown()
                        releaseFirst.await(5, TimeUnit.SECONDS)
                    }
                    respond("", HttpStatusCode.NotFound)
                }) {
                    followRedirects = false
                    expectSuccess = false
                    install(HttpTimeout)
                },
            )
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher, faviconResolver = faviconResolver)

            // "first" reads `existing == null`, then blocks resolving its favicon — i.e. before it
            // even attempts the mutex.
            val firstResult = java.util.concurrent.atomic.AtomicReference<Result<Feeds>>()
            val first = Thread {
                runBlocking { firstResult.set(repo.subscribeFeed("https://ex.com/feed", folderId = "folder-1")) }
            }.apply { start() }
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS), "first subscribeFeed never started")

            // "second" also reads `existing == null` (first hasn't committed yet), then races through
            // uncontested (its own favicon check isn't gated) and wins the mutex first.
            val secondResult = java.util.concurrent.atomic.AtomicReference<Result<Feeds>>()
            val second = Thread {
                runBlocking { secondResult.set(repo.subscribeFeed("https://ex.com/feed", folderId = "folder-2")) }
            }.apply { start() }
            second.join(5_000)
            assertFalse(second.isAlive, "second subscribeFeed did not finish within 5s")
            assertIs<Result.Ok<Feeds>>(secondResult.get())

            // Now let "first" resume: with the fix, it must re-read the row under the lock and see it
            // already placed, so it must NOT re-file the feed into folder-1.
            releaseFirst.countDown()
            first.join(5_000)
            assertFalse(first.isAlive, "first subscribeFeed did not finish within 5s")
            assertIs<Result.Ok<Feeds>>(firstResult.get())

            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
            assertEquals(
                "folder-2",
                feed.folder_id,
                "the feed already placed by the second (winning) call must not be re-filed by the first",
            )
            assertEquals(1, db.feedsQueries.getAllIncludingDeleted().executeAsList().size)
        } finally {
            driver.close()
        }
    }

    @Test
    fun sameUrlSubscribedOnTwoDevicesGetsSameFeedId(): Unit = runBlocking {
        // Two devices independently subscribing the same feed url must store it under the SAME feed
        // id, otherwise the sync merge (matched by id) can't converge them — and neither feeds nor
        // their articles (whose ids derive from feed_id) sync. Before the deterministic-id fix these
        // feed ids were random and differed.
        suspend fun feedIdForSameUrl(): String {
            val (driver, db) = inMemoryDb()
            try {
                val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })
                val result = repo.subscribeFeed("https://ex.com/feed")
                assertIs<Result.Ok<Feeds>>(result)
                val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
                assertEquals(feed, result.value)
                return feed.id
            } finally {
                driver.close()
            }
        }

        assertEquals(feedIdForSameUrl(), feedIdForSameUrl())
    }

    /** The ordinary case: a url nothing holds derives its feed id deterministically. */
    @Test
    fun subscribeFeedDerivesTheFeedIdFromTheUrlWhenNothingHoldsIt(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })

            val result = repo.subscribeFeed("https://ex.com/feed")

            assertIs<Result.Ok<Feeds>>(result)
            assertEquals(IdGenerator.feedId("https://ex.com/feed"), result.value.id)
        } finally {
            driver.close()
        }
    }

    /**
     * A feed whose url a permanent redirect changed keeps the id derived from its OLD url. Subscribing
     * to that old url must not upsert onto that row (rewriting its url and dropping its subscription):
     * a new row with a random id is created instead.
     */
    @Test
    fun subscribeFeedToTheOldUrlOfARedirectedFeedCreatesAnotherRowWithARandomId(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val oldUrl = "https://ex.com/old"
            val newUrl = "https://ex.com/new"
            val heldId = IdGenerator.feedId(oldUrl)
            db.insertFeed(heldId, url = newUrl)
            val before = db.feedsQueries.getById(heldId).executeAsOne()
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })

            val result = repo.subscribeFeed(oldUrl)

            assertIs<Result.Ok<Feeds>>(result)
            val redirected = db.feedsQueries.getById(heldId).executeAsOne()
            assertEquals(newUrl, redirected.url)
            assertNull(redirected.deleted_at)
            assertEquals(before, redirected, "the redirected feed's row is untouched")
            val created = db.feedsQueries.getByUrl(oldUrl).executeAsOne()
            assertEquals(created, result.value)
            assertTrue(created.id != heldId, "the derived id is not reused")
            assertTrue(Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}").matches(created.id), "a random UUIDv4: ${created.id}")
            assertEquals(1, db.articlesQueries.watchByFeed(created.id).executeAsList().size)
            assertTrue(db.articlesQueries.watchByFeed(heldId).executeAsList().isEmpty())
        } finally {
            driver.close()
        }
    }

    /** An id ks_id_remap maps onto another feed must not name a new subscription, or stale writes would land on the new one. */
    @Test
    fun subscribeFeedDoesNotReuseADerivedIdThatKsIdRemapMapsAway(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val url = "https://ex.com/feed"
            val derived = IdGenerator.feedId(url)
            db.insertFeed("f-canonical", url = "https://ex.com/canonical")
            driver.execute(null, "INSERT INTO ks_id_remap (kind, old_id, new_id) VALUES ('feed', ?, 'f-canonical')", 1) {
                bindString(0, derived)
            }
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })

            val result = repo.subscribeFeed(url)

            assertIs<Result.Ok<Feeds>>(result)
            assertTrue(result.value.id != derived)
            assertTrue(result.value.id != "f-canonical")
            assertEquals(url, db.feedsQueries.getById(result.value.id).executeAsOne().url)
            assertEquals(1, db.articlesQueries.watchByFeed(result.value.id).executeAsList().size)
            assertTrue(db.articlesQueries.watchByFeed("f-canonical").executeAsList().isEmpty())
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedFetchErrorInsertsNothing(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val fetcher = fetcherWith { respond("", HttpStatusCode.Gone) }
            var syncCount = 0
            val repo = newRepo(db, driver, fetcher, syncScheduler = { syncCount++ })

            val result = repo.subscribeFeed("https://ex.com/feed")

            assertIs<Result.Err>(result)
            assertTrue(db.feedsQueries.getAllIncludingDeleted().executeAsList().isEmpty())
            assertTrue(db.articlesQueries.watchAll().executeAsList().isEmpty())
            assertEquals(0, syncCount)
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedMakesNewArticleImmediatelySearchableWithoutManualRebuild(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val fetcher = fetcherWith { respond(RSS_WITH_SEARCHABLE_ARTICLE, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)

            val result = repo.subscribeFeed("https://ex.com/feed")
            assertIs<Result.Ok<Feeds>>(result)
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
            assertEquals(feed, result.value)
            val article = db.articlesQueries.watchAll().executeAsList().single()

            // Regression test: before the fix, the FTS index was never rebuilt after
            // subscribeFeed(), so this search would return empty even though the article exists.
            val searchRepo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1000L }, Dispatchers.Unconfined)
            val results = searchRepo.search("Kotlin", ArticleFilter.All)

            assertEquals(listOf(article.id), results.map { it.article.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun unsubscribeThenResubscribeReusesRowInsteadOfDuplicating(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)

            val result = repo.subscribeFeed("https://ex.com/feed")
            assertIs<Result.Ok<Feeds>>(result)
            val original = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
            assertEquals(original, result.value)

            repo.unsubscribeFeed(original.id)
            val afterUnsubscribe = db.feedsQueries.getById(original.id).executeAsOne()
            assertNotNull(afterUnsubscribe.deleted_at)
            assertTrue(db.feedsQueries.watchAll().executeAsList().isEmpty())

            val result2 = repo.subscribeFeed("https://ex.com/feed")
            assertIs<Result.Ok<Feeds>>(result2)

            val all = db.feedsQueries.getAllIncludingDeleted().executeAsList()
            assertEquals(1, all.size, "resubscribing to the same URL must not create a duplicate row")
            val resubscribed = all.single()
            assertEquals(resubscribed, result2.value)
            assertEquals(original.id, resubscribed.id)
            assertNull(resubscribed.deleted_at)
        } finally {
            driver.close()
        }
    }

    @Test
    fun aNewSubscriptionIsStampedAndAddingItAgainLeavesTheStampAlone(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            var now = 1000L
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) }, clock = Clock { now })
            fun stamp() = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne().deleted_updated_at

            repo.subscribeFeed("https://ex.com/feed")
            assertEquals(1000L, stamp())

            now = 2000L
            repo.subscribeFeed("https://ex.com/feed") // still subscribed: nothing about the subscription changed
            assertEquals(1000L, stamp())
        } finally {
            driver.close()
        }
    }

    /**
     * Another device unsubscribed the feed long ago; this one, which has not seen that, subscribes to it now. Both
     * orders of the merge keep the later action: the subscription here, or the unsubscribe when that came after.
     */
    @Test
    fun aNewSubscriptionAndAnotherDevicesUnsubscribeResolveToTheLaterOne(): Unit = runBlocking {
        for ((unsubscribedAt, subscribed) in listOf(500L to true, 1500L to false)) {
            for (intoSubscriber in listOf(true, false)) {
                val (subscriber, subscriberDriver, subscriberDb) = fileDb()
                newRepo(subscriberDb, subscriberDriver, fetcherWith { respond(RSS, HttpStatusCode.OK) }).subscribeFeed("https://ex.com/feed")
                val id = subscriberDb.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne().id
                subscriberDriver.close()
                val (other, otherDriver, otherDb) = fileDb()
                otherDb.insertFeed(id, now = 100L, url = "https://ex.com/feed")
                otherDb.feedsQueries.softDelete(unsubscribedAt, unsubscribedAt, unsubscribedAt, id)
                otherDriver.close()

                val (local, cloud) = if (intoSubscriber) subscriber to other else other to subscriber
                DatabaseMerger.merge(local.absolutePath, cloud.absolutePath, 1L, MergeSql.all)

                assertEquals(
                    listOf("$subscribed"),
                    TransportFixtures.rows(local, "SELECT CASE WHEN deleted_at IS NULL THEN 'true' ELSE 'false' END FROM feeds"),
                    "unsubscribed at $unsubscribedAt, merged into ${if (intoSubscriber) "the subscriber" else "the other device"}",
                )
            }
        }
    }

    /**
     * An unsubscribe and a resubscribe within the same millisecond still order strictly on
     * deleted_updated_at, so the sync merge's strict last-write-wins carries each over the one before.
     */
    @Test
    fun unsubscribeAndResubscribeInTheSameMillisecondStampStrictlyIncreasingTimes(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) }, clock = Clock { 1000L })
            val id = (repo.subscribeFeed("https://ex.com/feed") as Result.Ok<Feeds>).value.id
            val afterSubscribe = db.feedsQueries.getById(id).executeAsOne().deleted_updated_at!!

            repo.unsubscribeFeed(id)
            val afterUnsubscribe = db.feedsQueries.getById(id).executeAsOne().deleted_updated_at!!
            repo.subscribeFeed("https://ex.com/feed")
            val afterResubscribe = db.feedsQueries.getById(id).executeAsOne().deleted_updated_at!!
            repo.unsubscribeFeed(id)
            val afterSecondUnsubscribe = db.feedsQueries.getById(id).executeAsOne().deleted_updated_at!!

            assertEquals(1000L, afterSubscribe)
            assertTrue(afterUnsubscribe > afterSubscribe)
            assertTrue(afterResubscribe > afterUnsubscribe)
            assertTrue(afterSecondUnsubscribe > afterResubscribe)
        } finally {
            driver.close()
        }
    }

    @Test
    fun renameFeedWithBlankTitleClearsCustomTitle(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)
            repo.subscribeFeed("https://ex.com/feed")
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()

            repo.renameFeed(feed.id, "My custom name")
            assertEquals("My custom name", db.feedsQueries.getById(feed.id).executeAsOne().custom_title)

            repo.renameFeed(feed.id, "   ")
            assertNull(db.feedsQueries.getById(feed.id).executeAsOne().custom_title)
        } finally {
            driver.close()
        }
    }

    @Test
    fun refreshFeedHappyPathUpdatesCacheHeadersAndUpsertsArticles(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)
            repo.subscribeFeed("https://ex.com/feed")
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()

            val refreshFetcher = fetcherWith {
                respond(RSS, HttpStatusCode.OK, headersOf(HttpHeaders.ETag, "etag-2"))
            }
            val refreshRepo = newRepo(db, driver, refreshFetcher)
            val result = refreshRepo.refreshFeed(db.feedsQueries.getById(feed.id).executeAsOne())

            assertIs<Result.Ok<Int>>(result)
            val updated = db.feedsQueries.getById(feed.id).executeAsOne()
            assertEquals("etag-2", db.fetchStateOf(updated.id)?.etag)
        } finally {
            driver.close()
        }
    }

    /**
     * The article-list query joins `feeds`, so SQLDelight re-runs it on every `feeds` write. A
     * steady-state refresh — same etag, same title/description, no error to clear — must therefore
     * not write the row at all; it used to issue three unconditional UPDATEs per feed, and
     * `refreshAll` multiplies that by the subscription count.
     */
    @Test
    fun refreshFeedWritesNothingWhenTheFetchChangesNoFeedColumn(): Unit = runBlocking {
        val (rawDriver, _) = inMemoryDb()
        val driver = CountingSqlDriver(rawDriver)
        val db = works.merc.keryx.app.data.local.db.KeryxDatabase(driver)
        try {
            val headers = headersOf(HttpHeaders.ETag, "etag-1")
            newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK, headers) })
                .subscribeFeed("https://ex.com/feed")
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
            // A first refresh settles any column the subscribe path left unset (e.g. site_url).
            newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK, headers) })
                .refreshFeed(db.feedsQueries.getById(feed.id).executeAsOne())

            val before = driver.feedUpdates
            newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK, headers) })
                .refreshFeed(db.feedsQueries.getById(feed.id).executeAsOne())

            assertEquals(before, driver.feedUpdates, "an unchanged refresh must not write `feeds`")
        } finally {
            driver.close()
        }
    }

    /**
     * A 304 means "your validators are still current", but the fetcher can only answer it with an
     * otherwise-empty [works.merc.keryx.app.data.remote.FetchedFeed]. Writing that back used to
     * NULL out `etag` / `last_modified`, so the *next* refresh sent no `If-None-Match` and the
     * server had to return the whole feed — the conditional-request mechanism defeated itself on
     * every other poll.
     */
    @Test
    fun refreshFeedKeepsStoredValidatorsWhenTheServerAnswers304(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val etag = headersOf(HttpHeaders.ETag, "etag-1")
            newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK, etag) })
                .subscribeFeed("https://ex.com/feed")
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
            assertEquals("etag-1", db.fetchStateOf(feed.id)?.etag)

            newRepo(db, driver, fetcherWith { respond("", HttpStatusCode.NotModified) })
                .refreshFeed(db.feedsQueries.getById(feed.id).executeAsOne())

            assertEquals("etag-1", db.fetchStateOf(feed.id)?.etag)
        } finally {
            driver.close()
        }
    }

    /** An article awaiting its text keeps its title until that is here; a 304 from then on would keep the old one for good. */
    @Test
    fun aTitleHeldBackWhileTheTextIsAwaitedIsFetchedAgainOnceTheTextIsHere(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            fun rss(title: String, etag: String) = newRepo(
                db, driver,
                fetcherWith {
                    if (it.headers[HttpHeaders.IfNoneMatch] == etag) respond("", HttpStatusCode.NotModified)
                    else respond(feedXml(title), HttpStatusCode.OK, headersOf(HttpHeaders.ETag, etag))
                },
            )
            rss("Old", "etag-1").subscribeFeed("https://ex.com/feed")
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
            suspend fun refresh() = assertIs<Result.Ok<Int>>(rss("New", "etag-2").refreshFeed(db.feedsQueries.getById(feed.id).executeAsOne()))
            fun title() = db.articlesQueries.getByFeedAndGuid(feed.id, "held").executeAsOne().title
            fun setAwaiting(visible: Boolean) = driver.execute(
                null, "UPDATE articles SET body_kind = 2, body_hash = 'named', deleted_at = ${if (visible) "NULL" else "5"}, is_starred = 0", 0,
            )

            setAwaiting(visible = true)
            repeat(2) {
                refresh()
                assertEquals("Old" to null, title() to db.fetchStateOf(feed.id)?.etag)
            }
            driver.execute(null, "UPDATE articles SET content = 'full', held_body_hash = body_hash", 0)
            refresh()
            assertEquals("New" to "etag-2", title() to db.fetchStateOf(feed.id)?.etag)

            // The text of a hidden article is not fetched: waiting for it would fetch the feed in full for good.
            driver.execute(null, "UPDATE articles SET title = 'Old', held_body_hash = NULL", 0)
            driver.execute(null, "UPDATE feed_fetch_state SET etag = 'etag-1'", 0)
            setAwaiting(visible = false)
            refresh()
            assertEquals("Old" to "etag-2", title() to db.fetchStateOf(feed.id)?.etag)
        } finally {
            driver.close()
        }
    }

    /**
     * A refresh keeps no validators while an article cannot take its new title, and there may have been none before. What it stored
     * for the others is still newer than what a subscription fetched before it.
     */
    @Test
    fun writePrefetchedSubscriptionKeepsWhatARefreshThatWithheldTheValidatorsStored(): Unit = runBlocking {
        for (batch in listOf(null, SubscribeBatch())) {
            val (driver, db) = inMemoryDb()
            try {
                val url = "https://ex.com/feed"
                var answer = heldAndOtherXml("Old", "old text") to null as String?
                val repo = newRepo(
                    db, driver,
                    fetcherWith { respond(answer.first, HttpStatusCode.OK, answer.second?.let { headersOf(HttpHeaders.ETag, it) } ?: headersOf()) },
                )
                repo.subscribeFeed(url)
                val id = db.feedsQueries.getByUrl(url).executeAsOne().id
                driver.execute(null, "UPDATE articles SET body_kind = 2, body_hash = 'named' WHERE guid = 'held'", 0)

                val prefetched = repo.prefetchSubscription(url, batch)
                // The batch's own write of the same feed in between: the refresh is newer than that as well.
                if (batch != null) repo.writePrefetchedSubscription(repo.prefetchSubscription(url, batch), batch = batch)
                answer = heldAndOtherXml("New", "new text") to "etag-2"
                assertIs<Result.Ok<Int>>(repo.refreshFeedById(id))
                assertNull(db.fetchStateOf(id)?.etag)
                repo.writePrefetchedSubscription(prefetched, batch = batch)

                assertEquals("new text", db.articlesQueries.getByFeedAndGuid(id, "other").executeAsOne().summary, "batch=${batch != null}")
            } finally {
                driver.close()
            }
        }
    }

    /** As [writePrefetchedSubscriptionKeepsWhatARefreshThatWithheldTheValidatorsStored], with another subscription as the newer one. */
    @Test
    fun writePrefetchedSubscriptionKeepsWhatAnotherSubscriptionThatWithheldTheValidatorsStored(): Unit = runBlocking {
        for (batch in listOf(null, SubscribeBatch())) {
            val (driver, db) = inMemoryDb()
            try {
                val url = "https://ex.com/feed"
                var answer = heldAndOtherXml("Old", "old text") to null as String?
                val repo = newRepo(
                    db, driver,
                    fetcherWith { respond(answer.first, HttpStatusCode.OK, answer.second?.let { headersOf(HttpHeaders.ETag, it) } ?: headersOf()) },
                )
                repo.subscribeFeed(url)
                val id = db.feedsQueries.getByUrl(url).executeAsOne().id
                driver.execute(null, "UPDATE articles SET body_kind = 2, body_hash = 'named' WHERE guid = 'held'", 0)

                val prefetched = repo.prefetchSubscription(url, batch)
                // The batch's own write of the same feed in between: the other subscription is newer than that as well.
                if (batch != null) repo.writePrefetchedSubscription(repo.prefetchSubscription(url, batch), batch = batch)
                answer = heldAndOtherXml("New", "new text") to "etag-2"
                assertIs<Result.Ok<*>>(repo.subscribeFeed(url))
                assertNull(db.fetchStateOf(id)?.etag)
                repo.writePrefetchedSubscription(prefetched, batch = batch)

                assertEquals("new text", db.articlesQueries.getByFeedAndGuid(id, "other").executeAsOne().summary, "batch=${batch != null}")
            } finally {
                driver.close()
            }
        }
    }

    /** One entry of a batch still replaces what an earlier one stored of the same feed. */
    @Test
    fun aLaterEntryOfABatchReplacesWhatAnEarlierOneStored(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val url = "https://ex.com/feed"
            var text = "old text"
            val repo = newRepo(db, driver, fetcherWith { respond(heldAndOtherXml("Title", text), HttpStatusCode.OK) })
            repo.subscribeFeed(url)
            val batch = SubscribeBatch()
            val earlier = repo.prefetchSubscription(url, batch)
            text = "new text"
            val later = repo.prefetchSubscription(url, batch)
            for (entry in listOf(earlier, later)) repo.writePrefetchedSubscription(entry, batch = batch)
            val id = db.feedsQueries.getByUrl(url).executeAsOne().id
            assertEquals("new text", db.articlesQueries.getByFeedAndGuid(id, "other").executeAsOne().summary)
        } finally {
            driver.close()
        }
    }

    /**
     * A refresh that fetched before a subscription and stores its older response after it leaves no validators of the newer one:
     * the server would answer 304 to them, and the older articles would stay.
     */
    @Test
    fun aRefreshThatStoresAnOlderResponseLeavesNoValidatorsOfANewerOne(): Unit = runBlocking {
        // The same newer response may have been stored before the refresh asked as well: its validators then look like the request's.
        for ((heldBack, servedBefore) in listOf(true to false, true to true, false to false)) {
            val (driver, db) = inMemoryDb()
            try {
                val url = "https://ex.com/feed"
                // Without validators in the older response, nothing about it says that the stored ones are not its own.
                val (original, older, newer) = listOf("First" to "etag-1", "Older" to if (heldBack) "etag-2" else null, "Newer" to "etag-3")
                    .map { (text, etag) -> heldAndOtherXml(if (heldBack) text else "Title", text) to etag.takeIf { heldBack || text != "First" } }
                var answer = if (servedBefore) newer else original
                var meanwhile: (suspend () -> Unit)? = null
                val repo = newRepo(
                    db, driver,
                    fetcherWith {
                        val (xml, etag) = answer
                        meanwhile?.also { meanwhile = null }?.invoke()
                        if (etag != null && it.headers[HttpHeaders.IfNoneMatch] == etag) respond("", HttpStatusCode.NotModified)
                        else respond(xml, HttpStatusCode.OK, etag?.let { headersOf(HttpHeaders.ETag, etag) } ?: headersOf())
                    },
                )
                repo.subscribeFeed(url)
                val id = db.feedsQueries.getByUrl(url).executeAsOne().id
                fun awaiting(on: Boolean) = driver.execute(null, "UPDATE articles SET body_kind = ${if (on) 2 else 1}, body_hash = 'named' WHERE guid = 'held'", 0)
                answer = older
                meanwhile = {
                    answer = newer
                    repo.subscribeFeed(url)
                    assertEquals("etag-3", db.fetchStateOf(id)?.etag)
                    if (heldBack) awaiting(true)
                }
                repo.refreshFeedById(id)
                fun text() = db.articlesQueries.getByFeedAndGuid(id, "other").executeAsOne().summary
                assertEquals("Older", text(), "held back: $heldBack, served before: $servedBefore")
                repo.refreshFeedById(id)
                assertEquals("Newer", text(), "held back: $heldBack, served before: $servedBefore")
            } finally {
                driver.close()
            }
        }
    }

    /** As [aTitleHeldBackWhileTheTextIsAwaitedIsFetchedAgainOnceTheTextIsHere], when subscribing again is what met the new title. */
    @Test
    fun aTitleHeldBackBySubscribingAgainIsFetchedOnceTheTextIsHere(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val url = "https://ex.com/feed"
            var answer = feedXml("Old") to "etag-1"
            val repo = newRepo(
                db, driver,
                fetcherWith {
                    if (it.headers[HttpHeaders.IfNoneMatch] == answer.second) respond("", HttpStatusCode.NotModified)
                    else respond(answer.first, HttpStatusCode.OK, headersOf(HttpHeaders.ETag, answer.second))
                },
            )
            repo.subscribeFeed(url)
            val id = db.feedsQueries.getByUrl(url).executeAsOne().id
            driver.execute(null, "UPDATE articles SET content = NULL, summary = NULL, body_kind = 2, body_hash = 'named', held_body_hash = NULL", 0)
            answer = feedXml("New") to "etag-2"
            repo.subscribeFeed(url)
            fun title() = db.articlesQueries.getByFeedAndGuid(id, "held").executeAsOne().title
            assertEquals("Old", title())

            driver.execute(null, "UPDATE articles SET content = 'full', held_body_hash = body_hash", 0)
            repo.refreshFeedById(id)
            assertEquals("New", title())
        } finally {
            driver.close()
        }
    }

    private fun heldAndOtherXml(title: String, text: String) = feedXml(title).replace(
        "</channel>",
        "<item><guid>other</guid><title>Other</title><link>https://ex.com/b</link><description>$text</description></item></channel>",
    )

    private fun feedXml(title: String) =
        "<?xml version=\"1.0\"?><rss version=\"2.0\"><channel><title>F</title><item><guid>held</guid><title>$title</title>" +
            "<link>https://ex.com/a</link><description>excerpt</description></item></channel></rss>"

    /**
     * A feed's whole apply phase is one transaction, so SQLDelight defers `notifyQueries` to its
     * commit: the feed's `feeds` writes and its article upsert produce a *single* notification round
     * per feed instead of one per statement. The article-list query joins `feeds`, so it is
     * registered against both tables and would otherwise re-run for every statement.
     *
     * Also pins the other half of the trade: the batching is per feed, never around the whole loop,
     * so articles still appear feed by feed (see docs/testing.md's manual refresh checks) — the
     * listener must observe a strictly growing article count, not one jump at the end.
     */
    @Test
    fun refreshAllNotifiesOncePerFeedAndStillAppliesArticlesIncrementally(): Unit = runBlocking {
        val (rawDriver, _) = inMemoryDb()
        val driver = CountingSqlDriver(rawDriver)
        val db = works.merc.keryx.app.data.local.db.KeryxDatabase(driver)
        try {
            val feedCount = 4
            repeat(feedCount) { f ->
                newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })
                    .subscribeFeed("https://ex.com/$f/feed")
            }
            val listQuery = db.articlesQueries.watchAll(::ArticleListRow)
            val observedCounts = mutableListOf<Int>()
            val listener = app.cash.sqldelight.Query.Listener {
                observedCounts += listQuery.executeAsList().size
            }
            listQuery.addListener(listener)

            // Fresh content for every feed: new articles plus a changed title/description/etag, so
            // each feed genuinely writes both tables.
            val fresh = RSS.replace("<title>Feed</title>", "<title>Renamed</title>")
                .replace("<guid>g1</guid>", "<guid>g-fresh</guid>")
            newRepo(db, driver, fetcherWith { respond(fresh, HttpStatusCode.OK, headersOf(HttpHeaders.ETag, "e2")) })
                .refreshAll()
            listQuery.removeListener(listener)

            assertEquals(feedCount, observedCounts.size, "expected exactly one notification per feed")
            // Pairwise, not sorted()-plus-first-vs-last: the latter only proves the sequence is
            // non-decreasing overall, so a feed that contributed nothing would still pass.
            assertTrue(
                observedCounts.zipWithNext().all { (previous, next) -> previous < next },
                "articles must appear feed by feed, each feed adding at least one: $observedCounts",
            )
        } finally {
            driver.close()
        }
    }

    /**
     * A multi-feed refresh only ever runs inside a RefreshCycleRunner cycle, which syncs once right
     * after it — so the refresh itself must not arm the debounce (once per feed), which could fire a
     * second whole-DB upload mid-refresh.
     */
    @Test
    fun refreshFeedsSchedulesNoSync(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            repeat(3) { f ->
                newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) }).subscribeFeed("https://ex.com/$f/feed")
            }
            var syncCount = 0
            val fresh = RSS.replace("<guid>g1</guid>", "<guid>g-fresh</guid>")
            val repo = newRepo(db, driver, fetcherWith { respond(fresh, HttpStatusCode.OK) }, syncScheduler = { syncCount++ })

            repo.refreshAll()

            assertEquals(0, syncCount)
        } finally {
            driver.close()
        }
    }

    /** A single-feed refresh has no surrounding cycle to sync after it, so it schedules exactly one. */
    @Test
    fun refreshFeedSchedulesOneSync(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) }).subscribeFeed("https://ex.com/feed")
            var syncCount = 0
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) }, syncScheduler = { syncCount++ })

            repo.refreshFeed(db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne())

            assertEquals(1, syncCount)
        } finally {
            driver.close()
        }
    }

    @Test
    fun refreshFeedMakesNewArticleImmediatelySearchableWithoutManualRebuild(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)
            repo.subscribeFeed("https://ex.com/feed")
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()

            val refreshFetcher = fetcherWith { respond(RSS_WITH_NEW_SEARCHABLE_ARTICLE, HttpStatusCode.OK) }
            val refreshRepo = newRepo(db, driver, refreshFetcher)
            val result = refreshRepo.refreshFeed(db.feedsQueries.getById(feed.id).executeAsOne())

            assertIs<Result.Ok<Int>>(result)
            assertEquals(1, result.value, "only the new guid (g2) should count as new")
            val newArticle = db.articlesQueries.getByFeedAndGuid(feed.id, "g2").executeAsOne()

            // Regression test: before the fix, refreshFeed() never rebuilt the FTS index, so this
            // search would return empty even though the new article exists.
            val searchRepo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1000L }, Dispatchers.Unconfined)
            val results = searchRepo.search("Serialization", ArticleFilter.All)

            assertEquals(listOf(newArticle.id), results.map { it.article.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun refreshFeedNoChangeDoesNotRegressExistingSearchResults(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val fetcher = fetcherWith { respond(RSS_WITH_SEARCHABLE_ARTICLE, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)
            repo.subscribeFeed("https://ex.com/feed")
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
            val article = db.articlesQueries.watchAll().executeAsList().single()

            val searchRepo = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1000L }, Dispatchers.Unconfined)
            assertEquals(listOf(article.id), searchRepo.search("Kotlin", ArticleFilter.All).map { it.article.id }, "sanity check before the no-op refresh")

            // A 304-style response: no articles at all, so the refresh has nothing new to index
            // and the (already up-to-date) FTS index should not need — and must not be broken by —
            // the no-op refresh.
            val noChangeFetcher = fetcherWith { respond("", HttpStatusCode.NotModified) }
            val noChangeRepo = newRepo(db, driver, noChangeFetcher)
            val result = noChangeRepo.refreshFeed(db.feedsQueries.getById(feed.id).executeAsOne())

            assertIs<Result.Ok<Int>>(result)
            assertEquals(0, result.value)
            assertEquals(listOf(article.id), searchRepo.search("Kotlin", ArticleFilter.All).map { it.article.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun refreshFeedGoneNotifiesButDoesNotIncrementErrorCount(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)
            repo.subscribeFeed("https://ex.com/feed")
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()

            val goneFetcher = fetcherWith { respond("", HttpStatusCode.Gone) }
            val notificationCenter = NotificationCenter()
            val goneRepo = newRepo(db, driver, goneFetcher, notificationCenter = notificationCenter)

            val result = goneRepo.refreshFeed(db.feedsQueries.getById(feed.id).executeAsOne())

            assertIs<Result.Err>(result)
            val notifications = notificationCenter.items.value
            assertEquals(1, notifications.size)
            assertIs<NotificationText.FeedGone>(notifications.single().text)
            // Acting on the warning jumps to the feed in the sidebar.
            assertEquals(AppNotificationAction.ShowFeedDetail(feed.id), notifications.single().action)

            val after = db.feedsQueries.getById(feed.id).executeAsOne()
            assertEquals(0, (db.fetchStateOf(after.id)?.error_count ?: 0L), "FeedNotFoundException is explicitly excluded from error-count increments")
            // ...so last_error carries the Gone marker instead — the only thing that lets the feed
            // list keep flagging the feed after the notification is dismissed.
            assertEquals(FEED_ERROR_REASON_GONE, db.fetchStateOf(after.id)?.last_error)
        } finally {
            driver.close()
        }
    }

    @Test
    fun aFeedThatStaysGoneKeepsASingleNotification(): Unit = runBlocking {
        // A gone feed is still refreshed every cycle; the notification center must not gain a copy per cycle.
        val (driver, db) = inMemoryDb()
        try {
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })
            repo.subscribeFeed("https://ex.com/feed")
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()

            val notificationCenter = NotificationCenter()
            val goneRepo = newRepo(db, driver, fetcherWith { respond("", HttpStatusCode.Gone) }, notificationCenter = notificationCenter)
            repeat(3) { goneRepo.refreshFeed(db.feedsQueries.getById(feed.id).executeAsOne()) }

            val notifications = notificationCenter.items.value
            assertEquals(1, notifications.size)
            assertIs<NotificationText.FeedGone>(notifications.single().text)
            assertEquals(AppNotificationAction.ShowFeedDetail(feed.id), notifications.single().action)
        } finally {
            driver.close()
        }
    }

    @Test
    fun renamingAGoneFeedStartsASecondNotification(): Unit = runBlocking {
        // The coalescing key includes the title (see error-design.md), so a rename between cycles
        // adds an entry under the new name rather than rewriting the old one.
        val (driver, db) = inMemoryDb()
        try {
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })
            repo.subscribeFeed("https://ex.com/feed")
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()

            val notificationCenter = NotificationCenter()
            val goneRepo = newRepo(db, driver, fetcherWith { respond("", HttpStatusCode.Gone) }, notificationCenter = notificationCenter)
            goneRepo.refreshFeed(db.feedsQueries.getById(feed.id).executeAsOne())
            goneRepo.renameFeed(feed.id, "Renamed")
            repeat(2) { goneRepo.refreshFeed(db.feedsQueries.getById(feed.id).executeAsOne()) }

            val titles = notificationCenter.items.value.map { assertIs<NotificationText.FeedGone>(it.text).feedTitle }
            assertEquals(2, titles.size)
            assertTrue("Renamed" in titles)
        } finally {
            driver.close()
        }
    }

    @Test
    fun aFeedThatStaysGoneIsNotRewrittenEachRefresh(): Unit = runBlocking {
        // Any feed_fetch_state write re-runs the queries watching it (the feed list's problem flags),
        // so only the transition to gone writes.
        val (driver, db) = inMemoryDb()
        try {
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })
            repo.subscribeFeed("https://ex.com/feed")
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()

            val problemsQuery = db.feed_fetch_stateQueries.watchProblems(FEED_ERROR_REASON_GONE)
            var fetchStateNotifications = 0
            val listener = app.cash.sqldelight.Query.Listener { fetchStateNotifications++ }
            problemsQuery.addListener(listener)

            var now = 2000L
            val goneRepo = newRepo(db, driver, fetcherWith { respond("", HttpStatusCode.Gone) }, clock = Clock { now++ })
            goneRepo.refreshFeed(db.feedsQueries.getById(feed.id).executeAsOne())
            val afterFirst = db.feedsQueries.getById(feed.id).executeAsOne()
            val notificationsAfterFirst = fetchStateNotifications
            repeat(2) { goneRepo.refreshFeed(db.feedsQueries.getById(feed.id).executeAsOne()) }
            val afterThird = db.feedsQueries.getById(feed.id).executeAsOne()
            problemsQuery.removeListener(listener)

            assertEquals(FEED_ERROR_REASON_GONE, db.fetchStateOf(feed.id)?.last_error)
            assertTrue(
                notificationsAfterFirst > 0,
                "the transition to gone notified no fetch-state listener, so this test proved nothing",
            )
            assertEquals(
                notificationsAfterFirst,
                fetchStateNotifications,
                "a feed that stayed gone rewrote its fetch state",
            )
            assertEquals(afterFirst.updated_at, afterThird.updated_at)
        } finally {
            driver.close()
        }
    }

    @Test
    fun goneMarkerIsClearedWhenTheFeedComesBack(): Unit = runBlocking {
        // The Gone marker is a live state, not a permanent brand: a feed that starts answering again
        // must lose its feed-list flag, via the existing resetErrorCount on the success path.
        val (driver, db) = inMemoryDb()
        try {
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })
            repo.subscribeFeed("https://ex.com/feed")
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()

            val goneRepo = newRepo(db, driver, fetcherWith { respond("", HttpStatusCode.Gone) })
            assertIs<Result.Err>(goneRepo.refreshFeed(db.feedsQueries.getById(feed.id).executeAsOne()))
            assertEquals(FEED_ERROR_REASON_GONE, db.fetchStateOf(feed.id)?.last_error)

            val backRepo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })
            assertIs<Result.Ok<Int>>(backRepo.refreshFeed(db.feedsQueries.getById(feed.id).executeAsOne()))

            assertNull(db.fetchStateOf(feed.id)?.last_error)
        } finally {
            driver.close()
        }
    }

    @Test
    fun refreshFeedOtherErrorIncrementsErrorCount(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)
            repo.subscribeFeed("https://ex.com/feed")
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()

            val errorFetcher = fetcherWith { respond("", HttpStatusCode.InternalServerError) }
            val errorRepo = newRepo(db, driver, errorFetcher)

            val result = errorRepo.refreshFeed(db.feedsQueries.getById(feed.id).executeAsOne())

            assertIs<Result.Err>(result)
            val after = db.feedsQueries.getById(feed.id).executeAsOne()
            assertEquals(1, (db.fetchStateOf(after.id)?.error_count ?: 0L))
            assertNotNull(db.fetchStateOf(after.id)?.last_error)
        } finally {
            driver.close()
        }
    }

    /**
     * The fetch state is device-local (`feed_fetch_state`): a failed refresh, a 410 and the recovery
     * after them show through [FeedRepository.watchFetchProblems], and none of them touches the feed
     * row — its sync stamp (`updated_at`) stays where the subscribe left it.
     */
    @Test
    fun fetchProblemsComeFromTheDeviceLocalFetchStateAndNeverTouchTheFeedRow(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) }, clock = Clock { 1000L })
                .subscribeFeed("https://ex.com/feed")
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
            val repoOf = { status: HttpStatusCode, body: String ->
                newRepo(db, driver, fetcherWith { respond(body, status) }, clock = Clock { 5000L })
            }
            assertEquals(emptyMap(), repoOf(HttpStatusCode.OK, RSS).watchFetchProblems().first())

            val failing = repoOf(HttpStatusCode.InternalServerError, "")
            failing.refreshFeed(db.feedsQueries.getById(feed.id).executeAsOne())
            assertEquals(mapOf(feed.id to FeedFetchProblem.ERROR), failing.watchFetchProblems().first())

            val gone = repoOf(HttpStatusCode.Gone, "")
            gone.refreshFeed(db.feedsQueries.getById(feed.id).executeAsOne())
            // The Gone marker wins over the error count the earlier failure left.
            assertEquals(mapOf(feed.id to FeedFetchProblem.GONE), gone.watchFetchProblems().first())
            assertEquals(1000L, db.feedsQueries.getById(feed.id).executeAsOne().updated_at)

            val ok = repoOf(HttpStatusCode.OK, RSS)
            ok.refreshFeed(db.feedsQueries.getById(feed.id).executeAsOne())
            assertEquals(emptyMap(), ok.watchFetchProblems().first())
            val state = assertNotNull(db.fetchStateOf(feed.id))
            assertEquals(0L, state.error_count)
            assertNull(state.last_error)
        } finally {
            driver.close()
        }
    }

    /**
     * A refresh works from a snapshot, and a sync merge can move the feed onto another url while its fetch
     * is out. The response's validators describe the url it was fetched from, which the row no longer
     * holds, so none are stored: the next fetch is unconditional rather than a conditional request that a
     * 304 from the new url could answer for content this device never fetched there.
     */
    @Test
    fun aRefreshStoresNoValidatorsForAUrlTheFeedLeftWhileItsFetchWasOut(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1", now = 100L, url = "https://ex.com/feed")
            val snapshot = db.feedsQueries.getById("f1").executeAsOne()
            val repo = newRepo(db, driver, fetcherWith {
                // The merge lands while the response is on its way back.
                db.feedsQueries.updateUrl("https://ex.com/moved", 200L, "f1")
                respond(RSS, HttpStatusCode.OK, headersOf(HttpHeaders.ETag, "old-url-etag"))
            })

            repo.refreshFeed(snapshot)

            assertEquals("https://ex.com/moved", db.feedsQueries.getById("f1").executeAsOne().url)
            assertNull(db.fetchStateOf("f1")?.etag)
        } finally {
            driver.close()
        }
    }

    /**
     * A same-host permanent redirect onto another feed's url merges the two onto the smaller id. The
     * validators of the response that followed the redirect belong to the target url the canonical feed
     * now holds, so they land on its row, which the merge has left, and not on the one it dropped.
     */
    @Test
    fun aRedirectMergeStoresTheTargetsValidatorsOnTheCanonicalFeed(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f-p", now = 100, url = "https://ex.com/new")
            db.insertFeed("f-q", now = 100, url = "https://ex.com/old")
            db.putValidators("f-p", "p-etag", null)
            val repo = newRepo(db, driver, fetcherWith { request ->
                if (request.url.toString() == "https://ex.com/old") {
                    respond("", HttpStatusCode.MovedPermanently, headersOf(HttpHeaders.Location, "https://ex.com/new"))
                } else {
                    respond(RSS, HttpStatusCode.OK, headersOf(HttpHeaders.ETag, "new-url-etag"))
                }
            })

            assertIs<Result.Ok<Int>>(repo.refreshFeed(db.feedsQueries.getById("f-q").executeAsOne()))

            assertEquals(listOf("f-p|https://ex.com/new"), driver.rows("SELECT id, url FROM feeds"))
            assertEquals("new-url-etag", db.fetchStateOf("f-p")?.etag)
            assertNull(db.fetchStateOf("f-q"))
        } finally {
            driver.close()
        }
    }

    /**
     * A feed identity merge that commits between a subscription's write and its final read moves the new
     * row onto the canonical id and deletes it. The subscription succeeded, so the caller is handed the
     * feed it became instead of an exception from reading the id that is gone.
     */
    @Test
    fun aSubscriptionWhoseFeedAMergeMovedBeforeTheFinalReadReturnsTheFeedItBecame(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val url = "https://ex.com/feed"
            val written = IdGenerator.feedId(url)
            // Sorts before every generated id, so it is the canonical one.
            db.insertFeed("!holder", now = 100L, url = "https://other.example/feed")
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) }, syncScheduler = SyncScheduler {
                // Called once the subscription has committed, right before its final read.
                db.transaction { FeedIdentitySql.mergeLocally(driver, written, "!holder") }
            })

            val outcome = repo.writePrefetchedSubscription(repo.prefetchSubscription(url))

            assertEquals("!holder", assertIs<Result.Ok<*>>(outcome.result).value.let { (it as works.merc.keryx.app.data.local.db.Feeds).id })
            assertNull(db.feedsQueries.getById(written).executeAsOneOrNull(), "the id the subscription wrote is gone")
        } finally {
            driver.close()
        }
    }

    /** A feed with no fetch state yet (one a sync merge brought in) fetches without validators. */
    @Test
    fun aFeedWithoutFetchStateIsFetchedUnconditionally(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1", url = "https://ex.com/feed")
            val sent = mutableListOf<String?>()
            val repo = newRepo(db, driver, fetcherWith { request ->
                sent += request.headers[HttpHeaders.IfNoneMatch]
                respond(RSS, HttpStatusCode.OK, headersOf(HttpHeaders.ETag, "e1"))
            })

            repo.refreshFeed(db.feedsQueries.getById("f1").executeAsOne())
            repo.refreshFeed(db.feedsQueries.getById("f1").executeAsOne())

            assertEquals(listOf(null, "e1"), sent)
            assertEquals("e1", db.fetchStateOf("f1")?.etag)
        } finally {
            driver.close()
        }
    }

    /**
     * A refresh whose snapshot is stale — a sync merge stored the very content it fetches in between —
     * writes no content: `feeds.updated_at` is not captured, so moving it alone would leave this device
     * with a content stamp no other device has.
     */
    @Test
    fun aRefreshFromAStaleSnapshotDoesNotMoveTheContentStampAlone(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1", now = 500L, url = "https://ex.com/feed")
            val snapshot = db.feedsQueries.getById("f1").executeAsOne()
            // What RSS carries (site https://ex.com, title "Feed", no description), stored meanwhile.
            db.feedsQueries.updateContent("https://ex.com", "Feed", null, 700L, "f1")
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) }, clock = Clock { 2000L })

            repo.refreshFeed(snapshot)

            val row = db.feedsQueries.getById("f1").executeAsOne()
            assertEquals("Feed", row.title)
            assertEquals(700L, row.updated_at)
        } finally {
            driver.close()
        }
    }

    /** `updateContent` writes, and stamps, only a change; the same values leave the row alone. */
    @Test
    fun updateContentWritesOnlyAChange(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1", now = 500L)
            db.feedsQueries.updateContent(null, "Feed f1", null, 700L, "f1")
            assertEquals(500L, db.feedsQueries.getById("f1").executeAsOne().updated_at)
            db.feedsQueries.updateContent(null, "Feed f1", "New description", 800L, "f1")
            val row = db.feedsQueries.getById("f1").executeAsOne()
            assertEquals("New description", row.description)
            assertEquals(800L, row.updated_at)
        } finally {
            driver.close()
        }
    }

    @Test
    fun refreshFeedTimeoutIsAlsoCountedAsAnError(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)
            repo.subscribeFeed("https://ex.com/feed")
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()

            val timeoutClient = HttpClient(MockEngine { throw io.ktor.client.plugins.HttpRequestTimeoutException(it) }) {
                followRedirects = false
                expectSuccess = false
                install(HttpTimeout)
            }
            val timeoutFetcher = FeedFetcher(timeoutClient)
            val timeoutRepo = newRepo(db, driver, timeoutFetcher)

            val result = timeoutRepo.refreshFeed(db.feedsQueries.getById(feed.id).executeAsOne())

            assertIs<Result.Err>(result)
            assertIs<FeedTimeoutException>(result.exception)
            val after = db.feedsQueries.getById(feed.id).executeAsOne()
            assertEquals(1, (db.fetchStateOf(after.id)?.error_count ?: 0L))
        } finally {
            driver.close()
        }
    }

    @Test
    fun refreshFeedRedirectUpdatesUrlAndNotifies(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)
            repo.subscribeFeed("https://ex.com/old")
            val feed = db.feedsQueries.getByUrl("https://ex.com/old").executeAsOne()

            val redirectFetcher = fetcherWith { request ->
                if (request.url.toString().endsWith("/old")) {
                    respond("", HttpStatusCode.MovedPermanently, headersOf(HttpHeaders.Location, "https://ex.com/new"))
                } else {
                    respond(RSS, HttpStatusCode.OK)
                }
            }
            val notificationCenter = NotificationCenter()
            val redirectRepo = newRepo(db, driver, redirectFetcher, notificationCenter = notificationCenter)

            val result = redirectRepo.refreshFeed(db.feedsQueries.getById(feed.id).executeAsOne())

            assertIs<Result.Ok<Int>>(result)
            val updated = db.feedsQueries.getById(feed.id).executeAsOne()
            assertEquals("https://ex.com/new", updated.url)
            val notifications = notificationCenter.items.value
            assertEquals(1, notifications.size)
            assertIs<NotificationText.FeedUrlChanged>(notifications.single().text)
            assertEquals(AppNotificationAction.ShowFeedDetail(feed.id), notifications.single().action)
        } finally {
            driver.close()
        }
    }

    @Test
    fun refreshAllAggregatesPerFeedResults(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)
            repo.subscribeFeed("https://ex.com/feed1")
            repo.subscribeFeed("https://ex.com/feed2")

            val mixedFetcher = fetcherWith { request ->
                if (request.url.toString().endsWith("/feed1")) {
                    respond(RSS, HttpStatusCode.OK)
                } else {
                    respond("", HttpStatusCode.Gone)
                }
            }
            val mixedRepo = newRepo(db, driver, mixedFetcher)

            val results = mixedRepo.refreshAll()

            assertEquals(2, results.size)
            val byUrl = results.entries.associate { (id, r) -> db.feedsQueries.getById(id).executeAsOne().url to r }
            assertIs<Result.Ok<Int>>(byUrl.getValue("https://ex.com/feed1"))
            assertIs<Result.Err>(byUrl.getValue("https://ex.com/feed2"))
        } finally {
            driver.close()
        }
    }

    @Test
    fun refreshFeedsFetchesOnlyTheGivenFeeds(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val setupRepo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })
            for (i in 1..3) setupRepo.subscribeFeed("https://ex.com/feed$i")
            val byUrl = db.feedsQueries.watchAll().executeAsList().associateBy { it.url }

            val requested = java.util.Collections.synchronizedList(mutableListOf<String>())
            val repo = newRepo(db, driver, fetcherWith { request ->
                requested += request.url.toString()
                respond(RSS, HttpStatusCode.OK)
            })

            val targets = listOf(byUrl.getValue("https://ex.com/feed1"), byUrl.getValue("https://ex.com/feed3"))
            val results = repo.refreshFeeds(targets)

            assertEquals(targets.map { it.id }.toSet(), results.keys)
            assertTrue(results.values.all { it is Result.Ok }, "targeted feeds should refresh Ok: $results")
            assertEquals(setOf("https://ex.com/feed1", "https://ex.com/feed3"), requested.toSet())
        } finally {
            driver.close()
        }
    }

    @Test
    fun refreshFeedsWithAnEmptyListFetchesNothing(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val setupRepo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })
            setupRepo.subscribeFeed("https://ex.com/feed1")

            val requested = java.util.Collections.synchronizedList(mutableListOf<String>())
            val repo = newRepo(db, driver, fetcherWith { request ->
                requested += request.url.toString()
                respond(RSS, HttpStatusCode.OK)
            })

            val results = repo.refreshFeeds(emptyList())

            assertTrue(results.isEmpty(), "nothing should be refreshed: $results")
            assertTrue(requested.isEmpty(), "no request expected: $requested")
        } finally {
            driver.close()
        }
    }

    @Test
    fun feedsCoveredByAllAndStarredIsEverySubscribedFeed() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1", sortOrder = 0)
            db.insertFeed("f2", sortOrder = 1)
            db.insertFeed("gone", deletedAt = 5L)
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })

            assertEquals(listOf("f1", "f2"), repo.feedsCoveredBy(ArticleFilter.All).map { it.id })
            assertEquals(listOf("f1", "f2"), repo.feedsCoveredBy(ArticleFilter.Starred).map { it.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun feedsCoveredByNarrowsToTheSelectedFeedFolderOrTag() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFolder("d1", "Folder")
            db.insertFeed("f1", folderId = "d1", sortOrder = 0)
            db.insertFeed("f2", folderId = "d1", sortOrder = 1)
            db.insertFeed("f3", sortOrder = 2)
            db.insertTag("t1", "Tag 1")
            db.insertTag("t2", "Tag 2")
            db.insertFeedTag("f1", "t1")
            db.insertFeedTag("f3", "t1")
            db.insertFeedTag("f2", "t2")
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })

            assertEquals(listOf("f2"), repo.feedsCoveredBy(ArticleFilter.Feed("f2")).map { it.id })
            assertEquals(listOf("f1", "f2"), repo.feedsCoveredBy(ArticleFilter.Folder("d1")).map { it.id })
            assertEquals(listOf("f1", "f3"), repo.feedsCoveredBy(ArticleFilter.Tag("t1")).map { it.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun feedsCoveredByIsEmptyWhenTheSelectionCoversNoSubscribedFeed() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFolder("d1", "Folder")
            db.insertFolder("d2", "Empty folder")
            db.insertFeed("live", sortOrder = 0)
            // Unsubscribed but still filed in d1 and tagged t1: must not count for either.
            db.insertFeed("gone", folderId = "d1", deletedAt = 5L)
            db.insertTag("t1", "Tag 1")
            db.insertTag("t2", "Tag 2")
            db.insertFeedTag("gone", "t1")
            // Detached tag link: t2 no longer covers "live".
            db.insertFeedTag("live", "t2", deletedAt = 5L)
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })

            assertEquals(emptyList(), repo.feedsCoveredBy(ArticleFilter.Feed("gone")))
            assertEquals(emptyList(), repo.feedsCoveredBy(ArticleFilter.Feed("no-such-feed")))
            assertEquals(emptyList(), repo.feedsCoveredBy(ArticleFilter.Folder("d1")))
            assertEquals(emptyList(), repo.feedsCoveredBy(ArticleFilter.Folder("d2")))
            assertEquals(emptyList(), repo.feedsCoveredBy(ArticleFilter.Tag("t1")))
            assertEquals(emptyList(), repo.feedsCoveredBy(ArticleFilter.Tag("t2")))
        } finally {
            driver.close()
        }
    }

    @Test
    fun refreshAllFetchesFeedsConcurrentlyAndAppliesEveryWrite(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val n = 6 // stays within the internal fetch-concurrency bound so all can overlap
            val setupRepo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })
            for (i in 1..n) setupRepo.subscribeFeed("https://ex.com/feed$i")

            // Each fetch records how many were in flight simultaneously (proving phase 1 runs
            // concurrently, not sequentially) and returns a NEW article (g2) for its feed.
            val inFlight = java.util.concurrent.atomic.AtomicInteger(0)
            val maxInFlight = java.util.concurrent.atomic.AtomicInteger(0)
            val concurrentFetcher = fetcherWith {
                val cur = inFlight.incrementAndGet()
                maxInFlight.getAndUpdate { m -> if (cur > m) cur else m }
                delay(30) // hold the fetch open so sibling fetches overlap
                inFlight.decrementAndGet()
                respond(RSS_WITH_NEW_SEARCHABLE_ARTICLE, HttpStatusCode.OK)
            }
            val repo = newRepo(db, driver, concurrentFetcher)

            val results = withTimeout(10_000) { repo.refreshAll() }

            assertEquals(n, results.size)
            assertTrue(results.values.all { it is Result.Ok }, "all feeds should refresh Ok: $results")
            assertTrue(maxInFlight.get() >= 2, "fetches did not overlap; max in-flight=${maxInFlight.get()}")
            // Every feed's serially-applied write landed: each feed now holds its 2nd article (g2) too,
            // so nothing was lost when the concurrent fetches funneled into the sequential write phase.
            assertEquals(2 * n, db.articlesQueries.watchAll().executeAsList().size)
        } finally {
            driver.close()
        }
    }

    @Test
    fun refreshAllAppliesFeedsThatHaveFetchedWhileASlowerFeedIsStillFetching(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val setupRepo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })
            setupRepo.subscribeFeed("https://ex.com/slow")
            setupRepo.subscribeFeed("https://ex.com/fast")
            val slowFeedId = db.feedsQueries.getByUrl("https://ex.com/slow").executeAsOne().id
            val fastFeedId = db.feedsQueries.getByUrl("https://ex.com/fast").executeAsOne().id
            val releaseSlow = kotlinx.coroutines.CompletableDeferred<Unit>()
            val repo = newRepo(db, driver, fetcherWith { request ->
                if (request.url.encodedPath == "/slow") releaseSlow.await()
                respond(RSS_WITH_NEW_SEARCHABLE_ARTICLE, HttpStatusCode.OK)
            })
            fun articleCount(feedId: String) = db.articlesQueries.watchByFeed(feedId).executeAsList().size

            val refresh = async(Dispatchers.Default) { repo.refreshAll() }
            // The fast feed's new article lands while the slow feed's fetch is still held open —
            // the refresh does not wait for every fetch before writing anything.
            withTimeout(5_000) { while (articleCount(fastFeedId) < 2) delay(10) }
            assertEquals(1, articleCount(slowFeedId))
            assertFalse(refresh.isCompleted)

            releaseSlow.complete(Unit)
            val results = withTimeout(5_000) { refresh.await() }

            assertEquals(2, articleCount(slowFeedId))
            assertTrue(results.values.all { it is Result.Ok }, "both feeds should refresh Ok: $results")
        } finally {
            driver.close()
        }
    }

    @Test
    fun refreshAllResultKeepsTheFeedListOrderWhateverOrderTheFetchesFinishIn(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val setupRepo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })
            for (i in 1..4) setupRepo.subscribeFeed("https://ex.com/feed$i")
            val feedList = setupRepo.feedsCoveredBy(ArticleFilter.All)
            // Earlier feeds in the list finish later, so completion order is the reverse of it.
            val repo = newRepo(db, driver, fetcherWith { request ->
                val index = request.url.encodedPath.removePrefix("/feed").toInt()
                delay((5 - index) * 40L)
                respond(RSS, HttpStatusCode.OK)
            })

            val results = withTimeout(10_000) { repo.refreshFeeds(feedList) }

            assertEquals(feedList.map { it.id }, results.keys.toList())
        } finally {
            driver.close()
        }
    }

    /** A [FaviconResolver] answering every request through [handler] (production client config). */
    private fun faviconResolverWith(handler: MockRequestHandler): FaviconResolver =
        FaviconResolver(
            HttpClient(MockEngine(handler)) {
                followRedirects = false
                expectSuccess = false
                install(HttpTimeout)
            },
        )

    /** Subscribes one feed with no favicon (the subscribe-time lookup finds none) and returns its id. */
    private suspend fun subscribeWithoutFavicon(
        db: works.merc.keryx.app.data.local.db.KeryxDatabase,
        driver: app.cash.sqldelight.db.SqlDriver,
        url: String = "https://ex.com/feed",
    ): String {
        newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) }).subscribeFeed(url)
        val feed = db.feedsQueries.getByUrl(url).executeAsOne()
        assertEquals(null, feed.favicon_url)
        return feed.id
    }

    @Test
    fun refreshAppliesTheFeedsArticlesBeforeItsFaviconLookupFinishesThenStoresTheFavicon(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val feedId = subscribeWithoutFavicon(db, driver)
            val releaseFavicon = kotlinx.coroutines.CompletableDeferred<Unit>()
            val synced = java.util.concurrent.atomic.AtomicInteger(0)
            val repo = newRepo(
                db, driver,
                fetcherWith { respond(RSS_WITH_NEW_SEARCHABLE_ARTICLE, HttpStatusCode.OK) },
                faviconResolver = faviconResolverWith { request ->
                    releaseFavicon.await()
                    if (request.url.encodedPath == "/favicon.ico") respond("", HttpStatusCode.OK) else respond("", HttpStatusCode.NotFound)
                },
                syncScheduler = SyncScheduler { synced.incrementAndGet() },
            )

            val refresh = async(Dispatchers.Default) { repo.refreshAll() }
            withTimeout(5_000) { while (db.articlesQueries.watchByFeed(feedId).executeAsList().size < 2) delay(10) }
            assertEquals(null, db.feedsQueries.getById(feedId).executeAsOne().favicon_url)
            val syncsBeforeFavicon = synced.get()

            releaseFavicon.complete(Unit)
            withTimeout(5_000) { refresh.await() }

            assertEquals("https://ex.com/favicon.ico", db.feedsQueries.getById(feedId).executeAsOne().favicon_url)
            // A favicon is a synced column, so storing it asks for a sync of its own.
            assertTrue(synced.get() > syncsBeforeFavicon)
        } finally {
            driver.close()
        }
    }

    @Test
    fun refreshDoesNotLookAMissingFaviconUpAgainWithinTheRetryInterval(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            subscribeWithoutFavicon(db, driver)
            val faviconRequests = java.util.concurrent.atomic.AtomicInteger(0)
            val now = java.util.concurrent.atomic.AtomicLong(1_000L)
            val repo = newRepo(
                db, driver,
                fetcherWith { respond(RSS, HttpStatusCode.OK) },
                faviconResolver = faviconResolverWith {
                    faviconRequests.incrementAndGet()
                    respond("", HttpStatusCode.NotFound)
                },
                clock = Clock { now.get() },
            )

            repo.refreshAll()
            val afterFirst = faviconRequests.get()
            assertTrue(afterFirst > 0, "the first refresh must look the favicon up")

            now.addAndGet(works.merc.keryx.app.core.FAVICON_RETRY_INTERVAL_MS - 1)
            repo.refreshAll()
            assertEquals(afterFirst, faviconRequests.get(), "no new lookup within the retry interval")

            now.addAndGet(1)
            repo.refreshAll()
            assertTrue(faviconRequests.get() > afterFirst, "looked up again once the interval has passed")
        } finally {
            driver.close()
        }
    }

    /**
     * The favicon write is best-effort — a failure is logged and the refresh carries on — but it
     * does not give up on the favicon: nothing records a miss for a lookup that found one, so the
     * next refresh looks it up and stores it.
     */
    @Test
    fun aFaviconWriteThatFailsIsRetriedOnTheNextRefresh(): Unit = runBlocking {
        val (rawDriver, _) = inMemoryDb()
        val driver = FailFirstFaviconWriteDriver(rawDriver)
        val db = works.merc.keryx.app.data.local.db.KeryxDatabase(driver)
        try {
            val feedId = subscribeWithoutFavicon(db, driver)
            val repo = newRepo(
                db, driver,
                fetcherWith { respond(RSS, HttpStatusCode.OK) },
                faviconResolver = faviconResolverWith { request ->
                    if (request.url.encodedPath == "/favicon.ico") respond("", HttpStatusCode.OK) else respond("", HttpStatusCode.NotFound)
                },
            )

            val first = repo.refreshAll()

            assertTrue(driver.failed, "the first favicon write must have been attempted and failed")
            assertTrue(first.values.all { it is Result.Ok }, "a failed favicon write must not fail the refresh: $first")
            assertEquals(null, db.feedsQueries.getById(feedId).executeAsOne().favicon_url)

            repo.refreshAll()

            assertEquals("https://ex.com/favicon.ico", db.feedsQueries.getById(feedId).executeAsOne().favicon_url)
        } finally {
            driver.close()
        }
    }

    /**
     * Android starts a new process for most background refreshes, so a miss held only by the
     * repository instance would not stop the next one probing the site again: the record is the
     * store's, and a repository built over the same store (a new process reads the same settings)
     * leaves the feed alone.
     */
    @Test
    fun aMissIsHonouredByARepositoryBuiltOverTheSameStore(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            subscribeWithoutFavicon(db, driver)
            val store = InMemoryFaviconMissStore()
            val faviconRequests = java.util.concurrent.atomic.AtomicInteger(0)
            fun repo() = FeedRepository(
                db, fetcherWith { respond(RSS, HttpStatusCode.OK) },
                faviconResolverWith { faviconRequests.incrementAndGet(); respond("", HttpStatusCode.NotFound) },
                ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1000L }, Dispatchers.Unconfined),
                ftsManagerIndexed(driver), SyncScheduler {}, NotificationCenter(), Clock { 1000L }, Dispatchers.Unconfined,
                faviconMisses = store,
                driver = driver,
            )

            repo().refreshAll()
            val afterFirstProcess = faviconRequests.get()
            assertTrue(afterFirstProcess > 0, "the first refresh must look the favicon up")

            repo().refreshAll()

            assertEquals(afterFirstProcess, faviconRequests.get(), "the second repository must not probe the site again")
        } finally {
            driver.close()
        }
    }

    /**
     * A feed row the feed list rendered before a merge moved the feed onto another id still carries the
     * old id; its Refresh fetches the feed it became rather than nothing.
     */
    @Test
    fun refreshFeedByIdOfAMergedAwayIdRefreshesTheFeedItBecame(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("fa", url = "https://ex.com/a")
            db.insertFeed("fb", url = "https://ex.com/b")
            db.transaction { FeedIdentitySql.mergeLocally(driver, "fb", "fa") }
            assertNull(db.feedsQueries.getById("fb").executeAsOneOrNull(), "precondition: fb was merged into fa")
            val fetched = java.util.concurrent.CopyOnWriteArrayList<String>()
            val repo = newRepo(db, driver, fetcherWith { request -> fetched += request.url.toString(); respond(RSS, HttpStatusCode.OK) })

            assertEquals("fa", repo.resolveFeedId("fb"))
            assertIs<Result.Ok<Int>>(repo.refreshFeedById("fb"))

            // One fetch, of the merged feed's own URL (whichever of the two its merge kept).
            assertEquals(listOf(db.feedsQueries.getById("fa").executeAsOne().url), fetched.toList())
        } finally {
            driver.close()
        }
    }

    /**
     * A refresh whose feed a merge moved onto another id after the refresh's snapshot (a sync merge
     * committing during the fetch) counts its articles against the feed it became: an article that feed
     * already holds is not new, though no row is left under the snapshot's id.
     */
    @Test
    fun aRefreshOfAFeedAMergeMovedCountsNoStoredArticleAsNew(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("fa", url = "https://ex.com/a")
            db.insertFeed("fb", url = "https://ex.com/b")
            db.articlesQueries.insertIfAbsent(
                IdGenerator.articleId("fb", "g1"), "fb", "g1", "https://ex.com/1", "Post", null, null,
                null, null, null, 0L, null, 0L, null, 0L, "", 0L, 0L,
            )
            val snapshot = db.feedsQueries.getById("fb").executeAsOne()
            db.transaction { FeedIdentitySql.mergeLocally(driver, "fb", "fa") }
            assertNull(db.feedsQueries.getById("fb").executeAsOneOrNull(), "precondition: fb was merged into fa")
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })

            val result = repo.refreshFeed(snapshot)

            assertEquals(0, assertIs<Result.Ok<Int>>(result).value)
            assertEquals(listOf("g1"), db.articlesQueries.getGuidsByFeed("fa").executeAsList())
        } finally {
            driver.close()
        }
    }

    /**
     * A refresh whose feed was unsubscribed after the refresh's snapshot (during the fetch) announces no
     * new articles: the feed is no longer one the user follows.
     */
    @Test
    fun aRefreshOfAFeedUnsubscribedDuringItsFetchCountsNoArticleAsNew(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1", url = "https://ex.com/feed")
            val snapshot = db.feedsQueries.getById("f1").executeAsOne()
            db.feedsQueries.softDelete(500L, 500L, 500L, "f1")
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })

            val result = repo.refreshFeed(snapshot)

            assertEquals(0, assertIs<Result.Ok<Int>>(result).value)
        } finally {
            driver.close()
        }
    }

    /** The guard `refreshFeed(feedId)` relies on: no fetch for a feed that is gone or was never there. */
    @Test
    fun refreshFeedByIdOfAnUnsubscribedOrUnknownFeedReturnsNullWithoutFetching(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("gone", deletedAt = 5L)
            val fetches = java.util.concurrent.atomic.AtomicInteger(0)
            val repo = newRepo(db, driver, fetcherWith { fetches.incrementAndGet(); respond(RSS, HttpStatusCode.OK) })

            assertNull(repo.refreshFeedById("gone"))
            assertNull(repo.refreshFeedById("missing"))

            assertEquals(0, fetches.get())
        } finally {
            driver.close()
        }
    }

    @Test
    fun aFaviconResolvedAfterTheFeedWasUnsubscribedIsNotWritten(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val feedId = subscribeWithoutFavicon(db, driver)
            val lookupStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
            val releaseFavicon = kotlinx.coroutines.CompletableDeferred<Unit>()
            val repo = newRepo(
                db, driver,
                fetcherWith { respond(RSS, HttpStatusCode.OK) },
                faviconResolver = faviconResolverWith {
                    lookupStarted.complete(Unit)
                    releaseFavicon.await()
                    respond("", HttpStatusCode.OK)
                },
            )

            val refresh = async(Dispatchers.Default) { repo.refreshAll() }
            withTimeout(5_000) { lookupStarted.await() }
            repo.unsubscribeFeed(feedId)
            val updatedAtAfterUnsubscribe = db.feedsQueries.getById(feedId).executeAsOne().updated_at
            releaseFavicon.complete(Unit)
            withTimeout(5_000) { refresh.await() }

            val feed = db.feedsQueries.getById(feedId).executeAsOne()
            assertEquals(null, feed.favicon_url)
            assertEquals(updatedAtAfterUnsubscribe, feed.updated_at)
        } finally {
            driver.close()
        }
    }

    @Test
    fun aCancelledFaviconLookupIsNotRememberedAsMissing(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val feedId = subscribeWithoutFavicon(db, driver)
            val lookupStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
            val hang = kotlinx.coroutines.CompletableDeferred<Unit>()
            val cancelledRepo = newRepo(
                db, driver,
                fetcherWith { respond(RSS, HttpStatusCode.OK) },
                faviconResolver = faviconResolverWith {
                    lookupStarted.complete(Unit)
                    hang.await()
                    respond("", HttpStatusCode.OK)
                },
            )
            val refresh = launch(Dispatchers.Default) { cancelledRepo.refreshAll() }
            withTimeout(5_000) { lookupStarted.await() }
            refresh.cancelAndJoin()

            // The same repository (same in-memory miss record) looks the favicon up on the next
            // refresh, because the abandoned lookup never concluded that there was none.
            hang.complete(Unit)
            cancelledRepo.refreshAll()

            assertEquals("https://ex.com/favicon.ico", db.feedsQueries.getById(feedId).executeAsOne().favicon_url)
        } finally {
            driver.close()
        }
    }

    /**
     * Two subscribed feeds: one answering at once and one that waits for [slowGate], so the first is
     * always applied first and the test decides when — or whether — the second arrives.
     */
    private suspend fun twoFeedsOneSlow(
        driver: FaultInjectingDriver,
        slowGate: kotlinx.coroutines.CompletableDeferred<Unit>,
    ): Triple<works.merc.keryx.app.data.local.db.KeryxDatabase, FeedRepository, List<Feeds>> {
        val db = works.merc.keryx.app.data.local.db.KeryxDatabase(driver)
        val setup = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })
        setup.subscribeFeed("https://ex.com/ok")
        setup.subscribeFeed("https://ex.com/slow")
        val repo = newRepo(db, driver, fetcherWith { request ->
            if (request.url.encodedPath == "/slow") slowGate.await()
            respond(RSS_WITH_NEW_SEARCHABLE_ARTICLE, HttpStatusCode.OK)
        })
        return Triple(db, repo, repo.feedsCoveredBy(ArticleFilter.All).sortedBy { it.url })
    }

    /** Waits until the feed's refreshed articles (the two the refresh feed carries) are in the DB. */
    private suspend fun awaitApplied(db: works.merc.keryx.app.data.local.db.KeryxDatabase, feedId: String) {
        withTimeout(5_000) {
            while (db.articlesQueries.watchByFeed(feedId).executeAsList().size < 2) delay(5)
        }
    }

    private fun searchHits(db: works.merc.keryx.app.data.local.db.KeryxDatabase, driver: app.cash.sqldelight.db.SqlDriver) =
        runBlocking {
            ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1000L }, Dispatchers.Unconfined)
                .search("Serialization", ArticleFilter.All).map { it.article.feed_id }
        }

    /**
     * An apply that fails part-way leaves the feeds applied before it committed and propagates the
     * failure — but those feeds' new articles are indexed first, rather than staying out of search
     * until some later refresh.
     */
    @Test
    fun refreshFeedsIndexesTheFeedsAppliedBeforeAnApplyFailureThenRethrows(): Unit = runBlocking {
        val (rawDriver, _) = inMemoryDb()
        val driver = FaultInjectingDriver(rawDriver)
        try {
            val slowGate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val (db, repo, feedList) = twoFeedsOneSlow(driver, slowGate)
            val okFeed = feedList.single { it.url.endsWith("/ok") }
            // The ok feed's apply writes two articles (g1, g2); the third insert is the slow feed's.
            driver.failingInsert = 3

            val refresh = async(Dispatchers.Default) { runCatching { repo.refreshFeeds(feedList) }.exceptionOrNull() }
            awaitApplied(db, okFeed.id)
            slowGate.complete(Unit)
            val failure = withTimeout(5_000) { refresh.await() }

            assertEquals("simulated article write failure", failure?.message)
            assertEquals(listOf(okFeed.id), searchHits(db, driver), "the feed applied before the failure is searchable")
        } finally {
            driver.close()
        }
    }

    /** The index catch-up failing as well must not hide the failure that started it. */
    @Test
    fun refreshFeedsKeepsTheApplyFailureAndAttachesAnIndexFailureToIt(): Unit = runBlocking {
        val (rawDriver, _) = inMemoryDb()
        val driver = FaultInjectingDriver(rawDriver)
        try {
            val slowGate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val (db, repo, feedList) = twoFeedsOneSlow(driver, slowGate)
            driver.failingInsert = 3
            driver.failIndexing = true

            val refresh = async(Dispatchers.Default) { runCatching { repo.refreshFeeds(feedList) }.exceptionOrNull() }
            awaitApplied(db, feedList.single { it.url.endsWith("/ok") }.id)
            slowGate.complete(Unit)
            val failure = withTimeout(5_000) { refresh.await() }

            assertEquals("simulated article write failure", failure?.message)
            assertEquals(listOf("simulated index failure"), failure?.suppressed?.map { it.message })
        } finally {
            driver.close()
        }
    }

    /** A refresh that is abandoned is not worth an O(articles) index scan on the way out. */
    @Test
    fun aCancelledRefreshFeedsDoesNotIndexOnTheWayOut(): Unit = runBlocking {
        val (rawDriver, _) = inMemoryDb()
        val driver = FaultInjectingDriver(rawDriver)
        try {
            // The slow feed's gate is never opened: it is still fetching when the refresh is cancelled.
            val (db, repo, feedList) = twoFeedsOneSlow(driver, kotlinx.coroutines.CompletableDeferred())
            val indexRunsBefore = driver.ftsInserts

            val refresh = launch(Dispatchers.Default) { repo.refreshFeeds(feedList) }
            awaitApplied(db, feedList.single { it.url.endsWith("/ok") }.id)
            refresh.cancelAndJoin()

            assertTrue(refresh.isCancelled)
            assertEquals(indexRunsBefore, driver.ftsInserts, "an abandoned refresh must not run the index scan")
        } finally {
            driver.close()
        }
    }

    @Test
    fun refreshAllDoesNotRevertConcurrentUnsubscribe(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val url = "https://ex.com/feed"
            newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) }).subscribeFeed(url)
            val id = db.feedsQueries.getByUrl(url).executeAsOne().id

            // Simulate the user unsubscribing this feed *during* refreshAll's concurrent fetch phase,
            // before any DB write is applied. Deterministic: phase 1 (all fetches) fully completes
            // before phase 2 (serial applies) begins, so the soft-delete is already committed when
            // applyFetch runs against the pre-unsubscribe snapshot.
            val fetcher = fetcherWith {
                db.feedsQueries.softDelete(1L, 1L, 1L, id)
                respond(RSS_WITH_NEW_SEARCHABLE_ARTICLE, HttpStatusCode.OK)
            }
            val results = newRepo(db, driver, fetcher).refreshAll()
            assertIs<Result.Ok<Int>>(results.getValue(id))

            // The refresh must not resurrect the just-unsubscribed feed.
            assertNotNull(db.feedsQueries.getById(id).executeAsOneOrNull()?.deleted_at)
        } finally {
            driver.close()
        }
    }

    @Test
    fun refreshAllDoesNotRevertConcurrentReorder(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val url = "https://ex.com/feed"
            newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) }).subscribeFeed(url)
            val id = db.feedsQueries.getByUrl(url).executeAsOne().id

            // Simulate the user reordering this feed during the concurrent fetch phase (see above).
            val fetcher = fetcherWith {
                db.feedsQueries.updateSortOrder(99L, 1L, 1L, id)
                respond(RSS_WITH_NEW_SEARCHABLE_ARTICLE, HttpStatusCode.OK)
            }
            val results = newRepo(db, driver, fetcher).refreshAll()
            assertIs<Result.Ok<Int>>(results.getValue(id))

            // The refresh must not revert the concurrent reorder.
            assertEquals(99L, db.feedsQueries.getById(id).executeAsOne().sort_order)
        } finally {
            driver.close()
        }
    }

    /**
     * The feed id is decided from the row re-read under the placement lock, not from a read made
     * before waiting for it: a sync merge can bring in the same URL under another id meanwhile, and
     * upserting the URL's deterministic id then would violate `UNIQUE(url)`.
     */
    @Test
    fun writePrefetchedSubscriptionUsesTheIdOfARowThatAppearedWhileWaitingForTheLock(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val url = "https://ex.com/feed"
            val placement = Mutex()
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) }, feedPlacementMutex = placement)
            val prefetched = repo.prefetchSubscription(url)
            placement.lock()

            val write = async(start = CoroutineStart.UNDISPATCHED) { repo.writePrefetchedSubscription(prefetched) }
            // Another device's subscription of the same URL, under its own id, lands via a merge.
            db.insertFeed("merged-id", url = url)
            placement.unlock()
            val outcome = write.await()

            val stored = assertIs<Result.Ok<Feeds>>(outcome.result).value
            assertEquals("merged-id", stored.id)
            assertEquals(listOf("merged-id"), db.feedsQueries.watchAll().executeAsList().map { it.id })
            assertEquals(
                listOf("merged-id"),
                db.articlesQueries.watchAll().executeAsList().map { it.feed_id }.distinct(),
            )
        } finally {
            driver.close()
        }
    }

    /**
     * A re-import writes what it fetched earlier; a refresh of the same feed that changed the row's
     * feed values after the prefetch read them holds newer values, which the import must not
     * overwrite with its older ones. Its articles are still added.
     */
    @Test
    fun writePrefetchedSubscriptionKeepsFeedValuesWrittenAfterItsFetchStarted(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val url = "https://ex.com/feed"
            var now = 1000L
            val repo = newRepo(
                db, driver,
                fetcherWith { respond(RSS, HttpStatusCode.OK, headersOf(HttpHeaders.ETag, "fetched-etag")) },
                clock = Clock { now },
            )
            db.insertFeed("f1", now = 500L, url = url)
            val prefetched = repo.prefetchSubscription(url) // fetch starts at 1000
            // A refresh of the same feed lands afterwards, with newer values and a failure on record.
            now = 2000L
            db.putValidators("f1", "refreshed-etag", "refreshed-lm")
            db.feedsQueries.updateContent("https://refreshed.site", "Refreshed title", "Refreshed desc", 2000L, "f1")
            db.feed_fetch_stateQueries.incrementErrorCount("f1", "boom")
            now = 3000L
            // (error_count / last_error survive either way: feeds.upsert never updates them on an
            // existing row.)

            repo.writePrefetchedSubscription(prefetched)

            val row = db.feedsQueries.getById("f1").executeAsOne()
            assertEquals("refreshed-etag", db.fetchStateOf(row.id)?.etag)
            assertEquals("refreshed-lm", db.fetchStateOf(row.id)?.last_modified)
            assertEquals("https://refreshed.site", row.site_url)
            assertEquals("Refreshed title", row.title)
            assertEquals("Refreshed desc", row.description)
            assertEquals(1L, (db.fetchStateOf(row.id)?.error_count ?: 0L))
            assertEquals("boom", db.fetchStateOf(row.id)?.last_error)
            assertEquals(listOf("f1"), db.articlesQueries.watchAll().executeAsList().map { it.feed_id })
        } finally {
            driver.close()
        }
    }

    /** A feed whose fetch answers article g1 with [g1Body], plus a second article g2. */
    private fun twoArticleFetcher(g1Body: String) = fetcherWith {
        respond(
            """<?xml version="1.0"?><rss version="2.0" xmlns:content="http://purl.org/rss/1.0/modules/content/"><channel>
<title>Feed</title><link>https://ex.com</link>
<item><title>Post</title><link>https://ex.com/1</link><guid>g1</guid><content:encoded>$g1Body</content:encoded></item>
<item><title>Other</title><link>https://ex.com/2</link><guid>g2</guid><content:encoded>g2 body</content:encoded></item>
</channel></rss>""",
            HttpStatusCode.OK,
            headersOf(HttpHeaders.ETag, "fetched-etag"),
        )
    }

    /**
     * A refresh that commits right where the subscribe's feed write ends and its article write
     * begins must not end up with its validators beside the subscribe's older bodies. The two are one
     * transaction, so the refresh (another connection, as in production) can only commit after it:
     * then its own write puts its validators and bodies together.
     */
    @Test
    fun writePrefetchedSubscriptionKeepsARefreshCommittedBetweenItsFeedAndArticleWrites(): Unit = runBlocking {
        val (_, rawDriver, rawDb) = fileDb()
        val driver = BeforeFirstArticleInsertDriver(rawDriver)
        val db = works.merc.keryx.app.data.local.db.KeryxDatabase(driver)
        try {
            val url = "https://ex.com/feed"
            val repo = newRepo(db, driver, twoArticleFetcher("fetched body"), clock = Clock { 1000L })
            val refreshArticles = ArticleRepository(rawDb, FtsSearch(rawDriver), SyncScheduler {}, Clock { 2000L }, Dispatchers.Unconfined)
            rawDb.insertFeed("f1", now = 500L, url = url)
            refreshArticles.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", title = "Post", content = "old body")))
            val prefetched = repo.prefetchSubscription(url)
            var refresh: Thread? = null
            driver.beforeFirstArticleInsert = {
                val refreshDone = CountDownLatch(1)
                // A refresh on another thread — so another connection — writing its validators and
                // body in one transaction, as the refresh's apply does. Waited for only briefly: it
                // must not be able to commit while the subscribe's transaction holds the write lock.
                refresh = Thread {
                    rawDb.transaction {
                        rawDb.putValidators("f1", "E2", null, url)
                        refreshArticles.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", title = "Post", content = "refreshed body")))
                    }
                    refreshDone.countDown()
                }.apply { start() }
                refreshDone.await(500, TimeUnit.MILLISECONDS)
            }

            repo.writePrefetchedSubscription(prefetched)
            assertNotNull(refresh).join(10_000)

            assertEquals("E2", rawDb.fetchStateOf("f1")?.etag)
            assertEquals("refreshed body", rawDb.articlesQueries.getByFeedAndGuid("f1", "g1").executeAsOne().content)
        } finally {
            rawDriver.close()
        }
    }

    /**
     * A refresh that lands after the prefetch, with newer validators and a newer body for an article,
     * keeps both: the subscribe's own fetch is the older response, so it neither puts its validators
     * nor its article bodies back over the refresh's. Articles only it fetched are still added.
     */
    @Test
    fun writePrefetchedSubscriptionKeepsArticleBodiesARefreshWroteAfterItsFetchStarted(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val url = "https://ex.com/feed"
            val repo = newRepo(db, driver, twoArticleFetcher("fetched body"), clock = Clock { 1000L })
            val articles = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1000L }, Dispatchers.Unconfined)
            db.insertFeed("f1", now = 500L, url = url)
            articles.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", title = "Post", content = "old body")))
            val prefetched = repo.prefetchSubscription(url)
            // A refresh of the same feed lands afterwards, with newer validators and a newer body.
            db.putValidators("f1", "refreshed-etag", null)
            articles.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", title = "Post", content = "refreshed body")))

            repo.writePrefetchedSubscription(prefetched)

            assertEquals("refreshed-etag", db.fetchStateOf("f1")?.etag)
            assertEquals("refreshed body", db.articlesQueries.getByFeedAndGuid("f1", "g1").executeAsOne().content)
            assertEquals("g2 body", db.articlesQueries.getByFeedAndGuid("f1", "g2").executeAsOne().content)
        } finally {
            driver.close()
        }
    }

    /** With nothing written since the prefetch, its fetched article bodies replace the stored ones. */
    @Test
    fun writePrefetchedSubscriptionOverwritesArticleBodiesWhenTheRowIsUnchangedSinceThePrefetch(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val url = "https://ex.com/feed"
            val repo = newRepo(db, driver, twoArticleFetcher("fetched body"), clock = Clock { 1000L })
            val articles = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, Clock { 1000L }, Dispatchers.Unconfined)
            db.insertFeed("f1", now = 500L, url = url)
            articles.upsertParsed("f1", listOf(ParsedArticle(guid = "g1", title = "Post", content = "old body")))
            val prefetched = repo.prefetchSubscription(url)

            repo.writePrefetchedSubscription(prefetched)

            assertEquals("fetched-etag", db.fetchStateOf("f1")?.etag)
            assertEquals("fetched body", db.articlesQueries.getByFeedAndGuid("f1", "g1").executeAsOne().content)
        } finally {
            driver.close()
        }
    }

    /**
     * A refresh's favicon lookup that stores a favicon after the prefetch read the row changes the
     * favicon alone: that favicon is kept, and the fetched content and validators are still written
     * rather than discarded with it.
     */
    @Test
    fun writePrefetchedSubscriptionKeepsAFaviconStoredMeanwhileAndStillWritesTheFetchedContent(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val url = "https://ex.com/feed"
            val repo = newRepo(
                db, driver,
                fetcherWith { respond(RSS, HttpStatusCode.OK, headersOf(HttpHeaders.ETag, "fetched-etag")) },
                clock = Clock { 1000L },
            )
            db.insertFeed("f1", now = 500L, url = url)
            db.putValidators("f1", "stored-etag", null)
            val prefetched = repo.prefetchSubscription(url)
            db.feedsQueries.updateFaviconUrlIfMissing("https://ex.com/stored.ico", 2000L, "f1")

            repo.writePrefetchedSubscription(prefetched)

            val row = db.feedsQueries.getById("f1").executeAsOne()
            assertEquals("https://ex.com/stored.ico", row.favicon_url)
            assertEquals("fetched-etag", db.fetchStateOf(row.id)?.etag)
            assertEquals("Feed", row.title)
        } finally {
            driver.close()
        }
    }

    /** Redirects [alias] to [target] and answers [target] with ETag `v1`, `v2`, … in fetch order. */
    private fun aliasFetcher(alias: String, target: String): FeedFetcher {
        var hits = 0
        return fetcherWith { request ->
            if (request.url.toString() == alias) {
                respond("", HttpStatusCode.MovedPermanently, headersOf(HttpHeaders.Location, target))
            } else {
                hits++
                respond(RSS, HttpStatusCode.OK, headersOf(HttpHeaders.ETag, "v$hits"))
            }
        }
    }

    /**
     * An OPML import that lists an alias redirecting to an existing feed before that feed itself:
     * the second entry's prefetch read the row before the alias's write, but that write was the
     * batch's own, so the second entry's values replace it — the result of importing one at a time.
     */
    @Test
    fun writePrefetchedSubscriptionOverwritesTheBatchsOwnEarlierWriteToTheSameRow(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val alias = "https://ex.com/old"
            val target = "https://ex.com/feed"
            val repo = newRepo(db, driver, aliasFetcher(alias, target), clock = Clock { 1000L })
            db.insertFeed("f1", now = 500L, url = target)
            db.putValidators("f1", "v0", null)
            val batch = SubscribeBatch()
            val viaAlias = repo.prefetchSubscription(alias) // v1
            val direct = repo.prefetchSubscription(target) // v2, baseline read before the alias's write

            repo.writePrefetchedSubscription(viaAlias, batch = batch)
            assertEquals("v1", db.fetchStateOf("f1")?.etag)
            repo.writePrefetchedSubscription(direct, batch = batch)

            assertEquals("v2", db.fetchStateOf("f1")?.etag)
        } finally {
            driver.close()
        }
    }

    /**
     * The batch's own earlier write is only the baseline: a refresh that changes the row after it is
     * still newer than the later entry's fetch, and is kept.
     */
    @Test
    fun writePrefetchedSubscriptionKeepsARefreshThatLandedAfterTheBatchsOwnWrite(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val alias = "https://ex.com/old"
            val target = "https://ex.com/feed"
            val repo = newRepo(db, driver, aliasFetcher(alias, target), clock = Clock { 1000L })
            db.insertFeed("f1", now = 500L, url = target)
            db.putValidators("f1", "v0", null)
            val batch = SubscribeBatch()
            val viaAlias = repo.prefetchSubscription(alias)
            val direct = repo.prefetchSubscription(target)

            repo.writePrefetchedSubscription(viaAlias, batch = batch)
            db.putValidators("f1", "refreshed", null)
            repo.writePrefetchedSubscription(direct, batch = batch)

            assertEquals("refreshed", db.fetchStateOf("f1")?.etag)
        } finally {
            driver.close()
        }
    }

    /**
     * A refresh that a later entry kept is not the batch's own write: a third entry for the same row
     * still sees it as someone else's change and keeps it, rather than taking it as the batch's
     * baseline and overwriting it with an older fetch.
     */
    @Test
    fun writePrefetchedSubscriptionKeepsARefreshAcrossFurtherEntriesOfTheBatch(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val alias = "https://ex.com/old"
            val target = "https://ex.com/feed"
            val repo = newRepo(db, driver, aliasFetcher(alias, target), clock = Clock { 1000L })
            db.insertFeed("f1", now = 500L, url = target)
            db.putValidators("f1", "v0", null)
            val batch = SubscribeBatch()
            val viaAlias = repo.prefetchSubscription(alias) // v1
            val second = repo.prefetchSubscription(target) // v2
            val third = repo.prefetchSubscription(target) // v3

            repo.writePrefetchedSubscription(viaAlias, batch = batch)
            db.putValidators("f1", "refreshed", null)
            repo.writePrefetchedSubscription(second, batch = batch)
            assertEquals("refreshed", db.fetchStateOf("f1")?.etag)
            repo.writePrefetchedSubscription(third, batch = batch)

            assertEquals("refreshed", db.fetchStateOf("f1")?.etag)
        } finally {
            driver.close()
        }
    }

    /**
     * An entry whose prefetch read the row only after the batch's own write and a refresh that
     * followed it — the canonical feed listed past the prefetch window of an alias before it — takes
     * that read, not the older batch write, as its baseline: the refresh was already there when it
     * fetched, so its newer fetch is written.
     */
    @Test
    fun writePrefetchedSubscriptionIgnoresABatchWriteThePrefetchHadAlreadySeen(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val alias = "https://ex.com/old"
            val target = "https://ex.com/feed"
            val repo = newRepo(db, driver, aliasFetcher(alias, target), clock = Clock { 1000L })
            db.insertFeed("f1", now = 500L, url = target)
            db.putValidators("f1", "v0", null)
            val batch = SubscribeBatch()
            val viaAlias = repo.prefetchSubscription(alias, batch) // v1

            repo.writePrefetchedSubscription(viaAlias, batch = batch)
            db.putValidators("f1", "refreshed", null)
            val direct = repo.prefetchSubscription(target, batch) // v2, read after both writes
            repo.writePrefetchedSubscription(direct, batch = batch)

            assertEquals("v2", db.fetchStateOf("f1")?.etag)
        } finally {
            driver.close()
        }
    }

    /**
     * A batch write and a refresh after it can no longer commit between a prefetch's read of the batch
     * count and its read of the row: the batch write waits on the prefetch's read. Otherwise the
     * prefetch would read the refresh's values with a count from before the batch write, take that
     * older write as its baseline, and drop its own newer fetch.
     */
    @Test
    fun writePrefetchedSubscriptionReadsTheBatchCountAndTheRowAsOfOneMoment(): Unit = runBlocking {
        val (_, rawDriver, rawDb) = fileDb()
        val driver = BeforeFeedByUrlReadDriver(rawDriver)
        val db = works.merc.keryx.app.data.local.db.KeryxDatabase(driver)
        try {
            val alias = "https://ex.com/old"
            val target = "https://ex.com/feed"
            val repo = newRepo(db, driver, aliasFetcher(alias, target), clock = Clock { 1000L })
            rawDb.insertFeed("f1", now = 500L, url = target)
            rawDb.putValidators("f1", "v0", null)
            val batchLock = ContentionSignallingMutex()
            val batch = SubscribeBatch(batchLock)
            val viaAlias = repo.prefetchSubscription(alias, batch) // v1
            var aliasWrite: Thread? = null
            // Runs inside the canonical entry's prefetch read, which holds the batch lock.
            driver.beforeFeedByUrlRead = {
                // The alias entry's write, on another thread (so another connection), then a refresh —
                // both trying to land in the middle of the canonical entry's prefetch read.
                val writer = Thread {
                    runBlocking { repo.writePrefetchedSubscription(viaAlias, batch = batch) }
                }.apply { start() }
                aliasWrite = writer
                // The write must have asked for the batch lock while this read holds it...
                if (!batchLock.contendedLockRequested.await(10, TimeUnit.SECONDS)) {
                    fail("the alias write never asked for the batch lock while the prefetch held it")
                }
                // ...and must not be able to commit until the read is over.
                writer.join(200)
                assertTrue(writer.isAlive, "the alias write finished while the prefetch held the batch lock")
                assertEquals("v0", rawDb.fetchStateOf("f1")?.etag)
                rawDb.putValidators("f1", "refreshed", null)
            }

            val direct = repo.prefetchSubscription(target, batch) // v2
            assertNotNull(aliasWrite).join(10_000)
            repo.writePrefetchedSubscription(direct, batch = batch)

            // The refresh was there when the canonical entry fetched, so its newer fetch is written.
            assertEquals("v2", rawDb.fetchStateOf("f1")?.etag)
        } finally {
            rawDriver.close()
        }
    }

    /** With no other writer in between, the last of several entries for the same row wins. */
    @Test
    fun writePrefetchedSubscriptionLetsTheLastOfSeveralEntriesWin(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val alias = "https://ex.com/old"
            val target = "https://ex.com/feed"
            val repo = newRepo(db, driver, aliasFetcher(alias, target), clock = Clock { 1000L })
            db.insertFeed("f1", now = 500L, url = target)
            db.putValidators("f1", "v0", null)
            val batch = SubscribeBatch()
            val viaAlias = repo.prefetchSubscription(alias) // v1
            val second = repo.prefetchSubscription(target) // v2
            val third = repo.prefetchSubscription(target) // v3

            repo.writePrefetchedSubscription(viaAlias, batch = batch)
            repo.writePrefetchedSubscription(second, batch = batch)
            repo.writePrefetchedSubscription(third, batch = batch)

            assertEquals("v3", db.fetchStateOf("f1")?.etag)
        } finally {
            driver.close()
        }
    }

    /**
     * With the row's feed values unchanged since the prefetch read them — here last written at the
     * very time the fetch started — the fetched values are written.
     */
    @Test
    fun writePrefetchedSubscriptionWritesFetchedValuesWhenTheRowIsUnchangedSinceThePrefetch(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val url = "https://ex.com/feed"
            val repo = newRepo(
                db, driver,
                fetcherWith { respond(RSS, HttpStatusCode.OK, headersOf(HttpHeaders.ETag, "fetched-etag")) },
                clock = Clock { 1000L },
            )
            db.insertFeed("f1", now = 500L, url = url)
            db.putValidators("f1", "stored-etag", null)
            val prefetched = repo.prefetchSubscription(url)

            repo.writePrefetchedSubscription(prefetched)

            val row = db.feedsQueries.getById("f1").executeAsOne()
            assertEquals("fetched-etag", db.fetchStateOf(row.id)?.etag)
            assertEquals("Feed", row.title)
            assertEquals(listOf("f1"), db.articlesQueries.watchAll().executeAsList().map { it.feed_id })
        } finally {
            driver.close()
        }
    }

    /**
     * The subscribe's write time is taken once it holds the placement lock, so it is never older than
     * a write committed while it waited — a refresh's `updated_at` must not be rolled back below its
     * own time.
     */
    @Test
    fun writePrefetchedSubscriptionStampsTheTimeItGotThePlacementLock(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val url = "https://ex.com/feed"
            var now = 1000L
            val placement = Mutex()
            val repo = newRepo(
                db, driver,
                fetcherWith { respond(RSS, HttpStatusCode.OK, headersOf(HttpHeaders.ETag, "fetched-etag")) },
                clock = Clock { now },
                feedPlacementMutex = placement,
            )
            db.insertFeed("f1", now = 500L, url = url)
            val prefetched = repo.prefetchSubscription(url)
            now = 2000L
            placement.lock()
            val write = launch(start = CoroutineStart.UNDISPATCHED) { repo.writePrefetchedSubscription(prefetched) }
            now = 3000L
            // A refresh of the same feed commits meanwhile: its validators, and its content stamp.
            db.putValidators("f1", "refreshed", null)
            db.feedsQueries.updateContent(null, "Refreshed f1", null, 3000L, "f1")
            now = 4000L

            placement.unlock()
            write.join()

            val row = db.feedsQueries.getById("f1").executeAsOne()
            assertTrue(row.updated_at >= 3000L, "updated_at ${row.updated_at} rolled back below the refresh's 3000")
            assertEquals("refreshed", db.fetchStateOf(row.id)?.etag)
        } finally {
            driver.close()
        }
    }

    /**
     * A move between the prefetch and its write changes none of the feed values the subscribe
     * writes, so the fetched values are written — the move only bumped the row's `updated_at`. The
     * move itself survives.
     */
    @Test
    fun writePrefetchedSubscriptionWritesFetchedValuesOverAMoveMadeAfterThePrefetch(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val url = "https://ex.com/feed"
            var now = 1000L
            val repo = newRepo(
                db, driver,
                fetcherWith { respond(RSS, HttpStatusCode.OK, headersOf(HttpHeaders.ETag, "fetched-etag")) },
                clock = Clock { now },
            )
            db.insertFolder("d1", "Kotlin")
            db.insertFeed("f1", now = 500L, url = url)
            val prefetched = repo.prefetchSubscription(url)
            now = 2000L
            repo.moveFeed("f1", "d1")
            now = 3000L

            repo.writePrefetchedSubscription(prefetched)

            val row = db.feedsQueries.getById("f1").executeAsOne()
            assertEquals("fetched-etag", db.fetchStateOf(row.id)?.etag)
            assertEquals("Feed", row.title)
            assertEquals("d1", row.folder_id)
        } finally {
            driver.close()
        }
    }

    /** As [writePrefetchedSubscriptionWritesFetchedValuesOverAMoveMadeAfterThePrefetch], for a rename. */
    @Test
    fun writePrefetchedSubscriptionWritesFetchedValuesOverARenameMadeAfterThePrefetch(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val url = "https://ex.com/feed"
            var now = 1000L
            val repo = newRepo(
                db, driver,
                fetcherWith { respond(RSS, HttpStatusCode.OK, headersOf(HttpHeaders.ETag, "fetched-etag")) },
                clock = Clock { now },
            )
            db.insertFeed("f1", now = 500L, url = url)
            val prefetched = repo.prefetchSubscription(url)
            now = 2000L
            repo.renameFeed("f1", "My name")
            now = 3000L

            repo.writePrefetchedSubscription(prefetched)

            val row = db.feedsQueries.getById("f1").executeAsOne()
            assertEquals("fetched-etag", db.fetchStateOf(row.id)?.etag)
            assertEquals("Feed", row.title)
            assertEquals("My name", row.custom_title)
        } finally {
            driver.close()
        }
    }

    /**
     * moveFeed reads its target group's order and then writes it, so it must hold the same placement
     * lock a subscribe holds while it allocates a sort_order in that group — otherwise the two can
     * interleave and leave duplicate sort_orders.
     */
    @Test
    fun moveFeedWaitsForTheFeedPlacementLock(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1", sortOrder = 0L)
            db.insertFeed("f2", sortOrder = 1L)
            val placement = Mutex()
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) }, feedPlacementMutex = placement)
            placement.lock()

            val move = launch(start = CoroutineStart.UNDISPATCHED) { repo.moveFeed("f2", null, "f1") }

            assertEquals(listOf("f1", "f2"), db.feedsQueries.getByFolder(null).executeAsList().map { it.id })

            placement.unlock()
            move.join()

            assertEquals(listOf("f2", "f1"), db.feedsQueries.getByFolder(null).executeAsList().map { it.id })
        } finally {
            driver.close()
        }
    }

    /**
     * The race the feed placement lock prevents, run for real: a move reads its target group's
     * order, and a subscribe placing a new feed in the same group gets a chance to run before the
     * move writes. With the lock the subscribe cannot get in, so the two take different sort_orders;
     * without it, both would read the same next order and collide.
     *
     * The move's clock read (taken under the lock, before its transaction) starts the subscribe on
     * another thread and waits up to [MOVE_WAIT_FOR_SUBSCRIBE_MS] for it to finish. A file-backed DB,
     * as in [subscribeFeedSerializesSortOrderAllocationAcrossConcurrentCalls].
     */
    @Test
    fun aSubscribeCannotTakeTheSortOrderAConcurrentMoveIntoTheSameGroupIsAboutToWrite(): Unit = runBlocking {
        val (_, driver, db) = fileDb()
        try {
            db.insertFolder("d1", "Kotlin")
            db.insertFeed("a", sortOrder = 0L)
            db.insertFeed("b", sortOrder = 1L)
            db.insertFeed("x", folderId = "d1", sortOrder = 0L)
            val subscribed = CountDownLatch(1)
            val subscribeResult = java.util.concurrent.atomic.AtomicReference<Result<Feeds>>()
            val armed = AtomicBoolean(false)
            var subscriber: Thread? = null
            lateinit var repo: FeedRepository
            val clock = Clock {
                if (armed.compareAndSet(true, false)) {
                    subscriber = Thread {
                        runBlocking { subscribeResult.set(repo.subscribeFeed("https://ex.com/new")) }
                        subscribed.countDown()
                    }.apply { start() }
                    subscribed.await(MOVE_WAIT_FOR_SUBSCRIBE_MS, TimeUnit.MILLISECONDS)
                }
                1000L
            }
            repo = newRepo(db, driver, fetcherWith { respond(RSS_NO_ITEMS, HttpStatusCode.OK) }, clock = clock)

            armed.set(true)
            repo.moveFeed("x", null)
            val thread = assertNotNull(subscriber, "the move never read the clock")
            thread.join(5_000)
            assertFalse(thread.isAlive, "subscribeFeed did not finish within 5s")
            assertIs<Result.Ok<Feeds>>(subscribeResult.get())

            val orders = db.feedsQueries.getByFolder(null).executeAsList().map { it.sort_order }
            assertEquals(4, orders.size)
            assertEquals(orders.size, orders.toSet().size, "duplicate sort_orders in the group: $orders")
        } finally {
            driver.close()
        }
    }

    /**
     * A refresh counts as new only the articles it stores itself: it reads the stored guids in the same
     * write transaction that inserts the articles, so a sync merge storing the same article (same
     * deterministic id) commits wholly before the count or wholly after the insert — never between
     * them, where the article would be announced as new though the merge had already stored it.
     *
     * Right after the refresh's guid read, another connection that never waits for a lock (`busy_timeout=0`)
     * tries once to store the article: with the read inside the write transaction it finds the database
     * busy, and with the read outside it stores the article before the refresh's insert. The article's
     * `created_at` (which the refresh's upsert never rewrites) tells which side stored it, and the count
     * must agree.
     */
    @Test
    fun aRefreshCountsAsNewOnlyTheArticlesItStores(): Unit = runBlocking {
        val (file, rawDriver, _) = fileDb()
        val driver = StatementHookDriver(rawDriver)
        val otherDriver = works.merc.keryx.app.data.local.ImmediateTransactionSqliteDriver(
            "jdbc:sqlite:${file.absolutePath}",
            works.merc.keryx.app.data.local.sqliteConnectionProperties().apply { setProperty("busy_timeout", "0") },
        )
        try {
            val db = works.merc.keryx.app.data.local.db.KeryxDatabase(driver)
            val other = works.merc.keryx.app.data.local.db.KeryxDatabase(otherDriver)
            db.insertFeed("f1", url = "https://ex.com/feed")
            var storeTried = false
            driver.after = { sql ->
                if (!storeTried && sql.contains("SELECT guid FROM articles WHERE feed_id")) {
                    storeTried = true
                    try {
                        other.articlesQueries.insertIfAbsent(
                            IdGenerator.articleId("f1", "g1"), "f1", "g1", "https://ex.com/1", "Post", null, null,
                            null, null, null, 0L, null, 0L, null, 1L, "", 1L, 1L,
                        )
                    } catch (e: java.sql.SQLException) {
                        // Only a busy database means the refresh holds the lock; anything else fails the probe.
                        if ((e.errorCode and 0xFF) != SQLITE_BUSY_CODE) throw e
                    }
                }
            }
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) }, clock = Clock { 1000L })

            val result = repo.refreshFeed(db.feedsQueries.getById("f1").executeAsOne())

            assertTrue(storeTried, "the refresh never read the stored guids")
            val newCount = assertIs<Result.Ok<Int>>(result).value
            val storedByRefresh = db.articlesQueries.getGuidsByFeed("f1").executeAsList().size
                .takeIf { db.articlesQueries.getById(IdGenerator.articleId("f1", "g1")).executeAsOne().created_at == 1000L } ?: 0
            assertEquals(storedByRefresh, newCount, "the count disagrees with the articles the refresh stored itself")
        } finally {
            otherDriver.close()
            driver.close()
        }
    }

    /**
     * A write another connection commits while a move is under way — a sync merge, which does not take
     * the feed placement lock — is ordered against, not over: the move reads its group in the same
     * write transaction it writes in, so a feed the merge added to the group keeps its own place
     * instead of sharing a sort_order with a feed the move renumbered.
     *
     * The move's clock read, taken before its transaction, commits the other connection's write.
     */
    @Test
    fun moveFeedOrdersAgainstAFeedAddedBeforeItsWrite(): Unit = runBlocking {
        val (file, driver, db) = fileDb()
        val otherDriver = works.merc.keryx.app.data.local.ImmediateTransactionSqliteDriver("jdbc:sqlite:${file.absolutePath}")
        try {
            db.insertFolder("d1", "Kotlin")
            db.insertFeed("a", folderId = "d1", sortOrder = 0L)
            db.insertFeed("t", folderId = "d1", sortOrder = 1L)
            db.insertFeed("m", sortOrder = 0L)
            val other = works.merc.keryx.app.data.local.db.KeryxDatabase(otherDriver)
            val armed = AtomicBoolean(true)
            val clock = Clock {
                if (armed.compareAndSet(true, false)) other.insertFeed("b", folderId = "d1", sortOrder = 2L)
                1000L
            }
            val repo = newRepo(db, driver, fetcherWith { respond(RSS_NO_ITEMS, HttpStatusCode.OK) }, clock = clock)

            repo.moveFeed("m", folderId = "d1", targetFeedId = "t")

            assertFalse(armed.get(), "the move never read the clock")
            val group = db.feedsQueries.getByFolder("d1").executeAsList()
            assertEquals(listOf("a", "m", "t", "b"), group.map { it.id })
            assertEquals(listOf(0L, 1L, 2L, 3L), group.map { it.sort_order })
        } finally {
            otherDriver.close()
            driver.close()
        }
    }

    /**
     * As [moveFeedWaitsForTheFeedPlacementLock], for the no-folder group a deleted folder's feeds
     * move into (FolderRepository.deleteFolder's path: withFeedPlacementLock + moveFeedsOutOfFolderLocked).
     */
    @Test
    fun moveFeedsOutOfFolderWaitsForTheFeedPlacementLock(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFolder("d1", "Kotlin")
            db.insertFeed("existing", sortOrder = 0L)
            db.insertFeed("f1", folderId = "d1", sortOrder = 0L)
            val placement = Mutex()
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) }, feedPlacementMutex = placement)
            placement.lock()

            val move = launch(start = CoroutineStart.UNDISPATCHED) {
                repo.withFeedPlacementLock { repo.moveFeedsOutOfFolderLocked("d1", now = 100L) }
            }

            assertEquals("d1", db.feedsQueries.getById("f1").executeAsOne().folder_id)

            placement.unlock()
            move.join()

            assertEquals(listOf("existing", "f1"), db.feedsQueries.getByFolder(null).executeAsList().map { it.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun moveFeedSetsFolderIdAndSchedulesSync(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFolder("d1", "Kotlin", now = 10L)
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            var syncCount = 0
            val repo = newRepo(db, driver, fetcher, syncScheduler = { syncCount++ })
            repo.subscribeFeed("https://ex.com/feed")
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
            syncCount = 0

            repo.moveFeed(feed.id, "d1")

            assertEquals("d1", db.feedsQueries.getById(feed.id).executeAsOne().folder_id)
            assertEquals(1, syncCount)

            repo.moveFeed(feed.id, null)

            assertNull(db.feedsQueries.getById(feed.id).executeAsOne().folder_id)
        } finally {
            driver.close()
        }
    }

    @Test
    fun refreshFeedUpsertNeverTouchesFolderIdOfExistingFeed(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFolder("d1", "Kotlin", now = 10L)
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)
            repo.subscribeFeed("https://ex.com/feed")
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
            repo.moveFeed(feed.id, "d1")
            assertEquals("d1", db.feedsQueries.getById(feed.id).executeAsOne().folder_id)

            // Drive the feed through the upsert-based refresh path (title/description present
            // triggers `feeds.upsert`), and confirm the existing folder_id survives untouched.
            val refreshFetcher = fetcherWith {
                respond(RSS, HttpStatusCode.OK, headersOf(HttpHeaders.ETag, "etag-refreshed"))
            }
            val refreshRepo = newRepo(db, driver, refreshFetcher)
            val result = refreshRepo.refreshFeed(db.feedsQueries.getById(feed.id).executeAsOne())

            assertIs<Result.Ok<Int>>(result)
            assertEquals("d1", db.feedsQueries.getById(feed.id).executeAsOne().folder_id)
        } finally {
            driver.close()
        }
    }

    @Test
    fun moveFeedReordersWithinTheSameGroupWithoutTouchingUpdatedAtOfUnaffectedFeeds(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1", now = 0L, sortOrder = 0L)
            db.insertFeed("f2", now = 0L, sortOrder = 1L)
            db.insertFeed("f3", now = 0L, sortOrder = 2L)
            db.insertFeed("f4", now = 0L, sortOrder = 3L)
            var syncCount = 0
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) }, syncScheduler = { syncCount++ }, clock = Clock { 999L })

            // Move f4 to be right before f2: new order is f1, f4, f2, f3.
            repo.moveFeed("f4", folderId = null, targetFeedId = "f2")

            val ordered = db.feedsQueries.getByFolder(null).executeAsList()
            assertEquals(listOf("f1", "f4", "f2", "f3"), ordered.map { it.id })
            assertEquals(1, syncCount)

            // f1 keeps index 0 (unchanged), so it must be left completely untouched — this is the
            // "don't bump unrelated updated_at" guarantee moveFeed exists to preserve. f2 and f3
            // both shift down by one index, so they (like the dragged f4 itself) do get rewritten.
            assertEquals(0L, db.feedsQueries.getById("f1").executeAsOne().updated_at)
            assertEquals(999L, db.feedsQueries.getById("f4").executeAsOne().updated_at)
            assertEquals(999L, db.feedsQueries.getById("f2").executeAsOne().updated_at)
            assertEquals(999L, db.feedsQueries.getById("f3").executeAsOne().updated_at)
        } finally {
            driver.close()
        }
    }

    @Test
    fun moveFeedAcrossFoldersPositionsWithinTheDestinationGroup(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFolder("d1", "Kotlin", now = 0L)
            db.insertFeed("f1", now = 0L, folderId = "d1", sortOrder = 0L)
            db.insertFeed("f2", now = 0L, folderId = "d1", sortOrder = 1L)
            db.insertFeed("moving", now = 0L, sortOrder = 0L)
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) }, clock = Clock { 500L })

            repo.moveFeed("moving", folderId = "d1", targetFeedId = "f2")

            val ordered = db.feedsQueries.getByFolder("d1").executeAsList()
            assertEquals(listOf("f1", "moving", "f2"), ordered.map { it.id })
            assertEquals("d1", db.feedsQueries.getById("moving").executeAsOne().folder_id)
        } finally {
            driver.close()
        }
    }

    @Test
    fun getFeedByUrlReturnsTheMatchingFeedIncludingASoftDeletedOneAndNullOtherwise() {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1", url = "https://a.com/feed")
            db.insertFeed("f2", url = "https://b.com/feed", deletedAt = 20L)
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })

            assertEquals("f1", repo.getFeedByUrl("https://a.com/feed")?.id)
            // getByUrl deliberately ignores deleted_at — importOpml resolves unsubscribed feeds too.
            assertNotNull(repo.getFeedByUrl("https://b.com/feed")?.deleted_at)
            assertNull(repo.getFeedByUrl("https://missing.com/feed"))
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedNewFeedIsAppendedToEndOfNoFolderGroup(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("existing", now = 0L, sortOrder = 0L)
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)

            repo.subscribeFeed("https://ex.com/feed")

            val newFeed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
            assertEquals(1L, newFeed.sort_order)
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedResubscribingAfterUnsubscribeIsRenumberedToEndOfItsOldGroup(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFolder("d1", "Kotlin", now = 0L)
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)
            repo.subscribeFeed("https://ex.com/feed")
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
            repo.moveFeed(feed.id, "d1")
            repo.unsubscribeFeed(feed.id)

            // While unsubscribed, another feed joins "d1" ahead of where the old sort_order (0)
            // would have placed it.
            db.insertFeed("other", now = 0L, folderId = "d1", sortOrder = 0L)

            val stampBefore = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne().sort_order_updated_at

            repo.subscribeFeed("https://ex.com/feed")

            val resubscribed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
            assertNull(resubscribed.deleted_at)
            assertEquals("d1", resubscribed.folder_id)
            val ordered = db.feedsQueries.getByFolder("d1").executeAsList()
            assertEquals(listOf("other", feed.id), ordered.map { it.id })
            // The new position is a sort-order event of its own, so it must move the field's
            // last-write-wins stamp — otherwise the merge never carries it to another device.
            val stampAfter = assertNotNull(resubscribed.sort_order_updated_at)
            assertTrue(stampBefore == null || stampAfter > stampBefore)
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedWithAfterFeedIdInsertsNewFeedDirectlyAfterItWithinAFolderGroupAndShiftsLaterSiblings(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFolder("d1", "Kotlin", now = 0L)
            db.insertFeed("f1", folderId = "d1", now = 0L, sortOrder = 0L)
            db.insertFeed("f2", folderId = "d1", now = 0L, sortOrder = 1L)
            db.insertFeed("f3", folderId = "d1", now = 0L, sortOrder = 2L)
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher, clock = Clock { 999L })

            val result = repo.subscribeFeed("https://ex.com/feed", folderId = "d1", afterFeedId = "f1")

            assertIs<Result.Ok<Feeds>>(result)
            val newFeed = result.value
            assertEquals(1L, newFeed.sort_order)
            val ordered = db.feedsQueries.getByFolder("d1").executeAsList()
            assertEquals(listOf("f1", newFeed.id, "f2", "f3"), ordered.map { it.id })

            // f1 keeps index 0 (unchanged), so it must be left completely untouched. f2 and f3 both
            // shift down by one index, so they (like the new feed's own row) get rewritten. (f1's stamp
            // is 1, not the seeded 0: the fixture's own folder write at that same stamp moves it forward
            // one, MAX(now, previous + 1) — and the subscribe must not move it further.)
            assertEquals(1L, db.feedsQueries.getById("f1").executeAsOne().updated_at)
            assertEquals(999L, db.feedsQueries.getById("f2").executeAsOne().updated_at)
            assertEquals(999L, db.feedsQueries.getById("f3").executeAsOne().updated_at)
        } finally {
            driver.close()
        }
    }

    /** A feed id held from before a merge moved that feed onto another id. */
    private fun SqlDriver.moved(oldId: String, newId: String) {
        execute(null, "INSERT INTO ks_id_remap (kind, old_id, new_id) VALUES ('feed', ?, ?)", 2) {
            bindString(0, oldId)
            bindString(1, newId)
        }
    }

    /**
     * The moved feed's id is one a merge replaced, and the row it became is already in the destination
     * group: the order is computed over the surviving row, so the feed ends before its target exactly
     * once — not inserted beside itself and left behind by its own later re-numbering.
     */
    @Test
    fun moveFeedWithAMergedAwayIdPlacesTheFeedItBecameBeforeTheTargetOnce(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f-a", now = 0L, sortOrder = 0L)
            db.insertFeed("f-b", now = 0L, sortOrder = 1L)
            db.insertFeed("f-new", now = 0L, sortOrder = 2L)
            driver.moved("f-old", "f-new")
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })

            repo.moveFeed("f-old", null, targetFeedId = "f-a")

            val ordered = db.feedsQueries.getByFolder(null).executeAsList()
            assertEquals(listOf("f-new", "f-a", "f-b"), ordered.map { it.id })
            assertEquals(listOf(0L, 1L, 2L), ordered.map { it.sort_order })
        } finally {
            driver.close()
        }
    }

    /** A target id a merge replaced is found as the row it became, so the feed lands before it, not at the end. */
    @Test
    fun moveFeedBeforeAMergedAwayTargetIdPlacesTheFeedBeforeTheRowItBecame(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f-a", now = 0L, sortOrder = 0L)
            db.insertFeed("f-new", now = 0L, sortOrder = 1L)
            db.insertFeed("f-b", now = 0L, sortOrder = 2L)
            driver.moved("f-old", "f-new")
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) })

            repo.moveFeed("f-b", null, targetFeedId = "f-old")

            assertEquals(listOf("f-a", "f-b", "f-new"), db.feedsQueries.getByFolder(null).executeAsList().map { it.id })
        } finally {
            driver.close()
        }
    }

    /** An anchor id a merge replaced is resolved too: the new feed lands directly after the row it became. */
    @Test
    fun subscribeFeedAfterAMergedAwayFeedIdInsertsItDirectlyAfterTheRowItBecame(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f-a", now = 0L, sortOrder = 0L)
            db.insertFeed("f-new", now = 0L, sortOrder = 1L)
            db.insertFeed("f-b", now = 0L, sortOrder = 2L)
            driver.moved("f-old", "f-new")
            val repo = newRepo(db, driver, fetcherWith { respond(RSS, HttpStatusCode.OK) }, clock = Clock { 999L })

            val result = repo.subscribeFeed("https://ex.com/feed", afterFeedId = "f-old")

            assertIs<Result.Ok<Feeds>>(result)
            assertEquals(listOf("f-a", "f-new", result.value.id, "f-b"), db.feedsQueries.getByFolder(null).executeAsList().map { it.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedWithAfterFeedIdInsertsNewFeedDirectlyAfterItWithinTheUnfiledGroupAndShiftsLaterSiblings(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1", now = 0L, sortOrder = 0L)
            db.insertFeed("f2", now = 0L, sortOrder = 1L)
            db.insertFeed("f3", now = 0L, sortOrder = 2L)
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher, clock = Clock { 999L })

            val result = repo.subscribeFeed("https://ex.com/feed", afterFeedId = "f2")

            assertIs<Result.Ok<Feeds>>(result)
            val newFeed = result.value
            assertNull(newFeed.folder_id)
            assertEquals(2L, newFeed.sort_order)
            val ordered = db.feedsQueries.getByFolder(null).executeAsList()
            assertEquals(listOf("f1", "f2", newFeed.id, "f3"), ordered.map { it.id })

            // f1 and f2 keep their indices (unchanged), so they must be left untouched; f3 shifts
            // down by one index and gets rewritten (like the new feed's own row).
            assertEquals(0L, db.feedsQueries.getById("f1").executeAsOne().updated_at)
            assertEquals(0L, db.feedsQueries.getById("f2").executeAsOne().updated_at)
            assertEquals(999L, db.feedsQueries.getById("f3").executeAsOne().updated_at)
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedWithAfterFeedIdAtTheLastFeedInGroupAppendsAtTheEndSameAsDefault(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFolder("d1", "Kotlin", now = 0L)
            db.insertFeed("f1", folderId = "d1", now = 0L, sortOrder = 0L)
            db.insertFeed("f2", folderId = "d1", now = 0L, sortOrder = 1L)
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)

            val result = repo.subscribeFeed("https://ex.com/feed", folderId = "d1", afterFeedId = "f2")

            assertIs<Result.Ok<Feeds>>(result)
            // Same sort_order a plain append (no afterFeedId) would have produced.
            assertEquals(2L, result.value.sort_order)
            val ordered = db.feedsQueries.getByFolder("d1").executeAsList()
            assertEquals(listOf("f1", "f2", result.value.id), ordered.map { it.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedWithAfterFeedIdNotInTheTargetGroupFallsBackToAppendingAtTheEnd(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFolder("d1", "Kotlin", now = 0L)
            db.insertFeed("f1", folderId = "d1", now = 0L, sortOrder = 0L)
            db.insertFeed("f2", folderId = "d1", now = 0L, sortOrder = 1L)
            // "foreign" belongs to the unfiled group, not d1, so afterFeedId="foreign" can never
            // resolve within d1's group and must fall back to appending, without erroring.
            db.insertFeed("foreign", now = 0L, sortOrder = 0L)
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)

            val result = repo.subscribeFeed("https://ex.com/feed", folderId = "d1", afterFeedId = "foreign")

            assertIs<Result.Ok<Feeds>>(result)
            assertEquals(2L, result.value.sort_order)
            val ordered = db.feedsQueries.getByFolder("d1").executeAsList()
            assertEquals(listOf("f1", "f2", result.value.id), ordered.map { it.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedResubscribingALiveFeedWithAfterFeedIdIgnoresItAndKeepsItsPosition(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1", now = 0L, sortOrder = 0L)
            db.insertFeed("f2", now = 0L, sortOrder = 1L)
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)
            repo.subscribeFeed("https://ex.com/feed")
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
            assertEquals(2L, feed.sort_order)

            // Re-fetching a still-live feed with afterFeedId set must not move it — re-subscribe
            // semantics keep the existing position regardless of afterFeedId.
            val result = repo.subscribeFeed("https://ex.com/feed", afterFeedId = "f1")

            assertIs<Result.Ok<Feeds>>(result)
            val refetched = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
            assertEquals(2L, refetched.sort_order)
            assertNull(refetched.folder_id)
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedWithBeforeFeedIdInsertsNewFeedDirectlyBeforeItAndShiftsLaterSiblings(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFolder("d1", "Kotlin", now = 0L)
            db.insertFeed("f1", folderId = "d1", now = 0L, sortOrder = 0L)
            db.insertFeed("f2", folderId = "d1", now = 0L, sortOrder = 1L)
            db.insertFeed("f3", folderId = "d1", now = 0L, sortOrder = 2L)
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher, clock = Clock { 999L })

            val result = repo.subscribeFeed("https://ex.com/feed", folderId = "d1", beforeFeedId = "f1")

            assertIs<Result.Ok<Feeds>>(result)
            val newFeed = result.value
            assertEquals(0L, newFeed.sort_order)
            val ordered = db.feedsQueries.getByFolder("d1").executeAsList()
            assertEquals(listOf(newFeed.id, "f1", "f2", "f3"), ordered.map { it.id })

            // Every existing sibling shifts down by one index, so all three get rewritten.
            assertEquals(999L, db.feedsQueries.getById("f1").executeAsOne().updated_at)
            assertEquals(999L, db.feedsQueries.getById("f2").executeAsOne().updated_at)
            assertEquals(999L, db.feedsQueries.getById("f3").executeAsOne().updated_at)
            assertEquals(listOf(1L, 2L, 3L), listOf("f1", "f2", "f3").map { db.feedsQueries.getById(it).executeAsOne().sort_order })
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedWithBeforeFeedIdInTheMiddleOfTheGroupLeavesEarlierSiblingsUntouched(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1", now = 0L, sortOrder = 0L)
            db.insertFeed("f2", now = 0L, sortOrder = 1L)
            db.insertFeed("f3", now = 0L, sortOrder = 2L)
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher, clock = Clock { 999L })

            val result = repo.subscribeFeed("https://ex.com/feed", beforeFeedId = "f2")

            assertIs<Result.Ok<Feeds>>(result)
            val newFeed = result.value
            assertNull(newFeed.folder_id)
            assertEquals(1L, newFeed.sort_order)
            val ordered = db.feedsQueries.getByFolder(null).executeAsList()
            assertEquals(listOf("f1", newFeed.id, "f2", "f3"), ordered.map { it.id })

            // f1 keeps index 0, so it is left untouched; f2 and f3 shift down and get rewritten.
            assertEquals(0L, db.feedsQueries.getById("f1").executeAsOne().updated_at)
            assertEquals(999L, db.feedsQueries.getById("f2").executeAsOne().updated_at)
            assertEquals(999L, db.feedsQueries.getById("f3").executeAsOne().updated_at)
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedWithBeforeFeedIdNotInTheTargetGroupFallsBackToAppendingAtTheEnd(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFolder("d1", "Kotlin", now = 0L)
            db.insertFeed("f1", folderId = "d1", now = 0L, sortOrder = 0L)
            db.insertFeed("f2", folderId = "d1", now = 0L, sortOrder = 1L)
            // "foreign" belongs to the unfiled group, not d1, so beforeFeedId="foreign" can never
            // resolve within d1's group and must fall back to appending, without erroring.
            db.insertFeed("foreign", now = 0L, sortOrder = 0L)
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)

            val result = repo.subscribeFeed("https://ex.com/feed", folderId = "d1", beforeFeedId = "foreign")

            assertIs<Result.Ok<Feeds>>(result)
            assertEquals(2L, result.value.sort_order)
            val ordered = db.feedsQueries.getByFolder("d1").executeAsList()
            assertEquals(listOf("f1", "f2", result.value.id), ordered.map { it.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedWithNullBeforeFeedIdAppendsExactlyLikeNoAnchorAtAll(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            // An empty folder yields no beforeFeedId at all, so this must be a plain append.
            db.insertFolder("d1", "Kotlin", now = 0L)
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)

            val result = repo.subscribeFeed("https://ex.com/feed", folderId = "d1", beforeFeedId = null)

            assertIs<Result.Ok<Feeds>>(result)
            assertEquals(0L, result.value.sort_order)
            val ordered = db.feedsQueries.getByFolder("d1").executeAsList()
            assertEquals(listOf(result.value.id), ordered.map { it.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedResubscribingALiveFeedWithBeforeFeedIdIgnoresItAndKeepsItsPosition(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f1", now = 0L, sortOrder = 0L)
            db.insertFeed("f2", now = 0L, sortOrder = 1L)
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)
            repo.subscribeFeed("https://ex.com/feed")
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
            assertEquals(2L, feed.sort_order)

            // Re-fetching a still-live feed with beforeFeedId set must not move it — re-subscribe
            // semantics keep the existing position regardless of beforeFeedId.
            val result = repo.subscribeFeed("https://ex.com/feed", beforeFeedId = "f1")

            assertIs<Result.Ok<Feeds>>(result)
            val refetched = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
            assertEquals(2L, refetched.sort_order)
            assertNull(refetched.folder_id)
            assertEquals(listOf("f1", "f2", refetched.id), db.feedsQueries.getByFolder(null).executeAsList().map { it.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedWithBothAnchorsPrefersAfterFeedIdOverBeforeFeedId(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFolder("d1", "Kotlin", now = 0L)
            db.insertFeed("f1", folderId = "d1", now = 0L, sortOrder = 0L)
            db.insertFeed("f2", folderId = "d1", now = 0L, sortOrder = 1L)
            db.insertFeed("f3", folderId = "d1", now = 0L, sortOrder = 2L)
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)

            // Both anchors resolve within the group: afterFeedId must win over beforeFeedId.
            val result = repo.subscribeFeed("https://ex.com/feed", folderId = "d1", afterFeedId = "f1", beforeFeedId = "f3")

            assertIs<Result.Ok<Feeds>>(result)
            val ordered = db.feedsQueries.getByFolder("d1").executeAsList()
            assertEquals(listOf("f1", result.value.id, "f2", "f3"), ordered.map { it.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedWithStaleAfterFeedIdFallsBackToBeforeFeedIdInsteadOfAppending(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFolder("d1", "Kotlin", now = 0L)
            db.insertFeed("f1", folderId = "d1", now = 0L, sortOrder = 0L)
            db.insertFeed("f2", folderId = "d1", now = 0L, sortOrder = 1L)
            // "foreign" belongs to the unfiled group, not d1, so afterFeedId can never resolve there;
            // beforeFeedId is still valid, so the new feed must land before it, not at the end.
            db.insertFeed("foreign", now = 0L, sortOrder = 0L)
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)

            val result = repo.subscribeFeed("https://ex.com/feed", folderId = "d1", afterFeedId = "foreign", beforeFeedId = "f2")

            assertIs<Result.Ok<Feeds>>(result)
            val ordered = db.feedsQueries.getByFolder("d1").executeAsList()
            assertEquals(listOf("f1", result.value.id, "f2"), ordered.map { it.id })
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedTrackedReportsWasNewlyCreatedTrueForABrandNewFeed(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)

            val subscription = repo.subscribeFeedTracked("https://ex.com/feed")

            assertIs<Result.Ok<Feeds>>(subscription.result)
            assertTrue(subscription.wasNewlyCreated)
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedTrackedReportsWasNewlyCreatedFalseForAnAlreadyActiveFeed(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)
            repo.subscribeFeed("https://ex.com/feed")

            // Re-fetching a still-live feed is not a creation, even though the result is still Ok.
            val subscription = repo.subscribeFeedTracked("https://ex.com/feed")

            assertIs<Result.Ok<Feeds>>(subscription.result)
            assertFalse(subscription.wasNewlyCreated)
        } finally {
            driver.close()
        }
    }

    @Test
    fun subscribeFeedTrackedReportsWasNewlyCreatedFalseForAResubscribedSoftDeletedFeed(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val fetcher = fetcherWith { respond(RSS, HttpStatusCode.OK) }
            val repo = newRepo(db, driver, fetcher)
            repo.subscribeFeed("https://ex.com/feed")
            val feed = db.feedsQueries.getByUrl("https://ex.com/feed").executeAsOne()
            repo.unsubscribeFeed(feed.id)
            assertNotNull(db.feedsQueries.getById(feed.id).executeAsOne().deleted_at)

            // The row already exists (soft-deleted), so resubscribing must not report a creation.
            val subscription = repo.subscribeFeedTracked("https://ex.com/feed")

            assertIs<Result.Ok<Feeds>>(subscription.result)
            assertFalse(subscription.wasNewlyCreated)
            assertNull(db.feedsQueries.getById(feed.id).executeAsOne().deleted_at)
        } finally {
            driver.close()
        }
    }

    // ---- a permanent redirect onto a URL another feed holds ----

    private val rssG1G2G5 = """<?xml version="1.0"?><rss version="2.0"><channel>
<title>Feed</title><link>https://ex.com</link>
<item><title>One</title><link>https://ex.com/1</link><guid>g1</guid></item>
<item><title>Two</title><link>https://ex.com/2</link><guid>g2</guid></item>
<item><title>Five</title><link>https://ex.com/5</link><guid>g5</guid></item>
</channel></rss>"""

    /** `/old` redirects permanently to `/new`, which serves [rssG1G2G5]. */
    private fun redirectOldToNew(): FeedFetcher = fetcherWith { request ->
        if (request.url.toString() == "https://ex.com/old") {
            respond("", HttpStatusCode.MovedPermanently, headersOf(HttpHeaders.Location, "https://ex.com/new"))
        } else {
            respond(rssG1G2G5, HttpStatusCode.OK)
        }
    }

    private fun works.merc.keryx.app.data.local.db.KeryxDatabase.seedArticle(
        id: String, feedId: String, guid: String,
        isRead: Long = 0, readAt: Long? = null, isStarred: Long = 0, starredAt: Long? = null,
    ) = articlesQueries.insert(
        id = id, feed_id = feedId, guid = guid, url = "https://ex.com/$guid", title = "Seed $guid",
        summary = null, content = "seed body $guid", author = null, published_at = 10, thumbnail_url = null,
        is_read = isRead, read_at = readAt, is_starred = isStarred, starred_at = starredAt, cached_at = 100,
        search_text = "seed body $guid", updated_at = 100, created_at = 100,
    )

    private fun SqlDriver.rows(sql: String): List<String> = executeQuery(
        null, sql,
        { c ->
            val out = mutableListOf<String>()
            val n = sql.substringAfter("SELECT ").substringBefore(" FROM").split(",").size
            while (c.next().value) out += (0 until n).joinToString("|") { "${c.getString(it) ?: c.getLong(it)}" }
            QueryResult.Value(out)
        },
        0,
    ).value

    /**
     * The refresh of a feed whose permanent redirect lands on another feed's URL (the same feed, subscribed
     * anew at the moved URL — here or on another device) must not fail on UNIQUE(url) now and on every
     * refresh after: the two merge onto the smallest id, and nothing the user did is lost.
     */
    @Test
    fun aRedirectOntoAnotherFeedsUrlMergesTheTwoOntoTheSmallestIdAndLosesNothing(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertTag("t1", "news")
            db.insertTag("t2", "tech")
            db.insertFeed("f-p", now = 100, url = "https://ex.com/new")
            db.insertFeed("f-q", now = 100, url = "https://ex.com/old")
            db.insertFeedTag("f-q", "t1")
            db.insertFeedTag("f-p", "t2")
            db.seedArticle("ap1", "f-p", "g1", isRead = 1, readAt = 500)
            db.seedArticle("ap3", "f-p", "g3")
            db.seedArticle("aq2", "f-q", "g2", isStarred = 1, starredAt = 600)
            db.seedArticle("aq9", "f-q", "g9", isRead = 1, readAt = 700)
            driver.execute(null, "UPDATE sync_capture SET enabled = 1", 0)
            driver.execute(null, "DELETE FROM sync_outbox", 0)
            val center = NotificationCenter()
            val repo = newRepo(db, driver, redirectOldToNew(), notificationCenter = center)
            val staleRow = db.feedsQueries.getById("f-q").executeAsOne()

            val result = repo.refreshFeed(staleRow)

            // g1 sits in the canonical feed already and g2 in the refreshed one: only g5 is new, whichever
            // feed the count is read against.
            assertEquals(Result.Ok(1), result)
            assertEquals(listOf("f-p|https://ex.com/new"), driver.rows("SELECT id, url FROM feeds"))
            assertEquals(
                listOf("ap1|f-p|g1|1", "ap3|f-p|g3|0", "aq2|f-p|g2|0", "aq9|f-p|g9|1"),
                driver.rows("SELECT id, feed_id, guid, is_read FROM articles WHERE guid <> 'g5' ORDER BY id"),
            )
            // Starred and read states survived the move; the fetched g5 landed in the canonical feed.
            assertEquals(listOf("aq2|1|600"), driver.rows("SELECT id, is_starred, starred_at FROM articles WHERE id = 'aq2'"))
            assertEquals(listOf("f-p|g5"), driver.rows("SELECT feed_id, guid FROM articles WHERE guid = 'g5'"))
            assertEquals(5L, db.articlesQueries.getGuidsByFeed("f-p").executeAsList().size.toLong())
            assertEquals(emptyList(), db.articlesQueries.getGuidsByFeed("f-q").executeAsList())
            assertEquals(listOf("f-p|t1", "f-p|t2"), driver.rows("SELECT feed_id, tag_id FROM feed_tags ORDER BY 1, 2"))
            assertEquals(listOf("feed|f-q|f-p"), driver.rows("SELECT kind, old_id, new_id FROM ks_id_remap"))
            assertEquals(listOf("f-p|f-q"), driver.rows("SELECT a, b FROM ks_feed_edge"))
            // The edge is sent (capture on) so the other devices merge the same rows; the re-key itself is not.
            assertEquals(listOf("feed_edges|f-p|f-q"), driver.rows("SELECT tbl, pk, pk2 FROM sync_outbox WHERE tbl = 'feed_edges'"))
            // Nothing in the whole outbox names the id that moved, and the merge's marker is gone.
            assertEquals(emptyList(), driver.rows("SELECT tbl, pk, pk2 FROM sync_outbox WHERE pk = 'f-q'"))
            assertEquals(listOf("0"), driver.rows("SELECT COUNT(*) FROM sync_merging"))
            assertEquals(emptyList(), driver.rows("PRAGMA foreign_key_check"))
            // The notification names the feed the user now has.
            val notification = center.items.value.single()
            assertIs<NotificationText.FeedUrlChanged>(notification.text)
            assertEquals(AppNotificationAction.ShowFeedDetail("f-p"), notification.action)

            // Refreshing again — through the stale row of the id that moved, and the canonical one — is fine.
            assertIs<Result.Ok<Int>>(repo.refreshFeed(staleRow))
            val announced = center.items.value.size
            assertEquals(Result.Ok(0), repo.refreshFeed(db.feedsQueries.getById("f-p").executeAsOne()))
            assertEquals(emptyList(), driver.rows("PRAGMA foreign_key_check"))
            assertEquals(listOf("f-p|https://ex.com/new"), driver.rows("SELECT id, url FROM feeds"))
            assertEquals(announced, center.items.value.size, "a refresh of the canonical feed announces nothing")
        } finally {
            driver.close()
        }
    }

    /** The refreshed feed already has the smaller id: it is the canonical one, and the holder folds into it. */
    @Test
    fun aRedirectOntoTheGreaterIdsUrlKeepsTheRefreshedFeedAsTheCanonicalOne(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f-p", now = 100, url = "https://ex.com/old")
            db.insertFeed("f-q", now = 100, url = "https://ex.com/new")
            db.seedArticle("aq1", "f-q", "g1", isRead = 1, readAt = 500)
            db.putValidators("f-p", "p-etag", null)
            db.putValidators("f-q", "q-etag", null)
            val center = NotificationCenter()
            val repo = newRepo(db, driver, redirectOldToNew(), notificationCenter = center)

            assertEquals(Result.Ok(2), repo.refreshFeed(db.feedsQueries.getById("f-p").executeAsOne()))

            assertEquals(listOf("f-p|https://ex.com/new"), driver.rows("SELECT id, url FROM feeds"))
            assertEquals(listOf("aq1|f-p|1"), driver.rows("SELECT id, feed_id, is_read FROM articles WHERE guid = 'g1'"))
            assertEquals(listOf("feed|f-q|f-p"), driver.rows("SELECT kind, old_id, new_id FROM ks_id_remap"))
            assertEquals(AppNotificationAction.ShowFeedDetail("f-p"), center.items.value.single().action)
            // The canonical feed keeps its own device-local state (the fetch rewrites the validators after).
            assertNull(db.fetchStateOf("f-q"))
            assertNotNull(db.fetchStateOf("f-p"))
        } finally {
            driver.close()
        }
    }

    /**
     * A redirect merge whose merged feed already holds the target (its content group came from the
     * holder) writes no URL: `updateUrl` is guarded on the url changing, so it never moves `updated_at` —
     * the content group's stamp, which no capture trigger sends. A stamp only this device held could
     * beat a peer's later edit here while the peer keeps it.
     */
    @Test
    fun aRedirectMergeWhoseHolderContentWinsDoesNotMoveTheContentStampWithoutSendingIt(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f-p", now = 200, url = "https://ex.com/new")
            db.insertFeed("f-q", now = 100, url = "https://ex.com/old")
            // The stored content already equals what the refresh fetches, so only the URL differs.
            driver.execute(null, "UPDATE feeds SET title = 'Feed', site_url = 'https://ex.com'", 0)
            driver.execute(null, "UPDATE sync_capture SET enabled = 1", 0)
            driver.execute(null, "DELETE FROM sync_outbox", 0)
            val repo = newRepo(db, driver, redirectOldToNew())
            assertIs<Result.Ok<Int>>(repo.refreshFeed(db.feedsQueries.getById("f-q").executeAsOne()))
            assertEquals(listOf("200"), driver.rows("SELECT updated_at FROM feeds WHERE id = 'f-p'"))
        } finally {
            driver.close()
        }
    }

    /**
     * The control case: the merged feed's content group came from the refreshed feed, still at the old
     * URL, so the URL is written — moving the content stamp together with a captured change that sends it.
     */
    @Test
    fun aRedirectMergeWhoseRefreshedContentWinsWritesTheUrlAndSendsTheFeed(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f-p", now = 100, url = "https://ex.com/new")
            db.insertFeed("f-q", now = 300, url = "https://ex.com/old")
            driver.execute(null, "UPDATE feeds SET title = 'Feed', site_url = 'https://ex.com'", 0)
            driver.execute(null, "UPDATE sync_capture SET enabled = 1", 0)
            driver.execute(null, "DELETE FROM sync_outbox", 0)
            val repo = newRepo(db, driver, redirectOldToNew())
            assertIs<Result.Ok<Int>>(repo.refreshFeed(db.feedsQueries.getById("f-q").executeAsOne()))
            assertEquals(listOf("f-p|https://ex.com/new|1000"), driver.rows("SELECT id, url, updated_at FROM feeds"))
            assertEquals(listOf("f-p"), driver.rows("SELECT pk FROM sync_outbox WHERE tbl = 'feeds'").distinct())
        } finally {
            driver.close()
        }
    }

    /** `[from]` redirects permanently to `[to]`, which answers [status] with [body]. */
    private fun redirectFetcher(
        from: String,
        to: String,
        status: HttpStatusCode = HttpStatusCode.OK,
        body: String = rssG1G2G5,
    ): FeedFetcher = fetcherWith { request ->
        if (request.url.toString() == from) {
            respond("", HttpStatusCode.MovedPermanently, headersOf(HttpHeaders.Location, to))
        } else {
            respond(body, status)
        }
    }

    /**
     * A redirect to another host onto a URL another feed holds is no proof the two are one feed: nothing
     * is merged, the refreshed feed keeps its URL (UNIQUE(url) would otherwise fail this and every later
     * refresh), the refresh succeeds, and no URL change is announced.
     */
    @Test
    fun aRedirectToAnotherHostOntoAHeldUrlMergesNothingAndLeavesTheUrl(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f-p", now = 100, url = "https://other.example/new")
            db.insertFeed("f-q", now = 100, url = "https://ex.com/old")
            // The stored content already equals what the refresh fetches, so a URL write would be the only feed change.
            driver.execute(null, "UPDATE feeds SET title = 'Feed', site_url = 'https://ex.com'", 0)
            driver.execute(null, "UPDATE sync_capture SET enabled = 1", 0)
            driver.execute(null, "DELETE FROM sync_outbox", 0)
            val center = NotificationCenter()
            var published = 0
            val repo = newRepo(
                db, driver, redirectFetcher("https://ex.com/old", "https://other.example/new"),
                notificationCenter = center, publishIdRemaps = { published++ },
            )
            val row = db.feedsQueries.getById("f-q").executeAsOne()

            assertEquals(Result.Ok(3), repo.refreshFeed(row))
            assertEquals(Result.Ok(0), repo.refreshFeed(row), "a later refresh does not fail either")

            assertEquals(
                listOf("f-p|https://other.example/new", "f-q|https://ex.com/old"),
                driver.rows("SELECT id, url FROM feeds ORDER BY id"),
            )
            assertEquals(listOf("f-q|3"), driver.rows("SELECT feed_id, COUNT(*) FROM articles GROUP BY feed_id"))
            assertEquals(emptyList(), driver.rows("SELECT a, b FROM ks_feed_edge"))
            assertEquals(emptyList(), driver.rows("SELECT kind, old_id FROM ks_id_remap"))
            assertEquals(emptyList(), driver.rows("SELECT tbl, pk FROM sync_outbox WHERE tbl IN ('feeds', 'feed_edges')"))
            assertEquals(emptyList(), center.items.value)
            assertEquals(0, published)
        } finally {
            driver.close()
        }
    }

    /** A redirect to the same host — here http to https — onto a URL another feed holds merges the two. */
    @Test
    fun aSameHostRedirectFromHttpToHttpsOntoAHeldUrlMergesTheTwo(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f-p", now = 100, url = "https://EX.com/feed")
            db.insertFeed("f-q", now = 100, url = "http://ex.com:8080/feed")
            db.seedArticle("aq9", "f-q", "g9")
            val center = NotificationCenter()
            val repo = newRepo(
                db, driver, redirectFetcher("http://ex.com:8080/feed", "https://EX.com/feed"), notificationCenter = center,
            )

            assertIs<Result.Ok<Int>>(repo.refreshFeed(db.feedsQueries.getById("f-q").executeAsOne()))

            assertEquals(listOf("f-p|https://EX.com/feed"), driver.rows("SELECT id, url FROM feeds"))
            assertEquals(listOf("f-p|4"), driver.rows("SELECT feed_id, COUNT(*) FROM articles GROUP BY feed_id"))
            assertEquals(listOf("f-p|f-q"), driver.rows("SELECT a, b FROM ks_feed_edge"))
            assertEquals(AppNotificationAction.ShowFeedDetail("f-p"), center.items.value.single().action)
        } finally {
            driver.close()
        }
    }

    /**
     * A redirected refresh's transaction opens with a write, so it holds the write lock before it reads
     * anything. Forced interleaving: right after the transaction's first statement, another connection
     * tries to start a write, and that first statement is checked to be the write (`recordRedirectEdge`)
     * even for a 301 answered by a 304 with no error to clear, where every other write of the apply
     * phase is skipped.
     */
    @Test
    fun aRedirectedRefreshAnsweredNotModifiedTakesTheWriteLockWithItsFirstStatement(): Unit = runBlocking {
        val (file, rawDriver, _) = fileDb()
        val driver = StatementHookDriver(rawDriver)
        val other = java.sql.DriverManager.getConnection(
            "jdbc:sqlite:${file.absolutePath}",
            java.util.Properties().apply { setProperty("busy_timeout", "0") },
        )
        try {
            val db = works.merc.keryx.app.data.local.db.KeryxDatabase(driver)
            db.insertFeed("f-q", now = 100, url = "https://ex.com/old")
            val repo = newRepo(
                db, driver, redirectFetcher("https://ex.com/old", "https://ex.com/new", status = HttpStatusCode.NotModified),
            )
            var firstStatement: String? = null
            var otherGotTheWriteLock = false
            driver.afterFirstStatementOfNextTransaction = { sql ->
                firstStatement = sql
                otherGotTheWriteLock = try {
                    // A successful BEGIN IMMEDIATE is the write lock; it is ended at once, so the probe
                    // never keeps the refresh waiting.
                    other.createStatement().use { it.execute("BEGIN IMMEDIATE") }
                    other.createStatement().use { it.execute("ROLLBACK") }
                    true
                } catch (e: java.sql.SQLException) {
                    // Only a busy database says the refresh holds the lock; anything else is a failure of the probe.
                    if ((e.errorCode and 0xFF) != SQLITE_BUSY_CODE) throw e
                    false
                }
            }

            val result = repo.refreshFeed(db.feedsQueries.getById("f-q").executeAsOne())

            assertEquals(Result.Ok(0), result)
            assertFalse(otherGotTheWriteLock, "the refresh held the write lock from its first statement")
            assertTrue(
                firstStatement.orEmpty().startsWith("INSERT OR IGNORE INTO ks_feed_edge"),
                "first statement: $firstStatement",
            )
            assertEquals("https://ex.com/new", db.feedsQueries.getById("f-q").executeAsOne().url)
        } finally {
            runCatching { other.createStatement().use { it.execute("ROLLBACK") } }
            other.close()
            rawDriver.close()
        }
    }

    /**
     * A permanent redirect moves the feed's url, and the validators it had were fetched from the old one:
     * an answer of 304 carries none of its own, so the old ones are dropped (the next fetch is
     * unconditional) rather than kept for a url they were never sent to.
     */
    @Test
    fun aRedirectAnsweredNotModifiedDropsTheValidatorsOfTheOldUrl(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f-q", now = 100, url = "https://ex.com/old")
            driver.setFeedFetchState("f-q", etag = "old-etag", lastModified = "old-lm")
            val repo = newRepo(db, driver, redirectFetcher("https://ex.com/old", "https://ex.com/new", status = HttpStatusCode.NotModified))

            assertIs<Result.Ok<Int>>(repo.refreshFeed(db.feedsQueries.getById("f-q").executeAsOne()))

            assertEquals("https://ex.com/new", db.feedsQueries.getById("f-q").executeAsOne().url)
            assertEquals(listOf("f-q|null|null"), driver.rows("SELECT feed_id, etag, last_modified FROM feed_fetch_state"))
        } finally {
            driver.close()
        }
    }

    /** The validators of the response that follows the redirect belong to the new url, and are kept. */
    @Test
    fun aRedirectedRefreshKeepsTheValidatorsOfTheResponseFromTheNewUrl(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f-q", now = 100, url = "https://ex.com/old")
            driver.setFeedFetchState("f-q", etag = "old-etag")
            val fetcher = fetcherWith { request ->
                if (request.url.toString() == "https://ex.com/old") {
                    respond("", HttpStatusCode.MovedPermanently, headersOf(HttpHeaders.Location, "https://ex.com/new"))
                } else {
                    respond(rssG1G2G5, HttpStatusCode.OK, headersOf(HttpHeaders.ETag, "new-etag"))
                }
            }
            val repo = newRepo(db, driver, fetcher)

            assertIs<Result.Ok<Int>>(repo.refreshFeed(db.feedsQueries.getById("f-q").executeAsOne()))

            assertEquals(listOf("f-q|new-etag"), driver.rows("SELECT feed_id, etag FROM feed_fetch_state"))
        } finally {
            driver.close()
        }
    }

    /**
     * A redirect merge that fails part-way rolls the whole apply phase back: both feeds, their URLs, the
     * identity edge and the re-key are as they were, and nothing is left in the outbox or `sync_merging`.
     */
    @Test
    fun aRedirectMergeFailingPartWayRollsBackEverything(): Unit = runBlocking {
        val (rawDriver, _) = inMemoryDb()
        val driver = StatementHookDriver(rawDriver)
        try {
            val db = works.merc.keryx.app.data.local.db.KeryxDatabase(driver)
            db.insertFeed("f-p", now = 100, url = "https://ex.com/new")
            db.insertFeed("f-q", now = 100, url = "https://ex.com/old")
            db.seedArticle("aq9", "f-q", "g9")
            driver.execute(null, "UPDATE sync_capture SET enabled = 1", 0)
            driver.execute(null, "DELETE FROM sync_outbox", 0)
            val repo = newRepo(db, driver, redirectOldToNew())
            // The merge's last statement: everything before it in the transaction has run.
            driver.before = { sql -> if (sql == "DELETE FROM main.sync_merging") throw SimulatedMergeFailure() }

            val failure = runCatching { repo.refreshFeed(db.feedsQueries.getById("f-q").executeAsOne()) }

            driver.before = {}
            // The failure injected after every merge statement ran reached the caller (its own type: a
            // refresh failing earlier would not throw it), so the unchanged state below is a rollback of
            // completed writes, not a refresh that never got there.
            assertIs<SimulatedMergeFailure>(failure.exceptionOrNull(), "result: $failure")
            assertEquals(
                listOf("f-p|https://ex.com/new", "f-q|https://ex.com/old"),
                driver.rows("SELECT id, url FROM feeds ORDER BY id"),
            )
            assertEquals(listOf("aq9|f-q"), driver.rows("SELECT id, feed_id FROM articles"))
            assertEquals(emptyList(), driver.rows("SELECT a, b FROM ks_feed_edge"))
            assertEquals(emptyList(), driver.rows("SELECT kind, old_id FROM ks_id_remap"))
            assertEquals(listOf("0"), driver.rows("SELECT COUNT(*) FROM sync_merging"))
            assertEquals(emptyList(), driver.rows("SELECT tbl, pk FROM sync_outbox"))
        } finally {
            rawDriver.close()
        }
    }

    /** Seeds a redirect onto another feed's URL on the same host; counts the `feed_tags` notifications. */
    private fun redirectMergeSetup(driver: SqlDriver, db: works.merc.keryx.app.data.local.db.KeryxDatabase): () -> Int {
        db.insertTag("t1", "news")
        db.insertFeed("f-p", now = 100, url = "https://ex.com/new")
        db.insertFeed("f-q", now = 100, url = "https://ex.com/old")
        db.insertFeedTag("f-q", "t1")
        val notified = java.util.concurrent.atomic.AtomicInteger()
        // No generated statement of a refresh writes feed_tags: only the merge's own notification reaches it.
        driver.addListener("feed_tags", listener = { notified.incrementAndGet() })
        return { notified.get() }
    }

    /**
     * Publishing the re-keys after a redirect merge is best effort: the merge has committed, so a
     * publisher that throws leaves the refresh Ok, the database merged, and the lists told.
     */
    @Test
    fun aRedirectMergeWhosePublishThrowsStillSucceedsAndNotifies(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val notified = redirectMergeSetup(driver, db)
            var publishes = 0
            val repo = newRepo(
                db, driver, redirectOldToNew(),
                publishIdRemaps = { publishes++; error("simulated publish failure") },
            )

            assertIs<Result.Ok<Int>>(repo.refreshFeed(db.feedsQueries.getById("f-q").executeAsOne()))

            assertEquals(1, publishes, "the merge's re-keys were handed to the publisher")

            assertEquals(listOf("f-p|https://ex.com/new"), driver.rows("SELECT id, url FROM feeds"))
            assertEquals(listOf("f-p|t1"), driver.rows("SELECT feed_id, tag_id FROM feed_tags"))
            assertEquals(1, notified())
        } finally {
            driver.close()
        }
    }

    /** A publish cancelled midway propagates the cancellation, and the committed merge is still announced. */
    @Test
    fun aRedirectMergeWhosePublishIsCancelledPropagatesItAndStillNotifies(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            val notified = redirectMergeSetup(driver, db)
            val repo = newRepo(
                db, driver, redirectOldToNew(),
                publishIdRemaps = { throw kotlinx.coroutines.CancellationException("simulated cancellation") },
            )

            val failure = runCatching { repo.refreshFeed(db.feedsQueries.getById("f-q").executeAsOne()) }

            assertIs<kotlinx.coroutines.CancellationException>(failure.exceptionOrNull(), "result: $failure")
            assertEquals(1, notified())
            assertEquals(listOf("f-p|https://ex.com/new"), driver.rows("SELECT id, url FROM feeds"))
        } finally {
            driver.close()
        }
    }

    /**
     * Wired to the real [IdRemaps.publishFromDb], as production is: the redirect merge's publish
     * re-reads `ks_id_remap` after the commit, so a holder sees every tag/folder re-key the table holds.
     */
    @Test
    fun aRedirectMergePublishesTheIdRemapTableThroughIdRemaps(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            redirectMergeSetup(driver, db)
            val remaps = IdRemaps(db, Dispatchers.Unconfined)
            remaps.awaitLoaded()
            // A re-key recorded after the initial load, which only a publish brings to the holders.
            driver.execute(null, "INSERT INTO ks_id_remap (kind, old_id, new_id) VALUES ('tag', 't-old', 't1')", 0)
            assertEquals(emptyMap(), remaps.current.value.tagIds)
            val repo = newRepo(db, driver, redirectOldToNew(), publishIdRemaps = { remaps.publishFromDb() })

            assertIs<Result.Ok<Int>>(repo.refreshFeed(db.feedsQueries.getById("f-q").executeAsOne()))

            assertEquals(mapOf("t-old" to "t1"), remaps.current.value.tagIds)
            // The feed re-key the merge recorded reaches the holders too, not only the table.
            assertEquals(mapOf("f-q" to "f-p"), remaps.current.value.feedIds)
            assertEquals(listOf("feed|f-q|f-p"), driver.rows("SELECT kind, old_id, new_id FROM ks_id_remap WHERE kind = 'feed'"))
        } finally {
            driver.close()
        }
    }

    /**
     * The local merge folds two articles of the same key, and the survivor (the larger rowid, on the
     * canonical feed) takes the other one's newer body: its rowid is registered in `ks_search_pending`
     * by the merge, so the refresh's index catch-up recomputes its `search_text` from the new body.
     */
    @Test
    fun aRedirectMergeRegistersTheSurvivorWhoseBodyChangedForSearchRecompute(): Unit = runBlocking {
        val (rawDriver, _) = inMemoryDb()
        val driver = StatementHookDriver(rawDriver)
        try {
            val db = works.merc.keryx.app.data.local.db.KeryxDatabase(driver)
            db.insertFeed("f-p", now = 100, url = "https://ex.com/new")
            db.insertFeed("f-q", now = 100, url = "https://ex.com/old")
            // Inserted first (smaller rowid) with the newer body; the canonical feed's copy is the survivor.
            db.seedArticle("aq7", "f-q", "g7")
            driver.execute(null, "UPDATE articles SET content = 'fresh words', body_updated_at = 500 WHERE id = 'aq7'", 0)
            db.seedArticle("ap7", "f-p", "g7")
            val survivorRowid = driver.rows("SELECT rowid FROM articles WHERE id = 'ap7'").single()
            var pendingAfterMerge: List<String>? = null
            driver.after = { sql ->
                if (sql == "DELETE FROM main.sync_merging") pendingAfterMerge = rawDriver.rows("SELECT rowid FROM ks_search_pending")
            }
            val repo = newRepo(db, driver, redirectOldToNew())

            assertIs<Result.Ok<Int>>(repo.refreshFeed(db.feedsQueries.getById("f-q").executeAsOne()))

            assertEquals(listOf(survivorRowid), pendingAfterMerge)
            assertEquals(
                listOf("$survivorRowid|f-p|fresh words|fresh words"),
                driver.rows("SELECT rowid, feed_id, content, search_text FROM articles WHERE guid = 'g7'"),
            )
            assertEquals(emptyList(), driver.rows("SELECT rowid FROM ks_search_pending"))
        } finally {
            rawDriver.close()
        }
    }

    /**
     * The same merge when the redirect's target answers with no article at all: the survivor's changed body
     * is still registered in `ks_search_pending`, so the refresh catches the index up even though nothing
     * it fetched would have asked for that — otherwise the old text stays searchable until some later
     * refresh happens to fetch an article.
     */
    @Test
    fun aRedirectMergeCatchesTheSearchIndexUpEvenWhenTheResponseCarriesNoArticle(): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            db.insertFeed("f-p", now = 100, url = "https://ex.com/new")
            db.insertFeed("f-q", now = 100, url = "https://ex.com/old")
            db.seedArticle("aq7", "f-q", "g7")
            driver.execute(null, "UPDATE articles SET content = 'fresh words', body_updated_at = 500 WHERE id = 'aq7'", 0)
            db.seedArticle("ap7", "f-p", "g7")
            val repo = newRepo(db, driver, redirectFetcher(from = "https://ex.com/old", to = "https://ex.com/new", body = RSS_NO_ITEMS))

            assertIs<Result.Ok<Int>>(repo.refreshFeed(db.feedsQueries.getById("f-q").executeAsOne()))

            assertEquals(listOf("f-p|fresh words|fresh words"), driver.rows("SELECT feed_id, content, search_text FROM articles WHERE guid = 'g7'"))
            assertEquals(emptyList(), driver.rows("SELECT rowid FROM ks_search_pending"))
        } finally {
            driver.close()
        }
    }

    private fun reviveSetup(
        refreshedId: String, holderId: String, refreshedDeletedAt: Long?, holderDeletedAt: Long?,
    ): Triple<SqlDriver, works.merc.keryx.app.data.local.db.KeryxDatabase, FeedRepository> {
        val (driver, db) = inMemoryDb()
        db.insertFeed(refreshedId, now = 100, url = "https://ex.com/old", deletedAt = refreshedDeletedAt)
        db.insertFeed(holderId, now = 100, url = "https://ex.com/new", deletedAt = holderDeletedAt)
        driver.execute(null, "UPDATE sync_capture SET enabled = 1", 0)
        driver.execute(null, "DELETE FROM sync_outbox", 0)
        return Triple(driver, db, newRepo(db, driver, redirectOldToNew()))
    }

    /** The user still has one of the two feeds, so the merged feed is theirs: a stamped re-subscribe that syncs. */
    @Test
    fun aRedirectMergingALiveFeedIntoATombstoneRevivesItAboveEveryFoldedStamp(): Unit = runBlocking {
        for ((refreshed, holder) in listOf("f-q" to "f-p", "f-p" to "f-q")) {
            // The refreshed feed is alive and the holder a tombstone stamped at 5000 (clock: 1000).
            val (driver, db, repo) = reviveSetup(refreshed, holder, refreshedDeletedAt = null, holderDeletedAt = 5000)
            try {
                assertIs<Result.Ok<Int>>(repo.refreshFeed(db.feedsQueries.getById(refreshed).executeAsOne()))
                val merged = db.feedsQueries.getById("f-p").executeAsOne()
                assertNull(merged.deleted_at, "refreshed=$refreshed")
                assertEquals(5001L, merged.deleted_updated_at, "refreshed=$refreshed")
                assertEquals("https://ex.com/new", merged.url)
                assertEquals(listOf("feeds|f-p"), driver.rows("SELECT tbl, pk FROM sync_outbox WHERE tbl = 'feeds' ORDER BY seq").distinct(), "refreshed=$refreshed")
            } finally {
                driver.close()
            }
        }
    }

    @Test
    fun aRedirectMergingATombstoneIntoALiveFeedAlsoKeepsTheMergedFeedAliveAboveBothStamps(): Unit = runBlocking {
        // The holder is alive; the refreshed feed's own row is the tombstone (stamped 7000, past the clock).
        val (driver, db, repo) = reviveSetup("f-q", "f-p", refreshedDeletedAt = 7000, holderDeletedAt = null)
        try {
            assertIs<Result.Ok<Int>>(repo.refreshFeed(db.feedsQueries.getById("f-q").executeAsOne()))
            val merged = db.feedsQueries.getById("f-p").executeAsOne()
            assertNull(merged.deleted_at)
            assertEquals(7001L, merged.deleted_updated_at)
            assertTrue(driver.rows("SELECT pk FROM sync_outbox WHERE tbl = 'feeds'").contains("f-p"))
        } finally {
            driver.close()
        }
    }

    @Test
    fun aRedirectMergingTwoTombstonesLeavesTheMergedFeedDeleted(): Unit = runBlocking {
        val (driver, db, repo) = reviveSetup("f-q", "f-p", refreshedDeletedAt = 3000, holderDeletedAt = 5000)
        try {
            assertIs<Result.Ok<Int>>(repo.refreshFeed(db.feedsQueries.getById("f-q").executeAsOne()))
            val merged = db.feedsQueries.getById("f-p").executeAsOne()
            assertEquals(5000L, merged.deleted_at)
            assertEquals(5000L, merged.deleted_updated_at)
            assertEquals(listOf("f-p"), driver.rows("SELECT id FROM feeds"))
        } finally {
            driver.close()
        }
    }
}

/** [id]'s device-local fetch state (`feed_fetch_state`), or `null` when it has none. */
private fun works.merc.keryx.app.data.local.db.KeryxDatabase.fetchStateOf(id: String): Feed_fetch_state? =
    feed_fetch_stateQueries.getByFeedId(id).executeAsOneOrNull()
