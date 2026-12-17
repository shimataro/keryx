package works.merc.keryx.app.data.cloud

import android.content.Context
import com.google.android.gms.auth.api.identity.AuthorizationClient
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.http.parameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.GOOGLE_DRIVE_APPDATA_SCOPE
import works.merc.keryx.app.core.GOOGLE_REVOKE_ENDPOINT
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.core.map
import works.merc.keryx.app.core.onErr
import works.merc.keryx.app.core.valueOrElse
import works.merc.keryx.app.core.valueOrNull
import works.merc.keryx.app.domain.CloudConnectFlow
import works.merc.keryx.app.domain.CloudConnectRequest
import works.merc.keryx.app.platform.AndroidAppContext
import works.merc.keryx.app.platform.AndroidAuthorizationHost
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val TAG = "PlayServicesGDriveAuth"

/**
 * Obtains Google Drive access tokens on Android through Play services'
 * [com.google.android.gms.auth.api.identity.AuthorizationClient].
 *
 * **Why not the browser PKCE flow every other provider uses.** Google's OAuth policy deprecates
 * both the custom-URI-scheme redirect and the loopback redirect for its Android client type, so
 * there is no redirect-based flow left to run here — `AuthorizationClient` is the sanctioned
 * replacement. It hands out a short-lived (one hour) access token directly on the device and
 * keeps the grant itself, which means **no refresh token, no `client_secret`, and no backend**;
 * see `docs/sync-architecture.md`'s "Google Drive on Android".
 *
 * The Android OAuth client is never named in code: Play services identifies the app by its package
 * name and signing certificate, so an unregistered signing key surfaces as an authorization
 * failure here rather than as a missing configuration value at build time.
 *
 * A result is only accepted once it actually carries the requested scope — Play services can
 * answer a partially-granted consent with a token that is useless for Drive. See [tokenFrom].
 */
class PlayServicesAuthorization internal constructor(
    private val authorizationClient: () -> AuthorizationClient,
) {
    constructor(context: Context = AndroidAppContext.application) : this({ Identity.getAuthorizationClient(context) })

    private val client get() = authorizationClient()

    private val request: AuthorizationRequest
        get() = AuthorizationRequest.Builder()
            .setRequestedScopes(listOf(Scope(GOOGLE_DRIVE_APPDATA_SCOPE)))
            .build()

    /**
     * Answers with an access token from the grant Play services holds, without ever showing the consent
     * screen: for each cloud request and the revoke on disconnect. A grant the user has since withdrawn
     * fails as an ordinary authentication error instead of popping a consent screen out of a background
     * sync — or out of a *disconnect*, where asking for consent to then throw it away would be absurd.
     *
     * The token may come from Play services' cache and so be dead; see [freshAccessToken].
     */
    suspend fun accessToken(): Result<String> {
        val result = authorize().valueOrElse { return it }
        if (result.hasResolution()) {
            // Not an error worth logging at WARN: this is the ordinary "the user has to re-consent"
            // state, which the caller turns into a normal CloudAuthException for the bell.
            return Result.Err(CloudAuthException("Google Drive authorization needs the user's consent"))
        }
        return tokenOf(result)
    }

    /**
     * Answers with an access token that cannot be a dead one from Play services' cache, for the
     * interactive connect: either the user has just consented, or the token was issued after the cached
     * one was dropped ([clearToken]). Shows the consent screen when Play services asks for it.
     *
     * Fails when the cached token cannot be dropped, since the next answer could then be that same token.
     */
    suspend fun freshAccessToken(): Result<String> {
        val first = authorize().valueOrElse { return it }
        if (first.hasResolution()) return tokenFromConsent(first)
        val cached = first.accessToken ?: return tokenOf(first)
        clearToken(cached).onErr { return Result.Err(it) }

        val second = authorize().valueOrElse { return it }
        return if (second.hasResolution()) tokenFromConsent(second) else tokenOf(second)
    }

    private suspend fun authorize(): Result<AuthorizationResult> =
        playServicesCall("authorize Google Drive") { client.authorize(request).await() }

    /** Shows [result]'s consent screen and answers with the token the user's consent yields. */
    private suspend fun tokenFromConsent(result: AuthorizationResult): Result<String> {
        val pendingIntent = result.pendingIntent
            ?: return Result.Err(CloudAuthException("Google Drive authorization returned no consent screen"))
        val data = AndroidAuthorizationHost.launch(pendingIntent)
            ?: return Result.Err(CloudAuthException("Google Drive authorization was dismissed"))
        val consented = playServicesCall("read the consent screen's result") { client.getAuthorizationResultFromIntent(data) }
        return tokenOf(consented.valueOrElse { return it })
    }

    /**
     * Drops [token] from Play services' own token cache.
     *
     * **This is what keeps a revoked grant from looking alive to the next connect.** Revoking it at
     * Google (see [PlayServicesGrantRevoker.revoke]) happens over plain HTTPS, outside
     * Play services, so Play services never learns that the authorization it is holding has died.
     * Without this call it keeps answering [accessToken] from that cache — successfully, with
     * `hasResolution()` clear — and a connect that accepted that answer would complete with no consent
     * screen and have every Drive request fail with 401. Confirmed on-device: clearing the token is what
     * brings the consent screen back. A disconnect calls it best-effort; [freshAccessToken] insists on it.
     *
     * `AuthorizationClient.revokeAccess` looks like it should replace the HTTPS revoke and make
     * this unnecessary, but it requires an `Account` that nothing else in this flow tracks — called
     * without one it fails inside Play services with
     * `NullPointerException: ... Account.name on a null object reference`.
     */
    suspend fun clearToken(token: String): Result<Unit> = playServicesCall("clear the cached Google Drive token") {
        client.clearToken(ClearTokenRequest.builder().setToken(token).build()).awaitCompletion()
    }

    /**
     * Runs a Play services call, logging and reporting its failure rather than throwing. A failure that
     * says nothing about the grant — a task Play services cancelled, a network error or timeout — is "try
     * again later", not "reconnect": see [playServicesAuthFailure].
     */
    private suspend fun <T> playServicesCall(what: String, block: suspend () -> T): Result<T> = try {
        Result.Ok(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: PlayServicesTaskCancelledException) {
        Log.warn(TAG, "Play services cancelled the task to $what", e)
        Result.Err(CloudStorageException("Play services cancelled the task to $what"))
    } catch (e: Throwable) {
        Log.warn(TAG, "Play services failed to $what", e)
        playServicesAuthFailure((e as? ApiException)?.statusCode, e.message)
    }

    private fun tokenOf(result: AuthorizationResult): Result<String> =
        tokenFrom(result.accessToken, result.grantedScopes)
}

/**
 * The accept/reject decision for an [AuthorizationResult], kept as a top-level function rather than
 * a member so it is testable without building a Play services result object (whose only constructor
 * is the `SafeParcelable` one).
 *
 * The scope check is not belt-and-braces. Google's granular-permissions guidance is explicit that an
 * app must check which scopes the user actually granted instead of assuming the requested set was
 * approved wholesale — the consent screen lets a scope be declined on its own, and the result still
 * carries an access token when that happens. Accepting such a token would let the connect report
 * success and persist `cloudStorageType`, leaving the failure to surface much later as a 403 on
 * every Drive request.
 */
internal fun tokenFrom(accessToken: String?, grantedScopes: List<String>): Result<String> {
    if (GOOGLE_DRIVE_APPDATA_SCOPE !in grantedScopes) {
        return Result.Err(CloudAuthException("Google Drive app-data access was not granted"))
    }
    return accessToken?.let { Result.Ok(it) }
        ?: Result.Err(CloudAuthException("Google Drive authorization returned no access token"))
}

/**
 * Android's Google Drive connect flow. Unlike [OAuthConnectFlow][works.merc.keryx.app.domain.OAuthConnectFlow]
 * there is no PKCE, no browser and no redirect to capture — Play services runs the whole consent
 * interaction and answers with the token.
 *
 * The returned [OAuthTokens] carries no refresh token and no expiry: Play services owns the grant
 * and re-issues a token on demand, so there is nothing to refresh and no deadline worth recording.
 * `CloudSession.CredentialLifecycle.PlatformOwned` is what keeps `CloudSession` from trying to
 * refresh it; the stored copy exists only so a restart still reports the account as connected.
 */
class PlayServicesConnectFlow(
    private val authorization: PlayServicesAuthorization,
) : CloudConnectFlow {
    /**
     * Asks for a token that is not one Play services had cached ([PlayServicesAuthorization.freshAccessToken]).
     *
     * Connecting is an explicit user action, so it must be authoritative rather than trusting Play
     * services' cached view. When the grant was withdrawn outside this app — the user removing
     * Keryx at myaccount.google.com/connections, say — Play services keeps answering with the
     * token it cached, successfully and with `hasResolution()` clear. Trusting that answer, pressing
     * "connect" (the obvious thing to do when sync reports an authentication failure) would appear
     * to succeed while every Drive request kept failing with 401, and nothing the user could do
     * from inside the app would fix it. A connect that cannot drop the cached token therefore fails,
     * and the user tries again.
     *
     * Costs one extra Play services round trip per explicit connect, and nothing else: if the grant
     * is still good, Play services simply mints a new token and no consent screen appears. This
     * also covers a stale cache arriving by any other route, not just an external revoke.
     */
    override suspend fun connect(request: CloudConnectRequest): Result<CloudCredentials> =
        authorization.freshAccessToken()
            .map { OAuthTokens(accessToken = it, refreshToken = null, expiresAtMillis = null) }
}

/**
 * Ends Android's Google Drive grant on disconnect — `CloudSession.CredentialLifecycle.PlatformOwned`'s
 * `revoke`. Not a [CloudAuthManager]: this provider supplies both its own [CloudConnectFlow] and its
 * own access tokens, so there is no browser-PKCE flow or refresh for one to run.
 */
class PlayServicesGrantRevoker(
    private val httpClient: HttpClient,
    private val authorization: PlayServicesAuthorization,
) {
    /**
     * Revokes the grant, best-effort.
     *
     * Takes no token: the copy `CloudSession` kept from the connect expires after an hour, so by
     * disconnect time it is usually dead and Google's revoke endpoint would simply reject it. A fresh
     * one is fetched instead, without user interaction, and when even that is unavailable (the user
     * already withdrew the grant in their Google account) this reports success rather than opening a
     * consent screen mid-disconnect. `CloudSession.disconnect` clears the local tokens regardless of
     * what this returns, and calls it even when it could not read them.
     *
     * [PlayServicesAuthorization.clearToken] afterwards stops Play services from serving this now-dead
     * token. Its failure is ignored too: the next connect drops the cached token itself before accepting
     * one ([PlayServicesAuthorization.freshAccessToken]).
     */
    suspend fun revoke(): Result<Unit> {
        val fresh = authorization.accessToken().valueOrNull
            ?: return Result.Ok(Unit)
        val revoked = revokeOAuthToken {
            httpClient.submitForm(GOOGLE_REVOKE_ENDPOINT, parameters { append("token", fresh) })
        }
        authorization.clearToken(fresh)
        return revoked
    }
}

/**
 * Play services gave up on a [Task] of its own accord.
 *
 * Deliberately not a [CancellationException]: nobody cancelled the calling coroutine, and reported as
 * one it would stop the caller's remaining steps unnoticed — a disconnect would end with the tokens gone
 * but the provider still selected (`CloudConnectionService.tearDown`).
 */
private class PlayServicesTaskCancelledException : Exception("Play services cancelled the task")

/**
 * Bridges a Play services [Task] to a coroutine without depending on kotlinx-coroutines-play-services.
 * A cancelled task is a failure ([PlayServicesTaskCancelledException]), not a cancellation.
 */
private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { continuation ->
    addOnSuccessListener { continuation.resume(it) }
    addOnFailureListener { continuation.resumeWithException(it) }
    addOnCanceledListener { continuation.resumeWithException(PlayServicesTaskCancelledException()) }
}

/**
 * [await] for a `Task<Void>`. Its success value is always null, which [await]'s non-null `T` cannot
 * carry, so completion is reported as [Unit] instead.
 */
private suspend fun Task<Void>.awaitCompletion(): Unit = suspendCancellableCoroutine { continuation ->
    addOnSuccessListener { continuation.resume(Unit) }
    addOnFailureListener { continuation.resumeWithException(it) }
    addOnCanceledListener { continuation.resumeWithException(PlayServicesTaskCancelledException()) }
}
