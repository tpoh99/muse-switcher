package com.fallahibagaskara.museswitcher

import java.util.Base64

/**
 * Built-in proxy settings (tpoh99 fork addition).
 *
 * The user supplies their own upstream proxy endpoint — for example a
 * residential proxy from Ghost Proxies (host:port:username:password) —
 * and the app routes every account WebView through it, so signing in to
 * muse.ai from a region where Muse has not launched looks like it comes
 * from the proxy's country (Singapore / Japan / US) without running a
 * separate VPN app. No proxy server is bundled and no third-party VPN
 * app's servers are used: without the user's own endpoint there is
 * nothing to connect to.
 *
 * This file is pure Kotlin (no Android types) so the parsing rules are
 * unit-testable on the JVM. The Android runtime half (local forwarder,
 * ProxyController, IP test) lives in ProxyRuntime.kt.
 */

enum class ProxyType(val label: String) {
    HTTP("HTTP"),
    SOCKS5("SOCKS5");

    companion object {
        fun of(s: String?): ProxyType =
            values().firstOrNull { it.name == s } ?: HTTP
    }
}

data class ProxySettings(
    var enabled: Boolean = false,
    var type: ProxyType = ProxyType.HTTP,
    var host: String = "",
    var port: Int = 8080,
    var username: String = "",
    var password: String = ""
) {
    /** Indonesian, user-facing; null means the settings are usable. */
    fun validationError(): String? {
        val h = host.trim()
        if (h.isEmpty()) return "Host proxy masih kosong."
        if (h.any { it.isWhitespace() } || h.contains('/') || h.contains('@'))
            return "Host proxy tidak valid: isi nama host saja, tanpa http:// dan tanpa port."
        if (!HOST_REGEX.matches(h))
            return "Host proxy tidak valid. Contoh: gate.ghostproxies.net"
        if (port !in 1..65535) return "Port proxy harus antara 1 dan 65535."
        if (username.isEmpty() && password.isNotEmpty())
            return "Password diisi tapi username kosong."
        return null
    }

    /** Safe to show on screen / in logs: never includes the password. */
    fun summary(): String =
        "${type.label} ${host.trim()}:$port" +
            if (username.isNotEmpty()) " · user $username" else ""

    fun basicAuthHeader(): String? {
        if (username.isEmpty()) return null
        val raw = "$username:$password".toByteArray(Charsets.UTF_8)
        return "Basic " + Base64.getEncoder().encodeToString(raw)
    }

    companion object {
        private val HOST_REGEX =
            Regex("""(\[[0-9A-Fa-f:]+\])|([A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)(\.[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)*""")

        /**
         * Parses a pasted endpoint in the shapes proxy providers hand out:
         *   host:port
         *   host:port:username:password        (Ghost Proxies style)
         *   username:password@host:port
         *   http://username:password@host:port
         *   socks5://username:password@host:port
         * Returns null when the text is none of those. The returned
         * settings are disabled; the caller decides when to switch on.
         */
        fun parseEndpoint(text: String, defaultType: ProxyType = ProxyType.HTTP): ProxySettings? {
            var rest = text.trim()
            if (rest.isEmpty()) return null
            var type = defaultType

            val schemeEnd = rest.indexOf("://")
            if (schemeEnd > 0) {
                when (rest.substring(0, schemeEnd).lowercase()) {
                    "http", "https" -> type = ProxyType.HTTP
                    "socks", "socks5", "socks5h" -> type = ProxyType.SOCKS5
                    else -> return null
                }
                rest = rest.substring(schemeEnd + 3)
            }
            // Drop any path a provider appended; it is never part of the endpoint.
            rest = rest.substringBefore('/')
            if (rest.isEmpty()) return null

            var username = ""
            var password = ""
            val at = rest.lastIndexOf('@')
            if (at >= 0) {
                val userInfo = rest.substring(0, at)
                rest = rest.substring(at + 1)
                val colon = userInfo.indexOf(':')
                if (colon >= 0) {
                    username = percentDecode(userInfo.substring(0, colon))
                    password = percentDecode(userInfo.substring(colon + 1))
                } else {
                    username = percentDecode(userInfo)
                }
            }

            val parts = rest.split(':')
            // host:port:username:password — only when there was no @ form.
            if (at < 0 && parts.size >= 4 && parts[1].toIntOrNull() != null) {
                username = parts[2]
                password = parts.drop(3).joinToString(":")
                return build(type, parts[0], parts[1], username, password)
            }
            if (parts.size != 2) return null
            return build(type, parts[0], parts[1], username, password)
        }

        private fun build(
            type: ProxyType, host: String, portText: String,
            username: String, password: String
        ): ProxySettings? {
            val port = portText.trim().toIntOrNull() ?: return null
            val settings = ProxySettings(
                enabled = false, type = type, host = host.trim(), port = port,
                username = username, password = password
            )
            return if (settings.validationError() == null) settings else null
        }

        /** Decodes %XX escapes without turning '+' into a space (proxy
         *  usernames legitimately contain '+'). */
        private fun percentDecode(s: String): String {
            if (!s.contains('%')) return s
            val out = StringBuilder()
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '%' && i + 2 < s.length) {
                    val hex = s.substring(i + 1, i + 3).toIntOrNull(16)
                    if (hex != null) {
                        out.append(hex.toChar()); i += 3; continue
                    }
                }
                out.append(c); i++
            }
            return out.toString()
        }
    }
}

/** Splits a CONNECT authority ("host:443", "[::1]:443") into host + port. */
fun parseAuthority(authority: String, defaultPort: Int): Pair<String, Int>? {
    val a = authority.trim()
    if (a.isEmpty()) return null
    if (a.startsWith("[")) {
        val close = a.indexOf(']')
        if (close < 0) return null
        val host = a.substring(1, close)
        val rest = a.substring(close + 1)
        val port = if (rest.startsWith(":")) rest.substring(1).toIntOrNull() ?: return null
            else defaultPort
        return if (host.isEmpty() || port !in 1..65535) null else host to port
    }
    val colon = a.lastIndexOf(':')
    if (colon < 0) return a to defaultPort
    val host = a.substring(0, colon)
    val port = a.substring(colon + 1).toIntOrNull() ?: return null
    return if (host.isEmpty() || port !in 1..65535) null else host to port
}
