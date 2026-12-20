// Bilingual update dialogue, ported from Android ReleaseNotes.kt:
// the release body carries English under "## English" and Persian
// under "## پارسی", the app shows only its own language, styled,
// dashes become real bullets, no raw markdown, no HTML ever, links
// https only with a dotted host and no user info. The body is
// untrusted remote text: caps run before rendering.
namespace WayOut.App;

public sealed record NoteBlock(string Kind, string Text);

public static class ReleaseNotes
{
    public const string EnglishHeading = "## English";
    public const string PersianHeading = "## پارسی";
    private const int MaxCharsPerLanguage = 20000;

    public static string Select(string body, bool persian)
    {
        var wanted = persian ? PersianHeading : EnglishHeading;
        string? heading = null;
        var text = new System.Text.StringBuilder();
        foreach (var rawLine in body.Replace("\r\n", "\n").Split('\n'))
        {
            var line = rawLine.Trim();
            if (line is EnglishHeading or PersianHeading)
            {
                if (heading == wanted) break;
                heading = line;
                text.Clear();
            }
            else if (heading == wanted) text.AppendLine(rawLine);
        }
        var selected = heading == wanted ? text.ToString() : "";
        return selected.Length > MaxCharsPerLanguage
            ? selected[..MaxCharsPerLanguage] : selected;
    }

    public static List<NoteBlock> Parse(string section)
    {
        var blocks = new List<NoteBlock>();
        foreach (var rawLine in section.Split('\n'))
        {
            var line = rawLine.Trim();
            if (line.Length == 0) continue;
            if (line.StartsWith("### ")) blocks.Add(new NoteBlock("heading", Strip(line[4..])));
            else if (line.StartsWith("## ")) blocks.Add(new NoteBlock("heading", Strip(line[3..])));
            else if (line.StartsWith("- ") || line.StartsWith("* ") || line.StartsWith("+ "))
                blocks.Add(new NoteBlock("bullet", Strip(line[2..])));
            else blocks.Add(new NoteBlock("paragraph", Strip(line)));
        }
        return blocks;
    }

    // Inline marks removed where unambiguous; links keep their
    // label, the URL is gated separately before it can be tapped.
    private static string Strip(string text) => text
        .Replace("**", "").Replace("`", "");

    public static bool IsSafeLink(string url) =>
        Uri.TryCreate(url, UriKind.Absolute, out var uri)
        && uri.Scheme == Uri.UriSchemeHttps
        && uri.UserInfo.Length == 0
        && uri.Host.Contains('.');
}
