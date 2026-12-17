package works.merc.keryx.app.data.cloud

import kotlinx.serialization.json.Json
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.Result

/**
 * Shared save/load/clear contract for the secure-store backends that keep one secret per account
 * and degrade to [fallback] on any failure — currently desktop's `KeyringTokenStorage`
 * (java-keyring), `LibSecretTokenStorage` (libsecret) and `SecurityKeychainStore` (macOS's
 * `security` CLI, wrapped in `SecurityCliTokenStorage`'s cache), and Android's `KeystoreTokenStorage`
 * (Android Keystore). A concrete subclass supplies only the three backend primitives
 * ([storeSecret]/[loadSecret]/[clearSecret]); the outcome composition itself — when a backend
 * write earns [TokenSaveOutcome.SECURE], when a stale fallback copy must be cleared and what a
 * failure to clear it downgrades to, when a [clear] only counts as [TokenClearOutcome.CLEARED] —
 * is the exact contract `CloudSession`'s notification-center warnings depend on (see
 * `error-design.md`), so it lives here once instead of being re-derived, and risking drifting,
 * per backend. In `commonMain` (rather than desktop-only) so this same policy is exercisable from
 * `commonTest` — Android has no JVM-testable unit-test source set (see `docs/testing.md`), so this
 * is the only way its own outcome logic gets covered by an automated test at all.
 */
abstract class SecretStoreTokenStorage(
    private val fallback: TokenStorage,
    private val json: Json,
) : TokenStorage {

    /** Writes [payload] to the backend. Never throws — a failure is reported as `false`. */
    protected abstract fun storeSecret(payload: String): Boolean

    /**
     * Reads the backend's stored payload. `Ok(null)` means the backend has nothing stored (or cannot
     * tell "nothing" apart from a failure); `Err` means it could not be read right now. Never throws.
     */
    protected abstract fun loadSecret(): Result<String?>

    /**
     * Clears the backend's stored secret. Never throws; returns `true` only when the backend
     * confirms nothing readable is left — see each subclass's own KDoc for what "confirms" means
     * for its backend (e.g. [KeyringTokenStorage]'s conservative treatment of an ambiguous
     * missing-entry exception).
     */
    protected abstract fun clearSecret(): Boolean

    final override fun save(credentials: CloudCredentials): TokenSaveOutcome {
        val payload = json.encodeToString(CloudCredentialsSerializer, credentials)
        if (!storeSecret(payload)) {
            // Report the fallback's own outcome rather than a flat "not secure": its write can
            // fail too, and that leaves the credentials nowhere at all instead of in a plaintext file.
            return fallback.save(credentials)
        }
        // A previous run may have written the plaintext fallback before the backend became
        // available again; clear it so a stale plaintext copy doesn't linger once secure storage
        // is working, and report a copy that survived — it still hands out a readable (stale, but
        // possibly still valid) refresh token, which is exactly what the caller's plaintext
        // warning exists for. The check has to be fallback.clear()'s own answer, not a follow-up
        // fallback.load(): FileTokenStorage.load() reports a file whose JSON no longer decodes as
        // "nothing stored", so a failed delete of a corrupt-but-readable file would have looked
        // like a successful cleanup and claimed SECURE with the credentials still on disk.
        return if (fallback.clear() == TokenClearOutcome.CLEARED) {
            TokenSaveOutcome.SECURE
        } else {
            TokenSaveOutcome.PLAINTEXT_FILE
        }
    }

    final override fun load(): Result<CloudCredentials?> {
        val backend = loadSecret()
        val decoded = when (backend) {
            is Result.Ok -> backend.value?.let {
                runCatching { json.decodeFromString(CloudCredentialsSerializer, it) }
                    // Logs only the exception's type, never the exception itself: kotlinx.serialization's
                    // JsonDecodingException embeds the offending input (i.e. the credential payload) in its
                    // own message, which Log.warn(tag, message, throwable) would otherwise write
                    // straight into the log file — defeating the whole point of a secure store.
                    .onFailure { e -> Log.warn(TOKEN_STORAGE_LOG_TAG, "Stored token payload could not be decoded (${e::class.simpleName})") }
                    .getOrNull()
            }
            is Result.Err -> null
        }
        if (decoded != null) return Result.Ok(decoded)
        // Nothing usable from the backend (absent, undecodable, or unreadable). The plaintext
        // fallback may still hold usable credentials, and must win when it does — even when the
        // backend could not be read — since it is the copy that exists and works.
        val fallbackLoad = fallback.load()
        return when {
            fallbackLoad is Result.Ok && fallbackLoad.value != null -> fallbackLoad
            fallbackLoad is Result.Err -> fallbackLoad
            backend is Result.Err -> backend
            else -> Result.Ok(null)
        }
    }

    final override fun clear(): TokenClearOutcome {
        val backendCleared = clearSecret()
        val fallbackCleared = fallback.clear() == TokenClearOutcome.CLEARED
        return if (backendCleared && fallbackCleared) TokenClearOutcome.CLEARED else TokenClearOutcome.DATA_MAY_REMAIN
    }
}
