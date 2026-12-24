package works.merc.keryx.app.domain

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestScope
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.KS_HIDDEN_BODY_GRACE_MS
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_DEVICE_ID
import works.merc.keryx.app.core.SYNC_STATE_KS_LAST_SEQ
import works.merc.keryx.app.data.local.FtsSearch
import works.merc.keryx.app.insertFeed
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [HiddenArticleSql] across devices: the body of an article nobody can see leaves the cloud, and once the article is seen
 * again — by a star another device made, or an undelete — every device ends with its body, whatever the order the changes
 * arrive in. Each scenario has a device that joined from files without the body ([joined]).
 */
class HiddenArticleBodySyncTest {
    private var now = 1_700_000_000_000L
    private val clock = Clock { now }
    private val ids = idSource(Random(11))
    private val cloud = FakeCloudStorage().also { it.serverClock = { now } }
    private val devices = mutableListOf<SyncDevice>()

    @AfterTest
    fun cleanup() = devices.forEach { it.close() }

    private fun TestScope.device(label: String): SyncDevice = SyncDevice(label, cloud, clock, backgroundScope, ids).also { devices += it }

    private suspend fun SyncDevice.syncOk() {
        now += 1_000
        val result = repo.sync()
        assertIs<Result.Ok<Unit>>(result, "$label: ${(result as? Result.Err)?.exception}")
    }

    private fun SyncDevice.exec(sql: String) = driver.execute(null, sql, 0)

    private fun SyncDevice.star(starred: Boolean, id: String = "x") {
        now += 1_000
        ArticleRepository(db, FtsSearch(driver), SyncScheduler {}, clock, Dispatchers.Unconfined).setStarred(id, starred)
    }

    /** A cache cleanup of the article alone, dated [age] ago: by default so long that its body leaves the cloud. */
    private fun SyncDevice.delete(id: String = "x", age: Long = KS_HIDDEN_BODY_GRACE_MS) {
        now += 1_000
        exec("UPDATE articles SET deleted_at = ${now - age}, deleted_updated_at = $now, updated_at = $now WHERE id = '$id'")
    }

    private fun SyncDevice.body(id: String = "x"): String? = db.articlesQueries.getById(id).executeAsOneOrNull()?.content

    private fun SyncDevice.shows(id: String = "x"): Boolean =
        TransportFixtures.rows(file, "SELECT 1 FROM articles WHERE id = '$id' AND (deleted_at IS NULL OR is_starred = 1)").isNotEmpty()

    /** [count] devices holding the article `x` with its body, all in sync. */
    private suspend fun TestScope.holders(count: Int = 2): List<SyncDevice> {
        val all = (0 until count).map { device("h$it") }
        all[0].db.insertFeed("f", now = 1)
        all[0].exec(TransportFixtures.article("x", "f", content = BODY))
        repeat(2) { all.forEach { it.syncOk() } }
        all.forEach { assertEquals(BODY, it.body()) }
        return all
    }

    /** As if garbage collection had come round: [by] folds what is there, and only that base stays. */
    private suspend fun keepOnlyANewBase(by: SyncDevice) {
        val known = cloud.names()
        // Large enough, and incompressible, to be worth a fold.
        val padding = Random(now).nextBytes(20_000).joinToString("") { "%02x".format(it) }
        by.exec(TransportFixtures.feed("pad$now", title = padding))
        by.syncOk()
        by.syncOk() // the size of what a sync itself sent is known to the next one, which folds
        val base = cloud.transportNames().last { it.kind == TransportFileKind.BASE && it.fileName !in known }.fileName
        val covered = SyncFiles.query(cloud.bytesOf(base)!!, "SELECT name FROM ks_covered UNION SELECT name FROM ks_seen").map { it.single() }.toSet()
        val others = cloud.transportNames().filter { it.fileName != base && it.generation == generationOf(cloud) }
        assertTrue(others.all { it.kind == TransportFileKind.BASE || it.fileName in covered }, "the new base covers everything")
        others.forEach { cloud.files.remove(it.fileName) }
    }

    /** A new device, which joins once only a base folded by [from] is left, without the body of `x`. */
    private suspend fun TestScope.joined(from: SyncDevice, label: String = "new"): SyncDevice = device(label).also {
        keepOnlyANewBase(from)
        it.syncOk()
        assertNull(it.body(), "precondition: the cloud no longer holds the body")
        assertEquals(1, TransportFixtures.rows(it.file, "SELECT 1 FROM articles WHERE id = 'x' AND deleted_at IS NOT NULL").size)
    }

    /** Everyone syncs until a whole round writes nothing; more than a few rounds would be devices answering each other. */
    private suspend fun settle(all: List<SyncDevice>, maxRounds: Int = 4) {
        repeat(maxRounds) {
            val before = cloud.written.size
            all.forEach { it.syncOk() }
            if (cloud.written.size == before) {
                all.forEach { assertTrue(it.outbox().isEmpty(), "${it.label} has unsent changes") }
                return
            }
        }
        throw AssertionError("still sending after $maxRounds rounds: ${cloud.written.takeLast(6)}")
    }

    private fun assertAllShow(all: List<SyncDevice>, body: String = BODY) = all.forEach {
        assertTrue(it.shows(), it.label)
        assertEquals(body, it.body(), it.label)
    }

    @Test
    fun aHiddenBodyLeavesTheCloudAndStaysOnTheDevices() = slowTest {
        val (a, b) = holders()
        a.delete()
        settle(listOf(a, b))
        val n = joined(a)
        settle(listOf(a, b, n))
        assertEquals(BODY, a.body())
        assertEquals(BODY, b.body())
        assertNull(n.body())
    }

    /** Within the 30 days a device that joins gets the body from the cloud, so it needs nobody to send it again. */
    @Test
    fun aRecentlyHiddenBodyStaysInTheCloudForADeviceThatJoins() = slowTest {
        val (a, b) = holders()
        a.delete(age = 0)
        settle(listOf(a, b))
        keepOnlyANewBase(a)
        val n = device("new")
        n.syncOk()
        assertTrue(!n.shows())
        assertEquals(BODY, n.body())
        plantLightStar(b)
        n.syncOk() // no holder syncs again
        assertAllShow(listOf(n))
    }

    @Test
    fun aHiddenBodyLeavesTheCloudWithTheFirstBaseMadeAfterThirtyDays() = slowTest {
        val (a, b) = holders()
        a.delete(age = 0)
        settle(listOf(a, b))
        now += KS_HIDDEN_BODY_GRACE_MS
        joined(a)
        assertEquals(BODY, a.body())
    }

    /** b stars the article without knowing a deleted it. The star is sent before or after b hears of the deletion. */
    @Test
    fun aStarMadeUnawareOfTheDeletionBringsTheBodyToADeviceThatNeverHadIt() = slowTest {
        val (a, b) = holders()
        a.delete()
        a.syncOk()
        val n = joined(a)
        b.star(true)
        settle(listOf(b, n, a))
        assertAllShow(listOf(a, b, n))
    }

    /** The device that starred never syncs again after sending its star, which carries no body. */
    @Test
    fun aStarWhoseDeviceIsGoneGetsTheBodyFromTheOthers() = slowTest {
        val (a, b) = holders()
        a.delete()
        a.syncOk()
        val n = joined(a)
        plantLightStar(b)
        settle(listOf(n, a))
        assertAllShow(listOf(a, n))
    }

    /** The star reaches the other holder before the deletion does. */
    @Test
    fun aDeletionArrivingAfterTheStarKeepsTheBody() = slowTest {
        val (a, b, c) = holders(3)
        b.star(true)
        b.syncOk()
        c.syncOk()
        a.delete()
        settle(listOf(a, b, c))
        val n = device("new")
        settle(listOf(n, c, b, a))
        assertAllShow(listOf(a, b, c, n))
    }

    /** Unstarring an article that was deleted meanwhile undeletes it: hidden elsewhere, it is seen again. */
    @Test
    fun anUndeleteBringsTheBodyBack() = slowTest {
        val (a, b, c) = holders(3)
        a.star(true)
        settle(listOf(a, b, c))
        b.delete()
        settle(listOf(b, a, c))
        val n = device("new")
        n.syncOk()
        c.star(false)
        c.syncOk()
        settle(listOf(c, n, a, b))
        assertAllShow(listOf(a, b, c, n))
        assertTrue(TransportFixtures.rows(n.file, "SELECT 1 FROM articles WHERE id = 'x' AND deleted_at IS NULL AND deleted_updated_at IS NOT NULL").isNotEmpty())
    }

    /** The holders have different versions of the body; the newest ends up everywhere. */
    @Test
    fun devicesHoldingDifferentBodiesEndWithTheSameOne() = slowTest {
        val (a, b) = holders()
        a.delete()
        settle(listOf(a, b))
        // A refresh on a alone, while the article is hidden: its new body stays there.
        a.exec("UPDATE articles SET content = 'newer', body_kind = 0, body_hash = NULL, held_body_hash = NULL, body_updated_at = body_updated_at + 1000 WHERE id = 'x'")
        settle(listOf(a, b))
        assertEquals(BODY, b.body())
        val n = joined(a)
        plantLightStar(b)
        settle(listOf(b, n, a))
        assertAllShow(listOf(a, b, n), body = "newer")
    }

    /** A star that is not sent yet when the same star arrives from elsewhere, without a body, still sends the body. */
    @Test
    fun aQueuedChangeOfAnExposedArticleIsNotDroppedBeforeItsBodyIsInTheCloud() = slowTest {
        val (a, b) = holders()
        a.delete()
        settle(listOf(a, b))
        val n = joined(a)
        // As an own star of a hidden article, still queued as a light change.
        a.star(true)
        val stamp = TransportFixtures.rows(a.file, "SELECT starred_at, updated_at FROM articles WHERE id = 'x'").single().split("|")
        plantLightStar(b, starredAt = stamp[0].toLong(), updatedAt = stamp[1].toLong())
        settle(listOf(a, n))
        assertAllShow(listOf(a, n))
    }

    /** An article seen again and hidden again and seen again while a device is away. */
    @Test
    fun aDeviceAwayThroughSeveralChangesEndsWithTheBody() = slowTest {
        val (a, b, c) = holders(3)
        a.delete()
        settle(listOf(a, b))
        b.star(true)
        settle(listOf(a, b))
        b.star(false) // undeletes it
        settle(listOf(a, b))
        a.delete()
        settle(listOf(a, b))
        val n = joined(a)
        c.star(true)
        settle(listOf(c, n, a, b))
        assertAllShow(listOf(a, b, c, n))
    }

    /** Two rows of one article under two feed ids fold into one: one starred without a body, one hidden with it. */
    @Test
    fun aFoldOfAStarredAndAHiddenRowSendsTheBodyOnlyTheHiddenOneHad() = slowTest {
        val a = device("a")
        a.exec(TransportFixtures.feed("f1", url = "https://one"))
        a.exec(TransportFixtures.feed("f2", url = "https://two"))
        a.exec(TransportFixtures.article("x", "f1", guid = "g", isStarred = 1, starredAt = 100, deletedAt = 90, deletedUpdatedAt = 90))
        a.exec(TransportFixtures.article("y", "f2", guid = "g", content = BODY, deletedAt = 90, deletedUpdatedAt = 90))
        a.syncOk()
        val n = device("new")
        n.syncOk()
        assertNull(n.body("x"))
        assertNull(n.body("y"))
        // A redirect on another device finds that the two feeds are one.
        n.db.transaction { FeedIdentitySql.mergeLocally(n.driver, "f1", "f2") }
        settle(listOf(n, a))
        for (d in listOf(a, n)) {
            assertEquals(listOf("x|$BODY"), TransportFixtures.rows(d.file, "SELECT id, content FROM articles"), d.label)
        }
    }

    /** The same fold made by the device that has the body, outside any sync. */
    @Test
    fun aLocalFoldThatExposesABodySendsIt() = slowTest {
        val a = device("a")
        a.exec(TransportFixtures.feed("f1", url = "https://one"))
        a.exec(TransportFixtures.feed("f2", url = "https://two"))
        a.exec(TransportFixtures.article("x", "f1", guid = "g", isStarred = 1, starredAt = 100))
        a.exec(TransportFixtures.article("y", "f2", guid = "g", content = BODY, deletedAt = 90, deletedUpdatedAt = 90))
        a.syncOk()
        val n = device("new")
        n.syncOk()
        a.db.transaction { FeedIdentitySql.mergeLocally(a.driver, "f1", "f2") }
        settle(listOf(a, n))
        for (d in listOf(a, n)) {
            assertEquals(listOf("x|$BODY"), TransportFixtures.rows(d.file, "SELECT id, content FROM articles"), d.label)
        }
    }

    /** The star was sent into a generation the holder has left, and is received from there later. */
    @Test
    fun aStarReceivedFromALeftGenerationBringsTheBody() = slowTest {
        val (a, b) = holders()
        a.delete()
        settle(listOf(a, b))
        val left = generationOf(cloud)
        // The pointer is gone: a leaves the generation for a new one, and goes on receiving from the one it left.
        cloud.files.remove(SYNC_POINTER_PATH.removePrefix("/"))
        a.syncOk()
        assertNotEquals(left, generationOf(cloud))
        val n = joined(a)
        plantLightStar(b, generation = left)
        settle(listOf(a, n))
        assertAllShow(listOf(a, n))
    }

    /** Unstarred and starred again while a was away: as before to a, but the body left the cloud in between. */
    @Test
    fun anUnstarAndANewStarReceivedAtOnceBringTheBody() = slowTest {
        val (a, b, c) = holders(3)
        a.star(true)
        settle(listOf(a, b, c))
        b.delete()
        settle(listOf(a, b, c))
        plantLightStar(c, starred = 0)
        b.syncOk()
        assertTrue(!b.shows(), "the article was meant to be hidden")
        val n = joined(b)
        plantLightStar(b)
        settle(listOf(a, n))
        assertAllShow(listOf(a, n))
    }

    /** The article was seen again under an earlier build, which did not send its body; no later merge changes it. */
    @Test
    fun anArticleSeenAgainBeforeTheUpdateIsSentOnceAfterIt() = slowTest {
        val (a, b) = holders()
        a.delete()
        settle(listOf(a, b))
        val n = joined(a)
        a.star(true)
        a.exec("DELETE FROM sync_outbox")
        a.exec("DELETE FROM sync_state WHERE key = 'ks_catch_up_queued'")
        val stamp = TransportFixtures.rows(a.file, "SELECT starred_at, updated_at FROM articles WHERE id = 'x'").single().split("|")
        plantLightStar(b, starredAt = stamp[0].toLong(), updatedAt = stamp[1].toLong())
        settle(listOf(a, n))
        assertAllShow(listOf(a, n))
    }

    /**
     * The device with the body went back to an earlier build, which took in the star without sending the body, and is
     * updated again: this build had caught up in this generation before, yet sends that body, and only once.
     */
    @Test
    fun anArticleSeenAgainUnderAnEarlierBuildInBetweenIsSentAfterTheUpdate() = slowTest {
        for (foldFirst in listOf(false, true)) {
            val (a, b) = holders()
            a.delete()
            settle(listOf(a, b))
            val n = joined(a)
            plantLightStar(b)
            n.syncOk()
            assertNull(n.body(), "precondition: no holder synced since the star")
            val stamp = TransportFixtures.rows(n.file, "SELECT starred_at, updated_at FROM articles WHERE id = 'x'").single().split("|")
            a.asAnEarlierBuild("UPDATE articles SET is_starred = 1, starred_at = ${stamp[0]}, updated_at = ${stamp[1]} WHERE id = 'x'")
            a.restart()
            if (foldFirst) {
                // A refresh's redirect folds the article's feed before the first sync, which must not hide what is unsent.
                a.exec(TransportFixtures.feed("g", url = "https://other"))
                a.db.transaction { FeedIdentitySql.mergeLocally(a.driver, "f", "g") }
            }
            settle(listOf(a, n))
            assertAllShow(listOf(a, n))
            assertRestartsSendNothing(listOf(a, n))
            devices.forEach { it.close() }
            devices.clear()
            cloud.files.clear()
        }
    }

    /** What this build itself received, starred or sent is not taken for an earlier build's work at the next start. */
    @Test
    fun aRestartSendsNoBodyAgain() = slowTest {
        val (a, b) = holders()
        a.delete()
        settle(listOf(a, b))
        val n = joined(a)
        n.star(true)
        settle(listOf(a, b, n))
        assertAllShow(listOf(a, b, n))
        // The star was made between two syncs, which only the next start can tell from an earlier build's.
        n.restart()
        settle(listOf(a, b, n))
        assertRestartsSendNothing(listOf(a, b, n))
    }

    private suspend fun assertRestartsSendNothing(all: List<SyncDevice>) {
        val written = cloud.written.size
        all.forEach { it.restart() }
        repeat(2) { all.forEach { it.syncOk() } }
        assertEquals(written, cloud.written.size, "sent again: ${cloud.written.drop(written)}")
    }

    /** A change an earlier build merged: it records nothing to send. */
    private fun SyncDevice.asAnEarlierBuild(sql: String) {
        exec("UPDATE sync_capture SET enabled = 0")
        exec(sql)
        exec("UPDATE sync_capture SET enabled = 1")
    }

    /** As above, but the starred row has a body too: an older one than the hidden row's, which no file carries. */
    @Test
    fun aFoldThatReplacesTheBodyOfAStarredRowByAHiddenOnesSendsIt() = slowTest {
        val a = device("a")
        a.exec(TransportFixtures.feed("f1", url = "https://one"))
        a.exec(TransportFixtures.feed("f2", url = "https://two"))
        a.exec(TransportFixtures.article("x", "f1", guid = "g", content = "older", bodyAt = 50, isStarred = 1, starredAt = 100, deletedAt = 90, deletedUpdatedAt = 90))
        a.exec(TransportFixtures.article("y", "f2", guid = "g", content = BODY, bodyAt = 60, deletedAt = 90, deletedUpdatedAt = 90))
        a.syncOk()
        val n = device("new")
        n.syncOk()
        assertEquals("older", n.body("x"))
        assertNull(n.body("y"))
        n.db.transaction { FeedIdentitySql.mergeLocally(n.driver, "f1", "f2") }
        settle(listOf(n, a))
        for (d in listOf(a, n)) {
            assertEquals(listOf("x|$BODY"), TransportFixtures.rows(d.file, "SELECT id, content FROM articles"), d.label)
        }
    }

    /**
     * One article subscribed under two feed ids by two devices that never sync again: starred on one with an older body,
     * hidden on the other with the better one. The files keep the two rows apart, so the better body would leave the cloud
     * with the hidden row — unless the device that folded them sends it with the starred one.
     */
    @Test
    fun aBetterBodyOnlyAHiddenRowOfTheCloudHasIsSentWithTheStarredOne() = slowTest {
        val a = device("a")
        a.syncOk()
        val generation = generationOf(cloud)
        cloud.plantDelta(
            generation, "11111111-1111-4111-8111-111111111111", 1, TransportFixtures.feed("f1", url = "https://one"),
            TransportFixtures.article("x", "f1", guid = "g", content = "older", bodyAt = 50, isStarred = 1, starredAt = 100),
        )
        cloud.plantDelta(
            generation, "22222222-2222-4222-8222-222222222222", 1, TransportFixtures.feed("f2", url = "https://one"),
            TransportFixtures.article("y", "f2", guid = "g", content = BODY, bodyAt = 60, deletedAt = now, deletedUpdatedAt = now),
        )
        settle(listOf(a))
        assertEquals(BODY, a.body())
        now += KS_HIDDEN_BODY_GRACE_MS
        keepOnlyANewBase(a)
        val n = device("new")
        n.syncOk()
        assertAllShow(listOf(a, n))
        settle(listOf(a, n))
    }

    /**
     * [a] receives the body, on a hidden row, and the star in two files at once. Then b, whose listing does not show the
     * star yet, folds a base after the 30 days and never syncs again: the body is in no file any more.
     */
    private suspend fun TestScope.receiveBodyAndStarApart(away: Boolean) {
        val b = device("b")
        b.db.insertFeed("f", now = 1)
        b.syncOk()
        val c = device("c")
        c.syncOk()
        val a = device("a")
        if (away) settle(listOf(b, c, a)) // has joined, and is away from here on
        b.exec(TransportFixtures.article("x", "f", content = BODY))
        b.syncOk()
        b.delete(age = 0)
        b.syncOk()
        c.syncOk()
        val known = cloud.names().toSet()
        plantLightStar(c)
        val star = cloud.names().single { it !in known }
        a.syncOk()
        assertAllShow(listOf(a))
        // As if a had not folded, which it does only when that is worth it and the network allows it.
        val self = checkNotNull(a.state(SYNC_STATE_KS_DEVICE_ID))
        cloud.transportNames().filter { it.kind == TransportFileKind.BASE && it.device == self }.forEach { cloud.files.remove(it.fileName) }
        // What a sent is as late for b as the star is.
        val unseen = (cloud.transportNames().filter { it.device == self }.map { it.fileName } + star).associateWith { cloud.files.remove(it)!! }
        now += KS_HIDDEN_BODY_GRACE_MS
        keepOnlyANewBase(b)
        val base = cloud.transportNames().single { it.kind == TransportFileKind.BASE }.fileName
        assertEquals(listOf(listOf(null)), SyncFiles.query(cloud.bytesOf(base)!!, "SELECT content FROM articles WHERE id = 'x'"), "precondition")
        cloud.files.putAll(unseen)
        val n = device("new")
        n.syncOk()
        assertAllShow(listOf(a, n))
        settle(listOf(a, n))
    }

    @Test
    fun aBodyAndAStarReceivedAtOnceFromTwoFilesAreSentAgainInOne() = slowTest { receiveBodyAndStarApart(away = true) }

    /** As above, but a joins with that receive, so that its full send has to carry the body. */
    @Test
    fun aBodyAndAStarReceivedFromTwoFilesByAJoiningDeviceAreSentInOne() = slowTest { receiveBodyAndStarApart(away = false) }

    /** The body arrives on a hidden row, after the star: that row loses it once its 30 days are over. */
    @Test
    fun aBodyReceivedOnAHiddenRowAfterTheStarIsSentWithTheStar() = slowTest {
        val (a, b) = holders()
        a.delete(age = 0)
        settle(listOf(a, b))
        val hidden = TransportFixtures.rows(a.file, "SELECT deleted_at, deleted_updated_at FROM articles WHERE id = 'x'").single().split("|").map { it.toLong() }
        now += KS_HIDDEN_BODY_GRACE_MS
        val n = joined(a)
        plantLightStar(b)
        n.syncOk()
        assertNull(n.body())
        cloud.plantDelta(
            generationOf(cloud), "11111111-1111-4111-8111-111111111111", 1, feedRow("f"),
            TransportFixtures.article("x", "f", content = BODY, bodyAt = 100, deletedAt = hidden[0], deletedUpdatedAt = hidden[1]),
        )
        n.syncOk()
        assertAllShow(listOf(n))
        assertEquals(listOf(listOf("1", BODY)), lastSentBy(n))
    }

    /** A star that has the body in its own file needs nobody to send it again, however many files arrive with it. */
    @Test
    fun aBodyReceivedInOneFileWithTheStarIsNotSentAgain() = slowTest {
        val (a, b, c) = holders(3)
        a.delete()
        settle(listOf(a, b, c))
        b.star(true)
        b.syncOk()
        assertEquals(listOf(listOf("1", BODY)), lastSentBy(b))
        a.exec(TransportFixtures.feed("other"))
        a.exec("DELETE FROM sync_outbox WHERE tbl = 'articles'")
        a.syncOk()
        val before = cloud.transportNames().map { it.fileName }.toSet()
        c.syncOk()
        assertAllShow(listOf(c))
        assertTrue(cloud.transportNames().none { it.fileName !in before && it.kind == TransportFileKind.DELTA }, "nothing is sent")
        assertTrue(c.outbox().isEmpty())
    }

    /** The star and the body of `x` in the last delta [device] sent. */
    private fun lastSentBy(device: SyncDevice): List<List<String?>> {
        val self = checkNotNull(device.state(SYNC_STATE_KS_DEVICE_ID))
        val last = cloud.transportNames().filter { it.kind == TransportFileKind.DELTA && it.device == self }.maxBy { it.number }.fileName
        return SyncFiles.query(cloud.bytesOf(last)!!, "SELECT is_starred, content FROM articles WHERE id = 'x'")
    }

    /** What an earlier build sends for a star: a row without a body. As [b]'s next delta, unless told otherwise. */
    private fun plantLightStar(
        b: SyncDevice,
        starred: Long = 1,
        starredAt: Long = ++now,
        updatedAt: Long = 100,
        generation: String = generationOf(cloud),
        seq: Long = checkNotNull(b.state(SYNC_STATE_KS_LAST_SEQ)).toLong() + 1,
    ) {
        val deleted = TransportFixtures.rows(b.file, "SELECT deleted_at, deleted_updated_at FROM articles WHERE id = 'x'").single().split("|").map { it.toLongOrNull() }
        cloud.plantDelta(
            generation, checkNotNull(b.state(SYNC_STATE_KS_DEVICE_ID)), seq,
            feedRow("f"),
            TransportFixtures.article(
                "x", "f", isStarred = starred, starredAt = starredAt, updatedAt = updatedAt, bodyAt = 100,
                deletedAt = deleted[0], deletedUpdatedAt = deleted[1],
            ),
        )
        now += 1_000
    }

    private companion object {
        const val BODY = "<p>body</p>"
    }
}
