package works.merc.keryx.app.presentation.home

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import works.merc.keryx.app.core.ArticleBody
import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.OPENED_BODY_FETCH_DELAY_MS
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.data.cloud.CloudFileMeta
import works.merc.keryx.app.data.cloud.CloudStorage
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.domain.BodyFileName
import works.merc.keryx.app.domain.BodyProblem
import works.merc.keryx.app.fileDb
import works.merc.keryx.app.insert
import works.merc.keryx.app.insertFeed
import java.lang.reflect.Proxy
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** An opened article whose text is not on this device: what the reader shows while it is fetched, and afterwards. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class HomeViewModelMissingBodyTest {

    private lateinit var scheduler: TestCoroutineScheduler
    private lateinit var driver: LookupFailingDriver
    private lateinit var db: KeryxDatabase
    private var fixture: HomeViewModelFixture? = null

    /** Every body file asked for; each download fails, so a text only ever arrives through the database here. */
    private val asked = mutableListOf<String>()
    private var connected = true

    @BeforeTest
    fun setUp() {
        scheduler = TestCoroutineScheduler()
        Dispatchers.setMain(StandardTestDispatcher(scheduler))
        driver = LookupFailingDriver(fileDb(foreignKeys = true).second)
        db = KeryxDatabase(driver)
        db.insertFeed("f1")
        for ((id, at) in listOf("a1" to 3000L, "a2" to 2000L, "a3" to 1000L)) {
            db.articlesQueries.insert(
                id = id, feed_id = "f1", guid = id, url = "https://article/$id", title = "Title $id",
                summary = null, content = null, author = null, published_at = at,
                thumbnail_url = null, is_read = 0L, read_at = null, is_starred = 0L, starred_at = null,
                cached_at = 0L, search_text = "", updated_at = 0L, created_at = 0L,
            )
            driver.execute(null, "UPDATE articles SET body_kind = 2, body_hash = '${hash(id)}' WHERE id = '$id'", 0)
            driver.execute(null, "INSERT INTO ks_body_location (hash, seq, count, pack) VALUES ('${hash(id)}', 0, 1, '${pack(id)}')", 0)
        }
    }

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private fun text(id: String) = "Text of $id"
    private fun hash(id: String) = ArticleBody.hashOf(text(id), null)!!
    private fun pack(id: String) = BodyFileName(id.drop(1).toLong(), 1, "0123456789abcdef".repeat(2)).fileName

    private val failing = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(CloudStorage::class.java)) { _, method, args ->
        when (method.name) {
            "download" -> {
                asked += (args[0] as String).removePrefix("/")
                Result.Err(CloudStorageException("offline"))
            }
            "metadata" -> Result.Err(CloudStorageException("offline"))
            else -> throw UnsupportedOperationException(method.name)
        }
    } as CloudStorage

    private fun runVmTest(body: suspend TestScope.(HomeViewModel) -> Unit) = runTest(scheduler) {
        try {
            val made = newHomeViewModel(driver, db, cloudProvider = { failing.takeIf { connected } }).also { fixture = it }
            backgroundScope.launch { made.vm.articles.collect {} }
            testScheduler.runCurrent()
            body(made.vm)
        } finally {
            fixture?.stop()
            driver.close()
        }
    }

    private fun HomeViewModel.row(id: String) = articles.value.single { it.id == id }

    /** What a sync does once it has the text. */
    private fun store(id: String) {
        driver.execute(null, "UPDATE articles SET content = '${text(id)}', held_body_hash = body_hash WHERE id = '$id'", 0)
        driver.notifyListeners("articles")
    }

    private fun HomeViewModel.header() = assertIs<ReaderContent.Header>(readerContent.value)

    @Test
    fun theHeaderIsShownWhileTheTextIsFetchedAndTheReasonWhenItCannotBe() = runVmTest { vm ->
        vm.selectArticle(vm.row("a1"))
        testScheduler.runCurrent()
        assertEquals("a1" to true, vm.header().row.id to vm.header().bodyPending)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(pack("a1")), asked)
        assertEquals(false to BodyProblem.UNREACHABLE, vm.header().bodyPending to vm.header().problem)

        vm.selectArticle(vm.row("a1"))
        testScheduler.runCurrent()
        assertEquals(true to null, vm.header().bodyPending to vm.header().problem, "choosing it again tries again")
        testScheduler.advanceUntilIdle()
        assertEquals(2, asked.size)
    }

    @Test
    fun aTextASyncBringsIsShownWithTheStateSetMeanwhile() = runVmTest { vm ->
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()
        vm.toggleStarSelected()
        store("a1")
        testScheduler.advanceUntilIdle()
        val shown = assertIs<ReaderContent.Full>(vm.readerContent.value).article
        assertEquals(text("a1"), shown.content)
        assertEquals(1L to 1L, shown.is_read to shown.is_starred)
    }

    @Test
    fun withNoStorageConnectedTheReasonSaysSo() = runVmTest { vm ->
        connected = false
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()
        assertEquals(BodyProblem.NOT_CONNECTED, vm.header().problem)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun movingPastArticlesFetchesOnlyTheOneStayedOn() = runVmTest { vm ->
        for (id in listOf("a1", "a2", "a3")) {
            vm.selectArticle(vm.row(id))
            testScheduler.advanceTimeBy(OPENED_BODY_FETCH_DELAY_MS / 2)
        }
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(pack("a3")), asked)
    }

    @Test
    fun aPageHeldReadyIsNotFetchedForAndATextArrivingAfterTheArticleWasLeftIsNotShown() = runVmTest { vm ->
        vm.requestArticleContent("a2")
        testScheduler.advanceUntilIdle()
        assertTrue(asked.isEmpty())
        assertEquals(setOf("a2"), vm.articleContentsUnavailable.value)

        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        store("a2")
        testScheduler.advanceUntilIdle()
        assertEquals(text("a2"), vm.articleContents.value.getValue("a2").content, "kept for when it is swiped away")

        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()
        vm.selectFilter(ArticleFilter.Starred)
        store("a1")
        testScheduler.advanceUntilIdle()
        assertEquals(ReaderContent.None, vm.readerContent.value)
    }

    /** Left before its fetch began, the article is not fetched for, even if the next one cannot be read. */
    @Test
    fun anArticleLeftBeforeItsFetchBeganIsNotFetchedForWhileTheNextOneIsRead() = runVmTest { vm ->
        vm.selectArticle(vm.row("a1"))
        testScheduler.runCurrent()
        assertEquals("a1", vm.header().row.id)
        driver.failingId = "a2"
        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        assertEquals("a2", vm.header().row.id)
        assertTrue(asked.isEmpty(), "$asked")
    }

    /** The article chosen next turned out to be deleted: the one still shown goes on being fetched. */
    @Test
    fun theArticleStillShownIsFetchedOnceTheNextOneTurnsOutToBeGone() = runVmTest { vm ->
        vm.selectArticle(vm.row("a1"))
        testScheduler.runCurrent()
        val gone = vm.row("a2")
        driver.execute(null, "UPDATE articles SET deleted_at = 1 WHERE id = 'a2'", 0)
        vm.selectArticle(gone)
        testScheduler.advanceUntilIdle()
        assertEquals("a1", vm.header().row.id)
        assertEquals(listOf(pack("a1")), asked)
    }

    /** A copy held from before the article named a text has none to show, so it must not stand in for the one being fetched. */
    @Test
    fun aHeldCopyWithoutTheTextGoesOnceTheArticleIsOpened() = runVmTest { vm ->
        driver.execute(null, "UPDATE articles SET body_kind = 0, body_hash = NULL WHERE id = 'a2'", 0)
        vm.requestArticleContent("a2")
        testScheduler.advanceUntilIdle()
        assertEquals(setOf("a2"), vm.articleContents.value.keys)
        driver.execute(null, "UPDATE articles SET body_kind = 2, body_hash = '${hash("a2")}' WHERE id = 'a2'", 0)

        vm.selectArticle(vm.row("a2"))
        testScheduler.advanceUntilIdle()
        assertEquals(BodyProblem.UNREACHABLE, vm.header().problem)
        assertTrue(vm.articleContents.value.isEmpty())

        store("a2")
        testScheduler.advanceUntilIdle()
        assertEquals(text("a2"), vm.articleContents.value.getValue("a2").content)
    }
}

/** Fails every lookup of the article [failingId] by its id, as one that waited out a write's lock does. */
private class LookupFailingDriver(private val delegate: SqlDriver) : SqlDriver by delegate {
    var failingId: String? = null

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> {
        val failing = failingId
        if (failing != null && binders != null && "FROM articles" in sql && "ks_id_remap" in sql) {
            val bound = mutableListOf<Any?>()
            val recorder = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SqlPreparedStatement::class.java)) { _, _, args ->
                bound += args.last()
                null
            }
            (recorder as SqlPreparedStatement).binders()
            if (failing in bound) throw IllegalStateException("simulated")
        }
        return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
    }
}
