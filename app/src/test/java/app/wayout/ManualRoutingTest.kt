// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.DnsConfig
import app.wayout.engine.DnsTest
import app.wayout.engine.EncryptedDns
import app.wayout.engine.ManualRouting
import app.wayout.engine.RoutingRules
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Manual bypass and manual DNS core half: the parser refuses by
 * name instead of dropping, manual rules are internal-inbound
 * direct only, geo entries drop in the routing-off shape while
 * plain entries and their fakedns scope stand, and a custom
 * resolver still rides the chain (no +local leak road).
 */
class ManualRoutingTest {

    private fun reasons(text: String): List<String> =
        ManualRouting.parse(text).invalid.map { it.reason }

    @Test
    fun bareHostsUrlsPortsAndWildcardsNormalize() {
        val parsed = ManualRouting.parse(
            """
            # a comment

              Example.COM.
            https://sub.example.org:8443/path?q=1#frag
            *.wild.example.net
            host.example.io:443
            .leading.example.dev
            localhost
            xn--nxasmq6b.example.com
            """.trimIndent(),
        )
        assertEquals(emptyList<ManualRouting.Invalid>(), parsed.invalid)
        assertEquals(
            listOf(
                "domain:example.com",
                "domain:sub.example.org",
                "domain:wild.example.net",
                "domain:host.example.io",
                "domain:leading.example.dev",
                "domain:localhost",
                "domain:xn--nxasmq6b.example.com",
            ),
            parsed.domainRules,
        )
        assertEquals(7, parsed.entries)
    }

    @Test
    fun prefixedShapesNormalize() {
        val parsed = ManualRouting.parse(
            """
            domain:ir
            full:Exact.Example.com
            sni:cdn.example.com
            keyword:Tracker
            regexp:^ads[0-9]+\.example\.com${'$'}
            geosite:Category-Ads-All
            geosite:google@ads
            geoip:IR
            ip:203.0.113.7
            cidr:198.51.100.0/24
            """.trimIndent(),
        )
        assertEquals(emptyList<ManualRouting.Invalid>(), parsed.invalid)
        assertEquals(
            listOf(
                "domain:ir",
                "full:exact.example.com",
                "domain:cdn.example.com",
                "keyword:tracker",
                "regexp:^ads[0-9]+\\.example\\.com$",
                "geosite:category-ads-all",
                "geosite:google@ads",
            ),
            parsed.domainRules,
        )
        assertEquals(
            listOf("geoip:ir", "203.0.113.7/32", "198.51.100.0/24"),
            parsed.ipRules,
        )
    }

    @Test
    fun ipsAndCidrsNormalizeHostBitsAndMappedForms() {
        val parsed = ManualRouting.parse(
            """
            192.168.1.50
            10.20.30.40/8
            2001:0DB8:0000:0000:0000:ff00:0042:8329
            2001:db8:abcd:1234::1/32
            ::ffff:203.0.113.9
            [2001:db8::5]:443
            172.16.0.9/12
            """.trimIndent(),
        )
        assertEquals(emptyList<ManualRouting.Invalid>(), parsed.invalid)
        assertEquals(
            listOf(
                "192.168.1.50/32",
                "10.0.0.0/8",
                "2001:db8::ff00:42:8329/128",
                "2001:db8::/32",
                "203.0.113.9/32",
                "2001:db8::5/128",
                "172.16.0.0/12",
            ),
            parsed.ipRules,
        )
    }

    @Test
    fun privateAndReservedEntriesAreKeptForTheInternalInbound() {
        val parsed = ManualRouting.parse("192.168.0.0/16\n127.0.0.1\n::1\n100.64.0.0/10")
        assertEquals(emptyList<ManualRouting.Invalid>(), parsed.invalid)
        assertEquals(4, parsed.entries)
        val rules = ManualRouting.buildRules(parsed, includeGeo = false)
        assertEquals(1, rules.size)
        assertEquals(
            listOf("socks"),
            rules[0].jsonObject["inboundTag"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun invalidLinesAreNamedNeverDropped() {
        assertEquals(listOf("idn"), reasons("مثال.com"))
        assertEquals(listOf("single-label"), reasons("intranet"))
        assertEquals(listOf("domain"), reasons("bad_host.example.com"))
        assertEquals(listOf("domain"), reasons("-bad.example.com"))
        assertEquals(listOf("wildcard"), reasons("exa*mple.com"))
        assertEquals(listOf("wildcard"), reasons("full:*.example.com"))
        assertEquals(listOf("port"), reasons("example.com:99999"))
        assertEquals(listOf("port"), reasons("example.com:https"))
        assertEquals(listOf("scheme"), reasons("ftp://example.com"))
        assertEquals(listOf("prefix"), reasons("ext:geoip.dat:ir"))
        assertEquals(listOf("prefix"), reasons("block:example.com"))
        assertEquals(listOf("zone"), reasons("fe80::1%eth0"))
        assertEquals(listOf("cidr"), reasons("10.0.0.0/33"))
        assertEquals(listOf("cidr"), reasons("2001:db8::/129"))
        assertEquals(listOf("ip"), reasons("ip:999.1.1.1"))
        assertEquals(listOf("ip"), reasons("ip:010.1.1.1"))
        assertEquals(listOf("format"), reasons("exa mple.com"))
        assertEquals(listOf("keyword"), reasons("keyword:bad!"))
        assertEquals(listOf("format"), reasons("keyword:has space"))
        assertEquals(listOf("regexp"), reasons("regexp:[unclosed"))
        assertEquals(listOf("regexp"), reasons("regexp:(?=lookahead)example"))
        assertEquals(listOf("regexp"), reasons("regexp:" + "a".repeat(257)))
        assertEquals(listOf("geosite"), reasons("geosite:bad!"))
        assertEquals(listOf("geoip"), reasons("geoip:"))
        // Line numbers and entered text ride along for the UI.
        val parsed = ManualRouting.parse("example.com\n\n# note\nbad_host.example.com")
        assertEquals(1, parsed.invalid.size)
        assertEquals(4, parsed.invalid[0].line)
        assertEquals("bad_host.example.com", parsed.invalid[0].text)
    }

    @Test
    fun duplicatesDedupePreservingOrder() {
        val parsed = ManualRouting.parse(
            "example.com\nEXAMPLE.com\nhttps://example.com/path\n10.0.0.1\n10.0.0.1/32\nother.example.com",
        )
        assertEquals(emptyList<ManualRouting.Invalid>(), parsed.invalid)
        assertEquals(listOf("domain:example.com", "domain:other.example.com"), parsed.domainRules)
        assertEquals(listOf("10.0.0.1/32"), parsed.ipRules)
        assertEquals(3, parsed.entries)
    }

    @Test
    fun capKeepsFirstFiveHundredAndNamesTheRest() {
        val text = buildString {
            for (i in 0 until 600) append("host").append(i).append(".example.com\n")
            append("host0.example.com\n")
        }
        val parsed = ManualRouting.parse(text)
        assertEquals(ManualRouting.MAX_ENTRIES, parsed.entries)
        assertEquals(100, parsed.invalid.size)
        assertTrue(parsed.invalid.all { it.reason == "limit" })
        assertEquals("domain:host0.example.com", parsed.domainRules.first())
        assertEquals("domain:host499.example.com", parsed.domainRules.last())
    }

    @Test
    fun emptyAndCommentOnlyListsParseEmpty() {
        for (text in listOf("", "  \n\n", "# only a comment\n   # another")) {
            val parsed = ManualRouting.parse(text)
            assertEquals(0, parsed.entries)
            assertTrue(parsed.invalid.isEmpty())
            assertTrue(ManualRouting.buildRules(parsed, includeGeo = true).isEmpty())
            assertTrue(ManualRouting.directDomainScopes(parsed, includeGeo = true).isEmpty())
        }
    }

    @Test
    fun rulesAreDirectInternalOnlyWithGeoFilterAndExtRewrite() {
        val parsed = ManualRouting.parse(
            "example.com\ngeosite:google\n10.0.0.0/8\ngeoip:ir\ngeoip:private",
        )
        val withGeo = ManualRouting.buildRules(parsed, includeGeo = true)
        assertEquals(2, withGeo.size)
        val domainRule = withGeo[0].jsonObject
        assertEquals("field", domainRule["type"]!!.jsonPrimitive.content)
        assertEquals("direct", domainRule["outboundTag"]!!.jsonPrimitive.content)
        assertEquals(
            listOf("socks"),
            domainRule["inboundTag"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
            listOf("domain:example.com", "geosite:google"),
            domainRule["domain"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
            listOf("10.0.0.0/8", "geoip:ir", "ext:geoip-only-cn-private.dat:private"),
            withGeo[1].jsonObject["ip"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        // Routing-off fallback: plain entries stand, geo drops.
        val withoutGeo = ManualRouting.buildRules(parsed, includeGeo = false)
        assertEquals(2, withoutGeo.size)
        assertEquals(
            listOf("domain:example.com"),
            withoutGeo[0].jsonObject["domain"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
            listOf("10.0.0.0/8"),
            withoutGeo[1].jsonObject["ip"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        // A geo-only list builds no rule at all routing-off.
        val geoOnly = ManualRouting.parse("geosite:google\ngeoip:ir")
        assertTrue(ManualRouting.buildRules(geoOnly, includeGeo = false).isEmpty())
        assertEquals(2, ManualRouting.buildRules(geoOnly, includeGeo = true).size)
    }

    @Test
    fun dnsScopesExcludePrivateAndLocalhost() {
        val parsed = ManualRouting.parse(
            "example.com\ngeosite:private\ngeosite:private@ads\ngeosite:google\n" +
                "localhost\nfull:localhost\nprinter.local\n10.0.0.1",
        )
        assertEquals(
            listOf("domain:example.com", "geosite:google"),
            ManualRouting.directDomainScopes(parsed, includeGeo = true),
        )
        assertEquals(
            listOf("domain:example.com"),
            ManualRouting.directDomainScopes(parsed, includeGeo = false),
        )
        // Private names ride the localhost scope instead, the
        // @attribute form included; geo forms drop with geo.
        assertEquals(
            listOf(
                "geosite:private", "geosite:private@ads",
                "domain:localhost", "full:localhost", "domain:printer.local",
            ),
            ManualRouting.privateDomainScopes(parsed, includeGeo = true),
        )
        assertEquals(
            listOf("domain:localhost", "full:localhost", "domain:printer.local"),
            ManualRouting.privateDomainScopes(parsed, includeGeo = false),
        )
        assertTrue(ManualRouting.hasGeoEntries(parsed))
        assertFalse(ManualRouting.hasGeoEntries(ManualRouting.parse("example.com")))
    }

    @Test
    fun dnsParsesLinesCommasAndFoundedShapes() {
        val parsed = ManualRouting.parseDns(
            """
            # comment
            1.1.1.1, 8.8.4.4
            https://9.9.9.9/dns-query
            https://dns.example.com
            """.trimIndent(),
        )
        assertEquals(emptyList<ManualRouting.Invalid>(), parsed.invalid)
        assertEquals(
            listOf(
                "1.1.1.1",
                "8.8.4.4",
                "https://9.9.9.9/dns-query",
                "https://dns.example.com/dns-query",
            ),
            parsed.servers,
        )
        assertEquals(
            listOf("tcp://8.8.8.8", "quic://dns.adguard-dns.com", "2001:4860:4860::8888"),
            ManualRouting.parseDns("tcp://8.8.8.8\nquic://dns.adguard-dns.com\n2001:4860:4860::8888").servers,
        )
    }

    @Test
    fun dnsRefusesLeakAndUnsupportedShapesByName() {
        fun dnsReasons(text: String) = ManualRouting.parseDns(text).invalid.map { it.reason }
        assertEquals(listOf("unsupported"), dnsReasons("tls://dns.example.com"))
        assertEquals(listOf("local"), dnsReasons("https+local://8.8.8.8/dns-query"))
        assertEquals(listOf("local"), dnsReasons("tcp+local://8.8.8.8"))
        assertEquals(listOf("unsupported"), dnsReasons("udp://8.8.8.8"))
        assertEquals(listOf("dns"), dnsReasons("dns.example.com"))
        assertEquals(listOf("dns"), dnsReasons("localhost"))
        assertEquals(listOf("dns"), dnsReasons("8.8.8.0/24"))
        assertEquals(listOf("dns"), dnsReasons("https://user@8.8.8.8/dns-query"))
        assertEquals(listOf("dns"), dnsReasons("https://8.8.8.8/dns-query?x=1"))
        assertEquals(listOf("idn"), dnsReasons("https://مثال.com/dns-query"))
        assertEquals(listOf("zone"), dnsReasons("fe80::1%eth0"))
    }

    @Test
    fun dnsCapAndDedupe() {
        val parsed = ManualRouting.parseDns("1.1.1.1,1.1.1.1,8.8.8.8,9.9.9.9,4.4.4.4,5.5.5.5")
        assertEquals(listOf("1.1.1.1", "8.8.8.8", "9.9.9.9", "4.4.4.4"), parsed.servers)
        assertEquals(1, parsed.invalid.size)
        assertEquals("limit", parsed.invalid[0].reason)
    }

    @Test
    fun dnsPresetsAndCustomFallback() {
        assertEquals(listOf(ManualRouting.AUTO_DNS), ManualRouting.dnsPresetServers("auto", ""))
        assertEquals(listOf(ManualRouting.AUTO_DNS), ManualRouting.dnsPresetServers("google", ""))
        assertEquals(
            listOf("https://1.1.1.1/dns-query"),
            ManualRouting.dnsPresetServers("cloudflare", ""),
        )
        assertEquals(
            listOf("https://9.9.9.9/dns-query"),
            ManualRouting.dnsPresetServers("quad9", ""),
        )
        // AdGuard unfiltered is DoH, pinned in DnsConfig
        // hosts, so the exit cannot redirect it.
        assertEquals(
            listOf("https://unfiltered.adguard-dns.com/dns-query"),
            ManualRouting.dnsPresetServers("adguard", ""),
        )
        assertEquals(
            listOf("tcp://64.6.64.6", "tcp://64.6.65.6"),
            ManualRouting.dnsPresetServers("verisign", ""),
        )
        assertEquals(
            listOf("tcp://216.146.35.35", "tcp://216.146.36.36"),
            ManualRouting.dnsPresetServers("dyn", ""),
        )
        // Unknown or stale mode reads as auto. Empty and
        // all-invalid custom fail closed with no server:
        // silently answering from Google while the status
        // says Manual is a resolver nobody chose.
        assertEquals(listOf(ManualRouting.AUTO_DNS), ManualRouting.dnsPresetServers("stale-mode", ""))
        assertEquals(emptyList<String>(), ManualRouting.dnsPresetServers("custom", ""))
        assertEquals(
            emptyList<String>(),
            ManualRouting.dnsPresetServers("custom", "tls://dns.example.com"),
        )
        // Some valid custom servers stand; refused ones are the
        // UI's to show from parseDns.
        // A bare manual remote address rides TCP through
        // the exit, never plain UDP (dnsPresetServers doc);
        // a bare IPv6 address is bracketed in the shape.
        assertEquals(
            listOf("tcp://1.1.1.1"),
            ManualRouting.dnsPresetServers("custom", "1.1.1.1\ntls://dns.example.com"),
        )
        assertEquals(
            listOf("tcp://[2606:4700:4700::1111]"),
            ManualRouting.dnsPresetServers("custom", "2606:4700:4700::1111"),
        )
        assertEquals(
            listOf("https://dns.example.com/dns-query"),
            ManualRouting.dnsPresetServers("custom", "https://dns.example.com"),
        )
    }

    @Test
    fun domesticPresets() {
        assertEquals(listOf("localhost"), ManualRouting.domesticDnsServers("system", ""))
        assertEquals(
            listOf("https://dns.alidns.com/dns-query", "223.5.5.5", "223.6.6.6"),
            ManualRouting.domesticDnsServers("alidns", ""),
        )
        assertEquals(
            listOf("78.157.42.100", "78.157.42.101"),
            ManualRouting.domesticDnsServers("electro", ""),
        )
        assertEquals(
            listOf("10.202.10.10", "10.202.10.11"),
            ManualRouting.domesticDnsServers("radar", ""),
        )
        assertEquals(
            listOf("178.22.122.100", "185.51.200.2"),
            ManualRouting.domesticDnsServers("shecan", ""),
        )
        assertEquals(
            listOf("https://common.dot.dns.yandex.net/dns-query", "77.88.8.8", "77.88.8.1"),
            ManualRouting.domesticDnsServers("yandex", ""),
        )
        // Manual never falls to the remote road, and an
        // empty manual list fails closed instead of
        // silently system.
        assertEquals(listOf("1.1.1.1"), ManualRouting.domesticDnsServers("custom", "1.1.1.1"))
        assertEquals(emptyList<String>(), ManualRouting.domesticDnsServers("custom", ""))
        assertEquals(
            emptyList<String>(),
            ManualRouting.domesticDnsServers("custom", "tls://dns.example.com"),
        )
        assertEquals(listOf("localhost"), ManualRouting.domesticDnsServers("stale", ""))
    }

    @Test
    fun dnsTestPacketRoundTrip() {
        val query = DnsTest.buildQuery("example.com", 0x1234)
        assertEquals(0x12, query[0].toInt() and 0xFF)
        assertEquals(0x34, query[1].toInt() and 0xFF)
        // Header claim alone is not an answer: ANCOUNT 2
        // with no records walks off the packet, refused.
        val headerOnly = query.copyOf()
        headerOnly[2] = 0x81.toByte(); headerOnly[3] = 0x80.toByte()
        headerOnly[6] = 0; headerOnly[7] = 2
        assertEquals(-1, DnsTest.parseAnswers(headerOnly, 0x1234))
        // Real response: question echoed, two A records
        // with compressed names standing in the packet.
        fun aRecord(last: Int): ByteArray = byteArrayOf(
            0xC0.toByte(), 0x0C, 0, 1, 0, 1, 0, 0, 0, 60,
            0, 4, 93, 184.toByte(), 216.toByte(), last.toByte(),
        )
        val response = query + aRecord(34) + aRecord(35)
        response[2] = 0x81.toByte(); response[3] = 0x80.toByte()
        response[6] = 0; response[7] = 2
        assertEquals(2, DnsTest.parseAnswers(response, 0x1234))
        assertEquals(-1, DnsTest.parseAnswers(response, 0x9999))
        assertEquals(-1, DnsTest.parseAnswers(query, 0x1234))
        val truncated = response.copyOf()
        truncated[2] = 0x83.toByte()
        assertEquals(-1, DnsTest.parseAnswers(truncated, 0x1234))
    }

    private fun serversOf(section: JsonObject): JsonArray = section["servers"]!!.jsonArray

    // Scoped servers only (fakedns, domestic, private):
    // remote servers are timeout objects with no domains.
    private fun serverObjects(section: JsonObject): List<JsonObject> =
        serversOf(section).filterIsInstance<JsonObject>()
            .filter { it["domains"] != null }

    @Test
    fun dnsSectionDefaultsStayBackwardCompatible() {
        val off = DnsConfig.buildDnsSection(routingActive = false)
        // Private localhost scope first, remote default last,
        // no fakedns and no geosite category routing-off.
        assertEquals(2, serversOf(off).size)
        val privateOff = serverObjects(off).single()
        assertEquals("localhost", privateOff["address"]!!.jsonPrimitive.content)
        assertEquals(
            listOf(
                "full:localhost", "regexp:^[^.]+\\.?$",
                "domain:localhost", "domain:local",
                "domain:internal", "domain:home.arpa",
                "domain:lan", "domain:home", "domain:corp",
                "domain:intranet", "domain:localdomain",
                "domain:onion", "domain:exit",
                "domain:in-addr.arpa", "domain:ip6.arpa",
                "domain:invalid", "domain:test",
                "domain:example", "domain:alt",
            ),
            privateOff["domains"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals("true", privateOff["skipFallback"]!!.jsonPrimitive.content)
        assertEquals("true", privateOff["finalQuery"]!!.jsonPrimitive.content)
        assertEquals("domestic-dns", privateOff["tag"]!!.jsonPrimitive.content)
        // Remote servers ride as objects carrying the
        // bounded timeout, never bare strings.
        val remoteOff = serversOf(off)[1].jsonObject
        assertEquals(
            ManualRouting.AUTO_DNS,
            remoteOff["address"]!!.jsonPrimitive.content,
        )
        assertEquals("3000", remoteOff["timeoutMs"]!!.jsonPrimitive.content)
        // Single-server Auto keeps the sequential shape;
        // optimistic cache stands bounded in both states.
        assertEquals(
            "false",
            off["enableParallelQuery"]!!.jsonPrimitive.content,
        )
        assertEquals("true", off["serveStale"]!!.jsonPrimitive.content)
        assertEquals("120", off["serveExpiredTTL"]!!.jsonPrimitive.content)
        val on = DnsConfig.buildDnsSection(routingActive = true)
        val fakedns = serverObjects(on).first { it["address"]!!.jsonPrimitive.content == "fakedns" }
        assertTrue(
            fakedns["domains"]!!.jsonArray.map { it.jsonPrimitive.content }
                .contains("domain:ir"),
        )
        assertFalse(
            fakedns["domains"]!!.jsonArray.map { it.jsonPrimitive.content }
                .contains("geosite:private"),
        )
        // Leak root pin: fakedns must skip the fallback list,
        // or Xray hands it every unmatched foreign name ahead
        // of the selected remote server and the exit resolver
        // answers the leak test instead of the dropdown.
        assertEquals("true", fakedns["skipFallback"]!!.jsonPrimitive.content)
        // The private localhost server stands in both states,
        // so its direct rule does too.
        assertTrue(
            DnsConfig.buildRules(routingActive = false).any {
                it.jsonObject["inboundTag"]?.jsonArray
                    ?.map { tag -> tag.jsonPrimitive.content }
                        ?.contains("domestic-dns") == true
            },
        )
        assertTrue(
            DnsConfig.buildRules(routingActive = true).any {
                it.jsonObject["inboundTag"]?.jsonArray
                    ?.map { tag -> tag.jsonPrimitive.content }
                        ?.contains("domestic-dns") == true
            },
        )
    }

    @Test
    fun manualDomainsJoinFakednsAndDomesticRoutingOff() {
        val manual = listOf("domain:example.com", "full:exact.example.org")
        val section = DnsConfig.buildDnsSection(
            routingActive = false,
            manualDomains = manual,
            remoteServers = listOf("https://1.1.1.1/dns-query", "9.9.9.9"),
        )
        val objects = serverObjects(section)
        val fakedns = objects.first { it["address"]!!.jsonPrimitive.content == "fakedns" }
        assertEquals(
            manual,
            fakedns["domains"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        val domestic = objects.filter {
            it["address"]!!.jsonPrimitive.content == "localhost" &&
                it["domains"]!!.jsonArray.map { d -> d.jsonPrimitive.content } == manual
        }
        assertEquals(1, domestic.size)
        assertEquals("domestic-dns", domestic[0]["tag"]!!.jsonPrimitive.content)
        assertEquals(true, domestic[0]["finalQuery"]!!.jsonPrimitive.content.toBoolean())
        // The private localhost scope stands beside it and
        // carries no manual name.
        val privateScope = objects.single {
            it["domains"]!!.jsonArray.map { d -> d.jsonPrimitive.content }
                .contains("domain:localhost")
        }
        assertFalse(
            privateScope["domains"]!!.jsonArray
                .map { it.jsonPrimitive.content }.contains("domain:example.com"),
        )
        // Remote servers replace the single default, in
        // order, as timeout-bounded objects. A pair races
        // in parallel: sequential failover over the chained
        // road stalls a lookup up to two server timeouts
        // when a dial closes unanswered (stall log
        // 2026-12-25, Dyn pair, app/dns EOF bursts).
        val remotes = serversOf(section).filterIsInstance<JsonObject>()
            .filter { it["timeoutMs"] != null && it["domains"] == null }
        assertEquals(
            listOf("https://1.1.1.1/dns-query", "9.9.9.9"),
            remotes.map { it["address"]!!.jsonPrimitive.content },
        )
        assertTrue(
            remotes.all {
                it["timeoutMs"]!!.jsonPrimitive.content == "3000"
            },
        )
        // Per-shape tags: encrypted shapes ride the exit
        // under their shape tag, plain shapes carry a
        // plain tag on the Aether-only road, and unlike
        // shapes can never race in one parallel group.
        // Verisign and Dyn publish no encrypted endpoint,
        // and plain DNS through the exit can be redirected
        // to the exit's own resolver (latest10 leak test).
        assertEquals(
            "dns-module-https",
            remotes[0]["tag"]!!.jsonPrimitive.content,
        )
        assertEquals(
            "plain-dns-udp",
            remotes[1]["tag"]!!.jsonPrimitive.content,
        )
        val verisign = DnsConfig.buildDnsSection(
            routingActive = false,
            remoteServers = ManualRouting.dnsPresetServers("verisign", ""),
        )
        val verisignServers = serversOf(verisign)
            .filterIsInstance<JsonObject>()
            .filter { it["timeoutMs"] != null && it["domains"] == null }
        assertEquals(
            listOf("tcp://64.6.64.6", "tcp://64.6.65.6"),
            verisignServers.map { it["address"]!!.jsonPrimitive.content },
        )
        assertTrue(
            verisignServers.all {
                it["tag"]!!.jsonPrimitive.content == DnsConfig.PLAIN_DNS_TAG
            },
        )
        val hosts = verisign["hosts"]!!.jsonObject
        assertTrue(
            hosts["unfiltered.adguard-dns.com"]!!.jsonArray
                .map { it.jsonPrimitive.content }
                .containsAll(listOf("94.140.14.140", "94.140.14.141")),
        )
        // Unlike shapes never race: an https server beside
        // a bare address keeps the sequential shape.
        assertEquals(
            "false",
            section["enableParallelQuery"]!!.jsonPrimitive.content,
        )
        assertEquals("true", section["serveStale"]!!.jsonPrimitive.content)
        // The domestic direct rule stands routing-off with manual
        // domains, and the resolver module still rides the proxy.
        val rules = DnsConfig.buildRules(routingActive = false, hasManualDirect = true)
        val byInbound = rules.map { rule ->
            val obj = rule.jsonObject
            val inbound = obj["inboundTag"]?.jsonArray?.map { it.jsonPrimitive.content }
            inbound to obj["outboundTag"]!!.jsonPrimitive.content
        }
        assertTrue(
            byInbound.any { (inbound, outbound) ->
                outbound == "direct" &&
                    inbound?.contains("domestic-dns") == true &&
                    inbound.contains("domestic-dns-https")
            },
        )
        assertTrue(
            byInbound.any { (inbound, outbound) ->
                outbound == "proxy" &&
                    inbound?.contains("dns-module-https") == true
            },
        )
        // Plain remote servers ride Aether alone, never
        // the exit that could redirect them.
        assertTrue(
            byInbound.any { (inbound, outbound) ->
                outbound == DnsConfig.AETHER_TAG &&
                    inbound?.contains(DnsConfig.PLAIN_DNS_TAG) == true &&
                    inbound.contains("plain-dns-udp")
            },
        )
        assertTrue(byInbound.contains(listOf("socks") to "dns-out"))
        assertTrue(byInbound.contains(listOf("socks-lan") to "proxy"))
        // DNS test inbound, the dedicated road for every
        // remote leg: private destinations block first,
        // exact preset destinations ride their serving
        // road, a narrow standard-port fallback carries a
        // staged custom server, and the rest blocks. No
        // test rule goes direct.
        val testRules = rules.map { it.jsonObject }
            .filter {
                it["inboundTag"]?.jsonArray
                    ?.map { tag -> tag.jsonPrimitive.content } ==
                    listOf(DnsConfig.DNS_TEST_TAG)
            }
        assertTrue(testRules.size > 4)
        assertEquals("block", testRules[0]["outboundTag"]!!.jsonPrimitive.content)
        assertTrue(
            testRules[0]["ip"]!!.jsonArray
                .map { it.jsonPrimitive.content }
                .contains("192.168.0.0/16"),
        )
        assertEquals("block", testRules[1]["outboundTag"]!!.jsonPrimitive.content)
        assertTrue(testRules.none {
            it["outboundTag"]!!.jsonPrimitive.content == "direct"
        })
        // Exact DoH preset to the exit, exact plain preset
        // to Aether, each on its own port and address.
        assertTrue(testRules.any { rule ->
            rule["outboundTag"]!!.jsonPrimitive.content == "proxy" &&
                rule["port"]?.jsonPrimitive?.content == "443" &&
                rule["ip"]?.jsonArray
                    ?.map { it.jsonPrimitive.content } == listOf("8.8.8.8/32")
        })
        assertTrue(testRules.any { rule ->
            rule["outboundTag"]!!.jsonPrimitive.content ==
                DnsConfig.AETHER_TAG &&
                rule["port"]?.jsonPrimitive?.content == "53" &&
                rule["ip"]?.jsonArray
                    ?.map { it.jsonPrimitive.content } ==
                listOf("216.146.35.35/32")
        })
        // Fallback and final block close the road.
        assertEquals(
            "block",
            testRules.last()["outboundTag"]!!.jsonPrimitive.content,
        )
        assertEquals(
            "0-65535",
            testRules.last()["port"]!!.jsonPrimitive.content,
        )
        // Encrypted-DNS bypass block: all of 853 and known
        // endpoints on every port blocked on the internal
        // inbound only, by domain and by address, so
        // browser Secure DNS and opportunistic Private DNS
        // fall back to the hijack. The core upstream tags
        // and the LAN and test inbounds never match.
        val bypassBlocks = rules.map { it.jsonObject }.filter {
            it["outboundTag"]!!.jsonPrimitive.content == "block" &&
                it["inboundTag"]?.jsonArray
                    ?.map { tag -> tag.jsonPrimitive.content } == listOf("socks")
        }
        assertEquals(3, bypassBlocks.size)
        // All of 853, any destination, no domain or ip
        // condition: the dedicated encrypted-DNS port.
        assertEquals("853", bypassBlocks[0]["port"]!!.jsonPrimitive.content)
        assertFalse(bypassBlocks[0].containsKey("domain"))
        assertFalse(bypassBlocks[0].containsKey("ip"))
        // No port condition on the listed rules: an
        // alternate-port endpoint is the same bypass.
        assertFalse(bypassBlocks[1].containsKey("port"))
        assertFalse(bypassBlocks[2].containsKey("port"))
        val blockedDomains = bypassBlocks[1]["domain"]!!.jsonArray
            .map { it.jsonPrimitive.content }
        assertTrue(blockedDomains.contains("domain:dns.google"))
        assertTrue(blockedDomains.contains("domain:cloudflare-dns.com"))
        assertTrue(blockedDomains.contains("domain:mozilla.cloudflare-dns.com"))
        assertTrue(blockedDomains.contains("domain:cloudflare-ech.com"))
        val blockedIps = bypassBlocks[2]["ip"]!!.jsonArray
            .map { it.jsonPrimitive.content }
        assertTrue(blockedIps.contains("8.8.8.8"))
        assertTrue(blockedIps.contains("1.1.1.1"))
        // IPv6 DoH anycast, the ECH-hidden gap.
        assertTrue(blockedIps.contains("2606:4700::6810:f8f9"))
        assertTrue(blockedIps.contains("2606:4700::6810:f9f9"))
        assertFalse(blockedIps.contains("216.146.35.35"))
        // Maintained list union: with the bundled
        // snapshot installed, the same rules carry its
        // thousands of domains and addresses over the
        // seed, and the cache follows the list version.
        val domainsFile = listOf(
            java.io.File("src/main/assets/encrypted-dns-domains.txt"),
            java.io.File("app/src/main/assets/encrypted-dns-domains.txt"),
        ).first { it.isFile }
        val ipsFile = listOf(
            java.io.File("src/main/assets/encrypted-dns-ips.txt"),
            java.io.File("app/src/main/assets/encrypted-dns-ips.txt"),
        ).first { it.isFile }
        try {
            EncryptedDns.installForTest(
                EncryptedDns.parse(
                    domainsFile.readText(), ipsFile.readText(),
                ),
            )
            val listed = DnsConfig.buildRules(routingActive = false)
                .map { it.jsonObject }
                .filter {
                    it["outboundTag"]!!.jsonPrimitive.content == "block" &&
                        it["inboundTag"]?.jsonArray
                            ?.map { tag -> tag.jsonPrimitive.content } ==
                        listOf("socks")
                }
            val listedDomains = listed[1]["domain"]!!.jsonArray
                .map { it.jsonPrimitive.content }
            assertTrue(listedDomains.size > 3_000)
            assertTrue(listedDomains.contains("domain:doh.18bit.cn"))
            assertTrue(listedDomains.contains("domain:cloudflare-ech.com"))
            val listedIps = listed[2]["ip"]!!.jsonArray
                .map { it.jsonPrimitive.content }
            assertTrue(listedIps.size > 1_400)
            assertTrue(listedIps.contains("2606:4700::6810:f8f9"))
            assertFalse(listedIps.contains("216.146.35.35"))
        } finally {
            EncryptedDns.installForTest(null)
        }
    }

    @Test
    fun manualDomainsJoinPresetScopesRoutingOn() {
        val manual = listOf("domain:example.com")
        val section = DnsConfig.buildDnsSection(routingActive = true, manualDomains = manual)
        val objects = serverObjects(section)
        val fakedns = objects.first { it["address"]!!.jsonPrimitive.content == "fakedns" }
        val fakednsDomains = fakedns["domains"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(fakednsDomains.contains("domain:ir"))
        assertTrue(fakednsDomains.contains("domain:example.com"))
        // Bounded dedupe: one domestic object per server
        // carrying the merged preset plus manual scope,
        // finalQuery on the last, skipFallback throughout.
        val domestic = objects.filter {
            it["address"]!!.jsonPrimitive.content == "localhost" &&
                it["domains"]!!.jsonArray.map { d -> d.jsonPrimitive.content } ==
                fakednsDomains
        }
        assertEquals(1, domestic.size)
        assertEquals("true", domestic.last()["finalQuery"]!!.jsonPrimitive.content)
        assertEquals("true", domestic.last()["skipFallback"]!!.jsonPrimitive.content)
        // Routing on, the private scope also names
        // geosite:private, which neither fakedns nor the
        // chosen domestic scope carries.
        val privateScope = objects.single {
            it["domains"]!!.jsonArray.map { d -> d.jsonPrimitive.content }
                .contains("geosite:private")
        }
        assertEquals("localhost", privateScope["address"]!!.jsonPrimitive.content)
        assertFalse(fakednsDomains.contains("domain:localhost"))
        // Direct outbound resolves direct names through the
        // built-in DNS domestic scope, not the system road.
        val direct = RoutingRules.directOutbound()
        assertEquals(
            "UseIP",
            direct["settings"]!!.jsonObject["domainStrategy"]!!
                .jsonPrimitive.content,
        )
    }

    @Test
    fun regexpJavaOnlyShapesAreRefused() {
        // Each of these compiles in Java and is refused or
        // misread by Go RE2; one in the list used to brick
        // the whole serving config at core start.
        val refused = listOf(
            """regexp:\Gexample""",
            """regexp:\hexample""",
            """regexp:\Hexample""",
            """regexp:example\R""",
            """regexp:\Vexample""",
            """regexp:\vexample""",
            """regexp:\Xexample""",
            """regexp:\eexample""",
            """regexp:\cAexample""",
            """regexp:\u0065xample""",
            """regexp:(?<name>example)\k<name>""",
            "regexp:[a-z&&[^e]]xample",
            "regexp:[a-z[b]]xample",
            """regexp:\p{IsGreek}+""",
            """regexp:\p{InBasicLatin}+""",
            """regexp:\p{sc=Greek}+""",
            """regexp:\p{Alpha}+""",
            """regexp:\p{javaLowerCase}+""",
            "regexp:(?x)example",
            """regexp:(?u)\w+""",
            "regexp:(?U)example+",
            "regexp:(?d)example$",
            "regexp:example{1001}",
            "regexp:example{0,1001}",
            "regexp:example++",
            "regexp:example*+",
            """regexp:(example)\1""",
        )
        for (line in refused) {
            assertEquals(line, listOf("regexp"), reasons(line))
        }
    }

    @Test
    fun regexpRe2SafeShapesNormalizeLowercase() {
        val parsed = ManualRouting.parse(
            """
            regexp:^ADS[0-9]+\.EXAMPLE\.COM${'$'}
            regexp:100%EXAMPLE
            regexp:\D+\S\W
            regexp:\p{Lu}+EXAMPLE
            regexp:(?i)EXAMPLE
            regexp:[A-Z]+EXAMPLE
            regexp:\QEXAMPLE.COM\E
            regexp:(?<Name>EXAMPLE)
            regexp:[[:ALPHA:]]+EXAMPLE
            regexp:\p{LU}+OTHER
            regexp:(?:WWW\.)?EXAMPLE\.COM
            regexp:\pL+EXAMPLE
            regexp:\PL+OTHER
            regexp:[\b]EXAMPLE
            """.trimIndent(),
        )
        assertEquals(emptyList<ManualRouting.Invalid>(), parsed.invalid)
        assertEquals(
            listOf(
                """regexp:^ads[0-9]+\.example\.com$""",
                "regexp:100%example",
                """regexp:\D+\S\W""",
                """regexp:\p{Lu}+example""",
                "regexp:(?i)example",
                "regexp:[a-z]+example",
                """regexp:\Qexample.com\E""",
                "regexp:(?<Name>example)",
                "regexp:[[:alpha:]]+example",
                """regexp:\p{Lu}+other""",
                """regexp:(?:www\.)?example\.com""",
                """regexp:\pL+example""",
                """regexp:\PL+other""",
                """regexp:[\b]example""",
            ),
            parsed.domainRules,
        )
    }

    @Test
    fun keywordAndUnderscoreShapes() {
        for (line in listOf("keyword:.", "keyword:a", "keyword:-", "keyword:_", "keyword:..")) {
            assertEquals(line, listOf("keyword"), reasons(line))
        }
        val parsed = ManualRouting.parse(
            "keyword:ab\nkeyword:.example\n_dmarc.example.com\n" +
                "_acme-challenge.example.com\ndomain:_dmarc.example.org",
        )
        assertEquals(emptyList<ManualRouting.Invalid>(), parsed.invalid)
        assertEquals(
            listOf(
                "keyword:ab", "keyword:.example",
                "domain:_dmarc.example.com",
                "domain:_acme-challenge.example.com",
                "domain:_dmarc.example.org",
            ),
            parsed.domainRules,
        )
        assertEquals(listOf("domain"), reasons("bad_host.example.com"))
        assertEquals(listOf("domain"), reasons("__dmarc.example.com"))
        assertEquals(listOf("domain"), reasons("_dmarc_.example.com"))
    }

    @Test
    fun geoAttributeFormsCannotBypassExtOrPrivateScope() {
        // The @attribute forms of geoip:private and geoip:cn
        // are refused by name; the exact forms take the ext
        // rewrite.
        assertEquals(listOf("geoip"), reasons("geoip:private@ads"))
        assertEquals(listOf("geoip"), reasons("geoip:cn@ads"))
        val parsed = ManualRouting.parse("geoip:private\ngeoip:cn\ngeosite:google@ads")
        assertEquals(emptyList<ManualRouting.Invalid>(), parsed.invalid)
        val rules = ManualRouting.buildRules(parsed, includeGeo = true)
        assertEquals(
            listOf(
                "ext:geoip-only-cn-private.dat:private",
                "ext:geoip-only-cn-private.dat:cn",
            ),
            rules[1].jsonObject["ip"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        // A private entry handed to DnsConfig in the manual
        // scope is partitioned to localhost, never fakedns.
        val section = DnsConfig.buildDnsSection(
            routingActive = true,
            manualDomains = listOf("geosite:private@ads", "domain:localhost"),
        )
        val objects = serverObjects(section)
        val fakedns = objects.first {
            it["address"]!!.jsonPrimitive.content == "fakedns"
        }
        val fakednsDomains =
            fakedns["domains"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertFalse(fakednsDomains.contains("geosite:private@ads"))
        assertFalse(fakednsDomains.contains("domain:localhost"))
        val privateScope = objects.single {
            it["domains"]!!.jsonArray.map { d -> d.jsonPrimitive.content }
                .contains("geosite:private@ads")
        }
        assertEquals("localhost", privateScope["address"]!!.jsonPrimitive.content)
    }

    @Test
    fun dnsUnusableAddressesAreRefused() {
        fun dnsReasons(text: String) = ManualRouting.parseDns(text).invalid.map { it.reason }
        for (entry in listOf(
            "0.0.0.0", "::", "224.0.0.1", "239.255.255.255", "ff02::1",
            "255.255.255.255", "https://0.0.0.0/dns-query", "tcp://[::]",
            "quic://[ff02::1]", "https://255.255.255.255/dns-query",
            "::ffff:0.0.0.0", "::ffff:224.0.0.1", "tcp://224.0.0.1",
        )) {
            assertEquals(entry, listOf("dns"), dnsReasons(entry))
            assertTrue(entry, ManualRouting.parseDns(entry).servers.isEmpty())
        }
        // A loopback resolver stays a domestic user
        // choice; the remote road refuses it as private.
        assertEquals(listOf("127.0.0.1"), ManualRouting.parseDns("127.0.0.1").servers)
        assertEquals(
            listOf("private"),
            ManualRouting.parseDns("127.0.0.1", forRemote = true)
                .invalid.map { it.reason },
        )
    }

    @Test
    fun dnsTestEveryRemoteLegRidesTestInbound() {
        // Every remote shape rides the dedicated test
        // inbound, mirroring its serving road: a DoH
        // preset never meets the encrypted-DNS block, a
        // plain leg never meets the hijack, and no leg
        // can prove a manual or preset direct road.
        for (server in listOf(
            "216.146.35.35", "94.140.14.140", "64.6.64.6",
            "tcp://8.8.8.8", "tcp://dns.example.com:53",
            "https://8.8.8.8:53/dns-query",
            "https://8.8.8.8/dns-query", "https://1.1.1.1/dns-query",
            "https://9.9.9.9/dns-query", "tcp://8.8.8.8:5353",
            "https://unfiltered.adguard-dns.com/dns-query",
        )) {
            assertEquals(
                server,
                app.wayout.engine.CoreManager.DNS_TEST_PORT,
                DnsTest.remoteTestSocksPort(server),
            )
        }
        // Every remote and domestic preset server has a test
        // transport: no quic shape, which alone is unsupported.
        for (mode in listOf(
            "auto", "cloudflare", "google", "quad9",
            "adguard", "verisign", "dyn",
        )) {
            for (server in ManualRouting.dnsPresetServers(mode, "")) {
                assertFalse(server, server.startsWith("quic://"))
                assertEquals(
                    server,
                    app.wayout.engine.CoreManager.DNS_TEST_PORT,
                    DnsTest.remoteTestSocksPort(server),
                )
            }
        }
        for (mode in listOf(
            "system", "electro", "radar", "shecan", "yandex", "alidns",
        )) {
            for (server in ManualRouting.domesticDnsServers(mode, "")) {
                assertFalse(server, server.startsWith("quic://"))
            }
        }
        // A non-public remote literal and an unpinned
        // domestic hostname report unsupported, never a
        // false no-answer on the wrong road.
        assertTrue(DnsTest.testRemote("192.168.1.1").unsupported)
        assertTrue(
            DnsTest.testDomestic("https://dns.example.com/dns-query")
                .unsupported,
        )
    }

    @Test
    fun textCapDropsPartialLineWhole() {
        // A line straddling the character cap is refused
        // whole as limit, never parsed as the truncated
        // valid entry its head spells.
        val head = "example.com\n"
        val filler = "#".repeat(
            ManualRouting.MAX_TEXT_CHARS - head.length - 10,
        )
        val text = head + filler + "\npartial.example.com\n"
        val parsed = ManualRouting.parse(text)
        assertEquals(listOf("domain:example.com"), parsed.domainRules)
        assertEquals(1, parsed.invalid.size)
        assertEquals("limit", parsed.invalid[0].reason)
        // One huge line with no newline keeps nothing.
        val huge = ManualRouting.parse("a".repeat(70_000) + ".example.com")
        assertEquals(0, huge.entries)
        assertEquals(listOf("limit"), huge.invalid.map { it.reason })
    }

    @Test
    fun invalidCapIsExact() {
        fun invalidText(count: Int): String =
            (0 until count).joinToString("\n") { "bad_host$it.example.com" }
        val exact = ManualRouting.parse(invalidText(ManualRouting.MAX_INVALID))
        assertEquals(ManualRouting.MAX_INVALID, exact.invalid.size)
        assertTrue(exact.invalid.none { it.reason == "limit" })
        val over = ManualRouting.parse(
            invalidText(ManualRouting.MAX_INVALID + 50),
        )
        assertEquals(ManualRouting.MAX_INVALID, over.invalid.size)
        assertEquals("limit", over.invalid.last().reason)
        assertEquals(
            ManualRouting.MAX_INVALID + 1,
            over.invalid.last().line,
        )
    }

    @Test
    fun privateScopesSingleLabelReverseSpecialTrailingDot() {
        val parsed = ManualRouting.parse(
            "domain:printer\nfull:nas\n" +
                "domain:1.168.192.in-addr.arpa\n" +
                "domain:printer.local.\n" +
                "domain:host.invalid\ndomain:host.test\n" +
                "example.com",
        )
        assertEquals(emptyList<ManualRouting.Invalid>(), parsed.invalid)
        assertEquals(
            listOf("domain:example.com"),
            ManualRouting.directDomainScopes(parsed, includeGeo = true),
        )
        assertEquals(6, ManualRouting.privateDomainScopes(parsed, true).size)
        assertTrue(ManualRouting.isPrivateDomainScope("domain:printer.local."))
        assertTrue(ManualRouting.isPrivateDomainScope("full:nas."))
        assertFalse(ManualRouting.isPrivateDomainScope("domain:example.com."))
        // A bare public TLD keeps its public scope, the
        // Iran preset first among them.
        assertFalse(ManualRouting.isPrivateDomainScope("domain:ir"))
        assertTrue(ManualRouting.isPrivateDomainScope("full:ir"))
    }

    @Test
    fun remoteCustomRefusesNonPublicDomesticAllows() {
        for (entry in listOf(
            "192.168.1.1", "10.0.0.1", "172.16.0.1", "127.0.0.1",
            "169.254.1.1", "100.64.0.1", "198.18.0.1",
            "192.0.2.1", "203.0.113.1", "240.0.0.1",
            "https://192.168.1.1/dns-query", "tcp://[::1]",
            "tcp://[fd00::1]", "tcp://[fe80::1]",
            "::ffff:192.168.1.1", "64:ff9b::c0a8:101",
        )) {
            val remote = ManualRouting.parseDns(entry, forRemote = true)
            assertTrue(entry, remote.servers.isEmpty())
            assertEquals(entry, listOf("private"), remote.invalid.map { it.reason })
            assertEquals(
                emptyList<String>(),
                ManualRouting.dnsPresetServers("custom", entry),
            )
        }
        // The domestic road dials direct on the phone's
        // network, where a private resolver is legitimate.
        assertEquals(
            listOf("10.202.10.10"),
            ManualRouting.domesticDnsServers("custom", "10.202.10.10"),
        )
        assertEquals(
            listOf("192.168.1.1"),
            ManualRouting.parseDns("192.168.1.1").servers,
        )
    }

    @Test
    fun broadAndUnknownGeoWarningsRideValidation() {
        val parsed = ManualRouting.parse(
            "domain:ir\n0.0.0.0/0\nkeyword:ab\n" +
                "geosite:some-unknown-category\ngeoip:ir\n" +
                "example.com\ngeosite:google",
        )
        assertEquals(emptyList<ManualRouting.Invalid>(), parsed.invalid)
        assertEquals(
            listOf("broad", "broad", "broad", "geo-unknown", "broad"),
            parsed.warnings.map { it.reason },
        )
        assertEquals(
            listOf(1, 2, 3, 4, 5),
            parsed.warnings.map { it.line },
        )
    }

    @Test
    fun dnsAnswerOwnerCnameAndPublicValidation() {
        val query = DnsTest.buildQuery("example.com", 0x1234)
        fun nameBytes(name: String): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            for (label in name.split('.')) {
                out.write(label.length)
                out.write(label.toByteArray(Charsets.US_ASCII))
            }
            out.write(0)
            return out.toByteArray()
        }
        fun record(
            owner: ByteArray, type: Int, rdata: ByteArray,
        ): ByteArray = owner + byteArrayOf(
            0, type.toByte(), 0, 1, 0, 0, 0, 60,
            (rdata.size shr 8).toByte(), rdata.size.toByte(),
        ) + rdata
        fun response(records: List<ByteArray>): ByteArray {
            val bytes = query + records.fold(ByteArray(0)) { a, b -> a + b }
            bytes[2] = 0x81.toByte(); bytes[3] = 0x80.toByte()
            bytes[6] = (records.size shr 8).toByte()
            bytes[7] = records.size.toByte()
            return bytes
        }
        val pointer = byteArrayOf(0xC0.toByte(), 0x0C)
        val publicA = byteArrayOf(93, 184.toByte(), 216.toByte(), 34)
        // Owner is another name: not this answer.
        assertEquals(
            0,
            DnsTest.parseAnswers(
                response(
                    listOf(record(nameBytes("other.example.org"), 1, publicA)),
                ),
                0x1234,
            ),
        )
        // Private address for the public test name: refused.
        assertEquals(
            -1,
            DnsTest.parseAnswers(
                response(
                    listOf(
                        record(
                            pointer, 1,
                            byteArrayOf(192.toByte(), 168.toByte(), 1, 1),
                        ),
                    ),
                ),
                0x1234,
            ),
        )
        // CNAME chain to a public target, A for the target.
        assertEquals(
            1,
            DnsTest.parseAnswers(
                response(
                    listOf(
                        record(pointer, 5, nameBytes("cdn.example.net")),
                        record(nameBytes("cdn.example.net"), 1, publicA),
                    ),
                ),
                0x1234,
            ),
        )
        // CNAME to a private name: refused whole.
        assertEquals(
            -1,
            DnsTest.parseAnswers(
                response(
                    listOf(
                        record(pointer, 5, nameBytes("nas.local")),
                        record(nameBytes("nas.local"), 1, publicA),
                    ),
                ),
                0x1234,
            ),
        )
        // Count clamps.
        val many = response(
            List(40) { record(pointer, 1, publicA) },
        )
        assertEquals(DnsTest.MAX_ANSWERS, DnsTest.parseAnswers(many, 0x1234))
        // Trailing bytes refuse the packet.
        assertEquals(
            -1,
            DnsTest.parseAnswers(
                response(listOf(record(pointer, 1, publicA))) + byteArrayOf(0),
                0x1234,
            ),
        )
    }

    @Test
    fun parallelOnlySameShapePairs() {
        // AliDNS: DoH first under its shape tag, the plain
        // pair behind it races, the DoH server cannot race
        // a plain answer.
        val section = DnsConfig.buildDnsSection(
            routingActive = false,
            manualDomains = listOf("domain:example.com"),
            domesticServers = ManualRouting.domesticDnsServers("alidns", ""),
        )
        assertEquals(
            "true",
            section["enableParallelQuery"]!!.jsonPrimitive.content,
        )
        val domestic = serverObjects(section).filter {
            it["address"]!!.jsonPrimitive.content != "fakedns" &&
                it["domains"]!!.jsonArray
                .map { d -> d.jsonPrimitive.content } ==
                listOf("domain:example.com")
        }
        assertEquals(
            listOf("domestic-dns-https", "domestic-dns", "domestic-dns"),
            domestic.map { it["tag"]!!.jsonPrimitive.content },
        )
        // A lone https beside a lone plain server, no
        // same-shape pair anywhere: sequential.
        val unlike = DnsConfig.buildDnsSection(
            routingActive = false,
            manualDomains = listOf("domain:example.com"),
            domesticServers = listOf(
                "https://dns.alidns.com/dns-query", "223.5.5.5",
            ),
            remoteServers = listOf("https://1.1.1.1/dns-query", "9.9.9.9"),
        )
        assertEquals(
            "false",
            unlike["enableParallelQuery"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun failClosedDnsSectionShapes() {
        // No remote server stands for an empty list, and a
        // non-public remote literal drops at the section.
        val noRemote = DnsConfig.buildDnsSection(
            routingActive = false,
            remoteServers = emptyList(),
        )
        assertEquals(1, serversOf(noRemote).size)
        val privateRemote = DnsConfig.buildDnsSection(
            routingActive = false,
            remoteServers = listOf("192.168.1.1"),
        )
        assertEquals(1, serversOf(privateRemote).size)
        // Empty domestic with a direct scope: a refused
        // finalQuery server, never localhost, never remote.
        val noDomestic = DnsConfig.buildDnsSection(
            routingActive = false,
            manualDomains = listOf("domain:example.com"),
            domesticServers = emptyList(),
        )
        val scoped = serverObjects(noDomestic).filter {
            it["domains"]!!.jsonArray
                .map { d -> d.jsonPrimitive.content } ==
                listOf("domain:example.com")
        }
        assertEquals(2, scoped.size)
        assertEquals(
            "tcp://127.0.0.1:9",
            scoped[1]["address"]!!.jsonPrimitive.content,
        )
        assertEquals(
            "true",
            scoped[1]["finalQuery"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun rebindingGuardOrderAndLanFakeBlock() {
        val rules = RoutingRules.buildRules().map { it.jsonObject }
        fun indexOf(predicate: (JsonObject) -> Boolean): Int =
            rules.indexOfFirst(predicate)
        val guard = indexOf { rule ->
            rule["outboundTag"]!!.jsonPrimitive.content == "block" &&
                rule["domain"]?.jsonArray
                    ?.map { it.jsonPrimitive.content } == listOf("regexp:.+")
        }
        assertTrue(guard >= 0)
        val guardIps = rules[guard]["ip"]!!.jsonArray
            .map { it.jsonPrimitive.content }
        assertTrue(guardIps.contains("192.168.0.0/16"))
        assertTrue(guardIps.contains("127.0.0.0/8"))
        assertTrue(guardIps.contains("198.18.0.0/15"))
        assertTrue(guardIps.contains("fc00::/7"))
        // Private and Iran domain exemptions stand ahead
        // of the guard; the LAN-IP and bittorrent direct
        // rules stand behind it. Manual rules ride ahead
        // of the whole preset in CoreManager.
        val iran = indexOf { rule ->
            rule["domain"]?.jsonArray
                ?.map { it.jsonPrimitive.content }
                ?.contains("domain:ir") == true
        }
        val privateScope = indexOf { rule ->
            rule["domain"]?.jsonArray
                ?.map { it.jsonPrimitive.content }
                ?.contains("domain:local") == true
        }
        val lanIp = indexOf { rule ->
            rule["ip"]?.jsonArray
                ?.map { it.jsonPrimitive.content }
                ?.contains("ext:geoip-only-cn-private.dat:private") == true
        }
        assertTrue(privateScope in 0 until guard)
        assertTrue(iran in 0 until guard)
        assertTrue(lanIp > guard)
        // The private scope never joins the fakedns scope.
        assertFalse(
            RoutingRules.directDomains().contains("domain:local"),
        )
        // LAN guard blocks the fake pools and the
        // translated and special ranges.
        val lan = RoutingRules.lanGuardRules().map { it.jsonObject }
        val lanIps = lan[0]["ip"]!!.jsonArray
            .map { it.jsonPrimitive.content }
        for (cidr in listOf(
            "198.18.0.0/15", "fc00::/18", "192.12.109.0/24",
            "2001:3::/32", "3fff::/20",
            "::ffff:0:7f00:0/104", "64:ff9b::c612:0/111",
            "2002:c612::/31",
        )) {
            assertTrue(cidr, lanIps.contains(cidr))
        }
        // Private LAN space itself still chains, ordered.
        assertFalse(lanIps.contains("192.168.0.0/16"))
        assertFalse(lanIps.contains("fc00::/7"))
    }
}
