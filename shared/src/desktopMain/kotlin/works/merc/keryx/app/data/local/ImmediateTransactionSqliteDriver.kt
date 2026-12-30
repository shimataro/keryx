package works.merc.keryx.app.data.local

import app.cash.sqldelight.Query
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.ConnectionManager
import app.cash.sqldelight.driver.jdbc.JdbcDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.sql.Connection
import java.util.Properties

/**
 * SQLDelight's JVM SQLite driver, except that every outermost transaction begins with
 * `BEGIN IMMEDIATE` instead of `JdbcSqliteDriver`'s plain (deferred) `BEGIN TRANSACTION`, and that a file
 * database's connections are kept open between statements ([SqliteConnectionPool]) instead of one being opened for each.
 *
 * A deferred transaction that reads before it writes holds a SHARED lock and must upgrade it to
 * RESERVED at its first write. When another connection holds the write lock at that moment, SQLite
 * returns `SQLITE_BUSY` at once without calling the busy handler (waiting could deadlock), so
 * `busy_timeout` never applies and the failure escapes the transaction. Taking the write lock up
 * front turns every such conflict into an ordinary wait that `busy_timeout` covers. Android's
 * `ImmediateTransactionAndroidDriver` begins its transactions this way too.
 *
 * `JdbcSqliteDriver` is final and its connection manager is private, so this driver wraps one and
 * forwards to it what stays its own: the listener bookkeeping, how a transaction ends, and an in-memory
 * database's single connection.
 *
 * Two statements outside a transaction can run on different connections, and a connection keeps what a statement set on it.
 * So nothing bound to a connection — an `ATTACH`, a `PRAGMA` that sets the connection
 * (`user_version` is the file's), a `BEGIN` of the caller's own — may go through this driver:
 * such work opens a connection of its own ([works.merc.keryx.app.platform.DatabaseMerger]), and a setting every connection
 * needs goes into [properties][sqliteConnectionProperties]. A temporary table may, inside one transaction that also drops it.
 *
 * @param url The JDBC URL, as for [JdbcSqliteDriver].
 * @param properties The connection properties, as for [JdbcSqliteDriver].
 */
class ImmediateTransactionSqliteDriver(url: String, properties: Properties = Properties()) : JdbcDriver() {
    private val inner = JdbcSqliteDriver(url, properties)

    /** `null` for an in-memory database, whose one connection [inner] holds. */
    private val pool = SqliteConnectionPool.forFile(url, properties)

    /** Each thread's transaction on a file database; [inner] would close the connection of one that ends. */
    private val transactions = ThreadLocal<ConnectionManager.Transaction>()

    override fun getConnection(): Connection = pool?.acquire() ?: inner.getConnection()

    override fun closeConnection(connection: Connection) = if (pool != null) pool.release() else inner.closeConnection(connection)

    /** An outermost transaction holds the connection [JdbcDriver.newTransaction] got for it until it is cleared here. */
    override var transaction: ConnectionManager.Transaction?
        get() = if (pool != null) transactions.get() else inner.transaction
        set(value) {
            if (pool == null) {
                inner.transaction = value
                return
            }
            val ended = value == null && transactions.get() != null
            if (value == null) transactions.remove() else transactions.set(value)
            if (ended) pool.release()
        }

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> = holdingConnection { super.execute(identifier, sql, parameters, binders) }

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> = holdingConnection { super.executeQuery(identifier, sql, mapper, parameters, binders) }

    /** Runs [statement] on a connection held around it, so that one it fails on is known as such before any other thread can get it. */
    private inline fun <T> holdingConnection(statement: () -> T): T {
        if (pool == null) return statement()
        pool.acquire()
        try {
            return discardingOnFailure(statement)
        } finally {
            pool.release()
        }
    }

    /** Has the thread's connection closed rather than used again when [block] fails. */
    private inline fun <T> discardingOnFailure(block: () -> T): T =
        try {
            block()
        } catch (e: Throwable) {
            pool?.discard()
            throw e
        }

    /**
     * Begins with `BEGIN IMMEDIATE`. [JdbcDriver.newTransaction] registers the new transaction on this
     * thread before calling this, and nothing unregisters it when this throws (a busy database past
     * `busy_timeout`), so the failure clears it here: left behind, every later transaction on the
     * thread would run inside it without a `BEGIN`. It is only called for an outermost transaction,
     * so `null` is the state to restore; clearing it also gives up a file database's connection, which is closed.
     */
    override fun Connection.beginTransaction() {
        try {
            discardingOnFailure { prepareStatement("BEGIN IMMEDIATE TRANSACTION").use { it.execute() } }
        } catch (e: Throwable) {
            runCatching { transaction = null }.exceptionOrNull()?.let(e::addSuppressed)
            throw e
        }
    }

    /**
     * A `COMMIT` SQLite refuses with `SQLITE_BUSY` leaves the transaction open, so it is rolled back here and not only by closing the
     * connection: a query this transaction ran inside of still uses that, and what its thread writes meanwhile would
     * be lost with the transaction, and the write lock held until then.
     */
    override fun Connection.endTransaction() = discardingOnFailure {
        try {
            with(inner) { this@endTransaction.endTransaction() }
        } catch (e: Throwable) {
            runCatching { with(inner) { this@endTransaction.rollbackTransaction() } }.exceptionOrNull()?.let(e::addSuppressed)
            throw e
        }
    }

    override fun Connection.rollbackTransaction() =
        discardingOnFailure { with(inner) { this@rollbackTransaction.rollbackTransaction() } }

    override fun addListener(vararg queryKeys: String, listener: Query.Listener) =
        inner.addListener(queryKeys = queryKeys, listener = listener)

    override fun removeListener(vararg queryKeys: String, listener: Query.Listener) =
        inner.removeListener(queryKeys = queryKeys, listener = listener)

    override fun notifyListeners(vararg queryKeys: String) = inner.notifyListeners(queryKeys = queryKeys)

    override fun close() {
        pool?.close()
        inner.close()
    }
}
