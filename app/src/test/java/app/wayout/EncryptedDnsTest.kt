// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.EncryptedDns
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Encrypted-DNS list pins: the bundled HaGeZi snapshot
 * parses whole inside bounds, the parser refuses a torn
 * or foreign body whole, classification mirrors the
 * Xray block rules (853 any destination, listed domain
 * suffix or address on any port but 53, seed included),
 * and the
 * TUN advertises private DNS in both families.
 */
class EncryptedDnsTest {

    @After
    fun tearDown() {
        EncryptedDns.installForTest(null)
    }

    private fun asset(name: String): String {
        // Unit tests run from the module dir in CI and
        // from the stage root in the local harness; try
        // both roads, fail loud if neither stands.
        val candidates = listOf(
            File("src/main/assets/$name"),
            File("app/src/main/assets/$name"),
        )
        val file = candidates.firstOrNull { it.isFile }
        assertNotNull("asset $name not found", file)
        return file!!.readText()
    }

    @Test
    fun bundledSnapshotParsesWhole() {
        val parsed = EncryptedDns.parse(
            asset("encrypted-dns-domains.txt"),
            asset("encrypted-dns-ips.txt"),
        )
        assertNotNull(parsed)
        parsed!!
        assertTrue(parsed.version.isNotEmpty())
        assertTrue(parsed.domains.size >= EncryptedDns.MIN_DOMAINS)
        assertTrue(parsed.ips.size >= EncryptedDns.MIN_IPS)
        // The providers beside the dropdown stand listed.
        assertTrue("dns.google" in parsed.domains)
        assertTrue("cloudflare-dns.com" in parsed.domains)
        assertTrue("8.8.8.8" in parsed.ips)
        assertTrue("1.1.1.1" in parsed.ips)
        // Dyn, the plain preset road, is not a DoH
        // endpoint and must never be blocked by address.
        assertFalse("216.146.35.35" in parsed.ips)
        assertFalse("216.146.36.36" in parsed.ips)
    }

    @Test
    fun parserRefusesTornOrForeignBodiesWhole() {
        val domains = asset("encrypted-dns-domains.txt")
        val ips = asset("encrypted-dns-ips.txt")
        // No version header: not this list.
        assertNull(
            EncryptedDns.parse(
                domains.lineSequence()
                    .filter { !it.startsWith("# Version:") }
                    .joinToString("\n"),
                ips,
            ),
        )
        // One malformed domain refuses the pair whole.
        assertNull(EncryptedDns.parse(domains + "\nnot a domain!\n", ips))
        // One malformed address refuses the pair whole.
        assertNull(EncryptedDns.parse(domains, ips + "\n999.1.1.1\n"))
        // A truncated list under the floor refuses whole.
        assertNull(
            EncryptedDns.parse(
                domains.lineSequence().take(100).joinToString("\n"),
                ips,
            ),
        )
    }

    @Test
    fun classifyMirrorsBlockRules() {
        EncryptedDns.installForTest(
            EncryptedDns.parse(
                asset("encrypted-dns-domains.txt"),
                asset("encrypted-dns-ips.txt"),
            ),
        )
        // All of 853, any destination, either family.
        assertEquals(
            EncryptedDns.Attempt.DOT_853,
            EncryptedDns.classify("example.com", 853),
        )
        assertEquals(
            EncryptedDns.Attempt.DOT_853,
            EncryptedDns.classify("2001:db8::1", 853),
        )
        // Listed domain and its subdomains on 443.
        assertEquals(
            EncryptedDns.Attempt.DOH_LISTED,
            EncryptedDns.classify("dns.google", 443),
        )
        assertEquals(
            EncryptedDns.Attempt.DOH_LISTED,
            EncryptedDns.classify("mozilla.cloudflare-dns.com", 443),
        )
        // Listed address on 443, IPv4 and seed IPv6.
        assertEquals(
            EncryptedDns.Attempt.DOH_LISTED,
            EncryptedDns.classify("8.8.8.8", 443),
        )
        assertEquals(
            EncryptedDns.Attempt.DOH_LISTED,
            EncryptedDns.classify("2606:4700::6810:f8f9", 443),
        )
        // Seed-only domain the list misses.
        assertEquals(
            EncryptedDns.Attempt.DOH_LISTED,
            EncryptedDns.classify("cloudflare-ech.com", 443),
        )
        // Alternate ports are the same bypass, counted
        // the same; trailing dot and canonical address
        // spellings read as the one endpoint.
        assertEquals(
            EncryptedDns.Attempt.DOH_LISTED,
            EncryptedDns.classify("dns.google", 8443),
        )
        assertEquals(
            EncryptedDns.Attempt.DOH_LISTED,
            EncryptedDns.classify("dns.google.", 443),
        )
        assertEquals(
            EncryptedDns.Attempt.DOH_LISTED,
            EncryptedDns.classify(
                "2606:4700:0000:0000:0000:0000:6810:F8F9", 443,
            ),
        )
        assertEquals(
            EncryptedDns.Attempt.DOH_LISTED,
            EncryptedDns.classify("::ffff:8.8.8.8", 443),
        )
        // Ordinary traffic stands, and port 53 to a listed
        // endpoint is the hijack answering, not a block.
        assertEquals(
            EncryptedDns.Attempt.NONE,
            EncryptedDns.classify("example.com", 443),
        )
        assertEquals(
            EncryptedDns.Attempt.NONE,
            EncryptedDns.classify("dns.google", 53),
        )
        assertEquals(
            EncryptedDns.Attempt.NONE,
            EncryptedDns.classify("216.146.35.35", 443),
        )
    }

    @Test
    fun countsClearWithSession() {
        EncryptedDns.installForTest(null)
        EncryptedDns.noteAttempt("example.com", 853)
        EncryptedDns.noteAttempt("dns.google", 443)
        EncryptedDns.noteAttempt("example.com", 443)
        assertEquals(1L to 1L, EncryptedDns.counts())
        EncryptedDns.clearCounts()
        assertEquals(0L to 0L, EncryptedDns.counts())
    }

    @Test
    fun tunAdvertisesPrivateDnsBothFamilies() {
        val candidates = listOf(
            File("src/main/java/app/wayout/WayOutVpnService.kt"),
            File("app/src/main/java/app/wayout/WayOutVpnService.kt"),
        )
        val source = candidates.firstOrNull { it.isFile }!!.readText()
        assertTrue(source.contains("addDnsServer(TUN_DNS)"))
        assertTrue(source.contains("addDnsServer(TUN_DNS6)"))
        assertTrue(source.contains("addRoute(TUN_DNS, 32)"))
        assertTrue(source.contains("addRoute(TUN_DNS6, 128)"))
        assertTrue(source.contains("\"172.19.0.2\""))
        assertTrue(source.contains("\"fc00::172:19:0:2\""))
        // Never a known provider address as TUN DNS.
        assertFalse(source.contains("addDnsServer(\"1.1.1.1\")"))
        assertFalse(source.contains("addDnsServer(\"8.8.8.8\")"))
    }

    @Test
    fun parserCountsDistinctAndHeader() {
        val domains = asset("encrypted-dns-domains.txt")
        val ips = asset("encrypted-dns-ips.txt")
        // Duplicate padding cannot meet the floor: a
        // handful of distinct domains repeated past the
        // minimum still refuses, on bounds or header count.
        val lines = domains.lineSequence().toList()
        val header = lines.filter { it.startsWith("#") }
        val entries = lines.filter {
            it.isNotEmpty() && !it.startsWith("#")
        }.take(10)
        val padded = (header + List(200) { entries }.flatten())
            .joinToString("\n")
        assertNull(EncryptedDns.parse(padded, ips))
        // Header count that does not match the distinct
        // count refuses whole, with its reason named.
        val wrongCount = domains.replace(
            Regex("# Number of entries: \\d+"),
            "# Number of entries: 1",
        )
        val outcome = EncryptedDns.parseWithReason(wrongCount, ips)
        assertNull(outcome.lists)
        assertEquals("header-count", outcome.reason)
        // No header count at all refuses the same way.
        val noCount = domains.lineSequence()
            .filter { !it.startsWith("# Number of entries:") }
            .joinToString("\n")
        assertEquals(
            "header-count",
            EncryptedDns.parseWithReason(noCount, ips).reason,
        )
        // Duplicate addresses do not inflate the count.
        val dupIps = ips + "\n" + ips
        val parsed = EncryptedDns.parse(domains, dupIps)
        assertNotNull(parsed)
        assertEquals(parsed!!.ips.size, parsed.ips.distinct().size)
    }

    @Test
    fun versionCompareIsNumeric() {
        assertTrue(EncryptedDns.compareVersions("2026.10", "2026.9") > 0)
        assertTrue(EncryptedDns.compareVersions("2026.9", "2026.10") < 0)
        assertEquals(0, EncryptedDns.compareVersions("2026.09", "2026.9"))
        assertTrue(
            EncryptedDns.compareVersions("2026.1225.0802.16", "2026.1225.0802.9") > 0,
        )
        assertTrue(EncryptedDns.compareVersions("not-a-version", "2026.1") < 0)
    }
}
