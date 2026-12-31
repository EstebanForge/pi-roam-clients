package xyz.actitud.piroamshell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NavGuardTest {

    private val loop = "http://127.0.0.1:7832"
    private val server = "https://zenless.tail-net.ts.net:48444"

    @Test
    fun `same app origin stays in app`() {
        assertEquals("$loop/", NavGuard.resolveInApp(loop, server, "$loop/"))
        assertEquals("$loop/w/a", NavGuard.resolveInApp(loop, server, "$loop/w/a"))
    }

    @Test
    fun `server origin is rewritten onto loopback keeping path query fragment`() {
        val link = "$server/_pi-roam/sign-in/owner/#tok%201"
        assertEquals(
            "$loop/_pi-roam/sign-in/owner/#tok%201",
            NavGuard.resolveInApp(loop, server, link),
        )
        assertEquals(
            "$loop/w/a?x=1&y=2#frag",
            NavGuard.resolveInApp(loop, server, "$server/w/a?x=1&y=2#frag"),
        )
    }

    @Test
    fun `default and explicit ports are the same origin`() {
        assertEquals(
            "$loop/x",
            NavGuard.resolveInApp(loop, "https://box.ts.net", "https://box.ts.net:443/x"),
        )
        assertEquals("https://box.ts.net", NavGuard.originOf("https://BOX.ts.net:443/"))
        assertEquals("http://box", NavGuard.originOf("http://box:80/"))
    }

    @Test
    fun `foreign hosts and schemes open externally`() {
        assertNull(NavGuard.resolveInApp(loop, server, "https://evil.example.com/phish"))
        assertNull(NavGuard.resolveInApp(loop, server, "$server.evil.example.com/"))
        assertNull(NavGuard.resolveInApp(loop, server, "http://zenless.tail-net.ts.net:48444/"))
        assertNull(NavGuard.resolveInApp(loop, server, "javascript:alert(1)"))
        assertNull(NavGuard.resolveInApp(loop, server, "file:///etc/hosts"))
        assertNull(NavGuard.resolveInApp(loop, server, "about:blank"))
    }

    @Test
    fun `junk input fails closed`() {
        assertNull(NavGuard.resolveInApp(null, server, "$server/"))
        assertNull(NavGuard.resolveInApp(loop, null, "https://other.example/"))
        assertNull(NavGuard.resolveInApp(loop, server, null))
        assertNull(NavGuard.resolveInApp(loop, server, "not a url"))
        assertNull(NavGuard.resolveInApp(loop, server, "://no-scheme"))
    }

    @Test
    fun `host case differences still match`() {
        assertEquals(
            "$loop/x",
            NavGuard.resolveInApp(loop, "https://ZENLESS.Tail-Net.ts.net:48444", "https://zenless.tail-net.ts.net:48444/x"),
        )
    }

    @Test
    fun `bare host gets https and default port`() {
        assertEquals("https://box.ts.net:48444", NavGuard.normalizeServerUrl("box.ts.net"))
        assertEquals("https://box.ts.net:48444", NavGuard.normalizeServerUrl("  BOX.ts.net/  "))
        assertEquals("https://box.ts.net:48444", NavGuard.normalizeServerUrl("https://box.ts.net"))
        assertEquals("https://box.ts.net:48444", NavGuard.normalizeServerUrl("https://box.ts.net:48444/"))
    }

    @Test
    fun `explicit port and http scheme are kept`() {
        assertEquals("https://box.ts.net:9999", NavGuard.normalizeServerUrl("box.ts.net:9999"))
        assertEquals("http://box.ts.net:8080", NavGuard.normalizeServerUrl("http://box.ts.net:8080"))
        assertEquals("https://box.ts.net:443", NavGuard.normalizeServerUrl("https://box.ts.net:443"))
    }

    @Test
    fun `unusable urls normalize to null`() {
        assertNull(NavGuard.normalizeServerUrl(""))
        assertNull(NavGuard.normalizeServerUrl("   "))
        assertNull(NavGuard.normalizeServerUrl("ftp://box.ts.net"))
        assertNull(NavGuard.normalizeServerUrl("not a url"))
    }

    @Test
    fun `notification paths stay inside the app's pages`() {
        assertEquals("/", NavGuard.safeNotificationPath("/"))
        assertEquals("/at/w/abc", NavGuard.safeNotificationPath("/at/w/abc"))
        assertEquals("/-/~inbox/1?app=pi.coding.app", NavGuard.safeNotificationPath("/-/~inbox/1?app=pi.coding.app"))
        for (bad in listOf(null, "", "//evil.example", "/at", "/other", "https://evil.example/", "/at/../../x", "pi:abc")) {
            assertNull(bad, NavGuard.safeNotificationPath(bad))
        }
    }
}
