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
import works.merc.keryx.app.testContext
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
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
    }

    @Test
    fun bodiesOfAnySizeAreReadIntoBodyFiles() = runTest {
        val file = createSchemaDbFile()
        val dir = File(testContext().cacheDir, file.name).also { it.mkdirs() }
        val driver = AndroidSqliteDriver(KeryxDatabase.Schema, testContext(), file.name, RequerySQLiteOpenHelperFactory())
        try {
            val bodies = TransportFixture.bodies
            driver.execute(null, TransportFixture.FEED_ROW, 0)
            bodies.forEachIndexed { i, body -> TransportFixture.articleRows("a$i", body).forEach { driver.execute(null, it, 0) } }
            val cloud = CreatedFiles(dir)
            val uploader = BodyUploader(KeryxDatabase(driver), driver, dir.absolutePath, { 5L })
            val needed = bodies.mapIndexed { i, body -> NeededBody("a$i", body.hash, body.bytes.size.toLong()) }
            assertIs<Result.Ok<*>>(uploader.upload(cloud, needed, emptySet(), SendLimits(), SendGate(DeferralStage.FULL_SEND) { true }))

            val pieces = mutableMapOf<BodyPiece, ByteArray?>()
            for (uploaded in cloud.files) {
                val plain = File(dir, "plain")
                Gzip.decompressFile(uploaded.absolutePath, plain.absolutePath, Long.MAX_VALUE)
                BodyFiles.pieces(plain.absolutePath).forEach { pieces[it] = BodyFiles.readPiece(plain.absolutePath, it) }
            }
            val there = pieces.keys.groupBy { it.hash }.mapValues { (_, of) -> BodyFiles.assemble(of.sortedBy { it.seq }) { pieces[it] } }
            assertEquals(bodies.map { it.hash }.toSet(), there.keys)
            assertTrue(there.values.all { it != null && it.matches })
        } finally {
            driver.close()
            file.deleteDbFiles()
            dir.deleteRecursively()
        }
    }
}
