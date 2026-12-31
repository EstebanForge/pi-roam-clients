package xyz.actitud.piroamshell

import java.net.URI

// The WebView keeps file, mic and clipboard access attached to the page,
// so navigation is jailed to the configured server. Absolute links to the
// server itself are rewritten onto the loopback origin so the WebView
// keeps one stable origin (localStorage holds the Pi Roam sign-in token).
object NavGuard {

    /** Port Pi Roam's tailscale serve listens on when the user omits one. */
    const val DEFAULT_SERVER_PORT = 48444

    /**
     * Turns user input into a server origin: bare hosts get https, and a
     * missing port becomes [DEFAULT_SERVER_PORT]. Null when unusable.
     */
    fun normalizeServerUrl(raw: String?): String? {
        val text = raw?.trim()?.trimEnd('/') ?: return null
        if (text.isEmpty()) return null
        val hasScheme = text.contains("://")
        if (hasScheme && !text.startsWith("http://") && !text.startsWith("https://")) return null
        val withScheme = if (hasScheme) text else "https://$text"
        val u = uri(withScheme) ?: return null
        val scheme = u.scheme?.lowercase() ?: return null
        if (scheme != "https" && scheme != "http") return null
        val host = u.host?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        val port = if (u.port != -1) u.port else DEFAULT_SERVER_PORT
        return "$scheme://$host:$port"
    }

    /** scheme://host[:port] in lowercase, or null when unparseable. */
    fun originOf(raw: String?): String? {
        val u = uri(raw) ?: return null
        val scheme = u.scheme?.lowercase() ?: return null
        if (scheme != "https" && scheme != "http") return null
        val host = u.host?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        val port = effectivePort(scheme, u.port)
        val default = if (scheme == "https") 443 else 80
        return if (port == default) "$scheme://$host" else "$scheme://$host:$port"
    }

    fun sameOrigin(a: String?, b: String?): Boolean {
        val oa = originOf(a) ?: return false
        val ob = originOf(b) ?: return false
        return oa == ob
    }

    /**
     * Returns the URL the WebView should load for [url], or null when the
     * link belongs to another host and must open in the browser.
     * A link on the configured server origin is rewritten onto [appOrigin],
     * keeping its path, query and fragment.
     */
    fun resolveInApp(appOrigin: String?, serverOrigin: String?, url: String?): String? {
        val target = uri(url) ?: return null
        val scheme = target.scheme?.lowercase() ?: return null
        if (scheme != "https" && scheme != "http") return null
        if (sameOrigin(url, appOrigin)) return url
        if (serverOrigin != null && sameOrigin(url, serverOrigin)) {
            val base = appOrigin?.trimEnd('/') ?: return null
            return base + relativePart(target)
        }
        return null
    }

    /**
     * The in-app path a pressed notification may open: `/`, `/at/…` or `/-/…`. Never an absolute address, a
     * protocol-relative one or another page of Pi.
     */
    fun safeNotificationPath(go: String?): String? {
        if (go == null || go.isEmpty()) return null
        if (go == "/") return go
        if (!go.startsWith("/at/") && !go.startsWith("/-/")) return null
        if (go.contains("\\") || go.contains("//") || go.split('/').any { it == ".." || it == "." }) return null
        return go
    }

    /** Path, query and fragment of an absolute URI, still percent-encoded. */
    fun relativePart(target: URI): String {
        val sb = StringBuilder(target.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
        target.rawQuery?.let { sb.append('?').append(it) }
        target.rawFragment?.let { sb.append('#').append(it) }
        return sb.toString()
    }

    private fun uri(raw: String?): URI? =
        runCatching { URI(raw ?: "") }.getOrNull()

    private fun effectivePort(scheme: String, port: Int): Int =
        if (port == -1) (if (scheme == "https") 443 else 80) else port
}
