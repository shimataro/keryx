package works.merc.keryx.app.data.cloud

import works.merc.keryx.app.core.Result

/**
 * Persists a cloud provider's credentials ([CloudCredentials] — OAuth tokens or an app password)
 * in the OS secure store (Keychain / Credential Manager / Secret Service). One instance is created
 * per provider — they must not be shared, since some implementations cache the loaded value. The
 * provider is distinguished by a per-instance account/file name derived from
 * [works.merc.keryx.app.core.CloudStorageType.id].
 */
interface TokenStorage {
    /**
     * Persists [credentials]. Implementations never throw — a backend failure degrades to the
     * plaintext-file fallback instead (see `SECURITY.md`), so the connect flow can never be
     * aborted by a storage problem.
     *
     * @return where the credentials actually ended up. Not a success/failure flag: of the three
     * outcomes only [TokenSaveOutcome.NOT_PERSISTED] means nothing was written, and even then the
     * caller's in-memory session keeps working until the app exits.
     */
    fun save(credentials: CloudCredentials): TokenSaveOutcome

    /**
     * The stored credentials. Never throws.
     *
     * `Result.Ok(null)` is the permanent "not connected" state: nothing is stored, or what is stored
     * can never be used (it no longer decodes, its Keystore key was invalidated), which only the user
     * fixing it by connecting again can change. `Result.Err` means the store could not be read *right
     * now* (a locked Keychain, an I/O failure, the Keystore being unavailable): the credentials may
     * still be there, and the next read may succeed. A caller must not treat an `Err` as "not
     * connected" — that would ask the user to reconnect for a transient failure.
     */
    fun load(): Result<CloudCredentials?>

    /**
     * Removes the credentials from every store this instance manages — its own, plus the plaintext
     * fallback it wraps, if any. Implementations never throw.
     *
     * @return whether anything readable may still be left behind. A caller cannot infer this from
     * [load] reporting `Ok(null)` afterwards: the plaintext fallback reports a file whose JSON no
     * longer decodes as "nothing stored", yet the credential text inside it stays perfectly readable
     * on disk. Only the store that attempted the removal can tell those two apart, which is why the
     * answer is reported from here rather than re-derived by the caller.
     *
     * [works.merc.keryx.app.domain.CloudSession.disconnect] deliberately ignores it: a disconnect
     * that could not remove the file has no recovery path to offer the user yet (raising a warning
     * there would need its own localized message, which is a separate change). The one caller that
     * does act on it is Android's `KeystoreTokenStorage`, whose successful encrypted save downgrades
     * its own result to [TokenSaveOutcome.PLAINTEXT_FILE] when a stale plaintext copy survived.
     */
    fun clear(): TokenClearOutcome
}

/**
 * Where a [TokenStorage.save] left the credentials. The two facts a caller needs — whether they survive
 * a restart, and whether anything readable is left on disk — are folded into one closed set
 * because only these three combinations are reachable.
 */
enum class TokenSaveOutcome {
    /**
     * In the OS secure store (on Android, the Keystore-encrypted file), with no plaintext copy
     * left on disk.
     */
    SECURE,

    /**
     * Readable in the 0600 plaintext fallback file: either the secure store could not be reached,
     * or a secure write succeeded but a stale fallback copy could not be removed afterwards.
     */
    PLAINTEXT_FILE,

    /**
     * Not persisted anywhere — the secure store could not be reached and the fallback write failed
     * too. The credentials work for this session only; the user has to connect the account again after
     * a restart.
     */
    NOT_PERSISTED,
}

/**
 * Whether a [TokenStorage.clear] actually left the store empty. An enum rather than a `Boolean` for
 * the same reason [TokenSaveOutcome] is one: the call site then reads as the fact it asserts instead
 * of as an unlabelled true/false.
 */
enum class TokenClearOutcome {
    /** Nothing readable is left in any store this instance manages. */
    CLEARED,

    /**
     * A removal did not take effect, so the credentials may still be readable. Typically a `File.delete()`
     * that returned false, leaving the plaintext fallback file — and the long-lived refresh token
     * inside it — in place.
     */
    DATA_MAY_REMAIN,
}

/** Shared [works.merc.keryx.app.core.Log] tag for every [TokenStorage] implementation. */
const val TOKEN_STORAGE_LOG_TAG = "TokenStorage"
