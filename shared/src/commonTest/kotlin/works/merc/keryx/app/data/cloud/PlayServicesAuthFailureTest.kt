package works.merc.keryx.app.data.cloud

import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Result
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class PlayServicesAuthFailureTest {

    @Test
    fun networkErrorIsAStorageError() {
        assertIs<CloudStorageException>(playServicesAuthFailure(7, "offline").exception)
    }

    @Test
    fun internalErrorIsAStorageError() {
        assertIs<CloudStorageException>(playServicesAuthFailure(8, "internal").exception)
    }

    @Test
    fun timeoutIsAStorageError() {
        assertIs<CloudStorageException>(playServicesAuthFailure(15, "timed out").exception)
    }

    @Test
    fun connectionSuspendedDuringCallIsAStorageError() {
        assertIs<CloudStorageException>(playServicesAuthFailure(20, "suspended").exception)
    }

    @Test
    fun everyOtherStatusIsAnAuthError() {
        listOf(0, 1, 4, 10, 16, 12500).forEach { status ->
            assertIs<CloudAuthException>(playServicesAuthFailure(status, "failed").exception)
        }
    }

    @Test
    fun aFailureThatIsNotAnApiExceptionIsAnAuthError() {
        assertIs<CloudAuthException>(playServicesAuthFailure(null, "failed").exception)
    }

    @Test
    fun theMessageIsPreservedForTheLog() {
        assertEquals("offline", playServicesAuthFailure(7, "offline").exception.messageText)
    }
}
