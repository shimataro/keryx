package works.merc.keryx.app.data.local

import androidx.sqlite.db.SupportSQLiteOpenHelper
import app.cash.sqldelight.Transacter
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.android.AndroidSqliteDriver

/**
 * [AndroidSqliteDriver], with its transaction bookkeeping kept here so that a transaction that
 * fails to begin is never left registered on its thread.
 *
 * [AndroidSqliteDriver.newTransaction] registers the new transaction on the thread first and calls
 * `beginTransactionNonExclusive()` (`BEGIN IMMEDIATE`) after, with nothing to undo the registration
 * when that throws — a busy database past `busy_timeout`, say, while a sync merge holds the write
 * lock. Every later transaction on the thread would then take the leftover as its enclosing one and
 * run its statements in autocommit, with no rollback and no `afterCommit`. That driver is final and
 * keeps the registration private, so this driver begins the transaction before registering it, and
 * leaves everything else — statements, listeners, closing — to [inner]. The transaction itself
 * belongs to the thread's session in [openHelper]'s database, the same one [inner] runs statements on.
 *
 * @param openHelper The helper [inner] is built on.
 */
internal class ImmediateTransactionAndroidDriver(
    private val openHelper: SupportSQLiteOpenHelper,
    private val inner: AndroidSqliteDriver = AndroidSqliteDriver(openHelper),
) : SqlDriver by inner {
    private val transactions = ThreadLocal<Transacter.Transaction>()

    override fun newTransaction(): QueryResult<Transacter.Transaction> {
        val enclosing = transactions.get()
        // Begun before it is registered: a BEGIN that throws leaves the thread as it was.
        if (enclosing == null) openHelper.writableDatabase.beginTransactionNonExclusive()
        val transaction = Transaction(enclosing)
        transactions.set(transaction)
        return QueryResult.Value(transaction)
    }

    override fun currentTransaction(): Transacter.Transaction? = transactions.get()

    private inner class Transaction(
        override val enclosingTransaction: Transacter.Transaction?,
    ) : Transacter.Transaction() {
        override fun endTransaction(successful: Boolean): QueryResult<Unit> {
            try {
                if (enclosingTransaction == null) {
                    val database = openHelper.writableDatabase
                    if (successful) database.setTransactionSuccessful()
                    database.endTransaction()
                }
            } finally {
                // Unregistered even when the COMMIT throws, so the thread is never left inside it.
                transactions.set(enclosingTransaction)
            }
            return QueryResult.Unit
        }
    }
}
