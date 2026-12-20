package works.merc.keryx.app.core

import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * The cloud path the pre-delta `keryx.db.gz` is archived to — by the migration ("Migration from the
 * Pre-Delta Format" in sync-architecture.md) or a reset — a manual way back:
 * `/keryx-archive-YYYYMMDD-HHMMSS-<id>.db.gz.bak`.
 *
 * The time, formatted in UTC (not the device zone), is there for people reading the folder; the name's
 * uniqueness rests on [id], a new UUID per archive (`newId()`), so no two archives ever share a name — not two in
 * one second, nor one written by a device whose clock runs behind with the name of an archive another device has
 * already deleted while a lagging listing still shows it (deleting that name would then remove the new archive).
 * The archive is written with `create`; a conflict is not a taken name, and fails the archiving like any other
 * failure (`LegacyCloudFile.backup`). An archive of this form is deleted by a sync once it is
 * [KS_STALE_GENERATION_GRACE_MS] old by the server's clock ([cloudBackupForm], `domain/StaleCloudFiles`);
 * one of the form earlier versions wrote ([CLOUD_DB_LEGACY_BACKUP_PREFIX]) never is.
 */
@OptIn(ExperimentalTime::class)
fun cloudBackupPath(epochMillis: Long, id: String): String {
    require(SyncFileNames.isSyncId(id)) { "Not a lowercase UUID" }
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
    return "$CLOUD_DB_BACKUP_PREFIX$stamp-$id$CLOUD_DB_BACKUP_SUFFIX"
}

/** Which version's form an archive name has. */
enum class CloudBackupForm {
    /** `keryx-archive-…` ([CLOUD_DB_BACKUP_PREFIX]), written by this version: deleted once old enough. */
    CURRENT,

    /** `keryx-…` ([CLOUD_DB_LEGACY_BACKUP_PREFIX]), written by earlier versions, which promised to keep it: never deleted. */
    LEGACY,
}

/** This version's form: the stamp and an id, exactly as [cloudBackupPath] writes them. */
private val CLOUD_BACKUP_NAME = Regex(
    "^${Regex.escape(CLOUD_DB_BACKUP_PREFIX.removePrefix("/"))}[0-9]{8}-[0-9]{6}-${SyncFileNames.UUID}" +
        "${Regex.escape(CLOUD_DB_BACKUP_SUFFIX)}$",
)

/** The earlier versions' form: the stamp, optionally with the `-N` suffix they added for a taken name. */
private val LEGACY_CLOUD_BACKUP_NAME = Regex(
    "^${Regex.escape(CLOUD_DB_LEGACY_BACKUP_PREFIX.removePrefix("/"))}[0-9]{8}-[0-9]{6}(?:-[1-9][0-9]{0,8})?" +
        "${Regex.escape(CLOUD_DB_BACKUP_SUFFIX)}$",
)

/**
 * The form of the archive named [name] — a listing's basename, exactly the shape [cloudBackupPath] writes, or the
 * one earlier versions wrote (with or without their `-N` suffix for a taken name) — or `null` for any other name,
 * including a `keryx-archive-` name without an id, which no released version wrote, and so is never deleted. The
 * stamp is not read: an archive goes by its server-side age, never its name's date. The two forms never overlap:
 * `archive` is not a date.
 */
fun cloudBackupForm(name: String): CloudBackupForm? = when {
    CLOUD_BACKUP_NAME.matches(name) -> CloudBackupForm.CURRENT
    LEGACY_CLOUD_BACKUP_NAME.matches(name) -> CloudBackupForm.LEGACY
    else -> null
}

/**
 * Whether [name] (a listing's basename) is one Keryx writes to the sync folder: exactly a transport file, a
 * retirement marker of either form or a receipt marker ([SyncFileNames]), the pointer, the pre-delta stub, or an archive of either
 * form ([cloudBackupForm]). A name that merely starts with `ks-` or `keryx` (a user's own `ks-notes.txt` or
 * `keryx-notes.txt`) is not.
 */
fun isKeryxSyncFileName(name: String): Boolean =
    SyncFileNames.TRANSPORT.matches(name) ||
        SyncFileNames.markerGeneration(name) != null ||
        SyncFileNames.receiptMarker(name) != null ||
        name == SYNC_POINTER_PATH.removePrefix("/") ||
        name == CLOUD_DB_GZ_PATH.removePrefix("/") ||
        cloudBackupForm(name) != null
