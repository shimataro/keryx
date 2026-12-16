package works.merc.keryx.app.data.local

import co.touchlab.sqliter.DatabaseConnection
import co.touchlab.sqliter.DatabaseManager

/**
 * A [DatabaseManager] whose connections take the database's write lock as each transaction begins,
 * the Apple counterpart of the desktop `ImmediateTransactionSqliteDriver`.
 *
 * SQLiter begins every transaction with a plain (deferred) `BEGIN`. A deferred transaction that
 * reads before it writes holds a SHARED lock and must upgrade it at its first write; when another
 * connection (a sync merge's) holds the write lock at that moment, SQLite returns `SQLITE_BUSY` at
 * once without calling the busy handler, so `busy_timeout` never applies. SQLiter keeps its own
 * transaction state around `beginTransaction` / `endTransaction`, so the `BEGIN` cannot be replaced by
 * `BEGIN IMMEDIATE`; instead [lockStatement] runs right after it and takes the lock the same way.
 *
 * Only connections that begin transactions are affected: the driver's read-only reader connections
 * never do. The schema's create/upgrade runs inside SQLiter on its own connection, before any
 * connection is handed out here.
 *
 * @param lockStatement A statement that takes the write lock and changes nothing
 * ([TAKE_WRITE_LOCK_SQL]).
 */
internal class ImmediateTransactionDatabaseManager(
    private val inner: DatabaseManager,
    private val lockStatement: String,
) : DatabaseManager by inner {
    override fun createMultiThreadedConnection(): DatabaseConnection =
        ImmediateTransactionConnection(inner.createMultiThreadedConnection(), lockStatement)

    override fun createSingleThreadedConnection(): DatabaseConnection =
        ImmediateTransactionConnection(inner.createSingleThreadedConnection(), lockStatement)
}

private class ImmediateTransactionConnection(
    private val inner: DatabaseConnection,
    private val lockStatement: String,
) : DatabaseConnection by inner {
    override fun beginTransaction() {
        inner.beginTransaction()
        try {
            inner.rawExecSql(lockStatement)
        } catch (e: Throwable) {
            // Not marked successful, so this rolls the transaction back and clears SQLiter's state;
            // a failure here must not hide the one being thrown.
            runCatching { inner.endTransaction() }.exceptionOrNull()?.let(e::addSuppressed)
            throw e
        }
    }
}
