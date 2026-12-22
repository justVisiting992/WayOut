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
// count while ungated entries behind it still show, and an
// entry carrying dismiss_delay_seconds holds dismissal for
// that many whole seconds inside the cap, a broken value
// skipping the entry whole. Body links:
// https links are found in both languages, unsafe schemes and
// userinfo are rejected, sentence punctuation is trimmed, and a
// missing language falls back in the copied order. Markdown:
// the body styles through the release-notes parser with the
// bare https road on, italic is fenced so snake_case and
// multiplication stay literal, HTML stands literal whole,
// unsafe links stand plain, malformed marks stand literal, and
// the tappable-link cap holds across markdown and bare links
// together. Bundled donation: the same entry
// announcements.json carries rides in the build, merged
// newest into the persisted or fetched queue, a same-id
// persisted or remote entry overriding it whole, so an
// updated install whose counter already stands at ten meets
// it before connecting on the first launch with no fetch
// yet, its counter and dismissals preserved exactly. Store:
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
    public void DismissDelayParsesFromTheFile()
    {
        var parsed = Announcements.Parse(
            """
            {"announcements": [
              {"id": "undelayed", "body_en": "x"},
              {"id": "delayed", "body_en": "x",
               "dismiss_delay_seconds": 5},
              {"id": "camel", "body_en": "x",
               "dismissDelaySeconds": 3},
              {"id": "integral-double", "body_en": "x",
               "dismiss_delay_seconds": 5.0},
              {"id": "zero", "body_en": "x",
               "dismiss_delay_seconds": 0},
              {"id": "explicit-null", "body_en": "x",
               "dismiss_delay_seconds": null},
              {"id": "null-and-camel", "body_en": "x",
               "dismiss_delay_seconds": null,
               "dismissDelaySeconds": 7},
              {"id": "agreeing", "body_en": "x",
               "dismiss_delay_seconds": 4,
               "dismissDelaySeconds": 4},
              {"id": "at-cap", "body_en": "x",
               "dismiss_delay_seconds": 60}
            ]}
            """);
        Assert.Equal(
            new[] { 0, 5, 3, 5, 0, 0, 7, 4, 60 },
            parsed.Select(e => e.DismissDelaySeconds));
    }

    [Fact]
    public void InvalidDismissDelaySkipsTheEntry()
    {
        // A present but broken delay must never read as no
        // delay, and never hold the user past the cap: the
        // entry is skipped whole either way.
        var parsed = Announcements.Parse(
            """
            {"announcements": [
              {"id": "negative", "body_en": "x",
               "dismiss_delay_seconds": -1},
              {"id": "over-cap", "body_en": "x",
               "dismiss_delay_seconds": 61},
              {"id": "fraction", "body_en": "x",
               "dismiss_delay_seconds": 2.5},
              {"id": "text", "body_en": "x",
               "dismiss_delay_seconds": "5"},
              {"id": "boolean", "body_en": "x",
               "dismiss_delay_seconds": true},
              {"id": "object", "body_en": "x",
               "dismiss_delay_seconds": {"n": 5}},
              {"id": "huge", "body_en": "x",
               "dismiss_delay_seconds": 99999999999999999999},
              {"id": "disagreeing", "body_en": "x",
               "dismiss_delay_seconds": 5,
               "dismissDelaySeconds": 3},
              {"id": "good", "body_en": "kept",
               "dismiss_delay_seconds": 5}
            ]}
            """);
        Assert.Equal(new[] { "good" }, parsed.Select(e => e.Id));
    }

    [Fact]
    public void DonationAnnouncementShapeParses()
    {
        // The donation announcement shape: gated on proven
        // connections, held five seconds before dismissal,
        // Support beside Not now, all fields riding the one
        // entry.
        var parsed = Announcements.Parse(
            "{\"announcements\":[{" +
            "\"id\":\"2026-12-21-support-wayout\"," +
            "\"body_en\":\"WayOut needs your love\"," +
            "\"min_successful_connections\":10," +
            "\"dismiss_delay_seconds\":5," +
            "\"action\":\"donation\"}]}");
        var entry = Assert.Single(parsed);
        Assert.Equal(10, entry.MinSuccessfulConnections);
        Assert.Equal(5, entry.DismissDelaySeconds);
        Assert.Equal(AnnouncementAction.Donation, entry.Action);
    }

    [Fact]
    public void ActionParsesOnlyTheKnownWord()
    {
        var parsed = Announcements.Parse(
            """
            {"announcements": [
              {"id": "plain", "body_en": "x"},
              {"id": "empty", "body_en": "x", "action": ""},
              {"id": "null", "body_en": "x", "action": null},
              {"id": "donation", "body_en": "x",
               "action": "donation"},
              {"id": "spaced", "body_en": "x",
               "action": " Donation "}
            ]}
            """);
        Assert.Equal(
            new[]
            {
                AnnouncementAction.None,
                AnnouncementAction.None,
                AnnouncementAction.None,
                AnnouncementAction.Donation,
                AnnouncementAction.Donation,
            },
            parsed.Select(e => e.Action));
    }

    [Fact]
    public void InvalidActionSkipsTheEntry()
    {
        // An action this build does not know, or a value that
        // is not text, is a broken entry: never a guessed
        // button, never a plain dialogue by accident.
        var parsed = Announcements.Parse(
            """
            {"announcements": [
              {"id": "unknown", "body_en": "x",
               "action": "subscribe"},
              {"id": "number", "body_en": "x", "action": 1},
              {"id": "boolean", "body_en": "x", "action": true},
              {"id": "object", "body_en": "x",
               "action": {"kind": "donation"}},
              {"id": "array", "body_en": "x",
               "action": ["donation"]},
              {"id": "good", "body_en": "kept",
               "action": "donation"}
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

public class AnnouncementMarkdownTests
{
    private static List<NoteSegment> Segments(string body) =>
        Announcements.ParseBodyMarkdown(body)
            .SelectMany(b => b.Segments).ToList();

    [Fact]
    public void HeadingsListsAndInlineMarksStyle()
    {
        var blocks = Announcements.ParseBodyMarkdown(
            "# News\n\n" +
            "Hello **bold** and *star* and _under_ and `code` " +
            "and [site](https://example.com/page) and " +
            "https://t.me/WayOut_Proxy.\n\n" +
            "- one\n  - nested *deep*\n1. first\n2) second");
        Assert.Equal(
            new[]
            {
                "heading", "paragraph", "bullet", "bullet",
                "numbered", "numbered",
            },
            blocks.Select(b => b.Kind));
        Assert.Equal(1, blocks[0].Level);
        Assert.Equal("News", blocks[0].Text);
        Assert.Equal(
            new[]
            {
                "text", "bold", "text", "italic", "text",
                "italic", "text", "code", "text", "link",
                "text", "link", "text",
            },
            blocks[1].Segments.Select(s => s.Kind));
        Assert.Equal(
            "Hello bold and star and under and code and site " +
            "and https://t.me/WayOut_Proxy.",
            blocks[1].Text);
        Assert.Equal(
            "https://example.com/page",
            blocks[1].Segments[9].Url);
        Assert.Equal(
            "https://t.me/WayOut_Proxy",
            blocks[1].Segments[11].Url);
        Assert.Equal(0, blocks[2].Depth);
        Assert.Equal(1, blocks[3].Depth);
        Assert.Equal("nested deep", blocks[3].Text);
        Assert.Equal("1", blocks[4].Number);
        Assert.Equal("2", blocks[5].Number);
    }

    [Fact]
    public void BoldItalicAndUnderscoreBoldStyle()
    {
        var segments = Segments("***both*** and __strong__");
        Assert.Equal(
            new[] { "bolditalic", "text", "bold" },
            segments.Select(s => s.Kind));
        Assert.Equal("both", segments[0].Text);
        Assert.Equal("strong", segments[2].Text);
    }

    [Fact]
    public void ItalicFencesKeepOrdinaryWritingLiteral()
    {
        // snake_case, glued stars, multiplication, globs and
        // spaced marks are writing, not emphasis.
        var body = "snake_case_name and a*b and 2 * 3 * 4 and " +
                   "*.txt and *.md and * spaced * and _ spaced _";
        var segment = Assert.Single(Segments(body));
        Assert.Equal("text", segment.Kind);
        Assert.Equal(body, segment.Text);
    }

    [Fact]
    public void HtmlStandsLiteralWhole()
    {
        var body = "<b>bold</b> " +
                   "<a href=\"https://example.com\">site</a> " +
                   "<script>alert(1)</script>";
        var segment = Assert.Single(Segments(body));
        Assert.Equal("text", segment.Kind);
        Assert.Equal(body, segment.Text);
    }

    [Fact]
    public void UnsafeLinksStandPlain()
    {
        var blocks = Announcements.ParseBodyMarkdown(
            "[http](http://example.com) " +
            "[js](javascript:alert(1)) http://example.com " +
            "https://user@example.com/x https://localhost/x");
        Assert.DoesNotContain(
            blocks.SelectMany(b => b.Segments),
            s => s.Kind == "link");
        Assert.Equal(
            "http js http://example.com " +
            "https://user@example.com/x https://localhost/x",
            Assert.Single(blocks).Text);
    }

    [Fact]
    public void MalformedMarksStandLiteral()
    {
        var body = "**bold and *italic and `code and " +
                   "[label](https://example.com";
        var blocks = Announcements.ParseBodyMarkdown(body);
        var block = Assert.Single(blocks);
        // The broken marks are literal words; the address the
        // author wrote still links on the bare road.
        Assert.Equal(body, block.Text);
        Assert.DoesNotContain(
            block.Segments, s => s.Kind is "bold" or "italic"
                or "code");
        var link = Assert.Single(
            block.Segments, s => s.Kind == "link");
        Assert.Equal("https://example.com", link.Url);
        Assert.Equal(
            "[label](",
            string.Concat(block.Segments
                .TakeWhile(s => s.Kind != "link")
                .Select(s => s.Text))[^8..]);
    }

    [Fact]
    public void EmptyLabelAndEmptyTargetStandLiteral()
    {
        var body = "[](https://example.com) and [label]() end";
        var block = Assert.Single(
            Announcements.ParseBodyMarkdown(body));
        Assert.Equal(body, block.Text);
        // Only the bare address inside the empty label links;
        // no markdown link is invented from either shape.
        var link = Assert.Single(
            block.Segments, s => s.Kind == "link");
        Assert.Equal("https://example.com", link.Text);
    }

    [Fact]
    public void CodeKeepsItsMarksLiteral()
    {
        var segment = Assert.Single(Segments(
            "`**not bold** <b> https://example.com`"));
        Assert.Equal("code", segment.Kind);
        Assert.Equal(
            "**not bold** <b> https://example.com",
            segment.Text);
    }

    [Fact]
    public void LabelMarksShowAsWords()
    {
        var segment = Assert.Single(Segments(
            "[**bold** *it* `code`](https://example.com)"));
        Assert.Equal("link", segment.Kind);
        Assert.Equal("bold it code", segment.Text);
    }

    [Fact]
    public void BareLinksTrimProsePunctuation()
    {
        var links = Segments(
                "ببین https://example.com/a؟ و " +
                "(https://example.com/b).")
            .Where(s => s.Kind == "link").ToList();
        Assert.Equal(
            new[]
            {
                "https://example.com/a",
                "https://example.com/b",
            },
            links.Select(s => s.Url));
    }

    [Fact]
    public void LinkCapHoldsAcrossMarkdownAndBare()
    {
        var markdown = string.Join(" ", Enumerable.Range(0, 6)
            .Select(i => $"[l{i}](https://example.com/{i})"));
        var bare = string.Join(" ", Enumerable.Range(6, 6)
            .Select(i => $"https://example.com/{i}"));
        var segments = Segments(markdown + " " + bare);
        Assert.Equal(
            Announcements.MaxBodyLinks,
            segments.Count(s => s.Kind == "link"));
        // Past the cap the words stand plain, never dropped.
        Assert.Contains(
            segments,
            s => s.Kind == "text" &&
                 s.Text.Contains("https://example.com/11"));
    }

    [Fact]
    public void PlainSentenceIsOnePlainParagraph()
    {
        // The first-run shape: a plain sentence parses to the
        // one paragraph the dialogue always showed.
        var body = "The first tries can take longer. One or " +
                   "two slow or failed first tries are normal.";
        var block = Assert.Single(
            Announcements.ParseBodyMarkdown(body));
        Assert.Equal("paragraph", block.Kind);
        Assert.Equal(body, block.Text);
        var segment = Assert.Single(block.Segments);
        Assert.Equal("text", segment.Kind);
        Assert.Equal(body, segment.Text);
    }

    [Fact]
    public void BulletContinuationKeepsItsMarks()
    {
        var block = Assert.Single(
            Announcements.ParseBodyMarkdown(
                "- first *one*\n  continued _two_"));
        Assert.Equal("bullet", block.Kind);
        Assert.Equal("first one continued two", block.Text);
        Assert.Equal(
            2, block.Segments.Count(s => s.Kind == "italic"));
    }

    [Theory]
    [InlineData(null)]
    [InlineData("")]
    [InlineData("   ")]
    [InlineData("---")]
    public void NothingToStyleIsNoBlocks(string? body)
    {
        Assert.Empty(Announcements.ParseBodyMarkdown(body));
    }
}

public class AnnouncementDismissDelayTests
{
    [Theory]
    [InlineData(5.0, 5)]
    [InlineData(4.999, 5)]
    [InlineData(4.0, 4)]
    [InlineData(1.001, 2)]
    [InlineData(1.0, 1)]
    [InlineData(0.001, 1)]
    [InlineData(0.0, 0)]
    [InlineData(-3.0, 0)]
    [InlineData(3600.0, 60)]
    public void CountdownReadsWholeSecondsStillToWait(
        double remainingSeconds, int want) =>
        Assert.Equal(want, Announcements.DismissRemainingSeconds(
            TimeSpan.FromSeconds(remainingSeconds)));

    [Fact]
    public void NoRoadDismissesWhileTheDelayHolds()
    {
        // The one gate every road asks: held for any wait
        // left, free exactly at zero, never a beat early.
        Assert.False(Announcements.CanDismiss(
            TimeSpan.FromSeconds(5)));
        Assert.False(Announcements.CanDismiss(
            TimeSpan.FromMilliseconds(1)));
        Assert.True(Announcements.CanDismiss(TimeSpan.Zero));
        Assert.True(Announcements.CanDismiss(
            TimeSpan.FromSeconds(-1)));
    }

    [Theory]
    // open, window, minimized, covered, reduced, high
    // contrast, want
    [InlineData(true, true, false, false, false, false, true)]
    [InlineData(false, true, false, false, false, false, false)]
    [InlineData(true, false, false, false, false, false, false)]
    [InlineData(true, true, true, false, false, false, false)]
    [InlineData(true, true, false, true, false, false, false)]
    [InlineData(true, true, false, false, true, false, false)]
    [InlineData(true, true, false, false, false, true, false)]
    public void GlowRunsOnlyWhileTheAnnouncementIsOnScreen(
        bool open, bool windowVisible, bool minimized,
        bool covered, bool reducedMotion, bool highContrast,
        bool want) =>
        Assert.Equal(want, Announcements.ShouldAnimateGlow(
            open, windowVisible, minimized, covered,
            reducedMotion, highContrast));

    [Fact]
    public void GlowWashKeepsOnSurfaceTextAtContrast()
    {
        // The wash at its shipped strength over the sheet
        // surface, worst stop of the flow, glow spot at full
        // tenth on top: onSurface words clear 4.5:1 in the
        // three default palettes, light stops deepened the
        // donation road. The words stand constant; only the
        // ground under them flows.
        // Surface is surfaceContainerLow, the sheet ground.
        var cases = new[]
        {
            (Surface: ((byte)0x0F, (byte)0x14, (byte)0x1F),
             OnSurface: ((byte)0xF1, (byte)0xF5, (byte)0xF9),
             Stops: DonationGlow.Stops(
                 (0x10, 0xE5, 0x9B), (0x38, 0xBD, 0xF8),
                 (0xA7, 0x8B, 0xFA), (0x04, 0x14, 0x0D))),
            (Surface: ((byte)0xFF, (byte)0xFF, (byte)0xFF),
             OnSurface: ((byte)0x0F, (byte)0x17, (byte)0x2A),
             Stops: DonationGlow.Stops(
                 (0x05, 0x96, 0x69), (0x02, 0x84, 0xC7),
                 (0x7C, 0x3A, 0xED), (0xFF, 0xFF, 0xFF))),
            (Surface: ((byte)0x00, (byte)0x00, (byte)0x00),
             OnSurface: ((byte)0xFF, (byte)0xFF, (byte)0xFF),
             Stops: DonationGlow.Stops(
                 (0x00, 0xFF, 0xA6), (0x38, 0xBD, 0xF8),
                 (0xC4, 0xB5, 0xFD), (0x04, 0x14, 0x0D))),
        };
        foreach (var (surface, onSurface, stops) in cases)
        foreach (var stop in stops)
        {
            var ground = Blend(Blend(surface, stop,
                    Announcements.GlowWashOpacity),
                (0xFF, 0xFF, 0xFF), 0.10);
            Assert.True(Contrast(onSurface, ground) >= 4.5,
                $"onSurface {onSurface} over wash {ground} " +
                "under contrast");
        }
    }

    private static (byte R, byte G, byte B) Blend(
        (byte R, byte G, byte B) baseColor,
        (byte R, byte G, byte B) over, double alpha) =>
        ((byte)Math.Round(baseColor.R * (1 - alpha) +
            over.R * alpha),
         (byte)Math.Round(baseColor.G * (1 - alpha) +
            over.G * alpha),
         (byte)Math.Round(baseColor.B * (1 - alpha) +
            over.B * alpha));

    private static double Contrast(
        (byte R, byte G, byte B) a,
        (byte R, byte G, byte B) b)
    {
        var (hi, lo) = DonationGlow.Luminance(a) >
            DonationGlow.Luminance(b)
            ? (DonationGlow.Luminance(a),
                DonationGlow.Luminance(b))
            : (DonationGlow.Luminance(b),
                DonationGlow.Luminance(a));
        return (hi + 0.05) / (lo + 0.05);
    }
}

public class AnnouncementPowerBlockTests
{
    [Fact]
    public void ConnectIsHeldWhilePowerIsBlocked()
    {
        // Hero, tray, second launch and connect-on-start all
        // ask this one gate; disconnect is never held.
        var intents = new AppIntents();
        var connects = 0;
        var disconnects = 0;
        intents.ConnectRequested += () => connects++;
        intents.DisconnectRequested += () => disconnects++;
        intents.Connect();
        Assert.Equal(1, connects);
        intents.PowerBlocked = true;
        intents.Connect();
        intents.Connect();
        Assert.Equal(1, connects);
        intents.Disconnect();
        Assert.Equal(1, disconnects);
        intents.PowerBlocked = false;
        intents.Connect();
        Assert.Equal(2, connects);
    }
}

public class BundledDonationMergeTests
{
    [Fact]
    public void BundledEntryIsTheRemoteEntryWordForWord()
    {
        // The same entry announcements.json carries: every
        // language, the gate, the delay and the action. A
        // drift between bundle and file would show two
        // different asks under one id.
        var entry = Announcements.BundledDonation;
        Assert.Equal("2026-12-21-support-wayout", entry.Id);
        Assert.Equal(
            Announcements.BundledDonationId, entry.Id);
        Assert.Equal("از من حمایت کنید", entry.TitleFa);
        Assert.Equal("Support Me", entry.TitleEn);
        Assert.Equal("支持我", entry.TitleZh);
        Assert.Equal("Поддержите меня", entry.TitleRu);
        Assert.Equal(
            "WayOut رایگان و مستقل است و یک توسعه‌دهنده آن را می‌سازد. زنده نگه داشتنش وقت و تلاش زیادی می‌خواهد. اگر به کارتان آمده، لطفاً کمک مالی را در نظر بگیرید.",
            entry.BodyFa);
        Assert.Equal(
            "WayOut is free and independent, made by one developer. Keeping it alive takes a lot of time and effort. If it helped you, please consider a donation.",
            entry.BodyEn);
        Assert.Equal(
            "WayOut 免费且独立，由一位开发者制作。维护它需要很多时间和精力。如果它帮到了你，请考虑捐赠支持。",
            entry.BodyZh);
        Assert.Equal(
            "WayOut бесплатный и независимый, его делает один разработчик. Поддерживать проект требует много времени и сил. Если он вам помог, пожалуйста, подумайте о пожертвовании.",
            entry.BodyRu);
        Assert.Equal("", entry.LinkUrl);
        Assert.Null(entry.ExpiresAtMs);
        Assert.Equal("", entry.MinVersion);
        Assert.Equal("", entry.MaxVersion);
        Assert.Equal(10, entry.MinSuccessfulConnections);
        Assert.Equal(5, entry.DismissDelaySeconds);
        Assert.Equal(AnnouncementAction.Donation, entry.Action);
    }

    [Fact]
    public void MergeSeatsTheBundleNewestWhenAbsent()
    {
        Assert.Equal(
            Announcements.BundledDonationId,
            Assert.Single(
                Announcements.WithBundledDonation(null)).Id);
        Assert.Equal(
            Announcements.BundledDonationId,
            Assert.Single(Announcements.WithBundledDonation(
                Array.Empty<Announcement>())).Id);
        var older = Announcements.Parse(
            "[{\"id\":\"older\",\"body_en\":\"x\"}]");
        Assert.Equal(
            new[] { "older", Announcements.BundledDonationId },
            Announcements.WithBundledDonation(older)
                .Select(e => e.Id));
    }

    [Fact]
    public void MergeLetsTheSameIdOverrideInPosition()
    {
        var queue = Announcements.Parse(
            "[{\"id\":\"" + Announcements.BundledDonationId +
            "\",\"body_en\":\"override words\"}," +
            "{\"id\":\"newer\",\"body_en\":\"x\"}]");
        var merged = Announcements.WithBundledDonation(queue);
        Assert.Equal(
            new[]
            {
                Announcements.BundledDonationId, "newer",
            },
            merged.Select(e => e.Id));
        Assert.Equal("override words", merged[0].BodyEn);
        // Duplicate same-id entries stand as parsed; the
        // bundle adds no third copy.
        var duplicates = Announcements.Parse(
            "[{\"id\":\"" + Announcements.BundledDonationId +
            "\",\"body_en\":\"one\"},{\"id\":\"" +
            Announcements.BundledDonationId +
            "\",\"body_en\":\"two\"}]");
        Assert.Equal(
            2,
            Announcements.WithBundledDonation(duplicates).Count);
    }

    [Fact]
    public void MergeEvictsNothingAtTheParserCap()
    {
        var full = Announcements.Parse(
            "[" + string.Join(",", Enumerable.Range(0, 20)
                .Select(i =>
                    "{\"id\":\"e" + i +
                    "\",\"body_en\":\"x\"}")) +
            "]");
        var merged = Announcements.WithBundledDonation(full);
        Assert.Equal(21, merged.Count);
        Assert.Equal("e0", merged[0].Id);
        Assert.Equal(
            Announcements.BundledDonationId, merged[^1].Id);
    }

    [Fact]
    public void BundledGateAndDismissalDecideShowing()
    {
        var merged = Announcements.WithBundledDonation(null);
        Assert.Null(Announcements.Eligible(
            merged, Array.Empty<string>(), "1.0", 0, 9));
        Assert.Equal(
            Announcements.BundledDonationId,
            Announcements.Eligible(
                merged, Array.Empty<string>(), "1.0", 0, 10)?.Id);
        Assert.Null(Announcements.Eligible(
            merged,
            new[] { Announcements.BundledDonationId },
            "1.0", 0, 25));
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
        // The bundled donation entry stands in the merged
        // queue from the first launch, gated at ten, so a
        // fresh counter meets nothing yet.
        var bundled = Assert.Single(store.CachedEntries);
        Assert.Equal(
            Announcements.BundledDonationId, bundled.Id);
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
    public async Task FetchedQueuePersistsAcrossProcesses()
    {
        // The launch road: fetched through the tunnel in one
        // session, offered before connecting in the next, no
        // fetch and never direct.
        var store = Open();
        AnnouncementFetch fetch = _ => Task.FromResult<string?>(
            "{\"announcements\":[{" +
            "\"id\":\"2026-12-21-support-wayout\"," +
            "\"body_en\":\"WayOut needs your love\"," +
            "\"min_successful_connections\":10," +
            "\"dismiss_delay_seconds\":5," +
            "\"action\":\"donation\"}]}");
        Assert.Equal(
            AnnouncementFetchResult.Fetched,
            await store.FetchIfDueAsync(fetch, Now));
        var reopened = Open();
        // The fetched entry overrides the bundled copy with
        // the same id: one copy stands, never two.
        var entry = Assert.Single(reopened.CachedEntries);
        Assert.Equal(
            "WayOut needs your love", entry.BodyEn);
        Assert.Equal(AnnouncementAction.Donation, entry.Action);
        Assert.Equal(5, entry.DismissDelaySeconds);
        Assert.Equal(10, entry.MinSuccessfulConnections);
    }

    [Fact]
    public void LaunchGateReadsPreviousSessionsCount()
    {
        // The updated install: ten proven connections in
        // previous sessions, a persisted queue that predates
        // the donation entry, and no fetch yet. The bundled
        // entry stands at launch before any connect, newest
        // in the merged queue, ahead of the older persisted
        // invite, which drains after it. Nine connections:
        // it waits. Dismissed in a previous session stays
        // dismissed at launch, Support and Not now alike.
        var telegram = "\"cached_announcements\":[{" +
            "\"id\":\"2026-12-18-telegram-channel-invite\"," +
            "\"body_en\":\"join\"," +
            "\"min_successful_connections\":5}]";
        Seed("{\"successful_connections\":10," + telegram + "}");
        var store = Open();
        var entry = store.NextEligible("en", "1.0", Now);
        Assert.Equal(
            Announcements.BundledDonationId, entry?.Id);
        Assert.Equal(AnnouncementAction.Donation, entry?.Action);
        Assert.Equal(10, entry?.MinSuccessfulConnections);
        Assert.Equal(5, entry?.DismissDelaySeconds);
        Assert.Equal(
            new[]
            {
                "2026-12-18-telegram-channel-invite",
                Announcements.BundledDonationId,
            },
            store.CachedEntries.Select(e => e.Id));
        Assert.True(store.Dismiss(
            Announcements.BundledDonationId));
        Assert.Equal(
            "2026-12-18-telegram-channel-invite",
            store.NextEligible("en", "1.0", Now)?.Id);

        // Past the gate with no persisted queue at all, the
        // bundled entry still stands before connecting.
        Seed("{\"successful_connections\":25}");
        Assert.Equal(
            Announcements.BundledDonationId,
            Open().NextEligible("fa", "1.0", Now)?.Id);
        Seed("{\"successful_connections\":9," + telegram + "}");
        Assert.Equal(
            "2026-12-18-telegram-channel-invite",
            Open().NextEligible("en", "1.0", Now)?.Id);
        Seed("{\"successful_connections\":9}");
        Assert.Null(Open().NextEligible("en", "1.0", Now));
        Seed("{\"successful_connections\":10," +
            "\"dismissed_ids\":[\"" +
            Announcements.BundledDonationId + "\"]}");
        Assert.Null(Open().NextEligible("en", "1.0", Now));
    }

    [Fact]
    public void MigrationPreservesCounterAndDismissals()
    {
        // A store file an earlier version wrote, counter well
        // past the gate, loads whole: counter, dismissed ids
        // and welcome flag preserved exactly, the bundled
        // entry merged over its queue, and the first mutation
        // writes the same counter back. The bundled copy
        // itself never enters the store file, so no older
        // build's words can shadow a later build's bundle.
        Seed("{\"successful_connections\":17," +
            "\"dismissed_ids\":[\"old-note\"]," +
            "\"welcome_seen\":true," +
            "\"cached_announcements\":[{" +
            "\"id\":\"2026-12-18-telegram-channel-invite\"," +
            "\"body_en\":\"join\"," +
            "\"min_successful_connections\":5}]}");
        var store = Open();
        Assert.Equal(17, store.SuccessfulConnections);
        Assert.True(store.WelcomeSeen);
        Assert.Equal(new[] { "old-note" }, store.DismissedIds);
        Assert.Equal(
            Announcements.BundledDonationId,
            store.NextEligible("en", "1.0", Now)?.Id);
        Assert.True(store.Dismiss(
            Announcements.BundledDonationId));
        var reopened = Open();
        Assert.Equal(17, reopened.SuccessfulConnections);
        Assert.True(reopened.WelcomeSeen);
        Assert.Equal(
            new[]
            {
                "old-note",
                Announcements.BundledDonationId,
            },
            reopened.DismissedIds);
        Assert.Equal(
            "2026-12-18-telegram-channel-invite",
            reopened.NextEligible("en", "1.0", Now)?.Id);
        using var doc = JsonDocument.Parse(
            File.ReadAllText(StorePath));
        Assert.Equal(
            17,
            doc.RootElement
                .GetProperty("successful_connections")
                .GetInt32());
        Assert.DoesNotContain(
            doc.RootElement
                .GetProperty("cached_announcements")
                .EnumerateArray(),
            item => item.GetProperty("id").GetString() ==
                Announcements.BundledDonationId);
    }

    [Fact]
    public void PersistedSameIdOverridesTheBundledEntry()
    {
        // A queue fetched before the update already carries
        // the entry, in the maintainer's later words: those
        // words stand at launch, one copy, in queue position,
        // and the bundled copy never resurrects beside them.
        Seed("{\"successful_connections\":10," +
            "\"cached_announcements\":[{" +
            "\"id\":\"" + Announcements.BundledDonationId +
            "\",\"body_en\":\"persisted words\"," +
            "\"min_successful_connections\":10," +
            "\"dismiss_delay_seconds\":5," +
            "\"action\":\"donation\"},{\"id\":\"newer\"," +
            "\"body_en\":\"after it\"}]}");
        var store = Open();
        Assert.Equal(
            new[]
            {
                Announcements.BundledDonationId, "newer",
            },
            store.CachedEntries.Select(e => e.Id));
        Assert.True(store.Dismiss("newer"));
        Assert.Equal(
            "persisted words",
            store.NextEligible("en", "1.0", Now)?.BodyEn);
    }

    [Fact]
    public async Task RemoteSameIdOverridesTheBundledEntry()
    {
        // The fetch after connecting brings the same id in
        // new words, regated and redelayed: the remote entry
        // stands whole, the bundled copy gone, and it
        // persists as the override for the next launch. The
        // counter the update migrated is untouched by the
        // fetch.
        Seed("{\"successful_connections\":10}");
        var store = Open();
        AnnouncementFetch fetch = _ => Task.FromResult<string?>(
            "{\"announcements\":[{\"id\":\"" +
            Announcements.BundledDonationId +
            "\",\"title_en\":\"Remote title\"," +
            "\"body_en\":\"remote words\"," +
            "\"min_successful_connections\":3," +
            "\"dismiss_delay_seconds\":2," +
            "\"action\":\"donation\"}]}");
        Assert.Equal(
            AnnouncementFetchResult.Fetched,
            await store.FetchIfDueAsync(fetch, Now));
        var entry = Assert.Single(store.CachedEntries);
        Assert.Equal("remote words", entry.BodyEn);
        Assert.Equal(3, entry.MinSuccessfulConnections);
        Assert.Equal(2, entry.DismissDelaySeconds);
        Assert.Equal(
            "remote words",
            store.NextEligible("en", "1.0", Now)?.BodyEn);
        var reopened = Open();
        Assert.Equal(10, reopened.SuccessfulConnections);
        Assert.Equal(
            "remote words",
            Assert.Single(reopened.CachedEntries).BodyEn);
    }

    [Fact]
    public async Task RemoteRegateRetiresTheBundledEntry()
    {
        // The maintainer regates the same id past this
        // machine's counter from the file: the override
        // stands and the bundled copy, gate ten and all,
        // never resurrects under it.
        Seed("{\"successful_connections\":10}");
        var store = Open();
        AnnouncementFetch fetch = _ => Task.FromResult<string?>(
            "{\"announcements\":[{\"id\":\"" +
            Announcements.BundledDonationId +
            "\",\"body_en\":\"later\"," +
            "\"min_successful_connections\":20," +
            "\"action\":\"donation\"}]}");
        Assert.Equal(
            AnnouncementFetchResult.Fetched,
            await store.FetchIfDueAsync(fetch, Now));
        Assert.Single(store.CachedEntries);
        Assert.Null(store.NextEligible("en", "1.0", Now));
        Assert.Null(Open().NextEligible("en", "1.0", Now));
    }

    [Fact]
    public async Task FetchWithoutTheEntryKeepsTheBundledOne()
    {
        // A fetched file with no donation entry does not
        // silence the bundle: it merges newest over the
        // fetched queue, shows first at the gate, drains to
        // the fetched entry, and stands again next launch
        // from the bundle alone until dismissed.
        Seed("{\"successful_connections\":10}");
        var store = Open();
        AnnouncementFetch fetch = _ => Task.FromResult<string?>(
            "{\"announcements\":[{\"id\":\"note\"," +
            "\"body_en\":\"hi\"}]}");
        Assert.Equal(
            AnnouncementFetchResult.Fetched,
            await store.FetchIfDueAsync(fetch, Now));
        Assert.Equal(
            new[] { "note", Announcements.BundledDonationId },
            store.CachedEntries.Select(e => e.Id));
        Assert.Equal(
            Announcements.BundledDonationId,
            store.NextEligible("en", "1.0", Now)?.Id);
        var reopened = Open();
        Assert.Equal(
            Announcements.BundledDonationId,
            reopened.NextEligible("en", "1.0", Now)?.Id);
        Assert.True(reopened.Dismiss(
            Announcements.BundledDonationId));
        Assert.Equal(
            "note",
            Open().NextEligible("en", "1.0", Now)?.Id);
    }

    [Fact]
    public void PersistedQueueReparsesAndDropsBrokenEntries()
    {
        Seed("{\"cached_announcements\":[" +
            "{\"id\":\"good\",\"body_en\":\"x\"}," +
            "{\"id\":\"bad-action\",\"body_en\":\"x\"," +
            "\"action\":\"subscribe\"}," +
            "{\"id\":\"bad-delay\",\"body_en\":\"x\"," +
            "\"dismiss_delay_seconds\":61}]}");
        Assert.Equal(
            new[] { "good", Announcements.BundledDonationId },
            Open().CachedEntries.Select(e => e.Id));
        Seed("{\"cached_announcements\":\"not a list\"}");
        Assert.Equal(
            Announcements.BundledDonationId,
            Assert.Single(Open().CachedEntries).Id);
    }

    [Fact]
    public void ReplacedQueuePersistsToo()
    {
        var store = Open();
        store.ReplaceCache(Announcements.Parse(
            "[{\"id\":\"queued\",\"body_en\":\"x\"," +
            "\"action\":\"donation\"}]"));
        var entries = Open().CachedEntries;
        Assert.Equal(
            new[] { "queued", Announcements.BundledDonationId },
            entries.Select(e => e.Id));
        Assert.Equal(
            AnnouncementAction.Donation, entries[0].Action);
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
        // The fetched queue replaced the old one; the bundled
        // entry merges over it, gated past this counter.
        Assert.Equal(
            new[] { "new", Announcements.BundledDonationId },
            store.CachedEntries.Select(e => e.Id));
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
        // The broken file fetched an empty queue; the bundled
        // entry alone stands in the merged queue, gated.
        Assert.Equal(
            Announcements.BundledDonationId,
            Assert.Single(store.CachedEntries).Id);
        Assert.Null(store.NextEligible("en", "1.0", Now));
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
        Assert.Equal(
            Announcements.BundledDonationId,
            Assert.Single(store.CachedEntries).Id);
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
