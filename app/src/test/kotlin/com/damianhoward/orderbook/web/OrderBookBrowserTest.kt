package com.damianhoward.orderbook.web

import com.damianhoward.marketdata.cache.QuoteCache
import com.damianhoward.marketdata.model.Instrument
import com.damianhoward.marketdata.model.Quote
import com.damianhoward.marketdata.source.QuoteSource
import com.damianhoward.marketdata.source.QuoteUnavailable
import com.damianhoward.orderbook.market.MarketSession
import com.damianhoward.orderbook.quote.QuoteSeed
import com.microsoft.playwright.Browser
import com.microsoft.playwright.Page
import com.microsoft.playwright.Playwright
import com.microsoft.playwright.Route
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.math.BigDecimal
import java.time.Instant
import java.util.regex.Pattern

/**
 * The live site in a headless Chromium over a real [WebServer]: the SSE stream, the order ticket
 * and the symbol picker, driven the way a visitor drives them. [WebServerTest] pins the HTTP
 * contract; this pins `app.js` holding up its end of it, so a renamed snapshot field or a broken
 * stream handler fails CI instead of the public page.
 *
 * A fresh server per test: submitting orders changes the book, and each journey starts from the
 * book a first visitor would see.
 *
 * Pages load under the Content-Security-Policy the reverse proxy adds in production. The server does
 * not send it, so without this a page the policy breaks would still pass here.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OrderBookBrowserTest {
    // AAPL (the page's default) and MSFT resolve; anything else fails like an unknown ticker.
    private val quoteSource =
        QuoteSource { symbol ->
            if (symbol !in setOf("AAPL", "MSFT")) throw QuoteUnavailable("no such symbol: $symbol")
            Quote(
                instrument = Instrument(symbol, "$symbol Inc.", "USD", "NasdaqGS"),
                last = BigDecimal("100.00"),
                previousClose = BigDecimal("99.00"),
                dayHigh = BigDecimal("101.00"),
                dayLow = BigDecimal("98.50"),
                asOf = Instant.parse("2026-07-15T20:00:00Z"),
                marketOpen = false,
            )
        }
    private lateinit var registry: SessionRegistry
    private lateinit var server: WebServer
    private lateinit var playwright: Playwright
    private lateinit var browser: Browser

    @BeforeAll
    fun launch() {
        playwright = Playwright.create()
        browser = playwright.chromium().launch()
    }

    @AfterAll
    fun close() {
        browser.close()
        playwright.close()
    }

    @BeforeEach
    fun start() {
        val quotes = QuoteCache(quoteSource)
        // Same wiring as main(), so the page's frames come from the market's real push path.
        registry =
            SessionRegistry { symbol ->
                val cached = quotes.refresh(symbol) ?: throw UnknownSymbolException(symbol)
                val broadcaster = SseBroadcaster()
                val session = MarketSession(seed = QuoteSeed.around(cached.quote), depth = DepthBroadcast(broadcaster))
                broadcaster.startHeartbeat()
                ManagedSession(session, broadcaster)
            }
        server = WebServer(registry, quotes, WebAssets.load(), port = 0)
        server.start()
    }

    @AfterEach
    fun stop() {
        server.stop()
        registry.close()
    }

    private fun open(query: String = ""): Page {
        val page = browser.newContext(Browser.NewContextOptions().setViewportSize(1440, 900)).newPage()
        page.route("**/*", ::servePolicy)
        page.navigate("http://127.0.0.1:${server.boundPort}/$query")
        return page
    }

    // Only the document: a policy governs the page it arrives on, and fetching the SSE stream here would
    // wait for a response that never ends.
    private fun servePolicy(route: Route) {
        if (route.request().resourceType() != "document") {
            route.resume()
            return
        }
        val response = route.fetch()
        route.fulfill(
            Route
                .FulfillOptions()
                .setResponse(response)
                .setHeaders(response.headers() + ("content-security-policy" to PRODUCTION_POLICY)),
        )
    }

    private fun barWidths(
        page: Page,
        side: String,
    ): List<Double> = page.locator("#$side .row .bar").all().map { checkNotNull(it.boundingBox()).width }

    private fun live(
        page: Page,
        book: String = "#bids .row",
    ) {
        assertThat(page.locator("#connlbl")).hasText("live")
        assertThat(page.locator(book).first()).isVisible()
    }

    @Test
    fun `streams the book on load and primes the ticket from the best bid`() {
        val page = open()
        live(page)
        assertThat(page.locator("#asks .row").first()).isVisible()
        assertThat(page.locator("#st-bid")).not().hasText("—")
        assertThat(page.locator("#price")).hasValue(checkNotNull(page.locator("#st-bid").textContent()))
        assertThat(page.locator("#tape")).hasText("no trades yet")
    }

    @Test
    fun `depth bars grow away from the spread, and the deepest level fills its row`() {
        val page = open()
        live(page)
        val asks = barWidths(page, "asks").reversed() // displayed worst-first
        val bids = barWidths(page, "bids")

        for (side in listOf(asks, bids)) {
            assertTrue(side.first() > 0.0) { "best level has no bar: $side" }
            assertTrue(side.zipWithNext().all { (nearer, further) -> nearer < further }) { "bars do not grow: $side" }
        }
        val rowWidth = checkNotNull(page.locator("#bids .row").first().boundingBox()).width
        assertEquals(rowWidth, maxOf(asks.last(), bids.last()), 1.0)
    }

    @Test
    fun `the ladder view sets bids left and asks right of one descending price column`() {
        val page = open()
        live(page)
        assertThat(page.locator("#ladder-view")).isHidden()
        page.locator("#view-ladder").click()

        assertThat(page.locator("#ladder-view")).isVisible()
        assertThat(page.locator("#depth-view")).isHidden()
        assertThat(page).hasURL(Pattern.compile("view=ladder"))

        val prices = page.locator("#dom .px").allTextContents().map { it.toDouble() }
        assertTrue(prices.zipWithNext().all { (higher, lower) -> higher > lower }) { "not descending: $prices" }
        assertThat(page.locator("#dom .dom-row.ask").last().locator(".px"))
            .hasText(checkNotNull(page.locator("#st-ask").textContent()))
        val bestBid = page.locator("#dom .dom-row.bid").first()
        assertThat(bestBid.locator(".px")).hasText(checkNotNull(page.locator("#st-bid").textContent()))

        val priceBox = checkNotNull(bestBid.locator(".px").boundingBox())
        val bidBar = checkNotNull(bestBid.locator(".bar").boundingBox())
        val askBar = checkNotNull(page.locator("#dom .dom-row.ask .bar").last().boundingBox())
        assertTrue(bidBar.width > 0.0 && askBar.width > 0.0) { "bars not drawn: $bidBar $askBar" }
        assertTrue(bidBar.x + bidBar.width <= priceBox.x + 1.0) { "bid bar is not left of the price" }
        assertTrue(askBar.x >= priceBox.x + priceBox.width - 1.0) { "ask bar is not right of the price" }
    }

    @Test
    fun `the ladder view opens from its link, marks the last trade, and survives a symbol switch`() {
        val page = open("?view=ladder")
        live(page, book = "#dom .dom-row")
        assertThat(page.locator("#dom .last")).hasCount(0)
        val bestBid = checkNotNull(page.locator("#st-bid").textContent())

        page.locator("#sell").click()
        page.locator("#price").fill(bestBid)
        page.locator("#size").fill("1")
        page.locator("#submit").click()
        assertThat(page.locator("#dom .last .px")).hasText(bestBid)

        page.locator("#symbol-input").fill("msft")
        page.locator("#symbol-input").press("Enter")
        assertThat(page).hasURL(Pattern.compile("symbol=MSFT"))
        assertThat(page).hasURL(Pattern.compile("view=ladder"))
        assertThat(page.locator("#dom .dom-row").first()).isVisible()
    }

    @Test
    fun `a sell at the best bid fills, and the fill reaches the tape and the last price`() {
        val page = open()
        live(page)
        val bestBid = checkNotNull(page.locator("#st-bid").textContent())

        page.locator("#sell").click()
        assertThat(page.locator("#sell")).hasAttribute("aria-pressed", "true")
        page.locator("#price").fill(bestBid)
        page.locator("#size").fill("1")
        assertThat(page.locator("#submit")).hasText("Sell 1 @ $bestBid")
        page.locator("#submit").click()

        assertThat(page.locator("#result")).hasText("✓ 1 fill")
        assertThat(page.locator("#tape .trow").first().locator(".ts")).hasText("SELL")
        assertThat(page.locator("#tape .trow").first().locator(".tp")).hasText(bestBid)
        assertThat(page.locator("#st-last")).hasText(bestBid)
    }

    @Test
    fun `a bad size is refused with the server's reason`() {
        val page = open()
        live(page)
        page.locator("#size").fill("0")
        page.locator("#submit").click()
        assertThat(page.locator("#result")).hasClass(Pattern.compile("\\berr\\b"))
        assertThat(page.locator("#result")).containsText("✕")
        assertThat(page.locator("#tape")).hasText("no trades yet")
    }

    @Test
    fun `an unknown symbol is refused and the current book stays connected`() {
        val page = open()
        live(page)
        page.locator("#symbol-input").fill("ZZZZ")
        page.locator("#symbol-input").press("Enter")

        assertThat(page.locator("#result")).containsText("✕")
        assertThat(page).not().hasURL(Pattern.compile("symbol=ZZZZ"))
        assertThat(page.locator("#connlbl")).hasText("live")
    }

    @Test
    fun `switching symbol moves the page to the new instrument`() {
        val page = open()
        live(page)
        page.locator("#symbol-input").fill("msft")
        page.locator("#symbol-input").press("Enter")

        assertThat(page).hasURL(Pattern.compile("symbol=MSFT"))
        assertThat(page.locator("#symbol-input")).hasValue("MSFT")
        assertThat(page.locator("#eyebrow")).containsText("MSFT Inc.")
        live(page)
    }

    @Test
    fun `embedded in the desk, the site's own chrome is hidden`() {
        val page = open("?embed=1")
        live(page)
        assertThat(page.locator(".topbar")).isHidden()
        assertThat(page.locator(".statusbar")).isHidden()
    }

    private companion object {
        // Mirrors the header in estate-infra's hosts/box1/Caddyfile.
        const val PRODUCTION_POLICY =
            "default-src 'self'; base-uri 'none'; object-src 'none'; form-action 'self'; " +
                "frame-src 'self'; frame-ancestors 'self'"
    }
}
