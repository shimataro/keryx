package works.merc.keryx.app.data.local

import app.cash.sqldelight.Query
import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.io.File
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImmediateTransactionSqliteDriverTest {

    private fun tempDb(): File = File.createTempFile("keryx-immediate-", ".db").apply { deleteOnExit() }

    private fun url(file: File) = "jdbc:sqlite:${file.absolutePath}"

    private fun SqlDriver.exec(sql: String) {
        execute(null, sql, 0)
    }

    private fun SqlDriver.count(): Long =
        executeQuery(null, "SELECT COUNT(*) FROM t", { cursor ->
            cursor.next()
            QueryResult.Value(cursor.getLong(0)!!)
        }, 0).value

    private fun transacter(driver: SqlDriver) = object : TransacterImpl(driver) {}

    /**
     * Whether another connection, which never waits (`busy_timeout=0`), can take the write lock right
     * now. A successful `BEGIN IMMEDIATE` is the write lock; it is rolled back at once.
     */
    private fun otherCanTakeWriteLock(file: File): Boolean =
        DriverManager.getConnection(url(file), Properties().apply { setProperty("busy_timeout", "0") }).use { other ->
            try {
                other.createStatement().use { it.execute("BEGIN IMMEDIATE") }
                other.createStatement().use { it.execute("ROLLBACK") }
                true
            } catch (e: SQLException) {
                // Only a busy database says the transaction holds the lock; anything else fails the probe.
                if ((e.errorCode and 0xFF) != SQLITE_BUSY) throw e
                false
            }
        }

    private fun newDriver(file: File): SqlDriver =
        ImmediateTransactionSqliteDriver(url(file), sqliteConnectionProperties()).also {
            it.exec("CREATE TABLE t (x INTEGER)")
        }

    @Test
    fun aTransactionHoldsTheWriteLockBeforeItsFirstWrite() {
        val file = tempDb()
        val driver = newDriver(file)
        try {
            var probe: Boolean? = null
            transacter(driver).transaction {
                driver.count()
                probe = otherCanTakeWriteLock(file)
            }
            assertEquals(false, probe, "a read-only start must already hold the write lock")
        } finally {
            driver.close()
        }
    }

    @Test
    fun thePlainSqlDelightDriverStartsDeferred() {
        // The shape this driver exists to replace: a reading transaction holds no write lock, so its
        // first write would have to upgrade, which fails at once when another writer got in between.
        val file = tempDb()
        val driver = JdbcSqliteDriver(url(file), sqliteConnectionProperties())
        try {
            driver.exec("CREATE TABLE t (x INTEGER)")
            var probe: Boolean? = null
            transacter(driver).transaction {
                driver.count()
                probe = otherCanTakeWriteLock(file)
            }
            assertEquals(true, probe)
        } finally {
            driver.close()
        }
    }

    @Test
    fun aRolledBackTransactionReleasesTheLockAndKeepsNothing() {
        val file = tempDb()
        val driver = newDriver(file)
        try {
            assertFailsWith<IllegalStateException> {
                transacter(driver).transaction {
                    driver.exec("INSERT INTO t VALUES (1)")
                    error("boom")
                }
            }
            assertTrue(otherCanTakeWriteLock(file))
            assertEquals(0L, driver.count())
        } finally {
            driver.close()
        }
    }

    @Test
    fun aCommittedTransactionReleasesTheLockAndKeepsItsWrites() {
        val file = tempDb()
        val driver = newDriver(file)
        try {
            transacter(driver).transaction { driver.exec("INSERT INTO t VALUES (1)") }
            assertTrue(otherCanTakeWriteLock(file))
            assertEquals(1L, driver.count())
        } finally {
            driver.close()
        }
    }

    @Test
    fun aNestedTransactionJoinsTheOuterOne() {
        val file = tempDb()
        val driver = newDriver(file)
        try {
            val t = transacter(driver)
            var innerProbe: Boolean? = null
            t.transaction {
                driver.exec("INSERT INTO t VALUES (1)")
                t.transaction {
                    driver.exec("INSERT INTO t VALUES (2)")
                    innerProbe = otherCanTakeWriteLock(file)
                }
            }
            assertEquals(false, innerProbe)
            assertTrue(otherCanTakeWriteLock(file))
            assertEquals(2L, driver.count())
        } finally {
            driver.close()
        }
    }

    /**
     * A transaction whose `BEGIN IMMEDIATE` fails (the lock held past `busy_timeout`) must not stay
     * registered on its thread: the next transaction there has to begin a real one of its own, rather
     * than run inside the failed one in autocommit, with no rollback and no afterCommit.
     */
    @Test
    fun aTransactionThatCannotBeginLeavesTheThreadFreeForTheNext() {
        val file = tempDb()
        val driver = ImmediateTransactionSqliteDriver(
            url(file),
            sqliteConnectionProperties().apply { setProperty("busy_timeout", "0") },
        )
        try {
            driver.exec("CREATE TABLE t (x INTEGER)")
            val t = transacter(driver)
            DriverManager.getConnection(url(file)).use { holder ->
                holder.createStatement().use { it.execute("BEGIN IMMEDIATE") }
                try {
                    val e = assertFailsWith<SQLException> { t.transaction { driver.count() } }
                    assertEquals(SQLITE_BUSY, e.errorCode and 0xFF)
                    assertNull(driver.transaction, "the failed transaction was left on the thread")
                } finally {
                    holder.createStatement().use { it.execute("ROLLBACK") }
                }
            }

            assertFailsWith<IllegalStateException> {
                t.transaction {
                    driver.exec("INSERT INTO t VALUES (1)")
                    error("boom")
                }
            }
            assertEquals(0L, driver.count(), "the next transaction did not roll back")

            var probe: Boolean? = null
            var committed = false
            t.transaction {
                afterCommit { committed = true }
                driver.count()
                probe = otherCanTakeWriteLock(file)
            }
            assertEquals(false, probe, "the next transaction did not take the write lock")
            assertTrue(committed, "afterCommit did not run")
            assertTrue(otherCanTakeWriteLock(file))
        } finally {
            driver.close()
        }
    }

    @Test
    fun listenersAreStillNotified() {
        val file = tempDb()
        val driver = newDriver(file)
        try {
            var notified = 0
            val listener = Query.Listener { notified++ }
            driver.addListener("t", listener = listener)
            driver.notifyListeners("t")
            driver.removeListener("t", listener = listener)
            driver.notifyListeners("t")
            assertEquals(1, notified)
        } finally {
            driver.close()
        }
    }

    @Test
    fun theProductionDriverBeginsImmediately() {
        val file = tempDb()
        val driver = DatabaseDriverFactory().createDriver(file)
        try {
            var probe: Boolean? = null
            transacter(driver).transaction {
                driver.executeQuery(null, "SELECT COUNT(*) FROM feeds", { QueryResult.Value(Unit) }, 0)
                probe = otherCanTakeWriteLock(file)
            }
            assertFalse(probe!!)
        } finally {
            driver.close()
        }
    }

    private companion object {
        const val SQLITE_BUSY = 5
    }
}
