package works.merc.keryx.app.data.cloud

import works.merc.keryx.app.core.CloudStorageFullException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import works.merc.keryx.app.core.CLOUD_RATE_LIMIT_BACKOFF_MS
import works.merc.keryx.app.core.CLOUD_RATE_LIMIT_JITTER_MS
import works.merc.keryx.app.core.CLOUD_RATE_LIMIT_MAX_RETRIES
import works.merc.keryx.app.core.CLOUD_RATE_LIMIT_MAX_WAIT_MS
import works.merc.keryx.app.core.CloudAuthException
import works.merc.keryx.app.core.CloudRateLimitedException
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Result
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `CloudStorage.kt`'s rate-limit classification ([cloudStorageError]) and retry ([withCloudCredential]). */
@OptIn(ExperimentalCoroutinesApi::class)
class CloudRateLimitTest {

    /** Jitter of zero, so a backoff is exactly [CLOUD_RATE_LIMIT_BACKOFF_MS] doubled per retry. */
    private val noJitter = object : Random() {
        override fun nextBits(bitCount: Int): Int = 0
    }

    private fun limited(retryAfterMs: Long?) = Result.Err(CloudRateLimitedException("limited", retryAfterMs))

    // ---- Classification ----

    @Test
    fun a429IsARateLimitCarryingItsRetryAfter() {
        val err = cloudStorageError("P", 429, "slow down", retryAfter = "7")
        val e = assertIs<CloudRateLimitedException>(err.exception)
        assertEquals(7_000L, e.retryAfterMs)
    }

    @Test
    fun a429WithoutRetryAfterIsARateLimitToBackOffFrom() {
        val e = assertIs<CloudRateLimitedException>(cloudStorageError("P", 429, "").exception)
        assertNull(e.retryAfterMs)
    }

    @Test
    fun a503IsARateLimitOnlyWhenItNamesARetryAfter() {
        assertIs<CloudRateLimitedException>(cloudStorageError("P", 503, "", retryAfter = "2").exception)
        val plain = cloudStorageError("P", 503, "").exception
        assertIs<CloudStorageException>(plain)
        assertTrue(plain !is CloudRateLimitedException)
    }

    @Test
    fun authAndOtherStatusesKeepTheirClassification() {
        assertIs<CloudAuthException>(cloudStorageError("P", 403, "", retryAfter = "1").exception)
        assertIs<CloudAuthException>(cloudStorageError("P", 401, "").exception)
        val other = cloudStorageError("P", 500, "").exception
        assertTrue(other is CloudStorageException && other !is CloudRateLimitedException)
    }

    @Test
    fun a507IsAFullStorageAndIsNotRetried() = runTest {
        assertIs<CloudStorageFullException>(cloudStorageError("P", 507, "").exception)
        var calls = 0
        val result = withCloudCredential({ "tok" }, "P", noJitter) {
            calls++
            Result.Err(CloudStorageFullException("full"))
        }
        assertEquals(1, calls, "waiting does not free up space")
        assertIs<CloudStorageFullException>(assertIs<Result.Err>(result).exception)
    }

    @Test
    fun onlyTheDelaySecondsFormOfRetryAfterIsRead() {
        assertEquals(3_000L, retryAfterMillis(" 3 "))
        assertEquals(0L, retryAfterMillis("0"))
        assertNull(retryAfterMillis("Wed, 21 Oct 2026 07:28:00 GMT"))
        assertNull(retryAfterMillis("-1"))
        assertNull(retryAfterMillis(null))
    }

    @Test
    fun aRetryAfterTooLargeForMillisecondsSaturatesInsteadOfWrapping() {
        assertEquals(Long.MAX_VALUE, retryAfterMillis("9223372036854775807"))
        assertEquals(Long.MAX_VALUE, retryAfterMillis("9223372036854776"))
        assertEquals(9_223_372_036_854_775_000L, retryAfterMillis("9223372036854775"))
    }

    @Test
    fun anOversizedRetryAfterGivesUpAtOnceRatherThanRetryingImmediately() = runTest {
        var calls = 0
        val start = testScheduler.currentTime
        val result = withCloudCredential({ "tok" }, "P", noJitter) {
            calls++
            cloudStorageError("P", 429, "", retryAfter = "9223372036854775807")
        }
        assertEquals(1, calls)
        assertEquals(0L, testScheduler.currentTime - start)
        assertEquals(CloudStorageException::class, assertIs<Result.Err>(result).exception::class)
    }

    // ---- Retry ----

    @Test
    fun aRateLimitedOperationIsRunAgainAfterItsRetryAfter() = runTest {
        var calls = 0
        val start = testScheduler.currentTime
        val result = withCloudCredential({ "tok" }, "P", noJitter) {
            calls++
            if (calls == 1) limited(retryAfterMs = 2_000) else Result.Ok("done")
        }
        assertEquals(Result.Ok("done"), result)
        assertEquals(2, calls)
        assertEquals(2_000L, testScheduler.currentTime - start)
    }

    @Test
    fun withoutRetryAfterTheWaitDoublesFromTheBackoff() = runTest {
        val waits = mutableListOf<Long>()
        var last = testScheduler.currentTime
        var calls = 0
        withCloudCredential({ "tok" }, "P", noJitter) {
            waits += testScheduler.currentTime - last
            last = testScheduler.currentTime
            calls++
            if (calls <= 3) limited(retryAfterMs = null) else Result.Ok(Unit)
        }
        assertEquals(listOf(0L, CLOUD_RATE_LIMIT_BACKOFF_MS, CLOUD_RATE_LIMIT_BACKOFF_MS * 2, CLOUD_RATE_LIMIT_BACKOFF_MS * 4), waits)
    }

    @Test
    fun theJitterStaysWithinItsBound() = runTest {
        val start = testScheduler.currentTime
        var calls = 0
        withCloudCredential({ "tok" }, "P", Random(1)) {
            calls++
            if (calls == 1) limited(retryAfterMs = null) else Result.Ok(Unit)
        }
        val waited = testScheduler.currentTime - start
        assertTrue(waited in CLOUD_RATE_LIMIT_BACKOFF_MS..CLOUD_RATE_LIMIT_BACKOFF_MS + CLOUD_RATE_LIMIT_JITTER_MS, "waited $waited")
    }

    @Test
    fun itGivesUpAfterTheMaximumRetriesWithAPlainStorageError() = runTest {
        var calls = 0
        val result = withCloudCredential({ "tok" }, "P", noJitter) {
            calls++
            limited(retryAfterMs = 1_000)
        }
        assertEquals(CLOUD_RATE_LIMIT_MAX_RETRIES + 1, calls)
        val err = assertIs<Result.Err>(result)
        assertEquals(CloudStorageException::class, err.exception::class, "the rate-limit marker never leaves the storage layer")
    }

    @Test
    fun aRetryAfterLongerThanTheMaximumWaitIsNotWaitedOut() = runTest {
        var calls = 0
        val start = testScheduler.currentTime
        val result = withCloudCredential({ "tok" }, "P", noJitter) {
            calls++
            limited(retryAfterMs = CLOUD_RATE_LIMIT_MAX_WAIT_MS + 1)
        }
        assertEquals(1, calls)
        assertEquals(0L, testScheduler.currentTime - start)
        assertEquals(CloudStorageException::class, assertIs<Result.Err>(result).exception::class)
    }

    @Test
    fun otherFailuresAreNotRetried() = runTest {
        var calls = 0
        val result = withCloudCredential({ "tok" }, "P", noJitter) {
            calls++
            Result.Err(CloudStorageException("HTTP 500"))
        }
        assertEquals(1, calls)
        assertIs<Result.Err>(result)
    }

    @Test
    fun eachRetryAsksForTheCredentialAgain() = runTest {
        var supplied = 0
        val seen = mutableListOf<String>()
        withCloudCredential({ "tok${++supplied}" }, "P", noJitter) { token ->
            seen += token
            if (seen.size == 1) limited(retryAfterMs = 0) else Result.Ok(Unit)
        }
        assertEquals(listOf("tok1", "tok2"), seen)
    }

    @Test
    fun cancellingDuringTheWaitStopsTheRetry() = runTest {
        var calls = 0
        val job = launch {
            withCloudCredential({ "tok" }, "P", noJitter) {
                calls++
                limited(retryAfterMs = 10_000)
            }
        }
        runCurrent()
        advanceTimeBy(5_000)
        job.cancel()
        advanceTimeBy(60_000)
        assertTrue(job.isCancelled)
        assertEquals(1, calls, "no attempt after the cancellation")
    }
}
