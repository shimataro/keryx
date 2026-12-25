package works.merc.keryx.app.domain

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.insert
import works.merc.keryx.app.insertFolder
import works.merc.keryx.app.insertTag
import works.merc.keryx.app.presentation.home.folderOrdinals
import works.merc.keryx.app.presentation.home.groupFeedsByFolder
import works.merc.keryx.app.presentation.home.tagFolderLabels
import works.merc.keryx.app.presentation.home.tagOrdinals
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Display order is decided by synced values alone. Three devices create rows that tie on every
 * leading sort key (equal sort_order, names differing only by case, identical names produced by a
 * rename crossing a creation, equal and NULL published_at), each in a different order and at
 * different times; once they have synced until quiet, every list and label they derive must be
 * identical, whatever rowid order each device ended up with.
 */
class SyncedDisplayOrderTest {

    private var now = 1_700_000_000_000L
    private val clock = Clock { now }

    private fun KeryxDatabase.feed(id: String, title: String, sortOrder: Long = 0L) {
        feedsQueries.upsert(
            id = id, url = "https://feeds.example/$id.xml", site_url = null, title = title, description = null,
            favicon_url = null, custom_title = null, deleted_at = null, updated_at = now, created_at = now,
            sort_order = sortOrder,
        )
    }

    private fun KeryxDatabase.article(id: String, feedId: String, publishedAt: Long?) {
        articlesQueries.insert(
            id = id, feed_id = feedId, guid = id, url = "https://article/$id", title = "Title",
            summary = null, content = "body $id", author = null, published_at = publishedAt,
            thumbnail_url = null, is_read = 0, read_at = null, is_starred = 0, starred_at = null,
            cached_at = now, search_text = "body $id", updated_at = now, created_at = now,
        )
    }

    private fun SyncDevice.rowidOrder(table: String): List<String> = driver.executeQuery(
        null, "SELECT id FROM $table ORDER BY rowid",
        { c ->
            val ids = mutableListOf<String>()
            while (c.next().value) ids += c.getString(0)!!
            QueryResult.Value(ids)
        },
        0,
    ).value

    private class View(
        val feeds: List<String>,
        val tags: List<String>,
        val folders: List<String>,
        val articles: List<String>,
        val grouped: List<Pair<String?, List<String>>>,
        val labels: String,
        val tagOrdinals: Map<String, Int>,
        val folderOrdinals: Map<String, Int>,
    ) {
        fun asMap(): Map<String, Any> = mapOf(
            "feeds" to feeds, "tags" to tags, "folders" to folders, "articles" to articles,
            "grouped" to grouped, "labels" to labels, "tagOrdinals" to tagOrdinals, "folderOrdinals" to folderOrdinals,
        )
    }

    private fun view(device: SyncDevice): View {
        val db = device.db
        val feeds = db.feedsQueries.watchAll().executeAsList()
        val tags = db.tagsQueries.watchAll().executeAsList()
        val folders = db.foldersQueries.watchAll().executeAsList()
        val articles = db.articlesQueries.watchAll().executeAsList()
        val labels = tagFolderLabels(tags, folders)
        return View(
            feeds = feeds.map { it.id },
            tags = tags.map { it.id },
            folders = folders.map { it.id },
            articles = articles.map { it.id },
            grouped = groupFeedsByFolder(feeds, folders).map { (folder, fs) -> folder?.id to fs.map { it.id } },
            labels = labels.toString(),
            tagOrdinals = tagOrdinals(tags),
            folderOrdinals = folderOrdinals(folders),
        )
    }

    private fun assertAgree(devices: List<SyncDevice>, where: String) {
        val views = devices.map { view(it).asMap() }
        for (key in views[0].keys) {
            val values = views.map { it[key] }
            assertTrue(values.distinct().size == 1, "$where: $key differs across devices: $values")
        }
    }

    @Test
    fun tiedRowsDisplayIdenticallyOnEveryDeviceOnceSynced() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cloud = FakeCloudStorage()
        val ids = idSource(Random(2024))
        val devices = listOf("a", "b", "c").map { SyncDevice("order-$it", cloud, clock, scope, ids) }
        val (a, b, c) = devices
        try {
            suspend fun syncUntilQuiet(where: String) {
                var quiet = 0
                repeat(12) {
                    if (quiet == 2) return
                    val before = cloud.written.size + cloud.deleteCount
                    for (d in devices) {
                        now += 1_000
                        val r = d.repo.sync()
                        if (r is Result.Err) fail("$where: ${d.label}: ${r.exception}")
                    }
                    val wrote = cloud.written.size + cloud.deleteCount - before
                    val agree = runCatching { assertAgree(devices, where) }.isSuccess
                    quiet = if (wrote == 0 && agree) quiet + 1 else 0
                }
                fail("$where: devices did not settle")
            }

            // Offline creations, each device in its own order and at its own time, before any sync.
            a.db.feed("f-a1", "Blog"); a.db.feed("f-a2", "blog"); a.db.feed("f-a3", "Blog", sortOrder = 1)
            a.db.insertFolder("fo-a1", "Work", now, sortOrder = 0)
            a.db.insertTag("t-a1", "News", now, sortOrder = 0)
            a.db.article("art-a1", "f-a1", publishedAt = null)
            a.db.article("art-a2", "f-a1", publishedAt = 100)
            now += 7
            b.db.feed("f-b1", "Blog"); b.db.feed("f-b0", "Blog")
            b.db.insertFolder("fo-b1", "work", now, sortOrder = 0)
            b.db.insertTag("t-b1", "news", now, sortOrder = 0)
            b.db.article("art-b2", "f-b0", publishedAt = 100)
            b.db.article("art-b1", "f-b1", publishedAt = null)
            now += 5
            c.db.insertFolder("fo-c1", "Work", now, sortOrder = 0)
            c.db.insertFolder("fo-c0", "Work", now, sortOrder = 0)
            c.db.insertTag("t-c1", "News", now, sortOrder = 0)
            c.db.feed("f-c1", "BLOG")
            c.db.article("art-c1", "f-c1", publishedAt = 100)
            c.db.article("art-c0", "f-c1", publishedAt = null)

            // The devices sync in a different order than they created in.
            for (d in listOf(c, a, b)) {
                now += 1_000
                val r = d.repo.sync()
                if (r is Result.Err) fail("first sync ${d.label}: ${r.exception}")
            }
            syncUntilQuiet("after the first syncs")

            // A rename on one device crossing a same-named creation on another, neither synced yet.
            now += 10_000
            c.db.tagsQueries.updateName(name = "Home", now = now, id = "t-a1")
            c.db.foldersQueries.updateName(name = "Home", now = now, id = "fo-a1")
            now += 3
            b.db.insertTag("t-new", "Home", now, sortOrder = 0)
            b.db.insertFolder("fo-new", "Home", now, sortOrder = 0)
            // Feeds moved into the tied folders on a third device, sharing one stamp.
            a.db.feedsQueries.updateFolder(folderId = "fo-b1", updatedAt = now, folderUpdatedAt = now, id = "f-a2")
            a.db.feedsQueries.updateFolder(folderId = "fo-c1", updatedAt = now, folderUpdatedAt = now, id = "f-b1")
            syncUntilQuiet("after the crossing rename")

            assertAgree(devices, "final")

            // Not vacuous: the data really tied, on the leading keys of every list.
            val v = view(a)
            val feeds = a.db.feedsQueries.watchAll().executeAsList()
            assertTrue(
                feeds.groupBy { it.sort_order to it.title.lowercase() }.any { it.value.size >= 2 },
                "no feeds tie on sort_order and title",
            )
            assertTrue(feeds.map { it.title }.distinct().size < feeds.size, "no identical feed titles")
            assertTrue(feeds.map { it.title.lowercase() }.distinct().size < feeds.map { it.title }.distinct().size, "no feed titles differing only by case")
            val tags = a.db.tagsQueries.watchAll().executeAsList()
            val folders = a.db.foldersQueries.watchAll().executeAsList()
            assertTrue(tags.groupBy { it.name }.any { it.value.size >= 2 }, "no identical tag names")
            assertTrue(folders.groupBy { it.name }.any { it.value.size >= 2 }, "no identical folder names")
            assertTrue(tags.map { it.name.lowercase() }.distinct().size < tags.map { it.name }.distinct().size, "no tag names differing only by case")
            assertTrue(v.tagOrdinals.isNotEmpty() && v.folderOrdinals.isNotEmpty(), "no ordinals were produced")
            assertTrue(tags.count { it.name == "Home" } >= 2 && folders.count { it.name == "Home" } >= 2, "the rename did not cross the creation")
            val articles = a.db.articlesQueries.watchAll().executeAsList()
            assertTrue(articles.count { it.published_at == null } >= 2, "fewer than two NULL published_at")
            assertTrue(articles.filter { it.published_at != null }.groupBy { it.published_at }.any { it.value.size >= 2 }, "no equal published_at")
            // And the ties are resolved by more than luck: the devices hold the rows in different rowid orders.
            val rowidOrders = devices.map { d -> listOf("feeds", "tags", "folders", "articles").map { d.rowidOrder(it) } }
            assertTrue(rowidOrders.distinct().size > 1, "every device holds its rows in the same rowid order")
            assertTrue(v.grouped.any { it.first != null && it.second.isNotEmpty() }, "no feed landed in a folder")
        } finally {
            devices.forEach { it.close() }
            scope.cancel()
        }
    }
}
