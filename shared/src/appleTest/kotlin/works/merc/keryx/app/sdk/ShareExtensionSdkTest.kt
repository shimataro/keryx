package works.merc.keryx.app.sdk

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import works.merc.keryx.app.domain.AddFeedPreview
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val DISCOVERY_HTML = """<html><head>
<link rel="alternate" type="application/rss+xml" href="/rss.xml" title="RSS"/>
<link rel="alternate" type="application/atom+xml" href="/atom.xml" title="Atom"/>
</head><body>site</body></html>"""

/**
 * The share extension's Add feed controller: it previews as the app does, and a confirm hands the
 * chosen feeds over instead of subscribing. `runBlocking`, not `runTest`: MockEngine with `HttpTimeout`
 * misfires under virtual time (see testing.md).
 */
class ShareExtensionSdkTest {
    private fun sdk() = ShareExtensionSdk(
        HttpClient(MockEngine { respond(DISCOVERY_HTML, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html")) }) {
            followRedirects = false
            expectSuccess = false
            install(HttpTimeout)
        },
    )

    @Test
    fun confirmingHandsTheChosenFeedsOverInOrderAndClosesTheSheet() = runBlocking {
        val sdk = sdk()
        val confirmed = mutableListOf<Pair<String, List<String>>>()
        val controller = sdk.newAddFeedController("https://example.com/") { address, urls -> confirmed += address to urls }

        assertEquals(false, controller.submit(), "the first confirm previews")
        val preview = assertIs<AddFeedPreview.Multiple>(controller.state.value.preview)
        assertEquals(listOf("https://example.com/rss.xml", "https://example.com/atom.xml"), preview.candidates.map { it.url })
        assertTrue(confirmed.isEmpty(), "nothing is handed over by a preview")

        assertTrue(controller.submit(), "a confirm that hands the feeds over closes the sheet")
        assertEquals(
            listOf("https://example.com/" to listOf("https://example.com/rss.xml", "https://example.com/atom.xml")),
            confirmed,
        )
        sdk.close()
    }

    @Test
    fun anAddressTypedWithNoSchemeIsHandedOverAsAnHttpsLink() = runBlocking {
        val sdk = sdk()
        val confirmed = mutableListOf<Pair<String, List<String>>>()
        val controller = sdk.newAddFeedController("other.example") { address, urls -> confirmed += address to urls }
        controller.submit()
        assertIs<AddFeedPreview.Multiple>(controller.state.value.preview)
        assertEquals("other.example", controller.state.value.url, "the input keeps what was typed")

        assertTrue(controller.submit())

        assertEquals(listOf("https://other.example"), confirmed.map { it.first }, "a link the app opens")
        sdk.close()
    }

    @Test
    fun anAddressEditedInTheSheetIsHandedOverWithItsFeeds() = runBlocking {
        val sdk = sdk()
        val confirmed = mutableListOf<Pair<String, List<String>>>()
        val controller = sdk.newAddFeedController("https://example.com/") { address, urls -> confirmed += address to urls }
        controller.submit()

        controller.setUrl("https://other.example/")
        controller.submit()
        assertTrue(controller.submit())

        assertEquals(
            listOf("https://other.example/" to listOf("https://other.example/rss.xml", "https://other.example/atom.xml")),
            confirmed,
            "the address the feeds came from, not the one shared",
        )
        sdk.close()
    }
}
