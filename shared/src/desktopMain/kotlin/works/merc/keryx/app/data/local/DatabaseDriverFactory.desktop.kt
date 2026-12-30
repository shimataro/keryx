package works.merc.keryx.app.data.local

import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.SqlDriver
import works.merc.keryx.app.core.DB_FILE_NAME
import works.merc.keryx.app.core.SQLITE_BUSY_TIMEOUT_MS
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.domain.KERYX_SCHEMA_CALLBACKS
import works.merc.keryx.app.platform.AppDirs
import java.io.File
import java.util.Properties

/**
 * Connection properties applied to *every* connection the driver opens.
 *
 * This JVM driver opens connections as threads need them and keeps some for later ([SqliteConnectionPool]), so a
 * PRAGMA issued once via `driver.execute` reaches only one of them. Anything that must hold for all
 * statements has to go here, where sqlite-jdbc replays it on each new connection.
 *
 * - `busy_timeout` lets a search wait out (rather than error on SQLITE_BUSY -> zero hits) the brief
 *   write lock held by an incremental FTS insert or the rare full index rebuild on another connection.
 * - `foreign_keys` is off by default in SQLite; the schema declares them.
 */
fun sqliteConnectionProperties(): Properties = Properties().apply {
    setProperty("busy_timeout", SQLITE_BUSY_TIMEOUT_MS.toString())
    setProperty("foreign_keys", "true")
}

actual class DatabaseDriverFactory {
    /**
     * Creates and configures the SQLite database driver.
     *
     * @return The configured and migrated SQLDelight database driver.
     */
    actual fun create(): SqlDriver = createDriver(File(AppDirs.appDataDir(), DB_FILE_NAME))

    /**
     * Opens [dbFile] and brings it to the current schema.
     *
     * @param open Makes the driver for a JDBC URL; a test passes its own to see the driver closed.
     * @throws DatabaseTooNewException if the file was migrated by a newer build; the driver is
     *   closed before throwing, as it is on any other failure, and nothing is written to the file.
     */
    internal fun createDriver(
        dbFile: File,
        open: (url: String, properties: Properties) -> SqlDriver = ::ImmediateTransactionSqliteDriver,
    ): SqlDriver {
        val driver = open("jdbc:sqlite:${dbFile.absolutePath}", sqliteConnectionProperties())
        try {
            migrateIfNeeded(driver)
        } catch (e: Throwable) {
            runCatching { driver.close() }.exceptionOrNull()?.let(e::addSuppressed)
            throw e
        }
        return driver
    }

    /**
     * SQLDelight's JVM driver does not track the schema version automatically,
     * so we drive create/migrate manually off `PRAGMA user_version`.
     *
     * The create or migration and the `user_version` stamp run in one transaction (one connection,
     * which this driver otherwise does not promise), as Android's open helper and SQLiter do
     * on the other platforms: a migration interrupted halfway (a crash, a full disk) rolls back to the
     * old version instead of leaving a half-migrated file whose `user_version` would make the next
     * launch re-run statements that already took effect (`ALTER TABLE ... DROP COLUMN` of a column
     * that is gone, `CREATE TABLE` of one that exists).
     */
    private fun migrateIfNeeded(driver: SqlDriver) {
        val schema = KeryxDatabase.Schema
        val current = currentVersion(driver)
        val target = schema.version
        requireSupportedSchemaVersion(current, target)
        if (current >= target) return
        object : TransacterImpl(driver) {}.transaction {
            if (current == 0L) schema.create(driver) else schema.migrate(driver, current, target, *KERYX_SCHEMA_CALLBACKS)
            setVersion(driver, target)
        }
    }

    private fun currentVersion(driver: SqlDriver): Long =
        driver.executeQuery(
            identifier = null,
            sql = "PRAGMA user_version;",
            mapper = { cursor ->
                app.cash.sqldelight.db.QueryResult.Value(
                    if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L,
                )
            },
            parameters = 0,
        ).value

    private fun setVersion(driver: SqlDriver, version: Long) {
        driver.execute(null, "PRAGMA user_version=$version;", 0)
    }
}
