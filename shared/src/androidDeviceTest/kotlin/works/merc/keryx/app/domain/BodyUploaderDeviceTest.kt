package works.merc.keryx.app.domain

import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.TransportFixture
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.createSchemaDbFile
import works.merc.keryx.app.data.cloud.CloudFileEntry
import works.merc.keryx.app.data.cloud.CloudFileMeta
import works.merc.keryx.app.data.cloud.CloudStorage
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.deleteDbFiles
import works.merc.keryx.app.platform.BodyFiles
import works.merc.keryx.app.platform.BodyPiece
import works.merc.keryx.app.platform.Gzip
import works.merc.keryx.app.platform.NeededBody
import works.merc.keryx.app.platform.TransportConnections
import works.merc.keryx.app.platform.TransportOpenMode
import works.merc.keryx.app.testContext
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** [BodyUploader] reading bodies larger than Android's `CursorWindow` from the app's own database. */
class BodyUploaderDeviceTest {

    /** Keeps what is created in it; the uploader asks for nothing else. */
    private class CreatedFiles(private val dir: File) : CloudStorage {
        val files = mutableListOf<File>()

        override suspend fun create(path: String, sourcePath: String, reserved: String?): Result<CloudFileMeta> {
            files += File(sourcePath).copyTo(File(dir, "cloud${files.size}"))
            return Result.Ok(CloudFileMeta(rev = "1"))
        }

        override suspend fun authenticate() = error("unused")
        override suspend fun download(path: String, destPath: String) = error("unused")
        override suspend fun upload(path: String, sourcePath: String, expectedRev: String?) = error("unused")
        override suspend fun delete(path: String) = error("unused")
        override suspend fun rename(from: String, to: String, rev: String) = error("unused")
        override suspend fun metadata(path: String): Result<CloudFileMeta?> = Result.Ok(null)
        override suspend fun list(prefix: String) = Result.Ok(emptyList<CloudFileEntry>())
        override suspend fun serverNow() = Result.Ok(null)
    }

    @Test
    fun bodiesOfAnySizeAreReadIntoBodyFiles() = runTest {
        val file = createSchemaDbFile()
        val dir = File(testContext().cacheDir, file.name).also { it.mkdirs() }
        val driver = AndroidSqliteDriver(KeryxDatabase.Schema, testContext(), file.name, RequerySQLiteOpenHelperFactory())
        try {
            val bodies = TransportFixture.bodies
            driver.execute(null, TransportFixture.FEED_ROW, 0)
            // Not through the driver, which would keep the statements, and so the texts, in memory.
            TransportConnections.open(file.absolutePath, TransportOpenMode.READ_WRITE).use { connection ->
                bodies.forEachIndexed { i, body -> TransportFixture.articleRows("a$i", body).forEach(connection::exec) }
            }
            val cloud = CreatedFiles(dir)
            val uploader = BodyUploader(KeryxDatabase(driver), driver, dir.absolutePath, { 5L })
            val needed = bodies.mapIndexed { i, body -> NeededBody("a$i", body.hash, body.size.toLong()) }
            assertIs<Result.Ok<*>>(uploader.upload(cloud, needed, emptySet(), SendLimits(), SendGate(DeferralStage.FULL_SEND) { true }))

            // Which unpacked file each piece is in, so that the bodies are put together one at a time.
            val fileOf = mutableMapOf<BodyPiece, String>()
            cloud.files.forEachIndexed { i, uploaded ->
                val plain = File(dir, "plain$i").absolutePath
                Gzip.decompressFile(uploaded.absolutePath, plain, Long.MAX_VALUE)
                BodyFiles.pieces(plain).forEach { fileOf[it] = plain }
            }
            val there = fileOf.keys.groupBy { it.hash }
            assertEquals(bodies.map { it.hash }.toSet(), there.keys)
            for (pieces in there.values) {
                assertTrue(assertNotNull(BodyFiles.assemble(pieces.sortedBy { it.seq }) { BodyFiles.readPiece(fileOf.getValue(it), it) }).matches)
            }
        } finally {
            driver.close()
            file.deleteDbFiles()
            dir.deleteRecursively()
        }
    }
}
