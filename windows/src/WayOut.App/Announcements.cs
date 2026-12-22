// SPDX-License-Identifier: AGPL-3.0-only
// Announcements, ported line by line from Android
// app/src/main/java/app/wayout/engine/Announcements.kt (with
// docs/announcements.md and announcements.json as the contract):
// the maintainer pushes a message by editing announcements.json
// in the WayOut repo, installed apps pick it up after connecting
// and show it once, in a dialogue like the welcome dialogue. No
// release needed to announce, the file is public, and only the
// repo owner can push, so nobody else can inject one.
//
// Named adaptations at the Windows seams, everything else copied:
// - Fetching is a caller-supplied delegate, never dialed here.
//   The caller must route it through the serving SOCKS (the
//   domain-target tunnel road, Android's SocksHttp road), only
//   while serving runs. This module contains no network code at
//   all, so it can never leak beside the tunnel or fetch direct
//   by accident. Not connected means the caller does not call,
//   so no throttle stamp is written and the next connection asks.
// - Android SharedPreferences becomes one JSON file at a caller
//   path (DefaultPath sits beside settings.json), saved
//   atomically (temp file in the same folder, flushed to disk,
//   then moved over) so a dismissal or a counted connection
//   survives the process being killed right after it, the
//   commit-not-apply rule Android states. A missing, torn or
//   hand-mangled file loads as defaults field by field and
//   never throws; the next mutation rewrites it whole.
// - The first-run welcome flag (Android wayout_prefs
//   first_run_notice_shown, written the moment the panel
//   actually opens) lives in the same store as WelcomeSeen.
// - Language tags normalize ("fa-IR" reads as "fa") where
//   Android compares exact codes; the fallback order is copied.
// - org.json is lenient (single quotes, coerced values); the
//   parser here is strict JSON and coerces only numbers and
//   booleans to text, never objects or arrays. A documented
//   file parses identically on both.
// - A fetch that throws stamps the retry throttle and reports
//   Failed, and the caller offers nothing that round, exactly
//   Android's check returning null. A throttled check or a
//   refused fetch still offers the cached queue, so
//   dismissing one entry surfaces the next without a refetch.
// - The fetched queue persists in the same store file, parsed
//   entries written back in the file's own shape and reparsed
//   on load through the same validation. A launch can then
//   offer an eligible entry before connecting, on the
//   previous sessions' connection count, with no direct
//   fetch beside the tunnel: the fetch road stays SOCKS-only
//   after connecting, the launch road reads disk only.
// - The donation entry also rides bundled in the build
//   (BundledDonation, the same entry announcements.json
//   carries), merged into the queue at its newest end
//   whenever the persisted or freshly fetched queue holds
//   no entry with its id. An updated install whose counter
//   already stands at the gate therefore meets it before
//   connecting on the first launch, even when no fetch has
//   brought the entry down yet and the persisted queue
//   predates it. A persisted or remote entry with the same
//   id overrides the bundled copy whole, in its own queue
//   position, so the maintainer can retitle, regate, expire
//   or retire it from the file and the bundle never
//   resurrects the old words. The bundled copy itself is
//   never written into the store file: only the fetched
//   queue persists, so a later build's bundled words are
//   never shadowed by an older build's saved copy. Loading
//   an older store file preserves its counter and dismissed
//   ids exactly; the merge invents neither.
// - The session generation for the connection counter is a
//   long with a null sentinel instead of Android's Int and
//   Int.MIN_VALUE, so no real generation can collide with the
//   never-counted state. The parameterless record road counts
//   every call; the generation road is the Android contract.
//
// Invariants copied from Android: at most one entry shows at a
// time, newest (last in the file) first, never stacked. Shown
// once per id; every dismissal road remembers the id. Expiry
// and version targeting are honored before anything shows. An
// entry may carry min_successful_connections and stays hidden
// until this machine has that many successful proven
// connections; absent means no gate, and a gated entry never
// blocks an older ungated one behind it. An entry may also
// carry dismiss_delay_seconds (camelCase dismissDelaySeconds
// reads the same): the dialogue then holds every dismissal
// road shut for that many whole seconds, 0 to 60, Got it
// disabled under its countdown, so the message is read
// before it can be waved away. A present but broken value in
// either field skips the entry whole, never reads as no
// gate and never traps the user past the cap. An entry may
// carry action "donation": the dialogue then offers Support,
// opening the donation dialogue, beside a secondary Not now
// held by the dismiss delay, and scrim or Esc never dismiss
// it. Any other action value skips the entry whole, so a
// typo can never invent a button. The remote file is
// untrusted input even though only the owner pushes it:
// markdown-lite only through the release-notes parser (bold,
// italic, code, headings, bullets, numbered items, https
// links, bare https addresses), HTML literal, length caps, id
// shape validated, links https only, broken entries skipped, a
// broken file ignored silently. A
// typo can never break connecting or trap the user in a
// dialogue. The parsed cache persists across processes for
// the launch road; a restart offers it before connecting and
// refetches after connecting. The body cap is compared against
// the decoded body length in characters, a junk guard, not an
// exact byte budget.
using System.Globalization;
using System.IO;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;

namespace WayOut.App;

/// <summary>What an announcement's primary button does.
/// None is the plain dialogue, Got it beside an optional
/// link. Donation replaces the link road with Support,
/// opening the donation dialogue, and the dismissal road
/// becomes Not now under the dismiss delay.</summary>
public enum AnnouncementAction
{
    None,
    Donation,
}

/// <summary>One announcement, the Android Announcement value with
/// the same fields in the same order. Title, Body and LinkLabel
/// pick by language with the copied fallback: the asked language
/// first, then English, then Persian, then Chinese, then
/// Russian, first nonempty wins, so an announcement written in
/// one language still shows in every app language instead of
/// vanishing.</summary>
public sealed record Announcement(
    string Id,
    string TitleFa,
    string TitleEn,
    string BodyFa,
    string BodyEn,
    string LinkUrl,
    string LinkLabelFa,
    string LinkLabelEn,
    string TitleZh = "",
    string BodyZh = "",
    string LinkLabelZh = "",
    string TitleRu = "",
    string BodyRu = "",
    string LinkLabelRu = "",
    long? ExpiresAtMs = null,
    string MinVersion = "",
    string MaxVersion = "",
    // Successful proven connections this machine must have
    // before the entry may show. 0 is no gate, the shape every
    // entry written before the field existed keeps.
    int MinSuccessfulConnections = 0,
    // Whole seconds the dialogue holds dismissal shut after
    // it opens. 0 dismisses at once, the shape every entry
    // written before the field existed keeps.
    int DismissDelaySeconds = 0,
    AnnouncementAction Action = AnnouncementAction.None)
{
    /// <summary>Expiry as an instant, when the entry carries one.
    /// Eligibility compares against ExpiresAtMs directly.</summary>
    public DateTimeOffset? ExpiresAt => ExpiresAtMs is long ms &&
        ms is >= -62135596800000L and <= 253402300799999L
        ? DateTimeOffset.FromUnixTimeMilliseconds(ms)
        : null;

    public string Title(string? language) =>
        Pick(language, TitleFa, TitleEn, TitleZh, TitleRu);

    public string Body(string? language) =>
        Pick(language, BodyFa, BodyEn, BodyZh, BodyRu);

    public string LinkLabel(string? language) =>
        Pick(language, LinkLabelFa, LinkLabelEn, LinkLabelZh, LinkLabelRu);

    // Boolean roads kept for older callers, as on Android.
    public string Title(bool isFa) => Title(isFa ? "fa" : "en");
    public string Body(bool isFa) => Body(isFa ? "fa" : "en");
    public string LinkLabel(bool isFa) => LinkLabel(isFa ? "fa" : "en");

    private static string Pick(
        string? language, string fa, string en, string zh, string ru)
    {
        var lang = NormalizeLanguage(language);
        string[] ordered = lang switch
        {
            "fa" => new[] { fa, en, zh, ru },
            "zh" => new[] { zh, en, fa, ru },
            "ru" => new[] { ru, en, fa, zh },
            _ => new[] { en, fa, zh, ru },
        };
        foreach (var text in ordered)
            if (!string.IsNullOrEmpty(text)) return text;
        return "";
    }

    // "fa-IR", "zh_Hans" and "RU" read as their base code. Any
    // other tag takes the English-first order, as on Android.
    private static string NormalizeLanguage(string? language)
    {
        if (string.IsNullOrWhiteSpace(language)) return "en";
        var tag = language.Trim().ToLowerInvariant();
        var cut = tag.IndexOfAny(new[] { '-', '_' });
        return cut > 0 ? tag[..cut] : tag;
    }
}

/// <summary>One https link found in an announcement body, by
/// character range: body[Start..End] is Url.</summary>
public sealed record AnnouncementBodyLink(int Start, int End, string Url);

/// <summary>The fetch road the caller supplies. It must fetch
/// Announcements.Url through the serving SOCKS while serving
/// runs, never direct, and return the decoded body, or null
/// when the server refused (any non-200 answer). Throwing means
/// the fetch itself failed. This module never dials anything.</summary>
public delegate Task<string?> AnnouncementFetch(CancellationToken ct);

/// <summary>How a FetchIfDueAsync call ended, and whether the
/// caller may offer the in-memory queue afterwards: Fetched,
/// Throttled and Refused may, Failed may not this round (the
/// Android check-returns-null road).</summary>
public enum AnnouncementFetchResult
{
    /// <summary>Fresh file fetched and parsed into the cache;
    /// the next fetch is due in one hour.</summary>
    Fetched,
    /// <summary>Inside the throttle window; the delegate was
    /// not called. Offer the queue from cache.</summary>
    Throttled,
    /// <summary>The server refused or the body was oversize;
    /// the retry throttle (15 minutes) is stamped and the old
    /// cache still offers its queue.</summary>
    Refused,
    /// <summary>The fetch threw; the retry throttle is stamped
    /// and nothing is offered this round.</summary>
    Failed,
}

/// <summary>The pure roads, copied from Android's Announcements
/// object: parse, body links, expiry, version order and
/// eligibility. No state, no network, unit-tested directly.</summary>
public static class Announcements
{
    /// <summary>Where the caller fetches, through the tunnel.</summary>
    public const string Url =
        "https://raw.githubusercontent.com/justVisiting992/WayOut/main/announcements.json";

    public const int MaxBodyChars = 256 * 1024;
    public const int MaxEntries = 20;
    public const int MaxTitleChars = 120;
    public const int MaxTextChars = 2000;
    public const int MaxLabelChars = 60;
    public const int MaxBodyLinks = 10;
    public const int MaxLinkLength = 512;

    /// <summary>One fetch an hour, so reconnects never hammer
    /// GitHub and the background stays subordinate to live
    /// traffic.</summary>
    public static readonly TimeSpan CheckInterval = TimeSpan.FromHours(1);

    /// <summary>Fifteen minutes after a refused or failed
    /// fetch.</summary>
    public static readonly TimeSpan RetryInterval = TimeSpan.FromMinutes(15);

    // A threshold above this is a typo, not a gate: no honest
    // announcement waits ten thousand connections. The entry is
    // skipped as broken rather than clamped, so a typo can
    // neither show it early nor hide it forever in silence.
    public const int MaxMinSuccessfulConnections = 10_000;

    // A dismiss delay past a minute is a typo or a trap, not
    // a reading pause: the entry is skipped as broken rather
    // than clamped, so nobody is held in a dialogue longer
    // than the contract allows and the typo stays visible in
    // the one place it can be fixed, the file.
    public const int MaxDismissDelaySeconds = 60;

    // The announcement glow wash: the donation gradient at a
    // quarter strength over the sheet surface, spots at their
    // usual tenth on top. The words keep their surface roles
    // and stand constant above it; at this strength the
    // onSurface text clears 4.5:1 at the worst point of the
    // flow in every palette, which the tests prove stop by
    // stop. Full strength is the donation card's, where the
    // words are onPrimary by design.
    public const double GlowWashOpacity = 0.25;

    /// <summary>The bundled donation entry's id, the same id
    /// announcements.json carries. A persisted or remote
    /// entry with this id overrides BundledDonation.</summary>
    public const string BundledDonationId = "2026-12-21-support-wayout";

    /// <summary>The donation entry bundled with the build,
    /// word for word the entry announcements.json carries:
    /// gated at ten successful proven connections, dismissal
    /// held five seconds, Support beside Not now. It stands
    /// in the merged queue from the first launch of an
    /// updated install, before any fetch could bring it, so
    /// a counter already at the gate meets it before
    /// connecting instead of after an eleventh connection.
    /// </summary>
    public static readonly Announcement BundledDonation = new(
        Id: BundledDonationId,
        TitleFa: "از من حمایت کنید",
        TitleEn: "Support Me",
        BodyFa:
            "WayOut رایگان و مستقل است و یک توسعه‌دهنده آن را می‌سازد. زنده نگه داشتنش وقت و تلاش زیادی می‌خواهد. اگر به کارتان آمده، لطفاً کمک مالی را در نظر بگیرید.",
        BodyEn:
            "WayOut is free and independent, made by one developer. Keeping it alive takes a lot of time and effort. If it helped you, please consider a donation.",
        LinkUrl: "",
        LinkLabelFa: "",
        LinkLabelEn: "",
        TitleZh: "支持我",
        BodyZh:
            "WayOut 免费且独立，由一位开发者制作。维护它需要很多时间和精力。如果它帮到了你，请考虑捐赠支持。",
        TitleRu: "Поддержите меня",
        BodyRu:
            "WayOut бесплатный и независимый, его делает один разработчик. Поддерживать проект требует много времени и сил. Если он вам помог, пожалуйста, подумайте о пожертвовании.",
        MinSuccessfulConnections: 10,
        DismissDelaySeconds: 5,
        Action: AnnouncementAction.Donation);

    /// <summary>Pure merge, unit-tested: the queue with the
    /// bundled donation entry standing in it. A queue already
    /// holding an entry with the bundled id (persisted from
    /// an earlier fetch, or freshly fetched) stands exactly
    /// as it is, that entry overriding the bundled copy in
    /// its own position, duplicates included. Otherwise the
    /// bundled copy joins at the newest end, the position it
    /// holds in announcements.json after the older entries,
    /// so it shows before them and drains ahead of them. It
    /// rides past the parser's entry cap rather than evicting
    /// a fetched entry to fit: the cap bounds what one remote
    /// file may claim, and dropping a real entry to seat the
    /// bundle would lose it for good. Dismissal, expiry,
    /// version targeting and the connection gate still decide
    /// whether it may show, exactly as for a fetched entry.
    /// </summary>
    public static IReadOnlyList<Announcement> WithBundledDonation(
        IReadOnlyList<Announcement>? entries)
    {
        var queue = entries is null
            ? new List<Announcement>()
            : entries.Where(entry => entry is not null).ToList();
        if (queue.Any(entry => entry.Id == BundledDonationId))
            return queue;
        queue.Add(BundledDonation);
        return queue;
    }

    private static readonly Regex IdShape = new(
        @"\A[A-Za-z0-9][A-Za-z0-9._-]{0,63}\z",
        RegexOptions.CultureInvariant);

    // ASCII whitespace only, the Java \s class Android matches
    // with, so a link ends at the same character on both.
    private static readonly Regex BodyLinkPattern = new(
        @"https://[^ \t\n\v\f\r<>""'`]+",
        RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    private static readonly Regex DateShape = new(
        @"\A\d{4}-\d{2}-\d{2}\z", RegexOptions.CultureInvariant);

    private static readonly Regex InstantShape = new(
        @"\A(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})" +
        @"(?:\.(\d+))?(Z|[+-]\d{2}:\d{2}(?::\d{2})?)\z",
        RegexOptions.CultureInvariant);

    internal static bool IsValidId(string? id) =>
        id is not null && IdShape.IsMatch(id);

    /// <summary>Pure parse, unit-tested. The documented shape is
    /// an object with an announcements list; a bare list is
    /// accepted too. Broken entries are skipped, never fatal,
    /// and only the first MaxEntries array slots are read, so a
    /// broken entry consumes its slot exactly as on Android.
    /// Duplicate ids are kept; dismissal silences every copy.
    /// </summary>
    public static IReadOnlyList<Announcement> Parse(string? json)
    {
        var entries = new List<Announcement>();
        if (string.IsNullOrWhiteSpace(json)) return entries;
        JsonDocument doc;
        try { doc = JsonDocument.Parse(json); }
        catch (JsonException) { return entries; }
        using (doc)
        {
            JsonElement array;
            if (doc.RootElement.ValueKind == JsonValueKind.Array)
                array = doc.RootElement;
            else if (doc.RootElement.ValueKind == JsonValueKind.Object &&
                     doc.RootElement.TryGetProperty("announcements", out var list) &&
                     list.ValueKind == JsonValueKind.Array)
                array = list;
            else
                return entries;
            var read = 0;
            foreach (var item in array.EnumerateArray())
            {
                if (read >= MaxEntries) break;
                read++;
                if (item.ValueKind != JsonValueKind.Object) continue;
                var entry = ParseEntry(item);
                if (entry is not null) entries.Add(entry);
            }
        }
        return entries;
    }

    private static Announcement? ParseEntry(JsonElement entry)
    {
        var id = Text(entry, "id").Trim();
        if (!IsValidId(id)) return null;
        var bodyFa = Clean(Text(entry, "body_fa"), MaxTextChars);
        var bodyEn = Clean(Text(entry, "body_en"), MaxTextChars);
        var bodyZh = Clean(Text(entry, "body_zh"), MaxTextChars);
        var bodyRu = Clean(Text(entry, "body_ru"), MaxTextChars);
        if (bodyFa.Length == 0 && bodyEn.Length == 0 &&
            bodyZh.Length == 0 && bodyRu.Length == 0)
            return null;
        var link = Text(entry, "link_url").Trim();
        if (!IsHttps(link)) link = "";
        // The connection gate and the dismiss delay: absent
        // is no gate and no delay. A present value must be a
        // whole number inside its cap, in the file's
        // snake_case or the camelCase alias; anything else
        // (text, fraction, negative, over the cap, both
        // spellings disagreeing) makes the entry broken and
        // skipped, never silently ungated or undelayed.
        var minConnections = ParseWholeField(entry,
            "min_successful_connections",
            "minSuccessfulConnections",
            MaxMinSuccessfulConnections);
        if (minConnections is null) return null;
        var dismissDelay = ParseWholeField(entry,
            "dismiss_delay_seconds", "dismissDelaySeconds",
            MaxDismissDelaySeconds);
        if (dismissDelay is null) return null;
        var action = ParseAction(entry);
        if (action is null) return null;
        return new Announcement(
            Id: id,
            TitleFa: Clean(Text(entry, "title_fa"), MaxTitleChars),
            TitleEn: Clean(Text(entry, "title_en"), MaxTitleChars),
            BodyFa: bodyFa,
            BodyEn: bodyEn,
            LinkUrl: link,
            LinkLabelFa: link.Length == 0
                ? "" : Clean(Text(entry, "link_label_fa"), MaxLabelChars),
            LinkLabelEn: link.Length == 0
                ? "" : Clean(Text(entry, "link_label_en"), MaxLabelChars),
            TitleZh: Clean(Text(entry, "title_zh"), MaxTitleChars),
            BodyZh: bodyZh,
            LinkLabelZh: link.Length == 0
                ? "" : Clean(Text(entry, "link_label_zh"), MaxLabelChars),
            TitleRu: Clean(Text(entry, "title_ru"), MaxTitleChars),
            BodyRu: bodyRu,
            LinkLabelRu: link.Length == 0
                ? "" : Clean(Text(entry, "link_label_ru"), MaxLabelChars),
            ExpiresAtMs: ParseExpiry(Text(entry, "expires_at").Trim()),
            MinVersion: Clean(Text(entry, "min_version"), 32),
            MaxVersion: Clean(Text(entry, "max_version"), 32),
            MinSuccessfulConnections: minConnections.Value,
            DismissDelaySeconds: dismissDelay.Value,
            Action: action.Value);
    }

    // org.json optString road: missing and null read as empty,
    // numbers and booleans coerce to their text. Objects and
    // arrays read as empty here (named adaptation): a JSON blob
    // is never a body.
    private static string Text(JsonElement entry, string name)
    {
        if (!entry.TryGetProperty(name, out var value)) return "";
        return value.ValueKind switch
        {
            JsonValueKind.String => value.GetString() ?? "",
            JsonValueKind.Number => value.GetRawText(),
            JsonValueKind.True => "true",
            JsonValueKind.False => "false",
            _ => "",
        };
    }

    /// <summary>Pure whole-number field parse, unit-tested
    /// through Parse, one road for the connection gate and
    /// the dismiss delay so the two can never drift. Returns
    /// 0 when the field is absent, the value when it is a
    /// whole number inside the cap, and null for a present
    /// but invalid one. An explicit JSON null is the field
    /// saying nothing, the same as absent, not a broken
    /// value. An integral double like 5.0 is the same whole
    /// number a maintainer meant, a fraction is not. Both
    /// spellings present must agree.</summary>
    private static int? ParseWholeField(
        JsonElement entry, string snakeName, string camelName,
        int max)
    {
        var snake = Present(entry, snakeName);
        var camel = Present(entry, camelName);
        if (snake is null && camel is null) return 0;
        int? snakeValue = null;
        int? camelValue = null;
        if (snake is JsonElement s)
        {
            if (!WholeNumber(s, out var v)) return null;
            snakeValue = v;
        }
        if (camel is JsonElement c)
        {
            if (!WholeNumber(c, out var v)) return null;
            camelValue = v;
        }
        if (snakeValue is not null && camelValue is not null &&
            snakeValue != camelValue)
            return null;
        var value = snakeValue ?? camelValue ?? 0;
        return value >= 0 && value <= max ? value : null;
    }

    /// <summary>Pure action parse, unit-tested through Parse.
    /// Absent, null and empty say nothing and read as no
    /// action. "donation" is the one action the dialogue
    /// knows. Anything else present, a word this build does
    /// not know or a value that is not text at all, makes the
    /// entry broken and skipped, never a guessed button.</summary>
    private static AnnouncementAction? ParseAction(
        JsonElement entry)
    {
        var present = Present(entry, "action");
        if (present is null) return AnnouncementAction.None;
        if (present.Value.ValueKind != JsonValueKind.String)
            return null;
        var word = (present.Value.GetString() ?? "")
            .Trim().ToLowerInvariant();
        return word switch
        {
            "" => AnnouncementAction.None,
            "donation" => AnnouncementAction.Donation,
            _ => null,
        };
    }

    private static JsonElement? Present(JsonElement entry, string name) =>
        entry.TryGetProperty(name, out var value) &&
        value.ValueKind != JsonValueKind.Null
            ? value : null;

    private static bool WholeNumber(JsonElement value, out int result)
    {
        result = 0;
        if (value.ValueKind != JsonValueKind.Number) return false;
        var raw = value.GetRawText();
        if (long.TryParse(raw, NumberStyles.AllowLeadingSign,
                CultureInfo.InvariantCulture, out var whole))
        {
            if (whole is < int.MinValue or > int.MaxValue) return false;
            result = (int)whole;
            return true;
        }
        if (!double.TryParse(raw, NumberStyles.Float,
                CultureInfo.InvariantCulture, out var number) ||
            !double.IsFinite(number) ||
            number != Math.Floor(number) ||
            number < int.MinValue || number > int.MaxValue)
            return false;
        result = (int)number;
        return true;
    }

    /// <summary>Pure selection, unit-tested: not dismissed, not
    /// expired, version inside the target range, this machine's
    /// successful connection count at or past the entry's own
    /// threshold, newest (last in the file) first. A gated entry
    /// simply is not eligible yet, so an older ungated entry
    /// behind it in the queue still shows, and the gated one
    /// surfaces on the connection that reaches its threshold.
    /// </summary>
    public static Announcement? Eligible(
        IReadOnlyList<Announcement>? entries,
        IReadOnlyCollection<string>? dismissed,
        string? currentVersion,
        long nowMs,
        int successfulConnections)
    {
        if (entries is null) return null;
        var seen = dismissed is null
            ? new HashSet<string>()
            : new HashSet<string>(dismissed);
        var version = currentVersion ?? "";
        for (var i = entries.Count - 1; i >= 0; i--)
        {
            var entry = entries[i];
            if (entry is null || entry.Id is null ||
                seen.Contains(entry.Id)) continue;
            if (successfulConnections < entry.MinSuccessfulConnections)
                continue;
            if (entry.ExpiresAtMs is long expires && nowMs >= expires)
                continue;
            if (!string.IsNullOrEmpty(entry.MinVersion) &&
                IsNewer(entry.MinVersion, version))
                continue;
            if (!string.IsNullOrEmpty(entry.MaxVersion) &&
                IsNewer(version, entry.MaxVersion))
                continue;
            return entry;
        }
        return null;
    }

    /// <summary>The dialogue body as markdown-lite blocks,
    /// unit-tested: the release-notes parser with the bare
    /// https road on, so headings, bullets, numbered items,
    /// bold, italic, code and [label](https://...) links style
    /// the announcement exactly as they style a release note,
    /// and a bare address in prose still links as it always
    /// did. HTML stands literal, unsafe links stand plain,
    /// malformed marks stand literal. At most MaxBodyLinks
    /// links stay tappable across the whole body, markdown and
    /// bare together; past the cap a link demotes to its plain
    /// words, so a body cannot become a wall of tappable text.
    /// An empty or blank body is no blocks; the dialogue keeps
    /// its plain fallback for a body that parses to nothing.
    /// </summary>
    public static IReadOnlyList<NoteBlock> ParseBodyMarkdown(
        string? body)
    {
        if (string.IsNullOrWhiteSpace(body))
            return Array.Empty<NoteBlock>();
        var blocks = ReleaseNotes.Parse(body, bareLinks: true);
        var links = 0;
        for (var b = 0; b < blocks.Count; b++)
        {
            var segments = blocks[b].Segments;
            List<NoteSegment>? demoted = null;
            for (var s = 0; s < segments.Count; s++)
            {
                if (segments[s].Kind != "link") continue;
                links++;
                if (links <= MaxBodyLinks) continue;
                demoted ??= segments.ToList();
                demoted[s] = new NoteSegment(
                    "text", segments[s].Text);
            }
            if (demoted is not null)
                blocks[b] = blocks[b] with { Segments = demoted };
        }
        return blocks;
    }

    /// <summary>Pure link detection for the dialogue body,
    /// unit-tested. Only https URLs become clickable, never
    /// http, javascript, file or any other scheme, and never a
    /// URL carrying user info or a host without a dot. Sentence
    /// punctuation stuck to the end of a link in prose is
    /// trimmed back out of the clickable range. No HTML is ever
    /// parsed: the markdown road above keeps a tag literal
    /// whole, address in its attributes included.</summary>
    public static IReadOnlyList<AnnouncementBodyLink> BodyLinks(string? body)
    {
        var links = new List<AnnouncementBodyLink>();
        if (string.IsNullOrEmpty(body)) return links;
        foreach (Match match in BodyLinkPattern.Matches(body))
        {
            if (links.Count >= MaxBodyLinks) break;
            var start = match.Index;
            var end = match.Index + match.Length;
            while (end > start && ".,;:!?؟،…".Contains(body[end - 1]))
                end--;
            // A closing bracket that the link never opened is
            // prose punctuation, not part of the address.
            while (end > start && ")]}".Contains(body[end - 1]) &&
                   CountChars(body, start, end, "([{") <
                   CountChars(body, start, end, ")]}"))
                end--;
            var url = body[start..end];
            if (url.Length <= MaxLinkLength && IsHttps(url) &&
                Uri.TryCreate(url, UriKind.Absolute, out var parsed) &&
                parsed.Host.Contains('.'))
                links.Add(new AnnouncementBodyLink(start, end, url));
        }
        return links;
    }

    private static int CountChars(string text, int start, int end, string set)
    {
        var count = 0;
        for (var i = start; i < end; i++)
            if (set.Contains(text[i])) count++;
        return count;
    }

    // Plain text only: format controls stripped, capped. ZWNJ
    // and ZWJ survive, as on Android: Persian words are built
    // with ZWNJ, and stripping it fuses the word into a shape
    // no Persian reader wrote. Every other format control
    // (bidi overrides, zero-width space, BOM) still goes. The
    // cap counts UTF-16 characters, the Kotlin take road.
    private static string Clean(string text, int cap)
    {
        var builder = new StringBuilder(text.Length);
        foreach (var c in text)
        {
            if (c is not ('\u200c' or '\u200d') &&
                CharUnicodeInfo.GetUnicodeCategory(c) ==
                    UnicodeCategory.Format)
                continue;
            builder.Append(c);
        }
        var cleaned = builder.ToString().Trim();
        return cleaned.Length <= cap ? cleaned : cleaned[..cap];
    }

    private static bool IsHttps(string url)
    {
        if (url.Length == 0) return false;
        foreach (var c in url)
            if (c <= ' ' || c == '\u007f') return false;
        return Uri.TryCreate(url, UriKind.Absolute, out var parsed) &&
               parsed.Scheme == "https" &&
               parsed.UserInfo.Length == 0 &&
               parsed.Host.Length > 0;
    }

    /// <summary>expires_at is a date, shown through that date
    /// in UTC, or a full instant with Z or an offset. Anything
    /// else reads as no expiry, so a typo never hides an
    /// announcement early or forever.</summary>
    public static long? ParseExpiry(string? text)
    {
        if (string.IsNullOrEmpty(text)) return null;
        var instant = InstantShape.Match(text);
        if (instant.Success)
        {
            try
            {
                var offset = ParseOffset(instant.Groups[8].Value);
                var moment = new DateTimeOffset(
                    int.Parse(instant.Groups[1].Value, CultureInfo.InvariantCulture),
                    int.Parse(instant.Groups[2].Value, CultureInfo.InvariantCulture),
                    int.Parse(instant.Groups[3].Value, CultureInfo.InvariantCulture),
                    int.Parse(instant.Groups[4].Value, CultureInfo.InvariantCulture),
                    int.Parse(instant.Groups[5].Value, CultureInfo.InvariantCulture),
                    int.Parse(instant.Groups[6].Value, CultureInfo.InvariantCulture),
                    offset);
                var ms = moment.ToUnixTimeMilliseconds();
                var fraction = instant.Groups[7].Value;
                if (fraction.Length > 0)
                {
                    // Milliseconds ride on the whole second and
                    // finer digits drop, the toEpochMilli road.
                    var millis = fraction.Length >= 3
                        ? fraction[..3]
                        : fraction.PadRight(3, '0');
                    ms += int.Parse(millis, CultureInfo.InvariantCulture);
                }
                return ms;
            }
            catch (Exception ex) when (ex is ArgumentException
                or ArgumentOutOfRangeException or OverflowException)
            {
                return null;
            }
        }
        if (!DateShape.IsMatch(text)) return null;
        if (!DateTime.TryParseExact(text, "yyyy-MM-dd",
                CultureInfo.InvariantCulture, DateTimeStyles.None,
                out var date))
            return null;
        try
        {
            return new DateTimeOffset(
                    date.AddDays(1), TimeSpan.Zero)
                .ToUnixTimeMilliseconds();
        }
        catch (Exception ex) when (ex is ArgumentException
            or ArgumentOutOfRangeException or OverflowException)
        {
            return null;
        }
    }

    private static TimeSpan ParseOffset(string text)
    {
        if (text == "Z") return TimeSpan.Zero;
        var sign = text[0] == '-' ? -1 : 1;
        var parts = text[1..].Split(':');
        var offset = new TimeSpan(
            int.Parse(parts[0], CultureInfo.InvariantCulture),
            int.Parse(parts[1], CultureInfo.InvariantCulture),
            parts.Length > 2
                ? int.Parse(parts[2], CultureInfo.InvariantCulture) : 0);
        return sign < 0 ? -offset : offset;
    }

    /// <summary>Version order: one comparator for update and
    /// announcement targeting. Delegates to
    /// UpdateCheck.CompareVersions so the two roads can never
    /// disagree on signed or huge prerelease segments or v
    /// prefixes; Android isNewer semantics live there.
    /// </summary>
    public static bool IsNewer(string? remote, string? current) =>
        UpdateCheck.CompareVersions(remote ?? "", current ?? "") > 0;

    /// <summary>Pure saturation step, unit-tested. The count
    /// saturates at the largest threshold the parser accepts,
    /// so it never overflows and never needs resetting.</summary>
    public static int NextCount(int current) =>
        current >= MaxMinSuccessfulConnections
            ? MaxMinSuccessfulConnections
            : Math.Max(current, 0) + 1;

    /// <summary>The countdown number Got it carries while
    /// the dismiss delay holds: whole seconds still to wait,
    /// rounded up, so a five second delay reads 5, 4, 3, 2, 1
    /// and the button frees exactly when the wait is over,
    /// never a beat early and never showing 0. Anything past
    /// the cap clamps to it; no wait left is 0, the free
    /// state. Reduced motion changes nothing here: the delay
    /// is a reading pause, not an animation.</summary>
    public static int DismissRemainingSeconds(TimeSpan remaining)
    {
        if (remaining <= TimeSpan.Zero) return 0;
        var seconds = (int)Math.Ceiling(remaining.TotalSeconds);
        return Math.Min(seconds, MaxDismissDelaySeconds);
    }

    /// <summary>Whether any dismissal road may act: button,
    /// link, body link, scrim and Esc all ask this one gate,
    /// so no road can slip past the delay another road
    /// honors.</summary>
    public static bool CanDismiss(TimeSpan remaining) =>
        remaining <= TimeSpan.Zero;

    /// <summary>The announcement glow runs only while the
    /// announcement itself is the surface on screen: an
    /// announcement dialogue open, window shown, not
    /// minimized, nothing covering it, system animation on,
    /// and no high contrast palette the wash would paint
    /// over. Every other state freezes the flow where it
    /// stands, the donation card gate with the announcement
    /// in the About seat; reduced motion and high contrast
    /// leave the wash standing still or absent, never
    /// animated against the user's setting.</summary>
    public static bool ShouldAnimateGlow(
        bool announcementOpen, bool windowVisible,
        bool minimized, bool covered, bool reducedMotion,
        bool highContrast) =>
        announcementOpen && windowVisible && !minimized &&
        !covered && !reducedMotion && !highContrast;
}

/// <summary>Dismissed ids, the check throttle, the successful
/// connection counter and the welcome flag, persisted in one
/// JSON file, plus the process-memory queue of parsed entries.
///
/// A store file an earlier version wrote loads with its
/// counter and dismissed ids preserved exactly, migration
/// inventing and resetting nothing, and the bundled donation
/// entry merges over its queue, so a counter already at ten
/// meets that entry before connecting on the first launch of
/// the updated build even when the persisted queue predates
/// it and no fetch has run yet. Where no earlier version
/// recorded connections the counter starts at zero: there is
/// no honest number to migrate from, and inventing one from
/// side evidence would guess at a fact. An existing user who
/// already dismissed an entry stays dismissed whatever the
/// counter says; one who has not seen a gated entry yet meets
/// it after that many further proven connections, the same
/// rule a new user gets.
///
/// Every mutation saves atomically before it reports, and no
/// road here throws into the connect path except a null fetch
/// delegate, which is a programming error. A failed save keeps
/// the new state in memory for the session and reports false
/// where the road returns a bool, so the caller can narrate it;
/// the counter instead rolls back, because counting a
/// connection that did not persist would show a gated entry one
/// connection early after a restart and then hide it again.
/// </summary>
public sealed class AnnouncementStore
{
    private const int MaxDismissed = 200;
    private const long MaxStoreBytes = 1024 * 1024;
    // DateTimeOffset.MaxValue in unix milliseconds; a stored
    // throttle past this is corrupt, not a schedule.
    private const long MaxNextCheckMs = 253402300799999L;

    private readonly object _gate = new();
    private readonly SemaphoreSlim _fetchGate = new(1, 1);
    private readonly List<string> _dismissed = new();
    private readonly HashSet<string> _dismissedSet = new();
    private List<Announcement> _cache = new();
    private long _nextCheckMs;
    private int _successfulConnections;
    private bool _welcomeSeen;
    // The session generation last counted, process memory only:
    // generations restart with the process, so a persisted
    // generation could collide with a fresh one and skip a real
    // connection.
    private long? _lastCountedSessionGen;

    /// <summary>Loads the store at path. A missing file is a
    /// fresh store; a corrupt one loads as defaults field by
    /// field. Neither throws.</summary>
    public AnnouncementStore(string path)
    {
        if (string.IsNullOrWhiteSpace(path))
            throw new ArgumentException(
                "A store path is required.", nameof(path));
        StorePath = path;
        Load();
    }

    /// <summary>The file this store persists to.</summary>
    public string StorePath { get; }

    /// <summary>Beside settings.json in the per-user state
    /// folder, portable marker honored through Settings.</summary>
    public static string DefaultPath() =>
        Path.Combine(Settings.StateDir(), "announcements.json");

    /// <summary>Static parse road, the Announcements.Parse
    /// contract, for callers holding only the store type.</summary>
    public static IReadOnlyList<Announcement> Parse(string? json) =>
        Announcements.Parse(json);

    /// <summary>Proven successful connections recorded so far,
    /// clamped to the parser's largest threshold.</summary>
    public int SuccessfulConnections
    {
        get { lock (_gate) return _successfulConnections; }
    }

    /// <summary>Whether the first-run welcome dialogue has
    /// opened. Mark it the moment the panel actually opens, so
    /// recreation or a language switch never repeats it and a
    /// failed open retries next launch, the Android rule.
    /// </summary>
    public bool WelcomeSeen
    {
        get { lock (_gate) return _welcomeSeen; }
    }

    /// <summary>When the next fetch is due, or null when no
    /// fetch has stamped the throttle yet.</summary>
    public DateTimeOffset? NextCheckAt
    {
        get
        {
            lock (_gate)
                return _nextCheckMs > 0
                    ? DateTimeOffset.FromUnixTimeMilliseconds(_nextCheckMs)
                    : null;
        }
    }

    /// <summary>Dismissed ids in dismissal order, oldest first.
    /// </summary>
    public IReadOnlyList<string> DismissedIds
    {
        get { lock (_gate) return _dismissed.ToArray(); }
    }

    /// <summary>The queue on offer, in file order with the
    /// bundled donation entry merged in: fetched through the
    /// tunnel after connecting, persisted in the store file,
    /// and loaded back at launch so an eligible entry can
    /// stand before the first connect with no direct fetch.
    /// A persisted or fetched entry with the bundled id
    /// overrides the bundled copy; the bundled copy itself is
    /// never persisted, only the fetched queue is.</summary>
    public IReadOnlyList<Announcement> CachedEntries
    {
        get
        {
            lock (_gate)
                return Announcements.WithBundledDonation(_cache);
        }
    }

    public bool IsDismissed(string? id)
    {
        lock (_gate) return id is not null && _dismissedSet.Contains(id);
    }

    /// <summary>Remembers an id as seen forever. Every
    /// dismissal road counts: button, link, scrim or close.
    /// Returns true when the dismissal is persisted (or already
    /// was), false for an id the parser would never accept or a
    /// failed save; a failed save still silences the id for
    /// this session. Only the last 200 dismissals are kept, the
    /// Android cap, oldest forgotten first.</summary>
    public bool Dismiss(string? id)
    {
        if (!Announcements.IsValidId(id)) return false;
        lock (_gate)
        {
            if (_dismissedSet.Contains(id!)) return true;
            _dismissed.Add(id!);
            _dismissedSet.Add(id!);
            while (_dismissed.Count > MaxDismissed)
            {
                _dismissedSet.Remove(_dismissed[0]);
                _dismissed.RemoveAt(0);
            }
            return SaveLocked();
        }
    }

    /// <summary>Records one successful proven connection and
    /// returns the standing count. The caller calls this once
    /// per session on the only road to connected, never on a
    /// failed or unproven try; exit switches and in-session
    /// recovery must not call it again. When the caller has a
    /// session generation, the generation overload enforces
    /// once-per-session itself. Eligibility reads the counter
    /// at check time, so the connection that reaches a
    /// threshold can show the entry in that same connection,
    /// throttle or not, from cache.</summary>
    public int RecordSuccessfulConnection()
    {
        lock (_gate) return RecordLocked(null);
    }

    /// <summary>The Android contract: at most one count per
    /// session generation. Exit switches, handovers and entry
    /// recovery inside a session re-enter connected under the
    /// same generation and must not recount, while a user
    /// disconnect and reconnect claims a new generation and
    /// counts again. A restart after process death is a new
    /// proven connection and counts as one. Returns the
    /// standing count; a failed save rolls the count back and
    /// leaves the generation uncounted, so a retry can still
    /// record it.</summary>
    public int RecordSuccessfulConnection(long sessionGen)
    {
        lock (_gate) return RecordLocked(sessionGen);
    }

    private int RecordLocked(long? sessionGen)
    {
        var current = _successfulConnections;
        if (sessionGen is long gen && _lastCountedSessionGen == gen)
            return current;
        var next = Announcements.NextCount(current);
        if (next == current)
        {
            if (sessionGen is long saturated)
                _lastCountedSessionGen = saturated;
            return current;
        }
        _successfulConnections = next;
        if (!SaveLocked())
        {
            _successfulConnections = current;
            return current;
        }
        if (sessionGen is long counted)
            _lastCountedSessionGen = counted;
        return next;
    }

    /// <summary>Marks the welcome dialogue seen. Returns true
    /// when persisted or already seen; a failed save still
    /// holds for this session.</summary>
    public bool MarkWelcomeSeen()
    {
        lock (_gate)
        {
            if (_welcomeSeen) return true;
            _welcomeSeen = true;
            return SaveLocked();
        }
    }

    /// <summary>Replaces the fetched queue, capped at the
    /// parser's entry limit, and persists it with the store.
    /// For seeding from a fetch the caller ran itself;
    /// FetchIfDueAsync does this on its own road. The bundled
    /// donation entry still merges over the replaced queue
    /// unless it carries the same id itself. A failed save
    /// keeps the queue for this session.</summary>
    public void ReplaceCache(IEnumerable<Announcement>? entries)
    {
        lock (_gate)
        {
            _cache = entries is null
                ? new List<Announcement>()
                : entries.Where(e => e is not null)
                    .Take(Announcements.MaxEntries).ToList();
            SaveLocked();
        }
    }

    /// <summary>The next announcement to show from the
    /// merged queue, fetched entries with the bundled
    /// donation entry standing among them, or null for none.
    /// Language does not
    /// filter eligibility (the fallback order means any body
    /// shows in every language); it is part of the call so the
    /// caller hands the same triple to the dialogue, which
    /// picks Title, Body and LinkLabel by it. Call after
    /// FetchIfDueAsync, and again after each dismissal to drain
    /// the queue one at a time, newest first.</summary>
    public Announcement? NextEligible(
        string? language, string? version, DateTimeOffset now)
    {
        _ = language;
        List<Announcement> cache;
        string[] dismissed;
        int connections;
        lock (_gate)
        {
            cache = _cache.ToList();
            dismissed = _dismissed.ToArray();
            connections = _successfulConnections;
        }
        return Announcements.Eligible(
            Announcements.WithBundledDonation(cache), dismissed,
            version, now.ToUnixTimeMilliseconds(), connections);
    }

    /// <summary>Fetches through the caller's SOCKS delegate
    /// when the throttle allows, single-flight: a concurrent
    /// caller waits, then re-reads the throttle the first call
    /// stamped. Throttled to one fetch an hour, fifteen minutes
    /// after a refused or failed fetch. The delegate is never
    /// called inside the window, so a throttled call costs no
    /// traffic. Cancellation propagates and stamps nothing, so
    /// shutting down never delays the next launch's check; a
    /// delegate timeout that cancels only itself reads as
    /// Failed. A stored throttle implausibly far ahead (clock
    /// moved back, hand-edited file) reads as due instead of
    /// silencing announcements for longer than the interval
    /// can honestly mean.</summary>
    public async Task<AnnouncementFetchResult> FetchIfDueAsync(
        AnnouncementFetch fetch,
        DateTimeOffset now,
        CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(fetch);
        ct.ThrowIfCancellationRequested();
        await _fetchGate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var nowMs = now.ToUnixTimeMilliseconds();
            lock (_gate)
            {
                if (_nextCheckMs > 0 && _nextCheckMs > nowMs &&
                    _nextCheckMs - nowMs <=
                        (long)Announcements.CheckInterval.TotalMilliseconds)
                    return AnnouncementFetchResult.Throttled;
            }
            ct.ThrowIfCancellationRequested();
            string? body;
            try
            {
                body = await fetch(ct).ConfigureAwait(false);
                // A delegate that ignores cancellation still
                // does not stamp the throttle for a caller that
                // has gone away.
                ct.ThrowIfCancellationRequested();
            }
            catch (OperationCanceledException)
                when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception)
            {
                Stamp(nowMs, Announcements.RetryInterval);
                return AnnouncementFetchResult.Failed;
            }
            if (body is null || body.Length > Announcements.MaxBodyChars)
            {
                Stamp(nowMs, Announcements.RetryInterval);
                return AnnouncementFetchResult.Refused;
            }
            var parsed = Announcements.Parse(body);
            lock (_gate)
            {
                _cache = parsed.ToList();
                _nextCheckMs = AddMs(nowMs, Announcements.CheckInterval);
                SaveLocked();
            }
            return AnnouncementFetchResult.Fetched;
        }
        finally
        {
            _fetchGate.Release();
        }
    }

    private void Stamp(long nowMs, TimeSpan interval)
    {
        lock (_gate)
        {
            _nextCheckMs = AddMs(nowMs, interval);
            SaveLocked();
        }
    }

    private static long AddMs(long nowMs, TimeSpan interval)
    {
        var add = (long)interval.TotalMilliseconds;
        return nowMs > MaxNextCheckMs - add
            ? MaxNextCheckMs : nowMs + add;
    }

    private void Load()
    {
        try
        {
            if (!File.Exists(StorePath)) return;
            if (new FileInfo(StorePath).Length > MaxStoreBytes) return;
            using var doc = JsonDocument.Parse(File.ReadAllText(StorePath));
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object) return;
            // Parse into locals first: a file that breaks
            // halfway leaves the defaults standing whole, never
            // a half-loaded store.
            var dismissed = new List<string>();
            var dismissedSeen = new HashSet<string>();
            if (root.TryGetProperty("dismissed_ids", out var ids) &&
                ids.ValueKind == JsonValueKind.Array)
            {
                foreach (var item in ids.EnumerateArray())
                {
                    if (item.ValueKind != JsonValueKind.String) continue;
                    var id = item.GetString();
                    if (Announcements.IsValidId(id) &&
                        dismissedSeen.Add(id!))
                        dismissed.Add(id!);
                }
                if (dismissed.Count > MaxDismissed)
                    dismissed = dismissed
                        .Skip(dismissed.Count - MaxDismissed).ToList();
            }
            long nextCheck = 0;
            if (root.TryGetProperty("next_check_ms", out var next) &&
                WholeLong(next, out var nextValue) && nextValue > 0)
                nextCheck = Math.Min(nextValue, MaxNextCheckMs);
            var connections = 0;
            if (root.TryGetProperty("successful_connections", out var count) &&
                WholeLong(count, out var countValue))
                connections = (int)Math.Clamp(
                    countValue, 0, Announcements.MaxMinSuccessfulConnections);
            var welcome = root.TryGetProperty("welcome_seen", out var seen) &&
                          seen.ValueKind == JsonValueKind.True;
            // The persisted queue reparses through the same
            // validation as a fetched file: a hand-mangled
            // entry skips, a mangled field reads as no queue,
            // and eligibility still decides what may show.
            var cache = new List<Announcement>();
            if (root.TryGetProperty("cached_announcements",
                    out var cached) &&
                cached.ValueKind == JsonValueKind.Array)
            {
                var raw = cached.GetRawText();
                if (raw.Length <= 512 * 1024)
                    cache = Announcements.Parse(
                        "{\"announcements\":" + raw + "}")
                        .ToList();
            }
            _dismissed.AddRange(dismissed);
            foreach (var id in dismissed) _dismissedSet.Add(id);
            _nextCheckMs = nextCheck;
            _successfulConnections = connections;
            _welcomeSeen = welcome;
            _cache = cache;
        }
        catch (Exception)
        {
            // Torn, unreadable or hand-mangled state falls back
            // to defaults, never a crash on the connect road.
            // The file itself is left alone until a mutation
            // rewrites it whole.
        }
    }

    private static bool WholeLong(JsonElement value, out long result)
    {
        result = 0;
        if (value.ValueKind != JsonValueKind.Number) return false;
        if (value.TryGetInt64(out result)) return true;
        if (value.TryGetDouble(out var number) &&
            double.IsFinite(number) &&
            number == Math.Floor(number) &&
            number >= long.MinValue && number <= long.MaxValue)
        {
            result = (long)number;
            return true;
        }
        return false;
    }

    // The queue written back in the announcements file's own
    // shape, so load reparses it through the one validation
    // road and a field added later rides the same contract.
    // Caller holds _gate.
    private JsonArray CacheJsonLocked()
    {
        var array = new JsonArray();
        foreach (var entry in _cache)
        {
            var item = new JsonObject
            {
                ["id"] = entry.Id,
                ["title_fa"] = entry.TitleFa,
                ["title_en"] = entry.TitleEn,
                ["title_zh"] = entry.TitleZh,
                ["title_ru"] = entry.TitleRu,
                ["body_fa"] = entry.BodyFa,
                ["body_en"] = entry.BodyEn,
                ["body_zh"] = entry.BodyZh,
                ["body_ru"] = entry.BodyRu,
                ["link_url"] = entry.LinkUrl,
                ["link_label_fa"] = entry.LinkLabelFa,
                ["link_label_en"] = entry.LinkLabelEn,
                ["link_label_zh"] = entry.LinkLabelZh,
                ["link_label_ru"] = entry.LinkLabelRu,
            };
            if (entry.ExpiresAt is { } expires)
                item["expires_at"] = expires.UtcDateTime
                    .ToString("yyyy-MM-dd'T'HH:mm:ss.fff'Z'",
                        CultureInfo.InvariantCulture);
            if (entry.MinVersion.Length > 0)
                item["min_version"] = entry.MinVersion;
            if (entry.MaxVersion.Length > 0)
                item["max_version"] = entry.MaxVersion;
            if (entry.MinSuccessfulConnections > 0)
                item["min_successful_connections"] =
                    entry.MinSuccessfulConnections;
            if (entry.DismissDelaySeconds > 0)
                item["dismiss_delay_seconds"] =
                    entry.DismissDelaySeconds;
            if (entry.Action == AnnouncementAction.Donation)
                item["action"] = "donation";
            array.Add(item);
        }
        return array;
    }

    // Atomic save: temp file in the same folder, flushed to
    // disk, moved over the store. A crash mid-save leaves the
    // old file or the new one, never a torn one. Caller holds
    // _gate. False means the session keeps the state in memory
    // but it will not survive a restart.
    private bool SaveLocked()
    {
        string? tmp = null;
        try
        {
            var folder = Path.GetDirectoryName(
                Path.GetFullPath(StorePath));
            if (!string.IsNullOrEmpty(folder))
                Directory.CreateDirectory(folder);
            var ids = new JsonArray();
            foreach (var id in _dismissed)
                ids.Add(JsonValue.Create(id));
            var root = new JsonObject
            {
                ["dismissed_ids"] = ids,
                ["next_check_ms"] = _nextCheckMs,
                ["successful_connections"] = _successfulConnections,
                ["welcome_seen"] = _welcomeSeen,
                ["cached_announcements"] = CacheJsonLocked(),
            };
            var bytes = Encoding.UTF8.GetBytes(root.ToJsonString(
                new JsonSerializerOptions { WriteIndented = true }));
            tmp = StorePath + "." +
                  Guid.NewGuid().ToString("N") + ".tmp";
            using (var stream = new FileStream(
                       tmp, FileMode.CreateNew, FileAccess.Write,
                       FileShare.None))
            {
                stream.Write(bytes, 0, bytes.Length);
                stream.Flush(flushToDisk: true);
            }
            File.Move(tmp, StorePath, overwrite: true);
            tmp = null;
            return true;
        }
        catch (Exception)
        {
            return false;
        }
        finally
        {
            if (tmp is not null)
            {
                try { File.Delete(tmp); }
                catch (Exception) { /* a stray temp is harmless */ }
            }
        }
    }
}
