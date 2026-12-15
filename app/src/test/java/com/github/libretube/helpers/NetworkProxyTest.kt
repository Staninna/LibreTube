package com.github.libretube.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI

class NetworkProxyTest {
    private fun parse(
        enabled: Boolean = true,
        type: String = NetworkProxy.TYPE_HTTP,
        host: String = "proxy.example.com",
        port: String = "8080",
        username: String = "",
        password: String = ""
    ) = NetworkProxy.parse(enabled, type, host, port, username, password)

    @Test
    fun offOrIncompleteMeansDirect() {
        assertNull(parse(enabled = false))
        assertNull(parse(host = " "))
        assertNull(parse(host = "http://proxy.example.com"))
        assertNull(parse(port = ""))
        assertNull(parse(port = "0"))
        assertNull(parse(port = "65536"))
        assertNull(parse(port = "80a"))
    }

    @Test
    fun readsTypeHostPortAndLogin() {
        val config = parse(type = NetworkProxy.TYPE_SOCKS, host = " 1.2.3.4 ", port = " 1080 ", username = " me ", password = " pw ")!!
        assertEquals(Proxy.Type.SOCKS, config.type)
        assertEquals("1.2.3.4", config.host)
        assertEquals(1080, config.port)
        assertEquals("me", config.username)
        assertEquals(" pw ", config.password)
        assertEquals(Proxy.Type.HTTP, parse(type = "unknown")!!.type)
        assertEquals("::1", parse(host = "[::1]")!!.host)
    }

    @Test
    fun localAddressesBypassTheProxy() {
        val config = parse()
        assertEquals(listOf(Proxy.NO_PROXY), NetworkProxy.select(config, URI("http://127.0.0.1:8080/x")))
        assertEquals(listOf(Proxy.NO_PROXY), NetworkProxy.select(config, URI("http://localhost/x")))
        assertEquals(listOf(Proxy.NO_PROXY), NetworkProxy.select(config, URI("http://[::1]/x")))
        assertEquals(listOf(Proxy.NO_PROXY), NetworkProxy.select(null, URI("https://www.youtube.com/")))
    }

    @Test
    fun youtubeGoesThroughTheProxy() {
        val proxy = NetworkProxy.select(parse(), URI("https://rr1---sn-abc.googlevideo.com/videoplayback")).single()
        assertEquals(Proxy.Type.HTTP, proxy.type())
        val address = proxy.address() as InetSocketAddress
        assertEquals("proxy.example.com", address.hostString)
        assertEquals(8080, address.port)
    }
}
