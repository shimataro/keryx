package works.merc.keryx.app.presentation.article

import works.merc.keryx.app.presentation.home.FAVICON_CORNER_RADIUS_RATIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ArticleWebViewHtmlTest {
    private val theme = ArticleHtmlTheme(
        surface = 0xFFFFFFFF.toInt(),
        onSurface = 0xFF000000.toInt(),
        linkColor = 0xFF0000FF.toInt(),
        mutedColor = 0xFF7F7F7F.toInt(),
        fontScale = 1.0f,
    )

    @Test
    fun theHeaderOnlyDocumentIsTheHeaderOverAScriptThatMarksItPainted() {
        val header = wrapArticleHeaderHtml(
            theme, title = "T", meta = "M", baseUrl = "https://example.com/a", titleUrl = "https://example.com/a",
        )
        val script = readerAfterPaintScript("document.documentElement.setAttribute('$READER_PAINTED_ATTRIBUTE','')")
        // The same header as the article's own document, with the paint-marking script as its body.
        assertEquals(
            wrapArticleHtml(theme, "T", "M", "<script>$script</script>", baseUrl = "https://example.com/a", titleUrl = "https://example.com/a"),
            header,
        )
        // The CSP restricts styles only, so the app's own inline script runs.
        assertFalse(header.contains("script-src"))
        assertFalse(header.contains("default-src"))
    }

    @Test
    fun thePaintScriptWaitsForTheParseAndTwoAnimationFrames() {
        val script = readerAfterPaintScript("done()")
        assertTrue(script.contains("requestAnimationFrame(() => requestAnimationFrame(() => { done(); }))"))
        assertTrue(script.contains("document.addEventListener('DOMContentLoaded', painted, { once: true })"))
        assertTrue(script.contains("if (document.readyState !== 'loading') { painted(); }"))
    }

    @Test
    fun extractLinksReturnsEmptySetWhenNoLinks() {
        assertEquals(emptySet(), extractLinks("<p>no links here</p>"))
    }

    @Test
    fun extractLinksReturnsAbsoluteHrefs() {
        val html = """
            <p><a href="https://a.com/x">a</a></p>
            <p><a href="https://b.com/y">b</a></p>
        """.trimIndent()
        assertEquals(setOf("https://a.com/x", "https://b.com/y"), extractLinks(html))
    }

    @Test
    fun extractLinksDropsRelativeHrefWhenNoBaseUriToResolveAgainst() {
        // A relative href can't be resolved without a base URI, and an unresolved raw string
        // could never match the WebView's own absolutely-resolved navigation request, so it's
        // dropped rather than kept as-is.
        assertEquals(emptySet(), extractLinks("""<a href="/foo">link</a>"""))
    }

    @Test
    fun extractLinksResolvesRelativeHrefAgainstProvidedBaseUri() {
        assertEquals(
            setOf("https://example.com/foo"),
            extractLinks("""<a href="/foo">link</a>""", baseUri = "https://example.com/article/1"),
        )
    }

    @Test
    fun extractLinksResolvesAbsoluteHrefRegardlessOfBaseUri() {
        assertEquals(
            setOf("https://a.com/x"),
            extractLinks("""<a href="https://a.com/x">a</a>""", baseUri = "https://example.com/article/1"),
        )
    }

    @Test
    fun extractLinksIgnoresAnchorWithoutHref() {
        assertEquals(emptySet(), extractLinks("<a>no href</a>"))
    }

    @Test
    fun extractLinksCollapsesDuplicateHrefs() {
        val html = """
            <a href="https://a.com/x">one</a>
            <a href="https://a.com/x">two</a>
        """.trimIndent()
        assertEquals(setOf("https://a.com/x"), extractLinks(html))
    }

    @Test
    fun wrapArticleHtmlContainsBodyUnchanged() {
        val body = "<p>hello & world</p>"
        val result = wrapArticleHtml(theme, title = "", meta = "", body = body)
        assertTrue(result.contains(body))
    }

    @Test
    fun wrapArticleHtmlKeepsAnIndentedMultiLineBodyByteForByte() {
        // Regression: the document template's indentation used to be stripped with trimIndent()
        // after the body was interpolated, so a pre-formatted body whose every line is indented
        // at least as deeply as the template (8 spaces) lost that indentation too — including
        // inside <pre>, where whitespace is content.
        val body = listOf(
            "        <div>",
            "          <pre>",
            "            fun main() {",
            "                println(\"hi\")",
            "            }",
            "          </pre>",
            "        </div>",
        ).joinToString("\n")
        val result = wrapArticleHtml(theme, title = "", meta = "", body = body)
        assertTrue(result.contains(body), "body was altered:\n$result")
    }

    @Test
    fun noContentAndPlaceholderDocumentsStillStripTheTemplateIndentation() {
        val body = "<p>x</p>"
        listOf(
            wrapArticleHtml(theme, title = "", meta = "", body = body),
            articleNoContentHtml(theme, title = "t", meta = "", message = "m"),
            articlePlaceholderHtml(theme, message = "m"),
        ).forEach { document ->
            assertTrue(document.startsWith("<!doctype html>\n<html>\n<head>\n"), document)
            assertTrue(document.endsWith("\n</body>\n</html>"), document)
        }
    }

    @Test
    fun wrapArticleHtmlContainsExpectedColorsAndFontSize() {
        val customTheme = theme.copy(linkColor = 0xFFFF0000.toInt(), fontScale = 1.5f)
        val result = wrapArticleHtml(customTheme, title = "", meta = "", body = "<p>body</p>")
        assertTrue(result.contains("background-color: #ffffff !important;"))
        assertTrue(result.contains("color: #000000 !important;"))
        // The content-facing link rule stays plain (no !important) so a feed author's own
        // style="" attribute can still override it — see articleDocument's <style> comment.
        assertTrue(result.contains("a { color: #ff0000; }"))
        assertTrue(result.contains("font-size: 150% !important;"))
    }

    @Test
    fun wrapArticleHtmlComputesFontPercentForDefaultScale() {
        val result = wrapArticleHtml(theme, title = "", meta = "", body = "<p>body</p>")
        assertTrue(result.contains("font-size: 100% !important;"))
    }

    @Test
    fun wrapArticleHtmlAppliesFontScaleOnlyOnce() {
        // font-size on a percentage is relative to the parent's computed size, so body (whose
        // parent is html) must inherit rather than repeat the percentage — otherwise a 150%
        // scale would compound to 225% (150% of the already-scaled html size).
        val scaledTheme = theme.copy(fontScale = 1.5f)
        val result = wrapArticleHtml(scaledTheme, title = "", meta = "", body = "<p>body</p>")
        val htmlOnlyRule = Regex("""html\s*\{[^}]*}""").find(result)?.value
        val sharedRule = Regex("""html,\s*body\s*\{[^}]*}""").find(result)?.value
        assertTrue(htmlOnlyRule != null && htmlOnlyRule.contains("font-size: 150% !important;"))
        assertTrue(sharedRule != null && !sharedRule.contains("font-size"))
    }

    @Test
    fun wrapArticleHtmlWrapsTitleInLinkWhenUrlProvided() {
        val result = wrapArticleHtml(
            theme,
            title = "My Title",
            meta = "",
            body = "<p>body</p>",
            titleUrl = "https://example.com/article",
            titleTooltip = "Open in browser",
        )
        assertTrue(result.contains("""<h1 class="article-title"><a href="https://example.com/article" title="Open in browser">My Title</a></h1>"""))
    }

    @Test
    fun wrapArticleHtmlOmitsTitleLinkWhenUrlIsNullOrBlank() {
        val withNull = wrapArticleHtml(theme, title = "My Title", meta = "", body = "<p>body</p>", titleUrl = null)
        val withBlank = wrapArticleHtml(theme, title = "My Title", meta = "", body = "<p>body</p>", titleUrl = "")
        assertTrue(withNull.contains("""<h1 class="article-title">My Title</h1>"""))
        assertTrue(withBlank.contains("""<h1 class="article-title">My Title</h1>"""))
        assertTrue(!withNull.contains("<a "))
        assertTrue(!withBlank.contains("<a "))
    }

    @Test
    fun wrapArticleHtmlOmitsTitleLinkForNonHttpUrls() {
        val malicious = wrapArticleHtml(
            theme,
            title = "My Title",
            meta = "",
            body = "<p>body</p>",
            titleUrl = "javascript:alert(1)",
        )
        val dataUrl = wrapArticleHtml(
            theme,
            title = "My Title",
            meta = "",
            body = "<p>body</p>",
            titleUrl = "data:text/html,<script>alert(1)</script>",
        )
        val upperCaseScheme = wrapArticleHtml(
            theme,
            title = "My Title",
            meta = "",
            body = "<p>body</p>",
            titleUrl = "JAVASCRIPT:alert(1)",
        )
        assertTrue(malicious.contains("""<h1 class="article-title">My Title</h1>"""))
        assertTrue(dataUrl.contains("""<h1 class="article-title">My Title</h1>"""))
        assertTrue(upperCaseScheme.contains("""<h1 class="article-title">My Title</h1>"""))
        assertTrue(!malicious.contains("<a "))
        assertTrue(!dataUrl.contains("<a "))
        assertTrue(!upperCaseScheme.contains("<a "))
    }

    @Test
    fun wrapArticleHtmlRendersEscapedTitleAndMeta() {
        val result = wrapArticleHtml(
            theme,
            title = "A <b> & \"quoted\" title",
            meta = "Alice · 2026-07-13 09:00",
            body = "<p>body</p>",
        )
        assertTrue(result.contains("""<h1 class="article-title">A &lt;b&gt; &amp; &quot;quoted&quot; title</h1>"""))
        assertTrue(result.contains("""<div class="article-meta">Alice · 2026-07-13 09:00</div>"""))
        // The raw title must not leak through as live markup.
        assertTrue(!result.contains("<b>"))
        // Body stays raw.
        assertTrue(result.contains("<p>body</p>"))
    }

    @Test
    fun wrapArticleHtmlPutsMetaIconBeforeMeta() {
        val result = wrapArticleHtml(
            theme, title = "t", meta = "Feed · now", body = "<p>b</p>",
            metaIconUrl = "https://example.com/a.png?x=1&y=\"2\"",
        )
        assertTrue(
            result.contains(
                """<div class="article-meta"><img class="article-meta-icon" src="https://example.com/a.png?x=1&amp;y=&quot;2&quot;" alt="" onerror="this.remove()">Feed · now</div>""",
            ),
        )
        val noContent = articleNoContentHtml(theme, title = "t", meta = "Feed", message = "m", metaIconUrl = "https://example.com/a.png")
        assertTrue(noContent.contains("""<div class="article-meta"><img class="article-meta-icon" src="https://example.com/a.png""""))
    }

    @Test
    fun wrapArticleHtmlOmitsMetaIconForNonHttpOrBlankUrl() {
        for (url in listOf(null, "", "  ", "javascript:alert(1)", "data:image/png;base64,AAAA", "/favicon.ico")) {
            val result = wrapArticleHtml(theme, title = "t", meta = "Feed", body = "<p>b</p>", metaIconUrl = url)
            assertTrue(result.contains("""<div class="article-meta">Feed</div>"""), "url=$url")
        }
    }

    @Test
    fun wrapArticleHtmlOmitsMetaIconWhenThereIsNoMeta() {
        val result = wrapArticleHtml(theme, title = "t", meta = "", body = "<p>b</p>", metaIconUrl = "https://example.com/a.png")
        assertTrue(!result.contains("article-meta-icon\""))
    }

    @Test
    fun wrapArticleHtmlEmitsBaseHrefWhenUrlProvided() {
        val result = wrapArticleHtml(theme, title = "", meta = "", body = "<p>body</p>", baseUrl = "https://example.com/article/1")
        assertTrue(result.contains("""<base href="https://example.com/article/1" />"""))
    }

    @Test
    fun wrapArticleHtmlOmitsBaseHrefWhenUrlIsNullOrBlank() {
        val withNull = wrapArticleHtml(theme, title = "", meta = "", body = "<p>body</p>", baseUrl = null)
        val withBlank = wrapArticleHtml(theme, title = "", meta = "", body = "<p>body</p>", baseUrl = "")
        assertTrue(!withNull.contains("<base"))
        assertTrue(!withBlank.contains("<base"))
    }

    @Test
    fun wrapArticleHtmlEscapesBaseHrefUrl() {
        val result = wrapArticleHtml(theme, title = "", meta = "", body = "<p>body</p>", baseUrl = """https://example.com/?a=1&b="2"""")
        assertTrue(result.contains("""<base href="https://example.com/?a=1&amp;b=&quot;2&quot;" />"""))
    }

    @Test
    fun wrapArticleHtmlOmitsTitleAndMetaWhenBlank() {
        val result = wrapArticleHtml(theme, title = "", meta = "", body = "<p>body</p>")
        // The CSS rules for these classes are always present; assert the *elements* aren't emitted.
        assertTrue(!result.contains("""<h1 class="article-title">"""))
        assertTrue(!result.contains("""<div class="article-meta">"""))
    }

    @Test
    fun articleNoContentHtmlWrapsTitleInLinkWhenUrlProvided() {
        val result = articleNoContentHtml(
            theme,
            title = "My Title",
            meta = "Alice · now",
            message = "No content",
            titleUrl = "https://example.com/article",
            titleTooltip = "Open in browser",
        )
        assertTrue(result.contains("""<h1 class="article-title"><a href="https://example.com/article" title="Open in browser">My Title</a></h1>"""))
    }

    @Test
    fun wrapArticleHtmlContainsTitleLinkStyles() {
        val result = wrapArticleHtml(theme, title = "My Title", meta = "", body = "<p>body</p>", titleUrl = "https://example.com/article")
        assertTrue(
            result.contains(
                ".article-title a { color: inherit !important; text-decoration: none !important; " +
                    "cursor: pointer !important; transition: opacity 0.15s ease !important; }",
            ),
        )
        assertTrue(result.contains(".article-title a:hover { opacity: 0.7 !important; }"))
        assertTrue(result.contains(".article-title a:active { opacity: 0.5 !important; }"))
    }

    @Test
    fun articlePlaceholderHtmlRendersOnlyTheCenteredEscapedMessage() {
        val result = articlePlaceholderHtml(theme, "Select <an> article & read it")
        assertTrue(result.contains("""<div class="article-placeholder">Select &lt;an&gt; article &amp; read it</div>"""))
        assertTrue(!result.contains("""<h1 class="article-title">"""))
        assertTrue(!result.contains("""<div class="article-meta">"""))
        assertTrue(!result.contains("<an>"))
    }

    @Test
    fun articleNoContentHtmlOmitsTitleLinkForNonHttpUrls() {
        val result = articleNoContentHtml(
            theme,
            title = "My Title",
            meta = "Alice · now",
            message = "No content",
            titleUrl = "javascript:alert(1)",
        )
        assertTrue(result.contains("""<h1 class="article-title">My Title</h1>"""))
        assertTrue(!result.contains("<a "))
    }

    @Test
    fun articleNoContentHtmlRendersHeaderAboveTheEscapedNotice() {
        val result = articleNoContentHtml(theme, title = "My Title", meta = "Alice · now", message = "No <b>content</b>")
        val titleIndex = result.indexOf("""<h1 class="article-title">My Title</h1>""")
        val metaIndex = result.indexOf("""<div class="article-meta">Alice · now</div>""")
        val noticeIndex = result.indexOf("""<p class="article-notice">No &lt;b&gt;content&lt;/b&gt;</p>""")
        assertTrue(titleIndex >= 0 && metaIndex >= 0 && noticeIndex >= 0)
        assertTrue(titleIndex < metaIndex)
        assertTrue(metaIndex < noticeIndex)
        assertTrue(!result.contains("<b>content</b>"))
    }

    @Test
    fun everyDocumentPaintsTheThemeBackgroundAndFontScale() {
        val scaledTheme = theme.copy(fontScale = 1.5f)
        val documents = listOf(
            wrapArticleHtml(scaledTheme, title = "", meta = "", body = "<p>body</p>"),
            articleNoContentHtml(scaledTheme, title = "", meta = "", message = "empty"),
            articlePlaceholderHtml(scaledTheme, "placeholder"),
        )
        for (document in documents) {
            assertTrue(document.contains("background-color: #ffffff !important;"))
            assertTrue(document.contains("color: #000000 !important;"))
            assertTrue(document.contains("font-size: 150% !important;"))
        }
    }

    @Test
    fun everyDocumentSharesTheSameStyleBlock() {
        fun styleBlockOf(document: String): String {
            val start = document.indexOf("<style>")
            val end = document.indexOf("</style>") + "</style>".length
            return document.substring(start, end)
        }
        val a = styleBlockOf(wrapArticleHtml(theme, title = "", meta = "", body = "<p>body</p>"))
        val b = styleBlockOf(articleNoContentHtml(theme, title = "", meta = "", message = "empty"))
        val c = styleBlockOf(articlePlaceholderHtml(theme, "placeholder"))
        assertEquals(a, b)
        assertEquals(b, c)
    }

    @Test
    fun everyDocumentDeclaresAStyleOnlyCsp() {
        // A feed body is embedded raw below a <base href> at the article's own origin, so it can
        // load the source site's stylesheet — statically, or by appending a <link> to <head> from
        // its own script — which would then win over the reader's own <style>. Naming no URL
        // source for style-src blocks that; 'unsafe-inline' keeps this app's <style> block and the
        // body's own style="" attributes working. The directive list is asserted exactly because
        // what is *absent* matters as much as what is present: with no script-src and no
        // default-src, the body's scripts — and the SNS embeds that need them — keep running.
        val documents = listOf(
            wrapArticleHtml(theme, title = "My Title", meta = "meta", body = "<p>body</p>"),
            articleNoContentHtml(theme, title = "My Title", meta = "meta", message = "empty"),
            articlePlaceholderHtml(theme, "placeholder"),
        )
        for (document in documents) {
            val csp = Regex("""<meta http-equiv="Content-Security-Policy" content="([^"]*)" />""")
                .find(document)?.groupValues?.get(1)
            assertEquals("style-src 'unsafe-inline'", csp)
        }
    }

    @Test
    fun readerChromeRulesCarryImportant() {
        // Second line of defense behind the CSP above: an engine that ignores a meta CSP, and an
        // inline <style> the feed body carries (which 'unsafe-inline' still admits), must not be
        // able to restyle the reader's own chrome. Deliberately limited to that chrome — the
        // content-facing rules (a, img/video/iframe, table, td/th) stay plain so a feed author's
        // own style="" attribute can still override them, as it can today.
        val chromeSelectors = listOf(
            "html",
            "html, body",
            ".article-title",
            ".article-title a",
            ".article-title a:hover",
            ".article-title a:active",
            ".article-meta",
            ".article-meta-icon",
            ".article-notice",
            ".article-placeholder",
            "body.placeholder",
        )
        val rules = styleRules(wrapArticleHtml(theme, title = "My Title", meta = "meta", body = "<p>body</p>"))
        for (selector in chromeSelectors) {
            val ruleBody = assertNotNull(rules[selector], "no rule found for selector `$selector`")
            val declarations = ruleBody.split(";").map { it.trim() }.filter { it.isNotEmpty() }
            assertTrue(declarations.isNotEmpty(), "rule `$selector` has no declarations")
            for (declaration in declarations) {
                assertTrue(declaration.endsWith("!important"), "`$selector` declaration is not !important: $declaration")
            }
        }
    }

    @Test
    fun bylineFaviconCornerFollowsSharedRatio() {
        // The byline favicon is rounded in proportion to its size, like every other favicon in both UIs.
        val rules = styleRules(wrapArticleHtml(theme, title = "My Title", meta = "meta", body = "<p>body</p>"))
        val ruleBody = assertNotNull(rules[".article-meta-icon"])
        assertTrue(
            ruleBody.contains("border-radius: ${FAVICON_CORNER_RADIUS_RATIO * 100}% !important"),
            "unexpected .article-meta-icon rule: $ruleBody",
        )
    }

    /** The reader document's `<style>` rules, as selector (whitespace-normalized) → declaration block. */
    private fun styleRules(document: String): Map<String, String> {
        val style = document.substring(document.indexOf("<style>") + "<style>".length, document.indexOf("</style>"))
        return Regex("""([^{}]+)\{([^}]*)}""").findAll(style).associate { match ->
            match.groupValues[1].trim().replace(Regex("""\s+"""), " ") to match.groupValues[2]
        }
    }

    @Test
    fun escapeHtmlEscapesSpecialCharactersWithoutDoubleEscapingAmpersand() {
        assertEquals(
            "&amp;&lt;&gt;&quot;&#39;",
            escapeHtml("""&<>"'"""),
        )
        // Ampersand replaced first, so an existing entity-like sequence isn't double-escaped.
        assertEquals("a &amp;amp; b", escapeHtml("a &amp; b"))
    }

    @Test
    fun toCssHexConvertsPureWhite() {
        assertEquals("#ffffff", 0xFFFFFFFF.toInt().toCssHex())
    }

    @Test
    fun toCssHexConvertsPureBlack() {
        assertEquals("#000000", 0xFF000000.toInt().toCssHex())
    }

    @Test
    fun toCssHexConvertsPureRed() {
        assertEquals("#ff0000", 0xFFFF0000.toInt().toCssHex())
    }

    @Test
    fun toCssHexConvertsMidGray() {
        // 128 / 255 -> 0x80
        assertEquals("#808080", 0xFF808080.toInt().toCssHex())
    }

    @Test
    fun darkThemeDeclaresADarkColorScheme() {
        val darkTheme = theme.copy(surface = 0xFF000000.toInt())
        val result = wrapArticleHtml(darkTheme, title = "", meta = "", body = "<p>body</p>")
        assertTrue(result.contains("color-scheme: dark !important;"))
    }

    @Test
    fun lightThemeDeclaresALightColorScheme() {
        val lightTheme = theme.copy(surface = 0xFFFFFFFF.toInt())
        val result = wrapArticleHtml(lightTheme, title = "", meta = "", body = "<p>body</p>")
        assertTrue(result.contains("color-scheme: light !important;"))
    }

    @Test
    fun aSurfaceJustBelowTheDarkThresholdDeclaresDark() {
        // Relative luminance ~0.491 (just under the 0.5 cutoff) — pins where the boundary actually
        // sits, since pure black/white alone can't distinguish a 0.5 cutoff from e.g. 0.2 or 0.8.
        val belowThreshold = theme.copy(surface = 0xFFBABABA.toInt())
        val result = wrapArticleHtml(belowThreshold, title = "", meta = "", body = "<p>body</p>")
        assertTrue(result.contains("color-scheme: dark !important;"))
    }

    @Test
    fun aSurfaceJustAboveTheDarkThresholdDeclaresLight() {
        // Relative luminance ~0.509 (just over the 0.5 cutoff) — the other side of the same pin.
        val aboveThreshold = theme.copy(surface = 0xFFBDBDBD.toInt())
        val result = wrapArticleHtml(aboveThreshold, title = "", meta = "", body = "<p>body</p>")
        assertTrue(result.contains("color-scheme: light !important;"))
    }

    @Test
    fun aMidGraySurfaceDeclaresDarkByLuminanceNotByChannelValue() {
        // A 50%-channel gray has a relative luminance of only ~0.216 (the sRGB gamma curve is not
        // linear), so this would wrongly read as "light" if isDark compared the raw channel value
        // (0.5) against the threshold instead of the actual relative luminance.
        val midGrayTheme = theme.copy(surface = 0xFF808080.toInt())
        val result = wrapArticleHtml(midGrayTheme, title = "", meta = "", body = "<p>body</p>")
        assertTrue(result.contains("color-scheme: dark !important;"))
    }

    @Test
    fun aMaterialYouDarkSurfaceDeclaresDark() {
        val dynamicDarkTheme = theme.copy(surface = 0xFF1C1B1F.toInt()) // M3's own default dark-scheme surface
        val result = wrapArticleHtml(dynamicDarkTheme, title = "", meta = "", body = "<p>body</p>")
        assertTrue(result.contains("color-scheme: dark !important;"))
    }

    @Test
    fun aMaterialYouLightSurfaceDeclaresLight() {
        val dynamicLightTheme = theme.copy(surface = 0xFFFEF7FF.toInt()) // M3's own default light-scheme surface
        val result = wrapArticleHtml(dynamicLightTheme, title = "", meta = "", body = "<p>body</p>")
        assertTrue(result.contains("color-scheme: light !important;"))
    }

    @Test
    fun theColorSchemeDeclarationAppliesToThePlaceholderToo() {
        // articleNoContentHtml / articlePlaceholderHtml share articleDocument() with
        // wrapArticleHtml, so a dark theme must never flash a light-default placeholder either.
        val darkTheme = theme.copy(surface = 0xFF000000.toInt())
        val noContent = articleNoContentHtml(darkTheme, title = "Title", meta = "", message = "No content")
        val placeholder = articlePlaceholderHtml(darkTheme, "Select an article")
        assertTrue(noContent.contains("color-scheme: dark !important;"))
        assertTrue(placeholder.contains("color-scheme: dark !important;"))
    }

    @Test
    fun noWebkitScrollbarRulesAreEmitted() {
        // Defining any of these switches Chromium/WebKit off its overlay scrollbar and onto a
        // classic, layout-consuming one, narrowing the article body — see the comment above the
        // color-scheme declaration in articleDocument().
        val result = wrapArticleHtml(theme, title = "", meta = "", body = "<p>body</p>")
        assertFalse(result.contains("::-webkit-scrollbar"), "should not define ::-webkit-scrollbar, disabling the overlay scrollbar")
        assertFalse(result.contains("scrollbar-width"), "should not define scrollbar-width, disabling the overlay scrollbar")
        assertFalse(result.contains("scrollbar-color"), "should not define scrollbar-color, disabling the overlay scrollbar")
    }

    @Test
    fun relativeLuminanceMatchesTheSrgbDefinition() {
        assertEquals(1f, relativeLuminance(0xFFFFFFFF.toInt()), 1e-6f)
        assertEquals(0f, relativeLuminance(0xFF000000.toInt()), 1e-6f)
        // Pure primaries weigh in at exactly their Rec. 709 coefficients.
        assertEquals(0.2126f, relativeLuminance(0xFFFF0000.toInt()), 1e-4f)
        assertEquals(0.7152f, relativeLuminance(0xFF00FF00.toInt()), 1e-4f)
        assertEquals(0.0722f, relativeLuminance(0xFF0000FF.toInt()), 1e-4f)
        // The alpha channel is ignored.
        assertEquals(relativeLuminance(0xFF808080.toInt()), relativeLuminance(0x00808080), 1e-6f)
    }
}
