package works.merc.keryx.app.presentation.home

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import kotlinx.coroutines.CompletableDeferred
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
import works.merc.keryx.app.data.local.LocalSettings
import works.merc.keryx.app.data.local.LocalSettingsStore
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.domain.BodyFileName
import works.merc.keryx.app.domain.BodyProblem
import works.merc.keryx.app.domain.FakeCloudStorage
import works.merc.keryx.app.domain.FeedIdentitySql
import works.merc.keryx.app.domain.plantBodies
import works.merc.keryx.app.fileDb
import works.merc.keryx.app.insert
import works.merc.keryx.app.insertFeed
import works.merc.keryx.app.platform.AppDirs
import works.merc.keryx.app.platform.FileIO
import works.merc.keryx.app.platform.StoredBody
import java.lang.reflect.Proxy
import kotlin.random.Random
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
    private lateinit var driver: FaultySqlDriver
    private lateinit var dbPath: String

    /** What [driver] passes everything on to. */
    private lateinit var lookups: LookupFailingDriver
    private lateinit var db: KeryxDatabase
    private var fixture: HomeViewModelFixture? = null

    /** Every body file asked for; each download fails, so a text only ever arrives through the database here. */
    private val asked = mutableListOf<String>()
    private var connected = true

    /** Runs when a body file is asked for, before the answer. */
    private var onAsk: suspend (String) -> Unit = {}

    /** Set to make looking up the connected storage throw, as reading its state may. */
    private var lookupFails = false

    @BeforeTest
    fun setUp() {
        scheduler = TestCoroutineScheduler()
        Dispatchers.setMain(StandardTestDispatcher(scheduler))
        val (file, fileDriver, _) = fileDb(foreignKeys = true)
        lookups = LookupFailingDriver(fileDriver)
        dbPath = file.absolutePath
        driver = FaultySqlDriver(lookups)
        db = KeryxDatabase(driver)
        db.insertFeed("f1")
        for ((id, at) in listOf("a1" to 3000L, "a2" to 2000L, "a3" to 1000L)) insertWithoutText(id, "f1", guid = id, at)
    }

    /** An article that names its text ([text]) without holding it, and where that is ([pack]). */
    private fun insertWithoutText(id: String, feedId: String, guid: String, at: Long, textOf: String = id) {
        db.articlesQueries.insert(
            id = id, feed_id = feedId, guid = guid, url = "https://article/$id", title = "Title $id",
            summary = null, content = null, author = null, published_at = at,
            thumbnail_url = null, is_read = 0L, read_at = null, is_starred = 0L, starred_at = null,
            cached_at = 0L, search_text = "", updated_at = 0L, created_at = 0L,
        )
        driver.execute(null, "UPDATE articles SET body_kind = 2, body_hash = '${hash(textOf)}' WHERE id = '$id'", 0)
        placeOf(textOf)
    }

    /** What a receive tells: where the text [id] is. */
    private fun placeOf(id: String) {
        driver.execute(null, "INSERT OR IGNORE INTO ks_body_location (hash, seq, count, pack) VALUES ('${hash(id)}', 0, 1, '${pack(id)}')", 0)
    }

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private fun text(id: String) = "Text of $id"
    private fun hash(id: String) = ArticleBody.hashOf(text(id), null)!!
    private fun pack(id: String) = BodyFileName(id.drop(1).toLong(), 1, "0123456789abcdef".repeat(2)).fileName

    private val failing = object : CloudStorage by unsupported() {
        override suspend fun download(path: String, destPath: String): Result<CloudFileMeta> {
            val name = path.removePrefix("/")
            asked += name
            onAsk(name)
            return Result.Err(CloudStorageException("offline"))
        }

        override suspend fun metadata(path: String): Result<CloudFileMeta?> = Result.Err(CloudStorageException("offline"))
    }

    private fun unsupported() = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(CloudStorage::class.java)) { _, method, _ ->
        throw UnsupportedOperationException(method.name)
    } as CloudStorage

    /** What is connected, while [connected]. */
    private var storage: CloudStorage = failing

    private fun runVmTest(settingsDir: String? = null, body: suspend TestScope.(HomeViewModel) -> Unit) = runTest(scheduler) {
        try {
            val made = newHomeViewModel(driver, db, settingsDir = settingsDir, cloudProvider = { check(!lookupFails) { "database is locked" }; storage.takeIf { connected } }, localDbPath = dbPath).also { fixture = it }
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
    private fun store(id: String, text: String = text(id)) {
        driver.execute(null, "UPDATE articles SET content = '$text', held_body_hash = body_hash WHERE id = '$id'", 0)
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

    /** The lists hear of it only once it is searchable, which here never comes. */
    @Test
    fun aFetchedTextIsShownBeforeItIsIndexed() {
        val cloud = FakeCloudStorage()
        val name = cloud.plantBodies(7, StoredBody(hash("a1"), ArticleBody.KIND_CONTENT, text("a1").encodeToByteArray()) to null)
        driver.execute(null, "UPDATE ks_body_location SET pack = '${name.fileName}' WHERE hash = '${hash("a1")}'", 0)
        storage = cloud
        runVmTest { vm ->
            driver.failQuery = { "ks_search_pending" in it }
            vm.selectArticle(vm.row("a1"))
            testScheduler.advanceUntilIdle()
            assertEquals(text("a1"), assertIs<ReaderContent.Full>(vm.readerContent.value).article.content)
        }
    }

    /** Nothing is chosen at launch, so nothing else would start the fetch. */
    @Test
    fun theTextOfTheArticleRestoredAtLaunchIsFetched() {
        val dir = FileIO.join(AppDirs.tempDir(), "home-vm-missing-body-${Random.nextInt()}")
        LocalSettingsStore(dirOverride = dir).save(LocalSettings(lastFilter = "all", lastArticleId = "a1"))
        runVmTest(settingsDir = dir) { vm ->
            assertEquals("a1" to true, vm.header().row.id to vm.header().bodyPending)
            testScheduler.advanceUntilIdle()
            assertEquals(listOf(pack("a1")), asked)
            assertEquals(false to BodyProblem.UNREACHABLE, vm.header().bodyPending to vm.header().problem)
            store("a1")
            testScheduler.advanceUntilIdle()
            assertEquals(text("a1"), assertIs<ReaderContent.Full>(vm.readerContent.value).article.content)
        }
    }

    /** A sync brought an edit of the article while its earlier text was being asked for. */
    @Test
    fun aTextReplacedWhileItIsFetchedIsAskedForByItsNewName() = runVmTest { vm ->
        val held = CompletableDeferred<Unit>()
        onAsk = { name -> if (name == pack("a1")) held.await() }
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(pack("a1")), asked)
        driver.execute(null, "UPDATE articles SET body_hash = '${hash("a3")}' WHERE id = 'a1'", 0)
        driver.notifyListeners("articles")
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(pack("a1"), pack("a3")), asked)
        assertEquals(BodyProblem.UNREACHABLE, vm.header().problem)
    }

    /** A feed merge gives the article another id while its text is asked for: the reason, and then the text, are the article's still. */
    @Test
    fun theReasonAndTheTextReachAnArticleGivenAnotherIdMeanwhile() = runVmTest { vm ->
        val held = CompletableDeferred<Unit>()
        onAsk = { held.await() }
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()
        db.insertFeed("f0")
        insertWithoutText("a0", "f0", guid = "a1", at = 3000L, textOf = "a1")
        db.transaction { FeedIdentitySql.mergeLocally(driver, "f1", "f0") }
        driver.notifyListeners("feeds", "articles", "feed_tags", "feed_fetch_state")
        testScheduler.advanceUntilIdle()
        val id = "a0"
        assertEquals(id, db.articlesQueries.resolveId("a1").executeAsOne())
        held.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(id to BodyProblem.UNREACHABLE, vm.header().row.id to vm.header().problem)
        store(id, text = text("a1"))
        testScheduler.advanceUntilIdle()
        val shown = assertIs<ReaderContent.Full>(vm.readerContent.value).article
        assertEquals(id to text("a1"), shown.id to shown.content)
    }

    /** One failure on this device ends neither the wait for the text nor the reader's chance to show it. */
    @Test
    fun aTextASyncBringsAfterAFaultOfThisDeviceIsShown() = runVmTest { vm ->
        lookupFails = true
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()
        assertEquals(false to BodyProblem.LOCAL_FAULT, vm.header().bodyPending to vm.header().problem)
        lookupFails = false
        store("a1")
        testScheduler.advanceUntilIdle()
        assertEquals(text("a1"), assertIs<ReaderContent.Full>(vm.readerContent.value).article.content)
    }

    /** The row is read again at each change; one read that waits out another writer's lock must not be the last. */
    @Test
    fun aTextASyncBringsIsShownThoughReadingItsRowFailsAtFirst() = runVmTest { vm ->
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()
        assertEquals(BodyProblem.UNREACHABLE, vm.header().problem)
        driver.failQuery = { "ks_id_remap" in it && it.startsWith("SELECT articles.") }
        store("a1")
        testScheduler.runCurrent()
        assertEquals(BodyProblem.LOCAL_FAULT, vm.header().problem)
        driver.failQuery = { false }
        testScheduler.advanceUntilIdle()
        assertEquals(text("a1"), assertIs<ReaderContent.Full>(vm.readerContent.value).article.content)
    }

    /** Texts are stored in a file at a time: one stored while the row could not be read ends the wait to read it again. */
    @Test
    fun aRowThatCouldNotBeReadIsReadAgainAfterAShortWaitEachTime() = runVmTest { vm ->
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()
        fun failOnceMore() {
            driver.failQuery = { "ks_id_remap" in it && it.startsWith("SELECT articles.") }
            driver.notifyListeners("articles")
            testScheduler.runCurrent()
            assertEquals(BodyProblem.LOCAL_FAULT, vm.header().problem)
            driver.failQuery = { false }
        }
        repeat(6) {
            failOnceMore()
            testScheduler.advanceTimeBy(1_001)
            assertEquals(true, vm.header().bodyPending, "read again after a second, failure ${it + 1}")
            testScheduler.advanceUntilIdle()
        }
    }

    @Test
    fun aReasonFoundOverAnEarlierConnectionIsAskedAgainOverTheNewOne() = runVmTest { vm ->
        connected = false
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()
        assertEquals(BodyProblem.NOT_CONNECTED, vm.header().problem)
        fixture!!.syncRepository.clearSyncFailureState { connected = true; placeOf("a1") }
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(pack("a1")), asked)
        assertEquals(BodyProblem.UNREACHABLE, vm.header().problem)
        fixture!!.syncRepository.clearSyncFailureState { connected = false }
        testScheduler.advanceUntilIdle()
        assertEquals(BodyProblem.NOT_CONNECTED, vm.header().problem)
    }

    /** Right after connecting nothing says yet where the text is. */
    @Test
    fun theTextIsAskedForAgainOnceTheFirstReceiveIsDone() {
        driver.execute(null, "DELETE FROM ks_body_location", 0)
        storage = FakeCloudStorage()
        runVmTest { vm ->
            vm.selectArticle(vm.row("a1"))
            testScheduler.advanceUntilIdle()
            assertEquals(BodyProblem.NOT_FOUND, vm.header().problem)
            val pending = mutableListOf<Boolean>()
            backgroundScope.launch { vm.readerContent.collect { if (it is ReaderContent.Header) pending += it.bodyPending } }
            testScheduler.runCurrent()
            repeat(2) {
                assertEquals(Result.Ok(Unit), fixture!!.syncRepository.sync())
                testScheduler.advanceUntilIdle()
            }
            assertEquals(listOf(false, true, false), pending, "once, not after every sync")
        }
    }

    @Test
    fun theHeaderFollowsTheRowWhileTheTextIsAwaited() = runVmTest { vm ->
        vm.selectArticle(vm.row("a1"))
        testScheduler.advanceUntilIdle()
        vm.toggleStarSelected()
        driver.execute(null, "UPDATE articles SET title = 'New title', url = 'https://article/new', published_at = 9 WHERE id = 'a1'", 0)
        driver.notifyListeners("articles")
        testScheduler.advanceUntilIdle()
        val row = vm.header().row
        assertEquals(Triple("New title", "https://article/new", 9L), Triple(row.title, row.url, row.published_at))
        assertEquals(1L to 1L, row.is_read to row.is_starred)
        assertEquals(listOf(pack("a1")), asked, "the text is not asked for again")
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
        lookups.failingId = "a2"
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

/** [delegate], whose queries [failQuery] accepts fail as a read that waited out another writer's lock does. */
private class FaultySqlDriver(private val delegate: SqlDriver) : SqlDriver by delegate {
    var failQuery: (sql: String) -> Boolean = { false }

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> {
        check(!failQuery(sql.trimStart())) { "database is locked" }
        return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
    }
}
