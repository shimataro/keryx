package works.merc.keryx.app.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Every synced column must be merged by exactly one rule: a last-write-wins field group
 * ([SyncLww]) or a fixed fold rule ([RowFold]). A column in none diverges between devices; a column
 * in two is resolved by two rules that can disagree.
 */
class FieldGroupCoverageTest {

    private fun tableSpec(name: String): TableSpec = TransportSchema.SYNCED_TABLES.first { it.name == name }

    /** Columns each table's LWW groups own (stamps and values). */
    private val groups: Map<String, List<LwwGroup>> = mapOf(
        "folders" to RowFold.FOLDER_GROUPS,
        "tags" to RowFold.TAG_GROUPS,
        "feeds" to RowFold.FEED_ROW_GROUPS + SyncLww.FEED_FOLDER,
        "articles" to RowFold.ARTICLE_GROUPS,
        "feed_tags" to listOf(SyncLww.FEED_TAG),
        "global_settings" to listOf(SyncLww.GLOBAL_SETTING),
    )

    /** Columns folded by a fixed rule instead of a group. */
    private val foldColumns: Map<String, List<String>> = mapOf(
        "folders" to listOf("created_at", "v2_id"),
        "tags" to listOf("created_at", "v2_id"),
        "feeds" to listOf("created_at"),
        // The text follows the body's name ([RowFold.TRANSPORT_TEXT_ASSIGNMENTS]).
        "articles" to listOf("created_at", "cached_at", "updated_at", "deleted_cached_at", "content", "summary"),
        "feed_tags" to emptyList(),
        "global_settings" to emptyList(),
    )

    /**
     * A stamp column is shared by several groups only when it is the same stamp deliberately used
     * for one table's several fields; none exists today, so any overlap is reported.
     */
    private fun owners(table: String): Map<String, List<String>> {
        val owners = mutableMapOf<String, MutableList<String>>()
        groups.getValue(table).forEach { g ->
            g.columns.forEach { owners.getOrPut(it) { mutableListOf() }.add("group(stamp=${g.stamp})") }
        }
        foldColumns.getValue(table).forEach { owners.getOrPut(it) { mutableListOf() }.add("fold-rule") }
        return owners
    }

    @Test
    fun everySyncedTableIsCovered() {
        assertEquals(
            TransportSchema.SYNCED_TABLES.map { it.name }.toSet(),
            groups.keys,
            "every synced table needs its group list in this test",
        )
        assertEquals(groups.keys, foldColumns.keys)
    }

    @Test
    fun everyNonPrimaryKeyColumnBelongsToExactlyOneRule() {
        val problems = mutableListOf<String>()
        for (spec in TransportSchema.SYNCED_TABLES) {
            val owners = owners(spec.name)
            for (column in spec.columnNames) {
                if (column in spec.primaryKey) continue
                val own = owners[column].orEmpty()
                when {
                    own.isEmpty() -> problems += "${spec.name}.$column belongs to no group and no fold rule"
                    own.size > 1 -> problems += "${spec.name}.$column belongs to several rules: $own"
                }
            }
        }
        if (problems.isNotEmpty()) fail(problems.joinToString("\n"))
    }

    @Test
    fun primaryKeyColumnsAreNeverMergedByARule() {
        // The one honest exception would be a PK carried as a group value; none is.
        val problems = mutableListOf<String>()
        for (spec in TransportSchema.SYNCED_TABLES) {
            val owners = owners(spec.name)
            for (pk in spec.primaryKey) {
                if (owners.containsKey(pk)) problems += "${spec.name}.$pk is a primary key but also in ${owners[pk]}"
            }
        }
        if (problems.isNotEmpty()) fail(problems.joinToString("\n"))
    }

    @Test
    fun everyGroupAndFoldColumnExistsInItsTable() {
        val problems = mutableListOf<String>()
        for (spec in TransportSchema.SYNCED_TABLES) {
            val columns = spec.columnNames.toSet()
            owners(spec.name).keys.filterNot { it in columns }.forEach {
                problems += "${spec.name}.$it is named by a group or fold rule but is not a column"
            }
        }
        if (problems.isNotEmpty()) fail(problems.joinToString("\n"))
    }

    @Test
    fun theArticleBodyGroupCarriesFeedIdAndGuidAsValues() {
        // Documented in SyncLww.ARTICLE_BODY: they ride with the body so a fold picks them deterministically.
        val values = SyncLww.ARTICLE_BODY.values
        assertTrue("feed_id" in values && "guid" in values)
        assertTrue("feed_id" !in tableSpec("articles").primaryKey)
    }
}
