package works.merc.keryx.app.platform

import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSFileManager
import works.merc.keryx.app.data.local.DatabaseDriverFactory
import works.merc.keryx.app.tempFilePath
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Every SQLDelight transaction on Apple holds the write lock from its start, so a transaction that
 * reads before it writes never has to upgrade its lock — the upgrade that fails with `SQLITE_BUSY`
 * without waiting when a sync merge holds the lock (see `ImmediateTransactionDatabaseManager`).
 * The interleaving is forced: a second connection that never waits tries to take the write lock
 * while the transaction has only read. The sync merge's own transaction
 * ([DatabaseMerger.beginMergeTransaction]) is checked the same way.
 */
@OptIn(ExperimentalForeignApi::class)
class AppleTransactionLockTest {

    private val dir = tempFilePath("keryx-apple-lock-", "").also {
        NSFileManager.defaultManager.createDirectoryAtPath(it, withIntermediateDirectories = true, attributes = null, error = null)
    }
    private val drivers = mutableListOf<SqlDriver>()

    @AfterTest
    fun tearDown() {
        drivers.forEach { it.close() }
        FileSystemExtras.deleteRecursively(dir)
    }

    private val name = "lock.db"

    private fun open(): SqlDriver = DatabaseDriverFactory().createDriver(dir, name).also { drivers += it }

    private fun transacter(driver: SqlDriver) = object : TransacterImpl(driver) {}

    private fun SqlDriver.feedCount(): Long =
        executeQuery(null, "SELECT COUNT(*) FROM feeds", { cursor ->
            cursor.next()
            QueryResult.Value(cursor.getLong(0)!!)
        }, 0).value

    /** Whether a connection that never waits can take the write lock now; it is released at once. */
    private fun otherCanTakeWriteLock(): Boolean =
        RawSqliteConnection.open(FileIO.join(dir, name)).use { other ->
            other.busyTimeout(0)
            try {
                other.exec("BEGIN IMMEDIATE")
                other.exec("ROLLBACK")
                true
            } catch (e: SqliteException) {
                if ((e.resultCode and 0xFF) != SQLITE_BUSY) throw e
                false
            }
        }

    @Test
    fun aTransactionThatHasOnlyReadAlreadyHoldsTheWriteLock() {
        val driver = open()
        var probe: Boolean? = null
        transacter(driver).transaction {
            driver.feedCount()
            probe = otherCanTakeWriteLock()
        }
        assertEquals(false, probe)
        assertTrue(otherCanTakeWriteLock(), "a committed transaction releases the lock")
    }

    @Test
    fun aRolledBackTransactionReleasesTheLockAndKeepsNothing() {
        val driver = open()
        assertFailsWith<IllegalStateException> {
            transacter(driver).transaction {
                driver.execute(
                    null,
                    "INSERT INTO feeds (id, url, title, updated_at, created_at) VALUES ('f', 'https://ex.com/f', 'F', 1, 1)",
                    0,
                )
                error("boom")
            }
        }
        assertTrue(otherCanTakeWriteLock())
        assertEquals(0L, driver.feedCount())
    }

    @Test
    fun aTransactionThatCannotTakeTheLockFailsAndLeavesTheDriverUsable() {
        val driver = open()
        RawSqliteConnection.open(FileIO.join(dir, name)).use { holder ->
            holder.exec("BEGIN IMMEDIATE")
            // Held past the driver's busy_timeout, so the transaction's start fails after waiting.
            try {
                assertFailsWith<Exception> { transacter(driver).transaction { driver.feedCount() } }
            } finally {
                holder.exec("ROLLBACK")
            }
        }
        // The failed start rolled back and returned its connection: the next transaction runs.
        assertEquals(0L, transacter(driver).transactionWithResult { driver.feedCount() })
        assertTrue(otherCanTakeWriteLock())
    }

    @Test
    fun aNestedTransactionJoinsTheOuterOne() {
        val driver = open()
        val t = transacter(driver)
        var probe: Boolean? = null
        t.transaction {
            driver.feedCount()
            t.transaction { probe = otherCanTakeWriteLock() }
        }
        assertEquals(false, probe)
        assertTrue(otherCanTakeWriteLock())
    }

    @Test
    fun theMergeTransactionHoldsTheWriteLockBeforeItsFirstWrite() {
        open()
        RawSqliteConnection.open(FileIO.join(dir, name)).use { merge ->
            DatabaseMerger.beginMergeTransaction(merge)
            merge.queryLong("SELECT COUNT(*) FROM main.feeds")
            assertEquals(false, otherCanTakeWriteLock())
            merge.exec("ROLLBACK")
        }
        assertTrue(otherCanTakeWriteLock())
    }

    private companion object {
        const val SQLITE_BUSY = 5
    }
}
