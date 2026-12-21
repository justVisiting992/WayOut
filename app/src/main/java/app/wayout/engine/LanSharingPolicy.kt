// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

/**
 * Pure local network sharing policy, separated from
 * SharedPreferences so the default and the settings-save
 * write rule are unit-testable.
 *
 * Sharing defaults off (user order 2026-12-21): while it
 * stands, the serving core carries a guest SOCKS inbound
 * and the session holds a partial wake lock so guests keep
 * serving with the screen off, and that CPU wake showed in
 * Android battery use for every fresh install that never
 * asked to share. PattNG, whose proxy sharing this copies,
 * defaults off too. An explicitly stored choice is the
 * user's own and stands either way; no stored choice means
 * off, so a fresh install and an existing install that only
 * ever rode the old implicit on both land off, and turning
 * sharing on is a deliberate Settings choice from here.
 */
object LanSharingPolicy {

    /** Stored choice wins; absent key is off, never implicit on. */
    fun resolve(stored: Boolean?): Boolean = stored ?: false

    /**
     * Whether a settings save really edits the LAN values.
     * The staged save used to write every LAN key on any
     * save, which materialized the old implicit on into a
     * stored true for users who only changed, say, the
     * theme, and made a stored value stop meaning the user
     * chose it. Now only a real LAN edit writes the LAN
     * keys, so absent stays absent and a stored choice
     * stays the user's own. The staged username arrives
     * trimmed, the shape the store keeps.
     */
    /**
     * A tethering interface: Android raises its own for the
     * hotspot (ap, softap, swlan, a second wlan), USB
     * (rndis, ncm) and Bluetooth (bt-pan), holding the
     * gateway address guests dial.
     */
    fun isTetheringInterface(name: String): Boolean {
        val lower = name.lowercase()
        return lower.startsWith("ap") || lower.startsWith("softap") ||
            lower.startsWith("swlan") || lower.startsWith("rndis") ||
            lower.startsWith("ncm") || lower.startsWith("bt-pan") ||
            (lower.startsWith("wlan") && lower != "wlan0")
    }

    /**
     * An interface whose site-local address a guest can
     * really dial: Wi-Fi, Ethernet or Wi-Fi Direct. The
     * TUN and cellular interfaces also carry site-local
     * addresses, and neither is reachable by a guest, so
     * they never stand as the share address; with no
     * tethering and no such interface there is no address
     * to show, and the panel says so instead of dressing
     * an unreachable address as a QR.
     */
    fun isLanInterface(name: String): Boolean {
        val lower = name.lowercase()
        return lower.startsWith("wlan") || lower.startsWith("eth") ||
            lower.startsWith("p2p")
    }

    fun settingsChanged(
        stagedSharing: Boolean,
        stagedAuth: Boolean,
        stagedUsername: String,
        stagedPassword: String,
        stagedPort: Int,
        savedSharing: Boolean,
        savedAuth: Boolean,
        savedUsername: String,
        savedPassword: String,
        savedPort: Int,
    ): Boolean =
        stagedSharing != savedSharing ||
            stagedAuth != savedAuth ||
            stagedUsername != savedUsername ||
            stagedPassword != savedPassword ||
            stagedPort != savedPort
}
