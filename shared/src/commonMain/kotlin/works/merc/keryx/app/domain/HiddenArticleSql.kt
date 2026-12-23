package works.merc.keryx.app.domain

import works.merc.keryx.app.core.KS_HIDDEN_BODY_GRACE_MS
import works.merc.keryx.app.core.SYNC_STATE_KS_EXPOSED_PREFIX
import works.merc.keryx.app.data.local.articleVisibleSql

/**
 * The rules that keep the bodies of articles nobody can see out of the cloud, without a device missing one it needs — see
 * "Bodies of hidden articles" in `docs/sync-architecture.md`.
 *
 * - An article is **hidden** while it is deleted and not starred. Once it has been deleted for [KS_HIDDEN_BODY_GRACE_MS],
 *   every file this device writes — a delta, a full send, a base — carries it as a light row: `content` and `summary` NULL
 *   ([strippedBody], [stripStatement]). A file that would be too large with the younger ones is written without any
 *   hidden body ([ALL]): waiting would leave this device unable to send.
 *   [SyncLww.ARTICLE_BODY] ranks a light row below any body, so it never takes a body away from a device that has one.
 * - An article is **exposed** when it is visible although a deletion was recorded for it: deleted but starred, or
 *   undeleted. Its body may be missing from every file in the cloud, so whoever has it sends it: a row written for an
 *   exposed article always carries its body ([DeltaExportSql]), and a merge that *makes* an article exposed on a device
 *   holding its body puts it in the outbox ([snapshotStatements], [resendStatements]).
 *
 * The time only decides how long a body stays, never whether it can come back: the second rule looks at no clock. A device
 * sends an exposed article once per change of its star or deletion a merge brings, per body it gains that no file holds
 * with the exposure, and per generation ([queueAllStatement]); receiving what another device sent this way is none of
 * these, so devices never answer each other's sends.
 *
 * **What the cloud holds is judged file by file**, never by a fold of several: the body may be in one file and the star
 * in another, and a base folded without the latter — its folding device's listing did not show it yet — drops the body.
 * A row that has both keeps its body in whatever is folded from it. [HELD] names the articles one file has whole.
 *
 * An earlier build run in between does none of this. So this build notes in `sync_state` every article it saw exposed, and
 * in which state ([noteAllStatements], and every merge in its own transaction), and the first sync of each start queues
 * those that are in another one ([queueUnnotedStatement]).
 */
internal object HiddenArticleSql {

    /** Whether the article row in [alias] is hidden. */
    fun hidden(alias: String = ""): String = "(NOT ${articleVisibleSql(alias)})"

    /** The deletion time up to which a file created at [createdAt] leaves hidden bodies out. */
    fun cutoff(createdAt: Long): Long = createdAt - KS_HIDDEN_BODY_GRACE_MS

    /** As a cutoff: every hidden body is left out, whenever it was deleted. */
    const val ALL: Long = Long.MAX_VALUE

    /** Whether the article row in [alias] is hidden and was deleted by [cutoff], so that its body is left out. */
    fun bodyLeftOut(cutoff: Long, alias: String = ""): String {
        val p = if (alias.isEmpty()) "" else "$alias."
        return "(${hidden(alias)} AND ${p}deleted_at <= $cutoff)"
    }

    /** Whether the article row in [alias] is exposed: visible, with a deletion recorded. */
    fun exposed(alias: String = ""): String {
        val p = if (alias.isEmpty()) "" else "$alias."
        return "(${articleVisibleSql(alias)} AND (${p}deleted_at IS NOT NULL OR ${p}deleted_updated_at IS NOT NULL))"
    }

    private fun hasBody(alias: String): String = "($alias.content IS NOT NULL OR $alias.summary IS NOT NULL)"

    /** The body column [column] of the article row in [alias] as a file carries it: NULL once it is left out ([bodyLeftOut]). */
    fun strippedBody(column: String, cutoff: Long, alias: String = ""): String {
        val p = if (alias.isEmpty()) "" else "$alias."
        return "CASE WHEN ${bodyLeftOut(cutoff, alias)} THEN NULL ELSE $p$column END"
    }

    private const val STRIPPABLE = "(content IS NOT NULL OR summary IS NOT NULL)"

    /** How many rows [stripStatement] would change. */
    fun strippableCount(cutoff: Long): String = "SELECT COUNT(*) FROM main.articles WHERE ${bodyLeftOut(cutoff)} AND $STRIPPABLE"

    /** Drops the bodies left out by [cutoff] from a transport file (`main`): the last step of a new base. */
    fun stripStatement(cutoff: Long): String =
        "UPDATE main.articles SET content = NULL, summary = NULL WHERE ${bodyLeftOut(cutoff)} AND $STRIPPABLE"

    /** `ks_exposed_candidate`: the canonical id of every article the merge may write. */
    private const val CANDIDATE = "ks_exposed_candidate"

    /** `ks_exposed_before`: those main held exposed before the merge, with what made them so and their body. */
    private const val BEFORE = "ks_exposed_before"

    /**
     * `ks_exposed_held`, in a receive's fold of several files only: the exposed articles whose row, body included, is that
     * of one of the files. Never in a file that is uploaded.
     */
    const val HELD = "ks_exposed_held"

    /** What makes an article exposed. `starred_at` too: an unstar and a new star received at once leave the rest as it was. */
    private val STATE_COLUMNS = listOf("is_starred", "starred_at", "deleted_at", "deleted_updated_at")

    /** An article's body group ([SyncLww.ARTICLE_BODY]), less the keys. */
    private val BODY_COLUMNS = listOf("content", "summary", "title", "url", "author", "published_at", "thumbnail_url", "body_updated_at")

    private val COMPARED = STATE_COLUMNS + BODY_COLUMNS

    /**
     * Run once the canonical article ids are known and before main is written under them: notes which of the articles the
     * merge may touch — [cloud]'s, and those the identity step folds — main already holds exposed, and in which state.
     */
    fun snapshotStatements(cloud: Boolean): List<String> = buildList {
        add("CREATE TEMP TABLE IF NOT EXISTS $CANDIDATE (id TEXT NOT NULL PRIMARY KEY) WITHOUT ROWID")
        add("DELETE FROM $CANDIDATE")
        if (cloud) add("INSERT OR IGNORE INTO $CANDIDATE (id) SELECT c.id FROM ${FeedIdentitySql.cloudArticles} c")
        add("INSERT OR IGNORE INTO $CANDIDATE (id) SELECT canonical_id FROM ${FeedIdentitySql.ARTICLE_CANON}")
        add("CREATE TEMP TABLE IF NOT EXISTS $BEFORE (id TEXT NOT NULL PRIMARY KEY, ${COMPARED.joinToString(", ")}) WITHOUT ROWID")
        add("DELETE FROM $BEFORE")
        add(
            "INSERT INTO $BEFORE (id, ${COMPARED.joinToString(", ")}) SELECT a.id, ${COMPARED.joinToString(", ") { "a.$it" }} " +
                "FROM $CANDIDATE k JOIN main.articles a ON a.id = k.id WHERE ${exposed("a")}",
        )
    }

    /**
     * Run once main's articles are written: queues, body included, every article of [snapshotStatements] that is exposed
     * now, unless its star and deletion are as they were and its body is the one it had before or one the cloud keeps
     * ([keptByCloud]) — any other body came from a row that is hidden in its file, or from an alias folded into it, and
     * leaves the cloud with that row. [folded] as for [keptByCloud]. An entry
     * already queued for an exposed article becomes one with a body, so [OutboxPruneSql], run after this, drops it only
     * when the cloud's file carries that body. Nothing is queued while capture is off (the full send of the join carries
     * every exposed body) or for an article without a body here.
     */
    fun resendStatements(cloud: Boolean, folded: Boolean = false): List<String> {
        val sameState = STATE_COLUMNS.joinToString(" AND ") { "b.$it IS a.$it" }
        val sameAsBefore = BODY_COLUMNS.joinToString(" AND ") { "b.$it IS a.$it" }
        val fromCloud = if (cloud) " OR ${keptByCloud("a", folded)}" else ""
        return listOf(
            "UPDATE main.sync_outbox SET heavy = 1 WHERE tbl = 'articles' AND heavy = 0 AND EXISTS (" +
                "SELECT 1 FROM main.articles a WHERE a.id = main.sync_outbox.pk AND ${exposed("a")} AND ${hasBody("a")})",
            // Not one that was exposed before without being noted: an earlier build's work, to be queued by the next sync.
            "INSERT OR REPLACE INTO main.sync_state (key, value) SELECT ${noteKey("a")}, ${noteValue("a")} " +
                "FROM $CANDIDATE k JOIN main.articles a ON a.id = k.id WHERE ${exposed("a")} " +
                "AND NOT EXISTS (SELECT 1 FROM $BEFORE b WHERE b.id = a.id AND NOT ${noted("b")})",
            "INSERT INTO main.sync_outbox (tbl, pk, heavy) SELECT 'articles', a.id, 1 " +
                "FROM $CANDIDATE k JOIN main.articles a ON a.id = k.id " +
                "WHERE (SELECT enabled FROM main.sync_capture WHERE id = 1) = 1 AND ${exposed("a")} AND ${hasBody("a")} " +
                "AND NOT EXISTS (SELECT 1 FROM $BEFORE b WHERE b.id = a.id AND $sameState AND (($sameAsBefore)$fromCloud))",
        )
    }

    /** Whether the file's row [c] and main's row [a] agree in [columns]. The file may still carry a summary beside its content, which main never stores. */
    private fun sameIn(c: String, a: String, columns: List<String>): String = columns.joinToString(" AND ") {
        if (it == "summary") "(CASE WHEN $c.content IS NULL THEN $c.summary END) IS $a.summary" else "$c.$it IS $a.$it"
    }

    /**
     * Whether the cloud file keeps the body of main's article in [alias] for as long as the article is exposed: its row of
     * the same id has that body and is exposed alike. Files keep the rows of one article under several ids apart, so what
     * [FeedIdentitySql.cloudArticles] folds together may be a starred row without the body and a hidden one, which loses it.
     * With [folded], `cloud` is a fold of several files, and one of them must have that row whole ([HELD]).
     * True of an article that is not exposed, or has no body here.
     */
    fun keptByCloud(alias: String, folded: Boolean): String =
        "(NOT ${exposed(alias)} OR NOT ${hasBody(alias)} OR EXISTS (SELECT 1 FROM cloud.articles kc WHERE kc.id = $alias.id " +
            "AND ${sameIn("kc", alias, STATE_COLUMNS + BODY_COLUMNS)}" +
            (if (folded) " AND kc.id IN (SELECT h.id FROM cloud.$HELD h)" else "") + "))"

    /** `ks_exposed_not_held`: the exposed articles with a body of the fold that no file looked at so far holds whole. */
    private const val NOT_HELD = "ks_exposed_not_held"

    /**
     * Creates [HELD] in a receive's fold (`main`), and lists its exposed articles with a body — few — so that the fold's
     * articles are gone through once, not for every file ([holdStatements]).
     */
    val prepareHeldStatements: List<String> = listOf(
        "CREATE TABLE IF NOT EXISTS main.$HELD (id TEXT NOT NULL PRIMARY KEY) WITHOUT ROWID",
        "CREATE TEMP TABLE $NOT_HELD (id TEXT NOT NULL PRIMARY KEY) WITHOUT ROWID",
        "INSERT INTO $NOT_HELD (id) SELECT a.id FROM main.articles a WHERE ${exposed("a")} AND ${hasBody("a")}",
    )

    /** How many articles are left in the list of [prepareHeldStatements]. */
    const val notHeldCount: String = "SELECT COUNT(*) FROM $NOT_HELD"

    /** Moves to [HELD] the listed articles the file attached as `src` holds as the finished fold (`main`) has them. */
    val holdStatements: List<String> = listOf(
        // CROSS JOIN keeps the order: from the short list, by primary key, into the two article tables.
        "INSERT INTO main.$HELD (id) SELECT n.id FROM $NOT_HELD n CROSS JOIN src.articles s ON s.id = n.id " +
            "CROSS JOIN main.articles a ON a.id = n.id WHERE ${sameIn("s", "a", STATE_COLUMNS + BODY_COLUMNS)}",
        "DELETE FROM $NOT_HELD WHERE id IN (SELECT id FROM main.$HELD)",
    )

    /** Whether a full send may leave out the article row of [except], a fold of several files, that equals its own. */
    fun leftOutByFullSend(except: String): String =
        "(NOT ${exposed()} OR NOT $STRIPPABLE OR id IN (SELECT h.id FROM $except.$HELD h))"

    /** Queues every exposed article that has a body here; see `DeltaSync.queueCatchUpOnce`. */
    val queueAllStatement: String =
        "INSERT INTO sync_outbox (tbl, pk, heavy) SELECT 'articles', a.id, 1 FROM articles a WHERE ${exposed("a")} AND ${hasBody("a")}"

    /** [queueAllStatement] for the articles not noted in the state they are in. */
    val queueUnnotedStatement: String = "$queueAllStatement AND NOT ${noted("a")}"

    /** Notes every exposed article in the state it is in, and drops the notes of the others. */
    val noteAllStatements: List<String> = listOf(
        "DELETE FROM sync_state WHERE substr(key, 1, ${SYNC_STATE_KS_EXPOSED_PREFIX.length}) = '$SYNC_STATE_KS_EXPOSED_PREFIX'",
        "INSERT INTO sync_state (key, value) SELECT ${noteKey("a")}, ${noteValue("a")} FROM articles a WHERE ${exposed("a")}",
    )

    private fun noteKey(alias: String): String = "'$SYNC_STATE_KS_EXPOSED_PREFIX' || $alias.id"

    /**
     * What a note holds of the article in [alias]: its star and deletion, and its body — the text itself, since two bodies
     * can share a time and a length. Few articles are ever exposed.
     */
    private fun noteValue(alias: String): String =
        (STATE_COLUMNS + "body_updated_at" + "content" + "summary").joinToString(" || '|' || ") { "quote($alias.$it)" }

    /** Whether the exposed article in [alias] is noted in the state it is in. */
    private fun noted(alias: String): String =
        "EXISTS (SELECT 1 FROM main.sync_state n WHERE n.key = ${noteKey(alias)} AND n.value = ${noteValue(alias)})"
}
