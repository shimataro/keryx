package works.merc.keryx.app.domain

import app.cash.sqldelight.db.SqlDriver
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import works.merc.keryx.app.InMemoryFaviconMissStore
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.FEED_GUESS_PATHS
import works.merc.keryx.app.core.FEED_GUESS_TIMEOUT_MS
import works.merc.keryx.app.core.FeedFetchException
import works.merc.keryx.app.core.FeedNotFoundException
import works.merc.keryx.app.core.FeedParseException
import works.merc.keryx.app.core.NoFeedOnSiteException
import works.merc.keryx.app.data.local.FtsSearch
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.data.remote.FaviconResolver
import works.merc.keryx.app.data.remote.FeedFetcher
import works.merc.keryx.app.ftsManagerIndexed
import works.merc.keryx.app.inMemoryDb
import works.merc.keryx.app.insertFeed
import works.merc.keryx.app.insertTag
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val RSS = """<?xml version="1.0"?><rss version="2.0"><channel>
<title>Feed</title><link>https://ex.com</link>
<item><title>Post</title><link>https://ex.com/1</link><guid>g1</guid></item>
</channel></rss>"""

private const val RSS_UNTITLED = """<?xml version="1.0"?><rss version="2.0"><channel>
<link>https://ex.com</link>
<item><title>Post</title><link>https://ex.com/1</link><guid>g1</guid></item>
</channel></rss>"""

private const val DISCOVERY_HTML = """<html><head>
<link rel="alternate" type="application/rss+xml" href="/feed.xml" title="RSS"/>
<link rel="alternate" type="application/atom+xml" href="/atom.xml" title="Atom"/>
</head><body>site</body></html>"""

private val FEED_GUESS_PATH_COUNT = FEED_GUESS_PATHS.size

/** An article's page that links to no feed. */
private const val PAGE_WITHOUT_FEEDS = "<html><head><title>Article</title></head><body>text</body></html>"

/** An XML document no feed format matches, and no HTML page either: a broken feed. */
private const val NOT_A_FEED_XML = "<?xml version=\"1.0\"?><catalog><item>not a feed format</item></catalog>"

/** A one-article RSS feed, its title and first article link as given. */
private fun rss(title: String, firstLink: String) = """<?xml version="1.0"?><rss version="2.0"><channel>
<title>$title</title><link>https://ex.com</link>
<item><title>Post</title><link>$firstLink</link><guid>g1</guid></item>
</channel></rss>"""

/**
 * [AddFeedPreviewResolver] against a real in-memory DB and a MockEngine-backed [FeedFetcher].
 * `runBlocking` rather than `runTest`: MockEngine plus `HttpTimeout` under virtual time can misfire
 * (see testing.md).
 */

class AddFeedPreviewResolverTest {
    private val clients = mutableListOf<HttpClient>()

    private fun client(handler: MockRequestHandler) = HttpClient(MockEngine(handler)) {
        followRedirects = false
        expectSuccess = false
        install(HttpTimeout)
    }.also { clients += it }

    private fun resolver(
        driver: SqlDriver,
        db: KeryxDatabase,
        guessTimeoutMillis: Long = FEED_GUESS_TIMEOUT_MS,
        handler: MockRequestHandler,
    ): AddFeedPreviewResolver {
        val clock = Clock { 1000L }
        val articleRepository = ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, clock, Dispatchers.Unconfined)
        val feedRepository = FeedRepository(
            db, FeedFetcher(client(handler)), FaviconResolver(client { respond("", HttpStatusCode.NotFound) }),
            articleRepository, ftsManagerIndexed(driver), SyncScheduler {},
            NotificationCenter(), clock, Dispatchers.Unconfined,
            faviconMisses = InMemoryFaviconMissStore(),
            driver = driver,
        )
        return AddFeedPreviewResolver(
            feedRepository,
            TagRepository(db, SyncScheduler {}, clock, Dispatchers.Unconfined),
            guessTimeoutMillis,
        )
    }

    private fun withDb(block: suspend (SqlDriver, KeryxDatabase) -> Unit): Unit = runBlocking {
        val (driver, db) = inMemoryDb()
        try {
            block(driver, db)
        } finally {
            clients.forEach { it.close() }
            clients.clear()
            driver.close()
        }
    }

    // --- resolvePreview ---

    @Test
    fun aSchemelessInputWhoseHttpsAttemptFindsFeedLinksReturnsMultipleAndNeverTriesHttp() = withDb { driver, db ->
        val requested = Collections.synchronizedList(mutableListOf<String>())
        val resolver = resolver(driver, db) { request ->
            requested += request.url.toString()
            respond(DISCOVERY_HTML, HttpStatusCode.OK)
        }

        val preview = resolver.resolvePreview("ex.com")

        val multiple = assertIs<AddFeedPreview.Multiple>(preview)
        assertEquals(listOf("https://ex.com/feed.xml", "https://ex.com/atom.xml"), multiple.candidates.map { it.url })
        assertEquals(listOf(true), requested.map { it.startsWith("https://") }.distinct(), "no http:// request was ever made")
    }

    @Test
    fun aSchemelessInputWhoseHttpsAndHttpAttemptsBothFailReturnsTheHttpAttemptsError() = withDb { driver, db ->
        val requested = Collections.synchronizedList(mutableListOf<String>())
        val resolver = resolver(driver, db) { request ->
            requested += request.url.protocol.name
            if (request.url.protocol.name == "https") respond("", HttpStatusCode.NotFound)
            else respond("", HttpStatusCode.InternalServerError)
        }

        val preview = resolver.resolvePreview("ex.com/feed")

        val failed = assertIs<AddFeedPreview.Failed>(preview)
        val error = assertIs<FeedFetchException>(failed.exception, "the http attempt's 500, not the https attempt's 404")
        assertEquals(500, error.statusCode)
        assertEquals(listOf("https", "http"), requested.toList())
    }

    @Test
    fun anExplicitSchemeIsNotRetriedOverHttp() = withDb { driver, db ->
        val requested = Collections.synchronizedList(mutableListOf<String>())
        val resolver = resolver(driver, db) { request ->
            requested += request.url.protocol.name
            respond("", HttpStatusCode.NotFound)
        }

        val failed = assertIs<AddFeedPreview.Failed>(resolver.resolvePreview("https://ex.com/feed"))

        assertIs<FeedNotFoundException>(failed.exception)
        assertEquals(listOf("https"), requested.toList())
    }

    @Test
    fun anUntitledFeedFallsBackToTheAttemptedUrlAsItsTitle() = withDb { driver, db ->
        val resolver = resolver(driver, db) { respond(RSS_UNTITLED, HttpStatusCode.OK) }

        val single = assertIs<AddFeedPreview.Single>(resolver.resolvePreview("https://ex.com/feed"))

        assertEquals("https://ex.com/feed", single.resolvedUrl)
        assertEquals("https://ex.com/feed", single.title)
        assertEquals(1, single.articleCount)
    }

    @Test
    fun anUntitledFeedThatOnlyResolvedOverHttpUsesTheHttpUrlAsItsTitle() = withDb { driver, db ->
        val resolver = resolver(driver, db) { request ->
            if (request.url.protocol.name == "https") respond("", HttpStatusCode.NotFound)
            else respond(RSS_UNTITLED, HttpStatusCode.OK)
        }

        val single = assertIs<AddFeedPreview.Single>(resolver.resolvePreview("ex.com/feed"))

        assertEquals("http://ex.com/feed", single.resolvedUrl)
        assertEquals("http://ex.com/feed", single.title)
    }

    // --- resolvePreview: guessing a site's feed when the page has none ---

    @Test
    fun anArticleWithoutFeedLinksOffersTheFeedsItsSiteTopPageAdvertises() = withDb { driver, db ->
        val requested = Collections.synchronizedList(mutableListOf<String>())
        val resolver = resolver(driver, db) { request ->
            requested += request.url.encodedPath
            when (request.url.encodedPath) {
                "/" -> respond(DISCOVERY_HTML, HttpStatusCode.OK)
                else -> respond(PAGE_WITHOUT_FEEDS, HttpStatusCode.OK)
            }
        }

        val multiple = assertIs<AddFeedPreview.Multiple>(resolver.resolvePreview("https://ex.com/2026/01/post"))

        assertEquals(listOf("https://ex.com/feed.xml", "https://ex.com/atom.xml"), multiple.candidates.map { it.url })
        assertEquals(listOf("/2026/01/post", "/"), requested.toList(), "no path is guessed once the top page names feeds")
    }

    @Test
    fun withNoFeedLinksAnywhereTheUsualFeedPathsAreTriedAndEachFeedIsOffered() = withDb { driver, db ->
        val requested = Collections.synchronizedList(mutableListOf<String>())
        val resolver = resolver(driver, db) { request ->
            requested += request.url.encodedPath
            when (request.url.encodedPath) {
                "/rss.xml" -> respond(rss("Posts", "https://ex.com/1"), HttpStatusCode.OK)
                "/atom.xml" -> respond(rss("Comments", "https://ex.com/c1"), HttpStatusCode.OK)
                "/feed", "/rss", "/feed.xml", "/index.xml" -> respond("", HttpStatusCode.NotFound)
                else -> respond(PAGE_WITHOUT_FEEDS, HttpStatusCode.OK)
            }
        }

        val multiple = assertIs<AddFeedPreview.Multiple>(resolver.resolvePreview("https://ex.com/post"))

        assertEquals(listOf("https://ex.com/rss.xml", "https://ex.com/atom.xml"), multiple.candidates.map { it.url })
        assertEquals(listOf("Posts", "Comments"), multiple.candidates.map { it.title })
        assertEquals(
            setOf("/post", "/", "/feed", "/rss", "/feed.xml", "/rss.xml", "/atom.xml", "/index.xml"),
            requested.toSet(),
        )
    }

    @Test
    fun aTopPageHoldingAnElementNamedLikeAFeedRootIsNotTakenForAFeed() = withDb { driver, db ->
        val requested = Collections.synchronizedList(mutableListOf<String>())
        val resolver = resolver(driver, db) { request ->
            requested += request.url.encodedPath
            when (request.url.encodedPath) {
                "/" -> respond("<html><body><feedback-form></feedback-form></body></html>", HttpStatusCode.OK)
                "/feed" -> respond(rss("Posts", "https://ex.com/1"), HttpStatusCode.OK)
                "/post" -> respond(PAGE_WITHOUT_FEEDS, HttpStatusCode.OK)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }

        val multiple = assertIs<AddFeedPreview.Multiple>(resolver.resolvePreview("https://ex.com/post"))

        assertEquals(listOf("https://ex.com/feed"), multiple.candidates.map { it.url }, "the top page is not a candidate")
        assertTrue("/feed" in requested, "the usual feed paths are still tried")
    }

    @Test
    fun aSingleGuessedFeedIsStillOfferedAsACandidateToPick() = withDb { driver, db ->
        val resolver = resolver(driver, db) { request ->
            when (request.url.encodedPath) {
                "/feed" -> respond(rss("Posts", "https://ex.com/1"), HttpStatusCode.OK)
                "/post", "/" -> respond(PAGE_WITHOUT_FEEDS, HttpStatusCode.OK)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }

        val multiple = assertIs<AddFeedPreview.Multiple>(resolver.resolvePreview("https://ex.com/post"))

        assertEquals(listOf("https://ex.com/feed"), multiple.candidates.map { it.url })
    }

    @Test
    fun oneFeedServedAtSeveralGuessedPathsIsOfferedOnce() = withDb { driver, db ->
        val resolver = resolver(driver, db) { request ->
            when (request.url.encodedPath) {
                "/feed", "/rss", "/index.xml" -> respond(rss("Posts", "https://ex.com/1"), HttpStatusCode.OK)
                "/post", "/" -> respond(PAGE_WITHOUT_FEEDS, HttpStatusCode.OK)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }

        val multiple = assertIs<AddFeedPreview.Multiple>(resolver.resolvePreview("https://ex.com/post"))

        assertEquals(listOf("https://ex.com/feed"), multiple.candidates.map { it.url }, "the first in guess order is kept")
    }

    @Test
    fun aGuessedPathPermanentlyRedirectedToAnotherIsOfferedOnceUnderItsTarget() = withDb { driver, db ->
        val resolver = resolver(driver, db) { request ->
            when (request.url.encodedPath) {
                "/feed" -> respond("", HttpStatusCode.MovedPermanently, io.ktor.http.headersOf("Location", "https://ex.com/feed.xml"))
                "/feed.xml" -> respond(RSS_UNTITLED, HttpStatusCode.OK)
                "/post", "/" -> respond(PAGE_WITHOUT_FEEDS, HttpStatusCode.OK)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }

        val multiple = assertIs<AddFeedPreview.Multiple>(resolver.resolvePreview("https://ex.com/post"))

        assertEquals(listOf("https://ex.com/feed.xml"), multiple.candidates.map { it.url })
    }

    @Test
    fun aTopPageWithoutFeedLinksIsNotFetchedTwice() = withDb { driver, db ->
        val requested = Collections.synchronizedList(mutableListOf<String>())
        val resolver = resolver(driver, db) { request ->
            requested += request.url.encodedPath
            if (request.url.encodedPath == "/") respond(PAGE_WITHOUT_FEEDS, HttpStatusCode.OK)
            else respond("", HttpStatusCode.NotFound)
        }

        val failed = assertIs<AddFeedPreview.Failed>(resolver.resolvePreview("https://ex.com/"))

        assertIs<NoFeedOnSiteException>(failed.exception, "a web page whose site has no feed says so")
        assertEquals(1, requested.count { it == "/" }, "the page given was the top page already")
        assertEquals(1 + FEED_GUESS_PATH_COUNT, requested.size, "the page, then the guessed paths")
    }

    @Test
    fun aPageWithNoHtmlStartTagWhoseSiteHasNoFeedSaysSo() = withDb { driver, db ->
        val resolver = resolver(driver, db) { request ->
            when (request.url.encodedPath) {
                "/post", "/" -> respond("<!doctype html><head><title>Site</title></head><body>No feed</body>", HttpStatusCode.OK)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }

        val failed = assertIs<AddFeedPreview.Failed>(resolver.resolvePreview("https://ex.com/post"))

        assertIs<NoFeedOnSiteException>(failed.exception, "an HTML page known by its doctype alone is a page, not a broken feed")
    }

    @Test
    fun aRootUrlWithAQueryStillHasItsTopPageLookedAt() = withDb { driver, db ->
        val requested = Collections.synchronizedList(mutableListOf<String>())
        val resolver = resolver(driver, db) { request ->
            requested += request.url.encodedPathAndQuery
            when (request.url.encodedPathAndQuery) {
                "/" -> respond(DISCOVERY_HTML, HttpStatusCode.OK)
                else -> respond(PAGE_WITHOUT_FEEDS, HttpStatusCode.OK)
            }
        }

        val multiple = assertIs<AddFeedPreview.Multiple>(resolver.resolvePreview("https://ex.com/?p=42"))

        assertEquals(listOf("https://ex.com/feed.xml", "https://ex.com/atom.xml"), multiple.candidates.map { it.url })
        assertEquals(listOf("/?p=42", "/"), requested.toList(), "the queryless top page after the page given")
    }

    @Test
    fun aBrokenFeedWithNoOtherFeedOnItsSiteKeepsItsOwnError() = withDb { driver, db ->
        val resolver = resolver(driver, db) { request ->
            when (request.url.encodedPath) {
                "/feed.xml" -> respond(NOT_A_FEED_XML, HttpStatusCode.OK)
                "/" -> respond(PAGE_WITHOUT_FEEDS, HttpStatusCode.OK)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }

        val failed = assertIs<AddFeedPreview.Failed>(resolver.resolvePreview("https://ex.com/feed.xml"))

        assertIs<FeedParseException>(failed.exception, "a broken feed, not a page without one")
    }

    @Test
    fun aSchemelessPageIsGuessedOnOverHttps() = withDb { driver, db ->
        val requested = Collections.synchronizedList(mutableListOf<String>())
        val resolver = resolver(driver, db) { request ->
            requested += request.url.toString()
            when (request.url.encodedPath) {
                "/feed" -> respond(rss("Posts", "https://ex.com/1"), HttpStatusCode.OK)
                "/post", "/" -> respond(PAGE_WITHOUT_FEEDS, HttpStatusCode.OK)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }

        val multiple = assertIs<AddFeedPreview.Multiple>(resolver.resolvePreview("ex.com/post"))

        assertEquals(listOf("https://ex.com/feed"), multiple.candidates.map { it.url })
        assertEquals(
            listOf("https://ex.com/post", "http://ex.com/post"),
            requested.take(2),
            "the usual https-then-http attempts come first",
        )
        assertEquals(listOf(true), requested.drop(2).map { it.startsWith("https://ex.com/") }.distinct())
    }

    @Test
    fun aSchemelessPageServedOverHttpsIsGuessedOnOverHttpsWhenTheHttpRetryFails() = withDb { driver, db ->
        val httpFailures: Map<String, MockRequestHandler> = mapOf(
            "404" to { respond("", HttpStatusCode.NotFound) },
            "connection refused" to { throw java.io.IOException("connection refused") },
            "timeout" to { request -> throw io.ktor.client.plugins.HttpRequestTimeoutException(request) },
        )
        for ((failure, httpHandler) in httpFailures) {
            val requested = Collections.synchronizedList(mutableListOf<String>())
            val resolver = resolver(driver, db) { request ->
                requested += request.url.toString()
                if (request.url.protocol.name == "http") return@resolver httpHandler(request)
                when (request.url.encodedPath) {
                    "/feed" -> respond(rss("Posts", "https://ex.com/1"), HttpStatusCode.OK)
                    "/post", "/" -> respond(PAGE_WITHOUT_FEEDS, HttpStatusCode.OK)
                    else -> respond("", HttpStatusCode.NotFound)
                }
            }

            val multiple = assertIs<AddFeedPreview.Multiple>(resolver.resolvePreview("ex.com/post"), failure)

            assertEquals(listOf("https://ex.com/feed"), multiple.candidates.map { it.url }, failure)
            assertEquals(listOf("https://ex.com/post", "http://ex.com/post"), requested.take(2), failure)
            // A timeout is tried once more (FEED_TIMEOUT_RETRY_COUNT), so the http attempts are left out here.
            assertEquals(
                listOf(true),
                requested.drop(2).filter { it != "http://ex.com/post" }.map { it.startsWith("https://ex.com/") }.distinct(),
                "the https page's site is searched, not replaced by the failed http retry ($failure)",
            )
        }
    }

    @Test
    fun aSchemelessPageOnlyHttpServesIsGuessedOnOverHttp() = withDb { driver, db ->
        val requested = Collections.synchronizedList(mutableListOf<String>())
        val resolver = resolver(driver, db) { request ->
            requested += request.url.toString()
            if (request.url.protocol.name == "https") throw java.io.IOException("connection refused")
            when (request.url.encodedPath) {
                "/feed" -> respond(rss("Posts", "http://ex.com/1"), HttpStatusCode.OK)
                "/post", "/" -> respond(PAGE_WITHOUT_FEEDS, HttpStatusCode.OK)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }

        val multiple = assertIs<AddFeedPreview.Multiple>(resolver.resolvePreview("ex.com/post"))

        assertEquals(listOf("http://ex.com/feed"), multiple.candidates.map { it.url })
        assertEquals(listOf("https://ex.com/post", "http://ex.com/post"), requested.take(2))
        assertEquals(
            listOf(true),
            requested.drop(2).map { it.startsWith("http://ex.com/") }.distinct(),
            "the site that served the page is searched, not the https one that could not be reached",
        )
    }

    @Test
    fun aPageReachedThroughARedirectToAnotherSiteIsGuessedOnThatSite() = withDb { driver, db ->
        val requested = Collections.synchronizedList(mutableListOf<String>())
        val resolver = resolver(driver, db) { request ->
            requested += request.url.toString()
            when {
                request.url.host == "short.example" ->
                    respond("", HttpStatusCode.Found, io.ktor.http.headersOf("Location", "https://site.example/post"))
                request.url.encodedPath == "/feed" -> respond(rss("Posts", "https://site.example/1"), HttpStatusCode.OK)
                request.url.encodedPath in setOf("/post", "/") -> respond(PAGE_WITHOUT_FEEDS, HttpStatusCode.OK)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }

        val multiple = assertIs<AddFeedPreview.Multiple>(resolver.resolvePreview("https://short.example/x"))

        assertEquals(listOf("https://site.example/feed"), multiple.candidates.map { it.url })
        assertEquals(listOf("https://short.example/x", "https://site.example/post", "https://site.example/"), requested.take(3))
        assertEquals(listOf(true), requested.drop(1).map { it.startsWith("https://site.example/") }.distinct())
    }

    @Test
    fun aFailureOtherThanAnUnreadablePageGuessesNothing() = withDb { driver, db ->
        val requested = Collections.synchronizedList(mutableListOf<String>())
        val resolver = resolver(driver, db) { request ->
            requested += request.url.encodedPath
            if (request.url.encodedPath == "/gone") respond("", HttpStatusCode.NotFound)
            else respond(rss("Posts", "https://ex.com/1"), HttpStatusCode.OK)
        }

        assertIs<AddFeedPreview.Failed>(resolver.resolvePreview("https://ex.com/gone"))

        assertEquals(listOf("/gone"), requested.toList())
    }

    @Test
    fun aPageThatIsAFeedGuessesNothing() = withDb { driver, db ->
        val requested = Collections.synchronizedList(mutableListOf<String>())
        val resolver = resolver(driver, db) { request ->
            requested += request.url.encodedPath
            respond(RSS, HttpStatusCode.OK)
        }

        assertIs<AddFeedPreview.Single>(resolver.resolvePreview("https://ex.com/feed"))

        assertEquals(listOf("/feed"), requested.toList())
    }

    @Test
    fun aSiteSearchRequestNothingAnswersIsGivenUpOnceWithoutHoldingThePreview() = withDb { driver, db ->
        val requested = Collections.synchronizedList(mutableListOf<String>())
        // The request timeout each request carries, so the short one is checked to reach the engine:
        // without it, the requests nothing answers would wait for the read timeout and still pass.
        val timeouts = Collections.synchronizedMap(mutableMapOf<String, Long?>())
        val resolver = resolver(driver, db, guessTimeoutMillis = 200) { request ->
            requested += request.url.encodedPath
            timeouts[request.url.encodedPath] = request.getCapabilityOrNull(HttpTimeoutCapability)?.requestTimeoutMillis
            when (request.url.encodedPath) {
                "/post" -> respond(PAGE_WITHOUT_FEEDS, HttpStatusCode.OK)
                // The top page and one guess never answer.
                "/", "/feed" -> awaitCancellation()
                "/rss" -> respond(rss("Posts", "https://ex.com/1"), HttpStatusCode.OK)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }

        val multiple = assertIs<AddFeedPreview.Multiple>(resolver.resolvePreview("https://ex.com/post"))

        assertEquals(listOf("https://ex.com/rss"), multiple.candidates.map { it.url }, "the other guesses still count")
        assertEquals(1, requested.count { it == "/" }, "the top page is not tried again")
        assertEquals(1, requested.count { it == "/feed" }, "a guess is not tried again")
        assertEquals(200L, timeouts["/"], "the top page uses the short timeout")
        assertEquals(200L, timeouts["/feed"], "a guess uses the short timeout")
        FEED_GUESS_PATHS.filter { it in timeouts }.forEach { path ->
            assertEquals(200L, timeouts[path], "every guess uses the short timeout: $path")
        }
    }

    @Test
    fun cancellingThePreviewCancelsTheGuessesStillRunning() = runBlocking {
        val (driver, db) = inMemoryDb()
        val started = Collections.synchronizedSet(mutableSetOf<String>())
        val cancelled = Collections.synchronizedSet(mutableSetOf<String>())
        val allStarted = CompletableDeferred<Unit>()
        try {
            val resolver = resolver(driver, db) { request ->
                val path = request.url.encodedPath
                if (path == "/post" || path == "/") return@resolver respond(PAGE_WITHOUT_FEEDS, HttpStatusCode.OK)
                started += path
                if (started.size == FEED_GUESS_PATH_COUNT) allStarted.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled += path
                }
            }
            val preview = launch(Dispatchers.Default) { resolver.resolvePreview("https://ex.com/post") }

            // Bounded, so a guess that never starts fails the test rather than hanging it.
            withTimeout(10_000) { allStarted.await() }
            preview.cancelAndJoin()

            assertEquals(started.toSet(), cancelled.toSet(), "every guess still waiting was cancelled with the preview")
            assertEquals(FEED_GUESS_PATH_COUNT, cancelled.size)
        } finally {
            clients.forEach { it.close() }
            clients.clear()
            driver.close()
        }
    }

    // --- subscribeFeeds ---

    private fun orderedUnfiledIds(db: KeryxDatabase) = db.feedsQueries.getByFolder(null).executeAsList().map { it.id }

    @Test
    fun tagIdIsAppliedOnlyToNewlyCreatedFeeds() = withDb { driver, db ->
        db.insertFeed("old", url = "https://ex.com/old", sortOrder = 0L)
        db.insertTag("t1", "Tag")
        val resolver = resolver(driver, db) { respond(RSS, HttpStatusCode.OK) }

        val outcome = resolver.subscribeFeeds(
            listOf("https://ex.com/a", "https://ex.com/old", "https://ex.com/b"),
            tagId = "t1",
        )

        assertEquals(3, outcome.successCount)
        val a = db.feedsQueries.getByUrl("https://ex.com/a").executeAsOne()
        val b = db.feedsQueries.getByUrl("https://ex.com/b").executeAsOne()
        assertEquals(setOf(a.id, b.id), db.feed_tagsQueries.watchFeedIdsForTag("t1").executeAsList().toSet())
        assertEquals(emptyList(), db.feed_tagsQueries.watchTagIdsForFeed("old").executeAsList(), "the existing feed is left untagged")
    }

    @Test
    fun withoutATagIdNothingIsTagged() = withDb { driver, db ->
        db.insertTag("t1", "Tag")
        val resolver = resolver(driver, db) { respond(RSS, HttpStatusCode.OK) }

        resolver.subscribeFeeds(listOf("https://ex.com/a"))

        assertEquals(emptyList(), db.feed_tagsQueries.watchAllActive().executeAsList())
    }

    @Test
    fun theInsertAfterChainAdvancesOnlyThroughNewFeeds() = withDb { driver, db ->
        db.insertFeed("f1", url = "https://ex.com/f1", sortOrder = 0L)
        db.insertFeed("old", url = "https://ex.com/old", sortOrder = 1L)
        val resolver = resolver(driver, db) { respond(RSS, HttpStatusCode.OK) }

        // The already-subscribed URL in the middle must not become the anchor for "b".
        val outcome = resolver.subscribeFeeds(
            listOf("https://ex.com/a", "https://ex.com/old", "https://ex.com/b"),
            afterFeedId = "f1",
        )

        assertEquals(3, outcome.successCount)
        val a = db.feedsQueries.getByUrl("https://ex.com/a").executeAsOne()
        val b = db.feedsQueries.getByUrl("https://ex.com/b").executeAsOne()
        assertEquals(listOf("f1", a.id, b.id, "old"), orderedUnfiledIds(db))
    }

    @Test
    fun anAlreadySubscribedFirstUrlDoesNotConsumeTheInsertionPoint() = withDb { driver, db ->
        db.insertFeed("f1", url = "https://ex.com/f1", sortOrder = 0L)
        db.insertFeed("old", url = "https://ex.com/old", sortOrder = 1L)
        val resolver = resolver(driver, db) { respond(RSS, HttpStatusCode.OK) }

        resolver.subscribeFeeds(listOf("https://ex.com/old", "https://ex.com/a"), afterFeedId = "f1")

        val a = db.feedsQueries.getByUrl("https://ex.com/a").executeAsOne()
        assertEquals(listOf("f1", a.id, "old"), orderedUnfiledIds(db))
    }

    @Test
    fun feedIdsFollowRequestOrderWithTheTallyAndFirstError() = withDb { driver, db ->
        db.insertFeed("old", url = "https://ex.com/old", sortOrder = 0L)
        val resolver = resolver(driver, db) { request ->
            when (request.url.host) {
                "gone.com" -> respond("", HttpStatusCode.NotFound)
                "bad.com" -> respond("", HttpStatusCode.InternalServerError)
                else -> respond(RSS, HttpStatusCode.OK)
            }
        }

        val outcome = resolver.subscribeFeeds(
            listOf("https://ex.com/b", "https://gone.com/feed", "https://ex.com/old", "https://bad.com/feed", "https://ex.com/a"),
        )

        val a = db.feedsQueries.getByUrl("https://ex.com/a").executeAsOne()
        val b = db.feedsQueries.getByUrl("https://ex.com/b").executeAsOne()
        assertEquals(listOf(b.id, "old", a.id), outcome.feedIds)
        assertEquals(3, outcome.successCount)
        assertEquals(2, outcome.failCount)
        assertIs<FeedNotFoundException>(assertNotNull(outcome.firstError), "the first failure in request order, not the last")
    }

    @Test
    fun anAllSuccessfulBatchHasNoFirstError() = withDb { driver, db ->
        val resolver = resolver(driver, db) { respond(RSS, HttpStatusCode.OK) }

        val outcome = resolver.subscribeFeeds(listOf("https://ex.com/a"))

        assertEquals(1, outcome.successCount)
        assertEquals(0, outcome.failCount)
        assertNull(outcome.firstError)
    }
}
