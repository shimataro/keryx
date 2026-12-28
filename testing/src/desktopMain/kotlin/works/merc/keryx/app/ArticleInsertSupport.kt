package works.merc.keryx.app

import works.merc.keryx.app.core.ArticleBody
import works.merc.keryx.app.data.local.db.ArticlesQueries

/** [ArticlesQueries.insert] with the body's own hash, as `ArticleRepository` stores a fetched article. */
fun ArticlesQueries.insert(
    id: String,
    feed_id: String,
    guid: String,
    url: String,
    title: String,
    summary: String?,
    content: String?,
    author: String?,
    published_at: Long?,
    thumbnail_url: String?,
    is_read: Long,
    read_at: Long?,
    is_starred: Long,
    starred_at: Long?,
    cached_at: Long,
    search_text: String,
    updated_at: Long,
    created_at: Long,
) = insert(
    id, feed_id, guid, url, title, summary, content, author, published_at, thumbnail_url, is_read, read_at,
    is_starred, starred_at, cached_at, search_text, updated_at, created_at, ArticleBody.hashOf(content, summary),
)

/** [ArticlesQueries.insertIfAbsent] with the body's own hash, as `ArticleRepository` stores a fetched article. */
fun ArticlesQueries.insertIfAbsent(
    id: String,
    feed_id: String,
    guid: String,
    url: String,
    title: String,
    summary: String?,
    content: String?,
    author: String?,
    published_at: Long?,
    thumbnail_url: String?,
    is_read: Long,
    read_at: Long?,
    is_starred: Long,
    starred_at: Long?,
    cached_at: Long,
    search_text: String,
    updated_at: Long,
    created_at: Long,
) = insertIfAbsent(
    id, feed_id, guid, url, title, summary, content, author, published_at, thumbnail_url, is_read, read_at,
    is_starred, starred_at, cached_at, search_text, updated_at, created_at, ArticleBody.hashOf(content, summary),
)
