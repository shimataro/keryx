package works.merc.keryx.app.domain

import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.fileDb
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** How much text goes into one body file, judged by how the one before it packed. */
internal class BodyUploaderPackingTest {
    private val tempDir = Files.createTempDirectory("keryx-packing").toFile()
    private val live = fileDb()
    private val cloud = FakeCloudStorage()
    private val limits = SendLimits(packed = 400_000, unpacked = 1_600_000)

    @AfterTest
    fun tearDown() {
        live.second.close()
        live.first.delete()
        tempDir.deleteRecursively()
    }

    /** Text of [letters] different letters: the fewer, the smaller it packs. */
    private fun text(seed: Int, letters: Int): String = Random(seed).let { r -> String(CharArray(10_000) { 'a' + r.nextInt(letters) }) }

    /** Uploads one body per entry of [letters]; returns the sizes of the files, in order, and how many were built. */
    private suspend fun upload(letters: List<Int>): Pair<List<Int>, Int> {
        var built = 0
        val run = BodyUploader(live.third, live.second, tempDir.absolutePath, { (++built).toLong() })
            .Run(cloud, emptySet(), limits, SendGate(DeferralStage.FULL_SEND) { true })
        letters.withIndex().chunked(20).forEach { part ->
            assertIs<Result.Ok<Unit>>(run.addStored(part.map { (i, letters) -> storedBody(text(i, letters)) }))
        }
        assertIs<Result.Ok<Unit>>(run.flush())
        return run.uploaded.keys.map { checkNotNull(cloud.bytesOf(it.fileName)).size } to built
    }

    @Test
    fun aFileIsCutByHowTheOneBeforePacked() = runTest {
        for (letters in listOf(4, 10, 26)) {
            val (sizes, built) = upload(List(700) { letters })
            assertTrue(sizes.size > 4 && sizes.all { it <= limits.packed }, "$letters: $sizes")
            // The first is cut by a guess, which can make two of it.
            assertTrue(sizes.drop(2).dropLast(1).all { it > limits.packed * 3 / 4 }, "$letters: full files, not halves: $sizes")
            assertTrue(built <= sizes.size + 2, "$letters: $built built for ${sizes.size} files")
        }
    }

    @Test
    fun aFileThatPacksWorseThanTheOneBeforeStaysWithinTheLimits() = runTest {
        val (sizes, _) = upload(List(400) { if (it / 100 % 2 == 0) 2 else 26 })
        assertTrue(sizes.all { it <= limits.packed }, "$sizes")
    }
}
