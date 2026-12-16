package works.merc.keryx.app.data.cloud

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Result
import works.merc.keryx.app.testContext
import java.io.File
import java.security.InvalidKeyException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.ProviderException
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.IllegalBlockSizeException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Verifies [KeystoreTokenStorage.save]'s fallback path never leaves the stale encrypted file
 * shadowing the fresh tokens just written to `fallback`. A prior version relied on a plain
 * `File.delete()` to remove that stale file, which is not guaranteed to succeed on every Android
 * storage backend; when it failed, [KeystoreTokenStorage.load] kept returning the old,
 * already-rotated-away tokens instead of the ones actually written to `fallback`.
 *
 * Forces encryption itself to fail deterministically by overwriting the Keystore entry at the
 * same alias with an asymmetric key pair — [KeystoreTokenStorage] then casts the retrieved key
 * `as SecretKey?`, which throws `ClassCastException` against a `PrivateKey`.
 */
class KeystoreTokenStorageDeviceTest {
    private val cleanup = mutableListOf<File>()
    private val keyAliasesToCleanup = mutableListOf<String>()

    @AfterTest
    fun tearDown() {
        cleanup.forEach { it.deleteRecursively() }
        if (keyAliasesToCleanup.isNotEmpty()) {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            keyAliasesToCleanup.forEach { alias -> runCatching { keyStore.deleteEntry(alias) } }
        }
    }

    private fun tempDir(name: String): File =
        File(testContext().cacheDir, "keystoretokenstorage-devicetest-$name-${UUID.randomUUID()}")
            .apply { mkdirs() }
            .also { cleanup += it }

    @Test
    fun saveFallsBackToFreshTokensEvenWhenTheStaleEncryptedFileSurvives() {
        val account = "devicetest-${UUID.randomUUID()}"
        val encryptedDir = tempDir("encrypted")
        val fallbackDir = tempDir("fallback")
        val fallback = FileTokenStorage(dirOverride = fallbackDir.absolutePath, fileName = ".${account}_tokens.json")
        val storage = KeystoreTokenStorage(fallback = fallback, account = account, dirOverride = encryptedDir.absolutePath)

        val keyAlias = "keryx_token_$account"
        keyAliasesToCleanup += keyAlias

        val oldTokens = OAuthTokens(accessToken = "old-access", refreshToken = "old-refresh")
        assertEquals(
            TokenSaveOutcome.SECURE,
            storage.save(oldTokens),
            "the first save must report a Keystore-encrypted store",
        )
        val encryptedFile = File(encryptedDir, ".${account}_tokens.enc")
        assertTrue(encryptedFile.exists() && encryptedFile.length() > 0, "the first save must produce a real encrypted file")

        // Overwrite the Keystore entry at the same alias with an asymmetric key pair: the next
        // save()'s `getKey(alias, null) as SecretKey?` then throws ClassCastException, forcing
        // encryption — and therefore the whole save() — to fail.
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val spec = KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
            .setDigests(KeyProperties.DIGEST_SHA256)
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply { initialize(spec) }.generateKeyPair()
        assertTrue(keyStore.getKey(keyAlias, null) !is SecretKey, "the replacement Keystore entry must not be a SecretKey")

        val newTokens = OAuthTokens(accessToken = "new-access", refreshToken = "new-refresh")
        // PLAINTEXT_FILE = "only the plaintext fallback holds this token" — what CloudSession turns
        // into a notification-center warning.
        assertEquals(
            TokenSaveOutcome.PLAINTEXT_FILE,
            storage.save(newTokens),
            "a failed encryption must report the plaintext fallback",
        )

        // Checked before calling load() below, deliberately: load()'s own truncated-file handling
        // (bytes.size <= GCM_IV_LENGTH_BYTES) deletes a file this short as its next side effect —
        // exactly the "cleans up on its own next read" save() itself documents — so asserting
        // existence *after* load() would be asserting a state load() just changed out from under it.
        assertTrue(encryptedFile.exists(), "the stale encrypted file must remain in place (zeroed out) right after save(), not be deleted")
        assertEquals(0L, encryptedFile.length(), "the stale encrypted file must be invalidated, not left holding decryptable old tokens")
        assertEquals(Result.Ok(newTokens), storage.load(), "load() must return the fresh fallback tokens, not the stale encrypted ones")
    }

    /** A [KeystoreTokenStorage] + [FileTokenStorage] fallback pair, with both backing files exposed. */
    private class Fixture(val storage: KeystoreTokenStorage, val encryptedFile: File, val fallbackFile: File)

    /** Sets up a fresh [KeystoreTokenStorage] + [FileTokenStorage] fallback pair for one test. */
    private fun newStorage(account: String = "devicetest-${UUID.randomUUID()}"): Fixture {
        val encryptedDir = tempDir("encrypted")
        val fallbackDir = tempDir("fallback")
        val fallbackFileName = ".${account}_tokens.json"
        val fallback = FileTokenStorage(dirOverride = fallbackDir.absolutePath, fileName = fallbackFileName)
        keyAliasesToCleanup += "keryx_token_$account"
        val storage = KeystoreTokenStorage(fallback = fallback, account = account, dirOverride = encryptedDir.absolutePath)
        return Fixture(
            storage = storage,
            encryptedFile = File(encryptedDir, ".${account}_tokens.enc"),
            fallbackFile = File(fallbackDir, fallbackFileName),
        )
    }

    @Test
    fun saveThenLoadRoundTripsThroughRealKeystoreEncryption() {
        val fixture = newStorage()
        val tokens = OAuthTokens(accessToken = "access-1", refreshToken = "refresh-1", expiresAtMillis = 12345L)

        assertEquals(
            TokenSaveOutcome.SECURE,
            fixture.storage.save(tokens),
            "a Keystore-encrypted save must report a secure store",
        )

        // Assert the round trip actually went through Keystore encryption, not KeystoreTokenStorage's
        // own fallback path: save() falls back to FileTokenStorage silently on encryption failure, and
        // load() prefers the fallback whenever the encrypted file is absent — so an equality check on
        // load()'s result alone would pass even if every save had silently gone straight to fallback.
        assertTrue(
            fixture.encryptedFile.exists() && fixture.encryptedFile.length() > 0,
            "save() must have produced a real encrypted file rather than falling back",
        )
        assertTrue(!fixture.fallbackFile.exists(), "a successful encrypted save() must clear() the fallback file")
        assertEquals(Result.Ok(tokens), fixture.storage.load())
    }

    @Test
    fun appPasswordCredentialsRoundTripThroughRealKeystoreEncryption() {
        val fixture = newStorage()
        val credentials = AppPasswordCredentials(
            serverUrl = "https://cloud.example.com",
            userId = "alice",
            loginName = "alice@example.com",
            appPassword = "app-password",
        )

        assertEquals(TokenSaveOutcome.SECURE, fixture.storage.save(credentials))
        // As above: the encrypted file must exist, or load() could be reading the fallback instead.
        assertTrue(fixture.encryptedFile.exists() && fixture.encryptedFile.length() > 0)
        assertTrue(!fixture.fallbackFile.exists())
        assertEquals(Result.Ok(credentials), fixture.storage.load())
    }

    /**
     * A successful encrypted save may report [TokenSaveOutcome.SECURE] only once the plaintext
     * copy is actually gone. `clear()` swallows a `File.delete()` that returned false, so a
     * fallback that keeps handing out tokens has to downgrade the outcome — otherwise an old (and
     * possibly still valid) refresh token stays readable on disk while `save()` claims a secure
     * store, and the caller raises no warning about it.
     */
    @Test
    fun saveReportsThePlaintextFileWhenTheStaleFallbackCopySurvivesCleanup() {
        val account = "devicetest-${UUID.randomUUID()}"
        val encryptedDir = tempDir("encrypted")
        val fallback = StubbornFallback(OAuthTokens(accessToken = "stale-access", refreshToken = "stale-refresh"))
        keyAliasesToCleanup += "keryx_token_$account"
        val storage = KeystoreTokenStorage(fallback = fallback, account = account, dirOverride = encryptedDir.absolutePath)

        val outcome = storage.save(OAuthTokens(accessToken = "fresh-access", refreshToken = "fresh-refresh"))

        assertTrue(fallback.clearCalls > 0, "save() must still try to clear the plaintext fallback")
        assertEquals(
            TokenSaveOutcome.PLAINTEXT_FILE,
            outcome,
            "a plaintext copy that survived cleanup must not be reported as a secure store",
        )
        assertTrue(
            File(encryptedDir, ".${account}_tokens.enc").length() > 0,
            "the fresh tokens must still have reached the encrypted file",
        )
    }

    /**
     * A plaintext fallback whose `clear()` does nothing — the shape [FileTokenStorage] degrades to
     * when `File.delete()` fails and it can only log the failure.
     */
    private class StubbornFallback(private var tokens: CloudCredentials?) : TokenStorage {
        var clearCalls = 0
            private set

        override fun save(credentials: CloudCredentials): TokenSaveOutcome {
            this.tokens = credentials
            return TokenSaveOutcome.PLAINTEXT_FILE
        }

        override fun load(): Result<CloudCredentials?> = Result.Ok(tokens)

        override fun clear(): TokenClearOutcome {
            clearCalls++ // deliberately keeps `tokens`: models a delete that failed
            return TokenClearOutcome.DATA_MAY_REMAIN
        }
    }

    /**
     * The regression [TokenClearOutcome] was introduced for. [KeystoreTokenStorage.save] used to
     * confirm its plaintext cleanup with `fallback.load() == null`, but [FileTokenStorage.load]
     * reports a file whose JSON no longer decodes as "nothing stored" — so a corrupt-but-readable
     * copy that a failed `File.delete()` left behind looked like a successful cleanup and was
     * reported as [TokenSaveOutcome.SECURE], leaving the refresh token inside it readable on disk
     * with no warning raised at all.
     *
     * The real [FileTokenStorage] end of this — a malformed surviving file still reporting
     * [TokenClearOutcome.DATA_MAY_REMAIN] — is covered by
     * `FileTokenStorageTest.clearReportsDataMayRemainForASurvivingMalformedFile`, which can force a
     * delete failure portably (it strips write permission from the containing directory). This test
     * pins the other half: the outcome [KeystoreTokenStorage] derives from that report.
     */
    @Test
    fun saveReportsThePlaintextFileWhenTheSurvivingFallbackCopyIsMalformed() {
        val account = "devicetest-${UUID.randomUUID()}"
        val encryptedDir = tempDir("encrypted")
        val fallback = MalformedStubbornFallback()
        keyAliasesToCleanup += "keryx_token_$account"
        val storage = KeystoreTokenStorage(fallback = fallback, account = account, dirOverride = encryptedDir.absolutePath)

        val outcome = storage.save(OAuthTokens(accessToken = "fresh-access", refreshToken = "fresh-refresh"))

        assertTrue(fallback.clearCalls > 0, "save() must still try to clear the plaintext fallback")
        assertEquals(
            TokenSaveOutcome.PLAINTEXT_FILE,
            outcome,
            "a surviving plaintext copy must be reported even when its JSON no longer decodes",
        )
        assertTrue(
            File(encryptedDir, ".${account}_tokens.enc").length() > 0,
            "the fresh tokens must still have reached the encrypted file",
        )
    }

    /**
     * A plaintext fallback holding a file whose JSON no longer decodes — [load] therefore reports it
     * as absent, exactly as [FileTokenStorage] does — and whose `clear()` could not remove it.
     */
    private class MalformedStubbornFallback : TokenStorage {
        var clearCalls = 0
            private set

        override fun save(credentials: CloudCredentials): TokenSaveOutcome = TokenSaveOutcome.PLAINTEXT_FILE

        /** Undecodable content reads back as "nothing stored" — the blind spot this guards. */
        override fun load(): Result<CloudCredentials?> = Result.Ok(null)

        override fun clear(): TokenClearOutcome {
            clearCalls++ // models a delete that failed on a file load() cannot see
            return TokenClearOutcome.DATA_MAY_REMAIN
        }
    }

    @Test
    fun loadReturnsNullWhenNothingWasEverSaved() {
        val fixture = newStorage()

        assertEquals(Result.Ok(null), fixture.storage.load())
    }

    @Test
    fun clearDeletesTheEncryptedFileAndSubsequentLoadReturnsNull() {
        val account = "devicetest-${UUID.randomUUID()}"
        val encryptedDir = tempDir("encrypted")
        val fallbackDir = tempDir("fallback")
        val fallback = FileTokenStorage(dirOverride = fallbackDir.absolutePath, fileName = ".${account}_tokens.json")
        keyAliasesToCleanup += "keryx_token_$account"
        val storage = KeystoreTokenStorage(fallback = fallback, account = account, dirOverride = encryptedDir.absolutePath)

        storage.save(OAuthTokens(accessToken = "access-1"))
        val encryptedFile = File(encryptedDir, ".${account}_tokens.enc")
        assertTrue(encryptedFile.exists(), "save() must have produced an encrypted file")

        storage.clear()

        assertTrue(!encryptedFile.exists(), "clear() must delete the encrypted file")
        assertEquals(Result.Ok(null), storage.load(), "load() must return null once cleared")
    }

    /**
     * Covers [KeystoreTokenStorage.load]'s truncated-file discard branch (`bytes.size <=
     * GCM_IV_LENGTH_BYTES`) — a file this short cannot even hold a full GCM IV, let alone any
     * ciphertext, so it must be treated as corrupt and cleaned up rather than passed to the cipher.
     */
    @Test
    fun loadDiscardsATruncatedEncryptedFileAndFallsBackToNull() {
        val account = "devicetest-${UUID.randomUUID()}"
        val encryptedDir = tempDir("encrypted")
        val fallbackDir = tempDir("fallback")
        val fallback = FileTokenStorage(dirOverride = fallbackDir.absolutePath, fileName = ".${account}_tokens.json")
        keyAliasesToCleanup += "keryx_token_$account"
        val storage = KeystoreTokenStorage(fallback = fallback, account = account, dirOverride = encryptedDir.absolutePath)

        val encryptedFile = File(encryptedDir, ".${account}_tokens.enc").apply {
            parentFile?.mkdirs()
            // Shorter than the 12-byte GCM IV alone (see KeystoreTokenStorage.GCM_IV_LENGTH_BYTES).
            writeBytes(ByteArray(4))
        }

        assertEquals(Result.Ok(null), storage.load(), "a truncated encrypted file must not be handed to the cipher")
        assertTrue(!encryptedFile.exists(), "the truncated file must be discarded")
    }

    /** As above, for a file long enough for the IV but not for the GCM tag: no key could ever open it. */
    @Test
    fun loadDiscardsAFileTooShortForTheGcmTag() {
        val fixture = newStorage()
        fixture.storage.save(OAuthTokens(accessToken = "access-1"))
        fixture.encryptedFile.writeBytes(fixture.encryptedFile.readBytes().copyOf(20))

        assertEquals(Result.Ok(null), fixture.storage.load())
        assertTrue(!fixture.encryptedFile.exists(), "the truncated file must be discarded")
    }

    /** Generates an AES/GCM key at [alias] for [purposes], replacing whatever key was there. */
    private fun replaceKey(alias: String, purposes: Int) {
        val spec = KeyGenParameterSpec.Builder(alias, purposes)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec) }.generateKey()
    }

    /**
     * A Keystore failure that says nothing about the stored file must keep it and be reported as a
     * failure. Forced with a key that may not decrypt: `Cipher.init` then fails with the same plain
     * `InvalidKeyException` the Keystore uses for a transient failure.
     */
    @Test
    fun loadKeepsTheEncryptedFileWhenTheKeystoreFailsWithoutProvingItUnusable() {
        val account = "devicetest-${UUID.randomUUID()}"
        val fixture = newStorage(account)
        fixture.storage.save(OAuthTokens(accessToken = "access-1"))
        val encrypted = fixture.encryptedFile.readBytes()
        replaceKey("keryx_token_$account", KeyProperties.PURPOSE_ENCRYPT)

        // The subtype matters: a CloudAuthException would tell the user to reconnect.
        assertIs<CloudStorageException>(assertIs<Result.Err>(fixture.storage.load()).exception)
        assertContentEquals(encrypted, fixture.encryptedFile.readBytes(), "the encrypted file must be left as it was")
    }

    /** A file encrypted under a key that is gone never authenticates again: discarded, "not connected". */
    @Test
    fun loadDiscardsTheEncryptedFileWhenItDoesNotAuthenticate() {
        val account = "devicetest-${UUID.randomUUID()}"
        val fixture = newStorage(account)
        fixture.storage.save(OAuthTokens(accessToken = "access-1"))
        replaceKey("keryx_token_$account", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)

        assertEquals(Result.Ok(null), fixture.storage.load())
        assertTrue(!fixture.encryptedFile.exists(), "a file that can never be decrypted must be discarded")
    }

    @Test
    fun onlyAnInvalidatedKeyOrAFailedAuthenticationIsAPermanentDecryptionFailure() {
        assertTrue(isPermanentDecryptionFailure(KeyPermanentlyInvalidatedException()))
        assertTrue(isPermanentDecryptionFailure(AEADBadTagException()))
        assertTrue(!isPermanentDecryptionFailure(InvalidKeyException("Keystore operation failed")))
        assertTrue(!isPermanentDecryptionFailure(IllegalBlockSizeException()))
        assertTrue(!isPermanentDecryptionFailure(ProviderException("Keystore unavailable")))
    }
}
