package works.merc.keryx.app.presentation.home

private val URL_SCHEMES = listOf("https://", "http://")

/** Characters that end a URL candidate outright: they never appear unencoded inside one. */
private fun Char.endsUrl(): Boolean = isWhitespace() || this == '<' || this == '>' || this == '"' || this == '`'

/** Punctuation that usually belongs to the surrounding sentence rather than to the URL itself. */
private const val TRAILING_PUNCTUATION = ".,;:!?)]}'\"。、，．！？）」』】〉》”’"

/**
 * Extracts the feed URL another app shared to Keryx (Android's `ACTION_SEND` `EXTRA_TEXT`) — the
 * first `http://` or `https://` URL in [text], or `null` when there is none.
 *
 * The text is untrusted input from any app, and is often a URL wrapped in prose ("Title —
 * https://example.com/feed"), so only an http(s) URL is ever returned: every other scheme is ignored,
 * and so is everything around the URL. The candidate runs from its scheme to the next whitespace (or
 * `<`, `>`, `"`, `` ` ``), then sentence punctuation stuck to its end is dropped — except a closing
 * `)` / `]` that balances an opening one inside the URL, as in a Wikipedia link. The scheme is
 * matched case-insensitively and returned lowercased. A candidate with no host after the scheme is
 * skipped in favor of the next one.
 *
 * Text that is nothing but the URL (whitespace around it aside) is taken whole, punctuation at its end
 * included: that is what a browser shares for the page it shows (Android's share sheet, and the Apple
 * share extension's URL), so `https://example.com/news/wow!` keeps its `!`. Only a URL with other text
 * around it can have sentence punctuation stuck to it. In exchange, a lone `https://example.com/feed。`
 * keeps its `。` too; the dialog shows it for the user to correct.
 *
 * The text is scanned once, front to back, in time linear in its length — it arrives from any app and is
 * parsed on the UI thread, so a huge payload of repeated schemes or trailing brackets must not stall it.
 *
 * The result only pre-fills the Add feed dialog; nothing is fetched or subscribed until the user
 * confirms it there.
 */
fun extractSharedFeedUrl(text: String?): String? {
    if (text.isNullOrBlank()) return null
    // End of the whitespace-delimited run holding the current scheme, cached so every scheme
    // occurrence inside one run reuses it instead of rescanning to the run's end.
    var runEnd = -1
    for (start in text.indices) {
        val scheme = URL_SCHEMES.firstOrNull { text.regionMatches(start, it, 0, it.length, ignoreCase = true) } ?: continue
        if (start >= runEnd) {
            runEnd = start
            while (runEnd < text.length && !text[runEnd].endsUrl()) runEnd++
        }
        val hostStart = start + scheme.length
        // No host: the run ends here, or the next character already ends the authority.
        if (hostStart >= runEnd || text[hostStart] in "/?#") continue
        // A failed trim means everything after the scheme was punctuation, so no later scheme can
        // start in this run: the trim's cost is paid once per run, not once per scheme.
        val end = trimmedEnd(text, hostStart, runEnd)
        if (end <= hostStart) continue
        val alone = isBlank(text, 0, start) && isBlank(text, runEnd, text.length)
        return scheme + text.substring(hostStart, if (alone) runEnd else end)
    }
    return null
}

/** Whether [text] holds only whitespace from [from] (inclusive) to [to] (exclusive). */
private fun isBlank(text: String, from: Int, to: Int): Boolean = (from until to).all { text[it].isWhitespace() }

/**
 * The end index of the URL whose host starts at [from] and whose raw run ends at [runEnd], once
 * trailing sentence punctuation is dropped. A closing `)` / `]` stays while the URL itself opened
 * as many of its kind (https://en.wikipedia.org/wiki/Foo_(bar)). The brackets are counted once and
 * the end only moves backwards, so nothing is copied or rescanned per dropped character.
 */
private fun trimmedEnd(text: String, from: Int, runEnd: Int): Int {
    var openParens = 0
    var closeParens = 0
    var openSquares = 0
    var closeSquares = 0
    for (i in from until runEnd) {
        when (text[i]) {
            '(' -> openParens++
            ')' -> closeParens++
            '[' -> openSquares++
            ']' -> closeSquares++
        }
    }
    var end = runEnd
    while (end > from && text[end - 1] in TRAILING_PUNCTUATION) {
        when (text[end - 1]) {
            ')' -> if (openParens >= closeParens) break else closeParens--
            ']' -> if (openSquares >= closeSquares) break else closeSquares--
        }
        end--
    }
    return end
}

/**
 * Turns a `feed:` / `feeds:` link the app was opened with (Android's `ACTION_VIEW`, the Apple app's
 * `onOpenURL`) into the URL the Add feed dialog is pre-filled with, or `null` when it holds none.
 *
 * The link is untrusted input from any web page or app, so, as with [extractSharedFeedUrl], only an
 * http(s) URL — or a bare `host/path` — ever comes out of it:
 * - `feed:https://…` / `feed:http://…` (and the same after `feeds:` or `feed://`) yield the URL inside;
 * - `feed://host/path` yields `host/path`: with no scheme, the dialog's preview tries https first and
 *   then http, as for any URL typed without one (external-spec §10), rather than this guessing one;
 * - `feeds://host/path` yields `https://host/path`.
 *
 * The scheme is matched case-insensitively. A link with no host, with whitespace in it, or wrapping
 * any other scheme — `feed:file:///…` or `feed://file:///…` alike — yields `null`. Where a host belongs, a
 * scheme with no `/` after its colon (`feed://javascript:…`, `feed://data:…`, `feed://about:blank`) is
 * refused too: what follows the colon is not a port, so the authority is not `[userinfo@]host[:port]`. So
 * does one whose host is
 * followed by `//`: that is another scheme's URL with its colon dropped (`feed://file///…`, which a
 * component that took `file:` for a host with an empty port can hand over), and no feed's path starts
 * with an empty segment. The result only pre-fills the dialog; nothing is fetched or
 * subscribed until the user confirms it there.
 */
fun feedSchemeUrl(uri: String?): String? {
    val link = uri?.trim().orEmpty()
    if (link.isEmpty() || link.any { it.isWhitespace() || it.isISOControl() }) return null
    val (rest, secure) = when {
        link.startsWith("feeds:", ignoreCase = true) -> link.substring("feeds:".length) to true
        link.startsWith("feed:", ignoreCase = true) -> link.substring("feed:".length) to false
        else -> return null
    }
    // feed:https://host/…, or the occasional feed://https://host/…: the URL inside is used as is.
    val inner = rest.removePrefix("//")
    URL_SCHEMES.firstOrNull { inner.startsWith(it, ignoreCase = true) }?.let { scheme ->
        val hostAndPath = inner.substring(scheme.length)
        return if (hasHost(hostAndPath)) scheme + hostAndPath else null
    }
    // feed://host/… or feeds://host/…: the link names no inner scheme of its own.
    if (!rest.startsWith("//")) return null
    val hostAndPath = rest.substring(2)
    // feed://file:///…: another scheme's URL where a host belongs. Returned bare, the preview would keep
    // its scheme (only a URL without one is given https), so it is refused here like `feed:file:…`.
    if (!hasHost(hostAndPath) || INNER_SCHEME.containsMatchIn(hostAndPath)) return null
    // feed://javascript:alert(1): a scheme with no `/` after its colon, which INNER_SCHEME lets through.
    if (!hasValidPort(hostAndPath.substring(0, authorityEnd(hostAndPath)))) return null
    // feed://file///…: the same, its inner scheme's colon dropped on the way here.
    if (hostAndPath.substring(authorityEnd(hostAndPath)).startsWith("//")) return null
    return if (secure) "https://$hostAndPath" else hostAndPath
}

/**
 * A URL scheme followed by `/` at the start of what follows `feed://`. A port (`host:8080/`) or user
 * information (`user:pass@host/`) never matches: a port is digits, which cannot start a scheme, and user
 * information is not followed by `/`. A scheme with no `/` after its colon (`javascript:…`, `data:…`,
 * `about:…`) is left to [hasValidPort], which refuses it because what follows the colon is not a port;
 * this check is still needed for `file:/…`, whose authority `file:` would pass there as an empty port.
 */
private val INNER_SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.\\-]*:/")

/** Where the authority (host and port) at the start of [hostAndPath] ends: its first `/`, `?` or `#`. */
private fun authorityEnd(hostAndPath: String): Int =
    hostAndPath.indexOfFirst { it in "/?#" }.let { if (it < 0) hostAndPath.length else it }

/**
 * Whether [authority] is a valid `[userinfo@]host[:port]`: after the last `@`, a non-empty host — a
 * bracketed IPv6 literal (`[::1]`) or a name with no `:` — optionally followed by `:` and one or more
 * ASCII digits. Another scheme put where the host belongs (`javascript:alert(1)`, `data:text`,
 * `about:blank`) fails here, since what follows its colon is not a port.
 */
private fun hasValidPort(authority: String): Boolean {
    val hostAndPort = authority.substringAfterLast('@')
    val port: String?
    if (hostAndPort.startsWith('[')) {
        val close = hostAndPort.indexOf(']')
        if (close < 0) return false
        val afterHost = hostAndPort.substring(close + 1)
        if (afterHost.isEmpty()) return true
        if (!afterHost.startsWith(':')) return false
        port = afterHost.substring(1)
    } else {
        val colon = hostAndPort.indexOf(':')
        if (colon < 0) return hostAndPort.isNotEmpty()
        if (colon == 0) return false
        port = hostAndPort.substring(colon + 1)
    }
    return port.isNotEmpty() && port.all { it in '0'..'9' }
}

/** Whether [hostAndPath] (what follows `scheme://`) starts with a host rather than ending the authority. */
private fun hasHost(hostAndPath: String): Boolean = hostAndPath.isNotEmpty() && hostAndPath[0] !in "/?#:@"
