package works.merc.keryx.app.data.local

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import app.cash.sqldelight.driver.native.wrapConnection
import co.touchlab.sqliter.DatabaseConfiguration
import co.touchlab.sqliter.createDatabaseManager
import works.merc.keryx.app.core.DB_FILE_NAME
import works.merc.keryx.app.core.SQLITE_BUSY_TIMEOUT_MS
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.domain.KERYX_SCHEMA_CALLBACKS
import works.merc.keryx.app.platform.AppDirs
import works.merc.keryx.app.platform.FileIO
import works.merc.keryx.app.platform.RawSqliteConnection

/**
 * Apple driver: SQLDelight's [NativeSqliteDriver] over the system sqlite3 (FTS5 with the trigram
 * tokenizer and `VACUUM INTO` are present in every supported OS version; iOS 17.0 ships SQLite
 * 3.39.5, so nothing newer can be relied on), which drives create/migrate off `PRAGMA user_version`
 * itself. `busy_timeout` and `foreign_keys` apply to every connection it opens, as on the other
 * platforms.
 */
actual class DatabaseDriverFactory {
    actual fun create(): SqlDriver = createDriver(AppDirs.appDataDir())

    /**
     * Opens (creating or migrating) the database file [name] in [dir].
     *
     * @throws DatabaseTooNewException before touching the file if a newer build migrated it.
     */
    internal fun createDriver(dir: String, name: String = DB_FILE_NAME): SqlDriver {
        // Refused before the driver opens (and would migrate or stamp) the file — see
        // DatabaseSchemaGuard.kt.
        requireSupportedSchemaVersion(RawSqliteConnection.userVersionOf(FileIO.join(dir, name)), KeryxDatabase.Schema.version)
        val schema = KeryxDatabase.Schema
        // What NativeSqliteDriver's schema constructor builds, spelled out so the manager can be
        // wrapped: every transaction takes the write lock as it begins (see
        // ImmediateTransactionDatabaseManager).
        val configuration = DatabaseConfiguration(
            name = name,
            version = schema.version.also { require(it <= Int.MAX_VALUE) }.toInt(),
            create = { connection -> wrapConnection(connection) { schema.create(it) } },
            upgrade = { connection, oldVersion, newVersion ->
                wrapConnection(connection) {
                    schema.migrate(it, oldVersion.toLong(), newVersion.toLong(), *KERYX_SCHEMA_CALLBACKS)
                }
            },
            extendedConfig = DatabaseConfiguration.Extended(
                basePath = dir,
                foreignKeyConstraints = true,
                busyTimeout = SQLITE_BUSY_TIMEOUT_MS.toInt(),
            ),
        )
        return NativeSqliteDriver(
            databaseManager = ImmediateTransactionDatabaseManager(
                createDatabaseManager(configuration),
                lockStatement = TAKE_WRITE_LOCK_SQL,
            ),
            // One read-only reader connection, stated explicitly (it is the driver's default): reads outside a transaction share it.
            maxReaderConnections = 1,
        ).also { driver ->
            // NativeSqliteDriver opens (and so creates/migrates) the file lazily, on its first
            // statement; open it now, as the other platforms' factories do, so the schema is in
            // place before anything else — FtsManager.ensureIndexed, a merge — reaches the file.
            try {
                driver.executeQuery(null, "SELECT 1", { QueryResult.Unit }, 0)
            } catch (e: Exception) {
                // Nobody will ever hold this driver: close it, so a retried start opens the file afresh
                // beside nothing left over.
                runCatching { driver.close() }
                throw e
            }
        }
    }
}

