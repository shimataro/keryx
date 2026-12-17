package works.merc.keryx.app.data.cloud

import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.Result
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** [DriveEmulator]'s emulation of `files.list`'s lag: [DriveEmulator.hideFromListings] and [DriveEmulator.hideIdFromListings]. */
class DriveEmulatorTest {

    private val name = "ks-copies.db.gz"

    /** An emulator holding two copies of [name] and one other file, and a storage on it. */
    private fun twoCopies(): Pair<DriveEmulator, GoogleDriveStorage> {
        val drive = DriveEmulator()
        for (id in listOf("idcopy0001", "idcopy0002")) drive.files[id] = DriveEmulator.DriveFile(id, name, 1, byteArrayOf(1))
        drive.files["idother001"] = DriveEmulator.DriveFile("idother001", "other.db.gz", 1, byteArrayOf(2))
        return drive to GoogleDriveStorage(drive.client(), accessTokenProvider = { Result.Ok("tok") })
    }

    /** The revisions of the copies of [name] a full listing shows. */
    private suspend fun GoogleDriveStorage.listedCopies(): Set<String> {
        val listed = list("")
        assertIs<Result.Ok<List<CloudFileEntry>>>(listed)
        return listed.value.filter { it.name == name }.mapTo(mutableSetOf()) { it.rev }
    }

    @Test
    fun hidingANameLeavesOutEveryCopyOfItForThatManyFullListings() = runTest {
        val (drive, storage) = twoCopies()
        drive.hideFromListings(name, 1)
        assertEquals(emptySet(), storage.listedCopies(), "the next listing shows neither copy")
        assertEquals(setOf("idcopy0001:1", "idcopy0002:1"), storage.listedCopies(), "the one after shows both")
    }

    @Test
    fun hidingANameLeavesOutEveryCopyOfItForThatManyQueriesByName() = runTest {
        val (drive, storage) = twoCopies()
        drive.hideFromListings(name, 1)
        assertEquals(Result.Ok(null), storage.metadata("/$name"), "the next query by name finds no copy")
        val found = storage.metadata("/$name")
        assertIs<Result.Ok<CloudFileMeta?>>(found)
        assertEquals("idcopy0001:1", found.value?.rev, "the one after finds them (the lowest id)")
    }

    @Test
    fun hidingANameLeavesTheOtherFilesListed() = runTest {
        val (drive, storage) = twoCopies()
        drive.hideFromListings(name, 1)
        val listed = storage.list("")
        assertIs<Result.Ok<List<CloudFileEntry>>>(listed)
        assertEquals(listOf("other.db.gz"), listed.value.map { it.name })
    }

    @Test
    fun hidingAnIdLeavesOutThatCopyAlone() = runTest {
        val (drive, storage) = twoCopies()
        drive.hideIdFromListings("idcopy0001", 1)
        assertEquals(setOf("idcopy0002:1"), storage.listedCopies(), "the other copy is still listed")
        assertEquals(setOf("idcopy0001:1", "idcopy0002:1"), storage.listedCopies(), "both, the listing after")
    }
}
