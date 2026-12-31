// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.DnsConfig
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
 * Manual bypass core half and the restored v0.9.19 DNS road:
 * the parser refuses by name instead of dropping, manual
 * rules are internal-inbound direct only, geo entries drop
 * in the routing-off shape while plain entries and their
 * FakeDNS scope stand, FakeDNS heads the servers with no
 * skipFallback so a foreign name answers fake at once and
 * the exit resolves its domain, domestic localhost answers
 * the direct names scoped, and the Google DoH fallback
 * rides the exit. No user-chosen DNS stands anywhere.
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

    private fun serversOf(section: JsonObject): JsonArray = section["servers"]!!.jsonArray

    // Scoped servers only (FakeDNS, domestic, private):
    // the remote fallback is a bare string with no domains.
    private fun serverObjects(section: JsonObject): List<JsonObject> =
        serversOf(section).filterIsInstance<JsonObject>()
            .filter { it["domains"] != null }

    @Test
    fun dnsSectionRestoresV0919Road() {
        // Routing off, no manual names: FakeDNS heads the
        // servers unscoped and without skipFallback, so a
        // foreign name answers fake at once and the exit
        // resolves its domain. The private localhost scope
        // stands beside it, and PattNG's remote Google DoH
        // default is the fallback last. No domestic server
        // stands without a direct scope.
        val off = DnsConfig.buildDnsSection(routingActive = false)
        assertEquals(3, serversOf(off).size)
        val fakeOff = serversOf(off)[0].jsonObject
        assertEquals("fakedns", fakeOff["address"]!!.jsonPrimitive.content)
        assertEquals(null, fakeOff["domains"])
        assertEquals(null, fakeOff["skipFallback"])
        val privateOff = serversOf(off)[1].jsonObject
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
        assertEquals(
            "https://8.8.8.8/dns-query",
            serversOf(off)[2].jsonPrimitive.content,
        )
        assertEquals(
            "true",
            off["disableFallbackIfMatch"]!!.jsonPrimitive.content,
        )
        assertEquals("dns-module", off["tag"]!!.jsonPrimitive.content)
        // No selected-resolver machinery stands: no parallel
        // race, no optimistic cache, no per-server timeout.
        assertEquals(null, off["enableParallelQuery"])
        assertEquals(null, off["serveStale"])
        assertFalse(off.toString().contains("timeoutMs"))
        assertFalse(off.toString().contains("plain-dns"))
        // Routing on: FakeDNS scoped to the preset direct
        // names, still no skipFallback, domestic localhost
        // scoped to the same names beside it.
        val on = DnsConfig.buildDnsSection(routingActive = true)
        val fakedns = serversOf(on)[0].jsonObject
        assertEquals("fakedns", fakedns["address"]!!.jsonPrimitive.content)
        assertEquals(null, fakedns["skipFallback"])
        val fakednsDomains =
            fakedns["domains"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(fakednsDomains.contains("domain:ir"))
        assertFalse(fakednsDomains.contains("geosite:private"))
        val domestic = serversOf(on)[1].jsonObject
        assertEquals("localhost", domestic["address"]!!.jsonPrimitive.content)
        assertEquals(
            fakednsDomains,
            domestic["domains"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals("true", domestic["skipFallback"]!!.jsonPrimitive.content)
        assertEquals("true", domestic["finalQuery"]!!.jsonPrimitive.content)
        // The rules, whole and in order: guest port 53 to
        // the exit, internal port 53 into dns-out, domestic
        // localhost direct, the resolver module through the
        // exit. No test inbound, no plain road to Aether.
        val rules = DnsConfig.buildRules().map { it.jsonObject }
        assertEquals(4, rules.size)
        val byInbound = rules.map { rule ->
            rule["inboundTag"]!!.jsonArray
                .map { it.jsonPrimitive.content } to
                rule["outboundTag"]!!.jsonPrimitive.content
        }
        assertEquals(
            listOf(
                listOf("socks-lan") to "proxy",
                listOf("socks") to "dns-out",
                listOf("domestic-dns") to "direct",
                listOf("dns-module") to "proxy",
            ),
            byInbound,
        )
        assertEquals("53", rules[0]["port"]!!.jsonPrimitive.content)
        assertEquals("53", rules[1]["port"]!!.jsonPrimitive.content)
        assertFalse(rules.toString().contains("socks-dns-test"))
        assertFalse(rules.toString().contains("plain-dns"))
        assertFalse(rules.toString().contains("proxy-proxy-1"))
    }

    @Test
    fun manualDomainsJoinFakednsAndDomesticRoutingOff() {
        val manual = listOf("domain:example.com", "full:exact.example.org")
        val section = DnsConfig.buildDnsSection(
            routingActive = false,
            manualDomains = manual,
        )
        // FakeDNS heads the servers, scoped to the manual
        // names, no skipFallback: a foreign name still
        // answers fake at once beside the manual scope.
        val fakedns = serversOf(section)[0].jsonObject
        assertEquals("fakedns", fakedns["address"]!!.jsonPrimitive.content)
        assertEquals(null, fakedns["skipFallback"])
        assertEquals(
            manual,
            fakedns["domains"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        // Domestic localhost scoped to the same manual
        // names, finalQuery, so a manual direct name
        // resolves on the phone in either routing state.
        val objects = serverObjects(section)
        val domestic = objects.filter {
            it["address"]!!.jsonPrimitive.content == "localhost" &&
                it["domains"]!!.jsonArray.map { d -> d.jsonPrimitive.content } == manual
        }
        assertEquals(1, domestic.size)
        assertEquals("domestic-dns", domestic[0]["tag"]!!.jsonPrimitive.content)
        assertEquals(true, domestic[0]["finalQuery"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("true", domestic[0]["skipFallback"]!!.jsonPrimitive.content)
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
        // The remote fallback is PattNG's Google DoH
        // default alone, a bare string last, and the hosts
        // map stands verbatim.
        assertEquals(
            "https://8.8.8.8/dns-query",
            serversOf(section).last().jsonPrimitive.content,
        )
        val hosts = section["hosts"]!!.jsonObject
        assertTrue(
            hosts["dns.google"]!!.jsonArray
                .map { it.jsonPrimitive.content }
                .containsAll(listOf("8.8.8.8", "8.8.4.4")),
        )
        // No encrypted-DNS block stands (removed
        // 2026-12-26, it degraded real connections): no
        // rule blocks port 853, a known DoH domain or a
        // known DoH address on the internal inbound.
        // Browser and system encrypted DNS ride the tunnel
        // like ordinary traffic.
        val rules = DnsConfig.buildRules()
        val internalBlocks = rules.map { it.jsonObject }.filter {
            it["outboundTag"]!!.jsonPrimitive.content == "block" &&
                it["inboundTag"]?.jsonArray
                    ?.map { tag -> tag.jsonPrimitive.content } == listOf("socks")
        }
        assertTrue(internalBlocks.isEmpty())
        assertFalse(rules.toString().contains("\"853\""))
        assertFalse(rules.toString().contains("dns.google"))
        assertFalse(rules.toString().contains("cloudflare-dns.com"))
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
        // One domestic localhost object carrying the merged
        // preset plus manual scope, skipFallback and
        // finalQuery; FakeDNS ahead of it carries no
        // skipFallback.
        val domestic = objects.filter {
            it["address"]!!.jsonPrimitive.content == "localhost" &&
                it["domains"]!!.jsonArray.map { d -> d.jsonPrimitive.content } ==
                fakednsDomains
        }
        assertEquals(1, domestic.size)
        assertEquals(null, fakedns["skipFallback"])
        assertEquals("true", domestic.last()["finalQuery"]!!.jsonPrimitive.content)
        assertEquals("true", domestic.last()["skipFallback"]!!.jsonPrimitive.content)
        // Routing on, the private scope also names
        // geosite:private, which neither FakeDNS nor the
        // domestic scope carries.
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
    fun rebindingGuardOrderAndLanFakeBlock() {
        val rules = RoutingRules.buildRules(RoutingRules.Preset.IRAN).map { it.jsonObject }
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
            RoutingRules.directDomains(RoutingRules.Preset.IRAN).contains("domain:local"),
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
