package works.merc.keryx.app.data.cloud

import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.Result
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * [GoogleDriveStorage.deleteDuplicates] against [DriveEmulator]: of the files sharing a name, the one a lookup by name
 * picks (the lowest id) stays and the others are deleted by id; a single file, or none, is left as it is, and files of
 * other names are never touched.
 */
class GoogleDriveDeleteDuplicatesTest {

    private val name = "keryx-sync.json"

    private fun storage(drive: DriveEmulator) = GoogleDriveStorage(drive.client(), accessTokenProvider = { Result.Ok("tok") })

    private fun DriveEmulator.put(id: String, fileName: String) {
        files[id] = DriveEmulator.DriveFile(id, fileName, 1, "{}".encodeToByteArray())
    }

    @Test
    fun theLowestIdStaysAndTheOthersAreDeleted() = runTest {
        val drive = DriveEmulator()
        drive.put("id000005", name)
        drive.put("id000002", name)
        drive.put("id000009", name)
        drive.put("id000001", "other.json")

        assertIs<Result.Ok<Unit>>(storage(drive).deleteDuplicates("/$name"))

        assertEquals(setOf("id000002", "id000001"), drive.files.keys)
    }

    @Test
    fun aSingleFileOrNoneIsLeftAsItIs() = runTest {
        val drive = DriveEmulator()
        assertIs<Result.Ok<Unit>>(storage(drive).deleteDuplicates("/$name"))
        drive.put("id000003", name)

        assertIs<Result.Ok<Unit>>(storage(drive).deleteDuplicates("/$name"))

        assertEquals(setOf("id000003"), drive.files.keys)
    }
}
