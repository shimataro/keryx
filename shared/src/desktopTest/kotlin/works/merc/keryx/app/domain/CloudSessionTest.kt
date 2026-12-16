package works.merc.keryx.app.domain

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import works.merc.keryx.app.FakeTokenStorage
import works.merc.keryx.app.core.AppNotificationAction
import works.merc.keryx.app.core.AppNotificationLevel
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.CloudStorageType
import works.merc.keryx.app.core.ErrorKind
import works.merc.keryx.app.core.InfoDialogText
import works.merc.keryx.app.core.NotificationText
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.errorKind
import works.merc.keryx.app.data.cloud.AppPasswordCredentials
import works.merc.keryx.app.data.cloud.CloudCredentials
import works.merc.keryx.app.data.cloud.CloudStorage
import works.merc.keryx.app.data.cloud.DropboxAuthManager
import works.merc.keryx.app.data.cloud.DropboxStorage
import works.merc.keryx.app.data.cloud.OAuthTokens
import works.merc.keryx.app.data.cloud.TokenSaveOutcome
import works.merc.keryx.app.data.cloud.nextcloud.NextcloudStorage
import works.merc.keryx.app.data.cloud.oauthAccessToken
import works.merc.keryx.app.di.nextcloudProvider
import works.merc.keryx.app.singleProviderCloudSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CloudSessionTest {
    private fun client(handler: MockRequestHandler): HttpClient =
        HttpClient(MockEngine(handler)) { expectSuccess = false }

    private fun authManager(handler: MockRequestHandler): DropboxAuthManager =
        DropboxAuthManager(client(handler), clock = Clock { 1_000_000L })

    private fun session(
        tokenStorage: FakeTokenStorage,
        clientId: String = "APPKEY",
        authHandler: MockRequestHandler = { respond("{}", HttpStatusCode.OK) },
        clock: Clock = Clock { 0L },
        selectedType: () -> CloudStorageType? = { CloudStorageType.DROPBOX },
        notificationCenter: NotificationCenter = NotificationCenter(),
        accessTokenProvider: (suspend () -> Result<String?>)? = null,
        platformRevoke: suspend () -> Result<Unit> = { Result.Ok(Unit) },
    ) = singleProviderCloudSession(
        client = client(authHandler),
        tokenStorage = tokenStorage,
        authManager = authManager(authHandler),
        clientId = clientId,
        clock = clock,
        accessTokenProvider = accessTokenProvider,
        platformRevoke = platformRevoke,
        selectedType = selectedType,
        notificationCenter = notificationCenter,
    )

    @Test
    fun isConnectedFalseWhenClientIdEmpty() {
        val storage = FakeTokenStorage(OAuthTokens("AT"))
        val s = session(storage, clientId = "")
        assertTrue(!s.isConnected())
    }

    @Test
    fun isConnectedFalseWhenNoTokensStored() {
        val storage = FakeTokenStorage(null)
        val s = session(storage, clientId = "APPKEY")
        assertTrue(!s.isConnected())
    }

    @Test
    fun isConnectedFalseWhenNothingSelected() {
        val storage = FakeTokenStorage(OAuthTokens("AT"))
        val s = session(storage, clientId = "APPKEY", selectedType = { null })
        assertTrue(!s.isConnected())
        assertNull(s.connectedType())
        assertNull(s.current())
    }

    @Test
    fun isConnectedTrueWhenSelectedConfiguredAndTokensPresent() {
        val storage = FakeTokenStorage(OAuthTokens("AT"))
        val s = session(storage, clientId = "APPKEY")
        assertTrue(s.isConnected())
        assertEquals(CloudStorageType.DROPBOX, s.connectedType())
    }

    @Test
    fun connectFlowReturnsNullWhenClientIdEmpty() {
        val storage = FakeTokenStorage(null)
        val s = session(storage, clientId = "")
        assertNull(s.connectFlow(CloudStorageType.DROPBOX))
    }

    @Test
    fun connectFlowReturnedWhenConfigured() {
        val storage = FakeTokenStorage(null)
        val s = session(storage, clientId = "APPKEY")
        assertNotNull(s.connectFlow(CloudStorageType.DROPBOX))
    }

    @Test
    fun currentReturnsNullWhenClientIdEmpty() {
        val storage = FakeTokenStorage(OAuthTokens("AT"))
        val s = session(storage, clientId = "")
        assertNull(s.current())
    }

    @Test
    fun currentReturnsNullWhenNoTokensStored() {
        val storage = FakeTokenStorage(null)
        val s = session(storage, clientId = "APPKEY")
        assertNull(s.current())
    }

    @Test
    fun currentReturnsCloudStorageWhenConnected() {
        val storage = FakeTokenStorage(OAuthTokens("AT"))
        val s = session(storage, clientId = "APPKEY")
        assertNotNull(s.current())
    }

    @Test
    fun saveCredentialsPersistsToTokenStorage() = runBlocking {
        val storage = FakeTokenStorage(null)
        val s = session(storage, clientId = "APPKEY")

        s.saveCredentials(CloudStorageType.DROPBOX, OAuthTokens("AT", "RT"))

        assertEquals("AT", (storage.stored as? OAuthTokens)?.accessToken)
        assertEquals("RT", (storage.stored as? OAuthTokens)?.refreshToken)
    }

    @Test
    fun saveCredentialsRaisesNoNotificationWhenStoredSecurely() = runBlocking {
        val center = NotificationCenter()
        val s = session(FakeTokenStorage(null, outcome = TokenSaveOutcome.SECURE), notificationCenter = center)

        s.saveCredentials(CloudStorageType.DROPBOX, OAuthTokens("AT", "RT"))

        assertEquals(emptyList(), center.items.value)
    }

    @Test
    fun saveCredentialsWarnsWhenTheTokenOnlyReachedThePlaintextFallback() = runBlocking {
        val center = NotificationCenter()
        val s = session(FakeTokenStorage(null, outcome = TokenSaveOutcome.PLAINTEXT_FILE), notificationCenter = center)

        s.saveCredentials(CloudStorageType.DROPBOX, OAuthTokens("AT", "RT"))

        val notification = center.items.value.single()
        assertEquals(AppNotificationLevel.WARNING, notification.level)
        assertEquals(NotificationText.TokenStorageFallback, notification.text)
        assertEquals(
            AppNotificationAction.ShowInfoDialog(InfoDialogText.TOKEN_STORAGE_FALLBACK),
            notification.action,
        )
    }

    /**
     * "Saved in a plaintext file" and "not saved anywhere" need different messages: only the
     * second one means the tokens vanish on exit and the account has to be connected again. A
     * shared message would tell the user their sign-in is in a file that was never written.
     */
    @Test
    fun saveCredentialsWarnsDistinctlyWhenTheTokenCouldNotBePersistedAtAll() = runBlocking {
        val center = NotificationCenter()
        val s = session(FakeTokenStorage(null, outcome = TokenSaveOutcome.NOT_PERSISTED), notificationCenter = center)

        s.saveCredentials(CloudStorageType.DROPBOX, OAuthTokens("AT", "RT"))

        val notification = center.items.value.single()
        assertEquals(AppNotificationLevel.WARNING, notification.level)
        assertEquals(NotificationText.TokenStorageNotPersisted, notification.text)
        assertEquals(
            AppNotificationAction.ShowInfoDialog(InfoDialogText.TOKEN_STORAGE_NOT_PERSISTED),
            notification.action,
        )
    }

    /**
     * A connect followed by a refresh that also falls back must leave one notification-center entry, not two:
     * the refresh path recurs on every expiry, so the warning has to coalesce.
     */
    @Test
    fun repeatedFallbackSavesCoalesceIntoASingleNotification() = runBlocking {
        val center = NotificationCenter()
        val storage = FakeTokenStorage(null, outcome = TokenSaveOutcome.PLAINTEXT_FILE)
        val refreshBody = """{"access_token":"FRESH","expires_in":14400}"""
        val s = session(
            storage,
            authHandler = { request ->
                if (request.url.encodedPath.contains("oauth2/token")) {
                    respond(refreshBody, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
                } else {
                    respond("{}", HttpStatusCode.OK)
                }
            },
            clock = Clock { 2_000_000L },
            notificationCenter = center,
        )

        // 1st fallback save: the initial connect.
        s.saveCredentials(CloudStorageType.DROPBOX, OAuthTokens("STALE", "RT", expiresAtMillis = 1_000L))
        // 2nd fallback save: the expired token is refreshed and persisted again.
        val cloudStorage = s.current()
        assertNotNull(cloudStorage)
        cloudStorage.authenticate()

        assertEquals("FRESH", (storage.stored as? OAuthTokens)?.accessToken) // the refresh really did save again
        assertEquals(1, center.items.value.size)
        assertEquals(AppNotificationLevel.WARNING, center.items.value.single().level)
    }

    /**
     * A save that reached no store must still leave this session connected until the app exits:
     * the connect flow already reports success, so a session that then read "no tokens" back from
     * the store would skip every sync silently.
     */
    @Test
    fun unpersistedTokensKeepTheSessionConnectedForThisProcess() = runBlocking {
        var authHeaderSeen: String? = null
        val storage = FakeTokenStorage(null, outcome = TokenSaveOutcome.NOT_PERSISTED)
        val s = session(storage, authHandler = { request ->
            authHeaderSeen = request.headers["Authorization"]
            respond("{}", HttpStatusCode.OK)
        })

        s.saveCredentials(CloudStorageType.DROPBOX, OAuthTokens("AT", "RT"))

        assertNull(storage.stored)
        assertTrue(s.isConnected())
        assertEquals(CloudStorageType.DROPBOX, s.connectedType())
        val cloudStorage = s.current()
        assertNotNull(cloudStorage)
        cloudStorage.authenticate()
        assertEquals("Bearer AT", authHeaderSeen)
    }

    /**
     * A refresh whose save fails leaves the previous tokens in the store; the refreshed ones held
     * in memory must win, or the next call would hand out the stale (possibly rotated-out) token.
     */
    @Test
    fun anUnpersistedRefreshTakesPrecedenceOverTheStaleStoredTokens() = runBlocking {
        val authHeaders = mutableListOf<String?>()
        var refreshCalls = 0
        val storage = FakeTokenStorage(OAuthTokens("STALE", "RT", expiresAtMillis = 1_000L))
        val s = session(
            storage,
            authHandler = { request ->
                if (request.url.encodedPath.contains("oauth2/token")) {
                    refreshCalls++
                    respond("""{"access_token":"FRESH","expires_in":14400}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
                } else {
                    authHeaders += request.headers["Authorization"]
                    respond("{}", HttpStatusCode.OK)
                }
            },
            clock = Clock { 2_000_000L },
        )
        storage.outcome = TokenSaveOutcome.NOT_PERSISTED

        assertNotNull(s.current()).authenticate()
        assertNotNull(s.current()).authenticate()

        assertEquals("STALE", (storage.stored as? OAuthTokens)?.accessToken) // the refresh never reached the store
        assertEquals(listOf<String?>("Bearer FRESH", "Bearer FRESH"), authHeaders)
        assertEquals(1, refreshCalls) // the second call used the in-memory token, no second refresh
    }

    /** Once a save reaches a store again, that store is authoritative and the memory copy is dropped. */
    @Test
    fun aLaterPersistedSaveReplacesTheInMemoryTokens() = runBlocking {
        var authHeaderSeen: String? = null
        val storage = FakeTokenStorage(null, outcome = TokenSaveOutcome.NOT_PERSISTED)
        val s = session(storage, authHandler = { request ->
            authHeaderSeen = request.headers["Authorization"]
            respond("{}", HttpStatusCode.OK)
        })
        s.saveCredentials(CloudStorageType.DROPBOX, OAuthTokens("MEMORY", "RT"))

        storage.outcome = TokenSaveOutcome.SECURE
        s.saveCredentials(CloudStorageType.DROPBOX, OAuthTokens("STORED", "RT"))

        assertNotNull(s.current()).authenticate()
        assertEquals("Bearer STORED", authHeaderSeen)
    }

    @Test
    fun disconnectRevokesAndForgetsUnpersistedTokens() = runBlocking {
        var authHeaderSeen: String? = null
        val storage = FakeTokenStorage(null, outcome = TokenSaveOutcome.NOT_PERSISTED)
        val s = session(storage, authHandler = { request ->
            authHeaderSeen = request.headers["Authorization"]
            respond("", HttpStatusCode.OK)
        })
        s.saveCredentials(CloudStorageType.DROPBOX, OAuthTokens("AT", "RT"))

        s.disconnect(CloudStorageType.DROPBOX)

        assertEquals("Bearer AT", authHeaderSeen)
        assertTrue(!s.isConnected())
        assertNull(s.current())
    }

    @Test
    fun disconnectRevokesTokenThenClearsStorage() = runBlocking {
        var authHeader: String? = null
        val storage = FakeTokenStorage(OAuthTokens("AT"))
        val s = session(storage, clientId = "APPKEY", authHandler = { request ->
            authHeader = request.headers["Authorization"]
            respond("", HttpStatusCode.OK)
        })

        s.disconnect(CloudStorageType.DROPBOX)

        assertEquals("Bearer AT", authHeader)
        assertNull(storage.stored)
    }

    @Test
    fun disconnectWithNoStoredTokenSkipsRevokeAndClears() = runBlocking {
        var revokeCalled = false
        val storage = FakeTokenStorage(null)
        val s = session(storage, clientId = "APPKEY", authHandler = {
            revokeCalled = true
            respond("", HttpStatusCode.OK)
        })

        s.disconnect(CloudStorageType.DROPBOX)

        assertTrue(!revokeCalled)
        assertNull(storage.stored)
    }

    @Test
    fun disconnectCancelledDuringRevokeStillClearsLocalTokens() = runBlocking {
        val revokeStarted = CompletableDeferred<Unit>()
        // The store holds an older token; the newer one lives only in memory (NOT_PERSISTED).
        val storage = FakeTokenStorage(OAuthTokens("OLD"), outcome = TokenSaveOutcome.NOT_PERSISTED)
        val s = session(storage, authHandler = {
            revokeStarted.complete(Unit)
            CompletableDeferred<Unit>().await() // never answers
            respond("", HttpStatusCode.OK)
        })
        s.saveCredentials(CloudStorageType.DROPBOX, OAuthTokens("AT", "RT"))

        val disconnect = launch { s.disconnect(CloudStorageType.DROPBOX) }
        revokeStarted.await()
        disconnect.cancelAndJoin()

        assertNull(storage.stored)
        assertTrue(!s.isConnected())
    }

    /**
     * A disconnect landing while a refresh is suspended on the network must not be undone by that
     * refresh saving its new tokens afterwards. Returns the Authorization header the revoke was sent
     * with, so a caller can check the refreshed token — not the stale one — was revoked.
     */
    private suspend fun disconnectDuringRefresh(storage: FakeTokenStorage): Pair<CloudSession, String?> = coroutineScope {
        val refreshStarted = CompletableDeferred<Unit>()
        val releaseRefresh = CompletableDeferred<Unit>()
        var revokeAuthHeader: String? = null
        val s = session(
            storage,
            authHandler = { request ->
                val path = request.url.encodedPath
                when {
                    path.contains("oauth2/token") -> {
                        refreshStarted.complete(Unit)
                        releaseRefresh.await()
                        respond("""{"access_token":"FRESH","expires_in":14400}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
                    }
                    path.contains("token/revoke") -> {
                        revokeAuthHeader = request.headers["Authorization"]
                        respond("", HttpStatusCode.OK)
                    }
                    else -> respond("{}", HttpStatusCode.OK)
                }
            },
            clock = Clock { 2_000_000L }, // well past expiry
        )
        val cloudStorage = assertNotNull(s.current())

        val sync = launch { cloudStorage.authenticate() }
        refreshStarted.await()
        val disconnect = launch { s.disconnect(CloudStorageType.DROPBOX) }
        // Unserialized, the disconnect finishes here, before the refresh resumes; serialized, it waits.
        withTimeoutOrNull(500) { disconnect.join() }
        releaseRefresh.complete(Unit)
        sync.join()
        disconnect.join()
        s to revokeAuthHeader
    }

    @Test
    fun aRefreshInFlightCannotRestoreTokensAfterDisconnect() = runBlocking {
        val storage = FakeTokenStorage(OAuthTokens("STALE", "RT", expiresAtMillis = 1_000L))

        val (s, revokeAuthHeader) = disconnectDuringRefresh(storage)

        assertNull(storage.stored)
        assertTrue(!s.isConnected())
        assertEquals("Bearer FRESH", revokeAuthHeader)
    }

    @Test
    fun anUnpersistedRefreshInFlightCannotSurviveDisconnect() = runBlocking {
        val storage = FakeTokenStorage(
            OAuthTokens("STALE", "RT", expiresAtMillis = 1_000L),
            outcome = TokenSaveOutcome.NOT_PERSISTED,
        )

        val (s, revokeAuthHeader) = disconnectDuringRefresh(storage)

        assertNull(storage.stored)
        assertTrue(!s.isConnected())
        assertEquals("Bearer FRESH", revokeAuthHeader)
    }

    @Test
    fun accessTokenNotExpiredReturnsRawTokenWithoutNetworkCall() = runBlocking {
        var callCount = 0
        val storage = FakeTokenStorage(
            OAuthTokens("AT", "RT", expiresAtMillis = 1_000_000L),
        )
        val s = session(
            storage,
            clientId = "APPKEY",
            authHandler = {
                callCount++
                respond("{}", HttpStatusCode.OK)
            },
            clock = Clock { 0L }, // well before expiry
        )

        val cloudStorage = s.current()
        assertNotNull(cloudStorage)
        val result = cloudStorage.authenticate()

        assertIs<Result.Ok<Unit>>(result)
        assertEquals(1, callCount) // only the get_current_account call, no refresh
    }

    @Test
    fun accessTokenExpiredWithRefreshTokenRefreshesAndPersists() = runBlocking {
        val storage = FakeTokenStorage(
            OAuthTokens("STALE", "RT", expiresAtMillis = 1_000L),
        )
        val refreshBody = """{"access_token":"FRESH","expires_in":14400}"""
        val s = session(
            storage,
            clientId = "APPKEY",
            authHandler = { request ->
                if (request.url.encodedPath.contains("oauth2/token")) {
                    respond(refreshBody, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
                } else {
                    respond("{}", HttpStatusCode.OK)
                }
            },
            clock = Clock { 2_000_000L }, // well past expiry
        )

        val cloudStorage = s.current()
        assertNotNull(cloudStorage)
        val result = cloudStorage.authenticate()

        assertIs<Result.Ok<Unit>>(result)
        assertEquals("FRESH", (storage.stored as? OAuthTokens)?.accessToken)
        assertEquals("RT", (storage.stored as? OAuthTokens)?.refreshToken)
    }

    @Test
    fun accessTokenExpiredWithNoRefreshTokenFallsBackToStaleToken() = runBlocking {
        var authHeaderSeen: String? = null
        val storage = FakeTokenStorage(
            OAuthTokens("STALE", refreshToken = null, expiresAtMillis = 1_000L),
        )
        val s = session(
            storage,
            clientId = "APPKEY",
            authHandler = { request ->
                authHeaderSeen = request.headers["Authorization"]
                respond("{}", HttpStatusCode.OK)
            },
            clock = Clock { 2_000_000L },
        )

        val cloudStorage = s.current()
        assertNotNull(cloudStorage)
        cloudStorage.authenticate()

        assertEquals("Bearer STALE", authHeaderSeen)
    }

    /**
     * A provider that supplies its own access token (Android's Google Drive, where Play services
     * owns the grant) must bypass the stored-token + refresh path entirely — otherwise the branch
     * exercised by [accessTokenExpiredWithNoRefreshTokenFallsBackToStaleToken] would hand out a
     * token that expired an hour ago.
     */
    @Test
    fun accessTokenProviderOverridesTheStoredTokenAndRefreshPath() = runBlocking {
        var authHeaderSeen: String? = null
        var refreshCalls = 0
        val storage = FakeTokenStorage(
            OAuthTokens("STALE", "RT", expiresAtMillis = 1_000L),
        )
        val s = session(
            storage,
            clientId = "APPKEY",
            authHandler = { request ->
                if (request.url.encodedPath.contains("oauth2/token")) {
                    refreshCalls++
                    respond("""{"access_token":"REFRESHED"}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
                } else {
                    authHeaderSeen = request.headers["Authorization"]
                    respond("{}", HttpStatusCode.OK)
                }
            },
            clock = Clock { 2_000_000L }, // well past the stored token's expiry
            accessTokenProvider = { Result.Ok("FRESH") },
        )

        val cloudStorage = s.current()
        assertNotNull(cloudStorage)
        cloudStorage.authenticate()

        assertEquals("Bearer FRESH", authHeaderSeen)
        assertEquals(0, refreshCalls)
        // Nothing was re-persisted: the override's token lives only for the call it was fetched for.
        assertEquals("STALE", (storage.stored as? OAuthTokens)?.accessToken)
    }

    /**
     * The override's "the user has to consent again" answer. It has to reach the caller as an
     * ordinary auth failure — that is what turns a background sync with a withdrawn grant into a
     * notification-center entry rather than a silent no-op.
     */
    @Test
    fun accessTokenProviderReturningNullSurfacesAsAuthError(): Unit = runBlocking {
        val storage = FakeTokenStorage(OAuthTokens("AT", "RT", expiresAtMillis = 1_000_000L))
        val s = session(
            storage,
            clientId = "APPKEY",
            clock = Clock { 0L }, // the stored token is still valid, so only the override can fail this
            accessTokenProvider = { Result.Ok(null) },
        )

        val cloudStorage = s.current()
        assertNotNull(cloudStorage)

        assertIs<CloudAuthException>(assertIs<Result.Err>(cloudStorage.authenticate()).exception)
    }

    /**
     * The platform would still hand out a token, but with the stored connection unreadable the request
     * must fail as that read failure — never reach the provider on the platform's word alone.
     */
    @Test
    fun platformOwnedRequestIsAStorageErrorWhenTheStoreCannotBeRead(): Unit = runBlocking {
        var minted = 0
        var httpCalls = 0
        val storage = FakeTokenStorage(OAuthTokens("STORED"), loadFailure = CloudStorageException("Keystore unavailable"))
        val s = session(
            storage,
            authHandler = {
                httpCalls++
                respond("{}", HttpStatusCode.OK)
            },
            accessTokenProvider = {
                minted++
                Result.Ok("MINTED")
            },
        )

        assertEquals(CloudStorageType.DROPBOX, s.connectedType())
        assertIs<CloudStorageException>(assertIs<Result.Err>(assertNotNull(s.current()).authenticate()).exception)
        assertEquals(0, minted)
        assertEquals(0, httpCalls)

        // The store is readable again: the next request goes through.
        storage.loadFailure = null
        assertIs<Result.Ok<Unit>>(assertNotNull(s.current()).authenticate())
        assertEquals(1, minted)
    }

    /** A storage handed out before a disconnect must not go on working on the platform's grant. */
    @Test
    fun platformOwnedRequestIsAnAuthErrorOnceDisconnected(): Unit = runBlocking {
        var minted = 0
        val s = session(
            FakeTokenStorage(OAuthTokens("STORED")),
            accessTokenProvider = {
                minted++
                Result.Ok("MINTED")
            },
        )
        val cloudStorage = assertNotNull(s.current())

        s.disconnect(CloudStorageType.DROPBOX)

        assertIs<CloudAuthException>(assertIs<Result.Err>(cloudStorage.authenticate()).exception)
        assertEquals(0, minted)
    }

    /**
     * A disconnect landing while the platform mints a token waits for it: otherwise the grant could be
     * revoked between the connected check and the mint, which would then take out a new one.
     */
    @Test
    fun platformOwnedDisconnectWaitsForATokenBeingMinted(): Unit = runBlocking {
        val events = mutableListOf<String>()
        val mintStarted = CompletableDeferred<Unit>()
        val mintGate = CompletableDeferred<Unit>()
        val storage = FakeTokenStorage(OAuthTokens("STORED"))
        val s = session(
            storage,
            accessTokenProvider = {
                mintStarted.complete(Unit)
                mintGate.await()
                events += "minted"
                Result.Ok("MINTED")
            },
            platformRevoke = {
                events += "revoked"
                Result.Ok(Unit)
            },
        )
        val request = launch { assertNotNull(s.current()).authenticate() }
        mintStarted.await()

        // Undispatched: runs up to where it has to wait, so it has reached the mutex once launch returns.
        val disconnect = launch(start = CoroutineStart.UNDISPATCHED) { s.disconnect(CloudStorageType.DROPBOX) }

        assertEquals(emptyList(), events)
        assertNotNull(storage.stored)

        mintGate.complete(Unit)
        request.join()
        disconnect.join()

        assertEquals(listOf("minted", "revoked"), events)
        assertNull(storage.stored)
    }

    @Test
    fun accessTokenRefreshRejectedCredentialsIsAnAuthError(): Unit = runBlocking {
        val storage = FakeTokenStorage(
            OAuthTokens("STALE", "RT", expiresAtMillis = 1_000L),
        )
        val s = session(
            storage,
            clientId = "APPKEY",
            authHandler = { request ->
                if (request.url.encodedPath.contains("oauth2/token")) {
                    respond("""{"error":"invalid_grant"}""", HttpStatusCode.BadRequest)
                } else {
                    respond("{}", HttpStatusCode.OK)
                }
            },
            clock = Clock { 2_000_000L },
        )

        val error = assertIs<Result.Err>(assertNotNull(s.current()).authenticate()).exception
        assertIs<CloudAuthException>(error)
        assertEquals(ErrorKind.CLOUD_AUTH, error.errorKind)
    }

    /**
     * A refresh that never reached the server, or that the server could not answer, is "try again
     * with the next sync", not "the credentials are invalid": it must not offer the reconnect action.
     */
    @Test
    fun accessTokenRefreshIOExceptionIsAStorageError(): Unit = runBlocking {
        val storage = FakeTokenStorage(
            OAuthTokens("STALE", "RT", expiresAtMillis = 1_000L),
        )
        val s = session(
            storage,
            clientId = "APPKEY",
            authHandler = { request ->
                if (request.url.encodedPath.contains("oauth2/token")) {
                    throw IOException("connection reset")
                } else {
                    respond("{}", HttpStatusCode.OK)
                }
            },
            clock = Clock { 2_000_000L },
        )

        val error = assertIs<Result.Err>(assertNotNull(s.current()).authenticate()).exception
        assertIs<CloudStorageException>(error)
        assertEquals(ErrorKind.CLOUD_STORAGE, error.errorKind)
    }

    @Test
    fun accessTokenRefresh503IsAStorageError(): Unit = runBlocking {
        val storage = FakeTokenStorage(
            OAuthTokens("STALE", "RT", expiresAtMillis = 1_000L),
        )
        val s = session(
            storage,
            clientId = "APPKEY",
            authHandler = { request ->
                if (request.url.encodedPath.contains("oauth2/token")) {
                    respond("", HttpStatusCode.ServiceUnavailable)
                } else {
                    respond("{}", HttpStatusCode.OK)
                }
            },
            clock = Clock { 2_000_000L },
        )

        val error = assertIs<Result.Err>(assertNotNull(s.current()).authenticate()).exception
        assertIs<CloudStorageException>(error)
        assertEquals(ErrorKind.CLOUD_STORAGE, error.errorKind)
    }

    @Test
    fun accessTokenRefreshWithoutAnAccessTokenIsAStorageError(): Unit = runBlocking {
        val storage = FakeTokenStorage(
            OAuthTokens("STALE", "RT", expiresAtMillis = 1_000L),
        )
        val s = session(
            storage,
            clientId = "APPKEY",
            authHandler = { request ->
                if (request.url.encodedPath.contains("oauth2/token")) {
                    respond("""{"refresh_token":"RT"}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
                } else {
                    respond("{}", HttpStatusCode.OK)
                }
            },
            clock = Clock { 2_000_000L },
        )

        val error = assertIs<Result.Err>(assertNotNull(s.current()).authenticate()).exception
        assertIs<CloudStorageException>(error)
        assertEquals(ErrorKind.CLOUD_STORAGE, error.errorKind)
    }

    /**
     * A token store that cannot be read right now is not a disconnected account: the session stays
     * connected so the sync runs and reports the failure, and the failure is a storage error (no
     * reconnect action).
     */
    @Test
    fun aTokenStoreReadFailureStaysConnectedAndIsAStorageError(): Unit = runBlocking {
        val storage = FakeTokenStorage(loadFailure = CloudStorageException("Keychain is locked"))
        val s = session(storage, clientId = "APPKEY")

        assertTrue(s.isConnected())
        assertEquals(CloudStorageType.DROPBOX, s.connectedType())

        val error = assertIs<Result.Err>(assertNotNull(s.current()).authenticate()).exception
        assertIs<CloudStorageException>(error)
        assertEquals(ErrorKind.CLOUD_STORAGE, error.errorKind)
    }

    private val appPassword = AppPasswordCredentials(
        serverUrl = "https://cloud.example.com",
        userId = "alice",
        loginName = "alice",
        appPassword = "pw",
    )

    /**
     * A session whose provider has a [CloudSession.CredentialLifecycle.Static] lifecycle. Its
     * [CloudStorage] factory records the credentials supplier it is handed in [supplier], so a test
     * can read exactly what the storage would be given. Any HTTP request counts in [httpCalls]: a
     * static lifecycle must never reach the OAuth refresh or revoke endpoints.
     */
    private class StaticFixture(
        storage: FakeTokenStorage,
        revoke: suspend (CloudCredentials) -> Result<Unit>,
    ) {
        var httpCalls = 0
        var supplier: (suspend () -> Result<CloudCredentials?>)? = null
        val session: CloudSession

        init {
            val client = HttpClient(MockEngine { httpCalls++; respond("{}", HttpStatusCode.OK) }) { expectSuccess = false }
            session = singleProviderCloudSession(
                client = client,
                tokenStorage = storage,
                authManager = DropboxAuthManager(client),
                clock = Clock { Long.MAX_VALUE },
                lifecycle = CloudSession.CredentialLifecycle.Static(revoke),
                createStorage = { credentials ->
                    supplier = credentials
                    DropboxStorage(client, oauthAccessToken(credentials))
                },
            )
        }

        suspend fun suppliedCredentials(): CloudCredentials? {
            assertNotNull(session.current())
            val supplied = assertNotNull(supplier).invoke()
            assertIs<Result.Ok<CloudCredentials?>>(supplied)
            return supplied.value
        }
    }

    @Test
    fun staticLifecycleHandsOutTheStoredCredentialsUnchanged() = runBlocking {
        val fixture = StaticFixture(FakeTokenStorage(appPassword)) { Result.Ok(Unit) }

        assertTrue(fixture.session.isConnected())
        assertEquals(appPassword, fixture.suppliedCredentials())
        assertEquals(0, fixture.httpCalls)
    }

    @Test
    fun staticLifecycleNeverRefreshesExpiredOAuthTokens() = runBlocking {
        // Even tokens that look expired are handed out as stored: only the OAuth lifecycle refreshes.
        val expired = OAuthTokens("AT", "RT", expiresAtMillis = 1_000L)
        val fixture = StaticFixture(FakeTokenStorage(expired)) { Result.Ok(Unit) }

        assertEquals(expired, fixture.suppliedCredentials())
        assertEquals(0, fixture.httpCalls)
    }

    @Test
    fun staticLifecycleHoldsUnpersistedCredentialsInMemory() = runBlocking {
        val storage = FakeTokenStorage(null, outcome = TokenSaveOutcome.NOT_PERSISTED)
        val fixture = StaticFixture(storage) { Result.Ok(Unit) }

        fixture.session.saveCredentials(CloudStorageType.DROPBOX, appPassword)

        assertNull(storage.stored)
        assertTrue(fixture.session.isConnected())
        assertEquals(appPassword, fixture.suppliedCredentials())
    }

    @Test
    fun staticLifecycleDisconnectRevokesTheStoredCredentialsThenClears() = runBlocking {
        val revoked = mutableListOf<CloudCredentials>()
        val storage = FakeTokenStorage(appPassword)
        val fixture = StaticFixture(storage) {
            revoked += it
            Result.Ok(Unit)
        }

        fixture.session.disconnect(CloudStorageType.DROPBOX)

        assertEquals(listOf<CloudCredentials>(appPassword), revoked)
        assertNull(storage.stored)
        assertTrue(!fixture.session.isConnected())
        assertEquals(0, fixture.httpCalls)
    }

    @Test
    fun staticLifecycleDisconnectClearsEvenWhenTheRevokeFails() = runBlocking {
        val storage = FakeTokenStorage(appPassword)
        val fixture = StaticFixture(storage) { Result.Err(CloudAuthException("revoke failed")) }

        fixture.session.disconnect(CloudStorageType.DROPBOX)

        assertNull(storage.stored)
        assertTrue(!fixture.session.isConnected())
    }

    @Test
    fun staticLifecycleDisconnectCancelledDuringRevokeStillClears() = runBlocking {
        val revokeStarted = CompletableDeferred<Unit>()
        val storage = FakeTokenStorage(appPassword)
        val fixture = StaticFixture(storage) {
            revokeStarted.complete(Unit)
            awaitCancellation()
        }

        val disconnect = launch { fixture.session.disconnect(CloudStorageType.DROPBOX) }
        revokeStarted.await()
        disconnect.cancelAndJoin()

        assertNull(storage.stored)
        assertTrue(!fixture.session.isConnected())
    }

    @Test
    fun staticLifecycleDisconnectWithNothingStoredSkipsTheRevoke() = runBlocking {
        var revokeCalled = false
        val fixture = StaticFixture(FakeTokenStorage(null)) {
            revokeCalled = true
            Result.Ok(Unit)
        }

        fixture.session.disconnect(CloudStorageType.DROPBOX)

        assertTrue(!revokeCalled)
    }

    /**
     * Disconnects a platform-owned provider over [storage] and asserts the platform's grant was revoked
     * exactly once — before the store was cleared, with no request of `CloudSession`'s own — and that
     * the store is empty afterwards.
     */
    private fun assertPlatformOwnedDisconnectRevokesAndClears(
        storage: FakeTokenStorage,
        revokeResult: Result<Unit> = Result.Ok(Unit),
    ) = runBlocking {
        val storedBefore = storage.stored
        val storedAtRevoke = mutableListOf<CloudCredentials?>()
        var httpCalls = 0
        val s = session(
            storage,
            authHandler = {
                httpCalls++
                respond("", HttpStatusCode.OK)
            },
            accessTokenProvider = { Result.Ok("MINTED") },
            platformRevoke = {
                storedAtRevoke += storage.stored
                revokeResult
            },
        )

        s.disconnect(CloudStorageType.DROPBOX)

        assertEquals(listOf(storedBefore), storedAtRevoke)
        assertEquals(0, httpCalls)
        assertNull(storage.stored)
    }

    @Test
    fun platformOwnedDisconnectRevokesTheGrantThenClears() =
        assertPlatformOwnedDisconnectRevokesAndClears(FakeTokenStorage(OAuthTokens("STORED")))

    /** The grant is the platform's: a stored token that cannot be read must not leave it behind. */
    @Test
    fun platformOwnedDisconnectRevokesTheGrantWhenTheStoreCannotBeRead() =
        assertPlatformOwnedDisconnectRevokesAndClears(
            FakeTokenStorage(OAuthTokens("STORED"), loadFailure = CloudStorageException("Keystore unavailable")),
        )

    @Test
    fun platformOwnedDisconnectRevokesTheGrantWhenNothingIsStored() =
        assertPlatformOwnedDisconnectRevokesAndClears(FakeTokenStorage(null))

    @Test
    fun platformOwnedDisconnectClearsEvenWhenTheRevokeFails() =
        assertPlatformOwnedDisconnectRevokesAndClears(
            FakeTokenStorage(OAuthTokens("STORED")),
            revokeResult = Result.Err(CloudAuthException("revoke failed")),
        )

    @Test
    fun platformOwnedDisconnectCancelledDuringRevokeStillClears() = runBlocking {
        val revokeStarted = CompletableDeferred<Unit>()
        val storage = FakeTokenStorage(OAuthTokens("STORED"))
        val s = session(
            storage,
            accessTokenProvider = { Result.Ok("MINTED") },
            platformRevoke = {
                revokeStarted.complete(Unit)
                awaitCancellation()
            },
        )

        val disconnect = launch { s.disconnect(CloudStorageType.DROPBOX) }
        revokeStarted.await()
        disconnect.cancelAndJoin()

        assertNull(storage.stored)
    }

    /** Disconnects an OAuth provider over [storage]: no revoke request is sent, and the store is cleared. */
    private fun assertOAuthDisconnectClearsWithoutRevoking(storage: FakeTokenStorage) = runBlocking {
        var httpCalls = 0
        val s = session(storage, authHandler = {
            httpCalls++
            respond("", HttpStatusCode.OK)
        })

        s.disconnect(CloudStorageType.DROPBOX)

        assertEquals(0, httpCalls)
        assertNull(storage.stored)
    }

    /** The OAuth lifecycle can only revoke an access token, not another kind of credentials (an app password). */
    @Test
    fun oauthDisconnectClearsAppPasswordCredentialsWithoutRevoking() =
        assertOAuthDisconnectClearsWithoutRevoking(FakeTokenStorage(appPassword))

    /** Nor can it revoke a token it cannot read; the store is still cleared. */
    @Test
    fun oauthDisconnectClearsWithoutRevokingWhenTheStoreCannotBeRead() =
        assertOAuthDisconnectClearsWithoutRevoking(
            FakeTokenStorage(OAuthTokens("STORED"), loadFailure = CloudStorageException("Keychain is locked")),
        )

    @Test
    fun oauthLifecycleSuppliesNoCredentialsWhenTheStoreHoldsAnAppPassword() = runBlocking {
        var httpCalls = 0
        var supplier: (suspend () -> Result<CloudCredentials?>)? = null
        val client = client {
            httpCalls++
            respond("{}", HttpStatusCode.OK)
        }
        val s = singleProviderCloudSession(
            client = client,
            tokenStorage = FakeTokenStorage(appPassword),
            authManager = DropboxAuthManager(client),
            clock = Clock { Long.MAX_VALUE },
            createStorage = { credentials ->
                supplier = credentials
                DropboxStorage(client, oauthAccessToken(credentials))
            },
        )

        assertNotNull(s.current())

        assertEquals(Result.Ok(null), assertNotNull(supplier).invoke())
        assertEquals(0, httpCalls)
    }

    /** A launcher that is never expected to run here: no test below connects. */
    private object UnusedLoginPageLauncher : LoginPageLauncher {
        override fun open(url: String) = error("unexpected open")
        override fun close() = error("unexpected close")
    }

    /** A session over the real Nextcloud provider registration ([nextcloudProvider]). */
    private fun nextcloudSession(storage: FakeTokenStorage, handler: MockRequestHandler): CloudSession = CloudSession(
        providers = mapOf(CloudStorageType.NEXTCLOUD to nextcloudProvider(client(handler), storage, UnusedLoginPageLauncher)),
        selectedType = { CloudStorageType.NEXTCLOUD },
        clock = Clock { 0L },
        notificationCenter = NotificationCenter(),
    )

    @Test
    fun nextcloudIsConfiguredInEveryBuildAndStoresItsAppPassword() {
        val s = nextcloudSession(FakeTokenStorage(appPassword)) { respond("", HttpStatusCode.OK) }
        assertEquals(CloudStorageType.NEXTCLOUD, s.connectedType())
        assertNotNull(s.connectFlow(CloudStorageType.NEXTCLOUD))
        assertIs<NextcloudStorage>(s.current())
    }

    @Test
    fun nextcloudDisconnectDeletesTheAppPasswordOnTheServerThenClears() = runBlocking {
        val requests = mutableListOf<HttpRequestData>()
        val storage = FakeTokenStorage(appPassword)
        val s = nextcloudSession(storage) { request ->
            requests += request
            respond("", HttpStatusCode.OK)
        }

        s.disconnect(CloudStorageType.NEXTCLOUD)

        val revoke = requests.single()
        assertEquals("DELETE", revoke.method.value)
        assertEquals("https://cloud.example.com/ocs/v2.php/core/apppassword", revoke.url.toString())
        assertEquals("true", revoke.headers["OCS-APIREQUEST"])
        assertTrue(revoke.headers[HttpHeaders.Authorization].orEmpty().startsWith("Basic "))
        assertNull(storage.stored)
        assertNull(s.connectedType())
    }

    @Test
    fun nextcloudDisconnectClearsEvenWhenTheServerRefusesTheRevoke() = runBlocking {
        val storage = FakeTokenStorage(appPassword)
        val s = nextcloudSession(storage) { respond("", HttpStatusCode.Unauthorized) }

        s.disconnect(CloudStorageType.NEXTCLOUD)

        assertNull(storage.stored)
    }

    @Test
    fun serverUrlOfReadsTheStoredAppPasswordsServer() {
        val s = nextcloudSession(FakeTokenStorage(appPassword)) { respond("", HttpStatusCode.OK) }
        assertEquals("https://cloud.example.com", s.serverUrlOf(CloudStorageType.NEXTCLOUD))
        assertNull(s.serverUrlOf(CloudStorageType.DROPBOX))
    }

    @Test
    fun serverUrlOfIsNullForOAuthTokensOrNothingStored() {
        assertNull(session(FakeTokenStorage(OAuthTokens("AT"))).serverUrlOf(CloudStorageType.DROPBOX))
        assertNull(nextcloudSession(FakeTokenStorage(null)) { respond("", HttpStatusCode.OK) }.serverUrlOf(CloudStorageType.NEXTCLOUD))
    }
}
