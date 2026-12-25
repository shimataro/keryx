package works.merc.keryx.app.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RefreshWritesTest {
    @Test
    fun aSnapshotTakenWhileARefreshWritesTellsNothingAboutItsFeed() {
        val writes = RefreshWrites()
        assertEquals(0, writes.snapshot().of("f"))

        writes.begin("f")
        val during = writes.snapshot()
        assertNull(during.of("f"))
        assertEquals(0, during.of("other"))

        writes.end("f")
        assertNull(during.of("f"))
        assertEquals(1, writes.snapshot().of("f"))
        assertEquals(1, writes.count("f"))
    }

    @Test
    fun aFeedIsBeingWrittenUntilTheLastOfItsRefreshesIsOver() {
        val writes = RefreshWrites()
        repeat(2) { writes.begin("f") }
        writes.end("f")
        assertNull(writes.snapshot().of("f"))
        writes.end("f")
        assertEquals(2, writes.snapshot().of("f"))
    }
}
