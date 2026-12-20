// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.Announcement
import app.wayout.engine.AnnouncementPrefs
import app.wayout.engine.Announcements
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Announcement invariants, in three families. Parsing: the
 * documented JSON shape reads whole, broken files and broken
 * entries show nothing or are skipped rather than fatal, and
 * caps plus link validation bound what a file can claim.
 * Showing: expiry holds through its UTC date, dismissed and
 * expired entries never show, the newest shows first one at a
 * time, version targeting includes both bounds, and an entry
 * gated on min_successful_connections waits for the phone's
 * proven-connection count while ungated entries behind it
 * still show. Body
 * links: https links are found in both languages, unsafe
 * schemes and userinfo are rejected, sentence punctuation is
 * trimmed, and a missing language falls back to the other.
 */
class AnnouncementsTest {
    private fun entry(
        id: String,
        expiresAtMs: Long? = null,
        minVersion: String = "",
        maxVersion: String = "",
        minSuccessfulConnections: Int = 0,
    ) = Announcement(
        id = id,
        titleFa = "عنوان",
        titleEn = "Title",
        bodyFa = "متن",
        bodyEn = "Body",
        linkUrl = "",
        linkLabelFa = "",
        linkLabelEn = "",
        expiresAtMs = expiresAtMs,
        minVersion = minVersion,
        maxVersion = maxVersion,
        minSuccessfulConnections = minSuccessfulConnections,
    )

    @Test
    fun parsesDocumentedShape() {
        val parsed = Announcements.parse(
            """
            {"announcements": [{
              "id": "2026-12-20-note",
              "title_en": "Note", "title_fa": "یادداشت",
              "body_en": "Hello", "body_fa": "سلام",
              "link_url": "https://example.com/page",
              "link_label_en": "Open",
              "expires_at": "2026-12-31",
              "max_version": "0.9.16-beta"
            }]}
            """.trimIndent(),
        )
        assertEquals(1, parsed.size)
        val entry = parsed[0]
        assertEquals("2026-12-20-note", entry.id)
        assertEquals("سلام", entry.body(isFa = true))
        assertEquals("Hello", entry.body(isFa = false))
        assertEquals("https://example.com/page", entry.linkUrl)
        assertEquals("0.9.16-beta", entry.maxVersion)
        assertTrue(entry.expiresAtMs != null)
    }

    @Test
    fun persianZwnjSurvivesCleaning() {
        // قابلیت‌های carries ZWNJ; stripping it fuses the word.
        // Other format controls still go.
        val parsed = Announcements.parse(
            "{\"announcements\":[{\"id\":\"fa-note\"," +
                "\"body_fa\":\"قابلیت\u200cهای جدید\u200b\u202e\"," +
                "\"body_en\":\"New\"}]}",
        )
        assertEquals(1, parsed.size)
        assertEquals("قابلیت\u200cهای جدید", parsed[0].body(isFa = true))
    }

    @Test
    fun emptyAndBrokenFilesShowNothing() {
        assertTrue(Announcements.parse("""{"announcements": []}""").isEmpty())
        assertTrue(Announcements.parse("not json").isEmpty())
        assertTrue(Announcements.parse("{}").isEmpty())
        assertTrue(Announcements.parse("").isEmpty())
    }

    @Test
    fun brokenEntriesAreSkippedNotFatal() {
        val parsed = Announcements.parse(
            """
            {"announcements": [
              {"body_en": "no id"},
              {"id": "bad id with spaces", "body_en": "x"},
              {"id": "no-body"},
              {"id": "good", "body_en": "kept"}
            ]}
            """.trimIndent(),
        )
        assertEquals(listOf("good"), parsed.map { it.id })
    }

    @Test
    fun capsAndLinkValidation() {
        val longBody = "x".repeat(5000)
        val parsed = Announcements.parse(
            """
            {"announcements": [
              {"id": "http-link", "body_en": "$longBody",
               "link_url": "http://example.com"},
              {"id": "js-link", "body_en": "x",
               "link_url": "javascript:alert(1)"}
            ]}
            """.trimIndent(),
        )
        assertEquals(2, parsed.size)
        assertEquals(2000, parsed[0].bodyEn.length)
        assertEquals("", parsed[0].linkUrl)
        assertEquals("", parsed[1].linkUrl)
    }

    @Test
    fun languageFallsBackToTheOther() {
        val parsed = Announcements.parse(
            """{"announcements": [{"id": "en-only", "body_en": "Hello"}]}""",
        )
        assertEquals("Hello", parsed[0].body(isFa = true))
        assertEquals("", parsed[0].title(isFa = true))
    }

    @Test
    fun chineseAndRussianFieldsParseAndFallBack() {
        val parsed = Announcements.parse(
            "{\"announcements\":[{\"id\":\"note\"," +
                "\"title_zh\":\"标题\",\"body_zh\":\"正文\"," +
                "\"body_ru\":\"Текст\",\"body_en\":\"Body\"}]}",
        )
        assertEquals(1, parsed.size)
        assertEquals("正文", parsed[0].body("zh"))
        assertEquals("标题", parsed[0].title("zh"))
        assertEquals("Текст", parsed[0].body("ru"))
        // No Russian, English or Persian title: the Chinese
        // title stands in, never blank while any title exists.
        assertEquals("标题", parsed[0].title("ru"))
        assertEquals("Body", parsed[0].body("fa"))
    }

    @Test
    fun expiryDateShowsThroughThatDateUtc() {
        val expiry = Announcements.parseExpiry("2026-12-31")!!
        val through = Announcements.parseExpiry("2027-01-01T00:00:00Z")!!
        assertEquals(through, expiry)
        assertNull(Announcements.parseExpiry(""))
        assertNull(Announcements.parseExpiry("next week"))
    }

    @Test
    fun dismissedAndExpiredNeverShow() {
        val now = 1_000_000L
        val entries = listOf(
            entry("seen"),
            entry("expired", expiresAtMs = now - 1),
            entry("fresh", expiresAtMs = now + 1),
        )
        val next = Announcements.eligible(
            entries, setOf("seen"), "0.9.16-beta", now, 0,
        )
        assertEquals("fresh", next?.id)
        assertNull(
            Announcements.eligible(
                entries, setOf("seen", "fresh"), "0.9.16-beta", now, 0,
            ),
        )
    }

    @Test
    fun newestShowsFirstOneAtATime() {
        val entries = listOf(entry("older"), entry("newer"))
        assertEquals(
            "newer",
            Announcements.eligible(entries, emptySet(), "1.0", 0, 0)?.id,
        )
        assertEquals(
            "older",
            Announcements.eligible(entries, setOf("newer"), "1.0", 0, 0)?.id,
        )
    }

    @Test
    fun bodyLinksFindHttpsInBothLanguages() {
        val en = "Join us.\nThank you ♥️\nhttps://t.me/WayOut_Proxy"
        val enLinks = Announcements.bodyLinks(en)
        assertEquals(1, enLinks.size)
        assertEquals("https://t.me/WayOut_Proxy", enLinks[0].url)
        assertEquals(
            enLinks[0].url,
            en.substring(enLinks[0].start, enLinks[0].end),
        )
        val fa = "ممنون ♥️\nhttps://t.me/WayOut_Proxy"
        val faLinks = Announcements.bodyLinks(fa)
        assertEquals(1, faLinks.size)
        assertEquals("https://t.me/WayOut_Proxy", faLinks[0].url)
        assertEquals(
            faLinks[0].url,
            fa.substring(faLinks[0].start, faLinks[0].end),
        )
    }

    @Test
    fun bodyLinksRejectUnsafeSchemesAndUserInfo() {
        val body = "http://example.com javascript:alert(1) " +
            "file:///etc/passwd https://user@example.com/x " +
            "https://localhost/x ftp://example.com"
        assertTrue(Announcements.bodyLinks(body).isEmpty())
    }

    @Test
    fun bodyLinksTrimSentencePunctuation() {
        val body = "See (https://example.com/page), then " +
            "https://example.com/other."
        val links = Announcements.bodyLinks(body)
        assertEquals(
            listOf(
                "https://example.com/page",
                "https://example.com/other",
            ),
            links.map { it.url },
        )
    }

    @Test
    fun versionTargetingIsInclusive() {
        val olderThanFix = listOf(entry("a", maxVersion = "0.9.16-beta"))
        assertEquals(
            "a",
            Announcements.eligible(olderThanFix, emptySet(), "0.9.16-beta", 0, 0)?.id,
        )
        assertNull(
            Announcements.eligible(olderThanFix, emptySet(), "0.9.17-beta", 0, 0),
        )
        val fromVersion = listOf(entry("b", minVersion = "0.9.17-beta"))
        assertNull(
            Announcements.eligible(fromVersion, emptySet(), "0.9.16-beta", 0, 0),
        )
        assertEquals(
            "b",
            Announcements.eligible(fromVersion, emptySet(), "0.9.17-beta", 0, 0)?.id,
        )
    }

    @Test
    fun connectionGateParsesFromTheFile() {
        val parsed = Announcements.parse(
            """
            {"announcements": [
              {"id": "ungated", "body_en": "x"},
              {"id": "gated", "body_en": "x",
               "min_successful_connections": 5},
              {"id": "camel", "body_en": "x",
               "minSuccessfulConnections": 3},
              {"id": "integral-double", "body_en": "x",
               "min_successful_connections": 5.0},
              {"id": "zero", "body_en": "x",
               "min_successful_connections": 0},
              {"id": "explicit-null", "body_en": "x",
               "min_successful_connections": null}
            ]}
            """.trimIndent(),
        )
        assertEquals(
            listOf(0, 5, 3, 5, 0, 0),
            parsed.map { it.minSuccessfulConnections },
        )
    }

    @Test
    fun invalidConnectionGateSkipsTheEntry() {
        // A present but broken threshold must never read as
        // no gate: that would show the entry at the first
        // connection, the exact thing the field exists to stop.
        val parsed = Announcements.parse(
            """
            {"announcements": [
              {"id": "negative", "body_en": "x",
               "min_successful_connections": -1},
              {"id": "fraction", "body_en": "x",
               "min_successful_connections": 2.5},
              {"id": "text", "body_en": "x",
               "min_successful_connections": "5"},
              {"id": "boolean", "body_en": "x",
               "min_successful_connections": true},
              {"id": "over-cap", "body_en": "x",
               "min_successful_connections": 10001},
              {"id": "disagreeing", "body_en": "x",
               "min_successful_connections": 5,
               "minSuccessfulConnections": 3},
              {"id": "good", "body_en": "kept",
               "min_successful_connections": 5}
            ]}
            """.trimIndent(),
        )
        assertEquals(listOf("good"), parsed.map { it.id })
    }

    @Test
    fun gatedEntryWaitsForTheThresholdConnection() {
        val entries = listOf(
            entry("invite", minSuccessfulConnections = 5),
        )
        for (count in 0..4) {
            assertNull(
                Announcements.eligible(
                    entries, emptySet(), "1.0", 0, count,
                ),
            )
        }
        // The fifth successful connection itself shows it,
        // and every later count keeps it eligible until seen.
        assertEquals(
            "invite",
            Announcements.eligible(entries, emptySet(), "1.0", 0, 5)?.id,
        )
        assertEquals(
            "invite",
            Announcements.eligible(entries, emptySet(), "1.0", 0, 9)?.id,
        )
        // Dismissal still wins past the threshold.
        assertNull(
            Announcements.eligible(
                entries, setOf("invite"), "1.0", 0, 9,
            ),
        )
    }

    @Test
    fun gatedNewestDoesNotBlockUngatedOlder() {
        val entries = listOf(
            entry("older-note"),
            entry("newer-invite", minSuccessfulConnections = 5),
        )
        assertEquals(
            "older-note",
            Announcements.eligible(entries, emptySet(), "1.0", 0, 2)?.id,
        )
        assertEquals(
            "newer-invite",
            Announcements.eligible(entries, emptySet(), "1.0", 0, 5)?.id,
        )
    }

    @Test
    fun connectionCounterSaturatesAtTheCap() {
        assertEquals(1, AnnouncementPrefs.nextCount(0))
        assertEquals(5, AnnouncementPrefs.nextCount(4))
        assertEquals(
            Announcements.MAX_MIN_SUCCESSFUL_CONNECTIONS,
            AnnouncementPrefs.nextCount(
                Announcements.MAX_MIN_SUCCESSFUL_CONNECTIONS,
            ),
        )
        assertEquals(1, AnnouncementPrefs.nextCount(-3))
    }
}
