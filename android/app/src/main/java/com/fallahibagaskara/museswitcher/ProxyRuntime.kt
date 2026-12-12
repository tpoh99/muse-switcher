package com.fallahibagaskara.museswitcher

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Authenticator
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

/**
 * Runtime half of the built-in proxy (see ProxyLogic.kt for the idea).
 *
 * AndroidX WebKit's ProxyController only accepts a bare host:port rule —
 * there is nowhere to put a proxy username/password. So the WebViews are
 * pointed at a tiny HTTP proxy on 127.0.0.1 (this process only, random
 * port) and that forwarder speaks to the user's real upstream proxy,
 * adding HTTP Basic proxy auth or doing the SOCKS5 username/password
 * handshake itself. DNS for target hosts is resolved by the upstream
 * (SOCKS5 domain form / HTTP CONNECT authority), never locally, so the
 * exit country is the proxy's country.
 *
 * Fail-closed by construction: the ProxyConfig contains exactly one
 * rule (the local forwarder) and no direct fallback, and if the
 * upstream refuses or dies the forwarder answers 502 instead of ever
 * connecting directly. While the proxy is switched on but not ready,
 * MainActivity refuses to open account pages at all.
 */
class ProxyManager(context: Context) {

    private val prefs = context.getSharedPreferences("proxy-settings", Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var server: LocalProxyServer? = null
    private var serverSettings: ProxySettings? = null

    var settings: ProxySettings = load()
        private set

    /** True when account pages may open: proxy off, or on and applied. */
    var ready: Boolean = !settings.enabled
        private set

    var statusText: String =
        if (settings.enabled) "Proxy menyala, menyiapkan…" else "Proxy mati"
        private set

    private fun load(): ProxySettings = ProxySettings(
        enabled = prefs.getBoolean("enabled", false),
        type = ProxyType.of(prefs.getString("type", null)),
        host = prefs.getString("host", "") ?: "",
        port = prefs.getInt("port", 8080),
        username = prefs.getString("username", "") ?: "",
        password = prefs.getString("password", "") ?: ""
    )

    fun save(newSettings: ProxySettings) {
        settings = newSettings.copy(host = newSettings.host.trim())
        prefs.edit()
            .putBoolean("enabled", settings.enabled)
            .putString("type", settings.type.name)
            .putString("host", settings.host)
            .putInt("port", settings.port)
            .putString("username", settings.username)
            .putString("password", settings.password)
            .apply()
    }

    /** Non-null while the proxy is on but not safely applied: the caller
     *  must not open account pages (that would leak the real IP). */
    fun gateError(): String? = if (settings.enabled && !ready) statusText else null

    private fun mainExecutor(): Executor = Executor { runnable -> mainHandler.post(runnable) }

    /**
     * Applies the current settings to every WebView in the process.
     * [onDone] runs on the main thread with (ok, message).
     */
    fun apply(onDone: (Boolean, String) -> Unit) {
        val s = settings
        if (!s.enabled) {
            stopServer()
            if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                ProxyController.getInstance().clearProxyOverride(mainExecutor(), Runnable {
                    ready = true
                    statusText = "Proxy mati — koneksi langsung"
                    onDone(true, statusText)
                })
            } else {
                ready = true
                statusText = "Proxy mati — koneksi langsung"
                onDone(true, statusText)
            }
            return
        }

        val invalid = s.validationError()
        if (invalid != null) {
            ready = false
            statusText = "Proxy belum bisa dipakai: $invalid"
            onDone(false, statusText)
            return
        }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            ready = false
            statusText = "WebView di HP ini tidak mendukung pengaturan proxy. " +
                "Demi keamanan akun tidak dibuka lewat IP asli — update Android System WebView dulu."
            onDone(false, statusText)
            return
        }

        ready = false
        statusText = "Proxy menyala, menyiapkan…"
        try {
            if (server == null || serverSettings != s) {
                stopServer()
                val started = LocalProxyServer(s.copy())
                val localPort = started.start()
                server = started
                serverSettings = s.copy()
                val config = ProxyConfig.Builder()
                    .addProxyRule("http://127.0.0.1:$localPort")
                    .build()
                ProxyController.getInstance().setProxyOverride(config, mainExecutor(), Runnable {
                    ready = true
                    statusText = "Proxy aktif · ${s.summary()}"
                    onDone(true, statusText)
                })
            } else {
                ready = true
                statusText = "Proxy aktif · ${s.summary()}"
                onDone(true, statusText)
            }
        } catch (e: Exception) {
            ready = false
            statusText = "Proxy gagal disiapkan: ${e.message ?: e.javaClass.simpleName}. " +
                "Akun tidak dibuka lewat IP asli."
            onDone(false, statusText)
        }
    }

    private fun stopServer() {
        try { server?.stop() } catch (e: Exception) { /* already down */ }
        server = null
        serverSettings = null
    }

    fun shutdown() = stopServer()

    data class IpTestResult(
        val ip: String? = null,
        val country: String? = null,
        val city: String? = null,
        val error: String? = null
    ) {
        fun describe(): String = when {
            error != null -> "Tes IP gagal: $error"
            country != null -> "IP keluar: $ip · $country" +
                (city?.takeIf { it.isNotEmpty() }?.let { " · $it" } ?: "")
            else -> "IP keluar: $ip (negara tidak terbaca)"
        }
    }

    /**
     * Blocking IP check through the upstream proxy itself (not through a
     * WebView), so the user can confirm the exit country BEFORE signing
     * in. Call from a background thread. Only runs when the user taps
     * the test button; it asks ipapi.co (fallback api.ipify.org) what
     * address the request came from.
     */
    fun testIpBlocking(s: ProxySettings): IpTestResult {
        s.validationError()?.let { return IpTestResult(error = it) }
        val proxyType = if (s.type == ProxyType.SOCKS5) Proxy.Type.SOCKS else Proxy.Type.HTTP
        val proxy = Proxy(proxyType, InetSocketAddress(s.host.trim(), s.port))
        var lastError = "tidak ada jawaban"
        synchronized(AUTH_LOCK) {
            if (s.username.isNotEmpty()) {
                Authenticator.setDefault(object : Authenticator() {
                    override fun getPasswordAuthentication(): PasswordAuthentication =
                        PasswordAuthentication(s.username, s.password.toCharArray())
                })
            }
            try {
                for (url in listOf("https://ipapi.co/json/", "https://api.ipify.org?format=json")) {
                    try {
                        val conn = URL(url).openConnection(proxy) as HttpsURLConnection
                        conn.connectTimeout = 15_000
                        conn.readTimeout = 15_000
                        conn.setRequestProperty("User-Agent", "MuseSwitcherProxyTest/1.0")
                        conn.setRequestProperty("Accept", "application/json")
                        val code = conn.responseCode
                        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                            ?.bufferedReader()?.readText().orEmpty()
                        conn.disconnect()
                        if (code !in 200..299) {
                            lastError = "HTTP $code dari layanan tes IP"
                            continue
                        }
                        val json = JSONObject(body)
                        val ip = json.optString("ip")
                        if (ip.isEmpty()) {
                            lastError = json.optString("reason").ifEmpty { "jawaban tes IP kosong" }
                            continue
                        }
                        val countryName = json.optString("country_name")
                        val countryCode = json.optString("country_code")
                        val country = when {
                            countryName.isNotEmpty() && countryCode.isNotEmpty() ->
                                "$countryName ($countryCode)"
                            countryName.isNotEmpty() -> countryName
                            countryCode.isNotEmpty() -> countryCode
                            else -> null
                        }
                        return IpTestResult(ip, country, json.optString("city").ifEmpty { null })
                    } catch (e: Exception) {
                        lastError = e.message ?: e.javaClass.simpleName
                    }
                }
            } finally {
                if (s.username.isNotEmpty()) Authenticator.setDefault(null)
            }
        }
        return IpTestResult(error = lastError)
    }

    companion object {
        private val AUTH_LOCK = Any()
    }
}

/**
 * The loopback HTTP proxy the WebViews talk to. Accepts CONNECT (https)
 * and absolute-URI (http) requests and forwards them through the
 * configured upstream. Never connects anywhere directly except to the
 * upstream proxy itself.
 */
private class LocalProxyServer(private val upstream: ProxySettings) {

    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "muse-proxy").apply { isDaemon = true }
    }

    fun start(): Int {
        val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        serverSocket = socket
        running = true
        pool.execute { acceptLoop(socket) }
        return socket.localPort
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (e: Exception) { /* already closed */ }
        pool.shutdownNow()
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            val client = try {
                socket.accept()
            } catch (e: Exception) {
                if (running) continue else return
            }
            pool.execute { handle(client) }
        }
    }

    private fun handle(client: Socket) {
        var upstreamSocket: Socket? = null
        try {
            client.soTimeout = 30_000
            val clientIn = BufferedInputStream(client.getInputStream())
            val header = readHeader(clientIn) ?: run { client.close(); return }
            val lines = header.toString(Charsets.ISO_8859_1)
                .split("\r\n", "\n").filter { it.isNotEmpty() }
            if (lines.isEmpty()) { client.close(); return }
            val requestParts = lines[0].split(' ')
            if (requestParts.size < 2) { sendError(client, 400); client.close(); return }
            val method = requestParts[0].uppercase()
            val target = requestParts[1]
            val version = requestParts.getOrElse(2) { "HTTP/1.1" }

            val isConnect = method == "CONNECT"
            val authority: Pair<String, Int>
            var originPath = "/"
            if (isConnect) {
                authority = parseAuthority(target, 443)
                    ?: run { sendError(client, 400); client.close(); return }
            } else {
                val uri = try { URI(target) } catch (e: Exception) { null }
                val host = uri?.host
                if (uri == null || host.isNullOrEmpty()) {
                    sendError(client, 400); client.close(); return
                }
                val port = if (uri.port > 0) uri.port
                    else if (uri.scheme.equals("https", true)) 443 else 80
                authority = host to port
                originPath = (uri.rawPath?.ifEmpty { "/" } ?: "/") +
                    (uri.rawQuery?.let { "?$it" } ?: "")
            }

            upstreamSocket = when (upstream.type) {
                ProxyType.HTTP -> openHttpUpstream(client, authority, isConnect, lines)
                ProxyType.SOCKS5 -> openSocksUpstream(client, authority, isConnect, lines, method, originPath, version)
            } ?: run { client.close(); return }

            val up = upstreamSocket
            up.soTimeout = 0
            client.soTimeout = 0
            val upIn = BufferedInputStream(up.getInputStream())
            // For HTTP upstream the response header was already consumed
            // from a buffered stream inside openHttpUpstream; that stream
            // is handed back via the socket's attachment slot below.
            val effectiveUpIn = pendingUpstreamInput.remove(up) ?: upIn
            relay(client, clientIn, up, effectiveUpIn)
        } catch (e: Exception) {
            try { sendError(client, 502) } catch (ignored: Exception) { /* client gone */ }
        } finally {
            try { upstreamSocket?.close() } catch (e: Exception) { /* done */ }
            try { client.close() } catch (e: Exception) { /* done */ }
        }
    }

    // Buffered streams that already hold bytes read past a response
    // header, keyed by their socket, so relay() continues from them.
    private val pendingUpstreamInput =
        java.util.Collections.synchronizedMap(java.util.WeakHashMap<Socket, InputStream>())

    private fun connectToUpstream(): Socket {
        val socket = Socket()
        socket.connect(InetSocketAddress(upstream.host.trim(), upstream.port), 15_000)
        socket.soTimeout = 30_000
        socket.tcpNoDelay = true
        return socket
    }

    private fun openHttpUpstream(
        client: Socket, authority: Pair<String, Int>,
        isConnect: Boolean, requestLines: List<String>
    ): Socket? {
        val socket = connectToUpstream()
        val out = socket.getOutputStream()
        if (isConnect) {
            val authorityText = authorityText(authority)
            val sb = StringBuilder()
            sb.append("CONNECT $authorityText HTTP/1.1\r\n")
            sb.append("Host: $authorityText\r\n")
            sb.append("Proxy-Connection: keep-alive\r\n")
            upstream.basicAuthHeader()?.let { sb.append("Proxy-Authorization: $it\r\n") }
            sb.append("\r\n")
            out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            out.flush()
            val upIn = BufferedInputStream(socket.getInputStream())
            val response = readHeader(upIn)
            val status = response?.toString(Charsets.ISO_8859_1)
                ?.lineSequence()?.firstOrNull()?.split(' ')?.getOrNull(1)?.toIntOrNull()
            if (status != 200) {
                socket.close()
                sendError(client, 502)
                return null
            }
            pendingUpstreamInput[socket] = upIn
            val ok = "HTTP/1.1 200 Connection Established\r\n\r\n"
            client.getOutputStream().write(ok.toByteArray(Charsets.ISO_8859_1))
            client.getOutputStream().flush()
            return socket
        }
        // Plain http: forward the absolute-URI request as-is, swapping in
        // our proxy credentials and dropping the client's proxy headers.
        val sb = StringBuilder()
        sb.append(requestLines[0]).append("\r\n")
        for (line in requestLines.drop(1)) {
            val name = line.substringBefore(':').trim().lowercase()
            if (name == "proxy-authorization" || name == "proxy-connection") continue
            sb.append(line).append("\r\n")
        }
        sb.append("Proxy-Connection: keep-alive\r\n")
        upstream.basicAuthHeader()?.let { sb.append("Proxy-Authorization: $it\r\n") }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        out.flush()
        return socket
    }

    private fun openSocksUpstream(
        client: Socket, authority: Pair<String, Int>, isConnect: Boolean,
        requestLines: List<String>, method: String, originPath: String, version: String
    ): Socket? {
        val socket = connectToUpstream()
        try {
            socksHandshake(socket, authority.first, authority.second)
        } catch (e: Exception) {
            socket.close()
            sendError(client, 502)
            return null
        }
        if (isConnect) {
            val ok = "HTTP/1.1 200 Connection Established\r\n\r\n"
            client.getOutputStream().write(ok.toByteArray(Charsets.ISO_8859_1))
            client.getOutputStream().flush()
        } else {
            // Rewrite to origin-form for the tunnelled connection.
            val sb = StringBuilder()
            sb.append("$method $originPath $version\r\n")
            var hasHost = false
            for (line in requestLines.drop(1)) {
                val name = line.substringBefore(':').trim().lowercase()
                if (name == "proxy-authorization" || name == "proxy-connection") continue
                if (name == "host") hasHost = true
                sb.append(line).append("\r\n")
            }
            if (!hasHost) sb.append("Host: ${authorityText(authority)}\r\n")
            sb.append("\r\n")
            val out = socket.getOutputStream()
            out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            out.flush()
        }
        return socket
    }

    /** SOCKS5 greeting + optional username/password auth + CONNECT.
     *  Hostnames go in domain form so the proxy resolves DNS. */
    private fun socksHandshake(socket: Socket, targetHost: String, targetPort: Int) {
        val out = socket.getOutputStream()
        val input = socket.getInputStream()
        val useAuth = upstream.username.isNotEmpty()
        if (useAuth) out.write(byteArrayOf(5, 2, 0, 2)) else out.write(byteArrayOf(5, 1, 0))
        out.flush()
        val greeting = readExact(input, 2)
        if (greeting[0].toInt() != 5) throw IOException("SOCKS5: bad greeting")
        when (greeting[1].toInt() and 0xFF) {
            0 -> { /* no auth */ }
            2 -> {
                val user = upstream.username.toByteArray(Charsets.UTF_8)
                val pass = upstream.password.toByteArray(Charsets.UTF_8)
                if (user.size > 255 || pass.size > 255)
                    throw IOException("SOCKS5: username/password too long")
                out.write(1)
                out.write(user.size); out.write(user)
                out.write(pass.size); out.write(pass)
                out.flush()
                val authReply = readExact(input, 2)
                if ((authReply[1].toInt() and 0xFF) != 0)
                    throw IOException("SOCKS5: username/password ditolak proxy")
            }
            else -> throw IOException("SOCKS5: metode login tidak didukung proxy")
        }

        val request = java.io.ByteArrayOutputStream()
        request.write(5); request.write(1); request.write(0)
        val ipv4 = targetHost.split('.')
        if (ipv4.size == 4 && ipv4.all { it.toIntOrNull() in 0..255 }) {
            request.write(1)
            ipv4.forEach { request.write(it.toInt()) }
        } else if (targetHost.contains(':')) {
            request.write(4)
            request.write(InetAddress.getByName(targetHost).address)
        } else {
            val hostBytes = targetHost.toByteArray(Charsets.UTF_8)
            if (hostBytes.size > 255) throw IOException("SOCKS5: hostname too long")
            request.write(3)
            request.write(hostBytes.size)
            request.write(hostBytes)
        }
        request.write((targetPort shr 8) and 0xFF)
        request.write(targetPort and 0xFF)
        out.write(request.toByteArray())
        out.flush()

        val reply = readExact(input, 4)
        if (reply[0].toInt() != 5) throw IOException("SOCKS5: bad reply")
        val rep = reply[1].toInt() and 0xFF
        if (rep != 0) throw IOException("SOCKS5: proxy menolak koneksi (kode $rep)")
        val boundLength = when (reply[3].toInt() and 0xFF) {
            1 -> 4
            4 -> 16
            3 -> readExact(input, 1)[0].toInt() and 0xFF
            else -> throw IOException("SOCKS5: bad bound address")
        }
        readExact(input, boundLength + 2)
    }

    private fun authorityText(authority: Pair<String, Int>): String =
        if (authority.first.contains(':')) "[${authority.first}]:${authority.second}"
        else "${authority.first}:${authority.second}"

    /** Reads one HTTP header block (up to and including the blank line).
     *  Byte-by-byte on a buffered stream, so bytes past the header stay
     *  buffered for relay(). Returns null on EOF/oversize. */
    private fun readHeader(input: InputStream): ByteArray? {
        val buffer = java.io.ByteArrayOutputStream()
        var matched = 0
        val terminator = byteArrayOf(13, 10, 13, 10)
        while (buffer.size() < 65_536) {
            val b = input.read()
            if (b < 0) return if (buffer.size() == 0) null else buffer.toByteArray()
            buffer.write(b)
            matched = if (b.toByte() == terminator[matched]) matched + 1
                else if (b == 13) 1 else 0
            if (matched == 4) return buffer.toByteArray()
            // Tolerate bare-LF headers.
            val bytes = buffer.toByteArray()
            if (bytes.size >= 2 && bytes[bytes.size - 2] == 10.toByte() &&
                bytes[bytes.size - 1] == 10.toByte()
            ) return bytes
        }
        return null
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        val bytes = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(bytes, offset, count - offset)
            if (read < 0) throw IOException("Koneksi proxy terputus")
            offset += read
        }
        return bytes
    }

    private fun relay(client: Socket, clientIn: InputStream, upstreamSocket: Socket, upstreamIn: InputStream) {
        pool.execute {
            try {
                copy(upstreamIn, client.getOutputStream())
            } catch (e: Exception) { /* tunnel closed */ }
            try { client.shutdownOutput() } catch (e: Exception) { /* done */ }
        }
        try {
            copy(clientIn, upstreamSocket.getOutputStream())
        } catch (e: Exception) { /* tunnel closed */ }
        try { upstreamSocket.shutdownOutput() } catch (e: Exception) { /* done */ }
    }

    private fun copy(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(16_384)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
            output.flush()
        }
    }

    private fun sendError(client: Socket, code: Int) {
        val text = if (code == 400) "Bad Request" else "Bad Gateway"
        val body = "Proxy bawaan Muse Switcher: koneksi lewat proxy gagal. " +
            "Periksa pengaturan proxy, lalu coba lagi. Koneksi langsung tidak dipakai."
        val response = "HTTP/1.1 $code $text\r\n" +
            "Content-Type: text/plain; charset=utf-8\r\n" +
            "Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n" +
            "Connection: close\r\n\r\n" + body
        val out = client.getOutputStream()
        out.write(response.toByteArray(Charsets.UTF_8))
        out.flush()
    }
}
