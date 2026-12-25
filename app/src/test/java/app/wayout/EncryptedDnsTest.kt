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
 * Xray block rules (853 any destination, 443 listed
 * domain suffix or address, seed included), and the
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
            EncryptedDns.Attempt.DOH_443,
            EncryptedDns.classify("dns.google", 443),
        )
        assertEquals(
            EncryptedDns.Attempt.DOH_443,
            EncryptedDns.classify("mozilla.cloudflare-dns.com", 443),
        )
        // Listed address on 443, IPv4 and seed IPv6.
        assertEquals(
            EncryptedDns.Attempt.DOH_443,
            EncryptedDns.classify("8.8.8.8", 443),
        )
        assertEquals(
            EncryptedDns.Attempt.DOH_443,
            EncryptedDns.classify("2606:4700::6810:f8f9", 443),
        )
        // Seed-only domain the list misses.
        assertEquals(
            EncryptedDns.Attempt.DOH_443,
            EncryptedDns.classify("cloudflare-ech.com", 443),
        )
        // Ordinary traffic stands.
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
}
