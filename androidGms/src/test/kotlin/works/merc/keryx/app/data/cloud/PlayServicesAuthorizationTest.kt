package works.merc.keryx.app.data.cloud

import android.app.Activity
import com.google.android.gms.auth.api.identity.AuthorizationClient
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.tasks.OnCanceledListener
import com.google.android.gms.tasks.OnFailureListener
import com.google.android.gms.tasks.OnSuccessListener
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.runBlocking
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.GOOGLE_DRIVE_APPDATA_SCOPE
import works.merc.keryx.app.core.Result
import java.lang.reflect.Proxy
import java.util.concurrent.Executor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** [PlayServicesAuthorization] against a Play services client whose answers each test scripts. */
class PlayServicesAuthorizationTest {

    private sealed interface Outcome {
        data class Success(val value: Any?) : Outcome
        data class Failure(val exception: Exception) : Outcome
        data object Cancelled : Outcome
    }

    /** A finished task; it answers on the calling thread, since a host test has no main looper. */
    private class FinishedTask(private val outcome: Outcome) : Task<Any?>() {
        override fun addOnSuccessListener(listener: OnSuccessListener<in Any?>): Task<Any?> =
            apply { if (outcome is Outcome.Success) listener.onSuccess(outcome.value) }
        override fun addOnFailureListener(listener: OnFailureListener): Task<Any?> =
            apply { if (outcome is Outcome.Failure) listener.onFailure(outcome.exception) }
        override fun addOnCanceledListener(listener: OnCanceledListener): Task<Any?> =
            apply { if (outcome is Outcome.Cancelled) listener.onCanceled() }
        override fun addOnSuccessListener(executor: Executor, listener: OnSuccessListener<in Any?>) = addOnSuccessListener(listener)
        override fun addOnSuccessListener(activity: Activity, listener: OnSuccessListener<in Any?>) = addOnSuccessListener(listener)
        override fun addOnFailureListener(executor: Executor, listener: OnFailureListener) = addOnFailureListener(listener)
        override fun addOnFailureListener(activity: Activity, listener: OnFailureListener) = addOnFailureListener(listener)
        override fun getException(): Exception? = (outcome as? Outcome.Failure)?.exception
        override fun getResult(): Any? = (outcome as Outcome.Success).value
        override fun <X : Throwable> getResult(exceptionType: Class<X>): Any? = getResult()
        override fun isCanceled(): Boolean = outcome is Outcome.Cancelled
        override fun isComplete(): Boolean = true
        override fun isSuccessful(): Boolean = outcome is Outcome.Success
    }

    private val calls = mutableListOf<String>()

    /** Answers each call from [authorize] / [clear] in turn, recording the calls in [calls]. */
    private fun authorization(authorize: List<Outcome> = emptyList(), clear: List<Outcome> = emptyList()): PlayServicesAuthorization {
        val answers = mapOf("authorize" to authorize.toMutableList(), "clearToken" to clear.toMutableList())
        return PlayServicesAuthorization {
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(AuthorizationClient::class.java)) { _, method, _ ->
                calls += method.name
                FinishedTask(answers.getValue(method.name).removeAt(0))
            } as AuthorizationClient
        }
    }

    private fun token(value: String) =
        Outcome.Success(AuthorizationResult(null, value, null, listOf(GOOGLE_DRIVE_APPDATA_SCOPE), null, null, null))

    /**
     * A task Play services cancels of its own accord is a failure of that call, not a cancellation of the
     * coroutine waiting for it: thrown as a `CancellationException`, it would cut a disconnect short after
     * the tokens were cleared and before the provider was deselected. The grant may be fine, so it must
     * not tell the user to reconnect either.
     */
    @Test
    fun aCancelledAuthorizationIsAFailureToRetryLater(): Unit = runBlocking {
        val result = authorization(authorize = listOf(Outcome.Cancelled)).accessToken()

        assertIs<Result.Err>(result)
        assertIs<CloudStorageException>(result.exception)
    }

    @Test
    fun aCancelledTokenClearIsReportedNotThrown(): Unit = runBlocking {
        assertIs<Result.Err>(authorization(clear = listOf(Outcome.Cancelled)).clearToken("ya29.token"))
    }

    @Test
    fun aFreshTokenIsIssuedAfterTheCachedOneIsDropped(): Unit = runBlocking {
        val authorization = authorization(authorize = listOf(token("cached"), token("new")), clear = listOf(Outcome.Success(null)))

        assertEquals(Result.Ok("new"), authorization.freshAccessToken())
        assertEquals(listOf("authorize", "clearToken", "authorize"), calls)
    }

    /** The next answer could be the same cached token, dead since the grant was withdrawn: it is not asked for. */
    @Test
    fun aCachedTokenThatCannotBeDroppedFailsTheConnect(): Unit = runBlocking {
        for (failure in listOf(Outcome.Cancelled, Outcome.Failure(IllegalStateException("clear failed")))) {
            calls.clear()
            val authorization = authorization(authorize = listOf(token("cached"), token("cached")), clear = listOf(failure))

            assertIs<Result.Err>(authorization.freshAccessToken())
            assertEquals(listOf("authorize", "clearToken"), calls)
        }
    }

    /** With the first answer missing, what is cached is unknown, so a second answer proves nothing. */
    @Test
    fun aFailedFirstAuthorizationFailsTheConnect(): Unit = runBlocking {
        val authorization = authorization(authorize = listOf(Outcome.Cancelled, token("cached")))

        assertIs<Result.Err>(authorization.freshAccessToken())
        assertEquals(listOf("authorize"), calls)
    }
}
