package works.merc.keryx.app.presentation.startup

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import works.merc.keryx.app.core.ArticleFilter
import works.merc.keryx.app.data.local.DatabaseTooNewException
import works.merc.keryx.app.presentation.home.HomeLaunch
import works.merc.keryx.app.testThreadDispatcher
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val MAIN_THREAD = "startup-test-main"
private const val WORK_THREAD = "startup-test-work"
private const val TIMEOUT_MS = 10_000L

/** [AppStartup] with real threads: which thread each step runs on is half of what it promises. */
class AppStartupTest {
    private val main = testThreadDispatcher(MAIN_THREAD)
    private val work = testThreadDispatcher(WORK_THREAD)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Each step that ran, as `step@thread`, in order. */
    private val steps = CopyOnWriteArrayList<String>()

    @AfterTest
    fun tearDown() {
        scope.cancel()
        main.close()
        work.close()
    }

    private fun record(step: String) {
        steps += "$step@${Thread.currentThread().name.substringBefore(" @")}"
    }

    private val launch = HomeLaunch(
        ArticleFilter.All, filterReproduced = false, filterValidated = true, article = null, unreadOnly = false,
    )

    private fun startup(
        open: () -> Unit = {},
        prepareUi: () -> Unit = {},
        read: suspend () -> HomeLaunch = { launch },
        create: (HomeLaunch) -> Unit = {},
    ) = AppStartup(
        scope = scope,
        openDatabase = { record("open"); open() },
        prepareUi = { record("ui"); prepareUi() },
        readHomeLaunch = { record("read"); read() },
        createHome = { record("create"); create(it) },
        dispatcher = work,
        mainDispatcher = main,
    )

    private fun test(body: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(TIMEOUT_MS, body) }

    private suspend inline fun <reified T : StartupState> AppStartup.await(): T = state.first { it is T } as T

    @Test
    fun everyDatabaseStepRunsOffTheMainThreadAndOnlyHomeIsBuiltOnIt() = test {
        val startup = startup()

        // Asked for from the main thread, as an Activity does.
        withContext(main) { startup.prepareHome() }
        startup.await<StartupState.HomeReady>()

        assertEquals(
            listOf("open@$WORK_THREAD", "ui@$WORK_THREAD", "read@$WORK_THREAD", "create@$MAIN_THREAD"),
            steps.toList(),
        )
    }

    @Test
    fun nothingIsPreparedWhileTheDatabaseIsStillOpening() = test {
        val opening = CountDownLatch(1)
        val mayOpen = CountDownLatch(1)
        val startup = startup(open = {
            opening.countDown()
            check(mayOpen.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        })

        startup.prepareHome()
        check(opening.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))

        // The main thread is free meanwhile, and nothing was built.
        withContext(main) { assertEquals(StartupState.Opening, startup.state.value) }
        assertEquals(listOf("open@$WORK_THREAD"), steps.toList())

        mayOpen.countDown()
        startup.await<StartupState.HomeReady>()
    }

    @Test
    fun requestsMadeTogetherRunEachStepOnce() = test {
        val mayOpen = CountDownLatch(1)
        val startup = startup(open = { check(mayOpen.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) })

        // The process start, and two Activities (a rotation) both waiting for the same open.
        startup.openDatabase()
        repeat(2) { startup.prepareUi() }
        repeat(2) { startup.prepareHome() }
        mayOpen.countDown()
        startup.await<StartupState.HomeReady>()
        startup.prepareHome()
        withContext(work) {} // whatever the last request queued has run

        assertEquals(listOf("open", "ui", "read", "create"), steps.map { it.substringBefore('@') })
    }

    /** A process started for a background job opens the database, but restores nothing a later UI would find stale. */
    @Test
    fun openingTheDatabaseAlonePreparesNoUi() = test {
        val startup = startup()

        startup.openDatabase()
        startup.awaitDatabase()

        assertEquals(StartupState.Opening, startup.state.value)
        assertEquals(listOf("open@$WORK_THREAD"), steps.toList())
    }

    @Test
    fun cancellingAWaiterDoesNotStopTheStartup() = test {
        val opening = CountDownLatch(1)
        val mayOpen = CountDownLatch(1)
        val startup = startup(open = {
            opening.countDown()
            check(mayOpen.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        })
        val waiter = scope.launch(start = CoroutineStart.UNDISPATCHED) { startup.prepareHomeAndAwait() }
        check(opening.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))

        waiter.cancelAndJoin()
        mayOpen.countDown()

        startup.await<StartupState.HomeReady>()
    }

    @Test
    fun aFailedOpenIsReportedAndRetryContinuesToWhatWasAskedFor() = test {
        var failure: Throwable? = IllegalStateException("cannot open")
        val startup = startup(open = { failure?.let { throw it } })
        val databaseWaiter = scope.launch { startup.awaitDatabase() }

        startup.prepareHome()
        assertEquals(StartupFailureKind.OTHER, startup.await<StartupState.Failed>().kind)
        // Asking again, as a recreated Activity does, is not a retry.
        startup.prepareHome()
        withContext(work) {}
        assertEquals(1, steps.size)
        assertTrue(databaseWaiter.isActive, "work that needs the database keeps waiting across the failure")

        failure = null
        startup.retry()
        startup.await<StartupState.HomeReady>()
        databaseWaiter.join()

        assertEquals(listOf("open", "open", "ui", "read", "create"), steps.map { it.substringBefore('@') })
    }

    @Test
    fun aFailureWhileReadingTheSavedStateIsRetriedWithoutOpeningAgain() = test {
        var fail = true
        val startup = startup(read = { if (fail) error("read failed") else launch })

        startup.prepareHome()
        startup.await<StartupState.Failed>()
        fail = false
        // Pressed twice: the second finds nothing left to retry.
        startup.retry()
        startup.retry()
        startup.await<StartupState.HomeReady>()
        withContext(work) {}

        assertEquals(listOf("open", "ui", "read", "read", "create"), steps.map { it.substringBefore('@') })
    }

    /** An open a background wake-up failed at does not greet the user hours later: the UI's request tries it again. */
    @Test
    fun aHigherRequestTriesAnEarlierFailureAgain() = test {
        var fail = true
        val startup = startup(open = { if (fail) error("disk full then") })
        startup.openDatabase()
        startup.await<StartupState.Failed>()

        fail = false
        startup.prepareUi()

        startup.await<StartupState.UiReady>()
    }

    /** A background job's open releases what waits for the database, even after the UI's open failed. */
    @Test
    fun aJobOpeningTheDatabaseTriesAFailedOpenAgainAndReleasesItsWaiters() = test {
        var fail = true
        val startup = startup(open = { if (fail) error("cannot open") })
        val databaseWaiter = scope.launch { startup.awaitDatabase() }
        startup.openDatabase()
        startup.await<StartupState.Failed>()

        fail = false
        startup.openDatabaseAndAwait()

        databaseWaiter.join()
        assertEquals(listOf("open", "open"), steps.map { it.substringBefore('@') })
    }

    @Test
    fun aJobOpeningAnOpenDatabaseOpensNothingAgain() = test {
        val startup = startup()
        startup.prepareUi()
        startup.await<StartupState.UiReady>()

        startup.openDatabaseAndAwait()

        assertEquals(listOf("open", "ui"), steps.map { it.substringBefore('@') })
    }

    @Test
    fun aJobOpeningTheDatabaseThrowsTheCause() = test {
        val startup = startup(open = { throw IllegalArgumentException("broken") })

        assertEquals("broken", assertFailsWith<IllegalArgumentException> { startup.openDatabaseAndAwait() }.message)
        assertIs<StartupState.Failed>(startup.state.value)
    }

    /**
     * Home's preparation runs under the same lock, but a job that needs only the database does not wait
     * for it: the read is held until after the job has returned, so a job that waited would time out.
     */
    @Test
    fun aJobOpeningTheDatabaseDoesNotWaitForHomesPreparation() = test {
        val reading = CountDownLatch(1)
        val mayRead = CountDownLatch(1)
        val startup = startup(read = {
            reading.countDown()
            check(mayRead.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
            launch
        })
        startup.prepareHome()
        check(reading.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))

        startup.openDatabaseAndAwait()

        mayRead.countDown()
        startup.await<StartupState.HomeReady>()
    }

    /** Retrying a failed open with Home asked for returns once the database is open, before Home is prepared. */
    @Test
    fun aJobRetryingAFailedOpenReturnsBeforeHomeIsPrepared() = test {
        var fail = true
        val mayRead = CountDownLatch(1)
        val startup = startup(
            open = { if (fail) error("cannot open") },
            read = {
                check(mayRead.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
                launch
            },
        )
        startup.prepareHome()
        startup.await<StartupState.Failed>()

        fail = false
        startup.openDatabaseAndAwait()

        assertTrue(startup.state.value !is StartupState.HomeReady)
        mayRead.countDown()
        startup.await<StartupState.HomeReady>()
    }

    /** The job's own cancellation (WorkManager stopping it) does not stop the open halfway. */
    @Test
    fun cancellingAJobOpeningTheDatabaseDoesNotStopTheOpen() = test {
        val opening = CountDownLatch(1)
        val mayOpen = CountDownLatch(1)
        val startup = startup(open = {
            opening.countDown()
            check(mayOpen.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        })
        val job = scope.launch { startup.openDatabaseAndAwait() }
        check(opening.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))

        job.cancelAndJoin()
        mayOpen.countDown()

        startup.awaitDatabase()
    }

    @Test
    fun aDatabaseFromANewerBuildCannotBeRetried() = test {
        val cause = DatabaseTooNewException(databaseVersion = 99, supportedVersion = 3)
        val startup = startup(open = { throw IllegalStateException("wrapped", cause) })

        startup.prepareUi()
        val failed = assertIs<StartupState.Failed>(startup.await<StartupState.Failed>())

        assertEquals(StartupFailureKind.DATABASE_TOO_NEW, failed.kind)
        assertEquals(false, failed.kind.canRetry)
    }

    @Test
    fun prepareHomeAndAwaitThrowsTheCause() = test {
        val startup = startup(create = { throw IllegalArgumentException("broken") })

        // Compared by type and text: coroutines rethrow a copy, to add the waiter's stack trace.
        assertEquals("broken", assertFailsWith<IllegalArgumentException> { startup.prepareHomeAndAwait() }.message)
    }

    @Test
    fun onlyHomeWaitsForItsSavedState() {
        assertTrue(StartupState.Opening.isPending(needsHome = false))
        assertEquals(false, StartupState.UiReady.isPending(needsHome = false))
        assertTrue(StartupState.UiReady.isPending(needsHome = true))
        assertEquals(false, StartupState.HomeReady.isPending(needsHome = true))
        val failed = StartupState.Failed(StartupFailureKind.OTHER, IllegalStateException())
        assertEquals(false, failed.isPending(needsHome = true))
    }
}
