package works.merc.keryx.app.domain

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.CloudDataTooLargeException
import works.merc.keryx.app.core.KS_BODY_FILE_REUSE_MS
import works.merc.keryx.app.core.KS_DELTA_GRACE_MS
import works.merc.keryx.app.core.KS_STALE_GENERATION_GRACE_MS
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SYNC_POINTER_PATH
import works.merc.keryx.app.domain.TransportFixtures.article
import works.merc.keryx.app.insertFeed
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A new generation's first base: body files, then segments, then the directory naming them, then the pointer. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class FirstBaseSyncTest : StaleCloudFilesSyncTestBase() {

    private fun TestScope.plainDevice(
        label: String,
        cloud: FakeCloudStorage,
        limits: SendLimits = LIMITS,
        folds: Boolean = false,
        hook: suspend (SyncHookPoint, String) -> Unit = { _, _ -> },
    ) = device(label, cloud, compactionAllowed = { folds }, hook = hook).also { it.sendLimits = limits }

    private fun text(seed: Int, bytes: Int): String = Random(seed).let { r -> String(CharArray(bytes) { 'a' + r.nextInt(26) }) }

    private fun SyncDevice.exec(sql: String) = driver.execute(null, sql, 0)
    private fun SyncDevice.content(id: String) = db.articlesQueries.getById(id).executeAsOneOrNull()?.content
    private fun SyncDevice.edit(id: String, text: String, at: Long) = storedBody(text).let {
        exec("UPDATE articles SET content = '$text', body_hash = '${it.hash}', held_body_hash = '${it.hash}', body_updated_at = $at WHERE id = '$id'")
    }
    private fun SyncDevice.library(articles: Int, bytes: Int = 8_000) {
        db.insertFeed("f", now = 1)
        repeat(articles) { exec(article("a${it + 100}", "f", content = text(it, bytes))) }
    }
    private fun FakeCloudStorage.packs() = names().mapNotNull(BodyFileName::parse)
    private fun FakeCloudStorage.segments(generation: String = generationOf(this)) =
        names().mapNotNull(TransportFileName::parseSegment).filter { it.generation == generation }
    private fun FakeCloudStorage.bases(generation: String = generationOf(this)) =
        transportNames().filter { it.kind == TransportFileKind.BASE && it.generation == generation }
    private fun FakeCloudStorage.query(name: String, sql: String) = SyncFiles.query(checkNotNull(bytesOf(name)), sql).map { it.joinToString("|") }
    private fun FakeCloudStorage.bodiesIn(packs: Collection<BodyFileName>) = packs.flatMap { query(it.fileName, "SELECT hash, seq FROM bodies") }

    private fun unpackedSize(packed: ByteArray): Long = SyncFiles.gunzip(packed).let { plain -> plain.length().also { plain.delete() } }

    private fun later() { now += 60_000 }

    @Test
    fun theDirectoryComesLastAndNamesEverySegment() = runTest {
        val cloud = FakeCloudStorage()
        val a = plainDevice("a", cloud)
        a.library(60)
        a.syncOk()
        val base = cloud.bases().single()
        val segments = cloud.segments()
        assertTrue(segments.isNotEmpty() && cloud.packs().size in 3..12, "${segments.size} segments, ${cloud.packs().size} body files")
        val kinds = cloud.written.map {
            when {
                BodyFileName.parse(it) != null -> 0
                TransportFileName.parseSegment(it) != null -> 1
                it == base.fileName -> 2
                else -> 3
            }
        }.filter { it < 3 }
        assertEquals(kinds.sorted(), kinds, "bodies, segments, directory")
        assertTrue(cloud.written.indexOf(base.fileName) < cloud.written.indexOf(SYNC_POINTER_PATH.removePrefix("/")), "${cloud.written}")
        assertEquals(listOf("0"), cloud.query(base.fileName, "SELECT COUNT(*) FROM articles"))
        assertEquals(
            segments.map { "${it.fileName}|${checkNotNull(cloud.bytesOf(it.fileName)).size}" }.sorted(),
            cloud.query(base.fileName, "SELECT name, size FROM ks_part ORDER BY name"),
        )
        assertEquals(listOf("60"), cloud.query(base.fileName, "SELECT SUM(rows) FROM ks_part"))
        for (name in cloud.packs().map { it.fileName } + segments.map { it.fileName }) {
            val packed = checkNotNull(cloud.bytesOf(name))
            assertTrue(packed.size <= LIMITS.packed && unpackedSize(packed) <= LIMITS.unpacked, "$name: ${packed.size}")
        }
        assertTrue(a.outbox().isEmpty())

        val b = plainDevice("b", cloud)
        b.syncOk()
        assertEquals((0 until 60).map { text(it, 8_000) }, (0 until 60).map { b.content("a${it + 100}") })
        val names = cloud.names()
        later()
        a.syncOk()
        b.syncOk()
        assertEquals(names, cloud.names(), "nothing more to send")
    }

    @Test
    fun rowsAloneBeyondOneFileGoIntoSeveralSegments() = runTest {
        val cloud = FakeCloudStorage()
        val a = plainDevice("a", cloud)
        a.library(1_500, bytes = 20)
        a.syncOk()
        val segments = cloud.segments()
        assertTrue(segments.size > 2, "${segments.size}")
        segments.forEach { assertTrue(unpackedSize(checkNotNull(cloud.bytesOf(it.fileName))) <= LIMITS.unpacked) }
        assertEquals(1_500, segments.flatMap { cloud.query(it.fileName, "SELECT id FROM articles") }.distinct().size)
        val b = plainDevice("b", cloud)
        b.syncOk()
        assertEquals((0 until 1_500).map { text(it, 20) }, (0 until 1_500).map { b.content("a${it + 100}") })
    }

    /** A base naming a segment no device takes would keep every device from joining, so the send fails before it. */
    @Test
    fun aSegmentLargerThanADeviceAcceptsIsNotUploaded() = runTest {
        val cloud = FakeCloudStorage()
        val a = plainDevice("a", cloud)
        a.db.insertFeed("f", now = 1)
        a.exec(article("large", "f", title = text(1, 700_000)))
        a.repo.maxSegmentBytes = 400_000
        assertIs<CloudDataTooLargeException>(assertIs<Result.Err>(a.repo.sync()).exception)
        assertEquals(emptyList(), cloud.names().mapNotNull(TransportFileName::parseSegment))
        assertEquals(emptyList(), cloud.transportNames())

        a.repo.maxSegmentBytes = Long.MAX_VALUE
        later()
        a.syncOk()
        assertEquals(1, cloud.segments().size)
    }

    @Test
    fun anEmptyLibraryIsADirectoryAlone() = runTest {
        val cloud = FakeCloudStorage()
        plainDevice("a", cloud).syncOk()
        assertEquals(1, cloud.bases().size)
        assertEquals(emptyList(), cloud.segments())
        assertEquals(emptyList(), cloud.packs())
    }

    @Test
    fun aBodyLargerThanAFileIsCutUp() = runTest {
        val cloud = FakeCloudStorage()
        val a = plainDevice("a", cloud)
        a.db.insertFeed("f", now = 1)
        a.exec(article("large", "f", content = text(1, 700_000)))
        a.syncOk()
        assertTrue(cloud.packs().size >= 2)
        val b = plainDevice("b", cloud)
        b.syncOk()
        assertEquals(text(1, 700_000), b.content("large"))
    }

    /** Wherever it stops, the next sync makes a new generation, and uploads only the bodies not in the cloud yet. */
    @Test
    fun aFirstSendStoppedAnywhereKeepsTheBodyFilesItHasSent() = runTest {
        for (stopAt in STOPS) {
            val cloud = FakeCloudStorage()
            var stop = 2
            val a = plainDevice("a", cloud) { point, _ -> if (point == stopAt && --stop == 0) throw SimulatedCrash() }
            if (stopAt !in REPEATED) stop = 1
            a.library(60)
            assertFailsWith<SimulatedCrash>("$stopAt") { a.repo.sync() }
            a.restart()
            later()
            a.syncOk()
            val bodies = cloud.bodiesIn(cloud.packs())
            // What a file holds is on record only once it is known to be there.
            val again = bodies.size - bodies.distinct().size
            assertTrue(if (stopAt == SyncHookPoint.AFTER_BODY_UPLOAD) again in 1..20 else again == 0, "$stopAt: $again bodies were sent twice")
            val b = plainDevice("b", cloud)
            b.syncOk()
            assertEquals((0 until 60).map { text(it, 8_000) }, (0 until 60).map { b.content("a${it + 100}") }, "$stopAt")
        }
    }

    /** What changes while the bodies are uploaded is named by the rows, so its body goes up before them too. */
    @Test
    fun aBodyChangedDuringTheUploadIsInTheCloudBeforeTheRowNamingIt() = runTest {
        for (editAt in listOf(SyncHookPoint.AFTER_BODY_UPLOAD, SyncHookPoint.BEFORE_SEGMENT_UPLOAD)) {
            val cloud = FakeCloudStorage()
            var edits = 0
            lateinit var a: SyncDevice
            a = plainDevice("a", cloud) { point, _ -> if (point == editAt && edits < 3) a.edit("a159", "edit ${edits++}", at = 900L + edits) }
            a.library(60)
            a.syncOk()
            val stored = cloud.bodiesIn(cloud.packs()).map { it.substringBefore('|') }.toSet()
            val named = cloud.segments().flatMap { cloud.query(it.fileName, "SELECT body_hash FROM articles") }
            assertEquals(emptyList(), named.filter { it !in stored }, "$editAt")
            later()
            a.syncOk()
            val b = plainDevice("b", cloud)
            b.syncOk()
            assertEquals("edit ${edits - 1}", b.content("a159"), "$editAt")
        }
    }

    /** A reset sends the bodies the device holds anew, in case a body file is what is broken, and points at the others. */
    @Test
    fun aResetSendsWhatItHoldsAnewAndNamesThePlacesOfWhatItDoesNot() = runTest {
        val cloud = FakeCloudStorage()
        val a = plainDevice("a", cloud)
        a.library(12)
        a.exec("UPDATE articles SET deleted_at = 5, deleted_updated_at = 5 WHERE id = 'a100'")
        a.syncOk()
        val old = cloud.packs().toSet()
        val b = plainDevice("b", cloud)
        b.syncOk()
        // As a device whose fetch left it out: here it came along with the visible ones in its file.
        b.exec("UPDATE articles SET content = NULL, held_body_hash = NULL WHERE id = 'a100'")
        later()
        assertIs<Result.Ok<Unit>>(b.repo.resetCloudData())
        val fresh = cloud.packs() - old
        assertEquals(11, cloud.bodiesIn(fresh).size)
        val hidden = storedBody(text(0, 8_000)).hash
        val places = cloud.segments().flatMap { cloud.query(it.fileName, "SELECT hash, pack FROM body_locations") }
        assertEquals(old.map { it.fileName }.filter { cloud.query(it, "SELECT hash FROM bodies").contains(hidden) }, places.filter { it.startsWith(hidden) }.map { it.substringAfter('|') })
        assertTrue(places.filterNot { it.startsWith(hidden) }.all { place -> fresh.any { it.fileName == place.substringAfter('|') } })

        val c = plainDevice("c", cloud)
        c.syncOk()
        c.exec("UPDATE articles SET is_starred = 1, starred_at = 9 WHERE id = 'a100'")
        later()
        c.syncOk()
        assertEquals(text(0, 8_000), c.content("a100"))
    }

    @Test
    fun aResetTriedAgainKeepsTheBodyFilesOfTheFirstTry() = runTest {
        val cloud = FakeCloudStorage()
        var stop = 0
        val a = plainDevice("a", cloud) { point, _ -> if (point == SyncHookPoint.BEFORE_SEGMENT_UPLOAD && --stop == 0) throw SimulatedCrash() }
        a.library(30)
        a.syncOk()
        val old = cloud.packs().toSet()
        later()
        stop = 1
        assertFailsWith<SimulatedCrash> { a.repo.resetCloudData() }
        val first = cloud.packs() - old
        assertEquals(30, cloud.bodiesIn(first).size)
        a.restart()
        later()
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        assertEquals(first.toSet(), cloud.packs().toSet() - old)
        // A reset after one that succeeded starts over.
        later()
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        assertEquals(60, cloud.bodiesIn(cloud.packs() - old).size)
    }

    /** A body file old enough to be deleted before the new base protects it is not relied on. */
    @Test
    fun anOldBodyFileIsNotReliedOnByANewGeneration() = runTest {
        for ((age, again) in listOf(KS_BODY_FILE_REUSE_MS - 60_000 to false, KS_BODY_FILE_REUSE_MS + 60_000 to true)) {
            val cloud = FakeCloudStorage()
            val a = plainDevice("a", cloud)
            a.library(5)
            a.syncOk()
            val old = cloud.packs().toSet()
            cloud.files.remove(SYNC_POINTER_PATH.removePrefix("/"))
            now += age
            a.syncOk()
            assertEquals(if (again) 5 else 0, cloud.bodiesIn(cloud.packs() - old).size, "$age")
        }
    }

    /** A fold takes the segments over by name, neither downloading nor uploading them. */
    @Test
    fun aFoldNamesTheSegmentsOfTheBaseItFolds() = runTest {
        val cloud = FakeCloudStorage()
        val a = plainDevice("a", cloud, folds = true)
        a.library(40)
        a.syncOk()
        val segments = cloud.segments()
        val first = cloud.bases().single()
        repeat(12) {
            later()
            a.exec(article("n$it", "f", content = text(500 + it, 3_000)))
            a.syncOk()
        }
        assertEquals(segments, cloud.segments())
        val folded = (cloud.bases() - first).maxBy { it.number }
        assertEquals(segments.map { it.fileName }.sorted(), cloud.query(folded.fileName, "SELECT name FROM ks_part ORDER BY name"))
        now += 2 * KS_DELTA_GRACE_MS
        a.syncOk()
        assertTrue(first !in cloud.bases(), "the folded base goes")
        val b = plainDevice("b", cloud)
        b.syncOk()
        assertEquals((0 until 40).map { text(it, 8_000) }, (0 until 40).map { b.content("a${it + 100}") })
        assertEquals((0 until 12).map { text(500 + it, 3_000) }, (0 until 12).map { b.content("n$it") })
    }

    /** The base is only its segments' directory: what counts for folding is all of it. */
    @Test
    fun aSmallChangeToALargeLibraryIsNotFolded() = runTest {
        val cloud = FakeCloudStorage()
        val a = plainDevice("a", cloud, folds = true)
        a.library(1_500, bytes = 20)
        a.syncOk()
        repeat(3) {
            later()
            a.exec("UPDATE articles SET is_read = 1, read_at = 5 WHERE id = 'a${it + 100}'")
            a.syncOk()
        }
        assertEquals(1, cloud.bases().size)
    }

    /** A device that was away receives the base another one folded, without the segments it wrote itself. */
    @Test
    fun aDeviceDoesNotDownloadItsOwnSegments() = runTest {
        val cloud = FakeCloudStorage()
        val a = plainDevice("a", cloud)
        a.library(40)
        a.syncOk()
        val b = plainDevice("b", cloud, folds = true)
        b.syncOk()
        repeat(4) { round ->
            repeat(12) { b.exec(article("n$round-$it", "f", content = text(500 + round * 20 + it, 3_000))) }
            now += KS_DELTA_GRACE_MS + 60_000
            b.syncOk()
        }
        val downloaded = mutableListOf<String>()
        cloud.downloadHook = { downloaded += it }
        a.syncOk()
        assertTrue(downloaded.any { TransportFileName.parse(it)?.kind == TransportFileKind.BASE }, "${downloaded}")
        assertEquals(emptyList(), downloaded.filter { TransportFileName.parseSegment(it) != null })
        assertEquals(text(500, 3_000), a.content("n0-0"))
    }

    /** A base a segment is missing from does not hold what it names, so nothing is deleted on its account. */
    @Test
    fun aBaseLackingASegmentIsNoReasonToDeleteAnything() = runTest {
        for (missing in listOf(false, true)) {
            val cloud = FakeCloudStorage()
            var folding = false
            val a = device("a", cloud, compactionAllowed = { folding }).also { it.sendLimits = LIMITS }
            a.library(40)
            a.syncOk()
            val first = cloud.bases().single()
            repeat(3) {
                later()
                a.exec(article("n$it", "f", content = text(500 + it, 3_000)))
                a.syncOk()
            }
            val deltas = cloud.transportNames().filter { it.kind == TransportFileKind.DELTA }
            now += 2 * KS_DELTA_GRACE_MS
            repeat(20) { a.exec(article("m$it", "f", content = text(600 + it, 3_000))) }
            folding = true
            a.syncOk()
            assertEquals(2, cloud.bases().size)
            if (missing) cloud.files.remove(cloud.segments().first().fileName)
            now += 2 * KS_DELTA_GRACE_MS
            a.syncOk()
            val left = cloud.transportNames()
            assertEquals(missing, first in left, "missing: $missing")
            assertEquals(if (missing) deltas else emptyList(), deltas.filter { it in left }, "missing: $missing")

            // Nor does a fold build on it: what it makes is whole.
            repeat(20) { a.exec(article("o$it", "f", content = text(700 + it, 3_000))) }
            later()
            a.syncOk()
            val newest = cloud.bases().maxBy { it.number }
            val named = cloud.query(newest.fileName, "SELECT name FROM ks_part")
            assertTrue(cloud.names().containsAll(named), "missing: $missing")
            assertEquals(missing, named.isEmpty())
        }
    }

    /** The segments a reset left behind go with their generation, and so do those of one that never got a directory. */
    @Test
    fun theSegmentsOfAGenerationLeftBehindAreDeletedWithIt() = runTest {
        val cloud = FakeCloudStorage()
        var stop = false
        val a = plainDevice("a", cloud, folds = true) { point, _ -> if (stop && point == SyncHookPoint.BEFORE_SEND_RECORD) { stop = false; throw SimulatedCrash() } }
        a.library(20)
        a.syncOk()
        val replaced = generationOf(cloud)
        later()
        stop = true
        assertFailsWith<SimulatedCrash> { a.repo.resetCloudData() }
        val unfinished = cloud.names().mapNotNull(TransportFileName::parseSegment).map { it.generation }.single { it != replaced }
        a.restart()
        later()
        a.syncOk()
        later()
        assertIs<Result.Ok<Unit>>(a.repo.resetCloudData())
        repeat(4) {
            now += KS_STALE_GENERATION_GRACE_MS + 60_000
            a.syncOk()
        }
        assertEquals(emptyList(), cloud.segments(replaced), "replaced")
        assertEquals(emptyList(), cloud.segments(unfinished), "unfinished")
        assertTrue(cloud.segments().isNotEmpty())
        val b = plainDevice("b", cloud)
        b.syncOk()
        assertEquals((0 until 20).map { text(it, 8_000) }, (0 until 20).map { b.content("a${it + 100}") })
    }

    private companion object {
        val LIMITS = SendLimits(packed = 100_000, unpacked = 200_000)
        val REPEATED = setOf(SyncHookPoint.BEFORE_BODY_UPLOAD, SyncHookPoint.AFTER_BODY_UPLOAD)
        val STOPS = listOf(
            SyncHookPoint.BEFORE_BODY_UPLOAD, SyncHookPoint.AFTER_BODY_UPLOAD, SyncHookPoint.BEFORE_SEGMENT_UPLOAD,
            SyncHookPoint.AFTER_SEGMENT_UPLOAD, SyncHookPoint.BEFORE_SEND_RECORD, SyncHookPoint.BEFORE_SEND_UPLOAD,
            SyncHookPoint.AFTER_SEND_UPLOAD, SyncHookPoint.AFTER_SEND_COMMIT,
        )
    }
}
