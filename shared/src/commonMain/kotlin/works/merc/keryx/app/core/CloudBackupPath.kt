package works.merc.keryx.app.core

import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * The cloud path the pre-delta `keryx.db.gz` is archived to — by the migration ("Migration from the
 * Pre-Delta Format" in sync-architecture.md) or a reset — a manual way back:
 * `/keryx-archive-YYYYMMDD-HHMMSS.db.gz.bak`.
 *
 * Deterministic in [epochMillis] and formatted in UTC (not the device zone), so a fixed [Clock] in
 * a test yields a fixed name. The archive is written with `create`; a name already taken that second
 * (possibly by different bytes) makes the caller try `-1`, `-2`, … before the suffix
 * (`LegacyCloudFile.backup`). An archive of this form is deleted by a sync once it is
 * [KS_STALE_GENERATION_GRACE_MS] old by the server's clock ([cloudBackupForm], `domain/StaleCloudFiles`);
 * one of the form earlier versions wrote ([CLOUD_DB_LEGACY_BACKUP_PREFIX]) never is.
 */
@OptIn(ExperimentalTime::class)
fun cloudBackupPath(epochMillis: Long): String {
    val dt = Instant.fromEpochMilliseconds(epochMillis).toLocalDateTime(TimeZone.UTC)
    val stamp = buildString(15) {
        append(dt.year.toString().padStart(4, '0'))
        append(dt.month.number.toString().padStart(2, '0'))
        append(dt.day.toString().padStart(2, '0'))
        append('-')
        append(dt.hour.toString().padStart(2, '0'))
        append(dt.minute.toString().padStart(2, '0'))
        append(dt.second.toString().padStart(2, '0'))
    }
    return "$CLOUD_DB_BACKUP_PREFIX$stamp$CLOUD_DB_BACKUP_SUFFIX"
}

/** Which version's form an archive name has. */
enum class CloudBackupForm {
    /** `keryx-archive-…` ([CLOUD_DB_BACKUP_PREFIX]), written by this version: deleted once old enough. */
    CURRENT,

    /** `keryx-…` ([CLOUD_DB_LEGACY_BACKUP_PREFIX]), written by earlier versions, which promised to keep it: never deleted. */
    LEGACY,
}

private fun backupNamePattern(prefix: String) = Regex(
    "^${Regex.escape(prefix.removePrefix("/"))}[0-9]{8}-[0-9]{6}(?:-[1-9][0-9]{0,8})?${Regex.escape(CLOUD_DB_BACKUP_SUFFIX)}$",
)

private val CLOUD_BACKUP_NAME = backupNamePattern(CLOUD_DB_BACKUP_PREFIX)
private val LEGACY_CLOUD_BACKUP_NAME = backupNamePattern(CLOUD_DB_LEGACY_BACKUP_PREFIX)

/**
 * The form of the archive named [name] — a listing's basename, exactly the shape [cloudBackupPath] writes or the
 * one earlier versions wrote, optionally with the `-N` suffix `LegacyCloudFile.backup` adds for a taken name — or
 * `null` for any other name. The stamp is not read: an archive goes by its server-side age, never its name's date.
 * The two forms never overlap: `archive` is not a date.
 */
fun cloudBackupForm(name: String): CloudBackupForm? = when {
    CLOUD_BACKUP_NAME.matches(name) -> CloudBackupForm.CURRENT
    LEGACY_CLOUD_BACKUP_NAME.matches(name) -> CloudBackupForm.LEGACY
    else -> null
}

/**
 * Whether [name] (a listing's basename) is one Keryx writes to the sync folder: exactly a transport file or a
 * retirement marker of either form ([SyncFileNames]), the pointer, the pre-delta stub, or an archive of either
 * form ([cloudBackupForm]). A name that merely starts with `ks-` or `keryx` (a user's own `ks-notes.txt` or
 * `keryx-notes.txt`) is not.
 */
fun isKeryxSyncFileName(name: String): Boolean =
    SyncFileNames.TRANSPORT.matches(name) ||
        SyncFileNames.markerGeneration(name) != null ||
        name == SYNC_POINTER_PATH.removePrefix("/") ||
        name == CLOUD_DB_GZ_PATH.removePrefix("/") ||
        cloudBackupForm(name) != null
