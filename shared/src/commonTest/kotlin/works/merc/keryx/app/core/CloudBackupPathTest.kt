package works.merc.keryx.app.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class CloudBackupPathTest {

    @Test
    fun backupPathIsDeterministicForAFixedInstant() {
        assertEquals("/keryx-19700101-000000.db.gz.bak", cloudBackupPath(0L))
        assertEquals("/keryx-19700101-000055.db.gz.bak", cloudBackupPath(55_000L))
        // 2026-08-11T10:30:00Z
        assertEquals("/keryx-20260811-103000.db.gz.bak", cloudBackupPath(1_786_444_200_000L))
    }

    @Test
    fun backupPathZeroPadsEveryComponent() {
        // 2026-01-02T03:04:05Z — every component is single-digit where possible.
        assertEquals("/keryx-20260102-030405.db.gz.bak", cloudBackupPath(1_767_323_045_000L))
    }

    @Test
    fun backupPathIsNotTheSyncPath() {
        val path = cloudBackupPath(0L)
        // Neither Google Drive's name-based lookup nor OneDrive's basename addressing must ever
        // resolve the archive to the same name as the live (compressed) sync file, or the legacy
        // fallback it is never allowed to touch.
        assertFalse(path == CLOUD_DB_GZ_PATH)
        assertFalse(path.substringAfterLast('/') == CLOUD_DB_GZ_PATH.substringAfterLast('/'))
        assertFalse(path == CLOUD_DB_PATH)
        assertFalse(path.substringAfterLast('/') == CLOUD_DB_PATH.substringAfterLast('/'))
    }

    // ---- cloudBackupCreatedAt ----

    @Test
    fun createdAtRoundTripsTheBasenameCloudBackupPathWrites() {
        for (t in listOf(0L, 55_000L, 1_767_323_045_000L, 1_786_444_200_000L)) {
            assertEquals(t, cloudBackupCreatedAt(cloudBackupPath(t).removePrefix("/")), "t=$t")
        }
    }

    @Test
    fun createdAtDropsMillisecondsBecauseTheNameCarriesWholeSeconds() {
        assertEquals(1_786_444_200_000L, cloudBackupCreatedAt(cloudBackupPath(1_786_444_200_999L).removePrefix("/")))
    }

    @Test
    fun createdAtAcceptsTheTakenNameSuffix() {
        assertEquals(1_786_444_200_000L, cloudBackupCreatedAt("keryx-20260811-103000-1.db.gz.bak"))
        assertEquals(1_786_444_200_000L, cloudBackupCreatedAt("keryx-20260811-103000-42.db.gz.bak"))
        assertEquals(1_786_444_200_000L, cloudBackupCreatedAt("keryx-20260811-103000-999999999.db.gz.bak"))
    }

    @Test
    fun createdAtRejectsASuffixOfZeroALeadingZeroOrTooManyDigits() {
        assertNull(cloudBackupCreatedAt("keryx-20260811-103000-0.db.gz.bak"))
        assertNull(cloudBackupCreatedAt("keryx-20260811-103000-01.db.gz.bak"))
        assertNull(cloudBackupCreatedAt("keryx-20260811-103000-1000000000.db.gz.bak"))
        assertNull(cloudBackupCreatedAt("keryx-20260811-103000-.db.gz.bak"))
        assertNull(cloudBackupCreatedAt("keryx-20260811-103000--1.db.gz.bak"))
    }

    @Test
    fun createdAtRejectsThePathFormWithItsLeadingSlash() {
        assertNull(cloudBackupCreatedAt(cloudBackupPath(1_786_444_200_000L)))
    }

    @Test
    fun createdAtRejectsADateOrTimeThatDoesNotExist() {
        assertNull(cloudBackupCreatedAt("keryx-20260231-103000.db.gz.bak"), "February 31st")
        assertNull(cloudBackupCreatedAt("keryx-20261301-103000.db.gz.bak"), "month 13")
        assertNull(cloudBackupCreatedAt("keryx-20260800-103000.db.gz.bak"), "day 0")
        assertNull(cloudBackupCreatedAt("keryx-20260811-243000.db.gz.bak"), "hour 24")
        assertNull(cloudBackupCreatedAt("keryx-20260811-106000.db.gz.bak"), "minute 60")
        assertNull(cloudBackupCreatedAt("keryx-20260811-103060.db.gz.bak"), "second 60")
        assertNull(cloudBackupCreatedAt("keryx-20250229-000000.db.gz.bak"), "not a leap year")
    }

    @Test
    fun createdAtAcceptsALeapDay() {
        // 2024-02-29T00:00:00Z
        assertEquals(1_709_164_800_000L, cloudBackupCreatedAt("keryx-20240229-000000.db.gz.bak"))
    }

    @Test
    fun createdAtRejectsAnyOtherName() {
        assertNull(cloudBackupCreatedAt(CLOUD_DB_GZ_PATH.removePrefix("/")))
        assertNull(cloudBackupCreatedAt(CLOUD_DB_PATH.removePrefix("/")))
        assertNull(cloudBackupCreatedAt("keryx-sync.json"))
        assertNull(cloudBackupCreatedAt("keryx-20260811-103000.db.gz.bak.txt"), "trailing characters")
        assertNull(cloudBackupCreatedAt("xkeryx-20260811-103000.db.gz.bak"), "leading characters")
        assertNull(cloudBackupCreatedAt("keryx-20260811-103000.db.gz"), "no .bak")
        assertNull(cloudBackupCreatedAt("keryx-2026811-103000.db.gz.bak"), "short date")
        assertNull(cloudBackupCreatedAt("keryx-20260811-10300.db.gz.bak"), "short time")
        assertNull(cloudBackupCreatedAt("keryx-20260811103000.db.gz.bak"), "no separator")
        assertNull(cloudBackupCreatedAt("KERYX-20260811-103000.DB.GZ.BAK"), "case")
        assertNull(cloudBackupCreatedAt(""))
    }
}
