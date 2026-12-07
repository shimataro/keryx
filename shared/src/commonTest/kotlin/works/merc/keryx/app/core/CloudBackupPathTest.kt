package works.merc.keryx.app.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CloudBackupPathTest {

    @Test
    fun backupPathIsDeterministicForAFixedInstant() {
        assertEquals("/keryx-archive-19700101-000000.db.gz.bak", cloudBackupPath(0L))
        assertEquals("/keryx-archive-19700101-000055.db.gz.bak", cloudBackupPath(55_000L))
        // 2026-08-11T10:30:00Z
        assertEquals("/keryx-archive-20260811-103000.db.gz.bak", cloudBackupPath(1_786_444_200_000L))
    }

    @Test
    fun backupPathZeroPadsEveryComponent() {
        // 2026-01-02T03:04:05Z — every component is single-digit where possible.
        assertEquals("/keryx-archive-20260102-030405.db.gz.bak", cloudBackupPath(1_767_323_045_000L))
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

    // ---- cloudBackupForm ----

    @Test
    fun formRecognizesTheBasenameCloudBackupPathWrites() {
        for (t in listOf(0L, 1_786_444_200_000L, 4_102_444_799_000L)) {
            assertEquals(CloudBackupForm.CURRENT, cloudBackupForm(cloudBackupPath(t).removePrefix("/")), "t=$t")
        }
    }

    @Test
    fun formTellsTheEarlierVersionsArchiveApart() {
        assertEquals(CloudBackupForm.LEGACY, cloudBackupForm("keryx-20260811-103000.db.gz.bak"))
    }

    @Test
    fun formAcceptsTheTakenNameSuffix() {
        assertEquals(CloudBackupForm.LEGACY, cloudBackupForm("keryx-20260811-103000-1.db.gz.bak"))
        assertEquals(CloudBackupForm.CURRENT, cloudBackupForm("keryx-archive-20260811-103000-42.db.gz.bak"))
        assertEquals(CloudBackupForm.LEGACY, cloudBackupForm("keryx-20260811-103000-999999999.db.gz.bak"))
    }

    @Test
    fun formRejectsASuffixOfZeroALeadingZeroOrTooManyDigits() {
        assertNull(cloudBackupForm("keryx-20260811-103000-0.db.gz.bak"))
        assertNull(cloudBackupForm("keryx-20260811-103000-01.db.gz.bak"))
        assertNull(cloudBackupForm("keryx-20260811-103000-1000000000.db.gz.bak"))
        assertNull(cloudBackupForm("keryx-20260811-103000-.db.gz.bak"))
        assertNull(cloudBackupForm("keryx-20260811-103000--1.db.gz.bak"))
    }

    @Test
    fun formRejectsThePathFormWithItsLeadingSlash() {
        assertNull(cloudBackupForm(cloudBackupPath(1_786_444_200_000L)))
    }

    @Test
    fun formDoesNotReadTheStamp() {
        // The name's date is never used: an archive goes by its server-side age.
        assertEquals(CloudBackupForm.CURRENT, cloudBackupForm("keryx-archive-20260231-103000.db.gz.bak"))
    }

    @Test
    fun formRejectsAnyOtherName() {
        assertNull(cloudBackupForm(CLOUD_DB_GZ_PATH.removePrefix("/")))
        assertNull(cloudBackupForm(CLOUD_DB_PATH.removePrefix("/")))
        assertNull(cloudBackupForm("keryx-sync.json"))
        assertNull(cloudBackupForm("keryx-20260811-103000.db.gz.bak.txt"), "trailing characters")
        assertNull(cloudBackupForm("xkeryx-20260811-103000.db.gz.bak"), "leading characters")
        assertNull(cloudBackupForm("keryx-20260811-103000.db.gz"), "no .bak")
        assertNull(cloudBackupForm("keryx-2026811-103000.db.gz.bak"), "short date")
        assertNull(cloudBackupForm("keryx-20260811-10300.db.gz.bak"), "short time")
        assertNull(cloudBackupForm("keryx-20260811103000.db.gz.bak"), "no separator")
        assertNull(cloudBackupForm("KERYX-20260811-103000.DB.GZ.BAK"), "case")
        assertNull(cloudBackupForm(""))
    }

    @Test
    fun keryxSyncFileNamesAreOnlyWhatKeryxWrites() {
        val gen = "0123abcd-0000-4000-8000-0123456789ab"
        val dev = "fedcba98-1111-4111-8111-ba9876543210"
        val next = "aaaaaaaa-2222-4222-8222-bbbbbbbbbbbb"
        for (name in listOf(
            "ks-$gen-d-$dev-1-0-0123456789ab.db.gz", "ks-$gen-b-$dev-12-1700000000000-0123456789ab.db.gz",
            "ks-$gen-retired.json", "ks-$gen-$next-retired.json", "keryx-sync.json", "keryx.db.gz",
            "keryx-archive-20260811-103000.db.gz.bak", "keryx-20260811-103000-2.db.gz.bak",
        )) assertTrue(isKeryxSyncFileName(name), name)
        for (name in listOf(
            "keryx-notes.txt", "keryx.db.gz.txt", "notes.txt", "", "/keryx.db.gz",
            "ks-notes.txt", "ks-", "ks-x-retired.json", "ks-0123-retired.json", "ks-g-d-a-1-0123456789ab.db.gz",
            "ks-$gen-retired.json.txt", "ks-$gen-$next-$dev-retired.json", "ks-$gen-d-$dev-1-0-0123456789ab.db.gz.tmp",
        )) {
            assertFalse(isKeryxSyncFileName(name), name)
        }
    }
}
