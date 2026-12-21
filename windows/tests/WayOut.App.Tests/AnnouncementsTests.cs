// SPDX-License-Identifier: AGPL-3.0-only
// Announcement invariants, ported from Android
// AnnouncementsTest.kt and widened to the Windows store and
// fetch roads. Parsing: the documented JSON shape reads whole,
// broken files and broken entries show nothing or are skipped
// rather than fatal, and caps plus link validation bound what a
// file can claim. Showing: expiry holds through its UTC date,
// dismissed and expired entries never show, the newest shows
// first one at a time, version targeting includes both bounds
// with Android's prerelease order, and an entry gated on
// min_successful_connections waits for the proven-connection
// count while ungated entries behind it still show. Body links:
// https links are found in both languages, unsafe schemes and
// userinfo are rejected, sentence punctuation is trimmed, and a
// missing language falls back in the copied order. Store:
// dismissal, counter, welcome flag and throttle persist
// atomically, a corrupt file loads as defaults, and the fetch
// road throttles for an hour, retries in fifteen minutes, is
// single-flight, and never dials anything itself.
using System.Text.Json;
using WayOut.App;
using Xunit;

namespace WayOut.App.Tests;

public class AnnouncementsParseTests
{
    [Fact]
    public void ParsesDocumentedShape()
    {
        var parsed = Announcements.Parse(
            """
            {"announcements": [{
              "id": "2026-12-20-note",
              "title_en": "Note", "title_fa": "یادداشت",
              "title_zh": "标题", "title_ru": "Заголовок",
              "body_en": "Hello", "body_fa": "سلام",
              "body_zh": "正文", "body_ru": "Текст",
              "link_url": "https://example.com/page",
              "link_label_en": "Open", "link_label_fa": "باز کردن",
              "link_label_zh": "打开", "link_label_ru": "Открыть",
              "expires_at": "2026-12-31",
              "min_version": "0.9.17-beta",
              "max_version": "0.9.18-beta",
              "min_successful_connections": 5
            }]}
            """);
        var entry = Assert.Single(parsed);
        Assert.Equal("2026-12-20-note", entry.Id);
        Assert.Equal("سلام", entry.Body(isFa: true));
        Assert.Equal("Hello", entry.Body(isFa: false));
        Assert.Equal("正文", entry.Body("zh"));
        Assert.Equal("Текст", entry.Body("ru"));
        Assert.Equal("https://example.com/page", entry.LinkUrl);
        Assert.Equal("باز کردن", entry.LinkLabel("fa"));
        Assert.Equal("0.9.17-beta", entry.MinVersion);
        Assert.Equal("0.9.18-beta", entry.MaxVersion);
        Assert.Equal(5, entry.MinSuccessfulConnections);
        Assert.NotNull(entry.ExpiresAtMs);
        Assert.Equal(
            new DateTimeOffset(2027, 1, 1, 0, 0, 0, TimeSpan.Zero),
            entry.ExpiresAt);
    }

    [Fact]
    public void BareListIsAccepted()
    {
        var parsed = Announcements.Parse(
            """[{"id": "bare", "body_en": "kept"}]""");
        Assert.Equal("bare", Assert.Single(parsed).Id);
    }

    [Fact]
    public void PersianZwnjSurvivesCleaning()
    {
        // The Persian body carries ZWNJ; stripping it fuses the
        // word. Other format controls still go.
        var parsed = Announcements.Parse(
            "{\"announcements\":[{\"id\":\"fa-note\"," +
            "\"body_fa\":\"قابلیت\u200cهای جدید\u200b\u202e\ufeff\"," +
            "\"body_en\":\"New\"}]}");
        Assert.Equal(
            "قابلیت\u200cهای جدید",
            Assert.Single(parsed).Body(isFa: true));
    }

    [Theory]
    [InlineData(null)]
    [InlineData("")]
    [InlineData("   ")]
    [InlineData("not json")]
    [InlineData("{}")]
    [InlineData("""{"announcements": []}""")]
    [InlineData("""{"announcements": "nope"}""")]
    [InlineData("""{"announcements": null}""")]
    [InlineData("42")]
    [InlineData("\"text\"")]
    [InlineData("null")]
    public void EmptyAndBrokenFilesShowNothing(string? json)
    {
        Assert.Empty(Announcements.Parse(json));
    }

    [Fact]
    public void BrokenEntriesAreSkippedNotFatal()
    {
        var parsed = Announcements.Parse(
            """
            {"announcements": [
              {"body_en": "no id"},
              {"id": "bad id with spaces", "body_en": "x"},
              {"id": "-leading-dash", "body_en": "x"},
              {"id": ".leading-dot", "body_en": "x"},
              {"id": "_leading-underscore", "body_en": "x"},
              {"id": "no-body"},
              {"id": "blank-body", "body_en": "   "},
              "not an object",
              42,
              null,
              {"id": "good", "body_en": "kept"}
            ]}
            """);
        Assert.Equal(new[] { "good" }, parsed.Select(e => e.Id));
    }

    [Fact]
    public void IdLengthCapIsSixtyFour()
    {
        var longest = new string('a', 64);
        var tooLong = new string('a', 65);
        var parsed = Announcements.Parse(
            "{\"announcements\":[" +
            $"{{\"id\":\"{longest}\",\"body_en\":\"x\"}}," +
            $"{{\"id\":\"{tooLong}\",\"body_en\":\"x\"}}]}}");
        Assert.Equal(longest, Assert.Single(parsed).Id);
    }

    [Fact]
    public void OnlyTheFirstTwentySlotsAreRead()
    {
        // A broken entry consumes its slot, the Android road:
        // the good entry in slot 21 is never read.
        var slots = string.Join(",", Enumerable.Range(0, 20)
            .Select(_ => """{"body_en": "no id"}"""));
        var parsed = Announcements.Parse(
            "{\"announcements\":[" + slots +
            """,{"id": "too-late", "body_en": "x"}]}""");
        Assert.Empty(parsed);

        var twenty = string.Join(",", Enumerable.Range(0, 25)
            .Select(i => $"{{\"id\":\"e{i}\",\"body_en\":\"x\"}}"));
        Assert.Equal(20, Announcements.Parse(
            "{\"announcements\":[" + twenty + "]}").Count);
    }

    [Fact]
    public void CapsAndLinkValidation()
    {
        var longBody = new string('x', 5000);
        var longTitle = new string('t', 500);
        var longLabel = new string('l', 200);
        var longVersion = new string('9', 100);
        var parsed = Announcements.Parse(
            "{\"announcements\":[" +
            $"{{\"id\":\"http-link\",\"title_en\":\"{longTitle}\"," +
            $"\"body_en\":\"{longBody}\",\"link_url\":\"http://example.com\"," +
            $"\"link_label_en\":\"{longLabel}\"," +
            $"\"min_version\":\"{longVersion}\"}}," +
            """{"id":"js-link","body_en":"x","link_url":"javascript:alert(1)"},""" +
            """{"id":"userinfo","body_en":"x","link_url":"https://user@example.com/x"},""" +
            """{"id":"spaced","body_en":"x","link_url":"https://example.com/a b"},""" +
            $"{{\"id\":\"good\",\"body_en\":\"x\"," +
            $"\"link_url\":\"https://example.com/page\"," +
            $"\"link_label_en\":\"{longLabel}\"}}]}}");
        Assert.Equal(5, parsed.Count);
        Assert.Equal(2000, parsed[0].BodyEn.Length);
        Assert.Equal(120, parsed[0].TitleEn.Length);
        Assert.Equal(32, parsed[0].MinVersion.Length);
        Assert.Equal("", parsed[0].LinkUrl);
        // No valid link means no label, whatever the file says.
        Assert.Equal("", parsed[0].LinkLabelEn);
        Assert.Equal("", parsed[1].LinkUrl);
        Assert.Equal("", parsed[2].LinkUrl);
        Assert.Equal("", parsed[3].LinkUrl);
        Assert.Equal("https://example.com/page", parsed[4].LinkUrl);
        Assert.Equal(60, parsed[4].LinkLabelEn.Length);
    }

    [Fact]
    public void OneLanguageBodyIsEnough()
    {
        foreach (var field in new[]
                 { "body_fa", "body_en", "body_zh", "body_ru" })
        {
            var parsed = Announcements.Parse(
                $"{{\"announcements\":[{{\"id\":\"one\",\"{field}\":\"x\"}}]}}");
            Assert.Single(parsed);
        }
    }

    [Fact]
    public void NumbersAndBooleansCoerceObjectsDoNot()
    {
        var parsed = Announcements.Parse(
            """
            {"announcements": [
              {"id": 123, "body_en": true},
              {"id": "object-body", "body_en": {"nested": 1}},
              {"id": "array-body", "body_en": ["x"]}
            ]}
            """);
        var entry = Assert.Single(parsed);
        Assert.Equal("123", entry.Id);
        Assert.Equal("true", entry.BodyEn);
    }

    [Fact]
    public void DuplicateIdsAreKept()
    {
        var parsed = Announcements.Parse(
            """
            {"announcements": [
              {"id": "same", "body_en": "older"},
              {"id": "same", "body_en": "newer"}
            ]}
            """);
        Assert.Equal(2, parsed.Count);
        Assert.Equal("newer", Announcements.Eligible(
            parsed, Array.Empty<string>(), "1.0", 0, 0)?.BodyEn);
        Assert.Null(Announcements.Eligible(
            parsed, new[] { "same" }, "1.0", 0, 0));
    }

    [Fact]
    public void UnknownFieldsAreIgnored()
    {
        var parsed = Announcements.Parse(
            """{"announcements":[{"id":"x","body_en":"y","surprise":{"a":1}}],"extra":true}""");
        Assert.Single(parsed);
    }

    [Fact]
    public void ConnectionGateParsesFromTheFile()
    {
        var parsed = Announcements.Parse(
            """
            {"announcements": [
              {"id": "ungated", "body_en": "x"},
              {"id": "gated", "body_en": "x",
               "min_successful_connections": 5},
              {"id": "camel", "body_en": "x",
               "minSuccessfulConnections": 3},
              {"id": "integral-double", "body_en": "x",
               "min_successful_connections": 5.0},
              {"id": "exponent", "body_en": "x",
               "min_successful_connections": 1e2},
              {"id": "zero", "body_en": "x",
               "min_successful_connections": 0},
              {"id": "explicit-null", "body_en": "x",
               "min_successful_connections": null},
              {"id": "null-and-camel", "body_en": "x",
               "min_successful_connections": null,
               "minSuccessfulConnections": 7},
              {"id": "agreeing", "body_en": "x",
               "min_successful_connections": 4,
               "minSuccessfulConnections": 4},
              {"id": "at-cap", "body_en": "x",
               "min_successful_connections": 10000}
            ]}
            """);
        Assert.Equal(
            new[] { 0, 5, 3, 5, 100, 0, 0, 7, 4, 10000 },
            parsed.Select(e => e.MinSuccessfulConnections));
    }

    [Fact]
    public void InvalidConnectionGateSkipsTheEntry()
    {
        // A present but broken threshold must never read as no
        // gate: that would show the entry at the first
        // connection, the exact thing the field exists to stop.
        var parsed = Announcements.Parse(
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
              {"id": "object", "body_en": "x",
               "min_successful_connections": {"n": 5}},
              {"id": "over-cap", "body_en": "x",
               "min_successful_connections": 10001},
              {"id": "huge", "body_en": "x",
               "min_successful_connections": 99999999999999999999},
              {"id": "disagreeing", "body_en": "x",
               "min_successful_connections": 5,
               "minSuccessfulConnections": 3},
              {"id": "good", "body_en": "kept",
               "min_successful_connections": 5}
            ]}
            """);
        Assert.Equal(new[] { "good" }, parsed.Select(e => e.Id));
    }

    [Fact]
    public void RealAnnouncementsFileShapeParses()
    {
        // The live file's shape: gated Telegram invite, four
        // languages, body link on its own line.
        var parsed = Announcements.Parse(
            "{\"announcements\":[{" +
            "\"id\":\"2026-12-18-telegram-channel-invite\"," +
            "\"title_en\":\"Join the WayOut Telegram channel\"," +
            "\"body_en\":\"Thank you\\nhttps://t.me/WayOut_Proxy\"," +
            "\"link_url\":\"https://t.me/WayOut_Proxy\"," +
            "\"link_label_en\":\"Join channel\"," +
            "\"min_successful_connections\":5}]}");
        var entry = Assert.Single(parsed);
        Assert.Equal(5, entry.MinSuccessfulConnections);
        var link = Assert.Single(Announcements.BodyLinks(entry.BodyEn));
        Assert.Equal("https://t.me/WayOut_Proxy", link.Url);
    }
}

public class AnnouncementLanguageTests
{
    private static Announcement Entry(
        string titleFa = "", string titleEn = "",
        string titleZh = "", string titleRu = "") => new(
        Id: "note",
        TitleFa: titleFa, TitleEn: titleEn,
        BodyFa: "متن", BodyEn: "Body",
        LinkUrl: "", LinkLabelFa: "", LinkLabelEn: "",
        TitleZh: titleZh, BodyZh: "正文",
        TitleRu: titleRu, BodyRu: "Текст");

    [Fact]
    public void AskedLanguageWins()
    {
        var entry = Entry("fa-title", "en-title", "zh-title", "ru-title");
        Assert.Equal("fa-title", entry.Title("fa"));
        Assert.Equal("en-title", entry.Title("en"));
        Assert.Equal("zh-title", entry.Title("zh"));
        Assert.Equal("ru-title", entry.Title("ru"));
    }

    [Fact]
    public void FallbackOrderIsCopied()
    {
        // fa asks: fa, en, zh, ru.
        Assert.Equal("en", Entry(titleEn: "en", titleZh: "zh").Title("fa"));
        Assert.Equal("zh", Entry(titleZh: "zh", titleRu: "ru").Title("fa"));
        Assert.Equal("ru", Entry(titleRu: "ru").Title("fa"));
        // zh asks: zh, en, fa, ru.
        Assert.Equal("en", Entry(titleFa: "fa", titleEn: "en").Title("zh"));
        Assert.Equal("fa", Entry(titleFa: "fa", titleRu: "ru").Title("zh"));
        // ru asks: ru, en, fa, zh. No Russian, English or
        // Persian title: the Chinese title stands in, never
        // blank while any title exists.
        Assert.Equal("zh", Entry(titleZh: "zh").Title("ru"));
        Assert.Equal("fa", Entry(titleFa: "fa", titleZh: "zh").Title("ru"));
        // Anything else asks English first: en, fa, zh, ru.
        Assert.Equal("fa", Entry(titleFa: "fa", titleZh: "zh").Title("de"));
        Assert.Equal("zh", Entry(titleZh: "zh", titleRu: "ru").Title(null));
        Assert.Equal("", Entry().Title("fa"));
    }

    [Fact]
    public void LanguageTagsNormalize()
    {
        var entry = Entry("fa-title", "en-title", "zh-title", "ru-title");
        Assert.Equal("fa-title", entry.Title("fa-IR"));
        Assert.Equal("zh-title", entry.Title("zh_Hans"));
        Assert.Equal("ru-title", entry.Title("RU-ru"));
        Assert.Equal("en-title", entry.Title(""));
        Assert.Equal("en-title", entry.Title("  "));
    }

    [Fact]
    public void LanguageFallsBackToTheOther()
    {
        var parsed = Announcements.Parse(
            """{"announcements": [{"id": "en-only", "body_en": "Hello"}]}""");
        Assert.Equal("Hello", parsed[0].Body(isFa: true));
        Assert.Equal("Hello", parsed[0].Body("ru"));
        Assert.Equal("", parsed[0].Title(isFa: true));
    }

    [Fact]
    public void ChineseAndRussianFieldsParseAndFallBack()
    {
        var parsed = Announcements.Parse(
            "{\"announcements\":[{\"id\":\"note\"," +
            "\"title_zh\":\"标题\",\"body_zh\":\"正文\"," +
            "\"body_ru\":\"Текст\",\"body_en\":\"Body\"}]}");
        var entry = Assert.Single(parsed);
        Assert.Equal("正文", entry.Body("zh"));
        Assert.Equal("标题", entry.Title("zh"));
        Assert.Equal("Текст", entry.Body("ru"));
        Assert.Equal("标题", entry.Title("ru"));
        Assert.Equal("Body", entry.Body("fa"));
    }
}

public class AnnouncementExpiryAndVersionTests
{
    [Fact]
    public void ExpiryDateShowsThroughThatDateUtc()
    {
        var expiry = Announcements.ParseExpiry("2026-12-31");
        var through = Announcements.ParseExpiry("2027-01-01T00:00:00Z");
        Assert.NotNull(expiry);
        Assert.Equal(through, expiry);
    }

    [Theory]
    [InlineData(null)]
    [InlineData("")]
    [InlineData("next week")]
    [InlineData("2026-02-30")]
    [InlineData("2026-13-01")]
    [InlineData("12/31/2026")]
    [InlineData("2026-12-31T00:00:00")]
    [InlineData("2026-12-31 00:00:00Z")]
    public void BrokenExpiryReadsAsNoExpiry(string? text)
    {
        Assert.Null(Announcements.ParseExpiry(text));
    }

    [Fact]
    public void InstantExpiryHonorsOffsetAndFraction()
    {
        Assert.Equal(
            Announcements.ParseExpiry("2027-01-01T00:00:00Z"),
            Announcements.ParseExpiry("2027-01-01T03:30:00+03:30"));
        Assert.Equal(
            Announcements.ParseExpiry("2027-01-01T00:00:00.500Z"),
            Announcements.ParseExpiry("2027-01-01T00:00:00Z") + 500);
        // Finer than a millisecond drops, never rounds up.
        Assert.Equal(
            Announcements.ParseExpiry("2027-01-01T00:00:00.123999999Z"),
            Announcements.ParseExpiry("2027-01-01T00:00:00Z") + 123);
    }

    [Theory]
    [InlineData("0.2.10", "0.2.9", true)]
    [InlineData("0.2.9", "0.2.10", false)]
    [InlineData("1.0", "1.0", false)]
    [InlineData("v1.0", "1.0", false)]
    [InlineData("1.0", "0.9.99", true)]
    [InlineData("0.9.17-beta", "0.9.16-beta", true)]
    [InlineData("0.9.17", "0.9.17-beta", true)]
    [InlineData("0.9.17-beta", "0.9.17", false)]
    [InlineData("1.0-alpha.1", "1.0-alpha.beta", false)]
    [InlineData("1.0-alpha.beta", "1.0-alpha.1", true)]
    [InlineData("1.0-alpha", "1.0-alpha.1", false)]
    [InlineData("1.0-alpha.1", "1.0-alpha", true)]
    [InlineData("1.0-alpha.2", "1.0-alpha.10", false)]
    [InlineData("1.0a1", "1.0", false)]
    [InlineData("1.0+build", "1.0", false)]
    [InlineData("1.0+build", "0.9", true)]
    [InlineData("", "0.0.1", false)]
    [InlineData("0.0.1", "", true)]
    public void VersionOrderMatchesAndroid(
        string remote, string current, bool expected)
    {
        Assert.Equal(expected, Announcements.IsNewer(remote, current));
    }
}

public class AnnouncementEligibilityTests
{
    private static Announcement Entry(
        string id,
        long? expiresAtMs = null,
        string minVersion = "",
        string maxVersion = "",
        int minSuccessfulConnections = 0) => new(
        Id: id,
        TitleFa: "عنوان", TitleEn: "Title",
        BodyFa: "متن", BodyEn: "Body",
        LinkUrl: "", LinkLabelFa: "", LinkLabelEn: "",
        ExpiresAtMs: expiresAtMs,
        MinVersion: minVersion,
        MaxVersion: maxVersion,
        MinSuccessfulConnections: minSuccessfulConnections);

    [Fact]
    public void DismissedAndExpiredNeverShow()
    {
        const long now = 1_000_000;
        var entries = new[]
        {
            Entry("seen"),
            Entry("expired", expiresAtMs: now - 1),
            Entry("fresh", expiresAtMs: now + 1),
        };
        Assert.Equal("fresh", Announcements.Eligible(
            entries, new[] { "seen" }, "0.9.16-beta", now, 0)?.Id);
        Assert.Null(Announcements.Eligible(
            entries, new[] { "seen", "fresh" }, "0.9.16-beta", now, 0));
    }

    [Fact]
    public void ExpiryBoundaryIsExclusive()
    {
        var entries = new[] { Entry("edge", expiresAtMs: 5000) };
        Assert.NotNull(Announcements.Eligible(
            entries, Array.Empty<string>(), "1.0", 4999, 0));
        Assert.Null(Announcements.Eligible(
            entries, Array.Empty<string>(), "1.0", 5000, 0));
    }

    [Fact]
    public void NewestShowsFirstOneAtATime()
    {
        var entries = new[] { Entry("older"), Entry("newer") };
        Assert.Equal("newer", Announcements.Eligible(
            entries, Array.Empty<string>(), "1.0", 0, 0)?.Id);
        Assert.Equal("older", Announcements.Eligible(
            entries, new[] { "newer" }, "1.0", 0, 0)?.Id);
    }

    [Fact]
    public void VersionTargetingIsInclusive()
    {
        var olderThanFix = new[] { Entry("a", maxVersion: "0.9.16-beta") };
        Assert.Equal("a", Announcements.Eligible(
            olderThanFix, Array.Empty<string>(), "0.9.16-beta", 0, 0)?.Id);
        Assert.Null(Announcements.Eligible(
            olderThanFix, Array.Empty<string>(), "0.9.17-beta", 0, 0));
        var fromVersion = new[] { Entry("b", minVersion: "0.9.17-beta") };
        Assert.Null(Announcements.Eligible(
            fromVersion, Array.Empty<string>(), "0.9.16-beta", 0, 0));
        Assert.Equal("b", Announcements.Eligible(
            fromVersion, Array.Empty<string>(), "0.9.17-beta", 0, 0)?.Id);
        Assert.Equal("b", Announcements.Eligible(
            fromVersion, Array.Empty<string>(), "1.0", 0, 0)?.Id);
    }

    [Fact]
    public void GatedEntryWaitsForTheThresholdConnection()
    {
        var entries = new[] { Entry("invite", minSuccessfulConnections: 5) };
        for (var count = 0; count <= 4; count++)
            Assert.Null(Announcements.Eligible(
                entries, Array.Empty<string>(), "1.0", 0, count));
        // The fifth successful connection itself shows it, and
        // every later count keeps it eligible until seen.
        Assert.Equal("invite", Announcements.Eligible(
            entries, Array.Empty<string>(), "1.0", 0, 5)?.Id);
        Assert.Equal("invite", Announcements.Eligible(
            entries, Array.Empty<string>(), "1.0", 0, 9)?.Id);
        // Dismissal still wins past the threshold.
        Assert.Null(Announcements.Eligible(
            entries, new[] { "invite" }, "1.0", 0, 9));
    }

    [Fact]
    public void GatedNewestDoesNotBlockUngatedOlder()
    {
        var entries = new[]
        {
            Entry("older-note"),
            Entry("newer-invite", minSuccessfulConnections: 5),
        };
        Assert.Equal("older-note", Announcements.Eligible(
            entries, Array.Empty<string>(), "1.0", 0, 2)?.Id);
        Assert.Equal("newer-invite", Announcements.Eligible(
            entries, Array.Empty<string>(), "1.0", 0, 5)?.Id);
    }

    [Fact]
    public void ConnectionCounterSaturatesAtTheCap()
    {
        Assert.Equal(1, Announcements.NextCount(0));
        Assert.Equal(5, Announcements.NextCount(4));
        Assert.Equal(
            Announcements.MaxMinSuccessfulConnections,
            Announcements.NextCount(
                Announcements.MaxMinSuccessfulConnections));
        Assert.Equal(1, Announcements.NextCount(-3));
    }
}

public class AnnouncementBodyLinkTests
{
    [Fact]
    public void BodyLinksFindHttpsInBothLanguages()
    {
        var en = "Join us.\nThank you ♥️\nhttps://t.me/WayOut_Proxy";
        var enLink = Assert.Single(Announcements.BodyLinks(en));
        Assert.Equal("https://t.me/WayOut_Proxy", enLink.Url);
        Assert.Equal(enLink.Url, en[enLink.Start..enLink.End]);
        var fa = "ممنون ♥️\nhttps://t.me/WayOut_Proxy";
        var faLink = Assert.Single(Announcements.BodyLinks(fa));
        Assert.Equal("https://t.me/WayOut_Proxy", faLink.Url);
        Assert.Equal(faLink.Url, fa[faLink.Start..faLink.End]);
    }

    [Fact]
    public void BodyLinksRejectUnsafeSchemesAndUserInfo()
    {
        var body = "http://example.com javascript:alert(1) " +
                   "file:///etc/passwd https://user@example.com/x " +
                   "https://localhost/x ftp://example.com";
        Assert.Empty(Announcements.BodyLinks(body));
        Assert.Empty(Announcements.BodyLinks(null));
        Assert.Empty(Announcements.BodyLinks(""));
        Assert.Empty(Announcements.BodyLinks("no links here"));
    }

    [Fact]
    public void BodyLinksTrimSentencePunctuation()
    {
        var body = "See (https://example.com/page), then " +
                   "https://example.com/other.";
        Assert.Equal(
            new[]
            {
                "https://example.com/page",
                "https://example.com/other",
            },
            Announcements.BodyLinks(body).Select(l => l.Url));
    }

    [Fact]
    public void BodyLinksTrimPersianPunctuationAndBrackets()
    {
        var body = "ببین https://example.com/a؟ و [https://example.com/b] " +
                   "و https://example.com/c…";
        Assert.Equal(
            new[]
            {
                "https://example.com/a",
                "https://example.com/b",
                "https://example.com/c",
            },
            Announcements.BodyLinks(body).Select(l => l.Url));
    }

    [Fact]
    public void BalancedBracketsStayInTheLink()
    {
        var body = "(https://example.com/a(b))";
        var link = Assert.Single(Announcements.BodyLinks(body));
        Assert.Equal("https://example.com/a(b)", link.Url);
    }

    [Fact]
    public void BodyLinksCapAtTenAndSkipOversize()
    {
        var many = string.Join(" ", Enumerable.Range(0, 15)
            .Select(i => $"https://example.com/{i}"));
        Assert.Equal(10, Announcements.BodyLinks(many).Count);

        // An invalid or oversize candidate does not spend a
        // slot: the next honest link still shows.
        var oversize = "https://example.com/" + new string('x', 600);
        var body = oversize + " https://example.com/kept";
        var link = Assert.Single(Announcements.BodyLinks(body));
        Assert.Equal("https://example.com/kept", link.Url);
    }

    [Fact]
    public void UppercaseSchemeStillLinks()
    {
        var link = Assert.Single(
            Announcements.BodyLinks("Go HTTPS://example.com/x now"));
        Assert.Equal("HTTPS://example.com/x", link.Url);
    }
}

public sealed class AnnouncementStoreTests : IDisposable
{
    private static readonly DateTimeOffset Now =
        new(2026, 12, 21, 0, 0, 0, TimeSpan.Zero);

    private readonly string _folder = Path.Combine(
        Path.GetTempPath(), "wayout-announcements-tests",
        Guid.NewGuid().ToString("N"));

    private string StorePath => Path.Combine(_folder, "state.json");

    public AnnouncementStoreTests() => Directory.CreateDirectory(_folder);

    public void Dispose()
    {
        try { Directory.Delete(_folder, recursive: true); }
        catch (Exception) { /* temp litter is harmless */ }
    }

    private AnnouncementStore Open() => new(StorePath);

    private void Seed(string json) => File.WriteAllText(StorePath, json);

    [Fact]
    public void FreshStoreDefaults()
    {
        var store = Open();
        Assert.Equal(0, store.SuccessfulConnections);
        Assert.False(store.WelcomeSeen);
        Assert.Null(store.NextCheckAt);
        Assert.Empty(store.DismissedIds);
        Assert.Empty(store.CachedEntries);
        Assert.Null(store.NextEligible("en", "1.0", Now));
    }

    [Fact]
    public void DismissalPersistsAcrossReload()
    {
        var store = Open();
        Assert.True(store.Dismiss("2026-12-18-telegram-channel-invite"));
        Assert.True(store.IsDismissed("2026-12-18-telegram-channel-invite"));
        // Dismissing again is a persisted no-op.
        Assert.True(store.Dismiss("2026-12-18-telegram-channel-invite"));
        var reopened = Open();
        Assert.True(reopened.IsDismissed("2026-12-18-telegram-channel-invite"));
        Assert.Equal(
            new[] { "2026-12-18-telegram-channel-invite" },
            reopened.DismissedIds);
    }

    [Theory]
    [InlineData(null)]
    [InlineData("")]
    [InlineData("bad id")]
    [InlineData("-leading")]
    public void InvalidDismissalIsRefusedAndWritesNothing(string? id)
    {
        var store = Open();
        Assert.False(store.Dismiss(id));
        Assert.False(File.Exists(StorePath));
    }

    [Fact]
    public void DismissedCapKeepsTheLastTwoHundred()
    {
        var ids = string.Join(",", Enumerable.Range(0, 200)
            .Select(i => $"\"id-{i}\""));
        Seed($"{{\"dismissed_ids\":[{ids}]}}");
        var store = Open();
        Assert.Equal(200, store.DismissedIds.Count);
        Assert.True(store.Dismiss("id-new"));
        Assert.Equal(200, store.DismissedIds.Count);
        Assert.False(store.IsDismissed("id-0"));
        Assert.True(store.IsDismissed("id-1"));
        Assert.True(store.IsDismissed("id-new"));
        Assert.Equal(200, Open().DismissedIds.Count);
    }

    [Fact]
    public void CounterPersistsAndSaturates()
    {
        var store = Open();
        Assert.Equal(1, store.RecordSuccessfulConnection());
        Assert.Equal(2, store.RecordSuccessfulConnection());
        Assert.Equal(2, Open().SuccessfulConnections);

        Seed("""{"successful_connections": 9999}""");
        Assert.Equal(10000, Open().RecordSuccessfulConnection());
        Seed("""{"successful_connections": 10000}""");
        Assert.Equal(10000, Open().RecordSuccessfulConnection());
        // A hand-edited count past the cap clamps on load.
        Seed("""{"successful_connections": 50000}""");
        Assert.Equal(10000, Open().SuccessfulConnections);
        Seed("""{"successful_connections": -4}""");
        Assert.Equal(0, Open().SuccessfulConnections);
    }

    [Fact]
    public void SessionGenerationCountsOncePerSession()
    {
        var store = Open();
        Assert.Equal(1, store.RecordSuccessfulConnection(7));
        // Exit switch and recovery inside the session recount
        // nothing.
        Assert.Equal(1, store.RecordSuccessfulConnection(7));
        Assert.Equal(2, store.RecordSuccessfulConnection(8));
        // A fresh process has no counted generation, so the
        // same number is a new proven connection there.
        Assert.Equal(3, Open().RecordSuccessfulConnection(8));
    }

    [Fact]
    public void WelcomeFlagPersists()
    {
        var store = Open();
        Assert.True(store.MarkWelcomeSeen());
        Assert.True(store.WelcomeSeen);
        Assert.True(store.MarkWelcomeSeen());
        Assert.True(Open().WelcomeSeen);
    }

    [Fact]
    public void CorruptFileLoadsAsDefaultsAndRewritesWhole()
    {
        Seed("{ this is not json");
        var store = Open();
        Assert.Equal(0, store.SuccessfulConnections);
        Assert.False(store.WelcomeSeen);
        Assert.Empty(store.DismissedIds);
        Assert.True(store.Dismiss("note"));
        var reopened = Open();
        Assert.True(reopened.IsDismissed("note"));
    }

    [Fact]
    public void WrongTypedFieldsFallBackOneByOne()
    {
        Seed("""
            {
              "dismissed_ids": ["kept", "bad id", 42, "kept"],
              "next_check_ms": -5,
              "successful_connections": "many",
              "welcome_seen": "yes"
            }
            """);
        var store = Open();
        Assert.Equal(new[] { "kept" }, store.DismissedIds);
        Assert.Null(store.NextCheckAt);
        Assert.Equal(0, store.SuccessfulConnections);
        Assert.False(store.WelcomeSeen);
    }

    [Fact]
    public void NonObjectAndOversizeFilesLoadAsDefaults()
    {
        Seed("""["dismissed_ids"]""");
        Assert.Empty(Open().DismissedIds);
        Seed(new string('x', 1024 * 1024 + 1));
        Assert.Equal(0, Open().SuccessfulConnections);
    }

    [Fact]
    public void SaveIsAtomicAndLeavesNoTemp()
    {
        var store = Open();
        store.Dismiss("note");
        store.RecordSuccessfulConnection();
        store.MarkWelcomeSeen();
        Assert.Empty(Directory.GetFiles(_folder, "*.tmp"));
        using var doc = JsonDocument.Parse(File.ReadAllText(StorePath));
        var root = doc.RootElement;
        Assert.Equal(
            "note",
            root.GetProperty("dismissed_ids")[0].GetString());
        Assert.Equal(
            1, root.GetProperty("successful_connections").GetInt32());
        Assert.True(root.GetProperty("welcome_seen").GetBoolean());
        Assert.True(root.TryGetProperty("next_check_ms", out _));
    }

    [Fact]
    public void FailedSaveKeepsSessionStateButRollsCounterBack()
    {
        // The store path is a directory: every save fails.
        var folderPath = Path.Combine(_folder, "a-directory");
        Directory.CreateDirectory(folderPath);
        var store = new AnnouncementStore(folderPath);
        Assert.False(store.Dismiss("note"));
        Assert.True(store.IsDismissed("note"));
        Assert.False(store.MarkWelcomeSeen());
        Assert.True(store.WelcomeSeen);
        // Counting a connection that did not persist would
        // show a gated entry early, then hide it after restart.
        Assert.Equal(0, store.RecordSuccessfulConnection());
        Assert.Equal(0, store.SuccessfulConnections);
        Assert.Empty(Directory.GetFiles(_folder, "*.tmp"));
    }

    [Fact]
    public void QueueDrainsNewestFirstFromCache()
    {
        var store = Open();
        store.ReplaceCache(AnnouncementStore.Parse(
            """
            {"announcements": [
              {"id": "older", "body_en": "first in file"},
              {"id": "newer", "body_en": "last in file"}
            ]}
            """));
        Assert.Equal("newer",
            store.NextEligible("en", "1.0", Now)?.Id);
        Assert.True(store.Dismiss("newer"));
        Assert.Equal("older",
            store.NextEligible("fa", "1.0", Now)?.Id);
        Assert.True(store.Dismiss("older"));
        Assert.Null(store.NextEligible("en", "1.0", Now));
    }

    [Fact]
    public void ThresholdConnectionShowsGatedEntryFromCache()
    {
        var store = Open();
        store.ReplaceCache(Announcements.Parse(
            """
            {"announcements": [
              {"id": "invite", "body_en": "join",
               "min_successful_connections": 5}
            ]}
            """));
        for (var i = 0; i < 4; i++)
        {
            store.RecordSuccessfulConnection();
            Assert.Null(store.NextEligible("en", "1.0", Now));
        }
        Assert.Equal(5, store.RecordSuccessfulConnection());
        Assert.Equal("invite",
            store.NextEligible("en", "1.0", Now)?.Id);
    }

    [Fact]
    public async Task FetchSuccessStampsTheHourAndFillsCache()
    {
        var store = Open();
        var calls = 0;
        AnnouncementFetch fetch = _ =>
        {
            calls++;
            return Task.FromResult<string?>(
                """{"announcements":[{"id":"note","body_en":"hi"}]}""");
        };
        Assert.Equal(
            AnnouncementFetchResult.Fetched,
            await store.FetchIfDueAsync(fetch, Now));
        Assert.Equal(1, calls);
        Assert.Equal("note", store.NextEligible("en", "1.0", Now)?.Id);
        Assert.Equal(Now.AddHours(1), store.NextCheckAt);
        Assert.Equal(Now.AddHours(1), Open().NextCheckAt);

        // Inside the hour the delegate is never called.
        Assert.Equal(
            AnnouncementFetchResult.Throttled,
            await store.FetchIfDueAsync(fetch, Now.AddMinutes(59)));
        Assert.Equal(1, calls);
        // At the hour exactly, the next connection asks.
        Assert.Equal(
            AnnouncementFetchResult.Fetched,
            await store.FetchIfDueAsync(fetch, Now.AddHours(1)));
        Assert.Equal(2, calls);
    }

    [Fact]
    public async Task FetchReplacesTheQueue()
    {
        var store = Open();
        store.ReplaceCache(Announcements.Parse(
            """[{"id":"old","body_en":"x"}]"""));
        AnnouncementFetch fetch = _ => Task.FromResult<string?>(
            """[{"id":"new","body_en":"x"}]""");
        Assert.Equal(
            AnnouncementFetchResult.Fetched,
            await store.FetchIfDueAsync(fetch, Now));
        Assert.Equal("new", store.NextEligible("en", "1.0", Now)?.Id);
        Assert.Single(store.CachedEntries);
    }

    [Fact]
    public async Task BrokenFetchedFileIsEmptyCacheNotFailure()
    {
        var store = Open();
        AnnouncementFetch fetch = _ =>
            Task.FromResult<string?>("not json");
        Assert.Equal(
            AnnouncementFetchResult.Fetched,
            await store.FetchIfDueAsync(fetch, Now));
        Assert.Empty(store.CachedEntries);
        Assert.Equal(Now.AddHours(1), store.NextCheckAt);
    }

    [Fact]
    public async Task RefusedFetchRetriesInFifteenAndKeepsQueue()
    {
        var store = Open();
        store.ReplaceCache(Announcements.Parse(
            """[{"id":"queued","body_en":"x"}]"""));
        var calls = 0;
        AnnouncementFetch refused = _ =>
        {
            calls++;
            return Task.FromResult<string?>(null);
        };
        Assert.Equal(
            AnnouncementFetchResult.Refused,
            await store.FetchIfDueAsync(refused, Now));
        Assert.Equal(Now.AddMinutes(15), store.NextCheckAt);
        // A refused fetch still offers the in-memory queue.
        Assert.Equal("queued",
            store.NextEligible("en", "1.0", Now)?.Id);
        Assert.Equal(
            AnnouncementFetchResult.Throttled,
            await store.FetchIfDueAsync(refused, Now.AddMinutes(14)));
        Assert.Equal(1, calls);
        Assert.Equal(
            AnnouncementFetchResult.Refused,
            await store.FetchIfDueAsync(refused, Now.AddMinutes(15)));
        Assert.Equal(2, calls);
    }

    [Fact]
    public async Task OversizeBodyIsRefused()
    {
        var store = Open();
        AnnouncementFetch fetch = _ => Task.FromResult<string?>(
            new string('x', Announcements.MaxBodyChars + 1));
        Assert.Equal(
            AnnouncementFetchResult.Refused,
            await store.FetchIfDueAsync(fetch, Now));
        Assert.Equal(Now.AddMinutes(15), store.NextCheckAt);
        Assert.Empty(store.CachedEntries);
    }

    [Fact]
    public async Task ThrowingFetchFailsAndRetriesInFifteen()
    {
        var store = Open();
        store.ReplaceCache(Announcements.Parse(
            """[{"id":"queued","body_en":"x"}]"""));
        AnnouncementFetch fetch = _ =>
            throw new InvalidOperationException("tunnel dropped");
        Assert.Equal(
            AnnouncementFetchResult.Failed,
            await store.FetchIfDueAsync(fetch, Now));
        Assert.Equal(Now.AddMinutes(15), store.NextCheckAt);
        // The queue survives for the next round; Failed tells
        // the caller to offer nothing this round.
        Assert.Equal("queued",
            store.NextEligible("en", "1.0", Now)?.Id);
    }

    [Fact]
    public async Task DelegateTimeoutReadsAsFailedNotCancellation()
    {
        var store = Open();
        AnnouncementFetch fetch = _ =>
            throw new TaskCanceledException("its own timeout");
        Assert.Equal(
            AnnouncementFetchResult.Failed,
            await store.FetchIfDueAsync(fetch, Now));
        Assert.Equal(Now.AddMinutes(15), store.NextCheckAt);
    }

    [Fact]
    public async Task CallerCancellationStampsNothing()
    {
        var store = Open();
        var calls = 0;
        AnnouncementFetch fetch = _ =>
        {
            calls++;
            return Task.FromResult<string?>("[]");
        };
        using var cts = new CancellationTokenSource();
        cts.Cancel();
        await Assert.ThrowsAnyAsync<OperationCanceledException>(
            () => store.FetchIfDueAsync(fetch, Now, cts.Token));
        Assert.Equal(0, calls);
        Assert.Null(store.NextCheckAt);
    }

    [Fact]
    public async Task StoredThrottleInsideTheHourHolds()
    {
        var due = Now.AddMinutes(30).ToUnixTimeMilliseconds();
        Seed($"{{\"next_check_ms\":{due}}}");
        var store = Open();
        AnnouncementFetch fetch = _ =>
            Task.FromResult<string?>("[]");
        Assert.Equal(
            AnnouncementFetchResult.Throttled,
            await store.FetchIfDueAsync(fetch, Now));
    }

    [Fact]
    public async Task ImplausibleStoredThrottleReadsAsDue()
    {
        // Clock moved back or a hand-edited file: a stamp ten
        // hours out cannot honestly mean the one-hour road.
        var due = Now.AddHours(10).ToUnixTimeMilliseconds();
        Seed($"{{\"next_check_ms\":{due}}}");
        var store = Open();
        AnnouncementFetch fetch = _ =>
            Task.FromResult<string?>("[]");
        Assert.Equal(
            AnnouncementFetchResult.Fetched,
            await store.FetchIfDueAsync(fetch, Now));
        Assert.Equal(Now.AddHours(1), store.NextCheckAt);
    }

    [Fact]
    public async Task FetchIsSingleFlight()
    {
        var store = Open();
        var calls = 0;
        var release = new TaskCompletionSource<string?>();
        AnnouncementFetch fetch = _ =>
        {
            Interlocked.Increment(ref calls);
            return release.Task;
        };
        var first = store.FetchIfDueAsync(fetch, Now);
        var second = store.FetchIfDueAsync(fetch, Now);
        Assert.Equal(1, calls);
        release.SetResult(
            """{"announcements":[{"id":"note","body_en":"hi"}]}""");
        var results = await Task.WhenAll(first, second);
        Assert.Equal(1, calls);
        Assert.Contains(AnnouncementFetchResult.Fetched, results);
        Assert.Contains(AnnouncementFetchResult.Throttled, results);
        Assert.Equal("note", store.NextEligible("en", "1.0", Now)?.Id);
    }

    [Fact]
    public async Task NullFetchDelegateIsAProgrammingError()
    {
        var store = Open();
        await Assert.ThrowsAsync<ArgumentNullException>(
            () => store.FetchIfDueAsync(null!, Now));
    }
}
