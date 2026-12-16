package works.merc.keryx.app.data.local

/**
 * A write that changes no row, run as a transaction's first statement where the transaction could
 * not be begun with `BEGIN IMMEDIATE` (SQLiter's own `BEGIN` on Apple, sqlite-jdbc's `autoCommit`
 * transaction in the desktop merge).
 *
 * A deferred transaction that reads before it writes must upgrade its SHARED lock at its first write,
 * and when another connection holds the write lock then, SQLite fails that upgrade with `SQLITE_BUSY`
 * at once, without the busy handler, so `busy_timeout` never applies. Run before anything else, this
 * write requests the lock while no SHARED lock is held, so the request waits out `busy_timeout` like
 * `BEGIN IMMEDIATE`'s would. `sync_merging` is in the current schema (it holds a row only inside a
 * merge, and no trigger fires on it).
 */
internal const val TAKE_WRITE_LOCK_SQL = "DELETE FROM main.sync_merging WHERE 0"
