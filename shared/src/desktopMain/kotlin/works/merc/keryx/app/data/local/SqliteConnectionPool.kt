package works.merc.keryx.app.data.local

import java.sql.Connection
import java.sql.DriverManager
import java.util.Properties

/** How many connections [SqliteConnectionPool] keeps open while nothing uses them. */
internal const val MAX_IDLE_CONNECTIONS = 4

/**
 * The connections of one database file, kept open between uses: opening one costs far more than a small statement, since
 * SQLite reads the whole schema anew on each.
 *
 * A connection belongs to the thread that acquired it until that thread has released it as often as it acquired it, so what a
 * thread does while it reads a cursor runs on the same connection and no other thread gets it meanwhile. Any number can be
 * in use at once; nothing ever waits for one.
 *
 * A connection on which anything failed must be reported with [discard]. It is closed instead of kept, since what it still holds is unknown: a
 * `COMMIT` refused with `SQLITE_BUSY` leaves its transaction open, and kept, it would hold the write lock for good.
 *
 * An idle connection holds no lock. It does keep whatever a statement set on it (a `PRAGMA`, an `ATTACH`, a temporary
 * table), for whichever thread uses it next: see [ImmediateTransactionSqliteDriver] for what may be run on it.
 *
 * @param open Opens a connection, with every property it must have.
 */
internal class SqliteConnectionPool(private val open: () -> Connection) {
    private class Lease(val connection: Connection) {
        var holds = 0
        var usable = true
    }

    private val leases = ThreadLocal<Lease>()

    /** Guarded by itself, as is [closed]. */
    private val idle = ArrayDeque<Connection>()
    private var closed = false

    /** This thread's connection, until a [release] for every call. */
    fun acquire(): Connection {
        val lease = leases.get() ?: Lease(synchronized(idle) { idle.removeLastOrNull() } ?: open()).also(leases::set)
        lease.holds++
        return lease.connection
    }

    /** Has this thread's connection closed at its last [release]. Does nothing when the thread has none. */
    fun discard() {
        leases.get()?.usable = false
    }

    /** Gives back one [acquire]; the last one hands the connection on, or closes it. */
    fun release() {
        val lease = checkNotNull(leases.get()) { "This thread has no connection to release" }
        if (--lease.holds > 0) return
        leases.remove()
        val kept = lease.usable && synchronized(idle) {
            (!closed && idle.size < MAX_IDLE_CONNECTIONS).also { if (it) idle.addLast(lease.connection) }
        }
        if (!kept) lease.connection.close()
    }

    /** Closes the idle connections now, and every other one once it is released. Later uses open and close one each. */
    fun close() {
        val unused = synchronized(idle) {
            closed = true
            idle.toList().also { idle.clear() }
        }
        unused.forEach(Connection::close)
    }

    companion object {
        /** The pool for the JDBC [url], or `null` when it names an in-memory database, which lives and dies with its one connection. */
        fun forFile(url: String, properties: Properties): SqliteConnectionPool? {
            // The same distinction as JdbcSqliteDriver's own.
            val path = url.substringBefore('?').substringAfter("jdbc:sqlite:")
            val inMemory = path.isEmpty() || path == ":memory:" || path == "file::memory:" || path.startsWith(":resource:") || "mode=memory" in url
            return if (inMemory) null else SqliteConnectionPool { DriverManager.getConnection(url, properties) }
        }
    }
}
