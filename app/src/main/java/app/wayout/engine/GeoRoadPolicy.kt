// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

/**
 * When routing data may download, and when routing may ride a
 * serving build. The rule this policy exists for, from the
 * 2026-12-21 armv7 log: three ghost entries, the fourth carried
 * the list whole and a UK exit answered, then the connect sat
 * in TESTING on a serial geo ensure before TUN. Geo data is
 * never worth that wait. Serving and TUN rise on the proven
 * exit with routing off when the files are not ready; the
 * download runs in background through the entry, retries
 * beside a working entry when the road it died on is replaced
 * or proven, and routing joins at the next serving rebuild
 * (exit switch, recovery, handover), never by rebuilding
 * solely for geo beside live traffic.
 *
 * Pure decisions only: Engine owns the thread, the files and
 * the narration, this owns the shape so tests can pin it.
 */
object GeoRoadPolicy {

    /** Background fetch rounds allowed on a proven road. */
    const val MAX_PROVEN_ATTEMPTS = 4

    enum class Action { DONE, FETCH, WAIT, GIVE_UP }

    /** Routing rides a serving build only when wanted and ready. */
    fun routingApplies(wanted: Boolean, geoReady: Boolean): Boolean =
        wanted && geoReady

    /**
     * Bundled geo extraction, PattNG initAssets shape with a
     * generation stamp. The three geo files already ride every
     * APK inside the AndroidLibXrayLite AAR assets, about
     * 9.2 MB compressed, so extracting them costs zero APK
     * growth and routing is ready on first connect instead of
     * after a 30 MB download through a ghost-prone entry.
     * PattNG copies only when the file is missing; its
     * Psiphon list carries the stronger shape, a publication
     * stamp, bundled copy goes over only when newer, never
     * over a user-kept file. Geo follows the stamp shape:
     * the stamp names the standing set's origin, bundled
     * generation or downloaded, and extraction never
     * overwrites a downloaded set, which is the chosen
     * source's fresher data.
     */
    enum class StampDecision { EXTRACT, KEEP, KEEP_STAMP_LEGACY }

    fun stampDecision(
        standingValid: Boolean,
        stamp: String?,
        bundledGeneration: String,
    ): StampDecision {
        // Missing or corrupt standing set heals from the APK
        // whatever its origin was; background refresh then
        // restores the chosen source over it.
        if (!standingValid) return StampDecision.EXTRACT
        val parts = stamp?.trim()?.split(":").orEmpty()
        return when (parts.firstOrNull()) {
            // Valid files with no stamp predate extraction:
            // they only ever arrived by download, so they are
            // a downloaded set and extraction keeps hands off.
            null, "" -> StampDecision.KEEP_STAMP_LEGACY
            "bundled" ->
                if (parts.getOrNull(1) == bundledGeneration) {
                    StampDecision.KEEP
                } else {
                    // App update carried a newer bundled
                    // generation over an extracted set.
                    StampDecision.EXTRACT
                }
            "downloaded" -> StampDecision.KEEP
            // Unknown provenance on a valid set: keep it and
            // record it as legacy downloaded, never guess.
            else -> StampDecision.KEEP_STAMP_LEGACY
        }
    }

    /** Downloaded geo refresh cadence on the proven road. */
    const val REFRESH_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

    /**
     * Background refresh due: a bundled set is only as fresh
     * as the build, a legacy set's age is unknown, and a
     * downloaded set older than the cadence refreshes beside
     * live traffic on the proven road, staggered, once per
     * session. Fresh downloaded data is left alone.
     */
    fun refreshDue(stamp: String?, nowMs: Long): Boolean {
        val parts = stamp?.trim()?.split(":").orEmpty()
        if (parts.firstOrNull() != "downloaded") return true
        val atMs = parts.getOrNull(1)?.toLongOrNull() ?: return true
        if (atMs <= 0L) return true
        if (atMs > nowMs) return false
        return nowMs - atMs > REFRESH_MAX_AGE_MS
    }

    /**
     * The background worker's next move.
     *
     * [attempted] is whether any fetch already ran this session,
     * [spawnChanged] whether the entry respawned since the last
     * attempt (a ghost flip, rescan or recovery replaced the
     * road the fetch died on), [provenRoad] whether TUN is up
     * with an exit proof standing, so the entry demonstrably
     * carries data, [lastAttemptOnProvenRoad] whether the last
     * attempt already rode that proven road, and
     * [provenAttempts] how many fetches ran on it.
     *
     * Before proof, one fetch beside the list download, then
     * wait: retrying on the same unproven spawn only re-dies on
     * the same ghost, and fetching beside candidate measures
     * piles bulk onto the road being judged. A respawn or the
     * proof itself is the new evidence that earns a retry.
     * On the proven road, bounded rounds, then honest give-up:
     * routing stays off this session and the next connect's
     * overlap tries again.
     */
    fun nextAction(
        geoReady: Boolean,
        entryUp: Boolean,
        networkDown: Boolean,
        attempted: Boolean,
        spawnChanged: Boolean,
        selectionRunning: Boolean,
        provenRoad: Boolean,
        lastAttemptOnProvenRoad: Boolean,
        provenAttempts: Int,
    ): Action {
        if (geoReady) return Action.DONE
        if (provenRoad && provenAttempts >= MAX_PROVEN_ATTEMPTS) {
            return Action.GIVE_UP
        }
        if (!entryUp || networkDown) return Action.WAIT
        // Candidate measures judge the road by small probes;
        // a bulk download restarting beside them after a
        // rescan would inflate the very delays being read.
        // The list phase is the founded overlap, selection
        // is not, and the proven road needs no such care.
        if (selectionRunning && !provenRoad) return Action.WAIT
        if (!attempted) return Action.FETCH
        if (spawnChanged) return Action.FETCH
        if (provenRoad && !lastAttemptOnProvenRoad) return Action.FETCH
        if (provenRoad) return Action.FETCH
        return Action.WAIT
    }
}
