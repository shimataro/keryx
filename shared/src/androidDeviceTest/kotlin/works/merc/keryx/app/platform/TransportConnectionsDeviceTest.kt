package works.merc.keryx.app.platform

import works.merc.keryx.app.TransportFixture
import works.merc.keryx.app.deleteDbFiles
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test

/**
 * The files sync sends through Android's [TransportConnections]: requery's bundled SQLite, whose rows have to fit a
 * `CursorWindow` of 2 MiB and whose plain transaction would lock every attached database. The scenarios are
 * [TransportFixture]'s, which desktop and Apple run too.
 */
class TransportConnectionsDeviceTest {
    private val files = mutableListOf<File>()

    @AfterTest
    fun tearDown() = files.forEach { it.deleteDbFiles() }

    private fun newPath(): String = File.createTempFile("keryx-transport-", ".db").also { it.delete(); files += it }.absolutePath

    @Test
    fun bodiesOfSeveralPiecesSurviveABodyFile() = TransportFixture.bodiesSurviveABodyFile(::newPath)

    @Test
    fun largeBodiesAreReadFromASnapshotAndAFold() = TransportFixture.bodiesAreReadFromASnapshotAndAFold(::newPath)

    @Test
    fun aReaderIsNotLockedOutByATransactionReadingAnAttachedDatabase() =
        TransportFixture.aReaderIsNotLockedOutByATransactionReadingAnAttachedDatabase(::newPath)
}
