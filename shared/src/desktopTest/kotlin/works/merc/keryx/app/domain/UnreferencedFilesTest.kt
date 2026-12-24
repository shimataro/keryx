package works.merc.keryx.app.domain

import kotlin.test.Test
import kotlin.test.assertEquals

class UnreferencedFilesTest {
    @Test
    fun aFileIsDueOnceSeenUnnamedForTheWholeTime() {
        val first = UnreferencedFiles().seen(listOf("s1", "s2"), 100)
        assertEquals(emptySet(), first.due(109, 10))
        assertEquals(setOf("s1", "s2"), first.due(110, 10))
        // s1 is named in between: it waits anew.
        val again = first.seen(listOf("s2"), 105).seen(listOf("s1", "s2"), 108)
        assertEquals(setOf("s2"), again.due(110, 10))
        assertEquals(setOf("s1", "s2"), again.due(118, 10))
    }

    /** A server time that is too early for once does not make the time since look longer. */
    @Test
    fun aServerTimeThatGoesBackNeverShortensTheWait() {
        val record = UnreferencedFiles().seen(listOf("s"), 100).seen(listOf("s"), 50)
        assertEquals(emptySet(), record.due(109, 10))
        assertEquals(setOf("s"), record.due(110, 10))
    }

    @Test
    fun theRecordIsReadBackAndAnUnreadableOneIsEmpty() {
        val record = UnreferencedFiles(setOf("b"), mapOf("s" to 5L))
        assertEquals(record, UnreferencedFiles.decode(record.encode()))
        for (text in listOf(null, "", "{", "[]")) assertEquals(UnreferencedFiles(), UnreferencedFiles.decode(text))
    }
}
