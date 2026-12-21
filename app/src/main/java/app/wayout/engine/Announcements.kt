// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.net.URL
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Announcements (user order 2026-12-17): the maintainer pushes a
 * message by editing announcements.json in the WayOut repo and
 * pushing; installed apps pick it up after connecting and show
 * it once, in a dialogue like the welcome dialogue. No release
 * needed to announce, and the file is public, so anyone can read
 * exactly what was announced and when. Only the repo owner can
 * push, so nobody else can inject one.
 *
 * Roads, copied from the update checker and adapted at the
 * seams (named adaptations):
 * - The check runs only while serving runs, through the serving
 *   SOCKS with SocksHttp, the domain-target tunnel road. Never
 *   direct: an announcement is not worth a leak beside the
 *   tunnel, and raw GitHub is not reliably reachable direct
 *   from Iran anyway. Not connected means no check and no
 *   throttle stamp, so the next connection asks.
 * - Throttled to one fetch an hour, fifteen minutes after a
 *   failed fetch, so reconnects never hammer GitHub and the
 *   background stays subordinate to live traffic.
 * - The remote file is untrusted input even though only the
 *   owner pushes it: plain text only, length caps, id shape
 *   validated, links https only, broken entries skipped and a
 *   broken file ignored silently. A typo can never break
 *   connecting or trap the user in a dialogue.
 * - Shown once per id: dismissal by button, link, scrim or
 *   back all remember the id. Expiry and version targeting are
 *   honored before anything shows. Several eligible entries
 *   queue one at a time, newest (last in the file) first,
 *   never stacked dialogues.
 * - An entry may carry min_successful_connections: it stays
 *   hidden until the phone has that many successful proven
 *   connections (the Telegram invite asks for five, so a new
 *   user is not greeted with a channel pitch at the first
 *   connection; the number lives in the file, never in code,
 *   and the app recognizes the field for any entry). Absent
 *   means no gate. The counter is the app's own persistent
 *   count of proven connections, one per session, recorded
 *   by Engine on the only road to CONNECTED; failed tries,
 *   exit switches and in-session recovery never add to it.
 *   Eligibility reads the counter at check time, so the
 *   connection that reaches the threshold can show the entry
 *   in that same connection, throttle or not, from cache.
 *   Older app versions ignore the unknown field and show the
 *   entry at once; the gate binds only versions that know it.
 *
 * Sections: the Announcement value and its language fallback,
 * Announcements.check and eligibility, the pure parse and
 * bodyLinks roads, then AnnouncementPrefs dismissal and
 * throttle storage. Invariants: check is blocking and
 * single-flight on its lock and returns at most one entry. A
 * throttled check, or a fetch the server refused, still offers
 * the in-memory queue so dismissing one entry can surface the
 * next without a refetch; a fetch that throws returns null
 * and queues nothing new.
 * The cache is process memory only; a restart refetches after
 * connecting. MAX_BODY_BYTES is compared against the decoded
 * body length in characters, with SocksHttp's byte cap as the
 * outer bound, so it is a junk guard, not an exact byte budget.
 */
data class Announcement(
    val id: String,
    val titleFa: String,
    val titleEn: String,
    val bodyFa: String,
    val bodyEn: String,
    val linkUrl: String,
    val linkLabelFa: String,
    val linkLabelEn: String,
    val titleZh: String = "",
    val bodyZh: String = "",
    val linkLabelZh: String = "",
    val titleRu: String = "",
    val bodyRu: String = "",
    val linkLabelRu: String = "",
    val expiresAtMs: Long?,
    val minVersion: String,
    val maxVersion: String,
    // Successful proven connections the phone must have
    // before this entry may show. 0 is no gate, the shape
    // every entry written before the field existed keeps.
    val minSuccessfulConnections: Int = 0,
) {
    // Language fallback, one road for title, body and label:
    // the asked language first, then English, then Persian,
    // then Chinese, then Russian, first nonempty wins. An
    // announcement written in one language still shows in
    // every app language instead of vanishing.
    private fun pick(lang: String, fa: String, en: String, zh: String, ru: String): String {
        val ordered = when (lang) {
            "fa" -> listOf(fa, en, zh, ru)
            "zh" -> listOf(zh, en, fa, ru)
            "ru" -> listOf(ru, en, fa, zh)
            else -> listOf(en, fa, zh, ru)
        }
        return ordered.firstOrNull { it.isNotEmpty() }.orEmpty()
    }

    fun title(lang: String): String = pick(lang, titleFa, titleEn, titleZh, titleRu)
    fun body(lang: String): String = pick(lang, bodyFa, bodyEn, bodyZh, bodyRu)
    fun linkLabel(lang: String): String =
        pick(lang, linkLabelFa, linkLabelEn, linkLabelZh, linkLabelRu)

    // Boolean roads kept for older callers and tests.
    fun title(isFa: Boolean): String = title(if (isFa) "fa" else "en")
    fun body(isFa: Boolean): String = body(if (isFa) "fa" else "en")
    fun linkLabel(isFa: Boolean): String = linkLabel(if (isFa) "fa" else "en")
}

/** One https link found in an announcement body, by character range. */
data class AnnouncementBodyLink(
    val start: Int,
    val end: Int,
    val url: String,
)

object Announcements {
    private const val HOST = "raw.githubusercontent.com"
    private const val PATH = "/justVisiting992/WayOut/main/announcements.json"
    private const val MAX_BODY_BYTES = 256 * 1024
    private const val MAX_ENTRIES = 20
    private const val MAX_TITLE = 120
    private const val MAX_TEXT = 2000
    private const val MAX_LABEL = 60
    private const val CHECK_INTERVAL_MS = 60 * 60 * 1000L
    private const val RETRY_INTERVAL_MS = 15 * 60 * 1000L
    private val ID_SHAPE = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
    private val BODY_LINK = Regex(
        "https://[^\\s<>\"'`]+", RegexOption.IGNORE_CASE,
    )
    private const val MAX_BODY_LINKS = 10
    private const val MAX_LINK_LENGTH = 512
    // A threshold above this is a typo, not a gate: no honest
    // announcement waits ten thousand connections. The entry
    // is skipped as broken rather than clamped, so a typo can
    // neither show it early nor hide it forever in silence.
    const val MAX_MIN_SUCCESSFUL_CONNECTIONS = 10_000

    private val checkLock = Any()

    // The last parsed list this process fetched, so a queue of
    // announcements drains from memory instead of refetching
    // after every dismissal.
    @Volatile
    private var cached: List<Announcement> = emptyList()

    /**
     * Blocking. Run on a background thread after connecting.
     * Returns the next announcement to show, or null for none,
     * throttled, not connected, or anything broken. Never throws.
     */
    fun check(context: Context, currentVersion: String): Announcement? =
        synchronized(checkLock) {
            runCatching {
                if (!CoreManager.isServingRunning()) return null
                val now = System.currentTimeMillis()
                if (now < AnnouncementPrefs.nextCheckMs(context)) {
                    return nextEligible(context, currentVersion, now)
                }
                val response = SocksHttp.get(
                    CoreManager.SOCKS_PORT, HOST, PATH, 20_000,
                    userAgent = "WayOut", connectTimeoutMs = 10_000,
                )
                if (response.status != 200 ||
                    response.body.length > MAX_BODY_BYTES
                ) {
                    AnnouncementPrefs.setNextCheckMs(
                        context, now + RETRY_INTERVAL_MS,
                    )
                    return nextEligible(context, currentVersion, now)
                }
                cached = parse(response.body)
                AnnouncementPrefs.setNextCheckMs(
                    context, now + CHECK_INTERVAL_MS,
                )
                nextEligible(context, currentVersion, now)
            }.getOrElse {
                runCatching {
                    AnnouncementPrefs.setNextCheckMs(
                        context,
                        System.currentTimeMillis() + RETRY_INTERVAL_MS,
                    )
                }
                null
            }
        }

    /** Next eligible from the in-memory list, no fetch. */
    fun nextFromCache(context: Context, currentVersion: String): Announcement? =
        nextEligible(context, currentVersion, System.currentTimeMillis())

    private fun nextEligible(
        context: Context,
        currentVersion: String,
        nowMs: Long,
    ): Announcement? = eligible(
        cached, AnnouncementPrefs.dismissed(context), currentVersion, nowMs,
        AnnouncementPrefs.successfulConnections(context),
    )

    /**
     * Pure selection, unit-tested: not dismissed, not expired,
     * version inside the target range, the phone's successful
     * connection count at or past the entry's own threshold,
     * newest (last in the file) first. A gated entry simply is
     * not eligible yet, so an older ungated entry behind it in
     * the queue still shows, and the gated one surfaces on the
     * connection that reaches its threshold.
     */
    fun eligible(
        entries: List<Announcement>,
        dismissed: Set<String>,
        currentVersion: String,
        nowMs: Long,
        successfulConnections: Int,
    ): Announcement? = entries.asReversed().firstOrNull { entry ->
        entry.id !in dismissed &&
            successfulConnections >= entry.minSuccessfulConnections &&
            (entry.expiresAtMs == null || nowMs < entry.expiresAtMs) &&
            (entry.minVersion.isEmpty() ||
                !UpdateChecker.isNewer(entry.minVersion, currentVersion)) &&
            (entry.maxVersion.isEmpty() ||
                !UpdateChecker.isNewer(currentVersion, entry.maxVersion))
    }

    /**
     * Pure parse, unit-tested. The documented shape is an object
     * with an announcements list; a bare list is accepted too.
     * Broken entries are skipped, never fatal.
     */
    fun parse(body: String): List<Announcement> {
        val array: JSONArray = runCatching {
            val trimmed = body.trim()
            if (trimmed.startsWith("[")) JSONArray(trimmed)
            else JSONObject(trimmed).optJSONArray("announcements")
                ?: JSONArray()
        }.getOrDefault(JSONArray())
        val entries = ArrayList<Announcement>()
        for (i in 0 until minOf(array.length(), MAX_ENTRIES)) {
            val entry = array.optJSONObject(i) ?: continue
            parseEntry(entry)?.let { entries.add(it) }
        }
        return entries
    }

    private fun parseEntry(entry: JSONObject): Announcement? {
        val id = entry.optString("id").trim()
        if (!ID_SHAPE.matches(id)) return null
        val bodyFa = clean(entry.optString("body_fa"), MAX_TEXT)
        val bodyEn = clean(entry.optString("body_en"), MAX_TEXT)
        val bodyZh = clean(entry.optString("body_zh"), MAX_TEXT)
        val bodyRu = clean(entry.optString("body_ru"), MAX_TEXT)
        if (bodyFa.isEmpty() && bodyEn.isEmpty() &&
            bodyZh.isEmpty() && bodyRu.isEmpty()
        ) return null
        val link = entry.optString("link_url").trim()
            .takeIf { isHttps(it) }.orEmpty()
        // The connection gate: absent is no gate. A present
        // value must be a whole number inside the cap, in the
        // file's snake_case or the camelCase alias; anything
        // else (text, fraction, negative, over the cap, both
        // spellings disagreeing) makes the entry broken and
        // skipped, never silently ungated.
        val minConnections = parseMinSuccessfulConnections(entry)
            ?: return null
        return Announcement(
            id = id,
            titleFa = clean(entry.optString("title_fa"), MAX_TITLE),
            titleEn = clean(entry.optString("title_en"), MAX_TITLE),
            bodyFa = bodyFa,
            bodyEn = bodyEn,
            linkUrl = link,
            linkLabelFa = if (link.isEmpty()) ""
            else clean(entry.optString("link_label_fa"), MAX_LABEL),
            linkLabelEn = if (link.isEmpty()) ""
            else clean(entry.optString("link_label_en"), MAX_LABEL),
            titleZh = clean(entry.optString("title_zh"), MAX_TITLE),
            bodyZh = bodyZh,
            linkLabelZh = if (link.isEmpty()) ""
            else clean(entry.optString("link_label_zh"), MAX_LABEL),
            titleRu = clean(entry.optString("title_ru"), MAX_TITLE),
            bodyRu = bodyRu,
            linkLabelRu = if (link.isEmpty()) ""
            else clean(entry.optString("link_label_ru"), MAX_LABEL),
            expiresAtMs = parseExpiry(entry.optString("expires_at").trim()),
            minVersion = clean(entry.optString("min_version"), 32),
            maxVersion = clean(entry.optString("max_version"), 32),
            minSuccessfulConnections = minConnections,
        )
    }

    /**
     * Pure gate parse, unit-tested through parse. Returns 0
     * for no gate, the threshold for a valid value, and null
     * for a present but invalid one. JSON numbers arrive as
     * Int, Long, Double or BigDecimal depending on parser and
     * shape: Android org.json hands back a Double for 5.0,
     * the desktop org.json a BigDecimal. An integral value
     * like 5.0 is the same whole number a maintainer meant,
     * a fraction is not, so every Number shape is read
     * through BigDecimal and only an exact int survives.
     */
    private fun parseMinSuccessfulConnections(entry: JSONObject): Int? {
        // An explicit JSON null is the field saying nothing,
        // the same as absent, not a broken value.
        val snake = entry.opt("min_successful_connections")
            .takeIf { it != null && it != JSONObject.NULL }
        val camel = entry.opt("minSuccessfulConnections")
            .takeIf { it != null && it != JSONObject.NULL }
        if (snake == null && camel == null) return 0
        val snakeValue = snake?.let { wholeNumber(it) }
        val camelValue = camel?.let { wholeNumber(it) }
        if (snake != null && snakeValue == null) return null
        if (camel != null && camelValue == null) return null
        if (snakeValue != null && camelValue != null &&
            snakeValue != camelValue
        ) return null
        val value = snakeValue ?: camelValue ?: return 0
        return value.takeIf { it in 0..MAX_MIN_SUCCESSFUL_CONNECTIONS }
    }

    private fun wholeNumber(raw: Any): Int? {
        if (raw !is Number) return null
        // NaN and infinities fail the BigDecimal read and
        // land null, as a broken value should. The range
        // check runs before intValueExact so a huge exponent
        // like 1e999999999 is refused by comparison, never
        // expanded into a giant integer first.
        val decimal = runCatching { BigDecimal(raw.toString()) }
            .getOrNull() ?: return null
        if (decimal < BigDecimal(Int.MIN_VALUE) ||
            decimal > BigDecimal(Int.MAX_VALUE)
        ) return null
        return runCatching { decimal.intValueExact() }.getOrNull()
    }

    /**
     * Pure link detection for the dialogue body, unit-tested.
     * Only https URLs become clickable, never http, javascript,
     * file or any other scheme, and never a URL carrying user
     * info. Sentence punctuation stuck to the end of a link in
     * prose is trimmed back out of the clickable range. The
     * body itself stays plain text: no HTML is ever parsed.
     */
    fun bodyLinks(body: String): List<AnnouncementBodyLink> {
        val links = ArrayList<AnnouncementBodyLink>()
        for (match in BODY_LINK.findAll(body)) {
            if (links.size >= MAX_BODY_LINKS) break
            var end = match.range.last + 1
            while (end > match.range.first &&
                body[end - 1] in ".,;:!?؟،…"
            ) {
                end--
            }
            // A closing bracket that the link never opened is
            // prose punctuation, not part of the address.
            while (end > match.range.first &&
                body[end - 1] in ")]}" &&
                body.substring(match.range.first, end)
                    .count { it == '(' || it == '[' || it == '{' } <
                body.substring(match.range.first, end)
                    .count { it == ')' || it == ']' || it == '}' }
            ) {
                end--
            }
            val url = body.substring(match.range.first, end)
            if (url.length <= MAX_LINK_LENGTH && isHttps(url) &&
                runCatching { URL(url).host.contains('.') }
                    .getOrDefault(false)
            ) {
                links.add(
                    AnnouncementBodyLink(match.range.first, end, url),
                )
            }
        }
        return links
    }

    /**
     * Plain text only: format controls stripped, capped. ZWNJ and
     * ZWJ survive, as in UpdateChecker: Persian words are built
     * with ZWNJ (قابلیت‌های), and stripping it fuses the word into
     * a shape no Persian reader wrote. Every other format control
     * (bidi overrides, zero-width space, BOM) still goes.
     */
    private fun clean(text: String, cap: Int): String =
        text.replace(Regex("[\\p{Cf}&&[^\\u200c\\u200d]]"), "").trim().take(cap)

    private fun isHttps(url: String): Boolean = runCatching {
        val parsed = URL(url)
        parsed.protocol == "https" && parsed.userInfo == null &&
            parsed.host.isNotEmpty()
    }.getOrDefault(false)

    /**
     * expires_at is a date, shown through that date in UTC, or
     * a full instant. Anything else reads as no expiry, so a
     * typo never hides an announcement early or forever.
     */
    fun parseExpiry(text: String): Long? {
        if (text.isEmpty()) return null
        runCatching { return Instant.parse(text).toEpochMilli() }
        return runCatching {
            LocalDate.parse(text).plusDays(1)
                .atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        }.getOrNull()
    }
}

/**
 * Dismissed ids, the check throttle and the successful
 * connection counter, persisted like UpdatePrefs.
 *
 * The counter starts at zero when this version first runs:
 * no earlier version recorded connections, so there is no
 * honest number to migrate from, and inventing one from
 * side evidence (a cache file, a dismissed id) would guess
 * at a fact. An existing user who already dismissed an
 * entry stays dismissed whatever the counter says; one who
 * has not seen a gated entry yet meets it after that many
 * further proven connections, the same rule a new user gets.
 * The count saturates at the largest threshold the parser
 * accepts, so it never overflows and never needs resetting.
 */
object AnnouncementPrefs {
    private const val PREFS = "announcements"
    private const val KEY_DISMISSED = "dismissed_ids"
    private const val KEY_NEXT_CHECK = "next_check_ms"
    private const val KEY_SUCCESSFUL_CONNECTIONS =
        "successful_connections"
    private const val MAX_DISMISSED = 200

    // The session generation last counted, process memory
    // only: generations restart with the process, so a
    // persisted generation could collide with a fresh one
    // and skip a real connection. One count per session is
    // the rule; exit switches, handovers and entry recovery
    // inside a session re-enter CONNECTED under the same
    // generation and must not recount, while a user
    // disconnect and reconnect claims a new generation and
    // counts again. A sticky restart after process death is
    // a new proven connection and counts as one.
    @Volatile
    private var lastCountedSessionGen = Int.MIN_VALUE
    private val countLock = Any()

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun dismissed(context: Context): Set<String> =
        prefs(context).getString(KEY_DISMISSED, "").orEmpty()
            .split("\n").filter { it.isNotEmpty() }.toSet()

    fun markDismissed(context: Context, id: String) {
        val kept = (dismissed(context) + id).toList()
            .takeLast(MAX_DISMISSED)
        // commit, not apply: a dismissal must survive the
        // process being killed right after it, or the same
        // announcement nags again next launch.
        prefs(context).edit()
            .putString(KEY_DISMISSED, kept.joinToString("\n")).commit()
    }

    fun successfulConnections(context: Context): Int =
        prefs(context).getInt(KEY_SUCCESSFUL_CONNECTIONS, 0)
            .coerceIn(0, Announcements.MAX_MIN_SUCCESSFUL_CONNECTIONS)

    /**
     * Records one successful proven connection for a session,
     * at most once per session generation, and returns the
     * standing count. Called by Engine on the only road to
     * CONNECTED, never on a failed or unproven try. commit,
     * not apply: the connection that reaches a threshold
     * must still be counted if the process dies right after,
     * or the dialogue waits for one connection too many.
     * Never throws into the connect road.
     */
    fun recordSuccessfulConnection(
        context: Context,
        sessionGen: Int,
    ): Int = synchronized(countLock) {
        runCatching {
            val current = successfulConnections(context)
            if (sessionGen == lastCountedSessionGen) return current
            val next = nextCount(current)
            if (next == current) {
                lastCountedSessionGen = sessionGen
                return current
            }
            val saved = prefs(context).edit()
                .putInt(KEY_SUCCESSFUL_CONNECTIONS, next).commit()
            if (saved) lastCountedSessionGen = sessionGen
            if (saved) next else current
        }.getOrElse { 0 }
    }

    /** Pure saturation step, unit-tested. */
    fun nextCount(current: Int): Int =
        (current.coerceAtLeast(0) + 1)
            .coerceAtMost(Announcements.MAX_MIN_SUCCESSFUL_CONNECTIONS)

    fun nextCheckMs(context: Context): Long =
        prefs(context).getLong(KEY_NEXT_CHECK, 0L)

    fun setNextCheckMs(context: Context, atMs: Long) {
        prefs(context).edit().putLong(KEY_NEXT_CHECK, atMs).apply()
    }
}
