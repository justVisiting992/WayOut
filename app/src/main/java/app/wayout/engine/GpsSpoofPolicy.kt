// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import app.wayout.proxy.CountryCoordinates

/**
 * GPS spoofing policy: the pure decision half, separated from
 * every Android call so the whole reconcile table is
 * unit-testable (the ManualRouting and LanSharingPolicy
 * shape). The mechanism itself is the public Android mock
 * location contract: framework test providers named gps and
 * network, a complete location object pushed on a short
 * cadence while applied, removeTestProvider to hand the
 * names back to the real providers. Windscribe's Android
 * app is the studied reference for that mechanism and for
 * the setup flow shape; this is a clean reimplementation
 * from the platform contract in WayOut's own architecture,
 * with the adaptations named in GpsSpoof: the app-op is
 * read instead of probing by constructing providers, both
 * providers actually stand, coordinates follow the proven
 * exit or a point the user picked and never a default,
 * failures are named standing states, and a restore
 * journal survives process death.
 *
 * One meaning per state, shared by settings, the service
 * and narration: desired is what the user saved, standing
 * is what is true on the phone right now, and the two are
 * never blurred. Coordinates are location data: nothing in
 * this file or its callers logs a point, an identity below
 * carries a country code or the word picked, never numbers.
 */
object GpsSpoofPolicy {

    /**
     * A validated point. Construction refuses out of range
     * and normalizes negative zero: -0.0 is a typing or
     * storage artefact, not a place, and its distinct
     * Double equality must not churn providers or print as
     * a signed zero.
     */
    class Point(latitude: Double, longitude: Double) {
        val latitude: Double = if (latitude == 0.0) 0.0 else latitude
        val longitude: Double = if (longitude == 0.0) 0.0 else longitude

        init {
            require(this.latitude.isFinite() && this.latitude in -90.0..90.0)
            require(this.longitude.isFinite() && this.longitude in -180.0..180.0)
        }

        operator fun component1(): Double = latitude
        operator fun component2(): Double = longitude

        override fun equals(other: Any?): Boolean =
            other is Point && latitude == other.latitude &&
                longitude == other.longitude

        override fun hashCode(): Int =
            31 * latitude.hashCode() + longitude.hashCode()

        override fun toString(): String = "Point(latitude=$latitude, longitude=$longitude)"
    }

    enum class Source { FOLLOW_EXIT, PICKED, UNKNOWN }

    /** What the user saved. Picked is null when no valid point stands. */
    data class Desired(
        val enabled: Boolean,
        val source: Source,
        val picked: Point?,
    )

    /**
     * What is true on the phone right now. APPLIED is the
     * only state where test providers stand. Every other
     * state names why spoofing is not standing, so an on
     * toggle never hides a silent failure.
     */
    enum class Standing {
        OFF,
        APPLIED,
        WAITING_CONNECTION,
        WAITING_EXIT,
        NO_POINT_FOR_COUNTRY,
        INVALID_PICKED,
        INVALID_SOURCE,
        NOT_MOCK_APP,
        ROLE_REVOKED,
        PROVIDER_FAILED,
        LOCATION_OFF,
        STAND_DOWN_PROXY_SPLIT,
    }

    /** The session facts one reconcile judges. */
    data class Facts(
        val sessionStanding: Boolean,
        val connected: Boolean,
        val blockingHold: Boolean,
        val exitCountry: String,
        val mockRoleHeld: Boolean,
        val appliedIdentity: String?,
        val appliedPoint: Point?,
        val locationEnabled: Boolean = true,
        val proxyOrSplit: Boolean = false,
        // The keep-last gap has outlived its bound: the
        // applied point is no longer a bridge over a switch
        // or recovery gap, it is a claim nothing proves.
        // The caller owns the clock; the policy owns the
        // verdict that an expired gap stands down.
        val keepLastExpired: Boolean = false,
    )

    enum class Action { APPLY, KEEP, RESTORE, NONE }

    data class Decision(
        val action: Action,
        val standing: Standing,
        val point: Point? = null,
        val identity: String? = null,
        val country: String = "",
    )

    /**
     * The reconcile table. Spoofing stands only while a
     * session is connected and the saved toggle is on: the
     * blocking hold, the unknown-exit gap during a switch
     * or recovery, and every disconnect restore the real
     * location instead of keeping a point the traffic no
     * longer proves. A changed point under a standing
     * session re-applies, so an exit switch moves the
     * point; an unchanged point keeps, so identity noise
     * never churns the providers.
     */
    fun decide(desired: Desired, facts: Facts): Decision {
        fun standDown(standing: Standing): Decision = Decision(
            action = if (facts.appliedIdentity != null) Action.RESTORE else Action.NONE,
            standing = standing,
        )
        if (!desired.enabled) return standDown(Standing.OFF)
        // An unknown stored source is corruption or a newer
        // build's value: stand down by name, never guess
        // follow-exit and claim a point nobody chose.
        if (desired.source == Source.UNKNOWN) {
            return standDown(Standing.INVALID_SOURCE)
        }
        // Proxy-only mode and split tunneling stand GPS
        // down: traffic does not all carry the exit
        // identity, so a spoofed point would claim more
        // than the road proves. The standing line names it.
        if (facts.proxyOrSplit) return standDown(Standing.STAND_DOWN_PROXY_SPLIT)
        if (!facts.mockRoleHeld) return standDown(Standing.NOT_MOCK_APP)
        // Keep the last proven point through switch and
        // recovery gaps: a session still standing whose
        // exit is momentarily unproven keeps the point it
        // proved, instead of flashing the real location
        // mid-switch. Only disable, role loss, proxy or
        // split, and session end restore. The gap is
        // bounded, though: a connected session whose exit
        // stays unknown, or settles on a country with no
        // point, is a terminal state, not a gap, and past
        // the bound the point stands down by name instead
        // of claiming applied forever. Location off names
        // itself here too: providers standing with no fixes
        // flowing is not applied, gap or not.
        fun keepLast(standing: Standing): Decision? =
            if (!facts.keepLastExpired && facts.sessionStanding &&
                facts.appliedIdentity != null &&
                facts.appliedPoint != null
            ) {
                Decision(
                    Action.KEEP,
                    if (facts.locationEnabled) standing
                    else Standing.LOCATION_OFF,
                    facts.appliedPoint,
                    facts.appliedIdentity,
                    if (facts.appliedIdentity.startsWith("follow:")) {
                        facts.appliedIdentity.removePrefix("follow:")
                    } else {
                        ""
                    },
                )
            } else {
                null
            }
        if (!facts.sessionStanding) {
            return standDown(Standing.WAITING_CONNECTION)
        }
        if (facts.blockingHold || !facts.connected) {
            return keepLast(Standing.APPLIED)
                ?: standDown(Standing.WAITING_CONNECTION)
        }
        val point: Point
        val identity: String
        var country = ""
        when (desired.source) {
            Source.UNKNOWN -> return standDown(Standing.INVALID_SOURCE)
            Source.PICKED -> {
                point = desired.picked ?: return standDown(Standing.INVALID_PICKED)
                identity = "picked"
            }
            Source.FOLLOW_EXIT -> {
                country = facts.exitCountry.trim().uppercase()
                if (country.isEmpty()) {
                    return keepLast(Standing.APPLIED)
                        ?: standDown(Standing.WAITING_EXIT)
                }
                point = CountryCoordinates.pointOf(country)
                    ?: return keepLast(Standing.APPLIED)
                        ?: standDown(Standing.NO_POINT_FOR_COUNTRY)
                identity = "follow:$country"
            }
        }
        if (!facts.locationEnabled) {
            // Providers may stand, fixes do not flow: name
            // it instead of claiming applied.
            return if (facts.appliedIdentity == identity &&
                facts.appliedPoint == point
            ) {
                Decision(Action.KEEP, Standing.LOCATION_OFF, point, identity, country)
            } else {
                Decision(Action.APPLY, Standing.LOCATION_OFF, point, identity, country)
            }
        }
        return if (facts.appliedIdentity == identity && facts.appliedPoint == point) {
            Decision(Action.KEEP, Standing.APPLIED, point, identity, country)
        } else {
            Decision(Action.APPLY, Standing.APPLIED, point, identity, country)
        }
    }

    // ---------------------------------------------------------- coordinate text

    /**
     * Plain decimal text only: an optional minus, digits, an
     * optional fraction. No exponent, no comma decimal, no
     * hemisphere letters, no silent repair; what the user
     * typed is what stands or the field is named invalid.
     * Latin digits in every language, like every technical
     * value in the app.
     */
    private val DECIMAL = Regex("""-?\d{1,3}(\.\d{1,10})?""")

    fun parseLatitude(text: String): Double? =
        parseCoordinate(text, -90.0, 90.0)

    fun parseLongitude(text: String): Double? =
        parseCoordinate(text, -180.0, 180.0)

    private fun parseCoordinate(text: String, min: Double, max: Double): Double? {
        val trimmed = text.trim()
        if (!DECIMAL.matches(trimmed)) return null
        val value = trimmed.toDoubleOrNull() ?: return null
        if (!value.isFinite() || value < min || value > max) return null
        // Negative zero is a typing artefact, not a place.
        return if (value == 0.0) 0.0 else value
    }

    fun parsePoint(latitudeText: String, longitudeText: String): Point? {
        val latitude = parseLatitude(latitudeText) ?: return null
        val longitude = parseLongitude(longitudeText) ?: return null
        return Point(latitude, longitude)
    }

    /** Which field is wrong, for the validation line. Null when both stand. */
    fun invalidField(latitudeText: String, longitudeText: String): String? = when {
        parseLatitude(latitudeText) == null -> "latitude"
        parseLongitude(longitudeText) == null -> "longitude"
        else -> null
    }

    /**
     * Stored source text reads back exact: only the two
     * known spellings stand. Absent or blank is the fresh
     * install default, follow-exit. A present value in no
     * known spelling is UNKNOWN and stands down.
     */
    fun sourceOf(stored: String?): Source =
        when (stored?.trim()?.lowercase()) {
            "picked" -> Source.PICKED
            "follow", "", null -> Source.FOLLOW_EXIT
            else -> Source.UNKNOWN
        }

    fun storedSource(source: Source): String = when (source) {
        Source.PICKED -> "picked"
        Source.FOLLOW_EXIT -> "follow"
        Source.UNKNOWN -> "unknown"
    }

    // ---------------------------------------------------------- restore journal

    /**
     * The journal state machine, pure so every transition is
     * tested: committed before the first test provider is
     * added, cleared only after restore completes. A journal
     * standing with no live owner in this process is a
     * leftover from a kill or crash and is restored, never
     * adopted; a journal owned by the standing session is
     * that session's own applied state.
     */
    enum class Journal { NONE, APPLIED }

    fun journalAfterApplyStart(): Journal = Journal.APPLIED

    fun journalAfterRestoreComplete(): Journal = Journal.NONE

    fun journalAfterRestoreFailed(): Journal = Journal.APPLIED

    fun recoveryNeeded(journal: Journal, ownedByLiveSession: Boolean): Boolean =
        journal == Journal.APPLIED && !ownedByLiveSession
}
