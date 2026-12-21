// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Donation card contract (user order 2026-12-21): the card
 * stands in About under the explanation and above Project
 * and Updates, always visible, and opens the floating
 * dialogue. Addresses are Arman's to supply and no coin is
 * guessed: his four checksum-verified entries render exact,
 * and only whole coin, network and address triples may
 * render. The glow runs only while the card is
 * attached and visible, and stands still when animators are
 * disabled. Every new string reads in all four languages.
 */
class DonationsTest {

    private fun root(): File {
        var dir: File? = File(".").absoluteFile
        while (dir != null) {
            if (File(dir, "LICENSE").exists() &&
                File(dir, "app/src/main").exists()
            ) {
                return dir
            }
            dir = dir.parentFile
        }
        error("repo root not found from ${File(".").absolutePath}")
    }

    private fun source(path: String): String =
        File(root(), path).readText()

    @Test
    fun suppliedEntriesStandExactAndRender() {
        // Coin, network and address exactly as Arman supplied
        // them, checksums verified before entry: TRON
        // Base58Check, BEP20 EIP-55, TON CRC16.
        val expected = listOf(
            DonationEntry(
                "USDT", "TRC20",
                "TM1af8sE86r61wqwpuicD46EK622FWDnut",
            ),
            DonationEntry(
                "USDT", "BEP20",
                "0xfbd156D521455C7438BB13112dDaEF7dD172a3e2",
            ),
            DonationEntry(
                "GRAM", "TON",
                "UQDZaSqKVzSfV3LRy6zYwKjyaM02jKxVDFkvqFw-p4KH7Bp5",
            ),
            DonationEntry(
                "USDT", "TON (JETTON)",
                "UQDZaSqKVzSfV3LRy6zYwKjyaM02jKxVDFkvqFw-p4KH7Bp5",
            ),
        )
        assertEquals(expected, Donations.ENTRIES)
        assertEquals(expected, Donations.validEntries())
    }

    @Test
    fun onlyWholeEntriesRenderTrimmed() {
        val entries = Donations.validEntries(
            listOf(
                DonationEntry(" USDT ", " TRC20 ", " TExampleAddress "),
                DonationEntry("", "TRC20", "TExampleAddress"),
                DonationEntry("USDT", "", "TExampleAddress"),
                DonationEntry("USDT", "TRC20", ""),
                DonationEntry("USDT", "TRC20", "has a space"),
                DonationEntry("BTC", "Bitcoin", "bc1qexample"),
            ),
        )
        assertEquals(
            listOf(
                DonationEntry("USDT", "TRC20", "TExampleAddress"),
                DonationEntry("BTC", "Bitcoin", "bc1qexample"),
            ),
            entries,
        )
    }

    @Test
    fun cardStandsBetweenExplanationAndProjectLinks() {
        val main = source(
            "app/src/main/java/app/wayout/MainActivity.kt",
        )
        val explanation = main.indexOf(
            "content.addView(explanation, topMarginParams())",
        )
        val card = main.indexOf("content.addView(donation, topMarginParams())")
        val links = main.indexOf("val links = LinearLayout(this)")
        assertTrue(explanation in 0 until card)
        assertTrue(card in 0 until links)
        // The old hidden row and its URL gate are gone.
        assertTrue(!main.contains("DONATION_URL"))
        assertTrue(!main.contains("donationUrl"))
        // The card face, exactly as ordered: bigger title,
        // smaller subtitle, heart on the physical left
        // spanning both lines in every language.
        assertTrue(main.contains("L10n.t(\"Support Me\")"))
        assertTrue(main.contains("L10n.t(\"WayOut needs your love\")"))
        assertTrue(
            main.contains("layoutDirection = View.LAYOUT_DIRECTION_LTR"),
        )
        assertTrue(
            main.contains("LinearLayout.LayoutParams.MATCH_PARENT"),
        )
        // Tap opens the floating dialogue, capped like the
        // announcement dialogue, never fullscreen.
        assertTrue(main.contains("fun showDonationDialog()"))
        assertTrue(main.contains("OverlayKind.DONATION"))
        // Empty state is honest. No QR codes in the dialogue
        // (user order 2026-12-21): address and copy button
        // only, copy carrying the bare exact address, never a
        // label or invented payment URI. The message stands
        // first and the network caution last, after the
        // entry list.
        assertTrue(
            main.contains("Donation addresses are coming soon."),
        )
        assertTrue(
            !main.contains("QR code for the donation address"),
        )
        assertTrue(!main.contains("wayout-donation-qr"))
        val message = main.indexOf(
            "WayOut is free and independent, made by one " +
                "developer.",
        )
        val entryLoop = main.indexOf("for (entry in entries) {")
        val caution = main.indexOf(
            "Check the network before sending. ",
        )
        assertTrue(message in 0 until entryLoop)
        assertTrue(entryLoop in 0 until caution)
        assertTrue(
            main.contains(
                "entry.coin + \" \" + entry.network,\n" +
                    "                        entry.address,",
            ),
        )
    }

    @Test
    fun glowPausesWithTheCardAndHonorsReducedMotion() {
        val card = source(
            "app/src/main/java/app/wayout/DonationCardView.kt",
        )
        assertTrue(card.contains("ValueAnimator.areAnimatorsEnabled()"))
        assertTrue(card.contains("onDetachedFromWindow"))
        assertTrue(card.contains("onWindowVisibilityChanged"))
        assertTrue(card.contains("fun stopGlow()"))
        assertTrue(card.contains("fun startGlow()"))
        val main = source(
            "app/src/main/java/app/wayout/MainActivity.kt",
        )
        // About leaving and the dialogue covering the card
        // both freeze the flow.
        assertTrue(main.contains("donation.stopGlow()"))
        assertTrue(main.contains("card?.stopGlow()"))
        assertTrue(main.contains("card?.startGlow()"))
    }

    @Test
    fun donationStringsReadInEveryLanguage() {
        val keys = listOf(
            "Support Me",
            "WayOut needs your love",
            "WayOut is free and independent, made by one developer. Keeping it alive takes a lot of time and effort. If it helped you, please consider a donation.",
            "Donation addresses are coming soon.",
            "Copy address",
            "Address copied",
            "Check the network before sending. Crypto sent on " +
                "the wrong network can be lost for good.",
        )
        for (key in keys) {
            for (language in listOf(
                L10n.PERSIAN, L10n.CHINESE, L10n.RUSSIAN,
            )) {
                assertNotEquals(
                    "$key in $language",
                    key,
                    L10n.translate(key, language),
                )
            }
        }
    }
}
