package works.merc.keryx.app.domain

/**
 * How two versions of one synced row fold into one, in an `ON CONFLICT … DO UPDATE` — the rules the
 * fold of transport files ([ReduceSql]) and the identity steps that bring rows onto a canonical id
 * ([FeedIdentitySql], [V2IdentitySql]) share, kept in one place so they cannot drift apart: a fold
 * that differed from the merge would make a base built by folding disagree with merging its inputs
 * one by one.
 *
 * Every field group is resolved by [SyncLww]; the columns no group keys are folded by fixed rules:
 * `created_at` takes the earliest value, an article's `cached_at` and `updated_at` the latest, a tag's
 * or folder's `v2_id` and an article's `deleted_cached_at` the greatest non-NULL one, and an article's `summary` is
 * dropped once it has `content`.
 */
internal object RowFold {

    /** `created_at` takes the earlier of the two versions. */
    const val EARLIEST_CREATED_AT: String = "created_at = MIN(created_at, excluded.created_at)"

    /** The greater of [a] and [b], or the one that is not NULL: SQLite's own `MAX(a, b)` is NULL if either is. */
    fun greatest(a: String, b: String): String =
        "CASE WHEN $a IS NULL THEN $b WHEN $b IS NULL THEN $a ELSE MAX($a, $b) END"

    /**
     * `v2_id` takes the greatest non-NULL of the two (NULL only when both are). The column decides
     * nothing — the identity edges do — so the rule only has to be deterministic.
     */
    val GREATEST_V2_ID: String = "v2_id = ${greatest("v2_id", "excluded.v2_id")}"

    /** The groups of a folder row. */
    val FOLDER_GROUPS: List<LwwGroup> = listOf(SyncLww.FOLDER_EXISTENCE, SyncLww.FOLDER_NAME, SyncLww.FOLDER_SORT_ORDER)

    /** The groups of a tag row. */
    val TAG_GROUPS: List<LwwGroup> =
        listOf(SyncLww.TAG_EXISTENCE, SyncLww.TAG_NAME, SyncLww.TAG_COLOR, SyncLww.TAG_SORT_ORDER)

    /**
     * The groups of a feed row's own columns. The folder assignment ([SyncLww.FEED_FOLDER]) is not
     * among them: in a full database it is folded on the feed's raw row (`ks_feed_folder_raw`), and a
     * transport file's feed row adds it to these.
     */
    val FEED_ROW_GROUPS: List<LwwGroup> = listOf(
        SyncLww.FEED_CONTENT, SyncLww.FEED_SORT_ORDER, SyncLww.FEED_CUSTOM_TITLE, SyncLww.FEED_DELETION,
    )

    /** The groups of an article row. */
    val ARTICLE_GROUPS: List<LwwGroup> = listOf(
        SyncLww.ARTICLE_BODY,
        SyncLww.ARTICLE_READ,
        SyncLww.ARTICLE_STAR,
        SyncLww.ARTICLE_DELETION,
    )

    /**
     * An article's columns no group keys: `created_at` the earliest, `cached_at` and `updated_at` the latest,
     * `deleted_cached_at` the greatest non-NULL one. The last is not in [SyncLww.ARTICLE_DELETION]: a deletion stamped later
     * can be judged by an older `cached_at`, which would then replace the newer one and undo a deletion that is right.
     */
    val ARTICLE_EXTRA_ASSIGNMENTS: List<String> = listOf(
        EARLIEST_CREATED_AT,
        "cached_at = MAX(cached_at, excluded.cached_at)",
        "updated_at = MAX(updated_at, excluded.updated_at)",
        "deleted_cached_at = ${greatest("deleted_cached_at", "excluded.deleted_cached_at")}",
    )

    /** Whether the row in [alias] (`""` for the bare columns) carries a body's text. */
    fun hasText(alias: String): String {
        val p = if (alias.isEmpty()) "" else "$alias."
        return "(${p}content IS NOT NULL OR ${p}summary IS NOT NULL)"
    }

    private val BODY_WINS = SyncLww.wins("excluded", "", SyncLww.ARTICLE_BODY)

    /** The body's text of two rows of transport files, where a text is always the one its row names, or left out. */
    val TRANSPORT_TEXT_ASSIGNMENTS: List<String> = listOf("content", "summary").map {
        "$it = CASE WHEN excluded.body_hash IS body_hash THEN CASE WHEN ${hasText("")} THEN $it ELSE excluded.$it END " +
            "WHEN $BODY_WINS THEN excluded.$it ELSE $it END"
    }

    /**
     * The body's text of two rows of a full database, where the text held can be another one than the row names
     * (`held_body_hash`): the named one if either row holds it, else the text there is, so nothing readable is dropped.
     * It looks at two rows only: of three or more, the named text can be dropped before the row naming it is folded in, and
     * [FeedIdentitySql] then takes it from the rows themselves.
     */
    private val HELD_TEXT_ASSIGNMENTS: List<String> = run {
        val name = "(CASE WHEN $BODY_WINS THEN excluded.body_hash ELSE body_hash END)"
        val take = "(${hasText("excluded")} AND CASE WHEN excluded.held_body_hash IS $name " +
            "THEN ($BODY_WINS OR held_body_hash IS NOT $name OR NOT ${hasText("")}) ELSE NOT ${hasText("")} END)"
        listOf("content", "summary", "held_body_hash").map { "$it = CASE WHEN $take THEN excluded.$it ELSE $it END" }
    }

    /** Every assignment that folds one article row of a transport file into another. */
    val TRANSPORT_ARTICLE_ASSIGNMENTS: List<String> =
        ARTICLE_GROUPS.flatMap(SyncLww::upsertAssignments) + TRANSPORT_TEXT_ASSIGNMENTS + ARTICLE_EXTRA_ASSIGNMENTS

    /** Every assignment that folds one article row of a full database into another. */
    val HELD_ARTICLE_ASSIGNMENTS: List<String> =
        ARTICLE_GROUPS.flatMap(SyncLww::upsertAssignments) + HELD_TEXT_ASSIGNMENTS + ARTICLE_EXTRA_ASSIGNMENTS

    /**
     * An article's `summary` as a version of the row in [alias] is folded in (`""` for the bare
     * column): dropped once the article has `content` ([SyncLww.normalizedSummary]).
     */
    fun articleSummary(alias: String): String = SyncLww.normalizedSummary(alias)
}
