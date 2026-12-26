// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The TUN advertises private DNS in both families, so
 * system queries meet the port-53 hijack and no known
 * provider address stands for a browser or Android to
 * auto-upgrade. This feeds the v0.9.19 FakeDNS road; no
 * encrypted-DNS block stands beside it.
 */
class TunDnsTest {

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
        assertFalse(source.contains("addDnsServer(\"1.1.1.1\")"))
        assertFalse(source.contains("addDnsServer(\"8.8.8.8\")"))
    }
}
