// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Update checker, copied from HWA Converter's UpdateChecker.kt and
 * adapted at the seams (named adaptations):
 * - Repository is justVisiting992/WayOut, User-Agent WayOut.
 * - No coroutines in WayOut: check() is blocking, callers run it on
 *   a background thread.
 * - Network road: HWA talks direct, its app has no tunnel. WayOut
 *   is excluded from its own VPN, so a direct socket would leak
 *   beside a live tunnel. While serving runs the check rides the
 *   serving SOCKS, while only the entry runs it rides the Aether
 *   SOCKS, and direct is used only while the engine is off or
 *   failed. A live engine with no SOCKS ready refuses the check
 *   instead of leaking. The tunnel roads ride SocksHttp, the
 *   app's domain-target SOCKS road, never HttpURLConnection over
 *   a SOCKS proxy: that road may resolve the GitHub host on the
 *   phone first, leaking the query beside the tunnel.
 * - Result carries the release page and the APK asset for
 *   this phone's primary ABI only, exactly: no downgrade to
 *   a lesser ABI the phone also runs (an arm64 phone is never
 *   handed the armv7 APK), no universal or unnamed APK. When
 *   no exact asset exists, x86 phones included, the APK fields
 *   stay empty and the caller opens the release page instead.
 *   Opening or downloading is the caller's road; no in-app
 *   installer yet.
 * - Bounds and retry (user order, 2026-12-21): every road
 *   is bounded by UpdateCheckPolicy, direct inside one
 *   10 s total deadline and the tunnel inside 20 s, on a
 *   background thread, so checking never jams the main
 *   connect. The caller owns the session shape: a failed,
 *   refused or aborted launch check arms one retry behind
 *   live traffic once connected, and the legacy network-off
 *   memory gates nothing ever again.
 * - Beta channel (user ruling, 2026-12-13): releases are tagged
 *   beta and marked prerelease on GitHub, and the checker must
 *   still see them. HWA reads /releases/latest, which by GitHub
 *   design returns only the newest non-draft, non-prerelease
 *   release, so a beta would be invisible forever. WayOut reads
 *   the releases list instead, which includes prereleases, and
 *   picks the highest version among the newest published
 *   releases. Drafts never count. When a stable release ships
 *   it orders above its betas by the same comparison, so no
 *   channel switch is needed later.
 *
 * The GitHub answer is remote input: the body is capped, drafts
 * and empty tags are skipped, release and asset URLs must be
 * https on a GitHub host with no user info before they are
 * handed out, and the notes pass the ReleaseNotes caps before
 * display. Road, timeout, retry and offer decisions live
 * in UpdateCheckPolicy, pure and unit-tested; this file
 * only fetches and parses. It proves only that a newer
 * version is published; it does not download, verify a signature, or
 * install, and an empty APK url means open the release page,
 * never guess an asset. MAX_BODY_BYTES is an exact byte cap
 * on the direct road and a character-length guard on the
 * tunnel road, where SocksHttp's byte cap is the outer bound.
 * Sections: result model, check and release choice, asset
 * choice by primary ABI, fetch roads, version comparison,
 * then UpdatePrefs.
 */
data class UpdateInfo(
    val version: String,
    val notes: String,
    val releaseUrl: String,
    val apkName: String,
    val apkUrl: String,
    val sizeBytes: Long,
)

sealed interface UpdateCheckResult {
    data class Available(val info: UpdateInfo) : UpdateCheckResult
    data object UpToDate : UpdateCheckResult
    data class Failed(val message: String, val noNetwork: Boolean = false) :
        UpdateCheckResult
}

object UpdateChecker {
    const val REPO_URL = "https://github.com/justVisiting992/WayOut"
    const val RELEASES_URL = "$REPO_URL/releases"
    // The list, not /releases/latest: latest excludes
    // prereleases, and beta releases are prereleases the
    // checker must see (user ruling, 2026-12-13). Ten newest
    // published releases are plenty to hold the highest
    // version, and the body stays small on Iranian data.
    private const val RELEASES_PATH =
        "/repos/justVisiting992/WayOut/releases?per_page=10"
    private const val MAX_BODY_BYTES = 1024 * 1024
    private val KNOWN_ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")

    // One check at a time: parallel callers queue instead of
    // spending the unauthenticated GitHub rate budget twice.
    private val checkLock = Any()

    /** Blocking. Run on a background thread. */
    fun check(currentVersion: String): UpdateCheckResult = synchronized(checkLock) {
        var tunnelRoad = false
        val phaseAtStart = Engine.phase
        try {
            val fetched = fetchReleases { tunnelRoad = it }
                ?: return@synchronized UpdateCheckResult.Failed(
                    "Connect first, then check again.",
                )
            if (fetched.first != HttpURLConnection.HTTP_OK) {
                return@synchronized UpdateCheckResult.Failed("Update check failed.")
            }
            // Highest version among the newest published
            // releases, prereleases included, drafts never.
            // Not simply the first entry: the list is newest
            // published first, and a re-published older line
            // must not hide a newer beta below it.
            val releases = JSONArray(fetched.second)
            var json: JSONObject? = null
            var remote = ""
            var remoteTag = ""
            for (i in 0 until releases.length()) {
                val entry = releases.optJSONObject(i) ?: continue
                if (entry.optBoolean("draft")) continue
                val rawTag = optText(entry, "tag_name").trim()
                val tag = rawTag.removePrefix("v").removePrefix("V")
                // Garbage tag shape never orders as a version:
                // a tag like 999garbage parsed its leading
                // number and offered itself as an update.
                if (!isVersionTagShape(tag)) continue
                if (json == null || isNewer(tag, remote)) {
                    json = entry
                    remote = tag
                    remoteTag = rawTag
                }
            }
            if (json == null || !isNewer(remote, currentVersion)) {
                return@synchronized UpdateCheckResult.UpToDate
            }
            val assets = json.optJSONArray("assets")
            val assetList = ArrayList<JSONObject>()
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    assets.optJSONObject(i)?.let { assetList.add(it) }
                }
            }
            // Iterate assets in order and take the first
            // that pins whole, not the first name match: a
            // broken or still-uploading first asset must not
            // hide a valid duplicate behind it. Pin whole:
            // uploaded state, a real size, and the exact
            // download path of this repo, this tag and this
            // asset name, never any GitHub host path that
            // merely ends with the name.
            val chosenIndex = chooseAssetIndex(
                assetList.map { optText(it, "name") },
                Build.SUPPORTED_ABIS.toList(),
                remote,
                assetList.map { asset ->
                    val state = optText(asset, "state")
                    (state.isEmpty() || state == "uploaded") &&
                        asset.optLong("size") > 0L &&
                        optText(asset, "browser_download_url") ==
                        expectedAssetUrl(remoteTag, optText(asset, "name"))
                },
            )
            val chosen = chosenIndex?.let { assetList[it] }
            UpdateCheckResult.Available(
                UpdateInfo(
                    version = remote,
                    // The body carries both release notes,
                    // English and Persian (ReleaseNotes); the
                    // dialogue shows the app language only. The
                    // cap is per language, never for the body
                    // as a whole: capping the whole body let
                    // the English note, which comes first,
                    // starve the Persian note out before the
                    // dialogue could select it.
                    notes = ReleaseNotes.capPerLanguage(
                        optText(json, "body")
                            .replace("\r\n", "\n")
                            // Format characters go, except ZWNJ/ZWJ:
                            // Persian words are built with them.
                            .replace(Regex("[\\p{Cf}&&[^\\u200c\\u200d]]"), ""),
                    ),
                    releaseUrl = optText(json, "html_url")
                        .takeIf {
                            it == "$REPO_URL/releases/tag/$remoteTag"
                        } ?: RELEASES_URL,
                    apkName = chosen?.let { optText(it, "name") }.orEmpty(),
                    apkUrl = chosen?.let { asset ->
                        optText(asset, "browser_download_url")
                            .takeIf {
                                it == expectedAssetUrl(
                                    remoteTag, optText(asset, "name"),
                                )
                            }
                    }.orEmpty(),
                    sizeBytes = (chosen?.optLong("size") ?: 0L).coerceAtLeast(0L),
                ),
            )
        } catch (e: IOException) {
            // A tunnel road that died mid-check is not proof the
            // phone has no network. That holds even when the
            // death lands the engine in FAILED, and when the
            // phase moved at all during the check: only a
            // failure on the same road and phase it started on
            // reads as no network. Either way the caller arms
            // the one connected retry; no failure here switches
            // the checker off.
            if (tunnelRoad || Engine.phase != phaseAtStart) {
                UpdateCheckResult.Failed("Connect first, then check again.")
            } else {
                UpdateCheckResult.Failed(
                    "GitHub could not be reached.", noNetwork = true,
                )
            }
        } catch (e: Exception) {
            UpdateCheckResult.Failed("Update check failed.")
        }
    }

    /** JSON text or empty: a JSON null release field is absent, never the word null as notes, a name or a link. */
    private fun optText(item: JSONObject, key: String): String =
        (item.opt(key) as? String).orEmpty()

    private fun isGithubHttps(url: String): Boolean = runCatching {
        val parsed = URL(url)
        val host = parsed.host.lowercase()
        parsed.protocol == "https" && parsed.userInfo == null &&
            (parsed.port == -1 || parsed.port == 443) &&
            (host == "github.com" || host.endsWith(".github.com") ||
                host.endsWith(".githubusercontent.com"))
    }.getOrDefault(false)

    /**
     * Which release asset fits this phone, by index into
     * [names]: the exact asset for the phone's primary ABI,
     * the first of [supportedAbis], and nothing else. An
     * arm64 phone also runs armv7 code, but it is never
     * downgraded to the armv7 APK when the arm64 asset is
     * missing; an x86 phone, for which no split is built,
     * matches nothing. No exact asset means null, the APK
     * fields stay empty, and the caller opens the release
     * page instead of downloading the wrong build. The asset
     * must name the primary ABI alone: a name carrying a
     * second ABI beside it is not the exact split asset, and
     * a universal or unnamed APK is never guessed at. First
     * match wins, as HWA's loop intends: a later debug or
     * duplicate asset never replaces the release asset.
     * Internal so unit tests can pin it.
     */
    internal fun chooseAssetIndex(
        names: List<String>,
        supportedAbis: List<String>,
        version: String = "",
        usable: List<Boolean> = List(names.size) { true },
    ): Int? {
        val primaryAbi = supportedAbis.firstOrNull() ?: return null
        return names.indices.firstOrNull {
            val lower = names[it].lowercase()
            usable.getOrElse(it) { false } &&
                lower.endsWith(".apk") &&
                namedAbisOf(lower) == listOf(primaryAbi) &&
                // Pinned to this release by whole version
                // token: 0.9.1 inside 0.9.19 or 10.9.1 is a
                // different release, not a match. A debug
                // build is never the release asset. A name
                // with no version at all stays eligible only
                // when no version is asked.
                (version.isEmpty() ||
                    nameContainsVersionToken(lower, version.lowercase())) &&
                !lower.contains("debug")
        }
    }

    /**
     * Pure version-token verdict, unit-tested: the version
     * stands as its own token in the asset name, bounded by
     * characters that cannot extend a version number, with
     * an optional v prefix on the token itself.
     */
    internal fun nameContainsVersionToken(
        lowerName: String,
        lowerVersion: String,
    ): Boolean {
        if (lowerVersion.isEmpty()) return false
        var from = 0
        while (true) {
            val at = lowerName.indexOf(lowerVersion, from)
            if (at < 0) return false
            val before = if (at == 0) null else lowerName[at - 1]
            val afterAt = at + lowerVersion.length
            val after = if (afterAt >= lowerName.length) {
                null
            } else {
                lowerName[afterAt]
            }
            val beforeOk = before == null ||
                (!before.isDigit() && before != '.')
            val afterOk = after == null ||
                (!after.isDigit() && after != '.')
            if (beforeOk && afterOk) return true
            from = at + 1
        }
    }

    /** Pure tag-shape verdict, unit-tested: digits and dots, optional prerelease and build, nothing else. */
    internal fun isVersionTagShape(tag: String): Boolean =
        tag.matches(
            Regex(
                "[0-9]+(\\.[0-9]+)*(-[0-9A-Za-z]+(\\.[0-9A-Za-z]+)*)?" +
                    "(\\+[0-9A-Za-z]+(\\.[0-9A-Za-z]+)*)?",
            ),
        )

    /** The one download address an asset of this release may carry. */
    internal fun expectedAssetUrl(tag: String, assetName: String): String =
        "$REPO_URL/releases/download/$tag/$assetName"

    /**
     * ABI names an asset carries, longest first with matched
     * spans masked out: x86_64 must not also read as x86, or an
     * x86 phone would be handed the x86_64 APK.
     */
    // Internal, not private, so the unit tests can pin the
    // masking behavior directly.
    internal fun namedAbisOf(lowerName: String): List<String> {
        var masked = lowerName
        val found = ArrayList<String>()
        for (abi in KNOWN_ABIS.sortedByDescending { it.length }) {
            val at = masked.indexOf(abi)
            if (at >= 0) {
                found.add(abi)
                masked = masked.substring(0, at) + " ".repeat(abi.length) +
                    masked.substring(at + abi.length)
            }
        }
        return found
    }

    /**
     * Status to body, or null when a live engine has no tunnel
     * road ready: refuse, never leak direct. [onRoad] reports
     * whether a tunnel road was taken.
     */
    private fun fetchReleases(onRoad: (Boolean) -> Unit): Pair<Int, String>? {
        val road = UpdateCheckPolicy.road(
            servingRunning = CoreManager.isServingRunning(),
            entryRunning = AetherSupervisor.isRunning(),
            engineOffOrFailed = Engine.phase == Engine.Phase.OFF ||
                Engine.phase == Engine.Phase.FAILED,
        )
        val socksPort = when (road) {
            UpdateCheckPolicy.Road.SERVING_SOCKS -> CoreManager.SOCKS_PORT
            UpdateCheckPolicy.Road.ENTRY_SOCKS -> AetherSupervisor.PORT
            UpdateCheckPolicy.Road.DIRECT -> null
            UpdateCheckPolicy.Road.REFUSED -> return null
        }
        if (socksPort != null) {
            onRoad(true)
            val response = SocksHttp.get(
                socksPort, "api.github.com", RELEASES_PATH,
                UpdateCheckPolicy.TUNNEL_TOTAL_TIMEOUT_MS,
                userAgent = "WayOut",
                connectTimeoutMs = UpdateCheckPolicy.TUNNEL_CONNECT_TIMEOUT_MS,
            )
            if (response.body.length > MAX_BODY_BYTES) throw IOException("body too large")
            return response.status to response.body
        }
        onRoad(false)
        val connection = URL("https://api.github.com$RELEASES_PATH")
            .openConnection() as HttpURLConnection
        // One total deadline over connect, head and body.
        // The read timeout is set once, before connecting,
        // because a connected HttpURLConnection may refuse
        // a new one; after that the deadline is checked
        // between reads, so a slow-drip filtered road ends
        // at the policy bound plus at most one read wait.
        val deadlineNanos = System.nanoTime() +
            UpdateCheckPolicy.DIRECT_TOTAL_TIMEOUT_MS * 1_000_000L
        fun checkDeadline() {
            if (System.nanoTime() >= deadlineNanos) {
                throw IOException("update check deadline exceeded")
            }
        }
        fun directStillAllowed(): Boolean = UpdateCheckPolicy.directStillAllowed(
            Engine.phase == Engine.Phase.OFF ||
                Engine.phase == Engine.Phase.FAILED,
        )
        try {
            connection.connectTimeout = UpdateCheckPolicy.DIRECT_CONNECT_TIMEOUT_MS
            connection.readTimeout = UpdateCheckPolicy.DIRECT_READ_TIMEOUT_MS
            connection.setRequestProperty("User-Agent", "WayOut")
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            // The engine may have started while this check was
            // being set up: re-ask before any byte goes direct.
            if (!directStillAllowed()) return null
            val status = connection.responseCode
            if (status != HttpURLConnection.HTTP_OK) return status to ""
            if (!directStillAllowed()) return null
            checkDeadline()
            val out = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    // The engine starting mid-body aborts the
                    // direct road too; the caller retries once
                    // through the tunnel instead of finishing
                    // a check beside it.
                    if (!directStillAllowed()) return null
                    checkDeadline()
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (out.size() + n > MAX_BODY_BYTES) throw IOException("body too large")
                    out.write(buffer, 0, n)
                }
            }
            return status to out.toByteArray().toString(Charsets.UTF_8)
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Copied from HWA, number by number: "0.2.10" is newer than
     * "0.2.9". Named adaptation: a prerelease suffix orders below
     * its release, and only the leading number of a component
     * counts, so "1.0a1" never reads as 1.1.
     */
    fun isNewer(remote: String, current: String): Boolean {
        fun core(v: String): List<Long> = v.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-').substringBefore('+').split(".")
            .map { part -> part.takeWhile { it.isDigit() }.toLongOrNull() ?: 0L }
        fun prerelease(v: String): List<String>? =
            v.substringBefore('+').substringAfter('-', "")
                .takeIf { it.isNotEmpty() }?.split(".")
        val r = core(remote)
        val c = core(current)
        for (i in 0 until maxOf(r.size, c.size)) {
            val rv = r.getOrElse(i) { 0L }
            val cv = c.getOrElse(i) { 0L }
            if (rv != cv) return rv > cv
        }
        val rp = prerelease(remote)
        val cp = prerelease(current)
        if (rp == null || cp == null) return rp == null && cp != null
        for (i in 0 until maxOf(rp.size, cp.size)) {
            val rv = rp.getOrNull(i) ?: return false
            val cv = cp.getOrNull(i) ?: return true
            val rn = rv.toLongOrNull()
            val cn = cv.toLongOrNull()
            val cmp = when {
                rn != null && cn != null -> rn.compareTo(cn)
                rn != null -> -1
                cn != null -> 1
                else -> rv.compareTo(cv)
            }
            if (cmp != 0) return cmp > 0
        }
        return false
    }
}

/**
 * HWA UpdatePrefs copied: switch, postponed version, and
 * the network-off memory. That memory is legacy stored
 * compatibility only since 2026-12-21: old versions wrote
 * it on one direct failure and then never checked again,
 * which in Iran, where GitHub is filtered direct, silenced
 * the checker for good. Nothing reads it as a gate now;
 * success clears it so a stuck true from an old version
 * does not linger, and the switch alone decides.
 */
object UpdatePrefs {
    private const val PREFS = "updates"
    private const val KEY_AUTO = "auto_check"
    private const val KEY_DISMISSED = "dismissed_version"
    private const val KEY_NETWORK_OFF = "network_off"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun autoCheck(context: Context): Boolean =
        prefs(context).safeBoolean(KEY_AUTO, true)

    fun setAutoCheck(context: Context, enabled: Boolean) {
        // commit, not apply: a postponement or switch flip must
        // survive the process being killed right after it.
        prefs(context).edit().putBoolean(KEY_AUTO, enabled).commit()
    }

    fun dismissedVersion(context: Context): String? =
        prefs(context).safeString(KEY_DISMISSED, null)

    fun setDismissedVersion(context: Context, version: String) {
        prefs(context).edit().putString(KEY_DISMISSED, version.trim().take(64)).commit()
    }

    fun networkOff(context: Context): Boolean =
        prefs(context).safeBoolean(KEY_NETWORK_OFF, false)

    fun setNetworkOff(context: Context, off: Boolean) {
        prefs(context).edit().putBoolean(KEY_NETWORK_OFF, off).commit()
    }
}
