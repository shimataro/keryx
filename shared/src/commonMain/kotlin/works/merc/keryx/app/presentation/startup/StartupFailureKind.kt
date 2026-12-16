package works.merc.keryx.app.presentation.startup

import works.merc.keryx.app.core.LocalWriteFailureKind
import works.merc.keryx.app.data.local.findDatabaseTooNew
import works.merc.keryx.app.platform.localWriteFailureKind

/** Why the app could not start, reduced to what the user can do about it. Each UI localizes it. */
enum class StartupFailureKind {
    /** A newer build migrated the database: only updating the app helps, so there is nothing to retry. */
    DATABASE_TOO_NEW,

    /** The disk is full: space has to be freed before trying again. */
    DISK_FULL,

    /** Anything else. */
    OTHER,
    ;

    /** Whether trying again in the same process can succeed. */
    val canRetry: Boolean get() = this != DATABASE_TOO_NEW
}

/** The [StartupFailureKind] of [failure], decided from its type or SQLite result code, never its text. */
fun startupFailureKind(failure: Throwable): StartupFailureKind = when {
    findDatabaseTooNew(failure) != null -> StartupFailureKind.DATABASE_TOO_NEW
    failure.localWriteFailureKind() == LocalWriteFailureKind.DISK_FULL -> StartupFailureKind.DISK_FULL
    else -> StartupFailureKind.OTHER
}
