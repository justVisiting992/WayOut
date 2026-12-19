package app.wayout

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/**
 * The app language (user order 2026-12-13): English or Persian,
 * chosen at the very top of the settings menu and persisted in
 * the same preferences store as every other setting. On the very
 * first launch, before any manual choice exists, the primary
 * system locale decides (user order 2026-12-17): a Persian phone
 * opens in Persian, welcome dialogue included, any other phone
 * opens in English. That first-launch result is persisted, and a
 * manual choice in settings overwrites it and wins on every
 * later launch, in both directions. Persian
 * brings the Vazirmatn font, right-to-left layout and natural
 * Persian phrasing; English-origin jargon (SOCKS, VPN, QR, IP,
 * DNS, MASQUE, WARP, GitHub) stays in English script, the way
 * Persian software writes it (Hiddify and PattNG Persian strings
 * read for the tone: formal شما implied, ZWNJ compounds, کانفیگ
 * and اشتراک as everyday words, verb at the end of the sentence).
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
    private const val PREFS = "wayout_prefs"
    private const val KEY_LANGUAGE = "app_language"

    @Volatile
    var language: String = ENGLISH
        private set

    val isFa: Boolean get() = language == PERSIAN

    // ---------------------------------------------------------- language resolution and context
    // Saved manual choice wins both directions; first launch
    // follows the system locale once and persists. wrap sets
    // locale and layout direction so Persian is RTL with
    // Vazirmatn on every window, scanner and tile included.
    /**
     * Pure resolution, unit-tested: a saved manual choice always
     * wins; with none saved, the primary system language decides,
     * Persian (fa, including fa-IR and every other fa variant)
     * opens Persian, anything else opens English.
     */
    fun resolveLanguage(saved: String?, systemLanguage: String?): String {
        if (saved != null) return if (saved == PERSIAN) PERSIAN else ENGLISH
        val primary = systemLanguage?.lowercase(Locale.ROOT)
            ?.substringBefore('-')?.substringBefore('_')
        return if (primary == PERSIAN || primary == "fas") PERSIAN else ENGLISH
    }

    fun load(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_LANGUAGE, null)
        if (saved != null) {
            language = resolveLanguage(saved, null)
            return language
        }
        // First launch, no manual choice yet: the standard
        // platform road is the primary locale of the system
        // configuration locale list (Configuration.getLocales,
        // API 24 and up; the app floor is API 29). The result is
        // persisted so the first-launch language is stable, and
        // save() overwrites it the moment the user chooses.
        val locales = context.resources.configuration.locales
        val systemLanguage = if (locales.isEmpty) null else locales[0].language
        language = resolveLanguage(null, systemLanguage)
        prefs.edit().putString(KEY_LANGUAGE, language).apply()
        return language
    }

    fun save(context: Context, lang: String) {
        language = if (lang == PERSIAN) PERSIAN else ENGLISH
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_LANGUAGE, language).apply()
    }

    /**
     * Wrap a base context in the chosen locale, so layout
     * direction, resource qualifiers (values-fa theme with the
     * Vazirmatn font family) and platform country names follow
     * the in-app choice instead of the phone's language.
     */
    fun wrap(base: Context): Context {
        load(base)
        val locale = Locale(language)
        Locale.setDefault(locale)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        config.setLayoutDirection(locale)
        return base.createConfigurationContext(config)
    }

    /** Persian country name from platform locale data, complete for every ISO code. */
    fun countryName(code: String, english: String): String {
        if (!isFa) return english
        val name = Locale("", code.uppercase()).getDisplayCountry(Locale(PERSIAN))
        return if (name.isNullOrBlank() || name.equals(code, ignoreCase = true)) english else name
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
     * number. English mode passes the string through.
     */
    fun counter(text: String): String {
        if (!isFa) return text
        return "\u2066" + faNum(text).replace('.', '٫') + "\u2069"
    }

    /** Translate one displayed string; English mode and unknown strings pass through. */
    fun t(text: String): String = translate(text, isFa)

    private fun translate(text: String, persian: Boolean): String {
        if (!persian || text.isEmpty()) return text
        FA[text]?.let { return it }
        for ((pattern, build) in PATTERNS) {
            val match = pattern.matchEntire(text) ?: continue
            return build(match)
        }
        return text
    }

    /**
     * The update dialogue subtitle, its two sentences
     * translated separately: each pattern below matches one
     * whole sentence, so the joined string matched neither
     * and the Persian dialogue read the subtitle in English.
     */
    fun updateSubtitle(newVersion: String, currentVersion: String): String =
        updateSubtitle(newVersion, currentVersion, isFa)

    /** The subtitle in a named language, so tests can pin both. */
    internal fun updateSubtitle(
        newVersion: String,
        currentVersion: String,
        persian: Boolean,
    ): String =
        translate("WayOut $newVersion is on GitHub. ", persian) +
            translate("You have $currentVersion.", persian)

    // ---------------------------------------------------------- dynamic sentence patterns
    // Whole-sentence patterns rebuilt in Persian word order,
    // never word-swapped. Values inside (counts, names,
    // ports, versions) ride through; technical digits and
    // Latin jargon keep their script inside the RTL line.
    private val PATTERNS: MutableList<Pair<Regex, (MatchResult) -> String>> = mutableListOf(
        Regex("""(\d+) selected""") to { m -> "${faNum(m.groupValues[1])} برنامه انتخاب شده" },
        Regex("""(\d+) configs in list""") to { m -> "${faNum(m.groupValues[1])} کانفیگ در فهرست" },
        Regex("""(\d+) configs""") to { m -> "${faNum(m.groupValues[1])} کانفیگ" },
        Regex("""1 config""") to { "۱ کانفیگ" },
        Regex("""Show more apps \((\d+) more\)""") to { m -> "نمایش برنامه‌های بیشتر (${m.groupValues[1]} تای دیگر)" },
        Regex("""Show more countries \((\d+) more\)""") to { m -> "نمایش کشورهای بیشتر (${m.groupValues[1]} تای دیگر)" },
        Regex("""Fraud score (\d+)""") to { m -> "امتیاز تقلب ${m.groupValues[1]}" },
        Regex("""(\d+) flagged""") to { m -> "${m.groupValues[1]} مورد علامت خورده" },
        Regex("""Port must be 1 to 65535, not (\d+) or (\d+)""") to { m ->
            "پورت باید بین 1 تا 65535 باشد، به‌جز ${m.groupValues[1]} و ${m.groupValues[2]}"
        },
        Regex("""Version (.+) is available""") to { m -> "نسخهٔ ${m.groupValues[1]} آمده است" },
        Regex("""You have (.+)\.""") to { m -> "نسخهٔ شما ${m.groupValues[1]} است." },
        Regex("""WayOut (.+) is on GitHub\. ?""") to { m -> "WayOut ${m.groupValues[1]} روی GitHub منتشر شده است. " },
        Regex("""Downloads at connect\. Saved source: (.+), latest release\.""") to { m ->
            "هنگام اتصال دانلود می‌شود. منبع ذخیره‌شده: ${m.groupValues[1]}، آخرین نسخه."
        },
        Regex("""Update failed\. Data downloads at connect\. Saved source: (.+), latest release\.""") to { m ->
            "به‌روزرسانی نشد. داده‌ها هنگام اتصال دانلود می‌شوند. منبع ذخیره‌شده: ${m.groupValues[1]}، آخرین نسخه."
        },
        Regex("""Update failed\. Last update (.+)\. Saved source: (.+), latest release\.""") to { m ->
            "به‌روزرسانی نشد. آخرین به‌روزرسانی ${m.groupValues[1]} بود. منبع ذخیره‌شده: ${m.groupValues[2]}، آخرین نسخه."
        },
        Regex("""Updated (.+)\. Saved source: (.+), latest release\. Files change on update or at connect\.""") to { m ->
            "${m.groupValues[1]} به‌روز شد. منبع ذخیره‌شده: ${m.groupValues[2]}، آخرین نسخه. فایل‌ها با به‌روزرسانی یا هنگام اتصال عوض می‌شوند."
        },
        Regex("""Confirm removing (.+)""") to { m -> "«${m.groupValues[1]}» حذف شود؟" },
        Regex("""Remove (.+)""") to { m -> "حذف «${m.groupValues[1]}»" },
        Regex("""(.+), selected test provider""") to { m -> "${m.groupValues[1]}، سرور تست انتخاب‌شده" },
        Regex("""(.+), test provider""") to { m -> "${m.groupValues[1]}، سرور تست" },
        Regex("""(.+), selected test size""") to { m -> "${t(m.groupValues[1])}، اندازهٔ تست انتخاب‌شده" },
        Regex("""(.+), test size""") to { m -> "${t(m.groupValues[1])}، اندازهٔ تست" },
        Regex(
            """This size uses up to (\d+) MB download and (\d+) MB upload, (\d+) MB in total\. It runs only when you tap Start\.""",
        ) to { m ->
            "این اندازه حداکثر ${m.groupValues[1]} MB دانلود و " +
                "${m.groupValues[2]} MB آپلود مصرف می‌کند، در مجموع " +
                "${m.groupValues[3]} MB. فقط با زدن شروع اجرا می‌شود."
        },
        Regex("""(.+), expanded""") to { m -> "${t(m.groupValues[1])}، باز شده" },
        Regex("""(.+), collapsed""") to { m -> "${t(m.groupValues[1])}، بسته شده" },
        Regex("""(.+), selected""") to { m -> "${t(m.groupValues[1])}، انتخاب‌شده" },
        Regex("""(.+), not selected""") to { m -> "${t(m.groupValues[1])}، انتخاب‌نشده" },
        Regex("""Download (.+), upload (.+)\.""") to { m ->
            "دانلود ${m.groupValues[1]}، آپلود ${m.groupValues[2]}."
        },
        Regex("""Done\. Download (.+), upload (.+)\.""") to { m ->
            "تمام شد. دانلود ${m.groupValues[1]}، آپلود ${m.groupValues[2]}."
        },
        Regex("""Download (.+)\.""") to { m -> "دانلود ${m.groupValues[1]}." },
        Regex("""Upload (.+)\.""") to { m -> "آپلود ${m.groupValues[1]}." },
        Regex("""Speed gauge\. (.+)""") to { m -> "نشانگر سرعت. ${t(m.groupValues[1])}" },
        Regex("""Traffic graph, last 60 seconds\. (.+)""") to { m ->
            "نمودار ترافیک، ۶۰ ثانیهٔ گذشته. ${t(m.groupValues[1])}"
        },
        // Engine narration and status lines with values inside.
        Regex("""Downloading routing data: (.+)""") to { m -> "در حال دانلود داده‌های مسیریابی: ${m.groupValues[1]}" },
        Regex("""Exit is in ([A-Z]{2}), not ([A-Z]{2})""") to { m ->
            "خروجی در ${countryName(m.groupValues[1], m.groupValues[1])} است، نه ${countryName(m.groupValues[2], m.groupValues[2])}"
        },
        Regex("""Exit is in ([A-Z]{2}), not ([A-Z]{2}), checking next""") to { m ->
            "خروجی در ${countryName(m.groupValues[1], m.groupValues[1])} است، نه ${countryName(m.groupValues[2], m.groupValues[2])}؛ بعدی بررسی می‌شود"
        },
        Regex("""Config named ([A-Z]{2}), exit is in ([A-Z]{2})""") to { m ->
            "اسم کانفیگ ${countryName(m.groupValues[1], m.groupValues[1])} است، ولی خروجی در ${countryName(m.groupValues[2], m.groupValues[2])} است"
        },
        // Subscription add/update results.
        Regex("""Already added: (.+) \((\d+) configs\)""") to { m ->
            "«${m.groupValues[1]}» از قبل هست (${m.groupValues[2]} کانفیگ)"
        },
        Regex("""Already added: (.+)""") to { m -> "«${m.groupValues[1]}» از قبل هست" },
        Regex("""Config added: (.+)""") to { m -> "کانفیگ اضافه شد: ${m.groupValues[1]}" },
        Regex("""List added: (\d+) configs""") to { m -> "فهرست اضافه شد: ${m.groupValues[1]} کانفیگ" },
        Regex("""Subscription added: (.+) \((\d+) configs\)""") to { m ->
            "اشتراک «${m.groupValues[1]}» اضافه شد (${m.groupValues[2]} کانفیگ)"
        },
        Regex("""Subscription updated: (.+) \((\d+) configs\)""") to { m ->
            "اشتراک «${m.groupValues[1]}» به‌روز شد (${m.groupValues[2]} کانفیگ)"
        },
        Regex("""Could not fetch subscription: (.+)""") to { m -> "اشتراک گرفته نشد: ${m.groupValues[1]}" },
        Regex("""One link failed: (.+)""") to { m -> "یک لینک نشد: ${m.groupValues[1]}" },
        Regex("""Only the first (\d+) links were added""") to { m ->
            "فقط ${m.groupValues[1]} لینک اول اضافه شد"
        },
    )

    // ---------------------------------------------------------- fixed string table
    // Keyed by the English source literal the programmatic UI
    // displays. Unmapped text is user data (remarks, names,
    // labels) and shows as-is. New UI text lands here in the
    // same change, natural formal Persian, or it ships English
    // in the Persian app.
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
        "Clear" to "پاک کردن",
        "Add" to "افزودن",
        "Remove?" to "حذف شود؟",
        "Undo" to "برگردان",
        "Later" to "بعداً",
        "First connection" to "اتصال اول",
        "The first tries can take longer. WayOut tests every way to find a way out, then downloads the config list and routing rules through the tunnel. One or two slow or failed first tries are normal." to
            "تلاش‌های اول ممکن است بیشتر طول بکشند. WayOut همهٔ راه‌ها را امتحان می‌کند تا راه خروج را پیدا کند؛ بعد فهرست کانفیگ‌ها و قوانین مسیریابی را از داخل تونل دانلود می‌کند. یک یا دو تلاش اول کند یا ناموفق، طبیعی است.",
        "Got it" to "فهمیدم",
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
        "No local network found.\nJoin Wi-Fi or start your hotspot, then reopen this panel." to
            "شبکهٔ محلی پیدا نشد.\nبه Wi-Fi وصل شوید یا هات‌اسپات را روشن کنید و این صفحه را دوباره باز کنید.",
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
        "Nothing here yet. Tap + to add a subscription link or a single config." to
            "هنوز چیزی اینجا نیست. + را بزنید و لینک اشتراک یا یک کانفیگ اضافه کنید.",
        "Use this subscription" to "استفاده از این اشتراک",
        "Use this config" to "استفاده از این کانفیگ",
        "Removed subscription" to "اشتراک حذف شد",
        "Removed config" to "کانفیگ حذف شد",
        "Add subscription" to "افزودن اشتراک",
        "Add subscription or config" to "افزودن اشتراک یا کانفیگ",
        "Subscription link or config link" to "لینک اشتراک یا لینک کانفیگ",
        "Paste or scan a subscription link, or a single config link." to
            "لینک اشتراک یا یک کانفیگ را بچسبانید یا اسکن کنید.",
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
        "Global (Loyalsoldier)" to "جهانی (Loyalsoldier)",
        "Russia (runetfreedom)" to "روسیه (runetfreedom)",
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
        "WayOut chains your configs through an Aether WARP MASQUE entry, so traffic reaches the exit config through the tunnel and never beside it. Pick a country, a saved exit, your own subscription, or let Automatic choose. The first config that answers and proves its exit serves, spares stay ready, and a stalled exit is switched without dropping the tunnel." to
            "WayOut کانفیگ‌های شما را از ورودی Aether WARP MASQUE زنجیر می‌کند تا ترافیک از داخل تونل به کانفیگ خروجی برسد، نه از کنار آن. یک کشور انتخاب کنید، یا خروجی ذخیره‌شده، یا اشتراک خودتان؛ یا بگذارید حالت خودکار انتخاب کند. اولین کانفیگی که جواب بدهد و خروجی‌اش ثابت شود وصل می‌شود، خروجی‌های یدک آماده می‌مانند و اگر خروجی‌ای گیر کند، بدون قطع شدن تونل عوض می‌شود.",
        "GitHub" to "GitHub",
        "Source code, issues and the project page" to "کد منبع، گزارش اشکال و صفحهٔ پروژه",
        "Releases" to "نسخه‌ها",
        "Download the latest APKs" to "دانلود آخرین APKها",
        "Telegram channel" to "کانال تلگرام",
        "Discuss the app, report issues, request features" to
            "گفتگو دربارهٔ برنامه، گزارش اشکال و درخواست قابلیت تازه",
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
        "No local network found.\n" to "شبکهٔ محلی پیدا نشد.\n",
        "Join Wi-Fi or start your hotspot, then reopen this panel." to
            "به Wi-Fi وصل شوید یا هات‌اسپات را روشن کنید و این صفحه را دوباره باز کنید.",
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
        "Chained via Aether" to "زنجیرشده از Aether",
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
        "Reading cached list" to "در حال خواندن فهرست ذخیره‌شده",
        "Reconnect timed out" to "اتصال دوباره به سرانجام نرسید",
        "Routing data unavailable, routing off" to "داده‌های مسیریابی در دسترس نیست؛ مسیریابی خاموش است",
        "Saved exit not answering" to "خروجی ذخیره‌شده جواب نمی‌دهد",
        "Saved exit not answering, staying" to "خروجی ذخیره‌شده جواب نمی‌دهد؛ همین‌جا می‌مانیم",
        "Saved exit not proven, staying" to "خروجی ذخیره‌شده ثابت نشد؛ همین‌جا می‌مانیم",
        "Saved exit picked for next connection" to "خروجی ذخیره‌شده برای اتصال بعدی انتخاب شد",
        "Saved exit unreadable" to "خروجی ذخیره‌شده خوانا نیست",
        "Settings saved, network changes apply on next connection" to
            "تنظیمات ذخیره شد؛ تغییرات شبکه از اتصال بعدی اعمال می‌شوند",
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
    )

    // Long explanations with interpolated ports, matched by shape.
    private val LONG_PATTERNS: List<Pair<Regex, (MatchResult) -> String>> = listOf(
        Regex("""Iranian and local sites and addresses open directly.*""", RegexOption.DOT_MATCHES_ALL) to { m ->
            val ports = Regex("""ports on this phone, (\d+) for the full connection and (\d+)""")
                .find(m.value)
            val full = ports?.groupValues?.get(1) ?: ""
            val entry = ports?.groupValues?.get(2) ?: ""
            "سایت‌ها و نشانی‌های ایرانی و محلی مستقیم باز می‌شوند و ترافیک BitTorrent هم همین‌طور. تبلیغات بسته‌اند و UDP روی پورت 443 هم بسته است. اسم سایت‌های مستقیم را DNS خود گوشی مستقیم حل می‌کند و اسم‌های دیگر از داخل اتصال حل می‌شوند. بقیه از اتصال شما می‌رود. تغییرات از اتصال بعدی یا تعویض خروجی بعدی اعمال می‌شوند. محدودیت: WayOut روی این گوشی دو پورت SOCKS محلی دارد، $full برای اتصال کامل و $entry فقط برای ورودی، هر دو بدون رمز. برنامهٔ دیگری که پورت را بداند می‌تواند مستقیم به آن وصل شود و از مسیریابی رد شود؛ پورت ورودی از کانفیگ خروجی شما هم رد می‌شود."
        },
        Regex("""Choose which apps use WayOut\..*""", RegexOption.DOT_MATCHES_ALL) to { m ->
            val ports = Regex("""ports on this phone, (\d+) for the full connection and (\d+)""")
                .find(m.value)
            val full = ports?.groupValues?.get(1) ?: ""
            val entry = ports?.groupValues?.get(2) ?: ""
            "انتخاب کنید کدام برنامه‌ها از WayOut استفاده کنند. تغییرات از اتصال بعدی اعمال می‌شوند. محدودیت: WayOut روی این گوشی دو پورت SOCKS محلی دارد، $full برای اتصال کامل و $entry فقط برای ورودی، هر دو بدون رمز. برنامهٔ دیگری که پورت را بداند می‌تواند مستقیم از آن استفاده کند و از این انتخاب‌ها رد شود؛ پورت ورودی از کانفیگ خروجی شما هم رد می‌شود."
        },
    )

    init {
        // Long patterns join the same lookup, after the short ones.
        PATTERNS.addAll(LONG_PATTERNS)
    }
}
