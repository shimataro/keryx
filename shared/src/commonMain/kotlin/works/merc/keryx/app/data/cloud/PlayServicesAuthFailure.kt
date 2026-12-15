package works.merc.keryx.app.data.cloud

import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Result

/** `CommonStatusCodes.NETWORK_ERROR`. */
private const val PLAY_SERVICES_NETWORK_ERROR = 7

/** `CommonStatusCodes.TIMEOUT`. */
private const val PLAY_SERVICES_TIMEOUT = 15

/**
 * Classifies a Play services authorization failure by its [com.google.android.gms.common.api.ApiException]
 * status code (or `null` when the failure was not an `ApiException`).
 *
 * A network error or timeout ([PLAY_SERVICES_NETWORK_ERROR], [PLAY_SERVICES_TIMEOUT]) means the
 * token could not be minted *right now*: it is a [CloudStorageException], so the next sync tries
 * again instead of telling the user to reconnect. Every other status — a withdrawn grant, an
 * unregistered signing key, a missing scope, an internal Play services failure — is a
 * [CloudAuthException], which offers the reconnect action.
 *
 * Kept in `:shared` (rather than in `androidGms`) as a pure function with no Play services type in
 * its signature, so it is covered by `commonTest`; `androidGms` has no host-test source set. The
 * status codes are the stable `CommonStatusCodes` values, and this function must not depend on the
 * Android SDK.
 *
 * @param statusCode The `ApiException.statusCode`, or `null` for a non-`ApiException` failure.
 * @param message A message to surface to the log; never user-facing text.
 */
fun playServicesAuthFailure(statusCode: Int?, message: String?): Result.Err {
    val text = message ?: "Google Drive authorization failed"
    return if (statusCode == PLAY_SERVICES_NETWORK_ERROR || statusCode == PLAY_SERVICES_TIMEOUT) {
        Result.Err(CloudStorageException(text))
    } else {
        Result.Err(CloudAuthException(text))
    }
}
