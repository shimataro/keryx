package works.merc.keryx.app.domain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import works.merc.keryx.app.core.ArticleBody
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KS_BODY_FILE_NAMED_WITHIN_MS
import works.merc.keryx.app.core.KS_BODY_FILE_REUSE_MS
import works.merc.keryx.app.core.KS_COMPACT_MIN_DELTAS
import works.merc.keryx.app.core.KS_DELTA_GRACE_MS
import works.merc.keryx.app.core.KS_SMALL_SEGMENTS
import works.merc.keryx.app.core.KS_UNOBTAINABLE_AFTER_MS
import works.merc.keryx.app.core.MILLIS_PER_DAY
import works.merc.keryx.app.core.NetworkCondition
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.core.SYNC_STATE_KS_TRAILING_RECEIVE
import works.merc.keryx.app.core.SYNC_STATE_KS_UNREFERENCED
import works.merc.keryx.app.core.errorOrNull
import works.merc.keryx.app.core.SYNC_STATE_KS_LOST_BODY_FILES
import works.merc.keryx.app.core.isOk
import works.merc.keryx.app.data.cloud.CloudFileEntry
import works.merc.keryx.app.data.cloud.CloudFileMeta
import works.merc.keryx.app.data.cloud.CloudStorage
import works.merc.keryx.app.domain.TransportFixtures.article
import works.merc.keryx.app.insertFeed
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Folding: the deltas' articles into new segments, their texts into body files, everything else taken over by name. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class FoldSyncTest : StaleCloudFilesSyncTestBase() {

    private var folding = false

    /** A device that folds, at any uncovered delta, while [folding]. */
    private fun TestScope.folder(label: String, cloud: FakeCloudStorage, hook: suspend (SyncHookPoint, String) -> Unit = { _, _ -> }) =
        device(label, cloud, compactionAllowed = { folding }, hook = hook).also { it.sendLimits = LIMITS }

    private fun TestScope.reader(label: String, cloud: FakeCloudStorage) =
        device(label, cloud, compactionAllowed = { false }).also { it.sendLimits = LIMITS }

    private fun text(seed: Int, bytes: Int = 3_000): String = Random(seed).let { r -> String(CharArray(bytes) { 'a' + r.nextInt(26) }) }

    private fun SyncDevice.exec(sql: String) = driver.execute(null, sql, 0)
    private fun SyncDevice.content(id: String) = db.articlesQueries.getById(id).executeAsOneOrNull()?.content
    private fun SyncDevice.edit(id: String, text: String, at: Long) = storedBody(text).let {
        exec("UPDATE articles SET content = '$text', body_hash = '${it.hash}', held_body_hash = '${it.hash}', body_updated_at = $at WHERE id = '$id'")
    }

    /** [articles] articles `a100`…, the text of each from its number. */
    private fun SyncDevice.library(articles: Int, bytes: Int = 8_000) {
        db.insertFeed("f", now = 1)
        repeat(articles) { exec(article("a${it + 100}", "f", content = text(it, bytes))) }
    }

    private fun FakeCloudStorage.packs() = names().mapNotNull(BodyFileName::parse)
    private fun FakeCloudStorage.segments() = names().mapNotNull(TransportFileName::parseSegment)
    private fun FakeCloudStorage.of(kind: TransportFileKind) = transportNames().filter { it.kind == kind }
    private fun FakeCloudStorage.newestBase() = of(TransportFileKind.BASE).maxBy { it.createdAt }.fileName
    private fun FakeCloudStorage.query(name: String, sql: String) = SyncFiles.query(checkNotNull(bytesOf(name)), sql).map { it.joinToString("|") }
    private fun FakeCloudStorage.partsOf(base: String) = query(base, "SELECT name FROM ks_part ORDER BY name")
    private fun FakeCloudStorage.bodies() = packs().flatMap { query(it.fileName, "SELECT hash, seq FROM bodies") }

    private fun later() { now += 60_000 }

    /** Sends [count] deltas of one new article each, `n0`…, whose texts they carry, and returns their names. */
    private suspend fun SyncDevice.sendArticles(cloud: FakeCloudStorage, count: Int, from: Int = 0): List<TransportFileName> {
        val before = cloud.of(TransportFileKind.DELTA)
        repeat(count) {
            later()
            exec(article("n${from + it}", "f", content = text(500 + from + it)))
            syncOk()
        }
        return (cloud.of(TransportFileKind.DELTA) - before.toSet()).also { assertEquals(count, it.size) }
    }

    private suspend fun SyncDevice.fold() {
        folding = true
        later()
        syncOk()
        folding = false
    }

    /**
     * As much time and folding as it takes for what has been folded to be deleted: a delta goes once a fold made a grace
     * period after it has one, too. What these folds take in is a setting, so they add no segment.
     */
    private suspend fun SyncDevice.collect() {
        repeat(2) {
            now += 2 * KS_DELTA_GRACE_MS
            exec("INSERT INTO global_settings (key, value, updated_at) VALUES ('k$now', 'v', $now)")
            syncOk()
            fold()
        }
        now += 2 * KS_DELTA_GRACE_MS
        fold()
    }

    /** An article too large for a segment stays in its delta; the fold is not made again, for nothing, at every sync. */
    @Test
    fun aFoldWithASegmentLargerThanADeviceAcceptsIsNotTriedAtEverySync() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.library(5)
        a.syncOk()
        val first = cloud.newestBase()
        val deltas = a.sendArticles(cloud, 1)
        a.repo.maxSegmentBytes = 1
        a.fold()
        assertEquals(first, cloud.newestBase())
        assertEquals(deltas, cloud.of(TransportFileKind.DELTA))
        val downloaded = mutableListOf<String>()
        cloud.downloadHook = { downloaded += it }
        a.fold()
        assertEquals(emptyList(), downloaded)
        val b = reader("b", cloud)
        b.syncOk()
        assertEquals(text(500), b.content("n0"))
    }

    @Test
    fun aFoldWritesOnlyWhatTheDeltasHold() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.library(40)
        a.syncOk()
        val (packs, segments) = cloud.packs().toSet() to cloud.segments().toSet()
        val first = cloud.newestBase()
        val deltas = a.sendArticles(cloud, 5)
        val written = cloud.written.size
        val downloaded = mutableListOf<String>()
        cloud.downloadHook = { downloaded += it }

        a.fold()

        val folded = cloud.newestBase()
        val (newPacks, newSegments) = cloud.packs() - packs to cloud.segments() - segments
        assertEquals(1, newPacks.size)
        assertEquals(1, newSegments.size)
        assertEquals(listOf(newPacks[0].fileName, newSegments[0].fileName, folded), cloud.written.drop(written), "bodies, segment, base, in this order")
        assertEquals((deltas.map { it.fileName } + first).sorted(), downloaded.sorted(), "no segment, no body file")
        assertEquals((segments + newSegments).map { it.fileName }.sorted(), cloud.partsOf(folded))
        assertEquals(listOf("0"), cloud.query(folded, "SELECT COUNT(*) FROM articles"))
        assertEquals((0 until 5).map { "n$it||" }, cloud.query(newSegments[0].fileName, "SELECT id, COALESCE(content, ''), COALESCE(summary, '') FROM articles ORDER BY id"))
        assertEquals(
            cloud.packs().map { "${it.fileName}|${checkNotNull(cloud.bytesOf(it.fileName)).size}" }.sorted(),
            cloud.query(folded, "SELECT name, size FROM ks_body_file ORDER BY name"),
        )

        // The deltas and the first base go, and what they held is still there.
        a.collect()
        assertEquals(emptyList(), deltas.filter { it in cloud.of(TransportFileKind.DELTA) })
        assertTrue(first !in cloud.names() && folded !in cloud.names())
        assertEquals((segments + newSegments).toSet(), cloud.segments().toSet())
        val b = reader("b", cloud)
        b.syncOk()
        assertEquals((0 until 40).map { text(it, 8_000) }, (0 until 40).map { b.content("a${it + 100}") })
        assertEquals((0 until 5).map { text(500 + it) }, (0 until 5).map { b.content("n$it") })
    }

    /** A newer row in a new segment wins over the older one in a segment taken over, in either order. */
    @Test
    fun anEditedArticleIsInTwoSegmentsAndTheNewerWins() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.library(10)
        a.syncOk()
        a.edit("a103", text(900), at = now)
        a.exec("UPDATE articles SET is_read = 1, read_at = $now WHERE id = 'a104'")
        later()
        a.syncOk()
        val delta = cloud.of(TransportFileKind.DELTA).single()
        a.fold()
        a.collect()
        assertTrue(delta !in cloud.of(TransportFileKind.DELTA))
        assertEquals(2, cloud.segments().size)
        val b = reader("b", cloud)
        b.syncOk()
        assertEquals(text(900), b.content("a103"))
        assertEquals(text(4, 8_000), b.content("a104"))
        assertEquals(1L, b.db.articlesQueries.getById("a104").executeAsOne().is_read)
    }

    /**
     * A delta may hold the only copy of a text until the body file it was moved to is seen to be there: nothing goes on a
     * base's account that lacks one, and the next fold puts the text into another.
     */
    @Test
    fun aBaseLackingABodyFileIsNoReasonToDeleteAnything() = slowTest {
        for (damage in listOf("none", "missing", "partial")) for (held in listOf(true, false)) {
            val case = "$damage, held: $held"
            val cloud = FakeCloudStorage()
            val a = folder("a", cloud)
            a.library(10)
            a.syncOk()
            val packs = cloud.packs().toSet()
            val deltas = a.sendArticles(cloud, 2)
            a.fold()
            val pack = (cloud.packs() - packs).single().fileName
            // The base whose vector covers them.
            now += 2 * KS_DELTA_GRACE_MS
            a.exec("INSERT INTO global_settings (key, value, updated_at) VALUES ('k', 'v', $now)")
            a.syncOk()
            a.fold()
            when (damage) {
                "missing" -> cloud.files.remove(pack)
                "partial" -> cloud.files.computeIfPresent(pack) { _, f -> FakeCloudStorage.StoredFile(f.bytes.copyOf(50), f.rev, 0, f.modifiedAt) }
            }
            if (!held) {
                a.exec("INSERT INTO sync_merging DEFAULT VALUES")
                a.exec("UPDATE articles SET content = NULL, held_body_hash = NULL WHERE id LIKE 'n%'")
                a.exec("DELETE FROM sync_merging")
            }
            a.foldLimits = FoldLimits(due = Long.MAX_VALUE)
            repeat(2) {
                now += 2 * KS_DELTA_GRACE_MS
                a.fold()
            }
            assertEquals(if (damage == "none") emptyList() else deltas, deltas.filter { it in cloud.of(TransportFileKind.DELTA) }, case)

            a.foldLimits = FoldLimits(due = 1)
            a.collect()
            assertEquals(emptyList(), deltas.filter { it in cloud.of(TransportFileKind.DELTA) }, case)
            val b = reader("b", cloud)
            b.syncOk()
            assertEquals((0 until 2).map { text(500 + it) }, (0 until 2).map { b.content("n$it") }, case)
        }
    }

    /** The size of a body file a delta names is learned from a listing that shows it; until then the base holds nothing up. */
    @Test
    fun aBodyFileNotListedYetIsSizedByALaterFold() = slowTest {
        val cloud = FakeCloudStorage()
        val a = reader("a", cloud)
        a.library(2)
        a.syncOk()
        val b = folder("b", cloud)
        b.syncOk()
        val packs = cloud.packs().toSet()
        a.exec(article("big", "f", content = text(800, 20_000)))
        later()
        a.syncOk()
        val pack = (cloud.packs() - packs).single().fileName
        val file = cloud.files.remove(pack)!!
        b.fold()
        val size = "SELECT size FROM ks_body_file WHERE name = '$pack'"
        assertEquals(listOf("0"), cloud.query(cloud.newestBase(), size))
        cloud.files[pack] = file
        b.sendArticles(cloud, 1)
        b.fold()
        assertEquals(listOf("${file.bytes.size}"), cloud.query(cloud.newestBase(), size))
    }

    @Test
    fun smallSegmentsBecomeOne() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.library(3)
        a.syncOk()
        repeat(12) { round ->
            a.sendArticles(cloud, 2, from = round * 2)
            a.fold()
            val named = cloud.partsOf(cloud.newestBase())
            assertTrue(named.size <= KS_SMALL_SEGMENTS, "round $round: ${named.size}")
        }
        assertTrue(cloud.query(cloud.newestBase(), "SELECT MAX(rows) FROM ks_part").single().toInt() > 10)
        a.collect()
        assertTrue(cloud.of(TransportFileKind.DELTA).size < 5)
        val b = reader("b", cloud)
        b.syncOk()
        assertEquals((0 until 24).map { text(500 + it) }, (0 until 24).map { b.content("n$it") })
        assertEquals((0 until 3).map { text(it, 8_000) }, (0 until 3).map { b.content("a${it + 100}") })
    }

    /** The small segments a fold made one of go with the bases that named them; so do those of a fold that never finished. */
    @Test
    fun segmentsNoBaseNamesAreDeletedOnceSeenSoForAWhile() = slowTest {
        val cloud = FakeCloudStorage()
        var stop = false
        val a = folder("a", cloud) { at, _ -> if (stop && at == SyncHookPoint.BEFORE_BASE_UPLOAD) { stop = false; throw SimulatedCrash() } }
        a.library(3)
        a.syncOk()
        val known = cloud.segments().toSet()
        a.sendArticles(cloud, 1)
        stop = true
        a.fold()
        val orphan = (cloud.segments() - known).single()
        repeat(6) {
            a.sendArticles(cloud, 1, from = it + 1)
            a.fold()
        }
        fun unnamed() = cloud.segments().map { it.fileName } - cloud.of(TransportFileKind.BASE).flatMap { cloud.partsOf(it.fileName) }.toSet()
        assertTrue(orphan.fileName in unnamed())
        // The bases replaced go, which leaves their small segments unnamed: these, old as they are, wait from now on.
        now += 2 * KS_DELTA_GRACE_MS
        a.fold()
        a.fold()
        assertTrue(orphan.fileName !in cloud.names(), "seen unnamed long enough")
        assertTrue(unnamed().isNotEmpty(), "seen unnamed, not yet deleted")
        now += KS_DELTA_GRACE_MS
        a.fold()
        assertEquals(emptyList(), unnamed())
        val b = reader("b", cloud)
        b.syncOk()
        assertEquals((0 until 7).map { text(500 + it) }, (0 until 7).map { b.content("n$it") })
    }

    /** A listing that misses a base says nothing about the segments it names, however long it does. */
    @Test
    fun aBaseTheListingMissesKeepsItsSegments() = slowTest {
        val cloud = FakeCloudStorage()
        val hidden = mutableSetOf<String>()
        val a = folder("a", cloud).also { it.cloudOverride = { MissingListing(cloud) { name -> name in hidden } } }
        a.library(3)
        a.syncOk()
        a.fold()
        val segments = cloud.segments()
        hidden += cloud.newestBase()
        repeat(4) {
            now += KS_DELTA_GRACE_MS + 60_000
            a.fold()
        }
        assertEquals(segments, cloud.segments())
        hidden.clear()
        now += KS_DELTA_GRACE_MS + 60_000
        a.fold()
        assertEquals(segments, cloud.segments())
    }

    /** A base this device has not read yet may name any segment: it is read before one is judged unnamed. */
    @Test
    fun aBaseNotReadYetIsReadBeforeASegmentIsTakenForUnnamed() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.library(3)
        a.syncOk()
        val b = folder("b", cloud)
        b.syncOk()
        // b folds; a, which has received the change itself, never needs b's base.
        a.sendArticles(cloud, 1)
        b.fold()
        val segments = cloud.segments()
        assertEquals(2, segments.size)
        a.foldLimits = FoldLimits(due = Long.MAX_VALUE)
        repeat(3) {
            later()
            a.fold()
            now += 5 * MILLIS_PER_DAY
        }
        a.fold()
        assertEquals(segments, cloud.segments())
    }

    /**
     * A segment taken for unnamed, whose base this device is then shown — while another base is missing from the listing,
     * without being able to read it, or by a sync that may not delete anything — is no longer so, also once that base is
     * missing itself, even where a lookup by name misses it too.
     */
    @Test
    fun aSegmentWhoseBaseWasShownMeanwhileOutlivesItsOldRecord() = slowTest {
        for (shown in listOf("while another is missing", "unreadable", "to a sync that only receives")) {
            val cloud = FakeCloudStorage()
            val hidden = mutableSetOf<String>()
            val a = folder("a", cloud).also { it.cloudOverride = { MissingListing(cloud, byNameToo = true) { name -> name in hidden } } }
            a.library(3)
            a.syncOk()
            val first = cloud.newestBase()
            val b = folder("b", cloud)
            b.syncOk()
            a.sendArticles(cloud, 1)
            b.fold()
            val (base, segments) = cloud.newestBase() to cloud.segments()
            assertEquals(2, segments.size)
            a.foldLimits = FoldLimits(due = Long.MAX_VALUE)
            // Never shown to a so far: what it alone names is taken for unnamed.
            hidden += base
            a.fold()
            hidden -= base
            when (shown) {
                "while another is missing" -> hidden += first
                "unreadable" -> cloud.queueDownload(Result.Err(CloudStorageException("unavailable")))
            }
            now += MILLIS_PER_DAY
            folding = shown != "to a sync that only receives"
            a.repo.sync()
            folding = false
            cloud.clearQueues()
            hidden -= first
            hidden += base
            now += KS_DELTA_GRACE_MS
            a.fold()
            assertEquals(segments, cloud.segments(), shown)
        }
    }

    /** The copy of a base that was listed is gone, and another is found by name: that one keeps what the base names from then on. */
    @Test
    fun aBaseFoundInAnotherCopyKeepsItsSegments() = slowTest {
        val cloud = FakeCloudStorage()
        val hidden = mutableSetOf<String>()
        var byNameToo = false
        val a = folder("a", cloud).also { it.cloudOverride = { MissingListing(cloud, byNameToo) { name -> name in hidden } } }
        a.library(3)
        a.syncOk()
        val b = folder("b", cloud)
        b.syncOk()
        a.sendArticles(cloud, 1)
        b.fold()
        val (base, segments) = cloud.newestBase() to cloud.segments()
        assertEquals(2, segments.size)
        a.foldLimits = FoldLimits(due = Long.MAX_VALUE)
        hidden += base
        a.fold()
        hidden -= base
        a.repo.sync()
        val listed = cloud.files.getValue(base)
        cloud.files[base] = FakeCloudStorage.StoredFile(listed.bytes, "another", 0, listed.modifiedAt)
        hidden += base
        a.fold()
        byNameToo = true
        // Two of them, for a record begun only after the first: each is long enough on its own.
        repeat(2) {
            now += KS_DELTA_GRACE_MS
            a.fold()
        }
        assertEquals(segments, cloud.segments())
    }

    /** That copy is on record at once, also when the sync is cancelled at the next base it looks up. */
    @Test
    fun aBaseFoundInAnotherCopyIsRecordedBeforeTheNextOneIsLookedUp() = slowTest {
        val cloud = FakeCloudStorage()
        val hidden = mutableSetOf<String>()
        val a = folder("a", cloud).also { it.cloudOverride = { MissingListing(cloud) { name -> name in hidden } } }
        a.library(3)
        a.syncOk()
        val b = folder("b", cloud)
        b.syncOk()
        val first = cloud.newestBase()
        a.sendArticles(cloud, 1)
        b.fold()
        val second = cloud.newestBase()
        a.repo.sync()
        a.foldLimits = FoldLimits(due = Long.MAX_VALUE)
        val listed = cloud.files.getValue(first)
        cloud.files[first] = FakeCloudStorage.StoredFile(listed.bytes, "another", 0, listed.modifiedAt)
        hidden += listOf(first, second)
        cloud.metadataListedHook = { if (it.name == second) throw CancellationException("disconnected") }
        assertFailsWith<CancellationException> { a.fold() }
        val recorded = UnreferencedFiles.decode(a.state(SYNC_STATE_KS_UNREFERENCED)).bases
        assertEquals(setOf("another"), recorded[first])
        assertEquals(setOf(cloud.files.getValue(second).rev), recorded[second])
    }

    /** Rows replaced since pile up in the segments taken over, until a fold writes them all anew, each article once. */
    @Test
    fun segmentsMostlyReplacedAreWrittenAnew() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        // Every segment here is too large to count as small.
        a.sendLimits = SendLimits(packed = 2_000, unpacked = 240_000, inlineBody = 5_000)
        a.library(12, bytes = 200)
        a.syncOk()
        val packs = cloud.packs().toSet()
        fun rows() = cloud.query(cloud.newestBase(), "SELECT SUM(rows) FROM ks_part").single().toInt()
        assertEquals(12, rows())
        val seen = mutableListOf<Int>()
        repeat(4) { round ->
            a.exec("UPDATE articles SET is_read = ${(round + 1) % 2}, read_at = ${now + round}")
            later()
            a.syncOk()
            a.fold()
            seen += rows()
        }
        assertEquals(listOf(24, 36, 12, 24), seen)
        // No text was moved, and what the articles name is still named.
        assertEquals(packs, cloud.packs().toSet())
        assertEquals(packs.map { it.fileName }.sorted(), cloud.query(cloud.newestBase(), "SELECT name FROM ks_body_file ORDER BY name"))
        val b = reader("b", cloud)
        b.syncOk()
        assertEquals((0 until 12).map { text(it, 200) }, (0 until 12).map { b.content("a${it + 100}") })
        assertTrue((0 until 12).all { b.db.articlesQueries.getById("a${it + 100}").executeAsOne().is_read == 0L })
        a.collect()
        val named = cloud.of(TransportFileKind.BASE).flatMap { cloud.partsOf(it.fileName) }.toSet()
        assertEquals(named, cloud.segments().mapTo(mutableSetOf()) { it.fileName })
    }

    /** A device holding fewer articles than the cloud does not write the same rows anew at every fold. */
    @Test
    fun aDeviceWithFewerArticlesWritesTheSegmentsAnewOnlyOnce() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.sendLimits = SendLimits(packed = 2_000, unpacked = 240_000, inlineBody = 5_000)
        a.library(12, bytes = 200)
        a.syncOk()
        a.exec("INSERT INTO sync_merging DEFAULT VALUES")
        a.exec("DELETE FROM articles WHERE id > 'a102'")
        a.exec("DELETE FROM sync_merging")
        val made = mutableListOf<Int>()
        repeat(4) {
            val before = cloud.segments().toSet()
            a.sendArticles(cloud, 1, from = it)
            a.fold()
            made += (cloud.segments() - before).sumOf { s -> cloud.query(s.fileName, "SELECT COUNT(*) FROM articles").single().toInt() }
        }
        assertEquals(listOf(13, 1, 1, 1), made)
    }

    /** What [cloud] says its newest base has the articles' texts in. */
    private fun FakeCloudStorage.namedPacks() = query(newestBase(), "SELECT name FROM ks_body_file ORDER BY name")

    /** Replaces every row there is, so that the next fold but one writes them all anew. */
    private suspend fun SyncDevice.replaceRows(rounds: Int) = repeat(rounds) {
        exec("UPDATE articles SET is_read = 1 - is_read, read_at = $now")
        later()
        syncOk()
        fold()
    }

    /** A body file of which little is in use goes: what is left of it moves, and only that is uploaded. */
    @Test
    fun whatIsLeftOfABodyFileMovesOnceLittleOfItIsInUse() = slowTest {
        for (edited in listOf(5, 6, 7)) {
            val cloud = FakeCloudStorage()
            val downloaded = mutableListOf<String>()
            cloud.downloadHook = { downloaded += it }
            val a = folder("a", cloud)
            a.sendLimits = SendLimits(packed = 150_000, unpacked = 240_000, inlineBody = 5_000)
            a.library(12, bytes = 300)
            a.syncOk()
            val first = cloud.packs().single()
            assertEquals(12, first.pieces)
            repeat(edited) { a.edit("a${it + 100}", text(900 + it, 300), at = now) }
            later()
            a.syncOk()
            a.fold()
            val second = (cloud.packs() - first).single()
            a.replaceRows(2)
            if (edited <= 6) {
                assertEquals(listOf(first, second).map { it.fileName }.sorted(), cloud.namedPacks(), "$edited")
                assertTrue(first.fileName !in downloaded, "$edited")
            } else {
                val moved = (cloud.packs() - first - second).single()
                assertEquals(5, moved.pieces)
                assertEquals(listOf(second, moved).map { it.fileName }.sorted(), cloud.namedPacks())
                assertEquals(1, downloaded.count { it == first.fileName })
                assertTrue(second.fileName !in downloaded)
                // Nothing names the first file, so a device joining does not need it.
                cloud.files.remove(first.fileName)
            }
            val b = reader("b", cloud)
            b.syncOk()
            assertEquals((0 until 12).map { text(if (it < edited) 900 + it else it, 300) }, (0 until 12).map { b.content("a${it + 100}") }, "$edited")
        }
    }

    /** What is in use is what the cloud's articles name: a change not sent yet must not cost the others the text it replaces. */
    @Test
    fun anUnsentEditDoesNotTakeABodyOutOfUse() = slowTest {
        val cloud = FakeCloudStorage()
        var edit: (() -> Unit)? = null
        // This sync has sent then, and its fold has not judged yet what is in use.
        val a = folder("a", cloud) { at, _ -> if (at == SyncHookPoint.AFTER_SEND_COMMIT) edit?.also { edit = null }?.invoke() }
        a.library(12, bytes = 300)
        a.syncOk()
        val first = cloud.packs().single()
        a.replaceRows(1)
        a.exec("UPDATE articles SET is_read = 1 - is_read, read_at = $now")
        later()
        a.syncOk()
        a.exec("INSERT INTO global_settings (key, value, updated_at) VALUES ('k', 'v', $now)")
        edit = { repeat(12) { a.edit("a${it + 100}", text(900 + it, 300), at = now) } }
        a.fold()
        assertTrue(edit == null)
        assertTrue(first.fileName in cloud.namedPacks())
        a.replaceRows(1)
        val b = reader("b", cloud)
        b.syncOk()
        assertEquals((0 until 12).map { text(900 + it, 300) }, (0 until 12).map { b.content("a${it + 100}") })
        assertTrue(first in cloud.packs())
    }

    /** A file that cannot be had for now, and one with a part of a body whose rest is elsewhere, stay as they are. */
    @Test
    fun aBodyThatCannotBeMovedStaysWhereItIs() = slowTest {
        for (case in listOf("unreachable", "in two files")) {
            val cloud = FakeCloudStorage()
            val a = folder("a", cloud)
            a.db.insertFeed("f", now = 1)
            val big = if (case == "in two files") 300_000 else 300
            a.sendLimits = SendLimits(packed = 250_000, unpacked = 330_000, inlineBody = 5_000)
            repeat(11) { a.exec(article("a${it + 100}", "f", content = text(it, 300))) }
            a.exec(article("a111", "f", content = text(11, big)))
            a.syncOk()
            val first = cloud.packs().toSet()
            assertEquals(if (big > 300) 2 else 1, first.size)
            repeat(11) { a.edit("a${it + 100}", text(900 + it, 300), at = now) }
            later()
            a.syncOk()
            a.fold()
            if (case == "unreachable") a.cloudOverride = { Unreachable(cloud, first.map { it.fileName }) }
            val downloaded = mutableListOf<String>()
            cloud.downloadHook = { downloaded += it }
            a.replaceRows(2)
            assertTrue(downloaded.none { BodyFileName.parse(it) != null }, case)
            assertTrue(cloud.namedPacks().containsAll(first.map { it.fileName }), case)
            val b = reader("b", cloud)
            b.syncOk()
            assertEquals(text(11, big), b.content("a111"), case)
        }
    }

    /** A body file that is gone is made anew by a device holding the texts, once; one holding none changes nothing. */
    @Test
    fun aBodyFileThatIsGoneIsMadeAnewByADeviceHoldingItsTexts() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.library(5)
        a.syncOk()
        val gone = cloud.packs()
        val b = folder("b", cloud)
        gone.forEach { cloud.files.remove(it.fileName) }
        b.syncOk()
        assertEquals(null, b.content("a100"))

        b.sendArticles(cloud, 1)
        b.fold()
        assertTrue(cloud.namedPacks().containsAll(gone.map { it.fileName }), "b holds none of them")
        b.sendArticles(cloud, 1, from = 1)
        assertEquals(1, cloud.partsOf(cloud.newestBase()).size)
        b.fold()
        assertEquals(2, cloud.partsOf(cloud.newestBase()).size, "b does not try again")

        a.syncOk()
        a.sendArticles(cloud, 1, from = 2)
        a.fold()
        assertTrue(cloud.namedPacks().all { it in cloud.names() })
        val c = reader("c", cloud)
        c.syncOk()
        assertEquals((0 until 5).map { text(it, 8_000) }, (0 until 5).map { c.content("a${it + 100}") })
        assertEquals((0 until 3).map { text(500 + it) }, (0 until 3).map { c.content("n$it") })
    }

    /** Lets [days] pass, with a sync that may delete, but folds nothing, every week. */
    private suspend fun SyncDevice.pass(days: Int) {
        val limits = foldLimits
        foldLimits = FoldLimits(due = Long.MAX_VALUE)
        repeat(days / 6) {
            now += 6 * MILLIS_PER_DAY
            fold()
        }
        foldLimits = limits
    }

    /** A library whose first body file a fold has taken out of use; returns it. */
    private suspend fun SyncDevice.outOfUse(cloud: FakeCloudStorage): BodyFileName {
        library(12, bytes = 300)
        syncOk()
        val first = cloud.packs().single()
        repeat(10) { edit("a${it + 100}", text(900 + it, 300), at = now) }
        later()
        syncOk()
        fold()
        replaceRows(2)
        assertTrue(first.fileName !in cloud.namedPacks())
        return first
    }

    /** Waits until the last base naming [pack] has gone. */
    private suspend fun SyncDevice.untilUnnamed(cloud: FakeCloudStorage, pack: BodyFileName) {
        var weeks = 0
        while (cloud.of(TransportFileKind.BASE).any { pack.fileName in cloud.query(it.fileName, "SELECT name FROM ks_body_file") }) {
            assertTrue(pack in cloud.packs())
            check(weeks++ < 20)
            pass(6)
        }
    }

    /** A body file nothing names goes a month after the last base naming it, and only then. */
    @Test
    fun aBodyFileNothingNamesGoesAfterAMonth() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        val first = a.outOfUse(cloud)
        a.untilUnnamed(cloud, first)
        a.pass(24)
        assertTrue(first in cloud.packs())
        a.pass(12)
        assertTrue(first !in cloud.packs())
        assertEquals(cloud.namedPacks(), cloud.packs().map { it.fileName }.sorted())
        val b = reader("b", cloud)
        b.syncOk()
        assertEquals((0 until 12).map { text(if (it < 10) 900 + it else it, 300) }, (0 until 12).map { b.content("a${it + 100}") })
    }

    /** A copy written meanwhile under the same name (an upload repeated late, say) has to be as old itself. */
    @Test
    fun aBodyFileWrittenAgainWaitsAnew() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        val first = a.outOfUse(cloud)
        a.untilUnnamed(cloud, first)
        a.pass(24)
        cloud.files.computeIfPresent(first.fileName) { _, f -> FakeCloudStorage.StoredFile(f.bytes, "again", 0, now) }
        a.pass(24)
        assertTrue(first in cloud.packs())
        a.pass(12)
        assertTrue(first !in cloud.packs())
    }

    /** One only a delta names stays, however old: nothing has been folded for months. */
    @Test
    fun aBodyFileADeltaNamesStays() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.library(2)
        a.syncOk()
        val packs = cloud.packs().toSet()
        a.exec(article("big", "f", content = text(800, 20_000)))
        later()
        a.syncOk()
        val pack = (cloud.packs() - packs).single()
        a.pass(120)
        assertTrue(pack in cloud.packs())
        val b = reader("b", cloud)
        b.syncOk()
        assertEquals(text(800, 20_000), b.content("big"))
    }

    /** Nor does one go while a delta cannot be read, since that may name it. */
    @Test
    fun aDeltaThatCannotBeReadKeepsTheBodyFiles() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        val first = a.outOfUse(cloud)
        a.untilUnnamed(cloud, first)
        a.pass(24)
        a.exec("INSERT INTO global_settings (key, value, updated_at) VALUES ('k', 'v', $now)")
        val limits = a.foldLimits
        a.foldLimits = FoldLimits(due = Long.MAX_VALUE)
        var gone = 0
        // Listed, but gone once it is asked for.
        cloud.downloadHook = { name -> if (TransportFileName.parse(name)?.kind == TransportFileKind.DELTA) { cloud.files.remove(name); gone++ } }
        now += 12 * MILLIS_PER_DAY
        a.fold()
        assertTrue(gone > 0)
        assertTrue(first in cloud.packs())
        cloud.downloadHook = null
        a.foldLimits = limits
        a.pass(6)
        assertTrue(first !in cloud.packs())
    }

    /** Nor while this device receives from a generation it has left, though a lagging listing shows no file of it. */
    @Test
    fun receivingFromALeftGenerationKeepsTheBodyFiles() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        val first = a.outOfUse(cloud)
        a.untilUnnamed(cloud, first)
        a.pass(24)
        val hidden = cloud.transportNames().first().copy(generation = ids()).fileName
        val left = checkNotNull(TransportFileName.parse(hidden)).generation
        cloud.put(hidden, byteArrayOf(1))
        a.cloudOverride = { MissingListing(cloud) { it == hidden } }
        a.db.sync_stateQueries.upsert(
            SYNC_STATE_KS_TRAILING_RECEIVE,
            checkNotNull(TrailingReceiveRecord.encode(TrailingReceiveRecord.Record(mapOf(left to emptySet()), emptyMap(), mapOf(left to mapOf(hidden to setOf("r")))))),
        )
        a.pass(12)
        assertTrue(first in cloud.packs())
        // The receive is over.
        a.db.sync_stateQueries.upsert(SYNC_STATE_KS_TRAILING_RECEIVE, "")
        a.pass(12)
        assertTrue(first !in cloud.packs())
    }

    /** What a reset replaced stays recoverable by hand, bodies included; they go a month after the last file naming them. */
    @Test
    fun bodyFilesOutliveTheGenerationThatNamesThem() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.library(3)
        a.syncOk()
        val (packs, old) = cloud.packs().toSet() to cloud.transportNames().first().generation
        later()
        assertTrue(a.repo.resetCloudData().isOk)
        fun oldFiles() = cloud.transportNames().count { it.generation == old }
        var months = 0
        while (oldFiles() > 0) {
            assertTrue(cloud.packs().containsAll(packs))
            a.pass(6)
            check(months++ < 20)
        }
        a.pass(24)
        assertTrue(cloud.packs().containsAll(packs))
        a.pass(12)
        assertTrue(cloud.packs().none { it in packs })
        assertEquals(cloud.namedPacks(), cloud.packs().map { it.fileName }.sorted())
    }

    /** A reset may have named the file anew since the listing: the pointer is read again before anything goes. */
    @Test
    fun aPointerThatChangedKeepsTheBodyFiles() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        val first = a.outOfUse(cloud)
        a.untilUnnamed(cloud, first)
        a.pass(24)
        val pointer = SYNC_POINTER_PATH.removePrefix("/")
        var asked = 0
        cloud.metadataHook = { path ->
            if (path.removePrefix("/") == pointer && ++asked >= 2) {
                cloud.files.computeIfPresent(pointer) { _, f -> FakeCloudStorage.StoredFile(f.bytes, "changed-$asked", 0, f.modifiedAt) }
            }
        }
        a.pass(6)
        a.pass(6)
        assertTrue(asked >= 2)
        assertTrue(first in cloud.packs())
        cloud.metadataHook = null
        a.pass(12)
        assertTrue(first !in cloud.packs())
    }

    /**
     * A device that never fetched a hidden article's body, and has merged only deltas since it was moved, resets: the new
     * generation names the file the body is in now, and it is there once the article is visible again.
     */
    @Test
    fun aResetNamesWhereABodyNotHeldIsNow() = slowTest {
        val cloud = FakeCloudStorage()
        val b = reader("b", cloud)
        bodyMovedUnseenBy(b, cloud)
        assertTrue(b.repo.resetCloudData().isOk)
        assertTheMovedBodyIsKept(b, cloud)
    }

    /**
     * b replaces a retired generation whose bases have been refused for so long that the receive before that no longer waits for
     * them. Nor can what is to find out where the body is: the network turns metered as that lists the files and back at the next
     * listing, or the storage goes on failing. b stays in the generation until it knows.
     */
    @Test
    fun aRepairWaitsUntilItKnowsWhereABodyNotHeldIsNow() = slowTest {
        for (metered in listOf(true, false)) {
            val cloud = FakeCloudStorage()
            val network = Net()
            val b = device("b", cloud, compactionAllowed = { false }, automaticSyncScopeFlow = network.flow).also { it.sendLimits = LIMITS }
            bodyMovedUnseenBy(b, cloud)
            val generation = generationOf(cloud)
            cloud.plantMarker(generation)
            val bases = cloud.of(TransportFileKind.BASE).map { it.fileName }
            cloud.downloadHook = { if (it in bases) cloud.queueDownload(Result.Err(CloudStorageException("simulated"))) }
            repeat(3) {
                assertIs<CloudStorageException>(b.repo.sync(SyncTrigger.AUTOMATIC).errorOrNull)
                now += KS_UNOBTAINABLE_AFTER_MS / 2
            }
            var listings = 0
            cloud.listHook = { network.set(if (++listings == 3 && metered) METERED else NetworkCondition.UNRESTRICTED) }
            cloud.downloadHook = { if (it in bases && (listings < 3 || !metered)) cloud.queueDownload(Result.Err(CloudStorageException("simulated"))) }
            var result = b.repo.sync(SyncTrigger.AUTOMATIC)
            assertTrue(listings >= 3)
            // A sync asks for a few of the bases only, so it takes some more until each has been refused for long enough.
            var syncs = 0
            while (!metered && !result.isOk) {
                assertTrue(syncs++ < 10, "$result")
                now += KS_UNOBTAINABLE_AFTER_MS / 2
                result = b.repo.sync(SyncTrigger.AUTOMATIC)
            }
            assertTrue(result.isOk, "$result")
            // Refused for a day, the bases hold b no longer; a network that forbids reading them still does.
            assertEquals(metered, generation == generationOf(cloud), "metered=$metered")
            cloud.listHook = null
            cloud.downloadHook = null
            network.set(NetworkCondition.UNRESTRICTED)
            later()
            b.syncOk()
            assertTrue(generation != generationOf(cloud))
            // Left without knowing the new place, the first base names the old one; the bases tell once they can be read.
            assertTheMovedBodyIsKept(b, cloud, placeKnown = metered)
        }
    }

    private suspend fun TestScope.assertTheMovedBodyIsKept(b: SyncDevice, cloud: FakeCloudStorage, placeKnown: Boolean = true) {
        if (placeKnown) assertTrue(cloud.namedPacks().all { it in cloud.names() })
        b.exec("UPDATE articles SET is_starred = 1, starred_at = $now WHERE id = 'a111'")
        later()
        b.syncOk()
        assertEquals(text(11, 300), b.content("a111"))
        val fresh = reader("fresh", cloud)
        later()
        fresh.syncOk()
        assertEquals(text(11, 300), fresh.content("a111"))
    }

    /** Leaves [b] without the text of the hidden article a111, which a fold of another device has moved: b knows only the file it is gone from. */
    private suspend fun TestScope.bodyMovedUnseenBy(b: SyncDevice, cloud: FakeCloudStorage) {
        val a = folder("a", cloud)
        a.library(12, bytes = 300)
        a.exec("UPDATE articles SET deleted_at = 1 WHERE id = 'a111'")
        a.syncOk()
        val first = cloud.packs().single()
        b.syncOk()
        // It came with the others, in the same file.
        b.exec("INSERT INTO sync_merging DEFAULT VALUES")
        b.exec("UPDATE articles SET content = NULL, held_body_hash = NULL WHERE id = 'a111'")
        b.exec("DELETE FROM sync_merging")
        repeat(10) {
            a.edit("a${it + 100}", text(900 + it, 300), at = now)
        }
        later()
        a.syncOk()
        b.syncOk()
        a.fold()
        repeat(2) {
            a.exec("UPDATE articles SET is_read = 1 - is_read, read_at = $now")
            later()
            a.syncOk()
            b.syncOk()
            a.fold()
        }
        assertTrue(first.fileName !in cloud.namedPacks())
        cloud.files.remove(first.fileName)
        later()
    }

    /**
     * The body file of a text the resetting device never fetched is gone from the cloud, by someone else's hand. What the
     * device can still show it keeps, and a device that holds the text brings it back when it joins the new generation.
     */
    @Test
    fun aTextWhoseFileIsGoneAtAResetComesBackFromADeviceThatHoldsIt() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.library(3, bytes = 300)
        a.syncOk()
        val b = reader("b", cloud)
        b.syncOk()
        val old = b.content("a101")
        // b knows the new text by its name only, and reads the old one meanwhile.
        b.exec("INSERT INTO sync_merging DEFAULT VALUES")
        b.exec("UPDATE articles SET body_hash = '${ArticleBody.hashOf(text(900, 300), null)}', body_updated_at = $now WHERE id = 'a101'")
        b.exec("DELETE FROM sync_merging")
        a.edit("a101", text(900, 300), at = now)
        a.syncOk()
        // Also the delta that carried it: a has nothing left to send, and only joining makes it look what the cloud lacks.
        (cloud.packs().map { it.fileName } + cloud.of(TransportFileKind.DELTA).map { it.fileName }).forEach(cloud.files::remove)
        later()
        assertTrue(b.repo.resetCloudData().isOk)
        assertEquals(old, b.content("a101"))

        later()
        a.syncOk()
        later()
        b.syncOk()
        assertEquals(text(900, 300), b.content("a101"))
        val fresh = reader("fresh", cloud)
        fresh.syncOk()
        assertEquals(text(900, 300), fresh.content("a101"))
    }

    /**
     * As above, but the file the body was in is still there when the reset begins, about to be deleted by a device that has
     * already looked at the pointer: the new generation names the file the body was moved to as well, also if a later listing
     * misses that one, and a lookup by name with it. A reset that cannot read for now where that is changes nothing.
     */
    @Test
    fun aResetNamesNoFileAloneThatMayBeDeletedMeanwhile() = slowTest {
        for (lagging in listOf(false, true)) {
            val cloud = FakeCloudStorage()
            val a = folder("a", cloud)
            a.library(12, bytes = 300)
            a.exec("UPDATE articles SET deleted_at = 1 WHERE id = 'a111'")
            a.syncOk()
            val first = cloud.packs().single()
            val b = device("b", cloud, compactionAllowed = { false }) { point, _ ->
                if (point == SyncHookPoint.BEFORE_POINTER_REPLACE) cloud.files.remove(first.fileName)
            }.also { it.sendLimits = LIMITS }
            b.syncOk()
            b.exec("INSERT INTO sync_merging DEFAULT VALUES")
            b.exec("UPDATE articles SET content = NULL, held_body_hash = NULL WHERE id = 'a111'")
            b.exec("DELETE FROM sync_merging")
            repeat(10) { a.edit("a${it + 100}", text(900 + it, 300), at = now) }
            later()
            a.syncOk()
            b.syncOk()
            a.fold()
            repeat(2) {
                a.exec("UPDATE articles SET is_read = 1 - is_read, read_at = $now")
                later()
                a.syncOk()
                b.syncOk()
                a.fold()
            }
            a.untilUnnamed(cloud, first)
            a.pass(24)
            assertTrue(first in cloud.packs())
            later()
            val names = cloud.names().toSet()
            b.cloudOverride = { Unreachable(cloud, listOf(cloud.newestBase())) }
            assertIs<CloudStorageException>(b.repo.resetCloudData().errorOrNull)
            assertEquals(names, cloud.names().toSet())
            b.cloudOverride = null
            val hidden = mutableSetOf<String>()
            val (base, moved) = cloud.newestBase() to cloud.namedPacks()
            if (lagging) {
                b.cloudOverride = { MissingListing(cloud, byNameToo = true) { it in hidden } }
                cloud.downloadHook = { if (it == base) hidden += moved }
            }
            assertTrue(b.repo.resetCloudData().isOk)
            assertEquals(lagging, hidden.isNotEmpty())
            // The texts b holds were sent anew: only the one it does not hold is in a file from before.
            assertTrue(cloud.namedPacks().any { it in moved }, "lagging: $lagging")
            cloud.downloadHook = null
            hidden.clear()
            assertTrue(first !in cloud.packs())
            b.exec("UPDATE articles SET is_starred = 1, starred_at = $now WHERE id = 'a111'")
            later()
            b.syncOk()
            assertEquals(text(11, 300), b.content("a111"))
        }
    }

    /**
     * The one file with a text the resetting device names but does not hold is about to go, since the others have a newer
     * version of it: the text is fetched first, and the new generation has it in a file of its own. A reset that cannot read
     * it for now changes nothing.
     */
    @Test
    fun aResetFetchesATextWhoseOnlyFileMayBeDeletedMeanwhile() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.library(12, bytes = 300)
        a.exec("UPDATE articles SET deleted_at = 1 WHERE id = 'a111'")
        a.syncOk()
        val first = cloud.packs().single()
        val b = device("b", cloud, compactionAllowed = { false }) { point, _ ->
            if (point == SyncHookPoint.BEFORE_POINTER_REPLACE) cloud.files.remove(first.fileName)
        }.also { it.sendLimits = LIMITS }
        b.syncOk()
        b.exec("INSERT INTO sync_merging DEFAULT VALUES")
        b.exec("UPDATE articles SET content = NULL, held_body_hash = NULL WHERE id = 'a111'")
        b.exec("DELETE FROM sync_merging")
        repeat(12) { a.edit("a${it + 100}", text(900 + it, 300), at = now) }
        later()
        a.syncOk()
        a.fold()
        repeat(2) {
            a.exec("UPDATE articles SET is_read = 1 - is_read, read_at = $now")
            later()
            a.syncOk()
            a.fold()
        }
        a.untilUnnamed(cloud, first)
        a.pass(24)
        assertTrue(first in cloud.packs())
        later()
        val names = cloud.names().toSet()
        b.cloudOverride = { Unreachable(cloud, listOf(first.fileName)) }
        assertIs<CloudStorageException>(b.repo.resetCloudData().errorOrNull)
        assertEquals(names, cloud.names().toSet())
        b.cloudOverride = null
        assertTrue(b.repo.resetCloudData().isOk)
        assertTrue(first !in cloud.packs())
        b.exec("UPDATE articles SET is_starred = 1, starred_at = $now WHERE id = 'a111'")
        later()
        b.syncOk()
        assertEquals(text(11, 300), b.content("a111"))
        val c = folder("c", cloud)
        c.syncOk()
        assertEquals(text(11, 300), c.content("a111"))
    }

    /** Where a body not held here is was looked up weeks ago, once a reset goes on after standing still: it may be gone. */
    @Test
    fun aResetThatStoodStillSinceItLookedThePlacesUpIsNoReset() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.library(12, bytes = 300)
        a.exec("UPDATE articles SET deleted_at = 1 WHERE id = 'a111'")
        a.syncOk()
        val b = folder("b", cloud)
        b.syncOk()
        b.exec("INSERT INTO sync_merging DEFAULT VALUES")
        b.exec("UPDATE articles SET content = NULL, held_body_hash = NULL WHERE id = 'a111'")
        b.exec("DELETE FROM sync_merging")
        later()
        val (left, pointer) = b.generation() to cloud.files.getValue("keryx-sync.json").rev
        // Only until it has joined the new generation: the time from there on is asked about on its own.
        cloud.listHook = { if (b.generation() == left) now += KS_BODY_FILE_NAMED_WITHIN_MS + 1 }
        assertIs<CloudStorageException>(b.repo.resetCloudData().errorOrNull)
        assertEquals(pointer, cloud.files.getValue("keryx-sync.json").rev)
        assertEquals(1, cloud.of(TransportFileKind.BASE).size)
        cloud.listHook = null
        assertTrue(b.repo.resetCloudData().isOk)
        b.exec("UPDATE articles SET is_starred = 1, starred_at = $now WHERE id = 'a111'")
        later()
        b.syncOk()
        assertEquals(text(11, 300), b.content("a111"))
    }

    /**
     * A reset that stopped after it had joined its new generation looks the places up in the one the others are still in: a text
     * moved there meanwhile is in no file this device knows of.
     */
    @Test
    fun aResetTriedAgainFindsATextMovedSinceTheFirstTry() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.library(12, bytes = 300)
        a.exec("UPDATE articles SET deleted_at = 1 WHERE id = 'a111'")
        a.syncOk()
        val first = cloud.packs().single()
        val b = device("b", cloud, compactionAllowed = { false }) { _, _ -> }.also { it.sendLimits = LIMITS }
        b.syncOk()
        b.exec("INSERT INTO sync_merging DEFAULT VALUES")
        b.exec("UPDATE articles SET content = NULL, held_body_hash = NULL WHERE id = 'a111'")
        b.exec("DELETE FROM sync_merging")
        later()
        val left = b.generation()
        cloud.listHook = { if (b.generation() == left) now += KS_BODY_FILE_NAMED_WITHIN_MS + 1 }
        assertIs<CloudStorageException>(b.repo.resetCloudData().errorOrNull)
        cloud.listHook = null
        // The second try has sent its base, but cannot replace the pointer.
        cloud.queueUpload(Result.Err(CloudStorageException("offline")))
        assertIs<CloudStorageException>(b.repo.resetCloudData().errorOrNull)
        assertEquals(2, cloud.of(TransportFileKind.BASE).size)
        assertTrue(b.generation() != left)

        repeat(10) { a.edit("a${it + 100}", text(900 + it, 300), at = now) }
        later()
        a.syncOk()
        a.fold()
        a.replaceRows(2)
        assertEquals(left, a.generation())
        val folded = cloud.of(TransportFileKind.BASE).filter { it.generation == left }.maxBy { it.createdAt }
        assertTrue(first.fileName !in cloud.query(folded.fileName, "SELECT name FROM ks_body_file"))
        cloud.files.remove(first.fileName)

        assertTrue(b.repo.resetCloudData().isOk)
        // Also a device that has nothing but the new generation's base.
        val c = folder("c", cloud)
        c.syncOk()
        c.exec("UPDATE articles SET is_starred = 1, starred_at = $now WHERE id = 'a111'")
        later()
        c.syncOk()
        assertEquals(text(11, 300), c.content("a111"))
        b.exec("UPDATE articles SET is_starred = 1, starred_at = $now WHERE id = 'a111'")
        later()
        b.syncOk()
        assertEquals(text(11, 300), b.content("a111"))
    }

    /** Nothing names the files a fold's bodies went into before its base does: one that stood still for weeks may name none. */
    @Test
    fun aFoldThatStoodStillMakesNoBase() = slowTest {
        val cloud = FakeCloudStorage()
        var still = false
        val a = folder("a", cloud) { at, _ -> if (still && at == SyncHookPoint.BEFORE_BASE_UPLOAD) { still = false; now += KS_BODY_FILE_NAMED_WITHIN_MS + 1 } }
        a.library(3)
        a.syncOk()
        a.sendArticles(cloud, KS_COMPACT_MIN_DELTAS)
        val bases = cloud.of(TransportFileKind.BASE)
        still = true
        a.fold()
        assertTrue(!still)
        assertEquals(bases, cloud.of(TransportFileKind.BASE))
        a.fold()
        assertEquals(bases.size + 1, cloud.of(TransportFileKind.BASE).size)
    }

    /** Wherever a fold stops, there is no base of it, and the next one uploads no text again. */
    @Test
    fun anInterruptedFoldStartsAgainWithTheTextsItUploaded() = slowTest {
        for (point in listOf(SyncHookPoint.BEFORE_BODY_UPLOAD, SyncHookPoint.BEFORE_SEGMENT_UPLOAD, SyncHookPoint.AFTER_SEGMENT_UPLOAD, SyncHookPoint.BEFORE_BASE_UPLOAD)) {
            val cloud = FakeCloudStorage()
            var stop = false
            val a = folder("a", cloud) { at, _ -> if (stop && at == point) { stop = false; throw SimulatedCrash() } }
            a.library(5)
            a.syncOk()
            val deltas = a.sendArticles(cloud, 3)
            stop = true
            a.fold()
            assertEquals(false, stop, "$point")
            assertEquals(1, cloud.of(TransportFileKind.BASE).size, "$point")
            a.restart()
            later()
            a.fold()
            assertEquals(2, cloud.of(TransportFileKind.BASE).size, "$point")
            assertEquals(cloud.bodies().distinct(), cloud.bodies(), "$point: no text twice")
            a.collect()
            assertEquals(emptyList(), deltas.filter { it in cloud.of(TransportFileKind.DELTA) }, "$point")
            val b = reader("b", cloud)
            b.syncOk()
            assertEquals((0 until 3).map { text(500 + it) }, (0 until 3).map { b.content("n$it") }, "$point")
        }
    }

    /** What two devices fold at once is folded into one by the next. */
    @Test
    fun basesFoldedAtOnceBecomeOne() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.library(5)
        a.syncOk()
        val b = folder("b", cloud)
        b.syncOk()
        val first = cloud.newestBase()
        a.sendArticles(cloud, 2)
        // b folds without seeing a's base.
        a.fold()
        val made = cloud.names().filter { TransportFileName.parse(it)?.kind == TransportFileKind.BASE && it != first }.associateWith { cloud.files.getValue(it) }
        made.keys.forEach(cloud.files::remove)
        b.fold()
        cloud.files += made
        assertEquals(3, cloud.of(TransportFileKind.BASE).size)
        a.sendArticles(cloud, 1, from = 2)
        a.fold()
        a.collect()
        assertTrue(made.keys.none { it in cloud.names() })
        val c = reader("c", cloud)
        c.syncOk()
        assertEquals((0 until 3).map { text(500 + it) }, (0 until 3).map { c.content("n$it") })
    }

    @Test
    fun aFoldTakesInALimitedAmountAtOnce() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.library(5)
        a.syncOk()
        val deltas = a.sendArticles(cloud, 9)
        val size = deltas.maxOf { checkNotNull(cloud.bytesOf(it.fileName)).size }
        a.foldLimits = FoldLimits(due = 1, input = 4L * size)
        val covered = mutableListOf<Int>()
        repeat(3) {
            a.fold()
            covered += cloud.query(cloud.newestBase(), "SELECT COUNT(*) FROM ks_covered").single().toInt()
        }
        assertTrue(covered[0] in 3..5 && covered[1] > covered[0] && covered[2] == 9, "$covered")
        a.collect()
        assertEquals(emptyList(), deltas.filter { it in cloud.of(TransportFileKind.DELTA) })
        val b = reader("b", cloud)
        b.syncOk()
        assertEquals((0 until 9).map { text(500 + it) }, (0 until 9).map { b.content("n$it") })
    }

    @Test
    fun aFoldIsDueByNumberOrSize() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.library(1)
        a.syncOk()
        val sizes = a.sendArticles(cloud, 3).sumOf { checkNotNull(cloud.bytesOf(it.fileName)).size.toLong() }
        a.foldLimits = FoldLimits(due = sizes + 1)
        a.fold()
        assertEquals(1, cloud.of(TransportFileKind.BASE).size)
        a.foldLimits = FoldLimits(due = sizes)
        a.fold()
        assertEquals(2, cloud.of(TransportFileKind.BASE).size)

        a.foldLimits = FoldLimits()
        repeat(KS_COMPACT_MIN_DELTAS) {
            assertEquals(2, cloud.of(TransportFileKind.BASE).size, "$it")
            folding = it > KS_COMPACT_MIN_DELTAS - 5
            a.exec("UPDATE articles SET is_read = ${it % 2}, read_at = ${now + it} WHERE id = 'a100'")
            later()
            a.syncOk()
        }
        a.fold()
        assertEquals(3, cloud.of(TransportFileKind.BASE).size)
    }

    /** The network turns metered while the fold uploads: it stops there, and a later one finishes. */
    @Test
    fun aFoldStopsOnceTheNetworkNoLongerAllowsIt() = slowTest {
        for (point in listOf(SyncHookPoint.AFTER_BODY_UPLOAD, SyncHookPoint.AFTER_SEGMENT_UPLOAD)) {
            val cloud = FakeCloudStorage()
            var turn = false
            val a = folder("a", cloud) { at, _ -> if (turn && at == point) folding = false }
            a.library(5)
            a.syncOk()
            a.sendArticles(cloud, 2)
            turn = true
            val written = cloud.written.size
            a.fold()
            assertEquals(1, cloud.of(TransportFileKind.BASE).size, "$point")
            assertEquals(if (point == SyncHookPoint.AFTER_BODY_UPLOAD) 1 else 2, cloud.written.size - written, "$point")
            turn = false
            a.fold()
            assertEquals(2, cloud.of(TransportFileKind.BASE).size, "$point")
        }
    }

    /** A fold of many files stops after the one going up, also between two of the same kind, and the next one completes it. */
    @Test
    fun aFoldStopsBetweenItsFilesOnceTheNetworkTurnsMetered() = slowTest {
        for (point in listOf(SyncHookPoint.AFTER_BODY_UPLOAD, SyncHookPoint.AFTER_SEGMENT_UPLOAD)) {
            val cloud = FakeCloudStorage()
            var stop = false
            val sent = mutableListOf<SyncHookPoint>()
            val a = folder("a", cloud) { at, _ ->
                if (at in setOf(SyncHookPoint.AFTER_BODY_UPLOAD, SyncHookPoint.AFTER_SEGMENT_UPLOAD)) sent += at
                if (stop && at == point) folding = false
            }
            a.library(5)
            a.syncOk()
            repeat(60) { a.exec(article("n$it", "f", content = text(500 + it))) }
            later()
            a.syncOk()
            a.sendLimits = SendLimits(packed = 60_000, unpacked = 100_000, inlineBody = 5_000)
            sent.clear()
            stop = true
            a.fold()
            assertEquals(1, sent.count { it == point }, "$point: nothing after the file being sent")
            assertEquals(1, cloud.of(TransportFileKind.BASE).size, "$point")
            stop = false
            sent.clear()
            a.fold()
            assertTrue(sent.count { it == point } > 2, "$point: the fold has more than one: $sent")
            assertEquals(2, cloud.of(TransportFileKind.BASE).size, "$point")
            val b = reader("b", cloud)
            b.syncOk()
            assertEquals((0 until 60).map { text(500 + it) }, (0 until 60).map { b.content("n$it") })
        }
    }

    /** Changes the contents of the body files [packs], and nothing a listing shows of them. */
    private fun FakeCloudStorage.damage(packs: Collection<BodyFileName>) = packs.forEach { pack ->
        files.computeIfPresent(pack.fileName) { _, f ->
            FakeCloudStorage.StoredFile(ByteArray(f.bytes.size) { 7 }, f.rev, f.visibleFromListing, f.modifiedAt, f.id)
        }
    }

    private fun FakeCloudStorage.unusableMarkers() = names().filter { BodyFileName.parseUnusableMarker(it) != null }.toSet()

    /**
     * A body file damaged without a change of size: the device that downloads it marks it, and one holding its texts puts
     * them into another at its next fold, so both that device and one joining later get them.
     */
    @Test
    fun aDamagedBodyFileIsMadeAnewByADeviceHoldingItsTexts() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.library(5)
        a.syncOk()
        val damaged = cloud.packs()
        cloud.damage(damaged)
        val b = reader("b", cloud)
        b.syncOk()
        assertEquals(null, b.content("a100"))
        assertEquals(damaged.map { it.unusableMarker }.toSet(), cloud.unusableMarkers())

        a.sendArticles(cloud, 1)
        a.fold()
        assertEquals(emptyList(), damaged.filter { it.fileName in cloud.query(cloud.newestBase(), "SELECT name FROM ks_body_file") })
        later()
        b.syncOk()
        val c = reader("c", cloud)
        c.syncOk()
        for (d in listOf(b, c)) assertEquals((0 until 5).map { text(it, 8_000) }, (0 until 5).map { d.content("a${it + 100}") }, d.label)
    }

    @Test
    fun aMarkerNamesItsBodyFileAndNoOtherNameIsOne() {
        val file = BodyFileName(1_700_000_000_000, 3, "0123456789abcdef".repeat(2))
        assertEquals(file, BodyFileName.parseUnusableMarker(file.unusableMarker))
        assertEquals(null, BodyFileName.parse(file.unusableMarker), "a marker is no body file")
        for (name in listOf(file.fileName, "x${file.unusableMarker}", "${file.unusableMarker}.gz")) assertEquals(null, BodyFileName.parseUnusableMarker(name), name)
    }

    /** The generation that replaces one with lost changes names no body file known to be damaged. */
    @Test
    fun aReplacedGenerationNamesNoDamagedBodyFile() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.library(5)
        a.syncOk()
        val damaged = cloud.packs()
        cloud.damage(damaged)
        reader("b", cloud).syncOk()
        assertEquals(damaged.map { it.unusableMarker }.toSet(), cloud.unusableMarkers())
        val g1 = generationOf(cloud)
        cloud.names().filter { TransportFileName.parseSegment(it) != null }.forEach(cloud.files::remove)
        var days = 0
        while (generationOf(cloud) == g1) {
            check(days++ < 10)
            now += MILLIS_PER_DAY
            a.syncOk()
        }
        val base = cloud.of(TransportFileKind.BASE).filter { it.generation != g1 }.map { it.fileName }.single()
        assertEquals(emptyList(), damaged.filter { it.fileName in cloud.query(base, "SELECT name FROM ks_body_file") })
        val c = reader("c", cloud)
        c.syncOk()
        assertEquals((0 until 5).map { text(it, 8_000) }, (0 until 5).map { c.content("a${it + 100}") })
    }

    /** With nobody left who has the texts, the marked file is given up: folded deltas and old bases go on being deleted. */
    @Test
    fun aDamagedBodyFileNobodyHasTheTextsOfStopsNoDeletion() = slowTest {
        val cloud = FakeCloudStorage()
        reader("a", cloud).also { it.library(5); it.syncOk() }
        val first = cloud.newestBase()
        cloud.damage(cloud.packs())
        val b = folder("b", cloud)
        b.syncOk()
        assertTrue(cloud.unusableMarkers().isNotEmpty())
        val deltas = b.sendArticles(cloud, 2)
        b.fold()
        b.collect()
        assertEquals(emptyList(), deltas.filter { it in cloud.of(TransportFileKind.DELTA) })
        assertTrue(first !in cloud.names())
        val c = reader("c", cloud)
        c.syncOk()
        assertEquals((0 until 2).map { text(500 + it) }, (0 until 2).map { c.content("n$it") })
    }

    /** While a delta may hold the only copy of a marked file's text, the base that names the file is no reason to delete it. */
    @Test
    fun aDeltaCarryingATextOfADamagedBodyFileStaysUntilTheTextIsInAnother() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.library(5)
        a.syncOk()
        val packs = cloud.packs().toSet()
        a.sendArticles(cloud, 2)
        a.fold()
        val damaged = cloud.packs() - packs
        cloud.damage(damaged)
        val b = folder("b", cloud)
        b.syncOk()
        assertEquals(damaged.map { it.unusableMarker }.toSet(), cloud.unusableMarkers())
        // Only b goes on, which never had the texts but finds them in the deltas.
        b.collect()
        val c = reader("c", cloud)
        c.syncOk()
        assertEquals((0 until 2).map { text(500 + it) }, (0 until 2).map { c.content("n$it") })
    }

    /** a has folded a delta into a base old enough to delete it for, and stopped; the body file its text went into is damaged. */
    private suspend fun TestScope.foldedThenDamaged(cloud: FakeCloudStorage): TransportFileName {
        val a = folder("a", cloud)
        a.library(5)
        a.syncOk()
        val packs = cloud.packs().toSet()
        val delta = a.sendArticles(cloud, 1).single()
        now += 2 * KS_DELTA_GRACE_MS
        a.fold()
        cloud.damage(cloud.packs() - packs)
        now += 2 * KS_DELTA_GRACE_MS
        assertTrue(delta in cloud.of(TransportFileKind.DELTA))
        return delta
    }

    private suspend fun TestScope.assertTextIsHad(cloud: FakeCloudStorage, message: String) {
        val c = reader("c", cloud)
        c.syncOk()
        assertEquals(text(500), c.content("n0"), message)
    }

    /** The sync that finds a body file damaged deletes nothing on the account of the base that names it, marker or not. */
    @Test
    fun theSyncThatFindsABodyFileDamagedKeepsTheDeltaWithItsText() = slowTest {
        for (case in listOf("marked", "marker refused", "two copies")) {
            val cloud = FakeCloudStorage()
            val delta = foldedThenDamaged(cloud)
            val b = folder("b", cloud)
            when (case) {
                "marker refused" -> b.cloudOverride = {
                    object : CloudStorage by cloud {
                        override suspend fun create(path: String, sourcePath: String, reserved: String?): Result<CloudFileMeta> =
                            if (path.endsWith("-unusable.json")) Result.Err(CloudStorageException("simulated")) else cloud.create(path, sourcePath, reserved)
                    }
                }
                "two copies" -> b.cloudOverride = {
                    object : CloudStorage by cloud {
                        override suspend fun list(prefix: String): Result<List<CloudFileEntry>> = when (val r = cloud.list(prefix)) {
                            is Result.Ok -> Result.Ok(r.value + r.value.filter { BodyFileName.parse(it.name) != null })
                            is Result.Err -> r
                        }
                    }
                }
            }
            b.fold()
            assertTrue(delta in cloud.of(TransportFileKind.DELTA), case)
            assertEquals(case == "marked", cloud.unusableMarkers().isNotEmpty(), case)
            b.collect()
            assertTrue(delta !in cloud.of(TransportFileKind.DELTA), "$case: once its text is in another file it goes")
            assertTextIsHad(cloud, case)
        }
    }

    /** The network forbids the fold for one moment, whichever that is: a delta not looked through for that is not deleted. */
    @Test
    fun aFoldForbiddenForAMomentLosesNoTextOfADamagedBodyFile() = slowTest {
        var asked = 0
        var at = 0
        do {
            val cloud = FakeCloudStorage()
            foldedThenDamaged(cloud)
            asked = 0
            var counting = false
            val b = device("b", cloud, compactionAllowed = { folding && !(counting && asked++ == at) }).also { it.sendLimits = LIMITS }
            b.syncOk()
            b.sendArticles(cloud, 1, from = 1)
            counting = true
            b.fold()
            counting = false
            b.collect()
            assertTextIsHad(cloud, "forbidden at question $at")
            at++
        } while (asked >= at)
        assertTrue(at > 5, "$at")
    }

    /** A delta the listing missed while the texts of a damaged file were looked for is looked through before it goes. */
    @Test
    fun aDeltaMissedWhileLookingForTheTextsOfADamagedBodyFileIsNotDeleted() = slowTest {
        val cloud = FakeCloudStorage()
        val delta = foldedThenDamaged(cloud)
        val b = folder("b", cloud)
        var hiding = true
        b.cloudOverride = { MissingListing(cloud) { hiding && it == delta.fileName } }
        b.syncOk()
        b.sendArticles(cloud, 1, from = 1)
        b.fold()
        assertTrue(b.state(SYNC_STATE_KS_LOST_BODY_FILES).orEmpty().isNotEmpty(), "looked for already")
        now += 2 * KS_DELTA_GRACE_MS
        hiding = false
        b.fold()
        assertTrue(delta in cloud.of(TransportFileKind.DELTA))
        b.collect()
        assertTrue(delta !in cloud.of(TransportFileKind.DELTA), "looked through by now")
        assertTextIsHad(cloud, "missed")
    }

    /**
     * A fold has moved a text out of a body file into another, which is then damaged. An older base, or a delta, alone still says
     * that the first holds it, so it stays until a device has read that and brought the text into use again.
     */
    @Test
    fun theLastFileThatNamesASoundCopyOfALostTextIsLookedThroughBeforeItGoes() = slowTest {
        for (case in listOf("a base", "a base listed late", "its body file listed late", "a delta", "of a newer build")) {
            val cloud = FakeCloudStorage()
            val a = folder("a", cloud)
            a.library(12, bytes = 300)
            a.exec("UPDATE articles SET deleted_at = 1 WHERE id = 'a111'")
            a.syncOk()
            val first = cloud.packs().single()
            // A delta that says where the text is, and does not carry it.
            a.exec("INSERT OR IGNORE INTO sync_outbox (tbl, pk, heavy) VALUES ('articles', 'a111', 1)")
            later()
            a.syncOk()
            val telling = cloud.of(TransportFileKind.DELTA).single().fileName
            assertEquals(listOf(first.fileName), cloud.query(telling, "SELECT pack FROM body_locations"))
            repeat(11) { a.edit("a${it + 100}", text(900 + it, 300), at = now) }
            later()
            a.syncOk()
            a.fold()
            var folds = 0
            while (first.fileName in cloud.query(cloud.newestBase(), "SELECT name FROM ks_body_file")) {
                check(folds++ < 5)
                a.exec("UPDATE articles SET is_read = 1 - is_read, read_at = $now")
                later()
                a.syncOk()
                a.fold()
            }
            val newest = cloud.newestBase()
            // What names the first file besides, the other deltas and bases, is gone.
            val bases = cloud.of(TransportFileKind.BASE).map { it.fileName }.filter { first.fileName in cloud.query(it, "SELECT name FROM ks_body_file") }
            assertTrue(bases.isNotEmpty())
            val older = if (case == "a delta") listOf(telling) else bases
            (bases + cloud.of(TransportFileKind.DELTA).map { it.fileName }).filter { it !in older }.forEach { cloud.files.remove(it) }
            val moved = cloud.packs().filter { it.pieces == 1 && it.fileName in cloud.query(newest, "SELECT name FROM ks_body_file") }.single()
            cloud.damage(listOf(moved))
            // Too old by then for a new base to rely on.
            val newer = cloud.plantBodies(2, storedBody(text(11, 300)) to null, version = BodyFileSchema.VERSION + 1)
            if (case != "of a newer build") cloud.files.remove(newer.fileName)

            // b never had the text, since its article is hidden, and learns of the damage from another device's marker.
            val b = folder("b", cloud)
            var hiding = true
            b.cloudOverride = { MissingListing(cloud) { hiding && (case == "a base listed late" && it in older || case == "its body file listed late" && it == first.fileName) } }
            now += KS_BODY_FILE_REUSE_MS + MILLIS_PER_DAY
            cloud.files[moved.unusableMarker] = FakeCloudStorage.StoredFile("{}".encodeToByteArray(), "marker", 0L, now)
            b.syncOk()
            assertEquals(null, b.content("a111"))
            if (case == "of a newer build") {
                cloud.files.remove(first.fileName)
                b.exec("INSERT OR IGNORE INTO ks_body_location (hash, seq, count, pack) VALUES ('${storedBody(text(11, 300)).hash}', 0, 1, '${newer.fileName}')")
            }
            b.sendArticles(cloud, 1)
            b.fold()
            hiding = false
            b.collect()
            b.collect()
            if (case == "of a newer build") {
                assertTrue(older.any { it in cloud.names() }, "an updated device can still find the text")
                continue
            }
            assertEquals(emptyList(), older.filter { it in cloud.names() }, "$case: looked through, they go")
            b.exec("UPDATE articles SET is_starred = 1, starred_at = $now WHERE id = 'a111'")
            later()
            b.syncOk()
            val c = reader("c", cloud)
            c.syncOk()
            assertEquals(text(11, 300), c.content("a111"), case)
        }
    }

    /** A delta written before every device knew of the damage may have been folded by one relying on the damaged file. */
    @Test
    fun aDeltaFoldedByADeviceUnawareOfTheDamageIsLookedThroughBeforeItGoes() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.db.insertFeed("f", now = 1)
        a.syncOk()
        val d = reader("d", cloud)
        d.syncOk()
        val shownToD = cloud.names().toSet()
        val had = text(0)
        a.exec(article("a100", "f", content = had))
        later()
        a.syncOk()
        a.fold()
        cloud.of(TransportFileKind.DELTA).forEach { cloud.files.remove(it.fileName) }
        cloud.damage(cloud.packs())
        // b does not have the text, marks the file and gives the text up.
        val b = folder("b", cloud)
        b.syncOk()
        b.sendArticles(cloud, 1)
        b.fold()
        assertTrue(b.state(SYNC_STATE_KS_LOST_BODY_FILES).orEmpty().isNotEmpty())
        val marked = cloud.unusableMarkers()
        // d fetched the article from its feed as well, and sends the text itself: its listing does not show the base with the article yet.
        val before = cloud.of(TransportFileKind.DELTA).toSet()
        d.cloudOverride = { MissingListing(cloud) { it !in shownToD } }
        d.exec(article("a100", "f", content = had))
        later()
        d.syncOk()
        assertEquals(1, (cloud.of(TransportFileKind.DELTA) - before).size)
        // a, not shown the marker yet, folds that as a text the file holds.
        a.cloudOverride = {
            object : CloudStorage by cloud {
                override suspend fun list(prefix: String): Result<List<CloudFileEntry>> = when (val r = cloud.list(prefix)) {
                    is Result.Ok -> Result.Ok(r.value.filter { it.name !in marked })
                    is Result.Err -> r
                }
            }
        }
        a.fold()
        repeat(3) { b.collect() }
        val c = reader("c", cloud)
        c.syncOk()
        assertEquals(had, c.content("a100"))
    }

    /** A marker goes a month after its body file, and never before it. */
    @Test
    fun theMarkerOfADamagedBodyFileGoesAfterTheFile() = slowTest {
        val cloud = FakeCloudStorage()
        val a = folder("a", cloud)
        a.library(5)
        a.syncOk()
        val damaged = cloud.packs()
        cloud.damage(damaged)
        reader("b", cloud).syncOk()
        a.sendArticles(cloud, 1)
        a.fold()
        var weeks = 0
        while (cloud.unusableMarkers().isNotEmpty()) {
            check(weeks++ < 40)
            val there = cloud.packs().filter { it in damaged }
            assertTrue(cloud.unusableMarkers().containsAll(there.map { it.unusableMarker }), "a file outlives its marker")
            now += 6 * MILLIS_PER_DAY
            a.exec("INSERT INTO global_settings (key, value, updated_at) VALUES ('w$now', 'v', $now)")
            a.fold()
        }
        assertEquals(emptyList(), cloud.packs().filter { it in damaged })
    }

    /** [inner] with the files [names] listed but not to be downloaded. */
    private class Unreachable(private val inner: CloudStorage, private val names: List<String>) : CloudStorage by inner {
        override suspend fun download(path: String, destPath: String): Result<CloudFileMeta> =
            if (path.removePrefix("/") in names) Result.Err(CloudStorageException("offline")) else inner.download(path, destPath)

        override suspend fun downloadListed(entry: CloudFileEntry, destPath: String, onFound: suspend (rev: String) -> Unit): Result<CloudFileMeta> =
            if (entry.name in names) Result.Err(CloudStorageException("offline")) else inner.downloadListed(entry, destPath, onFound)
    }

    private companion object {
        val LIMITS = SendLimits(packed = 150_000, unpacked = 240_000, inlineBody = 5_000)
    }
}
