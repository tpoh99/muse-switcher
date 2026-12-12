package com.fallahibagaskara.museswitcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyLogicTest {

    @Test
    fun parsesGhostStyleEndpoint() {
        val s = ProxySettings.parseEndpoint(
            "gate.ghostproxies.net:8080:res-jp-user:s3cret"
        )
        assertNotNull(s)
        assertEquals(ProxyType.HTTP, s!!.type)
        assertEquals("gate.ghostproxies.net", s.host)
        assertEquals(8080, s.port)
        assertEquals("res-jp-user", s.username)
        assertEquals("s3cret", s.password)
    }

    @Test
    fun parsesPasswordContainingColons() {
        val s = ProxySettings.parseEndpoint("proxy.example.com:3128:user:p:a:ss")
        assertNotNull(s)
        assertEquals("p:a:ss", s!!.password)
    }

    @Test
    fun parsesUserInfoForm() {
        val s = ProxySettings.parseEndpoint("user:pass@proxy.example.com:8080")
        assertNotNull(s)
        assertEquals("proxy.example.com", s!!.host)
        assertEquals("user", s.username)
        assertEquals("pass", s.password)
    }

    @Test
    fun parsesSocksScheme() {
        val s = ProxySettings.parseEndpoint("socks5://user:pass@proxy.example.com:1080")
        assertNotNull(s)
        assertEquals(ProxyType.SOCKS5, s!!.type)
        assertEquals(1080, s.port)
    }

    @Test
    fun parsesHostPortOnly() {
        val s = ProxySettings.parseEndpoint("proxy.example.com:8080")
        assertNotNull(s)
        assertEquals("", s!!.username)
        assertNull(s.basicAuthHeader())
    }

    @Test
    fun rejectsGarbage() {
        assertNull(ProxySettings.parseEndpoint(""))
        assertNull(ProxySettings.parseEndpoint("bukan endpoint"))
        assertNull(ProxySettings.parseEndpoint("host:portbukanangka"))
        assertNull(ProxySettings.parseEndpoint("ftp://user:pass@host:21"))
        assertNull(ProxySettings.parseEndpoint("host:99999"))
    }

    @Test
    fun basicAuthHeaderIsEncoded() {
        val s = ProxySettings(username = "user", password = "pass")
        // base64("user:pass")
        assertEquals("Basic dXNlcjpwYXNz", s.basicAuthHeader())
    }

    @Test
    fun summaryNeverShowsPassword() {
        val s = ProxySettings(host = "proxy.example.com", port = 8080,
            username = "user", password = "s3cret")
        assertTrue(s.summary().contains("proxy.example.com:8080"))
        assertTrue(!s.summary().contains("s3cret"))
    }

    @Test
    fun validationCatchesBadHostAndPort() {
        assertNotNull(ProxySettings(host = "", port = 8080).validationError())
        assertNotNull(ProxySettings(host = "http://x.com", port = 8080).validationError())
        assertNotNull(ProxySettings(host = "x.com", port = 0).validationError())
        assertNull(ProxySettings(host = "gate.ghostproxies.net", port = 8080).validationError())
    }

    @Test
    fun parsesConnectAuthority() {
        assertEquals("muse.ai" to 443, parseAuthority("muse.ai:443", 443))
        assertEquals("muse.ai" to 443, parseAuthority("muse.ai", 443))
        assertEquals("::1" to 8443, parseAuthority("[::1]:8443", 443))
        assertNull(parseAuthority("muse.ai:bukanangka", 443))
        assertNull(parseAuthority("", 443))
    }
}
