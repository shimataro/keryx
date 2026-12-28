package works.merc.keryx.app.domain

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOne
import app.cash.sqldelight.coroutines.mapToOneOrNull
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlin.coroutines.CoroutineContext
import works.merc.keryx.app.core.ArticleBody
import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.HtmlText
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.MILLIS_PER_DAY
import works.merc.keryx.app.core.toDbFlag
import works.merc.keryx.app.data.local.FtsSearch
import works.merc.keryx.app.data.local.db.Articles
import works.merc.keryx.app.data.local.db.KeryxDatabase
import works.merc.keryx.app.data.remote.ParsedArticle

/**
 * Max ids bound into a single `id IN (...)` query. SQLite's default bound-parameter limit is 999;
 * 900 leaves headroom. Large id lists (search hits, mark-as-read snapshots) are chunked to this size.
 */
private const val ID_FETCH_CHUNK = 900

/**
 * Max ids per `updateReadStatusByIds` call: that statement binds its id list twice (the ids
 * themselves and their `ks_id_remap` entries), so it takes half of [ID_FETCH_CHUNK].
 */
private const val READ_BY_IDS_CHUNK = ID_FETCH_CHUNK / 2

/**
 * Runs [query] over these ids, deduplicated and split into [ID_FETCH_CHUNK]-sized chunks, and
 * collects every id it returns; empty (without querying) when there are no ids.
 */
private inline fun Collection<String>.queryIdsInChunks(query: (List<String>) -> List<String>): Set<String> {
    if (isEmpty()) return emptySet()
    return distinct().chunked(ID_FETCH_CHUNK).flatMapTo(HashSet()) { chunk -> query(chunk) }
}

private const val TAG = "ArticleRepository"

/**
 * The columns of an article that the list panes actually render, plus `created_at` as the sort
 * tie-break.
 *
 * A deliberately narrow view of [Articles]: the full row also carries `content`, `summary` and
 * `search_text`, i.e. the article body twice over, none of which the list shows. Loading those for
 * every row made a single list emission proportional to the whole corpus's text — and the list
 * query re-runs on every write to `articles` or `feeds`. The body is loaded for the one selected
 * article instead, via [ArticleRepository.getArticleById].
 *
 * Constructed positionally as `::ArticleListRow` from the `.sq` list queries, so its parameter
 * order and the SELECT column order must stay in step (see the note in `articles.sq`).
 */
data class ArticleListRow(
    val id: String,
    val feed_id: String,
    val title: String,
    val url: String,
    val published_at: Long?,
    val created_at: Long,
    val is_read: Long,
    val is_starred: Long,
)

/** Narrows a full article row to the columns the list renders. */
fun Articles.toListRow(): ArticleListRow = ArticleListRow(
    id = id,
    feed_id = feed_id,
    title = title,
    url = url,
    published_at = published_at,
    created_at = created_at,
    is_read = is_read,
    is_starred = is_starred,
)

/**
 * A full-text search result: the matched article plus FTS5 highlight markup for its title (matched
 * terms wrapped in [FtsSearch.MARK_START]/[FtsSearch.MARK_END]). The UI renders the markup as
 * highlighted spans (bold + marker background).
 */
data class ArticleSearchResult(
    val article: ArticleListRow,
    val titleMarked: String,
)

/**
 * The columns the article reader renders, for an article it is holding ready but has not opened.
 *
 * Narrower than [works.merc.keryx.app.data.local.db.Articles] for the same reason [ArticleListRow]
 * is: the reader's pager keeps several of these alive at once, and the full row also carries
 * `search_text` — a second, HTML-stripped copy of `content` that nothing here ever reads — so
 * retaining whole rows would hold roughly twice the body text it needs.
 */
data class ArticleReaderRow(
    val id: String,
    val feed_id: String,
    val url: String,
    val title: String,
    val author: String?,
    val published_at: Long?,
    val content: String?,
    val summary: String?,
)

/** Narrows a full article row to the columns the reader renders. */
fun Articles.toReaderRow(): ArticleReaderRow = ArticleReaderRow(
    id = id,
    feed_id = feed_id,
    url = url,
    title = title,
    author = author,
    published_at = published_at,
    content = content,
    summary = summary,
)

/** The body the reader shows: [ArticleReaderRow.content] when it has one, else the summary. */
fun ArticleReaderRow.readerBody(): String? = content?.takeIf { it.isNotBlank() } ?: summary

/** An alive article's current read/starred flags, for revalidating an optimistic pin. */
data class ArticleFlags(val isRead: Long, val isStarred: Long)

/**
 * Read/star state, article queries, upsert of fetched articles, and full-text
 * search. Read/star changes use a timestamp so the last operation wins on sync.
 */
class ArticleRepository(
    private val db: KeryxDatabase,
    private val ftsSearch: FtsSearch,
    private val syncScheduler: SyncScheduler,
    private val clock: Clock,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val articles get() = db.articlesQueries

    /**
     * Observes list-row articles matching the specified filter.
     *
     * @param filter The article filter to apply.
     * @return A flow of matching article list rows.
     */
    fun watchArticles(filter: ArticleFilter): Flow<List<ArticleListRow>> = when (filter) {
        // ::ArticleListRow rather than the per-query generated types: narrowing a SELECT makes
        // SQLDelight emit a distinct data class per query, which would leave these five branches
        // with five mutually incompatible row types.
        ArticleFilter.All -> articles.watchAll(::ArticleListRow)
        ArticleFilter.Starred -> articles.watchStarred(::ArticleListRow)
        is ArticleFilter.Feed -> articles.watchByFeed(filter.feedId, ::ArticleListRow)
        is ArticleFilter.Tag -> articles.watchByTag(filter.tagId, ::ArticleListRow)
        is ArticleFilter.Folder -> articles.watchByFolder(filter.folderId, ::ArticleListRow)
    }.asFlow().mapToList(dispatcher)

    /**
     * Observes the total number of unread articles.
     *
     * @return A flow emitting the current unread article count.
     */
    fun watchUnreadCount(): Flow<Long> = articles.watchUnreadCount().asFlow().mapToOne(dispatcher)

    fun watchStarredUnreadCount(): Flow<Long> = articles.watchStarredUnreadCount().asFlow().mapToOne(dispatcher)

    /**
     * A change ping that re-emits on every mutation of the `articles` table (the emitted count is
     * discarded by the collector). Used to re-run FTS search reactively — `articles_fts` is raw SQL
     * outside SQLDelight, so its results don't auto-refresh on their own.
     */
    fun watchArticleChanges(): Flow<Long> = articles.countArticles().asFlow().mapToOne(dispatcher)

    /** Emits when articles stored earlier have become searchable: indexing follows the write that [watchArticleChanges] tells of. */
    fun watchSearchIndexChanges(): Flow<Unit> = ftsSearch.indexChanges

    fun watchUnreadCountsByFeed(): Flow<Map<String, Long>> =
        articles.watchUnreadCountsByFeed().asFlow().mapToList(dispatcher)
            .map { rows -> rows.associate { it.feed_id to it.cnt } }

    fun watchUnreadCountsByTag(): Flow<Map<String, Long>> =
        articles.watchUnreadCountsByTag().asFlow().mapToList(dispatcher)
            .map { rows -> rows.associate { it.tag_id to it.cnt } }

    fun watchUnreadCountsByFolder(): Flow<Map<String, Long>> =
        articles.watchUnreadCountsByFolder().asFlow().mapToList(dispatcher)
            .map { rows -> rows.associate { it.folder_id to it.cnt } }

    /**
     * Retrieves an article by its identifier.
     *
     * @param id The article identifier.
     * @return The matching article, or `null` if no article exists with the identifier.
     */
    fun getArticleById(id: String): Articles? = articles.getById(id).executeAsOneOrNull()

    /**
     * The row the article [id] is now: [getArticleById], except that an id a feed merge moved onto
     * another article (`ks_id_remap`, kind `article`) gives the row it became — whose id then differs
     * from [id]. For an id held from before such a merge (`articles.getByIdResolved`).
     */
    fun getArticleByIdResolved(id: String): Articles? = articles.getByIdResolved(id).executeAsOneOrNull()

    /** [getArticleByIdResolved], again after every write to an article; `null` while there is no such article. */
    fun watchArticleByIdResolved(id: String, context: CoroutineContext): Flow<Articles?> =
        articles.getByIdResolved(id).asFlow().mapToOneOrNull(context)

    /** The id the article [id] has now: [id] itself unless a feed merge moved it (`articles.resolveId`). */
    fun resolveArticleId(id: String): String = articles.resolveId(id).executeAsOne()

    /**
     * Of [ids], the ones a feed merge moved onto another article, each mapped to the id it has now.
     * Empty (without querying) when [ids] is empty; an id still live never appears.
     */
    fun movedArticleIds(ids: Collection<String>): Map<String, String> {
        if (ids.isEmpty()) return emptyMap()
        return ids.distinct().chunked(ID_FETCH_CHUNK)
            .flatMap { chunk -> articles.movedIdsIn(chunk).executeAsList().map { it.old_id to it.new_id } }
            .toMap()
    }

    /**
     * Of [ids], the ones a feed merge moved an article onto, each mapped from the id it moved from
     * (old id -> one of [ids]). Empty (without querying) when [ids] is empty.
     */
    fun articleRekeysOnto(ids: Collection<String>): Map<String, String> {
        if (ids.isEmpty()) return emptyMap()
        return ids.distinct().chunked(ID_FETCH_CHUNK)
            .flatMap { chunk -> articles.rekeysOnto(chunk).executeAsList().map { it.old_id to it.new_id } }
            .toMap()
    }

    /**
     * Determines which requested article IDs still refer to existing articles, and their current
     * read/starred flags. Used to revalidate an optimistic pin against the DB's current state,
     * rather than just its continued existence.
     *
     * @param ids The article IDs to check.
     * @return A map from each still-alive, non-soft-deleted article's ID to its current flags.
     */
    fun aliveArticleFlags(ids: Collection<String>): Map<String, ArticleFlags> {
        if (ids.isEmpty()) return emptyMap()
        return ids.chunked(ID_FETCH_CHUNK)
            .flatMap { chunk ->
                articles.aliveFlagsIn(chunk) { id, isRead, isStarred -> id to ArticleFlags(isRead, isStarred) }
                    .executeAsList()
            }
            .toMap()
    }

    /**
     * Collects the IDs of every live (non-soft-deleted) article belonging to [feedIds].
     *
     * @param feedIds The feed IDs whose articles to collect.
     * @return The matching article IDs; empty (without querying) when [feedIds] is empty.
     */
    fun articleIdsByFeeds(feedIds: Collection<String>): Set<String> =
        feedIds.queryIdsInChunks { chunk -> articles.idsByFeeds(chunk).executeAsList() }

    /**
     * The highest `articles` rowid currently present, or `0` when the table is empty — a watermark
     * for [articleIdsInsertedAfter]. Rowids are stable and monotonic on the live DB (see the
     * `maxRowId` query's own comment in `articles.sq`), so any row inserted after this call gets a
     * larger one.
     */
    fun maxArticleRowId(): Long = articles.maxRowId().executeAsOne()

    /**
     * Narrows [ids] to the articles inserted after [rowId] (a [maxArticleRowId] watermark), telling
     * a genuinely new row apart from an existing one that merely re-entered a list's query.
     *
     * @param rowId The watermark; only rows with a strictly larger rowid match.
     * @param ids The candidate article IDs.
     * @return The subset of [ids] inserted after [rowId]; empty (without querying) when [ids] is empty.
     */
    fun articleIdsInsertedAfter(rowId: Long, ids: Collection<String>): Set<String> =
        ids.queryIdsInChunks { chunk -> articles.idsInsertedAfter(rowId, chunk).executeAsList() }

    /**
     * Marks an article as read and schedules a deferred synchronization. Does nothing (no write, no
     * sync) when the article is already read, so re-opening one never re-stamps `read_at`.
     *
     * @param id The ID of the article to mark as read.
     */
    fun markAsRead(id: String) = setReadStatus(id, read = true)

    fun markAsUnread(id: String) = setReadStatus(id, read = false)

    private fun setReadStatus(id: String, read: Boolean) {
        val now = clock.nowMillis()
        val changed = articles.updateReadStatus(is_read = read.toDbFlag(), read_at = now, updated_at = now, id = id)
        if (changed.value > 0) syncScheduler.scheduleDeferredSync()
    }

    fun setStarred(id: String, starred: Boolean) {
        val now = clock.nowMillis()
        val changed = articles.updateStarStatus(
            is_starred = starred.toDbFlag(), starred_at = now, updated_at = now, id = id,
        )
        if (changed.value > 0) syncScheduler.scheduleDeferredSync()
    }

    /**
     * Marks exactly the given article [ids] as read in a single transaction, with one
     * [SyncScheduler.scheduleDeferredSync] call regardless of how many ids are passed. Used for the
     * search scope's "mark all read", where the target set comes from an FTS snapshot rather
     * than a `WHERE` clause like [markAllAsRead].
     */
    fun markArticlesAsRead(ids: List<String>) {
        if (ids.isEmpty()) return
        val now = clock.nowMillis()
        // One `id IN (...)` UPDATE per chunk instead of a per-id UPDATE, kept inside a single
        // transaction so the batch stays atomic (chunked only to stay under the bound-parameter limit).
        db.transaction {
            for (chunk in ids.chunked(READ_BY_IDS_CHUNK)) {
                articles.updateReadStatusByIds(read_at = now, updated_at = now, id = chunk)
            }
        }
        syncScheduler.scheduleDeferredSync()
    }

    /** Marks every unread article of [filter] read. The Starred filter's rows are marked by id
     * instead ([markArticlesAsRead]) — `HomeViewModel.markAllRead` marks exactly the rows it shows. */
    fun markAllAsRead(filter: ArticleFilter) {
        val now = clock.nowMillis()
        when (filter) {
            ArticleFilter.All -> articles.markAllReadAll(now, now)
            is ArticleFilter.Feed -> articles.markAllReadByFeed(now, now, filter.feedId)
            is ArticleFilter.Tag -> articles.markAllReadByTag(now, now, filter.tagId)
            is ArticleFilter.Folder -> articles.markAllReadByFolder(now, now, filter.folderId)
            ArticleFilter.Starred -> return // no-op
        }
        syncScheduler.scheduleDeferredSync()
    }

    /**
     * Searches articles and preserves the search engine's result order.
     *
     * @param query The full-text search query.
     * @param scope Restricts results to the same row set [scope] would show as an ordinary
     *   (non-search) article-list filter — see `FtsSearch.articleScopeSql`.
     * @return Matching articles with highlighted titles, or an empty list when the search index is temporarily
     *   unavailable. That failure is logged and absorbed rather than thrown — one of the documented best-effort
     *   accesses in `docs/error-design.md`.
     */
    fun search(query: String, scope: ArticleFilter): List<ArticleSearchResult> =
        try {
            val hits = ftsSearch.search(query, scope)
            // Load all hit rows with one `id IN (...)` query per chunk (chunked to stay under
            // SQLite's bound-parameter limit) instead of one getById per hit. Iterating `hits`
            // preserves rank order regardless of fetch/map order; mapNotNull drops ids whose row
            // is gone, exactly as the previous per-hit getByFeedAndGuid-style lookup did.
            val byId = hits.asSequence()
                .map { it.id }
                .chunked(ID_FETCH_CHUNK)
                .flatMap { articles.getListRowsByIds(it, ::ArticleListRow).executeAsList().asSequence() }
                .associateBy { it.id }
            hits.mapNotNull { hit ->
                byId[hit.id]?.let { ArticleSearchResult(article = it, titleMarked = hit.titleMarked) }
            }
        } catch (e: Exception) {
            // `articles_fts` is raw SQL outside SQLDelight, so a query against it can fail with a raw
            // SQLite exception the schema never promised away: the table missing (before the first
            // startup catch-up has created it) or damaged. Absorb it here (DataSource/Repository
            // boundary) so an "index unavailable" state surfaces as no hits instead of leaking a raw
            // exception to the ViewModel — but leave a trace, so a search that stays empty has
            // something to be investigated from.
            Log.warn(TAG, "Search failed; showing no results", e)
            emptyList()
        }

    /**
     * Inserts or updates fetched articles while preserving existing read and starred state.
     *
     * @param feedId The identifier of the feed containing the articles.
     * @param parsed The fetched articles to store.
     * @param overwriteExisting Whether an article already stored for the feed takes the fetched
     *   values (the default), or is left as it is, so only articles not stored yet are added — see
     *   [insertPrepared].
     * @return The number of articles that were not previously stored for the feed.
     */
    fun upsertParsed(feedId: String, parsed: List<ParsedArticle>, overwriteExisting: Boolean = true): Int {
        val rows = prepareRows(feedId, parsed)
        return db.transactionWithResult { insertPrepared(countPrepared(feedId, rows), overwriteExisting) }
    }

    /**
     * Prepares parsed feed articles for insertion without modifying the database.
     *
     * @param feedId The identifier of the feed containing the articles.
     * @param parsed The articles fetched from the feed.
     * @return The prepared article rows, their count of newly encountered articles, and a shared timestamp.
     */
    internal fun prepareParsed(feedId: String, parsed: List<ParsedArticle>): PreparedArticles =
        countPrepared(feedId, prepareRows(feedId, parsed))

    /**
     * The DB-reading half of [prepareParsed]: counts the rows not previously stored for the feed and
     * takes the shared timestamp. Called by the writer inside its write transaction, right before the
     * insert, so the count reflects what is stored when the rows are applied: a sync merge storing the
     * same articles commits wholly before the count or wholly after the insert, never between them.
     *
     * @param feedId The identifier of the feed containing the articles.
     * @param rows The rows built by [prepareRows] for the feed.
     * @param now The timestamp the rows are stored with. A caller that took its reading before the
     *   transaction passes it, so the wall clock is not read under the write lock.
     * @return The prepared article rows, their count of newly encountered articles, and a shared timestamp.
     */
    internal fun countPrepared(feedId: String, rows: List<PreparedInsert>, now: Long = clock.nowMillis()): PreparedArticles {
        if (rows.isEmpty()) return PreparedArticles(feedId, emptyList(), newCount = 0, now = now)
        val seenGuids = HashSet(articles.getGuidsByFeed(feedId).executeAsList())
        val newCount = rows.count { seenGuids.add(it.parsed.guid) }
        return PreparedArticles(feedId, rows, newCount, now)
    }

    /**
     * [prepared] counted again against [feedId] — the feed its articles land in once a refresh's
     * permanent redirect merged the refreshed feed into another ([FeedIdentitySql.mergeLocally]) —
     * so an article the merged feed already held is not counted as new. Read in the caller's
     * transaction, after the merge.
     */
    internal fun recountPrepared(prepared: PreparedArticles, feedId: String): PreparedArticles {
        val seenGuids = HashSet(articles.getGuidsByFeed(feedId).executeAsList())
        return prepared.copy(feedId = feedId, newCount = prepared.rows.count { seenGuids.add(it.parsed.guid) })
    }

    /**
     * The pure CPU half of [prepareParsed]: builds each article's row without touching the database,
     * so it can run off the refresh's single writer.
     *
     * @param feedId The identifier of the feed containing the articles.
     * @param parsed The articles fetched from the feed.
     * @return One row per parsed article, in order.
     */
    internal fun prepareRows(feedId: String, parsed: List<ParsedArticle>): List<PreparedInsert> =
        parsed.map { fetched ->
            // Blank content is no content: stored as "", it would outrank a summary in the merge.
            val p = fetched.copy(
                content = fetched.content?.takeIf { it.isNotBlank() }?.let(ArticleBody::wellFormed),
                summary = fetched.summary?.let(ArticleBody::wellFormed),
            )
            // search_text is the FTS body target: strip HTML so tag names/attributes don't match.
            // content/summary keep their raw HTML for reader rendering.
            val searchText = (p.content ?: p.summary)?.let { HtmlText.toPlainText(it) } ?: ""
            // The reader (ArticleDetailPane) only ever falls back to summary when content is
            // blank/absent, so summary is pure dead weight — stored and synced for nothing — on any
            // article that already has content. Only persist it where it's actually the value shown.
            val summaryToStore = p.summary?.takeIf { p.content == null }
            // id is a deterministic UUIDv5 of (feed_id, guid) so the same article gets the SAME id on
            // every device — required for the sync merge (which matches articles by id) to propagate
            // read/star state cross-device. On re-fetch, ON CONFLICT(feed_id, guid) keeps the existing
            // row's id/created_at and preserves is_read/is_starred/read_at/starred_at, and the
            // stored body where the fetched one ranks lower (articles.sq `insert`).
            PreparedInsert(
                id = IdGenerator.articleId(feedId, p.guid),
                parsed = p,
                summaryToStore = summaryToStore,
                searchText = searchText,
                bodyHash = ArticleBody.hashOf(p.content, summaryToStore),
            )
        }

    /**
     * Inserts prepared articles into the database while preserving existing article state.
     *
     * @param prepared The prepared articles and metadata to insert.
     * @param overwriteExisting Whether an article already stored for the feed is updated with the
     *   prepared values (the default, `articles.insert`), or left exactly as it is (`insertIfAbsent`)
     *   — for a write whose fetch is older than what is stored, so it must not put older bodies back.
     * @return The number of newly stored articles.
     */
    internal fun insertPrepared(prepared: PreparedArticles, overwriteExisting: Boolean = true): Int {
        // Both queries take the same columns in the same order (articles.sq); only ON CONFLICT differs.
        // A function reference takes no named arguments, so the call below is positional, in the
        // column order: id, feed_id, guid, url, title, summary, content, author, published_at,
        // thumbnail_url, is_read, read_at, is_starred, starred_at, cached_at, search_text,
        // updated_at, created_at, body_hash.
        val insert = if (overwriteExisting) articles::insert else articles::insertIfAbsent
        for (pi in prepared.rows) {
            val p = pi.parsed
            insert(
                pi.id, prepared.feedId, p.guid, p.url ?: "", p.title ?: "", pi.summaryToStore, p.content,
                p.author, p.publishedAtMillis, p.thumbnailUrl,
                0L, null, 0L, null,
                prepared.now, pi.searchText, prepared.now, prepared.now, pi.bodyHash,
            )
        }
        return prepared.newCount
    }

    /**
     * Whether [insertPrepared] just left the title or another such column of some article of [prepared] as it was, since the
     * article awaits its text (`articles.insert`): the feed must be fetched in full again once that is here.
     */
    internal fun heldBackAnyOf(prepared: PreparedArticles): Boolean =
        articles.anyAwaitsText().executeAsOne() && prepared.rows.any { (_, p) ->
            articles.holdsBackHeader(
                feed_id = prepared.feedId, guid = p.guid, url = p.url ?: "", title = p.title ?: "", author = p.author,
                published_at = p.publishedAtMillis, thumbnail_url = p.thumbnailUrl,
            ).executeAsOne()
        }

    /** The result of [prepareParsed]: rows ready to insert, plus the count of genuinely new ones. */
    internal data class PreparedArticles(
        val feedId: String,
        val rows: List<PreparedInsert>,
        val newCount: Int,
        val now: Long,
    )

    /** A parsed article with its FTS body text and deterministic id precomputed off the write path. */
    internal data class PreparedInsert(
        val id: String,
        val parsed: ParsedArticle,
        /** [ParsedArticle.summary], or null when [ParsedArticle.content] makes it redundant. */
        val summaryToStore: String?,
        val searchText: String,
        /** [ArticleBody.hashOf] of what is stored: [ParsedArticle.content], else [summaryToStore]. */
        val bodyHash: String?,
    )

    /**
     * Soft-deletes articles older than the specified retention period.
     *
     * A deletion is sent with the next sync, like reading state ([SyncScheduler.scheduleDeferredSync]). It carries the
     * `cached_at` it was judged by, so it is not in effect where another device has seen the article on a later day
     * ([works.merc.keryx.app.data.local.isVisible]).
     *
     * Expiry is judged by whole days, since the day of `cached_at` is all that sync makes the same on every device: judged
     * by the millisecond, the device holding the earlier time of a day would delete the article for the others too, while
     * they would still keep it.
     *
     * @param retentionDays How many whole days an article is kept after the day it was last seen on; `null` disables expiration.
     */
    fun deleteExpiredArticles(retentionDays: Int?) {
        if (retentionDays == null) return
        val now = clock.nowMillis()
        val cutoff = (now / MILLIS_PER_DAY - retentionDays) * MILLIS_PER_DAY
        // Soft-delete (not physical DELETE) so the deletion propagates via the sync merge
        // instead of being resurrected from the cloud on the next sync.
        val deleted = articles.softDeleteExpired(
            deleted_at = now,
            deleted_updated_at = now,
            updated_at = now,
            cached_at = cutoff,
        ).value
        if (deleted > 0) syncScheduler.scheduleDeferredSync()
    }
}
