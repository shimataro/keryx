package works.merc.keryx.app.data.local

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import works.merc.keryx.app.core.MILLIS_PER_DAY
import works.merc.keryx.app.createSchemaV2
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.domain.KERYX_SCHEMA_CALLBACKS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * Covers `4.sqm` (schema version 4 -> 5) on the data a version-4 database holds. That the migrated schema equals a
 * created one is `SchemaV3MigrationTest`'s.
 */
class SchemaV5MigrationTest {

    /** What an earlier build's deletion was judged by is not known, so no later sighting undoes it. */
    @Test
    fun aDeletionMadeBeforeStaysInEffectWithNoRecordOfWhatItWasJudgedBy() = withVersionFour { driver ->
        KeryxDatabase.Schema.migrate(driver, 4, KeryxDatabase.Schema.version, *KERYX_SCHEMA_CALLBACKS)

        val migrated = KeryxDatabase(driver).articlesQueries.getById("a1").executeAsOne()
        assertNull(migrated.deleted_cached_at)
        assertEquals(listOf(50 * MILLIS_PER_DAY, 7L, 8L), listOf(migrated.cached_at, migrated.deleted_at, migrated.deleted_updated_at))
        assertFalse(migrated.isVisible)
    }

    @Test
    fun theMigrationRecordsNothingButALaterChangeOfTheNewColumnIsRecorded() = withVersionFour { driver ->
        driver.execute(null, "UPDATE sync_capture SET enabled = 1", 0)

        KeryxDatabase.Schema.migrate(driver, 4, KeryxDatabase.Schema.version, *KERYX_SCHEMA_CALLBACKS)

        val outbox = KeryxDatabase(driver).sync_bookkeepingQueries
        assertEquals(emptyList(), outbox.outboxAll().executeAsList())
        driver.execute(null, "UPDATE articles SET deleted_cached_at = 9 WHERE id = 'a1'", 0)
        assertEquals(listOf("a1" to 0L), outbox.outboxAll().executeAsList().map { it.pk to it.heavy })
    }

    /** Runs [block] on a version-4 database holding one article a cache cleanup deleted. */
    private fun withVersionFour(block: (SqlDriver) -> Unit) {
        val driver: SqlDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            driver.createSchemaV2()
            KeryxDatabase.Schema.migrate(driver, 2, 4, *KERYX_SCHEMA_CALLBACKS)
            driver.execute(null, "INSERT INTO feeds (id, url, title, updated_at, created_at) VALUES ('f1', 'https://a', 'A', 10, 1)", 0)
            driver.execute(
                null,
                "INSERT INTO articles (id, feed_id, guid, url, title, cached_at, updated_at, created_at, deleted_at, deleted_updated_at) " +
                    "VALUES ('a1', 'f1', 'g1', 'u', 'T', ${50 * MILLIS_PER_DAY}, 5, 1, 7, 8)",
                0,
            )
            block(driver)
        } finally {
            driver.close()
        }
    }
}
