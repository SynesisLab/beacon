package dev.beacon.feature.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * B17 · the browser address-bar parsing rule (Browser.svelte:120-131 `address`):
 * scheme detection, local-host default (http), relative resolution against the
 * current URL, and the http/https + no-credentials validation. Table-driven —
 * every branch of the `when` plus the two rejection paths.
 */
class BrowserAddressTest {

    private fun parse(input: String, currentUrl: String = ""): String? =
        BrowserViewModel.parseAddress(input, currentUrl)

    // ── scheme present ────────────────────────────────────────────────────
    @Test
    fun `https url passes through`() =
        assertEquals("https://example.com", parse("https://example.com"))

    @Test
    fun `http url passes through`() =
        assertEquals("http://example.com/x?q=1", parse("http://example.com/x?q=1"))

    @Test
    fun `non-http scheme is rejected`() =
        assertNull(parse("mailto:foo@bar.com"))

    @Test
    fun `credentials are rejected`() =
        assertNull(parse("https://user:pass@example.com"))

    // ── host:port is NOT a scheme ─────────────────────────────────────────
    @Test
    fun `host colon port gets https by default`() =
        assertEquals("https://example.com:8080", parse("example.com:8080"))

    @Test
    fun `localhost colon port gets http`() =
        assertEquals("http://localhost:8080", parse("localhost:8080"))

    // ── no scheme ─────────────────────────────────────────────────────────
    @Test
    fun `bare host gets https`() =
        assertEquals("https://example.com", parse("example.com"))

    @Test
    fun `bare host with path gets https`() =
        assertEquals("https://example.com/a/b", parse("example.com/a/b"))

    // ── local hosts default to http ───────────────────────────────────────
    @Test
    fun `localhost defaults to http`() =
        assertEquals("http://localhost", parse("localhost"))

    @Test
    fun `loopback ip defaults to http`() =
        assertEquals("http://127.0.0.1:3000/", parse("127.0.0.1:3000/"))

    @Test
    fun `all-zeros ip defaults to http`() =
        assertEquals("http://0.0.0.0:9000", parse("0.0.0.0:9000"))

    @Test
    fun `ipv6 loopback defaults to http`() =
        assertEquals("http://[::1]:8080", parse("[::1]:8080"))

    // ── relative inputs resolve against the current URL ───────────────────
    @Test
    fun `absolute path resolves against current url`() =
        assertEquals(
            "https://example.com/path",
            parse("/path", "https://example.com/base/page"),
        )

    @Test
    fun `query-only input resolves against current url`() =
        assertEquals(
            "https://example.com/base/page?q=1",
            parse("?q=1", "https://example.com/base/page"),
        )

    @Test
    fun `fragment-only input resolves against current url`() =
        assertEquals(
            "https://example.com/base/page#frag",
            parse("#frag", "https://example.com/base/page"),
        )

    @Test
    fun `relative input without a current url is rejected`() =
        assertNull(parse("/path", ""))

    // ── malformed ─────────────────────────────────────────────────────────
    @Test
    fun `unparseable input is rejected`() =
        assertNull(parse("https://exa mple.com"))

    @Test
    fun `focused or dirty address draft survives server updates`() {
        assertEquals(
            "https://draft.example",
            addressBarSyncValue("https://draft.example", "https://server.example", focused = true, dirty = false),
        )
        assertEquals(
            "https://draft.example",
            addressBarSyncValue("https://draft.example", "https://server.example", focused = false, dirty = true),
        )
    }

    @Test
    fun `clean unfocused address resynchronizes after editing`() {
        assertEquals(
            "https://server.example/next",
            addressBarSyncValue("https://old.example", "https://server.example/next", focused = false, dirty = false),
        )
        assertEquals(
            "https://draft.example",
            addressBarSyncValue("https://draft.example", "https://server.example/next", focused = true, dirty = true),
        )
        // Losing focus clears the dirty flag; the next server update can win.
        assertEquals(
            "https://server.example/next",
            addressBarSyncValue("https://draft.example", "https://server.example/next", focused = false, dirty = false),
        )
    }
}