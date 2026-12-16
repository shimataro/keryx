package works.merc.keryx.app.data.cloud

import android.app.Activity
import com.google.android.gms.auth.api.identity.AuthorizationClient
import com.google.android.gms.tasks.OnCanceledListener
import com.google.android.gms.tasks.OnFailureListener
import com.google.android.gms.tasks.OnSuccessListener
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.runBlocking
import works.merc.keryx.app.core.CloudStorageException
import works.merc.keryx.app.core.Result
import java.lang.reflect.Proxy
import java.util.concurrent.Executor
import kotlin.test.Test
import kotlin.test.assertIs

/**
 * A task Play services cancels of its own accord is a failure of that call, not a cancellation of the
 * coroutine waiting for it: thrown as a `CancellationException`, it would cut a disconnect short after
 * the tokens were cleared and before the provider was deselected.
 */
class PlayServicesTaskCancellationTest {

    /** A task already cancelled; it answers on the calling thread, since a host test has no main looper. */
    private class CancelledTask<T> : Task<T>() {
        override fun addOnCanceledListener(listener: OnCanceledListener): Task<T> = apply { listener.onCanceled() }
        override fun addOnSuccessListener(listener: OnSuccessListener<in T>): Task<T> = this
        override fun addOnSuccessListener(executor: Executor, listener: OnSuccessListener<in T>): Task<T> = this
        override fun addOnSuccessListener(activity: Activity, listener: OnSuccessListener<in T>): Task<T> = this
        override fun addOnFailureListener(listener: OnFailureListener): Task<T> = this
        override fun addOnFailureListener(executor: Executor, listener: OnFailureListener): Task<T> = this
        override fun addOnFailureListener(activity: Activity, listener: OnFailureListener): Task<T> = this
        override fun getException(): Exception? = null
        override fun getResult(): T = error("cancelled")
        override fun <X : Throwable> getResult(exceptionType: Class<X>): T = error("cancelled")
        override fun isCanceled(): Boolean = true
        override fun isComplete(): Boolean = true
        override fun isSuccessful(): Boolean = false
    }

    /** Every call on this client returns a [CancelledTask]. */
    private val authorization = PlayServicesAuthorization {
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(AuthorizationClient::class.java)) { _, _, _ ->
            CancelledTask<Any>()
        } as AuthorizationClient
    }

    /** The grant may be fine, so this must not tell the user to reconnect. */
    @Test
    fun aCancelledAuthorizationIsAFailureToRetryLater(): Unit = runBlocking {
        val result = authorization.accessToken(allowUserInteraction = false)

        assertIs<Result.Err>(result)
        assertIs<CloudStorageException>(result.exception)
    }

    @Test
    fun aCancelledTokenClearIsReportedNotThrown(): Unit = runBlocking {
        assertIs<Result.Err>(authorization.clearToken("ya29.token"))
    }
}
