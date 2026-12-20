// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

/**
 * Pure battery-banner policy, separated from Android intents
 * so the road order and visibility rules are unit-testable.
 *
 * The banner promises one readable fact: Android battery
 * optimization is off. Only the standard exemption dialog
 * flips the PowerManager fact the banner reads, except on
 * Xiaomi where PowerKeeper No restrictions is readable from
 * MILLET_NO_RESTRICT_APP. Vendor autostart and sleeping-app
 * screens are a separate protection with no readable state;
 * sending the user there first made them approve a switch
 * while this banner correctly stayed, which read as a bug.
 * Samsung is the sharp case (user report 2026-12-20): its
 * copied vendor BatteryActivity can open an empty screen,
 * while the standard dialog on the next tap works. Standard
 * road first everywhere except a first Xiaomi visit; vendor
 * screens remain fallbacks, never the lead.
 */
object BatteryRoadPolicy {

    enum class RoadOrder { STANDARD_FIRST, VENDOR_FIRST }

    /** Xiaomi first visit only: its page sets the readable fact. */
    fun roadOrder(family: String, vendorRoadOpened: Boolean): RoadOrder =
        if (family == "xiaomi" && !vendorRoadOpened) {
            RoadOrder.VENDOR_FIRST
        } else {
            RoadOrder.STANDARD_FIRST
        }

    /** Visible only while neither readable exemption stands. */
    fun bannerVisible(aospExempt: Boolean, xiaomiNoRestrict: Boolean?): Boolean =
        !aospExempt && xiaomiNoRestrict != true

    /**
     * Rechecks after returning from system settings. Some OEM
     * ROMs publish the new exemption a beat after onResume,
     * so one immediate read can leave a fixed phone nagged
     * until the panel is reopened. Bounded and cheap: four
     * reads over five seconds, only while the panel stands.
     */
    val recheckDelaysMs: List<Long> = listOf(0L, 500L, 2_000L, 5_000L)
}
