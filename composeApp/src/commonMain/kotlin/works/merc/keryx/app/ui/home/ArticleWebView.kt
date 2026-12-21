package works.merc.keryx.app.ui.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.clearAndSetSemantics
import io.github.kdroidfilter.webview.request.RequestInterceptor
import io.github.kdroidfilter.webview.request.WebRequest
import io.github.kdroidfilter.webview.request.WebRequestInterceptResult
import io.github.kdroidfilter.webview.web.LoadingState
import io.github.kdroidfilter.webview.web.NativeWebView
import io.github.kdroidfilter.webview.web.WebContent
import io.github.kdroidfilter.webview.web.WebView
import io.github.kdroidfilter.webview.web.WebViewFactoryParam
import io.github.kdroidfilter.webview.web.WebViewNavigator
import io.github.kdroidfilter.webview.web.WebViewState
import io.github.kdroidfilter.webview.web.rememberWebViewNavigator
import works.merc.keryx.app.platform.AppDirs
import works.merc.keryx.app.platform.BrowserOpener
import works.merc.keryx.app.platform.isNativeWebViewScreenReaderActive
import works.merc.keryx.app.platform.NativeWebViewScrollListener
import works.merc.keryx.app.platform.isNativeWebViewSupported
import works.merc.keryx.app.platform.isReaderWebViewReady
import works.merc.keryx.app.platform.nativeWebViewContentHeight
import works.merc.keryx.app.platform.observeNativeWebViewScroll
import works.merc.keryx.app.platform.readerWebViewFactory
import works.merc.keryx.app.platform.scrollNativeWebViewTo
import works.merc.keryx.app.platform.setNativeWebViewImportantForAccessibility
import works.merc.keryx.app.platform.setNativeWebViewScrollbarColor
import works.merc.keryx.app.platform.setNativeWebViewVisible
import works.merc.keryx.app.presentation.home.isHttpOrHttpsUrl
import works.merc.keryx.app.ui.article.ArticleContentView
import works.merc.keryx.app.presentation.article.ReaderDocumentLoad
import works.merc.keryx.app.presentation.article.READER_PAINTED_ATTRIBUTE
import works.merc.keryx.app.presentation.article.ReaderHeaderBeforeBody
import works.merc.keryx.app.presentation.article.ReaderLoadingIndicator
import works.merc.keryx.app.presentation.article.ReaderScrollRestoration
import works.merc.keryx.app.presentation.article.extractLinks
import works.merc.keryx.app.presentation.article.wrapArticleHtml
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Displays [document] in a native web view — see the other overload. */
@Composable
internal fun ArticleWebView(document: ReaderDocument, active: Boolean) {
    ArticleWebView(
        html = document.html,
        body = document.body,
        articleUrl = document.articleUrl,
        active = active,
        articleId = document.articleId,
        headerHtml = document.headerHtml,
        bodyPending = document.bodyPending,
    )
}

/**
 * Displays a prebuilt HTML [html] document in a native web view.
 *
 * [html] is the complete, already-themed document to render (built by
 * [works.merc.keryx.app.ui.article.wrapArticleHtml] or one of its sibling builders); this
 * composable only owns the native WebView lifecycle. [body] is the raw article body HTML (not
 * the wrapped document) used to decide which link clicks should escape to the system browser.
 * [active] is whether this is the page actually on screen; an inactive page (one the reader's
 * pager is holding ready either side of it) is refused every navigation it attempts.
 *
 * [articleUrl] is the article's own URL — the same value [html]'s `<base href>` was built from,
 * if any — and does double duty: resolving [body]'s relative `<a href>` values to the same
 * absolute form the WebView itself will navigate to, and (since the rendered title is itself a
 * link to this same URL) being added to the known-outbound-link set alongside those resolved
 * body links.
 *
 * [articleId] is the article [html] shows (`null` for none), and [headerHtml] that article's header
 * alone, given only when [html] has a body: switching to another article loads [headerHtml] first and
 * [html] once it has painted (`ReaderHeaderBeforeBody`, `:shared`), so the title shows even while the
 * feed body holds the engine's first paint back.
 *
 * [bodyPending] is whether [html] is a header shown while its article's body is still on its way
 * ([ReaderDocument.bodyPending]): the loading indicator then stays up after [html] has parsed, and the
 * body's own document takes over its start time (`ReaderLoadingIndicator`, `:shared`).
 */
@Composable
internal fun ArticleWebView(
    html: String,
    body: String,
    articleUrl: String?,
    active: Boolean,
    articleId: String? = null,
    headerHtml: String? = null,
    bodyPending: Boolean = false,
) {
    // Some platform/architecture pairs have no native web view binary at all, and letting the
    // library's UnsatisfiedLinkError escape composition freezes the window (see
    // isNativeWebViewSupported). Draw the article with Compose there instead. The value cannot
    // change while the app runs, so returning early never reshapes an existing composition.
    if (!isNativeWebViewSupported()) {
        ArticleContentView(html = html, modifier = Modifier.fillMaxSize(), active = active)
        return
    }

    // Only genuine outbound links from the article's own HTML are forwarded to the system
    // browser. A plain "any http(s) main-frame request" check would also catch SNS-embed
    // widgets' own internal requests (confirmed during the spike for the X/Twitter widget),
    // breaking the embed instead of letting it render in place.
    val knownLinks = remember { mutableStateOf(emptySet<String>()) }
    // Read inside the interceptor, which is remembered once and therefore cannot capture the
    // parameter directly.
    val isActive = rememberUpdatedState(active)
    LaunchedEffect(body, articleUrl) {
        val links = extractLinks(body, articleUrl.orEmpty())
        knownLinks.value = articleUrl?.takeIf { isHttpOrHttpsUrl(it) }?.let { links + it } ?: links
    }
    // The reading position, saved across the process being killed in the background (Android) so
    // the document comes back where the user left it — see ReaderScrollRestoration. Keyed by the
    // document's HTML rather than an article id, for the same reason as the load guard below. Held
    // outside the renderer key below, so a WebView rebuilt after its renderer died returns there too.
    val scrollRestoration = rememberSaveable(saver = ReaderScrollRestorationSaver) { ReaderScrollRestoration() }
    // Which article this view was last given, held outside the renderer key below like the scroll
    // position: a WebView rebuilt after its renderer died loads the same article's document again
    // directly, as a reload, not as a switch to another article.
    val headerBeforeBody = remember { ReaderHeaderBeforeBody() }
    // Android's WebView renderer process can die under a live app (the OS reclaiming memory, a
    // renderer crash). Its WebView is then unusable, so the whole native view — and everything bound
    // to it below — is rebuilt under a new key, reloading the document and returning to the reading
    // position (see readerWebViewFactory). Every reader WebView shares the one renderer, so each
    // carousel slot rebuilds its own.
    var rendererGeneration by remember { mutableIntStateOf(0) }
    val webViewFactory = remember {
        readerWebViewFactory(
            onRenderProcessGone = {
                scrollRestoration.reloadStarted()
                rendererGeneration++
            },
        )
    }
    key(rendererGeneration) {
        ReaderWebViewHost(
            html = html,
            articleId = articleId,
            headerHtml = headerHtml,
            bodyPending = bodyPending,
            active = active,
            isActive = isActive,
            knownLinks = knownLinks,
            scrollRestoration = scrollRestoration,
            headerBeforeBody = headerBeforeBody,
            webViewFactory = webViewFactory,
        )
    }
}

/**
 * One native WebView for [ArticleWebView], with everything bound to it — rebuilt as a whole when its
 * renderer dies (under [ArticleWebView]'s renderer key). [isActive] and [knownLinks] are read by the
 * request interceptor, remembered once per view; [scrollRestoration] and [headerBeforeBody] outlive
 * the view.
 */
@Composable
private fun ReaderWebViewHost(
    html: String,
    articleId: String?,
    headerHtml: String?,
    bodyPending: Boolean,
    active: Boolean,
    isActive: State<Boolean>,
    knownLinks: State<Set<String>>,
    scrollRestoration: ReaderScrollRestoration,
    headerBeforeBody: ReaderHeaderBeforeBody,
    webViewFactory: ((WebViewFactoryParam) -> NativeWebView)?,
) {
    val scope = rememberCoroutineScope()
    val interceptor = remember {
        object : RequestInterceptor {
            override fun onInterceptUrlRequest(request: WebRequest, navigator: WebViewNavigator): WebRequestInterceptResult {
                // A page the reader is only holding ready has no business navigating anywhere: the
                // library reports a script-driven `location.href` or a meta refresh through this
                // same callback as a real tap, so without this an article the user has never opened
                // could send them to an attacker-chosen page in their browser, or walk its own
                // off-screen WebView onto an arbitrary remote origin in the shared profile.
                if (!isActive.value) return WebRequestInterceptResult.Reject
                return if (request.url in knownLinks.value) {
                    BrowserOpener.open(request.url)
                    WebRequestInterceptResult.Reject
                } else {
                    WebRequestInterceptResult.Allow
                }
            }
        }
    }
    val navigator = rememberWebViewNavigator(scope, interceptor)
    val webViewState = remember { newReaderWebViewState() }

    // Without an explicit data directory, WebView2 tries to create its own data folder next to
    // the host executable, which fails with HRESULT(0x80070005) Access Denied when that
    // location isn't user-writable (e.g. java.exe under Program Files during `gradlew run`, or
    // a per-machine install under Program Files; see "Article Reader (native WebView)" in
    // docs/app-architecture.md). The failed creation
    // throws WebViewException, which extends Exception rather than RuntimeException, so the
    // library's own `catch (e: RuntimeException)` around the native call doesn't catch it; it
    // propagates uncaught and the library's creation retry timer never gets a chance to stop
    // itself, retrying indefinitely. Setting this is harmless on macOS/Linux, which already
    // resolve a writable default, so no OS branch is needed.
    remember(webViewState) {
        webViewState.webSettings.desktopWebSettings.dataDirectory = webViewDataDirectory(AppDirs.cacheDir())
    }

    // The app's push below is the only load of a document (see newReaderWebViewState): this (beta)
    // library's own HTML-data state doesn't reliably navigate past its initial "about:blank" on
    // desktop — confirmed during the spike — so the HTML is pushed through the navigator once the
    // WebView is ready (see isReaderWebViewReady and shouldLoadArticleHtml). Guarded on the rendered *document*
    // rather than an article id: this one WebView also renders the "no article selected"
    // placeholder and the "no content" notice, which have no article id, and comparing the HTML
    // also picks up a theme/font-scale change for an otherwise-unchanged article.
    val nativePanel = remember { mutableStateOf<NativeWebView?>(null) }
    // The pushed document is checked until it is on screen: a top-level navigation the previous
    // article's own script starts while it is loading drops the load, without the library reporting
    // anything — see ReaderDocumentLoad (`:shared`) and verifyReaderDocument.
    val documentLoad = remember { ReaderDocumentLoad() }
    // Every push — a header-only document pushed ahead of the article's own, or the document itself —
    // gets a generation of its own, so its checks and its marker belong to it alone.
    val pusher = remember {
        ReaderDocumentPusher(headerBeforeBody, scrollRestoration, documentLoad, load = { navigator.loadHtml(it) })
    }
    val pushGeneration = pusher.generation
    // The loading indicator's rule (`:shared`): the token of the document last pushed, and whether the
    // bar shows for it. Reported to the detail pane's toolbar only while this page is the one on screen.
    val loadingIndicator = remember { ReaderLoadingIndicator() }
    var loadingToken by remember { mutableLongStateOf(0L) }
    var loadingVisible by remember { mutableStateOf(false) }
    val loadingReport = LocalReaderLoadingReport.current
    val loadingOwner = remember { Any() }
    LaunchedEffect(loadingReport, active, loadingVisible) {
        if (active) loadingReport?.report(loadingOwner, loadingVisible) else loadingReport?.release(loadingOwner)
    }
    DisposableEffect(loadingReport) {
        onDispose { loadingReport?.release(loadingOwner) }
    }
    // Read by the push below, which is keyed on the document rather than on this.
    val currentBodyPending by rememberUpdatedState(bodyPending)
    // The narrow layout's carousel: whether the page on screen has pushed its document for the current
    // selection (null outside the carousel). A neighbour holds its own full document until then, so the
    // page on screen's requests start first (see ReaderOnScreenSettlement).
    val settlement = LocalReaderOnScreenSettlement.current
    val currentSettlement = rememberUpdatedState(settlement)
    val currentHtml by rememberUpdatedState(html)
    val viewReady = isReaderWebViewReady(webViewState.loadingState, viewCreated = webViewState.webView != null)
    LaunchedEffect(viewReady, webViewState.loadingState, html) {
        if (shouldLoadArticleHtml(viewReady, pusher.requestedHtml, html)) {
            // The indicator covers the document from here, through a header-only document pushed first;
            // a header that stood in for this same article's body hands over its start time.
            loadingToken = loadingIndicator.documentRequested(readerScrollNowMillis(), articleId, currentBodyPending)
            // A view out of sight (a carousel neighbour loaded ahead of a swipe) does not go through a
            // header stage: its header would never paint there (see readerShowsHeaderBeforeBody). It
            // still holds its document while the page on screen has not pushed its own.
            pusher.request(
                html, articleId, headerHtml,
                onScreen = isActive.value,
                holdUntilOnScreenSettled = settlement != null && !settlement.settled,
            )
        } else if (
            webViewState.loadingState is LoadingState.Finished && pusher.requestedHtml == html &&
            pusher.isDocument(pusher.generation)
        ) {
            // Only once the page on screen is that document: a header-only document pushed ahead of
            // it can report its own finish after the document was pushed.
            val shown = isReaderDocumentShown(readerDocumentMarker(pusher.generation)) { onResult ->
                navigator.evaluateJavaScript(READER_DOCUMENT_KEY_PROBE, onResult)
            }
            if (shown) nativePanel.value?.let { restoreReaderScroll(it, scrollRestoration) }
        }
    }
    LaunchedEffect(pushGeneration) {
        val generation = pushGeneration
        val pushed = pusher.document(generation) ?: return@LaunchedEffect
        val headerToken = pusher.headerToken(generation)
        val marker = readerDocumentMarker(generation)
        val token = loadingToken
        val gaveUp = verifyReaderDocument(
            marker = marker,
            documentLoad = documentLoad,
            probe = { onResult -> navigator.evaluateJavaScript(READER_DOCUMENT_KEY_PROBE, onResult) },
            reload = { navigator.loadHtml(markReaderDocument(pushed, marker)) },
            isCurrent = { pusher.generation == generation },
        )
        if (!gaveUp) return@LaunchedEffect
        val holdToken = pusher.holdToken(generation)
        if (headerToken != null) {
            // The header-only document never made it: the document itself must not wait for it.
            pusher.headerFinished(headerToken)
        } else if (holdToken != null) {
            // Nor for a held neighbour's header.
            pusher.release(holdToken)
        } else {
            // Nothing is loading any more: the bar must not stay up for a document the reader gave up on.
            loadingIndicator.documentAbandoned(token)
            loadingVisible = loadingIndicator.isVisible(readerScrollNowMillis())
        }
    }
    // The body the document on screen waits for is known not to come (its lookup failed, or found no
    // visible row) or is asked for again, with the document itself unchanged: the indicator is told,
    // and its visibility followed until it is due. Only for a document already pushed — one pushed
    // later reads the latest value itself — so whichever of this and the push above runs first when
    // both change, the indicator ends up the same.
    LaunchedEffect(bodyPending) {
        if (pusher.requestedHtml != html) return@LaunchedEffect
        loadingIndicator.bodyPendingChanged(loadingToken, bodyPending, readerScrollNowMillis())
        loadingVisible = loadingIndicator.isVisible(readerScrollNowMillis())
        val wait = loadingIndicator.millisUntilVisible(readerScrollNowMillis()) ?: return@LaunchedEffect
        delay(wait)
        loadingVisible = loadingIndicator.isVisible(readerScrollNowMillis())
    }
    // Follows the pushed document until it has parsed, for the loading indicator — or, for a
    // header-only document, until it has painted or [READER_HEADER_PAINT_TIMEOUT_MS] has passed, and
    // then pushes the document itself (the header never hides the bar). Keyed like the check above,
    // so a newer push cancels it; a late answer about an older document is refused by its marker and
    // by the indicator's (or the header stage's) token.
    LaunchedEffect(pushGeneration) {
        val generation = pushGeneration
        if (generation == 0) return@LaunchedEffect
        val headerToken = pusher.headerToken(generation)
        val holdToken = pusher.holdToken(generation)
        if (holdToken != null) {
            // A neighbour holding its document for the page on screen: released once that page has
            // pushed its own, once this page comes on screen, or at the timeout. Its header is not the
            // document either, so the indicator goes on waiting.
            awaitReaderNeighbourRelease(
                settled = { currentSettlement.value?.settled != false },
                isOnScreen = { isActive.value },
                indicator = loadingIndicator,
                nowMillis = ::readerScrollNowMillis,
                onVisibilityChanged = { loadingVisible = it },
                // Only while this hold is still the current one (the pusher checks the token).
                release = { pusher.release(holdToken) },
            )
        } else if (headerToken != null) {
            awaitReaderHeaderPaint(
                marker = readerDocumentMarker(generation),
                indicator = loadingIndicator,
                probe = { onResult -> navigator.evaluateJavaScript(READER_DOCUMENT_PAINT_PROBE, onResult) },
                nowMillis = ::readerScrollNowMillis,
                onVisibilityChanged = { loadingVisible = it },
            )
            // Only while this header's stage is still the current one (the pusher checks the token).
            pusher.headerFinished(headerToken)
        } else {
            trackReaderDocumentParse(
                token = loadingToken,
                marker = readerDocumentMarker(generation),
                indicator = loadingIndicator,
                probe = { onResult -> navigator.evaluateJavaScript(READER_DOCUMENT_STATE_PROBE, onResult) },
                nowMillis = ::readerScrollNowMillis,
                onVisibilityChanged = { loadingVisible = it },
            )
        }
    }
    // The page on screen tells the carousel once it has pushed its document for the current selection
    // (readerOnScreenSettled): its neighbours then push theirs. Keyed on the selection's settlement, so
    // a new selection starts over; never for a page out of sight.
    LaunchedEffect(settlement, active) {
        if (settlement == null || !active) return@LaunchedEffect
        snapshotFlow { readerOnScreenSettled(pusher.pushedDocument, currentHtml, currentBodyPending) }.first { it }
        settlement.settle()
    }

    // The native webview (a heavyweight AWT component wrapping a real OS-native browser
    // window, not a Compose-composited texture) briefly paints at its default (0,0) position
    // before Compose's SwingPanel interop applies the real layout bounds — a known Compose
    // Desktop interop limitation (JetBrains YouTrack CMP-5780), not specific to this app. Hide
    // the panel from the moment it's created and only reveal it once this composable's own
    // layout position is known, giving Compose's own bounds sync a frame to catch up first.
    // Revealed once, not on every article switch, since the panel is reused after creation.
    val hasPositioned = remember { mutableStateOf(false) }
    val revealed = remember { mutableStateOf(false) }
    LaunchedEffect(hasPositioned.value, nativePanel.value) {
        val panel = nativePanel.value
        if (hasPositioned.value && panel != null && !revealed.value) {
            withFrameNanos {}
            revealed.value = true
            setNativeWebViewVisible(panel, true)
        }
    }
    // A page the reader is only holding ready must not be reachable by a screen reader's linear
    // traversal — see setNativeWebViewImportantForAccessibility's own KDoc for why the surrounding
    // Box's clearAndSetSemantics{} is not enough on its own to guarantee that.
    LaunchedEffect(active, nativePanel.value) {
        nativePanel.value?.let { setNativeWebViewImportantForAccessibility(it, active) }
    }
    // See setNativeWebViewScrollbarColor's own KDoc — a no-op on desktop, where the document's own
    // `color-scheme` already paints the scrollbar; load-bearing on Android, whose root-frame
    // scrollbar the CSS never reaches.
    val scrollbarColor = MaterialTheme.colorScheme.outline
    LaunchedEffect(scrollbarColor, nativePanel.value) {
        nativePanel.value?.let { setNativeWebViewScrollbarColor(it, scrollbarColor) }
    }

    WebView(
        state = webViewState,
        modifier = Modifier.fillMaxSize().onGloballyPositioned {
            if (!hasPositioned.value && it.size.width > 0 && it.size.height > 0) {
                hasPositioned.value = true
            }
        },
        navigator = navigator,
        factory = webViewFactory,
        onCreated = { panel ->
            setNativeWebViewVisible(panel, false)
            setNativeWebViewImportantForAccessibility(panel, active)
            observeNativeWebViewScroll(panel, readerScrollListener(scrollRestoration))
            nativePanel.value = panel
        },
    )
}

/** Feeds the reader WebView's scrolling and the user's input to [restoration]. */
private fun readerScrollListener(restoration: ReaderScrollRestoration) = object : NativeWebViewScrollListener {
    override fun onScrolled(fraction: Double) {
        restoration.scrolled(fraction, readerScrollNowMillis())
    }

    override fun onUserInput() = restoration.userInteracted()
}

/** How often a settling restore checks whether the document grew. */
private const val READER_SCROLL_GROWTH_POLL_MS = 100L

/**
 * Scrolls [webView]'s just-finished document to the position [restoration] restores, if any, then
 * re-applies it each time the content grows until the restore ends (the settle window passes or the
 * user takes over) — except while a screen reader is running, which gets the position once only.
 * Runs in the load effect, so a newer document cancels it.
 */
private suspend fun restoreReaderScroll(webView: NativeWebView, restoration: ReaderScrollRestoration) {
    val target = restoration.documentFinished(
        nowMillis = readerScrollNowMillis(),
        reapplyOnGrowth = !isNativeWebViewScreenReaderActive(webView),
    ) ?: return
    scrollNativeWebViewTo(webView, target)
    var height = nativeWebViewContentHeight(webView)
    while (restoration.isRestoring(readerScrollNowMillis())) {
        delay(READER_SCROLL_GROWTH_POLL_MS)
        val current = nativeWebViewContentHeight(webView)
        if (current == height) continue
        height = current
        restoration.contentResized(readerScrollNowMillis())?.let { scrollNativeWebViewTo(webView, it) }
    }
}

/**
 * The library state the reader's WebView is created with. It carries no document
 * ([WebContent.NavigatorOnly]), so the library itself never loads one: the library loads whatever
 * the state's content holds each time it changes, and handing it the article HTML as well as pushing
 * the tagged document through the navigator started two loads of every document — the later one
 * cancelling the earlier one's subresource fetches, and, when the untagged one landed last,
 * [verifyReaderDocument] reloading the document again a second later.
 */
internal fun newReaderWebViewState(): WebViewState = WebViewState(WebContent.NavigatorOnly)

/**
 * Whether the pending [html] document still needs to be pushed to the WebView, given the last
 * document pushed ([loadedHtml]) and whether the view can take one ([viewReady], from
 * [isReaderWebViewReady]). Compared by document rather than
 * by article id: the placeholder and the "no content" notice share the same WebView, and a
 * theme or font-scale change produces a new document for an otherwise-unchanged article.
 *
 * Pushed as soon as the WebView is ready, whether or not a load is in progress — a newer document
 * replaces one still loading. Waiting for [LoadingState.Finished] instead never pushed it at all
 * while the article on screen kept starting navigations of its own (its script setting `location`
 * keeps the native view loading), leaving that article on screen under the new selection.
 */
internal fun shouldLoadArticleHtml(viewReady: Boolean, loadedHtml: String?, html: String): Boolean =
    viewReady && loadedHtml != html

/** How long after pushing a document, and between checks, [verifyReaderDocument] looks for it. */
private const val READER_DOCUMENT_CHECK_INTERVAL_MS = 1_000L

/** How long one check waits for the WebView to answer before counting it as not shown. */
private const val READER_DOCUMENT_PROBE_TIMEOUT_MS = 1_000L

/** The `<meta>` name [markReaderDocument] tags a document with. */
private const val READER_DOCUMENT_META_NAME = "keryx-document"

/** Evaluates to the tag [markReaderDocument] put on the document on screen, or "" for none. */
internal const val READER_DOCUMENT_KEY_PROBE =
    "(document.querySelector('meta[name=\"$READER_DOCUMENT_META_NAME\"]')||{}).content||''"

/**
 * The marker a document pushed as the reader's [pushGeneration]-th push carries. Unique to each push
 * rather than derived from the HTML, so a newer document can never be taken for an older one still on
 * screen (two documents' hashes can collide); its retries reuse it.
 */
internal fun readerDocumentMarker(pushGeneration: Int): String = pushGeneration.toString()

/**
 * [html] tagged with [marker], so [verifyReaderDocument] can tell from the page itself whether it is
 * the one on screen — the library's own state cannot: the loading flag stays set while the previous
 * page keeps navigating, and the URL is `about:blank` either way.
 */
internal fun markReaderDocument(html: String, marker: String): String {
    val tag = "<meta name=\"$READER_DOCUMENT_META_NAME\" content=\"$marker\">"
    val head = html.indexOf("<head>")
    return if (head < 0) tag + html else html.substring(0, head + "<head>".length) + tag + html.substring(head + "<head>".length)
}

/**
 * Whether [probeResult] — what [READER_DOCUMENT_KEY_PROBE] evaluated to, which the platforms hand
 * back JSON-encoded (quoted) — names the document tagged with [marker].
 */
internal fun isReaderDocumentOnScreen(probeResult: String, marker: String): Boolean =
    probeResult.trim().removeSurrounding("\"") == marker

/**
 * Evaluates to the tag [markReaderDocument] put on the document on screen ("" for none), a `|`, and
 * the document's `readyState` — what [trackReaderDocumentParse] reads to tell whether the reader's own
 * document has parsed. Separate from [READER_DOCUMENT_KEY_PROBE], whose answer [verifyReaderDocument]
 * compares whole. The key probe is parenthesized: it ends in `||''`, and `+` binds tighter than `||`,
 * so without the parentheses a tagged document would answer its marker alone, with no `readyState`.
 */
internal const val READER_DOCUMENT_STATE_PROBE = "($READER_DOCUMENT_KEY_PROBE)+'|'+document.readyState"

/**
 * Whether [probeResult] — what [READER_DOCUMENT_STATE_PROBE] evaluated to, JSON-encoded (quoted) by the
 * platforms — says the document tagged with [marker] is on screen and has finished parsing
 * (`readyState` past `"loading"`, i.e. `DOMContentLoaded`; images may still be loading).
 */
internal fun isReaderDocumentParsed(probeResult: String, marker: String): Boolean {
    val answer = probeResult.trim().removeSurrounding("\"")
    val separator = answer.lastIndexOf('|')
    if (separator < 0) return false
    val readyState = answer.substring(separator + 1)
    return answer.substring(0, separator) == marker && readyState.isNotEmpty() && readyState != "loading"
}

/**
 * Evaluates to the tag [markReaderDocument] put on the document on screen ("" for none), a `|`, and
 * whether a header-only document has painted — `painted` once its own script has set
 * [READER_PAINTED_ATTRIBUTE] (`wrapArticleHeaderHtml`, `:shared`), else "". What [awaitReaderHeaderPaint]
 * reads to end the header stage. The key probe is parenthesized for the reason given at
 * [READER_DOCUMENT_STATE_PROBE].
 */
internal const val READER_DOCUMENT_PAINT_PROBE =
    "($READER_DOCUMENT_KEY_PROBE)+'|'+(document.documentElement.hasAttribute('$READER_PAINTED_ATTRIBUTE')?'painted':'')"

/**
 * Whether [probeResult] — what [READER_DOCUMENT_PAINT_PROBE] evaluated to, JSON-encoded (quoted) by the
 * platforms — says the document tagged with [marker] is on screen and has painted.
 */
internal fun isReaderDocumentPainted(probeResult: String, marker: String): Boolean =
    probeResult.trim().removeSurrounding("\"") == "$marker|painted"

/**
 * Checks, every [READER_DOCUMENT_CHECK_INTERVAL_MS], that the document tagged with [marker] is the
 * one on screen, and pushes it again ([reload]) when it is not, while [documentLoad] allows it. Stops
 * once it is shown, the reload budget is spent, or [isCurrent] says a newer document took over.
 * Returns true only when it stopped because the reload budget was spent — the reader gave up on the
 * document.
 *
 * @param probe evaluates [READER_DOCUMENT_KEY_PROBE] in the page and hands its result to the callback
 *   (the web view's `evaluateJavaScript`).
 */
internal suspend fun verifyReaderDocument(
    marker: String,
    documentLoad: ReaderDocumentLoad,
    probe: (onResult: (String) -> Unit) -> Unit,
    reload: () -> Unit,
    isCurrent: () -> Boolean,
): Boolean {
    while (documentLoad.isPending) {
        delay(READER_DOCUMENT_CHECK_INTERVAL_MS)
        if (!isCurrent()) return false
        val probed = CompletableDeferred<String>()
        probe { probed.complete(it) }
        val result = withTimeoutOrNull(READER_DOCUMENT_PROBE_TIMEOUT_MS) { probed.await() }
        if (!isCurrent()) return false
        if (result != null && isReaderDocumentOnScreen(result, marker)) {
            documentLoad.documentConfirmed()
            return false
        }
        if (!documentLoad.documentMayBeLost()) return true
        documentLoad.retryStarted()
        reload()
    }
    return false
}

/**
 * The directory the reader's native WebView should store its browsing data (cookies, local
 * storage, WebView2's own profile) in, given the app's [cacheDir]. Trims any trailing path
 * separator from [cacheDir] so the joined path never doubles up a slash regardless of whether
 * the caller's directory string already ends with one.
 */
internal fun webViewDataDirectory(cacheDir: String): String =
    cacheDir.trimEnd('/', '\\') + "/webview"
