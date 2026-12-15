package works.merc.keryx.app.data.local

import app.cash.sqldelight.Query
import app.cash.sqldelight.driver.jdbc.ConnectionManager
import app.cash.sqldelight.driver.jdbc.JdbcDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.sql.Connection
import java.util.Properties

/**
 * SQLDelight's JVM SQLite driver, except that every outermost transaction begins with
 * `BEGIN IMMEDIATE` instead of `JdbcSqliteDriver`'s plain (deferred) `BEGIN TRANSACTION`.
 *
 * A deferred transaction that reads before it writes holds a SHARED lock and must upgrade it to
 * RESERVED at its first write. When another connection holds the write lock at that moment, SQLite
 * returns `SQLITE_BUSY` at once without calling the busy handler (waiting could deadlock), so
 * `busy_timeout` never applies and the failure escapes the transaction. Taking the write lock up
 * front turns every such conflict into an ordinary wait that `busy_timeout` covers. Android's
 * driver begins its transactions this way too (`beginTransactionNonExclusive`).
 *
 * `JdbcSqliteDriver` is final and its connection manager is private, so this driver wraps one and
 * forwards everything to it except [beginTransaction], which [JdbcDriver.newTransaction] calls on
 * this driver. The connection handling (a connection per thread, closed outside a transaction) and
 * the listener bookkeeping stay `JdbcSqliteDriver`'s own.
 *
 * @param url The JDBC URL, as for [JdbcSqliteDriver].
 * @param properties The connection properties, as for [JdbcSqliteDriver].
 */
class ImmediateTransactionSqliteDriver(url: String, properties: Properties = Properties()) : JdbcDriver() {
    private val inner = JdbcSqliteDriver(url, properties)

    override fun getConnection(): Connection = inner.getConnection()

    override fun closeConnection(connection: Connection) = inner.closeConnection(connection)

    override var transaction: ConnectionManager.Transaction?
        get() = inner.transaction
        set(value) {
            inner.transaction = value
        }

    /**
     * Begins with `BEGIN IMMEDIATE`. [JdbcDriver.newTransaction] registers the new transaction on this
     * thread before calling this, and nothing unregisters it when this throws (a busy database past
     * `busy_timeout`), so the failure clears it here: left behind, every later transaction on the
     * thread would run inside it without a `BEGIN`. It is only called for an outermost transaction,
     * so `null` is the state to restore; clearing it also closes a file database's connection.
     */
    override fun Connection.beginTransaction() {
        try {
            prepareStatement("BEGIN IMMEDIATE TRANSACTION").use { it.execute() }
        } catch (e: Throwable) {
            runCatching { transaction = null }.exceptionOrNull()?.let(e::addSuppressed)
            throw e
        }
    }

    override fun Connection.endTransaction() = with(inner) { this@endTransaction.endTransaction() }

    override fun Connection.rollbackTransaction() = with(inner) { this@rollbackTransaction.rollbackTransaction() }

    override fun addListener(vararg queryKeys: String, listener: Query.Listener) =
        inner.addListener(queryKeys = queryKeys, listener = listener)

    override fun removeListener(vararg queryKeys: String, listener: Query.Listener) =
        inner.removeListener(queryKeys = queryKeys, listener = listener)

    override fun notifyListeners(vararg queryKeys: String) = inner.notifyListeners(queryKeys = queryKeys)

    override fun close() = inner.close()
}
