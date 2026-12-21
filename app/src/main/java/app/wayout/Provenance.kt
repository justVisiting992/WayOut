// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import android.content.Context
import android.content.pm.PackageManager
import java.security.MessageDigest

/**
 * Fork passport data (user order 2026-12-20): who made this
 * app, where its source lives, under what license, and which
 * signing key an official build carries. The About screen
 * shows it so ancestry is visible inside the app itself, not
 * only in the repository. A legitimate fork updates the fork
 * fields and keeps the upstream line (FORKING.md); a renamed
 * clone either leaves this passport inside its "own" app,
 * which is evidence, or strips it, which strengthens a
 * license complaint. Nothing here gates function: a different
 * signing identity is stated neutrally and the app runs the
 * same, because forks and their users are not punished.
 */
object Provenance {
    const val UPSTREAM_NAME = "WayOut"
    const val SOURCE_URL = "https://github.com/justVisiting992/WayOut"
    const val LICENSE_ID = "AGPL-3.0-only"

    // Donations live in Donations.kt (user order 2026-12-21):
    // the About card is always visible and opens the crypto
    // dialogue, whose entries stay empty until Arman supplies
    // the real addresses. Nothing donation-shaped belongs in
    // the passport.

    // Official release signing certificate, SHA-256. The same
    // pin scripts/pins.env enforces before publishing and both
    // READMEs publish, so the three can be checked against
    // each other.
    const val OFFICIAL_CERT_SHA256 =
        "b18406d4cdbc2b867b85dbdcbcc92dbd7b06c5254342b87b16f77bc8f4754df6"

    /** Pure compare, unit-tested: case and separators ignored. */
    fun isOfficialCert(fingerprint: String?): Boolean {
        if (fingerprint.isNullOrBlank()) return false
        val clean = fingerprint.replace(Regex("[^0-9a-fA-F]"), "").lowercase()
        return clean == OFFICIAL_CERT_SHA256
    }

    /**
     * This install's signing certificate fingerprint, or null
     * when the platform will not say. Read-only identity, never
     * a gate.
     */
    fun installedCertSha256(context: Context): String? = try {
        val info = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_SIGNING_CERTIFICATES,
        )
        val signer = info.signingInfo?.apkContentsSigners?.firstOrNull()
        signer?.let {
            MessageDigest.getInstance("SHA-256").digest(it.toByteArray())
                .joinToString("") { byte -> "%02x".format(byte) }
        }
    } catch (e: Exception) {
        null
    }
}
