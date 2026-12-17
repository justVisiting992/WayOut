package app.wayout

import app.wayout.proxy.ProxyLink
import app.wayout.proxy.ProxyProtocol
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ProxyLinkTest {
    private fun b64(text: String): String =
        Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    @Test
    fun parsesVlessTrojanAndHysteria2() {
        val vless = ProxyLink.parse(
            "vless://123e4567-e89b-12d3-a456-426614174000@example.com:443" +
                "?security=tls&type=ws#My%20Exit",
        )
        assertNotNull(vless)
        assertEquals(ProxyProtocol.VLESS, vless!!.protocol)
        assertEquals("example.com", vless.server)
        assertEquals(443, vless.port)
        assertEquals("My Exit", vless.name)

        val trojan = ProxyLink.parse("trojan://secretpass@example.org:8443#T")
        assertEquals(ProxyProtocol.TROJAN, trojan!!.protocol)
        assertEquals(8443, trojan.port)

        val hy2 = ProxyLink.parse("hy2://secretpass@example.net:443#H")
        assertEquals(ProxyProtocol.HYSTERIA2, hy2!!.protocol)
        assertEquals("example.net", hy2.server)
    }

    @Test
    fun parsesShadowsocksBothForms() {
        val plain = ProxyLink.parse(
            "ss://${b64("aes-256-gcm:secretpass")}@example.com:8388#SS",
        )
        assertEquals(ProxyProtocol.SHADOWSOCKS, plain!!.protocol)
        assertEquals(8388, plain.port)

        val legacy = ProxyLink.parse(
            "ss://${b64("aes-256-gcm:secretpass@example.com:8388")}#SS",
        )
        assertEquals(ProxyProtocol.SHADOWSOCKS, legacy!!.protocol)
        assertEquals("example.com", legacy.server)
    }

    @Test
    fun parsesVmessAndRejectsBrokenVmess() {
        val json = """{"v":"2","ps":"VM","add":"example.com","port":"443",""" +
            """"id":"123e4567-e89b-12d3-a456-426614174000","aid":"0","net":"ws"}"""
        val vmess = ProxyLink.parse("vmess://${b64(json)}")
        assertEquals(ProxyProtocol.VMESS, vmess!!.protocol)
        assertEquals("example.com", vmess.server)
        assertEquals(443, vmess.port)

        val noNet = """{"ps":"VM","add":"example.com","port":"443",""" +
            """"id":"123e4567-e89b-12d3-a456-426614174000"}"""
        assertNull(ProxyLink.parse("vmess://${b64(noNet)}"))
    }

    @Test
    fun rejectsMalformedLinks() {
        assertNull(ProxyLink.parse("not a link"))
        assertNull(ProxyLink.parse("http://example.com:443#x"))
        assertNull(ProxyLink.parse("vless://@example.com:443#x"))
        assertNull(ProxyLink.parse("vless://id@example.com:99999#x"))
        assertNull(ProxyLink.parse("trojan://secretpass@:443#x"))
    }

    @Test
    fun parseAllDedupesVerbatimRepeatsOnly() {
        val a = "trojan://secretpass@example.org:8443#A"
        val b = "trojan://secretpass@example.org:8443#B"
        val parsed = ProxyLink.parseAll("$a\n$a\n$b\njunk line\n")
        assertEquals(2, parsed.size)
    }
}
