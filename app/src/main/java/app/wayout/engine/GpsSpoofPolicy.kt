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

    /** A validated point. Construction refuses out of range. */
    data class Point(val latitude: Double, val longitude: Double) {
        init {
            require(latitude.isFinite() && latitude in -90.0..90.0)
            require(longitude.isFinite() && longitude in -180.0..180.0)
        }
    }

    enum class Source { FOLLOW_EXIT, PICKED }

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
        NOT_MOCK_APP,
        ROLE_REVOKED,
        PROVIDER_FAILED,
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
        if (!facts.sessionStanding || facts.blockingHold) {
            return standDown(Standing.WAITING_CONNECTION)
        }
        if (!facts.connected) return standDown(Standing.WAITING_CONNECTION)
        val point: Point
        val identity: String
        var country = ""
        when (desired.source) {
            Source.PICKED -> {
                point = desired.picked ?: return standDown(Standing.INVALID_PICKED)
                identity = "picked"
            }
            Source.FOLLOW_EXIT -> {
                country = facts.exitCountry.trim().uppercase()
                if (country.isEmpty()) return standDown(Standing.WAITING_EXIT)
                point = CountryCoordinates.pointOf(country)
                    ?: return standDown(Standing.NO_POINT_FOR_COUNTRY)
                identity = "follow:$country"
            }
        }
        if (!facts.mockRoleHeld) return standDown(Standing.NOT_MOCK_APP)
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

    /** Stored source text reads back safe: unknown is follow-exit, never a guess. */
    fun sourceOf(stored: String?): Source =
        if (stored?.trim()?.lowercase() == "picked") Source.PICKED else Source.FOLLOW_EXIT

    fun storedSource(source: Source): String =
        if (source == Source.PICKED) "picked" else "follow"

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
