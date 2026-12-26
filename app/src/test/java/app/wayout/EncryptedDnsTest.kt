// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * The encrypted-DNS block was removed completely on
 * 2026-12-26 because it degraded real connections, and
 * the whole user-chosen DNS feature with it. No block
 * rule, list, counter or warning may quietly return:
 * browser and system encrypted DNS ride the tunnel like
 * ordinary traffic, and the v0.9.19 FakeDNS road stands
 * without either.
 */
class EncryptedDnsBlockTest {

    private fun source(path: String): String {
        val candidates = listOf(
            File("src/main/java/app/wayout/$path"),
            File("app/src/main/java/app/wayout/$path"),
        )
        return candidates.first { it.exists() }.readText()
    }

    @Test
    fun noEncryptedDnsBlockStands() {
        val main = source("MainActivity.kt")
        val dns = source("engine/DnsConfig.kt")
        val engine = source("engine/Engine.kt")
        val connections = source("engine/Connections.kt")
        val core = source("engine/CoreManager.kt")
        for (text in listOf(main, dns, engine, connections, core)) {
            assertFalse(text.contains("EncryptedDns"))
            assertFalse(text.contains("privateDnsStrict"))
            assertFalse(text.contains("HaGeZi"))
            assertFalse(text.contains("hagezi"))
            assertFalse(text.contains("blocked853"))
            assertFalse(text.contains("blockedDoh"))
            assertFalse(text.contains("encrypted-dns-domains"))
            assertFalse(text.contains("encrypted-dns-ips"))
        }
        // The serving-config shape itself, no internal
        // block rule and no 853 rule, is pinned by
        // ManualRoutingTest. PattNG's hosts pins such as
        // dns.google stand: they are the fallback road's
        // address book, not a block.
    }
}
