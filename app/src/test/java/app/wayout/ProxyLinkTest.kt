// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.proxy.OutboundBuilder
import app.wayout.proxy.ProxyLink
import app.wayout.proxy.ProxyProtocol
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Proxy link parsing invariants. Forms: vless, trojan and
 * hysteria2 URIs, both shadowsocks forms, and vmess JSON
 * parse to their protocol, server and port; broken vmess
 * and malformed links are rejected, never guessed. Bulk
 * reading: parseAll dedupes verbatim repeats only, a real
 * seed-size body parses whole, and the candidate cap bounds
 * a hostile body. Junk resistance: junk lines and junk
 * base64 blobs, before, between, after or mixed, never
 * starve or hide the real configs, and duplicates land
 * once however often they repeat. Mirror warning:
 * scripts/verify-apk.sh carries this parser translated
 * rule for rule in embedded Python to count the shipped
 * seed; a rule change here is incomplete until that mirror
 * and these tests move with it.
 */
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
    fun vmessFinalMaskAndEchOutboundRejectByName() {
        // fm and echOutbound must reach rejectUnsupported: built
        // without them, the outbound is weaker than the link asked.
        for ((key, value) in listOf("fm" to "mask", "echOutbound" to "ech-node")) {
            val json = "{\"v\":\"2\",\"ps\":\"VM\",\"add\":\"example.com\"," +
                "\"port\":\"443\",\"id\":\"123e4567-e89b-12d3-a456-426614174000\"," +
                "\"aid\":\"0\",\"net\":\"ws\",\"$key\":\"$value\"}"
            val candidate = ProxyLink.parse("vmess://${b64(json)}")
            assertNotNull(candidate)
            val built = OutboundBuilder.buildOutboundChecked(candidate!!)
            assertNull(built.outbound)
            assertTrue(
                (built.rejectReason ?: "").contains(
                    if (key == "fm") "finalMask" else "echOutbound",
                ),
            )
        }
    }

    @Test
    fun xhttpExtraForbiddenKeysRejectInAnyCase() {
        // The Go core binds JSON keys case-insensitively, so a
        // respelled downloadSettings or sockopt inside xhttp
        // extra must reject exactly like the canonical key:
        // honored, it would dial around the Aether entry.
        fun link(extraJson: String): String {
            val encoded = java.net.URLEncoder.encode(extraJson, "UTF-8")
            return "vless://123e4567-e89b-12d3-a456-426614174000@example.com:443" +
                "?security=tls&type=xhttp&extra=$encoded#X"
        }
        for (extra in listOf(
            """{"downloadSettings":{"address":"example.org"}}""",
            """{"DownloadSettings":{"address":"example.org"}}""",
            """{"DOWNLOADSETTINGS":{"address":"example.org"}}""",
            """{"nested":{"SockOpt":{"dialerProxy":"direct"}}}""",
            """{"nested":[{"DIALERPROXY":"direct"}]}""",
        )) {
            val candidate = ProxyLink.parse(link(extra))
            assertNotNull(candidate)
            val built = OutboundBuilder.buildOutboundChecked(candidate!!)
            assertNull("extra $extra must reject", built.outbound)
        }
        // A benign tuning extra still builds.
        val benign = ProxyLink.parse(link("""{"xPaddingBytes":"100-1000"}"""))
        assertNotNull(benign)
        assertNotNull(OutboundBuilder.buildOutboundChecked(benign!!).outbound)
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

    private fun links(count: Int): String =
        (1..count).joinToString("\n") { "trojan://pass$it@example.com:443#Exit$it" }

    @Test
    fun realSeedSizeParsesWhole() {
        // The built-in seed carries 13,092 configs. The old
        // 10,000 cap truncated it and every country count
        // built on the parse lied about the tail.
        val parsed = ProxyLink.parseAll(links(13_092))
        assertEquals(13_092, parsed.size)
        assertEquals("Exit13092", parsed.last().name)
    }

    @Test
    fun candidateCapBoundsAHostileBody() {
        val parsed = ProxyLink.parseAll(links(ProxyLink.MAX_CANDIDATES + 25))
        assertEquals(ProxyLink.MAX_CANDIDATES, parsed.size)
    }

    @Test
    fun junkCandidateLinesDoNotStarveTheRealList() {
        // Distinct candidate-shaped junk lines once entered
        // the dedupe set, and past its 65,536 cap collection
        // stopped outright, so a real list behind that much
        // junk never parsed. Junk is now judged and
        // forgotten; only parseable distinct lines are
        // stored, and the scan runs past any junk count.
        val junk = (1..70_000).joinToString("\n") {
            "trojan://pass@bad_host!.example:443#junk$it"
        }
        val parsed = ProxyLink.parseAll(junk + "\n" + links(5))
        assertEquals(5, parsed.size)
        assertEquals("Exit1", parsed.first().name)
        assertEquals("Exit5", parsed.last().name)
    }

    @Test
    fun junkBetweenAndAfterValidLinesChangesNothing() {
        val junk = (1..1_000).joinToString("\n") {
            "vless://id@bad_host!.example:443#junk$it"
        }
        val parsed = ProxyLink.parseAll(
            links(3) + "\n" + junk + "\n" +
                "trojan://pass9@example.com:443#Exit9\n" + junk,
        )
        assertEquals(listOf("Exit1", "Exit2", "Exit3", "Exit9"), parsed.map { it.name })
    }

    @Test
    fun duplicatesLandOnceHoweverOftenTheyRepeat() {
        val a = "trojan://secretpass@example.org:8443#A"
        val b = "trojan://secretpass@example.org:8443#B"
        val blob = b64("$a\n$b")
        // The same valid lines plain, repeated, and again
        // inside a blob (itself repeated): each lands once,
        // in first-seen order.
        val body = buildString {
            repeat(5_000) { appendLine(a) }
            appendLine(b)
            appendLine(blob)
            appendLine(blob)
            repeat(5_000) { appendLine(b) }
        }
        val parsed = ProxyLink.parseAll(body)
        assertEquals(listOf("A", "B"), parsed.map { it.name })
    }

    @Test
    fun junkBlobsDoNotStarveTheRealBlob() {
        // Blob expansions were once budgeted at 8 and deduped
        // by hash: junk blobs ahead of the real one spent the
        // budget and the real blob never expanded. Junk blobs
        // of every shape now cost one decode each and the
        // real blob behind them still lands.
        val junkBlobs = buildList {
            // Decodes cleanly, carries no config at all.
            repeat(20) { add(b64("hello world, no configs here, just text $it")) }
            // Decodes to candidate-shaped junk that parses to nothing.
            repeat(20) {
                add(b64("trojan://pass@bad_host!.example:443#junk$it"))
            }
            // Not base64 at all.
            repeat(20) { add("!!!!not-base64-junk-line-$it!!!!") }
            // The same junk blob repeated: no hash budget to spend.
            repeat(20) { add(b64("same junk blob, repeated and repeated")) }
        }
        val realBlob = b64(links(5))
        val parsed = ProxyLink.parseAll(
            junkBlobs.joinToString("\n") + "\n" + realBlob,
        )
        assertEquals(5, parsed.size)
        assertEquals("Exit5", parsed.last().name)
    }

    @Test
    fun junkBlobsAndJunkLinesTogetherHideNothing() {
        val junkBlobs = (1..50).joinToString("\n") {
            b64("junk blob number $it with no config inside it")
        }
        val junkLines = (1..70_000).joinToString("\n") {
            "trojan://pass@bad_host!.example:443#junk$it"
        }
        val parsed = ProxyLink.parseAll(
            junkBlobs + "\n" + junkLines + "\n" + b64(links(3)) +
                "\n" + links(2),
        )
        // Three from the blob, then the same first two plain:
        // duplicates, so three distinct in total.
        assertEquals(listOf("Exit1", "Exit2", "Exit3"), parsed.map { it.name })
    }
}
