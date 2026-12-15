package com.github.libretube.helpers

import com.github.libretube.helpers.ProxyRotation.Companion.DIRECT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.PrivateContentException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException
import java.io.IOException
import java.net.Proxy

class ProxyRotationTest {
    private val hour = 3_600_000L
    private val a = ProxyEntry(Proxy.Type.HTTP, "1.1.1.1", 8001)
    private val b = ProxyEntry(Proxy.Type.HTTP, "2.2.2.2", 8002)
    private val c = ProxyEntry(Proxy.Type.HTTP, "3.3.3.3", 8003)
    private val rotation = ProxyRotation(listOf(a, b, c), directRetryMillis = hour, proxyCooldownMillis = 6 * hour)

    @Test
    fun readsUrlLines() {
        assertEquals(
            ProxyEntry(Proxy.Type.HTTP, "0.0.0.0", 9999, "username", "password"),
            ProxyEntry.parse("http://username:password@0.0.0.0:9999/")
        )
        assertEquals(
            ProxyEntry(Proxy.Type.SOCKS, "proxy.example.com", 1080, "me", "p@ss:w+rd"),
            ProxyEntry.parse("  socks5://me:p%40ss%3Aw+rd@proxy.example.com:1080  ")
        )
        assertEquals(Proxy.Type.SOCKS, ProxyEntry.parse("socks5h://h:1")!!.type)
        assertEquals("::1", ProxyEntry.parse("http://[::1]:8080")!!.host)
        assertEquals(ProxyEntry(Proxy.Type.HTTP, "h", 80), ProxyEntry.parse("http://h:80"))
    }

    @Test
    fun readsWebshareLines() {
        assertEquals(
            ProxyEntry(Proxy.Type.HTTP, "45.1.2.3", 6000, "user", "pa:ss"),
            ProxyEntry.parse("45.1.2.3:6000:user:pa:ss")
        )
        assertEquals(ProxyEntry(Proxy.Type.HTTP, "45.1.2.3", 6000), ProxyEntry.parse("45.1.2.3:6000"))
    }

    @Test
    fun rejectsBadLines() {
        assertNull(ProxyEntry.parse("http://host"))
        assertNull(ProxyEntry.parse("http://host:0"))
        assertNull(ProxyEntry.parse("https://host:443"))
        assertNull(ProxyEntry.parse("ftp://host:21"))
        assertNull(ProxyEntry.parse("host:port"))
        assertNull(ProxyEntry.parse("host:80:user"))
        assertNull(ProxyEntry.parse("just text"))
    }

    @Test
    fun readsAListSkippingCommentsAndRepeats() {
        val text = """
            # my proxies
            http://u:p@1.1.1.1:8001

            1.1.1.1:8001:u:p
            nonsense
            2.2.2.2:8002
        """.trimIndent()
        assertEquals(listOf("1.1.1.1:8001", "2.2.2.2:8002"), ProxyEntry.parseList(text).map { it.key })
        assertEquals(1, ProxyEntry.countInvalid(text))
    }

    @Test
    fun ownIpComesFirst() {
        assertEquals(DIRECT, rotation.choose(DIRECT, emptyMap(), 0))
        assertEquals(DIRECT, rotation.choose(b.key, emptyMap(), 0))
    }

    @Test
    fun blockedOwnIpMovesToTheFirstFreeProxyAndBackAfterTheWait() {
        val blocked = mapOf(DIRECT to rotation.blockUntil(DIRECT, 0))
        assertEquals(a.key, rotation.choose(DIRECT, blocked, 0))
        assertEquals(a.key, rotation.choose(a.key, blocked, hour - 1))
        assertEquals(DIRECT, rotation.choose(a.key, blocked, hour))
    }

    @Test
    fun blockedProxyMovesToTheNextOneRoundRobin() {
        val blocked = mapOf(DIRECT to 10 * hour, b.key to 6 * hour)
        assertEquals(c.key, rotation.choose(b.key, blocked, 0))
        val moreBlocked = blocked + (c.key to 6 * hour)
        assertEquals(a.key, rotation.choose(c.key, moreBlocked, 0))
    }

    @Test
    fun staysOnAWorkingProxy() {
        val blocked = mapOf(DIRECT to 10 * hour)
        assertEquals(b.key, rotation.choose(b.key, blocked, 0))
    }

    @Test
    fun everythingBlockedTakesTheOneFreeSoonest() {
        val blocked = mapOf(DIRECT to 5 * hour, a.key to 3 * hour, b.key to 2 * hour, c.key to 4 * hour)
        assertEquals(b.key, rotation.choose(a.key, blocked, 0))
    }

    @Test
    fun proxiesOnlyNeverUsesTheOwnIp() {
        val only = ProxyRotation(listOf(a, b), directRetryMillis = null, proxyCooldownMillis = 6 * hour)
        assertEquals(a.key, only.choose(DIRECT, emptyMap(), 0))
        val blocked = mapOf(a.key to 2 * hour, b.key to 3 * hour)
        assertEquals(a.key, only.choose(b.key, blocked, 0))
    }

    @Test
    fun noProxiesMeansOwnIp() {
        val none = ProxyRotation(emptyList(), directRetryMillis = null, proxyCooldownMillis = hour)
        assertEquals(DIRECT, none.choose(DIRECT, mapOf(DIRECT to hour), 0))
    }

    @Test
    fun blockLengths() {
        assertEquals(100 + hour, rotation.blockUntil(DIRECT, 100))
        assertEquals(100 + 6 * hour, rotation.blockUntil(a.key, 100))
    }

    @Test
    fun localAddressesAreLocal() {
        assertTrue(isLocalHost("127.0.0.1"))
        assertTrue(isLocalHost("localhost"))
        assertTrue(isLocalHost("[::1]"))
        assertFalse(isLocalHost("www.youtube.com"))
    }

    @Test
    fun recognisesIpBlocks() {
        assertTrue(isIpBlock(ContentNotAvailableException("Got error LOGIN_REQUIRED: \"Please sign in\"")))
        assertTrue(isIpBlock(SignInConfirmNotBotException("Sign in to confirm you’re not a bot")))
        assertTrue(isIpBlock(ReCaptchaException("reCaptcha Challenge requested", "https://www.youtube.com")))
        assertTrue(isIpBlock(ContentNotAvailableException("Got error UNPLAYABLE: \"This content isn't available, try again later.\"")))
        assertTrue(isIpBlock(IOException("wrapped", ContentNotAvailableException("Got error LOGIN_REQUIRED: \"Please sign in\""))))
    }

    @Test
    fun otherRefusalsAreNotIpBlocks() {
        assertFalse(isIpBlock(AgeRestrictedContentException("This age-restricted video cannot be watched anonymously")))
        assertFalse(isIpBlock(PrivateContentException("This video is private")))
        assertFalse(isIpBlock(ContentNotAvailableException("Got error UNPLAYABLE: \"Video unavailable\"")))
        assertFalse(isIpBlock(IOException("timeout")))
    }
}
