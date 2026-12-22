package works.merc.keryx.app.domain

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import works.merc.keryx.app.core.CloudStorageType
import works.merc.keryx.app.data.cloud.CloudCredentials

/**
 * The domain/settings side of connecting and disconnecting a cloud provider: which state has to
 * change, and in what order, once an OAuth authorization has succeeded or a connection is torn
 * down. Every UI (the Compose settings and setup screens, the SwiftUI app) goes through this so
 * the ordering guarantees below live in one place instead of being re-implemented per screen.
 *
 * Deliberately *not* here: awaiting the interactive OAuth flow, its cancellation, the per-phase
 * loading state, and triggering the initial sync afterwards. Those are presentation concerns each
 * UI owns (see `awaitCancellableConnect`); this class starts where the credentials are already in hand.
 *
 * Both calls may touch the OS secure credential store (on macOS the `security` CLI, which can
 * block on an authorization dialog), so a UI caller runs them off its main thread.
 */
class CloudConnectionService(
    private val cloudSession: CloudSession,
    private val settingsRepository: SettingsRepository,
    private val syncRepository: SyncRepository,
) {

    /**
     * Records a successful authorization for [type]: clears the previous connection's sync state,
     * saves [credentials], selects [type] as the active provider in the device-local settings, and
     * writes those settings to disk — which, during Setup, also completes it
     * ([SettingsRepository.completeSetup]).
     *
     * A new authorization never inherits the previous connection's sync state
     * ([SyncRepository.clearSyncFailureState], which stops a sync in flight). [tearDown] clears it
     * too, but a teardown that never finished (the process ended after the tokens were deleted), or a
     * connect with no teardown before it, would otherwise leave `ks_generation` and `ks_last_seq >= 1`
     * behind: the first sync against the new provider's empty folder would then just create a pointer
     * to that old generation and never send a full base, so this device's data would never reach it.
     * Cleared here, the first sync joins a fresh generation and makes the full send.
     *
     * A different provider still selected is torn down first ([tearDown]), so that its credentials do not
     * stay stored with nothing left to use or remove them. This is a safeguard: the settings screens
     * confirm a replacement with the user and tear the old provider down before they connect another
     * (`CloudSyncController.connectionReplacedBy` / `switchTo`).
     *
     * That write is load-bearing and must complete before the caller starts any sync. The tokens
     * are written durably to the secure store first, but the provider selection would otherwise
     * sit in [SettingsRepository]'s coalesced write; a crash in that window would leave tokens
     * present but `cloudStorageType` null, so [CloudSession.current] reports local-only and every
     * later sync silently does nothing.
     */
    suspend fun completeConnect(type: CloudStorageType, credentials: CloudCredentials) {
        val replaced = CloudStorageType.fromId(settingsRepository.getLocalSettings().cloudStorageType)?.takeIf { it != type }
        if (replaced != null) tearDown(replaced)
        syncRepository.clearSyncFailureState {
            cloudSession.saveCredentials(type, credentials)
            settingsRepository.mutateLocalSettings { it.copy(cloudStorageType = type.id) }
            settingsRepository.completeSetup()
        }
    }

    /**
     * Disconnects [type] and clears everything a subsequent connect must not inherit: its stored
     * tokens (revoked first), the sync failure state and per-provider sync markers (see
     * [SyncRepository.clearSyncFailureState] — which stops a sync in flight, since it takes the
     * sync's own lock), and the persisted provider selection. The sync is stopped first: one that met the
     * missing credentials would tell the user to sign in again. When that state cannot be cleared, the tokens and the
     * selection are removed all the same before the failure is thrown; [completeConnect] clears what was left.
     *
     * Runs to completion even if the caller is cancelled (a UI scope closing while this waits for the
     * sync lock): stopped halfway, it would leave the old provider selected with its tokens gone. The only
     * network call, the revoke, is bounded by the HTTP timeouts.
     */
    suspend fun tearDown(type: CloudStorageType) = withContext(NonCancellable) {
        syncRepository.clearSyncFailureState(changeEvenIfNotCleared = true) {
            cloudSession.disconnect(type)
            settingsRepository.mutateLocalSettings { it.copy(cloudStorageType = null) }
        }
    }
}
