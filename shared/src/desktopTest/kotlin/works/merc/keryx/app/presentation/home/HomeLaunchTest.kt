package works.merc.keryx.app.presentation.home

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import works.merc.keryx.app.awaitCondition
import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.core.SETTING_ARTICLE_LIST_DEFAULT_UNREAD_ONLY
import works.merc.keryx.app.data.local.LocalSettings
import works.merc.keryx.app.data.local.LocalSettingsStore
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.domain.FeedIdentitySql
import works.merc.keryx.app.domain.IdRemap
import works.merc.keryx.app.domain.IdRemaps
import works.merc.keryx.app.domain.loadIdRemap
import works.merc.keryx.app.fileDb
import works.merc.keryx.app.insert
import works.merc.keryx.app.insertFeed
import works.merc.keryx.app.insertTag
import works.merc.keryx.app.platform.AppDirs
import works.merc.keryx.app.platform.FileIO
import works.merc.keryx.app.presentation.settings.FakeManualSync
import works.merc.keryx.app.rekeyTagForTest
import works.merc.keryx.app.stampArticleDeleted
import works.merc.keryx.app.testThreadDispatcher
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The restored state is read before [HomeViewModel] is built ([prepareHomeLaunch]) and handed to it.
 * Run as in production: the read and every query on background threads, the construction on a main
 * thread of its own, against a database file (one shared in-memory connection could not serve them).
 *
 * Fixture: feeds f0 and f1 both hold the article with guid "g" — a0 in f0, a1 in f1 — and the saved
 * state is f1's list with a1 open, so merging f1 into f0 moves both.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeLaunchTest {
    private val main = testThreadDispatcher("home-launch-main")
    private val dir = FileIO.join(AppDirs.tempDir(), "home-launch-test-${Random.nextInt()}")
    private lateinit var driver: ThreadRecordingDriver
    private lateinit var db: KeryxDatabase
    private lateinit var remaps: IdRemaps
    private var fixture: HomeViewModelFixture? = null

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(main)
        driver = ThreadRecordingDriver(fileDb(foreignKeys = true).second)
        db = KeryxDatabase(driver)
        db.insertFeed("f0")
        db.insertFeed("f1")
        db.insertArticle("a0", "f0")
        db.insertArticle("a1", "f1")
        remaps = IdRemaps(db)
        save(LocalSettings(lastFilter = "feed:f1", lastArticleId = "a1", lastFocusedPane = "ArticleDetail"))
    }

    @AfterTest
    fun tearDown() {
        runBlocking { fixture?.stop() }
        driver.close()
        Dispatchers.resetMain()
        main.close()
    }

    private fun save(settings: LocalSettings) = LocalSettingsStore(dirOverride = dir).save(settings)

    private fun KeryxDatabase.insertArticle(id: String, feedId: String) {
        articlesQueries.insert(
            id = id, feed_id = feedId, guid = "g", url = "https://article/$id", title = "Title $id",
            summary = null, content = "Body $id", author = null, published_at = 1000L,
            thumbnail_url = null, is_read = 1L, read_at = 1L, is_starred = 0L, starred_at = null,
            cached_at = 0L, search_text = "", updated_at = 0L, created_at = 0L,
        )
    }

    /**
     * Builds the ViewModel on the main thread from a launch read off it. [afterRead] runs in the gap
     * between the two — a sync merge or a background refresh committing just then.
     */
    private suspend fun build(afterRead: suspend () -> Unit = {}): HomeViewModel = withContext(main) {
        driver.threads.clear()
        newHomeViewModel(
            driver, db,
            dispatcher = Dispatchers.Default,
            dbWriteDispatcher = Dispatchers.Default.limitedParallelism(1),
            repositoryDispatcher = Dispatchers.Default,
            idRemaps = remaps,
            settingsDir = dir,
            // The real controller the fixture would build reads the database unconfined, on this thread.
            manualSync = FakeManualSync(),
            prepareLaunch = { sources ->
                runBlocking(Dispatchers.Default) { prepareHomeLaunch(sources).also { afterRead() } }
                    .also { driver.threads.clear() }
            },
        ).also { fixture = it }.vm
    }

    @Test
    fun buildingTheViewModelReadsNothingOnTheMainThread() = runBlocking<Unit> {
        val vm = build()

        // Already the final state: nothing is corrected after the first frame.
        assertEquals(ArticleFilter.Feed("f1"), vm.filter.value)
        assertEquals("a1", vm.selectedArticle.value?.id)
        assertEquals(InitialHomePane.ArticleDetail, vm.initialHomePane)

        awaitCondition { vm.articles.value.isNotEmpty() }
        withContext(main) {} // what the construction queued on the main thread has run too
        assertTrue(driver.threads.isNotEmpty(), "precondition: the queries are recorded")
        assertEquals(emptyList(), driver.threads.filter { it.startsWith("home-launch-main") })
    }

    /** The default list mode comes from the database (a synced setting) until this device has its own. */
    @Test
    fun theDefaultListModeIsReadAheadToo() = runBlocking<Unit> {
        db.global_settingsQueries.upsert(SETTING_ARTICLE_LIST_DEFAULT_UNREAD_ONLY, "true", 1L)

        val vm = build()

        assertTrue(vm.unreadOnly.value)
        assertEquals(emptyList(), driver.threads.filter { it.startsWith("home-launch-main") })
    }

    @Test
    fun aFeedMergeBetweenTheReadAndTheConstructionMovesTheRestoredState() = runBlocking<Unit> {
        val vm = build(afterRead = {
            db.transaction { FeedIdentitySql.mergeLocally(driver, "f1", "f0") }
            driver.notifyListeners("feeds", "articles", "feed_tags", "feed_fetch_state")
            remaps.publishFromDb()
        })

        awaitCondition { vm.filter.value == ArticleFilter.Feed("f0") && vm.selectedArticle.value?.id == "a0" }
        awaitCondition { vm.articles.value.map { it.id } == listOf("a0") }
    }

    @Test
    fun anArticleDeletedBetweenTheReadAndTheConstructionLeavesTheList() = runBlocking<Unit> {
        val vm = build(afterRead = {
            driver.stampArticleDeleted("a1", deletedAt = 5L)
            driver.notifyListeners("articles")
        })

        // Its pin (restored because it was read) would otherwise keep it on the list.
        vm.setUnreadOnly(true)
        // Content, not just non-null: the body is Pending until the list has emitted, and before that the
        // list is empty, so "a1 is absent" would hold without anything having been decided.
        awaitCondition { vm.articleListBody.value == ArticleListBody.Content && vm.articles.value.none { it.id == "a1" } }
    }

    @Test
    fun aReadStateChangedBetweenTheReadAndTheConstructionShows() = runBlocking<Unit> {
        val vm = build(afterRead = {
            driver.execute(null, "UPDATE articles SET is_read = 0, read_at = 5 WHERE id = 'a1'", 0)
            driver.notifyListeners("articles")
        })

        awaitCondition { vm.selectedArticle.value?.is_read == 0L }
    }

    /**
     * The re-key map's first load fails with the open that failed, and counts as finished; after the
     * retry the saved tag must still be found under the id it has now.
     */
    @Test
    fun aTagIsRestoredUnderItsReKeyedIdAfterTheFirstLoadFailed() = runBlocking<Unit> {
        db.insertTag("t-old", "News")
        driver.rekeyTagForTest("t-old", "t-new")
        save(LocalSettings(lastFilter = "tag:t-old"))
        var failed = false
        remaps = IdRemaps(
            load = {
                if (!failed) {
                    failed = true
                    error("the database did not open")
                }
                loadIdRemap(db)
            },
            dispatcher = Dispatchers.Default,
        )
        remaps.awaitLoaded()
        assertEquals(IdRemap.EMPTY, remaps.current.value, "precondition: the first load failed")

        val vm = build()

        assertEquals(ArticleFilter.Tag("t-new"), vm.filter.value)
        assertTrue(vm.filterRestoredOnLaunch)
    }

    private class ThreadRecordingDriver(private val delegate: SqlDriver) : SqlDriver by delegate {
        val threads = CopyOnWriteArrayList<String>()

        override fun <R> executeQuery(
            identifier: Int?,
            sql: String,
            mapper: (SqlCursor) -> QueryResult<R>,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<R> {
            threads += Thread.currentThread().name
            return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
        }

        override fun execute(
            identifier: Int?,
            sql: String,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<Long> {
            threads += Thread.currentThread().name
            return delegate.execute(identifier, sql, parameters, binders)
        }
    }
}
