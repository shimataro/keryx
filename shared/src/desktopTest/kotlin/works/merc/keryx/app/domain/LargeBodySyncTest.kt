package works.merc.keryx.app.domain

import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.CursorWindowConnection
import works.merc.keryx.app.CursorWindowDriver
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.domain.TransportFixtures.article
import works.merc.keryx.app.fileDb
import works.merc.keryx.app.insertFeed
import works.merc.keryx.app.platform.BaseExporter
import works.merc.keryx.app.platform.BodyFiles
import works.merc.keryx.app.platform.NeededBody
import works.merc.keryx.app.platform.StoredBody
import works.merc.keryx.app.platform.TransportConnections
import works.merc.keryx.app.platform.TransportOpenMode
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Bodies too large for one row of Android's `CursorWindow`, on every path that reads them to send them. */
internal class LargeBodySyncTest {
    private val tempDir = Files.createTempDirectory("keryx-large-bodies").toFile()
    private val live = fileDb().also { (_, _, db) -> db.insertFeed("f", now = 1) }
    private val driver = CursorWindowDriver(live.second)
    private val cloud = FakeCloudStorage()
    private val limits = SendLimits()

    @AfterTest
    fun tearDown() {
        driver.close()
        live.first.delete()
        tempDir.deleteRecursively()
    }

    private fun text(seed: Int, bytes: Int): String = Random(seed).let { r -> String(CharArray(bytes) { 'a' + r.nextInt(26) }) }

    private fun insert(id: String, text: String) {
        live.second.execute(null, article(id, "f", content = ""), 0)
        edit(id, text)
    }

    // Bound, since a statement is limited to 1 MB.
    private fun edit(id: String, text: String, name: String = storedBody(text).hash) {
        live.second.execute(null, "UPDATE articles SET content = ?, body_hash = ?, held_body_hash = ? WHERE id = ?", 4) {
            bindString(0, text)
            bindString(1, name)
            bindString(2, name)
            bindString(3, id)
        }
    }

    private fun needed(id: String, text: String) = storedBody(text).let { NeededBody(id, it.hash, it.bytes.size.toLong()) }

    private suspend fun upload(vararg bodies: NeededBody) {
        val uploader = BodyUploader(KeryxDatabase(driver), driver, tempDir.absolutePath, Clock { 5L })
        assertIs<Result.Ok<*>>(uploader.upload(cloud, bodies.toList(), emptySet(), limits, SendGate(DeferralStage.FULL_SEND) { true }))
    }

    /** The bodies whole in the body files of the cloud, by hash. */
    private fun uploaded(): Map<String, StoredBody> {
        val pieces = cloud.names().filter { BodyFileName.parse(it) != null }.flatMap { name ->
            val plain = SyncFiles.gunzip(checkNotNull(cloud.bytesOf(name)))
            try {
                BodyFiles.pieces(plain.absolutePath).map { it to BodyFiles.readPiece(plain.absolutePath, it) }
            } finally {
                plain.delete()
            }
        }.toMap()
        return pieces.keys.groupBy { it.hash }.mapNotNull { (_, of) -> BodyFiles.assemble(of.sortedBy { it.seq }) { pieces[it] } }.associateBy { it.hash }
    }

    @Test
    fun bodiesOfAnySizeAreReadIntoBodyFiles() = runTest {
        val texts = listOf(20, 600_000, 1_572_864, 3 * 1024 * 1024 + 7).mapIndexed { i, size -> text(i, size) }
        texts.forEachIndexed { i, text -> insert("a$i", text) }
        upload(*texts.mapIndexed { i, text -> needed("a$i", text) }.toTypedArray())
        val there = uploaded()
        for (text in texts) assertTrue(there.getValue(storedBody(text).hash).matches)
    }

    /**
     * An edit between two reads of one body: the mix read never goes out, and an article that holds what it names is not
     * made to name anything else — also when the edit has been taken back by then, so that nothing shows it.
     */
    @Test
    fun aBodyEditedWhileItIsReadIsNeverSentMixedNorRenamed() = runTest {
        val old = text(1, 2_000_000)
        val new = text(2, 2_000_000)
        insert("a", old)
        for (takenBack in listOf(false, true)) {
            var reads = 0
            driver.beforeQuery = { sql ->
                if ("substr(" in sql) when (++reads) {
                    2 -> edit("a", new)
                    3 -> if (takenBack) edit("a", old)
                }
            }
            if (takenBack) edit("a", old)
            upload(needed("a", old))
            assertTrue(reads > 3)
            assertTrue(uploaded().values.all { it.matches })
            val held = storedBody(if (takenBack) old else new).hash
            assertEquals(held to held, live.third.articlesQueries.getById("a").executeAsOne().let { it.body_hash to it.held_body_hash })
            assertEquals(if (takenBack) setOf(held) else emptySet(), uploaded().keys)
        }
    }

    /** A large text that is not the one its name says goes under its own name from then on. */
    @Test
    fun aLargeBodyThatIsNotWhatItsNameSaysIsRenamed() = runTest {
        val wrong = storedBody("something else")
        insert("a", "")
        edit("a", text(1, 3_000_000), name = wrong.hash)
        upload(NeededBody("a", wrong.hash, 3_000_000))
        assertEquals(emptySet(), cloud.names())
        assertEquals(storedBody(text(1, 3_000_000)).hash, live.third.articlesQueries.getById("a").executeAsOne().held_body_hash)
    }

    /** The texts a fold and a first base keep beside, and those a delta carries. */
    @Test
    fun bodiesOfAnySizeAreReadFromTransportFiles() {
        val bodies = listOf(0, 20, 300_000, 1_572_864, 3 * 1024 * 1024 + 7).mapIndexed { i, size -> storedBody(text(i, size)) }
        val file = TransportFixtures.transportFile(
            TransportFixtures.deltaName(TransportFixtures.DEV_A, 1), TransportFixtures.feed("f"),
            *(bodies.indices.map { "a$it" } + "again").map { article(it, "f", content = "") }.toTypedArray(),
        )
        TransportFixtures.connect(file).use { c ->
            c.prepareStatement("UPDATE articles SET content = ?, body_hash = ? WHERE id = ?").use { st ->
                for ((id, body) in bodies.mapIndexed { i, body -> "a$i" to body } + ("again" to bodies[1])) {
                    st.setString(1, body.bytes.decodeToString()); st.setString(2, body.hash); st.setString(3, id); st.execute()
                }
            }
        }
        val hashes = bodies.map { it.hash }
        fun check(read: (CursorWindowConnection) -> List<StoredBody>) {
            val found = TransportConnections.open(file.absolutePath, TransportOpenMode.READ_ONLY).use { read(CursorWindowConnection(it)) }
            assertEquals(hashes.sorted(), found.map { it.hash }.sorted())
            assertTrue(found.all { it.matches })
        }
        check { BaseExporter.carriedBodies(it, hashes) }
        BaseExporter.snapshotOfFold(file.absolutePath, emptyList())
        check { BaseExporter.readLeftovers(it, hashes) }
    }
}
