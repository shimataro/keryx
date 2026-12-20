package works.merc.keryx.app.domain

import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KS_STALE_GENERATION_GRACE_MS
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.SyncFileNames
import works.merc.keryx.app.data.cloud.CloudFileEntry
import works.merc.keryx.app.inMemoryDb
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [StaleGenerationCollector.markReceivedBestEffort] splits a receipt whose body would be larger than a reader reads
 * over several receipt markers ([StaleCloudFiles.receiptParts]), so every device — not only the writer, whose cache
 * holds what it placed — reads the same coverage. A small body limit stands in for the 16 MiB one.
 */
class ReceiptMarkerSplitTest {

    private val orphan = "22222222-2222-2222-2222-222222222222"
    private val current = "11111111-1111-1111-1111-111111111111"
    private val device = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"

    private val tempDir = Files.createTempDirectory("receipt-split").toFile()

    @AfterTest
    fun cleanUp() {
        tempDir.deleteRecursively()
    }

    private val files: Set<String> = (1L..30L).map {
        TransportFileName(orphan, TransportFileKind.DELTA, device, it, it, "0123456789abcdef0123456789abcdef").fileName
    }.toSet()

    /** A limit a quarter of the whole body's size, so the receipt takes several markers. */
    private val limit = StaleCloudFiles.receiptBody(files).encodeToByteArray().size.toLong() / 4

    private fun collector() = StaleGenerationCollector(
        db = inMemoryDb().second,
        tempDir = tempDir.absolutePath,
        compactionAllowed = { true },
        ownGeneration = { current },
        testHook = { null },
        receiptMaxBodyBytes = limit,
    )

    private fun receiptsIn(cloud: FakeCloudStorage): Set<String> =
        cloud.names().filterTo(mutableSetOf()) { SyncFileNames.receiptMarker(it)?.generation == orphan }

    /** Whether a device that reads the receipts from [cloud] with an empty cache ([reader]) sees [orphan] covered. */
    private suspend fun coveredFor(reader: StaleGenerationCollector, cloud: FakeCloudStorage): Boolean {
        val listing = (files + cloud.names()).map { CloudFileEntry(it, "rev-$it", 1, KS_STALE_GENERATION_GRACE_MS) }
        val counted = StaleCloudFiles.countedReceipts(listing, current)
        val bodies = reader.receiptBodies(cloud, counted.values.flatten().toSet())
        return orphan in StaleCloudFiles.receiptCoverage(listing, counted, bodies).covered
    }

    @Test
    fun anOversizedReceiptIsPlacedAsSeveralMarkersEveryDeviceReads() = runTest {
        val cloud = FakeCloudStorage()

        assertTrue(collector().markReceivedBestEffort(cloud, orphan, into = current, files = files))

        val receipts = receiptsIn(cloud)
        assertTrue(receipts.size > 1, "split over several markers: $receipts")
        for (name in receipts) {
            val size = cloud.bytesOf(name)!!.size.toLong()
            assertTrue(size <= limit, "$name's body of $size bytes is over $limit")
        }
        assertTrue(coveredFor(collector(), cloud), "another device, reading every body, sees the generation covered")
    }

    @Test
    fun aPartThatFailsIsPlacedByTheNextAttemptAndOnlyThenIsTheReceiptPlaced() = runTest {
        val cloud = FakeCloudStorage()
        val writer = collector()
        cloud.queueCreate(Result.Err(CloudStorageException("create failed")))

        assertFalse(writer.markReceivedBestEffort(cloud, orphan, into = current, files = files), "one part not placed")
        val placedFirst = receiptsIn(cloud)
        val parts = StaleCloudFiles.receiptParts(files, limit)
        assertEquals(parts.size - 1, placedFirst.size, "the other parts placed: $placedFirst")
        assertFalse(coveredFor(collector(), cloud), "not covered while a part is missing")

        assertTrue(writer.markReceivedBestEffort(cloud, orphan, into = current, files = files), "the rest placed")
        assertEquals(parts.map { StaleCloudFiles.receiptMarkerName(orphan, current, it) }.toSet(), receiptsIn(cloud))
        assertTrue(placedFirst.all { it in receiptsIn(cloud) }, "the same names again")
        assertTrue(coveredFor(collector(), cloud), "covered once every part is placed")
    }
}
