package works.merc.keryx.app.data.cloud

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** `CloudStorage.kt`'s [serverAgeMillis]: a listed file's age by the server's clock. */
class ServerAgeMillisTest {

    private val date = "Mon, 07 Dec 2026 10:00:00 GMT"

    @Test
    fun theAgeIsTheResponseDateMinusTheModificationTime() {
        assertEquals(3_600_000L, serverAgeMillis(date, "2026-12-07T09:00:00Z"), "ISO 8601 (Dropbox, OneDrive)")
        assertEquals(3_600_000L, serverAgeMillis(date, "2026-12-07T09:00:00.000Z"), "with milliseconds (Google Drive)")
        assertEquals(3_600_000L, serverAgeMillis(date, "Mon, 07 Dec 2026 09:00:00 GMT"), "RFC 1123 (WebDAV)")
        assertEquals(3_600_000L, serverAgeMillis(date, "2026-12-07T10:00:00+01:00"), "an offset other than UTC")
    }

    @Test
    fun aFileModifiedJustNowIsZeroAndOneModifiedAfterTheResponseDateIsNegative() {
        assertEquals(0L, serverAgeMillis(date, "2026-12-07T10:00:00Z"))
        assertEquals(-1_000L, serverAgeMillis(date, "2026-12-07T10:00:01Z"))
    }

    @Test
    fun aMissingDateOrModificationTimeIsUnknown() {
        assertNull(serverAgeMillis(null, "2026-12-07T09:00:00Z"))
        assertNull(serverAgeMillis(date, null))
        assertNull(serverAgeMillis(null, null))
        assertNull(serverAgeMillis("", "2026-12-07T09:00:00Z"))
        assertNull(serverAgeMillis(date, " "))
    }

    @Test
    fun anUnreadableDateOrModificationTimeIsUnknown() {
        assertNull(serverAgeMillis("yesterday", "2026-12-07T09:00:00Z"))
        assertNull(serverAgeMillis(date, "not a time"))
    }
}
