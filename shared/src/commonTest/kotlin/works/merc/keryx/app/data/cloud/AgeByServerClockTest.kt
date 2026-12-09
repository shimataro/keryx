package works.merc.keryx.app.data.cloud

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** `CloudStorage.kt`'s [ageByServerClock] and [parseServerTime]: a listed file's age by the server's clock. */
class AgeByServerClockTest {

    private val date = "Mon, 07 Dec 2026 10:00:00 GMT"

    @Test
    fun theAgeIsTheResponseDateMinusTheModificationTime() {
        assertEquals(3_600_000L, ageByServerClock(parseServerTime(date), "2026-12-07T09:00:00Z"), "ISO 8601 (Dropbox, OneDrive)")
        assertEquals(3_600_000L, ageByServerClock(parseServerTime(date), "2026-12-07T09:00:00.000Z"), "with milliseconds (Google Drive)")
        assertEquals(3_600_000L, ageByServerClock(parseServerTime(date), "Mon, 07 Dec 2026 09:00:00 GMT"), "RFC 1123 (WebDAV)")
        assertEquals(3_600_000L, ageByServerClock(parseServerTime(date), "2026-12-07T10:00:00+01:00"), "an offset other than UTC")
    }

    @Test
    fun aFileModifiedJustNowIsZeroAndOneModifiedAfterTheResponseDateIsNegative() {
        assertEquals(0L, ageByServerClock(parseServerTime(date), "2026-12-07T10:00:00Z"))
        assertEquals(-1_000L, ageByServerClock(parseServerTime(date), "2026-12-07T10:00:01Z"))
    }

    @Test
    fun aMissingDateOrModificationTimeIsUnknown() {
        assertNull(ageByServerClock(parseServerTime(null), "2026-12-07T09:00:00Z"))
        assertNull(ageByServerClock(parseServerTime(date), null))
        assertNull(ageByServerClock(parseServerTime(null), null))
        assertNull(ageByServerClock(parseServerTime(""), "2026-12-07T09:00:00Z"))
        assertNull(ageByServerClock(parseServerTime(date), " "))
    }

    @Test
    fun anUnreadableDateOrModificationTimeIsUnknown() {
        assertNull(ageByServerClock(parseServerTime("yesterday"), "2026-12-07T09:00:00Z"))
        assertNull(ageByServerClock(parseServerTime(date), "not a time"))
    }
}
