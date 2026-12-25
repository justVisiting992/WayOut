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
 *   owner pushes it: length caps, id shape validated, links
 *   https only, broken entries skipped and a broken file
 *   ignored silently. A typo can never break connecting or
 *   trap the user in a dialogue. The body may carry the same
 *   markdown-lite styling as release notes, through the one
 *   ReleaseNotes parser; the title and link label stay plain
 *   text, HTML stays literal, and unsafe or malformed marks
 *   degrade to plain words.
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
 * - An entry may carry dismiss_delay_seconds: dismissal and
 *   every link wait until that many seconds of the dialogue
 *   standing visible have passed (the support note asks for
 *   five, so it is read instead of reflex-tapped away).
 *   Absent means no delay. The countdown road itself lives
 *   with the dialogue in MainActivity; the remaining time is
 *   kept process-global beside the preserved announcement,
 *   so rotation resumes it where it stood and never resets
 *   or extends it, and time with the app hidden does not
 *   count. Older versions ignore the field and let the entry
 *   be dismissed at once.
 * - An entry may carry action, today only "donation": it
 *   becomes a blocking pre-connect announcement. Its primary
 *   button runs the action (Support opens the donation
 *   dialogue, standing from the first second), its secondary
 *   button is Not now under the dismiss delay, and scrim and
 *   back cannot bypass either. It shows before the user
 *   connects, from the persisted cache below, and power
 *   stays blocked on the main screen and the tile until it
 *   is dismissed or the action flow it opened has closed.
 *   An action value this version does not know skips the
 *   entry whole, never a dialogue with a dead button. Plain
 *   entries keep the after-connect road and never block
 *   power. Older versions ignore the field and show the
 *   entry as a plain announcement after connecting.
 * - The fetched file is persisted whole beside the dismissed
 *   ids, so a blocking entry fetched in one session stands
 *   ready at the next launch with no fetch and no direct
 *   leak beside the tunnel. The after-connect check still
 *   fetches through the tunnel and rewrites the persisted
 *   copy; an entry first fetched while connected therefore
 *   meets the user before a later connection, never stacked
 *   over the session that fetched it.
 * - The support entry also rides bundled in the APK, merged
 *   under whatever file was last fetched: an existing user
 *   whose successful-connection count already stands at the
 *   threshold meets it before the first connection of the
 *   updated app, even though no fetch has carried the new
 *   entry to the phone yet. The counter and dismissed ids
 *   are the standing persisted ones, untouched by the
 *   update, so only dismissing this entry's own id silences
 *   it. A fetched entry with the same id overrides the
 *   bundled one whole, wording, gate, delay, action and
 *   expiry included, so the maintainer can still retire it
 *   remotely with an expired copy; removing it from the
 *   file does not withdraw the bundled seed, and a broken
 *   fetched copy is skipped at parse and leaves the seed
 *   standing.
 *
 * Sections: the Announcement value and its language fallback,
 * Announcements.check and eligibility, the pure parse and
 * bodyBlocks roads, then AnnouncementPrefs dismissal and
 * throttle storage. Invariants: check is blocking and
 * single-flight on its fetch lock, with the fetch outside
 * the cache lock, and returns at most one entry. A
 * throttled check, or a fetch the server refused, still offers
 * the in-memory queue so dismissing one entry can surface the
 * next without a refetch; a fetch that throws returns null
 * and queues nothing new. check and nextFromCache offer
 * plain entries only; blocking action entries are offered
 * through nextBlocking, from memory or the persisted copy.
 * MAX_BODY_BYTES is compared against the decoded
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
    // Seconds the dialogue must stand visible before it can
    // be dismissed or any link in it opens. 0 is no delay,
    // the shape every entry written before the field existed
    // keeps.
    val dismissDelaySeconds: Int = 0,
    // The in-app action the primary button runs, "" for a
    // plain announcement. Only ACTION_DONATION is recognized;
    // anything else skips the entry at parse time. An action
    // entry is blocking and pre-connect (see the file note),
    // and its link_url, if any, is not rendered: the action
    // button holds the primary seat.
    val action: String = "",
) {
    /** True for a blocking pre-connect action announcement. */
    val isBlocking: Boolean get() = action.isNotEmpty()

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

object Announcements {
    private const val HOST = "raw.githubusercontent.com"
    private const val PATH = "/justVisiting992/WayOut/main/announcements.json"
    private const val MAX_BODY_BYTES = 256 * 1024
    internal const val MAX_BODY_CHARS = MAX_BODY_BYTES
    private const val MAX_ENTRIES = 20
    private const val MAX_TITLE = 120
    private const val MAX_TEXT = 2000
    private const val MAX_LABEL = 60
    private const val CHECK_INTERVAL_MS = 60 * 60 * 1000L
    private const val RETRY_INTERVAL_MS = 15 * 60 * 1000L
    private val ID_SHAPE = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
    private const val MAX_BODY_LINKS = 10
    private const val MAX_LINK_LENGTH = 512
    // A threshold above this is a typo, not a gate: no honest
    // announcement waits ten thousand connections. The entry
    // is skipped as broken rather than clamped, so a typo can
    // neither show it early nor hide it forever in silence.
    const val MAX_MIN_SUCCESSFUL_CONNECTIONS = 10_000
    // A dismiss delay past a minute is a trap, not a reading
    // pause: the entry is skipped as broken rather than
    // clamped, the same typo road as the connection gate.
    const val MAX_DISMISS_DELAY_SECONDS = 60
    // The one recognized action: the primary button opens
    // the donation dialogue. A future action gets its own
    // constant and its own button road; an unrecognized
    // value skips the entry, so a file written for a newer
    // app never shows a dialogue this version cannot finish.
    const val ACTION_DONATION = "donation"

    // The bundled seed: the support entry exactly as
    // announcements.json carries it, parsed through the same
    // road as a fetched file so it can claim nothing a file
    // entry could not. A unit test holds the two copies
    // equal, so they cannot drift apart in silence.
    private val BUNDLED_JSON = """
{
 "announcements": [
  {
   "id": "2026-12-21-support-wayout",
   "title_en": "Support Me",
   "title_fa": "از من حمایت کنید",
   "title_zh": "支持我",
   "title_ru": "Поддержите меня",
   "body_en": "WayOut is free and independent, made by one developer. Keeping it alive takes a lot of time and effort. If it helped you, please consider a donation.",
   "body_fa": "WayOut رایگان و مستقل است و یک توسعه‌دهنده آن را می‌سازد. زنده نگه داشتنش وقت و تلاش زیادی می‌خواهد. اگر به کارتان آمده، لطفاً کمک مالی را در نظر بگیرید.",
   "body_zh": "WayOut 免费且独立，由一位开发者制作。维护它需要很多时间和精力。如果它帮到了你，请考虑捐赠支持。",
   "body_ru": "WayOut бесплатный и независимый, его делает один разработчик. Поддерживать проект требует много времени и сил. Если он вам помог, пожалуйста, подумайте о пожертвовании.",
   "min_successful_connections": 10,
   "dismiss_delay_seconds": 5,
   "action": "donation"
  }
 ]
}
    """.trimIndent()

    /** The bundled seed entries, parsed and validated. */
    val bundledEntries: List<Announcement> by lazy {
        parse(BUNDLED_JSON)
    }

    /**
     * Pure merge, unit-tested: bundled seed under the last
     * fetched file. A fetched entry with a bundled id
     * replaces the seed whole and takes the fetched file's
     * place in the queue; bundled entries the file does not
     * name stand after the fetched ones, newest seed last,
     * so the support note precedes older plain entries in
     * its own blocking queue and never hides behind them.
     */
    fun mergeEntries(
        bundled: List<Announcement>,
        fetched: List<Announcement>,
    ): List<Announcement> {
        val fetchedIds = fetched.map { it.id }.toSet()
        return fetched + bundled.filter { it.id !in fetchedIds }
    }

    // checkLock guards only the cached snapshot swap.
    // fetchLock serializes check() callers against each
    // other while the network fetch runs outside checkLock,
    // so nextBlocking, the power gate road, never waits
    // behind a twenty second fetch.
    private val checkLock = Any()
    private val fetchLock = Any()

    // The merged list this process stands on: the bundled
    // seed under the last fetched or persisted file, so a
    // queue drains from memory instead of refetching after
    // every dismissal, and the seed stands ready before any
    // fetch has ever landed. Null until first read, which
    // folds in the persisted copy.
    @Volatile
    private var cached: List<Announcement>? = null

    private fun standingEntries(context: Context): List<Announcement> {
        // Snapshot fast path: the volatile cached list is
        // immutable once published, so nextBlocking reads it
        // with no lock at all. Only the first load, and the
        // fetched-list swap in check, take checkLock, and a
        // first load rechecks inside it so it cannot
        // overwrite a fetched list with a stale merge.
        cached?.let { return it }
        return synchronized(checkLock) {
            cached ?: mergeEntries(
                bundledEntries,
                parse(AnnouncementPrefs.cachedBody(context)),
            ).also { cached = it }
        }
    }

    /**
     * Blocking. Run on a background thread after connecting.
     * Returns the next plain announcement to show, or null
     * for none, throttled, not connected, or anything
     * broken. A fetched file is persisted whole before
     * anything is offered, so a blocking action entry in it
     * stands ready before a later connection even if this
     * process dies first; blocking entries themselves are
     * never offered here, over the session that fetched
     * them. Never throws.
     */
    fun check(context: Context, currentVersion: String): Announcement? =
        synchronized(fetchLock) {
            runCatching {
                if (!CoreManager.isServingRunning()) return null
                val now = System.currentTimeMillis()
                if (now < AnnouncementPrefs.nextCheckMs(context)) {
                    return nextEligible(context, currentVersion, now)
                }
                // The fetch runs under fetchLock only. The
                // cached snapshot and nextBlocking stay
                // readable beside it; only the swap below
                // takes checkLock, briefly.
                val response = SocksHttp.get(
                    CoreManager.SOCKS_PORT, HOST, PATH, 20_000,
                    userAgent = "WayOut", connectTimeoutMs = 10_000,
                )
                // The session that fetched may have ended
                // while the fetch ran: its answer is not
                // offered over a dead session, not persisted
                // as if the standing session fetched it, and
                // no throttle stamp is spent on it.
                if (!CoreManager.isServingRunning()) return null
                if (response.status != 200 ||
                    response.body.length > MAX_BODY_BYTES
                ) {
                    AnnouncementPrefs.setNextCheckMs(
                        context, now + RETRY_INTERVAL_MS,
                    )
                    return nextEligible(context, currentVersion, now)
                }
                // A broken fetched file never overwrites the
                // standing cache: wrong shape, or entries
                // present with none parseable, keeps the last
                // good file and retries on the failure
                // throttle instead of silencing announcements
                // for the full check interval. A well-shaped
                // empty list is the maintainer retiring every
                // plain entry and stands.
                val fetched = parseFetched(response.body)
                if (fetched == null) {
                    AnnouncementPrefs.setNextCheckMs(
                        context, now + RETRY_INTERVAL_MS,
                    )
                    return nextEligible(context, currentVersion, now)
                }
                val persisted = AnnouncementPrefs.saveCachedBody(
                    context, response.body,
                )
                synchronized(checkLock) {
                    cached = mergeEntries(bundledEntries, fetched)
                }
                // A persist that failed must not spend the
                // full check interval claiming the blocking
                // entry stands ready at next launch when it
                // does not: retry on the failure throttle.
                AnnouncementPrefs.setNextCheckMs(
                    context,
                    now + if (persisted) {
                        CHECK_INTERVAL_MS
                    } else {
                        RETRY_INTERVAL_MS
                    },
                )
                nextEligible(
                    context, currentVersion,
                    System.currentTimeMillis(),
                )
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

    /**
     * Next eligible plain announcement from the in-memory
     * list, no fetch: the after-connect queue drain.
     */
    fun nextFromCache(context: Context, currentVersion: String): Announcement? =
        nextEligible(context, currentVersion, System.currentTimeMillis())

    /**
     * The next blocking action announcement standing ready,
     * from memory or, on a fresh process, the persisted
     * fetched file. No fetch and no network: this is the
     * pre-connect road, safe at launch and on the tile tap,
     * and it reads the successful-connection count a
     * previous session left behind. Null when none stands
     * eligible, which is also the power gate's answer.
     */
    fun nextBlocking(
        context: Context,
        currentVersion: String,
    ): Announcement? = eligible(
        // Snapshot read: no lock stands between the power
        // gate and this answer while a fetch runs.
        standingEntries(context),
        AnnouncementPrefs.dismissed(context),
        currentVersion, System.currentTimeMillis(),
        AnnouncementPrefs.successfulConnections(context),
        blocking = true,
    )

    private fun nextEligible(
        context: Context,
        currentVersion: String,
        nowMs: Long,
    ): Announcement? = eligible(
        standingEntries(context), AnnouncementPrefs.dismissed(context),
        currentVersion, nowMs,
        AnnouncementPrefs.successfulConnections(context),
        blocking = false,
    )

    /**
     * Pure selection, unit-tested: not dismissed, not expired,
     * version inside the target range, the phone's successful
     * connection count at or past the entry's own threshold,
     * newest (last in the file) first. A gated entry simply is
     * not eligible yet, so an older ungated entry behind it in
     * the queue still shows. The blocking road selects action
     * entries only, the plain road everything else, so a
     * blocking entry never surfaces over the session that
     * fetched it and a plain entry never blocks power.
     */
    fun eligible(
        entries: List<Announcement>,
        dismissed: Set<String>,
        currentVersion: String,
        nowMs: Long,
        successfulConnections: Int,
        blocking: Boolean = false,
    ): Announcement? = entries.asReversed().firstOrNull { entry ->
        entry.isBlocking == blocking &&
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
    fun parse(body: String): List<Announcement> =
        parseFetched(body) ?: emptyList()

    /**
     * Fetched-file verdict, pure and unit-tested: the parsed
     * entries when the file shape stands, null when it is
     * broken. Broken is unparseable JSON, a root that is
     * neither a list nor an object holding an announcements
     * list, or a nonempty list where no entry parses. The
     * cap keeps the newest entries: the file appends newest
     * last and selection reads newest first, so keeping the
     * first twenty made every entry past them unreachable
     * forever. The body cap bounds the scan.
     */
    fun parseFetched(body: String): List<Announcement>? {
        val array: JSONArray = runCatching {
            val trimmed = body.trim()
            if (trimmed.startsWith("[")) JSONArray(trimmed)
            else JSONObject(trimmed).optJSONArray("announcements")
                ?: return null
        }.getOrElse { return null }
        val entries = ArrayList<Announcement>()
        for (i in 0 until array.length()) {
            val entry = array.optJSONObject(i) ?: continue
            parseEntry(entry)?.let { parsed ->
                // Duplicate ids: the last copy is the
                // maintainer's newest word on that id. Two
                // standing copies queued the same dialogue
                // twice under different wording.
                entries.removeAll { it.id == parsed.id }
                entries.add(parsed)
                if (entries.size > MAX_ENTRIES) entries.removeAt(0)
            }
        }
        if (array.length() > 0 && entries.isEmpty()) return null
        return entries
    }

    /** JSON text or empty: a JSON null is the field saying nothing, never the word null shown to the user, and a number or boolean is not text either. */
    private fun optText(entry: JSONObject, key: String): String =
        (entry.opt(key) as? String).orEmpty()

    private fun parseEntry(entry: JSONObject): Announcement? {
        val id = optText(entry, "id").trim()
        if (!ID_SHAPE.matches(id)) return null
        val bodyFa = clean(optText(entry, "body_fa"), MAX_TEXT)
        val bodyEn = clean(optText(entry, "body_en"), MAX_TEXT)
        val bodyZh = clean(optText(entry, "body_zh"), MAX_TEXT)
        val bodyRu = clean(optText(entry, "body_ru"), MAX_TEXT)
        if (bodyFa.isEmpty() && bodyEn.isEmpty() &&
            bodyZh.isEmpty() && bodyRu.isEmpty()
        ) return null
        val rawLink = optText(entry, "link_url").trim()
        val link = rawLink.takeIf { isHttps(it) }.orEmpty()
        // A present but unusable link is stripped, never
        // fatal: the body still stands, only the unsafe
        // link and its labels go (established contract,
        // capsAndLinkValidation).
        val rawExpiry = optText(entry, "expires_at").trim()
        val expiresAtMs = parseExpiry(rawExpiry)
        if (rawExpiry.isNotEmpty() && expiresAtMs == null) return null
        val minVersion = clean(optText(entry, "min_version"), 32)
        val maxVersion = clean(optText(entry, "max_version"), 32)
        if ((minVersion.isNotEmpty() && !versionShape(minVersion)) ||
            (maxVersion.isNotEmpty() && !versionShape(maxVersion))
        ) {
            return null
        }
        // The connection gate: absent is no gate. A present
        // value must be a whole number inside the cap, in the
        // file's snake_case or the camelCase alias; anything
        // else (text, fraction, negative, over the cap, both
        // spellings disagreeing) makes the entry broken and
        // skipped, never silently ungated.
        val minConnections = parseWholeField(
            entry, "min_successful_connections",
            "minSuccessfulConnections",
            MAX_MIN_SUCCESSFUL_CONNECTIONS,
        ) ?: return null
        // The dismiss delay, same road: absent is no delay, a
        // present broken value skips the entry, never silently
        // undelayed.
        val dismissDelay = parseWholeField(
            entry, "dismiss_delay_seconds", "dismissDelaySeconds",
            MAX_DISMISS_DELAY_SECONDS,
        ) ?: return null
        // The action: absent or explicit null is a plain
        // announcement. A present value must name an action
        // this version recognizes, exactly; anything else
        // (another word, a number, a boolean) skips the entry
        // whole, never a dialogue whose primary button this
        // version cannot run.
        val rawAction = entry.opt("action")
            .takeIf { it != null && it != JSONObject.NULL }
        val action = when {
            rawAction == null -> ""
            rawAction is String &&
                rawAction.trim() == ACTION_DONATION -> ACTION_DONATION
            else -> return null
        }
        return Announcement(
            id = id,
            titleFa = clean(optText(entry, "title_fa"), MAX_TITLE),
            titleEn = clean(optText(entry, "title_en"), MAX_TITLE),
            bodyFa = bodyFa,
            bodyEn = bodyEn,
            linkUrl = link,
            linkLabelFa = if (link.isEmpty()) ""
            else clean(optText(entry, "link_label_fa"), MAX_LABEL),
            linkLabelEn = if (link.isEmpty()) ""
            else clean(optText(entry, "link_label_en"), MAX_LABEL),
            titleZh = clean(optText(entry, "title_zh"), MAX_TITLE),
            bodyZh = bodyZh,
            linkLabelZh = if (link.isEmpty()) ""
            else clean(optText(entry, "link_label_zh"), MAX_LABEL),
            titleRu = clean(optText(entry, "title_ru"), MAX_TITLE),
            bodyRu = bodyRu,
            linkLabelRu = if (link.isEmpty()) ""
            else clean(optText(entry, "link_label_ru"), MAX_LABEL),
            expiresAtMs = expiresAtMs,
            minVersion = minVersion,
            maxVersion = maxVersion,
            minSuccessfulConnections = minConnections,
            dismissDelaySeconds = dismissDelay,
            action = action,
        )
    }

    /**
     * Pure whole-number field parse, unit-tested through
     * parse: the connection gate and the dismiss delay share
     * it. Returns 0 when the field is absent, the value for a
     * valid one inside 0..max, and null for a present but
     * invalid one. JSON numbers arrive as Int, Long, Double
     * or BigDecimal depending on parser and shape: Android
     * org.json hands back a Double for 5.0, the desktop
     * org.json a BigDecimal. An integral value like 5.0 is
     * the same whole number a maintainer meant, a fraction is
     * not, so every Number shape is read through BigDecimal
     * and only an exact int survives.
     */
    private fun parseWholeField(
        entry: JSONObject,
        snakeName: String,
        camelName: String,
        max: Int,
    ): Int? {
        // An explicit JSON null is the field saying nothing,
        // the same as absent, not a broken value.
        val snake = entry.opt(snakeName)
            .takeIf { it != null && it != JSONObject.NULL }
        val camel = entry.opt(camelName)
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
        return value.takeIf { it in 0..max }
    }

    /**
     * The dismiss countdown arithmetic, pure and unit-tested.
     * Only time the dialogue stands visible counts: a tick
     * while the app is hidden leaves the remaining time
     * untouched, so backgrounding cannot wait the delay out,
     * and the remaining time itself is kept process-global
     * beside the preserved announcement, so recreation
     * resumes it instead of restarting the full delay.
     */
    fun tickDismissRemaining(
        remainingMs: Long,
        elapsedMs: Long,
        visible: Boolean,
    ): Long = if (!visible || elapsedMs <= 0L) {
        remainingMs.coerceAtLeast(0L)
    } else {
        (remainingMs - elapsedMs).coerceAtLeast(0L)
    }

    /**
     * Whole seconds left to show on the disabled button: any
     * part of a second still standing shows as that second,
     * so a five second delay reads 5, 4, 3, 2, 1 and only
     * then enables. Zero means the delay is spent.
     */
    fun dismissCountdownSeconds(remainingMs: Long): Int =
        if (remainingMs <= 0L) 0
        else ((remainingMs + 999L) / 1000L).toInt()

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
     * The dialogue body as markdown-lite blocks, through the
     * release notes parser: headings, bullets, numbered items,
     * bold, italic, code and https links, bare https addresses
     * included, since a plain announcement has always carried
     * its link bare in the text. Line breaks stay where the
     * body put them, so an announcement written before styling
     * existed renders with its old shape. At most
     * [MAX_BODY_LINKS] links of at most [MAX_LINK_LENGTH]
     * characters turn tappable; the rest stay plain. A body
     * that parses to no block at all, a lone horizontal rule
     * for example, falls back to its plain words rather than
     * showing an empty dialogue.
     */
    fun bodyBlocks(body: String): List<ReleaseNotes.Block> {
        val blocks = ReleaseNotes.parse(
            body,
            bareHttpsLinks = true,
            preserveLineBreaks = true,
            maxLinks = MAX_BODY_LINKS,
            maxLinkLength = MAX_LINK_LENGTH,
        )
        if (blocks.isNotEmpty() || body.isBlank()) return blocks
        return listOf(
            ReleaseNotes.Block.Paragraph(
                listOf(ReleaseNotes.Segment.Text(body.trim())),
            ),
        )
    }

    /**
     * Format controls stripped, capped. ZWNJ and
     * ZWJ survive, as in UpdateChecker: Persian words are built
     * with ZWNJ (قابلیت‌های), and stripping it fuses the word into
     * a shape no Persian reader wrote. Every other format control
     * (bidi overrides, zero-width space, BOM) still goes.
     */
    private fun clean(text: String, cap: Int): String {
        val capped = text.replace(
            Regex("[\\p{Cf}&&[^\\u200c\\u200d]]"), "",
        ).trim().take(cap)
        // A cap landing inside a surrogate pair must not
        // leave a lone high surrogate for the dialogue.
        return if (capped.isNotEmpty() && capped.last().isHighSurrogate()) {
            capped.dropLast(1).trimEnd()
        } else {
            capped
        }
    }

    /** Pure cap verdict, unit-tested through clean's shape. */
    internal fun capWithoutSplittingSurrogate(text: String, cap: Int): String {
        val capped = text.take(cap)
        return if (capped.isNotEmpty() && capped.last().isHighSurrogate()) {
            capped.dropLast(1)
        } else {
            capped
        }
    }

    private fun versionShape(version: String): Boolean =
        version.matches(
            Regex("[0-9]+(\\.[0-9]+)*(-[0-9A-Za-z.-]+)?"),
        )

    private fun isHttps(url: String): Boolean {
        if (url.length > MAX_LINK_LENGTH ||
            url.any { it.code <= 32 || it.code == 127 }
        ) {
            return false
        }
        return runCatching {
            val parsed = URL(url)
            parsed.protocol == "https" && parsed.userInfo == null &&
                parsed.host.isNotEmpty() &&
                (parsed.port == -1 || parsed.port == 443) &&
                parsed.host.none { it == '_' } &&
                (parsed.host.contains('.') ||
                    parsed.host.contains(':'))
        }.getOrDefault(false)
    }

    /**
     * expires_at is a date, shown through that date in UTC, or
     * a full instant. Anything else is null here and the
     * entry is skipped at parse, so a typo never leaves an
     * announcement standing forever by accident.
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
 * Dismissed ids, the check throttle, the successful
 * connection counter and the last fetched file whole,
 * persisted like UpdatePrefs. The persisted file is what
 * lets a blocking action entry stand ready before a
 * connection, at launch and on the tile tap, with no fetch
 * beside the tunnel; it is the public announcements file
 * verbatim, re-parsed and re-validated on every read, so a
 * corrupt copy degrades to no announcement, never a trap.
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
    private const val KEY_CACHED_BODY = "cached_body"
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
    // Dismissal read-modify-write is one step: two
    // dialogues dismissed at once must not lose one id.
    private val dismissedLock = Any()

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun dismissed(context: Context): Set<String> {
        val stored = prefs(context).safeString(KEY_DISMISSED, "").orEmpty()
        return dismissedFromStored(stored)
    }

    /**
     * Pure dismissed-tail verdict, unit-tested. Bounded
     * before splitting: only the tail that can hold the
     * kept ids is cut into lines, however large the stored
     * value arrived. A truncated tail starts mid-id, so its
     * first fragment is dropped whole: a fragment in id
     * shape must never dismiss an announcement nobody
     * dismissed.
     */
    internal fun dismissedFromStored(stored: String): Set<String> {
        val tail = stored.takeLast(MAX_DISMISSED * 129)
        val wholeLines = if (tail.length < stored.length) {
            tail.substringAfter("\n", "")
        } else {
            tail
        }
        return wholeLines.split("\n")
            .filter { it.isNotEmpty() && it.length <= 128 }
            .takeLast(MAX_DISMISSED).toSet()
    }

    fun markDismissed(context: Context, id: String) {
        // One id, parser shape only: a newline in the value
        // must never dismiss ids nobody dismissed.
        if (!id.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}"))) return
        synchronized(dismissedLock) {
            // Re-dismissing refreshes recency: the id moves
            // to the tail instead of keeping its old seat
            // and falling off the cap first.
            val kept = (dismissed(context) - id + id).toList()
                .takeLast(MAX_DISMISSED)
            // commit, not apply: a dismissal must survive
            // the process being killed right after it, or
            // the same announcement nags again next launch.
            prefs(context).edit()
                .putString(KEY_DISMISSED, kept.joinToString("\n")).commit()
        }
    }

    fun successfulConnections(context: Context): Int =
        prefs(context).safeInt(KEY_SUCCESSFUL_CONNECTIONS, 0)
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
            // Latch the generation before commit, and count
            // the step whatever commit returns: a failed
            // commit still applied the value in memory, so
            // a retry reading that value and stepping again
            // counted one session twice. The disk copy may
            // lag a kill, which undercounts by one, never
            // double counts.
            lastCountedSessionGen = sessionGen
            prefs(context).edit()
                .putInt(KEY_SUCCESSFUL_CONNECTIONS, next).commit()
            next
        }.getOrElse { 0 }
    }

    /** Pure saturation step, unit-tested. */
    fun nextCount(current: Int): Int =
        (current.coerceAtLeast(0) + 1)
            .coerceAtMost(Announcements.MAX_MIN_SUCCESSFUL_CONNECTIONS)

    fun nextCheckMs(context: Context): Long =
        prefs(context).safeLong(KEY_NEXT_CHECK, 0L)

    fun setNextCheckMs(context: Context, atMs: Long) {
        // commit: an apply lost to a kill right after a
        // fetch spent no throttle and the next connection
        // fetched again at once.
        prefs(context).edit().putLong(KEY_NEXT_CHECK, atMs).commit()
    }

    /**
     * The last fetched announcements file, verbatim, or
     * empty. A stored body past the fetch cap is no cache:
     * the parser would refuse it whole anyway, and holding
     * it only costs memory on every read.
     */
    fun cachedBody(context: Context): String =
        prefs(context).safeString(KEY_CACHED_BODY, "").orEmpty()
            .takeIf { it.length <= Announcements.MAX_BODY_CHARS }
            .orEmpty()

    /**
     * Persist a fetched file whole. commit, not apply: the
     * session that fetched a blocking entry may die before
     * the next launch, and the entry must still stand ready
     * before that launch's first connection.
     */
    fun saveCachedBody(context: Context, body: String): Boolean {
        if (body.length > Announcements.MAX_BODY_CHARS) return false
        return prefs(context).edit()
            .putString(KEY_CACHED_BODY, body).commit()
    }
}
