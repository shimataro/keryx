package works.merc.keryx.app

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import works.merc.keryx.app.platform.TransportConnection

/** The size of Android's `CursorWindow`: a row that is larger cannot be read there. */
private const val CURSOR_WINDOW_BYTES = 2L * 1024 * 1024

/** Fails a query as Android does when the columns read of one row do not fit its `CursorWindow`; [beforeQuery] gets every query first. */
internal class CursorWindowDriver(private val delegate: SqlDriver, var beforeQuery: (String) -> Unit = {}) : SqlDriver by delegate {
    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> {
        beforeQuery(sql)
        return delegate.executeQuery(identifier, sql, { mapper(WindowedCursor(it)) }, parameters, binders)
    }

    private class WindowedCursor(private val delegate: SqlCursor) : SqlCursor by delegate {
        private var bytes = 0L

        override fun next(): QueryResult<Boolean> {
            bytes = 0
            return delegate.next()
        }

        override fun getString(index: Int): String? = delegate.getString(index)?.also { count(it.encodeToByteArray().size) }
        override fun getBytes(index: Int): ByteArray? = delegate.getBytes(index)?.also { count(it.size) }

        private fun count(size: Int) {
            bytes += size
            check(bytes <= CURSOR_WINDOW_BYTES) { "Row too big to fit into CursorWindow" }
        }
    }
}

/** [CursorWindowDriver] for a [TransportConnection]. */
internal class CursorWindowConnection(private val delegate: TransportConnection) : TransportConnection by delegate {
    override fun queryRows(sql: String): List<List<String?>> = delegate.queryRows(sql).onEach { row ->
        check(row.sumOf { it?.length?.toLong() ?: 0L } <= CURSOR_WINDOW_BYTES) { "Row too big to fit into CursorWindow" }
    }
}
