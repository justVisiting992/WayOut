package app.wayout.proxy

import android.content.Context
import java.io.File

/**
 * The 23 selectable exit countries (plan D9): the 16 mihomo countries plus
 * Israel, Italy, Austria, Latvia, UAE, Norway and Ireland, added by the user
 * for the app. The flag is derived from the code with the same regional
 * indicator math the parser uses to read flags out of config names, so the
 * two can never drift apart.
 */
object Countries {
    data class Country(val code: String, val name: String) {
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

    fun of(code: String?): Country? = code?.let {
        val upper = it.uppercase()
        byCode[upper] ?: CountryNames.nameOf(upper)?.let { name -> Country(upper, name) }
    }

    /**
     * Selectable countries, dynamic from the cached mixed list:
     * every country flag found in a cached config name becomes
     * selectable, with its config count, unioned with the
     * default 23 so a country the list rotated out stays
     * pickable. Cache empty or unreadable: the default 23
     * alone, no counts. Sorted by name. Junk flags with no ISO
     * name never become countries. Selection, pool and the
     * country proof gate are code-generic in Engine, so any
     * country found here rides the same checked road.
     */
    fun selectable(context: Context): List<Pair<Country, Int>> {
        val cache = File(context.applicationContext.filesDir, "mixed_cache.txt")
        val counts = HashMap<String, Int>()
        if (cache.isFile && cache.length() in 1..(16L * 1024 * 1024)) {
            val text = runCatching { cache.readText() }.getOrDefault("")
            for (candidate in ProxyLink.parseAll(text)) {
                val code = ProxyLink.countryCodeOf(candidate.name) ?: continue
                if (CountryNames.nameOf(code) == null && byCode[code] == null) continue
                counts[code] = (counts[code] ?: 0) + 1
            }
        }
        if (counts.isEmpty()) return ALL.map { it to 0 }.sortedBy { it.first.name }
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
     * selectable 23 first, then the full ISO table in [CountryNames],
     * and only then the bare code. A proven exit can land anywhere, so
     * display is not limited to what can be selected.
     */
    fun nameOf(code: String): String = of(code)?.name ?: CountryNames.nameOf(code) ?: code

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
