// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

/**
 * Pure update-check policy, separated from Android and the
 * engine so the road, the retry and the dialogue offer are
 * unit-testable (user order, 2026-12-21).
 *
 * The checker must work outside and inside the tunnel:
 * opening the app with no connection shows the update
 * dialogue when a newer version stands, and a direct road
 * filtered in Iran must never silence the checker for good.
 * The old network-off memory did exactly that: one direct
 * failure switched the launch check and its toggle off
 * forever, so the tunnel road that would have answered was
 * never tried. That stored flag is now read only to be
 * ignored and cleared on success; it gates nothing.
 *
 * A launch check that fails, is refused beside a live
 * engine with no SOCKS ready, or aborts because the engine
 * started under it earns exactly one retry this session,
 * staggered behind live traffic once the phase is
 * CONNECTED and riding the tunnel road. Success, up to
 * date and a dismissed version end the retry; a failed
 * retry never re-arms, so there is no retry loop and the
 * main connect is never jammed by checking.
 */
object UpdateCheckPolicy {

    /**
     * Direct road bounds: a 5 s connect and an 8 s read
     * against one 10 s total deadline checked between
     * reads, so a filtered GitHub costs the launch check
     * about ten seconds of background time and nothing on
     * the connect path.
     */
    const val DIRECT_CONNECT_TIMEOUT_MS = 5_000
    const val DIRECT_READ_TIMEOUT_MS = 8_000
    const val DIRECT_TOTAL_TIMEOUT_MS = 10_000

    /**
     * Tunnel road bound: one 20 s total deadline through
     * the domain-target SOCKS road, connect capped inside
     * it. Slower than direct because the entry road in Iran
     * is slower, still short enough to never pile onto live
     * traffic for long.
     */
    const val TUNNEL_CONNECT_TIMEOUT_MS = 10_000
    const val TUNNEL_TOTAL_TIMEOUT_MS = 20_000

    /** The one connected retry waits this long behind live traffic. */
    const val RETRY_DELAY_MS = 15_000L

    /** Which road a check may take. REFUSED never leaks direct. */
    enum class Road { SERVING_SOCKS, ENTRY_SOCKS, DIRECT, REFUSED }

    /**
     * Road by serving, entry and phase, in that order: the
     * serving SOCKS while serving runs, the Aether SOCKS
     * while only the entry runs, direct only while the
     * engine is off or failed, and refusal beside any other
     * live phase with no SOCKS ready. Serving and entry win
     * over the phase because a teardown can leave a SOCKS
     * standing while the phase already reads off or failed,
     * and that tunnel road is still the private one.
     */
    fun road(
        servingRunning: Boolean,
        entryRunning: Boolean,
        engineOffOrFailed: Boolean,
    ): Road = when {
        servingRunning -> Road.SERVING_SOCKS
        entryRunning -> Road.ENTRY_SOCKS
        engineOffOrFailed -> Road.DIRECT
        else -> Road.REFUSED
    }

    /**
     * Direct bytes may go only while the engine stands off
     * or failed, re-asked before the request and again
     * before the body: an engine that started under the
     * check aborts the direct road instead of leaking
     * beside the tunnel.
     */
    fun directStillAllowed(engineOffOrFailed: Boolean): Boolean =
        engineOffOrFailed

    /**
     * The launch check starts on the user's switch alone,
     * once per session and one at a time. [networkOff] is
     * the legacy stored memory of one past direct failure;
     * it is deliberately ignored, because GitHub filtered
     * on the direct road says nothing about the tunnel road
     * and must never silence the checker again.
     */
    @Suppress("UNUSED_PARAMETER")
    fun shouldStartAutoCheck(
        autoCheck: Boolean,
        networkOff: Boolean,
        alreadyStarted: Boolean,
        checking: Boolean,
    ): Boolean = autoCheck && !alreadyStarted && !checking

    /** The toggle shows the user's switch, never the legacy memory. */
    @Suppress("UNUSED_PARAMETER")
    fun autoToggleChecked(autoCheck: Boolean, networkOff: Boolean): Boolean =
        autoCheck

    /** The toggle is always the user's to flip. */
    @Suppress("UNUSED_PARAMETER")
    fun autoToggleEnabled(networkOff: Boolean): Boolean = true

    /**
     * A failed launch check arms the one connected retry:
     * only with the switch on, only when no retry is
     * already armed, and never after the retry was spent.
     * A failed retry passes [retrySpent] true, so it cannot
     * re-arm and there is no loop.
     */
    fun shouldArmRetry(
        autoCheck: Boolean,
        checkFailed: Boolean,
        retryArmed: Boolean,
        retrySpent: Boolean,
    ): Boolean = autoCheck && checkFailed && !retryArmed && !retrySpent

    /**
     * The retry timer may be set only while connected, with
     * the switch on, one timer at a time, and never beside
     * a check already running: recreation and the refresh
     * driver re-ask this instead of duplicating the timer.
     */
    fun shouldScheduleRetry(
        autoCheck: Boolean,
        retryArmed: Boolean,
        retrySpent: Boolean,
        alreadyScheduled: Boolean,
        checking: Boolean,
        connected: Boolean,
    ): Boolean = autoCheck && retryArmed && !retrySpent &&
        !alreadyScheduled && !checking && connected

    /**
     * The retry fires only on the tunnel road: connected,
     * a SOCKS road really standing, the switch still on,
     * and no other check running. Anything else keeps the
     * retry armed for the next connected moment instead of
     * spending it on a refusal.
     */
    fun shouldFireRetry(
        autoCheck: Boolean,
        retryArmed: Boolean,
        retrySpent: Boolean,
        checking: Boolean,
        connected: Boolean,
        tunnelReady: Boolean,
    ): Boolean = autoCheck && retryArmed && !retrySpent &&
        !checking && connected && tunnelReady

    /**
     * A found update is offered only with the switch on,
     * only when that version was not dismissed with Later,
     * and never stacked over an open overlay or the update
     * dialogue itself. Waiting is the caller's road: the
     * offer stays pending and lands when the overlay
     * closes, instead of being lost for the session.
     */
    fun shouldShowUpdate(
        autoCheck: Boolean,
        version: String,
        dismissedVersion: String?,
        overlayOpen: Boolean,
        dialogOpen: Boolean,
    ): Boolean = autoCheck && version != dismissedVersion &&
        !overlayOpen && !dialogOpen
}
