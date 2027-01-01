package works.merc.keryx.app.domain

import app.cash.sqldelight.db.SqlDriver
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import works.merc.keryx.app.InMemoryFaviconMissStore
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.SYNC_STATE_KS_DEVICE_ID
import works.merc.keryx.app.core.SYNC_STATE_LAST_SYNCED_AT
import works.merc.keryx.app.data.local.FtsSearch
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.data.remote.FaviconResolver
import works.merc.keryx.app.data.remote.FeedFetcher
import works.merc.keryx.app.ftsManagerIndexed
import works.merc.keryx.app.inMemoryDb
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val ENTRY = "8C1F0E57-2D0A-4C1B-9E55-6C3A2B1D0F00.json"
private const val OTHER_ENTRY = "0D9E3A41-7B2C-4F6E-8A11-2E4B5C6D7E8F.json"
private const val URL_A = "https://a.example/feed.xml"
private const val URL_B = "https://b.example/feed.xml"

private fun rss(title: String) = """<?xml version="1.0"?><rss version="2.0"><channel>
<title>$title</title><link>https://ex.com</link>
<item><title>Post</title><link>https://ex.com/$title</link><guid>$title-1</guid></item>
</channel></rss>"""

/**
 * [SharedSubscriptions] against a real in-memory DB and a MockEngine-backed [FeedFetcher]. `runBlocking`
 * rather than `runTest`: MockEngine plus `HttpTimeout` under virtual time can misfire (see testing.md).
 */
class SharedSubscriptionsTest {
    private val clients = mutableListOf<HttpClient>()

    /** URLs the feed fetcher was asked for. */
    private val requested = Collections.synchronizedList(mutableListOf<String>())

    /** URLs whose fetch fails (404). */
    private val failing = Collections.synchronizedSet(mutableSetOf<String>())

    private fun client(handler: MockRequestHandler) = HttpClient(MockEngine(handler)) {
        followRedirects = false
        expectSuccess = false
        install(HttpTimeout)
    }.also { clients += it }

    private class Fixture(val db: KeryxDatabase, val feeds: FeedRepository, val shared: SharedSubscriptions)

    private fun fixture(driver: SqlDriver, db: KeryxDatabase): Fixture {
        val clock = Clock { 1000L }
        val articleRepository = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, clock, Dispatchers.Unconfined)
        val feedFetcher = FeedFetcher(
            client { request ->
                val url = request.url.toString()
                requested += url
                if (url in failing) respond("", HttpStatusCode.NotFound) else respond(rss(request.url.host), HttpStatusCode.OK)
            },
        )
        val feedRepository = FeedRepository(
            db, feedFetcher, FaviconResolver(client { respond("", HttpStatusCode.NotFound) }),
            articleRepository, ftsManagerIndexed(driver), SyncScheduler {},
            NotificationCenter(), clock, Dispatchers.Unconfined,
            faviconMisses = InMemoryFaviconMissStore(),
            driver = driver,
        )
        return Fixture(db, feedRepository, SharedSubscriptions(feedRepository, db))
    }

    private fun withFixture(block: suspend (SqlDriver, Fixture) -> Unit): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            block(driver, fixture(driver, db))
        } finally {
            clients.forEach { it.close() }
            clients.clear()
            driver.close()
        }
    }

    private fun Fixture.marker(entry: String, url: String) =
        db.sync_stateQueries.get(SharedSubscriptions.markerKey(entry, url)).executeAsOneOrNull()

    private fun Fixture.deletedAt(url: String) = db.feedsQueries.getByUrl(url).executeAsOneOrNull()?.deleted_at

    private fun Fixture.isSubscribed(url: String): Boolean {
        val row = db.feedsQueries.getByUrl(url).executeAsOneOrNull() ?: return false
        return row.deleted_at == null
    }

    @Test
    fun anEntryAppliedAgainAfterAnUnsubscribeLeavesTheFeedUnsubscribed() = withFixture { _, f ->
        val first = f.shared.subscribe(ENTRY, listOf(URL_A))
        assertEquals(1, first.successCount)
        val feed = assertNotNull(f.db.feedsQueries.getByUrl(URL_A).executeAsOneOrNull())
        assertNotNull(f.marker(ENTRY, URL_A), "the subscription left its marker")

        // The app ended before discarding the entry; meanwhile the feed was unsubscribed (here, or by a sync).
        f.feeds.unsubscribeFeed(feed.id)
        requested.clear()

        val again = f.shared.subscribe(ENTRY, listOf(URL_A))

        assertEquals(1, again.successCount, "an entry already applied counts as a success")
        assertEquals(0, again.failCount)
        assertEquals(emptyList(), again.feedIds, "nothing was subscribed this time")
        assertNotNull(f.deletedAt(URL_A), "the unsubscribe stays")
        assertEquals(emptyList(), requested, "nothing was fetched")
    }

    @Test
    fun aFailedFetchLeavesNoMarkerAndTheNextCallSubscribes() = withFixture { _, f ->
        failing += URL_A

        val first = f.shared.subscribe(ENTRY, listOf(URL_A))

        assertEquals(0, first.successCount)
        assertEquals(1, first.failCount)
        assertNull(f.marker(ENTRY, URL_A))

        failing.clear()
        val again = f.shared.subscribe(ENTRY, listOf(URL_A))

        assertEquals(1, again.successCount)
        assertTrue(f.isSubscribed(URL_A))
        assertNotNull(f.marker(ENTRY, URL_A))
    }

    @Test
    fun aRetryOfAPartlyFailedEntryFetchesOnlyTheFeedThatFailed() = withFixture { _, f ->
        failing += URL_B

        val first = f.shared.subscribe(ENTRY, listOf(URL_A, URL_B))

        assertEquals(1, first.successCount)
        assertEquals(1, first.failCount)
        assertNotNull(f.marker(ENTRY, URL_A))
        assertNull(f.marker(ENTRY, URL_B))

        failing.clear()
        requested.clear()
        val again = f.shared.subscribe(ENTRY, listOf(URL_A, URL_B))

        assertEquals(2, again.successCount)
        assertEquals(0, again.failCount)
        assertEquals(listOf(URL_B), requested)
        assertTrue(f.isSubscribed(URL_A))
        assertTrue(f.isSubscribed(URL_B))
    }

    @Test
    fun aFeedAlreadySubscribedStillGetsItsMarker() = withFixture { _, f ->
        f.feeds.subscribeFeed(URL_A)
        assertTrue(f.isSubscribed(URL_A))

        val outcome = f.shared.subscribe(ENTRY, listOf(URL_A))

        assertEquals(1, outcome.successCount)
        assertNotNull(f.marker(ENTRY, URL_A))
    }

    @Test
    fun aMarkerIsNotKeptWhenTheSubscriptionIsRolledBack() = withFixture { driver, f ->
        driver.execute(
            null,
            "CREATE TRIGGER fail_article BEFORE INSERT ON articles BEGIN SELECT RAISE(ABORT, 'article write failed'); END",
            0,
        )

        runCatching { f.shared.subscribe(ENTRY, listOf(URL_A)) }

        assertNull(f.marker(ENTRY, URL_A), "the marker, written first, was rolled back with the rest")
        assertTrue(!f.isSubscribed(URL_A))

        driver.execute(null, "DROP TRIGGER fail_article", 0)
        val again = f.shared.subscribe(ENTRY, listOf(URL_A))

        assertEquals(1, again.successCount)
        assertTrue(f.isSubscribed(URL_A))
        assertNotNull(f.marker(ENTRY, URL_A))
    }

    @Test
    fun forgetAllExceptKeepsTheListedEntriesAndTouchesNoOtherKey() = withFixture { _, f ->
        f.shared.subscribe(ENTRY, listOf(URL_A))
        f.shared.subscribe(OTHER_ENTRY, listOf(URL_B))
        f.db.sync_stateQueries.upsert(SYNC_STATE_LAST_SYNCED_AT, "5")

        f.shared.forgetAllExcept(listOf(ENTRY))

        assertNotNull(f.marker(ENTRY, URL_A))
        assertNull(f.marker(OTHER_ENTRY, URL_B))
        assertEquals("5", f.db.sync_stateQueries.get(SYNC_STATE_LAST_SYNCED_AT).executeAsOneOrNull())

        f.shared.forgetAllExcept(emptyList())
        assertNull(f.marker(ENTRY, URL_A))
    }

    @Test
    fun aDisconnectKeepsTheMarkers() = withFixture { _, f ->
        f.shared.subscribe(ENTRY, listOf(URL_A))
        f.db.sync_stateQueries.upsert(SYNC_STATE_KS_DEVICE_ID, "device")

        f.db.sync_stateQueries.deleteConnectionKeys()

        assertNull(f.db.sync_stateQueries.get(SYNC_STATE_KS_DEVICE_ID).executeAsOneOrNull())
        assertNotNull(f.marker(ENTRY, URL_A))
    }
}
