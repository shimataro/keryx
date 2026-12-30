package works.merc.keryx.app.data.cloud

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Result
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DropboxAuthManagerTest {

    private val fixedClock = Clock { 1_000_000L }

    private fun manager(handler: MockRequestHandler): DropboxAuthManager {
        val client = HttpClient(MockEngine(handler)) { expectSuccess = false }
        return DropboxAuthManager(client, clock = fixedClock)
    }

    @Test
    fun buildsAuthorizeUrlWithPkceAndOfflineAccess() {
        val url = manager { respond("{}", HttpStatusCode.OK) }
            .buildAuthorizeUrl("APPKEY", "http://127.0.0.1:1234/callback", "CHAL", "STATE")
        assertTrue(url.startsWith("https://www.dropbox.com/oauth2/authorize"))
        assertTrue(url.contains("client_id=APPKEY"))
        assertTrue(url.contains("code_challenge=CHAL"))
        assertTrue(url.contains("code_challenge_method=S256"))
        assertTrue(url.contains("token_access_type=offline"))
        assertTrue(url.contains("state=STATE"))
    }

    @Test
    fun exchangeCodeParsesTokens() = runTest {
        val body = """{"access_token":"AT","refresh_token":"RT","expires_in":14400}"""
        val m = manager { respond(body, HttpStatusCode.OK, headersOf("Content-Type", "application/json")) }
        val r = m.exchangeCode("APPKEY", "code", "verifier", "http://127.0.0.1/callback")
        assertIs<Result.Ok<OAuthTokens>>(r)
        assertEquals("AT", r.value.accessToken)
        assertEquals("RT", r.value.refreshToken)
        assertEquals(1_000_000L + 14400L * 1000, r.value.expiresAtMillis)
    }

    @Test
    fun refreshKeepsExistingRefreshTokenWhenNoneReturned() = runTest {
        val body = """{"access_token":"AT2","expires_in":14400}"""
        val m = manager { respond(body, HttpStatusCode.OK, headersOf("Content-Type", "application/json")) }
        val r = m.refresh("APPKEY", "RT-old")
        assertIs<Result.Ok<OAuthTokens>>(r)
        assertEquals("AT2", r.value.accessToken)
        assertEquals("RT-old", r.value.refreshToken)
    }

    @Test
    fun exchangeCodeSendsExactlyTheExpectedForm() = runTest {
        var form: List<Pair<String, String>>? = null
        val m = manager { request ->
            form = request.formPairs()
            respond("""{"access_token":"AT"}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }
        assertIs<Result.Ok<OAuthTokens>>(m.exchangeCode("APPKEY", "code/+&=1", "verifier", "http://127.0.0.1:1234/callback"))
        assertEquals(
            listOf(
                "grant_type" to "authorization_code",
                "code" to "code/+&=1",
                "client_id" to "APPKEY",
                "redirect_uri" to "http://127.0.0.1:1234/callback",
                "code_verifier" to "verifier",
            ),
            form,
        )
    }

    @Test
    fun refreshSendsExactlyTheExpectedForm() = runTest {
        var form: List<Pair<String, String>>? = null
        val m = manager { request ->
            form = request.formPairs()
            respond("""{"access_token":"AT"}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }
        assertIs<Result.Ok<OAuthTokens>>(m.refresh("APPKEY", "RT/+&=old"))
        assertEquals(
            listOf(
                "grant_type" to "refresh_token",
                "refresh_token" to "RT/+&=old",
                "client_id" to "APPKEY",
            ),
            form,
        )
    }

    @Test
    fun revokeSendsBearerTokenAndReturnsOkOnSuccess() = runTest {
        var authHeader: String? = null
        val m = manager { request ->
            authHeader = request.headers["Authorization"]
            respond("", HttpStatusCode.OK)
        }
        val r = m.revoke("AT")
        assertIs<Result.Ok<Unit>>(r)
        assertEquals("Bearer AT", authHeader)
    }

    @Test
    fun revokeReturnsErrOnFailureStatus() = runTest {
        val m = manager { respond("", HttpStatusCode.BadRequest) }
        val r = m.revoke("AT")
        assertIs<Result.Err>(r)
    }

    @Test
    fun exchangeCodeReturnsAuthErrorOnFailureStatus() = runTest {
        val m = manager { respond("""{"error":"invalid_grant"}""", HttpStatusCode.BadRequest) }
        val r = m.exchangeCode("APPKEY", "code", "verifier", "http://127.0.0.1/callback")
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
    }

    @Test
    fun refreshReturnsAuthErrorOnFailureStatus() = runTest {
        val m = manager { respond("""{"error":"invalid_grant"}""", HttpStatusCode.Unauthorized) }
        val r = m.refresh("APPKEY", "RT-old")
        assertIs<Result.Err>(r)
        assertIs<CloudAuthException>(r.exception)
    }

    @Test
    fun exchangeCodeReturnsErrOnMalformedJsonBody() = runTest {
        val m = manager { respond("not json at all", HttpStatusCode.OK) }
        val r = m.exchangeCode("APPKEY", "code", "verifier", "http://127.0.0.1/callback")
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
    }

    @Test
    fun exchangeCodeReturnsErrOnServerError() = runTest {
        val m = manager { respond("upstream unavailable", HttpStatusCode.InternalServerError) }
        val r = m.exchangeCode("APPKEY", "code", "verifier", "http://127.0.0.1/callback")
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
    }

    @Test
    fun exchangeCodeReturnsErrOnIOException() = runTest {
        val m = manager { throw IOException("connection reset") }
        val r = m.exchangeCode("APPKEY", "code", "verifier", "http://127.0.0.1/callback")
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
    }

    @Test
    fun exchangeCodeErrorMessageNeverEmbedsTheResponseBody() = runTest {
        // A 200 response whose JSON shape doesn't match OAuthTokenResponseDto (e.g. a provider
        // quirk returning expires_in as a string) makes kotlinx.serialization's
        // JsonDecodingException embed the offending input - i.e. this response body, which could
        // carry a live access/refresh token - in its own message. That message must never surface
        // in the exception's messageText, since it reaches the notification center and logs.
        val leakedToken = "SECRET_REFRESH_TOKEN_VALUE"
        val body = """{"access_token":"AT","refresh_token":"$leakedToken","expires_in":"not-a-number"}"""
        val m = manager { respond(body, HttpStatusCode.OK, headersOf("Content-Type", "application/json")) }
        val r = m.exchangeCode("APPKEY", "code", "verifier", "http://127.0.0.1/callback")
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        assertTrue(!r.exception.messageText.contains(leakedToken))
    }

    @Test
    fun exchangeCodeReturnsErrWhenAccessTokenMissing() = runTest {
        val body = """{"refresh_token":"RT","expires_in":14400}"""
        val m = manager { respond(body, HttpStatusCode.OK, headersOf("Content-Type", "application/json")) }
        val r = m.exchangeCode("APPKEY", "code", "verifier", "http://127.0.0.1/callback")
        assertIs<Result.Err>(r)
        assertIs<CloudStorageException>(r.exception)
        assertEquals("Token response had no access_token", r.exception.message)
    }

    @Test
    fun cancellationPropagatesNotConvertedToError() = runTest {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val m = manager {
            started.complete(Unit)
            gate.await()
            respond(
                """{"access_token":"AT","refresh_token":"RT","expires_in":14400}""",
                HttpStatusCode.OK,
                headersOf("Content-Type", "application/json"),
            )
        }
        var result: Result<OAuthTokens>? = null
        val job = launch { result = m.exchangeCode("APPKEY", "code", "verifier", "http://127.0.0.1/callback") }
        runCurrent()
        started.await()
        job.cancel()
        job.join()
        assertNull(result)
    }
}
