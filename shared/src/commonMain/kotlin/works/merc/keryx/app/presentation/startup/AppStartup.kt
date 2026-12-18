package works.merc.keryx.app.presentation.startup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import works.merc.keryx.app.core.Log
import works.merc.keryx.app.presentation.home.HomeLaunch

private const val TAG = "AppStartup"

/**
 * How long the startup may take before either UI shows that it is waiting: a wait shorter than this
 * shows nothing (on Android the system's launch screen stays up meanwhile), so an ordinary start
 * never flashes an indicator.
 */
const val STARTUP_INDICATOR_DELAY_MS = 500L

/** How far [AppStartup] has come. */
sealed interface StartupState {
    /** The database is still being opened (and migrated): nothing that reads it may be built yet. */
    data object Opening : StartupState

    /** Everything but Home can be shown. */
    data object UiReady : StartupState

    /** `HomeViewModel` exists too, with the previous session's state restored. */
    data object HomeReady : StartupState

    /** A step failed with [cause]; [AppStartup.retry] tries it again. */
    data class Failed(val kind: StartupFailureKind, val cause: Throwable) : StartupState
}

/**
 * Whether the first screen has to wait: for Home when [needsHome], for the database alone otherwise.
 * A failure waits for nothing — it has a screen of its own.
 */
fun StartupState.isPending(needsHome: Boolean): Boolean = when (this) {
    StartupState.Opening -> true
    StartupState.UiReady -> needsHome
    StartupState.HomeReady, is StartupState.Failed -> false
}

/**
 * Opens the database and prepares what the UI is built from, off the UI thread, for the Compose app.
 * The UI composes nothing that reads the database until [state] allows it, so neither the open (and
 * the schema migration with it) nor a read made while building the UI's state holders ever runs on —
 * or makes it wait for — the UI thread.
 *
 * Each step runs once, in order, under one lock, on the app-wide [scope]: a caller that goes away (an
 * Activity recreated by a rotation) cancels nothing, and its successor sees the same [state]. Work
 * with no UI that uses the database (a `WorkManager` job) opens it through [openDatabaseAndAwait], so
 * an open it achieves counts here too.
 *
 * @param openDatabase Opens the database, creating or migrating it. Runs on [dispatcher].
 * @param prepareUi Builds the state holders outside Home that read the database. Runs on [dispatcher].
 * @param readHomeLaunch Reads what Home restores. Runs on [dispatcher].
 * @param createHome Builds `HomeViewModel` from it, on [mainDispatcher]: its construction starts
 *   coroutines there that touch properties initialized later, so it must not overlap them. Run right
 *   after [readHomeLaunch], so what was read is never kept until some later screen asks for it.
 */
class AppStartup(
    private val scope: CoroutineScope,
    private val openDatabase: () -> Unit,
    private val prepareUi: () -> Unit,
    private val readHomeLaunch: suspend () -> HomeLaunch,
    private val createHome: (HomeLaunch) -> Unit,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
) {
    private enum class Stage { NONE, DATABASE, UI, HOME }

    private val _state = MutableStateFlow<StartupState>(StartupState.Opening)
    val state: StateFlow<StartupState> = _state.asStateFlow()

    private val databaseOpen = MutableStateFlow(false)

    // Both guarded by [lock].
    private val lock = Mutex()
    private var requested = Stage.NONE
    private var done = Stage.NONE

    /** Starts opening the database, for a process that may never show a UI. */
    fun openDatabase() = request(Stage.DATABASE)

    /** Prepares everything but Home. */
    fun prepareUi() = request(Stage.UI)

    /** Prepares Home, and everything before it. */
    fun prepareHome() = request(Stage.HOME)

    /** Tries the failed step again, and then whatever had been asked for after it. Does nothing unless [StartupState.Failed]. */
    fun retry() {
        scope.launch(dispatcher) {
            lock.withLock { if (_state.value is StartupState.Failed) advance() }
        }
    }

    /** Suspends until the database is open — across a failure and its [retry]. */
    suspend fun awaitDatabase() {
        databaseOpen.first { it }
    }

    /**
     * Opens the database for work that uses it with no UI of its own (a `WorkManager` job), and waits for
     * it, so that work releases [awaitDatabase]'s waiters too rather than only the UI's request can. A
     * database step that failed earlier is tried again, as [retry] would — and with it whatever the UI
     * had asked for after it. Runs on [scope], so a caller that goes away does not stop the open halfway.
     *
     * Returns as soon as the database is open, without waiting for the later steps that run under the
     * same lock (a UI's Home preparation, say): this caller needs only the database. Throws the cause if
     * the database could not be opened.
     */
    suspend fun openDatabaseAndAwait() {
        if (databaseOpen.value) return
        val attempt = scope.async(dispatcher) {
            lock.withLock {
                if (requested < Stage.DATABASE) requested = Stage.DATABASE
                if (done < Stage.DATABASE) advance()
            }
        }
        coroutineScope {
            val opened = async { databaseOpen.first { it } }
            select {
                attempt.onAwait {}
                opened.onAwait {}
            }
            opened.cancel()
        }
        if (!databaseOpen.value) {
            throw (_state.value as? StartupState.Failed)?.cause ?: IllegalStateException("The database did not open")
        }
    }

    /** [prepareHome], then waits for it. Throws the cause if it fails. */
    suspend fun prepareHomeAndAwait() {
        prepareHome()
        val settled = state.first { it is StartupState.HomeReady || it is StartupState.Failed }
        if (settled is StartupState.Failed) throw settled.cause
    }

    private fun request(stage: Stage) {
        scope.launch(dispatcher) {
            lock.withLock {
                // Already asked for: done, or failed and waiting for [retry]. A higher stage is a new
                // need, so it also gets its own attempt at a step that failed before (a background
                // wake-up's open that found the disk full hours ago).
                if (stage <= requested) return@withLock
                requested = stage
                advance()
            }
        }
    }

    /** Runs every step up to [requested] that is not [done] yet. Holds [lock]. */
    private suspend fun advance() {
        if (_state.value is StartupState.Failed) {
            _state.value = if (done >= Stage.UI) StartupState.UiReady else StartupState.Opening
        }
        try {
            while (done < requested) {
                val next = Stage.entries[done.ordinal + 1]
                run(next)
                done = next
                when (next) {
                    Stage.NONE -> Unit
                    Stage.DATABASE -> databaseOpen.value = true
                    Stage.UI -> _state.value = StartupState.UiReady
                    Stage.HOME -> _state.value = StartupState.HomeReady
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val kind = startupFailureKind(e)
            Log.error(TAG, "Startup failed after stage $done (kind=$kind)", e)
            _state.value = StartupState.Failed(kind, e)
        }
    }

    private suspend fun run(stage: Stage) {
        when (stage) {
            Stage.NONE -> Unit
            Stage.DATABASE -> openDatabase.invoke()
            Stage.UI -> prepareUi.invoke()
            Stage.HOME -> {
                val launch = readHomeLaunch()
                withContext(mainDispatcher) { createHome(launch) }
            }
        }
    }
}
