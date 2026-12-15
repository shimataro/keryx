package works.merc.keryx.app.data.cloud

import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.valueOrNull
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class KeychainTokenStorageTest {

    // A throwaway service per run, so the test never meets (or removes) a real Keryx item.
    private val service = "works.merc.keryx.test.${Random.nextLong().toULong()}"
    private val storage = KeychainTokenStorage(account = "dropbox", service = service)

    @AfterTest
    fun tearDown() {
        storage.clear()
    }

    @Test
    fun tokensRoundTripThroughTheKeychain() {
        val tokens = OAuthTokens(accessToken = "AT", refreshToken = "RT", expiresAtMillis = 42L)

        assertEquals(TokenSaveOutcome.SECURE, storage.save(tokens))
        assertEquals(Result.Ok(tokens), storage.load())
    }

    @Test
    fun appPasswordCredentialsRoundTripThroughTheKeychain() {
        val credentials = AppPasswordCredentials(
            serverUrl = "https://cloud.example.com",
            userId = "alice",
            loginName = "alice@example.com",
            appPassword = "app-password",
        )

        assertEquals(TokenSaveOutcome.SECURE, storage.save(credentials))
        assertEquals(Result.Ok(credentials), storage.load())
    }

    @Test
    fun savingAgainReplacesTheItem() {
        storage.save(OAuthTokens(accessToken = "old"))
        storage.save(OAuthTokens(accessToken = "new"))

        assertEquals("new", (storage.load().valueOrNull as? OAuthTokens)?.accessToken)
    }

    @Test
    fun savingOverAnExistingItemUpdatesItInPlace() {
        val first = OAuthTokens(accessToken = "AT1", refreshToken = "RT1", expiresAtMillis = 1L)
        val second = OAuthTokens(accessToken = "AT2", refreshToken = "RT2", expiresAtMillis = 2L)

        // The first save adds the item; the second takes the update path (the item already exists).
        assertEquals(TokenSaveOutcome.SECURE, storage.save(first))
        assertEquals(TokenSaveOutcome.SECURE, storage.save(second))
        assertEquals(Result.Ok(second), storage.load())

        // Still exactly one item: a single clear leaves nothing behind.
        assertEquals(TokenClearOutcome.CLEARED, storage.clear())
        assertEquals(Result.Ok(null), storage.load())
    }

    @Test
    fun clearRemovesTheItemAndToleratesNone() {
        storage.save(OAuthTokens(accessToken = "AT"))

        assertEquals(TokenClearOutcome.CLEARED, storage.clear())
        assertEquals(Result.Ok(null), storage.load())
        assertEquals(TokenClearOutcome.CLEARED, storage.clear())
    }

    @Test
    fun providersAreKeptApart() {
        val other = KeychainTokenStorage(account = "onedrive", service = service)
        storage.save(OAuthTokens(accessToken = "dropbox-token"))
        other.save(OAuthTokens(accessToken = "onedrive-token"))
        try {
            assertEquals("dropbox-token", (storage.load().valueOrNull as? OAuthTokens)?.accessToken)
            assertEquals("onedrive-token", (other.load().valueOrNull as? OAuthTokens)?.accessToken)
        } finally {
            other.clear()
        }
    }
}
