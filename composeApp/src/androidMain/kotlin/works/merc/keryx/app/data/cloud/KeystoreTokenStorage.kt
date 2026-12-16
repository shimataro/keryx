package works.merc.keryx.app.data.cloud

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import kotlinx.serialization.json.Json
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.platform.AndroidAppContext
import java.io.File
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val ANDROID_KEYSTORE = "AndroidKeyStore"
private const val KEY_ALGORITHM = KeyProperties.KEY_ALGORITHM_AES
private const val TRANSFORMATION = "${KeyProperties.KEY_ALGORITHM_AES}/${KeyProperties.BLOCK_MODE_GCM}/${KeyProperties.ENCRYPTION_PADDING_NONE}"
private const val GCM_TAG_LENGTH_BITS = 128
private const val GCM_IV_LENGTH_BYTES = 12

/** The shortest file an encryption can produce: the IV and the GCM tag around an empty payload. */
private const val MIN_ENCRYPTED_LENGTH_BYTES = GCM_IV_LENGTH_BYTES + GCM_TAG_LENGTH_BITS / 8

/**
 * Android's [TokenStorage]: an AES-256/GCM key held in the Android Keystore (the key material
 * never leaves secure hardware/TEE where the device supports it) encrypts the token JSON, which
 * is then written to a plain file — the same shape as [FileTokenStorage], just with an encrypted
 * payload instead of plaintext. One key alias and one file per provider (derived from
 * [works.merc.keryx.app.core.CloudStorageType.id]), matching [FileTokenStorage]'s own
 * per-provider naming and the "never share an instance across providers" rule in
 * [TokenStorage]'s KDoc.
 *
 * The save/load/clear outcome policy itself (when a write earns [TokenSaveOutcome.SECURE], when a
 * stale fallback copy must be cleared, when [clear] counts as [TokenClearOutcome.CLEARED]) lives
 * in [SecretStoreTokenStorage] — this class supplies only the three Keystore-backed primitives.
 *
 * `setUserAuthenticationRequired(false)`: background sync (the periodic `WorkManager` refresh)
 * must be able to decrypt tokens with the device locked, so the key cannot require a recent
 * biometric/PIN unlock the way a per-transaction secret normally would.
 *
 * A decryption failure is never surfaced as an exception; what [loadSecret] makes of it depends on
 * whether it can ever succeed ([isPermanentDecryptionFailure]). A key that was permanently
 * invalidated, or a file the key does not authenticate (encrypted under a key that is gone), is
 * treated identically to "no secret stored" and the file is deleted, so the app prompts the user to
 * reconnect rather than looping on an undecryptable file. Any other failure (the Keystore service
 * being unavailable or busy, say) is an `Err` that keeps the file: the credentials in it are still
 * good, and the next read may succeed. Before Android 12 a lost connection to the Keystore can also
 * look like a missing key, which reads as "no secret stored" but keeps the file too (see
 * `docs/known-issues.md`).
 */
class KeystoreTokenStorage(
    fallback: TokenStorage,
    account: String,
    dirOverride: String? = null,
    json: Json = Json { ignoreUnknownKeys = true },
) : SecretStoreTokenStorage(fallback, json) {

    private val keyAlias = "keryx_token_$account"
    private val file = File(dirOverride ?: AndroidAppContext.application.filesDir.absolutePath, ".${account}_tokens.enc")

    override fun storeSecret(payload: String): Boolean {
        val result = runCatching {
            val key = getOrCreateKey()
            val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
            val ciphertext = cipher.doFinal(payload.encodeToByteArray())
            val iv = cipher.iv
            check(iv.size == GCM_IV_LENGTH_BYTES) { "Unexpected GCM IV length: ${iv.size}" }
            atomicWrite(iv + ciphertext)
        }
        if (result.isFailure) {
            Log.warn(TOKEN_STORAGE_LOG_TAG, "Keystore token save failed, falling back to file storage", result.exceptionOrNull())
            // A previously-successful encrypted save may have left `file` holding now-stale
            // tokens that are still perfectly decryptable. loadSecret() always prefers `file` when
            // it exists and decrypts, so leaving it in place would silently keep serving those
            // old, since-rotated tokens forever — even though the caller's fallback write is about
            // to write the fresh ones. File.delete() is not guaranteed to succeed on every Android
            // storage backend, so invalidate the content atomically instead: an empty file is
            // under MIN_ENCRYPTED_LENGTH_BYTES, which loadSecret() already treats as "truncated,
            // discard" and cleans up on its own next read.
            if (file.exists()) {
                runCatching { atomicWrite(ByteArray(0)) }
                    .onFailure { e -> Log.warn(TOKEN_STORAGE_LOG_TAG, "Failed to invalidate stale encrypted token file", e) }
            }
            return false
        }
        return true
    }

    // Write to a sibling temp file, then atomically replace the target — the same idiom
    // FileTokenStorage.save() uses. file.writeBytes() straight into the token file would
    // truncate it first, so a process death mid-write left a truncated file that loadSecret()
    // discards, forcing the user to reconnect.
    private fun atomicWrite(bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        try {
            tmp.writeBytes(bytes)
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    override fun loadSecret(): Result<String?> {
        val bytes = try {
            Files.readAllBytes(file.toPath())
        } catch (e: NoSuchFileException) {
            // The file is absent. Do this by attempting the read rather than by `File.exists()`,
            // because `exists()` returns false when the parent directory is inaccessible even though
            // the file is there.
            return Result.Ok(null)
        } catch (e: NotDirectoryException) {
            // A path component that must be a directory is a file: treat as absent.
            return Result.Ok(null)
        } catch (e: FileSystemException) {
            // Some JDKs report ENOTDIR as a generic FileSystemException whose message says
            // "Not a directory"; that is still "nothing to load". Anything else is a real read
            // failure where the credentials may still be present.
            if (e.message?.contains("Not a directory", ignoreCase = true) == true) {
                return Result.Ok(null)
            }
            Log.warn(TOKEN_STORAGE_LOG_TAG, "Encrypted token file could not be read", e)
            return Result.Err(CloudStorageException("Encrypted token file could not be read (${e::class.simpleName})"))
        } catch (e: AccessDeniedException) {
            // The encrypted file (or a parent) is present but cannot be read: the credentials may
            // still be inside, so this is "try again later", not "not connected".
            Log.warn(TOKEN_STORAGE_LOG_TAG, "Encrypted token file could not be read", e)
            return Result.Err(CloudStorageException("Encrypted token file could not be read (${e::class.simpleName})"))
        } catch (e: Exception) {
            Log.warn(TOKEN_STORAGE_LOG_TAG, "Encrypted token file could not be read", e)
            return Result.Err(CloudStorageException("Encrypted token file could not be read (${e::class.simpleName})"))
        }
        if (bytes.size < MIN_ENCRYPTED_LENGTH_BYTES) {
            Log.warn(TOKEN_STORAGE_LOG_TAG, "Encrypted token file is truncated, discarding")
            file.delete()
            return Result.Ok(null)
        }
        val key = try {
            getExistingKey()
        } catch (e: Exception) {
            // The Keystore itself could not be reached (not just a missing alias): a transient
            // failure, worth retrying on the next read rather than asking the user to reconnect.
            Log.warn(TOKEN_STORAGE_LOG_TAG, "Keystore key could not be read", e)
            return Result.Err(CloudStorageException("Keystore key could not be read (${e::class.simpleName})"))
        } ?: return Result.Ok(null) // Keeps the file: before API 31, null can also mean the Keystore was unreachable.
        return try {
            val iv = bytes.copyOfRange(0, GCM_IV_LENGTH_BYTES)
            val ciphertext = bytes.copyOfRange(GCM_IV_LENGTH_BYTES, bytes.size)
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
            }
            Result.Ok(cipher.doFinal(ciphertext).decodeToString())
        } catch (e: Exception) {
            if (!isPermanentDecryptionFailure(e)) {
                // The Keystore could not do the work right now; the file is still good, so keep it
                // and let the next read try again.
                Log.warn(TOKEN_STORAGE_LOG_TAG, "Token decryption failed, keeping the encrypted file", e)
                return Result.Err(CloudStorageException("Token decryption failed (${e::class.simpleName})"))
            }
            // Key invalidated (Keystore reset, restore to a different device, OS upgrade that
            // dropped hardware-backed keys) — treat exactly like "nothing saved" rather than
            // crashing; the unreadable file is cleaned up so it doesn't linger forever.
            Log.warn(TOKEN_STORAGE_LOG_TAG, "Token decryption failed, treating as unauthenticated", e)
            file.delete()
            Result.Ok(null)
        }
    }

    override fun clearSecret(): Boolean {
        val encryptedGone = runCatching {
            if (file.exists() && !file.delete()) {
                Log.warn(TOKEN_STORAGE_LOG_TAG, "Encrypted token file delete returned false")
            }
            !file.exists()
        }.onFailure { e -> Log.warn(TOKEN_STORAGE_LOG_TAG, "Encrypted token file delete failed", e) }
            .getOrDefault(false)
        // The key alias is not itself token data: without the ciphertext file it decrypts nothing,
        // so a key that outlives the file leaves nothing readable behind and must not downgrade the
        // outcome. (KeyStore.deleteEntry's behavior on an absent alias is provider-specific too, so
        // folding it in would risk reporting DATA_MAY_REMAIN for an already-empty store.)
        runCatching { keyStore().deleteEntry(keyAlias) }
            .onFailure { e -> Log.warn(TOKEN_STORAGE_LOG_TAG, "Keystore key delete failed", e) }
        return encryptedGone
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun getExistingKey(): SecretKey? = keyStore().getKey(keyAlias, null) as SecretKey?

    private fun getOrCreateKey(): SecretKey = getExistingKey() ?: run {
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(false)
            .build()
        KeyGenerator.getInstance(KEY_ALGORITHM, ANDROID_KEYSTORE).apply {
            init(spec)
        }.generateKey()
    }
}

/**
 * Whether a failed decryption can never succeed: the key was permanently invalidated, or the
 * ciphertext does not authenticate under it (`AEADBadTagException`, a [BadPaddingException]). The
 * Keystore reports its other failures, transient ones included, as a plain `InvalidKeyException` from
 * `Cipher.init` or an `IllegalBlockSizeException` from `Cipher.doFinal`, which prove nothing about the
 * stored file.
 */
internal fun isPermanentDecryptionFailure(e: Exception): Boolean =
    e is KeyPermanentlyInvalidatedException || e is BadPaddingException
