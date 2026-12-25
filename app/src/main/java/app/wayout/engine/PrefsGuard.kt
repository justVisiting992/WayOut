// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import android.content.SharedPreferences

/**
 * Upgrade-safe preference reads. SharedPreferences getters throw
 * ClassCastException when the stored value's type differs from
 * the getter's, which is exactly what an older build that wrote
 * the same key with another type leaves behind after an update
 * installs over it. An unguarded read then crash-loops every
 * launch before any settings screen can repair it. These reads
 * treat a wrong-typed value as absent: the key is removed so
 * the next write stores the current type, and the caller's
 * default stands for this read. A value of the right type is
 * never touched, so every standing choice survives the update.
 */
internal object PrefsGuard {

    /** Pure core, unit-tested: wrong type reads as the default and drops the key. */
    fun <T> readOrDefault(default: T, dropKey: () -> Unit, read: () -> T): T =
        try {
            read()
        } catch (e: ClassCastException) {
            runCatching { dropKey() }
            default
        }
}

internal fun SharedPreferences.safeBoolean(key: String, default: Boolean): Boolean =
    PrefsGuard.readOrDefault(default, { edit().remove(key).apply() }) {
        getBoolean(key, default)
    }

internal fun SharedPreferences.safeString(key: String, default: String?): String? =
    PrefsGuard.readOrDefault(default, { edit().remove(key).apply() }) {
        getString(key, default)
    }

internal fun SharedPreferences.safeInt(key: String, default: Int): Int =
    PrefsGuard.readOrDefault(default, { edit().remove(key).apply() }) {
        getInt(key, default)
    }

internal fun SharedPreferences.safeLong(key: String, default: Long): Long =
    PrefsGuard.readOrDefault(default, { edit().remove(key).apply() }) {
        getLong(key, default)
    }

internal fun SharedPreferences.safeStringSet(
    key: String,
    default: Set<String>,
): Set<String> =
    PrefsGuard.readOrDefault(default, { edit().remove(key).apply() }) {
        // Copy both roads: the returned set is the store's
        // own or the caller's default, and neither may be
        // mutated through the result.
        getStringSet(key, default)?.toSet() ?: default.toSet()
    }

internal fun SharedPreferences.safeFloat(key: String, default: Float): Float =
    PrefsGuard.readOrDefault(default, { edit().remove(key).apply() }) {
        getFloat(key, default)
    }

/**
 * Bounded string read for stored text that must not be
 * split or retained whole downstream: an oversized value
 * reads as the default and the key drops, the wrong-type
 * road. Named limit: SharedPreferences has already
 * materialized the stored string before this cap can
 * judge it, so the cap bounds what callers hold and
 * process, not the platform's own first read. The drop
 * is an apply, so a process kill can leave the oversized
 * value to be dropped again on the next read.
 */
internal fun SharedPreferences.safeStringCapped(
    key: String,
    default: String?,
    maxChars: Int,
): String? {
    val value = safeString(key, default)
    if (value != null && value.length > maxChars) {
        runCatching { edit().remove(key).apply() }
        return default
    }
    return value
}
