package works.merc.keryx.app.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudDataIncompatibleException
import works.merc.keryx.app.core.CloudDownloadNotSavedException
import works.merc.keryx.app.core.CloudDownloadTooLargeException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.KS_UNOBTAINABLE_AFTER_MS

class FailedDownloadsTest {
    private val name =
        TransportFileName("00000000-0000-4000-8000-000000000001", TransportFileKind.DELTA, "00000000-0000-4000-8000-000000000002", 1, 100, "0123456789ab").fileName

    private fun after(vararg times: Long) = times.fold(emptyMap<String, FailedDownloads.Failure>()) { record, at ->
        FailedDownloads.withFailures(record, listOf(name), at)
    }.getValue(name)

    @Test
    fun aFileIsUnobtainableOnlyAfterThreeSyncsAndADay() {
        val day = KS_UNOBTAINABLE_AFTER_MS
        assertFalse(after(0, 1, 2).isUnobtainable(day - 1))
        assertTrue(after(0, 1, 2).isUnobtainable(day))
        assertFalse(after(0, day).isUnobtainable(10 * day))
    }

    @Test
    fun aFailureAtAnUnknownTimeStartsNoWait() {
        val unknown = after(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE)
        assertFalse(unknown.isUnobtainable(Long.MAX_VALUE - 1))
        assertEquals(500, after(Long.MAX_VALUE, 500).since, "the wait starts at the first known time")
    }

    @Test
    fun aServerClockSetBackMovesTheFirstFailureBack() {
        assertEquals(400, after(1_000, 400).since)
    }

    @Test
    fun onlyFailuresOfTheFileItselfCount() {
        assertTrue(FailedDownloads.counts(CloudStorageException("HTTP 403")))
        assertTrue(FailedDownloads.counts(CloudDownloadTooLargeException("too large")))
        assertFalse(FailedDownloads.counts(CloudAuthException("expired")))
        assertFalse(FailedDownloads.counts(CloudDownloadNotSavedException("disk full")))
        assertFalse(FailedDownloads.counts(CloudDataIncompatibleException("corrupt")))
    }

    @Test
    fun theRecordSurvivesARoundTrip() {
        val record = mapOf(name to FailedDownloads.Failure(since = 5, syncs = 2))
        assertEquals(record, FailedDownloads.decode(FailedDownloads.encode(record)))
        assertNull(FailedDownloads.encode(emptyMap()))
        assertEquals(emptyMap(), FailedDownloads.decode("not json"))
    }
}
