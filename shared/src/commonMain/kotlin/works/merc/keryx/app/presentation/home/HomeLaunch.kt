package works.merc.keryx.app.presentation.home

import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.decodeArticleFilter
import works.merc.keryx.app.core.runCatchingUnlessCancelled
import works.merc.keryx.app.data.local.db.Articles
import works.merc.keryx.app.data.local.isVisible
import works.merc.keryx.app.domain.ArticleRepository
import works.merc.keryx.app.domain.FeedRepository
import works.merc.keryx.app.domain.FolderRepository
import works.merc.keryx.app.domain.IdRemaps
import works.merc.keryx.app.domain.SettingsRepository
import works.merc.keryx.app.domain.TagRepository

private const val TAG = "HomeLaunch"

/** The persisted "unread" filter value, removed as a selectable option (see [readHomeLaunch]). */
private const val LEGACY_UNREAD_FILTER = "unread"

/**
 * Everything [HomeViewModel] restores from the previous session that takes a database read, read
 * ahead of its construction ([prepareHomeLaunch]) — so the construction itself, which runs on the UI
 * thread, never waits on the database. A write landing between this read and the construction is
 * picked up the way one landing right after it is: the re-key collector and the article-change
 * revalidation both start from the current state.
 *
 * @property filter The filter to start on.
 * @property filterReproduced Whether the saved filter was actually reproduced (`false` for every fallback).
 * @property filterValidated Whether [filter]'s target was checked against the database yet — see [readHomeLaunch].
 * @property article The last selected article, when it is still visible.
 * @property unreadOnly Whether the list starts in unread-only mode (outside the Starred filter).
 */
data class HomeLaunch(
    val filter: ArticleFilter,
    val filterReproduced: Boolean,
    val filterValidated: Boolean,
    val article: Articles?,
    val unreadOnly: Boolean,
)

/** The repositories [readHomeLaunch] reads from. */
class HomeLaunchSources(
    val feeds: FeedRepository,
    val articles: ArticleRepository,
    val tags: TagRepository,
    val folders: FolderRepository,
    val settings: SettingsRepository,
    val idRemaps: IdRemaps,
)

/**
 * [readHomeLaunch] once the id re-keys are in: the one preparation both UIs run, off the UI thread,
 * before they build [HomeViewModel]. Waiting for the re-key map means a saved tag or folder filter is
 * always validated under its current id here, rather than only when the load happened to win a race.
 *
 * The map is also read again after the wait: its initial load counts as finished even when it failed
 * (an open that failed and was then retried), and the map would otherwise stay empty. Best effort
 * (docs/error-design.md) — a failing read leaves the map as it was.
 */
suspend fun prepareHomeLaunch(sources: HomeLaunchSources): HomeLaunch {
    sources.idRemaps.awaitLoaded()
    runCatchingUnlessCancelled { sources.idRemaps.publishFromDb() }
        .onFailure { e -> Log.warn(TAG, "Re-reading the id re-keys failed", e) }
    return readHomeLaunch(sources)
}

/**
 * Reads what the previous session left: the filter, the selected article and the list mode.
 *
 * **Filter.** Falls back to [ArticleFilter.All] if it's missing, undecodable, or points at a
 * feed/tag/folder that was deleted while the app was closed. A tag or folder id a merge or the v2->v3
 * migration has re-keyed is brought up to date first ([IdRemaps]). Should the re-key map not have
 * loaded yet, a tag or folder filter is taken as is, unvalidated: validating it now would read a
 * re-keyed id as a deleted row and fall back to All. [HomeViewModel] then finishes the job.
 *
 * **Article.** Filtered by [isVisible]: a merged deletion can leave it no longer visible (deleted and
 * not starred) while the app is closed, and the next launch would otherwise select deleted content.
 * Best effort (docs/error-design.md): a failing lookup restores nothing. A selection whose body
 * lookup failed is persisted too (see `HomeViewModel.applyHydratedSelection`), so a lookup that fails
 * every time would otherwise keep Home from ever opening.
 *
 * **Mode.** The persisted "unread" filter (removed as a selectable option) is folded into the
 * unread-only toggle, so users who had it selected keep equivalent behavior after upgrading.
 */
fun readHomeLaunch(sources: HomeLaunchSources): HomeLaunch {
    val settings = sources.settings.getLocalSettings()
    val restored = restoreFilter(sources, settings.lastFilter)
    return HomeLaunch(
        filter = restored.filter,
        filterReproduced = restored.reproduced,
        filterValidated = restored.validated,
        article = settings.lastArticleId?.let { restoreArticle(sources.articles, it) },
        unreadOnly = settings.lastFilter == LEGACY_UNREAD_FILTER ||
            (settings.lastUnreadOnly ?: sources.settings.getArticleListDefaultUnreadOnly()),
    )
}

private class RestoredFilter(val filter: ArticleFilter, val reproduced: Boolean, val validated: Boolean = true)

private fun restoreFilter(sources: HomeLaunchSources, encoded: String?): RestoredFilter {
    val decoded = encoded?.let(::decodeArticleFilter) ?: return RestoredFilter(ArticleFilter.All, reproduced = false)
    // `loaded` first: it is set after the map, so a true here means the map read next is the loaded one.
    val remapLoaded = sources.idRemaps.loaded.value
    val remapped = sources.idRemaps.current.value.filter(decoded)
    if (!remapLoaded && (remapped is ArticleFilter.Tag || remapped is ArticleFilter.Folder)) {
        return RestoredFilter(remapped, reproduced = true, validated = false)
    }
    val validated = validateFilterTarget(sources.feeds, sources.tags, sources.folders, remapped)
    // A feed filter can come back under the id its feed has now (see validateFilterTarget).
    return RestoredFilter(validated, reproduced = validated != ArticleFilter.All || remapped == ArticleFilter.All)
}

private fun restoreArticle(articles: ArticleRepository, id: String): Articles? =
    // Resolved: a feed merge made while the app was closed can have moved the saved article onto
    // another id (articles.getByIdResolved), and the saved id's row is then gone.
    runCatchingUnlessCancelled { articles.getArticleByIdResolved(id) }
        .getOrElse { e ->
            Log.warn(TAG, "Restoring the last selected article failed", e)
            null
        }
        ?.takeIf { it.isVisible }

/**
 * Falls back to [ArticleFilter.All] when [filter] references a feed/tag/folder that no longer
 * exists (soft-deleted locally, or by a merge). Filters with no target of their own pass through
 * unchanged. Reads the database, so never call it on the UI thread.
 *
 * A feed id is resolved from the database ([FeedRepository.getFeedByIdResolved], which resolves the id
 * and reads the row in one statement, so a merge committing in between cannot leave the resolved id
 * naming a row it has just deleted), so a feed a merge moved onto another id is restored under that id
 * even before the published re-key map has loaded: the merged-away row is gone, and checking the saved
 * id alone would fall back to All.
 */
internal fun validateFilterTarget(
    feeds: FeedRepository,
    tags: TagRepository,
    folders: FolderRepository,
    filter: ArticleFilter,
): ArticleFilter = when (filter) {
    is ArticleFilter.Feed -> {
        val feed = feeds.getFeedByIdResolved(filter.feedId)
        when {
            feed == null || feed.deleted_at != null -> ArticleFilter.All
            feed.id == filter.feedId -> filter
            else -> ArticleFilter.Feed(feed.id)
        }
    }
    is ArticleFilter.Tag -> {
        val tag = tags.getTagById(filter.tagId)
        if (tag != null && tag.deleted_at == null) filter else ArticleFilter.All
    }
    is ArticleFilter.Folder -> {
        val folder = folders.getFolderById(filter.folderId)
        if (folder != null && folder.deleted_at == null) filter else ArticleFilter.All
    }
    ArticleFilter.All, ArticleFilter.Starred -> filter
}
