package works.merc.keryx.app.ui.home

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import works.merc.keryx.app.domain.ArticleListRow
import works.merc.keryx.app.presentation.home.ArticleListMode
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.fail

/**
 * Deterministic reproduction of a **known, unfixed** crash — see "Article list crashes the UI thread
 * during heavy scroll + selection churn" in `docs/known-issues.md`.
 *
 * Scrolling the article list while the selected article changes repeatedly kills the AWT event
 * thread with `IllegalArgumentException: onReuse is only expected on attached node`, thrown from
 * inside Compose's own lazy-list item recycling (`LayoutNode.onReuse` <- `Applier.reuse` <-
 * `LazyListState.onScroll`). It is a Compose Multiplatform defect, not a misuse of the API here,
 * and no workaround in the scrolling itself was found short of dropping scroll-into-view entirely.
 * `ArticleRow` is mitigated instead: it has few enough layout nodes not to reach the crash here.
 *
 * `performMouseInput { scroll(...) }` drives the same desktop path as a real wheel scroll
 * (`onMouseWheelEvent` -> `MouseWheelScrollingLogic` -> `LazyListState.onScroll` ->
 * `forceRemeasure`), so no manual interaction is needed. The selection change and the wheel event
 * must alternate at least 15 times: with the row's pre-mitigation structure, below that it does not
 * reproduce at all, and at 15 it reproduces every run.
 *
 * **Disabled on purpose** while the bug is outstanding. Dropping the [Ignore] alone proves nothing:
 * the mitigated `ArticleRow` passes whether or not the upstream fix has landed. After a Compose
 * upgrade, first rebuild the row's pre-mitigation structure (12 layout nodes), then run this a few
 * times, as "Re-checking after a library update" in that entry describes — it also says what to
 * remove once this passes repeatedly there.
 */
@OptIn(ExperimentalTestApi::class)
@Ignore("Known upstream Compose bug — see docs/known-issues.md")
class ArticleReuseCrashRepro {

    /** Comfortably past the measured threshold of 15. */
    private val cycles = 60

    /** Long enough that rows are pushed out of, and pulled back into, the reuse pool. */
    private val itemCount = 300

    @Test
    fun scrollingWhileSelectionChangesDoesNotCrash() {
        val failures = runScrollHammer()
        if (failures.isEmpty()) return
        fail("Reproduced (${failures.size}): ${failures.first().stackTraceToString()}")
    }

    /**
     * Exercises article-list scrolling and selection changes while collecting failures.
     *
     * @return All failures captured during the test, including uncaught exceptions from the AWT event thread.
     */
    private fun runScrollHammer(): List<Throwable> {
        val captured = mutableListOf<Throwable>()
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, throwable -> synchronized(captured) { captured += throwable } }
        try {
            runDesktopComposeUiTest {
                val items = List(itemCount) { reproArticle("a$it", publishedAt = it.toLong()) }
                lateinit var state: LazyListState
                var selected by mutableStateOf<ArticleListRow?>(null)
                var revealRequest by mutableStateOf(0)

                setContent {
                    state = rememberLazyListState()
                    ArticleListPaneContent(
                        articles = items,
                        feedTitles = mapOf("f1" to "Some Feed With A Fairly Long Title"),
                        selectedId = selected?.id,
                        revealRequest = revealRequest,
                        listMode = ArticleListMode.All,
                        onSelectListMode = {},
                        onSetNewestFirst = {},
                        onMarkAllRead = {},
                        onSelectArticle = {},
                        onSwipeArticle = { _, _ -> },
                        modifier = Modifier.size(360.dp, 400.dp),
                        listState = state,
                    )
                }
                waitForIdle()

                repeat(cycles) { cycle ->
                    onRoot().performMouseInput { scroll(12f) }
                    waitForIdle()
                    onRoot().performMouseInput { scroll(-12f) }
                    waitForIdle()
                    // Stands in for key auto-repeat moving the selection under the scroll.
                    selected = items[(cycle * 7) % items.size]
                    // The scroll-into-view effect keys on revealRequest, not on selectedId: without
                    // this bump it never runs, and the harness passes whether or not the bug is there.
                    revealRequest++
                    waitForIdle()
                }
            }
        } catch (t: Throwable) {
            synchronized(captured) { captured += t }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        }
        return synchronized(captured) { captured.toList() }
    }
}

/**
 * Creates a deterministic synthetic article for regression-test data.
 *
 * @param id The article identifier.
 * @param publishedAt The publication timestamp used to populate the article and derive its read and starred flags.
 * @return The generated article record.
 */
private fun reproArticle(id: String, publishedAt: Long): ArticleListRow = ArticleListRow(
    id = id,
    feed_id = "f1",
    title = "Article $id",
    url = "u$id",
    published_at = publishedAt,
    created_at = 0L,
    is_read = if (publishedAt % 2 == 0L) 1L else 0L,
    is_starred = if (publishedAt % 5 == 0L) 1L else 0L,
)
