package works.merc.keryx.app.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.core.Koin
import org.koin.mp.KoinPlatform
import works.merc.keryx.app.App
import works.merc.keryx.app.dispatchOAuthCallbackIfPresent
import works.merc.keryx.app.domain.AppForeground
import works.merc.keryx.app.domain.SyncRepository
import works.merc.keryx.app.handleAddFeedLinkIfPresent
import works.merc.keryx.app.handleOpmlOpenIfPresent
import works.merc.keryx.app.platform.AndroidAuthorizationHost
import works.merc.keryx.app.platform.AndroidFilePickerHost
import works.merc.keryx.app.platform.ExternalAppLaunch
import works.merc.keryx.app.presentation.home.IncomingLinkRoute
import works.merc.keryx.app.presentation.startup.STARTUP_INDICATOR_DELAY_MS
import works.merc.keryx.app.runAndroidStartupTasks

/**
 * Android's single [ComponentActivity], equivalent to desktop's `Window { App() }` in `main.kt`.
 * All app-process-wide setup (Koin, the image loader, FTS backfill) already ran in
 * [KeryxApplication.onCreate] before this activity is ever created.
 */
class MainActivity : ComponentActivity() {
    // Registered as instance properties (evaluated at construction, before onCreate) rather than
    // inside onCreate itself — ActivityResultLauncher registration must happen before the Activity
    // reaches STARTED, and a property initializer is the standard way to guarantee that.
    private val openDocumentLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        AndroidFilePickerHost.onOpenResult(uri)
    }

    // The wildcard MIME type is deliberate, confirmed necessary on-device: CreateDocument's
    // underlying storage provider appends the extension it derives from the given MIME type
    // whenever the suggested name's own extension doesn't already match one registered for that
    // MIME — and `.opml` isn't registered against any standard MIME type (text/xml included), so
    // "keryx.opml" saved as "text/xml" came back "keryx.opml.xml" on a real device. "*/*" has no
    // derivable extension, so the provider leaves the suggested name (and its .opml extension)
    // alone.
    private val createDocumentLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        AndroidFilePickerHost.onCreateResult(uri)
    }

    // Google Drive's consent screen (Play services' AuthorizationClient answers with a
    // PendingIntent when the scope has not been granted yet). Registered here for the same reason
    // as the two launchers above, and handed to the same kind of process-wide host — see
    // AndroidAuthorizationHost's KDoc.
    private val authorizationLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            AndroidAuthorizationHost.onResult(result)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Defaults (bar icons following the OS dark mode) only until the first composition:
        // the Android ProvidePlatformInteraction then re-applies it keyed on the in-app theme
        // (ui/theme/SystemBarAppearance.android.kt).
        enableEdgeToEdge()
        val firstDraw = FirstDrawHold(findViewById(android.R.id.content), STARTUP_INDICATOR_DELAY_MS)
        setContent {
            App(onContentShown = firstDraw::release)
        }

        AndroidFilePickerHost.attach(openDocumentLauncher, createDocumentLauncher)
        AndroidAuthorizationHost.attach(authorizationLauncher)

        val koin = KoinPlatform.getKoin()
        dispatchIncomingViewIntent(koin)

        // See runAndroidStartupTasks's own KDoc for why this runs from the Activity rather than
        // Application.onCreate (which also runs when WorkManager wakes the process for
        // FeedRefreshWorker) — and why it's safe to call again on every onCreate (rotation), since
        // the function guards itself to once per process.
        koin.get<CoroutineScope>().launch { runAndroidStartupTasks(koin) }
    }

    /**
     * Back in front: a launch the app made itself (a browser tab) is over, and one that never took
     * the app out of the foreground must not swallow a later real exit. Also reported as the app's
     * "in front" state ([AppForeground]), which holds back an automatic refresh's new-article
     * notification.
     */
    override fun onResume() {
        super.onResume()
        ExternalAppLaunch.clear()
        KoinPlatform.getKoin().get<AppForeground>().set(true)
    }

    /** No longer in front ([AppForeground]): an automatic refresh's new-article notification is posted again. */
    override fun onPause() {
        super.onPause()
        KoinPlatform.getKoin().get<AppForeground>().set(false)
    }

    /**
     * Leaving the app is when deferred reading-state changes (marked read / starred, which wait out a
     * long debounce window) should reach other devices — unless the app left only to open a link in
     * the browser (see `SyncRepository.flushOnLeavingForeground`). Launched on the process-wide scope
     * rather than `lifecycleScope`, which an Activity finishing right after this would cancel. A
     * configuration change is not leaving the app.
     */
    override fun onStop() {
        super.onStop()
        if (isChangingConfigurations) return
        val koin = KoinPlatform.getKoin()
        koin.get<CoroutineScope>().launch { koin.get<SyncRepository>().flushOnLeavingForeground() }
    }

    override fun onDestroy() {
        // A configuration change (rotation, etc.) destroys and recreates this Activity around an
        // in-flight SAF picker that is still running independently — see AndroidFilePickerHost's
        // own KDoc for why a still-pending request must survive that, not just permanent finish.
        AndroidFilePickerHost.detach(retainPending = isChangingConfigurations)
        AndroidAuthorizationHost.detach(retainPending = isChangingConfigurations)
        super.onDestroy()
    }

    /**
     * `singleTask` (see `AndroidManifest.xml`) means a `keryx://` OAuth redirect, an `.opml`
     * "open with Keryx" or a link shared to Keryx reaches an already-running instance here rather than via a fresh
     * [onCreate].
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        dispatchIncomingViewIntent(KoinPlatform.getKoin())
    }

    /**
     * Forwards this Activity's current intent to [handleAddFeedLinkIfPresent] (the `ACTION_SEND` share
     * filter and the `feed:` / `feeds:` `ACTION_VIEW` filter), clearing the shared text and action or the
     * link it took; anything else goes to [dispatchOAuthCallbackIfPresent] and [handleOpmlOpenIfPresent]
     * (the other `ACTION_VIEW` cases `AndroidManifest.xml` declares intent-filters for), and the intent's
     * data is cleared if one claimed it. The clear matters
     * because a screen rotation recreates the Activity with the *same* [getIntent] object (no new
     * [onNewIntent] call) — without clearing the data, a rotation right after handling one of
     * these would resubmit it. For the OAuth case that's harmless but pointless (nothing is still
     * listening for that `state` by then); for the OPML case it would re-import the same file and
     * duplicate real data, so this clearing is required rather than just a courtesy. For a shared
     * link or a feed: link it would reopen the Add feed dialog over whatever the user had moved on to.
     */
    private fun dispatchIncomingViewIntent(koin: Koin) {
        val current = intent ?: return
        when (handleAddFeedLinkIfPresent(koin, current)) {
            IncomingLinkRoute.SHARE, IncomingLinkRoute.REPLAYED_SHARE -> {
                current.action = null
                current.removeExtra(Intent.EXTRA_TEXT)
            }
            IncomingLinkRoute.FEED_LINK, IncomingLinkRoute.REPLAYED_FEED_LINK -> current.data = null
            IncomingLinkRoute.OTHER -> {
                val handled = dispatchOAuthCallbackIfPresent(koin, current.data?.toString()) ||
                    handleOpmlOpenIfPresent(koin, current)
                if (handled) current.data = null
            }
        }
    }
}
