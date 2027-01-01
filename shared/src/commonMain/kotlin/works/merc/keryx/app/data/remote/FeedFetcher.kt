package works.merc.keryx.app.data.remote

import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CancellationException
import works.merc.keryx.app.core.FEED_TIMEOUT_RETRY_COUNT
import works.merc.keryx.app.core.FeedDiscoveryException
import works.merc.keryx.app.core.FeedFetchException
import works.merc.keryx.app.core.FeedNotFoundException
import works.merc.keryx.app.core.FeedParseException
import works.merc.keryx.app.core.FeedTimeoutException
import works.merc.keryx.app.core.MAX_REDIRECTS
import works.merc.keryx.app.core.MILLIS_PER_SECOND
import works.merc.keryx.app.core.READ_TIMEOUT_SECONDS_DEFAULT
import works.merc.keryx.app.core.Result

/**
 * Fetches and parses a feed over HTTP. The injected [client] must be configured
 * with `followRedirects = false` and `expectSuccess = false` so this class can
 * handle status codes explicitly.
 *
 * Follows all redirect codes and guards against redirect loops ([MAX_REDIRECTS]). Requests only
 * `http://` and `https://` URLs, a redirect's target included.
 */
class FeedFetcher(
    private val client: HttpClient,
    private val readTimeoutSeconds: () -> Int = { READ_TIMEOUT_SECONDS_DEFAULT },
) {
    private companion object {
        /** An `<html` tag or an HTML doctype — a page may leave its `<html>` start tag out; a feed never starts with an HTML doctype. */
        val HTML_MARKER = Regex("<!doctype\\s+html\\b|<html[\\s>]", RegexOption.IGNORE_CASE)

        /** How much of a body is looked at for an `<html` tag or an HTML doctype: a page's opens within its first few lines. */
        const val HTML_SNIFF_LENGTH = 4096
    }

    private val permanentRedirects = setOf(301, 308)
    private val temporaryRedirects = setOf(302, 303, 307)

    /**
     * Fetches [url] for the add-feed preview, with no cache validators.
     *
     * @param requestTimeoutMillis How long the request may take, tried once; `null` for the read
     *   timeout setting and its usual retry.
     */
    suspend fun fetchForPreview(url: String, requestTimeoutMillis: Long? = null): Result<FetchedFeed> =
        if (requestTimeoutMillis == null) {
            fetch(url)
        } else {
            fetch(url, requestTimeoutMillis = requestTimeoutMillis, timeoutRetries = 0)
        }

    /**
     * Fetches [url] as a feed.
     *
     * @param requestTimeoutMillis How long each request may take; `null` for the read timeout setting.
     * @param timeoutRetries How many more times a request that timed out is tried.
     */
    suspend fun fetch(
        url: String,
        etag: String? = null,
        lastModified: String? = null,
        requestTimeoutMillis: Long? = null,
        timeoutRetries: Int = FEED_TIMEOUT_RETRY_COUNT,
    ): Result<FetchedFeed> {
        val timeoutMillis = requestTimeoutMillis ?: (readTimeoutSeconds() * MILLIS_PER_SECOND)
        var attempt = 0
        while (true) {
            try {
                return doFetch(url, etag, lastModified, redirectCount = 0, permanentTarget = null, timeoutMillis)
            } catch (e: CancellationException) {
                // Coroutine cancellation is not a fetch failure — rethrow so a cancelled refresh
                // never becomes a bogus FeedFetchException/FeedTimeoutException (and never retries).
                throw e
            } catch (e: Throwable) {
                if (isTimeout(e)) {
                    if (attempt < timeoutRetries) {
                        attempt++
                        continue
                    }
                    return Result.Err(FeedTimeoutException())
                }
                if (e is NoResponseException) {
                    return Result.Err(FeedFetchException(e.cause?.message ?: "Feed request failed", noResponse = true))
                }
                return Result.Err(FeedFetchException(e.message ?: "Feed request failed"))
            }
        }
    }

    /**
     * Fetches and parses a feed, following redirects and preserving conditional response metadata.
     *
     * @param url The feed URL to request.
     * @param etag The previously received entity tag, if available.
     * @param lastModified The previously received last-modified value, if available.
     * @param redirectCount The number of redirects already followed.
     * @param permanentTarget The permanent redirect destination to preserve across requests.
     * @param timeoutMillis How long each request may take.
     * @return The parsed feed, a not-modified result, or an error describing the failed fetch.
     */
    private suspend fun doFetch(
        url: String,
        etag: String?,
        lastModified: String?,
        redirectCount: Int,
        permanentTarget: String?,
        timeoutMillis: Long,
    ): Result<FetchedFeed> {
        if (redirectCount > MAX_REDIRECTS) {
            return Result.Err(FeedFetchException("Too many redirects"))
        }
        // The URL can come from anyone — a link shared to Keryx, a feed's own redirect — and only an
        // http(s) one is a feed's address: anything else (file:, ftp:, a custom scheme) is never requested.
        if (!url.startsWith("https://", ignoreCase = true) && !url.startsWith("http://", ignoreCase = true)) {
            return Result.Err(FeedFetchException("Unsupported URL scheme"))
        }

        val response = try {
            client.get(url) {
                etag?.let { header("If-None-Match", it) }
                lastModified?.let { header("If-Modified-Since", it) }
                timeout { requestTimeoutMillis = timeoutMillis }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Only the request itself is wrapped: a failure once a response has arrived (parsing,
            // say) is not a sign of being offline. Timeouts keep their own classification.
            if (isTimeout(e)) throw e
            throw NoResponseException(e)
        }
        val status = response.status.value

        when (status) {
            // permanentTarget is carried through: a feed that moved permanently AND whose ETag
            // still matches answers 301 -> 304 on every poll, so dropping it here would mean the
            // subscription URL is never updated and the 301/308 notification never fires (see
            // docs/external-spec.md "Behavior on Feed URL Change / Disappearance").
            304 -> return Result.Ok(FetchedFeed(notModified = true, redirectUrl = permanentTarget))
            in permanentRedirects -> {
                val target = resolveLocation(response.headers["location"], url)
                    ?: return Result.Err(FeedFetchException("$status without Location header"))
                return doFetch(target, etag, lastModified, redirectCount + 1, permanentTarget = target, timeoutMillis)
            }
            in temporaryRedirects -> {
                val target = resolveLocation(response.headers["location"], url)
                    ?: return Result.Err(FeedFetchException("$status without Location header"))
                return doFetch(target, etag, lastModified, redirectCount + 1, permanentTarget = permanentTarget, timeoutMillis)
            }
            410 -> return Result.Err(FeedNotFoundException("Feed is gone", isGone = true))
            404 -> return Result.Err(FeedNotFoundException("Feed not found"))
        }
        if (status >= 400) {
            return Result.Err(FeedFetchException("HTTP $status", statusCode = status))
        }

        val body = response.bodyAsText()
        val parsed = FeedParser.detectAndParse(body)
            ?: run {
                val candidates = FeedDiscovery.discover(body, url)
                return if (candidates.isNotEmpty()) {
                    Result.Err(FeedDiscoveryException(candidates))
                } else {
                    Result.Err(FeedParseException("Unknown feed format", notAFeed = isHtmlPage(body), pageUrl = url))
                }
            }

        return Result.Ok(
            parsed.copy(
                etag = response.headers["etag"],
                lastModified = response.headers["last-modified"],
                redirectUrl = permanentTarget,
            ),
        )
    }

    private fun resolveLocation(location: String?, base: String): String? {
        val loc = location?.takeIf { it.isNotBlank() } ?: return null
        return UrlResolver.resolve(base, loc) ?: loc
    }

    /**
     * Whether [body] is an HTML page — an `<html` tag or an HTML doctype near its start — rather than a feed that could not
     * be read ([FeedParseException.notAFeed]).
     */
    private fun isHtmlPage(body: String): Boolean = HTML_MARKER.containsMatchIn(body.take(HTML_SNIFF_LENGTH))

    /** The request got no response at all — see [FeedFetchException.noResponse]. */
    private class NoResponseException(cause: Throwable) : Exception(cause)

    private fun isTimeout(e: Throwable): Boolean =
        e is HttpRequestTimeoutException || e is ConnectTimeoutException || e is SocketTimeoutException
}
