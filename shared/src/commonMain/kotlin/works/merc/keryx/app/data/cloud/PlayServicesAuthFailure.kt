package works.merc.keryx.app.data.cloud

import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Result

/** `CommonStatusCodes.NETWORK_ERROR`. */
private const val PLAY_SERVICES_NETWORK_ERROR = 7

/** `CommonStatusCodes.INTERNAL_ERROR`. */
private const val PLAY_SERVICES_INTERNAL_ERROR = 8

/** `CommonStatusCodes.TIMEOUT`. */
private const val PLAY_SERVICES_TIMEOUT = 15

/** `CommonStatusCodes.CONNECTION_SUSPENDED_DURING_CALL`. */
private const val PLAY_SERVICES_CONNECTION_SUSPENDED_DURING_CALL = 20

/**
 * Classifies a Play services authorization failure by its [com.google.android.gms.common.api.ApiException]
 * status code (or `null` when the failure was not an `ApiException`).
 *
 * A network error, timeout, or other retryable Play services failure
 * ([PLAY_SERVICES_NETWORK_ERROR], [PLAY_SERVICES_INTERNAL_ERROR], [PLAY_SERVICES_TIMEOUT],
 * [PLAY_SERVICES_CONNECTION_SUSPENDED_DURING_CALL]) means the token could not be minted *right now*:
 * it is a [CloudStorageException], so the next sync tries again instead of telling the user to
 * reconnect. Every other status — a withdrawn grant, an unregistered signing key, a missing scope —
 * is a [CloudAuthException], which offers the reconnect action.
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
    return if (
        statusCode == PLAY_SERVICES_NETWORK_ERROR ||
        statusCode == PLAY_SERVICES_INTERNAL_ERROR ||
        statusCode == PLAY_SERVICES_TIMEOUT ||
        statusCode == PLAY_SERVICES_CONNECTION_SUSPENDED_DURING_CALL
    ) {
        Result.Err(CloudStorageException(text))
    } else {
        Result.Err(CloudAuthException(text))
    }
}
