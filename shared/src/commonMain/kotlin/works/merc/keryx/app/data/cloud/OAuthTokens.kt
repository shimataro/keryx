package works.merc.keryx.app.data.cloud

import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Parameters
import io.ktor.http.ParametersBuilder
import io.ktor.http.URLBuilder
import io.ktor.http.isSuccess
import io.ktor.http.parameters
import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import works.merc.keryx.app.core.CLOUD_ERROR_BODY_PREVIEW_LENGTH
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.MILLIS_PER_SECOND
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.TOKEN_EXPIRY_SKEW_MS

/**
 * OAuth 2.0 tokens for a cloud storage provider (Dropbox, Google Drive, …). We
 * request offline access and keep the refresh token so the access token can be
 * renewed silently. The shape is provider-agnostic — every supported provider
 * issues an access token, an optional refresh token, and an expiry.
 *
 * One of the [CloudCredentials] shapes; [CloudCredentialsSerializer] stores it in exactly the
 * JSON this class's own serializer produces, so tokens saved by older builds keep decoding.
 */
@Serializable
data class OAuthTokens(
    val accessToken: String,
    val refreshToken: String? = null,
    /** Unix ms when the access token expires; null if unknown. */
    val expiresAtMillis: Long? = null,
) : CloudCredentials {
    /**
     * Determines whether the token has expired, accounting for the configured clock skew.
     *
     * @param nowMillis The current Unix time in milliseconds.
     * @param skewMillis The time interval in milliseconds used to account for clock skew.
     * @return `true` if an expiration time is set and the current time is at or after the adjusted expiration time, `false` otherwise.
     */
    fun isExpired(nowMillis: Long, skewMillis: Long = TOKEN_EXPIRY_SKEW_MS): Boolean =
        expiresAtMillis != null && nowMillis >= expiresAtMillis - skewMillis
}

@Serializable
private data class OAuthTokenResponseDto(
    @SerialName("access_token") val accessToken: String? = null,
    @SerialName("refresh_token") val refreshToken: String? = null,
    @SerialName("expires_in") val expiresInSeconds: Long? = null,
)

/**
 * Builds an authorization-code-with-PKCE (S256) authorize URL on [endpoint]. [extraParameters]
 * appends provider-specific parameters (e.g. offline access) between the PKCE parameters and
 * `scope`/`state`.
 */
internal fun buildPkceAuthorizeUrl(
    endpoint: String,
    clientId: String,
    redirectUri: String,
    codeChallenge: String,
    state: String,
    scope: String,
    extraParameters: ParametersBuilder.() -> Unit = {},
): String = URLBuilder(endpoint).apply {
    parameters.append("client_id", clientId)
    parameters.append("response_type", "code")
    parameters.append("redirect_uri", redirectUri)
    parameters.append("code_challenge", codeChallenge)
    parameters.append("code_challenge_method", "S256")
    parameters.extraParameters()
    parameters.append("scope", scope)
    parameters.append("state", state)
}.buildString()

/**
 * The token-request form that exchanges an authorization [code] for tokens. [clientSecret] and
 * [scope] are sent only when given, for the providers that need them.
 */
internal fun authorizationCodeForm(
    clientId: String,
    code: String,
    codeVerifier: String,
    redirectUri: String,
    clientSecret: String? = null,
    scope: String? = null,
): Parameters = parameters {
    append("grant_type", "authorization_code")
    append("code", code)
    append("client_id", clientId)
    clientSecret?.let { append("client_secret", it) }
    append("redirect_uri", redirectUri)
    append("code_verifier", codeVerifier)
    scope?.let { append("scope", it) }
}

/**
 * The token-request form that renews tokens with [refreshToken]. [clientSecret] and [scope] are
 * sent only when given, for the providers that need them.
 */
internal fun refreshTokenForm(
    clientId: String,
    refreshToken: String,
    clientSecret: String? = null,
    scope: String? = null,
): Parameters = parameters {
    append("grant_type", "refresh_token")
    append("refresh_token", refreshToken)
    append("client_id", clientId)
    clientSecret?.let { append("client_secret", it) }
    scope?.let { append("scope", it) }
}

/**
 * A [requestOAuthTokens] `onFailure` callback that logs the failed token request under [tag],
 * labelled with [providerLabel], with a bounded preview of the response body.
 */
internal fun tokenRequestFailureLogger(tag: String, providerLabel: String): (status: Int, body: String) -> Unit =
    { status, body ->
        Log.warn(tag, "$providerLabel token request failed (HTTP $status): ${body.take(CLOUD_ERROR_BODY_PREVIEW_LENGTH)}")
    }

/**
 * Exchanges an OAuth form request for token data.
 *
 * @param tokenEndpoint The token endpoint URL.
 * @param form The form parameters submitted to the endpoint.
 * @param keepRefreshToken The refresh token to retain when the response omits one.
 * @param onFailure An optional callback invoked for non-2xx responses with the status code and body.
 * @return A successful result containing the tokens, or an error result when the request or response fails.
 *   A transient failure — a dropped connection or timeout, a 408, a 429, a 5xx, or a 2xx response
 *   that does not decode into usable tokens — is a [CloudStorageException] (worth retrying later);
 *   only a 4xx that rejects the credentials themselves (`invalid_grant`, `invalid_client`, …) is a
 *   [CloudAuthException] (the account has to be connected again).
 */
internal suspend fun requestOAuthTokens(
    client: HttpClient,
    json: Json,
    clock: Clock,
    tokenEndpoint: String,
    form: Parameters,
    keepRefreshToken: String? = null,
    onFailure: ((status: Int, body: String) -> Unit)? = null,
): Result<OAuthTokens> = try {
    val response = client.submitForm(tokenEndpoint, form)
    if (!response.status.isSuccess()) {
        val status = response.status.value
        onFailure?.invoke(status, response.bodyAsText())
        // Only a 4xx that rejects the credentials themselves (invalid_grant, invalid_client, …) is
        // an authentication failure. Everything else — 408, 429, a 5xx, and an unexpected 1xx/3xx —
        // is a server-side or transient failure worth retrying with the next sync.
        val credentialRejected = status in 400..499 && status != 408 && status != 429
        if (credentialRejected) {
            Result.Err(CloudAuthException("Token request failed (HTTP $status)"))
        } else {
            Result.Err(CloudStorageException("Token request failed (HTTP $status)"))
        }
    } else {
        val dto = json.decodeFromString<OAuthTokenResponseDto>(response.bodyAsText())
        val access = dto.accessToken
        if (access == null) {
            Result.Err(CloudStorageException("Token response had no access_token"))
        } else {
            Result.Ok(
                OAuthTokens(
                    accessToken = access,
                    refreshToken = dto.refreshToken ?: keepRefreshToken,
                    expiresAtMillis = dto.expiresInSeconds?.let { clock.nowMillis() + it * MILLIS_PER_SECOND },
                ),
            )
        }
    }
} catch (e: CancellationException) {
    throw e
} catch (e: IOException) {
    // A dropped connection or a timeout. A transient failure, not a rejected credential: the next
    // sync tries again rather than asking the user to reconnect.
    Result.Err(CloudStorageException("Token request failed (${e::class.simpleName})"))
} catch (e: Throwable) {
    // Never interpolate e.message here: on a malformed/unexpected token response,
    // kotlinx.serialization's JsonDecodingException embeds the offending input — the token
    // payload itself — in its own message, and that message ends up in the exception's messageText,
    // which reaches the notification center and the log file (see SyncRepository's
    // `exception.message` logging). Only the exception's type name is safe to surface.
    // A response that cannot be decoded is a server-side failure, so it is a storage error.
    Result.Err(CloudStorageException("Token request failed (${e::class.simpleName})"))
}

/**
 * Sends a revoke request built by [makeRequest] and maps the outcome to a [Result].
 *
 * @param makeRequest Performs the provider-specific revoke HTTP call.
 * @return `Result.Ok` on a 2xx response, or a [CloudAuthException] on failure.
 */
suspend fun revokeOAuthToken(makeRequest: suspend () -> HttpResponse): Result<Unit> = try {
    val response = makeRequest()
    if (response.status.isSuccess()) {
        Result.Ok(Unit)
    } else {
        Result.Err(CloudAuthException("Revoke failed (HTTP ${response.status.value})"))
    }
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    // See requestOAuthTokens's own comment: e.message must never be surfaced here either.
    Result.Err(CloudAuthException("Revoke failed (${e::class.simpleName})"))
}
