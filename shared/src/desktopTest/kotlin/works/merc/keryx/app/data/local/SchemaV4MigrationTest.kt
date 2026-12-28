package works.merc.keryx.app.data.local

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import works.merc.keryx.app.core.ArticleBody
import works.merc.keryx.app.core.MILLIS_PER_DAY
import works.merc.keryx.app.createSchemaV2
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.domain.KERYX_SCHEMA_CALLBACKS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * Covers `3.sqm` (schema version 3 -> 4) on the data a version-3 database (v0.30.0) holds. That the migrated schema
 * equals a created one is `SchemaV3MigrationTest`'s.
 */
class SchemaV4MigrationTest {

    /** What an earlier build's deletion was judged by is not known, so no later sighting undoes it. */
    @Test
    fun aDeletionMadeBeforeStaysInEffectWithNoRecordOfWhatItWasJudgedBy() {
        val driver: SqlDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            driver.createSchemaV2()
            KeryxDatabase.Schema.migrate(driver, 2, 3, *KERYX_SCHEMA_CALLBACKS)
            driver.execute(null, "INSERT INTO feeds (id, url, title, updated_at, created_at) VALUES ('f1', 'https://a', 'A', 10, 1)", 0)
            driver.execute(
                null,
                "INSERT INTO articles (id, feed_id, guid, url, title, cached_at, updated_at, created_at, deleted_at, deleted_updated_at) " +
                    "VALUES ('a1', 'f1', 'g1', 'u', 'T', ${50 * MILLIS_PER_DAY}, 5, 1, 7, 8)",
                0,
            )

            KeryxDatabase.Schema.migrate(driver, 3, 4, *KERYX_SCHEMA_CALLBACKS)

            val migrated = KeryxDatabase(driver).articlesQueries.getById("a1").executeAsOne()
            assertNull(migrated.deleted_cached_at)
            assertEquals(listOf(50 * MILLIS_PER_DAY, 7L, 8L), listOf(migrated.cached_at, migrated.deleted_at, migrated.deleted_updated_at))
            assertFalse(migrated.isVisible)
        } finally {
            driver.close()
        }
    }

    @Test
    fun articlesKeepTheirBodyUnnamedUntilTheHashesAreFilledInAndNothingIsRecorded() = runBlocking {
        val driver: SqlDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            driver.createSchemaV2()
            KeryxDatabase.Schema.migrate(driver, 2, 3, *KERYX_SCHEMA_CALLBACKS)
            driver.execute(null, "INSERT INTO feeds (id, url, title, updated_at, created_at) VALUES ('f1', 'https://a', 'A', 10, 1)", 0)
            driver.execute(
                null,
                "INSERT INTO articles (id, feed_id, guid, url, title, content, cached_at, updated_at, created_at, body_updated_at) " +
                    "VALUES ('a1', 'f1', 'g1', 'u', 'T', 'body', 1, 5, 1, 5)",
                0,
            )
            driver.execute(null, "UPDATE sync_capture SET enabled = 1", 0)
            driver.execute(null, "INSERT INTO sync_outbox (tbl, pk, heavy) VALUES ('articles', 'a1', 0)", 0)

            KeryxDatabase.Schema.migrate(driver, 3, 4, *KERYX_SCHEMA_CALLBACKS)

            val db = KeryxDatabase(driver)
            val migrated = db.articlesQueries.getById("a1").executeAsOne()
            assertEquals("body", migrated.content)
            assertNull(migrated.body_hash)

            ArticleBodyHashes(driver).fillMissing()

            val named = db.articlesQueries.getById("a1").executeAsOne()
            assertEquals(ArticleBody.KIND_CONTENT, named.body_kind)
            assertEquals(ArticleBody.hashOf("body", null), named.body_hash)
            assertEquals(listOf("a1" to 0L), db.sync_bookkeepingQueries.outboxAll().executeAsList().map { it.pk to it.heavy })
        } finally {
            driver.close()
        }
    }
}
