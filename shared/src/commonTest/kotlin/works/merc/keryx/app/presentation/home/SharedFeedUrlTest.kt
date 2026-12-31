package works.merc.keryx.app.presentation.home

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * [extractSharedFeedUrl] turns text another app shared to Keryx into the URL the Add feed dialog is
 * pre-filled with. The text is untrusted, so only an http(s) URL may ever come out of it.
 */
class SharedFeedUrlTest {

    @Test
    fun aBareUrlIsReturnedAsIs() {
        assertEquals("https://example.com/feed.xml", extractSharedFeedUrl("https://example.com/feed.xml"))
        assertEquals("http://example.com/rss", extractSharedFeedUrl("http://example.com/rss"))
    }

    @Test
    fun surroundingWhitespaceIsIgnored() {
        assertEquals("https://example.com/", extractSharedFeedUrl("  \n https://example.com/ \t"))
    }

    @Test
    fun nothingUsableYieldsNull() {
        assertNull(extractSharedFeedUrl(null))
        assertNull(extractSharedFeedUrl(""))
        assertNull(extractSharedFeedUrl("   "))
        assertNull(extractSharedFeedUrl("just some words"))
        assertNull(extractSharedFeedUrl("example.com/feed"))
    }

    @Test
    fun otherSchemesAreNeverReturned() {
        assertNull(extractSharedFeedUrl("javascript:alert(1)"))
        assertNull(extractSharedFeedUrl("file:///etc/passwd"))
        assertNull(extractSharedFeedUrl("ftp://example.com/feed"))
        assertNull(extractSharedFeedUrl("intent://scan/#Intent;scheme=zxing;end"))
        assertNull(extractSharedFeedUrl("keryx://oauth2/callback?code=x"))
        assertNull(extractSharedFeedUrl("content://media/external/1"))
    }

    @Test
    fun theUrlIsPickedOutOfSurroundingProse() {
        assertEquals(
            "https://example.com/post/1",
            extractSharedFeedUrl("Interesting article — Example Blog https://example.com/post/1 via @someone"),
        )
        assertEquals("https://example.com/", extractSharedFeedUrl("Example Blog\nhttps://example.com/"))
    }

    @Test
    fun theFirstHttpUrlWins() {
        assertEquals(
            "https://first.example/",
            extractSharedFeedUrl("see https://first.example/ and http://second.example/"),
        )
        assertEquals(
            "http://first.example/",
            extractSharedFeedUrl("see http://first.example/ and https://second.example/"),
        )
    }

    @Test
    fun aNonHttpUrlBeforeTheHttpOneIsSkipped() {
        assertEquals("https://example.com/feed", extractSharedFeedUrl("ftp://files.example/x https://example.com/feed"))
    }

    @Test
    fun trailingSentencePunctuationIsDropped() {
        assertEquals("https://example.com/feed", extractSharedFeedUrl("Subscribe to https://example.com/feed."))
        assertEquals("https://example.com/feed", extractSharedFeedUrl("Try https://example.com/feed, it's good"))
        assertEquals("https://example.com/feed", extractSharedFeedUrl("Is it https://example.com/feed?"))
        assertEquals("https://example.com/feed", extractSharedFeedUrl("(https://example.com/feed)"))
        assertEquals("https://example.com/feed", extractSharedFeedUrl("[link](https://example.com/feed)"))
        assertEquals("https://example.com/feed", extractSharedFeedUrl("'https://example.com/feed';"))
        assertEquals("https://example.com/feed", extractSharedFeedUrl("「https://example.com/feed」"))
        assertEquals("https://example.com/feed", extractSharedFeedUrl("フィードはhttps://example.com/feed。"))
    }

    @Test
    fun aUrlSharedOnItsOwnKeepsPunctuationAtItsEnd() {
        assertEquals("https://example.com/news/wow!", extractSharedFeedUrl("https://example.com/news/wow!"))
        assertEquals("https://example.com/feed.", extractSharedFeedUrl("https://example.com/feed."))
        assertEquals("https://example.com/feed?", extractSharedFeedUrl("https://example.com/feed?"))
        assertEquals("https://example.com/a)", extractSharedFeedUrl("https://example.com/a)"))
        assertEquals("https://example.com/feed。", extractSharedFeedUrl("https://example.com/feed。"))
        assertEquals("https://example.com/news/wow!", extractSharedFeedUrl(" \n https://example.com/news/wow!\n\t"))
        assertEquals("https://Example.com/Wow!", extractSharedFeedUrl("HTTPS://Example.com/Wow!"))
    }

    @Test
    fun aUrlWithAnythingButWhitespaceAroundItIsNotOnItsOwn() {
        assertEquals("https://example.com/news/wow", extractSharedFeedUrl("Wow https://example.com/news/wow!"))
        assertEquals("https://example.com/news/wow", extractSharedFeedUrl("https://example.com/news/wow! Wow"))
        assertEquals("https://example.com/feed", extractSharedFeedUrl("<https://example.com/feed.>"))
        assertEquals("https://example.com/feed", extractSharedFeedUrl("`https://example.com/feed.`"))
        assertNull(extractSharedFeedUrl("https://."))
    }

    @Test
    fun angleBracketsAndQuotesEndTheUrl() {
        assertEquals("https://example.com/feed", extractSharedFeedUrl("<https://example.com/feed>"))
        assertEquals("https://example.com/feed", extractSharedFeedUrl("href=\"https://example.com/feed\" title"))
        assertEquals("https://example.com/feed", extractSharedFeedUrl("`https://example.com/feed`"))
    }

    @Test
    fun aClosingBracketTheUrlItselfOpenedIsKept() {
        assertEquals(
            "https://en.wikipedia.org/wiki/Keryx_(herald)",
            extractSharedFeedUrl("https://en.wikipedia.org/wiki/Keryx_(herald)"),
        )
        assertEquals(
            "https://en.wikipedia.org/wiki/Keryx_(herald)",
            extractSharedFeedUrl("(see https://en.wikipedia.org/wiki/Keryx_(herald))"),
        )
    }

    @Test
    fun queryAndFragmentAreKept() {
        assertEquals(
            "https://example.com/feed?format=rss&lang=en#top",
            extractSharedFeedUrl("https://example.com/feed?format=rss&lang=en#top"),
        )
    }

    @Test
    fun theSchemeMatchesCaseInsensitivelyAndIsLowercased() {
        assertEquals("https://Example.com/Feed", extractSharedFeedUrl("HTTPS://Example.com/Feed"))
        assertEquals("http://example.com/", extractSharedFeedUrl("Http://example.com/"))
    }

    @Test
    fun aSchemeWithNoHostIsSkipped() {
        assertNull(extractSharedFeedUrl("https://"))
        assertNull(extractSharedFeedUrl("http:///path"))
        assertNull(extractSharedFeedUrl("https://."))
        assertEquals("https://example.com/", extractSharedFeedUrl("https:// broken, then https://example.com/"))
    }

    @Test
    fun aPortStaysPartOfTheUrl() {
        assertEquals("https://example.com:8443/feed", extractSharedFeedUrl("https://example.com:8443/feed"))
    }

    // The text is untrusted and parsed on the UI thread: these inputs take minutes if any step is
    // quadratic in the text length, and milliseconds when the parse is linear.
    private val huge = 200_000

    @Test
    fun aHugeRunOfTrailingBracketsIsTrimmedWithoutStalling() {
        assertEquals(
            "https://example.com/feed",
            extractSharedFeedUrl("see https://example.com/feed" + ")".repeat(huge)),
        )
        assertEquals(
            "https://example.com/(a)",
            extractSharedFeedUrl("see https://example.com/(a" + ")".repeat(huge)),
        )
    }

    @Test
    fun aHugeRunOfTrailingPunctuationIsTrimmedWithoutStalling() {
        assertEquals("https://example.com/feed", extractSharedFeedUrl("see https://example.com/feed" + ".".repeat(huge)))
    }

    @Test
    fun aHugeUrlOnItsOwnIsKeptWholeWithoutStalling() {
        val url = "https://example.com/feed" + ")".repeat(huge)
        assertEquals(url, extractSharedFeedUrl(url))
    }

    @Test
    fun manyHostlessSchemesBeforeAValidUrlAreSkippedWithoutStalling() {
        assertEquals(
            "https://example.com/feed",
            extractSharedFeedUrl("https:///".repeat(huge / 9) + " " + "https://example.com/feed"),
        )
        // No whitespace at all: every scheme sits inside one run, and only the last has a host.
        assertEquals(
            "https://example.com/feed",
            extractSharedFeedUrl("https:///".repeat(huge / 9) + "https://example.com/feed"),
        )
    }

    @Test
    fun aHugeInputWithOnlyOneKindOfSchemeStillParses() {
        assertNull(extractSharedFeedUrl("x".repeat(huge)))
        assertEquals("http://a.example/", extractSharedFeedUrl("http://a.example/ " + "ftp://x ".repeat(huge / 8)))
    }

    // feedSchemeUrl: a feed:/feeds: link the app was opened with.

    @Test
    fun aFeedLinkWrappingAnHttpUrlYieldsThatUrl() {
        assertEquals("https://example.com/feed.xml", feedSchemeUrl("feed:https://example.com/feed.xml"))
        assertEquals("http://example.com/rss", feedSchemeUrl("feed:http://example.com/rss"))
        assertEquals("https://example.com/rss", feedSchemeUrl("feeds:https://example.com/rss"))
        assertEquals("https://example.com/rss", feedSchemeUrl("feed://https://example.com/rss"))
    }

    @Test
    fun aFeedLinkNamingOnlyAHostLeavesTheSchemeToThePreview() {
        assertEquals("example.com/feed.xml?x=1#top", feedSchemeUrl("feed://example.com/feed.xml?x=1#top"))
        assertEquals("example.com:8080/rss", feedSchemeUrl("feed://example.com:8080/rss"))
        assertEquals("user:pass@example.com/rss", feedSchemeUrl("feed://user:pass@example.com/rss"))
        assertEquals("example.com/rss//x", feedSchemeUrl("feed://example.com/rss//x"), "// further along the path")
        assertEquals("example.com?a=//b", feedSchemeUrl("feed://example.com?a=//b"), "// in the query")
        assertEquals("[::1]:8080/rss", feedSchemeUrl("feed://[::1]:8080/rss"), "an IPv6 literal with a port")
        assertEquals("[::1]/rss", feedSchemeUrl("feed://[::1]/rss"), "an IPv6 literal")
        assertEquals("user:pass@example.com:8080/rss", feedSchemeUrl("feed://user:pass@example.com:8080/rss"))
    }

    @Test
    fun aFeedsLinkNamingOnlyAHostIsHttps() {
        assertEquals("https://example.com/rss", feedSchemeUrl("feeds://example.com/rss"))
    }

    @Test
    fun theFeedSchemeIsMatchedCaseInsensitively() {
        assertEquals("example.com/rss", feedSchemeUrl("FEED://example.com/rss"))
        assertEquals("https://example.com/rss", feedSchemeUrl("Feeds://example.com/rss"))
        assertEquals("https://example.com/rss", feedSchemeUrl("feed:HTTPS://example.com/rss"))
    }

    @Test
    fun surroundingWhitespaceOfAFeedLinkIsIgnored() {
        assertEquals("example.com/rss", feedSchemeUrl("  feed://example.com/rss\n"))
    }

    @Test
    fun aFeedLinkWithoutAUsableHttpUrlYieldsNull() {
        assertNull(feedSchemeUrl(null))
        assertNull(feedSchemeUrl(""))
        assertNull(feedSchemeUrl("https://example.com/rss"), "not a feed: link")
        assertNull(feedSchemeUrl("feed:"))
        assertNull(feedSchemeUrl("feed://"))
        assertNull(feedSchemeUrl("feed:///rss"), "no host")
        assertNull(feedSchemeUrl("feed:https://"), "no host inside")
        assertNull(feedSchemeUrl("feed:https:///rss"), "no host inside")
        assertNull(feedSchemeUrl("feed:javascript:alert(1)"), "another scheme inside")
        assertNull(feedSchemeUrl("feed:file:///etc/passwd"), "another scheme inside")
        assertNull(feedSchemeUrl("feed://file:///etc/passwd"), "another scheme where the host belongs")
        assertNull(feedSchemeUrl("feeds://file:///etc/passwd"), "another scheme where the host belongs")
        assertNull(feedSchemeUrl("feed://ftp://example.com/rss"), "another scheme where the host belongs")
        assertNull(feedSchemeUrl("feed://file:/etc/passwd"), "another scheme where the host belongs")
        assertNull(feedSchemeUrl("feed://file///etc/hosts"), "another scheme, its colon dropped")
        assertNull(feedSchemeUrl("feeds://file///x"), "another scheme, its colon dropped")
        assertNull(feedSchemeUrl("feed://ftp//h/x"), "another scheme, its colon dropped")
        assertNull(feedSchemeUrl("feed://example.com:8080//rss"), "a path starting with an empty segment")
        assertNull(feedSchemeUrl("feed://example.com/a b"), "whitespace inside")
        assertNull(feedSchemeUrl("feed://javascript:alert(1)"), "a scheme with no / where the host belongs")
        assertNull(feedSchemeUrl("feeds://javascript:alert(1)"), "a scheme with no / where the host belongs")
        assertNull(feedSchemeUrl("feed://data:text/html,x"), "a scheme with no / where the host belongs")
        assertNull(feedSchemeUrl("feed://about:blank"), "a scheme with no / where the host belongs")
        assertNull(feedSchemeUrl("feed://example.com:/rss"), "an empty port")
        assertNull(feedSchemeUrl("feed://[::1]:x/rss"), "a port that is not digits")
        assertNull(feedSchemeUrl("feed://[::1/rss"), "an unclosed IPv6 literal")
        assertNull(feedSchemeUrl("feed://user@/rss"), "user information with no host")
        assertNull(feedSchemeUrl("feed:example.com/rss"), "neither // nor an inner scheme")
        assertNull(feedSchemeUrl("feedx://example.com/rss"))
    }
}
