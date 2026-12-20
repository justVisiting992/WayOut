package app.wayout

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Battery banner regressions (user report 2026-12-20): the
 * banner stayed after a vendor switch was approved, Samsung
 * opened an empty vendor screen before the working system
 * dialog, and the launcher ring corners were shaved by the
 * Samsung mask. The policy pins standard-dialog-first, the
 * Xiaomi readable-fact exception, banner visibility from
 * readable facts only, bounded OEM-lag rechecks, and the
 * ring inside the 66dp adaptive safe zone.
 */
class BatteryRoadPolicyTest {

    @Test
    fun samsungLeadsWithStandardDialog() {
        assertEquals(
            BatteryRoadPolicy.RoadOrder.STANDARD_FIRST,
            BatteryRoadPolicy.roadOrder("samsung", vendorRoadOpened = false),
        )
        assertEquals(
            BatteryRoadPolicy.RoadOrder.STANDARD_FIRST,
            BatteryRoadPolicy.roadOrder("samsung", vendorRoadOpened = true),
        )
    }

    @Test
    fun otherVendorsLeadWithStandardDialog() {
        for (family in listOf("huawei", "honor", "oppo", "vivo", "oneplus", "asus", "other")) {
            assertEquals(
                family,
                BatteryRoadPolicy.RoadOrder.STANDARD_FIRST,
                BatteryRoadPolicy.roadOrder(family, vendorRoadOpened = false),
            )
        }
    }

    @Test
    fun xiaomiVendorPageLeadsOnlyUntilItOpenedOnce() {
        assertEquals(
            BatteryRoadPolicy.RoadOrder.VENDOR_FIRST,
            BatteryRoadPolicy.roadOrder("xiaomi", vendorRoadOpened = false),
        )
        assertEquals(
            BatteryRoadPolicy.RoadOrder.STANDARD_FIRST,
            BatteryRoadPolicy.roadOrder("xiaomi", vendorRoadOpened = true),
        )
    }

    @Test
    fun bannerHidesOnEitherReadableExemption() {
        assertFalse(BatteryRoadPolicy.bannerVisible(aospExempt = true, xiaomiNoRestrict = false))
        assertFalse(BatteryRoadPolicy.bannerVisible(aospExempt = true, xiaomiNoRestrict = null))
        assertFalse(BatteryRoadPolicy.bannerVisible(aospExempt = false, xiaomiNoRestrict = true))
        assertTrue(BatteryRoadPolicy.bannerVisible(aospExempt = false, xiaomiNoRestrict = false))
        assertTrue(BatteryRoadPolicy.bannerVisible(aospExempt = false, xiaomiNoRestrict = null))
    }

    @Test
    fun rechecksAreBoundedAndCoverOemLag() {
        assertEquals(listOf(0L, 500L, 2_000L, 5_000L), BatteryRoadPolicy.recheckDelaysMs)
    }

    @Test
    fun launcherRingStaysInsideSafeZone() {
        // Unit tests run from the app module directory in CI;
        // accept the repo root too so the check is honest in
        // both. Geometry: 108dp canvas, safe zone 21..87.
        val candidates = listOf(
            File("src/main/res/drawable/ic_launcher_ring.xml"),
            File("app/src/main/res/drawable/ic_launcher_ring.xml"),
        )
        val ring = candidates.firstOrNull { it.exists() }
            ?: error("ic_launcher_ring.xml not found from ${File(".").absolutePath}")
        val text = ring.readText()
        assertTrue(text.contains("M34.5,21.0"))
        assertTrue(text.contains("87.0,73.5"))
        assertFalse(text.contains("18.0"))
        assertFalse(text.contains("90.0"))
        val inset = File(ring.parentFile, "ic_launcher_foreground_inset.xml").readText()
        assertTrue(inset.contains("android:inset=\"19.5%\""))
    }
}
