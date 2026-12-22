// SPDX-License-Identifier: AGPL-3.0-only
// Bilingual update dialogue, ported line by line from Android
// ReleaseNotes.kt: the release body carries English under
// "## English" and Persian under "## پارسی", Chinese and Russian
// sections are honored when a release carries them, and a
// missing or blank section falls back to English, then Persian,
// then the first nonempty section, never a blank card. The
// parser is markdown-lite and safe by construction: headings,
// dash, star or plus bullets with depth, numbered items,
// paragraphs with wrapped lines joined, **bold**, *italic*,
// _italic_, `code` and [label](https://...) links, and nothing
// else. Announcements additionally turn a bare https address in
// prose into a link, the road their bodies always had; release
// notes do not. No HTML is ever parsed: a tag stands as literal
// text, link inside its attributes included. Unknown or
// malformed markup degrades to literal plain text. A block's
// Text is plain words only; Segments carry the marks, in the
// flat kinds text, bold, italic, code and link the renderer
// switches on. Links are https only with a dotted host and no
// user info, the announcements road. The body is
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
    // bareLinks is the announcement road: a bare https address
    // in prose links too. Release notes leave it off, so an
    // address quoted in a note stays words.
    public static List<NoteBlock> Parse(
        string section, bool bareLinks = false)
    {
        var blocks = new List<NoteBlock>();
        StringBuilder? paragraph = null;
        void Flush()
        {
            if (paragraph is null) return;
            var joined = paragraph.ToString().Trim();
            if (joined.Length > 0)
                blocks.Add(Make(
                    "paragraph", Inline(joined, bareLinks)));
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
                    blocks.Add(Make(
                        "heading", Inline(words, bareLinks),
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
                blocks.Add(Make(
                    "bullet", Inline(words, bareLinks),
                    depth: depth));
                continue;
            }
            var numbered = NumberedRegex.Match(line);
            if (numbered.Success)
            {
                Flush();
                var words = numbered.Groups[2].Value.Trim();
                if (words.Length > 0)
                    blocks.Add(Make(
                        "numbered", Inline(words, bareLinks),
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
                // Reparse from the marked-up form so bold,
                // italic, code and link segments survive the
                // join; the block Text is then rebuilt as plain
                // words only.
                var segments = Inline(
                    Marked(last.Segments) + " " + trimmed,
                    bareLinks);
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
            "bolditalic" => "***" + s.Text + "***",
            // Reparse with whichever italic mark the words do
            // not already carry; carrying both, the words stand
            // plain rather than reparsing into other marks.
            "italic" => !s.Text.Contains('*')
                ? "*" + s.Text + "*"
                : !s.Text.Contains('_')
                    ? "_" + s.Text + "_"
                    : s.Text,
            "code" => "`" + s.Text + "`",
            "link" => "[" + s.Text + "](" + s.Url + ")",
            _ => s.Text,
        }));

    // Inline marks: **bold**, __bold__, *italic*, _italic_,
    // ***both***, `code`, [label](https://url), and on the
    // announcement road a bare https address. Anything malformed
    // stays literal text; a non-https or user-info link renders
    // as its label only, never tappable, and an unsafe bare
    // address stays the literal words it was. HTML is literal:
    // a tag is plain text whole, so an address inside an href
    // attribute never becomes a link the author hid in markup.
    public static List<NoteSegment> Inline(
        string text, bool bareLinks = false)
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
            if (TryHtmlTag(text, i, out var tagEnd))
            {
                plain.Append(text[i..tagEnd]);
                i = tagEnd;
            }
            else if (bareLinks &&
                     TryBareLink(text, i, out var bare))
            {
                Flush();
                segments.Add(new NoteSegment(
                    "link", bare.Url, bare.Url));
                i += bare.End;
            }
            else if (text.AsSpan(i).StartsWith("***") ||
                     text.AsSpan(i).StartsWith("___"))
            {
                var mark = text[i] == '*' ? "***" : "___";
                var end = text.IndexOf(
                    mark, i + 3, StringComparison.Ordinal);
                if (end > i + 3 &&
                    !char.IsWhiteSpace(text[i + 3]) &&
                    !char.IsWhiteSpace(text[end - 1]))
                {
                    Flush();
                    segments.Add(new NoteSegment(
                        "bolditalic",
                        StripInlineMarks(text[(i + 3)..end])));
                    i = end + 3;
                }
                else plain.Append(text[i++]);
            }
            else if (TryUnderscoreBold(text, i, out var boldEnd))
            {
                Flush();
                segments.Add(new NoteSegment(
                    "bold",
                    StripInlineMarks(text[(i + 2)..boldEnd])));
                i = boldEnd + 2;
            }
            else if (text.AsSpan(i).StartsWith("**"))
            {
                var end = text.IndexOf("**", i + 2, StringComparison.Ordinal);
                if (end > i + 2)
                {
                    Flush();
                    segments.Add(new NoteSegment(
                        "bold",
                        StripInlineMarks(text[(i + 2)..end])));
                    i = end + 2;
                }
                else plain.Append(text[i++]);
            }
            else if (text[i] is '*' or '_' &&
                     TryItalic(text, i, out var italicEnd))
            {
                Flush();
                segments.Add(new NoteSegment(
                    "italic",
                    StripInlineMarks(text[(i + 1)..italicEnd])));
                i = italicEnd + 1;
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
                    var label = StripInlineMarks(
                        text[(i + 1)..close]);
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

    private static bool IsWordChar(char c) =>
        char.IsLetterOrDigit(c) || c == '_';

    // Italic, fenced so ordinary writing stays literal: the
    // opening mark cannot sit inside a word (snake_case_names
    // and a*b stay words), cannot be followed by space (a * b
    // is multiplication or a list of stars, not emphasis), the
    // closing mark cannot be preceded by space or followed by
    // a word character, and the words between carry no second
    // mark. A glob like *.txt and *.md fails the space fence
    // and stands literal. Persian and other scripts count as
    // word characters through IsLetterOrDigit, so emphasis
    // glued inside a word in any language stays literal too.
    private static bool TryItalic(
        string text, int i, out int close)
    {
        close = -1;
        var mark = text[i];
        if (i + 1 >= text.Length ||
            char.IsWhiteSpace(text[i + 1]) ||
            text[i + 1] == mark ||
            (i > 0 && IsWordChar(text[i - 1])))
            return false;
        var end = text.IndexOf(mark, i + 1);
        if (end <= i + 1 ||
            char.IsWhiteSpace(text[end - 1]) ||
            (end + 1 < text.Length &&
             IsWordChar(text[end + 1])))
            return false;
        close = end;
        return true;
    }

    // __bold__ under the same fences as italic: glued inside a
    // word it is part of the word, never emphasis.
    private static bool TryUnderscoreBold(
        string text, int i, out int close)
    {
        close = -1;
        if (text[i] != '_' ||
            !text.AsSpan(i).StartsWith("__") ||
            i + 2 >= text.Length ||
            char.IsWhiteSpace(text[i + 2]) ||
            text[i + 2] == '_' ||
            (i > 0 && IsWordChar(text[i - 1])))
            return false;
        var end = text.IndexOf("__", i + 2, StringComparison.Ordinal);
        if (end <= i + 2 ||
            char.IsWhiteSpace(text[end - 1]) ||
            (end + 2 < text.Length &&
             IsWordChar(text[end + 2])))
            return false;
        close = end;
        return true;
    }

    // A tag-shaped run, <b>, </b>, <a href="...">, a comment,
    // stands literal whole. The scanner never looks inside it,
    // so markup can neither style text nor smuggle a link.
    // A lone less-than in prose (a < b, x <3) is not tag
    // shaped and stays an ordinary character.
    private static bool TryHtmlTag(
        string text, int i, out int end)
    {
        end = i;
        if (text[i] != '<' || i + 1 >= text.Length)
            return false;
        if (text.AsSpan(i).StartsWith("<!--"))
        {
            var commentEnd = text.IndexOf(
                "-->", i + 4, StringComparison.Ordinal);
            if (commentEnd < 0) return false;
            end = commentEnd + 3;
            return true;
        }
        var next = text[i + 1];
        var shaped = char.IsLetter(next) || next is '!' or '?' ||
            (next == '/' && i + 2 < text.Length &&
             char.IsLetter(text[i + 2]));
        if (!shaped) return false;
        for (var j = i + 1; j < text.Length; j++)
        {
            if (text[j] == '<' || text[j] == '\n') return false;
            if (text[j] == '>')
            {
                end = j + 1;
                return true;
            }
        }
        return false;
    }

    // A bare https address at this exact spot, judged by the
    // announcements road itself: BodyLinks owns the scheme,
    // user-info, dotted-host, length and sentence-punctuation
    // rules, so the markdown road and the plain road can never
    // disagree about what links. Glued to a word in front
    // (xhttps://...) it is part of that word, not an address.
    private static bool TryBareLink(
        string text, int i, out AnnouncementBodyLink link)
    {
        link = null!;
        if ((i > 0 && IsWordChar(text[i - 1])) ||
            !text.AsSpan(i).StartsWith(
                "https://".AsSpan(),
                StringComparison.OrdinalIgnoreCase))
            return false;
        var found = Announcements.BodyLinks(text[i..]);
        if (found.Count == 0 || found[0].Start != 0)
            return false;
        link = found[0];
        return true;
    }

    private static readonly Regex NestedMarkRegex = new(
        @"\*\*\*(.+?)\*\*\*|___(.+?)___|\*\*(.+?)\*\*" +
        @"|(?<![\p{L}\p{N}_])__(.+?)__(?![\p{L}\p{N}_])|`([^`]+)`",
        RegexOptions.Compiled);
    private static readonly Regex NestedItalicRegex = new(
        @"(?<![\p{L}\p{N}_])\*([^\s*](?:[^*]*[^\s*])?)\*" +
        @"(?![\p{L}\p{N}_])" +
        @"|(?<![\p{L}\p{N}_])_([^\s_](?:[^_]*[^\s_])?)_" +
        @"(?![\p{L}\p{N}_])",
        RegexOptions.Compiled);

    // Marks nested inside a flat segment (a label, bold or
    // italic words) are words, not segments the flat contract
    // cannot carry: show the words without the marks, under
    // the same word fences, so snake_case inside bold keeps
    // its underscores. Code never passes through here: its
    // marks are its literal content.
    private static string StripInlineMarks(string text)
    {
        var stripped = NestedMarkRegex.Replace(
            text, match =>
            {
                for (var g = 1; g < match.Groups.Count; g++)
                    if (match.Groups[g].Success)
                        return match.Groups[g].Value;
                return match.Value;
            });
        return NestedItalicRegex.Replace(
            stripped, match =>
                match.Groups[1].Success
                    ? match.Groups[1].Value
                    : match.Groups[2].Value);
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
