// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.safeString
import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/**
 * The app language: English, Persian, Simplified Chinese or
 * Russian, chosen at the very top of the settings menu and
 * persisted in the same preferences store as every other
 * setting. On the very first launch, before any manual choice
 * exists, the primary system locale decides: Persian opens
 * Persian, Russian opens Russian, Simplified Chinese opens
 * Chinese, anything else (Traditional Chinese included, this
 * app does not claim it) opens English. That first-launch
 * result is persisted, and a manual choice in settings
 * overwrites it and wins on every later launch, in every
 * direction. Persian brings the Vazirmatn font and
 * right-to-left layout; Chinese and Russian are left-to-right
 * and wear the platform sans, whose CJK and Cyrillic faces
 * read natively where Rajdhani has no glyphs. Every language
 * is written the way its own proxy software writes it, never
 * word-swapped: Persian formal شما implied with ZWNJ
 * compounds, Chinese short verb-first labels with 出口, 配置
 * and 订阅 as everyday words, Russian plain sentences with
 * конфиг and подписка as users say them. English-origin
 * jargon (SOCKS, VPN, QR, IP, DNS, MASQUE, WARP, GitHub)
 * stays in English script in all four.
 *
 * The UI is programmatic with hardcoded English literals, so the
 * translation table is keyed by the English source string and
 * applied where text is displayed: the shared helpers in
 * MainActivity, direct text assignments, the notification, the
 * tile and the scanner. Dynamic sentences (counts, names, ports)
 * are matched by pattern below and rebuilt in Persian word
 * order, never word-swapped. Anything unmapped (config remarks,
 * subscription names, app labels, scraped values) shows as-is:
 * it is user data, not app text. The exported living log stays
 * English on purpose; it is a diagnostic file, not UI.
 */
object L10n {
    const val ENGLISH = "en"
    const val PERSIAN = "fa"
    const val CHINESE = "zh"
    const val RUSSIAN = "ru"

    /** Every language the picker offers, in picker order. */
    val SUPPORTED = listOf(PERSIAN, ENGLISH, CHINESE, RUSSIAN)
    private const val PREFS = "wayout_prefs"
    private const val KEY_LANGUAGE = "app_language"

    @Volatile
    var language: String = ENGLISH
        private set

    // load and save race in real life: the activity wraps its
    // base context while the VPN service loads for its
    // notification, and a first-launch load persisting its
    // system result must never overwrite a manual save that
    // landed between its read and its write. One lock makes
    // read, resolve, persist and the standing value atomic.
    private val languageLock = Any()

    val isFa: Boolean get() = language == PERSIAN

    /** Display font road: Persian Vazirmatn, Chinese and Russian platform sans. */
    val usesPlatformSans: Boolean get() = language == CHINESE || language == RUSSIAN

    // ---------------------------------------------------------- language resolution and context
    // Saved manual choice wins both directions; first launch
    // follows the system locale once and persists. wrap sets
    // locale and layout direction so Persian is RTL with
    // Vazirmatn on every window, scanner and tile included.
    /**
     * Pure resolution, unit-tested: a saved manual choice always
     * wins; with none saved, the primary system locale decides.
     * Tags are read the way platforms actually hand them over:
     * any case, underscore or hyphen separators, a region or
     * extension after the language, and the ISO 639-2/3 codes
     * (fas and per, rus, zho and chi, eng) beside the two
     * letter forms, so a saved "FA", "fa_IR" or "fas" is the
     * Persian choice it plainly is instead of English.
     * Persian in any variant opens Persian, Russian opens
     * Russian. For Chinese the script subtag decides first:
     * zh-Hans opens Chinese even in a Traditional region, and
     * zh-Hant opens English even in a Simplified one, because
     * the app ships Simplified only and never claims a script
     * it does not carry. With no script subtag, zh in TW, HK
     * or MO is Traditional and opens English; zh anywhere
     * else, and a bare zh, the common Android default for
     * that tag, open Chinese. A blank saved value is no
     * choice at all and falls through to the system tag; a
     * saved choice this app does not carry opens English and
     * still wins over the system.
     */
    fun resolveLanguage(saved: String?, systemLanguage: String?): String {
        val savedTag = normalizeTag(saved)
        if (savedTag.isNotEmpty()) {
            return languageOfTag(savedTag) ?: ENGLISH
        }
        return languageOfTag(normalizeTag(systemLanguage)) ?: ENGLISH
    }

    private fun normalizeTag(raw: String?): String =
        raw?.trim()?.lowercase(Locale.ROOT)
            ?.replace('_', '-')?.replace(" ", "").orEmpty()

    /** The app language one normalized tag names, or null. */
    private fun languageOfTag(tag: String): String? {
        val parts = tag.split('-').filter { it.isNotEmpty() }
        return when (parts.firstOrNull()) {
            PERSIAN, "fas", "per" -> PERSIAN
            RUSSIAN, "rus" -> RUSSIAN
            ENGLISH, "eng" -> ENGLISH
            CHINESE, "zho", "chi" -> when {
                "hans" in parts -> CHINESE
                "hant" in parts -> ENGLISH
                parts.any { it in setOf("tw", "hk", "mo") } -> ENGLISH
                else -> CHINESE
            }
            else -> null
        }
    }

    /** The platform locale one app language wears. */
    fun localeFor(lang: String): Locale = when (resolveLanguage(lang, null)) {
        PERSIAN -> Locale(PERSIAN)
        CHINESE -> Locale.SIMPLIFIED_CHINESE
        RUSSIAN -> Locale(RUSSIAN)
        else -> Locale(ENGLISH)
    }

    fun load(context: Context): String = synchronized(languageLock) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = prefs.safeString(KEY_LANGUAGE, null)
        if (!saved.isNullOrBlank()) {
            language = resolveLanguage(saved, null)
            return@synchronized language
        }
        // First launch, no manual choice yet: the standard
        // platform road is the primary locale of the system
        // configuration locale list (Configuration.getLocales,
        // API 24 and up; the app floor is API 29). The result is
        // persisted so the first-launch language is stable, and
        // save() overwrites it the moment the user chooses.
        // The whole read, resolve and persist runs under the
        // lock above, so a concurrent save cannot be undone
        // by a first-launch result resolved from a stale read.
        val locales = context.resources.configuration.locales
        val systemLanguage = if (locales.isEmpty) null else locales[0].toLanguageTag()
        language = resolveLanguage(null, systemLanguage)
        prefs.edit().putString(KEY_LANGUAGE, language).apply()
        language
    }

    fun save(context: Context, lang: String) {
        synchronized(languageLock) {
            language = resolveLanguage(lang, null)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_LANGUAGE, language).apply()
        }
    }

    /**
     * Wrap a base context in the chosen locale, so layout
     * direction, resource qualifiers (values-fa theme with the
     * Vazirmatn font family) and platform country names follow
     * the in-app choice instead of the phone's language. The
     * process default locale is deliberately not mutated:
     * that global belongs to the phone, every WayOut road
     * that needs the app language names it explicitly
     * (localeFor, the tables below), and a silent setDefault
     * here changed formatting and casing in code that never
     * asked for the app language.
     */
    fun wrap(base: Context): Context {
        load(base)
        val locale = localeFor(language)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        config.setLayoutDirection(locale)
        return base.createConfigurationContext(config)
    }

    /**
     * Country name in the app language from platform locale
     * data, complete for every ISO code. English keeps the
     * bundled English name; Persian, Chinese and Russian ask
     * the platform, so no country table can rot here.
     */
    fun countryName(code: String, english: String): String {
        if (language == ENGLISH) return english
        return countryNameIn(code, language, english)
    }

    /**
     * Country name in a named language, for pattern builders:
     * the named language decides, never the standing one, so
     * a Persian sentence built while another language stands
     * still names its countries in Persian. The code is
     * trimmed, case-folded in the root locale and the UK
     * alias reads as GB, the code the platform data carries.
     * An unknown code falls back to [fallback], by default
     * the normalized code itself.
     */
    internal fun countryNameIn(
        code: String,
        lang: String,
        fallback: String = code.trim().uppercase(Locale.ROOT),
    ): String {
        val normalized = code.trim().uppercase(Locale.ROOT)
            .let { if (it == "UK") "GB" else it }
        if (normalized.length != 2 || !normalized.all { it in 'A'..'Z' }) {
            return fallback
        }
        val name = Locale("", normalized)
            .getDisplayCountry(localeFor(lang))
        return if (name.isNullOrBlank() ||
            name.equals(normalized, ignoreCase = true)
        ) fallback else name
    }

    /** Persian digits for counts in prose; technical values keep Latin digits. */
    private fun faNum(text: String): String =
        text.map { c -> if (c in '0'..'9') '۰' + (c - '0') else c }.joinToString("")

    /**
     * Traffic counter in Persian: Persian digits and decimal
     * mark, unit stays English (user order 2026-12-13:
     * sign, then Persian number, then English unit). The
     * LTR isolate keeps that visual order inside the RTL
     * paragraph; without it bidi puts the unit before the
     * number. A Unicode minus is read as the sign it is and
     * a thousands comma between digits takes the Persian
     * separator, so a signed or grouped value localizes the
     * same way a plain one does. Other languages pass the
     * string through.
     */
    fun counter(text: String): String = counter(text, language)

    internal fun counter(text: String, lang: String): String {
        if (resolveLanguage(lang, null) != PERSIAN) return text
        val grouped = text.replace('\u2212', '-')
            .replace(Regex("""(?<=\d),(?=\d)"""), "\u066c")
        return "\u2066" + faNum(grouped).replace('.', '\u066b') + "\u2069"
    }

    /** A count in prose digits: Persian digits in Persian. */
    fun count(n: Int): String = count(n, language)

    internal fun count(n: Int, lang: String): String =
        if (resolveLanguage(lang, null) == PERSIAN) {
            faNum(n.toString())
        } else {
            n.toString()
        }

    /**
     * A gauge percent as one localized unit. Persian
     * reads the percent sign first with Persian digits;
     * the raw Latin form stood unlocalized on line 3 in
     * every language and its sign jumped sides in RTL.
     * A negative percent keeps its sign at the very front,
     * before the percent sign, instead of stranding it
     * between the sign and the digits.
     */
    fun percent(n: Int): String = percent(n, language)

    internal fun percent(n: Int, lang: String): String =
        if (resolveLanguage(lang, null) == PERSIAN) {
            // Logical order digits then sign (CLDR fa):
            // sign-first logical rendered the sign at the
            // far side of the digits in an RTL paragraph.
            if (n < 0) {
                "-" + faNum(n.toString().drop(1)) + "\u066a"
            } else {
                faNum(n.toString()) + "\u066a"
            }
        } else {
            "$n%"
        }

    /** A canvas gauge number: localized digits, no isolate. */
    fun gaugeNumber(text: String): String = gaugeNumber(text, language)

    internal fun gaugeNumber(text: String, lang: String): String =
        if (resolveLanguage(lang, null) == PERSIAN) {
            val grouped = text.replace('\u2212', '-')
                .replace(Regex("""(?<=\d),(?=\d)"""), "\u066c")
            faNum(grouped).replace('.', '\u066b')
        } else {
            text
        }

    /**
     * A short age in the standing language: 5s, 3m, 2h, then
     * whole days, so a three day old stamp never reads as
     * 72h. A negative age is clock skew, not a duration, and
     * reads as just now like any age under five seconds.
     */
    fun ago(seconds: Long): String = ago(seconds, language)

    internal fun ago(seconds: Long, lang: String): String {
        val standing = resolveLanguage(lang, null)
        return when {
            seconds < 5 -> translate("Just now", standing)
            seconds < 60 -> when (standing) {
                PERSIAN -> faNum(seconds.toString()) + " \u062b\u0627\u0646\u06cc\u0647"
                CHINESE -> "$seconds \u79d2"
                RUSSIAN -> "$seconds \u0441"
                else -> "${seconds}s"
            }
            seconds < 3600 -> when (standing) {
                PERSIAN -> faNum((seconds / 60).toString()) + " \u062f\u0642\u06cc\u0642\u0647"
                CHINESE -> "${seconds / 60} \u5206\u949f"
                RUSSIAN -> "${seconds / 60} \u043c\u0438\u043d"
                else -> "${seconds / 60}m"
            }
            seconds < 86_400 -> when (standing) {
                PERSIAN -> faNum((seconds / 3600).toString()) + " \u0633\u0627\u0639\u062a"
                CHINESE -> "${seconds / 3600} \u5c0f\u65f6"
                RUSSIAN -> "${seconds / 3600} \u0447"
                else -> "${seconds / 3600}h"
            }
            else -> when (standing) {
                PERSIAN -> faNum((seconds / 86_400).toString()) + " \u0631\u0648\u0632"
                CHINESE -> "${seconds / 86_400} \u5929"
                RUSSIAN -> "${seconds / 86_400} \u0434"
                else -> "${seconds / 86_400}d"
            }
        }
    }

    /** Translate one displayed string; English and unknown strings pass through. */
    fun t(text: String): String = translate(text, language)

    /**
     * One dynamic value (name, URL, IP, version, count
     * list) as its own bidi unit inside a Persian
     * sentence built by concatenation. Other languages
     * pass through: their paragraphs are left to right
     * and need no isolate. See BidiPolicy.
     */
    fun isolate(value: String): String =
        if (isFa) BidiPolicy.isolate(value) else value

    /** A Persian label-and-value pair as one RTL unit. */
    fun isolateRtl(value: String): String =
        if (isFa) BidiPolicy.isolateRtl(value) else value

    /**
     * The fixed table of one language, for the completeness
     * test: every language must carry exactly the Persian
     * table's keys, so a new string cannot ship translated
     * in one language and English in another.
     */
    internal fun tableKeys(lang: String): Set<String> = table(lang).keys

    /** The fixed table itself, for the completeness test. */
    internal fun table(lang: String): Map<String, String> =
        when (resolveLanguage(lang, null)) {
            PERSIAN -> FA
            CHINESE -> ZH
            RUSSIAN -> RU
            else -> emptyMap()
        }

    internal fun translate(text: String, rawLang: String): String {
        val lang = resolveLanguage(rawLang, null)
        if (lang == ENGLISH || text.isEmpty()) return text
        val table = when (lang) {
            PERSIAN -> FA
            CHINESE -> ZH
            RUSSIAN -> RU
            else -> return text
        }
        // Persian paragraphs carry English technical
        // tokens (DNS, GPS, domain:, *.example.com,
        // versions, ports). Every Latin or digit run
        // rides an LRI isolate so punctuation stays
        // attached and reading order is logical, in
        // explanations, labels, announcements and
        // dynamic pattern sentences alike (BidiPolicy).
        // Unknown strings are user data or unmapped
        // narration; their Latin runs isolate the same
        // way instead of reversing inside the sentence.
        fun finish(result: String): String =
            if (lang == PERSIAN) {
                BidiPolicy.isolateLatinRuns(result)
            } else {
                result
            }
        table[text]?.let { return finish(it) }
        val patterns = when (lang) {
            PERSIAN -> PATTERNS
            CHINESE -> PATTERNS_ZH
            else -> PATTERNS_RU
        }
        for ((pattern, build) in patterns) {
            val match = pattern.matchEntire(text) ?: continue
            return finish(build(match))
        }
        return finish(text)
    }

    /**
     * The update dialogue subtitle, its two sentences
     * translated separately: each pattern below matches one
     * whole sentence, so the joined string matched neither
     * and the Persian dialogue read the subtitle in English.
     */
    fun updateSubtitle(newVersion: String, currentVersion: String): String =
        updateSubtitle(newVersion, currentVersion, language)

    /** The subtitle in a named language, so tests can pin each. */
    internal fun updateSubtitle(
        newVersion: String,
        currentVersion: String,
        lang: String,
    ): String =
        translate("WayOut $newVersion is on GitHub. ", lang) +
            translate("You have $currentVersion.", lang)

    // ---------------------------------------------------------- dynamic sentence patterns
    // Whole-sentence patterns rebuilt in Persian word order,
    // never word-swapped. Values inside (counts, names,
    // ports, versions) ride through; technical digits and
    // Latin jargon keep their script inside the RTL line.
    private val PATTERNS: MutableList<Pair<Regex, (MatchResult) -> String>> = mutableListOf(
        Regex("""Serving without (.+)""") to { m ->
            "بدون این‌ها وصل شد: " + m.groupValues[1]
                .replace("LAN sharing", "اشتراک‌گذاری شبکهٔ محلی")
                .replace("manual bypass list", "فهرست دور زدن دستی")
                .replace("manual geo entries", "ورودی‌های جغرافیایی دستی")
                .replace("routing", "مسیریابی")
        },
        Regex("""Invalid lines: (.+) and (\d+) more""") to { m ->
            "خط‌های نامعتبر: ${m.groupValues[1]} و ${faNum(m.groupValues[2])} تای دیگر"
        },
        Regex("""Invalid lines: (.+)""") to { m -> "خط‌های نامعتبر: ${m.groupValues[1]}" },
        Regex("""Warning lines: (.+) and (\d+) more""") to { m ->
            "خط‌های دارای هشدار: ${m.groupValues[1]} و ${faNum(m.groupValues[2])} تای دیگر"
        },
        Regex("""Warning lines: (.+)""") to { m -> "خط‌های دارای هشدار: ${m.groupValues[1]}" },
        Regex("""\+(\d+) more""") to { m -> "+${faNum(m.groupValues[1])} مورد دیگر" },
        Regex("""1 valid entry""") to { "۱ مورد معتبر" },
        Regex("""(\d+) valid entries""") to { m -> "${faNum(m.groupValues[1])} مورد معتبر" },
        Regex("""(\d+) selected""") to { m -> "${faNum(m.groupValues[1])} برنامه انتخاب شده" },
        Regex("""(\d+) configs in list""") to { m -> "${faNum(m.groupValues[1])} کانفیگ در فهرست" },
        Regex("""(\d+) configs""") to { m -> "${faNum(m.groupValues[1])} کانفیگ" },
        Regex("""1 config""") to { "۱ کانفیگ" },
        Regex("""Show more apps \((\d+) more\)""") to { m -> "نمایش برنامه‌های بیشتر (${faNum(m.groupValues[1])} تای دیگر)" },
        Regex("""Show more countries \((\d+) more\)""") to { m -> "نمایش کشورهای بیشتر (${faNum(m.groupValues[1])} تای دیگر)" },
        Regex("""Fraud score (\d+)""") to { m -> "امتیاز تقلب ${faNum(m.groupValues[1])}" },
        Regex("""(\d+) flagged""") to { m -> "${faNum(m.groupValues[1])} مورد علامت خورده" },
        Regex("""Port must be 1 to 65535, not (\d+) or (\d+)""") to { m ->
            "پورت باید بین 1 تا 65535 باشد، به‌جز ${m.groupValues[1]} و ${m.groupValues[2]}"
        },
        Regex("""Version (.+) is available""") to { m -> "نسخهٔ ${m.groupValues[1]} آمده است" },
        Regex("""You have (.+)\.""") to { m -> "نسخهٔ شما ${m.groupValues[1]} است." },
        Regex("""WayOut (.+) is on GitHub\. ?""") to { m -> "WayOut ${m.groupValues[1]} روی GitHub منتشر شده است. " },
        Regex("""Bundled with the app, refreshes in background\. Saved source: (.+), latest release\.""") to { m ->
            "همراه برنامه است و در پس‌زمینه به‌روز می‌شود. منبع ذخیره‌شده: ${m.groupValues[1]}، آخرین نسخه."
        },
        Regex("""Update failed\. Bundled data stands, refreshes in background\. Saved source: (.+), latest release\.""") to { m ->
            "به‌روزرسانی نشد. دادهٔ همراه برنامه سر جایش است و در پس‌زمینه به‌روز می‌شود. منبع ذخیره‌شده: ${m.groupValues[1]}، آخرین نسخه."
        },
        Regex("""Update failed\. Last update (.+)\. Saved source: (.+), latest release\.""") to { m ->
            "به‌روزرسانی نشد. آخرین به‌روزرسانی ${m.groupValues[1]} بود. منبع ذخیره‌شده: ${m.groupValues[2]}، آخرین نسخه."
        },
        Regex("""Updated (.+)\. Saved source: (.+), latest release\. Files refresh in background\.""") to { m ->
            "${m.groupValues[1]} به‌روز شد. منبع ذخیره‌شده: ${m.groupValues[2]}، آخرین نسخه. فایل‌ها در پس‌زمینه به‌روز می‌شوند."
        },
        Regex("""Confirm removing (.+)""") to { m -> "«${m.groupValues[1]}» حذف شود؟" },
        Regex("""Remove (.+)""") to { m -> "حذف «${m.groupValues[1]}»" },
        Regex("""(.+), selected test provider""") to { m -> "${m.groupValues[1]}، سرور تست انتخاب‌شده" },
        Regex("""(.+), test provider""") to { m -> "${m.groupValues[1]}، سرور تست" },
        Regex("""(.+), selected test size""") to { m -> "${translate(m.groupValues[1], PERSIAN)}، اندازهٔ تست انتخاب‌شده" },
        Regex("""(.+), test size""") to { m -> "${translate(m.groupValues[1], PERSIAN)}، اندازهٔ تست" },
        Regex(
            """This size uses up to (\d+) MB download and (\d+) MB upload, (\d+) MB in total\. It runs only when you tap Start\.""",
        ) to { m ->
            "این اندازه حداکثر ${m.groupValues[1]} MB دانلود و " +
                "${m.groupValues[2]} MB آپلود مصرف می‌کند، در مجموع " +
                "${m.groupValues[3]} MB. فقط با زدن شروع اجرا می‌شود."
        },
        Regex("""(.+), expanded""") to { m -> "${translate(m.groupValues[1], PERSIAN)}، باز شده" },
        Regex("""(.+), collapsed""") to { m -> "${translate(m.groupValues[1], PERSIAN)}، بسته شده" },
        Regex("""(.+), selected""") to { m -> "${translate(m.groupValues[1], PERSIAN)}، انتخاب‌شده" },
        Regex("""(.+), not selected""") to { m -> "${translate(m.groupValues[1], PERSIAN)}، انتخاب‌نشده" },
        Regex("""Download (.+), upload (.+)\.""") to { m ->
            "دانلود ${m.groupValues[1]}، آپلود ${m.groupValues[2]}."
        },
        Regex("""Done\. Download (.+), upload (.+)\.""") to { m ->
            "تمام شد. دانلود ${m.groupValues[1]}، آپلود ${m.groupValues[2]}."
        },
        Regex("""Download (.+)\.""") to { m -> "دانلود ${m.groupValues[1]}." },
        Regex("""Upload (.+)\.""") to { m -> "آپلود ${m.groupValues[1]}." },
        Regex("""Speed gauge\. (.+)""") to { m -> "نشانگر سرعت. ${translate(m.groupValues[1], PERSIAN)}" },
        Regex("""Traffic graph, last 60 seconds\. (.+)""") to { m ->
            "نمودار ترافیک، ۶۰ ثانیهٔ گذشته. ${translate(m.groupValues[1], PERSIAN)}"
        },
        // Engine narration and status lines with values inside.
        Regex("""Downloading routing data: (.+)""") to { m -> "در حال دانلود داده‌های مسیریابی: ${m.groupValues[1]}" },
        Regex("""Exit is in ([A-Z]{2}), not ([A-Z]{2})""") to { m ->
            "خروجی در ${countryNameIn(m.groupValues[1], PERSIAN)} است، نه ${countryNameIn(m.groupValues[2], PERSIAN)}"
        },
        Regex("""Exit is in ([A-Z]{2}), not ([A-Z]{2}), checking next""") to { m ->
            "خروجی در ${countryNameIn(m.groupValues[1], PERSIAN)} است، نه ${countryNameIn(m.groupValues[2], PERSIAN)}؛ بعدی بررسی می‌شود"
        },
        Regex("""Config named ([A-Z]{2}), exit is in ([A-Z]{2})""") to { m ->
            "اسم کانفیگ ${countryNameIn(m.groupValues[1], PERSIAN)} است، ولی خروجی در ${countryNameIn(m.groupValues[2], PERSIAN)} است"
        },
        // Subscription add/update results.
        Regex("""Already added: (.+) \((\d+) configs\)""") to { m ->
            "«${m.groupValues[1]}» از قبل هست (${faNum(m.groupValues[2])} کانفیگ)"
        },
        Regex("""Already added: (.+)""") to { m -> "«${m.groupValues[1]}» از قبل هست" },
        Regex("""Config added: (.+)""") to { m -> "کانفیگ اضافه شد: ${m.groupValues[1]}" },
        Regex("""List added: (\d+) configs""") to { m -> "فهرست اضافه شد: ${faNum(m.groupValues[1])} کانفیگ" },
        Regex("""Subscription added: (.+) \((\d+) configs\)""") to { m ->
            "اشتراک «${m.groupValues[1]}» اضافه شد (${faNum(m.groupValues[2])} کانفیگ)"
        },
        Regex("""Subscription updated: (.+) \((\d+) configs\)""") to { m ->
            "اشتراک «${m.groupValues[1]}» به‌روز شد (${faNum(m.groupValues[2])} کانفیگ)"
        },
        Regex("""Update failed, cache kept: (.+) \((\d+) configs\)""") to { m ->
            "اشتراک «${m.groupValues[1]}» به‌روز نشد، نسخه ذخیره‌شده ماند (${faNum(m.groupValues[2])} کانفیگ)"
        },
        Regex("""Could not fetch subscription: (.+)""") to { m -> "اشتراک گرفته نشد: ${m.groupValues[1]}" },
        Regex("""One link failed: (.+)""") to { m -> "یک لینک نشد: ${m.groupValues[1]}" },
        Regex("""Only the first (\d+) links were added""") to { m ->
            "فقط ${faNum(m.groupValues[1])} لینک اول اضافه شد"
        },
        Regex("""Trying a better WARP road: (.+), proof within (\d+) seconds""") to { m ->
            "در حال امتحان مسیر بهتر WARP: ${m.groupValues[1]}، اثبات حداکثر تا ${faNum(m.groupValues[2])} ثانیه"
        },
        Regex("""Best WARP road: (.+)\. WARP UDP quality (good|fair|poor|unknown), (\d+) ms, (\d+)% loss\. Preferred protocol unchanged""") to { m ->
            val word = when (m.groupValues[2]) {
                "good" -> "خوب"
                "fair" -> "متوسط"
                "poor" -> "ضعیف"
                else -> "نامعلوم"
            }
            "بهترین مسیر WARP: ${m.groupValues[1]}. کیفیت UDP در WARP $word است، ${m.groupValues[3]} ms، افت ${m.groupValues[4]}٪. پروتکل ترجیحی تغییر نکرد"
        },
        Regex("""Best WARP road: (.+)\. WARP UDP quality (good|fair|poor|unknown), (\d+) ms, (\d+)% loss""") to { m ->
            val word = when (m.groupValues[2]) {
                "good" -> "خوب"
                "fair" -> "متوسط"
                "poor" -> "ضعیف"
                else -> "نامعلوم"
            }
            "بهترین مسیر WARP: ${m.groupValues[1]}. کیفیت UDP در WARP $word است، ${m.groupValues[3]} ms، افت ${m.groupValues[4]}٪"
        },
        Regex("""WARP UDP quality (good|fair|poor|unknown): (.+), (\d+) ms, (\d+)% loss, jitter (\d+) ms""") to { m ->
            val word = when (m.groupValues[1]) {
                "good" -> "خوب"
                "fair" -> "متوسط"
                "poor" -> "ضعیف"
                else -> "نامعلوم"
            }
            "کیفیت UDP در WARP $word است: ${m.groupValues[2]}، ${m.groupValues[3]} ms، افت ${m.groupValues[4]}٪، لرزش ${m.groupValues[5]} ms"
        },
    )

    // Chinese dynamic sentences: counts take 个, no plural
    // machinery, values ride through in Latin digits.
    private val PATTERNS_ZH: MutableList<Pair<Regex, (MatchResult) -> String>> = mutableListOf(
        Regex("""Serving without (.+)""") to { m ->
            "已连接，但缺少：" + m.groupValues[1]
                .replace("LAN sharing", "局域网共享")
                .replace("manual bypass list", "手动绕过列表")
                .replace("manual geo entries", "手动地理条目")
                .replace("routing", "路由")
        },
        Regex("""Invalid lines: (.+) and (\d+) more""") to { m ->
            "无效行：${m.groupValues[1]}，还有 ${m.groupValues[2]} 行"
        },
        Regex("""Invalid lines: (.+)""") to { m -> "无效行：${m.groupValues[1]}" },
        Regex("""Warning lines: (.+) and (\d+) more""") to { m ->
            "警告行：${m.groupValues[1]}，还有 ${m.groupValues[2]} 行"
        },
        Regex("""Warning lines: (.+)""") to { m -> "警告行：${m.groupValues[1]}" },
        Regex("""\+(\d+) more""") to { m -> "还有 ${m.groupValues[1]} 个" },
        Regex("""1 valid entry""") to { "1 条有效" },
        Regex("""(\d+) valid entries""") to { m -> "${m.groupValues[1]} 条有效" },
        Regex("""(\d+) selected""") to { m -> "已选 ${m.groupValues[1]} 个应用" },
        Regex("""(\d+) configs in list""") to { m -> "列表中有 ${m.groupValues[1]} 个配置" },
        Regex("""(\d+) configs""") to { m -> "${m.groupValues[1]} 个配置" },
        Regex("""1 config""") to { "1 个配置" },
        Regex("""Show more apps \((\d+) more\)""") to { m -> "显示更多应用（还有 ${m.groupValues[1]} 个）" },
        Regex("""Show more countries \((\d+) more\)""") to { m -> "显示更多国家（还有 ${m.groupValues[1]} 个）" },
        Regex("""Fraud score (\d+)""") to { m -> "欺诈评分 ${m.groupValues[1]}" },
        Regex("""(\d+) flagged""") to { m -> "${m.groupValues[1]} 项被标记" },
        Regex("""Port must be 1 to 65535, not (\d+) or (\d+)""") to { m ->
            "端口须在 1 到 65535 之间，且不能是 ${m.groupValues[1]} 或 ${m.groupValues[2]}"
        },
        Regex("""Version (.+) is available""") to { m -> "${m.groupValues[1]} 版已发布" },
        Regex("""You have (.+)\.""") to { m -> "你当前是 ${m.groupValues[1]} 版。" },
        Regex("""WayOut (.+) is on GitHub\. ?""") to { m -> "WayOut ${m.groupValues[1]} 已发布到 GitHub。" },
        Regex("""Bundled with the app, refreshes in background\. Saved source: (.+), latest release\.""") to { m ->
            "随应用内置，后台刷新。已保存的来源：${m.groupValues[1]}，最新版本。"
        },
        Regex("""Update failed\. Bundled data stands, refreshes in background\. Saved source: (.+), latest release\.""") to { m ->
            "更新失败。内置数据仍在，后台刷新。已保存的来源：${m.groupValues[1]}，最新版本。"
        },
        Regex("""Update failed\. Last update (.+)\. Saved source: (.+), latest release\.""") to { m ->
            "更新失败。上次更新：${m.groupValues[1]}。已保存的来源：${m.groupValues[2]}，最新版本。"
        },
        Regex("""Updated (.+)\. Saved source: (.+), latest release\. Files refresh in background\.""") to { m ->
            "已于 ${m.groupValues[1]} 更新。已保存的来源：${m.groupValues[2]}，最新版本。文件会在后台刷新。"
        },
        Regex("""Confirm removing (.+)""") to { m -> "确定要删除“${m.groupValues[1]}”吗？" },
        Regex("""Remove (.+)""") to { m -> "删除“${m.groupValues[1]}”" },
        Regex("""(.+), selected test provider""") to { m -> "${m.groupValues[1]}，已选的测速服务器" },
        Regex("""(.+), test provider""") to { m -> "${m.groupValues[1]}，测速服务器" },
        Regex("""(.+), selected test size""") to { m -> "${translate(m.groupValues[1], CHINESE)}，已选的测速大小" },
        Regex("""(.+), test size""") to { m -> "${translate(m.groupValues[1], CHINESE)}，测速大小" },
        Regex(
            """This size uses up to (\d+) MB download and (\d+) MB upload, (\d+) MB in total\. It runs only when you tap Start\.""",
        ) to { m ->
            "这个大小最多用 ${m.groupValues[1]} MB 下载和 ${m.groupValues[2]} MB 上传，" +
                "共 ${m.groupValues[3]} MB。点“开始”后才会运行。"
        },
        Regex("""(.+), expanded""") to { m -> "${translate(m.groupValues[1], CHINESE)}，已展开" },
        Regex("""(.+), collapsed""") to { m -> "${translate(m.groupValues[1], CHINESE)}，已收起" },
        Regex("""(.+), selected""") to { m -> "${translate(m.groupValues[1], CHINESE)}，已选中" },
        Regex("""(.+), not selected""") to { m -> "${translate(m.groupValues[1], CHINESE)}，未选中" },
        Regex("""Download (.+), upload (.+)\.""") to { m ->
            "下载 ${m.groupValues[1]}，上传 ${m.groupValues[2]}。"
        },
        Regex("""Done\. Download (.+), upload (.+)\.""") to { m ->
            "完成。下载 ${m.groupValues[1]}，上传 ${m.groupValues[2]}。"
        },
        Regex("""Download (.+)\.""") to { m -> "下载 ${m.groupValues[1]}。" },
        Regex("""Upload (.+)\.""") to { m -> "上传 ${m.groupValues[1]}。" },
        Regex("""Speed gauge\. (.+)""") to { m -> "速度表。${translate(m.groupValues[1], CHINESE)}" },
        Regex("""Traffic graph, last 60 seconds\. (.+)""") to { m ->
            "流量图，最近 60 秒。${translate(m.groupValues[1], CHINESE)}"
        },
        Regex("""Downloading routing data: (.+)""") to { m -> "正在下载路由数据：${m.groupValues[1]}" },
        Regex("""Exit is in ([A-Z]{2}), not ([A-Z]{2})""") to { m ->
            "出口在${countryNameIn(m.groupValues[1], CHINESE)}，不在${countryNameIn(m.groupValues[2], CHINESE)}"
        },
        Regex("""Exit is in ([A-Z]{2}), not ([A-Z]{2}), checking next""") to { m ->
            "出口在${countryNameIn(m.groupValues[1], CHINESE)}，不在${countryNameIn(m.groupValues[2], CHINESE)}，正在检查下一个"
        },
        Regex("""Config named ([A-Z]{2}), exit is in ([A-Z]{2})""") to { m ->
            "配置名为${countryNameIn(m.groupValues[1], CHINESE)}，但出口在${countryNameIn(m.groupValues[2], CHINESE)}"
        },
        Regex("""Already added: (.+) \((\d+) configs\)""") to { m ->
            "“${m.groupValues[1]}”已经添加过了（${m.groupValues[2]} 个配置）"
        },
        Regex("""Already added: (.+)""") to { m -> "“${m.groupValues[1]}”已经添加过了" },
        Regex("""Config added: (.+)""") to { m -> "已添加配置：${m.groupValues[1]}" },
        Regex("""List added: (\d+) configs""") to { m -> "已添加列表：${m.groupValues[1]} 个配置" },
        Regex("""Subscription added: (.+) \((\d+) configs\)""") to { m ->
            "已添加订阅“${m.groupValues[1]}”（${m.groupValues[2]} 个配置）"
        },
        Regex("""Subscription updated: (.+) \((\d+) configs\)""") to { m ->
            "已更新订阅“${m.groupValues[1]}”（${m.groupValues[2]} 个配置）"
        },
        Regex("""Update failed, cache kept: (.+) \((\d+) configs\)""") to { m ->
            "订阅“${m.groupValues[1]}”更新失败，已保留缓存（${m.groupValues[2]} 个配置）"
        },
        Regex("""Could not fetch subscription: (.+)""") to { m -> "订阅拉取失败：${m.groupValues[1]}" },
        Regex("""One link failed: (.+)""") to { m -> "有一条链接失败：${m.groupValues[1]}" },
        Regex("""Only the first (\d+) links were added""") to { m ->
            "只添加了前 ${m.groupValues[1]} 条链接"
        },
        Regex("""Trying a better WARP road: (.+), proof within (\d+) seconds""") to { m ->
            "正在尝试更好的 WARP 线路：${m.groupValues[1]}，${m.groupValues[2]} 秒内验证"
        },
        Regex("""Best WARP road: (.+)\. WARP UDP quality (good|fair|poor|unknown), (\d+) ms, (\d+)% loss\. Preferred protocol unchanged""") to { m ->
            val word = when (m.groupValues[2]) {
                "good" -> "好"
                "fair" -> "一般"
                "poor" -> "差"
                else -> "未知"
            }
            "最佳 WARP 线路：${m.groupValues[1]}。WARP UDP 质量$word，${m.groupValues[3]} ms，丢包 ${m.groupValues[4]}%。偏好协议未更改"
        },
        Regex("""Best WARP road: (.+)\. WARP UDP quality (good|fair|poor|unknown), (\d+) ms, (\d+)% loss""") to { m ->
            val word = when (m.groupValues[2]) {
                "good" -> "好"
                "fair" -> "一般"
                "poor" -> "差"
                else -> "未知"
            }
            "最佳 WARP 线路：${m.groupValues[1]}。WARP UDP 质量$word，${m.groupValues[3]} ms，丢包 ${m.groupValues[4]}%"
        },
        Regex("""WARP UDP quality (good|fair|poor|unknown): (.+), (\d+) ms, (\d+)% loss, jitter (\d+) ms""") to { m ->
            val word = when (m.groupValues[1]) {
                "good" -> "好"
                "fair" -> "一般"
                "poor" -> "差"
                else -> "未知"
            }
            "WARP UDP 质量$word：${m.groupValues[2]}，${m.groupValues[3]} ms，丢包 ${m.groupValues[4]}%，抖动 ${m.groupValues[5]} ms"
        },
    )

    /**
     * Russian count word: 1 конфиг, 3 конфига, 12 конфигов.
     * The count arrives as the digit string the pattern
     * matched, which user data can make longer than an Int
     * holds; parsing it whole crashed translation on a huge
     * count. Plural agreement only ever reads the last two
     * digits, so those are all that is parsed.
     */
    private fun ruCount(
        digits: String,
        one: String,
        few: String,
        many: String,
    ): String {
        val mod100 = digits.takeLast(2).toIntOrNull() ?: 0
        val mod10 = digits.takeLast(1).toIntOrNull() ?: 0
        return when {
            mod100 in 11..14 -> many
            mod10 == 1 -> one
            mod10 in 2..4 -> few
            else -> many
        }
    }

    private fun ruConfigs(n: String): String =
        "$n ${ruCount(n, "конфиг", "конфига", "конфигов")}"

    // Russian dynamic sentences, rebuilt in Russian word
    // order with real plural agreement on every count.
    private val PATTERNS_RU: MutableList<Pair<Regex, (MatchResult) -> String>> = mutableListOf(
        Regex("""Serving without (.+)""") to { m ->
            "Подключено без: " + m.groupValues[1]
                .replace("LAN sharing", "раздачи в локальной сети")
                .replace("manual bypass list", "ручного списка обхода")
                .replace("manual geo entries", "ручных гео-записей")
                .replace("routing", "маршрутизации")
        },
        Regex("""Invalid lines: (.+) and (\d+) more""") to { m ->
            "Неверные строки: ${m.groupValues[1]} и ещё ${m.groupValues[2]}"
        },
        Regex("""Invalid lines: (.+)""") to { m -> "Неверные строки: ${m.groupValues[1]}" },
        Regex("""Warning lines: (.+) and (\d+) more""") to { m ->
            "Строки с предупреждением: ${m.groupValues[1]} и ещё ${m.groupValues[2]}"
        },
        Regex("""Warning lines: (.+)""") to { m ->
            "Строки с предупреждением: ${m.groupValues[1]}"
        },
        Regex("""\+(\d+) more""") to { m -> "ещё ${m.groupValues[1]}" },
        Regex("""1 valid entry""") to { "1 верная запись" },
        Regex("""(\d+) valid entries""") to { m ->
            val n = m.groupValues[1]
            "$n ${ruCount(n, "верная запись", "верные записи", "верных записей")}"
        },
        Regex("""(\d+) selected""") to { m ->
            val n = m.groupValues[1]
            "Выбрано: $n ${ruCount(n, "приложение", "приложения", "приложений")}"
        },
        Regex("""(\d+) configs in list""") to { m -> "В списке ${ruConfigs(m.groupValues[1])}" },
        Regex("""(\d+) configs""") to { m -> ruConfigs(m.groupValues[1]) },
        Regex("""1 config""") to { "1 конфиг" },
        Regex("""Show more apps \((\d+) more\)""") to { m -> "Показать ещё приложения (осталось ${m.groupValues[1]})" },
        Regex("""Show more countries \((\d+) more\)""") to { m -> "Показать ещё страны (осталось ${m.groupValues[1]})" },
        Regex("""Fraud score (\d+)""") to { m -> "Оценка мошенничества: ${m.groupValues[1]}" },
        Regex("""(\d+) flagged""") to { m ->
            val n = m.groupValues[1]
            "$n ${ruCount(n, "отметка", "отметки", "отметок")}"
        },
        Regex("""Port must be 1 to 65535, not (\d+) or (\d+)""") to { m ->
            "Порт должен быть от 1 до 65535, кроме ${m.groupValues[1]} и ${m.groupValues[2]}"
        },
        Regex("""Version (.+) is available""") to { m -> "Доступна версия ${m.groupValues[1]}" },
        Regex("""You have (.+)\.""") to { m -> "У вас ${m.groupValues[1]}." },
        Regex("""WayOut (.+) is on GitHub\. ?""") to { m -> "WayOut ${m.groupValues[1]} уже на GitHub. " },
        Regex("""Bundled with the app, refreshes in background\. Saved source: (.+), latest release\.""") to { m ->
            "Встроено в приложение, обновляется в фоне. Сохранённый источник: ${m.groupValues[1]}, последний релиз."
        },
        Regex("""Update failed\. Bundled data stands, refreshes in background\. Saved source: (.+), latest release\.""") to { m ->
            "Обновить не удалось. Встроенные данные на месте, обновляются в фоне. Сохранённый источник: ${m.groupValues[1]}, последний релиз."
        },
        Regex("""Update failed\. Last update (.+)\. Saved source: (.+), latest release\.""") to { m ->
            "Обновить не удалось. Последнее обновление: ${m.groupValues[1]}. Сохранённый источник: ${m.groupValues[2]}, последний релиз."
        },
        Regex("""Updated (.+)\. Saved source: (.+), latest release\. Files refresh in background\.""") to { m ->
            "Обновлено: ${m.groupValues[1]}. Сохранённый источник: ${m.groupValues[2]}, последний релиз. Файлы обновляются в фоне."
        },
        Regex("""Confirm removing (.+)""") to { m -> "Удалить «${m.groupValues[1]}»?" },
        Regex("""Remove (.+)""") to { m -> "Удалить «${m.groupValues[1]}»" },
        Regex("""(.+), selected test provider""") to { m -> "${m.groupValues[1]}, выбранный сервер теста" },
        Regex("""(.+), test provider""") to { m -> "${m.groupValues[1]}, сервер теста" },
        Regex("""(.+), selected test size""") to { m -> "${translate(m.groupValues[1], RUSSIAN)}, выбранный размер теста" },
        Regex("""(.+), test size""") to { m -> "${translate(m.groupValues[1], RUSSIAN)}, размер теста" },
        Regex(
            """This size uses up to (\d+) MB download and (\d+) MB upload, (\d+) MB in total\. It runs only when you tap Start\.""",
        ) to { m ->
            "Этот размер потратит до ${m.groupValues[1]} МБ на загрузку и " +
                "${m.groupValues[2]} МБ на отдачу, всего ${m.groupValues[3]} МБ. " +
                "Запуск только по кнопке «Старт»."
        },
        Regex("""(.+), expanded""") to { m -> "${translate(m.groupValues[1], RUSSIAN)}, развёрнуто" },
        Regex("""(.+), collapsed""") to { m -> "${translate(m.groupValues[1], RUSSIAN)}, свёрнуто" },
        Regex("""(.+), selected""") to { m -> "${translate(m.groupValues[1], RUSSIAN)}, выбрано" },
        Regex("""(.+), not selected""") to { m -> "${translate(m.groupValues[1], RUSSIAN)}, не выбрано" },
        Regex("""Download (.+), upload (.+)\.""") to { m ->
            "Загрузка ${m.groupValues[1]}, отдача ${m.groupValues[2]}."
        },
        Regex("""Done\. Download (.+), upload (.+)\.""") to { m ->
            "Готово. Загрузка ${m.groupValues[1]}, отдача ${m.groupValues[2]}."
        },
        Regex("""Download (.+)\.""") to { m -> "Загрузка ${m.groupValues[1]}." },
        Regex("""Upload (.+)\.""") to { m -> "Отдача ${m.groupValues[1]}." },
        Regex("""Speed gauge\. (.+)""") to { m -> "Спидометр. ${translate(m.groupValues[1], RUSSIAN)}" },
        Regex("""Traffic graph, last 60 seconds\. (.+)""") to { m ->
            "График трафика, последние 60 секунд. ${translate(m.groupValues[1], RUSSIAN)}"
        },
        Regex("""Downloading routing data: (.+)""") to { m -> "Скачиваю данные маршрутизации: ${m.groupValues[1]}" },
        Regex("""Exit is in ([A-Z]{2}), not ([A-Z]{2})""") to { m ->
            "Выход в стране ${countryNameIn(m.groupValues[1], RUSSIAN)}, а не ${countryNameIn(m.groupValues[2], RUSSIAN)}"
        },
        Regex("""Exit is in ([A-Z]{2}), not ([A-Z]{2}), checking next""") to { m ->
            "Выход в стране ${countryNameIn(m.groupValues[1], RUSSIAN)}, а не ${countryNameIn(m.groupValues[2], RUSSIAN)}, проверяю следующий"
        },
        Regex("""Config named ([A-Z]{2}), exit is in ([A-Z]{2})""") to { m ->
            "Конфиг назван ${countryNameIn(m.groupValues[1], RUSSIAN)}, а выход в стране ${countryNameIn(m.groupValues[2], RUSSIAN)}"
        },
        Regex("""Already added: (.+) \((\d+) configs\)""") to { m ->
            "«${m.groupValues[1]}» уже добавлено (${ruConfigs(m.groupValues[2])})"
        },
        Regex("""Already added: (.+)""") to { m -> "«${m.groupValues[1]}» уже добавлено" },
        Regex("""Config added: (.+)""") to { m -> "Конфиг добавлен: ${m.groupValues[1]}" },
        Regex("""List added: (\d+) configs""") to { m -> "Список добавлен: ${ruConfigs(m.groupValues[1])}" },
        Regex("""Subscription added: (.+) \((\d+) configs\)""") to { m ->
            "Подписка «${m.groupValues[1]}» добавлена (${ruConfigs(m.groupValues[2])})"
        },
        Regex("""Subscription updated: (.+) \((\d+) configs\)""") to { m ->
            "Подписка «${m.groupValues[1]}» обновлена (${ruConfigs(m.groupValues[2])})"
        },
        Regex("""Update failed, cache kept: (.+) \((\d+) configs\)""") to { m ->
            "Подписка «${m.groupValues[1]}» не обновилась, кэш сохранён (${ruConfigs(m.groupValues[2])})"
        },
        Regex("""Could not fetch subscription: (.+)""") to { m -> "Не удалось получить подписку: ${m.groupValues[1]}" },
        Regex("""One link failed: (.+)""") to { m -> "Одна ссылка не сработала: ${m.groupValues[1]}" },
        Regex("""Only the first (\d+) links were added""") to { m ->
            val n = m.groupValues[1]
            "Добавлены только первые $n ${ruCount(n, "ссылка", "ссылки", "ссылок")}"
        },
        Regex("""Trying a better WARP road: (.+), proof within (\d+) seconds""") to { m ->
            "Пробуем лучшую дорогу WARP: ${m.groupValues[1]}, проверка в течение ${m.groupValues[2]} секунд"
        },
        Regex("""Best WARP road: (.+)\. WARP UDP quality (good|fair|poor|unknown), (\d+) ms, (\d+)% loss\. Preferred protocol unchanged""") to { m ->
            val word = when (m.groupValues[2]) {
                "good" -> "хорошее"
                "fair" -> "среднее"
                "poor" -> "слабое"
                else -> "неизвестно"
            }
            "Лучшая дорога WARP: ${m.groupValues[1]}. Качество UDP в WARP: $word, ${m.groupValues[3]} ms, потери ${m.groupValues[4]}%. Предпочтительный протокол не изменён"
        },
        Regex("""Best WARP road: (.+)\. WARP UDP quality (good|fair|poor|unknown), (\d+) ms, (\d+)% loss""") to { m ->
            val word = when (m.groupValues[2]) {
                "good" -> "хорошее"
                "fair" -> "среднее"
                "poor" -> "слабое"
                else -> "неизвестно"
            }
            "Лучшая дорога WARP: ${m.groupValues[1]}. Качество UDP в WARP: $word, ${m.groupValues[3]} ms, потери ${m.groupValues[4]}%"
        },
        Regex("""WARP UDP quality (good|fair|poor|unknown): (.+), (\d+) ms, (\d+)% loss, jitter (\d+) ms""") to { m ->
            val word = when (m.groupValues[1]) {
                "good" -> "хорошее"
                "fair" -> "среднее"
                "poor" -> "слабое"
                else -> "неизвестно"
            }
            "Качество UDP в WARP: $word: ${m.groupValues[2]}, ${m.groupValues[3]} ms, потери ${m.groupValues[4]}%, джиттер ${m.groupValues[5]} ms"
        },
    )

    // ---------------------------------------------------------- fixed string table
    // Keyed by the English source literal the programmatic UI
    // displays. Unmapped text is user data (remarks, names,
    // labels) and shows as-is. New UI text lands in every
    // table in the same change, written naturally in each
    // language, or the completeness test fails the build.
    private val FA: Map<String, String> = mapOf(
        // Main screen
        "SEAMLESS CONNECTION" to "اتصال بی‌وقفه",
        "Connect" to "اتصال",
        "Disconnect" to "قطع اتصال",
        "Connecting" to "در حال اتصال",
        "Connecting. Tap to disconnect." to "در حال اتصال. برای قطع کردن بزنید.",
        "Connected" to "متصل شد",
        "Connected · country unknown" to "متصل · کشور نامشخص",
        "Not connected" to "متصل نیست",
        "Failed" to "نشد",
        "Failed." to "نشد.",
        "Ready" to "آماده",
        "Ready." to "آماده.",
        "Off" to "خاموش",
        "Next exit" to "خروجی بعدی",
        "Next exit. Switch to another checked exit." to "خروجی بعدی. رفتن به یک خروجی بررسی‌شدهٔ دیگر.",
        "EXIT COUNTRY" to "کشور خروجی",
        "Made with love ♥️ in Iran" to "ساخته شده با عشق ♥️ در ایران",
        "Exit country" to "کشور خروجی",
        "Exit country. Tap to choose." to "کشور خروجی. برای انتخاب بزنید.",
        "Settings" to "تنظیمات",
        "About" to "درباره",
        "Share proxy" to "اشتراک‌گذاری پروکسی",
        "Status. Tap for this session's steps." to "وضعیت. برای دیدن مراحل این اتصال بزنید.",
        "Connection status. Tap for full IP information." to "وضعیت اتصال. برای اطلاعات کامل IP بزنید.",
        "Notifications are off, so the persistent notification cannot show. Tap to allow." to
            "اعلان‌ها خاموش‌اند و اعلان ثابت نشان داده نمی‌شود. برای اجازه دادن بزنید.",
        "Notifications are off. Tap to allow the persistent notification." to
            "اعلان‌ها خاموش‌اند. برای اجازهٔ اعلان ثابت بزنید.",
        "SPEED" to "سرعت",
        "TOTAL" to "مجموع",
        "Speed" to "سرعت",
        "Total" to "مجموع",
        "Traffic. Tap for speed test." to "ترافیک. برای تست سرعت بزنید.",
        "Traffic graph, last 60 seconds" to "نمودار ترافیک، ۶۰ ثانیهٔ گذشته",
        "Pin this exit" to "سنجاق کردن این خروجی",
        "Pinned exit. Tap to unpin." to "خروجی سنجاق شده. برای برداشتن سنجاق بزنید.",
        "Save this exit" to "ذخیرهٔ این خروجی",
        "Saved exit. Tap to unsave." to "خروجی ذخیره شده. برای حذف از ذخیره‌ها بزنید.",
        "Current exit" to "خروجی فعلی",
        "Close" to "بستن",
        "Close sheet" to "بستن منو",
        "Clear" to "پاک",
        "Add" to "افزودن",
        "Remove?" to "حذف شود؟",
        "Undo" to "برگردان",
        "Later" to "بعداً",
        "First connection" to "اتصال اول",
        "The first tries can take longer. WayOut tests every way to find a way out, then downloads the config list and routing rules through the tunnel. One or two slow or failed first tries are normal." to
            "تلاش‌های اول ممکن است بیشتر طول بکشند. WayOut همهٔ راه‌ها را امتحان می‌کند تا راه خروج را پیدا کند؛ بعد فهرست کانفیگ‌ها و قوانین مسیریابی را از داخل تونل دانلود می‌کند. یک یا دو تلاش اول کند یا ناموفق، طبیعی است.",
        "Got it" to "فهمیدم",
        "Please wait a few seconds" to "لطفاً چند ثانیه صبر کنید",
        "Announcement" to "اطلاعیه",
        "Open link" to "باز کردن پیوند",
        "Download" to "دانلود",
        "Upload" to "آپلود",
        "↓ Download" to "↓ دانلود",
        "↑ Upload" to "↑ آپلود",
        "Checking..." to "در حال بررسی…",
        "Updating..." to "در حال به‌روزرسانی…",
        ", selected" to "، انتخاب‌شده",
        ", not selected" to "، انتخاب‌نشده",
        "Sharing is off.\nTurn on Share on local network in Settings, then reconnect." to
            "اشتراک‌گذاری خاموش است.\n«اشتراک‌گذاری در شبکهٔ محلی» را در تنظیمات روشن کنید و دوباره وصل شوید.",
        "No local network found.\nJoin Wi-Fi or start your hotspot." to
            "شبکهٔ محلی پیدا نشد.\nبه Wi-Fi وصل شوید یا هات‌اسپات را روشن کنید.",
        "1. Join this phone's hotspot.\n2. Scan the QR with a proxy app.\n3. Connect in that app." to
            "۱. به هات‌اسپات این گوشی وصل شوید.\n۲. کد QR را با یک برنامهٔ پروکسی اسکن کنید.\n۳. در همان برنامه وصل شوید.",
        "1. Join the same Wi-Fi as this phone.\n2. Scan the QR with a proxy app.\n3. Connect in that app." to
            "۱. به همان Wi-Fi این گوشی وصل شوید.\n۲. کد QR را با یک برنامهٔ پروکسی اسکن کنید.\n۳. در همان برنامه وصل شوید.",
        ", expanded" to "، باز شده",
        ", collapsed" to "، بسته شده",
        "Disable battery optimization" to "بهینه‌سازی باتری را خاموش کنید",
        "Android can pause WayOut with the screen off, and the local network proxy stops. Set battery use to unrestricted (no restrictions)." to
            "اندروید می‌تواند وقتی صفحه خاموش است WayOut را متوقف کند و پروکسی شبکهٔ محلی هم از کار می‌افتد. مصرف باتری را روی بدون محدودیت بگذارید.",
        "Language" to "زبان",
        "Language of the app. Applies when you save." to "زبان برنامه. با ذخیره کردن اعمال می‌شود.",
        " theme" to "، حالت ظاهر",
        "English" to "English",
        "Persian" to "پارسی",

        // Country, saved exits, subscriptions
        "WARP only" to "فقط WARP",
        "No exit config. Straight through WARP." to
            "بدون کانفیگ خروجی. مستقیم از WARP.",
        "Traffic leaves through WARP alone, with no chained exit config. WARP replaces your IP with a Cloudflare IP that represents your approximate location, so the exit country cannot be chosen. Your preferred protocol is tried first, and the others follow if it cannot carry the traffic." to
            "ترافیک فقط از WARP بیرون می‌رود و هیچ کانفیگ خروجی‌ای به آن زنجیر نمی‌شود. WARP آی‌پی شما را با یک آی‌پی Cloudflare جایگزین می‌کند که موقعیت تقریبی شما را نشان می‌دهد، بنابراین کشور خروجی قابل انتخاب نیست. پروتکل ترجیحی شما اول امتحان می‌شود و اگر نتواند ترافیک را ببرد، بقیه به ترتیب دنبالش می‌آیند.",
        "Preferred protocol" to "پروتکل ترجیحی",
        "MASQUE h2" to "MASQUE h2",
        "MASQUE h3" to "MASQUE h3",
        "WireGuard" to "WireGuard",
        "Show WARP only options" to "نمایش گزینه‌های فقط WARP",
        "Hide WARP only options" to "پنهان کردن گزینه‌های فقط WARP",
        "Gaming" to "بازی",
        "Traffic goes through WARP alone. Background refreshes wait. The road is measured with UDP, and a better protocol is tried automatically only when it measures poor." to
            "ترافیک فقط از WARP می‌رود. به‌روزرسانی‌های پس‌زمینه صبر می‌کنند. مسیر با UDP سنجیده می‌شود و پروتکل بهتر فقط وقتی خودکار امتحان می‌شود که مسیر ضعیف سنجیده شود.",
        "Gaming mode" to "حالت بازی",
        "WARP UDP quality not measured yet" to "کیفیت UDP در WARP هنوز سنجیده نشده است",
        "Speed test waits until gaming ends" to "تست سرعت تا پایان بازی صبر می‌کند",
        "Cleanness waits until gaming ends" to "بررسی تمیزی تا پایان بازی صبر می‌کند",
        "Gaming mode on" to "حالت بازی روشن شد",
        "Gaming mode off" to "حالت بازی خاموش شد",
        "WARP road measures poor, trying a better road" to "مسیر WARP ضعیف سنجیده شد، در حال امتحان مسیر بهتر",
        "Trying a better WARP road" to "در حال امتحان مسیر بهتر WARP",
        "No better WARP road found, staying on WARP" to
            "مسیر بهتری برای WARP پیدا نشد، روی WARP می‌ماند",
        "Automatic WARP search failed, staying on WARP" to
            "جست‌وجوی خودکار WARP نشد، روی WARP می‌ماند",
        "Ping" to "پینگ",
        "Ping. Tap to measure." to "پینگ. برای سنجش بزنید.",
        "Measuring…" to "در حال سنجش…",
        "No reply" to "جواب نداد",
        "Done" to "تمام شد",
        "Already on WARP, staying" to "از قبل روی WARP است، همین‌جا می‌ماند",
        "Switching to WARP" to "در حال رفتن به WARP",
        "WARP connected" to "WARP وصل شد",
        "WARP exit proven" to "خروجی WARP ثابت شد",
        "No list, staying on WARP" to "فهرستی نیست، روی WARP می‌ماند",
        "Switch failed, staying on WARP" to "جابه‌جایی نشد، روی WARP می‌ماند",
        "No answering config, staying on WARP" to "کانفیگی جواب نداد، روی WARP می‌ماند",
        "WARP only, no next exit" to "فقط WARP است، خروجی بعدی ندارد",
        "Local network proxy credentials not usable, sharing refused" to
            "نام کاربری و رمز پروکسی شبکهٔ محلی قابل استفاده نیست، اشتراک‌گذاری انجام نشد",
        "🌐 Automatic" to "🌐 خودکار",
        "Automatic" to "خودکار",
        "Automatic · checked first" to "خودکار · اول بررسی می‌شود",
        "Any country. Random order, first that answers serves." to
            "هر کشوری. ترتیب تصادفی است و اولین کانفیگی که جواب بدهد وصل می‌شود.",
        "Exits are tried in random order. The first that answers serves." to
            "خروجی‌ها به ترتیب تصادفی امتحان می‌شوند و اولین خروجی‌ای که جواب بدهد وصل می‌شود.",
        "⭐ Saved exits" to "⭐ خروجی‌های ذخیره‌شده",
        "Saved exits" to "خروجی‌های ذخیره‌شده",
        "Starred exits only, checked first" to "فقط خروجی‌های ستاره‌دار، اول بررسی می‌شوند",
        "Show saved exits" to "نمایش خروجی‌های ذخیره‌شده",
        "Hide saved exits" to "پنهان کردن خروجی‌های ذخیره‌شده",
        "No saved exits yet. Tap the star on a connected exit to save it." to
            "هنوز خروجی ذخیره‌شده‌ای ندارید. وقتی وصل شدید، ستارهٔ خروجی را بزنید تا ذخیره شود.",
        "Use this saved exit" to "استفاده از این خروجی ذخیره‌شده",
        "Remove from saved exits" to "حذف از خروجی‌های ذخیره‌شده",
        "Removed saved exit. Undo" to "خروجی ذخیره‌شده حذف شد. برگردان",
        "Undo removing saved exit" to "برگرداندن خروجی حذف‌شده",
        "📚 Subscriptions" to "📚 اشتراک‌ها",
        "Subscriptions" to "اشتراک‌ها",
        "Your links and single configs, checked first" to "لینک‌ها و کانفیگ‌های خودتان، اول بررسی می‌شوند",
        "Show subscriptions" to "نمایش اشتراک‌ها",
        "Hide subscriptions" to "پنهان کردن اشتراک‌ها",
        "Nothing here yet. Tap + to add a subscription link, a list of configs, or a single config." to
            "هنوز چیزی اینجا نیست. + را بزنید و لینک اشتراک، فهرستی از کانفیگ‌ها یا یک کانفیگ اضافه کنید.",
        "Use this subscription" to "استفاده از این اشتراک",
        "Update subscription" to "به‌روزرسانی اشتراک",
        "Auto update every 12 hours" to "به‌روزرسانی خودکار هر ۱۲ ساعت",
        "Refresh" to "به‌روزرسانی",
        "Auto update" to "به‌روزرسانی خودکار",
        "Remove" to "حذف",
        "On" to "روشن",
        ", on" to "، روشن",
        ", off" to "، خاموش",
        "Auto update could not be saved" to "تنظیم به‌روزرسانی خودکار ذخیره نشد",
        "Update failed, cache kept" to "به‌روزرسانی نشد، نسخه ذخیره‌شده ماند",
        "That subscription has no link to update" to "این اشتراک لینکی برای به‌روزرسانی ندارد",
        "Use this config" to "استفاده از این کانفیگ",
        "Show configs" to "نمایش کانفیگ‌ها",
        "Hide configs" to "پنهان کردن کانفیگ‌ها",
        "Use whole subscription" to "استفاده از همهٔ این اشتراک",
        "Use only this config" to "استفاده فقط از همین کانفیگ",
        "Link kept. Auto update every 12 hours when on. Tap a config to use only that config." to
            "لینک نگه داشته شده است. اگر به‌روزرسانی خودکار روشن باشد، هر ۱۲ ساعت به‌روز می‌شود. روی یک کانفیگ بزنید تا فقط همان استفاده شود.",
        "Pasted list. No link to update. Tap a config to use only that config." to
            "فهرست چسبانده‌شده است و لینکی برای به‌روزرسانی ندارد. روی یک کانفیگ بزنید تا فقط همان استفاده شود.",
        "No configs in this subscription." to "در این اشتراک کانفیگی نیست.",
        "Show more configs" to "کانفیگ‌های بیشتر",
        "Removed subscription" to "اشتراک حذف شد",
        "Removed config" to "کانفیگ حذف شد",
        "Add subscription" to "افزودن اشتراک",
        "Add subscription or config" to "افزودن اشتراک یا کانفیگ",
        "Subscription link or config link" to "لینک اشتراک یا لینک کانفیگ",
        "Paste or scan a subscription link, a list of configs, or a single config." to
            "لینک اشتراک، فهرستی از کانفیگ‌ها یا یک کانفیگ را بچسبانید یا اسکن کنید.",
        "Paste" to "چسباندن",
        "Scan" to "اسکن",
        "Paste or scan a link first." to "اول یک لینک بچسبانید یا اسکن کنید.",
        "Clipboard is empty." to "کلیپ‌بورد خالی است.",
        "That link could not be added." to "این لینک اضافه نشد.",
        "Show more countries" to "نمایش کشورهای بیشتر",
        "Country" to "کشور",
        "Pasted list" to "فهرست چسبانده‌شده",
        "Subscription" to "اشتراک",
        "Config" to "کانفیگ",
        "Nothing was added" to "چیزی اضافه نشد",
        "Paste a config or subscription link first" to "اول لینک کانفیگ یا اشتراک را بچسبانید",
        "That config link is not readable" to "این لینک کانفیگ خوانا نیست",
        "That link returned no supported configs" to "از این لینک کانفیگ پشتیبانی‌شده‌ای درنیامد",
        "That paste is too large" to "این متن چسبانده‌شده خیلی بزرگ است",
        "Too many configs stored, remove a subscription first" to
            "کانفیگ ذخیره‌شده زیاد شده است؛ اول یک اشتراک را حذف کنید",
        "Too many subscriptions and configs stored" to "اشتراک و کانفیگ ذخیره‌شده زیاد شده است",
        "Config could not be saved, storage write failed" to "کانفیگ ذخیره نشد؛ نوشتن در حافظه نشد",
        "List could not be saved, storage write failed" to "فهرست ذخیره نشد؛ نوشتن در حافظه نشد",
        "Subscription could not be saved, storage write failed" to "اشتراک ذخیره نشد؛ نوشتن در حافظه نشد",
        "Subscription removed while updating" to "اشتراک وسط به‌روزرسانی حذف شد",
        "No supported config found. Paste a vless, vmess, trojan, ss or hy2 link, " to
            "کانفیگ پشتیبانی‌شده‌ای پیدا نشد. لینک vless یا vmess یا trojan یا ss یا hy2 بچسبانید، ",

        // Settings
        "Discard changes and close" to "صرف‌نظر از تغییرات و بستن",
        "Save settings" to "ذخیرهٔ تنظیمات",
        "Back to settings" to "برگشت به تنظیمات",
        "Connection mode" to "حالت اتصال",
        "VPN covers the whole phone. Proxy only serves the SOCKS proxy, no VPN. Both can share the SOCKS proxy on your local network while connected, set below. Applies on the next connection." to
            "VPN همهٔ گوشی را پوشش می‌دهد. در حالت «فقط پروکسی» فقط پروکسی SOCKS کار می‌کند و VPNی در کار نیست. در هر دو حالت، وقتی وصل هستید می‌توانید پروکسی SOCKS را در شبکهٔ محلی به اشتراک بگذارید؛ تنظیمش پایین‌تر است. از اتصال بعدی اعمال می‌شود.",
        "VPN" to "VPN",
        "Proxy only" to "فقط پروکسی",
        "Kill switch" to "قطع‌کنندهٔ اضطراری",
        "Blocks other apps' traffic while WayOut searches or has failed, until you retry or disconnect. Apps split tunneling leaves out stay direct. Bypass LAN is off while this is on. Captive portal sign-in is blocked too. VPN mode only." to
            "وقتی WayOut در حال جستجوست یا وصل نشده، ترافیک بقیهٔ برنامه‌ها را نگه می‌دارد تا دوباره تلاش کنید یا قطع کنید. برنامه‌هایی که «پروکسی به تفکیک برنامه» بیرون می‌گذارد مستقیم می‌مانند. وقتی این روشن است، «شبکهٔ محلی مستقیم» خاموش می‌شود. ورود به صفحهٔ ورود شبکه هم بسته می‌شود. فقط در حالت VPN.",
        "Always-on VPN" to "VPN همیشه روشن",
        "Android keeps WayOut connected and restarts it after reboot. Turn on Always-on VPN and Block connections without VPN for WayOut in Android VPN settings." to
            "اندروید WayOut را وصل نگه می‌دارد و بعد از راه‌اندازی دوباره هم وصلش می‌کند. در تنظیمات VPN اندروید، «VPN همیشه روشن» و «مسدود کردن اتصال‌ها بدون VPN» را برای WayOut روشن کنید.",
        "Android keeps WayOut connected and will restart it. Turn off Always-on VPN for WayOut in Android VPN settings to disconnect." to
            "اندروید WayOut را وصل نگه می‌دارد و دوباره وصلش می‌کند. برای قطع کردن، در تنظیمات VPN اندروید «VPN همیشه روشن» را برای WayOut خاموش کنید.",
        "VPN settings" to "تنظیمات VPN",
        "Traffic blocked" to "ترافیک نگه داشته شده",
        "Retry" to "تلاش دوباره",
        "Appearance" to "پوسته",
        "Dark is the deep navy Obsidian. Light is the pearl Daylight. Pure black turns dark into true black, cards outlined in hairline. Under them, pick a color theme: the current look stays the default, seven accents and Material You recolor every element." to
            "حالت تیره همان سرمه‌ای عمیق Obsidian است و حالت روشن، Daylight مرواریدی. «مشکی مطلق» حالت تیره را مشکی واقعی می‌کند و دور کارت‌ها خط باریکی می‌کشد. پایین آن‌ها تم رنگی را انتخاب کنید: ظاهر فعلی پیش‌فرض می‌ماند و هفت رنگ و Material You همهٔ بخش‌ها را رنگ می‌کنند.",
        "System" to "سیستمی",
        "Light" to "روشن",
        "Dark" to "تیره",
        "Pure black" to "مشکی مطلق",
        "Color theme" to "تم رنگی",
        " color theme" to "، تم رنگی",
        "Default" to "پیش‌فرض",
        "Ocean teal" to "فیروزه‌ای اقیانوسی",
        "Violet nebula" to "بنفش سحابی",
        "Sunset copper" to "مسی غروب",
        "Forest emerald" to "زمردی جنگل",
        "Rose quartz" to "صورتی کوارتز",
        "Arctic blue" to "آبی قطبی",
        "Amber gold" to "طلایی کهربایی",
        "Local network proxy" to "پروکسی شبکهٔ محلی",
        "Other devices on this network, or on your hotspot, can use WayOut as their SOCKS proxy while connected. Tap the share button at the top for the QR. Applies on the next connection." to
            "دستگاه‌های دیگر این شبکه، یا آن‌هایی که به هات‌اسپات شما وصل‌اند، وقتی وصل هستید می‌توانند از WayOut به‌عنوان پروکسی SOCKS استفاده کنند. برای QR دکمهٔ اشتراک‌گذاری بالای صفحه را بزنید. از اتصال بعدی اعمال می‌شود.",
        "Share on local network" to "اشتراک‌گذاری در شبکهٔ محلی",
        "Require username and password" to "نام کاربری و رمز دلخواه",
        "Username" to "نام کاربری",
        "Password" to "رمز عبور",
        "Port" to "پورت",
        "Routing" to "مسیریابی",
        "Bypass LAN" to "شبکهٔ محلی مستقیم",
        "Local network goes direct. Applies on the next connection." to
            "شبکهٔ محلی مستقیم می‌رود. از اتصال بعدی اعمال می‌شود.",
        "ROUTING DATA" to "داده‌های مسیریابی",
        "Update routing data" to "به‌روزرسانی داده‌های مسیریابی",
        "Save settings first, then update routing data." to
            "اول تنظیمات را ذخیره کنید، بعد داده‌های مسیریابی را به‌روز کنید.",
        "Iran (FDeghy)" to "ایران (FDeghy)",
        "Russia (Loyalsoldier)" to "روسیه (Loyalsoldier)",
        "Iran and Russia send local sites direct. Applies on the next connection." to
            "ایران و روسیه سایت‌های داخلی را مستقیم می‌فرستند. از اتصال بعدی اعمال می‌شود.",
        "Manual bypass" to "دور زدن دستی",
        "One per line: an IP, a CIDR range, a domain or an SNI name. Prefixes:" to "هر خط یکی: IP، بازهٔ CIDR، دامنه یا نام SNI. پیشوندها:",
        "A pasted URL or host:port is read as its host, and *.example.com covers subdomains. For an international domain, use its punycode form (xn--...). Blank lines, # comments and duplicates are fine." to
            "اگر URL یا host:port بچسبانید، فقط هاستش خوانده می‌شود و *.example.com زیردامنه‌ها را هم می‌گیرد. برای دامنهٔ بین‌المللی، شکل punycode آن را بنویسید (xn--...). خط خالی، کامنت با # و تکراری‌ها اشکالی ندارند.",
        "These go direct, outside the tunnel, including any private or reserved address you add. Applies on the next connection or exit switch. Guests on your local network never use this list, and apps split tunneling leaves out already go direct. The kill switch still blocks traffic while WayOut searches or has failed." to
            "این‌ها مستقیم و بیرون از تونل می‌روند، حتی نشانی خصوصی یا رزروشده‌ای که خودتان اضافه کنید. از اتصال بعدی یا تعویض بعدی خروجی اعمال می‌شود. مهمان‌های شبکهٔ محلی هیچ‌وقت از این فهرست استفاده نمی‌کنند و برنامه‌هایی که «پروکسی به تفکیک برنامه» بیرون می‌گذارد از قبل مستقیم‌اند. وقتی WayOut در حال جستجوست یا وصل نشده، قطع‌کنندهٔ اضطراری باز هم ترافیک را نگه می‌دارد.",
        "No manual bypass entries" to "موردی برای دور زدن دستی نیست",
        "Fix the invalid manual bypass lines first." to "اول خط‌های نامعتبر دور زدن دستی را درست کنید.",
        "Your entries stay on this phone and are not written to the shared log." to
            "موردهایی که نوشته‌اید روی همین گوشی می‌مانند و در گزارش اشتراکی نوشته نمی‌شوند.",
        "Location" to "موقعیت",
        "Open Developer options" to "باز کردن گزینه‌های توسعه‌دهنده",
        "A VPN changes where your connection appears to come from. GPS spoofing can also move this phone's GPS location while you are connected." to "VPN جایی را که اتصال شما از آن دیده می‌شود عوض می‌کند. جعل GPS هم می‌تواند وقتی وصل هستید موقعیت GPS گوشی را جابه‌جا کند.",
        "While connected, WayOut can report a GPS location in your exit country, or a point you pick. It works only while connected: disconnecting restores your real location. WayOut never reads your real GPS position." to "وقتی وصل هستید، WayOut می‌تواند موقعیت GPS را در کشور خروجی شما یا نقطه‌ای که خودتان انتخاب می‌کنید نشان دهد. فقط هنگام اتصال کار می‌کند: با قطع اتصال، موقعیت واقعی شما برمی‌گردد. WayOut هیچ‌وقت موقعیت واقعی GPS شما را نمی‌خواند.",
        "GPS spoofing" to "جعل GPS",
        "Spoofed location" to "موقعیت جعلی",
        "Follow exit country" to "پیروی از کشور خروجی",
        "Picked point" to "نقطهٔ انتخابی",
        "Latitude -90 to 90, longitude -180 to 180. A country preset fills the capital city point." to "عرض جغرافیایی از ‎-90‎ تا ‎90‎ و طول جغرافیایی از ‎-180‎ تا ‎180‎. پیش‌تنظیم کشور، نقطهٔ پایتخت را پر می‌کند.",
        "Latitude" to "عرض جغرافیایی",
        "Longitude" to "طول جغرافیایی",
        "Latitude must be a number from -90 to 90." to "عرض جغرافیایی باید عددی بین ‎-90‎ تا ‎90‎ باشد.",
        "Longitude must be a number from -180 to 180." to "طول جغرافیایی باید عددی بین ‎-180‎ تا ‎180‎ باشد.",
        "Choose a country preset" to "انتخاب پیش‌تنظیم کشور",
        "Use current exit country" to "استفاده از کشور خروجی فعلی",
        "Search countries" to "جستجوی کشورها",
        "A preset fills the capital city point of that country. You can edit the numbers after picking." to "پیش‌تنظیم، نقطهٔ پایتخت آن کشور را پر می‌کند. بعد از انتخاب می‌توانید عددها را ویرایش کنید.",
        "Now: GPS spoofing is off." to "اکنون: جعل GPS خاموش است.",
        "Now: spoofing to your picked point." to "اکنون: موقعیت نقطهٔ انتخابی شما جعل می‌شود.",
        "Now: spoofing follows the exit country:" to "اکنون: جعل از کشور خروجی پیروی می‌کند:",
        "Now: on, but WayOut is not the mock location app. Pick WayOut in Developer options." to "اکنون: روشن است، ولی WayOut برنامهٔ موقعیت ساختگی نیست. در گزینه‌های توسعه‌دهنده WayOut را انتخاب کنید.",
        "Now: on, waiting for a connection." to "اکنون: روشن است و منتظر اتصال است.",
        "Now: on, but the picked point is not valid." to "اکنون: روشن است، ولی نقطهٔ انتخابی معتبر نیست.",
        "Now: on, waiting for the exit country to be proven." to "اکنون: روشن است و منتظر اثبات کشور خروجی است.",
        "Now: on, but no point is known for the proven exit country." to "اکنون: روشن است، ولی برای کشور خروجی اثبات‌شده نقطه‌ای شناخته‌شده نیست.",
        "Now: the mock location role was taken away. Pick WayOut again in Developer options." to "اکنون: نقش موقعیت ساختگی گرفته شده است. در گزینه‌های توسعه‌دهنده دوباره WayOut را انتخاب کنید.",
        "Now: GPS spoofing failed on this phone. Your real location stands." to "اکنون: جعل GPS روی این گوشی انجام نشد. موقعیت واقعی شما سر جایش است.",
        "Now: on, applying." to "اکنون: روشن است و در حال اعمال است.",
        "Unsaved change: the tick applies it at once while connected. Closing without saving keeps the state above." to "تغییر ذخیره‌نشده: تیک آن را هنگام اتصال همان لحظه اعمال می‌کند. بستن بدون ذخیره، وضعیت بالا را نگه می‌دارد.",
        "Setup" to "راه‌اندازی",
        "Android needs Developer options on and WayOut picked as the mock location app there. On Xiaomi: Settings, Additional settings, Developer options. The picker can sit under Debugging or near the bottom, under Location." to "اندروید به روشن بودن گزینه‌های توسعه‌دهنده و انتخاب WayOut به‌عنوان برنامهٔ موقعیت ساختگی در همان‌جا نیاز دارد. در شیائومی: تنظیمات، تنظیمات بیشتر، گزینه‌های توسعه‌دهنده. انتخابگر ممکن است زیر «اشکال‌زدایی» یا نزدیک پایین صفحه، زیر «موقعیت» باشد.",
        "WayOut is the mock location app. Setup is done." to "WayOut برنامهٔ موقعیت ساختگی است. راه‌اندازی تمام شد.",
        "Developer options are on. Pick WayOut as the mock location app." to "گزینه‌های توسعه‌دهنده روشن است. WayOut را به‌عنوان برنامهٔ موقعیت ساختگی انتخاب کنید.",
        "Developer options are off. Open About phone and tap Build number 7 times." to "گزینه‌های توسعه‌دهنده خاموش است. «دربارهٔ گوشی» را باز کنید و ۷ بار روی شمارهٔ ساخت بزنید.",
        "Open About phone" to "باز کردن دربارهٔ گوشی",
        "Limits: every spoofed fix is marked as mock, and some apps refuse mock locations. That cannot be bypassed. Wi-Fi and mobile scanning can still place this phone: turn scanning off in system Location settings for the closest match. Some apps cache the last position." to "محدودیت‌ها: هر موقعیت جعلی به‌عنوان ساختگی علامت می‌خورد و بعضی برنامه‌ها موقعیت ساختگی را قبول نمی‌کنند. این را نمی‌شود دور زد. اسکن Wi-Fi و شبکهٔ همراه هنوز می‌تواند جای گوشی را نشان دهد: برای نزدیک‌ترین نتیجه، اسکن را در تنظیمات موقعیت سیستم خاموش کنید. بعضی برنامه‌ها آخرین موقعیت را نگه می‌دارند.",
        "GPS spoofing saved, applies while connected" to "جعل GPS ذخیره شد و هنگام اتصال اعمال می‌شود",
        "GPS spoofing turned off, real location restored" to "جعل GPS خاموش شد و موقعیت واقعی برگشت",
        "While connected, WayOut can report a GPS location in your exit country. It works only while connected: disconnecting restores your real location. WayOut never reads your real GPS position." to "هنگام اتصال، WayOut می‌تواند موقعیت GPS را در کشور خروجی شما نشان دهد. فقط هنگام اتصال کار می‌کند: با قطع اتصال، موقعیت واقعی شما برمی‌گردد. WayOut هرگز موقعیت واقعی GPS شما را نمی‌خواند.",
        "Now: location is off in system settings." to "اکنون: موقعیت در تنظیمات سیستم خاموش است.",
        "Now: GPS spoofing stands down in proxy or split tunneling mode." to "اکنون: جعل GPS در حالت پروکسی یا تونل‌بندی جداگانه کنار می‌ایستد.",
        "Limits: every spoofed fix is marked as mock, and some apps refuse mock locations. Wi-Fi and mobile scanning and fused location can still place this phone. Force-stopping WayOut can leave the mock standing until the next open restores it; in an emergency, turn location off in system settings." to "محدودیت‌ها: هر موقعیت جعلی به‌عنوان ساختگی علامت می‌خورد و بعضی برنامه‌ها موقعیت ساختگی را نمی‌پذیرند. اسکن Wi-Fi و شبکهٔ موبایل و موقعیت ترکیبی هنوز می‌توانند جای گوشی را نشان دهند. توقف اجباری WayOut ممکن است موقعیت ساختگی را تا باز کردن بعدی نگه دارد؛ در وضعیت اضطراری، موقعیت را در تنظیمات سیستم خاموش کنید.",
        "No connections match this filter" to "هیچ اتصالی با این فیلتر نمی‌خواند",
        "A VPN changes where your connection appears to come from. GPS spoofing can also move this phone's GPS location to your exit country while you are connected. Android needs WayOut picked as the mock location app in Developer options." to "VPN جایی را که اتصال شما از آن دیده می‌شود عوض می‌کند. جعل GPS هم می‌تواند وقتی وصل هستید موقعیت GPS گوشی را به کشور خروجی شما ببرد. اندروید نیاز دارد WayOut در گزینه‌های توسعه‌دهنده به‌عنوان برنامهٔ موقعیت ساختگی انتخاب شود.",
        "Open mock location app selection" to "باز کردن انتخاب برنامهٔ موقعیت ساختگی",
        "Developer options are not available on this phone." to
            "گزینه‌های توسعه‌دهنده روی این گوشی در دسترس نیست.",
        "Split tunneling" to "پروکسی به تفکیک برنامه",
        "Bypass mode" to "حالت دور زدن",
        "Only selected apps use WayOut. Others use your network directly." to
            "فقط برنامه‌های انتخاب‌شده از WayOut استفاده می‌کنند و بقیه مستقیم با شبکهٔ خودتان می‌روند.",
        "Selected apps skip WayOut and use your network directly." to
            "برنامه‌های انتخاب‌شده از WayOut رد نمی‌شوند و مستقیم با شبکهٔ خودتان می‌روند.",
        "Apps" to "برنامه‌ها",
        "No apps selected" to "برنامه‌ای انتخاب نشده",
        "Search apps" to "جستجوی برنامه‌ها",
        "Loading apps" to "در حال آوردن برنامه‌ها",
        "No apps match" to "برنامه‌ای پیدا نشد",
        "Show more apps" to "نمایش برنامه‌های بیشتر",
        "Share log" to "اشتراک‌گذاری گزارش",
        "Share log. Addresses and destinations redacted." to
            "اشتراک‌گذاری گزارش. نشانی‌ها و مقصدها پنهان شده‌اند.",
        "IPs, destinations and network name are redacted. It still holds config names, countries, timing and error text." to
            "IPها، مقصدها و اسم شبکه پنهان شده‌اند. اسم کانفیگ‌ها، کشورها، زمان‌بندی و متن خطاها هنوز در گزارش هست.",
        "Unsaved settings will be discarded. Tap Share log again to continue." to
            "تغییرات ذخیره‌نشده از بین می‌روند. برای ادامه دوباره «اشتراک‌گذاری گزارش» را بزنید.",

        // About and updates
        "ABOUT WAYOUT" to "دربارهٔ WayOut",
        "PROJECT AND UPDATES" to "پروژه و به‌روزرسانی‌ها",
        "PROVENANCE" to "منشأ و اصالت",
        "Upstream" to "پروژهٔ اصلی",
        "WayOut, AGPL-3.0-only, source on GitHub" to "WayOut، مجوز AGPL-3.0-only، سورس در GitHub",
        "Signing identity" to "هویت امضا",
        "Official WayOut signing key" to "کلید امضای رسمی WayOut",
        "Different signing identity" to "هویت امضای متفاوت",
        "Build" to "بیلد",
        "Flag artwork" to "طرح پرچم‌ها",
        "yammadev/flag-icons, MIT license" to "yammadev/flag-icons، مجوز MIT",
        "WayOut chains your configs through an Aether WARP MASQUE entry, so traffic reaches the exit config through the tunnel and never beside it. Pick a country, a saved exit, your own subscription, or let Automatic choose. The first config that answers and proves its exit serves, spares stay ready, and a stalled exit is switched without dropping the tunnel." to
            "WayOut کانفیگ‌های شما را از ورودی Aether WARP MASQUE زنجیر می‌کند تا ترافیک از داخل تونل به کانفیگ خروجی برسد، نه از کنار آن. یک کشور انتخاب کنید، یا خروجی ذخیره‌شده، یا اشتراک خودتان؛ یا بگذارید حالت خودکار انتخاب کند. اولین کانفیگی که جواب بدهد و خروجی‌اش ثابت شود وصل می‌شود، خروجی‌های یدک آماده می‌مانند و اگر خروجی‌ای گیر کند، بدون قطع شدن تونل عوض می‌شود.",
        "GitHub" to "GitHub",
        "Source code, issues and the project page" to "کد منبع، گزارش اشکال و صفحهٔ پروژه",
        "Releases" to "نسخه‌ها",
        "Download the latest APKs" to "دانلود آخرین APKها",
        "Telegram channel" to "کانال تلگرام",
        "Discuss the app, report issues, request features" to
            "گفتگو دربارهٔ برنامه، گزارش اشکال و درخواست قابلیت تازه",
        "Support Me" to "از من حمایت کنید",
        "Support" to "حمایت می‌کنم",
        "Not now" to "الان نه",
        "WayOut needs your love" to "WayOut به محبت شما نیاز دارد",
        "WayOut is free and independent, made by one developer. Keeping it alive takes a lot of time and effort. If it helped you, please consider a donation." to
            "WayOut رایگان و مستقل است و یک توسعه‌دهنده آن را می‌سازد. زنده نگه داشتنش وقت و تلاش زیادی می‌خواهد. اگر به کارتان آمده، لطفاً کمک مالی را در نظر بگیرید.",
        "Donation addresses are coming soon." to
            "نشانی‌های کمک مالی به‌زودی اینجا می‌آیند.",
        "Copy address" to "کپی نشانی",
        "Address copied" to "نشانی کپی شد",
        "Check the network before sending. Crypto sent on the wrong network can be lost for good." to
            "پیش از ارسال، شبکه را بررسی کنید. رمزارزی که روی شبکهٔ اشتباه فرستاده شود ممکن است برای همیشه از دست برود.",
        "Check for updates" to "بررسی به‌روزرسانی",
        "Check GitHub for a newer version" to "بررسی نسخهٔ تازه‌تر در GitHub",
        "Check now" to "همین حالا بررسی کن",
        "Automatic update check" to "بررسی خودکار به‌روزرسانی",
        "Check on launch for a newer version" to "هنگام باز شدن برنامه، نسخهٔ تازه‌تر بررسی شود",
        "Off. GitHub could not be reached." to "خاموش است. به GitHub نرسیدیم.",
        "Update checks talk only to GitHub. While connected they ride the tunnel, never beside it." to
            "بررسی به‌روزرسانی فقط با GitHub حرف می‌زند. وقتی وصل هستید از داخل تونل می‌رود، نه از کنار آن.",
        "Update available" to "به‌روزرسانی آمده است",
        "You have the latest version" to "آخرین نسخه را دارید",
        "Open release" to "باز کردن صفحهٔ نسخه",
        "Update check failed." to "بررسی به‌روزرسانی نشد.",
        "GitHub could not be reached." to "به GitHub نرسیدیم.",
        "Connect first, then check again." to "اول وصل شوید، بعد دوباره بررسی کنید.",
        "No tunnel running for the update" to "برای به‌روزرسانی تونلی در کار نیست",
        "Tunnel not ready, try again in a moment" to "تونل هنوز آماده نیست؛ کمی بعد دوباره امتحان کنید",

        // Share proxy panel
        "Sharing is off.\n" to "اشتراک‌گذاری خاموش است.\n",
        "Turn on Share on local network in Settings, then reconnect." to
            "«اشتراک‌گذاری در شبکهٔ محلی» را در تنظیمات روشن کنید و دوباره وصل شوید.",
        "WayOut is not connected. Connect first, then scan." to
            "WayOut وصل نیست. اول وصل شوید، بعد اسکن کنید.",
        "WayOut is connecting. Wait for Connected, then scan." to
            "WayOut در حال وصل شدن است. صبر کنید تا وصل شود، بعد اسکن کنید.",
        "WayOut is connected." to "WayOut وصل است.",
        "WayOut is not connected. Connect first." to
            "WayOut وصل نیست. اول وصل شوید.",
        "WayOut is connecting." to "WayOut در حال وصل شدن است.",
        "No local network found.\n" to "شبکهٔ محلی پیدا نشد.\n",
        "Join Wi-Fi or start your hotspot." to
            "به Wi-Fi وصل شوید یا هات‌اسپات را روشن کنید.",
        "1. Join the same Wi-Fi as this phone.\n" to "۱. به همان Wi-Fi این گوشی وصل شوید.\n",
        "1. Join this phone's hotspot.\n" to "۱. به هات‌اسپات این گوشی وصل شوید.\n",
        "2. Scan the QR with a proxy app.\n" to "۲. کد QR را با یک برنامهٔ پروکسی اسکن کنید.\n",
        "3. Connect in that app." to "۳. در همان برنامه وصل شوید.",
        "Hotspot gateway " to "دروازهٔ هات‌اسپات ",
        "Making QR code" to "در حال ساختن کد QR",
        "QR code could not be made. Use the address below." to
            "کد QR ساخته نشد. از نشانی پایین استفاده کنید.",
        "QR code for the local network proxy" to "کد QR پروکسی شبکهٔ محلی",
        "Scan QR code" to "اسکن کد QR",
        "Scan QR code. Point the camera at the code." to "اسکن کد QR. دوربین را رو به کد بگیرید.",
        "Ready to scan." to "آمادهٔ اسکن.",
        "Camera permission is needed to scan." to "برای اسکن، اجازهٔ دوربین لازم است.",
        "Camera could not start." to "دوربین راه نیفتاد.",

        // Speed test
        "Speed Test" to "تست سرعت",
        "Connections" to "اتصال‌ها",
        "Active" to "فعال",
        "Closed" to "بسته‌شده",
        "All" to "همه",
        "Just now" to "همین حالا",
        "No connections" to "اتصالی نیست",
        "Connections stay in memory only." to "اتصال‌ها فقط در حافظه می‌مانند.",
        "Totals count traffic since connect. Connections stay in memory only." to
            "مجموع‌ها ترافیک از زمان اتصال را حساب می‌کنند. اتصال‌ها فقط در حافظه می‌مانند.",
        "Unknown app" to "برنامهٔ ناشناس",
        "Sent" to "ارسال‌شده",
        "Received" to "دریافت‌شده",
        "Light test" to "تست سبک",
        "Light test uses up to 12 MB download and 6 MB upload, 18 MB in total." to
            "تست سبک حداکثر 12 MB دانلود و 6 MB آپلود مصرف می‌کند، در مجموع 18 MB.",
        "Start speed test" to "شروع تست سرعت",
        "Stop speed test" to "توقف تست سرعت",
        "Run speed test again" to "دوباره تست سرعت بگیر",
        "▶  Start Test" to "▶  شروع تست",
        "▶  Test Again" to "▶  تست دوباره",
        "■  Stop" to "■  توقف",
        "Exit Node" to "گره خروجی",
        "Route" to "مسیر",
        "Chained via Aether" to "زنجیرشده از طریق Aether",
        "Test Server" to "سرور تست",
        "Delay" to "تأخیر",
        "Jitter" to "جیتر",
        "Measuring delay." to "در حال سنجش تأخیر.",
        "Speed test failed. Check the connection and try again." to
            "تست سرعت نشد. اتصال را بررسی کنید و دوباره امتحان کنید.",
        "Test server refused the test." to "سرور تست، تست را قبول نکرد.",
        "Connect first. The test runs through the chained exit." to
            "اول وصل شوید. تست از خروجی زنجیرشده انجام می‌شود.",
        "Speed gauge. Ready." to "نشانگر سرعت. آماده.",
        "Special thanks to Apple, Cloudflare and Speedtest by Ookla." to
            "با تشکر از Apple و Cloudflare و Speedtest از Ookla.",
        "Speed test servers are provided by public third parties. Special thanks to Apple, Cloudflare and Speedtest by Ookla." to
            "سرورهای تست سرعت را طرف‌های سوم عمومی می‌دهند. با تشکر از Apple و Cloudflare و Speedtest از Ookla.",

        // Cleanness and IP information
        "IP information" to "اطلاعات IP",
        "IP ADDRESS" to "نشانی IP",
        "SAFETY SCORE" to "امتیاز سلامت",
        "Low risk" to "ریسک پایین",
        "Medium risk" to "ریسک متوسط",
        "High risk" to "ریسک بالا",
        "Very high risk" to "ریسک خیلی بالا",
        "LOW" to "پایین",
        "MEDIUM" to "متوسط",
        "HIGH" to "بالا",
        "VERY_HIGH" to "خیلی بالا",
        "Not scored yet" to "هنوز امتیازی نگرفته",
        "Checking this exit through the connection." to "این خروجی از داخل اتصال بررسی می‌شود.",
        "Connect first. The exit's IP information appears here." to
            "اول وصل شوید. اطلاعات IP خروجی اینجا می‌آید.",
        "No score came back. This exit has not been scored yet." to
            "امتیازی برنگشت. این خروجی هنوز امتیاز نگرفته است.",
        "This exit has not been scored yet." to "این خروجی هنوز امتیاز نگرفته است.",
        "Province / City" to "استان / شهر",
        "Organization / ASN" to "سازمان / ASN",
        "ISP" to "ISP",
        "Hostname" to "نام میزبان",
        "Proxy type" to "نوع پروکسی",
        "Source: Scamalytics" to "منبع: Scamalytics",
        "Datacenter" to "مرکز داده",
        "Server" to "سرور",
        "Residential" to "مسکونی",
        "Residential Proxy" to "پروکسی مسکونی",
        "Premium Residential IP" to "IP مسکونی ویژه",
        "Anonymizing VPN" to "VPN ناشناس‌کننده",
        "Tor Exit Node" to "گره خروجی Tor",
        "Public Proxy" to "پروکسی عمومی",
        "Web Proxy" to "پروکسی وب",
        "Search Engine Robot" to "ربات موتور جستجو",
        "Hosting or proxy" to "هاستینگ یا پروکسی",
        "blacklist" to "لیست سیاه",
        "Blacklist flags" to "پرچم‌های لیست سیاه",
        "proxy" to "پروکسی",
        "City" to "شهر",
        "Country Code" to "کد کشور",
        "Country Name" to "نام کشور",
        "State / Province" to "ایالت / استان",
        "Organization Name" to "نام سازمان",
        "ISP Name" to "نام ISP",

        // Session steps
        "Session steps" to "مراحل اتصال",
        "Nothing yet this session." to "در این اتصال هنوز چیزی نیست.",
        "ENTRY" to "ورودی",
        "LIST" to "فهرست",
        "TEST" to "تست",
        "POOL" to "مخزن",
        "PROOF" to "اثبات",
        "CHAIN" to "زنجیره",
        "CLEAN" to "سلامت",
        "NET" to "شبکه",
        "STATE" to "وضعیت",
        "WARN" to "هشدار",

        // Engine status and narration
        "Already on this config" to "همین کانفیگ وصل است",
        "Already on this saved exit" to "همین خروجی ذخیره‌شده وصل است",
        "Bridge stalled" to "پل گیر کرد",
        "Bridge stalled, switching bridge" to "پل گیر کرد؛ پل عوض می‌شود",
        "Bypass LAN on, local traffic direct" to "شبکهٔ محلی مستقیم است",
        "Captive portal, waiting for login" to "صفحهٔ ورود شبکه؛ منتظر وارد شدن",
        "Checking busy, staying" to "بررسی شلوغ است؛ همین‌جا می‌مانیم",
        "Checking configs" to "در حال بررسی کانفیگ‌ها",
        "Checking spare exits" to "در حال بررسی خروجی‌های یدک",
        "Config not found" to "کانفیگ پیدا نشد",
        "Config picked for next connection" to "کانفیگ برای اتصال بعدی انتخاب شد",
        "Connect failed" to "اتصال نشد",
        "Connecting entry" to "در حال وصل کردن ورودی",
        "Core failed" to "هسته از کار افتاد",
        "Exit already in this pool, staying" to "خروجی فعلی در همین فهرست است؛ همین‌جا می‌مانیم",
        "Entry died in sleep, reconnecting" to "ورودی در خواب قطع شد؛ دوباره وصل می‌شود",
        "Entry died, reconnecting" to "ورودی قطع شد؛ دوباره وصل می‌شود",
        "Entry down" to "ورودی قطع است",
        "Entry down, reconnecting" to "ورودی قطع است؛ دوباره وصل می‌شود",
        "Entry reconnected" to "ورودی دوباره وصل شد",
        "Exit pinned" to "خروجی سنجاق شد",
        "Exit pinned, staying" to "خروجی سنجاق شده؛ همین‌جا می‌مانیم",
        "Exit removed from saved" to "خروجی از ذخیره‌ها حذف شد",
        "Exit saved" to "خروجی ذخیره شد",
        "Exit stalled" to "خروجی گیر کرد",
        "Exit stalled, giving up" to "خروجی گیر کرد؛ دست می‌کشیم",
        "Exit stalled, pinned" to "خروجی گیر کرد، ولی سنجاق شده است",
        "Exit stalled, switched" to "خروجی گیر کرد و عوض شد",
        "Exit stalled, switching" to "خروجی گیر کرد؛ عوض می‌شود",
        "Exit switched" to "خروجی عوض شد",
        "Exit unpinned" to "سنجاق خروجی برداشته شد",
        "Exit unproven, watcher checking" to "خروجی ثابت نشده؛ نگهبان بررسی می‌کند",
        "Fetching list" to "در حال گرفتن فهرست",
        "Finding next exit" to "در حال پیدا کردن خروجی بعدی",
        "Finding picked config" to "در حال پیدا کردن کانفیگ انتخاب‌شده",
        "Finding saved exit" to "در حال پیدا کردن خروجی ذخیره‌شده",
        "List unavailable, using cached configs" to "فهرست در دسترس نیست؛ از کانفیگ‌های ذخیره‌شده استفاده می‌شود",
        "List download failed, using built-in list" to "گرفتن فهرست نشد؛ از فهرست داخلی برنامه استفاده می‌شود",
        "List fetch failed, trying the other entry road" to "گرفتن فهرست نشد؛ راه دیگر ورودی را امتحان می‌کنم",
        "Entry road dead, trying the other entry road" to "راه ورودی جواب نمی‌دهد؛ راه دیگر را امتحان می‌کنم",
        "Entry road not carrying data" to "راه ورودی داده رد نمی‌کند",
        "Road to Cloudflare jammed" to "راه رسیدن به Cloudflare بسته است",
        "Road to Cloudflare jammed, not your network" to
            "راه رسیدن به Cloudflare بسته است، شبکه شما نیست",
        "Road to Cloudflare jammed, waiting" to
            "راه رسیدن به Cloudflare بسته است؛ صبر می‌کنیم",
        "Entry road not carrying data, trying another gateway" to
            "راه ورودی داده رد نمی‌کند؛ دروازهٔ دیگری را امتحان می‌کنم",
        "Entry road not carrying data, trying another name" to
            "راه ورودی داده رد نمی‌کند؛ نام دیگری را امتحان می‌کنم",
        "Local network proxy open without authentication" to "پروکسی شبکهٔ محلی بدون رمز باز است",
        "Network back" to "شبکه برگشت",
        "Network back, reconnecting entry" to "شبکه برگشت؛ ورودی دوباره وصل می‌شود",
        "Network change not applied, watcher checking" to "تغییر شبکه اعمال نشد؛ نگهبان بررسی می‌کند",
        "Network changed again, reconnecting soon" to "شبکه دوباره عوض شد؛ به‌زودی دوباره وصل می‌شویم",
        "Network changed, reconnected" to "شبکه عوض شد و دوباره وصل شدیم",
        "Network changed, reconnecting" to "شبکه عوض شد؛ دوباره وصل می‌شویم",
        "Network down, waiting" to "شبکه قطع است؛ منتظریم",
        "Checking network outside tunnel" to "شبکه بیرون از تونل بررسی می‌شود",
        "Network unreachable outside tunnel, waiting" to
            "شبکه بیرون از تونل هم جواب نمی‌دهد؛ منتظریم",
        "International network unreachable, waiting" to
            "شبکهٔ بین‌المللی جواب نمی‌دهد؛ منتظریم",
        "Network slow outside tunnel too" to "شبکه بیرون از تونل هم کند است",
        "No answering config" to "کانفیگی جواب نداد",
        "No answering config, staying" to "کانفیگی جواب نداد؛ همین‌جا می‌مانیم",
        "No configs for chosen country, checking all" to "برای کشور انتخاب‌شده کانفیگی نیست؛ همه بررسی می‌شوند",
        "No list" to "فهرستی نیست",
        "No saved exits" to "خروجی ذخیره‌شده‌ای نیست",
        "Parsing list" to "در حال خواندن فهرست",
        "Picked config not answering" to "کانفیگ انتخاب‌شده جواب نمی‌دهد",
        "Picked config not answering, staying" to "کانفیگ انتخاب‌شده جواب نمی‌دهد؛ همین‌جا می‌مانیم",
        "Picked config not proven, staying" to "کانفیگ انتخاب‌شده ثابت نشد؛ همین‌جا می‌مانیم",
        "Picked config unreadable" to "کانفیگ انتخاب‌شده خوانا نیست",
        "Pin kept for next connection" to "سنجاق برای اتصال بعدی نگه داشته شد",
        "Pinned exit not answering" to "خروجی سنجاق‌شده جواب نمی‌دهد",
        "Pinned exit outside pool, using it" to "خروجی سنجاق‌شده بیرون از مخزن است؛ همان استفاده می‌شود",
        "Pinned exit unreadable" to "خروجی سنجاق‌شده خوانا نیست",
        "Pool changed, checking new pool" to "مخزن عوض شد؛ مخزن تازه بررسی می‌شود",
        "Previous connection still stopping" to "اتصال قبلی هنوز در حال قطع شدن است",
        "Proving exit" to "در حال ثابت کردن خروجی",
        "Raising tunnel" to "در حال بالا آوردن تونل",
        "Reading built-in list" to "در حال خواندن فهرست داخلی برنامه",
        "Reading cached list" to "در حال خواندن فهرست ذخیره‌شده",
        "Reconnect timed out" to "اتصال دوباره به سرانجام نرسید",
        "Routing data unavailable, routing off" to "داده‌های مسیریابی در دسترس نیست؛ مسیریابی خاموش است",
        "Routing data downloading in background, routing off for now" to "داده‌های مسیریابی در پس‌زمینه دانلود می‌شود؛ فعلا مسیریابی خاموش است",
        "Routing data ready, applies on next exit switch" to "داده‌های مسیریابی آماده است؛ از تعویض بعدی خروجی اعمال می‌شود",
        "Saved exit not answering" to "خروجی ذخیره‌شده جواب نمی‌دهد",
        "Saved exit not answering, staying" to "خروجی ذخیره‌شده جواب نمی‌دهد؛ همین‌جا می‌مانیم",
        "Saved exit not proven, staying" to "خروجی ذخیره‌شده ثابت نشد؛ همین‌جا می‌مانیم",
        "Saved exit picked for next connection" to "خروجی ذخیره‌شده برای اتصال بعدی انتخاب شد",
        "Saved exit unreadable" to "خروجی ذخیره‌شده خوانا نیست",
        "Settings saved, network changes apply at the next connection rebuild" to
            "تنظیمات ذخیره شد؛ تغییرات شبکه وقتی اتصال دوباره ساخته شود اعمال می‌شوند",
        "Subscription has no configs" to "اشتراک کانفیگی ندارد",
        "Subscription not found" to "اشتراک پیدا نشد",
        "Switch failed, staying" to "تعویض نشد؛ همین‌جا می‌مانیم",
        "Switch unproven, staying" to "تعویض ثابت نشد؛ همین‌جا می‌مانیم",
        "Provisioning WARP identity" to "در حال ساخت هویت WARP",
        "Enrolling MASQUE key" to "در حال ثبت کلید MASQUE",
        "Registering with Cloudflare" to "در حال ثبت‌نام نزد Cloudflare",
        "Enabling WARP" to "در حال روشن کردن WARP",
        "Identity ready" to "هویت آماده است",
        "Hunting for a working gateway" to "در حال پیدا کردن یک درگاه سالم",
        "Opening the tunnel" to "در حال باز کردن تونل",
        "Validating tunnel" to "در حال آزمودن تونل",
        "Connecting to gateway" to "در حال وصل شدن به درگاه",
        "Trying a different name" to "با یک اسم دیگر امتحان می‌شود",
        "Trying WireGuard" to "WireGuard امتحان می‌شود",
        "Trying IPv6" to "IPv6 امتحان می‌شود",
        "Testing" to "در حال تست",
        "Proving" to "در حال اثبات",
        "Entry" to "ورودی",
        "List" to "فهرست",
        "Tunnel failed" to "تونل از کار افتاد",
        "Bridge failed" to "پل از کار افتاد",
        "Engine error" to "خطای موتور",
        "Split tunneling apps missing" to "برنامه‌های تفکیک‌شده پیدا نشدند",
        "Stop" to "توقف",
        "Connection status and live speeds" to "وضعیت اتصال و سرعت لحظه‌ای",
        "Cached list may be stale, fetching fresh list" to "فهرست ذخیره‌شده ممکن است کهنه باشد؛ فهرست تازه گرفته می‌شود",
        "Checking configs from fresh list" to "در حال بررسی کانفیگ‌های فهرست تازه",
        "Entry gateway rejected, reconnecting" to "درگاه ورودی رد شد؛ دوباره وصل می‌شویم",
        "Fetching fresh list" to "در حال گرفتن فهرست تازه",
        "Fresh list unavailable, using built-in list" to "فهرست تازه در دسترس نیست؛ از فهرست داخلی استفاده می‌شود",
        "List fetch failed, retrying" to "گرفتن فهرست نشد؛ دوباره تلاش می‌کنیم",
    )

    private val ZH: Map<String, String> = mapOf(
        "SEAMLESS CONNECTION" to "无缝连接",
        "Connect" to "连接",
        "Disconnect" to "断开",
        "Connecting" to "正在连接",
        "Connecting. Tap to disconnect." to "正在连接。点按可断开。",
        "Connected" to "已连接",
        "Connected · country unknown" to "已连接 · 国家未知",
        "Not connected" to "未连接",
        "Failed" to "连接失败",
        "Failed." to "连接失败。",
        "Ready" to "就绪",
        "Ready." to "就绪。",
        "Off" to "关闭",
        "Next exit" to "下一个出口",
        "Next exit. Switch to another checked exit." to "下一个出口。切换到另一个已检测的出口。",
        "EXIT COUNTRY" to "出口国家",
        "Made with love ♥️ in Iran" to "在伊朗用爱制作 ♥️",
        "Exit country" to "出口国家",
        "Exit country. Tap to choose." to "出口国家。点按选择。",
        "Settings" to "设置",
        "About" to "关于",
        "Share proxy" to "分享代理",
        "Status. Tap for this session's steps." to "状态。点按查看本次连接的步骤。",
        "Connection status. Tap for full IP information." to "连接状态。点按查看完整 IP 信息。",
        "Notifications are off, so the persistent notification cannot show. Tap to allow." to "通知已关闭，常驻通知无法显示。点按允许。",
        "Notifications are off. Tap to allow the persistent notification." to "通知已关闭。点按允许常驻通知。",
        "SPEED" to "速度",
        "TOTAL" to "总量",
        "Speed" to "速度",
        "Total" to "总量",
        "Traffic. Tap for speed test." to "流量。点按测速。",
        "Traffic graph, last 60 seconds" to "流量图，最近 60 秒",
        "Pin this exit" to "固定此出口",
        "Pinned exit. Tap to unpin." to "已固定此出口。点按取消固定。",
        "Save this exit" to "保存此出口",
        "Saved exit. Tap to unsave." to "已保存此出口。点按取消保存。",
        "Current exit" to "当前出口",
        "Close" to "关闭",
        "Close sheet" to "关闭面板",
        "Clear" to "干净",
        "Add" to "添加",
        "Remove?" to "要移除吗？",
        "Undo" to "撤销",
        "Later" to "稍后",
        "First connection" to "首次连接",
        "The first tries can take longer. WayOut tests every way to find a way out, then downloads the config list and routing rules through the tunnel. One or two slow or failed first tries are normal." to "首次连接可能需要更长时间。WayOut 会逐一尝试各种出路，找到可用出口后，再通过隧道下载配置列表和分流规则。前一两次尝试较慢或失败，都很正常。",
        "Got it" to "知道了",
        "Please wait a few seconds" to "请稍等几秒",
        "Announcement" to "公告",
        "Open link" to "打开链接",
        "Download" to "下载",
        "Upload" to "上传",
        "↓ Download" to "↓ 下载",
        "↑ Upload" to "↑ 上传",
        "Checking..." to "正在检测…",
        "Updating..." to "正在更新…",
        ", selected" to "，已选中",
        ", not selected" to "，未选中",
        "Sharing is off.\nTurn on Share on local network in Settings, then reconnect." to "分享未开启。\n请在“设置”中开启“在局域网中分享”，然后重新连接。",
        "No local network found.\nJoin Wi-Fi or start your hotspot." to "未找到局域网。\n请连接 Wi-Fi 或开启热点。",
        "1. Join this phone's hotspot.\n2. Scan the QR with a proxy app.\n3. Connect in that app." to "1. 连接到本机热点。\n2. 用代理应用扫描 QR 码。\n3. 在该应用中连接。",
        "1. Join the same Wi-Fi as this phone.\n2. Scan the QR with a proxy app.\n3. Connect in that app." to "1. 连接到与本机相同的 Wi-Fi。\n2. 用代理应用扫描 QR 码。\n3. 在该应用中连接。",
        ", expanded" to "，已展开",
        ", collapsed" to "，已收起",
        "Disable battery optimization" to "关闭电池优化",
        "Android can pause WayOut with the screen off, and the local network proxy stops. Set battery use to unrestricted (no restrictions)." to "熄屏后，Android 可能会暂停 WayOut，局域网代理也会随之中断。请将电池用量设为“不受限制”。",
        "Language" to "语言",
        "Language of the app. Applies when you save." to "应用语言。保存后生效。",
        " theme" to " 主题",
        "English" to "English",
        "Persian" to "波斯语",
        "WARP only" to "仅 WARP",
        "No exit config. Straight through WARP." to "没有出口配置。直接走 WARP。",
        "Traffic leaves through WARP alone, with no chained exit config. WARP replaces your IP with a Cloudflare IP that represents your approximate location, so the exit country cannot be chosen. Your preferred protocol is tried first, and the others follow if it cannot carry the traffic." to
            "流量只经 WARP 出去，不再串联任何出口配置。WARP 会用一个代表你大致位置的 Cloudflare IP 替换你的 IP，因此无法选择出口国家。你偏好的协议会先尝试；如果它带不动流量，其余协议会依次跟上。",
        "Preferred protocol" to "偏好协议",
        "MASQUE h2" to "MASQUE h2",
        "MASQUE h3" to "MASQUE h3",
        "WireGuard" to "WireGuard",
        "Show WARP only options" to "显示仅 WARP 选项",
        "Hide WARP only options" to "隐藏仅 WARP 选项",
        "Gaming" to "游戏",
        "Traffic goes through WARP alone. Background refreshes wait. The road is measured with UDP, and a better protocol is tried automatically only when it measures poor." to
            "流量只走 WARP。后台刷新会等待。线路用 UDP 测量，只有测得差时才会自动尝试更好的协议。",
        "Gaming mode" to "游戏模式",
        "WARP UDP quality not measured yet" to "尚未测量 WARP UDP 质量",
        "Speed test waits until gaming ends" to "测速会等到游戏结束",
        "Cleanness waits until gaming ends" to "纯净度检查会等到游戏结束",
        "Gaming mode on" to "游戏模式已开启",
        "Gaming mode off" to "游戏模式已关闭",
        "WARP road measures poor, trying a better road" to "WARP 线路测得差，正在尝试更好的线路",
        "Trying a better WARP road" to "正在尝试更好的 WARP 线路",
        "No better WARP road found, staying on WARP" to
            "未找到更好的 WARP 线路，继续使用 WARP",
        "Automatic WARP search failed, staying on WARP" to
            "自动搜索 WARP 失败，继续使用 WARP",
        "Ping" to "延迟",
        "Ping. Tap to measure." to "延迟。点按测量。",
        "Measuring…" to "测量中…",
        "No reply" to "无响应",
        "Done" to "完成",
        "Already on WARP, staying" to "已在 WARP 上，保持不变",
        "Switching to WARP" to "正在切换到 WARP",
        "WARP connected" to "WARP 已连接",
        "WARP exit proven" to "WARP 出口已验证",
        "No list, staying on WARP" to "没有列表，保持 WARP",
        "Switch failed, staying on WARP" to "切换失败，保持 WARP",
        "No answering config, staying on WARP" to "没有配置响应，保持 WARP",
        "WARP only, no next exit" to "仅 WARP，没有下一个出口",
        "Local network proxy credentials not usable, sharing refused" to
            "局域网代理凭据不可用，已拒绝共享",
        "🌐 Automatic" to "🌐 自动",
        "Automatic" to "自动",
        "Automatic · checked first" to "自动 · 先检测",
        "Any country. Random order, first that answers serves." to "不限国家。随机顺序，第一个有响应的出口即投入使用。",
        "Exits are tried in random order. The first that answers serves." to "按随机顺序尝试各出口，第一个有响应的即投入使用。",
        "⭐ Saved exits" to "⭐ 已保存出口",
        "Saved exits" to "已保存出口",
        "Starred exits only, checked first" to "仅星标出口，先检测",
        "Show saved exits" to "显示已保存出口",
        "Hide saved exits" to "隐藏已保存出口",
        "No saved exits yet. Tap the star on a connected exit to save it." to "还没有已保存出口。连接后点按出口旁的星标即可保存。",
        "Use this saved exit" to "使用此已保存出口",
        "Remove from saved exits" to "从已保存出口中移除",
        "Removed saved exit. Undo" to "已移除保存的出口。撤销",
        "Undo removing saved exit" to "撤销移除已保存出口",
        "📚 Subscriptions" to "📚 订阅",
        "Subscriptions" to "订阅",
        "Your links and single configs, checked first" to "你的链接和单个配置，先检测",
        "Show subscriptions" to "显示订阅",
        "Hide subscriptions" to "隐藏订阅",
        "Nothing here yet. Tap + to add a subscription link, a list of configs, or a single config." to "这里还什么都没有。点按 + 添加订阅链接、配置列表或单个配置。",
        "Use this subscription" to "使用此订阅",
        "Update subscription" to "更新订阅",
        "Auto update every 12 hours" to "每 12 小时自动更新",
        "Refresh" to "更新",
        "Auto update" to "自动更新",
        "Remove" to "移除",
        "On" to "已开启",
        ", on" to "，已开启",
        ", off" to "，已关闭",
        "Auto update could not be saved" to "自动更新设置未能保存",
        "Update failed, cache kept" to "更新失败，已保留缓存",
        "That subscription has no link to update" to "此订阅没有可更新的链接",
        "Use this config" to "使用此配置",
        "Show configs" to "显示配置",
        "Hide configs" to "隐藏配置",
        "Use whole subscription" to "使用整个订阅",
        "Use only this config" to "只使用此配置",
        "Link kept. Auto update every 12 hours when on. Tap a config to use only that config." to
            "链接已保留。开启自动更新时，每 12 小时更新一次。点按一个配置，只使用该配置。",
        "Pasted list. No link to update. Tap a config to use only that config." to
            "这是粘贴的列表，没有可更新的链接。点按一个配置，只使用该配置。",
        "No configs in this subscription." to "此订阅中没有配置。",
        "Show more configs" to "显示更多配置",
        "Removed subscription" to "已移除订阅",
        "Removed config" to "已移除配置",
        "Add subscription" to "添加订阅",
        "Add subscription or config" to "添加订阅或配置",
        "Subscription link or config link" to "订阅链接或配置链接",
        "Paste or scan a subscription link, a list of configs, or a single config." to "粘贴或扫描订阅链接、配置列表或单个配置。",
        "Paste" to "粘贴",
        "Scan" to "扫描",
        "Paste or scan a link first." to "请先粘贴或扫描链接。",
        "Clipboard is empty." to "剪贴板是空的。",
        "That link could not be added." to "无法添加该链接。",
        "Show more countries" to "显示更多国家",
        "Country" to "国家",
        "Pasted list" to "粘贴的列表",
        "Subscription" to "订阅",
        "Config" to "配置",
        "Nothing was added" to "未添加任何内容",
        "Paste a config or subscription link first" to "请先粘贴配置或订阅链接",
        "That config link is not readable" to "无法读取该配置链接",
        "That link returned no supported configs" to "该链接未返回受支持的配置",
        "That paste is too large" to "粘贴内容过大",
        "Too many configs stored, remove a subscription first" to "保存的配置太多，请先移除一个订阅",
        "Too many subscriptions and configs stored" to "保存的订阅和配置太多",
        "Config could not be saved, storage write failed" to "配置保存失败，存储写入出错",
        "List could not be saved, storage write failed" to "列表保存失败，存储写入出错",
        "Subscription could not be saved, storage write failed" to "订阅保存失败，存储写入出错",
        "Subscription removed while updating" to "订阅在更新时已被移除",
        "No supported config found. Paste a vless, vmess, trojan, ss or hy2 link, " to "未找到受支持的配置。请粘贴 vless、vmess、trojan、ss 或 hy2 链接，",
        "Discard changes and close" to "放弃更改并关闭",
        "Save settings" to "保存设置",
        "Back to settings" to "返回设置",
        "Connection mode" to "连接模式",
        "VPN covers the whole phone. Proxy only serves the SOCKS proxy, no VPN. Both can share the SOCKS proxy on your local network while connected, set below. Applies on the next connection." to "VPN 覆盖整部手机。仅代理模式只提供 SOCKS 代理，不启用 VPN。两种模式连接后都可在局域网中分享 SOCKS 代理，见下方设置。下次连接时生效。",
        "VPN" to "VPN",
        "Proxy only" to "仅代理",
        "Kill switch" to "防泄漏开关",
        "Blocks other apps' traffic while WayOut searches or has failed, until you retry or disconnect. Apps split tunneling leaves out stay direct. Bypass LAN is off while this is on. Captive portal sign-in is blocked too. VPN mode only." to "WayOut 正在寻找出口或连接失败时，阻止其他应用联网，直到你重试或断开。分应用代理中被排除的应用仍可直连。开启此项时，局域网直连不生效。强制门户登录也会被阻止。仅适用于 VPN 模式。",
        "Always-on VPN" to "始终开启 VPN",
        "Android keeps WayOut connected and restarts it after reboot. Turn on Always-on VPN and Block connections without VPN for WayOut in Android VPN settings." to "Android 会保持 WayOut 连接，重启后也会自动恢复。请在 Android 的 VPN 设置中，为 WayOut 开启“始终开启 VPN”和“无 VPN 时阻止连接”。",
        "Android keeps WayOut connected and will restart it. Turn off Always-on VPN for WayOut in Android VPN settings to disconnect." to "Android 会保持 WayOut 连接并自动重启它。如需断开，请在 Android 的 VPN 设置中关闭 WayOut 的“始终开启 VPN”。",
        "VPN settings" to "VPN 设置",
        "Traffic blocked" to "流量已被阻止",
        "Retry" to "重试",
        "Appearance" to "外观",
        "Dark is the deep navy Obsidian. Light is the pearl Daylight. Pure black turns dark into true black, cards outlined in hairline. Under them, pick a color theme: the current look stays the default, seven accents and Material You recolor every element." to "深色是深海军蓝 Obsidian，浅色是珍珠色 Daylight。纯黑会把深色变为真正的黑色，卡片以细线描边。在此之下还可以选择配色主题：当前外观为默认，另有七种强调色和 Material You，可为每个元素重新配色。",
        "System" to "跟随系统",
        "Light" to "浅色",
        "Dark" to "深色",
        "Pure black" to "纯黑",
        "Color theme" to "配色主题",
        " color theme" to " 配色主题",
        "Default" to "默认",
        "Ocean teal" to "海洋青",
        "Violet nebula" to "紫罗兰星云",
        "Sunset copper" to "日落铜",
        "Forest emerald" to "森林翡翠",
        "Rose quartz" to "玫瑰石英",
        "Arctic blue" to "北极蓝",
        "Amber gold" to "琥珀金",
        "Local network proxy" to "局域网代理",
        "Other devices on this network, or on your hotspot, can use WayOut as their SOCKS proxy while connected. Tap the share button at the top for the QR. Applies on the next connection." to "连接后，同一网络或你的热点下的其他设备，可将 WayOut 用作 SOCKS 代理。点按顶部的分享按钮查看 QR 码。下次连接时生效。",
        "Share on local network" to "在局域网中分享",
        "Require username and password" to "需要用户名和密码",
        "Username" to "用户名",
        "Password" to "密码",
        "Port" to "端口",
        "Routing" to "分流",
        "Bypass LAN" to "局域网直连",
        "Local network goes direct. Applies on the next connection." to "局域网流量直接连接，不走隧道。下次连接时生效。",
        "ROUTING DATA" to "分流数据",
        "Update routing data" to "更新分流数据",
        "Save settings first, then update routing data." to "请先保存设置，再更新分流数据。",
        "Iran (FDeghy)" to "伊朗（FDeghy）",
        "Russia (Loyalsoldier)" to "俄罗斯（Loyalsoldier）",
        "Iran and Russia send local sites direct. Applies on the next connection." to
            "伊朗和俄罗斯会让本地网站直连。下次连接时生效。",
        "Manual bypass" to "手动直连",
        "One per line: an IP, a CIDR range, a domain or an SNI name. Prefixes:" to "每行一条：IP、CIDR 网段、域名或 SNI 名称。可用前缀：",
        "A pasted URL or host:port is read as its host, and *.example.com covers subdomains. For an international domain, use its punycode form (xn--...). Blank lines, # comments and duplicates are fine." to
            "粘贴 URL 或 host:port 时只读取主机部分，*.example.com 覆盖子域名。国际域名请写 punycode 形式（xn--...）。空行、# 注释和重复项都没有问题。",
        "These go direct, outside the tunnel, including any private or reserved address you add. Applies on the next connection or exit switch. Guests on your local network never use this list, and apps split tunneling leaves out already go direct. The kill switch still blocks traffic while WayOut searches or has failed." to "这些流量直接连接，不走隧道，包括你添加的私有或保留地址。下次连接或切换出口时生效。局域网访客永远不会使用这份列表，分应用代理中被排除的应用本来就直连。WayOut 正在寻找出口或连接失败时，防泄漏开关仍会阻止流量。",
        "No manual bypass entries" to "没有手动直连条目",
        "Fix the invalid manual bypass lines first." to "请先修正手动直连中的无效行。",
        "Your entries stay on this phone and are not written to the shared log." to "你填写的条目只留在这部手机上，不会写入分享的日志。",
        "Location" to "位置",
        "Open Developer options" to "打开开发者选项",
        "A VPN changes where your connection appears to come from. GPS spoofing can also move this phone's GPS location while you are connected." to "VPN 改变的是你的连接看起来来自哪里。连接时，GPS 伪造还可以移动这部手机的 GPS 位置。",
        "While connected, WayOut can report a GPS location in your exit country, or a point you pick. It works only while connected: disconnecting restores your real location. WayOut never reads your real GPS position." to "连接时，WayOut 可以把 GPS 位置显示在你的出口国家，或你选定的地点。它只在连接时工作：断开后恢复真实位置。WayOut 从不读取你的真实 GPS 位置。",
        "GPS spoofing" to "GPS 伪造",
        "Spoofed location" to "伪造位置",
        "Follow exit country" to "跟随出口国家",
        "Picked point" to "选定地点",
        "Latitude -90 to 90, longitude -180 to 180. A country preset fills the capital city point." to "纬度 -90 到 90，经度 -180 到 180。国家预设会填入首都的坐标。",
        "Latitude" to "纬度",
        "Longitude" to "经度",
        "Latitude must be a number from -90 to 90." to "纬度必须是 -90 到 90 之间的数字。",
        "Longitude must be a number from -180 to 180." to "经度必须是 -180 到 180 之间的数字。",
        "Choose a country preset" to "选择国家预设",
        "Use current exit country" to "使用当前出口国家",
        "Search countries" to "搜索国家",
        "A preset fills the capital city point of that country. You can edit the numbers after picking." to "预设会填入该国首都的坐标。选好后你可以修改数字。",
        "Now: GPS spoofing is off." to "当前：GPS 伪造已关闭。",
        "Now: spoofing to your picked point." to "当前：正在伪造到你选定的地点。",
        "Now: spoofing follows the exit country:" to "当前：伪造跟随出口国家：",
        "Now: on, but WayOut is not the mock location app. Pick WayOut in Developer options." to "当前：已开启，但 WayOut 不是模拟位置应用。请在开发者选项中选择 WayOut。",
        "Now: on, waiting for a connection." to "当前：已开启，等待连接。",
        "Now: on, but the picked point is not valid." to "当前：已开启，但选定地点无效。",
        "Now: on, waiting for the exit country to be proven." to "当前：已开启，等待确认出口国家。",
        "Now: on, but no point is known for the proven exit country." to "当前：已开启，但已确认的出口国家没有已知坐标。",
        "Now: the mock location role was taken away. Pick WayOut again in Developer options." to "当前：模拟位置角色已被取消。请在开发者选项中重新选择 WayOut。",
        "Now: GPS spoofing failed on this phone. Your real location stands." to "当前：这部手机上 GPS 伪造失败。真实位置保持不变。",
        "Now: on, applying." to "当前：已开启，正在应用。",
        "Unsaved change: the tick applies it at once while connected. Closing without saving keeps the state above." to "未保存的更改：点对勾会在连接时立即应用。不保存直接关闭会保留上面的状态。",
        "Setup" to "设置",
        "Android needs Developer options on and WayOut picked as the mock location app there. On Xiaomi: Settings, Additional settings, Developer options. The picker can sit under Debugging or near the bottom, under Location." to "Android 需要开启开发者选项，并在那里把 WayOut 选为模拟位置应用。小米手机：设置、更多设置、开发者选项。选择器可能在“调试”下面，或在页面底部附近的“位置”下面。",
        "WayOut is the mock location app. Setup is done." to "WayOut 已是模拟位置应用。设置完成。",
        "Developer options are on. Pick WayOut as the mock location app." to "开发者选项已开启。把 WayOut 选为模拟位置应用。",
        "Developer options are off. Open About phone and tap Build number 7 times." to "开发者选项未开启。打开“关于手机”，点按版本号 7 次。",
        "Open About phone" to "打开关于手机",
        "Limits: every spoofed fix is marked as mock, and some apps refuse mock locations. That cannot be bypassed. Wi-Fi and mobile scanning can still place this phone: turn scanning off in system Location settings for the closest match. Some apps cache the last position." to "限制：每个伪造位置都会被标记为模拟位置，有些应用会拒绝它，这无法绕过。Wi-Fi 和移动网络扫描仍可能定位这部手机：在系统位置设置中关闭扫描，结果最接近。有些应用会缓存上次位置。",
        "GPS spoofing saved, applies while connected" to "GPS 伪造已保存，连接时应用",
        "GPS spoofing turned off, real location restored" to "GPS 伪造已关闭，真实位置已恢复",
        "While connected, WayOut can report a GPS location in your exit country. It works only while connected: disconnecting restores your real location. WayOut never reads your real GPS position." to "连接时，WayOut 可以把 GPS 位置显示在你的出口国家。只在连接时有效：断开后恢复真实位置。WayOut 从不读取你的真实 GPS 位置。",
        "Now: location is off in system settings." to "当前：系统设置中的位置已关闭。",
        "Now: GPS spoofing stands down in proxy or split tunneling mode." to "当前：代理或分流模式下 GPS 伪造暂停。",
        "Limits: every spoofed fix is marked as mock, and some apps refuse mock locations. Wi-Fi and mobile scanning and fused location can still place this phone. Force-stopping WayOut can leave the mock standing until the next open restores it; in an emergency, turn location off in system settings." to "限制：每个伪造位置都标为模拟位置，有些应用会拒绝。Wi-Fi 和移动网络扫描以及融合定位仍可能定位这部手机。强制停止 WayOut 可能让模拟位置保留到下次打开恢复为止；紧急时请在系统设置中关闭位置。",
        "No connections match this filter" to "没有符合此筛选的连接",
        "A VPN changes where your connection appears to come from. GPS spoofing can also move this phone's GPS location to your exit country while you are connected. Android needs WayOut picked as the mock location app in Developer options." to "VPN 改变的是你的连接看起来来自哪里。连接时，GPS 伪造还可以把这部手机的 GPS 位置移到你的出口国家。Android 需要在开发者选项中把 WayOut 选为模拟位置应用。",
        "Open mock location app selection" to "打开模拟位置应用选择",
        "Developer options are not available on this phone." to "这部手机上没有可用的开发者选项。",
        "Split tunneling" to "分应用代理",
        "Bypass mode" to "绕过模式",
        "Only selected apps use WayOut. Others use your network directly." to "只有选中的应用使用 WayOut，其他应用直接使用你的网络。",
        "Selected apps skip WayOut and use your network directly." to "选中的应用绕过 WayOut，直接使用你的网络。",
        "Apps" to "应用",
        "No apps selected" to "未选择应用",
        "Search apps" to "搜索应用",
        "Loading apps" to "正在加载应用",
        "No apps match" to "没有匹配的应用",
        "Show more apps" to "显示更多应用",
        "Share log" to "分享日志",
        "Share log. Addresses and destinations redacted." to "分享日志。地址和目标已脱敏。",
        "IPs, destinations and network name are redacted. It still holds config names, countries, timing and error text." to "IP、目标地址和网络名称已脱敏。日志仍包含配置名称、国家、时间和错误信息。",
        "Unsaved settings will be discarded. Tap Share log again to continue." to "未保存的设置将被放弃。再次点按“分享日志”继续。",
        "ABOUT WAYOUT" to "关于 WAYOUT",
        "PROJECT AND UPDATES" to "项目与更新",
        "PROVENANCE" to "来源",
        "Upstream" to "上游项目",
        "WayOut, AGPL-3.0-only, source on GitHub" to "WayOut，AGPL-3.0-only 许可，源码在 GitHub",
        "Signing identity" to "签名身份",
        "Official WayOut signing key" to "WayOut 官方签名密钥",
        "Different signing identity" to "不同的签名身份",
        "Build" to "构建版本",
        "Flag artwork" to "旗帜图案",
        "yammadev/flag-icons, MIT license" to "yammadev/flag-icons，MIT 许可证",
        "WayOut chains your configs through an Aether WARP MASQUE entry, so traffic reaches the exit config through the tunnel and never beside it. Pick a country, a saved exit, your own subscription, or let Automatic choose. The first config that answers and proves its exit serves, spares stay ready, and a stalled exit is switched without dropping the tunnel." to "WayOut 将你的配置经 Aether WARP MASQUE 入口串联起来，流量只能通过隧道到达出口配置，绝不绕开隧道。你可以选择国家、已保存出口或自己的订阅，也可以交给“自动”。第一个有响应并验证出口无误的配置即投入使用，备用出口随时待命；出口卡住时会自动切换，隧道不会中断。",
        "GitHub" to "GitHub",
        "Source code, issues and the project page" to "源代码、问题反馈和项目主页",
        "Releases" to "版本发布",
        "Download the latest APKs" to "下载最新 APK",
        "Telegram channel" to "Telegram 频道",
        "Discuss the app, report issues, request features" to "讨论应用、反馈问题、提出功能建议",
        "Support Me" to "支持我",
        "Support" to "支持",
        "Not now" to "暂不",
        "WayOut needs your love" to "WayOut 需要你的爱",
        "WayOut is free and independent, made by one developer. Keeping it alive takes a lot of time and effort. If it helped you, please consider a donation." to "WayOut 免费且独立，由一位开发者制作。维护它需要很多时间和精力。如果它帮到了你，请考虑捐赠支持。",
        "Donation addresses are coming soon." to "捐赠地址即将公布。",
        "Copy address" to "复制地址",
        "Address copied" to "地址已复制",
        "Check the network before sending. Crypto sent on the wrong network can be lost for good." to "发送前请确认网络。发到错误网络的加密货币可能再也找不回来。",
        "Check for updates" to "检查更新",
        "Check GitHub for a newer version" to "在 GitHub 上查看是否有新版本",
        "Check now" to "立即检查",
        "Automatic update check" to "自动检查更新",
        "Check on launch for a newer version" to "启动时检查是否有新版本",
        "Off. GitHub could not be reached." to "已关闭。无法连接到 GitHub。",
        "Update checks talk only to GitHub. While connected they ride the tunnel, never beside it." to "更新检查只与 GitHub 通信。连接后会走隧道，绝不绕开。",
        "Update available" to "有可用更新",
        "You have the latest version" to "已是最新版本",
        "Open release" to "打开版本发布页",
        "Update check failed." to "检查更新失败。",
        "GitHub could not be reached." to "无法连接到 GitHub。",
        "Connect first, then check again." to "请先连接，再重新检查。",
        "No tunnel running for the update" to "没有可用于更新的隧道在运行",
        "Tunnel not ready, try again in a moment" to "隧道尚未就绪，请稍后再试",
        "Sharing is off.\n" to "分享未开启。\n",
        "Turn on Share on local network in Settings, then reconnect." to "请在“设置”中开启“在局域网中分享”，然后重新连接。",
        "WayOut is not connected. Connect first, then scan." to "WayOut 未连接。请先连接，再扫描。",
        "WayOut is connecting. Wait for Connected, then scan." to "WayOut 正在连接。请等到显示“已连接”后再扫描。",
        "WayOut is connected." to "WayOut 已连接。",
        "WayOut is not connected. Connect first." to "WayOut 未连接。请先连接。",
        "WayOut is connecting." to "WayOut 正在连接。",
        "No local network found.\n" to "未找到局域网。\n",
        "Join Wi-Fi or start your hotspot." to "请连接 Wi-Fi 或开启热点。",
        "1. Join the same Wi-Fi as this phone.\n" to "1. 连接到与本机相同的 Wi-Fi。\n",
        "1. Join this phone's hotspot.\n" to "1. 连接到本机热点。\n",
        "2. Scan the QR with a proxy app.\n" to "2. 用代理应用扫描 QR 码。\n",
        "3. Connect in that app." to "3. 在该应用中连接。",
        "Hotspot gateway " to "热点网关 ",
        "Making QR code" to "正在生成 QR 码",
        "QR code could not be made. Use the address below." to "无法生成 QR 码。请使用下方地址。",
        "QR code for the local network proxy" to "局域网代理的 QR 码",
        "Scan QR code" to "扫描 QR 码",
        "Scan QR code. Point the camera at the code." to "扫描 QR 码。请将相机对准 QR 码。",
        "Ready to scan." to "可以扫描了。",
        "Camera permission is needed to scan." to "扫描需要相机权限。",
        "Camera could not start." to "相机无法启动。",
        "Speed Test" to "测速",
        "Connections" to "连接",
        "Active" to "活动",
        "Closed" to "已关闭",
        "All" to "全部",
        "Just now" to "刚刚",
        "No connections" to "暂无连接",
        "Connections stay in memory only." to "连接仅保存在内存中。",
        "Totals count traffic since connect. Connections stay in memory only." to
            "总计统计连接以来的流量。连接仅保存在内存中。",
        "Unknown app" to "未知应用",
        "Sent" to "已发送",
        "Received" to "已接收",
        "Light test" to "轻量测速",
        "Light test uses up to 12 MB download and 6 MB upload, 18 MB in total." to "轻量测速最多使用 12 MB 下载和 6 MB 上传流量，合计 18 MB。",
        "Start speed test" to "开始测速",
        "Stop speed test" to "停止测速",
        "Run speed test again" to "重新测速",
        "▶  Start Test" to "▶  开始测速",
        "▶  Test Again" to "▶  再次测速",
        "■  Stop" to "■  停止",
        "Exit Node" to "出口节点",
        "Route" to "路径",
        "Chained via Aether" to "经 Aether 串联",
        "Test Server" to "测速服务器",
        "Delay" to "延迟",
        "Jitter" to "抖动",
        "Measuring delay." to "正在测量延迟。",
        "Speed test failed. Check the connection and try again." to "测速失败。请检查连接后重试。",
        "Test server refused the test." to "测速服务器拒绝了本次测试。",
        "Connect first. The test runs through the chained exit." to "请先连接。测速会通过串联出口进行。",
        "Speed gauge. Ready." to "测速仪表。就绪。",
        "Special thanks to Apple, Cloudflare and Speedtest by Ookla." to "特别感谢 Apple、Cloudflare 和 Speedtest by Ookla。",
        "Speed test servers are provided by public third parties. Special thanks to Apple, Cloudflare and Speedtest by Ookla." to "测速服务器由公共第三方提供。特别感谢 Apple、Cloudflare 和 Speedtest by Ookla。",
        "IP information" to "IP 信息",
        "IP ADDRESS" to "IP 地址",
        "SAFETY SCORE" to "安全评分",
        "Low risk" to "低风险",
        "Medium risk" to "中等风险",
        "High risk" to "高风险",
        "Very high risk" to "极高风险",
        "LOW" to "低",
        "MEDIUM" to "中",
        "HIGH" to "高",
        "VERY_HIGH" to "极高",
        "Not scored yet" to "尚未评分",
        "Checking this exit through the connection." to "正在通过当前连接检测此出口。",
        "Connect first. The exit's IP information appears here." to "请先连接。此出口的 IP 信息会显示在这里。",
        "No score came back. This exit has not been scored yet." to "未返回评分。此出口尚未评分。",
        "This exit has not been scored yet." to "此出口尚未评分。",
        "Province / City" to "省 / 市",
        "Organization / ASN" to "组织 / ASN",
        "ISP" to "ISP",
        "Hostname" to "主机名",
        "Proxy type" to "代理类型",
        "Source: Scamalytics" to "来源：Scamalytics",
        "Datacenter" to "数据中心",
        "Server" to "服务器",
        "Residential" to "住宅",
        "Residential Proxy" to "住宅代理",
        "Premium Residential IP" to "优质住宅 IP",
        "Anonymizing VPN" to "匿名 VPN",
        "Tor Exit Node" to "Tor 出口节点",
        "Public Proxy" to "公共代理",
        "Web Proxy" to "Web 代理",
        "Search Engine Robot" to "搜索引擎机器人",
        "Hosting or proxy" to "托管或代理",
        "blacklist" to "黑名单",
        "Blacklist flags" to "黑名单标记",
        "proxy" to "代理",
        "City" to "城市",
        "Country Code" to "国家代码",
        "Country Name" to "国家名称",
        "State / Province" to "州 / 省",
        "Organization Name" to "组织名称",
        "ISP Name" to "ISP 名称",
        "Session steps" to "本次连接步骤",
        "Nothing yet this session." to "本次连接暂无记录。",
        "ENTRY" to "入口",
        "LIST" to "列表",
        "TEST" to "检测",
        "POOL" to "节点池",
        "PROOF" to "验证",
        "CHAIN" to "串联",
        "CLEAN" to "纯净度",
        "NET" to "网络",
        "STATE" to "状态",
        "WARN" to "警告",
        "Already on this config" to "已在使用此配置",
        "Already on this saved exit" to "已在使用此已保存出口",
        "Bridge stalled" to "桥接卡住",
        "Bridge stalled, switching bridge" to "桥接卡住，正在切换桥接",
        "Bypass LAN on, local traffic direct" to "局域网直连已开启，本地流量直连",
        "Captive portal, waiting for login" to "强制门户，等待登录",
        "Checking busy, staying" to "检测正忙，保持当前出口",
        "Checking configs" to "正在检测配置",
        "Checking spare exits" to "正在检测备用出口",
        "Config not found" to "未找到配置",
        "Config picked for next connection" to "已选定配置，下次连接使用",
        "Connect failed" to "连接失败",
        "Connecting entry" to "正在连接入口",
        "Core failed" to "核心出错",
        "Exit already in this pool, staying" to "出口已在此节点池中，保持不变",
        "Entry died in sleep, reconnecting" to "入口在休眠时断开，正在重新连接",
        "Entry died, reconnecting" to "入口已断开，正在重新连接",
        "Entry down" to "入口已断线",
        "Entry down, reconnecting" to "入口已断线，正在重新连接",
        "Entry reconnected" to "入口已重新连接",
        "Exit pinned" to "出口已固定",
        "Exit pinned, staying" to "出口已固定，保持不变",
        "Exit removed from saved" to "已从已保存中移除出口",
        "Exit saved" to "出口已保存",
        "Exit stalled" to "出口卡住",
        "Exit stalled, giving up" to "出口卡住，放弃此出口",
        "Exit stalled, pinned" to "出口卡住，保持固定",
        "Exit stalled, switched" to "出口卡住，已切换",
        "Exit stalled, switching" to "出口卡住，正在切换",
        "Exit switched" to "出口已切换",
        "Exit unpinned" to "出口已取消固定",
        "Exit unproven, watcher checking" to "出口未经验证，监测中",
        "Fetching list" to "正在获取列表",
        "Finding next exit" to "正在寻找下一个出口",
        "Finding picked config" to "正在查找选定的配置",
        "Finding saved exit" to "正在查找已保存出口",
        "List unavailable, using cached configs" to "列表不可用，使用缓存的配置",
        "List download failed, using built-in list" to "列表下载失败，使用内置列表",
        "List fetch failed, trying the other entry road" to "获取列表失败，尝试另一条入口线路",
        "Entry road dead, trying the other entry road" to "入口线路已断，尝试另一条入口线路",
        "Entry road not carrying data" to "入口线路无法传输数据",
        "Road to Cloudflare jammed" to "到 Cloudflare 的线路拥堵",
        "Road to Cloudflare jammed, not your network" to "到 Cloudflare 的线路拥堵，不是你的网络问题",
        "Road to Cloudflare jammed, waiting" to "到 Cloudflare 的线路拥堵，等待中",
        "Entry road not carrying data, trying another gateway" to "入口线路无法传输数据，尝试另一个网关",
        "Entry road not carrying data, trying another name" to "入口线路无法传输数据，尝试另一个名称",
        "Local network proxy open without authentication" to "局域网代理已开放，无需认证",
        "Network back" to "网络已恢复",
        "Network back, reconnecting entry" to "网络已恢复，正在重新连接入口",
        "Network change not applied, watcher checking" to "网络变化未生效，监测中",
        "Network changed again, reconnecting soon" to "网络再次变化，即将重新连接",
        "Network changed, reconnected" to "网络已变化，已重新连接",
        "Network changed, reconnecting" to "网络已变化，正在重新连接",
        "Network down, waiting" to "网络已断开，等待中",
        "Checking network outside tunnel" to "正在检测隧道外的网络",
        "Network unreachable outside tunnel, waiting" to "隧道外网络不可达，等待中",
        "International network unreachable, waiting" to "国际网络不可达，等待中",
        "Network slow outside tunnel too" to "隧道外网络也很慢",
        "No answering config" to "没有有响应的配置",
        "No answering config, staying" to "没有有响应的配置，保持当前出口",
        "No configs for chosen country, checking all" to "所选国家没有配置，改为检测全部",
        "No list" to "没有列表",
        "No saved exits" to "没有已保存出口",
        "Parsing list" to "正在解析列表",
        "Picked config not answering" to "选定的配置无响应",
        "Picked config not answering, staying" to "选定的配置无响应，保持当前出口",
        "Picked config not proven, staying" to "选定的配置未经验证，保持当前出口",
        "Picked config unreadable" to "无法读取选定的配置",
        "Pin kept for next connection" to "固定保留到下次连接",
        "Pinned exit not answering" to "固定的出口无响应",
        "Pinned exit outside pool, using it" to "固定的出口不在节点池中，仍使用它",
        "Pinned exit unreadable" to "无法读取固定的出口",
        "Pool changed, checking new pool" to "节点池已变化，正在检测新节点池",
        "Previous connection still stopping" to "上一次连接仍在停止",
        "Proving exit" to "正在验证出口",
        "Raising tunnel" to "正在建立隧道",
        "Reading built-in list" to "正在读取内置列表",
        "Reading cached list" to "正在读取缓存列表",
        "Reconnect timed out" to "重新连接超时",
        "Routing data unavailable, routing off" to "分流数据不可用，分流已关闭",
        "Routing data downloading in background, routing off for now" to "分流数据正在后台下载，分流暂时关闭",
        "Routing data ready, applies on next exit switch" to "分流数据已就绪，下次切换出口时生效",
        "Saved exit not answering" to "已保存出口无响应",
        "Saved exit not answering, staying" to "已保存出口无响应，保持当前出口",
        "Saved exit not proven, staying" to "已保存出口未经验证，保持当前出口",
        "Saved exit picked for next connection" to "已选定已保存出口，下次连接使用",
        "Saved exit unreadable" to "无法读取已保存出口",
        "Settings saved, network changes apply at the next connection rebuild" to "设置已保存，网络相关更改会在下次重建连接时生效",
        "Subscription has no configs" to "订阅中没有配置",
        "Subscription not found" to "未找到订阅",
        "Switch failed, staying" to "切换失败，保持当前出口",
        "Switch unproven, staying" to "切换未经验证，保持当前出口",
        "Provisioning WARP identity" to "正在准备 WARP 身份",
        "Enrolling MASQUE key" to "正在注册 MASQUE 密钥",
        "Registering with Cloudflare" to "正在向 Cloudflare 注册",
        "Enabling WARP" to "正在启用 WARP",
        "Identity ready" to "身份已就绪",
        "Hunting for a working gateway" to "正在寻找可用的网关",
        "Opening the tunnel" to "正在打开隧道",
        "Validating tunnel" to "正在验证隧道",
        "Connecting to gateway" to "正在连接网关",
        "Trying a different name" to "尝试另一个名称",
        "Trying WireGuard" to "正在尝试 WireGuard",
        "Trying IPv6" to "正在尝试 IPv6",
        "Testing" to "正在检测",
        "Proving" to "正在验证",
        "Entry" to "入口",
        "List" to "列表",
        "Tunnel failed" to "隧道失败",
        "Bridge failed" to "桥接失败",
        "Engine error" to "引擎出错",
        "Split tunneling apps missing" to "分应用代理的应用缺失",
        "Stop" to "停止",
        "Connection status and live speeds" to "连接状态与实时速度",
        "Cached list may be stale, fetching fresh list" to "缓存列表可能已过期，正在获取新列表",
        "Checking configs from fresh list" to "正在检测新列表中的配置",
        "Entry gateway rejected, reconnecting" to "入口网关被拒绝，正在重连",
        "Fetching fresh list" to "正在获取新列表",
        "Fresh list unavailable, using built-in list" to "新列表暂不可用，使用内置列表",
        "List fetch failed, retrying" to "列表获取失败，正在重试",
    )
    private val RU: Map<String, String> = mapOf(
        "SEAMLESS CONNECTION" to "БЕСШОВНОЕ ПОДКЛЮЧЕНИЕ",
        "Connect" to "Подключить",
        "Disconnect" to "Отключить",
        "Connecting" to "Подключение",
        "Connecting. Tap to disconnect." to "Идёт подключение. Нажмите, чтобы отключить.",
        "Connected" to "Подключено",
        "Connected · country unknown" to "Подключено · страна неизвестна",
        "Not connected" to "Не подключено",
        "Failed" to "Ошибка",
        "Failed." to "Не удалось.",
        "Ready" to "Готово",
        "Ready." to "Готово.",
        "Off" to "Выкл.",
        "Next exit" to "Следующий выход",
        "Next exit. Switch to another checked exit." to "Следующий выход. Переключиться на другой проверенный выход.",
        "EXIT COUNTRY" to "СТРАНА ВЫХОДА",
        "Made with love ♥️ in Iran" to "Сделано с любовью ♥️ в Иране",
        "Exit country" to "Страна выхода",
        "Exit country. Tap to choose." to "Страна выхода. Нажмите, чтобы выбрать.",
        "Settings" to "Настройки",
        "About" to "О приложении",
        "Share proxy" to "Поделиться прокси",
        "Status. Tap for this session's steps." to "Статус. Нажмите, чтобы посмотреть шаги этой сессии.",
        "Connection status. Tap for full IP information." to "Статус подключения. Нажмите для полной информации об IP.",
        "Notifications are off, so the persistent notification cannot show. Tap to allow." to "Уведомления выключены, поэтому постоянное уведомление не показывается. Нажмите, чтобы разрешить.",
        "Notifications are off. Tap to allow the persistent notification." to "Уведомления выключены. Нажмите, чтобы разрешить постоянное уведомление.",
        "SPEED" to "СКОРОСТЬ",
        "TOTAL" to "ВСЕГО",
        "Speed" to "Скорость",
        "Total" to "Всего",
        "Traffic. Tap for speed test." to "Трафик. Нажмите для теста скорости.",
        "Traffic graph, last 60 seconds" to "График трафика за последние 60 секунд",
        "Pin this exit" to "Закрепить этот выход",
        "Pinned exit. Tap to unpin." to "Выход закреплён. Нажмите, чтобы открепить.",
        "Save this exit" to "Сохранить этот выход",
        "Saved exit. Tap to unsave." to "Выход сохранён. Нажмите, чтобы убрать из сохранённых.",
        "Current exit" to "Текущий выход",
        "Close" to "Закрыть",
        "Close sheet" to "Закрыть панель",
        "Clear" to "Чисто",
        "Add" to "Добавить",
        "Remove?" to "Удалить?",
        "Undo" to "Отменить",
        "Later" to "Позже",
        "First connection" to "Первое подключение",
        "The first tries can take longer. WayOut tests every way to find a way out, then downloads the config list and routing rules through the tunnel. One or two slow or failed first tries are normal." to "Первые попытки могут занять больше времени. WayOut проверяет все пути наружу, затем скачивает через туннель список конфигураций и правила маршрутизации. Одна-две медленные или неудачные первые попытки в начале, это нормально.",
        "Got it" to "Понятно",
        "Please wait a few seconds" to "Подождите несколько секунд",
        "Announcement" to "Объявление",
        "Open link" to "Открыть ссылку",
        "Download" to "Скачивание",
        "Upload" to "Отдача",
        "↓ Download" to "↓ Скачивание",
        "↑ Upload" to "↑ Отдача",
        "Checking..." to "Проверка...",
        "Updating..." to "Обновление...",
        ", selected" to ", выбрано",
        ", not selected" to ", не выбрано",
        "Sharing is off.\nTurn on Share on local network in Settings, then reconnect." to "Общий доступ выключен.\nВключите «Доступ по локальной сети» в настройках и переподключитесь.",
        "No local network found.\nJoin Wi-Fi or start your hotspot." to "Локальная сеть не найдена.\nПодключитесь к Wi-Fi или включите точку доступа.",
        "1. Join this phone's hotspot.\n2. Scan the QR with a proxy app.\n3. Connect in that app." to "1. Подключитесь к точке доступа этого телефона.\n2. Отсканируйте QR-код в прокси-приложении.\n3. Подключитесь в этом приложении.",
        "1. Join the same Wi-Fi as this phone.\n2. Scan the QR with a proxy app.\n3. Connect in that app." to "1. Подключитесь к той же сети Wi-Fi, что и этот телефон.\n2. Отсканируйте QR-код в прокси-приложении.\n3. Подключитесь в этом приложении.",
        ", expanded" to ", развёрнуто",
        ", collapsed" to ", свёрнуто",
        "Disable battery optimization" to "Отключить оптимизацию батареи",
        "Android can pause WayOut with the screen off, and the local network proxy stops. Set battery use to unrestricted (no restrictions)." to "Android может приостанавливать WayOut при выключенном экране, и прокси в локальной сети перестанет работать. Установите для батареи режим «Без ограничений».",
        "Language" to "Язык",
        "Language of the app. Applies when you save." to "Язык приложения. Применяется после сохранения.",
        " theme" to " тема",
        "English" to "Английский",
        "Persian" to "Персидский",
        "WARP only" to "Только WARP",
        "No exit config. Straight through WARP." to "Без выходного конфига. Напрямую через WARP.",
        "Traffic leaves through WARP alone, with no chained exit config. WARP replaces your IP with a Cloudflare IP that represents your approximate location, so the exit country cannot be chosen. Your preferred protocol is tried first, and the others follow if it cannot carry the traffic." to
            "Трафик идёт только через WARP, без цепочки выходного конфига. WARP заменяет ваш IP на IP Cloudflare, соответствующий вашему примерному местоположению, поэтому страну выхода выбрать нельзя. Предпочтительный протокол пробуется первым, а если он не сможет нести трафик, за ним последуют остальные.",
        "Preferred protocol" to "Предпочтительный протокол",
        "MASQUE h2" to "MASQUE h2",
        "MASQUE h3" to "MASQUE h3",
        "WireGuard" to "WireGuard",
        "Show WARP only options" to "Показать параметры «Только WARP»",
        "Hide WARP only options" to "Скрыть параметры «Только WARP»",
        "Gaming" to "Игры",
        "Traffic goes through WARP alone. Background refreshes wait. The road is measured with UDP, and a better protocol is tried automatically only when it measures poor." to
            "Трафик идёт только через WARP. Фоновые обновления ждут. Дорога измеряется по UDP, и лучший протокол пробуется автоматически только когда она измеряется слабой.",
        "Gaming mode" to "Игровой режим",
        "WARP UDP quality not measured yet" to "Качество UDP в WARP ещё не измерено",
        "Speed test waits until gaming ends" to "Тест скорости подождёт до конца игры",
        "Cleanness waits until gaming ends" to "Проверка чистоты подождёт до конца игры",
        "Gaming mode on" to "Игровой режим включён",
        "Gaming mode off" to "Игровой режим выключен",
        "WARP road measures poor, trying a better road" to "Дорога WARP измеряется слабой, пробуем лучшую",
        "Trying a better WARP road" to "Пробуем лучшую дорогу WARP",
        "No better WARP road found, staying on WARP" to
            "Лучшей дороги WARP не нашлось, остаёмся на WARP",
        "Automatic WARP search failed, staying on WARP" to
            "Автоматический поиск дороги WARP не удался, остаёмся на WARP",
        "Ping" to "Пинг",
        "Ping. Tap to measure." to "Пинг. Нажмите, чтобы измерить.",
        "Measuring…" to "Измерение…",
        "No reply" to "Нет ответа",
        "Done" to "Готово",
        "Already on WARP, staying" to "Уже на WARP, остаёмся",
        "Switching to WARP" to "Переход на WARP",
        "WARP connected" to "WARP подключён",
        "WARP exit proven" to "Выход WARP подтверждён",
        "No list, staying on WARP" to "Списка нет, остаёмся на WARP",
        "Switch failed, staying on WARP" to "Переход не удался, остаёмся на WARP",
        "No answering config, staying on WARP" to "Ни один конфиг не ответил, остаёмся на WARP",
        "WARP only, no next exit" to "Только WARP, следующего выхода нет",
        "Local network proxy credentials not usable, sharing refused" to
            "Учётные данные прокси локальной сети непригодны, в раздаче отказано",
        "🌐 Automatic" to "🌐 Автоматически",
        "Automatic" to "Автоматически",
        "Automatic · checked first" to "Автоматически · сначала проверяются",
        "Any country. Random order, first that answers serves." to "Любая страна. Случайный порядок, работает первый ответивший.",
        "Exits are tried in random order. The first that answers serves." to "Выходы перебираются в случайном порядке. Работает первый ответивший.",
        "⭐ Saved exits" to "⭐ Сохранённые выходы",
        "Saved exits" to "Сохранённые выходы",
        "Starred exits only, checked first" to "Только отмеченные звёздочкой, сначала проверяются",
        "Show saved exits" to "Показать сохранённые выходы",
        "Hide saved exits" to "Скрыть сохранённые выходы",
        "No saved exits yet. Tap the star on a connected exit to save it." to "Сохранённых выходов пока нет. Нажмите звёздочку у подключённого выхода, чтобы сохранить его.",
        "Use this saved exit" to "Использовать этот сохранённый выход",
        "Remove from saved exits" to "Убрать из сохранённых выходов",
        "Removed saved exit. Undo" to "Сохранённый выход удалён. Отменить",
        "Undo removing saved exit" to "Отменить удаление сохранённого выхода",
        "📚 Subscriptions" to "📚 Подписки",
        "Subscriptions" to "Подписки",
        "Your links and single configs, checked first" to "Ваши ссылки и отдельные конфиги, сначала проверяются",
        "Show subscriptions" to "Показать подписки",
        "Hide subscriptions" to "Скрыть подписки",
        "Nothing here yet. Tap + to add a subscription link, a list of configs, or a single config." to "Здесь пока пусто. Нажмите +, чтобы добавить ссылку подписки, список конфигов или отдельный конфиг.",
        "Use this subscription" to "Использовать эту подписку",
        "Update subscription" to "Обновить подписку",
        "Auto update every 12 hours" to "Автообновление каждые 12 часов",
        "Refresh" to "Обновить",
        "Auto update" to "Автообновление",
        "Remove" to "Удалить",
        "On" to "Вкл.",
        ", on" to ", включено",
        ", off" to ", выключено",
        "Auto update could not be saved" to "Не удалось сохранить автообновление",
        "Update failed, cache kept" to "Обновление не удалось, кэш сохранён",
        "That subscription has no link to update" to "У этой подписки нет ссылки для обновления",
        "Use this config" to "Использовать этот конфиг",
        "Show configs" to "Показать конфиги",
        "Hide configs" to "Скрыть конфиги",
        "Use whole subscription" to "Использовать всю подписку",
        "Use only this config" to "Использовать только этот конфиг",
        "Link kept. Auto update every 12 hours when on. Tap a config to use only that config." to
            "Ссылка сохранена. При включённом автообновлении подписка обновляется каждые 12 часов. Нажмите на конфиг, чтобы использовать только его.",
        "Pasted list. No link to update. Tap a config to use only that config." to
            "Вставленный список. Ссылки для обновления нет. Нажмите на конфиг, чтобы использовать только его.",
        "No configs in this subscription." to "В этой подписке нет конфигов.",
        "Show more configs" to "Показать ещё конфиги",
        "Removed subscription" to "Подписка удалена",
        "Removed config" to "Конфиг удалён",
        "Add subscription" to "Добавить подписку",
        "Add subscription or config" to "Добавить подписку или конфиг",
        "Subscription link or config link" to "Ссылка подписки или конфига",
        "Paste or scan a subscription link, a list of configs, or a single config." to "Вставьте или отсканируйте ссылку подписки, список конфигов или отдельный конфиг.",
        "Paste" to "Вставить",
        "Scan" to "Сканировать",
        "Paste or scan a link first." to "Сначала вставьте или отсканируйте ссылку.",
        "Clipboard is empty." to "Буфер обмена пуст.",
        "That link could not be added." to "Не удалось добавить эту ссылку.",
        "Show more countries" to "Показать ещё страны",
        "Country" to "Страна",
        "Pasted list" to "Вставленный список",
        "Subscription" to "Подписка",
        "Config" to "Конфиг",
        "Nothing was added" to "Ничего не добавлено",
        "Paste a config or subscription link first" to "Сначала вставьте ссылку конфига или подписки",
        "That config link is not readable" to "Эту ссылку конфига не удалось прочитать",
        "That link returned no supported configs" to "По этой ссылке нет поддерживаемых конфигов",
        "That paste is too large" to "Вставленный текст слишком большой",
        "Too many configs stored, remove a subscription first" to "Слишком много сохранённых конфигов, сначала удалите подписку",
        "Too many subscriptions and configs stored" to "Слишком много сохранённых подписок и конфигов",
        "Config could not be saved, storage write failed" to "Не удалось сохранить конфиг: ошибка записи в хранилище",
        "List could not be saved, storage write failed" to "Не удалось сохранить список: ошибка записи в хранилище",
        "Subscription could not be saved, storage write failed" to "Не удалось сохранить подписку: ошибка записи в хранилище",
        "Subscription removed while updating" to "Подписка удалена во время обновления",
        "No supported config found. Paste a vless, vmess, trojan, ss or hy2 link, " to "Поддерживаемый конфиг не найден. Вставьте ссылку vless, vmess, trojan, ss или hy2, ",
        "Discard changes and close" to "Отменить изменения и закрыть",
        "Save settings" to "Сохранить настройки",
        "Back to settings" to "Назад к настройкам",
        "Connection mode" to "Режим подключения",
        "VPN covers the whole phone. Proxy only serves the SOCKS proxy, no VPN. Both can share the SOCKS proxy on your local network while connected, set below. Applies on the next connection." to "VPN охватывает весь телефон. В режиме «Только прокси» работает только SOCKS-прокси, без VPN. В обоих режимах при подключении можно раздавать SOCKS-прокси по локальной сети, настройка ниже. Применяется при следующем подключении.",
        "VPN" to "VPN",
        "Proxy only" to "Только прокси",
        "Kill switch" to "Kill Switch (блокировка трафика)",
        "Blocks other apps' traffic while WayOut searches or has failed, until you retry or disconnect. Apps split tunneling leaves out stay direct. Bypass LAN is off while this is on. Captive portal sign-in is blocked too. VPN mode only." to "Блокирует трафик других приложений, пока WayOut ищет выход или после ошибки, до повторной попытки или отключения. Приложения, исключённые раздельным туннелированием, остаются напрямую. Пока это включено, локальная сеть напрямую недоступна. Вход в captive portal тоже блокируется. Только режим VPN.",
        "Always-on VPN" to "Постоянный VPN",
        "Android keeps WayOut connected and restarts it after reboot. Turn on Always-on VPN and Block connections without VPN for WayOut in Android VPN settings." to "Android удерживает WayOut подключённым и перезапускает его после перезагрузки. Включите для WayOut «Постоянный VPN» и «Блокировать подключения без VPN» в настройках VPN Android.",
        "Android keeps WayOut connected and will restart it. Turn off Always-on VPN for WayOut in Android VPN settings to disconnect." to "Android удерживает WayOut подключённым и будет перезапускать его. Чтобы отключиться, выключите «Постоянный VPN» для WayOut в настройках VPN Android.",
        "VPN settings" to "Настройки VPN",
        "Traffic blocked" to "Трафик заблокирован",
        "Retry" to "Повторить",
        "Appearance" to "Внешний вид",
        "Dark is the deep navy Obsidian. Light is the pearl Daylight. Pure black turns dark into true black, cards outlined in hairline. Under them, pick a color theme: the current look stays the default, seven accents and Material You recolor every element." to "Тёмная тема: глубокий синий Obsidian. Светлая: жемчужный Daylight. Чисто чёрная превращает тёмную в настоящий чёрный, карточки обведены тонкой линией. Ниже выберите цветовую тему: текущий вид останется по умолчанию, семь акцентов и Material You перекрасят каждый элемент.",
        "System" to "Системная",
        "Light" to "Светлая",
        "Dark" to "Тёмная",
        "Pure black" to "Чисто чёрная",
        "Color theme" to "Цветовая тема",
        " color theme" to " цветовая тема",
        "Default" to "По умолчанию",
        "Ocean teal" to "Океанская бирюза",
        "Violet nebula" to "Фиолетовая туманность",
        "Sunset copper" to "Закатная медь",
        "Forest emerald" to "Лесной изумруд",
        "Rose quartz" to "Розовый кварц",
        "Arctic blue" to "Арктический синий",
        "Amber gold" to "Янтарное золото",
        "Local network proxy" to "Прокси в локальной сети",
        "Other devices on this network, or on your hotspot, can use WayOut as their SOCKS proxy while connected. Tap the share button at the top for the QR. Applies on the next connection." to "Другие устройства в этой сети или на вашей точке доступа смогут использовать WayOut как SOCKS-прокси, пока вы подключены. Нажмите кнопку общего доступа сверху, чтобы показать QR-код. Применяется при следующем подключении.",
        "Share on local network" to "Доступ по локальной сети",
        "Require username and password" to "Требовать имя пользователя и пароль",
        "Username" to "Имя пользователя",
        "Password" to "Пароль",
        "Port" to "Порт",
        "Routing" to "Маршрутизация",
        "Bypass LAN" to "Локальная сеть напрямую",
        "Local network goes direct. Applies on the next connection." to "Локальная сеть идёт напрямую. Применяется при следующем подключении.",
        "ROUTING DATA" to "ДАННЫЕ МАРШРУТИЗАЦИИ",
        "Update routing data" to "Обновить данные маршрутизации",
        "Save settings first, then update routing data." to "Сначала сохраните настройки, затем обновите данные маршрутизации.",
        "Iran (FDeghy)" to "Иран (FDeghy)",
        "Russia (Loyalsoldier)" to "Россия (Loyalsoldier)",
        "Iran and Russia send local sites direct. Applies on the next connection." to
            "Иран и Россия отправляют местные сайты напрямую. Применится при следующем подключении.",
        "Manual bypass" to "Ручной обход",
        "One per line: an IP, a CIDR range, a domain or an SNI name. Prefixes:" to "По одному в строке: IP, диапазон CIDR, домен или имя SNI. Префиксы:",
        "A pasted URL or host:port is read as its host, and *.example.com covers subdomains. For an international domain, use its punycode form (xn--...). Blank lines, # comments and duplicates are fine." to
            "Вставленный URL или host:port читается только как хост, а *.example.com охватывает поддомены. Для международного домена пишите его punycode-форму (xn--...). Пустые строки, комментарии с # и дубли допустимы.",
        "These go direct, outside the tunnel, including any private or reserved address you add. Applies on the next connection or exit switch. Guests on your local network never use this list, and apps split tunneling leaves out already go direct. The kill switch still blocks traffic while WayOut searches or has failed." to "Это идёт напрямую, вне туннеля, включая частные и зарезервированные адреса, которые вы добавите. Применяется при следующем подключении или смене выхода. Гости вашей локальной сети никогда не используют этот список, а приложения, исключённые раздельным туннелированием, и так идут напрямую. Kill Switch по-прежнему блокирует трафик, пока WayOut ищет выход или после ошибки.",
        "No manual bypass entries" to "Ручных исключений нет",
        "Fix the invalid manual bypass lines first." to "Сначала исправьте неверные строки ручного обхода.",
        "Your entries stay on this phone and are not written to the shared log." to "Ваши записи остаются на этом телефоне и не попадают в общий журнал.",
        "Location" to "Местоположение",
        "Open Developer options" to "Открыть параметры разработчика",
        "A VPN changes where your connection appears to come from. GPS spoofing can also move this phone's GPS location while you are connected." to "VPN меняет то, откуда видно ваше подключение. Подмена GPS может также переместить GPS-местоположение телефона, пока вы подключены.",
        "While connected, WayOut can report a GPS location in your exit country, or a point you pick. It works only while connected: disconnecting restores your real location. WayOut never reads your real GPS position." to "При подключении WayOut может показывать GPS-местоположение в стране выхода или в выбранной вами точке. Работает только при подключении: при отключении возвращается настоящее местоположение. WayOut никогда не читает ваше настоящее GPS-местоположение.",
        "GPS spoofing" to "Подмена GPS",
        "Spoofed location" to "Подменённое местоположение",
        "Follow exit country" to "Следовать за страной выхода",
        "Picked point" to "Выбранная точка",
        "Latitude -90 to 90, longitude -180 to 180. A country preset fills the capital city point." to "Широта от -90 до 90, долгота от -180 до 180. Пресет страны подставляет точку столицы.",
        "Latitude" to "Широта",
        "Longitude" to "Долгота",
        "Latitude must be a number from -90 to 90." to "Широта должна быть числом от -90 до 90.",
        "Longitude must be a number from -180 to 180." to "Долгота должна быть числом от -180 до 180.",
        "Choose a country preset" to "Выбрать пресет страны",
        "Use current exit country" to "Использовать текущую страну выхода",
        "Search countries" to "Поиск стран",
        "A preset fills the capital city point of that country. You can edit the numbers after picking." to "Пресет подставляет точку столицы этой страны. После выбора числа можно изменить.",
        "Now: GPS spoofing is off." to "Сейчас: подмена GPS выключена.",
        "Now: spoofing to your picked point." to "Сейчас: подмена на выбранную точку.",
        "Now: spoofing follows the exit country:" to "Сейчас: подмена следует за страной выхода:",
        "Now: on, but WayOut is not the mock location app. Pick WayOut in Developer options." to "Сейчас: включено, но WayOut не выбран приложением фиктивного местоположения. Выберите WayOut в параметрах разработчика.",
        "Now: on, waiting for a connection." to "Сейчас: включено, ожидание подключения.",
        "Now: on, but the picked point is not valid." to "Сейчас: включено, но выбранная точка недействительна.",
        "Now: on, waiting for the exit country to be proven." to "Сейчас: включено, ожидание подтверждения страны выхода.",
        "Now: on, but no point is known for the proven exit country." to "Сейчас: включено, но для подтверждённой страны выхода нет известной точки.",
        "Now: the mock location role was taken away. Pick WayOut again in Developer options." to "Сейчас: роль фиктивного местоположения отозвана. Выберите WayOut снова в параметрах разработчика.",
        "Now: GPS spoofing failed on this phone. Your real location stands." to "Сейчас: подмена GPS на этом телефоне не удалась. Настоящее местоположение на месте.",
        "Now: on, applying." to "Сейчас: включено, применяется.",
        "Unsaved change: the tick applies it at once while connected. Closing without saving keeps the state above." to "Несохранённое изменение: галочка применяет его сразу при подключении. Закрытие без сохранения оставит состояние выше.",
        "Setup" to "Настройка",
        "Android needs Developer options on and WayOut picked as the mock location app there. On Xiaomi: Settings, Additional settings, Developer options. The picker can sit under Debugging or near the bottom, under Location." to "Android требует включённых параметров разработчика и выбора WayOut там как приложения фиктивного местоположения. На Xiaomi: Настройки, Расширенные настройки, Для разработчиков. Выбор может быть в разделе «Отладка» или внизу, в разделе «Местоположение».",
        "WayOut is the mock location app. Setup is done." to "WayOut выбран приложением фиктивного местоположения. Настройка завершена.",
        "Developer options are on. Pick WayOut as the mock location app." to "Параметры разработчика включены. Выберите WayOut приложением фиктивного местоположения.",
        "Developer options are off. Open About phone and tap Build number 7 times." to "Параметры разработчика выключены. Откройте «О телефоне» и нажмите номер сборки 7 раз.",
        "Open About phone" to "Открыть «О телефоне»",
        "Limits: every spoofed fix is marked as mock, and some apps refuse mock locations. That cannot be bypassed. Wi-Fi and mobile scanning can still place this phone: turn scanning off in system Location settings for the closest match. Some apps cache the last position." to "Ограничения: каждая подменённая точка помечена как фиктивная, и некоторые приложения отказываются от таких местоположений. Обойти это нельзя. Сканирование Wi-Fi и мобильной сети всё ещё может определить телефон: отключите сканирование в системных настройках местоположения для ближайшего результата. Некоторые приложения кэшируют последнюю позицию.",
        "GPS spoofing saved, applies while connected" to "Подмена GPS сохранена, применяется при подключении",
        "GPS spoofing turned off, real location restored" to "Подмена GPS выключена, настоящее местоположение возвращено",
        "While connected, WayOut can report a GPS location in your exit country. It works only while connected: disconnecting restores your real location. WayOut never reads your real GPS position." to "При подключении WayOut может показывать GPS-местоположение в стране выхода. Работает только при подключении: при отключении настоящее местоположение возвращается. WayOut никогда не читает ваше настоящее GPS-местоположение.",
        "Now: location is off in system settings." to "Сейчас: местоположение выключено в системных настройках.",
        "Now: GPS spoofing stands down in proxy or split tunneling mode." to "Сейчас: подмена GPS приостановлена в режиме прокси или раздельного туннелирования.",
        "Limits: every spoofed fix is marked as mock, and some apps refuse mock locations. Wi-Fi and mobile scanning and fused location can still place this phone. Force-stopping WayOut can leave the mock standing until the next open restores it; in an emergency, turn location off in system settings." to "Ограничения: каждая подменённая точка помечена как фиктивная, и некоторые приложения отказываются от таких местоположений. Сканирование Wi-Fi и мобильной сети и объединённое местоположение всё ещё могут определить телефон. Принудительная остановка WayOut может оставить фиктивное местоположение до следующего открытия; в экстренном случае выключите местоположение в системных настройках.",
        "No connections match this filter" to "Нет подключений по этому фильтру",
        "A VPN changes where your connection appears to come from. GPS spoofing can also move this phone's GPS location to your exit country while you are connected. Android needs WayOut picked as the mock location app in Developer options." to "VPN меняет то, откуда видно ваше подключение. Подмена GPS может также переместить GPS-местоположение телефона в страну выхода, пока вы подключены. Android требует выбрать WayOut приложением фиктивного местоположения в параметрах разработчика.",
        "Open mock location app selection" to "Открыть выбор приложения фиктивного местоположения",
        "Developer options are not available on this phone." to "Параметры разработчика недоступны на этом телефоне.",
        "Split tunneling" to "Раздельное туннелирование",
        "Bypass mode" to "Режим обхода",
        "Only selected apps use WayOut. Others use your network directly." to "WayOut используют только выбранные приложения. Остальные идут напрямую через вашу сеть.",
        "Selected apps skip WayOut and use your network directly." to "Выбранные приложения пропускают WayOut и идут напрямую через вашу сеть.",
        "Apps" to "Приложения",
        "No apps selected" to "Приложения не выбраны",
        "Search apps" to "Поиск приложений",
        "Loading apps" to "Загрузка приложений",
        "No apps match" to "Нет подходящих приложений",
        "Show more apps" to "Показать ещё приложения",
        "Share log" to "Поделиться журналом",
        "Share log. Addresses and destinations redacted." to "Поделиться журналом. Адреса и назначения скрыты.",
        "IPs, destinations and network name are redacted. It still holds config names, countries, timing and error text." to "IP-адреса, назначения и имя сети скрыты. Остаются имена конфигов, страны, время и текст ошибок.",
        "Unsaved settings will be discarded. Tap Share log again to continue." to "Несохранённые настройки будут отброшены. Нажмите «Поделиться журналом» ещё раз, чтобы продолжить.",
        "ABOUT WAYOUT" to "О WAYOUT",
        "PROJECT AND UPDATES" to "ПРОЕКТ И ОБНОВЛЕНИЯ",
        "PROVENANCE" to "ПРОИСХОЖДЕНИЕ",
        "Upstream" to "Исходный проект",
        "WayOut, AGPL-3.0-only, source on GitHub" to "WayOut, лицензия AGPL-3.0-only, исходники на GitHub",
        "Signing identity" to "Идентичность подписи",
        "Official WayOut signing key" to "Официальный ключ подписи WayOut",
        "Different signing identity" to "Другая идентичность подписи",
        "Build" to "Сборка",
        "Flag artwork" to "Флаги",
        "yammadev/flag-icons, MIT license" to "yammadev/flag-icons, лицензия MIT",
        "WayOut chains your configs through an Aether WARP MASQUE entry, so traffic reaches the exit config through the tunnel and never beside it. Pick a country, a saved exit, your own subscription, or let Automatic choose. The first config that answers and proves its exit serves, spares stay ready, and a stalled exit is switched without dropping the tunnel." to "WayOut пропускает ваши конфиги цепочкой через вход Aether WARP MASQUE, поэтому трафик идёт к выходному конфигу через туннель и никогда мимо него. Выберите страну, сохранённый выход, свою подписку или доверьтесь автоматическому выбору. Первый конфиг, который ответит и подтвердит свой выход, начинает работать, запасные остаются наготове, а зависший выход переключается без разрыва туннеля.",
        "GitHub" to "GitHub",
        "Source code, issues and the project page" to "Исходный код, вопросы и страница проекта",
        "Releases" to "Релизы",
        "Download the latest APKs" to "Скачать последние APK",
        "Telegram channel" to "Telegram-канал",
        "Discuss the app, report issues, request features" to "Обсуждение приложения, сообщения об ошибках, запросы функций",
        "Support Me" to "Поддержите меня",
        "Support" to "Поддержать",
        "Not now" to "Не сейчас",
        "WayOut needs your love" to "WayOut нужна ваша любовь",
        "WayOut is free and independent, made by one developer. Keeping it alive takes a lot of time and effort. If it helped you, please consider a donation." to "WayOut бесплатный и независимый, его делает один разработчик. Поддерживать проект требует много времени и сил. Если он вам помог, пожалуйста, подумайте о пожертвовании.",
        "Donation addresses are coming soon." to "Адреса для пожертвований скоро появятся здесь.",
        "Copy address" to "Скопировать адрес",
        "Address copied" to "Адрес скопирован",
        "Check the network before sending. Crypto sent on the wrong network can be lost for good." to "Перед отправкой проверьте сеть. Криптовалюта, отправленная не в ту сеть, может пропасть навсегда.",
        "Check for updates" to "Проверить обновления",
        "Check GitHub for a newer version" to "Проверить на GitHub новую версию",
        "Check now" to "Проверить сейчас",
        "Automatic update check" to "Автоматическая проверка обновлений",
        "Check on launch for a newer version" to "Проверять новую версию при запуске",
        "Off. GitHub could not be reached." to "Выкл. Не удалось связаться с GitHub.",
        "Update checks talk only to GitHub. While connected they ride the tunnel, never beside it." to "Проверка обновлений обращается только к GitHub. При подключении она идёт через туннель, никогда мимо него.",
        "Update available" to "Доступно обновление",
        "You have the latest version" to "У вас последняя версия",
        "Open release" to "Открыть релиз",
        "Update check failed." to "Не удалось проверить обновления.",
        "GitHub could not be reached." to "Не удалось связаться с GitHub.",
        "Connect first, then check again." to "Сначала подключитесь, затем проверьте снова.",
        "No tunnel running for the update" to "Туннель для обновления не запущен",
        "Tunnel not ready, try again in a moment" to "Туннель ещё не готов, попробуйте через минуту",
        "Sharing is off.\n" to "Общий доступ выключен.\n",
        "Turn on Share on local network in Settings, then reconnect." to "Включите «Доступ по локальной сети» в настройках и переподключитесь.",
        "WayOut is not connected. Connect first, then scan." to "WayOut не подключён. Сначала подключитесь, затем сканируйте.",
        "WayOut is connecting. Wait for Connected, then scan." to "WayOut подключается. Дождитесь подключения, затем сканируйте.",
        "WayOut is connected." to "WayOut подключён.",
        "WayOut is not connected. Connect first." to "WayOut не подключён. Сначала подключитесь.",
        "WayOut is connecting." to "WayOut подключается.",
        "No local network found.\n" to "Локальная сеть не найдена.\n",
        "Join Wi-Fi or start your hotspot." to "Подключитесь к Wi-Fi или включите точку доступа.",
        "1. Join the same Wi-Fi as this phone.\n" to "1. Подключитесь к той же сети Wi-Fi, что и этот телефон.\n",
        "1. Join this phone's hotspot.\n" to "1. Подключитесь к точке доступа этого телефона.\n",
        "2. Scan the QR with a proxy app.\n" to "2. Отсканируйте QR-код в прокси-приложении.\n",
        "3. Connect in that app." to "3. Подключитесь в этом приложении.",
        "Hotspot gateway " to "Шлюз точки доступа ",
        "Making QR code" to "Создание QR-кода",
        "QR code could not be made. Use the address below." to "Не удалось создать QR-код. Используйте адрес ниже.",
        "QR code for the local network proxy" to "QR-код прокси в локальной сети",
        "Scan QR code" to "Сканировать QR-код",
        "Scan QR code. Point the camera at the code." to "Сканировать QR-код. Наведите камеру на код.",
        "Ready to scan." to "Готово к сканированию.",
        "Camera permission is needed to scan." to "Для сканирования нужно разрешение на камеру.",
        "Camera could not start." to "Не удалось запустить камеру.",
        "Speed Test" to "Тест скорости",
        "Connections" to "Соединения",
        "Active" to "Активные",
        "Closed" to "Закрытые",
        "All" to "Все",
        "Just now" to "Только что",
        "No connections" to "Нет соединений",
        "Connections stay in memory only." to "Соединения хранятся только в памяти.",
        "Totals count traffic since connect. Connections stay in memory only." to
            "Итоги считают трафик с момента подключения. Соединения хранятся только в памяти.",
        "Unknown app" to "Неизвестное приложение",
        "Sent" to "Отправлено",
        "Received" to "Получено",
        "Light test" to "Лёгкий тест",
        "Light test uses up to 12 MB download and 6 MB upload, 18 MB in total." to "Лёгкий тест использует до 12 МБ на скачивание и 6 МБ на отдачу, всего 18 МБ.",
        "Start speed test" to "Запустить тест скорости",
        "Stop speed test" to "Остановить тест скорости",
        "Run speed test again" to "Запустить тест скорости ещё раз",
        "▶  Start Test" to "▶  Запустить тест",
        "▶  Test Again" to "▶  Тест ещё раз",
        "■  Stop" to "■  Стоп",
        "Exit Node" to "Выходной узел",
        "Route" to "Маршрут",
        "Chained via Aether" to "Цепочка через Aether",
        "Test Server" to "Тестовый сервер",
        "Delay" to "Задержка",
        "Jitter" to "Джиттер",
        "Measuring delay." to "Измерение задержки.",
        "Speed test failed. Check the connection and try again." to "Тест скорости не удался. Проверьте подключение и попробуйте снова.",
        "Test server refused the test." to "Тестовый сервер отклонил тест.",
        "Connect first. The test runs through the chained exit." to "Сначала подключитесь. Тест идёт через выход в цепочке.",
        "Speed gauge. Ready." to "Индикатор скорости. Готово.",
        "Special thanks to Apple, Cloudflare and Speedtest by Ookla." to "Отдельное спасибо Apple, Cloudflare и Speedtest by Ookla.",
        "Speed test servers are provided by public third parties. Special thanks to Apple, Cloudflare and Speedtest by Ookla." to "Серверы теста скорости предоставляют публичные третьи стороны. Отдельное спасибо Apple, Cloudflare и Speedtest by Ookla.",
        "IP information" to "Информация об IP",
        "IP ADDRESS" to "IP-АДРЕС",
        "SAFETY SCORE" to "ОЦЕНКА БЕЗОПАСНОСТИ",
        "Low risk" to "Низкий риск",
        "Medium risk" to "Средний риск",
        "High risk" to "Высокий риск",
        "Very high risk" to "Очень высокий риск",
        "LOW" to "НИЗКИЙ",
        "MEDIUM" to "СРЕДНИЙ",
        "HIGH" to "ВЫСОКИЙ",
        "VERY_HIGH" to "ОЧЕНЬ ВЫСОКИЙ",
        "Not scored yet" to "Ещё не оценено",
        "Checking this exit through the connection." to "Проверка этого выхода через подключение.",
        "Connect first. The exit's IP information appears here." to "Сначала подключитесь. Здесь появится информация об IP выхода.",
        "No score came back. This exit has not been scored yet." to "Оценка не пришла. Этот выход ещё не оценён.",
        "This exit has not been scored yet." to "Этот выход ещё не оценён.",
        "Province / City" to "Область / город",
        "Organization / ASN" to "Организация / ASN",
        "ISP" to "Провайдер",
        "Hostname" to "Имя хоста",
        "Proxy type" to "Тип прокси",
        "Source: Scamalytics" to "Источник: Scamalytics",
        "Datacenter" to "Дата-центр",
        "Server" to "Сервер",
        "Residential" to "Домашний",
        "Residential Proxy" to "Домашний прокси",
        "Premium Residential IP" to "Премиальный домашний IP",
        "Anonymizing VPN" to "Анонимизирующий VPN",
        "Tor Exit Node" to "Выходной узел Tor",
        "Public Proxy" to "Публичный прокси",
        "Web Proxy" to "Веб-прокси",
        "Search Engine Robot" to "Поисковый робот",
        "Hosting or proxy" to "Хостинг или прокси",
        "blacklist" to "чёрный список",
        "Blacklist flags" to "Метки чёрного списка",
        "proxy" to "прокси",
        "City" to "Город",
        "Country Code" to "Код страны",
        "Country Name" to "Название страны",
        "State / Province" to "Штат / область",
        "Organization Name" to "Название организации",
        "ISP Name" to "Название провайдера",
        "Session steps" to "Шаги сессии",
        "Nothing yet this session." to "В этой сессии пока ничего нет.",
        "ENTRY" to "ВХОД",
        "LIST" to "СПИСОК",
        "TEST" to "ТЕСТ",
        "POOL" to "ПУЛ",
        "PROOF" to "ПРОВЕРКА",
        "CHAIN" to "ЦЕПОЧКА",
        "CLEAN" to "ЧИСТОТА",
        "NET" to "СЕТЬ",
        "STATE" to "СОСТОЯНИЕ",
        "WARN" to "ВНИМАНИЕ",
        "Already on this config" to "Уже на этом конфиге",
        "Already on this saved exit" to "Уже на этом сохранённом выходе",
        "Bridge stalled" to "Мост завис",
        "Bridge stalled, switching bridge" to "Мост завис, переключаем мост",
        "Bypass LAN on, local traffic direct" to "Локальная сеть напрямую включена, локальный трафик идёт напрямую",
        "Captive portal, waiting for login" to "Captive portal, ожидание входа",
        "Checking busy, staying" to "Проверка занята, остаёмся",
        "Checking configs" to "Проверка конфигов",
        "Checking spare exits" to "Проверка запасных выходов",
        "Config not found" to "Конфиг не найден",
        "Config picked for next connection" to "Конфиг выбран для следующего подключения",
        "Connect failed" to "Подключение не удалось",
        "Connecting entry" to "Подключение входа",
        "Core failed" to "Ошибка ядра",
        "Exit already in this pool, staying" to "Выход уже в этом пуле, остаёмся",
        "Entry died in sleep, reconnecting" to "Вход умер во сне, переподключение",
        "Entry died, reconnecting" to "Вход умер, переподключение",
        "Entry down" to "Вход недоступен",
        "Entry down, reconnecting" to "Вход недоступен, переподключение",
        "Entry reconnected" to "Вход переподключён",
        "Exit pinned" to "Выход закреплён",
        "Exit pinned, staying" to "Выход закреплён, остаёмся",
        "Exit removed from saved" to "Выход убран из сохранённых",
        "Exit saved" to "Выход сохранён",
        "Exit stalled" to "Выход завис",
        "Exit stalled, giving up" to "Выход завис, сдаёмся",
        "Exit stalled, pinned" to "Выход завис, закреплён",
        "Exit stalled, switched" to "Выход завис, переключён",
        "Exit stalled, switching" to "Выход завис, переключаем",
        "Exit switched" to "Выход переключён",
        "Exit unpinned" to "Выход откреплён",
        "Exit unproven, watcher checking" to "Выход не подтверждён, наблюдатель проверяет",
        "Fetching list" to "Загрузка списка",
        "Finding next exit" to "Поиск следующего выхода",
        "Finding picked config" to "Поиск выбранного конфига",
        "Finding saved exit" to "Поиск сохранённого выхода",
        "List unavailable, using cached configs" to "Список недоступен, используем кэшированные конфиги",
        "List download failed, using built-in list" to "Не удалось скачать список, используем встроенный список",
        "List fetch failed, trying the other entry road" to "Не удалось получить список, пробуем другой путь входа",
        "Entry road dead, trying the other entry road" to "Путь входа мёртв, пробуем другой путь входа",
        "Entry road not carrying data" to "Путь входа не пропускает данные",
        "Road to Cloudflare jammed" to "Путь к Cloudflare забит",
        "Road to Cloudflare jammed, not your network" to "Путь к Cloudflare забит, дело не в вашей сети",
        "Road to Cloudflare jammed, waiting" to "Путь к Cloudflare забит, ждём",
        "Entry road not carrying data, trying another gateway" to "Путь входа не пропускает данные, пробуем другой шлюз",
        "Entry road not carrying data, trying another name" to "Путь входа не пропускает данные, пробуем другое имя",
        "Local network proxy open without authentication" to "Прокси в локальной сети открыт без аутентификации",
        "Network back" to "Сеть вернулась",
        "Network back, reconnecting entry" to "Сеть вернулась, переподключение входа",
        "Network change not applied, watcher checking" to "Смена сети не применена, наблюдатель проверяет",
        "Network changed again, reconnecting soon" to "Сеть снова изменилась, скоро переподключение",
        "Network changed, reconnected" to "Сеть изменилась, переподключено",
        "Network changed, reconnecting" to "Сеть изменилась, переподключение",
        "Network down, waiting" to "Сети нет, ждём",
        "Checking network outside tunnel" to "Проверка сети вне туннеля",
        "Network unreachable outside tunnel, waiting" to "Сеть вне туннеля недоступна, ждём",
        "International network unreachable, waiting" to "Международная сеть недоступна, ждём",
        "Network slow outside tunnel too" to "Сеть вне туннеля тоже медленная",
        "No answering config" to "Нет отвечающего конфига",
        "No answering config, staying" to "Нет отвечающего конфига, остаёмся",
        "No configs for chosen country, checking all" to "Нет конфигов для выбранной страны, проверяем все",
        "No list" to "Нет списка",
        "No saved exits" to "Нет сохранённых выходов",
        "Parsing list" to "Разбор списка",
        "Picked config not answering" to "Выбранный конфиг не отвечает",
        "Picked config not answering, staying" to "Выбранный конфиг не отвечает, остаёмся",
        "Picked config not proven, staying" to "Выбранный конфиг не подтверждён, остаёмся",
        "Picked config unreadable" to "Выбранный конфиг не читается",
        "Pin kept for next connection" to "Закрепление сохранено для следующего подключения",
        "Pinned exit not answering" to "Закреплённый выход не отвечает",
        "Pinned exit outside pool, using it" to "Закреплённый выход вне пула, используем его",
        "Pinned exit unreadable" to "Закреплённый выход не читается",
        "Pool changed, checking new pool" to "Пул изменился, проверяем новый пул",
        "Previous connection still stopping" to "Предыдущее подключение ещё останавливается",
        "Proving exit" to "Подтверждение выхода",
        "Raising tunnel" to "Поднятие туннеля",
        "Reading built-in list" to "Чтение встроенного списка",
        "Reading cached list" to "Чтение кэшированного списка",
        "Reconnect timed out" to "Время переподключения истекло",
        "Routing data unavailable, routing off" to "Данные маршрутизации недоступны, маршрутизация выключена",
        "Routing data downloading in background, routing off for now" to "Данные маршрутизации скачиваются в фоне, маршрутизация пока выключена",
        "Routing data ready, applies on next exit switch" to "Данные маршрутизации готовы, применятся при следующей смене выхода",
        "Saved exit not answering" to "Сохранённый выход не отвечает",
        "Saved exit not answering, staying" to "Сохранённый выход не отвечает, остаёмся",
        "Saved exit not proven, staying" to "Сохранённый выход не подтверждён, остаёмся",
        "Saved exit picked for next connection" to "Сохранённый выход выбран для следующего подключения",
        "Saved exit unreadable" to "Сохранённый выход не читается",
        "Settings saved, network changes apply at the next connection rebuild" to "Настройки сохранены, сетевые изменения применятся при следующей пересборке соединения",
        "Subscription has no configs" to "В подписке нет конфигов",
        "Subscription not found" to "Подписка не найдена",
        "Switch failed, staying" to "Переключение не удалось, остаёмся",
        "Switch unproven, staying" to "Переключение не подтверждено, остаёмся",
        "Provisioning WARP identity" to "Подготовка идентичности WARP",
        "Enrolling MASQUE key" to "Регистрация ключа MASQUE",
        "Registering with Cloudflare" to "Регистрация в Cloudflare",
        "Enabling WARP" to "Включение WARP",
        "Identity ready" to "Идентичность готова",
        "Hunting for a working gateway" to "Поиск рабочего шлюза",
        "Opening the tunnel" to "Открытие туннеля",
        "Validating tunnel" to "Проверка туннеля",
        "Connecting to gateway" to "Подключение к шлюзу",
        "Trying a different name" to "Пробуем другое имя",
        "Trying WireGuard" to "Пробуем WireGuard",
        "Trying IPv6" to "Пробуем IPv6",
        "Testing" to "Тестирование",
        "Proving" to "Подтверждение",
        "Entry" to "Вход",
        "List" to "Список",
        "Tunnel failed" to "Ошибка туннеля",
        "Bridge failed" to "Ошибка моста",
        "Engine error" to "Ошибка движка",
        "Split tunneling apps missing" to "Нет приложений для раздельного туннелирования",
        "Stop" to "Стоп",
        "Connection status and live speeds" to "Статус подключения и скорость в реальном времени",
        "Cached list may be stale, fetching fresh list" to "Сохранённый список мог устареть, беру свежий",
        "Checking configs from fresh list" to "Проверяю конфиги из свежего списка",
        "Entry gateway rejected, reconnecting" to "Входной шлюз отклонил соединение, переподключаюсь",
        "Fetching fresh list" to "Беру свежий список",
        "Fresh list unavailable, using built-in list" to "Свежий список недоступен, беру встроенный",
        "List fetch failed, retrying" to "Не удалось получить список, пробую ещё раз",
    )
    // Long explanations with interpolated ports, matched
    // whole and exact, ports captured. The old prefix shape
    // matched any text starting with these sentences, then
    // silently dropped whatever followed and printed blank
    // ports when the port sentence was absent. Anchored
    // whole, a wording change, an added sentence or a
    // missing port makes the pattern not match at all, and
    // the English source stands complete instead of a stale
    // translation with pieces missing.
    // Persian long explanations, exact shape above.
    private val LONG_PATTERNS: List<Pair<Regex, (MatchResult) -> String>> = listOf(
        Regex(
            """Iranian and local sites and addresses open directly, and so does BitTorrent traffic\. Ads are blocked, and UDP to port 443 is blocked\. Names for the direct sites are resolved by this phone's own DNS, directly; other names are resolved through your connection\. The rest goes through your connection\. Changes apply on the next connection or exit switch\. Limit: WayOut listens on two local SOCKS ports on this phone, (\d+) for the full connection and (\d+) for the entry alone, both with no password\. Another app that knows a port can dial it directly and skip routing, and the entry port also skips your exit config\.""",
        ) to { m ->
            "سایت‌ها و نشانی‌های ایرانی و محلی مستقیم باز می‌شوند و ترافیک BitTorrent هم همین‌طور. تبلیغات بسته‌اند و UDP روی پورت 443 هم بسته است. اسم سایت‌های مستقیم را DNS خود گوشی مستقیم حل می‌کند و اسم‌های دیگر از داخل اتصال حل می‌شوند. بقیه از اتصال شما می‌رود. تغییرات از اتصال بعدی یا تعویض خروجی بعدی اعمال می‌شوند. محدودیت: WayOut روی این گوشی دو پورت SOCKS محلی دارد، ${m.groupValues[1]} برای اتصال کامل و ${m.groupValues[2]} فقط برای ورودی، هر دو بدون رمز. برنامهٔ دیگری که پورت را بداند می‌تواند مستقیم به آن وصل شود و از مسیریابی رد شود؛ پورت ورودی از کانفیگ خروجی شما هم رد می‌شود."
        },
        Regex(
            """Choose which apps use WayOut\. Changes apply on the next connection\. Limit: WayOut listens on two local SOCKS ports on this phone, (\d+) for the full connection and (\d+) for the entry alone, both with no password\. Another app that knows a port can use it directly and skip these choices, and the entry port also skips your exit config\.""",
        ) to { m ->
            "انتخاب کنید کدام برنامه‌ها از WayOut استفاده کنند. تغییرات از اتصال بعدی اعمال می‌شوند. محدودیت: WayOut روی این گوشی دو پورت SOCKS محلی دارد، ${m.groupValues[1]} برای اتصال کامل و ${m.groupValues[2]} فقط برای ورودی، هر دو بدون رمز. برنامهٔ دیگری که پورت را بداند می‌تواند مستقیم از آن استفاده کند و از این انتخاب‌ها رد شود؛ پورت ورودی از کانفیگ خروجی شما هم رد می‌شود."
        },
    )

    // Chinese long explanations, same exact shapes.
    private val LONG_PATTERNS_ZH: List<Pair<Regex, (MatchResult) -> String>> = listOf(
        Regex(
            """Iranian and local sites and addresses open directly, and so does BitTorrent traffic\. Ads are blocked, and UDP to port 443 is blocked\. Names for the direct sites are resolved by this phone's own DNS, directly; other names are resolved through your connection\. The rest goes through your connection\. Changes apply on the next connection or exit switch\. Limit: WayOut listens on two local SOCKS ports on this phone, (\d+) for the full connection and (\d+) for the entry alone, both with no password\. Another app that knows a port can dial it directly and skip routing, and the entry port also skips your exit config\.""",
        ) to { m ->
            "伊朗和本地的网站与地址会直连，BitTorrent 流量也是。广告会被拦下，443 端口的 UDP 也会被拦。直连网站的域名由手机自己的 DNS 直接解析，其他域名在连接内解析。其余流量走你的连接。改动会在下次连接或下次切换出口时生效。限制：WayOut 在这台手机上开了两个本地 SOCKS 端口，${m.groupValues[1]} 是完整连接，${m.groupValues[2]} 只有入口，两个都没有密码。知道端口的其他应用可以直接连上，绕过分流规则；入口端口还会跳过你的出口配置。"
        },
        Regex(
            """Choose which apps use WayOut\. Changes apply on the next connection\. Limit: WayOut listens on two local SOCKS ports on this phone, (\d+) for the full connection and (\d+) for the entry alone, both with no password\. Another app that knows a port can use it directly and skip these choices, and the entry port also skips your exit config\.""",
        ) to { m ->
            "选择哪些应用走 WayOut。改动会在下次连接时生效。限制：WayOut 在这台手机上开了两个本地 SOCKS 端口，${m.groupValues[1]} 是完整连接，${m.groupValues[2]} 只有入口，两个都没有密码。知道端口的其他应用可以直接用它，绕过这里的选择；入口端口还会跳过你的出口配置。"
        },
    )

    // Russian long explanations, same exact shapes.
    private val LONG_PATTERNS_RU: List<Pair<Regex, (MatchResult) -> String>> = listOf(
        Regex(
            """Iranian and local sites and addresses open directly, and so does BitTorrent traffic\. Ads are blocked, and UDP to port 443 is blocked\. Names for the direct sites are resolved by this phone's own DNS, directly; other names are resolved through your connection\. The rest goes through your connection\. Changes apply on the next connection or exit switch\. Limit: WayOut listens on two local SOCKS ports on this phone, (\d+) for the full connection and (\d+) for the entry alone, both with no password\. Another app that knows a port can dial it directly and skip routing, and the entry port also skips your exit config\.""",
        ) to { m ->
            "Иранские и локальные сайты и адреса открываются напрямую, трафик BitTorrent тоже. Реклама блокируется, UDP на порту 443 тоже. Имена прямых сайтов разрешает DNS самого телефона напрямую, остальные разрешаются внутри соединения. Всё прочее идёт через ваше соединение. Изменения применятся при следующем подключении или следующей смене выхода. Ограничение: у WayOut на этом телефоне два локальных SOCKS-порта, ${m.groupValues[1]} для полного соединения и ${m.groupValues[2]} только для входа, оба без пароля. Другое приложение, зная порт, может подключиться напрямую и обойти маршрутизацию; входной порт обходит ещё и ваш выходной конфиг."
        },
        Regex(
            """Choose which apps use WayOut\. Changes apply on the next connection\. Limit: WayOut listens on two local SOCKS ports on this phone, (\d+) for the full connection and (\d+) for the entry alone, both with no password\. Another app that knows a port can use it directly and skip these choices, and the entry port also skips your exit config\.""",
        ) to { m ->
            "Выберите, какие приложения используют WayOut. Изменения применятся при следующем подключении. Ограничение: у WayOut на этом телефоне два локальных SOCKS-порта, ${m.groupValues[1]} для полного соединения и ${m.groupValues[2]} только для входа, оба без пароля. Другое приложение, зная порт, может пользоваться им напрямую и обойти этот выбор; входной порт обходит ещё и ваш выходной конфиг."
        },
    )

    init {
        // Long patterns join the same lookup, after the short ones.
        PATTERNS.addAll(LONG_PATTERNS)
        PATTERNS_ZH.addAll(LONG_PATTERNS_ZH)
        PATTERNS_RU.addAll(LONG_PATTERNS_RU)
    }
}
