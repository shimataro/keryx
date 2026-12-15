package works.merc.keryx.app.platform

import works.merc.keryx.app.data.local.DatabaseDriverFactory
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The merge transaction holds main's write lock from its start ([DatabaseMerger.beginMergeTransaction]),
 * so a merge that reads main before writing it never has to upgrade its lock — the upgrade SQLite
 * fails with `SQLITE_BUSY` at once, without waiting out `busy_timeout`, while another connection
 * writes. The interleaving is forced: a connection that never waits tries to take the lock after the
 * merge transaction has only read.
 */
class MergeTransactionLockTest {

    private val file = File.createTempFile("keryx-merge-lock-", ".db").apply { deleteOnExit() }
    private val url = "jdbc:sqlite:${file.absolutePath}"

    init {
        DatabaseDriverFactory().createDriver(file).close()
    }

    private val connection: Connection = DriverManager.getConnection(url)

    @AfterTest
    fun tearDown() {
        connection.close()
    }

    private fun Connection.readMain() {
        createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM main.feeds").use { it.next() } }
    }

    private fun otherCanTakeWriteLock(): Boolean =
        DriverManager.getConnection(url, Properties().apply { setProperty("busy_timeout", "0") }).use { other ->
            try {
                other.createStatement().use { it.execute("BEGIN IMMEDIATE") }
                other.createStatement().use { it.execute("ROLLBACK") }
                true
            } catch (e: SQLException) {
                if ((e.errorCode and 0xFF) != SQLITE_BUSY) throw e
                false
            }
        }

    @Test
    fun theMergeTransactionHoldsTheWriteLockBeforeItsFirstWrite() {
        DatabaseMerger.beginMergeTransaction(connection)
        connection.readMain()
        assertEquals(false, otherCanTakeWriteLock())
        connection.rollback()
        connection.autoCommit = true
        assertTrue(otherCanTakeWriteLock(), "ending the transaction releases the lock")
    }

    @Test
    fun aPlainAutoCommitTransactionStartsDeferred() {
        // The shape beginMergeTransaction replaces: after only a read, the lock is still free, so the
        // merge's first write would have to upgrade.
        connection.autoCommit = false
        connection.readMain()
        assertEquals(true, otherCanTakeWriteLock())
        connection.rollback()
        connection.autoCommit = true
    }

    private companion object {
        const val SQLITE_BUSY = 5
    }
}
