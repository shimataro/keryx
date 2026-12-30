package works.merc.keryx.app.data.local

import app.cash.sqldelight.Query
import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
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

    /** The connection the next statement of this thread would run on. */
    private fun ImmediateTransactionSqliteDriver.nextConnection(): Connection = getConnection().also(::closeConnection)

    private fun impatientDriver(file: File) = ImmediateTransactionSqliteDriver(
        url(file),
        sqliteConnectionProperties().apply { setProperty("busy_timeout", "0") },
    ).also { it.exec("CREATE TABLE t (x INTEGER)") }

    @Test
    fun statementsAndTransactionsUseTheSameConnectionAgain() {
        val driver = impatientDriver(tempDb())
        try {
            val first = driver.nextConnection()
            driver.exec("INSERT INTO t VALUES (1)")
            assertEquals(1L, driver.count())
            transacter(driver).transaction { driver.exec("INSERT INTO t VALUES (2)") }
            assertFailsWith<IllegalStateException> { transacter(driver).transaction { error("boom") } }
            assertSame(first, driver.nextConnection(), "a rollback the caller asked for is no failure of the connection")
        } finally {
            driver.close()
        }
    }

    /**
     * SQLite keeps a transaction open whose `COMMIT` it refuses with `SQLITE_BUSY`. Its connection used again would hold the
     * write lock for as long as the app runs.
     */
    @Test
    fun aCommitThatFailsLeavesNoLockAndNoTransactionBehind() {
        val file = tempDb()
        val driver = impatientDriver(file)
        try {
            val used = driver.nextConnection()
            DriverManager.getConnection(url(file)).use { reader ->
                reader.createStatement().use { statement ->
                    // An open read holds a SHARED lock: a writer may begin, but not commit.
                    statement.executeQuery("SELECT name FROM sqlite_master").use { rows ->
                        assertTrue(rows.next())
                        val e = assertFailsWith<SQLException> { transacter(driver).transaction { driver.exec("INSERT INTO t VALUES (1)") } }
                        assertEquals(SQLITE_BUSY, e.errorCode and 0xFF)
                    }
                }
            }
            assertNull(driver.transaction)
            assertTrue(used.isClosed)
            assertTrue(otherCanTakeWriteLock(file), "the refused commit still holds the write lock")
            assertEquals(0L, driver.count())
            transacter(driver).transaction { driver.exec("INSERT INTO t VALUES (2)") }
            assertEquals(1L, driver.count())
        } finally {
            driver.close()
        }
    }

    /** The query around it keeps the connection in use, so closing that comes too late for what the thread writes next. */
    @Test
    fun aCommitThatFailsInsideAQueryIsRolledBackAtOnce() {
        val file = tempDb()
        val driver = impatientDriver(file)
        try {
            driver.exec("CREATE TABLE u (x INTEGER)")
            // The outer query has read its last row, so only the other connection keeps the transaction from committing.
            driver.executeQuery(null, "SELECT COUNT(*) FROM u", { cursor ->
                while (cursor.next().value) Unit
                DriverManager.getConnection(url(file)).use { reader ->
                    reader.createStatement().use { statement ->
                        statement.executeQuery("SELECT name FROM sqlite_master").use { rows ->
                            assertTrue(rows.next())
                            assertFailsWith<SQLException> { transacter(driver).transaction { driver.exec("INSERT INTO t VALUES (1)") } }
                        }
                    }
                }
                assertTrue(otherCanTakeWriteLock(file), "the refused commit still holds the write lock")
                driver.exec("INSERT INTO t VALUES (2)")
                transacter(driver).transaction { driver.exec("INSERT INTO t VALUES (3)") }
                QueryResult.Unit
            }, 0)
            assertEquals(2L, driver.count(), "what was written after the refused commit")
        } finally {
            driver.close()
        }
    }

    @Test
    fun aConnectionAnythingFailedOnIsNotUsedAgain() {
        val file = tempDb()
        val driver = impatientDriver(file)
        try {
            fun givenUpBy(what: String, failing: () -> Unit) {
                val used = driver.nextConnection()
                failing()
                assertTrue(used.isClosed, what)
                assertNotSame(used, driver.nextConnection(), what)
            }
            givenUpBy("a statement") { assertFailsWith<SQLException> { driver.exec("INSERT INTO missing VALUES (1)") } }
            givenUpBy("a query") {
                assertFailsWith<IllegalStateException> { driver.executeQuery<Unit>(null, "SELECT 1", { error("mapper") }, 0) }
            }
            givenUpBy("a begin") {
                DriverManager.getConnection(url(file)).use { holder ->
                    holder.createStatement().use { it.execute("BEGIN IMMEDIATE") }
                    assertFailsWith<SQLException> { transacter(driver).transaction { driver.count() } }
                }
            }
            givenUpBy("a rollback") {
                assertFailsWith<Throwable> {
                    transacter(driver).transaction {
                        // Ends the transaction behind the driver's back, so its own ROLLBACK finds none.
                        driver.exec("ROLLBACK")
                        error("boom")
                    }
                }
            }
            assertNull(driver.transaction)
            assertTrue(otherCanTakeWriteLock(file))
        } finally {
            driver.close()
        }
    }

    /** A statement run while a cursor is read shares its connection, and its end must not hand that connection to another thread. */
    @Test
    fun aStatementInsideAQueryKeepsTheConnectionOfItsThread() {
        val driver = impatientDriver(tempDb())
        try {
            repeat(3) { driver.exec("INSERT INTO t VALUES ($it)") }
            var elsewhere: Connection? = null
            var outer: Connection? = null
            val read = driver.executeQuery(null, "SELECT x FROM t ORDER BY x", { cursor ->
                QueryResult.Value(
                    buildList {
                        while (cursor.next().value) {
                            assertEquals(3L, driver.count())
                            outer = driver.nextConnection()
                            thread { elsewhere = driver.nextConnection() }.join()
                            assertNotSame(outer, elsewhere)
                            add(cursor.getLong(0))
                        }
                    },
                )
            }, 0).value
            assertEquals(listOf<Long?>(0L, 1L, 2L), read)
        } finally {
            driver.close()
        }
    }

    /** The merge, the exports and another process write through connections of their own. */
    @Test
    fun aKeptConnectionSeesWhatAnotherOneChanged() {
        val file = tempDb()
        val driver = impatientDriver(file)
        try {
            driver.exec("INSERT INTO t VALUES (1)")
            assertEquals(1L, driver.count())
            val kept = driver.nextConnection()
            DriverManager.getConnection(url(file)).use { other ->
                other.createStatement().use {
                    it.execute("INSERT INTO t VALUES (2)")
                    it.execute("ALTER TABLE t ADD COLUMN y INTEGER DEFAULT 7")
                    it.execute("CREATE TABLE u (z INTEGER)")
                }
            }
            assertEquals(2L, driver.count())
            driver.exec("INSERT INTO u SELECT y FROM t")
            assertSame(kept, driver.nextConnection())
        } finally {
            driver.close()
        }
    }

    @Test
    fun closingTheDriverClosesItsConnections() {
        val driver = impatientDriver(tempDb())
        val kept = driver.nextConnection()
        driver.close()
        assertTrue(kept.isClosed)
    }

    private companion object {
        const val SQLITE_BUSY = 5
    }
}
