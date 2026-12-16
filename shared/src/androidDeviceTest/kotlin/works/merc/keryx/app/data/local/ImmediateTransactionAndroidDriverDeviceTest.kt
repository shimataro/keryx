package works.merc.keryx.app.data.local

import android.app.Application
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import io.requery.android.database.sqlite.SQLiteDatabase
import works.merc.keryx.app.core.DB_FILE_NAME
import works.merc.keryx.app.createSchemaDbFile
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.deleteDbFiles
import works.merc.keryx.app.platform.AndroidAppContext
import works.merc.keryx.app.platform.NoOpDatabaseErrorHandler
import works.merc.keryx.app.platform.setBusyTimeout
import works.merc.keryx.app.testContext
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [ImmediateTransactionAndroidDriver] against requery's bundled SQLite. The interleavings are forced:
 * another connection holds the write lock while the driver begins a transaction, or tries to take it
 * while the driver's transaction has only read.
 */
class ImmediateTransactionAndroidDriverDeviceTest {
    private val files = mutableListOf<File>()
    private val drivers = mutableListOf<SqlDriver>()

    @AfterTest
    fun tearDown() {
        drivers.forEach { it.close() }
        files.forEach { it.deleteDbFiles() }
    }

    /** A driver over a schema-installed file that never waits for a lock (`busy_timeout=0`). */
    private fun noWaitDriver(): Pair<File, ImmediateTransactionAndroidDriver> {
        val file = createSchemaDbFile().also { files += it }
        val callback = object : AndroidSqliteDriver.Callback(KeryxDatabase.Schema) {
            override fun onConfigure(db: SupportSQLiteDatabase) {
                super.onConfigure(db)
                db.query("PRAGMA busy_timeout=0;").use { }
            }
        }
        val openHelper = RequerySQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(testContext()).callback(callback).name(file.name).build(),
        )
        return file to ImmediateTransactionAndroidDriver(openHelper).also { drivers += it }
    }

    private fun open(file: File): SQLiteDatabase =
        SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READWRITE, NoOpDatabaseErrorHandler)

    /** Whether a connection that never waits can take the write lock now; it is released at once. */
    private fun otherCanTakeWriteLock(file: File): Boolean = open(file).use { other ->
        other.setBusyTimeout(0)
        try {
            other.beginTransaction()
            other.endTransaction()
            true
        } catch (e: android.database.sqlite.SQLiteDatabaseLockedException) {
            false
        }
    }

    private fun transacter(driver: SqlDriver) = object : TransacterImpl(driver) {}

    private fun SqlDriver.feedCount(): Long =
        executeQuery(null, "SELECT COUNT(*) FROM feeds", { cursor ->
            cursor.next()
            QueryResult.Value(cursor.getLong(0)!!)
        }, 0).value

    private fun SqlDriver.insertFeed(id: String) {
        execute(null, "INSERT INTO feeds (id, url, title, updated_at, created_at) VALUES ('$id', 'https://ex.com/$id', 'F', 1, 1)", 0)
    }

    @Test
    fun aTransactionThatCannotBeginLeavesTheThreadFreeForTheNext() {
        val (file, driver) = noWaitDriver()
        val t = transacter(driver)
        driver.feedCount() // opens the database before the lock is taken
        open(file).use { holder ->
            holder.beginTransaction()
            try {
                assertFails { t.transaction { driver.feedCount() } }
                assertNull(driver.currentTransaction(), "the failed transaction was left on the thread")
            } finally {
                holder.endTransaction()
            }
        }

        assertFailsWith<IllegalStateException> {
            t.transaction {
                driver.insertFeed("f1")
                error("boom")
            }
        }
        assertEquals(0L, driver.feedCount(), "the next transaction did not roll back")

        var probe: Boolean? = null
        var committed = false
        t.transaction {
            afterCommit { committed = true }
            driver.feedCount()
            probe = otherCanTakeWriteLock(file)
        }
        assertEquals(false, probe, "the next transaction did not take the write lock")
        assertTrue(committed, "afterCommit did not run")
        assertTrue(otherCanTakeWriteLock(file))
    }

    @Test
    fun aNestedTransactionJoinsTheOuterOne() {
        val (file, driver) = noWaitDriver()
        val t = transacter(driver)
        var probe: Boolean? = null
        assertFailsWith<IllegalStateException> {
            t.transaction {
                driver.insertFeed("f1")
                t.transaction {
                    driver.insertFeed("f2")
                    probe = otherCanTakeWriteLock(file)
                }
                error("boom")
            }
        }
        assertEquals(false, probe)
        assertEquals(0L, driver.feedCount(), "the inner transaction committed on its own")
        assertTrue(otherCanTakeWriteLock(file))
    }

    @Test
    fun theProductionDriverHoldsTheWriteLockFromTheStart() {
        AndroidAppContext.init(testContext().applicationContext as Application)
        val file = testContext().getDatabasePath(DB_FILE_NAME).also {
            it.deleteDbFiles()
            it.parentFile?.mkdirs()
            files += it
        }
        val driver = DatabaseDriverFactory().create().also { drivers += it }
        var probe: Boolean? = null
        transacter(driver).transaction {
            driver.feedCount()
            probe = otherCanTakeWriteLock(file)
        }
        assertEquals(false, probe)
        assertTrue(otherCanTakeWriteLock(file))
    }
}
