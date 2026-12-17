package works.merc.keryx.app.data.cloud

import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.valueOrNull
import works.merc.keryx.app.platform.AppDirs
import works.merc.keryx.app.platform.FileIO
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class FileTokenStorageTest {
    private val dir = FileIO.join(AppDirs.tempDir(), "token-storage-test-${Random.nextInt()}")
    private val storage = FileTokenStorage(dirOverride = dir)

    @AfterTest
    fun cleanup() {
        // A permission-manipulating test may still hold the directory read-only, or the token
        // file itself read-only (Windows), if it failed before its own finally block ran;
        // restore write access so cleanup can actually delete.
        runCatching {
            Files.setPosixFilePermissions(Paths.get(dir), PosixFilePermission.values().toSet())
        }
        File(FileIO.join(dir, ".dropbox_tokens.json")).setWritable(true)
        FileIO.delete(FileIO.join(dir, ".dropbox_tokens.json"))
    }

    private fun withCapturedLogRecords(block: () -> Unit): List<LogRecord> {
        val logger = Logger.getLogger(Log.LOGGER_NAME)
        val captured = mutableListOf<LogRecord>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) { captured.add(record) }
            override fun flush() {}
            override fun close() {}
        }
        logger.addHandler(handler)
        try {
            block()
        } finally {
            logger.removeHandler(handler)
        }
        return captured
    }

    /**
     * Forces a delete/replace of the token file to fail, runs [block], then undoes it.
     * POSIX (Linux/macOS): strips write permission from the containing directory, since it's
     * the directory's permissions — not the file's own — that gate unlink/rename there.
     * Windows: NTFS exposes no POSIX permission view, but marking the token file itself
     * read-only makes DeleteFile/MoveFileEx fail with ERROR_ACCESS_DENIED, the Windows-native
     * equivalent failure.
     */
    private fun withReadOnlyTokenTarget(block: () -> Unit) {
        val path = Paths.get(dir)
        val original = try {
            Files.getPosixFilePermissions(path)
        } catch (_: UnsupportedOperationException) {
            withReadOnlyTokenFile(block)
            return
        }
        Files.setPosixFilePermissions(path, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE))
        try {
            block()
        } finally {
            Files.setPosixFilePermissions(path, original)
        }
    }

    private fun withReadOnlyTokenFile(block: () -> Unit) {
        val tokenFile = File(FileIO.join(dir, ".dropbox_tokens.json"))
        tokenFile.setReadOnly()
        try {
            block()
        } finally {
            tokenFile.setWritable(true)
        }
    }

    @Test
    fun saveThenLoadRoundTrips() {
        val tokens = OAuthTokens(
            accessToken = "access-123",
            refreshToken = "refresh-456",
            expiresAtMillis = 1_700_000_000_000L,
        )
        storage.save(tokens)
        val loaded = storage.load()
        assertEquals(Result.Ok(tokens), loaded)
    }

    /**
     * This class *is* the plaintext fallback, so it never reports a secure save — not even on the
     * happy path. It does have to tell a landed write apart from one that failed outright, though:
     * `CloudSession` raises a different notification-center warning for each, and only the second one loses the
     * tokens when the app exits.
     */
    @Test
    fun saveReportsThePlaintextFileOnSuccessAndNotPersistedOnFailure() {
        assertEquals(
            TokenSaveOutcome.PLAINTEXT_FILE,
            storage.save(OAuthTokens(accessToken = "access-123")),
            "a successful plaintext write is still not secure",
        )

        // A regular file where the data directory is expected makes both mkdirs() and the write fail.
        val blockingFile = FileIO.join(AppDirs.tempDir(), "token-block-${Random.nextInt()}")
        FileIO.writeText(blockingFile, "not a directory")
        try {
            assertEquals(
                TokenSaveOutcome.NOT_PERSISTED,
                FileTokenStorage(dirOverride = blockingFile).save(OAuthTokens(accessToken = "access-123")),
                "a failed write must not claim the tokens are readable in the fallback file",
            )
        } finally {
            FileIO.delete(blockingFile)
        }
    }

    @Test
    fun loadReturnsNullWhenNoFileExists() {
        assertEquals(Result.Ok(null), storage.load())
    }

    @Test
    fun loadReturnsNullOnCorruptContent() {
        FileIO.writeText(FileIO.join(dir, ".dropbox_tokens.json"), "{ not valid json")
        assertEquals(Result.Ok(null), storage.load())
    }

    /** Undecodable bytes are permanently unusable, like malformed JSON — not a read failure to retry. */
    @Test
    fun loadReturnsNullOnInvalidUtf8() {
        File(dir).mkdirs()
        File(FileIO.join(dir, ".dropbox_tokens.json")).writeBytes(byteArrayOf(0xFF.toByte()))

        assertEquals(Result.Ok(null), storage.load())
    }

    @Test
    fun loadReportsAnErrorWhenTheFileCannotBeRead() {
        // A directory where the token file is expected: it "exists", but readText() fails.
        val tokenPath = File(FileIO.join(dir, ".dropbox_tokens.json"))
        tokenPath.mkdirs()
        try {
            val error = assertIs<Result.Err>(storage.load()).exception
            assertIs<CloudStorageException>(error)
        } finally {
            tokenPath.deleteRecursively()
        }
    }

    @Test
    fun loadReportsAnErrorWhenParentDirectoryIsInaccessible() {
        // When the parent directory cannot be traversed, File.exists() returns false even though the
        // file is present. That used to be treated as "no credentials stored". Removing execute
        // permission makes the open itself fail with an access error, which must be reported as a
        // transient read failure so the next sync retries.
        storage.save(OAuthTokens(accessToken = "access-123"))
        val path = Paths.get(dir)
        val original = try {
            Files.getPosixFilePermissions(path)
        } catch (_: UnsupportedOperationException) {
            return // non-POSIX filesystem: cannot reproduce this failure mode.
        }
        try {
            Files.setPosixFilePermissions(
                path,
                setOf(PosixFilePermission.OWNER_WRITE),
            )
            val error = assertIs<Result.Err>(storage.load()).exception
            assertIs<CloudStorageException>(error)
        } finally {
            Files.setPosixFilePermissions(path, original)
        }
    }

    @Test
    fun saveDoesNotThrowWhenFileCannotBeWritten() {
        // dirOverride points at an existing regular FILE, so the token path's parent is not a
        // directory and writeText fails. save() must swallow the failure rather than propagate it
        // (which would otherwise abort the connect flow after the token is already held in memory).
        val blockingFile = FileIO.join(AppDirs.tempDir(), "token-block-${Random.nextInt()}")
        FileIO.writeText(blockingFile, "not a directory")
        try {
            val storage = FileTokenStorage(dirOverride = blockingFile)
            storage.save(OAuthTokens(accessToken = "access-123")) // must not throw
            assertEquals(Result.Ok(null), storage.load())
        } finally {
            FileIO.delete(blockingFile)
        }
    }

    @Test
    fun savedTokenFileIsNotReadableByGroupOrOthers() {
        // The refresh token must never be group/world-readable, even transiently. On POSIX
        // filesystems verify the persisted file is owner-only; skip elsewhere (e.g. Windows).
        val path = java.nio.file.Paths.get(FileIO.join(dir, ".dropbox_tokens.json"))
        storage.save(OAuthTokens(accessToken = "access-123", refreshToken = "refresh-456"))
        val perms = try {
            java.nio.file.Files.getPosixFilePermissions(path)
        } catch (_: UnsupportedOperationException) {
            return // non-POSIX filesystem: nothing to assert
        }
        val forbidden = setOf(
            java.nio.file.attribute.PosixFilePermission.GROUP_READ,
            java.nio.file.attribute.PosixFilePermission.OTHERS_READ,
        )
        assertEquals(emptySet(), perms.intersect(forbidden), "Token file must not be group/other readable")
    }

    @Test
    fun clearDeletesFileAndSubsequentLoadReturnsNull() {
        storage.save(OAuthTokens(accessToken = "access-123"))
        assertEquals("access-123", (storage.load().valueOrNull as? OAuthTokens)?.accessToken)

        assertEquals(TokenClearOutcome.CLEARED, storage.clear(), "a delete that landed must report a cleared store")

        assertEquals(Result.Ok(null), storage.load())
    }

    @Test
    fun saveDoesNotLeaveTempFileBehind() {
        storage.save(OAuthTokens(accessToken = "access-123"))
        assertFalse(File(FileIO.join(dir, ".dropbox_tokens.json.tmp")).exists())
    }

    @Test
    fun saveFailureLeavesPreviousTokenFileIntact() {
        // save() writes to a temp file and atomically replaces the target, so a failure partway
        // through (here: the directory becomes unwritable) must never truncate the existing file.
        storage.save(OAuthTokens(accessToken = "original"))

        withReadOnlyTokenTarget {
            storage.save(OAuthTokens(accessToken = "replacement")) // must not throw
        }

        assertEquals("original", (storage.load().valueOrNull as? OAuthTokens)?.accessToken)
    }

    @Test
    fun clearLogsWarningWhenDeleteReturnsFalse() {
        storage.save(OAuthTokens(accessToken = "access-123"))

        val records = mutableListOf<LogRecord>()
        var outcome: TokenClearOutcome? = null
        withReadOnlyTokenTarget {
            records += withCapturedLogRecords { outcome = storage.clear() } // must not throw
        }

        assertEquals(
            TokenClearOutcome.DATA_MAY_REMAIN,
            outcome,
            "a token file that survived the delete must not be reported as cleared",
        )
        assertTrue(
            records.any { it.message.contains("delete returned false") },
            "expected a warning about the failed delete, got: ${records.map { it.message }}",
        )
    }

    /**
     * The regression [TokenClearOutcome] exists for: `load()` cannot stand in for "the file is
     * gone". A token file whose JSON no longer decodes is reported as absent by [FileTokenStorage.load]
     * while the refresh token inside it stays perfectly readable on disk, so a failed delete of such
     * a file must still report [TokenClearOutcome.DATA_MAY_REMAIN]. `KeystoreTokenStorage.save()`
     * used to infer its plaintext cleanup from `load()` and therefore claimed
     * [TokenSaveOutcome.SECURE] in exactly this state, leaving the copy unreported and unwarned.
     */
    @Test
    fun clearReportsDataMayRemainForASurvivingMalformedFile() {
        // Truncated mid-value: no longer decodes, yet both tokens are plainly readable in the bytes.
        FileIO.writeText(
            FileIO.join(dir, ".dropbox_tokens.json"),
            "{\"accessToken\":\"access-123\",\"refreshToken\":\"refresh-456",
        )

        withReadOnlyTokenTarget {
            assertEquals(Result.Ok(null), storage.load(), "a malformed token file must decode to null")
            assertEquals(
                TokenClearOutcome.DATA_MAY_REMAIN,
                storage.clear(),
                "a malformed file that survived the delete must not be reported as cleared",
            )
        }
    }

    @Test
    fun appPasswordCredentialsRoundTrip() {
        val credentials = AppPasswordCredentials("https://cloud.example.com", "alice", "alice@example.com", "pw")

        assertEquals(TokenSaveOutcome.PLAINTEXT_FILE, storage.save(credentials))

        assertEquals(Result.Ok(credentials), storage.load())
    }

    @Test
    fun aTokenFileWrittenByAnOlderBuildStillLoads() {
        File(dir).mkdirs()
        File(FileIO.join(dir, ".dropbox_tokens.json")).writeText("""{"accessToken":"AT","refreshToken":"RT","expiresAtMillis":5}""")

        assertEquals(Result.Ok(OAuthTokens(accessToken = "AT", refreshToken = "RT", expiresAtMillis = 5L)), storage.load())
    }
}
