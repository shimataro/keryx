package works.merc.keryx.app.core

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * The cloud path the pre-delta `keryx.db.gz` is archived to by the migration ("Migration from the
 * Pre-Delta Format" in sync-architecture.md) — a one-time manual way back.
 *
 * Deterministic in [epochMillis] and formatted in UTC (not the device zone), so a fixed [Clock] in
 * a test yields a fixed name. The archive is written with `create`; a name already taken that second
 * (possibly by different bytes) makes the caller try `-1`, `-2`, … before the suffix
 * (`LegacyCloudFile.backup`). An archive is deleted by a sync once it is
 * [KS_STALE_GENERATION_GRACE_MS] old ([cloudBackupCreatedAt], `domain/StaleCloudFiles`).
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

private val CLOUD_BACKUP_NAME = Regex(
    "^${Regex.escape(CLOUD_DB_BACKUP_PREFIX.removePrefix("/"))}([0-9]{4})([0-9]{2})([0-9]{2})-([0-9]{2})([0-9]{2})([0-9]{2})(?:-[1-9][0-9]{0,8})?" +
        "${Regex.escape(CLOUD_DB_BACKUP_SUFFIX)}$",
)

/**
 * The creation time (Unix millis, UTC) of an archive named [name] — a listing's basename, exactly
 * the form [cloudBackupPath] writes, optionally with the `-N` suffix `LegacyCloudFile.backup` adds
 * for a taken name — or `null` for any other name, including one whose date or time does not exist.
 */
@OptIn(ExperimentalTime::class)
fun cloudBackupCreatedAt(name: String): Long? {
    val match = CLOUD_BACKUP_NAME.matchEntire(name) ?: return null
    val (year, month, day, hour, minute, second) = match.destructured
    val dateTime = try {
        LocalDateTime(year.toInt(), month.toInt(), day.toInt(), hour.toInt(), minute.toInt(), second.toInt())
    } catch (_: IllegalArgumentException) {
        return null
    }
    return dateTime.toInstant(TimeZone.UTC).toEpochMilliseconds()
}
