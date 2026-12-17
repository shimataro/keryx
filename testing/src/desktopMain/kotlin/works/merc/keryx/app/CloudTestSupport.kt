package works.merc.keryx.app

import io.ktor.client.HttpClient
import kotlinx.coroutines.awaitCancellation
import works.merc.keryx.app.core.Clock
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudStorageType
import works.merc.keryx.app.core.KeryxException
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.data.cloud.CloudAuthManager
import works.merc.keryx.app.data.cloud.CloudCredentials
import works.merc.keryx.app.data.cloud.CloudStorage
import works.merc.keryx.app.data.cloud.DropboxAuthManager
import works.merc.keryx.app.data.cloud.DropboxStorage
import works.merc.keryx.app.data.cloud.GoogleDriveAuthManager
import works.merc.keryx.app.data.cloud.GoogleDriveStorage
import works.merc.keryx.app.data.cloud.OAuthTokens
import works.merc.keryx.app.data.cloud.TokenClearOutcome
import works.merc.keryx.app.data.cloud.TokenSaveOutcome
import works.merc.keryx.app.data.cloud.TokenStorage
import works.merc.keryx.app.data.cloud.oauthAccessToken
import works.merc.keryx.app.domain.CloudConnectFlow
import works.merc.keryx.app.domain.CloudConnectRequest
import works.merc.keryx.app.domain.CloudSession
import works.merc.keryx.app.domain.NotificationCenter

/**
 * In-memory [TokenStorage] fake for tests. [outcome] is what [save] reports back — set it to
 * [TokenSaveOutcome.PLAINTEXT_FILE] to model a storage that could only reach the plaintext
 * fallback file, or to [TokenSaveOutcome.NOT_PERSISTED] to model one that could not write at all —
 * which, like a real backend, leaves [stored] untouched. [outcome] is mutable so a test can model a
 * store that starts working again.
 */
class FakeTokenStorage(
    initial: CloudCredentials? = null,
    var outcome: TokenSaveOutcome = TokenSaveOutcome.SECURE,
    /** When set, [load] reports this failure instead of the stored value. */
    var loadFailure: KeryxException? = null,
) : TokenStorage {
    var stored: CloudCredentials? = initial
        private set

    override fun save(credentials: CloudCredentials): TokenSaveOutcome {
        if (outcome != TokenSaveOutcome.NOT_PERSISTED) stored = credentials
        return outcome
    }

    override fun load(): Result<CloudCredentials?> =
        loadFailure?.let { Result.Err(it) } ?: Result.Ok(stored)

    override fun clear(): TokenClearOutcome {
        stored = null
        return TokenClearOutcome.CLEARED
    }
}

/** A [CloudConnectFlow] fake that returns a canned result. */
class FakeCloudConnectFlow(
    private val result: Result<CloudCredentials> = Result.Err(CloudAuthException("no connect flow")),
) : CloudConnectFlow {
    override suspend fun connect(request: CloudConnectRequest): Result<CloudCredentials> = result
}

/** A [CloudConnectFlow] fake that suspends until cancelled — models an in-flight OAuth wait. */
class SuspendingCloudConnectFlow : CloudConnectFlow {
    override suspend fun connect(request: CloudConnectRequest): Result<CloudCredentials> = awaitCancellation()
}

/**
 * Builds a [CloudSession] with a single provider ([type], default Dropbox) selected, for tests.
 * Pass an empty [clientId] to model a provider not configured in the build. The provider's
 * [CloudSession.CredentialLifecycle] is [CloudSession.CredentialLifecycle.OAuth] over [authManager]
 * unless [lifecycle] (or, for a platform-owned token, [accessTokenProvider] and [platformRevoke]) says otherwise.
 */
fun singleProviderCloudSession(
    client: HttpClient,
    tokenStorage: TokenStorage,
    authManager: CloudAuthManager,
    clientId: String = "APPKEY",
    type: CloudStorageType = CloudStorageType.DROPBOX,
    clock: Clock = Clock { 0L },
    connectFlow: CloudConnectFlow = FakeCloudConnectFlow(),
    createStorage: (suspend () -> Result<CloudCredentials?>) -> CloudStorage =
        { credentials -> DropboxStorage(client, oauthAccessToken(credentials)) },
    accessTokenProvider: (suspend () -> Result<String?>)? = null,
    platformRevoke: suspend () -> Result<Unit> = { Result.Ok(Unit) },
    lifecycle: CloudSession.CredentialLifecycle = accessTokenProvider
        ?.let { CloudSession.CredentialLifecycle.PlatformOwned(it, platformRevoke) }
        ?: CloudSession.CredentialLifecycle.OAuth(clientId, authManager),
    selectedType: () -> CloudStorageType? = { type },
    notificationCenter: NotificationCenter = NotificationCenter(),
): CloudSession = CloudSession(
    providers = mapOf(
        type to CloudSession.Provider(
            isConfigured = clientId.isNotEmpty(),
            tokenStorage = tokenStorage,
            connectFlow = connectFlow,
            lifecycle = lifecycle,
            createStorage = createStorage,
        ),
    ),
    selectedType = selectedType,
    clock = clock,
    notificationCenter = notificationCenter,
)

/**
 * Builds a [CloudSession] with both [CloudStorageType.DROPBOX] and [CloudStorageType.GOOGLE_DRIVE]
 * registered simultaneously, for tests that exercise switching between providers (e.g.
 * `SettingsViewModel.switchTo`). Each provider gets its own token storage and connect flow so a
 * test can independently seed/observe them. [client] backs both providers' real auth managers
 * (revoke/refresh), mirroring the production wiring in `PlatformModule.desktop.kt`.
 */
fun multiProviderCloudSession(
    client: HttpClient,
    dropboxTokenStorage: TokenStorage,
    googleDriveTokenStorage: TokenStorage,
    dropboxClientId: String = "APPKEY",
    googleDriveClientId: String = "APPKEY2",
    clock: Clock = Clock { 0L },
    dropboxConnectFlow: CloudConnectFlow = FakeCloudConnectFlow(),
    googleDriveConnectFlow: CloudConnectFlow = FakeCloudConnectFlow(),
    selectedType: () -> CloudStorageType? = { CloudStorageType.DROPBOX },
    notificationCenter: NotificationCenter = NotificationCenter(),
): CloudSession = CloudSession(
    providers = mapOf(
        CloudStorageType.DROPBOX to CloudSession.Provider(
            isConfigured = dropboxClientId.isNotEmpty(),
            tokenStorage = dropboxTokenStorage,
            connectFlow = dropboxConnectFlow,
            lifecycle = CloudSession.CredentialLifecycle.OAuth(dropboxClientId, DropboxAuthManager(client, clock = clock)),
            createStorage = { credentials -> DropboxStorage(client, oauthAccessToken(credentials)) },
        ),
        CloudStorageType.GOOGLE_DRIVE to CloudSession.Provider(
            isConfigured = googleDriveClientId.isNotEmpty(),
            tokenStorage = googleDriveTokenStorage,
            connectFlow = googleDriveConnectFlow,
            lifecycle = CloudSession.CredentialLifecycle.OAuth(
                googleDriveClientId,
                GoogleDriveAuthManager(client, clientSecret = "SECRET", clock = clock),
            ),
            createStorage = { credentials -> GoogleDriveStorage(client, oauthAccessToken(credentials)) },
        ),
    ),
    selectedType = selectedType,
    clock = clock,
    notificationCenter = notificationCenter,
)
