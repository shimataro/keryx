package works.merc.keryx.app.data.local

import app.cash.sqldelight.db.SqlDriver
import works.merc.keryx.app.data.local.db.KeryxDatabase
import java.io.File
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DatabaseDriverFactoryTest {

    private fun tempDb(): File = File.createTempFile("keryx-factory-", ".db").apply { deleteOnExit() }

    private fun userVersion(file: File): Long =
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
            conn.createStatement().use { st -> st.executeQuery("PRAGMA user_version").use { it.getLong(1) } }
        }

    private fun tableNames(file: File): Set<String> =
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'").use { rs ->
                    buildSet { while (rs.next()) add(rs.getString(1)) }
                }
            }
        }

    private fun setUserVersion(file: File, version: Long) {
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
            conn.createStatement().use { it.execute("PRAGMA user_version = $version") }
        }
    }

    /** How often [DatabaseDriverFactory.createDriver] closed the driver it made for [file], having failed with [E]. */
    private inline fun <reified E : Throwable> closesOnFailure(file: File): Int {
        var closes = 0
        assertFailsWith<E> {
            DatabaseDriverFactory().createDriver(file) { url, properties ->
                val real = ImmediateTransactionSqliteDriver(url, properties)
                object : SqlDriver by real {
                    override fun close() {
                        closes++
                        real.close()
                    }
                }
            }
        }
        return closes
    }

    @Test
    fun freshFileIsCreatedAtTheCurrentVersion() {
        val file = tempDb()
        DatabaseDriverFactory().createDriver(file).close()
        assertEquals(KeryxDatabase.Schema.version, userVersion(file))
        assertTrue("articles" in tableNames(file))
    }

    @Test
    fun currentVersionFileOpensUnchanged() {
        val file = tempDb()
        DatabaseDriverFactory().createDriver(file).close()
        DatabaseDriverFactory().createDriver(file).close()
        assertEquals(KeryxDatabase.Schema.version, userVersion(file))
    }

    @Test
    fun newerVersionFileIsRefusedWithoutBeingWritten() {
        val file = tempDb()
        val newer = KeryxDatabase.Schema.version + 1
        setUserVersion(file, newer)

        val e = assertFailsWith<DatabaseTooNewException> { DatabaseDriverFactory().createDriver(file) }

        assertEquals(newer, e.databaseVersion)
        assertEquals(KeryxDatabase.Schema.version, e.supportedVersion)
        // Neither created nor migrated: the version stamp and the (empty) table set are untouched.
        assertEquals(newer, userVersion(file))
        assertTrue(tableNames(file).isEmpty())
    }

    /** A startup that failed is tried again over the same file, by a driver of its own. */
    @Test
    fun aFileThatCouldNotBeOpenedOpensOnceItsFaultIsGone() {
        val file = tempDb()
        fun run(sql: String) = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
            conn.createStatement().use { it.execute(sql) }
        }
        run("CREATE TABLE articles (x INTEGER)") // in the way of the schema's own

        assertFailsWith<Exception> { DatabaseDriverFactory().createDriver(file) }
        assertEquals(0L, userVersion(file))
        assertEquals(setOf("articles"), tableNames(file), "rolled back whole")

        run("DROP TABLE articles") // needs every lock of the failed attempt to be gone
        DatabaseDriverFactory().createDriver(file).close()
        assertEquals(KeryxDatabase.Schema.version, userVersion(file))
    }

    // A driver left open holds its connection, but no lock, so opening the file again would not show it.

    @Test
    fun theDriverIsClosedWhenTheFileIsTooNew() {
        val file = tempDb()
        setUserVersion(file, KeryxDatabase.Schema.version + 1)
        assertEquals(1, closesOnFailure<DatabaseTooNewException>(file))
    }

    @Test
    fun theDriverIsClosedWhenTheSchemaCannotBeCreated() {
        val file = tempDb()
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
            conn.createStatement().use { it.execute("CREATE TABLE articles (x INTEGER)") } // in the way of the schema's own
        }
        assertEquals(1, closesOnFailure<SQLException>(file))
    }
}
