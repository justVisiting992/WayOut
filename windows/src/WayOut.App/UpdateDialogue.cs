// SPDX-License-Identifier: AGPL-3.0-only
// Bilingual update dialogue, ported line by line from Android
// ReleaseNotes.kt: the release body carries English under
// "## English" and Persian under "## پارسی", Chinese and Russian
// sections are honored when a release carries them, and a
// missing or blank section falls back to English, then Persian,
// then the first nonempty section, never a blank card. The
// parser is markdown-lite and safe by construction: headings,
// dash, star or plus bullets with depth, numbered items,
// paragraphs with wrapped lines joined, **bold**, `code` and
// [label](https://...) links, and nothing else. No HTML is ever
// parsed; unknown markup degrades to plain text with its marks
// removed where unambiguous. A block's Text is plain words only;
// Segments carry the marks, in the flat kinds text, bold, code
// and link the renderer switches on. Links are https only with
// a dotted host and no user info, the announcements road. The body is
// untrusted remote text: per-language caps run before rendering
// so one language cannot starve the other.
using System.Text;
using System.Text.RegularExpressions;

namespace WayOut.App;

public sealed record NoteSegment(string Kind, string Text, string Url = "");

public sealed record NoteBlock(
    string Kind, string Text, IReadOnlyList<NoteSegment> Segments,
    int Depth = 0, string Number = "", int Level = 0)
{
    // Plain-text convenience for callers that only need the words.
    public NoteBlock(string kind, string text)
        : this(kind, text, new[] { new NoteSegment("text", text) }) { }
}

public static class ReleaseNotes
{
    public const string EnglishHeading = "## English";
    public const string PersianHeading = "## پارسی";
    public const string ChineseHeading = "## 简体中文";
    public const string RussianHeading = "## Русский";
    public const int MaxCharsPerLanguage = 12000;

    private static readonly string[] Headings =
        { EnglishHeading, PersianHeading, ChineseHeading, RussianHeading };

    private static string HeadingFor(string lang) => lang switch
    {
        "fa" => PersianHeading,
        "zh" => ChineseHeading,
        "ru" => RussianHeading,
        _ => EnglishHeading,
    };

    private sealed record Section(string Heading, string Text);

    // The headed sections in body order. Every language heading
    // ends the section before it, whichever language it names, so
    // a repeated or quoted heading can never smuggle the other
    // language, or a second copy of the same one, into the note
    // the app shows. Text before the first heading belongs to no
    // section.
    private static List<Section> Sections(string body)
    {
        var sections = new List<Section>();
        string? heading = null;
        var text = new StringBuilder();
        void Flush()
        {
            if (heading is null) return;
            sections.Add(new Section(heading, text.ToString()));
        }
        foreach (var rawLine in body.Replace("\r\n", "\n")
                     .Replace('\r', '\n').Split('\n'))
        {
            var trimmed = rawLine.Trim();
            if (Headings.Contains(trimmed))
            {
                Flush();
                heading = trimmed;
                text.Clear();
            }
            else if (heading is not null)
            {
                if (text.Length > 0) text.Append('\n');
                text.Append(rawLine);
            }
        }
        Flush();
        return sections;
    }

    public static string Select(string body, bool persian) =>
        Select(body, persian ? "fa" : "en");

    // The note in the asked language: that section when present
    // and nonempty, else English, else Persian, else the first
    // nonempty section. No headings (older releases): the whole
    // body, so pre-bilingual releases still read whole.
    public static string Select(string body, string lang)
    {
        var headed = Sections(body);
        if (headed.Count == 0) return body.Trim();
        foreach (var wanted in new[]
                 {
                     HeadingFor(lang), EnglishHeading, PersianHeading,
                     ChineseHeading, RussianHeading,
                 }.Distinct())
        {
            var text = headed.FirstOrDefault(s => s.Heading == wanted)
                ?.Text.Trim() ?? "";
            if (text.Length > 0) return text;
        }
        return "";
    }

    // Bounds a release body at the limit per language, never for
    // the body as a whole: capping the whole body let a long
    // English note, which comes first, starve the Persian note
    // out of existence before Select ever saw it. The first
    // section of each language is kept in body order, trimmed
    // and capped; the preamble and repeated sections are
    // dropped, which loses nothing the app could show, since
    // Select never reaches them, and keeps a hostile body of
    // repeated headings bounded at four capped notes. A body
    // with no language heading is one note and caps whole. A cap
    // never splits a surrogate pair, and never leaves a
    // truncated last line standing as a language heading the
    // original line was not.
    public static string CapPerLanguage(
        string body, int limitPerLanguage = MaxCharsPerLanguage)
    {
        var limit = Math.Max(0, limitPerLanguage);
        var headed = Sections(body);
        if (headed.Count == 0) return CapText(body.Trim(), limit);
        var kept = new List<Section>();
        foreach (var section in headed)
        {
            if (kept.All(k => k.Heading != section.Heading))
                kept.Add(section);
        }
        return string.Join("\n\n", kept.Select(section =>
            section.Heading + "\n\n" +
            CapText(section.Text.Trim(), limit)));
    }

    private static string CapText(string text, int limit)
    {
        if (text.Length <= limit) return text;
        var end = limit;
        // Cutting between a high and low surrogate would leave
        // half a character at the end of the note.
        if (end > 0 && char.IsHighSurrogate(text[end - 1])) end--;
        var capped = text[..end];
        var lastLine = capped.Split('\n')[^1].Trim();
        if (Headings.Contains(lastLine))
        {
            // The whole capped text can be that one heading line
            // with no newline before it; then nothing survives.
            var cut = capped.LastIndexOf('\n');
            capped = cut < 0 ? "" : capped[..cut].TrimEnd();
        }
        return capped;
    }

    private static readonly Regex RuleRegex =
        new(@"^(-{3,}|\*{3,}|_{3,})$", RegexOptions.Compiled);
    private static readonly Regex HeadingRegex =
        new(@"^(#{1,6})\s+(.*)$", RegexOptions.Compiled);
    private static readonly Regex BulletRegex =
        new(@"^(\s*)[-*+]\s+(.*)$", RegexOptions.Compiled);
    private static readonly Regex NumberedRegex =
        new(@"^\s*(\d{1,3})[.)]\s+(.*)$", RegexOptions.Compiled);

    // Markdown-lite blocks. Blank lines separate; wrapped lines
    // join. A horizontal rule is decoration, not content.
    public static List<NoteBlock> Parse(string section)
    {
        var blocks = new List<NoteBlock>();
        StringBuilder? paragraph = null;
        void Flush()
        {
            if (paragraph is null) return;
            var joined = paragraph.ToString().Trim();
            if (joined.Length > 0)
                blocks.Add(Make("paragraph", Inline(joined)));
            paragraph = null;
        }
        foreach (var raw in section.Replace("\r\n", "\n")
                     .Replace('\r', '\n').Split('\n'))
        {
            var line = raw.TrimEnd();
            var trimmed = line.Trim();
            if (trimmed.Length == 0)
            {
                Flush();
                continue;
            }
            if (RuleRegex.IsMatch(trimmed))
            {
                Flush();
                continue;
            }
            var heading = HeadingRegex.Match(trimmed);
            if (heading.Success)
            {
                Flush();
                // A bare heading mark with no words is spacing,
                // not a block the renderer should lay out.
                var words = heading.Groups[2].Value.Trim();
                if (words.Length > 0)
                    blocks.Add(Make("heading", Inline(words),
                        level: heading.Groups[1].Value.Length));
                continue;
            }
            var bullet = BulletRegex.Match(line);
            if (bullet.Success)
            {
                Flush();
                var words = bullet.Groups[2].Value.Trim();
                if (words.Length == 0) continue;
                // A tab indents one level, two spaces the same;
                // counting characters alone read a tabbed
                // sub-bullet as top level.
                var indent = bullet.Groups[1].Value.Sum(
                    c => c == '\t' ? 2 : 1);
                var depth = Math.Clamp(indent / 2, 0, 2);
                blocks.Add(Make("bullet", Inline(words),
                    depth: depth));
                continue;
            }
            var numbered = NumberedRegex.Match(line);
            if (numbered.Success)
            {
                Flush();
                var words = numbered.Groups[2].Value.Trim();
                if (words.Length > 0)
                    blocks.Add(Make("numbered", Inline(words),
                        number: numbered.Groups[1].Value));
                continue;
            }
            // A wrapped continuation line joins the open
            // paragraph, or the last bullet or numbered item
            // when the paragraph is closed and the line is
            // indented under it.
            var last = blocks.Count > 0 ? blocks[^1] : null;
            if (paragraph is null &&
                (line.StartsWith("  ") || line.StartsWith('\t')) &&
                last is { Kind: "bullet" or "numbered" })
            {
                // Reparse from the marked-up form so bold, code
                // and link segments survive the join; the block
                // Text is then rebuilt as plain words only.
                var segments = Inline(
                    Marked(last.Segments) + " " + trimmed);
                blocks[^1] = last with
                {
                    Segments = segments,
                    Text = Plain(segments),
                };
                continue;
            }
            paragraph ??= new StringBuilder();
            if (paragraph.Length > 0) paragraph.Append(' ');
            paragraph.Append(trimmed);
        }
        Flush();
        return blocks;
    }

    private static NoteBlock Make(
        string kind, List<NoteSegment> segments,
        int depth = 0, string number = "", int level = 0) =>
        new(kind, Plain(segments), segments, depth, number, level);

    // The block Text contract: plain words only, no markdown
    // marks, so a caller that shows Text (accessibility, a
    // plain-text fallback) never leaks ** or [label](url).
    private static string Plain(IReadOnlyList<NoteSegment> segments) =>
        string.Concat(segments.Select(s => s.Text));

    // The marked-up form, only for reparsing a joined
    // continuation line without losing its segments.
    private static string Marked(IReadOnlyList<NoteSegment> segments) =>
        string.Concat(segments.Select(s => s.Kind switch
        {
            "bold" => "**" + s.Text + "**",
            "code" => "`" + s.Text + "`",
            "link" => "[" + s.Text + "](" + s.Url + ")",
            _ => s.Text,
        }));

    // Inline marks: **bold**, `code`, [label](https://url).
    // Anything malformed stays literal text; a non-https or
    // user-info link renders as its label only, never tappable.
    public static List<NoteSegment> Inline(string text)
    {
        var segments = new List<NoteSegment>();
        var plain = new StringBuilder();
        void Flush()
        {
            if (plain.Length == 0) return;
            segments.Add(new NoteSegment("text", plain.ToString()));
            plain.Clear();
        }
        var i = 0;
        while (i < text.Length)
        {
            if (text.AsSpan(i).StartsWith("**"))
            {
                var end = text.IndexOf("**", i + 2, StringComparison.Ordinal);
                if (end > i + 2)
                {
                    Flush();
                    segments.Add(new NoteSegment(
                        "bold", text[(i + 2)..end]));
                    i = end + 2;
                }
                else plain.Append(text[i++]);
            }
            else if (text[i] == '`')
            {
                var end = text.IndexOf('`', i + 1);
                if (end > i + 1)
                {
                    Flush();
                    segments.Add(new NoteSegment(
                        "code", text[(i + 1)..end]));
                    i = end + 1;
                }
                else plain.Append(text[i++]);
            }
            else if (text[i] == '[')
            {
                var close = text.IndexOf("](", i + 1, StringComparison.Ordinal);
                // Balanced parentheses: a URL carrying its own
                // pair (a wiki title, a versioned path) ends at
                // its matching close, not the first one inside.
                var end = -1;
                if (close > i)
                {
                    var depth = 1;
                    for (var j = close + 2; j < text.Length; j++)
                    {
                        if (text[j] == '(') depth++;
                        else if (text[j] == ')' && --depth == 0)
                        {
                            end = j;
                            break;
                        }
                    }
                }
                if (close > i + 1 && end > close + 2)
                {
                    // Marks inside a label are words, not nested
                    // segments the flat contract cannot carry;
                    // show the words without the marks.
                    var label = text[(i + 1)..close]
                        .Replace("**", "").Replace("`", "");
                    var url = text[(close + 2)..end].Trim();
                    Flush();
                    segments.Add(IsSafeLink(url)
                        ? new NoteSegment("link", label, url)
                        : new NoteSegment("text", label));
                    i = end + 1;
                }
                else plain.Append(text[i++]);
            }
            else plain.Append(text[i++]);
        }
        Flush();
        return segments;
    }

    // A link the renderer may turn into a hyperlink and hand to
    // the shell: absolute https, a dotted host with real labels,
    // no user info, and no whitespace, quote, angle bracket,
    // backslash or control character anywhere, so the string
    // that was checked is exactly the string that opens and
    // building a Uri from it cannot throw at render time.
    public static bool IsSafeLink(string url)
    {
        if (url.Length == 0 || url.Any(c =>
                c <= ' ' || c is '"' or '<' or '>' or '\\' ||
                char.IsControl(c)))
            return false;
        if (!Uri.TryCreate(url, UriKind.Absolute, out var uri) ||
            uri.Scheme != Uri.UriSchemeHttps ||
            uri.UserInfo.Length > 0 ||
            (uri.Port != 443 && !uri.IsDefaultPort))
            return false;
        var host = uri.Host.TrimEnd('.');
        if (!host.Contains('.')) return false;
        return host.Split('.').All(label =>
            label.Length > 0 &&
            !label.StartsWith('-') && !label.EndsWith('-') &&
            label.All(c => char.IsAsciiLetterOrDigit(c) || c == '-'));
    }
}
