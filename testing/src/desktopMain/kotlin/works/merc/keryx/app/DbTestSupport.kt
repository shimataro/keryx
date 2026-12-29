package works.merc.keryx.app

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import works.merc.keryx.app.data.local.FtsManager
import works.merc.keryx.app.data.local.ImmediateTransactionSqliteDriver
import works.merc.keryx.app.data.local.sqliteConnectionProperties
import works.merc.keryx.app.data.local.db.KeryxDatabase
import java.io.File
import kotlin.io.path.createTempDirectory

/**
 * A transparent [SqlDriver] delegate that counts how often an article-list query
 * (`watchAll` / `watchStarred` / `watchByFeed` / `watchByTag` / `watchByFolder`) is executed, so a
 * test can assert that a purely display-level change (sort, unread-only, selection) does not
 * re-execute it.
 *
 * Identified by projecting `is_starred` while ordering by `published_at DESC`. The ordering
 * separates these five from the by-id fetches (`getById` / `getListRowsByIds`, which have no
 * ORDER BY) and from the FTS search (which orders by rank); the projected column separates them
 * from the unread-count aggregates, which select `ft.tag_id` / `f.folder_id` and must still re-run
 * on a read-state change. `softDeleteExpired` matches both conditions but goes through `execute`,
 * not `executeQuery`, so it never reaches this counter.
 *
 * Keep this in step with the list queries' projection in `articles.sq`: the previous sentinel used
 * `thumbnail_url`, and when that column was dropped from the projection the counter silently stayed
 * at zero, which would have made every "must not re-query" assertion pass vacuously.
 */
class CountingSqlDriver(private val delegate: SqlDriver) : SqlDriver {
    var listQueryExecutions = 0
        private set

    /**
     * How many `UPDATE feeds` statements were executed. The article-list query is registered against
     * `feeds` as well as `articles` (it joins them), so every feeds write re-runs it — which is why
     * a refresh that changes nothing must not write.
     */
    var feedUpdates = 0
        private set

    /**
     * How many single-row `getById` fetches ran — the shape an N+1 shows up as. Matched on the
     * trailing clause, not the projection: SQLDelight expands `SELECT *` into explicit columns, so
     * a `startsWith("SELECT * ...")` sentinel would silently never match. `WHERE id = ?` separates
     * it from `getListRowsByIds` and `aliveFlagsIn`, which both use `WHERE id IN`. `getByIdResolved`
     * (the same fetch, resolving an id a feed merge moved) counts too.
     */
    var articleGetByIdExecutions = 0
        private set

    /**
     * Executes a SQL query while recording article-list and single-article query executions.
     *
     * @param identifier The query identifier.
     * @param sql The SQL statement to execute.
     * @param mapper Maps the query cursor to a result.
     * @param parameters The number of query parameters.
     * @param binders Binds query parameters when provided.
     * @return The query result.
     */
    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (app.cash.sqldelight.db.SqlCursor) -> app.cash.sqldelight.db.QueryResult<R>,
        parameters: Int,
        binders: (app.cash.sqldelight.db.SqlPreparedStatement.() -> Unit)?,
    ): app.cash.sqldelight.db.QueryResult<R> {
        if (sql.contains("is_starred") && sql.contains("published_at DESC")) listQueryExecutions++
        if (sql.endsWith("FROM articles WHERE id = ?") || sql.contains("FROM articles\nWHERE id = COALESCE((SELECT id FROM articles WHERE id = ?)")) {
            articleGetByIdExecutions++
        }
        return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
    }

    /**
     * Executes a SQL statement using the delegated driver.
     */
    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (app.cash.sqldelight.db.SqlPreparedStatement.() -> Unit)?,
    ): app.cash.sqldelight.db.QueryResult<Long> {
        if (sql.startsWith("UPDATE feeds")) feedUpdates++
        return delegate.execute(identifier, sql, parameters, binders)
    }

    /**
 * Starts a new database transaction.
 *
 * @return The new database transaction.
 */
override fun newTransaction() = delegate.newTransaction()
    override fun currentTransaction() = delegate.currentTransaction()
    /**
         * Registers a listener for changes to the specified query keys.
         *
         * @param queryKeys The query keys whose changes trigger the listener.
         * @param listener The listener to register.
         */
        override fun addListener(vararg queryKeys: String, listener: app.cash.sqldelight.Query.Listener) =
        delegate.addListener(queryKeys = queryKeys, listener = listener)
    /**
         * Removes a listener from the specified query keys.
         *
         * @param queryKeys The query keys associated with the listener.
         * @param listener The listener to remove.
         */
        override fun removeListener(vararg queryKeys: String, listener: app.cash.sqldelight.Query.Listener) =
        delegate.removeListener(queryKeys = queryKeys, listener = listener)
    /**
 * Notifies registered listeners for the specified query keys.
 *
 * @param queryKeys The query keys associated with the changed data.
 */
override fun notifyListeners(vararg queryKeys: String) = delegate.notifyListeners(queryKeys = queryKeys)
    override fun close() = delegate.close()
}

/** An in-memory KeryxDatabase for tests, with the schema applied. */
fun inMemoryDb(): Pair<SqlDriver, KeryxDatabase> {
    val driver = ImmediateTransactionSqliteDriver(JdbcSqliteDriver.IN_MEMORY, sqliteConnectionProperties())
    KeryxDatabase.Schema.create(driver)
    return driver to KeryxDatabase(driver)
}

/**
 * Creates a file-backed SQLite database, e.g. for merge tests or for a UI-fixture test whose
 * gesture-triggered write must run on a real per-thread connection instead of [inMemoryDb]'s
 * single shared one (see [FeedListDragTest][works.merc.keryx.app.ui.home.FeedListDragTest]'s
 * `dragsAFeedAboveAnotherAndPersistsTheNewOrder` for why).
 *
 * @param foreignKeys Whether to enforce foreign keys. Defaults to `false`, matching production's
 * properties minus foreign_keys: the merge tests seed states that FK enforcement forbids on
 * purpose — an article whose feed is missing, a feed_tag whose tag is missing, a feed pointing at
 * an absent folder — because those are exactly what MergeSql's EXISTS/NOT EXISTS guards exist to
 * skip when a cloud DB written by another device or version carries them. Pass `true` for a test
 * that needs full production-parity connection properties without deliberately violating FKs. The
 * production configuration (foreign_keys included) is covered against a real file DB by
 * SqliteConnectionPropertiesTest.
 * @return A triple containing the temporary database file, SQL driver, and initialized database.
 */
fun fileDb(foreignKeys: Boolean = false): Triple<File, SqlDriver, KeryxDatabase> {
    val file = File.createTempFile("keryx-test-", ".db").apply { deleteOnExit() }
    val properties = sqliteConnectionProperties().apply { if (!foreignKeys) remove("foreign_keys") }
    val driver = ImmediateTransactionSqliteDriver("jdbc:sqlite:${file.absolutePath}", properties)
    KeryxDatabase.Schema.create(driver)
    return Triple(file, driver, KeryxDatabase(driver))
}

/**
 * Creates an FtsManager for the supplied SQL driver.
 *
 * @return The configured FtsManager.
 */
fun ftsManager(driver: SqlDriver): FtsManager = FtsManager(driver)

/**
     * Creates an [FtsManager] with its search index created and backfilled.
     *
     * @param driver The SQL driver used by the manager.
     * @return An [FtsManager] with an initialized search index.
     */
fun ftsManagerIndexed(driver: SqlDriver): FtsManager =
    FtsManager(driver).also { manager -> runBlocking { manager.ensureIndexed() } }

/**
 * Inserts a feed (satisfies the articles → feeds FK). If [folderId] is non-null, callers must
 * have already inserted that folder (e.g. via [insertFolder]) — `upsert` itself never touches
 * `folder_id` (see `feeds.sq`), so this calls `updateFolder` separately after the `upsert`.
 */
fun KeryxDatabase.insertFeed(
    id: String,
    now: Long = 0L,
    url: String = "https://feed/$id",
    deletedAt: Long? = null,
    folderId: String? = null,
    sortOrder: Long = 0L,
) {
    feedsQueries.upsert(
        id = id, url = url, site_url = null, title = "Feed $id", description = null,
        favicon_url = null, custom_title = null, deleted_at = deletedAt, updated_at = now, created_at = now,
        sort_order = sortOrder,
    )
    if (folderId != null) {
        feedsQueries.updateFolder(folderId = folderId, updatedAt = now, folderUpdatedAt = now, id = id)
    }
    // A deleted fixture carries its subscription-state timestamp (deleted_updated_at), matching
    // what unsubscribeFeed does, so merge tests resolve deleted_at by that field.
    if (deletedAt != null) {
        feedsQueries.softDelete(deletedAt, now, deletedAt, id)
    }
}

/**
 * Writes [feedId]'s device-local fetch state (`feed_fetch_state`) directly, replacing any row it
 * has. The feed must already exist (the table's FK).
 */
fun SqlDriver.setFeedFetchState(
    feedId: String,
    etag: String? = null,
    lastModified: String? = null,
    errorCount: Long = 0,
    lastError: String? = null,
) {
    execute(
        null,
        "INSERT OR REPLACE INTO feed_fetch_state (feed_id, etag, last_modified, error_count, last_error) VALUES (?, ?, ?, ?, ?)",
        5,
    ) {
        bindString(0, feedId)
        bindString(1, etag)
        bindString(2, lastModified)
        bindLong(3, errorCount)
        bindString(4, lastError)
    }
}

/** Inserts a folder. */
fun KeryxDatabase.insertFolder(id: String, name: String, now: Long = 0L, deletedAt: Long? = null, sortOrder: Long = 0L) {
    foldersQueries.upsert(
        id = id, name = name, sort_order = sortOrder,
        deleted_at = deletedAt, updated_at = now, created_at = now,
    )
}

/** Inserts a tag. */
fun KeryxDatabase.insertTag(id: String, name: String, now: Long = 0L, deletedAt: Long? = null, sortOrder: Long = 0L, color: String? = null) {
    tagsQueries.upsert(
        id = id, name = name, color = color, sort_order = sortOrder,
        deleted_at = deletedAt, updated_at = now, created_at = now,
    )
}

/**
 * Stores [etag] / [lastModified] as the validators of the feed [feedId] (a stale id resolves), as
 * if they had been fetched from [url] — the url the feed holds now when it is not given. Writes nothing
 * for a feed that does not exist, or that holds another url than [url]. Pass [url] from inside a
 * transaction that must not read before its first write (SQLite's deferred BEGIN).
 */
fun KeryxDatabase.putValidators(feedId: String, etag: String?, lastModified: String?, url: String? = null) {
    val fetchedFrom = url ?: feedsQueries.getByIdResolved(feedId).executeAsOneOrNull()?.url ?: return
    feed_fetch_stateQueries.upsertValidators(etag = etag, last_modified = lastModified, feed_id = feedId, url = fetchedFrom)
}

/** Attaches (or updates) a feed-tag link. */
fun KeryxDatabase.insertFeedTag(feedId: String, tagId: String, now: Long = 0L, deletedAt: Long? = null) {
    feed_tagsQueries.upsert(feed_id = feedId, tag_id = tagId, deleted_at = deletedAt, updated_at = now)
}

/** Sets a global_settings key. */
fun KeryxDatabase.insertGlobalSetting(key: String, value: String, now: Long = 0L) {
    global_settingsQueries.upsert(key = key, value_ = value, updated_at = now)
}

/**
 * Sets an article's soft-deletion timestamps for test fixtures.
 *
 * Passing `null` for `deletedAt` clears the deletion state. When omitted, `deletedUpdatedAt`
 * uses the same value as `deletedAt`.
 *
 * @param id The article identifier.
 * @param deletedAt The soft-deletion timestamp, or `null` to clear it.
 * @param deletedUpdatedAt The timestamp for the deletion-state update.
 * @param deletedCachedAt The `cached_at` the deletion was judged by, or `null` when unknown.
 */
fun SqlDriver.stampArticleDeleted(
    id: String,
    deletedAt: Long?,
    deletedUpdatedAt: Long? = deletedAt,
    deletedCachedAt: Long? = null,
) {
    execute(null, "UPDATE articles SET deleted_at = ?, deleted_updated_at = ?, deleted_cached_at = ? WHERE id = ?", 4) {
        bindLong(0, deletedAt)
        bindLong(1, deletedUpdatedAt)
        bindLong(2, deletedCachedAt)
        bindString(3, id)
    }
}

/**
 * Plays another writer — a sync merge, or a create running elsewhere — that inserts a row named
 * [name] into [table] (`folders` or `tags`) under [otherId] right after the first lookup by name on
 * that table this driver runs. The insert carries its own guard (nothing is inserted while a row of
 * that name exists), so it only lands when the lookup came before the caller's own write: exactly the
 * window a create that looks the name up and then writes would race.
 */
class SameNameInsertingDriver(
    private val delegate: SqlDriver,
    private val table: String,
    private val name: String,
    private val otherId: String,
) : SqlDriver by delegate {
    /** Whether the lookup has been seen and the insert attempted. */
    var fired = false
        private set

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (app.cash.sqldelight.db.SqlCursor) -> app.cash.sqldelight.db.QueryResult<R>,
        parameters: Int,
        binders: (app.cash.sqldelight.db.SqlPreparedStatement.() -> Unit)?,
    ): app.cash.sqldelight.db.QueryResult<R> {
        val result = delegate.executeQuery(identifier, sql, mapper, parameters, binders)
        if (!fired && sql.contains("FROM $table WHERE name = ?")) {
            fired = true
            val columns = if (table == "tags") "id, name, color, sort_order, deleted_at, updated_at, created_at" else "id, name, sort_order, deleted_at, updated_at, created_at"
            val values = if (table == "tags") "?, ?, NULL, 0, NULL, 1, 1" else "?, ?, 0, NULL, 1, 1"
            delegate.execute(
                null,
                "INSERT INTO $table ($columns) SELECT $values WHERE NOT EXISTS (SELECT 1 FROM $table WHERE name = ?)",
                3,
            ) {
                bindString(0, otherId)
                bindString(1, name)
                bindString(2, name)
            }
        }
        return result
    }
}

/**
 * Re-keys the tag [oldId] onto [newId] the way a sync merge does when it moves a row onto another id
 * of the same identity: the row is copied under [newId], its `feed_tags` links move with it, the move
 * is recorded in `ks_id_remap` ([IdRemapSql.record], chains folded), and the old row is deleted —
 * one transaction, foreign keys satisfied throughout. For tests of what holds a tag id across such a
 * re-key; [newId] must not exist yet. [beforeNotify] runs after the commit and before the observing
 * queries are re-run — where a merge publishes the re-key.
 */
fun SqlDriver.rekeyTagForTest(oldId: String, newId: String, beforeNotify: () -> Unit = {}) = rekeyForTest(
    table = "tags",
    kind = "tag",
    columns = "name, color, sort_order, deleted_at, updated_at, created_at, name_updated_at, color_updated_at, sort_order_updated_at, v2_id",
    moveChildren = listOf("UPDATE feed_tags SET tag_id = ? WHERE tag_id = ?"),
    oldId = oldId,
    newId = newId,
    beforeNotify = beforeNotify,
)

/**
 * As [rekeyTagForTest], for the folder [oldId]. As in a merge, its feeds' raw assignments
 * (`ks_feed_folder_raw.folder_id`) are left on [oldId]: the remap is recorded before the old row is
 * deleted, and the remap triggers resolve `feeds.folder_id` onto [newId] — so nothing references the
 * old row by the time it goes.
 */
fun SqlDriver.rekeyFolderForTest(oldId: String, newId: String, beforeNotify: () -> Unit = {}) = rekeyForTest(
    table = "folders",
    kind = "folder",
    columns = "name, sort_order, deleted_at, updated_at, created_at, name_updated_at, sort_order_updated_at, v2_id",
    moveChildren = emptyList(),
    oldId = oldId,
    newId = newId,
    beforeNotify = beforeNotify,
)

/**
 * Folds the feed [oldId] into the existing feed [newId] the way a feed merge leaves them (for tests
 * outside `:shared`, which cannot reach `FeedIdentitySql`): [oldId]'s articles, tag links and folder
 * record move to [newId] (its fetch state is dropped), the move is recorded in `ks_id_remap`
 * ([IdRemapSql.record], kind `feed`), and the old row is deleted — one transaction. The articles keep
 * their ids, so the fixture must not give both feeds an article of the same guid. [beforeNotify] runs
 * after the commit and before the observing queries are re-run — where a merge publishes the re-key.
 */
fun SqlDriver.mergeFeedForTest(oldId: String, newId: String, beforeNotify: () -> Unit = {}) {
    object : app.cash.sqldelight.TransacterImpl(this) {}.transaction {
        fun run(sql: String) = execute(null, sql, 2) {
            bindString(0, newId)
            bindString(1, oldId)
        }
        run("UPDATE articles SET feed_id = ? WHERE feed_id = ?")
        run("INSERT OR IGNORE INTO feed_tags (feed_id, tag_id, deleted_at, updated_at) SELECT ?, tag_id, deleted_at, updated_at FROM feed_tags WHERE feed_id = ?")
        execute(null, "DELETE FROM feed_tags WHERE feed_id = ?", 1) { bindString(0, oldId) }
        execute(null, "DELETE FROM feed_fetch_state WHERE feed_id = ?", 1) { bindString(0, oldId) }
        execute(null, "DELETE FROM ks_feed_folder_raw WHERE feed_id = ?", 1) { bindString(0, oldId) }
        works.merc.keryx.app.domain.IdRemapSql.record(this@mergeFeedForTest, "feed", oldId, newId)
        execute(null, "DELETE FROM feeds WHERE id = ?", 1) { bindString(0, oldId) }
    }
    beforeNotify()
    notifyListeners("feeds", "articles", "feed_tags", "feed_fetch_state")
}

private fun SqlDriver.rekeyForTest(
    table: String,
    kind: String,
    columns: String,
    moveChildren: List<String>,
    oldId: String,
    newId: String,
    beforeNotify: () -> Unit,
) {
    object : app.cash.sqldelight.TransacterImpl(this) {}.transaction {
        execute(null, "INSERT INTO $table (id, $columns) SELECT ?, $columns FROM $table WHERE id = ?", 2) {
            bindString(0, newId)
            bindString(1, oldId)
        }
        for (sql in moveChildren) {
            execute(null, sql, 2) {
                bindString(0, newId)
                bindString(1, oldId)
            }
        }
        // Recorded before the delete, as the merge's `recordMoves` precedes its delete: a folder's
        // remap triggers move the resolved `feeds.folder_id` off the old row first.
        works.merc.keryx.app.domain.IdRemapSql.record(this@rekeyForTest, kind, oldId, newId)
        execute(null, "DELETE FROM $table WHERE id = ?", 1) { bindString(0, oldId) }
    }
    // The raw statements bypass SQLDelight's query notifications; re-run the observing queries as a
    // merge's commit would — after [beforeNotify], as a merge publishes the re-keys (`DeltaSync`)
    // before it notifies, so a test can play that order.
    beforeNotify()
    notifyListeners(table, "feed_tags", "feeds", "articles")
}

/** A folder of its own for whatever would otherwise use the app's real one, removed with all it holds when the tests end. */
fun emptyTempDir(): String {
    val dir = createTempDirectory("keryx-test").toFile()
    Runtime.getRuntime().addShutdownHook(Thread { dir.deleteRecursively() })
    return dir.path
}
