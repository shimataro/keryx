package works.merc.keryx.app.data.local

import works.merc.keryx.app.core.MILLIS_PER_DAY
import works.merc.keryx.app.data.local.db.Articles

/**
 * Whether an article is shown: not deleted, **or** starred, **or** seen in its feed on a later day than the deletion was
 * judged by.
 *
 * An article's star and its deletion are two independent last-write-wins groups in the sync merge
 * (`SyncLww.ARTICLE_STAR`, `SyncLww.ARTICLE_DELETION`), so a row can hold both — a star made on one
 * device and a cache cleanup made on another, merged in either order. A star keeps the article, so a
 * starred row stays visible whatever its deletion says. The rule is applied when an article is read,
 * never by the merge (a merge-time rule across the two groups would break its commutativity).
 *
 * A cache cleanup records the `cached_at` it judged by (`deleted_cached_at`). A device that has seen the article on a later
 * day shows that the cleanup worked on outdated information, so the deletion is then not in effect. Whole days are compared,
 * since `cached_at` is synced only when its day changes; a deletion with no recorded basis is always in effect. The predicate
 * is never NULL, so it can be negated.
 *
 * Every query that decides whether an article is listed, counted, searched or acted on uses this
 * predicate: the `articles.sq` queries spell it out (guarded by `ArticleVisibilityQueriesTest`), raw SQL
 * uses [articleVisibleSql], and Kotlin uses [isVisible].
 */
fun articleVisibleSql(alias: String = ""): String {
    val prefix = if (alias.isEmpty()) "" else "$alias."
    return "(${prefix}deleted_at IS NULL OR ${prefix}is_starred = 1 " +
        "OR COALESCE(${prefix}cached_at / $MILLIS_PER_DAY > ${prefix}deleted_cached_at / $MILLIS_PER_DAY, 0))"
}

/** [articleVisibleSql] for a row already read into memory. */
val Articles.isVisible: Boolean
    get() = deleted_at == null || is_starred == 1L ||
        deleted_cached_at?.let { cached_at / MILLIS_PER_DAY > it / MILLIS_PER_DAY } == true
