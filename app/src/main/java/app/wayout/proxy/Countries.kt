// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.proxy

import android.content.Context
import app.wayout.L10n
import app.wayout.engine.StoredFileGuard
import java.io.File
import java.util.concurrent.Executors

/**
 * Exit countries. [ALL] is the default 23 (plan D9): the 16
 * mihomo countries plus Israel, Italy, Austria, Latvia, UAE,
 * Norway and Ireland, added by the user for the app. It is a
 * baseline, not the selectable set: [selectable] counts every
 * country flag in the cached or seed list and unions what it
 * finds with the default 23, so a country the Collector list
 * carries beyond the 23 is selectable on the same road, and
 * [visible] then shows only [MANUAL_CODES] at or above
 * [MIN_SELECTABLE_CONFIGS] configs, the selected country
 * excepted. Manual-list filtering never touches the
 * Automatic pool: every config stays available there. A flag in a config name is the list's claim, not
 * proof; the country proof gate in Engine decides whether a
 * tested exit really landed there. The flag is derived from
 * the code with the same regional indicator math the parser
 * uses to read flags out of config names, so the two can
 * never drift apart. Sections: country value and default
 * list, visibility threshold and selected-country exception,
 * code lookup, background counting and its cache or seed
 * source, then display name and flag for any proven exit.
 */
object Countries {
    data class Country(val code: String, val englishName: String) {
        /** Shown name: Persian from platform locale data in Persian mode. */
        val name: String get() = L10n.countryName(code, englishName)
        val flag: String
            get() = buildString {
                for (letter in code) {
                    val indicator = 0x1F1E6 + (letter - 'A')
                    append(Character.toChars(indicator))
                }
            }
    }

    val ALL: List<Country> = listOf(
        Country("US", "United States"),
        Country("NL", "Netherlands"),
        Country("DE", "Germany"),
        Country("JP", "Japan"),
        Country("FR", "France"),
        Country("CA", "Canada"),
        Country("RU", "Russia"),
        Country("SG", "Singapore"),
        Country("ES", "Spain"),
        Country("GB", "United Kingdom"),
        Country("CH", "Switzerland"),
        Country("HK", "Hong Kong"),
        Country("FI", "Finland"),
        Country("SE", "Sweden"),
        Country("PL", "Poland"),
        Country("KR", "South Korea"),
        Country("IL", "Israel"),
        Country("IT", "Italy"),
        Country("AT", "Austria"),
        Country("LV", "Latvia"),
        Country("AE", "UAE"),
        Country("NO", "Norway"),
        Country("IE", "Ireland"),
    )

    private val byCode = ALL.associateBy { it.code }

    /** Minimum cached configs for a country to appear in the selection list. */
    const val MIN_SELECTABLE_CONFIGS = 10

    /**
     * Manual selection list, user order 2026-12-25 from the
     * arrow-marked screenshot: exactly these 47 countries
     * appear for manual picking. Every other country and
     * config remains in the Automatic pool unchanged; this
     * set gates the menu only, never pool membership,
     * serving, proof, or display of a proven exit.
     */
    val MANUAL_CODES: Set<String> = setOf(
        "AR", "AU", "AT", "BE", "BR", "BG", "CA", "HR",
        "CZ", "DK", "EE", "FI", "FR", "DE", "GR", "HK",
        "HU", "IN", "IE", "IL", "IT", "JP", "LV", "LT",
        "LU", "MX", "NL", "NZ", "NO", "PL", "PT", "RO",
        "RU", "RS", "SC", "SG", "SK", "KR", "ES", "SE",
        "CH", "TW", "TR", "AE", "UA", "GB", "US",
    )

    /**
     * Countries shown in the selection list (user orders
     * 2026-12-19 and 2026-12-25): only [MANUAL_CODES], and
     * a manual country with fewer than
     * [MIN_SELECTABLE_CONFIGS] configs in the cached list is
     * omitted, exactly 10 is shown. The one exception is the
     * currently selected country: if its count later falls
     * below the threshold it stays visible with its checkmark,
     * so the selection never silently vanishes from the list
     * while the country card still names it, and serving is
     * untouched. Picking another pool ends the exception.
     * Automatic, Saved and Subscriptions are separate rows and
     * never pass through here.
     *
     * The selected country arrives as an object, code and
     * name together, because a dynamic country outside the
     * default 23 whose count fell to zero is absent from
     * [countries] altogether: filtering alone cannot bring
     * it back. When the selected country is absent it is
     * resurrected at count 0, inserted in name order so the
     * menu order [selectable] sorted by is kept. A selected
     * value that is not a two-letter country code, or EU,
     * which is a display name and never a selectable
     * country, resurrects nothing.
     */
    fun visible(
        countries: List<Pair<Country, Int>>,
        selected: Country?,
    ): List<Pair<Country, Int>> {
        val selectedCode = selected?.code?.uppercase()
            ?.takeIf { code -> code.length == 2 && code.all { it in 'A'..'Z' } && code != "EU" }
        val shown = countries.filter { (country, count) ->
            country.code == selectedCode ||
                (country.code in MANUAL_CODES && count >= MIN_SELECTABLE_CONFIGS)
        }
        if (selected == null || selectedCode == null) return shown
        if (countries.any { it.first.code == selectedCode }) return shown
        val resurrected = selected.copy(code = selectedCode) to 0
        val insertAt = shown.indexOfFirst { it.first.name > resurrected.first.name }
        return if (insertAt < 0) {
            shown + resurrected
        } else {
            shown.toMutableList().apply { add(insertAt, resurrected) }
        }
    }

    /**
     * Code-only road into [visible]: the selected country
     * object is rebuilt through [of], the same lookup the
     * country card names the selection with, so a dynamic
     * country at zero resurrects with its real name instead
     * of vanishing. Saved, subscription and picked-single
     * codes resolve to no country and grant no exception.
     */
    fun visible(
        countries: List<Pair<Country, Int>>,
        selectedCode: String?,
    ): List<Pair<Country, Int>> = visible(countries, selectedCode?.let { of(it) })

    fun of(code: String?): Country? = code?.let {
        val upper = it.uppercase()
        byCode[upper] ?: CountryNames.nameOf(upper)?.let { name -> Country(upper, name) }
    }

    /**
     * Selectable countries, dynamic from the cached mixed list:
     * every country flag found in a cached config name is
     * counted, unioned with the default 23. The selection list
     * then shows only [MANUAL_CODES] at or above
     * [MIN_SELECTABLE_CONFIGS] through [visible], so a country
     * the list rotated out, or one with only a handful of
     * configs, is omitted. No usable cache, where usable is
     * the [ListSeed.isUsableList] floor a connect applies:
     * the built-in seed list is counted instead, so a fresh
     * install shows counted country rows before its first
     * download and an old tiny cache cannot shrink the menu
     * to its own handful of configs while the seed stands
     * behind it. Neither cache nor seed usable: the default
     * 23 alone, no counts, so no country row shows. Sorted
     * by name. Junk
     * flags with no ISO
     * name never become countries. Selection, pool and the
     * country proof gate are code-generic in Engine, so any
     * country found here rides the same checked road.
     */
    // Menu-open responsiveness (user report 2026-12-12: a good
    // second to open): counting countries means reading the whole
    // cached list and parsing every config in it, which ran on the
    // main thread on every menu open. The count now runs on one
    // background thread, keyed by the cache file stamp (length and
    // modified time), and the menu reads the last computed list at
    // once. A changed list invalidates by stamp and recomputes in
    // the background; Engine also prewarms right after storing a
    // fresh list, and MainActivity prewarms at start, so the first
    // open already has counts. Decor first, counting behind it.
    private val countLock = Any()
    private var countedStamp: Pair<Long, Long>? = null
    private var counted: List<Pair<Country, Int>>? = null
    private var countingStamp: Pair<Long, Long>? = null
    // A failed count retries on a later open, with a backoff so
    // a persistently unreadable cache is not reparsed on every
    // menu open.
    private var failedStamp: Pair<Long, Long>? = null
    private var failedAtMs = 0L
    private const val COUNT_RETRY_MS = 30_000L
    private val countExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "wayout-countries").apply { isDaemon = true }
    }

    private fun cacheStamp(context: Context): Pair<Long, Long> {
        val cache = File(context.applicationContext.filesDir, "mixed_cache.txt")
        return if (cache.isFile) cache.length() to cache.lastModified() else 0L to 0L
    }

    /** Start the background count now, so a later menu open is instant. */
    fun prewarm(context: Context) {
        selectable(context)
    }

    private val defaultSorted: List<Pair<Country, Int>> =
        ALL.map { it to 0 }.sortedBy { it.first.name }

    fun selectable(context: Context): List<Pair<Country, Int>> {
        val appContext = context.applicationContext
        val stamp = cacheStamp(appContext)
        synchronized(countLock) {
            if (countedStamp == stamp) counted?.let { return it }
            val failedRecently = failedStamp == stamp &&
                System.currentTimeMillis() - failedAtMs < COUNT_RETRY_MS
            if (countingStamp != stamp && !failedRecently) {
                countingStamp = stamp
                countExecutor.execute {
                    // A stamp already superseded while queued
                    // never pays for a full parse.
                    val stillWanted = synchronized(countLock) { countingStamp == stamp }
                    val result = if (stillWanted) {
                        runCatching { computeSelectable(appContext) }.getOrNull()
                    } else {
                        null
                    }
                    synchronized(countLock) {
                        // A newer stamp may have started counting
                        // while this ran; only the newest lands.
                        // A failed count clears its stamp so the
                        // next menu open retries instead of serving
                        // the stale list forever.
                        if (countingStamp == stamp) {
                            if (result != null) {
                                counted = result
                                countedStamp = stamp
                                failedStamp = null
                            } else if (stillWanted) {
                                failedStamp = stamp
                                failedAtMs = System.currentTimeMillis()
                            }
                            countingStamp = null
                        }
                    }
                }
            }
            return (counted ?: defaultSorted).sortedBy { it.first.name }
        }
    }

    /**
     * Which list the country counts read, mirroring the
     * connect road in Engine.loadList: the cache when it is
     * a usable list, else the seed when it is, else nothing.
     * A tiny cache and a tiny seed both lose, so the menu
     * never promises countries a connect would not serve.
     * The seed supplier runs only when the cache is
     * unusable, so a healthy cache never pays the seed
     * asset read or parse.
     */
    internal fun countedCandidates(
        cacheCandidates: List<ProxyCandidate>,
        seedCandidates: () -> List<ProxyCandidate>,
    ): List<ProxyCandidate> =
        if (ListSeed.isUsableList(cacheCandidates.size)) {
            cacheCandidates
        } else {
            seedCandidates().takeIf { ListSeed.isUsableList(it.size) } ?: emptyList()
        }

    private fun computeSelectable(context: Context): List<Pair<Country, Int>> {
        val cache = File(context.applicationContext.filesDir, "mixed_cache.txt")
        val counts = HashMap<String, Int>()
        // Counts read the same list a connect would: the
        // on-device cache when it is usable, else the
        // built-in seed, so a fresh install shows country
        // rows with counts before its first download ever
        // lands. A cache under the usable floor, not only
        // one that parses to nothing, falls through to the
        // seed, mirroring Engine.loadList.
        // The stamp stays the cache file stamp: storing a
        // downloaded cache changes it and recounts, while
        // seed counts under an absent or tiny cache stand
        // until then. The seed asset cannot change inside a
        // process, and a new APK starts a new process, so no
        // seed stamp is needed beside the cache stamp.
        val cacheText = if (cache.isFile && cache.length() in 1..(16L * 1024 * 1024)) {
            // A read failure throws, so the count retries later
            // instead of caching the default list under this
            // stamp forever. An absent or empty cache is not a
            // failure: the seed, or the default 23, stand.
            StoredFileGuard.readTextCapped(cache, 16L * 1024 * 1024)
                ?: throw java.io.IOException("list cache unreadable")
        } else {
            null
        }
        val cacheCandidates = cacheText?.let { ProxyLink.parseAll(it) }.orEmpty()
        val candidates = countedCandidates(cacheCandidates) {
            ListSeed.read(context)?.let { ProxyLink.parseAll(it) }.orEmpty()
        }
        for (candidate in candidates) {
            val code = ProxyLink.countryCodeOf(candidate.name) ?: continue
            // EU is a display name for a proven exit, never a
            // selectable country: no trace ever proves EU, so
            // the pick could never pass the country gate.
            if (code == "EU") continue
            if (CountryNames.nameOf(code) == null && byCode[code] == null) continue
            counts[code] = (counts[code] ?: 0) + 1
        }
        if (counts.isEmpty()) return defaultSorted
        val merged = LinkedHashMap<String, Pair<Country, Int>>()
        for (country in ALL) merged[country.code] = country to (counts[country.code] ?: 0)
        for ((code, count) in counts) {
            if (code !in merged) {
                val country = of(code) ?: continue
                merged[code] = country to count
            }
        }
        return merged.values.sortedBy { it.first.name }
    }

    /**
     * Display name for a proven exit country code (from the trace): the
     * default 23 first, then the full ISO table in [CountryNames],
     * and only then the bare code. A proven exit can land anywhere, so
     * display is not limited to the default list or to what the
     * current list makes selectable.
     */
    fun nameOf(code: String): String {
        val upper = code.uppercase()
        val english = byCode[upper]?.englishName ?: CountryNames.nameOf(upper) ?: return code
        return L10n.countryName(upper, english)
    }

    /**
     * The regional-indicator flag for ANY two-letter code, selectable
     * or not: the same math [Country.flag] uses, ungated, so a proven
     * Estonian exit renders its flag instead of an empty string.
     */
    fun flagOf(code: String): String {
        val upper = code.uppercase()
        if (upper.length != 2 || !upper.all { it in 'A'..'Z' }) return ""
        return buildString {
            for (letter in upper) {
                append(Character.toChars(0x1F1E6 + (letter - 'A')))
            }
        }
    }
}
