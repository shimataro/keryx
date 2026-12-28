package works.merc.keryx.app.domain

import works.merc.keryx.app.core.ArticleBody
import works.merc.keryx.app.domain.TransportFixtures.DEV_A
import works.merc.keryx.app.domain.TransportFixtures.DEV_B
import works.merc.keryx.app.domain.TransportFixtures.DEV_C
import works.merc.keryx.app.domain.TransportFixtures.article
import works.merc.keryx.app.domain.TransportFixtures.baseName
import works.merc.keryx.app.domain.TransportFixtures.deltaName
import works.merc.keryx.app.domain.TransportFixtures.dump
import works.merc.keryx.app.domain.TransportFixtures.exec
import works.merc.keryx.app.domain.TransportFixtures.feed
import works.merc.keryx.app.domain.TransportFixtures.fold
import works.merc.keryx.app.domain.TransportFixtures.localDb
import works.merc.keryx.app.domain.TransportFixtures.merge
import works.merc.keryx.app.domain.TransportFixtures.rows
import works.merc.keryx.app.domain.TransportFixtures.transportFile
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A row's body is decided by its name (`body_kind` / `body_hash`) alone, and its text follows the name: whatever order the
 * files arrive in, and whether or not the text is there yet, every device ends with the same name and with that name's text.
 */
class ArticleBodyNameMergeTest {

    private val url = "https://feed/shared"

    private fun hash(content: String) = ArticleBody.hashOf(content, null)

    /** The only article as `id|text|kind|name of the body|name of the text held`. */
    private fun body(local: File) =
        rows(local, "SELECT id, COALESCE(content, summary), body_kind, body_hash, held_body_hash FROM articles").single()

    private fun held(id: String, content: String) = "$id|$content|2|${hash(content)}|${hash(content)}"

    private fun light(content: String, at: Long, device: String = DEV_A, seq: Long = 1) =
        transportFile(deltaName(device, seq), feed("f1"), article("a1", "f1", updatedAt = at, namesContent = content)) to deltaName(device, seq)

    private fun whole(content: String, at: Long, device: String = DEV_B, seq: Long = 1) =
        transportFile(deltaName(device, seq), feed("f1"), article("a1", "f1", updatedAt = at, content = content)) to deltaName(device, seq)

    private fun <T> permutations(items: List<T>): List<List<T>> =
        if (items.size <= 1) listOf(items) else items.flatMap { first -> permutations(items - first).map { listOf(first) + it } }

    @Test
    fun aReplacedBodyComesWithItsName() {
        val local = localDb(feed("f1"), article("a1", "f1", content = "old"))
        merge(local, whole("new", at = 500).first)
        assertEquals(held("a1", "new"), body(local))
    }

    @Test
    fun aBodyThatReplacesASummaryHasTheContentsKind() {
        val local = localDb(feed("f1"), article("a1", "f1", updatedAt = 900, summary = "s"))
        merge(local, whole("new", at = 100).first)
        assertEquals(held("a1", "new"), body(local))
    }

    @Test
    fun aRowWithoutItsTextLeavesTheTextHeldUntilTheNamedOneArrives() {
        val local = localDb(feed("f1"), article("a1", "f1", content = "old"))

        merge(local, light("new", at = 500).first)
        assertEquals("a1|old|2|${hash("new")}|${hash("old")}", body(local))

        // Another text than the one named changes nothing, even where the device holds none of its own.
        merge(local, whole("other", at = 300, seq = 2).first)
        assertEquals("a1|old|2|${hash("new")}|${hash("old")}", body(local))

        merge(local, whole("new", at = 400).first)
        assertEquals(held("a1", "new"), body(local))
    }

    @Test
    fun aLighterVersionOfTheBodyHeldKeepsTheText() {
        val local = localDb(feed("f1"), article("a1", "f1", content = "same"))
        merge(local, light("same", at = 500).first)
        assertEquals(held("a1", "same"), body(local))
    }

    @Test
    fun namesAndTextsEndUpTheSameInEveryOrderOfMergingAndFolding() {
        val files = listOf(whole("old", at = 100, device = DEV_A), whole("new", at = 200, device = DEV_B), light("new", at = 300, device = DEV_C))
        for (local in listOf(emptyArray(), arrayOf(feed("f1"), article("a1", "f1", updatedAt = 50, content = "first")))) {
            for (order in permutations(files)) {
                val sequential = localDb(*local).also { db -> order.forEach { merge(db, it.first) } }
                assertEquals(held("a1", "new"), body(sequential))
                val folded = fold(*order.toTypedArray())
                assertEquals(listOf("new|${hash("new")}"), rows(folded, "SELECT content, body_hash FROM articles"))
                val viaFold = localDb(*local).also { merge(it, folded) }
                assertEquals(dump(sequential, local = true), dump(viaFold, local = true))
            }
        }
    }

    /** The three [files] folded in every order, both at once and with a base folded from two of them first. */
    private fun everyFold(files: List<Pair<File, TransportFileName>>): List<File> = permutations(files).flatMap { (first, second, third) ->
        listOf(
            fold(first, second, third),
            fold(fold(first, second) to baseName(DEV_A, 1), third),
            fold(first, fold(second, third) to baseName(DEV_A, 1)),
        )
    }

    @Test
    fun aBodyThatComesBackKeepsItsTextInEveryOrderAndGroupingOfFolds() {
        val files = listOf(whole("X", at = 100, device = DEV_A), whole("Y", at = 200, device = DEV_B), whole("X", at = 300, device = DEV_C))
        for (folded in everyFold(files)) {
            assertEquals(listOf("X|${hash("X")}|300"), rows(folded, "SELECT content, body_hash, body_updated_at FROM articles"))
            assertEquals(held("a1", "X"), body(localDb().also { merge(it, folded) }))
        }
    }

    /**
     * The text of X lost to Y before the row naming X again came without it: whether a fold still has it depends on the
     * order ("Sync: a body that comes back without its text can stay without it" in `docs/known-issues.md`), but it never has another one.
     */
    @Test
    fun aBodyThatComesBackWithoutItsTextIsNeverGivenAnotherOne() {
        val files = listOf(whole("X", at = 100, device = DEV_A), whole("Y", at = 200, device = DEV_B), light("X", at = 300, device = DEV_C))
        val folds = everyFold(files).map { rows(it, "SELECT COALESCE(content, 'no text'), body_hash FROM articles").single() }
        assertEquals(setOf("X|${hash("X")}", "no text|${hash("X")}"), folds.toSet())
        // The file with the text gives it back wherever it is merged after the row naming it.
        val local = localDb(feed("f1"), article("a1", "f1", content = "Y")).also { merge(it, files[2].first) }
        assertEquals("a1|Y|2|${hash("X")}|${hash("Y")}", body(local))
        merge(local, files[0].first)
        assertEquals(held("a1", "X"), body(local))
    }

    @Test
    fun aBodyThatComesBackIsNeverLeftWithoutItsPlaceEither() {
        val x = storedBody("X"); val y = storedBody("Y")
        val packX = BodyFileName(5, 1, "a".repeat(32)); val packY = BodyFileName(6, 1, "b".repeat(32))
        fun placed(content: String, place: String, at: Long, device: String) =
            transportFile(deltaName(device, 1), feed("f1"), article("a1", "f1", updatedAt = at, namesContent = content), place) to deltaName(device, 1)
        val first = listOf(whole("X", 100, DEV_A), placed("X", placeRow(x, packX), 100, DEV_A))
        val second = listOf(whole("Y", 200, DEV_B), placed("Y", placeRow(y, packY), 200, DEV_B))
        val third = listOf(whole("X", 300, DEV_C), placed("X", placeRow(x, packX), 300, DEV_C))
        var checked = 0
        for (a in first) for (b in second) for (c in third) for (folded in everyFold(listOf(a, b, c))) {
            assertEquals(listOf("${hash("X")}|300"), rows(folded, "SELECT body_hash, body_updated_at FROM articles"))
            val text = rows(folded, "SELECT content FROM articles").single()
            val place = rows(folded, "SELECT pack FROM body_locations WHERE hash = '${hash("X")}'")
            assertEquals(true, text == "X" || (text == "null" && place == listOf(packX.fileName)), "$text $place")
            if (c === third[0]) assertEquals("X", text)
            checked++
        }
        assertEquals(144, checked)
    }

    @Test
    fun aFoldNeverPutsATextUnderAnotherBodysName() {
        // The text of "new" is in none of the inputs, so the fold has the name alone, in either order.
        val files = listOf(whole("old", at = 100, device = DEV_A), light("new", at = 300, device = DEV_C))
        for (order in permutations(files)) {
            assertEquals(listOf("null|${hash("new")}"), rows(fold(*order.toTypedArray()), "SELECT content, body_hash FROM articles"))
        }
    }

    @Test
    fun twoLocalArticlesFoldedIntoOneKeepTheNamedTextOrElseTheOneThereIs() {
        val edge = transportFile(deltaName(DEV_A, 1), "INSERT INTO feed_edges (a, b) VALUES ('fp', 'fq')")
        fun local(p: String, q: String, vararg more: String) = localDb(
            feed("fp", url = url), feed("fq", url = "https://feed/other"), p, q, *more,
        ).also { merge(it, edge) }
        val old = article("ap1", "fp", guid = "g1", content = "old")
        val new = article("aq1", "fq", guid = "g1", updatedAt = 500, content = "new")
        // The row stored last survives the fold: both ways round.
        assertEquals(held("ap1", "new"), body(local(old, new)))
        assertEquals(held("ap1", "new"), body(local(new, old)))

        val newWithoutText = article("aq1", "fq", guid = "g1", updatedAt = 500, namesContent = "new")
        assertEquals("ap1|old|2|${hash("new")}|${hash("old")}", body(local(old, newWithoutText)))
        assertEquals("ap1|old|2|${hash("new")}|${hash("old")}", body(local(newWithoutText, old)))
    }

    /** Folded two at a time, a body in between can win over the text that the last one names again. */
    @Test
    fun severalLocalArticlesFoldedIntoOneKeepTheNamedTextWhicheverIsFoldedFirst() {
        val edges = transportFile(deltaName(DEV_A, 1), "INSERT INTO feed_edges (a, b) VALUES ('fp', 'fq'), ('fq', 'fr')")
        val feeds = arrayOf(feed("fp", url = url), feed("fq", url = "https://feed/q"), feed("fr", url = "https://feed/r"))
        fun merged(rows: List<String>) = body(localDb(*feeds, *rows.toTypedArray()).also { merge(it, edges) })

        // The rows are folded in the order of their ids; the one stored last survives.
        for (feedIds in permutations(listOf("fp", "fq", "fr"))) {
            val (first, between, last) = feedIds
            val named = article("a$first", first, guid = "g1", updatedAt = 100, content = "x")
            val other = article("a$between", between, guid = "g1", updatedAt = 200, content = "y")
            val nameOnly = article("a$last", last, guid = "g1", updatedAt = 300, namesContent = "x")
            for (stored in permutations(listOf(named, other, nameOnly))) {
                assertEquals(held("afp", "x"), merged(stored), "$feedIds, stored as $stored")
            }
            // With the named text on none of them, a text there is stays readable under its own name.
            val unknown = article("a$last", last, guid = "g1", updatedAt = 300, namesContent = "z")
            val (_, text, _, name, heldName) = merged(listOf(named, other, unknown)).split("|")
            assertEquals(hash("z"), name)
            assertEquals(hash(text), heldName)
        }
    }

    @Test
    fun localArticlesFoldedIntoOneKeepTheTextTheCloudRowNames() {
        val feeds = arrayOf(feed("fp", url = url), feed("fq", url = "https://feed/q"))
        val local = listOf(
            article("afp", "fp", guid = "g1", updatedAt = 100, content = "x"), article("afq", "fq", guid = "g1", updatedAt = 200, content = "y"),
        )
        for (named in listOf("x" to "y", "y" to "x")) for (cloudFeeds in listOf(listOf("fp"), listOf("fq"), listOf("fp", "fq"))) {
            for (stored in permutations(local)) for (winning in listOf(true, false)) {
                // "x" is the older text here, so only the cloud's stamp can make it the winner; it comes without its text.
                val at = if (winning) 300L else 50L
                val rows = cloudFeeds.map { article("a$it", it, guid = "g1", updatedAt = at, namesContent = named.first) }
                val cloud = transportFile(
                    deltaName(DEV_A, 1), feed("fp", url = url), feed("fq", url = "https://feed/q"), *rows.toTypedArray(),
                    "INSERT INTO feed_edges (a, b) VALUES ('fp', 'fq')",
                )
                val merged = localDb(*feeds, *stored.toTypedArray()).also { merge(it, cloud) }
                assertEquals(held("afp", if (winning) named.first else "y"), body(merged), "$named from $cloudFeeds, $winning, stored as $stored")
            }
        }
    }

    @Test
    fun aLocalBodyThatHasNoNameYetIsNotLostToARowWithoutOne() {
        val local = localDb(
            feed("fp", url = url), feed("fq", url = "https://feed/other"),
            article("ap1", "fp", guid = "g1", updatedAt = 500), article("aq1", "fq", guid = "g1", content = "old"),
        )
        // As the migration to version 4 leaves it.
        TransportFixtures.connect(local).use { c ->
            c.createStatement().use { it.execute("UPDATE articles SET body_kind = 0, body_hash = NULL, held_body_hash = NULL") }
        }
        merge(local, transportFile(deltaName(DEV_A, 1), "INSERT INTO feed_edges (a, b) VALUES ('fp', 'fq')"))
        assertEquals("ap1|old|2|null|null", body(local))
        exec(local) // names it
        assertEquals("ap1|old|2|${hash("old")}|${hash("old")}", body(local))
    }
}
