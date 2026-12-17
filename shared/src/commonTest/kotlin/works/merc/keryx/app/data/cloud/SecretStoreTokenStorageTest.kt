package works.merc.keryx.app.data.cloud

import kotlinx.serialization.json.Json
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Result
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

private val SOME_TOKENS = OAuthTokens(accessToken = "at", refreshToken = "rt", expiresAtMillis = 1_000L)

/**
 * A fake [SecretStoreTokenStorage] subclass whose three backend primitives are scripted per test,
 * exercising the outcome-composition policy [save]/[load]/[clear] implement without needing a real
 * OS secret store. This is the CI-visible coverage for that policy: `androidDeviceTest` (the
 * closest thing Android's own KeystoreTokenStorage has to a test) is a separate source-set tree
 * that does not pull in commonTest and needs a connected device or emulator to run at all.
 */
private class FakeSecretBackend(
    fallback: TokenStorage,
    private val storeResult: Boolean = true,
    private val loadResult: String? = null,
    private val loadFailure: CloudStorageException? = null,
    private val clearResult: Boolean = true,
) : SecretStoreTokenStorage(fallback, Json { ignoreUnknownKeys = true }) {
    var storedPayload: String? = null

    override fun storeSecret(payload: String): Boolean {
        if (storeResult) storedPayload = payload
        return storeResult
    }

    override fun loadSecret(): Result<String?> =
        loadFailure?.let { Result.Err(it) } ?: Result.Ok(loadResult)

    override fun clearSecret(): Boolean = clearResult
}

class SecretStoreTokenStorageTest {

    @Test
    fun saveReportsSecureWhenBackendSucceedsAndFallbackHadNothingToClear() {
        val fallback = RecordingTokenStorage(clearOutcome = TokenClearOutcome.CLEARED)
        val storage = FakeSecretBackend(fallback, storeResult = true)

        assertEquals(TokenSaveOutcome.SECURE, storage.save(SOME_TOKENS))
    }

    @Test
    fun saveReportsPlaintextFileWhenBackendSucceedsButAStaleFallbackCopySurvives() {
        val fallback = RecordingTokenStorage(clearOutcome = TokenClearOutcome.DATA_MAY_REMAIN)
        val storage = FakeSecretBackend(fallback, storeResult = true)

        assertEquals(TokenSaveOutcome.PLAINTEXT_FILE, storage.save(SOME_TOKENS))
    }

    @Test
    fun saveFallsThroughToTheFallbacksOwnOutcomeWhenTheBackendWriteFails() {
        val fallback = RecordingTokenStorage(outcome = TokenSaveOutcome.PLAINTEXT_FILE)
        val storage = FakeSecretBackend(fallback, storeResult = false)

        assertEquals(TokenSaveOutcome.PLAINTEXT_FILE, storage.save(SOME_TOKENS))
        assertEquals(SOME_TOKENS, fallback.stored)
    }

    @Test
    fun saveReportsNotPersistedWhenBothTheBackendAndTheFallbackWriteFail() {
        val fallback = RecordingTokenStorage(outcome = TokenSaveOutcome.NOT_PERSISTED)
        val storage = FakeSecretBackend(fallback, storeResult = false)

        assertEquals(TokenSaveOutcome.NOT_PERSISTED, storage.save(SOME_TOKENS))
    }

    @Test
    fun loadDecodesTheBackendsOwnPayloadWhenPresent() {
        val fallback = RecordingTokenStorage()
        val payload = Json.encodeToString(OAuthTokens.serializer(), SOME_TOKENS)
        val storage = FakeSecretBackend(fallback, loadResult = payload)

        assertEquals(Result.Ok(SOME_TOKENS), storage.load())
    }

    @Test
    fun loadFallsBackWhenTheBackendHasNothingStored() {
        val fallback = RecordingTokenStorage()
        fallback.save(SOME_TOKENS)
        val storage = FakeSecretBackend(fallback, loadResult = null)

        assertEquals(Result.Ok(SOME_TOKENS), storage.load())
    }

    @Test
    fun loadFallsBackWhenTheBackendsPayloadIsNotValidJson() {
        val fallback = RecordingTokenStorage()
        fallback.save(SOME_TOKENS)
        val storage = FakeSecretBackend(fallback, loadResult = "not json")

        assertEquals(Result.Ok(SOME_TOKENS), storage.load())
    }

    /**
     * A backend read failure with a usable fallback copy prefers that copy: it is the credentials
     * that exist and work, and reporting the failure would skip a sync the fallback could serve.
     */
    @Test
    fun loadPrefersTheFallbackWhenTheBackendCannotBeRead() {
        val fallback = RecordingTokenStorage()
        fallback.save(SOME_TOKENS)
        val storage = FakeSecretBackend(fallback, loadFailure = CloudStorageException("Keychain is locked"))

        assertEquals(Result.Ok(SOME_TOKENS), storage.load())
    }

    /** With no fallback copy either, a backend read failure is reported so the next attempt retries. */
    @Test
    fun loadPropagatesTheBackendsReadFailureWhenTheFallbackIsEmpty() {
        val fallback = RecordingTokenStorage()
        val storage = FakeSecretBackend(fallback, loadFailure = CloudStorageException("Keychain is locked"))

        val error = assertIs<Result.Err>(storage.load()).exception
        assertIs<CloudStorageException>(error)
    }

    @Test
    fun loadReturnsNullWhenNeitherTheBackendNorTheFallbackHasAnything() {
        val fallback = RecordingTokenStorage()
        val storage = FakeSecretBackend(fallback, loadResult = null)

        assertEquals(Result.Ok(null), storage.load())
    }

    @Test
    fun clearReportsClearedOnlyWhenBothTheBackendAndTheFallbackClear() {
        val fallback = RecordingTokenStorage(clearOutcome = TokenClearOutcome.CLEARED)
        val storage = FakeSecretBackend(fallback, clearResult = true)

        assertEquals(TokenClearOutcome.CLEARED, storage.clear())
    }

    @Test
    fun clearReportsDataMayRemainWhenTheBackendClearFails() {
        val fallback = RecordingTokenStorage(clearOutcome = TokenClearOutcome.CLEARED)
        val storage = FakeSecretBackend(fallback, clearResult = false)

        assertEquals(TokenClearOutcome.DATA_MAY_REMAIN, storage.clear())
    }

    @Test
    fun clearReportsDataMayRemainWhenTheFallbackClearFails() {
        val fallback = RecordingTokenStorage(clearOutcome = TokenClearOutcome.DATA_MAY_REMAIN)
        val storage = FakeSecretBackend(fallback, clearResult = true)

        assertEquals(TokenClearOutcome.DATA_MAY_REMAIN, storage.clear())
    }

    @Test
    fun saveWritesOAuthTokensInTheLegacyFormatWithNoDiscriminator() {
        val storage = FakeSecretBackend(RecordingTokenStorage(), storeResult = true)

        storage.save(SOME_TOKENS)

        assertEquals("""{"accessToken":"at","refreshToken":"rt","expiresAtMillis":1000}""", storage.storedPayload)
    }

    @Test
    fun appPasswordCredentialsRoundTripThroughTheBackend() {
        val credentials = AppPasswordCredentials("https://cloud.example.com", "alice", "alice", "pw")
        val writer = FakeSecretBackend(RecordingTokenStorage(), storeResult = true)
        writer.save(credentials)

        val reader = FakeSecretBackend(RecordingTokenStorage(), loadResult = writer.storedPayload)

        assertEquals(Result.Ok(credentials), reader.load())
    }
}
