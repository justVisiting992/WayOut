// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.LanSharingPolicy
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Local network sharing default (user order 2026-12-21):
 * sharing stood on by default, so every fresh install
 * carried the guest SOCKS inbound and the session wake
 * lock that keeps the CPU awake for guests with the screen
 * off, and Android battery use showed it. Now absent means
 * off: a fresh install and an existing install that only
 * rode the old implicit on both land off, an explicitly
 * stored choice stands either way, and an unrelated
 * settings save writes no LAN key, so a stored value keeps
 * meaning the user chose it. Disabled, the share panel is
 * only the enable-first message, in all four languages,
 * with no address read and no poll behind it; the guest
 * inbound and the wake lock stay gated on the same fact.
 */
class LanSharingDefaultTest {

    @Test
    fun absentKeyResolvesOff() {
        // Fresh install, and existing implicit-on install:
        // no stored choice, sharing off.
        assertFalse(LanSharingPolicy.resolve(null))
    }

    @Test
    fun explicitChoiceStandsEitherWay() {
        assertTrue(LanSharingPolicy.resolve(true))
        assertFalse(LanSharingPolicy.resolve(false))
    }

    private fun changed(
        stagedSharing: Boolean = false,
        stagedAuth: Boolean = false,
        stagedUsername: String = "",
        stagedPassword: String = "",
        stagedPort: Int = 11080,
        savedSharing: Boolean = false,
        savedAuth: Boolean = false,
        savedUsername: String = "",
        savedPassword: String = "",
        savedPort: Int = 11080,
    ): Boolean = LanSharingPolicy.settingsChanged(
        stagedSharing, stagedAuth, stagedUsername, stagedPassword, stagedPort,
        savedSharing, savedAuth, savedUsername, savedPassword, savedPort,
    )

    @Test
    fun unrelatedSaveWritesNoLanKeys() {
        // Absent key, staged values read back from the off
        // default: saving anything else is not a LAN edit,
        // so the sharing key stays absent instead of
        // materializing a choice the user never made.
        assertFalse(changed())
        // Explicit on, untouched in the panel: also no edit,
        // the stored true simply stands.
        assertFalse(changed(stagedSharing = true, savedSharing = true))
    }

    @Test
    fun realLanEditWrites() {
        assertTrue(changed(stagedSharing = true))
        assertTrue(changed(stagedSharing = false, savedSharing = true))
        assertTrue(changed(stagedAuth = true))
        assertTrue(changed(stagedUsername = "guest"))
        assertTrue(changed(stagedPassword = "secret"))
        assertTrue(changed(stagedPort = 11081))
    }

    @Test
    fun enableFirstMessageReadsInEveryLanguage() {
        val message =
            "Sharing is off.\nTurn on Share on local network in Settings, then reconnect."
        assertEquals(message, L10n.translate(message, L10n.ENGLISH))
        assertEquals(
            "اشتراک‌گذاری خاموش است.\n«اشتراک‌گذاری در شبکهٔ محلی» را در تنظیمات روشن کنید و دوباره وصل شوید.",
            L10n.translate(message, L10n.PERSIAN),
        )
        assertEquals(
            "分享未开启。\n请在“设置”中开启“在局域网中分享”，然后重新连接。",
            L10n.translate(message, L10n.CHINESE),
        )
        assertEquals(
            "Общий доступ выключен.\nВключите «Доступ по локальной сети» в настройках и переподключитесь.",
            L10n.translate(message, L10n.RUSSIAN),
        )
    }

    @Test
    fun noLocalNetworkMessageReadsInEveryLanguage() {
        // Enabled, but no Wi-Fi, hotspot or other LAN road:
        // its own message, distinct from sharing off, and
        // no reopen instruction, the live poll lands the QR
        // when a network appears.
        val message = "No local network found.\nJoin Wi-Fi or start your hotspot."
        assertEquals(message, L10n.translate(message, L10n.ENGLISH))
        assertEquals(
            "شبکهٔ محلی پیدا نشد.\nبه \u2066Wi-Fi\u2069 وصل شوید یا هات‌اسپات را روشن کنید.",
            L10n.translate(message, L10n.PERSIAN),
        )
        assertEquals(
            "未找到局域网。\n请连接 Wi-Fi 或开启热点。",
            L10n.translate(message, L10n.CHINESE),
        )
        assertEquals(
            "Локальная сеть не найдена.\nПодключитесь к Wi-Fi или включите точку доступа.",
            L10n.translate(message, L10n.RUSSIAN),
        )
    }

    @Test
    fun noAddressStatusNamesConnectionInEveryLanguage() {
        // With no address there is nothing to scan, so the
        // status names the connection alone, never Ready to
        // scan and never a scan instruction.
        val connected = "WayOut is connected."
        val disconnected = "WayOut is not connected. Connect first."
        val connecting = "WayOut is connecting."
        assertEquals("\u2066WayOut\u2069 وصل است.", L10n.translate(connected, L10n.PERSIAN))
        assertEquals("WayOut 已连接。", L10n.translate(connected, L10n.CHINESE))
        assertEquals("WayOut подключён.", L10n.translate(connected, L10n.RUSSIAN))
        assertEquals(
            "\u2066WayOut\u2069 وصل نیست. اول وصل شوید.",
            L10n.translate(disconnected, L10n.PERSIAN),
        )
        assertEquals("WayOut 未连接。请先连接。", L10n.translate(disconnected, L10n.CHINESE))
        assertEquals(
            "WayOut не подключён. Сначала подключитесь.",
            L10n.translate(disconnected, L10n.RUSSIAN),
        )
        assertEquals(
            "\u2066WayOut\u2069 در حال وصل شدن است.",
            L10n.translate(connecting, L10n.PERSIAN),
        )
        assertEquals("WayOut 正在连接。", L10n.translate(connecting, L10n.CHINESE))
        assertEquals("WayOut подключается.", L10n.translate(connecting, L10n.RUSSIAN))
    }

    @Test
    fun onlyGuestReachableInterfacesStandAsShareAddress() {
        // Tethering roads, gateway first in Engine.
        for (name in listOf("ap0", "softap0", "swlan0", "rndis0", "ncm0", "bt-pan", "wlan1")) {
            assertTrue(name, LanSharingPolicy.isTetheringInterface(name))
        }
        assertFalse(LanSharingPolicy.isTetheringInterface("wlan0"))
        // LAN roads a guest can dial.
        for (name in listOf("wlan0", "eth0", "p2p0")) {
            assertTrue(name, LanSharingPolicy.isLanInterface(name))
        }
        // Site-local but unreachable by a guest: never the
        // share address, so no fake QR over mobile data or
        // the TUN alone.
        for (name in listOf("tun0", "rmnet0", "ccmni0", "lo")) {
            assertFalse(name, LanSharingPolicy.isLanInterface(name))
            assertFalse(name, LanSharingPolicy.isTetheringInterface(name))
        }
    }

    private fun source(path: String): String {
        val candidates = listOf(
            File("src/main/$path"),
            File("app/src/main/$path"),
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("$path not found from ${File(".").absolutePath}")
        return file.readText()
    }

    @Test
    fun engineReadsStoredChoiceNotDefaultOn() {
        val engine = source("java/app/wayout/engine/Engine.kt")
        assertTrue(engine.contains("LanSharingPolicy.resolve(stored)"))
        assertFalse(engine.contains("KEY_LAN_SHARING, true"))
    }

    @Test
    fun guestInboundAndWakeLockStayGatedOnSharing() {
        val core = source("java/app/wayout/engine/CoreManager.kt")
        val sharingGate = core.indexOf("if (prefs.sharing)")
        val guestInbound = core.indexOf("put(\"tag\", \"socks-lan\")")
        assertTrue(sharingGate >= 0 && guestInbound > sharingGate)

        val service = source("java/app/wayout/WayOutVpnService.kt")
        val wakeGate = service.indexOf("if (!Engine.lanSharing(this)) return")
        val wakeLock = service.indexOf("newWakeLock(")
        assertTrue(wakeGate >= 0 && wakeLock > wakeGate)
    }

    @Test
    fun disabledPanelReadsNoAddressAndStartsNoPoll() {
        val main = source("java/app/wayout/MainActivity.kt")
        val panelStart = main.indexOf("private fun showShareProxyPanel()")
        val panelEnd = main.indexOf("private fun showAboutPanel()")
        assertTrue(panelStart >= 0 && panelEnd > panelStart)
        val panel = main.substring(panelStart, panelEnd)
        // The disabled branch lands before any address,
        // port or credential read, so the message is the
        // whole page and nothing guest-shaped is touched.
        val disabledBranch = panel.indexOf("if (!Engine.lanSharing(this))")
        val addressRead = panel.indexOf("Engine.lanShareAddress(this)")
        assertTrue(disabledBranch >= 0 && addressRead > disabledBranch)
        // The refresh poll reposts only while sharing stands.
        assertTrue(panel.contains("if (Engine.lanSharing(this@MainActivity))"))
        // Enabled with no address: the honest message, no
        // stale reopen instruction, and the QR, address and
        // URI block stands behind a real address only.
        assertTrue(panel.contains("No local network found."))
        assertFalse(panel.contains("then reopen this panel"))
        assertTrue(panel.contains("if (address != null) {"))
        // An unrelated settings save writes no LAN keys.
        assertTrue(main.contains("if (lanSettingsChanged)"))
    }
}
